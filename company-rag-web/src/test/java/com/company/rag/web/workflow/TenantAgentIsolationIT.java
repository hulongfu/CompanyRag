package com.company.rag.web.workflow;

import com.company.rag.agent.tool.AgentTool;
import com.company.rag.agent.tool.AgentToolRegistry;
import com.company.rag.common.service.AuditLogService;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.service.WorkflowInstanceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.stereotype.Component;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 跨租户工作流工具泄漏红线（spec 验收 #1 / #10）。
 *
 * <p><b>为什么自建最小上下文而不是复用 {@code @IntegrationTest}</b>：完整应用上下文需要真 PG + Redis + ES
 * 才起得来，没法当回归闸常跑；而本 IT 要守的三件事全是「装配语义」问题——{@link WorkflowTool} 刻意不是
 * {@code @Component}，一旦被误标，就会被 {@link AgentToolRegistry} 的 {@code List<AgentTool>} 构造注入
 * 自动收集，从而对<b>所有</b>租户开放。这个失效模式与数据库无关，所以把 {@link WorkflowToolSource} 与
 * {@link AgentToolRegistry} 在最小上下文里真实装到一起，是更强且可常跑的闸；
 * RLS 的行级行为本身由 workflow 侧 {@code WorkflowDefinitionDdlIT} 覆盖。</p>
 *
 * <p>fake mapper 模拟 RLS 的可见性结果：{@code selectAllForTenant()} 只返回当前 TenantContext 租户的行——
 * 与生产语义等价（Mapper 不写 tenant_id 条件，过滤完全交给 RLS policy）。</p>
 */
@Tag("integration-test")
@ActiveProfiles("dev")
@SpringBootTest(classes = TenantAgentIsolationIT.TestApp.class)
class TenantAgentIsolationIT {

    private static final String GRAPH_A = "wf-a";
    private static final String GRAPH_B = "wf-b";
    private static final long TENANT_A = 101L;
    private static final long TENANT_B = 202L;

    /** 放一个真实共享工具进容器，用于证明共享工具与租户工作流是两条不相交的通道 */
    private static final String SHARED_TOOL_NAME = "shared-echo";

    @Autowired
    ApplicationContext context;

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void tenantBNeverSeesTenantADefinition() {
        WorkflowToolSource source = context.getBean(WorkflowToolSource.class);

        TenantContext.setTenantId(TENANT_A);
        List<String> namesOfA = toolNames(source);
        assertTrue(namesOfA.contains(GRAPH_A), "租户 A 应看到自己的启用定义 wf-a，实际=" + namesOfA);

        TenantContext.setTenantId(TENANT_B);
        List<String> namesOfB = toolNames(source);
        assertFalse(namesOfB.contains(GRAPH_A),
                "🔴 红线：租户 B 的工具列表出现了租户 A 的 wf-a，实际=" + namesOfB);
        assertTrue(namesOfB.contains(GRAPH_B), "租户 B 应看到自己的 wf-b，实际=" + namesOfB);
    }

    /**
     * 泄漏面的机器化表达：工作流工具绝不进共享 registry。
     * 任何人给 {@link WorkflowTool} 加上 {@code @Component}，本断言立刻失败。
     */
    @Test
    void workflowToolNeverEntersSharedAgentToolRegistry() {
        AgentToolRegistry registry = context.getBean(AgentToolRegistry.class);

        assertFalse(WorkflowTool.class.isAnnotationPresent(Component.class),
                "WorkflowTool 一旦被标成 @Component 就会被 AgentToolRegistry 自动收集，形成跨租户泄漏");

        TenantContext.setTenantId(TENANT_A);
        assertFalse(registry.hasTool(GRAPH_A),
                "🔴 红线：共享 AgentToolRegistry 里出现了工作流工具 wf-a，等于对所有租户开放");
        assertTrue(registry.hasTool(SHARED_TOOL_NAME),
                "前置条件被破坏：共享工具未被 registry 收集，本断言将失去意义");
    }

    /** 停用即对 LLM 隐藏（不删数据、可回退）：重建工具列表后不再出现，重新启用后恢复 */
    @Test
    void disabledDefinitionDisappearsFromRebuiltTenantTools() {
        WorkflowToolSource source = context.getBean(WorkflowToolSource.class);

        TenantContext.setTenantId(TENANT_A);
        assertTrue(toolNames(source).contains(GRAPH_A), "停用前应可见");

        FakeDefinitionStore.toggleStatus(TENANT_A, GRAPH_A);
        List<String> afterDisable = toolNames(source);
        assertFalse(afterDisable.contains(GRAPH_A), "DISABLED 后仍暴露 wf-a，实际=" + afterDisable);

        FakeDefinitionStore.toggleStatus(TENANT_A, GRAPH_A);
        assertTrue(toolNames(source).contains(GRAPH_A), "重新启用后应恢复可见（启停可回退）");
    }

