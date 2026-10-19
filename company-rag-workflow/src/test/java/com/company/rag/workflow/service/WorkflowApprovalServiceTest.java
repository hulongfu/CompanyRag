package com.company.rag.workflow.service;

import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

class WorkflowApprovalServiceTest {

    private WorkflowApprovalService newService(WorkflowApprovalTaskMapper mapper, WorkflowInstanceService instance) {
        WorkflowApprovalService svc = new WorkflowApprovalService(mapper);
        ReflectionTestUtils.setField(svc, "instanceService", instance);
        return svc;
    }

    private WorkflowApprovalTask pendingTask(Long id, Long instanceId) {
        WorkflowApprovalTask t = new WorkflowApprovalTask();
        t.setId(id);
        t.setInstanceId(instanceId);
        t.setStatus("PENDING");
        return t;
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

    /** reject 复用两段式：decision=false，路径与 approve 一致 */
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
}
