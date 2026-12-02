# 生效失败文档可删除 — 设计文档 v1

日期：2026-12-02
状态：v1（三段设计逐段确认后落盘；已实施，红→绿取证见 `deploy-log.md` 同日实施记录）

> 实施期订正来源：`docs/superpowers/plans/2026-12-02-failed-publishing-document-deletion.md` §0.2 的 7 条事实性订正（引用行号偏移、自愈连接改述、varargs matcher 口径、`valueOf(null)` 的 NPE、`MAVEN_REPO_LOCAL` 前提、红灯裸调与基线工作区口径）已逐条回写至本文 §1.2 / §3.2 / §3.4 / §7.1 / §7.3。
范围：`company-rag-document` 的 `DocumentParseServiceImpl.deleteDocument` 守卫判定 + 两个前端模板的 tooltip 文案 + `.gientech/harness/api-contracts.md` 删除接口契约 + `DocumentDeleteGuardTest` / `doc-actions-guards.test.js`
范围外：「终止生效」端点、`DocumentPublishService` 状态机改动、`document_pipeline_state` 表结构与索引、存量孤儿 state 行清理、自愈收敛器与 `retryStep` 逻辑、`PUBLISHED`/`PENDING_APPROVAL`/`EXPIRED` 三态守卫（见 §8）

> **本设计只放开一个守卫分支，不新增状态、不新增端点、不改状态机。** 判据：`PUBLISHED` / `PENDING_APPROVAL` / `EXPIRED` 三种发布态的拒绝行为与文案逐字不变，`NONE` / `REJECTED` 的放行行为逐字不变，管道步骤语义、发布状态机、自愈与补跑逻辑零改动。唯一变化是 `PUBLISHING` 分支从「无条件 409」变为「按最新管道记录是否终态判定」，以及放行路径新增清理 `document_pipeline_state` 行。

---

## 一、问题与证据（2026-12-02 实地核查，HEAD 8058462）

`2026-12-01-document-pipeline-feedback-design.md` §七 把「删除保护 409」列为范围外、§八 自己登记为「**体验负向变化**」，只在 UI 加了说明文案。本轮处理该项。

### 1.1 现象

文档生效失败（审批已通过 → 后置向量化失败）后，用户既看不到它、也删不掉它，只能直接改库。

### 1.2 根因：`PUBLISHING` 状态死锁

| # | 事实 | 证据 |
|---|------|------|
| 1 | 删除守卫只要 `publish_status == PUBLISHING` 就无条件 409，不看管道是否还在跑 | `DocumentParseServiceImpl.java:174-176` |
| 2 | `PUBLISHING` 的唯一正常出口是 `markPublished`（后置段跑成功） | `DocumentPublishService.java:64`；`DocumentPublishServiceImpl.java:100-101` 合法来源 `{PUBLISHING, NONE}` |
| 3 | `markRejected` 虽然允许 `PUBLISHING → REJECTED`，但触发它需要一张 PENDING 的审批单；后置段失败时审批决策**早已提交**，单据已是终态，无可拒绝对象 | `DocumentPublishServiceImpl.java:105-106` 合法来源 `{PENDING_APPROVAL, PUBLISHING}`；`DocumentPipelineCompensation.java:291-297` 明确「审批单还在 PENDING ⇒ 决策根本没提交」，反向即「决策已提交 ⇒ 单据非 PENDING」 |
| 4 | 自愈收敛器自动重投有上限，超限后「永久留人工处理」 | `DocumentPublishingSelfHealer.java:78-80`（`max-retries:3`）、`:189-191`（达上限直接 return）、类注释 `:70` |
| 5 | 人工 `retryStep` 对确定性失败（如 embedding 服务稳定拒绝该文档内容）永远失败，每次重投都落回 `FAILED` | `DocumentPipelineServiceImpl.java:250-267` 后置段补跑分支 |

**结论：`publish_status` 永久停在 `PUBLISHING` → 删除永久 409。** 这不是"删除保护太严"，是没有任何出口能把这个态迁移走。

### 1.3 `PUBLISHING` 在该场景下语义已经退化

`PipelineStepExecutorTemplate.java:206` 自己的定义：「`publish_status` 停在 `PUBLISHING` 即「生效失败」的可观测标记，人工走 retryStep 恢复」。

即：当管道已落 `FAILED`，`PUBLISHING` 表达的是**「生效失败」这个诊断结论**，而不是「正在生效」。守卫继续拿它当唯一禁删依据，等于把一个已经退化成诊断标记的字段当成执行态使用 —— 这是缺陷本体。

`AsyncDocumentPipelineExecutor.java:78` 的注释（「后置段失败已由模板落 FAILED + `publish_status` 停在 PUBLISHING 作为可观测标记」）与之上口径一致，不存在「`PUBLISHING` 一定代表正在执行」的第二种解读。

---

## 二、方案选择

| 方案 | 内容 | 判定 |
|------|------|------|
| **A** | 删除守卫增加「管道终态」例外：`PUBLISHING` + 最新管道记录 `FAILED` → 放行；非终态仍 409 | **采纳** |
| B | 新增「终止生效」端点（`PUBLISHING → REJECTED`），用户先终止再删 | 不采纳：需新增 `DocumentPublishService` 迁移方法 + 改状态机合法来源集 + 新端点 + 权限决策 + 前端按钮 + 审批中心联动，改动面约两倍；且用户诉求是「删掉」，不是「先理解状态机再删掉」 |
| C | `force` 参数 + ADMIN 强制删除 | 不采纳：`PUBLISHING` 禁删的原始理由是「向量化跑到一半被删会留半套向量」（`DocumentParseServiceImpl.java:169` 注释），force 对**真在跑**的场景同样放行，把精确问题做成通用钝刀；且普通用户仍需找管理员 |

