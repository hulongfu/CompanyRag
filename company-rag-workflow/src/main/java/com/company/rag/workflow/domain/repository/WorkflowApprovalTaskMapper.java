package com.company.rag.workflow.domain.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Mapper
public interface WorkflowApprovalTaskMapper extends BaseMapper<WorkflowApprovalTask> {

    /**
     * 查询指定租户下超时的孤儿待办（PENDING 且 created_at 早于阈值）。
     * search_path 由 TenantSchemaInterceptor 按当前租户设置，表名无需加 schema 前缀。
     */
    @Select("SELECT * FROM workflow_approval_task "
            + "WHERE tenant_id = #{tenantId} AND status = 'PENDING' AND created_at < #{threshold}")
    List<WorkflowApprovalTask> selectExpiredPending(@Param("tenantId") Long tenantId,
                                                    @Param("threshold") LocalDateTime threshold);

    /**
     * 在途 PENDING 单计数（§4.7 送审幂等去重）。
     * 表名不带 schema 前缀：search_path 由 TenantSchemaInterceptor 注入。
     */
    @Select("SELECT COUNT(*) FROM workflow_approval_task "
            + "WHERE document_id = #{documentId} AND status = 'PENDING'")
    Long countInFlightByDocumentId(@Param("documentId") Long documentId);

    /**
     * 审批历史分页。手写 LIMIT/OFFSET：仓库未启用 MP 分页插件，
     * 用 BaseMapper.selectPage 会拿不到 LIMIT 而全表返回。
     * 表名不带 schema 前缀：search_path 由 TenantSchemaInterceptor 按当前租户注入。
     */
    @Select("<script>SELECT * FROM workflow_approval_task WHERE tenant_id = #{tenantId}"
            + "<if test=\"status != null\"> AND status = #{status}</if>"
            + "<if test=\"documentId != null\"> AND document_id = #{documentId}</if>"
            + " ORDER BY created_at DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<WorkflowApprovalTask> selectHistoryPage(@Param("tenantId") Long tenantId,
                                                 @Param("status") String status,
                                                 @Param("documentId") Long documentId,
                                                 @Param("limit") int limit,
                                                 @Param("offset") int offset);

    /** 与 selectHistoryPage 完全同条件的计数（条件不一致会导致前端页码错乱） */
    @Select("<script>SELECT COUNT(*) FROM workflow_approval_task WHERE tenant_id = #{tenantId}"
            + "<if test=\"status != null\"> AND status = #{status}</if>"
            + "<if test=\"documentId != null\"> AND document_id = #{documentId}</if></script>")
    long countHistory(@Param("tenantId") Long tenantId,
                      @Param("status") String status,
                      @Param("documentId") Long documentId);

    /**
     * 删组前的 B 类反查：引用该分组且仍 PENDING 的审批单（spec §5）。
     * 只返回 id 与 instance_id：删组提示需要「哪几张单卡着」，不需要整行。
     */
    @Select("SELECT id AS task_id, instance_id FROM workflow_approval_task "
            + "WHERE approver_group_id = #{groupId} AND status = 'PENDING' ORDER BY id")
    List<Map<String, Object>> selectPendingGroupBlockingTasks(@Param("groupId") Long groupId);
}
