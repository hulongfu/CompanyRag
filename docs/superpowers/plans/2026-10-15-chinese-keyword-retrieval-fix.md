# 中文关键词检索修复 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 修复中文 query 下全文检索路与模糊匹配路双双 0 命中、导致混合检索实际退化为纯向量检索的缺陷。

**Architecture:** 新增一个包级抽词工具把 query 拆成 ASCII 词 + 中文 2-gram；`FullTextRetriever` 按"是否含中文词"在 `ILIKE` 子串召回（打分=命中词数）与原 `to_tsquery` 路径之间分流；`FuzzyRetriever` 由整串 `similarity` 改为 term 化 `word_similarity`。三路编排、融合、重排、缓存、对外契约全部零改动。

**Tech Stack:** Java 17、Spring Boot 3.4.4、Spring `JdbcTemplate`、PostgreSQL 16 + PGVector（`pg_trgm`）、JUnit 5 + Mockito、Maven 多模块。

**Spec:** `docs/superpowers/specs/2026-10-15-chinese-keyword-retrieval-fix-design.md`（已批准）

---

## 前置说明（执行前必读）

**根因一句话**：`pg_catalog.simple` 不分中文词 → 一整段中文成为单个词位，`to_tsquery` 要求词位完全相等 → 中文整句恒 0 命中；`similarity()` 是整串 trigram 相似度，长 query 对短 chunk 恒趋 0。

**为什么改打分口径是安全的**：`keywordScore` 全项目仅被赋值与透传，不参与任何过滤/排序；融合侧 `RankNormalizer:26` 按排名归一化（`1/(i+1)`），与原始分数量纲无关。故 `ts_rank`/`similarity` → 命中词数/`word_similarity` 对下游零影响。

**测试命令约定**：本计划一律使用窄命令，禁止跑全量 reactor 测试。若命令因缺少兄弟模块构件失败，先执行
`mvn -pl company-rag-common,company-rag-tenant -DskipTests install`
再重试（本地仓库缺 `company-rag-*` 快照时的兜底）。

**工作目录**：`D:/tmp/CompanyRag`，分支 `feat/deploy-hardening`。

---

### Task 1: 关键词抽取器 `KeywordExtractor`

**Files:**
- Create: `company-rag-rag/src/main/java/com/company/rag/rag/retriever/impl/KeywordExtractor.java`
- Test: `company-rag-rag/src/test/java/com/company/rag/rag/retriever/impl/KeywordExtractorTest.java`

**职责**：唯一职责是"把 query 拆成检索关键词"。不做 SQL、不碰数据库、不抛异常。与两个检索器同包且包级可见 —— 只有一个使用方集合，不建 interface、不加 `@Component`。

- [x] **Step 1: 写失败测试**

创建 `company-rag-rag/src/test/java/com/company/rag/rag/retriever/impl/KeywordExtractorTest.java`：

```java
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
```

- [x] **Step 2: 跑测试，确认失败**

Run: `mvn -pl company-rag-rag test -Dtest='KeywordExtractorTest' -Dsurefire.failIfNoSpecifiedTests=false`
Expected: 编译失败，`cannot find symbol: class KeywordExtractor`（红灯即预期）

- [x] **Step 3: 写最小实现**

创建 `company-rag-rag/src/main/java/com/company/rag/rag/retriever/impl/KeywordExtractor.java`：

```java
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
```

- [x] **Step 4: 跑测试，确认通过**

Run: `mvn -pl company-rag-rag test -Dtest='KeywordExtractorTest' -Dsurefire.failIfNoSpecifiedTests=false`
Expected: `Tests run: 8, Failures: 0, Errors: 0` → BUILD SUCCESS

- [x] **Step 5: 提交**

```bash
git add company-rag-rag/src/main/java/com/company/rag/rag/retriever/impl/KeywordExtractor.java \
        company-rag-rag/src/test/java/com/company/rag/rag/retriever/impl/KeywordExtractorTest.java
git commit -m "feat(rag): 新增中文 2-gram + ASCII 检索关键词抽取器"
```

---

### Task 2: 配置类 `KeywordSearchProperties` 与配置键

**Files:**
- Create: `company-rag-rag/src/main/java/com/company/rag/rag/config/KeywordSearchProperties.java`
- Modify: `company-rag-bootstrap/src/main/resources/application.yml`（在 `rag.memory.window-size: 50` 之后、`# 回答评估配置` 之前插入）

