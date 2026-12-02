# 跨租户删除文档返回 404 — 实施计划 v1

Spec: `docs/superpowers/specs/2026-12-02-cross-tenant-delete-404-design.md`（v1，HEAD `164ec04` 落盘）
范围：`DocumentParseServiceImpl.deleteDocument` 新增 1 个前置判据 + `DocumentDeleteGuardTest` 新增 3 例 + `DocumentParseServiceImplEventTest` 补 1 个 stub + `.gientech/harness/api-contracts.md` 删除保护段 + `known-improvements-inventory.md` D5 条目 + `deploy-log.md` Git Push #48
验证策略：窄范围 —— 只跑 `DocumentDeleteGuardTest`、`company-rag-document` 单模块、`bash scripts/verify.sh`；**不跑全仓 `mvn test`、不跑 `-Pintegration-test`、不跑任何 `*IT.java`**
基线：HEAD `164ec04`；工作区干净（`git status --porcelain` 为空）
独立立项声明：**本计划与前序 `2026-12-02-failed-publishing-document-deletion`（`a43866e`）完全独立**，不修改其覆盖的任何一行行为；四个既有 409 拒绝分支逐字不动。

> **Shell 前提**：所有命令在 Git Bash 下执行（`-Dtest=...` 与 `grep` 单引号在 cmd 下会假失败）。
> **Maven 前提**：先 `export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"`，所有 `mvn` 带 `-Dmaven.repo.local="$MAVEN_REPO_LOCAL"`。

---

## 0. 实施前核验（已实地确认，2026-12-02，cwd `D:/tmp/CompanyRag`）

| 项 | 实测 |
|---|---|
| `DocumentParseServiceImpl` | 406 行；`@RequiredArgsConstructor`；8 个 final 字段（`vectorStore / splitters / documentMapper / chunkMapper / jdbcTemplate / eventPublisher / publishService / stateMapper`）✓ |
| `deleteDocument` | `:174-223`；`@Transactional(rollbackFor = Exception.class)` 在 `:175`；`publishStatus` 读取在 `:180`；四个守卫 `:181 / :184 / :191 / :194`；`deleteVectors` 在 `:199` ✓ |
| `currentPublishStatus` 契约 | `DocumentPublishServiceImpl:80-86` 文档不存在或租户不符返回 `null`；接口 javadoc `DocumentPublishService.java:54` 明示 ✓ |
| `getDocumentDetail` 404 口径 | `:299-308`，`BizException(404, "文档不存在：ID=" + id)`，注释「跨租户 ID 探测统一按 404 处理」✓ |
| `BizException` | `BizException(int code, String message)`；静态工厂 `notFound` 亦存在 ✓ |
| `GlobalExceptionHandler` | `handleBizException`（`:31-36`）以 WARN 记 `code / path / msg` 并 `R.fail(code, msg)` ✓ |
| `DocumentDeleteGuardTest` | 13 例；`@MockitoSettings(strictness = Strictness.LENIENT)` 在 `:47`（**非** `STRICT_STUBS`，见 spec §5.3 订正）；`assertNoDeleteTouched()` 在 `:86-92`；辅助方法 `givenPublishStatus` 在 `:107-109` ✓ |
| `DocumentParseServiceImplEventTest` | 1 例（`:63`）；**无** `@MockitoSettings`（默认 `STRICT_STUBS`）；**未** stub `currentPublishStatus` ⇒ 改后必红，需补 stub ✓ |
| `deleteDocument` 全仓调用点（测试） | `DocumentDeleteGuardTest`（13 处）+ `DocumentParseServiceImplEventTest:70` + `DocumentControllerUnpublishTest:79`（`never()`，不受影响）✓ |
| `company-rag-document` 测试基线 | 162 例（任务书口径；实施时以 Task 2 实测复核）✓ |
| `company-rag-web` | 本轮零改动 ⇒ 不跑该模块（spec §九 文件清单无 web 文件）✓ |
| `api-contracts.md` 删除保护段 | `:99` 单行，含「除 `PUBLISHING` 终态放行外的所有拒绝分支，拦截发生在任何删除动作之前」✓ |
| `known-improvements-inventory.md` D5 | `:57` 单行表格行 ✓ |
| `deploy-log.md` 最后一条 | `### Git Push #47` ✓ |

### 0.1 事实性订正

1. **任务书称 `DocumentDeleteGuardTest` 用 `STRICT_STUBS`** —— 实测 `:47` 是 `Strictness.LENIENT`。真正的 `STRICT_STUBS` 风险在 `DocumentParseServiceImplEventTest`（无 `@MockitoSettings`）。故「新增 stub 要精确」这条要求落在后者，前者的辅助方法可放心复用。
2. **`assertNoDeleteTouched` 的向量断言是 `verify(jdbcTemplate, never()).update(anyString(), any(Object[].class))`**（`:87`）—— 只用于 `never()`，正向验证不照抄该写法（varargs matcher 歧义），见前序 plan §0.2-4。

---

