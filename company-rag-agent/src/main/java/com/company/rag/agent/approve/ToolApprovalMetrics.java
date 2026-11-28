package com.company.rag.agent.approve;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;

/**
 * 工具审批域指标记录器（铁律 R10：核心操作必须记录可观测性指标）。
 *
 * <p>命名沿用仓内既有风格（{@code RagMetricsRecorder} 的点分 Micrometer 名 + 构造期注册），
 * Prometheus 端点会转成下划线名，例如 {@code agent_approval_requests_created_total}。
 *
 * <p><b>为什么全部序列在构造期预注册</b>：Micrometer 的 Counter 在首次 {@code counter(...)} 调用时才注册，
 * 未产生过审批的实例上根本不会暴露该序列，Prometheus 规则里的 {@code rate()/increase()} 会拿到空向量、
 * 审批积压与超时率告警永远不触发。审批域所有标签都是有限枚举，预注册代价固定且可控。
 *
 * <p><b>标签约束（安全 + 基数）</b>：只允许 {@code mode}（SYNC/GRAPH）与 {@code decision}/{@code outcome}
 * 这类有限枚举。<b>严禁</b>把 tenantId、userId、threadId、toolCallId、工具名作为标签 —— 前者会造成无界
 * 基数并把租户标识外泄到可被抓取的指标序列（R5/R9 同源约束）。
 */
@Component
public class ToolApprovalMetrics {

    /** 待审批单创建数（按通道分），Prometheus 名 {@code agent_approval_requests_created_total} */
    static final String REQUESTS_CREATED = "agent.approval.requests.created";

    /** 生效决策计数，标签 {@code decision=approved|rejected|timeout} */
    static final String DECISIONS = "agent.approval.decisions";

    /** 续跑结果计数，标签 {@code outcome=success|failed} */
    static final String RESUME_OUTCOME = "agent.approval.resume.outcome";

    /** 续跑重试次数分布（每次抢占成功记录本轮是第几次尝试） */
    static final String RESUME_ATTEMPTS = "agent.approval.resume.attempts";

    /**
     * 审批等待时长：PENDING 落单 → 决策落地（单位秒），标签 {@code mode=SYNC|GRAPH|unknown}。
     *
     * <p>该指标<b>只有</b>带 {@code mode} 标签的序列，不存在无标签版本 —— 同名 meter 混用不同标签集
     * 会被 Prometheus 注册器整体丢弃（见构造函数内注册处注释）。
     */
    static final String WAIT_DURATION = "agent.approval.wait.duration";

    /** 当前待决策（PENDING）审批单总数，由超时收敛器每 30s 刷新一次（审批积压信号） */
    static final String PENDING_BACKLOG = "agent.approval.pending";

    /**
     * GRAPH 通道放行时缺少 toolCallId、退化为按工具名匹配的次数。
     *
     * <p>Prometheus 名 {@code agent_approval_toolcall_id_missing_total}。该分支一旦触发意味着
     * 放行精度降级（同 thread 内同名工具的后续调用可能被前一次批准覆盖），属精度事故而非
     * 功能事故，不会命中任何既有告警，故必须单独计数，不能只留一行 warn。
     */
    static final String TOOLCALL_ID_MISSING = "agent.approval.toolcall.id.missing";

    /**
     * 审批收敛轮次失败次数，Prometheus 名 {@code agent_approval_converge_failures_total}。
     *
     * <p>存在的唯一理由是把「积压指标测不到」从静默变成有声：{@code agent.approval.pending} 在
     * 收敛失败时**刻意保留上一次值**（见 {@code ToolApprovalConverger#converge}），于是它的 0 有两种含义
     * （真无积压 / 从未成功收敛过），单看该序列无法区分，{@code max(...) > 10} 会把「测不到」读成「无积压」。
     * 本计数器非 0 增长即表示当前积压值不可信，由 {@code CompanyRagApprovalBacklogUnknown} 单独成条告警。
     *
     * <p>用 Counter 而非「成功/失败」Gauge：Gauge 需要为「审批总开关关闭、收敛器根本不跑」再表达一个
     * 第三态（NaN 或未注册），前者 Java 侧序列化语义未实测、后者会让规则引用的序列时有时无；
     * Counter 在关闭与健康的两种部署上都恒为 0，天然不误报。
     */
    static final String CONVERGE_FAILURES = "agent.approval.converge.failures";

    static final String DECISION_APPROVED = "approved";
    static final String DECISION_REJECTED = "rejected";
    static final String DECISION_TIMEOUT = "timeout";

    static final String OUTCOME_SUCCESS = "success";
    static final String OUTCOME_FAILED = "failed";

    private static final String TAG_MODE = "mode";
    private static final String TAG_DECISION = "decision";
    private static final String TAG_OUTCOME = "outcome";

    /** 存量行 approval_mode 为 NULL（该列上线前的历史数据）时的兜底标签值 */
    private static final String MODE_UNKNOWN = "unknown";

