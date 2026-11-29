# Agent 工具审批（异步 HIP）灰度放开 runbook

> 适用范围：`agent.approval.*` 从默认关闭（`false`）放开到生产可用的全过程。
> 依据：`docs/superpowers/plans/2026-11-11-agent-tool-approval-async-hip.md`
> （§14 v16 真机走查、§20 v22 审批中心页走查、§21 v23 门禁归属决策）。
> 本文所有指标名、阈值、配置项、行为结论均来自代码与实跑，不含推测。

---

## 0. 一句话结论

开关 `agent.approval.enabled` 默认 `false`（`application.yml:271`）。放开前必须完成
第 1 节全部前置检查；放开按「单租户试点 → 观察窗口 → 全量」三档推进，
每档的进入/退出条件见第 3 节。**回滚不是「关掉开关就完事」，见第 5 节。**

---

## 1. 放开前置检查清单（逐项打勾，缺一不得放开）

### 1.1 环境前置

```bash
# Docker 守护进程必须在运行。审批域 IT 用 Testcontainers 自起 PG，
# 不依赖本机 docker-pgvector-1(5433)，但 Testcontainers 本身要连 Docker。
docker info >/dev/null && echo "docker OK" || echo "Docker 未运行 —— 门禁无法执行"
```

若 Docker 未起，Testcontainers 的报错形如
`Could not find a valid Docker environment` / `DockerClientProviderStrategy` 找不到环境，
**这是环境问题，不是审批逻辑缺陷**，不要去查审批代码。

### 1.2 灰度前门禁（T9 决策：集成 IT 在此强制执行，日常 verify.sh 不含）

> 🟢 **2026-11-29 裁决（计划文档 §62）：门禁改为「实跑 / 证据」双模式，「已知红」这一态自此不存在。**
> 旧口径（计划 §55 方案 D：托管 runner 无 docker ⇒ stage 常驻红、镜像 stage 被串行阻断、
> 只能本机补镜像）**已被取代**。事实依据不变：Gitee Go 托管 runner
> （`ccr-57qb48sp-vpc.../ubuntu:plugin-24`，2C4G）**没有 docker 命令**，审批域 9 个 IT 里
> 8 个要用 Testcontainers 起 PG。变的是**凭据来源**：无 docker 时不再判红，改为校验仓库里
> 签入的门禁回执 `scripts/approval-gate-receipt.properties` 是否与当前代码哈希严格匹配。
>
> **改任何 `*/src/main/*` 或门禁脚本而不重跑门禁 ⇒ 影响面哈希不符 ⇒ 红。**
> 证据模式**不等于 exit 0**，它是「换凭据」不是「取消门禁」；**不得**把 docker 探测或
> `gate-receipt.sh verify` 改成 `exit 0` 式跳过（假绿，触碰 P-5 红线）。
>
> **四态判据（逐字比对日志前缀，不要凭印象；前三个前缀互斥，命中一个就别再按另一个处置）**：
>
> | 态 | 日志特征（脚本实际输出） | 含义 | 处置 |
> |---|---|---|---|
> | **① 证据模式通过**（绿） | `[approval-gate-it] 证据模式通过` | 无 docker，但签入回执与当前代码哈希匹配 | 正常放行；门禁是本流水线**最后一个** stage，绿即整条流水线绿 |
> | **② 证据不成立**（红） | `[gate-receipt] 证据不成立：…`（如「影响面哈希不符」「回执文件不存在」「回执未被 git 跟踪」） | 代码/门禁脚本已变更但回执未随之刷新 | **在有 Docker 的机器重跑门禁**并把新回执与代码变更**同一次提交** |
> | **③ 探测失效**（红） | `[gate-receipt] 探测失效：…` | 回执机制本身跑不动（缺 `sha256sum`/`git`、无索引、IT 源文件匹配数≠1、路径越界、清单为空） | **重跑门禁完全无效**，按第四态单独处置环境；详见 spec §8.4 |
> | **④ 真跑失败**（红） | `[ci-it] 未通过：` / `[ci-it] 断言失败：存在未真正执行或未通过的集成测试类` / `[ci-it] 扫描失效：` / 任意 `Tests run: N, Failures: M` 且 `M > 0` 或 `Errors > 0` | runner 有 docker、测试真跑了且未过 | **真回归**，必须查审批代码 |
>
> **①与④互斥（区分技巧保留其形、改其神）**：出现 `[approval-gate-it] 证据模式通过` 时
> **必然没有任何 `Tests run:` 行**（证据模式根本不跑测试）；一旦出现 `Tests run:`，说明
> docker 是有的、测试真跑了，此后任何红都是真红，不要再拿「证据模式」当解释。
>
> ⚠️ 两条**仍然成立的平台机制事实**（本轮方案的出发点，不是错误）：
> ① Gitee Go 平台 stage 策略只有 `blocked/failFast/retry/timeout/triggerMode`，
> **无 `allowFailure`/`continueOnError`** ⇒ 想让下游恢复只能靠「**换凭据**」，
> 不能靠「标记允许失败」，删 stage 或 `exit 0` 两条权宜手段**均不可接受**。
> ② 回执**可被手工伪造**，CI 无法识别（spec §9 风险 1）⇒ 回执变更必须与触发它的
> 代码变更同一次提交，评审时把两者当同一份证据看。

> **下游为什么会被阻断（完整因果，别只看结论）**：
> 这不是配置失误，是**平台机制 + 门禁设计**共同决定的三层结果，逐层拆开：
>
> **第 1 层：stage 严格串行，上游红不触发下游。**
> `.workflow/流水线 -202607241741.yml` 里 stage 是平铺顺序、无并行声明。
> **现为两个**：`Maven 构建与测试`（行 5）→ `审批域集成测试门禁`（行 26）。
> 原第三个 `Docker 镜像构建` 已于 2026-11-29 停用（理由见下方「镜像 stage 的当前状态」）。
> YAML 第 23 行注释已写明这条平台行为。门禁在镜像之后时，镜像 stage **连调度都不会发生**
> （不是「跑了然后失败」）——这条平台机制**仍然成立**，只是如今门禁已是末位 stage，
> 暂无下游可被阻断。
>
> **第 2 层（2026-11-29 已订正）：门禁在托管 runner 上不再必然红。**
> 旧事实仍然成立：审批域 IT 靠 Testcontainers 起真 PG，托管 runner 无 docker daemon ⇒
> `command -v docker` 失败。**旧行为**是打印「runner 未提供 docker 命令，集成测试无法执行」
> 并 `exit 1`（脚本头注释当时明写「不得改成 warn 后跳过，那会让门禁变成假绿」）。
> **现行为**：该分支改为进入**证据模式**，用 `gate-receipt.sh verify` 校验签入回执；
> 「不得 warn 后跳过」这条约束**没有被放松**，只是把凭据从「本 runner 刚跑了一遍」
> 换成「仓库里存在与当前代码严格匹配的门禁证据」。
>
> **第 3 层：平台没有「已知红放行」这个字段。**
> 若平台有 `allowFailure`，第 1 层的串行阻断本来可以被单点豁免掉。
> 但平台下发的 stage 策略字段只有 `blocked/failFast/retry/timeout/triggerMode`，
> 没有对应物。⇒ 解绕只能靠「**换凭据**」（证据模式），不能靠「标记允许失败」；
> 而「删 stage」（退回 §53 的静默失效）与「让脚本 `exit 0`」（假绿、触碰 P-5 红线）
> 两条权宜手段**均不可接受**，本轮也**不需要**它们。
>
> **⇒ 镜像 stage 的当前状态（2026-11-29 停用，方案 A）**：门禁 stage 在托管 runner 上走证据模式，
> 回执匹配即绿；四种日志形态与各自处置见上面**四态判据表**，此处不再重复。
> 下游「Docker 镜像构建」stage **已整段注释停用**，流水线现为两个 stage：
> `Maven 构建与测试` → `审批域集成测试门禁`。
>
> **停用理由（不是「修好了」，是「判定它不该存在」）**：门禁放行后，镜像 stage 暴露出自己的
> 独立故障 —— `repository` 写的是 `registry.gitee.com/longhudaochang/company-rag`，而**该域名
> 不存在**（CI runner 与本机两个独立解析器均报 `no such host` / `Non-existent domain`）；
> buildkit 各步全部 `DONE`、manifest 已导出，**只在最后 push 时挂在 DNS 解析** ⇒ 该 stage
> 自引入起从未 push 成功过，与门禁改造无因果关系（完整证据见计划 §62.10）。
> 进一步查证发现**它没有消费方**：`docker-compose.yml` 的 `app` 服务是 `build: .` 本地构建，
> 全仓库无任何 `docker pull` ⇒ 推上去的镜像无人使用。
> 叠加近三个月无远程部署计划 ⇒ 裁决为**停用**而非修复（计划 §62.11）。
>
> **⇒ 镜像的唯一产出路径是本机构建**，这是**设计如此**、不是权宜手段：
> `docker build -t company-rag:latest .` 或 `docker-compose up -d --build`
> （见 `docker-deployment-guide.md`）。别把门禁绿误读成镜像已自动发版 —— 本来就没有自动发版。
>
> **停用付出的代价（如实登记，别当成免费午餐）**：CI 不再验证 Dockerfile 能否构建成功，
> Dockerfile 改坏只能在本机 `docker build` 时暴露。
>
> **后续可选优化 = 方案 B（未排期，出现真实远程部署需求时再接）**：接阿里云 ACR 个人版。
> 控制台 `cr.console.aliyun.com` → 个人实例 → 建命名空间 → 「访问凭证」页取用户名并单独设密码
> （**不是阿里云登录密码**）；`repository: registry.cn-hangzhou.aliyuncs.com/<命名空间>/<仓库名>`；
> CI 侧必须用**公网**域名，不要用 `registry-vpc.*`（Gitee Go runner 在百度云，进不了阿里云内网）；
> `tag` 建议用 `${GITEE_PIPELINE_BUILD_NUMBER}` 替代 `latest`（可回滚、避免部署机缓存不刷新）；
> 凭据走平台「通用变量」注入，**不得再写明文**。详见计划 §62.11。
>
> **一句话**：串行阻断是**架构上想要的**——stage 顺序本身就是
> 「先过单测 → 再跑门禁 IT → 最后才允许打镜像」这条策略（计划 §54.1(c)）。
> 2026-11-28 之前托管 runner 缺 docker 让中间那道闸门**永远关着**（策略正确、执行环境
> 不满足）；2026-11-29 起闸门改为「凭据匹配即放行」，策略不变，凭据可移植。
> 同日镜像 stage 停用后，该策略退化为「先过单测 → 再跑门禁 IT」两段；
> **策略的强制力没有削弱**（原本「打镜像」那一段也从未真正执行成功过）。
> 升级触发条件见计划 §55.8 末段（三条任一成立才重开评估）与 §62。

> **P-3 之后（2026-11-26）**：本节命令由 CI 的 `approval-gate-it` stage 自动执行
> （`scripts/ci-approval-gate-it.sh`，见 6.3）。2026-11-29 起该 stage 在无 docker 的托管
> runner 上走**证据模式**，不再靠本节命令兜底；**本节的本机执行仍是「产出 / 刷新回执」的
> 必做项** —— 改了 `*/src/main/*` 或门禁脚本，只有在本机实跑一次才能生成新回执，
> CI 才会转绿。手工执行时把 `mvn` 换成本机路径并带上 `-o -Dmaven.repo.local=...` 即可；
> CI 侧不加 `-o`，走 runner 的在线仓库。

> **§42 之后（2026-11-27）**：**不要再手抄 `-Dtest` / `-pl` 清单**。门禁成员的唯一数据源是
> `scripts/gate-it-manifest.sh`（= git 索引里全部 `*IT.java` − 显式豁免清单），CI 与本地预检
> 都从它派生，因此下面的命令**刻意写成从脚本取值**，手抄等于重新引入 §42 消灭的那份副本。
> 想知道本轮到底会跑哪 9 个类：`bash scripts/gate-it-manifest.sh`。

> **§44 之后（2026-11-28）**：**外部真库口径**（依赖已在运行的 5433 PG / `-Dit.pg=true`，
> 由 `scripts/run-it.sh` 人工执行的那条链路）也收进了同一个数据源。以前 `run-it.sh` 的两条
> `-Dtest` 是手抄的，新增依赖真库的 IT 即使正确登记进豁免清单也不会被跑到。现按组取值：
> `bash scripts/gate-it-manifest.sh --external tenant`（租户隔离口径）、
> `--external bootstrap`（`--all` 全链路口径）。组由**所在模块**推导，所以新增豁免类会自动
> 落组，无需第二处登记；组名写错或组被清空一律 `exit 2`（取值失效），**不返回空串**。
> `run-it.sh` 取值失败即直接失败退出，**没有任何硬编码兜底**。

