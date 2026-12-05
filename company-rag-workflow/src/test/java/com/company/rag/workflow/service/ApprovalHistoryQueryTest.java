package com.company.rag.workflow.service;

import com.company.rag.tenant.context.TenantContext;
import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.domain.repository.ApproverGroupMemberMapper;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.domain.repository.WorkflowInstanceMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Task 14 审批历史查询（§5.4，修 S4'）。
 *
 * <p>守三件事：分页参数钳制（防 size=0 / 超大 OFFSET 拖库）、total=0 短路不发列表查询、
 * tenantId 只取上下文不接受入参（防越权读他租户审批记录）。</p>
 */
class ApprovalHistoryQueryTest {

    private static final long TENANT = 7L;

    private WorkflowApprovalTaskMapper mapper;
    private WorkflowApprovalService svc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
        TenantContext.setSchema("tenant_7");
        mapper = mock(WorkflowApprovalTaskMapper.class);
        svc = new WorkflowApprovalService(mapper,
                mock(WorkflowInstanceMapper.class), mock(WorkflowDefinitionMapper.class),
                mock(ApplicationEventPublisher.class), mock(ApproverGroupMemberMapper.class));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private WorkflowApprovalTask task(long id) {
        WorkflowApprovalTask t = new WorkflowApprovalTask();
        t.setId(id);
        t.setTenantId(TENANT);
        t.setStatus("APPROVED");
        return t;
    }

    // ---- 正常 ----

    @Test
    void returns_items_with_total_and_normalized_page() {
        when(mapper.countHistory(TENANT, "APPROVED", 5L)).thenReturn(3L);
        when(mapper.selectHistoryPage(eq(TENANT), eq("APPROVED"), eq(5L), anyInt(), anyInt()))
                .thenReturn(List.of(task(1L), task(2L)));

        WorkflowApprovalService.PageResult r = svc.listHistory("APPROVED", 5L, 2, 2);

        assertEquals(3L, r.total());
        assertEquals(2, r.page());
        assertEquals(2, r.size());
        assertEquals(2, r.items().size());
        // 第 2 页、size=2 → OFFSET 2
        verify(mapper).selectHistoryPage(TENANT, "APPROVED", 5L, 2, 2);
    }

    @Test
    void optional_filters_are_passed_through_as_null() {
        when(mapper.countHistory(TENANT, null, null)).thenReturn(1L);
        when(mapper.selectHistoryPage(eq(TENANT), isNull(), isNull(), anyInt(), anyInt()))
                .thenReturn(List.of(task(1L)));

        WorkflowApprovalService.PageResult r = svc.listHistory(null, null, 1, 20);

        assertEquals(1, r.items().size());
        verify(mapper).selectHistoryPage(TENANT, null, null, 20, 0);
    }

    // ---- 边界：分页钳制 ----

    @Test
    void size_zero_is_clamped_to_one() {
        when(mapper.countHistory(TENANT, null, null)).thenReturn(5L);
        svc.listHistory(null, null, 1, 0);
        verify(mapper).selectHistoryPage(TENANT, null, null, 1, 0);
    }

    @Test
    void oversized_size_is_clamped_to_one_hundred() {
        when(mapper.countHistory(TENANT, null, null)).thenReturn(99_999L);
        WorkflowApprovalService.PageResult r = svc.listHistory(null, null, 3, 9999);
        verify(mapper).selectHistoryPage(TENANT, null, null, 100, 200);
        assertEquals(100, r.size());
        assertEquals(3, r.page());
    }

    @Test
    void page_below_one_is_clamped_to_one() {
        when(mapper.countHistory(TENANT, null, null)).thenReturn(5L);
        WorkflowApprovalService.PageResult r = svc.listHistory(null, null, 0, 10);
        verify(mapper).selectHistoryPage(TENANT, null, null, 10, 0);
        assertEquals(1, r.page());
    }

    /** 边界：total=0 直接返回空列表，不再打一次必然为空的列表查询 */
    @Test
    void zero_total_short_circuits_list_query() {
        when(mapper.countHistory(TENANT, "REJECTED", 9L)).thenReturn(0L);

        WorkflowApprovalService.PageResult r = svc.listHistory("REJECTED", 9L, 1, 20);

        assertEquals(0L, r.total());
        assertTrue(r.items().isEmpty());
        verify(mapper, never()).selectHistoryPage(any(), any(), any(), anyInt(), anyInt());
    }

    // ---- 异常：租户收敛 ----

    @Test
    void missing_tenant_context_fails_fast() {
        TenantContext.clear();
        assertThrows(IllegalStateException.class, () -> svc.listHistory(null, null, 1, 20));
        verify(mapper, never()).countHistory(any(), any(), any());
    }

    /** 租户条件只能来自上下文：不接受任何外部 tenantId，SQL 侧第一条件即当前租户 */
    @Test
    void history_query_is_scoped_to_context_tenant() {
        when(mapper.countHistory(TENANT, null, null)).thenReturn(2L);
        svc.listHistory(null, null, 1, 10);
        verify(mapper).countHistory(eq(TENANT), isNull(), isNull());
        verify(mapper).selectHistoryPage(eq(TENANT), isNull(), isNull(), eq(10), eq(0));
    }
}
