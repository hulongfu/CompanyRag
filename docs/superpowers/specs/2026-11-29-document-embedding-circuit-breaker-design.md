# 文档向量化熔断收口（R3 规则对齐）— 设计文档

日期：2026-11-29
状态：设计已确认，待实施
范围：`company-rag-document` 模块 + 1 条告警规则

---

## 一、问题：R3 规则与实现不一致

`.gientech/harness/iron-rules.md` R3 原文：

> 所有通过 Spring AI 发起的 LLM 调用（Chat / Embedding）必须使用 Resilience4j CircuitBreaker 包装，并配置合理的超时时间（默认 30 秒）。

实地核查结果（2026-11-29）：

| 调用点 | 熔断 | 证据 |
|---|---|---|
| `RagSearchServiceImpl.search` | 有 | `@CircuitBreaker(name = "rag")`，`:49` |
| `RagSearchServiceImpl.streamAnswer` | 有 | `@CircuitBreaker(name = "rag")`，`:144` |
| `RagSearchServiceImpl.retrieve` | 有 | `@CircuitBreaker(name = "rag")`，`:193` |
| `CrossEncoderReranker.rerank` | 有 | `@CircuitBreaker(name = "rerank")`，`:33` |
| `WorkflowLlmClient.chat` | 有 | `@CircuitBreaker(name = "workflow-llm")`，`:30` |
| `AgentApprovalResumeService` | 有 | 类内使用 |
| **`VectorizeStep` → `embeddingModel.embed`** | **无** | `VectorizeStep.java:111`，全模块无 CircuitBreaker |

结论：缺口精确地落在**文档向量化链路**。检索侧（读）有熔断，写入侧（写）没有。

### 1.1 为什么这是真实风险而非纸面合规问题

`VectorizeStep.embedWithRetry` 在 chunk 粒度重试 4 次、线性退避 500ms×尝试次数。一篇文档数百个 chunk，当 Embedding 供应商整体不可用（配额耗尽 / 服务宕机 / API Key 失效）时：

- 每个 chunk 都会走满 4 次重试，每次失败都真实打到供应商
- 一篇 500 chunk 的文档 = 2000 次无效外部调用
- 步骤级重试 `vectorize-max-attempts:3` 再乘 3 = 6000 次
- 文档级自愈 `DocumentPublishingSelfHealer` 冷却后重投，再乘一遍

熔断器的价值是把"供应商已确定不可用"这个事实**在第一次确认后短路掉后续所有调用**，而不是让每一层重试独立地重新发现一次。

---

## 二、方案选择

### 2.1 三种候选

| 方案 | 做法 | 判定 |
|---|---|---|
| A | 新增 `EmbeddingGateway` Bean，熔断包住整个重试循环 | **采纳** |
| B | 注入 `CircuitBreakerRegistry` 手工 `executeCallable` | 否 |
| C | 在 `AiClientConfig.embeddingModel` Bean 套装饰器 | 否 |

**否决 B**：仓内既有 6 处熔断全部使用注解（`RagSearchServiceImpl` / `CrossEncoderReranker` / `WorkflowLlmClient` / `AgentApprovalResumeService`），手工编排会成为孤例，且熔断与重试的嵌套顺序要在代码里肉眼确认。

**否决 C**：一处覆盖全链路看似最省代码，但会**同时拦检索路径**。检索侧 `RagSearchServiceImpl` 已有 `@CircuitBreaker(name="rag")`，叠加后形成双重熔断，故障时两级同时打开、恢复时互相等待。且用户已明确要求"熔断只拦批量向量化，单次检索路径不受影响，两者独立熔断器"。

### 2.2 为什么熔断器必须在重试循环外层

这是方案 A 的核心，也是最容易做错的地方。

熔断器统计的"失败单元"是**一次业务失败**，不是一次 HTTP 调用。若把熔断器放在 chunk 重试循环**内部**：

- 单个 chunk 的 4 次抖动会占满整个滑动窗口（默认窗口 10）
- 默认策略 `minimum-number-of-calls: 5` + `failure-rate-threshold: 50`，一个 chunk 出问题就可能误开熔断
- 熔断器会退化成"抖动放大器"

