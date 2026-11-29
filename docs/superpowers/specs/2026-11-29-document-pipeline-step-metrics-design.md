# 文档解析主链路可观测性收口（R10 规则对齐）— 设计文档 v2

日期：2026-11-29
状态：v2（已实施 2026-11-29）
修订：v1 → v2 处理评审意见 1 严重 + 4 警告 + 3 建议，逐条见 §10
范围：`company-rag-document` 模块 1 个新增指标类 + `PipelineStepExecutorTemplate` 埋点 + `prometheus-rules.yml` 1 条告警 + 3 处测试构造适配

> **本设计只补指标，不改任何业务行为。** 判据：实施前后 `document_pipeline_state` 的落库内容、重试次数、异常传播路径逐字不变，唯一差异是 `/actuator/prometheus` 多出新序列。任何"顺手修"（如删除竞态被重试、`fail()` 未写 retry_count 等）一律登记到 §8 范围外，不夹带。

---

## 一、问题：R10 与实现不一致

`.gientech/harness/iron-rules.md` R10 原文（`:48-49`）：

> **R10: 核心操作必须记录可观测性指标**
> RAG 检索、LLM 调用、文档解析等核心操作必须通过 Micrometer 记录请求数、延迟、错误率等指标。

实地核查（2026-11-29）：

| 核心操作 | 指标 | 证据 |
|---|---|---|
| RAG 检索 / Rerank / LLM | 有 | `RagMetricsRecorder.java:43-71`，4 Timer + 4 Counter + 1 Gauge |
| 工具审批链路 | 有 | `ToolApprovalMetrics.java:32-89`，8 个指标常量 |
| 文档向量化熔断 | 有 | `2026-11-29-document-embedding-circuit-breaker-design.md` §5.4（已实施） |
| 文档管道**补偿**扫描 | 有 | `DocumentPipelineCompensation.java:281/293/306`，3 个 Counter |
| 文档管道**发布态自愈** | 有 | `DocumentPublishingSelfHealer.java:198/204`，2 个 Counter |
| **解析 → 切分 → 落库 → 向量化 主链路** | **无** | 全模块 `MeterRegistry` 只出现在上述两个补偿/自愈类；`PipelineStepExecutorTemplate` 零埋点 |

`company-rag-document/src/main` 下 `MeterRegistry` 命中文件数 = 2，且都是补偿侧。**结论：R10 的缺口精确落在文档入库主链路本身**——补偿与自愈有指标，被补偿的业务主体没有。

### 1.1 为什么这是真实运营风险，不是纸面合规

当前"文档卡在解析/切分/向量化"只能靠三种事后手段发现：

1. 人肉看 `document_pipeline_state` 里 `status='FAILED'` 的历史行（无告警、无趋势）
2. `DocumentPublishingSelfHealer` 的 `publishing_self_healing_failure`（只覆盖"已批准后生效失败"这一子集，前置段失败完全不在此列）
3. 用户投诉"文档一直是处理中"

最典型的失效形态——**切分策略改动导致某类文档 100% CHUNK 失败**——今天没有任何自动化信号：它不碰熔断器（`resilience4j_*` 全绿）、不碰审批（`agent_approval_*` 全绿）、不碰检索（`rag_*` 检索侧全绿）。三条现有告警域对此完全盲。

### 1.2 指标名写错的失效形态在本仓已被定性为"静默永久失效"

`scripts/check-alert-metrics.sh:8-14` 的注释是本仓已付出的代价：`promtool check rules` 只校验 PromQL 语法，对"规则引用的指标名根本不存在"一律 SUCCESS；该脚本用 `(rag|agent_approval)_*` 前缀白名单（`:120`）+ 标签选择器对账（`:156`）来兜。

**这条约束直接决定了本设计的两个硬要求**（§4.3、§4.4），不是可选优化。

---

## 二、方案选择

### 2.1 三种候选

| 方案 | 做法 | 判定 |
|---|---|---|
| A | 新增 `DocumentPipelineMetrics` Bean，由模板在 `runSteps` / `success` / `fail` 三处显式调用 | **采纳** |
| B | 给 4 个 Step 类各自加 `@Timed` / 手工埋点 | 否 |
| C | 用 Micrometer `@Observed` + AOP 包住 `DocumentPipelineProcessor` | 否 |

**否决 B**：4 个 Step 拿不到"该步是否被重试过""失败后是否走 `PipelineNotFoundAfterDelete` 分支"这两个语义——重试决策在 `DocumentPipelineRecover`，删除竞态分类在模板。埋点放 Step 内部会**把重试次数计入指标**（见 §2.2），且要改 4 个类、构造点扩散到 4 份。

**否决 C**：`@Observed` 只能观测 `processTask` 整体，粒度是"一篇文档"，拿不到"哪一步失败"。而"哪一步"恰恰是本设计要回答的唯一问题（§1.1 的失效形态必须靠步骤维度才看得见）。且 AOP 注解静默失效的风险本仓已实证过一次（`2026-11-29-document-embedding-circuit-breaker-design.md` §2.3：private 方法加 `@CircuitBreaker` 不报错但不生效）。

### 2.2 最容易做错的地方：Timer 必须包住重试，不能包进重试内部

`runSteps`（`PipelineStepExecutorTemplate.java:153-168`）对非解析步骤走 `recover.executeWithRetry(...)`（`:164-165`），内部是 resilience4j `Retry`（`DocumentPipelineRecover.java:48-52`）。

**重试次数口径（易读错，先钉死）**：`application.yml:330-331` 为 `max-attempts: 2` / `vectorize-max-attempts: 3`，resilience4j 的 `maxAttempts` **含首次**，故切分/落库共 **2 次**尝试、向量化共 **3 次**尝试（`DocumentPipelineRecover.java:24/27` 的字段注释写作"最大重试次数（不含首次）"，与实际语义相反，属既有注释瑕疵，登记于 §8，本轮不改）。

**埋点必须包在 `recover.executeWithRetry` 外层。** 若包在传入的 lambda 内层：

