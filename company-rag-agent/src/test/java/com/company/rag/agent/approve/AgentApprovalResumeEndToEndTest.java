package com.company.rag.agent.approve;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.hip.HumanInTheLoopHook;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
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
import com.company.rag.tenant.mapper.TenantMapper;
import com.company.rag.tenant.model.Tenant;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 审批续跑端到端闭环（spec §7-2 / §7-3 / §7-5）。
 *
 * <p>与既有测试的分工：单测桩掉了 Mapper 与 graph，只验单个类的分支；本类把
 * <b>真 graph（HITL 挂起）+ 真 {@code MemorySaver} + 真 {@code StreamingAgentExecutor}
 * + 真 {@code ToolApprovalService} + 真 {@code AgentApprovalResumeService}</b> 串成一条链路，
 * 只把「DB」换成内存审批单表。要防的是各环节单测都绿、拼起来却跑不通的接缝问题：
 * 挂起帧落单 → 决策 → {@code resumeReady} → 反馈重建 → checkpoint 续跑 → 工具执行 → 终态回填。
 *
 * <p>Docker 不可用，故不用 testcontainers：内存表逐条复刻 {@code ToolApprovalRequestMapper}
 * 各 SQL 的<b>语义</b>（幂等冲突、整批抢占、{@code CASE WHEN} 回填、条件更新）。fake 的条件匹配
 * 从 wrapper 的真实 SQL 片段解析列名，遇到未覆盖的列直接抛异常，宁可红也不静默放宽条件。
 *
 * <p>§7-5 只覆盖 resume 侧：decide 与 decision 两接口的跨租户拒绝已由
 * {@code ToolApprovalControllerTest}（{@code approve_rejectsWhenTenantMismatch} 等）在 web 层守住。
 */
class AgentApprovalResumeEndToEndTest {

    private static final Long TENANT_A = 1001L;
    private static final Long TENANT_B = 2002L;
    private static final Long REQUESTER_USER_ID = 42L;
    private static final String SESSION_ID = "sess-e2e";
    private static final String QUERY = "帮我把 3 号服务发布到生产";
    private static final String TOOL_NAME = "deployService";
    private static final String FINAL_ANSWER = "发布已完成";
    private static final String DENY_REASON = "生产发布需先提变更单";
    private static final String RESUME_NONE = "NONE";
    private static final String RESUME_DONE = "DONE";
    private static final String RESUME_FAILED = "FAILED";
    private static final String RESUME_RUNNING = "RUNNING";

    private InMemoryApprovalStore store;
    private ScriptedChatModel model;
    private AtomicInteger toolHits;
    /** 工具实际执行的入参序列：§7-6 用它区分「续跑执行的是哪一轮挂起的调用」。 */
    private List<String> toolInputs;
    private ExecutorService pool;
    private ToolApprovalService approvalService;
    private StreamingAgentExecutor executor;
    private AgentApprovalResumeService resumeService;

    // ---------------- §7-2 挂起 → 批准 → 续跑 ----------------

    @Test
    void approvedBatchResumesExecutesToolAndBackfillsExecuted() {
        String threadId = newThreadId();
        List<AgentStreamEvent> first = firstRun(threadId);

        AgentStreamEvent approval = requireEvent(first, AgentStreamEventType.APPROVAL_REQUIRED);
        assertEquals(1, approval.requestIds().size(), "§7-2：挂起帧必须携带审批单 id 供前端决策");
        assertEquals(threadId, approval.threadId());
        assertLast(first, AgentStreamEventType.SUSPENDED);
        assertFalse(containsType(first, AgentStreamEventType.DONE), "§7-2：挂起轮绝不发 DONE，否则落库半截答案");
        assertEquals(0, toolHits.get(), "§7-2：挂起期间工具绝不能执行");

        ToolApprovalRequest pending = onlyRow(threadId);
        assertEquals(ToolApprovalStatus.PENDING, pending.getStatus());
        assertEquals(QUERY, pending.getQueryText(), "§7-2：query_text 必须落原始问题，续跑落库靠它");
        assertEquals(threadId, pending.getThreadId());

        decideAll(threadId, true, null);
        TenantContext.setTenantId(TENANT_A);
        assertTrue(approvalService.isResumeReady(threadId), "§7-2：整批决策后必须达到续跑条件");

        List<AgentStreamEvent> resumed = resumeEvents(TENANT_A, REQUESTER_USER_ID, threadId);

        assertEquals(1, toolHits.get(), "§7-2：批准后工具必须在续跑中真实执行一次");
        assertLast(resumed, AgentStreamEventType.DONE);
        assertTrue(containsType(resumed, AgentStreamEventType.ANSWER_DELTA), "§7-2：续跑必须继续产出答案帧");

        ToolApprovalRequest executed = onlyRow(threadId);
        assertEquals(ToolApprovalStatus.EXECUTED, executed.getStatus());
        assertEquals(RESUME_DONE, executed.getResumeState());
    }

