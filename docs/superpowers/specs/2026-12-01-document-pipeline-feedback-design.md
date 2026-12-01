# 文档管道前端反馈闭环 — 设计文档 v1

日期：2026-12-01
状态：v1（设计已确认，待实施）
范围：`company-rag-document` 的 `fail()` 与状态查询装配 + `company-rag-web` 的 `DocumentController.list()` + 两个前端模板（`index.html` / `documents.html`）
范围外：CDN 本地化（独立 spec）、删除保护 409、SSE 推送、表结构变更

> 本设计只打通"上传 → 进度 → 失败 → 补跑"的反馈闭环，不改管道步骤语义、不改发布状态机、不改权限边界。判据：实施前后 `document_pipeline_state` 的写入内容、重试次数、异常传播路径逐字不变，唯一新增是 `fail()` 对 `rag_document.status/error_msg` 的一次兜底回写和 `/api/document/list` 的 VO 扩展。

---

## 一、问题与证据（2026-12-01 实地核查，HEAD 58c8d4c）

用户提出的 4 个问题全部仍存在。本 spec 处理前 3 项，第 4 项另立 spec。

| # | 问题 | 结论 | 证据 |
|---|---|---|---|
| 1 | 上传无进度与结果反馈 | 仍存在 | `templates/index.html:1474-1482` `onUploadSuccess` 只弹"上传成功"+关弹窗+`loadDocuments()`；`res.data`（taskId）被丢弃。全仓模板 `GET /api/document/status` 零调用，后端 `DocumentController.java:46-51` 接口在。 |
| 2 | 列表状态"死"的 | 仍存在，根因更深 | `index.html:457-459`、`documents.html:39-40` 均 `status === 2 ? '已完成' : '处理中'`；`loadDocuments()` 只在挂载/上传/删除/送审/切租户时调用，无定时器。管道失败只写 `document_pipeline_state.status=FAILED`（`PipelineStepExecutorTemplate.java:318-329`），**从不回写 `rag_document.status=-1`**；即使加轮询，列表仍显示"处理中"。 |
| 3 | 失败补跑入口缺失 | 仍存在，部分场景为死局 | `DocumentController.java:56-64` `POST /{taskId}/retry-step` 存在，模板零调用。VECTORIZE 失败时 `publish_status=PUBLISHING`，删除被 409 拒绝（`DocumentParseServiceImpl.java:174-175`）；仅 VECTORIZE 阶段有自愈且上限 3 次（`DocumentPublishingSelfHealer.java:66-80`）。 |
| 4 | 8 页依赖外网 CDN | 仍存在 | 9 个模板中 8 个从 `cdn.staticfile.net` / `unpkg.com` 加载 Vue 3.4.21、Element Plus 2.6.1 与图标；`mcp-status.html` 是唯一纯 HTML 页；`company-rag-web/src/main/resources/static/` 为空，无本地兜底。另立 spec。 |

### 1.1 历史欠账

`docs/superpowers/specs/2026-09-14-rag-etl-hardening-design.md` §3.3（`:70-71`）、§8（`:173`）明确写了"上传从同步解析变为返回 taskId 后台解析，**前端需配合新增 `/document/status` 轮询**"。该行为变化从未落地，本 spec 是这笔欠账的清偿。

### 1.2 状态取值的口径澄清

`Document.java:23` 注释写"3-失败"，但仓库权威口径是 **-1 失败**：

- `sql/init.sql:95`：`status INTEGER DEFAULT 0, -- -1 失败 0 待处理 1 已切分 2 已向量化`
- `sql/migrations/V4__rag_etl_pipeline.sql:28`、`sql/migrations/README.md:81`：同上
- `DocumentParseServiceImpl.java:101`：失败实际写 `setStatus(-1)`
- `2026-09-14-rag-etl-hardening-design.md:66`、`2026-10-20-document-publish-approval-real-design.md:129`：同上

