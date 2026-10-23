package com.company.rag.web.workflow;

import com.company.rag.document.pipeline.DocumentPipelineService;
import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.service.WorkflowInstanceService;
import com.company.rag.workflow.service.WorkflowResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

/**
 * 送审入口公共校验（设计 §4.7）：手动补送与前置段自动触发共用同一套规则，避免两条路径语义漂移。
 *
 * <p>去重采用「查在途 PENDING 单 + 数据库部分唯一索引兜底」双层：全仓无分布式锁，
 * 纯「查后插」必然有竞态，最终以 idx_wf_task_pending_doc 为准。</p>
 *
 * <p>调用前提：当前线程已有租户上下文（请求线程或已 apply 快照的管道线程），
 * 底座的 {@code start} 对缺失租户 fail-fast。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocPublishSubmitGuard {

    private final DocumentPublishService publishService;
    private final WorkflowApprovalTaskMapper taskMapper;
    private final WorkflowInstanceService instanceService;
    private final DocumentPipelineService pipelineService;

    /**
     * 校验 + 幂等判定 + 启动流程。
     *
     * @param documentId      待发布文档 ID
     * @param tenantId        租户 ID（显式收敛，用于发布态读写）
     * @param pipelineTaskId  管道任务 ID，审批通过后置段据此续跑向量化
     * @return 送审结果（started=true 表示新起了一个实例；false 表示命中幂等，携带当前发布态）
     */
    public SubmitOutcome submit(Long documentId, Long tenantId, UUID pipelineTaskId) {
        // 1) 幂等：仅「生效中 / 已上架」是真重复。待审批<b>不能</b>算命中——审批模式下前置段会先把
        //    发布态置为 PENDING_APPROVAL 再触发送审，若据此返回则流程永不启动，形成无单死档。
        if (publishService.isInFlightOrPublished(documentId, tenantId)) {
            return SubmitOutcome.idempotent(publishService.currentPublishStatus(documentId, tenantId));
        }
        // 2) 硬校验：存在 + 租户 + 送审白名单 + chunk 就绪（不通过直接抛 BizException）
        publishService.requirePublishable(documentId, tenantId);
        // 复位上一轮遗留的终态管道状态（下架后重新送审等场景）：不复位则审批通过后
        // resumeVectorize 因准入不含 SUCCESS/FAILED 必然拒绝，发布态永久卡 PUBLISHING
        pipelineService.prepareForResubmit(pipelineTaskId, tenantId);
        // 3) 在途单去重：同一文档只允许一张 PENDING 单，这是幂等的真正判据
        Long inFlight = taskMapper.countInFlightByDocumentId(documentId);
        if (inFlight != null && inFlight > 0) {
            // 有单但发布态还停在白名单内（上次起单后崩溃未落状态），对齐为待审批即可，不重复起流程
            publishService.markPendingApproval(documentId, tenantId);
            return SubmitOutcome.idempotent(DocumentPublishService.PENDING_APPROVAL);
        }
        // 4) 先落权威发布态，再起流程：反了会出现「有审批单但发布态仍是 NONE」的窗口
        publishService.markPendingApproval(documentId, tenantId);
        WorkflowResult result = instanceService.start(DocPublishWorkflowConfig.GRAPH_ID,
                Map.of(DocPublishKeys.DOCUMENT_ID, documentId,
                        DocPublishKeys.TASK_ID, pipelineTaskId.toString()));
        log.info("发布审批已发起 | documentId={} | taskId={} | instanceId={} | interrupted={}",
                documentId, pipelineTaskId, result.instanceId(), result.interrupted());
        return SubmitOutcome.started(result);
    }

    /** 送审结果：区分「新起流程」与「幂等命中」，供两端返回不同提示。 */
    public record SubmitOutcome(boolean started, Long instanceId, Long approvalTaskId, String publishStatus) {
        static SubmitOutcome started(WorkflowResult r) {
            return new SubmitOutcome(true, r.instanceId(), r.taskId(), DocumentPublishService.PENDING_APPROVAL);
        }

        static SubmitOutcome idempotent(String status) {
            return new SubmitOutcome(false, null, null, status);
        }
    }
}