    // ---------------- §7-3 拒绝路径 ----------------

    @Test
    void rejectedBatchStillResumesAndKeepsReasonOutOfToolExecution() {
        String threadId = newThreadId();
        firstRun(threadId);

        decideAll(threadId, false, DENY_REASON);
        TenantContext.setTenantId(TENANT_A);
        assertTrue(approvalService.isResumeReady(threadId),
                "§7-3：全拒绝也必须可续跑，否则注入不了 REJECTED 反馈、checkpoint 永不释放");

        List<AgentStreamEvent> resumed = resumeEvents(TENANT_A, REQUESTER_USER_ID, threadId);

        assertEquals(0, toolHits.get(), "§7-3：被拒绝的工具绝不能执行");
        assertLast(resumed, AgentStreamEventType.DONE);
        assertTrue(model.lastPrompt().contains(DENY_REASON),
                "§7-3：拒绝原因必须回灌进模型上下文，否则回答里体现不出为何没执行");

        ToolApprovalRequest denied = onlyRow(threadId);
        assertEquals(ToolApprovalStatus.DENIED, denied.getStatus(), "§7-3：被拒工具不得被回填成 EXECUTED");
        assertEquals(RESUME_DONE, denied.getResumeState(), "§7-3：本轮续跑已终结，resume_state 要整批收敛");
    }

    // ---------------- §7-5 跨租户隔离红线（resume 侧） ----------------

    @Test
    void resumeWithOtherTenantHeaderIsRejectedWithoutTouchingApproval() {
        String threadId = newThreadId();
        firstRun(threadId);
        decideAll(threadId, true, null);

        assertThrows(AccessDeniedException.class,
                () -> resumeEvents(TENANT_B, REQUESTER_USER_ID, threadId),
                "§7-5：租户 B 拿租户 A 的 threadId 必须鉴权失败");

        assertEquals(0, toolHits.get(), "§7-5：鉴权失败绝不能已经跑过工具");
        ToolApprovalRequest untouched = onlyRow(threadId);
        assertEquals(ToolApprovalStatus.APPROVED, untouched.getStatus());
        assertEquals(RESUME_NONE, untouched.getResumeState(), "§7-5：越权请求不得抢占 A 租户的续跑批次");
    }

    // ---------------- §7-6 thread 不串轮 ----------------

