# 文档解析主链路可观测性收口 — 实施计划 v2

Spec: `docs/superpowers/specs/2026-11-29-document-pipeline-step-metrics-design.md`（v2，待实施）
范围：`company-rag-document` 模块新增 1 个指标类 + `PipelineStepExecutorTemplate` 埋点 + `prometheus-rules.yml` 1 条告警 + 3 处测试构造适配
验证策略：窄范围——只跑 `DocumentPipelineMetricsTest` / `PipelineStepExecutorTemplateTest` / `ResumeVectorizeTest` / `RetryStepRoutingTest` 与两个脚本门禁，**不跑全仓 `mvn test`、不跑 `-Pintegration-test`、不跑 `DocumentPublishApprovalPipelineIT`**。
v1 → v2 修订：处理评审 2 严重 + 5 警告 + 4 建议，逐条见 §6。

> **实施时优先遵守 spec §3.1 / §4.1 / §4.2 / §4.3 / §5.2 的「必须 / 禁止」措辞**，本文只钉落地顺序、每步改动点与红绿判据。凡本文与 spec 冲突，以 spec 为准；**唯一例外**是 §0.2 已登记的**事实性订正**（spec 对库行为的描述与实测不符），这类条目**以本文为准**，并按 Task 7 第 4 步回写 spec。
>
> **Shell 前提**：本文所有命令含 `-Dtest='A,B'` 单引号与 `awk` 单引号脚本，**必须在 Git Bash 下执行**（本机 Windows 默认 `cmd` 会把单引号原样传给 Maven，得到"找不到测试类"的假失败）。

---

## 0. 实施前核验（已实地确认，2026-11-29，cwd `D:/tmp/CompanyRag`）

### 0.1 与 spec 一致的事实

| 项 | 实测 |
|---|---|
| `PipelineStepExecutorTemplate.runSteps` | `:153-168`，`pushState` 在 `:157`，`recover.executeWithRetry` 在 `:164-165` ✓ |
| `processTask` 免审末端 `markPublished` | `:133`；`catch (PipelineNotFoundAfterDelete)` `:134-137`；`catch (Exception)` `:138-141` ✓ |
| `processPostFlow` 末端 `markPublished` | `:191`；`return PipelineStatus.SUCCESS` `:192`；两个 catch `:193-196` / `:197-201` ✓ |
| `snapshot == null` / `assertFailClosed` | `:107-109` / `:214-225` ✓ |
| 构造器末位参数 `eventPublisher` | `:58`（新参数追加在其后）✓ |
| `PipelineNotFoundAfterDelete extends RuntimeException` | `:9` ✓ |
| 4 个步骤 Bean 的 `name()` 唯一事实源 | `ParseStepFileRef:22` / `ChunkStep:41` / `IngestStep:25` / `VectorizeStep:42` ✓ |
| `new PipelineStepExecutorTemplate(...)` 全仓 3 处 | `PipelineStepExecutorTemplateTest:66`、`ResumeVectorizeTest:80`、`DocumentPublishApprovalPipelineIT:217` ✓ |
| `PipelineStepExecutorTemplateTest` 构造早于 name() stub | 构造 `:66`、stub `:68-71` ⇒ **spec §4.4 的陷阱命中** ✓ |
| `ResumeVectorizeTest` / IT 装配顺序 | stub `:73-76` / `:191,194,206` 均在构造之前 ⇒ 无陷阱 ✓ |
| `micrometer-core` 在 document 模块 | `mvn -o -pl company-rag-document dependency:tree` → `io.micrometer:micrometer-core:jar:1.14.5:compile`（经 `resilience4j-micrometer`）⇒ **pom 零改动** ✓ |
| 同模块已有直接 import 先例 | `DocumentPipelineCompensation:6`、`DocumentPublishingSelfHealer:5` ✓ |
| `prometheus-rules.yml` 现有分组 | `availability`(3) / `performance`(2) / `capacity`(2) / `tool-approval`(7) = **4 组 14 条**；`tool-approval` 组起于 `:106` ✓ |
| `management.metrics.tags.application` | `application.yml:224-225` ✓ |
| `check-alert-metrics.sh` 扫描前缀 | `:120` 仅 `(rag|agent_approval)_*`；第 5 步对 `=~` 显式 `SKIP`（`:177`）✓ |
| 重试次数口径 | `application.yml:330-331` = `max-attempts: 2` / `vectorize-max-attempts: 3`（resilience4j 含首次 ⇒ 2 次 / 3 次尝试）✓ |
| 基线绿态（本机实测） | `mvn -o -pl company-rag-document test -Dtest='PipelineStepExecutorTemplateTest,ResumeVectorizeTest,RetryStepRoutingTest'` → `Tests run: 23, Failures: 0, Errors: 0`，`BUILD SUCCESS` ✓ |

### 0.2 对 spec 的事实性订正（不改 spec 任何结论）

1. **告警条数基线是 14 条、4 组**，不是 spec §5.1 隐含的"追加到第 4 组"。新增分组 `company-rag-document-pipeline` 后为 **5 组 15 条**，Task 6 的机器断言按 `15 / 5` 写。
2. **spec §4.4 的「三处构造点」已核实无遗漏**：另有两个测试类引用模板但不构造（`DocumentPipelineCompensationTest` / `DocumentPublishingSelfHealerTest` 只 mock 接口），故 `grep -rn "new PipelineStepExecutorTemplate"` 恒为 3 处，Task 3 的反向核对以此为准。
3. **`List.of(parseStep, chunkStep, ingestStep, vectorizeStep)` 的类型推导成立**：四个 mock 的静态类型分别是 `ParseStepFileRef` / `ChunkStep` / `IngestStep` / `VectorizeStep`，`List.of` 推导为公共父类型 `DocumentPipelineStep`，可直接传给构造器，无需显式 `List.<DocumentPipelineStep>of(...)`。若 IDE 报 `incompatible types`，再显式加类型参数（**不改测试语义**）。
4. **⭐ 空 `name()` 抛的是 `NullPointerException`，不是 `IllegalArgumentException`**（spec §4.4 / §6.1 用例 6 / 风险 6 均写成 IAE）。实测 `micrometer-core-1.14.5` 字节码（`D:/programFile/ai-repository/io/micrometer/micrometer-core/1.14.5/micrometer-core-1.14.5.jar`）：
   `Timer$Builder.tag(k,v)` → `AbstractTimerBuilder.tag` → `Tags.and(k,v)` → `Tag.of(k,v)` → `new ImmutableTag(k,v)`，而 `ImmutableTag.<init>` 只有两行 `Objects.requireNonNull(key/value)` ⇒ `NPE`。全链路无 `IllegalArgumentException`。
   **本条以本文为准**，用例 6 与风险 5 一律按 `NullPointerException` 写；Task 7 第 4 步回写 spec。**禁止为了让 IAE 断言变绿而在指标类里加范围外的显式 null 校验**——那属于 spec §8 之外的改动，且会掩盖真实失败点。
