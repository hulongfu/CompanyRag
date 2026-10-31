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
 * setvar 节点：config.variables 逐项渲染后「双写」——既以变量名为键（end 节点 outputVariable
 * 可直接写变量名），又以 &lt;nodeId&gt;_output 为键放整个渲染后 Map（下游取 {{sv_1_output.greeting}}）。
 */
@Component
public class SetVarNodeHandler implements NodeSpecHandler {

    private static final String CONFIG_VARIABLES = "variables";

    @Override
    public String type() {
        return "setvar";
    }

    @Override
    public NodeAction compile(NodeSpec spec, HandlerContext ctx) {
        Object raw = spec.config() == null ? null : spec.config().get(CONFIG_VARIABLES);
        Map<String, String> templates = new HashMap<>();
        if (raw instanceof Map<?, ?> map) {
            map.forEach((k, v) -> templates.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        }
        return ctx.wrap(spec, state -> {
            Map<String, Object> rendered = new HashMap<>();
            templates.forEach((name, tpl) -> rendered.put(name, ctx.resolver().resolveText(state, tpl)));
            Map<String, Object> out = new HashMap<>(rendered);
            out.put(spec.id() + WorkflowKeys.OUTPUT_SUFFIX, rendered);
            return out;
        });
    }
}
