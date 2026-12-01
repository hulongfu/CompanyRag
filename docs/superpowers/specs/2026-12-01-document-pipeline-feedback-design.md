# 文档管道前端反馈闭环 — 设计文档 v2

日期：2026-12-01
状态：v2（评审后修订，待实施）
修订：v1 → v2 处理审核意见 S1–S5（5 项严重）+ W1–W8（8 项警告），逐条落点见 §10
范围：`company-rag-document` 的 doc 状态同步与查询装配 + `company-rag-web` 的 `DocumentController.list()` + 两个前端模板（`index.html` / `documents.html`）+ API 契约文档同步
范围外：CDN 本地化（独立 spec）、删除保护 409 的后端改动、SSE 推送、`document_pipeline_state` 索引与孤儿清理（登记风险，另立 spec）

> 本设计只打通"上传 → 进度 → 失败 → 补跑"的反馈闭环，不改管道步骤语义、不改发布状态机、不改权限边界。口径：审批终态由 `publish_status` 表达，管道进度由 `pipelineStatus` 表达，二者在 VO 中同时下发、由前端组合显示；`document_pipeline_state` 的写入内容与重试次数逐字不变，新增的是 `rag_document.status/error_msg` 的对称同步与 `/api/document/list` 的 VO 扩展。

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

**结论：`Document.java:23` 的 `3-失败` 是过期注释；本 spec 一律回写 `-1`。** 顺带把该注释订正为 `-1-失败`，不改任何运行时行为。前端不得依赖 `status` 数值做失败判定，统一以 `pipelineStatus` + `publishStatus` 组合映射为准。

### 1.3 双轨状态：审批态不会推进管道态

审核意见 S1 指出并已核实：`markRejected`（`DocumentPublishServiceImpl.java:105-107`）与 `markExpired`（`:110-112`）都只走 `transition()`，后者仅在 `:160-163` CAS 更新 `publish_status`，从不写 `document_pipeline_state`。

- 管道态 `PENDING_APPROVAL` 由 `PipelineStepExecutorTemplate.java:127` 写入；
- 审批通过路径由 `resumeVectorize`（`DocumentPipelineServiceImpl.java:204-206`）推进到 `VECTORIZING`；
- 拒绝路径与过期路径（`DocPublishExpiryListener.java:33` 调用 `markExpired`）**都不推进 state**，因此 `pipelineStatus` 永久停在 `PENDING_APPROVAL`。

若前端只按 `pipelineStatus` 映射并停轮询，用户会永久看到"待审批"，且与列表的 `publishStatus` 列（"已拒绝"/"已过期"）自相矛盾。**这是 v1 设计的致命缺口，v2 用 VO 双字段下发 + 组合映射修复（§3.1/§3.2）。**

---

## 二、已确认决策

| 决策点 | 选择 | 理由 |
|---|---|---|
| spec 拆分 | 1-3 一个 spec，CDN 独立 | 前者是数据流闭环，后者是构建/部署改造，依赖与验证方式不同 |
| 状态数据源 | `/api/document/list` 补 taskId 与管道状态（JOIN 语义） | 跨刷新、跨设备有效；失败原因可回显 |
| 页面覆盖 | `index.html` + `documents.html` 两页 | 否则文档管理页仍显示"处理中" |
| 反馈形态 | 上传弹窗改步骤条 + 列表行内详情（窄栏用 tooltip/展开） | 上传那一刻即有反馈；失败原因与重跑按钮可达 |
| 轮询策略 | 混合：列表初始拉取 + 仅活跃任务轮询 + 单任务上限 | 空闲不产生 DB 压力；崩溃残留任务不永久轮询 |
| 删除死锁 | 后端 409 不处理；UI 给出说明文案 | 重试按钮覆盖临时故障；确定性失败单独记账 |
| 落地方案 | 方案 A：新增 `DocumentStatusVO` + 两次查询装配，前端两模板各写一份逻辑 | 不改表结构、不动 static/，改动边界清晰 |
| v2 新增 | `syncDocState` 私有方法统一 doc 状态同步；VO 带 `publishStatus`；状态源 1:1 取最新一条 | 消除 S1/S2/S4 的对称性与口径缺陷 |

### 2.1 方案候选（备选方案未采纳）

