package com.company.rag.workflow.service;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.domain.model.WorkflowInstance;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowInstanceMapper;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import com.company.rag.workflow.engine.WorkflowKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

@Slf4j
@Service
public class WorkflowInstanceService {

    private final WorkflowGraphRegistry registry;
    private final WorkflowInstanceMapper instanceMapper;
    private final WorkflowApprovalTaskMapper taskMapper;
    private final WorkflowApprovalService approvalService;

    public WorkflowInstanceService(WorkflowGraphRegistry registry,
                                   WorkflowInstanceMapper instanceMapper,
                                   WorkflowApprovalTaskMapper taskMapper,
                                   WorkflowApprovalService approvalService) {
        this.registry = registry;
        this.instanceMapper = instanceMapper;
        this.taskMapper = taskMapper;
        this.approvalService = approvalService;
    }

    /**
     * 启动工作流。要求当前线程已有 TenantContext（schema + tenantId，R1 惰性构造需要）。
     * 实例 id 由数据库 BIGSERIAL 自增生成（先插入再回填 threadId）。
     */
    public WorkflowResult start(String graphId, Map<String, Object> initState) {
        Long tenantId = TenantContext.getTenantId();
        if (tenantId == null) {
            throw new IllegalStateException("tenantId required for workflow start (WorkflowInstanceService)");
        }

        // 先插入一行以拿到自增主键（BIGSERIAL + IdType.AUTO）
        WorkflowInstance inst = new WorkflowInstance();
        inst.setTenantId(tenantId);
        inst.setGraphId(graphId);
        inst.setStatus("RUNNING");
        inst.setCreatedAt(LocalDateTime.now());
        inst.setUpdatedAt(LocalDateTime.now());
        instanceMapper.insert(inst);
        Long instanceId = inst.getId();
        String threadId = "wf:" + String.valueOf(tenantId) + ":" + instanceId;
        inst.setThreadId(threadId);
        instanceMapper.updateById(inst);

        // 惰性编译并缓存单例图（S1'）+ 绑定 saver（R1：需租户上下文）
        CompiledGraph cg = registry.getOrCompile(graphId);
        try {
            // 每租户首次启用时建 checkpoint 表（去重由 saver 内部按租户保证）
            registry.getSaver(graphId).ensureTablesForCurrentTenant(false);
        } catch (Exception e) {
            throw new IllegalStateException("ensure checkpoint tables failed", e);
        }

        Map<String, Object> init = new HashMap<>(initState);
        // 透传租户快照给 worker 节点（沿用 HybridRetrievalWorkflow 的 TenantContextSnapshot 模式）
        init.put(WorkflowKeys.TENANT_CONTEXT, TenantContextSnapshot.captureNow());

        RunnableConfig rc = RunnableConfig.builder().threadId(threadId).build();
        try {
            GraphResponse<NodeOutput> resp = cg.invokeAndGetResponse(init, rc);
            NodeOutput out = resp.getOutput().get();   // 阻塞取中断/完成

            if (out instanceof InterruptionMetadata im) {
                String node = resolveInterruptedNode(im, resp);  // 见下方，依据 Task5 探针 Q5
                updateInstance(instanceId, "INTERRUPTED", node, node);
                Long taskId = approvalService.createTask(instanceId, node, roleOf(node), im, tenantId);
                return WorkflowResult.interrupted(instanceId, node, taskId);
            }
            updateInstance(instanceId, "COMPLETED", null, null);
            return WorkflowResult.completed(instanceId, out);
        } catch (Exception e) {
            updateInstance(instanceId, "FAILED", null, null);
            throw new RuntimeException("workflow start failed", e);
        }
    }

    /**
     * resume：必须复用同一缓存 CompiledGraph（S1'）。要求当前线程已有 TenantContext（同 start）。
     */
    public WorkflowResult resume(Long instanceId, Map<String, Object> updates) {
        WorkflowInstance inst = instanceMapper.selectById(instanceId);
        Long tenantId = inst.getTenantId();
        String threadId = inst.getThreadId();

        CompiledGraph cg = registry.getOrCompile(inst.getGraphId());
        RunnableConfig rc = RunnableConfig.builder()
                .threadId(threadId)
                .resume()
                .addStateUpdate(updates)
                .build();
        try {
            GraphResponse<NodeOutput> resp = cg.invokeAndGetResponse(new OverAllState(new HashMap<>()), rc);
            NodeOutput out = resp.getOutput().get();

            if (out instanceof InterruptionMetadata im) {
                String node = resolveInterruptedNode(im, resp);
                updateInstance(instanceId, "INTERRUPTED", node, node);
                Long taskId = approvalService.createTask(inst.getId(), node, roleOf(node), im, tenantId);
                return WorkflowResult.interrupted(instanceId, node, taskId);
            }
            updateInstance(instanceId, "COMPLETED", null, null);
            return WorkflowResult.completed(inst.getId(), out);
        } catch (Exception e) {
            throw new RuntimeException("workflow resume failed", e);
        }
    }

    /**
     * 中断节点解析（依据 Task5 探针 Q5）：InterruptionMetadata 继承 NodeOutput，门节点 id 经
     * {@code im.node()} 直接取回（public String node()）。回退：从 resp 元数据 interruptedNodes 取首个 key。
     */
    private String resolveInterruptedNode(InterruptionMetadata im, GraphResponse<NodeOutput> resp) {
        String node = im.node();
        if (node != null && !node.isBlank()) {
            return node;
        }
        // 回退路径：runtimeConfig/response 元数据中的 interruptedNodes 首 key
        Object meta = resp.getMetadata("interruptedNodes");
        if (meta instanceof Map<?, ?> m && !m.isEmpty()) {
            Object first = m.keySet().iterator().next();
            return String.valueOf(first);
        }
        return "unknown";
    }

    private void updateInstance(Long id, String status, String currentNode, String interruptedAt) {
        WorkflowInstance u = new WorkflowInstance();
        u.setId(id);
        u.setStatus(status);
        u.setCurrentNode(currentNode);
        u.setInterruptedAt(interruptedAt);
        u.setUpdatedAt(LocalDateTime.now());
        instanceMapper.updateById(u);
    }

    private String roleOf(String node) {
        // 默认角色映射；接入认证时统一（Q3）。MVP：节点名即角色提示
        return "manager";
    }
}
