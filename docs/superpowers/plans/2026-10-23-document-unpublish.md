# 文档下架（unpublish）实施计划

Spec: `docs/superpowers/specs/2026-10-23-document-unpublish-design.md`
验证策略：窄范围——只跑改动的测试类，不跑全仓套件。

## 改动清单（5 个文件）

| 文件 | 改动 |
|---|---|
| `DocumentPublishService.java`（接口） | 加 `void markUnpublished(Long documentId, Long tenantId)` |
| `DocumentPublishServiceImpl.java` | 实现 markUnpublished：CAS PUBLISHED→NONE + 显式发 DocumentEvent(UPDATED) |
| `DocumentParseService.java`（接口） | 加 `void unpublishDocument(Long id, Long tenantId, String reason)` |
| `DocumentParseServiceImpl.java` | 实现 unpublishDocument（置 NONE + 删向量）；改 deleteDocument 409 文案按态分流 |
| `DocumentController.java` | 加 `POST /{id}/unpublish`，ADMIN + AuditLog + reason 校验 |
| `documents.html` | 操作列加「下架」按钮 + prompt 理由必填 + 调接口 |

## 任务顺序（TDD）

### Task 1 — 红：Service 状态机测试
在既有 `DocumentPublishServiceImplTest.java` 追加：
- `markUnpublishedShouldMovePublishedToNoneAndPublishEvent`：mock documentMapper.selectById 返回 PUBLISHED 文档，update 返回 1，断言 `verify(eventPublisher).publishEvent(DocumentEvent UPDATED)`。
- `markUnpublishedShouldRejectPublishing`：来源 PUBLISHING → 断言抛 BizException。
- `markUnpublishedShouldBeIdempotentWhenAlreadyNone`：selectById 返回 NONE → 不 update、不发事件、不抛。
跑 `mvn -o -q -pl company-rag-document test -Dtest=DocumentPublishServiceImplTest` → 编译失败（方法不存在）= 红。

### Task 2 — 绿：实现 markUnpublished
接口 + Impl 加方法。`transition(documentId, tenantId, NONE, Set.of(PUBLISHED))`。
坑：`transition` 仅在 target==PUBLISHED 时发事件；NONE 目标不发。故 markUnpublished 在 transition 返回后，若确实发生迁移则显式 `eventPublisher.publishEvent(UPDATED)`。
为区分「真迁移 vs 幂等命中」，不依赖 transition 返回值（它 void 且幂等也返回），改为：迁移前读 currentPublishStatus，仅当原为 PUBLISHED 才在 transition 后发事件。
重跑 Task1 命令 → 绿。

### Task 3 — unpublishDocument（Service）
`DocumentParseServiceImpl.unpublishDocument`：
1. reason 空白 → `throw new BizException(400, "下架理由不能为空")`。
2. `publishService.markUnpublished(id, tenantId)`。
3. 复用 deleteDocument 里的向量删除 SQL（schema 限定 + tenantId 双过滤），不删 chunk、不删文档记录。
   抽私有方法 `deleteVectors(id, tenantId)` 供 delete/unpublish 共用，避免复制 SQL。
`@Transactional(rollbackFor = Exception.class)`。
注：unpublishDocument 走 markUnpublished 已发 UPDATED 事件失效缓存，无需再发。

### Task 4 — deleteDocument 409 文案分流
按 spec §3.6 表格，把单一 409 改为按 publishStatus 分支返回不同 msg。保留禁删的态集合不变。

### Task 5 — Controller 端点 + 测试
`DocumentController.unpublish`：
```java
@PostMapping("/{id}/unpublish")
@PreAuthorize("hasRole('ADMIN')")
@AuditLog(actionType="UNPUBLISH_DOCUMENT", targetType="document", targetId="#id",
          detail="'下架文档：ID=' + #id + '，理由=' + #reason")
public R<Void> unpublish(@PathVariable Long id, @RequestParam String reason) { ... }
```
新建 `DocumentControllerUnpublishTest`（Mockito 直调，仿 ToolApprovalControllerTest）：
- reason 空白 → 断言 BizException（红→绿由 Service 层已保证，此处验证委托与异常透传）。
- 正常 → verify documentParseService.unpublishDocument 被调用，返回 R.code==200。
跑 `mvn -o -q -pl company-rag-web test -Dtest=DocumentControllerUnpublishTest`。

### Task 6 — 前端 documents.html
- 操作列宽 200→260。
- 加按钮：`v-if="scope.row.publishStatus === 'PUBLISHED' && isAdmin"`，type=warning text，@click=unpublishDoc(row)。
- `isAdmin`：从 localStorage role 取（仿 approval-center.html 写法）。
- `unpublishDoc`：ElMessageBox.prompt（inputValidator 拒空白）→ POST `/api/document/{id}/unpublish?reason=`+encodeURIComponent → 成功后 loadDocuments + 提示「已下架，现可删除」。
- 同步 `mvn -o -q -pl company-rag-web resources:resources`。

## 验证收口
- 两个测试类各自跑绿（scoped）。
- 浏览器/接口实测：admin 对 PUBLISHED 文档下架 → 列表变「未发布」→ 删除成功。
- 提交并推 gitee（github 视网络）。

## 风险点
- 多租户：向量删除 SQL 保持 schema+tenantId 双过滤；CAS 带 tenant_id。
- 权限：后端 @PreAuthorize 是真正边界，前端隐藏仅体验。
- 缓存：markUnpublished 漏发事件 = 下架后旧内容仍可检索（静默故障），Task1 事件断言锁死。
