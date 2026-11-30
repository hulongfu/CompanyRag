# 启动迁移兜底通道的骨架收敛与测试覆盖 — 实施计划 v1

Spec: `docs/superpowers/specs/2026-11-30-schema-migration-runner-test-coverage-design.md`（**v9**，本文口径以 spec v9 为准，见下方「v9 对齐说明」）
范围：`company-rag-bootstrap` 模块新增 1 个骨架类 + `SchemaMigrationConfig` 收敛 + 2 个新增测试类 + 1 个 D2 同步守卫 + `docs/known-improvements-inventory.md` 的 D2 一行订正
验证策略：窄范围——只跑 `TenantSchemaMigrationTest` / `SchemaMigrationRunnerCoverageTest` / `DdlSyncGuardTest` / `SchemaMigrationToolApprovalInterruptTest` / `ToolApprovalDdlConsistencyTest`，**不跑全仓 `mvn test`、不跑 `-Pintegration-test`、不跑任何 `*IT.java`**。
基线：HEAD `17b01b4`，2026-11-30 实测取证于 `D:/tmp/CompanyRag`

> **实施时优先遵守 spec §2.1（5 个差异维度表）、§3.1（6 条硬约束）、§4.2（逐 runner 必须断言项）、§5.3（两处有意差异）**，本文只钉落地顺序、每步改动点与红绿判据。凡本文与 spec 冲突，以 spec 为准；~~**唯一例外**是本文 §0.2 登记的**事实性订正**，这类条目**以本文为准**并按 Task 7 回写 spec~~ **（v8 作废：该例外授权见文首「v9 对齐说明」第 1 段，已整体失效；§0.2 多数订正已被后续轮次推翻，一律以 spec v9 为准）**。
>
> **Shell 前提**：本文所有命令含 `-Dtest='A,B'` 单引号与 `awk`/`grep` 单引号脚本，**必须在 Git Bash 下执行**（本机 Windows 默认 `cmd` 会把单引号原样传给 Maven，得到"找不到测试类"的假失败）。
>
> **Maven 前提**：本机本地仓库不在 `~/.m2/repository`，离线模式连 parent POM 都解析不到。所有 `mvn` 命令前须 `export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"` 并改用 `mvn -o -Dmaven.repo.local="$MAVEN_REPO_LOCAL"`（`verify.sh:29-33` 同源约定）。

> ## ⚠ v9 对齐说明（必读，覆盖本文以下所有冲突内容）
>
> 本文停在 spec **v2** 形态，spec 已迭代至 **v9**（八轮评审）。`§0.2` 那句"以本文为准"的例外授权**已作废**——本文的"事实性订正"多数已被后续轮次推翻，spec v9 是唯一依据。**v9 新增/修正的四处（本轮已就地改在本文对应位置，无需再对照）**：① Task 2 第 4 条与 Task 6 的「骨架纯净度」grep —— `information_schema` 在 `TENANT_SCHEMAS_SQL` 上**唯一豁免**，Task 6 拆成两条命令；② Task 3 的 `Level.OFF` 静音**作废**，改 `ListAppender`（四条细节见该节）；③ Task 5 的"两个解析器 / 8 用例"口径**作废**，解析器与自检以 spec §5.2 / §5.3 为唯一依据（已加 v9 订正块）；④ §0.1 表的 `isOwnerPrivilegeError` 计数由 6 处订正为 **7 处**。逐项对照：
>
> **A. 含行为改动、必须作废的两步（照抄会违反 spec 的"行为等价"总判据）**
>
> | 本文位置 | 本文写法 | 现状代码 | 正确取值（spec §2.2） |
> |---|---|---|---|
> | Task 4 第 4 步 | `#6`/`#7`/`#8` → `SWALLOW` | `:461`/`:498`/`:538` 的 `forAllTenantSchemas` 调用**不在 try 内**，枚举异常**上抛**使启动失败 | `EnumerationFailure.PROPAGATE` |
> | Task 4 第 5 步 | `#9` 用 `ownerFallback=false` + Action 内自行 `try/catch` 吞异常（N2） | `:567` 同样在 try 外；`:579` 是 per-schema 一律 warn，不是吞掉枚举异常 | `OwnerPolicy.ALWAYS_WARN` + `EnumerationFailure.PROPAGATE` |
>
> 把 `PROPAGATE` 写成 `SWALLOW` 会让"查不到 schema 列表"从**启动失败**变成**静默不迁移**，是行为改动而非重构。**这两步以 spec §2.2 取值表为唯一依据，本文写法作废。**
>
> **B. 契约形态已过时（按 spec 对应章节执行，本文描述仅作历史）**
>
> | 本文口径 | 已作废，改为 | spec 出处 |
> |---|---|---|
> | `ownerFallback` 布尔开关 | `OwnerPolicy{DOWNGRADE, STRICT, ALWAYS_WARN}` 三态 | §3.1 |
> | `StartupFailure` 开关 | **删除**；是否 fail-fast 只由 `EnumerationFailure.FAIL_FAST` 与"声明方是否调 `throwIfFailed`"表达 | §2.2 注、§九-C 警告 4 |
> | 构造器 `new TenantSchemaMigration(jdbcTemplate, name, action, …)`（Task 1 第 2 步） | **4 参** `new TenantSchemaMigration(jdbcTemplate, spec, action, reporters)`，其中 `reporters` 由 `Reporters.of(failureReporter, fatalReporter)` 构造（枚举日志回调也在 `Reporters` 内，见 spec §3.1）；`TENANT_SCHEMAS_SQL` 为骨架内常量 | §3.1 |
> | 骨架 11 个用例 | **21 个** | §4.1 |
> | runner 用例 24 + 收紧 2 = 26 | **固定 24**（8 × 3），收紧断言内嵌在 #1/#2/#3/#5 的边界用例 | §4.2 |
> | 全模块 `Tests run: 59` | **69** = 24 + 21 + 24；且须在 `DdlSyncGuardTest` 落地**之前**取证，之后回填 | V2 |
> | 文件 `wc -l ≤ 300`（Task 4 判据、§2.4） | **删除该绝对行数判据**。改为：净减少 ≥ 80 行（≤ 553）+ 每方法 ≤ 50 行 + 不删 javadoc / DDL 仍在 `SchemaMigrationConfig` 内 | V1、§3.2 |
> | `grep -c '\[a-zA-Z_\]' SchemaMigrationConfig.java` → 0 | 改为目录递归 + 前缀限定：`grep -rn 'Pattern.compile("^\[a-zA-Z_' company-rag-bootstrap/src/main \| wc -l` 应为 **1**（骨架内那一处），配套 `grep -rn 'matches("\^\[a-zA-Z_' company-rag-bootstrap/src/main \| wc -l` 应为 **0**（内联字面量清零）。裸 `grep -rn 'a-zA-Z_'` 会把声明行、注释与内联 `matches` 全算进去，无判别力 | V4 |
> | §0.1 "16 个索引"、§0.1 "`init.sql` 的 `answer_eval_result` 仅注释" | 索引：`buildCreateIndexSql` 内 **14** 个、全文件 **16** 个，复核命令必须用 `grep -n "CREATE .*INDEX"`（`CREATE INDEX` 模式漏 `:382` 的 UNIQUE）。`init.sql`：`grep -in answer_eval sql/init.sql` **零命中**，`:267-274` 讲的是 `rag_session.feedback` 与 `eval_regression_report` | §5.1、§5.3 第 2 条 |
> | Task 5 的 D2 文案与守卫范围 | 用 spec §5.3 的**定稿文案**整段替换；`document_pipeline_state` 的 GRANT **只断言 runner 侧**（tenant 侧无该表 GRANT）；`tool_approval_request` 不纳入新守卫 | §5.2、§5.3 |
>
> **C. 本文 §0.2 中被后续轮次推翻的"订正"**：N2（#9 保留自建 try/catch）与 N5/N8 的 `SWALLOW` 前提均基于 v2 的 `ownerFallback` + `StartupFailure` 模型，随该模型删除而失效；`ABORT` 与"抛异常正交"这一结论本身仍成立，但表达方式改为"声明方不调 `throwIfFailed` 即不抛"。
>
> **D. 新增的前置依赖（本文无此项）**：spec §5.2 的 `DdlSyncGuardTest` 依赖 §3.2 先把 `#3`/`#5` 的 DDL 文本块提取为 `SchemaMigrationConfig` 内的 `ANSWER_EVAL_RESULT_DDL` / `DOCUMENT_PIPELINE_STATE_DDL` 常量（内联在 lambda 中无从反射）。Task 5 必须排在 Task 4 之后且依赖该提取。`#1` 的 `ADD COLUMN` 仍内联在 lambda，取不到常量，守卫对它改用 mock runner 捕获 `execute` 参数的方式（spec §5.2「runner 侧 DDL 文本获取方式」）。
>
> **E. spec v6 第五轮新增、本文完全没有的三条（v8 已把第 3 条订正为"各自沿用原文案"）**：
> 1. **§4.3 有两处行为收紧，不是一处**。除 #1/#2 补白名单外，骨架统一判空后 **#3/#5 的 null schema 名**从「NPE → 整轮中断、其余租户不迁移」变为「warn 跳过、继续下一个」。该变化必须用 #3/#5 边界用例固化（null 名 → 零 DDL **且后续合法 schema 仍收到 DDL**），并与收紧一同批转绿。
> 2. **V0 的取证数字三次都是 24**。本文与 spec v3 的「22 条先绿 → 24 条全绿」不可取证：类里只要有 24 个 `@Test`，`-Dtest=SchemaMigrationRunnerCoverageTest` 就输出 `Tests run: 24`。正确做法是第 ① 步提交全部 24 个方法（#1/#2/#3/#5 这 4 个边界方法**只写行为等价断言**——注意 #1/#2 的「非法名」与 #3/#5 的「null 名」属收紧、基线必红，**不得**放进第 ① 步；#3/#5 的「非法名」现状已有白名单，可放），第 ② 步**只追加收紧断言、骨架尚未入场**，跑出红灯并留证（证明断言有判别力，工作区中间态、不单独提交），第 ③ 步骨架入场转全绿，三次都是 24。详见 spec §4.2 末段与 §6 V0。
> 3. **`#1`/`#2` 的 per-schema 失败日志不带堆栈**（`:93`、`:169` 无第三个参数 `e`），带堆栈的是整轮兜底 `:102`、`:178`。`failureReporter` 若照"带堆栈"实现，V8 判级别与条数都看不出差异，会静默放过。**（v8 订正）`#3`/`#5` 的 `failureReporter` 与 `fatalReporter` 不是"必须逐字同文案"，而是各自沿用现状原文案**：`:240` 是 `log.warn("…跳过 DDL（无表属主权限…）：{}", e.getMessage())`、`:242` 是 `log.error("…迁移失败：{}", e.getMessage(), e)`（#5 为 `:442`/`:444`），两条措辞、级别、是否带堆栈都不同。共同约束只有两条：**均不含 schema 名、每次失败恰好 1 条**。v6/v7 的"复用同一份文案常量"已作废（一份常量承载不了两句文案，强制统一会违反 V8 的"措辞不变"）。

