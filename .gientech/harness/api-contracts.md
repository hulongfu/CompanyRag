# API 契约 — CompanyRag

## 统一规范

- **基础路径**：`http://localhost:8080`
- **统一响应格式**：`R<T>` = `{ "code": int, "msg": string, "data": T }`（字段名是 `msg`，见 `common/model/R.java`）
- **认证方式**：请求头 `X-Tenant-Id` 传递租户 ID
- **内容类型**：`application/json`（文件上传使用 `multipart/form-data`）
- **分页**：仓库**未引入** MyBatis-Plus 分页插件，分页统一手写 `LIMIT/OFFSET` + 独立 `count` 查询（见 `WorkflowApprovalTaskMapper.selectHistoryPage/countHistory`），响应封装为各自 Service 内的 `PageResult` record

## 健康检查

### GET /actuator/health
- **说明**：应用健康状态
- **响应**：`{ "status": "UP", "components": { "db": {...}, "redis": {...}, "diskSpace": {...} } }`

### GET /actuator/prometheus
- **说明**：Prometheus 指标端点

### GET /actuator/info
- **说明**：应用信息

## RAG 检索

### POST /api/rag/search
- **说明**：RAG 检索（非流式）
- **请求头**：`X-Tenant-Id: {tenantId}`
- **请求体**：
  ```json
  {
    "query": "搜索问题",
    "tenantId": 1,
    "topK": 10,
    "rerankTopK": 5,
    "enableRerank": true
  }
  ```
- **响应**：`R<List<SearchResult>>`

### POST /api/rag/stream
- **说明**：RAG 流式回答（SSE）
- **请求头**：`X-Tenant-Id: {tenantId}`
- **请求体**：
  ```json
  {
    "query": "搜索问题",
    "tenantId": 1
  }
  ```
- **响应**：SSE 流（`text/event-stream`）

### POST /api/rag/retrieve
- **说明**：仅检索文档块，不生成回答
- **请求头**：`X-Tenant-Id: {tenantId}`
- **请求体**：
  ```json
  {
    "query": "搜索关键词",
    "tenantId": 1,
    "topK": 10
  }
  ```
- **响应**：`R<List<DocumentChunk>>`

## 文档管理

### POST /api/document/upload
- **说明**：上传并解析文档
- **请求头**：`X-Tenant-Id: {tenantId}`
- **请求体**：`multipart/form-data`，字段 `file`（支持 PDF/DOCX/TXT/MD/HTML，最大 50MB）
- **响应**：`R<DocumentInfo>`

### GET /api/document/list
- **说明**：文档列表（无分页）
- **请求头**：`X-Tenant-Id: {tenantId}`
- **参数**：无（历史文档中的 `page`/`size` 为失真描述，接口从未实现分页）
- **响应**：`R<List<DocumentStatusVO>>`
- **备注**：`DocumentStatusVO` 显式字段清单（不含 `filePath` 等内部字段），在 `Document` 基础上新增 `taskId` / `pipelineStatus` / `step` / `errorStep` / `errorMsg` / `retryCount`；`publishStatus` 为发布审批权威态，`status` 为 ETL 粗粒度（仅供调试）。`errorMsg` 按角色下发：VIEWER 为 `null`（仅保留 `errorStep`），ADMIN/USER 为 120 字符摘要（原始文本仍落库供排障）。`/api/document/status/{taskId}` 同策略。无租户上下文 fail-closed（`IllegalArgumentException`）。

### POST /api/document/{id}/publish-approval
- **说明**：手动补送发布审批（自动送审失败时的人工兜底入口，D3）
- **请求头**：`X-Tenant-Id: {tenantId}`（缺失租户或 schema 直接 403，不给默认值兜底）
- **鉴权**：`hasAnyRole('ADMIN','USER')`
- **响应**：`R<Map>`
  ```json
  {
    "started": true,
    "instanceId": 12,
    "approvalTaskId": 34,
    "publishStatus": "PENDING_APPROVAL"
  }
  ```
- **失败**：文档尚无管道任务记录 → `400`；已有在途审批 → 由 `DocPublishSubmitGuard` 幂等返回，`started=false` 且 `publishStatus` 读回当前权威态

