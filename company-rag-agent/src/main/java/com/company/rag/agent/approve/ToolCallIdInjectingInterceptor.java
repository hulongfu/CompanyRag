package com.company.rag.agent.approve;

import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolInterceptor;

import java.util.HashMap;
import java.util.Map;

/**
 * 把本次 tool_call 的 id 注入 {@code ToolContext}，让工具侧的审批兜底门能做逐次比对。
 *
 * <p><b>为什么需要它</b>：Spring AI 的 {@code ToolContext} 只承载 {@code RunnableConfig} 的
 * metadata，框架的 {@code AgentToolNode} 注入的键固定是 {@code _AGENT_STATE_}/{@code _AGENT_CONFIG_}
 * 等状态键，<b>不含 toolCallId</b>。于是兜底门只能按「工具名 + APPROVED」放行，同一 thread 内
 * 同名工具存在重放绕过的空间（计划文档 T3）。框架里唯一能拿到当前 id 的位置就是本拦截器的
 * {@link ToolCallRequest#getToolCallId()}，其 {@code context} 会经 {@code putAll} 流入工具的
 * {@code ToolContext.getContext()}。
 *
 * <p>本类只做透传式增强，不做任何放行判定：审批判定留在工具侧兜底门，保持判定口径单点。
 */
public class ToolCallIdInjectingInterceptor extends ToolInterceptor {

    /**
     * 注入到 ToolContext 的键。与 {@link AgentApprovalResumeService#RESUME_FEEDBACK_METADATA_KEY}
     * 同理，必须是自有键：框架不会写它，也就不会被框架的读取即删除语义影响。
     */
    public static final String TOOL_CALL_ID_METADATA_KEY = "agentToolCallId";

    @Override
    public String getName() {
        return "toolCallIdInjectingInterceptor";
    }

    @Override
    public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
        String toolCallId = request.getToolCallId();
        if (toolCallId == null || toolCallId.isBlank()) {
            return handler.call(request);
        }
        // 显式重建 context：不依赖 ToolCallRequest.Builder 拷贝构造的内部语义，
        // 且必须复制一份，避免污染调用方持有的 map
        Map<String, Object> context = new HashMap<>();
        if (request.getContext() != null) {
            context.putAll(request.getContext());
        }
        context.put(TOOL_CALL_ID_METADATA_KEY, toolCallId);
        ToolCallRequest enriched = ToolCallRequest.builder(request)
                .toolCallId(toolCallId)
                .context(context)
                .build();
        return handler.call(enriched);
    }
}
