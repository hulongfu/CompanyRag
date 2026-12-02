package com.company.rag.document.service;

import com.company.rag.common.exception.BizException;
import com.company.rag.document.entity.Document;
import com.company.rag.document.entity.DocumentChunk;
import com.company.rag.document.mapper.DocumentChunkMapper;
import com.company.rag.document.mapper.DocumentMapper;
import com.company.rag.document.pipeline.DocumentPipelineStateMapper;
import com.company.rag.document.service.impl.DocumentParseServiceImpl;
import com.company.rag.document.splitter.DocumentSplitter;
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

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 文档详情（审批评审用）单测：正常返回、越权/不存在 404、chunk 预览截断。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DocumentDetailTest {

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
    }

    private Document doc(long id) {
        Document d = new Document();
        d.setId(id);
        d.setTenantId(1L);
        d.setFileName("AI应用开发-无名.txt");
        return d;
    }

    private DocumentChunk chunk(int index, String content) {
        DocumentChunk c = new DocumentChunk();
        c.setDocumentId(100L);
        c.setChunkIndex(index);
        c.setContent(content);
        return c;
    }

    @Test
    void detailReturnsDocumentAndPreview() {
        when(documentMapper.selectOne(any())).thenReturn(doc(100L));
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk(0, "第一段"), chunk(1, "第二段")));

        DocumentParseService.DocumentDetail detail = service.getDocumentDetail(100L, 1L);

        assertThat(detail.document().getId()).isEqualTo(100L);
        assertThat(detail.previewChunks()).containsExactly("第一段", "第二段");
    }

    @Test
    void missingDocumentShouldThrow404() {
        when(documentMapper.selectOne(any())).thenReturn(null);

        assertThatThrownBy(() -> service.getDocumentDetail(404L, 1L))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不存在");
    }

    @Test
    void previewShouldTruncateLongContent() {
        when(documentMapper.selectOne(any())).thenReturn(doc(100L));
        List<DocumentChunk> chunks = new ArrayList<>();
        chunks.add(chunk(0, "x".repeat(5000)));
        when(chunkMapper.selectList(any())).thenReturn(chunks);

        DocumentParseService.DocumentDetail detail = service.getDocumentDetail(100L, 1L);

        assertThat(detail.previewChunks()).hasSize(1);
        // 截断到 1000 字符后追加省略号，总长 1001
        assertThat(detail.previewChunks().get(0)).hasSize(1001).endsWith("…");
    }
}
