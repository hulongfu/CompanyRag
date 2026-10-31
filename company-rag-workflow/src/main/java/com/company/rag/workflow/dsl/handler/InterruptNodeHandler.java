package com.company.rag.workflow.dsl.handler;

import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.NodeSpecHandler;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * interrupt 节点：图以 {@code interruptBefore} 在该节点<b>之前</b>暂停，节点体只在 resume 后执行
 * ——把审批意见（state 的 {@code approved} 键）投影为 {@code <nodeId>_output} 供下游条件引用。
 */
@Component
public class InterruptNodeHandler implements NodeSpecHandler {

    @Override
    public String type() {
        return "interrupt";
    }

    @Override
    public NodeAction compile(NodeSpec spec, HandlerContext ctx) {
        return ctx.wrap(spec, state -> {
            Object approved = state.get(WorkflowKeys.APPROVED);
            Map<String, Object> out = new HashMap<>();
            out.put(spec.id() + WorkflowKeys.OUTPUT_SUFFIX, Boolean.TRUE.equals(approved) ? "approved" : "rejected");
            if (approved != null) {
                out.put(WorkflowKeys.REVIEW_PREFIX + spec.id(), String.valueOf(approved));
            }
            return out;
        });
    }
}
