# 启动迁移兜底通道的骨架收敛与测试覆盖 — 设计文档 v9

日期：2026-11-30（v2 / v3 / v4 / v5 / v6 / v7 / v8 / v9 同日八轮评审修订；v9 为「照文档实施必红/必假绿」的取证口径订正，无契约改动）
状态：v9（已实施 2026-11-30，验收判据实测结果见 §六 V1 / V2 的回填；实施期发现的两处偏差已在对应判据内显式登记。`deploy-log.md` 的 Git Push #45 记录写作「spec v8」，指的就是本文——登记时本文标题仍为 v8，v9 只是把标题/日期与正文已有的 v9 订正段对齐，无契约改动）
范围：`company-rag-bootstrap` 模块 1 个新增骨架类 + `SchemaMigrationConfig` 收敛 + 2 个新增测试类 + 1 个 D2 同步守卫；**零 DDL 语义改动**
前置取证：本文所有行号均为 2026-11-30 在 `D:/tmp/CompanyRag` 实地核对（v1 记录 HEAD `17b01b4`；v2 复核时 HEAD 为 `c8d5000`，`SchemaMigrationConfig` 仍为 633 行、行号未漂移，基线 `mvn -o -pl company-rag-bootstrap test` 实测 `Tests run: 24` / `BUILD SUCCESS`）

> **v2 修订摘要（评审后）**：v1 存在 6 处契约级矛盾（`run()`/`asRunner()` 并存、`ownerFallback` 语义自相矛盾、日志形态无法"逐项不变"、`name` 参数语义矛盾、汇总日志会多打一条、构造器 8 参数违反 ≤5 约束）与 1 处事实遗漏（枚举阶段失败语义），已全部修正。核心变化：`ownerFallback` 布尔 → `OwnerPolicy` 三态；新增 `EnumerationFailure` 三态；新增 `FailureReporter` / `FatalReporter` 两个日志回调；`Result` 增加 `completed`；4 个开关收进 `record Spec`；`FAIL_FAST`+`DOWNGRADE` 改为构造期拒绝；骨架用例 11 → 19，runner 用例 24 → 26。详见 §九-A。

> **v3 修订摘要（第二轮评审后）**：v2 仍有 3 处严重问题与 6 处警告，本轮全部修正。核心变化：(1) **V0 判据自相矛盾**——§4.3 的 2 个白名单收紧用例在骨架落地前必然红，V0 已改为「22 条行为等价用例先对 v2 跑绿 + 2 条收紧用例随骨架同批提交并转绿」；(2) **#4 的汇总日志会丢一条**——v2 把「存在失败 schema ⇒ throw」放进 `run()` 内部，导致声明方在 `run()` 之后打印的汇总日志永不执行、`completed=true` 也不可观测，现拆为骨架静态 `throwIfFailed(spec, result)` 由声明方在汇总日志之后调用；(3) **#1 的枚举列表日志（`:46`）在 v2 契约下无法保留**，`Result` 已增 `enumerated` / `schemas` / `skipped` 三个字段；(4) `成功 / 跳过` 双计数改用 `Action` 回报 `Outcome{MIGRATED,SKIPPED}` 解决，并登记「DDL 已落地但索引失败」这一窄场景的计数口径回归；(5) 非法名 `log.warn` 迁入骨架会**改变 logger 名**，§4.2 的 appender 方案与 V8 已同步覆盖两个 logger；(6) 订正四处失效引用与计数：`CompanyRagApplication` 的 Flyway exclude 已不存在（改为引用"flyway 依赖已移除"注释）、`buildCreateIndexSql` 内索引实测 **13** 个（v2 写 14、全文件写 16 均误，全文件实为 15 且另 2 处属全文检索段）**（v6 注：本项"订正"是回退，正确值 14 / 16，见 §九-D 严重 2）**、守卫的 `CREATE_TABLE_COLUMNS` 不得用"首个左括号"定位表体、构造期校验点统一到 `Spec` 紧凑构造器；(7) 用例计数改为**可推导口径**：骨架 19 → 21，runner 固定为「8 × 3 = 24」（收紧不另立用例），验收判据 V0–V8 → V0–V9（新增 V9 文档同步）。详见 §九-B。

> **v4 修订摘要（第三轮评审后）**：v3 仍有 3 处严重问题与 6 处警告，本轮全部修正。核心变化：(1) **#1 的「发现 N 个租户 schema」不只是"能否保留"，而是顺序回归**——v3 让声明方在 `run()` 返回后用 `Result.enumerated/schemas` 补打，实际位置漂到全部 DDL 日志之后，而 V8 只判级别/条数/措辞、不判顺序，回归会静默通过验收；现新增第三个回调 `EnumerationReporter`（枚举成功、过滤非法名**之前**调用一次），`Result` 随之删掉 `enumerated` / `schemas`；(2) **§5.2「复用既有正则」会导致守卫假绿**——`ToolApprovalDdlConsistencyTest` 的 `CREATE_INDEX` 正则硬编码了 `tool_approval`，`ADD_COLUMN` 正则要求 `IF NOT EXISTS`（runner `:70` 没有），两侧都匹配为空集合时 `assertEquals(空, 空)` 直接绿；现明确三个模式一律**新写**通用正则，且每个解析器必须带"结果非空"自检；(3) **§5.3 第 1 条自相矛盾**——「比对索引名前缀与列数」在 `feedback` 索引（`(tenant_id, feedback)` vs `(feedback)`）上必然红，与"已知有意差异"定位冲突；现改为**只比索引名、列部分整体不比对**。另修 6 处警告：`#1` 的 `skipped` 计数在索引阶段失败时同样少 1（原登记漏项）、#1/#2 新增的非法名 warn 是第三条日志差异（V8 例外清单补齐）、`Result` 6 组件违反自引用的 ≤5 规则（随 (1) 降到 4 个）、`StartupFailure` 在 v3 拆分后已是死开关且命名误导（**删除**，改由声明方显式调用 `throwIfFailed`）、V1 的「≤300 行」经粗估不可达（改为实测口径 ≤340 并给出行数构成）**（v6 已再次订正为放弃绝对行数，见 §九-D 严重 1）**、§5.3 定稿文案把 `tool_approval_request` 记到 `DdlSyncGuardTest` 名下（实际由既有 `ToolApprovalDdlConsistencyTest` 覆盖）。详见 §九-C。
>
> **v5 修订摘要（第四轮评审后）**：评审复核了全部事实性断言（9 个 runner、白名单 4 处、三开关取值表、计数回归、既有测试行号契约），均与实际代码一致；对 v4 遗留的决策悬挂点与两重差异登记做了收口。核心变化：(1) **拍板 `SchemaFailure.ABORT` 保留**（§2.1 结论段）——它是 #3/#5 的真实取值，且 X1 需要"整轮中断"的可执行断言来锚定后续修复，拆掉它反而让 X1 无从验证；(2) **登记 failureReporter 的 schema 名差异**（§3.1）——#3/#5 现状是"整轮单条、不含 schema 名"、#9 一律 warn，而回调签名自带 schemaName，这三个 runner 的声明方必须显式忽略/处理该参数才能逐字匹配现状；(3) **§4.3 明确收紧是"行为 + 日志"两重差异**，不只新增一条 warn；(4) V8 例外③补充"枚举列表含非法名时的日志顺序属预期新增"（v5 标记）；(5) **§3.1 权衡记录**（建议 1/2）——`EnumerationReporter` 收进 `Spec` 与 `Outcome` 改 `Runnable` 均为候选降噪方案，经评估本轮维持 5 参构造器 + `Outcome` 返回，理由一并留档。另外**撤销一处行号漂移误报**：`wc -l` 实测 `SchemaMigrationConfig` 为 **633** 行、`{@link #isOwnerPrivilegeError}` 在 **`:261`**，与 v4 前置取证一致（read_file 报告的 634 系文件末尾无换行符的统计口径差异）。
>
> **v6 修订摘要（第五轮评审后）**：骨架契约（§2.1 六维度、§2.2 取值表、§3.1 九条硬约束、§4.1/§4.2 用例矩阵）经复核与代码逐格一致，未发现新的契约矛盾；本轮修正的是**验收判据自身会失败或产生假绿/假红**的 4 处严重问题与 8 处警告。核心变化：(1) **V1 的「≤340 行」按 v4 自己的行数分解就不可达**——分解漏了 9 个 runner 的 javadoc（实测 78 行）、#1/#2 的 Action 分支逻辑（约 55 行）与 `tool_approval_request` 的 DDL 文本块（39 行），补回后落在 450–540；且原补救指令（"核对是否把 DDL 常量拆得过碎"）归因错误，实操中最容易凑数的手段恰好是删 runner javadoc 与把 DDL 搬出本类，两者分别丢失运维契约、触碰 §3.2 禁令。V1 已改为「净减少 ≥ 80 行 + 每方法 ≤ 50 行 + 不删 javadoc / DDL 仍在 `SchemaMigrationConfig` 内」三条硬约束（§3.2、V1）。(2) **索引计数 13 / 15 是 `grep "CREATE INDEX IF NOT EXISTS"` 漏掉 `CREATE UNIQUE INDEX` 的产物**，实测 `buildCreateIndexSql` 内 **14** 个、全文件 **16** 个；§5.2 引用的 UNIQUE 索引行号也不是 `:384` 而是 **`:382`**（`:384` 是普通的 `tool_approval_thread`）。这三个数字是守卫覆盖度断言的基数与 V9 的 grep 判据（§5.1、§5.2、§5.3、V9）。(3) **§5.2 对 `document_pipeline_state` 的 GRANT 断言与代码不符**——tenant 侧对该表**没有任何 GRANT**（批量授权在 `createTenantSchema:161-165` 的 schema 级语句里、内联字符串不可反射），runner 侧则有表级 GRANT（`:433`）；照原文写"两侧都存在 GRANT"必红，写"所有 GRANT 角色合法"则在空集合上真空通过。已改为「只断言 runner 侧表级 GRANT 覆盖该表 + 角色白名单，tenant 侧缺省登记为形态差异」（§5.2）。(4) **执行载体 plan 文档仍是 v2 形态**，其 `ownerFallback` 开关表、59 绿、≤300 行之外，含两处**行为改动**（#6–#9 写成 `SWALLOW`、#9 绕过 `ALWAYS_WARN`），照 plan 施工会产出本 spec 判定为"改行为"的结果；已在本节末登记 plan 的作废范围。另修 8 处警告：#3/#5 的 **null schema 名**行为变化未登记（§4.3 补第二条收紧）、§2.1 日志形态表把 #1/#2 误归为"带堆栈 error"（实际 `:93`/`:169` 无 `e`）、V2 的 69 与「`DdlSyncGuardTest` 另计」互斥、V8 的"失败场景不打印汇总日志"对 #6–#9 不成立、§1.1/§5.1 把 `init.sql:267-274` 的内容归属写错（该段讲 `feedback` 与 `eval_regression_report`，`answer_eval_result` 在 `init.sql` 中**零命中**）、§5.2 未定义 runner 侧 DDL 文本的获取方式（`#1` 的 `ADD COLUMN` 内联在 lambda 中无从反射）、#3/#5 的 `failureReporter` 与 `fatalReporter` 必须逐字同文案而 spec 只说了一半、V0 的「22 条 → 24 条」两步口径自身不可取证（取证命令实际输出 24，判据永不成立，已重写为两次均 24）。详见 §九-D。
>
> **v7 修订摘要（第六轮评审后）**：v6 的事实性断言（9 个 runner、白名单 4 处、索引 14/16、基线 24 个测试、日志形态）经复核全部与代码一致，但**骨架契约本身有两处致命缺口**，属"照 spec 写不出可编译可运行的骨架"级别。(1) **严重 1：骨架拿不到 `JdbcTemplate`** —— v6 的 5 参构造器（`spec + action + 三个 reporter`）没有任何数据库入口，而硬约束 1 要求骨架自己执行 `queryForList` 枚举 schema、§4.1 用例 11/14/15/16 又要求桩化 `queryForList`。照 v6 写出的骨架无法枚举。若补成第 6 参则违反 `conventions.md:35`（≤5 参数）。**修法**：三个日志回调收进 `record Reporters`（带两参工厂 `Reporters.of(failure, fatal)`），构造器改为 4 参 `(jdbcTemplate, spec, action, reporters)`，枚举 SQL 提为常量 `TENANT_SCHEMAS_SQL`（§3.1、§4.1 首段、§3.1 示例）。(2) **严重 2：V1 的「每个方法 ≤ 50 行」与 §3.2 自己承认的 55 行 Action 冲突** —— 判据在实施末期必然被迫临时放宽，与 v6 修掉的"≤340 行不可达"同类。**修法**：明确行数口径（lambda 体不计入方法体），并额外约束"单个 lambda 体 ≤ 50 行"，据此要求把 #1/#2 的 `information_schema` 预检查抽成私有方法（§3.2 V1 段）。
>
> 另有 4 处警告与 3 处建议一并收口：**警告 3** #1/#2 的两条 `log.debug`（`:65`、`:141`，v8 订正：v7 误写 `:68`/`:151`）在 V8「全部日志逐项不变」下无任何断言覆盖，已补进 §4.2 的 #1/#2 边界用例；**警告 4** §5.2 的 `ADD_COLUMN` 正则只捕获列名，导致"类型/默认值一致"（§5.3 第 3 条）无法落地、退化为空断言，已给正则补第 2 组并新增 `ADD_COLUMN_TYPE` 归一化规则；**警告 5** `answer_eval_result` 的 tenant 侧唯一 GRANT 是**序列**授权（`TenantServiceImpl:274`），按表名定位的片段提取器捕获不到，已新增 `GRANT_ON_SEQUENCE` 模式（守卫解析模式 3 → 5）；**警告 6** `CREATE_TABLE_COLUMNS` 正则的字符类里含字面 `%s`，与 `String.format` 注入表名冲突，已改为 `Pattern.quote` 拼接并禁止用 `String.format` 渲染。**建议 7** V8 措辞从"全部日志"改为"关键日志"，并写明机器断言范围与人工比对留证的分工；**建议 8** `ListAppender` 必须 `start()`、必须保存并还原 `isAdditive()`，已写进 §4.2；**建议 9** 采纳"回调聚合"方案（即严重 1 的修法），v5 的"5 参卡上限"权衡记录随之作废。
>
> **本设计的判据是「行为等价 + 覆盖增量」**：改造前后每个 runner 实际下发的 SQL 文本、执行粒度（整串 / 逐条 / DML）、失败是否中断其余租户、是否 fail-fast、**权限类异常是否降级、枚举阶段失败是否上抛、失败日志的级别与条数**，逐项不变（共 6 个差异维度 + 3 个日志回调，见 §2.1）。唯一允许的**行为收紧**是 §4.3 登记的两处（白名单覆盖 #1/#2、null 名判定分支），且必须用测试固化。任何"顺手修"（如把整轮 try 改成 per-schema、给 `feedback` 补 `IF NOT EXISTS`）一律进 §8 范围外。
>
> **v8 修订摘要（第七轮评审后）**：v7 的骨架契约（4 参构造器 + `Reporters` 聚合）与事实性断言经复核基本成立，但仍有 **4 处严重问题（照 spec 实施会红、回归或编译失败）与 6 处警告**，本轮全部修正，并顺带修 2 处口径瑕疵。核心变化：(1) **V0 第①步自相矛盾**——§4.2 把「非法名 → 零 DDL」列为第①步的行为等价断言，而 §4.3 与 V0 明确该断言在基线上必然红（#1/#2 现状无白名单）。已把第①步的行为等价断言限定为「#3/#5 非法名」（现状已有白名单、绿），`#1/#2 非法名` 与 `#3/#5 null 名` 一律只在第②步追加（§4.2、§4.3、V0）。(2) **#3/#5 两个 reporter「必须逐字同文案」与现状冲突**——同一段自己承认现状措辞本就不同（"跳过 DDL" vs "迁移失败"），却要求复用同一份文案常量，强制统一必然改掉其中之一、违反 V8「措辞不变」。已改为「两个回调**分别沿用各自原文案**，共同约束只有两条：均不含 schema 名、均恰好 1 条」。(3) **V8 例外清单漏第四项**——收紧二（#3/#5 null 名）把现状 1 条带堆栈 error 变成 1 条 warn 且不再中断整轮，属已批准的级别+措辞双重变化，原「三项且仅此三项」会让人工比对把它判成回归。已补例外④。(4) **plan 未按 v7 同步**——spec 声称「plan 已同步」，但 plan 的 v6 对齐说明仍写 5 参构造器、Task 1 更写成含 `startupFailure`/`ownerFallback` 的 6 参，照 plan 施工直接编译失败。已把 plan 对齐说明与 Task 1 改为 4 参 `(jdbcTemplate, spec, action, reporters)` + `Reporters.of(failure, fatal)`。另修 6 处警告：`#1/#2` 的 DEBUG 日志行号 `:68`/`:151` → **`:65`/`:141`**；§3.2 的预检查描述从 `queryForList + isEmpty()` 订正为 `queryForObject(..., Boolean.class, schemaName)` + `Boolean.TRUE.equals(...)`（行号 `:63-71` → `:55-62`，按原文抽 helper 会改 API 与 null 语义）；`Result` javadoc 声称构造时 `List.copyOf` 但 record 是空体，已补紧凑构造器；`ALWAYS_WARN` 下 `ownerPrivilege` 旗标取值未定义，已钉为恒 `false` 且声明方忽略；§5.2「5 个解析模式」与表格 6 行不符（实为 5 个解析器 + 1 条归一化规则），「三条强制自检」实际只写了一条，已拆清；V2 中「守卫落地后同步 V0 的取证时点」属多余（V0 是 runner 类窄范围取证，不受守卫影响），已删。另有 2 处口径瑕疵：§3.2 的行数估算（500–540）与硬线（≤553）关系未写明；V4 的 `grep` 判据未限定只统计 `Pattern.compile` 字面量行。详见 §九-F。
>
> **（v8 订正）与执行载体 plan 文档的关系**：`docs/superpowers/plans/2026-11-30-schema-migration-runner-test-coverage.md` 的正文主体停在 v2 形态，**其文首「对齐说明」是唯一有效的纠偏层**，正文表格仅作历史留档、不得直接照抄施工。已作废的部分：**#6/#7/#8/#9 的 `SWALLOW`**（plan Task 4 第 4 步）与 **#9 用 `ownerFallback=false` + Action 内 `try/catch` 吞异常**（第 5 步）两处与本 spec §2.2 直接冲突且属行为改动，**该两步作废**，以本 spec §2.2 取值表（#6/#7/#8 = `PROPAGATE`，#9 = `ALWAYS_WARN` + `PROPAGATE`）为唯一依据；plan 中的其余口径数字（骨架 11 例、全模块 59 绿、文件 ≤ 300 行、`grep -c` 期望 0）亦全部以本 spec §六 为准。**（v8 修）「对齐说明」本身此前仍写着两套过时构造器**——B 表写 5 参 `(spec, action, failureReporter, fatalReporter, enumerationReporter)`、Task 1 第 2 步写 6 参 `(jdbcTemplate, name, action, schemaFailure, startupFailure, ownerFallback)`，两者都与 §3.1 的 4 参 `(jdbcTemplate, spec, action, reporters)` 不符，照抄会编译失败或语义错位。**（v8 已落地）** plan 现已同步：文首标题改为「v8 对齐说明」，B/E 表与 Task 1 统一为 4 参 + `Reporters.of(failure, fatal)`，Task 1/3/4 的用例数（21 / 69）、行数判据（`wc -l ≤ 553`）、白名单 `grep` 口径（`Pattern.compile` 计 1、`matches("^[a-zA-Z_` 计 0）、Task 4 第 2–5 步的 `OwnerPolicy`/`EnumerationFailure` 取值、以及 `StartupFailure`/`ownerFallback`/`SWALLOW` 残留段落均已加作废标注。

> **（v9 订正，第八轮评审后）** 本轮修 1 处严重 + 4 处警告，均为「照文档实施必红/必假绿」的口径冲突：
>
> 1. **（严重）plan 的「骨架纯净度」grep 与 spec §3.1 硬约束 1 直接冲突**：plan Task 6 原判据 `grep -E "information_schema|GRANT|POLICY|..."` 要求零命中，而骨架**必须**持有 `TENANT_SCHEMAS_SQL = "SELECT schema_name FROM information_schema.schemata WHERE ..."`（§3.1 枚举唯一来源）。已把 `information_schema` 列为**唯一豁免**：spec §3.1 类 javadoc 补「唯一豁免（v9）」段，plan Task 6 改为两条命令（DDL 知识词零命中 + `information_schema` 恰好 1 行且属该常量），plan Task 2 第 4 条同步改写禁令。**（v10 补）该修法自身又引出一处打架**：javadoc 为声明禁令必然写出这些词与 `information_schema`，直接 grep 会命中 javadoc 行、门禁仍必红。已把两条 grep 全部改为**先剔除注释行**（`grep -vE '^[0-9]+:[[:space:]]*(\*|/\*|//)'`），并新增第三条判据「豁免说明存在」，防止为凑绿删 javadoc；spec §3.1 javadoc 同步加一句自指提醒。
> 2. **plan Task 3 仍用 `Level.OFF` 静音**，与 §4.2 的 `ListAppender` 方案冲突；照此实现 `#3/#5「恰好 1 条 error」`、`#9「非权限类仍 warn」` 等日志断言拿不到事件、一律假红。已在 plan Task 3 开头标注「静音方式作废」并列出四条必落实细节（`start()`、两个 logger、还原 `Level` + `isAdditive()`、断言用 `getLevel()`）。
> 3. **plan Task 5 仍停在 v2 形态**（"新写两个解析器"、8 个用例），未同步 §5.2 的 5 个解析模式 + 1 条归一化规则 + 3 条强制自检，照抄会复现「正则空集合 ⇒ 假绿」。已在 plan Task 5 表格前加「v9 严重订正：已作废」标注并逐项列出作废项，同时把用例 4–6（`document_pipeline_state` 的 GRANT 只比 runner 侧）与用例 7（tenant 侧列定义须走 `CREATE_TABLE_COLUMNS`）按 §5.3 对齐。
> 4. **R1 的覆盖口径自相矛盾**：原写「三个开关的每个取值组合都至少被一个真实 runner 覆盖」，同句又写「18 组中仅 5 组有生产路径、13 组无」。已改为「**每个有生产路径的取值组合**都至少被一个真实 runner 覆盖；其余 13 组由骨架用例按正交语义覆盖」。
> 5. **plan §0.1 的 `isOwnerPrivilegeError` 计数自相矛盾**：写「6 处」却列了 7 个行号，源码实测为 **7 处**调用。已订正为 7 处并注明订正原因。

---

## 一、问题：兜底通道只有 1/9 条路径有守卫

### 1.1 该通道的真实地位

`SchemaMigrationConfig` 类注释（`:18`）自述："本项目未启用 Flyway，本类是存量环境表结构变更的启动兜底通道"。这句话在仓内被多处独立确认，**它不是可有可无的便利代码，而是存量租户唯一的结构落地路径**：

