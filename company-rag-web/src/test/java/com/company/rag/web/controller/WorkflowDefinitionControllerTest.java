package com.company.rag.web.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.company.rag.common.exception.BizException;
import com.company.rag.common.model.R;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.service.WorkflowDefinitionService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * WorkflowDefinitionController 单元测试（Mockito standalone，不拉 Spring 上下文）。
 *
 * <p>只测 Controller 自己该负责的三件事：租户头 fail-fast、graphId→id 的解析路径、DTO/分页参数透传无损。
 * 业务校验（graphId 撞内置名、DSL 合法性、租户归属）全在 service，本类不重复测。</p>
 */
class WorkflowDefinitionControllerTest {

    private static final Long TENANT_ID = 7L;

    private WorkflowDefinitionService service;
    private WorkflowDefinitionController controller;

    @BeforeEach
    void setUp() {
        service = mock(WorkflowDefinitionService.class);
        controller = new WorkflowDefinitionController(service);
    }

    private static WorkflowDefinition def(Long id, String graphId) {
        WorkflowDefinition d = new WorkflowDefinition();
        d.setId(id);
        d.setTenantId(TENANT_ID);
        d.setGraphId(graphId);
        d.setName("名称-" + graphId);
        d.setDescription("描述");
        d.setInputSchema("{\"type\":\"object\"}");
        d.setSpecJson("{\"nodes\":[]}");
        d.setStatus("ENABLED");
        return d;
    }

    @Test
    void create_passesDtoThroughAndReturnsSameEntity() {
        WorkflowDefinition dto = def(null, "wf-new");
        WorkflowDefinition saved = def(1L, "wf-new");
        when(service.create(same(dto))).thenReturn(saved);

        R<WorkflowDefinition> r = controller.create(TENANT_ID, dto);

        // 透传无损：Controller 不得复制/改写字段（tenantId 由 service 从 TenantContext 落列）
        verify(service).create(same(dto));
        assertEquals(200, r.getCode());
        assertSame(saved, r.getData());
    }

    @Test
    void create_failsFastWithoutTenantHeader() {
        assertThrows(IllegalArgumentException.class, () -> controller.create(null, def(null, "wf-new")));

        verifyNoInteractions(service);
    }

    @Test
    void list_passesPagingThroughAndReturnsServiceMap() {
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("records", List.of(def(1L, "wf-a")));
        page.put("total", 1L);
        page.put("size", 20);
        page.put("current", 2);
        when(service.list(2, 20)).thenReturn(page);

        R<Map<String, Object>> r = controller.list(TENANT_ID, 2, 20);

        verify(service).list(2, 20);
        assertSame(page, r.getData());
    }

    @Test
    void list_failsFastWithoutTenantHeader() {
        assertThrows(IllegalArgumentException.class, () -> controller.list(null, 1, 10));

        verifyNoInteractions(service);
    }

    @Test
    void detail_returnsEntity_whenGraphIdExists() {
        WorkflowDefinition found = def(7L, "wf-x");
        when(service.getByGraphId("wf-x")).thenReturn(found);

        R<WorkflowDefinition> r = controller.detail(TENANT_ID, "wf-x");

        assertEquals(200, r.getCode());
        assertSame(found, r.getData());
    }

    @Test
    void detail_throws404_whenGraphIdMissing() {
        when(service.getByGraphId("wf-missing")).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> controller.detail(TENANT_ID, "wf-missing"));

        assertEquals(404, ex.getCode());
    }

    @Test
    void update_writesWithIdResolvedFromPathGraphId_notFromBody() {
        WorkflowDefinition found = def(7L, "wf-x");
        when(service.getByGraphId("wf-x")).thenReturn(found);
        // body 里塞别人的 id 与另一个 graphId：验证写入口只认「路径 graphId 解析出的 id」
        WorkflowDefinition dto = def(999L, "wf-hijack");
        when(service.update(eq(7L), same(dto))).thenReturn(found);

        R<WorkflowDefinition> r = controller.update(TENANT_ID, "wf-x", dto);

        verify(service).update(eq(7L), same(dto));
        assertSame(found, r.getData());
    }

    @Test
    void update_throws404_whenGraphIdMissing() {
        when(service.getByGraphId("wf-missing")).thenReturn(null);

        BizException ex = assertThrows(BizException.class,
                () -> controller.update(TENANT_ID, "wf-missing", def(null, "wf-missing")));

        assertEquals(404, ex.getCode());
        verify(service, never()).update(any(), any());
    }

    @Test
    void toggle_writesWithIdResolvedFromPathGraphId() {
        WorkflowDefinition found = def(7L, "wf-x");
        when(service.getByGraphId("wf-x")).thenReturn(found);
        when(service.toggle(7L)).thenReturn(found);

        R<WorkflowDefinition> r = controller.toggle(TENANT_ID, "wf-x");

        verify(service).toggle(7L);
        assertSame(found, r.getData());
    }

    @Test
    void delete_writesWithIdResolvedFromPathGraphIdAndReturnsOk() {
        WorkflowDefinition found = def(7L, "wf-x");
        when(service.getByGraphId("wf-x")).thenReturn(found);

        R<Void> r = controller.delete(TENANT_ID, "wf-x");

        verify(service).delete(7L);
        assertEquals(200, r.getCode());
    }

    @Test
    void graphIdEndpoints_allFailFastWithoutTenantHeader() {
        assertThrows(IllegalArgumentException.class, () -> controller.detail(null, "wf-x"));
        assertThrows(IllegalArgumentException.class, () -> controller.update(null, "wf-x", def(null, "wf-x")));
        assertThrows(IllegalArgumentException.class, () -> controller.toggle(null, "wf-x"));
        assertThrows(IllegalArgumentException.class, () -> controller.delete(null, "wf-x"));

        verifyNoInteractions(service);
    }
}
