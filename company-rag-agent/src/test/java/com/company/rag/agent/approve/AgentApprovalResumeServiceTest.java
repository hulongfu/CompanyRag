package com.company.rag.agent.approve;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback.FeedbackResult;
import com.company.rag.agent.checkpoint.ResumeInputs;
import com.company.rag.agent.executor.StreamingAgentExecutor;
import com.company.rag.agent.service.AgentResult;
import com.company.rag.agent.service.AgentResult;
import com.company.rag.agent.service.RagAgentService;
import com.company.rag.agent.stream.AgentStreamEvent;
import com.company.rag.agent.stream.TenantStreamContext;
import com.company.rag.common.tool.ToolCallRecorder;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.tenant.mapper.TenantMapper;
import com.company.rag.tenant.model.Tenant;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Flux;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link AgentApprovalResumeService} 单元测试 —— 覆盖正常 / 边界 / 异常，并钉住 §7-33 的五项断言。
 *
 * <p>不依赖 DB 与真实 graph：Mapper、executor、熔断器全为 mock，只验证「Service 侧该做的四件事」
 * （鉴权、快照重建、反馈重建、建流参数），state 重建与 graph 调用由 B 组探针与 executor 测试覆盖。
 */
class AgentApprovalResumeServiceTest {

    private static final String THREAD_ID = "ag:1001:11111111-1111-1111-1111-111111111111";
    private static final Long TENANT_ID = 1001L;
    private static final Long REQUESTER_USER_ID = 42L;
    private static final String SESSION_ID = "sess-1";
    private static final String QUERY = "帮我执行一下部署脚本";

    private CircuitBreakerRegistry circuitBreakerRegistry;
    private CircuitBreaker circuitBreaker;
    private StreamingAgentExecutor streamingAgentExecutor;
    private ToolApprovalRequestMapper mapper;
    private ToolApprovalService approvalService;
    private RagAgentService ragAgentService;
    private TenantMapper tenantMapper;
    private io.micrometer.core.instrument.simple.SimpleMeterRegistry meterRegistry;
    private AgentApprovalResumeService service;

    @BeforeEach
    void setUp() {
        circuitBreakerRegistry = mock(CircuitBreakerRegistry.class);
        circuitBreaker = mock(CircuitBreaker.class);
        when(circuitBreakerRegistry.circuitBreaker("rag-agent")).thenReturn(circuitBreaker);
        when(circuitBreaker.tryAcquirePermission()).thenReturn(true);
        when(circuitBreaker.getCircuitBreakerConfig()).thenReturn(CircuitBreakerConfig.ofDefaults());
        when(circuitBreaker.getName()).thenReturn("rag-agent");

        streamingAgentExecutor = mock(StreamingAgentExecutor.class);
        mapper = mock(ToolApprovalRequestMapper.class);
        approvalService = mock(ToolApprovalService.class);
        ragAgentService = mock(RagAgentService.class);
        tenantMapper = mock(TenantMapper.class);
        meterRegistry = new SimpleMeterRegistry();
        service = new AgentApprovalResumeService(circuitBreakerRegistry, streamingAgentExecutor, mapper,
                approvalService, ragAgentService, tenantMapper, mock(ToolCallRecorder.class),
                new ToolApprovalMetrics(meterRegistry));

        when(approvalService.isResumeReady(THREAD_ID)).thenReturn(true);
        when(approvalService.maxResumeAttempts()).thenReturn(3);
        when(mapper.claimResume(any(), anyString(), any(), anyInt(), anyInt())).thenReturn(2);
        when(tenantMapper.selectById(TENANT_ID)).thenReturn(tenant());
        when(mapper.selectByThreadId(TENANT_ID, THREAD_ID)).thenReturn(approvedRows());
        when(streamingAgentExecutor.executeStream(anyList(), any(), any(), any(), any(), any(), any(),
                any(), anyLong(), anyLong())).thenReturn(Flux.empty());
        when(ragAgentService.getStreamExecutorPool()).thenReturn(mock(ExecutorService.class));
        when(ragAgentService.getStreamIdleTimeoutSeconds()).thenReturn(180L);
        when(ragAgentService.getAgentTimeoutMinutes()).thenReturn(5);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId(TENANT_ID);
        tenant.setTenantCode("acme");
        tenant.setSchemaName("tenant_acme");
        return tenant;
    }

