# CompanyRag 文档发布审批·真实闭环 实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 把「文档发布审批」做成真实端到端闭环——管道只做 解析→切分→落库，审批通过后才向量化（=检索可见）；`rag_document.publish_status` 成为唯一权威发布态，任何失败/超时/崩溃路径都有唯一且可达的恢复入口，不产生死档。

**Architecture:** 三模块经 Spring 事件解耦（依赖方向红线 R1：`common → tenant/document → rag → agent → web → bootstrap`）。document 侧管道按 `publish.approval.enabled` 分「免审全流程」与「前置段 + 后置段」；前置段完成后发 `DocumentChunkReadyEvent`，web 侧监听器恢复租户上下文后启动 `doc-publish-approval` 图并在 `approvalGate` 前挂起。审批通过走**异步生效**：`applyResult` 只置 `PUBLISHING` 并注册 `afterCommit` 投递，`approve` 立即返回；向量化在管道线程池内跑完后置段并 `markPublished`。崩溃/投递被拒由**启动补偿**（`DocumentPipelineCompensation` 按 `state.status × publish_status` 分流）兜底。

**Tech Stack:** Java 17、Spring Boot 3.4.4、MyBatis-Plus 3.5.9（`FieldStrategy.NEVER`）、spring-ai-alibaba graph-core 1.1.2.0、PostgreSQL 16、JUnit 5 + Mockito（subclass mock maker）、Testcontainers（集成测试）。

**Spec 来源：** `docs/superpowers/specs/2026-10-20-document-publish-approval-real-design.md`（v3.2.0，DESIGN_REVIEWED）。本计划所有类名/方法签名/行号已对当前工作区实码逐条核对（见「关键实码事实」）。

---

## 关键实码事实（实施前必读，避免写错调用）

| # | 事实 | 证据 |
|---|---|---|
| F1 | `PipelineStatus` 现 7 值，`isTerminal()` 返回 `SUCCESS\|\|FAILED` 但 **Javadoc 写成「非终态为…」语义反了**，且 `isTerminal()` 全仓零调用、无 `switch`/`valueOf`/`values()` 引用 → 新增值不会破坏现有分支 | `company-rag-document/.../pipeline/PipelineStatus.java:26-29`（Javadoc 在 :26，方法体 :27-29） |
| F2 | `processTask` 的 `flow` 是**方法内局部变量**（`List.of(PARSE,CHUNK,INGEST,VECTORIZE)`），`:95-108` 循环「先 `pushState` 再执行」，`:111` `success`，`:112-115` 捕获 `PipelineNotFoundAfterDelete` 删 state，`:116-119` `fail(FAILED)`，`:121 finally TenantContext.clear()`；**全程无 `@Transactional`、不发事件** | `PipelineStepExecutorTemplate.java:76-123` |
| F3 | `assertFailClosed` 校验 ThreadLocal schema + `current_schema()` 双等于 `task.getExpectedSchema()`，**仅在循环前调用一次** | `PipelineStepExecutorTemplate.java:90, 131-142` |
| F4 | `AsyncDocumentPipelineExecutor.submit` 的 `try/catch(Throwable)` 在 **worker lambda 内部**；队列 100 + **AbortPolicy**，`RejectedExecutionException` 由 `executor.submit` **同步**抛给调用方 | `AsyncDocumentPipelineExecutor.java:39-49`、`DocumentPipelineConfig.java:36-44` |
| F5 | `PipelineTask` 是 `@Data @Builder`，字段：`UUID taskId / Long documentId / Long tenantId / String expectedSchema / String fileRef / String fileName / TenantContextSnapshot tenantSnapshot`；仅 3 处 builder（`DocumentPipelineServiceImpl:84,143`、`DocumentPipelineCompensation:115`） | `PipelineTask.java` |
| F6 | `retryStep` 只允许 `FAILED`，做法是把 state 改回 `PENDING` + 清 errorStep/errorMsg 后 `executor.submit` → **重放全流程** | `DocumentPipelineServiceImpl.java:118-154`（校验在 `:126`） |
| F7 | 补偿器 SQL `WHERE status NOT IN ('SUCCESS','FAILED')`，**不读 step、一律全流程重跑**；`finally` 调的是 `TenantContext.clear()`；线程池 `newFixedThreadPool(min(concurrency,tasks.size()))` + `awaitTermination(10, MINUTES)`；是 `ApplicationRunner` | `DocumentPipelineCompensation.java:39, 93-94, 104-117, 129-147` |
| F8 | `Document.publishStatus` 是**无任何注解**的普通字段，`status` 为 `Integer` | `Document.java:23-24`（`status` 在 :23，`publishStatus` 在 :24） |
| F9 | `DocumentPublishService` 用 4 个 `String` 常量（无 `PUBLISHING`/`EXPIRED`）；`requirePublishable` 要求 `status == 2`；`updatePublishStatus` 走 `UpdateWrapper.set` + `WHERE id AND tenant_id`，`rows==0` 抛 `notFound`，**仅 `markPublished` 发 `DocumentEvent(UPDATED)`** | `DocumentPublishService.java:13-38`、`DocumentPublishServiceImpl.java:25,40-42,66-80` |
| F10 | `DocumentReadyForApprovalEvent` 零生产引用，构造 5 参含 `schema`，**无 `taskId` 字段** | `company-rag-common/.../event/DocumentReadyForApprovalEvent.java` |
| F11 | web 图为 `START→submit→approvalGate→applyResult→END`，`interruptBefore=[approvalGate]`，`nodeRoles` gate=manager；`DocPublishKeys` 只有 `DOCUMENT_ID`（**无 taskId 键**）；`DocPublishNodes` 有 `SUBMIT/GATE/APPLY` 常量 + `requireDocumentId` | `DocPublishWorkflowConfig.java:50-81`、`DocPublishKeys.java:9`、`DocPublishNodes.java:12-16` |
| F12 | `DocPublishApplyResultNode.doApply` 现在**同步** `markPublished`（跑在 approve 的 HTTP 线程 + `@Transactional` 内）；读不到 `approved` 默认 `FALSE`（fail-closed，保留） | `DocPublishApplyResultNode.java:31-43` |
| F13 | `DocPublishApprovalController` 自行校验 tenantId/schema 后 `start`，`publishStatus` 是**硬编码字符串** | `DocPublishApprovalController.java:126-141` |
| F14 | `WorkflowApprovalService`：`createTask(instanceId,nodeId,role,im,tenantId):43`、`approve(taskId,decision):66 @Transactional`、`reject(taskId,reason):85` 仅 `approve(taskId,false)`（**丢弃 reason + 自调用失去事务**）、`resumeRetry:91` 硬编码 `approved=true`（`:100`）、`listPending(role):107`；异常类 `ConflictException`/`ResumeFailedException`/`ForbiddenException`；结果类 `ApproveResult.ok(instanceId)` | `WorkflowApprovalService.java` |
| F15 | `WorkflowApprovalTask` 字段：`id/tenantId/instanceId/nodeId/approverRole/status/payloadJson/decidedAt/createdAt`（**无 `documentId`、无 `decisionReason`**） | `WorkflowApprovalTask.java:15-25` |
| F16 | `WorkflowInstanceService.start:47`（缺租户 ISE）、`resume:100`、`getStatus:146`、`resolveInterruptedNode:135` | `WorkflowInstanceService.java` |
| F17 | `sql/init.sql` 的 `rag_document` 有 `publish_status`（`:96`），但 **`init.sql` 与 `k8s/initdb-configmap.yaml` 都没有 `workflow_instance`/`workflow_approval_task` 建表**；k8s 的 `rag_document`（`:139-152`）**缺 `publish_status`** | 核查命中 0 |
| F18 | `SchemaMigrationConfig`（bootstrap，496 行）有 7 个 `ApplicationRunner` + `isOwnerPrivilegeError(Exception):457` + `forAllTenantSchemas(Consumer<String>):481`；**无 workflow 表兜底 runner**；可照抄的 runner 样板见 `:382-404` | `SchemaMigrationConfig.java` |
| F19 | **不存在文档列表 VO**：`DocumentController:76-84` 直接 `R<List<Document>>`，实体已含 `publishStatus` → 前端改造后端零改动 | `DocumentController.java:76-84` |
| F20 | 前端两处：`documents.html` 表格页（表头 `:28-45`，status 列 `:33-39`）；`templates/index.html` 文档区是侧栏卡片（渲染 `:432-449`，status 文案 `:444-446`） | 同左 |
| F21 | `application.yml`（bootstrap，330 行）**无 `publish:` 段**；`:134-136` 有「必须在基段显式写出」的铁律注释；风格 kebab-case + 中文注释 + `${ENV:默认}` | `company-rag-bootstrap/src/main/resources/application.yml` |
| F22 | `document` 模块已在用 `ApplicationEventPublisher`；`web` pom 已依赖 `document` 与 `workflow` | `DocumentPublishServiceImpl.java:28`、`company-rag-web/pom.xml:21,31-34` |
| F23 | `MockMaker`（subclass mock maker）存在于 agent/mcp-client/rag/tenant/web/workflow 六模块，**`document` 与 `common` 缺失** → 本计划新增 document 测试时必须补 | `*/src/test/resources/mockito-extensions/` |
| F24 | `WorkflowInfraIntegrationTest`（286 行）**无 `@SpringBootTest`**：手动 `PostgreSQLContainer` + Hikari + `MybatisSqlSessionFactoryBean`(带 `TenantSchemaInterceptor`) + `new` service；`ctx()` 同时写 SecurityContext（`:175-181`） | `company-rag-workflow/src/test/.../WorkflowInfraIntegrationTest.java:64-107` |
| F25 | 无 MP 分页插件（先例注释见 `company-rag-rag/.../eval/answer/EvalRegressionReportMapper.java:13`）→ 新分页手写 `LIMIT/OFFSET` + 独立 count | — |

> ⚠️ **工作区已有未提交改动**（`Document.java`、`TenantServiceImpl.java`、`sql/init.sql`、`pom.xml`、`company-rag-web/pom.xml`、`CompanyRagApplication.java`，以及未跟踪的 `DocumentPublishService*`、`web/workflow/`、`DocPublishApprovalController`、`V5__*.sql`、`DocumentReadyForApprovalEvent`）——这些是本期设计的**前置已落地部分**。实施时**不得 revert**，在其之上继续改。

---

## 文件结构（File Structure）

**阶段①（核心闭环，Task 1–12）**

| 文件 | 动作 | 职责 |
|---|---|---|
| `company-rag-common/.../event/DocumentChunkReadyEvent.java` | 改名（原 `DocumentReadyForApprovalEvent`） | 前置段就绪通知，**新增 `UUID taskId` 字段**（后置段定位键） |
| `company-rag-common/.../event/ApprovalExpiredEvent.java` | 新建 | 超时通知（`documentId/tenantId/taskId`），workflow→web 解耦 |
| `…/document/pipeline/PipelineStatus.java` | 修改 | 新增 `PENDING_APPROVAL`（非终态）+ 修正 `isTerminal()` Javadoc |
| `…/document/entity/Document.java` | 修改 | `publishStatus` 加 `@TableField(updateStrategy = FieldStrategy.NEVER)` |
| `…/document/service/DocumentPublishService.java` | 修改 | 六态常量 + `markPublishing`/`markExpired`/`reconcilePublished`/`currentPublishStatus` + `requirePublishable` 新语义 |
| `…/document/service/impl/DocumentPublishServiceImpl.java` | 修改 | CAS 条件更新 + 迁移白名单断言 + 免发事件的对账入口 |
| `…/document/pipeline/PipelineStepExecutorTemplate.java` | 修改 | 按开关两段分流；前置段末端 `state→publish_status→事件`；末端 `markPublished` |
| `…/document/pipeline/DocumentPipelineService(Impl)` | 修改 | 新增 `resumeVectorize`、`submitVectorize`（afterCommit 投递）、`findTaskIdByDocumentId`；`retryStep` 按 step 分流 |
| `…/document/pipeline/AsyncDocumentPipelineExecutor.java` | 修改 | 新增 `submitPostFlow(taskId, tenantId, snapshot)`，**入队不吞 `RejectedExecutionException`**，worker 内 apply 快照 |
| `…/document/pipeline/DocumentPipelineCompensation.java` | 修改 | 枚举驱动 + JOIN `rag_document` 取 `publish_status` + 按 §4.6 表分流（含 R12/R14） |
| `…/bootstrap/SchemaMigrationConfig.java` | 修改 | 新增 `migrateWorkflowTables()`：兜底建 workflow 两表 + 补两列 + 部分唯一索引 |
| `company-rag-tenant/.../TenantServiceImpl.buildWorkflowTableSql` | 修改 | 新租户建表补 `decision_reason`/`document_id` + 部分唯一索引 |
| `sql/init.sql` / `k8s/initdb-configmap.yaml` | 修改 | **新建 workflow 两表**（当前完全没有）；k8s 补 `publish_status` |
| `sql/migrations/V6__document_approval_readability.sql` | 新建 | 手动通道：同结构 + `status=2 AND publish_status='NONE'` 回填 |
| `company-rag-bootstrap/src/main/resources/application.yml` | 修改 | 新增 `publish.approval.enabled` / `publish.approval.timeout-hours` |
| `…/web/workflow/DocPublishSubmitNode.java` | **删除** | 职责上移（校验→入口；`markPendingApproval`→前置段） |
| `…/web/workflow/DocPublishNodes.java` | 修改 | 移除 `SUBMIT` 常量 |
| `…/web/workflow/DocPublishKeys.java` | 修改 | 新增 `TASK_ID` 键 |
| `…/web/workflow/DocPublishWorkflowConfig.java` | 修改 | 图改 `START→approvalGate→applyResult→END` |
| `…/web/workflow/DocPublishApplyResultNode.java` | 修改 | `true`→`markPublishing` + 注册 afterCommit 投递；`false`→`markRejected` |
| `…/web/workflow/DocPublishApprovalTrigger.java` | 新建 | 监听 `DocumentChunkReadyEvent` → 恢复租户 → 校验去重 → `start` |
| `…/web/workflow/DocPublishSubmitGuard.java` | 新建 | 送审入口公共校验（Controller 与监听器共用，§4.7） |
| `…/web/controller/DocPublishApprovalController.java` | 修改 | 走 Guard，返回真实 `publishStatus` |

**阶段②（可读性，Task 13–15）**

| 文件 | 动作 | 职责 |
|---|---|---|
| `…/workflow/domain/model/WorkflowApprovalTask.java` | 修改 | 加 `documentId`、`decisionReason` |
| `…/workflow/service/WorkflowApprovalService.java` | 修改 | `approve` 按 decision 落态 + `decided_at`；回滚条件扩至 `IN (APPROVED,REJECTED)`；`reject` 独立实现落 reason；`resumeRetry` 复用原 decision；`createTask` 带 `documentId` + 结构化 payload |
| `…/workflow/domain/repository/WorkflowApprovalTaskMapper.java` | 修改 | 新增 `selectHistoryPage`、`countHistory`（手写分页）。**`countInFlightByDocumentId` 不在此处，已提前到阶段① Task 11 Step 0**（Task 11 的幂等去重依赖它） |
| `…/workflow/controller/WorkflowApprovalController.java` | 修改 | 新增 `GET /api/approvals/history` 返回 `R<T>` + 鉴权收紧 |

**阶段③（增强，Task 16–19）**

| 文件 | 动作 | 职责 |
|---|---|---|
| `…/document/service/impl/DocumentParseServiceImpl.java` | 修改 | `deleteDocument` 前置 `publish_status` 六态拦截 |
| `…/workflow/job/WorkflowReconcileJob.java` | 修改 | 置 EXPIRED 后发 `ApprovalExpiredEvent`（需注入 `ApplicationEventPublisher`）；阈值改配置项。**包名是 `workflow/job`** |
| `…/web/workflow/DocPublishExpiryListener.java` | 新建 | 监听超时事件 → `markExpired` |
| `documents.html` / `templates/index.html` | 修改 | 发布状态列（六态 + 未知值兜底） |
| `.gientech/harness/api-contracts.md` | 修改 | 回写审批端点章节（当前完全没有） |

---

## 依赖注入总表（照此逐类补齐，否则按编号顺序实现必然卡编译）

> 计划正文给的多数是「方法体」，本表补齐每个方法体**隐含要求但原文未声明**的字段/接口方法。均为本次实码核验结论。

| # | 类（当前字段） | 需新增 | 出自 Task | 备注 |
|---|---|---|---|---|
| 1 | `PipelineStepExecutorTemplate`（`stateMapper`/`recover`/`jdbcTemplate` + 4 Step，`:30-36`） | `DocumentPublishService publishService`、`ApplicationEventPublisher eventPublisher`（均 final）；`boolean approvalEnabled`（`@Value`，**非 final**） | Task 5 | 前置段末端 `markPendingApproval` + 发事件、免审末端 `markPublished` |
| 2 | `AsyncDocumentPipelineExecutor`（`executor`/`processor`） | `ObjectProvider<DocumentPipelineService> pipelineServiceProvider`；**保留 `processor`** | Task 6 | 破 `Service ↔ Executor` 构造环；后置段真实调用是 `getObject().resumeVectorize(...)`，接口上**没有** `run(...)` |
| 3 | `DocumentPipelineServiceImpl`（`documentMapper`/`stateMapper`/`executor`，`:32-34`） | `DocumentPipelineProcessor processor`、`DocumentPublishService publishService` | Task 6 / 7 | 前者供 `processPostFlow`，后者供 `retryStep` 分流 |
| 4 | `DocumentPipelineProcessor`（接口，仅 `processTask`） | **接口新增** `PipelineStatus processPostFlow(PipelineTask task)` | Task 6 | 唯一实现是 `PipelineStepExecutorTemplate`；不加则 `processor.processPostFlow` 找不到符号 |
| 5 | `DocumentPipelineCompensation`（`jdbcTemplate`/`documentMapper`/`processor`） | `DocumentPublishService publishService`、`DocumentPipelineService pipelineService` | Task 8 | 补偿类是 `ApplicationRunner`，启动时单例已就绪，无构造环 |
| 6 | `DocumentPublishServiceImpl`（`documentMapper`/`eventPublisher`，`:27-28`） | `DocumentChunkMapper documentChunkMapper`（实体是 `DocumentChunk`，**不是** `DocChunk`；表 `doc_chunk`） | Task 4 | chunk 就绪判据，与 `ChunkStep:56-57` 同源 |
| 7 | `DocPublishApplyResultNode`（`publishService`，`:23`） | `DocumentPipelineService pipelineService` | Task 10 | `submitVectorize` 投递 |
| 8 | `DocPublishApprovalController`（`instanceService`，`:31`） | `DocumentPipelineService pipelineService`、`DocPublishSubmitGuard submitGuard` | Task 11 | `findTaskIdByDocumentId` + 走 Guard |
| 9 | `WorkflowApprovalTaskMapper` | `countInFlightByDocumentId` | **Task 11 Step 0**（不是 Task 14） | Task 11 早于 Task 14，去重依赖它 |
| 10 | `DocumentParseServiceImpl`（`vectorStore`/`splitters`/`documentMapper`/`chunkMapper`/`jdbcTemplate`/`eventPublisher`，`:48-53`） | `DocumentPublishService publishService` | Task 15 | 只读 `currentPublishStatus` |
| 11 | `WorkflowReconcileJob`（`tenantService`/`taskMapper`/`instanceMapper`，`:31-34`） | `ApplicationEventPublisher eventPublisher` | Task 16 | 包是 `workflow/job` |
| 12 | `WorkflowApprovalService`（`mapper` + `@Lazy` setter 注入 `instanceService`，`:22/31`） | 无新增字段 | Task 13 | 已有 `@Lazy` setter 破环，测试用 `setInstanceService(...)` 手动装配 |

