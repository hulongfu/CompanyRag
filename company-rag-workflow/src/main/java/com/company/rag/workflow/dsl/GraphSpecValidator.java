package com.company.rag.workflow.dsl;

import com.company.rag.workflow.engine.WorkflowKeys;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * DSL 保存期静态校验（设计 §3.4）：失败即拒绝落库，错误信息必须带节点 id。
 * 执行期只做 handler 缺失兜底，不重复图遍历。
 */
@Component
public class GraphSpecValidator {

    /** 复用 Task 3 的占位符扫描，避免第二份 {{...}} 正则与运行期解析器漂移 */
    private static final VariableResolver PLACEHOLDER_SCANNER = new VariableResolver();

    private static final String TYPE_START = "start";
    private static final String TYPE_END = "end";
    private static final String TYPE_CONDITION = "condition";
    private static final String TYPE_SETVAR = "setvar";

    private static final String CONFIG_OUTPUT_VARIABLE = "outputVariable";
    private static final String CONFIG_CONDITIONS = "conditions";
    private static final String CONFIG_VARIABLES = "variables";
    private static final String HANDLE_ELSE = "else";
    private static final String HANDLE_CASE_PREFIX = "case_";

    private final Set<String> knownTypes;

    @Autowired
    public GraphSpecValidator(List<NodeSpecHandler> handlers) {
        this(handlers.stream().map(NodeSpecHandler::type).collect(java.util.stream.Collectors.toSet()));
    }

    GraphSpecValidator(Set<String> knownTypes) {
        this.knownTypes = knownTypes;
    }

    /** @return 错误列表；空 = 合法 */
    public List<String> validate(GraphSpec spec) {
        List<String> errors = new ArrayList<>();
        if (spec == null) {
            return List.of("DSL 为空：必须至少包含一个 start 与一个 end 节点");
        }
        List<NodeSpec> nodes = spec.nodes() == null ? List.of() : spec.nodes();
        List<EdgeSpec> edges = spec.edges() == null ? List.of() : spec.edges();

        Map<String, NodeSpec> byId = checkNodes(nodes, errors);
        Topology topology = checkEdges(nodes, edges, byId, errors);
        checkInterruptNodes(nodes, errors);
        checkOutEdgeGroups(byId, topology, errors);
        checkVariableRefs(nodes, byId, topology, errors);
        checkEndOutputVariables(nodes, byId, topology, errors);
        return errors;
    }

    /** 规则 1：id 唯一、type 已注册、恰好一个 start、至少一个 end。返回 id → 节点索引。 */
    private Map<String, NodeSpec> checkNodes(List<NodeSpec> nodes, List<String> errors) {
        Map<String, NodeSpec> byId = new LinkedHashMap<>();
        List<String> startIds = new ArrayList<>();
        List<String> endIds = new ArrayList<>();
        for (NodeSpec node : nodes) {
            if (node == null) {
                errors.add("nodes 中存在空元素，每个节点必须完整声明 id/type/config");
                continue;
            }
            String id = node.id();
            if (id == null || id.isBlank()) {
                errors.add("存在 id 为空的节点（type=" + node.type() + "），每个节点必须有唯一 id");
                continue;
            }
            if (byId.putIfAbsent(id, node) != null) {
                errors.add("节点 id 重复：" + id + "，同一图内必须唯一");
            }
            String type = node.type();
            if (type == null || type.isBlank()) {
                errors.add("节点 " + id + " 缺少 type");
            } else if (!knownTypes.contains(type)) {
                errors.add("节点 " + id + " 的 type '" + type + "' 未注册为 NodeSpecHandler，可用类型：" + new TreeSet<>(knownTypes));
            }
            if (TYPE_START.equals(type)) {
                startIds.add(id);
            }
            if (TYPE_END.equals(type)) {
                endIds.add(id);
            }
        }
        if (startIds.isEmpty()) {
            errors.add("图中缺少 start 节点：必须恰好有一个入口（现有节点 id：" + byId.keySet() + "）");
        } else if (startIds.size() > 1) {
            errors.add("图中存在多个 start 节点：" + String.join("、", startIds) + "，第一期只允许单入口");
        }
        if (endIds.isEmpty()) {
            errors.add("图中缺少 end 节点：至少需要一个 end 来写 " + WorkflowKeys.FINAL_OUTPUT + "（现有节点 id：" + byId.keySet() + "）");
        }
        return byId;
    }