**说明**：沿用项目既有 `EvalProperties` 范式（`@Data + @Component + @ConfigurationProperties`，缺省值写在字段初始值上）。不加 `@PostConstruct` 校验 —— 三个键都有合法缺省，无"缺键即坏"的场景。

- [x] **Step 1: 写配置类**

创建 `company-rag-rag/src/main/java/com/company/rag/rag/config/KeywordSearchProperties.java`：

```java
package com.company.rag.rag.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 中文关键词召回配置（spec 2026-10-15 §3.5）。
 *
 * <p>与 {@code EvalProperties} 同范式：@Data + @Component + @ConfigurationProperties，
 * 字段名与 {@code rag.keyword.*} 中划线键 relaxed 对齐，缺省值写在字段初始值上。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "rag.keyword")
public class KeywordSearchProperties {

    /**
     * 中文关键词召回总开关。
     * 关闭时全文路只走原 to_tsquery 路径、模糊路走原整串 similarity SQL —— 行为回退到本次修复前。
     */
    private boolean enabled = true;

    /** 参与召回的关键词数量上限，限制 ILIKE 的 OR 分支数以兜住顺序扫描成本。 */
    private int maxTerms = 8;

    /** 模糊路 word_similarity 下限。真机实测：term 化后 0.3 为有效区分带，整句喂则近乎全灭。 */
    private double fuzzyThreshold = 0.3;
}
```

- [x] **Step 2: 写配置键到基段**

在 `company-rag-bootstrap/src/main/resources/application.yml` 中找到：

```yaml
  memory:
    window-size: 50
```

在其**之后**插入（保持 `rag:` 下两空格缩进）：

```yaml

  # 中文关键词召回（全文路 ILIKE 子串 + 模糊路 word_similarity）
  # 关闭后两路检索器回退到修复前行为：全文路仅 to_tsquery、模糊路仅整串 similarity
  keyword:
    enabled: true
    # 参与召回的关键词上限，限制 ILIKE 的 OR 分支数以兜住顺序扫描成本
    max-terms: 8
    # 模糊路 word_similarity 下限；实测 term 化后 0.3 为有效区分带
    fuzzy-threshold: 0.3
```

- [x] **Step 3: 编译验证**

Run: `mvn -pl company-rag-rag -DskipTests compile`
Expected: BUILD SUCCESS

- [x] **Step 4: 提交**

```bash
git add company-rag-rag/src/main/java/com/company/rag/rag/config/KeywordSearchProperties.java \
        company-rag-bootstrap/src/main/resources/application.yml
git commit -m "feat(rag): 新增 rag.keyword.* 关键词召回配置"
```

---

### Task 3: `FullTextRetriever` 双分支

**Files:**
- Modify: `company-rag-rag/src/main/java/com/company/rag/rag/retriever/impl/FullTextRetriever.java`
- Modify: `company-rag-rag/src/test/java/com/company/rag/rag/retriever/impl/FullTextRetrieverBuildTsQueryTest.java:24`
- Test: `company-rag-rag/src/test/java/com/company/rag/rag/retriever/impl/FullTextRetrieverSqlTest.java`

**设计要点（为何抽出 `buildSearchSql`）**：把"SQL 组装 + 参数绑定"抽成包级可见方法并返回 `BoundSql` 记录，好处是 SQL 分支选择可被单测直接断言，无需 mock `JdbcTemplate` 的 varargs（`queryForList(String, Object...)` 的 varargs 捕获在 Mockito 下易误配）。`retrieve()` 退化为"取 schema → 组 SQL → 执行 → 转换"。

**分支条件（消歧，勿改）**：判据是抽词结果是否含中文词。中英混合 query 时 ASCII 词与中文 2-gram **一起**进 ILIKE，不再同时走 tsquery；仅当完全不含中文词时才走 tsquery。

- [x] **Step 1: 写失败测试**

创建 `company-rag-rag/src/test/java/com/company/rag/rag/retriever/impl/FullTextRetrieverSqlTest.java`：

```java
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
        // 每个 term 在 SELECT 打分与 WHERE 过滤各出现一次，末尾再跟一个 topK
        assertEquals(2 * bound.terms().size() + 1, bound.params().size());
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
```

