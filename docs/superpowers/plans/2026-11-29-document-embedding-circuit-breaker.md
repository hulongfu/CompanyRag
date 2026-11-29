# 文档向量化熔断收口 — 实施计划 v1

Spec: `docs/superpowers/specs/2026-11-29-document-embedding-circuit-breaker-design.md`（v2，待实施）
范围：`company-rag-document` 模块 + `prometheus-rules.yml` 1 条告警
验证策略：窄范围——只跑 `EmbeddingGatewayTest` / `DocumentPipelineRecoverTest` 与两个脚本门禁，不跑全仓套件、不跑 `-Pintegration-test`。

> **实施时优先遵守 spec §3.1 / §3.3 / §4.3 / §5.1 的「必须/禁止」措辞**，本文档只钉落地顺序、每步改动点与红绿判据。凡本文与 spec 冲突，以 spec 为准；本文对 spec 的**事实性订正**在 §0.2 逐条登记。

---

## 0. 实施前核验（已实地确认，2026-11-29）

### 0.1 与 spec 一致的事实

| 项 | 实测 |
|---|---|
| `VectorizeStep.java` 总行数 | 174（spec 记 174 ✓） |
| `EMBED_MAX_ATTEMPTS` / `EMBED_RETRY_BACKOFF_MS` | `:36` / `:39` ✓ |
| `embedWithRetry` / `isTransientEmbeddingError` / `sleepBeforeRetry` | `:107-123` / `:129-140` / `:143-152` ✓ |
| 重试 `log.warn` | `:117-118` ✓ |
| `ON CONFLICT` 幂等写入 | `:76` ✓ |
| `DocumentPipelineRecover` 三个 `@Value` | `:22` / `:26` / `:30` ✓ |
| `new VectorizeStep(...)` 全仓 2 处 | `VectorizeStepEmbedRetryTest:45`、`DocumentPublishApprovalPipelineIT:208` ✓ |
| `company-rag-document/pom.xml` 的 `resilience4j-spring-boot3` | `:33-37`，`spring-boot-starter-aop` 由 web starter 带入 ✓ |
| `application.yml` 熔断 default | `:187-190`（窗口 10 / 最少 5 / 50% / 30s）✓ |
| `prometheus-rules.yml` 分组 | `company-rag-availability` 在 `:21`，首条 `:24`，缩进 6 空格 ✓ |
| `scripts/check-alert-metrics.sh` 扫描前缀 | `:120` 仅 `(rag|agent_approval)_*` ✓（`resilience4j_*` 确为盲区） |

补充 jar 级核对（`javap` / `unzip -l`，本地仓库 `D:/programFile/ai-repository`，2026-11-29）：

| 项 | 实测 | 影响 |
|---|---|---|
| `resilience4j-spring6:2.2.0` 作用域 | `compile`（经 `resilience4j-spring-boot3` 传递） | Task 3 的 `CircuitBreakerAspect` 可直接 import，**pom 零改动**成立 |
| `CircuitBreakerAspect` 构造签名 | `(CircuitBreakerConfigurationProperties, CircuitBreakerRegistry, List, FallbackExecutor, SpelResolver)` | 与 `WorkflowHttpClientCircuitBreakerTest:48-53` 完全一致，配方可照抄 |
| `CallNotPermittedException` 工厂 | 仅 `createCallNotPermittedException(CircuitBreaker)`；**无** `createNoOpCircuitBreaker` | Task 1/5 用例的构造方式已按此写定 |
| `RetryConfig.Builder.ignoreExceptions` | 存在（可变参 `Class<? extends Throwable>...`） | Task 5 写法成立 |
| `CircuitBreakerMetricNames` 常量 | `resilience4j.circuitbreaker.state` / `.calls` / `.not.permitted.calls` / `.failure.rate` | Prometheus 侧即 `resilience4j_circuitbreaker_not_permitted_calls_total`，**spec §5.4 的指标名正确**，v1 的 `calls_total{kind="not_permitted"}` 确不存在 |

### 0.2 对 spec 的三处事实性订正（不改 spec 结论，只订正描述）

