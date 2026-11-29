# 文档向量化熔断收口（R3 规则对齐）— 设计文档 v2

日期：2026-11-29
状态：v2（已实施 2026-11-29）
范围：`company-rag-document` 模块 + 1 条告警规则

> **v2 修订记录**（相对 v1，依据 2026-11-29 独立评审）：
> - **S1**：v1 §3.1 把网关签名定为 `embed(String)`，但 §5.3 又要求日志"逐字不改、含 chunkId/chunkIndex"——String 签名拿不到这两个字段，自相矛盾。v2 定稿签名为 `embed(String content, Long chunkId, Integer chunkIndex)`（§3.1）。
> - **S2**：v1 §5.4 把被拒调用指标写成 `resilience4j_circuitbreaker_calls_total{kind="not_permitted"}`，反编译 `resilience4j-micrometer-2.2.0.jar` 证实不存在；且 §6.5 声称 `check-alert-metrics.sh` 会覆盖新指标，实际该脚本只抽取 `(rag|agent_approval)_*` 前缀，`resilience4j_*` 完全不在扫描范围。v2 修正指标名并登记门禁盲区 + 手工核对步骤（§5.4/§5.5/§6.5）。
> - **S3**：v1 告警用 `state{state="open"} == 1` + `for: 5m`。`automaticTransitionFromOpenToHalfOpenEnabled` 默认 false，持续故障下熔断器每 30s 在 OPEN↔HALF_OPEN 振荡，`for: 5m` 的连续性依赖采样运气，恰在批量持续失败（最需要告警）时可能永不触发。v2 改用 not_permitted 计数器 increase（§5.5）。
> - **W1**：v1 否决方案 B 的论据"手工编排是孤例"不实（`AgentApprovalResumeService` / `RagAgentService` 均为手工先例），且"既有 6 处熔断全部注解"漏算 `WorkflowHttpClient`、错计 `AgentApprovalResumeService`。v2 重写否决理由（§2.1）。
> - **W2**：v1 §9 宣称"R3 闭环"过度——R3 还要求"合理的超时时间（默认 30 秒）"，当前 `read-timeout: 300s`、无 TimeLimiter。v2 显式登记为范围外偏离（§9.1）。
> - **W3**：v1 §7 头号风险的缓解"确认启动日志出现熔断器注册"不可执行（resilience4j 不打该日志）。v2 改为仓内已有的 `AspectJProxyFactory` 真实织入测试（§6.1 用例 6）。
> - **P1–P5**：补 `app: company-rag` 标签与 YAML 嵌套说明；订正行号（`EMBED_MAX_ATTEMPTS` 在 `:36`、`EMBED_RETRY_BACKOFF_MS` 在 `:39`、模板 `log.error` 在 `:197-199`）；订正 §2.2 阈值算术（单 chunk 4 次 < minimum-number-of-calls 5，误开需 ≥2 个 chunk）；§6.2 注明 `@Value` 字段须先 `ReflectionTestUtils` 注入；P5 登记 `VectorizeStep` 类注释同步改（§3.2）。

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
| `WorkflowHttpClient.exchange` | 有 | `@CircuitBreaker(name = "workflow-http")`，`:57` |
| `AgentApprovalResumeService.resume` | 有 | 手工编排，`:255-256`（理由见 §2.1） |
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

**否决 B（v2 重写理由）**：仓内确有手工编排先例——`AgentApprovalResumeService:255` 与 `RagAgentService:253`，但二者的类注释都写明了手工的**被迫性**：SSE 场景下注解路径的分派取决于 classpath 上是否有 `resilience4j-reactor`（bootstrap 运行时**有**该 jar），熔断判定会被推迟到订阅时，届时响应头已写出、无法降级。向量化是同步批处理，不存在该约束，没有理由复制手工形态。注解方案的实质收益是熔断与重试的嵌套顺序由声明位置决定，不靠代码肉眼确认。