放在循环**外层**：一个 chunk 的 4 次重试整体算 1 次调用、1 次失败。需要约 5 个 chunk 彻底失败才打开熔断，这才是"供应商真的不可用"的语义。

### 2.3 为什么必须是跨 Bean 调用

`VectorizeStep.embedWithRetry` 是 `private`。Spring AOP 代理拦截不到 private 方法，**直接给 private 方法加 `@CircuitBreaker` 是静默无效的**——不会报错，注解就是不生效。这是方案 A 需要新增独立 Bean 而非在原类内加注解的根本原因。

---

## 三、架构与组件边界

### 3.1 新增 `EmbeddingGateway`

路径：`company-rag-document/src/main/java/com/company/rag/document/pipeline/EmbeddingGateway.java`

职责单一：把一段文本转成向量，并**独占**"重试 + 熔断"两件事。

```
EmbeddingGateway (@Component)
  ├─ 注入 EmbeddingModel
  ├─ public float[] embed(String content)     ← @CircuitBreaker(name="document-embedding")
  ├─ private float[] embedWithRetry(String content)
  ├─ private boolean isTransientEmbeddingError(Throwable e)
  └─ private void sleepBeforeRetry(int attempt)
```

从 `VectorizeStep` 原样迁入的成员：

- 常量 `EMBED_MAX_ATTEMPTS = 4`
- 常量 `EMBED_RETRY_BACKOFF_MS = 500L`
- `embedWithRetry` / `isTransientEmbeddingError` / `sleepBeforeRetry` 三个方法体逐字保留

`embed(String)` 方法体：

```java
@CircuitBreaker(name = "document-embedding")
public float[] embed(String content) {
    return embedWithRetry(content);
}
```

**不配 `fallbackMethod`**，理由见 §5.1。

### 3.2 改动 `VectorizeStep`

删除：

- 字段 `private final EmbeddingModel embeddingModel`
- 常量 `EMBED_MAX_ATTEMPTS` / `EMBED_RETRY_BACKOFF_MS`
- 方法 `embedWithRetry` / `isTransientEmbeddingError` / `sleepBeforeRetry`

新增：

- 字段 `private final EmbeddingGateway embeddingGateway`

修改：

- `execute()` 内 `float[] embedding = embedWithRetry(chunk);` → `float[] embedding = embeddingGateway.embed(chunk.getContent());`
- 构造签名 `(DocumentMapper, DocumentChunkMapper, EmbeddingModel, JdbcTemplate)` → `(DocumentMapper, DocumentChunkMapper, EmbeddingGateway, JdbcTemplate)`

迁移后 `VectorizeStep` 从 174 行降到约 110 行，职责收敛为"读 chunk → 写 vector_store → 更新文档状态"，不再知道重试几次、退避多久、何时熔断。

### 3.3 改动 `DocumentPipelineRecover`

`newRetry` 增加一行 `ignoreExceptions`：

```java
RetryConfig config = RetryConfig.custom()
        .maxAttempts(maxAttempts)
        .waitDuration(Duration.ofMillis(retryIntervalMs))
        .ignoreExceptions(CallNotPermittedException.class)
        .build();
```

新增 import `io.github.resilience4j.circuitbreaker.CallNotPermittedException`。

理由见 §4.2。

### 3.4 依赖：零改动

实测 `mvn -pl company-rag-document dependency:tree` 输出：

```
org.springframework.boot:spring-boot-starter-aop:jar:3.4.4:compile
  └─ org.aspectj:aspectjweaver:jar:1.9.23:compile
io.github.resilience4j:resilience4j-spring-boot3:jar:2.2.0:compile
  └─ io.github.resilience4j:resilience4j-spring6:jar:2.2.0:compile
```

`company-rag-document/pom.xml:34` 已声明 `resilience4j-spring-boot3`，AOP 代理链完整，**pom 不需要任何改动**。

### 3.5 熔断器命名

