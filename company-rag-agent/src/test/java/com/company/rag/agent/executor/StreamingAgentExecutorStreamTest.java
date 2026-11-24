package com.company.rag.agent.executor;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.AsyncNodeAction;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.streaming.OutputType;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import com.company.rag.agent.checkpoint.ResumeInputs;
import com.company.rag.agent.approve.ToolApprovalRequest;
import com.company.rag.agent.approve.ToolApprovalService;
import com.company.rag.agent.stream.AgentStreamEvent;
import com.company.rag.agent.stream.AgentStreamEventType;
import com.company.rag.agent.stream.ApprovalFrame;
import com.company.rag.agent.stream.NodeOutputMapper;
import com.company.rag.agent.stream.TenantStreamContext;
import com.company.rag.common.tool.ToolCallRecorder;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import reactor.core.publisher.Flux;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link StreamingAgentExecutor#executeStream} 单测。
 *
 * <p>用同步执行器（{@code Runnable::run}）让池任务在测试线程内跑完，事件先缓冲在 unicast sink
 * 里，订阅时一次性取出，从而可用普通断言校验事件序列，不必与真实线程竞态。
 */
class StreamingAgentExecutorStreamTest {

    private static final String MODEL_NODE = RunnableConfig.AGENT_MODEL_NAME + "react";
    private static final String TOOL_NODE = RunnableConfig.AGENT_TOOL_NAME + "searchKnowledgeBase";
    private static final String AGENT = "react";
    private static final String SESSION_ID = "session-1";
    /** graph 业务键与 sessionId 解耦：sessionId 只作业务字段，不再作 checkpoint 键。 */
    private static final String THREAD_ID = "ag:7:11111111-1111-1111-1111-111111111111";

    private ReactAgent reactAgent;
    private TenantReactAgentProvider tenantReactAgentProvider;
    private CompiledGraph compiledGraph;
    private ToolCallRecorder recorder;
    private SimpleMeterRegistry meterRegistry;
    private ToolApprovalService toolApprovalService;
    private StreamingAgentExecutor executor;

    private final Executor directExecutor = Runnable::run;

