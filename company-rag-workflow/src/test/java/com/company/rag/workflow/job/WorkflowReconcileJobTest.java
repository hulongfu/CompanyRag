package com.company.rag.workflow.job;

import com.company.rag.common.event.ApprovalExpiredEvent;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.model.Tenant;
import com.company.rag.tenant.service.TenantService;
import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowInstanceMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Task 16 超时联动（§6.3，D6/D12）。
 *
 * <p>守两件事：文档类审批单超时必须发出 {@link ApprovalExpiredEvent} 且五个字段齐备
 * （schema 必须显式携带，web 侧监听器不能依赖本线程 ThreadLocal）；
 * 非文档类审批单（documentId 为空）不得发事件，否则监听器会拿 null documentId 去改发布态。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WorkflowReconcileJobTest {

    private static final long TENANT = 7L;
    private static final String SCHEMA = "tenant_7";
    private static final long TASK_ID = 55L;
    private static final long DOC_ID = 88L;

    @Mock
    private TenantService tenantService;
    @Mock
    private WorkflowApprovalTaskMapper taskMapper;
    @Mock
    private WorkflowInstanceMapper instanceMapper;
    @Mock
    private ApplicationEventPublisher eventPublisher;

    private WorkflowReconcileJob job;

    @BeforeEach
    void setUp() {
        job = new WorkflowReconcileJob(tenantService, taskMapper, instanceMapper, eventPublisher);
        Tenant t = new Tenant();
        t.setId(TENANT);
        t.setSchemaName(SCHEMA);
        when(tenantService.getAllTenants()).thenReturn(List.of(t));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private WorkflowApprovalTask pendingTask(Long documentId) {
        WorkflowApprovalTask task = new WorkflowApprovalTask();
        task.setId(TASK_ID);
        task.setInstanceId(66L);
        task.setStatus("PENDING");
        task.setDocumentId(documentId);
        return task;
    }

    @Test
    void document_approval_task_expiry_publishes_event_with_all_fields() {
        when(taskMapper.selectExpiredPending(anyLong(), any(LocalDateTime.class)))
                .thenReturn(List.of(pendingTask(DOC_ID)));

        job.reconcile();

        ArgumentCaptor<ApprovalExpiredEvent> captor = ArgumentCaptor.forClass(ApprovalExpiredEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        ApprovalExpiredEvent e = captor.getValue();
        assertEquals(DOC_ID, e.getDocumentId());
        assertEquals(TENANT, e.getTenantId());
        assertEquals(TASK_ID, e.getApprovalTaskId());
        // schema 必须来自 Tenant.getSchemaName()：监听器据此恢复上下文，不能靠发布线程 ThreadLocal
        assertEquals(SCHEMA, e.getSchema());
    }

    /** 通用流程审批单没有 documentId，发事件会让监听器拿 null 去改发布态 */
    @Test
    void non_document_task_expiry_publishes_no_event() {
        when(taskMapper.selectExpiredPending(anyLong(), any(LocalDateTime.class)))
                .thenReturn(List.of(pendingTask(null)));

        job.reconcile();

        verify(eventPublisher, never()).publishEvent(any());
    }

    /** 超时阈值可配置：注入 1 小时后，阈值应为 now-1h 而非默认 now-24h */
    @Test
    void timeout_hours_is_configurable() {
        job.setTimeoutHours(1L);
        when(taskMapper.selectExpiredPending(anyLong(), any(LocalDateTime.class)))
                .thenReturn(List.of());

        job.reconcile();

        ArgumentCaptor<LocalDateTime> captor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(taskMapper).selectExpiredPending(anyLong(), captor.capture());
        // 阈值应落在 now-1h 附近（允许 1 分钟执行误差），绝不能是默认 24h
        LocalDateTime threshold = captor.getValue();
        assertEquals(true, threshold.isAfter(LocalDateTime.now().minusHours(2)),
                "阈值未按配置生效: " + threshold);
        assertEquals(true, threshold.isBefore(LocalDateTime.now().minusMinutes(50)),
                "阈值未按配置生效: " + threshold);
    }

    /** 单个租户异常不得中断整轮对账：第二个租户仍要被处理 */
    @Test
    void tenant_failure_does_not_abort_other_tenants() {
        Tenant bad = new Tenant();
        bad.setId(9L);
        bad.setSchemaName("tenant_9");
        Tenant ok = new Tenant();
        ok.setId(TENANT);
        ok.setSchemaName(SCHEMA);
        when(tenantService.getAllTenants()).thenReturn(List.of(bad, ok));
        when(taskMapper.selectExpiredPending(anyLong(), any(LocalDateTime.class)))
                .thenThrow(new RuntimeException("schema 不存在"))
                .thenReturn(List.of(pendingTask(DOC_ID)));

        job.reconcile();

        verify(eventPublisher).publishEvent(any(ApprovalExpiredEvent.class));
    }
}