- 一次"切分第 2 次尝试成功"会被记成 2 个样本、其中 1 个 `failed`
- 失败率从"业务失败率"漂移成"HTTP/DB 抖动率"，被重试倍数放大
- 按 §5.2 的阈值，一次普通的 DB 抖动就能把告警推到 50% 以上

包在外层：一个步骤的整轮重试 = 1 个样本、1 个终态结果。这才是"这一步真的失败了"的语义。该原则与 `2026-11-29-document-embedding-circuit-breaker-design.md` §2.2 同源，§6.2 用例 2 把它固化为可执行断言。

### 2.3 删除竞态必须独立成第三种 outcome

`PipelineNotFoundAfterDelete`（`PipelineNotFoundAfterDelete.java:9`）= "用户在文档处理中途删了文档"。它是**用户操作的结果，不是系统故障**。若并入 `failed`：用户批量取消上传即可把失败率告警推到红线，且该告警永远无法用"是不是真故障"来分诊。

故 outcome 取三值：`success` / `failed` / `aborted`，其中 `aborted` 专指删除竞态。§5.2 的告警表达式**分子只统计 `outcome="failed"`、分母只统计 `outcome=~"success|failed"`**——即 `aborted` 既不进分子也不进分母，既不能推高、也不能稀释失败率。

---

## 三、指标契约

### 3.1 新增 `DocumentPipelineMetrics`

