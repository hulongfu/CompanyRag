package com.company.rag.workflow.service;

import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.company.rag.common.event.WorkflowCompletedEvent;
import com.company.rag.common.security.SecurityUser;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.domain.model.WorkflowInstance;
import com.company.rag.workflow.domain.repository.ApproverGroupMemberMapper;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.domain.repository.WorkflowInstanceMapper;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Task 12：审批终态事件（WorkflowCompletedEvent）发布收口测试。
 *
 * <p>守五条红线：
 * ① 通过且跑到终点 → COMPLETED + __final_output__ 文本 + origin 会话/定义名；
 * ② 拒绝且跑到终点 → REJECTED + 审批理由，outputText 必须为 null；
 * ③ 多 interrupt 图 resume 后再次中断（继续等人）→ 绝不发事件；
 * ④ resumeRetry 显式判决不得默认通过；
 * ⑤ resume 失败 → ResumeFailedException 且绝不发事件（否则会话里出现「已完成」的假消息）。</p>
 *
 * <p>上下文搭法与 {@code WorkflowApprovalServiceTest} 一致：TenantContext 提供租户，
 * SecurityContext 放 {@link SecurityUser}（role=manager）满足 assertCanApprove 的 fail-closed 校验。</p>
 */
class WorkflowApprovalServiceResumeEventTest {

    private static final long TENANT = 1L;
    private static final long TASK_ID = 10L;
    private static final long INSTANCE_ID = 101L;
    private static final String GRAPH_ID = "wf-expense";
    private static final String GRAPH_NAME = "报销审批";
    private static final String SESSION_ID = "sess-abc";
    private static final long ORIGIN_USER_ID = 9L;

