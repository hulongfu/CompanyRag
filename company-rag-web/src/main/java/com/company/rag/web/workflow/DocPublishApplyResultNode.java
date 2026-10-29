package com.company.rag.web.workflow;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.company.rag.document.pipeline.DocumentPipelineService;
import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.workflow.engine.TenantAwareNodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

/**
 * 生效节点：只按审批决策<b>分派 + 投递</b>，不做任何耗时工作。
 *
 * <p>通过时置 {@code PUBLISHING} 并投递后置向量化，真正的 {@code markPublished} 由后置段末尾执行；
 * 本节点跑在 approve 的事务里，向量化若在此同步执行会长时间占住审批请求线程与 DB 连接。</p>
 *
 * <p>state 中读不到 {@code approved} 时按拒绝处理（fail-closed），避免异常恢复路径误发布。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocPublishApplyResultNode extends TenantAwareNodeAction {

    private final DocumentPublishService publishService;
    /** 审批通过后投递后置向量化（afterCommit 入队） */
    private final DocumentPipelineService pipelineService;

    @Override
    public String nodeId() {
        return DocPublishNodes.APPLY;
    }

    @Override
    protected Map<String, Object> doApply(OverAllState state, TenantContextSnapshot snapshot) {
        Long documentId = DocPublishNodes.requireDocumentId(state);
        Long tenantId = snapshot.getTenantId();
        boolean approved = state.value(WorkflowKeys.APPROVED, Boolean.class).orElse(Boolean.FALSE);
        if (!approved) {
            // 读不到 approved 也走这里（fail-closed），异常恢复路径不得误发布
            publishService.markRejected(documentId, tenantId);
            return Map.of("publishStatus", DocumentPublishService.REJECTED);
        }
        UUID taskId = DocPublishNodes.requireTaskId(state);
        // 幂等收敛：目标态已达成（已上架）时，本次审批视为「决策早已生效」，直接回 PUBLISHED。
        // 否则 markPublishing 会抛 PUBLISHED -> PUBLISHING 非法迁移，使 approve 的 resume 失败、
        // 审批单被回滚成 PENDING，此后每次审批必然 500 —— 审批单退化成 UI 无法消除的死单。
        // 典型来源：启动补偿 R14 或人工改库把发布态推到了终态，而审批单还挂在 PENDING。
        if (DocumentPublishService.PUBLISHED.equals(publishService.currentPublishStatus(documentId, tenantId))) {
            log.warn("审批通过但文档已上架：按幂等成功收敛，不重复置 PUBLISHING、不重复投递向量化 | documentId={}",
                    documentId);
            return Map.of("publishStatus", DocumentPublishService.PUBLISHED);
        }
        // 先置 PUBLISHING 再投递：保证「投递成功 ⇒ 发布态已标记」。顺序反了会出现「向量在跑但发布态仍是待审」。
        publishService.markPublishing(documentId, tenantId);
        // 本方法运行在 approve 的 @Transactional 内，submitVectorize 内部注册 afterCommit，提交后才真正入队
        pipelineService.submitVectorize(taskId, tenantId);
        log.info("审批通过，已投递后置向量化（异步生效） | documentId={} | taskId={}", documentId, taskId);
        return Map.of("publishStatus", DocumentPublishService.PUBLISHING);
    }
}