    /** 规则 2：边两端存在；除 start 外必须有入边；除 end 外必须有出边（end 出边由编译器补 END）。 */
    private Topology checkEdges(List<NodeSpec> nodes, List<EdgeSpec> edges, Map<String, NodeSpec> byId, List<String> errors) {
        Map<String, List<EdgeSpec>> outgoing = new LinkedHashMap<>();
        Map<String, List<EdgeSpec>> incoming = new LinkedHashMap<>();
        for (EdgeSpec edge : edges) {
            if (edge == null) {
                errors.add("edges 中存在空元素，每条边必须完整声明 source/target");
                continue;
            }
            boolean knownSource = edge.source() != null && byId.containsKey(edge.source());
            boolean knownTarget = edge.target() != null && byId.containsKey(edge.target());
            if (!knownSource || !knownTarget) {
                errors.add("边 " + (edge.id() == null ? "?" : edge.id()) + "（" + edge.source() + " -> " + edge.target()
                        + "）指向不存在的节点" + (!knownSource ? "：源节点 " + edge.source() : "")
                        + (!knownTarget ? "：目标节点 " + edge.target() : ""));
                continue;
            }
            outgoing.computeIfAbsent(edge.source(), k -> new ArrayList<>()).add(edge);
            incoming.computeIfAbsent(edge.target(), k -> new ArrayList<>()).add(edge);
        }
        for (NodeSpec node : nodes) {
            if (node == null || node.id() == null || !byId.containsKey(node.id())) {
                continue;
            }
            if (!TYPE_START.equals(node.type()) && !incoming.containsKey(node.id())) {
                errors.add("节点 " + node.id() + " 没有任何入边，属于孤立节点，运行期永远不会被执行");
            }
            if (!TYPE_END.equals(node.type()) && !outgoing.containsKey(node.id())) {
                errors.add("节点 " + node.id() + " 没有任何出边，图会在该节点悬停（只有 end 节点允许无出边，由编译器补 END）");
            }
        }
        return new Topology(outgoing, incoming);
    }

    /** 规则 3：interrupt 节点必须声明 approverRole，否则审批任务无人可领（fail-closed 角色校验失效）。 */
    /**
     * 规则 3：interrupt 节点必须声明 approverRole 与 approverGroup 中的<b>恰好一个</b>。
     *
     * <p>两者都为空 → 拒绝：审批任务无人可领（原 fail-closed 意图）。{@code approver_role} 可空后
     * 该意图比之前更重要 —— 正因为列可空了，「两个都没配」才从「被 NOT NULL 挡住」变成「必须靠本校验挡」。</p>
     *
     * <p>两者都非空 → 拒绝：对应 V12 的 {@code chk_wf_appr_target}，保存期即拦截，
     * 不留到建单期撞 DB 约束。本校验器保持零 DB 依赖，分组 id 的存在性校验在
     * {@code WorkflowDefinitionService} 的保存流程里单独一步（spec §4.2）。</p>
     */
    private void checkInterruptNodes(List<NodeSpec> nodes, List<String> errors) {
        for (NodeSpec node : nodes) {
            if (node == null || !DslConfigKeys.TYPE_INTERRUPT.equals(node.type())) {
                continue;
            }
            boolean hasRole = isPresent(config(node).get(DslConfigKeys.CONFIG_APPROVER_ROLE));
            boolean hasGroup = isPresent(config(node).get(DslConfigKeys.CONFIG_APPROVER_GROUP));
            if (!hasRole && !hasGroup) {
                errors.add("节点 " + node.id() + " 是 interrupt 节点但既缺少 " + DslConfigKeys.CONFIG_APPROVER_ROLE
                        + " 也缺少 " + DslConfigKeys.CONFIG_APPROVER_GROUP + "，审批任务将无法指派审批人");
            } else if (hasRole && hasGroup) {
                errors.add("节点 " + node.id() + " 是 interrupt 节点但同时声明了 "
                        + DslConfigKeys.CONFIG_APPROVER_ROLE + " 与 " + DslConfigKeys.CONFIG_APPROVER_GROUP
                        + "，审批目标只能二选一");
            }
        }
    }