| 方案 | 做法 | 判定 |
|---|---|---|
| A | 新增 `DocumentStatusVO`，两次查询按 document_id 装配；前端两模板各写一份状态逻辑 | **采纳** |
| B | 后端同 A；前端抽 `static/js/doc-pipeline-status.js` 共享模块 | 否：引入首个本地静态资源，与 CDN spec 边界交叉；改用双锚点测试覆盖两页（§6.2） |
| C | 给 `Document` 加 `@TableField(exist=false)` transient 字段并在 list 填充 | 否：污染实体、字段来源不清晰 |
| D | 前端 localStorage 保存 taskId，不改 list 契约 | 否：跨设备/清缓存丢失，与已确认的数据源决策冲突 |
| E | SSE 推送 | 否：新增端点与连接管理，改动最大 |

---

## 三、架构与组件

### 3.1 后端

| 文件 | 动作 | 要点 |
|---|---|---|
| `company-rag-document/.../pipeline/DocumentStatusVO.java` | 新增 | **显式列出字段，不继承/不复用 `Document` 全字段**：`id`、`fileName`、`fileType`、`fileSize`、`chunkCount`、`publishStatus`、`status`（ETL 粗粒度，仅调试用）、`taskId`(UUID)、`pipelineStatus`(String)、`step`、`errorStep`、`errorMsg`、`retryCount`、`createTime`、`updateTime`。**明确不含 `filePath`**（`Document.java:20`，值为上传临时文件绝对路径，见 S5）。 |
| `company-rag-document/.../pipeline/DocumentPipelineService.java` | 新增方法 | `List<DocumentStatusVO> listStatuses(Long tenantId)`；接口签名带 tenantId，保持 fail-closed 传统。 |
| `company-rag-document/.../pipeline/DocumentPipelineServiceImpl.java` | 实现 | 两次查询：① `documentMapper.selectList(eq tenant_id)` 得 `docIds`；② `stateMapper.selectList(eq tenant_id, in document_id, docIds)`；Java 侧按 `document_id` 分组，**取 `create_time` 最大的一条**（先例：`findTaskIdByDocumentId` `:245-251` 已 `orderByDesc(create_time)` 取首条）。不写 SQL JOIN，避开按租户 schema 动态表名与 RLS 的组合风险。无 state 行的历史文档：`pipelineStatus=null`，`taskId=null`，前端显示静态"历史记录"且不轮询、不重跑（见 S4）。 |
| `company-rag-document/.../pipeline/PipelineStepExecutorTemplate.java` | 修改 | ① 新增私有 `syncDocState(Long docId, Long tenantId, int status, String errorMsg)`：用 `UpdateWrapper<Document>` 按 `id + tenant_id` 显式 set `status` 与 `error_msg`（null 用 `.set("error_msg", null)` 写进库），不调用 `updateById`。② `fail():318-329` 在 state 落 FAILED 后调 `syncDocState(..., -1, e.getMessage())`。③ `success():287-300` 在同一路径调 `syncDocState(..., 2, null)`，与 `fail()` 对称清除错误（修 S2）。④ 两处写入失败只记 warn，不覆盖主流程异常。 |
| `company-rag-document/.../pipeline/PipelineStepExecutorTemplate.java` | 构造器变更 | `syncDocState` 需要 `DocumentMapper`，构造器 `:54-74` 增加 `DocumentMapper documentMapper` 参数（也可用已有 `JdbcTemplate` 避免变更，但裸 SQL 写业务字段违反本仓写入口惯例，故不采纳）。**必须同步 3 处显式构造**：`PipelineStepExecutorTemplateTest.java:82`、`ResumeVectorizeTest.java:81`、`DocumentPublishApprovalPipelineIT.java:218`（修 S3）。 |
| `company-rag-document/.../entity/Document.java` | 注释订正 | `:23` `3-失败` → `-1-失败`，与 `sql/init.sql:95` 对齐。 |
| `company-rag-web/.../controller/DocumentController.java` | 修改 `list():66-70` | 返回 `R<List<DocumentStatusVO>>`，改调 `documentPipelineService.listStatuses(tenantId)`；`requireTenantId()` fail-closed 保持不变。 |
| `.gientech/harness/api-contracts.md` | 同步契约 | `:73-78` 的"实际返回 `R<List<Document>>`"改为 `R<List<DocumentStatusVO>>`，列明新增字段与不含 `filePath`（修 W5）。 |