**跨 Task 顺序补充**：Task 11 依赖 `document_id` 列（Task 9）**且**依赖 `countInFlightByDocumentId`（已上移至 Task 11 Step 0）；Task 13 的 `createTask` 新参依赖 Task 9 的列，但**新 6 参方法本身不依赖 DB**，可与 Task 9 并行开发、同批上线。

---

## Task 1: common 层事件（改名复用 + 新增超时事件）

**Files:**
- Rename: `company-rag-common/src/main/java/com/company/rag/common/event/DocumentReadyForApprovalEvent.java` → `DocumentChunkReadyEvent.java`
- Create: `company-rag-common/src/main/java/com/company/rag/common/event/ApprovalExpiredEvent.java`

- [x] **Step 1: 确认改名零风险**（先跑，命中数必须为 0，否则说明已有引用，需一并改）

```bash
cd /d/tmp/CompanyRag && grep -rn "DocumentReadyForApprovalEvent" --include=*.java . | grep -v "event/DocumentReadyForApprovalEvent.java"
```
Expected: 无输出（exit code 1 属正常无命中）。

- [x] **Step 2: 用 git mv 改名并加 `taskId` 字段**

```java
package com.company.rag.common.event;

import lombok.Getter;

import java.util.UUID;

/**
 * 文档前置段（解析→切分→落库）就绪事件。
 *
 * <p>仅表达「chunk 已就绪、可以进入发布流程」，是否真的送审由消费方按
 * {@code publish.approval.enabled} 与发布态白名单决定，故本事件不含任何审批语义。</p>
 *
 * <p>依赖方向红线（R1）：document 不能直接调 workflow，故经 common 层事件解耦，由 web 侧监听。</p>
 */
@Getter
public class DocumentChunkReadyEvent extends org.springframework.context.ApplicationEvent {

    /** 管道任务 ID：后置段（审批通过后的向量化）以此为唯一入口键 */
    private final UUID taskId;
    private final Long documentId;
    private final Long tenantId;
    private final String fileName;
    /** 租户 schema，供消费方恢复 TenantContextSnapshot */
    private final String schema;

    public DocumentChunkReadyEvent(Object source, UUID taskId, Long documentId,
                                   Long tenantId, String fileName, String schema) {
        super(source);
        this.taskId = taskId;
        this.documentId = documentId;
        this.tenantId = tenantId;
        this.fileName = fileName;
        this.schema = schema;
    }
}
```

> 若原类不是 `extends ApplicationEvent` 而是普通 POJO，**保持原风格**（照抄原类的父类与注解写法），只加 `taskId` 字段与构造参数，不要顺手改继承结构——Task 5 的 `publishEvent` 与 Task 11 的 `@EventListener` 对两者都兼容。

- [x] **Step 3: 新建超时事件**

```java
package com.company.rag.common.event;

import lombok.Getter;

/**
 * 审批任务超时（EXPIRED）事件。
 *
 * <p>workflow 模块不得依赖 document（R1），故超时回写文档发布态经本事件解耦，由 web 侧监听。</p>
 */
@Getter
public class ApprovalExpiredEvent extends org.springframework.context.ApplicationEvent {

    private final Long documentId;
    private final Long tenantId;
    /** 超时的审批任务 ID（workflow_approval_task.id），仅用于日志追溯 */
    private final Long approvalTaskId;
    /** 租户 schema：监听器据此恢复上下文，不依赖发布线程的 ThreadLocal */
    private final String schema;

    public ApprovalExpiredEvent(Object source, Long documentId, Long tenantId,
                                Long approvalTaskId, String schema) {
        super(source);
        this.documentId = documentId;
        this.tenantId = tenantId;
        this.approvalTaskId = approvalTaskId;
        this.schema = schema;
    }
}
```
> `schema` 必须一开始就带上：定时线程虽然在 `finally TenantContext.clear()` 之前发布事件，但**跨模块依赖调用方线程的 ThreadLocal 不可靠**，显式携带才能让 web 侧监听器与 `DocPublishApprovalTrigger` 用同一套 `TenantContextSnapshot.of(...).apply()` 纪律。

- [x] **Step 4: 编译验证（只编 common，不跑全量）**

```bash
cd /d/tmp/CompanyRag && mvn -q -o -pl company-rag-common compile
```
Expected: BUILD SUCCESS。

---

## Task 2: `PipelineStatus` 新增 `PENDING_APPROVAL` + 修 Javadoc + 锁死扫描集合

**Files:**
- Modify: `company-rag-document/src/main/java/com/company/rag/document/pipeline/PipelineStatus.java`
- Create: `company-rag-document/src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker`
- Test: `company-rag-document/src/test/java/com/company/rag/document/pipeline/PipelineStatusTest.java`

- [x] **Step 1: 写失败测试（锁死「非终态扫描集合 == 全部非终态，含 PENDING_APPROVAL」，修 W7）**

```java
package com.company.rag.document.pipeline;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 锁死补偿扫描集合的推导依据：崩溃恢复必须扫到 PENDING_APPROVAL（由 publish_status 二次判定去留），
 * 且绝不能扫到 SUCCESS/FAILED。isTerminal() 语义一旦写反，扫描集合会静默出错。
 */
class PipelineStatusTest {

    @Test
    void terminalIsExactlySuccessAndFailed() {
        Set<PipelineStatus> terminal = java.util.Arrays.stream(PipelineStatus.values())
                .filter(PipelineStatus::isTerminal)
                .collect(Collectors.toSet());
        assertThat(terminal).containsExactlyInAnyOrder(PipelineStatus.SUCCESS, PipelineStatus.FAILED);
    }

    @Test
    void nonTerminalSetContainsPendingApprovalForCompensationScan() {
        Set<PipelineStatus> nonTerminal = java.util.Arrays.stream(PipelineStatus.values())
                .filter(s -> !s.isTerminal())
                .collect(Collectors.toSet());
        assertThat(nonTerminal).containsExactlyInAnyOrder(
                PipelineStatus.PENDING, PipelineStatus.PARSING, PipelineStatus.CHUNKING,
                PipelineStatus.RAG_INGEST, PipelineStatus.PENDING_APPROVAL, PipelineStatus.VECTORIZING);
    }
}
```

- [x] **Step 2: document 模块补 mock maker（F23：该模块缺失，后续 document 测试全部依赖它）**

```
mock-maker-subclass
```
写入 `company-rag-document/src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker`（内容与其余六模块同名文件一致，先 `cat company-rag-web/src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker` 对齐）。

- [x] **Step 3: 跑测试确认失败**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-document -Dtest=PipelineStatusTest -Dsurefire.failIfNoSpecifiedTests=false test
```
Expected: FAIL（`PENDING_APPROVAL` 不存在 → 编译错误即红灯）。

- [x] **Step 4: 改枚举 + 修正反了的 Javadoc**

```java
/**
 * 文档入库管道分步状态枚举（对应 document_pipeline_state.status）。
 *
 * <p>承载比 rag_document.status(0/1/2/-1) 更细的分段进度，供状态查询与崩溃恢复续跑使用。</p>
 *
 * <p><b>终态仅 SUCCESS / FAILED</b>（见 {@link #isTerminal()}）；其余全部为非终态，
 * 其中 {@link #PENDING_APPROVAL} 表示前置段已完成、等待人工审批且<b>尚未向量化</b>，
 * 属于崩溃恢复的扫描范围（是否重投由其 publish_status 二次判定，见设计 §4.6）。</p>
 */
public enum PipelineStatus {

    /** 已受理，等待执行 */
    PENDING,
    /** 解析中（Tika 文本提取） */
    PARSING,
    /** 切分中（生成 doc_chunk） */
    CHUNKING,
    /** chunk 落库中 */
    RAG_INGEST,
    /** 前置段完成，等待人工审批（尚未向量化，检索不可见） */
    PENDING_APPROVAL,
    /** 向量化中（PGVector 入库） */
    VECTORIZING,
    /** 成功（终态） */
    SUCCESS,
    /** 失败（终态） */
    FAILED;

    /** 是否为终态（SUCCESS/FAILED）。非终态即崩溃恢复需扫描的状态。 */
    public boolean isTerminal() {
        return this == SUCCESS || this == FAILED;
    }
}
```

- [x] **Step 5: 再跑测试确认通过**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-document -Dtest=PipelineStatusTest -Dsurefire.failIfNoSpecifiedTests=false test
```
Expected: `Tests run: 2, Failures: 0`。

---

## Task 3: `publish_status` 权威源加固 —— `FieldStrategy.NEVER` + 六态 + 迁移白名单（N2/D8）

> **必须先于 Task 5**：`ChunkStep:68`、`VectorizeStep:84` 走 `updateById(整实体)`，MP 默认 `NOT_NULL` 会静默覆写权威发布态。加了 `NEVER` 之后，写路径被压缩为 `DocumentPublishServiceImpl` 内唯一的 `UpdateWrapper.set`，静态扫描才守得住一个点。

**Files:**
- Modify: `company-rag-document/src/main/java/com/company/rag/document/entity/Document.java`
- Modify: `company-rag-document/src/main/java/com/company/rag/document/service/DocumentPublishService.java`
- Modify: `company-rag-document/src/main/java/com/company/rag/document/service/impl/DocumentPublishServiceImpl.java`
- Test: `company-rag-document/src/test/java/com/company/rag/document/service/DocumentPublishServiceImplTest.java`（已存在，扩展）
- Test: `company-rag-document/src/test/java/com/company/rag/document/PublishStatusOwnershipTest.java`

- [x] **Step 1: `Document.publishStatus` 封死 `updateById` 写入**

```java
// Document.java —— 权威发布态：updateById 永不写该列，只能经 DocumentPublishService 的 UpdateWrapper 显式写
@TableField(updateStrategy = FieldStrategy.NEVER)
private String publishStatus;
```
需 `import com.baomidou.mybatisplus.annotation.FieldStrategy;`。

- [x] **Step 2: 接口扩到六态 + 新方法**

```java
public interface DocumentPublishService {

    /** 未进入发布流程（默认值） */
    String NONE = "NONE";
    /** 已提交，等待人工审批 */
    String PENDING_APPROVAL = "PENDING_APPROVAL";
    /** 审批通过，后置向量化执行中（检索尚不可见） */
    String PUBLISHING = "PUBLISHING";
    /** 已上架，检索可见 */
    String PUBLISHED = "PUBLISHED";
    /** 审批拒绝 */
    String REJECTED = "REJECTED";
    /** 审批超时（禁删，但可补送审） */
    String EXPIRED = "EXPIRED";

    /**
     * 校验文档可送审（设计 §4.7）：存在 + 属于本租户 + publish_status ∈ {NONE, REJECTED, EXPIRED}
     * + doc_chunk 有行。<b>不再校验 status == 2</b>（延迟向量化后待审文档 status 恒为 1）。
     *
     * @return 文档实体
     * @throws BizException 文档不存在 / 越权 / chunk 未就绪
     */
    Document requirePublishable(Long documentId, Long tenantId);

    /**
     * 送审入口幂等判定（§4.7）：白名单内返回 true（应继续送审）；
     * 已处于 PENDING_APPROVAL/PUBLISHING/PUBLISHED 返回 false（应幂等返回当前状态，不报错）。
     */
    boolean shouldStartApproval(Long documentId, Long tenantId);

    /** 读当前发布态（权威源）；文档不存在或租户不符返回 null。 */
    String currentPublishStatus(Long documentId, Long tenantId);

    /** 置为待审批（合法来源：NONE / REJECTED / EXPIRED → PENDING_APPROVAL，同态幂等放行） */
    void markPendingApproval(Long documentId, Long tenantId);

    /** 置为生效中（唯一来源：applyResult） */
    void markPublishing(Long documentId, Long tenantId);

    /** 置为已发布，并发布 DocumentEvent(UPDATED) 触发检索缓存失效 */
    void markPublished(Long documentId, Long tenantId);

    /** 置为已拒绝 */
    void markRejected(Long documentId, Long tenantId);

    /** 置为已过期（仅 PENDING_APPROVAL → EXPIRED） */
    void markExpired(Long documentId, Long tenantId);

    /**
     * 崩溃对账入口（§4.6 R12）：仅当当前态为 PUBLISHING 时收敛为 PUBLISHED。
     *
     * <p>与 {@link #markPublished} 分离的目的：对账要求<b>幂等</b>（并发下 rows==0 视为成功，不抛 notFound），
     * 但仍必须走本服务以保证发出 {@code DocumentEvent(UPDATED)}（否则检索缓存不失效）。</p>
     *
     * @return true 表示本次真正完成修复；false 表示已被其他线程修好（幂等成功）
     */
    boolean reconcilePublished(Long documentId, Long tenantId);
}
```

- [x] **Step 3: 实现改为「CAS 条件更新 + 白名单断言」**

核心形式（完整实现按此写，白名单必须与 spec §2.4 表逐条一致）：

```java
/**
 * 更新发布态：先按白名单校验「当前态 → 目标态」，再以 CAS 条件更新落库。
 *
 * <p>CAS 的 where 条件带上允许的「来源态集合」，使并发下的重复调用只会有一次真正生效；
 * rows==0 时重读一次：若已是目标态则视为幂等成功（对账/并发场景），否则按不存在或非法迁移处理。</p>
 */
private void transition(Long documentId, Long tenantId, String target, Set<String> allowedFrom) {
    Document doc = documentMapper.selectById(documentId);
    if (doc == null || !tenantId.equals(doc.getTenantId())) {
        throw BizException.notFound("文档不存在或不属于当前租户: " + documentId);
    }
    String from = doc.getPublishStatus() == null ? NONE : doc.getPublishStatus();
    if (target.equals(from)) {
        return; // 已到位，幂等
    }
    if (!allowedFrom.contains(from)) {
        throw new BizException("非法的发布态迁移: " + from + " -> " + target + " | documentId=" + documentId);
    }
    int rows = documentMapper.update(null, new UpdateWrapper<Document>()
            .eq("id", documentId).eq("tenant_id", tenantId)
            .in("publish_status", allowedFrom)          // CAS：防并发下的状态倒流
            .set("publish_status", target));
    if (rows == 0) {
        String now = currentPublishStatus(documentId, tenantId);
        if (target.equals(now)) {
            return; // 并发对手已完成同一迁移，视为成功
        }
        throw new BizException("发布态并发冲突, documentId=" + documentId + " | 当前=" + now);
    }
    log.info("文档发布状态更新 | documentId={} | {} -> {}", documentId, from, target);
    if (PUBLISHED.equals(target)) {
        // 仅发布成功改变检索可见性 → 触发检索侧缓存失效
        eventPublisher.publishEvent(new DocumentEvent(this, tenantId, documentId, DocumentEventType.UPDATED));
    }
}
```

各方法的 `allowedFrom`（**照抄 spec §2.4 表，不要自行放宽**）：

| 方法 | target | allowedFrom |
|---|---|---|
| `markPendingApproval` | `PENDING_APPROVAL` | `{NONE, REJECTED, EXPIRED}` |
| `markPublishing` | `PUBLISHING` | `{PENDING_APPROVAL}` |
| `markPublished` | `PUBLISHED` | `{PUBLISHING, NONE}` |
| `markRejected` | `REJECTED` | `{PENDING_APPROVAL, PUBLISHING}` |
| `markExpired` | `EXPIRED` | `{PENDING_APPROVAL}` |

`reconcilePublished` 单独实现（幂等语义，不抛 notFound）：

```java
@Override
public boolean reconcilePublished(Long documentId, Long tenantId) {
    int rows = documentMapper.update(null, new UpdateWrapper<Document>()
            .eq("id", documentId).eq("tenant_id", tenantId)
            .eq("publish_status", PUBLISHING)
            .set("publish_status", PUBLISHED));
    if (rows == 0) {
        return false; // 已被其他线程修好，幂等成功
    }
    log.warn("发布态对账修复：向量已写但发布态悬空 → PUBLISHED | documentId={}", documentId);
    eventPublisher.publishEvent(new DocumentEvent(this, tenantId, documentId, DocumentEventType.UPDATED));
    return true;
}
```

- [x] **Step 4: 扩展 `DocumentPublishServiceImplTest`**（正常/边界/异常三类，Mockito mock `DocumentMapper` + `ApplicationEventPublisher`；`update` 返回值用 `when(...).thenReturn(1)` 驱动）

必须覆盖：
- 正常：`NONE→PENDING_APPROVAL`、`PUBLISHING→PUBLISHED`（断言发出 `DocumentEvent` UPDATED）、`NONE→PUBLISHED`（免审末端）、`PENDING_APPROVAL→EXPIRED`、`reconcilePublished` 返回 true 且发事件。
- 边界：同态重入（`PENDING_APPROVAL→PENDING_APPROVAL`）不抛错且不发多余事件；`reconcilePublished` 在 `rows==0` 时返回 false **且不抛异常、不发事件**；CAS `rows==0` 但重读已是目标态 → 幂等成功。
- 异常：三条禁止迁移各一例（`PUBLISHED→PENDING_APPROVAL`、`EXPIRED→PUBLISHING`、`PUBLISHING→PENDING_APPROVAL`）抛 `BizException`；`tenantId` 不符抛 `notFound`；`markExpired` 从 `NONE` 抛错。

