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
import org.springframework.ai.chat.messages.Message;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code POST /api/chat} 单元测试。
 *
 * <p>控制器已从「ChatRouter 同步路由」演进为「RagAgentService 编排 + 租户/用户强校验 + 会话落库」，
 * 原 {@code @WebMvcTest} 版本仅 mock ChatRouter 且不提供 X-Tenant-Id / 认证主体，已完全失配。
 * 这里沿用 {@code ChatControllerStreamTest} 的纯 Mockito 直接调用方式，聚焦安全校验与委托语义。</p>
 */
class ChatControllerTest {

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

        // 模拟已认证用户（JwtAuthenticationFilter 的产物）；userId 是审计底线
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
    void chat_withSession_delegatesWithHistoryAndSavesConversation() {
        // Given
        when(ragChatMemory.get("session-1")).thenReturn(List.<Message>of());
        when(ragAgentService.processWithHistory(anyList(), eq("什么是 RAG？")))
                .thenReturn(AgentResult.builder().answer("RAG 是检索增强生成").ragUsed(true).build());
        when(ragSessionService.saveConversation(eq(1L), eq("session-1"), eq(7L), eq("什么是 RAG？"),
                eq("RAG 是检索增强生成"), any(), any(), any(), any()))
                .thenReturn(100L);

        ChatRequest request = ChatRequest.builder()
                .query("什么是 RAG？")
                .sessionId("session-1")
                .build();

        // When：租户 ID 只认请求头（请求体中的 tenantId 不可信）
        R<ChatResponse> result = controller.chat(request, 1L);

        // Then
        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData().getAnswer()).isEqualTo("RAG 是检索增强生成");
        assertThat(result.getData().getSessionRowId()).isEqualTo(100L);
        // 租户/用户身份被写入请求对象供下游使用
        assertThat(request.getTenantId()).isEqualTo(1L);
        assertThat(request.getUserId()).isEqualTo(7L);
        verify(ragChatMemory).get("session-1");
        verify(ragAgentService).processWithHistory(anyList(), eq("什么是 RAG？"));
    }

    @Test
    void chat_withoutSession_usesStatelessProcess() {
        // Given
        when(ragAgentService.process("如何配置数据库？"))
                .thenReturn(AgentResult.builder().answer("配置数据库需要以下步骤").build());

        ChatRequest request = ChatRequest.builder()
                .query("如何配置数据库？")
                .build();

        // When
        R<ChatResponse> result = controller.chat(request, 1L);

        // Then
        assertThat(result.getData().getAnswer()).isEqualTo("配置数据库需要以下步骤");
        // 无 sessionId 时不读历史、不落库
        verify(ragChatMemory, never()).get(anyString());
        verify(ragAgentService, never()).processWithHistory(anyList(), anyString());
        verify(ragSessionService, never()).saveConversation(any(), any(), any(), any(), any(),
                any(), any(), any(), any());
    }

    @Test
    void chat_withoutVerifiedTenantHeader_isRejected() {
        // Given：请求头缺失 X-Tenant-Id（JwtAuthenticationFilter 未验证通过）
        ChatRequest request = ChatRequest.builder().query("你好").build();

        // When & Then：多租户隔离底线，必须拒绝
        assertThatThrownBy(() -> controller.chat(request, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("租户 ID 不能为空");
        verify(ragAgentService, never()).process(anyString());
    }
}