路径：`company-rag-document/src/main/java/com/company/rag/document/pipeline/DocumentPipelineMetrics.java`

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

    public DocumentPipelineMetrics(MeterRegistry meterRegistry, List<DocumentPipelineStep> steps) { ... }

    /** 记录一次步骤终态。elapsed 必须是整轮重试的总耗时（§2.2），且不含 pushState 落库耗时（§4.1）。 */
    public void recordStep(String step, String outcome, Duration elapsed) { ... }

    /** 记录一次管道执行终态。计数单位是"执行次数"，含补偿/自愈重放，不是文档篇数（§4.2）。 */
    public void recordTask(String outcome) { ... }
}
```

**`outcome` 必须做取值校验**：`recordStep` / `recordTask` 入参不是 `success` / `failed` / `aborted` 之一时直接抛 `IllegalArgumentException`（三个常量定义在本类，调用方只能引用常量）。理由：拼错成 `"Failed"` 会静默新增一条序列、告警分子恒为 0 —— 正是 §1.2 定性的"静默永久失效"形态；而校验成本只有一行 `if`。该校验属"参数契约"而非"业务兜底"，不违反文首"不改业务行为"的判据（异常只在编码错误时抛出，生产路径不会触发）。

**命名规范**：Micrometer 侧用点号名，Prometheus 侧由 registry 自动转 `.`→`_`、Timer 追加 `_seconds`、Counter 追加 `_total`。逐字沿用仓内既有约定（`RagMetricsRecorder.java:43-71`、`ToolApprovalMetrics.java:32-75`）。

| Micrometer 名 | Prometheus 家族名 | 是否被 `check-alert-metrics.sh` 扫描 |
|---|---|---|
| `rag.document.pipeline.step.duration` | `rag_document_pipeline_step_duration_seconds{step,outcome}`（`_count`/`_sum`/`_max`） | **是**（`rag_` 前缀命中 `:120` 正则） |
| `rag.document.pipeline.tasks` | `rag_document_pipeline_tasks_total{outcome}` | **是**（同上） |

> 前缀选 `rag.` 而非 `document.` 是**硬约束**：`check-alert-metrics.sh:120` 只抽 `(rag|agent_approval)_[a-zA-Z0-9_]+`，`document_*` 家族名会落进门禁盲区——正是该脚本注释定义的"静默永久失效"形态。`DocumentPipelineCompensation` 现有的 `approval_publishing_failed` 等 5 个 Counter 已经全部落在盲区里，属既有瑕疵，本设计不追随（登记于 §8）。

### 3.2 标签维度（含显式否决）

| 标签 | 取值 | 说明 |
|---|---|---|
| `step` | `PARSE` / `CHUNK` / `INGEST` / `VECTORIZE` | 取自 `DocumentPipelineStep.name()`，与 `document_pipeline_state.step` 同源（`DocumentPipelineStep.java:11` 注释已约定二者一致） |
| `outcome` | `success` / `failed` / `aborted` | §2.3 |
| `application` | 自动注入 | `application.yml:223-225` 的 `management.metrics.tags.application` |

**禁止加 `tenant` / `schema` 标签**，三条理由：

1. 基数：租户数无硬上限，`step × outcome × tenant` 会让序列数随租户线性膨胀，而现有两个指标类都刻意控基数（`ToolApprovalMetrics.java:164-165` 明确"不再注册无标签同名 Timer"，`:148` 单口径 Counter 刻意不加标签）。
2. 告警不需要：§5.2 要回答"管道整体是否坏了"，跨租户聚合才是正确口径；定位到具体租户靠 `document_pipeline_state` 查询（那里有完整 tenant 归属且是权威源）。
3. 安全：指标端点不是租户隔离域。`management.server.port: 9081`（`application.yml:202-203`）虽只对内不发布宿主机端口，但"指标里带租户名"一旦成立，后续任何端口暴露策略变更都会变成信息泄露面。**若将来确有按租户维度的需求，必须先单独评审暴露面，不得在本设计上顺手加标签。**

### 3.3 步骤名不得再维护第二份清单

构造函数注入 `List<DocumentPipelineStep>`（Spring 自动收集 4 个 `@Component` 步骤 Bean），预注册时遍历 `steps` 取 `name()`。

**禁止在指标类里写 `List.of("PARSE","CHUNK",...)` 常量。** 这类"第二份事实"正是本仓 D2「三处同步」漂移的同构形态：`ParseStepFileRef.java:22` / `ChunkStep.java:41` / `IngestStep.java:25` / `VectorizeStep.java:42` 已是唯一事实源，再加一份常量就有两处会不一致。遍历 Bean 后，新增第 5 个步骤 Bean 自动获得预注册。

### 3.4 依赖与配置：零改动（已实测）

| 项 | 实测 | 结论 |
|---|---|---|
| `micrometer-core` 在 document 模块 classpath | `mvn -o -pl company-rag-document dependency:tree` → `io.micrometer:micrometer-core:jar:1.14.5:compile`（经 `resilience4j-micrometer` 传递） | 无需加依赖 |
| 同模块已有直接 import 先例 | `DocumentPipelineCompensation.java:6` 直接 `import io.micrometer.core.instrument.MeterRegistry`，pom 未显式声明 | 沿用既有做法，pom 零改动，`scripts/check-module-deps.sh`（R1）不受影响 |
| 告警是否需要 `_bucket` | §5.2 只用 `_count`，Timer 默认即暴露 | **`application.yml` 零改动**（不需要 `percentiles-histogram`，对比 `:227-230` 为 P95 告警才开） |
| `sql/` 与 DDL | 不涉及 | 零改动 |

---

## 四、埋点位置（逐行钉死）

### 4.1 步骤级：`runSteps`

`PipelineStepExecutorTemplate.java:153-168`，把现有的"分支执行"整段包起来：

```java
private void runSteps(PipelineTask task, List<Step> steps, String[] lastStep) {
    UUID taskId = task.getTaskId();
    for (Step flowStep : steps) {
        lastStep[0] = flowStep.step.name();
        pushState(task, taskId, flowStep.status, lastStep[0]);

        boolean vectorize = flowStep.step == vectorizeStep;
        long startedAt = System.nanoTime();
        try {
            if (flowStep.step == parseStep) {
                // 解析不重试
                flowStep.step.execute(task);
            } else {
                recover.executeWithRetry(flowStep.step.name(), vectorize,
                        () -> { flowStep.step.execute(task); return null; });
            }
            metrics.recordStep(flowStep.step.name(), DocumentPipelineMetrics.OUTCOME_SUCCESS,
                    Duration.ofNanos(System.nanoTime() - startedAt));
        } catch (PipelineNotFoundAfterDelete e) {
            metrics.recordStep(flowStep.step.name(), DocumentPipelineMetrics.OUTCOME_ABORTED,
                    Duration.ofNanos(System.nanoTime() - startedAt));
            throw e;
        } catch (RuntimeException e) {
            metrics.recordStep(flowStep.step.name(), DocumentPipelineMetrics.OUTCOME_FAILED,
                    Duration.ofNanos(System.nanoTime() - startedAt));
            throw e;
        }
    }
}
```

**约束**：

- `catch (PipelineNotFoundAfterDelete)` **必须排在** `catch (RuntimeException)` 之前（前者是后者子类，`PipelineNotFoundAfterDelete.java:9`）。顺序反了 → 删除竞态被记成 `failed`，且是**编译通过、测试全绿、只有告警语义错了**的形态。
- 两个 catch 都必须 `throw e` 原样重抛。禁止包装异常类型——外层 `catch (PipelineNotFoundAfterDelete)`（`:134`）依赖异常身份做删除清理，包一层就永久失效。
- `Duration` 用 `java.time.Duration`，需在文件头新增 import（现有 import 区 `:13-15` 无 `java.time.Duration`，只有 `LocalDateTime`）。
- **计时起点在 `pushState(...)` 之后**（`:157` 之后），即 `_sum` 口径为"步骤业务耗时"，**不含**状态落库耗时。这是刻意选择：`pushState` 失败时该步未真正开始，若把它的耗时计入会让"DB 抖动"污染步骤延迟曲线；代价是容量规划按 `_sum` 估算会略微偏低（每步少一次 update）。该口径须写进 `recordStep` 的 javadoc，禁止后续按"每步端到端耗时"解读。

### 4.2 任务级：`processTask` 与 `processPostFlow`

| 位置 | 现状 | 新增 |
|---|---|---|
| `processTask` `publishService.markPublished(...)` 之后（`:133`） | 免审模式终态（**try 块最后一条语句**） | `metrics.recordTask(OUTCOME_SUCCESS)` |
| `processTask` `catch (PipelineNotFoundAfterDelete e)`（`:134-137`） | 清理状态记录 | `metrics.recordTask(OUTCOME_ABORTED)` |
| `processTask` `catch (Exception e)`（`:138-141`） | `fail(...)` | `metrics.recordTask(OUTCOME_FAILED)` |
| `processPostFlow` `publishService.markPublished(...)` 之后（`:191`） | 审批后置段终态（`return PipelineStatus.SUCCESS` 之前） | `metrics.recordTask(OUTCOME_SUCCESS)` |
| `processPostFlow` `catch (PipelineNotFoundAfterDelete e)`（`:193-196`） | 返回 null | `metrics.recordTask(OUTCOME_ABORTED)` |
| `processPostFlow` `catch (Exception e)`（`:197-201`） | `fail(...)` 后 rethrow | `metrics.recordTask(OUTCOME_FAILED)` |

**`OUTCOME_SUCCESS` 必须放在 try 块的最后一条语句，不能紧跟在 `success(task, taskId)` 之后**：`success(...)`（`:256-266`）只是写 `document_pipeline_state`，其后还有 `publishService.markPublished(...)`（`:133` / `:191`），而 `markPublished` 走 `DocumentPublishServiceImpl.transition(...)`，**会抛异常**（DB 异常、发布态非法迁移）。若在 `success(...)` 之后立刻记 success，该异常落到 `catch (Exception e)` 又记一次 `failed` —— 同一篇文档产生 2 个任务样本，且同时出现在成功与失败的分子里，`tasks_total` 与文档数不再可比（§4.2 自己的前提被破坏），也违反文首"唯一差异是多出新序列"的判据。§6.2 用例 5 把它固化为可执行断言。

审批模式的前置段末端（`:118-127`，`return` 挂起等审批）**不记终态**：文档还没走完，终态由 `processPostFlow` 给出。若在挂起点也记一次，一篇走审批的文档会被计 2 次任务。

**`tasks_total` 的准确口径（必须写进类注释，禁止当"文档数"用）**：`tasks_total` = **管道执行次数**，不是文档篇数。以下路径都会让同一篇文档产生多次样本：

1. 补偿重放：`DocumentPipelineCompensation.runPreFlow`（`:341-352`）直接调用 `processor.processTask(task)`，同一任务重跑一次即再记一次；
2. 发布态自愈：`DocumentPublishingSelfHealer` 重投后置段，经 `resumeVectorize` → `processPostFlow` 再记一次（上限 `document.pipeline.self-healing.max-retries`，默认 3）；
3. 人工 `retryStep`：同样走上述路径。

因此 `tasks_total` 只服务"这条链路跑了多少次、跑出了什么结果"的排查与 Grafana 曲线，**不得用于统计文档处理量**（文档量以 `rag_document` 表为准）。

**已知不可对账项（必须写进类注释）**：以下三种情况任务级记 `failed` 但**没有任何步骤级样本**（尚未进入或未走完 `runSteps`），故 `sum(tasks_total) ≠ sum(step_duration_count)` 是设计使然，禁止后续用"两指标必须相等"写断言或告警：

- `snapshot == null`（`:107-109`）；
- `assertFailClosed` 失败（`:214-225`）；
- `runSteps` 内 `pushState(...)`（`:157`）抛异常（DB 写失败，该步的计时器尚未启动）。

### 4.3 预注册：门禁 exit 3 / exit 4 的唯一防线

`check-alert-metrics.sh:156-205` 会把规则里的 `metric{label="value"}` 选择器逐个拿到端点上找样本，找不到 → **exit 4**。Timer 在首次 `record` 前不产生序列。因此 §5.2 分子里的 `{outcome="failed"}` 若在灰度实例上从未真实失败过，门禁就会红。

**解法：构造期预注册 `steps × {success, failed}` 共 8 个 Timer + `{success, failed, aborted}` 共 3 个 Counter**（配方逐字照抄 `ToolApprovalMetrics.java:155-157` 的注释与做法）。`aborted` 的 Timer 不预注册：无任何告警引用它，懒创建即可，避免为不存在的告警需求付序列成本。

两条门禁路径分别由谁兜住：

| 门禁 | 触发条件 | 本设计的兜底 |
|---|---|---|
| exit 3（家族名未暴露，`:146-152`） | 规则引用的家族名端点上没有 `# TYPE` | 预注册 8 个 Timer 与 3 个 Counter → 家族名必然出现 |
| exit 4（标签选择器无样本，`:196-204`） | `metric{label="value"}` 形式的等值选择器找不到样本 | 分子 `{outcome="failed"}` 是等值选择器 → 由 `failed` 预注册兜住；分母用 `=~` 正则，脚本第 5 步对非等值匹配显式 `SKIP`（`:170-172`），不参与该判定 |