### DELETE /api/document/{id}
- **说明**：删除文档
- **请求头**：`X-Tenant-Id: {tenantId}`
- **响应**：`R<Void>`
- **删除保护**：`publishStatus ∈ {PENDING_APPROVAL, PUBLISHED, EXPIRED}` 一律拒绝删除，返回 `409`，`msg` 携带当前发布态。`publishStatus == PUBLISHING` 时按该文档的 `document_pipeline_state` 行判定：**全部行均为终态、且最新一条为 `FAILED`** ⇒ 生效流程已终止、无在途执行体，**放行删除并一并清理该文档的全部 `document_pipeline_state` 行**；存在任一行处于非终态、或无任何行、或最新一条为 `SUCCESS` 时返回 `409`。`NONE`/`REJECTED` 直接放行。文档不存在或不属于当前租户（`currentPublishStatus` 返回 `null`）⇒ 返回 `404`，`msg` 为 `文档不存在：ID={id}`，与 `GET /api/document/{id}` 同口径、不泄露他租户记录是否存在。除 `PUBLISHING` 终态放行外的所有拒绝分支（含 `404`），拦截发生在任何删除动作之前（向量、切片、主记录、管道记录均不留痕）。

## 审批中心

底座通用审批接口，文档发布审批复用同一组端点。类级鉴权 `hasAnyRole('ADMIN','USER')`，Service 层再做 task 级 `approverRole` 校验（fail-closed）。

### GET /api/approvals
- **说明**：待办审批列表
- **请求头**：`X-Tenant-Id: {tenantId}`
- **参数**：`role`（可选，按审批角色过滤）、`groupId`（可选，收敛到指定分组）
- **可见性**：`approver_group_id` 非空的分组任务只对**组内成员**可见（SQL 内 EXISTS 过滤，走当前租户 schema + RLS）；成员 EXISTS 内再联查 `public.sys_user_tenant_rel` 做一次读时租户归属，与审批门禁同口径 —— 被移出租户的用户不会在待办里看到分组任务；`approver_role` 与 `approver_group_id` 恰居其一（`chk_wf_appr_target` 强制）
- **注意**：显式传 `role` 时分组任务（`approver_role IS NULL`）会被该条件排除 —— 按角色筛选与按分组筛选语义互斥，不是漏单
- **异常**：无当前用户 id（无认证上下文）⇒ 403，不返回空列表
- **响应**：`List<WorkflowApprovalTask>`（裸返回，历史遗留，未包 `R<T>`）

### POST /api/approvals/{id}/approve
- **说明**：审批决策（两段式：原子翻状态 → resume 注入 `approved`）
- **参数**：`decision`（默认 `true`；`false` 走拒绝分支）
- **响应**：`ApproveResult`（裸返回 `{ "instanceId": long, "ok": boolean }`，历史遗留未包 `R<T>`；新增端点必须包 `R<T>`）

### POST /api/approvals/{id}/reject
- **说明**：拒绝（独立实现，`approved=false` 注入流程）
- **参数**：`reason`（**必填**，为空返回 `400 拒绝必须填写理由`）
- **响应**：`R<ApproveResult>`
- **落库**：`decision_reason` 与 `decided_at` 一并写入；拒绝的后置段在独立事务中执行，不影响决策落库结果

### POST /api/approvals/{id}/resume-retry
- **说明**：resume 失败重试
- **参数**：`decision`（默认 `false` 为 fail-closed：宁可审批人多点一次通过，也不因重试把拒绝翻成通过）
- **响应**：`R<ApproveResult>`

### GET /api/approvals/history
- **说明**：审批历史查询（手写分页）
- **请求头**：`X-Tenant-Id: {tenantId}`（租户只取自上下文，缺失 fail-fast；不接受入参 tenantId，避免越权）
- **鉴权**：`hasRole('ADMIN')`（比类级更严：USER 可见全租户审批记录与拒绝理由属信息越权）
- **参数**：`status`（可选）、`documentId`（可选）、`page`（默认 1，最小 1）、`size`（默认 20，钳制到 `[1,100]`）
- **响应**：`R<PageResult>`
  ```json
  {
    "code": 200,
    "msg": "success",
    "data": { "items": [], "total": 0, "page": 1, "size": 20 }
  }
  ```
- **备注**：`total == 0` 时短路，不再发起列表查询

## 审批分组管理

租户内审批分组（`approver_group` / `approver_group_member`，均在租户 schema 内，RLS 生效）。类级鉴权 `hasRole('ADMIN')` —— 分组是管理动作，与用户管理同档。所有端点 `X-Tenant-Id` 必填，缺失返回 400。

### GET /api/approver-groups
- **说明**：本租户分组列表（含 `memberCount`）
- **响应**：`R<List<ApproverGroup>>`

### POST /api/approver-groups
- **说明**：建组。**无角色字段** —— 分组不携带任何角色语义（分组归属即审批资格）
- **请求体**：`{ "name": "财务组" }`
- **响应**：`R<ApproverGroup>`
- **异常**：`name` 空 ⇒ 400；本租户同名 ⇒ 409

### PUT /api/approver-groups/{id}
- **说明**：改名（被引用中允许改名，id 不变即不断链）
- **请求体**：`{ "name": "财务一组" }`
- **异常**：分组不存在 ⇒ 404；与本租户其它组同名 ⇒ 409