---

## 0. 实施前核验（已实地确认，2026-11-30，cwd `D:/tmp/CompanyRag`）

### 0.1 与 spec 一致的事实

| 项 | 实测 |
|---|---|
| `SchemaMigrationConfig` 行数 | 633 行（`wc -l`）✓ |
| runner 数量 | **9 个** `@Bean ApplicationRunner`，非 10 个。行号 `:34` `:116` `:189` `:266` `:393` `:457` `:494` `:534` `:563` ✓ |
| 白名单正则出现次数 | 4 次：`:201` `:279` `:405` `:626` ✓ |
| `forAllTenantSchemas` 使用者 | 4 个 runner（`:461` `:498` `:538` `:567`）✓ |
| `isOwnerPrivilegeError` 使用者 | **7 处（v9 订正：原文写"6 处"却列了 7 个行号，源码实测为 7 处调用）**（`:88` `:164` `:239` `:441` `:467` `:508` `:543`）；`#4` 与 `#9` 不调用 ✓ |
| 既有测试基线（**全模块**） | `mvn -o -pl company-rag-bootstrap test` → `Tests run: 24, Failures: 0, Errors: 0`、`BUILD SUCCESS` ✓ |
| 其中 SchemaMigration 相关 | `SchemaMigrationToolApprovalInterruptTest` 4 个 + `ToolApprovalDdlConsistencyTest` 7 个 = 11 ✓ |
| 另 3 个类（`config` 包） | `JwtAuthenticationFilterFailClosedTest` 6 + `SecurityConfigAsyncDispatchTest` 2 + `SecurityConfigPageWhitelistTest` 5 = 13，**本轮零改动** ✓ |
| `*IT.java` 默认不执行 | 上述全模块 `mvn test` 未跑 `MultiRetrieveIntegrationIT` / `KeywordRetrievalWiringIT`（根 pom `excludedGroups=integration-test`）⇒ spec R6 的担忧实测不成立 ✓ |
| `bootstrap` test 依赖 | 仅 `spring-boot-starter-test`（`pom.xml:76-78`）⇒ JUnit5 + Mockito + AssertJ + logback-classic 全可用，**pom 零改动** ✓ |
| `bootstrap` 无 `<testResources>` | `pom.xml` 的 `<build>` 只有 `spring-boot-maven-plugin` ⇒ 读 `sql/` 需另想办法（见 §0.2-3）✓ |
| `common` 挂载 `./sql` 的写法 | `company-rag-common/pom.xml:64-70`，`<directory>${project.basedir}/../sql</directory>` + `includes` `init.sql` / `migrations/**`；classpath 前缀**无** `sql/`（`WorkflowDdlTest:207-208` 用 `readClasspath("init.sql")` / `"migrations/V7__..."`）✓ |
| `TenantServiceImpl` 建表方法 | `buildCreateTableSql(String):185`（8 张表：`:187` rag_document / `:202` doc_chunk / `:212` vector_store / `:223` rag_session / `:237` rag_session_meta / `:251` answer_eval_result / `:275` tool_approval_request / `:307` document_pipeline_state）、`buildCreateIndexSql(String):364`（16 个索引），**均包私有**，跨模块只能反射（`ToolApprovalDdlConsistencyTest:141-149` 已有先例）✓ |
| `rag_session.feedback` 两侧文本 | `TenantServiceImpl:234` `feedback SMALLINT NOT NULL DEFAULT 0`；`SchemaMigrationConfig:70` `ADD COLUMN feedback SMALLINT NOT NULL DEFAULT 0` ✓ |
| `init.sql` 的 `answer_eval_result` | **仅注释**（`:267-274`"仅注释存档，不在此执行"），无 DDL ✓ |
| `sql/migrations/` | V1–V9 共 9 个文件；`answer_eval_result` / `tool_approval_request` / `document_pipeline_state` **均不出现在任何 V*.sql 的建表语句中** ⇒ 三张表的存档侧缺席，守卫只能在"两侧代码副本"之间比对 ✓ |
| `verify.sh` 窄范围机制 | `changed_modules()`（`:57-62`）从工作区+暂存区+未推送提交推模块；无 Java 改动则打印"跳过编译与测试"（`:77`）；门禁项 = `check-module-deps.sh` + `check-it-tags.sh` + 受影响模块测试 + `preflight.sh`（仅告警）✓ |

### 0.2 对 spec 的事实性订正（不改 spec 任何结论）

> **（v8）本节第 2、5 条含 `ownerFallback` 旧模型表述，取值一律以 spec §2.2 为准**（`OwnerPolicy` 三态 + `EnumerationFailure` 三态，无 `ownerFallback`/`StartupFailure`）；事实性发现本身仍成立。

