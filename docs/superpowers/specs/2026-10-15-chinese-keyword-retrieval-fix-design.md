# 中文关键词检索修复（全文路 + 模糊路）设计 v1.0

> 日期：2026-10-15
> 类型：设计方案（Design Spec）
> 状态：已批准（三节逐节确认通过，用户裁决选定"方案一：只改 FullTextRetriever + FuzzyRetriever"）
> 范围：修复中文 query 下全文检索路与模糊匹配路双双 0 命中、导致混合检索实际退化为纯向量检索的缺陷。仅改动 2 个检索器 + 1 个抽词工具 + 1 个配置类，不引入 Query 理解层，不改对外契约。
> 关联：`2026-09-28-query-understanding-layer-design.md`（冻结，其 §2.1 实测 E1–E4 与本设计结论一致；本设计是其"最小修复"分支，不实现该 spec 的理解层）

---

## 1. 问题与根因

### 1.1 现象

`HybridRetrievalWorkflow` 声明三路并行召回（向量 / 全文 / 模糊），但在中文 query 下**全文路与模糊路实际恒 0 命中**，融合节点只拿到向量路结果 —— README 宣传的"向量 + 关键词加权融合"在生产语义下不成立。

### 1.2 真机实测证据（2026-10-15，`tenant_hufu_tenant`，425 chunks，只读 SELECT）

| # | 探针 | 命中数 | 结论 |
|---|---|---|---|
| E1 | `content_tsv @@ to_tsquery('pg_catalog.simple','如何编写注释规约')` | **0** | 中文整句走现有全文路必然落空 |
| E2 | `content_tsv @@ to_tsquery('pg_catalog.simple','注释规约')` | 3 | 仅当查询串恰好等于单个 token 才命中 |
| E3 | `content ILIKE '%注释%'` | 24 | 子串匹配是唯一有效的中文召回 |
| E4 | `similarity(content,'如何编写注释规约') > 0.1` | **0** | 模糊路对中文长 query 恒 0 |
| E5 | `word_similarity('注释规约', content) > 0.1` | 85 | 模糊路可救，但需换函数 |
| E6 | `word_similarity('如何编写注释规约', content)`：`>0.1`=153 / `>0.3`=3，max=**0.333** | — | **整句**喂 word_similarity 无区分度 |
| E7 | `word_similarity('注释规约', content)`：`>0.3`=12，max=**1.000** | — | **term 化**后才有有效区分带 |
| E8 | `EXPLAIN` ILIKE / word_similarity 谓词 | Seq Scan | 均不走 `gin_trgm_ops` 索引 |
| E9 | `pg_extension` | `plpgsql / vector / pg_trgm` | 无 zhparser/pg_jieba，`pgvector/pgvector:pg16` 官方镜像不含 |

### 1.3 根因（代码级）

1. **全文路**：`TenantServiceImpl.java:98,101` 用 `pg_catalog.simple` 建 `content_tsv` 与触发器。`simple` 配置不分中文词 → 一整段中文成为**单个词位**（实测 tsv 形如 `'前后端规约':9`）。而 `FullTextRetriever.buildTsQuery():96-98` 对不含空格、不含 ASCII 的中文句子只产出 1 个 term → `to_tsquery` 要求查询词位与文档词位**完全相等** → 恒 0 命中。
2. **模糊路**：`FuzzyRetriever.java:38` 用 `similarity(content, ?) > 0.1`。`similarity` 是**整串** trigram 相似度，长 query 对短 chunk 的相似度必然趋近 0（E4）→ 中文场景恒 0 命中。

### 1.4 一个关键的安全性事实（决定改动可行性）

`keywordScore` 字段全项目仅被赋值与透传（`FullTextRetriever:134`、`FuzzyRetriever:52`、`NormalizedResult:36`、`RagResult:25`），**不参与任何过滤或排序决策**；融合侧 `RankNormalizer:26` 按**排名**归一化（`1/(i+1)`），与原始分数量纲无关。

⇒ **改变两路检索器的打分口径（`ts_rank` / `similarity` → 命中词数 / `word_similarity`）对融合、重排与 `ResultFilter` 的 `scoreThreshold` 逻辑零影响。**

---

## 2. 目标、范围与验收标准

### 2.1 目标

在**不引入新依赖、不改数据库结构、不动编排与对外契约**的前提下，恢复中文 query 下全文路与模糊路的召回能力，使混合检索真正三路生效。

### 2.2 范围（严格收口）

