package com.company.rag.web.workflow;

import com.company.rag.common.event.WorkflowCompletedEvent;
import com.company.rag.rag.service.RagSessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Task 12：审批终态回写发起人会话。
 *
 * <p>守四件事：通过时把 __final_output__ 文本带进消息；拒绝时带理由而不是输出；
 * 非 Agent 发起（originSessionId 为空）静默跳过，不给 doc-publish-approval 之类塞系统消息；
 * saveConversation 抛异常绝不上抛（否则审批接口在事务已提交后被回灌成 500）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SessionWorkflowResultListenerTest {

    private static final long TENANT = 7L;
    private static final long INSTANCE_ID = 101L;
    private static final long ORIGIN_USER_ID = 9L;
    private static final String SESSION_ID = "sess-abc";
    private static final String GRAPH_ID = "wf-expense";
    private static final String GRAPH_NAME = "报销审批";

    @Mock
    private RagSessionService ragSessionService;

    private SessionWorkflowResultListener listener;

    @BeforeEach
    void setUp() {
        listener = new SessionWorkflowResultListener(ragSessionService);
    }

    private WorkflowCompletedEvent event(WorkflowCompletedEvent.TerminalStatus status,
                                         String outputText, String reason) {
        return new WorkflowCompletedEvent(this, INSTANCE_ID, GRAPH_ID, GRAPH_NAME, TENANT,
                SESSION_ID, ORIGIN_USER_ID, status, outputText, reason, 4321L);
    }

    /** 通过：消息含定义名与最终输出，tenantId/sessionId/userId 全部取事件字段 */
    @Test
    void completed_writes_outputText_into_session() {
        listener.onWorkflowCompleted(event(WorkflowCompletedEvent.TerminalStatus.COMPLETED, "报销已打款 3000 元", null));

        ArgumentCaptor<String> answer = ArgumentCaptor.forClass(String.class);
        verify(ragSessionService).saveConversation(eq(TENANT), eq(SESSION_ID), eq(ORIGIN_USER_ID),
                anyString(), answer.capture(), anyString(), eq(0), eq(0), eq(4321));
        assertTrue(answer.getValue().contains(GRAPH_NAME), "应带定义名: " + answer.getValue());
        assertTrue(answer.getValue().contains("报销已打款 3000 元"));
    }

    /** 拒绝：消息带审批理由，且不得混入输出文本 */
    @Test
    void rejected_writes_decisionReason_into_session() {
        listener.onWorkflowCompleted(event(WorkflowCompletedEvent.TerminalStatus.REJECTED, null, "金额超限"));

        ArgumentCaptor<String> answer = ArgumentCaptor.forClass(String.class);
        verify(ragSessionService).saveConversation(eq(TENANT), eq(SESSION_ID), eq(ORIGIN_USER_ID),
                anyString(), answer.capture(), anyString(), eq(0), eq(0), eq(4321));
        assertTrue(answer.getValue().contains("金额超限"), "应带拒绝理由: " + answer.getValue());
    }

    /** 定义被删（graphName=null）时回落 graphId，消息里不能出现 "null" */
    @Test
    void nullGraphName_fallsBackToGraphId() {
        listener.onWorkflowCompleted(new WorkflowCompletedEvent(this, INSTANCE_ID, GRAPH_ID, null, TENANT,
                SESSION_ID, ORIGIN_USER_ID, WorkflowCompletedEvent.TerminalStatus.COMPLETED, "ok", null, 10L));

        ArgumentCaptor<String> answer = ArgumentCaptor.forClass(String.class);
        verify(ragSessionService).saveConversation(anyLong(), anyString(), anyLong(),
                anyString(), answer.capture(), anyString(), anyInt(), anyInt(), anyInt());
        assertTrue(answer.getValue().contains(GRAPH_ID) && !answer.getValue().contains("null"),
                "定义缺失应回落 graphId: " + answer.getValue());
    }

    /** 非 Agent 发起（无发起人会话）：完全不动 rag_session */
    @Test
    void missingOriginSession_is_skipped() {
        listener.onWorkflowCompleted(new WorkflowCompletedEvent(this, INSTANCE_ID, GRAPH_ID, GRAPH_NAME, TENANT,
                null, null, WorkflowCompletedEvent.TerminalStatus.COMPLETED, "ok", null, 10L));

        verify(ragSessionService, never()).saveConversation(any(), any(), any(), any(), any(), any(),
                any(), any(), any());
    }

    /** 回写失败必须被吞掉：审批已提交，异常外泄会把成功请求变成 500 */
    @Test
    void saveConversation_failure_is_swallowed() {
        doThrow(new RuntimeException("rag db down")).when(ragSessionService)
                .saveConversation(any(), any(), any(), any(), any(), any(), any(), any(), any());

        assertDoesNotThrow(() -> listener.onWorkflowCompleted(
                event(WorkflowCompletedEvent.TerminalStatus.COMPLETED, "ok", null)));
    }

    /** context 字段带实例 id，便于前端定位工作流（同时验证 latency 不溢出 int） */
    @Test
    void contextCarriesInstanceId_and_latencyIsClamped() {
        listener.onWorkflowCompleted(new WorkflowCompletedEvent(this, INSTANCE_ID, GRAPH_ID, GRAPH_NAME, TENANT,
                SESSION_ID, ORIGIN_USER_ID, WorkflowCompletedEvent.TerminalStatus.COMPLETED, "ok", null,
                Long.MAX_VALUE));

        ArgumentCaptor<String> ctx = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Integer> latency = ArgumentCaptor.forClass(Integer.class);
        verify(ragSessionService).saveConversation(eq(TENANT), eq(SESSION_ID), eq(ORIGIN_USER_ID),
                anyString(), anyString(), ctx.capture(), eq(0), eq(0), latency.capture());
        assertEquals("{\"workflowInstanceId\":" + INSTANCE_ID + "}", ctx.getValue());
        assertEquals(Integer.MAX_VALUE, latency.getValue(), "long→int 必须钳制，不能溢出成负数");
    }
}
