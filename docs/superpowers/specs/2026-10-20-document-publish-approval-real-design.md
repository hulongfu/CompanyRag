# CompanyRag 文档发布审批·真实闭环设计（Document Publish Approval, Real E2E）

- **版本**：v3.2.0（v3.1.0 定稿后，按用户对 R10 恢复路径等的复核修订）
- **日期**：2026-10-20
- **状态**：DESIGN_REVIEWED（用户已逐项拍板，可进入 writing-plans）
- **作者**：WorkBuddy（基于实码探查 + v2 评审结论 + 用户逐项拍板）
- **关联文档**：
  - `2026-10-19-workflow-infra-design.md`（v1.7.1 已验证的工作流底座，本设计是其首个真实业务闭环接线）
  - `2026-09-14-rag-etl-hardening-design.md`（既有文档入库管道设计，本设计改造其终态流转）
  - `2026-09-19-approval-gate-design.md` / `2026-09-14-human-in-the-loop-design.md`（既有审批门，底座两段式审批的上游参考）

### v2 → v3 的关键变更（评审驱动）

| # | v2 的问题 | v3 的结论 |
|---|---|---|
| S1 | 补送审必失败：`requirePublishable` 要求 `status==2`，但延迟向量化后待审文档 status 恒为 1 | 校验改为「publish_status 白名单 + `doc_chunk` 就绪」，彻底去掉 `status==2` |
| S2 | `publish_status` 与 `document_pipeline_state.status` 双状态源、无人负责同步；§3.7 与 D3/S3 对「入口校验节点」自相矛盾 | `publish_status` 为唯一权威发布态，`DocumentPublishService` 为唯一写入口；入口校验收敛到 Controller/Service，图内**不再有 submit 节点** |
| S3 | 默认免审模式下无任何代码写 `PUBLISHED`，删除保护据 `NONE` 判定「可删」→ 已上架文档可被直接删 | 免审路径管道末端显式 `markPublished`；删除保护只读 `publish_status` |
| S4 | 超时 EXPIRED 后文档不可批、不可补送、不可删，永久卡死；且 §5.3 声称「无调度置位」与既有 `WorkflowReconcileJob` 冲突 | 复用既有 Job，仅补「回写文档发布态」这一段；`EXPIRED` 进送审白名单 |
| S5 | `resumeVectorize` 失败后 `retryStep` 与 `resume-retry` 两条路径语义冲突且互不互斥 | 生效阶段失败的唯一恢复路径 = `retryStep` 按 step 分流；`resume-retry` 收窄为决策阶段重试并复用原 decision |
| W2 | 向量化跑在 approve 的 HTTP 线程 + `@Transactional` 行锁事务内 → 长事务、请求超时、连接耗尽 | `applyResult` 只投递后置段到管道线程池，`approve` 立即返回；新增 `PUBLISHING` 中间态 |
| S6 | DDL 同步面漏了实际生效路径 `SchemaMigrationConfig`；存量租户根本没有 workflow 两张表 | 同步面由「三处」修正为「四处」，新增 workflow 表启动兜底 runner |

---

### v3.0 → v3.1 的关键变更（实施期风险复核驱动）

| # | v3.0 的问题 | v3.1 的结论 |
|---|---|---|
| N1 | afterCommit 只解决事务内投递竞态，不解决「提交后、投递前崩溃」的悬空 `PUBLISHING`；且 v3.0 未给该窗口任何恢复路径 | 新增 R14：判据 `publish_status=PUBLISHING AND state.status=PENDING_APPROVAL`（不跨模块），启动补偿自动重投；明确**仅启动时扫描**（§4.5 / §4.6 约束 1） |
| N2 | §11 静态扫描只匹配 `.set("publish_status"` 字面量，漏掉「实体字段 + `updateById`」这条最自然的误写路径（`ChunkStep:68`、`VectorizeStep:84` 传整个实体，MP 默认 `NOT_NULL` 会静默覆写） | `Document.publishStatus` 标 `@TableField(updateStrategy = FieldStrategy.NEVER)`，框架层封死后扫描收窄到单点（§2.2 / §11） |
| N3 | R12 写在风险表，但 §4.6 补偿扫描表**没有对应行**，按 §4.6 实施等于空话；且未规定修复必须走统一写入口 | §4.6 补 `SUCCESS + status=2 + PUBLISHING` 对账行，明确**必须复用 `markPublished`**（否则漏发 `DocumentEvent(UPDATED)` 致检索缓存不失效）+ 幂等约束（§4.6 约束 2） |

---

## 0. 决策记录（用户已确认，v3.0.0）

| # | 决策点 | 最终结论 |
|---|---|---|
| D1 | 延迟向量化是否强制 | 配置开关 `publish.approval.enabled`，**全局作用域**（`application.yml`），默认 `false` 免审 |
| D1-a | 开关作用域 | **全局配置**，一个部署实例要么全开要么全关，不引入租户级覆盖、不读 `sys_tenant` |
| D1-b | 运行期切换开关 | **只影响新上传**，在途文档按原路径跑完；存量数据一致性由 V6 一次性回填解决，不做启动期回填 |
| D2 | 多级审批 | 本期单级 `manager`（底座支持多 gate，扩展模式见 §8，本期不引入） |
| D3 | 手动触发端点 | 保留 `POST /api/document/{id}/publish-approval`，语义为「送审入口」，白名单校验 + 幂等 |
| D4 | 审批记录可读性 | approve 按 decision 落 `APPROVED/REJECTED`；reject 落 `reason`；task 携带 `document_id/fileName` |
| D5 | 删除保护 | 合入本期：只读 `publish_status` 判定，`PENDING_APPROVAL/PUBLISHING/PUBLISHED/EXPIRED` 禁删 |
| D6 | 超时 EXPIRED | 合入本期：复用既有 `WorkflowReconcileJob` 置位，新增「回写文档发布态 = `EXPIRED`」 |
| D6-a | 超时的发布态语义 | **`publish_status` 新增独立值 `EXPIRED`**，与 `PENDING_APPROVAL` 同级禁删、可补送审 |
| D7 | 前端状态列 | 文档列表 VO 增加 `publishStatus`，前端渲染六态 |
| D8 | 状态权威源（S2/S3） | `rag_document.publish_status` 为**唯一权威发布态**；`DocumentPublishService` 为**唯一写入口**；枚举扩展 `PUBLISHING` + `EXPIRED`；V6 一次性回填存量 |
| D9 | 生效执行模型（W2） | `applyResult` 只投递后置段到管道线程池，`approve` 立即返回；`markPublished` 从 `applyResult` 移到后置段末尾 |
| D10 | 生效失败恢复路径（S5） | `retryStep` 按 `step` 分流重放后置段；补偿只自动重放 `VECTORIZING`，`FAILED + PUBLISHING` 只告警留人工；`resume-retry` 复用原 task decision |
| D11 | 送审入口校验（S1/S4） | `publish_status ∈ {NONE, REJECTED, EXPIRED}` 且 `doc_chunk` 有行；`PUBLISHING/PUBLISHED/PENDING_APPROVAL` 幂等返回不报错 |
| D12 | 超时回写的依赖方向 | `WorkflowReconcileJob` 发布 common 层 `ApprovalExpiredEvent`，web 侧监听后调 `DocumentPublishService.markExpired`（workflow 不得依赖 document） |
| S1' | 事件命名 | **改名复用**既有零引用的 `DocumentReadyForApprovalEvent` → `DocumentChunkReadyEvent`，不新增同义事件类 |
| S2' | 补偿扫描驱动 | `PipelineStatus` 枚举驱动 + **读 `step` 分流**，不硬编码 SQL 字符串 |
| S3' | 幂等去重 | `document_id` 列**提到阶段①** + 部分唯一索引由数据库兜底并发 |
| S4' | 历史查询定位 | 独立 `GET /api/approvals/history`，返回 `R<T>`，鉴权收紧，手写分页 |
| S5' | DDL 同步面 | **四处同步**（含 `SchemaMigrationConfig` 启动兜底 runner），V6 仅作 DBA 手动通道 |

---

## 1. 背景与目标

### 1.1 现状（实码证据）

