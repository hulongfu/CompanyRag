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

    /** 最终输出键：EndNodeHandler 把 config.outputVariable 指向的值写到这里，WorkflowTool 只认这个键 */
    public static final String FINAL_OUTPUT = "__final_output__";

    /** 工具入参整体挂载键（不摊平，DSL 引用写 input.xxx，见设计 §3.2.1） */
    public static final String INPUT = "input";

    /** 条件路由键前缀：_route_<nodeId>，值是分支 handle（case_0/else），不是目标节点 id */
    public static final String ROUTE_PREFIX = "_route_";

    /** 节点输出键后缀：<nodeId>_output */
    public static final String OUTPUT_SUFFIX = "_output";

    /** 审批意见键前缀：review_<nodeId> */
    public static final String REVIEW_PREFIX = "review_";
}
