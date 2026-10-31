package com.company.rag.rag.retriever.impl;

import com.company.rag.rag.config.KeywordSearchProperties;
import com.company.rag.rag.model.RagResult;
import com.company.rag.tenant.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * FuzzyRetriever 的 SQL 组装与降级行为测试（不连库）。
 */
@DisplayName("FuzzyRetriever SQL 与降级测试")
class FuzzyRetrieverSqlTest {

    private static final String TABLE = "tenant_default.vector_store";

    private JdbcTemplate jdbcTemplate;
    private KeywordSearchProperties properties;
    private FuzzyRetriever retriever;

    @BeforeEach
    void setUp() {
        // 本测试类只断言 SQL 组装，除降级用例外不触发查询，故不打桩 queryForList
        jdbcTemplate = mock(JdbcTemplate.class);
        properties = new KeywordSearchProperties();
        retriever = new FuzzyRetriever(jdbcTemplate, properties);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("有 term：走 word_similarity，SQL 含 GREATEST 且参数含阈值与 topK")
    void termsProduceWordSimilaritySql() {
        FuzzyRetriever.BoundSql bound = retriever.buildSearchSql(TABLE, "注释规约", 50);

        assertTrue(bound.sql().contains("word_similarity(?, content)"));
        assertTrue(bound.sql().contains("GREATEST"));
        assertFalse(bound.sql().contains("similarity(content, ?)"), "不应再走整串 similarity");
        assertTrue(bound.sql().contains("FROM " + TABLE), "表名须带租户 schema 限定");
        // "注释规约" 抽词为 3 个 2-gram：SELECT 3 + WHERE 3 + 阈值 + topK
        assertEquals(8, bound.params().size(), "参数数量应等于占位符数量");
        assertEquals(0.3, bound.params().get(bound.params().size() - 2));
        assertEquals(50, bound.params().get(bound.params().size() - 1));
        assertTrue(bound.params().contains("释规"), "term 应作为绑定参数下传");
    }

    @Test
    @DisplayName("阈值来自配置，非硬编码")
    void thresholdComesFromProperties() {
        properties.setFuzzyThreshold(0.5);

        FuzzyRetriever.BoundSql bound = retriever.buildSearchSql(TABLE, "注释规约", 10);

        assertEquals(0.5, bound.params().get(bound.params().size() - 2));
    }

    @Test
    @DisplayName("异常：无可用关键词时组装返回 null")
    void noTermsReturnsNullSql() {
        assertNull(retriever.buildSearchSql(TABLE, "!?@#", 50));
    }

    @Test
    @DisplayName("异常：纯符号 query 无 term，直接返回空列表且不打 SQL")
    void symbolOnlyQueryShortCircuitsWithoutSql() {
        TenantContext.setSchema("tenant_default");

        List<RagResult.ChunkResult> results = retriever.retrieve("!?@#", 50);

        assertEquals(List.of(), results);
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    @DisplayName("enabled=false：回退到修复前的整串 similarity SQL")
    void disabledFallsBackToLegacySimilaritySql() {
        properties.setEnabled(false);

        FuzzyRetriever.BoundSql bound = retriever.buildLegacySearchSql(TABLE, "注释规约", 50);

        assertTrue(bound.sql().contains("similarity(content, ?) > 0.1"));
        assertEquals(List.of("注释规约", "注释规约", 50), bound.params());
    }
}