`document-embedding`，与既有 `rag` / `rerank` / `workflow-llm` 并列。

检索路径的 `rag` 熔断器不受任何影响——这就是"分级隔离"的落地点。

---

## 四、数据流与失败语义

### 4.1 正常路径

```
PipelineStepExecutorTemplate.runSteps
  └─ recover.executeWithRetry("VECTORIZE", vectorize=true, ...)    ← 步骤级重试，最多 3 次
      └─ VectorizeStep.execute(task)
          └─ for each chunk:
              embeddingGateway.embed(content)                      ← 熔断器 document-embedding
                └─ embedWithRetry: 最多 4 次，500ms×尝试次数 线性退避
                    └─ embeddingModel.embed(content)
```

熔断器位置：**chunk 级重试外层、步骤级重试内层**。

### 4.2 三层重试的真实语义

参数取证：

- chunk 级：`EMBED_MAX_ATTEMPTS = 4`（`VectorizeStep.java:39`），`EMBED_RETRY_BACKOFF_MS = 500L`（`:42`）
- 步骤级：`document.pipeline.retry.vectorize-max-attempts:3`（`DocumentPipelineRecover.java:30`），注意 resilience4j 的 `maxAttempts` 是**总尝试次数含首次**
- 步骤级间隔：`document.pipeline.retry.interval:1000`（`DocumentPipelineRecover.java:22`）
- 熔断半开等待：`wait-duration-in-open-state: 30s`（`application.yml:190`）
- 文档级：`DocumentPublishingSelfHealer` 的 `retry_count` 上限 + 分钟级冷却

| 层 | 触发条件 | 熔断关闭时 | 熔断打开时 |
|---|---|---|---|
| chunk 级（4 次，线性退避） | 仅 `20015` / `parameter is invalid` | 生效，对抗供应商抖动 | 不进入（熔断器在循环外层） |
| 步骤级（3 次，1000ms 固定间隔） | 任意异常 | 生效，对抗瞬时异常 | **立即放弃**（`ignoreExceptions`） |
| 文档级（`retry_count`） | 冷却期满 | 生效 | 生效——**这才是等供应商恢复的正确机制** |

### 4.3 为什么步骤级必须 `ignoreExceptions(CallNotPermittedException)`

**如果不加这一行**，熔断打开期间的真实行为是：

```
第 1 次 → CallNotPermittedException（立即）
  等 1000ms
第 2 次 → CallNotPermittedException（立即）
  等 1000ms
第 3 次 → CallNotPermittedException（立即）
  → 抛给模板，文档落 FAILED
```

而熔断器 30 秒后才进入半开。**在 2 秒的重试窗口内，熔断器不可能恢复**，所以这 3 次重试在数学上保证全部失败。

它的唯一效果是：让文档晚 2 秒落 FAILED，多打 2 条误导性日志。这不是"作用小"，是纯粹的无效功。更糟的是日志会让排查者以为"供应商连续 3 次报错"，而真相是"第 1 次之后我们主动不再调用"。

加上 `ignoreExceptions` 后，熔断打开 → 第一次即放弃 → 立即落 FAILED，由文档级自愈在分钟级冷却后重投。层次职责清晰：

- **步骤级重试**只处理秒级抖动
- **文档级自愈**负责等供应商恢复

### 4.4 `CallNotPermittedException` 绝不能被判为可重试

`isTransientEmbeddingError` 现有实现只匹配 `20015` / `parameter is invalid`，`CallNotPermittedException` 的 message 不含这两个特征，天然不会误判。

但这是**巧合而非契约**。设计固化为一条显式约束 + 一条单元测试断言（§6.1），防止将来有人放宽匹配规则让熔断退化成空转。

同时 `CallNotPermittedException` 必须**原样向上抛**，不得在 `EmbeddingGateway` 内部 catch 后包装——否则步骤级 `Retry` 会把它当作普通失败处理。

---

## 五、错误处理与可观测性

### 5.1 不设 fallbackMethod

`RagSearchServiceImpl.searchFallback`（`:120-133`）在检索侧返回"服务暂时繁忙"是合理的——检索是只读、可降级的。

