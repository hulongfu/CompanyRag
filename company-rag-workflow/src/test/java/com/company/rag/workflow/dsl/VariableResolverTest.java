package com.company.rag.workflow.dsl;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 变量解析双入口语义锁定：
 * resolveValue 必须返回原始类型（List 传入后仍是 List，.size() 得集合长度而非字符串长度），
 * 否则 §3.3.3 的 {{kb_1_output}}.size() > 0 条件示例会静默失真。
 */
class VariableResolverTest {

    private final VariableResolver resolver = new VariableResolver();
    private final Map<String, Object> state = Map.of(
            "input", Map.of("topic", "报销制度", "receivers", List.of("a@x.com", "b@x.com")),
            "kb_1_output", List.of("chunk1", "chunk2"),
            "llm_1_output", "正文");

    @Test
    void resolveValueKeepsOriginalType() {
        Object v = resolver.resolveValue(state, "kb_1_output");
        assertThat(v).isInstanceOf(List.class);
        assertThat((List<?>) v).hasSize(2);
        assertThat(resolver.resolveValue(state, "input.receivers")).isInstanceOf(List.class);
        assertThat(resolver.resolveValue(state, "input.topic")).isEqualTo("报销制度");
    }

    @Test
    void resolveValueMissingPathReturnsNull() {
        assertThat(resolver.resolveValue(state, "missing")).isNull();
        assertThat(resolver.resolveValue(state, "input.nope")).isNull();
        // 嵌套路径越界：对 String 再取子路径 → null，不抛
        assertThat(resolver.resolveValue(state, "llm_1_output.deeper")).isNull();
    }

    @Test
    void resolveTextRendersPlaceholdersAndKeepsLiterals() {
        String out = resolver.resolveText(state, "主题{{input.topic}}，收件人{{input.receivers}}，缺失[{{nope}}]");
        assertThat(out).contains("主题报销制度");
        assertThat(out).contains("收件人[a@x.com, b@x.com]");
        assertThat(out).contains("缺失[]");   // 缺失变量渲染为空串，不渲染 {{nope}} 原文
    }

    @Test
    void scanPlaceholdersReturnsPathsInOrder() {
        assertThat(resolver.scanPlaceholders("{{a.b}} 与 {{ c }} 与 {{a.b}}"))
                .containsExactly("a.b", "c", "a.b");
    }

    @Test
    void resolveValueSupportsListIndex() {
        assertThat(resolver.resolveValue(state, "kb_1_output.0")).isEqualTo("chunk1");
    }
}
