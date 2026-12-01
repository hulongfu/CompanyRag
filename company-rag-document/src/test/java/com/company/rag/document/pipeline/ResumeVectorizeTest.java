package com.company.rag.document.pipeline;

import com.company.rag.document.entity.Document;
import com.company.rag.document.mapper.DocumentMapper;
import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.tenant.context.TenantContextSnapshot;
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
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 后置段（审批通过后的向量化）单测：准入判据、成功收尾、失败上抛、afterCommit 投递。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ResumeVectorizeTest {

    private static final Long TENANT_ID = 7L;
    private static final Long DOC_ID = 100L;
    private static final String SCHEMA = "tenant_x";

    @Mock
    private DocumentMapper documentMapper;
    @Mock
    private DocumentPipelineStateMapper stateMapper;
    @Mock
    private AsyncDocumentPipelineExecutor executor;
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
    private DocumentPipelineServiceImpl service;
    private final UUID taskId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        when(parseStep.name()).thenReturn("PARSE");
        when(chunkStep.name()).thenReturn("CHUNK");
        when(ingestStep.name()).thenReturn("INGEST");
        when(vectorizeStep.name()).thenReturn("VECTORIZE");
        when(jdbcTemplate.queryForObject("SELECT current_schema()", String.class)).thenReturn(SCHEMA);
        when(recover.executeWithRetry(anyString(), anyBoolean(), any())).thenAnswer(inv ->
                ((Supplier<?>) inv.getArgument(2)).get());
        template = new PipelineStepExecutorTemplate(stateMapper, documentMapper, recover, jdbcTemplate,
                parseStep, chunkStep, ingestStep, vectorizeStep, publishService, eventPublisher,
                new DocumentPipelineMetrics(new SimpleMeterRegistry(),
                        List.of(parseStep, chunkStep, ingestStep, vectorizeStep)));
        // 真实模板作为 processor：service 的准入逻辑与模板执行链路一起验证
        service = new DocumentPipelineServiceImpl(documentMapper, stateMapper, executor, template, publishService);
    }

    private DocumentPipelineState state(PipelineStatus status) {
        DocumentPipelineState s = new DocumentPipelineState();
        s.setTaskId(taskId);
        s.setDocumentId(DOC_ID);
        s.setTenantId(TENANT_ID);
        s.setStatus(status.name());
        s.setStep("INGEST");
        return s;
    }

    private Document doc() {
        Document d = new Document();
        d.setId(DOC_ID);
        d.setTenantId(TENANT_ID);
        d.setFileName("x.pdf");
        d.setFilePath("/tmp/x.pdf");
        return d;
    }

    /** 让 assertFailClosed 通过：快照与 current_schema() 同 schema。 */
    private void withSchemaContext() {
        TenantContextSnapshot snapshot = TenantContextSnapshot.of(TENANT_ID, SCHEMA);
        snapshot.apply();
    }

    @Test
    void resumeFromPendingApprovalShouldVectorizePublishAndMarkPublished() {
        withSchemaContext();
        when(stateMapper.selectById(taskId)).thenReturn(state(PipelineStatus.PENDING_APPROVAL));
        when(stateMapper.selectOne(any())).thenReturn(state(PipelineStatus.PENDING_APPROVAL));
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc());

        PipelineStatus result = service.resumeVectorize(taskId, TENANT_ID);

        assertThat(result).isEqualTo(PipelineStatus.SUCCESS);
        verify(vectorizeStep).execute(any(PipelineTask.class));
        verify(publishService).markPublished(DOC_ID, TENANT_ID);
        ArgumentCaptor<DocumentPipelineState> captor = ArgumentCaptor.forClass(DocumentPipelineState.class);
        verify(stateMapper, org.mockito.Mockito.atLeastOnce()).updateById(captor.capture());
        DocumentPipelineState last = captor.getAllValues().get(captor.getAllValues().size() - 1);
        assertThat(last.getStatus()).isEqualTo(PipelineStatus.SUCCESS.name());
        // success() 写死 step=VECTORIZE（后置段最后一步就是 VECTORIZE），补偿扫描据此分流
        assertThat(last.getStep()).isEqualTo("VECTORIZE");
    }

    @Test
    void resumeFromVectorizingShouldBeAllowedForCompensationReplay() {
        withSchemaContext();
        // 边界：R14 重投时 state 可能停在 VECTORIZING，必须可续跑
        when(stateMapper.selectOne(any())).thenReturn(state(PipelineStatus.VECTORIZING));
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc());

        assertThat(service.resumeVectorize(taskId, TENANT_ID)).isEqualTo(PipelineStatus.SUCCESS);
    }

    @Test
    void prepareForResubmitResetsTerminalStateToPendingApproval() {
        // 下架后重新送审：上一轮 state 停在 SUCCESS，若不复位，审批通过后 resumeVectorize
        // 会因准入不含 SUCCESS 而必然失败，发布态永久卡在 PUBLISHING（doc57/58 线上缺陷）
        when(stateMapper.selectOne(any())).thenReturn(state(PipelineStatus.SUCCESS));

        service.prepareForResubmit(taskId, TENANT_ID);

        ArgumentCaptor<DocumentPipelineState> captor = ArgumentCaptor.forClass(DocumentPipelineState.class);
        verify(stateMapper).updateById(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo(PipelineStatus.PENDING_APPROVAL.name());
    }

    @Test
    void prepareForResubmitResetsFailedStateToo() {
        when(stateMapper.selectOne(any())).thenReturn(state(PipelineStatus.FAILED));

        service.prepareForResubmit(taskId, TENANT_ID);

        ArgumentCaptor<DocumentPipelineState> captor = ArgumentCaptor.forClass(DocumentPipelineState.class);
        verify(stateMapper).updateById(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo(PipelineStatus.PENDING_APPROVAL.name());
        assertThat(captor.getValue().getErrorStep()).isNull();
    }

    @Test
    void prepareForResubmitLeavesNonTerminalStateUntouched() {
        // 非终态（如首轮前置段刚落的 PENDING_APPROVAL）不能动：重复写会刷 update_time，
        // 干扰补偿对「悬空时长」的判断
        when(stateMapper.selectOne(any())).thenReturn(state(PipelineStatus.PENDING_APPROVAL));

        service.prepareForResubmit(taskId, TENANT_ID);

        verify(stateMapper, never()).updateById(any(DocumentPipelineState.class));
    }

    @Test
    void prepareForResubmitWithMissingStateIsNoop() {
        // state 缺失只可能出现在功能上线前的历史文档：送审本身不依赖 state，静默跳过
        when(stateMapper.selectOne(any())).thenReturn(null);

        service.prepareForResubmit(taskId, TENANT_ID);

        verify(stateMapper, never()).updateById(any(DocumentPipelineState.class));
    }

    @Test
    void resumeFromSuccessShouldThrow() {
        withSchemaContext();
        when(stateMapper.selectOne(any())).thenReturn(state(PipelineStatus.SUCCESS));

        assertThatThrownBy(() -> service.resumeVectorize(taskId, TENANT_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("仅待审批/向量化中");
    }

    @Test
    void resumeFromFailedShouldThrowPointingToRetryStep() {
        withSchemaContext();
        when(stateMapper.selectOne(any())).thenReturn(state(PipelineStatus.FAILED));

        assertThatThrownBy(() -> service.resumeVectorize(taskId, TENANT_ID))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void resumeWithMissingStateShouldThrow() {
        withSchemaContext();
        when(stateMapper.selectOne(any())).thenReturn(null);

        assertThatThrownBy(() -> service.resumeVectorize(taskId, TENANT_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不存在");
    }

    @Test
    void vectorizeFailureShouldPersistFailedAndRethrowWithoutPublishing() {
        withSchemaContext();
        when(stateMapper.selectOne(any())).thenReturn(state(PipelineStatus.PENDING_APPROVAL));
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc());
        org.mockito.Mockito.doThrow(new IllegalStateException("embedding 挂了"))
                .when(vectorizeStep).execute(any(PipelineTask.class));

        assertThatThrownBy(() -> service.resumeVectorize(taskId, TENANT_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("embedding 挂了");

        ArgumentCaptor<DocumentPipelineState> captor = ArgumentCaptor.forClass(DocumentPipelineState.class);
        verify(stateMapper, org.mockito.Mockito.atLeastOnce()).updateById(captor.capture());
        DocumentPipelineState failed = captor.getAllValues().stream()
                .filter(s -> PipelineStatus.FAILED.name().equals(s.getStatus()))
                .findFirst().orElseThrow();
        assertThat(failed.getErrorStep()).isEqualTo("VECTORIZE");
        // 生效失败不得上架：publish_status 停在 PUBLISHING 作为可观测标记
        verify(publishService, never()).markPublished(any(), any());
    }

    @Test
    void submitVectorizeWithoutTransactionShouldSubmitImmediately() {
        withSchemaContext();

        service.submitVectorize(taskId, TENANT_ID);

        verify(executor).submitPostFlow(org.mockito.ArgumentMatchers.eq(taskId),
                org.mockito.ArgumentMatchers.eq(TENANT_ID), any(TenantContextSnapshot.class));
    }

    @Test
    void submitVectorizeInsideTransactionShouldDeferUntilAfterCommit() {
        withSchemaContext();
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.submitVectorize(taskId, TENANT_ID);

            // 事务未提交：只注册同步器，绝不投递（否则 pipeline 可能先于 approve 提交看到旧状态）
            verify(executor, never()).submitPostFlow(any(), any(), any());
            List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
            assertThat(syncs).hasSize(1);

            syncs.get(0).afterCommit();
            verify(executor).submitPostFlow(org.mockito.ArgumentMatchers.eq(taskId),
                    org.mockito.ArgumentMatchers.eq(TENANT_ID), any(TenantContextSnapshot.class));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void findTaskIdByDocumentIdShouldReturnLatestOrNull() {
        DocumentPipelineState newer = state(PipelineStatus.SUCCESS);
        // orderByDesc(createTime) 后取第一条：mock 直接返回有序列表
        when(stateMapper.selectList(any())).thenReturn(List.of(newer));
        assertThat(service.findTaskIdByDocumentId(DOC_ID, TENANT_ID)).isEqualTo(newer.getTaskId());

        when(stateMapper.selectList(any())).thenReturn(List.of());
        assertThat(service.findTaskIdByDocumentId(DOC_ID, TENANT_ID)).isNull();
    }
}
