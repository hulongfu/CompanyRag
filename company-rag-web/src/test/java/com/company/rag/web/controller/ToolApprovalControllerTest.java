package com.company.rag.web.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.company.rag.agent.approve.ToolApprovalRequest;
import com.company.rag.agent.approve.ToolApprovalRequestMapper;
import com.company.rag.agent.approve.ToolApprovalService;
import com.company.rag.agent.approve.ToolApprovalStatus;
import com.company.rag.common.model.R;
import com.company.rag.common.security.SecurityUser;
import com.company.rag.web.controller.dto.DecideRequest;
import com.company.rag.web.controller.dto.DecideResult;
import com.company.rag.web.controller.dto.ThreadDecision;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 工具审批 Controller 单元测试。
 * 覆盖方案①（租户 + 发起用户双过滤）：待审批列表仅展示当前用户自己的单；
 * approve/deny 仅允许当前租户 schema 内、由当前用户发起的 <b>SYNC</b> 单，防越权盲操作。
 * 另覆盖 GRAPH 通道的整批决策 /decide 与视图 /decision。
 */
@ExtendWith(MockitoExtension.class)
class ToolApprovalControllerTest {

    /** 当前登录用户（SecurityContext 注入） */
    private static final Long CURRENT_USER_ID = 42L;

    /** 合法 threadId（白名单格式 ag:{tenantId}:{UUID}） */
    private static final String THREAD_ID = "ag:7:11111111-2222-3333-4444-555555555555";

    @Mock
    ToolApprovalService toolApprovalService;

    @Mock
    ToolApprovalRequestMapper mapper;

    @InjectMocks
    ToolApprovalController controller;