    /** 「配了」的判据：非 null 且非空白。空串/纯空格算没配，否则一个空字符串就能绕过 fail-closed。 */
    private static boolean isPresent(Object value) {
        return value != null && !String.valueOf(value).isBlank();
    }

    /**
     * 规则 4（设计 §3.3.1）：以源节点的出边整组判定，不逐边判定。
     * 第一期禁并行/扇出，多出边只能整体走 handle 路由，因此三种畸形形态必须保存期拒绝。
     */
    private void checkOutEdgeGroups(Map<String, NodeSpec> byId, Topology topology, List<String> errors) {
        for (Map.Entry<String, List<EdgeSpec>> entry : topology.outgoing().entrySet()) {
            String sourceId = entry.getKey();
            List<EdgeSpec> outs = entry.getValue();
            if (outs.size() <= 1) {
                continue;
            }
            NodeSpec source = byId.get(sourceId);
            List<EdgeSpec> handled = outs.stream()
                    .filter(e -> e.sourceHandle() != null && !e.sourceHandle().isBlank())
                    .toList();
            if (handled.isEmpty()) {
                errors.add("节点 " + sourceId + " 有 " + outs.size() + " 条出边且全部未标注 sourceHandle，构成无条件扇出"
                        + "（第一期不支持并行/扇出，需要分流请改用 condition 节点）");
                continue;
            }
            if (handled.size() < outs.size()) {
                errors.add("节点 " + sourceId + " 的出边既有带 sourceHandle 的也有不带的，同一源节点会同时进普通边与条件边路由表"
                        + "（多出边必须全部标注 sourceHandle）");
                continue;
            }
            if (source == null || !TYPE_CONDITION.equals(source.type())) {
                errors.add("节点 " + sourceId + " 有 " + outs.size() + " 条带 sourceHandle 的出边，但类型是 "
                        + (source == null ? "未知" : source.type()) + "，只有 condition 会写 "
                        + WorkflowKeys.ROUTE_PREFIX + sourceId + "，运行期将静默走兜底分支");
                continue;
            }
            checkConditionHandles(sourceId, source, outs, errors);
        }
    }

    /** condition 的 handle 集合必须恰好是 {case_0..case_{n-1}, else}：handle→target 语义下唯一能保证分支不丢的地方。 */
    private void checkConditionHandles(String sourceId, NodeSpec source, List<EdgeSpec> outs, List<String> errors) {
        Object conditions = config(source).get(CONFIG_CONDITIONS);
        if (!(conditions instanceof List<?> list)) {
            errors.add("节点 " + sourceId + " 是 condition 节点但 " + CONFIG_CONDITIONS + " 缺失或不是数组，"
                    + "无法校验出边 sourceHandle 与分支的一一对应关系");
            return;
        }
        Set<String> expected = new LinkedHashSet<>();
        for (int i = 0; i < list.size(); i++) {
            expected.add(HANDLE_CASE_PREFIX + i);
        }
        expected.add(HANDLE_ELSE);

        Set<String> actual = new LinkedHashSet<>();
        for (EdgeSpec edge : outs) {
            if (!actual.add(edge.sourceHandle())) {
                errors.add("节点 " + sourceId + " 的出边存在重复 sourceHandle '" + edge.sourceHandle()
                        + "'，条件路由表的 handle → target 必须一一对应");
            }
        }
        if (!actual.equals(expected)) {
            errors.add("节点 " + sourceId + " 的出边 sourceHandle 集合 " + new TreeSet<>(actual) + " 必须恰好等于 "
                    + new TreeSet<>(expected) + "（" + CONFIG_CONDITIONS + " 共 " + list.size()
                    + " 条分支，即使业务上必然命中某个 case，也必须为 else 画一条出边）");
        }
    }

