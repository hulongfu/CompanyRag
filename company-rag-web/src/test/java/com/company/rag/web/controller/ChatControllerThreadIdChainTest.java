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
import com.company.rag.agent.stream.AgentStreamEventType;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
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
 * §7-32：{@code threadId} 四层调用链同值比对（spec §7-32，v3.5/R2）。
 *
 * <p>既有测试只做到单层透传：{@code RagAgentServiceStreamTest} 验 service→executor 入参、
 * {@code StreamingAgentExecutorStreamTest} 验 executor→graph 的 config。本类把
 * <b>真 ChatController → 真 RagAgentService（spy，仅用于打点捕获）→ 真 StreamingAgentExecutor
 * → mock CompiledGraph</b> 串成单链路，逐层抓取 threadId 并断言<b>四层同值</b>：
 * <ol>
 *   <li>L1：{@code ChatController.chatStream} 生成的 {@code ag:{tenantId}:{UUID}}；</li>
 *   <li>L2：{@code RagAgentService.processWithHistoryStream} 收到的入参（只透传不改写）；</li>
 *   <li>L3/L4：{@code executeStream → runStream → graphStream} 交给 graph 的
 *       {@code RunnableConfig.threadId}（config 在 executeStream 构造、graphStream 消费，
 *       同一对象贯穿两层，即「逐层原值抵达」的终点）。</li>
 * </ol>
 * 并断言 {@code sessionId ≠ threadId}：sessionId 是业务字段（落库/审批单），threadId 是
 * checkpoint 业务键，二者一旦混用就会串轮（spec §13-S3 事故根因）。
 */
class ChatControllerThreadIdChainTest {

    private static final Long TENANT_ID = 1001L;
    private static final String SESSION_ID = "s-chain-1";
    private static final String MODEL_NODE = RunnableConfig.AGENT_MODEL_NAME + "react";

    private CompiledGraph compiledGraph;
    private RagAgentService ragAgentService;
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
        // spy 只为在 L2 打点捕获 threadId；所有方法仍走真实实现
        ragAgentService = spy(new RagAgentService(executor, recorder, CircuitBreakerRegistry.ofDefaults(),
                1, 1, 10, 5, 1, 1, 10, 60));

        controller = new ChatController(ragAgentService, mock(RagSearchService.class),
                mock(RagSessionService.class), mock(RagChatMemory.class),
                mock(AgentApprovalResumeService.class));
        ReflectionTestUtils.setField(controller, "streamEnabled", true);
        ReflectionTestUtils.setField(controller, "evalOnlineEnabled", false);
        ReflectionTestUtils.setField(controller, "asyncEnabled", false);

        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new SecurityUser(7L, TENANT_ID, List.of(1L), "tester", "x", "user", true),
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

    @SuppressWarnings("unchecked")
    @Test
    void threadIdArrivesUnchangedAtEveryLayer_andDiffersFromSessionId() {
        ChatRequest request = ChatRequest.builder().query("RAG 是什么").sessionId(SESSION_ID).build();

        Flux<AgentStreamEvent> flux = (Flux<AgentStreamEvent>) controller.chatStream(request, TENANT_ID);
        List<AgentStreamEvent> events = flux.collectList().block(Duration.ofSeconds(20));

        assertThat(events).isNotNull();
        assertThat(events.get(events.size() - 1).type()).isEqualTo(AgentStreamEventType.DONE);

        // L2：service 入参层——controller 生成的 threadId 原值抵达
        ArgumentCaptor<String> serviceThreadId = ArgumentCaptor.forClass(String.class);
        verify(ragAgentService).processWithHistoryStream(any(), eq("RAG 是什么"),
                serviceThreadId.capture(), any());
        assertThat(serviceThreadId.getValue()).matches("ag:" + TENANT_ID + ":[0-9a-f-]{36}");

        // L3/L4：executor→runStream→graphStream 共用同一个 RunnableConfig，终点即 graph 调用点
        ArgumentCaptor<RunnableConfig> graphConfig = ArgumentCaptor.forClass(RunnableConfig.class);
        verify(compiledGraph).stream(anyMap(), graphConfig.capture());
        assertThat(graphConfig.getValue().threadId()).contains(serviceThreadId.getValue());

        // 租户快照必须随 config 穿透到 graph 内部调度线程（工具执行依赖）
        assertThat(graphConfig.getValue().metadata(TenantContextSnapshot.METADATA_KEY).orElse(null))
                .isInstanceOf(TenantContextSnapshot.class);

        // sessionId 与 threadId 不相等：业务键与 checkpoint 键禁止混用
        assertThat(serviceThreadId.getValue()).isNotEqualTo(SESSION_ID);
    }

    private static StreamingOutput<AssistantMessage> modelChunk(String text) {
        return new StreamingOutput<>(new AssistantMessage(text), MODEL_NODE, "react",
                new OverAllState(), OutputType.AGENT_MODEL_STREAMING);
    }
}
