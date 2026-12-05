package com.company.rag.web.service;

import com.company.rag.common.exception.BizException;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.mapper.UserMapper;
import com.company.rag.tenant.mapper.UserTenantRelMapper;
import com.company.rag.tenant.model.User;
import com.company.rag.workflow.domain.model.ApproverGroup;
import com.company.rag.workflow.domain.model.ApproverGroupMember;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.domain.repository.ApproverGroupMapper;
import com.company.rag.workflow.domain.repository.ApproverGroupMemberMapper;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 审批分组服务单测（spec §7 第二行）。重点不是 CRUD 走通，而是三条安全边界：
 * 他租户用户不得入组（P4）、PENDING 引用不得删组（P6）、清空成员被拒（P6 派生）。
 */
class ApproverGroupServiceTest {

    private static final Long TENANT = 1L;
    private static final Long GROUP_ID = 7L;

    private ApproverGroupMapper groupMapper;
    private ApproverGroupMemberMapper memberMapper;
    private WorkflowDefinitionMapper definitionMapper;
    private WorkflowApprovalTaskMapper taskMapper;
    private UserMapper userMapper;
    private UserTenantRelMapper relMapper;
    private ApproverGroupService service;

    private static ApproverGroup group() {
        ApproverGroup g = new ApproverGroup();
        g.setId(GROUP_ID);
        g.setTenantId(TENANT);
        g.setName("财务组");
        return g;
    }

    private static User user(Long id, String role) {
        User u = new User();
        u.setId(id);
        u.setUsername("u" + id);
        u.setRole(role);
        u.setStatus(1);
        return u;
    }

