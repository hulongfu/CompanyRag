package com.company.rag.agent.approve;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.AsyncNodeAction;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.company.rag.agent.checkpoint.ResumeInputs;
import com.company.rag.agent.config.ApprovalProperties;
import com.company.rag.agent.executor.StreamingAgentExecutor;
import com.company.rag.agent.executor.TenantReactAgentProvider;
import com.company.rag.agent.service.RagAgentService;
import com.company.rag.agent.stream.AgentStreamEvent;
import com.company.rag.agent.stream.AgentStreamEventType;
import com.company.rag.agent.stream.NodeOutputMapper;
import com.company.rag.agent.stream.TenantStreamContext;
import com.company.rag.common.tool.ToolCallRecorder;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.tenant.mapper.TenantMapper;
import com.company.rag.tenant.model.Tenant;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B 组 P0 探针（spec §8 第 7~10 步：P14 / P15 / P16 / P17）。
 *
 * <p>与 A 组（{@code AgentFrameworkHooksProbeTest}）的分工：A 组验框架原生能力（挂起、恢复、
 * saver 钩子、执行 ID），可在改造前跑；本组四项断言的是<b>本项目改造后才存在的契约</b>
 * （{@code AgentApprovalResumeService}、{@code ResumeCommand}、{@code ResumeStream}、
 * {@code executeStream} 的新增参数），因此随 Task 5 实现首次转绿。
 *
 * <p>四项各自的防线（对应 spec §10 的 R1~R4）：
 * <ul>
 *   <li>P14 —— 首次链路 {@code RunnableConfig} 无人构造 / resume 侧 {@code ctx} 用错工厂</li>
 *   <li>P15 —— state 构造点出现第二处（Service 图省事自己调 graph）</li>
 *   <li>P16 —— {@code query} 是死字段，续跑落库 query 恒空</li>
 *   <li>P17 —— {@code saver} 无来源（编译期才炸，易被误判为签名改造没做完）</li>
 * </ul>
 */
class AgentApprovalResumeProbeTest {

    private static final String THREAD_ID = "ag:1001:11111111-1111-1111-1111-111111111111";
    private static final Long TENANT_ID = 1001L;
    private static final Long REQUESTER_USER_ID = 42L;
    private static final String SESSION_ID = "sess-probe";
    private static final String QUERY = "帮我把 3 号服务发布到生产";

    /** 审批操作人的身份：resume 时请求线程持有的是这个身份，绝不允许进续跑链路。 */
    private static final Long APPROVER_USER_ID = 999L;
    private static final Long APPROVER_TENANT_ID = 2002L;

    private final Executor directExecutor = Runnable::run;

    // ---------------- P14：首次链路 config 构造与 ctx 归属 ----------------

    /**
     * P14 ①②③④：普通对话（非 resume）的 config 必须抵达 {@code graph.stream}，
     * threadId 与业务键一致，metadata 带齐 5 个业务键，ctx 是 {@code captureNow()} 产物。
     *
     * <p>防 R1：{@code configWithTenantSnapshot} 是 private，Controller/Service 都调不到，
     * 兜底构造点若被删掉，普通对话就没有 checkpoint、挂起后永远无法 resume，且编译期不报错。
     */
    @Test
    void p14_firstRunConfigReachesGraphWithFullTenantSnapshot() throws Exception {
        TenantContext.setTenantId(TENANT_ID);
        TenantContext.setTenantCode("acme");
        TenantContext.setUserId(REQUESTER_USER_ID);
        TenantContext.setSchema("tenant_acme");
        TenantContext.setSessionId(SESSION_ID);

        CompiledGraph graph = mock(CompiledGraph.class);
        when(graph.stream(anyMap(), any(RunnableConfig.class))).thenReturn(Flux.empty());
        StreamingAgentExecutor executor = executorWith(graph);
        TenantStreamContext ctx = TenantStreamContext.captureNow();

        List<AgentStreamEvent> events = executor.executeStream(
                List.of(new org.springframework.ai.chat.messages.UserMessage("你好")),
                SESSION_ID, THREAD_ID, null, null, new AtomicBoolean(false), ctx,
                directExecutor, 60, 5).collectList().block();

        ArgumentCaptor<RunnableConfig> captor = ArgumentCaptor.forClass(RunnableConfig.class);
        verify(graph).stream(anyMap(), captor.capture());
        RunnableConfig config = captor.getValue();

        Map<String, Object> metadata = config.metadata().orElseThrow();
        assertNotNull(metadata.get(TenantContextSnapshot.METADATA_KEY),
                "P14①：首次链路 config 必须携带租户快照，否则 saver 与工具线程拿不到租户上下文");
        assertEquals(THREAD_ID, config.threadId().orElseThrow(),
                "P14②：threadId 必须是 Controller 生成的 ag:{tenantId}:{UUID}，与审批单一致");

        TenantContextSnapshot snapshot = (TenantContextSnapshot) metadata.get(TenantContextSnapshot.METADATA_KEY);
        assertEquals(TENANT_ID, snapshot.getTenantId());
        assertEquals("acme", snapshot.getTenantCode());
        assertEquals(REQUESTER_USER_ID, snapshot.getUserId());
        assertEquals("tenant_acme", snapshot.getSchema());
        assertEquals(SESSION_ID, snapshot.getSessionId());

        // ④ 首次链路的 ctx 就是请求线程 captureNow() 的产物（resume 侧的对照组）
        assertEquals(TENANT_ID, ctx.tenantId());
        assertEquals("tenant_acme", ctx.schema());
        assertEquals(REQUESTER_USER_ID, ctx.userId());
        assertNotNull(events);
        assertEquals(AgentStreamEventType.DONE, events.get(events.size() - 1).type());
    }