A 的精确性在于：它只在「**没有任何在途执行体**」这一可证明的前提下放行，判据是管道记录的终态，而非人为指定的角色或参数。

---

## 三、守卫判定规则（核心）

改动点**只有一个判据分支**：`DocumentParseServiceImpl.java:174-176`。

```
现状：publish_status == PUBLISHING  →  409（无条件）

改后：publish_status == PUBLISHING
        └─ 一次查出该文档全部 document_pipeline_state 行（document_id + tenant_id 进条件）
             ├─ 无任何行                        → 409（保守：无 state 无法证明「没在跑」）
             ├─ 存在任一行 status 为非终态       → 409，文案不变（确有在途执行体）
             ├─ 全为终态且最新一条 == FAILED     → 放行，继续既有删除流程（并清理该文档全部 state 行）
             └─ 其余（最新一条为 SUCCESS 等）    → 409（「SUCCESS 但发布态悬空」的对账场景，见 §3.1）
```

即：**放行条件唯一 —— 该文档的管道行全部为终态、且最新一条是 `FAILED`；其余一律维持原 409。** 判据细节见 §3.2。

### 3.1 放行判据只认 `FAILED`，不能简化为 `isTerminal()`

`PipelineStatus.java:32-33` 的 `isTerminal()` 返回 `SUCCESS || FAILED`。**本守卫不能直接用它** —— `SUCCESS + PUBLISHING` 是启动补偿的悬空对账场景（`DocumentPipelineCompensation.java:192` 的候选 SQL 正是 `s.status='SUCCESS' AND d.status=2 AND d.publish_status='PUBLISHING'`，`:274` 调 `reconcilePublished` 修复），此时后置段可能正在跑或即将被对账收敛，放行删除会破坏对账链。

判据必须是**且仅是** `"FAILED".equals(state.getStatus())`。终态判定用枚举而非字符串字面量的做法保留（`PipelineStatus.valueOf` + `== FAILED`），但 `SUCCESS` 必须落在拒绝侧。

**不再附加 `error_step == "VECTORIZE"` 条件**（与 `retryStep:252` 的后置段补跑判据不同）。理由：`PUBLISHING` 只可能在审批通过后被置位，此时前置段（PARSING/CHUNKING/RAG_INGEST）必已跑完，`FAILED + 非 VECTORIZE 的 error_step` 与 `PUBLISHING` 组合理应不可达；万一出现，`retryStep` 的补跑分支因 `error_step` 不匹配而落入全流程重放分支，又被 `:271-275` 的「发布态非 NONE/REJECTED」断言拒绝 —— **同样没有任何出口**。故守卫只看终态，不看 `error_step`，避免出现「守卫放开了但补跑仍走不通」的半吊子状态。

### 3.2 多行场景：用「存在性判定」而非「取最新一条」

`document_pipeline_state` 表上**无 `document_id` 唯一约束**（`DocumentPipelineServiceImpl.java:153` 注释已确认），一个文档可能有多条历史行。既有两处读法都是「取最新一条」：

| 位置 | 取法 |
|------|------|
| `DocumentPipelineServiceImpl.java:154-161`（`assembleStatuses`） | `eq(tenant_id) + in(document_id)`，`toMap` 合并器用 `!ta.isBefore(tb)` 取 `create_time` 最大者 |
| `DocumentPipelineServiceImpl.java:356-363`（`findTaskIdByDocumentId`） | `eq(document_id) + eq(tenant_id)`，`orderByDesc(create_time)` 取 `list.get(0)` |

**本守卫不沿用「取最新一条」。** 展示口径取错行只是显示不准，删除守卫取错行是**放行了一次不该放行的删除**：若两行 `create_time` 并列、一条 `FAILED` 一条 `VECTORIZING`，取到 `FAILED` 就会删掉一个正在跑向量化、且后置段随时可能 `markPublished` 的文档。

改为一次查询 + 内存存在性判定，**不做排序、不依赖并列时的先后次序**：

```java
List<DocumentPipelineState> rows = stateMapper.selectList(
        new QueryWrapper<DocumentPipelineState>()
                .eq("document_id", id)
                .eq("tenant_id", tenantId));
if (rows.isEmpty())                       → 409（无证据）
if (任一行 status 为非终态)               → 409（有在途执行体）
if (最新一行的 status == FAILED)          → 放行
否则（最新行为 SUCCESS，或全为非 FAILED 终态）→ 409
```

「最新一行」仅在**所有行都是终态**时才需要判定（此时无并发风险，取行次序不影响安全性，只影响 SUCCESS / FAILED 的区分）；沿用 `findTaskIdByDocumentId` 的 `create_time` 倒序写法即可。

「存在任一行非终态」这一步**可以**复用 `PipelineStatus.valueOf(...).isTerminal()` 取反 —— `SUCCESS` 是终态、会通过这道闸，再由最后一个分支（`最新一条 != FAILED`）拦下，不会误放行。

`status` 为 null 或非法枚举名时按**非终态**处理（fail-closed，走 409），不得让 `IllegalArgumentException` 从 `valueOf` 逃到调用方变成 500。落地写法：**先做 `status == null` 前置判断**（`valueOf(null)` 抛的是 NPE 而非 IAE，只 catch IAE 会漏），再 `catch (IllegalArgumentException)`。