- [x] **Step 5: 新增所有权静态扫描测试**（守 §2.2，防未来扩散）

```java
package com.company.rag.document;

/**
 * 守 §2.2 字段所有权：publish_status 只能由 DocumentPublishService 写。
 *
 * <p>主防线是 Document.publishStatus 上的 @TableField(updateStrategy = NEVER)——
 * 它让 updateById(整实体) 无法写该列（ChunkStep/VectorizeStep 正是这种写法，纯文本扫描拦不住）。
 * 本测试是兜底：扫描 Java 源码里的赋值点，并断言注解未被删除。</p>
 */
class PublishStatusOwnershipTest { ... }
```
实现要点：
1. 用 `Files.walk(Paths.get(".."))` 过滤 `.java`，断言 `set("publish_status"` 与 `setPublishStatus(` 只出现在 `DocumentPublishServiceImpl.java`；
2. 反射断言 `Document.class.getDeclaredField("publishStatus").getAnnotation(TableField.class).updateStrategy() == FieldStrategy.NEVER`；
3. 例外机制：如确需新增写入口，必须同时改本测试并在 spec §2.2 所有权表登记——测试注释里写明这条纪律。

- [x] **Step 6: 窄验证**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-document -Dtest='DocumentPublishServiceImplTest,PublishStatusOwnershipTest,PipelineStatusTest' -Dsurefire.failIfNoSpecifiedTests=false test
```
Expected: 全绿。

---

## Task 4: `requirePublishable` 新规则（修 S1，D11）

**Files:**
- Modify: `company-rag-document/.../service/impl/DocumentPublishServiceImpl.java`
- Test: 同 Task 3 测试类

- [x] **Step 1: 删除 `status == 2` 校验，改为白名单 + chunk 就绪**

```java
@Override
public Document requirePublishable(Long documentId, Long tenantId) {
    Document doc = documentMapper.selectById(documentId);
    if (doc == null) {
        throw BizException.notFound("文档不存在: " + documentId);
    }
    // 归属校验：search_path 万一失效时兜底，防越权操作他租户文档
    if (!tenantId.equals(doc.getTenantId())) {
        throw BizException.forbidden("文档不属于当前租户: " + documentId);
    }
    // 送审白名单（D11）。延迟向量化后待审文档 status 恒为 1，故此处不得再校验 status == 2，
    // 否则补送审 100% 抛异常（设计 §4.7 / 评审 S1）。
    String status = doc.getPublishStatus() == null ? NONE : doc.getPublishStatus();
    if (!SUBMITTABLE.contains(status)) {
        throw new BizException("文档当前发布态不可送审: publish_status=" + status);
    }
    // chunk 就绪判据与 IngestStep 一致：无 chunk 说明前置段未跑完，审批通过后无可向量化的内容
    Long chunks = documentChunkMapper.selectCount(new LambdaQueryWrapper<DocumentChunk>()
            .eq(DocumentChunk::getDocumentId, documentId));
    if (chunks == null || chunks == 0) {
        throw new BizException("文档尚未完成切分，不能提交发布审批: " + documentId);
    }
    return doc;
}

@Override
public boolean shouldStartApproval(Long documentId, Long tenantId) {
    String status = currentPublishStatus(documentId, tenantId);
    return status == null || SUBMITTABLE.contains(status);
}
```
`SUBMITTABLE = Set.of(NONE, REJECTED, EXPIRED)`；注入 `com.company.rag.document.mapper.DocumentChunkMapper` + 实体 `com.company.rag.document.entity.DocumentChunk`（已核实：`ChunkStep.java:36,56-57` 正是这一对，判据 `eq(DocumentChunk::getDocumentId, ...)` 直接照抄）。

- [x] **Step 2: 补测试** —— 白名单三态放行、`PENDING_APPROVAL/PUBLISHING/PUBLISHED` 三态拒绝（`requirePublishable` 语义是「拒绝」，幂等语义由 `shouldStartApproval` 承担，见 Task 11/12）、chunk 为空拒绝、租户不符拒绝。

- [x] **Step 3: 窄验证**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-document -Dtest=DocumentPublishServiceImplTest -Dsurefire.failIfNoSpecifiedTests=false test
```

---

## Task 5: 配置开关 + 管道模板两段分流（G1/G3，修 S3）

**Files:**
- Modify: `company-rag-bootstrap/src/main/resources/application.yml`
- Modify: `company-rag-document/.../pipeline/PipelineStepExecutorTemplate.java`
- Test: `company-rag-document/src/test/java/com/company/rag/document/pipeline/PipelineStepExecutorTemplateTest.java`

- [x] **Step 1: 加配置（F21：基段必须显式写出）**

```yaml
# ---------- 文档发布审批（全局作用域，D1-a）----------
publish:
  approval:
    # true=强制审批：管道只做解析→切分→落库，向量化延后到审批通过后（检索才可见）
    # false=免审：维持全自动上架，管道末端直接置为已发布
    # 运行期切换只影响新上传，在途任务按提交时的路径跑完（D1-b）
    enabled: ${PUBLISH_APPROVAL_ENABLED:false}
    # 审批超时阈值（小时），超时后审批单与文档发布态一并置 EXPIRED（D6）
    timeout-hours: ${PUBLISH_APPROVAL_TIMEOUT_HOURS:24}
```

- [x] **Step 2: 写失败测试**（mock `DocumentPipelineStateMapper`/`DocumentPipelineRecover`/`JdbcTemplate`/四 Step/`DocumentPublishService`/`ApplicationEventPublisher`，`@InjectMocks` 模板；用 `ArgumentCaptor`/`InOrder` 断言顺序）

**先补依赖注入（否则后面所有引用都编译不过）**：`PipelineStepExecutorTemplate` 当前字段只有 `stateMapper/recover/jdbcTemplate` + 四 Step（`PipelineStepExecutorTemplate.java:30-36`），两段分流与后置段收尾需要新增：

```java
/** 发布态唯一写入口：前置段末端 markPendingApproval / 免审末端 markPublished */
private final DocumentPublishService publishService;
/** 前置段就绪事件发布（仅开关开启时发） */
private final ApplicationEventPublisher eventPublisher;

/** 全局审批开关，见 Step 1 配置 */
@Value("${publish.approval.enabled:false}")
private boolean approvalEnabled;
```
> 该类用 `@RequiredArgsConstructor`（`PipelineStepExecutorTemplate.java:27` 附近），加 `final` 字段即自动进构造器；`approvalEnabled` **不能是 final**，用 `@Value` 字段注入。
- 开关 `false`：四步全跑 → `success` → **`markPublished(documentId, tenantId)` 被调用**（修 S3）。
- 开关 `true`：只跑 PARSE/CHUNK/INGEST，**`vectorizeStep.execute` 零调用**；用 `InOrder` 断言 `pushState(PENDING_APPROVAL,"INGEST")` → `markPendingApproval` → `publishEvent(DocumentChunkReadyEvent)`；断言**未**调用 `success`、**未**调用 `markPublished`。
- 开关 `true` 且前置段抛异常：走 `fail(FAILED)`，不发事件、不 `markPendingApproval`。

> 构造被测 `PipelineTask` 时 `tenantSnapshot` 必须是真 `TenantContextSnapshot.of(tenantId, "tenant_x")`，并让 `jdbcTemplate.queryForObject("SELECT current_schema()", String.class)` 返回同一 schema，否则 `assertFailClosed` 直接抛。

- [x] **Step 3: 改模板**

新增依赖（构造器参数追加，注意 Spring 按类型注入，`ChunkStep` 等具体类型已在用）：

```java
private final DocumentPublishService publishService;
private final ApplicationEventPublisher eventPublisher;

/** 全局审批开关（D1-a）：true=前置段后挂起等审批；false=全自动上架 */
@Value("${publish.approval.enabled:false}")
private boolean approvalEnabled;
```

`processTask` 主体改造（保留原有 snapshot.apply / assertFailClosed / ensureState / 循环 / catch / finally 骨架，只把单一 `flow` 拆成两段）：

```java
// 前置段：解析→切分→落库（审批模式到此为止；免审模式继续向量化）
List<Step> preFlow = List.of(
        new Step(parseStep, PipelineStatus.PARSING),
        new Step(chunkStep, PipelineStatus.CHUNKING),
        new Step(ingestStep, PipelineStatus.RAG_INGEST)
);

String lastStep = null;
try {
    if (snapshot == null) {
        throw new IllegalStateException("任务缺少租户上下文快照");
    }
    snapshot.apply();
    assertFailClosed(task);
    ensureState(task);

    lastStep = runSteps(task, preFlow, lastStep);

    if (approvalEnabled) {
        // 审批模式：先落执行进度、再写权威发布态、最后发通知（顺序不可反，见设计 §4.2）
        pushState(task, taskId, PipelineStatus.PENDING_APPROVAL, ingestStep.name());
        publishService.markPendingApproval(task.getDocumentId(), task.getTenantId());
        eventPublisher.publishEvent(new DocumentChunkReadyEvent(this, taskId,
                task.getDocumentId(), task.getTenantId(), task.getFileName(), task.getExpectedSchema()));
        log.info("前置段完成，等待发布审批 | taskId={} | documentId={}", taskId, task.getDocumentId());
        return; // 不置 SUCCESS/FAILED：由 resumeVectorize 完成后收尾
    }

    // 免审模式：继续向量化并直接上架
    lastStep = runSteps(task, List.of(new Step(vectorizeStep, PipelineStatus.VECTORIZING)), lastStep);
    success(task, taskId);
    // 默认模式也必须写权威发布态，否则删除保护与前端发布列据 NONE 会误判（修 S3）
    publishService.markPublished(task.getDocumentId(), task.getTenantId());
} catch (PipelineNotFoundAfterDelete e) {
    ...原样...
} catch (Exception e) {
    ...原样...
} finally {
    TenantContext.clear();
}
```

把原 `:95-108` 的循环体抽成私有方法（**行为必须与原实现逐行等价**，含 PARSE 不重试、其余走 `recover.executeWithRetry(name, vectorize, ...)`）：

```java
private String runSteps(PipelineTask task, List<Step> steps, String lastStep) {
    UUID taskId = task.getTaskId();
    for (Step flowStep : steps) {
        lastStep = flowStep.step.name();
        pushState(task, taskId, flowStep.status, lastStep);
        boolean vectorize = flowStep.step == vectorizeStep;
        if (flowStep.step == parseStep) {
            flowStep.step.execute(task);
        } else {
            recover.executeWithRetry(flowStep.step.name(), vectorize,
                    () -> { flowStep.step.execute(task); return null; });
        }
    }
    return lastStep;
}
```

- [x] **Step 4: 窄验证**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-document -Dtest=PipelineStepExecutorTemplateTest -Dsurefire.failIfNoSpecifiedTests=false test
```

- [x] **Step 5: 确认 `success()` 的 step 字段不被后置段写坏**：`success()` 现在把 `step` 写成 `vectorizeStep.name()`（`:177`）。后置段复用它是对的（后置段最后一步就是 VECTORIZE），无需改，但 Task 6 的测试要断言这一点。

---

## Task 6: `resumeVectorize` + `submitPostFlow`（后置段与异步生效，D9，修 W2/P3/P4）

**Files:**
- Modify: `…/document/pipeline/DocumentPipelineService.java`（接口）
- Modify: `…/document/pipeline/DocumentPipelineServiceImpl.java`
- Modify: `…/document/pipeline/AsyncDocumentPipelineExecutor.java`
- Modify: `…/document/pipeline/PipelineStepExecutorTemplate.java`
- Test: `…/pipeline/ResumeVectorizeTest.java`

- [x] **Step 1: 接口新增三个方法**

```java
/**
 * 后置段入口：审批通过后执行向量化并收尾为已发布。
 *
 * @param tenantId 显式租户收敛（异步线程无请求上下文）
 * @throws IllegalStateException state 不存在、租户不符或 status ∉ {PENDING_APPROVAL, VECTORIZING}
 */
PipelineStatus resumeVectorize(UUID taskId, Long tenantId);

/**
 * 投递后置段：注册到当前事务的 afterCommit，提交后才真正入队管道线程池。
 * 无事务上下文时直接投递（兜底，便于测试与非事务调用方）。
 *
 * @throws java.util.concurrent.RejectedExecutionException afterCommit 阶段线程池队列满时向上抛（不得吞，见 §4.5）
 */
void submitVectorize(UUID taskId, Long tenantId);

/** 按 documentId 找最新管道任务 ID（送审入口需要 taskId 才能续跑后置段）；无记录返回 null。 */
UUID findTaskIdByDocumentId(Long documentId, Long tenantId);
```

- [x] **Step 2: `AsyncDocumentPipelineExecutor.submitPostFlow`（两条硬约束：不吞拒绝、worker 内 apply 快照）**

```java
/**
 * 提交「后置段」（审批通过后的向量化）异步执行。
 *
 * <p>与 {@link #submit} 的两点关键差异：</p>
 * <ol>
 *   <li><b>入队调用不得 catch 吞 {@code RejectedExecutionException}</b>：队列满必须让调用方（afterCommit）
 *       感知，否则 R10 补偿永不触发。注意 {@link #submit} 的 try/catch(Throwable) 在 worker lambda 内部，
 *       本方法的入队调用在其外围，不得再加 catch。</li>
 *   <li>worker 线程内必须先 {@code snapshot.apply()} 再执行：resumeVectorize 走 assertFailClosed
 *       （ThreadLocal schema 与 current_schema() 双校验），管道线程池没有缺省租户上下文，不 apply 必抛。</li>
 * </ol>
 */
public void submitPostFlow(UUID taskId, Long tenantId, TenantContextSnapshot snapshot) {
    executor.submit(() -> {
        try {
            snapshot.apply();
            postFlowRunner.run(taskId, tenantId);
        } catch (Throwable t) {
            // 后置段失败已由模板落 FAILED + publish_status 停在 PUBLISHING 作为可观测标记，此处只记日志
            log.error("后置向量化执行失败 | taskId={} | tenantId={} | error={}", taskId, tenantId, t.getMessage(), t);
        } finally {
            TenantContext.clear();
        }
    });
}
```
`postFlowRunner` 用**字段注入的 `ObjectProvider<DocumentPipelineService>`** 或 `@Lazy` setter 注入，避免 `Service → Executor → Service` 构造环；`DocumentPipelineServiceImpl` 已构造器注入 `executor`，故此处**必须**用 `@Lazy`/`ObjectProvider` 破环（实施时若报 circular reference，就是这个原因）。

executor 改造后完整字段与构造（**必须保留 `processor` 供 `submit` 用**，只是新增一个 provider 字段，不得替换掉）：

```java
private final ThreadPoolTaskExecutor executor;
private final DocumentPipelineProcessor processor;
/** 后置段执行入口。用 ObjectProvider 延迟取，破 Service ↔ Executor 构造环 */
private final ObjectProvider<DocumentPipelineService> pipelineServiceProvider;

public AsyncDocumentPipelineExecutor(
        @Qualifier("documentPipelineExecutor") ThreadPoolTaskExecutor executor,
        DocumentPipelineProcessor processor,
        ObjectProvider<DocumentPipelineService> pipelineServiceProvider) {
    this.executor = executor;
    this.processor = processor;
    this.pipelineServiceProvider = pipelineServiceProvider;
}
```
`submitPostFlow` 内 `postFlowRunner.run(taskId, tenantId)` 那行的真实调用是：

```java
pipelineServiceProvider.getObject().resumeVectorize(taskId, tenantId);
```
（`DocumentPipelineService` 接口上没有 `run(...)` 方法，后置段入口就叫 `resumeVectorize`，见 Step 1。）

**同 Task 必须一起补的注入（否则 Step 4 编译不过）**：`DocumentPipelineServiceImpl` 当前字段只有 `documentMapper/stateMapper/executor`（`DocumentPipelineServiceImpl.java:32-34`），新增三处：

```java
private final DocumentMapper documentMapper;
private final DocumentPipelineStateMapper stateMapper;
private final AsyncDocumentPipelineExecutor executor;
/** 后置段执行（processPostFlow）。注入接口而非模板类，与 executor 保持同一来源 */
private final DocumentPipelineProcessor processor;
/** 发布态唯一写入口（Task 7 的 retryStep 分流也要用） */
private final DocumentPublishService publishService;
```
Step 4 的 `return template.processPostFlow(task);` 相应写成 `return processor.processPostFlow(task);`。

**接口必须扩方法（否则 `processor.processPostFlow` 找不到符号）**：`DocumentPipelineProcessor` 当前只有 `processTask`，需加：

```java
/**
 * 执行后置段（审批通过后的向量化）并收尾。
 * 与 processTask 的区别：不重跑前置段，失败置 FAILED 后异常上抛。
 */
