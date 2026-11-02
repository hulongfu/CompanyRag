package com.company.rag.workflow.dsl.handler;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.company.rag.tenant.context.TenantContextSnapshot;
import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.VariableResolver;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.junit.jupiter.api.Test;
import org.springframework.expression.spel.SpelEvaluationException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 决定性测试：condition 必须把 {{path}} 绑定为 SpEL <b>变量</b>（#vN）而不是文本替换。
 * 若走文本替换，List 会被 toString 成 "a, b"，{@code {{kb_1_output}}.size() > 1} 立刻失真为
 * 字符串长度 5 &gt; 1（本测试断言 case_0 之外的分支语义即失效）。
 */
class ConditionNodeHandlerTest {

    private final ConditionNodeHandler handler = new ConditionNodeHandler();
    private final HandlerContext ctx = new HandlerContext(new VariableResolver());

    private Map<String, Object> route(NodeSpec spec, Map<String, Object> state) throws Exception {
        NodeAction action = handler.compile(spec, ctx);
        Map<String, Object> full = new HashMap<>(state);
        full.put(WorkflowKeys.TENANT_CONTEXT, TenantContextSnapshot.of(1L, "tenant_1"));
        return action.apply(new OverAllState(full));
    }

    private NodeSpec conditionNode(String id, List<Map<String, Object>> conditions) {
        return new NodeSpec(id, "condition", "分支", Map.of("conditions", conditions));
    }

    private Map<String, Object> stateWithKb(List<String> chunks) {
        Map<String, Object> state = new HashMap<>();
        state.put("kb_1_output", chunks);
        state.put("input", Map.of("score", 90));
        return state;
    }

    @Test
    void keepsListSemanticsSoSizeMethodWorks() throws Exception {
        Map<String, Object> out = route(
                conditionNode("cond_1", List.of(Map.of("expression", "{{kb_1_output}}.size() > 1"))),
                stateWithKb(List.of("a", "b")));
        // 输出键必须是 _route_<nodeId>，值是 handle（case_i/else），不是目标节点 id
        assertThat(out).containsExactly(Map.entry(WorkflowKeys.ROUTE_PREFIX + "cond_1", "case_0"));
    }

    @Test
    void listSizeBelowThresholdGoesElse() throws Exception {
        Map<String, Object> out = route(
                conditionNode("cond_1", List.of(Map.of("expression", "{{kb_1_output}}.size() > 1"))),
                stateWithKb(List.of("a")));
        // 单元素 List：文本替换后 "a".size() 不存在或长度失真，这里必须是 else
        assertThat(out).containsEntry(WorkflowKeys.ROUTE_PREFIX + "cond_1", "else");
    }

    @Test
    void firstTrueWins() throws Exception {
        Map<String, Object> out = route(
                conditionNode("cond_1", List.of(
                        Map.of("expression", "{{kb_1_output}}.size() > 0"),
                        Map.of("expression", "{{kb_1_output}}.size() > 1"))),
                stateWithKb(List.of("a", "b")));
        assertThat(out).containsEntry(WorkflowKeys.ROUTE_PREFIX + "cond_1", "case_0");
    }

    @Test
    void secondTrueWinsWhenFirstFalse() throws Exception {
        Map<String, Object> out = route(
                conditionNode("cond_1", List.of(
                        Map.of("expression", "{{input.score}} < 50"),
                        Map.of("expression", "{{input.score}} > 80"))),
                stateWithKb(List.of("a")));
        assertThat(out).containsEntry(WorkflowKeys.ROUTE_PREFIX + "cond_1", "case_1");
    }

    @Test
    void allFalseGoesElse() throws Exception {
        Map<String, Object> out = route(
                conditionNode("cond_1", List.of(
                        Map.of("expression", "{{input.score}} < 10"),
                        Map.of("expression", "{{input.score}} > 1000"))),
                stateWithKb(List.of("a")));
        assertThat(out).containsEntry(WorkflowKeys.ROUTE_PREFIX + "cond_1", "else");
    }

    @Test
    void evaluationFailureIsTreatedAsFalse() throws Exception {
        // missing_output 解析为 null → null.size() 抛 → 按 false 处理，绝不抛穿整图
        Map<String, Object> out = route(
                conditionNode("cond_1", List.of(Map.of("expression", "{{missing_output}}.size() > 0"))),
                stateWithKb(List.of("a")));
        assertThat(out).containsEntry(WorkflowKeys.ROUTE_PREFIX + "cond_1", "else");
    }

    @Test
    void missingConditionsGoElse() throws Exception {
        Map<String, Object> out = route(new NodeSpec("cond_1", "condition", "分支", Map.of()), stateWithKb(List.of()));
        assertThat(out).containsEntry(WorkflowKeys.ROUTE_PREFIX + "cond_1", "else");
    }

    @Test
    void sandboxDenialsFailClosedInsteadOfFallingToElse() {
        // 安全红线：DSL 由租户提供，等同用户输入。T(...)/new/@bean 被沙箱拒绝时
        // 必须抛穿（实例 FAILED），不能静默走 else —— 否则「探测沙箱」本身就是可用的分支信号
        Map<String, Object> state = stateWithKb(List.of("a"));
        assertThatThrownBy(() -> route(conditionNode("cond_1", List.of(
                Map.of("expression", "T(java.lang.Runtime).getRuntime().exec('calc') == null"))), state))
                .hasMessageContaining("被禁止").getRootCause()
                .isInstanceOf(SpelEvaluationException.class);
        assertThatThrownBy(() -> route(conditionNode("cond_2", List.of(
                Map.of("expression", "new java.io.File('/etc/passwd').exists()"))), state))
                .hasMessageContaining("被禁止");
        assertThatThrownBy(() -> route(conditionNode("cond_3", List.of(
                Map.of("expression", "@runtimeBean.exec('calc') == null"))), state))
                .hasMessageContaining("被禁止");
    }

    @Test
    void sandboxDenialDoesNotLeakIntoNormalEvaluationFailures() throws Exception {
        // 普通求值失败（变量缺失）与沙箱拒绝必须区分：前者仍按 false 走 else
        Map<String, Object> out = route(
                conditionNode("cond_1", List.of(Map.of("expression", "{{missing}} > 0"))),
                stateWithKb(List.of("a")));
        assertThat(out).containsEntry(WorkflowKeys.ROUTE_PREFIX + "cond_1", "else");
    }
}