**管道链路（全自动，审批对可见性零影响）：**
- `DocumentParseServiceImpl.uploadAndParse`（`:57`，`:105` 发布 `DocumentEvent(ADDED)`）→ `DocumentPipelineServiceImpl.submitUpload`（`:40` 落盘 + 建文档 status=0 + 写 state `PENDING`）→ `AsyncDocumentPipelineExecutor.submit`（`:39`）→ `PipelineStepExecutorTemplate.processTask`。
- `PipelineStepExecutorTemplate.processTask` 的 `flow` 局部定义于 `:76-81`，四步固定：`PARSE→CHUNK→INGEST→VECTORIZE`，全在 pipeline worker 线程一次跑完；`:95-108` 循环「先 pushState 再执行」，`:111` 置 SUCCESS。
- `VectorizeStep.execute:83` 无条件 `doc.setStatus(2)`（已向量化）。
- 因此文档**上传即被向量化并检索可见**，「发布审批」退化为形式流程。

**检索可见性的真实机制（v3 新核实的决定性事实）：**
- 三个检索器全部 `FROM vector_store`：`FullTextRetriever:39`、`FuzzyRetriever:37`、`VectorRetriever`。
- **没有任何检索路径过滤 `rag_document.status` 或 `publish_status`。**
- 推论：「延迟向量化」= 真正控制可见性的唯一手段；`status`/`publish_status` 的职责是**运维可读 + 删除保护判定**，不是可见性开关。这个定位决定了 §2 的状态模型设计。

**审批链（底座已存在，但业务信息缺失/未闭环）：**
- `WorkflowApprovalService.approve:65-82`：带 `@Transactional`；`atomicFlipToApproved:156`（`status=PENDING → APPROVED`，带 tenantId）+ `resume(Map.of("approved", decision))`；catch 后 `atomicRollbackToPending:168`（条件仅 `status='APPROVED'`）。
- `reject:85-87`：直接 `approve(taskId, false)`，**reason 被丢弃**，且自调用绕过 `@Transactional` 代理。
- `resumeRetry:91-105`：硬编码 `Map.of("approved", true)`（`:100`）。
- `createTask:43-55`：`payloadJson = im.toString()`（原生中断元数据，无业务可读字段）。
- `listPending:107-116`：仅查 `status='PENDING'`，无排序、无分页、不支持按 documentId 查。
- `WorkflowInstanceService.start:47-48`：无 `TenantContext.tenantId` 即 ISE；`resume:100-124` catch 仅抛 `RuntimeException`，**不做实例状态补偿**。
- `WorkflowReconcileJob:48-84`：**已经在做 EXPIRED 置位**（`@Scheduled(cron = "0 0 * * * ?")`，默认 24h，task + instance 双置 EXPIRED），但**完全不碰 `rag_document`**。
- `DocPublishWorkflowConfig:50-56`：图为 `START→submit→approvalGate→applyResult→END`，`interruptBefore=["approvalGate"]`，`nodeRoles` gate=manager。
- `DocPublishSubmitNode:35-36`：`requirePublishable` + `markPendingApproval`——**当前唯一写 `publish_status=PENDING_APPROVAL` 的代码**。
- `DocumentPublishServiceImpl:39`：`requirePublishable` 要求 `status == 2`（`STATUS_VECTORIZED`）。
- `DocumentParseServiceImpl.deleteDocument:164`：三元删除（vector_store → doc_chunk → rag_document）+ `DocumentEvent(DELETED)`，**无 publish_status 校验**。

**DDL 落地机制（v3 新核实，决定 S6）：**
- Flyway 被 exclude（`CompanyRagApplication:31`），`V5` 头部自述「本脚本为【手动执行】」。
- 实际给存量租户补结构的是 `SchemaMigrationConfig` 的 7 个 `ApplicationRunner`（启动遍历 `tenant_%` 幂等 DDL），已覆盖 `answer_eval_result` / `tool_approval_request` / `document_pipeline_state` / `eval_regression_report` / `vector_store` RLS 等。
- **`workflow_instance` / `workflow_approval_task` 无任何存量兜底**：`buildWorkflowTableSql`（`TenantServiceImpl:335`）只在 `createTenantSchema:78` 调用，即只对新租户生效；V4/V5 均未建这两张表。

### 1.2 目标

把「文档发布审批」做成**真实端到端闭环**，让审批真正决定内容的检索可见性：

- **G1（核心）**：延迟向量化——管道只在审批前完成解析→切分→落库；向量化（=检索可见）延后到审批通过后。
- **G2**：审批任务携带业务可读信息（文档名等），decision/reason 落库可查。
- **G3**：触发自动化 + 可配置——管道完成后按开关自动进入审批（默认免审兼容既有自动上架）。
- **G4**：删除受审批态保护，避免删除与向量化的竞态。
- **G5**：审批超时联动文档发布态 `EXPIRED`，且超时后仍可补送审，不产生死档。
- **G6**：前端列表区分发布状态列。
- **G7（v3 新增）**：任何失败/过期/崩溃路径都有**唯一且可达**的恢复入口，不允许出现「不可批、不可删、不可见」的死档。

### 1.3 非目标（YAGNI，本期不做）

- 不移植 VueFlow 可视化画布。
- 不做多级审批/会签（底座支持，本期单级；扩展模式见 §8）。
- 不改「工具调用审批」链路（`ToolApprovalService`，与发布审批并存且职责不同）。
- 不做审批通知（邮件/IM 推送）。
- 不做 outbox / 消息重试（事件丢失窗口以「可观测 + 人工 retryStep」兜底，见 §9 R1）。
- 不做租户级开关覆盖（D1-a 已定全局）。

---

## 2. 状态模型（v3 核心：单一权威源 + 字段所有权）

### 2.1 为什么要重写这一节

v2 把发布态拆在 `document_pipeline_state.status` 与 `rag_document.publish_status` 两处写，却没定义谁是权威、谁负责同步；删掉 submit 节点后又没有任何代码写 `PENDING_APPROVAL`。这是 v2 最大的结构性空洞。v3 用「**唯一权威源 + 唯一写入口 + 显式所有权表**」根治。

### 2.2 字段所有权表（实施与评审的权威依据）

| 字段 | 所在表 | 语义 | 唯一合法写入方 | 读取方 |
|---|---|---|---|---|
| `status` | `rag_document` | ETL 进度（-1 失败 / 0 待处理 / 1 已切分 / 2 已向量化） | 各 Step（`ChunkStep:67` 置 1、`VectorizeStep:83` 置 2） | ETL 进度列、`VectorizeStep` |
| `publish_status` | `rag_document` | **发布态 = 唯一权威源** | **`DocumentPublishService`（唯一入口）** | 删除保护、前端发布状态列、送审入口校验、`DocumentPipelineServiceImpl` 装配 `DocumentStatusVO`（只读下行，见下方例外） |
| `status` / `step` | `document_pipeline_state` | 管道执行进度与崩溃恢复定位 | `PipelineStepExecutorTemplate`（pushState/success/fail）、`DocumentPipelineServiceImpl` | 补偿扫描、ETL 进度列、`retryStep` 分流 |
| `status` | `workflow_approval_task` | 审批单态（PENDING/APPROVED/REJECTED/EXPIRED） | `WorkflowApprovalService`、`WorkflowReconcileJob` | 审批列表/历史、去重、超时扫描 |
| `status` | `workflow_instance` | 实例态（RUNNING/INTERRUPTED/COMPLETED/FAILED/EXPIRED） | `WorkflowInstanceService`、`WorkflowReconcileJob` | 实例查询 |

**硬约束**：除 `DocumentPublishService` 外，任何类不得写 `publish_status`。

**已登记的只读例外（v3.2，D7 带来的规则冲突）**：D7 要求文档列表 VO 携带 `publishStatus`，装配层必然需要读取并给 VO 赋值；而 §11 原文「Java 侧 `setPublishStatus` 仅允许出现在 `DocumentPublishServiceImpl`」会把它误判为写库。现登记唯一例外：`DocumentPipelineServiceImpl` 的 `vo.setPublishStatus(doc.getPublishStatus())`，不经过 Mapper、不触碰数据库列。守卫按**语句级**白名单放行这一条（不是文件级），并附反向断言确保 `doc.setPublishStatus(...)` / `.set("publish_status", ...)` 等真实写库写法仍被拦、该语句仍存在于生产代码。该字段的 `FieldStrategy.NEVER` 主防线不变。