| 证据 | 原文要点 |
|---|---|
| `2026-10-20-document-publish-approval-real-design.md:425` | "Flyway 已被 exclude……给存量租户补结构的**实际生效路径是 `SchemaMigrationConfig` 的启动 `ApplicationRunner`**"（**v3 注**：该句的"exclude"形态已过时，见下条；结论不变） |
| `CompanyRagApplication:27-28` | "表结构变更不经 Flyway：由 SchemaMigrationConfig（启动兜底）与 sql/migrations（DBA 手工）承担，故 flyway 依赖已移除，此处也不再需要 exclude FlywayAutoConfiguration" —— **Flyway 依赖已彻底移除**，`:31-33` 现 exclude 的是 `ContextFunctionCatalogAutoConfiguration` 与 `SecurityAutoConfiguration`，与 Flyway 无关 |
| `SchemaMigrationConfig:527`（`migrateWorkflowTables` 注释） | "本 runner 是存量环境的实际生效路径（Flyway 已 exclude，V6 只是 DBA 手动通道）" |
| `sql/init.sql:267-274` | 该注释段的实际内容是 **`rag_session.feedback`（`:269`）与 `eval_regression_report`（`:272`）**，标注"**仅注释存档，不在此执行**"，实际 DDL 由代码驱动。**（v6 订正）** v5 把本行写成"`answer_eval_result` / `eval_regression_report` 段"属归属错误：`grep -in answer_eval sql/init.sql` **零命中**，`answer_eval_result` 在 `init.sql` 里**完全没有出现**（既无 DDL 也无注释存档）。结论不变（该表同样只有代码驱动这一条路径），但作为"该通道真实地位"的证据必须写准 |
| `docs/known-improvements-inventory.md:54`（D2） | "历史上出现过『部署漂移』（Flyway 被 exclude），虽已用 `SchemaMigrationConfig` 兜底，后续新增列仍需三处同步" |

### 1.2 覆盖缺口的精确形状（订正"0 个测试"的说法）

初判"`SchemaMigrationConfig` 633 行且 0 个测试"**不准确**，实测：

- 该类共 **9 个** `@Bean ApplicationRunner`（不是 10 个）；
- 已有 2 个测试类共 **11 个** `@Test`：
  - `SchemaMigrationToolApprovalInterruptTest`（4 个）：mock `JdbcTemplate`，覆盖 `migrateToolApprovalTable()` 的失败不中断、缺列 fail-fast、非法 schema 跳过、全成功；
  - `ToolApprovalDdlConsistencyTest`（7 个）：文本解析比对 `tool_approval_request` 的双轨 DDL。

真实缺口是**覆盖面**：11 个测试全部集中在 `migrateToolApprovalTable()` 一条路径上。其余 **8 个 runner 零覆盖**：

| # | runner | 行号 | 迁移对象 | 失败语义 | 执行粒度 | 白名单 |
|---|---|---|---|---|---|---|
| 1 | `migrateRagSessionFeedbackColumn` | `:34-106` | `rag_session.feedback` 列 + 索引 | 整轮吞 + per-schema 吞 | 逐条 | **无** |
| 2 | `migrateRagSessionUserIdNotNull` | `:116-182` | `rag_session.user_id` 回填 + `SET NOT NULL` | 整轮吞 + per-schema 吞 | 逐条 | **无** |
| 3 | `migrateAnswerEvalResultTable` | `:189-246` | `answer_eval_result` 表 + RLS + GRANT | **整轮 try，单租户失败连带后续全不迁移** | 整串 | 有 |
| 4 | `migrateToolApprovalTable` | `:266-307` | `tool_approval_request` 表 + 8 列 | per-schema 吞 + **汇总 fail-fast** | 逐条 | 有 |
| 5 | `migrateDocumentPipelineStateTable` | `:393-448` | `document_pipeline_state` 表 + RLS | **整轮 try（同 #3）** | 整串 | 有 |
| 6 | `migrateEvalRegressionReportTable` | `:457-478` | `eval_regression_report` 表 | per-schema 吞（走 `forAllTenantSchemas`） | 整串 | 有 |
| 7 | `migrateVectorStoreDisableRls` | `:494-520` | `vector_store` 关 RLS | per-schema 吞 | 2 条 | 有 |
| 8 | `migrateWorkflowTables` | `:534-554` | `workflow_definition` / `workflow_instance` | per-schema 吞 | 整串 | 有 |
| 9 | `migratePublishStatusBackfill` | `:563-584` | `rag_document.publish_status` 回填（**DML**） | per-schema 吞（一律 warn） | `jdbcTemplate.update` | 有 |

**为什么这 8 个值得单独补测试**：#3 / #5 的"整轮 try"意味着**一个租户 DDL 失败会让其余全部租户静默不迁移**，且启动照常成功。#3 缺表 → 答案评估写入报错；#5 缺表 → 该租户上传文档抛 `relation does not exist` 并留下孤儿 `document` 记录（`:388-390` 注释已自述该后果）。#7 更隐蔽：`vector_store` 的"RLS 启用 + 零策略"会让非特权角色**检索静默返回空**（`:481-491` 注释），本地/CI 用 superuser 连接完全看不出问题。

> 上表"失败语义"列是**简写**，只区分"整轮吞 / per-schema 吞 / fail-fast"。精确的 6 维度取值（含权限类处置、枚举阶段失败、日志形态）见 **§2.2 开关取值表**，实施时以 §2.2 为准。

### 1.3 骨架重复是缺口产生的机制，不是风格问题

9 个 runner 重复抄同一套骨架：`queryForList` 枚举 `tenant_%` → 正则白名单 → per-schema 或整轮 try/catch → `isOwnerPrivilegeError` 降级 → 计数日志。三份直接证据：

1. `forAllTenantSchemas`（`:619-632`）注释自述其目的是"统一收敛『查询 tenant_% schema + 正则白名单校验 + per-schema 防御』样板，供新增迁移 runner 复用"——**收敛意图已存在，但只覆盖 4 个 runner**（#6/#7/#8/#9），#1–#5 各自手抄；
2. 白名单正则 `^[a-zA-Z_][a-zA-Z0-9_]*$` 在文件内出现 4 次：`:201`、`:279`、`:405`、`:626`；
3. **抄漏已发生**：`migrateToolApprovalTable` 在 `:279` 补了 `schemaName == null ||` 判空，`migrateAnswerEvalResultTable:201` 与 `migrateDocumentPipelineStateTable:405` 没有；#1 / #2 干脆整条校验都没有。

即"新增 runner 靠复制粘贴"是缺测试与抄漏的**共同根因**。因此本轮不做"只补测试不动结构"，也不做"只动结构不补测试"。

---

## 二、方案选择

| 方案 | 做法 | 判定 |
|---|---|---|
| A | 抽出**声明式迁移骨架**（枚举 + 白名单 + 失败策略 + 降级 + 执行粒度），`SchemaMigrationConfig` 退化为"注册 9 条迁移声明"，骨架与每条声明各自单测 | **采纳** |
| B | 只补 8 个 runner 的测试，不动结构 | 否 |
| C | 启用 Flyway 取代本通道 | 否 |

**否决 B**：测试能补上，但骨架仍散在 9 处。下一次新增 runner 依然靠复制，"抄漏判空 / 抄漏白名单 / 抄错失败语义"这三类已发生的缺陷一个都没堵住；且 8 个 runner 各写一遍 mock 桩（枚举 + 白名单 + 降级 + 计数），测试代码本身变成第 10 份重复。**B 治症状，不治机制。**

**否决 C**：Flyway 不在用是既有部署形态的既定决策（`CompanyRagApplication:27-28`：flyway 依赖已移除，表结构变更由本类与 `sql/migrations` 承担；production 以非属主的 `company_rag_app` 启动，而 Flyway 需要 schema 级建表权限）。改造要同时动启动配置、`sql/migrations/` 版本语义、DBA 手动通道与 `deploy-log.md` 清单，属架构级变更，且会推翻 D2 已登记的同步模型。不在本轮范围。

### 2.1 骨架必须原样保留的 6 个差异维度（最容易做错的地方）

统一骨架的价值在于**用同一套代码承载这 6 个维度的不同取值**；把它们"顺手统一"就是改行为：

| 维度 | 取值 | 若被统一会怎样 |
|---|---|---|
| **失败是否阻断启动** | 仅 #4 `tool_approval` 抛 `IllegalStateException`（`:299`、`:303`）；其余 8 个吞掉 | 给其余 runner 加 fail-fast → 存量环境因"无表属主权限"这一预期噪音直接起不来 |
| **单租户失败是否中断其余租户** | #1/#2/#6/#7/#8/#9 不中断；**#3/#5 中断**（`try` 在 `for` 外层，`:192`/`:396`） | 把 #3/#5 改成 per-schema 是**修 bug**，属 §8，需独立评审 |
| **权限类异常（`isOwnerPrivilegeError`）处置** | `DOWNGRADE`：#1/#3/#5/#6/#7/#8（降 warn、不计失败）；`STRICT`：**#4 明确不适用降级**（`:260-262` javadoc：降级会导致"列没加上却启动成功"）；`ALWAYS_WARN`：**#9 不做权限判定，任何异常一律 warn**（`:579`） | 给 #4 加降级 → 静默缺列，首次 GRAPH 落单才炸；把 #9 的 `ALWAYS_WARN` 收敛成 `DOWNGRADE` → 非权限类异常从 warn 升为 error，日志级别行为变更 |
| **执行粒度** | 逐条（#1/#2/#4）、整串（#3/#5/#6/#8）、固定 2 条（#7）、DML `update`（#9） | 整串改逐条：整串里前一条失败原本会跳过后续，改后后续照跑，失败面与日志面都变 |
| **迁移后校验** | 仅 #4 有 `assertToolApprovalColumnsPresent`（`:368-382`） | 给其余加校验会引入新的启动失败点 |
| **枚举阶段失败（`queryForList` 自身抛异常）** | `SWALLOW`：#1/#2/#3/#5（外层 try 吞掉，仅日志）；`FAIL_FAST`：**#4**（外层 catch 打日志后包装为 `IllegalStateException` 抛出，`:297-299`）；**`PROPAGATE`：#6/#7/#8/#9**（`forAllTenantSchemas` 调用在 try 之外，异常直接冒泡使启动失败，且无日志） | 把 #6/#7/#8/#9 统一成 `SWALLOW` → 查不到 schema 列表时启动由"失败"变"成功"，迁移整体静默不执行 |

> **第 6 个维度是本次评审新增**：原稿只统计了"循环体内"的失败语义，漏掉了"枚举阶段"这一条。`migrateEvalRegressionReportTable:461`、`migrateVectorStoreDisableRls:498`、`migrateWorkflowTables:538`、`migratePublishStatusBackfill:567` 四处的 `forAllTenantSchemas(...)` 调用**均不在任何 try 内**，`queryForList` 抛异常会一路冒泡让启动失败；而 #1/#2/#3/#5 有外层 try 吞掉。这是 §1「行为等价」判据必须覆盖的真实差异。

**结论**：骨架不是"一套流程"，而是"**一套流程形状 + 6 个差异维度（3 个策略枚举）+ 3 个日志回调**"（回调见 §3.1）。开关取值必须逐条来自上表，禁止默认化。

> **（v5 拍板）`SchemaFailure.ABORT` 在本轮保留，不走"先拆枚举后再拍"的分叉**。理由：(1) X1 明确把"改 #3/#5 为 per-schema"判定为修 bug 而非重构，需独立评审，本轮必须先**钉死现状**才能让后续"修复"被可执行断言约束——若现在拆掉 ABORT，X1 落地时反而没有任何断言证明"现状是整轮中断"；(2) ABORT 是 §2.2 表格 #3/#5 的真实取值，保留它才能维持"开关取值逐条来自上表"的原则，没有它对其他 7 个 runner 无收益（它们都是 CONTINUE）；(3) 实现骨架时 ABORT 的语义即 §3.1 硬约束 2/5，用例 #2/#12/#13/#19 已全覆盖。故 ABORT 非死开关，是承载 X1 现状的正确载体。

**日志不可统一（评审新增）**：9 个 runner 的失败日志形态有 4 类，且措辞差异是**运维契约**，骨架无法也不该内置：

| 类型 | runner | 现状形态 |
|---|---|---|
| 带堆栈 error + schema 名 | 仅 #4 | `log.error("Schema [{}] …失败：{}", schema, e.getMessage(), e)`（`:291`，**带 `e`**） |
| **不带堆栈** error + schema 名（**v6 订正**） | #1/#2 | `:93`、`:169` 是 `log.error("Schema [{}] 的 …迁移失败：{}", schemaName, e.getMessage())`——**第三个参数 `e` 不存在，不打堆栈**。v5 把 #1/#2 与 #4 归为同一类"带堆栈"是错的：照该表实现会给 #1/#2 的 `failureReporter` 传上 `e`，而 V8 只判级别与条数、判不出堆栈差异，这条回归会静默通过。#1/#2 带堆栈的是**整轮兜底**那条（`:102`、`:178`），与 per-schema 这条不是同一条 |
| 整轮单条、**不含 schema 名** | #3/#5 | 外层 catch 打 1 条 `log.error("…表迁移失败：{}", e.getMessage(), e)`（**`:242`/`:444`**；v5 写的 `:239`/`:441` 是 `if (isOwnerPrivilegeError(e))` 判定行，不是日志行。**（v6 注）** 该表下方 §3.1 硬约束 5 的 `#3:237` / `#5:439` 同属该处偏移，指向的是 `try`/`catch` 结构行而非日志行，实施时以 `:240`/`:242` 与 `:442`/`:444` 这四条日志行为准）|
| 带运维指引的 warn | #8 | `log.warn("…需 DBA 以 superuser 执行 V6…")`（`:544`） |
| 一律 warn、不判权限 | #9 | `log.warn("Schema [{}] 的 publish_status 回填跳过：{}", …)`（`:579`） |

因此骨架必须把"失败怎么记日志"作为**注入的回调**，而不是自己打日志（见 §3.1 `FailureReporter` / `FatalReporter`）。

**（v3 补，v4 订正）日志还分「info 类」与「失败类」两组，info 类同样不得统一**：#1 在枚举后额外打 1 条 `log.info("发现 {} 个租户 schema: {}", size, tenantSchemas)`（`:46`，**9 条路径中只有 #1 有**），它需要枚举结果的总数与列表本身。

**（v4 严重订正）这条日志的难点不是"能否拿到数据"，而是"打印顺序"**：v3 让声明方在 `run()` 返回后用 `Result.enumerated/schemas` 补打，实际位置会漂到**全部 DDL 日志之后**——运维读日志会先看到"迁移完成"、再看到"发现 3 个租户 schema"，语义倒置。而 V8 只判"级别、条数与措辞"、**不判顺序**，这条回归会静默通过验收。

修正方案：新增第三个回调 `EnumerationReporter`，骨架在**枚举成功、过滤非法名之前**调用一次。这样 #1 只需在回调里打这一条 info，顺序天然正确；`Result.enumerated` / `Result.schemas` 随之删除（`Result` 顺带从 6 个组件降到 4 个，见 §3.1）。V8 增加"日志顺序"判据（见 §六）。

**（v3 补）logger 名会变，这是可见性差异，必须登记**：非法 schema 名那条 `log.warn("跳过非法 schema 名：{}")` 由骨架统一打印（硬约束 1），其 logger 从 `SchemaMigrationConfig` 变为 `TenantSchemaMigration`。生产 `logging.level.com.company.rag: DEBUG`（`application.yml:315-317`）覆盖两者，级别与内容不变；但① 测试侧的静音与断言必须**同时挂到两个 logger**（§4.2），② V8 的人工比对要按 logger 名对齐，否则会把"换 logger 名"误判成"日志消失"。

### 2.2 9 条迁移的开关取值表（实施时逐行照抄，不得默认化）

下表是 v4 形态：**3 个策略开关**（`StartupFailure` 已删除，见 §九-C 警告 4）。

| # | runner | SchemaFailure | OwnerPolicy | EnumerationFailure |
|---|---|---|---|---|
| 1 | `migrateRagSessionFeedbackColumn` | CONTINUE | DOWNGRADE | SWALLOW |
| 2 | `migrateRagSessionUserIdNotNull` | CONTINUE | DOWNGRADE | SWALLOW |
| 3 | `migrateAnswerEvalResultTable` | **ABORT** | DOWNGRADE | SWALLOW |
| 4 | `migrateToolApprovalTable` | CONTINUE | **STRICT** | **FAIL_FAST** |
| 5 | `migrateDocumentPipelineStateTable` | **ABORT** | DOWNGRADE | SWALLOW |
| 6 | `migrateEvalRegressionReportTable` | CONTINUE | DOWNGRADE | **PROPAGATE** |
| 7 | `migrateVectorStoreDisableRls` | CONTINUE | DOWNGRADE | **PROPAGATE** |
| 8 | `migrateWorkflowTables` | CONTINUE | DOWNGRADE | **PROPAGATE** |
| 9 | `migratePublishStatusBackfill` | CONTINUE | **ALWAYS_WARN** | **PROPAGATE** |

> 该表是 §2.1 六个维度的实例化。**任何一格改动都是行为改动**，须走独立评审（#3/#5 的 `ABORT` → `CONTINUE` 即 §8-X1；#6–#9 的 `PROPAGATE` → `SWALLOW` 会让"查不到 schema 列表"从启动失败变成静默不迁移）。
>
> **（v4）原第 2 列 `StartupFailure` 已删除**。v3 把「存在失败 schema ⇒ throw」从 `run()` 内拆到声明方的 `throwIfFailed(spec, result)` 之后，`StartupFailure` 在 `run()` 里已无任何作用；#4 的枚举失败包装由 `EnumerationFailure.FAIL_FAST` 承担，两者语义完全重复。更危险的是命名误导：读者看到 `StartupFailure.FAIL_FAST` 会以为 `run()` 会因失败 schema 抛异常，而实际不会。因此「是否 fail-fast」在代码中只由两处表达：① `EnumerationFailure.FAIL_FAST`（枚举阶段）；② 声明方是否调用 `throwIfFailed`（失败 schema）。#4 是唯一同时使用 ① 和 ② 的 runner，其余 8 个两者都不用。

---

## 三、骨架契约

### 3.1 新增 `TenantSchemaMigration`

路径：`company-rag-bootstrap/src/main/java/com/company/rag/bootstrap/TenantSchemaMigration.java`

