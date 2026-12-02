# 跨租户删除文档返回 404 而非静默成功 — 设计文档 v1

日期：2026-12-02
状态：v1（已实施，红→绿取证见 `deploy-log.md` 同日记录）
范围：`company-rag-document` 的 `DocumentParseServiceImpl.deleteDocument` 新增一个前置判据 + `DocumentDeleteGuardTest` 新增 3 例 + `DocumentParseServiceImplEventTest` 补 1 个 stub + `.gientech/harness/api-contracts.md` 删除接口契约 + `docs/known-improvements-inventory.md` D5 条目
范围外：`DocumentPublishService.currentPublishStatus` 契约、其余 4 个 `currentPublishStatus` 调用点、四个既有拒绝分支（`PUBLISHED` / `PUBLISHING` / `PENDING_APPROVAL` / `EXPIRED`）的文案与判据、D4 孤儿向量竞态、`document_pipeline_state` 表结构、任何 SQL/DDL/配置

> **本文与 `2026-12-02-failed-publishing-document-deletion-design.md`（下称「前序 spec」）是两个独立立项。** 前序 spec 已随 `a43866e` 上线并验收完毕，本设计**不修改其任何结论、不改其覆盖的任何一行代码**；本设计只修「越权调用拿到成功语义」这一独立缺陷（`known-improvements-inventory.md` D5）。

---

## 一、问题与证据（2026-12-02 真机实测，HEAD `164ec04`）

### 1.1 现象

以 `X-Tenant-Id: 16` 删除租户 1 的文档 9107：

```
DELETE /api/document/9107   X-Tenant-Id: 16
→ {"code":200,"msg":"success"}
```

该文档随后以 `X-Tenant-Id: 1` 仍能正常查到并删除，即本次跨租户调用**零数据副作用**。

### 1.2 根因链

| # | 事实 | 证据 |
|---|------|------|
| 1 | `currentPublishStatus` 在文档不存在或 `tenantId` 不匹配时**返回 `null`**，且这是**有意为之的契约**（不是缺陷） | `DocumentPublishServiceImpl.java:80-86`；接口注释 `DocumentPublishService.java:54`「文档不存在或租户不符返回 null」；`:75-76`「文档不存在/越权返回 null，交由调用方处理，此处不静默放行」 |
| 2 | `deleteDocument` 的四个守卫全部是 `常量.equals(publishStatus)` 形式 | `DocumentParseServiceImpl.java:181 / :184 / :191 / :194` |
| 3 | `null` 不命中任一 `equals` ⇒ **静默跳过全部删除保护**，直接进入「删向量 → 删 chunk → 删文档 → 清 state → 发 DELETED 事件」 | `DocumentParseServiceImpl.java:198-222` |
| 4 | 数据之所以没被删，是 **schema 隔离 + `FORCE ROW LEVEL SECURITY`** 兜住的，与守卫逻辑无关 | `TenantServiceImpl` 建表段 + 实测零副作用 |

### 1.3 风险面（与常见越权相反，需说清）

**不是**泄露或删除他租户数据，而是**给越权调用返回成功语义**：

- 调用方（前端/脚本/第三方集成）会误判「已删除」，进而清理自己的索引、通知用户、跳过重试 —— 实际文档还在，形成静默不一致；
- 与同类入口 `getDocumentDetail` 口径不一致：同一资源两套越权语义（`DocumentParseServiceImpl.java:299-308` 显式 `BizException(404, "文档不存在：ID=" + id)`），调用方无法用统一规则处理。

### 1.4 影响面自查：5 个调用点逐个判定 `null` 是 fail-open 还是 fail-closed

| # | 调用点 | `null` 的实际后果 | 判定 |
|---|--------|------------------|------|
| 1 | `DocumentParseServiceImpl:180`（deleteDocument） | 四个 `equals` 全不命中 ⇒ 跳过全部删除保护，进入删除流程 | **fail-open（本次唯一要修）** |
| 2 | `DocumentPipelineServiceImpl:253`（retryStep 后置段分流） | `PUBLISHING.equals(null)` = false ⇒ 落到 `:271-275`，`!NONE.equals(null) && !REJECTED.equals(null)` = true ⇒ 抛 `IllegalStateException("当前发布态不允许全流程重放…")` | fail-closed |
| 3 | `DocumentPublishServiceImpl:74`（isInFlightOrPublished） | 显式 `status != null && ALREADY_EFFECTIVE.contains(status)` ⇒ 返回 `false`，调用方继续走 `requirePublishable`，后者 `doc == null` 时抛 `notFound` | fail-closed（已显式处理） |
| 4 | `DocPublishApplyResultNode:53` | `PUBLISHED.equals(null)` = false ⇒ 继续执行 `markPublishing(documentId, tenantId)`，其内部 `transition` 首行 `doc == null \|\| !tenantId.equals(...)` ⇒ 抛 `BizException.notFound` | fail-closed |
| 5 | `DocPublishSubmitGuard:46` | 仅当 `isInFlightOrPublished(...) == true` 才可达；该方法对 `null` 返回 `false` ⇒ **`null` 时此分支不可达** | fail-closed（不可达） |

