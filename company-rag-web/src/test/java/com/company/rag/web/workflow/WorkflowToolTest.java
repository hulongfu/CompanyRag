package com.company.rag.web.workflow;

import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.engine.WorkflowKeys;
import com.company.rag.workflow.service.WorkflowInstanceService;
import com.company.rag.workflow.service.WorkflowResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link WorkflowTool} 契约：把租户工作流伪装成 AgentTool 暴露给 LLM。
 *
 * <p>关注三件事：工具名/参数 schema 全部来自定义（LLM 选择依据）；入参整体挂 input 键
 * （DSL 侧统一 {{input.xxx}}）；执行路径任何异常/中断都转成可读文本回给 LLM，
 * 绝不把异常抛穿 ReactAgent 的工具调用循环。</p>
 */
class WorkflowToolTest {

    private WorkflowInstanceService instanceService;
    private WorkflowTool tool;

    private static WorkflowDefinition def(String graphId, String name, String desc, String inputSchema) {
        WorkflowDefinition d = new WorkflowDefinition();
        d.setGraphId(graphId);
        d.setName(name);
        d.setDescription(desc);
        d.setInputSchema(inputSchema);
        d.setStatus("ENABLED");
        return d;
    }

    @BeforeEach
    void setUp() {
        instanceService = mock(WorkflowInstanceService.class);
        tool = new WorkflowTool(
                def("wf-send", "发送周报邮件", "按主题和收件人编排发送周报邮件的流程",
                        "{\"type\":\"object\",\"properties\":{\"topic\":{\"type\":\"string\"}},\"required\":[\"topic\"]}"),
                instanceService);
    }

    @Test
    void nameIsGraphIdAndSchemaIsDefinitionInputSchema() throws Exception {
        assertThat(tool.getName()).isEqualTo("wf-send");
        new ObjectMapper().readTree(
                new ObjectMapper().writeValueAsString(tool.getParameterSchema()));
        assertThat(tool.getParameterSchema()).containsEntry("type", "object");
        assertThat(tool.getDescription()).contains("发送周报邮件");
    }

    @Test
    void requiresToolApprovalGate() {
        // 设计 §5.3：WorkflowTool 必须过工具审批门（拦「LLM 自主选流程」），与图内 interrupt 不冲突
        assertThat(tool.requiresApproval()).isTrue();
    }

    @Test
    void malformedInputSchemaFallsBackToEmptyObjectSchema() {
        WorkflowTool broken = new WorkflowTool(
                def("wf-x", "n", "d", "{not json"), instanceService);
        assertThat(broken.getParameterSchema()).containsEntry("type", "object");
        assertThat(broken.getParameterSchema()).containsKey("properties");
    }

    @Test
    void paramsMountedUnderInputKey() {
        when(instanceService.start(eq("wf-send"), any())).thenReturn(
                WorkflowResult.completed(1L, nodeOutputWith(Map.of(WorkflowKeys.FINAL_OUTPUT, "已发送"))));
        tool.execute(Map.of("topic", "报销"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(instanceService).start(eq("wf-send"), captor.capture());
        assertThat(captor.getValue()).containsEntry(WorkflowKeys.INPUT, Map.of("topic", "报销"));
    }

    @Test
    void completedReturnsFinalOutput() {
        when(instanceService.start(eq("wf-send"), any())).thenReturn(
                WorkflowResult.completed(7L, nodeOutputWith(Map.of(WorkflowKeys.FINAL_OUTPUT, "最终结果文本"))));
        assertThat(tool.execute(Map.of("topic", "t"))).isEqualTo("最终结果文本");
    }

    @Test
    void interruptedReturnsExplanationWithoutBlocking() {
        when(instanceService.start(eq("wf-send"), any()))
                .thenReturn(WorkflowResult.interrupted(7L, "gate_1", 99L));
        String out = tool.execute(Map.of("topic", "t"));
        assertThat(out).contains("已提交审批").contains("7");
    }

    @Test
    void missingFinalOutputReturnsReadableHint() {
        when(instanceService.start(eq("wf-send"), any())).thenReturn(
                WorkflowResult.completed(7L, nodeOutputWith(Map.of())));
        assertThat(tool.execute(Map.of("topic", "t"))).contains("未产出最终输出");
    }

    @Test
    void startFailureReturnsErrorTextNotException() {
        when(instanceService.start(any(), any())).thenThrow(new RuntimeException("db down"));
        assertThat(tool.execute(Map.of("topic", "t"))).contains("工作流执行失败");
    }

    private static NodeOutput nodeOutputWith(Map<String, Object> data) {
        // NodeOutput(String, OverAllState) 构造是 protected（跨包不可见），只能走 public 静态工厂
        return NodeOutput.of("end", "end", new OverAllState(new HashMap<>(data)), null);
    }
}
