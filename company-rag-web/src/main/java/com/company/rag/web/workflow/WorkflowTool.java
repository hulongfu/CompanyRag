package com.company.rag.web.workflow;

import com.alibaba.cloud.ai.graph.NodeOutput;
import com.company.rag.agent.tool.AgentTool;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.engine.WorkflowKeys;
import com.company.rag.workflow.service.WorkflowInstanceService;
import com.company.rag.workflow.service.WorkflowResult;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.util.Map;

/**
 * 把一个租户工作流伪装成 AgentTool 暴露给 LLM（LLM 自主选流程的入口）。
 *
 * <p><b>严禁注册为 Spring Bean</b>：AgentToolRegistry 会自动收集所有 AgentTool Bean，
 * 租户工作流工具一旦成 Bean 就泄漏给全部租户。实例只能由 WorkflowToolSource 按租户 new。</p>
 */
@Slf4j
public class WorkflowTool implements AgentTool {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final WorkflowDefinition definition;
    private final WorkflowInstanceService instanceService;

    public WorkflowTool(WorkflowDefinition definition, WorkflowInstanceService instanceService) {
        this.definition = definition;
        this.instanceService = instanceService;
    }

    @Override
    public String getName() {
        // graphId 即工具名：租户内唯一（唯一索引）+ 撞内置名保存期已拒（WorkflowDefinitionService）
        return definition.getGraphId();
    }

    @Override
    public String getDescription() {
        return definition.getDescription();
    }

    /**
     * 工具级审批门必须开（设计 §5.3）：拦的是「LLM 自主选了流程」这一步，
     * 与图内 interrupt 节点（拦流程中段）防的不是同一件事，二次介入是有意取舍。
     */
    @Override
    public boolean requiresApproval() {
        return true;
    }

    @Override
    public Map<String, Object> getParameterSchema() {
        try {
            return MAPPER.readValue(definition.getInputSchema(), new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            log.warn("[workflow-tool] input_schema 解析失败，回落空 schema | graphId={} | err={}",
                    definition.getGraphId(), e.toString());
            return Map.of("type", "object", "properties", Map.of());
        }
    }

    @Override
    public String execute(Map<String, Object> params) {
        try {
            // 入参整体挂 input 键（设计 §3.2.1）：DSL 统一 {{input.xxx}} 引用，避免与节点输出键撞名
            WorkflowResult r = instanceService.start(definition.getGraphId(),
                    Map.of(WorkflowKeys.INPUT, params == null ? Map.of() : params));
            if (r.interrupted()) {
                // 不阻塞等审批：立即回说明文本，审批终态后经 WorkflowCompletedEvent 回写发起人会话
                return "工作流「" + definition.getName() + "」已提交审批（实例 " + r.instanceId()
                        + "），等待人工批准后会自动把结果发回本会话，无需重复调用本工具。";
            }
            Object finalOutput = ((NodeOutput) r.output()).state()
                    .value(WorkflowKeys.FINAL_OUTPUT).orElse(null);
            if (finalOutput == null) {
                return "工作流「" + definition.getName() + "」执行完成但未产出最终输出（end 节点 outputVariable 可能为空）。";
            }
            return String.valueOf(finalOutput);
        } catch (Exception e) {
            log.error("[workflow-tool] 工作流执行失败 | graphId={}", definition.getGraphId(), e);
            return "工作流执行失败：" + e.getMessage();
        }
    }
}
