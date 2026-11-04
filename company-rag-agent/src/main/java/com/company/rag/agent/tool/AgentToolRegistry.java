package com.company.rag.agent.tool;

import com.company.rag.agent.approve.ToolApprovalRequest;
import com.company.rag.agent.approve.ToolApprovalService;
import com.company.rag.common.model.AuditLogContext;
import com.company.rag.common.model.AuditLogContexts;
import com.company.rag.common.service.AuditLogService;
import com.company.rag.tenant.context.TenantContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Agent工具注册中心
 * 统一管理所有可用的Agent工具
 */
@Slf4j
@Component
public class AgentToolRegistry {

    private final Map<String, AgentTool> tools = new ConcurrentHashMap<>();
    private volatile int version = 0; // 工具列表版本号，每次工具变更时递增

    @Autowired
    private AuditLogService auditLogService;

    /**
     * 审批门（可选依赖）：executeTool 是所有非 LLM 通道（MCP 适配器、工作流等）执行工具的统一收口点，
     * 审批必须在此生效，否则 MCP 通道可绕过 LLM function-calling 路径上的审批门。
     * required=false 保证纯工具单测无需 Spring 上下文；为 null 时跳过审批。
     */
    @Autowired(required = false)
    private ToolApprovalService toolApprovalService;

    public AgentToolRegistry(List<AgentTool> toolList) {
        // 自动注册所有 AgentTool 实现
        for (AgentTool tool : toolList) {
            register(tool);
        }
        log.info("已注册{}个 Agent 工具：{}", tools.size(), tools.keySet());
    }

    /**
     * 注册工具
     */
    public void register(AgentTool tool) {
        tools.put(tool.getName(), tool);
        version++; // 递增版本号
        log.debug("注册 Agent 工具：{} (version={})", tool.getName(), version);
    }

    /**
     * 获取工具
     */
    public AgentTool getTool(String name) {
        return tools.get(name);
    }

    /**
     * 列出所有工具
     */
    public List<Map<String, Object>> listTools() {
        return tools.values().stream()
                .map(tool -> Map.<String, Object>of(
                        "name", tool.getName(),
                        "description", tool.getDescription(),
                        "parameters", tool.getParameterSchema()
                ))
                .toList();
    }

    /**
     * 执行工具
     */
    public String executeTool(String name, Map<String, Object> params) {
        AgentTool tool = tools.get(name);
        if (tool == null) {
            return "错误：工具不存在: " + name;
        }

        // 审批门统一收口：MCP 适配器、工作流等通道都经 executeTool 执行工具，
        // 审批必须在这里生效（LLM function-calling 路径由 AggregatedToolCallbackProvider 走同一
        // ToolApprovalService 判定，两条通道判定规则一致、互不叠加——LLM 路径不经过本方法）
        if (toolApprovalService != null && toolApprovalService.needsApproval(name, tool)) {
            ToolApprovalRequest req = toolApprovalService.createRequest(name, params);
            ToolApprovalService.ApprovalVerdict verdict = toolApprovalService.await(req.getId(), name);
            if (!verdict.shouldProceed()) {
                String denyMsg = verdict.getDenyMessage() != null ? verdict.getDenyMessage() : "审批未通过";
                log.info("[APPROVAL] 工具 {} 被审批门拦截（未执行）：{}", name, denyMsg);
                return "工具调用被审批门拦截，未执行。原因：" + denyMsg;
            }
            log.info("[APPROVAL] 工具 {} 审批通过，继续执行", name);
        }

        // 尝试即记录：审批放行后、真实执行前异步落审计（放行与失败/异常场景都覆盖；
        // 审批拦截路径不留工具调用痕迹，由审批单 DENIED 状态承载）
        recordToolAudit(name);

        try {
            log.info("执行Agent工具: {} | params={}", name, params);
            return tool.execute(params);
        } catch (Exception e) {
            log.error("工具执行失败: {} | error={}", name, e.getMessage(), e);
            return "工具执行失败: " + e.getMessage();
        }
    }

    /**
     * 记录工具调用审计：外部 MCP/Agent 工具入口在此统一异步落审计（失败不抛出）。
     * 目标工具真实存在且调用已触发（含执行抛出异常前已记录，视为一次风险调用尝试）。
     */
    private void recordToolAudit(String name) {
        try {
            auditLogService.recordAsync(AuditLogContext.builder()
                    // 统一取自 AuditLogContexts 常量：与 LLM function-calling 路径同一 actionType，
                    // 原 "MCP_TOOL" 名不副实（本地 AgentTool 与 MCP 工具都走这条显式入口）
                    .actionType(AuditLogContexts.TOOL_CALL_ACTION)
                    .targetType("tool")
                    .targetId(name)
                    .detail("调用工具：" + name)
                    .tenantId(TenantContext.getTenantId() != null ? String.valueOf(TenantContext.getTenantId()) : null)
                    .userId(TenantContext.getUserId())
                    .build());
        } catch (Exception e) {
            log.warn("工具调用审计失败，不影响工具执行：{}", name, e);
        }
    }

    /**
     * 检查工具是否存在
     */
    public boolean hasTool(String name) {
        return tools.containsKey(name);
    }
    
    /**
     * 移除单个工具。仅当工具真实存在时移除并递增版本号，返回是否移除成功（幂等，避免重复计数）。
     */
    public boolean remove(String name) {
        AgentTool removed = tools.remove(name);
        if (removed != null) {
            version++; // 工具移除也属于变更，递增版本号供下游重建感知
            log.debug("移除 Agent 工具：{} (version={})", name, version);
            return true;
        }
        return false;
    }

    /**
     * 批量移除工具，仅统计"实际存在的被移除数"。常用于按 MCP 来源(clientId)移除整机工具集。
     */
    public int removeAll(Collection<String> names) {
        int removed = 0;
        if (names != null) {
            for (String name : names) {
                if (remove(name)) {
                    removed++;
                }
            }
        }
        return removed;
    }

    /**
     * 获取当前工具列表版本号
     * @return 版本号，每次工具注册或变更时递增
     */
    public int getVersion() {
        return version;
    }
    
    /**
     * 获取所有已注册的工具
     * @return 工具 Map 的只读视图
     */
    public Map<String, AgentTool> getAllTools() {
        return Collections.unmodifiableMap(tools);
    }
}
