package com.company.rag.workflow.controller;

import com.company.rag.workflow.service.WorkflowInstanceService;
import com.company.rag.workflow.service.WorkflowResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * runbook 6.1 第 11 条（§38）：{@code POST /api/workflow/{graphId}/start} 的 HTTP 出口契约。
 *
 * <p><b>缺陷本体</b>：{@link WorkflowResult} 的访问器是 {@code interrupted()} 这类非 JavaBean
 * 命名，Jackson 视其为零可序列化属性 → 消息转换期抛
 * {@code HttpMediaTypeNotAcceptableException}（standalone 下 406、完整上下文里 500）→ 调用方
 * 看到失败。而 {@code instanceService.start()} 在 controller 返回<b>之前</b>已把实例、checkpoint、
 * 审批单全部落库，状态码与副作用不一致，调用方按失败重试还会叠加重复实例。</p>
 *
 * <p>用 standaloneSetup 复现真实序列化路径：只有走完整 HttpMessageConverter 链，
 * 才能抓到「方法返回值看着正常、HTTP 出口失败」这一类缺陷（直接调方法永远发现不了）。</p>
 */
class WorkflowControllerStartHttpTest {

    private WorkflowInstanceService instanceService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        instanceService = mock(WorkflowInstanceService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new WorkflowController(instanceService)).build();
    }

    @Test
    void interruptedStart_returns200WithBusinessFields() throws Exception {
        when(instanceService.start(eq("demo-approval"), any(), isNull()))
                .thenReturn(WorkflowResult.interrupted(42L, "gate_1", 7L));

        mockMvc.perform(post("/api/workflow/demo-approval/start")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.interrupted").value(true))
                .andExpect(jsonPath("$.data.instanceId").value(42))
                .andExpect(jsonPath("$.data.taskId").value(7));
    }

    @Test
    void completedStart_returns200WithStringifiedOutput() throws Exception {
        when(instanceService.start(eq("demo"), any(), isNull()))
                .thenReturn(WorkflowResult.completed(9L, "final-text"));

        mockMvc.perform(post("/api/workflow/demo/start")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.interrupted").value(false))
                .andExpect(jsonPath("$.data.instanceId").value(9))
                .andExpect(jsonPath("$.data.output").value("final-text"));
    }

    /** 幂等键必须从 X-Idempotency-Key 头透传到服务层，否则重试防护整体失效。 */
    @Test
    void idempotencyHeader_isPassedThroughToService() throws Exception {
        when(instanceService.start(eq("demo"), any(), eq("key-abc")))
                .thenReturn(WorkflowResult.completed(9L, "x"));

        mockMvc.perform(post("/api/workflow/demo/start")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Idempotency-Key", "key-abc")
                        .content("{}"))
                .andExpect(status().isOk());

        verify(instanceService).start(eq("demo"), any(Map.class), eq("key-abc"));
    }
}