**首选入口（会自动写回执，自带陈旧报告清理与独立断言）**：

```bash
cd D:/tmp/CompanyRag
# 本机有 Docker ⇒ 实跑模式：跑完 9 类 IT 全绿后自动更新 scripts/approval-gate-receipt.properties
JAVA_HOME=D:/programFile/java/jdk-17 \
  MAVEN_REPO_LOCAL=D:/programFile/ai-repository \
  MVN=D:/programFile/java/apache-maven-3.6.3/bin/mvn \
  bash scripts/ci-approval-gate-it.sh
# 跑完记得 git add scripts/approval-gate-receipt.properties，并与触发它的代码变更同一次提交
```

> 回执哈希读的是 **git 索引**，`mvn` 编译的是**工作树**，两者不一致时这份绿描述的对象
> 不可信 ⇒ 跑之前先把影响面内的改动全部 `git add`，否则 `write` 会以 `探测失效` 拒写
> （门禁判红，这是设计意图，不是脚本 bug）。

**展开版（仅在需要自定义 `-o` / 仓库路径、或要单独复现某几个类时使用）**：

```bash
cd D:/tmp/CompanyRag
# 清单唯一数据源：任一非 0 说明门禁清单不可信，此时预检结果没有意义
GATE_IT_CLASSES=$(bash scripts/gate-it-manifest.sh --classes) || exit 1
GATE_MODULES=$(bash scripts/gate-it-manifest.sh --modules) || exit 1
JAVA_HOME=D:/programFile/java/jdk-17 \
  D:/programFile/java/apache-maven-3.6.3/bin/mvn -o \
  -Dmaven.repo.local=D:/programFile/ai-repository \
  -Pintegration-test \
  -pl "$GATE_MODULES" -am \
  -Dtest="$GATE_IT_CLASSES" \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

> 展开版**不写回执**（回执由 `scripts/gate-receipt.sh write` 负责，只有首选入口会调它），
> 所以用它跑绿之后仍要手工补一次 `bash scripts/gate-receipt.sh write "$(bash scripts/gate-it-manifest.sh --classes)"`。

**2026-11-25 实跑结果**（cwd `D:/tmp/CompanyRag`，`real 1m52.773s`，`BUILD SUCCESS`）：

| 模块 | IT 类 | Tests run | 结果 |
| --- | --- | --- | --- |
| document | `DocumentPublishApprovalPipelineIT` | 8 | 绿 |
| agent | `AgentApprovalResumeRealSaverIT` | 5 | 绿 |
| agent | `ToolApprovalConcurrencyIT` | 8 | 绿 |
| rag | `AgentApprovalResumeFallbackGateIT` | 2 | 绿 |
| workflow | `JsonGraphWorkflowIT` | 4 | 绿 |
| workflow | `WorkflowDefinitionDdlIT` | 4 | 绿 |
| web | `TenantAgentIsolationIT` | 4 | 绿 |

合计 35 例，`Failures: 0, Errors: 0, Skipped: 0`。

> 该表是 2026-11-25 的快照，用例数会随后续提交增长（1.3 记录了 2026-11-26 同一批 IT 已为 38 例
> 及其成因），比对结果时以「Failures/Errors 为 0」为准，不要拿用例总数当固定基线。
>
> **§52（2026-11-28）最新一次联合实跑**：门禁成员已增至 **9 个**（新增
> `WorkflowInfraIntegrationIT`、`CheckpointIndexIdempotencyIT`），`bash scripts/ci-approval-gate-it.sh`
> 三轮 `GATE_RC=0`，9 类 `Tests run` 为 2/6/3/8/4/4/10/4/5（合计 46 例）零失败零错误。
> 原样命令与输出见计划文档 §52 与本文件 6.3 第 30 条。
>
> **2026-11-29 起该表口径由回执文件承载**：逐类 `Tests run/Failures/Errors` 与影响面哈希
> 现在写在 `scripts/approval-gate-receipt.properties`（`GATE_CLASS_*=跑数/失败数/错误数`、
> `GATE_TESTS_TOTAL`、`GATE_IMPACT_SHA256`），CI 证据模式逐类校验它，不再靠人比对日志表格。

> 日志里出现 `PostgresSaver -- error executing command` +
> `PSQLException: ERROR: permission denied for schema tenant_appr_saver_it` 属**预期输出**：
> `AgentApprovalResumeRealSaverIT:103` 用非特权应用身份连接，该报错正是被测行为的证据之一。
> 不要因它判定失败，判定只看 surefire 计数与 `BUILD` 结果。

### 1.3 整模块放开（P-5 已修复；四模块联合已实跑通过）

**历史症状**：直接用「`-Pintegration-test` 不加 `-Dtest`」的整模块放开时，`company-rag-rag`
会因 `SiliconFlowRerankClientIntegrationTest` 报

```
IllegalStateException: Unable to find a @SpringBootConfiguration by searching packages upwards from the test.
```

而 **BUILD FAILURE**。该类当时带 `@IntegrationTest`（含 `@SpringBootTest`）却无可用
`@SpringBootConfiguration`，属早于本方案的历史遗留缺陷（引入自 `be06da60`，因默认
`excludedGroups=integration-test` 从未被执行过，缺陷长期不可见）。

**已修复（P-5 关闭）**：该类不再起 Spring 容器 —— 被测对象本就只是一个由
`RerankConfigProperties` 构造的 `RestClient`，故改为直接 new；并加类级
`@EnabledIfEnvironmentVariable`，未配置真实 `SILICONFLOW_API_KEY`（未设置，或值等于
yml 占位符 `default_siliconflow_api_key`）时整类**跳过**而非失败。三态实测：

| 环境 | 结果 |
|------|------|
| 无 `SILICONFLOW_API_KEY` | `tests=4 skipped=4 failures=0`，EXIT=0 |
| 值为占位符 `default_siliconflow_api_key` | 同上（负向预查生效，不会拿占位符打真机） |
| 假的 `sk-…` 值 | `skipped=0 errors=4`（`401 Unauthorized`）—— 证明守卫确有放行能力，不是永久跳过 |

**修复后的实跑范围（2026-11-26 已补齐四模块联合）**：

- 单模块（P-5 关闭当轮）：`company-rag-rag` 整模块放开，`Tests run: 222, Failures: 0, Errors: 0, Skipped: 4` / **BUILD SUCCESS**。
- **四模块联合放开（本轮实跑，此前的限定已撤销）**：

```bash
cd D:/tmp/CompanyRag
JAVA_HOME=D:/programFile/java/jdk-17 \
  D:/programFile/java/apache-maven-3.6.3/bin/mvn -o \
  -Dmaven.repo.local=D:/programFile/ai-repository \
  -Pintegration-test \
  -pl company-rag-agent,company-rag-rag,company-rag-web,company-rag-workflow -am test
```

2026-11-26 08:36~08:38 实跑：**BUILD SUCCESS，`Total time: 02:44 min`**，`-am` 带入的 9 个模块
surefire 汇总 **合计 1309 例，Failures: 0，Errors: 0，Skipped: 11**：

| 模块 | tests | failures | errors | skipped |
|---|---|---|---|---|
| common | 88 | 0 | 0 | 0 |
| tenant | 121 | 0 | 0 | 7 |
| document | 127 | 0 | 0 | 0 |
| agent | 371 | 0 | 0 | 0 |
| mcp | 17 | 0 | 0 | 0 |
| mcp-client | 30 | 0 | 0 | 0 |
| rag | 225 | 0 | 0 | 4 |
| workflow | 145 | 0 | 0 | 0 |
| web | 185 | 0 | 0 | 0 |

11 例 skipped 全部可解释、且都不是审批域：`RlsIsolationTest` 6 例 + `AuditLogTenantIsolationIT`
1 例（均为 `@EnabledIfSystemProperty(named="it.pg", matches="true")`，未传 `-Dit.pg`）、
`SiliconFlowRerankClientIntegrationTest` 4 例（无真实 key，P-5 守卫按设计跳过）。

`*IT` 实际执行 8 个类、**38 例全绿**：`DocumentPublishApprovalPipelineIT` 8、
`AgentApprovalResumeRealSaverIT` 6、`ToolApprovalConcurrencyIT` 10、
`AgentApprovalResumeFallbackGateIT` 2、`JsonGraphWorkflowIT` 4、`WorkflowDefinitionDdlIT` 4、
`TenantAgentIsolationIT` 4，另有白名单 `AuditLogTenantIsolationIT` 1 例按设计跳过。

> 与 1.2 的 35 例差异说明（不是回归）：1.2 那张表是 2026-11-25 的快照，此后
> `a81b456` / `ed01f37` 给 `AgentApprovalResumeRealSaverIT`（5→6）与
> `ToolApprovalConcurrencyIT`（8→10）补过用例，故同一批 IT 现为 38 例。

**结论**：整模块放开（去掉 `-Dtest`）已实跑通过，1.2 的 `-Dtest` 白名单版**不再是因为
「联合放开没验证过」才保留**。两者现在的区别只是范围与耗时：白名单版只跑审批链路相关 IT
（约 1m50s），整模块放开跑全部 1309 例（约 2m44s）。按 1.2 的 T9 决策，日常仍可用白名单版做
门禁；整模块放开版已具备作为放开前最终验证的资格。

> **§42 之后（2026-11-27）的口径修正**：上面「白名单版」这个说法已经名不副实 —— 它现在不是
> 一份人工维护的名单，而是 `scripts/gate-it-manifest.sh` 从 git 索引派生出的**全部非豁免 `*IT`**
> （当前 9 个类）。也就是说 1.2 与 1.3 的区别**不再是「白名单 vs 放开」**，而是：
> 1.2 = 全部 `*IT`（− 3 条外部依赖豁免）+ 独立断言；1.3 = `*IT` 加上全部普通单测。
> 新增 `*IT` 会自动进 1.2，无需任何人工登记；本节手写的 `-pl` 只影响 1.3 的放开范围，
> 与门禁无关，故不随门禁清单变动。

> **§43 之后（2026-11-27）**：门禁**成员**口径不变（仍是 `gate-it-manifest.sh` 派生），
> 但两处判定收紧了，本地预检要按新口径理解结果：
> 1. `ci-assert-it-ran.sh` 认报告名由「后缀匹配」改为「去 `.txt` 取最后一段 = 期望简单类名」。
>    以前只跑出 `AgentFooIT` 就能冒充 `FooIT`，现在必须真有 `FooIT` 的报告，否则 `exit 1`。
> 2. `gate-it-manifest.sh` 新增简单类名唯一性校验：两个模块出现同名 `*IT` 时直接 `exit 1`
>    （`-Dtest` 与断言都只带简单类名，重名会让断言只认到其中一份报告）。
>    本地预检若报「简单类名重复」，先改名，不要绕过。
>
> 退出码语义：0 通过 / 1 违例 / 2 扫描失效（报告根不存在、零报告）。**2 不是通过**。

真机 rerank 的 `latency < 5000ms` 断言只在配了真实 key 时才会执行，属外网链路粗筛，
**不是性能 SLA**，不得作为性能结论引用。

### 1.4 可观测性前置

本机 PATH 里没有 `promtool`，但本地已有 `prom/prometheus:v2.53.1` 镜像，可直接借用其中的
`promtool` 二进制。用 stdin 管道喂规则文件，可绕开 Docker Desktop 目录共享未授权的问题：

```bash
# cwd = 仓库根目录
docker run -i --entrypoint promtool prom/prometheus:v2.53.1 \
  check rules /dev/stdin < prometheus-rules.yml
```

**已实跑（v28 轮次，exit=0；L-7 加规则后本轮复跑，同为 exit=0）**：

```
Checking /proc/self/fd/0
  SUCCESS: 12 rules found
