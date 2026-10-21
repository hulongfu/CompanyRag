# company-rag-workflow — 通用工作流基础设施

基于 Spring AI Alibaba Graph Core（`StateGraph` + `PostgresSaver`）的通用工作流底座：节点编排、checkpoint 持久化、**异步人工中断/续跑**、并发安全的两段式审批。多租户隔离复用 CR 既有 PostgreSQL schema 隔离模型。

- **设计文档**：`docs/superpowers/specs/2026-10-19-workflow-infra-design.md`（v1.7.0）
- **实现计划**：`docs/superpowers/plans/2026-10-19-workflow-infra.md`（M1–M5）
- **技术栈**：Spring Boot 3.4 / Java 17 / graph-core `1.1.2.2`（根 pom 锁定）/ MyBatis-Plus / PostgreSQL / Testcontainers

---

## 1. 架构总览

```
调用方（Controller/Service）
   │  start(graphId, initState) / approve(taskId, decision)
   ▼
WorkflowInstanceService ──┐        WorkflowApprovalService（两段式+补偿）
   │  registry.getOrCompile│◄──@Lazy──┘  原子 PENDING→APPROVED → 驱动 resume
   ▼                      │              resume 失败 → 回滚 PENDING（ResumeFailedException）
WorkflowGraphRegistry     │
   │  按 (graphId, tenantId) 缓存 CompiledGraph + saver（S1'）
   ▼
StateGraph.compile(CompileConfig.interruptBefore(...).saverConfig(...))
   │
   ▼
TenantAwarePostgresSaver extends PostgresSaver ── 覆写 getConnection()
   │                                                   │
   │                                            TenantAwareDataSource
   │                                          （按 TenantContext 设 search_path）
   ▼
PostgreSQL：每租户独立 schema 内的 GraphThread/GraphCheckpoint
```

- **节点编排**：复用原生 `StateGraph`；业务节点实现 `NodeAction`（`nodeId()` + `apply(OverAllState)`），经 `AsyncNodeAction.node_async` 挂载。
- **人工中断**：`CompileConfig.interruptBefore(nodeIds)`；中断信号经 `CompiledGraph.invokeAndGetOutput(...)` 的 last `NodeOutput` 返回，即 `InterruptionMetadata`（`instanceof` 判定，门节点 id 取 `im.node()`）。
- **续跑**：`RunnableConfig.builder().threadId(...).resume().addStateUpdate(...)`；`threadId = "wf:{tenantId}:{instanceId}"`。

---

## 2. 目录结构

```
com.company.rag.workflow
├── engine/
│   ├── NodeAction.java                业务节点接口（继承框架 NodeAction + nodeId + asAsync）
│   ├── WorkflowGraphRegistry.java     图注册表：(graphId,tenantId) → CompiledGraph + saver 单例缓存
│   ├── TenantAwareDataSource.java     包装 CR Hikari，按 TenantContext 设 search_path + app.tenant_id
│   ├── TenantAwarePostgresSaver.java  继承 PostgresSaver，覆写 getConnection()；ensureTablesForCurrentTenant
│   ├── WorkflowStateSerializer.java   JacksonStateSerializer 子类（OverAllState 序列化）
│   └── WorkflowKeys.java              state key 常量
├── domain/model/                      WorkflowInstance / WorkflowApprovalTask（@TableName + IdType.AUTO）
├── domain/repository/                 WorkflowInstanceMapper / WorkflowApprovalTaskMapper
├── service/
│   ├── WorkflowInstanceService.java   start / resume / 中断落库 / getStatus
│   ├── WorkflowApprovalService.java   两段式审批（原子翻状态 + 驱动 resume + 失败补偿）
│   └── WorkflowResult.java            interrupted / completed 结果
├── config/WorkflowAutoConfig.java     装配：注入 DataSource、注册示例图 demo-approval
├── controller/                        WorkflowController / WorkflowApprovalController
└── job/WorkflowReconcileJob.java      孤儿子单超时对账（逐租户 EXPIRED）
```

---

## 3. 如何接入一个新工作流

1. **定义图**（实现 `WorkflowGraphRegistry.GraphDef`：`graphId()` / `nodes()` / `edges()` / `interruptBeforeNodes()`）。注意必须有入口边 `StateGraph.START → 首节点`，否则 `compile` 抛 `missing Entry Point`。
2. **注册**：在某个 `@Configuration` 里 `registry.register(def)`（参考 `WorkflowAutoConfig`）。
3. **启动/审批**：注入 `WorkflowInstanceService` / `WorkflowApprovalService`，在**已带 `TenantContext`（schema+tenantId）的请求线程**调用：
   - `instanceService.start(graphId, initState)` → 命中人工门则返回 `WorkflowResult.interrupted(instanceId, node, taskId)`。
   - `approvalService.approve(taskId, true/false)` → 驱动 resume；并发二次 approve 抛 `ConflictException`；resume 失败抛 `ResumeFailedException`（任务回 PENDING，可 `resumeRetry`）。