    @BeforeEach
    void setUpAuth() {
        // 构造已认证的 SecurityUser 并写入 SecurityContext，
        // 让 UserContext.getCurrentUserId() 返回固定 CURRENT_USER_ID。
        SecurityUser su = new SecurityUser(CURRENT_USER_ID, 7L, List.of(7L), "tester", "", "user", true);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(su, null, su.getAuthorities()));
    }

    @AfterEach
    void clearAuth() {
        SecurityContextHolder.clearContext();
    }

    private ToolApprovalRequest syncRow(Long id) {
        ToolApprovalRequest req = new ToolApprovalRequest();
        req.setId(id);
        req.setTenantId(7L);
        req.setRequesterUserId(CURRENT_USER_ID);
        req.setApprovalMode(ToolApprovalService.MODE_SYNC);
        return req;
    }

    private ToolApprovalRequest graphRow(Long id, String toolCallId, String status) {
        ToolApprovalRequest req = new ToolApprovalRequest();
        req.setId(id);
        req.setTenantId(7L);
        req.setRequesterUserId(CURRENT_USER_ID);
        req.setApprovalMode(ToolApprovalService.MODE_GRAPH);
        req.setThreadId(THREAD_ID);
        req.setToolCallId(toolCallId);
        req.setStatus(status);
        req.setResumeState(ToolApprovalService.RESUME_STATE_NONE);
        req.setResumeAttempts(0);
        return req;
    }

    @Test
    void pending_rejectsWithoutTenantHeader() {
        assertThrows(IllegalArgumentException.class, () -> controller.pending(null, null));
    }

    @Test
    void pending_filtersByTenantAndCurrentUserAndStatus() {
        ToolApprovalRequest req = new ToolApprovalRequest();
        req.setId(1L);
        req.setToolName("execute");
        req.setRequesterUserId(CURRENT_USER_ID);
        when(mapper.selectList(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(req));

        R<List<ToolApprovalRequest>> r = controller.pending(null, 7L);

        verify(mapper).selectList(org.mockito.ArgumentMatchers.any(LambdaQueryWrapper.class));
        assertNotNull(r);
        assertEquals(1, r.getData().size());
        assertEquals("execute", r.getData().get(0).getToolName());
    }

    @Test
    void pending_rejectsUnknownMode() {
        assertThrows(IllegalArgumentException.class, () -> controller.pending("BOGUS", 7L));
    }

    /**
     * §7-20 向后兼容：不传 mode 时不得追加 approval_mode 条件，否则聊天页（只传状态不传 mode）
     * 会查不到 GRAPH 通道挂起产生的单，审批卡片永远不出现。
     */
    @Test
    void pending_withoutMode_doesNotFilterByApprovalMode() {
        when(mapper.selectList(org.mockito.ArgumentMatchers.any())).thenReturn(List.of());

        controller.pending(null, 7L);

        java.util.Collection<Object> params = capturedPendingParams();
        assertFalse(params.contains(ToolApprovalService.MODE_GRAPH), "不传 mode 不得过滤 GRAPH");
        assertFalse(params.contains(ToolApprovalService.MODE_SYNC), "不传 mode 不得过滤 SYNC");
    }

    /** §7-20：显式传 mode 时只返回对应通道，审批中心据此把 GRAPH 与 SYNC 分列展示。 */
    @Test
    void pending_withMode_filtersByThatMode() {
        when(mapper.selectList(org.mockito.ArgumentMatchers.any())).thenReturn(List.of());

        controller.pending("graph", 7L);

        assertTrue(capturedPendingParams().contains(ToolApprovalService.MODE_GRAPH));
    }

    /**
     * 纯单测无 Spring 上下文，需手动初始化实体 TableInfo，
     * 否则 LambdaQueryWrapper 解析列名时报 "can not find lambda cache"。
     */
    @org.junit.jupiter.api.BeforeEach
    void initEntityTableInfo() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(
                        new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""),
                ToolApprovalRequest.class);
    }

    /** 取本次 /pending 构造的查询条件实参集合（不依赖 TableInfo 解析出的列名）。 */
    @SuppressWarnings("unchecked")
    private java.util.Collection<Object> capturedPendingParams() {
        ArgumentCaptor<LambdaQueryWrapper<ToolApprovalRequest>> captor =
                ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(mapper).selectList(captor.capture());
        LambdaQueryWrapper<ToolApprovalRequest> wrapper = captor.getValue();
        // MP 的条件片段是惰性 lambda：不触发 getSqlSegment() 时 paramNameValuePairs 恒为空，
        // 会让「不含某条件」这类负向断言假绿
        wrapper.getSqlSegment();
        return wrapper.getParamNameValuePairs().values();
    }

    @Test
    void approve_rejectsWithoutTenantHeader() {
        assertThrows(IllegalArgumentException.class, () -> controller.approve(1L, null));
    }

    @Test
    void approve_delegatesAndReturnsOk_whenOwnedByCurrentUser() {
        when(mapper.selectById(1L)).thenReturn(syncRow(1L));
        when(toolApprovalService.approve(anyLong())).thenReturn(true);

        R<Void> r = controller.approve(1L, 7L);

        verify(toolApprovalService).approve(1L);
        assertEquals(200, r.getCode());
    }

    @Test
    void approve_rejectsGraphModeRequest() {
        ToolApprovalRequest req = graphRow(1L, "call-1", ToolApprovalStatus.PENDING);
        when(mapper.selectById(1L)).thenReturn(req);

        R<Void> r = controller.approve(1L, 7L);

        // GRAPH 单只能整批决策，逐单 approve 会让该轮其它单留在 PENDING 而反复重新挂起
        verify(toolApprovalService, never()).approve(anyLong());
        assertEquals(400, r.getCode());
    }

    @Test
    void approve_rejectsWhenNotOwnedByCurrentUser() {
        ToolApprovalRequest req = syncRow(1L);
        req.setRequesterUserId(999L); // 其他用户发起的单
        when(mapper.selectById(1L)).thenReturn(req);

        R<Void> r = controller.approve(1L, 7L);

        verify(toolApprovalService, never()).approve(anyLong());
        assertEquals(400, r.getCode());
    }

    @Test
    void approve_rejectsWhenTenantMismatch() {
        ToolApprovalRequest req = syncRow(1L);
        req.setTenantId(999L); // 其他租户的单
        when(mapper.selectById(1L)).thenReturn(req);

        R<Void> r = controller.approve(1L, 7L);

        verify(toolApprovalService, never()).approve(anyLong());
        assertEquals(400, r.getCode());
    }

    @Test
    void approve_rejectsWhenRequestNotFound() {
        when(mapper.selectById(1L)).thenReturn(null);

        R<Void> r = controller.approve(1L, 7L);

        verify(toolApprovalService, never()).approve(anyLong());
        assertEquals(400, r.getCode());
    }

    @Test
    void approve_delegatesAndReturnsFail_whenNotPending() {
        when(mapper.selectById(1L)).thenReturn(syncRow(1L));
        when(toolApprovalService.approve(anyLong())).thenReturn(false);

        R<Void> r = controller.approve(1L, 7L);

        assertEquals(400, r.getCode());
    }

    @Test
    void deny_rejectsWithoutTenantHeader() {
        assertThrows(IllegalArgumentException.class, () -> controller.deny(1L, "无关紧要", null));
    }

    @Test
    void deny_delegatesAndReturnsOk_whenOwnedByCurrentUser() {
        when(mapper.selectById(1L)).thenReturn(syncRow(1L));
        when(toolApprovalService.deny(anyLong(), anyString())).thenReturn(true);

        R<Void> r = controller.deny(1L, "原因", 7L);

        verify(toolApprovalService).deny(1L, "原因");
        assertEquals(200, r.getCode());
    }

    @Test
    void deny_usesDefaultReason_whenBlank() {
        when(mapper.selectById(1L)).thenReturn(syncRow(1L));
        when(toolApprovalService.deny(1L, "人工拒绝")).thenReturn(true);

        R<Void> r = controller.deny(1L, "   ", 7L);

        verify(toolApprovalService).deny(1L, "人工拒绝");
        assertEquals(200, r.getCode());
    }

    @Test
    void deny_rejectsGraphModeRequest() {
        when(mapper.selectById(1L)).thenReturn(graphRow(1L, "call-1", ToolApprovalStatus.PENDING));

        R<Void> r = controller.deny(1L, "原因", 7L);

        verify(toolApprovalService, never()).deny(anyLong(), anyString());
        assertEquals(400, r.getCode());
    }

    @Test
    void deny_rejectsWhenNotOwnedByCurrentUser() {
        ToolApprovalRequest req = syncRow(1L);
        req.setRequesterUserId(999L); // 其他用户发起的单
        when(mapper.selectById(1L)).thenReturn(req);

        R<Void> r = controller.deny(1L, "原因", 7L);

        verify(toolApprovalService, never()).deny(anyLong(), anyString());
        assertEquals(400, r.getCode());
    }

    @Test
    void deny_delegatesAndReturnsFail_whenNotPending() {
        when(mapper.selectById(1L)).thenReturn(syncRow(1L));
        when(toolApprovalService.deny(anyLong(), anyString())).thenReturn(false);

        R<Void> r = controller.deny(1L, "原因", 7L);

        assertEquals(400, r.getCode());
    }

    // ---------- GRAPH 整批决策 ----------

    @Test
    void decide_mapsApiVocabularyToDbVocabulary() {
        // 两张 PENDING 单：一条批准、一条拒绝。API 用 REJECTED，落库必须是 DENIED
        List<ToolApprovalRequest> pending = List.of(
                graphRow(1L, "call-1", ToolApprovalStatus.PENDING),
                graphRow(2L, "call-2", ToolApprovalStatus.PENDING));
        when(mapper.selectByThreadId(7L, THREAD_ID)).thenReturn(pending);
        when(toolApprovalService.isResumeReady(THREAD_ID)).thenReturn(true);

        R<DecideResult> r = controller.decide(new DecideRequest(THREAD_ID, List.of(
                new DecideRequest.DecisionItem("call-1", "APPROVED", null),
                new DecideRequest.DecisionItem("call-2", "REJECTED", "高危"))), 7L);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ToolApprovalService.GraphDecision>> captor =
                ArgumentCaptor.forClass(List.class);
        verify(toolApprovalService).decideGraphBatch(org.mockito.ArgumentMatchers.eq(7L),
                org.mockito.ArgumentMatchers.eq(THREAD_ID), captor.capture());
        List<ToolApprovalService.GraphDecision> decisions = captor.getValue();
        assertEquals(2, decisions.size());
        assertTrue(decisions.get(0).approved());
        assertFalse(decisions.get(1).approved());
        assertEquals("高危", decisions.get(1).reason());
        assertEquals(200, r.getCode());
    }

    @Test
    void decide_rejectsPartialCoverage_ofPendingBatch() {
        List<ToolApprovalRequest> pending = List.of(
                graphRow(1L, "call-1", ToolApprovalStatus.PENDING),
                graphRow(2L, "call-2", ToolApprovalStatus.PENDING));
        when(mapper.selectByThreadId(7L, THREAD_ID)).thenReturn(pending);

        // 缺 call-2：框架 validateFeedback 拿不到反馈会重新挂起，必须拒绝部分提交
        assertThrows(IllegalArgumentException.class, () -> controller.decide(
                new DecideRequest(THREAD_ID, List.of(
                        new DecideRequest.DecisionItem("call-1", "APPROVED", null))), 7L));

        verify(toolApprovalService, never()).decideGraphBatch(anyLong(), anyString(),
                org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    void decide_rejectsDuplicatedToolCallId() {
        when(mapper.selectByThreadId(7L, THREAD_ID)).thenReturn(List.of(
                graphRow(1L, "call-1", ToolApprovalStatus.PENDING)));

        assertThrows(IllegalArgumentException.class, () -> controller.decide(
                new DecideRequest(THREAD_ID, List.of(
                        new DecideRequest.DecisionItem("call-1", "APPROVED", null),
                        new DecideRequest.DecisionItem("call-1", "REJECTED", null))), 7L));
    }

    @Test
    void decide_rejectsUnknownDecisionVocabulary() {
        when(mapper.selectByThreadId(7L, THREAD_ID)).thenReturn(List.of(
                graphRow(1L, "call-1", ToolApprovalStatus.PENDING)));

        // DENIED 是 DB 词汇，不接受它作为 API 入参，避免两套词汇混用
        assertThrows(IllegalArgumentException.class, () -> controller.decide(
                new DecideRequest(THREAD_ID, List.of(
                        new DecideRequest.DecisionItem("call-1", "DENIED", null))), 7L));
    }

    @Test
    void decide_rejectsMalformedThreadId() {
        // 路径穿越式 threadId 不得进入查询
        assertThrows(IllegalArgumentException.class, () -> controller.decide(
                new DecideRequest("ag:7:../../etc/passwd", List.of(
                        new DecideRequest.DecisionItem("call-1", "APPROVED", null))), 7L));
    }

    @Test
    void decide_rejectsWhenThreadOwnedByOtherUser() {
        ToolApprovalRequest other = graphRow(1L, "call-1", ToolApprovalStatus.PENDING);
        other.setRequesterUserId(999L);
        when(mapper.selectByThreadId(7L, THREAD_ID)).thenReturn(List.of(other));

        assertThrows(IllegalArgumentException.class, () -> controller.decide(
                new DecideRequest(THREAD_ID, List.of(
                        new DecideRequest.DecisionItem("call-1", "APPROVED", null))), 7L));

        verify(toolApprovalService, never()).decideGraphBatch(anyLong(), anyString(),
                org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    void decide_resumeReadyComesFromDb_notFromSubmittedDecisions() {
        when(mapper.selectByThreadId(7L, THREAD_ID)).thenReturn(List.of(
                graphRow(1L, "call-1", ToolApprovalStatus.PENDING)));
        // 决策全部提交成功，但 DB 侧判定仍不可续跑（例：另一实例正在续跑，resume_state=RUNNING）
        when(toolApprovalService.isResumeReady(THREAD_ID)).thenReturn(false);

        R<DecideResult> r = controller.decide(new DecideRequest(THREAD_ID, List.of(
                new DecideRequest.DecisionItem("call-1", "APPROVED", null))), 7L);

        assertFalse(r.getData().resumeReady());
        verify(toolApprovalService).isResumeReady(THREAD_ID);
    }

    @Test
    void decision_countsStatuses_withExecutedAlsoCountedAsApproved() {
        when(mapper.selectByThreadId(7L, THREAD_ID)).thenReturn(List.of(
                graphRow(1L, "call-1", ToolApprovalStatus.PENDING),
                graphRow(2L, "call-2", ToolApprovalStatus.APPROVED),
                graphRow(3L, "call-3", ToolApprovalStatus.DENIED),
                graphRow(4L, "call-4", ToolApprovalStatus.EXECUTED)));
        when(toolApprovalService.isResumeReady(THREAD_ID)).thenReturn(false);

        R<ThreadDecision> r = controller.decision(THREAD_ID, 7L);

        ThreadDecision data = r.getData();
        assertEquals(THREAD_ID, data.threadId());
        assertEquals(ToolApprovalService.MODE_GRAPH, data.approvalMode());
        assertEquals(4, data.total());
        assertEquals(1, data.pending());
        // EXECUTED 既算已批准也算已执行
        assertEquals(2, data.approved());
        assertEquals(1, data.rejected());
        assertEquals(1, data.executed());
        assertEquals(ToolApprovalService.RESUME_STATE_NONE, data.resumeState());
        assertEquals(0, data.resumeAttempts());
        assertFalse(data.resumeReady());
    }

    @Test
    void decision_reportsLatestRoundResumeState_notOldestRound() {
        // 会话级 threadId 下会有多轮审批：resumeState/resumeAttempts 必须是当前轮次，
        // 否则前端拿到旧轮的 DONE/耗尽值，会对刚挂起的新轮做出「续跑多次失败」的错判
        ToolApprovalRequest stale = graphRow(1L, "call-1", ToolApprovalStatus.EXECUTED);
        stale.setResumeEpoch(1);
        stale.setResumeState(ToolApprovalService.RESUME_STATE_DONE);
        stale.setResumeAttempts(3);
        ToolApprovalRequest fresh = graphRow(2L, "call-2", ToolApprovalStatus.APPROVED);
        fresh.setResumeEpoch(2);
        fresh.setResumeState(ToolApprovalService.RESUME_STATE_NONE);
        fresh.setResumeAttempts(0);
        when(mapper.selectByThreadId(7L, THREAD_ID)).thenReturn(List.of(stale, fresh));
        when(toolApprovalService.isResumeReady(THREAD_ID)).thenReturn(true);

        ThreadDecision data = controller.decision(THREAD_ID, 7L).getData();

        assertEquals(ToolApprovalService.RESUME_STATE_NONE, data.resumeState(),
                "🔴 应返回当前轮次的续跑状态，而不是历史首单");
        assertEquals(0, data.resumeAttempts());
        assertTrue(data.resumeReady());
    }

    @Test
    void decision_downloadsConfiguredMaxResumeAttempts() {
        // 前端靠这个上限判「续跑已耗尽、停止轮询」。若不下发，前端只能硬编码 3，
        // 运维改 agent.approval.max-resume-attempts 后两边判定就会分叉。
        when(mapper.selectByThreadId(7L, THREAD_ID)).thenReturn(List.of(
                graphRow(1L, "call-1", ToolApprovalStatus.APPROVED)));
        when(toolApprovalService.isResumeReady(THREAD_ID)).thenReturn(false);
        when(toolApprovalService.maxResumeAttempts()).thenReturn(5);

        ThreadDecision data = controller.decision(THREAD_ID, 7L).getData();

        assertEquals(5, data.maxResumeAttempts(),
                "🔴 上限必须取服务端生效配置，不能由前端硬编码");
    }

    @Test
    void decision_rejectsWhenThreadMissing() {
        when(mapper.selectByThreadId(7L, THREAD_ID)).thenReturn(List.of());

        assertThrows(IllegalArgumentException.class, () -> controller.decision(THREAD_ID, 7L));
    }
}