    /** 规则 5：config 内所有 {{path}} 只能引用运行期已就位的键，否则渲染成空串且无任何报错。 */
    private void checkVariableRefs(List<NodeSpec> nodes, Map<String, NodeSpec> byId, Topology topology, List<String> errors) {
        for (NodeSpec node : nodes) {
            if (node == null || node.id() == null || !byId.containsKey(node.id())) {
                continue;
            }
            Set<String> ancestors = topology.ancestorsOf(node.id());
            Set<String> declaredVars = upstreamSetVarKeys(ancestors, byId);
            // 只有祖先里有 interrupt，resume 才会往 state 注入 approved；审批之前引用它必然取到 null
            boolean approvedAvailable = ancestors.stream()
                    .map(byId::get)
                    .anyMatch(a -> a != null && DslConfigKeys.TYPE_INTERRUPT.equals(a.type()));
            for (String text : collectStrings(config(node))) {
                for (String path : PLACEHOLDER_SCANNER.scanPlaceholders(text)) {
                    if (!isReachable(path, node.id(), ancestors, byId, declaredVars, approvedAvailable)) {
                        errors.add("节点 " + node.id() + " 引用了上游不可达的变量 {{" + path
                                + "}}：只允许 input、上游节点输出 <上游节点id>" + WorkflowKeys.OUTPUT_SUFFIX
                                + "、上游 interrupt 的 " + WorkflowKeys.REVIEW_PREFIX + "<上游节点id>"
                                + "、上游 setvar 声明的变量名"
                                + "，或审批判决 " + WorkflowKeys.APPROVED + "（需存在 interrupt 上游）"
                                + "（前向引用运行期只会渲染成空串）");
                    }
                }
            }
        }
    }

    /** 规则 6：end 的 outputVariable 是裸键名、不被 {{}} 扫描覆盖，单独校验，否则 __final_output__ 静默为空。 */
    private void checkEndOutputVariables(List<NodeSpec> nodes, Map<String, NodeSpec> byId, Topology topology, List<String> errors) {
        for (NodeSpec node : nodes) {
            if (node == null || !TYPE_END.equals(node.type()) || !byId.containsKey(node.id())) {
                continue;
            }
            Object raw = config(node).get(CONFIG_OUTPUT_VARIABLE);
            String variable = raw == null ? "" : String.valueOf(raw).trim();
            String endId = node.id();
            if (variable.isEmpty()) {
                errors.add("节点 " + endId + " 是 end 节点但缺少 " + CONFIG_OUTPUT_VARIABLE + "，"
                        + WorkflowKeys.FINAL_OUTPUT + " 将恒为空串");
                continue;
            }
            Set<String> ancestors = topology.ancestorsOf(endId);
            Set<String> declaredVars = upstreamSetVarKeys(ancestors, byId);
            String head = variable.split("\\.")[0];
            boolean reachable = WorkflowKeys.INPUT.equals(head)
                    || declaredVars.contains(head)
                    || (head.endsWith(WorkflowKeys.OUTPUT_SUFFIX) && ancestors.contains(ownerOfOutputKey(head)));
            if (!reachable) {
                errors.add("节点 " + endId + " 的 " + CONFIG_OUTPUT_VARIABLE + " '" + variable
                        + "' 指向上游不可达的变量：必须是 input、上游节点的 <上游节点id>" + WorkflowKeys.OUTPUT_SUFFIX
                        + " 或上游 setvar 声明的变量名，否则 " + WorkflowKeys.FINAL_OUTPUT + " 会静默为空");
            }
        }
    }

