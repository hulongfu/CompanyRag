package com.company.rag.document;

import com.company.rag.common.event.DocumentEvent;
import com.company.rag.common.exception.BizException;
import com.company.rag.document.mapper.DocumentChunkMapper;
import com.company.rag.document.mapper.DocumentMapper;
import com.company.rag.document.pipeline.DocumentPipelineState;
import com.company.rag.document.pipeline.DocumentPipelineStateMapper;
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

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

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
    @Mock
    private DocumentPipelineStateMapper stateMapper;

    private DocumentParseServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new DocumentParseServiceImpl(vectorStore, splitters, documentMapper, chunkMapper,
                jdbcTemplate, eventPublisher, publishService, stateMapper);
        TenantContext.setSchema("tenant_1");
        TenantContext.setTenantId(TENANT);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    /** 删除动作零调用：向量、chunk、文档记录、管道记录四类都不许碰 */
    private void assertNoDeleteTouched() {
        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verifyNoInteractions(chunkMapper);
        verify(documentMapper, never()).deleteById(anyLong());
        verifyNoInteractions(eventPublisher);
        verify(stateMapper, never()).delete(any());
    }

    /** 手搓一条管道记录：createTime 必须显式给（DB 侧 NOT NULL DEFAULT now()，比较器仍需 null-safe） */
    private DocumentPipelineState state(String status, LocalDateTime createTime) {
        DocumentPipelineState s = new DocumentPipelineState();
        s.setTaskId(UUID.randomUUID());
        s.setDocumentId(DOC_ID);
        s.setTenantId(TENANT);
        s.setStatus(status);
        s.setErrorStep("VECTORIZE");
        s.setErrorMsg("embedding 服务拒绝该文档内容");
        s.setCreateTime(createTime);
        return s;
    }

    private void givenPublishStatus(String publishStatus) {
        when(publishService.currentPublishStatus(DOC_ID, TENANT)).thenReturn(publishStatus);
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

    // ---- 越权/不存在：currentPublishStatus 返回 null（D5） ----

    /**
     * 跨租户或文档不存在时 currentPublishStatus 契约返回 null（DocumentPublishService:54）。
     * null 不命中任何常量 equals，改造前会静默跳过全部删除保护并走完删除流程；
     * 现要求与 getDocumentDetail 同口径抛 404，且四类删除动作零调用。
     */
    @Test
    void cross_tenant_or_missing_document_returns_404() {
        when(publishService.currentPublishStatus(DOC_ID, TENANT)).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> service.deleteDocument(DOC_ID, TENANT));

        assertEquals(404, ex.getCode());
        assertNoDeleteTouched();
    }

    /** 文案必须与 getDocumentDetail 逐字一致，同一资源不能有两套措辞 */
    @Test
    void missing_document_404_message_matches_document_detail() {
        when(publishService.currentPublishStatus(DOC_ID, TENANT)).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> service.deleteDocument(DOC_ID, TENANT));

        assertEquals("文档不存在：ID=" + DOC_ID, ex.getMessage());
    }

    /**
     * 判别力证据：NONE 是「文档存在且未发布」，必须继续放行。
     * 任何把判据写成 !NONE.equals(publishStatus) 之类的实现都会让本例变红。
     */
    @Test
    void none_document_still_deletable_after_null_guard() {
        givenPublishStatus(DocumentPublishService.NONE);
        when(jdbcTemplate.update(anyString(), anyString(), anyString())).thenReturn(1);
        when(chunkMapper.delete(any())).thenReturn(2);
        when(documentMapper.deleteById(DOC_ID)).thenReturn(1);
        when(stateMapper.delete(any())).thenReturn(1);

        service.deleteDocument(DOC_ID, TENANT);

        verify(jdbcTemplate).update(anyString(), anyString(), anyString());
        verify(chunkMapper).delete(any());
        verify(documentMapper).deleteById(DOC_ID);
        verify(stateMapper).delete(any());
        verify(eventPublisher).publishEvent(any(DocumentEvent.class));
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

    // ---- PUBLISHING 终态例外：生效失败（管道 FAILED）必须可删，其余仍 409 ----

    /**
     * 生效失败放行：审批已通过但后置段落 FAILED，publish_status 永久停在 PUBLISHING 无任何出口，
     * 无条件 409 等于让用户只能改库。故裸调 deleteDocument —— 未预期异常会直接让本例变红，
     * 且红灯落在 Errors 列（包 assertDoesNotThrow 会被转成 AssertionError 计入 Failures）。
     */
    @Test
    void publishing_with_failed_pipeline_can_be_deleted() {
        givenPublishStatus(DocumentPublishService.PUBLISHING);
        when(stateMapper.selectList(any()))
                .thenReturn(List.of(state("FAILED", LocalDateTime.of(2026, 12, 2, 10, 0))));

        service.deleteDocument(DOC_ID, TENANT);

        verify(jdbcTemplate).update(anyString(), anyString(), anyString());
        verify(chunkMapper).delete(any());
        verify(documentMapper).deleteById(DOC_ID);
        verify(stateMapper).delete(any());
        verify(eventPublisher).publishEvent(any(DocumentEvent.class));
    }

    /** 确有在途执行体（VECTORIZING）：维持原 409，否则会留下半套向量 */
    @Test
    void publishing_with_running_pipeline_cannot_be_deleted() {
        givenPublishStatus(DocumentPublishService.PUBLISHING);
        when(stateMapper.selectList(any()))
                .thenReturn(List.of(state("VECTORIZING", LocalDateTime.of(2026, 12, 2, 10, 0))));

        BizException ex = assertThrows(BizException.class, () -> service.deleteDocument(DOC_ID, TENANT));
        assertEquals(409, ex.getCode());
        assertNoDeleteTouched();
    }

    /** 无任何管道行：无证据证明「没在跑」，按保守侧拒绝 */
    @Test
    void publishing_without_pipeline_state_cannot_be_deleted() {
        givenPublishStatus(DocumentPublishService.PUBLISHING);
        when(stateMapper.selectList(any())).thenReturn(List.of());

        BizException ex = assertThrows(BizException.class, () -> service.deleteDocument(DOC_ID, TENANT));
        assertEquals(409, ex.getCode());
        assertNoDeleteTouched();
    }

    /** SUCCESS + PUBLISHING 是启动补偿的悬空对账场景，放行会破坏对账链；误用 isTerminal() 会漏 */
    @Test
    void publishing_with_success_pipeline_cannot_be_deleted() {
        givenPublishStatus(DocumentPublishService.PUBLISHING);
        when(stateMapper.selectList(any()))
                .thenReturn(List.of(state("SUCCESS", LocalDateTime.of(2026, 12, 2, 10, 0))));

        BizException ex = assertThrows(BizException.class, () -> service.deleteDocument(DOC_ID, TENANT));
        assertEquals(409, ex.getCode());
        assertNoDeleteTouched();
    }

    /**
     * 多行存在性判定的唯一判别力证据：FAILED 排在列表首位，任何「取第一条 / 取最新一条」的实现
     * 都会读到 FAILED 并放行，从而删掉一个正在跑向量化的文档。
     */
    @Test
    void publishing_with_mixed_pipeline_states_cannot_be_deleted() {
        givenPublishStatus(DocumentPublishService.PUBLISHING);
        when(stateMapper.selectList(any())).thenReturn(List.of(
                state("FAILED", LocalDateTime.of(2026, 12, 2, 12, 0)),
                state("VECTORIZING", LocalDateTime.of(2026, 12, 2, 9, 0))));

        BizException ex = assertThrows(BizException.class, () -> service.deleteDocument(DOC_ID, TENANT));
        assertEquals(409, ex.getCode());
        assertNoDeleteTouched();
    }

    /** 非法 status 必须 fail-closed 走 409，valueOf 的异常不许逃成 500 */
    @Test
    void publishing_with_unknown_pipeline_status_cannot_be_deleted() {
        givenPublishStatus(DocumentPublishService.PUBLISHING);
        when(stateMapper.selectList(any()))
                .thenReturn(List.of(state("WEIRD", LocalDateTime.of(2026, 12, 2, 10, 0))));

        BizException ex = assertThrows(BizException.class, () -> service.deleteDocument(DOC_ID, TENANT));
        assertEquals(409, ex.getCode());
        assertNoDeleteTouched();
    }
}