> **关于 Step 5 的转义断言**：当前抽词器只会产出 `[a-zA-Z0-9]+` 与中文 2-gram，`%`/`_`/`\` 实际不可能进入 term，因此该转义今天不可达。保留它是为守住"进入 ILIKE 的 token 必为字面量"这一不变式 —— 一旦日后放宽抽词正则，缺失转义会静默变成通配符滥用（全表匹配 + 顺序扫描放大），而非可观测报错。测试直接打在 `toLikePattern` 上，不绕 `retrieve()`。

- [x] **Step 2: 跑测试，确认失败**

Run: `mvn -pl company-rag-rag test -Dtest='FullTextRetrieverSqlTest' -Dsurefire.failIfNoSpecifiedTests=false`
Expected: 编译失败（`BoundSql` / `buildSearchSql` / 双参构造不存在）

- [x] **Step 3: 改实现 —— 字段与 retrieve**

在 `FullTextRetriever.java` 中，把 import 段补上配置类与 Collectors：

```java
import com.company.rag.rag.config.KeywordSearchProperties;
import java.util.stream.Collectors;
```

（`BizException` 既有 import 保持不动。）

把字段与 `retrieve` 方法整体替换。原代码：

```java
    private final JdbcTemplate jdbcTemplate;
    
    /**
     * 全文检索
     * @param query 查询文本
     * @param topK 返回数量
     * @return 检索结果
     */
    public List<RagResult.ChunkResult> retrieve(String query, int topK) {
        // 获取租户 schema 并拼接表名，确保租户隔离
        String schema = TenantSqlHelper.requireSchema();
        String table = TenantSqlHelper.getQualifiedTableName(schema, "vector_store");
        
        String tsQuery = buildTsQuery(query);
        
        String sql = "SELECT id, content, metadata, " +
                "ts_rank(content_tsv, to_tsquery('pg_catalog.simple', ?)) AS score " +
                "FROM " + table + " " +
                "WHERE content_tsv @@ to_tsquery('pg_catalog.simple', ?) " +
                "ORDER BY score DESC " +
                "LIMIT ?";
        
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, tsQuery, tsQuery, topK);
        return convertToChunkResults(rows);
    }
```

替换为：

```java
    private final JdbcTemplate jdbcTemplate;

    private final KeywordSearchProperties keywordProperties;

    /**
     * 全文检索
     * @param query 查询文本
     * @param topK 返回数量
     * @return 检索结果
     */
    public List<RagResult.ChunkResult> retrieve(String query, int topK) {
        // 获取租户 schema 并拼接表名，确保租户隔离
        String schema = TenantSqlHelper.requireSchema();
        String table = TenantSqlHelper.getQualifiedTableName(schema, "vector_store");

        BoundSql bound = buildSearchSql(table, query, topK);
        List<Map<String, Object>> rows =
                jdbcTemplate.queryForList(bound.sql(), bound.params().toArray());
        return convertToChunkResults(rows);
    }

    /**
     * 组装全文检索 SQL：含中文词走 ILIKE 子串召回，否则走原 to_tsquery 路径。
     *
     * <p>包级可见以便单测直接断言分支与参数，无需 mock JdbcTemplate 的 varargs；
     * table 由形参传入，使单测无需准备租户上下文。</p>
     */
    BoundSql buildSearchSql(String table, String query, int topK) {
        List<String> terms = keywordProperties.isEnabled()
                ? KeywordExtractor.extract(query, keywordProperties.getMaxTerms())
                : List.of();

        // 含中文词时必须改道：simple 配置不分中文词，to_tsquery 对中文整句恒不命中
        if (KeywordExtractor.containsCjk(terms)) {
            return buildSubstringSql(table, terms, topK);
        }
        return buildTsQuerySql(table, query, topK);
    }

    /**
     * 中文子串召回：WHERE 用 ILIKE OR 扩大召回，打分按【命中词数】累加。
     *
     * <p>真机实测：该谓词不走 gin_trgm_ops 索引（走顺序扫描），故必须由
     * {@code rag.keyword.max-terms} 限制 OR 分支数；当前数据量级（单租户数百 chunk）成本可接受。</p>
     */
    private BoundSql buildSubstringSql(String table, List<String> terms, int topK) {
        String scoreExpr = terms.stream()
                .map(t -> "(content ILIKE ?)::int")
                .collect(Collectors.joining(" + "));
        String whereExpr = terms.stream()
                .map(t -> "content ILIKE ?")
                .collect(Collectors.joining(" OR "));

        // SQL 文本只含占位符，term 一律经参数绑定，零字符串拼接
        String sql = "SELECT id, content, metadata, " + scoreExpr + " AS score "
                + "FROM " + table + " "
                + "WHERE (" + whereExpr + ") "
                + "ORDER BY score DESC "
                + "LIMIT ?";

        // 参数顺序须与 ? 出现顺序严格一致：先 SELECT 打分组，再 WHERE 过滤组，最后 topK
        List<Object> params = new ArrayList<>();
        List<String> patterns = terms.stream().map(this::toLikePattern).toList();
        params.addAll(patterns);
        params.addAll(patterns);
        params.add(topK);
        return new BoundSql(sql, params, terms);
    }

    /** 原 tsquery 全文路径，英文/数字行为保持修复前逐字一致。 */
    private BoundSql buildTsQuerySql(String table, String query, int topK) {
        String tsQuery = buildTsQuery(query);
        String sql = "SELECT id, content, metadata, " +
                "ts_rank(content_tsv, to_tsquery('pg_catalog.simple', ?)) AS score " +
                "FROM " + table + " " +
                "WHERE content_tsv @@ to_tsquery('pg_catalog.simple', ?) " +
                "ORDER BY score DESC " +
                "LIMIT ?";
        return new BoundSql(sql, List.of(tsQuery, tsQuery, topK), List.of());
    }

    /**
     * 把关键词包成 ILIKE 模式，并转义 ILIKE 特殊字符。
     *
     * <p>转义顺序不可调整：必须先转义转义符本身，再转义通配符，否则 {@code \%} 会被二次转义破坏。</p>
     */
    String toLikePattern(String term) {
        String escaped = term.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + escaped + "%";
    }

    /** 待执行 SQL 及其绑定参数；params 的顺序与 SQL 中 ? 的出现顺序严格一致。 */
    record BoundSql(String sql, List<Object> params, List<String> terms) {
    }
