package com.company.rag.web.service;

import com.company.rag.common.exception.BizException;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.mapper.UserMapper;
import com.company.rag.tenant.mapper.UserTenantRelMapper;
import com.company.rag.tenant.model.User;
import com.company.rag.workflow.domain.model.ApproverGroup;
import com.company.rag.workflow.domain.model.ApproverGroupMember;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.domain.repository.ApproverGroupMapper;
import com.company.rag.workflow.domain.repository.ApproverGroupMemberMapper;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.dsl.DslConfigKeys;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 审批分组管理（spec §5）。放 web 模块的理由：需同时读 public.sys_user（tenant 模块）
 * 与租户 schema 内的分组表（workflow 模块），web → tenant/workflow 方向合法。
 *
 * <p>租户只取自 TenantContext（由 X-Tenant-Id 经拦截器写入），<b>不接受入参 tenantId</b>，
 * 与 WorkflowDefinitionService 同口径，避免越权。</p>
 */
@Service
public class ApproverGroupService {

    private static final Logger log = LoggerFactory.getLogger(ApproverGroupService.class);

    /** viewer 进不了审批接口（类级 hasAnyRole('ADMIN','USER')），入组无效，故候选人直接排除（spec P3） */
    private static final String ROLE_VIEWER = "viewer";

    /** 组名长度上限，与 DDL 的 VARCHAR(64) 对齐（超长直接落库会报 22001） */
    private static final int MAX_NAME_LENGTH = 64;

    private final ApproverGroupMapper groupMapper;
    private final ApproverGroupMemberMapper memberMapper;
    private final WorkflowDefinitionMapper definitionMapper;
    private final WorkflowApprovalTaskMapper taskMapper;
    private final UserMapper userMapper;
    private final UserTenantRelMapper userTenantRelMapper;
    private final ObjectMapper objectMapper;

    public ApproverGroupService(ApproverGroupMapper groupMapper,
                                ApproverGroupMemberMapper memberMapper,
                                WorkflowDefinitionMapper definitionMapper,
                                WorkflowApprovalTaskMapper taskMapper,
                                UserMapper userMapper,
                                UserTenantRelMapper userTenantRelMapper,
                                ObjectMapper objectMapper) {
        this.groupMapper = groupMapper;
        this.memberMapper = memberMapper;
        this.definitionMapper = definitionMapper;
        this.taskMapper = taskMapper;
        this.userMapper = userMapper;
        this.userTenantRelMapper = userTenantRelMapper;
        this.objectMapper = objectMapper;
    }

    /** 删组结果：A 类（定义引用，可继续删）与 B 类（PENDING 任务引用，硬拦）分开返回供前端分别展示。 */
    public record DeleteOutcome(boolean deleted, List<String> referencingDefinitions,
                                List<String> blockingPendingTasks) {
    }

    public List<ApproverGroup> list() {
        requireTenantId();
        return groupMapper.selectListWithMemberCount();
    }

    @Transactional
    public ApproverGroup create(String name) {
        Long tenantId = requireTenantId();
        String trimmed = requireName(name);
        if (groupMapper.selectByName(trimmed) != null) {
            // name 上有租户内唯一索引，提前查是为了回可读文案而非裸的约束冲突
            throw new BizException(409, "审批分组名称已存在: " + trimmed);
        }
        ApproverGroup g = new ApproverGroup();
        g.setTenantId(tenantId);
        g.setName(trimmed);
        g.setCreatedAt(LocalDateTime.now());
        g.setUpdatedAt(LocalDateTime.now());
        groupMapper.insert(g);
        return g;
    }

    /** 改名允许：id 不变即不断链（spec §5）。 */
    @Transactional
    public ApproverGroup rename(Long id, String name) {
        requireTenantId();
        ApproverGroup g = requireGroup(id);
        String trimmed = requireName(name);
        ApproverGroup sameName = groupMapper.selectByName(trimmed);
        if (sameName != null && !sameName.getId().equals(id)) {
            throw new BizException(409, "审批分组名称已存在: " + trimmed);
        }
        g.setName(trimmed);
        g.setUpdatedAt(LocalDateTime.now());
        groupMapper.updateById(g);
        return g;
    }

