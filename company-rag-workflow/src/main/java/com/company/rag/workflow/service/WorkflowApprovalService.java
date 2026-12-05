package com.company.rag.workflow.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.company.rag.common.event.WorkflowCompletedEvent;
import com.company.rag.common.exception.BizException;
import com.company.rag.common.security.UserContext;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.domain.model.WorkflowInstance;
import com.company.rag.workflow.domain.repository.ApproverGroupMemberMapper;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.domain.repository.WorkflowInstanceMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
public class WorkflowApprovalService {

    private final WorkflowApprovalTaskMapper mapper;
    /** 终态事件需要实例上的 origin 字段与 graphId（不能依赖审批请求的 ThreadLocal） */
    private final WorkflowInstanceMapper instanceMapper;
    /** 取定义名给会话消息用；定义可能已删，允许查不到 */
    private final WorkflowDefinitionMapper definitionMapper;
    private final ApplicationEventPublisher publisher;
    /** 分组归属判定（spec §4.1）。直接依赖 Mapper 而非 Service：分组 Service 按 §3.4 落在 web，
     *  若引入会形成 workflow → web 的反向依赖，违反铁律 R1。 */
    private final ApproverGroupMemberMapper groupMemberMapper;

    /**
     * 反向依赖 WorkflowInstanceService 以驱动 resume。
     * 用 @Lazy setter 注入打破与 WorkflowInstanceService 的构造循环
     * （否则 Spring 启动报 BeanCurrentlyInCreationException）；
     * setter 形式同时便于集成测试手动装配 {@code approvalService.setInstanceService(...)}。
     */
    private WorkflowInstanceService instanceService;

    public WorkflowApprovalService(WorkflowApprovalTaskMapper mapper,
                                   WorkflowInstanceMapper instanceMapper,
                                   WorkflowDefinitionMapper definitionMapper,
                                   ApplicationEventPublisher publisher,
                                   ApproverGroupMemberMapper groupMemberMapper) {
        this.mapper = mapper;
        this.instanceMapper = instanceMapper;
        this.definitionMapper = definitionMapper;
        this.publisher = publisher;
        this.groupMemberMapper = groupMemberMapper;
    }

    @Lazy
    @Autowired
    public void setInstanceService(WorkflowInstanceService instanceService) {
        this.instanceService = instanceService;
    }

    public Long createTask(Long instanceId, String nodeId, String role,
                           com.alibaba.cloud.ai.graph.action.InterruptionMetadata im, Long tenantId) {
        return createTask(instanceId, nodeId, role, null, im, tenantId, null);
    }

    /**
     * 创建审批单。
     *
     * @param role            审批角色（角色任务用；分组任务传 null）
     * @param approverGroupId 审批分组 ID（分组任务用；角色任务传 null）。两者恰居其一由
     *                        {@code chk_wf_appr_target} 在 DB 层强制，建单侧的「先 group 后 role」
     *                        保证不会同时非空。
     * @param documentId      关联业务文档 ID（发布审批场景由图状态透传，通用流程传 null）
     */
    public Long createTask(Long instanceId, String nodeId, String role, Long approverGroupId,
                           com.alibaba.cloud.ai.graph.action.InterruptionMetadata im, Long tenantId,
                           Long documentId) {
        WorkflowApprovalTask t = new WorkflowApprovalTask();
        t.setTenantId(tenantId);
        t.setInstanceId(instanceId);
        t.setNodeId(nodeId);
        t.setApproverRole(role);
        t.setApproverGroupId(approverGroupId);
        t.setStatus("PENDING");
        t.setDocumentId(documentId);
        // payload 只放结构化业务字段：原实现裸存 im.toString()，前端列表无法渲染
        t.setPayloadJson(documentId != null ? "{\"documentId\":" + documentId + "}"
                : (im != null ? im.toString() : null));
        t.setCreatedAt(LocalDateTime.now());
        mapper.insert(t);
        return t.getId();
    }

