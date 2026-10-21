package com.company.rag.document;

import com.company.rag.common.exception.BizException;
import com.company.rag.document.mapper.DocumentChunkMapper;
import com.company.rag.document.mapper.DocumentMapper;
import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.document.service.impl.DocumentParseServiceImpl;
import com.company.rag.document.splitter.DocumentSplitter;
import com.company.rag.tenant.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Task 15 删除保护（§6.1，D5）。
 *
 * <p>六态各一例：PENDING_APPROVAL / PUBLISHING / PUBLISHED / EXPIRED 必须拒删，
 * NONE / REJECTED 放行。核心断言是<b>拒绝时三类删除动作零调用</b>——
 * 拦截必须发生在任何删除动作之前，否则会留下「向量删了、文档还在」的半套状态。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DocumentDeleteGuardTest {

    private static final long DOC_ID = 100L;
    private static final long TENANT = 1L;

    @Mock
    private VectorStore vectorStore;
    @Mock
    private List<DocumentSplitter> splitters;
    @Mock
    private DocumentMapper documentMapper;
    @Mock
    private DocumentChunkMapper chunkMapper;
    @Mock
    private JdbcTemplate jdbcTemplate;
    @Mock
    private ApplicationEventPublisher eventPublisher;
    @Mock
    private DocumentPublishService publishService;

    private DocumentParseServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new DocumentParseServiceImpl(vectorStore, splitters, documentMapper, chunkMapper,
                jdbcTemplate, eventPublisher, publishService);
        TenantContext.setSchema("tenant_1");
        TenantContext.setTenantId(TENANT);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    /** 删除动作零调用：向量、chunk、文档记录三类都不许碰 */
    private void assertNoDeleteTouched() {
        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verifyNoInteractions(chunkMapper);
        verify(documentMapper, never()).deleteById(anyLong());
        verifyNoInteractions(eventPublisher);
    }

    // ---- 拒绝：四类发布态 ----

    @Test
    void pending_approval_document_cannot_be_deleted() {
        when(publishService.currentPublishStatus(DOC_ID, TENANT))
                .thenReturn(DocumentPublishService.PENDING_APPROVAL);

        BizException ex = assertThrows(BizException.class, () -> service.deleteDocument(DOC_ID, TENANT));
        assertEquals(409, ex.getCode());
        assertNoDeleteTouched();
    }

    /** PUBLISHING 必须禁删：否则后置向量化中途被删，留下半套向量数据 */
    @Test
    void publishing_document_cannot_be_deleted() {
        when(publishService.currentPublishStatus(DOC_ID, TENANT))
                .thenReturn(DocumentPublishService.PUBLISHING);

        assertThrows(BizException.class, () -> service.deleteDocument(DOC_ID, TENANT));
        assertNoDeleteTouched();
    }

    @Test
    void published_document_cannot_be_deleted() {
        when(publishService.currentPublishStatus(DOC_ID, TENANT))
                .thenReturn(DocumentPublishService.PUBLISHED);

        assertThrows(BizException.class, () -> service.deleteDocument(DOC_ID, TENANT));
        assertNoDeleteTouched();
    }

    @Test
    void expired_document_cannot_be_deleted() {
        when(publishService.currentPublishStatus(DOC_ID, TENANT))
                .thenReturn(DocumentPublishService.EXPIRED);

        assertThrows(BizException.class, () -> service.deleteDocument(DOC_ID, TENANT));
        assertNoDeleteTouched();
    }

    // ---- 放行：两类发布态 ----

    @Test
    void none_document_can_be_deleted() {
        when(publishService.currentPublishStatus(DOC_ID, TENANT)).thenReturn(DocumentPublishService.NONE);

        service.deleteDocument(DOC_ID, TENANT);

        verify(documentMapper).deleteById(DOC_ID);
    }

    /** REJECTED 可删：被拒文档无需先「下架」，否则补送审闭环会死锁在无法清理 */
    @Test
    void rejected_document_can_be_deleted() {
        when(publishService.currentPublishStatus(DOC_ID, TENANT)).thenReturn(DocumentPublishService.REJECTED);

        service.deleteDocument(DOC_ID, TENANT);

        verify(documentMapper).deleteById(DOC_ID);
        verify(chunkMapper).delete(any());
    }

    // ---- 异常：拒绝消息必须带上当前发布态，否则运维无法判断该走撤回还是下架 ----

    @Test
    void rejection_message_carries_current_publish_status() {
        when(publishService.currentPublishStatus(DOC_ID, TENANT))
                .thenReturn(DocumentPublishService.PUBLISHED);

        BizException ex = assertThrows(BizException.class, () -> service.deleteDocument(DOC_ID, TENANT));
        assertEquals(true, ex.getMessage().contains(DocumentPublishService.PUBLISHED),
                "拒绝理由必须回显当前发布态: " + ex.getMessage());
    }
}
