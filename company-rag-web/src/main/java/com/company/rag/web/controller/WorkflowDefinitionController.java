package com.company.rag.web.controller;

import com.company.rag.common.exception.BizException;
import com.company.rag.common.model.R;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.service.WorkflowDefinitionService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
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
 */
@Slf4j
@RestController
@RequestMapping("/api/workflow/definitions")
@RequiredArgsConstructor
public class WorkflowDefinitionController {

    private final WorkflowDefinitionService definitionService;

    /** 新建定义：DTO 原样透传（tenantId 由 service 从 TenantContext 落列，Controller 不代填） */
    @PostMapping
    @PreAuthorize("isAuthenticated()")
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
        return R.ok(definitionService.list(page, size));
    }

    /** 详情（按 graphId） */
    @GetMapping("/{graphId}")
    @PreAuthorize("isAuthenticated()")
    public R<WorkflowDefinition> detail(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @PathVariable String graphId) {
        requireTenantHeader(headerTenantId);
        return R.ok(requireByGraphId(graphId));
    }

    /** 更新：以路径 graphId 定位，body 内 graphId/id 一律忽略（graphId 不可变，语义在 service 内二次保证） */
    @PutMapping("/{graphId}")
    @PreAuthorize("isAuthenticated()")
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
    @PreAuthorize("isAuthenticated()")
    public R<WorkflowDefinition> toggle(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @PathVariable String graphId) {
        requireTenantHeader(headerTenantId);
        WorkflowDefinition existing = requireByGraphId(graphId);
        return R.ok(definitionService.toggle(existing.getId()));
    }

    /** 删除 */
    @DeleteMapping("/{graphId}")
    @PreAuthorize("isAuthenticated()")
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

    /** 租户头 fail-fast（同 ToolApprovalController）：缺头直接拒绝，不给 service 造无租户写入的机会 */
    private static void requireTenantHeader(Long headerTenantId) {
        if (headerTenantId == null) {
            throw new IllegalArgumentException("租户 ID 不能为空，请确认请求头 X-Tenant-Id 已设置");
        }
    }
}
