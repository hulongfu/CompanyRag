package com.company.rag.web.workflow;

import com.company.rag.common.event.DocumentChunkReadyEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 前置段就绪 → 自动发起发布审批。
 *
 * <p>由 document 侧 {@link DocumentChunkReadyEvent} 触发，运行在<b>管道线程</b>上（该线程已由
 * processTask 的 snapshot.apply() 恢复了 TenantContext）。事件是同步发布、异常会回传到发布点，
 * 故本监听器必须自行兜住异常：不能让「送审失败」把已完成的前置段连带标记为失败
 * （前置段已成功，state 停在 PENDING_APPROVAL 即为可观测标记，人工可走 publish-approval 补送）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocPublishApprovalTrigger {

    private final DocPublishSubmitGuard submitGuard;

    /** 全局审批开关：关闭时前置段末端不会发本事件，此处仍判一次做双保险（配置与代码不漂移） */
    @Value("${publish.approval.enabled:false}")
    private boolean approvalEnabled;

    @EventListener
    public void onChunkReady(DocumentChunkReadyEvent event) {
        if (!approvalEnabled) {
            return;
        }
        try {
            DocPublishSubmitGuard.SubmitOutcome outcome =
                    submitGuard.submit(event.getDocumentId(), event.getTenantId(), event.getTaskId());
            log.info("前置段就绪自动送审完成 | documentId={} | started={} | publishStatus={} | instanceId={}",
                    event.getDocumentId(), outcome.started(), outcome.publishStatus(), outcome.instanceId());
        } catch (Exception e) {
            // 不向上抛：前置段已成功，此处失败留人工补送（§9 R1 的兜底路径）
            log.error("自动送审失败，文档停在待审批管道态，可用 POST /api/document/{}/publish-approval 补送 | error={}",
                    event.getDocumentId(), e.getMessage(), e);
        }
    }
}
