package com.company.rag.agent.approve;

import com.company.rag.agent.config.ApprovalProperties;
import com.company.rag.agent.tool.AgentTool;
import com.company.rag.agent.tool.AgentToolRegistry;
import com.company.rag.tenant.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AgentApprovalToolRegistry} 契约测试。
 *
 * <p>核心红线：注册集合必须受 {@code approval.enabled} 总开关约束。开关默认关闭，
 * 若只按「高危集 ∪ 自声明」装配，默认配置下所有高危工具都会被 HITL 挂起且无人审批，
 * 等于把系统挂死。另一半是「注册集合」与「执行期判定」同源，不得两处规则漂移。
 */
class AgentApprovalToolRegistryTest {

    private AgentToolRegistry agentToolRegistry;
    private ToolApprovalService approvalService;
    private ApprovalProperties props;
    private AgentApprovalToolRegistry registry;

    @BeforeEach
    void setUp() {
        agentToolRegistry = new AgentToolRegistry(java.util.List.of(
                tool("execute", false),          // 命中高危兜底集
                tool("database_query", true),    // 工具自声明
                tool("knowledge_search", false))); // 不需要审批
        approvalService = new ToolApprovalService(
                org.mockito.Mockito.mock(ToolApprovalRequestMapper.class), props = new ApprovalProperties(),
                new com.company.rag.agent.approve.ToolApprovalMetrics(
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()));
        props.setHighRiskTools("execute");
        registry = new AgentApprovalToolRegistry(agentToolRegistry, approvalService, props);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void whenDisabled_returnsEmptySet() {
        // 默认关闭：零挂起。若此断言失败，默认配置下系统会被自己的审批门挂死
        props.setEnabled(false);
        assertTrue(registry.approvalToolNames().isEmpty());
    }

    @Test
    void whenEnabled_returnsHighRiskUnionSelfDeclared() {
        props.setEnabled(true);
        Set<String> names = registry.approvalToolNames();

        assertEquals(Set.of("execute", "database_query"), names);
        // 未命中任何规则的工具不得被纳入，否则会凭空多出审批阻塞点
        assertFalse(names.contains("knowledge_search"));
    }

    @Test
    void whenEnabledButNoToolsNeedApproval_returnsEmptySet() {
        props.setEnabled(true);
        props.setHighRiskTools("");
        AgentToolRegistry onlySafe = new AgentToolRegistry(
                java.util.List.of(tool("knowledge_search", false)));
        AgentApprovalToolRegistry r = new AgentApprovalToolRegistry(onlySafe, approvalService, props);

        assertTrue(r.approvalToolNames().isEmpty());
    }

    @Test
    void blankHighRiskConfig_doesNotMatchEmptyToolName() {
        // 高危集为空串时必须解析为空集合；若 split 后未过滤空串，会让名为 "" 的键意外命中
        props.setEnabled(true);
        props.setHighRiskTools(" , ");
        assertTrue(registry.approvalToolNames().contains("database_query"));
        assertFalse(registry.approvalToolNames().contains(""));
    }

    private static AgentTool tool(String name, boolean requiresApproval) {
        return new AgentTool() {
            @Override
            public String getName() {
                return name;
            }

            @Override
            public String getDescription() {
                return name;
            }

            @Override
            public Map<String, Object> getParameterSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }

            @Override
            public boolean requiresApproval() {
                return requiresApproval;
            }

            @Override
            public String execute(Map<String, Object> params) {
                return "ok";
            }
        };
    }
}