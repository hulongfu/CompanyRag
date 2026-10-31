package com.company.rag.web.workflow.handler;

import com.company.rag.agent.tool.AgentTool;
import com.company.rag.agent.tool.AgentToolRegistry;
import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.NodeSpecHandler;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * tool 节点：按 config.toolName 从 {@link AgentToolRegistry} 取<b>共享工具</b>执行，
 * config.params 逐项渲染后传入，结果写 &lt;nodeId&gt;_output。
 *
 * <p><b>安全约束（勿绕过）</b>：只允许 registry 里的共享工具。租户工作流工具
 * （WorkflowTool）刻意不进 registry、只经 WorkflowToolSource 按租户挂载，因此 DSL 里
 * 写别租户的 graphId 也查不到工具——工作流之间天然不可能套娃调用，也就绕不开
 * 「保存期撞名拒绝 + 租户内唯一」之外的任何隔离假设。</p>
 *
 * <p>工具不存在 / 执行抛异常都降级为输出错误文本：单个节点失败不该打死整张图
 * （实例已 RUNNING，抛穿只会让实例 FAILED 且丢失可读原因）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ToolNodeHandler implements NodeSpecHandler {

    private final AgentToolRegistry registry;

    @Override
    public String type() {
        return "tool";
    }

    @Override
    public NodeAction compile(NodeSpec spec, HandlerContext ctx) {
        Object nameRaw = spec.config() == null ? null : spec.config().get("toolName");
        String toolName = nameRaw == null ? "" : String.valueOf(nameRaw);
        Object paramsRaw = spec.config() == null ? null : spec.config().get("params");
        Map<String, String> templates = new HashMap<>();
        if (paramsRaw instanceof Map<?, ?> map) {
            map.forEach((k, v) -> templates.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        }
        return ctx.wrap(spec, state -> {
            String outKey = spec.id() + WorkflowKeys.OUTPUT_SUFFIX;
            if (!registry.hasTool(toolName)) {
                return Map.of(outKey, "工具不存在: " + toolName);
            }
            AgentTool tool = registry.getTool(toolName);
            Map<String, Object> params = new HashMap<>();
            templates.forEach((k, tpl) -> params.put(k, ctx.resolver().resolveText(state, tpl)));
            try {
                return Map.of(outKey, String.valueOf(tool.execute(params)));
            } catch (Exception e) {
                log.error("[workflow-tool-node] 工具执行失败 | node={} | tool={}", spec.id(), toolName, e);
                return Map.of(outKey, "工具执行失败: " + e.getMessage());
            }
        });
    }
}