```java
/**
 * 启动期租户 schema 迁移的声明式骨架。
 *
 * <p>只负责「枚举 tenant_% schema → 白名单校验 → 逐 schema 执行 → 按策略处理失败」这段
 * 所有 runner 共用的流程形状；具体 SQL、失败是否阻断、权限类异常如何处置、执行粒度
 * 全部由声明方给出，骨架本身不含任何 DDL 知识，也不内置任何日志措辞。</p>
 *
 * <p><b>唯一豁免（v9）：</b>{@link #TENANT_SCHEMAS_SQL} 中的 {@code information_schema.schemata}
 * 是硬约束 1 指定的枚举唯一来源，属"骨架必须持有"的元数据查询，不计入"DDL 知识"；
 * 除该常量外，骨架内不得出现任何表名、列名、{@code GRANT}、{@code POLICY}、
 * {@code CREATE TABLE}、{@code ADD COLUMN}、{@code ALTER TABLE}、{@code CREATE INDEX}。
 * 纯净度 grep 判据见 plan Task 6（分三条命令：剔除注释行后 DDL 知识词零命中 + 剔除注释行后 {@code information_schema} 恰好 1 行 + 本段豁免说明存在）。
 * <b>注意：本 javadoc 自身必然包含上述禁用词与 {@code information_schema}，故 grep 必须先剔除注释行（{@code ^\s*(\*|/\*|//)}），否则门禁必红。</b></p>
 */
@Slf4j
final class TenantSchemaMigration {

    /** schema 名白名单，收敛自 SchemaMigrationConfig 内 4 处重复正则。 */
    static final Pattern LEGAL_SCHEMA_NAME = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");

    /** 枚举租户 schema 的唯一 SQL（硬约束 1 的唯一来源，声明方不得自备）。 */
    static final String TENANT_SCHEMAS_SQL =
            "SELECT schema_name FROM information_schema.schemata WHERE schema_name LIKE 'tenant_%'";

    /** 单 schema 失败后是否中断其余 schema。 */
    enum SchemaFailure { CONTINUE, ABORT }

    /** 权限类异常（isOwnerPrivilegeError）的处置策略。 */
    enum OwnerPolicy {
        /** 降为 warn 且不计入失败清单（#1/#3/#5/#6/#7/#8）。 */
        DOWNGRADE,
        /** 不降级，按普通失败处理（#4：降级会导致静默缺列）。 */
        STRICT,
        /** 不做权限判定，任何异常一律 warn 且不计入失败（#9）。 */
        ALWAYS_WARN
    }

    /** 枚举阶段（queryForList 自身）失败时的处置。 */
    enum EnumerationFailure {
        /** 吞掉，仅回调 fatalReporter 记录（#1/#2/#3/#5）。 */
        SWALLOW,
        /** 原样向上抛，使启动失败（#6/#7/#8/#9 现状）。 */
        PROPAGATE,
        /** 回调 fatalReporter 后包装为 IllegalStateException 抛出（#4）。 */
        FAIL_FAST
    }

    /**
     * 迁移动作：入参为已通过白名单校验的 schema 名。
     *
     * <p><b>返回 {@link Outcome} 而非 void</b>（v3）：#1/#2 的汇总日志是「成功 {} 个，跳过 {} 个」
     * 两个数（`:99`、`:175`），"跳过"= 列已是目标态、本轮无需 DDL，属 Action 内部语义，
     * 骨架无从推导。Action 用 {@code skipped()} 显式回报跳过，骨架据此派生
     * {@code Result.skipped}；#3–#9 只关心一个总数，统一返回 {@code migrated()} 即可。</p>
     */
    @FunctionalInterface
    interface Action { Outcome apply(String schemaName) throws Exception; }

    /** Action 的回报：本 schema 是「执行了 DDL」还是「因已是目标态而跳过」。 */
    enum Kind { MIGRATED, SKIPPED }

    /** 不可变回报值。 */
    record Outcome(Kind kind) {
        static Outcome migrated() { return new Outcome(Kind.MIGRATED); }
        static Outcome skipped()  { return new Outcome(Kind.SKIPPED); }
    }

    /** 单 schema 失败回调。**除 {@link OwnerPolicy#ALWAYS_WARN} 外**，ownerPrivilege 由骨架判定后传入；
     *  日志措辞与级别由声明方决定。
     *  <p>（v8）{@link OwnerPolicy#ALWAYS_WARN} 下骨架**不做权限判定**，该参数恒传 {@code false}，
     *  声明方必须忽略它（#9 的现状是任何异常一律 warn，不区分是否权限类）。</p> */
    @FunctionalInterface
    interface FailureReporter {
        void onSchemaFailure(String schemaName, Exception error, boolean ownerPrivilege);
    }

    /** 注（v5）：回调签名自带 {@code schemaName}，但现状 #3/#5 的失败日志是「整轮单条、不含
     *  schema 名」（:242/:444，v6 订正，v5 误写 :239/:441）。这两个 runner 的声明方<b>必须忽略该参数</b>才能逐字匹配现状；
     * #9 同理（:579 一律 warn、含 schema 名），实现时按 §2.2 表格逐行照抄，不得默认打印。 */

    /** 枚举阶段失败回调（仅 SWALLOW / FAIL_FAST 会调用；PROPAGATE 不打日志直接抛）。 */
    @FunctionalInterface
    interface FatalReporter { void onEnumerationFailure(Exception error); }

    /**
     * 枚举**成功**回调（v4 新增）：在 queryForList 成功之后、过滤非法名之前调用一次。
     *
     * <p>存在的唯一理由是 #1 的 {@code log.info("发现 {} 个租户 schema: {}", size, list)}
     * （{@code :46}）必须打在**全部 DDL 日志之前**。若改为在 {@code run()} 返回后由声明方补打，
     * 该条会漂到"迁移完成"之后，日志顺序倒置——这是 v3 的严重遗漏。</p>
     */
    @FunctionalInterface
    interface EnumerationReporter { void onEnumerated(List<String> rawSchemas); }

    /**
     * 迁移结果。
     *
     * <ul>
     *   <li>{@code processed}：Action 返回 {@code MIGRATED} 的 schema 数（异常一律不计，含权限类降级）；</li>
     *   <li>{@code skipped}：Action 返回 {@code SKIPPED} 的 schema 数；</li>
     *   <li>{@code failedSchemas}：失败清单（非法名不计入）；</li>
     *   <li>{@code completed=false}：未走完正常流程（枚举阶段失败，或 ABORT 提前中断）。
     *       声明方据此**跳过汇总日志**——现状 #1–#5 的汇总日志在 try 内、失败时不会打印。</li>
     * </ul>
     *
     * <p>（v4）原 {@code enumerated} / {@code schemas} 两个字段已删除：枚举结果改由
     * {@link EnumerationReporter} 回调交回，既保证打印顺序，也让本 record 从 6 个组件降到 4 个，
     * 不再违反本设计自己引用的 {@code conventions.md:35}（≤5 参数）。</p>
     *
     * <p>构造时对 {@code failedSchemas} 做 {@code List.copyOf}，避免声明方误改内部状态
     * （v8：紧凑构造器必须真实存在，否则该 javadoc 是空承诺）。</p>
     */
    record Result(int processed, int skipped, List<String> failedSchemas, boolean completed) {
        Result {
            failedSchemas = List.copyOf(failedSchemas);
        }
    }

    /**
     * 迁移声明：名称 + 3 个策略开关。单独成 record 是为了让构造器参数不超 5 个（conventions.md:35）。
     *
     * <p>（v4）原第 4 个开关 {@code StartupFailure} 已删除：v3 把「存在失败 schema ⇒ throw」拆到
     * 声明方的 {@link #throwIfFailed} 之后，该开关在 {@code run()} 内已无作用，且与
     * {@code EnumerationFailure.FAIL_FAST} 语义重复、命名误导。随之取消的还有 v3 的
     * 「{@code FAIL_FAST} + {@code DOWNGRADE} 构造期拒绝」——该组合已不存在，无需为它设防线。</p>
     */
    record Spec(String name, SchemaFailure schemaFailure,
                OwnerPolicy ownerPolicy, EnumerationFailure enumerationFailure) {}

    /**
     * 三个日志回调的聚合（v7 新增，见 §九-E 严重 1）。
     *
     * <p>打包成 record 不是为"好看"，而是为了给 {@link JdbcTemplate} 腾出构造器槽位：
     * 骨架必须自己执行 {@link #TENANT_SCHEMAS_SQL} 枚举 schema（硬约束 1），而 v6 的 5 参构造器
     * 里没有任何数据库入口——照 v6 写出的骨架根本拿不到连接。把三个回调收进本 record 后，
     * 构造器回到 4 个参数（`jdbcTemplate` + `spec` + `action` + `reporters`），
     * 既补上枚举能力，又仍满足 `conventions.md:35`（≤5 参数）。</p>
     *
     * <p>声明位置：本 record 引用的三个回调接口定义在其后（Java 嵌套类型与声明顺序无关），
     * 实现时若嫌阅读跳跃，可把本 record 移到三个接口之后——不影响任何契约。</p>
     */
    record Reporters(FailureReporter onSchemaFailure,
                     FatalReporter onEnumerationFailure,
                     EnumerationReporter onEnumerated) {

        /** 只有失败回调、无枚举期日志的常见形态（#2–#9 用它，取代 v6 的 4 参便利构造器）。 */
        static Reporters of(FailureReporter onSchemaFailure, FatalReporter onEnumerationFailure) {
            return new Reporters(onSchemaFailure, onEnumerationFailure, raw -> { });
        }
    }

    /**
     * @param jdbcTemplate 枚举 {@link #TENANT_SCHEMAS_SQL} 的唯一入口（v7 新增）
     * @param spec         迁移声明（名称 + 3 个策略开关）
     * @param action       单 schema 动作（回报 MIGRATED / SKIPPED）
     * @param reporters    三个日志回调（失败 / 枚举失败 / 枚举成功）
     */
    TenantSchemaMigration(JdbcTemplate jdbcTemplate, Spec spec, Action action, Reporters reporters)

    /**
     * 执行迁移并返回计数结果；@Bean 方法体内调用它并自行打印「开始执行…」「…迁移完成：…」两条日志。
     *
     * <p>本方法**只**在枚举阶段失败时抛出：{@code PROPAGATE} 原样上抛，{@code FAIL_FAST} 包装为
     * {@code IllegalStateException(name + " 表迁移失败", e)}。「存在失败 schema」的 fail-fast
     * **不在本方法内抛**，改由声明方打完汇总日志后调用 {@link #throwIfFailed} —— 否则现状
     * {@code :295} 的汇总日志会被跳过（见硬约束 4、9）。</p>
     */
    Result run()

    /**
     * 「有失败 schema 即终止启动」的唯一实现，供声明方在**汇总日志之后**调用。
     * 消息逐字沿用 {@code :303-304}：{@code name + " 表迁移存在失败 schema：" + failedSchemas}。
     *
     * <p>做成静态方法而非塞进 {@code run()}：现状顺序是「先打汇总日志（{@code :295-296}）→ 再抛
     * （{@code :301-305}）」，抛点必须在声明方的日志之后，否则日志消失。**这也是 v4 删除
     * {@code StartupFailure} 的原因**：是否 fail-fast 只由"声明方有没有调用本方法"表达。</p>
     */
    static void throwIfFailed(Spec spec, Result result)
}
```

> **为什么把开关收进 `Spec`**：v1 的构造器有 5 个参数（`name` + 4 个开关）+ action + 2 个 reporter = 8 个，直接违反 `conventions.md:35`"单方法参数不超过 5 个"。收进 `Spec` 后构造器 4 个参数（v7：`jdbcTemplate` + `spec` + `action` + `reporters`），9 条迁移的开关取值在代码里呈一张可对照表（与 §2.2 表格一一对应），比 8 个位置参数更不容易抄错。

**为什么返回 `Result` 而不是直接返回 `ApplicationRunner`（`asRunner()` 已从设计中删除）**：9 个 runner 的汇总日志措辞**各不相同**（`"成功 {} 个，跳过 {} 个"` / `"处理 {} 个 schema"` / `"成功 {} 个，失败 {} 个"`），且 #1/#2 的 `skippedCount` 是 Action 内部语义（列已存在才 skip）。骨架若自己打日志，要么统一措辞（改行为），要么再加一个日志模板参数（骨架膨胀）。**日志措辞由 runner 保留，骨架只交回计数**（v4 起枚举期的 info 由 `EnumerationReporter` 在正确时点回调，`skipped` 由 Action 回报，使 #1 的三条 info 都能逐字、按原顺序保留）。故 `@Bean` 方法体形如：

```java
@Bean
public ApplicationRunner migrateEvalRegressionReportTable() {
    return args -> {
        log.info("开始执行 eval_regression_report 表迁移...");
        TenantSchemaMigration.Spec spec = new TenantSchemaMigration.Spec(
                "eval_regression_report",
                TenantSchemaMigration.SchemaFailure.CONTINUE,
                TenantSchemaMigration.OwnerPolicy.DOWNGRADE,
                TenantSchemaMigration.EnumerationFailure.PROPAGATE);
        TenantSchemaMigration.Result r = new TenantSchemaMigration(
                jdbcTemplate,                          // v7：枚举入口，硬约束 1 的唯一来源
                spec,
                schema -> { jdbcTemplate.execute(EvalRegressionReportDdl.build(schema));
                            return TenantSchemaMigration.Outcome.migrated(); },
                TenantSchemaMigration.Reporters.of(
                        (schema, e, owner) -> { if (owner) log.warn("...", schema, e.getMessage());
                                                else log.error("...", schema, e.getMessage()); },
                        e -> log.error("eval_regression_report 表迁移失败：{}", e.getMessage(), e))
        ).run();
        log.info("eval_regression_report 表迁移完成：处理 {} 个 schema", r.processed());
    };
}
```

> 上面把 Action 省略为单行；`jdbcTemplate.execute` 无返回值，故需显式 `return Outcome.migrated()`。示例里的枚举类型写全了限定名：`TenantSchemaMigration` 是包私有类、三个策略枚举是它的嵌套类型，跨文件引用要么写全限定名要么静态导入（建议**静态导入三个策略枚举**，`Spec` 处仍写 `TenantSchemaMigration.Spec`，保持 §2.2 表格的可对照性）。
>
> **（v7 重写）`EnumerationReporter` 的传法**：只有 #1 需要它（`rawSchemas -> log.info("发现 {} 个租户 schema: {}", rawSchemas.size(), rawSchemas)`），其余 8 处用 `Reporters.of(failure, fatal)` 这个两参工厂，内部补 `raw -> { }`。#1 则直接 `new Reporters(failure, fatal, enumeration)` 三参构造。这样 8 处不出现空 lambda 噪音，构造器也稳定在 4 个参数。
>
> **（v7 取代 v5 权衡记录）** v5/v6 曾把 `EnumerationReporter` 单独作为第 5 个构造器参数（"正好卡在 ≤5 上限"）。该方案在 v7 被否决——**它没有给 `JdbcTemplate` 留位置，骨架因此无法枚举 schema**（§九-E 严重 1）。现改为三个回调收进 `Reporters`，构造器 4 参、枚举能力补齐，`Spec` 仍只承载策略开关，§2.2 表格与 `Spec` 的一一对照性不受影响。至于 `Outcome` 对 #3–#9 恒为 `MIGRATED` 的噪音：若改为 `Runnable` 形态会打破"统一流程接口"的可对照价值，**维持 `Outcome` 返回**（统一接口优先于减少一处回报噪音）。
>
> 该 runner 是 #6–#9 形态（`PROPAGATE`、汇总日志在 try 外）→ 汇总日志无条件打印。#1–#5 的汇总日志在 try 内、失败时不打印，故写法为 `if (r.completed()) { log.info(...); }`（见硬约束 9）。#4 额外在汇总日志之后调用 `TenantSchemaMigration.throwIfFailed(spec, r)`。

**骨架内部必须实现的 9 条硬约束**：

1. **枚举与校验只此一份**：`queryForList("SELECT schema_name FROM information_schema.schemata WHERE schema_name LIKE 'tenant_%'", String.class)` 与 `LEGAL_SCHEMA_NAME` 判空 + 判正则，非法名 `log.warn("跳过非法 schema 名：{}")` 后 `continue`，**不计入失败集合**（沿用 `:279-282` 与既有测试 `SchemaMigrationToolApprovalInterruptTest:115-127` 确立的语义）。**枚举成功后、过滤非法名之前，必须调用 `enumerationReporter.onEnumerated(rawSchemas)` 一次**（v4），入参为未过滤的原始列表——#1 的 `:46` 那条 info 打在过滤之前，且必须早于任何 DDL 日志。
2. **`SchemaFailure.ABORT` 必须真的中断**：用带标签的 break 或提前 return 实现，且**已失败的 schema 仍要计入失败统计**，日志计数不得虚高。
3. **`OwnerPolicy.DOWNGRADE` 下权限类异常不计入 `failedSchemas`**（与 §2.1 一致，也与现状 `#1:88-94` 一致：降级后既不中断也不抛、更不记失败）。`OwnerPolicy.STRICT` 下权限类异常按普通失败计入。`OwnerPolicy.ALWAYS_WARN` 下**不做权限判定**（不调用 `isOwnerPrivilegeError`），一律 warn 且一律不计入失败（现状 `#9:579`）；**该策略下传给 `failureReporter` 的 `ownerPrivilege` 恒为 `false`**（v8 钉死，避免"未定义取值"被实现成随机判定），声明方按 #9 的写法忽略该参数、无条件打 warn。
   > 原稿此处写作"`ownerFallback` 只影响日志级别，不影响是否计入失败"，与 §4.1 用例 6/11（v2 中为 6/13）的"不计入失败"直接冲突。现按 #1/#9 的实际代码行为统一为**不计入**，并把"是否判定权限"从布尔升级为三态枚举，`STRICT` 承担"必须计入"的语义。
4. **两处 fail-fast 的抛点必须分开**（v3 重写，v2 的写法会吞掉 #4 的汇总日志）：
   - **枚举阶段失败**：在 `run()` 内抛，`throw new IllegalStateException(spec.name() + " 表迁移失败", e)`。与现状一致——`run()` 内的 `log.error("tool_approval_request 表迁移失败：{}", …, e)`（`:298`）先打，随后 `:299` 抛，此时**没有**汇总日志。
   - **存在失败 schema**：**不在 `run()` 内抛**，由声明方打完汇总日志（`:295-296`）后调用 `throwIfFailed(spec, result)`，消息 `spec.name() + " 表迁移存在失败 schema：" + failedSchemas`。
   
   **两条消息模板不同，不得合并**（既有测试断言 `thrown.getMessage().contains("tenant_bad")`，见 `SchemaMigrationToolApprovalInterruptTest:95`、`:109`）。`spec.name()` 因此**同时用于日志与异常消息**，javadoc 不得再写"仅用于日志"。
5. **`ABORT` 优先于权限类降级**：`ABORT` 模式下，**无论异常是否权限类，都必须立即停止遍历**（现状 `#3:237` / `#5:439` 的 `catch` 在 `for` 外层，任何异常都终止整轮）。权限类判定在此只决定**日志级别**与**是否计入 `failedSchemas`**，不得让"权限类 → 不计失败"顺带变成"权限类 → 继续下一个 schema"，那会把 `#3`/`#5` 从"整轮中断"悄悄改成"逐租户继续"，属 spec X1 的行为改动。
6. **`processed` / `skipped` 只统计 Action 正常返回的 schema**，按 `Outcome.kind()` 分别计入；异常（含权限类降级）一律两者都不计。理由：现状 `#3` 的 `migratedCount` 仅在 `execute` 成功后 `++`（`:234`），若骨架把"降级为 warn 的失败"也算 processed，汇总日志数字会变大，破坏"日志逐项不变"。
   > **一处必须登记的数字回归（v4 订正为两项）**：现状 #1 里 `migratedCount++`（`:76`）与 `skippedCount++`（`:66`）**都发生在 `CREATE INDEX`（`:85`）之前**，索引抛异常不会把它们减回去；骨架下 Action 整体抛异常 ⇒ `processed` 与 `skipped` **都不计** ⇒ 该场景汇总的两个数各比现状少 1。这是"DDL 已落地但索引失败"这一窄场景下的计数口径差异，不是行为差异（DDL 下发序列完全一致）。v3 只登记了 `processed` 一项，漏了 `skipped`。实施时必须：① 在 §4.2 加一条用例钉住"骨架下该场景 `processed=0` 且 `skipped=0`"；② 在测试类 javadoc 与本节登记为**已知有意差异**，不得为了让数字对齐而把计数挪进 Action 中途（那会让骨架持有 DDL 中间态）。
7. **（v4 重写）不再有「非法开关组合」需拒绝**：v3 的 `FAIL_FAST` + `DOWNGRADE` 组合随 `StartupFailure` 一并删除，`Spec` 紧凑构造器因此**不做任何校验**，保持为纯数据载体。原先那条 `IllegalArgumentException` 及其用例一并移除，编号 17 改由 `enumerationReporter_calledBeforeAnyActionWithRawList` 使用——为不存在的组合保留防线只会让后来者以为该组合仍然可能。
8. **三个日志回调必须被调用、且只被调用一次**：`enumerationReporter` 在枚举成功后、过滤非法名之前调用一次（枚举失败时不调用，因为拿不到列表）；`failureReporter` 对每个失败 schema 调用一次（`ABORT` 中断时也只对中断那一个调用一次）；`fatalReporter` 在 `SWALLOW` / `FAIL_FAST` 下调用一次，`PROPAGATE` 下**不调用**（现状 #6–#9 枚举失败无任何日志，异常直接冒泡）。骨架自身**不得**再打任何 error/warn 日志，唯一例外是非法 schema 名那条 `log.warn`（硬约束 1，9 条路径现状一致；其 logger 名变化见 §2.1 末段）。
   > **（v6 警告 7，v8 订正）`#3 / #5` 的 `failureReporter` 与 `fatalReporter` 各自沿用现状原文案，不要求同文案**。现状两条是**两句话、两个级别**：`:240` `log.warn("answer_eval_result 表迁移跳过 DDL（无表属主权限，结构已由迁移/部署方建好）：{}", …)` 与 `:242` `log.error("answer_eval_result 表迁移失败：{}", …, e)`（#5 对应 `:442`/`:444`）。v6/v7 曾要求「两个回调复用同一份文案常量」，但同一段又承认措辞本就不同——一份常量无法承载两句不同文案，强制统一必然改掉"跳过 DDL"或"迁移失败"之一，直接违反 V8「措辞不变」。**正确约束只有两条**：① 两个回调**分别逐字沿用**各自现状文案（含 `{}` 占位符个数与是否带 `e`：`:242`/`:444` 带堆栈，`:240`/`:442` 不带）；② 两条日志都**不含 schema 名**、每次失败**恰好 1 条**。该约束已纳入 §4.2 的 #3/#5 断言（"失败日志恰好 1 条、不含 schema 名"）。
9. **`Result.completed` 必须如实反映"走完正常流程"**：
   - 枚举阶段失败（`SWALLOW` / `FAIL_FAST`）⇒ `completed=false`；
   - `ABORT` 提前中断 ⇒ `completed=false`；
   - 正常走完（含全部 schema 都失败但 `CONTINUE`；含 #4 有失败 schema —— 此时 `run()` 正常返回，抛点在其后的 `throwIfFailed`）⇒ `completed=true`。

   理由：现状 #1/#2/#3/#4/#5 的汇总日志写在 `try` 内（`:99`、`:175`、`:236`、`:295`、`:438`），一旦外层 catch 命中（枚举失败）或 `ABORT` 提前跳出，**汇总日志根本不打印**；而 #4 的"有失败 schema"是在汇总日志之后才抛（`:295` → `:303`），故此时 `completed=true` 且汇总日志照打。若骨架只返回计数、声明方无条件打汇总日志，失败场景会多出一条"成功 0 个"的日志——这正是"日志逐项不变"判据下的回归。

### 3.2 `SchemaMigrationConfig` 收敛后的形态

9 个 `@Bean` **方法名与签名逐字不变**（`migrateRagSessionFeedbackColumn()` 等），原因：

- `ToolApprovalDdlConsistencyTest:159-163` 反射调用私有方法 `toolApprovalMigrationStatements`，方法名是契约；
- `SchemaMigrationToolApprovalInterruptTest:85` 等 4 处按 `config.migrateXxx().run(null)` 调用；
- Spring Bean 名 = 方法名，改名会影响 `application.yml` 侧任何按 Bean 名的引用与既有排障文档。

每个 `@Bean` 收敛成"构造声明 + `... .run()` + 原有汇总日志"，DDL 文本块原样保留（**禁止把 DDL 挪进骨架**，骨架含 DDL 就变成第 4 份 DDL 源）。**日志条数按 runner 各自保留原样**：#2–#9 是「开始 + 汇总」两条；#1 额外保留 `:46` 的「发现 N 个租户 schema」，由 `EnumerationReporter` 在枚举后立即打印（v4，顺序与现状一致）。

**行数目标（v6 重做，取代 v4 的「≤ 340 行」）**：v4 给出的粗估约 320–340 行**漏了三项**，按其自身分解就已不可达——(a) 9 个 runner 的 javadoc 共 **78 行**（实测 `:27-32`、`:108-114`、`:184-187`、`:248-264`、`:384-391`、`:450-455`、`:480-492`、`:522-532`、`:556-561` 各为 6/7/4/17/8/6/13/11/6 行），这些注释含 #7「RLS 静默返空」、#8「DBA 以 superuser 执行 V6」等运维契约，**不得为凑行数删除**；(b) #1/#2 的 Action 分支逻辑约 **55 行**（`:54-85`、`:132-161` 的 `information_schema` 预检查 + 索引下发 + 计数），必须留在 Action 内；(c) `tool_approval_request` 的 DDL 文本块 **39 行**——§3.2 只说"把文本块换成常量引用"，常量仍在同一文件，v4 的"两个 DDL 常量约 60 行"预算并未包含它。补回后为 180+40+60+30+78+55+39+5 ≈ **490 行**；逐 runner 逐行估算落在 **500–540**（简单 runner 净省 7–9 行，#3/#5 因 DDL 只是搬家几乎不省，且每个 runner 会**新增**约 13 行 `Spec` 构造 + 三个 reporter 回调，抵消掉删掉的枚举/白名单/try-catch）。

因此本轮**不再以绝对行数作为判据**（绝对值会诱导删注释、搬 DDL 这两种有害凑数）。V1 改为三条可执行且互不替代的硬约束：① 相对现状**净减少 ≥ 80 行**（`wc -l` 与 633 行比对，即 **≤ 553 行为验收硬线**）；② **每个方法 ≤ 50 行**（`conventions.md:34`，这是真正有约束力的一条）；③ **不删除任何 runner 的 javadoc、DDL 文本仍在 `SchemaMigrationConfig` 内**（触碰 §3.2 禁令即判失败）。实施后以 `wc -l` 实测回填真实值。**（v8 补）上面「逐 runner 逐行估算落在 500–540」只是估算区间，不是判据**：500–540 与硬线 553 不冲突（估算区间整体落在硬线内），但两者口径不同——**达标只认 ① 的 `wc -l ≤ 553`**，落在 500–540 属预期、落在 541–553 也算通过，**只有 > 553 才判失败**；也不得为了"落进 500–540"去删注释或搬 DDL。