    @BeforeAll
    static void initEntityTableInfo() {
        // 纯单测无 Spring 上下文；补偿回滚走 LambdaUpdateWrapper，解析列名依赖 TableInfo 缓存
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                WorkflowApprovalTask.class);
    }

    private WorkflowApprovalTaskMapper taskMapper;
    private WorkflowInstanceMapper instanceMapper;
    private WorkflowDefinitionMapper definitionMapper;
    private ApplicationEventPublisher publisher;
    private WorkflowInstanceService instanceService;
    private WorkflowApprovalService svc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
        TenantContext.setSchema("tenant_1");
        SecurityUser su = new SecurityUser(7L, TENANT, List.of(TENANT), "tester", "", "manager", true);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(su, null, su.getAuthorities()));

        taskMapper = mock(WorkflowApprovalTaskMapper.class);
        instanceMapper = mock(WorkflowInstanceMapper.class);
        definitionMapper = mock(WorkflowDefinitionMapper.class);
        publisher = mock(ApplicationEventPublisher.class);
        instanceService = mock(WorkflowInstanceService.class);

        svc = spy(new WorkflowApprovalService(taskMapper, instanceMapper, definitionMapper, publisher,
                mock(ApproverGroupMemberMapper.class)));
        svc.setInstanceService(instanceService);
        // atomicFlipDecision 是本类自身的 package-private 方法（内部只调 mapper.update）：
        // 用 spy + doReturn 直接放行闸门，使本类只聚焦「事件是否发、发什么」，不重复决策落库断言
        doReturn(1).when(svc).atomicFlipDecision(anyLong(), anyLong(), anyBoolean(), any());

        when(taskMapper.selectById(TASK_ID)).thenReturn(pending());
        when(instanceMapper.selectById(INSTANCE_ID)).thenReturn(instance());
        when(definitionMapper.selectByGraphId(GRAPH_ID)).thenReturn(definition());
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
    }

    private WorkflowApprovalTask pending() {
        WorkflowApprovalTask t = new WorkflowApprovalTask();
        t.setId(TASK_ID);
        t.setInstanceId(INSTANCE_ID);
        t.setTenantId(TENANT);
        t.setApproverRole("manager");
        t.setStatus("PENDING");
        return t;
    }

    private WorkflowInstance instance() {
        WorkflowInstance inst = new WorkflowInstance();
        inst.setId(INSTANCE_ID);
        inst.setTenantId(TENANT);
        inst.setGraphId(GRAPH_ID);
        inst.setStatus("RUNNING");
        inst.setOriginSessionId(SESSION_ID);
        inst.setOriginUserId(ORIGIN_USER_ID);
        // 时延 = createdAt → 终态，给一个可断言的非零起点
        inst.setCreatedAt(LocalDateTime.now().minus(java.time.Duration.ofMillis(1500L)));
        return inst;
    }

    private WorkflowDefinition definition() {
        WorkflowDefinition d = new WorkflowDefinition();
        d.setGraphId(GRAPH_ID);
        d.setName(GRAPH_NAME);
        d.setStatus("ENABLED");
        return d;
    }

    private static NodeOutput nodeOutputWith(Map<String, Object> data) {
        // NodeOutput 构造是 protected（跨包不可见），只能走 public 静态工厂
        return NodeOutput.of("end", "end", new OverAllState(new HashMap<>(data)), null);
    }

    private WorkflowCompletedEvent capturedEvent() {
        ArgumentCaptor<WorkflowCompletedEvent> cap = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
        verify(publisher).publishEvent(cap.capture());
        return cap.getValue();
    }

    // ---- ① 通过 → COMPLETED ----

    @Test
    void approve_completed_publishes_completed_event_with_final_output() {
        when(instanceService.resume(INSTANCE_ID, Map.of("approved", true)))
                .thenReturn(WorkflowResult.completed(INSTANCE_ID,
                        nodeOutputWith(Map.of(WorkflowKeys.FINAL_OUTPUT, "报销已打款"))));

        assertTrue(svc.approve(TASK_ID, true).ok);

        WorkflowCompletedEvent e = capturedEvent();
        assertEquals(WorkflowCompletedEvent.TerminalStatus.COMPLETED, e.getTerminalStatus());
        assertEquals(INSTANCE_ID, e.getInstanceId());
        assertEquals(GRAPH_ID, e.getGraphId());
        assertEquals(GRAPH_NAME, e.getGraphName());
        assertEquals(TENANT, e.getTenantId());
        assertEquals(SESSION_ID, e.getOriginSessionId(), "回写定位必须取实例落库的 origin 字段");
        assertEquals(ORIGIN_USER_ID, e.getOriginUserId());
        assertEquals("报销已打款", e.getOutputText());
        assertNull(e.getDecisionReason());
        assertTrue(e.getLatencyMs() >= 1500L, "时延语义=实例创建→终态: " + e.getLatencyMs());
    }

    // ---- ② 拒绝 → REJECTED ----

    @Test
    void reject_completed_publishes_rejected_event_with_reason() {
        when(instanceService.resume(INSTANCE_ID, Map.of("approved", false)))
                .thenReturn(WorkflowResult.completed(INSTANCE_ID,
                        nodeOutputWith(Map.of(WorkflowKeys.FINAL_OUTPUT, "不应出现"))));

        assertTrue(svc.reject(TASK_ID, "金额超限").ok);

        WorkflowCompletedEvent e = capturedEvent();
        assertEquals(WorkflowCompletedEvent.TerminalStatus.REJECTED, e.getTerminalStatus());
        assertEquals("金额超限", e.getDecisionReason());
        assertNull(e.getOutputText(), "拒绝不得把节点残留输出当成结果回写会话");
    }

    // ---- ③ resume 后再中断：不是终态 ----

    @Test
    void resume_still_interrupted_publishes_nothing() {
        when(instanceService.resume(INSTANCE_ID, Map.of("approved", true)))
                .thenReturn(WorkflowResult.interrupted(INSTANCE_ID, "gate_2", 555L));

        assertTrue(svc.approve(TASK_ID, true).ok);

        verify(publisher, never()).publishEvent(any());
    }

    // ---- ④ resumeRetry 显式判决 ----

    @Test
    void resumeRetry_false_publishes_rejected_not_completed() {
        when(instanceService.resume(INSTANCE_ID, Map.of("approved", false)))
                .thenReturn(WorkflowResult.completed(INSTANCE_ID, nodeOutputWith(Map.of())));

        assertTrue(svc.resumeRetry(TASK_ID, false).ok);

        WorkflowCompletedEvent e = capturedEvent();
        assertEquals(WorkflowCompletedEvent.TerminalStatus.REJECTED, e.getTerminalStatus(),
                "resumeRetry(false) 绝不能被当成通过");
        assertNull(e.getOutputText());
    }

    // ---- ⑤ resume 失败：不发事件 ----

    @Test
    void resume_failure_throws_and_publishes_nothing() {
        when(instanceService.resume(INSTANCE_ID, Map.of("approved", true)))
                .thenThrow(new RuntimeException("checkpoint broken"));

        assertThrows(WorkflowApprovalService.ResumeFailedException.class, () -> svc.approve(TASK_ID, true));

        verify(publisher, never()).publishEvent(any());
    }

    /** 实例查不到（并发删除/跨租户）时不得发事件，也不能把审批接口带崩 */
    @Test
    void missing_instance_publishes_nothing_but_keeps_approval_ok() {
        when(instanceMapper.selectById(INSTANCE_ID)).thenReturn(null);
        when(instanceService.resume(INSTANCE_ID, Map.of("approved", true)))
                .thenReturn(WorkflowResult.completed(INSTANCE_ID, nodeOutputWith(Map.of())));

        assertTrue(svc.approve(TASK_ID, true).ok);

        verify(publisher, never()).publishEvent(any());
    }

    /** 定义被删（graphName 缺失）仍要发事件：监听器回落 graphId，会话回写不能因此静默丢失 */
    @Test
    void missing_definition_still_publishes_with_null_graphName() {
        when(definitionMapper.selectByGraphId(GRAPH_ID)).thenReturn(null);
        when(instanceService.resume(INSTANCE_ID, Map.of("approved", true)))
                .thenReturn(WorkflowResult.completed(INSTANCE_ID,
                        nodeOutputWith(Map.of(WorkflowKeys.FINAL_OUTPUT, "done"))));

        assertTrue(svc.approve(TASK_ID, true).ok);

        assertNull(capturedEvent().getGraphName());
    }

    /** 事件发布本身抛异常（如监听器同步炸了）绝不能把已生效的审批翻成 500 */
    @Test
    void publisher_failure_does_not_break_approval() {
        org.mockito.Mockito.doThrow(new RuntimeException("listener exploded"))
                .when(publisher).publishEvent(any());
        when(instanceService.resume(INSTANCE_ID, Map.of("approved", true)))
                .thenReturn(WorkflowResult.completed(INSTANCE_ID,
                        nodeOutputWith(Map.of(WorkflowKeys.FINAL_OUTPUT, "done"))));

        assertTrue(svc.approve(TASK_ID, true).ok);
    }
}
