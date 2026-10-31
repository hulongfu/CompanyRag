package com.company.rag.web.workflow.handler;

import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.NodeSpecHandler;
import com.company.rag.workflow.dsl.WorkflowLlmClient;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * agent 节点：第一期语义与 llm 节点相同（system/user 渲染后一次对话），保留独立 type
 * 是为了后续给它挂工具循环（function-calling）时不用改 DSL 契约。
 *
 * <p>直接委托 {@link WorkflowLlmClient} 不重复实现：模型缺省兜底与熔断降级都在其中，
 * 降级文本进 &lt;nodeId&gt;_output 后下游 condition 可判，不抛穿整图。</p>
 */
@Component
@RequiredArgsConstructor
public class AgentNodeHandler implements NodeSpecHandler {

    private final WorkflowLlmClient llmClient;

    @Override
    public String type() {
        return "agent";
    }

    @Override
    public NodeAction compile(NodeSpec spec, HandlerContext ctx) {
        Object systemRaw = spec.config() == null ? null : spec.config().get("systemPrompt");
        Object userRaw = spec.config() == null ? null : spec.config().get("userPrompt");
        String systemTemplate = systemRaw == null ? "" : String.valueOf(systemRaw);
        String userTemplate = userRaw == null ? "" : String.valueOf(userRaw);
        return ctx.wrap(spec, state -> Map.of(
                spec.id() + WorkflowKeys.OUTPUT_SUFFIX,
                llmClient.chat(
                        ctx.resolver().resolveText(state, systemTemplate),
                        ctx.resolver().resolveText(state, userTemplate))));
    }
}
