package com.company.rag.workflow.dsl.handler;

import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.NodeSpecHandler;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * template 节点：config.template 经变量渲染（缺失变量渲染为空串）后写 {@code <nodeId>_output}。
 */
@Component
public class TemplateNodeHandler implements NodeSpecHandler {

    private static final String CONFIG_TEMPLATE = "template";

    @Override
    public String type() {
        return "template";
    }

    @Override
    public NodeAction compile(NodeSpec spec, HandlerContext ctx) {
        Object raw = spec.config() == null ? null : spec.config().get(CONFIG_TEMPLATE);
        String template = raw == null ? "" : String.valueOf(raw);
        return ctx.wrap(spec, state -> Map.of(
                spec.id() + WorkflowKeys.OUTPUT_SUFFIX, ctx.resolver().resolveText(state, template)));
    }
}