PipelineStatus processPostFlow(PipelineTask task);
```
（`PipelineStepExecutorTemplate` 是该接口唯一实现，Step 5 即为其实现体。）

- [x] **Step 3: `submitVectorize` —— afterCommit 投递（§4.5 的核心）**

```java
@Override
public void submitVectorize(UUID taskId, Long tenantId) {
    // 快照必须在调用线程捕获（此时租户上下文有效），worker 线程内再 apply
    TenantContextSnapshot snapshot = TenantContextSnapshot.captureNow();
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
        executor.submitPostFlow(taskId, tenantId, snapshot);   // 无事务：直接投递
        return;
    }
    // 必须在 approve 事务提交后投递：事务内投递会让 pipeline 线程读到未提交的发布态，
    // 重则 pipeline 先提交 PUBLISHED、approve 随后提交 PUBLISHING，把状态永久覆盖回「生效中」（§4.5 R13）
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void afterCommit() {
            executor.submitPostFlow(taskId, tenantId, snapshot);   // 拒绝异常原样上抛 → R10 不回滚，交启动补偿 R14
        }
    });
}
```

- [x] **Step 4: `resumeVectorize`（准入只看 state，§4.3）**

```java
@Override
public PipelineStatus resumeVectorize(UUID taskId, Long tenantId) {
    DocumentPipelineState state = stateMapper.selectOne(
            new LambdaQueryWrapper<DocumentPipelineState>()
                    .eq(DocumentPipelineState::getTaskId, taskId)
                    .eq(DocumentPipelineState::getTenantId, tenantId));
    if (state == null) {
        throw new IllegalStateException("管道任务不存在或不属于当前租户: " + taskId);
    }
    // 准入判据只有 state.status：投递发生在 approve 事务内，pipeline 线程可能先于事务提交开跑，
    // 此时 markPublishing 尚不可见，校验 publish_status 会必然误失败（§4.3 R13）
    if (!PipelineStatus.PENDING_APPROVAL.name().equals(state.getStatus())
            && !PipelineStatus.VECTORIZING.name().equals(state.getStatus())) {
        throw new IllegalStateException("仅待审批/向量化中的任务可续跑后置段，当前状态=" + state.getStatus());
    }
    Document doc = documentMapper.selectById(state.getDocumentId());
    if (doc == null) {
        throw new IllegalStateException("文档不存在，无法续跑后置段: " + state.getDocumentId());
    }
    String schema = TenantContext.getSchema();
    PipelineTask task = PipelineTask.builder()
            .taskId(taskId)
            .documentId(state.getDocumentId())
            .tenantId(tenantId)
            .expectedSchema(schema)
            .fileRef(doc.getFilePath())
            .fileName(doc.getFileName())
            .tenantSnapshot(TenantContextSnapshot.captureNow())
            .build();
    return template.processPostFlow(task);   // Task 5 的模板新增，见 Step 5
}

@Override
public UUID findTaskIdByDocumentId(Long documentId, Long tenantId) {
    List<DocumentPipelineState> list = stateMapper.selectList(
            new LambdaQueryWrapper<DocumentPipelineState>()
                    .eq(DocumentPipelineState::getDocumentId, documentId)
                    .eq(DocumentPipelineState::getTenantId, tenantId)
                    .orderByDesc(DocumentPipelineState::getCreateTime));
    return list.isEmpty() ? null : list.get(0).getTaskId();
}
```

- [x] **Step 5: 模板新增 `processPostFlow`（复用 F3 的 assertFailClosed，不做二次 schema 校验；异常上抛）**

```java
/**
 * 执行后置段（审批通过后的向量化）并收尾。
 *
 * <p>与 {@link #processTask} 的差异：不重跑前置段；成功后置 SUCCESS 并 markPublished；
 * <b>失败时置 FAILED 后向上抛</b>（调用方是异步线程，异常落管道线程日志 + 指标；
 * publish_status 停在 PUBLISHING 即「生效失败」的可观测标记，人工走 retryStep 恢复）。</p>
 */
public PipelineStatus processPostFlow(PipelineTask task) {
    UUID taskId = task.getTaskId();
    String lastStep = null;
    try {
        TenantContextSnapshot snapshot = task.getTenantSnapshot();
        if (snapshot == null) {
            throw new IllegalStateException("任务缺少租户上下文快照");
        }
        snapshot.apply();
        assertFailClosed(task);
        ensureState(task);
        lastStep = runSteps(task, List.of(new Step(vectorizeStep, PipelineStatus.VECTORIZING)), lastStep);
        success(task, taskId);
        publishService.markPublished(task.getDocumentId(), task.getTenantId());
        return PipelineStatus.SUCCESS;
    } catch (PipelineNotFoundAfterDelete e) {
        log.warn("文档已删除，清理管道状态（后置段） | taskId={} | reason={}", taskId, e.getMessage());
        stateMapper.deleteById(taskId);
        return null;
    } catch (Exception e) {
        log.error("后置段失败 | taskId={} | documentId={} | error={}",
                taskId, task.getDocumentId(), e.getMessage(), e);
        fail(task, taskId, lastStep, e);
        throw e instanceof RuntimeException re ? re : new IllegalStateException(e);
    } finally {
        TenantContext.clear();
    }
}
```
> `processPostFlow` 内 `finally TenantContext.clear()` 与 `submitPostFlow` 的 finally 重复但无害（`clear()` 幂等）；保留两处是为了让 `processPostFlow` 被同步调用（测试/补偿）时同样安全。

- [x] **Step 6: 测试**（`ResumeVectorizeTest`）
- 正常：`PENDING_APPROVAL` → 跑 VECTORIZE → `SUCCESS` → `markPublished` 被调；state 最终 `step=VECTORIZING`（`success()` 写死）。
- 边界：`VECTORIZING` 也可续跑（补偿重投路径）；已是 `SUCCESS` 抛 `IllegalStateException`；`FAILED` 抛（必须走 `retryStep`）。
- 异常：VECTORIZE 抛错 → state 落 `FAILED`（`error_step=VECTORIZE`）**且异常上抛**、`markPublished` 零调用。
- `submitVectorize`：事务同步激活时**只注册不投递**（`TransactionSynchronizationManager.isSynchronizationActive()` 手工置真 + `initSynchronization()`），手动触发 `afterCommit()` 后才调 `submitPostFlow`；无事务时立即投递。

- [x] **Step 7: 窄验证**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-document -Dtest='ResumeVectorizeTest,PipelineStepExecutorTemplateTest' -Dsurefire.failIfNoSpecifiedTests=false test
```

---

## Task 7: `retryStep` 按 step 分流（D10，修 S5）

**Files:**
- Modify: `…/document/pipeline/DocumentPipelineServiceImpl.java:118-154`
- Test: 扩展 `ResumeVectorizeTest` 或新建 `RetryStepRoutingTest.java`

- [x] **Step 1: 在 `retryStep` 的 FAILED 校验之后插入分流**

```java
// 生效阶段失败（审批通过 → 向量化失败）：只重放后置段，绝不能重放前置段。
// 重放前置段会再发一次 DocumentChunkReadyEvent，给已审批通过的文档重复建审批单，并把发布态倒流（§8.3 R9）。
if ("VECTORIZE".equals(state.getErrorStep())
        && DocumentPublishService.PUBLISHING.equals(publishService.currentPublishStatus(
                state.getDocumentId(), tenantId))) {
    log.info("生效失败补跑：仅重放后置段 | taskId={} | documentId={}", taskId, state.getDocumentId());
    // state 仍为 FAILED，resumeVectorize 的准入不含 FAILED → 先清错误信息并回到 VECTORIZING 语义由后置段自身推进
    state.setErrorStep(null);
    state.setErrorMsg(null);
    state.setStatus(PipelineStatus.VECTORIZING.name());
    state.setUpdateTime(LocalDateTime.now());
    stateMapper.updateById(state);
    submitVectorize(taskId, tenantId);
    return;
}

// 全流程重放前必须断言发布态：防止给已审批/已上架的文档重放前置段
String publishStatus = publishService.currentPublishStatus(state.getDocumentId(), tenantId);
if (!DocumentPublishService.NONE.equals(publishStatus)
        && !DocumentPublishService.REJECTED.equals(publishStatus)) {
    throw new IllegalStateException("当前发布态不允许全流程重放，请走后置段补跑: publish_status=" + publishStatus);
}
```
放在原 `:126` 的 FAILED 校验之后、原「重建任务」之前。**保留**原 `state → PENDING` + `executor.submit(task)` 全流程重放分支作为 else 路径。

- [x] **Step 2: 测试**
- `error_step=VECTORIZE` + `PUBLISHING` → 调 `submitVectorize`，**不**调 `executor.submit(全流程)`。
- `error_step=PARSE` + `NONE` → 走原全流程重放。
- `error_step=CHUNK` + `PUBLISHED` → 抛 `IllegalStateException`（拒绝倒流）。
- `error_step=VECTORIZE` + `NONE`（免审模式向量化失败）→ 走全流程重放（免审模式发布态是 NONE，符合白名单）。

- [x] **Step 3: 窄验证**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-document -Dtest=RetryStepRoutingTest -Dsurefire.failIfNoSpecifiedTests=false test
```

---

## Task 8: 补偿扫描改造（枚举驱动 + step 分流 + R12/R14，S2'/D10）

**Files:**
- Modify: `…/document/pipeline/DocumentPipelineCompensation.java`
- Test: `…/pipeline/DocumentPipelineCompensationTest.java`

- [x] **Step 1: 扫描 SQL 改为联表取 `publish_status`（§4.6 约束 3）**

`collectNonTerminalTasks`（`:91-124`）当前只取 `task_id/document_id/tenant_id/file_path`。改为：

```java
// 联表 rag_document 取 publish_status：§4.6 的所有分流分支都依赖它，不联表则分流无法实现。
// 非终态集合由枚举驱动拼出，避免 SQL 字符串与 PipelineStatus 漂移（S2'）。
String nonTerminal = Arrays.stream(PipelineStatus.values())
        .filter(s -> !s.isTerminal())
        .map(s -> "'" + s.name() + "'")
        .collect(Collectors.joining(","));
String sql = "SELECT s.task_id, s.document_id, s.tenant_id, s.status, s.step, "
        + "       d.file_path, d.publish_status, d.status AS doc_status "
        + "FROM " + schema + ".document_pipeline_state s "
        + "LEFT JOIN " + schema + ".rag_document d ON d.id = s.document_id "
        + "WHERE s.status IN (" + nonTerminal + ") "
        + "UNION ALL "
        + "SELECT s.task_id, s.document_id, s.tenant_id, s.status, s.step, "
        + "       d.file_path, d.publish_status, d.status AS doc_status "
        + "FROM " + schema + ".document_pipeline_state s "
        + "JOIN " + schema + ".rag_document d ON d.id = s.document_id "
        + "WHERE s.status = 'SUCCESS' AND d.status = 2 AND d.publish_status = 'PUBLISHING' "
        + "UNION ALL "
        + "SELECT s.task_id, s.document_id, s.tenant_id, s.status, s.step, "
        + "       d.file_path, d.publish_status, d.status AS doc_status "
        + "FROM " + schema + ".document_pipeline_state s "
        + "JOIN " + schema + ".rag_document d ON d.id = s.document_id "
        + "WHERE s.status = 'FAILED' AND d.publish_status = 'PUBLISHING'";
```
> 用 `UNION ALL` 显式带出两类终态对账行（R12 的 `SUCCESS+status=2+PUBLISHING`、以及 `FAILED+PUBLISHING` 的告警行），因为终态不在非终态集合内（§4.6「扫描分两类」）。schema 名沿用既有 `tenant\_%` + 正则白名单校验（`:73-85`）后再拼接，**不得**拼接未经校验的输入。

- [x] **Step 2: 分流处置（严格照 spec §4.6 表，一行不多一行不少）**

| state.status | publish_status | 动作 |
|---|---|---|
| `PENDING/PARSING/CHUNKING/RAG_INGEST` | 任意 | 重放**前置段**（沿用原 `executor`/`processor.processTask` 路径） |
| `PENDING_APPROVAL` | `PENDING_APPROVAL` | 不动，`log.warn` + 指标 `approval_state_without_ticket`（R1 可发现性） |
| `PENDING_APPROVAL` | `PUBLISHING` | **重投后置段**（R14）：补偿线程**直连** `pipelineService.resumeVectorize`，刻意不走 `submitVectorize`/管道队列（见下方 `runPostFlow` 注释）。**前置条件：该文档已无 PENDING 审批单**（R6 护栏，否则属决策未提交，一律不重投） |
| `PENDING_APPROVAL` | 其他（含 `NONE`） | 不动，`log.warn` + 指标（两步间崩溃残留，可经送审/删除自救） |
| `VECTORIZING` | 任意 | **自动重放后置段**（`VectorizeStep` 有 `ON CONFLICT DO NOTHING`，重放安全） |
| `FAILED` | `PUBLISHING` | **不自动重放**，只 `log.warn` + 指标 `approval_publishing_failed` |
| `SUCCESS` | `PUBLISHING`（且 `doc.status=2`） | `publishService.reconcilePublished(documentId, tenantId)`（R12，**必须走本方法**，内部会发 `DocumentEvent(UPDATED)`）+ `log.warn` |

**先补依赖注入（否则编译不过）**：补偿类当前字段只有 `jdbcTemplate, documentMapper, processor`，需新增两个：

```java
private final JdbcTemplate jdbcTemplate;
private final DocumentMapper documentMapper;
private final DocumentPipelineProcessor processor;
/** R12 对账入口（内部发 DocumentEvent(UPDATED) 做缓存失效） */
private final DocumentPublishService publishService;
/** R14 后置段重投入口。补偿类是 ApplicationRunner，启动时全部单例已就绪，无构造环风险 */
private final DocumentPipelineService pipelineService;
```

**行载体**（`collectNonTerminalTasks` 现在返回 `List<PipelineTask>`，分流需要 `status/step/publish_status`，必须换载体）：

```java
/** 补偿扫描行：state 与 rag_document 联表结果，dispatch 的唯一输入。 */
private record CompensationRow(UUID taskId, Long documentId, Long tenantId, String schema,
                               String status, String step, String filePath, String publishStatus) {
}
```
`collectNonTerminalTasks(schema)` 改为 `List<CompensationRow>`（SQL 见 Step 1），`filePath` 直接由联表带出，**可删掉原来逐行 `snapshot.apply() + documentMapper.selectById` 的 N+1 查询**。

**分流实现**（每个 row 一个 `Runnable`，交给既有固定线程池 + `awaitTermination(10, MINUTES)` 不变）：

```java
private void dispatch(CompensationRow row) {
    PipelineStatus status = PipelineStatus.valueOf(row.status());
    String publishStatus = row.publishStatus() == null ? DocumentPublishService.NONE : row.publishStatus();
    if (status == PipelineStatus.SUCCESS) {
        // R12 对账：向量已写、发布态悬空。reconcilePublished 幂等（并发下 false 即已被他人修好）
        boolean fixed = publishService.reconcilePublished(row.documentId(), row.tenantId());
        log.warn("启动对账：SUCCESS 但发布态悬空 PUBLISHING | documentId={} | 本次修复={}",
                row.documentId(), fixed);
        return;
    }
    if (status == PipelineStatus.FAILED) {
        log.warn("生效阶段真失败，留人工 retryStep | taskId={} | documentId={} | errorStep={}",
                row.taskId(), row.documentId(), row.step());
        return;
    }
    if (status == PipelineStatus.PENDING_APPROVAL) {
        if (DocumentPublishService.PUBLISHING.equals(publishStatus)) {
            log.warn("R14 悬空 PUBLISHING：决策已提交但后置段未跑，自动重投 | taskId={} | documentId={}",
                    row.taskId(), row.documentId());
            runPostFlow(row);
        } else if (!DocumentPublishService.PENDING_APPROVAL.equals(publishStatus)) {
            log.warn("待审批态但发布态为 {}（可能发事件前崩溃），不自动改状态，请人工送审或删除 | taskId={}",
                    publishStatus, row.taskId());
        } else {
            log.warn("等待人工审批，跳过 | taskId={} | documentId={}", row.taskId(), row.documentId());
        }
        return;
    }
    if (status == PipelineStatus.VECTORIZING) {
        runPostFlow(row);   // 进程崩溃遗留，VectorizeStep 有 ON CONFLICT DO NOTHING，重放安全
        return;
    }
    runPreFlow(row);        // 前置段未完成，沿用既有全流程重跑
}

/**
 * 后置段重投：直连 pipelineService.resumeVectorize，<b>刻意绕过 submitVectorize/线程池队列</b>。
 *
 * <p>原因：R14 要修的正是「投递被队列拒绝导致永不重投」。补偿已在自己的固定线程池里，
 * 再入管道队列等于把同一个失败点（队列满 → RejectedExecutionException）搬回来一次。</p>
 *
 * <p>必须先 apply 快照：resumeVectorize 内会取 {@code TenantContext.getSchema()} 组 expectedSchema
 * 并走 assertFailClosed 双校验，补偿线程不 apply 必抛。</p>
 */
private void runPostFlow(CompensationRow row) {
    TenantContextSnapshot snapshot = TenantContextSnapshot.of(row.tenantId(), row.schema());
    try {
        snapshot.apply();
        pipelineService.resumeVectorize(row.taskId(), row.tenantId());
    } catch (Exception e) {
        // 单个文档失败不得中断整轮补偿；发布态停在 PUBLISHING 即人工可发现的标记
        log.error("补偿重投后置段失败 | taskId={} | documentId={} | error={}",
                row.taskId(), row.documentId(), e.getMessage(), e);
    } finally {
        TenantContext.clear();
    }
}

/** 前置段重放：沿用既有 processor.processTask 路径（它自己会 apply 快照并 clear）。 */
private void runPreFlow(CompensationRow row) {
    PipelineTask task = PipelineTask.builder()
            .taskId(row.taskId())
            .documentId(row.documentId())
            .tenantId(row.tenantId())
            .expectedSchema(row.schema())
            .fileRef(row.filePath())
            .tenantSnapshot(TenantContextSnapshot.of(row.tenantId(), row.schema()))
            .build();
    processor.processTask(task);
}
```
> `executeWithConcurrency` 的入参类型随之从 `List<PipelineTask>` 改为 `List<CompensationRow>`，池内改为 `dispatch(row)`。

- [x] **Step 3: 约束落地（§4.6 三条）**
1. 保持 `ApplicationRunner`（`:39`），**不得改 `@Scheduled`**；在类 Javadoc 写明原因：`PUBLISHING + PENDING_APPROVAL` 是正常运行时的合法瞬态，周期扫描会假阳性；将来若改周期必须加 `state.update_time < now() - N 分钟` 护栏。
2. 所有写操作走条件更新（`reconcilePublished` 内部 `WHERE publish_status='PUBLISHING'`），容忍并发。
3. `LEFT JOIN` 缺 `rag_document` 行时按 `NONE` 走兜底分支（上面 `dispatch` 的 null→NONE 已覆盖）。

- [x] **Step 4: 测试**（`DocumentPipelineCompensationTest`，mock `JdbcTemplate` 返回构造的 `ResultSet`/行对象 + mock `DocumentPublishService`/`DocumentPipelineService`）
覆盖 §4.6 表全部 7 行 + 「联表取到 `publish_status`」断言（`ArgumentCaptor<String>` 断言 SQL 含 `rag_document` 与 `publish_status`）+ `reconcilePublished` 返回 false 时不报错 + `PipelineStatus` 新增枚举值不会漏进/错进扫描集合。

- [x] **Step 5: 窄验证**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-document -Dtest=DocumentPipelineCompensationTest -Dsurefire.failIfNoSpecifiedTests=false test
```