## Task 1：红灯 —— 只加用例，不改实现

**改动**：`DocumentDeleteGuardTest` 新增 3 例。

1. `cross_tenant_or_missing_document_returns_404`
   ```java
   @Test
   void cross_tenant_or_missing_document_returns_404() {
       givenPublishStatus(null);   // 越权/不存在：契约返回 null
       BizException ex = assertThrows(BizException.class, () -> service.deleteDocument(DOC_ID, TENANT));
       assertEquals(404, ex.getCode());
       assertNoDeleteTouched();
   }
   ```
   注意：`givenPublishStatus(null)` 会生成 `when(...).thenReturn(null)` —— 在 LENIENT 下合法，但更稳妥的写法是直接 `when(publishService.currentPublishStatus(DOC_ID, TENANT)).thenReturn(null);`（语义等价，无 stub 未消费风险）。

2. `missing_document_404_message_matches_document_detail`
   ```java
   assertEquals("文档不存在：ID=" + DOC_ID, ex.getMessage());
   ```

3. `none_document_still_deletable_after_null_guard`
   ```java
   givenPublishStatus(DocumentPublishService.NONE);
   when(jdbcTemplate.update(anyString(), anyString(), anyString())).thenReturn(1);
   when(chunkMapper.delete(any())).thenReturn(2);
   when(documentMapper.deleteById(DOC_ID)).thenReturn(1);
   when(stateMapper.delete(any())).thenReturn(1);

   service.deleteDocument(DOC_ID, TENANT);

   verify(jdbcTemplate).update(anyString(), anyString(), anyString());
   verify(chunkMapper).delete(any());
   verify(documentMapper).deleteById(DOC_ID);
   verify(stateMapper).delete(any());
   verify(eventPublisher).publishEvent(any(DocumentEvent.class));
   ```
   判别力：任何把判据写成 `!NONE.equals(publishStatus)` 的实现都会让本例红。

**红灯执行**：
```bash
export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
mvn -o -Dmaven.repo.local="$MAVEN_REPO_LOCAL" -pl company-rag-document test \
  -Dtest=DocumentDeleteGuardTest -Dsurefire.failIfNoSpecifiedTests=false
```
**预期**：`Tests run: 16, Failures: 2`（第 1/2 例红，第 3 例绿），`Errors: 0`。原文必须记录。
**若第 3 例也红**：说明我对既有行为的判断有误，停下来核查，不放行。

---

## Task 2：实现 —— 新增 4 行前置判据

**文件**：`company-rag-document/src/main/java/com/company/rag/document/service/impl/DocumentParseServiceImpl.java`
**位置**：`:180` 之后、`:181` 的 `PUBLISHED` 守卫之前。

```java
String publishStatus = publishService.currentPublishStatus(id, tenantId);
// 文档不存在或不属于当前租户：currentPublishStatus 契约返回 null（DocumentPublishService:54）。
// null 不命中下方任何常量 equals，会静默跳过全部删除保护并进入删除流程（D5），
// 故必须在此显式拦截，与 getDocumentDetail 的跨租户 404 口径对齐、不泄露他租户记录是否存在。
if (publishStatus == null) {
    throw new BizException(404, "文档不存在：ID=" + id);
}
if (DocumentPublishService.PUBLISHED.equals(publishStatus)) {
    ...（逐字不动）
```

**约束复核（改完立刻自查）**：
- `git diff` 中 `:181-196` 四个 `if` 的条件与 `msg` 字符串**零变化**（只允许行号位移）；
- 未新增任何 mapper / jdbcTemplate 调用；
- 未改 `DocumentPublishService` / Impl 任何一行。

**连带修复**：`DocumentParseServiceImplEventTest` 的 `Given` 段补
```java
when(publishService.currentPublishStatus(100L, 1L)).thenReturn(DocumentPublishService.NONE);
```
并补 `import com.company.rag.document.service.DocumentPublishService;`（同类包，实际无需 import —— 该类就在 `com.company.rag.document.service` 包内，**核实后决定**）。

---

## Task 3：绿灯

同 Task 1 命令，**预期**：`Tests run: 16, Failures: 0, Errors: 0`、`BUILD SUCCESS`。

---

## Task 4：模块全量（窄范围）

```bash
mvn -o -Dmaven.repo.local="$MAVEN_REPO_LOCAL" -pl company-rag-document test
```
**预期**：`Tests run: 165, Failures: 0, Errors: 0`（基线 162 + 新增 3）。若基线与 162 不符，以实测基线为准并在 deploy-log 如实登记差值原因。

---

## Task 5：门禁

```bash
bash scripts/verify.sh
```
**预期**：末行 `[verify] 门禁通过`，退出码 0。`changed_modules` 应识别出 `company-rag-document`（本轮无 web 改动）。

---

## Task 6：真机验收

1. 重打 boot jar：
   ```bash
   WALKTHROUGH_PACKAGE_ONLY=1 scripts/walkthrough-run-app.sh
   bash scripts/check-boot-jar-fresh.sh
   ```
