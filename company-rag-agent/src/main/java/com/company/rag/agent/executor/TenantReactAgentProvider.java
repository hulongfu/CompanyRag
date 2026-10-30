package com.company.rag.agent.executor;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;

/** 按租户取 ReactAgent 实例（实现：agent 模块 TenantAgentCache） */
public interface TenantReactAgentProvider {

    /** tenantId 为 null 时返回仅含共享工具的默认实例（后台任务/无租户入口用） */
    ReactAgent agentFor(Long tenantId);

    /** 单租户定义变更失效 */
    void invalidate(Long tenantId);

    /** MCP 工具集变更等全局事件：全部失效 */
    void invalidateAll();
}
