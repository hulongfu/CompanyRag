package com.company.rag.rag.config;

import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback.FeedbackResult;
import com.company.rag.agent.approve.AgentApprovalResumeService;
import com.company.rag.agent.approve.AgentApprovalToolRegistry;
import com.company.rag.agent.approve.ToolApprovalMetrics;
import com.company.rag.agent.approve.ToolApprovalRequest;
import com.company.rag.agent.approve.ToolApprovalService;
import com.company.rag.agent.approve.ToolCallIdInjectingInterceptor;
import com.company.rag.agent.tool.AgentTool;
import com.company.rag.agent.tool.AgentToolRegistry;
import com.company.rag.agent.tool.TenantToolSource;
import com.company.rag.common.model.AuditLogContexts;
import com.company.rag.common.service.AuditLogService;
import com.company.rag.mcp.client.McpClientRegistry;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 聚合工具回调提供者
 * 将 AgentToolRegistry 中的所有工具 (包括 MCP 工具) 转换为 Spring AI 的 ToolCallback
 * 
 * 工作原理:
 * 1. 从 AgentToolRegistry 获取所有已注册的工具
 * 2. 将每个 AgentTool 转换为 ToolCallback
 * 3. 提供给 ChatClient 使用
 */
@Slf4j
@Component
public class AggregatedToolCallbackProvider implements ToolCallbackProvider {
    
    private final AgentToolRegistry agentToolRegistry;
    private final McpClientRegistry mcpClientRegistry;
    private final ToolApprovalService toolApprovalService;
    /** HITL 挂起注册集合：用于确认「审批是否已由图挂起接管」，决定是否走同步等待兜底 */
    private final AgentApprovalToolRegistry approvalToolRegistry;
    /** 租户专属工具源（第一期唯一实现是 workflow 侧的 WorkflowToolSource，由 web 装配） */
    private final List<TenantToolSource> tenantToolSources;
    /** LLM function-calling 路径的审计出口：补齐「模型调工具」这一条原先完全无留痕的链路 */
    private final AuditLogService auditLogService;
    /** 审批域指标：兜底门 toolCallId 退化分支必须有 counter，不能只留 warn（§30 L-7 警告 1） */
    private final ToolApprovalMetrics toolApprovalMetrics;
    private final ObjectMapper objectMapper;
    
    public AggregatedToolCallbackProvider(AgentToolRegistry agentToolRegistry,
                                          McpClientRegistry mcpClientRegistry,
                                          ToolApprovalService toolApprovalService,
                                          AgentApprovalToolRegistry approvalToolRegistry,
                                          List<TenantToolSource> tenantToolSources,
                                          AuditLogService auditLogService,
                                          ToolApprovalMetrics toolApprovalMetrics) {
        this.agentToolRegistry = agentToolRegistry;
        this.mcpClientRegistry = mcpClientRegistry;
        this.toolApprovalService = toolApprovalService;
        this.approvalToolRegistry = approvalToolRegistry;
        // Spring 对无实现者的 List 注入会给空列表，因此 Task 11 落地前本字段为空、行为与改造前一致
        this.tenantToolSources = tenantToolSources == null ? List.of() : tenantToolSources;
        this.auditLogService = auditLogService;
        this.toolApprovalMetrics = toolApprovalMetrics;
        this.objectMapper = new ObjectMapper();
    }
    
    /**
     * 只暴露<b>共享工具</b>（AgentToolRegistry 内的本地工具 + MCP 工具）。
     *
     * <p>契约（勿改成"顺带把租户工具也塞进来"）：{@link TenantToolSource} 的租户专属工具
     * 绝不能出现在本方法返回值里。本方法是全局 provider，一旦被 ReactAgent 当作工具集来源，
     * 所有租户都会看到别人的自建工作流，构成跨租户泄漏。租户专属回调只能经
     * {@link #tenantCallbacksForCurrentTenant()} 由 AgentFactory 在构建每租户实例时合并。
     */
    @Override
    public ToolCallback[] getToolCallbacks() {
        List<ToolCallback> callbacks = new ArrayList<>();
        
        // 1. 添加 AgentToolRegistry 中的所有工具
        List<Map<String, Object>> tools = agentToolRegistry.listTools();
        log.debug("从 AgentToolRegistry 获取工具：{}", tools.size());
        
        for (Map<String, Object> toolInfo : tools) {
            String toolName = (String) toolInfo.get("name");
            String description = (String) toolInfo.get("description");
            
            try {
                AgentTool agentTool = agentToolRegistry.getTool(toolName);
                if (agentTool != null) {
                    ToolCallback callback = createToolCallback(agentTool, toolName, description);
                    callbacks.add(callback);
                    log.debug("添加工具回调：{}", toolName);
                } else {
                    log.warn("工具 {} 在 AgentToolRegistry 中不存在", toolName);
                }
            } catch (Exception e) {
                log.error("创建工具回调失败：{}", toolName, e);
            }
        }
        
        log.info("聚合工具回调提供者：共 {} 个工具", callbacks.size());
        return callbacks.toArray(new ToolCallback[0]);
    }

