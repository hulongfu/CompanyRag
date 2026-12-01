# 文档管道前端反馈闭环 — 设计文档 v3

日期：2026-12-01
状态：v3（第二轮评审后修订，待实施）
修订：v1 → v2 处理 S1–S5（5 项严重）+ W1–W8（8 项警告）；v2 → v3 处理第二轮 7 条（2 严重 / 3 警告 / 2 建议），逐条落点见 §10.2
范围：`company-rag-document` 的 doc 状态同步与查询装配 + `company-rag-web` 的 `DocumentController` + 两个前端模板（`index.html` / `documents.html`）+ API 契约文档同步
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

第二轮审核 #6 补充：审批模式下 `doc.status` 同样不复位。前置段由 `ChunkStep.java:67` 写 `status=1`（已切分）后即进入 `PENDING_APPROVAL` 并 `return`（`PipelineStepExecutorTemplate.java:124-132`），`success()` 与 `VectorizeStep` 都不执行，故拒绝/过期时 `doc.status` 停留在 **1（已切分）**——不是 0。**注意用户原文写"0-待处理"有误，实际是 1。** 由于 VO 的 `status` 仅调试用、前端不消费，本 spec 只在装配层做回落（§3.2），不改 `markRejected/markExpired` 的状态机。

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
| v3 新增 | 空 `docIds` 守卫；错误详情按角色下发；`syncDocState` 顺带刷 `update_time`；轮询上限改为前端常量；`loadPureFunctions` 参数化 | 处理第二轮 2 严重 + 3 警告 + 2 建议 |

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
| `company-rag-document/.../pipeline/DocumentPipelineServiceImpl.java` | **空集合守卫（修 #1）** | 第 ① 步后若 `docIds.isEmpty()` **直接返回 `Collections.emptyList()`，不执行第 ② 步**。证据：MP 3.5.9（`pom.xml:38`）`AbstractWrapper` 的 `in` 在空集合时 lambda 返回字面量 `()`（反编译 `lambda$inExpression$1c1e924a$1` / `lambda$inExpression$76ac7c4c$1`），生成 `document_id IN ()`；PostgreSQL 对该 SQL 报语法错误，导致 `/api/document/list` 500。新租户首登、清空全部文档时必踩。 |
| `company-rag-document/.../pipeline/PipelineStepExecutorTemplate.java` | 修改 | ① 新增私有 `syncDocState(Long docId, Long tenantId, int status, String errorMsg)`：用 `UpdateWrapper<Document>` 按 `id + tenant_id` 显式 set `status` 与 `error_msg`（null 用 `.set("error_msg", null)` 写进库），不调用 `updateById`；**并显式 `.set("update_time", LocalDateTime.now())`（修 #3，见 §3.1.3）**。② `fail():318-329` 在 state 落 FAILED 后调 `syncDocState(..., -1, e.getMessage())`。③ `success():287-300` 在同一路径调 `syncDocState(..., 2, null)`，与 `fail()` 对称清除错误（修 S2）。④ 两处写入失败只记 warn，不覆盖主流程异常。 |
| `company-rag-document/.../pipeline/PipelineStepExecutorTemplate.java` | 构造器变更 | `syncDocState` 需要 `DocumentMapper`，构造器 `:54-74` 增加 `DocumentMapper documentMapper` 参数（也可用已有 `JdbcTemplate` 避免变更，但裸 SQL 写业务字段违反本仓写入口惯例，故不采纳）。**必须同步 3 处显式构造**：`PipelineStepExecutorTemplateTest.java:82`、`ResumeVectorizeTest.java:81`、`DocumentPublishApprovalPipelineIT.java:218`（修 S3）。 |
| `company-rag-web/.../controller/DocumentController.java` | 修改 `list():66-70` | 返回 `R<List<DocumentStatusVO>>`，改调 `documentPipelineService.listStatuses(tenantId)`；`requireTenantId()` fail-closed 保持不变。 |
| `company-rag-web/.../controller/DocumentController.java` | **错误详情下发策略（修 #2）** | `list()` 与 `status():46-51` 两个端点统一调用私有 `applyErrorMsgPolicy(...)`：原始异常文本仍落库供排障，但下发时 VIEWER 的 `errorMsg=null`（仅保留 `errorStep` 表达失败阶段），ADMIN/USER 下发截断 120 字符的摘要。角色从 `SecurityContextHolder` 读取；不新增端点、不改 `@PreAuthorize` 注解。详见 §3.1.2。 |
| `company-rag-document/.../entity/Document.java` | 注释订正 | `:23` `3-失败` → `-1-失败`，与 `sql/init.sql:95` 对齐。 |
| `.gientech/harness/api-contracts.md` | 同步契约 | `:73-78` 的"实际返回 `R<List<Document>>`"改为 `R<List<DocumentStatusVO>>`，列明新增字段与不含 `filePath`（修 W5）；补充两个端点的 errorMsg 角色策略。 |