1. **spec §1.2 表格 #1/#2 的"无白名单"已核实为真**，且差异比 spec 描述更细：#1（`:52`）与 #2（`:130`）不仅没有正则校验，**连 `for` 循环内的 null 判断都没有**；而 `#3:201`、`#5:405` 有正则但无 null 判断，只有 `#4:279` 与 `forAllTenantSchemas:626` 两者齐全。⇒ Task 3 收敛后 9/9 齐全，spec §4.3 的"收紧"覆盖面是 **#1/#2（补正则）+ #3/#5（补 null 判断）** 四张，测试用例按四张配。
2. **spec §4.1 用例 6 的"FAIL_FAST + ownerFallback=true 不计入失败"组合，现状无任何 runner 命中**（`#4` 是唯一 `FAIL_FAST` 且 `ownerFallback=false`）。⇒ 该用例测的是**骨架自身的新语义**，不是回归；实施时必须在骨架 javadoc 写明，并在 Task 1 的红判据里标注"新语义，无历史基线"。
3. **`DdlSyncGuardTest` 读 `init.sql` 的能力在 bootstrap 不存在**（§0.1 已核实无 `testResources`）。⇒ **不在 `company-rag-bootstrap/pom.xml` 新增 `testResources`**（会在第二个模块复制同一套挂载，形成"两处 pom 需要同步"的新 D2 同构问题）。守卫**只比对两侧 Java 代码副本**（`TenantServiceImpl` 反射 + `SchemaMigrationConfig` 反射），完全不读 `sql/` 文件。`init.sql` 侧的一致性已由 `common` 的 `WorkflowDdlTest:205-214` 覆盖 `workflow_*` 两张表，其余三张表在 `init.sql` 本就无 DDL（§0.1），**无可比对对象**。spec §5.2 的"三张表守卫"据此收窄为"两侧代码副本守卫"，Task 5 按此实现。
4. **`#3` / `#5` 的"整轮 try"确切边界**：`#3` 的 `try` 在 `:192`、`for` 在 `:199`、`catch` 在 `:237`；`#5` 的 `try` 在 `:396`、`for` 在 `:403`、`catch` 在 `:439`。⇒ `SchemaFailure.ABORT` 的语义是"catch 在循环外"，**不是**"catch 在循环内但 break"。二者对 `failedSchemas` 计数的影响不同：现状 `#3`/`#5` **根本没有失败清单**，只有 `migratedCount` 少 1。⇒ 骨架的 `ABORT` 分支必须把**触发中断的那一个** schema 计入 `failedSchemas`（spec §3.1 硬约束 2 的具体化）。
5. **`#9` 用的是 `jdbcTemplate.update`（`:570`）而非 `execute`**，且它的 `catch` 不区分权限类与否、一律 `warn`（`:579`）。⇒ `#9` 的声明取 `ownerFallback=false`（骨架不做权限判定，因为它自己吞掉了异常），或按 §0.3-N2 处理。

### 0.3 落地期新发现（spec v1 未覆盖，本计划必须处理）

> **（v8）N2 / N5 两条的处置已作废**：N2 的"`#9` 保留自建 `try/catch`"与 N5 的 `StartupFailure` 正交表述均基于 v2 的 `ownerFallback` 模型，现以 spec §2.2 取值表为准（`#9` = `ALWAYS_WARN` + `PROPAGATE`，权限判定由骨架跳过、`failureReporter` 恒 `warn`）。N1 / N3 / N4 / N6 / N7 / N8 仍有效。

| # | 发现 | 等级 | 处置 |
|---|---|---|---|
| N1 | **`#1` / `#2` 的 `skippedCount` 语义无法由骨架提供**。`#1` 的 skip = "列已存在"（`:64-66`，Action 内部判断），`#2` 的 skip = "已是 NOT NULL"（`:140-142`）。骨架的 `Result` 只有 `processed` / `failedSchemas` | **警告** | 两个 runner 各自用 `int[]`/`AtomicInteger` 闭包计数器在 Action 内部累加，汇总日志由 runner 自己打。骨架的 `processed` 在这两个 runner 的日志里**不使用**（避免"processed 与 skippedCount 相加 ≠ schema 总数"的误导） |
| N2 | **`#9` 的 catch 语义与骨架的 `ownerFallback` 开关不同构**。骨架的 `ownerFallback=true` 是"权限类→warn，其余→error"；`#9` 是"全部→warn" | **警告** | 给骨架增加第三个取值不合适（开关爆炸）。改为 `#9` **保留自己的 `forAllTenantSchemas` 式实现**，只把 `forAllTenantSchemas` 换成 `TenantSchemaMigration`（`ownerFallback=false`，Action 内部自行 try/catch 打 warn 并吞掉）。即 `#9` 只复用枚举+白名单，不复用失败处理 |
| N3 | **`ToolApprovalDdlConsistencyTest` 与 `SchemaMigrationToolApprovalInterruptTest` 都用 `new SchemaMigrationConfig(jdbcTemplate)` 直接构造**（`:157`、`:54`），不走 Spring。⇒ 收敛后构造器签名**必须保持单参数** `SchemaMigrationConfig(JdbcTemplate)` | **严重** | 骨架以"方法内 `new`"方式使用，**不得**注入为 Bean、不得加构造参数。Task 4 完成后先跑这两个测试再提交 |
| N4 | **`#4` 的 `migrateToolApprovalTable` 的枚举异常路径与 per-schema 异常路径抛出的消息模板不同**（`:299` `"tool_approval_request 表迁移失败"` vs `:303-304` `"...迁移存在失败 schema：" + list`），且既有测试只断言第二条含 `tenant_bad`（`InterruptTest:95`、`:109`） | **警告** | 骨架的 `FAIL_FAST` 分两条异常：枚举本身失败 → 由 `run()` 直接抛 `IllegalStateException(name + " 表迁移失败", e)`；有失败清单 → 抛 `IllegalStateException("... 存在失败 schema：" + failedSchemas)`。**禁止合并成一条消息** |
| N5 | **`#3` / `#5` 收敛后 `ABORT` + `SWALLOW`，`run()` 不抛**（现状即如此：catch 只打日志）。但骨架若实现成"`ABORT` 隐含抛"，会让这两个 runner 突然变成启动失败 | **严重** | `SchemaFailure` 与 `StartupFailure` 是**正交**的两个参数，`ABORT` 绝不隐含抛。Task 1 用例 2 + 用例 4 分别钉两个维度，另加用例 10（见下）钉 `ABORT`+`SWALLOW` 组合不抛 |
| N6 | **`check-it-tags.sh` 会扫全部 `*IT.java`**（脚本头注释：漏标会进默认 `mvn test` 起 Testcontainers）。本轮三个新测试类**均不以 `IT` 结尾**，不受约束 | 建议 | 命名已规避（`TenantSchemaMigrationTest` / `SchemaMigrationRunnerCoverageTest` / `DdlSyncGuardTest`）。Task 6 跑 `verify.sh` 时确认该项仍绿 |
| N7 | **spec §6-V1 的"每个方法 ≤ 50 行"目前不成立**：实测 `#1` 81 行、`#3` 76 行、`#2` 72 行、`#5` 63 行（4 个既有违规）。收敛到"构造声明 + `run()` + 日志"后应全部 < 50 | 建议 | Task 6 用 §2.4 命令取行号差值逐方法核对；收敛后该文件零违规 |
| N8 | **`ABORT` 与"权限类失败不计入 `failedSchemas`"两条规则会互相打架**。若骨架实现成"不计失败 ⇒ 不触发中断"，`#3`/`#5` 遇到权限类异常时会从"整轮中断"漂移成"逐租户继续"——这恰好是 spec X1 明令禁止顺手改的行为，且**不会有任何既有测试变红**（`#3`/`#5` 现状零覆盖） | **严重** | 已回写 spec §3.1 硬约束 5（`ABORT` 优先于权限类降级：判定只决定日志级别与是否计入失败，不决定是否中断）。Task 1 用例 11 专门钉此组合；Task 4 步骤 3 要求 `#3`/`#5` 的"第 2 个 schema 收不到 DDL"用例在权限类异常下同样成立 |