    private static ToolApprovalRequest row(String toolCallId, String status) {
        ToolApprovalRequest row = new ToolApprovalRequest();
        row.setTenantId(TENANT_ID);
        row.setThreadId(THREAD_ID);
        row.setToolCallId(toolCallId);
        row.setToolName("execute");
        row.setArgsJson("{\"command\":\"deploy\"}");
        row.setSessionId(SESSION_ID);
        row.setRequesterUserId(REQUESTER_USER_ID);
        row.setStatus(status);
        row.setQueryText(QUERY);
        return row;
    }

    private static List<ToolApprovalRequest> approvedRows() {
        return List.of(row("call-1", ToolApprovalStatus.APPROVED),
                row("call-2", ToolApprovalStatus.DENIED));
    }

    /** 指定抢占前 resume_attempts 的整批单，用于断言续跑重试次数分布。 */
    private static List<ToolApprovalRequest> approvedRows(int resumeAttempts) {
        return approvedRows().stream().peek(r -> r.setResumeAttempts(resumeAttempts)).toList();
    }

    /**
     * 跨两轮的单：第 1 轮已把 resume_attempts 打到上限，第 2 轮刚挂起（attempts=0）。
     * 用于验证抢占/回填/指标只看最新一轮，不被历史轮次污染。
     */
    private static List<ToolApprovalRequest> approvedRowsTwoRounds(int historyAttempts, String historyState) {
        ToolApprovalRequest old1 = row("call-1", ToolApprovalStatus.EXECUTED);
        old1.setResumeEpoch(1);
        old1.setResumeAttempts(historyAttempts);
        old1.setResumeState(historyState);
        ToolApprovalRequest old2 = row("call-2", ToolApprovalStatus.EXECUTED);
        old2.setResumeEpoch(1);
        old2.setResumeAttempts(historyAttempts);
        old2.setResumeState(historyState);
        ToolApprovalRequest new1 = row("call-3", ToolApprovalStatus.APPROVED);
        new1.setResumeEpoch(2);
        new1.setResumeAttempts(0);
        new1.setResumeState("NONE");
        return List.of(old1, old2, new1);
    }

    private static ResumeCommand command() {
        return new ResumeCommand(THREAD_ID, TENANT_ID, REQUESTER_USER_ID, new AtomicBoolean(false));
    }

    // ---------- 正常：返回契约与建流参数 ----------

    @Test
    void resume_whenAllChecksPass_returnsPersistenceMetadata() {
        ResumeStream stream = service.resume(command());

        assertNotNull(stream.events());
        assertEquals(QUERY, stream.queryText());
        assertEquals(SESSION_ID, stream.sessionId());
        assertEquals(REQUESTER_USER_ID, stream.requesterUserId());
        assertNotNull(stream.snapshot());
        // 快照必须完整：of(tenantId, schema) 会丢 userId/sessionId，续跑落库就会缺归属
        assertEquals(TENANT_ID, stream.snapshot().getTenantId());
        assertEquals("tenant_acme", stream.snapshot().getSchema());
        assertEquals("acme", stream.snapshot().getTenantCode());
        assertEquals(REQUESTER_USER_ID, stream.snapshot().getUserId());
        assertEquals(SESSION_ID, stream.snapshot().getSessionId());
    }

    @Test
    void resume_buildsHumanFeedbackForEveryApprovalRow() {
        service.resume(command());

        ArgumentCaptor<RunnableConfig> config = ArgumentCaptor.forClass(RunnableConfig.class);
        verify(streamingAgentExecutor).executeStream(anyList(), eq(SESSION_ID), eq(THREAD_ID), config.capture(),
                any(ResumeInputs.class), any(), any(), any(), anyLong(), anyLong());
        InterruptionMetadata feedback =
                (InterruptionMetadata) config.getValue().metadata(RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY).orElseThrow();
        List<ToolFeedback> feedbacks = feedback.toolFeedbacks();
        // 一条审批单对应一条反馈，漏一条 graph 就走不完整批 tool_call
        assertEquals(2, feedbacks.size());
        assertEquals("call-1", feedbacks.get(0).getId());
        assertEquals(FeedbackResult.APPROVED, feedbacks.get(0).getResult());
        // DB 的 DENIED 必须映射成框架的 REJECTED，否则被拒工具会被当成批准执行
        assertEquals(FeedbackResult.REJECTED, feedbacks.get(1).getResult());
        assertEquals("{\"command\":\"deploy\"}", feedbacks.get(1).getArguments());
        assertEquals(THREAD_ID, config.getValue().threadId().orElseThrow());
        // 快照必须进 metadata：saver 的 getConnection() 靠它恢复租户上下文
        assertEquals(TENANT_ID, stream(config.getValue()).getTenantId());
        assertEquals("tenant_acme", stream(config.getValue()).getSchema());
        // 同一份反馈必须另挂自有恢复键：hook 会 getMetadataAndRemove 摘掉 HUMAN_FEEDBACK，
        // 工具侧兜底门只能靠这个不被删除的键区分「合法续跑」与「挂起未生效」（真机走查 D-3）
        assertSame(feedback,
                config.getValue().metadata(AgentApprovalResumeService.RESUME_FEEDBACK_METADATA_KEY).orElseThrow());
    }