**1:1 依据（订正）**：`retryStep` 复用同一 taskId（`DocumentPipelineServiceImpl.java:180-189`），`submitUpload` 每文档建一条 state（`:79-88`）。但 `document_pipeline_state` 表**没有 `document_id` 唯一约束**（`V4__rag_etl_pipeline.sql:30-57` 只有 tenant_id/status 索引），1:1 仅靠代码约定成立；历史/异常数据仍可能多条，故装配时显式取 `create_time` 最大一条（修审核建议）。

#### 3.1.1 空集合守卫的必要性（第二轮 #1，严重）

- MyBatis-Plus 3.5.9 的 `QueryWrapper.in(column, emptyCollection)` **不会自动跳过条件**；字节码显示空集合分支直接 `ldc "()"`，拼出 `document_id IN ()`。
- PostgreSQL 不接受空括号的 IN 列表，抛 `syntax error at or near ")"`，`/api/document/list` 整体 500。
- 触发场景：新租户首次登录（无文档）、用户清空全部文档后刷新——恰是最常见的空状态。
- 修法：`docIds.isEmpty()` → 直接返回空列表；并在 `frontend` 侧确认空列表渲染为"暂无文档"（既有行为）。
- 单测：`listStatuses` 传空文档租户，断言返回空且 Mockito 验证 `stateMapper.selectList` **未被调用**。

#### 3.1.2 错误详情下发策略（第二轮 #2，严重）

- 事实：`DocumentController.list():66-70` 是唯一没有 `@PreAuthorize` 的端点（仅 `requireTenantId()`），viewer 可访问；`status():47` 显式 `hasAnyRole('ADMIN','USER','VIEWER')` 也允许 viewer。`PipelineStatusVO.errorMsg`（`:13`）来自 `e.getMessage()`（`PipelineStepExecutorTemplate.java:326`），常含类名与内部路径。**因此只在 `/list` 脱敏无效，viewer 仍可经 `/status` 拿到同一文本。**
- 策略：原始文本照常落库（排障需要），下发时按角色降级：

| 角色 | `errorMsg` 下发 | `errorStep` 下发 |
|---|---|---|
| ADMIN / USER | 截断 120 字符 | 是 |
| VIEWER | `null` | 是（"VECTORIZE 阶段失败"等安全信息） |

- 实现：`DocumentController` 私有方法 `applyErrorMsgPolicy`，对 `DocumentStatusVO` 与 `PipelineStatusVO` 各一个重载（或抽一个 `ErrorMsgCarrier` 接口），在 `list()` 与 `status()` 返回前统一应用；角色从 `SecurityContextHolder.getContext().getAuthentication().getAuthorities()` 判断 `ROLE_VIEWER`。
- 前端：`errorMsg == null` 时不渲染错误详情区，仅显示 `errorStep`；重跑按钮仍按 `role !== 'viewer'` 控制（viewer 本来就没有）。
- **不改权限边界**：`@PreAuthorize` 注解一个不动，只在数据面做最小化下发。

#### 3.1.3 `update_time` 说明（第二轮 #3）