**否决 C**：一处覆盖全链路看似最省代码，但会**同时拦检索路径**。检索侧 `RagSearchServiceImpl` 已有 `@CircuitBreaker(name="rag")`，叠加后形成双重熔断，故障时两级同时打开、恢复时互相等待。且用户已明确要求"熔断只拦批量向量化，单次检索路径不受影响，两者独立熔断器"。

### 2.2 为什么熔断器必须在重试循环外层

这是方案 A 的核心，也是最容易做错的地方。

熔断器统计的"失败单元"是**一次业务失败**，不是一次 HTTP 调用。若把熔断器放在 chunk 重试循环**内部**：

- 单个 chunk 的 4 次抖动会占满滑动窗口的近一半（默认窗口 10）
- 按 default 配置（`minimum-number-of-calls: 5` + `failure-rate-threshold: 50`），单 chunk 最多贡献 4 次失败、不足 5 次最低样本，不会单独误开熔断；但**两个**各抖 2 次的 chunk 就能凑满 5 样本 × 100% 失败率把熔断打开——而这两个 chunk 其实最终都重试成功了
- 统计口径从"业务失败"漂移成"HTTP 调用失败"，熔断器退化成"抖动放大器"

放在循环**外层**：一个 chunk 的 4 次重试整体算 1 次调用、1 次失败。需要约 5 个 chunk 彻底失败才打开熔断，这才是"供应商真的不可用"的语义。

### 2.3 为什么必须是跨 Bean 调用

`VectorizeStep.embedWithRetry` 是 `private`。Spring AOP 代理拦截不到 private 方法，**直接给 private 方法加 `@CircuitBreaker` 是静默无效的**——不会报错，注解就是不生效。这是方案 A 需要新增独立 Bean 而非在原类内加注解的根本原因。该风险不止停留在文档层面，§6.1 用例 6 用真实 aspect 织入把它固化为可执行断言。

---

## 三、架构与组件边界

### 3.1 新增 `EmbeddingGateway`

路径：`company-rag-document/src/main/java/com/company/rag/document/pipeline/EmbeddingGateway.java`

职责单一：把一段文本转成向量，并**独占**"重试 + 熔断"两件事。

```
EmbeddingGateway (@Component)
  ├─ 注入 EmbeddingModel
  ├─ public float[] embed(String content, Long chunkId, Integer chunkIndex)
  │       ← @CircuitBreaker(name = "document-embedding")
  ├─ private float[] embedWithRetry(String content, Long chunkId, Integer chunkIndex)
  ├─ private boolean isTransientEmbeddingError(Throwable e)
  └─ private void sleepBeforeRetry(int attempt)
```

**签名定稿理由（S1）**：迁移要求"重试日志逐字保留"，而现有 `log.warn`（`VectorizeStep.java:117-118`）输出 `chunkId / chunkIndex`。若签名只收 `String content`，这两个字段在网关内不可得，"逐字不改"就是空话；若直接收 `DocumentChunk`，则把 MyBatis 实体耦合进网关、且暴露 content 之外的无关字段。定稿为三参签名：熔断统计不关心参数内容，日志字段完整保留，网关与实体解耦。

从 `VectorizeStep` 原样迁入的成员：

- 常量 `EMBED_MAX_ATTEMPTS = 4`（`VectorizeStep.java:36`）
- 常量 `EMBED_RETRY_BACKOFF_MS = 500L`（`:39`）
- `embedWithRetry` / `isTransientEmbeddingError` / `sleepBeforeRetry` 三个方法体逐字保留（仅按三参签名透传 `chunkId / chunkIndex` 给日志）

`embed(String, Long, Integer)` 方法体：