---

## 1. 改动清单

| # | 文件 | 改动 | Task |
|---|---|---|---|
| 1 | `company-rag-bootstrap/src/main/java/com/company/rag/bootstrap/TenantSchemaMigration.java`（新增） | 包私有 final 类；`LEGAL_SCHEMA_NAME` / `SchemaFailure` / `OwnerPolicy` / `EnumerationFailure` / `Action` / `Result` / `Spec` / `Reporters` + 三个回调接口 / `TENANT_SCHEMAS_SQL` / `run()` / `throwIfFailed()`；不含任何 DDL（`StartupFailure` 已删除，见 spec §2.2 注） | Task 1/2 |
| 2 | `company-rag-bootstrap/src/test/java/com/company/rag/bootstrap/TenantSchemaMigrationTest.java`（新增） | **21 个用例**（以 spec §4.1 为准；本文 Task 1 表内的 11 个是 v2 形态，仅作命名与断言思路参考，`SWALLOW`/`ownerFallback` 类参数一律按 spec §2.2 重写） | Task 1 |
| 3 | `company-rag-bootstrap/src/test/java/com/company/rag/bootstrap/SchemaMigrationRunnerCoverageTest.java`（新增） | 8 个未覆盖 runner × 3 用例 = 24 个（spec §4.2） | Task 3 |
| 4 | `company-rag-bootstrap/src/main/java/com/company/rag/bootstrap/SchemaMigrationConfig.java` | 9 个 `@Bean` 收敛为声明式；删除 `forAllTenantSchemas`；`toolApprovalMigrationStatements` / `assertToolApprovalColumnsPresent` / 9 个方法名与签名**逐字不变**；行数判据见 spec V1（`wc -l ≤ 553`，本文 v2 的"≤ 300 行"已作废） | Task 4 |
| 5 | `company-rag-bootstrap/src/test/java/com/company/rag/bootstrap/DdlSyncGuardTest.java`（新增） | 3 张无双源类表的"两侧代码副本"守卫（按 §0.2-3 收窄，不读 `sql/`） | Task 5 |
| 6 | `docs/known-improvements-inventory.md` | D2 一行（`:54`）措辞订正为实测口径，注明守卫覆盖范围 | Task 5 |
| 7 | `SchemaMigrationToolApprovalInterruptTest` / `ToolApprovalDdlConsistencyTest` | **零改动**（回归红线，spec V3） | — |
| 8 | `sql/`、`TenantServiceImpl`、`company-rag-common`、`prometheus-rules.yml`、`scripts/`、`.gientech/harness/*`、各 `pom.xml` | **零改动** | — |

---

## 2. 前置决策（已定，实施时不再讨论）

1. **方案 A**（spec §2）：声明式骨架 + 逐条声明；不启用 Flyway。
2. **骨架不含 DDL、不打汇总日志、只返回 `Result`**（spec §3.1 修订后契约）。
3. **`SchemaFailure` 与 `EnumerationFailure` 正交**，`ABORT` 不隐含抛（N5）；`StartupFailure` 已删除（spec §2.2 注）。
4. **`#9` 只复用枚举+白名单，不复用失败处理**（N2）。
5. **`#1`/`#2` 的 `skippedCount` 由 Action 闭包自己维护**（N1）。
6. **`toolApprovalMigrationStatements(String) -> List<String>` 是契约**，反射依赖它（N3、spec R4）。
7. **`DdlSyncGuardTest` 不读 `sql/` 文件、不新增 `testResources`**（§0.2-3）。
8. **白名单统一到 9/9 是唯一允许的行为收紧**，必须四张表各配一条"非法名零 DDL"用例（§0.2-1）。
9. **`#3`/`#5` 的整轮 try 只钉不改**（spec X1）；若评审要改，退化为 spec §9 警告 2 的分支，`SchemaFailure` 枚举可整体删除。
10. **顺序固定：覆盖测试 → 骨架 → 守卫**。理由：Task 3 的 24 个用例是"现状快照"，必须在**动结构之前**全绿，否则 Task 4 的红灯无法归因。

### 2.4 方法长度核对命令

```bash
# 差值即上一个方法的体长（含签名与注解间隔，偏大是安全方向）；任何一行 > 50 即违反 conventions.md:34
grep -nE "^    (public|private|protected)" company-rag-bootstrap/src/main/java/com/company/rag/bootstrap/SchemaMigrationConfig.java \
  | awk -F: '{print $1}' | awk 'p{print "len=" $1-p-1}{p=$1}' | sort -t= -k2 -rn | head
wc -l company-rag-bootstrap/src/main/java/com/company/rag/bootstrap/SchemaMigrationConfig.java
```

现状输出（已实测。**注意这是"声明行差值"，会把方法间 javadoc 计入，属上界**；括号内为按 `};` / `}` 实测的真实方法体长度）：

```
len=81   #1 migrateRagSessionFeedbackColumn    真实 73 行 (:34-106)
len=76   #3 migrateAnswerEvalResultTable       真实 58 行 (:189-246)
len=72   #2 migrateRagSessionUserIdNotNull     真实 67 行 (:116-182)
len=63   #5 migrateDocumentPipelineStateTable  真实 56 行 (:393-448)
len=49   toolApprovalMigrationStatements       (:318-367)
len=43   #4 migrateToolApprovalTable           (:266-309)
```

即**上界与真实值都超 50**，`conventions.md:34` 的既有违规为 4 个（本轮收敛顺带消除）。Task 4 后首行应 `< 50`，`wc -l` 应 **≤ 553**（spec V1；本文 v2 的"≤ 300"已作废）。

---

## 3. 任务顺序（TDD，逐层转绿）

### Task 0 — 基线：既有测试绿态

```bash
export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
mvn -o -q -pl company-rag-bootstrap test-compile
mvn -o -Dmaven.repo.local="$MAVEN_REPO_LOCAL" -pl company-rag-bootstrap test
```

判据：`Tests run: 24, Failures: 0, Errors: 0`、`BUILD SUCCESS`（本文 §0.1 已实测）。跑不通先修基线，不进入 Task 1。

同时留一份"改动面基线"，供 Task 6 反向核对：

```bash
git status --porcelain > /tmp/before.txt   # 只读快照，不写入工作区文件之外
```

### Task 1 — 红：`TenantSchemaMigration` 骨架 + 21 个用例就位

> **（v8）本节下方用例表是 v2 形态（11 例、`SWALLOW`/`ownerFallback` 开关），已作废**：骨架用例数以 spec §4.1 的 **21 个**为准，开关以 spec §2.2 取值表为准（`OwnerPolicy` 三态 + `EnumerationFailure` 三态，无 `SWALLOW`/`ownerFallback`）。本表仅保留用例命名与断言思路作参考，参数一律按 spec 重写。

**为什么先建骨架**：测试引用新类，不建类无法编译；TDD 的红必须是**断言失败**而不是编译失败。

1. 新建 `TenantSchemaMigration`，**只放契约、不做实现**（按 spec §3.1 逐字，`run()` 体先 `throw new UnsupportedOperationException()`；`Result` / `Spec` / `Reporters` / 三个 enum（`SchemaFailure`、`OwnerPolicy`、`EnumerationFailure`）/ `Action` / 三个回调接口 / `LEGAL_SCHEMA_NAME` / `TENANT_SCHEMAS_SQL` 直接给出真实定义，因为测试要引用它们的字面量）。

