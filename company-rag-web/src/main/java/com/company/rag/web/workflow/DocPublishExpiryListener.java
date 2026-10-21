package com.company.rag.web.workflow;

import com.company.rag.common.event.ApprovalExpiredEvent;
import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 审批超时 → 文档发布态置 EXPIRED。
 *
 * <p>workflow 不得依赖 document（R1），故由 {@link ApprovalExpiredEvent} 解耦，在本模块完成回写。</p>
 *
 * <p>{@code markExpired} 只允许 PENDING_APPROVAL → EXPIRED；若期间已被人工审批
 * （PUBLISHING/PUBLISHED）会抛非法迁移异常，此处按「已被人工处置」处理：记 info 并吞掉，
 * 不得让单个文档的竞态中断整轮对账。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocPublishExpiryListener {

    private final DocumentPublishService publishService;

    @EventListener
    public void onApprovalExpired(ApprovalExpiredEvent event) {
        try {
            // 事件显式携带 schema，不依赖发布线程的 ThreadLocal
            TenantContextSnapshot.of(event.getTenantId(), event.getSchema()).apply();
            publishService.markExpired(event.getDocumentId(), event.getTenantId());
            log.info("审批超时已联动发布态 EXPIRED | documentId={} | approvalTaskId={}",
                    event.getDocumentId(), event.getApprovalTaskId());
        } catch (Exception e) {
            log.info("审批超时回写跳过（可能已被人工处置） | documentId={} | reason={}",
                    event.getDocumentId(), e.getMessage());
        } finally {
            TenantContext.clear();
        }
    }
}