即：**分子必须保留等值选择器 `{outcome="failed"}`，不得改成正则**。改成 `=~"failed"` 会让 exit 4 这条防线整体失效（脚本跳过该选择器），预注册缺少 `failed` 时门禁将给出绿灯，规则却恒不匹配。

同名 Timer 的标签键集合必须始终为 `{step, outcome, application}`——预注册与懒创建路径都走同一个 `Timer.builder(...).tag(TAG_STEP, ...).tag(TAG_OUTCOME, ...)`，禁止出现无 `outcome` 的同名 Timer（`ToolApprovalMetrics.java:164-167` 记录的教训：Prometheus 要求同名 meter 的标签集必须一致，无标签版本会与带标签版本冲突、导致带标签序列整体被丢弃）。

### 4.4 构造点适配

`PipelineStepExecutorTemplate` 新增 `DocumentPipelineMetrics metrics` 参数，**必须追加在参数表末位**（`:58` `eventPublisher` 之后），改动点：

| 文件 | 位置 |
|---|---|
| `PipelineStepExecutorTemplateTest.java` | `:66` |
| `ResumeVectorizeTest.java` | `:80` |
| `DocumentPublishApprovalPipelineIT.java` | `:217` |

三处均传 `new DocumentPipelineMetrics(new SimpleMeterRegistry(), List.of(parseStep, chunkStep, ingestStep, vectorizeStep))`。**断言零改动**。

> ⚠️ 测试装配顺序陷阱（**仅 `PipelineStepExecutorTemplateTest` 命中**）：该文件 `setUp` 里 `new PipelineStepExecutorTemplate(...)`（`:66`）排在 `when(parseStep.name()).thenReturn("PARSE")` 一类 stub（`:68-71`）**之前**。`DocumentPipelineMetrics` 构造期会调 `steps` 的 `name()`，mock 未 stub 时返回 `null`，而 Micrometer 的 `Tag.of` → `new ImmutableTag` 走 `Objects.requireNonNull` → **构造直接抛 `NullPointerException`，不会产生 `step=""` 的垃圾序列**（v2 原文误记为 `IllegalArgumentException`；已按 `micrometer-core-1.14.5` 字节码订正，与 §3.1 的 outcome 校验异常类型**不同**，勿混淆）。故实施时必须在 `PipelineStepExecutorTemplateTest` 中把 metrics 的构造（进而整个模板的构造）下移到 name() stub 之后。
>
> `ResumeVectorizeTest`（stub 在 `:73-76`、构造在 `:80`）与 `DocumentPublishApprovalPipelineIT`（stub 在 `:191,194,206`、构造在 `:217`）**已是 stub 在前，无此陷阱**，只需追加参数。
>
> §6.1 用例 6（`nullStepNameMustFailFast`）把该行为固化为断言，用例 3 只断言预注册序列存在且 `count()==0`。
>
> **实施旁注（2026-11-29）**：与计划一致。构造器内**先注册全部 Timer、再注册 Counter** 是硬约束（N7）——`name()` 为 `null` 时首个 Timer 就抛，此时一个 Counter 序列都没建出来，用例 6 的"不产生任何序列"才成立；顺序反了会残留三条任务级序列。

---

## 五、告警规则

### 5.1 只加一条，且刻意不加第二条

在 `prometheus-rules.yml` 新增分组 `company-rag-document-pipeline`（基线 4 组共 **14** 条：`:21` availability / `:57` performance / `:81` capacity / `:106` tool-approval；文档域自成一组，与 tool-approval 分组做法一致）。

