package com.company.rag.web.controller;

import com.company.rag.agent.approve.AgentApprovalResumeService;
import com.company.rag.agent.approve.ResumeStream;
import com.company.rag.agent.service.AgentResult;
import com.company.rag.agent.service.RagAgentService;
import com.company.rag.agent.stream.AgentStreamEvent;
import com.company.rag.common.security.SecurityUser;
import com.company.rag.rag.memory.RagChatMemory;
import com.company.rag.rag.service.RagSearchService;
import com.company.rag.rag.service.RagSessionService;
import com.company.rag.common.exception.GlobalExceptionHandler;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code POST /api/chat/agent/resume} 的 <b>HTTP 出口</b>断言（spec §7-31① / §7-33①）。
 *
 * <p><b>为什么必须单独有这一层</b>：{@code ChatControllerStreamTest} 直接调用 controller 方法，
 * 只能看到「抛异常」或「返回 {@code ResponseEntity}」，看不到 Spring MVC 与
 * {@link GlobalExceptionHandler} 把异常翻译成什么 HTTP status。spec §7-33①（v3.10 修 B1）
 * 明确要求两条出口按 HTTP status 分开断言，只看方法返回值抓不到这两类错法：
 * <ul>
 *   <li>出口 A 误走 {@code streamFailBody} —— 跨租户续跑返回 HTTP 200，客户端以为成功；</li>
 *   <li>出口 B 误改成 {@code throw} —— 线程池满时返回 HTTP 500，破坏「建流前降级走统一响应体」，
 *       且端点若被声明 {@code produces=text/event-stream} 会退化成 406。</li>
 * </ul>
 *
 * <p>用 {@code standaloneSetup} 而非 {@code @WebMvcTest}：后者需为 controller 全部构造器依赖
 * 与整条安全链装配上下文，而本类要守的只是「异常 → HTTP status」这一层映射。
 */
class ChatControllerResumeHttpTest {

    private static final String RESUME_URI = "/api/chat/agent/resume";
    private static final String THREAD_ID = "ag:1001:11111111-2222-3333-4444-555555555555";