2. 新建 `TenantSchemaMigrationTest`（纯 Mockito，**无 Spring 上下文**）。骨架自己持有枚举入口 ⇒ **4 参构造器**：`new TenantSchemaMigration(jdbcTemplate, spec, action, reporters)`，`reporters` 用 `Reporters.of(failureReporter, fatalReporter)` 构造（枚举日志回调 `EnumerationReporter` 也在 `Reporters` 内，不单列构造参数）。**（v8 订正）本文 v2 形态的 `new TenantSchemaMigration(jdbcTemplate, name, action, schemaFailure, startupFailure, ownerFallback)` 6 参与 `(spec, action, failureReporter, fatalReporter, enumerationReporter)` 5 参均已作废**：`startupFailure` 在 v4 已删除、`ownerFallback` 已在 v2 改为 `Spec` 内的 `OwnerPolicy`、`name` 降级为 `Spec` 字段、三个 reporter 收进 `Reporters` 以满足 `conventions.md:35` 的 ≤5 参数约束。以 spec §3.1 为唯一依据。

| # | 用例 | 断言 | 期望（Task 1） |
|---|---|---|---|
| 1 | `continue_firstSchemaFails_stillVisitsRemainingSchemas` | 3 个 schema，Action 对第 1 个抛 ⇒ 第 2、3 个仍被调用；`Result.processed()==2`、`failedSchemas()==["tenant_a"]` | **红**（`UnsupportedOperationException`） |
| 2 | `abort_firstSchemaFails_stopsBeforeRemainingSchemas` | `ABORT` 下 Action 只被调用 1 次；`failedSchemas()==["tenant_a"]`、`processed()==0` | **红** |
| 3 | `failFast_throwsWithFailedSchemaNamesInMessage` | `FAIL_FAST` + 有失败 ⇒ `IllegalStateException`，消息含失败 schema 名 | **红** |
| 4 | `swallow_failuresDoNotThrow` | `SWALLOW` + 有失败 ⇒ `assertDoesNotThrow` | **红** |
| 5 | `illegalSchemaName_neverReachesActionAndIsNotCountedAsFailure` | 枚举返回 `["tenant_bad; DROP TABLE x", null, "tenant_ok"]` ⇒ Action 只对 `tenant_ok` 调用 1 次，`failedSchemas` 为空，不抛 | **红** |
| 6 | `ownerPrivilegeError_notCountedAsFailureAndDoesNotThrow` | `ownerFallback=true` + Action 抛 `RuntimeException("must be owner of table x")` ⇒ `failedSchemas` 为空、不抛、`processed()==0` | **红**（新语义，无历史基线，见 §0.2-2） |
| 7 | `nonOwnerError_underFailFast_throws` | `FAIL_FAST` + 抛 `RuntimeException("syntax error at column 1")` ⇒ 抛 `IllegalStateException` | **红** |
| 8 | `noTenantSchema_isNoOpAndDoesNotThrow` | 枚举返回 `List.of()` ⇒ Action 零调用、`processed()==0`、不抛 | **红** |
| 9 | `schemaQuery_usesTenantLikeFilter` | `ArgumentCaptor` 捕获 `queryForList` 第 0 个参数，断言含 `LIKE 'tenant_%'` | **红**（`UnsupportedOperationException` 先抛，捕获不到调用） |
| 10 | `abortWithSwallow_stopsButDoesNotThrow`（N5） | `ABORT` + `SWALLOW` ⇒ Action 只调 1 次、不抛、`failedSchemas` 含 1 项 | **红** |
| 11 | `abortWithOwnerError_stopsTraversalDespiteNotCountedAsFailure`（N8） | `ABORT` + `ownerFallback=true` + 抛 `must be owner of table x` ⇒ Action 只调 1 次（遍历仍中断）、`failedSchemas` 为空、`processed()==0`、不抛 | **红** |

**Action 用 `java.util.concurrent.atomic.AtomicInteger` + `List<String>` 手写假实现**，不要用 Mockito spy 一个函数式接口（可读性差且 `verify` lambda 调用次数易出错）。

3. 跑窄范围：

```bash
mvn -o -Dmaven.repo.local="$MAVEN_REPO_LOCAL" -pl company-rag-bootstrap \
  test -Dtest=TenantSchemaMigrationTest -Dsurefire.failIfNoSpecifiedTests=false
```

判据：**11 红**，且失败类型是 `UnsupportedOperationException` 或断言失败（**不得**有编译错误）。若某条已绿，说明断言写弱了，必须回查。

### Task 2 — 绿：实现 `TenantSchemaMigration.run()`

1. `run()` 流程严格按 spec §3.1 硬约束：枚举 → 逐 schema（判空 + 判正则，非法 `log.warn` 后 `continue` 且不计失败）→ 调 Action → 异常时按 `OwnerPolicy` 分流（`DOWNGRADE`/`ALWAYS_WARN` 权限类降级为 warn、`STRICT` 按普通失败、`ALWAYS_WARN` 恒传 `ownerPrivilege=false`）→ 按是否权限类决定是否计入 `failedSchemas` → `ABORT` 则停止遍历 → 返回 `Result`（**v8**：`ownerFallback` 布尔开关已作废，改为 `OwnerPolicy` 三态）。
2. **`OwnerPolicy` 只影响日志级别与失败计数两类判定**（spec 硬约束 3）；`DOWNGRADE` 下**权限类异常一律不计入 `failedSchemas`**（spec §4.1 用例 6 + §0.2-2），`STRICT` 下按普通失败计入，`ALWAYS_WARN` 下不做权限判定、一律 warn 且不计失败。⇒ 判定权限类与否用 `isOwnerPrivilegeError` 的**同一套消息匹配**（`must be owner of table` / `must be owner of schema` / `permission denied`，逐层剥 `getCause()`，见 `:599-610`）。该方法**从 `SchemaMigrationConfig` 移到骨架**（Task 4 同步删除原方法），避免两份实现。
3. `FAIL_FAST` 的两条异常消息模板逐字沿用 N4，**不得合并**。
4. **骨架内不得出现 DDL 知识**：除唯一豁免项 `TENANT_SCHEMAS_SQL`（`SELECT schema_name FROM information_schema.schemata WHERE schema_name LIKE 'tenant_%'`，spec §3.1 硬约束 1 指定的枚举唯一来源，**必须**含 `information_schema`）外，骨架内不得出现表名、列名、`GRANT`、`POLICY`、`CREATE TABLE`、`ADD COLUMN` 任一字符串（骨架含 DDL 知识即成第 4 份 DDL 源）。Task 2 末尾用 Task 6 的 grep 反向核对，**该 grep 已先剔除注释行**（javadoc 声明禁令时必然写出这些词与 `information_schema`，不剔除注释会误命中、门禁必红）。
5. 类 javadoc 必须写明三条：① 本类不含 DDL 知识；② `ABORT` 与抛异常正交；③ 权限类失败不计入失败清单的理由（引 `:586-594`）。

判据：`TenantSchemaMigrationTest` **21 个用例全绿**（spec §4.1；本文 Task 1 表列的 11 个为 v2 形态，已作废）。

### Task 3 — 覆盖测试：8 个 runner × 3 用例（**在动结构之前**）

新建 `SchemaMigrationRunnerCoverageTest`，沿用 `SchemaMigrationToolApprovalInterruptTest` 已验证可行的模式：`mock(JdbcTemplate.class)` + `new SchemaMigrationConfig(jdbcTemplate)` + `@AfterEach` 还原日志配置（`:47-51`、`:59`）。