```

> **签名一致性约定**：`buildSearchSql(String table, String query, int topK)` 的表名走形参而非在方法内取 `TenantSqlHelper.requireSchema()`，因此三个 SQL 组装方法均可在单测中直接调用、无需准备租户上下文。只有 `retrieve()` 负责取 schema。

- [x] **Step 4: 修正既有测试的构造调用**

`FullTextRetrieverBuildTsQueryTest.java:24` 原代码：

```java
        fullTextRetriever = new FullTextRetriever(null);
```

替换为：

```java
        fullTextRetriever = new FullTextRetriever(null, new com.company.rag.rag.config.KeywordSearchProperties());
```

其余断言**一律不改** —— 该测试是"英文/tsquery 路径未被改道"的回归保护。

> `RetrieveNodeTest`（`mock(FullTextRetriever.class)`）与 `HybridRetrievalWorkflowTest`（同样用 `mock(...)`）不执行真实构造函数，**无需改动**。

- [x] **Step 5: 跑测试，确认通过（含英文回归保护）**

Run: `mvn -pl company-rag-rag test -Dtest='FullTextRetrieverSqlTest,FullTextRetrieverBuildTsQueryTest' -Dsurefire.failIfNoSpecifiedTests=false`
Expected: 两个测试类全绿，`Failures: 0, Errors: 0`

- [x] **Step 6: 提交**

```bash
git add company-rag-rag/src/main/java/com/company/rag/rag/retriever/impl/FullTextRetriever.java \
        company-rag-rag/src/test/java/com/company/rag/rag/retriever/impl/FullTextRetrieverSqlTest.java \
        company-rag-rag/src/test/java/com/company/rag/rag/retriever/impl/FullTextRetrieverBuildTsQueryTest.java