```

13 条 = 可用性 2 + 性能 2 + 容量 2 + **审批域 7**（`prometheus-rules.yml`，v28 时为 11 条/审批域 5，
本轮为 L-7 退化分支新增 `CompanyRagApprovalToolCallIdMissing` 后复跑；
§46 为「积压测不到」新增 `CompanyRagApprovalBacklogUnknown` 后复跑），
即审批域 7 条告警的 PromQL 语法、`for` 时长格式、annotation 模板函数全部通过校验。

```bash
# §46 复跑（容器化，无需起 Prometheus；管道方式，仓库文件零改动）
cat prometheus-rules.yml | docker run -i --entrypoint promtool prom/prometheus:v2.53.1 check rules /dev/stdin
```

```
Checking /proc/self/fd/0
  SUCCESS: 13 rules found
```

**判别力已验证**（对规则文件做临时变异、经管道送容器，仓库文件零改动）：

| 变异 | 结果 |
| --- | --- |
| `agent_approval_pending > 10` 改成非法操作符 `~*` | `FAILED: could not parse expression: parse error: unexpected character: '~'`，exit=1 |
| 审批组名改成与 `company-rag-availability` 重复 | `FAILED: groupname ... is repeated in the same file`，exit=1 |
| `for: 5m` 改成 `for: 5xx` | `FAILED: unknown unit "xx" in duration "5xx"`，exit=1 |
| annotation 里 `humanizePercentage` 改成不存在的函数 | `FAILED: function "humanizeBogus" not defined`，exit=1 |
| 删掉某条 alert 的 `expr` 字段 | `FAILED: field 'expr' must be set in rule`，exit=1 |

> 🔴 **promtool 的能力边界（必须在放开前用另一条命令兜住）**：把指标名改成根本不存在的
> `agent_approval_pending_TYPO`，promtool **仍然返回 `SUCCESS: 11 rules found`、exit=0**
> （11 为 v28 变异当时的规则条数，本轮新增 L-7 告警后为 12，不影响该结论）。
> 它不连接任何数据源，无法发现「规则引用的指标从未被应用暴露」——而这恰恰是审批告警
> 唯一会**静默永久失效**的形态。该盲区由 `scripts/check-alert-metrics.sh` 对着真实
> `/actuator/prometheus` 端点兜住（v28 起该脚本的抽取正则已扩到 `agent_approval_*`，
> 此前只匹配 `rag_*`，审批域 7 个指标家族完全不在其覆盖面内）。放开前必须补跑：
>
> ```bash
> bash scripts/check-alert-metrics.sh http://localhost:9081/actuator/prometheus
> # 期望 exit=0
> # exit=2 端点不可达或需鉴权
> # exit=3 规则引用了端点未暴露的指标**家族**（指标名写错）
> # exit=4 家族对、但**标签选择器**在端点上匹配不到任何样本（§48 新增）
> # exit=5 无法判定：规则文件不可读，或一个 rag_*/agent_approval_* 引用都没抽到（§48 新增）
> ```
>
> **§48 扩展（2026-11-28）**：该脚本原先只做**家族名**差集，拦不住「家族名写对、标签写错」。
> `prometheus-rules.yml` 里有 2 处带标签选择器（`agent_approval_decisions_total{decision="timeout"}`、
> `agent_approval_resume_outcome_total{outcome="failed"}`），把 `timeout` 误写成 `approve` 时旧版仍
> 给绿灯，而表达式恒空 ⇒ 审批超时告警**永不触发**，promtool 同样查不出。现第 5 步会逐个确认
> 端点上存在**同时满足这些标签**的样本（只校验等值匹配 `=`；`!=` / `=~` / `!~` 无法用「该值是否
> 存在」判定，跳过并在汇总里计数）。零流量下即可成立 —— Micrometer 在指标注册期就预注册了全部
> 标签组合的 0 值序列（见 6.3 第 27 条），**不需要先造审批流量**。真实规则文件实跑输出
> `标签选择器：2 个已校验 / 0 个跳过`、`EXIT_CODE=0`；6 条探针与 2 次变异判别力见计划 §48.2/§48.3。
> 能力边界（不假装覆盖）：只校验规则里**字面写出**的等值选择器，`sum by (decision) (...)`
> 这类运行时动态产生的标签不在其覆盖面内。
>
> 本轮**未执行**该命令：应用未运行（`curl` 实测 `HTTP=000`，脚本按设计返回 exit=2）。
> 静态对账已做过一轮并通过：规则里 8 个 `agent_approval_*` 引用名（v28 时为 7 个，本轮新增
> `agent_approval_toolcall_id_missing_total`），与
> `ToolApprovalMetrics` 的 Micrometer 注册名（点分名转下划线 + Timer/DistributionSummary
> 的 `_seconds_sum/_count`、`_sum/_count` 后缀；新 counter 为
> `agent.approval.toolcall.id.missing` → `agent_approval_toolcall_id_missing_total`）逐一对上，
> 无缺失。新 counter 在 `ToolApprovalMetrics` 构造期预注册且该 bean 无开关条件，端点必然暴露。
>
> **§46 复算：9 个**（新增 `agent_approval_converge_failures_total`，注册名
> `agent.approval.converge.failures` → counter 自动加 `_total`）。该序列的存在性**不再只靠静态对账**：
> `ToolApprovalMetricsPrometheusTest` 用真 `PrometheusMeterRegistry` 断言端点文本里
> 零流量即存在 0 值序列、且 `recordConvergeFailure()` 能把它推到 1 —— 这是 promtool 查不出、
> 而 `check-alert-metrics.sh` 要等应用起来才拦得住的那一类缺陷，现已在单测层前置。
> 放开前仍须补跑上面的 `check-alert-metrics.sh`（脚本剥离规则**不含** `_total`，
> 故该名字会被原样对账，不会被误剥成不存在的家族）。
>
> **§47 结项（2026-11-28）**：该补跑**已执行且通过**（`EXIT_CODE=0`），上述「9 个引用名」
> 按脚本的家族名口径实为 **7 个**（`decisions_total` / `pending` 各被两条规则引用两次，
> `wait_duration_seconds` 与 `resume_attempts` 各拆成 `_sum`/`_count` 两个字面名），
> 7 个家族全部在端点命中。红路径亦实跑：exit=2（端点不可达）、exit=3（注入
> `agent_approval_converge_failures_TYPO`）。原样文本行、退出码与真 Prometheus 的
> `min(rate())` 求值结果见计划 §47.2 / §47.3 / §47.4；脚本不校验标签选择器这一新盲区见 §47.5。
> （⚠️ 时态限定：上面这句是 **§47 结项时点**的记录，该盲区**已由 §48 闭合**，现状不成立。
> 现存边界只剩「非等值匹配与格式不合规的选择器跳过并计数」，见 §4.2 与计划 §48.1(b)。）

---

## 2. 配置开关与调整影响面

配置前缀 `agent.approval`（`company-rag-bootstrap/src/main/resources/application.yml:271~283`）。

| 配置项 | 环境变量 | 默认值 | 调整影响面 | 回滚值 |
| --- | --- | --- | --- | --- |
| `enabled` | `AGENT_APPROVAL_ENABLED` | `false` | 总开关。关→新请求一律不挂起（`ToolApprovalService.needsApproval:273` 直接返回 false） | `false` |
| `high-risk-tools` | `AGENT_APPROVAL_HIGH_RISK_TOOLS` | `execute` | 高危工具名逗号清单，与工具自身 `requiresApproval()` 取并集（`ToolApprovalService:276`）。**收窄它就是收窄审批覆盖面** | `execute` |
| `timeout-seconds` | `AGENT_APPROVAL_TIMEOUT` | `120` | PENDING 未决策即自动转 DENIED；同时是同步通道阻塞上限。**调小会让人工来不及决策**（审批中心页走查实测：人工停顿超过该值单就被超时拒绝） | `120` |
| `max-resume-attempts` | `AGENT_APPROVAL_MAX_RESUME_ATTEMPTS` | `3` | 同一审批轮次（按 `resume_epoch` 划断）的续跑重试上限。改后前端判定同步跟随：该值已由 `/decision` 下发 `maxResumeAttempts`（§20 v22 修复），前端不再硬编码 | `3` |
| `resume-zombie-minutes` | `AGENT_APPROVAL_RESUME_ZOMBIE_MINUTES` | `5` | `RUNNING` 超过该时长打回 `FAILED` 并放行二次续跑。**必须大于续跑流总超时**，否则续跑还在进行就被判僵尸、放行第二条续跑 → 高危工具重复执行 | `5` |

> 灰度期建议只动 `enabled`，其余各项保持默认。动 `resume-zombie-minutes` 前必须
> 先确认续跑流总超时是多少，二者关系反了就是数据正确性事故。

---

## 3. 灰度节奏（三档）

### 第 1 档：单租户试点

- **进入条件**：第 1 节全部通过。
- **做法**：仅试点租户走 `X-Tenant-Id`，确认该租户的高危工具确实会挂起、
  审批中心页（`/approval-center`）能看到并决策。
- **观察**：`agent_approval_requests_created_total{mode="graph"}` 必须**增长**。
  不增长说明高危工具集合为空：集合来源是 `agent.approval.high-risk-tools`
  （默认 `execute`，`application.yml:277`）与工具自身的 `requiresApproval()`
  （`ToolApprovalService:276`），且总开关关闭时恒为空集（`AgentApprovalToolRegistry:45~47`）。
- **退出（进入第 2 档）**：试点租户完成至少一轮完整的「挂起 → 决策 → 续跑 → `EXECUTED`」，
  且第 4 节指标无异常。
- **回滚条件**：出现任何一次「批准后工具未执行」或「同一工具重复执行」。

### 第 2 档：观察窗口

- **进入条件**：第 1 档退出条件达成。
- **做法**：放开到目标租户批次，观察**至少 2 个完整业务高峰**。
  `agent_approval_pending` 由收敛器每 30s 刷新（`ToolApprovalMetrics` 注释），
  观察窗口必须显著长于 30s 才有意义。
- **退出**：窗口内 6 条审批告警均未触发，且无 §4.2 的人工待办残留。
- **回滚条件**：`CompanyRagApprovalResumeFailing`（critical）触发。

### 第 3 档：全量

- **进入条件**：第 2 档窗口干净。
- **注意**：全量后仍需保留第 4 节的人工巡检，审批链路是**人在环**的，
  指标绿不等于有人在看审批单。

---

## 4. 观察窗口看什么

### 4.1 指标健康区间

指标由 `ToolApprovalMetrics` 注册，标签只有 `mode` / `decision` / `outcome`
（**严禁**加 tenantId/userId/threadId/工具名，会造成无界基数并把租户标识外泄到可抓取序列）。

| 指标（Prometheus 名） | 含义 | 健康 | 异常表现 → 处置 |
| --- | --- | --- | --- |
| `agent_approval_requests_created_total{mode}` | 待审批单创建数（按通道） | 随流量平稳增长 | `mode="graph"` 恒 0 → 高危工具集合为空，检查 `high-risk-tools` 配置与工具 `requiresApproval()`；陡增 → 模型在反复重试同一工具，先查执行失败原因（§19 技能脚本路径类问题就表现为审批单增殖） |
| `agent_approval_decisions_total{decision}` | 生效决策数 | `approved`/`rejected` 为主 | `decision="timeout"` 占比 > 0.5（告警 `CompanyRagApprovalTimeoutRateHigh`）→ 审批基本没人看，链路形同虚设，先解决值班而非调参 |
| `agent_approval_pending` | 当前 PENDING 总数，收敛器每 30s 刷新。**存在统计缺口时保留上一次可信值**（§46），故该值必须与下条 `converge_failures` 同屏看 | < 10 | > 10 持续 5m（`CompanyRagApprovalBacklogHigh`）→ 审批积压，120s 后会被自动拒绝。**此刻若下条计数器在涨，则该数字（含 0）不可用于判断有无积压** |
| `agent_approval_converge_failures_total` | 审批收敛轮次失败次数（schema 枚举失败 / 单租户积压统计失败 / schema 在 `sys_tenant` 无对应记录）。§46 新增，是「积压测不到」的唯一有声信号 | **恒 0** | `min(rate(...[10m])) * 60 >= 1` 持续 2m（`CompanyRagApprovalBacklogUnknown`）→ **所有实例**都在持续收敛失败，`agent_approval_pending` 已停在陈旧值；按 DB → `sys_tenant` → Redis 顺序排查，日志关键字 `[APPROVAL]`。**用 `min()` 是刻意的**：只要还有一个实例收敛成功，`max(agent_approval_pending)` 就是它的真值、积压告警仍有效，此时不该另开告警 |
| `agent_approval_wait_duration_seconds_{sum,count}{mode}` | PENDING 落单 → 决策落地均时（**只有带 `mode` 标签的序列**，全局曲线须 `sum()` 聚合） | 均值 < 60s | 均值 > 60（`CompanyRagApprovalWaitTooLong`）→ 等待已被超时截断，等价于「审批没人及时看」 |
| `agent_approval_resume_attempts_{sum,count}` | 续跑尝试次数分布（已按 `resume_epoch` 划断） | 均值 ≈ 1 | 均值 > 2（`CompanyRagApprovalResumeAttemptsHigh`）→ 同一轮真在反复失败，查 checkpoint 与工具执行日志 |
| `agent_approval_resume_outcome_total{outcome}` | 续跑结果 | `success` 为主 | `failed` 10m 内 ≥ 3（critical）→ 用户侧表现为「批了但没执行」，**立即回滚** |
| `agent_approval_toolcall_id_missing_total` | GRAPH 放行缺 `toolCallId`、退化为按工具名匹配的次数（§30 L-7，与 warn 日志同源） | **恒 0**（探针已证明生产路径预期不触发） | 出现任意一次即触发 `CompanyRagApprovalToolCallIdMissing` → 拦截器装配或上游框架行为已变，放行精度降级（同名工具后续调用可能被前一次批准覆盖），立即排查，不得当噪声忽略 |

> ✅ 多实例下 `agent_approval_pending` 的聚合口径**已实测确定**（原 T1 遗留 / P-2，
> 结论与实测数据见计划文档 §34）：**唯一正确聚合是 `max(agent_approval_pending)`**。
>
> - 收敛器（`ToolApprovalConverger`）恒定枚举**全部** `tenant_%` schema，且积压统计刻意放在
>   Redisson 收敛锁**之外**，因此**每个实例上报的都是全局 PENDING 总数**（实测双实例逐次相等，
>   跨租户样本亦覆盖所有租户）。
> - `sum()` → **N 倍虚高**（实测真值 12 → `sum`=24），会把正常水位报成积压、触发误回滚。
> - `avg()` → **会漏报**：新实例从 health `UP` 到首轮收敛（`scheduleWithFixedDelay` 初始延迟 30s）
>   之间上报 `0.0`，实测把真值 12 腰斩成 6。**不要用它配告警**。（该 30s 盲区已由 §37 闭合，
>   但 `avg()` 仍会因新实例稀释真值，结论不变。）
> - 裸序列 `agent_approval_pending` 数值是对的，但 N 实例会产生 N 条同因告警。
>
> ⇒ `CompanyRagApprovalBacklogHigh` 已改为 `max(agent_approval_pending) > 10`
> （单实例下等价于原表达式，行为不变）。看板同样用 `max()`。
> 遗留：整批同时重启的 30s 窗口内 `max()` 也会是 0，该窗口积压告警静默（§34 警告 1）。
> **该遗留已于 2026-11-26 闭合（计划文档 §37）**：`ToolApprovalConverger` 新增
> `@EventListener(ApplicationReadyEvent.class)` 的 `convergeOnceOnReady()`，readiness 转绿即提交
> 一轮收敛。真机实测 readiness `UP` 后 **1.1s** 端点即为真值（修复前 `UP` 后 22s 才见真值）。
> 原文保留以留证据链，现已失效。

### 4.2 放开前必须清掉的人工待办

- ~~`promtool check rules prometheus-rules.yml` 未执行~~ → **已执行并通过**（v28，见 1.4：
  当时 `SUCCESS: 11 rules found`，含审批域 5 条；判别力已用 5 组变异验证。
  L-7 新增 counter 告警后本轮复跑为 `SUCCESS: 12 rules found`，含审批域 6 条；
  §46 新增 `CompanyRagApprovalBacklogUnknown` 后再复跑为 `SUCCESS: 13 rules found`，含审批域 7 条，
  见 1.4 的命令与输出）。
  ~~**但其盲区未闭合**：1.4 红框里的 `scripts/check-alert-metrics.sh` 仍需对着运行中的
  应用补跑一次（本轮应用未启动，脚本返回 exit=2）~~ → **§47 已闭合（2026-11-28）**：
  起真机实例（`bash scripts/walkthrough-run-app.sh`，§45 新鲜度门禁 rc=0）后实跑
  `bash scripts/check-alert-metrics.sh http://localhost:9081/actuator/prometheus`
  → **`EXIT_CODE=0`**，9 个字面引用名（家族名口径 7 个）全部命中；
  `agent_approval_converge_failures_total{application="company-rag"} 0.0` 在零流量下即为
  0 值序列，并由真 Prometheus v2.53.1 抓真端点确认 `min(rate(...) [10m]) * 60` 返回
  **0 值序列而非空向量**。命令、退出码与端点原样文本行见计划 §47.2。
  脚本自身的两条红路径也实跑过（exit=2 端点不可达 / exit=3 指标名写错），见 §47.3。