该查询与 `assembleStatuses` 同为「一次查全部行」，不新增索引依赖。

### 3.3 依赖注入方式

不复用 `DocumentPipelineService.findTaskIdByDocumentId` —— 它只返回 `UUID`，拿不到 `status`（`DocumentPipelineServiceImpl.java:356`）。

改为在 `DocumentParseServiceImpl` 直接注入 `DocumentPipelineStateMapper`：

- 该 Mapper 位于 `com.company.rag.document.pipeline` 包（**不是** `mapper` 包），是裸 `BaseMapper<DocumentPipelineState>`，无自定义方法，够用。
- 同模块（`company-rag-document`）内部注入，不触碰 `iron-rules` 的模块依赖方向约束。
- `DocumentPipelineServiceImpl` 不依赖 `DocumentParseService`，直接注入 Mapper 比 service 间互相绕一层更清晰。

**构造器签名会变化**：`DocumentParseServiceImpl` 用 `@RequiredArgsConstructor`（`:46`），新增 `private final DocumentPipelineStateMapper stateMapper` 会追加一个构造参数。全仓 `new DocumentParseServiceImpl(...)` 共 **3 处**，全部在测试里，均需从 7 参补到 8 参：

| 构造点 | 位置 |
|--------|------|
| `DocumentDeleteGuardTest` | `:67` |
| `DocumentDetailTest` | `:55` |
| `DocumentParseServiceImplEventTest` | `:46` |

生产侧无手工构造点（Spring 按构造器注入）。实施时必须同步这三处，不得用 setter 注入规避签名变化。

### 3.4 并发安全

唯一需要防的并发对象是自愈收敛器：

1. `DocumentPublishingSelfHealer.dispatch`（`:188-195`）在重投**之前**先 `claim(row)` CAS：`UPDATE ... SET status='VECTORIZING' WHERE task_id=? AND status='FAILED' AND retry_count < 上限`（`:216-222`），`rows=0` 即让路。
2. **（2026-12-02 实施后订正）** 原稿称「读到 `state.status == FAILED` 天然排斥自愈已抢占成功」——该论断**不成立**。守卫的 `selectList` 是普通 MVCC 读，**不加行锁**，读到的是**读取那一刻之前已提交**的快照。`claim` 只要在守卫读**之后**提交，守卫就仍拿着 `FAILED` 这个已过期的判断依据继续放行。故 CAS 只保证「不会有两个执行体同时跑」，**不保证**「守卫读到 FAILED 就一定没有执行体被投递」。
3. 竞态时序（**读在前、claim 在后**；顺序不可颠倒，若 claim 先提交则守卫读到 `VECTORIZING`、直接走 409，竞态不成立）：
   - T1 删除事务：`stateMapper.selectList` 读到 `FAILED`（无锁快照）；
   - T2 自愈：`claim` 的 `UPDATE ... WHERE status='FAILED'` 成功并**提交**（T1 未持该行任何锁，不阻塞），随后投递后置段；
   - T1：依次删向量、chunk、`rag_document`，**全程未提交**；
   - T2 后置段：`VectorizeStep:47` 的 `selectById` 与 `:51` 的 `chunkMapper.selectList` 看不到 T1 未提交的 DELETE ⇒ 读到旧 document 与旧 chunk，照常 embed 并 `INSERT INTO vector_store`；
   - T1：`stateMapper.delete` 后 commit。
   - **结果：document / chunk / state 全部消失，但后置段刚写入的向量留在 `vector_store`，其 `chunk_id` 指向已不存在的 chunk —— 留下孤儿向量。** 原稿「不留半套向量（向量化尚未插入即中止）」的结论在该路径上不成立：`selectById` 读到的是旧行，压根不会抛 `PipelineNotFoundAfterDelete`。
   - 检索侧已核实会命中：`FullTextRetriever:39-43` 直接查 `vector_store`，**不 join `rag_document`**，孤儿向量可被召回并进入上下文。
   - **不要指望 `VectorizeStep:69` 的 `ON CONFLICT (chunk_id) ... DO NOTHING` 兜住**：该去重只在**已提交的冲突行**上生效，T1 的向量 `DELETE` 尚未提交，T2 看不见 ⇒ 冲突不成立、`INSERT` 照常执行。它防的是「同一 chunk 重复向量化」，不是「写入已删除文档的向量」，二者不是同一件事。
   - 窗口宽度取决于 T2 后置段耗时：`VectorizeStep` 与 `PipelineStepExecutorTemplate` **均无 `@Transactional`**，逐条自动提交，`selectById` 与末尾 `INSERT` 之间夹着 N 次 `embed` 网络调用 ⇒ 窗口是「整个向量化耗时」（chunk 多时可达数十秒），**不是**原稿估计的「删除事务数百毫秒」。仍要求 `claim` 恰落在 T1 的读与提交之间，概率低但非零。
4. 行锁仍然起作用的部分：删除的 `DELETE` 与自愈 `claim` 的 `UPDATE` 争同一行，不会双双改写；但**判据读取发生在加锁之前**，且 `deleteVectors` 与后置段 `INSERT` 之间没有任何互斥 —— 这正是漏向量的直接原因。
5. 可行的收敛方向（**本轮未实施**，登记为已知风险，见 `docs/known-improvements-inventory.md` D4）：守卫放行前对该文档的 state 行做 `SELECT ... FOR UPDATE`，把「判据读取」纳入行锁保护 —— 自愈 `claim` 将阻塞至删除事务提交，届时 `WHERE status='FAILED'` 命中 0 行、自愈让路，后置段根本不被投递。代价是守卫多一次带锁查询。
6. 删除的四步（§4）在同一 `@Transactional(rollbackFor = Exception.class)`（`:166`）内，`jdbcTemplate` 与 MyBatis-Plus mapper 共用同一事务连接，不存在「向量删了、文档没删」的中间态。

