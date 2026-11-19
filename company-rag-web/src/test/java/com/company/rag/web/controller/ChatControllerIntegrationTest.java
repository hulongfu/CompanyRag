package com.company.rag.web.controller;

import com.company.rag.agent.approve.AgentApprovalResumeService;
import com.company.rag.agent.service.AgentResult;
import com.company.rag.agent.service.RagAgentService;
import com.company.rag.common.model.R;
import com.company.rag.common.security.SecurityUser;
import com.company.rag.rag.memory.RagChatMemory;
import com.company.rag.rag.response.ChatRequest;
import com.company.rag.rag.response.ChatResponse;
import com.company.rag.rag.service.RagSearchService;
import com.company.rag.rag.service.RagSessionService;
import com.company.rag.tenant.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code POST /api/chat} 租户/会话链路验证（原为面向 ChatRouter 的 MockMvc 测试，已按现契约重写）。
 *
 * <p>重点验证安全关键语义：<b>租户只认请求头</b>（请求体 tenantId 不可信）、<b>用户只认认证主体</b>、
 * 会话落库使用已验证身份、历史消息来自 RagChatMemory。
 * 采用纯 Mockito 直接调用（与 {@code ChatControllerStreamTest} 一致），避免 @WebMvcTest 需为
 * 控制器全部构造器依赖造 mock 且需额外装配方法级鉴权。</p>
 */
class ChatControllerIntegrationTest {

    private RagAgentService ragAgentService;
    private RagSessionService ragSessionService;
    private RagChatMemory ragChatMemory;
    private ChatController controller;

    @BeforeEach
    void setUp() {
        ragAgentService = mock(RagAgentService.class);
        ragSessionService = mock(RagSessionService.class);
        ragChatMemory = mock(RagChatMemory.class);

        controller = new ChatController(ragAgentService, mock(RagSearchService.class),
                ragSessionService, ragChatMemory, mock(AgentApprovalResumeService.class));

        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new SecurityUser(7L, 1L, List.of(1L), "tester", "x", "user", true),
                null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    @Test
    void headerTenantWinsOverUntrustedBodyTenant() {
        // Given：请求体伪造 tenantId=999，请求头（JwtAuthenticationFilter 验证）是 10
        when(ragChatMemory.get("s-1")).thenReturn(List.<Message>of());
        when(ragAgentService.processWithHistory(anyList(), anyString()))
                .thenReturn(AgentResult.builder().answer("解答").build());
        when(ragSessionService.saveConversation(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1L);

        ChatRequest request = ChatRequest.builder()
                .query("作业执行出问题的排查方法有哪些？")
                .tenantId(999L)
                .sessionId("s-1")
                .build();

        // When
        controller.chat(request, 10L);

        // Then：落库使用请求头的 10，而非请求体的 999
        ArgumentCaptor<Long> tenantCaptor = ArgumentCaptor.forClass(Long.class);
        verify(ragSessionService).saveConversation(tenantCaptor.capture(), eq("s-1"), eq(7L),
                anyString(), anyString(), any(), any(), any(), any());
        assertThat(tenantCaptor.getValue()).isEqualTo(10L);
        assertThat(request.getTenantId()).isEqualTo(10L);
    }

    @Test
    void historyFromChatMemoryIsPassedToAgent() {
        // Given
        List<Message> history = List.of(new org.springframework.ai.chat.messages.UserMessage("上一轮问题"),
                new org.springframework.ai.chat.messages.AssistantMessage("上一轮回答"));
        when(ragChatMemory.get("s-2")).thenReturn(history);
        when(ragAgentService.processWithHistory(eq(history), eq("继续问")))
                .thenReturn(AgentResult.builder().answer("继续答").build());
        when(ragSessionService.saveConversation(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(2L);

        ChatRequest request = ChatRequest.builder().query("继续问").sessionId("s-2").build();

        // When
        R<ChatResponse> result = controller.chat(request, 1L);

        // Then
        verify(ragAgentService).processWithHistory(history, "继续问");
        assertThat(result.getData().getSessionRowId()).isEqualTo(2L);
    }

    @Test
    void tenantContextIsClearedAfterRequest() {
        // Given
        when(ragAgentService.process(anyString())).thenReturn(AgentResult.builder().answer("答").build());
        ChatRequest request = ChatRequest.builder().query("临时问题").build();

        // When
        controller.chat(request, 20L);

        // Then：请求结束必须清理 ThreadLocal，防线程池复用串租户
        assertThat(TenantContext.getTenantId()).isNull();
        assertThat(TenantContext.getUserId()).isNull();
    }
}
