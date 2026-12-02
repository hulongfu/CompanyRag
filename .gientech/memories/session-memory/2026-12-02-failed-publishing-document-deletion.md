---
title: "生效失败（PUBLISHING + 管道 FAILED）文档可删除 — 实施与两轮评审订正"
tags: []
confirmed_by_user: false
---

## Session Title

生效失败文档可删除（`PUBLISHING` 守卫引入管道终态例外）——实施完成 + 两轮评审反馈的文档订正与一次取证错误的显式纠正。

Spec：`docs/superpowers/specs/2026-12-02-failed-publishing-document-deletion-design.md`（v1，状态已回写「已实施」）
Plan：`docs/superpowers/plans/2026-12-02-failed-publishing-document-deletion.md`（未跟踪）
基线 HEAD：`98ee865`

## Current State

- **7 个 Task 全部完成**（Task 0 实施前基线取证 + Task 1/3/4/5/6/7 已落地；Task 2 是「单独提交红灯批次」的可选步骤，按仓内「测试与实现同批」惯例并入 Task 4，本轮未 commit）。
- **窄范围验证全绿**；本轮（最后两轮评审反馈）**零生产代码改动**，只改文档 + 复跑前端守卫。
- **仍未 `git commit`、仍未 `git push`**（推送属对外可见动作，须用户明确指示）。
- 工作区实测：`git diff --stat` → **`11 files changed, 327 insertions(+), 27 deletions(-)`**；`git status --porcelain` 另有一项未跟踪 `?? docs/superpowers/plans/2026-12-02-failed-publishing-document-deletion.md`；`docs/known-improvements-inventory.md` 为 `M`（本轮新增 D4 条目）。
- 待办：V6/V7 手工验收（需运行中的 app + pgvector）**未执行**；全仓 `mvn test`、`-Pintegration-test`、任何 `*IT.java` **均未跑**。

## Task specification

根因：`publish_status = PUBLISHING` 且后置段（向量化/上架）失败时，管道已落 `FAILED`，但发布态没有任何出口可迁移走，删除守卫无条件 409 ⇒ 用户既删不掉、也无法自愈收敛，只能改库。

范围（方案 A，最小改动）：只放开 `deleteDocument` 的 `PUBLISHING` 守卫一个判据分支。不新增端点、不新增状态、不改状态机、不加 `force` 参数、不动权限注解。

判据：`PUBLISHING` 时一次查该文档**全部** `document_pipeline_state` 行 + 内存**存在性**判定 —— 全部行均为终态、且 `create_time` 最新一条为 `FAILED` 才放行；无行 / 任一非终态 / 最新为 `SUCCESS` / `status` 为 null 或非法枚举名 ⇒ 仍 409。刻意**不用** `isTerminal()` 直接放行（`SUCCESS + PUBLISHING` 是启动补偿 `reconcilePublished` 的悬空对账候选）。放行路径在 `documentMapper.deleteById` 之后、`publishEvent` 之前清理该文档**全部** state 行 + 打 `log.warn`。

不变量：`PUBLISHED` / `PENDING_APPROVAL` / `EXPIRED` 三态拒绝行为与文案逐字不变；`NONE` / `REJECTED` 放行不变；零 SQL、零 DDL、零配置、零跨模块签名变化。

## Files and Functions

生产代码（1 个文件）：
- `company-rag-document/src/main/java/com/company/rag/document/service/impl/DocumentParseServiceImpl.java`
  - `:54` `private static final String PUBLISHING_DELETE_DENIED`（三个拒绝分支共用，取值逐字等于原 `:175` 串，全文件该串恰好出现 1 次）
  - `:65` `private final DocumentPipelineStateMapper stateMapper`（第 8 个 final 字段，追加在 `publishService` 之后）
  - `:187` `PUBLISHING` 分支调 `requireTerminatedPipelineForDelete(id, tenantId)`
  - `:215` 放行路径 `stateMapper.delete(...)`（`document_id + tenant_id` 全删）
  - `:236-255` `requireTerminatedPipelineForDelete`：`:237` `selectList`、`:243/:248/:255` 三处 `throw new BizException(409, PUBLISHING_DELETE_DENIED)`
  - `:266` `return PipelineStatus.valueOf(status).isTerminal();` —— **`valueOf` 全文件仅 `:266` 一处**（deploy-log 原写 `:265`，本轮订正为 `:266`）