> **（v7 严重 2）② 必须带口径，否则与本节自己承认的 55 行 Action 直接冲突**。本节上一段写明 #1/#2 的 Action 分支逻辑约 **55 行**（`:54-85`、`:132-161`）**必须留在 Action 内**，而改造后 `migrateRagSessionFeedbackColumn()` 的方法体 = `Spec` 构造 + 该 Action lambda + reporter + 汇总日志，必然 > 50 行。若把 lambda 体计入方法行数，② 在实施末期必然被迫临时放宽；若不计入，② 对最复杂的两个方法失去约束力——这与 v6 修掉的"≤340 行不可达"是同一类"判据自身会失败"的缺陷。**口径定为**：
>
> - 行数按**方法声明体**（`{` 到配对 `}`）统计，**lambda / 匿名类的体内行不计入**（它们不是方法，是表达式）。这与 `conventions.md:34` 的立法意图一致（约束的是"方法有多长"，不是"表达式有多长"）；
> - 但为防止用 lambda 藏行数，**额外加一条**：单个 lambda 体 ≤ 50 行。#1/#2 的 Action 恰好 55 行，**超出 5 行**，故实施时**必须**把其中的 `information_schema` 预检查抽成 `private boolean feedbackColumnExists(String schema)` / `private boolean userIdIsNotNull(String schema)`（各约 8–10 行），Action 降到 ~45 行，两个方法体也随之降到 50 行以内；
> - 该抽取**不新增 DDL 源、不改 SQL**（预检查是 `jdbcTemplate.queryForObject(sql, Boolean.class, schemaName)` 后按 `columnExists != null && columnExists`（#1，`:55-62`）/ `Boolean.TRUE.equals(isNotNull)`（#2，`:133-141`）判断，**原样搬入**，不得改写成 `queryForList` + `isEmpty()`——那会同时改 API 与结果语义。**两者的"查不到"语义并不相同，抽取时不得统一**：#1 的 SQL 是 `SELECT EXISTS (...)`，恒返回一行，列不存在时得到 `false`（`null` 分支实际不可达，保留它只是照抄现状）；#2 的 SQL 是 `SELECT is_nullable = 'NO' FROM information_schema.columns WHERE ...`，**列不存在时是零行**，`queryForObject` 会抛 `EmptyResultDataAccessException`——现状 #2 在 `rag_session` 表存在但 `user_id` 列缺失时会**中断该 schema 的迁移、其余 schema 继续执行**（该查询位于 per-schema `try` 内，异常被 catch 后只跳过当前 schema，`SchemaMigrationConfig:163-172`，`:171` 注释即"继续处理下一个 schema"，与 §2.1 把 #2 定为 `CONTINUE` 一致），这是既有行为，本轮**不修**（不得顺手改成 `EXISTS`，否则超出"行为等价"范围）；
> - 若实施后发现仍超限，**允许再拆一个 `private` 辅助方法**，但禁止把 DDL 文本块移出本文件（§3.2）。

**为达成 V1 允许的提取（评审 W4 补）**：DDL 文本可提取为 `SchemaMigrationConfig` 内的 `private static final String ANSWER_EVAL_RESULT_DDL` / `DOCUMENT_PIPELINE_STATE_DDL` 常量（约占原 bean 方法 26–28 行），`@Bean` 方法内只剩 `String.format(常量, schema)`。这**不是**新建 `*Ddl` 类，不触碰 §8-X3，也不引入第 4 份 DDL 源——常量仍在 `SchemaMigrationConfig` 内、仍是唯一副本。`toolApprovalMigrationStatements(String)` 因被 `ToolApprovalDdlConsistencyTest` 反射依赖，**保持方法形态不变**，只把其中的文本块换成常量引用。**（v6 补）该常量提取同时是 §5.2 守卫的前置依赖**，见 §5.2「runner 侧 DDL 文本的获取方式」。

**两个私有辅助方法的归属**：
- `isOwnerPrivilegeError(Exception)`（`:595-611`）**移入 `TenantSchemaMigration`**（`private static`）。理由：`OwnerPolicy` 判定发生在骨架内，留在 Config 会迫使骨架持有一个函数式参数，反而更绕。移入后 Config 侧不再需要它；`SchemaMigrationToolApprovalInterruptTest` 未反射该方法，无兼容风险。**注意**：`:261` 的 javadoc 用 `{@link #isOwnerPrivilegeError}` 引用它，方法移走后该 link 会编译告警，必须同步改写为文字说明（v4 补充）。
- `forAllTenantSchemas(Consumer)`（`:619-632`）**删除**（V5）。其"枚举 + 白名单"职责已由骨架硬约束 1 吸收；4 个调用方（#6/#7/#8/#9）改为 `new TenantSchemaMigration(...).run()`。

### 3.3 执行粒度用「声明方的 Action」表达，骨架不分支

整串 / 逐条 / 2 条 / DML 四种粒度，全部由 `Action` 内部决定（整串就是一次 `jdbcTemplate.execute(ddl)`，逐条就循环 execute 语句列表，DML 就 `jdbcTemplate.update`）。骨架只提供"枚举 + 校验 + 失败处理"，**不感知 SQL 形态**。这是避免骨架膨胀成 `if (mode == ...)` 大杂烩的关键。

**#1 / #2 的 Action 需回报 `Outcome`**：两者本就在循环内查 `information_schema.columns` 判断列/约束是否已是目标态（`:55-62`、`:133-141`），改造后把该判断的分支结果直接 `return Outcome.skipped()` / `return Outcome.migrated()`，无需额外查询、也不改变下发的 SQL。#3–#9 的 Action 统一 `return Outcome.migrated()`（它们只汇总一个总数，`skipped` 恒为 0，与现状日志一致）。

---

## 四、测试设计

### 4.1 新增 `TenantSchemaMigrationTest`（骨架自身）

路径：`company-rag-bootstrap/src/test/java/com/company/rag/bootstrap/TenantSchemaMigrationTest.java`，纯 Mockito（`mock(JdbcTemplate.class)`），**不加载 Spring context**。

> **（v7 严重 1 的连带修订）** 骨架构造器现为 `new TenantSchemaMigration(jdbcTemplate, spec, action, reporters)`，其中 `jdbcTemplate` 既是骨架枚举 schema 的唯一入口，也是 21 条用例里 `queryForList` 桩化的对象。用例 11 的"捕获 `queryForList` 的 SQL"、用例 14/15/16 的"让 `queryForList` 抛异常"因此都能直接落在同一个 mock 上，无需额外注入点。三个日志回调通过 `Reporters.of(failure, fatal)` 或 `new Reporters(failure, fatal, enumeration)` 传入。

| # | 用例 | 断言 | 场景 |
|---|---|---|---|
| 1 | `continue_firstSchemaFails_stillVisitsRemainingSchemas` | 第 1 个 schema 的 Action 抛异常，第 2、3 个仍被调用（`verify(action, times(2))`） | 正常/容错 |
| 2 | `abort_firstSchemaFails_stopsBeforeRemainingSchemas` | `ABORT` 下第 2、3 个**不被调用**，且失败数记为 1 | 边界 |
| 3 | `throwIfFailed_messageCarriesSpecNameAndFailedSchema` | 直接构造带失败项的 `Result` 调 `TenantSchemaMigration.throwIfFailed(spec, r)` ⇒ 抛 `IllegalStateException`，消息同时含 `spec.name()` 与失败 schema 名；`Result` 无失败项时不抛（钉硬约束 4 后半段与 `:303-304` 措辞） | 异常 |
| 4 | `swallow_failuresDoNotThrow` | 有失败也不抛 | 正常 |
| 5 | `illegalSchemaName_neverReachesActionAndIsNotCountedAsFailure` | `tenant_bad; DROP TABLE x`、`null` 均不进 Action、不计失败、不抛 | 异常/安全 |
| 6 | `ownerPolicyDowngrade_excludesFromFailedAndReportsOwnerFlag` | `DOWNGRADE` + 权限类异常 ⇒ `failedSchemas` 为空、`failureReporter` 收到 `ownerPrivilege=true`、不抛 | 边界 |
| 7 | `ownerPolicyStrict_countsOwnerErrorAsFailure` | `STRICT` + 权限类异常 ⇒ 计入 `failedSchemas`、`failureReporter` 收到 `ownerPrivilege=true`（#4 语义） | 边界 |
| 8 | `ownerPolicyAlwaysWarn_treatsEveryErrorAsWarnAndNeverFails` | `ALWAYS_WARN` + **非权限类**异常 ⇒ 不计失败、`ownerPrivilege=false`、不抛（钉 #9） | 边界 |
| 9 | `nonOwnerError_underStrict_isCountedAndThrowIfFailedThrows` | `STRICT` + **非权限类**异常 ⇒ 计入 `failedSchemas`、`ownerPrivilege=false`、`run()` 不抛；随后 `throwIfFailed` 抛（v4：原用例钉的是已删除的 `StartupFailure.FAIL_FAST`，改为钉"非权限类异常同样计入失败"这一 `STRICT` 与 `DOWNGRADE` 的分界） | 异常 |
| 10 | `noTenantSchema_isNoOpAndDoesNotThrow` | 枚举返回空列表 | 边界 |
| 11 | `schemaQuery_usesInformationSchemaSchemataWithTenantPrefix` | 捕获 `queryForList` 的 SQL，断言含 `information_schema.schemata` 且含 `tenant_%` 两段（不比对整串，避免格式微调假红） | 边界 |
| 12 | `abortWithSwallow_stopsButDoesNotThrow` | `ABORT` + `SWALLOW` ⇒ 只访问第 1 个 schema、不抛、失败清单含 1 项（钉 §2.1 两开关正交） | 边界 |
| 13 | `abortWithOwnerDowngrade_stopsTraversalDespiteNotCountedAsFailure` | `ABORT` + `DOWNGRADE` + 权限类异常 ⇒ **仍只访问第 1 个 schema**、失败清单为空、`processed` 为 0、不抛（钉硬约束 5） | 异常 |
| 14 | `enumerationFailure_propagate_rethrowsWithoutReporting` | `PROPAGATE` + `queryForList` 抛异常 ⇒ 异常原样冒出、`fatalReporter` **未被调用**、Action 零调用（钉 #6–#9 现状） | 异常 |
| 15 | `enumerationFailure_swallow_reportsAndReturnsEmptyResult` | `SWALLOW` + `queryForList` 抛异常 ⇒ 不抛、`fatalReporter` 调用一次、`Result` 为 `processed=0 / skipped=0 / failedSchemas 空 / completed=false`（`completed=false` 钉 #1/#2/#3/#5 现状；不比对整个 record，避免字段增减造成假红） | 异常 |
| 16 | `enumerationFailure_failFast_reportsThenWrapsInIllegalState` | `FAIL_FAST` + `queryForList` 抛异常 ⇒ 抛 `IllegalStateException`、消息含 `name` 与 `"表迁移失败"`、cause 为原异常（钉 #4 现状） | 异常 |
| 17 | `enumerationReporter_calledBeforeAnyActionWithRawList` | 枚举返回 3 个名字（含 1 个非法名）⇒ `enumerationReporter` 被调用**一次**、入参为**未过滤的 3 个名字**，且其调用发生在 Action **任何一次**调用之前（用 `InOrder` 验证；钉硬约束 1 的 v4 新增部分，保证 `:46` 那条 info 顺序正确） | 边界 |
| 18 | `failureReporter_calledExactlyOncePerFailedSchema` | `CONTINUE` + 3 个 schema 全失败 ⇒ `failureReporter` 被调用 3 次；`ABORT` + 3 个全失败 ⇒ 只调用 1 次（钉硬约束 8） | 边界 |
| 19 | `abort_reportsCompletedFalse` | `ABORT` + 第 1 个 schema 失败 ⇒ `completed=false`；`CONTINUE` + 全部失败 ⇒ `completed=true`（钉硬约束 9，保证 #3/#5 不多打汇总日志） | 边界 |

用例 6/7/8 是本轮**最容易写错**的一组：原稿把"权限类是否算失败"混在布尔 `ownerFallback` 里，导致 §3.1 与 §4.1 互相矛盾。现拆成三态 `OwnerPolicy` 后，三条用例各自对应一条真实 runner（#1 / #4 / #9），语义有代码依据、不再是发明。

用例 13（`abortWithOwnerDowngrade_stopsTraversalDespiteNotCountedAsFailure`）钉 §3.1 硬约束 5：`ABORT` + `DOWNGRADE` + 权限类异常 ⇒ **Action 只被调用 1 次**（遍历仍中断）、`failedSchemas` 为空、`processed()==0`、不抛。若骨架实现成"权限类不计失败 ⇒ 也不算中断"，`#3`/`#5` 会从"整轮中断"漂移成"逐租户继续"，正是 §8-X1 禁止顺手改的行为。

用例 14/15/16 是评审新增：原稿完全没有覆盖"枚举阶段失败"，而这是 §2.1 第 6 维度，且 #6–#9 与 #1–#5 现状不同（前者抛、后者吞）。

用例 17 是 v4 新增（已在主表内，`enumerationReporter_calledBeforeAnyActionWithRawList`）；用例 20/21 单独列出，对应 §3.1 为"日志逐项不变"新增的契约：

| # | 用例 | 断言 | 场景 |
|---|---|---|---|
| 20 | `enumerationFailure_neverCallsEnumerationReporter` | `SWALLOW` / `FAIL_FAST` / `PROPAGATE` 三种取值下 `queryForList` 均抛异常 ⇒ `enumerationReporter` **零调用**（拿不到列表就不该回调），`fatalReporter` 的调用次数仍按 §3.1 硬约束 8 分别 1 / 1 / 0（v4：v3 的 `Result.enumerated()/schemas()` 断言随字段删除而失效，改为钉"枚举失败不回调"这一新边界） | 异常 |
| 21 | `processedAndSkipped_areCountedFromActionOutcome` | Action 对 3 个 schema 依次返回 `migrated/skipped/抛异常` ⇒ `processed==1`、`skipped==1`、`failedSchemas` 含第 3 个；再加一条"Action 中途抛异常 ⇒ processed 与 skipped 均不计"以钉 §3.1 硬约束 6 的登记口径（v4 补 skipped 一侧） | 边界 |

> **用例总数**：§4.1 仍为 **21 条**。用例 17 原为 v3 的「构造期拒绝非法组合」，随 `StartupFailure` 删除而失效，位置由 v4 的 `enumerationReporter_calledBeforeAnyActionWithRawList` 顶替；用例 9 与 20 内容重写。数量不变，V2 的期望值 69 = 24 + 21 + 24 无需调整。

### 4.2 新增 `SchemaMigrationRunnerCoverageTest`（8 个未覆盖 runner）

路径：`company-rag-bootstrap/src/test/java/com/company/rag/bootstrap/SchemaMigrationRunnerCoverageTest.java`，沿用 `SchemaMigrationToolApprovalInterruptTest` 已验证可行的模式：`mock(JdbcTemplate.class)` + `new SchemaMigrationConfig(jdbcTemplate)` + logback 级别复位并在 `@AfterEach` 还原（`:47-51`、`:59`）。

**日志断言与静音的冲突（必须先解决，否则 §4.2 的日志断言写不出来）**：既有测试用 `Level.OFF` 把 `SchemaMigrationConfig` logger 静音，这会同时屏蔽掉"#9 非权限类异常仍为 warn""#3/#5 整轮仅 1 条"这类断言所需的日志事件。做法：

- 静音改为**挂一个内存 appender**（`ListAppender<ILoggingEvent>`）到 logger，`setAdditive(false)` 阻止冒泡到控制台；`@AfterEach` 摘除 appender 并恢复原级别/可加性。这样既静音又不丢事件，且能按 `Level` + 格式化后 message 断言条数与措辞。
  > **（v7 建议 8）三个必须写进工具方法的细节，否则第一版会"挂上了但拿不到事件"**：① `ListAppender` 必须显式 `start()`，未启动的 appender 不接收事件；② 必须**保存原 `isAdditive()` 值**并在 `@AfterEach` 还原，只存 `Level` 会让后续测试类的日志重复冒泡；③ `setAdditive(false)` 会屏蔽父 logger 的 appender，故断言某 logger 时必须同时挂到它的**子 logger**（`SchemaMigrationConfig` 与 `TenantSchemaMigration` 是两个独立 logger，见下条）。
- **v3：appender 必须同时挂到两个 logger** —— `SchemaMigrationConfig`（runner 自身的开始/汇总/失败日志）与 `TenantSchemaMigration`（骨架打的非法名 `log.warn`）。只挂前者会让"非法名被跳过"这类断言拿不到事件，直接表现为"骨架没打日志"的假红（评审 W2）。
- 需要断言"级别"的用例（#3/#5/#9）用该 appender 的 `event.getLevel()`；只需断言"是否静音"的用例可继续用 `Level.OFF`（但同样要两个 logger 都设）。
- **v4：`EnumerationReporter` 的日志归属** —— #1 的「发现 N 个租户 schema」由**声明方在回调内**打印，logger 仍是 `SchemaMigrationConfig`，与改造前完全一致（这是 v4 用回调而非 `Result` 字段的额外收益：logger 名都不用变）。故该条日志的断言挂 `SchemaMigrationConfig` 的 appender 即可，不需要第三个 logger。
- 该 appender 工具方法只在本测试类内私有，不新建公共测试工具类（避免为一个文件造抽象）。

**用例计数口径（v3 明确，取代 v2 的"24 + 2 = 26"；v6 补齐收紧二）**：每个 runner 固定 **3 条**用例，按上表「正常 / 边界 / 异常」三列各一条。收紧断言**写进对应 runner 的「边界」用例里**（与"列已存在""已 NOT NULL""非法名"合并在同一测试方法内），**不另立第 4 条**——因此本类**总数就是 24 条**。其中 4 个「边界」方法（#1/#2/#3/#5）内含 §4.3 的收紧断言，但**这 4 个方法本身不是"收紧用例"**：它们同时含大量行为等价断言，且第 ① 步就要提交（见下）。这样 V0/V2 的期望值可直接由「runner 数 × 3」推出，不存在两种口径。

**收紧用例的分布（v6 补齐收紧二）**：收紧一落在 #1/#2 边界（非法名 → 零 DDL，改造前无白名单、必然红）；收紧二落在 #3/#5 边界（**null 名 → 零 DDL 且后续合法 schema 仍收到 DDL**，改造前 null 触发 NPE 使整轮中断、后续全不迁移，故该断言在基线上同样必然红）。注意 #3/#5 的**非法名**断言在基线上是**绿**的（两者现状已有白名单 `:201`/`:405`），属行为等价部分，只有 **null 名**那半条是收紧。

**与 V0 三步提交的衔接（v8 重写，取代 v6/v7 的表述）**：v6 把「非法名 → 零 DDL」列为第 ① 步的行为等价断言，但该断言对 #1/#2 在基线上**必然红**（现状无白名单，§4.3），与「第 ① 步对基线必须全绿」直接矛盾。正确做法：**第 ① 步就提交全部 24 条用例方法**，其中 4 个含收紧的方法（#1/#2/#3/#5 的边界）**只写行为等价断言**，具体为：

- #1：列已存在 → 不下发 `ADD COLUMN` 但仍下发索引；
- #2：已 NOT NULL → 两条都不下发；
- #3/#5：**非法名 → 零 DDL**（两者现状已有白名单 `:201`/`:405`，故该断言在基线上是绿的，属行为等价部分）。

对基线代码跑绿，取证 `Tests run: 24`。**第 ② 步（v8 改为三步式，消除"红灯留证"与"同批追加"的冲突）**：先只往这 4 个方法内**追加**收紧断言、**骨架尚未入场**，此时跑一次并留存红灯输出（这是收紧断言判别力的唯一证据，属工作区内的中间态、不单独提交）；随后骨架同批落地，再跑一次转绿。追加的 4 条是：`#1 非法名 → 零 DDL`、`#2 非法名 → 零 DDL`、`#3 null 名 → 零 DDL 且后续合法 schema 仍收到 DDL`、`#5 同上`；仍是 24 条方法。因此本类共三次运行：①全绿（24）→ ②追加断言后**恰好这 4 条边界用例红、其余 20 条仍绿**（24，留证）→ ③骨架入场后全绿（24）。**第 ① 步不得包含任何 #1/#2 非法名断言与 #3/#5 null 名断言**——它们在基线上必然红（§4.3），而第 ① 步的红灯只允许来自"测试写错"。三次数字相同、断言集与骨架状态不同，这样既保住行为等价部分的先绿保护，又让 V0 的期望值可由「runner 数 × 3」唯一推出。

24 条的分布：#1/#2/#3/#5/#6/#7/#8/#9 各 3 条 = 24。§4.3 的两处收紧不新增用例数，只标注其中 4 条的性质（收紧一 2 条 + 收紧二 2 条）。

每个 runner 的**必须断言项**（不写死实现细节，只钉行为）：