1. **`VectorizeStep` 没有显式构造器**。类上 `@RequiredArgsConstructor`（`:32`），构造签名由 `final` 字段自动生成。因此 spec §3.2「修改构造签名」**不需要写任何构造器代码**——只改字段类型即可，`DocumentPublishApprovalPipelineIT:208` 的 `new VectorizeStep(...)` 仍按 4 参编译（第 3 参类型换成 `EmbeddingGateway`）。§6.4 的「构造适配」实际只有一行参数替换。
2. **spec §3.2 说「迁移后 `VectorizeStep` 从 174 行降到约 110 行」**：删 2 常量 + 3 方法（约 60 行）后约 114 行，实现时以「职责收敛」为准，不追行数。
3. **`DocumentPipelineRecover.retryCache` 的 `Retry.of("pipeline-" + retryCache.size(), ...)`** 在并发首次调用下可能产生重名（resilience4j 允许重名，仅日志可读性受影响）。**本设计不改**（与本次目标无关），但 `DocumentPipelineRecoverTest` 不得依赖该名字做断言，避免把既有瑕疵固化成契约。

---

## 1. 改动清单

| # | 文件 | 改动 | Task |
|---|---|---|---|
| 1 | `company-rag-document/src/main/java/com/company/rag/document/pipeline/EmbeddingGateway.java`（新增） | `@Component` + `@RequiredArgsConstructor`；`embed(String, Long, Integer)` 加 `@CircuitBreaker(name="document-embedding")`；迁入 2 常量 + 3 private 方法 | Task 1/2/3 |
| 2 | `.../pipeline/VectorizeStep.java` | 删 2 常量 + 3 方法 + `EmbeddingModel` 字段；新增 `EmbeddingGateway` 字段；调用点改三参；类注释改「幂等编排步骤；重试与熔断见 `EmbeddingGateway`」 | Task 4 |
| 3 | `.../pipeline/DocumentPipelineRecover.java` | `RetryConfig` 加 `.ignoreExceptions(CallNotPermittedException.class)` + 1 import | Task 5 |
| 4 | `company-rag-document/src/test/java/.../pipeline/EmbeddingGatewayTest.java`（新增） | 共 6 用例：Task 1 先写 5 个（3 迁移 + 2 个 `CallNotPermitted`），Task 3 再补 1 个 AOP 织入守卫 | Task 1/2/3 |
| 5 | `.../pipeline/DocumentPipelineRecoverTest.java`（新增） | 2 用例（`ReflectionTestUtils` 先注入 3 个 `@Value` 字段） | Task 5 |
| 6 | `.../pipeline/VectorizeStepEmbedRetryTest.java` | 删除（3 用例已迁走） | Task 4 |
| 7 | `.../pipeline/DocumentPublishApprovalPipelineIT.java` | `:208` 第 3 参改 `new EmbeddingGateway(embeddingModel)` | Task 4 |
| 8 | `prometheus-rules.yml` | `company-rag-availability` 组内新增 1 条告警（带 `app: company-rag`） | Task 6 |
| 9 | `company-rag-document/pom.xml` / `application.yml` / `sql/` / `scripts/check-alert-metrics.sh` / `.gientech/harness/iron-rules.md` | **零改动** | — |

---

## 2. 前置决策（已定，实施时不再讨论）

1. **方案 A（独立 `EmbeddingGateway` Bean）**，不手工编排 `CircuitBreakerRegistry`，不在 `AiClientConfig.embeddingModel` 套装饰器（spec §2.1）。
2. **熔断器在 chunk 重试外层**：一次 `embed(...)` = 一次 chunk 的完整 4 次重试 = 1 个统计样本（spec §2.2）。
3. **不配 `fallbackMethod`**：向量化无降级语义，零向量会写脏 `vector_store` 并误标 `status=2`（spec §5.1）。
4. **`CallNotPermittedException` 原样上抛**，网关内不 catch、不包装（spec §4.4）。
5. **熔断器名 `document-embedding`**，继承 `default` 配置，不改 `application.yml`（spec §3.5 / §5.6）。
6. **日志字段与措辞逐字保留**，但**禁止**出现 `content` / 向量值（R9，spec §5.3）。
7. **不引入 `@RateLimiter`、不动检索侧 `rag` 熔断器**（spec §5.6）。

---

## 3. 任务顺序（TDD，逐层转绿）

### Task 0 — 基线：编译与既有测试绿态

