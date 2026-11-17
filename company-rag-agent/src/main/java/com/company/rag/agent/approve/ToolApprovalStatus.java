package com.company.rag.agent.approve;

/**
 * 审批单状态机（四态）。
 *
 * <pre>
 * PENDING ──approve(SYNC)──> EXECUTED
 *    │
 *    ├──approve(GRAPH)─────> APPROVED ──resume 成功──> EXECUTED
 *    │                          │
 *    │                          └──resume 失败──────> APPROVED（可重试）
 *    └──deny/超时───────────> DENIED
 * </pre>
 *
 * 仅 PENDING 可被人工决策（原子条件更新，天然幂等）；超时由收敛器或同步等待线程自动转 DENIED。
 */
public final class ToolApprovalStatus {

    private ToolApprovalStatus() {
    }

    /** 待审批：审批单落库的初始状态，等待人工决策。 */
    public static final String PENDING = "PENDING";

    /**
     * 已批准、待续跑：仅 GRAPH 通道（图挂起）的单会进入此状态，由整批决策接口写入。
     * 续跑成功后转 {@link #EXECUTED}，续跑失败保持本状态以便重试。
     */
    public static final String APPROVED = "APPROVED";

    /**
     * 工具已真实执行完成。
     * <p>语义已收窄：SYNC 通道 approve 后立即置此状态（等待线程随即执行工具）；
     * GRAPH 通道必须等续跑把工具真正跑完才置此状态，approve 本身不再写它。
     */
    public static final String EXECUTED = "EXECUTED";

    /** 已拒绝：明文 deny 或超时自动拒绝，等待中的线程收到拒绝文案。 */
    public static final String DENIED = "DENIED";
}