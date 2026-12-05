package com.company.rag.workflow.dsl;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.AsyncEdgeAction;
import com.company.rag.workflow.dsl.handler.ConditionNodeHandler;
import com.company.rag.workflow.dsl.handler.EndNodeHandler;
import com.company.rag.workflow.dsl.handler.HttpNodeHandler;
import com.company.rag.workflow.dsl.handler.InterruptNodeHandler;
import com.company.rag.workflow.dsl.handler.LlmNodeHandler;
import com.company.rag.workflow.dsl.handler.SetVarNodeHandler;
import com.company.rag.workflow.dsl.handler.StartNodeHandler;
import com.company.rag.workflow.dsl.handler.TemplateNodeHandler;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * DSL → GraphDef 的编译语义锁定：
 * 多出边节点必须编成 handle→target 的条件边（不是 target→target 的普通边），
 * interrupt 节点必须进 interruptBefore 且带出审批角色，
 * 未知 type 必须当场拒绝（脏数据不许把整图打穿成一张静默丢分支的图）。
 */
class JsonGraphCompilerTest {

    private final JsonGraphCompiler compiler = new JsonGraphCompiler(List.of(
            new StartNodeHandler(),
            new EndNodeHandler(),
            new InterruptNodeHandler(),
            new TemplateNodeHandler(),
            new SetVarNodeHandler(),
            new ConditionNodeHandler(),
            new LlmNodeHandler(mock(WorkflowLlmClient.class)),
            new HttpNodeHandler(mock(WorkflowHttpClient.class))));

    private static NodeSpec node(String id, String type, Map<String, Object> config) {
        return new NodeSpec(id, type, id, config);
    }

    private static EdgeSpec edge(String id, String source, String target, String handle) {
        return new EdgeSpec(id, source, target, handle);
    }

    private static List<String> edgeKeys(WorkflowGraphRegistry.GraphDef def) {
        return def.edges().stream().map(e -> e.from + "->" + e.to).toList();
    }

    /** start → condition(case_0/else 分流) → 两个 template → end */
    private static GraphSpec conditionGraph() {
        return new GraphSpec(
                List.of(
                        node("start_1", "start", Map.of()),
                        node("c_1", "condition", Map.of("conditions",
                                List.of(Map.of("expression", "{{input.score}} > 80")))),
                        node("a_1", "template", Map.of("template", "优秀")),
                        node("b_1", "template", Map.of("template", "待改进")),
                        node("end_1", "end", Map.of("outputVariable", "a_1_output"))),
                List.of(
                        edge("e1", "start_1", "c_1", null),
                        edge("e2", "c_1", "a_1", "case_0"),
                        edge("e3", "c_1", "b_1", "else"),
                        edge("e4", "a_1", "end_1", null),
                        edge("e5", "b_1", "end_1", null)));
    }

    /** condition 多出边 → 一条条件边，routes 键是分支 handle、值是目标节点 id（设计 §3.3.2）。 */
    @Test
    void compilesConditionGraphIntoConditionalEdgesWithHandleRoutes() {
        WorkflowGraphRegistry.GraphDef def = compiler.compile("wf-demo", conditionGraph());

        assertThat(def.graphId()).isEqualTo("wf-demo");
        assertThat(def.nodes()).extracting(NodeAction::nodeId)
                .containsExactlyInAnyOrder("start_1", "c_1", "a_1", "b_1", "end_1");
        // 条件源节点的多出边不得落成普通边；end 出边换成 END，start 前补框架 __START__ 入边
        assertThat(edgeKeys(def)).containsExactlyInAnyOrder(
                StateGraph.START + "->start_1",
                "start_1->c_1",
                "a_1->end_1",
                "b_1->end_1",
                "end_1->" + StateGraph.END);

        assertThat(def.conditionalEdges()).hasSize(1);
        WorkflowGraphRegistry.ConditionalEdge ce = def.conditionalEdges().get(0);
        assertThat(ce.from).isEqualTo("c_1");
        assertThat(ce.routeKey).isEqualTo(WorkflowKeys.ROUTE_PREFIX + "c_1");
        assertThat(ce.routes).containsEntry("case_0", "a_1").containsEntry("else", "b_1");
        assertThat(ce.fallbackTarget).isEqualTo("a_1");

        assertThat(def.interruptBeforeNodes()).isEmpty();
    }

    /** interrupt 节点必须同时产出 interruptBefore 与 nodeRoles，否则审批既不会中断也无人可领。 */
    @Test
    void collectsInterruptNodesIntoInterruptBeforeAndRoles() {
        GraphSpec spec = new GraphSpec(
                List.of(
                        node("start_1", "start", Map.of()),
                        node("gate_1", "interrupt", Map.of("approverRole", "admin", "note", "确认发送")),
                        node("end_1", "end", Map.of("outputVariable", "gate_1_output"))),
                List.of(
                        edge("e1", "start_1", "gate_1", null),
                        edge("e2", "gate_1", "end_1", null)));

        WorkflowGraphRegistry.GraphDef def = compiler.compile("wf-demo", spec);

        assertThat(def.interruptBeforeNodes()).containsExactly("gate_1");
        assertThat(def.nodeRoles()).containsEntry("gate_1", "admin");
    }