---

## Task 9: DDL 四处同步 + 启动兜底 runner + V6（S5'/S6/S3'）

> **风险点（数据库/权限）**：`SchemaMigrationConfig` 的启动 runner 在 production 以非属主 `company_rag_app` 执行 DDL 会 `must be owner` 失败。必须沿用 `isOwnerPrivilegeError` 降级为 warn、**不中断启动**；同时**生产环境仍需 DBA 用 superuser 执行 V6 才真正落地**——这条依赖必须写进 `deploy-log.md` 部署清单，否则启动日志只有 warn、上线后审批报「缺表」。

**Files:**
- Modify: `company-rag-tenant/.../TenantServiceImpl.java`（`buildWorkflowTableSql:335-367`）
- Modify: `company-rag-bootstrap/.../SchemaMigrationConfig.java`
- Modify: `sql/init.sql`
- Modify: `k8s/initdb-configmap.yaml`
- Create: `sql/migrations/V6__document_approval_readability.sql`
- Modify: `deploy-log.md`

- [x] **Step 1: 新租户建表补两列 + 部分唯一索引**

在 `buildWorkflowTableSql` 的 `workflow_approval_task` 定义内追加：

```sql
decision_reason VARCHAR(512) NULL,
document_id     BIGINT NULL
```
并在该表 DDL 之后追加（索引名不带 schema 前缀，PostgreSQL 索引名 schema 内唯一即可）：

```sql
CREATE UNIQUE INDEX IF NOT EXISTS idx_wf_task_pending_doc
    ON {schema}.workflow_approval_task (document_id)
    WHERE status = 'PENDING' AND document_id IS NOT NULL;
```
> 该部分唯一索引是**并发去重的唯一可靠防线**（全仓无 `RLock`，「查后插」必然有竞态，W3/S3'）。

- [x] **Step 2: `SchemaMigrationConfig` 新增 runner（存量租户，实际生效路径）**

```java
/**
 * 存量租户补齐 workflow 两张表 + 审批可读性两列 + 并发去重索引。
 *
 * <p>workflow 两表此前只在新建租户时创建（TenantServiceImpl.buildWorkflowTableSql 仅在
 * createTenantSchema 调用），V4/V5 均未建，存量租户点审批会直接 relation does not exist。
 * 本 runner 是存量环境的实际生效路径（Flyway 已 exclude，V6 只是 DBA 手动通道）。</p>
 */
@Bean
public ApplicationRunner migrateWorkflowTables() {
    return args -> {
        log.info("开始执行 workflow 表迁移...");
        int[] processed = {0};
        forAllTenantSchemas(schemaName -> {
            try {
                jdbcTemplate.execute(workflowInstanceDdl(schemaName));
                jdbcTemplate.execute(workflowApprovalTaskDdl(schemaName));
                // ADD COLUMN IF NOT EXISTS：幂等，可重复启动
                jdbcTemplate.execute("ALTER TABLE " + schemaName + ".workflow_approval_task "
                        + "ADD COLUMN IF NOT EXISTS decision_reason VARCHAR(512) NULL");
                jdbcTemplate.execute("ALTER TABLE " + schemaName + ".workflow_approval_task "
                        + "ADD COLUMN IF NOT EXISTS document_id BIGINT NULL");
                jdbcTemplate.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_wf_task_pending_doc ON "
                        + schemaName + ".workflow_approval_task (document_id) "
                        + "WHERE status = 'PENDING' AND document_id IS NOT NULL");
                processed[0]++;
            } catch (Exception e) {
                if (isOwnerPrivilegeError(e)) {
                    log.warn("Schema [{}] 的 workflow 表迁移跳过（无表属主 DDL 权限，需 DBA 以 superuser 执行 V6）：{}",
                            schemaName, e.getMessage());
                } else {
                    log.error("Schema [{}] 的 workflow 表迁移失败：{}", schemaName, e.getMessage());
                }
            }
        });
        log.info("workflow 表迁移完成：处理 {} 个 schema", processed[0]);
    };
}
```
**DDL 文本必须与 `buildWorkflowTableSql` 的列定义逐字段一致**——直接从 `TenantServiceImpl:342-367` 抄列清单并加 `IF NOT EXISTS`，不要凭记忆写（列名/类型不一致会让存量租户与新租户结构漂移，正是 R4 风险）。建议把列定义抽成共享常量类（如 `WorkflowDdl`）供两处复用；若抽公共类会引入 tenant→workflow 依赖，则改为**在两处写同一份 SQL 并在注释里互相指认**。

- [x] **Step 3: `sql/init.sql` 与 `k8s/initdb-configmap.yaml` 新建 workflow 两表**（F17：两处当前**完全没有**，不是加列）+ k8s 的 `rag_document` 补 `publish_status VARCHAR(32) NOT NULL DEFAULT 'NONE'`（对齐 `init.sql:96` 的写法）。

- [x] **Step 4: 新建 `sql/migrations/V6__document_approval_readability.sql`**

照抄 `V5__document_publish_approval.sql:17-31` 的 `DO $$ ... FOR schema_record IN SELECT schema_name FROM information_schema.schemata WHERE schema_name LIKE 'tenant_%' LOOP ... EXECUTE format(...) END LOOP; $$` 结构，内容：workflow 两表兜底 `CREATE TABLE IF NOT EXISTS`、两列 `ADD COLUMN IF NOT EXISTS`、部分唯一索引，末尾加一次性回填与手动验证查询：

```sql
-- 免审模式历史数据：已向量化但发布态停留在 NONE → 收敛为 PUBLISHED（D8 一次性回填）
EXECUTE format(
  'UPDATE %I.rag_document SET publish_status = %L WHERE status = 2 AND publish_status = %L',
  schema_record.schema_name, 'PUBLISHED', 'NONE');
```
脚本头部注释必须写明：**本脚本不自动执行**（Flyway 已 exclude），自动路径是 `SchemaMigrationConfig.migrateWorkflowTables`，本文件供生产 superuser 手动执行。

- [x] **Step 5: 验证 SQL 语法（不连库的静态检查 + 可选真库）**

```bash
cd /d/tmp/CompanyRag && grep -n "publish_status\|workflow_approval_task" sql/init.sql k8s/initdb-configmap.yaml | head -20
```
Expected: `init.sql` 与 k8s 均能命中 `workflow_approval_task`（改造前命中 0）。

- [x] **Step 6: `deploy-log.md` 追加部署依赖**：生产需 superuser 执行 V6；`PUBLISH_APPROVAL_ENABLED` 默认 false（免审，行为与上线前一致）。

---

## Task 10: web 图改造 —— 去 submit 节点 + `applyResult` 只投递（S2/D9/修 W2）

**Files:**
- Delete: `…/web/workflow/DocPublishSubmitNode.java`
- Modify: `…/web/workflow/DocPublishNodes.java`、`DocPublishKeys.java`、`DocPublishWorkflowConfig.java`、`DocPublishApplyResultNode.java`
- Test: `…/web/workflow/DocPublishApplyResultNodeTest.java`

- [x] **Step 1: `DocPublishKeys` 加 taskId 键**

```java
/** 管道任务 ID（UUID 字符串），由送审入口传入；审批通过后置段据此续跑向量化 */
public static final String TASK_ID = "pipelineTaskId";
```

- [x] **Step 2: 删节点 + 清常量 + 改图**

删除 `DocPublishSubmitNode.java`；`DocPublishNodes` 移除 `SUBMIT`；`DocPublishWorkflowConfig` 移除 `submitNode` 字段与 `nodes()` 中的引用，边改为：

```java
@Override
public List<WorkflowGraphRegistry.Edge> edges() {
    // 入口校验已上移到送审入口（§4.7），图内不再有 submit 节点；入口边必须显式 START→gate，否则 compile 报 missing Entry Point
    return List.of(
            new WorkflowGraphRegistry.Edge(StateGraph.START, DocPublishNodes.GATE),
            new WorkflowGraphRegistry.Edge(DocPublishNodes.GATE, DocPublishNodes.APPLY),
            new WorkflowGraphRegistry.Edge(DocPublishNodes.APPLY, StateGraph.END));
}
```
`interruptBeforeNodes()` / `nodeRoles()` 不变。

- [x] **Step 3: `DocPublishApplyResultNode` 改为「只决策分派 + 投递，不做耗时工作」**

**先补依赖注入（否则编译不过）**：该节点当前字段只有 `DocumentPublishService publishService`（`DocPublishApplyResultNode.java:23`），Step 3 用到 `pipelineService`，必须新增：

```java
private final DocumentPublishService publishService;
/** 审批通过后投递后置向量化（afterCommit 入队） */
private final DocumentPipelineService pipelineService;
```
（web 已依赖 document 模块，`DocPublishApprovalController` 同样如此，不违反 R1。）

```java
@Override
protected Map<String, Object> doApply(OverAllState state, TenantContextSnapshot snapshot) {
    Long documentId = DocPublishNodes.requireDocumentId(state);
    Long tenantId = snapshot.getTenantId();
    boolean approved = state.value(WorkflowKeys.APPROVED, Boolean.class).orElse(Boolean.FALSE);
    if (!approved) {
        // 读不到 approved 也走这里（fail-closed），异常恢复路径不得误发布
        publishService.markRejected(documentId, tenantId);
        return Map.of("publishStatus", DocumentPublishService.REJECTED);
    }
    UUID taskId = requireTaskId(state);
    // 先置 PUBLISHING 再投递：保证「投递成功 ⇒ 发布态已标记」。顺序反了会出现「向量在跑但发布态仍是待审」。
    publishService.markPublishing(documentId, tenantId);
    // 本方法运行在 approve 的 @Transactional 内，submitVectorize 内部注册 afterCommit，提交后才真正入队
    pipelineService.submitVectorize(taskId, tenantId);
    log.info("审批通过，已投递后置向量化（异步生效） | documentId={} | taskId={}", documentId, taskId);
    return Map.of("publishStatus", DocumentPublishService.PUBLISHING);
}
```
`requireTaskId` 仿 `DocPublishNodes.requireDocumentId`：缺失/非法 `UUID` → `BizException`（fail-closed，缺 taskId 无法续跑后置段，必须显式失败而非静默不发布）。

- [x] **Step 4: 测试**（`DocPublishApplyResultNodeTest`）
- `approved=true` → `markPublishing` 被调 + `submitVectorize` 被调 + 返回 `PUBLISHING`；**断言 `markPublished` 零调用**（生效已移出本节点）。
- `approved=false` → `markRejected`、返回 `REJECTED`、`submitVectorize` 零调用。
- state 无 `approved` → 走拒绝（fail-closed）。
- state 无 `pipelineTaskId` 且 `approved=true` → 抛 `BizException`。
- **R10 回归位**：`submitVectorize` 抛 `RejectedExecutionException` 时**异常原样上抛**（节点不得吞），以便事务边界与 afterCommit 语义保持「不回滚」。

- [x] **Step 5: 窄验证**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-web -am -DskipTests compile && mvn -o -pl company-rag-web -Dtest=DocPublishApplyResultNodeTest -Dsurefire.failIfNoSpecifiedTests=false test
```

---

## Task 11: 送审入口公共校验 + 自动触发监听器（§4.7，修 S1/S3'）

> **依赖 Task 9 的 `document_id` 列**（S3'：幂等去重依赖它，不能等到阶段②）。Task 9 与 Task 11 必须同一批次上线。

**Files:**
- Create: `company-rag-web/src/main/java/com/company/rag/web/workflow/DocPublishSubmitGuard.java`
- Create: `company-rag-web/src/main/java/com/company/rag/web/workflow/DocPublishApprovalTrigger.java`
- Modify: `company-rag-web/src/main/java/com/company/rag/web/controller/DocPublishApprovalController.java`
- Modify: `company-rag-workflow/src/main/java/com/company/rag/workflow/domain/repository/WorkflowApprovalTaskMapper.java`（**必须在本 Task 加 `countInFlightByDocumentId`**，见 Step 0）
- Test: `company-rag-web/src/test/java/com/company/rag/web/workflow/DocPublishSubmitGuardTest.java`

- [x] **Step 0: Mapper 先加在途单计数（否则 Step 1 编译不过）**

`countInFlightByDocumentId` 全仓当前不存在（已 grep 确认为 0 命中），本 Task 早于 Task 14，必须先落：

```java
/** 在途 PENDING 单计数（§4.7 幂等去重）。表名不带 schema 前缀：search_path 由 TenantSchemaInterceptor 注入。 */
@Select("SELECT COUNT(*) FROM workflow_approval_task "
        + "WHERE document_id = #{documentId} AND status = 'PENDING'")
Long countInFlightByDocumentId(@Param("documentId") Long documentId);
```
> 依赖方向确认：`company-rag-web` 已依赖 `company-rag-workflow`（`DocPublishApprovalController` 现就注入 `WorkflowInstanceService`），故 Controller/Guard 直接用 workflow 的 Mapper 不违反 R1。
> **前置**：本方法依赖 Task 9 的 `document_id` 列，必须在 Task 9 之后实施。

- [x] **Step 1: 抽公共校验（Controller 与监听器共用，§4.7 末句要求两条路径语义完全一致）**

```java
package com.company.rag.web.workflow;

/**
 * 送审入口公共校验（设计 §4.7）：手动补送与前置段自动触发共用同一套规则，避免两条路径语义漂移。
 *
 * <p>去重采用「查在途 PENDING 单 + 数据库部分唯一索引兜底」双层：全仓无分布式锁，
 * 纯「查后插」必然有竞态，最终以 idx_wf_task_pending_doc 为准。</p>
 */
@Component
@RequiredArgsConstructor
public class DocPublishSubmitGuard {

    private final DocumentPublishService publishService;
    private final WorkflowApprovalTaskMapper taskMapper;
    private final WorkflowInstanceService instanceService;

    /**
     * 校验 + 幂等判定 + 启动流程。
     *
     * @return 送审结果（started=true 表示新起了一个实例；false 表示命中幂等，携带当前发布态）
     */
    public SubmitOutcome submit(Long documentId, Long tenantId, UUID pipelineTaskId) {
        // 1) 幂等：已在流程中/已上架 → 直接返回当前态，不报错（避免重复点击 409 噪音与状态倒退）
        if (!publishService.shouldStartApproval(documentId, tenantId)) {
            return SubmitOutcome.idempotent(publishService.currentPublishStatus(documentId, tenantId));
        }
        // 2) 硬校验：存在 + 租户 + 送审白名单 + chunk 就绪（不通过直接抛 BizException）
        publishService.requirePublishable(documentId, tenantId);
        // 3) 在途单去重：同一文档只允许一张 PENDING 单
        Long inFlight = taskMapper.countInFlightByDocumentId(documentId);
        if (inFlight != null && inFlight > 0) {
            publishService.markPendingApproval(documentId, tenantId);
            return SubmitOutcome.idempotent(DocumentPublishService.PENDING_APPROVAL);
        }
        // 4) 先落权威发布态，再起流程：反了会出现「有审批单但发布态仍是 NONE」的窗口
        publishService.markPendingApproval(documentId, tenantId);
        WorkflowResult result = instanceService.start(DocPublishWorkflowConfig.GRAPH_ID,
                Map.of(DocPublishKeys.DOCUMENT_ID, documentId,
                        DocPublishKeys.TASK_ID, pipelineTaskId.toString()));
        return SubmitOutcome.started(result);
    }

    /** 送审结果：区分「新起流程」与「幂等命中」，供两端返回不同提示。 */
    public record SubmitOutcome(boolean started, Long instanceId, Long approvalTaskId, String publishStatus) {
        static SubmitOutcome started(WorkflowResult r) {
            return new SubmitOutcome(true, r.instanceId(), r.taskId(), DocumentPublishService.PENDING_APPROVAL);
        }
        static SubmitOutcome idempotent(String status) {
            return new SubmitOutcome(false, null, null, status);
        }
    }
}
```
> `createTask` 需要的 `document_id`（Task 13）由 `WorkflowInstanceService` 从 initState 的 `DocPublishKeys.DOCUMENT_ID` 取，**不新增第二个键**。但 workflow 不能依赖 web 的 `DocPublishKeys`（依赖方向）→ 用字符串字面量 `"documentId"` 取，并在 `DocPublishKeys.DOCUMENT_ID` 的注释里写明「workflow 侧按同名字面量读取，改名需同步」。先 `grep -n "DOCUMENT_ID" company-rag-web/src/main/java/com/company/rag/web/workflow/DocPublishKeys.java` 确认现值。

- [x] **Step 2: 自动触发监听器**

```java
package com.company.rag.web.workflow;

/**
 * 前置段就绪 → 自动发起发布审批。
 *
 * <p>由 document 侧 DocumentChunkReadyEvent 触发，运行在<b>管道线程</b>上（该线程已由
 * processTask 的 snapshot.apply() 恢复了 TenantContext）。事件是同步发布、异常会回传到发布点，
 * 故本监听器必须自行兜住异常：不能让「送审失败」把已完成的前置段连带标记为失败
 * （前置段已成功，state 停在 PENDING_APPROVAL 即为可观测标记，人工可走 publish-approval 补送）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocPublishApprovalTrigger {

    private final DocPublishSubmitGuard submitGuard;

    /** 全局审批开关：关闭时前置段末端不会发本事件，此处仍判一次做双保险（配置与代码不漂移） */
    @Value("${publish.approval.enabled:false}")
    private boolean approvalEnabled;

    @EventListener
    public void onChunkReady(DocumentChunkReadyEvent event) {
        if (!approvalEnabled) {
            return;
        }
        try {
            DocPublishSubmitGuard.SubmitOutcome outcome =
                    submitGuard.submit(event.getDocumentId(), event.getTenantId(), event.getTaskId());
            log.info("前置段就绪自动送审完成 | documentId={} | started={} | publishStatus={} | instanceId={}",
                    event.getDocumentId(), outcome.started(), outcome.publishStatus(), outcome.instanceId());
        } catch (Exception e) {
            // 不向上抛：前置段已成功，此处失败留人工补送（§9 R1 的兜底路径）
            log.error("自动送审失败，文档停在待审批管道态，可用 POST /api/document/{}/publish-approval 补送 | error={}",
                    event.getDocumentId(), e.getMessage(), e);
        }
    }
}
```

- [x] **Step 3: Controller 改为走 Guard，返回真实发布态（F13：现在硬编码字符串）**

Controller 当前字段只有 `WorkflowInstanceService instanceService`（`DocPublishApprovalController.java:31`），需新增两个：

```java
private final WorkflowInstanceService instanceService;
/** 按 documentId 反查管道任务 ID（后置段续跑键） */
private final DocumentPipelineService pipelineService;
/** 送审公共校验（与自动触发监听器共用） */
private final DocPublishSubmitGuard submitGuard;
```

```java
@PostMapping("/{id}/publish-approval")
@PreAuthorize("hasAnyRole('ADMIN', 'USER')")
@AuditLog(actionType = "SUBMIT_PUBLISH_APPROVAL", targetType = "document", targetId = "#id",
          detail = "'提交发布审批：ID=' + #id")