git commit -m "fix(rag): 全文路中文走 ILIKE 子串召回，修复 to_tsquery 恒 0 命中"
```

---

### Task 4: `FuzzyRetriever` 改喂 term + `word_similarity`

**Files:**
- Modify: `company-rag-rag/src/main/java/com/company/rag/rag/retriever/impl/FuzzyRetriever.java`
- Test: `company-rag-rag/src/test/java/com/company/rag/rag/retriever/impl/FuzzyRetrieverSqlTest.java`

**为什么喂 term 而不是整句**（真机实测决定性依据）：整句 `word_similarity('如何编写注释规约', content)` 最大值仅 0.333、`>0.3` 只有 3/425 条；term 化后 `word_similarity('注释规约', content)` 最大值 1.000、`>0.3` 命中 12 条。整句喂等于没有区分度。

**与 spec §2.3 验收项 3 的关系**：该验收项的"英文行为逐字不变"只约束**全文路**（走 tsquery 回退分支）。模糊路对英文同样改喂 term 是 spec §3.4 的明确要求，且实测英文 term 的 `word_similarity>0.3` 命中 26 条而原 `similarity>0.3` 命中 0 条 —— 英文侧同样是改善。

- [x] **Step 1: 写失败测试**

创建 `company-rag-rag/src/test/java/com/company/rag/rag/retriever/impl/FuzzyRetrieverSqlTest.java`：

```java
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
        // 每个 term 在 SELECT 与 WHERE 各一次，其后是阈值与 topK
        assertEquals(2 * bound.terms().size() + 2, bound.params().size());
        assertEquals(0.3, bound.params().get(bound.params().size() - 2));
        assertEquals(50, bound.params().get(bound.params().size() - 1));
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
        assertNull(retriever.buildSearchSql(TABLE, "Java", 50));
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
```

- [x] **Step 2: 跑测试，确认失败**

Run: `mvn -pl company-rag-rag test -Dtest='FuzzyRetrieverSqlTest' -Dsurefire.failIfNoSpecifiedTests=false`
Expected: 编译失败（`BoundSql` / `buildSearchSql` / `buildLegacySearchSql` / 双参构造不存在）

- [x] **Step 3: 改实现**

在 `FuzzyRetriever.java` 中补充 import：

```java
import com.company.rag.rag.config.KeywordSearchProperties;
import java.util.stream.Collectors;
```

把字段与 `retrieve` 方法整体替换。原代码：

```java
    private final JdbcTemplate jdbcTemplate;
    
    /**
     * 模糊匹配
     * @param query 查询文本
     * @param topK 返回数量
     * @return 检索结果
     */
    public List<RagResult.ChunkResult> retrieve(String query, int topK) {
        // 获取租户 schema 并拼接表名，确保租户隔离
        String schema = TenantSqlHelper.requireSchema();
        String table = TenantSqlHelper.getQualifiedTableName(schema, "vector_store");
        
        String sql = "SELECT id, content, metadata, " +
                "similarity(content, ?) AS score " +
                "FROM " + table + " " +
                "WHERE similarity(content, ?) > 0.1 " +
                "ORDER BY score DESC " +
                "LIMIT ?";
        
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, query, query, topK);
        return convertToChunkResults(rows);
    }
```

替换为：

```java
    private final JdbcTemplate jdbcTemplate;

    private final KeywordSearchProperties keywordProperties;

    /**
     * 模糊匹配
     * @param query 查询文本
     * @param topK 返回数量
     * @return 检索结果
     */
    public List<RagResult.ChunkResult> retrieve(String query, int topK) {
        // 获取租户 schema 并拼接表名，确保租户隔离
        String schema = TenantSqlHelper.requireSchema();
        String table = TenantSqlHelper.getQualifiedTableName(schema, "vector_store");

        if (!keywordProperties.isEnabled()) {
            BoundSql legacy = buildLegacySearchSql(table, query, topK);
            return convertToChunkResults(
                    jdbcTemplate.queryForList(legacy.sql(), legacy.params().toArray()));
        }

        BoundSql bound = buildSearchSql(table, query, topK);
        if (bound == null) {
            // 纯符号 / 单字 query：无可用关键词，整串相似度对中文恒 0，不打无效 SQL
            return List.of();
        }
        return convertToChunkResults(jdbcTemplate.queryForList(bound.sql(), bound.params().toArray()));
    }

    /**
     * 按关键词做模糊匹配：取各 term 与 content 的 word_similarity 最大值作为得分。
     *
     * <p>必须喂 term 而非整句：真机实测整句 word_similarity 最大值仅 0.333（阈值 0.3 下近乎全灭），
     * term 化后最大值可达 1.0 且有区分度。该谓词不走索引，依赖关键词数量上限控制成本。</p>
     *
     * @return 组装好的 SQL 与参数；无可用关键词时返回 {@code null}，由调用方降级为空结果
     */
    BoundSql buildSearchSql(String table, String query, int topK) {
        List<String> terms = KeywordExtractor.extract(query, keywordProperties.getMaxTerms());
        if (terms.isEmpty()) {
            return null;
        }

        String greatest = terms.stream()
                .map(t -> "word_similarity(?, content)")
                .collect(Collectors.joining(", "));

        String sql = "SELECT id, content, metadata, GREATEST(" + greatest + ") AS score "
                + "FROM " + table + " "
                + "WHERE GREATEST(" + greatest + ") > ? "
                + "ORDER BY score DESC "
                + "LIMIT ?";

        // 参数顺序：SELECT 的 term 组 → WHERE 的 term 组 → 阈值 → topK
        List<Object> params = new ArrayList<>();
        params.addAll(terms);
        params.addAll(terms);
        params.add(keywordProperties.getFuzzyThreshold());
        params.add(topK);
        return new BoundSql(sql, params, terms);
    }

    /** 修复前的整串相似度路径，仅在 rag.keyword.enabled=false 时作为回退开关使用。 */
    BoundSql buildLegacySearchSql(String table, String query, int topK) {
        String sql = "SELECT id, content, metadata, " +
                "similarity(content, ?) AS score " +
                "FROM " + table + " " +
                "WHERE similarity(content, ?) > 0.1 " +
                "ORDER BY score DESC " +
                "LIMIT ?";
        return new BoundSql(sql, List.of(query, query, topK), List.of());
    }

    /** 待执行 SQL 及其绑定参数；params 的顺序与 SQL 中 ? 的出现顺序严格一致。 */
    record BoundSql(String sql, List<Object> params, List<String> terms) {
    }