**1:1 依据（订正）**：`retryStep` 复用同一 taskId（`DocumentPipelineServiceImpl.java:180-189`），`submitUpload` 每文档建一条 state（`:79-88`）。但 `document_pipeline_state` 表**没有 `document_id` 唯一约束**（`V4__rag_etl_pipeline.sql:30-57` 只有 tenant_id/status 索引），1:1 仅靠代码约定成立；历史/异常数据仍可能多条，故装配时显式取 `create_time` 最大一条（修审核建议）。

### 3.2 前端（两模板各一份，不新增静态文件）

| 文件 | 改动 |
|---|---|
| `templates/index.html` | `:457-459` 状态标签改为组合映射；侧边栏窄栏中 `errorStep/errorMsg` 放 `el-tooltip` + 点击展开，不内联铺开（修 W6）；`:460` 旁追加紧凑「重跑」按钮（`role !== 'viewer'` 且 `taskId != null`）；`:1474-1482` `onUploadSuccess` 保存 `res.data` 到 `activeTasks`，弹窗切步骤条视图不立即关闭；步骤条按任务逐行展示；新增 `activeTasks/pollTimer/attemptCount/isTerminal/statusText/statusTagType/canRetry/retryTask` 一组函数。 |
| `templates/documents.html` | `:39-40` 状态标签同步组合映射；`:51-63` 操作列追加「重跑」按钮；`loadDocs():115-119` 改为拿 VO 后把非终态且 `taskId != null` 的任务补入轮询集；新增同组状态函数与 `FRONTEND-PURE` 锚点（修 W4）。 |

**组合映射优先级（修 S1）**：先判 `publishStatus`，再判 `pipelineStatus`：

| 优先级 | 条件 | 显示文案 | 标签 | 终态 | 轮询 |
|---|---|---|---|---|---|
| 1 | `publishStatus === 'REJECTED'` | 已拒绝 | danger | 是 | 停 |
| 1 | `publishStatus === 'EXPIRED'` | 已过期 | warning | 是 | 停（保留既有"重新送审"入口） |
| 2 | `pipelineStatus === null`（无 state 历史行） | 历史记录（状态未知） | info | 是 | 停、无重跑 |
| 3 | `pipelineStatus` 八态映射 | 见下表 | 见下表 | 见下表 | 见下表 |

`pipelineStatus` 八态（`PipelineStatus.java:12-35`，终态仅 SUCCESS/FAILED）：

| pipelineStatus | 文案 | 标签类型 | 终态 | 轮询 |
|---|---|---|---|---|
| PENDING | 排队中 | info | 否 | 是 |
| PARSING | 解析中 | warning | 否 | 是 |
| CHUNKING | 切分中 | warning | 否 | 是 |
| RAG_INGEST | 入库中 | warning | 否 | 是 |
| PENDING_APPROVAL | 待审批 | warning | 否（挂起） | 停表，`visibilitychange` 重检 |
| VECTORIZING | 向量化中 | warning | 否 | 是 |
| SUCCESS | 已完成 | success | 是 | 停 |
| FAILED | 失败 | danger | 是 | 停，显示重跑 |

未知值原样显示、标签 info、不轮询（沿用 `publishStatusText` 写法）。`errorMsg` 展示截断 120 字符，完整内容进 tooltip（审核建议）。

---

## 四、数据流

