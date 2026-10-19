package com.company.rag.workflow.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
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

    /**
     * 反向依赖 WorkflowInstanceService 以驱动 resume。
     * 用 @Lazy setter 注入打破与 WorkflowInstanceService 的构造循环
     * （否则 Spring 启动报 BeanCurrentlyInCreationException）；
     * setter 形式同时便于集成测试手动装配 {@code approvalService.setInstanceService(...)}。
     */
    private WorkflowInstanceService instanceService;

    public WorkflowApprovalService(WorkflowApprovalTaskMapper mapper) {
        this.mapper = mapper;
    }

    @Lazy
    @Autowired
    public void setInstanceService(WorkflowInstanceService instanceService) {
        this.instanceService = instanceService;
    }

    public Long createTask(Long instanceId, String nodeId, String role,
                           com.alibaba.cloud.ai.graph.action.InterruptionMetadata im, Long tenantId) {
        WorkflowApprovalTask t = new WorkflowApprovalTask();
        t.setTenantId(tenantId);
        t.setInstanceId(instanceId);
        t.setNodeId(nodeId);
        t.setApproverRole(role);
        t.setStatus("PENDING");
        t.setPayloadJson(im != null ? im.toString() : null);
        t.setCreatedAt(LocalDateTime.now());
        mapper.insert(t);
        return t.getId();
    }

    /**
     * 两段式审批：原子翻 PENDING→APPROVED（并发安全，非 PENDING→409），再驱动 resume；
     * resume 失败→补偿回滚 APPROVED→PENDING，抛 ResumeFailedException（可重试，不 409 死锁）。
     */
    @Transactional
    public ApproveResult approve(Long taskId, boolean decision) {
        int n = atomicFlipToApproved(taskId);          // PENDING->APPROVED，影响行数判定并发
        if (n == 0) {
            throw new ConflictException("task not pending (concurrent or already decided): " + taskId);
        }
        WorkflowApprovalTask t = mapper.selectById(taskId);
        try {
            instanceService.resume(t.getInstanceId(), Map.of("approved", decision));
            return ApproveResult.ok(t.getInstanceId());
        } catch (Exception e) {
            atomicRollbackToPending(taskId);            // 补偿：APPROVED->PENDING
            throw new ResumeFailedException("resume failed, task rolled back to PENDING for retry", e);
        }
    }

    /** 拒绝：复用两段式；decision=false */
    public ApproveResult reject(Long taskId, String reason) {
        return approve(taskId, false);
    }

    /** resume 失败后的显式重试入口（等价再次 approve，因已回 PENDING） */
    @Transactional
    public ApproveResult resumeRetry(Long taskId) {
        WorkflowApprovalTask t = mapper.selectById(taskId);
        if (t == null || !"PENDING".equals(t.getStatus())) {
            throw new ConflictException("task not in PENDING, cannot retry: " + taskId);
        }
        try {
            instanceService.resume(t.getInstanceId(), Map.of("approved", true));
            return ApproveResult.ok(t.getInstanceId());
        } catch (Exception e) {
            throw new ResumeFailedException("resume retry failed", e);
        }
    }

    public List<WorkflowApprovalTask> listPending(String role) {
        Long tenantId = TenantContext.getTenantId();
        LambdaQueryWrapper<WorkflowApprovalTask> w = new LambdaQueryWrapper<>();
        w.eq(WorkflowApprovalTask::getTenantId, tenantId)
                .eq(WorkflowApprovalTask::getStatus, "PENDING");
        if (role != null) {
            w.eq(WorkflowApprovalTask::getApproverRole, role);
        }
        return mapper.selectList(w);
    }

    /** 原子条件更新 PENDING->APPROVED；返回影响行数 */
    int atomicFlipToApproved(Long taskId) {
        LambdaUpdateWrapper<WorkflowApprovalTask> w = new LambdaUpdateWrapper<WorkflowApprovalTask>()
                .eq(WorkflowApprovalTask::getId, taskId)
                .eq(WorkflowApprovalTask::getStatus, "PENDING");
        WorkflowApprovalTask u = new WorkflowApprovalTask();
        u.setStatus("APPROVED");
        u.setDecidedAt(LocalDateTime.now());
        return mapper.update(u, w);
    }

    /** 补偿回滚 APPROVED->PENDING */
    int atomicRollbackToPending(Long taskId) {
        LambdaUpdateWrapper<WorkflowApprovalTask> w = new LambdaUpdateWrapper<WorkflowApprovalTask>()
                .eq(WorkflowApprovalTask::getId, taskId)
                .eq(WorkflowApprovalTask::getStatus, "APPROVED");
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

    public static class ConflictException extends RuntimeException {
        public ConflictException(String m) {
            super(m);
        }
    }

    public static class ResumeFailedException extends RuntimeException {
        public ResumeFailedException(String m, Throwable c) {
            super(m, c);
        }
    }
}