```java
@CircuitBreaker(name = "document-embedding")
public float[] embed(String content, Long chunkId, Integer chunkIndex) {
    return embedWithRetry(content, chunkId, chunkIndex);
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

- `execute()` 内 `float[] embedding = embedWithRetry(chunk);` → `float[] embedding = embeddingGateway.embed(chunk.getContent(), chunk.getId(), chunk.getChunkIndex());`
- 构造签名 `(DocumentMapper, DocumentChunkMapper, EmbeddingModel, JdbcTemplate)` → `(DocumentMapper, DocumentChunkMapper, EmbeddingGateway, JdbcTemplate)`
- 类注释（P5）：现首行"向量化步骤（可重试、幂等）"中的"可重试"随重试逻辑迁出，改为"幂等编排步骤；重试与熔断见 `EmbeddingGateway`"，防止后来人按旧注释在本类找重试代码。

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

实测 `mvn -pl company-rag-document dependency:tree` 输出（2026-11-29 复跑确认）：

```
org.springframework.boot:spring-boot-starter-aop:jar:3.4.4:compile
  └─ org.aspectj:aspectjweaver:jar:1.9.23:compile
io.github.resilience4j:resilience4j-spring-boot3:jar:2.2.0:compile
  └─ io.github.resilience4j:resilience4j-spring6:jar:2.2.0:compile
```

`company-rag-document/pom.xml:34` 已声明 `resilience4j-spring-boot3`，AOP 代理链完整，**pom 不需要任何改动**。

### 3.5 熔断器命名

`document-embedding`，与既有 `rag` / `rerank` / `workflow-llm` / `workflow-http` 并列。

检索路径的 `rag` 熔断器不受任何影响——这就是"分级隔离"的落地点。

---

## 四、数据流与失败语义

### 4.1 正常路径

```
PipelineStepExecutorTemplate.runSteps
  └─ recover.executeWithRetry("VECTORIZE", vectorize=true, ...)    ← 步骤级重试，最多 3 次
      └─ VectorizeStep.execute(task)
          └─ for each chunk:
              embeddingGateway.embed(content, chunkId, chunkIndex)  ← 熔断器 document-embedding
                └─ embedWithRetry: 最多 4 次，500ms×尝试次数 线性退避
                    └─ embeddingModel.embed(content)
```

熔断器位置：**chunk 级重试外层、步骤级重试内层**。

### 4.2 三层重试的真实语义

参数取证：

- chunk 级：`EMBED_MAX_ATTEMPTS = 4`（`VectorizeStep.java:36`），`EMBED_RETRY_BACKOFF_MS = 500L`（`:39`）
- 步骤级：`document.pipeline.retry.vectorize-max-attempts:3`（`DocumentPipelineRecover.java:30`），注意 resilience4j 的 `maxAttempts` 是**总尝试次数含首次**
- 步骤级间隔：`document.pipeline.retry.interval:1000`（`DocumentPipelineRecover.java:22`）
- 熔断半开等待：`wait-duration-in-open-state: 30s`（`application.yml:190`）
- 文档级：`DocumentPublishingSelfHealer` 的 `retry_count` 上限（默认 3）+ 分钟级冷却（默认 5 分钟）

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

但这是**巧合而非契约**。设计固化为一条显式约束 + 单元测试断言（§6.1），防止将来有人放宽匹配规则让熔断退化成空转。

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
| chunk 级重试 | 保留现有 `log.warn`（`VectorizeStep.java:117`），迁移到 `EmbeddingGateway` 后逐字不改，含 `chunkId / chunkIndex / attempt / error`——字段可得性由 §3.1 三参签名保证 |
| 熔断打开 | **不新增手工日志**。`CallNotPermittedException` 由 `PipelineStepExecutorTemplate` 的 `catch (Exception e)` 记成 `log.error("后置段失败 \| taskId=... \| error=...")`（`:197-199`），error message 含熔断器名，足够定位 |

**R9 约束**：禁止在 `EmbeddingGateway` 内 `log.error` 打印 `content` 或向量值。文档内容属租户数据，日志中不得出现。

### 5.4 指标（满足 R10）

`resilience4j-spring-boot3` 的 `CircuitBreakerMetricsAutoConfiguration` 自动把熔断器状态注册为 Micrometer 指标，`application.yml:210` 已 `include: prometheus`，**零配置**即得到以下家族（名称与标签按 `resilience4j-micrometer-2.2.0` 字节码核对，v2 修正 v1 的错误拼写）：

```
resilience4j_circuitbreaker_state{name="document-embedding",state="closed|open|half_open|..."}   # Gauge，每个 State 一条序列，当前态=1 其余=0
resilience4j_circuitbreaker_not_permitted_calls_total{name="document-embedding"}                  # Counter，被拒调用累计（无 kind 标签）
resilience4j_circuitbreaker_calls_seconds_count{name="document-embedding",kind="successful|failed|ignored"}  # Timer
resilience4j_circuitbreaker_failure_rate{name="document-embedding"}                               # Gauge
```

⚠️ v1 写的 `resilience4j_circuitbreaker_calls_total{kind="not_permitted"}` **不存在**：`calls` 是 Timer（Prometheus 名带 `_seconds`），其 kind 只有 successful/failed/ignored；被拒调用是**独立的** `not_permitted_calls` Counter。

### 5.5 新增告警规则

`prometheus-rules.yml` 现有 13 条告警全部围绕 RAG 请求 / 审批域，**没有一条覆盖熔断器状态**。新增一条，嵌入现有 `groups: - name: company-rag-availability` 的 `rules:` 列表（缩进与既有 13 条一致），并带 `app: company-rag` 标签（`alertmanager.yml` 的 `group_by` 含 `app`，缺失会落入独立分组、削弱归并）：

```yaml
- alert: CompanyRagEmbeddingCircuitOpen
  expr: increase(resilience4j_circuitbreaker_not_permitted_calls_total{name="document-embedding"}[10m]) > 0
  for: 5m
  labels:
    severity: warning
    app: company-rag
  annotations:
    summary: "文档向量化熔断器持续拒绝调用"
    description: "Embedding 供应商持续不可用，文档发布将停在 FAILED，需检查供应商状态与 API Key 配额。"