1. 上传 → `R<UUID>` → 前端存 `res.data` 到 `activeTasks`，弹窗显示该任务步骤条，启动轮询。
2. 每 3 秒对 `activeTasks` 中每个 taskId 并发调 `GET /api/document/status/{taskId}`（带 `X-Tenant-Id` + `Authorization`，复用 `apiRequest`/`authHeaders`）。
3. 返回 `SUCCESS` / `FAILED` → 移出 `activeTasks`；集合空 → `clearInterval` 停表。弹窗终态提示后关闭。
4. 页面加载 / 切租户 → `GET /api/document/list` 拿 VO：按 §3.2 组合映射渲染。进轮询集的准入条件为：`publishStatus ∉ {REJECTED, EXPIRED}`、`pipelineStatus` 非空、非终态、非 `PENDING_APPROVAL`、`taskId != null`；不满足者不进集合。
5. `PENDING_APPROVAL` 且 `publishStatus` 非终态 → 挂起：不进轮询集，显示「待审批」，切回页面时（`visibilitychange`）重拉列表；审批拒绝/过期后由列表的 `publishStatus` 覆盖显示为终态（修 S1）。
6. **单任务轮询上限 100 次（约 5 分钟，修 W1）**：超限移出轮询集并显示"状态长时间未更新，请刷新查看"，不无限轮询。补偿器是 `ApplicationRunner`（`DocumentPipelineCompensation.java:51`，仅启动扫一次），崩溃残留任务不会自行恢复，故必须有上限。
7. 失败行点「重跑」→ `POST /api/document/{taskId}/retry-step` → 后端状态回 `PENDING` → 前端重新入轮询集；从列表页重跑时列表行内显示新进度，不强制打开上传弹窗。UI 对 `publishStatus=PUBLISHING` 的失败行附说明文案："该文档发布态为生效中，暂不能删除；请重跑或联系管理员"（修 W7，后端 409 不改）。
8. 后台 `fail()` 已回写 `doc.status=-1`，跨设备/刷新后即使该设备没轮询，拉列表也能看到失败。

### 4.1 多文件上传的批次生命周期（修 W2）

- `el-upload` 的 `multiple`（`index.html:537-538`）使 `on-success` 每文件回调一次。以 `on-change` 的 `fileList` 为批次真值源，维护 `uid → taskId` 映射。
- 弹窗步骤条按 `fileList` 逐行渲染，每行状态取对应 taskId 的轮询结果；上传本身失败（`on-error`）的文件直接标为"上传失败"，不计入任务轮询。
- **关闭条件**：`fileList` 中所有文件都已到终态（上传失败或任务 SUCCESS/FAILED/轮询超限）才允许自动关闭或用户手动关闭；未到终态时关闭需二次确认，关闭后轮询继续由列表页承接。
- 批次结束不依赖"所有任务成功"：失败文件计入终态，与成功文件一样满足关闭条件。

### 4.2 `/status` 返回 null 的语义区分（修 W8）

`PipelineNotFoundAfterDelete` 分支会在 `PipelineStepExecutorTemplate.java:145` 与 `:222` 主动 `stateMapper.deleteById(taskId)`，因此正常删除文档后 `/status` 也返回 `R.ok(null)`。前端处理：

- 若该 taskId 已从最新 `/api/document/list` 的 VO 集合中消失 → 视为正常删除，**静默移出轮询集，不报错提示**；
- 若文档仍在列表中但 `/status` 返回 null → 视为异常，静默停表并 `console.warn`，不向用户报错；
- 跨租户伪造 taskId 不出现在列表 VO 中，走第一分支，同样静默——不泄露、不误报。

---

## 五、错误处理

| 场景 | 行为 |
|---|---|
| `/status/{taskId}` 非本租户 | 后端返回 `R.ok(null)`（保持既有不泄露契约）；前端按 §4.2 静默处理，不报错提示 |
| 轮询 401 / 网络错误 | 停表 + 提示，不做无限重试；用户刷新或重新操作后重建 |
| 轮询超过 100 次 | 停表，提示"状态长时间未更新，请刷新查看" |
| 重跑返回业务错误 | 回显后端 `msg`（如"当前发布态不允许全流程重放"），不静默吞掉；不把状态乐观改成 PENDING |
| `syncDocState` 回写 doc 状态失败 | 记 warn，不覆盖主流程异常；状态表仍是权威源，列表靠 VO 的 `pipelineStatus` 显示 |
| `success()` 清 `error_msg` 失败 | 同样只记 warn；不影响发布态推进 |
| 未知 pipelineStatus | 原样显示字符串，标签 info，视为非终态但不轮询（避免未知态空转） |
| `errorMsg` 过长 | 截断 120 字符 + tooltip 全文 |
| 多文件上传 | 按 §4.1 处理，每个任务独立轮询与终态判定 |

---

## 六、测试

### 6.1 后端单测