测试：
- `DocumentDeleteGuardTest.java`（构造器补第 8 参 + `@Mock stateMapper` + `assertNoDeleteTouched()` 增 `verify(stateMapper, never()).delete(any())` + 新增 6 例 = 13 例；既有 7 例断言逐字不动；`@MockitoSettings(LENIENT)` 不得摘除）
- `service/DocumentDetailTest.java`、`service/DocumentParseServiceImplEventTest.java`（**仅**构造器适配；后者 STRICT_STUBS，严禁加 `when(stateMapper...)` 桩）
- `frontend-tests/test/doc-actions-guards.test.js`（新增 1 例，27 → 28 例）

文档：
- `company-rag-web/src/main/resources/templates/index.html`（`:476` tooltip）、`documents.html`（`:78` tooltip + `:402` 注释改「生效中（管道未失败）」）
- `.gientech/harness/api-contracts.md`（`:99` 删除保护段按 spec §5.3 定稿文案替换）
- spec（状态回写 + §0.2 的 7 条订正 + §3.4 完全重写 + §9 风险行重写）、plan（Task 5 正则回写）、`docs/known-improvements-inventory.md`（新增 **D4**，排在 D3 之后，并纳入 P0 优先级排序）、`deploy-log.md`（同日发布记录 + 「设计层遗留」段）

只读引用的关键旁证：
- `company-rag-document/.../pipeline/VectorizeStep.java:69` INSERT 用 `ON CONFLICT (chunk_id) WHERE chunk_id IS NOT NULL DO NOTHING`；`:47` `documentMapper.selectById`、`:51` `chunkMapper.selectList`
- `company-rag-rag/.../retriever/impl/FullTextRetriever.java:39-43` 直接 `jdbcTemplate.queryForList` 查 `vector_store`，**不 join `rag_document`**
- `DocumentPublishingSelfHealer.claim` `:216-222`；`DocumentPipelineServiceImpl:259-266`（`retryStep`）

## Workflow

1. 基线取证（Task 0）→ 注入入场 + 6 例新用例跑出**恰好 1 红**（Task 1）→ 契约文档（Task 3）→ 守卫判定 + state 清理转绿（Task 4）→ 前端 tooltip + 一致性守卫（Task 5）→ 窄验证收口 + 零改动面反向核对（Task 6）→ 回写 spec 与登记 deploy-log（Task 7）。
2. 窄验证命令统一 `mvn -o -Dmaven.repo.local="$MAVEN_REPO_LOCAL"`，先 `export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"`；必须在 **Git Bash** 下跑（`cmd` 会把单引号原样传给 Maven，得到「找不到测试类」的假失败）。
3. 本轮评审订正的做法：先实测取证（`git diff --stat`、`grep -n`、独立 node 脚本复核正则、复跑前端守卫），再改文档；文档改动完成后复跑前端守卫确认无回归。

## Errors & Corrections

1. **给出过一条错误的取证结论（本轮最重要的错误，已在文档中显式登记）**：我曾声称 plan 原稿正则 `\s+title` 在 index / documents 两页「各 0 命中」。该结论**不成立**。原因是用 `node -e "..."` 在 bash 双引号里跑正则时，`\"` 与 `\\\\s` 的转义把正则本身写坏了，产生**假 0 命中**。改用 `write_to_file` 写出独立脚本后 `node /d/tmp/regex-check.js` 实测：OLD（`\s+title`）与 NEW（`[^>]*?title`）两正则、raw 与 compact 两口径下**均各 1 命中**。真实属性顺序是 `v-if="…"` → 换行 → `title="…"` → `style="…"`（`style` 在 `title` **之后**，不在 `v-if` 与 `title` 之间），所以 `\s+title` 本来就能匹配。
   - 纠正方式：**不静默改掉**。plan Task 5 注释与 deploy-log 均显式写明「初版回写注释曾误称原稿两页各 0 命中，该取证有误」并给出复核数字；改用 `[^>]*?` 的真实理由改为「锁死同一标签、防跨标签取到别的 span 的 title、且防将来在 `v-if` 与 `title` 之间插入属性时假红」，**不是**「原稿跑不通」。
