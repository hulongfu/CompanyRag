package com.company.rag.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 审批门配置（全局开关，非 per-tool）。
 * <p>
 * enabled 为总开关：默认关闭时全部工具直接执行、不走审批门，保证向后兼容。
 */
@Data
@Component
@ConfigurationProperties(prefix = "agent.approval")
public class ApprovalProperties {

    /** 总开关：默认关闭。关闭时全部工具直接执行、不走审批门。 */
    private boolean enabled = false;

    /**
     * 同步等待人工审批的上限（秒）。默认 120；超时自动转 DENIED。
     * <p><b>必须显著小于 {@code rag.agent.stream.idle-timeout-seconds}（当前 180）</b>：
     * 待审批期间工具节点不产出任何帧，SSE 流静默。若审批等待比 idle 超时更久，
     * 流会先被判为 hang 并降级为 ERROR，此时审批单仍停在 PENDING —— 用户随后点批准
     * 已无等待线程可续跑，工具结果永远回不到那次回答。宁可让审批先超时自动拒绝，
     * 也不能让流先超时。
     */
    private long timeoutSeconds = 120;

    /**
     * 等待期间的兜底轮询间隔（毫秒）。同实例由 approve/deny 的 latch 唤醒，本间隔只在
     * 跨实例审批（latch 不在本实例）时生效，故放宽到 2s 以压低 DB 负载。
     */
    private long pollIntervalMs = 2000;

    /** 高危工具兜底集（逗号分隔工具名）：即使 requiresApproval=false 也强制审批。 */
    private String highRiskTools = "execute";

    /**
     * 图挂起审批的续跑重试上限（GRAPH 通道）。达到上限后 {@code resumeReady} 恒 false、
     * 抢占 SQL 影响 0 行，前端提示「续跑多次失败，请联系管理员」。
     * <p>计数在抢占成功时递增（不是失败时），避免异常路径漏计导致无限重试。
     */
    private int maxResumeAttempts = 3;

    /**
     * 孤儿 checkpoint 的保留天数（{@code CheckpointReclaimJob} 用）。
     * <p>判定基准是 {@code GraphCheckpoint.saved_at}：超过该天数仍未释放的 agent thread 视为孤儿
     * （用户关掉页面、续跑失败后不再回来等）。设得过短会删掉「用户隔天回来继续」的正常挂起点。
     */
    private int checkpointRetentionDays = 7;

    /**
     * 僵尸 {@code RUNNING} 的判定分钟数（{@code CheckpointReclaimJob} 用）。
     * <p>基准是 {@code resume_started_at}（续跑开始时刻），<b>不是</b> {@code decided_at}：
     * 用决策时刻会把「决策后延迟续跑」误判为僵尸并放行第二条续跑，导致高危工具重复执行。
     * <p>取值必须大于续跑流的总超时（{@code overallTimeoutMinutes}），否则会误杀正在执行的续跑。
     */
    private int resumeZombieMinutes = 5;
}