> **事实订正（2026-11-29 实施时核对）**：基线是 **4 组 14 条**（v2 原文只列了组数、未给条数，易被读成"追加进第 4 组"）。新增本组后为 **5 组 15 条**，§6.x 的 YAML 判据按 `5 15` 断言。

**不成第二条告警的显式理由**：`tasks_total` 的"吞吐归零"形态无法与"夜间没人上传"区分，成条必然误报——`CompanyRagNoTraffic`（`:35`）针对的是常驻检索流量，不能类比。`tasks_total` 本次只服务 Grafana 看板与人工排查，不引用进任何 `expr`；且其口径是**执行次数**（含补偿/自愈重放，见 §4.2），看板与 runbook 必须按"执行次数"标注，不得写成"文档处理量"。

### 5.2 新增规则

```yaml
  - name: company-rag-document-pipeline
    rules:
      # 文档入库步骤终态失败率：分子=整轮重试后仍失败的业务失败，分母=success+failed
      # 两侧都排除 aborted（删除竞态）：既不推高也不稀释失败率（§2.3）
      - alert: CompanyRagDocumentPipelineFailing
        expr: |
          (
            sum(increase(rag_document_pipeline_step_duration_seconds_count{outcome="failed"}[15m]))
            /
            sum(increase(rag_document_pipeline_step_duration_seconds_count{outcome=~"success|failed"}[15m]))
          ) > 0.5
          and
          sum(increase(rag_document_pipeline_step_duration_seconds_count{outcome=~"success|failed"}[15m])) >= 10
        for: 10m
        labels:
          severity: critical
          app: company-rag
        annotations:
          summary: "文档入库步骤失败率过高"
          description: "最近 15 分钟 {{ $value | humanizePercentage }} 的管道步骤整轮重试后仍失败。该指标不受熔断与审批告警覆盖，需按 step 维度定位：PARSE 查 Tika 与文件可读性，CHUNK 查切分策略，INGEST 查 doc_chunk 落库，VECTORIZE 查 Embedding 供应商（另有 CompanyRagEmbeddingCircuitOpen）。"
```

表达式要点：

- **分子分母都显式排除 `aborted`**：分母若含 `aborted`，用户批量取消/删除上传会把分母撑大、把真实 `failed` 占比稀释到 0.5 以下，系统性失败反而漏报——这与 §2.3"删除竞态不得影响失败率告警"的意图冲突。用 `outcome=~"success|failed"` 精确圈定业务口径，`aborted` 只进 `_count` 总量、不进本告警。
- 分母带 `>= 10` 下限守卫，避免低流量时段 1 次失败 = 100% 触发。`and` + 同形 `sum()` 的写法沿用 `:147-149` 既有范式（两侧均无标签，匹配成立）。
- 必须显式 `sum()`：`_count` 序列带 `step`/`outcome`/`application` 标签，不聚合会让表达式按标签分裂，告警语义从"全局失败率"变成"每个 step×outcome 各自判断"（同 `:191-199` `CompanyRagApprovalWaitTooLong` 记录的问题）。
- `for: 10m`：步骤失败已含 2~3 次尝试（切分/落库 2 次、向量化 3 次，见 §2.2）+ 文档级自愈重投，瞬时抖动会在 10 分钟内自行回落。
- **正则匹配标签值不影响 `check-alert-metrics.sh`**：脚本第 5 步（`:170-172`）对 `=~` / `!=` / `!~` 显式 `SKIP` 并计数，不判 MISS，故不会因本规则的 `outcome=~"success|failed"` 产生假红。该行为在脚本注释与输出（`SKIP` 行、`n 个已校验 / m 个跳过`）中可见。

### 5.3 规则文件头部注释同步

`prometheus-rules.yml:1-19` 的事件源清单需追加本组两行（供人读）。**注意**：`check-alert-metrics.sh:119` 会先剔除注释行再抽取，故头部列举不会造成"指标缺失"假阳性——该行为在 `:117-118` 注释里有实测记录（曾因 `prometheus-rules.yml:5` 的注释导致 exit 3），写注释时不必绕开指标名。

---

## 六、测试策略

### 6.1 新增 `DocumentPipelineMetricsTest`（单元，`SimpleMeterRegistry`，无 Spring 上下文）

| # | 用例 | 断言 | 为什么必须有 |
|---|---|---|---|
| 1 | `stepTimerMustExposeContractNameAndTags` | `recordStep("PARSE","failed",...)` 后 `registry.get("rag.document.pipeline.step.duration").tag("step","PARSE").tag("outcome","failed").timer()` 命中，`count()==1` | 指标名/标签名是门禁与 Grafana 的唯一契约，写错即静默失效 |
| 2 | `abortedMustNotInflateFailed` | 分别记 `aborted` 与 `failed` → 两个 Timer 各自 `count()==1`，`failed` 序列不含 aborted 那次 | §2.3 的语义边界，用户删文档不得推高失败率告警 |
| 3 | `freshRegistryMustPreRegisterAlertedSeries` | 构造后、任何 record 之前：`steps × {success,failed}` 8 个 Timer 与 3 个 task Counter 全部存在；且对每个 Timer 断言 `count()==0`（预注册而非已记录） | §4.3 门禁 exit 3/4 的守卫。这一条红，灰度必然被拦 |
| 4 | `renamedStepMustBeAutoPreRegistered` | 传入 `name()` 返回 `"NEWSTEP"` 的假步骤 → 该步骤的 success/failed 序列同样预注册存在 | §3.3「不维护第二份清单」的可执行守卫，防止实施时退回常量写法 |
| 5 | `taskCounterMustUseContractFamily` | `recordTask("success")` → `registry.get("rag.document.pipeline.tasks").tag("outcome","success").counter()` 命中且值为 1 | 同用例 1，Counter 家族名（含 `_total` 由 registry 追加，Micrometer 名**不带** `_total`） |
| 6 | `nullStepNameMustFailFast` | 传入 `name()` 返回 `null` 的假步骤 → 构造抛 `NullPointerException`（Micrometer `Tag.of` → `ImmutableTag` 走 `Objects.requireNonNull`；v2 原文误记为 `IllegalArgumentException`），**不产生任何序列** | §4.4 mock 未 stub 陷阱的可执行守卫。注意：断言是"构造期失败"，不是"不存在 `step=""` 序列"——后者恒真、测不出东西；"不产生任何序列"还依赖 §4.4 的"先 Timer 后 Counter"注册顺序 |
| 7 | `unknownOutcomeMustReject` | `recordStep("PARSE","Failed",...)` 与 `recordTask("ok")` 均抛 `IllegalArgumentException`，且 registry 中不新增该标签值的序列 | §3.1 outcome 校验的可执行守卫，防拼写错误造成"告警分子恒 0"的静默失效 |

