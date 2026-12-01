package com.company.rag.document.pipeline;

import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.tenant.context.TenantContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.AbstractMap;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 补偿扫描分流（设计 §4.6 表全 7 行）+ 枚举驱动扫描集合 + 联表取 publish_status。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DocumentPipelineCompensationTest {

    private static final Long TENANT_ID = 7L;
    private static final Long DOC_ID = 100L;
    private static final String SCHEMA = "tenant_7";

    @Mock
    private JdbcTemplate jdbcTemplate;
    @Mock
    private DocumentPipelineProcessor processor;
    @Mock
    private DocumentPublishService publishService;
    @Mock
    private DocumentPipelineService pipelineService;

    private DocumentPipelineCompensation compensation;
    private SimpleMeterRegistry meters;
    private final UUID taskId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        meters = new SimpleMeterRegistry();
        compensation = new DocumentPipelineCompensation(
                jdbcTemplate, processor, publishService, pipelineService, meters);
    }

    private DocumentPipelineCompensation.CompensationRow row(PipelineStatus status, String publishStatus) {
        return row(status, publishStatus, false);
    }

    private DocumentPipelineCompensation.CompensationRow row(PipelineStatus status, String publishStatus,
                                                            boolean hasPendingTicket) {
        return new DocumentPipelineCompensation.CompensationRow(
                taskId, DOC_ID, TENANT_ID, SCHEMA, status.name(), "VECTORIZE", "/tmp/x.pdf", publishStatus,
                hasPendingTicket);
    }

    @Test
    void nonTerminalInListShouldBeEnumDrivenAndExcludeTerminals() {
        String in = DocumentPipelineCompensation.nonTerminalInList();
        // 枚举驱动：新增枚举值不会漏进/错进扫描集合（S2'）
        for (PipelineStatus s : PipelineStatus.values()) {
            assertThat(in.contains("'" + s.name() + "'")).isEqualTo(!s.isTerminal());
        }
        assertThat(in).contains("'PENDING_APPROVAL'");
    }

    @Test
    void collectRowsShouldSetTenantIdOnSameConnectionAndJoinDocument() throws Exception {
        // 第 1 次 query 返回「schema + tenantId」，扫描 SQL 改走 ConnectionCallback 以复用同一连接
        when(jdbcTemplate.query(anyString(), any(RowMapper.class)))
                .thenReturn(List.of(new AbstractMap.SimpleEntry<>(SCHEMA, TENANT_ID)));
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), any(), any())).thenReturn(1);
        // canCheckApprovalTicket 的列存在性检查是 3 参重载（单参数），必须单独 stub，
        // 否则判据被降级为「无审批单表」，扫描 SQL 里根本不会出现 workflow_approval_task。
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), any())).thenReturn(1);

        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        ResultSet rs = mock(ResultSet.class);
        when(conn.createStatement()).thenReturn(stmt);
        when(stmt.executeQuery(anyString())).thenReturn(rs);
        when(rs.next()).thenReturn(false);
        when(jdbcTemplate.execute(any(ConnectionCallback.class))).thenAnswer(inv ->
                ((ConnectionCallback<?>) inv.getArgument(0)).doInConnection(conn));

        compensation.run(new org.springframework.boot.DefaultApplicationArguments());

        // RLS 修复：扫描前必须在同一连接上设置 app.tenant_id，否则 current_tenant_id()=0 会过滤掉全部行
        ArgumentCaptor<String> executeSql = ArgumentCaptor.forClass(String.class);
        verify(stmt, org.mockito.Mockito.atLeastOnce()).execute(executeSql.capture());
        assertThat(executeSql.getAllValues()).contains("SET app.tenant_id = " + TENANT_ID);
        // 连接归还池前必须显式置 0（不能用 RESET，RESET 后 GUC 为空串会导致 current_tenant_id() 抛异常）
        assertThat(executeSql.getAllValues()).contains("SET app.tenant_id = 0");

        // §4.6 约束：分流依赖 publish_status，必须联表带出
        ArgumentCaptor<String> querySql = ArgumentCaptor.forClass(String.class);
        verify(stmt, org.mockito.Mockito.atLeastOnce()).executeQuery(querySql.capture());
        assertThat(querySql.getAllValues()).anySatisfy(s ->
                assertThat(s).contains("rag_document").contains("publish_status"));
        // R14 判据必须交叉校验审批单：扫描 SQL 需带出「是否还有在途 PENDING 审批单」
        assertThat(querySql.getAllValues()).anySatisfy(s ->
                assertThat(s).contains("workflow_approval_task").contains("has_pending_ticket"));
    }

    @Test
    void successWithPublishingShouldReconcile() {
        when(publishService.reconcilePublished(DOC_ID, TENANT_ID)).thenReturn(true);

        compensation.dispatch(row(PipelineStatus.SUCCESS, DocumentPublishService.PUBLISHING));

        verify(publishService).reconcilePublished(DOC_ID, TENANT_ID);
    }

    @Test
    void reconcileShouldRunUnderTenantContextAndClearAfterwards() {
        // R12 对账走 MyBatis，TenantSchemaInterceptor 依赖 ThreadLocal 里的租户上下文；
        // 补偿线程不 apply 快照会被拦截器落到 search_path=public → rag_document 不存在 → 对账静默失败。
        // 这里在调用点当场断言上下文已就位（模拟 dispatch 跑在线程池线程、初始无上下文）。
        TenantContext.clear();
        when(publishService.reconcilePublished(DOC_ID, TENANT_ID)).thenAnswer(inv -> {
            assertThat(TenantContext.getTenantId()).isEqualTo(TENANT_ID);
            assertThat(TenantContext.getSchema()).isEqualTo(SCHEMA);
            return true;
        });

        compensation.dispatch(row(PipelineStatus.SUCCESS, DocumentPublishService.PUBLISHING));

        verify(publishService).reconcilePublished(DOC_ID, TENANT_ID);
        // 与 runPostFlow 同型：处置完必须清理，防止线程复用时租户身份串扰
        assertThat(TenantContext.getTenantId()).isNull();
        assertThat(TenantContext.getSchema()).isNull();
    }

    @Test
    void reconcileReturningFalseShouldNotThrow() {
        when(publishService.reconcilePublished(DOC_ID, TENANT_ID)).thenReturn(false);

        compensation.dispatch(row(PipelineStatus.SUCCESS, DocumentPublishService.PUBLISHING));

        verify(publishService).reconcilePublished(DOC_ID, TENANT_ID);
    }

    @Test
    void failedWithPublishingShouldOnlyAlarmWithoutReplay() {
        compensation.dispatch(row(PipelineStatus.FAILED, DocumentPublishService.PUBLISHING));

        verify(pipelineService, never()).resumeVectorize(any(), any());
        verify(processor, never()).processTask(any());
        assertThat(meters.counter("approval_publishing_failed").count()).isEqualTo(1.0);
    }

    @Test
    void pendingApprovalWithPublishingShouldReplayPostFlowDirectly() {
        // R14：直连 resumeVectorize，不经 submitVectorize/管道队列
        compensation.dispatch(row(PipelineStatus.PENDING_APPROVAL, DocumentPublishService.PUBLISHING));

        verify(pipelineService).resumeVectorize(taskId, TENANT_ID);
    }

    @Test
    void pendingApprovalWithPublishingButLiveTicketMustNotReplay() {
        // R14 判据缺口（真机实测踩出）：审批单还在 PENDING 时，发布态落到 PUBLISHING 不代表
        // 「决策已提交」——重投会跑完向量化并 markPublished，使后续真审批必然撞非法迁移，
        // 审批单永久变成不可审批的死单。故有在途审批单时一律不重投，交人工审批收敛。
        compensation.dispatch(row(PipelineStatus.PENDING_APPROVAL,
                DocumentPublishService.PUBLISHING, true));

        verify(pipelineService, never()).resumeVectorize(any(), any());
        verify(processor, never()).processTask(any());
        verify(publishService, never()).markPublished(any(), any());
        verify(publishService, never()).reconcilePublished(any(), any());
        assertThat(meters.counter("approval_publishing_with_pending_ticket").count()).isEqualTo(1.0);
    }

    @Test
    void pendingApprovalWithPendingApprovalShouldOnlyAlarm() {
        compensation.dispatch(row(PipelineStatus.PENDING_APPROVAL, DocumentPublishService.PENDING_APPROVAL));

        verify(pipelineService, never()).resumeVectorize(any(), any());
        verify(processor, never()).processTask(any());
        assertThat(meters.counter("approval_state_without_ticket").count()).isEqualTo(1.0);
    }

    @Test
    void pendingApprovalWithOtherPublishStatusShouldNotTouchState() {
        compensation.dispatch(row(PipelineStatus.PENDING_APPROVAL, DocumentPublishService.NONE));

        verify(pipelineService, never()).resumeVectorize(any(), any());
        verify(processor, never()).processTask(any());
        verify(publishService, never()).markPublished(any(), any());
    }

    @Test
    void vectorizingShouldReplayPostFlowRegardlessOfPublishStatus() {
        compensation.dispatch(row(PipelineStatus.VECTORIZING, DocumentPublishService.NONE));

        verify(pipelineService).resumeVectorize(taskId, TENANT_ID);
    }

    @Test
    void preFlowNonTerminalShouldReplayFullPipeline() {
        for (PipelineStatus s : List.of(PipelineStatus.PENDING, PipelineStatus.PARSING,
                PipelineStatus.CHUNKING, PipelineStatus.RAG_INGEST)) {
            compensation.dispatch(row(s, DocumentPublishService.NONE));
        }

        ArgumentCaptor<PipelineTask> captor = ArgumentCaptor.forClass(PipelineTask.class);
        verify(processor, org.mockito.Mockito.times(4)).processTask(captor.capture());
        assertThat(captor.getAllValues()).allSatisfy(t -> {
            assertThat(t.getTaskId()).isEqualTo(taskId);
            assertThat(t.getExpectedSchema()).isEqualTo(SCHEMA);
            assertThat(t.getTenantSnapshot()).isNotNull();
        });
    }

    @Test
    void missingDocumentRowShouldFallBackToNoneBranch() {
        // LEFT JOIN 缺 rag_document 行 → publish_status 为 null → 按 NONE 兜底，不得 NPE
        compensation.dispatch(row(PipelineStatus.PENDING_APPROVAL, null));

        verify(pipelineService, never()).resumeVectorize(any(), any());
    }

    @Test
    void postFlowFailureShouldNotBreakOtherRows() {
        when(pipelineService.resumeVectorize(eq(taskId), eq(TENANT_ID)))
                .thenThrow(new IllegalStateException("schema 校验失败"));

        compensation.dispatch(row(PipelineStatus.VECTORIZING, DocumentPublishService.PUBLISHING));

        // dispatch 内部吞掉单行异常，run() 的整轮补偿继续
        verify(pipelineService).resumeVectorize(taskId, TENANT_ID);
    }
}