    /**
     * 同一 sessionId 连续两轮挂起：两次 {@code threadId} 必须不同、checkpoint 互不覆盖。
     *
     * <p>要防的是退化回「用 sessionId 作 graph 业务键」：那样第二轮会在第一轮的 checkpoint 上继续，
     * 撞 {@code thread_name} 唯一索引并让两轮的挂起点互相覆盖（spec §13-S3 记录的原始事故）。
     * 本例的判别力来自三处：① 两轮挂起帧携带的 threadId 互不相同且审批单同 sessionId；
     * ② <b>只批准第一轮</b>后续跑，执行的工具必须是第一轮的入参、第二轮的单必须仍是
     * PENDING/NONE（若 checkpoint 串轮，续跑会跑到第二轮的挂起点上）；
     * ③ 第二轮随后仍能独立续跑并执行<b>自己</b>那次挂起的工具调用。
     */
    @Test
    void twoSuspendedRoundsInSameSessionUseDistinctThreadsAndIndependentCheckpoints() {
        String threadOne = newThreadId();
        List<AgentStreamEvent> first = firstRun(threadOne);
        assertLast(first, AgentStreamEventType.SUSPENDED);

        // 第二轮：同一 sessionId，模型再抛一次挂起（toolCallId 不同，模拟真实的两轮独立调用）
        model.enqueue(toolCallResponse("call-2", TOOL_NAME, "{\"text\":\"staging\"}"));
        String threadTwo = newThreadId();
        List<AgentStreamEvent> second = firstRun(threadTwo);
        assertLast(second, AgentStreamEventType.SUSPENDED);

        String firstFrameThread = requireEvent(first, AgentStreamEventType.APPROVAL_REQUIRED).threadId();
        String secondFrameThread = requireEvent(second, AgentStreamEventType.APPROVAL_REQUIRED).threadId();
        assertEquals(threadOne, firstFrameThread);
        assertEquals(threadTwo, secondFrameThread);
        assertNotEquals(firstFrameThread, secondFrameThread,
                "§7-6：同 sessionId 的两轮必须落在不同 threadId 上，否则 checkpoint 串轮");
        assertEquals(0, toolHits.get(), "§7-6：两轮挂起期间工具都不得执行");

        List<ToolApprovalRequest> sessionRows = store.dump().stream()
                .filter(row -> SESSION_ID.equals(row.getSessionId()))
                .toList();
        assertEquals(2, sessionRows.size(), "§7-6：同一 sessionId 下应有两轮各一张单");
        assertEquals(2, sessionRows.stream().map(ToolApprovalRequest::getThreadId).distinct().count(),
                "§7-6：两张审批单的 thread_id 必须不同，否则前端按 threadId 决策会误伤另一轮");

        // 只批准第一轮：续跑只能重放第一轮自己的挂起点
        decideAll(threadOne, true, null);
        TenantContext.setTenantId(TENANT_A);
        assertLast(resumeEvents(TENANT_A, REQUESTER_USER_ID, threadOne), AgentStreamEventType.DONE);
        assertEquals(1, toolInputs.size(), "§7-6：批准一轮只应执行一次工具");
        assertTrue(toolInputs.get(0).contains("prod"),
                "§7-6：续跑第一轮只能执行第一轮的调用入参，实际=" + toolInputs);
        assertEquals(ToolApprovalStatus.EXECUTED, onlyRow(threadOne).getStatus());
        assertEquals(ToolApprovalStatus.PENDING, onlyRow(threadTwo).getStatus(),
                "§7-6：第一轮续跑不得动第二轮的审批单");
        assertEquals(RESUME_NONE, onlyRow(threadTwo).getResumeState(),
                "§7-6：第一轮续跑不得抢占第二轮的 resume_state");

        // 第二轮仍可独立续跑：说明其 checkpoint 未被第一轮覆盖
        decideAll(threadTwo, true, null);
        TenantContext.setTenantId(TENANT_A);
        assertLast(resumeEvents(TENANT_A, REQUESTER_USER_ID, threadTwo), AgentStreamEventType.DONE);
        assertEquals(2, toolInputs.size(), "§7-6：两轮各批准一次，工具应共执行两次");
        assertTrue(toolInputs.get(1).contains("staging"),
                "§7-6：第二轮必须执行自己那次挂起的工具调用，实际=" + toolInputs);
        assertEquals(ToolApprovalStatus.EXECUTED, onlyRow(threadTwo).getStatus());
    }

    // ---------------- 链路驱动 ----------------

    /** 首轮：请求线程持有租户 A 身份，走完整流式链路直到挂起收尾。 */
    private List<AgentStreamEvent> firstRun(String threadId) {
        setRequestContext(TENANT_A, "acme", "tenant_acme");
        TenantStreamContext ctx = TenantStreamContext.captureNow();
        List<AgentStreamEvent> events = executor.executeStream(
                List.of(new UserMessage(QUERY)), SESSION_ID, threadId, null, null,
                new java.util.concurrent.atomic.AtomicBoolean(false), ctx, pool, 60, 5)
                .collectList().block(Duration.ofSeconds(30));
        assertNotNull(events, "首轮流必须正常终止");
        return events;
    }