仅在文档层面约定不足以防漂移（仓库已有 `k8s/initdb-configmap.yaml:139` 缺列这类先例），且**纯文本静态扫描存在一个致命盲区**：`Document.publishStatus` 是普通实体字段（`Document.java:24`），而 `ChunkStep:68`、`VectorizeStep:84` 走 `documentMapper.updateById(doc)` 传**整个实体**；MP 默认更新策略 `NOT_NULL` 意味着任何人 `doc.setPublishStatus(...)` 后调 `updateById` 都会**静默改写权威发布态**，而扫描 `.set("publish_status"` 字面量正好漏掉这条最自然的路径。

**框架层根治（必须先于静态扫描实施）**：

```java
// Document.java —— updateById 永不写该列，只能经 UpdateWrapper 显式写
@TableField(updateStrategy = FieldStrategy.NEVER)
private String publishStatus;
```

（`FieldStrategy.NEVER` 在 MP 3.5.9 存在，已核对 `mybatis-plus-annotation-3.5.9`。）加上后写路径被压缩为「`DocumentPublishServiceImpl:69` 那一处 `UpdateWrapper.set`」，静态扫描只需守这一个点。§11 的扫描断言据此收窄。

### 2.3 `publish_status` 状态机（六态）

```
   NONE ──送审──► PENDING_APPROVAL ──审批通过──► PUBLISHING ──后置段成功──► PUBLISHED
                    │        │                        │
                    │        └──超时──► EXPIRED        └──失败──► (FAILED + PUBLISHING，人工 retryStep)
                    ▼
                 REJECTED                    补送审白名单：{NONE, REJECTED, EXPIRED}
```

| 值 | 语义 | 向量已写入 | 可删 | 可送审 |
|---|---|---|---|---|
| `NONE` | 未进入发布流程 | 免审模式可能已写 | ✅ | ✅ |
| `PENDING_APPROVAL` | 等人工审批 | ❌ | ❌ | 幂等返回 |
| `PUBLISHING` | **（新）审批通过，后置向量化执行中** | 写入中 | ❌ | 幂等返回 |
| `PUBLISHED` | 已上架，检索可见 | ✅ | ❌ | 幂等返回 |
| `REJECTED` | 审批驳回 | ❌ | ✅ | ✅ |
| `EXPIRED` | **（新）审批超时** | ❌ | ❌ | ✅ |

> 注 1：`NONE` 在免审模式下向量化由管道末端 `markPublished` 收敛为 `PUBLISHED`，因此免审模式稳态不会出现「`NONE` + 已向量化」（V6 回填负责清理历史遗留）。
>
> 注 2（D6-a 已拍板）：`EXPIRED` 与 `PENDING_APPROVAL` **同级禁删**，但**可补送审**——可补送即是 S4 死锁的解，不依赖放开删除。代价是要删一份已过期文档须走「补送审 → 驳回 → 删除」，本期接受此约束（保持禁删规则只有一条判据：非 `REJECTED/NONE` 一律禁删）。

### 2.4 合法迁移白名单（由 `DocumentPublishService` 入口断言，白名单外一律拒绝）

入口断言的实现形式必须是**白名单**（列出允许的目标态），而不是「枚举禁止项后放行其余」——后者会把未来新增的态默认放行。`markXxx(documentId, tenantId)` 读当前 `publish_status` 后按下表判定，白名单外抛 `BizException`：

| 写入方法 | 允许的「当前态 → 目标态」 | 说明 |
|---|---|---|
| `markPendingApproval` | `NONE → PENDING_APPROVAL`、`REJECTED → PENDING_APPROVAL`、`EXPIRED → PENDING_APPROVAL` | 即送审白名单（D11）；`PENDING_APPROVAL → PENDING_APPROVAL` 幂等放行（自动触发与手动补送可能并发） |
| `markPublishing` | `PENDING_APPROVAL → PUBLISHING` | 唯一来源是 `applyResult`（§4.4） |
| `markPublished` | `PUBLISHING → PUBLISHED`、`NONE → PUBLISHED` | 前者是审批路径；后者是免审模式管道末端（§4.2，此时发布态一直是 `NONE`） |
| `markRejected` | `PENDING_APPROVAL → REJECTED`、`PUBLISHING → REJECTED` | 后者覆盖「已通过但后置段前被驳回」的极少数时序 |
| `markExpired` | `PENDING_APPROVAL → EXPIRED` | 超时只可能发生在待审期 |

**明确禁止的迁移（三条回归断言）**：

1. `PUBLISHED → PENDING_APPROVAL` —— 已上架不得倒退回待审；
2. `EXPIRED → PUBLISHING` —— 超时文档必须经重新审批，不能直接生效；
3. `PUBLISHING → PENDING_APPROVAL` —— §4.5 的 R10 afterCommit 投递失败补偿已改为**不回滚**（保留 `PUBLISHING+PENDING_APPROVAL` 交由 §4.6 R14 启动补偿重投），故不存在任何合法产生该迁移的路径，一旦出现即为状态倒流。

违反即抛 `BizException`，避免 §1.1 中 `retryStep` 全流程重放导致的状态倒流。

> 幂等与断言的边界：`markPublished` 的对账重入（§4.6 约束 2，R12）在并发下可能读到「当前态已是 `PUBLISHED`」，此时应**容忍为成功**（`rows==0` 即视为已被他人修好），不得当作非法迁移抛错。断言只拒「倒流」，不拒「已到位」。

### 2.5 `PipelineStatus` 加状态

新增 `PENDING_APPROVAL`（非终态）。`isTerminal()` 维持「仅 SUCCESS/FAILED」，但**必须先修正其 Javadoc**（当前 `PipelineStatus:27-29` 注释语义写反且无调用点），并由 §11 断言测试锁定「非终态扫描集合 == 全部非终态（含 `PENDING_APPROVAL`）」——`PENDING_APPROVAL` **进入扫描集合**，是否重投由其 `publish_status` 二次判定（见 §4.6：`PUBLISHING` 重投、`PENDING_APPROVAL` 不动）。

| 状态 | 语义 | 终态 |
|---|---|---|
| PENDING / PARSING / CHUNKING / RAG_INGEST | 前置段进行中 | 否 |
| **PENDING_APPROVAL（新）** | 前置段完成，等人工审批，**尚未向量化** | 否 |
| VECTORIZING | 后置段向量化中 | 否 |
| SUCCESS | 管道全部完成 | 是 |
| FAILED | 任一阶段失败 | 是 |

---

## 3. 架构与依赖方向

### 3.1 依赖方向红线（R1）

硬约束：`common → tenant/document → rag → agent → web → bootstrap`（`.gientech/harness/iron-rules.md` R1），禁止反向依赖。

因此：
- document 模块**不能**调用 `WorkflowInstanceService`（workflow 在 web 之下）。
- workflow 模块**不能**调用 `DocumentPublishService`（document 在其上游）。

两条反向需求都用同一招解：common 层 `ApplicationEvent` + web 侧监听。

### 3.2 采用模式：Spring 事件解耦（双向各一条）

```
document 模块（上游）                     web 模块（下游）
────────────────────                     ─────────────────────────────
PipelineStepExecutorTemplate             ① DocPublishApprovalTrigger(@EventListener)
  前置段 PARSE→CHUNK→INGEST                ← DocumentChunkReadyEvent
  → state=PENDING_APPROVAL                 → 恢复 TenantContextSnapshot
  → publishEvent(DocumentChunkReadyEvent)  → 幂等去重 → instanceService.start
                                           → 图在 approvalGate 前 interrupt

workflow 模块（上游）                     web 模块（下游）
────────────────────                     ─────────────────────────────
WorkflowReconcileJob                     ② DocPublishExpiryListener(@EventListener)
  task/instance = EXPIRED（既有）          ← ApprovalExpiredEvent
  → publishEvent(ApprovalExpiredEvent)     → DocumentPublishService.markExpired
```

