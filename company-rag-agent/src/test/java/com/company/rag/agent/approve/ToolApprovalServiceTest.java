package com.company.rag.agent.approve;

import com.company.rag.agent.config.ApprovalProperties;
import com.company.rag.agent.stream.ApprovalFrame;
import com.company.rag.agent.tool.AgentTool;
import com.company.rag.tenant.context.TenantContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ToolApprovalService} 单元测试 —— 覆盖正常 / 边界 / 异常场景。
 *
 * <p>判定 = 高危兜底集 OR 工具自声明；approve/deny 采用原子条件更新（仅 PENDING 可决策、
 * 按影响行数判成败，天然幂等）；await 三种结果（proceed/deny/超时）。
 * 使用 Mockito mock Mapper 与 Properties，不依赖 DB。
 */
class ToolApprovalServiceTest {

    private ToolApprovalRequestMapper mapper;
    private ApprovalProperties props;
    private SimpleMeterRegistry meterRegistry;
    private ToolApprovalService service;

    /** 每个用例独立注册表：指标断言必须与相邻用例隔离，否则计数累加导致断言随机失败。 */
    private ToolApprovalMetrics newMetrics() {
        meterRegistry = new SimpleMeterRegistry();
        return new ToolApprovalMetrics(meterRegistry);
    }

    private double counter(String name, String... tags) {
        return meterRegistry.get(name).tags(tags).counter().count();
    }

    /** 全部决策计数之和（预注册序列初值为 0，可直接求和）。 */
    private double decisionsTotal() {
        return meterRegistry.find(ToolApprovalMetrics.DECISIONS).counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
    }