```

> 需补充 `import java.util.ArrayList;`（该文件原 import 段已有 `java.util.ArrayList`，确认后不重复添加）。

- [x] **Step 4: 跑测试，确认通过**

Run: `mvn -pl company-rag-rag test -Dtest='FuzzyRetrieverSqlTest' -Dsurefire.failIfNoSpecifiedTests=false`
Expected: `Tests run: 4, Failures: 0, Errors: 0`

- [x] **Step 5: 提交**

```bash
git add company-rag-rag/src/main/java/com/company/rag/rag/retriever/impl/FuzzyRetriever.java \
        company-rag-rag/src/test/java/com/company/rag/rag/retriever/impl/FuzzyRetrieverSqlTest.java
git commit -m "fix(rag): 模糊路由整串 similarity 改为 term 化 word_similarity"
```

---

### Task 5: 窄命令回归 + 真机只读验收

**Files:** 无新增（仅验证）

- [x] **Step 1: 跑本改动涉及的全部单测（窄命令，不跑全量 reactor）**

Run:
```bash
mvn -pl company-rag-rag test -Dtest='KeywordExtractorTest,FullTextRetrieverSqlTest,FullTextRetrieverBuildTsQueryTest,FuzzyRetrieverSqlTest' -Dsurefire.failIfNoSpecifiedTests=false
```
Expected: 四个测试类全绿，`Failures: 0, Errors: 0`，BUILD SUCCESS

- [x] **Step 2: 确认编排层未被破坏（这三个类覆盖三路节点与融合编排）**

Run:
```bash
mvn -pl company-rag-rag test -Dtest='RetrieveNodeTest,HybridRetrievalWorkflowTest,MultiRetrieveComponentsTest' -Dsurefire.failIfNoSpecifiedTests=false
```
Expected: 全绿。若 `RetrieveNodeTest` / `HybridRetrievalWorkflowTest` 出现编译错误，说明其中存在 `new FullTextRetriever(...)` 真实构造（核查结论为均为 `mock(...)`），按同样方式补第二个构造参数。

- [x] **Step 3: 真机只读验收 —— 全文路子串召回（对照修复前 to_tsquery 整句 = 0）**

Run:
```bash
docker exec docker-pgvector-1 psql -U postgres -d company_rag -c "SELECT ((content ILIKE '%注释%')::int + (content ILIKE '%规约%')::int) AS score, left(content,24) AS head FROM tenant_hufu_tenant.vector_store WHERE (content ILIKE '%注释%' OR content ILIKE '%规约%') ORDER BY score DESC LIMIT 3;"
```
Expected: 返回 3 行，`score >= 1` 且首行 `score = 2`。
对照基线（修复前全文路谓词）：
```bash
docker exec docker-pgvector-1 psql -U postgres -d company_rag -c "SELECT count(*) FROM tenant_hufu_tenant.vector_store WHERE content_tsv @@ to_tsquery('pg_catalog.simple','如何编写注释规约');"
```
Expected: `0` —— 二者差值即本次修复的召回增量。

- [x] **Step 4: 真机只读验收 —— 模糊路 term 化 word_similarity**

Run:
```bash
docker exec docker-pgvector-1 psql -U postgres -d company_rag -c "SELECT count(*) FROM tenant_hufu_tenant.vector_store WHERE GREATEST(word_similarity('注释',content), word_similarity('规约',content)) > 0.3;"
```
Expected: `> 0`。对照修复前谓词：
```bash
docker exec docker-pgvector-1 psql -U postgres -d company_rag -c "SELECT count(*) FROM tenant_hufu_tenant.vector_store WHERE similarity(content,'如何编写注释规约') > 0.1;"
```
Expected: `0`

> 第 3、4 步均为纯 `SELECT`，不写任何数据；若本地 pgvector 容器未运行（`docker ps` 无 `docker-pgvector-1`），如实记录"真机验收未执行（容器未启动）"，不得声称已验证。

- [x] **Step 5: 提交验证结论（若前序步骤产生过临时记录文件则跳过本步）**

```bash
git status --short
```
Expected: 无未提交的源码改动（本任务不产生代码变更，通常输出为空）。

---

## 验收对照（spec §2.3）

| spec 验收项 | 覆盖任务 |
|---|---|
| 1. 中文 query 全文路命中 > 0 | Task 3 Step 1（单测断言改道 ILIKE）+ Task 5 Step 3（真机对照） |
| 2. 中文 query 模糊路命中 > 0 | Task 4 Step 1 + Task 5 Step 4 |
| 3. 纯英文全文路 SQL 逐字一致 | Task 3 Step 1 `englishQueryKeepsTsQuerySql` + Step 4（既有 `buildTsQuery` 测试不改断言） |
| 4. 窄命令通过 | Task 5 Step 1 |
| 5. `enabled=false` 行为回退 | Task 3 Step 1 `disabledFallsBackToTsQueryEvenForChinese` + Task 4 Step 1 `disabledFallsBackToLegacySimilaritySql` |

## 明确不在本计划范围（spec §6.1）

1. `pg_jieba`/`zhparser` 真分词（需自建镜像 + 重建 8 个存量租户 schema 的 `content_tsv` 与触发器）。
2. Query 理解层（`2026-09-28` spec 的 M1–M3）。
3. CI 明文口令泄漏（`.workflow/流水线 -202607241741.yml:33`）与核心正确性 IT 在 CI 零覆盖 —— 用户已裁决另开一轮。

---

## 执行结果（2026-10-16 回填）

提交链（`feat/deploy-hardening`）：`fd1c9c9` → `f1b50bb` → `502a873` → `a32ef07` → `8bd9757`。

### 验收实测值

| 项 | 修复后谓词 | 修复前谓词 |
|---|---|---|
| 中文全文路 | ILIKE 分支返回 3 行，首行 `score=2` | `to_tsquery('pg_catalog.simple','如何编写注释规约')` = 0 |
| 中文模糊路 | `GREATEST(word_similarity('注释',content), word_similarity('规约',content)) > 0.3` = 105 条 | `similarity(content,'如何编写注释规约') > 0.1` = 0 条 |
| 窄命令 | `Tests run: 26, Failures: 0, Errors: 0` | — |
| 编排层 | `RetrieveNodeTest,HybridRetrievalWorkflowTest,MultiRetrieveComponentsTest` = 12/0/0 | — |

### 与计划的偏差（均为执行期裁决，已核实）

1. **Task 3 Step 4 之外多改一行**：`FullTextRetrieverBuildTsQueryTest.testNullQuery` 的 `invoke(obj, null)` 改为 `invoke(obj, (Object) null)`。理由：裸 null 被 JDK 当作 null 的 `Object[]` 传给 varargs，抛 `IllegalArgumentException`，该用例在 `f1b50bb` 基线上即为红（jshell 复现确认），与本计划改动无因果关系。断言三行未改。
2. **Task 3 追加 `a32ef07`**：ILIKE 分支补 `ORDER BY score DESC, id`，并对打分表达式（`+` 连接）与 WHERE（`OR` 连接）加结构断言、消除自反断言。理由：离散整数打分同分基数大，无 tie-breaker 会让下游排名归一化抖动；原测试改坏 joining 分隔符仍全绿。
3. **Task 4 Step 1 测试输入纠正**：`noTermsReturnsNullSql` 原文用 `"Java"`，但抽词器会抽出 ASCII 词 `Java`（非空），断言必假；改用纯符号 `"!?@#"`。同时 Step 4 期望值应为 `Tests run: 5`（原文写 4）。
4. **驳回一条评审建议**：不给 ILIKE 加 `ESCAPE '\'`。term 经 JDBC 绑定参数传入，不经过 SQL 字面量解析，`standard_conforming_strings` 对其无影响；显式 `ESCAPE '\'` 字面量反在 `scs=off` 会话下非法。