- 用户的技术机制描述正确：`syncDocState` 用 `UpdateWrapper` 显式 set，不会触发 MP 自动填充。
- 但**前提需订正**：全仓**没有** `MetaObjectHandler` 实现（全局搜索零匹配），`sql/init.sql:99` 只有 `DEFAULT CURRENT_TIMESTAMP` 且无 `ON UPDATE`（PostgreSQL 本身也不支持 MySQL 的 `ON UPDATE CURRENT_TIMESTAMP` 语法），document 模块也从未手动 `setUpdateTime`。**即 `rag_document.update_time` 当前就从不刷新**——`ChunkStep.java:68` / `VectorizeStep` 的 `updateById` 同样不刷新，这是既有通病，不是本 spec 引入的新缺陷。
- 当前无代码按 `update_time` 排序或判断新鲜度（全局搜索只命中 `UserDTO.updateTime` 展示字段），故影响面为零。
- 处理：在 `syncDocState` 里顺手 `.set("update_time", LocalDateTime.now())` 保持自身写入路径完整；**不声称修复了全局**，也不为此新增独立迁移。若将来补 `MetaObjectHandler`，需回头统一各写入路径。

### 3.2 前端（两模板各一份，不新增静态文件）

| 文件 | 改动 |
|---|---|
| `templates/index.html` | `:457-459` 状态标签改为组合映射；侧边栏窄栏中 `errorStep/errorMsg` 放 `el-tooltip` + 点击展开，不内联铺开（修 W6）；`:460` 旁追加紧凑「重跑」按钮（`role !== 'viewer'` 且 `taskId != null`）；`:1474-1482` `onUploadSuccess` 保存 `res.data` 到 `activeTasks`，弹窗切步骤条视图不立即关闭；步骤条按任务逐行展示；新增 `activeTasks/pollTimer/attemptCount/isTerminal/statusText/statusTagType/canRetry/retryTask` 一组函数；轮询上限改用常量 `DOC_POLL_MAX_ATTEMPTS`（§4 第 6 步）。 |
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

未知值原样显示、标签 info、不轮询（沿用 `publishStatusText` 写法）。`errorMsg` 展示截断 120 字符，完整内容进 tooltip；VIEWER 的 `errorMsg=null` 时不渲染详情区（§3.1.2）。

**`status` 字段的装配层回落（修 #6）**：VO 的 `status` 仅供调试，但当 `publishStatus ∈ {REJECTED, EXPIRED}` 时，装配层把它置为 `-1`（终态失败口径）而非 database 原值 1，避免"已拒绝但 status=1（处理中）"的调试误导。**不改数据库、不改 `markRejected/markExpired`**。

---

## 四、数据流

1. 上传 → `R<UUID>` → 前端存 `res.data` 到 `activeTasks`，弹窗显示该任务步骤条，启动轮询。
2. 每 3 秒对 `activeTasks` 中每个 taskId 并发调 `GET /api/document/status/{taskId}`（带 `X-Tenant-Id` + `Authorization`，复用 `apiRequest`/`authHeaders`）。
3. 返回 `SUCCESS` / `FAILED` → 移出 `activeTasks`；集合空 → `clearInterval` 停表。弹窗终态提示后关闭。
4. 页面加载 / 切租户 → `GET /api/document/list` 拿 VO：按 §3.2 组合映射渲染。进轮询集的准入条件为：`publishStatus ∉ {REJECTED, EXPIRED}`、`pipelineStatus` 非空、非终态、非 `PENDING_APPROVAL`、`taskId != null`；不满足者不进集合。
5. `PENDING_APPROVAL` 且 `publishStatus` 非终态 → 挂起：不进轮询集，显示「待审批」，切回页面时（`visibilitychange`）重拉列表；审批拒绝/过期后由列表的 `publishStatus` 覆盖显示为终态（修 S1）。
6. **单任务轮询上限由前端常量 `DOC_POLL_MAX_ATTEMPTS = 100`（约 5 分钟）控制（修 W1，第二轮 #4 调整为可改常量）**：超限移出轮询集并显示"状态长时间未更新，可刷新查看"，不无限轮询。补偿器是 `ApplicationRunner`（`DocumentPipelineCompensation.java:51`，仅启动扫一次），崩溃残留任务不会自行恢复，故必须有上限。项目无配置下发端点（全仓无 `/api/config` 或 `ConfigController`），故不引入后端 `@Value` 配置——那需要新增下发链路，超出本 spec 范围；把上限收进 `FRONTEND-PURE` 锚点内的一个常量，改一处即可（锚点测试保证不被误改）。文案已与真正异常区分：超限提示含"可刷新查看"，401/网络错误提示为"轮询失败，请重试"（§5）。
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
| 轮询 401 / 网络错误 | 停表 + 提示"轮询失败，请重试"，不做无限重试；用户刷新或重新操作后重建 |
| 轮询超过 `DOC_POLL_MAX_ATTEMPTS`（默认 100） | 停表，提示"状态长时间未更新，可刷新查看" |
| 空 `docIds` | `/list` 直接返回空列表，不执行 state 查询（修 #1） |
| VIEWER 请求错误详情 | `/list` 与 `/status` 的 `errorMsg` 均为 `null`，仅下发 `errorStep`（修 #2） |
| 重跑返回业务错误 | 回显后端 `msg`（如"当前发布态不允许全流程重放"），不静默吞掉；不把状态乐观改成 PENDING |
| `syncDocState` 回写 doc 状态失败 | 记 warn，不覆盖主流程异常；状态表仍是权威源，列表靠 VO 的 `pipelineStatus` 显示 |
| `success()` 清 `error_msg` 失败 | 同样只记 warn；不影响发布态推进 |
| 未知 pipelineStatus | 原样显示字符串，标签 info，视为非终态但不轮询（避免未知态空转） |
| `errorMsg` 过长 | 截断 120 字符 + tooltip 全文；VIEWER 无详情区 |
| 多文件上传 | 按 §4.1 处理，每个任务独立轮询与终态判定 |

