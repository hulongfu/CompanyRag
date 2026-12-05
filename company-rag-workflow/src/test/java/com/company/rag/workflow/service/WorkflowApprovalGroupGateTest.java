package com.company.rag.workflow.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.company.rag.common.security.SecurityUser;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.domain.repository.ApproverGroupMemberMapper;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.domain.repository.WorkflowInstanceMapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/**
 * 分组归属门禁（spec §4.1 / §7）。三个入口 approve/reject/resumeRetry 共用 assertCanApprove，
 * 故统一用 approve 驱动；异常一律用 WorkflowApprovalService.ForbiddenException（403 语义）。
 */
class WorkflowApprovalGroupGateTest {

    private static final long TENANT = 1L;
    private static final long CURRENT_USER = 42L;
    private static final long GROUP = 7L;

    /** 纯单测无 Spring 上下文，必须手动初始化实体 TableInfo，否则 LambdaUpdateWrapper 解析列名报错
     *  （单类运行必现）。与 WorkflowApprovalServiceTest 同款写法。 */
    @BeforeAll
    static void initEntityTableInfo() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                WorkflowApprovalTask.class);
    }

    private WorkflowApprovalTaskMapper taskMapper;
    private ApproverGroupMemberMapper memberMapper;
    private WorkflowInstanceService instanceService;
    private WorkflowApprovalService svc;

    /** 与 WorkflowApprovalServiceTest 的 authAs 同款构造方式，只是把 userId 参数化 */
    private void authAs(String role, Long userId) {
        SecurityUser su = new SecurityUser(userId, TENANT, List.of(TENANT), "u" + userId, "", role, true);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(su, null, su.getAuthorities()));
    }

    /** 无 user id 的主体：模拟「有角色但拿不到 id」的降级态，用于验证 §4.1-6 的独立校验 */
    private void authWithoutUserId() {
        authAs("user", null);   // role 必须非空，否则构造器内 toUpperCase() 抛 NPE
    }

    private WorkflowApprovalTask groupTask() {
        WorkflowApprovalTask t = new WorkflowApprovalTask();
        t.setId(100L);
        t.setInstanceId(200L);
        t.setTenantId(TENANT);
        t.setNodeId("g");
        t.setApproverGroupId(GROUP);   // role 留 NULL：分组任务
        t.setStatus("PENDING");
        return t;
    }

    private WorkflowApprovalTask roleTask(String role) {
        WorkflowApprovalTask t = new WorkflowApprovalTask();
        t.setId(101L);
        t.setInstanceId(201L);
        t.setTenantId(TENANT);
        t.setNodeId("g");
        t.setApproverRole(role);
        t.setStatus("PENDING");
        return t;
    }

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
        TenantContext.setSchema("tenant_1");
        taskMapper = mock(WorkflowApprovalTaskMapper.class);
        memberMapper = mock(ApproverGroupMemberMapper.class);
        instanceService = mock(WorkflowInstanceService.class);
        svc = new WorkflowApprovalService(taskMapper, mock(WorkflowInstanceMapper.class),
                mock(WorkflowDefinitionMapper.class), mock(ApplicationEventPublisher.class), memberMapper);
        // setter 注入（@Lazy @Autowired），与 WorkflowApprovalServiceTest 同款装配方式
        svc.setInstanceService(instanceService);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
    }

    private void givenTask(WorkflowApprovalTask t) {
        when(taskMapper.selectById(t.getId())).thenReturn(t);
        when(taskMapper.update(any(), any())).thenReturn(1);
        // resume 必须 stub：真实 resumeAndPublish 会对返回值调 r.interrupted()，
        // mock 默认返回 null 会 NPE → 被 catch → 回滚 PENDING 并抛 ResumeFailedException，
        // 「成员放行」用例就会以 ResumeFailed 而非放行告终（假红）。
        when(instanceService.resume(eq(t.getInstanceId()), any()))
                .thenReturn(WorkflowResult.completed(t.getInstanceId(), "ok"));
    }

    @Test
    void groupMemberWithUserRole_canApprove() {
        // G2 的核心：组内普通 user 能批。角色分支下这是不可能的（role 不匹配且非 ADMIN）
        authAs("user", CURRENT_USER);
        givenTask(groupTask());
        when(memberMapper.countMembership(GROUP, CURRENT_USER)).thenReturn(1L);

        assertDoesNotThrow(() -> svc.approve(100L, true));
        verify(memberMapper).countMembership(GROUP, CURRENT_USER);
    }

    @Test
    void groupMemberWithAdminRole_alsoApprovedThroughGroupBranch() {
        // 分组分支不看 role：admin 也要靠成员关系，与角色分支的 ADMIN 放行语义刻意不同
        authAs("admin", CURRENT_USER);
        givenTask(groupTask());
        when(memberMapper.countMembership(GROUP, CURRENT_USER)).thenReturn(1L);

        assertDoesNotThrow(() -> svc.approve(100L, true));
    }

    @Test
    void groupNonMemberWithAdminRole_rejected403NoSuperuserFallback() {
        // spec §4.2：分组分支无超管兜底 —— admin 但非成员同样 403，
        // 与角色分支的 ADMIN 放行语义刻意不同，必须留直接证据
        authAs("admin", CURRENT_USER);
        givenTask(groupTask());
        when(memberMapper.countMembership(GROUP, CURRENT_USER)).thenReturn(0L);

        assertThrows(WorkflowApprovalService.ForbiddenException.class, () -> svc.approve(100L, true));
        verify(taskMapper, never()).update(any(), any());
    }

    @Test
    void nonMember_rejected403AndNeverFallsBackToRoleBranch() {
        // G6：成员关系不成立 → 403，且绝不回落 role 分支
        // （若回落，role 分支的「need 为空则不比对」会让任何 USER 批掉这单 —— 正是 P2 的 fail-open）
        authAs("user", CURRENT_USER);
        givenTask(groupTask());
        when(memberMapper.countMembership(GROUP, CURRENT_USER)).thenReturn(0L);

        assertThrows(WorkflowApprovalService.ForbiddenException.class, () -> svc.approve(100L, true));
        verify(taskMapper, never()).update(any(), any());
    }

    @Test
    void missingUserId_rejected403() {
        // §4.1-6：分组分支依赖 user id，必须独立校验，不能靠 role 前置校验兜
        authWithoutUserId();
        givenTask(groupTask());

        assertThrows(WorkflowApprovalService.ForbiddenException.class, () -> svc.approve(100L, true));
        verify(memberMapper, never()).countMembership(anyLong(), anyLong());
    }

    @Test
    void rejectEntry_usesSameGate() {
        authAs("user", CURRENT_USER);
        givenTask(groupTask());
        when(memberMapper.countMembership(GROUP, CURRENT_USER)).thenReturn(0L);

        assertThrows(WorkflowApprovalService.ForbiddenException.class,
                () -> svc.reject(100L, "不同意"));
    }

    @Test
    void nullGroupIdTask_stillGoesThroughRoleBranchUnchanged() {
        // G5：存量任务与内置图行为逐字不变 —— 分组 mapper 一次都不该被调用
        authAs("user", CURRENT_USER);
        givenTask(roleTask("manager"));

        // role=user、need=manager、非 ADMIN → 原 role 分支的 403，行为与改造前完全一致
        assertThrows(WorkflowApprovalService.ForbiddenException.class, () -> svc.approve(101L, true));
        verifyNoInteractions(memberMapper);
    }

    @Test
    void membershipSql_isScopedToCurrentTenantAndJoinsTenantRel() throws Exception {
        // 锁死 §4.1-3 纵深防御与 §8 P7 幽灵成员：这两条口径一旦丢失，测试无法从行为上发现
        String sql = Arrays.stream(ApproverGroupMemberMapper.class
                        .getMethod("countMembership", Long.class, Long.class)
                        .getAnnotation(Select.class).value())
                .collect(Collectors.joining(" "));
        assertTrue(sql.contains("current_tenant_id()"),
                "成员查询缺 tenant_id = current_tenant_id()：不同租户天然存在同 id 分组，会跨租户命中");
        assertTrue(sql.contains("public.sys_user_tenant_rel"),
                "成员查询未联查 sys_user_tenant_rel：被移出租户的用户会退化成幽灵成员");
        assertFalse(sql.contains("public.approver_group"),
                "分组表必须走当前租户 schema（不带 schema 前缀），禁止直查 public");
    }

    @Test
    void listPending_delegatesMemberFilterWithCurrentUserId() {
        authAs("user", CURRENT_USER);
        when(memberMapper.selectPendingVisibleTo(eq(TENANT), isNull(), isNull(), eq(CURRENT_USER)))
                .thenReturn(List.of());

        svc.listPending(null);

        verify(memberMapper).selectPendingVisibleTo(TENANT, null, null, CURRENT_USER);
    }

    @Test
    void listPending_withoutUserId_failsClosed() {
        // 没有 user id 就无法判定成员关系：返回空列表会掩盖问题，放行全量会泄露分组任务
        authWithoutUserId();   // 有角色但无 user id

        assertThrows(WorkflowApprovalService.ForbiddenException.class, () -> svc.listPending(null));
    }

    @Test
    void pendingVisibilitySql_keepsRoleTasksAndUsesExistsForMemberFilter() throws Exception {
        String sql = Arrays.stream(ApproverGroupMemberMapper.class
                        .getMethod("selectPendingVisibleTo", Long.class, String.class, Long.class, Long.class)
                        .getAnnotation(Select.class).value())
                .collect(Collectors.joining(" "));
        // 角色任务必须无条件可见，否则改造会把存量待办整片清空
        assertTrue(sql.contains("t.approver_group_id IS NULL OR EXISTS"),
                "角色待办必须无条件可见，分组待办才走成员 EXISTS 过滤");
        assertTrue(sql.contains("m.user_id = #{currentUserId}"),
                "成员过滤必须绑定当前用户 id");
        assertFalse(sql.contains("JOIN approver_group_member"),
                "必须用 EXISTS 而非 JOIN：JOIN 会把唯一索引变成隐式前提，索引改动会静默产生重复行");
        // 可见性必须与门禁同口径（§8 P7）：否则被移出租户的用户仍能在待办列表看到分组任务及 payload，点审批才被门禁 403
        assertTrue(sql.contains("public.sys_user_tenant_rel"),
                "待办可见性未联查 sys_user_tenant_rel：幽灵成员能看到分组任务，与审批门禁 403 口径不一致");
        assertTrue(sql.contains("r.tenant_id = m.tenant_id"),
                "归属联查必须按成员行所属租户匹配，否则任意租户的 rel 行即可放行");
    }
}