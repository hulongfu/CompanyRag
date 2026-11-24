package com.company.rag.web.controller;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.streaming.OutputType;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import com.company.rag.agent.approve.AgentApprovalResumeService;
import com.company.rag.agent.approve.ToolApprovalService;
import com.company.rag.agent.executor.StreamingAgentExecutor;
import com.company.rag.agent.executor.TenantReactAgentProvider;
import com.company.rag.agent.service.RagAgentService;
import com.company.rag.agent.stream.AgentStreamEvent;
import com.company.rag.agent.stream.NodeOutputMapper;
import com.company.rag.common.security.SecurityUser;
import com.company.rag.common.tool.ToolCallRecorder;
import com.company.rag.rag.memory.RagChatMemory;
import com.company.rag.rag.response.ChatRequest;
import com.company.rag.rag.service.RagSearchService;
import com.company.rag.rag.service.RagSessionService;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * §7-18：{@code sessionId} 含特殊字符时的端到端一致性（真 ChatController → 真 Service
 * → 真 StreamingAgentExecutor → mock CompiledGraph）。
 *
 * <p><b>为什么单独成类</b>：{@code ChatControllerThreadIdChainTest} 钉的是 threadId 四层同值，
 * 用的是最干净的 {@code s-chain-1}。sessionId 的风险面完全不同——入参侧只有
 * {@code @NotBlank} + {@code @Size(max=128)}，<b>没有任何字符白名单</b>，中文 / 空格 / 引号 /
 * 反斜杠 / 换行 / SQL 元字符 / emoji 都能原样进链路，因此要逐个消费点核对「是否被改写」。
 *
 * <p>消费点清单（任一处做了「顺手转义或截断」，同一会话就会被劈成两条）：
 * <ol>
 *   <li>读历史：{@code ragChatMemory.get(sessionId)}；</li>
 *   <li>跨线程快照：随 {@code RunnableConfig.metadata} 穿透到 graph 内部线程，
 *       {@code DownloadTool} 等工具只认这份快照里的 sessionId；</li>
 *   <li>落库：{@code saveConversation} 的 sessionId 入参，决定会话记录归属。</li>
 * </ol>
 * 同时钉住 sessionId <b>绝不</b>渗入 threadId：threadId 必须始终是白名单格式
 * {@code ag:\d{1,19}:{UUID}}，内嵌 sessionId 既过不了校验也会破坏「一轮一键」。
 */
class ChatControllerSpecialSessionIdChainTest {

    private static final Long TENANT_ID = 1001L;
    private static final Long USER_ID = 7L;
    private static final String QUERY = "RAG 是什么";
    private static final String MODEL_NODE = RunnableConfig.AGENT_MODEL_NAME + "react";

    private CompiledGraph compiledGraph;
    private RagAgentService ragAgentService;
    private RagChatMemory chatMemory;
    private RagSessionService sessionService;
    private ChatController controller;

    @BeforeEach
    void setUp() {
        compiledGraph = mock(CompiledGraph.class);
        when(compiledGraph.stream(anyMap(), any(RunnableConfig.class)))
                .thenAnswer(invocation -> Flux.just(modelChunk("你好")));

        ReactAgent reactAgent = mock(ReactAgent.class);
        when(reactAgent.getAndCompileGraph()).thenReturn(compiledGraph);
        TenantReactAgentProvider provider = mock(TenantReactAgentProvider.class);
        when(provider.agentFor(any())).thenReturn(reactAgent);

        ToolCallRecorder recorder = mock(ToolCallRecorder.class);
        when(recorder.captureToolContext()).thenReturn("ctx");
        when(recorder.usedTool(anyString())).thenReturn(true);

        StreamingAgentExecutor executor = new StreamingAgentExecutor(provider, recorder,
                new NodeOutputMapper(), new SimpleMeterRegistry(), mock(ToolApprovalService.class));
        // spy 只为捕获 service 入参；所有方法仍走真实实现
        ragAgentService = spy(new RagAgentService(executor, recorder, CircuitBreakerRegistry.ofDefaults(),
                1, 1, 10, 5, 1, 1, 10, 60));

        chatMemory = mock(RagChatMemory.class);
        sessionService = mock(RagSessionService.class);
        controller = new ChatController(ragAgentService, mock(RagSearchService.class),
                sessionService, chatMemory, mock(AgentApprovalResumeService.class));
        ReflectionTestUtils.setField(controller, "streamEnabled", true);
        ReflectionTestUtils.setField(controller, "evalOnlineEnabled", false);
        ReflectionTestUtils.setField(controller, "asyncEnabled", false);

        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new SecurityUser(USER_ID, TENANT_ID, List.of(1L), "tester", "x", "user", true),
                null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
        // RagAgentService 构造时自建两个有界池且无容器回调，测试内手工关闭避免线程泄漏
        ((ExecutorService) ReflectionTestUtils.getField(ragAgentService, "executorService")).shutdownNow();
        ((ExecutorService) ReflectionTestUtils.getField(ragAgentService, "streamExecutor")).shutdownNow();
    }

