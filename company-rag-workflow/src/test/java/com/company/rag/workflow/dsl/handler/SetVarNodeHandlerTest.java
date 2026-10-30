package com.company.rag.workflow.dsl.handler;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.VariableResolver;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * setvar 输出必须「双写」：既以变量名为键（end 节点 outputVariable 直接写变量名）、
 * 又以 &lt;nodeId&gt;_output 为键（下游 {{sv_1_output.greeting}} 取法）。
 */
class SetVarNodeHandlerTest {

    private final SetVarNodeHandler handler = new SetVarNodeHandler();
    private final HandlerContext ctx = new HandlerContext(new VariableResolver());

    @Test
    void writesEachVariableUnderItsOwnNameAndWholeMapUnderNodeIdOutput() throws Exception {
        NodeAction action = handler.compile(
                new NodeSpec("sv_1", "setvar", "赋值",
                        Map.of("variables", Map.of("greeting", "hi {{input.name}}"))), ctx);

        Map<String, Object> state = new HashMap<>();
        state.put(WorkflowKeys.TENANT_CONTEXT, TenantContextSnapshot.of(1L, "tenant_1"));
        state.put("input", Map.of("name", "张三"));

        Map<String, Object> out = action.apply(new OverAllState(state));

        assertThat(out).containsEntry("greeting", "hi 张三");
        assertThat(out).containsKey("sv_1_output");
        @SuppressWarnings("unchecked")
        Map<String, Object> rendered = (Map<String, Object>) out.get("sv_1_output");
        assertThat(rendered).containsEntry("greeting", "hi 张三");
    }
}