    @BeforeEach
    void setUp() {
        groupMapper = mock(ApproverGroupMapper.class);
        memberMapper = mock(ApproverGroupMemberMapper.class);
        definitionMapper = mock(WorkflowDefinitionMapper.class);
        taskMapper = mock(WorkflowApprovalTaskMapper.class);
        userMapper = mock(UserMapper.class);
        relMapper = mock(UserTenantRelMapper.class);
        service = new ApproverGroupService(groupMapper, memberMapper, definitionMapper,
                taskMapper, userMapper, relMapper, new ObjectMapper());
        TenantContext.setTenantId(TENANT);
        TenantContext.setSchema("tenant_1");
        when(groupMapper.selectById(GROUP_ID)).thenReturn(group());
        when(relMapper.findUserIdsByTenantId(TENANT)).thenReturn(List.of(10L, 11L));
        when(userMapper.selectById(10L)).thenReturn(user(10L, "user"));
        when(userMapper.selectById(11L)).thenReturn(user(11L, "admin"));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------- 正常 ----------

    @Test
    void create_persistsTrimmedNameWithCurrentTenant() {
        when(groupMapper.selectByName("财务组")).thenReturn(null);

        ApproverGroup saved = service.create("  财务组  ");

        assertThat(saved.getName()).isEqualTo("财务组");
        assertThat(saved.getTenantId()).isEqualTo(TENANT);
        verify(groupMapper).insert(any(ApproverGroup.class));
    }

    @Test
    void rename_isAllowedWhileReferencedBecauseIdStaysStable() {
        when(groupMapper.selectByName("财务一组")).thenReturn(null);

        assertThat(service.rename(GROUP_ID, "财务一组").getName()).isEqualTo("财务一组");
    }

    @Test
    void setMembers_replacesAllRowsForGroup() {
        service.setMembers(GROUP_ID, List.of(10L, 11L));

        verify(memberMapper).deleteByGroupId(GROUP_ID);
        verify(memberMapper, times(2)).insert(any(ApproverGroupMember.class));
    }

    @Test
    void delete_withOnlyDefinitionReferences_returnsListAndDeletes() {
        // A 类可恢复：建新组、改定义指向新 id 即可，故不能硬拦
        WorkflowDefinition def = new WorkflowDefinition();
        def.setGraphId("wf-expense");
        def.setName("报销流程");
        def.setSpecJson("{\"nodes\":[{\"id\":\"g\",\"type\":\"interrupt\",\"config\":{\"approverGroup\":7}}],"
                + "\"edges\":[]}");
        when(definitionMapper.selectAllForTenant()).thenReturn(List.of(def));

        ApproverGroupService.DeleteOutcome outcome = service.delete(GROUP_ID);

        assertThat(outcome.deleted()).isTrue();
        assertThat(outcome.referencingDefinitions()).containsExactly("graphId=wf-expense/name=报销流程");
        verify(memberMapper).deleteByGroupId(GROUP_ID);
        verify(groupMapper).deleteById(GROUP_ID);
    }

    @Test
    void delete_withNoReferencesAtAll_deletesSilently() {
        when(definitionMapper.selectAllForTenant()).thenReturn(List.of());

        assertThat(service.delete(GROUP_ID).referencingDefinitions()).isEmpty();
    }

    // ---------- 边界 ----------

    @Test
    void create_duplicateName_rejected409() {
        when(groupMapper.selectByName("财务组")).thenReturn(group());

        assertThatThrownBy(() -> service.create("财务组"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已存在");
        verify(groupMapper, never()).insert(any(ApproverGroup.class));
    }

    @Test
    void create_blankName_rejected() {
        assertThatThrownBy(() -> service.create("   "))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不能为空");
    }

    @Test
    void setMembers_emptyList_rejected409AndKeepsExistingMembers() {
        // §5 B 类派生规则：清空成员 = 制造无人可批的死单
        assertThatThrownBy(() -> service.setMembers(GROUP_ID, List.of()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("至少需保留 1 名成员");
        verify(memberMapper, never()).deleteByGroupId(anyLong());
    }

    @Test
    void setMembers_nullList_rejected409() {
        assertThatThrownBy(() -> service.setMembers(GROUP_ID, null))
                .isInstanceOf(BizException.class);
    }

    // ---------- 异常 ----------

    @Test
    void delete_withPendingTaskReferences_hardBlocked409AndNothingDeleted() {
        when(taskMapper.selectPendingGroupBlockingTasks(GROUP_ID))
                .thenReturn(List.of(Map.of("task_id", 500L, "instance_id", 600L)));

        assertThatThrownBy(() -> service.delete(GROUP_ID))
                .isInstanceOfSatisfying(BizException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getMessage()).contains("500").contains("600");
                });

        verify(groupMapper, never()).deleteById(anyLong());
        verify(memberMapper, never()).deleteByGroupId(anyLong());
    }

    @Test
    void setMembers_userFromAnotherTenant_rejected403() {
        // P4：跨 schema 外键挡不住，必须服务层校验 sys_user_tenant_rel
        assertThatThrownBy(() -> service.setMembers(GROUP_ID, List.of(99L)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不属于当前租户");
        verify(memberMapper, never()).insert(any(ApproverGroupMember.class));
    }

    @Test
    void setMembers_viewer_rejected400() {
        // P3：viewer 连审批接口都进不去，入组无效
        when(relMapper.findUserIdsByTenantId(TENANT)).thenReturn(List.of(10L, 12L));
        when(userMapper.selectById(12L)).thenReturn(user(12L, "viewer"));

        assertThatThrownBy(() -> service.setMembers(GROUP_ID, List.of(12L)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("viewer");
    }

    @Test
    void missingTenantContext_rejected() {
        TenantContext.clear();
        assertThatThrownBy(() -> service.list())
                .isInstanceOf(BizException.class)
                .hasMessageContaining("X-Tenant-Id");
    }

    @Test
    void crossTenantGroupLookup_returns404NotLeak() {
        when(groupMapper.selectById(8L)).thenReturn(null);   // RLS 下他租户分组即查不到
        assertThatThrownBy(() -> service.members(8L))
                .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.getCode()).isEqualTo(404));
    }

    @Test
    void unparsableSpecJson_isConservativelyCountedAsReferencing() {
        // 无法判定 ≠ 没引用：静默跳过会让删组把可能仍被引用的定义放过去
        WorkflowDefinition dirty = new WorkflowDefinition();
        dirty.setGraphId("wf-dirty");
        dirty.setName("脏定义");
        dirty.setSpecJson("{not-json");
        when(definitionMapper.selectAllForTenant()).thenReturn(List.of(dirty));

        assertThat(service.referencingDefinitions(GROUP_ID))
                .anySatisfy(item -> assertThat(item).contains("wf-dirty").contains("解析异常"));
    }

    @Test
    void candidateUsers_excludesViewer() {
        when(userMapper.findByTenantId(TENANT, null))
                .thenReturn(List.of(user(10L, "user"), user(12L, "viewer")));

        assertThat(service.candidateUsers())
                .extracting(m -> m.get("userId"))
                .containsExactly(10L);
    }
}