```bash
mvn -o -q -pl company-rag-document -am test-compile
mvn -o -q -pl company-rag-document test -Dtest='VectorizeStepEmbedRetryTest,RetryStepRoutingTest,ResumeVectorizeTest'
```

判据：`Tests run` 全绿、0 失败。跑不通先修基线，不进入 Task 1（避免把既有红当成本次红）。

> **基线已实测（2026-11-29）**：两条命令均 `BUILD SUCCESS`，`Tests run: 20, Failures: 0, Errors: 0`（`ResumeVectorizeTest` 13 + `RetryStepRoutingTest` 4 + `VectorizeStepEmbedRetryTest` 3）。
> 不带 `-am` 也能跑：依赖模块的 jar 已装在本地仓库（`D:/programFile/ai-repository/com/company/company-rag-common/...jar`）。若换到干净仓库的机器上出现 `Non-resolvable` / 找不到 `company-rag-common`，先 `mvn -o -q -pl company-rag-document -am install -DskipTests`（`verify.sh:85` 同此顺序）。

### Task 1 — 红：`EmbeddingGateway` 骨架 + 5 个用例就位（第 6 个在 Task 3）

**为什么先建骨架**：测试引用 `EmbeddingGateway`，不建类无法编译，TDD 红必须能跑出断言失败而不是编译失败。

1. 新建 `EmbeddingGateway`，**只做透传**（无重试、无注解）：

```java
@Slf4j
@Component
@RequiredArgsConstructor
public class EmbeddingGateway {

    private final EmbeddingModel embeddingModel;

    public float[] embed(String content, Long chunkId, Integer chunkIndex) {
        return embeddingModel.embed(content);
    }
}
```

2. 新建 `EmbeddingGatewayTest`（`@ExtendWith(MockitoExtension.class)`，`@Mock EmbeddingModel`），本 Task 只写 **5 个**用例：
   - `transientServerErrorShouldRetryThenSucceed`：前两次 `20015`、第三次成功 → 返回 `{0.1f,0.2f}`，`embed` 调用 3 次
   - `nonTransientOtherErrorMustFailFast`：`401` → 立即抛且 message 含 `401`，调用 1 次
   - `persistentTransientErrorMustGiveUpAfterMaxAttempts`：4 次全 `20015` → 抛最后一次，调用 4 次
   - `callNotPermittedMustNotBeRetried`：mock 抛 `CallNotPermittedException.createCallNotPermittedException(CircuitBreaker.ofDefaults("document-embedding"))` 产生的实例 → `embed` 调用 **1 次**，`isInstanceOf(CallNotPermittedException.class)`

     > **API 已按 2.2.0 jar 核实**（`javap`）：`CallNotPermittedException` 只有静态工厂 `createCallNotPermittedException(CircuitBreaker)`，**不存在** `createNoOpCircuitBreaker`；构造器为 private。用例里用 `CircuitBreaker.ofDefaults("document-embedding")` 造一个未打开的熔断器只为拿实例，不参与断言。
   - `callNotPermittedMustNotBeWrapped`：同上，额外断言 `assertThatThrownBy(...).isExactlyInstanceOf(CallNotPermittedException.class)`（禁 `hasCause` 包裹形态）
   - `annotationMustTakeEffectThroughSpringAopProxy`：**本 Task 不写**（依赖 Task 3 的注解，写了必然红且原因不可辨），配方见 Task 3

   **测试数据构造约定**（沿用旧测试）：chunk 用 `Long chunkId = 1L`、`Integer chunkIndex = 1`，不 new `DocumentChunk`（网关只收三参，与实体解耦）。
3. 跑 `mvn -o -q -pl company-rag-document test -Dtest=EmbeddingGatewayTest`。

判据（红/绿分层，必须逐条对上，否则说明断言写漏）：

| 用例 | Task 1 期望结果 | 原因 |
|---|---|---|
| 3 个重试用例 | **红** | 骨架无重试：`embed` 只被调 1 次，与 `times(3)` / `times(4)` 断言冲突 |
| `callNotPermittedMustNotBeRetried` | **绿** | 骨架是纯透传，本就不重试。它是**防回归守卫**，不是 TDD 红灯；Task 2 加完重试后必须仍为绿（证明 `isTransientEmbeddingError` 没把 `CallNotPermittedException` 误判为瞬时错误） |
| `callNotPermittedMustNotBeWrapped` | **绿** | 同上，守卫「不包装」这条不变式 |