    /**
     * 两段式审批：原子翻 PENDING→APPROVED（并发安全 + 租户收敛，非 PENDING/越权→409），再驱动 resume；
     * resume 失败→补偿回滚 APPROVED→PENDING，抛 ResumeFailedException（可重试，不 409 死锁）。
     *
     * <p>遗留①（租户收敛）：UPDATE 条件带 tenantId，杜绝恶意构造他租户 taskId 越权审批
     * （纵深防御：即使 search_path 路由失效也不可越权；selectById 后亦校验归属）。
     * 遗留②（角色鉴权）：fail-closed 校验当前用户角色（UserContext）与 task.approverRole 匹配。</p>
     */
    @Transactional
    public ApproveResult approve(Long taskId, boolean decision) {
        Long tenantId = requireTenant();
        WorkflowApprovalTask t = mapper.selectById(taskId);
        assertOwned(t, tenantId);            // 归属校验（越权/不存在 → 409）
        assertCanApprove(t);                 // 角色校验（不匹配 → 403）
        int n = atomicFlipDecision(taskId, tenantId, decision, null);   // PENDING->APPROVED/REJECTED（带租户条件），影响行数判定并发
        if (n == 0) {
            throw new ConflictException("task not pending (concurrent or already decided): " + taskId);
        }
        try {
            return resumeAndPublish(t, decision, null);
        } catch (Exception e) {
            atomicRollbackToPending(taskId, tenantId);    // 补偿：APPROVED/REJECTED->PENDING
            throw new ResumeFailedException("resume failed, task rolled back to PENDING for retry", e);
        }
    }

    /**
     * 拒绝：独立实现（原实现自调用 approve，既绕过 @Transactional 代理又丢弃 reason）。
     * 事务边界与 approve 完全一致：翻转 → resume(false) → 失败则回滚 PENDING。
     */
    @Transactional
    public ApproveResult reject(Long taskId, String reason) {
        Long tenantId = requireTenant();
        WorkflowApprovalTask t = mapper.selectById(taskId);
        assertOwned(t, tenantId);
        assertCanApprove(t);
        if (reason == null || reason.isBlank()) {
            throw new BizException("拒绝必须填写理由");
        }
        if (atomicFlipDecision(taskId, tenantId, false, reason) == 0) {
            throw new ConflictException("task not pending (concurrent or already decided): " + taskId);
        }
        try {
            return resumeAndPublish(t, false, reason);
        } catch (Exception e) {
            atomicRollbackToPending(taskId, tenantId);
            throw new ResumeFailedException("resume failed, task rolled back to PENDING for retry", e);
        }
    }

    /**
     * resume 失败后的显式重试：判决必须由调用方显式传入，默认拒绝（Controller 侧 defaultValue=false）。
     *
     * <p>原实现硬编码 approved=true。task 回滚后 status 已回到 PENDING、原始判决不可从 status 推断，
     * 故不能猜；回滚条件含 REJECTED 后若仍固定 true，「拒绝→失败→回滚→重试」会把拒绝翻成通过（权限级缺陷）。</p>
     */
    @Transactional
    public ApproveResult resumeRetry(Long taskId, boolean decision) {
        Long tenantId = requireTenant();
        WorkflowApprovalTask t = mapper.selectById(taskId);
        assertOwned(t, tenantId);
        assertCanApprove(t);
        if (!"PENDING".equals(t.getStatus())) {
            throw new ConflictException("task not in PENDING, cannot retry: " + taskId);
        }
        try {
            return resumeAndPublish(t, decision, null);
        } catch (Exception e) {
            throw new ResumeFailedException("resume retry failed", e);
        }
    }

    /**
     * resume 终态统一收口：只有跑到终点（interrupted()==false）才发 WorkflowCompletedEvent。
     * 多 interrupt 图 resume 后再中断属于「继续等人」，不是终态，绝不发事件。
     * terminalStatus 由判决决定——引擎与实例状态不区分通过/拒绝（reject 同样 resume 到 COMPLETED）。
     */
    private ApproveResult resumeAndPublish(WorkflowApprovalTask t, boolean decision, String reason) {
        WorkflowResult r = instanceService.resume(t.getInstanceId(), Map.of("approved", decision));
        if (!r.interrupted()) {
            publishCompleted(t.getInstanceId(), decision, reason, r);
        }
        return ApproveResult.ok(t.getInstanceId());
    }

    private void publishCompleted(Long instanceId, boolean decision, String reason, WorkflowResult r) {
        try {
            WorkflowInstance inst = instanceMapper.selectById(instanceId);
            if (inst == null) {
                return;
            }
            WorkflowDefinition def = definitionMapper.selectByGraphId(inst.getGraphId());
            String outputText = null;
            if (decision && r.output() instanceof com.alibaba.cloud.ai.graph.NodeOutput out) {
                outputText = out.state().value(com.company.rag.workflow.engine.WorkflowKeys.FINAL_OUTPUT)
                        .map(String::valueOf).orElse(null);
            }
            // 时延语义 = 实例创建 → 终态（跨审批等待的真实耗时）；createdAt 缺失时回落 0
            long latencyMs = inst.getCreatedAt() == null ? 0L
                    : Math.max(0L, java.time.Duration.between(inst.getCreatedAt(),
                            java.time.LocalDateTime.now()).toMillis());
            publisher.publishEvent(new WorkflowCompletedEvent(this, instanceId, inst.getGraphId(),
                    def != null ? def.getName() : null, inst.getTenantId(),
                    inst.getOriginSessionId(), inst.getOriginUserId(),
                    decision ? WorkflowCompletedEvent.TerminalStatus.COMPLETED
                            : WorkflowCompletedEvent.TerminalStatus.REJECTED,
                    outputText, reason, latencyMs));
        } catch (Exception e) {
            // 事件发布失败不能把审批事务带崩（审批已生效、resume 已成功）
            log.warn("[workflow-approval] 终态事件发布失败 | instanceId={} | err={}", instanceId, e.toString());
        }
    }

