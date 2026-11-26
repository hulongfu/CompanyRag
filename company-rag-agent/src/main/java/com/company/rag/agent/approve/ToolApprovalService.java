package com.company.rag.agent.approve;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.company.rag.agent.config.ApprovalProperties;
import com.company.rag.agent.stream.ApprovalFrame;
import com.company.rag.agent.tool.AgentTool;
import com.company.rag.common.security.SensitiveDataRedactor;
import com.company.rag.tenant.context.TenantContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 人类审批门服务，同时服务两条通道：
 *
 * <ul>
 *   <li><b>SYNC 通道</b>（MCP 适配器 {@code AgentToolRegistry.executeTool}）：{@link #createRequest}
 *       落 PENDING 单 + {@link #await} 同步阻塞等待，approve 后置 {@code EXECUTED}。</li>
 *   <li><b>GRAPH 通道</b>（图挂起，方案 C）：{@link #createGraphRequest} 落 PENDING 单但<b>不注册 latch</b>，
 *       由 HITL hook 挂起 graph；决策后单转 {@code APPROVED}，由新一轮 SSE 请求续跑，
 *       续跑成功才转 {@code EXECUTED}。</li>
 * </ul>
 *
 * <p>设计：审批门是叠加的"人肉确认业务恰当性"层，不削弱/替代各工具既有硬校验（如
 * {@code ExecuteTool} 的命令白名单、{@code DatabaseQueryTool} 的只读 SQL 校验）。
 * 判定 = 工具 self-declared {@link AgentTool#requiresApproval()} OR 高危兜底集
 * （防个别工具漏声明导致默认放行）。
 * <p>
 * 出租户上下文处理约定：本服务不 set/clear TenantContext，沿用调用线程的上下文。
 * <p>
 * 幂等/并发：approve/deny 采用【原子条件更新】（WHERE id=? AND status=PENDING）并依据
 * 影响行数判定成败。PENDING 是唯一可决策状态，同时只有一个操作能成功，杜绝并发覆盖与
 * 重复决策（read-modify-write 竞态）。
 */
@Slf4j
@Service
public class ToolApprovalService {

    /** 审批超时（含收敛器）统一拒绝文案，避免多处漂移 */
    private static final String TIMEOUT_DENY_MSG = "审批超时";

    /** 续跑重试上限默认值（可被 {@code approval.max-resume-attempts} 覆盖） */
    public static final int MAX_RESUME_ATTEMPTS = 3;

    /** 续跑状态：未续跑 / 续跑中 / 续跑完成 / 续跑失败（与 status 正交，不复用 result 列） */
    public static final String RESUME_STATE_NONE = "NONE";
    public static final String RESUME_STATE_RUNNING = "RUNNING";
    public static final String RESUME_STATE_DONE = "DONE";
    public static final String RESUME_STATE_FAILED = "FAILED";

    /** 审批通道：同步等待（MCP）/ 图挂起后续跑 */
    public static final String MODE_SYNC = "SYNC";
    public static final String MODE_GRAPH = "GRAPH";

    private final ToolApprovalRequestMapper mapper;
    private final ApprovalProperties props;
    private final ToolApprovalMetrics metrics;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 待审批等待者：requestId → 唤醒闸门。approve/deny 决策成功后 countDown，
     * 让同实例的 await 立刻重查 DB，取代固定间隔轮询（跨实例仍由兜底轮询覆盖）。
     * <p>
     * 生命周期不变式：latch 由 {@link #createRequest}（仅 SYNC 通道）创建、
     * <b>仅由 {@link #await} 的 finally 移除</b>。因此调用方必须 createRequest → await 配对；
     * 只 createRequest 不 await 会让该 id 的 latch 永不移除。
     * <p>
     * <b>GRAPH 通道必须走 {@link #createGraphRequest}，不得注册 latch</b>：图挂起没有等待线程，
     * 注册的 latch 永远不会被 await 的 finally 移除，会持续泄漏。
     */
    private final ConcurrentHashMap<Long, CountDownLatch> waiters = new ConcurrentHashMap<>();

    public ToolApprovalService(ToolApprovalRequestMapper mapper,
                               ApprovalProperties props,
                               ToolApprovalMetrics metrics) {
        this.mapper = mapper;
        this.props = props;
        this.metrics = metrics;
    }

    /**
     * 创建审批单（SYNC 通道，PENDING 落库并注册唤醒闸门）。
     * <p>租户上下文取自调用线程，不新起上下文（铁律）。
     * <p><b>GRAPH 单不走本方法</b>：GRAPH 单的终态是 {@code APPROVED}（由整批决策接口写入），
     * 且不需要 latch，请用 {@link #createGraphRequest}。
     */
    public ToolApprovalRequest createRequest(String toolName, Map<String, Object> params) {
        ToolApprovalRequest req = new ToolApprovalRequest();
        req.setTenantId(TenantContext.getTenantId());
        req.setToolName(toolName);
        req.setArgsJson(toJson(params));
        req.setSessionId(TenantContext.getSessionId());
        req.setRequesterUserId(TenantContext.getUserId());
        req.setStatus(ToolApprovalStatus.PENDING);
        req.setRequestedAt(LocalDateTime.now());
        req.setApprovalMode(MODE_SYNC);
        mapper.insert(req);
        metrics.recordRequestCreated(MODE_SYNC);
        // 注册唤醒闸门：必须在 insert 拿到自增 id 之后、返回给调用方之前完成，
        // 保证调用方紧接着进入 await 时 latch 一定可见（同实例 approve 才能即时唤醒）。
        waiters.put(req.getId(), new CountDownLatch(1));
        log.info("[APPROVAL] 待审批单创建(SYNC) id={}, tool={}, tenantId={}",
                req.getId(), toolName, TenantContext.getTenantId());
        return req;
    }

    /**
     * 创建图挂起审批单（GRAPH 通道，PENDING 落库，<b>不注册 latch</b>）。
     *
     * <p>幂等：{@code (tenant_id, tool_call_id)} 唯一索引 + {@code ON CONFLICT DO NOTHING}，
     * 冲突时回查既有单返回，不抛异常（重复挂起帧、续跑重试都会再次触发同一 toolCallId）。
     *
     * @param toolName  工具名
     * @param params    工具入参（落库前统一脱敏）
     * @param sessionId 会话 ID（挂起时的会话，续跑落库沿用）
     * @param toolCallId 框架侧 tool_call id，与 {@code InterruptionMetadata.ToolFeedback.id} 一一对应
     * @param threadId  业务键 {@code ag:{tenantId}:{UUID}}，对应 {@code GraphThread.thread_name}
     * @param query     挂起时的原始 query，续跑落库用
     * @return 落库后的审批单（含自增 id）
     *
     * <p><b>事务</b>：{@code resume_epoch} 由 {@code SELECT MAX(...)+1} 分配，必须与后续 insert
     * 同事务，否则并发落单会拿到同一 epoch，抢占 SQL（按 epoch 圈定整轮）会跨轮误伤。
     * <p><b>注意</b>：本方法必须经 Spring 注入的 bean 调用才生效；类内 {@code this.xxx()} 自调用
     * 绕过代理，注解静默失效。生产链路一律走 {@link #createGraphRequests}，本方法仅供
     * 单条落单场景（探针、测试、将来确需单条接入时）使用。
     */
    @Transactional
    public ToolApprovalRequest createGraphRequest(String toolName,
                                                   Map<String, Object> params,
                                                   String sessionId,
                                                   String toolCallId,
                                                   String threadId,
                                                   String query) {
        return insertGraphRequest(toolName, toJson(params), sessionId, toolCallId, threadId, query,
                nextResumeEpoch(threadId));
    }

    /**
     * 挂起帧整批落单（GRAPH 通道，单事务）。
     *
     * <p><b>为什么必须整批一个事务</b>：一轮挂起含多个待审批工具，逐条自动提交会出现
     * 「前 k-1 条已落库并已随事件发出、第 k 条失败」的半批渲染 —— 用户看到 N 张审批卡
     * 却只能决策 k-1 张，且 {@code validateFeedback} 要求整批反馈齐备，该轮永远无法续跑。
     * 整批事务下任何一条失败即全部回滚，{@code APPROVAL_REQUIRED} 事件根本不会发出。
     *
     * <p>{@code argsJson} 直接取 {@link ApprovalFrame#redactedArguments()}：该值已由
     * {@code NodeOutputMapper.extractApproval} 完成唯一一次脱敏，此处不得再序列化/再脱敏。
     *
     * @param frames    本轮挂起的整批待审批帧（已脱敏），不得为空
     * @param sessionId 挂起时的会话 ID
     * @param threadId  本轮 graph 业务键
     * @param query     本轮用户原始输入，续跑落库用
     * @return 与 frames 同序等长的审批单列表
     */
    @Transactional
    public List<ToolApprovalRequest> createGraphRequests(List<ApprovalFrame> frames,
                                                         String sessionId,
                                                         String threadId,
                                                         String query) {
        // 整批共用一个轮次：本轮所有单必须同 epoch，否则抢占 SQL 只能覆盖其中一部分，
        // 出现「部分抢到」的半续跑。epoch 在本事务内取 MAX+1，与 insert 同事务保证同轮挂起不撞号。
        int epoch = nextResumeEpoch(threadId);
        List<ToolApprovalRequest> saved = new ArrayList<>(frames.size());
        for (ApprovalFrame frame : frames) {
            saved.add(insertGraphRequest(frame.toolName(), frame.redactedArguments(),
                    sessionId, frame.toolCallId(), threadId, query, epoch));
        }
        return saved;
    }

    /** 下一审批轮次：该 threadId 下已有 GRAPH 单的最大 epoch + 1（首轮为 1）。 */
    private int nextResumeEpoch(String threadId) {
        return mapper.selectMaxResumeEpoch(TenantContext.getTenantId(), threadId) + 1;
    }

    /**
     * 该 threadId 当前的审批轮次，即抢占/回填/展示应作用的目标轮次。
     *
     * <p>取<b>最大</b> epoch 而不是首单：{@code selectByThreadId} 按 id 升序，首单是最早一轮，
     * 它的 {@code resume_attempts} 是历史值，用它判定会把新一轮误判成重试耗尽。
     *
     * <p>存量行 epoch 为 NULL，视作 0（该列上线前的单全部落在同一「第 0 轮」，语义与升级前一致）。
     * 空批次返回 0。
     */
    public static int latestResumeEpoch(List<ToolApprovalRequest> rows) {
        int latest = 0;
        if (rows != null) {
            for (ToolApprovalRequest row : rows) {
                Integer epoch = row.getResumeEpoch();
                if (epoch != null && epoch > latest) {
                    latest = epoch;
                }
            }
        }
        return latest;
    }

    /**
     * 过滤出<b>最新一轮</b>的审批单，供状态展示与续跑就绪判定使用。
     * 历史轮次（epoch 更小）的单已终结，不得再影响新一轮判定。
     */
    public static List<ToolApprovalRequest> latestRoundRows(List<ToolApprovalRequest> rows) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        int latest = latestResumeEpoch(rows);
        List<ToolApprovalRequest> round = new ArrayList<>(rows.size());
        for (ToolApprovalRequest row : rows) {
            int epoch = row.getResumeEpoch() == null ? 0 : row.getResumeEpoch();
            if (epoch == latest) {
                round.add(row);
            }
        }
        return round;
    }

    /** GRAPH 单落库的公共实现：字段装配 + 幂等插入 + 冲突回查，不注册 latch。 */
    private ToolApprovalRequest insertGraphRequest(String toolName,
                                                   String argsJson,
                                                   String sessionId,
                                                   String toolCallId,
                                                   String threadId,
                                                   String query,
                                                   int resumeEpoch) {
        Long tenantId = TenantContext.getTenantId();
        ToolApprovalRequest req = new ToolApprovalRequest();
        req.setTenantId(tenantId);
        req.setToolName(toolName);
        req.setArgsJson(argsJson);
        req.setSessionId(sessionId);
        req.setRequesterUserId(TenantContext.getUserId());
        req.setStatus(ToolApprovalStatus.PENDING);
        req.setRequestedAt(LocalDateTime.now());
        req.setToolCallId(toolCallId);
        req.setThreadId(threadId);
        req.setApprovalMode(MODE_GRAPH);
        req.setResumeState(RESUME_STATE_NONE);
        req.setResumeAttempts(0);
        req.setResumeEpoch(resumeEpoch);
        req.setQueryText(query);

        int rows = mapper.insertIgnoreConflict(req);
        if (rows > 0) {
            metrics.recordRequestCreated(MODE_GRAPH);
            log.info("[APPROVAL] 待审批单创建(GRAPH) id={}, tool={}, threadId={}, toolCallId={}, epoch={}",
                    req.getId(), toolName, threadId, toolCallId, resumeEpoch);
            return req;
        }
        ToolApprovalRequest existing = mapper.selectByToolCallId(tenantId, toolCallId);
        if (existing == null) {
            // 冲突却被回查不到：唯一索引与回查条件不一致（如 tenant_id 为 null），属数据异常，必须暴露
            throw new IllegalStateException(
                    "审批单幂等落单冲突但回查失败：tenantId=" + tenantId + ", toolCallId=" + toolCallId);
        }
        log.debug("[APPROVAL] 审批单已存在，幂等命中 id={}, toolCallId={}", existing.getId(), toolCallId);
        return existing;
    }

    /**
     * 是否命中审批：总开关关闭一律 false；否则 高危兜底集 或 tool.requiresApproval()。
     */
    public boolean needsApproval(String toolName, AgentTool tool) {
        if (tool == null) {
            return false;
        }
        if (!props.isEnabled()) {
            return false;
        }
        return highRiskTools().contains(toolName) || tool.requiresApproval();
    }

    /**
     * 同步等待人工结果：仍在调用线程内阻塞，同实例靠 latch 唤醒、跨实例靠兜底轮询收敛。
     * 返回是否放行执行。超时在等待线程内直接收敛为 DENIED（与会话外收敛器双保险）。
     *
     * <p><b>仅 SYNC 通道使用</b>：GRAPH 通道的挂起由框架 checkpoint 承载，没有等待线程，
     * 不得调用本方法（其 latch 也从未注册，会退化为纯轮询并占住线程）。
     *
     * <p><b>注意：本方法未异步化</b>，阻塞的是 Agent 线程（有效并发 4）。latch 只降低 DB 负载
     * 与唤醒延迟，不改变"待审批会占住线程"这一事实，因此不构成开启审批开关的条件。
     */
    public ApprovalVerdict await(Long requestId, String toolName) {
        long deadline = System.currentTimeMillis() + props.getTimeoutSeconds() * 1000L;
        try {
            while (System.currentTimeMillis() < deadline) {
                ToolApprovalRequest row = mapper.selectById(requestId);
                if (row == null) {
                    log.warn("[APPROVAL] 审批单不存在 id={}", requestId);
                    return ApprovalVerdict.deny("审批单不存在");
                }
                if (ToolApprovalStatus.EXECUTED.equals(row.getStatus())) {
                    return ApprovalVerdict.proceed();
                }
                if (ToolApprovalStatus.DENIED.equals(row.getStatus())) {
                    return ApprovalVerdict.deny(row.getResult());
                }
                // 同实例：等 approve/deny 的 countDown，近零延迟；跨实例本实例无 latch，
                // 退回带间隔的兜底轮询（间隔已放宽到 2s，仅为覆盖多实例部署）。
                CountDownLatch latch = waiters.get(requestId);
                if (latch != null) {
                    // 必须带超时：否则误唤醒或始终无人决策时会永久挂死，绕过 timeoutSeconds
                    latch.await(props.getPollIntervalMs(), TimeUnit.MILLISECONDS);
                } else {
                    Thread.sleep(props.getPollIntervalMs());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ApprovalVerdict.deny("等待被中断");
        } finally {
            // latch 的移除由本方法独家负责（approve/deny 只 countDown 不 remove），
            // try 必须包住整个循环，否则提前 return 与超时路径都会留下永久残留条目。
            waiters.remove(requestId);
        }
        // 超时：直接收敛为 DENIED（此时本线程的 latch 已移除，deny 内 countDown 判空跳过，
        // 等待方正是本线程且已放弃，无需唤醒）
        String msg = timeoutMessage(props.getTimeoutSeconds());
        deny(requestId, msg, ToolApprovalMetrics.DECISION_TIMEOUT);
        return ApprovalVerdict.deny(msg);
    }

    /**
     * 批准：基于状态机的原子条件更新。仅 PENDING 单能成功，天然幂等且防并发覆盖。
     *
     * <p>按 {@code approval_mode} 分流（终态不同，不可混用）：
     * <ul>
     *   <li>SYNC：{@code PENDING → EXECUTED}，并唤醒等待线程（线程随后真实执行工具）。</li>
     *   <li>GRAPH：{@code PENDING → APPROVED}，不唤醒任何线程——需整批决策后由新一轮 SSE 请求续跑，
     *       续跑成功才转 {@code EXECUTED}。</li>
     * </ul>
     *
     * @return true 表示本次调用成功把它从 PENDING 更新为对应终态
     */
    public boolean approve(Long id) {
        ToolApprovalRequest current = mapper.selectById(id);
        if (current == null) {
            log.warn("[APPROVAL] 单不存在，忽略 approve id={}", id);
            return false;
        }
        boolean graph = MODE_GRAPH.equals(current.getApprovalMode());
        String target = graph ? ToolApprovalStatus.APPROVED : ToolApprovalStatus.EXECUTED;

        LambdaUpdateWrapper<ToolApprovalRequest> wrapper = new LambdaUpdateWrapper<ToolApprovalRequest>()
                .eq(ToolApprovalRequest::getId, id)
                .eq(ToolApprovalRequest::getStatus, ToolApprovalStatus.PENDING);
        ToolApprovalRequest update = new ToolApprovalRequest();
        update.setStatus(target);
        update.setDecidedAt(LocalDateTime.now());
        int rows = mapper.update(update, wrapper);
        if (rows > 0) {
            metrics.recordDecision(current.getApprovalMode(), ToolApprovalMetrics.DECISION_APPROVED);
            metrics.recordWait(current.getApprovalMode(), current.getRequestedAt(), update.getDecidedAt());
            if (!graph) {
                // GRAPH 单无等待线程，countDown 也无对象，故只在 SYNC 通道唤醒
                wakeUpWaiter(id);
            }
            log.info("[APPROVAL] 已批准 id={}, mode={}, status={}",
                    id, graph ? MODE_GRAPH : MODE_SYNC, target);
            return true;
        }
        log.warn("[APPROVAL] 单已被决策，忽略重复 approve id={}", id);
        return false;
    }

    /**
     * 拒绝：基于状态机的原子条件更新。仅 PENDING 单能成功，天然幂等且防并发覆盖。
     *
     * <p>两条通道终态一致，都是 {@code DENIED}，故不分流；GRAPH 单由整批决策接口调用本方法。
     *
     * @return true 表示本次调用成功把它从 PENDING 更新为 DENIED
     */
    public boolean deny(Long id, String reason) {
        return deny(id, reason, ToolApprovalMetrics.DECISION_REJECTED);
    }

    /**
     * 拒绝的内部实现，按决策类型打点。
     *
     * @param decision {@link ToolApprovalMetrics#DECISION_REJECTED}（人工拒绝）或
     *                 {@link ToolApprovalMetrics#DECISION_TIMEOUT}（超时自动拒绝）。
     *                 超时占比是审批积压的核心告警信号，与人工拒绝混在一起就再也算不出来。
     */
    private boolean deny(Long id, String reason, String decision) {
        // 读一次当前单只为拿 approval_mode 与 requested_at（指标标签与等待时长），
        // 读不到不影响拒绝本身：条件更新仍以 DB 为准。
        ToolApprovalRequest current = mapper.selectById(id);
        LambdaUpdateWrapper<ToolApprovalRequest> wrapper = new LambdaUpdateWrapper<ToolApprovalRequest>()
                .eq(ToolApprovalRequest::getId, id)
                .eq(ToolApprovalRequest::getStatus, ToolApprovalStatus.PENDING);
        ToolApprovalRequest update = new ToolApprovalRequest();
        update.setStatus(ToolApprovalStatus.DENIED);
        update.setResult(reason);
        update.setDecidedAt(LocalDateTime.now());
        int rows = mapper.update(update, wrapper);
        if (rows > 0) {
            String mode = current == null ? null : current.getApprovalMode();
            metrics.recordDecision(mode, decision);
            metrics.recordWait(mode, current == null ? null : current.getRequestedAt(), update.getDecidedAt());
            wakeUpWaiter(id);
            log.info("[APPROVAL] 已拒绝 id={}, reason={}", id, reason);
            return true;
        }
        return false;
    }

    /**
     * 续跑就绪判定 —— <b>全仓唯一实现点</b>（{@code DecideResult.resumeReady} 与
     * {@code ThreadDecision.resumeReady} 都必须调用本方法，禁止各自内联判定式）。
     *
     * <pre>
     * resumeReady = total &gt; 0
     *            &amp;&amp; pending == 0
     *            &amp;&amp; (approved + rejected) == total
     *            &amp;&amp; resume_state IN ('NONE','FAILED')
     *            &amp;&amp; resume_attempts &lt; MAX_RESUME_ATTEMPTS
     * </pre>
     *
     * 其中 {@code approved} 统计 {@code status IN ('APPROVED','EXECUTED')}，
     * {@code rejected} 统计 {@code status='DENIED'}（DB 词汇，对应 API 的 rejected）。
     * <p>全部拒绝也返回 true：{@code validateFeedback} 需要拿到 REJECTED 反馈才能让 graph 走完并
     * 释放线程，不续跑会留下孤儿 checkpoint。
     *
     * <p><b>判定范围限「最新一轮」</b>（{@link #latestRoundRows}）：threadId 是会话级键，历史轮次的单
     * 早已终结，若一并参与判定，旧轮的 {@code resume_attempts}／{@code DONE} 会把新一轮误判为
     * 「重试耗尽」或「已在续跑」，合法的多轮审批永远续不起来。
     */
    public boolean isResumeReady(String threadId) {
        if (threadId == null || threadId.isBlank()) {
            return false;
        }
        List<ToolApprovalRequest> rows =
                mapper.selectByThreadId(TenantContext.getTenantId(), threadId);
        if (rows == null || rows.isEmpty()) {
            return false;
        }
        List<ToolApprovalRequest> roundRows = latestRoundRows(rows);
        int total = roundRows.size();
        int pending = 0;
        int decided = 0;
        for (ToolApprovalRequest row : roundRows) {
            String status = row.getStatus();
            if (ToolApprovalStatus.PENDING.equals(status)) {
                pending++;
            } else if (ToolApprovalStatus.APPROVED.equals(status)
                    || ToolApprovalStatus.EXECUTED.equals(status)
                    || ToolApprovalStatus.DENIED.equals(status)) {
                decided++;
            }
            String resumeState = row.getResumeState();
            // 本轮整批单由抢占 SQL 按 epoch 一起改写，取任一单的状态即可；用「任一单不满足即 false」
            // 兜住异常数据（部分单被单独改写），宁可拒绝续跑也不半续跑。
            if (!RESUME_STATE_NONE.equals(resumeState) && !RESUME_STATE_FAILED.equals(resumeState)) {
                return false;
            }
            Integer attempts = row.getResumeAttempts();
            if (attempts != null && attempts >= maxResumeAttempts()) {
                return false;
            }
        }
        return pending == 0 && decided == total;
    }

    /**
     * GRAPH 通道整批决策：事务内逐单原子更新。
     *
     * <p><b>为什么必须整批</b>：框架 {@code validateFeedback} 要求每个待审批 tool_call 都能匹配到反馈，
     * 缺一即重新挂起并重复落 PENDING 单，逐单审批会陷入「挂起→落单→挂起」的死循环。
     *
     * <p>更新条件带 {@code approval_mode='GRAPH'}：与 SYNC 通道的 {@link #approve}/{@link #deny} 互斥，
     * 即使调用方传入 SYNC 单 id 也不会被本方法改写。
     *
     * @param tenantId  租户 ID（取自请求头，仅作日志与越权兜底）
     * @param threadId  业务键，仅用于日志定位
     * @param decisions 整批决策项，状态用 DB 词汇（{@code APPROVED} / {@code DENIED}）
     * @return 实际更新行数；小于 decisions 数量说明有单已被并发决策，调用方需回查 DB 取真实计数
     */
    @Transactional
    public int decideGraphBatch(Long tenantId, String threadId, List<GraphDecision> decisions) {
        // 决策前读一次整批：只为给指标补 requested_at（算审批等待时长）。
        // 读失败/读不到都不影响决策写入，条件更新仍以 DB 为唯一真相。
        Map<Long, ToolApprovalRequest> beforeById = new HashMap<>();
        try {
            List<ToolApprovalRequest> rows = mapper.selectByThreadId(tenantId, threadId);
            if (rows != null) {
                for (ToolApprovalRequest row : rows) {
                    beforeById.put(row.getId(), row);
                }
            }
        } catch (RuntimeException e) {
            log.warn("[APPROVAL] 整批决策前读取审批单失败，仅影响等待时长指标 threadId={}", threadId, e);
        }
        int updated = 0;
        for (GraphDecision decision : decisions) {
            LambdaUpdateWrapper<ToolApprovalRequest> wrapper = new LambdaUpdateWrapper<ToolApprovalRequest>()
                    .eq(ToolApprovalRequest::getId, decision.id())
                    .eq(ToolApprovalRequest::getStatus, ToolApprovalStatus.PENDING)
                    .eq(ToolApprovalRequest::getApprovalMode, MODE_GRAPH);
            ToolApprovalRequest update = new ToolApprovalRequest();
            update.setStatus(decision.approved() ? ToolApprovalStatus.APPROVED : ToolApprovalStatus.DENIED);
            update.setResult(decision.approved() ? null : decision.reason());
            update.setDecidedAt(LocalDateTime.now());
            int rows = mapper.update(update, wrapper);
            if (rows > 0) {
                metrics.recordDecision(MODE_GRAPH, decision.approved()
                        ? ToolApprovalMetrics.DECISION_APPROVED : ToolApprovalMetrics.DECISION_REJECTED);
                ToolApprovalRequest before = beforeById.get(decision.id());
                metrics.recordWait(MODE_GRAPH,
                        before == null ? null : before.getRequestedAt(), update.getDecidedAt());
            }
            updated += rows;
        }
        log.info("[APPROVAL] GRAPH 整批决策完成 tenantId={} threadId={} 提交={} 更新={}",
                tenantId, threadId, decisions.size(), updated);
        return updated;
    }

    /**
     * 整批决策项。
     *
     * @param id       审批单主键
     * @param approved true=批准，false=拒绝
     * @param reason   拒绝原因（批准时忽略）
     */
    public record GraphDecision(Long id, boolean approved, String reason) {
    }

    /** 续跑重试上限（配置项 {@code approval.max-resume-attempts}，默认 {@link #MAX_RESUME_ATTEMPTS}）。 */
    public int maxResumeAttempts() {
        int configured = props.getMaxResumeAttempts();
        return configured > 0 ? configured : MAX_RESUME_ATTEMPTS;
    }

    /**
     * 唤醒同实例的等待线程。
     * <p>必须判空：审批请求可能打到另一个实例（该实例的 waiters 里没有这个 id），
     * 直接 get().countDown() 会 NPE —— DB 已置为终态但审批接口返回 500。
     * <p>只 countDown 不 remove：移除由 await 的 finally 独家负责。若在此抢先 remove，
     * 尚未进入 latch.await 的等待线程会退回 sleep 兜底，白丢同实例即时唤醒。重复 countDown 幂等。
     */
    private void wakeUpWaiter(Long id) {
        CountDownLatch latch = waiters.get(id);
        if (latch != null) {
            latch.countDown();
        }
    }

    public long getTimeoutSeconds() {
        return props.getTimeoutSeconds();
    }

    private Set<String> highRiskTools() {
        if (props.getHighRiskTools() == null || props.getHighRiskTools().isBlank()) {
            return Set.of();
        }
        return Arrays.stream(props.getHighRiskTools().split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
    }

    /**
     * 审批单入参序列化。出口统一脱敏：入参可能携带密钥，而 args_json 会落库并被审批中心页面渲染。
     * 脱敏只遮盖值、保留键名与结构，否则审批人无法判断该不该放行。
     */
    private String toJson(Map<String, Object> params) {
        try {
            return SensitiveDataRedactor.redact(objectMapper.writeValueAsString(params));
        } catch (JsonProcessingException e) {
            log.warn("参数序列化失败，存原始 toString", e);
            return SensitiveDataRedactor.redact(String.valueOf(params));
        }
    }

    /** 统一超时拒绝文案（附具体阈值秒数） */
    private String timeoutMessage(long seconds) {
        return TIMEOUT_DENY_MSG + "(" + seconds + "s)，已自动拒绝";
    }

    /** 审批等待裁决。 */
    public static final class ApprovalVerdict {
        private final boolean proceed;
        private final String denyMessage;

        private ApprovalVerdict(boolean proceed, String denyMessage) {
            this.proceed = proceed;
            this.denyMessage = denyMessage;
        }

        public static ApprovalVerdict proceed() {
            return new ApprovalVerdict(true, null);
        }

        public static ApprovalVerdict deny(String msg) {
            return new ApprovalVerdict(false, msg);
        }

        public boolean shouldProceed() {
            return proceed;
        }

        public String getDenyMessage() {
            return denyMessage;
        }
    }
}