- ~~该脚本只比对**家族名**，规则里标签选择器写错（`decision="timeout"` → `"approve"`）时
  仍给绿灯，而表达式恒空 ⇒ 告警永不触发~~ → **§48 已闭合（2026-11-28）**：新增第 5 步
  标签选择器对账与 `exit=4`；同时修掉「规则文件读不到时静默绿灯」的既有缺陷并新增 `exit=5`。
  真实规则文件对运行中端点实跑 `EXIT_CODE=0`（`标签选择器：2 个已校验 / 0 个跳过`），
  6 条探针 + 2 次方向相反的变异判别力见计划 §48.2/§48.3。**放开前重跑该脚本时，
  只要不是 exit=0 一律视为未通过**（2/5 是无法判定，3/4 是规则真写错）。
~~**仍存的盲区（建议级）**：脚本只比对家族名，**不校验标签选择器** —— 把
   `decision="timeout"` 写成 `decision="approve"` 时脚本给绿灯（§47.5 实测 exit=0），
   该形态下 `increase()` 恒空、告警永不触发。放开前请按 §47.4 的清单人工核对一遍
   审批域 5 处标签选择器在端点上均有序列。~~
   → **该盲区已由 §48 闭合，上面这段是 §47.5 时点的旧结论，已失效**。
   现存的真实边界更窄，且**由脚本自己计数、不需要人手判断**：第 5 步只对
   **等值匹配**（`label="value"`）做对账；**非等值匹配**（`label=~"re"` /
   `label!="v"` / `label!~"re"`）以及**格式不合规**的选择器一律计入
   `跳过（非等值匹配）` 而不做校验（`scripts/check-alert-metrics.sh:176-181`，
   这两类无法用「该值是否存在」判定，脚本刻意不猜）。当前规则集 2 处选择器都是等值，
   故实跑输出为 `2 个已校验 / 0 个跳过`（计划 §48.2）。
   放开前只需确认重跑输出的 `跳过` 数为 **0**；若将来规则新增正则/否定选择器，
   那部分仍需按 §47.4 清单人工核对。
- ~~多实例下 `agent_approval_pending` 聚合口径未确认（见 4.1）~~
   → **已实测确定（计划 §34，v34）**：唯一正确聚合是 `max(agent_approval_pending)`，
   实测真值 12 时 `sum`=24（虚高，会误触发回滚）、`avg`=6（新实例稀释，会漏报）。
   告警表达式与看板均已按 `max()` 落地，本条已清，**不需要再人工确认**。
- 若环境里存在**放开前遗留的 PENDING 审批单**，必须人工清理或决策掉，理由见 5.2 节。

---

## 5. 回滚步骤

### 5.1 关开关

```bash
AGENT_APPROVAL_ENABLED=false   # 然后重启应用
```

开关生效范围（代码事实）：

- `ToolApprovalService.needsApproval:273` 返回 false → **新请求不再挂起**，工具直接执行。
- `AgentApprovalToolRegistry:46` 返回空集 → 高危工具集合为空。
- `ToolApprovalConverger.start():80` 不启动调度器。
- `CheckpointReclaimJob.start():91` 不启动调度器。

### 5.2 关开关后已挂起的单会怎样（关键，别踩）

**已存在的 PENDING / APPROVED 单不会因为关开关而消失，且不会被自动收敛**：

- 超时收敛器随开关一起停掉 → **残留 PENDING 单成为孤儿**，既不会转 DENIED，
  也不会被清理，审批中心页会一直显示它们。
- 决策与续跑链路**不受开关约束**（`AgentApprovalResumeService` 不读该开关）→
  已挂起的轮次仍可以被 decide 并 resume 续跑。这是有意保留（不丢用户已发起的请求），
  但意味着**回滚不等于停止处理**。

因此回滚必须做完这两步，不能只改环境变量：

1. **处理残留单**：对每个租户 schema，把仍为 `PENDING` 的审批单人工决策掉
   （拒绝并写清原因），或在确认无业务影响后按单清理。
   查：`SELECT id, tenant_id, thread_id, tool_name, status, requested_at
   FROM tool_approval_request WHERE status='PENDING' ORDER BY requested_at;`
   （列名是 `requested_at`，本表**没有** `created_at`/`updated_at`；
   另需 `SET app.tenant_id` 或用 schema 全限定名，否则 FORCE RLS 下查不到也删不掉。）
   走查环境可用 `scripts/walkthrough-resume-flow.sh --clean-only [--apply]` 按
   租户 + 状态 + 年龄 + threadId 四条件精确清理，见计划文档 §28。
2. **确认无进行中的续跑**：`resume_state='RUNNING'` 的单在关开关后不再被僵尸回收，
   会永久停在 `RUNNING`。需人工核对其真实结局后再改状态。

### 5.3 用户侧表现

- 关开关前已挂起、尚未决策的会话：聊天页会一直等待（决策已无人处理，超时收敛已停），
  需提示用户重新发起。
- 关开关后新发起的请求：高危工具不再询问，**直接执行**。
  这是回滚的主要风险面——若回滚原因是「误拦正常工具」，可接受；
  若原因是「重复执行高危工具」，则关开关等于放弃这道门，必须同时用
  高危工具集合配置收窄范围，而不是只关总开关。

### 5.4 checkpoint

`CheckpointReclaimJob` 停启由开关控制（`:91`）。关开关后不再回收挂起轮次的 checkpoint。
本方案未实现「关开关时批量清理 checkpoint」，**残留 checkpoint 需人工评估**：
留着不丢数据但占存储，删掉则那些 threadId 无法再续跑。默认建议保留待观察，
不要为了「干净」直接删。

---

## 6. 已知缺口（不得省略、不得粉饰）

> 📖 **本章阅读约定（2026-11-28 补，务必先读）**
>
> **本章是逐轮追加的流水账，不是「当前状态」清单。** 每条描述的是**该轮时点**的发现，
> 编号按**追加顺序**分配，不按逻辑顺序、也不代表现状。
>
> **三条约定**：
> 1. **编号 = 追加顺序**，不是优先级、不是章节顺序。故会出现 `…28、29、30、22` 这类
>    看似乱序的编号（`22` 是后来追加的，未插回原位）——**这是设计如此，不是笔误**。
> 2. **某条已被后续轮次闭合时，原文用 `~~删除线~~` 保留，并在同一条内补「→ 已由 §NN 闭合」。**
>    因此**看到删除线不要跳过**：它是历史时点记录，其后的「→」才是现状。
> 3. **读到的任何结论，先确认它所属的轮次**（看条内的 §NN 编号与日期）。
>    若某条写着「盲区/缺口/未确认」但后面紧跟 `→` 或删除线，**以 `→` 后为准**。
>
> **跨节引用一律用「第 N 条」形式（runbook 内 11 处、计划文档 32 处，共 43 处），
> 且全部指向编号而非行号** —— 故追加新条目、插入声明都不会使引用失效。
> 这也是本章**不重排编号**的原因：重排会同时打破 43 处引用，风险远大于收益。

以下条目在放开决策时必须被知晓，其中多数**不是**本方案的代码缺陷，而是验证覆盖或流程约束缺口：

