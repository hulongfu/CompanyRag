package com.company.rag.workflow.dsl;

import com.alibaba.cloud.ai.graph.StateGraph;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把租户 DSL（{@link GraphSpec}）编译成既有 {@link WorkflowGraphRegistry.GraphDef}，
 * 从而零改动复用 registry 的 checkpoint / interruptBefore / 审批链路。
 *
 * <p>边的编译规则（与 GraphSpecValidator 的保存期约束一一对应）：</p>
 * <ul>
 *   <li>单出边 → 普通边；</li>
 *   <li>多出边（validator 已保证全部带 sourceHandle 且源节点是 condition）→ 一条条件边，
 *       routes 是 handle→目标节点 id，routeKey 为 {@code _route_<nodeId>}，兜底目标取首条出边；</li>
 *   <li>end 节点的出边由编译器换成 {@link StateGraph#END}；</li>
 *   <li>start 节点前补一条 {@link StateGraph#START} 入边（见 {@link #startNodeId}）。</li>
 * </ul>
 *
 * <p>节点动作一律经 {@link HandlerContext#wrap} 产出，即继承 {@code TenantAwareNodeAction}：
 * 租户快照由基类强制恢复/清理，编译器不提供绕过通道。</p>
 */
@Component
public class JsonGraphCompiler {

    private static final String TYPE_START = "start";
    private static final String TYPE_END = "end";
    private static final String DEFAULT_APPROVER_ROLE = "manager";

    private final Map<String, NodeSpecHandler> handlers;
    /** 无状态可共享：resolver 只做占位符解析，编译期不持有请求态 */
    private final HandlerContext ctx = new HandlerContext(new VariableResolver());

    public JsonGraphCompiler(List<NodeSpecHandler> handlers) {
        this.handlers = new HashMap<>();
        for (NodeSpecHandler handler : handlers) {
            this.handlers.put(handler.type(), handler);
        }
    }

    public WorkflowGraphRegistry.GraphDef compile(String graphId, GraphSpec spec) {
        List<NodeSpec> nodes = spec.nodes() == null ? List.of() : spec.nodes();
        List<EdgeSpec> edges = spec.edges() == null ? List.of() : spec.edges();

        // 保序（LinkedHashMap）：条件边 routes 的顺序即 DSL 里画线的顺序，排查时可与前端图对齐
        Map<String, List<EdgeSpec>> outgoing = new LinkedHashMap<>();
        for (EdgeSpec edge : edges) {
            outgoing.computeIfAbsent(edge.source(), k -> new ArrayList<>()).add(edge);
        }

        List<NodeAction> actions = new ArrayList<>();
        List<WorkflowGraphRegistry.Edge> plainEdges = new ArrayList<>();
        List<WorkflowGraphRegistry.ConditionalEdge> conditionalEdges = new ArrayList<>();
        List<String> interrupts = new ArrayList<>();
        Map<String, String> roles = new LinkedHashMap<>();
        Map<String, Long> groups = new LinkedHashMap<>();

        for (NodeSpec node : nodes) {
            NodeSpecHandler handler = handlers.get(node.type());
            if (handler == null) {
                // 保存期已由 GraphSpecValidator 拦截，此处只兜历史脏数据：宁可拒绝编译，
                // 也不能让未知节点静默缺席——那会让整条分支凭空消失且毫无报错
                throw new IllegalArgumentException("no handler for node type: " + node.type() + " (node " + node.id() + ")");
            }
            actions.add(handler.compile(node, ctx));

            if (DslConfigKeys.TYPE_INTERRUPT.equals(node.type())) {
                interrupts.add(node.id());
                Long groupId = asGroupId(config(node).get(DslConfigKeys.CONFIG_APPROVER_GROUP));
                if (groupId != null) {
                    // 只配分组：roles 不放该节点，建单侧据此走分组分支（先 group 后 role）
                    groups.put(node.id(), groupId);
                } else {
                    roles.put(node.id(), String.valueOf(
                            config(node).getOrDefault(DslConfigKeys.CONFIG_APPROVER_ROLE, DEFAULT_APPROVER_ROLE)));
                }
            }

            // end 的出边交给下面的 END 收口，避免 DSL 里手画的出边把图接回业务节点
            if (TYPE_END.equals(node.type())) {
                continue;
            }
            List<EdgeSpec> outs = outgoing.getOrDefault(node.id(), List.of());
            if (outs.isEmpty()) {
                continue;
            }
            if (outs.size() > 1) {
                Map<String, String> routes = new LinkedHashMap<>();
                for (EdgeSpec out : outs) {
                    routes.put(out.sourceHandle(), out.target());
                }
                conditionalEdges.add(new WorkflowGraphRegistry.ConditionalEdge(
                        node.id(), WorkflowKeys.ROUTE_PREFIX + node.id(), routes, outs.get(0).target()));
            } else {
                plainEdges.add(new WorkflowGraphRegistry.Edge(node.id(), outs.get(0).target()));
            }
        }

        for (NodeSpec node : nodes) {
            if (TYPE_END.equals(node.type())) {
                plainEdges.add(new WorkflowGraphRegistry.Edge(node.id(), StateGraph.END));
            }
        }
        plainEdges.add(new WorkflowGraphRegistry.Edge(StateGraph.START, startNodeId(graphId, nodes)));

        return new WorkflowGraphRegistry.GraphDef() {
            @Override
            public String graphId() {
                return graphId;
            }

            @Override
            public List<NodeAction> nodes() {
                return actions;
            }

            @Override
            public List<WorkflowGraphRegistry.Edge> edges() {
                return plainEdges;
            }

            @Override
            public List<String> interruptBeforeNodes() {
                return interrupts;
            }

            @Override
            public Map<String, String> nodeRoles() {
                return roles;
            }

            @Override
            public Map<String, Long> nodeApproverGroups() {
                return groups;
            }

            @Override
            public List<WorkflowGraphRegistry.ConditionalEdge> conditionalEdges() {
                return conditionalEdges;
            }
        };
    }

    /**
     * DSL 的 start 节点 id —— 必须为它补一条 {@code __START__ -> start} 入边：
     * graph-core 的 {@code StateGraph.validateGraph()} 要求 {@code __START__} 存在出边
     * （字节码里 {@code edges.edgeBySourceId("__START__")} 缺失即抛 {@code Errors.missingEntryPoint}），
     * 而 DSL 的 start 是自定义 id，不补这条边编译出的图无法 compile()。
     */
    private static String startNodeId(String graphId, List<NodeSpec> nodes) {
        return nodes.stream()
                .filter(n -> TYPE_START.equals(n.type()))
                .map(NodeSpec::id)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "graph " + graphId + " has no start node, cannot wire " + StateGraph.START + " entry point"));
    }

    private static Map<String, Object> config(NodeSpec node) {
        return node.config() == null ? Map.of() : node.config();
    }

    /**
     * 把 config.approverGroup 归一成 Long。
     *
     * <p>JSON 数字会反序列化成 Integer 或 Long，前端也可能把 id 传成字符串，
     * 直接 cast 会 ClassCastException；无法解析按「未配置」处理（保存期已由
     * WorkflowDefinitionService 做过存在性校验，此处只兜历史脏数据）。</p>
     */
    private static Long asGroupId(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number n) {
            return n.longValue();
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
