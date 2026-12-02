# 生效失败文档可删除 — 实施计划 v1

Spec: `docs/superpowers/specs/2026-12-02-failed-publishing-document-deletion-design.md`（v1，HEAD `98ee865` 落盘，三段已逐段确认）
范围：`DocumentParseServiceImpl.deleteDocument` 的 `PUBLISHING` 守卫分支 + 放行路径的 state 清理与 warn 日志 + 3 个测试类构造器适配 + `DocumentDeleteGuardTest` 新增 6 例 + 两页 tooltip + `doc-actions-guards.test.js` 新增 1 例 + `.gientech/harness/api-contracts.md` 删除保护段
验证策略：窄范围——只跑 `DocumentDeleteGuardTest`、`company-rag-document` 单模块、`node --test test/doc-actions-guards.test.js`、`scripts/verify.sh`；**不跑全仓 `mvn test`、不跑 `-Pintegration-test`、不跑任何 `*IT.java`**（含本模块的 `DocumentPublishApprovalPipelineIT`）。
基线：HEAD `98ee865`；取证时工作区仅多一个未跟踪文件 `docs/superpowers/plans/2026-12-02-failed-publishing-document-deletion.md`（本计划自身，写于取证之后，**不属于待清理的脏改动**）；2026-12-02 实测取证于 `D:/tmp/CompanyRag`。

> **本计划只钉落地顺序、每步改动点与红绿判据。凡与 spec 冲突，以 spec 为准**；唯一例外是 §0.2 登记的**事实性订正**（行号偏移、matcher 写法、环境口径），这类条目以本文为准并按 Task 7 回写 spec。
>
> **Shell 前提**：本文所有命令含 `-Dtest='A,B'` 与 `grep` 单引号，**必须在 Git Bash 下执行**（本机默认 `cmd` 会把单引号原样传给 Maven，得到「找不到测试类」的假失败）。
>
> **Maven 前提**：本机本地仓库不在 `~/.m2/repository`。所有 `mvn` 命令须带 `-Dmaven.repo.local="$MAVEN_REPO_LOCAL"`，且先 `export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"`（`scripts/verify.sh:29-33` 同源约定）。

---

## 0. 实施前核验（已实地确认，2026-12-02，cwd `D:/tmp/CompanyRag`）

### 0.1 与 spec 一致的事实

| 项 | 实测 |
|---|---|
| `DocumentParseServiceImpl` | 321 行；`@RequiredArgsConstructor` 在 `:45`；7 个 final 字段 `:49-56`（`vectorStore / splitters / documentMapper / chunkMapper / jdbcTemplate / eventPublisher / publishService`）✓ |
| `deleteDocument` | `:165-199`，`@Transactional(rollbackFor = Exception.class)` 在 `:166`；四个拒绝 `if` 在 `:171 / :174 / :177 / :180`；`PUBLISHING` 的 409 字符串在 `:175` ✓ |
| 既有删除三步 | `deleteVectors(id, tenantId)` `:185`；`chunkMapper.delete(QueryWrapper.eq("document_id", id))` `:188-191`；`documentMapper.deleteById(id)` `:195`；`publishEvent(... DELETED)` `:198` ✓ |
| `deleteVectors` 调用形态 | `jdbcTemplate.update(sql, String.valueOf(id), String.valueOf(tenantId))`（`:260`）——varargs **实传 2 个** `Object` ✓ |
| `PipelineStatus.isTerminal()` | `:32-34` = `SUCCESS \|\| FAILED` ✓ |
| `DocumentPipelineStateMapper` | 位于 `com.company.rag.document.pipeline`（非 `mapper` 包），裸 `BaseMapper<DocumentPipelineState>`，零自定义方法 ✓ |
| `DocumentPipelineState` 字段 | `taskId(UUID) / documentId / tenantId / step / status / errorStep / errorMsg / retryCount / createTime / updateTime`（实体 `:21-30`）✓ |
| 构造点数量 | `new DocumentParseServiceImpl(...)` 全仓 **3 处**，全在测试：`DocumentDeleteGuardTest:67`、`DocumentDetailTest:55`、`DocumentParseServiceImplEventTest:46`，均为 7 参 ✓ |
| `DocumentDeleteGuardTest` | 7 例（`@Test` 在 `:88 / :99 / :108 / :117 / :128 / :138 / :150`）；`@MockitoSettings(strictness = Strictness.LENIENT)` 在 `:42`；`assertNoDeleteTouched()` 在 `:79-84`（`verify(jdbcTemplate, never()).update(anyString(), any(Object[].class))` + `verifyNoInteractions(chunkMapper)` + `verify(documentMapper, never()).deleteById(anyLong())` + `verifyNoInteractions(eventPublisher)`）✓ |
| `DocumentParseServiceImplEventTest` | **无** `@MockitoSettings`（默认 STRICT_STUBS）；已用 `when(jdbcTemplate.update(anyString(), anyString(), anyString()))` 桩 2 个 varargs 实参（`:62`），**证明「逐元素 matcher」写法在本仓可用** ✓ |
| `document_pipeline_state` 表结构 | `TenantServiceImpl:307-318`：`create_time TIMESTAMP NOT NULL DEFAULT now()` ⇒ 生产数据 `createTime` 恒非 null；`:320-326` `ENABLE + FORCE ROW LEVEL SECURITY` + `tenant_isolation_pipeline` 策略（`tenant_id = current_tenant_id()`）✓ |
| 无 `document_id` 唯一约束 | 注释实测在 `DocumentPipelineServiceImpl:153`（spec 写 `:154`，见 §0.2-2）✓ |
| 既有两处「取最新一条」读法 | `assembleStatuses` 的 `toMap` 合并器 `:155-162`（`!ta.isBefore(tb)` 取 `create_time` 最大）；`findTaskIdByDocumentId` `:356-363`（`orderByDesc(create_time)` 取 `list.get(0)`）✓ |
| `SUCCESS + PUBLISHING` 悬空对账 | 候选 SQL 实测在 `DocumentPipelineCompensation:192`（`s.status='SUCCESS' AND d.status=2 AND d.publish_status='PUBLISHING'`）；`reconcilePublished` 调用点 `:274` ✓ |
| 自愈 CAS 抢占 | `dispatch` 先上限守卫 `:188-190` 再 `claim` `:192-195`；claim SQL `:216-222`：`UPDATE ... SET status='VECTORIZING' ... WHERE task_id=... AND tenant_id=... AND status='FAILED' AND retry_count < maxRetries`，`:227` 判 `updated == 1`；`max-retries` 默认 3 在 `:78-80` ✓ |
| 后置段失败落 `FAILED` + `PUBLISHING` 悬空 | `PipelineStepExecutorTemplate:206` javadoc 原文一致；`catch (PipelineNotFoundAfterDelete e)` → `stateMapper.deleteById(taskId)` 在 `:226-230`；`VectorizeStep:46-49` 文档为 null 即抛 `PipelineNotFoundAfterDelete` ✓ |
| `retryStep` 后置段补跑 | `:250-267`（判据含 `error_step == "VECTORIZE"`，改 `VECTORIZING` 后 `submitVectorize`）；全流程重放前的发布态断言 `:270-275`（非 `NONE`/`REJECTED` 直接抛）✓ |
| 前端两处 tooltip | `index.html:475-476`、`documents.html:77-78`，两页旧文案逐字相同；`grep -c "publishStatus === 'PUBLISHING'"` 两页各 **1** 处（正则锚点唯一性成立）✓ |
| 两页 `v-if` 写法差异 | index 多一个 `combineStatus(doc).terminal`（`combineStatus:1330` 定义 `terminal = pipelineStatus === 'SUCCESS' \|\| 'FAILED'`，该分支下恒 true）✓ 不删 |
| `documents.html:402` 注释 | 「删除保护会返回 409（待审批/生效中/已上架/已过期禁删）」实测在 `:402` ✓ |
| 后端 `msg` 回显链 | `index.html:865` `ElMessage.error('删除失败：' + (json.msg \|\| ''))`；`documents.html:407` `ElMessage.error(json.msg \|\| ...)` ✓ |
| 旧 tooltip 文案无既有断言 | `grep -rn "暂不能删除\|重跑或联系管理员\|publishStatus === 'PUBLISHING'" frontend-tests/` **零命中** ✓ |
| `api-contracts.md` 待改行 | 删除保护段实测在 `:99`，含「仅 `NONE`/`REJECTED` 可删」✓ |
| **Java 基线（实测）** | `mvn -o -pl company-rag-document test` → `Tests run: 156, Failures: 0, Errors: 0`、`BUILD SUCCESS`；`-Dtest=DocumentDeleteGuardTest` → `Tests run: 7` 全绿 ✓ |
| **前端基线（实测）** | `cd frontend-tests && node --test` → `# pass 87 / # fail 0`；单跑 `test/doc-actions-guards.test.js` → `# pass 27 / # fail 0` ✓ |
| `company-rag-document` test 依赖 | 仅 `spring-boot-starter-test` + testcontainers；Mockito/JUnit5/AssertJ 由 Boot 3.4.4 传递引入 ⇒ **pom 零改动** ✓ |
| `verify.sh` 受影响模块 | `changed_modules()`（`:57-63`）按 `^company-rag-` 过滤 ⇒ 本轮识别出 `company-rag-document` + `company-rag-web`；`changed_frontend()`（`:67-74`）命中后 `:101-107` 跑 `cd frontend-tests && node --test`（全量 88 例）✓ |