1. **§7 三十三类不得表述为「全部通过」**。计划文档 §13/:299 的纪律仍然有效。
2. **依赖 `-Pintegration-test` 的条目默认门禁不执行**（T9 决策 B：归灰度前门禁）。
   ~~仓库无 CI~~ → **措辞订正（2026-11-26 实测）**：本仓库**存在** Gitee Go 流水线
   `.gitee/workflows/ci.yml`（push 到 `main` 前缀 + `v` 前缀 tag 触发），但其构建命令是
   `mvn clean package -B -DexcludedGroups=integration-test ...`，**显式排除集成测试**。
   ~~⇒ 「灰度前必跑」目前仍是流程约束而非技术约束~~ → ~~**P-3 已落地（2026-11-26，见 6.3）**：
   `.gitee/workflows/ci.yml` 新增 `approval-gate-it` stage 实跑 1.2 的白名单命令~~
   → **🔴 该「已落地」表述已被推翻（2026-11-28 登录平台核实，见 6.3 第 19 条与计划文档 §53）**：
   stage 定义**写了但从未被平台执行**——Gitee Go 实际加载的是
   `.workflow/流水线 -202607241741.yml`（只有 Maven 构建 + Docker 镜像构建两个 stage），
   `.gitee/workflows/ci.yml` 根本没被加载，`scripts/ci-approval-gate-it.sh` 一次都没被调用。
   **⇒ 「灰度前必跑」至今仍只是流程约束，不是技术约束。**
   另：历史上 github 远端常不可达、失败即放弃不重试，故也不能假设 origin 侧有兜底。
3. **`-Pintegration-test` 是标签级放开**：任何人新增未打 `integration-test` 标签的 `*IT`，
   会进默认 `mvn test` 并尝试起容器而断构建。该约束**已由 `scripts/check-it-tags.sh` 机器校验**
   并接入 `scripts/verify.sh`（P-4 关闭），不再只靠 `pom.xml` 注释与人工遵守。
4. ~~`SiliconFlowRerankClientIntegrationTest` 是坏测试，会让整模块放开恒定失败~~
   → **P-5 已关闭**（见 1.3）：改为不起容器 + 凭证守卫跳过。
   ~~但**四模块联合放开未据此重跑**~~ → **已重跑并通过**（2026-11-26，见 1.3：
   四模块联合 + `-am`，1309 例 / Failures 0 / Errors 0 / Skipped 11，BUILD SUCCESS，
   `*IT` 38 例全绿）。1.2 的 `-Dtest` 白名单版仍保留，但保留理由已改为「范围更小、更快」，
   不再是「联合放开未验证」。
5. ~~**审批中心页走查未覆盖**~~ → **L-6 已闭合**（2026-11-26 真机，Chrome 同源实测）：
   `doc` Tab（`#19` / `document_id=68` / `node=approvalGate`）非空渲染、`showDocDetail`
   弹窗（标题「文档详情 #68」+ `PENDING_APPROVAL` + 内容预览）、`flow` Tab（`#20` /
   `instance_id=22` / `approver_role=finance_manager`）非空渲染，以及「同一轮多 tool_call」
   的**多行整批决策**（单轮 2 个 `execute`：`requestIds=[130,131]`，分组表显示「工具数 2」，
   一次提交整批后两单同步 `APPROVED`）均已实测通过。详见计划文档 §33。
6. **§7-13 口径限定**：高危工具集合若为空（`high-risk-tools` 配成空且无工具自报
   `requiresApproval()`），审批链路不会被触发。第 3 节第 1 档的
   「`mode="graph"` 计数必须增长」就是为抓这个。
7. **只读诊断命令（`ls`/`cat`/`dir`）仍按 cwd 基准**（§19 🟡 2），模型对它们用
   「项目根相对」写法会失败并可能重试，表现为审批单增殖。
8. **`toolStatusText` 的 APPROVED 分支在审批中心页不可达**（§20 🟡 1，`/pending` 服务端
   强制 `status=PENDING`），该文案未经真机验证。
9. **前端权限判定依赖可篡改的 `localStorage.role`**（§20 建议 2）。服务端有
   `@PreAuthorize` 兜底，属体验层问题，但审计时不要把它当访问控制。

### 6.1 真机走查新增登记（2026-11-26，详见计划文档 §33）

以下 4 条均为本轮真机走查撞出的**真实缺陷**，登记时代码均未改；第 10 条已在 v36 修复，
第 11 条在 v38（§38）、第 12 条在 v39（§39）、第 13 条在 v40（§40）修复，各条状态见该条本身：

> 本节条目为**登记时点**记录，编号延续第 6 章追加序（10-13）。阅读约定见第 6 章章首。

10. ✅ **`agent.approval.wait.duration` 带 `mode` 标签的 Timer 注册失败** → **已修复（v36）**。
    原缺陷机制：`ToolApprovalMetrics` 构造期先以**无 `mode` 标签**注册同名 `waitTotal`，
    随后 `waitTimer(...)` 再注册 `[application, mode]` 标签集，与 Prometheus
    「同名 meter 标签集必须一致」冲突而被整体丢弃 —— `waitSync` / `waitGraph` / `waitUnknown`
    **三个带标签 Timer 全部无效**（WARN 只刷 1 条是 Micrometer 按名去重，不代表只有一个失败），
    真实端点只剩 `agent_approval_wait_duration_seconds_count{application="company-rag"} 8`。
    **修复方式（最小改动）**：删除无标签 `waitTotal`，家族只保留三个带 `mode` 标签的序列；
    全局均值改由规则侧 `sum(rate(_sum)) / sum(rate(_count))` 聚合，语义等价。
    `CompanyRagApprovalWaitTooLong` 已同步加上显式 `sum()` —— 家族只剩带标签序列后，
    裸名表达式会按 `mode` 分裂成多条求值序列，告警语义会从「全局均值」悄悄变成
    「每通道各自判断」，故该 `sum()` 是修复的必要组成而非可选优化。
    **自检盲区已闭合**：新增 `ToolApprovalMetricsPrometheusTest`，改用真实
    `PrometheusMeterRegistry` 并对 `scrape()` 文本断言三个 `mode` 序列存在、
    且家族内不存在无 `mode` 标签的同名序列。判别力实测：把无标签 Timer 加回构造期后
    该测试 3 条全部转红（并复现同一条 WARN），恢复修复后转绿。
    注：`scripts/check-alert-metrics.sh` 校验的是家族名与**规则里字面写出的**标签选择器
    （§48 起），抓不到本类缺陷 —— 它看的是规则端引用，而这里的毛病是**同一个家族多了一组
    无标签序列**，规则引用本身完全合法；防线仍由上述单测承担，不要指望该脚本。
11. ✅ **`POST /api/workflow/{graphId}/start` 返回 500，但业务副作用已经发生** → **已修复（v38，详见计划文档 §38）**。
    `WorkflowResult` 没有 Jackson 可序列化属性 → `HttpMediaTypeNotAcceptableException:
    No acceptable representation`。实测 HTTP 500 的同时，DB 已生成 `flow` 审批单 `#20`
    （`instance_id=22`），checkpoint 也写了 3 条。**调用方看到失败、实际已建流程**，
    重试会产生重复实例，属对外契约与幂等风险。
    **闭合说明（v38）**：`WorkflowResult` 用 `@JsonProperty`/`@JsonGetter` 显式声明 HTTP 属性，
    `start` 改为返回 `R<WorkflowResult>`（铁律 R4）；并新增可选请求头 `X-Idempotency-Key` ——
    键命中直接回放现状不重跑图，并发靠 `workflow_instance` 上的**部分唯一索引**兜竞态
    （`DuplicateKeyException` 回查回放）。验证：standalone MockMvc 红基线复现 406/
    `No acceptable representation`，修复后 6 例全绿，两次变异判别力转红（详见 §38）。
    **上线前置：DBA 以 superuser 执行 `sql/migrations/V9__workflow_instance_idempotency_key.sql`**，
    否则带幂等键的调用会报列不存在（不带该头的调用不受影响）。
12. ✅ **checkpoint 索引被建了两套，且每次进程重启刷一条 `already exists` 异常 —— 已修复**
    （详见计划文档 §39）。
    框架 `PostgresSaver` 的索引 DDL 未用 `IF NOT EXISTS`（日志可见
    `CREATE INDEX idx_lg4jcheckpoint_thread_id ON GraphCheckpoint(thread_id);`）。实测
    `tenant_default` 下 `graphcheckpoint` / `graphthread` 同时存在**两套索引**：项目自有
    `WorkflowDdl`（`:125-127`，带 schema 前缀 + `IF NOT EXISTS`）建的
    `idx_tenant_default_lg4jcheckpoint_thread_id` 等，与框架 DDL 建的无前缀名
    `idx_lg4jcheckpoint_thread_id` 等，**功能重复、写放大**。`TenantAwarePostgresSaver`
    的 `ensuredTenants` 只在**单进程内**按租户去重，故每次重启首建都会重跑框架 DDL，
    撞上上一轮自己留下的无前缀索引 → 本轮日志 5 次
    `PSQLException: ERROR: relation "idx_lg4jcheckpoint_thread_id" already exists`。
    读写不受影响（checkpoint 正常落库），但**冗余索引需清理**，否则误导排障且拖慢写入。
    **修复**：两处 saver（`TenantAwarePostgresSaver` / `AgentTenantPostgresSaver`）改为覆写
    框架 `initTable`，只执行项目 `WorkflowDdl.buildCheckpoint(schema)`（前缀名 + `IF NOT EXISTS`），
    框架那份 DDL 从此不再被执行；两条建表通道互为幂等重放。冗余无前缀索引已按 §39 记录的
    `pg_stat_user_indexes` 前置检查后在 `tenant_default` DROP，全库无前缀索引数复查为 0。
    **无需 DBA 执行迁移**：结构不变，只停止创建冗余索引 + 一次性 DROP。
    > ⚠️ **§49 补充（2026-11-28）**：本条的修复顺带让 `TenantAwarePostgresSaverTest`
    > 那条「无租户上下文构造即 fail-fast」的断言**失去触发点**（构造期不再碰 DB），
    > 直到 §48 推送时才被 `pre-push` 门禁翻出来，红了一条并连带阻断 15 个提交的推送。
    > **R1 红线本身没有失效**，只是从「构造期」挪到了「首次 DB IO」：
    > `getConnection()` 与 `initTable(false, true)` 两条路径仍各自 fail-fast。
    > 测试已按 §49 重写为 3 例并做 3 次变异判别力，主代码零改动。详见计划文档 §49。
    > 🔴→✅ **同类风险已闭合（§50，2026-11-28）**：agent 侧 `AgentTenantPostgresSaver` 有逐字相同的
    > `initTable` 短路 + `requireValidSchema`，此前**没有任何** fail-fast 单测，出同类问题不会有任何信号。
    > 现已新增 `AgentTenantPostgresSaverTest` 3 例（构造不碰 DB / `getConnection` 红线 /
    > `initTable(false,true)` 拼 DDL 前校验），并做同样 3 次变异判别力，主代码零改动。
    > 详见计划文档 §50。
