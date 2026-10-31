package com.company.rag.agent.tool;

import java.util.List;

/**
 * 租户工具源：按当前线程租户返回该租户专属工具（第一期唯一实现是 web 的 WorkflowToolSource）。
 * agent/rag 只依赖本接口，不依赖 workflow —— 依赖方向红线（R1）的落点。
 */
public interface TenantToolSource {

    /** 必须在有 TenantContext 的线程调用；无租户上下文返回空列表 */
    List<AgentTool> toolsForCurrentTenant();
}