### 0.2 对 spec 的事实性订正（不改 spec 任何结论）

1. **`markPublished`/`markRejected` 的合法来源集在 Impl 不在接口**：spec §1.2 表格 #2/#3 引 `DocumentPublishService.java:64` 与 `DocumentPublishServiceImpl.java:101/:106`。实测接口 `:64` 是 `markPublished` 的**方法签名行**（javadoc 不写来源集），真正的来源集在 Impl：`markPublished` → `Set.of(PUBLISHING, NONE)`（`:100-101`）、`markRejected` → `Set.of(PENDING_APPROVAL, PUBLISHING)`（`:105-106`）。**结论不变**（`PUBLISHING` 的正常出口只有 `markPublished`），只是引用应统一指向 Impl。
2. **「表上无 `document_id` 唯一约束」注释在 `DocumentPipelineServiceImpl:153`**，不是 `:154`。`assembleStatuses` 的 `toMap` 合并器起于 `:155`。
3. **`onTenantConnection` 不是「独立连接」，而是池连接 + `SET app.tenant_id`**（`DocumentPublishingSelfHealer:237-252`，`finally` 显式 `SET app.tenant_id = 0`）。spec §3.4-3 的「独立连接自动提交」应读作「**非 `@Transactional` 的自动提交连接**」——结论（与删除事务真并发、靠行锁串行化）不受影响，因为自愈全程不在 Spring 事务内。
4. **spec §7.1 表中「删向量」的推荐 matcher 存在 varargs 歧义风险**。`verify(jdbcTemplate).update(anyString(), any(Object[].class))` 写法在 `assertNoDeleteTouched:80` 只用于 `never()`，**从未被正向验证过**；正向 `verify(...).update(...)` 在 matcher 个数与实参不符时会报「Wanted but not invoked」。**Task 4 改用被本仓实测证明可用的逐元素写法**：`verify(jdbcTemplate).update(anyString(), anyString(), anyString())`（`DocumentParseServiceImplEventTest:62` 用同一形态做桩并通过）。这与 spec §7.1 的口径不冲突——spec 自己写明「matcher 以被验证方法的实际调用形式为准，不照抄下表」。
5. **`PipelineStatus.valueOf(null)` 抛的是 NPE 不是 IAE**。spec §3.2 要求 null 与非法名一律 fail-closed。实现里用**前置 null 判断 + 只 catch `IllegalArgumentException`**，不写 `catch (NullPointerException)`（既满足语义，也避免捕获 NPE 的坏味道）。
6. **`company-rag-web` 侧本轮只改两个 html 模板，但会被 `verify.sh` 纳入 Maven 测试**。已核实 `company-rag-web/src/test` 下**无任何测试读 `index.html` / `documents.html`**（`grep -rln "index.html\|documents.html" company-rag-web/src/test` 零命中）⇒ 模板改动不会打红 Java 测试。`-pl company-rag-web -am -DskipTests install` 已实测 `exit=0`，Task 6 的 `-pl company-rag-web test` 可直接跑。
7. **`assertDoesNotThrow` 会把未预期异常转成 Failures，不保留 Errors 口径**（spec §7.3 ① 与本文 Task 1 红灯判据的成立前提）。本机 jar 字节码实测（`junit-jupiter-api-5.10.0` + `opentest4j-1.2.0` + `surefire-junit-platform-3.5.6`）：
   - `AssertDoesNotThrow.assertDoesNotThrow(Executable, Object)`：`catch (Throwable)` → `UnrecoverableExceptions.rethrowIfUnrecoverable` → `createAssertionFailedError(...)`（返回 `org.opentest4j.AssertionFailedError`）→ `athrow`；
   - `public class org.opentest4j.AssertionFailedError extends java.lang.AssertionError`；
   - `RunListenerAdapter.executionFinished`：先算 `getThrowable().filter(AssertionError.class::isInstance).isPresent()`，FAILED 分支据此 `testFailed`（计入 **Failures**）或 `testError`（计入 **Errors**）。
   ⇒ 用例 1 **必须裸调 `deleteDocument`**，红灯才落在 `Errors: 1`；包了 `assertDoesNotThrow` 会变成 `Failures: 1, Errors: 0`。这是**取证口径订正，不改任何设计结论**（判据「恰好红 1 条、红在该用例」与绿灯判据 `Failures: 0, Errors: 0` 均不受影响）。