事件类均放 `company-rag-common`（两端都可见的最小公约数）。web 侧监听是唯一碰 `WorkflowInstanceService` / 跨模块写口的地方。

---

## 4. 阶段①——开关 + 延迟向量化 + 异步生效（核心闭环）

### 4.1 配置开关（D1 / D1-a / D1-b）

新增 `publish.approval.enabled`（`application.yml`，全局，默认 `false`）：
- `false`（默认，免审）：维持全自动 `PARSE→CHUNK→INGEST→VECTORIZE→SUCCESS`，**并在末端 `markPublished`**（修 S3）。
- `true`（强制审批）：前置段完成后置 `PENDING_APPROVAL` + 发事件，向量化延后到审批通过后。

配置注入 document 侧 `PipelineStepExecutorTemplate`（开关决定路径），web 侧不感知。
**运行期切换只影响新上传**（D1-b）；在途任务按其提交时的路径跑完；存量历史数据由 V6 一次性回填（§7），不做启动期回填。

### 4.2 管道模板按开关分流

`PipelineStepExecutorTemplate.processTask` 把 `:76-81` 的单一 `flow` 拆为两段：

- **免审（默认）**：`FULL_FLOW = PARSE→CHUNK→INGEST→VECTORIZE`，成功后 `success(task)` **并调 `publishService.markPublished(documentId, tenantId)`**（修 S3：默认模式也必须写权威发布态）。
- **需审批**：
  - **前置段** `PRE_FLOW = PARSE→CHUNK→INGEST`，结束后按 **state → publish_status → 事件** 顺序执行：
    1. `pushState(task, taskId, PENDING_APPROVAL, "INGEST")`（先落执行进度）；
    2. `publishService.markPendingApproval(documentId, tenantId)`（再写权威发布态）；
    3. `publishEvent(new DocumentChunkReadyEvent(...))`（最后发通知）；
    4. 返回（不置 SUCCESS/FAILED）。
  - **后置段** `POST_FLOW = VECTORIZE`，由新增 `resumeVectorize` 执行，成功后 `success(task)` **并调 `markPublished`**（D9：生效落点从 `applyResult` 移到这里）。

顺序要求：**先落 state、再写 publish_status、最后发事件**。事件是「通知」，两个库内写入是「事实」；反序会出现「审批单已建但文档还是 NONE」。

### 4.3 `resumeVectorize`（后置段入口）

```
PipelineStatus resumeVectorize(UUID taskId, Long tenantId)
```
（统一此签名，v2 §3.3 的 `resumeVectorize(task)` 作废）

- 按 tenantId 收敛载入 `document_pipeline_state`；校验 `status ∈ {PENDING_APPROVAL, VECTORIZING}`，否则抛异常。
- **不得校验 `publish_status == PUBLISHING`**：投递发生在 `approve` 的事务内（§4.5），pipeline 线程可能先于事务提交开跑，此时 `markPublishing` 尚不可见，校验必然误失败。后置段的准入判据只有 `document_pipeline_state.status`（该表写入不受 `approve` 事务管辖）。
- 置 `VECTORIZING` 后跑后置段（`VECTORIZE` → `success` → `markPublished`）。
- **复用模板既有 `assertFailClosed`**（`PipelineStepExecutorTemplate:131-142`，ThreadLocal + `current_schema()` 双校验），**不做二次 schema 校验**，避免与 resume 新建的 `OverAllState` 读态冲突。
- **异常处理**：模板 catch → `fail(FAILED)` → **向上抛**。调用方是异步投递（§4.5），异常落 pipeline 线程日志 + 指标；`publish_status` 停在 `PUBLISHING` 即为「生效失败」的可观测标记。

### 4.4 web 侧图改造（去掉 submit 节点）

- **图结构改为 `START → approvalGate → applyResult → END`**（入口边必须显式 `START→gate`，否则 compile 抛 missing Entry Point）。
- **删除 `DocPublishSubmitNode`**（连带 `DocPublishNodes.SUBMIT` 常量）。其原有两项职责重新安置：
  - `requirePublishable` 校验 → 上移到送审入口（Controller/Service，见 §4.7），v2「入口校验节点」的含糊表述在此定死：**校验在入口，不在图内**。
  - `markPendingApproval` → 由管道前置段负责（§4.2 步骤 1）；手动补送审路径由入口负责。
- `DocPublishGateNode` 保留（interruptBefore 挂起点，无业务动作）。
- `DocPublishApplyResultNode` 决策（fail-closed）改为**只做决策分派，不做耗时工作**：
  - `approved=true` → 先 `publishService.markPublishing(documentId, tenantId)`，再 `documentPipelineService.submitVectorize(taskId, tenantId)`。该服务方法**自身不投递**，只注册 `TransactionSynchronization.afterCommit`，由 afterCommit 调 `AsyncDocumentPipelineExecutor.submitPostFlow(taskId, tenantId, snapshot)`（分层与时机见 §4.5；在事务内直接投递会引入 §4.5 所述的反向覆盖竞态）。**立即返回，不同步跑向量化**。
  - **`PUBLISHING` 的写入方就是这里**（`applyResult`，处于 `approve` 的事务内）。顺序不能反：先置 `PUBLISHING` 再投递，才能保证「投递成功 ⇒ 发布态已标记」。
  - `approved=false`（含 state 读不到 `approved`，fail-closed）→ `publishService.markRejected(documentId, tenantId)`。
  - 投递被拒（pipeline 线程池队列满，`AsyncDocumentPipelineExecutor:41` AbortPolicy）→ 走 §4.5 的 **afterCommit 补偿路径（不回滚）**，`approve` 返回 5xx 仅作提示。

### 4.5 异步生效模型（D9，修 W2）

**为什么必须异步**：`approve` 带 `@Transactional`（`WorkflowApprovalService:65`），`resume` 在其内同步 `invokeAndGetOutput`（`WorkflowInstanceService:107`）。若向量化留在 `applyResult`，则全量 chunk 的 `embeddingModel.embed()` 网络调用跑在 HTTP 线程 + 持有 `workflow_approval_task` 行锁的事务内；embedding 抖动会连锁造成审批表锁等待与连接耗尽——**故障半径波及其他租户**。

**改法**：新增 `AsyncDocumentPipelineExecutor.submitPostFlow(taskId, tenantId, snapshot)`，复用既有 `documentPipelineExecutor` 线程池（`DocumentPipelineConfig:36`，已有 `@PreDestroy` 优雅关闭）。

**投递方法不得吞异常（P3）**：`submitPostFlow` 的**入队调用（`executor.submit`）必须把 `RejectedExecutionException` 直接抛出**给 afterCommit/normal 调用方。注意既有 `AsyncDocumentPipelineExecutor.submit:39-49` 的 `try/catch(Throwable)` 位于 **worker 线程 lambda 内部**，而 AbortPolicy 的 `RejectedExecutionException` 是入队时**同步**抛给调用方的，本就不会被它吞掉——但新方法若在外围再包 `catch` 吞掉就会让 R10 永不触发。故本条作为显式实施约束写死：**入队调用不允许 `catch` 吞 `RejectedExecutionException`**。

**worker 线程内租户上下文恢复（P4）**：`submitPostFlow` 投递后，worker 线程内必须**先 `TenantContextSnapshot.apply()`（=captured）再调 `resumeVectorize`，`finally` 中 `TenantContext.clear()`**。`resumeVectorize` 复用 `assertFailClosed:131-142`，要求 `ThreadLocal schema == current_schema()`；pipeline 线程无缺省租户上下文，不 apply 必抛。（既有 `processTask:89` 自己 apply，但新入口须显式声明，不可隐式依赖。）

**投递时机（关键，否则引入新竞态）**：必须在 `approve` 事务**提交之后**投递（`TransactionSynchronization.afterCommit`），不能在事务内。原因：事务内投递会让 pipeline 线程看到未提交状态——轻则读到 `publish_status` 仍为 `PENDING_APPROVAL`（§4.3 已据此取消该校验），重则 pipeline 线程先提交 `PUBLISHED`、approve 事务随后提交 `PUBLISHING`，把状态永久覆盖回「生效中」。