    @BeforeEach
    void setUp() {
        mapper = org.mockito.Mockito.mock(ToolApprovalRequestMapper.class);
        props = new ApprovalProperties();
        props.setPollIntervalMs(10); // 测试用短轮询间隔
        service = new ToolApprovalService(mapper, props, newMetrics());
        TenantContext.setTenantId(1001L);
        TenantContext.setUserId(42L);
        TenantContext.setSessionId("sess-1");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------- 审批域指标（铁律 R10：灰度前必须能观测积压/超时/续跑） ----------

    @Test
    void metrics_arePreRegisteredEvenWithoutTraffic() {
        // 预注册是告警可用性的前提：Counter 首次 increment 才注册的话，
        // 无审批流量的实例上 agent_approval_* 序列根本不存在，rate() 恒空、告警永不触发。
        for (String mode : List.of(ToolApprovalService.MODE_SYNC, ToolApprovalService.MODE_GRAPH)) {
            assertEquals(0.0, counter(ToolApprovalMetrics.REQUESTS_CREATED, "mode", mode));
            for (String decision : List.of(ToolApprovalMetrics.DECISION_APPROVED,
                    ToolApprovalMetrics.DECISION_REJECTED, ToolApprovalMetrics.DECISION_TIMEOUT)) {
                assertEquals(0.0, counter(ToolApprovalMetrics.DECISIONS, "mode", mode, "decision", decision));
            }
        }
        assertEquals(0.0, counter(ToolApprovalMetrics.RESUME_OUTCOME, "outcome",
                ToolApprovalMetrics.OUTCOME_SUCCESS));
        assertEquals(0.0, counter(ToolApprovalMetrics.RESUME_OUTCOME, "outcome",
                ToolApprovalMetrics.OUTCOME_FAILED));
        // 必须按 mode 精确取序列：wait_duration 家族只有带 mode 标签的序列，裸名查询会命中多条
        assertNotNull(meterRegistry.find(ToolApprovalMetrics.WAIT_DURATION)
                .tag("mode", ToolApprovalService.MODE_SYNC).timer());
        assertNotNull(meterRegistry.find(ToolApprovalMetrics.RESUME_ATTEMPTS).summary());
        // 积压是 Gauge：不注册的话 agent_approval_pending 序列压根不存在，CompanyRagApprovalBacklogHigh 永不触发
        assertEquals(0.0, meterRegistry.get(ToolApprovalMetrics.PENDING_BACKLOG).gauge().value());
    }

    @Test
    void createRequest_countsSyncCreation() {
        when(mapper.insert(any(ToolApprovalRequest.class))).thenAnswer(inv -> {
            ((ToolApprovalRequest) inv.getArgument(0)).setId(21L);
            return 1;
        });

        service.createRequest("execute", Map.of("command", "ls"));

        assertEquals(1.0, counter(ToolApprovalMetrics.REQUESTS_CREATED,
                "mode", ToolApprovalService.MODE_SYNC));
    }

    @Test
    void createGraphRequest_countsGraphCreation() {
        when(mapper.insertIgnoreConflict(any(ToolApprovalRequest.class))).thenAnswer(inv -> {
            ((ToolApprovalRequest) inv.getArgument(0)).setId(22L);
            return 1;
        });

        service.createGraphRequest("execute", Map.of("command", "ls"), "sess-1", "call-1", "ag:1001:t-1", "q");

        assertEquals(1.0, counter(ToolApprovalMetrics.REQUESTS_CREATED,
                "mode", ToolApprovalService.MODE_GRAPH));
    }

    @Test
    void createGraphRequest_whenIdempotentHit_countsNothing() {
        // 重复挂起帧/续跑重试会再次落同一 toolCallId，幂等命中不得虚增创建量
        when(mapper.insertIgnoreConflict(any(ToolApprovalRequest.class))).thenReturn(0);
        when(mapper.selectByToolCallId(1001L, "call-1")).thenReturn(pendingRow());

        service.createGraphRequest("execute", Map.of(), "sess-1", "call-1", "ag:1001:t-1", "q");

        assertEquals(0.0, counter(ToolApprovalMetrics.REQUESTS_CREATED,
                "mode", ToolApprovalService.MODE_GRAPH));
    }

    @Test
    void approve_graphMode_countsApprovedByChannelAndRecordsWait() {
        ToolApprovalRequest row = pendingRow();
        row.setApprovalMode(ToolApprovalService.MODE_GRAPH);
        row.setRequestedAt(java.time.LocalDateTime.now().minusSeconds(30));
        when(mapper.selectById(1L)).thenReturn(row);
        when(mapper.update(any(ToolApprovalRequest.class), any())).thenReturn(1);

        assertTrue(service.approve(1L));

        assertEquals(1.0, counter(ToolApprovalMetrics.DECISIONS,
                "mode", ToolApprovalService.MODE_GRAPH,
                "decision", ToolApprovalMetrics.DECISION_APPROVED));
        // 按 mode 精确取：家族内三个带标签 Timer 并存，裸名查询返回哪一个取决于注册顺序
        assertEquals(1L, meterRegistry.get(ToolApprovalMetrics.WAIT_DURATION)
                .tag("mode", ToolApprovalService.MODE_GRAPH).timer().count());
    }

    @Test
    void approve_whenAlreadyDecided_countsNothing() {
        // 重复决策被条件更新挡掉（影响 0 行），不能计入决策数，否则审批通过率失真
        when(mapper.selectById(1L)).thenReturn(pendingRow());
        when(mapper.update(any(ToolApprovalRequest.class), any())).thenReturn(0);

        assertFalse(service.approve(1L));

        assertEquals(0.0, decisionsTotal());
    }

    @Test
    void deny_countsRejectedByChannel() {
        ToolApprovalRequest row = pendingRow();
        row.setApprovalMode(ToolApprovalService.MODE_SYNC);
        row.setRequestedAt(java.time.LocalDateTime.now().minusSeconds(5));
        when(mapper.selectById(1L)).thenReturn(row);
        when(mapper.update(any(ToolApprovalRequest.class), any())).thenReturn(1);

        assertTrue(service.deny(1L, "业务原因"));

        assertEquals(1.0, counter(ToolApprovalMetrics.DECISIONS,
                "mode", ToolApprovalService.MODE_SYNC,
                "decision", ToolApprovalMetrics.DECISION_REJECTED));
    }

    @Test
    void await_whenTimeout_countsTimeoutDecision() {
        props.setTimeoutSeconds(0); // 立即超时
        when(mapper.selectById(1L)).thenReturn(pendingRow());
        when(mapper.update(any(ToolApprovalRequest.class), any())).thenReturn(1);

        assertFalse(service.await(1L, "execute").shouldProceed());

        assertEquals(1.0, counter(ToolApprovalMetrics.DECISIONS,
                "mode", ToolApprovalService.MODE_SYNC,
                "decision", ToolApprovalMetrics.DECISION_TIMEOUT));
    }

    @Test
    void decideGraphBatch_countsEachDecisionByChannelAndRecordsWait() {
        ToolApprovalRequest pending = pendingRow();
        pending.setApprovalMode(ToolApprovalService.MODE_GRAPH);
        pending.setRequestedAt(java.time.LocalDateTime.now().minusSeconds(10));
        when(mapper.selectByThreadId(1001L, "ag:1001:t-1")).thenReturn(List.of(pending));
        when(mapper.update(any(ToolApprovalRequest.class), any())).thenReturn(1);

        int updated = service.decideGraphBatch(1001L, "ag:1001:t-1", List.of(
                new ToolApprovalService.GraphDecision(1L, true, null),
                new ToolApprovalService.GraphDecision(2L, false, "高危命令")));

        assertEquals(2, updated);
        assertEquals(1.0, counter(ToolApprovalMetrics.DECISIONS,
                "mode", ToolApprovalService.MODE_GRAPH,
                "decision", ToolApprovalMetrics.DECISION_APPROVED));
        assertEquals(1.0, counter(ToolApprovalMetrics.DECISIONS,
                "mode", ToolApprovalService.MODE_GRAPH,
                "decision", ToolApprovalMetrics.DECISION_REJECTED));
    }

    // ---------- needsApproval ----------

    @Test
    void needsApproval_whenDisabled_returnsFalse() {
        props.setEnabled(false); // 默认即关闭
        AgentTool tool = mockTool(true);
        assertFalse(service.needsApproval("execute", tool));
    }

    @Test
    void needsApproval_highRiskFallback_hitReturnsTrue() {
        props.setEnabled(true);
        props.setHighRiskTools("execute");
        AgentTool tool = mockTool(false); // 自声明 false，但命中高危兜底集
        assertTrue(service.needsApproval("execute", tool));
    }

    @Test
    void needsApproval_selfDeclared_hitReturnsTrue() {
        props.setEnabled(true);
        AgentTool tool = mockTool(true);
        assertTrue(service.needsApproval("database_query", tool));
    }

    @Test
    void needsApproval_neither_hitReturnsFalse() {
        props.setEnabled(true);
        AgentTool tool = mockTool(false);
        assertFalse(service.needsApproval("database_query", tool));
    }

    // ---------- createRequest ----------

    @Test
    void createRequest_insertsWithThreadContextAndPending() {
        ToolApprovalRequest inserted = new ToolApprovalRequest();
        inserted.setId(9L);
        when(mapper.insert(any(ToolApprovalRequest.class))).thenAnswer(inv -> {
            ToolApprovalRequest arg = inv.getArgument(0);
            arg.setId(9L);
            return 1;
        });

        ToolApprovalRequest req = service.createRequest("execute", Map.of("command", "ls"));

        ArgumentCaptor<ToolApprovalRequest> captor = ArgumentCaptor.forClass(ToolApprovalRequest.class);
        verify(mapper).insert(captor.capture());
        ToolApprovalRequest saved = captor.getValue();
        assertEquals(1001L, saved.getTenantId());
        assertEquals(42L, saved.getRequesterUserId());
        assertSame("sess-1", saved.getSessionId());
        assertSame(ToolApprovalStatus.PENDING, saved.getStatus());
        assertTrue(saved.getArgsJson().contains("ls"));
        assertEquals(9L, req.getId());
    }

    @Test
    void createRequest_masksSecretInCommandValue_beforePersist() {
        // 有效性主证据：现有工具入参名（command/sql/keyword）无一命中敏感字段名表，
        // 真实密钥藏在参数值里，必须靠值特征规则兜住，否则本次脱敏基本无效。
        when(mapper.insert(any(ToolApprovalRequest.class))).thenAnswer(inv -> {
            ((ToolApprovalRequest) inv.getArgument(0)).setId(11L);
            return 1;
        });

        service.createRequest("execute", Map.of(
                "command", "curl -H \"Authorization: Bearer sk-abcdefgh12345678\" http://example.com"));

        ArgumentCaptor<ToolApprovalRequest> captor = ArgumentCaptor.forClass(ToolApprovalRequest.class);
        verify(mapper).insert(captor.capture());
        String argsJson = captor.getValue().getArgsJson();

        assertFalse(argsJson.contains("sk-abcdefgh12345678"), "密钥原文禁止落库");
        assertTrue(argsJson.contains("curl"), "命令意图必须保留，否则审批人无法判断");
        assertTrue(argsJson.contains("example.com"));
    }

    @Test
    void createRequest_masksSensitiveKey_keepsOtherFields() {
        when(mapper.insert(any(ToolApprovalRequest.class))).thenAnswer(inv -> {
            ((ToolApprovalRequest) inv.getArgument(0)).setId(12L);
            return 1;
        });

        service.createRequest("dbQuery", Map.of("password", "p@ss", "keyword", "合同"));

        ArgumentCaptor<ToolApprovalRequest> captor = ArgumentCaptor.forClass(ToolApprovalRequest.class);
        verify(mapper).insert(captor.capture());
        String argsJson = captor.getValue().getArgsJson();

        assertFalse(argsJson.contains("p@ss"));
        assertTrue(argsJson.contains("\"password\""), "键名保留，审批人需知道带了敏感参数");
        assertTrue(argsJson.contains("合同"), "非敏感字段不得被牵连");
    }

    // ---------- approve（原子条件更新） ----------

    @Test
    void approve_syncMode_updatesStatusToExecuted() {
        // SYNC 通道：approve 即视为「工具已执行」，终态 EXECUTED
        ToolApprovalRequest row = pendingRow();
        row.setApprovalMode(ToolApprovalService.MODE_SYNC);
        when(mapper.selectById(1L)).thenReturn(row);
        when(mapper.update(any(ToolApprovalRequest.class), any())).thenReturn(1);

        assertTrue(service.approve(1L));

        // 验证从 read-modify-write 改为原子条件更新：走两参 update(entity, wrapper)，而非单参 updateById
        ArgumentCaptor<ToolApprovalRequest> entity = ArgumentCaptor.forClass(ToolApprovalRequest.class);
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.Wrapper<ToolApprovalRequest>> wp =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).update(entity.capture(), wp.capture());
        assertSame(ToolApprovalStatus.EXECUTED, entity.getValue().getStatus());
        assertNotNull(entity.getValue().getDecidedAt());
        assertNotNull(wp.getValue());
    }

