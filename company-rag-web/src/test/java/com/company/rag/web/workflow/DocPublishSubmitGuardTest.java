package com.company.rag.web.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.company.rag.common.exception.BizException;
import com.company.rag.document.pipeline.DocumentPipelineService;
import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.service.WorkflowInstanceService;
import com.company.rag.workflow.service.WorkflowResult;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * {@link DocPublishSubmitGuard} 单元测试（设计 §4.7 送审公共校验）。
 *
 * <p>关键契约：幂等命中绝不重复起流程；硬校验不通过时状态与流程都不动；
 * 起流程前发布态必须已落 PENDING_APPROVAL（否则出现「有审批单但发布态是 NONE」的窗口）。</p>
 */
class DocPublishSubmitGuardTest {

    private static final Long DOCUMENT_ID = 100L;
    private static final Long TENANT_ID = 7L;

    private DocumentPublishService publishService;
    private WorkflowApprovalTaskMapper taskMapper;
    private WorkflowInstanceService instanceService;
    private com.company.rag.document.pipeline.DocumentPipelineService pipelineService;
    private DocPublishSubmitGuard guard;

    @BeforeEach
    void setUp() {
        publishService = mock(DocumentPublishService.class);
        taskMapper = mock(WorkflowApprovalTaskMapper.class);
        instanceService = mock(WorkflowInstanceService.class);
        pipelineService = mock(com.company.rag.document.pipeline.DocumentPipelineService.class);
        guard = new DocPublishSubmitGuard(publishService, taskMapper, instanceService, pipelineService);
    }

    @Test
    @SuppressWarnings("unchecked")
    void happyPath_marksPendingApprovalThenStartsGraph_withDocumentAndTaskId() {
        UUID taskId = UUID.randomUUID();
        when(publishService.isInFlightOrPublished(DOCUMENT_ID, TENANT_ID)).thenReturn(false);
        when(taskMapper.countInFlightByDocumentId(DOCUMENT_ID)).thenReturn(0L);
        when(instanceService.start(eq(DocPublishWorkflowConfig.GRAPH_ID), any(Map.class)))
                .thenReturn(WorkflowResult.interrupted(555L, DocPublishNodes.GATE, 999L));

        DocPublishSubmitGuard.SubmitOutcome outcome = guard.submit(DOCUMENT_ID, TENANT_ID, taskId);

        assertThat(outcome.started()).isTrue();
        assertThat(outcome.instanceId()).isEqualTo(555L);
        assertThat(outcome.approvalTaskId()).isEqualTo(999L);
        assertThat(outcome.publishStatus()).isEqualTo(DocumentPublishService.PENDING_APPROVAL);

        ArgumentCaptor<Map<String, Object>> stateCaptor = ArgumentCaptor.forClass(Map.class);
        verify(instanceService).start(eq(DocPublishWorkflowConfig.GRAPH_ID), stateCaptor.capture());
        assertThat(stateCaptor.getValue())
                .containsEntry(DocPublishKeys.DOCUMENT_ID, DOCUMENT_ID)
                .containsEntry(DocPublishKeys.TASK_ID, taskId.toString());

        // 顺序契约：先落发布态，再起流程
        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(publishService, instanceService);
        inOrder.verify(publishService).markPendingApproval(DOCUMENT_ID, TENANT_ID);
        inOrder.verify(instanceService).start(anyString(), any(Map.class));
    }

    @Test
    void alreadyInFlight_returnsIdempotent_andNeverStartsGraph() {
        when(publishService.isInFlightOrPublished(DOCUMENT_ID, TENANT_ID)).thenReturn(false);
        when(taskMapper.countInFlightByDocumentId(DOCUMENT_ID)).thenReturn(1L);

        DocPublishSubmitGuard.SubmitOutcome outcome =
                guard.submit(DOCUMENT_ID, TENANT_ID, UUID.randomUUID());

        assertThat(outcome.started()).isFalse();
        assertThat(outcome.publishStatus()).isEqualTo(DocumentPublishService.PENDING_APPROVAL);
        verifyNoInteractions(instanceService);
        // 有在途单但发布态还在白名单内：把发布态对齐为待审批，避免文档「无单可审又未发布」
        verify(publishService).markPendingApproval(DOCUMENT_ID, TENANT_ID);
    }

