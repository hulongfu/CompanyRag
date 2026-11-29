package com.company.rag.document.pipeline;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/**
 * 文档入库主链路（解析 → 切分 → 落库 → 向量化）的可观测性指标。
 *
 * <p><b>口径一：{@code rag_document_pipeline_tasks_total} 是"管道执行次数"，不是文档篇数。</b>
 * 补偿重放（{@code DocumentPipelineCompensation.runPreFlow}）、发布态自愈重投、人工 retryStep
 * 都会让同一篇文档产生多次样本，故该计数<b>不得当文档处理量使用</b>（文档量以 {@code rag_document} 表为准）。</p>
 *
 * <p><b>口径二：两个指标已知不可对账。</b>{@code snapshot == null}、{@code assertFailClosed} 失败、
 * {@code runSteps} 内 {@code pushState} 抛异常三种情况，任务级记 {@code failed} 但<b>没有任何步骤级样本</b>
 * （尚未进入或未走完 {@code runSteps}）。因此 {@code sum(tasks_total) ≠ sum(step_duration_count)} 是设计使然，
 * 禁止后续用"两指标必须相等"写断言或告警。</p>
 *
 * <p><b>口径三：禁止加 {@code tenant} / {@code schema} 标签。</b>租户数无硬上限，序列基数会随租户线性膨胀；
 * 且指标端点（9081 管理端口）不是租户隔离域，一旦"指标里带租户名"成立，后续任何端口暴露策略变更都会变成
 * 信息泄露面。按租户定位请查 {@code document_pipeline_state}（权威源）；确有需求须先单独评审暴露面。</p>
 */
@Component
public class DocumentPipelineMetrics {

    /** 步骤耗时（Prometheus 家族名 rag_document_pipeline_step_duration_seconds） */
    static final String STEP_DURATION = "rag.document.pipeline.step.duration";
    /** 管道任务终态（Prometheus 家族名 rag_document_pipeline_tasks_total） */
    static final String TASKS = "rag.document.pipeline.tasks";

    static final String OUTCOME_SUCCESS = "success";
    static final String OUTCOME_FAILED = "failed";
    static final String OUTCOME_ABORTED = "aborted";

    private static final String TAG_STEP = "step";
    private static final String TAG_OUTCOME = "outcome";

    /** outcome 只允许这三个值：拼错成 "Failed" 会静默新增一条序列、告警分子恒为 0（静默永久失效形态） */
    private static final Set<String> KNOWN_OUTCOMES = Set.of(OUTCOME_SUCCESS, OUTCOME_FAILED, OUTCOME_ABORTED);

    private final MeterRegistry meterRegistry;

    /**
     * 构造期预注册：{@code steps × {success, failed}} 的 Timer 与 {@code {success, failed, aborted}} 的 Counter。
     *
     * <p>预注册是 {@code scripts/check-alert-metrics.sh} exit 3 / exit 4 的唯一防线：Timer 在首次 record 前
     * 不产生序列，若灰度实例上从未真实失败过，告警分子的选择器就找不到样本。</p>
     *
     * <p>步骤名一律遍历注入的 Bean 取 {@code name()}，<b>禁止在本类维护第二份步骤名常量清单</b>——
     * 各 Step 的 {@code name()} 已是唯一事实源，多一份清单就有两处会漂移。</p>
     *
     * <p>{@code aborted} 的 Timer 不预注册：无任何告警引用它，懒创建即可。</p>
     */
    public DocumentPipelineMetrics(MeterRegistry meterRegistry, List<DocumentPipelineStep> steps) {
        this.meterRegistry = meterRegistry;
        // 顺序是硬约束：必须先注册 Timer 再注册 Counter
        for (DocumentPipelineStep step : steps) {
            String name = step.name();
            Timer.builder(STEP_DURATION)
                    .description("文档入库单步耗时（整轮重试的总耗时，不含状态落库）")
                    .tag(TAG_STEP, name)
                    .tag(TAG_OUTCOME, OUTCOME_SUCCESS)
                    .register(meterRegistry);
            Timer.builder(STEP_DURATION)
                    .description("文档入库单步耗时（整轮重试的总耗时，不含状态落库）")
                    .tag(TAG_STEP, name)
                    .tag(TAG_OUTCOME, OUTCOME_FAILED)
                    .register(meterRegistry);
        }
        for (String outcome : List.of(OUTCOME_SUCCESS, OUTCOME_FAILED, OUTCOME_ABORTED)) {
            Counter.builder(TASKS)
                    .description("文档管道执行终态次数（口径为执行次数，含补偿/自愈重放，不是文档篇数）")
                    .tag(TAG_OUTCOME, outcome)
                    .register(meterRegistry);
        }
    }

    /**
     * 记录一次步骤终态。
     *
     * <p>{@code elapsed} 必须是<b>整轮重试的总耗时</b>（计时包在 {@code recover.executeWithRetry} 外层）：
     * 一次"第 2 次尝试成功"只算 1 个 {@code success} 样本。若把计时挪进重试内层，失败率会被重试倍数放大
     * （切分/落库 2 倍、向量化 3 倍），业务失败率漂移成 DB 抖动率。</p>
     *
     * <p>{@code elapsed} <b>不含</b>该步进入前的 {@code pushState} 状态落库耗时（计时起点在 {@code pushState}
     * 之后，避免 DB 抖动污染步骤延迟曲线）。禁止按"每步端到端耗时"解读该曲线。</p>
     */
    public void recordStep(String step, String outcome, Duration elapsed) {
        requireKnownOutcome(outcome);
        Timer.builder(STEP_DURATION)
                .tag(TAG_STEP, step)
                .tag(TAG_OUTCOME, outcome)
                .register(meterRegistry)
                .record(elapsed);
    }

    /** 记录一次管道执行终态。计数单位是"执行次数"，含补偿/自愈重放，不是文档篇数。 */
    public void recordTask(String outcome) {
        requireKnownOutcome(outcome);
        Counter.builder(TASKS)
                .tag(TAG_OUTCOME, outcome)
                .register(meterRegistry)
                .increment();
    }

    private void requireKnownOutcome(String outcome) {
        if (!KNOWN_OUTCOMES.contains(outcome)) {
            throw new IllegalArgumentException("未知的管道步骤终态: " + outcome);
        }
    }
}