2. `javap` 确认新符号在包内（本轮新增的是**方法内语句**，无新符号；改为确认 `deleteDocument` 字节码含 404 分支 —— 用 `javap -c` 查 `sipush 404` 或字符串常量 `文档不存在：ID=`）：
   ```bash
   cd /d/tmp && rm -rf jarcheck404 && mkdir jarcheck404 && cd jarcheck404 \
     && unzip -o -q /d/tmp/CompanyRag/company-rag-bootstrap/target/company-rag-bootstrap-1.0.0-SNAPSHOT.jar 'BOOT-INF/lib/company-rag-document-*.jar' \
     && unzip -o -q BOOT-INF/lib/company-rag-document-*.jar 'com/company/rag/document/service/impl/DocumentParseServiceImpl.class' \
     && javap -p -c com/company/rag/document/service/impl/DocumentParseServiceImpl.class | grep -c '文档不存在：ID='
   ```
   预期 ≥ 1。
3. 起本地实例：`powershell -File D:/tmp/start-app-walkthrough.ps1`（含 8080 占用预检）。
4. 造数：用 `write_to_file` 生成 `D:/tmp/seed-delete-guard-404.sql`（固定 id + 前缀，只删自己造的 id），`cat ... | docker exec -i docker-pgvector-1 psql -U postgres -d company_rag` 执行。
   - 租户 16（`tenant_hufuinsky`）造 `guard404_` 前缀文档 1 条，`publish_status='NONE'`，带 chunk + vector + state 行 ⇒ 本租户正常删除用例（V6）。
   - 租户 1（`tenant_default`）造 1 条文档 ⇒ 跨租户删除用例（V5）。
   - 租户 16 造 1 条 `PUBLISHED` ⇒ 409 回归（V7）。
5. 取证：`D:/tmp/verify-delete-guard.sh` 同款四表计数，每次 DELETE 前后各一次。
   - V5：`X-Tenant-Id: 16` 删租户 1 的 id ⇒ **HTTP `code=404`**（`R.code`，注意 `GlobalExceptionHandler` 对 `BizException` **不设 HTTP 状态码**，HTTP 仍是 200，判定以响应体 `code` 为准 —— 与既有 409 取证口径一致），四表行数零变化。
   - V6：本租户 `NONE` ⇒ `code=200`，四表归零。
   - V7：本租户 `PUBLISHED` ⇒ `code=409`，文案逐字不变，行数零变化。
6. 清理：`D:/tmp/cleanup-seed.sql`（按固定 id 精确删），复核残留 0 + 孤儿向量 `chunk_id` 悬空数（基线 0/574）。
7. 停实例：`taskkill //F //T //PID <pid>`，复查 8080 无监听。**不动** `company-rag-app` / `docker-pgvector-1`。

---

## Task 7：文档回写

1. `.gientech/harness/api-contracts.md:99` —— 删除保护段末尾补一句：
   「文档不存在或不属于当前租户（`currentPublishStatus` 返回 `null`）⇒ `404`，与 `GET /api/document/{id}` 同口径，不泄露他租户记录是否存在；该拦截同样发生在任何删除动作之前。」
2. `docs/known-improvements-inventory.md` D5 条目 —— **保留条目**，在「收敛方向」后追加「**已修复（2026-12-02）**：`deleteDocument` 开头对 `publishStatus == null` 抛 `BizException(404)`，`currentPublishStatus` 契约零改动；`DocumentDeleteGuardTest` 新增 3 例（越权 404 / 文案对齐 / `NONE` 不误伤），真机跨租户删除由 `200 success` 收敛为 `404` 且四表零变化。D4 仍未修，不在本次范围。」
3. `deploy-log.md` 新增 `### Git Push #48`，格式沿用 #47（record_no / push_time / commit_type / task_id / task_name / branch / remote / staged_files / commit_message / push_command / push_exit_code / remote_head / result / note），如实登记实跑命令、退出码、远端 tip、哪些验证跑了哪些没跑。

---

## Task 8：提交与推送

```bash
git add -A
git commit -m "fix(document): 跨租户删除文档返回 404 而非静默成功"
git push gitee main
git push origin main
```
- 推送前：`git merge-base --is-ancestor <remote-tip> HEAD`，两侧都校验 fast-forward。
- **禁止** `--force`、**禁止** `--no-verify`（两侧 pre-push 实跑 `scripts/verify.sh`）。
- github 若 curl 28/56 失败，**不重试**，如实登记。
- 推送后 `git ls-remote` 取实际远端 tip 回写 #48。
- 本条记录所在提交在推送之后，按仓库既有循环惯例随下一次改动推送，并在 note 中声明。

---

## 交付须如实说明

- 红灯原文计数（Task 1）与绿灯原文计数（Task 3 / Task 4）
- 是否真机验收、用的哪个 jar、跨租户那次实际 `code`
- 未执行项：全仓 `mvn test`、`-Pintegration-test`、任何 `*IT.java`、并发竞态（D4）
- D4 不在本次范围，未顺手修