    @Test
    void inFlightCountNull_isTreatedAsNoTicket_andStartsGraph() {
        UUID taskId = UUID.randomUUID();
        when(publishService.isInFlightOrPublished(DOCUMENT_ID, TENANT_ID)).thenReturn(false);
        when(taskMapper.countInFlightByDocumentId(DOCUMENT_ID)).thenReturn(null);
        when(instanceService.start(anyString(), any(Map.class)))
                .thenReturn(WorkflowResult.interrupted(1L, DocPublishNodes.GATE, 2L));

        DocPublishSubmitGuard.SubmitOutcome outcome = guard.submit(DOCUMENT_ID, TENANT_ID, taskId);

        // null 只会在极端情况下出现（COUNT 聚合正常返回 0），按「无在途单」处理而非 NPE
        assertThat(outcome.started()).isTrue();
    }

    @Test
    void alreadyEffective_returnsCurrentStatus_andTouchesNothingElse() {
        when(publishService.isInFlightOrPublished(DOCUMENT_ID, TENANT_ID)).thenReturn(true);
        when(publishService.currentPublishStatus(DOCUMENT_ID, TENANT_ID))
                .thenReturn(DocumentPublishService.PUBLISHED);

        DocPublishSubmitGuard.SubmitOutcome outcome =
                guard.submit(DOCUMENT_ID, TENANT_ID, UUID.randomUUID());

        assertThat(outcome.started()).isFalse();
        assertThat(outcome.publishStatus()).isEqualTo(DocumentPublishService.PUBLISHED);
        verify(publishService, never()).requirePublishable(anyLong(), anyLong());
        verify(publishService, never()).markPendingApproval(anyLong(), anyLong());
        verifyNoInteractions(taskMapper);
        verifyNoInteractions(instanceService);
    }

    @Test
    void requirePublishableFails_propagatesAndNeverStartsGraph() {
        when(publishService.isInFlightOrPublished(DOCUMENT_ID, TENANT_ID)).thenReturn(false);
        when(publishService.requirePublishable(DOCUMENT_ID, TENANT_ID))
                .thenThrow(new BizException("chunk 未就绪"));

        assertThatThrownBy(() -> guard.submit(DOCUMENT_ID, TENANT_ID, UUID.randomUUID()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("chunk 未就绪");

        verifyNoInteractions(taskMapper);
        verifyNoInteractions(instanceService);
        verify(publishService, never()).markPendingApproval(anyLong(), anyLong());
    }

    @Test
    void graphStartFails_leavesPendingApprovalStatusForCompensation() {        when(publishService.isInFlightOrPublished(DOCUMENT_ID, TENANT_ID)).thenReturn(false);
        when(taskMapper.countInFlightByDocumentId(DOCUMENT_ID)).thenReturn(0L);
        when(instanceService.start(anyString(), any(Map.class)))
                .thenThrow(new IllegalStateException("graph not compiled"));

        assertThatThrownBy(() -> guard.submit(DOCUMENT_ID, TENANT_ID, UUID.randomUUID()))
                .isInstanceOf(IllegalStateException.class);

        // 发布态已置 PENDING_APPROVAL：文档不会丢，补偿/人工补送可据此恢复
        verify(publishService).markPendingApproval(DOCUMENT_ID, TENANT_ID);
    }

    @Test
    void startsGraph_resetsPipelineStateBeforeStart() {
        // 下架后重新送审：上一轮管道 state 停在 SUCCESS，必须在起流程前复位，
        // 否则审批通过后 resumeVectorize 必然拒绝，发布态永久卡 PUBLISHING（doc57/58 缺陷）
        UUID taskId = UUID.randomUUID();
        when(publishService.isInFlightOrPublished(DOCUMENT_ID, TENANT_ID)).thenReturn(false);
        when(taskMapper.countInFlightByDocumentId(DOCUMENT_ID)).thenReturn(0L);
        when(instanceService.start(anyString(), any(Map.class)))
                .thenReturn(WorkflowResult.interrupted(1L, DocPublishNodes.GATE, 2L));

        guard.submit(DOCUMENT_ID, TENANT_ID, taskId);

        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(pipelineService, instanceService);
        inOrder.verify(pipelineService).prepareForResubmit(taskId, TENANT_ID);
        inOrder.verify(instanceService).start(anyString(), any(Map.class));
    }

    @Test
    void alreadyInFlight_resetsPipelineStateToo() {
        // 幂等命中（有在途单）同样要复位：上一轮 SUCCESS + 本次补送的场景里
        // state 不会被任何前置段重写，不复位则后置段依旧准入失败
        UUID taskId = UUID.randomUUID();
        when(publishService.isInFlightOrPublished(DOCUMENT_ID, TENANT_ID)).thenReturn(false);
        when(taskMapper.countInFlightByDocumentId(DOCUMENT_ID)).thenReturn(1L);

        guard.submit(DOCUMENT_ID, TENANT_ID, taskId);

        verify(pipelineService).prepareForResubmit(taskId, TENANT_ID);
    }
}