    /** 无租户上下文时不暴露任何工作流：宁可少给工具，也不能把「租户未知」当成某个租户处理 */
    @Test
    void noTenantContextExposesNoWorkflowTools() {
        TenantContext.clear();
        assertTrue(toolNames(context.getBean(WorkflowToolSource.class)).isEmpty(),
                "无租户上下文却返回了工作流工具");
    }

    private static List<String> toolNames(WorkflowToolSource source) {
        return source.toolsForCurrentTenant().stream().map(AgentTool::getName).toList();
    }

    // ---- 最小装配：只装本 IT 需要真实协作的两个组件，其余依赖用 mock 顶掉 ----

    @SpringBootConfiguration
    @Import({WorkflowToolSource.class, TestBeans.class})
    static class TestApp {
    }

    @TestConfiguration
    static class TestBeans {

        @Bean
        WorkflowDefinitionMapper definitionMapper() {
            WorkflowDefinitionMapper mapper = mock(WorkflowDefinitionMapper.class);
            when(mapper.selectAllForTenant()).thenAnswer(inv -> FakeDefinitionStore.forCurrentTenant());
            when(mapper.selectByGraphId(any())).thenAnswer(inv ->
                    FakeDefinitionStore.find(TenantContext.getTenantId(), inv.getArgument(0)));
            return mapper;
        }

        @Bean
        WorkflowInstanceService instanceService() {
            // 本 IT 只关心「暴露哪些工具」，不触发执行链路
            return mock(WorkflowInstanceService.class);
        }

        @Bean
        AgentTool sharedEchoTool() {
            return new AgentTool() {
                @Override
                public String getName() {
                    return SHARED_TOOL_NAME;
                }

                @Override
                public String getDescription() {
                    return "共享回声工具";
                }

                @Override
                public Map<String, Object> getParameterSchema() {
                    return Map.of("type", "object", "properties", Map.of());
                }

                @Override
                public String execute(Map<String, Object> params) {
                    return String.valueOf(params);
                }
            };
        }

        /** AgentToolRegistry 有 @Autowired 字段依赖审计服务，最小上下文必须提供，否则上下文起不来 */
        @Bean
        AuditLogService auditLogService() {
            return mock(AuditLogService.class);
        }

        @Bean
        AgentToolRegistry agentToolRegistry(List<AgentTool> tools) {
            return new AgentToolRegistry(tools);
        }
    }

    /** 内存版定义表：按租户分行，模拟 RLS「只返回当前租户」的可见性 */
    static final class FakeDefinitionStore {

        private static final Map<Long, Map<String, WorkflowDefinition>> ROWS = new HashMap<>();

        static {
            rows(TENANT_A).put(GRAPH_A, row(TENANT_A, GRAPH_A, "ENABLED"));
            rows(TENANT_B).put(GRAPH_B, row(TENANT_B, GRAPH_B, "ENABLED"));
        }

        private FakeDefinitionStore() {
        }

        private static Map<String, WorkflowDefinition> rows(long tenantId) {
            return ROWS.computeIfAbsent(tenantId, k -> new HashMap<>());
        }

        private static WorkflowDefinition row(long tenantId, String graphId, String status) {
            WorkflowDefinition d = new WorkflowDefinition();
            d.setId(tenantId * 100 + Math.abs(graphId.hashCode() % 97));
            d.setTenantId(tenantId);
            d.setGraphId(graphId);
            d.setName(graphId);
            d.setDescription("IT 用定义");
            d.setInputSchema("{\"type\":\"object\",\"properties\":{}}");
            d.setSpecJson("{\"nodes\":[],\"edges\":[]}");
            d.setStatus(status);
            d.setCreatedAt(LocalDateTime.now());
            d.setUpdatedAt(LocalDateTime.now());
            return d;
        }

        static List<WorkflowDefinition> forCurrentTenant() {
            Long tenantId = TenantContext.getTenantId();
            if (tenantId == null) {
                return List.of();
            }
            return List.copyOf(rows(tenantId).values());
        }

        static WorkflowDefinition find(Long tenantId, String graphId) {
            return tenantId == null ? null : rows(tenantId).get(graphId);
        }

        static void toggleStatus(long tenantId, String graphId) {
            WorkflowDefinition d = rows(tenantId).get(graphId);
            assertNotNull(d, "前置条件被破坏：定义行不存在 " + graphId);
            d.setStatus("ENABLED".equals(d.getStatus()) ? "DISABLED" : "ENABLED");
        }
    }
}
