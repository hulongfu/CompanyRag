package com.company.rag.agent.approve;

import com.company.rag.agent.config.ApprovalProperties;
import com.company.rag.agent.tool.AgentTool;
import com.company.rag.agent.tool.AgentToolRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 需人工审批的工具名注册表：供 {@code HumanInTheLoopHook.approvalOn(...)} 装配。
 *
 * <p>集合来源 = 高危兜底集 ∪ 各 {@link AgentTool#requiresApproval()} 为 true 的工具名。
 *
 * <p><b>必须受 {@link ApprovalProperties#isEnabled()} 总开关约束</b>：开关默认关闭，
 * 若只按并集装配，默认配置下所有高危工具都会被挂起且无人审批，等于把系统挂死。
 *
 * <p>判定规则统一委托 {@link ToolApprovalService#needsApproval(String, AgentTool)}，
 * 不在本类另写一份，避免「注册集合」与「执行期判定」两处规则漂移。
 */
@Slf4j
@Component
public class AgentApprovalToolRegistry {

    private final AgentToolRegistry agentToolRegistry;
    private final ToolApprovalService toolApprovalService;
    private final ApprovalProperties approvalProperties;

    public AgentApprovalToolRegistry(AgentToolRegistry agentToolRegistry,
                                     ToolApprovalService toolApprovalService,
                                     ApprovalProperties approvalProperties) {
        this.agentToolRegistry = agentToolRegistry;
        this.toolApprovalService = toolApprovalService;
        this.approvalProperties = approvalProperties;
    }

    /**
     * 汇总当前需审批的工具名。
     *
     * @return 工具名集合；总开关关闭时恒为空集合（零挂起）
     */
    public Set<String> approvalToolNames() {
        if (!approvalProperties.isEnabled()) {
            return Set.of();
        }
        Set<String> names = new LinkedHashSet<>();
        for (Map.Entry<String, AgentTool> entry : agentToolRegistry.getAllTools().entrySet()) {
            if (toolApprovalService.needsApproval(entry.getKey(), entry.getValue())) {
                names.add(entry.getKey());
            }
        }
        log.info("[APPROVAL] HITL 挂起工具集合装配完成 | 数量={} | 工具={}", names.size(), names);
        return names;
    }
}