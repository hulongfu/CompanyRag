package com.company.rag.workflow.service;

import com.company.rag.tenant.context.TenantContext;
import com.company.rag.workflow.domain.model.WorkflowApprovalTask;
import com.company.rag.workflow.domain.model.WorkflowInstance;
import com.company.rag.workflow.domain.repository.WorkflowApprovalTaskMapper;
import com.company.rag.workflow.domain.repository.WorkflowInstanceMapper;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import com.company.rag.workflow.engine.TenantAwarePostgresSaver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * §38 第 11 条：{@code start} 的幂等键语义。
 *
 * <p>缺陷链路：start 的 HTTP 出口 500 时实例已落库，调用方按失败重试 → 每次重试都新建一条
 * RUNNING 实例并重复创建审批单。幂等键命中必须<b>返回现状而不重跑图</b>——所以本类的核心
 * 断言不是返回值，而是 {@code verify(never())}：不 insert、不编译图。</p>
 */
class WorkflowStartIdempotencyTest {

    private WorkflowGraphRegistry registry;
    private WorkflowInstanceMapper instanceMapper;
    private WorkflowApprovalTaskMapper taskMapper;
    private WorkflowInstanceService service;

    @BeforeEach
    void setUp() {
        registry = mock(WorkflowGraphRegistry.class);
        instanceMapper = mock(WorkflowInstanceMapper.class);
        taskMapper = mock(WorkflowApprovalTaskMapper.class);
        service = new WorkflowInstanceService(registry, instanceMapper, taskMapper,
                mock(WorkflowApprovalService.class));
        TenantContext.setTenantId(7L);
        TenantContext.setSchema("tenant_7");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    /** 键命中 INTERRUPTED 实例：直接回现状 + 在途 PENDING 审批单 id，绝不重跑图。 */
    @Test
    void existingKey_returnsInflightInstanceWithoutRerun() {
        when(instanceMapper.selectByIdempotencyKey("k-1")).thenReturn(instance(42L, "INTERRUPTED"));
        when(taskMapper.selectList(any())).thenReturn(List.of(task(7L)));

        WorkflowResult r = service.start("demo", Map.of(), "k-1");

        assertThat(r.interrupted()).isTrue();
        assertThat(r.instanceId()).isEqualTo(42L);
        assertThat(r.taskId()).isEqualTo(7L);
        verify(instanceMapper, never()).insert(any(WorkflowInstance.class));
        verify(registry, never()).getOrCompile(anyString());
    }

    /** 并发同键：insert 撞唯一索引后回查命中，按幂等成功处理，不向上抛。 */
    @Test
    void concurrentDuplicateKey_fallsBackToReplay() {
        when(instanceMapper.selectByIdempotencyKey("k-2"))
                .thenReturn(null)
                .thenReturn(instance(43L, "COMPLETED"));
        when(instanceMapper.nextInstanceId()).thenReturn(99L);
        org.mockito.Mockito.doThrow(new DuplicateKeyException("duplicate key value"))
                .when(instanceMapper).insert(any(WorkflowInstance.class));

        WorkflowResult r = service.start("demo", Map.of(), "k-2");

        assertThat(r.interrupted()).isFalse();
        assertThat(r.instanceId()).isEqualTo(43L);
        verify(registry, never()).getOrCompile(anyString());
    }

    /** 未携带幂等键（含空白串）：不得查询幂等索引，保持「每次一条新实例」原语义。 */
    @Test
    void blankKey_skipsIdempotencyLookupEntirely() {
        // nextInstanceId 返回 null 让流程在 insert 前中断即可验证「未查幂等索引」
        when(instanceMapper.nextInstanceId()).thenReturn(null);

        try {
            service.start("demo", Map.of(), "   ");
        } catch (Exception ignored) {
            // 后续路径依赖未 mock 的 registry，与本断言无关
        }

        verify(instanceMapper, never()).selectByIdempotencyKey(any());
    }

    private static WorkflowInstance instance(Long id, String status) {
        WorkflowInstance inst = new WorkflowInstance();
        inst.setId(id);
        inst.setStatus(status);
        inst.setCurrentNode("gate_1");
        return inst;
    }

    private static WorkflowApprovalTask task(Long id) {
        WorkflowApprovalTask t = new WorkflowApprovalTask();
        t.setId(id);
        return t;
    }
}