### 集成层补证（2026-10-16 追加）

新增 `company-rag-bootstrap/src/test/java/com/company/rag/bootstrap/KeywordRetrievalWiringIT.java`（`@IntegrationTest` + `-Dit.pg=true` 守卫，已纳入 `scripts/run-it.sh --all`），加载完整 bootstrap 上下文，6 项全绿：

| 用例 | 证明的事实 |
|---|---|
| `retrieversAndPropertiesAreRegistered` | 两个检索器与 `KeywordSearchProperties` 均由 `@ComponentScan("com.company.rag")` 注册，且配置 bean 唯一 |
| `keywordPropertiesBoundFromYaml` | 配置源里确实存在 `rag.keyword.enabled/max-terms/fuzzy-threshold` 三个键，且绑定值一致（仅断言绑定值无法区分「绑定成功」与「静默回落缺省」，故先断言键存在） |
| `bothRetrieversShareTheSamePropertiesBean` | 反射取字段，确认两个检索器注入的是容器同一单例（否则开关切换会出现两路行为分裂） |
| `chineseQueryRecallsRowsFromRealDatabase` | 真库中文全文路有命中，首行 `keywordScore >= 1`（ILIKE 分支打分是整数命中数） |
| `chineseQueryRecallsRowsFromFuzzyRetriever` | 真库中文模糊路有命中，首行得分 > 0.3 |
| `englishQueryStillUsesTsQueryPath` | 英文仍走 tsquery，首行 `keywordScore < 1`（ts_rank 是 real，可据此区分未误入 ILIKE 分支） |

