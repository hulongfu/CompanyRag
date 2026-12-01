package com.company.rag.document.pipeline;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.company.rag.common.event.DocumentChunkReadyEvent;
import com.company.rag.document.entity.Document;
import com.company.rag.document.mapper.DocumentMapper;
import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 管道模板两段分流的单测：审批开关决定前置段是否挂起，两种路径都必须写权威发布态。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PipelineStepExecutorTemplateTest {

    private static final Long TENANT_ID = 7L;
    private static final Long DOC_ID = 100L;
    private static final String SCHEMA = "tenant_x";

    @Mock
    private DocumentMapper documentMapper;
    @Mock
    private DocumentPipelineStateMapper stateMapper;
    @Mock
    private DocumentPipelineRecover recover;
    @Mock
    private JdbcTemplate jdbcTemplate;
    @Mock
    private ParseStepFileRef parseStep;
    @Mock
    private ChunkStep chunkStep;
    @Mock
    private IngestStep ingestStep;
    @Mock
    private VectorizeStep vectorizeStep;
    @Mock
    private DocumentPublishService publishService;
    @Mock
    private ApplicationEventPublisher eventPublisher;

    private PipelineStepExecutorTemplate template;
    private SimpleMeterRegistry meterRegistry;
    private DocumentPipelineMetrics metrics;
    private final UUID taskId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        when(parseStep.name()).thenReturn("PARSE");
        when(chunkStep.name()).thenReturn("CHUNK");
        when(ingestStep.name()).thenReturn("INGEST");
        when(vectorizeStep.name()).thenReturn("VECTORIZE");
        // metrics 构造期会调每个步骤的 name()，故必须排在 stub 之后（否则 Micrometer 对 null 标签值抛 NPE）
        // registry 每用例新建（JUnit 5 每用例新实例），避免计数跨用例串味
        meterRegistry = new SimpleMeterRegistry();
        metrics = new DocumentPipelineMetrics(meterRegistry,
                List.of(parseStep, chunkStep, ingestStep, vectorizeStep));
        template = new PipelineStepExecutorTemplate(stateMapper, documentMapper, recover, jdbcTemplate,
                parseStep, chunkStep, ingestStep, vectorizeStep, publishService, eventPublisher, metrics);
        // fail-closed 双校验放行：ThreadLocal 与 current_schema() 都等于期望 schema
        when(jdbcTemplate.queryForObject("SELECT current_schema()", String.class)).thenReturn(SCHEMA);
        when(stateMapper.selectById(any())).thenReturn(null);
        // 重试包装透传：直接执行 action，模拟一次成功
        when(recover.executeWithRetry(anyString(), anyBoolean(), any())).thenAnswer(inv ->
                ((Supplier<?>) inv.getArgument(2)).get());
    }

    private PipelineTask task() {
        return PipelineTask.builder()
                .taskId(taskId).documentId(DOC_ID).tenantId(TENANT_ID)
                .expectedSchema(SCHEMA).fileRef("/tmp/x.pdf").fileName("x.pdf")
                .tenantSnapshot(TenantContextSnapshot.of(TENANT_ID, SCHEMA))
                .build();
    }

    /** 按 status 过滤状态落库记录。 */
    private List<DocumentPipelineState> statesWith(PipelineStatus status) {
        ArgumentCaptor<DocumentPipelineState> captor = ArgumentCaptor.forClass(DocumentPipelineState.class);
        verify(stateMapper, org.mockito.Mockito.atLeastOnce()).updateById(captor.capture());
        return captor.getAllValues().stream()
                .filter(s -> status.name().equals(s.getStatus()))
                .toList();
    }

    @Test
    void approvalDisabledShouldRunAllFourStepsAndMarkPublished() {
        template.setApprovalEnabled(false);

        template.processTask(task());

        verify(vectorizeStep).execute(any(PipelineTask.class));
        assertThat(statesWith(PipelineStatus.SUCCESS)).hasSize(1);
        verify(publishService).markPublished(DOC_ID, TENANT_ID);
        verify(publishService, never()).markPendingApproval(any(), any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void approvalEnabledShouldStopAfterPreFlowAndHandToApproval() {
        template.setApprovalEnabled(true);

        template.processTask(task());

        // 前置段执行、后置向量化零调用
        verify(ingestStep).execute(any(PipelineTask.class));
        verify(vectorizeStep, never()).execute(any(PipelineTask.class));

        // 顺序：pushState(PENDING_APPROVAL,"INGEST") → markPendingApproval → 发事件（设计 §4.2）
        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(stateMapper, publishService, eventPublisher);
        inOrder.verify(stateMapper).updateById(
                org.mockito.ArgumentMatchers.<DocumentPipelineState>argThat(
                        s -> PipelineStatus.PENDING_APPROVAL.name().equals(s.getStatus())
                                && "INGEST".equals(s.getStep())));
        inOrder.verify(publishService).markPendingApproval(DOC_ID, TENANT_ID);
        ArgumentCaptor<DocumentChunkReadyEvent> captor =
                ArgumentCaptor.forClass(DocumentChunkReadyEvent.class);
        inOrder.verify(eventPublisher).publishEvent(captor.capture());

        DocumentPipelineState pending = statesWith(PipelineStatus.PENDING_APPROVAL).get(0);
        assertThat(pending.getStep()).isEqualTo("INGEST");
        assertThat(captor.getValue().getTaskId()).isEqualTo(taskId);
        assertThat(captor.getValue().getSchema()).isEqualTo(SCHEMA);

        // 前置段挂起不得写终态、不得上架
        assertThat(statesWith(PipelineStatus.SUCCESS)).isEmpty();
        assertThat(statesWith(PipelineStatus.FAILED)).isEmpty();
        verify(publishService, never()).markPublished(any(), any());
    }

    @Test
    void approvalEnabledPreFlowFailureShouldFailWithoutApprovalHandoff() {
        template.setApprovalEnabled(true);
        org.mockito.Mockito.doThrow(new IllegalStateException("切分炸了"))
                .when(chunkStep).execute(any(PipelineTask.class));

        template.processTask(task());

        DocumentPipelineState failed = statesWith(PipelineStatus.FAILED).get(0);
        assertThat(failed.getErrorStep()).isEqualTo("CHUNK");
        verify(eventPublisher, never()).publishEvent(any());
        verify(publishService, never()).markPendingApproval(any(), any());
        verify(publishService, never()).markPublished(any(), any());
    }

    /**
     * 不变式：所有 Step 内的 Mapper 调用都必须发生在 {@code snapshot.apply()} 之后，
     * 否则文档表会因租户上下文缺失被 TenantSchemaInterceptor 拒绝（或更糟：静默落到 public）。
     * 用真实 Step 之外的探针把这条时序钉住 —— 一旦有人把 Mapper 调用提到 apply() 之前，本条即失败。
     */
    @Test
    void everyStepExecutesWithTenantContextApplied() {
        template.setApprovalEnabled(false);
        java.util.concurrent.atomic.AtomicInteger probed = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(inv -> {
            assertThat(TenantContext.getSchema()).isEqualTo(SCHEMA);
            assertThat(TenantContext.getTenantId()).isEqualTo(TENANT_ID);
            probed.incrementAndGet();
            return null;
        }).when(chunkStep).execute(any(PipelineTask.class));
        org.mockito.Mockito.doAnswer(inv -> {
            assertThat(TenantContext.getSchema()).isEqualTo(SCHEMA);
            probed.incrementAndGet();
            return null;
        }).when(vectorizeStep).execute(any(PipelineTask.class));

        template.processTask(task());

        assertThat(probed.get()).isEqualTo(2);
    }

    @Test
    void missingSnapshotShouldFailTaskNotThrowToCaller() {
        template.setApprovalEnabled(true);
        PipelineTask broken = PipelineTask.builder()
                .taskId(taskId).documentId(DOC_ID).tenantId(TENANT_ID)
                .expectedSchema(SCHEMA).fileRef("/tmp/x.pdf").fileName("x.pdf")
                .build();

        template.processTask(broken);

        // 快照缺失走 catch → FAILED，不允许把异常抛回线程池吞掉状态
        assertThat(statesWith(PipelineStatus.FAILED)).hasSize(1);
        verify(parseStep, never()).execute(any());
    }

    @Test
    void schemaMismatchShouldFailClosedBeforeAnyStep() {
        template.setApprovalEnabled(true);
        when(jdbcTemplate.queryForObject("SELECT current_schema()", String.class)).thenReturn("other_tenant");

        template.processTask(task());

        assertThat(statesWith(PipelineStatus.FAILED)).hasSize(1);
        verify(parseStep, never()).execute(any());
        verify(publishService, never()).markPendingApproval(any(), any());
    }

    // ---------------- 步骤级 / 任务级指标埋点 ----------------

    private long stepCount(String step, String outcome) {
        Timer timer = meterRegistry.find(DocumentPipelineMetrics.STEP_DURATION)
                .tag("step", step).tag("outcome", outcome).timer();
        assertThat(timer).as("Timer step=%s outcome=%s 应存在", step, outcome).isNotNull();
        return timer.count();
    }

    private double taskCount(String outcome) {
        Counter counter = meterRegistry.find(DocumentPipelineMetrics.TASKS)
                .tag("outcome", outcome).counter();
        assertThat(counter).as("Counter outcome=%s 应存在", outcome).isNotNull();
        return counter.count();
    }

    /**
     * 让 recover 的桩在「一次调用内部」重试，忠实模拟 resilience4j「同一次调用最多 2 次尝试」的语义。
     * 若改成"按 executeWithRetry 被调用次数计数、第 1 次抛"，等于让 CHUNK 那一次调用直接失败并终止整条链路，
     * 既测不出"重试后成功仍只算 1 个样本"，还会连带打红 happy-path 断言。
     */
    private void stubRetryWithTwoAttemptsForChunk() {
        when(recover.executeWithRetry(eq("CHUNK"), anyBoolean(), any())).thenAnswer(inv -> {
            Supplier<?> action = inv.getArgument(2);
            for (int attempt = 1; ; attempt++) {
                try {
                    return action.get();
                } catch (RuntimeException e) {
                    if (attempt >= 2) {
                        throw e;
                    }
                }
            }
        });
    }

    @Test
    void happyPathNoApprovalRecordsFourSuccessStepsAndOneSuccessTask() {
        template.setApprovalEnabled(false);

        template.processTask(task());

        for (String step : List.of("PARSE", "CHUNK", "INGEST", "VECTORIZE")) {
            assertThat(stepCount(step, "success")).as("步骤 %s 应记 1 次 success", step).isEqualTo(1L);
            assertThat(stepCount(step, "failed")).as("步骤 %s 不应记 failed", step).isZero();
        }
        assertThat(taskCount("success")).isEqualTo(1.0);
        assertThat(taskCount("failed")).isZero();
    }

    @Test
    void retrySucceedingOnSecondAttemptMustCountAsSingleSuccessStep() {
        template.setApprovalEnabled(false);
        stubRetryWithTwoAttemptsForChunk();
        doThrow(new IllegalStateException("首次尝试失败")).doNothing().when(chunkStep).execute(any());

        template.processTask(task());

        assertThat(stepCount("CHUNK", "success")).isEqualTo(1L);
        assertThat(stepCount("CHUNK", "failed")).isZero();
    }

    @Test
    void exhaustedRetryMustCountAsSingleFailedStep() {
        template.setApprovalEnabled(false);
        stubRetryWithTwoAttemptsForChunk();
        doThrow(new IllegalStateException("每次都失败")).when(chunkStep).execute(any());

        template.processTask(task());

        assertThat(stepCount("CHUNK", "failed")).isEqualTo(1L);
        assertThat(stepCount("CHUNK", "success")).isZero();
    }

    @Test
    void deleteRaceMustRecordAbortedNotFailed() {
        template.setApprovalEnabled(false);
        doThrow(new PipelineNotFoundAfterDelete("文档已删除")).when(parseStep).execute(any());

        template.processTask(task());

        assertThat(stepCount("PARSE", "aborted")).isEqualTo(1L);
        assertThat(stepCount("PARSE", "failed")).isZero();
        assertThat(taskCount("aborted")).isEqualTo(1.0);
        assertThat(taskCount("failed")).isZero();
    }

    @Test
    void postFlowFailureMustRecordFailedTaskAndRethrow() {
        doThrow(new IllegalStateException("向量化失败")).when(vectorizeStep).execute(any());

        assertThatThrownBy(() -> template.processPostFlow(task()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("向量化失败");

        assertThat(taskCount("failed")).isEqualTo(1.0);
        assertThat(taskCount("success")).isZero();
    }

    /**
     * 与 5b 拆成两个方法：registry 虽是每用例新建，但拆开后失败原因（免审段 / 后置段）在报告里可直接区分，
     * 也避免后续有人把两个场景合进一个方法导致 tasks{failed} 累加到 2 而误判。
     */
    @Test
    void markPublishedFailureInNoApprovalModeMustNotRecordSuccessTask() {
        template.setApprovalEnabled(false);
        doThrow(new IllegalStateException("上架失败")).when(publishService).markPublished(DOC_ID, TENANT_ID);

        template.processTask(task());

        assertThat(taskCount("success")).isZero();
        assertThat(taskCount("failed")).isEqualTo(1.0);
    }

    @Test
    void markPublishedFailureInPostFlowMustNotRecordSuccessTask() {
        doThrow(new IllegalStateException("上架失败")).when(publishService).markPublished(DOC_ID, TENANT_ID);

        assertThatThrownBy(() -> template.processPostFlow(task()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("上架失败");

        assertThat(taskCount("success")).isZero();
        assertThat(taskCount("failed")).isEqualTo(1.0);
    }

    /**
     * 补跑成功后必须清空 error_step/error_msg：updateById 跳过 null 字段，
     * 只清实体会让 /api/document/status 继续返回上一轮熔断错误（前端显示「已完成但报错」）。
     */
    @Test
    void successMustClearResidualErrorColumns() {
        template.processPostFlow(task());

        // 断言清空语句被下发且带 error_step / error_msg 两列
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper.class);
        verify(stateMapper, org.mockito.Mockito.atLeastOnce()).update(any(), captor.capture());
        String sqlSet = captor.getAllValues().stream()
                .map(w -> w.getSqlSet())
                .filter(java.util.Objects::nonNull)
                .reduce("", String::concat);
        assertThat(sqlSet).contains("error_step").contains("error_msg");
    }

    /** 失败时同步 rag_document.status=-1 与 error_msg，且不得触碰权威发布态（修 S2/S3）。 */
    @Test
    void failShouldWriteDocStatusMinusOneAndErrorMessage() {
        template.setApprovalEnabled(false);
        doThrow(new IllegalStateException("向量化失败: secret/path/detail"))
                .when(vectorizeStep).execute(any());

        template.processTask(task());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<UpdateWrapper<Document>> cap = ArgumentCaptor.forClass(UpdateWrapper.class);
        verify(documentMapper).update(org.mockito.ArgumentMatchers.<Document>isNull(), cap.capture());
        String sqlSet = cap.getValue().getSqlSet();
        assertThat(sqlSet).contains("status").contains("error_msg").contains("update_time");
        assertThat(cap.getValue().getParamNameValuePairs().values())
                .anySatisfy(v -> assertThat(String.valueOf(v)).contains("向量化失败"));
        assertThat(sqlSet).doesNotContain("publish_status");
    }

    /** 成功时显式清空 rag_document.error_msg，避免补跑成功后残留旧错误（修 S2）。 */
    @Test
    void successShouldClearDocErrorMsg() {
        template.setApprovalEnabled(false);

        template.processTask(task());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<UpdateWrapper<Document>> cap = ArgumentCaptor.forClass(UpdateWrapper.class);
        verify(documentMapper).update(org.mockito.ArgumentMatchers.<Document>isNull(), cap.capture());
        String sqlSet = cap.getValue().getSqlSet();
        assertThat(sqlSet).contains("status").contains("error_msg").contains("update_time");
        assertThat(cap.getValue().getParamNameValuePairs().values())
                .anySatisfy(v -> assertThat(v).isEqualTo(2));
        assertThat(cap.getValue().getParamNameValuePairs().values()).anySatisfy(v -> assertThat(v).isNull());
        assertThat(sqlSet).doesNotContain("publish_status");
    }

    /** 失败路径不得清空错误列：否则失败原因会被随后的状态推进抹掉。 */
    @Test
    void failureMustNotClearErrorColumns() {
        doThrow(new IllegalStateException("向量化失败")).when(vectorizeStep).execute(any());

        assertThatThrownBy(() -> template.processPostFlow(task()))
                .isInstanceOf(IllegalStateException.class);

        ArgumentCaptor<DocumentPipelineState> captor = ArgumentCaptor.forClass(DocumentPipelineState.class);
        verify(stateMapper, org.mockito.Mockito.atLeastOnce()).updateById(captor.capture());
        DocumentPipelineState failed = captor.getAllValues().stream()
                .filter(s -> PipelineStatus.FAILED.name().equals(s.getStatus()))
                .findFirst().orElseThrow();
        assertThat(failed.getErrorStep()).isEqualTo("VECTORIZE");
        assertThat(failed.getErrorMsg()).isEqualTo("向量化失败");
    }
}
