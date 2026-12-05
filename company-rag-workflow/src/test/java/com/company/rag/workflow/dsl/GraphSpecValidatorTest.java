package com.company.rag.workflow.dsl;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 校验器是 handle→target 路由语义下「分支不会静默丢失」的唯一保证（设计 §3.3.5），
 * 每个拒绝项都必须独立可测，错误信息必须带节点 id。
 */
class GraphSpecValidatorTest {

    private final GraphSpecValidator validator = new GraphSpecValidator(Set.of(
            "start", "end", "interrupt", "llm", "condition", "http", "template", "setvar",
            "knowledge", "tool", "agent"));

    private static NodeSpec n(String id, String type, Map<String, Object> config) {
        return new NodeSpec(id, type, id, config == null ? Map.of() : config);
    }
    private static EdgeSpec e(String source, String target, String handle) {
        return new EdgeSpec(source + "->" + target, source, target, handle);
    }

    private List<String> errors(List<NodeSpec> nodes, List<EdgeSpec> edges) {
        return validator.validate(new GraphSpec(nodes, edges));
    }

    @Test
    void validSerialGraphPasses() {
        assertThat(errors(List.of(
                n("start_1", "start", null), n("llm_1", "llm", null), n("end_1", "end", Map.of("outputVariable", "llm_1_output"))),
                List.of(e("start_1", "llm_1", null), e("llm_1", "end_1", null)))).isEmpty();
    }

    @Test
    void missingStartRejected() {
        assertThat(errors(List.of(n("end_1", "end", Map.of("outputVariable", "x"))), List.of())).isNotEmpty();
    }

    @Test
    void multipleStartRejected() {
        assertThat(errors(List.of(n("s1", "start", null), n("s2", "start", null),
                n("end_1", "end", Map.of("outputVariable", "x"))),
                List.of(e("s1", "end_1", null), e("s2", "end_1", null)))).isNotEmpty();
    }

    @Test
    void noEndRejected() {
        assertThat(errors(List.of(n("s1", "start", null), n("a", "llm", null)),
                List.of(e("s1", "a", null), e("a", "s1", null)))).isNotEmpty();
    }

    @Test
    void danglingEdgeAndOrphanNodeRejected() {
        assertThat(errors(List.of(n("s1", "start", null), n("end_1", "end", Map.of("outputVariable", "x")),
                n("orphan", "llm", null)),
                List.of(e("s1", "ghost", null), e("s1", "end_1", null)))).hasSizeGreaterThanOrEqualTo(2);
    }

    @Test
    void unknownTypeRejected() {
        assertThat(errors(List.of(n("s1", "start", null), n("x", "quantum", null),
                n("end_1", "end", Map.of("outputVariable", "x_output"))),
                List.of(e("s1", "x", null), e("x", "end_1", null))))
                .anySatisfy(msg -> assertThat(msg).contains("x").contains("quantum"));
    }

    @Test
    void interruptWithoutApproverRoleRejected() {
        assertThat(errors(List.of(n("s1", "start", null), n("g", "interrupt", Map.of("note", "n")),
                n("end_1", "end", Map.of("outputVariable", "g_output"))),
                List.of(e("s1", "g", null), e("g", "end_1", null))))
                .anySatisfy(msg -> assertThat(msg).contains("g").contains("approverRole"));
    }

    /** 只配分组：分组方案下的正常形态，必须通过（spec §4.2 规则 3 改写） */
    @Test
    void interruptWithApproverGroupOnlyPasses() {
        assertThat(errors(List.of(
                n("start_1", "start", null),
                n("g", "interrupt", Map.of("approverGroup", 7)),
                n("end_1", "end", Map.of("outputVariable", "g_output"))),
                List.of(e("start_1", "g", null), e("g", "end_1", null)))).isEmpty();
    }

    /** 只配角色：回归锁，存量定义与内置图行为不得因新规则被打破 */
    @Test
    void interruptWithApproverRoleOnlyStillPasses() {
        assertThat(errors(List.of(
                n("start_1", "start", null),
                n("g", "interrupt", Map.of("approverRole", "manager")),
                n("end_1", "end", Map.of("outputVariable", "g_output"))),
                List.of(e("start_1", "g", null), e("g", "end_1", null)))).isEmpty();
    }

    /** 两个都不配：approver_role 可空后，这一档从「被 NOT NULL 挡住」变成「必须靠校验器挡住」 */
    @Test
    void interruptWithoutAnyTargetRejected() {
        assertThat(errors(List.of(
                n("start_1", "start", null),
                n("g", "interrupt", Map.of("note", "只写了备注")),
                n("end_1", "end", Map.of("outputVariable", "g_output"))),
                List.of(e("start_1", "g", null), e("g", "end_1", null))))
                .anySatisfy(msg -> assertThat(msg).contains("g").contains("approverGroup"));
    }

    /** 两个都配：对应 V12 的 chk_wf_appr_target，保存期即拦截，不留到建单期撞约束 */
    @Test
    void interruptWithBothTargetsRejected() {
        assertThat(errors(List.of(
                n("start_1", "start", null),
                n("g", "interrupt", Map.of("approverRole", "manager", "approverGroup", 7)),
                n("end_1", "end", Map.of("outputVariable", "g_output"))),
                List.of(e("start_1", "g", null), e("g", "end_1", null))))
                .anySatisfy(msg -> assertThat(msg).contains("g"));
    }

    /** 空串与空白同样算「没配」：否则 config 里一个空字符串就能绕过 fail-closed 意图 */
    @Test
    void interruptWithBlankTargetsRejected() {
        assertThat(errors(List.of(
                n("start_1", "start", null),
                n("g", "interrupt", Map.of("approverRole", "   ")),
                n("end_1", "end", Map.of("outputVariable", "g_output"))),
                List.of(e("start_1", "g", null), e("g", "end_1", null))))
                .anySatisfy(msg -> assertThat(msg).contains("g").contains("approverGroup"));
    }