---

## 六、测试

### 6.1 后端单测

- `listStatuses` 租户过滤：只返回本 tenantId 的文档与状态；伪造他租户 taskId 不出现在结果。
- **空 `docIds` 守卫（修 #1）**：租户无任何文档时 `listStatuses` 返回空列表，且 Mockito `verify(stateMapper, never()).selectList(any())`；单测必须覆盖。
- 装配：有 state / 无 state 的文档都能得到 VO；无 state 时 `pipelineStatus=null`、`taskId=null`；同一 document_id 多条 state 时取 `create_time` 最大一条。
- **孤儿 state 过滤（第二轮 #7）**：state 表中存在 `document_id` 不在 `docIds` 内的行时，该行不出现在任何 VO 中（固化 `in(docIds)` 的缓解行为，防止后续改动破坏）。
- `in(document_id, docIds)` 过滤生效：租户内其他文档的 state 不被装配。
- **错误详情角色策略（修 #2）**：VIEWER 调用 `list()` 与 `status()` 均断言 `errorMsg == null` 且 `errorStep` 非空；ADMIN 断言 `errorMsg` 已截断至 120 字符。
- `syncDocState` 对称性：`fail()` 后断言 `rag_document.status=-1` 且 `error_msg` 被写；`success()` 后断言 `status=2` 且 `error_msg` 被显式置 null；两处均断言 `publish_status` 未被覆盖；**并断言 `update_time` 已刷新**（修 #3）。
- 构造器变更后 3 处测试构造补齐 `documentMapper`（`PipelineStepExecutorTemplateTest.java:82`、`ResumeVectorizeTest.java:81`、`DocumentPublishApprovalPipelineIT.java:218`），编译通过。
- 重跑后 state 的 `errorStep/errorMsg` 清空（补强既有断言，见 `DocumentPipelineServiceImpl.java:152-154`）。

### 6.2 前端

- 在两个模板都加 `FRONTEND-PURE-START/END` 锚点，把 `isTerminal` / `statusText` / `statusTagType` / `canRetry` / `combineStatus` 抽成纯函数，并把 `DOC_POLL_MAX_ATTEMPTS` 放进锚点块（第二轮 #4）。
- **`loadPureFunctions` 参数化（修第二轮 #5）**：现有 `pure-module.js:65-76` 的 `loadPureFunctions()` 对 `EXPORTED`（`:19-26`）中 6 个既有流式函数逐个强校验（`:69-74`），而那 6 个与文档状态无关。若 `documents.html` 复用同一加载器，必须补齐全部 6 个名字，会变成"为不报错而复制的副本"。改法：`loadPureFunctions(html = INDEX_HTML_PATH, exportedNames = EXPORTED)` 参数化，新增 `DOCUMENTS_HTML_PATH`；两页各自定义**自己的**导出集（index 页保留原 6 个，documents 页只导出状态判定函数集），同一组断言分别跑两遍。不要求 documents.html 复制流式函数。
- 扩展 `frontend-tests`：新增 `DOCUMENTS_HTML_PATH` 与 `loadPureFunctions` 的双源码断言（修 W4）。不接受"documents.html 无回归覆盖"。

