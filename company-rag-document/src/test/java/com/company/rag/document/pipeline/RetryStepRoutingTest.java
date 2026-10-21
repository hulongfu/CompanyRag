package com.company.rag.document.pipeline;

import com.company.rag.document.entity.Document;
import com.company.rag.document.mapper.DocumentMapper;
import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.tenant.context.TenantContextSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * retryStep 分流（D10）：生效阶段失败只重放后置段；全流程重放前断言发布态防倒流。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RetryStepRoutingTest {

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
    private DocumentPipelineProcessor processor;
    @Mock
    private DocumentPublishService publishService;

    private DocumentPipelineServiceImpl service;
    private final UUID taskId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new DocumentPipelineServiceImpl(documentMapper, stateMapper, executor, processor, publishService);
        TenantContextSnapshot.of(TENANT_ID, SCHEMA).apply();
        Document doc = new Document();
        doc.setId(DOC_ID);
        doc.setFilePath("/tmp/x.pdf");
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc);
    }

    private DocumentPipelineState failedState(String errorStep) {
        DocumentPipelineState s = new DocumentPipelineState();
        s.setTaskId(taskId);
        s.setDocumentId(DOC_ID);
        s.setTenantId(TENANT_ID);
        s.setStatus(PipelineStatus.FAILED.name());
        s.setStep(errorStep);
        s.setErrorStep(errorStep);
        return s;
    }

    @Test
    void vectorizeFailureWithPublishingShouldOnlyReplayPostFlow() {
        when(stateMapper.selectOne(any())).thenReturn(failedState("VECTORIZE"));
        when(publishService.currentPublishStatus(DOC_ID, TENANT_ID)).thenReturn(DocumentPublishService.PUBLISHING);

        service.retryStep(taskId, TENANT_ID);

        // 只走后置段投递，绝不全流程重放（否则重复建审批单 + 发布态倒流）
        verify(executor).submitPostFlow(eq(taskId), eq(TENANT_ID), any(TenantContextSnapshot.class));
        verify(executor, never()).submit(any(PipelineTask.class));
    }

    @Test
    void preFlowFailureWithNoneShouldReplayFullPipeline() {
        when(stateMapper.selectOne(any())).thenReturn(failedState("PARSE"));
        when(publishService.currentPublishStatus(DOC_ID, TENANT_ID)).thenReturn(DocumentPublishService.NONE);

        service.retryStep(taskId, TENANT_ID);

        verify(executor).submit(any(PipelineTask.class));
        verify(executor, never()).submitPostFlow(any(), any(), any());
    }

    @Test
    void chunkFailureWithPublishedShouldThrow() {
        when(stateMapper.selectOne(any())).thenReturn(failedState("CHUNK"));
        when(publishService.currentPublishStatus(DOC_ID, TENANT_ID)).thenReturn(DocumentPublishService.PUBLISHED);

        assertThatThrownBy(() -> service.retryStep(taskId, TENANT_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不允许全流程重放");
        verify(executor, never()).submit(any(PipelineTask.class));
    }

    @Test
    void vectorizeFailureWithoutPublishingShouldReplayFullPipeline() {
        // 免审模式向量化失败：发布态 NONE，不在后置段分流条件内，走原全流程重放
        when(stateMapper.selectOne(any())).thenReturn(failedState("VECTORIZE"));
        when(publishService.currentPublishStatus(DOC_ID, TENANT_ID)).thenReturn(DocumentPublishService.NONE);

        service.retryStep(taskId, TENANT_ID);

        verify(executor).submit(any(PipelineTask.class));
        verify(executor, never()).submitPostFlow(any(), any(), any());
    }
}
