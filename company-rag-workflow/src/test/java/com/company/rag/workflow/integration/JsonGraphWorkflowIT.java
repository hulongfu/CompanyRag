package com.company.rag.workflow.integration;

import com.alibaba.cloud.ai.graph.NodeOutput;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.company.rag.common.constant.WorkflowDdl;
import com.company.rag.common.event.WorkflowCompletedEvent;
import com.company.rag.common.exception.BizException;
import com.company.rag.common.security.SecurityUser;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.interceptor.TenantSchemaInterceptor;
import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.domain.repository.ApproverGroupMemberMapper;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.domain.repository.WorkflowInstanceMapper;
import com.company.rag.workflow.dsl.DynamicGraphDefSource;
import com.company.rag.workflow.dsl.GraphSpec;
import com.company.rag.workflow.dsl.GraphSpecValidator;
import com.company.rag.workflow.dsl.JsonGraphCompiler;
import com.company.rag.workflow.dsl.NodeSpecHandler;
import com.company.rag.workflow.dsl.WorkflowHttpClient;
import com.company.rag.workflow.dsl.WorkflowLlmClient;
import com.company.rag.workflow.dsl.handler.ConditionNodeHandler;
import com.company.rag.workflow.dsl.handler.EndNodeHandler;
import com.company.rag.workflow.dsl.handler.HttpNodeHandler;
import com.company.rag.workflow.dsl.handler.InterruptNodeHandler;
import com.company.rag.workflow.dsl.handler.LlmNodeHandler;
import com.company.rag.workflow.dsl.handler.SetVarNodeHandler;
import com.company.rag.workflow.dsl.handler.StartNodeHandler;
import com.company.rag.workflow.dsl.handler.TemplateNodeHandler;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import com.company.rag.workflow.engine.WorkflowKeys;
import com.company.rag.workflow.service.WorkflowApprovalService;
import com.company.rag.workflow.service.WorkflowInstanceService;
import com.company.rag.workflow.service.WorkflowResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * DSL JSON → 编译 → 启动 → 中断 → 审批 → 终态事件 的端到端 IT（真 PG + Testcontainers）。
 *
 * <p><b>与 {@code WorkflowInfraIntegrationIT} 的分工</b>：那个 IT 用手写 Java {@code GraphDef}
 * 验基础设施（checkpoint 租户隔离、Q9 补偿重试），审批服务里的定义查询/事件发布全是 mock，
 * 因此<b>终态事件与 DSL 通道从未被真实跑通过</b>。本 IT 恰好补上这段：
 * DSL JSON 落 {@code workflow_definition} → {@link DynamicGraphDefSource} 按租户加载 →
 * {@link JsonGraphCompiler} 编译 → registry 编译成可运行图 → 真 {@link WorkflowCompletedEvent}
 * 经<b>手写收集器</b>落进断言。全链路零 mock（只 mock 了 llm/http 客户端，DSL 里没有这两类节点）。</p>
 *
 * <p><b>装配照抄 {@code WorkflowInfraIntegrationIT}</b>：不加载 Spring 上下文（本模块无
 * {@code @SpringBootConfiguration}），手动 Hikari + {@link MybatisSqlSessionFactoryBean} +
 * {@link TenantSchemaInterceptor} + {@code openSession(true)}；表结构直接 apply
 * {@link WorkflowDdl}（与生产同一份 DDL，含 checkpoint 两表），不再手抄列定义。</p>
 *
 * <p><b>tag 用裸 {@code @Tag("integration-test")} 而非 {@code @IntegrationTest}</b>：与同目录
 * {@code WorkflowDefinitionDdlIT} 同一约定——后者含 {@code @SpringBootTest}，在本模块会因
 * {@code Unable to find a @SpringBootConfiguration} 变成永远跑不起来的假 IT。裸 tag 同样命中根 pom
 * 的 {@code excludedGroups=integration-test}，默认 {@code mvn test} 不跑，本地用
 * {@code -Pintegration-test -Dtest=JsonGraphWorkflowIT} 手动跑。</p>
 */
