package com.company.rag.rag.config;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.hip.HumanInTheLoopHook;
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.company.rag.agent.approve.AgentApprovalResumeService;
import com.company.rag.agent.approve.AgentApprovalToolRegistry;
import com.company.rag.agent.approve.ResumeCommand;
import com.company.rag.agent.approve.ResumeStream;
import com.company.rag.agent.approve.ToolApprovalMetrics;
import com.company.rag.agent.approve.ToolApprovalRequest;
import com.company.rag.agent.approve.ToolApprovalRequestMapper;
import com.company.rag.agent.approve.ToolApprovalService;
import com.company.rag.agent.approve.ToolApprovalStatus;
import com.company.rag.agent.approve.ToolCallIdInjectingInterceptor;
import com.company.rag.agent.checkpoint.AgentGraphStateSerializer;
import com.company.rag.agent.checkpoint.AgentTenantPostgresSaver;
import com.company.rag.agent.config.ApprovalProperties;
import com.company.rag.agent.executor.StreamingAgentExecutor;
import com.company.rag.agent.executor.TenantReactAgentProvider;
import com.company.rag.agent.service.RagAgentService;
import com.company.rag.agent.stream.AgentStreamEvent;
import com.company.rag.agent.stream.AgentStreamEventType;
import com.company.rag.agent.stream.NodeOutputMapper;
import com.company.rag.agent.stream.TenantStreamContext;
import com.company.rag.agent.tool.AgentTool;
import com.company.rag.agent.tool.AgentToolRegistry;
import com.company.rag.common.constant.WorkflowDdl;
import com.company.rag.common.service.AuditLogService;
import com.company.rag.common.tool.ToolCallRecorder;
import com.company.rag.mcp.client.McpClientRegistry;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.db.TenantAwareDataSource;
import com.company.rag.tenant.interceptor.TenantSchemaInterceptor;
import com.company.rag.tenant.mapper.TenantMapper;
import com.company.rag.tenant.model.Tenant;
import com.company.rag.tenant.service.impl.TenantServiceImpl;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.testcontainers.containers.PostgreSQLContainer;
import reactor.core.publisher.Flux;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 审批续跑穿过<b>生产兜底门</b>的集成测试（真机走查 D-3 的回归网）。
 *
 * <p><b>为什么还需要本类</b>：{@code AgentApprovalResumeRealSaverIT}（agent 模块）自建
 * {@link ToolCallback}，工具直接计数返回，<b>完全不经过</b> {@link AggregatedToolCallbackProvider}
 * 里的审批兜底门。于是出现「所有单测全绿、真机一跑却被拦死」的空白区：D-3（resume 后
 * {@code HumanInTheLoopHook} 用 {@code getMetadataAndRemove} 摘掉 {@code HUMAN_FEEDBACK}，
 * 工具侧读不到批准反馈，按 fail-closed 把已批准的续跑调用拦掉）正是从这里漏出去的。
 *
 * <p>本类唯一的差别就是<b>工具回调改由真 {@link AggregatedToolCallbackProvider} 产出</b>
 * （真 {@link AgentToolRegistry} + 真 {@link AgentApprovalToolRegistry} + 真
 * {@link ToolApprovalService}），其余装配与那条 IT 同构：真 graph + HITL hook +
 * 真 {@link AgentTenantPostgresSaver} + 真 PG 容器 + 真审批单表。
 *
 * <p>两个用例互为对照，缺一即可判红：
 * <ol>
 *   <li><b>放行侧</b>：批准后续跑，工具必须<b>真实执行</b>（拿到 {@code deployed:} 结果而不是
 *       拦截文案），审批单回填 {@code EXECUTED}；</li>
 *   <li><b>拦截侧</b>：同一个回调在不携带批准反馈时（等价于「挂起未生效」）必须仍被拦下、
 *       工具零执行。没有这条对照，第 1 条可能只是因为门被写成了空操作而假绿。</li>
 * </ol>
 *
 * <p>DDL 不另抄：审批单表反射自生产唯一来源 {@code TenantServiceImpl.buildCreateTableSql}，
 * checkpoint 表取 {@link WorkflowDdl#build}。
 */
@Tag("integration-test")
class AgentApprovalResumeFallbackGateIT {

    private static final String SCHEMA_A = "tenant_gate_it";
    /** 必须与 policy 的 TO 子句角色名逐字一致（TenantServiceImpl / WorkflowDdl 硬编码） */
    private static final String APP_ROLE = "company_rag_app";
    private static final String APP_PASSWORD = "***";
    private static final Long TENANT_A = 1001L;
    private static final Long REQUESTER_USER = 42L;
    private static final String SESSION_ID = "sess-gate-it";
    private static final String QUERY = "帮我把 3 号服务发布到生产";
    private static final String TOOL_NAME = "deployService";
    private static final String TOOL_RESULT_PREFIX = "deployed:";
    private static final String FINAL_ANSWER = "发布已完成";
    /** 兜底门 fail-closed 的固定文案片段：出现在任何一帧都说明续跑被拦死（D-3 的现象） */
    private static final String INTERCEPT_MARK = "被审批门拦截";

    private static final String CURRENT_TENANT_ID_FN = """
            CREATE OR REPLACE FUNCTION public.current_tenant_id() RETURNS BIGINT AS $$
            BEGIN
                RETURN COALESCE(current_setting('app.tenant_id', true)::BIGINT, 0);
            END;
            $$ LANGUAGE plpgsql STABLE
            """;

    static PostgreSQLContainer<?> pg;
    static HikariDataSource superDs;
    static HikariDataSource appDs;
    static SqlSessionFactory sessionFactory;
    static AgentTenantPostgresSaver saver;

    /** 唯一索引是 {@code (tenant_id, tool_call_id)}，容器在类内复用，故 tool_call_id 必须全局递增 */
    private static final AtomicLong CALL_SEQ = new AtomicLong();

    private ScriptedChatModel model;
    private AtomicInteger toolHits;
    private List<String> toolInputs;
    private ExecutorService pool;
    private ToolApprovalService approvalService;
    private AggregatedToolCallbackProvider provider;
    private StreamingAgentExecutor executor;
    private AgentApprovalResumeService resumeService;

    // ---------------- 放行侧：批准后续跑必须穿过兜底门真实执行 ----------------

    @Test
    void approvedResumeExecutesToolThroughProductionGateAndBackfillsExecuted() {
        String threadId = newThreadId();

        List<AgentStreamEvent> first = firstRun(threadId);

        assertLast(first, AgentStreamEventType.SUSPENDED);
        assertEquals(0, toolHits.get(), "挂起期间工具绝不能执行");
        // 挂起必须真的落到租户 schema 的 checkpoint：否则续跑读的是内存态，兜底门结论不可迁移
        assertEquals(1L, scalar("SELECT COUNT(*) FROM " + SCHEMA_A
                + ".graphthread WHERE thread_name = ?", threadId),
                "🔴 挂起点必须落在租户 schema 的 graphthread 上，续跑才有据可读");
        ToolApprovalRequest pending = onlyRow(threadId);
        assertEquals(ToolApprovalStatus.PENDING, pending.getStatus());
        assertEquals(TOOL_NAME, pending.getToolName(), "审批单工具名必须与挂起的 tool_call 同名，否则放行匹配不上");

        decideAll(threadId, true, null);
        runWithTenantA(() -> assertTrue(approvalService.isResumeReady(threadId),
                "整批决策后必须达到续跑条件"));

        List<AgentStreamEvent> resumed = resumeEvents(threadId);

        // 🔴 D-3 判别点：续跑必须真的执行工具，而不是拿到兜底门的拦截文案
        assertEquals(1, toolHits.get(), "🔴 批准后兜底门必须放行，工具要在续跑中真实执行一次");
        assertTrue(toolInputs.get(0).contains("prod"),
                "续跑执行的必须是挂起那次调用的入参，实际=" + toolInputs);
        assertFalse(intercepted(resumed),
                "🔴 续跑帧里出现兜底门拦截文案，说明批准反馈没传到工具侧（D-3 复现）");
        assertLast(resumed, AgentStreamEventType.DONE);
        assertTrue(containsType(resumed, AgentStreamEventType.ANSWER_DELTA),
                "续跑必须继续产出答案帧");

        ToolApprovalRequest executed = onlyRow(threadId);
        assertEquals(ToolApprovalStatus.EXECUTED, executed.getStatus(), "续跑成功必须回填 EXECUTED");
        assertEquals("DONE", executed.getResumeState());
    }

    // ---------------- 拦截侧：没有批准反馈时同一道门必须仍然拦死 ----------------

    @Test
    void sameGateStillBlocksWhenNoApprovalFeedbackPresent() {
        // 对照用例：走的是与放行侧<b>同一个</b> provider 产出的回调。若本例放行，
        // 说明门本身就是空操作，上一个用例的「放行」毫无判别力。
        ToolCallback gated = callbackOf(TOOL_NAME);

        String result = gated.call("{\"text\":\"prod\"}");

        assertTrue(result.contains(INTERCEPT_MARK), "无批准反馈时必须 fail-closed，实际=" + result);
        assertFalse(result.startsWith(TOOL_RESULT_PREFIX), "拦截文案不得混入真实执行结果");
        assertEquals(0, toolHits.get(), "被拦下的调用绝不能落到工具实现");
    }

    // ---------------- 链路驱动 ----------------

    private List<AgentStreamEvent> firstRun(String threadId) {
        setRequestContext();
        TenantStreamContext ctx = TenantStreamContext.captureNow();
        List<AgentStreamEvent> events = executor.executeStream(
                List.of(new UserMessage(QUERY)), SESSION_ID, threadId, null, null,
                new AtomicBoolean(false), ctx, pool, 60, 5)
                .collectList().block(Duration.ofSeconds(60));
        assertNotNull(events, "首轮流必须正常终止");
        return events;
    }

    private List<AgentStreamEvent> resumeEvents(String threadId) {
        setRequestContext();
        ResumeStream stream = resumeService.resume(new ResumeCommand(threadId, TENANT_A, REQUESTER_USER,
                new AtomicBoolean(false)));
        List<AgentStreamEvent> events = stream.events().collectList().block(Duration.ofSeconds(60));
        assertNotNull(events, "续跑流必须正常终止");
        return events;
    }

    private void decideAll(String threadId, boolean approved, String reason) {
        List<ToolApprovalRequest> rows = withTenantA(() -> mapperSession()
                .getMapper(ToolApprovalRequestMapper.class)
                .selectByThreadId(TENANT_A, threadId));
        List<ToolApprovalService.GraphDecision> decisions = rows.stream()
                .map(row -> new ToolApprovalService.GraphDecision(row.getId(), approved, reason))
                .toList();
        int updated = withTenantA(() -> approvalService.decideGraphBatch(TENANT_A, threadId, decisions));
        assertEquals(rows.size(), updated, "整批决策应全部命中，未命中说明条件更新写错");
    }

    private String newThreadId() {
        return "ag:" + TENANT_A + ":" + UUID.randomUUID();
    }

    private ToolCallback callbackOf(String toolName) {
        return Arrays.stream(provider.getToolCallbacks())
                .filter(cb -> toolName.equals(cb.getToolDefinition().name()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("provider 未产出工具回调：" + toolName));
    }

    private ToolApprovalRequest onlyRow(String threadId) {
        List<ToolApprovalRequest> rows = withTenantA(() -> mapperSession()
                .getMapper(ToolApprovalRequestMapper.class)
                .selectByThreadId(TENANT_A, threadId));
        assertEquals(1, rows.size(), "一轮挂起应恰好落一张审批单，实际=" + rows.size());
        return rows.get(0);
    }

    private static SqlSession mapperSession() {
        return sessionFactory.openSession(true);
    }

    private static boolean intercepted(List<AgentStreamEvent> events) {
        return events.stream().anyMatch(e -> e.text() != null && e.text().contains(INTERCEPT_MARK));
    }

    private static void assertLast(List<AgentStreamEvent> events, AgentStreamEventType type) {
        assertEquals(type, events.get(events.size() - 1).type(),
                "末帧类型不符，实际=" + events.stream().map(e -> e.type().name())
                        .collect(Collectors.joining(",")));
    }

    private static boolean containsType(List<AgentStreamEvent> events, AgentStreamEventType type) {
        return events.stream().anyMatch(e -> e.type() == type);
    }

    private static void setRequestContext() {
        TenantContext.setTenantId(TENANT_A);
        TenantContext.setTenantCode("acme");
        TenantContext.setUserId(REQUESTER_USER);
        TenantContext.setSchema(SCHEMA_A);
        TenantContext.setSessionId(SESSION_ID);
    }

    private static <T> T withTenantA(java.util.concurrent.Callable<T> body) {
        setRequestContext();
        try {
            return body.call();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            TenantContext.clear();
        }
    }

    private static void runWithTenantA(Runnable body) {
        withTenantA(() -> {
            body.run();
            return null;
        });
    }

    /** 无 Spring 容器时 Lambda 条件解析列名需预先注册实体元数据，否则 MP 报「找不到 lambda cache」。 */
    private static void initEntityTableInfo() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(
                        new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""),
                ToolApprovalRequest.class);
    }

    private static long scalar(String sql, Object... args) {
        try (Connection c = superDs.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------- 装配 ----------------

    @BeforeAll
    static void setUpContainer() throws Exception {
        pg = new PostgreSQLContainer<>("postgres:16-alpine");
        pg.start();
        superDs = dataSource(pg.getUsername(), pg.getPassword(), 4);

        try (Connection c = superDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS " + SCHEMA_A);
            st.execute(CURRENT_TENANT_ID_FN);
            st.execute("DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '" + APP_ROLE + "') THEN "
                    + "CREATE ROLE " + APP_ROLE + " LOGIN PASSWORD '" + APP_PASSWORD + "'; ELSE "
                    + "ALTER ROLE " + APP_ROLE + " LOGIN PASSWORD '" + APP_PASSWORD + "'; END IF; END $$;");
            st.execute("GRANT CONNECT ON DATABASE " + pg.getDatabaseName() + " TO " + APP_ROLE);
            st.execute("GRANT USAGE ON SCHEMA public TO " + APP_ROLE);
            st.execute("GRANT USAGE ON SCHEMA " + SCHEMA_A + " TO " + APP_ROLE);
            for (String ddl : productionApprovalDdl()) {
                st.execute(ddl);
            }
            for (String ddl : productionCheckpointDdl()) {
                st.execute(ddl);
            }
            st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON " + SCHEMA_A
                    + ".tool_approval_request TO " + APP_ROLE);
        }

        appDs = dataSource(APP_ROLE, APP_PASSWORD, 16);
        sessionFactory = buildSessionFactory(appDs);

        // saver 必须在持有 TenantContext 的线程上构造：PostgresSaver 构造期即取连接
        saver = withTenantA(() -> {
            PostgresSaver.Builder builder = PostgresSaver.builder()
                    .stateSerializer(new AgentGraphStateSerializer())
                    .createTables(false);
            AgentTenantPostgresSaver created = AgentTenantPostgresSaver.create(
                    builder, new TenantAwareDataSource(appDs));
            created.ensureTablesForCurrentTenant(false);
            return created;
        });
    }

    @AfterAll
    static void tearDownContainer() {
        if (appDs != null) {
            appDs.close();
        }
        if (superDs != null) {
            superDs.close();
        }
        if (pg != null) {
            pg.stop();
        }
    }

    @BeforeEach
    void setUpChain() {
        TenantContext.clear();
        initEntityTableInfo();

        // 审批开关必须打开：关闭时 needsApproval 恒 false，兜底门整体不参与，本 IT 就退化成普通续跑测试
        ApprovalProperties props = new ApprovalProperties();
        props.setEnabled(true);

        approvalService = new ToolApprovalService(mapperProxy(), props,
                new ToolApprovalMetrics(new SimpleMeterRegistry()));

        toolHits = new AtomicInteger();
        toolInputs = new CopyOnWriteArrayList<>();
        AgentToolRegistry toolRegistry = new AgentToolRegistry(List.of(deployAgentTool()));
        AgentApprovalToolRegistry approvalToolRegistry =
                new AgentApprovalToolRegistry(toolRegistry, approvalService, props);
        provider = new AggregatedToolCallbackProvider(toolRegistry, mock(McpClientRegistry.class),
                approvalService, approvalToolRegistry, List.of(), mock(AuditLogService.class),
                new ToolApprovalMetrics(new SimpleMeterRegistry()));
        // 挂起集合必须真含本工具，否则走的是「同步等待兜底」分支而非 HITL 放行分支
        assertTrue(approvalToolRegistry.approvalToolNames().contains(TOOL_NAME),
                "前置：本工具必须落在 HITL 挂起集合内，否则被测分支就不是兜底门放行路径");

        model = new ScriptedChatModel();
        model.enqueue(toolCallResponse(newCallId(), TOOL_NAME, "{\"text\":\"prod\"}"));
        // 与 AgentFactory 同源：工具集来自 provider.getToolCallbacks()，而不是测试自己 new 的回调
        ReactAgent agent = ReactAgent.builder()
                .name("gate-agent")
                .model(model)
                .tools(List.of(callbackOf(TOOL_NAME)))
                .hooks(List.of(HumanInTheLoopHook.builder().approvalOn(TOOL_NAME, "高危发布").build()))
                // 与 AgentFactory 同源：必须挂上 id 注入拦截器，否则兜底门只能按工具名匹配，
                // 本 IT 就无法证明「续跑反馈的 id 真的流到了工具的 ToolContext」
                .interceptors(new ToolCallIdInjectingInterceptor())
                .saver(saver)
                .enableLogging(false)
                .build();
        TenantReactAgentProvider agentProvider = mock(TenantReactAgentProvider.class);
        when(agentProvider.agentFor(any())).thenReturn(agent);

        ToolCallRecorder recorder = mock(ToolCallRecorder.class);
        when(recorder.captureToolContext()).thenReturn("ctx");
        pool = Executors.newFixedThreadPool(2);
        executor = new StreamingAgentExecutor(agentProvider, recorder, new NodeOutputMapper(),
                new SimpleMeterRegistry(), approvalService);
        resumeService = resumeService(recorder);
    }

    @AfterEach
    void tearDownChain() {
        pool.shutdownNow();
        TenantContext.clear();
    }

    private static String newCallId() {
        return "call-gate-" + CALL_SEQ.incrementAndGet();
    }

    /**
     * Mapper 代理：每次调用开新会话，让 {@code TenantSchemaInterceptor} 有机会按<b>当前线程</b>
     * 的 TenantContext 重设 search_path —— 兜底门与 Mapper 都跑在框架调度线程上。
     */
    private static ToolApprovalRequestMapper mapperProxy() {
        return (ToolApprovalRequestMapper) java.lang.reflect.Proxy.newProxyInstance(
                ToolApprovalRequestMapper.class.getClassLoader(),
                new Class<?>[]{ToolApprovalRequestMapper.class},
                (instance, method, args) -> {
                    try (SqlSession session = mapperSession()) {
                        return method.invoke(session.getMapper(ToolApprovalRequestMapper.class),
                                args == null ? new Object[0] : args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause() instanceof RuntimeException re ? re
                                : new IllegalStateException(e.getCause());
                    }
                });
    }

    private AgentApprovalResumeService resumeService(ToolCallRecorder recorder) {
        RagAgentService ragAgentService = mock(RagAgentService.class);
        when(ragAgentService.getStreamExecutorPool()).thenReturn(pool);
        when(ragAgentService.getStreamIdleTimeoutSeconds()).thenReturn(60L);
        when(ragAgentService.getAgentTimeoutMinutes()).thenReturn(5);

        TenantMapper tenantMapper = mock(TenantMapper.class);
        Tenant tenant = new Tenant();
        tenant.setId(TENANT_A);
        tenant.setTenantCode("acme");
        tenant.setSchemaName(SCHEMA_A);
        when(tenantMapper.selectById(TENANT_A)).thenReturn(tenant);

        return new AgentApprovalResumeService(CircuitBreakerRegistry.ofDefaults(), executor,
                mapperProxy(), approvalService, ragAgentService, tenantMapper, recorder,
                new ToolApprovalMetrics(new SimpleMeterRegistry()));
    }

    /** 被测工具实现：只统计是否真被执行，以及执行时拿到的入参。 */
    private AgentTool deployAgentTool() {
        return new AgentTool() {
            @Override
            public String getName() {
                return TOOL_NAME;
            }

            @Override
            public String getDescription() {
                return "发布服务";
            }

            @Override
            public Map<String, Object> getParameterSchema() {
                return Map.of("type", "object",
                        "properties", Map.of("text", Map.of("type", "string")));
            }

            @Override
            public boolean requiresApproval() {
                return true;
            }

            @Override
            public String execute(Map<String, Object> params) {
                toolHits.incrementAndGet();
                toolInputs.add(String.valueOf(params));
                return TOOL_RESULT_PREFIX + params;
            }
        };
    }

    // ---------------- 装配辅助 ----------------

    private static HikariDataSource dataSource(String user, String password, int maxPool) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(pg.getJdbcUrl());
        cfg.setUsername(user);
        cfg.setPassword(password);
        cfg.setMaximumPoolSize(maxPool);
        return new HikariDataSource(cfg);
    }

    private static SqlSessionFactory buildSessionFactory(javax.sql.DataSource dataSource) throws Exception {
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new TenantSchemaInterceptor());
        factory.setPlugins(interceptor);
        SqlSessionFactory created = factory.getObject();
        assertNotNull(created);
        created.getConfiguration().setMapUnderscoreToCamelCase(true);
        created.getConfiguration().addMapper(ToolApprovalRequestMapper.class);
        return created;
    }

    private static List<String> productionApprovalDdl() throws Exception {
        Constructor<?> ctor = TenantServiceImpl.class.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        Object service = ctor.newInstance(new Object[ctor.getParameterCount()]);
        StringBuilder all = new StringBuilder();
        for (String methodName : List.of("buildCreateTableSql", "buildCreateIndexSql")) {
            Method method = TenantServiceImpl.class.getDeclaredMethod(methodName, String.class);
            method.setAccessible(true);
            all.append((String) method.invoke(service, SCHEMA_A)).append('\n');
        }
        return split(all.toString(), "tool_approval_request");
    }

    private static List<String> productionCheckpointDdl() {
        List<String> statements = split(WorkflowDdl.build(SCHEMA_A), "Graph");
        assertTrue(statements.stream().anyMatch(s -> s.contains("GraphCheckpoint")),
                "未能从 WorkflowDdl 切出 checkpoint 建表语句，本 IT 的前置已失效");
        return statements;
    }

    private static List<String> split(String ddl, String keyword) {
        List<String> statements = new ArrayList<>();
        for (String raw : ddl.split(";")) {
            String statement = raw.lines()
                    .filter(line -> !line.trim().startsWith("--"))
                    .collect(Collectors.joining("\n"))
                    .trim();
            if (!statement.isEmpty() && statement.contains(keyword)) {
                statements.add(statement);
            }
        }
        return statements;
    }

    // ---------------- 脚本化模型 ----------------

    /** 首轮返回 tool_call 触发挂起，其后一律返回固定答案。 */
    static final class ScriptedChatModel implements ChatModel {

        private final java.util.concurrent.ConcurrentLinkedDeque<ChatResponse> script =
                new java.util.concurrent.ConcurrentLinkedDeque<>();

        void enqueue(ChatResponse response) {
            script.addLast(response);
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            ChatResponse next = script.pollFirst();
            return next != null ? next
                    : new ChatResponse(List.of(new Generation(new AssistantMessage(FINAL_ANSWER))));
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.defer(() -> Flux.just(call(prompt)));
        }

        @Override
        public ChatOptions getDefaultOptions() {
            return ChatOptions.builder().model("gate-model").build();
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
