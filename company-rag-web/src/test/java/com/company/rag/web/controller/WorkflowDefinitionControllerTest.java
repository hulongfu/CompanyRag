package com.company.rag.web.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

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
        // 现有用例沿用历史上的 admin 视角（透传/同一实体断言）；非 admin 裁剪另设专门用例
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "admin", "n/a", List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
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

    // ===== 鉴权口径守卫（反射锁注解，不拉 Spring 上下文）=====
    // 背景：定义页是外部画布 JSON 的写入口，只允许管理员编辑；但 approval-center.html
    // 用 list 给普通审批人展示流程名，读端点若一起收紧会让普通用户看到 graphId 而非名称。
    // 写=ADMIN、读=isAuthenticated 的分野必须锁死，防止日后「统一改成 ADMIN」误伤审批中心。

    private static String preAuthorize(String methodName, Class<?> declaring) {
        return java.util.Arrays.stream(declaring.getDeclaredMethods())
                .filter(m -> m.getName().equals(methodName))
                .map(m -> m.getAnnotation(org.springframework.security.access.prepost.PreAuthorize.class))
                .filter(a -> a != null)
                .map(org.springframework.security.access.prepost.PreAuthorize::value)
                .findFirst()
                .orElse(null);
    }

    @Test
    void writeEndpoints_areAdminOnly() {
        for (String name : new String[]{"create", "update", "toggle", "delete", "importCanvas"}) {
            assertEquals("hasRole('ADMIN')", preAuthorize(name, WorkflowDefinitionController.class),
                    "写端点 " + name + " 必须是管理员专属");
        }
    }

    @Test
    void importCanvas_convertsAndReturnsWarningsWithoutWriting() {
        String canvasJson = "{\"workflowId\":\"w\",\"name\":\"W\",\"version\":1,\"nodes\":["
                + "{\"id\":\"s\",\"type\":\"start\",\"position\":{\"x\":0,\"y\":0},\"data\":{\"label\":\"S\"}},"
                + "{\"id\":\"h\",\"type\":\"human\",\"position\":{\"x\":1,\"y\":0},\"data\":{\"label\":\"H\",\"mode\":\"approval\",\"approvalRoles\":[\"finance\"]}},"
                + "{\"id\":\"e\",\"type\":\"end\",\"position\":{\"x\":2,\"y\":0},\"data\":{\"label\":\"E\"}}],"
                + "\"edges\":["
                + "{\"id\":\"e1\",\"source\":\"s\",\"target\":\"h\",\"sourceHandle\":\"normal\"},"
                + "{\"id\":\"e2\",\"source\":\"h\",\"target\":\"e\",\"sourceHandle\":\"normal\"}]}";

        R<Map<String, Object>> r = controller.importCanvas(TENANT_ID, Map.of("canvasJson", canvasJson));

        assertEquals(200, r.getCode());
        assertTrue(r.getData().get("specJson") instanceof String specJson && specJson.contains("\"interrupt\""));
        assertTrue(r.getData().get("warnings") instanceof java.util.List<?> warnings && !warnings.isEmpty());
        assertTrue(r.getData().get("suggestedInputSchema") instanceof String schema
                && schema.contains("\"properties\""), "必须返回建议 inputSchema 供表单带入");
        verifyNoInteractions(service); // 纯转换端点不落库
    }

    @Test
    void importCanvas_failsFastWithoutCanvasJson() {
        assertThrows(IllegalArgumentException.class, () -> controller.importCanvas(TENANT_ID, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> controller.importCanvas(null, Map.of("canvasJson", "{}")));
        verifyNoInteractions(service);
    }

    @Test
    void importCanvas_rejectsOversizedJsonBeforeParsing() {
        // R8 只管 multipart 上传；粘贴框走普通 JSON body，必须在 Controller 自行 fail-fast
        String oversized = "x".repeat(1_048_577);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> controller.importCanvas(TENANT_ID, Map.of("canvasJson", oversized)));
        assertTrue(ex.getMessage().contains("字符上限"), ex.getMessage());
        verifyNoInteractions(service);
    }

    @Test
    void readEndpoints_hideDslFromNonAdminButKeepNames() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "user", "n/a", List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("records", List.of(def(1L, "wf-a")));
        page.put("total", 1L);
        page.put("size", 20);
        when(service.list(1, 20)).thenReturn(page);

        R<Map<String, Object>> r = controller.list(TENANT_ID, 1, 20);

        Object records = r.getData().get("records");
        assertTrue(records instanceof List<?> list && list.size() == 1);
        WorkflowDefinition view = (WorkflowDefinition) ((List<?>) records).get(0);
        assertEquals("wf-a", view.getGraphId(), "审批中心展示流程名依赖 graphId/name");
        assertEquals("名称-wf-a", view.getName());
        assertNull(view.getSpecJson(), "DSL 不得暴露给普通登录用户");
        assertNull(view.getInputSchema(), "工具入参 Schema 不得暴露给普通登录用户");
        assertNull(view.getId());
        assertNull(view.getTenantId());
        assertEquals(1L, r.getData().get("total"), "分页元信息保持不变");

        when(service.getByGraphId("wf-a")).thenReturn(def(1L, "wf-a"));
        R<WorkflowDefinition> detail = controller.detail(TENANT_ID, "wf-a");
        assertEquals("名称-wf-a", detail.getData().getName());
        assertNull(detail.getData().getSpecJson());
        verify(service).getByGraphId("wf-a");
    }

    @Test
    void readEndpoints_stayAuthenticatedForApprovalCenter() {
        for (String name : new String[]{"list", "detail"}) {
            assertEquals("isAuthenticated()", preAuthorize(name, WorkflowDefinitionController.class),
                    "读端点 " + name + " 必须保持登录可读（审批中心展示流程名依赖 list）");
        }
    }

    @Test
    void definitionPage_hasNoMethodLevelAdminGuard() {
        // 页面路由若声明 @PreAuthorize，连管理员自己点入口都会 403：
        // JWT 只从 Authorization header 提取（JwtAuthenticationFilter.extractToken），
        // 而 index.html 的 goWorkflowDefinitions() 用 window.location.href 顶级导航，带不出 header。
        // 门禁改由 workflow-definitions.html 的 role 检查 + 本类锁住的写端点 ADMIN 校验承担。
        assertNull(preAuthorize("workflowDefinitions", PageController.class),
                "页面路由不得声明 @PreAuthorize：顶级导航无 Authorization header，admin 也会被拒 403");
    }
}
