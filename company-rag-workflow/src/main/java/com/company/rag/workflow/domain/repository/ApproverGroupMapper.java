package com.company.rag.workflow.domain.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.company.rag.workflow.domain.model.ApproverGroup;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 审批分组表 Mapper。
 *
 * <p>表名不带 schema 前缀：{@code search_path} 由 {@code TenantSchemaInterceptor} 按当前租户注入。
 * 本 Mapper <b>不在</b> {@code SYSTEM_MODE_MAPPERS} 白名单内 —— 无 TenantContext 时拦截器直接抛
 * {@code IllegalStateException} 拒绝执行（fail-closed 发生在拦截器层，表现为 500），
 * 这是刻意设计：不允许用「表不存在」掩盖上下文丢失。业务代码严禁 catch 该异常转 403。</p>
 */
@Mapper
public interface ApproverGroupMapper extends BaseMapper<ApproverGroup> {

    /** 本租户分组列表（含成员数）。RLS + MP 租户条件双重收敛，不写 tenant_id 也读不到他租户行。 */
    @Select("SELECT g.id, g.tenant_id, g.name, g.created_at, g.updated_at, "
            + "(SELECT COUNT(*) FROM approver_group_member m WHERE m.group_id = g.id) AS member_count "
            + "FROM approver_group g ORDER BY g.name")
    List<ApproverGroup> selectListWithMemberCount();

    /** 同名查重（服务层提前查，回可读文案而非裸的约束冲突）。 */
    @Select("SELECT g.* FROM approver_group g WHERE g.name = #{name} LIMIT 1")
    ApproverGroup selectByName(@Param("name") String name);
}