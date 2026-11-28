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
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.Constructor;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
        converger.stop();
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
    void converge_schemaEnumerationFails_keepsGaugeAndCountsConvergeFailure() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class)))
                .thenThrow(new RuntimeException("DB 不可用"));

        converger.converge();

        verify(mapper, never()).selectList(any());
        // §46：这条路径过去对 Gauge 零断言。此刻 Gauge 停在构造期初值 0.0，与「真无积压」同形，
        // 唯一能把它和真 0 区分开的就是收敛失败计数；漏记一次，BacklogUnknown 就永远不会响。
        assertEquals(0.0, backlogGauge(), "枚举失败不得改写 Gauge（不得写 0 覆盖真值）");
        assertEquals(1.0, convergeFailures(), "枚举失败必须记一次收敛失败");
    }

    @Test
    void converge_schemaWithoutTenantRecord_skipped() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenReturn(List.of("tenant_ghost"));
        when(tenantMapper.selectOne(any())).thenReturn(null);

        converger.converge();

        verify(mapper, never()).selectList(any());
        verify(redissonClient, never()).getLock(anyString());
        // 该 schema 的 PENDING 完全不在求和里，本轮总数必然偏低 → 按不可信处理
        assertEquals(1.0, convergeFailures());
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
    void converge_whenTenantLookupFails_doesNotPublishPartialBacklog() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class)))
                .thenReturn(List.of("tenant_bad", "tenant_good"));
        when(tenantMapper.selectOne(any()))
                .thenThrow(new RuntimeException("模拟反查失败"))
                .thenReturn(tenant(2002L, "tenant_good"));
        when(mapper.selectList(any())).thenReturn(List.of());
        when(mapper.selectCount(any())).thenReturn(5L);

        converger.converge();

        // §46 语义变更（原断言为 5.0，刻意改掉）：tenant_bad 的 PENDING 完全不在求和里，
        // 5 是**必然偏低**的局部总数。旧实现照发它，DB 抖动时等价于把真积压压成 0 并打断
        // BacklogHigh 已累计的 for: 5m。现在保留上一次可信值（此处为构造期初值 0.0）并记失败。
        assertEquals(0.0, backlogGauge(), "存在统计缺口时不得发布局部总数");
        assertEquals(1.0, convergeFailures(), "反查失败必须记一次收敛失败");
    }

    @Test
    void converge_whenBacklogCountFails_keepsLastKnownGoodValue() {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenReturn(List.of("tenant_acme"));
        when(tenantMapper.selectOne(any())).thenReturn(tenant(1001L, "tenant_acme"));
        when(mapper.selectList(any())).thenReturn(List.of());
        when(mapper.selectCount(any())).thenReturn(7L)
                .thenThrow(new RuntimeException("模拟 DB 抖动：selectCount 失败"));

        converger.converge();
        assertEquals(7.0, backlogGauge(), "首轮全成功应发布真值 7");
        assertEquals(0.0, convergeFailures(), "健康的轮次不该产生失败计数");

        converger.converge();

        // 这是 §37 警告 2 的核心漏报面：旧实现第二轮会无条件写 0，把刚发布的真值 7 主动覆盖掉。
        assertEquals(7.0, backlogGauge(), "统计失败时须保留上一次可信值，不得写 0");
        assertEquals(1.0, convergeFailures(), "统计失败必须记一次收敛失败");
    }

    @Test
    void converge_whenConvergeActionFails_backlogStillPublishedWithoutFailureCount()
            throws InterruptedException {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenReturn(List.of("tenant_acme"));
        when(tenantMapper.selectOne(any())).thenReturn(tenant(1001L, "tenant_acme"));
        // Redis 抖动：拿锁抛异常，收敛动作做不了
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class)))
                .thenThrow(new RuntimeException("模拟 Redis 抖动"));
        when(mapper.selectCount(any())).thenReturn(6L);

        converger.converge();

        // §46 登记的宽触发面：旧实现里收敛与统计共用一个 try，一次 Redis 抖动就会连带把积压打成 0
        // —— 而 DB 完全健康、积压真实存在。未收敛的超时单仍是 PENDING，统计值只偏高不偏低，
        // 因此收敛失败不该影响统计，更不该让积压指标变成不可信。
        assertEquals(6.0, backlogGauge(), "收敛动作失败不得影响积压统计");
        assertEquals(0.0, convergeFailures(), "收敛动作失败不代表积压测不到，不得计入失败");
    }

    // ---------- 开关 ----------

    @Test
    void start_whenDisabled_doesNotSchedule() {
        props.setEnabled(false);

        converger.start();

        verify(redissonClient, never()).getLock(anyString());
    }

    // ---------- 启动 30s 积压盲区（§34 警告 1 / runbook 6.2 第 15 条） ----------

    @Test
    void convergeOnceOnReady_refreshesBacklogWithoutWaitingFirstScheduledRound() throws Exception {
        when(jdbcTemplate.queryForList(anyString(), eq(String.class))).thenReturn(List.of("tenant_acme"));
        when(tenantMapper.selectOne(any())).thenReturn(tenant(1001L, "tenant_acme"));
        when(mapper.selectList(any())).thenReturn(List.of());
        when(mapper.selectCount(any())).thenReturn(9L);

        converger.start();
        // 盲区起点：周期任务首轮还要等 30s，此刻 Gauge 仍是构造期初值 0.0
        assertEquals(0.0, backlogGauge(), "start() 后 Gauge 应保持构造期初值 0.0");

        converger.convergeOnceOnReady();

        // 盲区闭合：不等 30s，readiness 转绿那一轮就把 DB 真值 9 报出去。
        // 若把首轮延迟改回唯一来源（删掉 Ready 补跑），本断言会在超时后仍以 0.0 转红。
        assertEquals(9.0, awaitBacklog(9.0), "Ready 补跑后 Gauge 应等于 DB 真值 9");
    }

    @Test
    void convergeOnceOnReady_isWiredToApplicationReadyEvent() throws Exception {
        // 只测方法自身不构成防线：注解一旦被删，生产上永远不会调用它，盲区原样回归。
        EventListener listener = ToolApprovalConverger.class
                .getMethod("convergeOnceOnReady")
                .getAnnotation(EventListener.class);
        assertNotNull(listener, "convergeOnceOnReady 必须挂 @EventListener，否则无人调用");
        assertArrayEquals(new Class<?>[]{ApplicationReadyEvent.class}, listener.value(),
                "必须绑 ApplicationReadyEvent：更早的事件点建表迁移尚未执行");
    }

    @Test
    void convergeOnceOnReady_whenDisabled_doesNotTouchDatabase() {
        props.setEnabled(false);

        converger.start();
        converger.convergeOnceOnReady();

        // 开关关闭时没建调度器，补跑必须整体跳过，否则会在未启用审批的部署里白扫一遍库
        verify(jdbcTemplate, never()).queryForList(anyString(), eq(String.class));
    }

    /** 读积压 Gauge 当前值。 */
    private double backlogGauge() {
        return meterRegistry.get(ToolApprovalMetrics.PENDING_BACKLOG).gauge().value();
    }

    /**
     * 读收敛失败累计次数。
     *
     * <p>必须走 {@code find} 再求和而不是 {@code get}：计数器由构造器注册，但若某天注册被误删，
     * {@code get} 会抛「Unable to find a meter」把断言变成错误，掩盖真实缺陷。
     */
    private double convergeFailures() {
        return meterRegistry.find(ToolApprovalMetrics.CONVERGE_FAILURES).counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
    }

    /**
     * 轮等待待目标值出现（Ready 补跑是提交给调度器异步执行的）。
     *
     * <p>刻意用短轮询而非引入 awaitility：等待上限 5s 远小于生产首轮延迟 30s，
     * 因此「等得到」本身就证明该轮不是周期任务跑出来的。
     */
    private double awaitBacklog(double expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        double value = backlogGauge();
        while (value != expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
            value = backlogGauge();
        }
        return value;
    }
}