人工 `retryStep` 同理：它先把 state 改成 `VECTORIZING` 再提交（`DocumentPipelineServiceImpl.java:259-266`）。但订正同上 —— 守卫读的是快照，若 `retryStep` 恰在守卫读之后、删除事务提交之前提交，仍会落入 §3.4-3 的同一窗口；它只是把「改状态」提前，不构成额外的并发保证。

---

## 四、清理范围与执行顺序

放行分支沿用既有三步，末尾追加一步：

```
1. deleteVectors(id, tenantId)                  既有（:185，schema 限定 + tenantId 双保险）
2. chunkMapper.delete(document_id)              既有（:188-192）
3. documentMapper.deleteById(id)                既有（:195）
4. stateMapper.delete(document_id + tenant_id)  ← 新增
5. publishEvent(DocumentEvent DELETED)          既有（:198，触发检索缓存失效）
```

### 4.1 删除范围是该文档的**全部** state 行，不只那条 FAILED

`assembleStatuses`（`:154`）与 `findTaskIdByDocumentId`（`:356`）都只取最新一条，历史行没有任何消费方，留着就是纯累积。按 `document_id + tenant_id` 全删。

### 4.2 位置必须在 `deleteById` 之后

- 放后面：state 删除失败 → 整个事务回滚 → 文档还在，用户可重试。
- 放前面：文档删除失败 → 留下「文档在、管道记录没了」的更坏状态，列表状态退化为「历史记录（状态未知）」（`index.html:1327` 的既有分支），且无法通过重跑恢复。

### 4.3 放行分支必须留 warn 日志

`log.warn`，带 `documentId / taskId / errorStep / errorMsg`。理由：这是**绕过一道既有安全护栏**的路径，事后必须可追溯「哪条失败任务被这样删掉了」。级别用 warn 不用 info —— 它是异常路径的清理，不是常规操作。

### 4.4 顺带覆盖的第二条孤儿路径（不额外编码）

`PUBLISHED` 文档走「下架 → 删除」时，`unpublishDocument`（`:203-212`）不删 state，随后 `deleteDocument` 在 `publish_status == NONE` 分支放行、走**同一段删除代码**。因此第 4 步对所有放行路径生效，顺带清掉这条路径的孤儿行。

**清不掉的是存量**：「doc 已被删、state 残留」的历史孤儿行（`deleteDocument` 改动之前删掉的文档留下的）。清理它需要一次性数据迁移脚本，且当前无消费方受害（`in(docIds)` 已把它们挡在 VO 外，见 `2026-12-01-document-pipeline-feedback-design.md` §八），登记为范围外（§8-3）。

---

## 五、错误处理与不变量

### 5.1 必须逐字不变的既有契约

| 项 | 现状位置 | 要求 |
|----|---------|------|
| `PUBLISHED` 拒绝 + 文案 | `:171-173` | 逐字不变 |
| `PENDING_APPROVAL` 拒绝 + 文案 | `:177-179` | 逐字不变 |
| `EXPIRED` 拒绝 + 文案 | `:180-182` | 逐字不变 |
| `PUBLISHING` 不放行时的 409 文案 | `:175` | **三个不放行分支（存在非终态行 / 无行 / 最新行为 SUCCESS 或非法 status）全部复用 `:175` 原字符串**，不新增文案。理由：该文案「文档正在向量化上架中（PUBLISHING），不允许删除；请稍后重试」对这三类都是可接受的保守表述；SUCCESS 分支属运维罕见的对账场景，靠 §4.3 的日志与 §5.3 契约区分，不靠文案分叉 |
| 「拦截发生在任何删除动作之前」 | `DocumentDeleteGuardTest.assertNoDeleteTouched():79-84` | 所有拒绝分支继续满足 |
| 拒绝消息回显当前发布态 | `DocumentDeleteGuardTest:150-157` | 继续满足 |

据此，`deleteDocument` 的四个 `if` 中只有 `PUBLISHING` 那一个的结构变化，抛出的 `BizException(409, ...)` 消息字符串**四个全部逐字保留**。

### 5.2 既有 `publishing_document_cannot_be_deleted` 用例无需修改断言

`DocumentDeleteGuardTest.java:100-107` 未 stub `stateMapper.selectList`。Mockito 默认 `ReturnsEmptyValues` 对 `List` 返回**空集合**，正好命中 §3 的「行不存在 → 409」分支。故该用例的 `assertThrows` 与 `assertNoDeleteTouched()` 在改造后继续为绿，只需在构造器补第 8 个参数。

`assertNoDeleteTouched()` **不得**加 `verifyNoInteractions(stateMapper)` —— 守卫本身要读 state，必然产生交互。只能加 `verify(stateMapper, never()).delete(any())`。

### 5.3 API 契约必须同步

`.gientech/harness/api-contracts.md:99` 现写「仅 `NONE`/`REJECTED` 可删」，改造后必须改，否则文档本身成为下一个误导源。定稿文案（直接替换该行「删除保护」段）：