    private static TenantContextSnapshot stream(RunnableConfig config) {
        return (TenantContextSnapshot) config.metadata(TenantContextSnapshot.METADATA_KEY).orElseThrow();
    }

    @Test
    void resume_passesControllerCancelledFlagAndForResumeContextUnchanged() {
        AtomicBoolean cancelled = new AtomicBoolean(false);

        service.resume(new ResumeCommand(THREAD_ID, TENANT_ID, REQUESTER_USER_ID, cancelled));

        ArgumentCaptor<AtomicBoolean> cancelledCaptor = ArgumentCaptor.forClass(AtomicBoolean.class);
        ArgumentCaptor<TenantStreamContext> ctx = ArgumentCaptor.forClass(TenantStreamContext.class);
        verify(streamingAgentExecutor).executeStream(anyList(), any(), any(), any(), any(ResumeInputs.class),
                cancelledCaptor.capture(), ctx.capture(), any(), anyLong(), anyLong());
        // 必须是同一个对象：换成新建标志后 Controller 的 doOnCancel 置位对执行器不可见，断连无法终止
        assertSame(cancelled, cancelledCaptor.getValue());
        // ctx 必须来自 forResume：captureNow() 会把归属写成当前操作人
        assertEquals(REQUESTER_USER_ID, ctx.getValue().userId());
        assertEquals(SESSION_ID, ctx.getValue().sessionId());
        // 续跑三值只能复用首次链路的池与阈值，禁止自建
        ArgumentCaptor<Executor> pool = ArgumentCaptor.forClass(Executor.class);
        verify(streamingAgentExecutor).executeStream(anyList(), any(), any(), any(), any(ResumeInputs.class),
                any(), any(), pool.capture(), eq(180L), eq(5L));
        assertSame(ragAgentService.getStreamExecutorPool(), pool.getValue());
    }

    @Test
    void resume_recordsCircuitSuccessImmediatelyWithoutWaitingForStream() {
        service.resume(command());

        // 建流返回处即记账：挂到流终止回调会让长流占满 HALF_OPEN 的探测名额
        verify(circuitBreaker).onSuccess(anyLong(), eq(TimeUnit.NANOSECONDS));
        verify(circuitBreaker, never()).onError(anyLong(), any(), any());
        verify(circuitBreaker, never()).releasePermission();
    }

    // ---------- 边界：拒绝续跑，走出口 A（抛异常，非降级） ----------

    @Test
    void resume_whenRowsMissing_throwsAccessDenied() {
        when(mapper.selectByThreadId(TENANT_ID, THREAD_ID)).thenReturn(List.of());

        assertThrows(AccessDeniedException.class, () -> service.resume(command()));
        verifyNoInteractions(streamingAgentExecutor);
    }

    @Test
    void resume_whenRowBelongsToOtherTenant_throwsAccessDenied() {
        ToolApprovalRequest foreign = row("call-1", ToolApprovalStatus.APPROVED);
        foreign.setTenantId(9999L);
        when(mapper.selectByThreadId(TENANT_ID, THREAD_ID)).thenReturn(List.of(foreign));

        assertThrows(AccessDeniedException.class, () -> service.resume(command()));
        verifyNoInteractions(streamingAgentExecutor);
    }

    @Test
    void resume_whenRequesterIsOtherUser_throwsAccessDenied() {
        ToolApprovalRequest foreign = row("call-1", ToolApprovalStatus.APPROVED);
        foreign.setRequesterUserId(777L);
        when(mapper.selectByThreadId(TENANT_ID, THREAD_ID)).thenReturn(List.of(foreign));

        assertThrows(AccessDeniedException.class, () -> service.resume(command()));
        verifyNoInteractions(streamingAgentExecutor);
    }