即本 Task 结束时应为 **3 红 2 绿**。若 3 个重试用例也绿，说明 `verify` 写成了 `atLeastOnce()` 之类的弱断言，必须回查。

> 步骤 3 的窄验证**不会**因 `VectorizeStepEmbedRetryTest` 编译失败：Task 1/2 全程不动 `VectorizeStep`，旧测试的 `new VectorizeStep(documentMapper, chunkMapper, embeddingModel, jdbc)` 仍按 4 参编译通过（已实测 `mvn -o -q -pl company-rag-document test-compile` 在当前工作区返回 0）。旧测试到 Task 4 才删。

### Task 2 — 绿：迁入重试逻辑（不含注解）

1. 从 `VectorizeStep` **原样搬入**（方法体逐字保留，仅参数化）：
   - 常量 `EMBED_MAX_ATTEMPTS = 4`、`EMBED_RETRY_BACKOFF_MS = 500L`（含原中文注释）
   - `private float[] embedWithRetry(String content, Long chunkId, Integer chunkIndex)`
     - `return embeddingModel.embed(content);`
     - `log.warn("Embedding 瞬时失败，准备重试 | chunkId={} | chunkIndex={} | attempt={}/{} | error={}", chunkId, chunkIndex, attempt, EMBED_MAX_ATTEMPTS, e.getMessage());`——**措辞与占位符顺序逐字不变**
   - `private boolean isTransientEmbeddingError(Throwable e)`：**一字不改**（只匹配 `20015` / `parameter is invalid`）
   - `private void sleepBeforeRetry(int attempt)`：**一字不改**
2. `embed(...)` 改为 `return embedWithRetry(content, chunkId, chunkIndex);`
3. 类 Javadoc 必须写明两条不变式（中文注释）：
   - 「熔断器统计单元是**一次 chunk 的业务成败**，故 `@CircuitBreaker` 必须落在本 public 方法上、而非 `embedWithRetry` 内部循环。」
   - 「`CallNotPermittedException` 必须原样上抛、不得包装，否则步骤级 `Retry` 会把它当普通失败重试（spec §4.4）。」

判据：`EmbeddingGatewayTest` 的 5 个用例**绿**。

### Task 3 — 绿：`@CircuitBreaker` + AOP 织入守卫用例

1. `EmbeddingGateway.embed` 加 `@CircuitBreaker(name = "document-embedding")`（无 `fallbackMethod`）。import `io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker`。
2. 补第 6 个用例 `annotationMustTakeEffectThroughSpringAopProxy`，**配方逐字照抄** `company-rag-workflow/src/test/java/com/company/rag/workflow/dsl/WorkflowHttpClientCircuitBreakerTest.java:34-56`（`AspectJProxyFactory` + 真实 `CircuitBreakerAspect` + `FallbackExecutor`/`DefaultSpelResolver`/`DefaultListableBeanFactory`，`setProxyTargetClass(true)`），差异只有：
   - registry：`slidingWindowSize(4)` / `minimumNumberOfCalls(4)` / `failureRateThreshold(50)` / `waitDurationInOpenState(Duration.ofSeconds(60))` / `permittedNumberOfCallsInHalfOpenState(1)`
   - 被测对象：`new EmbeddingGateway(mockEmbeddingModel)`，mock 持续抛 `new RuntimeException("400 - {\"code\":20015,...}")`
   - 断言：连续调用代理 4 次（每次内部 4 次重试全失败）后 `registry.circuitBreaker("document-embedding").getState() == OPEN`；再调用一次 → 抛 `CallNotPermittedException`；且 **`verify(embeddingModel, times(16)).embed(anyString())`**（4 次调用 × 4 次重试，第 5 次被拒后**新增 0 次**外呼）
   - 该用例需把 mock 的调用次数在「熔断打开后」清零再断言 0 次更直观：`clearInvocations(embeddingModel)` 后调用一次，`verify(embeddingModel, never()).embed(anyString())`

   注意：`resilience4j-spring6`（`CircuitBreakerAspect` 所在 jar）由 `resilience4j-spring-boot3` 传递引入，`company-rag-document` **无需改 pom**；若 IDE 报找不到类，先 `mvn -o -q -pl company-rag-document dependency:tree | grep spring6` 核实，**不要擅自加依赖**。

