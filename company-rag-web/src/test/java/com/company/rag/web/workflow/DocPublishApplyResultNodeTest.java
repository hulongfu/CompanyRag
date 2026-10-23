package com.company.rag.web.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.company.rag.common.exception.BizException;
import com.company.rag.document.pipeline.DocumentPipelineService;
import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.workflow.engine.WorkflowKeys;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * {@link DocPublishApplyResultNode} 单元测试（设计 §4.5 / §4.8）。
 *
 * <p>核心契约：本节点<b>只决策分派 + 投递</b>，绝不在此调用 {@code markPublished}（生效由后置段末尾完成）；
 * 通过路径必须「先 markPublishing 再 submitVectorize」；{@code RejectedExecutionException} 原样上抛。</p>
 */
class DocPublishApplyResultNodeTest {

    private static final Long DOCUMENT_ID = 42L;
    private static final Long TENANT_ID = 7L;

    private DocumentPublishService publishService;
    private DocumentPipelineService pipelineService;
    private DocPublishApplyResultNode node;
    private TenantContextSnapshot snapshot;

    @BeforeEach
    void setUp() {
        publishService = mock(DocumentPublishService.class);
        pipelineService = mock(DocumentPipelineService.class);
        node = new DocPublishApplyResultNode(publishService, pipelineService);
        snapshot = TenantContextSnapshot.of(TENANT_ID, "tenant_7");
    }

    private OverAllState state(Object approved, Object taskId) {
        Map<String, Object> data = new HashMap<>();
        data.put(DocPublishKeys.DOCUMENT_ID, DOCUMENT_ID);
        data.put(WorkflowKeys.TENANT_CONTEXT, snapshot);
        if (approved != null) {
            data.put(WorkflowKeys.APPROVED, approved);
        }
        if (taskId != null) {
            data.put(DocPublishKeys.TASK_ID, taskId);
        }
        return new OverAllState(data);
    }

    @Test
    void approved_marksPublishingAndSubmitsVectorize_withoutMarkingPublished() throws Exception {
        UUID taskId = UUID.randomUUID();

        Map<String, Object> delta = node.apply(state(true, taskId.toString()));

        assertThat(delta).containsEntry("publishStatus", DocumentPublishService.PUBLISHING);
        verify(publishService).markPublishing(DOCUMENT_ID, TENANT_ID);
        verify(pipelineService).submitVectorize(taskId, TENANT_ID);
        // 生效已移出本节点：节点内不得出现 markPublished / markRejected
        verify(publishService, never()).markPublished(any(), any());
        verify(publishService, never()).markRejected(any(), any());
    }

    @Test
    void approvedWithCheckpointShapedSnapshotMap_stillResolvesTenantAndPublishes() throws Exception {
        // 跨进程 resume：checkpoint 把 tenantContext 序列化成 JSON，反序列化后是普通 Map 而非快照对象。
        // 若不还原，审批通过的文档会永久卡在 PENDING_APPROVAL（真机端到端实测踩过）。
        UUID taskId = UUID.randomUUID();
        Map<String, Object> data = new HashMap<>();
        data.put(DocPublishKeys.DOCUMENT_ID, DOCUMENT_ID);
        data.put(WorkflowKeys.TENANT_CONTEXT,
                Map.of("tenantId", TENANT_ID.intValue(), "schema", "tenant_7"));
        data.put(WorkflowKeys.APPROVED, true);
        data.put(DocPublishKeys.TASK_ID, taskId.toString());

        node.apply(new OverAllState(data));

        verify(publishService).markPublishing(DOCUMENT_ID, TENANT_ID);
        verify(pipelineService).submitVectorize(taskId, TENANT_ID);
    }

    @Test
    void approvedWhenAlreadyPublished_convergesWithoutMarkPublishing() throws Exception {
        // 真机死锁：决策已生效（发布态已是 PUBLISHED，例如启动补偿重投跑完后置段）时，
        // 再点「通过」会走 markPublishing → 非法迁移 PUBLISHED -> PUBLISHING → resume 失败 →
        // 审批单被回滚 PENDING，此后每次审批必然 500，UI 无任何自救手段。
        // 幂等收敛：目标态已达成即视为本次审批成功，只回 PUBLISHED，不再改状态、不重复投递向量化。
        when(publishService.currentPublishStatus(DOCUMENT_ID, TENANT_ID))
                .thenReturn(DocumentPublishService.PUBLISHED);
        UUID taskId = UUID.randomUUID();

        Map<String, Object> delta = node.apply(state(true, taskId.toString()));

        assertThat(delta).containsEntry("publishStatus", DocumentPublishService.PUBLISHED);
        verify(publishService, never()).markPublishing(any(), any());
        verifyNoInteractions(pipelineService);
    }