| 改动 | 不改动 |
|---|---|
| `FullTextRetriever`：新增中文 term 抽取 + `ILIKE` 子串召回分支（双分支） | `RagQuery`（**零新字段**，无跨节点透传负担） |
| `FuzzyRetriever`：`similarity` → `word_similarity`，改喂 term，阈值重标 | `FullTextRetrieveNode` / `FuzzyRetrieveNode` / `VectorRetrieveNode` |
| 新增包级工具 `KeywordExtractor`（同包静态方法） | `RankNormalizer` / `ResultFuser` / `ResultFilter` / Rerank |
| 新增配置类 `KeywordSearchProperties`（`rag.keyword.*`） | 缓存 key、落库字段、`R<T>` 契约 |
| 补这 2 个检索器的单测 + 抽词器单测 | `TenantServiceImpl` 的 DDL / 触发器（`content_tsv` 原样保留，英文路继续用） |

**不做**（YAGNI 裁决）：Query 理解层、`searchTerms`/`originalQuery` 承载位、LLM 查询改写、意图路由。这些属 `2026-09-28` spec 的 M1–M3，其独有价值（超长/空 query 防护、可观测承载位）不是上线阻断项。本设计的抽词逻辑内聚在检索器侧，将来若落地理解层可直接上提复用。

### 2.3 验收标准（全部可执行）

1. 真机 `tenant_hufu_tenant`：query `如何编写注释规约` 走全文路命中 **> 0**（当前 0）。
2. 同一 query 走模糊路命中 **> 0**（当前 0）。
3. **纯英文/数字 query** 的 SQL 文本与结果与改动前**逐字一致**（走回退分支）；既有 `FullTextRetrieverBuildTsQueryTest` 全部断言保持绿色。
4. 窄命令通过：
   ```
   mvn -o -pl company-rag-rag test -Dtest='KeywordExtractorTest,FullTextRetrieverTest,FuzzyRetrieverTest,FullTextRetrieverBuildTsQueryTest'
   ```
   不跑全量 reactor 测试。
5. `rag.keyword.enabled=false` 时，两路 SQL 与行为回退到改动前。

### 2.4 明确接受的代价

| 代价 | 接受理由 | 兜底 |
|---|---|---|
| `ILIKE '%term%'` 与 `word_similarity` 均走 Seq Scan（E8） | 当前单租户最大 425 chunk，实测无感 | `rag.keyword.max-terms=8` 限制 OR 分支数 |
| 2-gram 无词义，产出噪声 term | 既有 `CrossEncoderReranker` + `ResultFilter` 收敛精度 | 不改排序，靠下游重排 |
| 万级数据量后 Seq Scan 成本上升 | 非本轮范围 | 记入 §6 后续项 |

---

## 3. 架构与组件设计

### 3.1 数据流（改动前后对比）

```
HybridRetrievalWorkflow
  ├─ VectorRetrieveNode   → VectorRetriever                【不变】
  ├─ FullTextRetrieveNode → FullTextRetriever ──┐          【内部改，签名不变】
  ├─ FuzzyRetrieveNode    → FuzzyRetriever ─────┤→ KeywordExtractor 【新增】
  ├─ NormalizeFuseNode    → RankNormalizer / ResultFuser   【不变，按 rank 归一化，量纲无关】
  └─ FilterNode           → ResultFilter                   【不变】
```

`retrieve(String query, int topK)` 签名保持不变 → 两个调用方 `FullTextRetrieveNode:44`、`RagSearchServiceImpl:215` **零改动**。

### 3.2 `KeywordExtractor`（新增，包 `com.company.rag.rag.retriever.impl`，包级可见）

```java
final class KeywordExtractor {
    /** 从 query 抽取检索关键词；null/空白/纯符号返回空 List，不抛异常。 */
    static List<String> extract(String query, int maxTerms)
}
```

抽词规则（顺序即优先级）：

1. **ASCII 词**：沿用现有正则 `[a-zA-Z0-9]+`（与 `buildTsQuery` 同一正则，保证英文行为不分叉）。
2. **中文**：对每段连续 CJK 字符做 **2-gram 滑窗**（长度 2、步长 1）。段长为 1 的单字**直接丢弃**（单字 `ILIKE` 噪声远大于收益）。
3. **去重 + 截断**：按 `maxTerms`（默认 8）截断，**ASCII 词优先保留**（区分度高于 2-gram）。

设计取舍：不建 interface、不加 `@Component`。纯静态工具、单一实现、无替换需求 —— 建接口属过度设计。

### 3.3 `FullTextRetriever`（双分支）

```
extract(query, maxTerms)
  ├─ 含 CJK term  → SQL-A：content ILIKE ? OR ...，打分 = 命中词数
  └─ 无 CJK term  → SQL-B：完全保留现有 to_tsquery('pg_catalog.simple') 路径
```

SQL-A（打分在 PG 端完成，避免把 topK 条正文拉回 Java 计数）：