2. **deploy-log 行号错**：`PipelineStatus.valueOf` 登记为 `:265`，实测为 **`:266`**，已订正。
3. **spec §3.4 并发论证原稿写反**（原稿称「靠 `document_pipeline_state` 行锁串行化」「读到 `FAILED` 天然排斥自愈已抢占」「不留半套向量」）——三条均不成立，已完全重写（见下节）。
4. 早前实施期已订正并回写 spec 的 7 条（plan §0.2）：引用行号偏移（`:154`→`:153`）、合法来源集在 Impl 不在接口、自愈连接是「非 `@Transactional` 的自动提交池连接 + `SET app.tenant_id`」而非独立连接、varargs matcher 改用逐元素 `anyString(), anyString(), anyString()`、`valueOf(null)` 抛 NPE 故用前置 null 判断 + 只 catch IAE、web 模块会被 `verify.sh` 纳入 Maven、`assertDoesNotThrow` 会把红灯从 `Errors: 1` 变成 `Failures: 1`（用例 1 必须裸调 `deleteDocument`）。

## Codebase and System Documentation

**spec §3.4 并发时序的正确表述（关键，勿再写反）**：竞态成立的前提是「**守卫读在前、自愈 claim 提交在后**」。若 claim 先提交，守卫在 READ COMMITTED 下读到 `VECTORIZING`、直接走 409，竞态**不成立**。正确时序：

1. T1 删除事务 `stateMapper.selectList` 读到 `FAILED`（普通 MVCC 读、**不加行锁**、无锁快照）；
2. T2 自愈 `claim` 的 `UPDATE ... WHERE status='FAILED'` 成功并**提交**（T1 未持该行锁，不阻塞）；
3. T1 删向量 / chunk / `rag_document`，**全程未提交**；
4. T2 后置段 `VectorizeStep:47` 的 `selectById` 与 `:51` 的 `chunkMapper.selectList` **看不到未提交的 DELETE** ⇒ 读到旧 document 与旧 chunk，照常 embed 并 `INSERT INTO vector_store`（压根不会抛 `PipelineNotFoundAfterDelete`）；
5. T1 `stateMapper.delete` 后 commit。

结果：document / chunk / state 全删、**向量残留**，其 `chunk_id` 指向已不存在的 chunk；`FullTextRetriever:39-43` 不 join `rag_document` ⇒ **孤儿向量可被检索命中并进入上下文**。

窗口宽度 = **后置段整个向量化耗时**（`VectorizeStep` 与 `PipelineStepExecutorTemplate` **均无 `@Transactional`**，`selectById` 与 `INSERT` 之间夹 N 次 `embed` 网络调用），**不是**删除事务耗时。仍要求 claim 恰落在守卫读与删除提交之间，概率低但非零。属**时序逻辑推演，未做并发实测**。

**防误判说明（spec §3.4-3 末条，本轮采纳用户建议新增）**：`VectorizeStep:69` 的 `ON CONFLICT (chunk_id) ... DO NOTHING` **兜不住**该场景 —— 去重只在**已提交的冲突行**上生效，T1 的向量 `DELETE` 未提交、T2 看不见 ⇒ 冲突不成立、`INSERT` 照常执行。它防的是「同一 chunk 重复向量化」，**不是**「写入已删除文档的向量」，二者不是同一件事。deploy-log「设计层遗留」段已同步登记同一结论。

**处置**：按最小范围原则本轮**不修复**，仅登记为 `docs/known-improvements-inventory.md` **D4**（排在 D3 之后，纳入 P0 优先级排序）。收敛方向：守卫放行前对该文档 state 行 `SELECT ... FOR UPDATE`，使自愈 `claim` 阻塞至删除提交、`WHERE status='FAILED'` 命中 0 行而让路；代价是守卫多一次带锁查询。人工 `retryStep`（`DocumentPipelineServiceImpl:259-266`）同理落入同一窗口，它只是把「改状态」提前，不构成额外并发保证。

其他既有口径：展示口径 `assembleStatuses`（取最新一条）与守卫口径（存在性判定）**刻意不一致**，不得为「统一」而回退；`document_pipeline_state` 是 `ENABLE + FORCE ROW LEVEL SECURITY`，QueryWrapper 显式带 `eq("tenant_id", tenantId)` 与 RLS 双保险；psql 取证须先 `SET app.tenant_id = <tenantId>`。

## Learnings

