package com.company.rag.agent.checkpoint;

import com.company.rag.agent.approve.ToolApprovalRequestMapper;
import com.company.rag.agent.config.ApprovalProperties;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.mapper.TenantMapper;
import com.company.rag.tenant.model.Tenant;
import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link CheckpointReclaimJob} 单元测试 —— 覆盖正常 / 边界 / 异常。
 *
 * <p>DB 侧语义（{@code resume_started_at} 判定、保留期窗口）由 SQL 自身保证，这里 mock JdbcTemplate/Mapper，
 * 守的是本类真正会出事的三件事：
 * ① 跨 schema 清理<b>必须</b>带 schema 限定（裸表名随 search_path 漂移 → 跨租户误删，spec §6.6-3）；
 * ② 僵尸判定基准只能是 {@code resume_started_at}，出现 {@code decided_at} 即「决策延迟被误杀 →
 * 高危工具重复执行」（spec §7-21/§7-22）；
 * ③ 多实例锁与单租户异常隔离。
 */
class CheckpointReclaimJobTest {

    private ToolApprovalRequestMapper approvalMapper;
    private ApprovalProperties props;
    private TenantMapper tenantMapper;
    private JdbcTemplate jdbcTemplate;
    private RedissonClient redissonClient;
    private RLock lock;
    private CheckpointReclaimJob job;