```

**为什么不用 `state{state="open"} == 1`（S3）**：`automaticTransitionFromOpenToHalfOpenEnabled` 默认 false，熔断器只在"有调用到来且 open 期满 30s"时才转 HALF_OPEN 试探。批量持续失败恰恰意味着调用密集——每 30s 就发生一次 OPEN→HALF_OPEN→OPEN 振荡，`state="open"` 序列随之掉 0，`for: 5m` 要求的连续性只能靠评估间隔碰运气采样，**在最需要告警的场景下可能永不触发**。not_permitted 是单调累计的 Counter，`increase[10m] > 0` 与采样时机无关。

**接受的代价（显式登记）**：一次短暂熔断事件（供应商抖动 <1 分钟后恢复）之后，`increase[10m]` 仍会在最长 10 分钟内保持 > 0，可能多触发一次 warning 级告警。可接受：被拒调用本身就说明"熔断短路了真实流量"，值得一条 warning 留痕；`for: 5m` 已过滤掉纯半开试探未产生拒绝的更轻微抖动。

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

**从 `VectorizeStepEmbedRetryTest` 平移的 3 个用例**（迁移而非重写，保证行为等价；调用点改为 `gateway.embed(content, chunkId, chunkIndex)`）：

| 用例 | 断言 |
|---|---|
| `transientServerErrorShouldRetryThenSucceed` | 前两次 `20015`、第三次成功 → 返回向量，`embed` 调用 3 次 |
| `nonTransientOtherErrorMustFailFast` | `401` → 立即抛，`embed` 调用 1 次 |
| `persistentTransientErrorMustGiveUpAfterMaxAttempts` | 4 次全 `20015` → 抛最后一次，`embed` 调用 4 次 |

**新增 3 个用例**覆盖本设计引入的契约：

| 用例 | 断言 | 为什么必须有 |
|---|---|---|
| `callNotPermittedMustNotBeRetried` | 抛 `CallNotPermittedException` → `embed` 调用 **1 次**，异常原样上抛（`isInstanceOf`） | 固化"熔断打开 ≠ 供应商报错"契约，防止将来放宽匹配规则让熔断退化成空转 |
| `callNotPermittedMustNotBeWrapped` | 同上，额外断言未被包装成其他异常类型 | 防止包装后步骤级 `Retry` 把它当普通失败 |
| `annotationMustTakeEffectThroughSpringAopProxy` | 用 `AspectJProxyFactory` + 真实 `CircuitBreakerAspect` 织入 `EmbeddingGateway`（registry 配窗口 4 / 最少 4 / 阈值 50），mock 的 `embeddingModel` 持续抛可重试异常，连续调用代理直至熔断打开；再调用一次 → 断言抛 `CallNotPermittedException` 且 mock 的**新增调用次数为 0** | §7 头号风险（注解静默失效）的**可执行**守卫。载体与织入配方逐字复用仓内 `company-rag-workflow/src/test/java/com/company/rag/workflow/dsl/WorkflowHttpClientCircuitBreakerTest.java`（含 `FallbackExecutor` / `DefaultSpelResolver` 装配；该文件在 workflow 模块，此处是配方照抄到新测试文件，不产生跨模块测试依赖）。前两个用例是"网关逻辑不重试 CallNotPermitted"，本用例才是"`@CircuitBreaker` 真的生效" |

### 6.2 新增 `DocumentPipelineRecoverTest`（单元）

`DocumentPipelineRecover` 当前**零测试**。补两个用例验证 §3.3 的修正。

前置：`DocumentPipelineRecover` 的三个 `@Value` 字段裸 `new` 时为 0（`maxAttempts=0` 会让 `RetryConfig` 构建抛 IllegalArgument、间隔退化为 0），须先用 `ReflectionTestUtils.setField` 注入 `retryIntervalMs`（建议 1ms，缩短用例耗时）、`defaultMaxAttempts`、`vectorizeMaxAttempts`。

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

### 6.5 不新增的测试与门禁盲区（显式登记）

- **不写"熔断器真的打开"的 Spring 容器级集成测试**。§6.1 用例 6 已在单测层面用真实 aspect 织入验证"注解生效 + 打开后零外呼"，容器级用例的增量只剩配置装配正确性，成本高于收益。
- **`prometheus-rules.yml` 新增告警：仓内门禁不覆盖，必须手工核对一次**。`scripts/check-alert-metrics.sh` 的抽取正则只匹配 `(rag|agent_approval)_*` 前缀（脚本 `extract_referenced`），**`resilience4j_*` 指标完全不在其扫描范围**——指标名写错时脚本不会红，这正是该脚本注释里定义的"静默永久失效"形态。因此灰度前必须手工执行一次：
  ```bash
  curl -s http://localhost:9081/actuator/prometheus | grep -E '^# TYPE resilience4j_circuitbreaker_(state|not_permitted_calls_total)'
  ```
  两个 `# TYPE` 行都存在才算通过（`not_permitted_calls_total` 家族在首次注册时即由 Counter 预注册，无需等真实拒绝发生）。是否扩展脚本纳入 `resilience4j_*` 属另案，不夹带进本设计。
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
| Spring AOP 代理未生效导致熔断静默失效 | **高** | 熔断注解在 public 跨 Bean 方法上；`EmbeddingGateway` 是独立 `@Component`；**由 §6.1 用例 6 用真实 `CircuitBreakerAspect` 织入做可执行断言**（v1 的"看启动日志"不可执行——resilience4j 默认不打印熔断器注册日志） |
| `CallNotPermittedException` 被误判为可重试 | 中 | `isTransientEmbeddingError` 只匹配 `20015`/`parameter is invalid`；§6.1 三个用例固化 |
| 步骤级重试空转（无 `ignoreExceptions`） | 中 | §3.3 修正 + §6.2 两个用例 |
| 告警指标名写错 → 告警静默永不触发 | 中 | 指标名已按 2.2.0 jar 字节码核对（§5.4）；门禁不覆盖该前缀，灰度前按 §6.5 手工 curl 核对 |
| 构造签名变更遗漏调用方 | 低 | 全仓仅 2 处 `new VectorizeStep`（`VectorizeStepEmbedRetryTest:45` 将删除、`DocumentPublishApprovalPipelineIT:208`），编译期即暴露 |
| 熔断阈值对批处理场景偏敏感 | 低 | 继承 default（窗口 10 / 最少 5 / 50%），一个 chunk 的完整重试算 1 次失败，需约 5 个 chunk 彻底失败才打开 |