public R<Map<String, Object>> submitPublishApproval(@PathVariable Long id) {
    Long tenantId = TenantContext.getTenantId();
    String schema = TenantContext.getSchema();
    if (tenantId == null || schema == null || schema.isBlank()) {
        throw BizException.forbidden("缺少租户上下文，无法发起发布审批");
    }
    // 送审入口需要管道任务 ID：审批通过后置段以它为唯一续跑键
    UUID taskId = pipelineService.findTaskIdByDocumentId(id, tenantId);
    if (taskId == null) {
        throw new BizException("文档尚无管道任务记录，无法发起发布审批: " + id);
    }
    DocPublishSubmitGuard.SubmitOutcome outcome = submitGuard.submit(id, tenantId, taskId);
    Map<String, Object> data = new HashMap<>();
    data.put("started", outcome.started());
    data.put("instanceId", outcome.instanceId());
    data.put("approvalTaskId", outcome.approvalTaskId());
    // 权威源读回，不再硬编码字符串（修 F13）
    data.put("publishStatus", outcome.publishStatus());
    return R.ok(data);
}
```

- [x] **Step 4: 测试**（`DocPublishSubmitGuardTest`，mock `DocumentPublishService`/`WorkflowApprovalTaskMapper`/`WorkflowInstanceService`）
- 正常：`shouldStartApproval=true` + `requirePublishable` 通过 + 无在途单 → `markPendingApproval` 调用 + `start` 调用（`ArgumentCaptor<Map>` 断言含 `DOCUMENT_ID` 与 `TASK_ID`）→ `started=true`。
- 幂等：`shouldStartApproval=false` → `start` **零调用**，返回当前态；有在途单 → `start` 零调用但 `markPendingApproval` 调用（把发布态与在途单对齐）。
- 异常：`requirePublishable` 抛 `BizException` → 异常上抛且 `start` 零调用。
- `DocPublishApprovalTriggerTest`：开关关闭直接返回（`submit` 零调用）；`submit` 抛异常**不外泄**（不 rethrow）。

- [x] **Step 5: 窄验证**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-web -am -DskipTests compile && mvn -o -pl company-rag-web -Dtest='DocPublishSubmitGuardTest,DocPublishApprovalTriggerTest' -Dsurefire.failIfNoSpecifiedTests=false test
```

---

## Task 12: 阶段①端到端窄集成测试（Testcontainers）

> 单测能证明「每个分支写对了」，证明不了「state / publish_status / 审批单三者最终一致」——而三者不一致正是本期全部风险的落点。

**Files:**
- Create: `company-rag-document/src/test/java/com/company/rag/document/pipeline/DocumentPublishApprovalPipelineIT.java`

- [x] **Step 1: 沿用 `WorkflowInfraIntegrationTest` 的手动装配范式**（F24：**不用 `@SpringBootTest`**）

```
PostgreSQLContainer  →  HikariDataSource
                     →  MybatisSqlSessionFactoryBean（必须带 TenantSchemaInterceptor，否则 search_path 不路由）
                     →  new DocumentPipelineServiceImpl(...) / new DocumentPublishServiceImpl(...)
ctx(tenantId, schema) 同时写 TenantContext + SecurityContext（照抄该测试 :175-181 的 ctx() 写法）
建表：rag_document / doc_chunk / document_pipeline_state（workflow 两表不在本模块，跨模块断言留给 Task 19 手工）
```

- [x] **Step 2: 三条断言（对 spec §11 的三条禁止迁移逐条给红灯）**

| 场景 | 断言 |
|---|---|
| 前置段跑完（开关开） | `state.status='PENDING_APPROVAL'` 且 `rag_document.publish_status='PENDING_APPROVAL'` 且 `doc_chunk>0` 且 `vector_store` 该文档行数 **= 0**（延迟向量化的本质断言） |
| 审批通过 → 后置段 | `state.status='SUCCESS'`、`publish_status='PUBLISHED'`、`vector_store` 行数 **> 0** |
| 三条禁止迁移 | `PUBLISHED→PENDING_APPROVAL`、`EXPIRED→PUBLISHING`、`PUBLISHING→PENDING_APPROVAL` 各抛 `BizException` 且库中状态**未变** |

- [x] **Step 3: 运行（单类，不跑模块全量）**

```bash
cd /d/tmp/CompanyRag && docker ps >/dev/null && mvn -o -pl company-rag-document -Dtest=DocumentPublishApprovalPipelineIT -Dsurefire.failIfNoSpecifiedTests=false test
```
若本机无 Docker：明确记录「集成测试未执行」，不要用单测结果冒充。

---

## Task 13: 审批决策落库 + `resumeRetry` 正确性修复（阶段②，§5.1–5.3，修 W4）

> ⚠️ **权限级正确性缺陷（两个改动必须同一个 commit）**：`atomicRollbackToPending` 条件从 `='APPROVED'` 扩到 `IN ('APPROVED','REJECTED')` 之后，若不同步修 `resumeRetry`（硬编码 `approved=true`，`WorkflowApprovalService.java:100`），则「拒绝 → resume 失败 → 回滚 PENDING → 点重试」会**把拒绝变成通过**。

**Files:**
- Modify: `company-rag-workflow/src/main/java/com/company/rag/workflow/domain/model/WorkflowApprovalTask.java`
- Modify: `company-rag-workflow/src/main/java/com/company/rag/workflow/service/WorkflowApprovalService.java`
- Modify: `company-rag-workflow/src/main/java/com/company/rag/workflow/service/WorkflowInstanceService.java`
- Modify: `company-rag-workflow/src/main/java/com/company/rag/workflow/controller/WorkflowApprovalController.java`
- Test: `company-rag-workflow/src/test/java/com/company/rag/workflow/service/WorkflowApprovalDecisionTest.java`

- [x] **Step 1: 实体加两字段（列已在 Task 9 建好）**

```java
/** 审批理由（拒绝时必填，供历史审计） */
private String decisionReason;
/** 关联业务文档 ID（发布审批场景由图状态透传；通用流程可空） */
private Long documentId;
```

- [x] **Step 2: 按 decision 落态（§5.1）**

```java
/**
 * 原子条件更新 PENDING → APPROVED/REJECTED（按 decision 落态）。
 *
 * <p>原实现 atomicFlipToApproved 无条件置 APPROVED，导致拒绝也记成 APPROVED、审批记录不可读（§5.1）。
 * 保留 tenantId 收敛条件（遗留①纵深防御）。</p>
 */
int atomicFlipDecision(Long taskId, Long tenantId, boolean decision, String reason) {
    LambdaUpdateWrapper<WorkflowApprovalTask> w = new LambdaUpdateWrapper<WorkflowApprovalTask>()
            .eq(WorkflowApprovalTask::getId, taskId)
            .eq(WorkflowApprovalTask::getTenantId, tenantId)
            .eq(WorkflowApprovalTask::getStatus, "PENDING");
    WorkflowApprovalTask u = new WorkflowApprovalTask();
    u.setStatus(decision ? "APPROVED" : "REJECTED");
    u.setDecidedAt(LocalDateTime.now());
    u.setDecisionReason(reason);
    return mapper.update(u, w);
}
```
`approve(taskId, decision)` 内把 `atomicFlipToApproved(taskId, tenantId)` 换成 `atomicFlipDecision(taskId, tenantId, decision, null)`，`ConflictException` 文案不变；`assertCanApprove`（角色 fail-closed）**保持原样**。

- [x] **Step 3: 回滚条件扩展 + `reject` 独立实现 + `resumeRetry` 显式判决（§5.2）**

```java
/**
 * 补偿回滚 → PENDING。条件必须覆盖 APPROVED 与 REJECTED：
 * 否则「拒绝后 resume 失败」永远回滚不到 PENDING，该单 409 死锁（修 W4）。
 */
int atomicRollbackToPending(Long taskId, Long tenantId) {
    LambdaUpdateWrapper<WorkflowApprovalTask> w = new LambdaUpdateWrapper<WorkflowApprovalTask>()
            .eq(WorkflowApprovalTask::getId, taskId)
            .eq(WorkflowApprovalTask::getTenantId, tenantId)
            .in(WorkflowApprovalTask::getStatus, "APPROVED", "REJECTED");
    WorkflowApprovalTask u = new WorkflowApprovalTask();
    u.setStatus("PENDING");
    return mapper.update(u, w);
}

/**
 * 拒绝：独立实现（原实现自调用 approve，既绕过 @Transactional 代理又丢弃 reason）。
 * 事务边界与 approve 完全一致：翻转 → resume(false) → 失败则回滚 PENDING。
 */
@Transactional
public ApproveResult reject(Long taskId, String reason) {
    Long tenantId = requireTenant();
    WorkflowApprovalTask t = mapper.selectById(taskId);
    assertOwned(t, tenantId);
    assertCanApprove(t);
    if (reason == null || reason.isBlank()) {
        throw new BizException("拒绝必须填写理由");
    }
    if (atomicFlipDecision(taskId, tenantId, false, reason) == 0) {
        throw new ConflictException("task not pending (concurrent or already decided): " + taskId);
    }
    try {
        instanceService.resume(t.getInstanceId(), Map.of("approved", false));
        return ApproveResult.ok(t.getInstanceId());
    } catch (Exception e) {
        atomicRollbackToPending(taskId, tenantId);
        throw new ResumeFailedException("resume failed, task rolled back to PENDING for retry", e);
    }
}

/**
 * resume 失败后的显式重试：判决必须由调用方显式传入，默认拒绝。
 *
 * <p>原实现硬编码 approved=true（:100）。task 回滚后 status 已回到 PENDING、原始判决不可从
 * status 推断，故不能猜；回滚条件含 REJECTED 后若仍固定 true，
 * 「拒绝→失败→回滚→重试」会把拒绝翻成通过（权限级缺陷，§5.2）。</p>
 */
@Transactional
public ApproveResult resumeRetry(Long taskId, boolean decision) {
    Long tenantId = requireTenant();
    WorkflowApprovalTask t = mapper.selectById(taskId);
    assertOwned(t, tenantId);
    assertCanApprove(t);
    if (!"PENDING".equals(t.getStatus())) {
        throw new ConflictException("task not in PENDING, cannot retry: " + taskId);
    }
    try {
        instanceService.resume(t.getInstanceId(), Map.of("approved", decision));
        return ApproveResult.ok(t.getInstanceId());
    } catch (Exception e) {
        throw new ResumeFailedException("resume retry failed", e);
    }
}
```
Controller 同步改造（`WorkflowApprovalController.java:49-52`）：

```java
/**
 * resume 失败重试。decision 默认 false 是 fail-closed：
 * 宁可让审批人多点一次「通过」，也绝不因重试把拒绝翻成通过（§5.2）。
 */
@PostMapping("/{id}/resume-retry")
public WorkflowApprovalService.ApproveResult resumeRetry(@PathVariable Long id,
                                                         @RequestParam(defaultValue = "false") boolean decision) {
    return approvalService.resumeRetry(id, decision);
}
```

- [x] **Step 4: `createTask` 携带 `documentId` + 结构化 payload（§5.3）**

`createTask` 当前签名 5 参、payload 裸存 `im.toString()`（`WorkflowApprovalService.java:43-55`）。调用方**只有** `WorkflowInstanceService` 两处（`:86` start、`:117` resume，已 grep 确认），改法：

```java
// start 内（:86）：initState 已含 documentId（web 侧 DocPublishKeys.DOCUMENT_ID 的字面量同名约定）
Long documentId = asLong(init.get("documentId"));
Long taskId = approvalService.createTask(instanceId, node,
        registry.approverRoleOf(graphId, node), im, tenantId, documentId);
```
`resume` 内（`:117`）传 `asLong(updates.get("documentId"))`，取不到即为 `null` —— 发布审批图只有一个门节点，`resume` 后不再有第二个门，**不会**新建单，故 `null` 是正确语义而非缺陷。

`createTask` 新签名末尾加 `Long documentId`，**保留原 5 参重载委托 `documentId=null`**：

```java
public Long createTask(Long instanceId, String nodeId, String role,
                       InterruptionMetadata im, Long tenantId) {
    return createTask(instanceId, nodeId, role, im, tenantId, null);
}
```
方法体内在 `mapper.insert(t)` 之前加：

```java
t.setDocumentId(documentId);
// payload 只放结构化业务字段：原实现裸存 im.toString()，前端列表无法渲染。
// 如需保留 im 原文用于排障，必须做 JSON 转义后再拼，否则会产出非法 JSON。
t.setPayloadJson(documentId == null ? (im != null ? im.toString() : null)
                                    : "{\"documentId\":" + documentId + "}");
```
`asLong` 为本类私有工具（`Number`/`String` 两路解析，非法值返回 `null`，**不得抛异常**——payload 解析失败不能让整个流程 start 失败）。

> 命名约定风险：workflow 不能依赖 web 的 `DocPublishKeys`（R1 依赖方向），故用字面量 `"documentId"`。实施时在 `DocPublishKeys.DOCUMENT_ID` 上加一行注释「workflow 侧按同名字面量读取，改名需同步」，并先 `grep -n "DOCUMENT_ID =" company-rag-web/src/main/java/com/company/rag/web/workflow/DocPublishKeys.java` 确认现值确实是 `documentId`；若不等，**以 workflow 读取的字面量为准去改 web 常量值**，并在 PR 描述里写明。

- [x] **Step 5: 测试**（`WorkflowApprovalDecisionTest`，mock `WorkflowApprovalTaskMapper` + `WorkflowInstanceService`；或复用 `WorkflowInfraIntegrationTest` 的 Testcontainers 装配）
- 正常：`approve(id, true)` → 落 `APPROVED` + `decided_at` 非空；`reject(id,"内容不合规")` → 落 `REJECTED` + `decision_reason="内容不合规"` + `resume` 收到 `approved=false`（`ArgumentCaptor<Map>`）。
- 边界：`reject` 空 reason → `BizException`；重复 `approve` 已决策单 → `ConflictException`。
- **异常（本期最关键一条）**：`reject` 后 `resume` 抛异常 → 断言 `atomicRollbackToPending` 的 where 条件覆盖 `REJECTED`（回滚生效）→ 再 `resumeRetry(id, false)` 传给 `resume` 的是 `approved=false`，**断言绝不是 true**。

- [x] **Step 6: 窄验证**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-workflow -am -DskipTests compile && mvn -o -pl company-rag-workflow -Dtest=WorkflowApprovalDecisionTest -Dsurefire.failIfNoSpecifiedTests=false test
```

---

## Task 14: 审批历史端点（阶段②，§5.4，修 S4'）

**Files:**
- Modify: `company-rag-workflow/.../domain/repository/WorkflowApprovalTaskMapper.java`
- Modify: `company-rag-workflow/.../service/WorkflowApprovalService.java`
- Modify: `company-rag-workflow/.../controller/WorkflowApprovalController.java`
- Test: `company-rag-workflow/src/test/java/com/company/rag/workflow/service/ApprovalHistoryQueryTest.java`

- [x] **Step 1: Mapper 手写分页（F25：仓库无 `PaginationInnerInterceptor`，用 `selectPage` 会静默返回全量）**

```java
/**
 * 审批历史分页。手写 LIMIT/OFFSET：仓库未启用 MP 分页插件，
 * 用 BaseMapper.selectPage 会拿不到 LIMIT 而全表返回（既有先例见 EvalRegressionReportMapper:13 的同类注释）。
 * 表名不带 schema 前缀：search_path 由 TenantSchemaInterceptor 按当前租户注入。
 */
@Select("<script>SELECT * FROM workflow_approval_task WHERE tenant_id = #{tenantId}"
        + "<if test=\"status != null\"> AND status = #{status}</if>"
        + "<if test=\"documentId != null\"> AND document_id = #{documentId}</if>"
        + " ORDER BY created_at DESC LIMIT #{limit} OFFSET #{offset}</script>")
List<WorkflowApprovalTask> selectHistoryPage(@Param("tenantId") Long tenantId,
                                             @Param("status") String status,
                                             @Param("documentId") Long documentId,
                                             @Param("limit") int limit,
                                             @Param("offset") int offset);

/** 与上面完全同条件的计数（总数与列表条件不一致会导致前端页码错乱） */
@Select("<script>SELECT COUNT(*) FROM workflow_approval_task WHERE tenant_id = #{tenantId}"
        + "<if test=\"status != null\"> AND status = #{status}</if>"
        + "<if test=\"documentId != null\"> AND document_id = #{documentId}</if></script>")
long countHistory(@Param("tenantId") Long tenantId,
                  @Param("status") String status,
                  @Param("documentId") Long documentId);

/** 在途 PENDING 单计数（§4.7 幂等去重）—— **已在 Task 11 Step 0 添加，此处仅确认存在，勿重复定义** */
@Select("SELECT COUNT(*) FROM workflow_approval_task "
        + "WHERE document_id = #{documentId} AND status = 'PENDING'")
Long countInFlightByDocumentId(@Param("documentId") Long documentId);
```

- [x] **Step 2: Service 查询方法（租户收敛 + 分页参数钳制）**

```java
/**
 * 审批历史查询。tenantId 一律取当前租户（不接受入参），防越权读他租户审批记录。
 * size 钳制到 [1,100]、page 下限 1，避免 size=0 或超大 OFFSET 拖库。
 */
