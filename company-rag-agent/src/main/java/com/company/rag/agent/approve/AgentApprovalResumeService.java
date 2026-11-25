package com.company.rag.agent.approve;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback.FeedbackResult;
import com.company.rag.agent.checkpoint.ResumeInputs;
import com.company.rag.agent.executor.StreamingAgentExecutor;
import com.company.rag.agent.service.RagAgentService;
import com.company.rag.agent.stream.AgentStreamEvent;
import com.company.rag.agent.stream.AgentStreamEventType;
import com.company.rag.agent.stream.TenantStreamContext;
import com.company.rag.common.tool.ToolCallRecorder;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.tenant.mapper.TenantMapper;
import com.company.rag.tenant.model.Tenant;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 图挂起后的续跑服务：把 DB 里的审批决策还原成框架 HITL 反馈，复用既有流式链路继续执行。
 *
 * <p><b>职责边界（必须守住）</b>：本类只做「鉴权 → 重建租户快照 → 重建 {@code InterruptionMetadata}
 * → 构造 {@code RunnableConfig}/{@code ResumeInputs} → 调 public {@code executeStream}」。
 * <b>不读 checkpoint、不碰 graph、不落库</b>：state 重建只发生在
 * {@code StreamingAgentExecutor.graphStream} 内一次，落库只发生在 {@code ChatController.resume()}
 * 的 DONE 回调。若在此直接调 graph，会绕过 SSE 事件流、idle/overall 超时与 DONE 事件产出。
 *
 * <p><b>为什么鉴权基准要当入参传进来</b>：续跑可能跑在池线程，且 Controller 的 {@code finally}
 * 会 clear 请求线程上下文，读 {@code TenantContext} 只能读到「请求线程还没被清掉时的残留」；
 * 从 {@code SecurityContextHolder} 取到的又是审批操作人而非原发起人。故两个基准一律取自
 * {@link ResumeCommand}，且 {@code tenant_id} 与 {@code requester_user_id} 任一不等都抛
 * {@link AccessDeniedException}（不区分「不存在」与「无权」，防跨租户探测）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentApprovalResumeService {

    /** 与首次链路共用同一个熔断器实例名，保证 resume 与首次请求共享失败率统计。 */
    private static final String CIRCUIT_BREAKER_NAME = "rag-agent";

    /**
     * 续跑反馈的自有 metadata 键。
     *
     * <p>不能复用框架的 {@code HUMAN_FEEDBACK}：{@code HumanInTheLoopHook.beforeModel} 用
     * {@code getMetadataAndRemove} 消费该键（字节码 :45），等工具节点真正执行时 metadata 里
     * 已经没有了，工具侧兜底门无法据此区分「合法续跑」与「挂起未生效」（真机走查 D-3）。
     * 因此 resume 时把同一份 {@code InterruptionMetadata} 副本再挂到这个不会被框架删除的键上，
     * 供 {@code AggregatedToolCallbackProvider} 放行已批准的续跑工具。
     */
    public static final String RESUME_FEEDBACK_METADATA_KEY = "agentResumeFeedback";

    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final StreamingAgentExecutor streamingAgentExecutor;
    private final ToolApprovalRequestMapper mapper;
    private final ToolApprovalService approvalService;
    private final RagAgentService ragAgentService;
    private final TenantMapper tenantMapper;
    private final ToolCallRecorder recorder;
    private final ToolApprovalMetrics metrics;

    /**
     * 续跑入口（唯一入口，不提供 {@code resume(String)} 重载）。
     *
     * @param command 续跑入参载体，含鉴权基准与取消标志
     * @return 事件流 + 落库元数据
     * @throws AccessDeniedException    审批单不存在 / 跨租户 / 跨用户（出口 A，HTTP 403）
     * @throws IllegalStateException    快照重建失败 / 未达续跑条件 / 抢占失败 / {@code query_text} 为空（出口 A，HTTP 500）
     * @throws CallNotPermittedException 熔断打开（出口 B，由 Controller 降级为 200 + body code）
     */
    public ResumeStream resume(ResumeCommand command) {
        // 抢占是否已生效：只有抢到过才允许回填 FAILED。未抢到（影响 0 行）时单属于别的实例，
        // 回填会按 threadId 整批打断别人正在跑的续跑。
        boolean claimed = false;
        int resumeEpoch = 0;
        try {
            List<ToolApprovalRequest> rows = loadAndAuthorize(command);
            // 抢占与回填一律限定在「最新一轮」：历史轮次的单已终结，跨轮操作会把旧轮的
            // resume_attempts / resume_state 混进本轮，既误判重试上限，也可能打断别人正在跑的轮次。
            List<ToolApprovalRequest> roundRows = ToolApprovalService.latestRoundRows(rows);
            if (roundRows.isEmpty()) {
                throw new AccessDeniedException("审批单不存在或无权访问");
            }
            resumeEpoch = ToolApprovalService.latestResumeEpoch(roundRows);
            ToolApprovalRequest first = roundRows.get(0);
            TenantContextSnapshot snapshot = rebuildSnapshot(first);
            // 之后所有 Mapper 调用都靠这份快照定位租户 schema，不再依赖请求线程的残留上下文
            snapshot.apply();
            requireResumeReady(command.threadId());
            claimBatch(first, resumeEpoch);
            claimed = true;
            RunnableConfig config = buildConfig(command.threadId(), rows, snapshot);
            return startStream(command, first, config, snapshot, requireQueryText(roundRows), resumeEpoch);
        } catch (RuntimeException e) {
            // 抢占成功之后、流建好之前的任何同步异常（query_text 缺失 / 建流失败 / 池满 / 熔断）
            // 都必须把整批单打回 FAILED：否则停在 RUNNING，前端 resumeReady 恒 false，
            // 只能等僵尸回收，期间该轮审批完全不可重试（§7-9 补偿回滚）
            if (claimed) {
                writeBackResumeOutcome(command.headerTenantId(), command.threadId(), false, resumeEpoch);
            }
            throw e;
        } finally {
            // 与 Controller 的 finally 构成双重清理，实测无害：池线程靠 ctx 自建上下文，
            // 落库回调自带 snapshot.apply()，两侧都不依赖请求线程 ThreadLocal
            TenantContext.clear();
            recorder.clearRecords();
        }
    }

    /**
     * 反查该轮挂起的全部审批单并做归属校验。
     *
     * <p>基准全部来自入参：{@code headerTenantId} 来自 {@code X-Tenant-Id}，
     * {@code currentUserId} 来自登录态，二者都不接受请求体覆盖。
     */
    private List<ToolApprovalRequest> loadAndAuthorize(ResumeCommand command) {
        Long headerTenantId = command.headerTenantId();
        Long currentUserId = command.currentUserId();
        if (headerTenantId == null || currentUserId == null || command.threadId() == null) {
            throw new AccessDeniedException("缺少租户或用户身份，拒绝续跑");
        }
        List<ToolApprovalRequest> rows = mapper.selectByThreadId(headerTenantId, command.threadId());
        if (rows == null || rows.isEmpty()) {
            throw new AccessDeniedException("审批单不存在或无权访问");
        }
        for (ToolApprovalRequest row : rows) {
            if (!headerTenantId.equals(row.getTenantId()) || !currentUserId.equals(row.getRequesterUserId())) {
                throw new AccessDeniedException("审批单不存在或无权访问");
            }
        }
        return rows;
    }

    /**
     * 用审批单的租户信息重建<b>完整</b>快照。
     *
     * <p>{@code userId} 取审批单的 {@code requester_user_id}（原发起人），不是当前操作人——否则续跑
     * 产生的工具记录与落库对话会归属到审批人。必须走 {@link TenantContextSnapshot#fromMap}：
     * 7 参构造器是 private，而 {@code of(tenantId, schema)} 只带两个字段，会让后续落库缺 userId/sessionId。
     */
    private TenantContextSnapshot rebuildSnapshot(ToolApprovalRequest row) {
        Tenant tenant = tenantMapper.selectById(row.getTenantId());
        if (tenant == null || tenant.getSchemaName() == null || tenant.getSchemaName().isBlank()) {
            throw new IllegalStateException("租户 schema 反查失败，拒绝续跑");
        }
        Map<String, Object> snapshotMap = new LinkedHashMap<>();
        snapshotMap.put("tenantId", row.getTenantId());
        snapshotMap.put("tenantCode", tenant.getTenantCode());
        snapshotMap.put("userId", row.getRequesterUserId());
        snapshotMap.put("schema", tenant.getSchemaName());
        snapshotMap.put("sessionId", row.getSessionId());
        // traceId/spanId 只让续跑日志自身可读，不代表跨请求 trace 已串联
        snapshotMap.put("traceId", MDC.get("traceId"));
        snapshotMap.put("spanId", MDC.get("spanId"));
        TenantContextSnapshot snapshot = TenantContextSnapshot.fromMap(snapshotMap);
        if (snapshot == null) {
            throw new IllegalStateException("租户快照重建失败，拒绝续跑");
        }
        return snapshot;
    }

    /** 续跑就绪判定（§5.5 唯一判定式）：全部审批单已决策、未被抢占、未超重试上限。 */
    private void requireResumeReady(String threadId) {
        if (!approvalService.isResumeReady(threadId)) {
            throw new IllegalStateException("该轮审批未达到续跑条件：存在未决策单或已在续跑中");
        }
    }

    /**
     * 整批抢占：一条 UPDATE 把该 threadId <b>本轮</b>的全部 GRAPH 单从 NONE/FAILED 抢到 RUNNING。
     *
     * <p>必须整批抢占：逐单抢占会出现「部分抢到、部分没抢到」的半续跑。影响 0 行说明已有实例
     * 在续跑或本轮已达重试上限，直接放弃本次请求，绝不并发跑第二轮。
     */
    private void claimBatch(ToolApprovalRequest row, int resumeEpoch) {
        int claimed = mapper.claimResume(row.getTenantId(), row.getThreadId(),
                OffsetDateTime.now(), approvalService.maxResumeAttempts(), resumeEpoch);
        if (claimed == 0) {
            throw new IllegalStateException("该轮审批已在续跑中或已达重试上限，本次续跑被拒绝");
        }
        // 抢占成功即代表本轮是第 N 次尝试：抢占 SQL 只在 resume_attempts < 上限时生效，
        // 因此「第几次」= 抢占前的值 + 1，可直接作为重试次数分布的样本。
        // 样本取自本轮首单，不能取整批首单（那是最早一轮，attempts 是历史值，会把指标推高）。
        metrics.recordResumeAttempt(row.getResumeAttempts() == null ? 1 : row.getResumeAttempts() + 1);
    }

    /**
     * 用审批单重建框架的 HITL 反馈：每个需审批 tool_call 一条，一条不缺，否则 graph 无法走完整批工具。
     *
     * <p>{@code arguments} 是落库的脱敏副本：HITL 只用它做匹配与日志，工具真实执行读的是
     * state 里的原始 tool_call，故脱敏不影响执行正确性。
     */
    private RunnableConfig buildConfig(String threadId, List<ToolApprovalRequest> rows,
                                       TenantContextSnapshot snapshot) {
        InterruptionMetadata.Builder feedback = InterruptionMetadata.builder();
        for (ToolApprovalRequest row : rows) {
            feedback.addToolFeedback(InterruptionMetadata.ToolFeedback.builder()
                    .id(row.getToolCallId())
                    .name(row.getToolName())
                    .arguments(row.getArgsJson())
                    .result(toFeedbackResult(row.getStatus()))
                    .description(row.getResult())
                    .build());
        }
        // HITL 场景只能用 addHumanFeedback：withResume()/resume() 写入的是字符串 "placeholder"，
        // hook 的 instanceof InterruptionMetadata 校验必然失败
        InterruptionMetadata built = feedback.build();
        return RunnableConfig.builder()
                .threadId(threadId)
                .addHumanFeedback(built)
                // 同一份反馈再挂到自有键：hook 用 getMetadataAndRemove 消费掉 HUMAN_FEEDBACK 后，
                // 工具侧兜底门仍能据此放行「已批准的续跑执行」（见 RESUME_FEEDBACK_METADATA_KEY 注释）
                .addMetadata(RESUME_FEEDBACK_METADATA_KEY, built)
                .addMetadata(TenantContextSnapshot.METADATA_KEY, snapshot)
                .build();
    }

    /** DB 词汇 DENIED 映射为框架词汇 REJECTED；APPROVED/EXECUTED 均为 APPROVED。 */
    private static FeedbackResult toFeedbackResult(String status) {
        return ToolApprovalStatus.DENIED.equals(status) ? FeedbackResult.REJECTED : FeedbackResult.APPROVED;
    }

    /** 原始 query 只能来自审批单：不接受请求体与 MDC，否则续跑落库的 user 消息可被伪造。 */
    private String requireQueryText(List<ToolApprovalRequest> rows) {
        return rows.stream()
                .map(ToolApprovalRequest::getQueryText)
                .filter(text -> text != null && !text.isBlank())
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("审批单缺少原始 query，拒绝续跑以免落库空 query 对话"));
    }

    /**
     * 熔断门控 + 建流。与首次链路 {@code RagAgentService.processWithHistoryStream} 完全同构：
     * <b>建流成功即刻 {@code onSuccess}、建流异常即刻 {@code onError}，都不等流终止</b>。
     *
     * <p>把许可挂到流终止回调会让一条流占住许可长达 timeout-minutes，HALF_OPEN 的探测名额被长流占满；
     * 池满用 {@code onError} 而非 {@code releasePermission}：两者都归还许可，但只有前者计入失败率。
     */
    private ResumeStream startStream(ResumeCommand command, ToolApprovalRequest row, RunnableConfig config,
                                     TenantContextSnapshot snapshot, String queryText, int resumeEpoch) {
        CircuitBreaker circuitBreaker = circuitBreakerRegistry.circuitBreaker(CIRCUIT_BREAKER_NAME);
        if (!circuitBreaker.tryAcquirePermission()) {
            throw CallNotPermittedException.createCallNotPermittedException(circuitBreaker);
        }
        long start = System.nanoTime();
        try {
            // messages 传空：resume 链路的对话历史只能来自 checkpoint；resumeInputs 非 null 即走续跑分支
            Flux<AgentStreamEvent> events0 = streamingAgentExecutor.executeStream(
                    List.of(), row.getSessionId(), command.threadId(), config, new ResumeInputs(Map.of()),
                    command.cancelled(), TenantStreamContext.forResume(snapshot),
                    ragAgentService.getStreamExecutorPool(),
                    ragAgentService.getStreamIdleTimeoutSeconds(),
                    ragAgentService.getAgentTimeoutMinutes());
            circuitBreaker.onSuccess(System.nanoTime() - start, TimeUnit.NANOSECONDS);
            log.info("[APPROVAL-RESUME] 续跑建流成功 | threadId={} tenantId={}",
                    command.threadId(), row.getTenantId());
            Flux<AgentStreamEvent> events = withResumeWriteBack(
                    events0, row.getTenantId(), command.threadId(), snapshot, resumeEpoch);
            return new ResumeStream(events, queryText, snapshot, row.getRequesterUserId(), row.getSessionId());
        } catch (RuntimeException e) {
            circuitBreaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, e);
            throw e;
        }
    }

    /**
     * 给续跑流挂上审批单终态回填（spec §6.5 续跑成功整批回填 + §7-9 补偿回滚）。
     *
     * <p><b>为什么必须在 Service 内做</b>：回填要按 {@code thread_id} 整批改 {@code resume_state}，
     * 只有这里持有 Mapper；且 web 模块不得反向依赖 agent 的 Mapper。
     *
     * <p><b>{@code SUSPENDED} 也走失败回填</b>：再次挂起时新落的单属于<b>新一轮</b>（epoch+1，
     * {@code resume_state='NONE'}），而<b>本轮单仍停在 {@code RUNNING}</b>。回填按 epoch 只打本轮，
     * 本轮回到 {@code FAILED} 后可被重试，新一轮保持 {@code NONE} 等决策；
     * {@code isResumeReady} 只看最新一轮，故再次挂起不会被误判为「重试耗尽」。
     *
     * <p>回填自身异常只记日志、不改变流：SSE 已开写，异常穿透会破坏前端已渲染的答案（I4 同源约束）。
     */
    private Flux<AgentStreamEvent> withResumeWriteBack(Flux<AgentStreamEvent> events,
                                                       Long tenantId,
                                                       String threadId,
                                                       TenantContextSnapshot snapshot,
                                                       int resumeEpoch) {
        // 流可能由池线程终止，回填前必须自带租户上下文，不能依赖订阅线程的残留
        return events
                .doOnNext(event -> {
                    if (event.type() == AgentStreamEventType.DONE) {
                        writeBackResumeOutcome(tenantId, threadId, true, snapshot, resumeEpoch);
                    } else if (event.type() == AgentStreamEventType.SUSPENDED) {
                        writeBackResumeOutcome(tenantId, threadId, false, snapshot, resumeEpoch);
                    }
                })
                .doOnError(e -> writeBackResumeOutcome(tenantId, threadId, false, snapshot, resumeEpoch));
        // 故意不挂 doOnCancel：客户端断开只终止 SSE 订阅，池线程上的 graph 可能仍在执行工具。
        // 此时置 FAILED 会立刻放行第二条续跑 → 高危工具执行两次。留给僵尸回收按
        // resume_started_at 超时兜底（默认 5 分钟），宁慢不可重。
    }

    /**
     * 审批单终态回填（请求线程路径，抢占后同步异常用）。
     *
     * @param success true → {@code status='EXECUTED', resume_state='DONE'}；
     *                false → 仅 {@code resume_state='FAILED'}，{@code status} 保持 {@code APPROVED} 以便重试
     */
    private void writeBackResumeOutcome(Long tenantId, String threadId, boolean success, int resumeEpoch) {
        writeBackResumeOutcome(tenantId, threadId, success, null, resumeEpoch);
    }

    private void writeBackResumeOutcome(Long tenantId, String threadId, boolean success,
                                        TenantContextSnapshot snapshot, int resumeEpoch) {
        try {
            if (snapshot != null) {
                snapshot.apply();
            }
            if (success) {
                int rows = mapper.markResumeDone(tenantId, threadId, resumeEpoch);
                log.info("[APPROVAL-RESUME] 续跑成功回填 EXECUTED | threadId={} tenantId={} epoch={} rows={}",
                        threadId, tenantId, resumeEpoch, rows);
            } else {
                int rows = mapper.markResumeFailed(tenantId, threadId, resumeEpoch);
                log.warn("[APPROVAL-RESUME] 续跑未正常结束，本轮整批置 FAILED 以便重试 | threadId={} tenantId={} epoch={} rows={}",
                        threadId, tenantId, resumeEpoch, rows);
            }
            metrics.recordResumeOutcome(success);
        } catch (Exception e) {
            // 回填本身失败：该轮并未真正落到终态，按失败计数才能让「续跑连续失败」告警看到；
            // 若只在 try 末尾打点，DB 抖动会让成功率虚高。
            metrics.recordResumeOutcome(false);
            // 回填失败不能影响流；状态残留由 CheckpointReclaimJob 的僵尸回收兜底
            log.error("[APPROVAL-RESUME] 审批单回填失败，将由僵尸回收兜底 | threadId={} tenantId={} success={}",
                    threadId, tenantId, success, e);
        } finally {
            if (snapshot != null) {
                // 只有本方法自己 apply() 过才负责清理，避免清掉调用方（请求线程）的上下文
                TenantContext.clear();
            }
        }
    }
}
