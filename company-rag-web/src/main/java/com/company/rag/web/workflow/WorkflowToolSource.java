package com.company.rag.web.workflow;

import com.company.rag.agent.tool.AgentTool;
import com.company.rag.agent.tool.TenantToolSource;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.service.WorkflowInstanceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 当前租户的工作流工具源：AgentFactory 构建每租户 ReactAgent 时调用一次（快照式）。
 * 定义变更经 WorkflowDefinitionChangedEvent 失效 Agent 缓存后重新调用，天然拿到最新定义。
 * selectAllForTenant 走 RLS，SQL 无需 tenant_id 条件（纵深防御见 workflow_definition 的 policy）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WorkflowToolSource implements TenantToolSource {

    private final WorkflowDefinitionMapper definitionMapper;
    private final WorkflowInstanceService instanceService;

    @Override
    public List<AgentTool> toolsForCurrentTenant() {
        if (TenantContext.getTenantId() == null) {
            return List.of();
        }
        try {
            return definitionMapper.selectAllForTenant().stream()
                    .filter(d -> "ENABLED".equals(d.getStatus()))
                    .<AgentTool>map(d -> new WorkflowTool(d, instanceService))
                    .toList();
        } catch (Exception e) {
            // 定义表缺失（DDL 未部署）等异常不能打穿 Agent 构建——共享工具仍须可用
            log.warn("[workflow-tool-source] 加载租户工作流失败，本轮不暴露工作流 | err={}", e.toString());
            return List.of();
        }
    }
}