**结论：`Document.java:23` 的 `3-失败` 是过期注释；本 spec 一律回写 `-1`。** 顺带把该注释订正为 `-1-失败`，不改任何运行时行为。前端不得依赖 `status` 数值做失败判定，统一以 `pipelineStatus` 字符串映射为准。

---

## 二、已确认决策

| 决策点 | 选择 | 理由 |
|---|---|---|
| spec 拆分 | 1-3 一个 spec，CDN 独立 | 前者是数据流闭环，后者是构建/部署改造，依赖与验证方式不同 |
| 状态数据源 | `/api/document/list` 补 taskId 与管道状态（JOIN 语义） | 跨刷新、跨设备有效；失败原因可回显 |
| 页面覆盖 | `index.html` + `documents.html` 两页 | 否则文档管理页仍显示"处理中" |
| 反馈形态 | 上传弹窗改步骤条 + 列表行内详情 | 上传那一刻即有反馈；失败原因与重跑按钮可达 |
| 轮询策略 | 混合：列表初始拉取 + 仅活跃任务轮询 | 空闲不产生 DB 压力，与项目既有注释一致 |
| 删除死锁 | 本 spec 不处理 | 重试按钮覆盖临时故障；确定性失败单独记账 |
| 落地方案 | 方案 A：新增 `DocumentStatusVO` + 两次查询装配，前端两模板各写一份逻辑 | 不改表结构、不动 static/，改动边界清晰 |

### 2.1 方案候选（备选方案未采纳）

| 方案 | 做法 | 判定 |
|---|---|---|
| A | 新增 `DocumentStatusVO`，两次查询按 document_id 装配；前端两模板各写一份状态逻辑 | **采纳** |
| B | 后端同 A；前端抽 `static/js/doc-pipeline-status.js` 共享模块 | 否：引入首个本地静态资源，与 CDN spec 边界交叉 |
| C | 给 `Document` 加 `@TableField(exist=false)` transient 字段并在 list 填充 | 否：污染实体、字段来源不清晰 |
| D | 前端 localStorage 保存 taskId，不改 list 契约 | 否：跨设备/清缓存丢失，与已确认的数据源决策冲突 |
| E | SSE 推送 | 否：新增端点与连接管理，改动最大 |

---

## 三、架构与组件

### 3.1 后端

| 文件 | 动作 | 要点 |
|---|---|---|
| `company-rag-document/.../pipeline/DocumentStatusVO.java` | 新增 | Document 原有字段 + `taskId`(UUID) + `pipelineStatus`(String) + `step` + `errorStep` + `errorMsg` + `retryCount`。与 `PipelineStatusVO` 同包，便于复用语义。 |
| `company-rag-document/.../pipeline/DocumentPipelineService.java` | 新增方法 | `List<DocumentStatusVO> listStatuses(Long tenantId)`；接口签名带 tenantId，保持 fail-closed 传统。 |
| `company-rag-document/.../pipeline/DocumentPipelineServiceImpl.java` | 实现 | 两次查询：① `documentMapper.selectList(eq tenant_id)`；② `stateMapper.selectList(eq tenant_id)`；Java 侧按 `document_id` 建 `Map<Long, DocumentPipelineState>` 装配。不写 SQL JOIN，避开按租户 schema 动态表名与 RLS 的组合风险。无状态行的文档：`pipelineStatus` 取 `doc.status` 映射（0→PENDING、1→CHUNKING、2→SUCCESS、-1→FAILED），`taskId=null`，前端不轮询。 |
| `company-rag-document/.../pipeline/PipelineStepExecutorTemplate.java` | 修改 `fail():318-329` | 在写 `DocumentPipelineState` 之后，用 `UpdateWrapper<Document>` 按 `id + tenant_id` 显式 set `status=-1`、`error_msg`。不调用 `updateById`（整实体会碰 `publish_status`，虽有 `NEVER` 策略但仍应避免）。此写入失败只记 warn，不覆盖原异常。 |
| `company-rag-document/.../entity/Document.java` | 注释订正 | `:23` `3-失败` → `-1-失败`，与 `sql/init.sql:95` 对齐。 |
| `company-rag-web/.../controller/DocumentController.java` | 修改 `list():66-70` | 返回 `R<List<DocumentStatusVO>>`，改调 `documentPipelineService.listStatuses(tenantId)`；`requireTenantId()` fail-closed 保持不变。 |