### 6.2 扩展 `PipelineStepExecutorTemplateTest`（既有文件，新增 5 用例）

沿用现有 `@Mock` 装配与 LENIENT 设置，`metrics` 用真实 `DocumentPipelineMetrics` + `SimpleMeterRegistry`（不用 mock：埋点的价值就在真实序列上）。

| # | 用例 | 断言 |
|---|---|---|
| 1 | `happyPathNoApprovalRecordsFourSuccessStepsAndOneSuccessTask` | 免审模式跑通 → 4 个步骤各 `outcome="success"` `count()==1`；`tasks{outcome="success"}` == 1 |
| 2 | `exhaustedRetryMustCountAsSingleFailedStep` | 用 fake `recover`（内部先失败 1 次、第 2 次成功）→ 该步骤 Timer `count()==1` 且 `outcome="success"`；再用"全部尝试均抛"变体 → Timer `count()==1`、`outcome="failed"` |
| 3 | `deleteRaceMustRecordAbortedNotFailed` | 步骤抛 `PipelineNotFoundAfterDelete` → 该步骤 `outcome="aborted"` `count()==1`、`outcome="failed"` 序列 `count()==0`；任务级同样 aborted、`failed` 不增长 |
| 4 | `postFlowFailureMustRecordFailedTaskAndRethrow` | `processPostFlow` 中 vectorize 抛异常 → `tasks{outcome="failed"}` == 1，且原异常类型仍上抛（`isInstanceOf`） |
| 5 | `markPublishedFailureMustNotRecordSuccessTask` | 让 `publishService.markPublished(...)` 抛异常（免审模式与后置段各一次）→ `tasks{outcome="success"}` == 0、`tasks{outcome="failed"}` == 1。**§4.2 的 S1 守卫**：若 `recordTask(SUCCESS)` 误放在 `success(...)` 之后，本用例会看到 success=1 + failed=1 |

**用例 2 是本设计的行为守卫核心**：只测"失败记 failed"无法证明 §2.2（Timer 包在重试外层），必须成对给出"重试后成功"与"重试耗尽"两个变体。

**用例 5 是任务级计数的唯一守卫**：任务级三值 outcome 的边界（成功只在整段 try 跑完后才记）没有别的可执行断言能发现，且该错误在人工测试中表现为"偶尔任务数比文档数多"，极难归因。

### 6.3 不新增的测试与门禁盲区（显式登记）

- **不写 Spring 容器级指标集成测试**。`DocumentPipelineMetrics` 无配置装配分支，`List<DocumentPipelineStep>` 注入由 Spring 标准集合注入保证；容器级用例的增量只剩"Bean 能被扫到"，成本高于收益。
- **`check-alert-metrics.sh` 不进本轮验证闭环**。它需要一个跑起来的实例（`curl` 9081 端点，`:101`），单测阶段无法执行。灰度前必须手工跑一次：
  ```bash
  bash scripts/check-alert-metrics.sh http://localhost:9081/actuator/prometheus
  ```
  退出码 4 = §4.3 预注册没生效（`{outcome="failed"}` 等值选择器找不到样本）；退出码 3 = 家族名与规则引用不一致。注意分母的 `outcome=~"success|failed"` 是正则、脚本会 `SKIP`，故 exit 4 只由分子兜住——这也是 §4.3 禁止把分子改成正则的原因。语法侧另按 `docs/deployment/agent-tool-approval-gray-release.md:306-311` 借 `prom/prometheus:v2.53.1` 镜像里的 `promtool` 跑一次。
  > **实施后已补跑（2026-11-29）**：本项与 `promtool`、IT 三项在线检查均已执行并通过，含风险 3 要求的"人工触发一次失败验证告警真的会响"。证据见 §11。
- **补偿/自愈现有 5 个 Counter 不迁名**。它们落在门禁扫描盲区（`approval_publishing_failed` 等不匹配 `(rag|agent_approval)_*`），改名会牵动既有看板与 runbook，属另案，不夹带。

### 6.4 验证命令（最小范围）

```bash
# 1. 编译 document 模块
mvn -o -pl company-rag-document -am compile

# 2. 只跑本次涉及的单元测试
mvn -o -pl company-rag-document test \
  -Dtest='DocumentPipelineMetricsTest,PipelineStepExecutorTemplateTest,ResumeVectorizeTest'

# 3. IT 标签纪律（DocumentPublishApprovalPipelineIT 仅构造适配，标签不变）
bash scripts/check-it-tags.sh

# 4. 模块依赖方向（零 pom 改动，应仍通过）
bash scripts/check-module-deps.sh
```

**不跑** `mvn test` 全仓、不跑 `-Pintegration-test`。`DocumentPublishApprovalPipelineIT` 需 Testcontainers 起 PG，按既有灰度流程由维护者本地跑一次。

> **实施后补跑（2026-11-29）**：本地 Docker 可用，已按"窄作用域"补跑该 IT —— `mvn -o -pl company-rag-document -am -Pintegration-test test -Dtest=DocumentPublishApprovalPipelineIT -Dsurefire.failIfNoSpecifiedTests=false` → `Tests run: 8, Failures: 0`（`pgvector/pgvector:pg16` 镜像本地已有）。仍未跑全仓 `mvn test` 与全量 `-Pintegration-test`。

---

## 七、风险点