5. **spec §4.4 的两处装配行号偏小**，本文 §0.1 的实测值为准：`ResumeVectorizeTest` stub 在 `:73-76`（spec 写 `:71-74`）、IT stub 在 `:191,194,206`（spec 写 `:190-194`）。结论不变（均在构造之前、无陷阱），但回写 spec 时一并订正。

### 0.3 落地期新发现（spec v2 未覆盖，本计划必须处理）

| # | 发现 | 等级 | 处置 |
|---|---|---|---|
| N1 | **`PipelineStepExecutorTemplateTest` 的 `metrics` 必须与模板同时下移**：spec §4.4 只要求把模板构造移到 stub 之后，但 `metrics` 也要在 stub 之后构造（它才是调 `name()` 的那个）。若只挪模板、把 `metrics` 留在字段初始化/`setUp` 顶部，异常照样抛 | **警告** | Task 3 明确顺序：`stub 四个 name()` → `new DocumentPipelineMetrics(...)` → `new PipelineStepExecutorTemplate(..., metrics)` |
| N2 | **`recover` 计数器不能按"调用次数"计**（v1 的桩是错的）。`runSteps` 对 CHUNK / INGEST / VECTORIZE **各调一次** `executeWithRetry`（`:164`），`recover` 又是 mock、`setUp` 已 stub 为透传。若按"第 1 次调用抛"来模拟重试，抛的是 CHUNK 那一次 ⇒ 任务直接终止、INGEST/VECTORIZE 根本不执行，"该步 `count()==1` 且 `success`"永远红。重试语义必须做在**一次** `executeWithRetry` 调用**内部**（对第 2 个参数 `action` 首次抛、二次成功），并按第 0 个参数（步骤名，`:164`）限定只对目标步骤生效 | **严重** | Task 4 用例 2 按下方**已实测的桩形态**逐字实现，禁止自创按调用次数计数 |
| N5 | **埋点分层决定红灯分层**：Task 4 只做步骤级埋点，此时任务级 Counter 恒为 0。用例 1 的 `tasks{success}` 与用例 3 的"任务级同样 aborted"在 Task 4 **必然是红的**（`registry.get` 抛 `MeterNotFoundException`） | **警告** | Task 4 判据只声明"步骤级断言绿、任务级断言仍红"；任务级断言在 Task 5 才要求转绿。禁止为让 Task 4 全绿而提前写 `recordTask` |
| N6 | **`markPublished` 失败的两个场景不能共用一个 registry**：免审 `processTask` 与 `processPostFlow` 若写在同一个 `@Test` 内，`tasks{failed}` 会累加到 2，`isEqualTo(1)` 必红 | 警告 | Task 5 用例 5 拆成 5a / 5b 两个 `@Test`，各自 `setUp` 新建 registry |
| N7 | **用例 6「不产生任何序列」依赖构造器内的注册顺序**：只有"先遍历 steps 注册 Timer、再注册 3 个 Counter"，`name()` 返回 null 抛 NPE 时 Counter 才尚未注册 | 建议 | Task 2 把该顺序写成硬约束（见 Task 2 第 1 步） |
| N3 | **`processPostFlow` 用例需要 `assertFailClosed` 放行**：`setUp` 已 stub `jdbcTemplate.queryForObject("SELECT current_schema()", String.class)` 返回 `SCHEMA`，且 `task()` 带 `tenantSnapshot`，故 Task 5 用例 4 可直接调 `processPostFlow`，**无需额外桩**（已核对 `:181-189`） | 建议 | 无需额外动作，仅记录以免实施者重复加桩 |
| N4 | **`DocumentPipelineMetrics` 用 `List<DocumentPipelineStep>` 注入后，`DocumentPublishApprovalPipelineIT` 传入的是 mock + 真实 `VectorizeStep` 混合列表**：预注册会为 `PARSE/CHUNK/INGEST/VECTORIZE` 各建 2 个 Timer，`SimpleMeterRegistry` 无副作用，断言零改动成立 | 建议 | Task 3 直接传 `List.of(parseStep, chunkStep, ingestStep, vectorizeStep)`，不新建测试专用假步骤 |

---

## 1. 改动清单

| # | 文件 | 改动 | Task |
|---|---|---|---|
| 1 | `company-rag-document/src/main/java/com/company/rag/document/pipeline/DocumentPipelineMetrics.java`（新增） | `@Component`；两个指标名常量 + 三个 outcome 常量；构造期按 `List<DocumentPipelineStep>` 预注册 `steps × {success, failed}` 8 个 Timer 与 `{success, failed, aborted}` 3 个 Counter；`recordStep` / `recordTask` 带 outcome 取值校验 | Task 1/2 |
| 2 | `company-rag-document/src/test/java/.../pipeline/DocumentPipelineMetricsTest.java`（新增） | 7 个用例（spec §6.1 原样） | Task 1 |
| 3 | `.../pipeline/PipelineStepExecutorTemplate.java` | 构造器末位新增 `DocumentPipelineMetrics metrics`；`runSteps` 包住整轮重试并记 `recordStep`；`processTask` / `processPostFlow` 三处终态记 `recordTask`；新增 `java.time.Duration` import | Task 3/4/5 |
| 4 | `.../pipeline/PipelineStepExecutorTemplateTest.java` | 构造适配（含 N1 的**下移**）；新增 7 个 `@Test`（Task 4 的 4 个 + Task 5 的 3 个），该类由 6 个增至 13 个 | Task 3/4/5 |
| 5 | `.../pipeline/ResumeVectorizeTest.java` | `:80` 构造追加 metrics 参数 | Task 3 |
| 6 | `.../pipeline/DocumentPublishApprovalPipelineIT.java` | `:217` 构造追加 metrics 参数（断言零改动） | Task 3 |
| 7 | `prometheus-rules.yml` | 头部注释追加本组两行；新增分组 `company-rag-document-pipeline` + 1 条告警 | Task 6 |
| 8 | `company-rag-document/pom.xml` / `application.yml` / `sql/` / `scripts/check-alert-metrics.sh` / `.gientech/harness/*` | **零改动** | — |