    @Test
    void approvedWhenPublishing_stillMarksPublishingIdempotentlyAndSubmitsVectorize() throws Exception {
        // 悬空 PUBLISHING（决策已提交但后置段没跑完）必须照常走：markPublishing 同态幂等，
        // 且要重新投递向量化，否则文档永远卡在 PUBLISHING。
        when(publishService.currentPublishStatus(DOCUMENT_ID, TENANT_ID))
                .thenReturn(DocumentPublishService.PUBLISHING);
        UUID taskId = UUID.randomUUID();

        Map<String, Object> delta = node.apply(state(true, taskId.toString()));

        assertThat(delta).containsEntry("publishStatus", DocumentPublishService.PUBLISHING);
        verify(publishService).markPublishing(DOCUMENT_ID, TENANT_ID);
        verify(pipelineService).submitVectorize(taskId, TENANT_ID);
    }

    @Test
    void approved_marksPublishingBeforeSubmittingVectorize() throws Exception {
        UUID taskId = UUID.randomUUID();
        // 投递时发布态必须已经是 PUBLISHING，否则崩溃窗口内补偿无法按 §4.6 分流识别「生效阶段失败」
        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(publishService, pipelineService);

        node.apply(state(true, taskId.toString()));

        inOrder.verify(publishService).markPublishing(DOCUMENT_ID, TENANT_ID);
        inOrder.verify(pipelineService).submitVectorize(taskId, TENANT_ID);
    }

    @Test
    void rejected_marksRejectedAndNeverSubmitsVectorize() throws Exception {
        Map<String, Object> delta = node.apply(state(false, UUID.randomUUID().toString()));

        assertThat(delta).containsEntry("publishStatus", DocumentPublishService.REJECTED);
        verify(publishService).markRejected(DOCUMENT_ID, TENANT_ID);
        verifyNoInteractions(pipelineService);
        verify(publishService, never()).markPublishing(any(), any());
    }

    @Test
    void missingApproved_failsClosedAsRejected() throws Exception {
        Map<String, Object> delta = node.apply(state(null, UUID.randomUUID().toString()));

        assertThat(delta).containsEntry("publishStatus", DocumentPublishService.REJECTED);
        verify(publishService).markRejected(DOCUMENT_ID, TENANT_ID);
        verifyNoInteractions(pipelineService);
    }

    @Test
    void approvedWithoutTaskId_throwsAndLeavesPublishStatusUntouched() {
        assertThatThrownBy(() -> node.apply(state(true, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("pipelineTaskId");
        // fail-closed 必须是「什么都没改」地失败：不能先置 PUBLISHING 再抛，否则文档卡死在无补偿线索的中间态
        verify(publishService, never()).markPublishing(any(), any());
        verifyNoInteractions(pipelineService);
    }

    @Test
    void approvedWithMalformedTaskId_throwsBizException() {
        assertThatThrownBy(() -> node.apply(state(true, "not-a-uuid")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("not-a-uuid");
        verifyNoInteractions(pipelineService);
    }

    @Test
    void missingDocumentId_throwsBeforeTouchingAnyService() {
        Map<String, Object> data = new HashMap<>();
        data.put(WorkflowKeys.TENANT_CONTEXT, snapshot);
        data.put(WorkflowKeys.APPROVED, true);

        assertThatThrownBy(() -> node.apply(new OverAllState(data)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("documentId");
        verifyNoInteractions(publishService);
        verifyNoInteractions(pipelineService);
    }

    @Test
    void missingTenantSnapshot_throwsIllegalStateAndTouchesNothing() {
        Map<String, Object> data = new HashMap<>();
        data.put(DocPublishKeys.DOCUMENT_ID, DOCUMENT_ID);
        data.put(WorkflowKeys.APPROVED, true);
        data.put(DocPublishKeys.TASK_ID, UUID.randomUUID().toString());

        // 缺快照说明不是经 WorkflowInstanceService.start 启动的，必须 fail-fast 而非落到默认 schema
        assertThatThrownBy(() -> node.apply(new OverAllState(data)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing tenant context snapshot");
        verifyNoInteractions(publishService);
        verifyNoInteractions(pipelineService);
    }

    @Test
    void rejectedExecution_propagatesWithoutSwallowing() throws Exception {
        UUID taskId = UUID.randomUUID();
        doThrow(new RejectedExecutionException("queue full"))
                .when(pipelineService).submitVectorize(eq(taskId), eq(TENANT_ID));

        // R10：入队失败必须原样上抛，让上层感知（发布态停留 PUBLISHING，由补偿 §4.6 直连重投）
        assertThatThrownBy(() -> node.apply(state(true, taskId.toString())))
                .isInstanceOf(RejectedExecutionException.class)
                .hasMessageContaining("queue full");

        ArgumentCaptor<Long> tenantCaptor = ArgumentCaptor.forClass(Long.class);
        verify(publishService).markPublishing(eq(DOCUMENT_ID), tenantCaptor.capture());
        assertThat(tenantCaptor.getValue()).isEqualTo(TENANT_ID);
    }

    @Test
    void nodeId_isApplyResult() {
        assertThat(node.nodeId()).isEqualTo(DocPublishNodes.APPLY);
    }
}