    @Test
    void resume_whenIdentityMissing_throwsAccessDenied() {
        assertThrows(AccessDeniedException.class,
                () -> service.resume(new ResumeCommand(THREAD_ID, null, REQUESTER_USER_ID, new AtomicBoolean(false))));
        verify(mapper, never()).selectByThreadId(any(), anyString());
    }

    @Test
    void resume_whenSchemaLookupFails_throwsIllegalState() {
        when(tenantMapper.selectById(TENANT_ID)).thenReturn(null);

        assertThrows(IllegalStateException.class, () -> service.resume(command()));
        verifyNoInteractions(streamingAgentExecutor);
    }

    @Test
    void resume_whenNotAllDecided_throwsIllegalState() {
        when(approvalService.isResumeReady(THREAD_ID)).thenReturn(false);

        assertThrows(IllegalStateException.class, () -> service.resume(command()));
        verify(mapper, never()).claimResume(any(), anyString(), any(), anyInt(), anyInt());
    }

    @Test
    void resume_whenClaimLost_throwsIllegalStateAndDoesNotStartStream() {
        when(mapper.claimResume(any(), anyString(), any(), anyInt(), anyInt())).thenReturn(0);

        assertThrows(IllegalStateException.class, () -> service.resume(command()));
        verifyNoInteractions(streamingAgentExecutor);
    }

    @Test
    void resume_whenQueryTextBlank_throwsIllegalState() {
        when(mapper.selectByThreadId(TENANT_ID, THREAD_ID)).thenReturn(List.of(
                rowWithQuery("call-1", ToolApprovalStatus.APPROVED, "  ")));

        assertThrows(IllegalStateException.class, () -> service.resume(command()));
        verifyNoInteractions(streamingAgentExecutor);
    }

    @Test
    void resume_whenQueryTextNull_throwsIllegalState() {
        when(mapper.selectByThreadId(TENANT_ID, THREAD_ID)).thenReturn(List.of(
                rowWithQuery("call-1", ToolApprovalStatus.APPROVED, null)));

        assertThrows(IllegalStateException.class, () -> service.resume(command()));
    }

    private static ToolApprovalRequest rowWithQuery(String toolCallId, String status, String query) {
        ToolApprovalRequest row = row(toolCallId, status);
        row.setQueryText(query);
        return row;
    }

    // ---------- 异常：降级走出口 B（熔断 / 池满） ----------

    @Test
    void resume_whenCircuitOpen_throwsCallNotPermittedWithoutBuildingStream() {
        when(circuitBreaker.tryAcquirePermission()).thenReturn(false);

        assertThrows(CallNotPermittedException.class, () -> service.resume(command()));
        verifyNoInteractions(streamingAgentExecutor);
    }

    @Test
    void resume_whenPoolSaturated_recordsFailureInsteadOfReleasingPermission() {
        doThrow(new RejectedExecutionException("pool saturated")).when(streamingAgentExecutor)
                .executeStream(anyList(), any(), any(), any(), any(), any(), any(), any(), anyLong(), anyLong());

        assertThrows(RejectedExecutionException.class, () -> service.resume(command()));

        // 只 release 会让失败率恒 0、熔断器永不打开
        verify(circuitBreaker).onError(anyLong(), eq(TimeUnit.NANOSECONDS), any(RejectedExecutionException.class));
        verify(circuitBreaker, never()).onSuccess(anyLong(), any());
        verify(circuitBreaker, never()).releasePermission();
    }

    // ---------- 熔断许可归还时机（§7-33⑤，用真注册表断言 Metrics 而非 mock 调用） ----------

