package com.company.rag.workflow.engine;

/**
 * 工作流 state key 常量，避免魔法串。
 */
public final class WorkflowKeys {
    private WorkflowKeys() {
    }

    /** 透传的租户上下文快照 key（值类型：TenantContextSnapshot） */
    public static final String TENANT_CONTEXT = "tenantContext";

    /** 审批决策 key（resume 时由 approval 注入：true=通过，false=拒绝） */
    public static final String APPROVED = "approved";
}