### 0.3 落地期新发现（spec 未覆盖，本计划必须处理）

| # | 发现 | 等级 | 处置 |
|---|---|---|---|
| N1 | `document_pipeline_state.create_time` 是 `NOT NULL DEFAULT now()`（`TenantServiceImpl:315`），生产数据恒非 null；但**单测里手搓的 `DocumentPipelineState` 可能不设 `createTime`**，比较器若直接 `a.getCreateTime().isBefore(...)` 会 NPE | **警告** | 「取最新一条」的比较器必须 null-safe：`candidate != null && (current == null \|\| candidate.isAfter(current))`，null 视为最旧。Task 4 落地；`DocumentDeleteGuardTest` 的混合态用例**显式给两行都设 `createTime`**，不靠 null 兜底 |
| N2 | 4 个拒绝分支共用同一句 409 字符串。若在 3 个新分支里各抄一遍字面量，`conventions.md` 的重复字面量问题之外，后续改文案必然漏改 | **建议** | 抽 `private static final String PUBLISHING_DELETE_DENIED`，取值**逐字等于** `:175` 现串。Task 4 用 grep 断言该串在文件中恰好出现 1 次（在常量里），且 `git diff` 显示原行只是被常量名替换 |
| N3 | `create_time` **并列**且一行 `FAILED` 一行 `SUCCESS` 时，放行与否取决于取行次序 | 建议 | 安全性不受影响：两行都是终态 ⇒ 无在途执行体；`SUCCESS` 侧最坏后果是启动补偿的 `reconcilePublished` 对已删文档 CAS 更新 0 行（`DocumentPublishServiceImpl:129-132` 的 `UpdateWrapper` 带 `eq("publish_status", PUBLISHING)`，文档行已不存在）。**不额外加规则**（spec §3.2 明确「此时取行次序不影响安全性」），只在比较器注释里写明该结论 |
| N4 | 放行路径新增的 `stateMapper.delete` 对 `NONE`/`REJECTED` 分支同样生效（spec §4.4 的「顺带覆盖」），既有 `none_document_can_be_deleted` / `rejected_document_can_be_deleted` 两例**没有**断言 `stateMapper` 零调用 | 建议 | 不新增断言（这两例断言逐字不动是 spec §7.1 的红线）。`stateMapper.delete` 返回 0（Mockito 默认）不影响其通过；`verify(documentMapper).deleteById(DOC_ID)` 仍绿 |
| N5 | `DocumentParseServiceImplEventTest` 是 STRICT_STUBS，其 `deleteDocument_shouldPublishDeletedEvent` 走 `publishStatus == null` → 四个 `if` 全不命中 → 直达删除四步，`stateMapper.delete` 会被真实调用 | **警告** | 该类**只补第 8 个构造参数、不得加任何 `when(stateMapper...)` 桩**（spec §7.3 末段已预警）。`@Mock DocumentPipelineStateMapper stateMapper` 未被 stub 不构成 `UnnecessaryStubbingException` |
| N6 | `scripts/verify.sh` 的前端门禁跑的是 `node --test` **全量**（88 例），不是单文件 | 建议 | 可接受（该文件本就秒级）。Task 6 判据写 `# pass 88`，与基线 87 + 新增 1 对得上；若出现别的用例红，说明 tooltip 改动撞到了语法守卫，先查 `extractInlineScripts` 相关用例 |

---

## 1. 改动清单

| # | 文件 | 改动 | Task |
|---|---|---|---|
| 1 | `company-rag-document/src/main/java/com/company/rag/document/service/impl/DocumentParseServiceImpl.java` | 新增 `private final DocumentPipelineStateMapper stateMapper`（第 8 个 final 字段，追加在 `publishService` 之后）；`PUBLISHING` 分支改为「存在性判定 + 最新一条 FAILED 才放行」；放行路径在 `deleteById` 之后、`publishEvent` 之前追加 `stateMapper.delete(document_id + tenant_id)`；放行时 `log.warn` | Task 2 / Task 4 |
| 2 | `company-rag-document/src/test/java/com/company/rag/document/DocumentDeleteGuardTest.java` | 构造器补第 8 参；`assertNoDeleteTouched()` 加 `verify(stateMapper, never()).delete(any())`；新增 6 例（合计 **13**）；既有 7 例断言**逐字不动** | Task 1 / Task 4 |
| 3 | `company-rag-document/src/test/java/com/company/rag/document/service/DocumentDetailTest.java` | 构造器补第 8 参（`:55`），**零其他改动** | Task 1 |
| 4 | `company-rag-document/src/test/java/com/company/rag/document/service/DocumentParseServiceImplEventTest.java` | 构造器补第 8 参（`:46`），**严禁新增 stub**（N5） | Task 1 |
| 5 | `company-rag-web/src/main/resources/templates/index.html` | `:476` tooltip 文案 | Task 5 |
| 6 | `company-rag-web/src/main/resources/templates/documents.html` | `:78` tooltip 文案；`:402` 注释「生效中」→「生效中（管道未失败）」 | Task 5 |
| 7 | `frontend-tests/test/doc-actions-guards.test.js` | 新增 1 例：两页 `PUBLISHING && FAILED` 分支 tooltip 逐字相等且不含「暂不能删除」（27 → **28** 例） | Task 5 |
| 8 | `.gientech/harness/api-contracts.md` | `:99` 删除保护段按 spec §5.3 定稿文案整行替换 | Task 3 |
| 9 | `docs/superpowers/specs/2026-12-02-...-design.md`、`deploy-log.md` | spec 状态回写 + 推送证据登记 | Task 7 |
| 10 | `sql/`、`company-rag-tenant`、`company-rag-common`、`company-rag-rag`、`company-rag-agent`、`company-rag-bootstrap`、`prometheus-rules.yml`、`scripts/`、各 `pom.xml`、`docs/known-improvements-inventory.md`、`DocumentPipelineStateMapper`、`DocumentPipelineService(Impl)`、`DocumentPublishService(Impl)`、`DocumentController`、`DocumentPipelineCompensation`、`DocumentPublishingSelfHealer`、`PipelineStepExecutorTemplate`、`VectorizeStep` | **零改动** | — |