public PageResult listHistory(String status, Long documentId, int page, int size) {
    Long tenantId = requireTenant();
    int safeSize = Math.min(Math.max(size, 1), 100);
    int safePage = Math.max(page, 1);
    long total = mapper.countHistory(tenantId, status, documentId);
    List<WorkflowApprovalTask> items = total == 0
            ? List.of()
            : mapper.selectHistoryPage(tenantId, status, documentId, safeSize, (safePage - 1) * safeSize);
    return new PageResult(items, total, safePage, safeSize);
}

/** 分页结果（铁律 R4：统一经 R&lt;T&gt; 返回；不复用 MP 的 IPage，避免引入未启用的分页插件语义） */
public record PageResult(List<WorkflowApprovalTask> items, long total, int page, int size) {}
```

- [x] **Step 3: Controller 新端点（返回 `R<T>` + 鉴权收紧，§5.4 两条硬要求）**

```java
/**
 * 审批历史查询。
 *
 * <p>鉴权比类级更严：类级 hasAnyRole('ADMIN','USER') 会让 USER 看到全租户审批记录与拒绝理由，
 * 属信息越权，故本端点单独收紧（§5.4）。</p>
 */
@GetMapping("/history")
@PreAuthorize("hasRole('ADMIN')")
public R<WorkflowApprovalService.PageResult> history(@RequestParam(required = false) String status,
                                                     @RequestParam(required = false) Long documentId,
                                                     @RequestParam(defaultValue = "1") int page,
                                                     @RequestParam(defaultValue = "20") int size) {
    return R.ok(approvalService.listHistory(status, documentId, page, size));
}
```
> 若确需放行审批人角色（`nodeRoles` 里声明的 `manager`），先 `grep -rn "ROLE_\|hasRole\|SimpleGrantedAuthority" --include=*.java company-rag-tenant company-rag-common company-rag-web | head` 确认审批人角色在 Spring Security authorities 里的**实际写法**再放行；`assertCanApprove` 用的是 `UserContext.getCurrentUserRole()` 字符串比较，与 `@PreAuthorize` 不是同一套，**不要照抄 `hasRole('manager')`**。确认不了就只留 `ADMIN`。

- [x] **Step 4: 测试** —— 分页边界（`size=0`→1、`size=9999`→100、`page=0`→1）、`total=0` 时不发列表查询、status/documentId 可选条件组合、缺租户抛 `IllegalStateException`。

- [x] **Step 5: 窄验证**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-workflow -Dtest=ApprovalHistoryQueryTest -Dsurefire.failIfNoSpecifiedTests=false test
```

---

## Task 15: 删除保护（阶段③，§6.1，D5）

**Files:**
- Modify: `company-rag-document/.../service/impl/DocumentParseServiceImpl.java:164`
- Test: `company-rag-document/src/test/java/com/company/rag/document/DocumentDeleteGuardTest.java`

- [x] **Step 0: 补依赖注入（否则编译不过）**

`DocumentParseServiceImpl` 当前字段只有 `vectorStore/splitters/documentMapper/chunkMapper/jdbcTemplate/eventPublisher`（`:48-53`），需新增：

```java
/** 发布态唯一读源（只读 currentPublishStatus，删除保护不写发布态） */
private final DocumentPublishService publishService;
```
> 该类是 `@RequiredArgsConstructor`，加 `final` 即进构造器。注意 `DocumentPublishServiceImpl` 不依赖 `DocumentParseService`，**不会成环**；但 `ChunkStep` 依赖 `DocumentParseService`，实施后若报环，说明有人把 publishService 反向注入了 step，需回退检查。

- [x] **Step 1: 删除前拦截（只读权威源，不掺 `status`）**

```java
public void deleteDocument(Long id, Long tenantId) {
    // 删除保护（§6.1）：只读 publish_status 权威源，不掺 ETL 的 status。
    // PUBLISHING 必须禁删——否则向量化跑到一半被删，VectorizeStep 抛 PipelineNotFoundAfterDelete，
    // 模板删掉 state 后留下半套向量数据（事前拦截与既有事后兜底互补）。
    String publishStatus = publishService.currentPublishStatus(id, tenantId);
    if (DocumentPublishService.PENDING_APPROVAL.equals(publishStatus)
            || DocumentPublishService.PUBLISHING.equals(publishStatus)
            || DocumentPublishService.PUBLISHED.equals(publishStatus)
            || DocumentPublishService.EXPIRED.equals(publishStatus)) {
        // 409 语义沿用既有写法（BizException 无 conflict 工厂方法，先例见 AnswerEvaluationService:347）
        throw new BizException(409, "文档当前发布态为 " + publishStatus
                + "，不允许删除；请先撤回审批或下架（REJECTED/NONE 可删除）");
    }
    ... 原有三步删除逻辑（向量 → chunk → 文档记录 + DELETED 事件）不动 ...
}
```
> 已核实 `BizException` 只有 `unauthorized/forbidden/notFound` 三个工厂方法（`BizException.java:22-31`），**没有 `conflict`** → 用 `new BizException(409, msg)`。

- [x] **Step 2: 测试** —— 六态各一例（4 拒 2 放），断言拒绝时 `documentMapper.deleteById`、`chunkMapper.delete`、向量 `jdbcTemplate.update` **全部零调用**（拦截必须在任何删除动作之前）。

