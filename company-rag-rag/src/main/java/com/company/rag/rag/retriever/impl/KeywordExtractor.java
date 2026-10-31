package com.company.rag.rag.retriever.impl;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 检索关键词抽取器（全文路与模糊路共用）。
 *
 * <p>存在的必要：{@code pg_catalog.simple} 配置不分中文词，一整段中文会被索引成【单个词位】，
 * 而 to_tsquery 要求查询词位与文档词位完全相等，故中文整句走全文路恒 0 命中（真机实测确认）。
 * 本类把 query 拆成 ASCII 词 + 中文 2-gram，交给子串匹配与 word_similarity 谓词使用。</p>
 *
 * <p>选择 2-gram 而非引入 jieba/zhparser：零新依赖、零运维，实测子串命中词数排序有效。
 * 代价是无词义（会产生噪声 term），由既有 CrossEncoder Rerank + ResultFilter 收敛精度。</p>
 */
final class KeywordExtractor {

    /** ASCII 词正则，与 {@code FullTextRetriever.buildTsQuery} 保持一致，确保英文行为不分叉。 */
    private static final Pattern ASCII_WORD = Pattern.compile("[a-zA-Z0-9]+");

    private KeywordExtractor() {
    }

    /**
     * 抽取检索关键词：ASCII 词优先（区分度高于 2-gram），其后为中文 2-gram；去重后按上限截断。
     *
     * @param query    查询文本；null / 空白 / 纯符号返回空列表，不抛异常
     * @param maxTerms 关键词数量上限；&lt;=0 表示不截断
     * @return 有序去重的关键词列表，永不为 null
     */
    static List<String> extract(String query, int maxTerms) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        // LinkedHashSet：既去重又保留"ASCII 先、2-gram 后"的优先级顺序
        Set<String> terms = new LinkedHashSet<>();

        Matcher matcher = ASCII_WORD.matcher(query);
        while (matcher.find()) {
            terms.add(matcher.group());
        }

        // 中文按连续 CJK 段做 2-gram 滑窗；段长 < 2 直接丢弃（单字子串匹配噪声远大于收益）
        StringBuilder run = new StringBuilder();
        for (int i = 0; i < query.length(); i++) {
            char c = query.charAt(i);
            if (isCjk(c)) {
                run.append(c);
            } else {
                appendBigrams(terms, run);
                run.setLength(0);
            }
        }
        appendBigrams(terms, run);

        List<String> result = new ArrayList<>(terms);
        if (maxTerms > 0 && result.size() > maxTerms) {
            return new ArrayList<>(result.subList(0, maxTerms));
        }
        return result;
    }

    /**
     * 判断关键词列表中是否含中文词，供全文路决定走子串召回还是 to_tsquery。
     * 2-gram 若为中文则首字符必为中文，故只判首字符。
     */
    static boolean containsCjk(List<String> terms) {
        for (String term : terms) {
            if (!term.isEmpty() && isCjk(term.charAt(0))) {
                return true;
            }
        }
        return false;
    }

    /** CJK 统一表意文字基本区。 */
    private static boolean isCjk(char c) {
        return c >= 0x4E00 && c <= 0x9FFF;
    }

    private static void appendBigrams(Set<String> sink, StringBuilder run) {
        for (int i = 0; i + 2 <= run.length(); i++) {
            sink.add(run.substring(i, i + 2));
        }
    }
}
