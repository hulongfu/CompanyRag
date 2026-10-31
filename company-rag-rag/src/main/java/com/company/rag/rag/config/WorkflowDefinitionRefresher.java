package com.company.rag.rag.config;

import com.company.rag.agent.executor.TenantReactAgentProvider;
import com.company.rag.common.event.McpToolRegistryChangedEvent;
import com.company.rag.common.event.WorkflowDefinitionChangedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 工具集变更 → ReactAgent 实例失效（每租户实例化后，原 ReactAgentToolRefresher 的
 * 反射刷新通道退役：ReactAgent 构建期冻结工具快照，唯一可靠补偿是重建实例）。
 *
 * <p>两条链路：
 * ① 工作流定义变更 → 只失效该租户实例（事件自带 tenantId，监听线程无 TenantContext）；
 * ② MCP 工具表变更 → invalidateAll（共享工具变了，所有租户实例都过期），补偿被删监听器的职责。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WorkflowDefinitionRefresher {

    private final TenantReactAgentProvider tenantReactAgentProvider;

    @EventListener
    public void onWorkflowDefinitionChanged(WorkflowDefinitionChangedEvent event) {
        log.info("[rag-agent-refresh] 工作流定义变更，失效租户 Agent 实例 | tenantId={} | graphId={} | type={}",
                event.getTenantId(), event.getGraphId(), event.getChangeType());
        tenantReactAgentProvider.invalidate(event.getTenantId());
    }

    @EventListener
    public void onMcpToolRegistryChanged(McpToolRegistryChangedEvent event) {
        log.info("[rag-agent-refresh] MCP 工具表变更，全量失效租户 Agent 实例 | clientId={}", event.getClientId());
        tenantReactAgentProvider.invalidateAll();
    }
}