> **删除保护**：`publishStatus ∈ {PENDING_APPROVAL, PUBLISHED, EXPIRED}` 一律拒绝删除，返回 `409`，`msg` 携带当前发布态。`publishStatus == PUBLISHING` 时按该文档的 `document_pipeline_state` 行判定：**全部行均为终态、且最新一条为 `FAILED`** ⇒ 生效流程已终止、无在途执行体，**放行删除并一并清理该文档的全部 `document_pipeline_state` 行**；存在任一行处于非终态、或无任何行、或最新一条为 `SUCCESS` 时返回 `409`。`NONE`/`REJECTED` 直接放行。除 `PUBLISHING` 终态放行外的所有拒绝分支，拦截发生在任何删除动作之前（向量、切片、主记录、管道记录均不留痕）。

---

## 六、前端改动

只改两处 tooltip，**同一句话，两页必须逐字一致**：

| 位置 | 现状 | 改后 |
|------|------|------|
| `index.html:475-476` | `该文档发布态为生效中，暂不能删除；请重跑或联系管理员` | `该文档生效失败，重跑通常仍会失败；可直接删除（将一并清理管道记录）` |
| `documents.html:77-78` | 同上 | 同上 |

- 两处 `v-if` 条件不动，但**两页的条件写法并不相同**（实测）：
  - `index.html:475`：`doc.publishStatus === 'PUBLISHING' && combineStatus(doc).terminal && doc.pipelineStatus === 'FAILED'`
  - `documents.html:77`：`scope.row.publishStatus === 'PUBLISHING' && scope.row.pipelineStatus === 'FAILED'`

  index 多出的 `combineStatus(doc).terminal` 在该分支下**恒为 true**（`combineStatus:1330` 定义 `terminal = pipelineStatus === 'SUCCESS' || pipelineStatus === 'FAILED'`，而 `&& pipelineStatus === 'FAILED'` 已成立），属冗余条件。故两页**实际生效的显示条件等价**，只是 index 的写法多一层冗余。**不删该冗余条件**：它不影响行为，删了属于无关重构。

  **§7.2 断言的是 tooltip 文案逐字相等，不是 `v-if` 条件逐字相等** —— 两页条件写法本就不同，若误断言条件相等会直接测红。

- 前端条件与后端放行条件**不严格等价** —— `/status` 只回传每条文档的**单条**管道状态（`assembleStatuses` 取最新一条，`DocumentPipelineServiceImpl.java:154-161`），前端看不到「另有一行仍在 VECTORIZING」的多行场景。故存在一种窄偏差：tooltip 提示「可直接删除」而后端仍返 409。
  **接受该偏差，不在前端补判据**：多行且状态互相矛盾本身是罕见数据形态；后端是权威源，`documents.html:402-407` 与 `index.html:865` 都已把后端 `msg` 原样回显，用户看到的是准确的 409 理由，不会出现「提示可删且真删了但数据错乱」的正确性问题。为前端补多行判据需要改 `/status` 的 VO 结构，收益远小于成本。
- 二次确认弹窗文案不动（`确定要删除文档「x」吗？删除后不可恢复。`，`index.html:844`、`documents.html:392`）—— 已足够准确。
- `documents.html:402-403` 注释「删除保护会返回 409（待审批/生效中/已上架/已过期禁删）」中的「生效中」订正为「生效中（管道未失败）」，否则注释与后端行为不符。
- 已核实这两个 tooltip 文案当前**没有被任何 frontend-test 断言**（`frontend-tests/` 下 grep `暂不能删除` / `重跑或联系管理员` / `publishStatus === 'PUBLISHING'` 均零命中），改动无既有守卫冲击。

---

## 七、测试设计

### 7.1 `DocumentDeleteGuardTest` 扩展（改造既有类，不新建）

新增 6 例，分两批。第一批 3 例覆盖判定主干：

| 用例 | 给定 | 断言 |
|------|------|------|
| `publishing_with_failed_pipeline_can_be_deleted` | `PUBLISHING` + state `status=FAILED` | 不抛异常；向量/chunk/doc/state 四类删除动作**各恰好一次**；`stateMapper.delete` 被调用 |
| `publishing_with_running_pipeline_cannot_be_deleted` | `PUBLISHING` + state `status=VECTORIZING` | 409；四类删除动作零调用 |
| `publishing_without_pipeline_state_cannot_be_deleted` | `PUBLISHING` + `selectList` 返回空 | 409；四类删除动作零调用 |

再补 3 例，覆盖 §3.1 与 §3.2 中「只有新判据才拦得住」的场景：

| 用例 | 给定 | 断言 | 为什么必须单列 |
|------|------|------|--------------|
| `publishing_with_success_pipeline_cannot_be_deleted` | `PUBLISHING` + 单行 `status=SUCCESS` | 409；零调用 | 这是 §3.1 的悬空对账场景（既有编号 §4.6 R12，见 `DocumentPublishService.java:82`），放行会破坏对账链；若误用 `isTerminal()` 会漏 |
| `publishing_with_mixed_pipeline_states_cannot_be_deleted` | `PUBLISHING` + 两行：`create_time` 最新为 `FAILED`、另一条为 `VECTORIZING` | 409；零调用 | **§3.2 存在性判定的唯一判别力证据**：若实现退化成「取最新一条」，本例会放行并删掉正在跑向量化的文档 |
| `publishing_with_unknown_pipeline_status_cannot_be_deleted` | `PUBLISHING` + 单行 `status="WEIRD"`（非法枚举名） | 409；零调用；**不得抛 `IllegalArgumentException`** | 固化 §3.2 的 fail-closed 要求，`valueOf` 异常不许逃成 500 |

放行例的断言细节（**matcher 以被验证方法的实际调用形式为准，不照抄下表**）：