判据：6 个用例全绿。此用例是 spec §7 头号风险（注解静默失效）的唯一可执行守卫，**不得因为「跑得慢」或「配方复杂」而删减**。

### Task 4 — 绿：`VectorizeStep` 瘦身 + 调用方适配 + 删旧测试

1. `VectorizeStep` 删除：`EMBED_MAX_ATTEMPTS`、`EMBED_RETRY_BACKOFF_MS`、`embedWithRetry`、`isTransientEmbeddingError`、`sleepBeforeRetry`、`import org.springframework.ai.embedding.EmbeddingModel`。
2. 字段 `private final EmbeddingModel embeddingModel;` → `private final EmbeddingGateway embeddingGateway;`（`@RequiredArgsConstructor` 自动改构造）。
3. `:65` → `float[] embedding = embeddingGateway.embed(chunk.getContent(), chunk.getId(), chunk.getChunkIndex());`
4. 类 Javadoc 两处都要改（**漏第二处会让 Task 7 的 `grep EmbeddingModel` 反向核对假红**）：
   - 首行 `向量化步骤（可重试、幂等）` → `向量化步骤（幂等编排；重试与熔断见 EmbeddingGateway）`
   - `:27` 的 `<p>说明` 段末句「故本步骤绕过 PgVectorStore，直接用 JDBC + `EmbeddingModel` 手工入库」→ 改为「故本步骤绕过 PgVectorStore，直接用 JDBC 手工入库」，并补一句「本类不再感知重试次数、退避时长与熔断状态」
5. `DocumentPublishApprovalPipelineIT:208` → `new VectorizeStep(documentMapper, chunkMapper, new EmbeddingGateway(embeddingModel), jdbc);`（断言零改动）。
6. 删除 `VectorizeStepEmbedRetryTest.java`（3 用例已迁走，不留空壳）。
7. 全仓复查：`grep -rn "new VectorizeStep" --include=*.java .` 应只剩 IT 一处。

判据：
```bash
mvn -o -q -pl company-rag-document test-compile
mvn -o -q -pl company-rag-document test -Dtest='EmbeddingGatewayTest,RetryStepRoutingTest,ResumeVectorizeTest'
```
全绿；`VectorizeStep.java` 内 `grep -n "20015\|EMBED_MAX_ATTEMPTS\|Thread.sleep"` 应**零命中**。

### Task 5 — 红→绿：步骤级 `Retry` 不重试 `CallNotPermittedException`

1. **先写** `DocumentPipelineRecoverTest`（当前该类零测试）：
   - `@BeforeEach` 用 `ReflectionTestUtils.setField(recover, "retryIntervalMs", 1L)`、`"defaultMaxAttempts", 3`、`"vectorizeMaxAttempts", 3`。**必须注入**：裸 `new` 时 `maxAttempts=0` 会让 `RetryConfig` 构建抛 `IllegalArgumentException`（spec §6.2）。
   - `callNotPermittedMustNotBeRetried`：`AtomicInteger` 计数，action 抛 `CallNotPermittedException.createCallNotPermittedException(CircuitBreaker.ofDefaults("document-embedding"))` → 断言计数 == 1 且异常原样抛
   - `ordinaryExceptionShouldStillBeRetried`：action 抛 `new RuntimeException("boom")` → 断言计数 == `maxAttempts`（=3）
2. 跑测试 → 第 1 条**红**（当前会重试 3 次）、第 2 条绿。
3. `DocumentPipelineRecover.newRetry` 加 `.ignoreExceptions(CallNotPermittedException.class)` + import `io.github.resilience4j.circuitbreaker.CallNotPermittedException`（spec §3.3）。
4. 复跑 → 两条全绿。

> 成对用例是防回归关键：只测「熔断不重试」无法证明「普通异常仍重试」（spec §6.2）。

> **指标语义副作用（jar 核实）**：resilience4j 的 `Retry` 命中 `ignoreExceptions` 时按 **ignored** 计数（`AbstractCircuitBreakerMetrics` 内 `KIND_IGNORED`），不计入 failure。本次新增告警只数 `not_permitted` Counter，不受影响；但**后续若给 `document-embedding` 补「失败率 > 50%」类告警，必须知道这里的失败被记成了 ignored**，否则阈值恒不触发。