    /**
     * P14 ⑤：resume 链路的 {@code ctx} 必须由 {@code forResume(snapshot)} 构造，
     * 其 {@code userId} 等于审批单 {@code requester_user_id}。
     *
     * <p>防 R4：{@code captureNow()} 与 {@code forResume()} 同类型同签名，写错<b>编译通过且无运行期报错</b>，
     * 后果是续跑产生的工具记录与落库对话归属到审批人。本用例故意把请求线程设成审批人身份来区分两者。
     */
    @Test
    void p14_resumeContextComesFromForResumeNotCaptureNow() {
        // 请求线程持有的是「审批操作人」身份：若 Service 误用 captureNow()，下面两个断言必红
        TenantContext.setTenantId(APPROVER_TENANT_ID);
        TenantContext.setTenantCode("other");
        TenantContext.setUserId(APPROVER_USER_ID);
        TenantContext.setSchema("tenant_other");
        TenantContext.setSessionId("approver-session");

        StreamingAgentExecutor executor = mock(StreamingAgentExecutor.class);
        when(executor.executeStream(anyList(), any(), any(), any(), any(ResumeInputs.class), any(), any(),
                any(), anyLong(), anyLong())).thenReturn(Flux.empty());

        resumeService(executor).resume(new ResumeCommand(THREAD_ID, TENANT_ID, REQUESTER_USER_ID,
                new AtomicBoolean(false)));

        ArgumentCaptor<TenantStreamContext> captor = ArgumentCaptor.forClass(TenantStreamContext.class);
        verify(executor).executeStream(anyList(), any(), any(), any(), any(ResumeInputs.class), any(),
                captor.capture(), any(), anyLong(), anyLong());
        TenantStreamContext ctx = captor.getValue();

        assertEquals(REQUESTER_USER_ID, ctx.userId(),
                "P14⑤：resume 的 ctx.userId 必须是原发起人，取成审批人会让工具记录与落库归属错位");
        assertEquals(SESSION_ID, ctx.sessionId());
        assertEquals(TENANT_ID, ctx.tenantId());
        assertEquals("tenant_acme", ctx.schema());
        assertFalse(APPROVER_USER_ID.equals(ctx.userId()));
    }

    // ---------------- P15：state 构造点单一性 ----------------