    public List<Map<String, Object>> members(Long id) {
        requireTenantId();
        requireGroup(id);
        return memberMapper.selectMemberViews(id);
    }

    /**
     * 全量覆盖式设置成员。
     *
     * <p><b>移除后组成员不得为空</b>（spec §5 B 类派生规则）：B 类死单的真正成因是组内无任何剩余成员，
     * 只要还剩至少一个成员，任务仍可见可批，被移出者失去权限是正常语义。故只拦「清空」这一档。</p>
     */
    @Transactional
    public void setMembers(Long id, List<Long> userIds) {
        Long tenantId = requireTenantId();
        requireGroup(id);
        Set<Long> target = new LinkedHashSet<>(userIds == null ? List.of() : userIds);
        if (target.isEmpty()) {
            throw new BizException(409, "审批分组至少需保留 1 名成员：清空会让该分组的在途审批单永久无人可批");
        }
        assertUsersBelongToTenant(tenantId, target);
        assertNoViewer(target);

        memberMapper.deleteByGroupId(id);
        for (Long userId : target) {
            ApproverGroupMember m = new ApproverGroupMember();
            m.setTenantId(tenantId);
            m.setGroupId(id);
            m.setUserId(userId);
            m.setCreatedAt(LocalDateTime.now());
            memberMapper.insert(m);
        }
    }

    /**
     * 删组。B 类（PENDING 任务引用）硬拦 409，A 类（定义引用）返回清单允许删。
     *
     * <p>B 类硬拦是当前无改派能力下的最小安全解：级联删成员后这些任务 isMember 恒 false，
     * 原审批人全 403；新建同名组是新 id，救不了指向旧 id 的任务（spec §5）。</p>
     */
    @Transactional
    public DeleteOutcome delete(Long id) {
        requireTenantId();
        requireGroup(id);

        List<String> blocking = taskMapper.selectPendingGroupBlockingTasks(id).stream()
                .map(t -> "taskId=" + t.get("task_id") + "/instanceId=" + t.get("instance_id"))
                .toList();
        if (!blocking.isEmpty()) {
            throw new BizException(409, "该分组存在 " + blocking.size()
                    + " 张在途待办审批（" + String.join("、", blocking)
                    + "），删除会让这些单子永久无人可批。请先由组内成员处理完这些待办。");
        }

        List<String> referencing = referencingDefinitions(id);
        memberMapper.deleteByGroupId(id);
        groupMapper.deleteById(id);
        return new DeleteOutcome(true, referencing, List.of());
    }

    /**
     * A 类反查：本租户哪些工作流定义的 interrupt 节点引用了该分组。
     *
     * <p>限定为轻量 JSON 树遍历（读 nodes[]，过滤 type==interrupt，取 config.approverGroup），
     * <b>不做完整 DSL 编译</b>：避免删组接口背上校验器的失败语义。定义数量为本租户级，全量遍历可接受。</p>
     *
     * <p>解析失败的脏定义<b>保守计入</b>并标注解析异常 —— 无法判定不等于没引用，静默跳过会让
     * 删组把「可能仍被引用」的定义放过去，直接制造 403 卡单。</p>
     */
    public List<String> referencingDefinitions(Long groupId) {
        List<String> hits = new ArrayList<>();
        for (WorkflowDefinition def : definitionMapper.selectAllForTenant()) {
            try {
                JsonNode root = objectMapper.readTree(def.getSpecJson());
                JsonNode nodes = root.path("nodes");
                if (!nodes.isArray()) {
                    continue;
                }
                for (JsonNode node : nodes) {
                    if (DslConfigKeys.TYPE_INTERRUPT.equals(node.path("type").asText())
                            && groupId.equals(node.path("config")
                                    .path(DslConfigKeys.CONFIG_APPROVER_GROUP).asLong(-1L))) {
                        hits.add("graphId=" + def.getGraphId() + "/name=" + def.getName());
                        break;
                    }
                }
            } catch (Exception e) {
                log.warn("[approver-group] spec_json 解析失败，保守计入引用清单 | graphId={} | err={}",
                        def.getGraphId(), e.toString());
                hits.add("graphId=" + def.getGraphId() + "/name=" + def.getName() + "（spec 解析异常，无法判定）");
            }
        }
        return hits;
    }