---

## 2. 前置决策（已定，实施时不再讨论）

1. **方案 A**：独立 `DocumentPipelineMetrics` Bean，模板显式调用；不给 4 个 Step 加 `@Timed`、不用 `@Observed` AOP（spec §2.1）。
2. **Timer 包在 `recover.executeWithRetry` 外层**：一次步骤 = 一个样本、一个终态（spec §2.2）。
3. **outcome 三值** `success` / `failed` / `aborted`；`aborted` 专指 `PipelineNotFoundAfterDelete`（spec §2.3）。
4. **计时起点在 `pushState(...)` 之后**，`_sum` 不含状态落库耗时；该口径写进 `recordStep` javadoc（spec §4.1 / A2）。
5. **`recordTask(SUCCESS)` 必须是 try 块最后一条语句**，不得紧跟 `success(...)`（spec §4.2 / S1）。
6. **预注册**：`steps × {success, failed}` 8 Timer + 3 Counter；`aborted` Timer 懒创建（spec §4.3）。
7. **`catch (PipelineNotFoundAfterDelete)` 必须排在 `catch (RuntimeException)` 之前**，两个 catch 都原样 `throw e`（spec §4.1）。
8. **禁止 `tenant` / `schema` 标签**；禁止在指标类里维护第二份步骤名清单（spec §3.2 / §3.3）。
9. **告警只加一条**，`tasks_total` 不进任何 `expr`（spec §5.1）。

---

## 3. 任务顺序（TDD，逐层转绿）

### Task 0 — 基线：编译与既有测试绿态

```bash
mvn -o -q -pl company-rag-document -am test-compile
mvn -o -pl company-rag-document test -Dtest='PipelineStepExecutorTemplateTest,ResumeVectorizeTest,RetryStepRoutingTest'
```

判据：`Tests run: 23, Failures: 0, Errors: 0`（本机已实测，见 §0.1）。跑不通先修基线，不进入 Task 1。

### Task 1 — 红：`DocumentPipelineMetrics` 骨架 + 7 个用例就位

**为什么先建骨架**：测试引用新类，不建类无法编译；TDD 红必须是**断言失败**而不是编译失败。

1. 新建 `DocumentPipelineMetrics`，**只放契约、不做实现**：

```java
@Component
public class DocumentPipelineMetrics {

    /** 步骤耗时（Prometheus 家族名 rag_document_pipeline_step_duration_seconds） */
    static final String STEP_DURATION = "rag.document.pipeline.step.duration";
    /** 管道任务终态（Prometheus 家族名 rag_document_pipeline_tasks_total） */
    static final String TASKS = "rag.document.pipeline.tasks";

    static final String OUTCOME_SUCCESS = "success";
    static final String OUTCOME_FAILED = "failed";
    static final String OUTCOME_ABORTED = "aborted";

    private static final String TAG_STEP = "step";
    private static final String TAG_OUTCOME = "outcome";

    public DocumentPipelineMetrics(MeterRegistry meterRegistry, List<DocumentPipelineStep> steps) {
        // 骨架：不注册任何 meter
    }

    /** 记录一次步骤终态。elapsed 必须是整轮重试的总耗时，且不含 pushState 落库耗时。 */
    public void recordStep(String step, String outcome, Duration elapsed) {
        // 骨架：空实现
    }

    /** 记录一次管道执行终态。计数单位是"执行次数"，含补偿/自愈重放，不是文档篇数。 */
    public void recordTask(String outcome) {
        // 骨架：空实现
    }
}
```

2. 新建 `DocumentPipelineMetricsTest`（`SimpleMeterRegistry`，**无 Spring 上下文**），7 个用例逐字按 spec §6.1：

| # | 用例 | 断言 |
|---|---|---|
| 1 | `stepTimerMustExposeContractNameAndTags` | `recordStep("PARSE","failed",Duration.ofMillis(5))` 后 `registry.get("rag.document.pipeline.step.duration").tag("step","PARSE").tag("outcome","failed").timer().count() == 1` |
| 2 | `abortedMustNotInflateFailed` | 分别记 `aborted` / `failed` → 两个 Timer 各 `count()==1`，互不串 |
| 3 | `freshRegistryMustPreRegisterAlertedSeries` | 构造后、任何 record 之前：4 步 × `{success,failed}` 8 个 Timer 与 3 个 task Counter 全部存在，且每个 Timer `count()==0` |
| 4 | `renamedStepMustBeAutoPreRegistered` | 传入 `name()` 返回 `"NEWSTEP"` 的假步骤 → 该步骤 `success`/`failed` 序列同样预注册 |
| 5 | `taskCounterMustUseContractFamily` | `recordTask("success")` → `registry.get("rag.document.pipeline.tasks").tag("outcome","success").counter().count() == 1`（Micrometer 名**不带** `_total`） |
| 6 | `nullStepNameMustFailFast` | 传入 `name()` 返回 `null` 的假步骤 → **构造期**抛 `NullPointerException`（Micrometer `ImmutableTag` 走 `Objects.requireNonNull`，见 §0.2-4；**不是** `IllegalArgumentException`），且 registry 中不产生任何序列 |
| 7 | `unknownOutcomeMustReject` | `recordStep("PARSE","Failed",...)` 与 `recordTask("ok")` 均抛 `IllegalArgumentException`，且 registry 中不新增该标签值的序列 |

   假步骤写法（用例 4/6 共用）：

