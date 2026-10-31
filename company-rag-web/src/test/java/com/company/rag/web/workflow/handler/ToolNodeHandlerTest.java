package com.company.rag.web.workflow.handler;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.company.rag.agent.tool.AgentTool;
import com.company.rag.agent.tool.AgentToolRegistry;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.VariableResolver;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * tool 节点只经 AgentToolRegistry 调共享工具：租户工作流工具不在 registry，
 * 因此工作流里不可能套娃调用别租户流程——本测试用「未注册即拒」固化的正是这条安全约束。
 */
class ToolNodeHandlerTest {

    private final AgentToolRegistry registry = mock(AgentToolRegistry.class);
    private final ToolNodeHandler handler = new ToolNodeHandler(registry);
    private final HandlerContext ctx = new HandlerContext(new VariableResolver());

    @Test
    void typeIsTool() {
        assertThat(handler.type()).isEqualTo("tool");
    }

    @Test
    void rendersParamsAndWritesToolResultToNodeOutput() throws Exception {
        AgentTool shared = mock(AgentTool.class);
        when(registry.hasTool("send_mail")).thenReturn(true);
        when(registry.getTool("send_mail")).thenReturn(shared);
        when(shared.execute(any())).thenReturn("已发送");

        NodeAction action = handler.compile(
                new NodeSpec("t_1", "tool", "发邮件",
                        Map.of("toolName", "send_mail",
                                "params", Map.of("topic", "关于{{input.topic}}"))), ctx);

        Map<String, Object> state = new HashMap<>();
        state.put(WorkflowKeys.TENANT_CONTEXT, TenantContextSnapshot.of(9L, "tenant_9"));
        state.put("input", Map.of("topic", "报销"));

        Map<String, Object> out = action.apply(new OverAllState(state));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(shared).execute(captor.capture());
        assertThat(captor.getValue()).containsEntry("topic", "关于报销");
        assertThat(out).containsEntry("t_1" + WorkflowKeys.OUTPUT_SUFFIX, "已发送");
    }

    @Test
    void unregisteredToolYieldsErrorTextWithoutExecution() throws Exception {
        when(registry.hasTool(anyString())).thenReturn(false);

        NodeAction action = handler.compile(
                new NodeSpec("t_2", "tool", "调不存在的工具",
                        Map.of("toolName", "wf-tenant-flow")), ctx);

        Map<String, Object> state = new HashMap<>();
        state.put(WorkflowKeys.TENANT_CONTEXT, TenantContextSnapshot.of(9L, "tenant_9"));

        Map<String, Object> out = action.apply(new OverAllState(state));
        assertThat(String.valueOf(out.get("t_2" + WorkflowKeys.OUTPUT_SUFFIX)))
                .contains("工具不存在").contains("wf-tenant-flow");
        verify(registry, never()).getTool("wf-tenant-flow");
    }

    @Test
    void toolFailureBecomesOutputTextInsteadOfBreakingGraph() throws Exception {
        AgentTool broken = mock(AgentTool.class);
        when(registry.hasTool("boom")).thenReturn(true);
        when(registry.getTool("boom")).thenReturn(broken);
        when(broken.execute(any())).thenThrow(new RuntimeException("下游炸了"));

        NodeAction action = handler.compile(
                new NodeSpec("t_3", "tool", "会抛异常", Map.of("toolName", "boom")), ctx);

        Map<String, Object> state = new HashMap<>();
        state.put(WorkflowKeys.TENANT_CONTEXT, TenantContextSnapshot.of(9L, "tenant_9"));

        Map<String, Object> out = action.apply(new OverAllState(state));
        assertThat(String.valueOf(out.get("t_3" + WorkflowKeys.OUTPUT_SUFFIX)))
                .contains("工具执行失败").contains("下游炸了");
    }
}