```sql
SELECT id, content, metadata,
       ((content ILIKE ?)::int + (content ILIKE ?)::int + ...) AS score
FROM <tenant>.vector_store
WHERE (content ILIKE ? OR content ILIKE ? OR ...)
ORDER BY score DESC
LIMIT ?
```

- `score` 语义为"命中词数"，实测 E3/E7 证明"命中 2 词 > 命中 1 词"排序有效。
- **分支条件与参数个数（消歧）**：判据是 `extract` 结果中**是否含 CJK term**。中英混合 query 时，抽出的 ASCII 词与中文 2-gram **一起**进 SQL-A 做 ILIKE（不再同时走 tsquery，避免两路语义混淆）；仅当完全不含 CJK term 时才走 SQL-B。SQL-A 的占位符总数 = `2 × terms.size() + 1`（SELECT 打分一遍 + WHERE 过滤一遍 + LIMIT）。
- `buildTsQuery` / `escapeTsQuery` **原样保留**，供 SQL-B 分支与既有测试使用。

**转义铁律（防注入 + 防误伤）**：term 在 Java 侧绑定前**依次**转义 `\` → `%` → `_`（顺序不可颠倒，否则 `\%` 会被二次转义破坏），再包成 `%term%` 作为 `?` 参数值。SQL 文本中只出现占位符，**零字符串拼接**。schema 名仍走既有 `TenantSqlHelper.requireSchema()`。

### 3.4 `FuzzyRetriever`（改喂 term + `word_similarity`）

```sql
SELECT id, content, metadata,
       GREATEST(word_similarity(?, content), word_similarity(?, ...)) AS score
