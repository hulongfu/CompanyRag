package com.company.rag.workflow.integration;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.company.rag.common.security.SecurityUser;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.interceptor.TenantSchemaInterceptor;
import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.domain.model.WorkflowInstance;
import com.company.rag.workflow.domain.repository.ApproverGroupMemberMapper;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.domain.repository.WorkflowInstanceMapper;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import com.company.rag.workflow.engine.WorkflowKeys;
import com.company.rag.workflow.service.WorkflowApprovalService;
import com.company.rag.workflow.service.WorkflowInstanceService;
import com.company.rag.workflow.service.WorkflowResult;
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
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 真 PG 集成测试（Testcontainers + 手动 MyBatis 装配）。
 *
 * <p>不加载完整 Spring 上下文（避免 Redis 等外部依赖）：手动构建 Hikari 数据源、
 * 带 {@link TenantSchemaInterceptor} 的 SqlSessionFactory、并 new 出各 service bean。
 * 覆盖：全链路、双 approve 只一生效、🔴跨租户 checkpoint 互不可见（红线）、Q9 resume 失败补偿+重试。</p>
 *
 * <p><b>类名以 {@code IT} 结尾并带 {@code @Tag("integration-test")}</b>：本类会启动 Testcontainers
 * 真 PG，而 CI 的构建阶段不带 Docker。改名前本类叫 {@code *Test}，既不被
 * {@code -DexcludedGroups=integration-test} 排除（因为没打标签），也不被
 * {@code scripts/check-it-tags.sh} 扫到（因为只扫 {@code *IT.java}），
 * 于是在无 Docker 的 runner 上必然失败。两个条件缺一不可，改动前请先读
 * {@code docs/deployment/agent-tool-approval-gray-release.md}。</p>
 */