    /**
     * §7-33⑤：建流成功即刻 {@code onSuccess}，<b>不等流 DONE</b>。
     *
     * <p>必须用真 {@code CircuitBreakerRegistry} 才抓得到 v3.11 D1 的错法：把记账挂到流的
     * {@code doFinally} 上时，mock 的 {@code verify(cb).onSuccess} 只要流被订阅过同样会绿，
     * 而 Metrics 的 buffered/successful 在 {@code resume(...)} 返回后立刻递增才证明许可已归还。
     * 一条长流占住许可会让 HALF_OPEN 的探测名额被耗尽。
     */
    @Test
    void resume_returnsStreamWithCircuitPermissionAlreadyAccountedAsSuccess() {
        CircuitBreakerRegistry realRegistry = CircuitBreakerRegistry.ofDefaults();
        CircuitBreaker realBreaker = realRegistry.circuitBreaker("rag-agent");
        AgentApprovalResumeService realService = serviceWithRegistry(realRegistry);
        when(streamingAgentExecutor.executeStream(anyList(), any(), any(), any(), any(), any(), any(),
                any(), anyLong(), anyLong()))
                .thenReturn(Flux.<AgentStreamEvent>never());

        // getMetrics() 返回的是活视图而非快照，必须先取出原始数值再执行 resume
        long bufferedBefore = realBreaker.getMetrics().getNumberOfBufferedCalls();
        long successBefore = realBreaker.getMetrics().getNumberOfSuccessfulCalls();
        long failedBefore = realBreaker.getMetrics().getNumberOfFailedCalls();
        realService.resume(command());

        CircuitBreaker.Metrics after = realBreaker.getMetrics();
        assertEquals(bufferedBefore + 1, after.getNumberOfBufferedCalls(),
                "§7-33⑤：返回 ResumeStream 时本次调用必须已计入 buffered");
        assertEquals(successBefore + 1, after.getNumberOfSuccessfulCalls(),
                "§7-33⑤：建流成功必须立即记 onSuccess，不得等流终止");
        assertEquals(failedBefore, after.getNumberOfFailedCalls());
    }

    /**
     * §7-33⑤ 失败侧：建流阶段抛异常（含池满）走 {@code onError} 记失败率，
     * 而非 {@code releasePermission()} —— 后者归还许可但不计失败，熔断器将永不打开。
     */
    @Test
    void resume_whenStreamBuildThrows_recordsFailedCallInMetrics() {
        CircuitBreakerRegistry realRegistry = CircuitBreakerRegistry.ofDefaults();
        CircuitBreaker realBreaker = realRegistry.circuitBreaker("rag-agent");
        AgentApprovalResumeService realService = serviceWithRegistry(realRegistry);
        doThrow(new RejectedExecutionException("pool saturated")).when(streamingAgentExecutor)
                .executeStream(anyList(), any(), any(), any(), any(), any(), any(), any(), anyLong(), anyLong());

        assertThrows(RejectedExecutionException.class, () -> realService.resume(command()));

        CircuitBreaker.Metrics metrics = realBreaker.getMetrics();
        assertEquals(1L, metrics.getNumberOfBufferedCalls(), "§7-33⑤：失败的建流尝试同样要计入 buffered");
        assertEquals(1L, metrics.getNumberOfFailedCalls(), "§7-33⑤：必须走 onError 计入失败率");
        assertEquals(0L, metrics.getNumberOfSuccessfulCalls());
    }

    /** 用真熔断注册表重建一个 Service，其余依赖沿用本类的 mock。 */
    private AgentApprovalResumeService serviceWithRegistry(CircuitBreakerRegistry registry) {
        return new AgentApprovalResumeService(registry, streamingAgentExecutor, mapper,
                approvalService, ragAgentService, tenantMapper, mock(ToolCallRecorder.class),
                new ToolApprovalMetrics(new SimpleMeterRegistry()));
    }

    // ---------- 上下文清理与源码级守卫 ----------

    @Test
    void resume_appliesSnapshotForOwnQueriesAndClearsThreadContextOnExit() {
        TenantContext.setTenantId(2002L);
        TenantContext.setSchema("other_schema");

        service.resume(command());

        // 抢占用的租户 id 取自审批单本身，不依赖请求线程残留
        verify(mapper).claimResume(eq(TENANT_ID), eq(THREAD_ID), any(), eq(3), eq(0));
        // finally 清理：请求线程上下文不得残留本次快照
        assertEquals(null, TenantContext.getSchema());
    }

    @Test
    void resume_clearsThreadContextEvenWhenAuthorizationFails() {
        when(mapper.selectByThreadId(TENANT_ID, THREAD_ID)).thenReturn(List.of());
        TenantContext.setSchema("other_schema");

        assertThrows(AccessDeniedException.class, () -> service.resume(command()));

        assertEquals(null, TenantContext.getSchema());
    }

    @Test
    void sourceCode_neverWritesCircuitResultFromStreamTermination() throws Exception {
        String source = Files.readString(Path.of(
                "src/main/java/com/company/rag/agent/approve/AgentApprovalResumeService.java"));
        int onSuccessAt = source.indexOf("onSuccess");

        assertTrue(onSuccessAt > 0, "resume 链路必须记账 onSuccess");
        String before = source.substring(0, onSuccessAt);
        // 熔断结果只能在建流返回处同步写，挂到流终止回调等于让长流占住许可
        assertTrue(!before.contains(".doFinally(") && !before.contains(".doOnTerminate(")
                        && !before.contains(".doOnComplete("),
                "onSuccess 不得与流终止回调同现");
    }