FROM <tenant>.vector_store
WHERE GREATEST(word_similarity(?, content), ...) > ?
ORDER BY score DESC
LIMIT ?
```

- **喂 term 而非整句**：E6/E7 是决定性依据 —— 整句 max 仅 0.333、`>0.3` 只有 3 条（近乎全灭）；term 化后 max=1.000、`>0.3` 命中 12 条，才有区分度。
- 阈值默认 **0.3**（term 化后的有效区分带）。
- 无 term 时（纯符号 / 单字 query）→ 直接返回空列表，**不打无效 SQL**。

### 3.5 配置 `rag.keyword.*`（新增 `KeywordSearchProperties`）

沿用 `EvalProperties` 范式（`@Data + @Component + @ConfigurationProperties`）：

| 键 | 默认 | 作用 |
|---|---|---|
| `rag.keyword.enabled` | `true` | 关闭 → 全文路只走 SQL-B、模糊路走原 `similarity>0.1` SQL，逐字节回退 |
| `rag.keyword.max-terms` | `8` | OR 分支数上限，兜 Seq Scan 成本 |
| `rag.keyword.fuzzy-threshold` | `0.3` | `word_similarity` 下限 |

配置写入 `company-rag-bootstrap/src/main/resources/application.yml` 基段（显式写出，与 `rag.agent.stream.*` 既有惯例一致）。

---

## 4. 错误处理

沿用现有降级语义，**不新增异常类型、不改对外错误契约**：

1. **节点级兜底已存在**：`FullTextRetrieveNode:56-59` 与 `FuzzyRetrieveNode` 同构逻辑为 `catch(Exception) → 空列表`。SQL-A / word_similarity 执行失败自动降级为空，主链路不受影响（宁缺不残）。
2. **抽词器不抛异常**：`null` / 空白 / 纯符号 → 空 List。全文路据此回退 SQL-B，模糊路据此返回空。
3. **注入与误伤防护**：ILIKE 转义在绑定前完成，杜绝用户输入含 `%` / `_` / `\` 导致的语法错误或意外全匹配。
4. **配置无需判空**：`KeywordSearchProperties` 始终注入（无 `@ConditionalOnProperty`），检索器内直接读字段，避免 NPE 分支。

### 4.1 必须交代的连带改动（构造函数签名）

`FullTextRetriever` / `FuzzyRetriever` 使用 `@RequiredArgsConstructor`。新增 `final KeywordSearchProperties` 字段会使构造函数由 `(JdbcTemplate)` 变为 `(JdbcTemplate, KeywordSearchProperties)`。

受影响的调用点已逐个核实（2026-10-15）：

- **会编译失败，必须改**：`FullTextRetrieverBuildTsQueryTest:24` 的 `new FullTextRetriever(null)` → 改为 `new FullTextRetriever(null, props)`（`props` 为直接 `new` 出的默认 `KeywordSearchProperties`，该测试用反射调私有方法，不需要真 DB）。
- **不受影响，无需改**：`RetrieveNodeTest:55,67` 与 `HybridRetrievalWorkflowTest:40-41` 均用 `mock(FullTextRetriever.class)` / `mock(FuzzyRetriever.class)` 创建替身，Mockito 不执行真实构造函数，签名变更对其无影响。
- **生产侧无需改**：两个检索器均由 Spring 构造注入，容器自动适配新签名。

---

## 5. 测试与验证

### 5.1 单元测试（正常 / 边界 / 异常三类）

| 测试类 | 场景 |
|---|---|
| `KeywordExtractorTest`（新） | 正常：中英混合抽词、ASCII 优先保留、2-gram 滑窗正确性。边界：单字丢弃、超 `maxTerms` 截断、重复 term 去重、CJK 段边界。异常：`null` / 空串 / 纯符号 → 空列表 |
| `FullTextRetrieverTest`（新，mock `JdbcTemplate`） | 含 CJK → 走 ILIKE 分支，并断言 `%`/`_`/`\` 被正确转义；纯英文 → 走 tsquery 分支（SQL 文本断言）；`extract` 空 → 回退 SQL-B |
| `FuzzyRetrieverTest`（新） | 有 term → 生成 `word_similarity` SQL 且阈值取自配置；无 term → 返回空列表且**不调用** `queryForList` |
| `FullTextRetrieverBuildTsQueryTest`（既有） | 构造参数更新后须**全绿**，作为"英文路逐字不变"的回归保护 |

### 5.2 窄命令验证（scoped，不跑全量 reactor）

```
mvn -o -pl company-rag-rag test -Dtest='KeywordExtractorTest,FullTextRetrieverTest,FuzzyRetrieverTest,FullTextRetrieverBuildTsQueryTest'
```

### 5.3 真机只读验收（手动执行一次，纯 SELECT，不改数据）

```
docker exec docker-pgvector-1 psql -U postgres -d company_rag -c "SELECT count(*) FROM tenant_hufu_tenant.vector_store WHERE content ILIKE '%注释%' OR content ILIKE '%规约%';"
```

预期 `> 0`，与 §1.2 E1（`to_tsquery` 整句 = 0）形成对照，证明缺陷已闭环。

---

## 6. 风险点（数据库 / 安全 / 租户）

| # | 风险 | 等级 | 处置 |
|---|---|---|---|
| R1 | ILIKE 与 word_similarity 走 Seq Scan，数据量增长后成本上升 | 中 | `max-terms=8` 限制分支数；万级数据需重评（引 `pg_jieba` 或表达式索引），列后续项 |
| R2 | SQL 注入 | 已规避 | 所有 term 经 `?` 占位符绑定 + Java 侧转义；schema 走 `TenantSqlHelper`；无用户输入进入 SQL 文本 |
| R3 | 租户隔离 | 不变 | 表名仍由 `TenantSqlHelper.requireSchema()` 拼接，RLS / Schema 隔离逻辑零改动 |
| R4 | 英文/数字 query 行为回归 | 低 | 回退分支保留原 SQL；既有 `buildTsQuery` 测试作为回归保护 |
| R5 | 2-gram 噪声 term 拉低精度 | 低 | 既有 CrossEncoder Rerank + `ResultFilter` 收敛，本轮不动排序 |

### 6.1 后续项（明确不在本轮）

1. 数据量达万级时评估 `pg_jieba`/`zhparser` 真分词（需自建镜像，牵连 Dockerfile / k8s / CI 与 8 个存量租户 schema 的 `content_tsv` 重建）。
2. 若落地 Query 理解层（`2026-09-28` spec），将 `KeywordExtractor` 上提为理解层产物并经 `RagQuery` 透传。
3. `CI 明文口令泄漏`（`.workflow/流水线 -202607241741.yml:33`）与 `核心正确性 IT 在 CI 零覆盖` 两项上线阻断问题，**用户已裁决本轮不处理，另开一轮**。

---

## 7. 方案对比（裁决留痕）

| 方案 | 内容 | 裁决 |
|---|---|---|
| **一（采纳）** | 只改 `FullTextRetriever` + `FuzzyRetriever`，加包级抽词器与配置 | 改动面最小、可用窄命令直接验证；方案二/三将来可在此之上叠加 |
| 二 | 装 `zhparser`/`pg_jieba` 做真中文分词 | 质量与性能上限最高，但 `pgvector/pgvector:pg16` 不含（E9），需自建镜像 + 重建 8 个存量 schema 的 tsv 与触发器，运维面扩张与"最小改动"冲突 |
| 三 | 按冻结 spec 落地完整 Query 理解层 M1 | 检索退化方案一即修完；理解层独有价值（超长/空 query 防护、可观测承载位）非上线阻断项，YAGNI，且改动面最大（含缓存 key 与落库取值口径两个易错点） |