**afterCommit 投递失败的补偿（此时事务已提交）**：**不做任何回滚**。保留 `publish_status=PUBLISHING + state.status=PENDING_APPROVAL` ——该组合本身就是 §4.6 R14 行的命中判据，重启即被 `DocumentPipelineCompensation` 自动重投后置段。**不回滚的理由**：回滚 `publish_status` 会把状态从「PUBLISHING+PENDING_APPROVAL」（R14 可命中）变回「PENDING_APPROVAL+PENDING_APPROVAL」（与「尚未审批」不可区分，R14 永不触发，运行期内不可自动恢复的伪死档）；且 `task` 已 APPROVED、`instance` 已 COMPLETED（`WorkflowInstanceService:89/121`），若靠「审批人重试 resume」恢复，需依赖引擎对 completed 线程 resume 行为（是否重跑 applyResult→重新 markPublishing+submitPostFlow），该语义未经验证也不该在审批请求路径上依赖。因此投递被拒时仅返回 5xx 提示，恢复完全交给启动补偿。§4.4 的「抛异常靠事务回滚」表述以本节为准，仅适用于 `markPublishing` 之后、投递之前的同步失败。

**状态语义随之明确**：`workflow_instance.COMPLETED` 表示「**审批决策已生效**」，不再等价于「内容已可见」；可见性由 `publish_status` 表达。这是异步化必须写清的语义代价。

> **afterCommit 不解决崩溃窗口**：它只消除「事务未提交即投递」的竞态。`commit` 与 `afterCommit submit` 之间进程崩溃，会留下 `task=APPROVED / instance=COMPLETED / publish_status=PUBLISHING / state=PENDING_APPROVAL` 且无后置段任务的悬空态。该窗口由 §4.6 的 R14 行在**启动时**自动重投兜底，不引入 outbox。

### 4.6 崩溃补偿调整（S2' + D10）

`DocumentPipelineCompensation` 当前扫描 `status NOT IN ('SUCCESS','FAILED')`（`:93-94`）且**不读 `step`、一律全流程重跑**（`:107-117`）。改为：

| 扫描到 | 动作 | 理由 |
|---|---|---|
| `PENDING/PARSING/CHUNKING/RAG_INGEST` | 重放**前置段** | 前置段未完成 |
| `PENDING_APPROVAL` + `publish_status=PENDING_APPROVAL` | **不动**，仅 WARN 指标 | 等人工审批；顺带暴露「有 state 无审批单」的 R1 窗口 |
| `PENDING_APPROVAL` + `publish_status=PUBLISHING` | **自动重投后置段**（R14） | afterCommit 崩溃窗口：决策已提交、投递未发生（§4.5） |
| `PENDING_APPROVAL` + `publish_status` 为**其他值（含 NONE）** | **不动**，仅 WARN 指标 + 记 R1 缺口 | 前置段顺序为 `pushState(PENDING_APPROVAL)` → `markPendingApproval`，两步间崩溃得 `state=PENDING_APPROVAL + publish_status=NONE` 且无审批单；该组合可经「收录到送审白名单（NONE 可送审）/删除」自救，补偿不自动改状态（兜底分支，穷尽组合） |
| `VECTORIZING` | **自动重放后置段** | 进程崩溃遗留，说明根本没跑完，重放安全（`VectorizeStep` 有 `ON CONFLICT DO NOTHING`） |
| `FAILED` + `publish_status=PUBLISHING` | **不自动重放**，只 WARN 指标 | 重试已耗尽的真失败（如 embedding 服务故障），自动重放等于把失败调用再排队 |
| `SUCCESS` + `status=2` + `publish_status=PUBLISHING` | **修复为 `PUBLISHED` 并打 WARN**（R12） | 向量已写、`markPublished` 未执行的崩溃窗口；**必须复用 `markPublished` 而非裸 SQL**，否则漏发 `DocumentEvent(UPDATED)` 导致检索缓存不失效 |

扫描分两类，不再硬编码 SQL 字符串：
- **非终态扫描**：由枚举驱动（遍历 `PipelineStatus` 非终态集合，**含 `PENDING_APPROVAL`**，据其 `publish_status` 决定「不动」或「重投」）。
- **终态对账扫描**：额外覆盖 `SUCCESS`/`FAILED` 与 `publish_status` 的组合（R12 / §4.6 末两行），这类组合不在非终态集合内，须单独一条查询。

**三条实施约束**：

1. **扫描只在启动时执行，不得改为周期任务**。`publish_status=PUBLISHING + state=PENDING_APPROVAL` 在正常运行时是合法瞬态（事务已提交、pipeline 尚未抢跑）。补偿器是 `ApplicationRunner`（`DocumentPipelineCompensation:39`），启动期无在途事务，判定无假阳性；若将来改周期扫描，必须加 `state.update_time < now() - N 分钟` 时间护栏。
2. **对账/修复必须幂等**。R12 与 R14 均走条件更新（`WHERE publish_status='PUBLISHING'`）收敛并发；R12 复用 `markPublished` 时须容忍 `rows==0`（`DocumentPublishServiceImpl:71-73` 会抛 `notFound`），把「已被其他线程修好」当作成功而非报错。
3. **补偿扫描必须联表取 `publish_status` 才能分流**：`collectNonTerminalTasks`（`DocumentPipelineCompensation:91-124`）当前只取 `task_id/document_id/tenant_id/file_path`，不读 `publish_status`；§4.6 表所有按 `publish_status` 分流的行（R12/R14/不动分支）都依赖它。改造时对 `document_pipeline_state` 与 `rag_document` 做 JOIN（按 `document_id` 取值），缺失 `rag_document` 行时按 `publish_status=NONE` 处理（走兜底分支）。

### 4.7 送审入口与幂等（D3 / D11 / S3'）

`POST /api/document/{id}/publish-approval` 保留，改造为：

1. **入口校验**（新 `requirePublishable` 规则，修 S1）：
   - 文档存在且 `tenant_id` 匹配（保留既有纵深防御）；
   - `publish_status ∈ {NONE, REJECTED, EXPIRED}` → 允许送审；
   - `publish_status ∈ {PENDING_APPROVAL, PUBLISHING, PUBLISHED}` → **幂等返回**当前状态，不报错（避免重复点击造成 409 噪音与状态倒退）；
   - `doc_chunk count > 0` → 否则拒绝「文档尚未完成切分」（判据与 `IngestStep:32-35` 一致，复用既有语义）。
   - **删除 `status == 2` 校验**（`DocumentPublishServiceImpl:39`）：延迟向量化后待审文档 status 恒为 1，保留则补送审 100% 抛异常。
2. `markPendingApproval`。
3. 恢复/捕获 `TenantContext` → `instanceService.start(GRAPH_ID, {documentId, taskId})`。
4. **幂等去重**：按 `document_id` 查在途 `PENDING` 单；并由部分唯一索引在数据库层兜底并发（§7）——「查后插」本身有竞态，而全仓无分布式锁（无 `RLock` 用法）。

`DocPublishApprovalTrigger` 监听器走完全相同的校验与去重逻辑（抽公共方法），保证自动触发与手动补送语义一致。

### 4.8 事件类改名复用（S1'）

`company-rag-common/.../event/DocumentReadyForApprovalEvent` 已存在且**零发布方、零监听方**，字段（`documentId/tenantId/fileName/schema`）与需求完全一致。**直接改名**为 `DocumentChunkReadyEvent`（死类改名零风险），不新增同义事件类。语义：仅表达「文档前置段（chunk）就绪」，审批与否由消费方决定。

### 4.9 事务与竞态说明（风险点）

- 管道各步独立落库、无统一事务（沿用既有）。前置段按 §4.2 顺序「state → publish_status → 事件」写；发事件失败会导致文档停在 `PENDING_APPROVAL` 但无审批单，本期不引入消息重试（§9 R1），以 WARN 指标 + 手动 `publish-approval` 端点兜底。
- `approve` 的事务只覆盖「task 状态翻转」，不含向量化（D9 的直接收益）。

---

## 5. 阶段②——审批记录可读性

### 5.1 `approve` 区分 decision