    /** 租户专属回调（供 AgentFactory 构建每租户实例时合并；RagTenantToolCallbackProvider 转调本方法） */
    public List<ToolCallback> tenantCallbacksForCurrentTenant() {
        // 【线程模型约束】必须在持有 TenantContext 的线程上调用：各 source 都是读「当前线程」的
        // 租户上下文来筛选该租户专属工具，无上下文时各自返回空列表（不得改成缓存或提前求值）。
        List<ToolCallback> tenant = new ArrayList<>();
        for (TenantToolSource source : tenantToolSources) {
            for (AgentTool tool : source.toolsForCurrentTenant()) {
                tenant.add(toCallback(tool));
            }
        }
        return tenant;
    }

    /** 原 private createToolCallback 提升为 public 的入口，签名不变；共享与租户工具走同一条 doCall 通道（审批门+审计+租户快照） */
    public ToolCallback toCallback(AgentTool agentTool) {
        return createToolCallback(agentTool, agentTool.getName(), agentTool.getDescription());
    }
    
    /**
     * 创建 ToolCallback
     */
    private ToolCallback createToolCallback(AgentTool agentTool, String name, String description) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                // 构建工具定义
                // inputSchema 需要是 JSON 字符串格式
                String inputSchemaJson;
                try {
                    inputSchemaJson = objectMapper.writeValueAsString(agentTool.getParameterSchema());
                } catch (Exception e) {
                    log.warn("转换 inputSchema 失败，使用默认 schema", e);
                    inputSchemaJson = "{\"type\":\"object\",\"properties\":{}}";
                }
                