13. ✅ **`/chat` 页面路由被安全白名单漏掉，直接访问返回 401 —— 已修复**（详见计划文档 §40）。
    `PageController` 声明了 `/chat` 路由（`@GetMapping({"/", "/index", "/chat"})`），但
    `SecurityConfig` 页面白名单只有 `/`、`/index`，`/chat` 落入 `anyRequest().authenticated()`
    → 用户直接访问 `/chat` 得 401。**修复**：`SecurityConfig` 补
    `new AntPathRequestMatcher("/chat")).permitAll()`，与相邻页面路由同一写法。
    **新增 `SecurityConfigPageWhitelistTest`**（standalone MockMvc + 真实 `SecurityFilterChain`，
    挂载真实 `PageController`）：除 `/chat` 直断言外，还有一条**反射守卫**遍历
    `PageController` 上全部 `@GetMapping` 路径，逐条要求匿名可访问 —— 将来新增页面路由忘记
    加白名单会直接转红。两次变异判别力（删 `/chat` 行 / 删无关的 `/eval` 行）均实测转红，
    失败断言原文见 §40。
    13b. ✅ **真机实测已闭合（2026-11-27，详见计划文档 §41）**。§40 遗留的口径限定
    （standalone MockMvc 未启动 Spring Boot 上下文，真机 `GET /chat` 返回 200 与页面渲染
    **未经实测**）本轮已用真实进程实测收掉：起 boot jar（PID 14052，`Started ... in 27.649 seconds`）
    后 `GET /chat` → **`HTTP/1.1 200`**、`Content-Type: text/html;charset=UTF-8`、98208 字节完整
    页面框架（`<div id="app">` + `.mount('#app')` 齐全），且与 `/`、`/index` 的响应**md5 完全相同**
    （`b07ee2c285305b10299a2978d3518963`）；`GET /api/session/sp-1` 仍 **401**
    `{"code":401,"message":"未认证或 Token 无效"}`，证明未顺带放开 `/api/**`；
    `/chat-x`、`/nope`、`/chat/` 均 **401**，证明放行是精确路径而非前缀外溢。
    **真机结论与 §40 测试结论一致，无不一致**。实测命令与响应原文见 §41 第 3 节。
    13c. ✅ **`/*.html` 静态通配已收敛为显式条目，反射守卫对 `.html` 路由恢复判别力（2026-11-28，详见计划文档 §51）**。
    原缺陷：`SecurityConfig` 的 `AntPathRequestMatcher("/*.html")).permitAll()` 匿名放行**任意根级单段
    `.html`** 路径，`PageController` 的 `/audit-log.html` 的放行完全来自该通配而非显式条目；
    将来新增 `@GetMapping("/xxx.html")` 页面路由即使漏配白名单也照样匿名可达，
    反射守卫（断言「非 401/403」）永远不会转红。**本轮闭合（两个方向一起做，单做其一不成立）**：
    ① `SecurityConfig` 删除 `/*.html` 通配，`/audit-log.html` 改为与相邻页面条目同写法的**显式
    permitAll**；② `SecurityConfigPageWhitelistTest` 新增反向守卫
    `undeclaredRootHtmlPathRequiresAuthentication`（请求未声明的 `/__not-a-route__.html` 断言 **401**；
    通配存在时它返回 404=放行但无 handler，必红），原反射守卫保留不动。
    **现状口径**：匿名可达页面集合现为**可枚举的显式清单**（`/`、`/index`、`/chat`、`/login`、
    `/documents`、`/admin`、`/eval`、`/approval-center`、`/mcp-status`、`/workflow-definitions`、
    `/audit-log.html`），审计时不再存在「第二条放行通道」；守卫从此对 `.html` 路由**也有牙**
    （变异 MUT-B 删显式条目、MUT-C 新增无白名单的 `/probe.html` 均实测转红）。
    **真机实测**：11 条显式页面全 200（含 `/audit-log.html` 无回归）；`/index.html`、`/login.html`、
    `/admin.html`、`/approval-center.html`、`/__not-a-route__.html` 由改动前的 404 全部变为 **401**
    （本轮的实质变更）；`/api/session/sp-1`、`/chat-x`、`/nope` 仍 401，未外溢。
    **流程约束**：将来新增 `.html` 页面路由**必须**同步在 `SecurityConfig` 补白名单，否则匿名 401
    （CI 反射守卫会转红，但线上用户先撞到 401）—— 这正是显式白名单模型要的效果。
    13a. 🟡 **`GET /api/session/{sessionId}` 对含 `/`、`;`、`%` 的 sessionId 直接 400 —— 登记不修**。
    Tomcat 拒绝路径段中的编码 `/` 与矩阵分号。写路径无损：特殊字符 sessionId
    （中文 / 空格 / `&` `?` `#` `"` `'` `<` `>` `|`）能正常落库并原样取回。
    会话历史读取与删除走的是同一路径段，**这类 sessionId 会读不出也删不掉**。
    **登记不修的理由**：前端 sessionId 由服务端 UUID 生成，正常链路不触发；要修得动
    Tomcat `relaxedPathChars` / `allowUrlSemicolonInPathSegment` 一类**全局容器配置**，
    会影响所有路径段的解析规则（含 `/api/**` 全量接口），风险面明显大于收益。
    服务端**不新增 `@Pattern` 校验**（裁决既定）：只是把 400 换个错误码，读不出的问题依旧。
    风险面仅限外部导入或客户端自定义 sessionId，属可接受的已知边界。
    配套清理：`rag_session` 中该探针残留（`tenant_default` id=140，sessionId 含
    `/ % " ' ; -- <> |`）已删除，删除后全库 8 个租户 schema 的非法字符 sessionId
    记录数复查为 **0**（留痕见 §40）。

### 6.2 P-2 双实例实测新增登记（2026-11-26，详见计划文档 §34）

14. ✅ **P-2 已闭合**：多实例聚合口径实测钉死为 **`max(agent_approval_pending)`**。
    `sum()` = N 倍虚高（实测真值 12 → 24），`avg()` = 漏报（实测被腰斩为 6），
    裸序列数值正确但产生 N 条同因告警。`CompanyRagApprovalBacklogHigh` 已改为 `max()`，
    `promtool check rules` = `SUCCESS: 12 rules found`。4.1 红框已改写。
15. ✅ **「启动 30s 盲区」已闭合**（2026-11-26，详见计划文档 §37）：原缺陷是 Gauge 在构造期注册、
    初值 0.0，而收敛器 `scheduleWithFixedDelay(..., 30, 30, SECONDS)` 首轮延迟 30s。实测新实例 health
    `UP`（约 21s）时上报 `0.0`，而 DB 真值 12。**整批同时滚动重启时 `max()` 同样为 0**，
    该窗口内积压告警完全静默。
    **修法**：新增 `ToolApprovalConverger#convergeOnceOnReady()`，挂 `@EventListener(ApplicationReadyEvent.class)`，
    把一轮 `converge()` 提交给同一个单线程调度器（异步、与周期任务串行）。选 Ready 事件而非
    `initialDelay=0`：建表迁移 `migrateToolApprovalTable` 是 `ApplicationRunner`，`@PostConstruct` 期
    全新库上表可能还不存在，会把积压误置 0；Ready 在全部 Runner 之后发布。
    **实测**：修复前 readiness `UP` 后 22s 才见真值；修复后 `UP` 后 **1.1s** 端点即为真值 24.0（DB 真值 24）。
    盲区从 ~30s 收敛到 ~1s，且不再依赖首轮延迟。
16. ✅ **已结清（2026-11-28 核对）：`push-github-retry.sh` 在本仓库已不存在**，风险随之消失。
    **原风险描述（历史依据，保留不回改）**：🟡 该脚本内含 `git push --force`，对 `main` 等 3 个分支
    每 10 分钟重试 ×6，与本仓库「禁止 force push」纪律直接冲突，且 `main` 是共享分支，
    force 会覆盖他人提交；当时登记为待清理风险（要么删除脚本，要么去掉 `--force` 改为普通推送）。
    **结清判据（实测）**：`git ls-files | grep -i push-github` 输出为空、`grep` 退出码 **1**（不在 git 索引）；
    仓库根 `ls push-github-retry.sh` → `No such file or directory`（**rc=2**）。
    ⇒ 脚本既不在版本库、也不在工作区，**无需再做删除动作**。若将来有人重新引入同名脚本，
    本条风险即刻复现，须按上述「去掉 `--force`」处置。
17. 🟡 **造 PENDING 数据时的时区坑（排障经验，非缺陷）**：容器 PG `SHOW timezone` = `Etc/UTC`，
    而超时判定用应用侧 `LocalDateTime.now()`（+8）。用 `now()` 直插 `requested_at` 会被判成
    「早于当前 8 小时」，30s 内即被收敛器全部置 `DENIED`，看起来像「指标不上报」。
    正确写法 `requested_at = now() + interval '8 hours'`，且需留出 > 120s 存活余量。

### 6.3 P-3 集成测试 CI 门禁落地（2026-11-26）

> ⚠️ **本节是本章时态歧义最重的一节，务必按顺序读完全节再下结论。**
>
> 第 18 条标题为「✅ P-3 已落地」，但**紧随其后的第 19 条就推翻了它的前提**
> （平台加载的是另一个 YAML，该 stage 从未执行）。**第 18 条的「已落地」指
> 「stage 定义已写进文件」，不是「已在 CI 上生效」** —— 后者直到 §53~§55 才查清，
> 结论是「托管 runner 无法执行，刻意保留为已知红」。
>
> **因此：读本节任何一条，都必须连带读第 19 条（推翻「已执行」），并以 §1.2 与计划 §62
> 为最终状态**——§1.2 是「回执产出 + 四态判据」的现行口径，计划 §62 是证据模式的裁决依据
> （§55 的常驻红裁决已被其取代，§55 原文作为历史时点记录保留、不回改）。
> 本节其余条目（20~30）记录的是「脚本判定逻辑逐轮加固」的过程，**它们都是真的、都已闭合**，
> 但**都不改变「CI 上该 stage 无法执行」这个前提**。编号 22 排在第 30 条之后，也是追加顺序所致
> （见第 6 章章首约定）。

18. ✅ **P-3 已落地**：`.gitee/workflows/ci.yml` 新增 `approval-gate-it` stage（位于
    `build-and-test` 与 `docker-build` 之间），逻辑落在 `scripts/ci-approval-gate-it.sh`。
    **本地实测**（`JAVA_HOME=jdk-17` + `MAVEN_OPTS=-Dmaven.repo.local=D:/programFile/ai-repository`，
    `real 2m22.563s`，`BUILD SUCCESS`）：7 个 IT 类 / 38 例全绿 ——
    document 8、agent 6 + 10、rag 2、workflow 4 + 4、web 4，`Failures/Errors/Skipped` 均为 0。
    用例数与 1.3 记录的 38 例一致，同样**不要拿用例总数当固定基线**。

19. 🔴 **落地前提未经证实：Gitee Go runner 是否提供 docker daemon**
    （2026-11-28 首次 push 后已核实，**结论是「该 stage 从未执行」，Docker 问题仍未证实**，见计划文档 §53）。
    Testcontainers 起真 PG 必须有 docker。**已按「宁可红、不可假绿」实现**：脚本先探
    `command -v docker` 再探 `docker info`，任一失败立即 `exit 1` 并打印迁移自建 runner 的提示，
    绝不 warn 后跳过。
    **实测结局（登录平台取证，接口 `code:0`）**：`5146d1d` 推送后流水线 #273 确实被 Webhook 触发、
    跑 6m29s 后 `FAILED`，但**平台加载的是 `.workflow/流水线 -202607241741.yml`（只有
    `Maven 构建与测试` + `Docker 镜像构建` 两个 stage），`.gitee/workflows/ci.yml` 根本没被加载**，
    `approval-gate-it` 不在平台 stage 清单里，`scripts/ci-approval-gate-it.sh` 一次都没被调用。
    那次红是 `ExecuteToolTest` 里 4 例 Windows-only 单测在 Linux runner 上找不到 `cmd.exe` 导致的，
    **与本门禁无关**。⇒ 因此「runner 有无 docker daemon」**既未证实也未证伪**，本条 🔴 保持开放；
    已确立的新事实只有「托管 runner 是 Linux」。
    ⚠️ 三个修复候选（加进现有流水线 / 新建流水线并停用旧的 / 迁自建 runner）
    **待仓库所有者裁决**，且**不得为了凑绿灯去掉 Docker 探测**。

20. ✅ **该门禁零密钥依赖（实测反证）**：本地实跑时**未注入** `DASHSCOPE_API_KEY` /
    `SILICONFLOW_API_KEY` / `POSTGRES_PASSWORD` / `REDIS_PASSWORD` 中任何一个，38 例仍全绿
    —— 真库由 Testcontainers 自带容器提供。故 CI 侧**刻意不配任何密钥**。
    ⚠️ **风险提示**：`.env` 被 `.gitignore:24` 忽略、未被 git 跟踪，**runner 上根本不存在该文件**；
    若为「让 CI 能读到配置」而把 `.env` 提交进仓库，等于把 `DASHSCOPE_API_KEY`、
    `SILICONFLOW_API_KEY`、`POSTGRES_SUPERUSER_PASSWORD`、`JWT_SECRET` 永久写入远端历史，
    属不可逆泄露。将来若某条 IT 确实需要密钥，只能走 Gitee Go 流水线的密钥/环境变量配置。

21. ✅ ~~**假绿风险已由 `scripts/ci-assert-it-ran.sh` 封堵，但白名单需人工同步**~~
    → **§42 已闭合（2026-11-27）**：白名单不再存在，门禁成员由 `scripts/gate-it-manifest.sh`
    从 git 索引派生（详见计划文档 §42）。
    门禁命令带 `-Dsurefire.failIfNoSpecifiedTests=false`（`-am` 带进的模块无匹配类，不加会断构建），
    它同时让「一个测试都没匹配到」变成 `BUILD SUCCESS`。故 maven 退出码之后独立核 surefire 报告：
    期望类必须有报告、`Tests run > 0`、`Failures/Errors` 为 0。
    **判定路径均已实测**：绿→0；类无报告→1；有报告但 `Tests run=0`→1；`Failures/Errors≠0`→1；
    报告根不存在→2；根下无报告→2；无参数→2。且用 `MVN=true`（伪造 maven 成功）验证过断言
    确实能把假绿拦成 `exit 1`。
    ~~**残留缺口**：新增审批域 IT 时，`ci-approval-gate-it.sh` 的 `-Dtest` 与断言白名单
    **两处都要手工加**，漏加则该 IT 不受门禁保护且不会报错~~ → **§42 已消除**：`-Dtest`、`-pl`、
    断言入参三者由同一集合派生，构造上不可能漂移；新增 `*IT` 只要进了 git 索引就自动同时
    受跑与受断言，未进索引则 `gate-it-manifest.sh` 直接 `exit 1`。已实测该不变量（建一个未
    `git add` 的 `Gate42ProbeIT` → `PROBE_RC=1`）。

