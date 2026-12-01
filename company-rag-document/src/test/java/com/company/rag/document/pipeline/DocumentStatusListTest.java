package com.company.rag.document.pipeline;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.company.rag.document.entity.Document;
import com.company.rag.document.mapper.DocumentMapper;
import com.company.rag.document.service.DocumentPublishService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DocumentStatusVO 装配单测：租户过滤、空集合守卫、1:1 取最新、孤儿 state 过滤、
 * 审批终态 status 回落、无 state 历史文档映射、列表排序保持。
 */
@ExtendWith(MockitoExtension.class)
class DocumentStatusListTest {

    @Mock
    private DocumentMapper documentMapper;
    @Mock
    private DocumentPipelineStateMapper stateMapper;

    private DocumentPipelineServiceImpl service;

    @BeforeEach
    void setUp() {
        // listStatuses 只用前两个依赖；@Value 的 fileTempDir 不参与，无需注入
        service = new DocumentPipelineServiceImpl(documentMapper, stateMapper, null, null, null);
    }

    @Test
    void listStatusesShouldFilterByTenant() {
        when(documentMapper.selectList(any())).thenReturn(List.of(doc(1L, "a.pdf", "NONE", 0),
                doc(2L, "b.pdf", "NONE", 2)));
        UUID t1 = UUID.randomUUID();
        UUID t2 = UUID.randomUUID();
        when(stateMapper.selectList(any())).thenReturn(List.of(state(t1, 1L, "PARSING"),
                state(t2, 2L, "SUCCESS")));

        List<DocumentStatusVO> result = service.listStatuses(7L);

        assertThat(result).hasSize(2);
        assertThat(result.get(0).getTaskId()).isEqualTo(t1);
        assertThat(result.get(1).getTaskId()).isEqualTo(t2);
        assertThat(result.get(1).getPipelineStatus()).isEqualTo("SUCCESS");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<QueryWrapper<Document>> docCap = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(documentMapper).selectList(docCap.capture());
        assertThat(docCap.getValue().getSqlSegment()).contains("tenant_id =");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<QueryWrapper<DocumentPipelineState>> stateCap = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(stateMapper).selectList(stateCap.capture());
        assertThat(stateCap.getValue().getSqlSegment()).contains("tenant_id =").contains("document_id IN");
    }

    @Test
    void listStatusesShouldReturnEmptyAndSkipStateQueryWhenNoDocs() {
        when(documentMapper.selectList(any())).thenReturn(Collections.emptyList());

        List<DocumentStatusVO> result = service.listStatuses(7L);

        assertThat(result).isEmpty();
        verify(stateMapper, never()).selectList(any());
    }

    @Test
    void listStatusesShouldKeepLatestStateWhenDuplicateDocumentId() {
        when(documentMapper.selectList(any())).thenReturn(List.of(doc(1L, "a.pdf", "NONE", 0)));
        UUID oldTask = UUID.randomUUID();
        UUID newTask = UUID.randomUUID();
        DocumentPipelineState older = state(oldTask, 1L, "PARSING");
        older.setCreateTime(LocalDateTime.of(2026, 1, 1, 0, 0));
        DocumentPipelineState newer = state(newTask, 1L, "CHUNKING");
        newer.setCreateTime(LocalDateTime.of(2026, 1, 2, 0, 0));
        // 乱序入 list，验证合并函数按 create_time 取最新
        when(stateMapper.selectList(any())).thenReturn(List.of(newer, older));

        List<DocumentStatusVO> result = service.listStatuses(7L);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).getTaskId()).isEqualTo(newTask);
        assertThat(result.get(0).getPipelineStatus()).isEqualTo("CHUNKING");
    }

    @Test
    void listStatusesShouldIgnoreOrphanState() {
        when(documentMapper.selectList(any())).thenReturn(List.of(doc(1L, "a.pdf", "NONE", 0)));
        // 孤儿 state：document_id 不在 docIds 中
        when(stateMapper.selectList(any())).thenReturn(List.of(state(UUID.randomUUID(), 999L, "FAILED")));

        List<DocumentStatusVO> result = service.listStatuses(7L);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).getTaskId()).isNull();
        assertThat(result.get(0).getPipelineStatus()).isNull();
    }

    @Test
    void listStatusesShouldFallBackStatusToMinusOneOnApprovalTerminal() {
        when(documentMapper.selectList(any())).thenReturn(List.of(
                doc(1L, "rejected.pdf", "REJECTED", 1),
                doc(2L, "expired.pdf", "EXPIRED", 1),
                doc(3L, "normal.pdf", "PUBLISHED", 2)));
        when(stateMapper.selectList(any())).thenReturn(List.of());

        List<DocumentStatusVO> result = service.listStatuses(7L);

        assertThat(result).hasSize(3);
        assertThat(result.get(0).getStatus()).isEqualTo(-1);
        assertThat(result.get(1).getStatus()).isEqualTo(-1);
        assertThat(result.get(2).getStatus()).isEqualTo(2);
    }

    @Test
    void listStatusesShouldMapNoStateDocToNullPipeline() {
        when(documentMapper.selectList(any())).thenReturn(List.of(doc(1L, "legacy.pdf", "NONE", 1)));
        when(stateMapper.selectList(any())).thenReturn(List.of());

        List<DocumentStatusVO> result = service.listStatuses(7L);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).getPipelineStatus()).isNull();
        assertThat(result.get(0).getTaskId()).isNull();
        assertThat(result.get(0).getFileName()).isEqualTo("legacy.pdf");
    }

    @Test
    void listStatusesShouldOrderByCreateTimeDesc() {
        when(documentMapper.selectList(any())).thenReturn(List.of(doc(1L, "a.pdf", "NONE", 0)));
        when(stateMapper.selectList(any())).thenReturn(List.of());

        service.listStatuses(7L);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<QueryWrapper<Document>> cap = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(documentMapper).selectList(cap.capture());
        assertThat(cap.getValue().getSqlSegment()).contains("ORDER BY create_time DESC");
    }

    private static Document doc(Long id, String fileName, String publishStatus, int status) {
        Document d = new Document();
        d.setId(id);
        d.setTenantId(7L);
        d.setFileName(fileName);
        d.setFileType("pdf");
        d.setFileSize(100L);
        d.setChunkCount(3);
        d.setPublishStatus(publishStatus);
        d.setStatus(status);
        d.setCreateTime(LocalDateTime.of(2026, 1, 1, 0, 0));
        return d;
    }

    private static DocumentPipelineState state(UUID taskId, Long documentId, String status) {
        DocumentPipelineState s = new DocumentPipelineState();
        s.setTaskId(taskId);
        s.setDocumentId(documentId);
        s.setTenantId(7L);
        s.setStatus(status);
        s.setStep("ParseStep");
        s.setRetryCount(0);
        return s;
    }
}