但**向量化没有降级语义**。如果 `EmbeddingGateway` 也配 fallback 返回零向量或空数组：

- `VectorizeStep.execute` 会把它写进 `vector_store`
- 产生一批"看起来成功、实际永远检索不到"的脏向量
- `doc.setStatus(2)` 会把文档标成已完成

**这比失败更糟**。所以 `document-embedding` 熔断器只配 `name`，不配 `fallbackMethod`。

熔断打开 → `CallNotPermittedException` 原样上抛 → 步骤失败 → 文档落 FAILED → 由 `DocumentPublishingSelfHealer` 冷却后重投。失败是可见的、可恢复的。

### 5.2 部分写入的幂等性（既有保障，本设计不改）

一篇文档在写入第 300 个 chunk 时熔断打开 → 前 299 个 chunk 已在 `vector_store` 里。

重投时靠 `vector_store.chunk_id` 部分唯一索引 + `ON CONFLICT DO NOTHING`（`VectorizeStep.java:76`）跳过已写入的行。**无需清理残留**。

这条保障是现成的，本设计不新增，但必须记录，防止后续维护者误以为需要补偿逻辑。

### 5.3 日志

| 场景 | 处理 |
|---|---|
| chunk 级重试 | 保留现有 `log.warn`（`VectorizeStep.java:117`），迁移到 `EmbeddingGateway` 后逐字不改，含 `chunkId / chunkIndex / attempt / error` |
| 熔断打开 | **不新增手工日志**。`CallNotPermittedException` 由 `PipelineStepExecutorTemplate` 的 `catch (Exception e)` 记成 `log.error("后置段失败 \| taskId=... \| error=...")`（`:191-193`），error message 含熔断器名，足够定位 |

**R9 约束**：禁止在 `EmbeddingGateway` 内 `log.error` 打印 `content` 或向量值。文档内容属租户数据，日志中不得出现。

### 5.4 指标（满足 R10）

`resilience4j-spring-boot3` 自动把熔断器状态导出为 Micrometer 指标，`application.yml:210` 已 `include: prometheus`，**零配置**即得到：

```
resilience4j_circuitbreaker_state{name="document-embedding",state="open"}
resilience4j_circuitbreaker_calls_total{name="document-embedding",kind="not_permitted"}
resilience4j_circuitbreaker_failure_rate{name="document-embedding"}
```

### 5.5 新增告警规则

`prometheus-rules.yml` 现有 13 条告警全部围绕 RAG 请求 / 审批域，**没有一条覆盖熔断器状态**。新增：

```yaml
- alert: CompanyRagEmbeddingCircuitOpen
  expr: resilience4j_circuitbreaker_state{name="document-embedding",state="open"} == 1
  for: 5m
  labels:
    severity: warning
  annotations:
    summary: "文档向量化熔断器已打开超过 5 分钟"
    description: "Embedding 供应商持续不可用，文档发布将停在 FAILED，需检查供应商状态与 API Key 配额。"
```

`for: 5m` 是刻意的：熔断器 30 秒后自动半开试探，短暂抖动不该告警。5 分钟仍打开，说明供应商真的挂了或配额耗尽。

### 5.6 不改动的部分（显式登记）

- 检索侧 `RagSearchServiceImpl` 的 `@CircuitBreaker(name="rag")` 一字不动
- `DocumentPipelineRecover` 的步骤级重试**次数与间隔**不变（只加 `ignoreExceptions`）
- `DocumentPublishingSelfHealer` 的 `retry_count` 上限与冷却期不变
- `application.yml` 的 `resilience4j.circuitbreaker.configs.default` 不变（`document-embedding` 继承 default：窗口 10 / 最少 5 次 / 50% / 30s）
- 不引入 `@RateLimiter`。向量化是后台批处理，与用户请求争抢限流配额无意义；`rag-rate-limiter` 是 10 QPS 面向检索侧设计的，共享会误伤
- 不修改 `prometheus-rules.yml` 现有 13 条告警

---

## 六、测试策略

