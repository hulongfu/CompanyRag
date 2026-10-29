package com.company.rag.workflow.dsl;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {{path}} 变量解析。两个入口语义不同，缺一不可（设计 §3.3.3）：
 * <ul>
 *   <li>{@link #resolveText} —— llm/template 用，渲染为字符串，缺失变量渲染为空串；</li>
 *   <li>{@link #resolveValue} —— condition 用，返回<b>原始类型对象</b>（List/Map/Number/Boolean），
 *       绝不做 toString，否则 {{list}}.size() 变成字符串长度。</li>
 * </ul>
 * 路径形态：{@code input.topic}、{@code kb_1_output}、{@code kb_1_output.0}（List 下标）、
 * {@code review_gate_1}；解析不到即 null，不抛。
 */
@Component
public class VariableResolver {

    /** 占位符：{{ 允许两侧空白，路径允许单词字符/点/中划线/下标数字 */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([\\w.\\-]+)\\s*}}");

    public List<String> scanPlaceholders(String text) {
        List<String> paths = new ArrayList<>();
        if (text == null) {
            return paths;
        }
        Matcher m = PLACEHOLDER.matcher(text);
        while (m.find()) {
            paths.add(m.group(1));
        }
        return paths;
    }

    public String resolveText(Map<String, Object> state, String text) {
        if (text == null) {
            return null;
        }
        Matcher m = PLACEHOLDER.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            Object v = resolveValue(state, m.group(1));
            m.appendReplacement(sb, Matcher.quoteReplacement(v == null ? "" : String.valueOf(v)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 按点分路径从 state 取值：第一段是 state 键，后续段对 Map 取键、对 List 取数字下标。 */
    public Object resolveValue(Map<String, Object> state, String path) {
        if (state == null || path == null || path.isBlank()) {
            return null;
        }
        String[] segs = path.split("\\.");
        Object cur = state.get(segs[0]);
        for (int i = 1; i < segs.length && cur != null; i++) {
            if (cur instanceof Map<?, ?> map) {
                cur = map.get(segs[i]);
            } else if (cur instanceof List<?> list) {
                try {
                    int idx = Integer.parseInt(segs[i]);
                    cur = idx >= 0 && idx < list.size() ? list.get(idx) : null;
                } catch (NumberFormatException e) {
                    return null;
                }
            } else {
                return null;
            }
        }
        return cur;
    }
}
