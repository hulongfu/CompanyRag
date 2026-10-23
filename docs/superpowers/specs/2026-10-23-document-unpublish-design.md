# 文档下架（unpublish）功能设计

日期：2026-10-23
状态：已与用户对齐，待实现

## 1. 背景与问题

`deleteDocument` 对 `PUBLISHED / PENDING_APPROVAL / PUBLISHING / EXPIRED` 四种发布态一律抛 409，
提示「请先撤回审批或下架」——但后端**不存在任何下架/撤回端点**（`DocumentPublishService` 只有
mark 系列正向迁移）。已上架文档在现有 API 下是死路，永远删不掉。前端两处删除入口
（文档管理页、会话页知识库）都撞到同一守卫，用户无处可点。

## 2. 决策记录

| 决策点 | 结论 | 理由 |
|---|---|---|
| 下架是否走审批工作流 | **否**，管理员直接操作 | 下架是可逆的降风险操作（重新送审即可再上架），不满足「不可逆高风险需第二人背书」的审批前提；配工作流需复制超时/续跑/补偿全套，成本约 5 倍 |
| 权限 | 仅 `ADMIN` | 下架影响全租户检索可见性，比单人删文档影响面大；删除都仅 ADMIN/USER + 审计，下架收到 ADMIN 更稳 |
| 向量数据 | **下架即删向量** | 与删除路径一致，实现最简；重新上架走既有送审+向量化流程，零新代码 |
| 交互 | 前端二次确认 + 理由必填，落审计 | 追责链完整，与 DELETE_DOCUMENT 同治理等级 |
| 明确不做（YAGNI） | PENDING_APPROVAL 撤回端点、下架审批流、会话页下架入口、viewer 可见 | 单一出口原则，撤回审批另案 |

## 3. 设计

### 3.1 状态机

`DocumentPublishService` 新增 `markUnpublished(Long documentId, Long tenantId)`：

- 复用既有 `transition()` CAS 机制，合法迁移**只有 `PUBLISHED → NONE`**。
- 其他来源态（PENDING_APPROVAL / PUBLISHING / REJECTED / EXPIRED / NONE）由 `transition`
  的白名单校验抛「非法的发布态迁移」。前端仅在 `publishStatus === 'PUBLISHED'` 时展示下架按钮，
  正常操作不会触发；并发场景下该异常经全局异常处理器返回非 200 code。
- 同态重复调用（已是 NONE）由 `transition` 的幂等分支放行。

### 3.2 检索缓存失效（本设计最大的坑）

`transition()` 现状：仅 `target == PUBLISHED` 时发 `DocumentEvent(UPDATED)`。
下架的目标态是 NONE，**不会自动触发事件**——若不处理，下架后 Redis 检索缓存仍返回旧内容。

因此 `markUnpublished` 必须在 CAS 落库成功后**显式发布**
`DocumentEvent(this, tenantId, documentId, DocumentEventType.UPDATED)`。
用测试锁死这一行为（断言事件发布），防止后续重构回退。

### 3.3 数据清理

Service 层（`DocumentParseServiceImpl` 新增 `unpublishDocument(Long id, Long tenantId, String reason)`，
`@Transactional(rollbackFor = Exception.class)`，与 `deleteDocument` 同构）：

1. `publishService.markUnpublished(id, tenantId)` —— CAS 置 NONE 并发事件。
   现状监听器 `CacheInvalidationListener` 是同步 `@EventListener`（事务内即时执行
   `invalidateByTenant`），与 markPublished 既有语义一致；缓存失效本身幂等，先失效后提交
   最坏情况只是多失效一次，可接受。
2. 删 `vector_store` 向量：复用 `deleteDocument` 中「schema 限定 + metadata->>'tenantId' 过滤」
   双保险 SQL，防误删他租户向量。
3. **chunk 保留**：`requirePublishable` 的 chunk 就绪校验因此天然通过，重新上架 = 既有送审
   流程重新向量化。

事务边界：状态迁移与向量删除同一事务；回滚时两者一起回滚，不出现「无向量但 PUBLISHED」。

### 3.4 API 与权限

`DocumentController` 新增：

```java
@PostMapping("/{id}/unpublish")
@PreAuthorize("hasRole('ADMIN')")
@AuditLog(actionType = "UNPUBLISH_DOCUMENT", targetType = "document",
          targetId = "#id", detail = "'下架文档：ID=' + #id + '，理由=' + #reason")
public R<Void> unpublish(@PathVariable Long id, @RequestParam String reason)
```

- `reason` 必填：空白串返回 400（`BizException`）。
- 返回 `R<Void>`（iron rule：统一响应格式）。
- 非 ADMIN → Spring Security 403；理由缺失/空白 → 400；
  文档不存在或他租户 → 404（`transition` 内既有 notFound 语义）。

### 3.5 前端（documents.html）

- 操作列：`row.publishStatus === 'PUBLISHED' && role === 'admin'` 时显示「下架」按钮
  （danger plain 样式，与「删除」区分）。
- 点击 → `ElMessageBox.prompt`（inputValidator 拒绝空白，提示「下架理由必填」）→
  `POST /api/document/{id}/unpublish?reason=...`（encodeURIComponent）→
  成功后 `ElMessage.success` + 刷新列表；该行发布态变「未发布」，删除按钮随即可用。
- 403/400/404 走既有统一错误提示路径。

### 3.6 删除守卫文案修正

`deleteDocument` 的 409 文案按态分流，不再出现无处可点的指引：

| 态 | 新文案 |
|---|---|
| PUBLISHED | 已上架，请先在文档列表「下架」后再删除 |
| PUBLISHING | 正在向量化上架中，请稍后重试 |
| PENDING_APPROVAL | 存在在途审批单，请先在审批中心处理（通过/拒绝） |
| EXPIRED | 审批已过期，请重新送审后在审批中心处理 |

## 4. 测试（窄范围）

扩展既有 `company-rag-document/src/test/java/com/company/rag/document/service/DocumentPublishServiceImplTest.java`：

- 正常：PUBLISHED → NONE 成功，且发布 `DocumentEvent(UPDATED)`（事件断言）。
- 边界：已 NONE 重复下架幂等放行；并发 CAS 失败重读为 NONE 视为成功。
- 异常：PUBLISHING / PENDING_APPROVAL / EXPIRED → 拒绝迁移；文档不存在/他租户 → notFound。

`DocumentControllerTest`（MockMvc，沿用既有测试基类）：

- USER 角色下架 → 403；reason 空白 → 400；ADMIN + 合法 → 200 且 code==200。

只跑上述两个测试类，不跑全仓套件。

## 5. 风险点（数据库/权限/安全）

- **多租户**：向量删除 SQL 必须保持 schema 限定 + tenantId 双过滤；CAS 更新必须
  `WHERE id=? AND tenant_id=?`（沿用 `transition` 既有纵深防御）。
- **权限**：端点仅 ADMIN；前端按钮隐藏只是体验，后端 `@PreAuthorize` 才是边界。
- **审计**：UNPUBLISH_DOCUMENT 落 `@AuditLog`，理由进 detail，可在审计日志页追溯。
- **缓存一致性**：见 §3.2，事件漏发 = 下架后旧内容仍可被检索，属静默正确性故障，必须有测试锁。