                return ToolDefinition.builder()
                        .name(name)
                        .description(description)
                        .inputSchema(inputSchemaJson)
                        .build();
            }
            
            @Override
            public String call(String input) {
                return doCall(input, null);
            }

            /**
             * graph 工具节点跑在框架自己的调度线程（boundedElastic-*）上，
             * {@code TenantContext} 这类普通 ThreadLocal 无法跟随过去，导致检索报
             * “未设置租户上下文”、审计落库缺 tenant_id。
             * 框架会把 {@code RunnableConfig} 的 metadata 原样放进 ToolContext，
             * 因此约定用 metadata 携带租户快照，在这里写回当前执行线程。
             */
            @Override
            public String call(String input, ToolContext toolContext) {
                return doCall(input, toolContext);
            }

            private String doCall(String input, ToolContext toolContext) {
                TenantContextSnapshot snapshot = tenantSnapshotOf(toolContext);
                if (snapshot == null) {
                    return invokeTool(input, toolContext);
                }
                // 工具可能与调用线程同线程执行，直接 clear() 会把调用线程后续的
                // DB 访问打成无租户状态，因此进入前捕获原值、退出时精确还原
                TenantContextSnapshot previous = TenantContextSnapshot.captureNow();
                snapshot.apply();
                try {
                    return invokeTool(input, toolContext);
                } finally {
                    previous.clear();
                    previous.apply();
                }
            }

            private TenantContextSnapshot tenantSnapshotOf(ToolContext toolContext) {
                if (toolContext == null || toolContext.getContext() == null) {
                    return null;
                }
                Object value = toolContext.getContext().get(TenantContextSnapshot.METADATA_KEY);
                return value instanceof TenantContextSnapshot tenantSnapshot ? tenantSnapshot : null;
            }

            /**
             * 续跑轮放行依据：resume 时把 HITL 反馈同时挂到自有键
             * {@link AgentApprovalResumeService#RESUME_FEEDBACK_METADATA_KEY}，该键会原样进入
             * ToolContext。仅当其中存在「本工具名 + APPROVED」的反馈时才放行；反馈缺失或未批准
             * 一律视为不放行（fail-closed）。
             *
             * <p>不能用框架的 {@code HUMAN_FEEDBACK}：{@code HumanInTheLoopHook.beforeModel} 用
             * {@code getMetadataAndRemove} 读取即删除，工具执行时该键已被摘除（真机走查 D-3）。
             *
             * <p><b>toolCallId 逐次比对</b>：只按「工具名 + APPROVED」放行时，同一 thread 内后续
             * 出现的同名工具调用会复用上一轮的批准结果（重放绕过）。因此当
             * {@link ToolCallIdInjectingInterceptor} 已把本次 toolCallId 注入 ToolContext 时，
             * 必须再要求反馈的 {@code id} 与之相等。id 取不到时（非 graph 工具通道、或拦截器未装配）
             * 退回原口径，<b>不因此放行任何未经批准的调用</b>——缺 id 只影响「是哪一次调用」这一维度。
             */
            private boolean hasHitlApproval(ToolContext toolContext, String toolName) {
                if (toolContext == null || toolContext.getContext() == null) {
                    return false;
                }
                Object value = toolContext.getContext().get(AgentApprovalResumeService.RESUME_FEEDBACK_METADATA_KEY);
                if (!(value instanceof InterruptionMetadata feedback)) {
                    return false;
                }
                Object currentCallId = toolContext.getContext()
                        .get(ToolCallIdInjectingInterceptor.TOOL_CALL_ID_METADATA_KEY);
                String toolCallId = currentCallId == null ? null : String.valueOf(currentCallId);
                if (toolCallId == null || toolCallId.isBlank()) {
                    log.warn("[APPROVAL] 工具 {} 的审批放行缺少 toolCallId，退化为按工具名匹配", toolName);
                    // 指标与 warn 同源：日志可能被采集配置漏掉，而该分支触发即放行精度降级
                    toolApprovalMetrics.recordToolCallIdMissing();
                    return feedback.toolFeedbacks().stream()
                            .anyMatch(f -> toolName.equals(f.getName())
                                    && FeedbackResult.APPROVED == f.getResult());
                }
                return feedback.toolFeedbacks().stream()
                        .anyMatch(f -> toolName.equals(f.getName())
                                && toolCallId.equals(f.getId())
                                && FeedbackResult.APPROVED == f.getResult());
            }

            private String invokeTool(String input, ToolContext toolContext) {
                try {
                    // Spring AI 传递的是 JSON 字符串参数，需要解析为 Map
                    log.debug("调用工具：{}, input={}", name, input);
                    
                    // 解析 JSON 参数
                    Map<String, Object> params;
                    if (input == null || input.trim().isEmpty() || "null".equals(input)) {
                        params = Map.of();
                    } else {
                        try {
                            params = objectMapper.readValue(input, Map.class);
                        } catch (Exception e) {
                            log.warn("解析输入参数失败，使用空参数：{}", input, e);
                            params = Map.of();
                        }
                    }
                    
                    // 审批门：本方法是「图内 LLM function-calling」通道，正常路径由 HumanInTheLoopHook
                    // 在工具节点执行前挂起整个 graph，工具根本不会被调用到这里。
                    if (toolApprovalService.needsApproval(name, agentTool)) {
                        if (approvalToolRegistry.approvalToolNames().contains(name)) {
                            // 已在 HITL approvalOn 注册集合内却仍走到工具执行：可能是挂起未生效
                            // （hook 未装配 / 动态注册时序差异），也可能是续跑轮框架带着批准反馈
                            // 真正执行已批准的 tool_call。框架会把 RunnableConfig.metadata 原样
                            // 复制进 ToolContext，因此以自有恢复键里的 APPROVED 反馈为准：
                            // 有则放行（合法续跑），无则 fail-closed——不执行工具、
                            // 也不阻塞等待（图内没有等待线程，await 只会白占线程），直接返回拦截文案。
                            if (hasHitlApproval(toolContext, name)) {
                                log.info("[APPROVAL] 工具 {} 携带 HITL 批准反馈续跑，放行执行", name);
                            } else {
                                log.error("[APPROVAL] 工具 {} 命中审批但未被 HITL 挂起，按 fail-closed 拦截（未执行）", name);
                                return "工具调用被审批门拦截，未执行。原因：审批挂起未生效，请重试或联系管理员";
                            }
                        } else {
                            // 兜底通道：不在注册集合内的工具（注册时序差异）退回同步等待，宁可阻塞也不放行
                            ToolApprovalRequest req = toolApprovalService.createRequest(name, params);
                            ToolApprovalService.ApprovalVerdict verdict =
                                    toolApprovalService.await(req.getId(), name);
                            if (!verdict.shouldProceed()) {
                                String denyMsg = verdict.getDenyMessage() != null
                                        ? verdict.getDenyMessage() : "审批未通过";
                                log.info("[APPROVAL] 工具 {} 被拦截（未通过审批）：{}", name, denyMsg);
                                return "工具调用被审批门拦截，未执行。原因：" + denyMsg;
                            }
                            log.info("[APPROVAL] 工具 {} 审批通过，继续执行", name);
                        }
                    }

                    // 审计：只记「工具真实执行」。审批拦截路径不在此留痕——那一趟由审批单自身
                    // （tool_approval_request 的 DENIED 状态）承载，记成工具调用会造成假阳性
                    recordToolAudit(name);

                    // 调用 AgentTool
                    String result = agentTool.execute(params);
                    log.debug("工具 {} 调用完成，resultLength={}", name, 
                             result != null ? result.length() : 0);
                    return result;
                } catch (Exception e) {
                    log.error("工具调用失败：{}", name, e);
                    return "工具调用失败：" + e.getMessage();
                }
            }
        };
    }

    /** 审计失败绝不影响工具执行（LLM 调用路径主链路优先） */
    private void recordToolAudit(String toolName) {
        try {
            auditLogService.recordAsync(AuditLogContexts.toolCall(toolName, "llm-function-calling",
                    TenantContext.getTenantId(), TenantContext.getUserId()));
        } catch (Exception e) {
            log.warn("[audit] 工具调用审计投递失败，忽略 | tool={} | err={}", toolName, e.toString());
        }
    }
}