@Tag("integration-test")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class JsonGraphWorkflowIT {

    /** 单租户 schema（名字必须满足 TenantAwareDataSource/TenantSchemaInterceptor 的 ^[a-zA-Z_][a-zA-Z0-9_]*$） */
    private static final String SCHEMA = "tenant_json_it";
    private static final long TENANT_ID = 1L;
    /** WorkflowDdl 三条 policy 的 TO 子句角色名，GRANT 时该角色必须已存在，否则 DDL 直接报错 */
    private static final String APP_ROLE = "company_rag_app";

    /** policy 表达式依赖的辅助函数（生产由 sql/init.sql 建在 public），缺它则 CREATE POLICY 直接 function does not exist */
    private static final String CURRENT_TENANT_ID_FN = """
            CREATE OR REPLACE FUNCTION public.current_tenant_id() RETURNS BIGINT AS $$
            BEGIN
                RETURN COALESCE(current_setting('app.tenant_id', true)::BIGINT, 0);
            END;
            $$ LANGUAGE plpgsql STABLE
            """;

    static final String GRAPH_ONE_GATE = "it-budget-one-gate";
    static final String GRAPH_TWO_GATES = "it-budget-two-gates";

    /**
     * 主 DSL：start → template（不碰 LLM/HTTP）→ interrupt(finance_manager) → condition({{approved}}) →
     * 通过分支 tpl_ok/end_ok，拒绝分支 tpl_reject/end_reject。
     *
     * <p>写法约束（均由 {@link GraphSpecValidator} 保存期强制，改一个就不过）：condition 的两条出边必须
     * 带 sourceHandle 且恰好是 {case_0, else}；两个 end 各自必须声明可达的 outputVariable；
     * {@code {{approved}}} 只在 cond_1 上出现，其祖先含 interrupt 节点 gate_1，故合法。</p>
     */
    private static final String DSL_ONE_GATE = """
            {
              "nodes": [
                {"id": "start_1", "type": "start", "name": "开始", "config": {}},
                {"id": "tpl_intro", "type": "template", "name": "生成送审说明",
                 "config": {"template": "预算申请：{{input.topic}}（金额 {{input.amount}} 元），等待人工审批。"}},
                {"id": "gate_1", "type": "interrupt", "name": "预算审批门",
                 "config": {"approverRole": "finance_manager", "note": "请确认预算是否充足"}},
                {"id": "cond_1", "type": "condition", "name": "按审批判决分流",
                 "config": {"conditions": [{"expression": "{{approved}} == true"}]}},
                {"id": "tpl_ok", "type": "template", "name": "通过文案",
                 "config": {"template": "已通过：{{input.topic}}"}},
                {"id": "end_ok", "type": "end", "name": "结束-通过",
                 "config": {"outputVariable": "tpl_ok_output"}},
                {"id": "tpl_reject", "type": "template", "name": "驳回文案",
                 "config": {"template": "已驳回：{{input.topic}}"}},
                {"id": "end_reject", "type": "end", "name": "结束-驳回",
                 "config": {"outputVariable": "tpl_reject_output"}}
              ],
              "edges": [
                {"id": "e1", "source": "start_1", "target": "tpl_intro"},
                {"id": "e2", "source": "tpl_intro", "target": "gate_1"},
                {"id": "e3", "source": "gate_1", "target": "cond_1"},
                {"id": "e4", "source": "cond_1", "target": "tpl_ok", "sourceHandle": "case_0"},
                {"id": "e5", "source": "cond_1", "target": "tpl_reject", "sourceHandle": "else"},
                {"id": "e6", "source": "tpl_ok", "target": "end_ok"},
                {"id": "e7", "source": "tpl_reject", "target": "end_reject"}
              ]
            }
            """;

    /**
     * 第二份 DSL：财务初审 + CEO 终审两级人工门，专供「resume 后再次中断不得发终态事件」这条红线
     * （单门图拓扑上不存在「resume 后再中断」，硬把主 DSL 改成两级会让前两条用例的断言链变糊，
     * 故另立一张图，两个拓扑各自最短）。
     */
    private static final String DSL_TWO_GATES = """
            {
              "nodes": [
                {"id": "start_1", "type": "start", "name": "开始", "config": {}},
                {"id": "gate_1", "type": "interrupt", "name": "财务初审",
                 "config": {"approverRole": "finance_manager", "note": "财务初审"}},
                {"id": "cond_1", "type": "condition", "name": "初审判决",
                 "config": {"conditions": [{"expression": "{{approved}} == true"}]}},
                {"id": "gate_2", "type": "interrupt", "name": "CEO 终审",
                 "config": {"approverRole": "ceo_manager", "note": "大额需 CEO 终审"}},
                {"id": "cond_2", "type": "condition", "name": "终审判决",
                 "config": {"conditions": [{"expression": "{{approved}} == true"}]}},
                {"id": "tpl_ok", "type": "template", "name": "终审通过",
                 "config": {"template": "两级审批通过：{{input.topic}}"}},
                {"id": "end_ok", "type": "end", "name": "结束-通过",
                 "config": {"outputVariable": "tpl_ok_output"}},
                {"id": "tpl_reject", "type": "template", "name": "驳回文案",
                 "config": {"template": "两级审批驳回：{{input.topic}}"}},
                {"id": "end_reject", "type": "end", "name": "结束-驳回",
                 "config": {"outputVariable": "tpl_reject_output"}}
              ],
              "edges": [
                {"id": "e1", "source": "start_1", "target": "gate_1"},
                {"id": "e2", "source": "gate_1", "target": "cond_1"},
                {"id": "e3", "source": "cond_1", "target": "gate_2", "sourceHandle": "case_0"},
                {"id": "e4", "source": "cond_1", "target": "tpl_reject", "sourceHandle": "else"},
                {"id": "e5", "source": "gate_2", "target": "cond_2"},
                {"id": "e6", "source": "cond_2", "target": "tpl_ok", "sourceHandle": "case_0"},
                {"id": "e7", "source": "cond_2", "target": "tpl_reject", "sourceHandle": "else"},
                {"id": "e8", "source": "tpl_ok", "target": "end_ok"},
                {"id": "e9", "source": "tpl_reject", "target": "end_reject"}
              ]
            }
            """;

    /** 通过分支 end 写进 __final_output__ 的确切文本（断言用，与 DSL 必须逐字一致） */
    private static final String PASS_OUTPUT = "已通过：服务器采购";
    /** 拒绝分支 end 写进 __final_output__ 的确切文本（事件里读不到，只用于 state 分支探针） */
    private static final String REJECT_OUTPUT = "已驳回：服务器采购";
    private static final String TWO_GATE_TOPIC = "跨境专线";
    private static final String TWO_GATE_PASS_OUTPUT = "两级审批通过：跨境专线";

    static PostgreSQLContainer<?> pg;
    static HikariDataSource hikari;
    static ObjectMapper objectMapper;
    static JsonGraphCompiler compiler;
    static GraphSpecValidator validator;
    static WorkflowGraphRegistry registry;
    static WorkflowInstanceMapper instanceMapper;
    static WorkflowApprovalTaskMapper taskMapper;
    static WorkflowDefinitionMapper definitionMapper;
    static CapturingInstanceService instanceService;
    static WorkflowApprovalService approvalService;

    /** 手写事件收集器（不用 @RecordApplicationEvents：它只在 Spring 测试上下文里生效，本 IT 无上下文） */
    static final List<Object> PUBLISHED = new CopyOnWriteArrayList<>();
    /** resume 的原始返回值探针：拒绝分支的 __final_output__ 在事件里被强制置 null，只能从 state 侧证分流正确 */
    static final AtomicReference<WorkflowResult> LAST_RESUME = new AtomicReference<>();

    @BeforeAll
    static void setUp() throws Exception {
        pg = new PostgreSQLContainer<>("postgres:16-alpine");
        pg.start();

        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(pg.getJdbcUrl());
        cfg.setUsername(pg.getUsername());
        cfg.setPassword(pg.getPassword());
        cfg.setMaximumPoolSize(10);
        hikari = new HikariDataSource(cfg);

        try (Connection c = hikari.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS " + SCHEMA);
            st.execute(CURRENT_TENANT_ID_FN);
            // WorkflowDdl 的 GRANT 目标角色是硬编码的 company_rag_app，不存在则整段 DDL 报错
            st.execute("DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '" + APP_ROLE + "') THEN "
                    + "CREATE ROLE " + APP_ROLE + " LOGIN PASSWORD '***'; END IF; END $$;");
            // 与生产同一份 DDL：三张业务表 + checkpoint 两表（saver 自建会撞 schema CREATE 权限）
            st.execute(WorkflowDdl.build(SCHEMA));
        }

        // 手动 MyBatis：拦截器按 TenantContext 设 search_path + app.tenant_id
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(hikari);
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new TenantSchemaInterceptor());
        factory.setPlugins(interceptor);
        SqlSessionFactory ssf = factory.getObject();
        ssf.getConfiguration().addMapper(WorkflowInstanceMapper.class);
        ssf.getConfiguration().addMapper(WorkflowApprovalTaskMapper.class);
        ssf.getConfiguration().addMapper(WorkflowDefinitionMapper.class);
        SqlSession session = ssf.openSession(true); // autoCommit
        instanceMapper = session.getMapper(WorkflowInstanceMapper.class);
        taskMapper = session.getMapper(WorkflowApprovalTaskMapper.class);
        definitionMapper = session.getMapper(WorkflowDefinitionMapper.class);

        objectMapper = new ObjectMapper();
        List<NodeSpecHandler> handlers = List.of(
                new StartNodeHandler(),
                new EndNodeHandler(),
                new InterruptNodeHandler(),
                new TemplateNodeHandler(),
                new SetVarNodeHandler(),
                new ConditionNodeHandler(),
                new LlmNodeHandler(mock(WorkflowLlmClient.class)),
                new HttpNodeHandler(mock(WorkflowHttpClient.class)));
        compiler = new JsonGraphCompiler(handlers);
        validator = new GraphSpecValidator(handlers);

        // 走生产的租户级通道（defSource → DB → 编译），不用 registry.register 的全局命名空间：
        // 后者会让 approverRoleOf 命中内置 defs，绕过 DSL 定义的真实取数路径。
        registry = new WorkflowGraphRegistry(hikari);
        registry.setDefSource(new DynamicGraphDefSource(definitionMapper, compiler, objectMapper));

        approvalService = new WorkflowApprovalService(taskMapper, instanceMapper, definitionMapper,
                event -> PUBLISHED.add(event), mock(ApproverGroupMemberMapper.class));
        instanceService = new CapturingInstanceService(registry, instanceMapper, taskMapper, approvalService);
        approvalService.setInstanceService(instanceService);

        ctx("manager"); // 落定义需要租户上下文（RLS + search_path）
        insertDefinition(GRAPH_ONE_GATE, "IT-预算审批-单门", DSL_ONE_GATE);
        insertDefinition(GRAPH_TWO_GATES, "IT-预算审批-两级", DSL_TWO_GATES);
    }

    @AfterAll
    static void tearDown() {
        if (hikari != null) {
            hikari.close();
        }
        if (pg != null) {
            pg.stop();
        }
    }

    @AfterEach
    void clearCtx() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
    }

    static void insertDefinition(String graphId, String name, String specJson) {
        WorkflowDefinition def = new WorkflowDefinition();
        def.setTenantId(TENANT_ID);
        def.setGraphId(graphId);
        def.setName(name);
        def.setDescription("JsonGraphWorkflowIT 自动插入");
        def.setInputSchema("{\"type\":\"object\",\"properties\":{\"topic\":{\"type\":\"string\"}}}");
        def.setSpecJson(specJson);
        def.setStatus("ENABLED");
        def.setCreatedAt(LocalDateTime.now());
        def.setUpdatedAt(LocalDateTime.now());
        definitionMapper.insert(def);
    }

    /** 租户 + 认证上下文（审批 fail-closed 校验读 UserContext.getCurrentUserRole()，角色随用例切换） */
    static void ctx(String role) {
        TenantContext.setTenantId(TENANT_ID);
        TenantContext.setSchema(SCHEMA);
        TenantContext.setSessionId("sess-json-it");
        TenantContext.setUserId(7L);
        SecurityUser su = new SecurityUser(7L, TENANT_ID, List.of(TENANT_ID), "tester", "", role, true);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(su, null, su.getAuthorities()));
    }

    static List<WorkflowCompletedEvent> completedEvents() {
        return PUBLISHED.stream()
                .filter(e -> e instanceof WorkflowCompletedEvent)
                .map(e -> (WorkflowCompletedEvent) e)
                .toList();
    }

    /** 入参整体挂 input 键（与 WorkflowTool.execute 的生产装配一致），DSL 统一写 {{input.xxx}} */
    static Map<String, Object> inputOf(String topic, int amount) {
        return Map.of(WorkflowKeys.INPUT, Map.of("topic", topic, "amount", amount));
    }

    /**
     * ① DSL 必须真能过保存期校验并编成「可 compile 的图」，否则后面三条用例根本起不来；
     * 且必须走 defSource 通道被 registry 真编译一次（{@code getOrCompile} 等价于业务侧
     * {@code ReactAgent.getAndCompileGraph()} 的位置：StateGraph.validateGraph + saver 绑定）。
     */
    @Test
    @Order(1)
    void dslPassesValidatorAndCompilesIntoRunnableGraph() throws Exception {
        ctx("manager");
        GraphSpec spec = objectMapper.readValue(DSL_ONE_GATE, GraphSpec.class);

        assertEquals(List.of(), validator.validate(spec),
                "手写 DSL 未过 GraphSpecValidator（后续用例的拓扑前提被破坏）");

        WorkflowGraphRegistry.GraphDef def = compiler.compile(GRAPH_ONE_GATE, spec);
        assertAll(
                () -> assertEquals(List.of("gate_1"), def.interruptBeforeNodes(),
                        "interrupt 节点未进 interruptBefore，人工门根本不会中断"),
                () -> assertEquals("finance_manager", def.nodeRoles().get("gate_1"),
                        "approverRole 未从 DSL config 取出，审批任务将无人可领"),
                () -> assertEquals(1, def.conditionalEdges().size(), "condition 未编成条件边"),
                // 编译器已自动补 __START__ 入边；end 出边换成 END；条件分流不落普通边
                () -> assertTrue(def.edges().stream()
                                .anyMatch(e -> com.alibaba.cloud.ai.graph.StateGraph.START.equals(e.from)
                                        && "start_1".equals(e.to)),
                        "缺少 __START__ -> start_1 入边，compile 会报 missing Entry Point"));

        assertNotNull(registry.getOrCompile(GRAPH_ONE_GATE),
                "编译出的 GraphDef 无法真编译成 CompiledGraph（StateGraph.validateGraph 未过）");
    }

    /**
     * ② 通过分支：start 中断 → 建单（approverRole 取自 DSL）→ approve(true) → resume 到终点 →
     * 恰发 1 个 COMPLETED 事件，outputText 等于通过分支 end 的 __final_output__。
     */
    @Test
    @Order(2)
    void approvePublishesCompletedEventWithPassBranchFinalOutput() {
        ctx("finance_manager");
        PUBLISHED.clear();
        LAST_RESUME.set(null);

        WorkflowResult r = instanceService.start(GRAPH_ONE_GATE, inputOf("服务器采购", 8000));
        assertTrue(r.interrupted(), "start 必须中断在人工门 gate_1");
        assertNotNull(r.taskId(), "中断必须产生审批任务");
        assertEquals(0, completedEvents().size(), "🔴 仍在等人审批（非终态）时绝不能发终态事件");

        WorkflowApprovalTask task = taskMapper.selectById(r.taskId());
        assertNotNull(task, "审批任务未落库");
        assertAll(
                () -> assertEquals("gate_1", task.getNodeId()),
                () -> assertEquals("finance_manager", task.getApproverRole(),
                        "approverRole 必须来自 DSL interrupt 节点声明"),
                () -> assertEquals("PENDING", task.getStatus()),
                () -> assertEquals("gate_1", instanceMapper.selectById(r.instanceId()).getCurrentNode(),
                        "实例 currentNode 应停在人工门"));

        assertTrue(approvalService.approve(r.taskId(), true).ok, "approve 应成功并驱动 resume 到终点");

        List<WorkflowCompletedEvent> events = completedEvents();
        assertEquals(1, events.size(), "跑到终点必须且只能发 1 个终态事件，实际：" + PUBLISHED);
        WorkflowCompletedEvent ev = events.get(0);
        assertAll(
                () -> assertEquals(WorkflowCompletedEvent.TerminalStatus.COMPLETED, ev.getTerminalStatus()),
                () -> assertEquals(PASS_OUTPUT, ev.getOutputText(),
                        "outputText 必须是 __final_output__，即通过分支 end 的文本"),
                () -> assertEquals(r.instanceId(), ev.getInstanceId()),
                () -> assertEquals(GRAPH_ONE_GATE, ev.getGraphId()),
                () -> assertEquals("IT-预算审批-单门", ev.getGraphName(),
                        "定义名取自 workflow_definition（真 mapper，非 mock）"),
                () -> assertEquals(TENANT_ID, ev.getTenantId()),
                () -> assertEquals("sess-json-it", ev.getOriginSessionId(),
                        "origin 会话必须取实例落库值，否则结果回不到发起人会话"),
                () -> assertEquals(7L, ev.getOriginUserId()),
                () -> assertNull(ev.getDecisionReason(), "通过不应带判决理由"),
                () -> assertEquals("COMPLETED", instanceMapper.selectById(r.instanceId()).getStatus()));
    }

    /**
     * ③ 拒绝分支：reject 必须发 REJECTED 事件 + 判决理由 + outputText 为 null（事件语义），
     * 并且<b>真的走了拒绝分支</b>——事件里读不到输出，故用 resume 返回的最终 state 作分支探针：
     * 路由键必须是 else、__final_output__ 必须是拒绝分支 end 的文本。
     */
    @Test
    @Order(3)
    void rejectPublishesRejectedEventAndTakesElseBranch() {
        ctx("finance_manager");
        PUBLISHED.clear();
        LAST_RESUME.set(null);

        WorkflowResult r = instanceService.start(GRAPH_ONE_GATE, inputOf("服务器采购", 8000));
        assertTrue(r.interrupted());

        assertThrows(BizException.class,
                () -> approvalService.reject(r.taskId(), "  "),
                "拒绝必须强制填理由（空白串也要拒）");

        assertTrue(approvalService.reject(r.taskId(), "预算不足").ok, "reject 应成功并驱动 resume 到终点");

        List<WorkflowCompletedEvent> events = completedEvents();
        assertEquals(1, events.size(), "拒绝到终点也必须发 1 个终态事件，实际：" + PUBLISHED);
        WorkflowCompletedEvent ev = events.get(0);
        assertAll(
                () -> assertEquals(WorkflowCompletedEvent.TerminalStatus.REJECTED, ev.getTerminalStatus(),
                        "terminalStatus 取自审批判决，拒绝不能记成 COMPLETED"),
                () -> assertEquals("预算不足", ev.getDecisionReason()),
                () -> assertNull(ev.getOutputText(), "REJECTED 事件的 outputText 必须为 null"));

        WorkflowResult resumed = LAST_RESUME.get();
        assertNotNull(resumed, "resume 未被调用，审批没有真的驱动图");
        NodeOutput out = assertInstanceOf(NodeOutput.class, resumed.output());
        assertAll(
                () -> assertEquals("else", out.state().value(WorkflowKeys.ROUTE_PREFIX + "cond_1").orElse(null),
                        "🔴 condition 未按 approved=false 走 else，拒绝分支根本没被执行"),
                () -> assertEquals(REJECT_OUTPUT, out.state().value(WorkflowKeys.FINAL_OUTPUT).orElse(null),
                        "🔴 终点输出不是拒绝分支 end 的文本，说明分流跑错"));
    }

    /**
     * ④ 多人工门：resume 后又中断属于「继续等人」，不是终态，绝不发事件；
     * 第二道门的审批角色同样来自 DSL（错误角色审批必须被 fail-closed 拒掉），直到最后一道门通过才发事件。
     */
    @Test
    @Order(4)
    void secondInterruptAfterResumePublishesNoEventUntilLastGateApproved() {
        ctx("finance_manager");
        PUBLISHED.clear();
        LAST_RESUME.set(null);

        WorkflowResult r = instanceService.start(GRAPH_TWO_GATES, inputOf(TWO_GATE_TOPIC, 500000));
        assertTrue(r.interrupted(), "start 应中断在第一道门 gate_1");
        assertEquals(0, completedEvents().size(), "🔴 首次中断不得发终态事件");

        assertTrue(approvalService.approve(r.taskId(), true).ok);

        assertEquals(0, completedEvents().size(),
                "🔴 resume 后又中断（继续等 CEO 终审）绝不能发终态事件，实际：" + PUBLISHED);
        assertEquals("INTERRUPTED", instanceMapper.selectById(r.instanceId()).getStatus(),
                "再中断后实例应保持 INTERRUPTED，不能被误置 COMPLETED");

        List<WorkflowApprovalTask> pending = approvalService.listPending("ceo_manager");
        assertEquals(1, pending.size(), "第二道门应产生且仅产生 1 张待办");
        WorkflowApprovalTask second = pending.get(0);
        assertEquals("gate_2", second.getNodeId());
        assertEquals("ceo_manager", second.getApproverRole(), "第二道门的 approverRole 也必须来自 DSL");

        // 此刻上下文仍是 finance_manager：DSL 声明的角色必须真的参与 fail-closed 鉴权
        assertThrows(WorkflowApprovalService.ForbiddenException.class,
                () -> approvalService.approve(second.getId(), true),
                "finance_manager 不应能领走声明为 ceo_manager 的单");

        ctx("ceo_manager");
        assertTrue(approvalService.approve(second.getId(), true).ok, "终审通过应驱动 resume 到终点");

        List<WorkflowCompletedEvent> events = completedEvents();
        assertEquals(1, events.size(), "只有最后一道门通过（真正到终点）才发 1 个事件，实际：" + PUBLISHED);
        WorkflowCompletedEvent ev = events.get(0);
        assertAll(
                () -> assertEquals(WorkflowCompletedEvent.TerminalStatus.COMPLETED, ev.getTerminalStatus()),
                () -> assertEquals(TWO_GATE_PASS_OUTPUT, ev.getOutputText()),
                () -> assertEquals(r.instanceId(), ev.getInstanceId()));
    }

    /** 捕获 resume 返回值，用于验证 condition 分流真的落到了某个分支（事件侧被刻意抹掉了拒绝输出）。 */
    static class CapturingInstanceService extends WorkflowInstanceService {
        CapturingInstanceService(WorkflowGraphRegistry registry,
                                 WorkflowInstanceMapper instanceMapper,
                                 WorkflowApprovalTaskMapper taskMapper,
                                 WorkflowApprovalService approvalService) {
            super(registry, instanceMapper, taskMapper, approvalService);
        }

        @Override
        public WorkflowResult resume(Long instanceId, Map<String, Object> updates) {
            WorkflowResult r = super.resume(instanceId, updates);
            LAST_RESUME.set(r);
            return r;
        }
    }
}