`atomicFlipToApproved` 当前无条件置 `APPROVED`（`:156-165`）。改为按 decision 落 `APPROVED` / `REJECTED`，并记录 `decided_at`。`assertCanApprove`（`:143-153`，角色 fail-closed）保持不变。

### 5.2 两段式补偿适配（修 W4，随 D10 一并处理）

- `atomicRollbackToPending:168-176` 条件从 `status='APPROVED'` 扩展为 `status IN ('APPROVED','REJECTED')`，否则「拒绝后 resume 失败」会 409 死锁。
- **`resumeRetry:91-105` 必须修**：当前硬编码 `Map.of("approved", true)`（`:100`）。回滚条件扩展后，「拒绝 → resume 失败 → 回滚 PENDING → 点重试」会**把拒绝变成通过**，属权限级正确性缺陷。改为从 task 读取原 decision 后再 resume。
- `reject(taskId, reason)` 不再自调用 `approve`（自调用绕过 `@Transactional` 代理），改为独立实现翻转 `REJECTED` + 写 `decision_reason`。

### 5.3 Task 携带业务信息

`createTask:43-55` 增写入 `document_id`（新增列）与结构化 `payload_json`（含 `documentId/fileName`），供列表/历史渲染。
**`document_id` 列必须在阶段①就位**（S3'）——阶段①的幂等去重依赖它，不能等到阶段②。

### 5.4 历史查询端点（S4'）

新增独立 `GET /api/approvals/history?status=&documentId=&page=&size=`：
- **不复用** `listPending`（`:107` 仅查 PENDING、无排序无分页）。
- **返回 `R<T>`**（铁律 R4）。既有 `WorkflowApprovalController` 返回裸对象属既有违规，**新端点不得重犯**。
- **鉴权收紧**：既有控制器类级 `hasAnyRole('ADMIN','USER')` 会让 USER 看到全租户历史与拒绝原因；本端点要求 `ADMIN` 或 `manager`。
- **分页手写 `LIMIT/OFFSET` + 独立 count**：仓库未启用 MP `PaginationInnerInterceptor`（既有先例见 `EvalRegressionReportMapper:13` 的注释与处理方式）。

---

## 6. 阶段③——删除保护 + 前端 + 超时

### 6.1 删除保护（D5，修 S3）

`DocumentParseServiceImpl.deleteDocument:164` 删除前校验 `publish_status`（**只读权威源**，不掺 `status`）：
- `PENDING_APPROVAL` / `PUBLISHING` / `PUBLISHED` / `EXPIRED` → 拒绝删除（409 语义），提示先撤回/下架；
- `REJECTED` / `NONE` → 允许删除。

> `PUBLISHING` 必须禁删：否则向量化进行到一半被删，`VectorizeStep:50` 抛 `PipelineNotFoundAfterDelete` → 模板 `:113` 删 state → 留下半套向量数据。
> 与既有事后兜底互补：事前拦截（本节）+ `PipelineNotFoundAfterDelete` 清理（`PipelineStepExecutorTemplate:112-115`）。

### 6.2 前端状态列（D7）

**实码现状（决定改法）**：不存在文档列表 VO——`DocumentController:76-84` 直接返回 `R<List<Document>>`（组装在 `DocumentParseServiceImpl:153-160`），而 `Document` 实体**已有 `publishStatus` 字段**（`Document.java:24`）。因此**后端零改动**即可透传发布态，本项是纯前端改造，不要去新建 VO。

- `documents.html`（表格页，表头 `:28-45`，`status` 列在 `:33-39`）：新增「发布状态」列，渲染 `publishStatus`。
- `templates/index.html`（文档区是侧栏卡片而非表格，渲染 `:432-449`，`status` 文案在 `:444-446`）：卡片补一行发布态。
- 两处**六态全覆盖 + 未知值兜底**：
  `NONE→未发布 / PENDING_APPROVAL→待审批 / PUBLISHING→生效中 / PUBLISHED→已上架 / REJECTED→已拒绝 / EXPIRED→已过期`；未知值渲染原值，不得留空。
- ETL 进度 `status`（现有 `已完成/处理中` 文案）与发布态 `publishStatus` 两列并存，互不覆盖。

### 6.3 超时联动 EXPIRED（D6 / D6-a / D12）

**既有事实**：`WorkflowReconcileJob:48-84` 已每小时把超时 `PENDING` task 与对应 instance 置 `EXPIRED`。本期**不重复实现置位**，只补缺口：

1. Job 在成功置 `EXPIRED` 后发布 common 层 `ApprovalExpiredEvent(documentId, tenantId, taskId)`（workflow 不得依赖 document，故走事件，与 `DocumentChunkReadyEvent` 同构）。
2. web 侧 `DocPublishExpiryListener` 监听 → `TenantContextSnapshot` 恢复 → `publishService.markExpired(documentId, tenantId)`。
3. 超时阈值沿用 `DEFAULT_TIMEOUT_HOURS = 24`（`:29`，当前仅 setter 无配置项），本期提为配置项 `publish.approval.timeout-hours`，保持默认 24 不变。

**死锁消解（S4）**：`EXPIRED` 进送审白名单（D11）→ 超时可补送，这是死锁的唯一解（D6-a 明确 `EXPIRED` 仍禁删）。补送时**新建工作流实例**（旧 instance 已 EXPIRED，threadId 不复用），旧 task 保留 `EXPIRED` 作为审计痕迹。

---

## 7. 数据模型 / DDL 变更（S5'：四处同步）

> **Flyway 已被 exclude**（`CompanyRagApplication:31`），`sql/migrations/*.sql` 为**手动执行**通道。给存量租户补结构的**实际生效路径是 `SchemaMigrationConfig` 的启动 `ApplicationRunner`**。v2 的「三处同步」漏了这一处，按 v2 实施会导致存量租户缺列。

| # | 位置 | 作用对象 | 本期变更 |
|---|---|---|---|
| 1 | `TenantServiceImpl.buildWorkflowTableSql:335`（新租户建表） | 新建租户 | `workflow_approval_task` 增 `decision_reason VARCHAR(512) NULL`、`document_id BIGINT NULL` + 部分唯一索引；核对 `rag_document.publish_status`（`:196` 已有） |
| 2 | **`SchemaMigrationConfig` 新增 `migrateWorkflowTables()`**（存量租户，实际生效路径） | 存量租户 | ① 兜底建 `workflow_instance` / `workflow_approval_task`（**当前完全没有**，存量租户点审批即 `relation does not exist`）；② `ADD COLUMN IF NOT EXISTS` 补两列；③ 建部分唯一索引。沿用既有 `forAllTenantSchemas` + schema 名白名单 + `isOwnerPrivilegeError` 降级为 warn 的模式 |
| 3 | `sql/init.sql`（全新库 public 模板） | public 模板 | **注意：`init.sql` 当前完全没有 `workflow_instance` / `workflow_approval_task`（核查命中 0），不是「加列」而是「建表」**。列需直接包含 `decision_reason VARCHAR(512) NULL`、`document_id BIGINT NULL` + 部分唯一索引；核对 `rag_document.publish_status`（`:96` 已有） |
| 4 | `k8s/initdb-configmap.yaml`（与 init.sql 同源） | public 模板 | 同 3（同样需整表新建 workflow 两表）；并补 `rag_document.publish_status`（`:139-152` 建表段当前缺该列，属同源纪律修复） |
| 5 | `sql/migrations/V6__document_approval_readability.sql` | 存量库（DBA 手动） | 仿 V5 的 `DO ... FOR schema_record IN ... LIKE 'tenant_%' LOOP EXECUTE format(...) END LOOP` + `ADD COLUMN IF NOT EXISTS` 幂等 + 手动验证查询注释。**文档需注明：本脚本不自动执行，自动路径见 #2** |

**V6 额外承担一次性回填（D8）**：

```sql
-- 免审模式历史数据：已向量化但发布态停留在 NONE → 收敛为 PUBLISHED
UPDATE <schema>.rag_document SET publish_status = 'PUBLISHED'
 WHERE status = 2 AND publish_status = 'NONE';
```

**部分唯一索引（S3'，数据库层兜底并发去重）**：

