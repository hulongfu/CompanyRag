package com.company.rag.bootstrap;

import com.company.rag.common.IntegrationTest;
import com.company.rag.rag.config.KeywordSearchProperties;
import com.company.rag.rag.model.RagResult;
import com.company.rag.rag.retriever.impl.FullTextRetriever;
import com.company.rag.rag.retriever.impl.FuzzyRetriever;
import com.company.rag.tenant.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 中文关键词召回的容器装配与真库链路 IT（spec 2026-10-15 §2.3 验收 4/5 的集成层补证）。
 *
 * <p>单测层只能证明 SQL 组装正确，无法证明 {@link KeywordSearchProperties} 真的被
 * Spring 注册并绑定到 {@code rag.keyword.*}，也无法证明两个检索器拿到的是同一个配置实例。
 * 本类加载完整 bootstrap 上下文做三件事：装配存在性、配置绑定值、真库端到端召回。</p>
 *
 * <p>与 {@link MultiRetrieveIntegrationIT} 一致：由 {@code -Dit.pg=true} 显式启用，
 * 需 PostgreSQL(5433) 与 Redis(6379) 运行；无 PG 的常规 CI 中整类 Skipped。</p>
 */
@IntegrationTest
@EnabledIfSystemProperty(named = "it.pg", matches = "true")
public class KeywordRetrievalWiringIT {

    /** 真机数据所在租户 schema（tenant_hufu_tenant.vector_store 有 425 条中文语料）。 */
    private static final String SCHEMA = "tenant_hufu_tenant";

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private FullTextRetriever fullTextRetriever;

    @Autowired
    private FuzzyRetriever fuzzyRetriever;

    @Autowired
    private KeywordSearchProperties keywordProperties;

    @AfterEach
    void clearTenantContext() {
        TenantContext.clear();
    }

    /** 装配存在性：两个检索器与配置类均由 @ComponentScan("com.company.rag") 注册成功。 */
    @Test
    void retrieversAndPropertiesAreRegistered() {
        assertNotNull(fullTextRetriever, "FullTextRetriever 应已注入");
        assertNotNull(fuzzyRetriever, "FuzzyRetriever 应已注入");
        assertNotNull(keywordProperties, "KeywordSearchProperties 应已注册为 bean");
        assertTrue(applicationContext.getBeanNamesForType(KeywordSearchProperties.class).length == 1,
                "KeywordSearchProperties 应为唯一 bean，否则两个检索器可能注入到不同实例");
    }

    /**
     * 配置绑定：验证 {@code rag.keyword.*} 的中划线键确实存在于配置源中，且 relaxed 绑定到了驼峰字段。
     *
     * <p>yml 声明值与代码字段初始值相同，只断言绑定后的值无法区分「绑定成功」与「静默回落到缺省」。
     * 因此先断言配置源里真的有这三个键（键名写错则不存在），再断言绑定值与配置源取值一致。</p>
     */
    @Test
    void keywordPropertiesBoundFromYaml() {
        org.springframework.core.env.Environment env = applicationContext.getEnvironment();
        assertEquals("true", env.getProperty("rag.keyword.enabled"),
                "application.yml 应显式声明 rag.keyword.enabled");
        assertEquals("8", env.getProperty("rag.keyword.max-terms"),
                "application.yml 应显式声明 rag.keyword.max-terms");
        assertEquals("0.3", env.getProperty("rag.keyword.fuzzy-threshold"),
                "application.yml 应显式声明 rag.keyword.fuzzy-threshold");

        assertTrue(keywordProperties.isEnabled(), "rag.keyword.enabled 应绑定为 true");
        assertEquals(8, keywordProperties.getMaxTerms(), "rag.keyword.max-terms 应绑定为 8");
        assertEquals(0.3, keywordProperties.getFuzzyThreshold(), 1e-9,
                "rag.keyword.fuzzy-threshold 应绑定为 0.3");
    }

    /**
     * 两个检索器必须共享同一个配置单例：否则开关切换会出现「全文路已开、模糊路未开」的分裂行为。
     */
    @Test
    void bothRetrieversShareTheSamePropertiesBean() {
        assertSame(keywordProperties, injectedPropertiesOf(fullTextRetriever),
                "FullTextRetriever 注入的应是容器内同一个 KeywordSearchProperties");
        assertSame(keywordProperties, injectedPropertiesOf(fuzzyRetriever),
                "FuzzyRetriever 注入的应是容器内同一个 KeywordSearchProperties");
    }

    /** 真库端到端：中文 query 走 ILIKE 分支必须有命中（修复前 to_tsquery 整句恒 0 命中）。 */
    @Test
    void chineseQueryRecallsRowsFromRealDatabase() {
        TenantContext.setSchema(SCHEMA);

        List<RagResult.ChunkResult> results = fullTextRetriever.retrieve("如何编写注释规约", 20);

        assertFalse(results.isEmpty(), "中文 query 的全文路应命中真实数据（修复前恒为空）");
        // ILIKE 分支打分是命中词数（整数），首行至少命中 1 个 2-gram
        assertTrue(results.get(0).getKeywordScore() >= 1.0,
                "ILIKE 分支打分应为命中词数，首行至少为 1，实际=" + results.get(0).getKeywordScore());
    }

    /** 真库端到端：中文 query 的模糊路必须有命中（修复前整串 similarity 恒 0 命中）。 */
    @Test
    void chineseQueryRecallsRowsFromFuzzyRetriever() {
        TenantContext.setSchema(SCHEMA);

        List<RagResult.ChunkResult> results = fuzzyRetriever.retrieve("如何编写注释规约", 20);

        assertFalse(results.isEmpty(), "中文 query 的模糊路应命中真实数据（修复前恒为空）");
        assertTrue(results.get(0).getKeywordScore() > 0.3,
                "模糊路首行得分应高于阈值 0.3，实际=" + results.get(0).getKeywordScore());
    }

    /**
     * 英文路径不受改动影响：仍走 to_tsquery，且能在真库命中（tenant_hufu_tenant 实测 7 条）。
     */
    @Test
    void englishQueryStillUsesTsQueryPath() {
        TenantContext.setSchema(SCHEMA);

        List<RagResult.ChunkResult> results = fullTextRetriever.retrieve("Spring", 20);

        assertFalse(results.isEmpty(), "英文 query 的 tsquery 路径应保持可用");
        // ts_rank 是 (0,1) 的 real，远小于 ILIKE 分支的整数命中数，可据此区分两条分支
        assertTrue(results.get(0).getKeywordScore() < 1.0,
                "英文路径打分应是 ts_rank（<1），说明未误入 ILIKE 分支，实际="
                        + results.get(0).getKeywordScore());
    }

    /** 反射读取检索器内的 final 字段，确认注入来源是容器单例而非新建实例。 */
    private static KeywordSearchProperties injectedPropertiesOf(Object target) {
        try {
            java.lang.reflect.Field field = target.getClass().getDeclaredField("keywordProperties");
            field.setAccessible(true);
            return (KeywordSearchProperties) field.get(target);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("未能读取 " + target.getClass() + " 的 keywordProperties 字段", e);
        }
    }
}
