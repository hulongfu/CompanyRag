package com.company.rag.document.service;

import com.company.rag.common.event.DocumentEvent;
import com.company.rag.common.event.DocumentEventType;
import com.company.rag.common.exception.BizException;
import com.company.rag.document.entity.Document;
import com.company.rag.document.mapper.DocumentChunkMapper;
import com.company.rag.document.mapper.DocumentMapper;
import com.company.rag.document.service.impl.DocumentPublishServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 发布态唯一写入口的单测：六态迁移白名单、CAS 幂等、送审新规则（不再校验 status==2）。
 */
@ExtendWith(MockitoExtension.class)
class DocumentPublishServiceImplTest {

    private static final Long TENANT_ID = 7L;
    private static final Long DOC_ID = 100L;

    @Mock
    private DocumentMapper documentMapper;
    @Mock
    private DocumentChunkMapper documentChunkMapper;
    @Mock
    private ApplicationEventPublisher eventPublisher;

    private DocumentPublishServiceImpl service() {
        return new DocumentPublishServiceImpl(documentMapper, documentChunkMapper, eventPublisher);
    }

    private Document doc(String publishStatus) {
        return doc(TENANT_ID, 1, publishStatus);
    }

    private Document doc(Long tenantId, Integer status, String publishStatus) {
        Document d = new Document();
        d.setId(DOC_ID);
        d.setTenantId(tenantId);
        d.setStatus(status);
        d.setPublishStatus(publishStatus);
        return d;
    }

    // ---------- 正常：合法迁移 ----------