变异验证（系统属性覆盖 `-Drag.keyword.enabled=false`，不改文件）：恰好 3 条转红 —— 配置绑定断言 + 中文两路召回断言；装配存在性与英文路径保持绿。还原后 `KeywordRetrievalWiringIT` + `MultiRetrieveIntegrationIT` = 10/0/0。

### 集成验证暴露的独立缺陷（不属本计划范围，待裁决）

用 `company_rag_app`（非 superuser、无 bypassrls）身份连真库时，中文与英文召回**全部为 0 行**；换 `postgres` 身份同一 SQL 返回 24 行。定位：

- `pg_tables` 显示 8 个租户 schema 的 `vector_store` 中 **7 个 `rowsecurity = t`**，唯独 `tenant_hufuinsky` 为 `f`。
- `pg_policies` 对 `vector_store` **零策略**；全仓 SQL 既无 `CREATE POLICY ... vector_store`，也无 `DISABLE ROW LEVEL SECURITY`。
- V1 迁移注释明确「vector_store 仅依赖 Schema 隔离，不使用 RLS」并只 `DROP POLICY`，**未** disable RLS。
- 表属主是 `postgres`（superuser 绕过 RLS），故本地用 `POSTGRES_USER=postgres` 跑一切正常；`k8s/configmap.yaml` 的生产值是 `company_rag_app` → 这 7 个 schema 的检索会**静默返回空**，无报错。

即：RLS 处于「已启用 + 无策略」状态，非属主角色看不到任何行。属仓库外的历史漂移，与本次检索改动无因果关系（本次改动前后同一身份都是 0 行）。

### 已知遗留

- `content ILIKE ?` 与 `word_similarity(?, content)` 均不走索引（顺序扫描），靠 `rag.keyword.max-terms`（默认 8）限制分支数；数据量到万级需重评表达式索引或 `pg_jieba`/`zhparser`。
- 模糊路 `ORDER BY score DESC` 未加 tie-breaker，与全文路 `FullTextRetriever` 不一致（执行期按计划保持，后续可统一）。
- 中文单字 query 抽出 0 个 term：全文路回落 tsquery 恒 0 命中、模糊路返回空列表，召回集与修复前一致，非回归。
- ~~`@SpringBootTest` 集成测试未在窄命令范围内执行，容器注入 `KeywordSearchProperties` 未实测~~ —— 已由 `KeywordRetrievalWiringIT` 补证（见上节）。