### 6.3 手工自测清单

1. 上传一个正常文档 → 弹窗步骤条从 PARSING 推进到 SUCCESS → 终态提示后关闭；列表显示"已完成"。
2. 注入切分失败（如损坏文件）→ 弹窗显示 FAILED + errorStep/errorMsg（长文本截断）→ 点「重跑」→ 回到 PENDING 并重新推进；成功后再看 `error_msg` 已清空。
3. 审批拒绝 / 审批过期 → 列表状态列显示"已拒绝"/"已过期"而非"待审批"，且不启动轮询。
4. 无 state 的历史文档 → 显示"历史记录（状态未知）"，无重跑按钮。
5. 上传后刷新页面 → 列表仍显示非终态任务且自动继续轮询到终态。
6. 跨租户 taskId 调用 `/status/{taskId}` → 返回 `data:null`，前端静默停表，不误报。
7. 正常删除文档 → 残留轮询收到 `data:null` → 静默移除，无错误提示。
8. viewer 角色 → 无「重跑」按钮；`POST retry-step` 后端仍 403；**`/list` 与 `/status` 的 `errorMsg` 均为 null**。
9. 多文件一次上传 → 每个文件独立一行步骤条；全部终态前弹窗不自动关闭；失败文件计入终态。
10. 人为让任务停在 PARSING 超过 5 分钟 → 轮询停止并提示"可刷新查看"。
11. **新租户首次登录 / 清空全部文档后刷新 → `/api/document/list` 返回空列表，页面正常显示"暂无文档"，无 500。**

---

## 七、范围外（YAGNI）

- 不做 SSE 推送（轮询已够用）。
- 不改删除保护 409；VECTORIZE 确定性失败删不掉的问题单独记账，本 spec 只在 UI 给说明文案。
- 不动 CDN / `static/`，留给独立 spec。
- 不新增表字段、不改 `document_pipeline_state` 结构。
- 不改管道步骤顺序、重试策略、发布状态机。
- 不新增后端配置下发端点（无 `/api/config`）；轮询上限以锚点内前端常量实现（第二轮 #4）。
- 不修 `.gientech/AGENTS.md` 的"文件大小"条目：经核实 `iron-rules.md:42-43` 确有 **R8「文件上传必须限制大小」**（50MB/100MB），AGENTS.md `:40` 的列举与之一致，不存在文档漂移。

---

## 八、风险与观察项

