package com.company.rag.workflow.service;

import com.alibaba.cloud.ai.graph.CompiledGraph;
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
import java.util.Optional;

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
     *
     * <p>实例 id 由 BIGSERIAL 序列<b>预取</b>后显式赋值：thread_id 依赖实例 id
     * （{@code wf:{tenantId}:{instanceId}}）且列上 NOT NULL，「先插空再回填」会在第一条 INSERT
     * 就违反约束。预取后一次插入即完整，也省掉一次 updateById 往返。</p>
     */
    public WorkflowResult start(String graphId, Map<String, Object> initState) {
        Long tenantId = TenantContext.getTenantId();
        if (tenantId == null) {
            throw new IllegalStateException("tenantId required for workflow start (WorkflowInstanceService)");
        }

        Long instanceId = instanceMapper.nextInstanceId();
        String threadId = "wf:" + String.valueOf(tenantId) + ":" + instanceId;
        WorkflowInstance inst = new WorkflowInstance();
        inst.setId(instanceId);
        inst.setTenantId(tenantId);
        inst.setGraphId(graphId);
        inst.setStatus("RUNNING");
        inst.setThreadId(threadId);
        // 发起人回传定位：审批可能在别的请求/别的进程完成，届时只能靠实例上落库的 origin 字段找回会话
        inst.setOriginSessionId(TenantContext.getSessionId());
        inst.setOriginUserId(TenantContext.getUserId());
        inst.setCreatedAt(LocalDateTime.now());
        inst.setUpdatedAt(LocalDateTime.now());
        instanceMapper.insert(inst);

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
            NodeOutput out = cg.invokeAndGetOutput(init, rc).orElse(null);   // 阻塞取中断/完成

            if (out instanceof InterruptionMetadata im) {
                String node = resolveInterruptedNode(im);  // 见下方，依据 Task5 探针 Q5
                updateInstance(instanceId, "INTERRUPTED", node, node);
                Long taskId = approvalService.createTask(instanceId, node, registry.approverRoleOf(graphId, node),
                        im, tenantId, asLong(init.get("documentId")));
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
            NodeOutput out = cg.invokeAndGetOutput(resumeState(cg, inst.getGraphId(), rc, updates), rc).orElse(null);

            if (out instanceof InterruptionMetadata im) {
                String node = resolveInterruptedNode(im);
                updateInstance(instanceId, "INTERRUPTED", node, node);
                Long taskId = approvalService.createTask(inst.getId(), node,
                        registry.approverRoleOf(inst.getGraphId(), node), im, tenantId,
                        asLong(updates.get("documentId")));
                return WorkflowResult.interrupted(instanceId, node, taskId);
            }
            updateInstance(instanceId, "COMPLETED", null, null);
            return WorkflowResult.completed(inst.getId(), out);
        } catch (Exception e) {
            throw new RuntimeException("workflow resume failed", e);
        }
    }

    /**
     * 构造 resume 用的 OverAllState：把 checkpoint 里的业务字段 + 本次审批决策显式带进去。
     *
     * <p>框架的 {@code initializeFromResume} 是拿<b>调用方传入的</b> OverAllState 调
     * {@code input(checkpoint.getState())}，而 {@code input()} 只合并 {@code keyStrategies}
     * 里登记过的键，其余静默丢弃。图定义没有声明 KeyStrategy，所以直接传空 state 会让
     * checkpoint 里的 documentId / tenantContext 全部丢失，resume 后的节点只能看到空状态。
     * 这里改为：自己读 checkpoint，把「checkpoint 状态 + 本次 updates」作为初始 data，并给
     * 每个键登记 ReplaceStrategy，保证一个键都不会被过滤掉。</p>
     *
     * <p>同时 updates 必须并入 data：框架的 {@code STATE_UPDATE} 通道只在目标节点实现
     * {@code InterruptableAction} 时才生效，本项目的审批门节点是普通 NodeAction，不走那条路。</p>
     */
    private OverAllState resumeState(CompiledGraph cg, String graphId, RunnableConfig rc,
                                     Map<String, Object> updates) throws Exception {
        Map<String, Object> data = new HashMap<>();
        registry.getSaver(graphId).get(rc)
                .ifPresent(cp -> data.putAll(cp.getState()));
        data.putAll(updates);

        Map<String, com.alibaba.cloud.ai.graph.KeyStrategy> strategies = new HashMap<>();
        data.keySet().forEach(k ->
                strategies.put(k, new com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy()));
        strategies.putAll(cg.getKeyStrategyMap());

        return new OverAllState(data).registerKeyAndStrategy(strategies);
    }

    /**
     * 中断节点解析（依据 Task5 探针 Q5）：InterruptionMetadata 继承 NodeOutput，门节点 id 经
     * {@code im.node()} 直接取回（public String node()）。回退：InterruptionMetadata 自身 metadata 的 nodeId。
     *
     * <p>注：中断经 {@code invokeAndGetOutput(...)} 的 last NodeOutput 返回（即 InterruptionMetadata），
     * 而非 invokeAndGetResponse 的 getOutput()（其中断路径 output future 为 null，实测 NPE）。</p>
     */
    private String resolveInterruptedNode(InterruptionMetadata im) {
        String node = im.node();
        if (node != null && !node.isBlank()) {
            return node;
        }
        return im.metadata("nodeId").map(String::valueOf).orElse("unknown");
    }

    /**
     * 查询实例状态（供 GET 控制器返回）。
     */
    public java.util.Map<String, Object> getStatus(Long instanceId) {
        WorkflowInstance inst = instanceMapper.selectById(instanceId);
        if (inst == null) {
            throw new IllegalArgumentException("workflow instance not found: " + instanceId);
        }
        java.util.Map<String, Object> m = new java.util.HashMap<>();
        m.put("id", inst.getId());
        m.put("tenantId", inst.getTenantId());
        m.put("graphId", inst.getGraphId());
        m.put("status", inst.getStatus());
        m.put("currentNode", inst.getCurrentNode());
        m.put("interruptedAt", inst.getInterruptedAt());
        m.put("threadId", inst.getThreadId());
        return m;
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

    /**
     * 宽松取 Long（Number/String 两路）。
     *
     * <p>绝不抛异常：状态里的业务字段解析失败不能让整个流程 start/resume 失败，
     * 解析不出即视为「无关联文档」返回 null。</p>
     */
    private static Long asLong(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