    /** 只配 group 的节点绝不能进 nodeRoles：否则建单会被填成幽灵角色 manager，触发分支歧义 */
    @Test
    void interruptWithApproverGroup_compilesToGroupNotRole() {
        GraphSpec spec = new GraphSpec(
                List.of(
                        node("start_1", "start", Map.of()),
                        node("gate_1", "interrupt", Map.of("approverGroup", 7)),
                        node("end_1", "end", Map.of("outputVariable", "gate_1_output"))),
                List.of(
                        edge("e1", "start_1", "gate_1", null),
                        edge("e2", "gate_1", "end_1", null)));

        WorkflowGraphRegistry.GraphDef def = compiler.compile("wf-group", spec);

        assertThat(def.interruptBeforeNodes()).containsExactly("gate_1");
        assertThat(def.nodeApproverGroups()).containsExactly(java.util.Map.entry("gate_1", 7L));
        assertThat(def.nodeRoles()).doesNotContainKey("gate_1");
    }

    /** 回归：只配 role 时 nodeApproverGroups 必须为空，内置/存量定义行为不变 */
    @Test
    void interruptWithoutGroup_fallsBackToRoleMapOnly() {
        GraphSpec spec = new GraphSpec(
                List.of(
                        node("start_1", "start", Map.of()),
                        node("gate_1", "interrupt", Map.of("approverRole", "manager")),
                        node("end_1", "end", Map.of("outputVariable", "gate_1_output"))),
                List.of(
                        edge("e1", "start_1", "gate_1", null),
                        edge("e2", "gate_1", "end_1", null)));

        WorkflowGraphRegistry.GraphDef def = compiler.compile("wf-role", spec);

        assertThat(def.nodeApproverGroups()).isEmpty();
        assertThat(def.nodeRoles()).containsEntry("gate_1", "manager");
    }

    /** 前端把 id 传成 "7" 时不能 ClassCastException，也不能静默丢成 role 分支 */
    @Test
    void interruptWithGroupIdAsJsonString_isNormalizedToLong() {
        GraphSpec spec = new GraphSpec(
                List.of(
                        node("start_1", "start", Map.of()),
                        node("gate_1", "interrupt", Map.of("approverGroup", "7")),
                        node("end_1", "end", Map.of("outputVariable", "gate_1_output"))),
                List.of(
                        edge("e1", "start_1", "gate_1", null),
                        edge("e2", "gate_1", "end_1", null)));

        assertThat(compiler.compile("wf-str", spec).nodeApproverGroups())
                .containsEntry("gate_1", 7L);
    }

    /**
     * GraphDef 必须真能喂进框架：{@code StateGraph.validateGraph()} 要求 {@code __START__} 有出边，
     * 缺编译器补的那条入边时 {@code compile()} 抛 {@code missing Entry Point}（已实测），
     * 仅断言边列表字面量证明不了这点，故按 WorkflowGraphRegistry.compile 的同一顺序真实建图。
     */
    @Test
    void compiledDefCanActuallyBeWiredIntoStateGraph() throws Exception {
        WorkflowGraphRegistry.GraphDef def = compiler.compile("wf-wiring", conditionGraph());

        StateGraph sg = new StateGraph();
        for (NodeAction a : def.nodes()) {
            sg.addNode(a.nodeId(), a.asAsync());
        }
        for (WorkflowGraphRegistry.Edge e : def.edges()) {
            sg.addEdge(e.from, e.to);
        }
        for (WorkflowGraphRegistry.ConditionalEdge ce : def.conditionalEdges()) {
            // edge action 返回 handle（registry 里取 state 的 _route_<nodeId>，这里取任一合法 handle）
            sg.addConditionalEdges(ce.from, AsyncEdgeAction.edge_async(s -> "case_0"), ce.routes);
        }
        sg.compile(CompileConfig.builder().build());
    }

    /** 保存期校验之外的执行期兜底：脏数据里的未知 type 必须 fail-fast，且错误信息可定位到节点。 */
    @Test
    void unknownNodeTypeFailsFast() {
        GraphSpec spec = new GraphSpec(
                List.of(
                        node("start_1", "start", Map.of()),
                        node("weird_9", "nope", Map.of()),
                        node("end_1", "end", Map.of("outputVariable", "start_1_output"))),
                List.of(
                        edge("e1", "start_1", "weird_9", null),
                        edge("e2", "weird_9", "end_1", null)));

        assertThatThrownBy(() -> compiler.compile("wf-dirty", spec))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nope")
                .hasMessageContaining("weird_9");
    }
}