    private List<AgentStreamEvent> resumeEvents(Long headerTenantId, Long userId, String threadId) {
        ResumeStream stream = resumeService.resume(new ResumeCommand(threadId, headerTenantId, userId,
                new java.util.concurrent.atomic.AtomicBoolean(false)));
        return stream.events().collectList().block(Duration.ofSeconds(30));
    }

    /** 整批决策：走真 {@code decideGraphBatch}，含其 PENDING + GRAPH 条件更新。 */
    private void decideAll(String threadId, boolean approved, String reason) {
        List<ToolApprovalRequest> rows = store.byThreadId(TENANT_A, threadId);
        List<ToolApprovalService.GraphDecision> decisions = rows.stream()
                .map(row -> new ToolApprovalService.GraphDecision(row.getId(), approved, reason))
                .toList();
        assertEquals(rows.size(), approvalService.decideGraphBatch(TENANT_A, threadId, decisions),
                "§7-2：整批决策应全部命中，未命中说明条件更新写错");
    }

    private String newThreadId() {
        return "ag:" + TENANT_A + ":" + UUID.randomUUID();
    }

    /** 无 Spring 容器时 Lambda 条件解析列名需要预先注册实体元数据，否则 MP 报「找不到 lambda cache」。 */
    private static void initEntityTableInfo() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(
                        new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""),
                ToolApprovalRequest.class);
    }

    private ToolApprovalRequest onlyRow(String threadId) {
        List<ToolApprovalRequest> rows = store.byThreadId(TENANT_A, threadId);
        assertEquals(1, rows.size(), "一轮挂起应恰好落一张审批单，表内实际=" + describeAll());
        return rows.get(0);
    }

    private String describeAll() {
        return store.dump().stream()
                .map(row -> "tenantId=" + row.getTenantId() + ",threadId=" + row.getThreadId()
                        + ",status=" + row.getStatus() + ",resume=" + row.getResumeState())
                .collect(Collectors.joining(" | "));
    }

    private static void setRequestContext(Long tenantId, String code, String schema) {
        TenantContext.setTenantId(tenantId);
        TenantContext.setTenantCode(code);
        TenantContext.setUserId(REQUESTER_USER_ID);
        TenantContext.setSchema(schema);
        TenantContext.setSessionId(SESSION_ID);
    }

    private static AgentStreamEvent requireEvent(List<AgentStreamEvent> events, AgentStreamEventType type) {
        return events.stream().filter(e -> e.type() == type).findFirst()
                .orElseThrow(() -> new AssertionError("缺少事件：" + type + "，实际=" + types(events)));
    }

    private static boolean containsType(List<AgentStreamEvent> events, AgentStreamEventType type) {
        return events.stream().anyMatch(e -> e.type() == type);
    }

    private static void assertLast(List<AgentStreamEvent> events, AgentStreamEventType type) {
        assertEquals(type, events.get(events.size() - 1).type(), "末帧类型不符，实际=" + types(events));
    }

    private static String types(List<AgentStreamEvent> events) {
        return events.stream().map(e -> e.type().name()).collect(Collectors.joining(","));
    }

    // ---------------- 装配 ----------------

    @BeforeEach
    void setUp() {
        initEntityTableInfo();
        TenantContext.clear();
        store = new InMemoryApprovalStore();
        ToolApprovalRequestMapper mapper = InMemoryApprovalStore.mapper(store);
        approvalService = new ToolApprovalService(mapper, new ApprovalProperties(),
                new ToolApprovalMetrics(new SimpleMeterRegistry()));

        toolHits = new AtomicInteger();
        toolInputs = new CopyOnWriteArrayList<>();
        model = new ScriptedChatModel();
        model.enqueue(toolCallResponse("call-1", TOOL_NAME, "{\"text\":\"prod\"}"));
        ReactAgent agent = ReactAgent.builder()
                .name("e2e-agent")
                .model(model)
                .tools(List.of(deployTool()))
                .hooks(List.of(HumanInTheLoopHook.builder().approvalOn(TOOL_NAME, "高危发布").build()))
                .saver(new MemorySaver())
                .enableLogging(false)
                .build();
        TenantReactAgentProvider provider = mock(TenantReactAgentProvider.class);
        when(provider.agentFor(any())).thenReturn(agent);

        ToolCallRecorder recorder = mock(ToolCallRecorder.class);
        when(recorder.captureToolContext()).thenReturn("ctx");
        pool = Executors.newFixedThreadPool(2);
        executor = new StreamingAgentExecutor(provider, recorder, new NodeOutputMapper(),
                new SimpleMeterRegistry(), approvalService);
        resumeService = resumeService(mapper, recorder);
    }

    private AgentApprovalResumeService resumeService(ToolApprovalRequestMapper mapper,
                                                     ToolCallRecorder recorder) {
        RagAgentService ragAgentService = mock(RagAgentService.class);
        when(ragAgentService.getStreamExecutorPool()).thenReturn(pool);
        when(ragAgentService.getStreamIdleTimeoutSeconds()).thenReturn(60L);
        when(ragAgentService.getAgentTimeoutMinutes()).thenReturn(5);

        TenantMapper tenantMapper = mock(TenantMapper.class);
        when(tenantMapper.selectById(TENANT_A)).thenReturn(tenant(TENANT_A, "acme", "tenant_acme"));
        when(tenantMapper.selectById(TENANT_B)).thenReturn(tenant(TENANT_B, "other", "tenant_other"));

        return new AgentApprovalResumeService(CircuitBreakerRegistry.ofDefaults(), executor, mapper,
                approvalService, ragAgentService, tenantMapper, recorder,
                new ToolApprovalMetrics(new SimpleMeterRegistry()));
    }

    private static Tenant tenant(Long id, String code, String schema) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        tenant.setTenantCode(code);
        tenant.setSchemaName(schema);
        return tenant;
    }

    private ToolCallback deployTool() {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return DefaultToolDefinition.builder()
                        .name(TOOL_NAME)
                        .description("发布服务")
                        .inputSchema("{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}}}")
                        .build();
            }

            @Override
            public String call(String toolInput) {
                toolHits.incrementAndGet();
                toolInputs.add(toolInput);
                return "deployed:" + toolInput;
            }
        };
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
        TenantContext.clear();
    }

    // ---------------- 内存审批单表 ----------------

    /**
     * 审批单内存实现：复刻 Mapper 各 SQL 的语义而非 SQL 本身。
     *
     * <p>条件更新走 wrapper 真实 SQL 片段解析出的列名，未覆盖的列直接抛异常，避免 fake 悄悄
     * 放宽 {@code status='PENDING'} 这类关键条件，让「重复决策」「越权回填」在本测试里漏网。
     */
    static final class InMemoryApprovalStore {

        private static final Pattern CONDITION =
                Pattern.compile("(\\w+)\\s*=\\s*#\\{ew\\.paramNameValuePairs\\.(\\w+)}");

        private final List<ToolApprovalRequest> rows = new CopyOnWriteArrayList<>();
        private final AtomicLong sequence = new AtomicLong();

        static ToolApprovalRequestMapper mapper(InMemoryApprovalStore store) {
            ToolApprovalRequestMapper mapper = mock(ToolApprovalRequestMapper.class);
            when(mapper.insertIgnoreConflict(any(ToolApprovalRequest.class)))
                    .thenAnswer(call -> store.insert(call.getArgument(0)));
            when(mapper.selectByToolCallId(any(), anyString()))
                    .thenAnswer(call -> store.byToolCallId(call.getArgument(0), call.getArgument(1)));
            when(mapper.selectByThreadId(any(), anyString()))
                    .thenAnswer(call -> store.byThreadId(call.getArgument(0), call.getArgument(1)));
            when(mapper.selectMaxResumeEpoch(any(), anyString()))
                    .thenAnswer(call -> store.maxResumeEpoch(call.getArgument(0), call.getArgument(1)));
            when(mapper.claimResume(any(), anyString(), any(), anyInt(), anyInt()))
                    .thenAnswer(call -> store.claimResume(call.getArgument(0), call.getArgument(1),
                            call.getArgument(2), (Integer) call.getArgument(3),
                            (Integer) call.getArgument(4)));
            when(mapper.markResumeDone(any(), anyString(), anyInt()))
                    .thenAnswer(call -> store.markResumeDone(call.getArgument(0), call.getArgument(1),
                            (Integer) call.getArgument(2)));
            when(mapper.markResumeFailed(any(), anyString(), anyInt()))
                    .thenAnswer(call -> store.markResumeFailed(call.getArgument(0), call.getArgument(1),
                            (Integer) call.getArgument(2)));
            when(mapper.update(any(ToolApprovalRequest.class), any(Wrapper.class)))
                    .thenAnswer(call -> store.updateByWrapper(call.getArgument(0), call.getArgument(1)));
            return mapper;
        }

        synchronized int insert(ToolApprovalRequest request) {
            boolean exists = rows.stream().anyMatch(row -> Objects.equals(row.getTenantId(), request.getTenantId())
                    && Objects.equals(row.getToolCallId(), request.getToolCallId()));
            if (exists) {
                return 0;
            }
            request.setId(sequence.incrementAndGet());
            rows.add(request);
            return 1;
        }

        List<ToolApprovalRequest> dump() {
            return List.copyOf(rows);
        }

        ToolApprovalRequest byToolCallId(Long tenantId, String toolCallId) {
            return rows.stream()
                    .filter(row -> Objects.equals(row.getTenantId(), tenantId)
                            && Objects.equals(row.getToolCallId(), toolCallId))
                    .findFirst().orElse(null);
        }

        List<ToolApprovalRequest> byThreadId(Long tenantId, String threadId) {            return rows.stream()
                    .filter(row -> Objects.equals(row.getTenantId(), tenantId)
                            && Objects.equals(row.getThreadId(), threadId))
                    .sorted(java.util.Comparator.comparing(ToolApprovalRequest::getId))
                    .toList();
        }

        /** 复刻 {@code COALESCE(MAX(resume_epoch), 0)}：只统计 GRAPH 单，存量 NULL 视作 0。 */
        synchronized int maxResumeEpoch(Long tenantId, String threadId) {
            return graphRows(tenantId, threadId).stream()
                    .map(ToolApprovalRequest::getResumeEpoch)
                    .filter(Objects::nonNull)
                    .max(Integer::compareTo)
                    .orElse(0);
        }

        synchronized int claimResume(Long tenantId, String threadId, OffsetDateTime startedAt,
                                     int maxAttempts, int resumeEpoch) {
            // 与生产 SQL 同口径：整批限定在同一轮次上，历史轮次既不能被抢占也不能被计入行数
            List<ToolApprovalRequest> batch = graphRowsOfEpoch(tenantId, threadId, resumeEpoch);
            boolean claimable = !batch.isEmpty() && batch.stream().allMatch(row ->
                    (RESUME_NONE.equals(row.getResumeState()) || RESUME_FAILED.equals(row.getResumeState()))
                            && (row.getResumeAttempts() == null || row.getResumeAttempts() < maxAttempts));
            if (!claimable) {
                return 0;
            }
            batch.forEach(row -> {
                row.setResumeState(RESUME_RUNNING);
                row.setResumeAttempts(Objects.requireNonNullElse(row.getResumeAttempts(), 0) + 1);
                row.setResumeStartedAt(startedAt);
            });
            return batch.size();
        }

        synchronized int markResumeDone(Long tenantId, String threadId, int resumeEpoch) {
            List<ToolApprovalRequest> batch = graphRowsOfEpoch(tenantId, threadId, resumeEpoch);
            batch.forEach(row -> {
                row.setResumeState(RESUME_DONE);
                if (ToolApprovalStatus.APPROVED.equals(row.getStatus())
                        || ToolApprovalStatus.EXECUTED.equals(row.getStatus())) {
                    row.setStatus(ToolApprovalStatus.EXECUTED);
                }
            });
            return batch.size();
        }

        synchronized int markResumeFailed(Long tenantId, String threadId, int resumeEpoch) {
            List<ToolApprovalRequest> batch = graphRowsOfEpoch(tenantId, threadId, resumeEpoch);
            batch.forEach(row -> row.setResumeState(RESUME_FAILED));
            return batch.size();
        }

        synchronized int updateByWrapper(ToolApprovalRequest patch, Wrapper<ToolApprovalRequest> wrapper) {
            List<ToolApprovalRequest> matched = rows.stream().filter(row -> matches(row, wrapper)).toList();
            matched.forEach(row -> applyPatch(row, patch));
            return matched.size();
        }

        private List<ToolApprovalRequest> graphRows(Long tenantId, String threadId) {
            return byThreadId(tenantId, threadId).stream()
                    .filter(row -> "GRAPH".equals(row.getApprovalMode()))
                    .toList();
        }

        /** 复刻 {@code COALESCE(resume_epoch, 0) = #{resumeEpoch}}：存量 NULL 落在第 0 轮。 */
        private List<ToolApprovalRequest> graphRowsOfEpoch(Long tenantId, String threadId, int resumeEpoch) {
            return graphRows(tenantId, threadId).stream()
                    .filter(row -> (row.getResumeEpoch() == null ? 0 : row.getResumeEpoch()) == resumeEpoch)
                    .toList();
        }

        private static void applyPatch(ToolApprovalRequest row, ToolApprovalRequest patch) {
            if (patch.getStatus() != null) {
                row.setStatus(patch.getStatus());
            }
            if (patch.getResult() != null) {
                row.setResult(patch.getResult());
            }
            if (patch.getDecidedAt() != null) {
                row.setDecidedAt(patch.getDecidedAt());
            }
        }

        private static boolean matches(ToolApprovalRequest row, Wrapper<ToolApprovalRequest> wrapper) {
            if (!(wrapper instanceof AbstractWrapper<?, ?, ?> conditions)) {
                throw new IllegalStateException("审批单 fake 只支持 Lambda/Query 条件更新");
            }
            Map<String, Object> pairs = conditions.getParamNameValuePairs();
            Matcher matcher = CONDITION.matcher(conditions.getSqlSegment());
            boolean matchedAny = false;
            while (matcher.find()) {
                matchedAny = true;
                Object expected = pairs.get(matcher.group(2));
                if (!Objects.equals(expected, columnValue(row, matcher.group(1)))) {
                    return false;
                }
            }
            return matchedAny;
        }

        private static Object columnValue(ToolApprovalRequest row, String column) {
            return switch (column) {
                case "id" -> row.getId();
                case "tenant_id" -> row.getTenantId();
                case "thread_id" -> row.getThreadId();
                case "tool_call_id" -> row.getToolCallId();
                case "status" -> row.getStatus();
                case "approval_mode" -> row.getApprovalMode();
                default -> throw new IllegalStateException("审批单 fake 未覆盖条件列：" + column);
            };
        }
    }

    // ---------------- 脚本化模型 ----------------

    /** 首轮返回 tool_call 触发挂起，其后一律返回固定答案；同时记录最后一次进模型的上下文。 */
    static final class ScriptedChatModel implements ChatModel {

        private final ConcurrentLinkedDeque<ChatResponse> script = new ConcurrentLinkedDeque<>();
        private volatile String lastPrompt = "";

        void enqueue(ChatResponse response) {
            script.addLast(response);
        }

        String lastPrompt() {
            return lastPrompt;
        }

        /**
         * 把 prompt 渲染成可断言文本。
         *
         * <p>必须逐类型取文本：拒绝反馈落在 {@code ToolResponseMessage} 上，其 {@code getText()}
         * 返回 null，只拼 getText() 会把「拒绝原因是否回灌」整个丢掉，造成假阴性。
         */
        private static String render(Prompt prompt) {
            return prompt.getInstructions().stream()
                    .map(ScriptedChatModel::renderMessage)
                    .collect(Collectors.joining("\n"));
        }

        private static String renderMessage(Message message) {
            String text = message.getText();
            if (text != null && !text.isBlank()) {
                return message.getClass().getSimpleName() + ":" + text;
            }
            return message.getClass().getSimpleName() + ":" + message;
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            lastPrompt = render(prompt);
            ChatResponse next = script.pollFirst();
            return next != null ? next : new ChatResponse(List.of(new Generation(new AssistantMessage(FINAL_ANSWER))));
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.defer(() -> Flux.just(call(prompt)));
        }

        @Override
        public ChatOptions getDefaultOptions() {
            return ChatOptions.builder().model("e2e-model").build();
        }
    }

    private static ChatResponse toolCallResponse(String id, String name, String arguments) {
        AssistantMessage message = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, arguments)))
                .build();
        return new ChatResponse(List.of(new Generation(message)));
    }
}
