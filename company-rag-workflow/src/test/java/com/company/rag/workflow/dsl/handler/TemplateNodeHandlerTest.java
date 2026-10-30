package com.company.rag.workflow.dsl.handler;

import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.VariableResolver;
import com.company.rag.workflow.engine.NodeAction;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TemplateNodeHandlerTest {

    private final TemplateNodeHandler handler = new TemplateNodeHandler();
    private final HandlerContext ctx = new HandlerContext(new VariableResolver());

    @Test
    void rendersTemplateIntoNodeIdOutput() throws Exception {
        NodeAction action = handler.compile(
                new NodeSpec("tpl_1", "template", "拼接", Map.of("template", "主题：{{input.topic}}，正文：{{llm_1_output}}")), ctx);
        Map<String, Object> out = action.apply(new com.alibaba.cloud.ai.graph.OverAllState(Map.of(
                com.company.rag.workflow.engine.WorkflowKeys.TENANT_CONTEXT,
                com.company.rag.tenant.context.TenantContextSnapshot.of(1L, "tenant_1"),
                "input", Map.of("topic", "报销"),
                "llm_1_output", "正文内容")));
        // 输出键必须是 <nodeId>_output，DSL 下游 {{tpl_1_output}} 才取得到
        assertThat(out).containsEntry("tpl_1_output", "主题：报销，正文：正文内容");
    }
}