    private final Counter requestsCreatedSync;
    private final Counter requestsCreatedGraph;

    private final Counter approvedSync;
    private final Counter approvedGraph;
    private final Counter rejectedSync;
    private final Counter rejectedGraph;
    private final Counter timeoutSync;
    private final Counter timeoutGraph;

    private final Counter resumeSuccess;
    private final Counter resumeFailed;

    /** GRAPH 放行缺 toolCallId → 退化为按工具名匹配的次数（放行精度降级信号） */
    private final Counter toolCallIdMissing;

    /** 收敛轮次失败次数（积压值不可信的有声信号） */
    private final Counter convergeFailures;

    private final DistributionSummary resumeAttempts;

    /**
     * 当前待决策（PENDING）审批单总数，由超时收敛器每轮扫描后刷新（各租户累加）。
     *
     * <p>用 Gauge 而非 Counter：积压是「当前还有多少没人处理」的状态量，Counter 只能表达累计发生量，
     * 无法在审批人补决策后自行回落。
     */
    private volatile double pendingBacklog;

    private final Timer waitSync;
    private final Timer waitGraph;
    private final Timer waitUnknown;

    public ToolApprovalMetrics(MeterRegistry meterRegistry) {
        this.requestsCreatedSync = createdCounter(meterRegistry, ToolApprovalService.MODE_SYNC);
        this.requestsCreatedGraph = createdCounter(meterRegistry, ToolApprovalService.MODE_GRAPH);

        this.approvedSync = decisionCounter(meterRegistry, ToolApprovalService.MODE_SYNC, DECISION_APPROVED);
        this.approvedGraph = decisionCounter(meterRegistry, ToolApprovalService.MODE_GRAPH, DECISION_APPROVED);
        this.rejectedSync = decisionCounter(meterRegistry, ToolApprovalService.MODE_SYNC, DECISION_REJECTED);
        this.rejectedGraph = decisionCounter(meterRegistry, ToolApprovalService.MODE_GRAPH, DECISION_REJECTED);
        this.timeoutSync = decisionCounter(meterRegistry, ToolApprovalService.MODE_SYNC, DECISION_TIMEOUT);
        this.timeoutGraph = decisionCounter(meterRegistry, ToolApprovalService.MODE_GRAPH, DECISION_TIMEOUT);

        this.resumeSuccess = Counter.builder(RESUME_OUTCOME)
                .description("审批后续跑结果")
                .tag(TAG_OUTCOME, OUTCOME_SUCCESS)
                .register(meterRegistry);
        this.resumeFailed = Counter.builder(RESUME_OUTCOME)
                .description("审批后续跑结果")
                .tag(TAG_OUTCOME, OUTCOME_FAILED)
                .register(meterRegistry);

        this.resumeAttempts = DistributionSummary.builder(RESUME_ATTEMPTS)
                .description("续跑重试次数分布（本轮为第几次尝试）")
                .register(meterRegistry);

        // 无标签 Counter：退化只有一个口径（缺 toolCallId），加标签只会稀释曲线
        this.toolCallIdMissing = Counter.builder(TOOLCALL_ID_MISSING)
                .description("GRAPH 放行缺少 toolCallId、退化为按工具名匹配的次数（放行精度降级）")
                .register(meterRegistry);

        // 同样无标签、构造期预注册：告警要在「第一次收敛就失败」的实例上立刻可算，
        // 不能等序列出现后才开始累计（increase 对不存在的序列拿不到 0 基线）。
        this.convergeFailures = Counter.builder(CONVERGE_FAILURES)
                .description("审批超时收敛轮次失败次数（期间 agent_approval_pending 为上一次可信值，不可用于判断无积压）")
                .register(meterRegistry);

        // Gauge 绑定对象是弱引用且同 MeterId 重复注册会被忽略，故绑定本单例常驻字段、只在构造期注册一次
        Gauge.builder(PENDING_BACKLOG, this, ToolApprovalMetrics::getPendingBacklog)
                .description("当前待决策(PENDING)审批单数（审批积压）")
                .register(meterRegistry);

        // 只注册带 mode 标签的三个 Timer，**不再注册无标签同名 Timer**：
        // Prometheus 要求同名 meter 的标签集必须一致，无标签版本会与 [application, mode] 冲突，
        // 导致三个带标签 Timer 全部注册失败（runbook 6.1 第 10 条）。全局均值改由规则侧
        // sum(_sum)/sum(_count) 聚合得到，聚合语义等价。
        this.waitSync = waitTimer(meterRegistry, ToolApprovalService.MODE_SYNC);
        this.waitGraph = waitTimer(meterRegistry, ToolApprovalService.MODE_GRAPH);
        this.waitUnknown = waitTimer(meterRegistry, MODE_UNKNOWN);
    }