**HTTP 端点**（示例图 `demo-approval`）：
- `POST /api/workflow/{graphId}/start`  body=`{...initState}`
- `GET  /api/workflow/{instanceId}`
- `GET  /api/approvals?role=`
- `POST /api/approvals/{id}/approve?decision=true`
- `POST /api/approvals/{id}/reject`
- `POST /api/approvals/{id}/resume-retry`

**真实业务接入参考**：`company-rag-web/src/main/java/com/company/rag/web/workflow/`（文档发布审批图 `doc-publish-approval`：
`approvalGate` 人工门（role=manager）→ `applyResult` 决策分派并投递后置向量化。入口校验与「置待审批」
不在图内，由起流程前的 `DocPublishSubmitGuard` 完成，避免自动触发与手动补送两条路径语义漂移）。
业务节点统一继承 `TenantAwareNodeAction`，从 state 的 `WorkflowKeys.TENANT_CONTEXT` 恢复租户上下文（节点可能在非请求线程执行）。

---

## 4. 安全红线（🔴 必须保持）

1. **跨租户 checkpoint 互不可见**：`TenantAwareDataSource.getConnection()` 缺 schema/tenantId 即 `fail-fast`（对齐 `TenantSchemaInterceptor`）；DB 层 `search_path` 按租户路由。
2. **saver 按 `(graphId, tenantId)` 分实例**：`PostgresSaver extends MemorySaver`，父类 `_checkpointsByThread` 为 **final、不可覆写**的进程内内存缓存；单实例共享会跨租户串读（集成测试实证）。故每租户独立 saver 实例 → 内存缓存天然隔离。见 §5-③。
3. **start/resume 同租户复用同一 saver**（S1'）：同 `(graphId, tenantId)` 键命中同一 `CompiledGraph`+saver，checkpoint 读写一致。
4. **建表 DDL 幂等**：`initTable(dropFirst, createTables=true)` + `CREATE TABLE IF NOT EXISTS`；并发建表 `SQLState=42P07` 容错。

红线回归测试：`WorkflowInfraIntegrationTest.cross_tenant_checkpoint_invisible`（真 PG，租户2 按租户1 threadId 查 checkpoint 必为空）。

---

## 5. 实现期实证与关键修正（对 1.1.2.0/1.1.2.2 jar 反编译 + 集成测试）

> 以下均为对 graph-core 运行期 jar 的 `javap -c` 实证（早期结论形成于 1.1.2.0，v1.7.0 升级 1.1.2.2 后**逐项复验仍成立**），或集成测试抓出的真实缺陷；plan/spec 早期文本有误处以实码为准。

- **① `initTable(dropTablesFirst, createTables)` 参数顺序**：早期误写 `initTable(true, dropFirst)` = 只 DROP 不 CREATE，导致 `graphthread` 表从未建出（`relation "graphthread" does not exist`）。已修正为 `initTable(dropFirst, true)`。
- **② 中断检测走 `invokeAndGetOutput`，非 `invokeAndGetResponse`**：`invokeAndGetResponse` 的中断路径 `getOutput()` 返回 **null**（实测 NPE）；`invokeAndGetOutput = streamFromInitialNode().last().block()`，中断时 last 即 `InterruptionMetadata`。门节点 id 用 `im.node()`（继承自 `NodeOutput`），无需 `metadata("nodeId")`（闭合 spec Q5）。
- **③ `MemorySaver` 内存缓存不可覆写 → saver 必须按租户分实例**：`MemorySaver.get/put/list/release` 与 `loadOrInitCheckpoints` 均 `final`，`_checkpointsByThread`（`Map<threadId, …>`）为实例字段且无法覆写；单 saver 实例跨租户共享该缓存会短路 DB 隔离。**这是对 spec S1'「单 saver per graphId」假设的架构级修正**：改为 per-`(graphId, tenantId)` saver，S1' 收窄为「同租户内 start/resume 复用同一 saver」。
- **④ `TenantAwareDataSource` 构造**：`DelegatingDataSource` 无 `DelegatingDataSource(DataSource)` 构造器，须 `super(); setTargetDataSource(delegate)`。
- **⑤ `TenantAwarePostgresSaver` 构造期桥接**：`super(b)` 先于字段赋值且父类构造即调 `getConnection()`，故用静态工厂 `create()` + 线程局部临时持有 `TenantAwareDataSource`（`finally` 清除）。
- **⑥ 测试基建：MockMaker 配置 + 模块 argLine 覆盖 + 单类隔离**（v1.7.1 复验订正）：
  - 本模块缺少 `src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker` 时，`Mockito.mock()` 回退到默认 **inline** maker（实证探针打印 `InlineByteBuddyMockMaker`），从而依赖 Byte Buddy 的 agent self-attach。已补齐为 `SubclassByteBuddyMockMaker`（与 `agent`/`mcp-client`/`rag`/`web` 一致；`tenant` 用的是等价的 `mock-maker-inline` 写法）。
  - **归因订正**：A/B 复验表明，本机 Oracle JDK 17.0.8 + Windows 下 `mvn clean test` **即使删掉该配置文件仍 21/21 全绿**（inline maker 在此环境能成功 attach，含 final 类 mock）。故 self-attach 失败属**环境相关**（attach 偶发失败 / IDE 直跑不经 surefire argLine），不是 CLI 的确定性失败；该文件定位为**环境鲁棒性加固**。
  - **模块级 `<argLine>` 会整体覆盖根 pom 的 `-Djdk.attach.allowAttachSelf=true` 兜底**（`help:effective-pom` 实证；`tenant` 模块两处皆带）——已在 `pom.xml` 补回该属性并加注释。
  - `WorkflowApprovalServiceTest` 此前**单类运行必失败**（`can not find lambda cache for this entity [WorkflowApprovalTask]`，靠同 JVM 内其他测试先注册 MyBatis-Plus `TableInfo` 侥幸通过）；已加 `@BeforeAll` 手动 `TableInfoHelper.initTableInfo(...)`（对齐 tenant `AuditLogQueryServiceTest`），单类 11/11 绿。