    @BeforeEach
    void setUp() throws InterruptedException {
        approvalMapper = mock(ToolApprovalRequestMapper.class);
        props = new ApprovalProperties();
        props.setEnabled(true);
        props.setCheckpointRetentionDays(7);
        props.setResumeZombieMinutes(5);
        tenantMapper = mock(TenantMapper.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        redissonClient = mock(RedissonClient.class);
        lock = mock(RLock.class);
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        job = new CheckpointReclaimJob(approvalMapper, props, tenantMapper, jdbcTemplate, redissonClient);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private Tenant tenant(Long id, String schema) {
        Tenant t = new Tenant();
        t.setId(id);
        t.setSchemaName(schema);
        return t;
    }

    /**
     * 让 mock 的 {@code query(...)} 真正回调 extractor，并用一个游标式 {@code ResultSet} 吐出给定 thread_id。
     * 用迭代器驱动 next/getString，避免逐条 thenReturn 在条数变化时错位。
     */
    @SuppressWarnings("unchecked")
    private void stubOrphanThreadIds(List<String> threadIds) throws Exception {
        java.util.Iterator<String> cursor = threadIds.iterator();
        ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenAnswer(inv -> cursor.hasNext());
        when(rs.getString(1)).thenAnswer(inv -> cursor.next());
        when(jdbcTemplate.query(anyString(), any(ResultSetExtractor.class), any(Object[].class)))
                .thenAnswer(inv -> ((ResultSetExtractor<Object>) inv.getArgument(1)).extractData(rs));
    }

    // ---------- 僵尸续跑回收（§7-21） ----------

    @Test
    void reclaimZombieResume_thresholdFromResumeStartedAt_notDecidedAt() {
        ArgumentCaptor<OffsetDateTime> threshold = ArgumentCaptor.forClass(OffsetDateTime.class);

        job.reclaimZombieResume(1001L, "tenant_acme");

        verify(approvalMapper).reclaimZombieResume(eq(1001L), threshold.capture());
        OffsetDateTime now = OffsetDateTime.now();
        assertTrue(threshold.getValue().isBefore(now.minusMinutes(props.getResumeZombieMinutes() - 1)),
                "阈值应约为 now - resumeZombieMinutes，实际=" + threshold.getValue());
        assertTrue(threshold.getValue().isAfter(now.minusMinutes(props.getResumeZombieMinutes() + 1)));
    }

    @Test
    void zombieReclaimSql_judgesOnlyByResumeStartedAt_neverDecidedAt() throws Exception {
        // §7-22：用 decided_at 判定会把「决策后延迟续跑」误杀 → 放行第二条续跑 → 高危工具执行两次
        String sql = sqlOf("reclaimZombieResume");
        assertTrue(sql.contains("resume_started_at <"), "僵尸判定必须按 resume_started_at：" + sql);
        assertFalse(sql.contains("decided_at"), "僵尸判定绝不能引用 decided_at：" + sql);
        assertFalse(sql.contains("resume_attempts"), "回收不得递增 resume_attempts：" + sql);
        assertTrue(sql.contains("resume_state = 'RUNNING'"), "只能回收 RUNNING：" + sql);
        assertTrue(sql.contains("approval_mode = 'GRAPH'"), "SYNC 单没有 resume_state：" + sql);
    }

    @Test
    void claimResumeSql_enforcesRetryCap() throws Exception {
        // §7-23：重试上限由抢占 SQL 把守，僵尸回收不递增 attempts 才不会绕过上限
        String sql = sqlOf("claimResume");
        assertTrue(sql.contains("COALESCE(resume_attempts, 0) < #{maxAttempts}"), sql);
        assertTrue(sql.contains("resume_state IN ('NONE', 'FAILED')"), sql);
        // 按轮划断：不限定 epoch 时，历史轮次的 attempts 会跨轮累积，合法多轮审批被误判为重试耗尽
        assertTrue(sql.contains("COALESCE(resume_epoch, 0) = #{resumeEpoch}"),
                "抢占必须限定目标轮次，否则 resume_attempts 跨轮累积：" + sql);
    }

    @Test
    void convergeTimeoutSql_requiresPendingStatus() throws Exception {
        // §7-8：条件更新是并发幂等的唯一保障，去掉 status='PENDING' 就会覆盖终态
        String sql = sqlOf("convergeTimeout");
        assertTrue(sql.contains("status = 'PENDING'"), sql);
        assertTrue(sql.contains("COALESCE(approval_mode, 'SYNC') = #{approvalMode}"), "存量 NULL 模式需兜底：" + sql);
    }

    private static String sqlOf(String methodName) throws Exception {
        for (java.lang.reflect.Method m : ToolApprovalRequestMapper.class.getDeclaredMethods()) {
            if (m.getName().equals(methodName)) {
                Update update = m.getAnnotation(Update.class);
                assertTrue(update != null, methodName + " 应为 @Update");
                return String.join(" ", update.value());
            }
        }
        throw new AssertionError("Mapper 上找不到方法：" + methodName);
    }

    // ---------- 孤儿 checkpoint 清理（§6.6-3） ----------

    @Test
    void reclaimOrphanCheckpoints_allThreeStatementsAreSchemaQualified() throws Exception {
        stubOrphanThreadIds(List.of("11111111-1111-1111-1111-111111111111"));
        Connection conn = mock(Connection.class);
        Array uuidArray = mock(Array.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(conn.createArrayOf(eq("uuid"), any())).thenReturn(uuidArray);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeUpdate()).thenReturn(1);
        stubExecute(conn);

        int released = job.reclaimOrphanCheckpoints("tenant_acme", 1001L);

        assertEquals(1, released);
        ArgumentCaptor<String> selectSql = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).query(selectSql.capture(), any(ResultSetExtractor.class), any(Object[].class));
        ArgumentCaptor<String> dml = ArgumentCaptor.forClass(String.class);
        verify(conn, org.mockito.Mockito.times(2)).prepareStatement(dml.capture());

        String select = selectSql.getValue();
        assertTrue(select.contains("tenant_acme.GraphThread"), "SELECT 必须带 schema：" + select);
        assertTrue(select.contains("tenant_acme.GraphCheckpoint"), "SELECT 必须带 schema：" + select);
        // 裸表名会打到 search_path 首位的 schema，直接跨租户误删
        assertFalse(select.matches("(?s).*FROM\\s+GraphThread.*"), "SELECT 出现裸表名：" + select);
        for (String sql : dml.getAllValues()) {
            assertTrue(sql.contains("tenant_acme.GraphCheckpoint") || sql.contains("tenant_acme.GraphThread"),
                    "DML 必须带 schema：" + sql);
        }
        // DELETE 与 UPDATE 各建一次 uuid 数组（两个独立 ConnectionCallback）
        verify(conn, org.mockito.Mockito.times(2)).createArrayOf(eq("uuid"), any());
        verify(uuidArray, org.mockito.Mockito.times(2)).free();
    }

    @Test
    void reclaimOrphanCheckpoints_bindsAgentPrefixAndRetentionDays() throws Exception {
        stubOrphanThreadIds(List.of());

        int released = job.reclaimOrphanCheckpoints("tenant_acme", 1001L);

        assertEquals(0, released);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate).query(anyString(), any(ResultSetExtractor.class), args.capture());
        assertEquals("ag:%", args.getValue()[0], "只能清 agent 挂起线程，不能碰 workflow 线程");
        assertEquals(7, args.getValue()[1], "保留期须走参数绑定（make_interval），不拼字面量");
        verify(jdbcTemplate, never()).execute(any(ConnectionCallback.class));
    }

    @Test
    void reclaimOrphanCheckpoints_nonUuidThreadId_skippedWithoutBreaking() throws Exception {
        stubOrphanThreadIds(List.of("not-a-uuid"));

        assertEquals(0, job.reclaimOrphanCheckpoints("tenant_acme", 1001L));

        verify(jdbcTemplate, never()).execute(any(ConnectionCallback.class));
    }