- `listStatuses` 租户过滤：只返回本 tenantId 的文档与状态；伪造他租户 taskId 不出现在结果。
- 装配：有 state / 无 state 的文档都能得到 VO；无 state 时 `pipelineStatus=null`、`taskId=null`；同一 document_id 多条 state 时取 `create_time` 最大一条。
- `in(document_id, docIds)` 过滤生效：租户内其他文档的 state 不被装配。
- `syncDocState` 对称性：`fail()` 后断言 `rag_document.status=-1` 且 `error_msg` 被写；`success()` 后断言 `status=2` 且 `error_msg` 被显式置 null；两处均断言 `publish_status` 未被覆盖。
- 构造器变更后 3 处测试构造补齐 `documentMapper`（`PipelineStepExecutorTemplateTest.java:82`、`ResumeVectorizeTest.java:81`、`DocumentPublishApprovalPipelineIT.java:218`），编译通过。
- 重跑后 state 的 `errorStep/errorMsg` 清空（补强既有断言，见 `DocumentPipelineServiceImpl.java:152-154`）。

### 6.2 前端

- 在两个模板都加 `FRONTEND-PURE-START/END` 锚点，把 `isTerminal` / `statusText` / `statusTagType` / `canRetry` / `combineStatus` 抽成纯函数。
- 扩展 `frontend-tests/src/pure-module.js`：现有 `extractPureBlock(html = readFileSync(INDEX_HTML_PATH))`（`:29`）已支持传入 html 文本，新增 `DOCUMENTS_HTML_PATH` 并对两份源码各跑一次同一组断言；`EXPORTED` 列表补入新函数（修 W4）。不接受"documents.html 无回归覆盖"。

### 6.3 手工自测清单

1. 上传一个正常文档 → 弹窗步骤条从 PARSING 推进到 SUCCESS → 终态提示后关闭；列表显示"已完成"。
2. 注入切分失败（如损坏文件）→ 弹窗显示 FAILED + errorStep/errorMsg（长文本截断）→ 点「重跑」→ 回到 PENDING 并重新推进；成功后再看 `error_msg` 已清空。
3. 审批拒绝 / 审批过期 → 列表状态列显示"已拒绝"/"已过期"而非"待审批"，且不启动轮询。
4. 无 state 的历史文档 → 显示"历史记录（状态未知）"，无重跑按钮。
5. 上传后刷新页面 → 列表仍显示非终态任务且自动继续轮询到终态。
6. 跨租户 taskId 调用 `/status/{taskId}` → 返回 `data:null`，前端静默停表，不误报。
7. 正常删除文档 → 残留轮询收到 `data:null` → 静默移除，无错误提示。
8. viewer 角色 → 无「重跑」按钮；`POST retry-step` 后端仍 403。
9. 多文件一次上传 → 每个文件独立一行步骤条；全部终态前弹窗不自动关闭；失败文件计入终态。
10. 人为让任务停在 PARSING 超过 5 分钟 → 轮询停止并提示"请刷新查看"。

---

## 七、范围外（YAGNI）

- 不做 SSE 推送（轮询已够用）。
- 不改删除保护 409；VECTORIZE 确定性失败删不掉的问题单独记账，本 spec 只在 UI 给说明文案。
- 不动 CDN / `static/`，留给独立 spec。
- 不新增表字段、不改 `document_pipeline_state` 结构。
- 不改管道步骤顺序、重试策略、发布状态机。
- 不修 `.gientech/AGENTS.md` 的"文件大小"条目：经核实 `iron-rules.md:42-43` 确有 **R8「文件上传必须限制大小」**（50MB/100MB），AGENTS.md `:40` 的列举与之一致，不存在文档漂移。

---

## 八、风险与观察项

