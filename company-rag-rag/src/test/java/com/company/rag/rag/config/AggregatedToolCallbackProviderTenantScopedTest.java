package com.company.rag.rag.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.company.rag.agent.approve.AgentApprovalResumeService;
import com.company.rag.agent.approve.AgentApprovalToolRegistry;
import com.company.rag.agent.approve.ToolApprovalRequest;
import com.company.rag.agent.approve.ToolApprovalService;
import com.company.rag.agent.approve.ToolCallIdInjectingInterceptor;
import com.company.rag.agent.tool.AgentTool;
import com.company.rag.agent.tool.AgentToolRegistry;
import com.company.rag.agent.tool.TenantToolSource;
import com.company.rag.common.model.AuditLogContext;
import com.company.rag.common.model.AuditLogContexts;
import com.company.rag.common.service.AuditLogService;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback.FeedbackResult;
import com.company.rag.mcp.client.McpClientRegistry;
import com.company.rag.tenant.context.TenantContext;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;

/**
 * 工具回调按租户分层的契约测试。
 *
 * <p>两条红线：
 * ① 共享回调（{@code getToolCallbacks()}）绝不能混入 TenantToolSource 的租户专属工具，
 *    否则所有租户的 Agent 都能看到别人的自建工作流（跨租户泄漏）；
 * ② LLM function-calling 路径（{@code toCallback}）必须与显式执行路径同样落审计，
 *    且审计投递失败不得影响工具结果，审批拦截则不留「已执行」假痕。
 */
class AggregatedToolCallbackProviderTenantScopedTest {

    private AgentToolRegistry registry;
    private ToolApprovalService approvalService;
    private AgentApprovalToolRegistry approvalToolRegistry;
    private TenantToolSource tenantSource;
    private AuditLogService auditLogService;
    private io.micrometer.core.instrument.simple.SimpleMeterRegistry meterRegistry;
    private com.company.rag.agent.approve.ToolApprovalMetrics metrics;
    private AggregatedToolCallbackProvider provider;

    private AgentTool sharedTool;
    private AgentTool tenantToolA;
    private AgentTool tenantToolB;

