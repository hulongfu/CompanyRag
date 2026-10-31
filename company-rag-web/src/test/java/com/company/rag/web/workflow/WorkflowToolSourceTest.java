package com.company.rag.web.workflow;

import com.company.rag.agent.tool.AgentTool;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.service.WorkflowInstanceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.stereotype.Component;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link WorkflowToolSource} 契约：租户工具源的可见性与容错。
 *
 * <p>三条红线：无租户上下文绝不查库（防跨租户快照泄漏）；只有 ENABLED 定义成工具；
 * 定义表异常（DDL 未部署等）不能打穿 Agent 构建。另有防回归断言：
 * WorkflowTool 严禁 @Component，否则 AgentToolRegistry 会把租户工作流泄漏给全部租户。</p>
 */
class WorkflowToolSourceTest {

    private WorkflowDefinitionMapper definitionMapper;
    private WorkflowInstanceService instanceService;
    private WorkflowToolSource source;

    private static WorkflowDefinition def(String graphId, String status) {
        WorkflowDefinition d = new WorkflowDefinition();
        d.setGraphId(graphId);
        d.setName(graphId);
        d.setDescription("desc-" + graphId);
        d.setInputSchema("{\"type\":\"object\",\"properties\":{}}");
        d.setStatus(status);
        return d;
    }

    @BeforeEach
    void setUp() {
        definitionMapper = mock(WorkflowDefinitionMapper.class);
        instanceService = mock(WorkflowInstanceService.class);
        source = new WorkflowToolSource(definitionMapper, instanceService);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void noTenantContextReturnsEmptyWithoutTouchingMapper() {
        TenantContext.clear();
        assertThat(source.toolsForCurrentTenant()).isEmpty();
        verifyNoInteractions(definitionMapper);
    }

    @Test
    void onlyEnabledDefinitionsBecomeTools() {
        TenantContext.setTenantId(1L);
        when(definitionMapper.selectAllForTenant()).thenReturn(
                List.of(def("wf-a", "ENABLED"), def("wf-b", "DISABLED")));

        List<AgentTool> tools = source.toolsForCurrentTenant();

        assertThat(tools).hasSize(1);
        assertThat(tools.get(0).getName()).isEqualTo("wf-a");
    }

    @Test
    void workflowToolMustNotBeASpringComponent() {
        // 成 Bean 即被 AgentToolRegistry 自动收集 → 所有租户 ReactAgent 都能看到别租户流程
        assertThat(WorkflowTool.class.isAnnotationPresent(Component.class)).isFalse();
    }

    @Test
    void mapperFailureDegradesToEmptyListInsteadOfBreakingAgentBuild() {
        TenantContext.setTenantId(1L);
        when(definitionMapper.selectAllForTenant()).thenThrow(new RuntimeException("table missing"));

        assertThatCode(() -> source.toolsForCurrentTenant()).doesNotThrowAnyException();
        assertThat(source.toolsForCurrentTenant()).isEmpty();
    }
}
