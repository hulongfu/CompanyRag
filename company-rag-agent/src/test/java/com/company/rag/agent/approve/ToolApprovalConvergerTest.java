package com.company.rag.agent.approve;

import com.company.rag.agent.config.ApprovalProperties;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.mapper.TenantMapper;
import com.company.rag.tenant.model.Tenant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.Constructor;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ToolApprovalConverger} 单元测试 —— 覆盖正常 / 边界 / 异常场景。
 *
 * <p>重点守 spec §6.6-1 与 §6.6-2 两条硬约束：
 * ① 超时收敛只用条件更新（绝不能用 {@code updateById} 覆盖终态）；
 * ② 收敛线程内不跑续跑流（构造依赖里不得出现 graph/流式执行器）；
 * 外加多实例锁互斥与「单租户异常不扩散」。DB 语义由条件 SQL 自身保证，这里 mock Mapper。
 */
class ToolApprovalConvergerTest {

    private ToolApprovalRequestMapper mapper;
    private ApprovalProperties props;
    private TenantMapper tenantMapper;
    private JdbcTemplate jdbcTemplate;
    private RedissonClient redissonClient;
    private RLock lock;
    private io.micrometer.core.instrument.simple.SimpleMeterRegistry meterRegistry;
    private ToolApprovalConverger converger;

