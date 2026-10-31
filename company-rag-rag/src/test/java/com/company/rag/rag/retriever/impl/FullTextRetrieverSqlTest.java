package com.company.rag.rag.retriever.impl;

import com.company.rag.rag.config.KeywordSearchProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * FullTextRetriever 的 SQL 分支与参数绑定测试（不连库，只断言组装出的 SQL 与参数）。
 */
@DisplayName("FullTextRetriever SQL 分支测试")
class FullTextRetrieverSqlTest {

    private static final String TABLE = "tenant_default.vector_store";

    private KeywordSearchProperties properties;
    private FullTextRetriever retriever;

    @BeforeEach
    void setUp() {
        properties = new KeywordSearchProperties();
        retriever = new FullTextRetriever(mock(JdbcTemplate.class), properties);
    }

    @Test
    @DisplayName("含中文词：走 ILIKE 子串召回，打分按命中词数累加")
    void chineseQueryUsesIlikeSubstringSql() {
        FullTextRetriever.BoundSql bound = retriever.buildSearchSql(TABLE, "注释规约", 50);

        assertTrue(bound.sql().contains("ILIKE"), "中文 query 应走 ILIKE 分支");
        assertFalse(bound.sql().contains("to_tsquery"), "中文 query 不应再走 tsquery 分支");
        assertTrue(bound.sql().contains("FROM " + TABLE), "表名须带租户 schema 限定");
        // 打分必须是「命中词数累加」：整数相加，而非 OR 逻辑
        assertTrue(bound.sql().contains("(content ILIKE ?)::int + (content ILIKE ?)::int"),
                "打分表达式应为 ILIKE 命中数相加");
        // WHERE 必须是 OR 扩大召回，不能退化为 AND
        assertTrue(bound.sql().contains("content ILIKE ? OR content ILIKE ?"),
                "WHERE 应为 OR 召回");
        // 同分离散打分需确定性排序，避免下游排名抖动
        assertTrue(bound.sql().contains("ORDER BY score DESC, id"), "同分应有确定性 tie-breaker");
        // 每个 term 在 SELECT 打分与 WHERE 过滤各出现一次，末尾再跟一个 topK
        // "注释规约" 抽词为 3 个 2-gram：3(SELECT 打分) + 3(WHERE 过滤) + 1(topK)
        assertEquals(7, bound.params().size(), "参数数量应等于占位符数量");
        assertEquals(50, bound.params().get(bound.params().size() - 1));
        assertTrue(bound.params().contains("%注释%"), "参数应为已包裹的 ILIKE 模式");
    }

    @Test
    @DisplayName("中英混合：ASCII 词与中文 2-gram 一起进 ILIKE")
    void mixedQueryPutsAsciiAndBigramsIntoSameSql() {
        FullTextRetriever.BoundSql bound = retriever.buildSearchSql(TABLE, "Java 注释", 10);

        assertTrue(bound.sql().contains("ILIKE"));
        assertTrue(bound.params().contains("%Java%"));
        assertTrue(bound.params().contains("%注释%"));
    }

    @Test
    @DisplayName("纯英文：走原 to_tsquery 路径，SQL 文本与参数个数保持修复前形态")
    void englishQueryKeepsTsQuerySql() {
        FullTextRetriever.BoundSql bound = retriever.buildSearchSql(TABLE, "microservice architecture", 20);

        assertTrue(bound.sql().contains("to_tsquery('pg_catalog.simple', ?)"));
        assertFalse(bound.sql().contains("ILIKE"), "纯英文 query 不应被改道到 ILIKE");
        assertEquals(List.of("microservice:* & architecture:*", "microservice:* & architecture:*", 20),
                bound.params());
    }

    @Test
    @DisplayName("enabled=false：中文 query 也回退到 to_tsquery，行为等价修复前")
    void disabledFallsBackToTsQueryEvenForChinese() {
        properties.setEnabled(false);

        FullTextRetriever.BoundSql bound = retriever.buildSearchSql(TABLE, "注释规约", 50);

        assertTrue(bound.sql().contains("to_tsquery('pg_catalog.simple', ?)"));
        assertFalse(bound.sql().contains("ILIKE"));
    }

    @Test
    @DisplayName("转义：term 中的 ILIKE 通配符被转义，避免意外全匹配")
    void likePatternEscapesWildcards() {
        // 输入逻辑字符 a % b → 输出 % a \% b %
        assertEquals("%a\\%b%", retriever.toLikePattern("a%b"));
        // 输入 a _ b → 输出 % a \_ b %
        assertEquals("%a\\_b%", retriever.toLikePattern("a_b"));
        // 转义顺序铁律：先转义符本身再转义通配符。
        // 输入 a \ % b → 步骤1 得 a \ \ % b → 步骤2 得 a \ \ \ % b → 包裹后 % a \ \ \ % b %
        assertEquals("%a\\\\\\%b%", retriever.toLikePattern("a\\%b"));
    }
}
