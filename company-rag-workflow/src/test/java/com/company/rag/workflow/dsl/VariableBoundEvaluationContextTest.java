package com.company.rag.workflow.dsl;

import org.junit.jupiter.api.Test;
import org.springframework.expression.spel.standard.SpelExpressionParser;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SpEL 沙箱边界测试：condition 表达式来自租户 DSL，等同不可信输入。
 * 逃逸通道必须求值失败；condition 示例依赖的只读能力必须放行。
 */
class VariableBoundEvaluationContextTest {

    private final SpelExpressionParser parser = new SpelExpressionParser();

    private Object eval(String expression, Map<String, Object> vars) {
        return parser.parseExpression(expression).getValue(new VariableBoundEvaluationContext(vars));
    }

    private Map<String, Object> varsWith(List<String> list) {
        Map<String, Object> vars = new HashMap<>();
        vars.put("v0", list);
        return vars;
    }

    @Test
    void typeReferenceNewInstanceAndBeanAreRejected() {
        Map<String, Object> vars = varsWith(List.of("a"));
        assertThatThrownBy(() -> eval("T(java.lang.Runtime).getRuntime()", vars))
                .hasMessageContaining("java.lang.Runtime");
        assertThatThrownBy(() -> eval("new java.lang.ProcessBuilder('calc')", vars))
                .hasMessageContaining("Constructor");
        assertThatThrownBy(() -> eval("@someBean.exec('calc')", vars))
                .hasMessageContaining("bean resolver");
    }

    @Test
    void classPropertyChainIsRejected() {
        // 历史 SpEL 利用面：.class → ClassLoader → forName 拿任意类
        Map<String, Object> vars = varsWith(List.of("a"));
        assertThatThrownBy(() -> eval("#v0.class.classLoader", vars)).hasMessageContaining("class");
        assertThatThrownBy(() -> eval("#v0.getClass().forName('java.lang.Runtime')", vars))
                .hasMessageContaining("getClass");
    }

    @Test
    void readMethodsRequiredByConditionExamplesWork() {
        assertThat(eval("#v0.size() > 1", varsWith(new ArrayList<>(List.of("a", "b"))))).isEqualTo(true);
        assertThat(eval("#v0.get(0)", varsWith(new ArrayList<>(List.of("a", "b"))))).isEqualTo("a");
        assertThat(eval("#v0.isEmpty()", varsWith(new ArrayList<String>()))).isEqualTo(true);
        // 字符串上的 replaceAll 是不可变语义，不能被变更方法名单误伤
        assertThat(eval("'a-b'.replaceAll('-','_')", varsWith(List.of("a")))).isEqualTo("a_b");
    }

    @Test
    void mutatingMethodsOnCollectionsAreRejectedAndStateUntouched() {
        List<String> list = new ArrayList<>(List.of("a", "b"));
        Map<String, Object> vars = varsWith(list);
        assertThatThrownBy(() -> eval("#v0.clear() == null", vars)).hasMessageContaining("clear");
        assertThatThrownBy(() -> eval("#v0.add('c')", vars)).hasMessageContaining("add");
        assertThatThrownBy(() -> eval("#v0.subList(0,1).clear() == null", vars)).hasMessageContaining("clear");
        // condition 语义是求值不是改状态：篡改会污染同实例后续节点与 checkpoint
        assertThat(list).containsExactly("a", "b");
    }
}