```java
private static DocumentPipelineStep stepNamed(String name) {
    return new DocumentPipelineStep() {
        @Override public String name() { return name; }
        @Override public void execute(PipelineTask task) { /* 不参与本测试 */ }
    };
}
```

   **断言写法统一用 `registry.find(...).timer()` / `.counter()` + `assertThat(x).isNotNull()`，不要用 `registry.get(...)`**：`get(...)` 未命中抛 `MeterNotFoundException`（运行异常），与本文"红必须是断言失败"的原则冲突，会让 Task 1 的红看起来像测试写坏了。

3. 跑 `mvn -o -pl company-rag-document test -Dtest=DocumentPipelineMetricsTest`。

判据（红绿分层，必须逐条对上）：

| 用例 | Task 1 期望 | 原因 |
|---|---|---|
| 1、2、5 | **红**（断言失败，非异常） | 空实现不注册任何 meter ⇒ `find(...).timer()` 返回 `null`，`isNotNull()` / `count()==1` 失败 |
| 3、4 | **红** | 无预注册 |
| 6 | **红** | 骨架构造不遍历 `steps`，不会抛异常（断言 `assertThatThrownBy` 失败） |
| 7 | **红** | 无取值校验，不抛异常 |

即 Task 1 结束应为 **7 红**。若某条已绿，说明断言写弱了（如用了 `registry.find(...).timer()` 且未断言非空），必须回查。

### Task 2 — 绿：实现 `DocumentPipelineMetrics`

1. 构造器：**先**遍历 `steps` 取 `name()`，对每步预注册 `{success, failed}` 两个 Timer（`Timer.builder(STEP_DURATION).tag(TAG_STEP, name).tag(TAG_OUTCOME, outcome).description(...).register(meterRegistry)`）；**再**注册 3 个 Counter（`{success, failed, aborted}`）。**这个顺序是硬约束**（N7）：用例 6 的"不产生任何序列"依赖 NPE 在 Counter 注册之前抛出。
2. `recordStep`：先校验 `outcome` ∈ 三值，否则 `throw new IllegalArgumentException("未知的管道步骤终态: " + outcome)`；再 `Timer.builder(STEP_DURATION).tag(TAG_STEP, step).tag(TAG_OUTCOME, outcome).register(meterRegistry).record(elapsed)`。
3. `recordTask`：同样的取值校验；`Counter.builder(TASKS).tag(TAG_OUTCOME, outcome).register(meterRegistry).increment()`。
4. **类注释必须写明三条口径**（spec §3.1 / §4.2 要求）：
   - `tasks_total` = **管道执行次数**，含补偿重放与自愈重投，**不得当文档处理量使用**；
   - 已知不可对账：`snapshot == null` / `assertFailClosed` 失败 / `pushState` 抛异常三种情况任务级记 `failed` 但无步骤级样本，`sum(tasks_total) ≠ sum(step_duration_count)` 是设计使然；
   - **禁止**加 `tenant` / `schema` 标签（基数 + 指标端点非租户隔离域，spec §3.2）。
5. **`recordStep` javadoc 必须写明**：`elapsed` 是整轮重试总耗时，**不含** `pushState` 落库耗时，禁止按"每步端到端耗时"解读。

判据：`DocumentPipelineMetricsTest` **7 个用例全绿**。

### Task 3 — 绿：构造器接入 + 3 处测试构造适配（不含埋点）

本 Task **只改签名与装配**，不改 `runSteps` / `processTask` / `processPostFlow` 的任何语句，目的是让 Task 4/5 的红灯可归因。

1. `PipelineStepExecutorTemplate` 构造器**末位**追加 `DocumentPipelineMetrics metrics`（`eventPublisher` 之后），字段 `private final DocumentPipelineMetrics metrics;`。
2. `PipelineStepExecutorTemplateTest`：把 `metrics` 与模板构造**一起下移**到四个 `name()` stub 之后（N1）：

```java
when(vectorizeStep.name()).thenReturn("VECTORIZE");
DocumentPipelineMetrics metrics = new DocumentPipelineMetrics(
        new SimpleMeterRegistry(), List.of(parseStep, chunkStep, ingestStep, vectorizeStep));
template = new PipelineStepExecutorTemplate(stateMapper, recover, jdbcTemplate,
        parseStep, chunkStep, ingestStep, vectorizeStep, publishService, eventPublisher, metrics);
```

3. `ResumeVectorizeTest:80` 与 `DocumentPublishApprovalPipelineIT:217`：仅在参数表末位追加 `new DocumentPipelineMetrics(new SimpleMeterRegistry(), List.of(parseStep, chunkStep, ingestStep, vectorizeStep))`（两处 stub 已在构造之前，**不需要移动顺序**）；**断言零改动**。
4. 若 `metrics` 需要跨用例复用，在测试类里留字段 `private DocumentPipelineMetrics metrics;` 并在 `setUp` 中赋值（`SimpleMeterRegistry` 每用例新建，避免计数跨用例串味）。

判据：

```bash
mvn -o -q -pl company-rag-document test-compile
mvn -o -pl company-rag-document test -Dtest='PipelineStepExecutorTemplateTest,ResumeVectorizeTest,RetryStepRoutingTest'
```

`Tests run: 23, Failures: 0, Errors: 0`（与 Task 0 完全一致，证明零行为变更）。

### Task 4 — 红→绿：步骤级埋点 `runSteps`

1. **先加 3 个用例**（用例 2 的两变体各占一个 `@Test`，故实际新增 4 个 `@Test`；`PipelineStepExecutorTemplateTest`，`metrics` 用真实 `DocumentPipelineMetrics` + 本用例可读的 `SimpleMeterRegistry`）：