补充核对（同一方法内、非独立调用点）：
- `DocumentPublishServiceImpl:116`（`markUnpublished`）：`NONE.equals(null)` = false ⇒ `transition` 抛 `notFound`，fail-closed；
- `DocumentPublishServiceImpl:165`（`transition` 的 `rows == 0` 重读）：`target.equals(null)` = false ⇒ 抛并发冲突 `BizException`，fail-closed。

**结论：除 `deleteDocument` 外无第二个 fail-open 点**，本次不需要（也不允许）顺手改其他调用点。

---

## 二、响应码选择：404 而非 403

| 方案 | 语义 | 判定 |
|------|------|------|
| **404** | 「资源不存在」，与 `getDocumentDetail` 完全一致 | **采纳** |
| 403 | 「资源存在但无权访问」 | 不采纳 |

采纳 404 的三条理由：

1. **既有口径**：`getDocumentDetail:299-308` 已确立「跨租户 ID 探测统一按 404、不泄露他租户记录是否存在」的规则（注释原文：「租户条件必须进查询：跨租户 ID 探测统一按 404 处理，不泄露他租户记录是否存在」）。同一资源（`rag_document` 的单个 id）的两个入口必须同一套语义，否则调用方无法统一处理。
2. **403 会泄露存在性**：`403` 与 `404` 的差异本身就是信息 —— 攻击者可用 403 枚举「哪些 id 在他租户存在」。这与 RLS/schema 隔离的设计意图（让他租户数据对当前租户完全不可见）相悖。
3. **`currentPublishStatus` 的 `null` 本身无法区分两种情况**：它把「文档不存在」与「租户不符」压成同一个 `null`（`DocumentPublishServiceImpl:81-85`）。要给出 403 就必须在 `deleteDocument` 里再查一次文档（多一次 SQL、且必须显式绕过租户过滤才能区分），既增加查询又反向削弱隔离。**404 是唯一不需要额外查询的选择。**

错误消息沿用 `getDocumentDetail` 的格式，保证两入口文案也一致：`"文档不存在：ID=" + id`。

---

## 三、修改层次：方案比较与选定

| 方案 | 内容 | 判定 |
|------|------|------|
| **A** | `deleteDocument` 开头对 `publishStatus == null` 直接抛 404，`currentPublishStatus` 契约零改动 | **采纳** |
| B | 给 `DocumentPublishService` 加一个「不存在即抛」的变体方法（如 `requirePublishStatus`） | 不采纳 |

A 的落地形态（`DocumentParseServiceImpl.deleteDocument` 内，读取发布态之后、四个既有守卫之前）：

```java
String publishStatus = publishService.currentPublishStatus(id, tenantId);
if (publishStatus == null) {
    // 文档不存在或不属于当前租户：与 getDocumentDetail 同口径按 404 处理，不泄露他租户记录是否存在。
    // 必须拦在四个发布态守卫之前——null 不命中任何常量 equals，否则会静默跳过全部删除保护。
    throw new BizException(404, "文档不存在：ID=" + id);
}
```

不采纳 B 的理由：

1. **`currentPublishStatus` 返回 `null` 是被显式依赖的契约**（接口 javadoc `DocumentPublishService.java:54`、`isInFlightOrPublished:75-76` 注释、`DocumentPublishServiceImplTest:148-153` 有一条专门断言「他租户返回 null」的用例）。**不能改成抛异常** —— 那会改掉 5 个调用点的语义，其中 3 个已正确处理 `null`（见 §1.4），改契约等于把已正确的路径全部推翻。
2. **新增变体方法会改跨类签名**：`DocumentPublishService` 接口 + Impl + 所有实现/桩（含 web 模块的 mock）都要动，回归面从「1 个方法内的 3 行」扩大到「1 个接口 + 2 个实现 + 多个测试桩」，与「最小范围」相悖。
3. A 的判据与既有四个守卫同处一个方法、同一份 `publishStatus` 局部变量，**不存在两次读之间状态漂移的窗口**（B 若在另一方法内重读，两次读之间可能不一致）。