    /**
     * 待办列表：分组任务只对「我是其成员」的人可见，角色任务行为不变（spec G4）。
     *
     * <p>过滤<b>上线即必须生效</b>：前端调本接口不传 role，分组任务 approver_role 为 NULL，
     * 若做成「仅在传了 groupId 时才过滤」，分组任务一上线就全员可见。</p>
     *
     * <p>显式传 role 时分组任务（approver_role IS NULL）会被该条件排除 —— 按角色筛选与按分组筛选
     * 语义互斥，已登记进 api-contracts.md，避免被当成漏单。</p>
     *
     * <p>保持现状语义：无分页、无排序（分页仅 history 有），不顺手补。</p>
     */
    public List<WorkflowApprovalTask> listPending(String role) {
        return listPending(role, null);
    }

    public List<WorkflowApprovalTask> listPending(String role, Long groupId) {
        Long tenantId = requireTenant();   // 无租户上下文 fail-fast，避免返回空列表掩盖装配问题
        Long userId = UserContext.getCurrentUserId();
        if (userId == null) {
            // 分组可见性依赖当前用户 id：没有 id 就无法判定成员关系，fail-closed 而非放行全量
            throw new ForbiddenException("no authenticated user id in context");
        }
        return groupMemberMapper.selectPendingVisibleTo(tenantId, role, groupId, userId);
    }

    /**
     * 审批历史查询。tenantId 一律取当前租户（不接受入参），防越权读他租户审批记录。
     * size 钳制到 [1,100]、page 下限 1，避免 size=0 或超大 OFFSET 拖库。
     */
    public PageResult listHistory(String status, Long documentId, int page, int size) {
        Long tenantId = requireTenant();
        int safeSize = Math.min(Math.max(size, 1), 100);
        int safePage = Math.max(page, 1);
        long total = mapper.countHistory(tenantId, status, documentId);
        List<WorkflowApprovalTask> items = total == 0
                ? List.of()
                : mapper.selectHistoryPage(tenantId, status, documentId, safeSize, (safePage - 1) * safeSize);
        return new PageResult(items, total, safePage, safeSize);
    }

    /** 分页结果（铁律 R4：统一经 R&lt;T&gt; 返回；不复用 MP 的 IPage，避免引入未启用的分页插件语义） */
    public record PageResult(List<WorkflowApprovalTask> items, long total, int page, int size) {
    }

    // ---- 安全收敛（遗留①租户收敛 + 遗留②角色鉴权） ----

    /** 取当前租户；无上下文 fail-fast（审批链路不允许匿名）。 */
    private Long requireTenant() {
        Long tid = TenantContext.getTenantId();
        if (tid == null) {
            throw new IllegalStateException("tenantId required for approval (WorkflowApprovalService)");
        }
        return tid;
    }

    /** 归属校验（纵深防御）：task 不存在或不属于当前租户 → 409 语义，杜绝越权审批。 */
    private void assertOwned(WorkflowApprovalTask t, Long tenantId) {
        if (t == null || !tenantId.equals(t.getTenantId())) {
            throw new ConflictException("task not found or not owned by current tenant: " + tenantId);
        }
    }