| # | 用例 | 断言 |
|---|---|---|
| 1 | `happyPathNoApprovalRecordsFourSuccessStepsAndOneSuccessTask` | 免审模式跑通 → `PARSE/CHUNK/INGEST/VECTORIZE` 各 `outcome="success"` `count()==1`；**并** `tasks{outcome="success"} == 1`（后半条 Task 4 红、Task 5 绿，见 N5） |
| 2 | `exhaustedRetryMustCountAsSingleFailedStep` | 用例内重新 stub `recover`：变体 a「同一轮内首次抛、第二次成功」→ 该步 Timer `count()==1` 且 `outcome="success"`；变体 b「全部抛」→ `count()==1`、`outcome="failed"`（**两个变体都要有**，只测失败无法证明 Timer 在重试外层） |
| 3 | `deleteRaceMustRecordAbortedNotFailed` | 步骤抛 `PipelineNotFoundAfterDelete` → 该步 `outcome="aborted"` `count()==1`、`outcome="failed"` `count()==0`；**并**任务级同样 `aborted`（后半条 Task 4 红、Task 5 绿） |

   用例 2 的桩形态（N2，**已按 `runSteps:164` 签名核对，逐字采用**：第 0 参 = 步骤名、第 1 参 = `vectorize` 标志、第 2 参 = 待执行 `Supplier`；`DocumentPipelineStep.execute` 返回 `void`，故用 `doThrow/doNothing`）。两个变体**共用同一个 `recover` 桩**——它忠实模拟 resilience4j「同一次调用内最多 2 次尝试」，差异只在被测步骤自身失败几次：

```java
// 共用：recover 的 mock 在「一次调用内部」重试，而不是让调用本身失败
when(recover.executeWithRetry(eq("CHUNK"), anyBoolean(), any())).thenAnswer(inv -> {
    Supplier<?> action = inv.getArgument(2);
    for (int attempt = 1; ; attempt++) {
        try {
            return action.get();
        } catch (RuntimeException e) {
            if (attempt >= 2) {
                throw e;                    // 第 2 次仍失败 = 耗尽，向模板抛出
            }
        }
    }
});
```

```java
// 变体 a：底层首次失败、第二次成功 → Timer 必须只记 1 个样本且 outcome="success"
doThrow(new IllegalStateException("首次尝试失败")).doNothing().when(chunkStep).execute(any());
// 变体 b：底层每次都失败 → Timer 必须只记 1 个样本且 outcome="failed"
doThrow(new IllegalStateException("每次都失败")).when(chunkStep).execute(any());
```

   - 两个变体各写一个独立 `@Test`（或 `@Nested` 两个方法），各自新建 `SimpleMeterRegistry`。
   - 需补静态导入 `org.mockito.Mockito.doThrow` / `doNothing`；`eq` 与 `Supplier` 该文件已导入。
   - **禁止**写成"用 `AtomicInteger` 统计 `executeWithRetry` 被调用几次、第 1 次抛"（v1 的写法）：那等于让 CHUNK 那一次调用直接失败并终止整条链路（INGEST/VECTORIZE 不再执行），既测不出"重试后成功仍只算一个样本"，还会连带把同类 happy-path 断言打红。
   - 只对 `eq("CHUNK")` 覆盖，其余步骤仍走 `setUp` 的透传桩（`Strictness.LENIENT` 允许局部覆盖）。

2. 跑测试 → 用例 1/2/3 的**步骤级断言红**（Timer `count()==0`）。
3. 改 `runSteps`（spec §4.1 原样）：`long startedAt = System.nanoTime();` 放在 `pushState(...)` 之后；分支执行整段包进 `try`；`catch (PipelineNotFoundAfterDelete e)` 记 `OUTCOME_ABORTED` 后 `throw e`；`catch (RuntimeException e)` 记 `OUTCOME_FAILED` 后 `throw e`；正常路径记 `OUTCOME_SUCCESS`。新增 `import java.time.Duration;`。
4. 复跑 → 步骤级断言全绿，且既有 6 个用例仍绿。

判据（N5：本 Task 只允许步骤级转绿）：

- **步骤级**断言全部绿：4 个 Timer 的 `count()` / `outcome` 标签符合预期。
- **任务级**断言（用例 1 的 `tasks{success}`、用例 3 的"任务级同样 aborted"）**仍为红**——`recordTask` 在 Task 5 才埋。允许两种处置：把这两条断言临时注释并在 Task 5 第 1 步恢复，或把用例 1/3 的任务级断言写成"取到则断言、取不到说明尚未埋点"的显式 TODO 注释。**禁止**为让 Task 4 变绿而提前写 `recordTask`（会让 Task 5 失去红灯、风险 2 的守卫失效）。
- `runSteps` 内 `catch` 顺序（**不能用全文件 grep**，见 Task 7 第 2.4 步说明）：

```bash
awk '/private void runSteps/,/^    \}/' \
  company-rag-document/src/main/java/com/company/rag/document/pipeline/PipelineStepExecutorTemplate.java \
  | grep -n 'catch (PipelineNotFoundAfterDelete\|catch (RuntimeException'
# 期望恰好两行，且 PipelineNotFoundAfterDelete 的行号 < RuntimeException 的行号
# 现状（未埋点）为零命中、exit 1 —— 这是正常的，不是失败
```

### Task 5 — 红→绿：任务级埋点 `processTask` / `processPostFlow`

1. **先加 3 个用例**（N6：`markPublished` 失败必须拆两个 `@Test`，否则共享 registry 下 `tasks{failed}` 会累加到 2）：

| # | 用例 | 断言 |
|---|---|---|
| 4 | `postFlowFailureMustRecordFailedTaskAndRethrow` | `processPostFlow` 中 vectorize 抛异常 → `tasks{outcome="failed"} == 1`，且 `assertThatThrownBy(...).isInstanceOf(...)` 原异常类型仍上抛 |
| 5a | `markPublishedFailureInNoApprovalModeMustNotRecordSuccessTask` | 免审 `processTask`：让 `publishService.markPublished(...)` 抛异常 → `tasks{outcome="success"} == 0`、`tasks{outcome="failed"} == 1` |
| 5b | `markPublishedFailureInPostFlowMustNotRecordSuccessTask` | `processPostFlow`：同样让 `markPublished(...)` 抛 → `tasks{outcome="success"} == 0`、`tasks{outcome="failed"} == 1`，且原异常仍上抛 |