---

## 四、拦截时机与不变量

1. **拦截必须在任何删除动作之前**：新判据位于 `deleteVectors(...)`（`:199`）之前，与既有四个拒绝分支一致。拒绝路径上 `vector_store` / `doc_chunk` / `rag_document` / `document_pipeline_state` 四表零动作、`DocumentEvent(DELETED)` 零发布。
2. **`NONE` 与 `null` 必须严格区分**：`NONE` 是「文档存在且未发布」，必须继续放行删除；`null` 才是「不存在/越权」。判据只能是 `publishStatus == null`，**不得**写成 `!NONE.equals(publishStatus)` 或 `StringUtils.isBlank(...)` 之类的等价改写 —— 前者会把 `REJECTED` / `PUBLISHING` 也拦成 404，后者会把空串（当前不可达但语义不同）当越权。
3. **四个既有拒绝分支逐字不动**：`PUBLISHED` / `PUBLISHING` / `PENDING_APPROVAL` / `EXPIRED` 的 `if` 条件、`409` 码、`msg` 文案全部保持原样（前序 spec 刚验收过，逐字不能动）。新增判据只插在它们**之前**，不改变它们的可达性：`null` 原本会穿过全部四个分支，现在在第一个分支之前就被拦下。
4. **零 SQL、零 DDL、零配置**：本轮不新增任何查询。`publishStatus` 复用已有的那一次 `currentPublishStatus` 调用结果。
5. **事务语义不变**：`@Transactional(rollbackFor = Exception.class)` 保留；新异常在事务内抛出，`BizException extends RuntimeException` 本就会触发回滚，与既有 409 分支同构。
6. **可观测性**：`BizException` 由 `GlobalExceptionHandler.handleBizException` 以 `WARN` 记录 `code=404 | path=... | msg=...`（`GlobalExceptionHandler.java:31-36`），无需新增日志点，也不得打印他租户文档内容（本判据只输出调用方自己传入的 `id`）。

---

## 五、测试设计

### 5.1 新增用例（`DocumentDeleteGuardTest`，现有 13 例 → 16 例）

| # | 用例 | 断言 |
|---|------|------|
| 1 | `cross_tenant_or_missing_document_returns_404` | `currentPublishStatus` 返回 `null` ⇒ `BizException`，`code == 404`；`assertNoDeleteTouched()`（四类删除 `never()`） |
| 2 | `missing_document_404_message_matches_document_detail` | `msg` 等于 `"文档不存在：ID=" + DOC_ID`，与 `getDocumentDetail` 同格式 |
| 3 | `none_document_still_deletable_after_null_guard` | `NONE`（字面量字符串，非 `null`）仍走完整删除：`deleteById` / `chunkMapper.delete` / `stateMapper.delete` / `jdbcTemplate.update` / `publishEvent` 各被调用一次 |

第 3 例是**防回归的关键判别力证据**：任何把判据写成 `!NONE.equals(...)` 的实现都会让本例变红。它与既有 `none_document_can_be_deleted`（只验 `deleteById`）互补 —— 本例验全链路，专门盯「新判据误伤 `NONE`」。

### 5.2 既有测试的连带影响

`DocumentParseServiceImplEventTest:63-78`（`deleteDocument_shouldPublishDeletedEvent`）**未 stub `publishService.currentPublishStatus`**，Mockito 默认返回 `null`，改后必然被新判据拦成 404 而变红。必须在 `Given` 段补一个精确 stub：

```java
when(publishService.currentPublishStatus(100L, 1L)).thenReturn(DocumentPublishService.NONE);
```

该测试类**刻意不加** `@MockitoSettings`（默认 `STRICT_STUBS`），所以这个 stub 必须被真正消费 —— 补上后 `deleteDocument` 一定会调它，不会产生 `UnnecessaryStubbingException`。

### 5.3 关于 strictness 的口径订正

任务书称 `DocumentDeleteGuardTest` 用 `STRICT_STUBS`；**实测为 `@MockitoSettings(strictness = Strictness.LENIENT)`**（`:46-47`）。故该类的 `givenPublishStatus` 辅助方法可安全使用，新增用例的 stub 也不会因「未被消费」而误报。`STRICT_STUBS` 的实际风险点只在 `DocumentParseServiceImplEventTest`（见 §5.2）。

### 5.4 红灯先行

先只加用例、不改实现，跑 `-Dtest=DocumentDeleteGuardTest` 确认第 1/2 例**必然红**（当前实现会走完删除流程，`assertThrows` 失败 → 计入 `Failures`；`assertNoDeleteTouched` 也会因四类删除被调用而失败）。第 3 例在未改代码时应为**绿**（它描述的是既有行为），红灯阶段必须记录其状态以证明它不具判别力之外还不会误红。

