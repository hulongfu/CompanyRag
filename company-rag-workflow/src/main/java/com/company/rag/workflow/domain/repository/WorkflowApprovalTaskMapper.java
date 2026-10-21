package com.company.rag.workflow.domain.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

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
}