### Task 6 — 配置：Prometheus 告警

在 `prometheus-rules.yml` 的 `groups[0].rules`（`company-rag-availability`，`CompanyRagNoTraffic` 之后）追加，**缩进与既有条目一致（6 空格起 `- alert:`）**：

```yaml
      # 文档向量化熔断器持续拒绝调用：Embedding 供应商不可用（配额/宕机/Key 失效）
      # 用 not_permitted 计数器而非 state{state="open"}：open 态在无 HalfOpen 自动转移时会随振荡掉 0，for 判据不可靠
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

判据（三条都要跑，缺一不可）：

```bash
# ① YAML 可解析 + 条数 14 + 新告警唯一 + 规则级 labels 含 app/severity
python -c "import yaml;d=yaml.safe_load(open('prometheus-rules.yml',encoding='utf-8'));r=[x for g in d['groups'] for x in g['rules']];t=[x for x in r if x['alert']=='CompanyRagEmbeddingCircuitOpen'];l=t[0]['labels'] if len(t)==1 else {};print(len(r),len(t)==1,l.get('app')=='company-rag',l.get('severity')=='warning')"
# 期望输出：14 True True True

# ② 门禁脚本仍绿（确认本次改动没打断既有 rag_*/agent_approval_* 对账）
bash scripts/check-alert-metrics.sh   # 需应用在线；离线环境跳过并在灰度记录里标注
```

③ **指标名与 `name` 标签的机器断言（必做，不可降级为「看一眼输出」）**：

```bash
curl -s http://localhost:9081/actuator/prometheus > /tmp/m.txt
# 3.1 先看真实标签形态（不要凭想象写正则）
grep -E '^resilience4j_circuitbreaker_(not_permitted_calls_total|state)\{' /tmp/m.txt | head -8
# 3.2 断言 expr 里用到的选择器真实存在
grep -E '^resilience4j_circuitbreaker_not_permitted_calls_total\{' /tmp/m.txt \
  | grep -q 'name="document-embedding"' \
  && echo "绿：expr 选择器可命中" || echo "红：指标名或 name 标签与 expr 不符"
```

期望「绿」。

- 若 3.1 **完全没有** `not_permitted_calls_total` 行：`document-embedding` 熔断器还没被创建（该 Counter 在首次 `embed` 调用、registry 创建实例时才注册）——先触发一次文档发布再复采，不要直接判红。
- 若 3.1 有行但 3.2 红：`name` 与 `expr` 不一致，**必须回改 Task 6 的 `expr`**，不得放行。

**标签口径（已实测，勿再混淆）**：`expr` 里**只能**用 `name="document-embedding"`。`app: company-rag` 是告警**规则级 label**（`prometheus-rules.yml:29` 等既有条目同此写法），由 Prometheus 在告警评估时附加，**不是指标样本标签**，绝不能写进 `expr` 的选择器（写了恒为空、告警永不触发）。指标侧实际携带的是 micrometer common tag `application`（`application.yml:224-225`）。`app` 标签的正确性由步骤 ① 的 YAML 解析覆盖（解析后检查该告警的 `labels` 含 `app`），不靠 curl。

> **为什么必须手工补 ③**：`scripts/check-alert-metrics.sh` 的引用抽取与标签对账两处正则都写死为 `(rag|agent_approval)_*`（`:119` 与 `:151-152`），`resilience4j_*` 完全落在扫描盲区——指标名写错、`name` 拼错都**不会让门禁变红**。故 ③ 是这条告警在指标侧唯一的实质防线，灰度前必须执行并留痕。

### Task 7 — 收尾核对

1. 窄验证（spec §6.6 原样）：
```bash
mvn -o -pl company-rag-document -am compile
mvn -o -pl company-rag-document test -Dtest='EmbeddingGatewayTest,DocumentPipelineRecoverTest'
bash scripts/check-it-tags.sh
bash scripts/check-module-deps.sh
```
2. 反向核对：
   - `grep -rn "EmbeddingModel" company-rag-document/src/main/java/com/company/rag/document/pipeline/VectorizeStep.java` → 零命中
   - `grep -rn "fallbackMethod" company-rag-document/src/main/java` → 零命中
   - `grep -rn "log.error" company-rag-document/src/main/java/com/company/rag/document/pipeline/EmbeddingGateway.java` → 零命中（R9）
   - `grep -rn "content" company-rag-document/src/main/java/com/company/rag/document/pipeline/EmbeddingGateway.java` → 仅出现在方法参数与 `embeddingModel.embed(content)`，**不得出现在任何日志语句**
3. `DocumentPublishApprovalPipelineIT` 需 Testcontainers PG，**本轮不跑**，由维护者按 `docs/deployment/agent-tool-approval-gray-release.md` §1.2 灰度前流程本地跑一次（spec §6.6）。
4. 回写 spec：`状态：v2 … 待实施` → `v2（已实施 2026-11-29）`，并在 §八 改动清单旁注「实际落地与计划一致/差异点」。

---

## 4. 窄验证命令清单

```bash
# 基线
mvn -o -q -pl company-rag-document -am test-compile