---

## 六、范围外（显式登记，禁止夹带）

1. `currentPublishStatus` 的返回值契约（含「他租户返回 null」）—— 不改。
2. 其余 4 个 `currentPublishStatus` 调用点 —— 不改（§1.4 已证明均 fail-closed）。
3. `unpublishDocument` 的越权语义 —— 它经 `transition` 已抛 `404 notFound`，本无缺陷。
4. 前端提示文案 —— `404` 会走既有 `ElMessage.error(json.msg)` 分支，`msg` 为中文可读文案，无需改模板。
5. **D4（放行删除与自愈收敛器的孤儿向量竞态）** —— 独立遗留项，不在本次范围。
6. 任何 SQL / DDL / 配置 / 依赖改动。
7. 全仓 `mvn test`、`-Pintegration-test`、任何 `*IT.java`。

---

## 七、风险与观察项

| # | 风险 | 处置 |
|---|------|------|
| 1 | 把 `NONE` 误当越权拦成 404，导致正常删除全部失败 | 判据严格限定 `== null`；§5.1 第 3 例专门盯此点；真机验收含「本租户正常删除仍成功」 |
| 2 | 误改四个既有拒绝分支（前序 spec 刚验收） | 新增判据只插在其前；`git diff` 反向核对四个分支的 `if` 条件与 `msg` 字符串零变化 |
| 3 | 影响 `DocumentParseServiceImplEventTest` 而未被察觉 | §5.2 已识别并补 stub；模块全量测试作为兜底 |
| 4 | 404 与 409 的语义混淆：本租户的 `PUBLISHED` 文档仍应是 409（不是 404） | 新判据只在 `publishStatus == null` 时触发；`PUBLISHED` 等四态走原分支，真机验收含该回归 |
| 5 | 越权删除被 404 后，调用方可能继续重试 | 属调用方语义，非本设计范围；404 语义明确为「不存在」，重试无意义 |

---

## 八、验收标准

| # | 判据 | 取证方式 |
|---|------|---------|
| V1 | `DocumentDeleteGuardTest` 红灯阶段：新增第 1/2 例必红（`Failures` 计数增加），第 3 例绿 | `mvn ... -Dtest=DocumentDeleteGuardTest` 原文 `Tests run/Failures/Errors` |
| V2 | 实现后同命令全绿，用例数 13 → 16 | 同上 |
| V3 | `company-rag-document` 模块全量：改前基线 162 例，改后 165 例全绿 | `mvn -o -pl company-rag-document test` |
| V4 | 四个既有拒绝分支的 `if` 条件与 `msg` 文案零变化 | `git diff` 逐行核对 |
| V5 | 真机：`X-Tenant-Id: 16` 删租户 1 的文档 ⇒ `code=404`，且四表行数零变化 | `D:/tmp/verify-delete-guard.sh` 同款四表计数 |
| V6 | 真机：本租户 `NONE` 文档正常删除 ⇒ `code=200`，四表行数归零 | 同上 |
| V7 | 真机：本租户 `PUBLISHED` 文档 ⇒ 仍 `code=409`，文案逐字不变 | 同上 |
| V8 | 孤儿向量 `chunk_id` 悬空数复核与验收前一致（基线 0/574） | psql |
| V9 | `bash scripts/verify.sh` 门禁通过 | 门禁末行 `[verify] 门禁通过` |

**不做**：全仓 `mvn test`、`-Pintegration-test`、任何 `*IT.java`、并发竞态实测（D4 不在范围）。

---

## 九、涉及文件清单

- `company-rag-document/src/main/java/com/company/rag/document/service/impl/DocumentParseServiceImpl.java`（修改 - 新增 4 行前置判据）
- `company-rag-document/src/test/java/com/company/rag/document/DocumentDeleteGuardTest.java`（修改 - 新增 3 例）
- `company-rag-document/src/test/java/com/company/rag/document/service/DocumentParseServiceImplEventTest.java`（修改 - 补 1 个 stub）
- `.gientech/harness/api-contracts.md`（修改 - 删除保护段补 404 条款）
- `docs/known-improvements-inventory.md`（修改 - D5 标记已修复）
- `docs/superpowers/specs/2026-12-02-cross-tenant-delete-404-design.md`（新增 - 本文）
- `docs/superpowers/plans/2026-12-02-cross-tenant-delete-404.md`（新增 - 实施计划）
- `deploy-log.md`（修改 - 新增 Git Push #48 记录）