    /** 新建一张待审批单（幂等命中不计，避免重复挂起帧虚增创建量）。 */
    public void recordRequestCreated(String mode) {
        if (ToolApprovalService.MODE_GRAPH.equals(mode)) {
            requestsCreatedGraph.increment();
        } else {
            requestsCreatedSync.increment();
        }
    }

    /**
     * 记录一次生效的决策（调用方须确保条件更新影响行数 &gt; 0，重复决策不得计入）。
     *
     * @param decision {@link #DECISION_APPROVED} / {@link #DECISION_REJECTED} / {@link #DECISION_TIMEOUT}
     */
    public void recordDecision(String mode, String decision) {
        boolean graph = ToolApprovalService.MODE_GRAPH.equals(mode);
        switch (decision) {
            case DECISION_APPROVED -> {
                if (graph) {
                    approvedGraph.increment();
                } else {
                    approvedSync.increment();
                }
            }
            case DECISION_REJECTED -> {
                if (graph) {
                    rejectedGraph.increment();
                } else {
                    rejectedSync.increment();
                }
            }
            case DECISION_TIMEOUT -> {
                if (graph) {
                    timeoutGraph.increment();
                } else {
                    timeoutSync.increment();
                }
            }
            default -> throw new IllegalArgumentException("未知的审批决策类型: " + decision);
        }
    }

    /** 续跑结果：true=流正常结束并回填 EXECUTED，false=再次挂起或异常终止。 */
    public void recordResumeOutcome(boolean success) {
        if (success) {
            resumeSuccess.increment();
        } else {
            resumeFailed.increment();
        }
    }

    /** 续跑重试次数分布（值 &lt;=0 视为无效样本丢弃，不污染分布）。 */
    public void recordResumeAttempt(int attempt) {
        if (attempt > 0) {
            resumeAttempts.record(attempt);
        }
    }

    /**
     * GRAPH 放行缺 toolCallId、退化为按工具名匹配一次（与工具侧 warn 同源）。
     *
     * <p>调用方是 {@code AggregatedToolCallbackProvider} 的兜底门：只要 id 取不到走了名字匹配
     * 就记一次，不做去重 —— 每一次退化都是一次独立的精度降级事件。
     */
    public void recordToolCallIdMissing() {
        toolCallIdMissing.increment();
    }

    /** 每轮收敛后刷新积压值（各租户 PENDING 数累加）。 */
    public void setPendingBacklog(double count) {
        this.pendingBacklog = count;
    }

    /**
     * 记一次收敛轮次失败：本轮没有产出可信的积压值，{@link #setPendingBacklog} 未被调用，
     * 端点上看到的仍是上一次可信值（或构造期初值 0.0）。
     *
     * <p>调用方是 {@code ToolApprovalConverger} 的三处兜底分支（schema 枚举失败、
     * 单租户统计失败、租户在 sys_tenant 无对应记录）。指标不得反向影响收敛主流程，故本方法不抛异常。
     */
    public void recordConvergeFailure() {
        convergeFailures.increment();
    }

    public double getPendingBacklog() {
        return pendingBacklog;
    }

    /** 记录审批等待时长。
     *
     * <p>{@code requestedAt}/{@code decidedAt} 缺失或时间倒挂（历史数据、时钟回拨）时静默跳过：
     * 指标不得反过来影响决策主流程。
     */
    public void recordWait(String mode, LocalDateTime requestedAt, LocalDateTime decidedAt) {
        if (requestedAt == null || decidedAt == null) {
            return;
        }
        long millis = Duration.between(requestedAt, decidedAt).toMillis();
        if (millis < 0) {
            return;
        }
        // 只记带 mode 标签的序列：全局曲线由 Prometheus 侧 sum() 聚合，代码里不再维护第二份同名 Timer
        waitTimerOf(mode).record(millis, TimeUnit.MILLISECONDS);
    }

    private static Counter createdCounter(MeterRegistry meterRegistry, String mode) {
        return Counter.builder(REQUESTS_CREATED)
                .description("待审批单创建数")
                .tag(TAG_MODE, mode)
                .register(meterRegistry);
    }

    private static Counter decisionCounter(MeterRegistry meterRegistry, String mode, String decision) {
        return Counter.builder(DECISIONS)
                .description("审批决策数")
                .tag(TAG_MODE, mode)
                .tag(TAG_DECISION, decision)
                .register(meterRegistry);
    }

    private static Timer waitTimer(MeterRegistry meterRegistry, String mode) {
        return Timer.builder(WAIT_DURATION)
                .description("审批等待时长（PENDING 落单到决策落地）")
                .tag(TAG_MODE, mode)
                .register(meterRegistry);
    }

    private Timer waitTimerOf(String mode) {
        if (ToolApprovalService.MODE_GRAPH.equals(mode)) {
            return waitGraph;
        }
        if (ToolApprovalService.MODE_SYNC.equals(mode)) {
            return waitSync;
        }
        return waitUnknown;
    }
}