    @Test
    void resume_doesNotMutateSnapshotOfRequesterThreadWhenReused() {
        ResumeStream first = service.resume(command());
        ResumeStream second = service.resume(command());

        assertNotSame(first.snapshot(), second.snapshot());
        assertEquals(first.snapshot().getUserId(), second.snapshot().getUserId());
    }

    // ---------- 续跑指标（铁律 R10：灰度前必须能观测续跑成功率与重试次数） ----------

    @Test
    void resume_whenClaimSucceeded_recordsAttemptDistribution() {
        // 抢占前 resume_attempts=0 ⇒ 本轮是第 1 次尝试；分布用于判断「合法多轮审批」是否被上限误伤
        when(mapper.selectByThreadId(TENANT_ID, THREAD_ID)).thenReturn(approvedRows(0));

        service.resume(command()).events().collectList().block();

        assertEquals(1L, meterRegistry.get(ToolApprovalMetrics.RESUME_ATTEMPTS).summary().count());
        assertEquals(1.0, meterRegistry.get(ToolApprovalMetrics.RESUME_ATTEMPTS).summary().max());
    }

    @Test
    void resume_whenHistoryRoundExhausted_stillTargetsLatestRound() {
        // 回归「续跑次数上限语义」：threadId 是会话级键，历史轮次已把 resume_attempts 打到上限，
        // 新一轮（epoch=2）刚挂起。抢占/回填必须落在 epoch=2，且指标取本轮的 0+1 而不是历史轮的 4。
        when(mapper.selectByThreadId(TENANT_ID, THREAD_ID))
                .thenReturn(approvedRowsTwoRounds(3, "DONE"));
        when(streamingAgentExecutor.executeStream(anyList(), any(), any(), any(), any(), any(), any(),
                any(), anyLong(), anyLong()))
                .thenReturn(Flux.just(AgentStreamEvent.done(AgentResult.builder().answer("答案").build())));

        service.resume(command()).events().collectList().block();

        verify(mapper).claimResume(eq(TENANT_ID), eq(THREAD_ID), any(), eq(3), eq(2));
        verify(mapper).markResumeDone(TENANT_ID, THREAD_ID, 2);
        assertEquals(1.0, meterRegistry.get(ToolApprovalMetrics.RESUME_ATTEMPTS).summary().max(),
                "🔴 指标取到历史轮次的 attempts 会把合法多轮审批误判为重试耗尽");
    }

    @Test
    void resume_whenLatestRoundSuspendedAgain_failsOnlyLatestRound() {
        // 再次挂起：新一轮单已落库但 epoch 更大，本轮失败回填只能打本轮，否则会把新一轮打成 FAILED
        when(mapper.selectByThreadId(TENANT_ID, THREAD_ID))
                .thenReturn(approvedRowsTwoRounds(1, "DONE"));
        when(streamingAgentExecutor.executeStream(anyList(), any(), any(), any(), any(), any(), any(),
                any(), anyLong(), anyLong()))
                .thenReturn(Flux.just(AgentStreamEvent.suspended(THREAD_ID)));

        service.resume(command()).events().collectList().block();

        verify(mapper).markResumeFailed(TENANT_ID, THREAD_ID, 2);
        verify(mapper, never()).markResumeDone(any(), anyString(), anyInt());
    }

    @Test
    void resume_whenClaimLost_recordsNoAttempt() {
        // 没抢到就不算一次尝试：否则并发请求会虚增重试分布，把上限问题放大成观测噪声
        when(mapper.claimResume(any(), anyString(), any(), anyInt(), anyInt())).thenReturn(0);

        assertThrows(IllegalStateException.class, () -> service.resume(command()));

        assertEquals(0L, meterRegistry.find(ToolApprovalMetrics.RESUME_ATTEMPTS).summary().count());
    }

    @Test
    void resume_whenStreamDone_recordsSuccessOutcome() {
        when(streamingAgentExecutor.executeStream(anyList(), any(), any(), any(), any(), any(), any(),
                any(), anyLong(), anyLong()))
                .thenReturn(Flux.just(AgentStreamEvent.done(AgentResult.builder().answer("答案").build())));

        service.resume(command()).events().collectList().block();

        assertEquals(1.0, resumeCounter(ToolApprovalMetrics.OUTCOME_SUCCESS));
        assertEquals(0.0, resumeCounter(ToolApprovalMetrics.OUTCOME_FAILED));
    }