    @Test
    void reclaimOrphanCheckpoints_queryFails_returnsZeroWithoutDml() {
        when(jdbcTemplate.query(anyString(), any(ResultSetExtractor.class), any(Object[].class)))
                .thenThrow(new RuntimeException("模拟表不存在/权限不足"));

        assertEquals(0, job.reclaimOrphanCheckpoints("tenant_acme", 1001L));

        verify(jdbcTemplate, never()).execute(any(ConnectionCallback.class));
    }

    @SuppressWarnings("unchecked")
    private void stubExecute(Connection conn) throws Exception {
        when(jdbcTemplate.execute(any(ConnectionCallback.class)))
                .thenAnswer(inv -> ((ConnectionCallback<Integer>) inv.getArgument(0)).doInConnection(conn));
    }

    // ---------- schema 白名单 / 租户遍历 ----------

    @Test
    void reclaimTenant_illegalSchemaName_rejectedBeforeAnySql() {
        int released = job.reclaimTenant("tenant_acme; DROP TABLE x", 1001L);

        assertEquals(0, released);
        verify(jdbcTemplate, never()).query(anyString(), any(ResultSetExtractor.class), any(Object[].class));
        verify(approvalMapper, never()).reclaimZombieResume(anyLong(), any());
    }

    @Test
    void reclaimAll_lockNotAcquired_skipsTenant() throws InterruptedException {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenReturn(List.of("tenant_acme"));
        when(tenantMapper.selectOne(any())).thenReturn(tenant(1001L, "tenant_acme"));

        job.reclaimAll();

        verify(redissonClient).getLock(CheckpointReclaimJob.RECLAIM_LOCK_PREFIX + "1001");
        verify(approvalMapper, never()).reclaimZombieResume(anyLong(), any());
        verify(lock, never()).unlock();
    }

    @Test
    void reclaimAll_zombieBeforeCheckpoint_andReleasesLock() throws Exception {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenReturn(List.of("tenant_acme"));
        when(tenantMapper.selectOne(any())).thenReturn(tenant(1001L, "tenant_acme"));
        stubOrphanThreadIds(List.of());

        job.reclaimAll();

        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(approvalMapper, jdbcTemplate);
        inOrder.verify(approvalMapper).reclaimZombieResume(eq(1001L), any(OffsetDateTime.class));
        inOrder.verify(jdbcTemplate).query(anyString(), any(ResultSetExtractor.class), any(Object[].class));
        verify(lock).unlock();
    }

    @Test
    void reclaimAll_oneTenantThrows_othersStillReclaimed() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class)))
                .thenReturn(List.of("tenant_bad", "tenant_good"));
        when(tenantMapper.selectOne(any()))
                .thenThrow(new RuntimeException("模拟反查失败"))
                .thenReturn(tenant(2002L, "tenant_good"));
        when(jdbcTemplate.query(anyString(), any(ResultSetExtractor.class), any(Object[].class)))
                .thenThrow(new RuntimeException("模拟查询失败"));

        job.reclaimAll();

        verify(approvalMapper).reclaimZombieResume(eq(2002L), any(OffsetDateTime.class));
    }

    @Test
    void reclaimAll_schemaEnumerationFails_skipsRound() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class)))
                .thenThrow(new RuntimeException("DB 不可用"));

        job.reclaimAll();

        verify(approvalMapper, never()).reclaimZombieResume(anyLong(), any());
    }

    @Test
    void start_whenApprovalDisabled_doesNotSchedule() {
        props.setEnabled(false);

        job.start();

        verify(jdbcTemplate, never()).queryForList(anyString(), eq(String.class));
    }

    @Test
    void reclaimZombieResume_clearsTenantContextAfterRun() {
        job.reclaimZombieResume(1001L, "tenant_acme");

        assertTrue(TenantContext.getSchema() == null || TenantContext.getSchema().isBlank(),
                "回收后必须清理 schema 上下文，否则调度线程下一轮落到错误租户");
    }

    @Test
    void defaultRetentionAndZombieConfig_areSane() {
        ApprovalProperties fresh = new ApprovalProperties();
        assertTrue(fresh.getCheckpointRetentionDays() > 0);
        // 僵尸阈值过短会误杀正在执行的续跑；与续跑流总超时同量级及以上才安全
        assertTrue(fresh.getResumeZombieMinutes() >= 5,
                "僵尸阈值不得小于 5 分钟，否则误杀正常续跑：" + fresh.getResumeZombieMinutes());
    }
}