**1:1 依据**：`retryStep` 复用同一 taskId（`DocumentPipelineServiceImpl.java:180-189`），`submitUpload` 每文档建一条 state（`:79-88`），故 `document_id → state` 为 1:1，装配不会产生重复行。

### 3.2 前端（两模板各一份，不新增静态文件）

| 文件 | 改动 |
|---|---|
| `templates/index.html` | `:457-459` 状态标签改由 `pipelineStatus` 映射；失败行追加 `errorStep/errorMsg` 摘要 + 「重跑」按钮（`:460` 旁，`role !== 'viewer'`）；`:1474-1482` `onUploadSuccess` 保存 `res.data` 到 `activeTasks`，弹窗切步骤条视图不关闭；步骤条按任务逐行展示（`:multiple` 上传场景）；新增 `activeTasks/pollTimer/isTerminal/statusText/retryTask` 一组函数。 |
| `templates/documents.html` | `:39-40` 状态标签同步映射；`:51-63` 操作列追加「重跑」按钮；`loadDocs():115-119` 改为拿 VO 后把非终态 taskId 补入轮询集；新增同组状态函数。 |

状态文案映射（8 态全覆盖，未知值原样显示，沿用 `publishStatusText` 写法）：

| pipelineStatus | 文案 | 标签类型 | 是否终态 |
|---|---|---|---|
| PENDING | 排队中 | info | 否 |
| PARSING | 解析中 | warning | 否 |
| CHUNKING | 切分中 | warning | 否 |
| RAG_INGEST | 入库中 | warning | 否 |
| PENDING_APPROVAL | 待审批 | warning | 否（挂起） |
| VECTORIZING | 向量化中 | warning | 否 |
| SUCCESS | 已完成 | success | 是 |
| FAILED | 失败 | danger | 是 |

`PipelineStatus` 枚举见 `PipelineStatus.java:12-35`，终态判据 `isTerminal()` 仅 SUCCESS/FAILED。

---

## 四、数据流

1. 上传 → `R<UUID>` → 前端存 `res.data` 到 `activeTasks`，弹窗显示该任务步骤条，启动轮询。
2. 每 3 秒对 `activeTasks` 中每个 taskId 并发调 `GET /api/document/status/{taskId}`（带 `X-Tenant-Id` + `Authorization`，复用 `apiRequest`/`authHeaders`）。
3. 返回 `SUCCESS` 或 `FAILED` → 移出 `activeTasks`；集合空 → `clearInterval` 停表。弹窗终态提示后关闭。
4. 页面加载 / 切租户 → `GET /api/document/list` 拿 VO，把非终态且 `taskId != null` 的任务补入 `activeTasks` 并启动轮询。
5. `PENDING_APPROVAL` 视为挂起：从轮询集移出，显示「待审批」，切回页面时（`visibilitychange`）重拉列表恢复；避免为等人工审批空转。
6. 失败行点「重跑」→ `POST /api/document/{taskId}/retry-step` → 后端状态回 `PENDING` → 前端重新入轮询集；若从列表页重跑，列表行内即时显示新进度，不强制打开上传弹窗（上传弹窗此前已在终态时关闭）。
7. 后台 `fail()` 已回写 `doc.status=-1`，跨设备/刷新后即使该设备没轮询，拉列表也能看到失败。

---

## 五、错误处理