### 6.1 新增 `EmbeddingGatewayTest`（单元，无 Spring 上下文）

纯 Mockito，`@ExtendWith(MockitoExtension.class)`。

**从 `VectorizeStepEmbedRetryTest` 平移的 3 个用例**（迁移而非重写，保证行为等价）：

| 用例 | 断言 |
|---|---|
| `transientServerErrorShouldRetryThenSucceed` | 前两次 `20015`、第三次成功 → 返回向量，`embed` 调用 3 次 |
| `nonTransientOtherErrorMustFailFast` | `401` → 立即抛，`embed` 调用 1 次 |
| `persistentTransientErrorMustGiveUpAfterMaxAttempts` | 4 次全 `20015` → 抛最后一次，`embed` 调用 4 次 |

**新增 2 个用例**覆盖本设计引入的契约：

| 用例 | 断言 | 为什么必须有 |
|---|---|---|
| `callNotPermittedMustNotBeRetried` | 抛 `CallNotPermittedException` → `embed` 调用 **1 次**，异常原样上抛（`isInstanceOf`） | 固化"熔断打开 ≠ 供应商报错"契约，防止将来放宽匹配规则让熔断退化成空转 |
| `callNotPermittedMustNotBeWrapped` | 同上，额外断言未被包装成其他异常类型 | 防止包装后步骤级 `Retry` 把它当普通失败 |

### 6.2 新增 `DocumentPipelineRecoverTest`（单元）

`DocumentPipelineRecover` 当前**零测试**。补两个用例验证 §3.3 的修正：

| 用例 | 断言 |
|---|---|
| `callNotPermittedMustNotBeRetried` | action 抛 `CallNotPermittedException` → action 只执行 1 次 |
| `ordinaryExceptionShouldStillBeRetried` | action 抛普通 `RuntimeException` → 执行 `maxAttempts` 次 |

第二个用例是防回归关键——只测"熔断不重试"无法证明"普通异常仍重试"，必须成对。

### 6.3 删除 `VectorizeStepEmbedRetryTest`

3 个用例全部迁走后，文件**删除**，不留空壳。

理由：该文件注释明确写着"必须在单 chunk 粒度按错误特征重试"，这条职责已完整转移到 `EmbeddingGateway`。留一个同名空测试会让人以为 `VectorizeStep` 还有重试逻辑。

### 6.4 修改 `DocumentPublishApprovalPipelineIT:208`

```java
// 改前
VectorizeStep vectorizeStep = new VectorizeStep(documentMapper, chunkMapper, embeddingModel, jdbc);

// 改后
VectorizeStep vectorizeStep = new VectorizeStep(documentMapper, chunkMapper,
        new EmbeddingGateway(embeddingModel), jdbc);
```

仅构造适配，断言零改动。该文件已带 `@Tag("integration-test")`，`scripts/check-it-tags.sh` 不受影响。

### 6.5 不新增的测试（显式登记）

- **不写"熔断器真的打开"的集成测试**。触发需要 5 个 chunk 连续彻底失败，验证点在 resilience4j 自身而非本仓代码，成本高于收益。`resilience4j_circuitbreaker_*` 指标线上可直接观测。
- **不测 `prometheus-rules.yml` 新增告警**。仓内既有 13 条告警也无测试；`scripts/check-alert-metrics.sh` 只校验指标名存在性，本次新增的 `resilience4j_circuitbreaker_state` 是框架自动导出，该脚本会自然覆盖。
- **`VectorizeStep` 不新增测试**。现有 `ResumeVectorizeTest`、`RetryStepRoutingTest`、`DocumentPublishApprovalPipelineIT` 已覆盖其编排行为（状态推进、幂等、删除竞态）。

### 6.6 验证命令（最小范围）

```bash
# 1. 编译 document 模块
mvn -o -pl company-rag-document -am compile

# 2. 只跑本次涉及的单元测试
mvn -o -pl company-rag-document test \
  -Dtest='EmbeddingGatewayTest,DocumentPipelineRecoverTest'

# 3. IT 标签纪律
bash scripts/check-it-tags.sh

# 4. 模块依赖方向（零 pom 改动，应仍通过）
bash scripts/check-module-deps.sh
```

