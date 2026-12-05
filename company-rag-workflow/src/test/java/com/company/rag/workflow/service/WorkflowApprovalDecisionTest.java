package com.company.rag.workflow.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.company.rag.common.exception.BizException;
import com.company.rag.common.security.SecurityUser;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.domain.repository.ApproverGroupMemberMapper;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.domain.repository.WorkflowInstanceMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Task 13 决策落库正确性测试（§5.1–5.3，修 W4）。
 *
 * <p>与 {@code WorkflowApprovalServiceTest} 的分工：那个类守「两段式 + 租户收敛 + 角色鉴权」，
 * 本类专守本次修的四个正确性点：按 decision 落态、reason 落库、回滚条件覆盖 REJECTED、
 * resumeRetry 判决不得硬编码 true。</p>
 */
class WorkflowApprovalDecisionTest {

    private static final long TENANT = 1L;
    private static final long TASK_ID = 11L;
    private static final long INSTANCE_ID = 101L;

    @BeforeAll
    static void initEntityTableInfo() {
        // 纯单测无 Spring 上下文，LambdaUpdateWrapper 解析列名依赖 TableInfo 缓存
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                WorkflowApprovalTask.class);
    }

    private WorkflowApprovalTaskMapper mapper;
    private WorkflowInstanceService instance;
    private WorkflowApprovalService svc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
        TenantContext.setSchema("tenant_1");
        SecurityUser su = new SecurityUser(7L, TENANT, List.of(TENANT), "tester", "", "manager", true);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(su, null, su.getAuthorities()));

        mapper = mock(WorkflowApprovalTaskMapper.class);
        instance = mock(WorkflowInstanceService.class);
        svc = new WorkflowApprovalService(mapper,
                mock(WorkflowInstanceMapper.class), mock(WorkflowDefinitionMapper.class),
                mock(ApplicationEventPublisher.class), mock(ApproverGroupMemberMapper.class));
        ReflectionTestUtils.setField(svc, "instanceService", instance);
        when(mapper.selectById(TASK_ID)).thenReturn(pending());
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

    /** 捕获全部 update 的实体，便于逐次断言落库值 */
    private List<WorkflowApprovalTask> capturedEntities(int expectedUpdates) {
        ArgumentCaptor<WorkflowApprovalTask> cap = ArgumentCaptor.forClass(WorkflowApprovalTask.class);
        verify(mapper, times(expectedUpdates)).update(cap.capture(), any());
        return cap.getAllValues();
    }

    // ---- 正常 ----

    /** §5.1：approve(true) 必须落 APPROVED 且写 decided_at */
    @Test
    void approve_true_persists_approved_with_decidedAt() {
        when(mapper.update(any(WorkflowApprovalTask.class), any())).thenReturn(1);
        when(instance.resume(INSTANCE_ID, Map.of("approved", true)))
                .thenReturn(WorkflowResult.completed(INSTANCE_ID, "ok"));

        assertTrue(svc.approve(TASK_ID, true).ok);

        WorkflowApprovalTask u = capturedEntities(1).get(0);
        assertEquals("APPROVED", u.getStatus());
        assertNotNull(u.getDecidedAt(), "决策时间必须落库，供历史审计");
    }

    /** §5.1：approve(false) 必须落 REJECTED —— 原实现无条件 APPROVED，是本次要修的不可读根因 */
    @Test
    void approve_false_persists_rejected_not_approved() {
        when(mapper.update(any(WorkflowApprovalTask.class), any())).thenReturn(1);
        when(instance.resume(INSTANCE_ID, Map.of("approved", false)))
                .thenReturn(WorkflowResult.completed(INSTANCE_ID, "rejected"));

        assertTrue(svc.approve(TASK_ID, false).ok);

        assertEquals("REJECTED", capturedEntities(1).get(0).getStatus());
        verify(instance).resume(INSTANCE_ID, Map.of("approved", false));
    }

    /** §5.2：拒绝必须把 reason 落库，并把 approved=false 传给 resume */
    @Test
    void reject_persists_reason_and_resumes_with_false() {
        when(mapper.update(any(WorkflowApprovalTask.class), any())).thenReturn(1);
        when(instance.resume(INSTANCE_ID, Map.of("approved", false)))
                .thenReturn(WorkflowResult.completed(INSTANCE_ID, "rejected"));

        assertTrue(svc.reject(TASK_ID, "内容不合规").ok);

        verify(instance).resume(INSTANCE_ID, Map.of("approved", false));

        ArgumentCaptor<WorkflowApprovalTask> entity = ArgumentCaptor.forClass(WorkflowApprovalTask.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<LambdaUpdateWrapper<WorkflowApprovalTask>> wrapper =
                ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(mapper).update(entity.capture(), wrapper.capture());

        assertEquals("REJECTED", entity.getValue().getStatus());
        // reason 经 wrapper 的 set() 显式写入（实体更新会忽略 null，改判时需覆盖旧值）
        assertTrue(wrapper.getValue().getParamNameValuePairs().containsValue("内容不合规"),
                "decision_reason 必须显式落库: " + wrapper.getValue().getParamNameValuePairs());
    }

    // ---- 边界 ----

    /** 边界：空 reason 直接 400，绝不落库、绝不驱动 resume */
    @Test
    void reject_with_blank_reason_is_rejected_before_any_write() {
        assertThrows(BizException.class, () -> svc.reject(TASK_ID, "   "));
        assertThrows(BizException.class, () -> svc.reject(TASK_ID, null));
        verify(mapper, never()).update(any(WorkflowApprovalTask.class), any());
        verify(instance, never()).resume(anyLong(), any());
    }

    /** 边界：已决策单重复审批 → 409，且不驱动 resume（两段式的并发闸门） */
    @Test
    void reject_on_already_decided_task_throws_conflict() {
        when(mapper.update(any(WorkflowApprovalTask.class), any())).thenReturn(0);
        assertThrows(WorkflowApprovalService.ConflictException.class, () -> svc.reject(TASK_ID, "重复"));
        verify(instance, never()).resume(anyLong(), any());
    }

    // ---- 异常：W4 权限级正确性 ----

    /**
     * §5.2 核心：拒绝后 resume 失败，补偿回滚条件必须覆盖 REJECTED。
     * 否则该单永远停在 REJECTED，重试一律 409 死锁。
     */
    @Test
    void reject_resume_failure_rolls_back_from_rejected() {
        when(mapper.update(any(WorkflowApprovalTask.class), any())).thenReturn(1);
        when(instance.resume(INSTANCE_ID, Map.of("approved", false)))
                .thenThrow(new RuntimeException("checkpoint broken"));

        WorkflowApprovalService.ResumeFailedException ex = assertThrows(
                WorkflowApprovalService.ResumeFailedException.class, () -> svc.reject(TASK_ID, "内容不合规"));
        assertTrue(ex.getCause() instanceof RuntimeException);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<LambdaUpdateWrapper<WorkflowApprovalTask>> wrapper =
                ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        ArgumentCaptor<WorkflowApprovalTask> entity = ArgumentCaptor.forClass(WorkflowApprovalTask.class);
        verify(mapper, times(2)).update(entity.capture(), wrapper.capture());

        // 第 2 次是补偿回滚
        assertEquals("PENDING", entity.getAllValues().get(1).getStatus());
        LambdaUpdateWrapper<WorkflowApprovalTask> rollback = wrapper.getAllValues().get(1);
        // MyBatis-Plus 的 in() 参数值在 SQL 段物化时才写入 paramNameValuePairs，故先取 SQL 再断言绑定值
        String rollbackSql = rollback.getSqlSegment();
        assertTrue(rollbackSql.contains("IN"), "回滚条件应为 status IN (...): " + rollbackSql);
        assertTrue(rollback.getParamNameValuePairs().containsValue("REJECTED"),
                "回滚条件必须含 REJECTED，否则拒绝后失败永远回不了 PENDING: "
                        + rollback.getParamNameValuePairs());
        assertTrue(rollback.getParamNameValuePairs().containsValue("APPROVED"),
                "回滚条件仍须覆盖 APPROVED");
    }

    /**
     * §5.2 核心：resumeRetry 必须把调用方判决原样透传。
     * decision=false 时绝不能出现 approved=true —— 原实现硬编码 true，会把拒绝翻成通过。
     */
    @Test
    void resumeRetry_passes_decision_through_never_hardcoded_true() {
        when(instance.resume(INSTANCE_ID, Map.of("approved", false)))
                .thenReturn(WorkflowResult.completed(INSTANCE_ID, "rejected"));

        assertTrue(svc.resumeRetry(TASK_ID, false).ok);

        ArgumentCaptor<Map<String, Object>> cap = ArgumentCaptor.forClass(Map.class);
        verify(instance).resume(anyLong(), cap.capture());
        assertEquals(Boolean.FALSE, cap.getValue().get("approved"),
                "resumeRetry(false) 绝不能把拒绝变成通过");
        assertFalse(cap.getValue().containsValue(Boolean.TRUE));
        // 重试路径本身不再翻状态（task 已回 PENDING）
        verify(mapper, never()).update(any(WorkflowApprovalTask.class), any());
    }

    /** resumeRetry(true) 对称校验：透传 approved=true */
    @Test
    void resumeRetry_true_passes_approved_true() {
        when(instance.resume(INSTANCE_ID, Map.of("approved", true)))
                .thenReturn(WorkflowResult.completed(INSTANCE_ID, "ok"));

        assertTrue(svc.resumeRetry(TASK_ID, true).ok);
        verify(instance).resume(INSTANCE_ID, Map.of("approved", true));
    }

    /** 非 PENDING（如尚未回滚成功的 REJECTED）不允许重试 → 409 */
    @Test
    void resumeRetry_on_non_pending_throws_conflict() {
        WorkflowApprovalTask rejected = pending();
        rejected.setStatus("REJECTED");
        when(mapper.selectById(TASK_ID)).thenReturn(rejected);

        assertThrows(WorkflowApprovalService.ConflictException.class, () -> svc.resumeRetry(TASK_ID, false));
        verify(instance, never()).resume(anyLong(), any());
    }
}