---

## 6. 安全加固（v1.7.0，遗留三项闭环）

- ✅ **审批租户收敛**（原已知限制）：`approve`/`resumeRetry` 的 UPDATE 均带 `tenantId` 条件，且 `selectById` 后 `assertOwned` 归属校验（纵深防御：`search_path` 万一失效也不越权）；无租户上下文 fail-fast。
- ✅ **审批角色鉴权**（原已知限制）：节点审批角色由图定义 `GraphDef.nodeRoles()` 声明（缺省 `manager`）；审批时 `assertCanApprove` **fail-closed**——无认证上下文或角色与 `approverRole` 不匹配（非 `ADMIN`）→ `ForbiddenException`(403)；控制器类级 `@PreAuthorize(hasAnyRole('ADMIN','USER'))`。
- ✅ **graph-core 1.1.2.2**：classpath 唯一版本（无双 jar）；探针结论经运行期复验全部成立。

## 7. 已知限制（MVP）
- **集成测试用手动 MyBatis 装配**（非完整 Spring 上下文），规避 Redis 等外部依赖；生产经 `@ComponentScan("com.company.rag")` + `@MapperScan("com.company.rag.workflow.mapper")` 自动装配。
- **checkpoint 半写入态**：resume 失败时业务状态回滚、checkpoint 可能半写（独立原生 JDBC 连接、自动提交），靠 retry 的幂等重写覆盖（spec Q9）。
- **审批角色粒度**：`assertCanApprove` 仅比对单一 `approverRole` 字符串与 `UserContext` 当前角色（含 ADMIN 通吃）；多级审批链/动态角色组留待图定义能力扩展。

---

## 7. 测试

```bash
# 单元 + 探针（无需 Docker）
mvn -pl company-rag-workflow test -Dtest='TenantAwareDataSourceTest,TenantAwarePostgresSaverTest,GraphCoreApiProbeTest,WorkflowGraphRegistryTest,WorkflowApprovalServiceTest' -Dsurefire.failIfNoSpecifiedTests=false

# 集成（需 Docker，Testcontainers 真 PG）
mvn -pl company-rag-workflow test -Dtest='WorkflowInfraIntegrationTest' -Dsurefire.failIfNoSpecifiedTests=false

# 单类定向（v1.7.1 起可独立运行，不依赖其他测试预热 MyBatis-Plus TableInfo）
mvn -pl company-rag-workflow test -Dtest=WorkflowApprovalServiceTest -Dsurefire.failIfNoSpecifiedTests=false
```

> 多模块 `-am` 构建时若仅想跑 workflow 测试，加 `-Dsurefire.failIfNoSpecifiedTests=false` 以跳过其他模块的 "no tests matched"。

**当前状态**：本模块 21 个测试全绿（含 4 例真 PG 集成 + 🔴 跨租户红线 + Q9 重试）；根目录 `mvn clean test` 全量 **BUILD SUCCESS**（common 58 / tenant 98 / document 26 / rag 208 / agent 168 / mcp 17 / mcp-client 13 / web 54 / workflow 21）。

> 说明：`@Tag("integration-test")` 的外部依赖测试（如 `SiliconFlowRerankClientIntegrationTest`）默认被 surefire 排除；需运行它们时用 `mvn test -Pintegration-test`。