### DELETE /api/approver-groups/{id}
- **说明**：删组，同事务级联删成员
- **响应**：`R<{ deleted, referencingDefinitions, blockingPendingTasks }>`
- **两类引用，处置不同**：
  - **A 类（定义引用）**：`referencingDefinitions` 返回 `graphId=.../name=...` 清单，前端二次确认后**允许删**（可恢复：建新组、改定义指向新 id）。`spec_json` 解析失败的脏定义**保守计入**并标注「解析异常」
  - **B 类（存量 PENDING 任务引用）**：**硬拦 409**，文案列出 `taskId/instanceId` 清单。原因：级联删成员后这些任务成员判定恒 false、原审批人全 403，新建同名组是新 id 救不了旧任务，且系统当前**无改派/强制审批入口** ⇒ 永久死单

### GET /api/approver-groups/{id}/referencing-definitions
- **说明**：A 类引用预查（供删除二次确认前展示）
- **响应**：`R<List<String>>`

### GET /api/approver-groups/{id}/members
- **说明**：成员列表。返回 MyBatis `Map` 行，**键名即 SQL 列标签原样**（`MapWrapper.findProperty` 不做下划线转驼峰）：`user_id` / `username` / `display_name` / `role`
- **异常**：分组不存在 ⇒ 404（RLS 下他租户分组同样查不到，统一 404 不泄露存在性）

### PUT /api/approver-groups/{id}/members
- **说明**：全量覆盖式设置成员
- **请求体**：`{ "userIds": [10, 11] }`
- **异常**：`userIds` 为空/缺失 ⇒ **409**（清空成员会让该分组在途审批单永久无人可批）；含他租户用户 ⇒ 403（`user_id` 跨 schema 外键挡不住，服务层校验 `sys_user_tenant_rel`）；含 viewer ⇒ 400（审批接口类级门禁拒绝 viewer，入组无效）

### GET /api/approver-groups/candidate-users
- **说明**：本租户可选用户，**已排除 viewer**
- **响应**：`R<List<{ userId, username, displayName, role }>>`

## Agent

### POST /api/agent/chat
- **说明**：Agent 对话
- **请求体**：
  ```json
  {
    "message": "用户消息",
    "context": "上下文信息"
  }
  ```
- **响应**：`R<AgentResponse>`

## 租户管理

### GET /api/tenant/list
- **说明**：租户列表
- **响应**：`R<List<TenantInfo>>`

### POST /api/tenant/create
- **说明**：创建租户
- **请求体**：
  ```json
  {
    "tenantName": "租户名称",
    "tenantCode": "租户编码"
  }
  ```
- **响应**：`R<TenantInfo>`

## 页面路由

### GET /
- **说明**：知识库首页

### GET /login
- **说明**：登录页

### GET /admin
- **说明**：管理后台

## 发布状态（`rag_document.publish_status`）

**唯一权威源**：`rag_document.publish_status`。**唯一写入口**：`DocumentPublishService`（实现 `DocumentPublishServiceImpl`，内部用 `UpdateWrapper.set` 单点写入）。`Document.publishStatus` 标了 `@TableField(updateStrategy = FieldStrategy.NEVER)`，任何走实体更新的写入都会被 MyBatis-Plus 忽略——新增写路径必须调 `DocumentPublishService`，不得绕过。

| 值 | 含义 | 检索可见 | 可删除 |
|------|------|:---:|:---:|
| `NONE` | 未发布（免审管道完成后即此态） | 取决于 `status` | 是 |
| `PENDING_APPROVAL` | 待审批（切分落库完成，尚未向量化） | 否 | 否 |
| `PUBLISHING` | 生效中（审批通过，后置段向量化中） | 部分 | 否 |
| `PUBLISHED` | 已上架（向量化完成） | 是 | 否 |
| `REJECTED` | 已拒绝 | 否 | 是 |
| `EXPIRED` | 已过期（审批超时，由对账 Job 联动写入） | 否 | 否 |

- **开关**：`publish.approval.enabled`（默认 `false` = 免审，管道一次跑完）；`publish.approval.timeout-hours`（默认 `24`）。
- **与 ETL 状态正交**：`rag_document.status`（-1/0/1/2）表示解析→切分→向量化进度，`publish_status` 表示发布治理状态，两者不可互相推导。

## 错误码

| code | 含义 |
|------|------|
| 200 | 成功 |
| 400 | 参数错误 |
| 401 | 未授权/租户无效 |
| 403 | 禁止访问（角色不足、缺租户上下文） |
| 404 | 资源不存在 |
| 409 | 状态冲突（如删除受发布态保护的文档、审批状态已被他人变更） |
| 429 | 请求过于频繁（限流） |
| 500 | 系统内部错误 |
| 503 | 服务熔断（LLM 不可用） |