package com.company.rag.web.controller;

import com.company.rag.common.exception.BizException;
import com.company.rag.common.model.R;
import com.company.rag.workflow.dsl.imports.CanvasGraphImporter;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.service.WorkflowDefinitionService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工作流定义 CRUD + 启停（租户管理面，不碰执行链路）。
 *
 * <p>租户 ID 仅取请求头 {@code X-Tenant-Id}（铁律，同 ToolApprovalController）：WebMvcConfig 注册的
 * TenantInterceptor 已对 {@code /**} 统一注入 TenantContext 并在 afterCompletion 清理，因此这里只
 * fail-fast 校验请求头是否存在，不再手动 set/clear —— 两套通道并存正是历史上「双通道不一致」的成因。</p>
 *
 * <p>路径统一用 graphId（对外稳定标识）而非自增 id；graphId 不可变，service 层已强制。
 * BizException 由 GlobalExceptionHandler 统一转 R.fail，Controller 不自行 catch。</p>
 *
 * <p>鉴权分层：写端点（create/update/toggle/delete）为 hasRole('ADMIN') —— 定义编辑是管理动作，
 * 含外部画布 JSON 粘贴导入；读端点（list/detail）保持 isAuthenticated() —— approval-center.html
 * 用 list 给普通审批人展示流程名称。但读端点按角色裁剪返回体：只有 ADMIN 拿到完整实体
 * （含 specJson/inputSchema，定义页编辑要用），普通登录用户只拿到 graphId/name/description/status，
 * 否则任何登录账号都能读到本租户全部 DSL 与工具入参 Schema。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/workflow/definitions")
@RequiredArgsConstructor
public class WorkflowDefinitionController {

    /**
     * 粘贴框没有浏览器端长度约束，服务端必须 fail-fast：超限直接 400。
     *
     * <p>边界要说清：{@code @RequestBody Map} 的绑定先于方法体执行，这个检查挡的是
     * 转换器构造 GraphSpec 的开销，<b>不</b>限制请求体本身的解析内存；
     * 后者要靠容器/网关的 body 大小限制（application.yml 的 multipart 上限只管 multipart，
     * 对普通 JSON body 无效）。</p>
     */
    private static final int MAX_CANVAS_JSON_CHARS = 1_048_576;

    private final WorkflowDefinitionService definitionService;

    /**
     * 外部画布 JSON → specJson 预览转换（纯函数，不落库）。
     *
     * <p>管理员在外部工程画好图后，把导出的 CanvasGraph JSON 传进来，拿到 specJson 与 warnings。
     * warnings 里的 approverGroup 占位必须人工填本租户分组 id 后才能保存
     * （保存期先撞 GraphSpecValidator 规则 3 的空占位拒绝，再由 validateApproverGroupsExist
     * 校验 id 存在性）。本端点自身不写任何数据。</p>
     */
    @PostMapping("/import-canvas")
    @PreAuthorize("hasRole('ADMIN')")
    public R<Map<String, Object>> importCanvas(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @RequestBody Map<String, Object> body) {
        requireTenantHeader(headerTenantId);
        Object raw = body == null ? null : body.get("canvasJson");
        if (!(raw instanceof String canvasJson)) {
            throw new IllegalArgumentException("请求体缺少字符串字段 canvasJson");
        }
        if (canvasJson.length() > MAX_CANVAS_JSON_CHARS) {
            throw new IllegalArgumentException("画布 JSON 超过 " + MAX_CANVAS_JSON_CHARS
                    + " 字符上限（当前 " + canvasJson.length() + "），请精简节点或分批导入");
        }
        CanvasGraphImporter.Result result = CanvasGraphImporter.convert(canvasJson);
        return R.ok(Map.of(
                "specJson", result.specJson(),
                "warnings", result.warnings(),
                "suggestedInputSchema", result.suggestedInputSchema()));
    }

    /** 新建定义：DTO 原样透传（tenantId 由 service 从 TenantContext 落列，Controller 不代填） */
    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    public R<WorkflowDefinition> create(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @RequestBody WorkflowDefinition dto) {
        requireTenantHeader(headerTenantId);
        return R.ok(definitionService.create(dto));
    }

    /** 分页列表：page/size 直接透传，size 上限与越界归一由 service 负责 */
    @GetMapping
    @PreAuthorize("isAuthenticated()")
    public R<Map<String, Object>> list(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        requireTenantHeader(headerTenantId);
        Map<String, Object> data = definitionService.list(page, size);
        if (isAdmin() || data == null) {
            return R.ok(data);
        }
        // 普通审批人只需流程名；records 逐条裁剪，total/size/current 等分页元信息原样保留
        Map<String, Object> safe = new LinkedHashMap<>(data);
        if (data.get("records") instanceof List<?> records) {
            safe.put("records", records.stream()
                    .map(r -> r instanceof WorkflowDefinition d ? publicView(d) : r)
                    .toList());
        }
        return R.ok(safe);
    }

    /** 详情（按 graphId）：非管理员只返回展示所需字段，不暴露 DSL 与工具入参 Schema。 */
    @GetMapping("/{graphId}")
    @PreAuthorize("isAuthenticated()")
    public R<WorkflowDefinition> detail(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @PathVariable String graphId) {
        requireTenantHeader(headerTenantId);
        WorkflowDefinition found = requireByGraphId(graphId);
        return R.ok(isAdmin() ? found : publicView(found));
    }

    /** 更新：以路径 graphId 定位，body 内 graphId/id 一律忽略（graphId 不可变，语义在 service 内二次保证） */
    @PutMapping("/{graphId}")
    @PreAuthorize("hasRole('ADMIN')")
    public R<WorkflowDefinition> update(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @PathVariable String graphId,
            @RequestBody WorkflowDefinition dto) {
        requireTenantHeader(headerTenantId);
        WorkflowDefinition existing = requireByGraphId(graphId);
        return R.ok(definitionService.update(existing.getId(), dto));
    }

    /** 启停翻转（DISABLED 即对 LLM 隐藏，可回退，不删数据） */
    @PostMapping("/{graphId}/toggle")
    @PreAuthorize("hasRole('ADMIN')")
    public R<WorkflowDefinition> toggle(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @PathVariable String graphId) {
        requireTenantHeader(headerTenantId);
        WorkflowDefinition existing = requireByGraphId(graphId);
        return R.ok(definitionService.toggle(existing.getId()));
    }

    /** 删除 */
    @DeleteMapping("/{graphId}")
    @PreAuthorize("hasRole('ADMIN')")
    public R<Void> delete(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @PathVariable String graphId) {
        requireTenantHeader(headerTenantId);
        WorkflowDefinition existing = requireByGraphId(graphId);
        definitionService.delete(existing.getId());
        return R.ok();
    }

    /**
     * 先解析 graphId 再写：service 的写入口只认主键 id（乐观锁/审计/RLS 都按行主键生效），
     * graphId 在这里只承担「对外标识 → 行主键」的解析职责。
     * 真正的归属校验不在此处：跨租户 graphId 经 RLS + service 的 requireTenantId 根本查不出来，
     * 因此解析不到即等价于「本租户无此定义」，统一 404，不泄露其他租户的存在性。
     */
    private WorkflowDefinition requireByGraphId(String graphId) {
        WorkflowDefinition existing = definitionService.getByGraphId(graphId);
        if (existing == null) {
            throw new BizException(404, "工作流定义不存在: " + graphId);
        }
        return existing;
    }

    /** 读端点裁剪后的字段集：审批中心展示流程名足够，不含 specJson/inputSchema/主键/租户 id。 */
    private static WorkflowDefinition publicView(WorkflowDefinition entity) {
        WorkflowDefinition view = new WorkflowDefinition();
        view.setGraphId(entity.getGraphId());
        view.setName(entity.getName());
        view.setDescription(entity.getDescription());
        view.setStatus(entity.getStatus());
        return view;
    }

    /**
     * 直接从 SecurityContext 判断角色，不注入 Authentication 参数：
     * 这样 controller 单测可用 standalone Mockito 覆盖两种角色，也避免改变现有方法签名。
     * 无认证上下文（如内部直调）按非管理员处理，属 fail-closed。
     */
    private static boolean isAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth.getAuthorities() == null) {
            return false;
        }
        return auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch("ROLE_ADMIN"::equals);
    }

    /** 租户头 fail-fast（同 ToolApprovalController）：缺头直接拒绝，不给 service 造无租户写入的机会 */
    private static void requireTenantHeader(Long headerTenantId) {
        if (headerTenantId == null) {
            throw new IllegalArgumentException("租户 ID 不能为空，请确认请求头 X-Tenant-Id 已设置");
        }
    }
}
