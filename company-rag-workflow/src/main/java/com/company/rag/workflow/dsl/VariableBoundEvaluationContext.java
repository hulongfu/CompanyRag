package com.company.rag.workflow.dsl;

import org.springframework.core.convert.TypeDescriptor;
import org.springframework.expression.AccessException;
import org.springframework.expression.BeanResolver;
import org.springframework.expression.ConstructorResolver;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.IndexAccessor;
import org.springframework.expression.MethodExecutor;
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

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
 * .withMethodResolvers(...)}。但 {@code DataBindingMethodResolver} 只挡 static 方法、
 * <b>不挡实例变更方法</b>（实测 {@code #v0.clear()} / {@code #v0.add('c')} 会被放行并真的改掉
 * state 里的 List），而 condition 语义是「求值」不是「改状态」，一旦篡改会污染同实例后续节点
 * 与 checkpoint。因此这里用 {@link ReadOnlyMethodResolver} 拦掉集合/Map 的变更方法名。</p>
 *
 * <p>为什么自建而不是直接用 {@code SimpleEvaluationContext}：它签名上有 {@code setVariable}
 * 但运行期明确拒绝命名变量（Spring 有意不支持），而 condition 必须把 {@code {{path}}} 绑定为
 * 变量以保住原始类型（文本替换会把 List 变成 "a, b"）。因此本类唯一比裸
 * {@code SimpleEvaluationContext} 多出来的能力就是 {@link #lookupVariable(String)}。</p>
 */
public final class VariableBoundEvaluationContext implements EvaluationContext {

    /**
     * 沙箱拒绝的三类错误码：{@code T(...)} 类型引用、{@code new} 构造器、{@code @bean} 引用。
     * 本上下文下构造器解析器恒为空，故 CONSTRUCTOR_NOT_FOUND 只可能来自 new 尝试；
     * TYPE_NOT_FOUND 只可能来自 T(...)（普通属性/变量缺失报的是 EL1007/EL1008，不在此列）。
     */
    private static final Set<SpelMessage> SANDBOX_DENIALS = Set.of(
            SpelMessage.TYPE_NOT_FOUND,
            SpelMessage.CONSTRUCTOR_NOT_FOUND,
            SpelMessage.NO_BEAN_RESOLVER_REGISTERED);

    /**
     * 是否命中沙箱逃逸通道（T/new/@bean 被拒）。condition 据此区分
     * 「普通求值失败（按 false 继续）」与「沙箱拒绝（fail-closed 终止实例）」，
     * 避免恶意 DSL 靠求值异常稳定命中 else 分支。
     */
    public static boolean isSandboxDenial(Throwable t) {
        for (Throwable c = t; c != null && c.getCause() != c; c = c.getCause()) {
            if (c instanceof SpelEvaluationException e && SANDBOX_DENIALS.contains(e.getMessageCode())) {
                return true;
            }
        }
        return false;
    }

    private final SimpleEvaluationContext delegate;
    private final Map<String, Object> variables;

    public VariableBoundEvaluationContext(Map<String, Object> variables) {
        this.delegate = SimpleEvaluationContext.forReadOnlyDataBinding()
                .withMethodResolvers(new ReadOnlyMethodResolver())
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

    /**
     * 拒绝集合/Map 的变更方法，其余委托 {@code DataBindingMethodResolver.forInstanceMethodInvocation()}
     * （它本身只挡 static 方法）。返回 null 即「本解析器不认领」，SpEL 最终报 EL1004E 方法找不到，
     * 由 condition 按 false 处理。
     */
    private static final class ReadOnlyMethodResolver implements MethodResolver {

        private final MethodResolver delegate = DataBindingMethodResolver.forInstanceMethodInvocation();

        private static final Set<String> MUTATING_METHODS = Set.of(
                "add", "addAll", "remove", "removeAll", "removeIf", "removeRange", "retainAll", "clear",
                "set", "sort", "push", "pop", "offer", "poll",
                "addFirst", "addLast", "offerFirst", "offerLast", "pollFirst", "pollLast",
                "put", "putAll", "putIfAbsent", "merge", "compute", "computeIfAbsent", "computeIfPresent",
                "replace", "replaceAll");

        @Override
        public MethodExecutor resolve(EvaluationContext context, Object target, String name,
                                      List<TypeDescriptor> arguments) throws AccessException {
            // 只对 Collection/Map 目标按名字拦截：String.replaceAll 这类不可变类型上的同名方法不受影响；
            // subList(x,y).clear() 这类链式变更同样被挡（返回值仍是 List）
            if ((target instanceof Collection || target instanceof Map) && MUTATING_METHODS.contains(name)) {
                return null;
            }
            return delegate.resolve(context, target, name, arguments);
        }
    }
}
