package com.company.rag.rag.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.company.rag.agent.approve.AgentApprovalToolRegistry;
import com.company.rag.agent.approve.ToolApprovalRequest;
import com.company.rag.agent.approve.ToolApprovalService;
import com.company.rag.agent.tool.AgentTool;
import com.company.rag.agent.tool.AgentToolRegistry;
import com.company.rag.agent.tool.TenantToolSource;
import com.company.rag.common.model.AuditLogContext;
import com.company.rag.common.model.AuditLogContexts;
import com.company.rag.common.service.AuditLogService;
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

        provider = new AggregatedToolCallbackProvider(registry, mock(McpClientRegistry.class),
                approvalService, approvalToolRegistry, List.of(tenantSource), auditLogService);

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
    void auditFailureDoesNotAffectToolResult() {
        TenantContext.setTenantId(42L);
        doThrow(new RuntimeException("audit down")).when(auditLogService).recordAsync(any());
        when(tenantToolA.execute(any())).thenReturn("workflow-done");

        assertThat(provider.toCallback(tenantToolA).call("{}")).isEqualTo("workflow-done");
    }
}