    @Test
    void forwardVariableReferenceRejected() {
        // llm_1 引用了下游 kb_1 的输出 → 前向引用拒绝
        assertThat(errors(List.of(n("s1", "start", null),
                n("llm_1", "llm", Map.of("userPrompt", "看{{kb_1_output}}")),
                n("kb_1", "knowledge", Map.of("query", "q")),
                n("end_1", "end", Map.of("outputVariable", "kb_1_output"))),
                List.of(e("s1", "llm_1", null), e("llm_1", "kb_1", null), e("kb_1", "end_1", null))))
                .anySatisfy(msg -> assertThat(msg).contains("llm_1").contains("kb_1_output"));
    }

    @Test
    void endOutputVariableMustBeUpstream() {
        // outputVariable 指向下游节点输出 → 拒绝（否则 __final_output__ 静默为空）
        assertThat(errors(List.of(n("s1", "start", null),
                n("a", "llm", null), n("b", "llm", null),
                n("end_1", "end", Map.of("outputVariable", "b_output"))),
                List.of(e("s1", "a", null), e("a", "end_1", null), e("end_1", "b", null))))
                .isNotEmpty();
        // 指向上游 setvar 声明的变量名 → 通过
        assertThat(errors(List.of(n("s1", "start", null),
                n("sv", "setvar", Map.of("variables", Map.of("greeting", "hi"))),
                n("end_1", "end", Map.of("outputVariable", "greeting"))),
                List.of(e("s1", "sv", null), e("sv", "end_1", null)))).isEmpty();
    }

    @Test
    void unconditionalFanOutRejected() {
        assertThat(errors(List.of(n("s1", "start", null), n("a", "llm", null), n("b", "llm", null),
                n("end_1", "end", Map.of("outputVariable", "a_output"))),
                List.of(e("s1", "a", null), e("s1", "b", null), e("a", "end_1", null), e("b", "end_1", null))))
                .anySatisfy(msg -> assertThat(msg).contains("s1"));
    }

    @Test
    void mixedHandleEdgesRejected() {
        assertThat(errors(List.of(n("s1", "start", null), n("c", "condition", Map.of("conditions", List.of(Map.of("expression", "true"))))),
                List.of(e("s1", "c", null), e("c", "s1", "case_0"), e("c", "s1", null))))
                .anySatisfy(msg -> assertThat(msg).contains("c"));
    }

    @Test
    void nonConditionNodeWithMultipleOutEdgesRejected() {
        assertThat(errors(List.of(n("s1", "start", null), n("l", "llm", null),
                n("end_1", "end", Map.of("outputVariable", "l_output"))),
                List.of(e("s1", "l", null), e("l", "end_1", "case_0"), e("l", "end_1", "else"))))
                .anySatisfy(msg -> assertThat(msg).contains("l"));
    }

    @Test
    void conditionHandleSetMustBeExactlyCasesPlusElse() {
        List<NodeSpec> nodes = List.of(n("s1", "start", null),
                // 表达式占位符必须写成合法的上游引用（input.*），否则「正确形态」本身就会被变量校验拦下
                n("c", "condition", Map.of("conditions", List.of(Map.of("expression", "{{input.x}}"), Map.of("expression", "{{input.y}}")))),
                n("a", "llm", null), n("b", "llm", null), n("d", "llm", null),
                n("end_1", "end", Map.of("outputVariable", "a_output")));
        // 少 else
        assertThat(errors(nodes, List.of(e("s1", "c", null), e("c", "a", "case_0"), e("c", "b", "case_1"),
                e("a", "end_1", null), e("b", "end_1", null), e("d", "end_1", null)))).isNotEmpty();
        // 重复 handle
        assertThat(errors(nodes, List.of(e("s1", "c", null), e("c", "a", "case_0"), e("c", "b", "case_0"),
                e("c", "d", "else"), e("a", "end_1", null), e("b", "end_1", null), e("d", "end_1", null)))).isNotEmpty();
        // 正确形态（2 case + else）
        assertThat(errors(nodes, List.of(e("s1", "c", null), e("c", "a", "case_0"), e("c", "b", "case_1"),
                e("c", "d", "else"), e("a", "end_1", null), e("b", "end_1", null), e("d", "end_1", null))))
                .filteredOn(msg -> msg.contains("c")).isEmpty();
    }

    @Test
    void approvedReferenceAllowedWhenInterruptIsUpstream() {
        // S11 硬约束要求 interrupt 之后用 condition 判 approved 分流，该写法必须能通过保存期校验
        assertThat(errors(List.of(
                n("s1", "start", null),
                n("g", "interrupt", Map.of("approverRole", "manager")),
                n("c", "condition", Map.of("conditions", List.of(Map.of("expression", "{{approved}}")))),
                n("end_1", "end", Map.of("outputVariable", "g_output"))),
                List.of(e("s1", "g", null), e("g", "c", null), e("c", "end_1", "case_0"), e("c", "end_1", "else"))))
                .isEmpty();
    }

    @Test
    void approvedReferenceRejectedWithoutInterruptUpstream() {
        // 审批之前 approved 尚未注入，引用它运行期只会渲染成空串 → 保存期拒绝
        assertThat(errors(List.of(n("s1", "start", null),
                n("l", "llm", Map.of("userPrompt", "判决{{approved}}")),
                n("end_1", "end", Map.of("outputVariable", "l_output"))),
                List.of(e("s1", "l", null), e("l", "end_1", null))))
                .anySatisfy(msg -> assertThat(msg).contains("l").contains("approved"));
    }
}