| runner | 正常 | 边界 | 异常 |
|---|---|---|---|
| #1 feedback | 列不存在时下发 `ADD COLUMN feedback`；两分支都下发 `CREATE INDEX IF NOT EXISTS`（`:79-85` 的"列已存在仍要建索引"语义） | **第①步（行为等价）**：列已存在 → 不下发 `ADD COLUMN`，但**仍下发索引**。**第②步追加（收紧一，基线必红）**：非法 schema 名（`tenant_bad; DROP TABLE x`）→ **零 DDL** | 单 schema 抛异常 → 其余 schema 仍收到 DDL，整体不抛 |
| #1 额外（v4，写在「正常」用例内） | **日志顺序**：`ListAppender` 事件序列必须是「开始执行…」→「发现 N 个租户 schema: [...]」→ 各 schema 的 DDL 日志（若有）→「…迁移完成」。断言方式：取 appender 里 message 含"发现"的事件索引，必须**小于**任何含"迁移完成"的事件索引（钉 §3.1 硬约束 1 的 v4 新增部分；v3 的 `Result` 方案会让这条倒序且 V8 抓不到） | — | — |
| #1/#2 额外（v7 警告 3，行号 v8 订正） | **两条 `log.debug` 必须保留**：列/约束已存在时现状打 `:65`「Schema [{}] 的 rag_session 表已存在 feedback 列，跳过」、`:141`「…user_id 已是 NOT NULL，跳过」（v7 误写 `:68`/`:151`，`:68` 是 `// 添加 feedback 列` 注释行）。改造后这两条**留在声明方的 Action 内**（骨架不打日志，硬约束 8），级别 `DEBUG`、措辞逐字不变；断言方式：`ListAppender` 设 `Level.DEBUG` 后，在「列已存在」边界用例内断言恰好 1 条 message 含"已存在 feedback 列"/"已是 NOT NULL"且 `getLevel()==DEBUG` | 边界用例内断言 1 条 DEBUG 事件 | — |
| #2 userIdNotNull | 未 NOT NULL → 先 `UPDATE ... user_id = 1 WHERE user_id IS NULL` 再 `ALTER ... SET NOT NULL`，**顺序不得颠倒** | **第①步（行为等价）**：已 NOT NULL → 两条都不下发（`:140-144` 的 `continue`）。**第②步追加（收紧一，基线必红）**：非法名 → **零 DDL**（§4.3） | 同上 |
| #3 answerEval | 下发的整串含 `CREATE TABLE IF NOT EXISTS`、`ENABLE ROW LEVEL SECURITY`、`FORCE ROW LEVEL SECURITY`、`CREATE POLICY`、`GRANT` | **第①步（行为等价）**：非法 schema 名 → 零 DDL（现状已有白名单 `:201`，基线上绿）。**第②步追加（收紧二，基线必红）**：`null` 名 → 零 DDL 且后续合法 schema 仍收到 DDL（改造前 null 触发 NPE 使整轮中断、后续全不迁移） | 第 1 个 schema 抛**权限类**异常 → **第 2 个收不到 DDL**（钉死现状的整轮 try，且钉 §3.1 硬约束 5），整体不抛；**且失败日志恰好 1 条、不含 schema 名**（`:240`/`:242` 现状，评审 W6；v6 订正 v5 误写的 `:239`） |
| #5 documentPipeline | 同上四项 | 同 #3（含 `null` 名一条；非法名断在 V0 第 ① 步、null 名断在第 ② 步） | 同 #3（含"失败日志恰好 1 条"） |
| #6 evalRegression | Action 调 `EvalRegressionReportDdl.build(schema)` 的结果原样 execute | 非法名跳过 | 单 schema 权限异常 → warn 且其余继续、不抛 |
| #7 vectorStoreDisableRls | 恰好 2 条：`DISABLE ROW LEVEL SECURITY` + `NO FORCE ROW LEVEL SECURITY`（`:502-505`），**顺序与措辞** | 无租户 schema → 零 execute | 权限异常 → warn、其余继续、不抛 |
| #8 workflow | execute 的参数 `equals(WorkflowDdl.build(schema))`（**断言单一 DDL 源未被绕开**） | 非法名跳过 | 权限异常 → warn 且日志含 "DBA"（`:544` 的运维提示） |
| #9 publishStatusBackfill | 用 `jdbcTemplate.update`（**不是 execute**），SQL 含 `SET publish_status = 'PUBLISHED'` 与 `WHERE status = 2 AND publish_status = 'NONE'` | `update` 返回 0 → 不打 info（`:573-575`） | **非权限类**异常 → 仍为 **warn**（不得升为 error，`:579` 现状；骨架 `ALWAYS_WARN` 的直接验证）、其余继续、不抛 |

> **#9 的异常用例必须用"非权限类"异常**：只有这样才能区分 `ALWAYS_WARN` 与 `DOWNGRADE`。用权限类异常会让两种策略产生相同输出，测试失去判别力（评审 S3）。

**#3 / #5 的"异常"用例是本设计最有价值的两条**：它们把"一个租户失败 → 其余租户静默不迁移"这个现状**钉成可执行断言**。若未来有人有意改成 per-schema，这两条会红并强制其面对一次显式决策，而不是让行为在重构中悄悄漂移。

### 4.3 唯一允许的行为收紧（两处）：白名单统一到 9/9、null 名判定统一到 9/9

**收紧一：#1 / #2 补齐白名单校验。** 两者现状**无白名单校验**（`:52-53`、`:130-131` 直接进循环），收敛到骨架后获得校验。行为差异：非法 schema 名从"尝试执行 DDL 并被 catch 吞掉"变成"跳过、不下发 DDL"。

- 判定为**收紧、可接受**：SQL 注入面收窄，且非法名本就不该拿到 DDL；
- **必须**用测试固化（#1/#2 的「边界」用例内各含一条非法名 → 零 DDL 断言），否则"收紧"与"改坏"无法区分；
- **收紧断言在骨架落地前必然是红的**（v3 更正 v2 的自相矛盾判据；v6 扩到两处收紧）：现状 #1/#2 无白名单，非法名会照常拿到 DDL；现状 #3/#5 遇 null 名会 NPE 使整轮中断。两组断言在基线上都不可能通过。因此实施顺序只能是「**全部 24 条用例方法先只写行为等价断言、对基线跑绿 → 只追加收紧断言、留红灯证据 → 骨架入场、24 条全绿**」，三次取证都是 `Tests run: 24`（红灯那次用于证明收紧断言有判别力，见 §4.2 末段与 §6 V0）。**（v8 补）"只写行为等价断言"的边界必须精确**：#3/#5 的「非法名 → 零 DDL」**属于**行为等价部分（现状 `:201`/`:405` 已有白名单，基线绿，可以放在第 ① 步）；只有 #1/#2 的「非法名 → 零 DDL」与 #3/#5 的「null 名」这 4 条收紧断言必须留到第 ② 步。v7 把三者的「非法名 → 零 DDL」笼统写进第 ① 步，会让 #1/#2 在第 ① 步就红；
- **随批登记一处计数口径回归**：#1 在"ADD COLUMN 成功、CREATE INDEX 失败"场景下，现状汇总的"成功"数与"跳过"数各 +1、骨架下两者都不计（§3.1 硬约束 6 的登记项，v4 补齐 `skipped` 一侧）。V8 人工比对若命中该场景，按已登记差异判定，不得为此把计数逻辑塞回 Action 中途；
- **（v5 补）收紧是"行为 + 日志"两重可见性差异，不只是一条日志**：对真实环境中的畸形 schema 名，#1/#2 从"尝试下发 DDL → 被 catch 吞掉（error）"变为"跳过、不下发（warn）"。方向上可接受（收窄 SQL 注入面），但运维侧应同时看到【不再尝试下发】与【新增 warn】两层变化，建议在发布说明与 §7-R2 中一并表述，而非只在日志维度登记；
- **（v6 补）收紧二：#3 / #5 的 null schema 名从「NPE 中断整轮」变为「warn 跳过、继续下一个」**。现状 `:201`、`:405` 的判定是 `if (!schemaName.matches("^[a-zA-Z_][a-zA-Z0-9_]*$"))`——**`schemaName` 为 null 时先抛 NPE**，被整轮 `catch` 捕获 → 打 1 条 error（带堆栈，`:242`/`:444`）→ **其余 schema 全部不迁移**（`ABORT` 语义）。骨架统一为 `schema == null || !LEGAL_SCHEMA_NAME.matcher(schema).matches()` 后，null 走与非法名相同的 `log.warn` + `continue` 分支，**继续处理下一个 schema**。这是"失败传播范围"的变化，不只是日志：现状是"一个 null 名让整个 runner 整轮中断"，收敛后是"跳过该条继续"。方向上可接受（null 名本就不可能下发 DDL，且现状行为是 NPE 而非有意设计），但必须用测试固化——已纳入 §4.2 的 #3/#5「边界」用例（各含一条 null 名 → 零 DDL 且后续合法 schema 仍收到 DDL 的断言）。该收紧与收紧一同批提交、同批转绿，同样在骨架落地前必然是红的。
- 风险点见 §7-R2。

### 4.4 既有测试的处置

- `SchemaMigrationToolApprovalInterruptTest`（4 个）、`ToolApprovalDdlConsistencyTest`（7 个）**断言零改动**。它们是本轮的回归红线：任何一个转红即说明骨架改变了 #4 的行为，必须改骨架而不是改断言。
- `ToolApprovalDdlConsistencyTest:159-163` 依赖私有方法 `toolApprovalMigrationStatements(String)` 反射取 DDL 文本 → **该方法名与返回 `List<String>` 的契约必须保留**。

---

## 五、D2 同步点收口（第二个交付物）

### 5.1 现状：D2 的"三处"已经不准确

`known-improvements-inventory.md:54` 写的是"三处同步（init.sql / TenantServiceImpl / 存档 V4 SQL）"。实测同步点：

| 同步点 | 位置 | 证据 |
|---|---|---|
| 新建租户 | `TenantServiceImpl.buildCreateTableSql:185`（**8 张表**：`:187` rag_document、`:202` doc_chunk、`:212` vector_store、`:223` rag_session、`:237` rag_session_meta、`:251` answer_eval_result、`:275` tool_approval_request、`:307` document_pipeline_state）+ `buildCreateIndexSql:364`（**14 个索引**，`:366`–`:389`；`TenantServiceImpl` 全文件另有 2 处 `CREATE INDEX IF NOT EXISTS` 在全文检索段 `:96`/`:113`，**不在 `buildCreateIndexSql` 内**，故全文件计数为 16） | 直接读源码 + `grep -n "CREATE .*INDEX"` |
| 存量租户 | `SchemaMigrationConfig` 9 个 runner | 本文 §1.2 |
| `sql/init.sql` | 业务表模板段（`:86-265`）**+ 纯注释存档段**（`:267-274`；**v7 订正**：该段讲的是 `rag_session.feedback`（`:269`）与 `eval_regression_report`（`:272`），`answer_eval_result` 在 `init.sql` 中**零命中**，见 §5.3 第 2 条） | 直接读源码 |
| 存档 `sql/migrations/V*.sql` | V1–V9，DBA 手动通道 | `sql/migrations/README.md` |
| **单一 DDL 源类** | `WorkflowDdl`、`EvalRegressionReportDdl`（`company-rag-common/.../constant/`） | 目录列举 |

> **计数口径订正（v6 再订正，务必用对 grep 模式）**：原稿写"7 张表 / 16 个索引"，v2 订正为"8 / 14"，v3 又"订正"为 13 / 15 —— **v3 这次是回退**，它用的是 `grep -n "CREATE INDEX IF NOT EXISTS"`，该模式**匹配不到 `CREATE UNIQUE INDEX IF NOT EXISTS`**，于是漏掉了 `:382` 的 `idx_%s_tool_approval_toolcall` 唯一索引。实测正确口径：**`buildCreateIndexSql` 内 14 个**（`:366`、`:367`、`:368`、`:369`、`:370`、`:371`、`:372`、`:374`、`:376`、`:378`、`:382`、`:384`、`:386`、`:388`，其中 `:382` 为 UNIQUE），**全文件 16 处**（另 2 处 `:96`/`:113` 属 `createTenant` 的全文检索段，与 `buildCreateIndexSql` 无关）。复核命令必须写成 `grep -n "CREATE .*INDEX"`（或 `grep -nE "CREATE (UNIQUE )?INDEX"`），禁止只写 `CREATE INDEX`。workflow 表由 `buildWorkflowTableSql:352` 直接委托 `WorkflowDdl.build`，**不构成手抄副本**。这几个数字是 `DdlSyncGuardTest` 覆盖度断言的基数，错一个就会让守卫漏掉真实表或**漏掉唯一索引**，实施时必须用上述命令重新复核后再写死。

即真实同步面是 **4 类、5 处**——① 新建租户（`TenantServiceImpl.buildCreateTableSql` + `buildCreateIndexSql`，**2 处**）、② 存量租户（`SchemaMigrationConfig` 9 个 runner，1 处）、③ `sql/init.sql`（1 处）、④ 存档 `sql/migrations/V1–V9`（1 处）；`WorkflowDdl` / `EvalRegressionReportDdl` 是**单一 DDL 源类**，两侧都引用它、不构成手抄副本，故不计入这 5 处。且 `answer_eval_result` / `tool_approval_request` / `document_pipeline_state` **没有** Ddl 源类，DDL 在 `TenantServiceImpl` 与 `SchemaMigrationConfig` 各存一份手抄副本 —— 这正是 `ToolApprovalDdlConsistencyTest:23` 所称"双轨 DDL 漂移是本方案最高危风险点"。

### 5.2 本轮只补守卫，不改 D2 的实施模型

新增 `DdlSyncGuardTest`（`company-rag-bootstrap/src/test/java/`，**只有 bootstrap 能同时看到 tenant 侧与 runner 侧**，先例即 `ToolApprovalDdlConsistencyTest:34`）：

> **（实施期收窄，2026-11-30）守卫完全不读 `sql/` 目录，只比对「两侧 Java 代码副本」**（`TenantServiceImpl` 反射 + `SchemaMigrationConfig` 常量/捕获）。理由：bootstrap 的 `pom.xml` 没有 `<testResources>` 挂载 `../sql`，为守卫新增一份会在**第二个模块**复制同一套挂载，形成"两处 pom 需要同步"的新 D2 同构问题；而 `init.sql` 侧的 `workflow_*` 两张表已由 `common` 的 `WorkflowDdlTest` 覆盖，本守卫涉及的三处对象（`answer_eval_result` / `document_pipeline_state` / `rag_session.feedback`）在 `init.sql` 中要么零命中、要么按 §5.3 第 3 条明确不纳入，**无可比对对象**。故本节"三处/三张表守卫"的口径统一读作"两侧代码副本守卫"。

- **通用化** `ToolApprovalDdlConsistencyTest` 已有的文本解析比对，对 2 张无双源类兜底表（`answer_eval_result` / `document_pipeline_state`）+ 1 处跨表列一致性（`rag_session.feedback`）各做一组断言。`tool_approval_request` 不纳入（既有 `ToolApprovalDdlConsistencyTest` 的 7 个用例已覆盖，重复守卫只会产生两处要同步维护的正则）。守卫需 **5 个解析模式 + 1 条归一化规则**（原稿只提 2 个，缺 `CREATE TABLE` 表体解析，评审 W5；**v7 新增 `GRANT_ON_TABLE` / `GRANT_ON_SEQUENCE` 两个**，见警告 5；**v8 订正计数口径**：下表共 6 行，但 `ADD_COLUMN_TYPE` 不是解析器——它不解析 DDL 文本，只对 `ADD_COLUMN` 已取出的第 2 组做归一化后比对，故"解析模式"为 5 个、另加 1 条归一化规则）：

| 模式 | 用途 | 解析规则（必须写进测试类 javadoc） |
|---|---|---|
| `ADD_COLUMN` | `ALTER TABLE x ADD COLUMN [IF NOT EXISTS] col TYPE...` 取列名**与类型/默认值** | **新写通用正则**，**不得**复用 `ToolApprovalDdlConsistencyTest` 的版本（v4 严重订正）。既有正则要求 `IF NOT EXISTS`，而 runner `:70` 是 `ADD COLUMN feedback SMALLINT NOT NULL DEFAULT 0`（§8-X2 明确本轮不加 `IF NOT EXISTS`）⇒ 匹配为空。通用正则（**v7 警告 4 补第 2 组**）：`(?i)ALTER\s+TABLE\s+(?:IF\s+EXISTS\s+)?[\w".]*<tableName>\s+ADD\s+COLUMN\s+(?:IF\s+NOT\s+EXISTS\s+)?(\w+)\s+([^;]+)` —— 第 1 组列名，第 2 组为**类型 + 约束原文**（截到分号/行尾）。§5.3 第 3 条要求比对 `SMALLINT NOT NULL DEFAULT 0`，**必须**有第 2 组，否则该断言只能比列名、退化为空断言（假绿） |
| `ADD_COLUMN_TYPE` | 判定两侧类型/默认值是否一致（配合 `ADD_COLUMN` 的第 2 组） | 取第 2 组后按以下归一化再比对：① 折叠连续空白为单空格；② 转大写；③ 去掉行尾 `,` 与 `;`；④ **不去掉** `NOT NULL` / `DEFAULT`（它们是本断言的目的）。归一化后 `equals` 比对，失败消息打印两侧原文与归一化结果 |
| `CREATE_INDEX` | `CREATE [UNIQUE] INDEX [IF NOT EXISTS] idx_name ON tbl (cols)` 取索引名与列 | **新写通用正则**，**不得**复用既有版本（v4 严重订正）。既有正则把表名硬编码成 `tool_approval`，拿去解析 `answer_eval_result` / `document_pipeline_state` 的索引会得到**空集合**，与同样为空的期望集合 `assertEquals` 直接绿——这是最典型的假绿。通用正则：`(?i)CREATE\s+(?:UNIQUE\s+)?INDEX\s+(?:IF\s+NOT\s+EXISTS\s+)?(\w+)\s+ON\s+[\w".]*<tableName>\s*\(([^)]*)\)`，注意 `buildCreateIndexSql` 的 **`:382`** 是 `CREATE UNIQUE INDEX`（**v6 订正**：v5 误写为 `:384`，`:384` 是普通的 `idx_%s_tool_approval_thread`），`UNIQUE` 分支必须覆盖，否则守卫会整体漏掉唯一索引 |
| `GRANT_ON_TABLE` | `GRANT privs ON [TABLE] x.tbl TO role` 取角色 | `(?i)GRANT\s+([\w\s,]+?)\s+ON\s+(?:TABLE\s+)?[\w".]*<tableName>\s+TO\s+(\w+)`，第 2 组为角色 |
| `GRANT_ON_SEQUENCE` | `GRANT privs ON SEQUENCE x.tbl_id_seq TO role` 取角色 | **（v7 警告 5 新增）** `(?i)GRANT\s+([\w\s,]+?)\s+ON\s+SEQUENCE\s+[\w".]*<tableName>_id_seq\s+TO\s+(\w+)`。缺少本模式时，`answer_eval_result` 的 tenant 侧唯一 GRANT（`TenantServiceImpl:274`，序列授权）**不会被 `GRANT_ON_TABLE` 捕获**，导致"两侧都存在 GRANT"这条断言要么因片段为空而红、要么静默漏判 |
| `CREATE_TABLE_COLUMNS` | 从 `CREATE TABLE [IF NOT EXISTS] x.tbl ( … );` 的表体取列名集合 | **先用正则定位目标表的那条语句**：`(?i)CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?[\w".]*\.?<tableName>\s*\(`，从该匹配末尾的 `(` 开始扫描；**禁止**在整个 DDL 串上找"第一个左括号"——runner / `buildCreateTableSql` 返回的都是含多张表的整串，取首个 `(` 会解析到 `rag_document` 而非目标表（v3 更正）。再由该 `(` 扫到深度为 0 的配对 `)`；按顶层 `,` 切分（括号深度为 0 才切）；跳过以 `CONSTRAINT` / `PRIMARY KEY` / `UNIQUE` / `FOREIGN KEY` / `CHECK` 开头的片段；跳过空行与 `--` 注释行；取每段首个标识符为列名；表名未命中时**直接断言失败并打印两侧原文**，不得静默返回空集合（空集合会让"列名集合相等"假绿）。**（v7 警告 6）该模式中禁止出现 `%s`**：占位符改由 `Pattern.quote(tableName)` 之外的拼接方式注入（见下条），避免与 `String.format` 的 `%s` 冲突 |

  > **（v7 警告 6）正则渲染方式必须统一，禁止 `String.format`**。原稿的 `CREATE_TABLE_COLUMNS` 模式把 `%s` 写在字符类里（`[\w"%s.]*`），若实现时用 `String.format(pattern, tableName)` 注入表名，`%s` 会被当作第二个占位符，抛 `MissingFormatArgumentException` 或把模式污染成非法字符类。**统一做法**：把表名用 `Pattern.quote(tableName)` 包住后**字符串拼接**（`"...\\s+" + Pattern.quote(tableName) + "\\s*\\(..."`），并在测试类 javadoc 注明"本类正则禁止用 `String.format` 渲染"。上表所有 `<tableName>` 均按此注入。

  > **强制自检三条（v4 新增，防假绿的最后一道闸；v7 扩到全部 5 个解析模式——`ADD_COLUMN_TYPE` 是归一化规则不是解析器，无返回值可自检；v8 订正标题——原文写"三条强制自检"却只列了第 1 条，另两条散落在别处，现集中列全）**：
  >
  > 1. **解析器非空自检**：每个解析器在返回前必须 `assertFalse(result.isEmpty(), "解析器 <模式> 在 <表名> 上返回空集合，正则已失效")`。理由：本轮全部模式均为改写/新增，任一正则写错都会退化成"两侧都空 ⇒ 断言通过"。自检让这类失效表现为**明确的红**而不是静默的绿。**（v6 建议 4 / v7 警告 5）该自检同样适用于 RLS / GRANT 断言**——`GRANT_ON_SEQUENCE` 在 `document_pipeline_state` 上本就应返回空（§5.3 第 4 条已登记差异），故该表的序列模式**跳过自检并显式注释理由**，其余组合一律自检。
  > 2. **失败消息必须打印两侧原文**：每个断言的失败消息同时打印 actual 与 expected 集合（§7-R5），否则红了也无法判断是正则失效还是真实差异。
  > 3. **片段提取器输出非空白自检**：RLS / GRANT 类 `contains` 断言在空输入上会真空通过，故其输入必须先过"目标表语句片段提取器"并 `assertFalse(isBlank())`（§5.2 末段、§九-E 第 1 条）。

  > **（v6 警告 6）runner 侧 DDL 文本的获取方式必须先定，否则三组断言里有两组落不了地**。既有先例（`ToolApprovalDdlConsistencyTest:156-168`）是反射私有方法取文本，但三组断言的可得性**并不相同**，须分别指定机制：
  >
  > | 断言组 | runner 侧文本位置 | 机制 |
  > |---|---|---|
  > | `answer_eval_result` 列/索引/RLS/GRANT | 内联在 lambda 的文本块（`:205-231`） | **依赖 §3.2 的 `ANSWER_EVAL_RESULT_DDL` 常量提取**：`getDeclaredField` + `setAccessible` 取常量，再自行 `.formatted("tenant_abc")` |
  > | `document_pipeline_state` 同上 | 内联在 lambda 的文本块（`:409-434`） | 同上，走 `DOCUMENT_PIPELINE_STATE_DDL` |
  > | `rag_session.feedback` 的 `ADD COLUMN` | 内联在 lambda 内（`:70`），**既无方法也无常量可反射** | 不取文本：用 `mock(JdbcTemplate)` 跑 `migrateRagSessionFeedbackColumn().run(null)`，`ArgumentCaptor` 捕获 `execute` 的参数列表，再对捕获文本跑 `ADD_COLUMN` 解析器 |
  >
  > 即 **§3.2 的两个常量提取是本守卫的前置依赖**（v5 未登记该耦合，会让人误以为守卫可独立于骨架落地）。
  >
  > **两侧一律以 `tenant_abc` 渲染**（沿用 `ToolApprovalDdlConsistencyTest:146`、`:165` 已确立的约定）：两侧反射取到的都是**已格式化**的具体 schema 名，故解析前无需还原 `%s`/`%1$s` 占位符；但**索引名集合比对前必须先剥掉 `tenant_abc_` 前缀**（`idx_tenant_abc_answer_eval_tenant_time` → `idx_<schema>_answer_eval_tenant_time`），否则两侧因渲染时机不同会产生假红。该约定必须在测试类 javadoc 写明。

  各表断言：
  - `answer_eval_result`：runner 侧与 `TenantServiceImpl` 侧的**列名集合相等**（`CREATE_TABLE_COLUMNS`，`TenantServiceImpl:251-265` vs `SchemaMigrationConfig:206-220`）、**索引名集合相等**、RLS 四件套（`ENABLE` / `FORCE` / `DROP POLICY` / `CREATE POLICY`）都在、`GRANT` 目标角色都是 `company_rag_app`（**runner 侧用 `GRANT_ON_TABLE`，tenant 侧用 `GRANT_ON_SEQUENCE`**，见下表与 §5.2 模式表）；
  - `document_pipeline_state`：同上（`TenantServiceImpl:307-321` vs `SchemaMigrationConfig:410-421`），但 GRANT 断言只落 runner 侧；
  - `rag_session`：`feedback SMALLINT NOT NULL DEFAULT 0`（`TenantServiceImpl:234`）与 runner 的 `ADD COLUMN feedback SMALLINT NOT NULL DEFAULT 0`（`SchemaMigrationConfig:70`）**类型/默认值一致**（v7：用 `ADD_COLUMN` 第 2 组 + `ADD_COLUMN_TYPE` 归一化规则做真实比对，不再只比列名），索引列差异按 §5.3 处理。

  > **（v6 严重 3）GRANT 断言必须按表的实际形态分别写，否则第一版必红或退化为假绿**。实测三张表的 GRANT 形态**互不相同**，不存在一条能同时套用的断言：
  >
  > | 表 | runner 侧 | `TenantServiceImpl` 侧 | 可做的断言 |
  > |---|---|---|---|
  > | `answer_eval_result` | 表级 `:230` + 序列 `:231` | **仅序列** `:274`（`GRANT USAGE, SELECT ON SEQUENCE …_id_seq`） | 两侧都存在指向本表/本表序列的 GRANT，且角色为 `company_rag_app` |
  > | `document_pipeline_state` | 表级 `:433` | **完全没有**任何 GRANT（`:307-327` 只有 `CREATE TABLE` + RLS 四件套） | **只断言 runner 侧**表级 GRANT 覆盖本表且角色为 `company_rag_app` |
  >
  > `document_pipeline_state` 的 tenant 侧授权实际写在 `createTenantSchema` 的 schema 级批量语句里（`GRANT … ON ALL TABLES IN SCHEMA %1$s TO company_rag_app`，`:161-165`），该段是内联字符串、**不在任何可反射的方法内**，本轮不纳入比对。因此该表若写成"两侧都存在 GRANT"必然红；若写成"两侧所有 GRANT 的角色都合法"，则在 tenant 侧解析出**空集合**时真空通过——正是本节反对的假绿。正确写法：tenant 侧对该表**无 GRANT 登记为已知形态差异**（写进测试类 javadoc 与 §5.3），断言只落在 runner 侧。
  >
  > **（v6 建议 4）"强制自检"必须同样覆盖 RLS / GRANT 断言**：v4 只给当时存在的三个解析器加了"结果非空"防线（v7 已扩到全部 5 个模式，见上），而 `assertTrue(sql.contains("ENABLE ROW LEVEL SECURITY"))`、`assertTrue(roleSet.contains("company_rag_app"))` 这类断言在解析出空串或空集合时会真空通过。做法：RLS / GRANT 断言的输入必须先经过同一个"目标表语句片段提取器"，并对该片段 `assertFalse(fragment.isBlank())`；GRANT 角色集合为空时按 `document_pipeline_state` 的已登记差异显式分支，不得让 `assertTrue(emptySet.stream().allMatch(...))` 通过。

