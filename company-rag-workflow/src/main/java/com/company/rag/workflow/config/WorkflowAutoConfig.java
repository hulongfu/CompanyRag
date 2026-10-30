package com.company.rag.workflow.config;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.company.rag.workflow.dsl.DynamicGraphDefSource;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

/**
 * 工作流基础设施装配：注入 CR 既有 DataSource，构建 {@link WorkflowGraphRegistry} 并注册示例审批图。
 *
 * <p>WorkflowInstanceService / WorkflowApprovalService 由组件扫描（com.company.rag.workflow）注册为 @Service，
 * 不在此重复声明，避免同类型 Bean 冲突。图注册是惰性的：{@code register} 仅存定义，
 * 真正 compile + 建 checkpoint 表发生在首个带租户上下文的 start（见 WorkflowGraphRegistry，R1）。</p>
 */
@Configuration
public class WorkflowAutoConfig {

    /** 示例审批图 id：start -> gateA(人工审批门) -> END */
    public static final String DEMO_GRAPH_ID = "demo-approval";

    @Bean
    public WorkflowGraphRegistry workflowGraphRegistry(
            DataSource dataSource,
            ObjectProvider<DynamicGraphDefSource> defSourceProvider) {
        WorkflowGraphRegistry registry = new WorkflowGraphRegistry(dataSource);
        // setter 注入而非构造注入：defSource 依赖 compiler/mapper，构造注入会与 registry 的 @Bean 形成装配环。
        // getIfAvailable() 返回可空 bean（非 Optional）：单测手工 new registry、或本模块脱离 DB 单独装配时不炸。
        DynamicGraphDefSource defSource = defSourceProvider.getIfAvailable();
        if (defSource != null) {
            registry.setDefSource(defSource);
        }
        registry.register(demoApprovalGraphDef());
        return registry;
    }

    /** 示例审批图定义：节点 start 后经人工门 gateA（interruptBefore）再流向 END。 */
    public static WorkflowGraphRegistry.GraphDef demoApprovalGraphDef() {
        return new WorkflowGraphRegistry.GraphDef() {
            @Override
            public String graphId() {
                return DEMO_GRAPH_ID;
            }

            @Override
            public List<NodeAction> nodes() {
                NodeAction start = new NodeAction() {
                    @Override
                    public String nodeId() {
                        return "start";
                    }

                    @Override
                    public Map<String, Object> apply(OverAllState s) {
                        return Map.of("result", "started");
                    }
                };
                NodeAction gateA = new NodeAction() {
                    @Override
                    public String nodeId() {
                        return "gateA";
                    }

                    @Override
                    public Map<String, Object> apply(OverAllState s) {
                        boolean approved = s.value(WorkflowKeys.APPROVED, Boolean.class).orElse(false);
                        return Map.of("result", approved ? "approved" : "rejected");
                    }
                };
                return List.of(start, gateA);
            }

            @Override
            public List<WorkflowGraphRegistry.Edge> edges() {
                return List.of(
                        new WorkflowGraphRegistry.Edge(StateGraph.START, "start"),
                        new WorkflowGraphRegistry.Edge("start", "gateA"),
                        new WorkflowGraphRegistry.Edge("gateA", StateGraph.END));
            }

            @Override
            public List<String> interruptBeforeNodes() {
                return List.of("gateA");
            }

            /** 遗留②：声明审批门的审批角色（approverRole 来源），审批时按角色 fail-closed 校验。 */
            @Override
            public Map<String, String> nodeRoles() {
                return Map.of("gateA", "manager");
            }
        };
    }
}
