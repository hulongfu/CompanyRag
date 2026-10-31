package com.company.rag.web.workflow.handler;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.VariableResolver;
import com.company.rag.workflow.dsl.WorkflowLlmClient;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * agent 节点第一期语义等同 llm 节点：模板渲染后委托 WorkflowLlmClient（熔断在其内部），
 * 输出写 &lt;nodeId&gt;_output。断言只到「渲染 + 委托 + 输出键」，不重复测客户端本身。
 */
class AgentNodeHandlerTest {

    private final WorkflowLlmClient llmClient = mock(WorkflowLlmClient.class);
    private final AgentNodeHandler handler = new AgentNodeHandler(llmClient);
    private final HandlerContext ctx = new HandlerContext(new VariableResolver());

    @Test
    void typeIsAgent() {
        assertThat(handler.type()).isEqualTo("agent");
    }

    @Test
    void rendersPromptsDelegatesToClientAndWritesNodeOutput() throws Exception {
        when(llmClient.chat(eq("你是报销助手"), eq("请总结：差旅费"))).thenReturn("总结完成");

        NodeAction action = handler.compile(
                new NodeSpec("ag_1", "agent", "助手",
                        Map.of("systemPrompt", "你是{{input.role}}",
                                "userPrompt", "请总结：{{input.topic}}")), ctx);

        Map<String, Object> state = new HashMap<>();
        state.put(WorkflowKeys.TENANT_CONTEXT, TenantContextSnapshot.of(3L, "tenant_3"));
        state.put("input", Map.of("role", "报销助手", "topic", "差旅费"));

        Map<String, Object> out = action.apply(new OverAllState(state));

        verify(llmClient).chat(eq("你是报销助手"), eq("请总结：差旅费"));
        assertThat(out).containsEntry("ag_1" + WorkflowKeys.OUTPUT_SUFFIX, "总结完成");
    }

    @Test
    void missingConfigStillCompilesAndDelegatesWithBlankPrompts() throws Exception {
        when(llmClient.chat(eq(""), eq(""))).thenReturn("ok");
        NodeAction action = handler.compile(new NodeSpec("ag_2", "agent", "助手", null), ctx);

        Map<String, Object> state = new HashMap<>();
        state.put(WorkflowKeys.TENANT_CONTEXT, TenantContextSnapshot.of(3L, "tenant_3"));

        assertThat(action.apply(new OverAllState(state)))
                .containsEntry("ag_2" + WorkflowKeys.OUTPUT_SUFFIX, "ok");
    }
}
