package com.company.rag.agent.approve;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 工具审批单 Mapper（按租户 schema 隔离，RLS 兜底）。
 * 注意：{@code com.company.rag.agent.approve} 已加入 {@code CompanyRagApplication} 的
 * {@code @MapperScan}，本接口可被正常装配。
 *
 * <p>本接口的 SQL 一律<b>不带 schema 前缀</b>：由 {@code TenantSchemaInterceptor} 的
 * {@code SET search_path TO <tenant>, public} 定位到当前租户的表，与既有 BaseMapper 调用同口径。
 * 只有绕过 MyBatis 的裸 JdbcTemplate SQL 才需要显式写 schema 前缀。
 */
@Mapper
public interface ToolApprovalRequestMapper extends BaseMapper<ToolApprovalRequest> {

    /**
     * 图挂起落单（幂等）：{@code (tenant_id, tool_call_id)} 唯一索引 + {@code ON CONFLICT DO NOTHING}。
     *
     * <p>为什么不用 {@code mapper.insert}：续跑失败重试或重复挂起帧会再次触发同一 toolCallId 的落单，
     * 普通 insert 会撞唯一索引抛异常，把整轮挂起打成失败。冲突时静默跳过，调用方再用
     * {@link #selectByToolCallId} 回查拿到既有单。
     *
     * @return 影响行数；0 表示已存在（幂等命中），调用方须回查
     */
    @Insert("""
            INSERT INTO tool_approval_request
                (tenant_id, tool_name, args_json, session_id, requester_user_id, status,
                 requested_at, tool_call_id, thread_id, approval_mode, resume_state,
                 resume_attempts, query_text)
            VALUES
                (#{tenantId}, #{toolName}, #{argsJson}, #{sessionId}, #{requesterUserId}, #{status},
                 #{requestedAt}, #{toolCallId}, #{threadId}, #{approvalMode}, #{resumeState},
                 #{resumeAttempts}, #{queryText})
            ON CONFLICT (tenant_id, tool_call_id) DO NOTHING
            """)
    int insertIgnoreConflict(ToolApprovalRequest request);

    /** 幂等落单后回查：唯一索引保证至多一条。 */
    @Select("""
            SELECT * FROM tool_approval_request
             WHERE tenant_id = #{tenantId} AND tool_call_id = #{toolCallId}
            """)
    ToolApprovalRequest selectByToolCallId(@Param("tenantId") Long tenantId,
                                           @Param("toolCallId") String toolCallId);

    /** 按 threadId 取该轮挂起的全部审批单（GRAPH 通道），供整批决策与 resume 重建 InterruptionMetadata。 */
    @Select("""
            SELECT * FROM tool_approval_request
             WHERE tenant_id = #{tenantId} AND thread_id = #{threadId}
             ORDER BY id
            """)
    List<ToolApprovalRequest> selectByThreadId(@Param("tenantId") Long tenantId,
                                               @Param("threadId") String threadId);

    /**
     * resume 整体抢占：按 threadId 一次性把整批单从 NONE/FAILED 抢到 RUNNING。
     *
     * <p><b>必须整批抢占，不能逐单</b>：一轮挂起含多个审批单，逐单抢占会出现「部分抢到、部分没抢到」
     * → 半续跑（部分工具执行、部分不执行）。
     *
     * <p>{@code resume_attempts} 在抢占成功时递增（不是失败时），避免异常路径漏计导致无限重试；
     * {@code resume_started_at} 是僵尸 RUNNING 回收的唯一判定基准（不能用 decided_at）。
     *
     * @return 影响行数；0 表示已有实例在续跑或已达重试上限，调用方须直接放弃本次 resume
     */
    @Update("""
            UPDATE tool_approval_request
               SET resume_state = 'RUNNING',
                   resume_attempts = COALESCE(resume_attempts, 0) + 1,
                   resume_started_at = #{startedAt}
             WHERE tenant_id = #{tenantId}
               AND thread_id = #{threadId}
               AND approval_mode = 'GRAPH'
               AND resume_state IN ('NONE', 'FAILED')
               AND COALESCE(resume_attempts, 0) < #{maxAttempts}
            """)
    int claimResume(@Param("tenantId") Long tenantId,
                    @Param("threadId") String threadId,
                    @Param("startedAt") OffsetDateTime startedAt,
                    @Param("maxAttempts") int maxAttempts);

    /** 续跑成功整批回填：status=EXECUTED、resume_state=DONE。 */
    @Update("""
            UPDATE tool_approval_request
               SET status = 'EXECUTED',
                   resume_state = 'DONE'
             WHERE tenant_id = #{tenantId}
               AND thread_id = #{threadId}
               AND approval_mode = 'GRAPH'
            """)
    int markResumeDone(@Param("tenantId") Long tenantId, @Param("threadId") String threadId);

    /** 续跑失败整批回填：resume_state=FAILED，status 保持 APPROVED 以便重试。 */
    @Update("""
            UPDATE tool_approval_request
               SET resume_state = 'FAILED'
             WHERE tenant_id = #{tenantId}
               AND thread_id = #{threadId}
               AND approval_mode = 'GRAPH'
            """)
    int markResumeFailed(@Param("tenantId") Long tenantId, @Param("threadId") String threadId);
}