---

## 2. 前置决策（已定，实施时不再讨论）

1. **方案 A**（spec §2）：只放开 `PUBLISHING` 守卫的一个判据分支。不新增端点、不新增状态、不改状态机、不加 `force` 参数、不动权限注解。
2. **判据是「全终态 + 最新一条 `FAILED`」，不是 `isTerminal()`**（spec §3.1）。`SUCCESS` 必须落在拒绝侧。
3. **不复用 `DocumentPipelineService.findTaskIdByDocumentId`**（只返回 `UUID`，拿不到 `status`）。直接注入 `DocumentPipelineStateMapper`（同模块，不违反依赖方向）。
4. **守卫用「一次查全部行 + 内存存在性判定」，绝不沿用「取最新一条」**（spec §3.2）。展示口径（`assembleStatuses`）与守卫口径**刻意不一致**，不得为「统一」而回退。
5. **QueryWrapper 用字符串列名**（`eq("document_id", id)` / `eq("tenant_id", tenantId)`），不用 `LambdaQueryWrapper`。与 `2026-12-01` 计划前置决策 #2 同源：lambda 缓存依赖在纯 Mockito 单测未注册会抛 `can not find lambda cache`。
6. **三个不放行分支复用同一句 409 字符串，不新增文案**（spec §5.1）。字符串以 `private static final` 常量承载（N2），取值逐字等于现 `:175`。
7. **`status` 解析 fail-closed**：`null` 或非枚举名一律按「非终态」处理走 409；只 catch `IllegalArgumentException`，null 用前置判断（订正 §0.2-5）。
8. **state 删除位置固定在 `documentMapper.deleteById(id)` 之后、`publishEvent` 之前**（spec §4.2）。失败即整事务回滚，不留「文档在、管道记录没了」的更坏状态。
9. **删除范围是该文档的全部 state 行**（`document_id + tenant_id` 全删），不只那条 `FAILED`（spec §4.1）。
10. **不删 `index.html:475` 的冗余 `combineStatus(doc).terminal`**（spec §6）。前端不补多行判据，接受 §6 的窄偏差（后端是权威源且 `msg` 已原样回显）。
11. **顺序固定：入口入场（红）→ 契约 → 守卫判定（绿）→ 前端 → 门禁**。第①步只准加字段，严禁夹带 §3 判定逻辑（spec §7.3 红灯证据链的唯一前提）。
12. **`DocumentDeleteGuardTest` 的 `LENIENT` 不得摘除**（spec §7.3）。它是「第①步只红 1 条」的成立前提。

---

## 3. 任务顺序（TDD，逐层转绿）

### Task 0 — 基线：既有测试绿态（已实测，实施时复跑确认）

```bash
cd /d/tmp/CompanyRag
export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
mvn -o -Dmaven.repo.local="$MAVEN_REPO_LOCAL" -pl company-rag-document test
```

判据：`Tests run: 156, Failures: 0, Errors: 0`、`BUILD SUCCESS`（本文 §0.1 已实测）。

```bash
cd frontend-tests && node --test          # 判据：# pass 87 / # fail 0
```

跑不通先修基线，不进入 Task 1。同时留一份工作区快照：`git status --porcelain` **除本计划文件 `docs/superpowers/plans/2026-12-02-failed-publishing-document-deletion.md`（未跟踪，本轮产物）外应为空**；若出现任何其他改动，先与用户确认归属，不带脏改动进入 Task 1。

---

### Task 1 — 红：注入入场 + 6 条新用例（**守卫逻辑一字不改**）

> **spec §7.3 第①步。这一步的唯一允许的生产改动是「加字段」**。加了任何判定逻辑，6 条新用例会全绿，红灯证据链断裂。

1. **生产侧只加字段**（`DocumentParseServiceImpl`，追加在 `publishService` 之后，`:56` 下一行）：

   ```java
   /** 生效失败放行判据的唯一读源：只读 document_pipeline_state，不写管道状态（spec §3.3） */
   private final com.company.rag.document.pipeline.DocumentPipelineStateMapper stateMapper;
   ```

   `@RequiredArgsConstructor` 自动把它追加为构造器第 8 参。**`deleteDocument` 的四个 `if` 与删除三步保持原样，`PUBLISHING` 仍无条件 409。**

2. **3 处测试构造器补第 8 参**（`DocumentDeleteGuardTest:67`、`DocumentDetailTest:55`、`DocumentParseServiceImplEventTest:46`），并在各类补 `@Mock private DocumentPipelineStateMapper stateMapper;`。`DocumentParseServiceImplEventTest` **只加参数与 mock 字段，不得新增任何 `when(...)`**（N5，该类是 STRICT_STUBS）。

3. **`DocumentDeleteGuardTest.assertNoDeleteTouched()` 加一条**：

   ```java
   verify(stateMapper, never()).delete(any());
   ```

   **严禁**加 `verifyNoInteractions(stateMapper)`——守卫本身要读 state，必然产生交互（spec §5.2）。