    /** 本租户可选用户（已排除 viewer，spec P3）。 */
    public List<Map<String, Object>> candidateUsers() {
        Long tenantId = requireTenantId();
        // 本无任何用户时直接短路，省掉一次 sys_user 扫描；
        // 租户归属过滤本身由 findByTenantId 的 INNER JOIN sys_user_tenant_rel 完成，无需再用手上的 id 集合二次过滤。
        Set<Long> tenantUserIds = new LinkedHashSet<>(userTenantRelMapper.findUserIdsByTenantId(tenantId));
        if (tenantUserIds.isEmpty()) {
            return List.of();
        }
        return userMapper.findByTenantId(tenantId, null).stream()
                .filter(u -> u.getId() != null && !ROLE_VIEWER.equalsIgnoreCase(u.getRole()))
                .map(u -> Map.<String, Object>of(
                        "userId", u.getId(),
                        "username", u.getUsername() == null ? "" : u.getUsername(),
                        "displayName", u.getDisplayName() == null ? "" : u.getDisplayName(),
                        "role", u.getRole() == null ? "" : u.getRole()))
                .toList();
    }

    /**
     * 写入前校验所有 userId 属本租户（spec P4）。
     *
     * <p>{@code user_id} 指向 public.sys_user，跨 schema 外键无法约束「该用户属本租户」，
     * 不校验就能把他租户用户塞进本租户分组，并在成员列表泄露其用户名。RLS 只护本 schema 行，护不住该语义。</p>
     */
    private void assertUsersBelongToTenant(Long tenantId, Set<Long> userIds) {
        Set<Long> tenantUserIds = new LinkedHashSet<>(userTenantRelMapper.findUserIdsByTenantId(tenantId));
        List<Long> foreign = userIds.stream().filter(id -> !tenantUserIds.contains(id)).toList();
        if (!foreign.isEmpty()) {
            throw new BizException(403, "以下用户不属于当前租户，不能作为审批成员: " + foreign);
        }
    }

    private void assertNoViewer(Set<Long> userIds) {
        for (Long userId : userIds) {
            User u = userMapper.selectById(userId);
            if (u != null && ROLE_VIEWER.equalsIgnoreCase(u.getRole())) {
                throw new BizException(400, "viewer 角色无法审批（审批接口类级门禁拒绝 viewer），"
                        + "不能作为审批成员: userId=" + userId);
            }
        }
    }

    private ApproverGroup requireGroup(Long id) {
        ApproverGroup g = id == null ? null : groupMapper.selectById(id);
        if (g == null) {
            // RLS 下他租户分组同样查不到 ⇒ 统一 404，不泄露他租户分组是否存在
            throw BizException.notFound("审批分组不存在: " + id);
        }
        return g;
    }

    private static String requireName(String name) {
        if (name == null || name.isBlank()) {
            throw new BizException("分组名称不能为空");
        }
        String trimmed = name.trim();
        if (trimmed.length() > MAX_NAME_LENGTH) {
            throw new BizException("分组名称长度不能超过 " + MAX_NAME_LENGTH + " 字符");
        }
        return trimmed;
    }

    private static Long requireTenantId() {
        Long tenantId = TenantContext.getTenantId();
        if (tenantId == null) {
            throw new BizException("租户 ID 不能为空，请确认请求头 X-Tenant-Id 已设置");
        }
        return tenantId;
    }
}