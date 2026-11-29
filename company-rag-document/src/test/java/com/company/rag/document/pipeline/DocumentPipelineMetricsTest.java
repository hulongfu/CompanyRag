package com.company.rag.document.pipeline;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 指标契约单测：家族名、标签键、预注册序列、outcome 取值校验。
 * 这些名字是 Prometheus 告警规则与 {@code scripts/check-alert-metrics.sh} 门禁的唯一契约，写错即静默失效。
 */
class DocumentPipelineMetricsTest {

    private final MeterRegistry registry = new SimpleMeterRegistry();

    private List<DocumentPipelineStep> fourSteps() {
        return List.of(stepNamed("PARSE"), stepNamed("CHUNK"), stepNamed("INGEST"), stepNamed("VECTORIZE"));
    }

    private static DocumentPipelineStep stepNamed(String name) {
        return new DocumentPipelineStep() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public void execute(PipelineTask task) {
                // 不参与本测试
            }
        };
    }

    @Test
    void stepTimerMustExposeContractNameAndTags() {
        new DocumentPipelineMetrics(registry, fourSteps())
                .recordStep("PARSE", DocumentPipelineMetrics.OUTCOME_FAILED, Duration.ofMillis(5));

        assertThat(registry.find(DocumentPipelineMetrics.STEP_DURATION)
                .tag("step", "PARSE").tag("outcome", "failed").timer())
                .isNotNull()
                .extracting(t -> t.count()).isEqualTo(1L);
    }

    @Test
    void abortedMustNotInflateFailed() {
        DocumentPipelineMetrics metrics = new DocumentPipelineMetrics(registry, fourSteps());

        metrics.recordStep("CHUNK", DocumentPipelineMetrics.OUTCOME_ABORTED, Duration.ofMillis(3));
        metrics.recordStep("CHUNK", DocumentPipelineMetrics.OUTCOME_FAILED, Duration.ofMillis(4));

        assertThat(registry.find(DocumentPipelineMetrics.STEP_DURATION)
                .tag("step", "CHUNK").tag("outcome", "aborted").timer())
                .isNotNull()
                .extracting(t -> t.count()).isEqualTo(1L);
        assertThat(registry.find(DocumentPipelineMetrics.STEP_DURATION)
                .tag("step", "CHUNK").tag("outcome", "failed").timer())
                .isNotNull()
                .extracting(t -> t.count()).isEqualTo(1L);
    }

    @Test
    void freshRegistryMustPreRegisterAlertedSeries() {
        new DocumentPipelineMetrics(registry, fourSteps());

        for (String step : List.of("PARSE", "CHUNK", "INGEST", "VECTORIZE")) {
            for (String outcome : List.of(DocumentPipelineMetrics.OUTCOME_SUCCESS,
                    DocumentPipelineMetrics.OUTCOME_FAILED)) {
                assertThat(registry.find(DocumentPipelineMetrics.STEP_DURATION)
                        .tag("step", step).tag("outcome", outcome).timer())
                        .as("预注册步骤序列 step=%s outcome=%s", step, outcome)
                        .isNotNull()
                        .extracting(t -> t.count()).isEqualTo(0L);
            }
        }
        for (String outcome : List.of(DocumentPipelineMetrics.OUTCOME_SUCCESS,
                DocumentPipelineMetrics.OUTCOME_FAILED, DocumentPipelineMetrics.OUTCOME_ABORTED)) {
            assertThat(registry.find(DocumentPipelineMetrics.TASKS)
                    .tag("outcome", outcome).counter())
                    .as("预注册任务序列 outcome=%s", outcome)
                    .isNotNull();
        }
    }

    @Test
    void renamedStepMustBeAutoPreRegistered() {
        new DocumentPipelineMetrics(registry, List.of(stepNamed("NEWSTEP")));

        assertThat(registry.find(DocumentPipelineMetrics.STEP_DURATION)
                .tag("step", "NEWSTEP").tag("outcome", DocumentPipelineMetrics.OUTCOME_SUCCESS).timer())
                .isNotNull()
                .extracting(t -> t.count()).isEqualTo(0L);
        assertThat(registry.find(DocumentPipelineMetrics.STEP_DURATION)
                .tag("step", "NEWSTEP").tag("outcome", DocumentPipelineMetrics.OUTCOME_FAILED).timer())
                .isNotNull()
                .extracting(t -> t.count()).isEqualTo(0L);
    }

    @Test
    void taskCounterMustUseContractFamily() {
        new DocumentPipelineMetrics(registry, fourSteps()).recordTask(DocumentPipelineMetrics.OUTCOME_SUCCESS);

        assertThat(registry.find(DocumentPipelineMetrics.TASKS)
                .tag("outcome", "success").counter())
                .isNotNull()
                .extracting(c -> c.count()).isEqualTo(1.0);
    }

    @Test
    void nullStepNameMustFailFast() {
        assertThatThrownBy(() -> new DocumentPipelineMetrics(registry, List.of(stepNamed(null))))
                .isInstanceOf(NullPointerException.class);

        assertThat(registry.getMeters()).isEmpty();
    }

    @Test
    void unknownOutcomeMustReject() {
        DocumentPipelineMetrics metrics = new DocumentPipelineMetrics(registry, fourSteps());

        assertThatThrownBy(() -> metrics.recordStep("PARSE", "Failed", Duration.ofMillis(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> metrics.recordTask("ok"))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(registry.find(DocumentPipelineMetrics.STEP_DURATION)
                .tag("outcome", "Failed").timer()).isNull();
        assertThat(registry.find(DocumentPipelineMetrics.TASKS)
                .tag("outcome", "ok").counter()).isNull();
    }
}
