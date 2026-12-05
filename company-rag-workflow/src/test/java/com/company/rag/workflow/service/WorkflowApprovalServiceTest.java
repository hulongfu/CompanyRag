package com.company.rag.workflow.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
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
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

class WorkflowApprovalServiceTest {

    private static final long CURRENT_TENANT = 1L;

    /**
     * 纯单测无 Spring 上下文，需手动初始化实体 TableInfo，否则 {@code LambdaUpdateWrapper}
     * 解析列名时报 "can not find lambda cache"（**单类/单方法运行必现**，全类同跑时仅因
     * 其他测试先加载了 MyBatis-Plus 而侥幸通过）。与 tenant 模块 {@code AuditLogQueryServiceTest}
     * 保持同一写法。
     */
    @BeforeAll
    static void initEntityTableInfo() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), WorkflowApprovalTask.class);
    }

    private WorkflowApprovalService newService(WorkflowApprovalTaskMapper mapper, WorkflowInstanceService instance) {
        WorkflowApprovalService svc = new WorkflowApprovalService(mapper,
                mock(WorkflowInstanceMapper.class), mock(WorkflowDefinitionMapper.class),
                mock(ApplicationEventPublisher.class), mock(ApproverGroupMemberMapper.class));
        ReflectionTestUtils.setField(svc, "instanceService", instance);
        return svc;
    }

    private WorkflowApprovalTask pendingTask(Long id, Long instanceId) {
        return pendingTask(id, instanceId, CURRENT_TENANT, "manager");
    }

    private WorkflowApprovalTask pendingTask(Long id, Long instanceId, Long tenantId, String role) {
        WorkflowApprovalTask t = new WorkflowApprovalTask();
        t.setId(id);
        t.setInstanceId(instanceId);
        t.setTenantId(tenantId);
        t.setApproverRole(role);
        t.setStatus("PENDING");
        return t;
    }

    @BeforeEach
    void setUpContext() {
        TenantContext.setTenantId(CURRENT_TENANT);
        TenantContext.setSchema("tenant_1");
        authAs("manager");
    }

    @AfterEach
    void clearContext() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
    }

    /** 写入已认证安全上下文（UserContext 静态读取），使 assertCanApprove fail-closed 校验有据可依。 */
    private void authAs(String role) {
        SecurityUser su = new SecurityUser(7L, CURRENT_TENANT, List.of(CURRENT_TENANT), "tester", "", role, true);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(su, null, su.getAuthorities()));
    }

    /** 两段式成功：PENDING->APPROVED 影响 1 行，随后驱动 resume 成功 */
    @Test
    void approve_happy_path_flips_and_resumes() {
        WorkflowApprovalTaskMapper mapper = mock(WorkflowApprovalTaskMapper.class);
        WorkflowInstanceService instance = mock(WorkflowInstanceService.class);
        when(mapper.update(any(WorkflowApprovalTask.class), any())).thenReturn(1); // flip
        when(mapper.selectById(1L)).thenReturn(pendingTask(1L, 100L));
        when(instance.resume(100L, Map.of("approved", true))).thenReturn(WorkflowResult.completed(100L, "ok"));

        WorkflowApprovalService svc = newService(mapper, instance);
        var r = svc.approve(1L, true);

        assertTrue(r.ok);
        assertEquals(100L, r.instanceId);
        // 翻 PENDING->APPROVED 时状态被置为 APPROVED
        ArgumentCaptor<WorkflowApprovalTask> cap = ArgumentCaptor.forClass(WorkflowApprovalTask.class);
        verify(mapper).update(cap.capture(), any());
        assertEquals("APPROVED", cap.getValue().getStatus());
        verify(instance).resume(100L, Map.of("approved", true));
    }

    /** 并发/已决策：PENDING->APPROVED 影响 0 行，应抛 ConflictException（409 语义） */
    @Test
    void approve_already_decided_throws_conflict() {
        WorkflowApprovalTaskMapper mapper = mock(WorkflowApprovalTaskMapper.class);
        WorkflowInstanceService instance = mock(WorkflowInstanceService.class);
        when(mapper.selectById(1L)).thenReturn(pendingTask(1L, 100L));
        when(mapper.update(any(WorkflowApprovalTask.class), any())).thenReturn(0); // 非 PENDING

        WorkflowApprovalService svc = newService(mapper, instance);
        assertThrows(WorkflowApprovalService.ConflictException.class, () -> svc.approve(1L, true));
        // resume 绝不应被调用
        verify(instance, never()).resume(anyLong(), any());
    }

    /** 补偿回滚：resume 抛错时 task 回滚到 PENDING，并抛 ResumeFailedException（可重试） */
    @Test
    void approve_resume_failure_rolls_back_to_pending() {
        WorkflowApprovalTaskMapper mapper = mock(WorkflowApprovalTaskMapper.class);
        WorkflowInstanceService instance = mock(WorkflowInstanceService.class);
        when(mapper.update(any(WorkflowApprovalTask.class), any())).thenReturn(1); // flip 成功 + 回滚也走此 stub
        when(mapper.selectById(1L)).thenReturn(pendingTask(1L, 100L));
        when(instance.resume(100L, Map.of("approved", true)))
                .thenThrow(new RuntimeException("checkpoint broken"));

        WorkflowApprovalService svc = newService(mapper, instance);
        WorkflowApprovalService.ResumeFailedException ex = assertThrows(
                WorkflowApprovalService.ResumeFailedException.class, () -> svc.approve(1L, true));
        assertTrue(ex.getCause() instanceof RuntimeException);

        // 应发生两次 update：先 flip APPROVED，再补偿 PENDING
        ArgumentCaptor<WorkflowApprovalTask> cap = ArgumentCaptor.forClass(WorkflowApprovalTask.class);
        verify(mapper, times(2)).update(cap.capture(), any());
        // 第二次更新（回滚）状态应为 PENDING
        assertEquals("PENDING", cap.getAllValues().get(1).getStatus());
    }

    /** reject 独立实现：decision=false，路径与 approve 一致（不再自调用 approve） */
    @Test
    void reject_reuses_approve_path() {
        WorkflowApprovalTaskMapper mapper = mock(WorkflowApprovalTaskMapper.class);
        WorkflowInstanceService instance = mock(WorkflowInstanceService.class);
        when(mapper.update(any(WorkflowApprovalTask.class), any())).thenReturn(1);
        when(mapper.selectById(2L)).thenReturn(pendingTask(2L, 200L));
        when(instance.resume(200L, Map.of("approved", false))).thenReturn(WorkflowResult.completed(200L, "rejected"));

        WorkflowApprovalService svc = newService(mapper, instance);
        var r = svc.reject(2L, "no");
        assertTrue(r.ok);
        verify(instance).resume(200L, Map.of("approved", false));
    }

    // ---- 遗留①：租户收敛 ----

    /** UPDATE 条件必须带 tenantId（纵深防御，防恶意构造他租户 taskId 越权） */
    @Test
    void approve_update_wrapper_carries_tenant_convergence() {
        WorkflowApprovalTaskMapper mapper = mock(WorkflowApprovalTaskMapper.class);
        WorkflowInstanceService instance = mock(WorkflowInstanceService.class);
        when(mapper.update(any(WorkflowApprovalTask.class), any())).thenReturn(1);
        when(mapper.selectById(1L)).thenReturn(pendingTask(1L, 100L));
        when(instance.resume(100L, Map.of("approved", true))).thenReturn(WorkflowResult.completed(100L, "ok"));

        newService(mapper, instance).approve(1L, true);

        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<WorkflowApprovalTask>> wcap =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(mapper).update(any(WorkflowApprovalTask.class), wcap.capture());
        // SQL 片段与参数对都必须包含 tenant_id 收敛条件
        assertTrue(wcap.getValue().getSqlSegment().contains("tenant_id"),
                "UPDATE wrapper must carry tenant_id convergence: " + wcap.getValue().getSqlSegment());
        assertTrue(wcap.getValue().getParamNameValuePairs().containsValue(CURRENT_TENANT),
                "UPDATE params must bind current tenantId");
    }

    /** 纵深防御：task 归属他租户（search_path 万一失效）→ 409，绝不驱动 resume */
    @Test
    void approve_cross_tenant_task_rejected_by_ownership_assert() {
        WorkflowApprovalTaskMapper mapper = mock(WorkflowApprovalTaskMapper.class);
        WorkflowInstanceService instance = mock(WorkflowInstanceService.class);
        // selectById 竟返回他租户 task（模拟 search_path 路由失效）
        when(mapper.selectById(1L)).thenReturn(pendingTask(1L, 100L, 999L, "manager"));
        when(mapper.update(any(WorkflowApprovalTask.class), any())).thenReturn(1);

        WorkflowApprovalService svc = newService(mapper, instance);
        assertThrows(WorkflowApprovalService.ConflictException.class, () -> svc.approve(1L, true));
        verify(instance, never()).resume(anyLong(), any());
        verify(mapper, never()).update(any(WorkflowApprovalTask.class), any());
    }

    /** 无租户上下文 → fail-fast，不落任何更新 */
    @Test
    void approve_without_tenant_context_fails_fast() {
        TenantContext.clear();
        WorkflowApprovalTaskMapper mapper = mock(WorkflowApprovalTaskMapper.class);
        WorkflowInstanceService instance = mock(WorkflowInstanceService.class);

        WorkflowApprovalService svc = newService(mapper, instance);
        assertThrows(IllegalStateException.class, () -> svc.approve(1L, true));
        verify(mapper, never()).update(any(WorkflowApprovalTask.class), any());
    }

    // ---- 遗留②：角色鉴权（fail-closed） ----

    /** 角色与 approverRole 不符 → 403，不驱动 resume */
    @Test
    void approve_forbidden_role_rejected() {
        authAs("viewer");
        WorkflowApprovalTaskMapper mapper = mock(WorkflowApprovalTaskMapper.class);
        WorkflowInstanceService instance = mock(WorkflowInstanceService.class);
        when(mapper.selectById(1L)).thenReturn(pendingTask(1L, 100L, CURRENT_TENANT, "manager"));
        when(mapper.update(any(WorkflowApprovalTask.class), any())).thenReturn(1);

        WorkflowApprovalService svc = newService(mapper, instance);
        assertThrows(WorkflowApprovalService.ForbiddenException.class, () -> svc.approve(1L, true));
        verify(instance, never()).resume(anyLong(), any());
        verify(mapper, never()).update(any(WorkflowApprovalTask.class), any());
    }

    /** 无认证上下文（绕过过滤器直连）→ fail-closed 403 */
    @Test
    void approve_without_security_context_rejected() {
        SecurityContextHolder.clearContext();
        WorkflowApprovalTaskMapper mapper = mock(WorkflowApprovalTaskMapper.class);
        WorkflowInstanceService instance = mock(WorkflowInstanceService.class);
        when(mapper.selectById(1L)).thenReturn(pendingTask(1L, 100L));

        WorkflowApprovalService svc = newService(mapper, instance);
        assertThrows(WorkflowApprovalService.ForbiddenException.class, () -> svc.approve(1L, true));
        verify(mapper, never()).update(any(WorkflowApprovalTask.class), any());
    }

    /** ADMIN 通吃：可审批任意 approverRole 的任务 */
    @Test
    void approve_admin_bypasses_role_check() {
        authAs("ADMIN");
        WorkflowApprovalTaskMapper mapper = mock(WorkflowApprovalTaskMapper.class);
        WorkflowInstanceService instance = mock(WorkflowInstanceService.class);
        when(mapper.update(any(WorkflowApprovalTask.class), any())).thenReturn(1);
        when(mapper.selectById(1L)).thenReturn(pendingTask(1L, 100L, CURRENT_TENANT, "risk-officer"));
        when(instance.resume(100L, Map.of("approved", true))).thenReturn(WorkflowResult.completed(100L, "ok"));

        WorkflowApprovalService svc = newService(mapper, instance);
        var r = svc.approve(1L, true);
        assertTrue(r.ok);
        verify(instance).resume(100L, Map.of("approved", true));
    }

    /** resumeRetry 同样执行租户收敛 + 角色鉴权 */
    @Test
    void resume_retry_applies_same_guards() {
        WorkflowApprovalTaskMapper mapper = mock(WorkflowApprovalTaskMapper.class);
        WorkflowInstanceService instance = mock(WorkflowInstanceService.class);
        when(mapper.selectById(1L)).thenReturn(pendingTask(1L, 100L));
        when(instance.resume(100L, Map.of("approved", true))).thenReturn(WorkflowResult.completed(100L, "ok"));

        WorkflowApprovalService svc = newService(mapper, instance);
        var r = svc.resumeRetry(1L, true);
        assertTrue(r.ok);

        // 角色不符时同样 403
        authAs("viewer");
        assertThrows(WorkflowApprovalService.ForbiddenException.class, () -> svc.resumeRetry(1L, true));
    }

    /** 只配分组的节点：role 必须留 NULL，否则 DB 的 chk_wf_appr_target 会拒收且门禁分支歧义 */
    @Test
    void createTask_withGroupId_leavesRoleNull() {
        WorkflowApprovalTaskMapper mapper = mock(WorkflowApprovalTaskMapper.class);
        when(mapper.insert(any(WorkflowApprovalTask.class))).thenAnswer(inv -> {
            inv.getArgument(0, WorkflowApprovalTask.class).setId(99L);
            return 1;
        });
        WorkflowApprovalService svc = newService(mapper, mock(WorkflowInstanceService.class));

        Long id = svc.createTask(1L, "g", null, 7L, null, CURRENT_TENANT, null);

        ArgumentCaptor<WorkflowApprovalTask> cap = ArgumentCaptor.forClass(WorkflowApprovalTask.class);
        verify(mapper).insert(cap.capture());
        assertEquals(99L, id);
        assertEquals(7L, cap.getValue().getApproverGroupId());
        assertNull(cap.getValue().getApproverRole(), "只配 group 的单绝不能带上角色");
    }

    /** 回归锁：5 参委托版必须把 groupId 传成 null，存量角色建单路径逐字不变 */
    @Test
    void createTask_fiveArgOverload_leavesGroupIdNull() {
        WorkflowApprovalTaskMapper mapper = mock(WorkflowApprovalTaskMapper.class);
        WorkflowApprovalService svc = newService(mapper, mock(WorkflowInstanceService.class));

        svc.createTask(1L, "g", "manager", null, CURRENT_TENANT);

        ArgumentCaptor<WorkflowApprovalTask> cap = ArgumentCaptor.forClass(WorkflowApprovalTask.class);
        verify(mapper).insert(cap.capture());
        assertNull(cap.getValue().getApproverGroupId());
        assertEquals("manager", cap.getValue().getApproverRole());
    }

    /**
     * 回归锁：门禁/并发异常必须继承 BizException 并携带 403/409，
     * 否则 GlobalExceptionHandler 会落到 RuntimeException 兜底分支返回 500。
     * 仅断言异常类型测不到 HTTP 码，故此处直接校验 code。
     */
    @Test
    void gateExceptions_carryHttpSemanticCode() {
        WorkflowApprovalService.ForbiddenException forbidden =
                new WorkflowApprovalService.ForbiddenException("no right");
        WorkflowApprovalService.ConflictException conflict =
                new WorkflowApprovalService.ConflictException("already decided");

        assertInstanceOf(BizException.class, forbidden);
        assertInstanceOf(BizException.class, conflict);
        assertEquals(403, forbidden.getCode());
        assertEquals(409, conflict.getCode());
    }
}