    @BeforeEach
    void setUp() {
        reactAgent = mock(ReactAgent.class);
        // 执行器按当前线程租户就近取实例；测试统一返回同一 mock，事件断言不受影响
        tenantReactAgentProvider = mock(TenantReactAgentProvider.class);
        when(tenantReactAgentProvider.agentFor(any())).thenReturn(reactAgent);
        compiledGraph = mock(CompiledGraph.class);
        recorder = mock(ToolCallRecorder.class);
        meterRegistry = new SimpleMeterRegistry();
        toolApprovalService = mock(ToolApprovalService.class);
        executor = new StreamingAgentExecutor(tenantReactAgentProvider, recorder, new NodeOutputMapper(),
                meterRegistry, toolApprovalService);
        when(reactAgent.getAndCompileGraph()).thenReturn(compiledGraph);
        when(recorder.captureToolContext()).thenReturn("ctx");
        when(recorder.usedTool(anyString())).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private static StreamingOutput<Message> frame(String node, Message message, OutputType type) {
        return new StreamingOutput<>(message, node, AGENT, new OverAllState(), type);
    }

    private static StreamingOutput<Message> modelChunk(String text) {
        return frame(MODEL_NODE, new AssistantMessage(text), OutputType.AGENT_MODEL_STREAMING);
    }

    private static StreamingOutput<Message> toolFinished() {
        return frame(TOOL_NODE, new AssistantMessage(""), OutputType.AGENT_TOOL_FINISHED);
    }

    /** 真机形状：ReactAgent 的工具节点名不带工具名后缀，工具名只能来自 message。 */
    private static StreamingOutput<Message> toolFinishedFromBareNode(String toolName) {
        return frame(RunnableConfig.AGENT_TOOL_NAME, ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("c1", toolName, "结果")))
                .build(), OutputType.AGENT_TOOL_FINISHED);
    }

    private static StreamingOutput<Message> modelFinishedWithToolCall(String toolName) {
        return frame(MODEL_NODE, AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", toolName, "{}")))
                .build(), OutputType.AGENT_MODEL_FINISHED);
    }

    private void givenGraphStream(Flux<NodeOutput> stream) {
        when(compiledGraph.stream(anyMap(), any(RunnableConfig.class))).thenReturn(stream);
    }

    private List<AgentStreamEvent> collect(TenantStreamContext ctx, AtomicBoolean cancelled) {
        return executor.executeStream(List.of(new UserMessage("hi")), SESSION_ID, THREAD_ID, null, null,
                cancelled, ctx, directExecutor, 60, 5).collectList().block();
    }

    private TenantStreamContext contextOf(String schema) {
        TenantContext.setSchema(schema);
        TenantContext.setTenantId(7L);
        return TenantStreamContext.captureNow();
    }

    /**
     * 真机形状：工具节点名为裸常量（无后缀）时，TOOL_END 的工具名必须来自 ToolResponseMessage，
     * 且 TOOL_START 由模型轮聚合帧补发，前端才能渲染「执行中 → 已完成」。
     */
    @Test
    void executeStream_bareToolNodeName_emitsToolStartAndEndWithToolName() {
        givenGraphStream(Flux.just(modelFinishedWithToolCall("searchKnowledgeBase"),
                toolFinishedFromBareNode("searchKnowledgeBase"), modelChunk("答")));

        List<AgentStreamEvent> events = collect(contextOf("tenant_a"), new AtomicBoolean(false));

        assertThat(events).extracting(AgentStreamEvent::type).containsExactly(
                AgentStreamEventType.TOOL_START, AgentStreamEventType.TOOL_END,
                AgentStreamEventType.ANSWER_DELTA, AgentStreamEventType.DONE);
        assertThat(events).extracting(AgentStreamEvent::toolName)
                .containsExactly("searchKnowledgeBase", "searchKnowledgeBase", null, null);
    }

    /**
     * TOOL_START 与 TOOL_END 配对时，执行器必须补上真实耗时；无配对开始帧时保持 null 不编造。
     */
    @Test
    void executeStream_pairedToolEvents_fillDurationAndLeaveUnpairedNull() {
        givenGraphStream(Flux.just(modelFinishedWithToolCall("searchKnowledgeBase"),
                toolFinishedFromBareNode("searchKnowledgeBase"),
                toolFinishedFromBareNode("queryDatabase")));

        List<AgentStreamEvent> events = collect(contextOf("tenant_a"), new AtomicBoolean(false));

        assertThat(events).filteredOn(e -> e.type() == AgentStreamEventType.TOOL_END)
                .filteredOn(e -> "searchKnowledgeBase".equals(e.toolName()))
                .allSatisfy(e -> assertThat(e.durationMs()).isNotNull().isGreaterThanOrEqualTo(0L));
        assertThat(events).filteredOn(e -> e.type() == AgentStreamEventType.TOOL_END)
                .filteredOn(e -> "queryDatabase".equals(e.toolName()))
                .allSatisfy(e -> assertThat(e.durationMs()).isNull());
    }

    /**
     * 真机场景：模型一轮发起 3 个同名工具调用，3 个 TOOL_START 必须各自配到 1 个 TOOL_END。
     * 若用单值 Map 记录开始时刻，后一个 START 会覆盖前一个，导致部分 TOOL_END 丢耗时。
     */
    @Test
    void executeStream_sameToolCalledInParallel_fillDurationForEveryCall() {
        givenGraphStream(Flux.just(frame(MODEL_NODE, AssistantMessage.builder().content("")
                        .toolCalls(List.of(
                                new AssistantMessage.ToolCall("c1", "function", "searchKnowledgeBase", "{}"),
                                new AssistantMessage.ToolCall("c2", "function", "searchKnowledgeBase", "{}"),
                                new AssistantMessage.ToolCall("c3", "function", "searchKnowledgeBase", "{}")))
                        .build(), OutputType.AGENT_MODEL_FINISHED),
                toolFinishedFromBareNode("searchKnowledgeBase"),
                toolFinishedFromBareNode("searchKnowledgeBase"),
                toolFinishedFromBareNode("searchKnowledgeBase")));

        List<AgentStreamEvent> events = collect(contextOf("tenant_a"), new AtomicBoolean(false));

        assertThat(events).filteredOn(e -> e.type() == AgentStreamEventType.TOOL_START).hasSize(3);
        assertThat(events).filteredOn(e -> e.type() == AgentStreamEventType.TOOL_END)
                .hasSize(3)
                .allSatisfy(e -> assertThat(e.durationMs()).isNotNull().isGreaterThanOrEqualTo(0L));
    }

    @Test
    void executeStream_normalFlow_emitsToolAndAnswerEventsInOrder() {        givenGraphStream(Flux.just(toolFinished(), modelChunk("你"), modelChunk("好")));

        List<AgentStreamEvent> events = collect(contextOf("tenant_a"), new AtomicBoolean(false));

        assertThat(events).extracting(AgentStreamEvent::type)
                .containsExactly(AgentStreamEventType.TOOL_END,
                        AgentStreamEventType.ANSWER_DELTA,
                        AgentStreamEventType.ANSWER_DELTA,
                        AgentStreamEventType.DONE);
    }

    @Test
    void executeStream_success_doneAnswerIsConcatenatedAnswerDeltas() {
        givenGraphStream(Flux.just(toolFinished(), modelChunk("公司"), modelChunk("制度")));

        List<AgentStreamEvent> events = collect(contextOf("tenant_a"), new AtomicBoolean(false));

        AgentStreamEvent done = events.get(events.size() - 1);
        assertThat(done.type()).isEqualTo(AgentStreamEventType.DONE);
        // DONE 的 answer 必须等于所有 ANSWER_DELTA 拼接，且不含工具轮内容
        assertThat(done.result().getAnswer()).isEqualTo("公司制度");
        assertThat(done.result().isRagUsed()).isTrue();
        assertThat(done.result().getToolContext()).isEqualTo("ctx");
    }

    /**
     * 工具轮只产出 TOOL_END、没有任何 ANSWER_DELTA 时，answer 不能混入工具相关内容；
     * 末轮 FINISHED 帧的整轮全文用于兜底，避免落库空答案。
     */
    @Test
    void executeStream_noAnswerChunks_fallsBackToLastRoundText() {
        givenGraphStream(Flux.just(
                toolFinished(),
                frame(MODEL_NODE, new AssistantMessage("完整答案全文"), OutputType.AGENT_MODEL_FINISHED)));

        List<AgentStreamEvent> events = collect(contextOf("tenant_a"), new AtomicBoolean(false));

        assertThat(events).extracting(AgentStreamEvent::type)
                .containsExactly(AgentStreamEventType.TOOL_END, AgentStreamEventType.DONE);
        assertThat(events.get(1).result().getAnswer()).isEqualTo("完整答案全文");
    }

    @Test
    void executeStream_sourceError_emitsErrorAndNoDone() {
        givenGraphStream(Flux.<NodeOutput>just(modelChunk("半")).concatWith(Flux.error(new IllegalStateException("boom"))));

        List<AgentStreamEvent> events = collect(contextOf("tenant_a"), new AtomicBoolean(false));

        assertThat(events).extracting(AgentStreamEvent::type)
                .containsExactly(AgentStreamEventType.ANSWER_DELTA, AgentStreamEventType.ERROR);
        // 错误路径不得有 DONE：否则 controller 会把半截答案落库
        assertThat(events).noneMatch(e -> e.type() == AgentStreamEventType.DONE);
        assertThat(events.get(1).text()).contains("boom");
        assertThat(meterRegistry.get("rag.agent.stream.error").counter().count()).isEqualTo(1.0);
    }

    @Test
    void executeStream_idleTimeout_emitsTimeoutHintAndNoDone() {
        givenGraphStream(Flux.<NodeOutput>just(modelChunk("半")).concatWith(Flux.never()));

        List<AgentStreamEvent> events = executor.executeStream(
                        List.of(new UserMessage("hi")), SESSION_ID, THREAD_ID, null, null,
                        new AtomicBoolean(false), contextOf("tenant_a"), directExecutor, 1, 5)
                .collectList().block();

        assertThat(events).isNotNull();
        assertThat(events.get(events.size() - 1).type()).isEqualTo(AgentStreamEventType.ERROR);
        assertThat(events.get(events.size() - 1).text()).contains("超时");
        assertThat(events).noneMatch(e -> e.type() == AgentStreamEventType.DONE);
    }

    @Test
    void executeStream_completion_clearsRecorderAndTenantContext() {
        TenantContext.setSchema("tenant_a");
        TenantContext.setTenantId(7L);
        TenantStreamContext ctx = TenantStreamContext.captureNow();
        TenantContext.clear();

        // 在 graph 流被订阅的那一刻读线程上的租户上下文，验证池任务内已恢复
        @SuppressWarnings("unchecked")
        String[] observedSchema = new String[1];
        givenGraphStream(Flux.defer(() -> {
            observedSchema[0] = TenantContext.getSchema();
            return Flux.just(modelChunk("好"));
        }));

        List<AgentStreamEvent> events = executor.executeStream(
                        List.of(new UserMessage("hi")), SESSION_ID, THREAD_ID, null, null,
                        new AtomicBoolean(false), ctx, directExecutor, 60, 5)
                .collectList().block();

        assertThat(events).isNotNull();
        assertThat(observedSchema[0]).isEqualTo("tenant_a");
        verify(recorder).clearRecords();
        // 任务结束后线程上的租户上下文必须清空，防止线程池复用串扰
        assertThat(TenantContext.getSchema()).isNull();
    }

    @Test
    void executeStream_clientCancelled_emitsNoDoneAndStillCleansUp() {
        givenGraphStream(Flux.just(modelChunk("半"), modelChunk("截")));

        // 断开标志在建流前已置位（模拟订阅前客户端已断开）
        List<AgentStreamEvent> events = collect(contextOf("tenant_a"), new AtomicBoolean(true));

        assertThat(events).isNotNull();
        assertThat(events).noneMatch(e -> e.type() == AgentStreamEventType.DONE);
        // 断开不是错误：不发 ERROR，也不计入流内失败计数
        assertThat(events).noneMatch(e -> e.type() == AgentStreamEventType.ERROR);
        assertThat(meterRegistry.find("rag.agent.stream.error").counter()).isNull();
        verify(recorder).clearRecords();
    }

    @Test
    void executeStream_poolSaturated_throwsFromMethodCallNotFromSubscription() {
        givenGraphStream(Flux.just(modelChunk("好")));
        Executor rejectingExecutor = task -> {
            throw new RejectedExecutionException("pool saturated");
        };

        assertThatThrownBy(() -> executor.executeStream(List.of(new UserMessage("hi")), SESSION_ID, THREAD_ID,
                null, null, new AtomicBoolean(false), contextOf("tenant_a"), rejectingExecutor, 60, 5))
                .isInstanceOf(RejectedExecutionException.class);
        // 建流阶段失败不属于流内失败，不应产生 ERROR 计数
        assertThat(meterRegistry.find("rag.agent.stream.error").counter()).isNull();
    }

    @Test
    void executeStream_passesGraphInputAndThreadId() {
        givenGraphStream(Flux.just(modelChunk("好")));
        List<Message> messages = List.of(new UserMessage("公司报销政策"));

        collect(contextOf("tenant_a"), new AtomicBoolean(false), messages);

        ArgumentCaptor<Map<String, Object>> inputs = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<RunnableConfig> config = ArgumentCaptor.forClass(RunnableConfig.class);
        verify(compiledGraph).stream(inputs.capture(), config.capture());
        assertThat(inputs.getValue().get("messages")).isEqualTo(messages);
        assertThat(inputs.getValue().get(OverAllState.DEFAULT_INPUT_KEY)).isEqualTo("公司报销政策");
        assertThat(config.getValue().threadId()).contains(THREAD_ID);
        // 工具节点跑在 graph 框架线程上，租户快照必须经 metadata 传给 ToolCallback，
        // 否则工具内检索报「未设置租户上下文」、审计缺 tenant_id
        assertThat(config.getValue().metadata(TenantContextSnapshot.METADATA_KEY).orElse(null))
                .isInstanceOf(TenantContextSnapshot.class);
    }

    private List<AgentStreamEvent> collect(TenantStreamContext ctx, AtomicBoolean cancelled,
                                           List<Message> messages) {
        return executor.executeStream(messages, SESSION_ID, THREAD_ID, null, null,
                cancelled, ctx, directExecutor, 60, 5).collectList().block();
    }

    // ---------------- 挂起（审批门）链路 ----------------

    /** 构造框架挂起帧，参数为 LLM 原始明文。 */
    private static InterruptionMetadata interruption(String id, String tool, String rawArgs) {
        return interruption(new String[][]{{id, tool, rawArgs}});
    }

    /** 一轮挂起 = 一帧多个 ToolFeedback（框架把整批待审批工具放在同一帧里）。 */
    private static InterruptionMetadata interruption(String[][] feedbacks) {
        InterruptionMetadata.Builder builder = InterruptionMetadata.builder()
                .nodeId(RunnableConfig.AGENT_TOOL_NAME);
        for (String[] f : feedbacks) {
            builder.addToolFeedback(InterruptionMetadata.ToolFeedback.builder()
                    .id(f[0]).name(f[1]).arguments(f[2]).build());
        }
        return builder.build();
    }

    /** 桩：落单返回指定 id 的审批单。 */
    private void givenPersistedRequestIds(Long... ids) {
        List<ToolApprovalRequest> saved = new java.util.ArrayList<>();
        for (Long id : ids) {
            ToolApprovalRequest req = new ToolApprovalRequest();
            req.setId(id);
            saved.add(req);
        }
        when(toolApprovalService.createGraphRequests(anyList(), anyString(), anyString(), anyString()))
                .thenReturn(saved);
    }

    /**
     * spec §7-19①：挂起轮必须以 SUSPENDED 收尾，不得静默发 DONE。
     * DONE 是「本轮结束、可落库」的信号，误发会把「我要调用某工具」这类半截答案写进会话历史。
     */
    @Test
    void executeStream_interruptionFrame_finishesWithSuspendedAndNoDone() {
        givenGraphStream(Flux.just(modelChunk("我"), interruption("c1", "queryDatabase", "{\"sql\":\"select 1\"}")));
        givenPersistedRequestIds(101L);

        List<AgentStreamEvent> events = collect(contextOf("tenant_a"), new AtomicBoolean(false));

        assertThat(events.get(events.size() - 1).type()).isEqualTo(AgentStreamEventType.SUSPENDED);
        assertThat(events).noneMatch(e -> e.type() == AgentStreamEventType.DONE);
        assertThat(events).noneMatch(e -> e.type() == AgentStreamEventType.ERROR);
        assertThat(events.get(events.size() - 1).threadId()).isEqualTo(THREAD_ID);
    }

    /**
     * spec §7-19③：APPROVAL_REQUIRED 恰好一条，且 requestIds 与 frames 同序等长 ——
     * 前端按下标把审批单 id 绑到卡片，错位会把批准打到别的工具上。
     */
    @Test
    void executeStream_interruptionFrame_emitsSingleApprovalRequiredWithAlignedRequestIds() {
        givenGraphStream(Flux.just(interruption(new String[][]{
                {"c1", "queryDatabase", "{\"sql\":\"select 1\"}"},
                {"c2", "deleteDocument", "{\"docId\":\"7\"}"}})));
        givenPersistedRequestIds(101L, 102L);

        List<AgentStreamEvent> events = collect(contextOf("tenant_a"), new AtomicBoolean(false));

        List<AgentStreamEvent> approvals = events.stream()
                .filter(e -> e.type() == AgentStreamEventType.APPROVAL_REQUIRED)
                .toList();
        assertThat(approvals).hasSize(1);
        assertThat(approvals.get(0).requestIds()).containsExactly("101", "102");
        assertThat(approvals.get(0).frames()).hasSize(approvals.get(0).requestIds().size());
        assertThat(approvals.get(0).threadId()).isEqualTo(THREAD_ID);
    }

    /** 落单必须带 threadId 与本轮原始 query，否则续跑找不到 checkpoint、也拿不到用户原话。 */
    @Test
    void executeStream_interruptionFrame_persistsWithThreadIdAndOriginalQuery() {
        givenGraphStream(Flux.just(interruption("c1", "queryDatabase", "{\"sql\":\"select 1\"}")));
        givenPersistedRequestIds(101L);

        collect(contextOf("tenant_a"), new AtomicBoolean(false), List.of(new UserMessage("帮我查订单")));

        ArgumentCaptor<List<ApprovalFrame>> frames = ArgumentCaptor.forClass(List.class);
        verify(toolApprovalService).createGraphRequests(frames.capture(),
                org.mockito.ArgumentMatchers.eq(SESSION_ID),
                org.mockito.ArgumentMatchers.eq(THREAD_ID),
                org.mockito.ArgumentMatchers.eq("帮我查订单"));
        assertThat(frames.getValue()).extracting(ApprovalFrame::toolCallId).containsExactly("c1");
    }

    /**
     * spec §7-26：一次挂起后 threadId 在五处必须取值完全相同。
     *
     * <p>续跑靠 threadId 反查 checkpoint 与审批单，任一处被改写（如误用 sessionId、或落单时
     * 重新生成）都会让续跑「查得到单但读不到 checkpoint」，且编译期与运行期都不报错。
     * 本用例覆盖链路内的四处（① RunnableConfig ② 落单 thread_id ③ APPROVAL_REQUIRED
     * ④ SUSPENDED）；第五处 {@code resumeThreadId} 由 web 层
     * {@code ChatControllerResumeHttpTest} 断言原值进入 {@code ResumeCommand.threadId()}。
     *
     * <p>刻意用 {@code ag:{tenantId}:{UUID}} 现场生成的值而非类常量，才能同时守住格式：
     * 白名单正则在 {@code ToolApprovalController}，前端会原样回传该值。
     */
    @Test
    void executeStream_suspension_keepsSameThreadIdAcrossAllFivePlaces() {
        String generatedThreadId = "ag:7:" + java.util.UUID.randomUUID();
        givenGraphStream(Flux.just(interruption("c1", "queryDatabase", "{\"sql\":\"select 1\"}")));
        givenPersistedRequestIds(101L);

        List<AgentStreamEvent> events = executor.executeStream(List.of(new UserMessage("查订单")), SESSION_ID,
                generatedThreadId, null, null, new AtomicBoolean(false), contextOf("tenant_a"),
                directExecutor, 60, 5).collectList().block();

        ArgumentCaptor<RunnableConfig> config = ArgumentCaptor.forClass(RunnableConfig.class);
        ArgumentCaptor<String> persistedThreadId = ArgumentCaptor.forClass(String.class);
        verify(compiledGraph).stream(anyMap(), config.capture());
        verify(toolApprovalService).createGraphRequests(anyList(), org.mockito.ArgumentMatchers.eq(SESSION_ID),
                persistedThreadId.capture(), org.mockito.ArgumentMatchers.eq("查订单"));
        AgentStreamEvent approvalRequired = events.stream()
                .filter(e -> e.type() == AgentStreamEventType.APPROVAL_REQUIRED).findFirst().orElseThrow();
        AgentStreamEvent suspended = events.get(events.size() - 1);

        String configThreadId = config.getValue().threadId().orElseThrow();
        assertThat(configThreadId).contains(generatedThreadId);
        assertThat(persistedThreadId.getValue()).isEqualTo(generatedThreadId);
        assertThat(approvalRequired.threadId()).isEqualTo(generatedThreadId);
        assertThat(suspended.threadId()).isEqualTo(generatedThreadId);
        // 五处同值的同时必须落在 ag:{tenantId}:{UUID} 形状内，否则前端回传值会在
        // decide/resume 入口的白名单校验处被拒（正则本体在 ToolApprovalController，
        // 其与生产生成值的一致性由 web 层 ToolApprovalControllerTest 守）
        assertThat(generatedThreadId).matches("^ag:\\d{1,19}:[0-9a-fA-F-]{36}$");
    }

    /**
     * 边界：挂起帧没有待审批项（框架契约被破坏）时必须以 ERROR 收场。
     * 若放过，前端会收到一条空白审批卡 + SUSPENDED，该轮永远等不到决策。
     */
    @Test
    void executeStream_interruptionFrameWithoutFrames_emitsErrorAndNoSuspended() {
        givenGraphStream(Flux.just(InterruptionMetadata.builder()
                .nodeId(RunnableConfig.AGENT_TOOL_NAME).build()));

        List<AgentStreamEvent> events = collect(contextOf("tenant_a"), new AtomicBoolean(false));

        assertThat(events).extracting(AgentStreamEvent::type)
                .containsExactly(AgentStreamEventType.ERROR);
        assertThat(events.get(0).text()).contains("待审批");
        verify(toolApprovalService, never()).createGraphRequests(anyList(), anyString(), anyString(), anyString());
    }

    /**
     * 异常：落单失败（DB 不可用）必须降级为 ERROR 且不发 SUSPENDED。
     * 此时事件尚未发出，前端不会出现「卡片已渲染、单据不存在」的悬空状态。
     */
    @Test
    void executeStream_persistFails_emitsErrorAndNoSuspended() {
        givenGraphStream(Flux.just(interruption("c1", "queryDatabase", "{\"sql\":\"select 1\"}")));
        when(toolApprovalService.createGraphRequests(anyList(), anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("db down"));

        List<AgentStreamEvent> events = collect(contextOf("tenant_a"), new AtomicBoolean(false));

        assertThat(events).noneMatch(e -> e.type() == AgentStreamEventType.APPROVAL_REQUIRED);
        assertThat(events).noneMatch(e -> e.type() == AgentStreamEventType.SUSPENDED);
        assertThat(events.get(events.size() - 1).type()).isEqualTo(AgentStreamEventType.ERROR);
    }

    /** 挂起轮仍要清理 ThreadLocal 与工具记录：池线程复用不能串租户。 */
    @Test
    void executeStream_suspended_stillCleansUp() {
        givenGraphStream(Flux.just(interruption("c1", "queryDatabase", "{}")));
        givenPersistedRequestIds(101L);

        collect(contextOf("tenant_a"), new AtomicBoolean(false));

        verify(recorder).clearRecords();
        assertThat(TenantContext.getTenantId()).isNull();
    }

    /**
     * §7-29：resume 分支<b>不注入 messages</b> 的精确断言（{@code StreamingAgentExecutor.graphStream} 分叉）。
     *
     * <p>P18（{@code AgentApprovalResumeProbeTest}）只证「传入 state 的 messages 条数不翻倍」，
     * 本例补 spec §7-29 要求的两点：① resume 分支<b>根本没走</b> {@code graph.stream(inputs, config)}，
     * 即不存在 {@code inputs.put("messages", ...)} 的注入通道（若误走首次分支，messages 会被请求侧
     * 列表整体替换）；② checkpoint 里的 {@code DEFAULT_INPUT_KEY} 未被置空——挂起落单与续跑落库
     * 都靠它兜底原始 query。
     *
     * <p>防御侧（spec「误传空列表历史不被清空」）：本例入口刻意传 {@code List.of()} 作 messages，
     * 断言 state 内历史仍是 checkpoint 原样两条，证明 resume 链路的对话历史唯一来源是 checkpoint。
     */
    @Test
    void executeStream_resumeBranch_neverInjectsMessages_andKeepsCheckpointHistoryIntact() throws Exception {
        // 真图 + MemorySaver：graphStream 的 resume 分支要从 graph.compileConfig 取 saver 读 checkpoint，
        // 纯 mock 的 CompiledGraph 走不通这条链路，只能像 P18 一样用真图 spy
        MemorySaver saver = new MemorySaver();
        RunnableConfig resumeConfig = RunnableConfig.builder().threadId(THREAD_ID).build();
        UserMessage first = new UserMessage("帮我发布 3 号服务");
        AssistantMessage last = new AssistantMessage("我要调用发布工具");
        saver.put(resumeConfig, Checkpoint.builder()
                .state(Map.of("messages", List.of(first, last),
                        OverAllState.DEFAULT_INPUT_KEY, "帮我发布 3 号服务"))
                .nodeId("model")
                .nextNodeId(StateGraph.END)
                .build());
        CompiledGraph realGraph = new StateGraph(() -> {
            Map<String, KeyStrategy> strategies = new HashMap<>();
            strategies.put("messages", new AppendStrategy());
            return strategies;
        })
                .addNode("model", AsyncNodeAction.node_async(state -> Map.of()))
                .addEdge(StateGraph.START, "model")
                .addEdge("model", StateGraph.END)
                .compile(CompileConfig.builder()
                        .saverConfig(SaverConfig.builder().register(saver).build())
                        .build());
        CompiledGraph graph = spy(realGraph);
        when(reactAgent.getAndCompileGraph()).thenReturn(graph);

        // 误传空 messages：resume 链路不得使用它，历史必须原样来自 checkpoint
        executor.executeStream(List.of(), SESSION_ID, THREAD_ID, resumeConfig,
                new ResumeInputs(Map.of()), new AtomicBoolean(false), contextOf("tenant_a"),
                directExecutor, 60, 5).collectList().block();

        // ① 精确分叉断言：resume 分支不得调用首次链路的 graph.stream(inputs, config)——
        //    该调用是 inputs.put("messages",...) 与 DEFAULT_INPUT_KEY 注入的唯一入口
        verify(graph, never()).stream(anyMap(), any(RunnableConfig.class));

        ArgumentCaptor<OverAllState> fedState = ArgumentCaptor.forClass(OverAllState.class);
        verify(graph).streamFromInitialNode(fedState.capture(), any(RunnableConfig.class));

        // ② append 键不得进基座：框架拿到 state 后还会把 checkpoint 合并一遍
        //    （resume 分支 initializeFromResume 的 input(checkpoint.getState())，首次分支 getInitialState 同理），
        //    AppendStrategy 不去重，基座预置即整段历史翻倍并被写回库。基座里必须一个 messages 都没有。
        assertThat((List<?>) fedState.getValue().value("messages").orElse(List.of())).isEmpty();
        // ③ 非 append 键只能靠基座带过去：框架的合并只处理已登记策略的键，未登记键会被静默丢弃
        assertThat(fedState.getValue().value(OverAllState.DEFAULT_INPUT_KEY).orElse(null))
                .isEqualTo("帮我发布 3 号服务");
        // ④ 历史由框架合并且只合并一次：跑完后库内 messages 仍与挂起时逐条相等
        Checkpoint afterResume = saver.get(resumeConfig).orElseThrow();
        assertThat(afterResume.getState().get("messages")).isEqualTo(List.of(first, last));
    }
}
