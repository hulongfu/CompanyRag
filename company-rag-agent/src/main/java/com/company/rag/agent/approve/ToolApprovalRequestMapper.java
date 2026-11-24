package com.company.rag.agent.approve;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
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
     * <p><b>{@code @Options} 回填自增 id 的必要性</b>：{@code rows > 0} 的分支直接返回入参对象，
     * 没有回查，缺了它挂起帧的 {@code requestIds} 会序列化成字符串 {@code "null"}。
     *
     * <p><b>幂等命中时不回填、也不报错</b>：{@code ON CONFLICT DO NOTHING} 命中后 PG 不返回任何行，
     * pgjdbc 的 {@code getGeneratedKeys()} 是一个<b>空</b>结果集（非 null）。MyBatis
     * {@code Jdbc3KeyGenerator.processBatch} 只在「结果集行数 &gt; 目标对象数」时抛
     * {@code ExecutorException}，行数为 0 时循环体一次都不执行 —— 既无告警也无异常，
     * {@code id} 保持 null，由调用方按返回行数 0 走回查拿真实主键。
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
    @Options(useGeneratedKeys = true, keyProperty = "id")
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

    /**
     * 续跑成功整批回填：status=EXECUTED、resume_state=DONE。
     *
     * <p><b>比 spec §6.5 的 SQL 多加了 {@code status IN ('APPROVED','EXECUTED')}，是刻意的安全收紧</b>：
     * <ul>
     *   <li>{@code toFeedbackResult} 把 {@code EXECUTED} 与 {@code APPROVED} 同等视为「批准」。续跑流
     *       若以「再次挂起」结束，同一 threadId 会落下新一轮 {@code PENDING} 单，无条件回填会把新单
     *       直接打成 {@code EXECUTED} —— 等于下一轮续跑<b>自动批准</b>高危工具，审批门被绕过。</li>
     *   <li>{@code DENIED} 单不进入本条件：被拒绝的工具从未执行，标成 {@code EXECUTED} 会污染审计，
     *       且同样会被反馈重建逻辑误读为批准。</li>
     *   <li>{@code EXECUTED} 保留在集合内使回填可幂等重放。</li>
     * </ul>
     * {@code resume_state} 仍对整批 GRAPH 单改写（含 DENIED 单）：它表达的是「本轮续跑已终结」，
     * 与单个工具是否执行无关，也是 {@code resumeReady} 判定所依赖的状态。
     */
    @Update("""
            UPDATE tool_approval_request
               SET resume_state = 'DONE',
                   status = CASE WHEN status IN ('APPROVED', 'EXECUTED')
                                 THEN 'EXECUTED' ELSE status END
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

    /**
     * 超时收敛的条件更新（替代 {@code updateById}）。
     *
     * <p><b>为什么必须带 status 条件</b>：多实例部署下两个收敛器可能同时扫到同一张 PENDING 单，
     * 无条件的 {@code updateById} 会把期间已被批准并已 {@code EXECUTED} 的终态覆盖回 DENIED，
     * 或直接重复收敛导致高危工具执行两次。影响 0 行即表示该单已被他人决策，调用方跳过即可。
     *
     * <p>{@code approval_mode} 用 {@code COALESCE(...,'SYNC')} 兜住历史行：该列上线前的存量单为 NULL，
     * 若直接 {@code approval_mode = #{approvalMode}} 会永远匹配不上，使存量 PENDING 单成为孤儿。
     *
     * <p>GRAPH 单同时把 {@code resume_state} 复位为 {@code NONE}：超时后前端 {@code decision} 轮询
     * 需要 {@code resumeReady=true} 才能发起续跑（注入 REJECTED 让 graph 走完并释放线程），
     * 否则留下永不释放的孤儿 checkpoint。<b>本方法不在收敛线程内跑续跑流</b>——收敛器是 30s
     * 单线程调度器，同步跑 graph 会拖垮所有租户的收敛。
     *
     * @return 影响行数；0 表示该单已被并发决策或模式不符，调用方应跳过
     */
    @Update("""
            UPDATE tool_approval_request
               SET status = 'DENIED',
                   result = #{result},
                   decided_at = #{decidedAt},
                   resume_state = CASE WHEN approval_mode = 'GRAPH' THEN 'NONE'
                                       ELSE resume_state END
             WHERE id = #{id}
               AND tenant_id = #{tenantId}
               AND status = 'PENDING'
               AND COALESCE(approval_mode, 'SYNC') = #{approvalMode}
            """)
    int convergeTimeout(@Param("id") Long id,
                        @Param("tenantId") Long tenantId,
                        @Param("result") String result,
                        @Param("decidedAt") LocalDateTime decidedAt,
                        @Param("approvalMode") String approvalMode);

    /**
     * 僵尸 {@code RUNNING} 回收：续跑进程崩溃/被 kill 后，把卡在 RUNNING 的 GRAPH 单打回 FAILED，
     * 使 {@code resumeReady} 恢复（否则前端轮询到超时、该轮审批永久悬挂）。
     *
     * <p><b>判定基准只能是 {@code resume_started_at}</b>：{@code decided_at} 是决策时刻，
     * 「决策后隔很久才续跑」会被误判为僵尸并打回 FAILED，进而放行第二条续跑 —— 高危工具执行两次。
     *
     * <p>{@code resume_attempts} 不递增（本次不是真实续跑尝试）；重试上限由 {@link #claimResume}
     * 的 {@code resume_attempts < maxAttempts} 把关。
     *
     * @param threshold 僵尸判定阈值时刻，即 {@code now() - resumeZombieMinutes}
     * @return 影响行数
     */
    @Update("""
            UPDATE tool_approval_request
               SET resume_state = 'FAILED'
             WHERE tenant_id = #{tenantId}
               AND approval_mode = 'GRAPH'
               AND resume_state = 'RUNNING'
               AND resume_started_at < #{threshold}
            """)
    int reclaimZombieResume(@Param("tenantId") Long tenantId,
                            @Param("threshold") OffsetDateTime threshold);
}