> **（v9 订正，作废 v2 的静音方式）原文写"logback `Level.OFF` 静音 + `@AfterEach` 还原"，与 spec §4.2 冲突、照此实现会假红**：`Level.OFF` 会连带屏蔽 `#3/#5「恰好 1 条 error」`、`#9「非权限类仍 warn」`、`#3/#5 null 名「骨架 warn 跳过」` 等日志断言所需的全部事件，这些用例拿不到 `ILoggingEvent`，只能表现为"骨架没打日志"的假红。**静音方式改为内存 appender**（spec §4.2 方案，以下四条细节必须逐条落实）：
>
> 1. 用 `ListAppender<ILoggingEvent>` 挂在 logger 上，`setAdditive(false)` 阻止冒泡到控制台——既静音又不丢事件；**`ListAppender` 必须显式 `start()`**，未启动的 appender 不接收事件。
> 2. **必须同时挂到两个 logger**：`SchemaMigrationConfig`（runner 的开始/汇总/失败日志、#1 的「发现 N 个租户 schema」）与 `TenantSchemaMigration`（骨架打的非法名 `log.warn`）。只挂前者会让"非法名被跳过"的断言拿不到事件。
> 3. `@AfterEach` 必须摘除 appender 并**还原原 `Level` 与 `isAdditive()` 两个值**（只存 `Level` 会让后续测试类的日志重复冒泡）。
> 4. 断言条数/措辞用 `event.getLevel()` + 格式化后 message；该 appender 工具方法只在本测试类内私有，不新建公共测试工具类。

**共用桩的坑（必须先读）**：既有测试对 `queryForList` 的两个重载分别桩化（`:66-70`）——2 参是 schema 枚举，3 参是列存在性查询。**`#1`/`#2` 用的是 `queryForObject(..., Boolean.class, schemaName)`（`:55`、`:133`），不是 3 参 `queryForList`**，必须单独桩：`when(jdbcTemplate.queryForObject(anyString(), eq(Boolean.class), anyString())).thenReturn(false)`。桩错重载会得到 `null` 返回值，`#1` 的 `columnExists != null && columnExists`（`:64`）会走进"列不存在"分支，看似绿了其实测的是错路径。

按 spec §4.2 表格逐 runner 实现，**每格一个 `@Test`**，共 24 个。三条硬要求：

1. **`#3` / `#5` 的"异常"用例必须断言"第 2 个 schema 收不到 DDL"**（`verify(jdbcTemplate, never())` 配合 SQL 内容匹配，或 `ArgumentCaptor` 断言捕获列表内不含 `tenant_b.`）。这两条是钉死现状的核心，**测试类 javadoc 必须写明"钉死现状、非认可现状，见 spec §8-X1"**（spec R3）。**且抛的异常必须是权限类**（`must be owner of table ...`）：`#3`/`#5` 是 `ABORT` + `OwnerPolicy.DOWNGRADE`（**v9 订正：原文的 `ownerFallback=true` 已作废**，spec §2.2），而"权限类失败不计入失败清单"与"`ABORT` 必须中断"两条规则的冲突点正落在这里（N8）；若用普通异常，骨架把该冲突写错也不会变红。非权限类的中断行为由骨架用例 2/10 覆盖，不在此重复。
2. **`#8` 断言 `execute` 的参数 `equals(WorkflowDdl.build("tenant_a"))`**（钉"单一 DDL 源未被绕开"）；`#6` 同理用 `EvalRegressionReportDdl.build(...)`。
3. **`#7` 断言恰好 2 条且顺序为 `DISABLE` 再 `NO FORCE`**（`:502-505`）；**`#9` 断言走 `update` 不走 `execute`**（`verify(jdbcTemplate).update(contains("publish_status = 'PUBLISHED'"))` + `verify(jdbcTemplate, never()).execute(anyString())`）。
4. **`#2` 的正常用例必须断言顺序**：`InOrder inOrder = inOrder(jdbcTemplate)`，先 `UPDATE ... SET user_id = 1 WHERE user_id IS NULL` 后 `ALTER ... SET NOT NULL`（`:147-158`）。顺序颠倒会让 `ALTER` 直接失败。

```bash
mvn -o -Dmaven.repo.local="$MAVEN_REPO_LOCAL" -pl company-rag-bootstrap \
  test -Dtest=SchemaMigrationRunnerCoverageTest -Dsurefire.failIfNoSpecifiedTests=false
```

判据：**24 绿**（针对现状写，不该有红）。若出现红，先判定是"断言写错"还是"发现真实缺陷"——**发现真实缺陷就停下报告，不在本轮顺手修**。

**这一步就是 spec V0 的第 ① 步**（行为等价断言全绿）。第 ② 步（只追加收紧断言、骨架尚未入场、留红灯证据）放在 Task 4 开头，因为它会让本类**恰好这 4 条边界用例红、其余 20 条仍绿**，不能与本 Task 的全绿判据共存。

再跑一次全模块，确认 24（基线，含既有 11 个）+ 21（骨架，spec §4.1）+ 24（runner）= 69：

```bash
mvn -o -Dmaven.repo.local="$MAVEN_REPO_LOCAL" -pl company-rag-bootstrap test
```

判据：`Tests run: 69, Failures: 0, Errors: 0`。

### Task 4 — 重构：`SchemaMigrationConfig` 收敛到骨架

**顺序要求：先做 #4（有回归红线保护），每改一个 runner 就跑一次窄测试，不许批量改完再跑。**

0. **（spec V0 第 ② 步，先做，不留代码）**：往 `SchemaMigrationRunnerCoverageTest` 的 #1/#2/#3/#5 边界方法内**追加** 4 条收紧断言（`#1/#2 非法名 → 零 DDL`、`#3/#5 null 名 → 零 DDL 且后续合法 schema 仍收到 DDL`），**暂不改任何生产代码**，跑：
   ```bash
   mvn -o -Dmaven.repo.local="$MAVEN_REPO_LOCAL" -pl company-rag-bootstrap \
     test -Dtest=SchemaMigrationRunnerCoverageTest -Dsurefire.failIfNoSpecifiedTests=false
   ```
   判据：`Tests run: 24` 且**恰好这 4 条红**（其余 20 条仍绿）。留存这份输出——它是收紧断言判别力的唯一证据。若红的不止 4 条，说明断言写错或新增了未预期的耦合，先查清再往下。这份中间态**不提交**，接着做第 1 步起、在同一工作区里逐步转绿。

1. `#4 migrateToolApprovalTable` → 骨架（`CONTINUE` + `STRICT` + `FAIL_FAST`）。DDL 文本块、`toolApprovalMigrationStatements`、`assertToolApprovalColumnsPresent`、`TOOL_APPROVAL_NEW_COLUMNS` **原样保留**。
   ```bash
   mvn -o -Dmaven.repo.local="$MAVEN_REPO_LOCAL" -pl company-rag-bootstrap \
     test -Dtest='SchemaMigrationToolApprovalInterruptTest,ToolApprovalDdlConsistencyTest' \
     -Dsurefire.failIfNoSpecifiedTests=false
   ```
   判据：**11 绿、断言零改动**（`git diff` 该两文件为空）。任何一个转红 ⇒ 骨架改了 #4 行为，**改骨架不改断言**（spec V3）。
2. `#1` / `#2` → 骨架（`CONTINUE` + `DOWNGRADE` + `SWALLOW`），`skippedCount` 用闭包计数器（N1）。**这两个是 spec §4.3 的收紧点**：收敛后获得白名单。跑 `SchemaMigrationRunnerCoverageTest`，判据 24 绿（其中新增的非法名用例证明收紧生效）。
3. `#3` / `#5` → 骨架（**`ABORT`** + `DOWNGRADE` + `SWALLOW`）。整串 `execute(ddl)` 原样保留在 Action 内。判据：`#3`/`#5` 的"第 2 个 schema 收不到 DDL"用例**仍绿**（这是 `ABORT` 语义正确性的直接证据）；**并须确认该用例的异常是普通异常与权限类异常两种都试过**（N8）——若只测普通异常，骨架把"权限类不计失败"实现成"权限类不中断"也不会变红。
4. `#6` / `#7` / `#8` → 骨架（`CONTINUE` + `DOWNGRADE` + **`PROPAGATE`**），替换原 `forAllTenantSchemas` 用法。
5. `#9` → 骨架（`CONTINUE` + **`ALWAYS_WARN`** + **`PROPAGATE`**）：骨架不做权限判定，`failureReporter` 一律 `warn`，Action 内不再自建 `try/catch`。

