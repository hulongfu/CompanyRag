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
 * end 节点是工作流唯一出口：只认 config.outputVariable 指向的值，统一写进 {@code __final_output__}
 * （WorkflowTool 只读这个键，设计 §3.2.2）。
 */
class EndNodeHandlerTest {

    private final EndNodeHandler handler = new EndNodeHandler();
    private final HandlerContext ctx = new HandlerContext(new VariableResolver());

    private Map<String, Object> state(Object llmOutput) {
        Map<String, Object> state = new HashMap<>();
        state.put(WorkflowKeys.TENANT_CONTEXT, TenantContextSnapshot.of(1L, "tenant_1"));
        state.put("input", Map.of("topic", "报销"));
        if (llmOutput != null) {
            state.put("llm_1_output", llmOutput);
        }
        return state;
    }

    @Test
    void writesOutputVariableValueIntoFinalOutput() throws Exception {
        NodeAction action = handler.compile(
                new NodeSpec("end_1", "end", "结束", Map.of("outputVariable", "llm_1_output")), ctx);
        Map<String, Object> out = action.apply(new OverAllState(state("通知正文")));
        assertThat(out).containsEntry(WorkflowKeys.FINAL_OUTPUT, "通知正文");
    }

    @Test
    void writesStringifiedWholeInputMapWhenOutputVariableIsInput() throws Exception {
        NodeAction action = handler.compile(
                new NodeSpec("end_1", "end", "结束", Map.of("outputVariable", "input")), ctx);
        Map<String, Object> out = action.apply(new OverAllState(state(null)));
        // 整个入参 Map 的字符串形态（校验器允许 outputVariable=input）
        assertThat(String.valueOf(out.get(WorkflowKeys.FINAL_OUTPUT))).contains("topic").contains("报销");
    }

    @Test
    void missingOutputVariableValueFallsBackToEmptyString() throws Exception {
        NodeAction action = handler.compile(
                new NodeSpec("end_1", "end", "结束", Map.of("outputVariable", "llm_1_output")), ctx);
        Map<String, Object> out = action.apply(new OverAllState(state(null)));
        // 校验器已保证指向合法，运行期只兜底为空串，绝不抛穿
        assertThat(out).containsEntry(WorkflowKeys.FINAL_OUTPUT, "");
    }
}
