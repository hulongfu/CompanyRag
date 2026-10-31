package com.company.rag.workflow.job;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.company.rag.common.event.ApprovalExpiredEvent;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.model.Tenant;
import com.company.rag.tenant.service.TenantService;
import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.domain.model.WorkflowInstance;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowInstanceMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 孤儿子单对账任务：每小时扫描一次，将 PENDING 且超过阈值的待办批量置为 EXPIRED，
 * 并联动其工作流实例为 EXPIRED（应用层兜底，对齐 schema 存储 TTL 的耐久模型）。
 *
 * <p>逐租户处理：对每个租户在该次处理内设置 {@link TenantContext}（tenantId+schema），
 * 依赖 {@code TenantSchemaInterceptor} 将 search_path 路由到该租户 schema；finally 清理上下文防串扰。</p>
 */
@Slf4j
@Component
public class WorkflowReconcileJob {

    private static final long DEFAULT_TIMEOUT_HOURS = 24L;

    private final TenantService tenantService;
    private final WorkflowApprovalTaskMapper taskMapper;
    private final WorkflowInstanceMapper instanceMapper;
    /** 超时事件发布：workflow 不得依赖 document（R1），经 common 层事件解耦 */
    private final ApplicationEventPublisher eventPublisher;
    private volatile long timeoutHours = DEFAULT_TIMEOUT_HOURS;

    public WorkflowReconcileJob(TenantService tenantService,
                                WorkflowApprovalTaskMapper taskMapper,
                                WorkflowInstanceMapper instanceMapper,
                                ApplicationEventPublisher eventPublisher) {
        this.tenantService = tenantService;
        this.taskMapper = taskMapper;
        this.instanceMapper = instanceMapper;
        this.eventPublisher = eventPublisher;
    }

    /** 超时阈值（小时）：默认 24 与既有常量一致，本期仅新增配置入口（§6.3） */
    @Value("${publish.approval.timeout-hours:24}")
    public void setTimeoutHours(long timeoutHours) {
        this.timeoutHours = timeoutHours;
    }

    @Scheduled(cron = "0 0 * * * ?")
    public void reconcile() {
        LocalDateTime threshold = LocalDateTime.now().minusHours(timeoutHours);
        List<Tenant> tenants = tenantService.getAllTenants();
        for (Tenant t : tenants) {
            try {
                TenantContext.setTenantId(t.getId());
                TenantContext.setSchema(t.getSchemaName());
                List<WorkflowApprovalTask> expired = taskMapper.selectExpiredPending(t.getId(), threshold);
                for (WorkflowApprovalTask task : expired) {
                    expireTask(task);
                    WorkflowInstance u = new WorkflowInstance();
                    u.setId(task.getInstanceId());
                    u.setStatus("EXPIRED");
                    u.setUpdatedAt(LocalDateTime.now());
                    instanceMapper.updateById(u);
                    // 联动回写文档发布态：workflow 不得依赖 document（R1），故经 common 层事件解耦。
                    // documentId 为空表示非文档类审批（通用流程），无需回写。
                    // schema 取外层 Tenant.getSchemaName()，与上面 TenantContext.setSchema 同源；
                    // WorkflowInstance 没有 schemaName 字段，不能从它取。
                    if (task.getDocumentId() != null) {
                        eventPublisher.publishEvent(new ApprovalExpiredEvent(this, task.getDocumentId(),
                                t.getId(), task.getId(), t.getSchemaName()));
                    }
                }
                if (!expired.isEmpty()) {
                    log.info("workflow reconcile: tenant={} expiredTasks={}", t.getId(), expired.size());
                }
            } catch (Exception e) {
                log.warn("workflow reconcile failed for tenant={}: {}", t.getId(), e.getMessage());
            } finally {
                TenantContext.clear();
            }
        }
    }

    private void expireTask(WorkflowApprovalTask task) {
        LambdaUpdateWrapper<WorkflowApprovalTask> w = new LambdaUpdateWrapper<>();
        w.eq(WorkflowApprovalTask::getId, task.getId())
                .eq(WorkflowApprovalTask::getStatus, "PENDING");
        WorkflowApprovalTask u = new WorkflowApprovalTask();
        u.setStatus("EXPIRED");
        u.setDecidedAt(LocalDateTime.now());
        taskMapper.update(u, w);
    }
}