| 风险 | 说明 | 缓解 |
|---|---|---|
| **空 `docIds` 导致 `/list` 500（第二轮 #1，严重）** | MP 3.5.9 `in(empty)` 生成 `IN ()`，PostgreSQL 语法错误；新租户首登/清空即踩 | §3.1 显式守卫 + §6.1 单测（含 `never()` 校验）；已列入本 spec 实施范围 |
| **viewer 经 `/list` 与 `/status` 看到内部异常文本（第二轮 #2，严重）** | `/list` 无 `@PreAuthorize`、`/status` 显式允许 VIEWER；`errorMsg` 来自 `e.getMessage()` | §3.1.2 两端点统一按角色下发；仅 `/list` 修无效，必须覆盖 `/status`；§6.1 单测 |
| `syncDocState` 回写与 `VectorizeStep` 写 `status=2` 竞态 | 后置段失败时 `VectorizeStep` 可能已写 2；回写 -1 需保证顺序 | 回写放在 `fail()` 内部、同一异常路径，且仅当 state 落 FAILED 后执行；单测覆盖 |
| `document_pipeline_state` 缺 `document_id` 索引 | `V4__rag_etl_pipeline.sql:54-57` 只有 tenant_id/status 索引；`in(document_id, docIds)` 与既有 `findTaskIdByDocumentId:245-251` 均裸查 | 本 spec 不改表；登记为独立 spec，届时补 `idx_pipeline_document(document_id)` |
| 孤儿 state 行累积 | `deleteDocument`（`DocumentParseServiceImpl.java:184-199`）不删 state；仅 pipeline 线程捕获 `PipelineNotFoundAfterDelete` 时清（`:145/:222`），无任务运行时残留 | 同上独立 spec；本 spec 的 `in(docIds)` 至少避免把孤儿装配进 VO，§6.1 加显式断言固化 |
| `rag_document.update_time` 全局不刷新（第二轮 #3） | 无 `MetaObjectHandler`、DB 无 `ON UPDATE`；既有通病，非本 spec 引入，当前无消费方 | `syncDocState` 顺手 set；不声称修复全局；未来补 handler 时统一 |
| 轮询上限偏紧（第二轮 #4） | 100 次≈5 分钟，超大文档可能误判 | 上限为锚点内常量，可按现场调整；提示文案含"可刷新查看"，与真正异常区分 |
| 轮询增多导致 DB 压力 | 每活跃任务 3s 一次 `/status` 查询 | 仅活跃任务轮询、终态即停表、PENDING_APPROVAL 挂起停表、单任务 100 次上限 |
| 前端两处逻辑重复 | 两模板各一份，后续易漂移 | 双锚点 + `pure-module.js` 参数化后对两份源码跑同一组断言（§6.2）；CDN spec 落地时再评估共享模块 |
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
- 空闲（无活跃任务）时零轮询请求；单任务轮询不超过 `DOC_POLL_MAX_ATTEMPTS`（默认 100）。
- 正常删除后残留轮询静默移除，不误报。
- **新租户/空文档租户 `/api/document/list` 返回 `[]` 而非 500。**
- **VIEWER 经 `/list` 与 `/status` 均拿不到 `errorMsg` 原文（为 null）；ADMIN 拿到截断后的摘要。**
- `/api/document/list` 响应不含 `filePath`；API 契约文档已同步。
- 后端既有管道单测、前端两份锚点测试全部通过。

---

## 十、审核意见落点对照

### 10.1 第一轮（v1 → v2）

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

### 10.2 第二轮（v2 → v3）

| 编号 | 审核意见 | 判定 | 本版落点 |
|---|---|---|---|
| 1 | 空 `docIds` → `IN ()` → PostgreSQL 500 | **成立（严重）**，字节码实证 MP 3.5.9 空集合生成 `()` | §3.1 守卫行 + §3.1.1、§5、§6.1、§8、§9 |
| 2 | viewer 经 `/list` 看到 `errorMsg` 内部细节 | **成立（严重）**，但不完整——viewer 还可经 `/status`（`:47` + VO:13）拿到，只修 `/list` 无效 | §3.1.2 两端点统一策略、§5、§6.1、§8、§9 |
| 3 | `syncDocState` 未维护 `doc.updateTime` | 技术机制成立，**影响被高估**：全仓无 `MetaObjectHandler`、DB 无 `ON UPDATE`，该列本来就从不刷新且无消费方 | §3.1.3、§3.1 表格 `.set("update_time", now)`、§6.1、§8 |
| 4 | 100 次上限对超大文档偏紧 | 部分成立：可改常量合理；但"未区分提示"不成立——v2 §4/§5 已有"请刷新查看" | §4 第 6 步常量化、§5、§7、§8 |
| 5 | 双锚点与 `loadPureFunctions` 兼容 | 成立：`pure-module.js:19-26/69-74` 强制 6 个无关流式函数，复制会退化 | §6.2 参数化加载器、两页各自导出集 |
| 6 | 审批拒绝/过期后 `doc.status` 未复位 | 成立（建议）；**订正：实际值是 1（已切分）不是 0** | §1.3、§3.2 装配层回落；不改状态机 |
| 7 | 孤儿 state 缓解无断言 | 成立（建议），低成本采纳 | §6.1 显式断言、§8 |