### 7.1 数据库 / 权限 / 安全风险

本设计**不涉及**数据库结构变更、权限模型变更、SQL 变更。

安全相关仅一条：§5.3 的 R9 约束——`EmbeddingGateway` 的异常与重试日志**不得**包含文档内容或向量值，只能记录 `chunkId / chunkIndex / attempt / 异常 message`。

---

## 八、改动清单

> **实施回写（2026-11-29）**：下表全部条目按原设计落地，无偏离。两点登记：
> 1. 计划 Task 1 的「3 红 2 绿」实测为 **2 红 2 绿 + 1 绿**：`nonTransientOtherErrorMustFailFast` 在纯透传骨架下天然满足 `times(1)` 与 `hasMessageContaining("401")`，属计划对红灯集合的预测偏差，非断言写漏（Task 2 加完重试后仍为绿，断言强度不变）。
> 2. Task 6 判据 ①（YAML 解析）实测输出 `14 True True True`；判据 ② `check-alert-metrics.sh` 与 ③ `curl` 指标样本断言需应用在线，本轮离线未执行，已按计划在灰度前流程补做并留痕。

| 文件 | 改动 | 性质 |
|---|---|---|
| `company-rag-document/src/main/java/com/company/rag/document/pipeline/EmbeddingGateway.java` | 新增 | 代码（约 80 行） |
| `company-rag-document/src/main/java/com/company/rag/document/pipeline/VectorizeStep.java` | 删 3 方法 + 2 常量 + 1 字段，改构造、调用与类注释 | 代码（174 → 约 110 行） |
| `company-rag-document/src/main/java/com/company/rag/document/pipeline/DocumentPipelineRecover.java` | `RetryConfig` 加 `ignoreExceptions` + 1 import | 代码（+2 行） |
| `company-rag-document/src/test/java/com/company/rag/document/pipeline/EmbeddingGatewayTest.java` | 新增 6 用例 | 测试 |
| `company-rag-document/src/test/java/com/company/rag/document/pipeline/DocumentPipelineRecoverTest.java` | 新增 2 用例 | 测试 |
| `company-rag-document/src/test/java/com/company/rag/document/pipeline/VectorizeStepEmbedRetryTest.java` | 删除 | 测试 |
| `company-rag-document/src/test/java/com/company/rag/document/pipeline/DocumentPublishApprovalPipelineIT.java` | `:208` 构造适配 | 测试（1 行） |
| `prometheus-rules.yml` | 新增 1 条告警 | 配置 |
| `company-rag-document/pom.xml` | **零改动** | — |
| `application.yml` | **零改动** | — |
| `sql/` | **零改动** | — |
| `scripts/check-alert-metrics.sh` | **零改动**（盲区以手工核对兜底，扩展另案） | — |
| `.gientech/harness/iron-rules.md` | **零改动** | — |

---

## 九、R3 对齐说明

### 9.1 熔断条款闭环，超时条款显式偏离（W2）

本设计完成后，R3 的"**必须使用 Resilience4j CircuitBreaker 包装**"在实现层面成立：

| 调用路径 | 熔断器 |
|---|---|
| 检索 / 重排 / 工作流 LLM | `rag` / `rerank` / `workflow-llm`（既有） |
| 文档向量化 | `document-embedding`（本次） |

但 R3 的"**并配置合理的超时时间（默认 30 秒）**"当前**不满足**，且本设计不解决：`spring.http.client.read-timeout: 300s`（`application.yml:15`），无 resilience4j TimeLimiter。供应商"挂而不死"（连接建立但响应挂起）时，单次 Embedding 调用可占住管道线程最长 5 分钟，熔断器对这类"慢死"要等 read-timeout 触发后才计到失败。

登记为**范围外偏离**，理由：超时收口横跨全部 LLM 调用点（Chat 流式本就需要长超时），需要按调用点分级设计超时值，与本次"补熔断缺口"是两个独立问题，夹带会显著扩大改动面。另案处理，不在本设计闭环范围内宣称 R3 整体成立。