| 动作 | 生产实际调用 | 可用 matcher 写法 |
|------|-------------|-----------------|
| 删向量 | `jdbcTemplate.update(sql, String.valueOf(id), String.valueOf(tenantId))`（`deleteVectors:256-262`，varargs 实传 **2 个** `Object`） | **正向 verify 用逐元素 matcher**：`verify(jdbcTemplate).update(anyString(), anyString(), anyString())`（`DocumentParseServiceImplEventTest:62` 同写法）；`any(Object[].class)` **仅用于 `never()`**（`assertNoDeleteTouched:80`），正向写法匹配不到 varargs 实传元素，会误判「实现没删向量」 |
| 删 chunk | `chunkMapper.delete(QueryWrapper)`（`:188`） | `verify(chunkMapper).delete(any())` |
| 删文档 | `documentMapper.deleteById(id)`（`:195`） | `verify(documentMapper).deleteById(DOC_ID)` |
| 删 state（新增） | `stateMapper.delete(QueryWrapper)` | `verify(stateMapper).delete(any())` |
| 发事件 | `eventPublisher.publishEvent(new DocumentEvent(...))`（`:198`） | `verify(eventPublisher).publishEvent(any())` |

五者各一次。**向量删除这一条最容易写错**：`JdbcTemplate.update(String sql, Object... args)` 是 varargs，`verify` 时的 matcher 个数与实际传参个数不匹配会直接报「Wanted but not invoked」，属测试自身写错而非实现缺陷 —— 首次跑红先核对 matcher 与 `deleteVectors` 的实参形态，不要先去改生产代码。

既有 7 例（`@Test` 在 `:88` / `:99` / `:108` / `:117` / `:128` / `:138` / `:150`）**断言逐字不动**，仅在 `setUp` 构造器补 `stateMapper` 参数（`:67`）、在 `assertNoDeleteTouched()` 加一条 `verify(stateMapper, never()).delete(any())`。合计 `7 + 6 = 13` 例。

命令（窄范围，须先 `export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"`，本机本地仓库不在 `~/.m2/repository`，离线模式不带该参数连 parent POM 都解析不到）：

```bash
mvn -o -Dmaven.repo.local="$MAVEN_REPO_LOCAL" -pl company-rag-document -Dtest=DocumentDeleteGuardTest test
```

### 7.2 `doc-actions-guards.test.js` 追加 1 例

断言两页在 `PUBLISHING && FAILED` 分支的 tooltip 文案**逐字相等**，且**不含「暂不能删除」**（防文案改回旧的）。沿用该文件既有的「读生产模板本体 + `bodyAfter` 切片」原则（`:11-12`、`:31-36`），不测副本。

命令：`cd frontend-tests && node --test test/doc-actions-guards.test.js`

### 7.3 红→绿取证（三步，均窄范围）

**第①步必须包含注入入场，否则编译不过、红灯无从产生**：新用例要把 `stateMapper` mock 传进构造器，生产类就必须已有该字段。故第①步的范围是「**只加入口，不加入口背后的行为**」：

| 步 | 工作区状态 | 期望 |
|----|-----------|------|
| ① | `DocumentParseServiceImpl` 新增 `private final DocumentPipelineStateMapper stateMapper` 字段与 3 处测试构造器适配；**`PUBLISHING` 分支逻辑一字未改、state 删除未加**；新增 §7.1 的 6 条用例 | `publishing_with_failed_pipeline_can_be_deleted` **红**（当前无条件 409，`deleteDocument` 抛出的 `BizException` 属未预期异常，在 JUnit 5 下计入 **Errors** 而非 Failures）；其余 5 条新用例**绿**（当前同样 409，属行为等价部分）；既有 7 例全绿。共 `Tests run: 13, Errors: 1`。这条红灯是放行分支判别力的唯一证据，必须留存输出；该中间态属工作区内步骤，不单独提交。**用例 1 必须裸调 `deleteDocument`，不得包 `assertDoesNotThrow`** —— 包了会把未预期异常就地吞成断言失败，红灯从 `Errors: 1` 变成 `Failures: 1`，与「守卫未改 ⇒ BizException 未被预期」的取证口径不符。**工作区口径**：本步基线是「除计划/spec 自身文件外干净」，其余未跟踪文件须先确认归属。 |
| ② | 守卫判定（§3）+ state 清理与 warn 日志（§4）落地 | 全绿，`Tests run: 13, Failures: 0, Errors: 0`。特别注意 `publishing_with_mixed_pipeline_states_cannot_be_deleted` 必须绿 —— 它证明实现是存在性判定而非「取最新一条」 |
| ③ | 前端文案 + `doc-actions-guards.test.js` 新例落地 | `node --test` 全绿 |

**第①步严禁包含 §3 的任何判定逻辑** —— 否则 6 条新用例全绿，红灯证据链断裂，无法证明放行断言有判别力（与 `2026-11-30` spec §4.2 三步式同一原则）。第①步唯一允许的生产改动是**加字段**（为了让测试能编译）。

**第①步能只红一条、其余保持绿，前提是 `DocumentDeleteGuardTest` 的 `@MockitoSettings(strictness = Strictness.LENIENT)`（`:42`）**。守卫未改时，新用例里的 `when(stateMapper.selectList(any())).thenReturn(...)` 这类 stub **一次都不会被调用**；若该测试类是 Mockito 默认的 `STRICT_STUBS`，5 条「断言 409」的新用例会因 `UnnecessaryStubbingException` 一起变红，第①步就变成 6 条红、无法区分「红灯来自放行断言」还是「红灯来自冗余 stub」。故：

