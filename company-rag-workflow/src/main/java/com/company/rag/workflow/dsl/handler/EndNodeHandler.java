package com.company.rag.workflow.dsl.handler;

import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.NodeSpecHandler;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * end 节点：把 config.outputVariable 指向的值写进唯一出口键 {@code __final_output__}。
 */
@Component
public class EndNodeHandler implements NodeSpecHandler {

    private static final String CONFIG_OUTPUT_VARIABLE = "outputVariable";

    @Override
    public String type() {
        return "end";
    }

    @Override
    public NodeAction compile(NodeSpec spec, HandlerContext ctx) {
        String outputVariable = String.valueOf(
                spec.config() == null ? "" : spec.config().getOrDefault(CONFIG_OUTPUT_VARIABLE, ""));
        return ctx.wrap(spec, state -> {
            // 只认 outputVariable 指向的值；WorkflowTool 只读 __final_output__（设计 §3.2.2）
            Object v = ctx.resolver().resolveValue(state, outputVariable);
            String text = v == null ? "" : (v instanceof String str ? str : String.valueOf(v));
            return Map.of(WorkflowKeys.FINAL_OUTPUT, text);
        });
    }
}