**GRANT 侧的形态差异（写守卫前必须知道，否则第一版必红）**：runner 侧是**表级**授权（`GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.answer_eval_result TO company_rag_app`，`:230`），而 `TenantServiceImpl` 侧是**schema 级批量**授权（`GRANT ... ON ALL TABLES IN SCHEMA %1$s TO company_rag_app`，`:162`）+ `ALTER DEFAULT PRIVILEGES`（`:164-165`），只有 `answer_eval_result_id_seq` / `tool_approval_request_id_seq` 两个序列是表级写法（`:274`、`:295`）。故守卫**不得**要求"两侧 GRANT 语句文本一致"，只能断言**授权目标角色都是 `company_rag_app`**、且 runner 侧的表级 GRANT 覆盖到该表本身。
- **不新建 Ddl 类**：给 `answer_eval_result` / `document_pipeline_state` 补 `AnswerEvalResultDdl` / `DocumentPipelineStateDdl` 会同时动 tenant、bootstrap、common 三侧与 `init.sql` 注释段（`tool_approval_request` 同理），属独立重构，进 §8-X3。

### 5.3 守卫必须能区分"有意差异"与"漂移"（否则第一版就是 flaky）

实测**四处有意**差异，守卫若做全等比对必红：

1. `feedback` 索引列不同：`init.sql:151` 与 `TenantServiceImpl:371` 是 `(tenant_id, feedback)`，而 runner `:82` 是 `(feedback)` 单列 → 守卫**只比对索引名，列部分整体不比对**（v4 订正）。v3 写的"比对索引名前缀与列数"自相矛盾：2 列 vs 1 列必然不相等，与"已知有意差异"的定位冲突，第一版就会红。列差异改为**注释登记**（写进测试类 javadoc + §5.3 本表），不做机器断言；若将来要收敛该差异，属独立评审；
2. `answer_eval_result` 在 `init.sql` 中**完全不存在**（**v6 订正**：v5 写"只有注释、无 DDL"不准——`grep -in answer_eval sql/init.sql` 零命中，`:267-274` 那段注释讲的是 `rag_session.feedback` 与 `eval_regression_report`）→ 守卫**不得**要求 `init.sql` 含该表 DDL 或注释，只比对两侧代码副本；
3. **`feedback` 列的可空性在 `init.sql` 与代码侧不一致**（评审 W1）：`init.sql:142` 是 `feedback SMALLINT DEFAULT 0`（**可空**），而 `TenantServiceImpl:234` 与 runner `:70` 都是 `SMALLINT NOT NULL DEFAULT 0`。守卫比对 `rag_session.feedback` 时**只比 `TenantServiceImpl` 与 runner 两侧**，`init.sql` 侧不纳入该列比对；若后续要把 `init.sql` 纳入，必须先单独修 `init.sql`（属 §8 范围，会触碰 V6"sql/ 零改动"判据）。
   > **（v7 警告 4）该条是"类型/默认值一致"的机器断言，依赖 `ADD_COLUMN` 的第 2 组捕获**。v6 的 `ADD_COLUMN` 正则只有列名一组，照它实现只能比列名——`SMALLINT` / `NOT NULL` / `DEFAULT 0` 三项差异全部漏判，属假绿。现已给正则补第 2 组（类型 + 约束原文）并配套 `ADD_COLUMN_TYPE` 归一化规则（§5.2 模式表）。**注意 tenant 侧该列在 `CREATE TABLE` 表体内、不在 `ALTER TABLE` 里**，故 tenant 侧取类型须走 `CREATE_TABLE_COLUMNS` 的**列定义原文**（不能只取列名集合），两侧归一化后 `equals`。这是本守卫唯一需要"跨模式取同一列定义"的断言，实现时须单独抽一个 `columnDefinition(ddl, table, column)` 辅助方法并在 javadoc 说明。
4. **（v6 严重 3）`document_pipeline_state` 的 GRANT 形态两侧不对等**：runner 侧有表级 `GRANT SELECT, INSERT, UPDATE, DELETE ON <schema>.document_pipeline_state TO company_rag_app`（`:433`），`TenantServiceImpl` 侧对该表**无任何 GRANT**（依赖 `createTenantSchema:161-165` 的 `ON ALL TABLES IN SCHEMA` 批量授权，该段不可反射）。守卫对该表**只比 runner 侧**，tenant 侧缺省登记为本条差异；`answer_eval_result` 则两侧都有（tenant 侧为序列 `:274`），可比。此差异须写进测试类 javadoc，避免后来者误以为是守卫漏写。

**并须同步更新 `known-improvements-inventory.md` D2 一行**：把"三处同步"改写为 §5.1 的实测口径，并注明机器守卫已覆盖哪几处、未覆盖哪几处。文档措辞与守卫能力必须一致，否则 D2 本身成为新的时态歧义源。**定稿文案（直接替换 D2 说明列）**：

> 历史上出现过"部署漂移"（Flyway 被 exclude），虽已用 `SchemaMigrationConfig` 兜底，但真实同步面是 **4 类 5 处**：`TenantServiceImpl.buildCreateTableSql`（8 张表）/ `buildCreateIndexSql`（14 个索引，含 1 个 UNIQUE）、`SchemaMigrationConfig` 的 9 个 runner、`sql/init.sql`（业务表模板段 + 纯注释存档段）、`sql/migrations/V1–V9`（DBA 手动通道），以及 `WorkflowDdl` / `EvalRegressionReportDdl` 两个单一 DDL 源类。`answer_eval_result` / `document_pipeline_state` 两张表**无** Ddl 源类，由 `DdlSyncGuardTest` 机器守卫列名/索引名/RLS/GRANT 角色一致性；`tool_approval_request` 由既有 `ToolApprovalDdlConsistencyTest`（7 个用例）守卫，本轮不重复覆盖。已知有意差异（守卫均已在测试类 javadoc 显式登记、不做机器全等）：`rag_session.feedback` 可空性差异只比代码两侧、不纳入 `init.sql`；`feedback` 索引列差异只比索引名、不比列；`document_pipeline_state` 的表级 GRANT 只在 runner 侧（tenant 侧走 `createTenantSchema` 的 schema 级批量授权、不可反射），守卫对该表只比 runner 侧。

---

## 六、验收判据

| # | 判据 | 取证方式 |
|---|---|---|
| V0 | **分三步补测试，三次取证都是 24 条**（v6 重写，取代 v3 的"22 条 → 24 条"：该表述与"不整体延后这 2 个方法"互斥，且取证命令实际输出 24，判据永不成立；**v8 订正为三步式**——v7 的两步式要求"附收紧断言在骨架落地前的红灯输出"，但同段又规定断言"与骨架同批追加"，两步流程里根本没有"只加断言不加骨架"的步骤，红灯留证无从产生）。① 骨架落地**之前**提交 `SchemaMigrationRunnerCoverageTest` **全部 24 条用例方法**，其中 #1/#2/#3/#5 的 4 个「边界」方法**只写行为等价断言**，具体是：`#1 列已存在 → 不下发 ADD COLUMN 但仍下发索引`、`#2 已 NOT NULL → 两条都不下发`、`#3/#5 非法名 → 零 DDL`（后两者现状 `:201`/`:405` 已有白名单，基线绿）。**第 ① 步严禁包含 `#1/#2 非法名 → 零 DDL` 与 `#3/#5 null 名`**——它们在基线上必然红（§4.3），而第 ① 步的红灯按定义只允许来自"测试写错"。对基线代码必须全绿；② 只往这 4 个方法内**追加** §4.3 的收紧断言（#1/#2 非法名 → 零 DDL；#3/#5 null 名 → 零 DDL 且后续合法 schema 仍收到 DDL），**骨架尚未入场**，此时**恰好这 4 条边界用例红、其余 20 条仍绿**——这正是收紧断言有判别力的证据，作为工作区中间态留存、不单独提交；③ 骨架与这 4 条断言同批落地，24 条转全绿。三步各自留证 | 三次 `mvn -o -pl company-rag-bootstrap -Dtest=SchemaMigrationRunnerCoverageTest test` 输出（均为 `Tests run: 24`；① 全绿、② 4 条收紧断言红、③ 全绿） |
| V1 | **三条硬约束同时成立**（v6 重做，取代 v4 的「≤ 340 行」，理由见 §3.2；**v7 给 ② 补口径**）：① `SchemaMigrationConfig` 相对现状 633 行**净减少 ≥ 80 行**（即 ≤ 553 行）；② 文件内**每个方法** ≤ 50 行——**口径：按方法声明体（`{` 到配对 `}`）统计，lambda / 匿名类体内行不计入**，同时**单个 lambda 体 ≤ 50 行**（防止用 lambda 藏行数；据此 #1/#2 的 55 行 Action 必须抽私有方法，见 §3.2 V1 段）；③ **未删除任何 runner 的 javadoc**（9 段共 78 行，逐段与改造前逐字比对）**且 DDL 文本仍在 `SchemaMigrationConfig` 内**（`WorkflowDdl` / `EvalRegressionReportDdl` 两个既有单一 DDL 源类除外） | `wc -l` + 按方法边界统计（含 lambda 体单列统计）+ `git diff` 该文件确认无 javadoc 删除行；**实测回填（2026-11-30）：553 行**（633 → 553，净减 80，`git diff --stat` 为 341 insertions / 421 deletions）；按方法声明体统计最长方法 33 行（`migrateRagSessionFeedbackColumn`），最长 lambda 体 21 行（`:52` 起的 feedback Action），全文件零违规；9 段 runner javadoc 逐段与改造前逐字比对**仅 1 段有改动**——`migrateToolApprovalTable` 段内原 `{@link #isOwnerPrivilegeError}` 指向已被骨架吸收的私有方法，链接目标不存在会触发 javadoc 告警，故改写为 `{@code OwnerPolicy.STRICT}` 表述，语义与结论（不适用 warn 降级）逐字保留，其余 8 段零改动，另删除的 14 行 javadoc 全部属于已不存在的 `isOwnerPrivilegeError` / `forAllTenantSchemas` 两个私有方法本体 |
| V2 | 9 个 runner 全部有覆盖。基线实测：`mvn -o -pl company-rag-bootstrap test` → `Tests run: 24, Failures: 0, Errors: 0`、`BUILD SUCCESS`（其中 `SchemaMigration` 相关 11 个，另有 `config` 包 3 个类 13 个）。改造后期望 **69** = 24 基线 + 21 骨架（§4.1）+ 24 runner（§4.2 = 8 runner × 3）。**（v6 订正）本判据必须在 `DdlSyncGuardTest` 落地之前取证**：69 已含本批全部新增，若守卫也计入则实际总数 > 69、`Tests run: 69` 永不成立（v5 的"`DdlSyncGuardTest` 另计"与本判据互斥）。守卫落地后以其**实测用例数 + 69** 回填本行新期望值。**（v8 删）v6 曾要求"并同步 V0 的取证时点"，该要求多余**：V0 的取证命令是 `-Dtest=SchemaMigrationRunnerCoverageTest`（见 V0 行），只跑 runner 覆盖类、与 `DdlSyncGuardTest` 无关，守卫落地不改变 V0 的 24 条口径；V2 自身用全模块 `mvn test` 取证，才需要"守卫前后各一次"。**期望值可由「runner 数 × 3」推导，不允许出现第二种口径**。**实测回填（2026-11-30）**：`DdlSyncGuardTest` 落地后全模块 `mvn -o -pl company-rag-bootstrap test` → `Tests run: 77, Failures: 0, Errors: 0, Skipped: 0`、`BUILD SUCCESS`，即 69 + 8（守卫实测 8 例），与「实测用例数 + 69」的口径完全吻合。取证明细：`DdlSyncGuardTest` 8 + `SchemaMigrationRunnerCoverageTest` 24 + `SchemaMigrationToolApprovalInterruptTest` 4 + `TenantSchemaMigrationTest` 21 + `ToolApprovalDdlConsistencyTest` 7 + `config` 包 3 类 13 = 77。**取证时点偏差登记**：守卫落地**之前**的全模块 `mvn test` 未单独执行（该时点只取了窄范围 5 类中的 4 类 = `Tests run: 56`，即 24 + 21 + 4 + 7），故 69 这一中间值属**推导值**（13 基线既有 + 11 SchemaMigration 既有 + 21 骨架 + 24 runner）而非实测值；判据要求的"守卫前后各一次"只满足了后一次 | `mvn -o -pl company-rag-bootstrap test` 的 `Tests run`（守卫落地前后各一次） |
| V3 | 既有 11 个测试断言零改动且全绿 | `git diff` 该两文件为空 |
| V4 | 白名单正则字面量在 `company-rag-bootstrap` **主代码**中只出现 1 次（骨架内） | `grep -rn 'Pattern.compile("^\[a-zA-Z_' company-rag-bootstrap/src/main \| wc -l` 应为 1。**（v8 补口径）必须带 `Pattern.compile` 前缀限定**：裸 `grep -rn 'a-zA-Z_'` 会把 `LEGAL_SCHEMA_NAME` 的声明行、javadoc/注释里引用的正则文本、以及 `schemaName.matches("^[a-zA-Z_...")` 内联字面量一并计入（骨架未落地前实测 4 处：`:201`、`:279`、`:405`、`:626`），改造后若骨架保留声明 + 某 runner 仍内联，裸 grep 会得到 2 或 3，判据失去意义；本判据要的是"**内联字面量清零、只剩骨架内一处 `Pattern.compile`**"，故还需配套 `grep -rn 'matches("\^\[a-zA-Z_' company-rag-bootstrap/src/main \| wc -l` 应为 0 |
| V5 | `forAllTenantSchemas` 私有方法可删除（其职责已被骨架吸收） | `grep` 无引用 |
| V6 | `sql/` 目录、`TenantServiceImpl`、`init.sql`、`V*.sql` **零改动** | `git diff --stat` |
| V7 | `scripts/verify.sh` 退出码 0，未使用 `--no-verify` | 原样输出 |
| V8 | 9 个 runner 的**关键日志**（开始 / 汇总 / 失败 / 枚举期 / 跳过）**级别、条数、措辞与相对顺序**逐项与改造前一致：#9 非权限类异常仍为 warn、#3/#5 整轮仅 1 条、#1 的「发现 N 个租户 schema」仍在且数字与枚举结果一致**且位置早于任何 DDL 日志**（v4 新增顺序判据，v3 缺此项导致 S1 回归可静默通过）、**汇总日志在失败场景是否打印按 runner 分别判定**（**v6 订正**：v5 一律写成"失败场景不打印"，对 #6–#9 不成立）——**#1–#5** 的汇总日志在 `try` 内，枚举失败或 `ABORT` 提前中断时**不打印**（`:99`、`:175`、`:236`、`:295`、`:438`）；**#6–#9** 无 fail-fast、汇总日志在 try 之外，只要枚举成功就**无条件打印**（即使部分 schema 失败也照打，此时少打才是回归）。已知例外**四项且仅此四项**：① 非法名 `log.warn` 的 **logger 名**由 `SchemaMigrationConfig` 变为 `TenantSchemaMigration`（级别与措辞不变，§2.1 末段）；② #1 在"ADD COLUMN 成功、CREATE INDEX 失败"窄场景下汇总的"成功"数与"跳过"数各比现状少 1（§3.1 硬约束 6 登记项，v4 补齐 `skipped`）；③ **#1/#2 新增**的非法名 `log.warn`——改造前这两条路径**完全没有**白名单校验、也就没有这条日志，改造后按 §4.3 收紧会多出该条（这是收紧的预期可见性增量，不是丢失）；④ **（v8 补）收紧二带来的 #3/#5 null 名日志变化**——现状是 **1 条带堆栈的 `error`**（`:242`/`:444`，`log.error("...迁移失败：{}", e.getMessage(), e)`）且**整轮中断**，改造后变为 **1 条 `warn`**（走非法名同一分支）且**继续处理下一个 schema**。级别（error→warn）、措辞、是否带堆栈、以及"后续 schema 是否继续"四项全变，属 §4.3 已批准的行为收紧，人工比对时**不得判为回归**；v7 的"三项且仅此三项"漏登此项，会让该变化在 V8 人工比对中被误判。**（v5 补顺序细节）** 当 #1 枚举列表含 1+ 非法名时，收敛后序列为「开始执行…（`EnumerationReporter`）→「发现 N 个租户 schema」→「跳过非法 schema 名」→ 合法 DDL →「迁移完成」；而现状 #1 在枚举列表含非法名时会直接对该名下发 DDL（无跳过步骤）。人工比对时注意：这条「跳过非法 schema 名」夹在「发现」与 DDL 之间属**预期新增**，不得判为顺序回归。**（v7 建议 7）本判据的取证强度须如实表述**：机器保证只覆盖 `SchemaMigrationRunnerCoverageTest` 的 24 条用例所断言的那些日志（每个 runner 至少一条级别 + #1 的顺序 + #3/#5 的"恰好 1 条" + #1/#2 的两条 DEBUG），**不是**对 9 个 runner 全部日志行的机器全等；其余日志靠"人工比对一次失败场景日志"留证。因此措辞已从"全部日志"改为"关键日志"，避免判据承诺超出可验证范围 | `SchemaMigrationRunnerCoverageTest` 的日志捕获断言（§4.2，appender 需同时挂两个 logger，并按事件索引验证顺序）+ 人工比对改造前后一次失败场景日志，比对结果按 logger 名对齐 |
| V9 | D2 文档同步：`docs/known-improvements-inventory.md` 的 D2 一行已按 §5.3 定稿文案替换，且其中的表数/索引数与 §5.1 实测口径一致（**8 / 14**，v6 订正） | `git diff` 该文件 + `grep` 该行为"4 类 5 处"与"14 个索引" |

---

## 七、风险