    @Test
    void markPendingApprovalShouldMoveNoneToPendingApproval() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(DocumentPublishService.NONE));
        when(documentMapper.update(any(), any())).thenReturn(1);

        service().markPendingApproval(DOC_ID, TENANT_ID);

        verify(documentMapper).update(any(), any());
        // 待审批不改变检索可见性，不得发缓存失效事件
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void markPublishedShouldMovePublishingToPublishedAndPublishEvent() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(DocumentPublishService.PUBLISHING));
        when(documentMapper.update(any(), any())).thenReturn(1);

        service().markPublished(DOC_ID, TENANT_ID);

        ArgumentCaptor<DocumentEvent> captor = ArgumentCaptor.forClass(DocumentEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertThat(captor.getValue().getEventType()).isEqualTo(DocumentEventType.UPDATED);
    }

    @Test
    void markPublishedShouldAllowNoneForApprovalDisabledPath() {
        // 免审开关下没有审批门，发布态从未被置为 PUBLISHING，NONE 必须可直接上架（否则 D1 闭环跑不通）
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(DocumentPublishService.NONE));
        when(documentMapper.update(any(), any())).thenReturn(1);

        service().markPublished(DOC_ID, TENANT_ID);

        verify(eventPublisher).publishEvent(any(DocumentEvent.class));
    }

    @Test
    void markExpiredShouldMovePendingApprovalToExpired() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(DocumentPublishService.PENDING_APPROVAL));
        when(documentMapper.update(any(), any())).thenReturn(1);

        service().markExpired(DOC_ID, TENANT_ID);

        verify(documentMapper).update(any(), any());
    }

    @Test
    void reconcilePublishedShouldFixAndPublishEvent() {
        when(documentMapper.update(any(), any())).thenReturn(1);

        boolean fixed = service().reconcilePublished(DOC_ID, TENANT_ID);

        assertThat(fixed).isTrue();
        verify(eventPublisher).publishEvent(any(DocumentEvent.class));
    }

    // ---------- 边界 ----------

    @Test
    void sameStateTransitionShouldBeIdempotent() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(DocumentPublishService.PENDING_APPROVAL));

        service().markPendingApproval(DOC_ID, TENANT_ID);

        // 已到位：既不写库也不发事件
        verify(documentMapper, never()).update(any(), any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void reconcilePublishedShouldReturnFalseWithoutThrowingWhenNoRowMatched() {
        // 并发对账：别人已修好，本轮必须静默收敛，否则整轮补偿被一个文档打断
        when(documentMapper.update(any(), any())).thenReturn(0);

        assertThat(service().reconcilePublished(DOC_ID, TENANT_ID)).isFalse();

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void transitionShouldTreatConcurrentWinnerAsSuccess() {
        // 第一次读到 NONE，CAS 落空（并发对手已抢先），重读已是目标态 → 幂等成功
        when(documentMapper.selectById(DOC_ID))
                .thenReturn(doc(DocumentPublishService.NONE))
                .thenReturn(doc(DocumentPublishService.PENDING_APPROVAL));
        when(documentMapper.update(any(), any())).thenReturn(0);

        service().markPendingApproval(DOC_ID, TENANT_ID);
    }

    @Test
    void currentPublishStatusShouldReturnNullForOtherTenant() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(999L, 1, DocumentPublishService.PUBLISHED));

        assertThat(service().currentPublishStatus(DOC_ID, TENANT_ID)).isNull();
    }

    @Test
    void currentPublishStatusShouldNormalizeNullToNone() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(null));

        assertThat(service().currentPublishStatus(DOC_ID, TENANT_ID)).isEqualTo(DocumentPublishService.NONE);
    }

    // ---------- 异常：三条禁止迁移 ----------

    @Test
    void publishedShouldNeverGoBackToPendingApproval() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(DocumentPublishService.PUBLISHED));

        assertThatThrownBy(() -> service().markPendingApproval(DOC_ID, TENANT_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("非法的发布态迁移");
    }

    @Test
    void expiredShouldNeverGoToPublishing() {
        // 超时后必须先补送审（EXPIRED→PENDING_APPROVAL），不得直接生效
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(DocumentPublishService.EXPIRED));

        assertThatThrownBy(() -> service().markPublishing(DOC_ID, TENANT_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("非法的发布态迁移");
    }

    @Test
    void publishingShouldNeverRollBackToPendingApproval() {
        // 设计 §2.4：该迁移被彻底禁止，否则会产生 R14 永远扫不到的伪死档
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(DocumentPublishService.PUBLISHING));

        assertThatThrownBy(() -> service().markPendingApproval(DOC_ID, TENANT_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("非法的发布态迁移");
    }

    @Test
    void markExpiredShouldRejectNone() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(DocumentPublishService.NONE));

        assertThatThrownBy(() -> service().markExpired(DOC_ID, TENANT_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("非法的发布态迁移");
    }

    @Test
    void transitionShouldRejectOtherTenantDocument() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(999L, 1, DocumentPublishService.NONE));

        assertThatThrownBy(() -> service().markPendingApproval(DOC_ID, TENANT_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不存在或不属于当前租户");
    }

    @Test
    void transitionShouldRejectMissingDocument() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(null);

        assertThatThrownBy(() -> service().markRejected(DOC_ID, TENANT_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不存在或不属于当前租户");
    }

    // ---------- requirePublishable 新规则（修 S1） ----------

    @Test
    void requirePublishableShouldAcceptWhitelistStatesWithoutVectorization() {
        // 核心回归：延迟向量化后待审文档 status 恒为 1，旧校验 status==2 会让补送审 100% 失败
        for (String status : new String[]{DocumentPublishService.NONE,
                DocumentPublishService.REJECTED, DocumentPublishService.EXPIRED}) {
            when(documentMapper.selectById(DOC_ID)).thenReturn(doc(status));
            when(documentChunkMapper.selectCount(any())).thenReturn(3L);

            assertThat(service().requirePublishable(DOC_ID, TENANT_ID).getId()).isEqualTo(DOC_ID);
        }
    }

    @Test
    void requirePublishableShouldRejectStatesAlreadyEffective() {
        // PENDING_APPROVAL 不在此列：审批模式下前置段先置该态再送审，拒绝会让补送审 100% 失败
        for (String status : new String[]{DocumentPublishService.PUBLISHING,
                DocumentPublishService.PUBLISHED}) {
            when(documentMapper.selectById(DOC_ID)).thenReturn(doc(status));

            assertThatThrownBy(() -> service().requirePublishable(DOC_ID, TENANT_ID))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("不可送审");
        }
    }

    @Test
    void requirePublishableShouldAllowPendingApproval_forManualResubmit() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(DocumentPublishService.PENDING_APPROVAL));
        when(documentChunkMapper.selectCount(any())).thenReturn(3L);

        assertThat(service().requirePublishable(DOC_ID, TENANT_ID).getId()).isEqualTo(DOC_ID);
    }

    @Test
    void requirePublishableShouldRejectWhenChunkNotReady() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(DocumentPublishService.NONE));
        when(documentChunkMapper.selectCount(any())).thenReturn(0L);

        assertThatThrownBy(() -> service().requirePublishable(DOC_ID, TENANT_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("尚未完成切分");
    }

    @Test
    void requirePublishableShouldRejectMissingDocument() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(null);

        assertThatThrownBy(() -> service().requirePublishable(DOC_ID, TENANT_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不存在");
    }

    @Test
    void requirePublishableShouldRejectOtherTenantDocument() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(999L, 1, DocumentPublishService.NONE));

        assertThatThrownBy(() -> service().requirePublishable(DOC_ID, TENANT_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不属于当前租户");
    }

    // ---------- isInFlightOrPublished（送审入口的幂等判据） ----------

    @Test
    void isInFlightOrPublishedShouldBeFalseForPendingApproval() {
        // 关键回归：前置段已置 PENDING_APPROVAL，此处必须放行，否则审批流程永不启动
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(DocumentPublishService.PENDING_APPROVAL));

        assertThat(service().isInFlightOrPublished(DOC_ID, TENANT_ID)).isFalse();
    }

    @Test
    void isInFlightOrPublishedShouldBeFalseForResubmittableStates() {
        for (String status : new String[]{DocumentPublishService.NONE,
                DocumentPublishService.REJECTED, DocumentPublishService.EXPIRED}) {
            when(documentMapper.selectById(DOC_ID)).thenReturn(doc(status));

            assertThat(service().isInFlightOrPublished(DOC_ID, TENANT_ID)).isFalse();
        }
    }

    @Test
    void isInFlightOrPublishedShouldBeTrueWhenEffectiveOrPublished() {
        for (String status : new String[]{DocumentPublishService.PUBLISHING,
                DocumentPublishService.PUBLISHED}) {
            when(documentMapper.selectById(DOC_ID)).thenReturn(doc(status));

            assertThat(service().isInFlightOrPublished(DOC_ID, TENANT_ID)).isTrue();
        }
    }

    @Test
    void isInFlightOrPublishedShouldBeFalseWhenDocumentMissing() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(null);

        assertThat(service().isInFlightOrPublished(DOC_ID, TENANT_ID)).isFalse();
    }

    // ---------- markUnpublished（下架） ----------

    @Test
    void markUnpublishedShouldMovePublishedToNoneAndPublishEvent() {
        // 下架改变检索可见性，必须发 UPDATED 事件失效缓存；漏发 = 下架后旧内容仍可被检索（静默故障）
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(DocumentPublishService.PUBLISHED));
        when(documentMapper.update(any(), any())).thenReturn(1);

        service().markUnpublished(DOC_ID, TENANT_ID);

        verify(documentMapper).update(any(), any());
        ArgumentCaptor<DocumentEvent> captor = ArgumentCaptor.forClass(DocumentEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertThat(captor.getValue().getEventType()).isEqualTo(DocumentEventType.UPDATED);
    }

    @Test
    void markUnpublishedShouldBeIdempotentWhenAlreadyNone() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(DocumentPublishService.NONE));

        service().markUnpublished(DOC_ID, TENANT_ID);

        verify(documentMapper, never()).update(any(), any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void markUnpublishedShouldRejectInFlightStates() {
        // 在途态（待审批/生效中/已过期）该走审批处理，不是下架
        for (String status : new String[]{DocumentPublishService.PENDING_APPROVAL,
                DocumentPublishService.PUBLISHING, DocumentPublishService.EXPIRED}) {
            when(documentMapper.selectById(DOC_ID)).thenReturn(doc(status));

            assertThatThrownBy(() -> service().markUnpublished(DOC_ID, TENANT_ID))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("非法的发布态迁移");
        }
        verify(eventPublisher, never()).publishEvent(any());
    }
}