- [x] **Step 3: 窄验证**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-document -Dtest=DocumentDeleteGuardTest -Dsurefire.failIfNoSpecifiedTests=false test
```

---

## Task 16: 超时联动 EXPIRED（阶段③，§6.3，D6/D12）

**Files:**
- Modify: `company-rag-workflow/.../job/WorkflowReconcileJob.java`（注意包名是 `workflow/job`，**不是** `workflow/scheduler`）
- Create: `company-rag-web/.../workflow/DocPublishExpiryListener.java`
- Test: `company-rag-workflow/src/test/java/com/company/rag/workflow/job/WorkflowReconcileJobTest.java`

- [x] **Step 0: 补依赖注入（否则编译不过）**

`WorkflowReconcileJob` 当前字段只有 `tenantService/taskMapper/instanceMapper` + `timeoutHours`（`WorkflowReconcileJob.java:31-34`），需新增：

```java
/** 超时事件发布：workflow 不得依赖 document（R1），经 common 层事件解耦 */
private final ApplicationEventPublisher eventPublisher;
```
> 该类用 `@RequiredArgsConstructor`，加 `final` 即进构造器。`@Scheduled` 定时类新增构造依赖无成环风险（`ApplicationEventPublisher` 由容器内建提供）。

- [x] **Step 1: `ApprovalExpiredEvent` 的 `schema` 字段**

已在 **Task 1 Step 3** 一并定义（构造参数 `(source, documentId, tenantId, approvalTaskId, schema)`），本 Task 不再改事件类，只确认字段齐备。原因：定时线程虽在 `finally TenantContext.clear()` 之前发布事件，但**跨模块依赖调用方线程的 ThreadLocal 不可靠**，必须显式带 schema。

- [x] **Step 2: Job 置位成功后发事件（不重复实现置位逻辑）**

在 `reconcile()` 循环内、`instanceMapper.updateById(u)` 之后追加（`t` 是外层 `Tenant`、`task` 是内层 `WorkflowApprovalTask`，与实码变量名一致）：

```java
// 联动回写文档发布态：workflow 不得依赖 document（R1），故经 common 层事件解耦。
// documentId 为空表示非文档类审批（通用流程），无需回写。
// schema 取外层 Tenant.getSchemaName()（与 :54 的 TenantContext.setSchema(t.getSchemaName()) 同源），
// 不要从 WorkflowInstance 取——该实体没有 schemaName 字段。
if (task.getDocumentId() != null) {
    eventPublisher.publishEvent(new ApprovalExpiredEvent(this, task.getDocumentId(),
            t.getId(), task.getId(), t.getSchemaName()));
}
```
（`expireTask` 内部已带 `status='PENDING'` 条件更新，天然幂等；并发双跑最多重复发一次事件，而 `markExpired` 的 CAS 会把第二次收敛为幂等成功。）

- [x] **Step 3: 阈值提为配置项（默认 24 不变）**

给既有 `setTimeoutHours` 加 `@Value`，保留 `volatile` 字段与 `DEFAULT_TIMEOUT_HOURS` 作为默认值来源：

```java
/** 超时阈值（小时）：默认 24 与既有常量一致，本期仅新增配置入口（§6.3） */
@Value("${publish.approval.timeout-hours:24}")
public void setTimeoutHours(long timeoutHours) {
    this.timeoutHours = timeoutHours;
}
```

- [x] **Step 4: web 侧监听器（与 `DocPublishApprovalTrigger` 同构）**

```java
/**
 * 审批超时 → 文档发布态置 EXPIRED。
 *
 * <p>markExpired 只允许 PENDING_APPROVAL → EXPIRED；若期间已被人工审批（PUBLISHING/PUBLISHED）
 * 会抛非法迁移异常，此处按「已被人工处置」处理：记 info 并吞掉，
 * 不得让单个文档的竞态中断整轮对账。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocPublishExpiryListener {

    private final DocumentPublishService publishService;

    @EventListener
    public void onApprovalExpired(ApprovalExpiredEvent event) {
        try {
            TenantContextSnapshot.of(event.getTenantId(), event.getSchema()).apply();
            publishService.markExpired(event.getDocumentId(), event.getTenantId());
            log.info("审批超时已联动发布态 EXPIRED | documentId={} | approvalTaskId={}",
                    event.getDocumentId(), event.getApprovalTaskId());
        } catch (Exception e) {
            log.info("审批超时回写跳过（可能已被人工处置） | documentId={} | reason={}",
                    event.getDocumentId(), e.getMessage());
        } finally {
            TenantContext.clear();
        }
    }
}
```

- [x] **Step 5: 测试** —— `documentId != null` 时发出事件（`ArgumentCaptor` 断言五个字段）、`documentId == null` 时不发、监听器在 `markExpired` 抛错时**不 rethrow**、`finally` 里 `TenantContext` 被清。

- [x] **Step 6: 窄验证**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-workflow -am -DskipTests compile && mvn -o -pl company-rag-workflow -Dtest=WorkflowReconcileJobTest -Dsurefire.failIfNoSpecifiedTests=false test
```

---

## Task 17: 前端发布状态列（阶段③，§6.2，D7）

> **后端零改动**（F19：`DocumentController:76-84` 直接返回 `R<List<Document>>`，实体已含 `publishStatus`）。**不要新建 VO。**

**Files:**
- Modify: `company-rag-web/src/main/resources/templates/documents.html`（实码在 `templates/` 而非 `static/`；Element Plus `el-table-column` 而非手写 `<th>`，`status` 列 `:33-39`）
- Modify: `company-rag-web/src/main/resources/templates/index.html`（文档卡片 `:432-449`，status 文案 `:444-446`）

- [x] **Step 1: 两处共用一份六态文案映射 + 未知值兜底**

```javascript
// 发布态文案：六态全覆盖，未知值原样渲染（留空会让将来新增状态时前端静默显示空白）
const PUBLISH_STATUS_TEXT = {
    NONE: '未发布',
    PENDING_APPROVAL: '待审批',
    PUBLISHING: '生效中',
    PUBLISHED: '已上架',
    REJECTED: '已拒绝',
    EXPIRED: '已过期'
};
function publishStatusText(v) {
    if (!v) return '未发布';
    return PUBLISH_STATUS_TEXT[v] || v;
}
```

- [x] **Step 2: `documents.html` 新增独立列**（与既有 ETL `status` 列并存，互不覆盖）：表头加 `<th>发布状态</th>`，行渲染加 `<td>${publishStatusText(d.publishStatus)}</td>`。**表头与表体列数必须同步改**（漏改整表错位）。

- [x] **Step 3: `index.html` 卡片补一行**发布态，照抄该卡片现有 status 行的 DOM 结构与 class。

- [x] **Step 4: 手工验证**（前端无自动化测试基设）

```bash
cd /d/tmp/CompanyRag && grep -c "publishStatus" company-rag-web/src/main/resources/templates/documents.html company-rag-web/src/main/resources/templates/index.html
```
Expected: 两文件均 ≥ 1。再用浏览器确认「处理中 + 待审批」「已完成 + 已上架」两列并存显示。

---

## Task 18: API 契约文档回写

**Files:**
- Modify: `.gientech/harness/api-contracts.md`

- [x] **Step 1: 补章节**（已核实 `grep "approvals\|publish-approval"` 在该文件命中 **0**，即当前完全没有审批端点契约）

需写入：
- `POST /api/document/{id}/publish-approval` → `R<{started, instanceId, approvalTaskId, publishStatus}>`；`started=false` 是**幂等命中不是错误**。
- `GET /api/approvals`、`POST /api/approvals/{id}/approve|reject|resume-retry`；**特别标注** `resume-retry` 新增 `decision` 参数、默认 `false` 的 fail-closed 安全含义。
- `GET /api/approvals/history` → `R<PageResult>`，鉴权 ADMIN。
- 发布态六态枚举 + 「权威源是 `rag_document.publish_status`，唯一写入口 `DocumentPublishService`」的所有权纪律。

---

## Task 19: 全链路验收

- [x] **Step 1: 编译全模块（只编译，不跑全量测试）**

```bash
cd /d/tmp/CompanyRag && mvn -o -DskipTests compile
```
Expected: BUILD SUCCESS。

- [x] **Step 2: 分模块窄测试（逐模块跑，禁止一次跑全仓）**

```bash
cd /d/tmp/CompanyRag
mvn -o -pl company-rag-document -Dtest='PipelineStatusTest,DocumentPublishServiceImplTest,PublishStatusOwnershipTest,PipelineStepExecutorTemplateTest,ResumeVectorizeTest,RetryStepRoutingTest,DocumentPipelineCompensationTest,DocumentDeleteGuardTest' -Dsurefire.failIfNoSpecifiedTests=false test
mvn -o -pl company-rag-workflow  -Dtest='WorkflowApprovalDecisionTest,ApprovalHistoryQueryTest,WorkflowReconcileJobTest' -Dsurefire.failIfNoSpecifiedTests=false test
mvn -o -pl company-rag-web       -Dtest='DocPublishApplyResultNodeTest,DocPublishSubmitGuardTest,DocPublishApprovalTriggerTest' -Dsurefire.failIfNoSpecifiedTests=false test
```

- [x] **Step 3: 既有回归（只跑受本次改动直接影响的既有测试类，不跑模块全量）**

```bash
cd /d/tmp/CompanyRag
mvn -o -pl company-rag-document -Dtest='DocumentPipeline*Test,DocumentPublish*Test' -Dsurefire.failIfNoSpecifiedTests=false test
mvn -o -pl company-rag-workflow -Dtest='WorkflowApproval*Test,WorkflowInstance*Test' -Dsurefire.failIfNoSpecifiedTests=false test
```
> 若命中的既有测试含 Testcontainers 用例而本机无 Docker，如实记录「未执行」，**不得**改成 `-DskipTests` 冒充通过。

- [x] **Step 4: 手工端到端（`PUBLISH_APPROVAL_ENABLED=true` 起本地栈）**

每条都要看到实际数据变化，不看日志猜：

| # | 操作 | 期望 |
|---|---|---|
| 1 | 上传文档 | `state=PENDING_APPROVAL`、`publish_status=PENDING_APPROVAL`、`vector_store` 该文档 **0 行**、`/api/search` 搜不到 |
| 2 | `GET /api/approvals` | 出现该文档的 PENDING 单，`document_id` 非空 |
| 3 | `approve` | 接口**秒回**（不等向量化）；`publish_status=PUBLISHING` |
| 4 | 等后置段跑完 | `state=SUCCESS`、`publish_status=PUBLISHED`、`vector_store` 有行、`/api/search` 命中 |
| 5 | `reject` 带 reason | `publish_status=REJECTED`、`decision_reason` 落库、`GET /api/approvals/history` 可查 |
| 6 | 对 `REJECTED` 文档再次 `publish-approval` | **成功**（补送审，验证 S1 已修） |
| 7 | 对 `PUBLISHED` 文档再次 `publish-approval` | `started=false` 幂等返回，状态不变 |
| 8 | 删除 `PUBLISHED` / `EXPIRED` 文档 | 409 拒绝；删除 `REJECTED` 文档成功 |
| 9 | 手工造 `state=PENDING_APPROVAL + publish_status=PUBLISHING` **且审批单已 `APPROVED`** 后重启 | 启动补偿出现 R14 自动重投日志，最终 `PUBLISHED`。**注意**：审批单仍 `PENDING` 时补偿必须**不动状态**（决策未提交，见 R6），只告警交人工审批 |
| 10 | 免审模式（`enabled=false`）上传 | 全流程跑完且 `publish_status=PUBLISHED`（验证 S3 已修，不再是 NONE） |

- [x] **Step 5: `deploy-log.md` 记录**：`PUBLISH_APPROVAL_ENABLED` 灰度步骤 + **生产需 superuser 执行 V6** + 回滚方式（置 false 后新上传回到全自动，在途任务按原路径跑完）。

---

## 测试策略总览（对齐 spec §11）

| 层 | 覆盖点 | 位置 |
|---|---|---|
| 单测·枚举 | 终态集合 == {SUCCESS,FAILED}；非终态含 `PENDING_APPROVAL` | Task 2 |
| 单测·发布态 | 合法迁移全通过；**三条禁止迁移各抛错**；CAS 并发幂等；`reconcilePublished` 幂等 | Task 3 |
| 静态扫描 | `publish_status` 写入口唯一 + `FieldStrategy.NEVER` 未被删 | Task 3 |
| 单测·送审规则 | 白名单三态放行、三态拒绝、chunk 空拒绝、**不再校验 `status==2`** | Task 4 |
| 单测·模板分流 | 开关开→不跑 VECTORIZE 且顺序 `state→publish→event`；开关关→跑完且 `markPublished` | Task 5 |
| 单测·后置段 | 准入只看 state；失败置 FAILED 且**异常上抛**；`markPublished` 在末尾 | Task 6 |
| 单测·afterCommit | 事务内只注册不投递；`afterCommit` 才投递；拒绝异常上抛 | Task 6 |
| 单测·retryStep | `VECTORIZE+PUBLISHING`→只跑后置段；非白名单发布态拒绝全流程重放 | Task 7 |
| 单测·补偿 | §4.6 表 7 行分流；SQL 联表 `publish_status`；对账走 `reconcilePublished` | Task 8 |
| 单测·审批决策 | `APPROVED`/`REJECTED` 落态 + reason；回滚覆盖 `REJECTED`；**`resumeRetry` 绝不把拒绝变通过** | Task 13 |
| 单测·历史查询 | 分页钳制、条件组合、租户收敛 | Task 14 |
| 单测·删除保护 | 六态 4 拒 2 放，拒绝时三类删除动作零调用 | Task 15 |
| 单测·超时联动 | 事件发出条件、监听器不中断对账 | Task 16 |
| 集成 | 三者最终一致 + 延迟向量化本质断言（`vector_store` 0 行 → >0 行） | Task 12 |
| 手工 | 10 步端到端 | Task 19 |

**验证纪律**：所有命令一律 `-pl <模块>` + `-Dtest=<类名>` 窄化，禁止全仓 `mvn test`；每条命令留下真实退出码与输出；未执行的步骤如实标注「未执行」，不得用编译通过冒充测试通过。

---

## 实施顺序与依赖（必须遵守）

```
Task 1 (事件)  ─┬─> Task 5 ──> Task 6 ──> Task 7 ──> Task 8
Task 2 (枚举)  ─┘                              ↑
Task 3 (NEVER+六态) ──> Task 4 ────────────────┘
Task 9 (DDL+document_id) ──> Task 11 (入口/监听) ──> Task 10 (图/applyResult) ──> Task 12 (集成)
Task 13 (决策落库+resumeRetry) ──> Task 14 (历史)         [阶段②]
Task 15 (删除保护)   Task 16 (超时)   Task 17 (前端)      [阶段③，彼此独立可并行]
Task 18 (契约)   Task 19 (验收)                            [收尾]
```

**四条硬依赖（违反即编译失败或逻辑不成立）**：
1. Task 3（`FieldStrategy.NEVER` + 六态常量）**必须先于** Task 5/6/8 —— 后置段与补偿都调 `markPublishing`/`reconcilePublished`。
2. Task 9 的 `document_id` 列 + 部分唯一索引**必须先于** Task 11 —— 幂等去重依赖该列（S3'）。
3. Task 13 的「回滚条件扩展」与「`resumeRetry` 显式判决」**必须同一个 commit** —— 只改前者会引入「重试把拒绝翻成通过」的权限级缺陷。
4. Task 10 删 `submit` 节点与 Task 11 的入口校验**必须同一批次** —— 只删节点会让送审完全绕过校验。

**灰度纪律**：`publish.approval.enabled` 默认 `false` 上线（行为与上线前一致，仅多写 `publish_status=PUBLISHED`），观察一轮后再开 `true`。开关切换只影响新上传，在途任务按提交时路径跑完（D1-b）。

**风险点汇总（数据库 / 权限 / 安全，须在评审时逐条确认）**：
- **DDL 权限**：`SchemaMigrationConfig` 启动 runner 在 production 以非表属主的 `company_rag_app` 执行会 `must be owner`，沿用 `isOwnerPrivilegeError` 降 warn 不中断启动 → **生产必须 DBA 用 superuser 执行 V6**，否则审批报「缺表」而日志只有 warn。
- **多租户隔离**：所有新增查询（历史分页、在途单计数、补偿联表）都必须带 `tenant_id` 条件；`LIMIT/OFFSET` 手写不得绕过 `TenantSchemaInterceptor` 的 search_path 路由。
- **鉴权**：`/api/approvals/history` 含全租户审批记录与拒绝理由，必须比类级 `hasAnyRole('ADMIN','USER')` 更严；`resume-retry` 的 `decision` 默认 false 是防越权发布的关键。
- **日志安全**：`decision_reason` 与 `payload_json` 可能含业务敏感内容，只落库不入日志；新增日志只打 ID 与状态。

---

## 验收记录（2026-10-21，Task 19 实跑证据）

工作目录固定 `D:/tmp/CompanyRag`，命令一律 `-o` 离线 + `-pl <模块>` + `-Dtest=<类>` 窄化。

| 命令（窄化） | 结果 |
|---|---|
| `mvn -o -DskipTests compile` | BUILD SUCCESS（11 模块全绿，30s） |
| `mvn -o -pl company-rag-document -Dtest='PipelineStatusTest,DocumentPublishServiceImplTest,PublishStatusOwnershipTest,PipelineStepExecutorTemplateTest,ResumeVectorizeTest,RetryStepRoutingTest,DocumentPipelineCompensationTest,DocumentDeleteGuardTest,DocumentParseServiceImplEventTest'` | Tests run 65，0 失败 0 错误 |
| `mvn -o -pl company-rag-workflow -Dtest='WorkflowApprovalDecisionTest,ApprovalHistoryQueryTest,WorkflowReconcileJobTest,WorkflowApprovalServiceTest'` | Tests run 32，全绿 |
| `mvn -o -pl company-rag-web -am -Dtest='DocPublishApplyResultNodeTest,DocPublishSubmitGuardTest,DocPublishApprovalTriggerTest,DocPublishExpiryListenerTest'` | Tests run 23，全绿 |
| `mvn -o -pl company-rag-document -Dtest='DocumentPipeline*Test,DocumentPublish*Test'`（既有回归） | Tests run 35，全绿 |
| `mvn -o -pl company-rag-workflow -Dtest='WorkflowApproval*Test,WorkflowInstance*Test'`（既有回归） | Tests run 20，全绿 |
| `mvn -o -pl company-rag-document -Dtest='DocumentPublishApprovalPipelineIT'` | Tests run 5，全绿（Docker Desktop 可用，PostgreSQL 容器实跑） |
| `mvn -o -pl company-rag-workflow -Dtest='WorkflowInfraIntegrationTest'` | Tests run 4，全绿 |
| `mvn -o -pl company-rag-common -Dtest='WorkflowDdlTest'` | Tests run 6，全绿 |

> `company-rag-web` 必须带 `-am`：不带时会取本地仓库旧 snapshot，表现为跨模块「找不到符号」。
> `-am` 会连带在 `company-rag-common` 等上游模块跑 surefire，因无同名用例直接失败，需再加 `-Dsurefire.failIfNoSpecifiedTests=false`。

**Task 19 Step 4 手工端到端：已于 2026-10-22 实跑完成，10 步全部通过**（见下方「端到端实跑记录」）。此前因 8080 被占未执行，本次改用 **8081** 端口（管理端口 9081）起 `PUBLISH_APPROVAL_ENABLED=true` 实例。

**Task 17 计划路径修正**：前端实码在 `company-rag-web/src/main/resources/templates/`（Thymeleaf 目录，非 `static/`），列表用 Element Plus `<el-table-column>` 而非手写 `<th>/<td>`，故 Step 2 的「表头/表体同步加列」在实码中表现为新增一个 `el-table-column`，不存在整表错位风险。前端无自动化测试基设，验证为 `grep -c publishStatus`（documents.html=6 / index.html=3）+ `node vm.Script` 内联脚本语法校验通过。

**遗留清理项**：`company-rag-common/.../event/DocumentReadyForApprovalEvent.java` 为改名后残留的旧类，全仓零引用、不影响编译，需人工删除。（2026-10-22 复核：该文件已不在工作区，`git status` 干净，此项关闭。）

### 补交记录（验收后追加）

| commit | 内容 | 为什么必须补 |
|---|---|---|
| `7a4b4c6` | `sql/migrations/V5__document_publish_approval.sql` 纳入版本控制，头部注释由 4 态补齐为六态 | V5 是 `publish_status` 列的 DDL，此前一直是未跟踪状态；漏交会让新环境只有 V6 兜底、缺显式迁移记录 |
| `67efc9c` | 根 `pom.xml` + `company-rag-web/pom.xml` 补 `company-rag-workflow` 依赖；`CompanyRagApplication` 的 `@MapperScan` 由 `com.company.rag.workflow.mapper` 改为 `com.company.rag.workflow.domain.repository`；workflow README 补业务接入参考 | **HEAD 原本编译不过**：web 模块源码 import 了 `com.company.rag.workflow.*`，但没有任何 pom 声明该依赖，此前一直被本地仓库旧 snapshot 掩盖；`mapper` 包根本不存在，漏扫会导致审批 Mapper 无 Bean、启动即失败 |

补交后复跑 `mvn -o -DskipTests compile` 仍为 BUILD SUCCESS。README 的图结构描述按实码写为 `approvalGate → applyResult`（Task 10 已把入口校验移出图内），不再写 `submit` 节点。

---

## 端到端实跑记录（2026-10-22，Task 19 Step 4 十步全通过）

实例：`PUBLISH_APPROVAL_ENABLED=true`，业务端口 8081 / 管理端口 9081，日志 `./logs/company-rag.log`（logback 写，禁止 shell 重定向）。登录 `POST /api/auth/login`，请求带 `Authorization: Bearer $TOKEN` 与 `X-Tenant-Id: 1`（**Long 值，不是 `default`**）。

| 步 | 验收项 | 实测证据 |
|---|---|---|
| 1 | 检索可见性 | `POST /api/rag/search` 命中不含未发布文档；doc50（PENDING_APPROVAL、0 向量）不出现在结果中 |
| 2 | 审批列表 | `GET /api/approvals` 见 doc51 的 PENDING 单，`documentId=51` 非空 |
| 3 | approve 秒回 | 0.65s 返回 `{"instanceId":3,"ok":true}`，doc51 转 `PUBLISHING`（修复前此处必抛 BizException） |
| 4 | 后置段收敛 | doc51 → `status=2/PUBLISHED/198 chunks`，`vector_store` 198 行，实例 `COMPLETED` |
| 5/5c | 驳回 + 历史 | doc50 reject 带理由，`publish_status=REJECTED`、`decision_reason` 落库，`GET /api/approvals/history` total 正确 |
| 6 | 送审幂等 | 无单时补送审 `started=true`；重复送审 `started=false`；REJECTED 后再送审 `started=true` |
| 7 | 已发布再送审 | 幂等返回 `started=false, publishStatus=PUBLISHED` |
| 8 | 删除保护 | `PUBLISHED` 与 `PENDING_APPROVAL` 删除均 409；reject 转 `REJECTED` 后删除 200 |
| 9 | 补偿 R14 | 造崩溃态（state=`PENDING_APPROVAL` + `publish_status=PUBLISHING`）→ 重启自动重投 → doc52 收敛 `PUBLISHED`/8 向量/state=`SUCCESS` |
| 10 | 免审模式 | `PUBLISH_APPROVAL_ENABLED=false` 下 doc53 直发 `PUBLISHED`/11 chunks，审批单 0 条 |

### 实跑期间修出的 4 个缺陷（单测/编译均无法暴露）

| commit | 缺陷 | 为什么必须端到端才暴露 |
|---|---|---|
| `d2a1302` | `resume` 传空 state 给 `initializeFromResume`，框架 `input()` 只合并已登记 `keyStrategies` 的键，项目图零注册 → checkpoint 里 `documentId/tenantContext/approved` 整份静默丢弃，审批通过后 applyResult 抛 BizException、文档永久卡死 | 需真实 checkpoint 往返；单测用内存 state 掩盖了它 |
| `52f6b90` | checkpoint 两表由 saver 在租户 schema 内自建，应用身份只有 USAGE 无 CREATE，`CREATE TABLE IF NOT EXISTS` 即使表存在也先做权限校验必抛 42501 | 只有真实租户 schema + 非属主身份才触发；测试库用 superuser |
| `2a5a2ed` | 送审幂等把 `PENDING_APPROVAL` 判为「已送审」，而审批模式前置段先置该态再送审 → 流程永不启动，形成无单死档 | 需真实上传→前置段→送审的完整时序 |
| `962d083` | **崩溃补偿扫描被 RLS 全量过滤，静默失效**。补偿走 `JdbcTemplate` 直连、不经 `TenantSchemaInterceptor`，连接上 `app.tenant_id` 为空使 `current_tenant_id()` 落到 0，而两张表均启用 RLS，扫描恒为 `rows=0`，R12/R14 对账与重投从未执行且无任何报错 | 补偿日志「成功」且 `rows=0` 看起来完全正常；Step 9 造出已知崩溃态后仍不修复才暴露 |

`962d083` 的修复要点：schema 列表改从 `public.sys_tenant` 取（带出 `tenant_id`，该表无 RLS）；扫描 SQL 改走 `ConnectionCallback`，在**同一连接**上 `SET app.tenant_id` 后再查，`finally` 里 `RESET`（连接归还池前必须清，否则租户身份随连接泄漏给后续请求）。修复前后重启日志由 `rows=0` 变为 `rows=2` 且 R14 分支真实触发；`DocumentPipelineCompensationTest` 12/12 绿，并做过红灯验证（注释掉 `SET` 即失败）。

### 实跑后复盘补修的第 5 个缺陷（2026-10-22，代码复核发现）

| 缺陷 | 根因 | 修复 |
|---|---|---|
| **R12 对账修复动作在补偿线程静默失效**（`962d083` 同根因的复发实例） | `962d083` 修好了「扫描被 RLS 过滤」，但 R12 分支 `dispatch` 里 `reconcilePublished` 走 MyBatis 前**未 apply 租户快照**。补偿跑在固定线程池线程上，`TenantContext`（ThreadLocal）为空 → `TenantSchemaInterceptor` 落入场景 2（`search_path=public, app.tenant_id=0`）→ `rag_document` 只存在于租户 schema，UPDATE 报 relation 不存在 → 被 `dispatch` 的 catch-all 吞掉，只留一行 error 日志。R14 分支（`runPostFlow`）本就 apply 快照且注释写明「补偿线程不 apply 必抛」，唯独 R12 分支漏了 | `dispatch` 的 SUCCESS 分支按 `runPostFlow` 同型补 `TenantContextSnapshot.of(...).apply()` + `finally TenantContext.clear()`；红灯测试 `reconcileShouldRunUnderTenantContextAndClearAfterwards`（在 mock 调用点断言 ThreadLocal 已就位、处置后已清理），修复后 13/13 绿 |

单测此前未捕获的原因：既有 R12 用例 mock 掉了 `publishService`，只验证「调没调」不验证「在什么上下文下调」。两层回归均已补齐：

- 单测 `reconcileShouldRunUnderTenantContextAndClearAfterwards`（调用点断言 ThreadLocal），红灯=注释掉 apply 即 `expected 7L but was null`；
- IT `DocumentPublishApprovalPipelineIT#r12DanglingPublishing_compensationReconcilesOnContextlessThread`（真 PG 造 state=SUCCESS + publish_status=PUBLISHING 悬空态，在无租户上下文的调用线程上直接 dispatch，断言收敛 PUBLISHED），红灯=注释掉 apply 即 `expected "PUBLISHED"` 失败，恢复后 IT 6/6 绿。

### 复盘补修的第 6 个缺陷：R14 判据缺口造出「不可审批的死单」（2026-10-22，真机审批 500 排障发现）

| 缺陷 | 根因 | 修复 |
|---|---|---|
| **R14 在未审批文档上抢跑，把审批单变成永久 500 的死单** | R14 判据只看 `state=PENDING_APPROVAL` + `publish_status=PUBLISHING`，**从不交叉校验 `workflow_approval_task.status`**。该组合被当作「决策已提交、只是后置段没跑完」，于是补偿直接跑完向量化并 `markPublished`。可 Step 9 验收当时正是用 psql 把「审批单还 PENDING 的活文档」手工改成 PUBLISHING 来造崩溃态的 —— 补偿无法区分「真实提交」与「旁路写入」，结果文档被抢先上架、审批单仍 PENDING。用户随后点「通过」时 `applyResult` 调 `markPublishing` 撞 `PUBLISHED -> PUBLISHING` 非法迁移 → `ResumeFailedException` → 审批单 CAS 回滚 `PENDING`，**此后每次审批必然 500，UI 无任何自救手段** | 两处最小修复，**不放宽状态机白名单**：① `collectRows` 用 `EXISTS` 带出 `has_pending_ticket`，`dispatch` 的 R14 分支在审批单仍 PENDING 时**不重投**，只 warn + 指标 `approval_publishing_with_pending_ticket`；判据前置 `canCheckApprovalTicket` 检查表与 `document_id` 列（V6 才加）存在，缺则降级避免整轮扫描报错。② `applyResult` 通过路径先读 `currentPublishStatus`，已 `PUBLISHED` 视为决策早已生效，直接返回 `PUBLISHED` 收敛，使 resume 成功、审批单落 `APPROVED`（现网死单点一次「通过」即自愈） |

回归覆盖（均先做红灯验证）：

- 单测 `DocumentPipelineCompensationTest#pendingApprovalWithPublishingButLiveTicketMustNotReplay`（有在途单不得 `resumeVectorize`/`markPublished`，只记指标）；扫描 SQL 断言必须带出 `workflow_approval_task` 与 `has_pending_ticket`。
- 单测 `DocPublishApplyResultNodeTest#approvedWhenAlreadyPublished_convergesWithoutMarkPublishing`（已上架时不得 `markPublishing`、不重复投递向量化），并保留 `approvedWhenPublishing_stillMarksPublishingIdempotentlyAndSubmitsVectorize` 证明真悬空态仍照常重投。
- IT `DocumentPublishApprovalPipelineIT#r14WithLivePendingTicket_compensationLeavesDanglingPublishingAlone` 与 `#r14WithApprovedTicket_collectRowsReportsNoPendingTicket`：真 PG 上验证 EXISTS 子查询两种取值的分界（mock 结果集证明不了 SQL 正确）。修复后补偿单测 14/14、IT 8/8、web 侧 doc-publish 四测试类 26/26 全绿。

**教训**：验收脚本用 psql 直改业务状态造的「崩溃态」，必须与真实状态机可达的崩溃态严格对齐（本例必须先把审批单置 `APPROVED` 再改发布态），否则测的是不存在的输入；同时补偿的任何「自动修复」判据都不能只靠单一字段推断意图，必须有权威来源（审批单）交叉校验。

### 遗留观察（既有行为，不在本次范围）

- 删除文档未级联清理 `document_pipeline_state` 行，每次启动补偿会对已删文档打一条「发布态为 NONE，请人工处理」warn。
- `/actuator/health` 在业务端口被 `GlobalExceptionHandler` 转成 500（`NoResourceFoundException`），管理端口 9081 正常返回 `UP`。
- **生产部署红线不变**：V5/V6 必须由 DBA 以 superuser 执行（含 checkpoint 两表），否则应用侧只会降为 warn 并在首次送审时报缺表。