| 场景 | 行为 |
|---|---|
| `/status/{taskId}` 非本租户 | 后端返回 `R.ok(null)`（保持既有不泄露契约）；前端视为"任务不可见"，移出轮询集并提示，不重试 |
| 轮询 401 / 网络错误 | 停表 + 提示，不做无限重试；用户刷新或重新操作后重建 |
| 重跑返回业务错误 | 回显后端 `msg`（如"当前发布态不允许全流程重放"），不静默吞掉；不把状态乐观改成 PENDING |
| `fail()` 回写 doc 状态失败 | 记 warn，不覆盖原管道异常；状态表 FAILED 仍是权威源，列表靠 VO 的 `pipelineStatus` 显示失败 |
| 未知 pipelineStatus | 原样显示字符串，标签类型为 info，视为非终态但不轮询（避免未知态空转） |
| 多文件上传 | 步骤条按任务逐行展示，每个独立轮询与终态判定，互不干扰 |

---

## 六、测试

### 6.1 后端单测

- `listStatuses` 租户过滤：只返回本 tenantId 的文档与状态；伪造他租户 taskId 不出现在结果。
- 1:1 装配：有 state / 无 state 的文档都能得到 VO；无 state 时按 `doc.status` 映射且不轮询。
- `fail()` 回写：断言 `rag_document.status=-1` 与 `error_msg` 被写；断言 `publish_status` 未被覆盖。
- 重跑后 `errorStep/errorMsg` 清空（补强既有断言，见 `DocumentPipelineServiceImpl.java:152-154` 的 UpdateWrapper 逻辑）。

### 6.2 前端

仿照 `index.html` 现有 `FRONTEND-PURE-START` 锚点（`:1201` 起），把 `isTerminal` / `statusText` / `statusTagType` / `canRetry` 抽成纯函数，`frontend-tests` 复用同一份源码做断言，勿移动/删除锚点注释。

### 6.3 手工自测清单

1. 上传一个正常文档 → 弹窗步骤条从 PARSING 推进到 SUCCESS → 终态提示后关闭；列表显示"已完成"。
2. 注入切分失败（如损坏文件）→ 弹窗显示 FAILED + errorStep/errorMsg → 点「重跑」→ 回到 PENDING 并重新推进。
3. 上传后刷新页面 → 列表仍显示非终态任务且自动继续轮询到终态。
4. viewer 角色 → 无「重跑」按钮；`POST retry-step` 后端仍 403。
5. 跨租户 taskId 调用 `/status/{taskId}` → 返回 `data:null`，前端停表提示，不泄露。
6. 多文件一次上传 → 每个文件独立一行步骤条，终态互不干扰。

---

## 七、范围外（YAGNI）

- 不做 SSE 推送（轮询已够用）。
- 不改删除保护 409；VECTORIZE 确定性失败删不掉的问题单独记账。
- 不动 CDN / `static/`，留给独立 spec。
- 不新增表字段、不改 `document_pipeline_state` 结构。
- 不改管道步骤顺序、重试策略、发布状态机。

---

## 八、风险与观察项

| 风险 | 说明 | 缓解 |
|---|---|---|
| `fail()` 回写与 `VectorizeStep` 写 `status=2` 竞态 | 后置段失败时 `VectorizeStep` 可能已写 2；回写 -1 需保证顺序 | 回写放在 `fail()` 内部、同一异常路径，且仅当 state 落 FAILED 后执行；单测覆盖 |
| 轮询增多导致 DB 压力 | 每活跃任务 3s 一次 `/status` 查询 | 仅活跃任务轮询、终态即停表、PENDING_APPROVAL 挂起停表 |
| 前端两处逻辑重复 | 两模板各一份，后续易漂移 | 抽纯函数 + 锚点测试锁定；CDN spec 落地时再评估共享模块 |
| `Document.java:23` 注释订正被误读为行为变更 | 实际仅注释，口径与 `sql/init.sql:95` 一致 | 在 commit message 与 §1.2 明确标注 |

---

## 九、验收标准

- 上传后 3 秒内可见步骤条，步骤随后端状态推进；失败时可见错误步骤与原因。
- 列表不再出现"实际失败但显示处理中"的文档；非终态任务在页面停留时自动更新。
- FAILED 文档在 `index.html` 与 `documents.html` 两页均有可用「重跑」入口，且权限由后端强制。
- 空闲（无活跃任务）时零轮询请求。
- 后端既有管道单测、前端既有锚点测试全部通过。