2. 跑测试 → 用例 4/5a/5b **红**（任务级计数全为 0）。
3. **恢复 Task 4 第 4 步临时让位的任务级断言**（用例 1 的 `tasks{success}`、用例 3 的任务级 `aborted`）。
4. 按 spec §4.2 逐点埋点，**位置逐字钉死**：

| 位置 | 新增 |
|---|---|
| `processTask` try 块**最后一条语句**（`publishService.markPublished(...)` 之后） | `metrics.recordTask(OUTCOME_SUCCESS)` |
| `processTask` `catch (PipelineNotFoundAfterDelete e)` 内 | `metrics.recordTask(OUTCOME_ABORTED)` |
| `processTask` `catch (Exception e)` 内（`fail(...)` 之后） | `metrics.recordTask(OUTCOME_FAILED)` |
| `processPostFlow` `publishService.markPublished(...)` 之后、`return PipelineStatus.SUCCESS` 之前 | `metrics.recordTask(OUTCOME_SUCCESS)` |
| `processPostFlow` `catch (PipelineNotFoundAfterDelete e)` 内 | `metrics.recordTask(OUTCOME_ABORTED)` |
| `processPostFlow` `catch (Exception e)` 内（`fail(...)` 之后） | `metrics.recordTask(OUTCOME_FAILED)` |

   **审批模式前置段末端（`pushState(PENDING_APPROVAL, ...)` 之后 `return`）不记终态**（spec §4.2）。
5. 复跑 → 13 个用例全绿（含第 3 步恢复的任务级断言）。

判据：`PipelineStepExecutorTemplateTest` 共 **13** 个用例全绿（既有 6 + Task 4 的 4（用例 2 两变体各一个 `@Test`）+ Task 5 的 3）；用例 5a/5b 必须先红后绿（若一开始就绿，说明 `recordTask(SUCCESS)` 误放在 try 块末尾以外的地方，或断言写弱）。

### Task 6 — 配置：`prometheus-rules.yml`

1. 在 `:1-19` 头部事件源清单追加本组两行（供人读；`check-alert-metrics.sh:119` 会先剔注释，不会假阳性）：

```yaml
# 文档入库主链路（DocumentPipelineMetrics，构造期预注册 steps×{success,failed} 与 {success,failed,aborted}）：
#   - rag_document_pipeline_step_duration_seconds{step,outcome=success|failed|aborted}_{count,sum,max}
#   - rag_document_pipeline_tasks_total{outcome=success|failed|aborted}（口径为"管道执行次数"，含补偿/自愈重放，不是文档篇数）
```

2. 文件末尾新增分组（缩进与既有分组一致，2 空格起 `- name:`、6 空格起 `- alert:`），内容照抄 spec §5.2，**不得改动表达式**（尤其：分子保留等值选择器 `{outcome="failed"}`，分母用 `=~"success|failed"`）。

3. 判据（三条都要跑）：

```bash
# ① YAML 可解析 + 5 组 15 条 + 新告警唯一 + 规则级 labels 含 app/severity（前提：cwd = 仓库根，需 pyyaml）
python -c "import yaml;d=yaml.safe_load(open('prometheus-rules.yml',encoding='utf-8'));g=d['groups'];r=[x for gr in g for x in gr['rules']];t=[x for x in r if x['alert']=='CompanyRagDocumentPipelineFailing'];l=t[0]['labels'] if len(t)==1 else {};print(len(g),len(r),len(t)==1,l.get('app')=='company-rag',l.get('severity')=='critical')"
# 期望输出：5 15 True True True
```

```bash
# ② 表达式静态核对（必须在仓库根目录执行，需 pyyaml）：分子必须是等值选择器、分母必须是正则选择器、且不得出现 outcome!="aborted"
# 说明：v1 用的 grep -A2 是空守卫——spec §5.2 的 expr 是 `expr: |` 多行块，-A2 只能看到 alert:/expr: |/( 三行，
#      两个 outcome 选择器都在第 4 行之后，抓不到任何东西。已改为直接对解析后的 expr 字符串做断言。
python -c "import yaml;d=yaml.safe_load(open('prometheus-rules.yml',encoding='utf-8'));e=[x['expr'] for gr in d['groups'] for x in gr['rules'] if x.get('alert')=='CompanyRagDocumentPipelineFailing'][0];print('EQ_OK' if '{outcome=\"failed\"}' in e else 'EQ_BAD','REGEX_OK' if '=~\"success|failed\"' in e else 'REGEX_BAD','NO_NEG_OK' if '!=\"aborted\"' not in e else 'NEG_BAD')"
# 期望输出：EQ_OK REGEX_OK NO_NEG_OK
# 若出现 EQ_BAD 而 REGEX_OK，说明实施时"顺手把分子也统一成正则"了 —— spec §4.3 明令禁止的静默失效形态，必须改回等值
```

```bash
# ③ 灰度前手工门禁（需实例在线；离线环境跳过并在灰度记录里标注）
bash scripts/check-alert-metrics.sh http://localhost:9081/actuator/prometheus
```

  - exit 4 = §4.3 预注册没生效（`{outcome="failed"}` 等值选择器找不到样本）→ 回查 Task 2 预注册是否漏了 `failed`；
  - exit 3 = 家族名与规则引用不一致 → 回查 Micrometer 名（`rag.document.pipeline.step.duration`，**不带** `_seconds`）；
  - 语法侧另按 `docs/deployment/agent-tool-approval-gray-release.md:306-311` 用 `prom/prometheus:v2.53.1` 镜像里的 `promtool check rules prometheus-rules.yml` 跑一次。

### Task 7 — 收尾核对与回写

1. 窄验证（spec §6.4 原样）：

```bash
mvn -o -pl company-rag-document -am compile
mvn -o -pl company-rag-document test -Dtest='DocumentPipelineMetricsTest,PipelineStepExecutorTemplateTest,ResumeVectorizeTest'
bash scripts/check-it-tags.sh
bash scripts/check-module-deps.sh
```

2. 反向核对（机械 grep，逐条留痕）：