    private static AgentTool tool(String name) {
        return new AgentTool() {
            @Override
            public String getName() {
                return name;
            }

            @Override
            public String getDescription() {
                return name + " 的描述";
            }

            @Override
            public Map<String, Object> getParameterSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }

            @Override
            public String execute(Map<String, Object> params) {
                return name + "-result";
            }
        };
    }

    @BeforeEach
    void setUp() {
        registry = mock(AgentToolRegistry.class);
        // 共享注册表里只有一个共享工具：TenantToolSource 的工具不在 registry 中
        sharedTool = tool("sharedTool");
        when(registry.listTools()).thenReturn(List.of(
                Map.of("name", "sharedTool", "description", "共享工具")));
        when(registry.getTool("sharedTool")).thenReturn(sharedTool);

        approvalService = mock(ToolApprovalService.class);
        when(approvalService.needsApproval(anyString(), any())).thenReturn(false);

        tenantSource = mock(TenantToolSource.class);
        when(tenantSource.toolsForCurrentTenant()).thenReturn(List.of());

        auditLogService = mock(AuditLogService.class);

        approvalToolRegistry = mock(AgentApprovalToolRegistry.class);
        when(approvalToolRegistry.approvalToolNames()).thenReturn(Set.of());

        meterRegistry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        metrics = new com.company.rag.agent.approve.ToolApprovalMetrics(meterRegistry);
        provider = new AggregatedToolCallbackProvider(registry, mock(McpClientRegistry.class),
                approvalService, approvalToolRegistry, List.of(tenantSource), auditLogService, metrics);

        tenantToolA = mock(AgentTool.class);
        when(tenantToolA.getName()).thenReturn("wf_alpha");
        when(tenantToolA.getDescription()).thenReturn("租户 A 工作流");
        when(tenantToolA.getParameterSchema()).thenReturn(Map.of("type", "object", "properties", Map.of()));

        tenantToolB = mock(AgentTool.class);
        when(tenantToolB.getName()).thenReturn("wf_beta");
        when(tenantToolB.getDescription()).thenReturn("租户 B 工作流");
        when(tenantToolB.getParameterSchema()).thenReturn(Map.of("type", "object", "properties", Map.of()));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private List<String> sharedNames() {
        return Arrays.stream(provider.getToolCallbacks())
                .map(cb -> cb.getToolDefinition().name())
                .toList();
    }

    @Test
    void sharedCallbacksExcludeTenantSourceTools() {
        when(tenantSource.toolsForCurrentTenant()).thenReturn(List.of(tenantToolA));

        assertThat(sharedNames()).containsExactly("sharedTool");
        // 共享路径连查都不查租户工具源：泄漏面为零的最强保证
        verify(tenantSource, never()).toolsForCurrentTenant();
    }

    @Test
    void tenantCallbacksMapTenantSourceTools() {
        when(tenantSource.toolsForCurrentTenant()).thenReturn(List.of(tenantToolA, tenantToolB));

        List<ToolCallback> tenantCallbacks = provider.tenantCallbacksForCurrentTenant();

        assertThat(tenantCallbacks).hasSize(2);
        assertThat(tenantCallbacks).extracting(cb -> cb.getToolDefinition().name())
                .containsExactly("wf_alpha", "wf_beta");
    }

    @Test
    void toCallbackExecutesToolAndRecordsAudit() {
        TenantContext.setTenantId(42L);
        TenantContext.setUserId(7L);
        when(tenantToolA.execute(any())).thenReturn("workflow-done");

        String result = provider.toCallback(tenantToolA).call("{}");

        assertThat(result).isEqualTo("workflow-done");
        verify(tenantToolA).execute(any());
        ArgumentCaptor<AuditLogContext> captor = ArgumentCaptor.forClass(AuditLogContext.class);
        verify(auditLogService).recordAsync(captor.capture());
        AuditLogContext ctx = captor.getValue();
        assertThat(ctx.getActionType()).isEqualTo(AuditLogContexts.TOOL_CALL_ACTION);
        assertThat(ctx.getTargetId()).isEqualTo("wf_alpha");
        assertThat(ctx.getTenantId()).isEqualTo("42");
        assertThat(ctx.getUserId()).isEqualTo(7L);
        assertThat(ctx.getDetail()).contains("llm-function-calling");
    }

    @Test
    void approvalInterceptSkipsAuditAndExecution() {
        when(approvalService.needsApproval(anyString(), any())).thenReturn(true);
        when(approvalService.createRequest(anyString(), any())).thenReturn(new ToolApprovalRequest());
        when(approvalService.await(any(), anyString()))
                .thenReturn(ToolApprovalService.ApprovalVerdict.deny("审批人拒绝"));

        String result = provider.toCallback(tenantToolA).call("{}");

        assertThat(result).contains("拦截");
        // 被拦截即未执行：既不调工具，也不留「工具真实执行」的审计痕迹
        verify(tenantToolA, never()).execute(any());
        verify(auditLogService, never()).recordAsync(any());
    }

    @Test
    void approvalRegisteredForHitl_failsClosedWithoutBlocking() {
        // 工具已在 HITL 挂起集合内却仍走到工具执行 → 挂起未生效，必须 fail-closed：
        // 不执行工具、也不进入同步等待（图内没有等待线程，await 只会白占线程直到超时）
        when(approvalService.needsApproval(anyString(), any())).thenReturn(true);
        when(approvalToolRegistry.approvalToolNames()).thenReturn(Set.of("wf_alpha"));

        String result = provider.toCallback(tenantToolA).call("{}");

        assertThat(result).contains("拦截");
        verify(tenantToolA, never()).execute(any());
        verify(auditLogService, never()).recordAsync(any());
        verify(approvalService, never()).createRequest(anyString(), any());
        verify(approvalService, never()).await(any(), anyString());
    }

    @Test
    void hitlApprovedFeedbackInToolContextLetsApprovedResumeExecute() {
        // 续跑轮：框架带着 HUMAN_FEEDBACK 批准反馈真正执行已批准的 tool_call。
        // ToolContext 由 RunnableConfig.metadata 复制而来，兜底门必须认这份反馈，
        // 否则合法续跑会被 fail-closed 拦掉，模型拿拦截文案后重复发起同一调用、二次挂起（真机走查 D-3）。
        when(approvalService.needsApproval(anyString(), any())).thenReturn(true);
        when(approvalToolRegistry.approvalToolNames()).thenReturn(Set.of("wf_alpha"));
        when(tenantToolA.execute(any())).thenReturn("workflow-done");

        String result = provider.toCallback(tenantToolA).call("{}",
                hitlFeedbackToolContext("wf_alpha", FeedbackResult.APPROVED));

        assertThat(result).isEqualTo("workflow-done");
        verify(tenantToolA).execute(any());
        // 放行依据是反馈本身，不得退化为同步等待或重复落单
        verify(approvalService, never()).await(any(), anyString());
        verify(approvalService, never()).createRequest(anyString(), any());
    }

    @Test
    void hitlFeedbackWithoutApprovalStillFailsClosed() {
        // 带着「拒绝」反馈走到工具执行同样必须拦截（正常情况下框架不会为被拒调用执行工具，
        // 此断言防的是反馈缺失/未批准状态被误当成放行依据）
        when(approvalService.needsApproval(anyString(), any())).thenReturn(true);
        when(approvalToolRegistry.approvalToolNames()).thenReturn(Set.of("wf_alpha"));

        String result = provider.toCallback(tenantToolA).call("{}",
                hitlFeedbackToolContext("wf_alpha", FeedbackResult.REJECTED));

        assertThat(result).contains("拦截");
        verify(tenantToolA, never()).execute(any());
        verify(auditLogService, never()).recordAsync(any());
    }

    @Test
    void hitlApprovedFeedbackWithMatchingToolCallIdLetsResumeExecute() {        // 拦截器已注入本次 toolCallId：id 与批准反馈一致才放行
        when(approvalService.needsApproval(anyString(), any())).thenReturn(true);
        when(approvalToolRegistry.approvalToolNames()).thenReturn(Set.of("wf_alpha"));
        when(tenantToolA.execute(any())).thenReturn("workflow-done");

        String result = provider.toCallback(tenantToolA).call("{}",
                hitlFeedbackToolContext("wf_alpha", FeedbackResult.APPROVED, "call-1"));

        assertThat(result).isEqualTo("workflow-done");
        verify(tenantToolA).execute(any());
    }

    @Test
    void hitlApprovedFeedbackForAnotherToolCallIdIsRejected() {
        // 重放绕过防线：同 thread 内后续出现的同名工具调用（toolCallId 不同）
        // 绝不能复用上一轮那张单的批准结果，否则一次批准等于永久放行该工具
        when(approvalService.needsApproval(anyString(), any())).thenReturn(true);
        when(approvalToolRegistry.approvalToolNames()).thenReturn(Set.of("wf_alpha"));

        String result = provider.toCallback(tenantToolA).call("{}",
                hitlFeedbackToolContext("wf_alpha", FeedbackResult.APPROVED, "call-2"));

        assertThat(result).contains("拦截");
        verify(tenantToolA, never()).execute(any());
        verify(auditLogService, never()).recordAsync(any());
    }

    // ---- L-7：退化分支的 counter 断言（agent.approval.toolcall.id.missing） ----

    private double toolCallIdMissingCount() {
        return meterRegistry.get("agent.approval.toolcall.id.missing").counter().count();
    }

    @Test
    void missingToolCallId_degradationIncrementsCounter() {
        // 正常场景：id 缺失、按工具名匹配放行 —— 每一次退化都必须计入 counter，
        // 否则灰度期只能靠人盯 warn 日志（§30 L-7 警告 1 的整改点）
        when(approvalService.needsApproval(anyString(), any())).thenReturn(true);
        when(approvalToolRegistry.approvalToolNames()).thenReturn(Set.of("wf_alpha"));
        when(tenantToolA.execute(any())).thenReturn("workflow-done");

        String result = provider.toCallback(tenantToolA).call("{}",
                hitlFeedbackToolContext("wf_alpha", FeedbackResult.APPROVED));

        assertThat(result).isEqualTo("workflow-done");
        assertThat(toolCallIdMissingCount()).isEqualTo(1.0);

        // 再退化一次应累计（counter 语义，不是布尔开关）
        provider.toCallback(tenantToolA).call("{}",
                hitlFeedbackToolContext("wf_alpha", FeedbackResult.APPROVED));
        assertThat(toolCallIdMissingCount()).isEqualTo(2.0);
    }

    @Test
    void missingToolCallId_degradationDenyPathAlsoIncrementsCounter() {
        // 边界场景：退化匹配的是「名字相同但结果未批准」的反馈 → 走 fail-closed 拦截。
        // 退化本身已发生（id 缺失、按名字匹配），无论放行还是拦截都必须计数，
        // 否则精度降级事件只在放行时才可见。
        when(approvalService.needsApproval(anyString(), any())).thenReturn(true);
        when(approvalToolRegistry.approvalToolNames()).thenReturn(Set.of("wf_alpha"));

        String result = provider.toCallback(tenantToolA).call("{}",
                hitlFeedbackToolContext("wf_alpha", FeedbackResult.REJECTED));

        assertThat(result).contains("拦截");
        assertThat(toolCallIdMissingCount()).isEqualTo(1.0);
    }

    @Test
    void presentToolCallId_doesNotIncrementCounter() {
        // 异常防线：id 齐备的精确比对路径（生产预期形态）绝不能碰 counter，
        // 否则曲线失去「拦截器装配或上游框架行为变了」的判别力
        when(approvalService.needsApproval(anyString(), any())).thenReturn(true);
        when(approvalToolRegistry.approvalToolNames()).thenReturn(Set.of("wf_alpha"));
        when(tenantToolA.execute(any())).thenReturn("workflow-done");

        assertThat(provider.toCallback(tenantToolA).call("{}",
                hitlFeedbackToolContext("wf_alpha", FeedbackResult.APPROVED, "call-1")))
                .isEqualTo("workflow-done");
        // id 存在但与反馈不一致的拒绝路径同样不计数
        assertThat(provider.toCallback(tenantToolA).call("{}",
                hitlFeedbackToolContext("wf_alpha", FeedbackResult.APPROVED, "call-2")))
                .contains("拦截");
        // 注意：counter 在 ToolApprovalMetrics 构造期即预注册（保证 rate/increase 不拿空向量），
        // 故断言「计数为 0」而不是「序列不存在」
        assertThat(toolCallIdMissingCount()).isZero();
    }

    /**
     * 构造续跑轮的 ToolContext：与框架 AgentToolNode 同源——RunnableConfig.metadata 原样进 ToolContext。
     * 注意必须用自有恢复键而不是 HUMAN_FEEDBACK：HumanInTheLoopHook 用 getMetadataAndRemove
     * 消费并删除 HUMAN_FEEDBACK（字节码 :45），工具执行时该键已不存在（真机走查 D-3 根因）。
     */
    private static ToolContext hitlFeedbackToolContext(String toolName, FeedbackResult result) {
        return hitlFeedbackToolContext(toolName, result, null);
    }

    /** {@code toolCallId} 非空时模拟 ToolCallIdInjectingInterceptor 已注入当前调用 id 的情形。 */
    private static ToolContext hitlFeedbackToolContext(String toolName, FeedbackResult result,
                                                       String toolCallId) {
        InterruptionMetadata feedback = InterruptionMetadata.builder()
                .addToolFeedback(InterruptionMetadata.ToolFeedback.builder()
                        .id("call-1")
                        .name(toolName)
                        .arguments("{}")
                        .result(result)
                        .build())
                .build();
        Map<String, Object> context = new java.util.HashMap<>();
        context.put(AgentApprovalResumeService.RESUME_FEEDBACK_METADATA_KEY, feedback);
        if (toolCallId != null) {
            context.put(ToolCallIdInjectingInterceptor.TOOL_CALL_ID_METADATA_KEY, toolCallId);
        }
        return new ToolContext(context);
    }

    @Test
    void auditFailureDoesNotAffectToolResult() {
        TenantContext.setTenantId(42L);
        doThrow(new RuntimeException("audit down")).when(auditLogService).recordAsync(any());
        when(tenantToolA.execute(any())).thenReturn("workflow-done");

        assertThat(provider.toCallback(tenantToolA).call("{}")).isEqualTo("workflow-done");
    }
}
