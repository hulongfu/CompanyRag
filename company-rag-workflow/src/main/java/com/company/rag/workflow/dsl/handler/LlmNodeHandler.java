package com.company.rag.workflow.dsl.handler;

import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.NodeSpecHandler;
import com.company.rag.workflow.dsl.WorkflowLlmClient;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * llm 节点：system/user 提示词先经变量渲染，再交 {@link WorkflowLlmClient}（带熔断降级）。
 */
@Component
public class LlmNodeHandler implements NodeSpecHandler {

    private static final String CONFIG_SYSTEM_PROMPT = "systemPrompt";
    private static final String CONFIG_USER_PROMPT = "userPrompt";

    private final WorkflowLlmClient llmClient;

    public LlmNodeHandler(WorkflowLlmClient llmClient) {
        this.llmClient = llmClient;
    }

    @Override
    public String type() {
        return "llm";
    }

    @Override
    public NodeAction compile(NodeSpec spec, HandlerContext ctx) {
        Object systemRaw = spec.config() == null ? null : spec.config().get(CONFIG_SYSTEM_PROMPT);
        Object userRaw = spec.config() == null ? null : spec.config().get(CONFIG_USER_PROMPT);
        String systemTemplate = systemRaw == null ? "" : String.valueOf(systemRaw);
        String userTemplate = userRaw == null ? "" : String.valueOf(userRaw);
        return ctx.wrap(spec, state -> Map.of(
                spec.id() + WorkflowKeys.OUTPUT_SUFFIX,
                llmClient.chat(
                        ctx.resolver().resolveText(state, systemTemplate),
                        ctx.resolver().resolveText(state, userTemplate))));
    }
}