# 本次新增/改动测试
mvn -o -q -pl company-rag-document test -Dtest=EmbeddingGatewayTest
mvn -o -q -pl company-rag-document test -Dtest=DocumentPipelineRecoverTest

# 回归（既有编排行为，零改动应保持绿）
mvn -o -q -pl company-rag-document test -Dtest='RetryStepRoutingTest,ResumeVectorizeTest,PipelineStepExecutorTemplateTest'

# 门禁
bash scripts/check-it-tags.sh
bash scripts/check-module-deps.sh
```

不跑 `mvn test` 全仓、不跑 `-Pintegration-test`、不跑 `DocumentPublishApprovalPipelineIT`。

---

## 5. 风险点（含数据库 / 权限 / 安全）

1. **高 — 注解静默失效**：`@CircuitBreaker` 只对 public 跨 Bean 调用生效。若有人把 `embed` 改成 `private`、或在 `VectorizeStep` 内 `new EmbeddingGateway(...)`，熔断会静默不生效。守卫是 `annotationMustTakeEffectThroughSpringAopProxy`（Task 3），**不可删**。
2. **中 — `CallNotPermittedException` 被包装**：网关内任何 `try/catch` 包装都会让 Task 5 的 `ignoreExceptions` 失效，退化成「熔断打开后仍重试 3 次、晚 2 秒落 FAILED」。守卫是 `callNotPermittedMustNotBeWrapped` + `DocumentPipelineRecoverTest` 成对用例。
3. **中 — 告警静默永不触发**：`check-alert-metrics.sh` 的两处正则（`:119` 引用抽取、`:151-152` 标签对账）都写死 `(rag|agent_approval)_*`，`resilience4j_*` 是盲区，脚本绿**不代表**告警可用。防线是 Task 6 的三条判据：① YAML 解析（含规则级 `app`/`severity`）、② 既有门禁仍绿、③ `curl` 样本行断言 `name="document-embedding"`。**③ 不可省略**；本次不改该脚本（保持「零脚本改动」边界），若后续要让 `resilience4j_*` 进门禁，另案提 PR 扩正则。
4. **中 — 部分写入残留**：熔断打开时前 N 个 chunk 已入库。**无需补偿**：`vector_store.chunk_id` 部分唯一索引 + `ON CONFLICT DO NOTHING`（`VectorizeStep.java:76`）保证重投幂等。后续维护者不得「顺手加清理逻辑」。
5. **低 — 构造签名变更遗漏调用方**：全仓仅 2 处，编译期即暴露（Task 4 第 7 步复查）。
6. **低 — 阈值对批处理偏敏感**：继承 default（窗口 10 / 最少 5 / 50%），需约 5 个 chunk 彻底失败才打开；一个 chunk 的 4 次重试只算 1 次失败（这正是熔断器必须在重试外层的原因）。
7. **数据库 / 权限**：本设计**不涉及**库表结构、SQL、权限模型变更；R3 的「30s 超时」条款仍为**范围外偏离**（`read-timeout: 300s`、无 TimeLimiter），另案处理，不得在验收时宣称 R3 整体闭环。
8. **安全（R9）**：`EmbeddingGateway` 的日志只允许 `chunkId / chunkIndex / attempt / 异常 message`，**禁止**打印 `content` 与向量值（租户数据）。Task 7 第 2 步的 grep 是该项的机械核对。