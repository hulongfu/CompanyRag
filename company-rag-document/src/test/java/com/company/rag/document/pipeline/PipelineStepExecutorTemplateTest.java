package com.company.rag.document.pipeline;

import com.company.rag.common.event.DocumentChunkReadyEvent;
import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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
    private final UUID taskId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        template = new PipelineStepExecutorTemplate(stateMapper, recover, jdbcTemplate,
                parseStep, chunkStep, ingestStep, vectorizeStep, publishService, eventPublisher);
        when(parseStep.name()).thenReturn("PARSE");
        when(chunkStep.name()).thenReturn("CHUNK");
        when(ingestStep.name()).thenReturn("INGEST");
        when(vectorizeStep.name()).thenReturn("VECTORIZE");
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
}
