package com.company.rag.common.model;

/**
 * 工具调用审计上下文的统一构造：actionType 语义修正，两处调用点（AgentToolRegistry 显式路径、
 * AggregatedToolCallbackProvider LLM 路径）共用同一常量，禁止各写各的。
 * tenantId/userId 由调用方从 TenantContext 现取传入——common 白名单禁止依赖 tenant 模块。
 */
public final class AuditLogContexts {

    /** LLM function-calling 与显式执行统一用该类型（原 "MCP_TOOL" 名不副实——本地 AgentTool 与 MCP 工具都经此路径） */
    public static final String TOOL_CALL_ACTION = "AGENT_TOOL";
    public static final String TOOL_TARGET_TYPE = "TOOL";

    private AuditLogContexts() {
    }

    /**
     * @param source   调用来源标记："llm-function-calling" 或 "explicit-call"
     * @param tenantId 当前租户（可 null，如无租户后台路径），内部转 String 对齐 AuditLogContext.tenantId
     */
    public static AuditLogContext toolCall(String toolName, String source, Long tenantId, Long userId) {
        return AuditLogContext.builder()
                .actionType(TOOL_CALL_ACTION)
                .targetType(TOOL_TARGET_TYPE)
                .targetId(toolName)
                .detail("{\"source\":\"" + source + "\"}")
                .tenantId(tenantId == null ? null : String.valueOf(tenantId))
                .userId(userId)
                .build();
    }
}
