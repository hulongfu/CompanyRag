package com.company.rag.agent.tool;

import com.company.rag.agent.approve.ToolApprovalRequest;
import com.company.rag.agent.approve.ToolApprovalService;
import com.company.rag.common.service.AuditLogService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentToolRegistryTest {

    private static AgentTool tool(String name) {
        return new AgentTool() {
            public String getName() { return name; }
            public String getDescription() { return "desc"; }
            public Map<String, Object> getParameterSchema() { return Map.of(); }
            public String execute(Map<String, Object> params) { return "ok"; }
        };
    }

    /** 记录是否被真实执行过的高危工具（execute 被调用即代表审批门被绕过）。 */
    private static AgentTool countingTool(String name, java.util.concurrent.atomic.AtomicInteger hits) {
        return new AgentTool() {
            public String getName() { return name; }
            public String getDescription() { return "desc"; }
            public Map<String, Object> getParameterSchema() { return Map.of(); }
            public String execute(Map<String, Object> params) {
                hits.incrementAndGet();
                return "executed";
            }
            public boolean requiresApproval() { return true; }
        };
    }

    /** 装配带审批门与审计的注册中心：两个依赖都是 {@code @Autowired} 字段注入。 */
    private static AgentToolRegistry registryWith(AgentTool tool, ToolApprovalService approvalService,
                                                  AuditLogService auditLogService) {
        AgentToolRegistry registry = new AgentToolRegistry(List.of(tool));
        ReflectionTestUtils.setField(registry, "toolApprovalService", approvalService);
        ReflectionTestUtils.setField(registry, "auditLogService", auditLogService);
        return registry;
    }

    @Test
    void remove_existing_tool_returns_true_and_bumps_version() {
        AgentToolRegistry registry = new AgentToolRegistry(List.of());
        registry.register(tool("a"));
        int before = registry.getVersion();
        assertTrue(registry.remove("a"));
        assertFalse(registry.hasTool("a"));
        assertTrue(registry.getVersion() > before);
    }

    @Test
    void remove_missing_tool_returns_false_and_keeps_version() {
        AgentToolRegistry registry = new AgentToolRegistry(List.of());
        int before = registry.getVersion();
        assertFalse(registry.remove("nope"));
        assertEquals(before, registry.getVersion());
    }

    @Test
    void removeAll_removes_only_present_names_and_returns_count() {
        AgentToolRegistry registry = new AgentToolRegistry(List.of(tool("a"), tool("b"), tool("c")));
        int removed = registry.removeAll(List.of("a", "missing", "c"));
        assertEquals(2, removed);
        assertTrue(registry.hasTool("b"));
        assertFalse(registry.hasTool("a"));
    }

    /**
     * §7-7（MCP 侧）：{@code executeTool} 是 MCP/工作流等非 LLM 通道的统一收口点，
     * 高危工具审批未通过时<b>绝不放行</b>——工具体不得执行、审计不得落（拦截痕迹由审批单 DENIED 承载）。
     *
     * <p>要防的回归：审批门只挂在 LLM function-calling 路径（AggregatedToolCallbackProvider）上，
     * MCP 适配器经 {@code executeTool} 直调工具即可绕过审批。断言分三层：
     * ① 返回值是拦截文案；② {@code tool.execute} 零调用；③ 未走 {@code recordAsync} 审计。
     */
    @Test
    void executeTool_deniedVerdict_neverRunsToolNorRecordsAudit() {
        java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
        ToolApprovalService approvalService = mock(ToolApprovalService.class);
        AuditLogService auditLogService = mock(AuditLogService.class);
        AgentToolRegistry registry = registryWith(countingTool("deployService", hits),
                approvalService, auditLogService);
        ToolApprovalRequest req = new ToolApprovalRequest();
        req.setId(101L);
        when(approvalService.needsApproval(anyString(), any())).thenReturn(true);
        when(approvalService.createRequest(anyString(), any())).thenReturn(req);
        when(approvalService.await(101L, "deployService"))
                .thenReturn(ToolApprovalService.ApprovalVerdict.deny("生产变更需走工单"));

        String result = registry.executeTool("deployService", Map.of("env", "prod"));

        assertTrue(result.contains("审批门拦截"), "§7-7：未通过审批必须返回拦截文案，实际=" + result);
        assertTrue(result.contains("生产变更需走工单"), "§7-7：拒绝原因必须回传调用方");
        assertEquals(0, hits.get(), "§7-7：MCP 通道高危工具未经审批绝不执行");
        verify(auditLogService, never()).recordAsync(any());
    }

    /** §7-7 对照组：审批放行后 MCP 通道正常执行并落审计，证明上一条的拦截不是桩配错导致的假绿。 */
    @Test
    void executeTool_approvedVerdict_runsToolAndRecordsAudit() {
        java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
        ToolApprovalService approvalService = mock(ToolApprovalService.class);
        AuditLogService auditLogService = mock(AuditLogService.class);
        AgentToolRegistry registry = registryWith(countingTool("deployService", hits),
                approvalService, auditLogService);
        ToolApprovalRequest req = new ToolApprovalRequest();
        req.setId(102L);
        when(approvalService.needsApproval(anyString(), any())).thenReturn(true);
        when(approvalService.createRequest(anyString(), any())).thenReturn(req);
        when(approvalService.await(anyLong(), anyString()))
                .thenReturn(ToolApprovalService.ApprovalVerdict.proceed());

        String result = registry.executeTool("deployService", Map.of("env", "prod"));

        assertEquals("executed", result);
        assertEquals(1, hits.get(), "§7-7：审批通过后 MCP 通道必须真实执行一次");
        verify(auditLogService).recordAsync(any());
    }

    /** §7-7 边界：审批服务未装配（纯工具单测场景，required=false）时保持原行为，不误拦。 */
    @Test
    void executeTool_withoutApprovalService_stillExecutes() {
        java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
        AgentToolRegistry registry = new AgentToolRegistry(List.of(countingTool("deployService", hits)));
        ReflectionTestUtils.setField(registry, "auditLogService", mock(AuditLogService.class));

        String result = registry.executeTool("deployService", Map.of());

        assertEquals("executed", result);
        assertEquals(1, hits.get());
    }
}