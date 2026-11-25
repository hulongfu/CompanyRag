package com.company.rag.agent.approve;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;

/**
 * 工具审批单持久化实体（每租户 schema 一张，RLS 按 tenant_id + FORCE ROW LEVEL SECURITY 隔离）。
 * 状态机见 {@link ToolApprovalStatus}：PENDING → APPROVED（GRAPH）/ EXECUTED（SYNC）/ DENIED。
 *
 * <p><b>threadId 语义警示</b>：本类的 {@link #threadId} 是业务键 {@code ag:{tenantId}:{UUID}}，
 * 对应框架表 {@code GraphThread.thread_name}；而 {@code GraphThread.thread_id} /
 * {@code GraphCheckpoint.thread_id} 是框架自己生成的 UUID 主键，与本字段<b>无任何对应关系</b>，
 * 严禁把本字段的值灌入 {@code GraphCheckpoint.thread_id = ANY(uuid[])} 之类的 SQL。
 */
@Data
@TableName("tool_approval_request")
public class ToolApprovalRequest {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** RLS 依据，取自调用线程 TenantContext（铁律：不新起租户上下文） */
    private Long tenantId;

    /** 工具名，如 execute */
    private String toolName;

    /** 调用参数快照（审批人复核用，如命令原文） */
    private String argsJson;

    /** 关联会话 ID */
    private String sessionId;

    /** 发起调用的用户（调用线程 TenantContext） */
    private Long requesterUserId;

    /** PENDING / APPROVED / EXECUTED / DENIED */
    private String status;

    /** approve 后回填执行结果；deny 后回填拒绝原因 */
    private String result;

    private LocalDateTime requestedAt;

    private LocalDateTime decidedAt;

    // ---------- 图挂起（GRAPH 通道）专用字段 ----------

    /**
     * 框架侧工具调用 ID，与 {@code InterruptionMetadata.ToolFeedback.id} 一一对应。
     * 续跑重建 InterruptionMetadata 时靠它把决策回填到正确的 tool_call。
     */
    private String toolCallId;

    /**
     * 业务键 {@code ag:{tenantId}:{UUID}}（约 45 字符），续跑时用于定位 checkpoint。
     * <p>对应框架 {@code GraphThread.thread_name}，<b>不是</b> {@code GraphThread.thread_id}（UUID）。
     */
    private String threadId;

    /** 审批通道：SYNC（MCP 同步等待）/ GRAPH（图挂起后续跑） */
    private String approvalMode;

    /** 续跑状态：NONE / RUNNING / DONE / FAILED（与 status 正交，不复用 result 列） */
    private String resumeState;

    /**
     * 续跑尝试次数，抢占成功时递增，上限见 {@link ToolApprovalService#MAX_RESUME_ATTEMPTS}。
     * <p><b>计数范围是「同一审批轮次」</b>，不是整个 threadId：见 {@link #resumeEpoch}。
     */
    private Integer resumeAttempts;

    /**
     * 审批轮次（GRAPH 通道）。同一 threadId 内每次挂起落单递增 1（首轮回落到 DB 默认值 0 之后为 1）。
     *
     * <p><b>为什么必须有这一列</b>：threadId 是会话级业务键，一个会话里的多轮工具审批共用同一个
     * threadId。若抢占/判定/回填按 threadId 整批操作，「续跑后正常再次挂起」与「续跑真的执行失败」
     * 会在同一批行上共用 {@code resume_attempts}，合法多轮审批被误判成重试耗尽。有了轮次，
     * 抢占、判定与回填一律只作用于<b>最新一轮</b>，历史轮次不再拖累新一轮。
     *
     * <p>存量行为 NULL，读取侧一律 {@code COALESCE(resume_epoch, 0)}，与 {@code resume_attempts}
     * 同口径；SYNC 通道不参与轮次语义。
     */
    private Integer resumeEpoch;

    /**
     * 续跑开始时刻（抢占成功时写 now()）。
     * <p>僵尸 RUNNING 回收的唯一判定基准：不能用 decidedAt，否则「决策后延迟续跑」会被
     * 误判为僵尸并放行第二条续跑，导致高危工具重复执行。
     */
    private OffsetDateTime resumeStartedAt;

    /** 挂起时的原始 query，续跑落库用（不从 threadId 反解） */
    private String queryText;
}