| # | 风险 | 后果 | 缓解 |
|---|---|---|---|
| 1 | `catch` 顺序写反（`RuntimeException` 在前） | 删除竞态被记为 `failed`；**编译通过、单测若只测正向路径则全绿**、告警被用户操作推高 | §6.2 用例 3 + §4.1 顺序约束；用例 3 必须先红后绿 |
| 2 | Timer 包进 `recover` 的 lambda 内层 | 失败率被重试倍数放大，告警长期噪声化直至被静音 | §6.2 用例 2 的"重试后成功 → count==1"断言 |
| 3 | 忘记预注册，或预注册漏了 `failed` | `check-alert-metrics.sh` 灰度时 exit 4；若跳过该脚本直接上线，则规则恒不匹配 → **告警永不触发**（本仓已定性的静默永久失效） | §6.1 用例 3 + §6.3 手工门禁步骤；灰度清单需写明"本告警必须用人工触发一次失败来验证真的会响" |
| 4 | 有人给指标加 `tenant`/`schema` 标签 | 序列基数随租户线性膨胀；指标端点成为租户元数据泄露面 | §3.2 明文禁止 + 本设计类注释登记理由；评审时按 R10/§3.2 直接打回 |
| 5 | 新参数插在构造器中间 | 3 处测试/IT 编译失败，或参数顺序错位导致静默传错对象 | §4.4「追加末位」约束 |
| 6 | mock 步骤未 stub `name()` 就构造 metrics | 构造期抛 `NullPointerException`（Micrometer `Tag.of` → `ImmutableTag` 走 `Objects.requireNonNull`；v2 原文误记为 `IllegalArgumentException`），测试直接红——不会静默产生垃圾序列 | §6.1 用例 6 + §4.4 装配顺序提示（仅 `PipelineStepExecutorTemplateTest` 需把构造下移） |
| 7 | `recordTask(SUCCESS)` 放在 `success(...)` 之后而非 try 块末尾 | `markPublished` 抛异常时同一文档同时记 success 与 failed，`tasks_total` 与文档数不可比、失败率被放大 | §4.2 位置约束 + §6.2 用例 5（先红后绿） |
| 8 | 告警分母含 `aborted` | 批量删除/取消上传稀释失败率 → 系统性失败漏报 | §5.2 分母 `outcome=~"success\|failed"` + §2.3 明文 |
| 9 | 把 `tasks_total` 当"文档处理量"解读（看板/runbook） | 补偿重放与自愈重投会让数值大于文档数，容量结论失真 | §4.2「`tasks_total` 的准确口径」+ 类注释 + §5.1 标注要求 |

### 7.1 数据库 / 权限 / 安全

- **零 DDL、零 SQL 改动**，不触碰 `sql/init.sql`、`sql/migrations/`、`SchemaMigrationConfig`，因此不涉及 D2「三处同步」漂移。
- **零权限面变化**：不改 `assertFailClosed`（`:214-225`）的 fail-closed 双校验，不改 `TenantContext` 的恢复与清理（`:110` / `:143` / `:204`）。埋点全部位于 fail-closed 断言之后，不存在"未校验租户就记录"的窗口。
- **零敏感信息**：指标只含步骤名与终态枚举，**不含** documentId / fileName / 异常文本。`fail()` 写库的 `errorMsg`（`:276`）绝不进指标标签——异常文本无界，既炸基数又可能带文件路径。
- **暴露面**：新序列出现在 9081 管理端口（`application.yml:199-211`，只暴露 `health,info,prometheus`，JMX 全禁），与既有指标同一暴露策略，不新增对外端口或端点。

---

## 八、范围外（显式登记，禁止夹带）

| # | 事项 | 为什么不做 |
|---|---|---|
| 1 | `PipelineNotFoundAfterDelete` 被 `DocumentPipelineRecover` 重试（`DocumentPipelineRecover.java:60` 只 ignore `CallNotPermittedException`），切分/落库共 2 次、向量化共 3 次尝试 | 文档已删还重试是既有浪费，但属行为变更；本设计只观测它，不改它。改了会让"aborted 的耗时"含义变化 |
| 2 | 补偿/自愈现有 5 个 Counter 的命名迁移出门禁盲区 | 牵动既有看板与 runbook，另案 |
| 3 | 按租户维度的解析指标 | 见 §3.2，须先评审暴露面 |
| 4 | 步骤延迟 P95 告警 | 解析耗时随文档体积跨越数量级，P95 阈值无稳定基线；需先积累 Grafana 观察期数据再议 |
| 5 | `tasks_total` 吞吐归零告警 | 见 §5.1，与"夜间无人上传"不可区分 |
| 6 | 把 `ExecuteTool` 拆分 / `SchemaMigrationConfig` 补测并入本设计 | 与 R10 无关，属另两条独立议题 |
| 7 | `DocumentPipelineRecover.java:24/27` 字段注释"最大重试次数（不含首次）"与实际语义相反（resilience4j `maxAttempts` 含首次） | 纯注释修正，但会与 §2.2 的数字口径一起被核对；本设计已在 §2.2 就地钉死正确口径，注释修正另案，避免评审焦点分散 |
| 8 | 补偿/自愈重放不计入独立口径（如 `trigger="compensation"` 标签） | 会增加标签基数、且需先定义"人工 retryStep"与"自愈重投"的区分口径；本设计只做"执行次数"单一口径并在 §4.2 写明，区分另案 |

---

## 九、R10 对齐说明

实施后 R10 的"文档解析"部分闭环，判据三条同时成立：

1. 解析→切分→落库→向量化四步**各有**请求数（`_count`）、延迟（`_sum`/`_max`）、错误率（`failed` / (`success|failed`)）三类数据；
2. 存在一条会在系统性失败时真的响的告警，且其指标名与标签选择器被 `check-alert-metrics.sh` 覆盖（`rag_` 前缀命中扫描正则；分子的等值选择器由第 5 步校验，分母的正则被显式跳过）；
3. 指标契约（名、标签键、outcome 取值）有单元测试锁定，改名即红。

**不闭环的部分**：R10 同时要求"LLM 调用"指标。Agent 侧 LLM 调用是否全部纳入 `RagMetricsRecorder` 之外还有缺口，本轮未核查、不在范围内，不做"R10 全面闭环"的表述。