23. ✅ **§42（2026-11-27）：门禁成员改为单一数据源派生，并封堵陈旧报告假绿**。
    原脚本里 `-Dtest`（glob）、`-pl`、断言白名单是**三份靠人同步的清单**，§39 真实踩到
    `WorkflowInfraIntegrationIT` 不在任何清单、缺列（42703）仍可能一路绿。现统一由
    `scripts/gate-it-manifest.sh` 派生：

    - **唯一数据源** = `git ls-files -- '*/src/test/java/*IT.java'` − 显式豁免清单。
      索引里一个 `*IT` 都没有、或豁免后 RUN 集为空 → `exit 2`（扫描失效，不得当成通过）。
    - **未跟踪交叉核对**：磁盘有但索引没有的 `*IT` → 违例 `exit 1`，防「新 IT 只活在本地」。
    - **豁免需带证据**：每条必须附具体理由 + 文件存在 + 类级 `@EnabledIfSystemProperty` 守卫
      （复用 `check-it-tags.sh` 的类级注解 awk 实现，方法级不计）。当前豁免 3 条：
      `AuditLogTenantIsolationIT`（tenant）、`KeywordRetrievalWiringIT`、
      `MultiRetrieveIntegrationIT`（bootstrap）—— 均依赖外部 5433 真库 / `-Dit.pg=true` /
      外网 embedding key，与门禁「零密钥 + Testcontainers 自带容器」的前提冲突。
    - **无环境变量旁路**：加豁免只能改脚本源码，`git diff` 即评审记录。
    - 门禁成员 7 → **9**（新增 `WorkflowInfraIntegrationIT`、`CheckpointIndexIdempotencyIT`）；
      `-pl` 派生结果与原先手写的 5 个模块完全一致。
    - **陈旧报告防假绿**：门禁命令不带 clean，上一轮的 `target/surefire-reports/*` 会冒充
      本轮结果。现跑前按门禁类精确删除其 `.txt/.xml`（实测清理 9 份后仍 `GATE_RC=1`，
      且非门禁类的 `WorkflowDefinitionControllerTest` 报告未被误删）。

    判别力验证（证明测试不是空转）：把未跟踪核对的 `comm -13` 改成 `comm -23`
    → 本该红的探针场景变 `MUT1_RC=0`；把清理的 find 路径改成 `surefire-reportsX` → 陈旧报告
    把门禁骗成 `MUT2_RC=0`「门禁通过」。两者还原后均恢复为红。
    ~~**均未真跑 Testcontainers**，故「9 类联合绿」仍待首次 CI 触发确认（计划文档 §42 警告 1）~~
    → **§52 已闭合（2026-11-28），见第 30 条**：本机真跑联合门禁三轮，9 类全部真实执行且
    零失败，`GATE_RC=0`。

24. ✅ **§43（2026-11-27）：断言口径收紧 —— 封堵报告名冒充与简单类名重名**。
    §42 解决了「清单漏登记」，但断言侧还有两个同构的静默绿入口，本轮关闭：

    - **报告名后缀冒充**：旧判定 `case "$(basename "$r")" in *"$cls".txt)`，期望 `FooIT` 时
      `AgentFooIT` 的报告以 `FooIT.txt` 结尾即算命中。实测只放
      `AgentToolApprovalConcurrencyIT.txt`、期望 `ToolApprovalConcurrencyIT` → 旧版 `RC=0`。
      现改为「去 `.txt` 后取最后一段 = 期望简单类名」，同一场景 `RC=1`。兼容 surefire 的
      FQCN 报告名（本机 150 份报告全为 `com.x.YIT.txt`）与无包名两种形态。
    - **简单类名重名**：`-Dtest` 与断言都只带简单类名，两模块同名 `*IT` 时会跑两份、断言只认
      第一份命中。实测「agent 绿 + workflow `Failures: 5`」→ `RC=0`（失败被绿报告盖住）。
      现由 `gate-it-manifest.sh` 在派生清单时做 `uniq -d` 唯一性校验，重复即打印冲突文件并
      `exit 1`；克隆内造同名 IT 实测 `RC=1`，报「简单类名重复 —— 门禁清单不可信，宁可红」。

    判别力验证：10 条判定用例（A1–A10）全绿；三次变异分别只打红对应用例
    （退回后缀匹配 → 仅冒充用例红；停用 `Tests run=0` → 仅零用例红；停用唯一性校验 →
    `-Dtest` 出现重复类名且 `RC=0`）。**均未真跑 Testcontainers**，用例造数全在仓库外。

    ~~残留（计划文档 §43 警告 1）：`run-it.sh:99` / `:125` 与 `check-it-tags.sh:41` 仍是手写
    `-Dtest` / 白名单口径，新增外部依赖 IT 时不会自动跟上，下一轮改为从 manifest 取值。~~
    → **§44 已闭合（2026-11-28），见第 25 条。**

25. ✅ **§44（2026-11-28）：外部真库口径收进同一数据源 —— 闭合 §43 警告 1**。
    §42/§43 只覆盖了 CI 那半条链路，依赖 5433 真库 / `-Dit.pg=true` 的那半条一直靠手抄。
    实测手抄点**五处**（任务书只列了三处，`check-it-tags.sh` 的同一份白名单其实硬编码了三次）：
    `run-it.sh:99` / `:125` 两条 `-Dtest`、`check-it-tags.sh:41`（路径→守卫 ERE）、
    `:49`（路径→注解名）、`:117`（腐烂检查里第三次写死同一路径）。

    - **manifest 新增按组出口**：`--external <组>`，组成员 = 该组模块的豁免条目 + 显式登记的
      「非 `*IT` 附加类」。组由**所在模块**推导（tenant / bootstrap），因此新增豁免类自动落组。
      为什么必须分组：run-it 两条 mvn 的 `-pl` 与前提不同（bootstrap 那条还带 `-DargLine` /
      `-DREDIS_PASSWORD` / `-DJWT_SECRET`），扁平清单会逼其中一条命令带上不属于它的环境变量。
    - **`RlsIsolationTest` 坑**：它叫 `*Test`，`git ls-files -- '*/src/test/java/*IT.java'`
      永远抓不到。裁决是在 manifest 加**附加类登记位**而不是把类名硬编码回 run-it ——
      登记后可复用同一套机器校验（文件存在 / 在 git 索引 / 不得冒充 `*IT` / 类级确有
      `@EnabledIfSystemProperty`）。配套把 `class_level_annotation` 写死的 `*IT` 类名边界参数化，
      否则会扫到文件末尾把**方法级**注解当数、误判「有守卫」。
    - **两份白名单刻意不合并**：manifest 豁免（3 条，语义「不进 CI 门禁」）与
      `check-it-tags.sh` 白名单（1 条，语义「无 `@Tag` 但有跳过守卫」）是**交叉而非包含** ——
      `KeywordRetrievalWiringIT` / `MultiRetrieveIntegrationIT` 都带 `@IntegrationTest`，
      本就不需要标签白名单。若从豁免派生白名单，任何新豁免类自动免掉标签纪律，
      `check-it-tags.sh` 判别力归零。本轮只做该脚本**内部三合一**（一张 `allowlist_entries` 表）。
    - **失败语义（关键）**：豁免落在未登记组的模块 → `exit 1`；组名写错或组被清空 → `exit 2`
      **且不返回空串**；`run-it.sh` 取值失败（含 git 不可用）直接失败退出且**不调 maven**，
      **零硬编码兜底**。放在 docker 探测之前 —— 清单不可信时无论环境如何都不该继续。

    实测：`--external tenant` → `AuditLogTenantIsolationIT,RlsIsolationTest`；
    `--external bootstrap` → `KeywordRetrievalWiringIT,MultiRetrieveIntegrationIT`（与改动前
    手抄值逐字一致，口径未漂移）；`--external nope` → `RC=2`。用 stub 顶掉 docker/mvn 验证
    两条命令的 `-pl` 与 `-Dtest` 均正确，**未真跑任何 Testcontainers**。
    判别力：六条用例基线全绿，五处变异各自只打红一条（组推导 / run-it 兜底 / 白名单派生+腐烂
    检查停用 / 附加类登记位腐烂 / 豁免落到无组模块）。详见计划文档 §44。

    🔴 **同轮事故登记**：验证收尾时**误执行** `scripts/ci-approval-gate-it.sh`（会真起 maven +
    Testcontainers，属本轮禁止项），已定位进程树并强制终止。副作用是该脚本按 §42 设计跑前
    删除了 9 个门禁类的陈旧 surefire 报告（构建产物，可再生；源码与 git 状态无损）。

26. ✅ **§46（2026-11-28）：DB 抖动时积压 Gauge 退回 0 的语义已裁决并修复 —— 闭合 §37 警告 2**。
    原缺陷有**两条**路径（§37 只登记了第一条）：① `information_schema` 枚举失败时直接 `return`，
    Gauge 停在构造期初值 `0.0`；② **更危险且此前未登记** —— 枚举成功但单租户统计失败时，
    末尾**无条件** `setPendingBacklog(局部总数)`，全部租户失败即**精确写 0**，把上一次真值主动覆盖掉。
    由于 `CompanyRagApprovalBacklogHigh` 是 `max(agent_approval_pending) > 10` + `for: 5m`，
    写 0 不只是不告警，还会**打断已累计的 `for: 5m`**，真实积压（120s 后被批量自动 DENIED）期间完全静默。
    **修法**：只有全部 schema 统计成功才发布积压值，否则保留上一次可信值并记一次
    `agent_approval_converge_failures_total`；「收敛动作失败」与「统计失败」分开兜底（Redis 抖动
    不再连带把积压清零，未收敛的超时单仍是 PENDING，统计值只偏高不偏低）；新增告警
    `CompanyRagApprovalBacklogUnknown`（`min(rate(...[10m])) * 60 >= 1`，`for: 2m`）。
    **运维补偿检查**：该计数器与 `agent_approval_pending` 必须同屏；一旦计数器在涨，
    积压面板上的数字（含 0）一律不可信，直接查 DB / `sys_tenant` / Redis。
    **未采纳 NaN**（候选语义 (b)）：Java 侧 `PrometheusMeterRegistry` 对 NaN Gauge 的序列化未实测。
    详见计划文档 §46。
    这**再次**印证第 6.3 节 §43 建议 1：断言脚本不校验报告新鲜度，任何误触发都会销毁现场证据。

27. ✅ **§47（2026-11-28）：审批告警的指标引用名已对真实端点实测闭合 —— 闭合 §46 警告 2**。
    此前那 9 个 `agent_approval_*` 引用名只过过两道**都不看端点**的检查：`promtool check rules`
    （不连数据源，本轮再次复现：引用不存在的 `agent_approval_converge_failures_TYPO` 仍
    `SUCCESS: 1 rules found`、`EXIT_CODE=0`）与 `ToolApprovalMetricsPrometheusTest`
    （注册器级，看不见 bean 未装配 / actuator 未暴露 / registry 未进 composite 这四种形态）。
    **本轮实测**：`bash scripts/walkthrough-run-app.sh` 起真机（§45 门禁 rc=0，未绕过；
    顺带用 `--vs-source` 抓到 §46 那两个文件当时根本不在 boot jar 里，落后 1514s）→
    `bash scripts/check-alert-metrics.sh http://localhost:9081/actuator/prometheus` →
    **`EXIT_CODE=0`**；两条红路径亦实跑（exit=2 端点不可达 / exit=3 注入 TYPO 名）。
    零流量下端点原样文本行 `agent_approval_converge_failures_total{application="company-rag"} 0.0`
    连续两次采样一致，且这个 0 是**统计出来的真值**（8 个租户、56 次 countPending、
    收敛器零 WARN/ERROR），不是「从未跑过」。另起真 Prometheus v2.53.1 抓真端点确认
    `min(rate(agent_approval_converge_failures_total[10m])) * 60` 返回 **0 值序列而非空向量**
    —— 这是 §46 里「新实例不干扰 `min()`」那段推理的实测落点。**口径更正**：按脚本实际
    对账的家族名口径是 **7 个**（9 是去重前字面引用数），7 个全部命中。