```bash
# 2.1 禁止第二份步骤名清单
grep -n 'List.of("PARSE"' company-rag-document/src/main/java/com/company/rag/document/pipeline/DocumentPipelineMetrics.java   # 零命中
# 2.2 禁止租户标签
grep -nE '"tenant"|"schema"' company-rag-document/src/main/java/com/company/rag/document/pipeline/DocumentPipelineMetrics.java  # 零命中
# 2.3 禁止异常文本进指标
grep -n 'getMessage()' company-rag-document/src/main/java/com/company/rag/document/pipeline/DocumentPipelineMetrics.java         # 零命中
# 2.4 catch 顺序（必须限定在 runSteps 方法体内；前者行号必须小于后者）
# 反例（v1 写法，假守卫）：全文件 grep 会命中 processTask:134 / processPostFlow:193 两处既有
#   catch (PipelineNotFoundAfterDelete)，其行号恒小于 runSteps 内新增的 catch (RuntimeException)，
#   即使 runSteps 内部顺序写反也照样"通过"。
awk '/private void runSteps/,/^    \}/' company-rag-document/src/main/java/com/company/rag/document/pipeline/PipelineStepExecutorTemplate.java \
  | grep -n 'catch (PipelineNotFoundAfterDelete\|catch (RuntimeException'   # 期望恰好两行且顺序正确
# 2.5 SUCCESS 记在 markPublished 之后
grep -n 'markPublished\|recordTask' company-rag-document/src/main/java/com/company/rag/document/pipeline/PipelineStepExecutorTemplate.java
# 2.6 构造点仍为 3 处且都带 metrics
grep -rn 'new PipelineStepExecutorTemplate' --include=*.java .
# 2.7 零改动面
git status --porcelain -- company-rag-document/pom.xml company-rag-bootstrap/src/main/resources/application.yml sql/ scripts/check-alert-metrics.sh   # 应为空
```

3. `DocumentPublishApprovalPipelineIT` 需 Testcontainers 起 PG，**本轮不跑**，由维护者按 `docs/deployment/agent-tool-approval-gray-release.md` §1.2 灰度前流程本地跑一次。
4. 回写 spec：`状态：v2（待复审，未实施）` → `v2（已实施 2026-11-29）`，并在 §4.4 旁注「实际落地与计划一致 / 差异点」。**必须一并订正 spec 的三处事实错误**（本文 §0.2 已登记，勿遗漏）：
   - §4.4 / §6.1 用例 6 / 风险 6 的 `IllegalArgumentException` → `NullPointerException`（§0.2-4）
   - §4.4 的 `ResumeVectorizeTest:71-74` → `:73-76`，IT `:190-194` → `:191,194,206`（§0.2-5）
   - §5.1 隐含的"追加到第 4 组"→ 实际基线 4 组 14 条、新增后 5 组 15 条（§0.2-1）

---

## 4. 窄验证命令清单

```bash
# 基线（Task 0）
mvn -o -q -pl company-rag-document -am test-compile
mvn -o -pl company-rag-document test -Dtest='PipelineStepExecutorTemplateTest,ResumeVectorizeTest,RetryStepRoutingTest'

# 新增指标类契约（Task 1/2）
mvn -o -pl company-rag-document test -Dtest=DocumentPipelineMetricsTest

# 埋点行为 + 既有编排回归（Task 4/5）
mvn -o -pl company-rag-document test -Dtest='PipelineStepExecutorTemplateTest,ResumeVectorizeTest'

# 门禁（零 pom 改动应仍绿）
bash scripts/check-it-tags.sh
bash scripts/check-module-deps.sh

# 告警（需实例在线）
bash scripts/check-alert-metrics.sh http://localhost:9081/actuator/prometheus
```

不跑 `mvn test` 全仓、不跑 `-Pintegration-test`、不跑 `DocumentPublishApprovalPipelineIT`。

---

## 5. 风险点（含数据库 / 权限 / 安全）

1. **高 — `catch` 顺序写反**：`RuntimeException` 在前会让删除竞态记成 `failed`，且**编译通过、只测正向路径的单测全绿**。守卫是 Task 4 用例 3（先红后绿）+ Task 7 第 2.4 步 grep（**必须用 `awk` 限定 `runSteps` 方法体**，全文件 grep 是假守卫，见该步说明）。
2. **高 — `recordTask(SUCCESS)` 位置错**：放在 `success(...)` 之后（而非 try 块末尾）时，`markPublished` 抛异常会让同一篇文档同时记 success 与 failed，`tasks_total` 与文档数不可比。守卫是 Task 5 用例 5a/5b（先红后绿）。
3. **高 — 忘记预注册或漏 `failed`**：灰度时 `check-alert-metrics.sh` exit 4；若跳过该脚本直接上线，规则恒不匹配 ⇒ **告警永不触发**（本仓已定性的静默永久失效）。守卫是 Task 1/2 用例 3 + Task 6 判据 ③。灰度清单必须写明「本告警要用人工触发一次失败来验证真的会响」。
4. **中 — Timer 包进 `recover` 的 lambda 内层**：失败率被重试倍数放大（切分/落库 2 倍、向量化 3 倍），普通 DB 抖动即可把告警推到 50% 以上。守卫是 Task 4 用例 2 变体 a（重试后成功仍 `count()==1`）。
5. **中 — mock 未 stub `name()` 就构造 metrics**：Micrometer `ImmutableTag` 走 `Objects.requireNonNull` ⇒ 构造期抛 **`NullPointerException`**（**不是** `IllegalArgumentException`，见 §0.2-4；两者都不会产生 `step=""` 垃圾序列）。守卫是 Task 1 用例 6 + Task 3 的 N1 顺序。**注意别为把断言改成 IAE 而加范围外的 null 校验。**
6. **中 — 有人给指标加 `tenant` / `schema` 标签**：序列基数随租户线性膨胀；指标端点是 9081 管理端口，一旦端口暴露策略变更即成信息泄露面。守卫是类注释 + Task 7 第 2.2 步 grep；评审按 R10 / spec §3.2 直接打回。
7. **中 — 新参数插在构造器中间**：3 处测试/IT 编译失败，或参数顺序错位导致静默传错对象。约束：**追加末位**。
8. **低 — `tasks_total` 被当"文档处理量"解读**（看板 / runbook）：补偿重放与自愈重投会让数值大于文档数。守卫是类注释 + spec §5.1 标注要求。
9. **数据库 / 权限 / 安全**：
   - **零 DDL、零 SQL 改动**，不触碰 `sql/init.sql`、`sql/migrations/`、`SchemaMigrationConfig`，不涉及 D2「三处同步」。
   - **零权限面变化**：不改 `assertFailClosed`（`:214-225`）的 fail-closed 双校验，不改 `TenantContext` 的恢复与清理（`:110` / `:143` / `:204`）。所有埋点位于 fail-closed 断言之后，不存在"未校验租户就记录"的窗口。
   - **零敏感信息**：指标只含步骤名与终态枚举，**不含** documentId / fileName / 异常文本（`fail()` 写库的 `errorMsg` 绝不进标签）。
   - **暴露面**：新序列仅出现在 9081 管理端口（`application.yml:199-211`，只暴露 `health,info,prometheus`），与既有指标同一策略，不新增端口或端点。