---

## 十、v1 → v2 评审意见处理记录

| 编号 | 等级 | 意见 | v2 处理 |
|---|---|---|---|
| S1 | 严重 | `recordTask(SUCCESS)` 放在 `success(...)` 之后，`markPublished` 抛异常会同时记 success + failed | §4.2 改为"try 块最后一条语句"并给出理由；新增 §6.2 用例 5 与风险 7 |
| W1 | 警告 | `tasks_total` 实为"执行次数"（补偿重放 / 自愈重投会重复计），未登记 | §4.2 新增"准确口径"段并列入类注释要求；§5.1 要求看板与 runbook 标注；风险 9；§8 第 8 条 |
| W2 | 警告 | 重试次数事实写错（`max-attempts` 含首次） | §2.2 新增"重试次数口径"段，改为"共 2 次 / 3 次尝试"；§5.2 `for` 说明与 §8 第 1 条同步；注释瑕疵登记为 §8 第 7 条 |
| W3 | 警告 | 告警分母含 `aborted`，批量删除会稀释失败率（漏报） | §2.3 与 §5.2 分母改为 `outcome=~"success\|failed"`；新增 §4.3 门禁路径表说明为何分子必须保留等值选择器；§6.3 退出码说明同步；风险 8 |
| W4 | 警告 | §4.4 mock 陷阱描述与 §6.1 用例 3 断言不自洽 | §4.4 改为"仅 `PipelineStepExecutorTemplateTest` 命中"，明确未 stub 时构造期抛 `IllegalArgumentException`；§6.1 用例 3 断言改为 `count()==0`，新增用例 6 `nullStepNameMustFailFast`；风险 6 同步 |
| A1 | 建议 | `runSteps` 内 `pushState` 抛异常也属不可对账 | §4.2 不可对账清单补齐第三项 |
| A2 | 建议 | 计时起点在 `pushState` 之后，`_sum` 不含状态落库耗时 | §4.1 新增口径说明；§3.1 `recordStep` javadoc 要求同步 |
| A3 | 建议 | `outcome` 缺取值校验，拼错即静默失效 | §3.1 增加取值校验要求；新增 §6.1 用例 7 `unknownOutcomeMustReject` |

**结论**：1 严重 + 4 警告 + 3 建议全部采纳，无驳回项。v2 未引入范围外改动（§8 仍为 8 条，新增两条均为显式登记的"不做"）。

> 订正说明：本表 W4 与 §4.4/§6.1/风险 6 原写的异常类型有误，已按 Micrometer 实际行为统一改为 `NullPointerException`（见 §4.4 旁注），表格保留原文以维持评审记录的可追溯性。

---

## 十一、实施后在线验证记录（2026-11-29）

本机 Docker 可用（`docker-redis-1` / `docker-pgvector-1` 运行中，`prom/prometheus:v2.53.1` 与 `pgvector/pgvector:pg16` 镜像本地已有），§6.3/§6.4 登记的三项在线检查全部补跑。

| # | 检查 | 命令要点 | 结果 |
|---|---|---|---|
| 1 | `promtool check rules` | `docker run --rm -v <repo>:/workspace:ro -w /workspace --entrypoint promtool prom/prometheus:v2.53.1 check rules prometheus-rules.yml` | `SUCCESS: 15 rules found`，exit 0 |
| 2 | `check-alert-metrics.sh` 对真实端点 | `mvn -o -pl company-rag-bootstrap -am package -DskipTests` → `java -jar`（dev profile，管理端口 9081）→ `bash scripts/check-alert-metrics.sh http://localhost:9081/actuator/prometheus` | exit 0；`标签选择器：3 个已校验 / 1 个跳过（非等值匹配）`。跳过的那条正是分母 `outcome=~"success\|failed"`，与 §6.3 预期一致 |
| 3 | 端点预注册实况 | `curl /actuator/prometheus \| grep rag_document_pipeline` | 33 行；`{step,outcome}` 8 条 Timer 序列（`_count`/`_sum`/`_max`）+ 任务级 Counter 家族，`count` 均为 0 —— 证明未发生任何真实调用即已暴露，§4.3 预注册生效 |
| 4 | 规则可加载且求值不报错 | 临时 Prometheus 挂载仓库内 `prometheus-rules.yml` | 5 组 15 条全部加载；`CompanyRagDocumentPipelineFailing` `health: ok`、`lastError: ""`；抓取到的 `rag_document_pipeline_step_duration_seconds_count` 序列 8 条 |
| 5 | **告警真的会响**（风险 3 要求） | 仓库外临时合成端点喂 `outcome="failed"` 递增计数（标签集与真实端点一致），同一份 `prometheus-rules.yml` 求值，`evaluation_interval` 调密 | `inactive → pending → firing`（`value=1`、`severity=critical`、`summary=文档入库步骤失败率过高`），走完 `for: 10m` 后确认 firing |

**旁注（第 5 项的取证口径）**：合成端点只用于验证**规则表达式与标签契约能否真的响应**，不参与 Java 侧埋点正确性判定（后者由 §6.1/§6.2 单测锁定）。之所以不直接对真实实例制造失败：`/api/document/upload` 需 JWT 且真实失败依赖外部 Embedding 供应商，注入成本与副作用都更高。第 3、4 项已在真实实例上确认序列与标签键完全一致，故第 5 项的响应性结论可迁移。

**灰度清单**：本次在线验证只在开发机完成，生产环境仍有两项本地覆盖不到的确认（`rag_` 前缀序列在真实数据源可见、`tasks_total` 的看板标注口径），已落到 `docs/deployment/document-pipeline-metrics-gray-release.md`。

**清理（已复核）**：三个临时容器（`promtool-check-pipeline` / `prom-pipeline-verify` / `prom-alert-verify`）已删除，`docker ps -a` 无残留；`java`（9081/8081）与合成端点（9102）进程已终止，9081/9098/9099/9102 均无监听；临时 Prometheus 配置与合成端点脚本均在仓库外（`/tmp/prom-pipeline-verify/`），`git status` 确认未进入版本控制。