28. ✅ **§48（2026-11-28）：家族名对、标签写错的静默失效已被拦住 —— 闭合 §47.5 盲区；含 §45 建议 3**。
    §47 之后、**§48 之前**，`check-alert-metrics.sh` 只剩一个盲区：它只比对家族名，规则里的标签选择器不参与校验。
    （⚠️ 时态限定：这是**待闭合状态的历史叙述**，不是现状。该盲区已在同一条目内闭合，见下「本轮改动」。）
    本轮把 `prometheus-rules.yml` 里的 `agent_approval_decisions_total{decision="timeout"}`
    改成 `{decision="approve"}` 实测：家族名依然对，旧脚本**仍 `EXIT_CODE=0`**；
    真端点上 `decision="approve"` 有序列而 `decision="timeout"` 也有，但反向选择器（如
    `{cision="approved"}`，端点根本不存在该标签名）在旧脚本下同样是绿灯。这类形态下
    `increase()` 恒空 ⇒ P3 审批超时告警永不触发，且 promtool 只看语法照样 `SUCCESS`。
    **本轮改动**：脚本新增第 5 步标签选择器对账（`exit=4`），只校验等值匹配 `=`，
    `!=` / `=~` / `!~` 跳过并计数；匹配谓词用「带前导/尾随逗号的哨兵子串」，
    与标签顺序无关且能拦住标签名后缀冒充。另修掉走查中撞见的**既有**静默绿灯缺陷：
    `RULES_FILE` 指向不存在的文件时，`sed` 只打一行 stderr、引用集为空、差集恒空，
    旧版照样打印「通过」并 `exit 0`（实测复现）；现新增 `exit=5` 表示无法判定。
    **验证**：真实规则文件 `EXIT_CODE=0`（`标签选择器：2 个已校验 / 0 个跳过`）；
    6 条探针分别命中 `exit=4`（标签值错 / 值是前缀 / 标签名后缀冒充）与 `exit=5`
    （文件不可读 / 文件合法但零引用）；回归 `exit=2`（端点不可达）、`exit=3`（家族名 TYPO）不变。
    **两次方向相反的变异判别力**：哨兵退化成裸 substring ⇒ `{cision="approved"}` 由 4 转 **0（假绿）**；
    删掉家族名归一化 ⇒ 正确的 Timer 规则由 0 转 **4（假红）**。证明两条判据各自承载真实判别力。
    零流量下即可成立（Micrometer 注册期预注册全部标签组合的 0 值序列），不需要先造审批流量。
    **§45 建议 3 同步闭合**：`walkthrough-resume-flow.sh` 在 `--clean-only` 之后、login 之前
    接入 `check-boot-jar-fresh.sh --vs-source`，按原裁决**只警告不硬拦**（该脚本只发 HTTP、
    不负责起实例，实例已在跑时反复重放链路是正常用法）。管道内探针实测：门禁结论一定打印，
    门禁非 0 时只输出两行 WARN、走查继续走到 login 才按自身原因失败。
    `walkthrough-run-app.sh` 的硬门禁不变。全部命令、原样输出与退出码见计划 §48。
    ~~🔴 **§47 遗留盲区（建议级）**：脚本只比对家族名、**丢掉标签选择器**，放开前需人工核对
    审批域 5 处标签选择器均有序列~~ → **本条即其闭合记录**：新增第 5 步标签选择器对账（`exit=4`），
    `{decision="approve"}` 这类形态现在会被拦住，**不再需要人工核对标签选择器**。
    详见计划文档 §47.5 / §48。

29. ✅ **§49（2026-11-28）：`pre-push` 拦下的红是 §39 遗留，非本轮引入 —— 门禁已恢复真绿**。
    §48 提交后 `git push origin main` 被 `.githooks/pre-push` → `scripts/verify.sh` 阻断
    （`ORIGIN_RC=124`，请求根本没发出）：`TenantAwarePostgresSaverTest`
    `Expected java.lang.IllegalStateException to be thrown, but nothing was thrown`。
    归因：`git log -S` 定位到 §39（`03ad640`）给 `initTable` 加的短路，叠加调用方一律
    `createTables(false)` ⇒ 构造期不再碰 DB，「无租户上下文构造即 fail-fast」这条断言失去触发点。
    **R1 红线没有失效**，只是从构造期挪到首次 DB IO（`getConnection` / `initTable(false,true)`
    两条路径各自仍 fail-fast），故按最小范围改测试、主代码零改动。
    **为什么现在才暴露**：`gitee/main` 停在 §36，§39 之后 15 个提交从未推到任何远端，
    这条红一直只在本地、且被「推送本身推不上去」掩盖。
    **验证**：新测试 3 例 + 3 次变异判别力（删短路 / 去 `requireValidSchema` / 摘租户红线，
    各命中且只命中对应那一条）；回滚后 `mvn -o -pl company-rag-workflow test` →
    `Tests run: 140, Failures: 0` / `BUILD SUCCESS`，`git diff --stat` 仅 1 个测试文件。
    变异 MUT-C 另暴露一个排障陷阱：`getConnection` 里是**两段串联校验**
    （`:56` 租户红线 / `:62` 防注入的 `SCHEMA_NAME.matcher`）。摘掉第一段后 null 会**继续往下走**，
    撞在第二段 `Pattern.matcher(null)` 上，以 `NullPointerException: "this.text" is null`
    这种与租户毫无关系的形式暴露 —— 第二段拦得住，但它的定位是防注入，给出的 NPE 对排障毫无帮助。
    ⇒ 第一段的真正价值不是「拦住 null」，而是**把故障翻译成人能读懂的租户错误**；
    故该测试断言**异常消息**而非只断言异常类型。详见计划文档 §49.3。
    🔴→✅ **已覆盖（§50）**：agent 侧 `AgentTenantPostgresSaver` 同族实现此前无任何 fail-fast 单测，
    现已补齐 3 例 + 3 次变异判别力（见第 12 条补充与计划文档 §50）。
    全部命令与原样输出见计划文档 §49。

30. ✅ **§52（2026-11-28）：审批域 9 类 IT 的 Testcontainers 联合门禁已真跑 —— 闭合 §42 警告 1**。
    §42 把 `WorkflowInfraIntegrationIT`、`CheckpointIndexIdempotencyIT` 纳入联合门禁时，
    只证过二者**各自单跑**（`Tests run: 5` / `Tests run: 3`），从未与其他 7 类一起真跑过
    Testcontainers；§43~§51 九轮又全在改脚本判定逻辑或补单测，一直没真起容器，
    所以「9 类联合绿」长期停在「推理上应该绿」。本轮真跑把它变成实测绿：

    - **入口**：`export MAVEN_REPO_LOCAL="D:/programFile/ai-repository" && bash scripts/ci-approval-gate-it.sh`。
      成员清单**没有手抄** —— 由脚本自己向 `gate-it-manifest.sh --classes/--modules` 取值（§42~§44 的
      单一数据源），文档里也不另抄一份类名清单。
    - **结果**：三轮 `GATE_RC=0`（`Total time` 01:57 / 02:06 / 02:20），
      `BUILD SUCCESS` + `maven 退出码 = 0` + `全部断言通过：9 个期望 IT 类均已执行且零失败`。
      9 类 `Tests run` 依次为 2/6/3/8/4/4/10/4/5（合计 46 例），零失败零错误。
    - **判据不只 maven 退出码**（`-Dsurefire.failIfNoSpecifiedTests=false` 会把「一个都没匹配到」
      也报成 `BUILD SUCCESS`）：① §43 收紧后的「报告名去 `.txt` 取最后一段 = 期望简单类名」
      逐字断言 9 条全过；② 9 份 surefire 报告的时间戳落在本轮构建窗口内（跑前已按门禁类删过，
      故必然本轮产物）；③ `-pl` 的 5 个模块各自至少一份门禁报告（1/2/1/4/1 = 9），
      排除「某模块整体没参与构建却报绿」。
    - **§42 警告 1 点名的冲突面实测不存在**：8 个类各起 1 个 PG 容器
      （`TenantAgentIsolationIT` 是最小 `@SpringBootTest` + fake mapper，本就不起容器），
      随机端口互不相同；与本机常驻 5433/6379/3307 无交集（门禁 IT 里 grep 不到 `5433`/`-Dit.pg`）；
      workflow 模块 4 个类 schema 互不相同（`tenant_it1`/`tenant_it_legacy`/`tenant_json_it`/`tenant_cp`）
      且各起各的容器。跑完无残留容器，Ryuk 正常回收。
    - **口径限定（别读大）**：本轮闭合的是「联合跑会不会互相冲突」。**Gitee Go 托管 runner
      是否具备可用 Docker 仍未证实**（见 6.3 第 19 条），本轮是本机 runner。
    - **建议（未修）**：`ci-approval-gate-it.sh` 只认 `MVN`，**不消费** `MAVEN_REPO_LOCAL`
      （`verify.sh` 与 `walkthrough-run-app.sh` 都消费）。本轮仓库口径没跑偏，是因为本机
      `~/.m2/settings.xml` 已配 `D:/programFile/ai-repository`；换台机器那个 export 就是空动作。
    - **本轮零代码改动**（仅两个 md）。原样命令、原样输出、退出码见计划文档 §52。

22. 🟡 **`commands` 用单行 `bash scripts/...` 而非多行块标量**。本仓库唯一验证过的写法是
    `>-` 单行折叠；`|-` 多行块在 Gitee Go 上是否支持无法本地核实。故把 39 行 shell 移入脚本，
    YAML 只留一行调用，同时换来「脚本可 `bash -n`、可本地实跑」两项可验证性。
    若将来确需在 YAML 内写多行命令，需先在 Gitee 上验证块标量解析。

---

## 7. 门禁命令的长期改进建议

1. ~~引入 CI runner，把第 1.2 节的限定版命令放进 CI~~ → ~~**已落地（P-3，见 6.3）**：
   `.gitee/workflows/ci.yml` 的 `approval-gate-it` stage 调用 `scripts/ci-approval-gate-it.sh`~~
   → **🔴 未落地（2026-11-28 登录平台核实，见 6.3 第 19 条与计划文档 §53）**：
   stage 定义确实写进了 `.gitee/workflows/ci.yml`，但 **Gitee Go 平台加载的是另一份
   `.workflow/流水线 -202607241741.yml`，本仓库这份 YAML 从未被调度**，脚本一次都没执行。
   ⇒ 本条**回到未落地状态**，且比原判断更麻烦：不只是「runner 有没有 Docker」未证实，
   连「这份 YAML 会不会被 Gitee Go 认」都尚未证实（帮助文档未记载目录约定）。
   原判断「CI 有隔离环境承载 Docker 成本」在 Gitee Go 托管 runner 上**仍未证实**。

2. **不要把 `-Pintegration-test` 塞进 `scripts/verify.sh`**（P-3 落不落地此条都成立）：
   该脚本 `:7` 承诺的是「只编译并测试有改动的模块」的最快反馈，塞进去会让每次窄改动
   都要起 Docker，且无 Docker 的环境直接断构建。集成测试归 CI stage，本地按需走
   `scripts/ci-approval-gate-it.sh` 或 `scripts/run-it.sh`。
3. ~~给 `*IT` 打标签加一道静态检查~~ → **已落地（P-4）**：`scripts/check-it-tags.sh`
   已接入 `scripts/verify.sh`，第 6 节第 3 条从人工约束变为机器约束。
   退出码 2 专门表示「扫描失效」（扫描根不存在或一个 `*IT.java` 都没找到），
   与「全部合规」严格区分，避免检查本身悄悄失效。
   `check-alert-metrics.sh` 的同类缺陷（规则文件读不到 / 一个引用都没抽到时静默 `exit 0`）
   由 §48 的 `exit=5` 闭合，两个脚本现在口径一致。
4. **门禁脚本的中间文件应统一用 `mktemp -d`**。`check-boot-jar-fresh.sh` 已是这种写法，
   而 `check-alert-metrics.sh` 仍把 5 个中间文件写在 `/tmp/rag-*.txt` 固定路径上，
   并发执行会互相踩（例如一边跑真实规则、一边跑探针）。§48 未改（与本轮盲区无关），
   留作后续统一。