    /** path 首段是否在该节点执行前就已存在于 state。 */
    private boolean isReachable(String path, String selfId, Set<String> ancestors,
                                Map<String, NodeSpec> byId, Set<String> declaredVars,
                                boolean approvedAvailable) {
        String head = path.split("\\.")[0];
        if (WorkflowKeys.INPUT.equals(head) || declaredVars.contains(head)) {
            return true;
        }
        // 审批判决是引擎注入的保留键（S11 要求 interrupt 后用 condition 判 approved 分流）
        if (WorkflowKeys.APPROVED.equals(head)) {
            return approvedAvailable;
        }
        if (head.endsWith(WorkflowKeys.OUTPUT_SUFFIX)) {
            String ownerId = ownerOfOutputKey(head);
            return !ownerId.isEmpty() && !ownerId.equals(selfId) && ancestors.contains(ownerId);
        }
        if (head.startsWith(WorkflowKeys.REVIEW_PREFIX)) {
            String gateId = head.substring(WorkflowKeys.REVIEW_PREFIX.length());
            NodeSpec gate = byId.get(gateId);
            return ancestors.contains(gateId) && gate != null && DslConfigKeys.TYPE_INTERRUPT.equals(gate.type());
        }
        return false;
    }

    /** 上游 setvar 节点 config.variables 声明的键，运行期由 SetVarNodeHandler 原样写进 state。 */
    private Set<String> upstreamSetVarKeys(Set<String> ancestors, Map<String, NodeSpec> byId) {
        Set<String> keys = new LinkedHashSet<>();
        for (String ancestorId : ancestors) {
            NodeSpec ancestor = byId.get(ancestorId);
            if (ancestor == null || !TYPE_SETVAR.equals(ancestor.type())) {
                continue;
            }
            if (config(ancestor).get(CONFIG_VARIABLES) instanceof Map<?, ?> variables) {
                variables.keySet().stream()
                        .filter(k -> k instanceof String)
                        .forEach(k -> keys.add(String.valueOf(k)));
            }
        }
        return keys;
    }

    /** 递归收集 config 里的字符串值：condition 的 conditions[].expression、llm 的 userPrompt 都嵌在容器里。 */
    private List<String> collectStrings(Object value) {
        List<String> texts = new ArrayList<>();
        collectStrings(value, texts);
        return texts;
    }

    private void collectStrings(Object value, List<String> out) {
        if (value instanceof String text) {
            out.add(text);
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(v -> collectStrings(v, out));
        } else if (value instanceof Iterable<?> iterable) {
            iterable.forEach(v -> collectStrings(v, out));
        } else if (value != null && value.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(value);
            for (int i = 0; i < length; i++) {
                collectStrings(java.lang.reflect.Array.get(value, i), out);
            }
        }
    }

    private static String ownerOfOutputKey(String head) {
        return head.substring(0, head.length() - WorkflowKeys.OUTPUT_SUFFIX.length());
    }

    private static Map<String, Object> config(NodeSpec node) {
        return node.config() == null ? Map.of() : node.config();
    }

    /** 邻接索引：反向 BFS 求祖先集合（不含自身），变量可达性与出边判定共用一次建图。 */
    private record Topology(Map<String, List<EdgeSpec>> outgoing, Map<String, List<EdgeSpec>> incoming) {

        Set<String> ancestorsOf(String nodeId) {
            Set<String> ancestors = new LinkedHashSet<>();
            Deque<String> queue = new ArrayDeque<>();
            incomingOf(nodeId).forEach(edge -> queue.add(edge.source()));
            while (!queue.isEmpty()) {
                String current = queue.poll();
                if (current == null || !ancestors.add(current)) {
                    continue;
                }
                incomingOf(current).forEach(edge -> queue.add(edge.source()));
            }
            // 自环会让自身混入祖先集合，前向引用校验必须把自身排除在外
            ancestors.remove(nodeId);
            return ancestors;
        }

        private List<EdgeSpec> incomingOf(String nodeId) {
            return incoming.getOrDefault(nodeId, List.of());
        }
    }
}