    @Test
    void approve_graphMode_updatesStatusToApprovedNotExecuted() {
        // GRAPH 通道：approve 只代表「人已批准」，工具尚未执行，因此不得写 EXECUTED。
        // 若这里误写 EXECUTED，审批中心会显示「已执行」而工具实际从未运行。
        ToolApprovalRequest row = pendingRow();
        row.setApprovalMode(ToolApprovalService.MODE_GRAPH);
        row.setThreadId("ag:1001:t-1");
        when(mapper.selectById(1L)).thenReturn(row);
        when(mapper.update(any(ToolApprovalRequest.class), any())).thenReturn(1);

        assertTrue(service.approve(1L));

        ArgumentCaptor<ToolApprovalRequest> entity = ArgumentCaptor.forClass(ToolApprovalRequest.class);
        verify(mapper).update(entity.capture(), any());
        assertSame(ToolApprovalStatus.APPROVED, entity.getValue().getStatus());
    }

    @Test
    void approve_whenAlreadyDecided_returnsFalse() {
        // 条件更新命中 0 行（该单已非 PENDING）→ 忽略重复
        when(mapper.selectById(1L)).thenReturn(pendingRow());
        when(mapper.update(any(ToolApprovalRequest.class), any())).thenReturn(0);

        assertFalse(service.approve(1L));
    }

