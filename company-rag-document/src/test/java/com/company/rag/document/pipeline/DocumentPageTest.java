package com.company.rag.document.pipeline;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.company.rag.document.entity.Document;
import com.company.rag.document.mapper.DocumentMapper;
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
 * 文档分页单测。项目未注册 PaginationInnerInterceptor，Service 手写 LIMIT/OFFSET + count，
 * 因此必须守住：参数收敛、count 与列表同一 WHERE 基、空集合短路、装配口径与 listStatuses 一致。
 */
@ExtendWith(MockitoExtension.class)
class DocumentPageTest {

    @Mock
    private DocumentMapper documentMapper;
    @Mock
    private DocumentPipelineStateMapper stateMapper;

    private DocumentPipelineServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new DocumentPipelineServiceImpl(documentMapper, stateMapper, null, null, null);
    }

    @Test
    void shouldClampParamsAndWriteLimitOffset() {
        when(documentMapper.selectCount(any())).thenReturn(5L);
        when(documentMapper.selectList(any())).thenReturn(List.of(doc(1L, "a.pdf")));
        when(stateMapper.selectList(any())).thenReturn(Collections.emptyList());

        DocumentPageVO result = service.pageStatuses(7L, -3, 999, null, null, null);

        assertThat(result.getPage()).isEqualTo(1);
        assertThat(result.getSize()).isEqualTo(200);
        assertThat(result.getTotal()).isEqualTo(5L);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<QueryWrapper<Document>> cap = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(documentMapper).selectList(cap.capture());
        assertThat(cap.getValue().getSqlSegment()).contains("LIMIT 200 OFFSET 0");
    }

    @Test
    void shouldComputeOffsetFromPageAndSize() {
        when(documentMapper.selectCount(any())).thenReturn(31L);
        when(documentMapper.selectList(any())).thenReturn(List.of(doc(1L, "a.pdf")));
        when(stateMapper.selectList(any())).thenReturn(Collections.emptyList());

        service.pageStatuses(7L, 3, 10, null, null, null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<QueryWrapper<Document>> cap = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(documentMapper).selectList(cap.capture());
        assertThat(cap.getValue().getSqlSegment()).contains("LIMIT 10 OFFSET 20");
    }

    @Test
    void countAndListMustShareSameWhereBasis() {
        when(documentMapper.selectCount(any())).thenReturn(7L);
        when(documentMapper.selectList(any())).thenReturn(List.of(doc(1L, "report.pdf")));
        when(stateMapper.selectList(any())).thenReturn(Collections.emptyList());

        service.pageStatuses(7L, 2, 3, "report", null, "NONE");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<QueryWrapper<Document>> countCap = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(documentMapper).selectCount(countCap.capture());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<QueryWrapper<Document>> listCap = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(documentMapper).selectList(listCap.capture());
        // 两条语句必须带同样的筛选条件，否则 total 与当前页对不上
        assertThat(countCap.getValue().getSqlSegment()).contains("file_name LIKE", "publish_status =");
        assertThat(listCap.getValue().getSqlSegment()).contains("file_name LIKE", "publish_status =");
        assertThat(listCap.getValue().getSqlSegment()).contains("LIMIT 3 OFFSET 3");
        // count 不得带分页语句
        assertThat(countCap.getValue().getSqlSegment()).doesNotContain("LIMIT");
    }

    @Test
    void pipelineStatusShouldFilterByStateTableAndShortCircuitWhenEmpty() {
        when(stateMapper.selectList(any())).thenReturn(Collections.emptyList());

        DocumentPageVO result = service.pageStatuses(7L, 1, 20, null, "FAILED", null);

        assertThat(result.getRecords()).isEmpty();
        assertThat(result.getTotal()).isZero();
        verify(documentMapper, never()).selectCount(any());
        verify(documentMapper, never()).selectList(any());
    }

    @Test
    void pipelineStatusShouldRestrictDocumentIdsAndKeepDedup() {
        when(stateMapper.selectList(any())).thenReturn(List.of(
                state(1L, "FAILED"), state(1L, "FAILED"), state(2L, "FAILED")));
        when(documentMapper.selectCount(any())).thenReturn(2L);
        when(documentMapper.selectList(any())).thenReturn(List.of(doc(1L, "a.pdf")));

        DocumentPageVO result = service.pageStatuses(7L, 1, 20, null, "FAILED", null);

        assertThat(result.getRecords()).hasSize(1);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<QueryWrapper<Document>> cap = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(documentMapper).selectCount(cap.capture());
        assertThat(cap.getValue().getSqlSegment()).contains("id IN");
    }

    @Test
    void pageShouldUseSameStatusAssemblyAsList() {
        when(documentMapper.selectCount(any())).thenReturn(1L);
        when(documentMapper.selectList(any())).thenReturn(List.of(doc(1L, "a.pdf")));
        UUID task = UUID.randomUUID();
        DocumentPipelineState older = state(task, 1L, "SUCCESS");
        older.setCreateTime(LocalDateTime.of(2026, 1, 1, 0, 0));
        DocumentPipelineState newer = state(task, 1L, "FAILED");
        newer.setCreateTime(LocalDateTime.of(2026, 1, 2, 0, 0));
        when(stateMapper.selectList(any())).thenReturn(List.of(older, newer));

        DocumentPageVO result = service.pageStatuses(7L, 1, 20, null, null, null);

        assertThat(result.getRecords()).hasSize(1);
        // 1:1 取 create_time 最新的一条，与 listStatuses 完全同口径
        assertThat(result.getRecords().get(0).getTaskId()).isEqualTo(task);
        assertThat(result.getRecords().get(0).getPipelineStatus()).isEqualTo("FAILED");
    }

    private static Document doc(Long id, String name) {
        Document d = new Document();
        d.setId(id);
        d.setFileName(name);
        d.setFileType("pdf");
        d.setStatus(0);
        d.setPublishStatus("NONE");
        return d;
    }

    private static DocumentPipelineState state(Long docId, String status) {
        return state(UUID.randomUUID(), docId, status);
    }

    private static DocumentPipelineState state(UUID taskId, Long docId, String status) {
        DocumentPipelineState s = new DocumentPipelineState();
        s.setTaskId(taskId);
        s.setDocumentId(docId);
        s.setStatus(status);
        return s;
    }
}