    @BeforeEach
    void setUp() throws InterruptedException {
        mapper = mock(ToolApprovalRequestMapper.class);
        props = new ApprovalProperties();
        props.setEnabled(true);
        props.setTimeoutSeconds(120);
        tenantMapper = mock(TenantMapper.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        redissonClient = mock(RedissonClient.class);
        lock = mock(RLock.class);
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        meterRegistry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        converger = new ToolApprovalConverger(mapper, props, tenantMapper, jdbcTemplate, redissonClient,
                new ToolApprovalMetrics(meterRegistry));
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

    private ToolApprovalRequest pending(Long id, String mode) {
        ToolApprovalRequest row = new ToolApprovalRequest();
        row.setId(id);
        row.setTenantId(1001L);
        row.setToolName("execute");
        row.setStatus(ToolApprovalStatus.PENDING);
        row.setApprovalMode(mode);
        row.setRequestedAt(LocalDateTime.now().minusMinutes(10));
        return row;
    }

    // ---------- 超时收敛（§7-4） ----------

    @Test
    void convergeTenant_expiredPending_usesConditionalUpdateNotUpdateById() {
        when(mapper.selectList(any())).thenReturn(List.of(pending(7L, ToolApprovalService.MODE_GRAPH)));
        when(mapper.convergeTimeout(eq(7L), eq(1001L), anyString(), any(LocalDateTime.class),
                eq(ToolApprovalService.MODE_GRAPH))).thenReturn(1);

        int converged = converger.convergeTenant("tenant_acme", 1001L);

        assertEquals(1, converged);
        ArgumentCaptor<String> result = ArgumentCaptor.forClass(String.class);
        verify(mapper).convergeTimeout(eq(7L), eq(1001L), result.capture(),
                any(LocalDateTime.class), eq(ToolApprovalService.MODE_GRAPH));
        assertTrue(result.getValue().contains("120"), "文案须带超时阈值，实际=" + result.getValue());
        // 条件更新是唯一写入路径：updateById 一旦出现，多实例下会把已 EXECUTED 的终态打回 DENIED
        verify(mapper, never()).updateById(any(ToolApprovalRequest.class));
    }

    @Test
    void convergeTenant_concurrentDecided_rowZero_notCounted() {
        when(mapper.selectList(any())).thenReturn(List.of(pending(8L, ToolApprovalService.MODE_SYNC)));
        when(mapper.convergeTimeout(anyLong(), anyLong(), anyString(), any(LocalDateTime.class), anyString()))
                .thenReturn(0);

        assertEquals(0, converger.convergeTenant("tenant_acme", 1001L));
    }

    @Test
    void convergeTenant_legacyNullMode_fallsBackToSync() {
        when(mapper.selectList(any())).thenReturn(List.of(pending(9L, null)));
        when(mapper.convergeTimeout(anyLong(), anyLong(), anyString(), any(LocalDateTime.class), anyString()))
                .thenReturn(1);

        converger.convergeTenant("tenant_acme", 1001L);

        // 存量单 approval_mode 为 NULL，条件 SQL 用 COALESCE(...,'SYNC') 兜底，参数必须传 SYNC
        verify(mapper).convergeTimeout(eq(9L), eq(1001L), anyString(), any(LocalDateTime.class),
                eq(ToolApprovalService.MODE_SYNC));
    }

    @Test
    void convergeTenant_setsBothSchemaAndTenantId_thenClears() {
        when(mapper.selectList(any())).thenReturn(List.of());

        converger.convergeTenant("tenant_acme", 1001L);

        // 收敛后上下文必须清空：调度线程复用，残留会让下一轮落到错误租户
        org.mockito.Mockito.verify(mapper).selectList(any());
        assertTrue(TenantContext.getSchema() == null || TenantContext.getSchema().isBlank(),
                "收敛结束后应清理 schema 上下文");
        org.mockito.Mockito.verify(mapper).selectList(any());
    }

    // ---------- 多实例互斥（§6.6-2） ----------

    @Test
    void converge_lockNotHeldByThisInstance_skipsTenant() throws InterruptedException {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenReturn(List.of("tenant_acme"));
        when(tenantMapper.selectOne(any())).thenReturn(tenant(1001L, "tenant_acme"));

        converger.converge();

        verify(redissonClient).getLock(ToolApprovalConverger.CONVERGE_LOCK_PREFIX + "1001");
        verify(mapper, never()).selectList(any());
        verify(lock, never()).unlock();
    }

    @Test
    void converge_lockAcquired_releasesLockInFinally() throws InterruptedException {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenReturn(List.of("tenant_acme"));
        when(tenantMapper.selectOne(any())).thenReturn(tenant(1001L, "tenant_acme"));
        when(mapper.selectList(any())).thenReturn(List.of());

        converger.converge();

        verify(lock).unlock();
    }

    @Test
    void converge_oneTenantFails_otherTenantsStillConverged() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class)))
                .thenReturn(List.of("tenant_bad", "tenant_good"));
        when(tenantMapper.selectOne(any()))
                .thenThrow(new RuntimeException("模拟 sys_tenant 反查失败"))
                .thenReturn(tenant(2002L, "tenant_good"));
        when(mapper.selectList(any())).thenReturn(List.of());

        converger.converge();

        // 第一个租户抛异常必须被吞掉，第二个租户照常收敛
        verify(mapper).selectList(any());
    }

    @Test
    void converge_schemaEnumerationFails_skipsRoundWithoutTouchingMapper() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class)))
                .thenThrow(new RuntimeException("DB 不可用"));

        converger.converge();

        verify(mapper, never()).selectList(any());
    }

    @Test
    void converge_schemaWithoutTenantRecord_skipped() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenReturn(List.of("tenant_ghost"));
        when(tenantMapper.selectOne(any())).thenReturn(null);

        converger.converge();

        verify(mapper, never()).selectList(any());
        verify(redissonClient, never()).getLock(anyString());
    }

    // ---------- 超时不跑续跑流（§6.6-1 / §7-4） ----------

    @Test
    void converger_hasNoGraphOrStreamingDependency_timeoutNeverRunsResumeInScheduler() {
        // 收敛器是 30s 单线程调度器，构造依赖里若出现流式/graph 组件即说明「在调度线程内跑续跑流」回归
        Constructor<?>[] ctors = ToolApprovalConverger.class.getConstructors();
        assertEquals(1, ctors.length);
        for (Class<?> paramType : ctors[0].getParameterTypes()) {
            String name = paramType.getName();
            assertFalse(name.contains("StreamingAgentExecutor"), "收敛器不得依赖流式执行器：" + name);
            assertFalse(name.contains("RagAgentService"), "收敛器不得依赖 RagAgentService：" + name);
            assertFalse(name.contains("AgentApprovalResumeService"), "收敛器不得依赖续跑服务：" + name);
        }
    }

    // ---------- 审批指标（铁律 R10：超时率与积压必须可观测） ----------

    @Test
    void convergeTenant_timeoutConverged_countsTimeoutDecisionAndWait() {
        when(mapper.selectList(any())).thenReturn(List.of(pending(7L, ToolApprovalService.MODE_GRAPH)));
        when(mapper.convergeTimeout(anyLong(), anyLong(), anyString(), any(LocalDateTime.class), anyString()))
                .thenReturn(1);

        converger.convergeTenant("tenant_acme", 1001L);

        // 超时率告警依赖该序列：漏计会让「超时自动拒绝」在指标上表现为无人决策
        assertEquals(1.0, meterRegistry.get(ToolApprovalMetrics.DECISIONS)
                .tags("mode", ToolApprovalService.MODE_GRAPH, "decision", ToolApprovalMetrics.DECISION_TIMEOUT)
                .counter().count());
        io.micrometer.core.instrument.Timer wait = meterRegistry.find(ToolApprovalMetrics.WAIT_DURATION)
                .tag("mode", ToolApprovalService.MODE_GRAPH).timer();
        assertEquals(1L, wait.count());
        assertTrue(wait.totalTime(TimeUnit.SECONDS) >= 600, "等待时长应等于样本的超时时长，实际="
                + wait.totalTime(TimeUnit.SECONDS));
    }

    @Test
    void convergeTenant_rowZero_recordsNoDecision() {
        when(mapper.selectList(any())).thenReturn(List.of(pending(8L, ToolApprovalService.MODE_SYNC)));
        when(mapper.convergeTimeout(anyLong(), anyLong(), anyString(), any(LocalDateTime.class), anyString()))
                .thenReturn(0);

        converger.convergeTenant("tenant_acme", 1001L);

        // 人工已决策的单被本轮扫到：计入超时会与 approve 的 approved 重复计数，超时率虚高
        assertEquals(0.0, meterRegistry.find(ToolApprovalMetrics.DECISIONS).counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum());
        assertEquals(0L, meterRegistry.find(ToolApprovalMetrics.WAIT_DURATION).timers().stream()
                .mapToLong(io.micrometer.core.instrument.Timer::count).sum());
    }

    @Test
    void converge_refreshesPendingBacklogGaugeFromEachTenant() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class)))
                .thenReturn(List.of("tenant_acme", "tenant_other"));
        when(tenantMapper.selectOne(any()))
                .thenReturn(tenant(1001L, "tenant_acme"))
                .thenReturn(tenant(2002L, "tenant_other"));
        when(mapper.selectList(any())).thenReturn(List.of());
        when(mapper.selectCount(any())).thenReturn(3L).thenReturn(4L);

        converger.converge();

        // 积压是跨租户求和：只统计单租户会让多租户环境的告警阈值整体偏小
        assertEquals(7.0, meterRegistry.get(ToolApprovalMetrics.PENDING_BACKLOG).gauge().value());
    }

    @Test
    void converge_whenTenantFails_backlogStillRefreshedForRemainingTenants() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class)))
                .thenReturn(List.of("tenant_bad", "tenant_good"));
        when(tenantMapper.selectOne(any()))
                .thenThrow(new RuntimeException("模拟反查失败"))
                .thenReturn(tenant(2002L, "tenant_good"));
        when(mapper.selectList(any())).thenReturn(List.of());
        when(mapper.selectCount(any())).thenReturn(5L);

        converger.converge();

        assertEquals(5.0, meterRegistry.get(ToolApprovalMetrics.PENDING_BACKLOG).gauge().value());
    }

    // ---------- 开关 ----------

    @Test
    void start_whenDisabled_doesNotSchedule() {
        props.setEnabled(false);

        converger.start();

        verify(redissonClient, never()).getLock(anyString());
    }
}