    private AgentApprovalResumeService approvalResumeService;
    private RagSessionService ragSessionService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        approvalResumeService = mock(AgentApprovalResumeService.class);
        ragSessionService = mock(RagSessionService.class);
        ChatController controller = new ChatController(mock(RagAgentService.class),
                mock(RagSearchService.class), ragSessionService, mock(RagChatMemory.class),
                approvalResumeService);
        ReflectionTestUtils.setField(controller, "streamEnabled", true);
        ReflectionTestUtils.setField(controller, "evalOnlineEnabled", false);
        ReflectionTestUtils.setField(controller, "asyncEnabled", false);

        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new SecurityUser(7L, 1001L, List.of(1L), "approver", "x", "user", true),
                null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    /**
     * 出口 A（跨租户）：Service 抛 {@link AccessDeniedException} → <b>HTTP 403</b>，
     * 且响应体是统一响应体（{@code code=403}）。断言 status 而非只看方法抛异常，
     * 才能证明「headerTenantId 真的传进 Service 并被消费」这条链路在 HTTP 层成立。
     */
    @Test
    void resume_crossTenant_returnsHttp403_notStreamFailBody() throws Exception {
        when(approvalResumeService.resume(any())).thenThrow(new AccessDeniedException("审批单不属于当前租户"));

        mockMvc.perform(post(RESUME_URI)
                        .header("X-Tenant-Id", 2002L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    /**
     * 出口 A（跨用户）：同样必须 403，不得与「不存在」区分出可枚举的差异，也不得降级为 200。
     */
    @Test
    void resume_crossUser_returnsHttp403() throws Exception {
        when(approvalResumeService.resume(any())).thenThrow(new AccessDeniedException("审批单不属于当前用户"));

        mockMvc.perform(post(RESUME_URI)
                        .header("X-Tenant-Id", 1001L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    /**
     * 出口 A（审批单不存在）：spec 要求「不区分不存在与无权」防探测，故仍走 403。
     */
    @Test
    void resume_requestNotFound_returnsHttp403_withoutLeakingExistence() throws Exception {
        when(approvalResumeService.resume(any())).thenThrow(new AccessDeniedException("审批单不存在或无权访问"));

        MvcResult result = mockMvc.perform(post(RESUME_URI)
                        .header("X-Tenant-Id", 1001L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body()))
                .andExpect(status().isForbidden())
                .andReturn();

        // 不存在与无权必须给出同一状态码，否则调用方可枚举他人 threadId
        assertThat(result.getResponse().getStatus()).isEqualTo(403);
    }

    /**
     * 出口 A（query_text 为空等就绪校验失败）：Service 抛 {@link IllegalStateException}
     * → 由全局处理器转 <b>HTTP 500</b>，spec 明确「不得是 200」。
     */
    @Test
    void resume_queryTextMissing_returnsHttp500_notStreamFailBody() throws Exception {
        when(approvalResumeService.resume(any())).thenThrow(new IllegalStateException("续跑缺少原始问题"));

        mockMvc.perform(post(RESUME_URI)
                        .header("X-Tenant-Id", 1001L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body()))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(500));
    }

    /**
     * 出口 B（熔断打开）：返回 {@code streamFailBody} → <b>HTTP 恒 200</b>、{@code code} 在 body、
     * 且显式为 JSON。若端点被误声明 {@code produces=text/event-stream}，SSE 客户端的
     * {@code Accept} 与 {@code application/json} 求交集失败会退化成 406，这里一并守住。
     */
    @Test
    void resume_circuitOpen_returnsHttp200WithCodeInBody() throws Exception {
        CircuitBreaker breaker = mock(CircuitBreaker.class);
        when(breaker.getCircuitBreakerConfig()).thenReturn(CircuitBreakerConfig.ofDefaults());
        when(breaker.getName()).thenReturn("rag-agent");
        // 异常必须在桩外构造：createCallNotPermittedException 内部会调 mock 方法，
        // 写在 thenThrow 参数位上会触发 Mockito 的 UnfinishedStubbing
        CallNotPermittedException open = CallNotPermittedException.createCallNotPermittedException(breaker);
        when(approvalResumeService.resume(any())).thenThrow(open);

        mockMvc.perform(post(RESUME_URI)
                        .header("X-Tenant-Id", 1001L)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body()))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value(503));
    }

    /** 出口 B（线程池满）：与熔断同为降级，同样必须 200 + body code，而不是 500。 */
    @Test
    void resume_saturatedPool_returnsHttp200WithCodeInBody() throws Exception {
        when(approvalResumeService.resume(any())).thenThrow(new RejectedExecutionException("pool saturated"));

        mockMvc.perform(post(RESUME_URI)
                        .header("X-Tenant-Id", 1001L)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(503));
    }

    /** 缺租户头 fail-closed：不得回退默认租户，直接 400 且完全不建流。 */
    @Test
    void resume_missingTenantHeader_returnsHttp400_withoutBuildingStream() throws Exception {
        mockMvc.perform(post(RESUME_URI)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body()))
                .andExpect(status().isBadRequest());

        verify(approvalResumeService, never()).resume(any());
    }

    /**
     * 成功路径：鉴权通过返回 SSE 流，且传给 Service 的 {@code ResumeCommand} 必须同时携带
     * 请求头租户与登录用户 —— 这是上面所有 403 断言成立的前提（spec §7-31① 的「前提」句）。
     */
    @Test
    void resume_success_passesHeaderTenantAndAuthenticatedUserToService() throws Exception {
        when(approvalResumeService.resume(any())).thenReturn(new ResumeStream(
                Flux.just(AgentStreamEvent.done(AgentResult.builder().answer("答案").build())),
                "原始问题", TenantContextSnapshot.of(1001L, "tenant_acme"), 42L, "sess-1"));

        mockMvc.perform(post(RESUME_URI)
                        .header("X-Tenant-Id", 1001L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body()))
                .andExpect(status().isOk());

        ArgumentCaptor<com.company.rag.agent.approve.ResumeCommand> captor =
                ArgumentCaptor.forClass(com.company.rag.agent.approve.ResumeCommand.class);
        verify(approvalResumeService).resume(captor.capture());
        assertThat(captor.getValue().headerTenantId()).isEqualTo(1001L);
        assertThat(captor.getValue().currentUserId()).isEqualTo(7L);
        assertThat(captor.getValue().threadId()).isEqualTo(THREAD_ID);
        assertThat(captor.getValue().cancelled()).isInstanceOf(AtomicBoolean.class);
    }

    /**
     * §7-31②：DONE 落库的租户必须<b>等于请求头 {@code X-Tenant-Id} 的值</b>。
     *
     * <p>上一例只证明 {@code ResumeCommand} 携带头值（鉴权基准），未证明「续跑答案最终写进哪一行」。
     * spec §7-31② 要求闭环这一环：落库参数 {@code verifiedTenantId}（即 {@code snapshot.getTenantId()}）
     * 与请求头同值，说明「DB 重建的租户快照可信」这一前提成立，而不是绕过既有「只信请求头」约定。
     *
     * <p>两处判别性设计：① 请求线程先写入 {@code TenantContext=9999} 作毒值 —— 若落库误读 ThreadLocal
     * （而非 {@link ResumeStream} 携带的快照），捕获值会是 9999 或 null；② 快照 {@code userId=42}
     * 与登录审批人 {@code 7} 故意不同，落库必须记发起人。
     */
    @Test
    void resume_done_persistsConversation_withHeaderTenantValue_notThreadLocal() throws Exception {
        when(ragSessionService.saveConversation(any(), anyString(), any(), any(), any(), any(),
                isNull(), isNull(), isNull())).thenReturn(99L);
        when(approvalResumeService.resume(any())).thenReturn(new ResumeStream(
                Flux.just(AgentStreamEvent.done(AgentResult.builder().answer("答案").build())),
                "原始问题", TenantContextSnapshot.of(1001L, "tenant_acme"), 42L, "sess-1"));

        TenantContext.setTenantId(9999L);

        mockMvc.perform(post(RESUME_URI)
                        .header("X-Tenant-Id", 1001L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body()))
                .andExpect(status().isOk());

        ArgumentCaptor<Long> persistedTenantId = ArgumentCaptor.forClass(Long.class);
        verify(ragSessionService).saveConversation(persistedTenantId.capture(), eq("sess-1"),
                eq(42L), eq("原始问题"), eq("答案"), isNull(), isNull(), isNull(), isNull());
        assertThat(persistedTenantId.getValue()).isEqualTo(1001L);
    }

    /**
     * §7-33③（缺口 G-4）：SSE <b>流内</b>抛不可预期异常时，{@code onErrorResume} 必须吞掉，
     * 异常<b>不得穿透</b>到 {@link GlobalExceptionHandler}。
     *
     * <p>判别性：异常若穿透，异步派发会把它交给 {@code GlobalExceptionHandler.handleRuntimeException}
     * → HTTP 500 + body {@code code=500}。这里断三件事，缺一都抓不到退化：
     * ① 异步派发后状态仍是 200（不是 500）；② {@code MvcResult.getResolvedException()} 为空
     * （异常没有以「已解析异常」形式落到 MVC 异常解析链）；③ 响应体不是统一响应体
     * （不含 {@code "code":500}，也不泄漏异常原文）。
     */
    @Test
    void resume_streamError_isSwallowedByOnErrorResume_andNeverReachesGlobalExceptionHandler() throws Exception {
        when(approvalResumeService.resume(any())).thenReturn(new ResumeStream(
                Flux.error(new IllegalStateException("checkpoint 读取失败-模拟流内异常")),
                "原始问题", TenantContextSnapshot.of(1001L, "tenant_acme"), 42L, "sess-1"));

        MvcResult started = mockMvc.perform(post(RESUME_URI)
                        .header("X-Tenant-Id", 1001L)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body()))
                .andExpect(request().asyncStarted())
                .andReturn();

        MvcResult dispatched = mockMvc.perform(asyncDispatch(started))
                .andExpect(status().isOk())
                .andReturn();

        assertThat(dispatched.getResolvedException()).isNull();
        String body = dispatched.getResponse().getContentAsString();
        assertThat(body).doesNotContain("\"code\":500");
        assertThat(body).doesNotContain("checkpoint 读取失败-模拟流内异常");
    }

    /**
     * §7-33④（缺口 G-4）：端点<b>返回后</b>请求线程的 {@code TenantContext} 必须已清理。
     *
     * <p>Service 内部 {@code snapshot.apply()} 会在请求线程留下租户上下文，只有 Controller 的
     * {@code finally}（同步、请求线程上执行）能清掉它。若被误改成流的 {@code doFinally}，
     * 终止信号落在池线程 → 请求线程残留租户上下文 → Tomcat 线程复用时下一次请求读到上一个租户。
     *
     * <p>判别性设计：① 桩里显式 {@code apply()} 快照，复刻 Service 的真实副作用（不写这一步
     * 则「没清理」也观测不到）；② 请求返回后立刻断言 ThreadLocal 为空；③ 再发一次请求，
     * 在桩入口捕获线程进入时的上下文，证明「复用同一线程的下一次请求」上下文确实为空。
     */
    @Test
    void resume_returns_clearsRequestThreadTenantContext_soNextReuseSeesEmptyContext() throws Exception {
        java.util.concurrent.atomic.AtomicReference<Long> seenTenantIdOnNextCall =
                new java.util.concurrent.atomic.AtomicReference<>(-1L);
        java.util.concurrent.atomic.AtomicReference<String> seenSchemaOnNextCall =
                new java.util.concurrent.atomic.AtomicReference<>("unset");
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        when(approvalResumeService.resume(any())).thenAnswer(invocation -> {
            if (calls.incrementAndGet() > 1) {
                seenTenantIdOnNextCall.set(TenantContext.getTenantId());
                seenSchemaOnNextCall.set(TenantContext.getSchema());
            }
            // 复刻 Service 的 snapshot.apply()：在请求线程留下租户上下文
            TenantContextSnapshot.of(1001L, "tenant_acme").apply();
            return new ResumeStream(Flux.empty(), "原始问题",
                    TenantContextSnapshot.of(1001L, "tenant_acme"), 42L, "sess-1");
        });

        mockMvc.perform(post(RESUME_URI)
                        .header("X-Tenant-Id", 1001L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body()))
                .andExpect(status().isOk());

        assertThat(TenantContext.getTenantId()).isNull();
        assertThat(TenantContext.getSchema()).isNull();

        mockMvc.perform(post(RESUME_URI)
                        .header("X-Tenant-Id", 1001L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body()))
                .andExpect(status().isOk());

        assertThat(seenTenantIdOnNextCall.get()).isNull();
        assertThat(seenSchemaOnNextCall.get()).isNull();
    }

    private static String body() {
        return "{\"resumeThreadId\":\"" + THREAD_ID + "\"}";
    }
}