10. **范围纪律**：spec §8 的 8 条「不做」在实施中**不得顺手夹带**，尤其不要借本次改动去修 `DocumentPipelineRecover` 注释、不要迁移补偿/自愈的 5 个 Counter、不要给 `aborted` 加独立告警。

---

## 6. v1 → v2 修订记录（评审意见处置）

| # | 等级 | v1 的问题 | v2 处置 | 落点 |
|---|---|---|---|---|
| S1 | 严重 | 用例 2 变体 a 的桩按"`executeWithRetry` 被调用次数"计数。`runSteps` 对 CHUNK/INGEST/VECTORIZE **各调一次**，"第 1 次调用抛"等于让 CHUNK 直接失败并终止链路，"重试后成功仍 `count()==1`"永远红，且连带打红同类 happy-path | 重试语义下移到**一次调用内部**（`thenAnswer` 对 `action` 最多尝试 2 次），并用 `eq("CHUNK")` 限定步骤；两变体只差在 `chunkStep.execute` 的 `doThrow(...).doNothing()` / `doThrow(...)`。明确禁止按调用次数计数 | N2、Task 4 用例 2 |
| S2 | 严重 | 用例 6 及风险 5 断言构造期抛 `IllegalArgumentException`。实测 `micrometer-core-1.14.5` 字节码：`Tag.of` → `new ImmutableTag` → `Objects.requireNonNull` ⇒ **NPE**。按 v1 写则 Task 2 的"7 绿"判据永远达不成，还会诱导出范围外的 null 校验 | 断言与风险描述改为 `NullPointerException`；登记为 §0.2 事实性订正并列入 Task 7 回写清单；显式禁止加 IAE 校验 | §0.2-4、Task 1 用例 6、风险 5、Task 7-4 |
| W1 | 警告 | Task 4 判据写"3 个用例绿 / 全绿"，但用例 1/3 含任务级断言，而 `recordTask` 在 Task 5 才埋 ⇒ 必然红 | 判据改为"步骤级绿、任务级仍红"，并给出临时让位与 Task 5 恢复的显式步骤 | N5、Task 4 判据、Task 5 第 3 步 |
| W2 | 警告 | Task 6 判据 ② 用 `grep -A2` 核对多行块标量（`expr:` 后接竖线）的表达式，只能看到 `alert:` / `expr:` / 左括号 三行，两个 outcome 选择器全在其后 ⇒ 空守卫，拦不住"分子被统一成正则" | 改为 python 直接对解析后的 `expr` 字符串断言 `EQ_OK / REGEX_OK / NO_NEG_OK`（已用既有告警实测该命令可正常判定） | Task 6 判据 ② |
| W3 | 警告 | Task 7 第 2.4 步全文件 grep：`:134`/`:193` 既有 `catch (PipelineNotFoundAfterDelete)` 行号恒小于 `runSteps` 内新增的 `catch (RuntimeException)`，顺序写反也照样通过 ⇒ 假守卫 | 改为 `awk '/private void runSteps/,/^    \}/'` 限定方法体（实测现状零命中 exit 1，埋点后应恰好两行且顺序正确） | Task 4 判据、Task 7 第 2.4 步、风险 1 |
| W4 | 警告 | 用例 5 把免审与 `processPostFlow` 两个场景写在同一个 `@Test` 内共享 registry ⇒ `tasks{failed}` 累加到 2，`isEqualTo(1)` 必红 | 拆为 5a / 5b 两个 `@Test`；`PipelineStepExecutorTemplateTest` 用例总数由 v1 的 11 修正为 **13**（6 + 4 + 3，实测基线该类 6 个 `@Test`） | N6、Task 4/5 判据、风险 2 |
| W5 | 建议 | 用例 6"不产生任何序列"依赖"先注册 Timer 再注册 Counter"，但 v1 未写成硬约束 | Task 2 第 1 步把注册顺序写成硬约束 | N7、Task 2-1 |
| A1 | 建议 | plan §0.1 的 stub 行号比 spec 更准却未登记，Task 7 回写会漏 | 登记为 §0.2-5，并进 Task 7 回写清单 | §0.2-5、Task 7-4 |
| A2 | 建议 | 两条 python 判据依赖 cwd=仓库根与 pyyaml，未标注 | 判据 ①② 均补"前提：cwd = 仓库根，需 pyyaml" | Task 6 判据 ①② |
| A3 | 建议 | `-Dtest='A,B'` 与 `awk` 用单引号，本机默认 cmd 会把引号原样传给 Maven | 文首加"必须在 Git Bash 下执行"前提 | 文首 Shell 前提 |
| A4 | 建议 | Task 1 判据称用例 1/2/5 因 `registry.get(...)` 拿不到而红；`get()` 未命中抛 `MeterNotFoundException`，与"红必须是断言失败"自相矛盾 | 统一改用 `find(...).timer()` / `.counter()` + `isNotNull()` | Task 1 第 2 步 |