    @Test
    void approve_whenNotFound_returnsFalse() {
        // 单不存在 → 直接失败，不发起无意义的条件更新
        when(mapper.selectById(1L)).thenReturn(null);
        assertFalse(service.approve(1L));
    }

    // ---------- deny（原子条件更新） ----------

    @Test
    void deny_whenPending_returnsTrueAndSetsRejected() {
        when(mapper.update(any(ToolApprovalRequest.class), any())).thenReturn(1);

        assertTrue(service.deny(1L, "业务原因"));

        ArgumentCaptor<ToolApprovalRequest> entity = ArgumentCaptor.forClass(ToolApprovalRequest.class);
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.Wrapper<ToolApprovalRequest>> wp =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).update(entity.capture(), wp.capture());
        assertSame(ToolApprovalStatus.DENIED, entity.getValue().getStatus());
        assertSame("业务原因", entity.getValue().getResult());
        assertNotNull(entity.getValue().getDecidedAt());
        assertNotNull(wp.getValue());
    }

    @Test
    void deny_whenAlreadyDecided_returnsFalse() {
        when(mapper.update(any(ToolApprovalRequest.class), any())).thenReturn(0);
        assertFalse(service.deny(1L, "原因"));
    }

    // ---------- await ----------

    @Test
    void await_whenExecuted_returnsProceed() {
        props.setTimeoutSeconds(30);
        ToolApprovalRequest row = pendingRow();
        row.setStatus(ToolApprovalStatus.EXECUTED);
        when(mapper.selectById(1L)).thenReturn(row);

        ToolApprovalService.ApprovalVerdict verdict = service.await(1L, "execute");
        assertTrue(verdict.shouldProceed());
        assertNull(verdict.getDenyMessage());
    }

    @Test
    void await_whenDenied_returnsDenyWithReason() {
        props.setTimeoutSeconds(30);
        ToolApprovalRequest row = pendingRow();
        row.setStatus(ToolApprovalStatus.DENIED);
        row.setResult("拒绝此命令");
        when(mapper.selectById(1L)).thenReturn(row);

        ToolApprovalService.ApprovalVerdict verdict = service.await(1L, "execute");
        assertFalse(verdict.shouldProceed());
        assertSame("拒绝此命令", verdict.getDenyMessage());
    }

    @Test
    void await_whenTimeout_returnsDenyAndConverges() {
        props.setTimeoutSeconds(0); // 立即超时
        ToolApprovalRequest row = pendingRow();

        ToolApprovalService.ApprovalVerdict verdict = service.await(1L, "execute");

        assertFalse(verdict.shouldProceed());
        assertNotNull(verdict.getDenyMessage());
        assertTrue(verdict.getDenyMessage().startsWith("审批超时"));
        // 超时应同步收敛为 DENIED（原子条件更新）
        ArgumentCaptor<ToolApprovalRequest> entity = ArgumentCaptor.forClass(ToolApprovalRequest.class);
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.Wrapper<ToolApprovalRequest>> wp =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).update(entity.capture(), wp.capture());
        assertSame(ToolApprovalStatus.DENIED, entity.getValue().getStatus());
    }

    @Test
    void await_whenNotFound_returnsDeny() {
        props.setTimeoutSeconds(30);
        when(mapper.selectById(1L)).thenReturn(null);

        ToolApprovalService.ApprovalVerdict verdict = service.await(1L, "execute");
        assertFalse(verdict.shouldProceed());
    }

    // ---------- await：latch 唤醒（去轮询，契约不变） ----------

    /** 让 createRequest 走通并把自增 id 回填为 1L，同时向 waiters 注册 latch。 */
    private void createRequestWithIdOne() {
        when(mapper.insert(any(ToolApprovalRequest.class))).thenAnswer(inv -> {
            ToolApprovalRequest arg = inv.getArgument(0);
            arg.setId(1L);
            return 1;
        });
        service.createRequest("execute", Map.of("command", "ls"));
    }

    @SuppressWarnings("unchecked")
    private Map<Long, ?> waitersMap() {
        return (Map<Long, ?>) ReflectionTestUtils.getField(service, "waiters");
    }

    @Test
    void await_whenApproved_wakesUpFarFasterThanPollInterval() throws Exception {
        props.setTimeoutSeconds(30);
        props.setPollIntervalMs(5000); // 兜底轮询间隔远大于唤醒耗时；若仍走 sleep 分支，最快也要 5s
        createRequestWithIdOne();

        ToolApprovalRequest row = pendingRow();
        when(mapper.selectById(1L)).thenAnswer(inv -> row);
        // 模拟 approve 的条件更新真的改写了 DB 状态，供唤醒后重查命中 EXECUTED
        when(mapper.update(any(ToolApprovalRequest.class), any())).thenAnswer(inv -> {
            row.setStatus(ToolApprovalStatus.EXECUTED);
            return 1;
        });

        Thread approver = new Thread(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            service.approve(1L);
        });
        long start = System.currentTimeMillis();
        approver.start();
        ToolApprovalService.ApprovalVerdict verdict = service.await(1L, "execute");
        long elapsed = System.currentTimeMillis() - start;
        approver.join();

        assertTrue(verdict.shouldProceed(), "approve 后应放行");
        assertTrue(elapsed < 1000, "应由 latch 唤醒而非等满一个轮询间隔，实际耗时=" + elapsed + "ms");
    }

    @Test
    void await_noLocalWaiter_fallsBackToPolling() {
        // 不 createRequest ⇒ waiters 无该 id ⇒ 走 Thread.sleep 兜底（覆盖跨实例审批场景）
        props.setTimeoutSeconds(30);
        props.setPollIntervalMs(10);
        ToolApprovalRequest pending = pendingRow();
        ToolApprovalRequest executed = pendingRow();
        executed.setStatus(ToolApprovalStatus.EXECUTED);
        when(mapper.selectById(1L)).thenReturn(pending, executed);

        ToolApprovalService.ApprovalVerdict verdict = service.await(1L, "execute");

        assertTrue(verdict.shouldProceed(), "无本地 latch 时应靠兜底轮询读到 EXECUTED 并放行");
    }

    @Test
    void await_timeout_deniesAndRemovesWaiter() {
        createRequestWithIdOne();
        assertTrue(waitersMap().containsKey(1L), "createRequest 后应已注册 latch");
        props.setTimeoutSeconds(0); // 立即超时

        ToolApprovalService.ApprovalVerdict verdict = service.await(1L, "execute");

        assertFalse(verdict.shouldProceed());
        assertNotNull(verdict.getDenyMessage());
        assertTrue(verdict.getDenyMessage().startsWith("审批超时"));
        verify(mapper).update(any(ToolApprovalRequest.class), any()); // 超时收敛为 DENIED
        assertFalse(waitersMap().containsKey(1L), "await 的 finally 必须移除 latch，否则永久残留");
    }

    @Test
    void approve_whenNoWaiter_doesNotThrow() {
        // 跨实例场景：审批请求打到 B 实例，B 的 waiters 里没有该 id ⇒ 判空后 countDown，不得 NPE
        when(mapper.selectById(1L)).thenReturn(pendingRow());
        when(mapper.update(any(ToolApprovalRequest.class), any())).thenReturn(1);

        assertTrue(service.approve(1L));
    }

    // ---------- createGraphRequest（GRAPH 通道，不注册 latch） ----------

    @Test
    void createGraphRequest_insertsGraphFieldsAndSkipsLatch() {
        when(mapper.insertIgnoreConflict(any(ToolApprovalRequest.class))).thenAnswer(inv -> {
            ((ToolApprovalRequest) inv.getArgument(0)).setId(21L);
            return 1;
        });

        ToolApprovalRequest req = service.createGraphRequest("execute", Map.of("command", "ls"),
                "sess-1", "call-1", "ag:1001:t-1", "帮我看看磁盘");

        ArgumentCaptor<ToolApprovalRequest> captor = ArgumentCaptor.forClass(ToolApprovalRequest.class);
        verify(mapper).insertIgnoreConflict(captor.capture());
        ToolApprovalRequest saved = captor.getValue();
        assertSame(ToolApprovalService.MODE_GRAPH, saved.getApprovalMode());
        assertSame(ToolApprovalStatus.PENDING, saved.getStatus());
        assertSame(ToolApprovalService.RESUME_STATE_NONE, saved.getResumeState());
        assertEquals(0, saved.getResumeAttempts());
        assertSame("call-1", saved.getToolCallId());
        assertSame("ag:1001:t-1", saved.getThreadId());
        assertSame("帮我看看磁盘", saved.getQueryText());
        assertEquals(21L, req.getId());
        // 关键：图挂起没有等待线程，注册 latch 会永久泄漏
        assertTrue(waitersMap().isEmpty(), "GRAPH 通道不得注册 latch");
    }

    @Test
    void createGraphRequest_whenConflict_returnsExistingRow() {
        // 幂等：重复挂起帧 / 续跑重试会再次落同一 toolCallId，ON CONFLICT 跳过并回查既有单
        when(mapper.insertIgnoreConflict(any(ToolApprovalRequest.class))).thenReturn(0);
        ToolApprovalRequest existing = pendingRow();
        existing.setId(33L);
        when(mapper.selectByToolCallId(1001L, "call-1")).thenReturn(existing);

        ToolApprovalRequest req = service.createGraphRequest("execute", Map.of(),
                "sess-1", "call-1", "ag:1001:t-1", "q");

        assertEquals(33L, req.getId());
        assertTrue(waitersMap().isEmpty());
    }

    @Test
    void createGraphRequest_conflictWithoutRow_throws() {
        // 冲突却回查不到 ⇒ 唯一索引与回查条件不一致，属数据异常，必须暴露而不是静默丢单
        when(mapper.insertIgnoreConflict(any(ToolApprovalRequest.class))).thenReturn(0);
        when(mapper.selectByToolCallId(1001L, "call-1")).thenReturn(null);

        assertThrows(IllegalStateException.class, () -> service.createGraphRequest("execute", Map.of(),
                "sess-1", "call-1", "ag:1001:t-1", "q"));
    }

    // ---------- createGraphRequests（整批落单） ----------

    /**
     * 整批落单必须保持与挂起帧同序：前端按下标把 requestIds 绑到审批卡片，
     * 顺序错位会把「批准」打到另一个工具上。
     */
    @Test
    void createGraphRequests_persistsEveryFrameInOrder() {
        AtomicLong seq = new AtomicLong(20);
        when(mapper.insertIgnoreConflict(any(ToolApprovalRequest.class))).thenAnswer(inv -> {
            ((ToolApprovalRequest) inv.getArgument(0)).setId(seq.incrementAndGet());
            return 1;
        });

        List<ToolApprovalRequest> saved = service.createGraphRequests(List.of(
                new ApprovalFrame("call-1", "execute", "{\"command\":\"ls\"}"),
                new ApprovalFrame("call-2", "deleteDocument", "{\"docId\":\"7\"}")),
                "sess-1", "ag:1001:t-1", "帮我看看磁盘");

        assertThat(saved).extracting(ToolApprovalRequest::getId).containsExactly(21L, 22L);
        ArgumentCaptor<ToolApprovalRequest> captor = ArgumentCaptor.forClass(ToolApprovalRequest.class);
        verify(mapper, times(2)).insertIgnoreConflict(captor.capture());
        assertThat(captor.getAllValues()).extracting(ToolApprovalRequest::getToolCallId)
                .containsExactly("call-1", "call-2");
        assertThat(captor.getAllValues()).allSatisfy(row -> {
            assertSame(ToolApprovalService.MODE_GRAPH, row.getApprovalMode());
            assertSame(ToolApprovalStatus.PENDING, row.getStatus());
            assertEquals("ag:1001:t-1", row.getThreadId());
            assertEquals("帮我看看磁盘", row.getQueryText());
        });
        assertTrue(waitersMap().isEmpty(), "GRAPH 通道不得注册 latch");
    }

    /**
     * 帧里的 argsJson 已由 {@code NodeOutputMapper} 脱敏，落单时不得二次脱敏：
     * 二次处理会把已脱敏的 {@code ***} 当作明文再走一遍规则，正常字段值一旦被误伤就无法还原。
     */
    @Test
    void createGraphRequests_doesNotReMaskAlreadyRedactedArguments() {
        when(mapper.insertIgnoreConflict(any(ToolApprovalRequest.class))).thenAnswer(inv -> {
            ((ToolApprovalRequest) inv.getArgument(0)).setId(21L);
            return 1;
        });

        service.createGraphRequests(List.of(new ApprovalFrame("call-1", "execute",
                "{\"password\":\"***\",\"keep\":\"a***b\"}")), "sess-1", "ag:1001:t-1", "q");

        ArgumentCaptor<ToolApprovalRequest> captor = ArgumentCaptor.forClass(ToolApprovalRequest.class);
        verify(mapper).insertIgnoreConflict(captor.capture());
        assertEquals("{\"password\":\"***\",\"keep\":\"a***b\"}", captor.getValue().getArgsJson());
    }

    /** 边界：空批次不应触库，返回空列表（调用方已在更早处拦截，此处守住服务自身契约）。 */
    @Test
    void createGraphRequests_emptyBatch_touchesNoDatabase() {
        assertThat(service.createGraphRequests(List.of(), "sess-1", "ag:1001:t-1", "q")).isEmpty();
        verify(mapper, never()).insertIgnoreConflict(any());
    }

    @Test
    void graphInsertEntries_areTransactionalForEpochAllocation() throws NoSuchMethodException {
        // §30 L-3：resume_epoch 由「SELECT MAX+1」分配，必须与 insert 同事务，否则并发落单
        // 撞同一 epoch，抢占 SQL（按 epoch 圈整轮）会跨轮误伤。本类测试全部 POJO 构造、
        // 不经 Spring 代理，注解在单测里不生效，因此这里守的是「注解存在」这一装配不变式。
        assertThat(ToolApprovalService.class
                .getMethod("createGraphRequests", List.class, String.class, String.class, String.class)
                .isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class))
                .as("整批入口必须保持 @Transactional").isTrue();
        assertThat(ToolApprovalService.class
                .getMethod("createGraphRequest", String.class, Map.class, String.class,
                        String.class, String.class, String.class)
                .isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class))
                .as("单条入口必须保持 @Transactional（L-3 关闭项）").isTrue();
    }

    /**
     * 异常：批次内任一条落单失败必须整体抛出。
     * 若吞掉继续，前端会收到「卡片数 &gt; 审批单数」的半批状态，缺单那张卡永远决策不了。
     */
    @Test
    void createGraphRequests_whenAnyRowFails_throwsAndDoesNotReturnPartialBatch() {
        when(mapper.insertIgnoreConflict(any(ToolApprovalRequest.class)))
                .thenAnswer(inv -> {
                    ((ToolApprovalRequest) inv.getArgument(0)).setId(21L);
                    return 1;
                })
                .thenThrow(new IllegalStateException("db down"));

        assertThrows(IllegalStateException.class, () -> service.createGraphRequests(List.of(
                new ApprovalFrame("call-1", "execute", "{}"),
                new ApprovalFrame("call-2", "deleteDocument", "{}")),
                "sess-1", "ag:1001:t-1", "q"));
    }

    // ---------- isResumeReady（唯一判定式实现点） ----------

    @Test
    void isResumeReady_allDecided_returnsTrue() {
        when(mapper.selectByThreadId(1001L, "ag:1001:t-1")).thenReturn(List.of(
                graphRow(1L, ToolApprovalStatus.APPROVED, ToolApprovalService.RESUME_STATE_NONE, 0),
                graphRow(2L, ToolApprovalStatus.DENIED, ToolApprovalService.RESUME_STATE_NONE, 0)));

        assertTrue(service.isResumeReady("ag:1001:t-1"));
    }

    @Test
    void isResumeReady_stillPending_returnsFalse() {
        when(mapper.selectByThreadId(1001L, "ag:1001:t-1")).thenReturn(List.of(
                graphRow(1L, ToolApprovalStatus.APPROVED, ToolApprovalService.RESUME_STATE_NONE, 0),
                graphRow(2L, ToolApprovalStatus.PENDING, ToolApprovalService.RESUME_STATE_NONE, 0)));

        assertFalse(service.isResumeReady("ag:1001:t-1"));
    }

    @Test
    void isResumeReady_alreadyRunning_returnsFalse() {
        // 已有实例在续跑：再放一条会重复执行高危工具
        when(mapper.selectByThreadId(1001L, "ag:1001:t-1")).thenReturn(List.of(
                graphRow(1L, ToolApprovalStatus.APPROVED, ToolApprovalService.RESUME_STATE_RUNNING, 1)));

        assertFalse(service.isResumeReady("ag:1001:t-1"));
    }

    @Test
    void isResumeReady_attemptsExhausted_returnsFalse() {
        when(mapper.selectByThreadId(1001L, "ag:1001:t-1")).thenReturn(List.of(
                graphRow(1L, ToolApprovalStatus.APPROVED, ToolApprovalService.RESUME_STATE_FAILED,
                        ToolApprovalService.MAX_RESUME_ATTEMPTS)));

        assertFalse(service.isResumeReady("ag:1001:t-1"));
    }

    @Test
    void isResumeReady_failedBelowLimit_returnsTrue() {
        // 失败但未达上限：允许重试
        when(mapper.selectByThreadId(1001L, "ag:1001:t-1")).thenReturn(List.of(
                graphRow(1L, ToolApprovalStatus.APPROVED, ToolApprovalService.RESUME_STATE_FAILED, 1)));

        assertTrue(service.isResumeReady("ag:1001:t-1"));
    }

    @Test
    void isResumeReady_noRows_returnsFalse() {
        when(mapper.selectByThreadId(1001L, "ag:1001:t-1")).thenReturn(List.of());
        assertFalse(service.isResumeReady("ag:1001:t-1"));
    }

    @Test
    void isResumeReady_blankThreadId_returnsFalse() {
        // 空 threadId 直接短路，不得打到 DB（否则会把整租户的单都查出来）
        assertFalse(service.isResumeReady(null));
        assertFalse(service.isResumeReady("  "));
        verify(mapper, never()).selectByThreadId(anyLong(), any());
    }

    @Test
    void isResumeReady_historyRoundExhausted_ignoresOlderRounds() {
        // 回归「续跑次数上限」语义：threadId 是会话级键，历史轮次已 DONE 且 attempts 打满，
        // 新一轮刚挂起。若整批判定，第 N 轮合法审批会被旧轮误伤成「重试耗尽」而永久卡死。
        ToolApprovalRequest old1 = graphRow(1L, ToolApprovalStatus.EXECUTED,
                ToolApprovalService.RESUME_STATE_DONE, ToolApprovalService.MAX_RESUME_ATTEMPTS);
        old1.setResumeEpoch(1);
        ToolApprovalRequest fresh = graphRow(2L, ToolApprovalStatus.APPROVED,
                ToolApprovalService.RESUME_STATE_NONE, 0);
        fresh.setResumeEpoch(2);
        when(mapper.selectByThreadId(1001L, "ag:1001:t-1")).thenReturn(List.of(old1, fresh));

        assertTrue(service.isResumeReady("ag:1001:t-1"),
                "🔴 历史轮次的 attempts/DONE 不得参与本轮判定");
    }

    @Test
    void isResumeReady_latestRoundExhausted_returnsFalseEvenIfOlderRoundDone() {
        // 反方向：本轮真的重试耗尽了必须放行不了，否则上限形同虚设
        ToolApprovalRequest old = graphRow(1L, ToolApprovalStatus.EXECUTED,
                ToolApprovalService.RESUME_STATE_DONE, 1);
        old.setResumeEpoch(1);
        ToolApprovalRequest spent = graphRow(2L, ToolApprovalStatus.APPROVED,
                ToolApprovalService.RESUME_STATE_FAILED, ToolApprovalService.MAX_RESUME_ATTEMPTS);
        spent.setResumeEpoch(2);
        when(mapper.selectByThreadId(1001L, "ag:1001:t-1")).thenReturn(List.of(old, spent));

        assertFalse(service.isResumeReady("ag:1001:t-1"));
    }

    @Test
    void isResumeReady_newerRoundStillPending_returnsFalse() {
        // 新一轮还有 PENDING：本轮决策未齐，不能因旧轮已就绪就放行续跑
        ToolApprovalRequest old = graphRow(1L, ToolApprovalStatus.APPROVED,
                ToolApprovalService.RESUME_STATE_DONE, 1);
        old.setResumeEpoch(1);
        ToolApprovalRequest pending = graphRow(2L, ToolApprovalStatus.PENDING,
                ToolApprovalService.RESUME_STATE_NONE, 0);
        pending.setResumeEpoch(2);
        when(mapper.selectByThreadId(1001L, "ag:1001:t-1")).thenReturn(List.of(old, pending));

        assertFalse(service.isResumeReady("ag:1001:t-1"));
    }

    private ToolApprovalRequest graphRow(Long id, String status, String resumeState, int attempts) {
        ToolApprovalRequest row = new ToolApprovalRequest();
        row.setId(id);
        row.setTenantId(1001L);
        row.setStatus(status);
        row.setApprovalMode(ToolApprovalService.MODE_GRAPH);
        row.setResumeState(resumeState);
        row.setResumeAttempts(attempts);
        return row;
    }

    @Test
    void deny_whenNoWaiter_doesNotThrow() {
        when(mapper.update(any(ToolApprovalRequest.class), any())).thenReturn(1);

        assertTrue(service.deny(1L, "业务原因"));
    }

    private ToolApprovalRequest pendingRow() {
        ToolApprovalRequest row = new ToolApprovalRequest();
        row.setId(1L);
        row.setTenantId(1001L);
        row.setToolName("execute");
        row.setStatus(ToolApprovalStatus.PENDING);
        return row;
    }

    private AgentTool mockTool(boolean requiresApproval) {
        AgentTool tool = org.mockito.Mockito.mock(AgentTool.class);
        org.mockito.Mockito.when(tool.requiresApproval()).thenReturn(requiresApproval);
        return tool;
    }
}