> **（v8 订正，覆盖上面第 2–5 步的开关取值）** 本文 v2 形态的 `SWALLOW` / `ownerFallback` 已全部作废，以 spec §2.2 取值表为唯一依据：`#1`/`#2` = `CONTINUE`+`DOWNGRADE`+`SWALLOW`；`#3`/`#5` = `ABORT`+`DOWNGRADE`+`SWALLOW`；`#6`–`#8` = `CONTINUE`+`DOWNGRADE`+`PROPAGATE`；`#9` = `CONTINUE`+`ALWAYS_WARN`+`PROPAGATE`（`#9` 的 per-schema 一律 warn 由 `FailureReporter` 承担，N2 的"Action 自建 try/catch"随之作废）。
6. 删除 `forAllTenantSchemas`（`:619-632`）与 `isOwnerPrivilegeError`（已移到骨架），`grep` 确认零引用（spec V5）。
7. 每个 `@Bean` 方法体最终形如"构造声明 → `Result r = mig.run()` → 打两条日志 → 需要时抛"，**方法名与签名逐字不变**（spec §3.2）。

判据：`mvn -o -Dmaven.repo.local="$MAVEN_REPO_LOCAL" -pl company-rag-bootstrap test` → **69 绿**（spec V2：24 基线 + 21 骨架 + 24 runner，一个都没少）；§2.4 命令显示所有方法 < 50 行、文件 `wc -l` **≤ 553**（spec V1，本文 v2 写的"≤ 300 行"已作废）；白名单判据按 spec V4 —— `grep -rn 'Pattern.compile("^\[a-zA-Z_' company-rag-bootstrap/src/main | wc -l` → **1**（仅骨架内），且 `grep -rn 'matches("\^\[a-zA-Z_' company-rag-bootstrap/src/main | wc -l` → **0**（内联字面量清零；本文 v2 的 `grep -c '\[a-zA-Z_\]' → 0` 已作废，它会连骨架声明行一起算成 1）。

### Task 5 — D2 同步守卫 + 清单订正

> **（v9 严重订正：本节解析器与用例表为 v2 形态，已作废）** 下文"本类需新写两个解析器"（`ADD_COLUMN` 与 `CREATE_INDEX`）以及 8 个用例的断言口径，均早于 spec §5.2 的 v4–v7 修订，**照抄会复现 spec 明确禁止的"正则空集合 ⇒ 假绿"**（既有 `CREATE_INDEX` 正则硬编码 `tool_approval` 表名，拿去解析 `answer_eval_result` 会得到空集合，与空期望集合 `assertEquals` 直接绿）。**解析器与强制自检一律以 spec §5.2（5 个解析模式 + 1 条归一化规则 `ADD_COLUMN_TYPE` + 3 条强制自检）与 §5.3（四处有意差异）为唯一依据**；本节保留的 8 个用例方法名与"两侧代码副本比对、不读 `sql/`"的定位仍然有效。具体作废项：
>
> - **解析模式**：v2 的 2 个 → spec §5.2 的 **5 个**（`ADD_COLUMN` / `CREATE_INDEX` / `GRANT_ON_TABLE` / `GRANT_ON_SEQUENCE` / `CREATE_TABLE_COLUMNS`）+ 1 条归一化规则 `ADD_COLUMN_TYPE`；
> - **`ADD_COLUMN` 必须捕获第 2 组（类型 + 约束原文）**，否则 `rag_session.feedback` 的 `SMALLINT NOT NULL DEFAULT 0` 只能比列名（假绿）；
> - **`CREATE_INDEX` 必须覆盖 `UNIQUE` 分支**（`TenantServiceImpl:382` 是 `CREATE UNIQUE INDEX`）；
> - **`CREATE_TABLE_COLUMNS` 必须先定位目标表那条语句的 `(`，禁止取整串首个 `(`**，表名未命中时直接断言失败、不得返回空集合；
> - **正则渲染禁止 `String.format`**，表名一律 `Pattern.quote(tableName)` 字符串拼接；
> - **3 条强制自检必须全部落地**：① 每个解析器返回前非空自检（`document_pipeline_state` 的 `GRANT_ON_SEQUENCE` 按 §5.3-4 跳过并注释理由）；② 失败消息打印 actual / expected 差集；③ RLS / GRANT 的 `contains` 断言输入先过"目标表语句片段提取器"并 `assertFalse(isBlank())`。

新建 `DdlSyncGuardTest`（按 §0.2-3，**只比对两侧 Java 代码副本，不读 `sql/`**）。复用 `ToolApprovalDdlConsistencyTest` 的三项现成基建：反射调 `TenantServiceImpl` 包私有方法（`:141-149`）、反射调 `SchemaMigrationConfig` 私有方法（`:156-168`）、以及它的**解析思路**（`:47-53`）。

**注意两个正则都不能直接复用**（**v9：以下"两个解析器"口径已作废，实际按 spec §5.2 的 5 个解析模式实现**）：`ADD_COLUMN`（`:47`）匹配的是 `ADD COLUMN IF NOT EXISTS`，而 `#3`/`#5` 的 runner 侧是 `CREATE TABLE IF NOT EXISTS` 建表、无 `ADD COLUMN`；`CREATE_INDEX`（`:51`）的捕获组硬编码了 `_(tool_approval_[a-z]+)` 表名片段。⇒ 本类需新写解析器（建表括号内列定义、`idx_<schema>_<suffix>` 的 suffix 提取），**且必须处理 `%1$s` 占位符**：runner 侧 DDL 是 Java 文本块 + `.formatted(schemaName)`，反射取到的是已格式化的具体 schema 名，`TenantServiceImpl` 侧同理，两侧都以 `tenant_abc` 调用（`:146`、`:165` 已确立该约定），故解析前无需还原占位符，但**索引名解析要剥掉 `tenant_abc_` 前缀**才能做集合比对。

| # | 用例 | 断言 |
|---|---|---|
| 1 | `answerEvalResult_columnSetsMatch` | 两侧 `CREATE TABLE` 段解析出的**列名集合相等**（注意 runner 侧无 `ADD COLUMN`，需解析建表括号内列定义，与 `#4` 的 `ADD_COLUMN` 正则**不是同一个**，需新写） |
| 2 | `answerEvalResult_indexNamesMatch` | 索引名后缀集合相等（`answer_eval_tenant_time`） |
| 3 | `answerEvalResult_rlsQuartetAndGrantRole` | 两侧都含 `ENABLE ROW LEVEL SECURITY` / `FORCE ROW LEVEL SECURITY` / `DROP POLICY IF EXISTS` / `CREATE POLICY`；GRANT 目标角色均为 `company_rag_app`（**按 spec §5.2 补充段：不比对 GRANT 文本，只比对角色与"runner 侧含该表表级 GRANT"**） |
| 4–6 | `documentPipelineState_*` | 同 1–3，**但 GRANT 一条按 spec §5.3-4 只断言 runner 侧**（tenant 侧该表无任何 GRANT，属已登记形态差异；照抄"两侧都存在 GRANT"必红） |
| 7 | `ragSessionFeedbackColumn_definitionMatches` | `feedback SMALLINT NOT NULL DEFAULT 0` 两侧都出现（`TenantServiceImpl:234` / `SchemaMigrationConfig:70`）。**（v9）tenant 侧该列在 `CREATE TABLE` 表体内、不在 `ALTER TABLE` 里**，故须走 `CREATE_TABLE_COLUMNS` 的**列定义原文**（不能只取列名集合），两侧按 `ADD_COLUMN_TYPE` 归一化后 `equals`（spec §5.3-3） |
| 8 | `ragSessionFeedbackIndex_knownDifferenceIsDocumented` | **不比对索引列**（spec §5.3-1 的有意差异：runner 侧 `(feedback)`，tenant 侧 `(tenant_id, feedback)`），只断言索引名后缀 `session_feedback` 两侧都在，并把差异原因写进断言消息 |