4. **新增 6 例**（`DocumentDeleteGuardTest`，构造 state 行的私有辅助方法建议如下，`createTime` 必须显式设置——N1）：

   ```java
   private DocumentPipelineState state(String status, LocalDateTime createTime) {
       DocumentPipelineState s = new DocumentPipelineState();
       s.setTaskId(UUID.randomUUID());
       s.setDocumentId(DOC_ID);
       s.setTenantId(TENANT);
       s.setStatus(status);
       s.setErrorStep("VECTORIZE");
       s.setErrorMsg("embedding 服务拒绝该文档内容");
       s.setCreateTime(createTime);
       return s;
   }
   ```

   | # | 用例方法名 | stub | 断言 |
   |---|---|---|---|
   | 1 | `publishing_with_failed_pipeline_can_be_deleted` | `publishStatus=PUBLISHING`；`selectList` 返回单行 `FAILED` | **直接调 `service.deleteDocument(DOC_ID, TENANT)`，不包 `assertDoesNotThrow`**（§0.2-7：包了会把红灯从 Errors 变成 Failures，判据反向）；随后 `verify(jdbcTemplate).update(anyString(), anyString(), anyString())`（§0.2-4）、`verify(chunkMapper).delete(any())`、`verify(documentMapper).deleteById(DOC_ID)`、`verify(stateMapper).delete(any())`、`verify(eventPublisher).publishEvent(any())` |
   | 2 | `publishing_with_running_pipeline_cannot_be_deleted` | 单行 `VECTORIZING` | `BizException` 且 `code==409`；`assertNoDeleteTouched()` |
   | 3 | `publishing_without_pipeline_state_cannot_be_deleted` | `selectList` 返回 `List.of()` | 409；`assertNoDeleteTouched()` |
   | 4 | `publishing_with_success_pipeline_cannot_be_deleted` | 单行 `SUCCESS` | 409；`assertNoDeleteTouched()`（§3.1 悬空对账场景；误用 `isTerminal()` 会漏） |
   | 5 | `publishing_with_mixed_pipeline_states_cannot_be_deleted` | **两行，顺序：`FAILED`(晚) 在前、`VECTORIZING`(早) 在后** | 409；`assertNoDeleteTouched()`（§3.2 存在性判定的唯一判别力证据：退化成「取最新一条」必红） |
   | 6 | `publishing_with_unknown_pipeline_status_cannot_be_deleted` | 单行 `status="WEIRD"` | `assertThrows(BizException.class, ...)` + `code==409`；`assertNoDeleteTouched()`；**不得抛 `IllegalArgumentException`**（JUnit 会把它当未预期异常，`assertThrows(BizException.class, ...)` 直接红） |

   用例 5 的行序刻意把 `FAILED` 放前面：任何「取第一条 / 取最新一条」的实现都会读到 `FAILED` 并放行 ⇒ 该例对两种退化都有判别力。

5. **跑窄范围**：

   ```bash
   mvn -o -Dmaven.repo.local="$MAVEN_REPO_LOCAL" -pl company-rag-document \
     test -Dtest=DocumentDeleteGuardTest -Dsurefire.failIfNoSpecifiedTests=false
   ```

   判据：**`Tests run: 13, Failures: 0, Errors: 1`** —— 唯一红必须是 `publishing_with_failed_pipeline_can_be_deleted`。**该判据成立的前提是用例 1 不包 `assertDoesNotThrow`**（§0.2-7：当前无条件 409，`BizException` 作为未预期异常上抛，Surefire 按「非 `AssertionError`」计入 **Errors**；若包了 `assertDoesNotThrow`，它内部会转成 `AssertionFailedError extends AssertionError`，同一红灯会变成 **Failures: 1, Errors: 0**）。其余 5 条新用例与既有 7 例全绿。
   **计数口径只影响红灯长在哪一列，不影响判别力**：无论 `Errors: 1` 还是 `Failures: 1`，都恰好红 1 条且红在同一条用例上。实施时若看到 `Failures: 1, Errors: 0`，**先查用例 1 是否误包了 `assertDoesNotThrow`**，而不是去改断言。
   **这条红灯是放行分支判别力的唯一证据，必须留存完整输出。** 若红的不止 1 条：先查是不是新用例断言写错（最常见是 varargs matcher 个数，见 §0.2-4 与下方 fallback），**不要去改生产代码**。若一条都不红：说明 Task 1 混进了判定逻辑，回退。
   **matcher fallback（仅在报错形如 `Wanted but not invoked: jdbcTemplate.update(String, Object[])` 且 `Other invoked methods` 里能看到 `update` 时启用）**：把该断言改为 `verify(jdbcTemplate).update(any(), any(), any())`。两种写法的取舍以实际 Mockito 版本的 varargs 匹配行为为准，**不得反向修改生产代码去凑 matcher**。
   该中间态属工作区内步骤，**不单独提交**。

---

### Task 2 — 提交「红灯 + 用例」批次（可选，但推荐）

红灯证据留存后，本可继续。但本仓提交粒度惯例是「测试与实现同批」，故 Task 1 的改动**与 Task 4 合并为一个提交**（commit message 里附红灯输出摘要）。若实施中希望把「注入入场」单独提交，必须先确认 `mvn -o -pl company-rag-document test` 全绿——**Task 1 状态有 1 条红，不可单独提交**。

---

### Task 3 — 契约文档同步（独立、无红绿）

`.gientech/harness/api-contracts.md:99` 整行替换为 spec §5.3 定稿文案（逐字，含「`NONE`/`REJECTED` 直接放行」收尾与「拦截发生在任何删除动作之前」的限定语）：

```markdown
- **删除保护**：`publishStatus ∈ {PENDING_APPROVAL, PUBLISHED, EXPIRED}` 一律拒绝删除，返回 `409`，`msg` 携带当前发布态。`publishStatus == PUBLISHING` 时按该文档的 `document_pipeline_state` 行判定：**全部行均为终态、且最新一条为 `FAILED`** ⇒ 生效流程已终止、无在途执行体，**放行删除并一并清理该文档的全部 `document_pipeline_state` 行**；存在任一行处于非终态、或无任何行、或最新一条为 `SUCCESS` 时返回 `409`。`NONE`/`REJECTED` 直接放行。除 `PUBLISHING` 终态放行外的所有拒绝分支，拦截发生在任何删除动作之前（向量、切片、主记录、管道记录均不留痕）。
```

判据（V3）：`grep -n "仅 \`NONE\`/\`REJECTED\` 可删" .gientech/harness/api-contracts.md` **零命中**；`git diff` 仅 `:99` 一行变化。

> 放在守卫之前落地无风险：契约文档不参与编译，且 spec §5.3 的文案是权威源，先定稿可避免实现与文档来回对齐。

---

### Task 4 — 绿：守卫判定 + state 清理 + warn 日志

