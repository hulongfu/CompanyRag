package com.company.rag.agent.approve;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ToolApprovalMetrics} 在<b>真实 Prometheus 注册器</b>下的序列自检。
 *
 * <p>为什么必须用 {@link PrometheusMeterRegistry} 而不是 {@code SimpleMeterRegistry}：
 * runbook 6.1 第 10 条的缺陷（{@code agent.approval.wait.duration} 带 {@code mode} 标签的
 * Timer 全部注册失败）在 SimpleMeterRegistry 上<b>结构上不可能被发现</b> —— 后者允许同名
 * meter 使用不同标签集，而 Prometheus 客户端会直接丢弃冲突序列。既有指标测试全用
 * SimpleMeterRegistry，因此该缺陷只在真机启动日志里以一条 WARN 暴露。
 *
 * <p>本测试断言的是「{@code /actuator/prometheus} 抓到的文本」，与 Prometheus 实际采集内容同源，
 * 故能真正把「序列被丢弃」这种形态拦成红灯。
 */
class ToolApprovalMetricsPrometheusTest {

    /** 与 application.yml 的 management.metrics.tags.application 同形：生产会给所有序列加 application 标签 */
    private static final String APPLICATION_TAG = "application=\"company-rag\"";

    private PrometheusMeterRegistry registry;
    private ToolApprovalMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        registry.config().commonTags("application", "company-rag");
        metrics = new ToolApprovalMetrics(registry);
    }

    @AfterEach
    void tearDown() {
        registry.close();
    }

    /** 抓端点文本，返回 agent_approval_wait_duration_seconds 家族的全部样本行（不含 # 注释行）。 */
    private List<String> waitSamples() {
        return registry.scrape().lines()
                .filter(line -> line.startsWith("agent_approval_wait_duration_seconds"))
                .collect(Collectors.toList());
    }

    @Test
    void waitDuration_exposesModeLabelledSeriesOnPrometheusEndpoint() {
        // 缺陷形态：无标签 waitTotal 先注册，三个带 mode 标签的 Timer 被 Prometheus 丢弃，
        // 端点上只剩 agent_approval_wait_duration_seconds_count{application="company-rag"}。
        // 这里逐条要求三个 mode 序列真实存在（预注册，零流量也必须在）。
        List<String> samples = waitSamples();
        assertTrue(samples.stream().anyMatch(l -> l.startsWith("agent_approval_wait_duration_seconds_count{")
                        && l.contains(APPLICATION_TAG) && l.contains("mode=\"SYNC\"")),
                "SYNC 等待时长序列缺失，端点实际内容=" + samples);
        assertTrue(samples.stream().anyMatch(l -> l.startsWith("agent_approval_wait_duration_seconds_count{")
                        && l.contains(APPLICATION_TAG) && l.contains("mode=\"GRAPH\"")),
                "GRAPH 等待时长序列缺失，端点实际内容=" + samples);
        assertTrue(samples.stream().anyMatch(l -> l.startsWith("agent_approval_wait_duration_seconds_count{")
                        && l.contains(APPLICATION_TAG) && l.contains("mode=\"unknown\"")),
                "unknown 等待时长序列缺失，端点实际内容=" + samples);
    }

    @Test
    void waitDuration_hasNoLabelSetCollision_familyIsUniformlyModeLabelled() {
        // 同名 meter 混用「有 mode」与「无 mode」两种标签集是本缺陷的根因。
        // 断言家族内不存在无 mode 标签的序列：一旦出现，Prometheus 侧要么丢弃带标签序列，
        // 要么把规则里的裸序列语义悄悄改掉。
        List<String> samples = waitSamples();
        assertTrue(!samples.isEmpty(), "wait_duration 家族一条序列都没有，说明注册整体失败");
        List<String> withoutMode = samples.stream()
                .filter(l -> l.contains(APPLICATION_TAG) && !l.contains("mode="))
                .collect(Collectors.toList());
        assertEquals(List.of(), withoutMode, "存在无 mode 标签的同名序列，会与带标签序列冲突：" + withoutMode);
    }

    @Test
    void recordWait_routesSampleToModeLabelledSeriesOnly() {
        LocalDateTime requestedAt = LocalDateTime.now().minusSeconds(30);
        LocalDateTime decidedAt = LocalDateTime.now();

        metrics.recordWait(ToolApprovalService.MODE_GRAPH, requestedAt, decidedAt);

        // 样本必须落到 mode="GRAPH" 序列上；若落到了无标签序列，说明双轨注册又回来了
        assertEquals(1.0, sumCountOfMode("GRAPH"), "GRAPH 序列未收到等待时长样本");
        assertEquals(0.0, sumCountOfMode("SYNC"), "SYNC 序列不应收到 GRAPH 通道的样本");
    }

    /** 从端点文本读指定 mode 的 _count 值（跨 quantile 行只取 _count 行，避免重复计入）。 */
    private double sumCountOfMode(String mode) {
        Pattern pattern = Pattern.compile(
                "^agent_approval_wait_duration_seconds_count\\{[^}]*mode=\"" + mode + "\"[^}]*}\\s+([0-9.Ee+-]+)");
        double total = 0.0;
        for (String line : waitSamples()) {
            Matcher matcher = pattern.matcher(line);
            if (matcher.find()) {
                total += Double.parseDouble(matcher.group(1));
            }
        }
        return total;
    }

    // ---------- 积压可信性信号（§46） ----------

    @Test
    void convergeFailures_exposesZeroValuedSeriesOnPrometheusEndpointBeforeAnyFailure() {
        // prometheus-rules.yml 的 CompanyRagApprovalBacklogUnknown 直接引用该名字，且靠 rate() 求值。
        // promtool check rules 查不出「指标名写错 / 序列压根没暴露」，只有端点文本能证明它对得上。
        // 必须是**零流量就存在**的 0 值序列：Counter 若等第一次失败才注册，rate() 在故障初期拿不到
        // 0 基线，恰恰在最需要告警的时刻算不出结果。
        assertTrue(exposedConvergeFailures().stream()
                        .anyMatch(l -> l.contains(APPLICATION_TAG) && l.endsWith(" 0.0")),
                "收敛失败计数序列未在零流量时暴露为 0，端点实际内容=" + exposedConvergeFailures());
    }

    @Test
    void recordConvergeFailure_incrementsTheSameExposedSeries() {
        metrics.recordConvergeFailure();

        // 断言的是端点文本而不是内存对象：规则读的是文本，只有文本转 1 才说明规则真能看到增长
        assertTrue(exposedConvergeFailures().stream()
                        .anyMatch(l -> l.contains(APPLICATION_TAG) && l.endsWith(" 1.0")),
                "recordConvergeFailure 未反映到端点文本，实际内容=" + exposedConvergeFailures());
    }

    /**
     * 抓端点文本，返回 {@code agent_approval_converge_failures_total} 家族的样本行。
     *
     * <p>客户端输出的数值形态是 {@code 0.0} / {@code 1.0}（带小数点），断言时必须按该形态匹配。
     */
    private List<String> exposedConvergeFailures() {
        return registry.scrape().lines()
                .filter(line -> line.startsWith("agent_approval_converge_failures_total"))
                .collect(Collectors.toList());
    }
}
