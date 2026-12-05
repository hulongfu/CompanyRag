package com.company.rag.web.controller;

import com.company.rag.common.model.R;
import com.company.rag.web.service.ApproverGroupService;
import com.company.rag.workflow.domain.model.ApproverGroup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * ApproverGroupController 单元测试（Mockito standalone，不拉 Spring 上下文）。
 *
 * <p>只测 Controller 自己该负责的：租户头 fail-fast、R&lt;T&gt; 包装、userIds 的 Integer→Long 归一。
 * 业务规则（同名 409、B 类硬拦、跨租户用户）全在 service，本类不重复测。</p>
 */
class ApproverGroupControllerTest {

    private static final Long TENANT_ID = 7L;

    private ApproverGroupService service;
    private ApproverGroupController controller;

    @BeforeEach
    void setUp() {
        service = mock(ApproverGroupService.class);
        controller = new ApproverGroupController(service);
    }

    @Test
    void missingTenantHeader_rejectedBeforeTouchingService() {
        assertThrows(IllegalArgumentException.class, () -> controller.list(null));
        verifyNoInteractions(service);
    }

    @Test
    void list_passesThroughAndWrapsInR() {
        ApproverGroup a = new ApproverGroup();
        a.setId(1L);
        a.setName("财务组");
        ApproverGroup b = new ApproverGroup();
        b.setId(2L);
        b.setName("法务组");
        when(service.list()).thenReturn(List.of(a, b));

        R<List<ApproverGroup>> result = controller.list(TENANT_ID);

        assertEquals(200, result.getCode());
        assertEquals(2, result.getData().size());
        verify(service).list();
    }

    @Test
    void setMembers_normalizesIntegerUserIdsToLong() {
        controller.setMembers(TENANT_ID, 7L, Map.of("userIds", List.of(10, 11)));

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<Long>> captor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(service).setMembers(eq(7L), captor.capture());
        assertEquals(List.of(10L, 11L), captor.getValue());
        assertTrue(captor.getValue().get(0) instanceof Long);
    }

    @Test
    void delete_returnsOutcomeFromService() {
        ApproverGroupService.DeleteOutcome outcome =
                new ApproverGroupService.DeleteOutcome(true, List.of("graphId=wf-x/name=X"), List.of());
        when(service.delete(7L)).thenReturn(outcome);

        R<ApproverGroupService.DeleteOutcome> result = controller.delete(TENANT_ID, 7L);

        assertEquals(outcome, result.getData());
        assertEquals(List.of("graphId=wf-x/name=X"), result.getData().referencingDefinitions());
    }

    @Test
    void create_nullBodyRejectedByServiceNotController() {
        // body 缺失时 controller 只负责把 null 传下去，判空语义归 service（回 400 文案）
        controller.create(TENANT_ID, null);
        verify(service).create(any());
    }
}