| 风险 | 说明 | 缓解 |
|---|---|---|
| `syncDocState` 回写与 `VectorizeStep` 写 `status=2` 竞态 | 后置段失败时 `VectorizeStep` 可能已写 2；回写 -1 需保证顺序 | 回写放在 `fail()` 内部、同一异常路径，且仅当 state 落 FAILED 后执行；单测覆盖 |
| `document_pipeline_state` 缺 `document_id` 索引 | `V4__rag_etl_pipeline.sql:54-57` 只有 tenant_id/status 索引；`in(document_id, docIds)` 与既有 `findTaskIdByDocumentId:245-251` 均裸查 | 本 spec 不改表；登记为独立 spec，届时补 `idx_pipeline_document(document_id)` |
| 孤儿 state 行累积 | `deleteDocument`（`DocumentParseServiceImpl.java:184-199`）不删 state；仅 pipeline 线程捕获 `PipelineNotFoundAfterDelete` 时清（`:145/:222`），无任务运行时残留 | 同上独立 spec；本 spec 的 `in(docIds)` 至少避免把孤儿装配进 VO |
| 轮询增多导致 DB 压力 | 每活跃任务 3s 一次 `/status` 查询 | 仅活跃任务轮询、终态即停表、PENDING_APPROVAL 挂起停表、单任务 100 次上限 |
| 前端两处逻辑重复 | 两模板各一份，后续易漂移 | 双锚点 + `pure-module.js` 对两份源码跑同一组断言（§6.2）；CDN spec 落地时再评估共享模块 |
| "失败但删不掉"体验负向变化 | 改造后明确显示"失败"，但 PUBLISHING 态删除仍 409 | UI 附说明文案 + 重跑入口；后端改动列入范围外 |
| API 契约漂移 | `/list` 返回类型改变 | 实施时同步 `.gientech/harness/api-contracts.md:73-78` |
| `Document.java:23` 注释订正被误读为行为变更 | 实际仅注释，口径与 `sql/init.sql:95` 一致 | 在 commit message 与 §1.2 明确标注 |

---

## 九、验收标准

- 上传后 3 秒内可见步骤条，步骤随后端状态推进；失败时可见错误步骤与原因（长文本截断 + tooltip）。
- 列表不再出现"实际失败但显示处理中"的文档；审批拒绝/过期显示为"已拒绝"/"已过期"而非"待审批"。
- 无 state 的历史文档显示"历史记录（状态未知）"，不提供重跑。
- FAILED 文档在 `index.html` 与 `documents.html` 两页均有可用「重跑」入口，且权限由后端强制。
- 补跑成功后 `rag_document.error_msg` 被清空。
- 空闲（无活跃任务）时零轮询请求；单任务轮询不超过 100 次。
- 正常删除后残留轮询静默移除，不误报。
- `/api/document/list` 响应不含 `filePath`；API 契约文档已同步。
- 后端既有管道单测、前端两份锚点测试全部通过。

---

## 十、审核意见落点对照

| 编号 | 审核意见 | 判定 | 本版落点 |
|---|---|---|---|
| S1 | 审批拒绝/过期不推进 state，pipelineStatus 永久 PENDING_APPROVAL | 成立（严重） | §1.3、§3.1 VO 带 publishStatus、§3.2 组合映射、§4 第 5 步 |
| S2 | `success()` 只清 state 错误，`doc.error_msg` 残留 | 成立 | §3.1 `syncDocState` 对称调用、§6.1、§9 |
| S3 | 构造器变更与 3 处测试构造漏列 | 成立 | §3.1 构造器行、§6.1 |
| S4 | 无 state 文档 1→CHUNKING / -1→FAILED 映射不成立 | 成立 | §3.1 `pipelineStatus=null`、§3.2 静态文案、§9 |
| S5 | VO 继承 Document 会泄露 `filePath` | 成立 | §3.1 显式字段清单、§9 |
| W1 | 轮询集无存活上限 | 成立 | §4 第 6 步 100 次上限、§5、§9 |
| W2 | 多文件批次结束未定义 | 成立 | §4.1 |
| W3 | 缺 `in(document_id, docIds)`；孤儿 state | 成立 | §3.1 装配、§8 风险登记 |
| W4 | 两模板各一份但只有 index.html 被测 | 成立 | §6.2 双锚点 + 双源码断言 |
| W5 | API 契约未同步 | 成立 | §3.1 契约文档行、§8 |
| W6 | 侧边栏空间不足 | 成立 | §3.2 tooltip/展开、§3.1 VO 不内联长错误 |
| W7 | "失败但删不掉"体验负向 | 成立 | §4 第 7 步 UI 说明、§8 |
| W8 | `/status` null 被过度简化 | 成立 | §4.2 |
| 建议 | `syncDocState` 收敛 | 采纳 | §3.1 |
| 建议 | `document_id` 索引 + delete 清理 state | 采纳但另立 spec | §8 |
| 建议 | 1:1 仅约定、取 create_time 最大 | 采纳 | §3.1 |
| 建议 | 修 AGENTS.md "文件大小"漂移 | **不成立，已驳回** | §7：`iron-rules.md:42-43` R8 确实存在 |
| 建议 | `errorMsg` 截断 | 采纳 | §3.2、§5、§9 |