    @Test
    void resume_whenStreamSuspended_recordsFailedOutcome() {
        when(streamingAgentExecutor.executeStream(anyList(), any(), any(), any(), any(), any(), any(),
                any(), anyLong(), anyLong()))
                .thenReturn(Flux.just(AgentStreamEvent.suspended(THREAD_ID)));

        service.resume(command()).events().collectList().block();

        assertEquals(1.0, resumeCounter(ToolApprovalMetrics.OUTCOME_FAILED));
        assertEquals(0.0, resumeCounter(ToolApprovalMetrics.OUTCOME_SUCCESS));
    }

    @Test
    void resume_whenWriteBackFails_stillRecordsOutcomeAsFailed() {
        // 回填失败 = 该轮没有真正进入 DONE，运维需要看到失败信号；状态残留另有僵尸回收兜底
        when(mapper.markResumeDone(any(), anyString(), anyInt())).thenThrow(new RuntimeException("DB 抖动"));
        when(streamingAgentExecutor.executeStream(anyList(), any(), any(), any(), any(), any(), any(),
                any(), anyLong(), anyLong()))
                .thenReturn(Flux.just(AgentStreamEvent.done(AgentResult.builder().answer("答案").build())));

        service.resume(command()).events().collectList().block();

        assertEquals(1.0, resumeCounter(ToolApprovalMetrics.OUTCOME_FAILED));
        assertEquals(0.0, resumeCounter(ToolApprovalMetrics.OUTCOME_SUCCESS));
    }

    private double resumeCounter(String outcome) {
        return meterRegistry.get(ToolApprovalMetrics.RESUME_OUTCOME).tag("outcome", outcome).counter().count();
    }

    // ---------- 审批单终态回填（§7-9 补偿回滚 / §6.5 成功回填） ----------

    @Test
    void resume_whenStreamDone_marksBatchExecutedAndResumeDone() {
        when(streamingAgentExecutor.executeStream(anyList(), any(), any(), any(), any(), any(), any(),
                any(), anyLong(), anyLong()))
                .thenReturn(Flux.just(AgentStreamEvent.done(AgentResult.builder().answer("答案").build())));

        service.resume(command()).events().collectList().block();

        verify(mapper).markResumeDone(TENANT_ID, THREAD_ID, 0);
        verify(mapper, never()).markResumeFailed(any(), anyString(), anyInt());
    }

    @Test
    void resume_whenStreamSuspendedAgain_marksFailedSoNextRoundCanResume() {
        // 再次挂起时新单是 NONE，但旧单仍停在 RUNNING；isResumeReady「任一单不满足即 false」，
        // 不把旧单打回 FAILED，该轮 thread 就永久无法再次续跑
        when(streamingAgentExecutor.executeStream(anyList(), any(), any(), any(), any(), any(), any(),
                any(), anyLong(), anyLong()))
                .thenReturn(Flux.just(AgentStreamEvent.suspended(THREAD_ID)));

        service.resume(command()).events().collectList().block();

        verify(mapper).markResumeFailed(TENANT_ID, THREAD_ID, 0);
        verify(mapper, never()).markResumeDone(any(), anyString(), anyInt());
    }

    @Test
    void resume_whenStreamErrors_marksFailedForRetry() {
        when(streamingAgentExecutor.executeStream(anyList(), any(), any(), any(), any(), any(), any(),
                any(), anyLong(), anyLong()))
                .thenReturn(Flux.error(new IllegalStateException("graph 执行失败")));

        ResumeStream stream = service.resume(command());

        assertThrows(IllegalStateException.class, () -> stream.events().collectList().block());
        verify(mapper).markResumeFailed(TENANT_ID, THREAD_ID, 0);
    }

    @Test
    void resume_whenStreamCancelled_leavesRunningForZombieReclaimInsteadOfFailing() {
        // 客户端断开只终止订阅，池线程上的 graph 可能仍在执行工具；
        // 此处若置 FAILED 会立刻放行第二条续跑 → 高危工具执行两次
        when(streamingAgentExecutor.executeStream(anyList(), any(), any(), any(), any(), any(), any(),
                any(), anyLong(), anyLong()))
                .thenReturn(Flux.<AgentStreamEvent>never());

        reactor.core.Disposable subscription = service.resume(command()).events().subscribe();
        subscription.dispose();

        verify(mapper, never()).markResumeFailed(any(), anyString(), anyInt());
        verify(mapper, never()).markResumeDone(any(), anyString(), anyInt());
    }