1. **抽 409 文案常量**（N2），取值逐字等于现 `:175` 的字符串：

   ```java
   /** PUBLISHING 不放行时的 409 文案：三个不放行分支共用，逐字沿用改造前原文（spec §5.1） */
   private static final String PUBLISHING_DELETE_DENIED =
           "文档正在向量化上架中（PUBLISHING），不允许删除；请稍后重试";
   ```

   `PUBLISHED` / `PENDING_APPROVAL` / `EXPIRED` 三个 `if`（`:171-173`、`:177-179`、`:180-182`）**一个字符都不改**（V4）。

2. **`PUBLISHING` 分支改为**（`deleteDocument` 内）：

   ```java
   if (DocumentPublishService.PUBLISHING.equals(publishStatus)) {
       DocumentPipelineState failed = requireTerminatedPipelineForDelete(id, tenantId);
       log.warn("生效失败文档放行删除（绕过 PUBLISHING 禁删护栏） | documentId={} | tenantId={} | taskId={} | errorStep={} | errorMsg={}",
               id, tenantId, failed.getTaskId(), failed.getErrorStep(), failed.getErrorMsg());
   }
   ```

3. **新增私有方法**（判据顺序严格照 spec §3.2，**不做排序、不依赖并列次序**）：

   ```java
   /**
    * PUBLISHING 守卫的终态例外（spec §3）：仅当该文档的管道行「全部终态 + 最新一条 FAILED」时放行。
    *
    * <p>判据刻意不用 {@link PipelineStatus#isTerminal()} 直接放行——SUCCESS + PUBLISHING 是启动补偿的
    * 悬空对账场景（DocumentPipelineCompensation 的候选 SQL），放行会破坏对账链。</p>
    *
    * <p>存在性判定而非「取最新一条」：表上无 document_id 唯一约束，展示口径取错行只是显示不准，
    * 守卫取错行是放行一次不该放行的删除。</p>
    *
    * @return 那条 FAILED 行，供调用方打 warn 日志
    */
   private DocumentPipelineState requireTerminatedPipelineForDelete(Long id, Long tenantId) {
       List<DocumentPipelineState> rows = stateMapper.selectList(
               new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<DocumentPipelineState>()
                       .eq("document_id", id)
                       .eq("tenant_id", tenantId));
       if (rows.isEmpty()) {
           // 无 state 行即无证据证明「没在跑」，按保守侧拒绝（spec §9 风险 1）
           throw new BizException(409, PUBLISHING_DELETE_DENIED);
       }
       DocumentPipelineState latest = null;
       for (DocumentPipelineState row : rows) {
           if (!isTerminalPipelineStatus(row.getStatus())) {
               throw new BizException(409, PUBLISHING_DELETE_DENIED);   // 确有在途执行体（含 status 非法）
           }
           if (latest == null || isNewerPipelineRow(row, latest)) {
               latest = row;
           }
       }
       if (!PipelineStatus.FAILED.name().equals(latest.getStatus())) {
           throw new BizException(409, PUBLISHING_DELETE_DENIED);       // SUCCESS + PUBLISHING 属悬空对账
       }
       return latest;
   }

   /** status 为 null 或非枚举名时按非终态处理（fail-closed），绝不让 valueOf 的异常逃成 500 */
   private static boolean isTerminalPipelineStatus(String status) {
       if (status == null) {
           return false;
       }
       try {
           return PipelineStatus.valueOf(status).isTerminal();
       } catch (IllegalArgumentException e) {
           return false;
       }
   }

   /** create_time 最大者；null 视为最旧（DB 侧该列 NOT NULL DEFAULT now()，仅测试可能为 null）。 */
   private static boolean isNewerPipelineRow(DocumentPipelineState candidate, DocumentPipelineState current) {
       LocalDateTime tc = candidate.getCreateTime();
       if (tc == null) {
           return false;
       }
       LocalDateTime tn = current.getCreateTime();
       return tn == null || tc.isAfter(tn);
   }
   ```

   import 落地时按文件既有风格收敛（该文件对 `QueryWrapper` 用的是全限定名内联写法，`:159`、`:189`、`:218`，保持一致即可，不额外加 import 制造 diff 噪音）。`PipelineStatus` / `DocumentPipelineState` / `DocumentPipelineStateMapper` 需 import。

4. **放行路径追加第 4 步删除**（`documentMapper.deleteById(id)` 与 `log.info("删除文档记录...")` 之后、`publishEvent` 之前）：

   ```java
   // 4. 清理该文档全部管道记录：生效失败放行路径与「下架 → 删除」路径的孤儿行都在此收敛（spec §4.1/§4.4）
   int deletedStates = stateMapper.delete(
           new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<DocumentPipelineState>()
                   .eq("document_id", id)
                   .eq("tenant_id", tenantId));
   log.info("删除管道记录 | documentId={} | tenantId={} | count={}", id, tenantId, deletedStates);
   ```

   **必须在 `deleteById` 之后**（spec §4.2）：state 删除失败 ⇒ 整事务回滚 ⇒ 文档还在、可重试；反之会留下「文档在、管道记录没了」且无法重跑恢复的更坏状态。

   `failed` 变量非空（`requireTerminatedPipelineForDelete` 只有返回那条 `FAILED` 行或抛异常两种出口，无 null 解引用风险）；其中 `getErrorStep()` / `getErrorMsg()` 在生产数据里**可能为 null**（自愈 `claim` 与 `retryStep` 补跑都会显式清空 `error_*`），SLF4J 占位符打印 null 安全，不需要额外判空。

5. **并发安全复核（不写代码，读代码确认）**：`deleteDocument` 的 `@Transactional` 覆盖全部四步；`jdbcTemplate` 与 MyBatis-Plus mapper 共用同一事务连接；自愈 `claim` 的 `WHERE status='FAILED'` 与删除 `DELETE` 争同一行行锁（spec §3.4）。**不得**为「保险」额外加锁或加 `selectForUpdate`。

6. **跑窄范围**：

   ```bash
   mvn -o -Dmaven.repo.local="$MAVEN_REPO_LOCAL" -pl company-rag-document \
     test -Dtest=DocumentDeleteGuardTest -Dsurefire.failIfNoSpecifiedTests=false
   ```

   判据：**`Tests run: 13, Failures: 0, Errors: 0`**。特别确认 `publishing_with_mixed_pipeline_states_cannot_be_deleted` 为绿（存在性判定而非「取最新一条」的直接证据）。若用例 1 红在 `jdbcTemplate.update` 的 matcher 上，按 Task 1 第 5 步的 matcher fallback 处理，同样不动实现。

