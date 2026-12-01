package com.company.rag.document.pipeline;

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
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.AbstractMap;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 发布态自愈收敛器：FAILED+VECTORIZE+PUBLISHING 的带上限自动重投。
 *
 * <p>覆盖：扫描 SQL 护栏（终态冷却 + retry_count 上限）、CAS 抢占成功/失败、
 * 重投异常隔离、RLS 租户连接约束（SET/RESET app.tenant_id）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DocumentPublishingSelfHealerTest {

    private static final Long TENANT_ID = 7L;
    private static final Long DOC_ID = 100L;
    private static final String SCHEMA = "tenant_7";

    @Mock
    private JdbcTemplate jdbcTemplate;
    @Mock
    private DocumentPipelineService pipelineService;

    private DocumentPublishingSelfHealer healer;
    private SimpleMeterRegistry meters;
    private final UUID taskId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        meters = new SimpleMeterRegistry();
        healer = new DocumentPublishingSelfHealer(jdbcTemplate, pipelineService, meters);
        ReflectionTestUtils.setField(healer, "enabled", true);
        ReflectionTestUtils.setField(healer, "staleThresholdMinutes", 5);
        ReflectionTestUtils.setField(healer, "maxRetries", 3);
    }

    private DocumentPublishingSelfHealer.SelfHealingRow row(int retryCount) {
        return new DocumentPublishingSelfHealer.SelfHealingRow(taskId, DOC_ID, TENANT_ID, SCHEMA, retryCount);
    }

    /** 让 jdbcTemplate.execute(ConnectionCallback) 真正执行回调（模拟同一连接上的 SET + 查询/更新）。 */
    private void routeCallbacksTo(Connection conn) {
        when(jdbcTemplate.execute(any(ConnectionCallback.class))).thenAnswer(inv ->
                ((ConnectionCallback<?>) inv.getArgument(0)).doInConnection(conn));
    }

    @Test
    @SuppressWarnings("unchecked")
    void collectRowsSqlMustGuardStaleAndRetryCap() throws Exception {
        when(jdbcTemplate.query(anyString(), any(RowMapper.class)))
                .thenReturn(List.of(new AbstractMap.SimpleEntry<>(SCHEMA, TENANT_ID)));
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), any())).thenReturn(1);
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), any(), any())).thenReturn(1);

        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        ResultSet rs = mock(ResultSet.class);
        when(conn.createStatement()).thenReturn(stmt);
        when(stmt.executeQuery(anyString())).thenReturn(rs);
        when(rs.next()).thenReturn(false);
        routeCallbacksTo(conn);

        healer.scanOnce();

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(stmt, atLeastOnce()).executeQuery(sql.capture());
        String scan = sql.getAllValues().stream()
                .filter(s -> s.contains("document_pipeline_state")).findFirst().orElse("");
        // 判据三要素：真失败终态 + 生效阶段 + 发布态悬空；护栏两要素：冷却期 + 重试上限
        assertThat(scan).contains("FAILED").contains("VECTORIZE").contains("PUBLISHING");
        assertThat(scan).contains("retry_count").contains("update_time");
        // RLS：必须同一连接设置租户身份，否则扫描恒空（与启动补偿同一约束）
        ArgumentCaptor<String> tenantSql = ArgumentCaptor.forClass(String.class);
        verify(stmt, atLeastOnce()).execute(tenantSql.capture());
        assertThat(tenantSql.getAllValues()).contains("SET app.tenant_id = " + TENANT_ID);
        assertThat(tenantSql.getAllValues()).contains("SET app.tenant_id = 0");
    }

    @Test
    void claimWonShouldReplayPostFlowUnderTenantContext() throws Exception {
        TenantContext.clear();
        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        when(conn.createStatement()).thenReturn(stmt);
        when(stmt.executeUpdate(anyString())).thenReturn(1);   // CAS 抢到
        routeCallbacksTo(conn);

        healer.dispatch(row(0));

        verify(pipelineService).resumeVectorize(taskId, TENANT_ID);
        // 结束后必须清理，防调度线程复用时租户身份串扰
        assertThat(TenantContext.getTenantId()).isNull();
        assertThat(TenantContext.getSchema()).isNull();
    }

    @Test
    void claimLostToConcurrencyShouldNotReplay() throws Exception {
        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        when(conn.createStatement()).thenReturn(stmt);
        when(stmt.executeUpdate(anyString())).thenReturn(0);   // 已被人工 retryStep 等抢先
        routeCallbacksTo(conn);

        healer.dispatch(row(0));

        verify(pipelineService, never()).resumeVectorize(any(), any());
    }

    @Test
    void claimSqlMustBeConditionalCas() throws Exception {
        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        when(conn.createStatement()).thenReturn(stmt);
        when(stmt.executeUpdate(anyString())).thenReturn(1);
        routeCallbacksTo(conn);

        healer.dispatch(row(0));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(stmt).executeUpdate(sql.capture());
        // CAS 必须带 status 与 retry_count 双条件：防并发双投、防越过上限
        assertThat(sql.getValue()).contains("status = 'FAILED'")
                .contains("retry_count <").contains("retry_count + 1")
                .contains("VECTORIZING");
    }

    @Test
    void replayFailureShouldNotEscapeAndMustCount() throws Exception {
        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        when(conn.createStatement()).thenReturn(stmt);
        when(stmt.executeUpdate(anyString())).thenReturn(1);
        routeCallbacksTo(conn);
        when(pipelineService.resumeVectorize(taskId, TENANT_ID))
                .thenThrow(new IllegalStateException("embedding 仍然失败"));

        assertThatCode(() -> healer.dispatch(row(1))).doesNotThrowAnyException();

        assertThat(meters.counter("publishing_self_healing_failure").count()).isEqualTo(1.0);
    }

    @Test
    void exhaustedRetriesMustNotBeReplayed() {
        // retry_count 已达上限的行即使被扫到（并发窗口），dispatch 也必须拒绝
        healer.dispatch(row(3));

        verify(pipelineService, never()).resumeVectorize(any(), any());
    }
}