@Tag("integration-test")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WorkflowInfraIntegrationIT {

    static PostgreSQLContainer<?> pg;
    static HikariDataSource hikari;
    static WorkflowGraphRegistry registry;
    static WorkflowInstanceMapper instanceMapper;
    static WorkflowApprovalTaskMapper taskMapper;
    static WorkflowInstanceService instanceService;
    static WorkflowApprovalService approvalService;

    /** resume 后 gateA 实际看到的 checkpoint 业务字段（探针，用于验证 checkpoint 状态是否真的恢复） */
    static final java.util.concurrent.atomic.AtomicReference<Object> RESUMED_DOCUMENT_ID =
            new java.util.concurrent.atomic.AtomicReference<>();
    static final java.util.concurrent.atomic.AtomicReference<Object> RESUMED_TENANT_SNAPSHOT =
            new java.util.concurrent.atomic.AtomicReference<>();
    static final java.util.concurrent.atomic.AtomicReference<Object> RESUMED_APPROVED =
            new java.util.concurrent.atomic.AtomicReference<>();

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

        // 建两个租户 schema 及其业务表（checkpoint 表由 saver 首次 ensureTablesForCurrentTenant 动态建）
        try (Statement st = hikari.getConnection().createStatement()) {
            for (String schema : List.of("tenant_1", "tenant_2")) {
                st.execute("CREATE SCHEMA IF NOT EXISTS " + schema);
                // 列定义必须与 WorkflowDdl 保持一致（含 NOT NULL），否则 start() 的
                // 「thread_id 依赖自增 id」这条约束在测试库里永远不会被触发。
                st.execute("CREATE TABLE IF NOT EXISTS " + schema + ".workflow_instance ("
                        + "id BIGSERIAL PRIMARY KEY, tenant_id BIGINT NOT NULL, graph_id VARCHAR(128) NOT NULL, status VARCHAR(32) NOT NULL, "
                        + "current_node VARCHAR(128), interrupted_at VARCHAR(128), thread_id VARCHAR(256) NOT NULL, "
                        // origin_* 两列必须与 WorkflowDdl 同步：实体字段一旦映射到 insert，缺列即 42703
                        + "created_by VARCHAR(64), created_at TIMESTAMP DEFAULT now(), updated_at TIMESTAMP DEFAULT now(), "
                        + "origin_session_id VARCHAR(128), origin_user_id BIGINT, "
                        // idempotency_key 必须与 WorkflowDdl 同步：实体字段一旦映射到 insert，缺列即 42703
                        + "idempotency_key VARCHAR(128))");
                st.execute("CREATE TABLE IF NOT EXISTS " + schema + ".workflow_approval_task ("
                        + "id BIGSERIAL PRIMARY KEY, tenant_id BIGINT, instance_id BIGINT, node_id VARCHAR(128), "
                        + "approver_role VARCHAR(64), status VARCHAR(32), payload_json TEXT, "
                        + "decision_reason VARCHAR(512), document_id BIGINT, decided_at TIMESTAMP, "
                        + "created_at TIMESTAMP DEFAULT now())");
            }
        }

        // 手动 MyBatis：拦截器负责按 TenantContext 设 search_path
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(hikari);
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new TenantSchemaInterceptor());
        factory.setPlugins(interceptor);
        SqlSessionFactory ssf = factory.getObject();
        ssf.getConfiguration().addMapper(WorkflowInstanceMapper.class);
        ssf.getConfiguration().addMapper(WorkflowApprovalTaskMapper.class);
        SqlSession session = ssf.openSession(true); // autoCommit
        instanceMapper = session.getMapper(WorkflowInstanceMapper.class);
        taskMapper = session.getMapper(WorkflowApprovalTaskMapper.class);

        registry = new WorkflowGraphRegistry(hikari);
        registry.register(demoGraphDef());

        // 本测试只覆盖实例/审批链路与 checkpoint 隔离，终态事件不在关注点内：
        // 事件依赖（定义查询、发布器）以 mock 占位，避免为一个构造参数把 MyBatis 装配铺开
        approvalService = new WorkflowApprovalService(taskMapper,
                mock(WorkflowInstanceMapper.class), mock(WorkflowDefinitionMapper.class),
                mock(ApplicationEventPublisher.class), mock(ApproverGroupMemberMapper.class));
        instanceService = new WorkflowInstanceService(registry, instanceMapper, taskMapper, approvalService);
        approvalService.setInstanceService(instanceService);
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

    static WorkflowGraphRegistry.GraphDef demoGraphDef() {
        return new WorkflowGraphRegistry.GraphDef() {
            @Override
            public String graphId() {
                return "demo-approval";
            }

            @Override
            public List<NodeAction> nodes() {
                NodeAction start = new NodeAction() {
                    @Override
                    public String nodeId() {
                        return "start";
                    }

                    @Override
                    public Map<String, Object> apply(OverAllState s) {
                        return Map.of("result", "started");
                    }
                };
                NodeAction gateA = new NodeAction() {
                    @Override
                    public String nodeId() {
                        return "gateA";
                    }

                    @Override
                    public Map<String, Object> apply(OverAllState s) {
                        // gateA 是 interruptBefore 节点：start 时不执行，只在 resume 后执行一次，
                        // 因此这里捕获的就是「resume 从 checkpoint 恢复出来的状态」。
                        RESUMED_DOCUMENT_ID.compareAndSet(null, s.data().get("documentId"));
                        RESUMED_TENANT_SNAPSHOT.compareAndSet(null, s.data().get(WorkflowKeys.TENANT_CONTEXT));
                        RESUMED_APPROVED.compareAndSet(null, s.data().get(WorkflowKeys.APPROVED));
                        boolean approved = s.value(WorkflowKeys.APPROVED, Boolean.class).orElse(false);
                        return Map.of("result", approved ? "approved" : "rejected");
                    }
                };
                return List.of(start, gateA);
            }

            @Override
            public List<WorkflowGraphRegistry.Edge> edges() {
                return List.of(
                        new WorkflowGraphRegistry.Edge(StateGraph.START, "start"),
                        new WorkflowGraphRegistry.Edge("start", "gateA"),
                        new WorkflowGraphRegistry.Edge("gateA", StateGraph.END));
            }

            @Override
            public List<String> interruptBeforeNodes() {
                return List.of("gateA");
            }
        };
    }

    /**
     * 切换租户上下文（schema 路由 + 认证上下文）。
     * 遗留②后审批链路 fail-closed 依赖 UserContext.getCurrentUserRole()，
     * 故 ctx 同时写入已认证安全上下文（角色 manager，匹配 demo 图 gateA 的 approverRole）。
     */
    static void ctx(long tenantId, String schema) {
        TenantContext.setTenantId(tenantId);
        TenantContext.setSchema(schema);
        SecurityUser su = new SecurityUser(7L, tenantId, List.of(tenantId), "tester", "", "manager", true);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(su, null, su.getAuthorities()));
    }

    @AfterEach
    void clearCtx() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
    }

    @Test
    @Order(1)
    void full_lifecycle_start_interrupt_approve_complete() {
        ctx(1L, "tenant_1");
        WorkflowResult r = instanceService.start("demo-approval", Map.of());
        assertTrue(r.interrupted(), "start 应中断在人工门 gateA");
        assertNotNull(r.taskId(), "中断应产生审批任务");

        WorkflowApprovalService.ApproveResult ar = approvalService.approve(r.taskId(), true);
        assertTrue(ar.ok, "审批应成功并驱动 resume 完成");
        assertTrue(approvalService.listPending("manager").isEmpty(), "完成后应无 PENDING 待办");
    }

    @Test
    @Order(2)
    void two_approves_only_one_wins() {
        ctx(1L, "tenant_1");
        WorkflowResult r = instanceService.start("demo-approval", Map.of());
        approvalService.approve(r.taskId(), true);
        assertThrows(WorkflowApprovalService.ConflictException.class,
                () -> approvalService.approve(r.taskId(), true),
                "第二次 approve 应因非 PENDING 抛 ConflictException");
    }

    @Test
    @Order(3)
    void cross_tenant_checkpoint_invisible() throws Exception {
        // 租户 1 落中断 checkpoint
        ctx(1L, "tenant_1");
        WorkflowResult r = instanceService.start("demo-approval", Map.of());
        String threadId = "wf:1:" + r.instanceId();

        // 切到租户 2：编译其专属 saver（独立内存缓存）+ 建（空的）checkpoint 表，再按租户1 的 threadId 查询
        ctx(2L, "tenant_2");
        registry.getOrCompile("demo-approval");
        registry.getSaver("demo-approval").ensureTablesForCurrentTenant(false);
        Optional<Checkpoint> cp = registry.getSaver("demo-approval")
                .get(RunnableConfig.builder().threadId(threadId).build());
        assertTrue(cp.isEmpty(), "🔴 红线：租户2 不可见 租户1 的 checkpoint");

        // 待办隔离
        ctx(2L, "tenant_2");
        assertTrue(approvalService.listPending("manager").stream()
                        .allMatch(t -> Long.valueOf(2L).equals(t.getTenantId())),
                "租户2 待办只应含 tenantId=2");
        assertTrue(approvalService.listPending("manager").isEmpty(),
                "租户2 不应看到 租户1 的待办");
    }

    @Test
    @Order(4)
    void q9_resume_failure_rollback_then_retry() {
        FailingInstanceService failing = new FailingInstanceService(
                registry, instanceMapper, taskMapper, approvalService);
        approvalService.setInstanceService(failing);
        try {
            ctx(1L, "tenant_1");
            WorkflowResult r = instanceService.start("demo-approval", Map.of());
            Long taskId = r.taskId();

            assertThrows(WorkflowApprovalService.ResumeFailedException.class,
                    () -> approvalService.approve(taskId, true),
                    "resume 注入失败应抛 ResumeFailedException");
            assertEquals("PENDING", taskMapper.selectById(taskId).getStatus(),
                    "Q9 补偿：resume 失败后 task 应回滚到 PENDING");
            assertEquals("INTERRUPTED", instanceMapper.selectById(r.instanceId()).getStatus(),
                    "resume 失败后实例应保持 INTERRUPTED");

            approvalService.setInstanceService(instanceService); // 恢复真实 service 重试
            WorkflowApprovalService.ApproveResult ar = approvalService.resumeRetry(taskId, true);
            assertTrue(ar.ok, "resumeRetry 应成功完成");
        } finally {
            approvalService.setInstanceService(instanceService);
        }
    }

    /**
     * resume 必须把 start 写入的业务字段从 checkpoint 恢复回 state，并把审批决策注入进去。
     * 业务图（doc-publish-approval）的生效节点强依赖这三项：documentId 缺失直接抛
     * BizException，租户快照缺失则 TenantAwareNodeAction fail-closed，approved 缺失按拒绝处理。
     */
    @Test
    @Order(5)
    void resume_restores_checkpoint_state_and_injected_decision() {
        ctx(1L, "tenant_1");
        RESUMED_DOCUMENT_ID.set(null);
        RESUMED_TENANT_SNAPSHOT.set(null);
        RESUMED_APPROVED.set(null);

        WorkflowResult r = instanceService.start("demo-approval", Map.of("documentId", 42L));
        assertTrue(r.interrupted(), "start 应中断在 gateA");

        WorkflowApprovalService.ApproveResult ar = approvalService.approve(r.taskId(), true);
        assertTrue(ar.ok, "approve 应成功驱动 resume");

        assertAll(
                () -> assertEquals(42L, RESUMED_DOCUMENT_ID.get(),
                        "🔴 resume 后节点必须能看到 start 写入的 documentId（checkpoint 状态恢复）"),
                () -> assertNotNull(RESUMED_TENANT_SNAPSHOT.get(),
                        "🔴 resume 后节点必须能看到租户快照，否则 TenantAwareNodeAction 直接 fail-closed"),
                () -> assertEquals(Boolean.TRUE, RESUMED_APPROVED.get(),
                        "🔴 approve(true) 注入的 approved 必须进入 state"));
    }

    /** 注入一次 resume 失败，用于验证 Q9 补偿+重试。 */
    static class FailingInstanceService extends WorkflowInstanceService {
        private boolean failOnce = true;

        FailingInstanceService(WorkflowGraphRegistry registry,
                               WorkflowInstanceMapper instanceMapper,
                               WorkflowApprovalTaskMapper taskMapper,
                               WorkflowApprovalService approvalService) {
            super(registry, instanceMapper, taskMapper, approvalService);
        }

        @Override
        public WorkflowResult resume(Long instanceId, Map<String, Object> updates) {
            if (failOnce) {
                failOnce = false;
                throw new RuntimeException("injected resume failure (Q9)");
            }
            return super.resume(instanceId, updates);
        }
    }
}