```sql
CREATE UNIQUE INDEX IF NOT EXISTS idx_<schema>_wf_task_pending_doc
    ON <schema>.workflow_approval_task (document_id)
    WHERE status = 'PENDING' AND document_id IS NOT NULL;
```

> `document_pipeline_state` 无需加列（`PENDING_APPROVAL` 只是 `status` 的新值）。
>
> **风险点（数据库/权限）**：#2 的启动 runner 在 production 以非属主 `company_rag_app` 执行 DDL 会 `must be owner` 失败，须沿用 `isOwnerPrivilegeError` 降级为 warn 而不中断启动（既有 7 个 runner 同款处理）；这意味着**生产环境的 workflow 建表仍需 DBA 用 superuser 执行 V6 才能真正落地**，此依赖必须写进部署清单，否则启动日志只有 warn、上线后审批仍报缺表。

---

## 8. 关键流程时序

### 8.1 需审批（开关开）——上传 → 待审批

```
POST /api/document/upload
  → DocumentPipelineServiceImpl.submitUpload（落盘 + doc.status=0 + state=PENDING）
  → AsyncDocumentPipelineExecutor.submit
  → PipelineStepExecutorTemplate（前置段 PARSE→CHUNK→INGEST）
    → pushState(PENDING_APPROVAL, step=INGEST)
    → publishService.markPendingApproval          ← 写权威发布态
    → publishEvent(DocumentChunkReadyEvent)
  → DocPublishApprovalTrigger（监听）
    → TenantContextSnapshot.of(tenantId, schema).apply()（finally clear）
    → 入口校验 + 幂等去重（document_id 查在途 PENDING）
    → instanceService.start(doc-publish-approval, {documentId, taskId})
      → START→approvalGate 前 interrupt → createTask(PENDING, document_id, fileName)
      → instance = INTERRUPTED
```

### 8.2 审批通过（异步生效）

```
POST /api/approvals/{id}/approve?decision=true
  → [事务内] task: PENDING→APPROVED（带 tenantId）
  → resume({approved:true})
    → applyResult：markPublishing → 注册 afterCommit 投递
  → 事务提交（publish_status=PUBLISHING 此刻对外可见）
  → afterCommit: submitPostFlow(taskId, tenantId, snapshot)（不得吞拒；worker 内 apply 快照） ← 提交后才投递（§4.5）
  → approve 返回 {instanceId, publishStatus:"PUBLISHING"}
  ── 异步 ──
  pipeline 线程：resumeVectorize（准入只看 state.status，见 §4.3）
    → state=VECTORIZING → VECTORIZE（doc.status=2）→ state=SUCCESS
    → publishService.markPublished                  ← 生效落点（D9）
    → DocumentEvent(UPDATED) 触发检索缓存失效
  → 文档检索可见
```

### 8.3 生效失败与恢复（D10）

```
异步后置段抛错
  → 模板 catch → state=FAILED(error_step=VECTORIZE)
  → publish_status 停在 PUBLISHING（= 生效失败标记，禁删、不可重复送审）
  → WARN 指标：approval_publishing_failed

人工恢复：POST /api/document/{taskId}/retry-step
  → 分流判定：state.step == VECTORIZE 且 publish_status == PUBLISHING
      → 走 resumeVectorize（只重放后置段，末尾 markPublished）
    否则
      → 维持既有全流程重放；重放前断言 publish_status ∈ {NONE, REJECTED}，否则拒绝
        （防止重放前置段 → 再发事件 → 给已审批通过的文档重复建审批单）
```

### 8.4 审批驳回 / 超时 / 补送审

```
驳回：POST /api/approvals/{id}/reject?reason=...
  → [事务内] task: PENDING→REJECTED（写 decision_reason）
  → resume({approved:false}) → applyResult → markRejected
  → 文档保持不可见，可删除、可补送审

超时：WorkflowReconcileJob（每小时）
  → task=EXPIRED + instance=EXPIRED（既有）
  → publishEvent(ApprovalExpiredEvent) → web 监听 → markExpired
  → publish_status=EXPIRED（禁删、可补送审）

补送审：POST /api/document/{id}/publish-approval
  → 白名单 {NONE, REJECTED, EXPIRED} + doc_chunk 有行 → 新建实例（旧实例保持 EXPIRED）
  → 白名单外（PENDING_APPROVAL/PUBLISHING/PUBLISHED）→ 幂等返回当前状态
```

### 8.5 删除保护

```
DELETE /api/document/{id}
  → publish_status ∈ {PENDING_APPROVAL, PUBLISHING, PUBLISHED, EXPIRED} → 409 拒绝
  → publish_status ∈ {REJECTED, NONE} → 三元删除（vector_store→doc_chunk→rag_document）+ DocumentEvent(DELETED)
```

---

## 9. 风险与缓解

| # | 风险 | 缓解 |
|---|---|---|
| R1 | 前置段落库 → 发事件之间崩溃，文档停 `PENDING_APPROVAL` 无审批单 | 补偿扫描该状态时打 WARN 指标（§4.6）使其可发现；手动 `publish-approval` 端点补送；本期不做 outbox |
| R2 | 异步线程 schema 丢失 | 复用 `TenantContextSnapshot` + 模板 `assertFailClosed:131-142`；`resumeVectorize` 不做二次校验 |
| R3 | 删除与后置向量化竞态 | §6.1 事前拦截（含 `PUBLISHING`）+ `PipelineNotFoundAfterDelete` 事后清理 |
| R4 | 迁移漏改致新老租户结构不一致 | §7 四处同步清单 + `ADD COLUMN IF NOT EXISTS` 幂等 + **启动 runner 才是实际生效路径**；生产需 DBA 以 superuser 跑 V6（§7 风险点） |
| R5 | 事件重复触发建多张审批单 | 监听器按 `document_id` 查在途 PENDING + 部分唯一索引数据库层兜底（§7） |
| R6 | 审批无限挂起 | `WorkflowReconcileJob` 既有 EXPIRED + 本期回写 `publish_status=EXPIRED` |
| R7 | 回滚条件与 decision 翻转不匹配导致 409 死锁 | §5.2 回滚条件扩为 `IN (APPROVED, REJECTED)` |
| R8 | `resumeRetry` 硬编码 approved=true，把拒绝变成通过 | §5.2 改为读原 task decision 后 resume |
| R9 | 生效阶段失败后 `retryStep` 全流程重放导致状态倒流 + 重复审批单 | §8.3 按 step 分流 + 重放前 publish_status 断言 + §2.4 禁止迁移入口拦截 |
| R10 | pipeline 线程池队列满，投递被拒（AbortPolicy） | afterCommit 补偿 **不回滚**：保留 `publish_status=PUBLISHING + state=PENDING_APPROVAL`（天然命中 R14 判据），由启动补偿自动重投后置段，彻底规避「completed 线程 resume 语义未定义」；`approve` 返回 5xx 仅作提示（§4.5） |
| R13 | pipeline 线程先于 `approve` 事务提交开跑，读到旧发布态或反向覆盖 `PUBLISHED` | 投递延迟到 afterCommit（§4.5）+ `resumeVectorize` 不校验 `publish_status`（§4.3） |
| R11 | `publish_status` 被入口外的代码改写，权威源退化 | `@TableField(updateStrategy = NEVER)` 从框架层封死 `updateById` 路径（§2.2）+ §11 收窄后的扫描断言。仅靠文本扫描不足以覆盖「实体字段 + `updateById`」这条最自然的误写路径 |
| R12 | 崩溃窗口：向量已写但 `markPublished` 未执行 | 对账：`SUCCESS + status=2 AND publish_status='PUBLISHING'` → **复用 `markPublished`**（不得裸 SQL，否则漏发 `DocumentEvent(UPDATED)` → 检索缓存不失效）并打 WARN；容忍并发下 `rows==0`（§4.6 约束 2） |
| R14 | `approve` 事务已提交、afterCommit 投递前进程崩溃 → 悬空 `PUBLISHING`，永不出向量 | 判据 `publish_status=PUBLISHING AND state.status=PENDING_APPROVAL`（单看 document 两表，不跨模块）→ 启动补偿自动重投后置段；**仅启动时扫描**，避免与正常运行瞬态冲突（§4.6 约束 1） |

---

