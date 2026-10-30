package com.company.rag.workflow.dsl.handler;

import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.NodeSpecHandler;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * start 节点：图入口占位，输出 {@code <nodeId>_output="started"}（入参统一挂在 input 键，不由本节点投影）。
 */
@Component
public class StartNodeHandler implements NodeSpecHandler {

    @Override
    public String type() {
        return "start";
    }

    @Override
    public NodeAction compile(NodeSpec spec, HandlerContext ctx) {
        return ctx.wrap(spec, state -> Map.of(spec.id() + WorkflowKeys.OUTPUT_SUFFIX, "started"));
    }
}
