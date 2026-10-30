package com.company.rag.workflow.dsl;

import org.springframework.expression.BeanResolver;
import org.springframework.expression.ConstructorResolver;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.IndexAccessor;
import org.springframework.expression.MethodResolver;
import org.springframework.expression.OperatorOverloader;
import org.springframework.expression.PropertyAccessor;
import org.springframework.expression.TypeComparator;
import org.springframework.expression.TypeConverter;
import org.springframework.expression.TypeLocator;
import org.springframework.expression.TypedValue;
import org.springframework.expression.spel.SpelEvaluationException;
import org.springframework.expression.spel.SpelMessage;
import org.springframework.expression.spel.support.DataBindingMethodResolver;
import org.springframework.expression.spel.support.SimpleEvaluationContext;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 只读 + 变量绑定的 SpEL 上下文（计划 F18）。
 *
 * <p><b>安全红线</b>：condition 的表达式来自租户 DSL，等同用户输入，因此 {@code T(...)}（静态类型）、
 * {@code new X(...)}（构造器）、{@code @bean}（bean 引用）三条逃逸通道必须全部封死 ——
 * 否则一条 DSL 就能在服务器上执行任意代码。本类的 {@link #getTypeLocator()} 直接抛
 * {@link SpelEvaluationException}（6.2.5 的 {@code TypeLocator} 接口<b>没有</b> NILL 常量，实测确认），
 * {@link #getConstructorResolvers()} 返回空列表，{@link #getBeanResolver()} 返回 null。</p>
 *
 * <p>同时必须放行「属性读取 + 集合实例方法调用」，否则 {@code {{kb_1_output}}.size() > 1}
 * 这类条件示例全部失效，故委托 {@code SimpleEvaluationContext.forReadOnlyDataBinding()
 * .withMethodResolvers(DataBindingMethodResolver.forInstanceMethodInvocation())}。</p>
 *
 * <p>为什么自建而不是直接用 {@code SimpleEvaluationContext}：它签名上有 {@code setVariable}
 * 但运行期明确拒绝命名变量（Spring 有意不支持），而 condition 必须把 {@code {{path}}} 绑定为
 * 变量以保住原始类型（文本替换会把 List 变成 "a, b"）。因此本类唯一比裸
 * {@code SimpleEvaluationContext} 多出来的能力就是 {@link #lookupVariable(String)}。</p>
 */
public final class VariableBoundEvaluationContext implements EvaluationContext {

    private final SimpleEvaluationContext delegate;
    private final Map<String, Object> variables;

    public VariableBoundEvaluationContext(Map<String, Object> variables) {
        this.delegate = SimpleEvaluationContext.forReadOnlyDataBinding()
                .withMethodResolvers(DataBindingMethodResolver.forInstanceMethodInvocation())
                .build();
        // 变量值可为 null（区分「路径缺失」与「值为 null」无意义），LinkedHashMap 允许 null 值
        this.variables = variables == null ? Map.of() : new LinkedHashMap<>(variables);
    }

    @Override
    public TypedValue getRootObject() {
        return delegate.getRootObject();
    }

    @Override
    public List<PropertyAccessor> getPropertyAccessors() {
        return delegate.getPropertyAccessors();
    }

    @Override
    public List<IndexAccessor> getIndexAccessors() {
        return delegate.getIndexAccessors();
    }

    /** 禁 {@code new}：无构造器解析器，SpEL 求值期直接报「0 个匹配构造器」 */
    @Override
    public List<ConstructorResolver> getConstructorResolvers() {
        return List.of();
    }

    @Override
    public List<MethodResolver> getMethodResolvers() {
        return delegate.getMethodResolvers();
    }

    /** 禁 bean 引用（{@code @beanName}）：无 BeanResolver */
    @Override
    public BeanResolver getBeanResolver() {
        return null;
    }

    /** 禁 {@code T(...)}：任何类型引用按「类型未找到」拒绝 */
    @Override
    public TypeLocator getTypeLocator() {
        return typeName -> {
            throw new SpelEvaluationException(SpelMessage.TYPE_NOT_FOUND, typeName);
        };
    }

    @Override
    public TypeConverter getTypeConverter() {
        return delegate.getTypeConverter();
    }

    @Override
    public TypeComparator getTypeComparator() {
        return delegate.getTypeComparator();
    }

    @Override
    public OperatorOverloader getOperatorOverloader() {
        return delegate.getOperatorOverloader();
    }

    /** 只读上下文：写变量（含 {@code #var = ...} 赋值）一律拒绝 */
    @Override
    public void setVariable(String name, Object value) {
        throw new UnsupportedOperationException(
                "condition 表达式上下文只读，禁止写变量：" + name);
    }

    /** 本类唯一新增能力：把 DSL 变量按名字交给 SpEL（{@code #v0} 形态） */
    @Override
    public Object lookupVariable(String name) {
        return variables.get(name);
    }

    /** 只读上下文：让 SpEL 在赋值语法处给出明确的「不支持赋值」错误，而不是走到 setVariable 才炸 */
    @Override
    public boolean isAssignmentEnabled() {
        return false;
    }
}
