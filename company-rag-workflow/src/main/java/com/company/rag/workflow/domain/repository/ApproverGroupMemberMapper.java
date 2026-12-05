package com.company.rag.workflow.domain.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.company.rag.workflow.domain.model.ApproverGroupMember;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/**
 * 审批分组成员 Mapper。
 *
 * <p>{@link #countMembership} 是审批门禁的唯一归属判定入口（spec §4.1），三条口径缺一不可：</p>
 * <ol>
 *   <li>只走当前租户 schema 下的两张分组表（RLS 生效），<b>禁止</b>跨 search_path 直查或先查 public 再回落；</li>
 *   <li>SQL 内再带 {@code tenant_id = current_tenant_id()}（RLS 之外的纵深防御，对齐 approve 的 assertOwned 口径）。
 *       加重因素：{@code approver_group.id} 是各 schema 独立的 BIGSERIAL，
 *       <b>不同租户天然存在同 id 的不同分组</b>，查询语义必须保证「id=7 永远按当前租户解释」；</li>
 *   <li>联查 {@code public.sys_user_tenant_rel} 做一次读时租户归属（spec §8 P7）：
 *       用户被移出租户后成员行仍在，不联查就退化成「幽灵成员」。</li>
 * </ol>
 */
@Mapper
public interface ApproverGroupMemberMapper extends BaseMapper<ApproverGroupMember> {

    long MEMBERSHIP_NONE = 0L;

    @Select("SELECT COUNT(*) FROM approver_group_member m "
            + "JOIN approver_group g ON g.id = m.group_id "
            + "JOIN public.sys_user_tenant_rel r ON r.user_id = m.user_id AND r.tenant_id = m.tenant_id "
            + "WHERE m.group_id = #{groupId} AND m.user_id = #{userId} "
            + "AND m.tenant_id = current_tenant_id() AND g.tenant_id = current_tenant_id()")
    long countMembership(@Param("groupId") Long groupId, @Param("userId") Long userId);

    /** 成员列表：带用户名与角色，供管理页展示（P3：viewer 标灰由前端按 role 判定）。 */
    @Select("SELECT u.id AS user_id, u.username, u.display_name, u.role "
            + "FROM approver_group_member m "
            + "JOIN public.sys_user u ON u.id = m.user_id "
            + "WHERE m.group_id = #{groupId} ORDER BY u.username")
    List<Map<String, Object>> selectMemberViews(@Param("groupId") Long groupId);

    @Delete("DELETE FROM approver_group_member WHERE group_id = #{groupId}")
    int deleteByGroupId(@Param("groupId") Long groupId);

    /**
     * 待办可见性过滤（spec §4.3）：分组任务要求当前用户是成员，角色任务不受影响。
     *
     * <p>用 EXISTS 而非 JOIN：语义自明且不依赖 {@code UNIQUE(group_id, user_id)} 索引继续存在
     * （JOIN 会把该唯一索引变成隐式前提，索引一旦被改动就静默产生重复行）。</p>
     *
     * <p>保持与改造前 {@code LambdaQueryWrapper} 完全相同的 tenantId + status + 可选 role 三条件，
     * <b>不补分页、不补排序</b>（现状即全量返回，超范围）。</p>
     *
     * <p>成员 EXISTS 内再联查一次 {@code public.sys_user_tenant_rel}（spec §8 P7），与
     * {@link #countMembership} 保持同一口径：否则用户被移出租户而成员行未清理时，
     * 待办列表仍能看到分组任务（含 payload），点审批才被门禁 403 —— 可见性与门禁不一致。</p>
     */
    @Select("<script>SELECT t.* FROM workflow_approval_task t "
            + "WHERE t.tenant_id = #{tenantId} AND t.status = 'PENDING'"
            + "<if test=\"role != null\"> AND t.approver_role = #{role}</if>"
            + "<if test=\"groupId != null\"> AND t.approver_group_id = #{groupId}</if>"
            + " AND (t.approver_group_id IS NULL OR EXISTS ("
            + "SELECT 1 FROM approver_group_member m WHERE m.group_id = t.approver_group_id "
            + "AND m.user_id = #{currentUserId} "
            + "AND EXISTS (SELECT 1 FROM public.sys_user_tenant_rel r "
            + "WHERE r.user_id = m.user_id AND r.tenant_id = m.tenant_id)))</script>")
    List<com.company.rag.workflow.domain.model.WorkflowApprovalTask> selectPendingVisibleTo(
            @Param("tenantId") Long tenantId,
            @Param("role") String role,
            @Param("groupId") Long groupId,
            @Param("currentUserId") Long currentUserId);
}