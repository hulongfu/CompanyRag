package com.company.rag.document.service;

import com.company.rag.common.event.DocumentEvent;
import com.company.rag.common.event.DocumentEventType;
import com.company.rag.common.exception.BizException;
import com.company.rag.document.entity.Document;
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
 * 文档发布状态服务单测：覆盖正常发布、越权/未入库拦截、更新影响行数为 0 的异常场景。
 */
@ExtendWith(MockitoExtension.class)
class DocumentPublishServiceImplTest {

    private static final Long TENANT_ID = 7L;
    private static final Long DOC_ID = 100L;

    @Mock
    private DocumentMapper documentMapper;
    @Mock
    private ApplicationEventPublisher eventPublisher;

    private DocumentPublishServiceImpl service;

    private DocumentPublishServiceImpl service() {
        if (service == null) {
            service = new DocumentPublishServiceImpl(documentMapper, eventPublisher);
        }
        return service;
    }

    private Document doc(Long tenantId, Integer status) {
        Document d = new Document();
        d.setId(DOC_ID);
        d.setTenantId(tenantId);
        d.setStatus(status);
        return d;
    }

    @Test
    void requirePublishableShouldPassForVectorizedOwnDocument() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(TENANT_ID, 2));

        Document result = service().requirePublishable(DOC_ID, TENANT_ID);

        assertThat(result.getId()).isEqualTo(DOC_ID);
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
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(999L, 2));

        assertThatThrownBy(() -> service().requirePublishable(DOC_ID, TENANT_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不属于当前租户");
    }

    @Test
    void requirePublishableShouldRejectNotVectorizedDocument() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc(TENANT_ID, 1));

        assertThatThrownBy(() -> service().requirePublishable(DOC_ID, TENANT_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("尚未完成解析入库");
    }

    @Test
    void markPublishedShouldUpdateAndPublishEvent() {
        when(documentMapper.update(any(), any())).thenReturn(1);

        service().markPublished(DOC_ID, TENANT_ID);

        ArgumentCaptor<DocumentEvent> captor = ArgumentCaptor.forClass(DocumentEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertThat(captor.getValue().getEventType()).isEqualTo(DocumentEventType.UPDATED);
    }

    @Test
    void markRejectedShouldNotPublishEvent() {
        when(documentMapper.update(any(), any())).thenReturn(1);

        service().markRejected(DOC_ID, TENANT_ID);

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void markPendingApprovalShouldFailWhenNoRowMatched() {
        // 边界：文档被并发删除或租户不匹配，UPDATE 影响 0 行需显式失败而非静默成功
        when(documentMapper.update(any(), any())).thenReturn(0);

        assertThatThrownBy(() -> service().markPendingApproval(DOC_ID, TENANT_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不存在或不属于当前租户");
    }
}