    /**
     * P15：续跑期间 {@code saver.get(rc)} / {@code ResumeInputs.rebuild(...)} /
     * {@code graph.streamFromInitialNode(...)} 各恰好 1 次，且 SSE 事件流与 DONE 未被绕过。
     *
     * <p>防 R3：Service 若图省事自己调 graph，会绕过 {@code runStream} 的事件流、idle/overall 超时
     * 与 DONE 事件产出（落库挂在 Controller 的 DONE 回调上），表现为「能跑完但前端收不到任何事件、
     * 答案不落库」。三处调用点用真图 + spy 逐一计数。
     */
    @Test
    void p15_stateConstructionHappensExactlyOnceInsideGraphStream() throws Exception {
        CountingSaver saver = new CountingSaver(new MemorySaver());
        RunnableConfig resumeConfig = RunnableConfig.builder().threadId(THREAD_ID).build();
        saver.put(resumeConfig, Checkpoint.builder()
                .state(Map.of("messages", List.of()))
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

        TenantContext.setTenantId(TENANT_ID);
        TenantContext.setSchema("tenant_acme");

        // ResumeInputs 是 record（final），本模块 MockMaker 为 subclass 模式无法桩化。
        // rebuild 夹在 saver.get 与 graph.streamFromInitialNode 之间且无分支，故用
        // 「读 1 次 + 调 1 次 + 源码调用点唯一」三重锁定推出「rebuild 恰好执行 1 次」。
        ResumeInputs resumeInputs = new ResumeInputs(Map.of());
        StreamingAgentExecutor executor = executorWith(graph);
        TenantStreamContext ctx = TenantStreamContext.captureNow();

        List<AgentStreamEvent> events = executor.executeStream(List.of(), SESSION_ID, THREAD_ID,
                resumeConfig, resumeInputs, new AtomicBoolean(false), ctx, directExecutor, 60, 5)
                .collectList().block();

        // checkpoint 读取用委托 saver 做运行时计数（MemorySaver.get 是 final，spy 拦不住）
        String executorSource = Files.readString(Path.of(
                "src/main/java/com/company/rag/agent/executor/StreamingAgentExecutor.java"));
        String serviceSource = Files.readString(Path.of(
                "src/main/java/com/company/rag/agent/approve/AgentApprovalResumeService.java"));
        assertEquals(1, saver.graphStreamGetCount(),
                "P15①：本项目读取 checkpoint 必须恰好一次，实际调用栈=" + saver.firstGraphStreamGetStack());
        assertTrue(saver.firstGraphStreamGetStack().contains("graphStream"),
                "P15④：checkpoint 读取必须发生在 graphStream 内，实际=" + saver.firstGraphStreamGetStack());
        verify(graph, times(1)).streamFromInitialNode(any(OverAllState.class), any(RunnableConfig.class));
        // rebuild 的唯一调用点在 executor 内，Service 侧不得出现第二个 state 构造点
        assertEquals(1, occurrences(executorSource, "resumeInputs.rebuild("),
                "P15：state 构造点必须唯一，executor 内 rebuild 只能出现一次");
        assertEquals(0, occurrences(serviceSource, ".rebuild("),
                "P15：resume Service 不得自己构造 state，否则绕过 runStream");
        assertEquals(0, occurrences(serviceSource, "streamFromInitialNode("),
                "P15：resume Service 不得直连 graph");

        assertNotNull(events);
        assertFalse(events.isEmpty(), "P15：resume 必须走 runStream 产出 SSE 事件，不得直连 graph");
        assertEquals(AgentStreamEventType.DONE, events.get(events.size() - 1).type(),
                "P15：DONE 事件必须产出，否则 Controller 的落库回调永不触发");
    }

    // ---------------- P16：query 传递闭环（写入侧 + 传递侧） ----------------

    /**
     * P16：① 挂起时 {@code query_text} 落的是本轮用户原始输入（写入侧）；
     * ② {@code resume(...)} 返回的 {@code ResumeStream} 把该值原样带到 web 层（传递侧）。
     *
     * <p>防 R1（v3.7）：query 只能来自 DB。落库侧（{@code saveConversation}）在 rag/web 模块，
     * 本探针 classpath 上没有该 Bean，故只断言写入 + 传递两段，落库侧由 §7-27 在完整链路验证。
     */
    @Test
    void p16_queryTextRoundTripsFromDatabaseIntoResumeStream() {
        ToolApprovalRequestMapper writeMapper = mock(ToolApprovalRequestMapper.class);
        when(writeMapper.insertIgnoreConflict(any(ToolApprovalRequest.class))).thenReturn(1);
        TenantContext.setTenantId(TENANT_ID);
        TenantContext.setUserId(REQUESTER_USER_ID);

        new ToolApprovalService(writeMapper, new ApprovalProperties(),
                        new ToolApprovalMetrics(new SimpleMeterRegistry()))
                .createGraphRequest("execute", Map.of("command", "deploy"), SESSION_ID, "call-1", THREAD_ID, QUERY);

        ArgumentCaptor<ToolApprovalRequest> written = ArgumentCaptor.forClass(ToolApprovalRequest.class);
        verify(writeMapper).insertIgnoreConflict(written.capture());
        assertEquals(QUERY, written.getValue().getQueryText(), "P16①：挂起时必须落原始 query");

        // 传递侧：把刚写库的 query 作为 DB 读回值，断言它能穿过 Service 抵达 web 层可见的 ResumeStream
        ToolApprovalRequest readBack = written.getValue();
        readBack.setStatus(ToolApprovalStatus.APPROVED);
        StreamingAgentExecutor executor = mock(StreamingAgentExecutor.class);
        when(executor.executeStream(anyList(), any(), any(), any(), any(ResumeInputs.class), any(), any(),
                any(), anyLong(), anyLong())).thenReturn(Flux.empty());
        AgentApprovalResumeService service = resumeService(executor, List.of(readBack));

        ResumeStream stream = service.resume(new ResumeCommand(THREAD_ID, TENANT_ID, REQUESTER_USER_ID,
                new AtomicBoolean(false)));

        assertNotNull(stream.queryText(), "P16②：queryText 不得为 null，否则续跑落库的 user 消息为空");
        assertEquals(QUERY, stream.queryText());
        assertEquals(SESSION_ID, stream.sessionId());
        assertEquals(REQUESTER_USER_ID, stream.requesterUserId());
        assertNotNull(stream.snapshot());
    }

    // ---------------- P17：saver 可达性 ----------------

    /**
     * P17：{@code graph.compileConfig.checkpointSaver()} 非空、与注册进图的是同一实例，
     * 且 {@code saver.get(rc)} 对刚挂起的 threadId 返回非空。
     *
     * <p>防 R2：{@code StreamingAgentExecutor} 没有 saver 字段，文档里的 {@code saver.get(rc)}
     * 若无来源则编译不过；而编译失败在实施时极易被误判成「签名改造没做完」而反复返工。
     */
    @Test
    void p17_saverIsReachableFromCompileConfigAndSameInstanceAsRegistered() throws Exception {
        BaseCheckpointSaver registered = new MemorySaver();
        RunnableConfig config = RunnableConfig.builder().threadId(THREAD_ID).build();
        registered.put(config, Checkpoint.builder()
                .state(Map.of("messages", List.of()))
                .nodeId("model")
                .nextNodeId(StateGraph.END)
                .build());

        CompiledGraph graph = new StateGraph(() -> {
            Map<String, KeyStrategy> strategies = new HashMap<>();
            strategies.put("messages", new AppendStrategy());
            return strategies;
        })
                .addNode("model", AsyncNodeAction.node_async(state -> Map.of()))
                .addEdge(StateGraph.START, "model")
                .addEdge("model", StateGraph.END)
                .compile(CompileConfig.builder()
                        .saverConfig(SaverConfig.builder().register(registered).build())
                        .build());

        Optional<BaseCheckpointSaver> reachable = graph.compileConfig.checkpointSaver();
        assertTrue(reachable.isPresent(), "P17：compileConfig.checkpointSaver() 为空则续跑无 checkpoint 来源");
        assertSame(registered, reachable.get(), "P17：取到的 saver 必须是注册进图的同一实例，不得另起一份");
        assertTrue(reachable.get().get(config).isPresent(), "P17：刚挂起的 threadId 必须能读回 checkpoint");

        // saver 的唯一来源是 graph：executor 不得新增 saver 字段，否则破坏 ReactAgent.builder().saver(...) 单一路径
        String executorSource = Files.readString(
                Path.of("src/main/java/com/company/rag/agent/executor/StreamingAgentExecutor.java"));
        assertTrue(executorSource.contains("compileConfig.checkpointSaver()"),
                "P17：executor 必须从 graph.compileConfig 取 saver");
        assertTrue(!executorSource.contains("private final BaseCheckpointSaver"),
                "P17：executor 不得持有 saver 字段");

        // AgentFactory 必须真的把 saver 挂进 ReactAgent，否则上面取到的是空 Optional
        String factorySource = Files.readString(
                Path.of("src/main/java/com/company/rag/agent/config/AgentFactory.java"));
        assertTrue(factorySource.contains(".saver(saver)"),
                "P17：AgentFactory 必须通过 ReactAgent.builder().saver(...) 注册 saver");
    }

    // ---------------- P18：resume 真路径 messages 不翻倍（spec §7-28） ----------------

    /**
     * P18（§7-28）：resume 真路径的两条断言——
     * ① 喂给 {@code streamFromInitialNode} 的基座 <b>不得含 append 键</b>（messages 为空）；
     * ② 续跑跑完写回 checkpoint 的 messages 与挂起前<b>条数完全相等</b>（不是「≥」）且末条同一条。
     *
     * <p>为什么两条都要：翻倍来自「基座预置了 checkpoint 的 messages，框架又
     * {@code input(checkpoint.getState())} 合并一遍」，{@code AppendStrategy} 允许重复且不去重。
     * 只断言②抓不到「本轮没有新增消息所以看不出翻倍」；只断言①抓不到框架侧的二次合并。
     * 翻倍是<b>静默错误</b>——断言「不丢失」会通过，模型只是把历史重复读一遍，编译期与运行期
     * 都不报错，只有等值断言能抓到。
     */
    @Test
    void p18_resumePathFeedsCheckpointMessagesWithoutDoubling() throws Exception {
        MemorySaver saver = new MemorySaver();
        RunnableConfig resumeConfig = RunnableConfig.builder().threadId(THREAD_ID).build();
        org.springframework.ai.chat.messages.UserMessage first =
                new org.springframework.ai.chat.messages.UserMessage("帮我发布 3 号服务");
        org.springframework.ai.chat.messages.AssistantMessage last =
                new org.springframework.ai.chat.messages.AssistantMessage("我要调用发布工具");
        List<Object> checkpointMessages = List.of(first, last);
        saver.put(resumeConfig, Checkpoint.builder()
                .state(Map.of("messages", checkpointMessages))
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

        TenantContext.setTenantId(TENANT_ID);
        TenantContext.setSchema("tenant_acme");
        TenantStreamContext ctx = TenantStreamContext.captureNow();

        executorWith(graph).executeStream(List.of(), SESSION_ID, THREAD_ID, resumeConfig,
                new ResumeInputs(Map.of()), new AtomicBoolean(false), ctx, directExecutor, 60, 5)
                .collectList().block();

        ArgumentCaptor<OverAllState> stateCaptor = ArgumentCaptor.forClass(OverAllState.class);
        verify(graph).streamFromInitialNode(stateCaptor.capture(), any(RunnableConfig.class));
        List<?> fedMessages = (List<?>) stateCaptor.getValue().value("messages").orElse(List.of());

        assertTrue(fedMessages.isEmpty(),
                "§7-28：append 键不得进基座，checkpoint 历史由框架合并；基座有 messages 即被追加两遍，实际="
                        + fedMessages);

        List<?> persistedMessages = (List<?>) saver.get(resumeConfig).orElseThrow()
                .getState().get("messages");
        assertEquals(checkpointMessages.size(), persistedMessages.size(),
                "§7-28：续跑写回库的 messages 条数必须与挂起时完全相等，翻倍说明基座非空");
        assertEquals(last, persistedMessages.get(persistedMessages.size() - 1),
                "§7-28：末条必须仍是挂起前最后一条，否则历史被截断或替换");
    }

    // ---------------- 夹具 ----------------

    /** 用真图 + 同步执行器构造执行器：除 graph 外全部真实，保证 runStream 链路不被替换。 */
    private StreamingAgentExecutor executorWith(CompiledGraph graph) {
        ReactAgent reactAgent = mock(ReactAgent.class);
        when(reactAgent.getAndCompileGraph()).thenReturn(graph);
        TenantReactAgentProvider provider = mock(TenantReactAgentProvider.class);
        when(provider.agentFor(any())).thenReturn(reactAgent);
        ToolCallRecorder recorder = mock(ToolCallRecorder.class);
        when(recorder.captureToolContext()).thenReturn("ctx");
        when(recorder.usedTool(anyString())).thenReturn(true);
        return new StreamingAgentExecutor(provider, recorder, new NodeOutputMapper(), new SimpleMeterRegistry(),
                mock(ToolApprovalService.class));
    }

    /** 组装一个只 mock 掉 I/O 依赖的续跑服务，熔断器用真注册表避免桩化记账。 */
    private AgentApprovalResumeService resumeService(StreamingAgentExecutor executor) {
        return resumeService(executor, List.of(approvedRow()));
    }

    private AgentApprovalResumeService resumeService(StreamingAgentExecutor executor,
                                                     List<ToolApprovalRequest> rows) {
        CircuitBreakerRegistry registry = mock(CircuitBreakerRegistry.class);
        CircuitBreaker breaker = mock(CircuitBreaker.class);
        when(registry.circuitBreaker("rag-agent")).thenReturn(breaker);
        when(breaker.tryAcquirePermission()).thenReturn(true);
        when(breaker.getCircuitBreakerConfig()).thenReturn(CircuitBreakerConfig.ofDefaults());

        ToolApprovalRequestMapper mapper = mock(ToolApprovalRequestMapper.class);
        when(mapper.selectByThreadId(TENANT_ID, THREAD_ID)).thenReturn(rows);
        when(mapper.claimResume(any(), anyString(), any(), anyInt(), anyInt())).thenReturn(1);

        ToolApprovalService approvalService = mock(ToolApprovalService.class);
        when(approvalService.isResumeReady(THREAD_ID)).thenReturn(true);
        when(approvalService.maxResumeAttempts()).thenReturn(3);

        RagAgentService ragAgentService = mock(RagAgentService.class);
        when(ragAgentService.getStreamExecutorPool()).thenReturn(mock(ExecutorService.class));
        when(ragAgentService.getStreamIdleTimeoutSeconds()).thenReturn(180L);
        when(ragAgentService.getAgentTimeoutMinutes()).thenReturn(5);

        TenantMapper tenantMapper = mock(TenantMapper.class);
        Tenant tenant = new Tenant();
        tenant.setId(TENANT_ID);
        tenant.setTenantCode("acme");
        tenant.setSchemaName("tenant_acme");
        when(tenantMapper.selectById(TENANT_ID)).thenReturn(tenant);

        return new AgentApprovalResumeService(registry, executor, mapper, approvalService,
                ragAgentService, tenantMapper, mock(ToolCallRecorder.class),
                new ToolApprovalMetrics(new SimpleMeterRegistry()));
    }

    private static ToolApprovalRequest approvedRow() {
        ToolApprovalRequest row = new ToolApprovalRequest();
        row.setTenantId(TENANT_ID);
        row.setThreadId(THREAD_ID);
        row.setToolCallId("call-1");
        row.setToolName("execute");
        row.setArgsJson("{\"command\":\"deploy\"}");
        row.setSessionId(SESSION_ID);
        row.setRequesterUserId(REQUESTER_USER_ID);
        row.setStatus(ToolApprovalStatus.APPROVED);
        row.setQueryText(QUERY);
        return row;
    }

    /**
     * 委托式计数 saver。
     *
     * <p>不能用 {@code spy(new MemorySaver())}：框架里 {@code get/put/list/release} 全是
     * {@code public final}，Mockito 拦不住 final 方法，verify 会直接落到真实实现上
     * （表现为「计数为 0」甚至 NPE）。委托包装既能计数，又完整复用内存实现。
     */
    static final class CountingSaver implements BaseCheckpointSaver {

        private final MemorySaver delegate;
        private final List<String> getStacks = new CopyOnWriteArrayList<>();

        CountingSaver(MemorySaver delegate) {
            this.delegate = delegate;
        }

        /** @return 由 {@code graphStream} 发起的 checkpoint 读取次数（框架内部读取不计入） */
        int graphStreamGetCount() {
            return (int) getStacks.stream().filter(s -> s.contains("graphStream")).count();
        }

        String firstGraphStreamGetStack() {
            return getStacks.stream().filter(s -> s.contains("graphStream")).findFirst().orElse("<none>");
        }

        @Override
        public Optional<Checkpoint> get(RunnableConfig config) {
            getStacks.add(stackFrames());
            return delegate.get(config);
        }

        @Override
        public RunnableConfig put(RunnableConfig config, Checkpoint checkpoint) throws Exception {
            return delegate.put(config, checkpoint);
        }

        @Override
        public Collection<Checkpoint> list(RunnableConfig config) {
            return delegate.list(config);
        }

        @Override
        public Tag release(RunnableConfig config) throws Exception {
            return delegate.release(config);
        }

        /** 调用栈的类名#方法名序列，用于判定读取点位于 graphStream 内。 */
        private static String stackFrames() {
            return Stream.of(new Throwable().getStackTrace())
                    .map(frame -> frame.getClassName() + "#" + frame.getMethodName())
                    .limit(12)
                    .reduce("", (left, right) -> left + " -> " + right);
        }
    }

    /** 统计源码片段出现次数，用于锁定「调用点唯一」这类结构性约束。 */
    private static int occurrences(String source, String needle) {
        int count = 0;
        for (int i = source.indexOf(needle); i >= 0; i = source.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @BeforeEach
    void setUp() {
        TenantContext.clear();
    }
}