    @Test
    void resume_whenStreamBuildFailsAfterClaim_marksFailedInsteadOfStuckRunning() {
        // 抢占成功后建流失败（池满）：不回填就会停在 RUNNING，前端 resumeReady 恒 false，
        // 该轮审批只能等僵尸回收才可能重试
        doThrow(new RejectedExecutionException("pool saturated")).when(streamingAgentExecutor)
                .executeStream(anyList(), any(), any(), any(), any(), any(), any(), any(), anyLong(), anyLong());

        assertThrows(RejectedExecutionException.class, () -> service.resume(command()));

        verify(mapper).markResumeFailed(TENANT_ID, THREAD_ID, 0);
    }

    @Test
    void resume_whenClaimLost_neverWritesBackOthersBatch() {
        // 抢占影响 0 行 = 单属于并发抢到的那台实例，按 threadId 整批回填会打断别人的续跑
        when(mapper.claimResume(any(), anyString(), any(), anyInt(), anyInt())).thenReturn(0);

        assertThrows(IllegalStateException.class, () -> service.resume(command()));

        verify(mapper, never()).markResumeFailed(any(), anyString(), anyInt());
        verify(mapper, never()).markResumeDone(any(), anyString(), anyInt());
    }

    @Test
    void resume_whenWriteBackFails_doesNotBreakStream() {
        when(mapper.markResumeDone(any(), anyString(), anyInt())).thenThrow(new RuntimeException("DB 抖动"));
        when(streamingAgentExecutor.executeStream(anyList(), any(), any(), any(), any(), any(), any(),
                any(), anyLong(), anyLong()))
                .thenReturn(Flux.just(AgentStreamEvent.done(AgentResult.builder().answer("答案").build())));

        List<AgentStreamEvent> events = service.resume(command()).events().collectList().block();

        // SSE 已开写，回填异常不能穿透成流错误（否则前端已渲染的答案被打断）
        assertEquals(1, events.size());
    }

    @Test
    void markResumeDoneSql_neverPromotesPendingOrDeniedToExecuted() throws Exception {
        // EXECUTED 在反馈重建里等价于「批准」：把新一轮 PENDING 单或 DENIED 单打成 EXECUTED
        // 等于下一轮续跑自动批准高危工具，故 CASE 必须限定源状态
        String sql = resumeWriteBackSql("markResumeDone");
        assertTrue(sql.contains("status IN ('APPROVED', 'EXECUTED')"), sql);
        assertTrue(sql.contains("ELSE status END"), "非批准态必须保持原状态：" + sql);
        assertTrue(sql.contains("resume_state = 'DONE'"), sql);
        // 再次挂起时新一轮 PENDING 单已落库：不限定轮次就会把新单的 resume_state 打成 DONE，
        // 使新一轮永不满足抢占条件（该轮审批死锁）
        assertTrue(sql.contains("COALESCE(resume_epoch, 0) = #{resumeEpoch}"),
                "回填必须只终结本轮：" + sql);
    }

    @Test
    void markResumeFailedSql_keepsStatusForRetry() throws Exception {
        String sql = resumeWriteBackSql("markResumeFailed");
        assertTrue(sql.contains("resume_state = 'FAILED'"), sql);
        assertTrue(!sql.contains("SET status"), "status 必须保持 APPROVED 以便重试：" + sql);
        assertTrue(sql.contains("COALESCE(resume_epoch, 0) = #{resumeEpoch}"),
                "回填必须只打本轮，不能把新一轮 NONE 单提前放进可重试集合：" + sql);
    }

    private static String resumeWriteBackSql(String methodName) throws Exception {
        for (java.lang.reflect.Method m : ToolApprovalRequestMapper.class.getDeclaredMethods()) {
            if (m.getName().equals(methodName)) {
                org.apache.ibatis.annotations.Update update =
                        m.getAnnotation(org.apache.ibatis.annotations.Update.class);
                assertNotNull(update, methodName + " 应为 @Update");
                return String.join(" ", update.value());
            }
        }
        throw new AssertionError("Mapper 上找不到方法：" + methodName);
    }
}
