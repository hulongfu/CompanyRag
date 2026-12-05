package com.company.rag.workflow.service;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.domain.model.WorkflowInstance;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowInstanceMapper;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import com.company.rag.workflow.engine.WorkflowKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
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
        return start(graphId, initState, null);
    }

    /**
     * 启动工作流（可带客户端幂等键）。
     *
     * <p><b>幂等语义（§38 第 11 条）</b>：{@code idempotencyKey} 非空时，「查 + 插」由列上的
     * 部分唯一索引兜底（与 {@code idx_*_wf_task_pending_doc} 同一手法：全仓无 RLock，
     * 查后插必有竞态）。命中已有实例时<b>直接返回该实例的现状，不重跑图</b>——重跑才是
     * 缺陷本体（重复实例 + 重复审批单）。</p>
     *
     * <p>注意：幂等键代表「同一次提交」。若首次提交以 FAILED 收场，本方法会返回那个失败实例
     * （{@code interrupted=false, output=null}）而不是重新起一条；要重跑请换新键。</p>
     *
     * @param idempotencyKey 客户端幂等键，空串按未携带处理
     */
    public WorkflowResult start(String graphId, Map<String, Object> initState, String idempotencyKey) {
        Long tenantId = TenantContext.getTenantId();
        if (tenantId == null) {
            throw new IllegalStateException("tenantId required for workflow start (WorkflowInstanceService)");
        }

        String key = (idempotencyKey == null || idempotencyKey.isBlank()) ? null : idempotencyKey.trim();
        if (key != null) {
            WorkflowInstance existing = instanceMapper.selectByIdempotencyKey(key);
            if (existing != null) {
                return replay(existing, key);
            }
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
        inst.setIdempotencyKey(key);
        inst.setCreatedAt(LocalDateTime.now());
        inst.setUpdatedAt(LocalDateTime.now());
        try {
            instanceMapper.insert(inst);
        } catch (DuplicateKeyException e) {
            // 并发同键：另一条请求已抢先落库。键非空时冲突只可能是幂等索引，回查后按幂等命中处理；
            // 回查不到说明冲突来自别处（如主键），必须原样上抛，不能伪装成幂等成功。
            WorkflowInstance raced = key == null ? null : instanceMapper.selectByIdempotencyKey(key);
            if (raced == null) {
                throw e;
            }
            log.info("幂等键并发命中 | key={} | instanceId={}", key, raced.getId());
            return replay(raced, key);
        }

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
                String node = resolveInterruptedNode(graphId, rc, im);
                updateInstance(instanceId, "INTERRUPTED", node, node);
                // 审批目标二选一，判定顺序固定（spec §4.2）：先取分组，非空即完全跳过 approverRoleOf。
                // 顺序颠倒会让 approverRoleOf 的 manager 缺省值把只配 group 的节点填上幽灵角色，
                // 既让 DB 的 chk_wf_appr_target 拒收，也让门禁分支歧义。
                Long approverGroupId = registry.approverGroupOf(graphId, node);
                String approverRole = approverGroupId == null
                        ? registry.approverRoleOf(graphId, node) : null;
                Long taskId = approvalService.createTask(instanceId, node, approverRole, approverGroupId,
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
            OverAllState resumeState = resumeState(cg,
                    registry.getSaver(inst.getGraphId()).get(rc), updates);
            NodeOutput out = cg.invokeAndGetOutput(resumeState, rc).orElse(null);

            if (out instanceof InterruptionMetadata im) {
                String node = resolveInterruptedNode(inst.getGraphId(), rc, im);
                updateInstance(instanceId, "INTERRUPTED", node, node);
                // 审批目标二选一，判定顺序固定（spec §4.2）：先取分组，非空即完全跳过 approverRoleOf。
                Long approverGroupId = registry.approverGroupOf(inst.getGraphId(), node);
                String approverRole = approverGroupId == null
                        ? registry.approverRoleOf(inst.getGraphId(), node) : null;
                Long taskId = approvalService.createTask(inst.getId(), node, approverRole, approverGroupId,
                        im, tenantId, asLong(updates.get("documentId")));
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
     * 这里改为：由本类读 checkpoint（在 {@code resume} 内取好后传入），把「checkpoint 状态 +
     * 本次 updates」作为初始 data，并给每个键登记 ReplaceStrategy，保证一个键都不会被过滤掉。</p>
     *
     * <p>同时 updates 必须并入 data：框架的 {@code STATE_UPDATE} 通道只在目标节点实现
     * {@code InterruptableAction} 时才生效，本项目的审批门节点是普通 NodeAction，不走那条路。</p>
     *
     * <p><b>append 键必须留在基座外</b>（与 agent 侧 {@code ResumeInputs} 同源约束）：框架拿到本
     * state 后还会把 checkpoint 再合并一次，{@code AppendStrategy} 允许重复且不去重，基座里预置过
     * 的 append 键会被追加两遍并写回 checkpoint，多次续跑持续累积。当前 JSON 图未声明任何 append
     * 键，故此处只为将来声明 append 键时不留隐患。</p>
     */
    private OverAllState resumeState(CompiledGraph cg, Optional<Checkpoint> checkpoint,
                                     Map<String, Object> updates) {
        Map<String, com.alibaba.cloud.ai.graph.KeyStrategy> strategies =
                new HashMap<>(cg.getKeyStrategyMap());

        Map<String, Object> data = new HashMap<>();
        checkpoint.ifPresent(cp -> cp.getState().forEach((key, value) -> {
            if (!(strategies.get(key) instanceof AppendStrategy)) {
                data.put(key, value);
            }
        }));
        data.putAll(updates);

        // 未登记策略的键在框架合并时会被静默丢弃，故给基座里每个键兜底登记 ReplaceStrategy
        data.keySet().forEach(k ->
                strategies.putIfAbsent(k, new com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy()));

        return new OverAllState(data).registerKeyAndStrategy(strategies);
    }

    /**
     * 解析「停在哪个门节点上」——即被 interruptBefore 拦住、<b>尚未执行</b>的那个节点。
     *
     * <p><b>为什么不能用 {@code im.node()}</b>：框架 {@code MainGraphExecutor} 构造中断元数据时传的是
     * {@code GraphRunnerContext.getCurrentNodeId()}，语义是「最后一个<b>已执行完</b>的节点」。例如
     * {@code tpl_intro → gate_1}，中断时 {@code im.node()} 返回的是 {@code tpl_intro}。用它去查
     * approverRole 必然查不到而回落默认 manager，审批任务就会派给错误的角色（越权级缺陷），实例的
     * currentNode 也会记错。demo-approval 图从未断言过节点 id，所以这个错位一直没被发现。</p>
     *
     * <p>真正的待执行门节点只落在 checkpoint 的 {@code nextNodeId} 上（框架在每个节点执行完后写
     * {@code checkpoint(nodeId=已执行节点, nextNodeId=下一节点)}，随后 shouldInterrupt 命中直接返回，
     * 不再产生新 checkpoint），因此以它为准。</p>
     *
     * <p>取不到就抛，不做「退回 im.node()」的兜底：宁可让这次启动失败，也不能把审批任务静默派给
     * 错误的角色。</p>
     */
    private String resolveInterruptedNode(String graphId, RunnableConfig rc, InterruptionMetadata im) {
        return registry.getSaver(graphId).get(rc)
                .map(cp -> cp.getNextNodeId())
                .filter(n -> n != null && !n.isBlank())
                .orElseThrow(() -> new IllegalStateException(
                        "无法确定中断节点：checkpoint 缺少 nextNodeId，graphId=" + graphId
                                + ", threadId=" + rc.threadId().orElse("?")
                                + ", im.node=" + im.node()));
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

    /**
     * 幂等命中：按已存在实例的现状重建返回结果，<b>绝不重跑图</b>。
     *
     * <p>INTERRUPTED 时回读该实例在途的 PENDING 审批单，让调用方拿到与首次提交一致的 taskId；
     * 查不到待办（审批已完成或首跑未建单即崩溃）则 taskId 为 null，状态字段仍如实反映实例。</p>
     */
    private WorkflowResult replay(WorkflowInstance existing, String key) {
        if ("INTERRUPTED".equals(existing.getStatus())) {
            Long taskId = taskMapper.selectList(
                            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<WorkflowApprovalTask>()
                                    .eq(WorkflowApprovalTask::getInstanceId, existing.getId())
                                    .eq(WorkflowApprovalTask::getStatus, "PENDING")
                                    .orderByDesc(WorkflowApprovalTask::getCreatedAt)
                                    .last("LIMIT 1"))
                    .stream().findFirst().map(WorkflowApprovalTask::getId).orElse(null);
            log.info("幂等键命中在途实例 | key={} | instanceId={} | node={} | taskId={}",
                    key, existing.getId(), existing.getCurrentNode(), taskId);
            return WorkflowResult.interrupted(existing.getId(), existing.getCurrentNode(), taskId);
        }
        log.info("幂等键命中已终态实例 | key={} | instanceId={} | status={}",
                key, existing.getId(), existing.getStatus());
        // 终态实例不重跑也不回放 output（output 在 checkpoint 里，重放语义只保证「不重复起单」）
        return WorkflowResult.completed(existing.getId(), null);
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