7. **不变量反向核对（V4）**：

   ```bash
   F=company-rag-document/src/main/java/com/company/rag/document/service/impl/DocumentParseServiceImpl.java
   git diff -U0 -- "$F" | grep -E '^[-+].*(已上架|PENDING_APPROVAL|EXPIRED)'
   grep -c '文档正在向量化上架中（PUBLISHING），不允许删除；请稍后重试' "$F"   # 判据：1（只在常量里）
   grep -n 'PipelineStatus.valueOf' "$F"
   ```

   判据：第一条 grep **零输出**（三态文案零变化）；第二条输出 **1**；第三条命中 `isTerminalPipelineStatus` 内那一处。

---

### Task 5 — 前端：tooltip + 一致性守卫

> **spec §7.3 第③步。先写测试、跑出红，再改模板**（同一工作区内完成，红判据不留存提交）。

1. `frontend-tests/test/doc-actions-guards.test.js` 在「1. 删除护栏」区块末尾追加 1 例——即 `:60` 的 `index.html 的删除入口必须对 viewer 隐藏` 之后、`:87` 的 `// ---------- 2. 轮询放弃 ----------` 之前（该文件顶部已 `readFileSync` 出 `indexHtml` / `documentsHtml` 两个常量，直接用，不重复读盘）：

   ```js
   // ---------- 1.1 生效失败可删除提示（后端已放开终态放行，两页必须同口径） ----------

   test('两页「生效失败可删除」提示必须逐字一致，且不得回退成旧的禁删文案', () => {
       // 用 [^>]*? 而非 \s+。现网模板属性顺序是 v-if → 换行 → title → style（style 在 title 之后），
       // 两者当前都恰好 1 命中。差别在失败模式：\s+ 要求 v-if 与 title 紧邻，一旦有人在两者之间插入属性
       // 就会 0 命中 → 唯一性断言假红，得再改一次正则；[^>]*? 允许中间有同标签内任意属性，
       // 同时用 [^>] 禁止跨越标签边界，不会误取下一个 span 的 title。
       const RE = /v-if="[^"]*publishStatus === 'PUBLISHING'[^"]*"[^>]*?title="([^"]*)"/;
       const pick = (name, html) => {
           const hits = html.replace(/\s+/g, ' ').match(new RegExp(RE.source, 'g')) || [];
           assert.equal(hits.length, 1, `${name}: PUBLISHING 提示锚点必须唯一，否则断言可能匹配到别的 span`);
           const m = html.replace(/\s+/g, ' ').match(RE);
           assert.ok(m, `${name}: 缺少 PUBLISHING 生效失败提示`);
           return m[1];
       };
       const i = pick('index.html', indexHtml);
       const d = pick('documents.html', documentsHtml);
       // 两页 v-if 写法本就不同（index 多一个恒真的 combineStatus(doc).terminal），故只断言文案相等
       assert.equal(i, d, '两页提示文案不一致：用户会以为两页行为不同');
       assert.doesNotMatch(i, /暂不能删除/, '仍是旧的禁删文案：后端已放开「管道终态 FAILED」放行');
       assert.match(i, /生效失败/);
       assert.match(i, /可直接删除/);
   });
   ```

   跑 `cd frontend-tests && node --test test/doc-actions-guards.test.js` → 判据：**新例红**（`doesNotMatch(/暂不能删除/)` 命中旧文案），其余 27 例绿。红灯来自「防文案改回旧的」这条断言，属预期。

2. 改两处 tooltip 文案为同一句（`index.html:476`、`documents.html:78`），**两处 `v-if` 条件不动**：

   ```
   该文档生效失败，重跑通常仍会失败；可直接删除（将一并清理管道记录）
   ```

3. 改 `documents.html:402` 注释：`（待审批/生效中/已上架/已过期禁删）` → `（待审批/生效中（管道未失败）/已上架/已过期禁删）`。

4. 二次确认弹窗文案（`index.html:844`、`documents.html:391`，均为「删除后不可恢复」那句）**不动**。

5. 判据：

   ```bash
   cd frontend-tests
   node --test test/doc-actions-guards.test.js    # # pass 28 / # fail 0
   grep -c "该文档生效失败，重跑通常仍会失败；可直接删除（将一并清理管道记录）" \
     ../company-rag-web/src/main/resources/templates/index.html \
     ../company-rag-web/src/main/resources/templates/documents.html   # 两页各 1
   ```

---

### Task 6 — 窄验证收口与零改动面核对

```bash
cd /d/tmp/CompanyRag
export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
MV="mvn -o -Dmaven.repo.local=$MAVEN_REPO_LOCAL"

# ① 守卫类（V1）
$MV -pl company-rag-document test -Dtest=DocumentDeleteGuardTest -Dsurefire.failIfNoSpecifiedTests=false
# ② document 模块无回归（V5；基线 156 + 6 = 162，且不触发 DocumentPublishApprovalPipelineIT）
$MV -pl company-rag-document test
# ③ web 模块（本轮只改 html，但 verify.sh 会把它纳入 Maven，先本地确认；install 是把 web 的 5 个上游兄弟模块装进本地仓库，
#    否则下一行 -pl company-rag-web test 无法解析兄弟依赖；-o 已在 $MV 里，不再重复）
$MV -q -pl company-rag-web -am -DskipTests install && $MV -pl company-rag-web test
# ④ 前端（V2）
(cd frontend-tests && node --test test/doc-actions-guards.test.js)
# ⑤ 门禁（V5 之外的仓内门禁，禁止 --no-verify）
bash scripts/verify.sh; echo "VERIFY_RC=$?"
```

判据：① `Tests run: 13, Failures: 0, Errors: 0`；② `Tests run: 162, Failures: 0, Errors: 0`；③ `BUILD SUCCESS`；④ `# pass 28 / # fail 0`；⑤ `[verify] 门禁通过` + `VERIFY_RC=0`（其前端段会跑全量 88 例，N6）。

**零改动面反向核对**：

```bash
git diff --stat -- sql company-rag-tenant company-rag-common company-rag-rag company-rag-agent \
  company-rag-bootstrap company-rag-web/src/main/java company-rag-web/src/test \
  company-rag-document/src/main/java/com/company/rag/document/pipeline \
  company-rag-document/pom.xml prometheus-rules.yml scripts docs/known-improvements-inventory.md
```