- **不得**因为「第①步红了 6 条」就去掉 LENIENT；LENIENT 是该取证步骤成立的前提，属既有约定（`DocumentDetailTest:33` 同类）。
- LENIENT 的代价是放弃 Mockito 的冗余 stub 检测，本测试类已接受该代价，本设计不改变它。
- 另注：`DocumentParseServiceImplEventTest` **没有** `@MockitoSettings`（默认 STRICT_STUBS），故第①步对它**只补构造器参数、不得新增任何 stub**，否则会独立触发 `UnnecessaryStubbingException`。

---

## 八、范围外（显式登记，禁止夹带）

| # | 项 | 为何不做 |
|---|----|---------|
| 1 | 「终止生效」端点、`DocumentPublishService` 状态机新增迁移 | §2 方案 B。删除侧放开后，该端点失去唯一需求方；真要加应独立评审 |
| 2 | `document_pipeline_state` 加 `idx_pipeline_document(document_id)` 索引 | 另立 spec（`2026-12-01-document-pipeline-feedback-design.md` §八已登记）。本设计的 state 删除按 `document_id` 过滤会裸扫，但删除是低频人工操作，可接受；索引主要服务的是 `/list` 高频路径 |
| 3 | 清理存量孤儿 state 行（doc 已删、state 残留） | 需一次性数据迁移脚本；当前无消费方受害（`in(docIds)` 已挡在 VO 外）；存量规模未知 |
| 4 | 自愈 `max-retries` 默认值、`retryStep` 补跑逻辑 | 与本缺陷无关；确定性失败重投无用是另一个议题（`DocumentPublishingSelfHealer.java:79`） |
| 5 | `PUBLISHED`/`PENDING_APPROVAL`/`EXPIRED` 三态守卫 | 三态都有明确的既有出口（下架 / 审批中心处理 / 重新送审），不存在 §1.2 的死锁 |
| 6 | 软删除、删除撤销、回收站 | YAGNI，无需求方 |
| 7 | 删除时级联清理 `tool_approval_request` 审批单 | 审批历史是审计链，**必须保留**；删了无法追责（`DocumentController.java:114` 的 `@AuditLog` 只记操作，不替代审批单） |
| 8 | `document_pipeline_state` 与 `rag_document` 的删除原子性重构（如外键 ON DELETE CASCADE） | 涉及 DDL 与 5 处同步面（`known-improvements-inventory.md` D2），架构级改动 |
| 9 | `publish_status` 回填未 `SET app.tenant_id` 的已知缺口 | `SchemaMigrationConfig.java:432-441` 与 `sql/migrations/README.md` 已知缺口 #4 已独立留痕，与本设计无耦合 |

---

## 九、风险与观察项

| 风险 | 等级 | 说明与缓解 |
|------|------|-----------|
| **「无 state 行 → 409」可能挡住一类合法删除** | 警告 | 理论上 `markPublishing` 必然有 state（后置段由管道驱动）。若现场出现 `PUBLISHING` + 无 state 的脏数据，用户仍删不掉。**这是刻意选择的保守侧**：另一侧「无 state 视为从未进管道、直接放行」会让脏数据绕过护栏。若真出现，日志会打 409 文案，运维可从 §4.3 的 warn 与既有对账日志定位 |
| 放行后自愈与删除竞态留下**孤儿向量** | **警告** | 见 §3.4（本轮实施后订正）：守卫读 state 不加锁，自愈 `claim` 可在守卫读**之后**提交；后置段看不到未提交的 DELETE，会照常 embed 并写入向量 ⇒ 文档/chunk/state 全删但向量残留。`FullTextRetriever:39-43` 不 join `rag_document`，孤儿向量**可被检索命中**。窗口宽度是「整个向量化耗时」（后置段无 `@Transactional`，夹着 N 次 embed 调用），非删除事务耗时；仍要求 `claim` 恰落在守卫读与删除提交之间，概率低但非零，**未做并发实测**。本轮按最小范围**未修复**，登记为 `docs/known-improvements-inventory.md` D4，收敛方向见 §3.4-5 |
| 构造器参数变化导致其他测试类编译失败 | 警告 | §3.3：全仓 3 处构造点（`DocumentDeleteGuardTest:67`、`DocumentDetailTest:55`、`DocumentParseServiceImplEventTest:46`）全部受影响。实施时以 `mvn -o -pl company-rag-document test-compile` 全量确认，不留到运行期 |
| 实现退化成「取最新一条」，多行场景误放行 | 警告 | §3.2 明确要求存在性判定；§7.1 的 `publishing_with_mixed_pipeline_states_cannot_be_deleted` 是该退化的专用探针。与展示口径（`assembleStatuses` 取最新一条）**刻意不一致**：展示取错行只是显示不准，守卫取错行是误放行，两侧安全要求不同 |
| 用户误删「重跑其实能成功」的文档 | 建议 | 删除前有二次确认；tooltip 用「重跑**通常**仍会失败」而非绝对表述 —— 依据是自愈已耗尽 3 次额度（`DocumentPublishingSelfHealer.java:79`），但人工 `retryStep` 对 transient 故障（如 embedding 服务恢复后）仍可能成功。真需要保留重跑机会的用户，可在自愈 5 分钟周期内等它自行恢复：届时 state 离开 `FAILED`，删除自动回到 409，无需本设计额外设卡 |
| 契约文档漏改 | 建议 | §5.3 给出定稿文案，验收 V3 单列一项 |

