package com.company.rag.workflow.dsl.handler;

import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.NodeSpecHandler;
import com.company.rag.workflow.dsl.VariableBoundEvaluationContext;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.Expression;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * condition 节点：按序求值 config.conditions[].expression，首个 true 走 case_i，全 false 走 else。
 * 输出 {"_route_&lt;nodeId&gt;": "case_i"|"else"} —— 值是 handle，不是目标节点 id（设计 §3.3.2）。
 *
 * <p>表达式求值必须把 {{path}} 绑定为 SpEL <b>变量</b>（#v0 形态）而不是文本替换：
 * 文本替换会把 List 变成 "a, b"，{{kb_1_output}}.size() 随之失真（设计 §3.3.3）。</p>
 */
@Slf4j
@Component
public class ConditionNodeHandler implements NodeSpecHandler {

    private static final String CONFIG_CONDITIONS = "conditions";
    private static final String CONFIG_EXPRESSION = "expression";
    private static final String HANDLE_ELSE = "else";
    private static final String HANDLE_CASE_PREFIX = "case_";

    private final SpelExpressionParser parser = new SpelExpressionParser();

    @Override
    public String type() {
        return "condition";
    }

    @Override
    public NodeAction compile(NodeSpec spec, HandlerContext ctx) {
        List<String> expressions = extractConditions(spec);
        return ctx.wrap(spec, state -> {
            // path → 变量名（v0/v1/...）的稳定映射，每节点每表达式各算一次，保证同一 path 复用同一变量
            Map<String, String> pathToVar = new LinkedHashMap<>();
            Map<String, Object> vars = new LinkedHashMap<>();
            for (int i = 0; i < expressions.size(); i++) {
                String spel = bind(expressions.get(i), state, ctx, pathToVar, vars);
                EvaluationContext ec = new VariableBoundEvaluationContext(vars);
                try {
                    Expression exp = parser.parseExpression(spel);
                    if (Boolean.TRUE.equals(exp.getValue(ec, Boolean.class))) {
                        return Map.of(WorkflowKeys.ROUTE_PREFIX + spec.id(), HANDLE_CASE_PREFIX + i);
                    }
                } catch (Exception e) {
                    if (VariableBoundEvaluationContext.isSandboxDenial(e)) {
                        // 沙箱拒绝（T/new/@bean）必须 fail-closed：静默走 else 会让恶意 DSL
                        // 把「探测是否被沙箱拦截」变成稳定的分支信号（设计 §3.3.3 / 安全红线）
                        log.error("[condition:{}] 表达式命中沙箱红线，终止实例 | expr={} | err={}",
                                spec.id(), spel, e.toString());
                        throw new IllegalStateException(
                                "condition 表达式包含被禁止的类型引用/构造器/bean 引用: " + spel, e);
                    }
                    // 普通求值失败（null 上调方法、路径缺失等）按 false 继续下一分支，绝不抛穿整图
                    log.warn("[condition:{}] 表达式求值失败按 false 处理 | expr={} | err={}",
                            spec.id(), spel, e.toString());
                }
            }
            return Map.of(WorkflowKeys.ROUTE_PREFIX + spec.id(), HANDLE_ELSE);
        });
    }

    /** Jackson 反序列化后的 config.conditions；缺失/非法形态返回空列表（空 = 恒走 else，由校验器在保存期拦截） */
    private List<String> extractConditions(NodeSpec spec) {
        Object raw = spec.config() == null ? null : spec.config().get(CONFIG_CONDITIONS);
        List<String> expressions = new ArrayList<>();
        if (!(raw instanceof List<?> list)) {
            return expressions;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> map && map.get(CONFIG_EXPRESSION) instanceof String expr) {
                expressions.add(expr);
            }
        }
        return expressions;
    }

    /** {{path}} → #vN，并把 path 的<b>原始类型</b>值（可 null）绑到 vN 上 */
    private String bind(String expression, Map<String, Object> state, HandlerContext ctx,
                        Map<String, String> pathToVar, Map<String, Object> vars) {
        String spel = expression;
        for (String path : ctx.resolver().scanPlaceholders(expression)) {
            String varName = pathToVar.computeIfAbsent(path, p -> "v" + pathToVar.size());
            vars.putIfAbsent(varName, ctx.resolver().resolveValue(state, path));
            spel = spel.replaceAll("\\{\\{\\s*" + java.util.regex.Pattern.quote(path) + "\\s*}}", "#" + varName);
        }
        return spel;
    }
}