判据：**输出为空**。`git status --porcelain` 只应出现：`DocumentParseServiceImpl.java`、3 个测试类、2 个 html、`doc-actions-guards.test.js`、`api-contracts.md`、本计划与 spec、`deploy-log.md`。

---

### Task 7 — 回写 spec 与登记推送证据

1. 按 §0.2 的 7 条订正回写 spec：①§1.2 表格 #2/#3 的引用统一指向 `DocumentPublishServiceImpl:100-101/:105-106`；②`:154` → `:153`；③§3.4-3「独立连接自动提交」改述为「非 `@Transactional` 的自动提交池连接（`SET app.tenant_id`）」；④§7.1 表的删向量 matcher 补注「正向 verify 用逐元素 matcher，`any(Object[].class)` 仅用于 `never()`」；⑤§3.2 的 null 处理写明「前置 null 判断 + catch IAE」；⑥§7.1 命令补 `MAVEN_REPO_LOCAL` 前提；⑦**§7.3 表 ① 行补两句**——「用例 1 必须裸调 `deleteDocument`，不得包 `assertDoesNotThrow`（包了会把红灯从 `Errors: 1` 变成 `Failures: 1`，字节码依据见计划 §0.2-7）」，以及基线工作区口径改为「除计划/spec 自身文件外干净」。
2. spec 状态由「v1（待实施）」改为「v1（已实施 2026-12-02）」，头部登记本轮订正来源。
3. `deploy-log.md` 按仓内既有格式（`### Git Push #NN` + `record_no` / `push_time` / `staged_files` / `push_exit_code` / `remote_head` / `result` / `note`）登记本次提交与推送证据，逐字记录窄验证命令与 `Tests run` 数字，并显式声明「未跑全仓 `mvn test`、未跑 `-Pintegration-test`、未跑任何 `*IT.java`」。
4. 推送属对外可见动作，**须用户明确指示后再执行**；本计划不自行 `git push`。

---

## 4. 手工验收（V6 / V7，需运行中的 app + pgvector）

| # | 步骤 | 判据 |
|---|---|---|
| V6 | 取一个 `publish_status='PUBLISHING'` 且最新 state 为 `FAILED` 的文档，UI 点删除 | 返回 200；`SELECT count(*) FROM tenant_<id>.document_pipeline_state WHERE document_id=:docId` = 0；`rag_document` / `doc_chunk` / `vector_store`（`metadata->>'documentId'`）对应行均为 0；服务端有 §4.3 的 warn 日志 |
| V7 | 取一个 `PUBLISHING` + `VECTORIZING`（或自愈刚 `claim`）的文档，UI 点删除 | 返回 409 且 `msg` 为 `PUBLISHING_DELETE_DENIED` 原文；四类数据零变化 |

psql 取证须先 `SET app.tenant_id = <tenantId>`（RLS `FORCE`，不设身份则 `current_tenant_id()=0` 恒空）。V6/V7 若环境不具备，须在交付说明里显式写「未执行」，不得以单测绿替代。

---

## 5. 风险点（本计划新增或需特别盯防，spec §9 之外）

| # | 风险 | 等级 | 缓解 |
|---|---|---|---|
| P1 | Task 1 顺手写了判定逻辑 ⇒ 6 条全绿、红灯消失，且不会有任何报错提示 | **严重** | Task 1 结束先 `git diff` 生产文件，确认改动**只有字段声明那一行 + import**，再跑测试 |
| P2 | 正向 `verify(jdbcTemplate).update(...)` 的 matcher 个数与 varargs 实参不符 ⇒ 误判「实现没删向量」，进而去改生产代码 | **警告** | 固定用 `anyString(), anyString(), anyString()`（§0.2-4）；首次跑红先核对 matcher，不动实现 |
| P3 | 误给 `DocumentParseServiceImplEventTest` 加 `when(stateMapper...)` 桩 ⇒ 该类独立红（STRICT_STUBS） | **警告** | 该类只加 mock 字段与构造参数（N5） |
| P4 | 测试里手搓 state 行不设 `createTime` ⇒ 比较器 NPE，表现为 `publishing_with_failed_pipeline_can_be_deleted` 红在错误位置 | **警告** | 辅助方法强制传 `createTime`（N1）；比较器仍做 null-safe |
| P5 | 为「统一展示与守卫口径」把 `assembleStatuses` 改成存在性判定，或把守卫改成取最新一条 | **警告** | 两口径**刻意不一致**（前置决策 #4）。`assembleStatuses` 零改动，`git diff` 判据已覆盖 `pipeline` 包 |
| P6 | 用 `isTerminal()` 直接放行 ⇒ `SUCCESS + PUBLISHING` 被删，破坏启动补偿对账链 | **警告** | 用例 4 是该退化的专用探针；实现里 `PipelineStatus.FAILED.name().equals(...)` 是唯一放行判据 |
| P7 | `create_time` 并列且 FAILED/SUCCESS 混杂时放行结果依赖取行次序 | 建议 | N3 已论证安全性不受影响（两行皆终态、无向量写入），不额外加规则 |
| P8 | 前端一致性用例的正则匹配到别的 span ⇒ 假绿 | 建议 | 用例内含「锚点必须唯一」断言（实测两页各 1 处 `publishStatus === 'PUBLISHING'`） |
| P9 | `verify.sh` 把 `company-rag-web` 纳入 Maven，误以为「只改 html 不用跑」 | 建议 | Task 6 第③步已本地先跑 web 模块；§0.2-6 实测其测试不读模板 |
| P10 | 契约文档漏改，文档本身成为下一个误导源 | 建议 | Task 3 独立成步 + V3 的 grep 判据 |

---

## 6. 回滚

本轮**零 SQL、零 DDL、零配置、零跨模块签名变化**（构造器变化只影响 `company-rag-document` 内的 3 个测试类，同批提交）。回滚 = `git revert` 单个提交即可，无数据修复动作。

注意：回滚后**已按新逻辑删除的文档不会回来**（删除本就直接物理删向量/chunk/文档行，非本轮新增行为）；本轮新增的仅是「state 行也一并删除」，回滚后残留的是**未删的 state 行**（比改动前更保守，无消费方受害，`in(docIds)` 已挡在 VO 外）。