    /** §7-18 要求的字符面：分隔符、相对段、控制符、SQL 元字符、emoji、中文、空格、NUL 字面量。 */
    @ParameterizedTest(name = "[{index}] sessionId={0}")
    @ValueSource(strings = {
            "会话 中文 id",
            "s'quote\"double",
            "s\\back\\slash",
            "s\nnewline",
            "s\ttab",
            "s'; DROP TABLE rag_conversation; --",
            "🌐emoji-会话",
            " leading-and-trailing ",
            "s%00nul",
            "s/../etc/passwd",
    })
    @SuppressWarnings("unchecked")
    void specialSessionIdArrivesUnchangedAtEveryConsumer_andNeverLeaksIntoThreadId(String sessionId) {
        ChatRequest request = ChatRequest.builder().query(QUERY).sessionId(sessionId).build();

        Flux<AgentStreamEvent> flux = (Flux<AgentStreamEvent>) controller.chatStream(request, TENANT_ID);
        flux.collectList().block(Duration.ofSeconds(20));

        // 消费点 1：读历史。转义或截断都会让同一会话读不到自己的历史
        verify(chatMemory).get(sessionId);

        // 消费点 2：跨线程快照——工具侧唯一的 sessionId 来源，必须逐字符原值
        ArgumentCaptor<RunnableConfig> graphConfig = ArgumentCaptor.forClass(RunnableConfig.class);
        verify(compiledGraph).stream(anyMap(), graphConfig.capture());
        TenantContextSnapshot snapshot = (TenantContextSnapshot)
                graphConfig.getValue().metadata(TenantContextSnapshot.METADATA_KEY).orElse(null);
        assertThat(snapshot).isNotNull();
        assertThat(snapshot.getSessionId()).isEqualTo(sessionId);

        // 消费点 3：落库。sessionId 被改写就会出现「答案落到另一个会话」
        ArgumentCaptor<String> persistedSession = ArgumentCaptor.forClass(String.class);
        verify(sessionService).saveConversation(eq(TENANT_ID), persistedSession.capture(), eq(USER_ID),
                eq(QUERY), anyString(), any(), any(), any(), any());
        assertThat(persistedSession.getValue()).isEqualTo(sessionId);

        // threadId 仍是白名单格式，且不含 sessionId 的任何字母数字片段
        ArgumentCaptor<String> serviceThreadId = ArgumentCaptor.forClass(String.class);
        verify(ragAgentService).processWithHistoryStream(any(), eq(QUERY),
                serviceThreadId.capture(), any());
        assertThat(serviceThreadId.getValue()).matches("ag:" + TENANT_ID + ":[0-9a-f-]{36}");
        assertThat(serviceThreadId.getValue()).doesNotContain(alphanumericOnly(sessionId));
    }

    /**
     * §7-18 边界：128 字符放行、129 字符<b>当场拒绝</b>、空白拒绝。
     *
     * <p>必须是拒绝而非静默截断：DB 侧 {@code session_id VARCHAR(128)}，截断会把两个不同的长
     * sessionId 折叠成同一条会话，历史与审批单互相串。
     */
    @Test
    void sessionIdLengthBoundary_rejects129AndAccepts128() {
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

        assertThat(validator.validate(ChatRequest.builder()
                .query("q").sessionId("s".repeat(128)).build())).isEmpty();

        Set<ConstraintViolation<ChatRequest>> violations = validator.validate(ChatRequest.builder()
                .query("q").sessionId("s".repeat(129)).build());
        assertThat(violations).anySatisfy(violation -> {
            assertThat(violation.getPropertyPath()).hasToString("sessionId");
            assertThat(violation.getMessage()).contains("128");
        });

        assertThat(validator.validate(ChatRequest.builder().query("q").sessionId("   ").build()))
                .anySatisfy(violation -> assertThat(violation.getPropertyPath()).hasToString("sessionId"));
    }

    /** 去掉非字母数字后的片段：特殊字符本身不可能出现在 UUID 里，去掉后仍能查出「内嵌 sessionId」这类泄漏。 */
    private static String alphanumericOnly(String value) {
        String stripped = value.replaceAll("[^\\p{N}\\p{L}]", "");
        return stripped.isEmpty() ? value : stripped;
    }

    private static StreamingOutput<AssistantMessage> modelChunk(String text) {
        return new StreamingOutput<>(new AssistantMessage(text), MODEL_NODE, "react",
                new OverAllState(), OutputType.AGENT_MODEL_STREAMING);
    }
}
