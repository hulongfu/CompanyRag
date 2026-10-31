package com.company.rag.document.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.company.rag.common.event.DocumentEvent;
import com.company.rag.common.event.DocumentEventType;
import com.company.rag.common.exception.BizException;
import com.company.rag.document.entity.Document;
import com.company.rag.document.entity.DocumentChunk;
import com.company.rag.document.mapper.DocumentChunkMapper;
import com.company.rag.document.mapper.DocumentMapper;
import com.company.rag.document.service.DocumentPublishService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.util.Set;

/**
 * 文档发布状态实现：所有写操作均以 {@code WHERE id = ? AND tenant_id = ?} 收敛（R2 纵深防御），
 * 即使 search_path 路由意外失效也不会改写他租户文档。
 *
 * <p>每次写入都带 publish_status 的「来源态集合」作为 CAS 条件（{@link #transition}），
 * 使并发重复调用只可能有一次真正生效，杜绝状态倒流（如 PUBLISHED 被并发的 PENDING_APPROVAL 覆盖）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocumentPublishServiceImpl implements DocumentPublishService {

    /**
     * 可送审的发布态白名单（设计 §4.7 / D11）。
     *
     * <p>PENDING_APPROVAL 必须在白名单内：审批模式下前置段会先置该态再触发送审，
     * 手动补送看到的正是这个态。真正的重复送审由「在途审批单」判定拦截，不靠发布态。</p>
     */
    private static final Set<String> SUBMITTABLE =
            Set.of(NONE, REJECTED, EXPIRED, PENDING_APPROVAL);

    /** 已在生效中或已上架：再次送审属于真重复，幂等返回当前态 */
    private static final Set<String> ALREADY_EFFECTIVE = Set.of(PUBLISHING, PUBLISHED);

    private final DocumentMapper documentMapper;
    private final DocumentChunkMapper documentChunkMapper;
    private final ApplicationEventPublisher eventPublisher;

    @Override
    public Document requirePublishable(Long documentId, Long tenantId) {
        Document doc = documentMapper.selectById(documentId);
        if (doc == null) {
            throw BizException.notFound("文档不存在: " + documentId);
        }
        // 归属校验：search_path 万一失效时兜底，防越权操作他租户文档
        if (!tenantId.equals(doc.getTenantId())) {
            throw BizException.forbidden("文档不属于当前租户: " + documentId);
        }
        // 延迟向量化后待审文档 status 恒为 1，故此处不得再校验 status == 2，否则补送审必然抛异常。
        String status = doc.getPublishStatus() == null ? NONE : doc.getPublishStatus();
        if (!SUBMITTABLE.contains(status)) {
            throw new BizException("文档当前发布态不可送审: publish_status=" + status);
        }
        // chunk 就绪判据与 ChunkStep 一致：无 chunk 说明前置段未跑完，审批通过后无可向量化的内容
        Long chunks = documentChunkMapper.selectCount(new LambdaQueryWrapper<DocumentChunk>()
                .eq(DocumentChunk::getDocumentId, documentId));
        if (chunks == null || chunks == 0) {
            throw new BizException("文档尚未完成切分，不能提交发布审批: " + documentId);
        }
        return doc;
    }

    @Override
    public boolean isInFlightOrPublished(Long documentId, Long tenantId) {
        String status = currentPublishStatus(documentId, tenantId);
        // 文档不存在/越权返回 null，交由调用方处理，此处不静默放行
        return status != null && ALREADY_EFFECTIVE.contains(status);
    }

    @Override
    public String currentPublishStatus(Long documentId, Long tenantId) {
        Document doc = documentMapper.selectById(documentId);
        if (doc == null || !tenantId.equals(doc.getTenantId())) {
            return null;
        }
        return doc.getPublishStatus() == null ? NONE : doc.getPublishStatus();
    }

    @Override
    public void markPendingApproval(Long documentId, Long tenantId) {
        transition(documentId, tenantId, PENDING_APPROVAL, Set.of(NONE, REJECTED, EXPIRED));
    }

    @Override
    public void markPublishing(Long documentId, Long tenantId) {
        transition(documentId, tenantId, PUBLISHING, Set.of(PENDING_APPROVAL));
    }

    @Override
    public void markPublished(Long documentId, Long tenantId) {
        // NONE 是免审开关下的合法来源：该路径没有审批门，发布态从未被置为 PUBLISHING
        transition(documentId, tenantId, PUBLISHED, Set.of(PUBLISHING, NONE));
    }

    @Override
    public void markRejected(Long documentId, Long tenantId) {
        transition(documentId, tenantId, REJECTED, Set.of(PENDING_APPROVAL, PUBLISHING));
    }

    @Override
    public void markExpired(Long documentId, Long tenantId) {
        transition(documentId, tenantId, EXPIRED, Set.of(PENDING_APPROVAL));
    }

    @Override
    public void markUnpublished(Long documentId, Long tenantId) {
        String from = currentPublishStatus(documentId, tenantId);
        if (NONE.equals(from)) {
            return; // 已是未发布：幂等，不写库也不发事件
        }
        // 文档缺失/越权（from==null）与在途态均由 transition 抛出，此处不重复校验
        transition(documentId, tenantId, NONE, Set.of(PUBLISHED));
        // transition 只在目标态为 PUBLISHED 时自动发事件；下架的目标态是 NONE，
        // 必须显式发 UPDATED 失效检索缓存，否则下架后旧内容仍可被检索（静默故障）
        eventPublisher.publishEvent(new DocumentEvent(this, tenantId, documentId, DocumentEventType.UPDATED));
    }

    @Override
    public boolean reconcilePublished(Long documentId, Long tenantId) {
        int rows = documentMapper.update(null, new UpdateWrapper<Document>()
                .eq("id", documentId).eq("tenant_id", tenantId)
                .eq("publish_status", PUBLISHING)
                .set("publish_status", PUBLISHED));
        if (rows == 0) {
            // 已被其他线程修好：对账语义下是幂等成功，不得抛异常打断整轮补偿
            return false;
        }
        log.warn("发布态对账修复：向量已写但发布态悬空 → PUBLISHED | documentId={}", documentId);
        eventPublisher.publishEvent(new DocumentEvent(this, tenantId, documentId, DocumentEventType.UPDATED));
        return true;
    }

    /**
     * 更新发布态：先按白名单校验「当前态 → 目标态」，再以 CAS 条件更新落库。
     *
     * <p>CAS 的 where 条件带上允许的「来源态集合」，使并发下的重复调用只会有一次真正生效；
     * rows==0 时重读一次：若已是目标态则视为幂等成功（对账/并发场景），否则按并发冲突处理。</p>
     */
    private void transition(Long documentId, Long tenantId, String target, Set<String> allowedFrom) {
        Document doc = documentMapper.selectById(documentId);
        if (doc == null || !tenantId.equals(doc.getTenantId())) {
            throw BizException.notFound("文档不存在或不属于当前租户: " + documentId);
        }
        String from = doc.getPublishStatus() == null ? NONE : doc.getPublishStatus();
        if (target.equals(from)) {
            return; // 已到位，幂等
        }
        if (!allowedFrom.contains(from)) {
            throw new BizException("非法的发布态迁移: " + from + " -> " + target + " | documentId=" + documentId);
        }
        int rows = documentMapper.update(null, new UpdateWrapper<Document>()
                .eq("id", documentId).eq("tenant_id", tenantId)
                .in("publish_status", allowedFrom)      // CAS：防并发下的状态倒流
                .set("publish_status", target));
        if (rows == 0) {
            String now = currentPublishStatus(documentId, tenantId);
            if (target.equals(now)) {
                return; // 并发对手已完成同一迁移，视为成功
            }
            throw new BizException("发布态并发冲突, documentId=" + documentId + " | 当前=" + now);
        }
        log.info("文档发布状态更新 | documentId={} | {} -> {}", documentId, from, target);
        if (PUBLISHED.equals(target)) {
            // 仅发布成功改变检索可见性 → 触发检索侧缓存失效
            eventPublisher.publishEvent(new DocumentEvent(this, tenantId, documentId, DocumentEventType.UPDATED));
        }
    }
}