| # | 风险 | 等级 | 缓解 |
|---|---|---|---|
| R1 | 骨架把 9 条路径统一后，**一处骨架 bug 同时影响 9 条路径**（原先是 9 份独立实现，故障域分散） | 严重 | §4.1 的 21 个骨架用例是主要防线；**每个有生产路径的取值组合都至少被一个真实 runner 覆盖**（#4 = `CONTINUE`+`STRICT`+`FAIL_FAST`；#3/#5 = `ABORT`+`DOWNGRADE`+`SWALLOW`；#1/#2 = `CONTINUE`+`DOWNGRADE`+`SWALLOW`；#6/#7/#8 = `CONTINUE`+`DOWNGRADE`+`PROPAGATE`；#9 = `CONTINUE`+`ALWAYS_WARN`+`PROPAGATE`）。v4 删除 `StartupFailure` 后组合空间从 2×2×3×3 降到 2×3×3 = 18，其中 5 组有生产路径、13 组无——**其余 13 组无生产路径的组合由骨架用例按正交语义覆盖**（不再需要发明语义，因为骨架对它们的行为由三个开关正交决定，不存在互斥对） |
| R2 | §4.3 的白名单收紧可能让某个存量 schema 从"报错但继续"变成"静默跳过"，掩盖一个真实存在的畸形 schema 名 | 警告 | 收紧后仍打 `log.warn("跳过非法 schema 名：{}")`，可见性不丢；`LIKE 'tenant_%'` 前缀已限制攻击面，畸形名只可能来自有建 schema 权限的身份。**（v6 补）收紧二的风险方向相反**：#3/#5 遇 null 名从"整轮中断（其余租户不迁移）"变成"跳过该条继续"，可见性从 1 条 error 降为 1 条 warn。判断为该变化净收益为正（现状是 NPE 而非有意设计，且"一个脏名让整个 runner 停摆"本身就是 §8-X1 要修的缺陷形态），但必须承认它同时**削弱了该场景的告警强度**，故 §4.2 的 null 名用例必须断言"后续合法 schema 仍收到 DDL"，确保变化被固化而非被遗忘 |
| R3 | #3/#5 的"整轮 try"是缺陷而非设计，本设计把它钉成断言，可能被误读为"已确认正确" | 警告 | §4.2 表格与测试类 javadoc 都必须写明"钉死现状、非认可现状"，并同步登记 §8-X1 |
| R4 | `ToolApprovalDdlConsistencyTest` 反射私有方法，骨架改造若顺手把 `toolApprovalMigrationStatements` 改成 lambda 会让它编译期失败或反射 `NoSuchMethodException` | 警告 | §3.2 把该方法名/签名列为契约；Task 顺序上先跑该测试再动 #4 |
| R5 | 新增 `DdlSyncGuardTest` 的文本解析比对易 flaky（正则漏匹配 → 假绿；格式微调 → 假红） | 警告 | §5.2 定义了 **5 个**解析模式的明确规则（`ADD_COLUMN` / `CREATE_INDEX` / `GRANT_ON_TABLE` / `GRANT_ON_SEQUENCE` / `CREATE_TABLE_COLUMNS`，含 `CREATE_TABLE_COLUMNS` 的切分/跳过规则与 `Pattern.quote` 渲染约定）；§5.3 只做集合级比对、不做文本全等；**四处**已知有意差异显式白名单化；每条断言失败消息必须打印 actual/expected 集合，避免"红了查不出红在哪" |
| R6 | bootstrap 测试目录混有 `*IT.java`（`MultiRetrieveIntegrationIT`、`KeywordRetrievalWiringIT`），若窄范围命令写成 `-Dtest='*Schema*'` 之类通配可能连带触发 | 建议 | 已实测：根 pom 默认 `excludedGroups=integration-test`，`mvn -o -pl company-rag-bootstrap test` 全模块只跑 24 个测试、两个 IT 均未执行。窄范围仍用**逐类列举**（`-Dtest='A,B,C'`），禁用通配；`scripts/check-it-tags.sh` 强制新增 `*IT.java` 必须打 tag，本轮三个新测试类均不以 `IT` 结尾，不受该纪律约束 |
| R7 | **日志回调是新的注入点**：`FailureReporter` / `FatalReporter` / `EnumerationReporter` 由 9 个 runner 各自提供，若某处写错（如 #9 误传 `DOWNGRADE` 的 reporter），日志级别会静默漂移且编译期不报错 | 警告 | `SchemaMigrationRunnerCoverageTest` 为每个 runner 至少断言一次日志级别（§4.2 异常列 + V8）；`OwnerPolicy` 与 reporter 应成对出现，建议在 runner 内以同一处代码同时给出，减少错配；`EnumerationReporter` 只在 #1 有实义，其余 8 处用 `Reporters.of(failure, fatal)` 两参工厂（§3.1），降低写错概率 |

---

## 八、范围外（本轮明确不做）

| # | 项 | 为何不做 |
|---|---|---|
| X1 | 把 #3 `migrateAnswerEvalResultTable` / #5 `migrateDocumentPipelineStateTable` 的整轮 try 改为 per-schema | **是修 bug 不是重构**，会改变失败传播与运维可见性，需独立评审 + 独立提交。本轮先用测试钉死现状（§4.2） |
| X2 | #1 `ADD COLUMN feedback` 缺 `IF NOT EXISTS`（`:70`），靠 `information_schema` 预检查兜底，存在并发/重放窗口 | 行为改动，且现状有预检查，风险可控 |
| X3 | 给 `answer_eval_result` / `tool_approval_request` / `document_pipeline_state` 建单一 DDL 源类（`*Ddl`） | 要同时改 tenant / bootstrap / common / `init.sql` 注释四处，独立重构 |
| X4 | 启用 Flyway 或引入启动期迁移版本表 | §2 方案 C，架构级 |
| X5 | `ExecuteTool` 拆分（993 行，`parseCommand` 80 / `classify` 71 / `resolveSkillScript` 68 / `isPythonExecutable` 62 行超 50 行上限） | 独立设计。它是安全边界（命令解析 + 白名单分类 + skill 脚本路径校验），需先补分支级测试再拆，与本轮 DDL 主题无耦合 |
| X6 | `DocumentPipelineRecover:24/27` 重试次数注释与实际语义相反 | 已在 `2026-11-29-document-pipeline-step-metrics-design.md` §8 登记，不重复处理 |
| X7 | `SchemaMigrationConfig` 拆成多个 `@Configuration` 类 | 拆文件不减重复，且会让"9 条迁移清单"分散，反而降低可读性 |
| X8 | 把 `TenantSchemaMigration` 提升为跨模块可复用（`common` 或 `tenant` 模块公开 API） | 本轮骨架是 `bootstrap` 包私有类，`TenantServiceImpl` 无法复用（评审建议 4）。跨模块抽取需同时定公共 API 契约与依赖方向（`iron-rules` 依赖方向约束），属独立设计；本轮先固化 bootstrap 内形态，避免一次动三层 |

---

## 九、代码审阅分级（自查）

> 本节分六轮留档：**九-A** 为 v1→v2 的第一轮评审结论，**九-B** 为 v2→v3 的第二轮，**九-C** 为 v3→v4 的第三轮，**九-D** 为 v5→v6 的第五轮（v4→v5 的第四轮结论散见各正文段落的"（v5）"标注），**九-E** 为 v6→v7 的第六轮。原稿"严重：无"的判断不成立——每一轮都发现契约级矛盾或判据失效。

### 九-A：v1 → v2（第一轮）

**严重（已在正文修正，此处留档）**：

1. **`Result run()` 与 `asRunner()` 并存**（原 §3.1 vs §3.2）。已删除 `asRunner()`，统一为 `run()` 返回 `Result`，并给出 `@Bean` 方法体的完整形态示例。
2. **`ownerFallback` 语义自相矛盾**（原硬约束 3 "只影响日志级别、不影响是否计入失败" vs 用例 6/11 "不计入失败"）。已把布尔升级为三态 `OwnerPolicy{DOWNGRADE, STRICT, ALWAYS_WARN}`，三条语义各有真实 runner 依据（#1 / #4 / #9）。
3. **日志形态无法"逐项不变"**（原骨架无日志回调）。已新增 `FailureReporter` / `FatalReporter` 两个注入点，并在 §2.1 列出 4 类现状日志形态。特别是 **#9 的 `ALWAYS_WARN`**：原设计若按 `ownerFallback=false` 实现，非权限类异常会从 warn 升为 error，属真实行为回归。
4. **`name` 参数语义矛盾**（"仅用于日志" vs 异常消息需含 `name`）。已改为"日志与 FAIL_FAST 异常消息"。
5. **汇总日志会多打一条**（v2 自查新增）。#1–#5 的汇总日志写在 `try` 内，枚举失败或 `ABORT` 中断时现状**不打印**；若骨架只返回计数、声明方无条件打汇总日志，失败场景会多出一条"成功 0 个"。已通过 `Result.completed` + 硬约束 9 + 用例 19 修正。
6. **构造器参数 8 个，违反 `conventions.md:35`（≤5 个）**（v2 自查新增）。已把 4 个开关收进 `record Spec`，构造器降到 4 个参数。**（v4 注：当时为 5 个参数——`spec` + `action` + 三个 reporter，仍在上限内；`StartupFailure` 删除、`EnumerationReporter` 新增，见 §九-C。v7 再注：该 5 参形态因"骨架拿不到 `JdbcTemplate`"被推翻，三个 reporter 收进 `record Reporters`，构造器回到 4 个参数 `(jdbcTemplate, spec, action, reporters)`，见 §九-E 严重 1。）**

**警告**：

1. **枚举阶段失败语义是第 6 个差异维度**（原稿完全遗漏）。#6–#9 的 `forAllTenantSchemas(...)` 不在 try 内、异常直接冒泡使启动失败；#1–#5 则吞掉。已新增 `EnumerationFailure{SWALLOW, PROPAGATE, FAIL_FAST}` 与骨架用例 14/15/16。
2. **`FAIL_FAST` + `DOWNGRADE` 无生产路径**。原稿为它发明语义并写进测试矩阵；现改为构造期 `IllegalArgumentException` 拒绝（硬约束 7 + 用例 17）。**（v4 注：该防线已随 `StartupFailure` 一并删除，见 §九-C 警告 4。）**
3. **本设计同时做了两件事**（骨架收敛 + 测试覆盖）。二者确有因果（§1.3），但若评审认为风险叠加，可退化为"只做 §4.2 的 24 个 runner 覆盖测试 + §5 守卫，骨架收敛另立一轮"。这个退化版本仍有完整价值，代价是 §1.3 的机制问题不解决。
4. **骨架的 `ABORT` 语义是为两个"疑似缺陷"runner 服务的**。若评审判定 #3/#5 应直接修成 per-schema，则 `SchemaFailure` 枚举可以整体去掉，骨架显著简化 —— 这是本轮**唯一值得先拍板的设计分叉**。

**建议**：

1. 实施顺序按"先补覆盖测试（V0）→ 再抽骨架 → 最后加守卫"，让红灯始终只可能来自一个原因。
2. `DdlSyncGuardTest` 的失败消息务必打印集合差集，否则后续维护者无法判断是漂移还是解析漏匹配。
3. DDL 文本提取为 `SchemaMigrationConfig` 内常量（§3.2）以达成 V1 行数目标，不要为凑行数把 DDL 挪进骨架。**（v6 注：本条后半句仍是正确的硬边界；前半句的"V1 行数目标"已随 §九-D 严重 1 从绝对行数改为"净减少 ≥ 80 行 + 每方法 ≤ 50 行"。常量提取 additionally 成为 §5.2 守卫的前置依赖。）**

### 九-B：v2 → v3（第二轮）

**严重（已在正文修正）**：

1. **V0 判据自相矛盾、不可满足**。v2 的 V0 要求"26 个测试在骨架落地之前提交并全绿"，但这 26 个里有 2 个是 §4.3 的"非法 schema 名 → 零 DDL"断言——它们**正是** §4.3 要引入的收紧，在 v2 代码（#1/#2 无白名单）上必然红。已改为两步：22 条行为等价用例先绿（V0①），2 条收紧断言与骨架同批提交并转绿（V0②），并要求留存收紧断言落地前的红灯输出作为判别力证据。**（v6 注：两步的"先绿后补"结构正确，但 22/24 的条数划分不可取证——取证命令实际输出 24，且登记收紧二后 #3/#5 边界方法也含收紧断言，划分不再成立。V0 已重写为「两次取证均 24 条」，见 §九-D 警告 8。）**（v8 注：v7 的"两次取证均 24 条"仍不闭环——它要求附"骨架落地前的红灯输出"，却把断言写成"与骨架同批追加"。已改为三步式：①行为等价全绿 → ②只追加收紧断言、骨架未入场、留红灯证据 → ③骨架入场全绿，三次均 `Tests run: 24`，见 §4.2 末段与 §6 V0。）**
2. **#4 的汇总日志会整条丢失，硬约束 9 与硬约束 4 冲突**。v2 让 `run()` 在"存在失败 schema"时直接抛（硬约束 4），而硬约束 9 又要求声明方在 `run()` **返回后**按 `completed` 决定是否打汇总日志——抛出时声明方代码根本不执行，`Result.completed=true` 在该场景**不可观测**，现状 `:295-296` 的汇总日志会消失。已拆分抛点：枚举失败留在 `run()` 内（与现状一致），"有失败 schema"改由静态 `throwIfFailed(spec, result)` 在声明方日志之后抛（§3.1 硬约束 4/9、用例 3）。
3. **#1 的 `log.info("发现 {} 个租户 schema: {}", …)`（`:46`）在 v2 契约下无法保留**。该日志需要枚举的总数与列表，而 v2 的 `Result` 只有 `processed` / `failedSchemas` / `completed`——这是 v2 "日志逐项不变"判据下唯一一条**未被登记**的回归。已扩展 `Result.enumerated` / `Result.schemas`（原始未过滤列表，因该日志在过滤之前打印），并加用例 20 钉住。**（v4 注：该方案只解决了"能否拿到数据"，没解决"打印顺序"，已改为 `EnumerationReporter` 回调，见 §九-C 严重 1。）**

**警告**：

1. **#1/#2 的"成功 / 跳过"两个计数无法由 `processed` 单值复现**。`processed` 不区分"加列成功"与"列已存在跳过"，而现状汇总日志是**两个数**。已把 `Action` 返回值升级为 `Outcome{MIGRATED, SKIPPED}` 并新增 `Result.skipped`；同时登记一处**已知数字回归**：现状 #1 在"ADD COLUMN 成功、CREATE INDEX 失败"时 `migratedCount` 已 +1 且不会减回，骨架下 Action 整体抛异常 ⇒ `processed` 不计 ⇒ 该窄场景汇总少 1（§3.1 硬约束 6、§4.3、V8 已知例外②）。
2. **骨架日志的 logger 名会变**。非法名 `log.warn` 进骨架后，logger 从 `SchemaMigrationConfig` 变为 `TenantSchemaMigration`；v2 的 §4.2 只把 appender 挂到前者，非法名相关断言会拿不到事件而假红。已要求 appender **同时挂两个 logger**，并把 logger 名变化登记为 V8 已知例外①（§2.1 末段、§4.2）。
3. **§5.1 的索引计数三处口径均与实测不符**。实测 `buildCreateIndexSql` 内 **13** 个 `CREATE INDEX IF NOT EXISTS`（`:366-388`），`TenantServiceImpl` 全文件 **15** 处（另 2 处 `:96`/`:113` 属 `createTenant` 全文检索段，与 `buildCreateIndexSql` 无关）。v2 的"14 / 16"是拿不同口径互相凑出来的。已订正为 13 / 15 并写明"实施时以 `grep -n` 复核后再写死"。**（v6 注：本条订正本身是错的，v2 的 14 / 16 才是正确口径；本条用的 `CREATE INDEX IF NOT EXISTS` 模式匹配不到 `:382` 的 `CREATE UNIQUE INDEX`。见 §九-D 严重 2。）**
4. **Flyway 证据引用已失效**。`CompanyRagApplication` 现不再 exclude `FlywayAutoConfiguration`（flyway 依赖已整体移除），v2 的"CompanyRagApplication:31 exclude"与"否决 C"的引用点均已订正为类注释 `:27-28`。
5. **§4.2 的用例计数有两种口径**（"24 个"与"24+2=26 个"并存，且 V2 的期望值依赖它）。已统一为**可推导口径**：每 runner 固定 3 条、8 × 3 = 24，收紧断言内嵌在 #1/#2 的边界用例中不另立用例；V2 期望值 69 = 24 + 21 + 24。
6. **构造期校验位置不一致**。硬约束 7 与用例 17 说"`new Spec(...)` 抛"，而 `TenantSchemaMigration` 构造器 javadoc 又写自己抛。已统一到 `Spec` 的紧凑构造器这一唯一校验点。**（v4 注：该校验点已随 `StartupFailure` 删除，见 §九-C 警告 4。）**

**建议**：

1. §5.2 的 `CREATE_TABLE_COLUMNS` 原写"定位首个 `(`"——runner 与 `buildCreateTableSql` 返回的都是含**多张表**的整串，首个左括号属于 `rag_document`，会让守卫比对错表且**可能假绿**。已改为先用正则锁定目标表的 `CREATE TABLE` 再取配对括号，并要求未命中即失败、不得返回空集合。
2. §3.1 的 `@Bean` 示例原本 Action 写成 `schema -> jdbcTemplate.execute(...)`（`void` 兼容写法），与新 `Outcome` 返回值不兼容；已改为显式 `return Outcome.migrated()` 并说明 `jdbcTemplate.execute` 无返回值这一实现细节。
3. 枚举类型跨文件引用需写全限定名或静态导入，已在示例后注明推荐写法，避免 9 处 runner 抄出三种风格。

### 九-C：v3 → v4（第三轮）

**严重（已在正文修正）**：

1. **#1 的「发现 N 个租户 schema」会顺序倒置，且 V8 抓不到**。v3 用 `Result.enumerated` / `Result.schemas` 把枚举结果交回声明方，声明方在 `run()` 返回后打印——此时全部 DDL 日志已输出，该条 info 漂到"迁移完成"之后。现状 `:46` 的位置是**枚举后、循环前**，语义是"接下来要处理这些租户"，倒置后变成"回过头告诉你刚才处理了哪些"。V8 只判级别/条数/措辞，不含顺序，因此这条回归会**静默通过验收**。已改为新增 `EnumerationReporter` 回调（枚举成功、过滤非法名之前调用一次），`Result` 删掉两个字段降到 4 个组件（顺带修掉 W3），V8 增加顺序判据，§4.1 用例 9/17/20 重写、§4.2 #1 增加日志顺序断言。
2. **§5.2「复用既有正则」会产出假绿守卫**。`ToolApprovalDdlConsistencyTest` 的两个正则是为单表定制的：`CREATE_INDEX` 把表名硬编码为 `tool_approval`，拿去解析 `answer_eval_result` / `document_pipeline_state` 得到**空集合**，与同样为空的期望集合 `assertEquals` 直接通过；`ADD_COLUMN` 要求 `IF NOT EXISTS`，而 runner `:70` 是 `ADD COLUMN feedback SMALLINT NOT NULL DEFAULT 0`（§8-X2 明确本轮不加），同样匹配为空。已改为三个模式一律新写通用正则（给出正则原文），并要求每个解析器返回前 `assertFalse(result.isEmpty(), ...)` 自检。
3. **§5.3 第 1 条自相矛盾，第一版必红**。v3 写「守卫只比对索引名前缀与列数」，但 `feedback` 索引两侧是 2 列 vs 1 列，列数必然不等；既然已定性为"已知有意差异"，就不该再对它做会失败的断言。已改为**只比索引名、列部分整体不比对**，差异登记在 javadoc 与 §5.3。

**警告**：

1. **`skipped` 计数回归被漏登记**。现状 #1 的 `skippedCount++`（`:66`）与 `migratedCount++`（`:76`）**都在 `CREATE INDEX`（`:85`）之前**，索引失败时两者都不回退；v3 只登记了 `processed` 少 1，漏了 `skipped` 同样少 1。已在 §3.1 硬约束 6、§4.3、V8 例外② 三处补齐为两项。
2. **V8 例外清单少第三条**。#1/#2 改造前**没有**白名单校验，因此也没有非法名 warn；改造后按 §4.3 收紧会新增该条日志。v3 把例外写成"两项且仅此两项"，与实际不符。已补为三项并说明这是收紧的预期可见性增量。
3. **`Result` 6 个组件违反本设计自引用的规则**。`conventions.md:35` 要求 ≤5 参数，而 v3 的 `Result` 有 `enumerated/schemas/processed/skipped/failedSchemas/completed` 六个。随严重 1 删除两个字段后降到 4 个，规则自洽。
4. **`StartupFailure` 是死开关且命名误导**。v3 把"有失败 schema ⇒ throw"拆到 `throwIfFailed` 后，该开关在 `run()` 内已无任何作用；#4 的枚举失败包装由 `EnumerationFailure.FAIL_FAST` 承担，两者语义重复。名字还会让读者误以为 `run()` 会因失败 schema 抛异常。已**删除**该枚举，`Spec` 从 4 开关降为 3 个；构造器因新增 `EnumerationReporter` 从 4 个参数升为 5 个（`spec` + `action` + 三个 reporter，仍在上限内）。连带删除硬约束 7 的构造期拒绝与用例 17，§2.2 表格与 R1 的组合覆盖说明同步更新。
5. **V1 的「≤300 行」不可达**。按改造后形态粗估约 320–340 行（9 个 `@Bean` 各 15–25 行 + 两个私有方法 40 行 + 两个 DDL 常量 60 行 + 头部 30 行），300 行需要额外抽象，而额外抽象会触碰 §8-X3。已改为 ≤340 行并给出行数构成，要求实测回填。**（v6 注：本条把"≤300 不可达"修成"≤340"仍是不可达的——粗估漏了 78 行 runner javadoc、55 行 Action 分支与 39 行 `tool_approval_request` 文本块，真实落点 500–540。V1 已彻底放弃绝对行数，见 §九-D 严重 1。）**
6. **§5.3 定稿文案把 `tool_approval_request` 记到 `DdlSyncGuardTest` 名下**。该表实际由既有 `ToolApprovalDdlConsistencyTest`（7 个用例）覆盖，本轮守卫只做 2 张表。文档与实现不符会让后续维护者误以为守卫覆盖 3 张表。已订正文案，并在 §5.2 明确 `tool_approval_request` 不纳入新守卫。

**建议**：

1. 骨架类示例缺 `@Slf4j`（骨架要打非法名 warn，必须有 logger），已补。
2. `Result` 的 javadoc 原写"三个集合做 `List.copyOf`"，实际只有 `failedSchemas` 一个集合，已订正。
3. `isOwnerPrivilegeError` 移出 `SchemaMigrationConfig` 后，`:261` 的 `{@link #isOwnerPrivilegeError}` 会失效，已在 §3.2 注明需同步改写为文字说明。
4. `buildCreateIndexSql` 内 `:384` 是 `CREATE UNIQUE INDEX`，通用正则必须覆盖 `UNIQUE` 分支，已写进 §5.2 正则说明。**（v6 注：行号有误，UNIQUE 在 `:382`，`:384` 是普通的 `idx_%s_tool_approval_thread`；`UNIQUE` 分支必须覆盖这一结论不变。见 §九-D 严重 2。）**
5. #7 的「正常」与「边界」两条用例内容高度重合（都是"恰好 2 条"），实施时可合并为一条，用例总数不变（仍按 3 条/runner 计，合并后 #7 用一条方法覆盖两个断言）。**（v6 注：本条不建议合并）** #7「正常」钉的是"恰好 2 条 + 顺序与措辞"，「边界」钉的是"无租户 schema → 零 execute"，两者是不同的失败模式（后者是枚举结果为空时的空转保护）；合并会让"枚举为空仍下发 DDL"这类缺陷失去唯一防线。实施时保持两条。

### 九-D：v5 → v6（第五轮）

本轮评审复核了 §2.1 六维度、§2.2 取值表、§3.1 九条硬约束与 §4.1/§4.2 用例矩阵，**骨架契约与代码逐格一致，未发现新的契约矛盾**。以下问题集中在**验收判据自身**与 **D2 守卫的可实施性**——即"按 spec 验收会得到错误结论"这一类，而非骨架设计错误。

**严重（已在正文修正）**：

1. **V1 的「≤ 340 行」按 v4 自己的行数分解就不可达，且补救指令会把实施者推向两种有害凑数**。v4 的分解（180 + 40 + 60 + 30 ≈ 310）漏了三项：9 个 runner 的 javadoc **78 行**（实测九段各 6/7/4/17/8/6/13/11/6 行）、#1/#2 的 Action 分支逻辑约 **55 行**（`information_schema` 预检查 + 索引下发 + 双计数，必须留在 Action 内）、`tool_approval_request` 的 DDL 文本块 **39 行**（§3.2 只说"换成常量引用"，常量仍在同一文件，v4 的 60 行预算没算它）。补回后是 490 行；逐 runner 逐行估算落在 **500–540**——因为每个 runner 除了搬家 DDL，还要**新增**约 13 行 `Spec` 构造与三个 reporter 回调，而 #3/#5 的 DDL 只是搬家、几乎不省。更糟的是补救指令"应回头核对是否把 DDL 常量拆得过碎"归因错误：真正能凑到 340 的手段只有删 javadoc（丢失 #7「RLS 静默返空」、#8「DBA 以 superuser 执行 V6」等运维契约）与把 DDL 搬出本类（触碰 §3.2 禁令并制造第 4 份 DDL 源）。已把 V1 改为三条互不替代的硬约束：净减少 ≥ 80 行、每方法 ≤ 50 行、不删 javadoc 且 DDL 仍在 `SchemaMigrationConfig` 内（§3.2、V1）。