### 9.1 数据库与权限风险（按项目规则显式说明）

1. **新增的 DELETE 走 RLS**：`document_pipeline_state` 为 `ENABLE + FORCE ROW LEVEL SECURITY`，租户身份由请求线程 `TenantContext` 提供，与既有 chunk 删除同源，**不引入新的越权面**。查询与删除均显式带 `tenant_id` 条件，与既有 `findTaskIdByDocumentId:358-360` 口径一致；不依赖 RLS 作为唯一防线。
2. **删除不可恢复**：放行分支删掉的是「审批已通过但生效失败」的文档。其审批历史仍在 `tool_approval_request`，`@AuditLog(actionType = "DELETE_DOCUMENT")`（`DocumentController.java:114`）照常落库，审计链完整。
3. **权限不变**：端点仍是 `@PreAuthorize("hasAnyRole('ADMIN','USER')")`（`:113`），未放宽也未收紧；前端 `role !== 'viewer'` 的入口守卫不变。

---

## 十、验收标准

| # | 判据 | 取证方式 |
|---|------|---------|
| V0 | §7.3 第①步红灯：`publishing_with_failed_pipeline_can_be_deleted` 在守卫未改时**必然红**，其余用例不受影响 | `mvn -o -pl company-rag-document -Dtest=DocumentDeleteGuardTest test` 红灯输出 |
| V1 | `DocumentDeleteGuardTest` 13 例全绿（既有 7 例断言逐字未改，仅构造器与 `assertNoDeleteTouched` 适配） | 同上命令 `Tests run: 13, Failures: 0, Errors: 0` |
| V2 | 前端守卫新增 1 例全绿，两页 tooltip 逐字相等且不含「暂不能删除」 | `node --test test/doc-actions-guards.test.js` 输出 |
| V3 | `api-contracts.md:99` 已按 §5.3 定稿文案替换，不再出现「仅 `NONE`/`REJECTED` 可删」 | diff |
| V4 | 三个不变量：`PUBLISHED`/`PENDING_APPROVAL`/`EXPIRED` 的 409 文案与拦截时机逐字未变 | diff `DocumentParseServiceImpl.java`：`:171-173`、`:177-182` 三段零变化；`:174-176` 的 409 字符串原文保留在「不放行」分支内 |
| V5 | `document` 模块编译与既有测试无回归 | `mvn -o -pl company-rag-document test`（限本模块，非全仓） |
| V6 | 手工：一个 `PUBLISHING` + `FAILED` 文档经 UI 删除按钮删除成功；`document_pipeline_state` 中该 `document_id` 的行数为 0；`rag_document` / `doc_chunk` / `vector_store` 对应行均消失 | psql 计数 + UI 操作记录 |
| V7 | 手工：一个 `PUBLISHING` + `VECTORIZING`（或自愈刚抢占）文档删除仍返回 409，且三类数据零变化 | 409 响应 + psql 计数 |

**V6/V7 实测补记（2026-12-02，证据详见 `deploy-log.md` 实施记录同条）**：以含新守卫的新 jar 起本地实例（镜像内旧 jar 早于本次改动，不可用于验收），租户 16 造 6 条文档逐个 DELETE 并按四表计数取证。V6 通过 —— `1/2/2/2 → 0/0/0/0`（含向量与 state 行全清），WARN 日志五字段齐全，`DELETED` 事件仍在 state 清理之后发出；V7 通过 —— 409 且 `1/1/1/1` 零变化。另真机补测三个 fail-closed 分支（无 state 行 / 最新 SUCCESS / 非法 `status`）均 409 零副作用、非法值未逃逸成 500，`PUBLISHED` 文案逐字回归一致。**偏差声明**：V6/V7 判据原文写「经 UI 删除按钮」，实测走的是同一 `DELETE /api/document/{id}` 端点（curl），前端按钮到该端点的映射只由 V2 的模板静态断言覆盖，未做浏览器点击实测。造数已按固定 id 精确清理并复核残留为 0，既有数据与孤儿向量数（0/574）均与验收前一致。

**不做**：全仓 `mvn test`、`-Pintegration-test`、任何 `*IT.java`（与仓库既有取证口径一致）。

---

## 十一、涉及文件清单

| 文件 | 改动 |
|------|------|
| `company-rag-document/.../service/impl/DocumentParseServiceImpl.java` | 注入 `DocumentPipelineStateMapper`（`com.company.rag.document.pipeline` 包）；`PUBLISHING` 分支改为 §3.2 的存在性判定；放行路径末尾追加 state 删除 + warn 日志 |
| `company-rag-document/src/test/.../DocumentDeleteGuardTest.java` | 构造器适配；`assertNoDeleteTouched` 加一条 `never().delete`；新增 6 例（合计 13） |
| `company-rag-document/src/test/.../service/DocumentDetailTest.java` | 构造器适配（`:55`） |
| `company-rag-document/src/test/.../service/DocumentParseServiceImplEventTest.java` | 构造器适配（`:46`） |
| `company-rag-web/src/main/resources/templates/index.html` | `:475-476` tooltip 文案 |
| `company-rag-web/src/main/resources/templates/documents.html` | `:77-78` tooltip 文案；`:402-403` 注释订正 |
| `frontend-tests/test/doc-actions-guards.test.js` | 新增 1 例 tooltip 一致性守卫 |
| `.gientech/harness/api-contracts.md` | `:99` 删除保护段按 §5.3 替换 |
| `docs/known-improvements-inventory.md` | 无需改动（本项原登记在 `2026-12-01` spec §七/§八，非本清单条目） |
