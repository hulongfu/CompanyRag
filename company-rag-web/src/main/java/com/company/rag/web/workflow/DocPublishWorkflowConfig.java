package com.company.rag.web.workflow;

import com.alibaba.cloud.ai.graph.StateGraph;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;

/**
 * 「文档发布审批」业务图：approvalGate（人工审批门）→ applyResult（决策分派 + 投递后置向量化）。
 *
 * <p>接入方式即业务方使用工作流底座的标准姿势：实现若干 {@link NodeAction} 业务节点，
 * 声明节点间的顺序边与 {@code interruptBefore} 人工门，启动时把图定义交给 {@link WorkflowGraphRegistry}
 * 注册；图的编译与 checkpoint 建表延迟到首个带租户上下文的 start（见 registry R1）。</p>
 *
 * <p>图内不再有 submit 节点：入口校验与「置待审批」已上移到送审入口（设计 §4.7），
 * 由 {@code DocPublishSubmitGuard} 在起流程前完成，避免自动触发与手动补送两条路径语义漂移。</p>
 */
@Configuration
@RequiredArgsConstructor
public class DocPublishWorkflowConfig {

    /** 图 id：业务方 start 时使用 */
    public static final String GRAPH_ID = "doc-publish-approval";

    private final WorkflowGraphRegistry registry;
    private final DocPublishGateNode gateNode;
    private final DocPublishApplyResultNode applyResultNode;

    @PostConstruct
    void registerGraph() {
        registry.register(graphDef());
    }

    WorkflowGraphRegistry.GraphDef graphDef() {
        return new WorkflowGraphRegistry.GraphDef() {
            @Override
            public String graphId() {
                return GRAPH_ID;
            }

            @Override
            public List<NodeAction> nodes() {
                return List.of(gateNode, applyResultNode);
            }

            @Override
            public List<WorkflowGraphRegistry.Edge> edges() {
                // 入口边必须显式 START→gate，否则 compile 报 missing Entry Point
                return List.of(
                        new WorkflowGraphRegistry.Edge(StateGraph.START, DocPublishNodes.GATE),
                        new WorkflowGraphRegistry.Edge(DocPublishNodes.GATE, DocPublishNodes.APPLY),
                        new WorkflowGraphRegistry.Edge(DocPublishNodes.APPLY, StateGraph.END));
            }

            @Override
            public List<String> interruptBeforeNodes() {
                return List.of(DocPublishNodes.GATE);
            }

            /** 审批门要求 manager 角色，与审批时的 fail-closed 角色校验形成闭环 */
            @Override
            public Map<String, String> nodeRoles() {
                return Map.of(DocPublishNodes.GATE, "manager");
            }
        };
    }
}