**每条断言失败消息必须打印 actual / expected 集合差集**（spec R5）。

再改 `docs/known-improvements-inventory.md:54` 的 D2 行：把"三处同步（init.sql / TenantServiceImpl / 存档 V4 SQL）"改为实测口径（4 类 5 处），并注明"机器守卫：`workflow_*` 由 `WorkflowDdlTest:205` 覆盖到 `init.sql`/`V7`；`tool_approval_request` 由 `ToolApprovalDdlConsistencyTest` 覆盖；`answer_eval_result` / `document_pipeline_state` / `rag_session.feedback` 由 `DdlSyncGuardTest` 覆盖**两侧代码副本**，`init.sql` 侧无对应 DDL 故无对象可比"。

```bash
mvn -o -Dmaven.repo.local="$MAVEN_REPO_LOCAL" -pl company-rag-bootstrap \
  test -Dtest=DdlSyncGuardTest -Dsurefire.failIfNoSpecifiedTests=false
```

判据：**8 绿**。第一版若红，先判定是漂移还是解析漏匹配（spec R5），**禁止把断言写松来变绿**。

### Task 6 — 门禁与收尾核对

```bash
export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
bash scripts/verify.sh
echo "VERIFY_RC=$?"
```

判据：`[verify] 门禁通过`、`VERIFY_RC=0`、**未使用 `--no-verify`**。受影响模块应只识别出 `company-rag-bootstrap`（+ 文档改动不进模块列表）。

**零改动面反向核对**（spec V3 / V6）：

```bash
git diff --stat -- sql company-rag-tenant company-rag-common company-rag-document \
  company-rag-agent company-rag-web company-rag-rag company-rag-workflow \
  company-rag-mcp company-rag-mcp-client prometheus-rules.yml scripts .gientech pom.xml
git diff --stat -- \
  company-rag-bootstrap/src/test/java/com/company/rag/bootstrap/SchemaMigrationToolApprovalInterruptTest.java \
  company-rag-bootstrap/src/test/java/com/company/rag/bootstrap/ToolApprovalDdlConsistencyTest.java
```

判据：**两条命令输出都为空**（只有 `company-rag-bootstrap` 的主/测新文件 + `docs/` 两篇 + `known-improvements-inventory.md` 一行出现在 `git status`）。

**骨架纯净度核对**（**v10 订正：两条 grep 都必须先剔除注释行**——v9 把 `information_schema` 列为唯一豁免后，spec §3.1 的类 javadoc 里**必然会写出** `GRANT` / `POLICY` / `CREATE TABLE` / `ADD COLUMN` / `ALTER TABLE` / `CREATE INDEX` 这些词（正是为了声明禁令）以及两处 `information_schema`（豁免说明）。若照 v9 的命令直接 grep，① 会命中 javadoc 的 2 行、② 会命中 3 行（常量行 + javadoc 两行），**门禁必红**；而为凑绿去删 javadoc 又恰好丢掉刚补的豁免契约。故判据只针对**非注释的代码行**——注释里的词是契约说明，不是 DDL 知识。

```bash
F=company-rag-bootstrap/src/main/java/com/company/rag/bootstrap/TenantSchemaMigration.java

# ① DDL 知识词：剔除注释行后必须零命中
grep -nE "GRANT|POLICY|ROW LEVEL SECURITY|CREATE TABLE|ADD COLUMN|CREATE INDEX|ALTER TABLE" "$F" \
  | grep -vE '^[0-9]+:[[:space:]]*(\*|/\*|//)'

# ② information_schema：剔除注释行后必须恰好 1 行，且该行是 TENANT_SCHEMAS_SQL 的取值行
grep -n "information_schema" "$F" \
  | grep -vE '^[0-9]+:[[:space:]]*(\*|/\*|//)'

# ③ 豁免契约说明必须存在（防止为凑绿删掉 javadoc）
grep -q "唯一豁免" "$F" && echo "EXEMPTION_DOC_OK"
```

判据：

- ① **零输出**（非注释代码中不含任何 DDL 知识词）；
- ② **恰好 1 行**，且该行文本含 `SELECT schema_name FROM information_schema.schemata`（即 `TENANT_SCHEMAS_SQL` 的取值行）；命中 2 行以上 ⇒ 骨架自备了枚举 SQL 或混入其他 DDL 知识，判失败；
- ③ 输出 `EXEMPTION_DOC_OK`（spec §3.1 的「唯一豁免（v9）」段仍在）。

> 说明：`grep -vE '^[0-9]+:[[:space:]]*(\*|/\*|//)'` 过滤的是 `grep -n` 输出行号后的注释起始符，因此**保留原始行号**便于定位；`/* ... */` 的中间行以 `*` 开头、单行块注释以 `/*` 开头、行尾注释以 `//` 开头，三类均被剔除。若实施时把 javadoc 写成不以 `*` 开头的风格（不符合本项目 `conventions.md`），该过滤会失效——此时以 ③ 与人工复核为准。

### Task 7 — 回写 spec

1. 按 §0.2 的 5 条订正回写 spec（尤其 §1.2 runner 数量、§4.1 用例 6 的"新语义"标注、§5.2 守卫收窄为"两侧代码副本"）。
2. 按 §0.3 的 N1/N2/N5 回写 spec §3.1 骨架契约（构造参数追加 `JdbcTemplate`、`Result` 返回值、`#9` 的例外处理）。
3. spec 状态由 `DRAFT_FOR_REVIEW` 改为 `v2（已实施 YYYY-MM-DD）`，并在头部登记本轮评审意见处理结果。
4. `deploy-log.md` 按仓内既有格式登记本次提交与推送证据。

---

## 4. 窄验证命令清单（汇总，逐条可复制）

```bash
export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
MV="mvn -o -Dmaven.repo.local=$MAVEN_REPO_LOCAL"

# ① 骨架
$MV -pl company-rag-bootstrap test -Dtest=TenantSchemaMigrationTest -Dsurefire.failIfNoSpecifiedTests=false

# ② 8 个 runner 覆盖（现状快照，Task 3 起必须在每次重构后重跑）
$MV -pl company-rag-bootstrap test -Dtest=SchemaMigrationRunnerCoverageTest -Dsurefire.failIfNoSpecifiedTests=false

# ③ 回归红线（既有 11 个，断言零改动）
$MV -pl company-rag-bootstrap test -Dtest='SchemaMigrationToolApprovalInterruptTest,ToolApprovalDdlConsistencyTest' -Dsurefire.failIfNoSpecifiedTests=false

# ④ D2 守卫
$MV -pl company-rag-bootstrap test -Dtest=DdlSyncGuardTest -Dsurefire.failIfNoSpecifiedTests=false

# ⑤ 整个 bootstrap 模块（不触发任何 *IT）
$MV -pl company-rag-bootstrap test

# ⑥ 门禁
bash scripts/verify.sh
```

**明确不跑**：`mvn test`（全仓）、`-Pintegration-test`、`-Dit.pg=true`、任何 `*IT.java`、`--full`。理由：本轮改动全在 `company-rag-bootstrap`，无跨模块签名变化，且 `*IT` 需要真库/Testcontainers（spec R6 已实测默认构建不触发它们）。

---

## 5. 回滚

本轮**零 SQL、零配置、零跨模块改动**，回滚 = `git revert` 单个提交即可，无数据修复动作。

**但需注意一条**：骨架收敛后，若线上出现"某存量 schema 被 `跳过非法 schema 名` 跳过"的 warn（Task 4 步骤 2 的收紧点），排查入口是 `TenantSchemaMigration.LEGAL_SCHEMA_NAME`，**不是**各 runner。该排查线索须写进 `deploy-log.md` 的提交简述，否则下次排障要重新读一遍骨架。
