package com.company.rag.agent.executor;

import com.company.rag.agent.approve.ToolApprovalService;
import com.company.rag.agent.checkpoint.ResumeInputs;
import com.company.rag.agent.service.AgentResult;
import com.company.rag.agent.stream.AgentStreamEvent;
import com.company.rag.agent.stream.AgentStreamEventType;
import com.company.rag.agent.stream.ApprovalFrame;
import com.company.rag.agent.stream.NodeOutputMapper;
import com.company.rag.agent.stream.TenantStreamContext;
import com.company.rag.common.tool.ToolCallRecorder;
import com.company.rag.common.tool.ToolCallRecord;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.exception.GraphRunnerException;
import io.micrometer.context.ContextSnapshot;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 流式 Agent 执行器
 *
 * 封装 ReactAgent 的调用，提供：
 * 1. 统一的调用接口
 * 2. 增强的错误处理和日志记录
 * 3. 流式执行入口（走 graph 层的 CompiledGraph.stream）
 *
 * 注意：ReactAgent 自身不暴露 stream()，流式入口在
 * {@code reactAgent.getCompiledGraph().stream(inputs, config)}。
 *
 * @author AI Assistant
 * @since 2026-08-30
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StreamingAgentExecutor {

    private final TenantReactAgentProvider tenantReactAgentProvider;

    private final ToolCallRecorder recorder;

    private final NodeOutputMapper nodeOutputMapper;

    private final MeterRegistry meterRegistry;

    /** 挂起帧整批落单（GRAPH 通道）；执行器只消费已脱敏的 ApprovalFrame。 */
    private final ToolApprovalService toolApprovalService;

    /**
     * 执行 Agent 调用（使用 ReactAgent）
     *
     * @param messages 消息列表
     * @return Agent 执行结果
     * @throws GraphRunnerException Agent 执行异常
     */
    public AgentResult execute(List<Message> messages) throws GraphRunnerException {
        log.info("[AGENT-EXEC] 开始执行 Agent 调用");

        try {
            // 按当前线程租户取实例：不同租户的工具集（含自建工作流）互不可见，
            // 实例由 TenantAgentCache 缓存，同租户复用
            Long tenantId = TenantContext.getTenantId();
            ReactAgent reactAgent = tenantReactAgentProvider.agentFor(tenantId);
            // 工具节点跑在 graph 框架线程上，ThreadLocal 租户上下文跟不过去，
            // 统一通过 RunnableConfig metadata 把快照显式传给 ToolCallback。
            // threadId 必须每轮唯一：saver 是构建期冻结的，缺省 threadId 会让框架落到
            // 固定的 `$default` 线程，第二次调用即从上一轮 checkpoint 恢复 state，
            // 而 state 里的 messages 反序列化成 LinkedHashMap，在
            // AgentLlmNode#renderTemplatedUserMessage 处 ClassCastException
            AssistantMessage response = reactAgent.call(messages, configWithTenantSnapshot(newAgentThreadId(tenantId)));
            String content = response != null ? response.getText() : "";

            log.info("[AGENT-EXEC] Agent 调用完成，响应长度={}", content.length());

            String toolContext = recorder.captureToolContext();
            // 判断本次是否执行过 RAG 检索（searchKnowledgeBase），供在线评估据此过滤：
            // 仅对真实检索过的回答评估 faithfulness，避免无上下文的普通回复被误判为 0 分。
            boolean ragUsed = recorder.usedTool("searchKnowledgeBase");
            // 取工具明细供上层输出 tools=[...] 日志；必须在清理前（ThreadLocal 线程内）取值
            List<ToolCallRecord> toolRecords = recorder.getAndClearRecords();
            return AgentResult.builder()
                    .answer(content)
                    .toolContext(toolContext)
                    .ragUsed(ragUsed)
                    .toolRecords(toolRecords)
                    .build();
        } catch (GraphRunnerException e) {
            log.error("[AGENT-EXEC] Agent 执行失败 | error={}", e.getMessage(), e);
            throw e;
        } catch (Exception e) {
            log.error("[AGENT-EXEC] Agent 调用异常 | error={}", e.getMessage(), e);
            throw new GraphRunnerException("Agent 调用失败：" + e.getMessage(), e);
        } finally {
            // 清理当前工作线程的工具调用记录，避免线程池复用时记录跨请求残留（串号/泄漏）
            recorder.clearRecords();
        }
    }

    /**
     * 流式执行 Agent 调用，返回 SSE 事件流。
     *
     * <p><b>池满异常从本方法调用本身同步抛出</b>（{@code RejectedExecutionException}），
     * 不是在订阅时 —— 任务在返回 Flux 之前就提交，调用方才能把它降级成统一响应体。
     * 这也是不使用 {@code subscribeOn} 的原因：一旦延迟到订阅时提交，SSE 响应头已写出，
     * 拒绝异常无法再转成业务错误响应。
     *
     * <p><b>整条流的消费封闭在池任务内部</b>，用顺序代码而非 Reactor 终止回调收尾：
     * {@code ToolCallRecorder} 与 {@code TenantContext} 都是 ThreadLocal，只有在同一个
     * 线程栈内从头跑到尾，才能可靠地取到工具上下文并清理上下文。用 {@code doFinally}
     * 组装 DONE 事件则会被 Reactor 丢弃（上游已发出 onComplete）。
     *
     * @param messages           完整消息列表（历史 + 当前用户消息）；resume 链路不使用，state 由 checkpoint 重建
     * @param sessionId          会话 ID，仅作业务字段（落库与审批单），<b>不再作 checkpoint 业务键</b>
     * @param threadId           本轮 graph 业务键（{@code ag:{tenantId}:{UUID}}），首次链路在入口生成
     * @param baseConfig         外部构造的运行配置；首次链路传 {@code null}，由此处兜底构造
     * @param resumeInputs       resume 链路的 state 重建载体；首次链路传 {@code null}
     * @param cancelled          客户端断开标志，由下游取消时置位
     * @param ctx                请求线程捕获的租户 / 观测上下文快照
     * @param streamExecutor     流式专用线程池（与阻塞超时池分离）
     * @param idleTimeoutSeconds 相邻事件最大间隔，治「模型 hang 住但连接不断」
     * @param overallTimeoutMinutes 整条流的时间上限
     * @return SSE 事件流，末事件为 DONE（成功）/ SUSPENDED（挂起待审批）/ ERROR（失败）
     */
    public Flux<AgentStreamEvent> executeStream(List<Message> messages,
                                                String sessionId,
                                                String threadId,
                                                RunnableConfig baseConfig,
                                                ResumeInputs resumeInputs,
                                                AtomicBoolean cancelled,
                                                TenantStreamContext ctx,
                                                Executor streamExecutor,
                                                long idleTimeoutSeconds,
                                                long overallTimeoutMinutes) {
        // 首次链路（baseConfig == null）在此兜底构造：configWithTenantSnapshot 是 private，
        // Controller/Service 都无法调用；resume 链路的 config 已带 addHumanFeedback 与 DB 重建快照。
        // 必须在提交池任务之前构造：captureNow() 依赖请求线程的租户上下文。
        RunnableConfig effectiveConfig = baseConfig != null ? baseConfig : configWithTenantSnapshot(threadId);

        Sinks.Many<AgentStreamEvent> sink = Sinks.many().unicast().onBackpressureBuffer();
        // 先提交再返回：池满时此处当场抛 RejectedExecutionException，调用方仍可返回业务错误
        streamExecutor.execute(() -> runStream(sink, messages, sessionId, threadId, effectiveConfig,
                resumeInputs, cancelled, ctx, idleTimeoutSeconds, overallTimeoutMinutes));
        return sink.asFlux();
    }

    /**
     * 池任务主体：在同一条线程内恢复上下文 → 消费 graph 流 → 取值 → 清理。
     *
     * <p>绝不向调用方抛异常（I4）：SSE 响应头已写出，异常穿透到全局异常处理器会往
     * 已提交的响应里写 JSON，产生脏帧。
     */
    private void runStream(Sinks.Many<AgentStreamEvent> sink,
                           List<Message> messages,
                           String sessionId,
                           String threadId,
                           RunnableConfig config,
                           ResumeInputs resumeInputs,
                           AtomicBoolean cancelled,
                           TenantStreamContext ctx,
                           long idleTimeoutSeconds,
                           long overallTimeoutMinutes) {
        try (ContextSnapshot.Scope ignored = ctx.snapshot().setThreadLocals()) {
            restoreTenantContext(ctx);

            StringBuilder answer = new StringBuilder();
            // 末轮 AGENT_MODEL_FINISHED 的整轮全文，仅在累加结果为空时兜底
            AtomicReference<String> lastRoundText = new AtomicReference<>();
            // 工具开始时间（纳秒）：mapper 必须无状态，跨帧状态只能由池任务用局部变量承载。
            // 同名工具可并行/重复调用，故按 FIFO 队列配对：一个 TOOL_START 恰好被一个 TOOL_END 消费，
            // 避免用单值 Map 时后一个 START 覆盖前一个、导致部分 TOOL_END 丢掉耗时。
            Map<String, Deque<Long>> toolStartNanos = new HashMap<>();
            // 本轮原始 query：与 graphStream 的 DEFAULT_INPUT_KEY 同源取值（不重复解析）。
            // 挂起落单时写入 query_text，续跑落库依赖它；resume 链路 messages 为空，取值为空串，
            // 再次挂起的新单靠首轮单的 query_text 兜住（AgentApprovalResumeService 取首个非空值）
            String query = lastUserText(messages);
            // 本轮出现过挂起帧则以 SUSPENDED 收尾：web 层据此不落库半截答案、前端转入决策轮询
            AtomicBoolean suspended = new AtomicBoolean(false);

            Flux<NodeOutput> graphStream = graphStream(messages, config, resumeInputs);

            graphStream
                    .doOnNext(output -> {
                        String roundText = nodeOutputMapper.roundFinishedText(output);
                        if (roundText != null && !roundText.isBlank()) {
                            lastRoundText.set(roundText);
                        }
                    })
                    .flatMapIterable(nodeOutputMapper::map)
                    .doOnNext(event -> {
                        if (cancelled.get()) {
                            throw new CancellationException("client disconnected");
                        }
                        if (event.type() == AgentStreamEventType.ANSWER_DELTA && event.text() != null) {
                            answer.append(event.text());
                        }
                        // 挂起帧必须先整批落单再发射：审批单 id 是前端唯一决策入参，
                        // 且落单失败必须让整轮以 ERROR 收场，不能出现「卡片已渲染、单据不存在」
                        AgentStreamEvent toEmit = event.type() == AgentStreamEventType.APPROVAL_REQUIRED
                                ? persistApprovalsAndRebuild(event, sessionId, threadId, query, ctx)
                                : fillToolDuration(event, toolStartNanos);
                        if (event.type() == AgentStreamEventType.APPROVAL_REQUIRED) {
                            suspended.set(true);
                        }
                        // unicast sink 在客户端断开后返回 FAIL_CANCELLED，据此终止上游消费，
                        // 避免模型继续为已断开的连接产出 token
                        Sinks.EmitResult emitResult = sink.tryEmitNext(toEmit);
                        if (emitResult == Sinks.EmitResult.FAIL_CANCELLED) {
                            cancelled.set(true);
                            throw new CancellationException("client disconnected");
                        }
                    })
                    .timeout(Duration.ofSeconds(idleTimeoutSeconds))
                    // 取消信号继续向外抛，交给下面的 catch 处理（不发 ERROR 事件）
                    .onErrorResume(e -> e instanceof CancellationException
                            ? Flux.error(e)
                            : Flux.error(new StreamFailure(e)))
                    .blockLast(Duration.ofMinutes(overallTimeoutMinutes));

            // 走到这里说明整条流正常终止；任何失败都已被上面的 blockLast 抛出，
            // 由 catch 降级为 ERROR 事件，因此错误路径天然不会发出 DONE（不落库半截答案）
            if (suspended.get()) {
                // 挂起收尾：不发 DONE、不带 DONE 载荷。DONE 是「本轮结束、可落库」的信号，
                // 挂起轮的答案只到「我要调用某工具」为止，落库会污染会话历史。
                sink.tryEmitNext(AgentStreamEvent.suspended(threadId));
            } else {
                sink.tryEmitNext(AgentStreamEvent.done(buildResult(answer, lastRoundText.get())));
            }
            sink.tryEmitComplete();
        } catch (CancellationException e) {
            // 客户端断开：不发 ERROR 也不发 DONE，controller 据「无 DONE」不落库
            log.info("[STREAM] 客户端已断开，终止流式输出 | sessionId={}", sessionId);
            sink.tryEmitComplete();
        } catch (Exception e) {
            emitStreamError(sink, unwrap(e));
            sink.tryEmitComplete();
        } finally {
            // 必须在池线程内、清理前取值（ThreadLocal）；清理防止线程池复用串扰
            recorder.clearRecords();
            TenantContext.clear();
        }
    }

    /**
     * 挂起帧整批落单，并用落库后的审批单 id 重建事件。
     *
     * <p>{@link NodeOutputMapper} 产出挂起帧时 requestIds 为空、threadId 为 null ——
     * 审批单 id 只有落库后才存在，故补全职责留在执行器。重建后的事件与 mapper 原事件
     * 保持 frames / threadId 语义一致，仍是「本轮唯一一条」APPROVAL_REQUIRED。
     *
     * <p><b>为什么落单前要临时铺租户上下文</b>：挂起帧由 graph 内部调度线程（{@code boundedElastic}）
     * 发射，那条线程既不是请求线程也不是 {@code runStream} 的池线程，{@code TenantContext} 为空。
     * 此时直接落单会得到 {@code tenant_id=null}（DDL 为 NOT NULL，且 RLS 按
     * {@code tenant_id = current_tenant_id()} 过滤），整轮挂起当场失败。故用本轮 {@code ctx}
     * 显式补齐 tenantId/userId/schema，落单结束<b>精确还原原值</b>——该线程跨请求复用，
     * 单向 clear 或残留都会造成跨租户串号。
     *
     * @throws IllegalStateException 挂起帧缺失待审批列表（框架契约被破坏，落单无从进行）
     */
    private AgentStreamEvent persistApprovalsAndRebuild(AgentStreamEvent event,
                                                        String sessionId,
                                                        String threadId,
                                                        String query,
                                                        TenantStreamContext ctx) {
        List<ApprovalFrame> frames = event.frames();
        if (frames == null || frames.isEmpty()) {
            throw new IllegalStateException("挂起帧缺少待审批列表，无法落单：threadId=" + threadId);
        }
        Map<String, Object> previous = captureTenantContext();
        try {
            restoreTenantContext(ctx);
            List<String> requestIds = toolApprovalService
                    .createGraphRequests(frames, sessionId, threadId, query)
                    .stream()
                    .map(req -> String.valueOf(req.getId()))
                    .toList();
            return AgentStreamEvent.approvalRequired(requestIds, frames, threadId);
        } finally {
            restoreTenantContext(previous);
        }
    }

    /** 取当前线程租户上下文原值，供 {@link #restoreTenantContext(Map)} 还原。 */
    private static Map<String, Object> captureTenantContext() {
        Map<String, Object> values = new HashMap<>();
        values.put("tenantId", TenantContext.getTenantId());
        values.put("tenantCode", TenantContext.getTenantCode());
        values.put("userId", TenantContext.getUserId());
        values.put("schema", TenantContext.getSchema());
        values.put("sessionId", TenantContext.getSessionId());
        return values;
    }

    /** 按原值逐字段还原租户上下文：原本为 null 的字段写回 null，避免复用线程残留脏值。 */
    private static void restoreTenantContext(Map<String, Object> previous) {
        TenantContext.setTenantId((Long) previous.get("tenantId"));
        TenantContext.setTenantCode((String) previous.get("tenantCode"));
        TenantContext.setUserId((Long) previous.get("userId"));
        TenantContext.setSchema((String) previous.get("schema"));
        TenantContext.setSessionId((String) previous.get("sessionId"));
    }

    /**
     * 组装 DONE 事件载荷。三个取值都依赖 ThreadLocal，必须在池线程内调用。
     *
     * <p>{@code answer} 以累加的增量帧为主口径；若整条流一帧未发（例如模型只在
     * FINISHED 帧给出全文），用末轮全文兜底，避免落库空答案。
     */
    private AgentResult buildResult(StringBuilder answer, String lastRoundText) {
        String text = answer.length() > 0 ? answer.toString() : (lastRoundText != null ? lastRoundText : "");
        return AgentResult.builder()
                .answer(text)
                .toolContext(recorder.captureToolContext())
                // 工具名与阻塞链路 execute() 完全一致，保证两条链路评估口径相同
                .ragUsed(recorder.usedTool("searchKnowledgeBase"))
                .build();
    }

    /**
     * 为工具事件补全耗时：TOOL_START 记录起始时刻，TOOL_END 回填与起始时刻的差值。
     *
     * <p>graph 帧本身不带耗时与状态，只有在本类持有的跨帧局部计时上才能测得；
     * 找不到配对的开始时刻（例如客户端在中途重连、或框架漏发模型轮聚合帧）时保持
     * {@code durationMs} 为 null，不编造数值。
     */
    private AgentStreamEvent fillToolDuration(AgentStreamEvent event, Map<String, Deque<Long>> toolStartNanos) {
        if (event.type() == AgentStreamEventType.TOOL_START && event.toolName() != null) {
            toolStartNanos.computeIfAbsent(event.toolName(), k -> new ArrayDeque<>())
                    .addLast(System.nanoTime());
            return event;
        }
        if (event.type() != AgentStreamEventType.TOOL_END || event.toolName() == null) {
            return event;
        }
        Deque<Long> starts = toolStartNanos.get(event.toolName());
        Long startNanos = starts == null ? null : starts.pollFirst();
        if (startNanos == null) {
            return event;
        }
        return AgentStreamEvent.toolEnd(event.toolName(),
                Duration.ofNanos(System.nanoTime() - startNanos).toMillis(), event.status());
    }

    /**
     * 构造 graph 输入并启动流。
     *
     * <p><b>两条链路的 inputs 语义必须分叉</b>：
     * <ul>
     *   <li>首次链路（{@code resumeInputs == null}）：注入请求消息与末条用户文本，走
     *       {@code graph.stream(inputs, config)}，内部经 {@code stateCreate} 建立 state。</li>
     *   <li>resume 链路：<b>不得注入 messages</b>——对话历史只能来自 checkpoint，若在此覆盖
     *       会把历史清空。改为从 checkpoint 重建 state 后走
     *       {@link CompiledGraph#streamFromInitialNode}（跳过 {@code stateCreate}）。</li>
     * </ul>
     */
    private Flux<NodeOutput> graphStream(List<Message> messages, RunnableConfig config,
                                         ResumeInputs resumeInputs) {
        // 就近按当前线程租户取实例：与阻塞链路同源（此处线程已在 runStream 内恢复租户上下文），
        // 不能提前在请求线程取，否则拿到的可能是别的租户实例
        ReactAgent reactAgent = tenantReactAgentProvider.agentFor(TenantContext.getTenantId());

        // 必须用 getAndCompileGraph()：ReactAgent.getCompiledGraph() 只读字段不做懒加载，
        // 而框架只在 call()/asNode() 内部才编译图。阻塞链路先跑过才会有值，
        // 冷启动直接走流式就会拿到 null。
        CompiledGraph graph = reactAgent.getAndCompileGraph();
        if (graph == null) {
            throw new IllegalStateException("ReactAgent 编译图不可用，无法流式执行");
        }

        if (resumeInputs == null) {
            Map<String, Object> inputs = new HashMap<>();
            inputs.put("messages", messages);
            inputs.put(OverAllState.DEFAULT_INPUT_KEY, lastUserText(messages));
            return graph.stream(inputs, config);
        }

        // resume 链路：saver 从同一个 graph 上取，保证「谁编译的图、谁提供 checkpoint」，
        // 不会跨租户串 saver；本类不持有 saver 字段，也不改构造器
        BaseCheckpointSaver saver = graph.compileConfig.checkpointSaver()
                .orElseThrow(() -> new IllegalStateException("图未配置 checkpointSaver，无法续跑"));
        Checkpoint checkpoint = saver.get(config)
                .orElseThrow(() -> new IllegalStateException("checkpoint 已过期或不存在"));
        // rebuild 全链路只调用一次：state 构造点唯一，避免两处构造产生不一致
        OverAllState state = resumeInputs.rebuild(checkpoint, graph.getKeyStrategyMap());
        return graph.streamFromInitialNode(state, config);
    }

    /**
     * 首次链路的运行配置：threadId 用本轮生成的 graph 业务键，metadata 携带当前线程的租户快照。
     *
     * <p>metadata 会被框架原样放进 {@code ToolContext} 交给工具执行线程，
     * 是自定义 {@code TenantContext} 唯一能穿透 graph 内部调度线程的通道。
     */
    private RunnableConfig configWithTenantSnapshot(String threadId) {
        return RunnableConfig.builder()
                .threadId(threadId)
                .addMetadata(TenantContextSnapshot.METADATA_KEY, TenantContextSnapshot.captureNow())
                .build();
    }

    /**
     * 阻塞链路每轮新建的 graph 业务键，格式与流式链路一致（{@code ag:{tenantId}:{UUID}}）。
     *
     * <p>为什么不能省：saver 是构建期冻结的，缺省 threadId 时框架会落到固定的
     * {@code $default} 线程，第二次调用即从上一轮 checkpoint 恢复 state；state 里的
     * messages 反序列化成 {@code LinkedHashMap}，在
     * {@code AgentLlmNode#renderTemplatedUserMessage} 处必然 ClassCastException。
     * 每轮唯一键让阻塞链路天然不复用历史 checkpoint，与流式链路口径对齐。
     *
     * <p>命名带 {@code ag:} 前缀，孤儿 checkpoint 回收任务（{@code CheckpointReclaimJob}）
     * 才能按 {@code thread_name LIKE 'ag:%'} 兜底清理。
     */
    private String newAgentThreadId(Long tenantId) {
        return "ag:" + (tenantId == null ? "0" : tenantId) + ":" + java.util.UUID.randomUUID();
    }

    /**
     * 取末条 UserMessage 的文本作为 graph 的 input；无 UserMessage 时返回空串（不抛）。
     */
    private String lastUserText(List<Message> messages) {
        if (messages == null) {
            return "";
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage userMessage) {
                return userMessage.getText() != null ? userMessage.getText() : "";
            }
        }
        return "";
    }

    private void restoreTenantContext(TenantStreamContext ctx) {
        if (ctx.schema() != null) {
            TenantContext.setSchema(ctx.schema());
        }
        if (ctx.tenantId() != null) {
            TenantContext.setTenantId(ctx.tenantId());
        }
        if (ctx.userId() != null) {
            TenantContext.setUserId(ctx.userId());
        }
        if (ctx.tenantCode() != null) {
            TenantContext.setTenantCode(ctx.tenantCode());
        }
        if (ctx.sessionId() != null) {
            TenantContext.setSessionId(ctx.sessionId());
        }
    }

    /**
     * 流内失败统一降级为 ERROR 事件 + 流正常结束：绝不抛给全局异常处理器。
     */
    private void emitStreamError(Sinks.Many<AgentStreamEvent> sink, Throwable cause) {
        meterRegistry.counter("rag.agent.stream.error").increment();
        log.error("[STREAM] 流式执行失败，降级为 ERROR 事件 | error={}", cause.getMessage(), cause);
        sink.tryEmitNext(AgentStreamEvent.error(describe(cause)));
    }

    /**
     * 超时给用户可执行的提示语，其余错误透出原始信息。
     */
    private String describe(Throwable cause) {
        if (isTimeout(cause)) {
            return "回答生成超时，请简化问题或减少工具调用后重试。";
        }
        return "系统繁忙，请稍后重试：" + cause.getMessage();
    }

    private boolean isTimeout(Throwable cause) {
        for (Throwable t = cause; t != null; t = t.getCause()) {
            if (t instanceof TimeoutException) {
                return true;
            }
            // blockLast(Duration) 超时抛 IllegalStateException("Timeout on blocking read...")
            if (t instanceof IllegalStateException && t.getMessage() != null
                    && t.getMessage().startsWith("Timeout on blocking read")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解开 {@link StreamFailure} 与 Reactor 对受检异常的包装，拿到原始异常用于日志与文案。
     */
    private Throwable unwrap(Exception e) {
        if (e instanceof StreamFailure && e.getCause() != null) {
            return e.getCause();
        }
        return e;
    }

    /**
     * 流内失败的包装标记：Reactor 的 {@code onErrorResume} 之后仍会以信号形式传播受检异常，
     * 用包装类把它变成运行时异常，同时保留原始异常供上层还原文案。
     */
    private static class StreamFailure extends RuntimeException {
        StreamFailure(Throwable cause) {
            super(cause);
        }
    }
}
