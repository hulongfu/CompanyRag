package com.company.rag.web.controller;

import com.company.rag.common.model.R;
import com.company.rag.web.service.ApproverGroupService;
import com.company.rag.workflow.domain.model.ApproverGroup;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 审批分组管理接口（spec §5）。统一 R&lt;T&gt;（铁律 R4）。
 *
 * <p>鉴权 hasRole('ADMIN')：分组是管理动作，与 UserController 的 create/update/delete 同档。
 * 待办的读接口不在此收紧（沿用 /api/approvals 类级 hasAnyRole('ADMIN','USER')，收紧在 SQL 过滤里做）。</p>
 */
@RestController
@PreAuthorize("hasRole('ADMIN')")
@RequestMapping("/api/approver-groups")
public class ApproverGroupController {

    private final ApproverGroupService service;

    public ApproverGroupController(ApproverGroupService service) {
        this.service = service;
    }

    /** 租户只取自 X-Tenant-Id（缺失 fail-fast），不接受入参 tenantId，避免越权。 */
    @GetMapping
    public R<List<ApproverGroup>> list(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId) {
        requireTenantHeader(headerTenantId);
        return R.ok(service.list());
    }

    @PostMapping
    public R<ApproverGroup> create(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @RequestBody(required = false) Map<String, Object> body) {
        requireTenantHeader(headerTenantId);
        Object name = body == null ? null : body.get("name");
        return R.ok(service.create(name == null ? null : String.valueOf(name)));
    }

    @PutMapping("/{id}")
    public R<ApproverGroup> rename(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        requireTenantHeader(headerTenantId);
        Object name = body == null ? null : body.get("name");
        return R.ok(service.rename(id, name == null ? null : String.valueOf(name)));
    }

    @DeleteMapping("/{id}")
    public R<ApproverGroupService.DeleteOutcome> delete(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @PathVariable Long id) {
        requireTenantHeader(headerTenantId);
        return R.ok(service.delete(id));
    }

    /** A 类引用预查：前端删除二次确认前展示「哪些定义引用了它」。 */
    @GetMapping("/{id}/referencing-definitions")
    public R<List<String>> referencingDefinitions(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @PathVariable Long id) {
        requireTenantHeader(headerTenantId);
        return R.ok(service.referencingDefinitions(id));
    }

    @GetMapping("/{id}/members")
    public R<List<Map<String, Object>>> members(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @PathVariable Long id) {
        requireTenantHeader(headerTenantId);
        return R.ok(service.members(id));
    }

    @PutMapping("/{id}/members")
    public R<Void> setMembers(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        requireTenantHeader(headerTenantId);
        service.setMembers(id, userIdsOf(body));
        return R.ok();
    }

    /** 本租户可选用户（已排除 viewer，spec P3）。路径含 candidate-users，必须早于 /{id} 匹配。 */
    @GetMapping("/candidate-users")
    public R<List<Map<String, Object>>> candidateUsers(
            @RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId) {
        requireTenantHeader(headerTenantId);
        return R.ok(service.candidateUsers());
    }

    /** JSON 数组里的数字会被 Jackson 给成 Integer，必须逐个转 Long，否则 List&lt;Long&gt; 强转会炸。 */
    private static List<Long> userIdsOf(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("userIds");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        return list.stream().map(v -> v instanceof Number n ? n.longValue()
                : Long.parseLong(String.valueOf(v).trim())).toList();
    }

    private static void requireTenantHeader(Long headerTenantId) {
        if (headerTenantId == null) {
            throw new IllegalArgumentException("租户 ID 不能为空，请确认请求头 X-Tenant-Id 已设置");
        }
    }
}