2. **索引计数 13 / 15 是错口径的产物，正确值 14 / 16；§5.2 的 UNIQUE 索引行号也错**。v3 的"订正"用了 `grep "CREATE INDEX IF NOT EXISTS"`，该模式**匹配不到 `CREATE UNIQUE INDEX IF NOT EXISTS`**，于是漏掉 `TenantServiceImpl:382` 的 `idx_%s_tool_approval_toolcall`；v3 还把自己的漏计当成 v2 的错误写了"14 / 16 是凑出来的"。实测 `buildCreateIndexSql` 内 **14** 个（`:366-372`、`:374`、`:376`、`:378`、`:382`(UNIQUE)、`:384`、`:386`、`:388`），全文件 **16** 处。影响面：守卫的覆盖度基数、`CREATE_INDEX` 正则的 `UNIQUE` 分支必要性、V9 的 grep 判据，以及"守卫是否漏掉唯一索引"这一实质风险。已订正 §5.1（含复核命令 `grep -n "CREATE .*INDEX"`）、§5.2（UNIQUE 在 `:382` 而非 `:384`）、§5.3 定稿文案与 V9，并在 §九-B 严重 3 加了回退标注。

3. **§5.2 的 GRANT 断言与代码形态不符，第一版必红或退化为真空通过**。实测三表 GRANT 形态互不相同：`answer_eval_result` 两侧都有（runner 表级 `:230` + 序列 `:231`；tenant 侧**仅序列** `:274`）；`document_pipeline_state` runner 侧有表级 `:433`，而 `TenantServiceImpl:307-327` 对该表**完全没有 GRANT**（授权走 `createTenantSchema:161-165` 的 `ON ALL TABLES IN SCHEMA` 批量语句，内联字符串不可反射）。照原文"两侧都存在 GRANT"写 → 该表必红；改成"两侧所有 GRANT 角色合法" → tenant 侧解析出空集合时 `assertTrue(allMatch)` 真空通过。已改为按表分别指定断言、tenant 侧缺省登记为已知差异（§5.2 表格 + §5.3 差异清单第 4 条）。

4. **执行载体 plan 文档仍停在 v2 形态，含两处会改变行为的取值，照 plan 施工会直接违反本 spec 的总判据**。plan 的 Task 4 把 #6/#7/#8 写成 `EnumerationFailure.SWALLOW`（现状 `:461`/`:498`/`:538` 的调用在 try 之外，枚举异常**上抛**），又把 #9 写成 `ownerFallback=false` + Action 内 `try/catch` 吞异常（绕过 `ALWAYS_WARN` + `PROPAGATE`，即 `:291` 的 per-schema error 与 `:295` 的失败汇总语义被改掉）。这两处不是文档陈旧，是**行为改动**，而本 spec 的总判据正是"行为等价"。已在文首登记该两步作废、以 §2.2 取值表为唯一依据，并要求 plan 同步。

**警告（已在正文修正）**：

1. **#3/#5 的 null schema 名行为变化未登记**。`:201`/`:405` 的判定是 `!schemaName.matches(...)`，null 时**先 NPE**、被整轮 catch 捕获 → error 带堆栈 + 后续 schema 全不执行；骨架统一为 `schema == null || !matches(...)` 后变成 warn 跳过、继续下一个。§4.3 原只登记了"白名单覆盖 #1/#2"这一处收紧，实际是两处。已补为第二条收紧并纳入 §4.2 的 #3/#5 边界用例（各含一条 null 名断言）。

2. **§2.1 的日志形态表把 #1/#2 的 per-schema 失败误归为"error 带堆栈"**。实测 `:93`、`:169` 是 `log.error("…迁移失败：{}", schemaName, e.getMessage())`——**不带 `e`**；带堆栈的是整轮兜底 `:102`、`:178`。表格原写法会让实施者给 #1/#2 的 `failureReporter` 传上 `e`，V8 的堆栈判据反而查不出（它只判级别与条数）。已在表内区分并加脚注。

3. **V2 的期望值 69 与"`DdlSyncGuardTest` 另计"互斥**。69 = 24（基线）+ 21（骨架）+ 24（新 runner 覆盖），已含本批全部新增；若 `DdlSyncGuardTest` 也算"另计"，实际总数 > 69，`Tests run: 69` 这条判据永不成立。已改为「V2 在 `DdlSyncGuardTest` 落地**之前**取证，期望 69；该守卫落地后以其实测用例数 + 69 回填新期望值」。

4. **V8 的"失败场景不打印汇总日志"只对 #1–#5 成立**。#6/#7/#8/#9 无 fail-fast、汇总日志在 try 外，枚举成功后汇总日志照打（即使部分 schema 失败）。原文一律不打印会让 #6–#9 的漏打通过验收。已按 runner 分别写明。

5. **§1.1 与 §5.1 把 `init.sql:267-274` 的内容归属写错**。该段注释讲的是 `rag_session.feedback`（`:269`）与 `eval_regression_report`（`:272`）；`grep -in answer_eval sql/init.sql` **零命中**——`answer_eval_result` 在 `init.sql` 里根本没有出现。结论（该表只有代码驱动一条路径）不变，但作为"该通道真实地位"的证据必须准确，否则后来者按图索骥找不到对应注释。已订正两处并同步 §5.3 差异清单第 2 条。

6. **§5.2 未定义 runner 侧 DDL 文本的获取方式，三组断言里两组落不了地**。既有先例是反射私有方法取文本，但 #6/#7 的 DDL 内联在 lambda 的文本块（`:205-231`、`:409-434`），#1 的 `ADD COLUMN` 同样内联（`:70`）——**没有方法可反射**。已指定：#3/#5 依赖 §3.2 的 `ANSWER_EVAL_RESULT_DDL` / `DOCUMENT_PIPELINE_STATE_DDL` 常量提取后走 `getDeclaredField`，#1 改用 mock `JdbcTemplate` + `ArgumentCaptor` 捕获 `execute` 参数；并登记 §3.2 的常量提取是本守卫的**前置依赖**（v5 未记录该耦合）。

7. **#3/#5 的 `failureReporter` 与 `fatalReporter` 必须逐字同文案，spec 只说了一半**。现状 `:240`/`:242` 与 `:442`/`:444` 是同一句 `"answer_eval_result 表迁移跳过 DDL（…）：{}"` / `"…失败：{}"`，仅级别 warn/error 之差。§3.1 硬约束 5 只约束了 `fatalReporter`，未约束它与 `failureReporter` 的文案一致性，容易被实现成两套措辞。已在 §3.1 补齐并纳入 §4.2 的 #3/#5 断言。**（v8 撤销本条结论）** 原文把两条日志说成"同一句、仅级别之差"是事实错误——`:240` 是 `log.warn("…跳过 DDL（无表属主权限…）：{}", e.getMessage())`、`:242` 是 `log.error("…迁移失败：{}", e.getMessage(), e)`，措辞、占位符与是否带堆栈都不同。因此"复用同一份文案常量"不可行（见 §九-F 严重 2），现行约束改为「各自沿用原文案 + 均不含 schema 名 + 恰好 1 条」。

8. **（落地 §4.3 时新暴露）V0 的"22 条 → 24 条"两步口径自身不可取证**。v3 在 §4.2 同时写下"第 ① 步是 24 条中除这 2 个方法外的 22 条先绿"与"不采用整体延后这 2 个方法的写法"——两者互斥；且取证命令 `-Dtest=SchemaMigrationRunnerCoverageTest` 一旦类里有 24 个 `@Test` 就会输出 `Tests run: 24`，V0 期望的 `Tests run: 22` **永不出现**。登记收紧二后问题更严重：#3/#5 的边界方法同样含收紧断言，"除这 2 个方法外"的划分已不成立。已重写为「第 ① 步提交全部 24 条方法、4 个边界方法只写行为等价断言 → 第 ② 步同批追加收紧断言」，**两次取证均为 `Tests run: 24`**，数字唯一（§4.2 末段、§4.3、V0）。

**建议**：

1. §5.2 的"三条强制自检"只覆盖三个解析器，RLS / GRANT 类 `contains` 断言在空输入上仍会真空通过。已要求这类断言的输入先过"目标表语句片段提取器"并 `assertFalse(isBlank())`（§5.2）。
2. V1 的实测行数应在骨架落地后回填，避免 spec 长期挂一个粗估值；已把"实测回填"写进 V1 的执行方式列。
3. §九-C 建议 4 的 `:384` 行号与 §九-B 严重 3 的 13 / 15 计数属历史评审记录，已就地加回退标注，避免后来者按历史记录写死错误数字。

### 九-E：v6 → v7（第六轮）

本轮复核了 v6 的全部事实性断言（9 个 runner 行号、白名单 4 处正则、`buildCreateIndexSql` 内 14 / 全文件 16 个索引、`:382` 唯一索引、基线 24 个测试、日志形态与失败语义），**均与 HEAD `c8d5000` 的实际代码一致**。问题集中在骨架契约与验收判据自身。

**严重（已在正文修正）**：

1. **骨架拿不到 `JdbcTemplate`，照 v6 写出的骨架无法枚举 schema**。v6 的构造器是 5 参 `(spec, action, failureReporter, fatalReporter, enumerationReporter)`，没有任何数据库入口；但硬约束 1 要求骨架自己执行 `queryForList("SELECT schema_name FROM information_schema.schemata …")`，§4.1 用例 11/14/15/16 也要求桩化 `queryForList`，声明方示例（§3.1）同样没传 `jdbcTemplate`。现有 `forAllTenantSchemas`（`:619-632`）正是靠注入的 `jdbcTemplate` 才枚举得出来。若补成第 6 参即违反 `conventions.md:35`（≤5 参数），并推翻 §3.1 关于"5 参正好卡上限"的论证。**修法**：三个日志回调收进 `record Reporters(FailureReporter, FatalReporter, EnumerationReporter)`，附两参工厂 `Reporters.of(failure, fatal)`（内部补 `raw -> { }`）；构造器改为 4 参 `(JdbcTemplate, Spec, Action, Reporters)`；枚举 SQL 提为 `static final String TENANT_SCHEMAS_SQL`。§4.1 首段、§3.1 示例、R7 已同步。

2. **V1 的「每个方法 ≤ 50 行」与 §3.2 自己承认的 55 行 Action 冲突，判据在实施末期必然被迫临时放宽**。这与 v6 修掉的"≤340 行不可达"是同一类"判据自身会失败"的缺陷，只是换了个维度；spec 全程没定义"方法行数是否含 lambda 体"。**修法**：明确口径为"按方法声明体统计、lambda 体内行不计入"，并**额外加一条**"单个 lambda 体 ≤ 50 行"防止用 lambda 藏行数；据此 #1/#2 的 55 行 Action 必须把 `information_schema` 预检查抽成 `private boolean feedbackColumnExists(String)` / `private boolean userIdIsNotNull(String)`，Action 降到约 45 行。该抽取不改 SQL、不新增 DDL 源、不触碰 §3.2 禁令。§3.2 V1 段与 V1 判据已同步。

**警告（已在正文修正）**：

3. **#1/#2 的两条 `log.debug` 未登记归属，V8 缺覆盖**。`SchemaMigrationConfig:65`（"已存在 feedback 列，跳过"）与 `:141`（"user_id 已是 NOT NULL，跳过"）是列/约束存在性判断分支内的 debug 日志（**v8 订正**：v7 本条误写 `:68`/`:151`，`:68` 实为 `// 添加 feedback 列` 注释行、`:151` 已越过该 runner），§4.2 的 24 条用例矩阵没有任何一条断言它们，V8 例外清单也没提。改造后它们应留在声明方的 Action 内（硬约束 8 禁止骨架打日志）。已在 §4.2 增加一行"#1/#2 额外"用例，要求 `ListAppender` 设 `Level.DEBUG` 后断言恰好 1 条且级别为 DEBUG。

4. **§5.2 的 `ADD_COLUMN` 正则只捕获列名，"类型/默认值一致"（§5.3 第 3 条）无法落地**。按 v6 的正则写，断言只能比列名，`SMALLINT` / `NOT NULL` / `DEFAULT 0` 三项差异全部漏判——典型的"断言看起来存在、实际是空断言"。已给正则补第 2 组（类型 + 约束原文），新增 `ADD_COLUMN_TYPE` 归一化规则（折叠空白 → 转大写 → 去行尾 `,`/`;`，保留 `NOT NULL` / `DEFAULT`），并在 §5.3 第 3 条补"tenant 侧该列在 `CREATE TABLE` 表体内、须走列定义原文比对"的说明。

5. **`answer_eval_result` 的 tenant 侧唯一 GRANT 是序列授权，按表名定位的片段提取器捕获不到**。`TenantServiceImpl:274` 是 `GRANT USAGE, SELECT ON SEQUENCE %s.answer_eval_result_id_seq`，而 v6 只有按表名匹配的 GRANT 提取逻辑，`ON SEQUENCE` 不进片段。结果是"两侧都存在 GRANT"要么因片段为空而红、要么静默漏判。已新增 `GRANT_ON_SEQUENCE` 解析模式（守卫解析模式 3 → 5），并调整自检：`document_pipeline_state` 的序列模式本就应返回空（§5.3 第 4 条已登记差异），该组合跳过自检并注释理由。

6. **`CREATE_TABLE_COLUMNS` 正则字符类里的字面 `%s` 与 `String.format` 冲突**。v6 写作 `[\w"%s.]*\.?<tableName>`，若实现时用 `String.format(pattern, tableName)` 注入表名，`%s` 会被当作第二个占位符，抛 `MissingFormatArgumentException` 或污染模式。已去掉该 `%s`，并统一规定"表名用 `Pattern.quote(tableName)` 字符串拼接注入，本类正则禁止用 `String.format` 渲染"。

**建议（已在正文修正）**：

7. **V8 的取证强度与"全部日志逐项一致"不匹配**。机器保证只覆盖 24 条用例所断言的日志，#1/#2 的两条 debug 与部分 runner 的非关键日志靠人工比对。已把 V8 措辞从"全部日志"改为"关键日志（开始 / 汇总 / 失败 / 枚举期 / 跳过）"，并在取证列写明"机器断言范围 + 人工比对留证"的分工，避免判据承诺超出可验证范围。

8. **`ListAppender` 的 `start()` 与 `setAdditive(false)` 恢复细节未写**。logback 的 `ListAppender` 不 `start()` 就不收事件；只保存 `Level` 不保存 `isAdditive()` 会让后续测试类日志重复冒泡。已在 §4.2 补三条工具方法必须遵守的细节。

9. **`EnumerationReporter` 收进 `Spec` 的权衡结论被推翻**。v5 以"`Spec` 混入策略与日志两类职责"否决该方案，但严重 1 表明骨架必须额外持有枚举来源，继续靠"5 参 + 4 参便利重载"硬卡上限已不可行。本轮采纳"回调聚合"（`Reporters`），`Spec` 仍只承载策略开关，§2.2 表格与 `Spec` 的一一对照性不受影响；v5 的权衡记录已在 §3.1 就地作废并说明理由。

### 九-F：v7 → v8（第七轮）

本轮逐格复核了 v7 的骨架契约（4 参构造器 + `Reporters`、`TENANT_SCHEMAS_SQL`、`Outcome` 双计数、`throwIfFailed`）与全部事实性断言。骨架契约本身成立，**问题集中在"验收判据与现状互斥"和"文档同步失效"两类**：前者会让实施者在第 ① 步就拿到无法解释的红灯，后者会让照 plan 施工的人直接编译失败。

**严重（已在正文修正）**：

1. **V0 第 ① 步自相矛盾：把"基线必红"的断言列为"行为等价断言"**。§4.2 末段（v7 时位于 `:493/:496`，v8 重写后见该节「与 V0 三步提交的衔接」段）把「非法名 → 零 DDL」写进第 ① 步的行为等价断言集合，但 §4.3 与 V0 又明确 #1/#2 的非法名断言"在基线上必然红"。实施者按第 ① 步提交后必然看到红灯，而第 ① 步的红灯按定义只允许来自"测试写错"，于是会陷入"改测试直到变绿"的错误方向——恰好把要固化的收紧断言改掉。**修法**：第 ① 步的行为等价断言只保留 #3/#5 的非法名（现状 `:201`/`:405` 已有白名单，基线绿），#1/#2 非法名与 #3/#5 null 名一律只在第 ② 步追加（§4.2 末段与 #1/#2/#3/#5 边界行、§4.3）。

2. **#3/#5 两个 reporter「必须逐字同文案」与现状冲突，且与 V8「措辞不变」互斥**。v6/v7 要求两个回调"复用同一份文案常量"，但同一段自己承认现状两条措辞本就不同（`:240` "…跳过 DDL（无表属主权限…）" vs `:242` "…迁移失败：{}"）。一份常量承载不了两句文案，强制统一必然改掉其中之一 ⇒ 直接违反 V8 例外①以外"措辞逐字不变"的主判据，且没有任何例外条目覆盖它。**修法**：改为「两个回调**分别沿用各自原文案**（含占位符个数与是否带 `e`），共同约束只有两条：均不含 schema 名、每次失败恰好 1 条」（§3.1 警告 7 段、§4.2 #3/#5 行）。

3. **V8 例外清单漏第四项（收紧二的日志变化）**。V8 写「已知例外三项且仅此三项」，但 §4.3 收紧二把 #3/#5 的 null 名从「1 条带堆栈 `error` + 整轮中断」改成「1 条 `warn` + 继续下一个」，级别、措辞、堆栈、后续行为四项全变。人工比对时这条变化无处归属，只能被判成回归。**修法**：补例外④并写明四项差异（V8 行）。

4. **plan 未按 v7 同步，照 plan 施工会编译失败**。spec 末段称"plan 已按本 spec 同步"，实测 plan 的 v6 对齐说明仍写 5 参 `(spec, action, failureReporter, fatalReporter, enumerationReporter)`，Task 1 第 2 步更写成 6 参 `(jdbcTemplate, name, action, schemaFailure, startupFailure, ownerFallback)`——同时含 v4 已删除的 `startupFailure`、v2 已改语义的 `ownerFallback` 与已降级为 `Spec` 字段的 `name`。**修法**：plan 对齐说明与 Task 1 统一改为 4 参 `(jdbcTemplate, spec, action, reporters)` + `Reporters.of(failure, fatal)`，并删除旧构造器与 `ownerFallback` 开关表。

**警告（已在正文修正）**：

5. **#1/#2 的 DEBUG 日志行号错**。v7 写 `:68`/`:151`，实际 `:65`（"…已存在 feedback 列，跳过"）/`:141`（"…user_id 已是 NOT NULL，跳过"）；`:68` 是 `// 添加 feedback 列` 注释行，`:151` 已越过 #2 的判定分支。行号是 V8 人工比对的定位依据，错行号会让比对者核对到无关代码后误判"日志已丢失"（§4.2 #1/#2 行、§九-E 第 3 条）。

6. **§3.2 的预检查描述与代码不符**。v7 写 `queryForList` + `isEmpty()`，实际是 `jdbcTemplate.queryForObject(sql, Boolean.class, schemaName)` 后按 `columnExists != null && columnExists`（#1，`:55-62`）/ `Boolean.TRUE.equals(isNotNull)`（#2，`:133-141`）判断。行号 `:63-71`/`:136-144` 亦应为 `:55-62`/`:133-141`。按原文抽 helper 会同时改 API 与 null 语义（`queryForObject` 在列不存在时返回 `false`/`null` 而非空集合），属"抽取即改行为"（§3.2）。

7. **`Result` 的 javadoc 是空承诺**。javadoc 写"构造时对 `failedSchemas` 做 `List.copyOf`"，但片段里的 record 是空体 `record Result(...) {}`，没有紧凑构造器 ⇒ 照抄即不可变承诺失效，且 `Result` 会被 `throwIfFailed` 与测试双重持有、误改风险真实存在。**修法**：片段补紧凑构造器（§3.1）。

8. **`ALWAYS_WARN` 下 `ownerPrivilege` 旗标取值未定义**。§3.1 的接口 javadoc 说"由骨架判定后传入"，同节策略表又说 `ALWAYS_WARN` **不做权限判定**，两处冲突；§4.2 的 #9 用例却断言 `ownerPrivilege=false`，等于用测试发明契约。**修法**：钉死「`ALWAYS_WARN` 恒传 `false`，声明方必须忽略该参数」（接口 javadoc + §3.1 第 3 条）。

9. **§5.2 的计数与自检标题双错**。标题写"5 个解析模式"，表格实为 6 行——`ADD_COLUMN_TYPE` 不是解析器（不解析 DDL，只对 `ADD_COLUMN` 第 2 组做归一化后比对），故正确口径是"5 个解析模式 + 1 条归一化规则"；标题写"三条强制自检"，正文实际只给了第 1 条（解析器非空），另两条（失败消息打印两侧、片段提取器非空白）散在其他段落。**修法**：正文补口径说明，自检段改为三条并列（§5.2）。

10. **V2 的"同步 V0 的取证时点"多余**。V0 的取证命令是 `-Dtest=SchemaMigrationRunnerCoverageTest`（runner 类窄范围），守卫落地不影响其 24 条口径；只有 V2 用全模块 `mvn test` 取证才需要"守卫前后各一次"。该句会让实施者去改一个无需变更的判据（V2 行）。

**建议（已在正文修正）**：

11. **§3.2 的行数估算与硬线关系未写明**。文中既给"逐 runner 估算 500–540"又给"净减少 ≥ 80 行即 ≤ 553"，未说明哪个是判据，实施者会误以为必须落进 500–540。已补：**只认 `wc -l ≤ 553`**，500–540 是估算、541–553 亦通过、> 553 判失败，且不得为落进估算区间删注释或搬 DDL。

12. **V4 的 `grep` 判据会被注释与声明行污染**。裸 `grep -rn 'a-zA-Z_'` 会把 `LEGAL_SCHEMA_NAME` 的 `Pattern.compile` 声明行、javadoc 里引用的正则文本、以及各 runner 的内联 `matches("^[a-zA-Z_...")` 一并计入（骨架未落地前实测 4 处：`:201`、`:279`、`:405`、`:626`），改造后无法区分"只剩骨架一处"与"骨架一处 + 某 runner 仍内联"。已改为带 `Pattern.compile` 前缀的精确计数（应为 1）+ 配套 `matches("^[a-zA-Z_` 内联计数（应为 0）。
