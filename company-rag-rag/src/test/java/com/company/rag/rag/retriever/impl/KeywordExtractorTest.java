package com.company.rag.rag.retriever.impl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * KeywordExtractor 抽词规则单元测试（正常 / 边界 / 异常三类）。
 */
@DisplayName("KeywordExtractor 抽词测试")
class KeywordExtractorTest {

    @Test
    @DisplayName("正常：中文句子按 2-gram 滑窗切分")
    void chineseSentenceSplitsIntoBigrams() {
        assertEquals(List.of("注释", "释规", "规约"), KeywordExtractor.extract("注释规约", 8));
    }

    @Test
    @DisplayName("正常：中英混合时 ASCII 词排在 2-gram 之前")
    void asciiWordsComeFirst() {
        assertEquals(List.of("Java", "注释"), KeywordExtractor.extract("Java 注释", 8));
    }

    @Test
    @DisplayName("边界：单字中文段被丢弃（单字子串匹配噪声大于收益）")
    void singleChineseCharDropped() {
        assertEquals(List.of(), KeywordExtractor.extract("注", 8));
    }

    @Test
    @DisplayName("边界：重复 2-gram 去重且保留首次出现顺序")
    void duplicateBigramsDeduplicated() {
        assertEquals(List.of("注释", "释注"), KeywordExtractor.extract("注释注", 8));
    }

    @Test
    @DisplayName("边界：超出 maxTerms 截断，ASCII 词优先保留")
    void truncatedByMaxTermsKeepingAsciiFirst() {
        assertEquals(List.of("Java", "Spring", "注释"),
                KeywordExtractor.extract("Java Spring 注释规约", 3));
    }

    @Test
    @DisplayName("边界：CJK 段被非 CJK 字符打断，不跨段拼词")
    void cjkRunsDoNotSpanSeparators() {
        assertEquals(List.of("注释", "规约"), KeywordExtractor.extract("注释-规约", 8));
    }

    @Test
    @DisplayName("异常：null / 空白 / 纯符号返回空列表且不抛异常")
    void nullBlankAndSymbolOnlyReturnEmpty() {
        assertEquals(List.of(), KeywordExtractor.extract(null, 8));
        assertEquals(List.of(), KeywordExtractor.extract("   ", 8));
        assertEquals(List.of(), KeywordExtractor.extract("!?@#", 8));
    }

    @Test
    @DisplayName("containsCjk：含中文词为 true，纯 ASCII 与空列表为 false")
    void containsCjkDetection() {
        assertTrue(KeywordExtractor.containsCjk(List.of("Java", "注释")));
        assertFalse(KeywordExtractor.containsCjk(List.of("Java", "1", "0")));
        assertFalse(KeywordExtractor.containsCjk(List.of()));
    }
}