    /**
     * 审批门禁（fail-closed）：分组任务看分组归属，其余看角色。
     *
     * <p>分支选择<b>只看 approver_group_id 是否为空，不看角色是否为空</b>（spec §4.1-1）。
     * 分组分支内「分组不存在」「分组属他租户」「成员关系不成立」「当前用户 id 为空」四者一律 403，
     * <b>绝不回落到角色分支</b>（§4.1-2）。分组分支不给 admin 开后门：平台 admin 非成员同样 403，
     * 与角色分支的 ADMIN 放行语义<b>刻意不同</b>（§4.2：无超管兜底，解卡只能靠数据修复或后续改派）。</p>
     *
     * <p>无 TenantContext 的线程不在本方法语义内：{@code TenantSchemaInterceptor} 对本 Mapper
     * （非系统模式）直接抛 {@code IllegalStateException}，fail-closed 发生在拦截器层（表现为 500）。
     * <b>严禁在此 catch 该异常转 403</b>，否则会把上下文丢失的真实故障洗成权限拒绝。</p>
     */
    private void assertCanApprove(WorkflowApprovalTask t) {
        if (t.getApproverGroupId() != null) {
            Long userId = UserContext.getCurrentUserId();
            if (userId == null) {
                // 分组分支依赖的是 user id，与下面的 role 前置校验是两回事，必须独立校验（§4.1-6）
                throw new ForbiddenException("no authenticated user id in context");
            }
            if (groupMemberMapper.countMembership(t.getApproverGroupId(), userId)
                    <= ApproverGroupMemberMapper.MEMBERSHIP_NONE) {
                throw new ForbiddenException("非该审批分组人员或分组不存在，无权审批：groupId="
                        + t.getApproverGroupId());
            }
            return;
        }
        String current = UserContext.getCurrentUserRole();
        if (current == null || current.isBlank()) {
            throw new ForbiddenException("no authenticated role in context");
        }
        String need = t.getApproverRole();
        if (need != null && !need.isBlank()
                && !need.equalsIgnoreCase(current) && !"ADMIN".equalsIgnoreCase(current)) {
            throw new ForbiddenException("role '" + current + "' not allowed to approve task requiring '" + need + "'");
        }
    }

    /**
     * 原子条件更新 PENDING → APPROVED/REJECTED（按 decision 落态）。
     *
     * <p>原实现 atomicFlipToApproved 无条件置 APPROVED，导致拒绝也记成 APPROVED、审批记录不可读。
     * 保留 tenantId 收敛条件（遗留①纵深防御）。</p>
     *
     * @return 影响行数（0 表示非 PENDING 或越权）
     */
    int atomicFlipDecision(Long taskId, Long tenantId, boolean decision, String reason) {
        LambdaUpdateWrapper<WorkflowApprovalTask> w = new LambdaUpdateWrapper<WorkflowApprovalTask>()
                .eq(WorkflowApprovalTask::getId, taskId)
                .eq(WorkflowApprovalTask::getTenantId, tenantId)
                .eq(WorkflowApprovalTask::getStatus, "PENDING")
                // 必须显式写（含 null）：实体更新会忽略 null 字段，导致「拒绝失败回滚后改判通过」
                // 仍残留上一次的拒绝理由，污染审计可读性
                .set(WorkflowApprovalTask::getDecisionReason, reason);
        WorkflowApprovalTask u = new WorkflowApprovalTask();
        u.setStatus(decision ? "APPROVED" : "REJECTED");
        u.setDecidedAt(LocalDateTime.now());
        return mapper.update(u, w);
    }

    /**
     * 补偿回滚 → PENDING。条件必须覆盖 APPROVED 与 REJECTED：
     * 否则「拒绝后 resume 失败」永远回滚不到 PENDING，该单 409 死锁。
     */
    int atomicRollbackToPending(Long taskId, Long tenantId) {
        LambdaUpdateWrapper<WorkflowApprovalTask> w = new LambdaUpdateWrapper<WorkflowApprovalTask>()
                .eq(WorkflowApprovalTask::getId, taskId)
                .eq(WorkflowApprovalTask::getTenantId, tenantId)
                .in(WorkflowApprovalTask::getStatus, "APPROVED", "REJECTED");
        WorkflowApprovalTask u = new WorkflowApprovalTask();
        u.setStatus("PENDING");
        return mapper.update(u, w);
    }

    // ---- 返回/异常 ----
    public static class ApproveResult {
        public final Long instanceId;
        public final boolean ok;

        private ApproveResult(Long instanceId, boolean ok) {
            this.instanceId = instanceId;
            this.ok = ok;
        }

        public static ApproveResult ok(Long i) {
            return new ApproveResult(i, true);
        }
    }

    /** 409 语义：任务已决策/并发/不存在。继承 BizException 以便全局处理器映射为 409。 */
    public static class ConflictException extends BizException {
        public ConflictException(String m) {
            super(409, m);
        }
    }

    public static class ResumeFailedException extends RuntimeException {
        public ResumeFailedException(String m, Throwable c) {
            super(m, c);
        }
    }

    /** 403 语义：角色不符或无认证上下文（遗留②）。 */
    public static class ForbiddenException extends BizException {
        public ForbiddenException(String m) {
            super(403, m);
        }
    }
}
