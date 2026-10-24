package com.company.rag.common.security;

import com.company.rag.common.constant.SensitiveFields;

import java.util.List;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 敏感信息脱敏器（安全边界，非展示美化）。
 * <p>
 * 用于工具入参等"可能携带密钥、且会被落库或打进日志"的文本出口。设计约束三条：
 * <ol>
 *   <li><b>fail-closed</b>：任何规则内部异常 → 整串替换为 {@value #REDACTED}，绝不回退原文。</li>
 *   <li><b>只遮值不遮键</b>：审批人需要看到"这次调用带了 password 参数"才能判断是否放行，
 *       整条抹掉会让审批门失去意义。</li>
 *   <li><b>先脱敏后截断</b>：调用方若在脱敏前 substring，会把密钥切成不再命中特征规则的残片，
 *       等于既没脱敏也没删掉。</li>
 * </ol>
 * 能力边界：base64 编码、拆串拼接、非 {@code sk-} 前缀的自定义密钥无法靠特征识别，属已知不覆盖项。
 */
public final class SensitiveDataRedactor {

    /** 规则异常时的兜底串（fail-closed）。 */
    public static final String REDACTED = "[REDACTED]";

    private static final String MASK = "***";

    /** 敏感名正则分支：长名在前，避免被短名前缀抢先匹配。 */
    private static final String NAME_ALT = SensitiveFields.NAMES.stream()
            .sorted((a, b) -> b.length() - a.length())
            .map(Pattern::quote)
            .collect(Collectors.joining("|"));

    /** JSON 形态：{@code "password":"xxx"}。冒号形态只认引号值，避免误吞 {@code token: Bearer xx} 这类普通文本。 */
    private static final Pattern JSON_ENTRY = Pattern.compile(
            "\"(" + NAME_ALT + ")\"\\s*:\\s*\"[^\"]*\"", Pattern.CASE_INSENSITIVE);

    /** 等号形态：覆盖 {@code Map.toString()} 的 {@code {password=xxx}} 与命令行/SQL 的 {@code password='xxx'}。 */
    private static final Pattern KV_ENTRY = Pattern.compile(
            "\\b(" + NAME_ALT + ")\\s*=\\s*('[^']*'|\"[^\"]*\"|[^,;}\\s]+)", Pattern.CASE_INSENSITIVE);

    /** 通义/DashScope 风格密钥前缀。 */
    private static final Pattern SK_KEY = Pattern.compile("sk-[A-Za-z0-9]{8,}");

    /**
     * Bearer 令牌。字符类显式列举而非 {@code \S+}：后者会吞掉尾随逗号、引号等边界字符，
     * 把无关文本一起抹掉，影响审批人判断。
     */
    private static final Pattern BEARER_TOKEN =
            Pattern.compile("Bearer\\s+[A-Za-z0-9\\-._~+/]{8,}");

    /** 生产使用的规则链，顺序无副作用（各规则作用于不相交的片段）。 */
    private static final List<UnaryOperator<String>> RULES = List.of(
            s -> JSON_ENTRY.matcher(s).replaceAll("\"$1\":\"" + MASK + "\""),
            s -> KV_ENTRY.matcher(s).replaceAll("$1=" + MASK),
            s -> SK_KEY.matcher(s).replaceAll(MASK),
            s -> BEARER_TOKEN.matcher(s).replaceAll("Bearer " + MASK)
    );

    private SensitiveDataRedactor() {
    }

    /**
     * 无条件脱敏。入参为 null 时返回 null（无内容即无泄露）。
     */
    public static String redact(String raw) {
        return redact(raw, RULES);
    }

    /**
     * 规则链可注入的重载，供单测构造"规则内部抛异常"的场景验证 fail-closed。
     */
    public static String redact(String raw, List<UnaryOperator<String>> rules) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        try {
            String result = raw;
            for (UnaryOperator<String> rule : rules) {
                result = rule.apply(result);
            }
            return result;
        } catch (RuntimeException e) {
            return REDACTED;
        }
    }
}