- **跨 shell 传正则 / 含反斜杠的模式串时，不要用 `node -e` 内联，写成脚本文件再跑。** bash 双引号里的 `\"` 与 `\\\\s` 转义会把模式本身写坏，产出「看起来像证据」的假 0 命中。
- **错误结论一旦写进 plan 注释与 deploy-log，必须显式登记「初版取证有误」并给出复核数字，不能静默改掉。** 静默修改会让读者以为文档一直正确，也让下一次复核失去锚点。
- 「grep 0 命中」有两大类成因：**模式不匹配**与**模式被写坏**。给出否定性取证结论前，必须先用一个已知能命中的正例验证脚本本身可用。
- 「有唯一约束/有 ON CONFLICT 兜底」不等于「并发安全」：`ON CONFLICT` 是**已提交数据**上的去重，挡不住「对端看不见未提交 DELETE」造成的写入。
- 无 `@Transactional` 的自动提交段，其「窗口宽度」应按该段的**全部外部调用耗时**估算，而不是按相邻事务的耗时估算。
- 时序类风险要写清「前提顺序不可颠倒」，否则读者会把竞态方向写反（本轮就反过一次）。推演未实测的结论必须自带「未做并发实测」标注。
- 窄验证口径要显式声明「未跑什么」：本轮只跑窄范围，不跑全仓 `mvn test`、不跑 IT、不以单测绿替代 V6/V7 手工验收。

## Key results

- 工作区：`11 files changed, 327 insertions(+), 27 deletions(-)` + `?? docs/superpowers/plans/2026-12-02-failed-publishing-document-deletion.md`；**未 commit、未 push**。
- 前端守卫复跑（本轮零生产代码改动下的回归确认）：`cd frontend-tests && node --test test/doc-actions-guards.test.js` → **`# tests 28 / # pass 28 / # fail 0`**（本轮最后一次实跑于 2026-12-02，与文档订正前一致）。
- 窄验证既有结果：`DocumentDeleteGuardTest` `Tests run: 13, Failures: 0, Errors: 0`；`-pl company-rag-document test` `162, F0, E0`；`-pl company-rag-web test` `197, F0, E0`；`bash scripts/verify.sh` 门禁通过。
- 正则复核实测：OLD `\s+title` 与 NEW `[^>]*?title`、raw 与 compact 两口径，两页**均各 1 命中**。
- 文档订正落点核对：deploy-log `PipelineStatus.valueOf` → `:266`（源码实测 `:266`）；plan `:350-354` 正则 + 理由注释；spec §3.4 六条 + `retryStep` 尾句 + `:147` 的 `ON CONFLICT` 防误判说明；spec §9 风险行重写；inventory `:56` D4 行 + `:62` P0 排序句。

## Worklog

1. 定位会话记忆目录 `D:/tmp/CompanyRag/.gientech/memories/session-memory/`，确认其中只有 2026-10-31 另一会话的文件，本轮记忆文件不存在于磁盘。
2. `git status --porcelain` / `git diff --stat` 复核工作区：11 改 + 1 未跟踪，`327 insertions(+), 27 deletions(-)`，与用户给定数字逐字一致。
3. `grep -n "PipelineStatus.valueOf"` 复核源码 → 仅 `:266`；确认 deploy-log `:50` 已登记为 `:266`。
4. 复核 plan `:350-354`：正则已回写 `[^>]*?title`，注释理由为「属性顺序 v-if → 换行 → title → style；两者当前各 1 命中；差别在失败模式 + `[^>]` 禁跨标签」，不再含「0 命中」误述。
5. 复核 deploy-log `:25`：已显式登记「初版回写注释曾误称原稿两页各 0 命中，该取证有误」并给出 OLD/NEW × raw/compact 均各 1 命中的复核数字。
6. 复核 spec §3.4：6 条 + `retryStep` 尾句；`:145` 孤儿向量结论、`:146` `FullTextRetriever:39-43` 不 join、`:147` `ON CONFLICT` 兜不住、`:150` D4 收敛方向；§9 风险行已重写；deploy-log「设计层遗留」段已同步登记 `ON CONFLICT` 防误判说明。
7. 复核源码事实：`VectorizeStep:69` 确为 `ON CONFLICT (chunk_id) WHERE chunk_id IS NOT NULL DO NOTHING`；`FullTextRetriever:39-43` 确为 `jdbcTemplate.queryForList` 直查 `vector_store`。
8. 复核 inventory：`D4` 行位于 `:56`（紧随 `:55` 的 D3），`:62` 的 P0 优先级排序已含 D4 一句。
9. 复跑前端守卫 `node --test test/doc-actions-guards.test.js` → `# tests 28 / # pass 28 / # fail 0`。
10. 写入本会话记忆文件（本文件），未触碰任何项目代码与文档。