## 10. 多级审批扩展点（本期不实现，仅留接口）

底座已支持多 gate。将来接多级只需三处，不动状态机：
1. `DocPublishWorkflowConfig` 增 gate 节点与边，`nodeRoles()` 声明各 gate 角色；
2. `resume` 已按 `node()` 自动为下一个挂起 gate 建 task（`WorkflowInstanceService:112-119`）；
3. `publish_status` 保持 `PENDING_APPROVAL` 不变——「第几级」属 task 维度事实，不该挤进发布态枚举。

---

## 11. 测试策略

- **document 单测**
  - `PipelineStepExecutorTemplate`：开关关 → 全自动 SUCCESS **且调用 `markPublished`**；开关开 → 前置段置 `PENDING_APPROVAL` + 发事件 + 不置 SUCCESS。
  - `resumeVectorize`：正常续跑并 `markPublished` / 状态不在白名单拒绝 / 幂等重入 / 抛异常时 state=FAILED 且异常上抛。
  - 补偿扫描（枚举驱动 + step 分流）：`VECTORIZING` 自动重放、`PENDING_APPROVAL+publish_status=PUBLISHING` 重投（R14）、`PENDING_APPROVAL+PENDING_APPROVAL` 不动、`PENDING_APPROVAL+NONE`（两步间崩溃残留）走兜底 WARN 不动、`FAILED+PUBLISHING` 只告警、`SUCCESS+status=2+PUBLISHING` 对账修复且**必须发 `DocumentEvent(UPDATED)`**、对账重入二次调用不报错不重复发事件（幂等）；**断言补偿查询联表 `rag_document` 取 `publish_status`（缺失行按 NONE 处理）**。
  - `PipelineStatus`：**断言非终态扫描集合 == 全部非终态（含 `PENDING_APPROVAL`）**（锁死 `isTerminal()` 语义，修 W7）。
  - `DocumentPublishService`：非法迁移被拒（§2.4 三条）；`markExpired`；租户不匹配拒绝。
  - `requirePublishable` 新规则：白名单三态放行、三态幂等、`doc_chunk` 为空拒绝。
  - 删除保护：六态各自的可删/拒删。
- **web 单测**
  - `DocPublishApplyResultNode`：`true`→置 `PUBLISHING` 并注册 afterCommit 投递 / `false`→`markRejected` / 读不到 approved→fail-closed 拒绝 / 无事务上下文时的投递兜底。
  - afterCommit 补偿（R10/R13 回归位）：投递被拒时 **保持 `task=APPROVED / publish_status=PUBLISHING / state=PENDING_APPROVAL` 不回滚**，并断言该组合命中 R14 判据（启动补偿可自动重投）。
  - `DocPublishApprovalTrigger`：事件处理 + 租户恢复 + 幂等去重 + finally clear。
  - `DocPublishExpiryListener`：EXPIRED 事件 → `markExpired`。
- **workflow 底座**：既有 21 例保持全绿（不回归）；新增 `reject` 落 reason、`resumeRetry` 复用原 decision、回滚条件覆盖 REJECTED。
- **静态扫描断言**（守 §2.2 所有权）：
  - 前置条件：`Document.publishStatus` 已标 `@TableField(updateStrategy = FieldStrategy.NEVER)`，使 `updateById(entity)` 无法写该列（覆盖扫描盲区）。断言该注解存在且未被删除。
  - 扫描范围（当前实测除下列外，Java 侧无其他 `publish_status` 赋值点，测试用于防未来扩散）：**Java 侧 `set("publish_status"` / `setPublishStatus` 仅允许出现在 `DocumentPublishServiceImpl`**（`publish_status` 作为 DDL 列名出现在 `TenantServiceImpl`、`sql/init.sql`、V5/V6、`k8s/initdb-configmap.yaml` 属正常声明，不在扫描之列）；mapper XML、`@Update`/`@Insert` 注解 SQL、`sql/**` 之外的资源文件不得出现 `publish_status =` 赋值。主防线是 `FieldStrategy.NEVER`，本扫描仅为兜底。
  - 例外机制：如确需新增写入口，必须同时修改本测试并在 §2.2 所有权表登记，不允许在测试内随意加白名单。
  - **已登记例外（v3.2）**：`DocumentPipelineServiceImpl` 的 `vo.setPublishStatus(doc.getPublishStatus())` 是给下行 `DocumentStatusVO` 只读装配，不写库；守卫以语句级白名单放行这一条，并有反向断言证明白名单未削弱实体写库检出（详见 §2.2 例外段）。除此之外仍按上条执行。
- **集成测试**（Testcontainers 真 PG，仿 `WorkflowInfraIntegrationTest` 手动装配）：上传→待审批→approve→异步可见；驳回→不可见；跨租户不可见；删除保护六态；超时 EXPIRED→可补送→再审批；生效失败→retryStep 分流重放。
- **Mockito 基建**：新增测试类同样需 `mockito-extensions/org.mockito.plugins.MockMaker`（subclass mock maker，对齐仓库既有约定）。

---

## 12. 实施阶段建议（细化见 writing-plans）

1. **阶段①**（核心闭环）：配置开关 + `PipelineStatus.PENDING_APPROVAL`（含 Javadoc 修正）+ 模板两段分流（末端 `markPublished`）+ `resumeVectorize` + 异步投递 + 补偿枚举/step 改造（含 R14 悬空 `PUBLISHING` 重投与 R12 终态对账）+ **`Document.publishStatus` 加 `@TableField(updateStrategy = NEVER)`（N2，须与扫描断言同批落地）** + `DocumentChunkReadyEvent` 改名 + 图去 submit 节点 + `DocumentPublishService` 状态迁移断言与 `markExpired`/`markPublishing` + `requirePublishable` 新规则 + **`document_id` 列与部分唯一索引（S3' 前置）** + 四处 DDL（含 `SchemaMigrationConfig` workflow 兜底 runner）。
2. **阶段②**（可读性）：approve 按 decision 落库 + 回滚条件扩展 + `reject` 独立实现落 reason + `resumeRetry` 复用原 decision + task 业务字段 + 历史查询端点（`R<T>` + 鉴权 + 手写分页）。
3. **阶段③**（增强，本期合入）：删除保护六态 + 前端发布状态列 + 超时事件回写 `EXPIRED` + 阈值配置化。
4. **验证**：阶段①后立即补 document/web 增量测试并重跑受影响模块（document / web 既有基线之上），最终跑 workflow 全量确认无回归。

---

## 13. 已关闭的开放问题（用户拍板，v3.0.0）

1. **S2/S3 状态收敛**：`publish_status` 为唯一权威源 + `DocumentPublishService` 单写入口 + 新增 `PUBLISHING`/`EXPIRED` + V6 一次性回填。
2. **W2 生效模型**：`applyResult` 只投递到管道线程池，`approve` 立即返回，`markPublished` 移到后置段末尾。
3. **S5 失败恢复**：`retryStep` 按 step 分流；补偿只自动重放 `VECTORIZING`，`FAILED+PUBLISHING` 只告警留人工；`resume-retry` 复用原 decision。
4. **S1/S4 送审入口**：白名单 `{NONE, REJECTED, EXPIRED}` + `doc_chunk` 有行；去掉 `status==2`；`PUBLISHING/PUBLISHED/PENDING_APPROVAL` 幂等返回；超时回写走事件解耦。
5. **开关作用域**：全局 `application.yml`；运行期切换只影响新上传。
6. **超时语义**：`publish_status` 独立值 `EXPIRED`，禁删、可补送。
7. **警告项范围**：W3（`document_id` 提前 + 唯一索引）、W6（历史端点鉴权/分页/`R<T>`）、W7（`isTerminal` 修正 + 断言）、W8（补偿读 step + 指标）全部合入。
8. **S6 DDL 同步面**：由三处修正为四处（新增 `SchemaMigrationConfig` workflow 表兜底 runner），`k8s/initdb-configmap.yaml` 补 `publish_status`，V6 标注为手动通道。
9. **S1' 事件**：改名复用既有零引用的 `DocumentReadyForApprovalEvent`，不新增同义事件类。
10. **D2 多级审批**：本期单级 manager，扩展点见 §10。