**不跑** `mvn test` 全仓、不跑 `-Pintegration-test`。

`DocumentPublishApprovalPipelineIT` 需要 Testcontainers 起 PG，属灰度前门禁范畴（`docs/deployment/agent-tool-approval-gray-release.md` §1.2），本轮改动只是构造签名适配，改完后由维护者按既有流程本地跑一次。

---

## 七、风险点

| 风险 | 等级 | 缓解 |
|---|---|---|
| Spring AOP 代理未生效导致熔断静默失效 | **高** | 熔断注解必须在 public 跨 Bean 方法上；`EmbeddingGateway` 是独立 `@Component`；实施后需确认启动日志出现 `document-embedding` 熔断器注册 |
| `CallNotPermittedException` 被误判为可重试 | 中 | `isTransientEmbeddingError` 只匹配 `20015`/`parameter is invalid`；§6.1 两个用例固化 |
| 步骤级重试空转（无 `ignoreExceptions`） | 中 | §3.3 修正 + §6.2 两个用例 |
| 构造签名变更遗漏调用方 | 低 | 全仓仅 2 处 `new VectorizeStep`（`VectorizeStepEmbedRetryTest:45` 将删除、`DocumentPublishApprovalPipelineIT:208`），编译期即暴露 |
| 熔断阈值对批处理场景偏敏感 | 低 | 继承 default（窗口 10 / 最少 5 / 50%），一个 chunk 的完整重试算 1 次失败，需约 5 个 chunk 彻底失败才打开 |

### 7.1 数据库 / 权限 / 安全风险

本设计**不涉及**数据库结构变更、权限模型变更、SQL 变更。

安全相关仅一条：§5.3 的 R9 约束——`EmbeddingGateway` 的异常与重试日志**不得**包含文档内容或向量值，只能记录 `chunkId / chunkIndex / attempt / 异常 message`。

---

## 八、改动清单

| 文件 | 改动 | 性质 |
|---|---|---|
| `company-rag-document/src/main/java/com/company/rag/document/pipeline/EmbeddingGateway.java` | 新增 | 代码（约 80 行） |
| `company-rag-document/src/main/java/com/company/rag/document/pipeline/VectorizeStep.java` | 删 3 方法 + 2 常量 + 1 字段，改构造与调用 | 代码（174 → 约 110 行） |
| `company-rag-document/src/main/java/com/company/rag/document/pipeline/DocumentPipelineRecover.java` | `RetryConfig` 加 `ignoreExceptions` + 1 import | 代码（+2 行） |
| `company-rag-document/src/test/java/com/company/rag/document/pipeline/EmbeddingGatewayTest.java` | 新增 5 用例 | 测试 |
| `company-rag-document/src/test/java/com/company/rag/document/pipeline/DocumentPipelineRecoverTest.java` | 新增 2 用例 | 测试 |
| `company-rag-document/src/test/java/com/company/rag/document/pipeline/VectorizeStepEmbedRetryTest.java` | 删除 | 测试 |
| `company-rag-document/src/test/java/com/company/rag/document/pipeline/DocumentPublishApprovalPipelineIT.java` | `:208` 构造适配 | 测试（1 行） |
| `prometheus-rules.yml` | 新增 1 条告警 | 配置 |
| `company-rag-document/pom.xml` | **零改动** | — |
| `application.yml` | **零改动** | — |
| `sql/` | **零改动** | — |
| `.gientech/harness/iron-rules.md` | **零改动**（R3 从此与实现一致） | — |

---

## 九、R3 闭环说明

本设计完成后，R3 的"所有 Spring AI 发起的 LLM 调用必须有熔断"在实现层面成立：

| 调用路径 | 熔断器 |
|---|---|
| 检索 / 重排 / 工作流 LLM | `rag` / `rerank` / `workflow-llm`（既有） |
| 文档向量化 | `document-embedding`（本次） |

R3 规则文本**不需要修改**——缺的是实现，不是规则。