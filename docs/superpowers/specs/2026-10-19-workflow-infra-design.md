# CompanyRag 通用工作流基础设施设计（Workflow Infra）

- **版本**：v1.1.0（v1.0.0 经用户书面评审后修订）
- **日期**：2026-10-19（v1.1.0 修订于同次评审）
- **状态**：DESIGN_REVISED（已解决评审意见 S1/S2/W1 + A1–A3 + W2/W3，及实证新发现 V1/V2）
- **作者**：WorkBuddy（基于实码探查 + 用户决策 + jar 反编译实证）
- **关联文档**：
  - `2026-09-14-human-in-the-loop-design.md`（既有 HITL 设计，本 spec 的审批门与之互补）
  - `2026-09-19-approval-gate-design.md`（既有审批门设计，本 spec 是其异步长时化补强）
  - `2026-09-13-hybrid-retrieval-workflow-design.md`（既有 StateGraph 用法，本 spec 复用其写法）

---

## 0. 决策记录（用户已确认）

| # | 决策点 | 结论 |
|---|---|---|
| D1 | 接入形态 | 后端能力并入 → 新建 `company-rag-workflow` 模块 |
| D2 | 首个场景 | 先建**通用基础设施**，不绑定具体业务 |
| D3 | 状态存储 | **Redis + 租户 key 前缀**（复用 Redisson）——*维持，但见 V2 再评估项* |
| D4 | 审批模型 | **异步 `interruptBefore` + `resume`**（长时可恢复） |
| D5 | 框架能力来源 | **全部复用原生 graph-core 能力**，不自研 checkpoint saver / 不引用本仓库外代码（评审 S2 结论） |

> v1.1.0 修订依据：本次评审对 v1.0.0 提出 S1（错误恢复自相矛盾）、S2（自研 Saver 重叠+引用仓库外代码）、W1（绕过原生中断）、A1–A3、W2（孤儿单）、W3（中间态仅 Redis）。逐项已实证并修复，详见 §14 实证附录与各处 `【修订】` 标注。

---

## 1. 背景与目标

### 1.1 现状（实码证据）

CompanyRag 已具备“工作流”所需的大部分底层能力，但缺乏**长时可中断/可恢复**这一关键环节：

- **graph-core 已在生产代码使用**：`company-rag-rag/.../workflow/HybridRetrievalWorkflow.java`
  - `:3-5` 导入 `StateGraph` / `CompiledGraph` / `OverAllState`
  - `:43-60` 组装“向量/全文/模糊”三路并行 + 归一融合 + 筛选的 `StateGraph`
  - `:84` `graph.invoke(init)` —— **同步、内存、无 checkpoint**
- **多租户 × graph 上下文透传已解决**：同上 `:76-77` 用 `TenantContextSnapshot.captureNow()` 把租户上下文塞进 graph state，供 worker 线程恢复。
- **HITL 审批已有雏形（同步）**：`company-rag-agent/.../approve/ToolApprovalService.java`
  - `createRequest`（PENDING 落库，租户隔离）、`needsApproval`、`await`（调用线程内轮询）、`approve/deny`（**原子条件更新 `WHERE status=PENDING`**：116-130）。
  - 仅限 agent 工具级**同步**门，阻塞调用线程，不支持跨 HTTP 请求恢复。
- **版本同源**：根 `pom.xml:36` 管理 `spring-ai-alibaba.version=1.1.2.0`，`:77-78` 显式锁定 `graph-core=1.1.2.0`。
- **【修订·实证】原生能力已齐备，无需自研/外引**：对 `spring-ai-alibaba-graph-core-1.1.2.0.jar` 反编译确认（见 §14）：
  - `checkpoint/savers/redis/RedisSaver` —— **原生 Redis checkpoint saver 已存在**（v1.0.0 误称“移植 workflow-engine 的 RedisCheckpointSaver”并引用其 `:27`/`ConditionNode`，属无效引用，已删除）。
  - `action/InterruptableAction`、`action/InterruptionMetadata`、`exception/SubGraphInterruptionException` —— **原生中断语义已存在**。
  - `CompileConfig.interruptBefore(String...)` / `interruptsBefore(Collection)` / `checkpointSaver()` —— **原生中断注册 + checkpoint 装配是一等公民**。
  - `GraphLifecycleListener`（onStart/before/after/onError/onComplete）—— **原生生命周期钩子**。
  - **额外发现**：`checkpoint/savers/postgresql/PostgresSaver` 也同在 jar 内（见 V2 / §11）。
- **存储可复用**：pgVector/PostgreSQL + Redis（Redisson）已具备；`TenantSchemaInterceptor`（`company-rag-tenant/.../interceptor/TenantSchemaInterceptor.java:54-114`）以 `SET search_path` + `SET app.tenant_id` 实现 schema 隔离 + RLS 深度防御。
- **前端独立仓库**：本仓库仅 `templates/index.html`（SPA fallback），**无 `.vue`/`vite`**；可视化拖拽画布（VueFlow）在 workflow-engine 前端，本期不移植。

### 1.2 目标

为 CompanyRag 提供一套**通用、与业务解耦**的工作流底座，使任意“多步骤 + 含人工决策门 + 可能长时跨请求”的流程都能以 StateGraph 描述并被可靠执行：

- 节点/边/条件分支/人工中断的**编排能力**（复用 graph-core 原生 API）
- **状态管理**：checkpoint 持久化 + 租户隔离 + 可恢复（resume）
- **异步人工门**：`interruptBefore` → 检测中断 → 落审批单 → 审批人 approve → resume，跨 HTTP 请求
- **通用审批服务**：建单 / 列表 / 审批（并发安全 + 可重试恢复）/ 拒绝

### 1.3 非目标（YAGNI，本期不做）

- VueFlow 可视化拖拽画布（前端独立仓库，另案处理）
- JSON 图定义 / 动态图（本期图由 Java 代码定义）
- 工作流版本管理、回滚、灰度
- 具体业务节点逻辑（黑盒交给调用方）
- ❌ 自研 checkpoint saver（原生 `RedisSaver` 组合复用即可，见 D5）
- ❌ 手写 `InterruptGateNode` + 手动 suspend（改用原生 `interruptBefore` + `InterruptionMetadata` 检测，见 W1）

---

## 2. 架构与模块边界

```
                  ┌─────────────────────────────────────────┐
   调用方业务模块 │  注册 NodeAction 实现（黑盒业务节点）      │
                  └───────────────┬─────────────────────────┘
                                  │ 依赖
                  ┌───────────────▼─────────────────────────┐
                  │        company-rag-workflow (新)          │
                  │  GraphCompiler / TenantRedisCheckpointSaver│
                  │  (组合原生 RedisSaver) / InstanceService / │
                  │  ApprovalService / Controllers            │
                  └───┬───────────────┬───────────────┬──────┘
                      │               │               │
            ┌─────────▼──┐   ┌────────▼──────┐  ┌─────▼─────────┐
            │ graph-core │   │ Redis(Redisson)│  │ PG 租户 schema │
            │ (原生能力) │   │ checkpoint     │  │ instance/task │
            └────────────┘   └────────────────┘  └───────────────┘
```

- **本模块只管流程骨架 + 状态 + 人工门**；业务节点通过 `NodeAction` 接口注入，模块不感知其逻辑。
- **与 `company-rag-agent` 边界**：`ReactAgent` 负责开放推理（ReAct 循环）；本模块负责确定性审批流。二者并存。
- **与 `ToolApprovalService` 边界**：前者服务 agent 工具级**同步**即时确认（保留）；本模块服务**异步长时**业务流程门（新增）。语义与并发范式可复用，但表与生命周期独立。
- **【修订】不再依赖 workflow-engine 仓库任何类**；除 graph-core 原生 API 外，仅依赖 CR 既有 `TenantContext` / `TenantSchemaInterceptor` / `RedissonClient`。

---

## 3. 模块结构与职责

```
company-rag-workflow/
├── pom.xml                      # 依赖 graph-core / redisson / tenant / mybatis-plus
├── domain/
│   ├── model/
│   │   ├── WorkflowInstance.java        # 流程实例（PG，租户 schema）
│   │   └── WorkflowApprovalTask.java    # 审批任务（PG，租户 schema）
│   └── repository/
│       ├── WorkflowInstanceMapper.java
│       └── WorkflowApprovalTaskMapper.java
├── engine/
│   ├── GraphCompiler.java               # 组装 StateGraph + 原生 CompileConfig（A1）
│   ├── TenantRedisCheckpointSaver.java  # 【修订】组合原生 RedisSaver，threadId 编码租户
│   └── NodeAction.java (interface)      # 业务节点黑盒
├── service/
│   ├── WorkflowInstanceService.java     # start / 中断落库 / resume / 状态对账
│   └── WorkflowApprovalService.java     # createTask / listPending / approve→resume / reject（两段式，见 S1）
├── controller/
│   ├── WorkflowController.java          # POST start, GET status
│   └── WorkflowApprovalController.java  # GET list, POST approve/reject, POST resume-retry
├── scheduler/
│   └── WorkflowReconcileJob.java        # 【新增】超时/孤儿单/丢失 checkpoint 对账（W2/W3）
└── config/
    └── WorkflowAutoConfig.java          # 装配 + Redisson + graph-core bean + RedisSaver
```

> **【修订】移除** v1.0.0 的 `InterruptGateNode`（手写 suspend + 写 `{approved:false}`）。中断完全由原生 `interruptBefore` + `InterruptionMetadata` 检测驱动（W1）。

---

## 4. 核心组件设计

### 4.1 `NodeAction`（业务节点黑盒）

```java
public interface NodeAction {
    String nodeId();
    OverAllState apply(OverAllState input);   // 纯业务，不感知租户/持久化
}
```

调用方按节点实现并注册；`GraphCompiler` 把它们挂到 `StateGraph` 的对应节点。人工门节点用 graph-core 的 `AsyncNodeActionWithConfig` / `InterruptableAction` 注册为可中断节点（见 §4.4）。

### 4.2 `GraphCompiler` ——【修订·A1】

**直接复用原生 `StateGraph.compile(CompileConfig)`**，不再自造编译入口。

```java
StateGraph sg = new StateGraph();
for (NodeAction a : actions) {
    sg.addNode(a.nodeId(), (AsyncNodeAction) a::apply);   // 或 AsyncNodeActionWithConfig
}
sg.addEdge("start", "gateA");
sg.addEdge("gateA", "next");
// ... 边定义由调用方 builder 提供

CompileConfig cfg = CompileConfig.builder()
        .interruptBefore("gateA", "gateB")              // 原生中断注册（W1）
        .saverConfig(SaverConfig.builder()
                .register(tenantRedisCheckpointSaver)   // 注入租户感知 saver
                .build())
        .build();
CompiledGraph cg = sg.compile(cfg);                     // 原生编译
```

- 复用 `HybridRetrievalWorkflow.java:43-60` 的 StateGraph 写法；区别仅是本模块额外传入 `CompileConfig`（含 `interruptBefore` + `checkpointSaver`）。

### 4.3 `TenantRedisCheckpointSaver` ——【修订·S2 + V1】

**组合原生 `RedisSaver`，不自研。** 原生 `RedisSaver.Builder` 仅接受 `redisson()` + `stateSerializer()`，**无 namespace/prefix 参数**；其 key 由私有常量 + `RunnableConfig.threadId` 决定。因此租户隔离通过 **`threadId` 编码租户**实现（详见 A3 / §5.2），wrapper 仅做转发与 TTL 兜底。

```java
public class TenantRedisCheckpointSaver implements BaseCheckpointSaver {
    private final RedisSaver delegate;                 // 原生 RedisSaver.builder().redisson(...).stateSerializer(...).build()
    private final RedissonClient redisson;             // 共享，用于 V1 的 TTL 兜底

    private RunnableConfig withTenant(RunnableConfig rc) {
        // threadId 必须形如 "wf:{tenantId}:{instanceId}"（由 InstanceService 保证）；
        // 若 TenantContext 可用且 threadId 未编码，则在此强制注入，fail-fast 防遗漏。
        String tid = rc.threadId().orElseThrow(() -> new IllegalStateException("threadId required"));
        // 校验前缀，防止漏带租户（租户串扰红线）
        if (!tid.startsWith("wf:")) throw new IllegalStateException("threadId must be tenant-namespaced");
        return rc;
    }

    @Override public Optional<Checkpoint> get(RunnableConfig rc)          { return delegate.get(withTenant(rc)); }
    @Override public Collection<Checkpoint> list(RunnableConfig rc)       { return delegate.list(withTenant(rc)); }
    @Override public RunnableConfig put(RunnableConfig rc, Checkpoint cp) throws Exception {
        RunnableConfig w = withTenant(rc);
        RunnableConfig r = delegate.put(w, cp);
        applyTtl(w.threadId().orElseThrow(...));      // V1：原生无 TTL，显式兜底（见下）
        return r;
    }
    @Override public Tag release(RunnableConfig rc) throws Exception       { return delegate.release(withTenant(rc)); }
}
```

- **隔离保证**：`threadId` 内含 `tenantId` → 原生 `RedisSaver` 的 key 天然按租户作用域隔离；与 PG 的 schema 隔离双保险（§7）。
- **【V1·TTL 缺口】** 反编译确认原生 `RedisSaver` **无 expire/ttl 方法**，v1.0.0 的“TTL=30min 自动过期”是**未验证假设**。兜底二选一（推荐①为主、②必带）：
  1. `put` 后通过共享 `RedissonClient` 对底层结构显式 `expire(30min)` —— 需先反编译确认 `CHECKPOINT_PREFIX`/`THREAD_META_PREFIX` 等常量值（待验证项，见 §13 Q4）；
  2. **不依赖 TTL**，由 §8 / `WorkflowReconcileJob` 在 checkpoint 丢失时直接标记实例/任务 `EXPIRED`（更稳，同时解决 W2/W3）。
- **移除** v1.0.0 对 `RedisCheckpointSaver.java:27` 与 `ConditionNode` 的全部引用（仓库外代码，不可实证）。

### 4.4 中断与人工门 ——【修订·W1】

**移除手写 `InterruptGateNode` + 手动 suspend + 写 `{approved:false}`。** 全部走原生机制：

1. 在 `GraphCompiler` 中以 `interruptBefore(gateNodeId)` 注册人工门（§4.2）。
2. 门节点实现为 `InterruptableAction` / `AsyncNodeActionWithConfig`，命中时框架**原生挂起**并返回 `InterruptionMetadata`（`extends NodeOutput`）。
3. `WorkflowInstanceService.start/resume` 在 `compiledGraph.invokeAndGetResponse(init, rc)` 后**检测中断**：

```java
GraphResponse<NodeOutput> resp = cg.invokeAndGetResponse(init, rc);
NodeOutput out = resp.output();
if (out instanceof InterruptionMetadata im) {            // 原生中断标记
    String node = /* 从 im.metadata()/node 定位 gate 节点，待实现期确认具体访问器 */;
    // 落库：实例 INTERRUPTED + 建审批单（见 §4.5 / §4.6）
    instanceService.markInterrupted(instanceId, node);
    approvalService.createTask(instanceId, node, roleOf(node), im);
    return WorkflowResult.interrupted(instanceId, node, taskId);
}
return WorkflowResult.completed(instanceId, out.state());
```

4. 后续路由（如“经理批准后走下一节点”）用**普通 `ConditionNode`/边**读取 `state.approved`，而非自定义 suspend 节点。

> 说明：`GraphLifecycleListener` 亦可挂 `before/after` 钩子辅助埋点，但**中断检测以 `InterruptionMetadata` 返回值为权威来源**（接口本身无 `onInterrupt` 方法，已核实）。

### 4.5 `WorkflowInstanceService`

- `start(graphId, initState)`：`initState` 注入 `TenantContextSnapshot`（沿用 `HybridRetrievalWorkflow.java:76-77`）→ 计算 `threadId = "wf:"+tenantId+":"+instanceId` → 编译图 → `invokeAndGetResponse(init, RunnableConfig.builder().threadId(threadId).build())`；**【修订·W3】遇中断即落库 `instance.status=INTERRUPTED, interrupted_at=node, current_node=node, updated_at=now`**；返回 `{INTERRUPTED, nodeId, taskId}` 或 `{COMPLETED, result}`。
- `resume(instanceId, Map<String,Object> updates)`：`threadId` 重建 → `RunnableConfig.builder().threadId(threadId).resume().addStateUpdate(updates).build()` → `invokeAndGetResponse(OverAllState.empty(), rc)`；成功后续跑可能命中下一中断（回 `start` 的中断分支）或 COMPLETED（更新 `instance.status`）。
- **纯后端，不写会话历史**（CR 无对应会话模型，保持模块聚焦）。
- **【新增·W3】对账入口** `reconcile(instanceId)`：读 `instance`，若 `status=INTERRUPTED` 且 `saver.get(rc)` 为空（checkpoint 丢失）→ 标记 `EXPIRED`，供 `WorkflowReconcileJob` 调用。

### 4.6 `WorkflowApprovalService` ——【修订·S1 + A2 两段式】

**核心修复**：`approve` 不再“先翻 APPROVED 再 resume 且失败即死锁”，改为 **“记录决策 → 驱动 resume → 失败补偿回滚到 PENDING”**，保证可重试不 409。

```java
@Transactional
public ApproveResult approve(Long taskId, boolean decision) {
    // ① 原子条件更新：仅一个 PENDING→APPROVED 成功；其余 0 行 → 409（真正并发，正确）
    int n = mapper.atomicFlipToApproved(taskId);          // UPDATE ... SET status='APPROVED', decided_at=now WHERE id=? AND status='PENDING'
    if (n == 0) throw new ConflictException("task not pending (concurrent or already decided)");

    Task t = mapper.selectById(taskId);
    try {
        // ② 驱动 resume（终态真理源）
        instanceService.resume(t.getInstanceId(), Map.of("approved", decision));
        // resume 成功 → 实例状态由 InstanceService 更新（COMPLETED 或下一 INTERRUPTED）
        return ApproveResult.ok(t.getInstanceId());
    } catch (Exception e) {
        // ③ 补偿：resume 失败 → 回滚到 PENDING，实例维持 INTERRUPTED，可重试
        mapper.atomicRollbackToPending(taskId);           // UPDATE ... SET status='PENDING' WHERE id=? AND status='APPROVED'
        throw new ResumeFailedException("resume failed, task rolled back to PENDING for retry", e);
    }
}
```

- `reject(taskId, reason)`：同范式 → `resume(instanceId, {approved:false})`，补偿回滚同上。
- **【新增】`POST /approvals/{id}/resume-retry`**：当 `approve` 因 resume 失败回滚后，客户端可重试（再次 `approve` 亦可，因已回 PENDING）；提供显式 retry 端点便于运维。
- `listPending(role, tenantId)`：按角色 + 状态查询（租户取自 `TenantContext`）。
- `createTask(instanceId, nodeId, role, InterruptionMetadata)`：INSERT `WorkflowApprovalTask`（PENDING）。
- **与 `ToolApprovalService` 范式关系**：复用其“原子条件更新 + 租户隔离”思想，但**扩展为两段式**（审批决策 ≠ 流程续跑终点），这是 S1 修复的本质区别。

---

## 5. 数据模型

### 5.1 PG（建在**租户 schema**，由 `TenantSchemaInterceptor` 自动路由隔离）

```sql
CREATE TABLE workflow_instance (
  id            BIGINT PRIMARY KEY,
  tenant_id     BIGINT NOT NULL,
  graph_id      VARCHAR(128) NOT NULL,
  status        VARCHAR(32)  NOT NULL,   -- RUNNING / INTERRUPTED / COMPLETED / FAILED / EXPIRED  【新增 EXPIRED】
  current_node  VARCHAR(128),
  interrupted_at VARCHAR(128),
  thread_id     VARCHAR(256) NOT NULL,   -- = "wf:{tenantId}:{instanceId}"，resume 寻址键（A3）
  created_by    VARCHAR(64),
  created_at    TIMESTAMP DEFAULT now(),
  updated_at    TIMESTAMP DEFAULT now()
);

CREATE TABLE workflow_approval_task (
  id            BIGINT PRIMARY KEY,
  tenant_id     BIGINT NOT NULL,
  instance_id   BIGINT NOT NULL,
  node_id       VARCHAR(128) NOT NULL,
  approver_role VARCHAR(64) NOT NULL,
  status        VARCHAR(32) NOT NULL,   -- PENDING / APPROVED / REJECTED / EXPIRED  【新增 EXPIRED】
  payload_json  TEXT,
  decided_at    TIMESTAMP,
  created_at    TIMESTAMP DEFAULT now()
);
CREATE INDEX idx_wf_task_tenant_status ON workflow_approval_task (tenant_id, status);
CREATE INDEX idx_wf_task_instance     ON workflow_approval_task (instance_id);
CREATE INDEX idx_wf_inst_status       ON workflow_instance (tenant_id, status);   -- 【新增】对账扫描
```

> 注：`tenant_id` 列虽由 schema 隔离已保证物理隔离，仍保留列以便跨租户运维查询与审计留痕（与 CR 既有 `sys_tenant` 审计习惯一致）。

### 5.2 Redis（租户前缀隔离，非 schema）

```
Key 寻址：RunnableConfig.threadId = "wf:{tenantId}:{instanceId}"
Value   ：OverAllState 序列化（由原生 RedisSaver 的 StateSerializer 负责）
TTL     ：【V1】原生 RedisSaver 无 TTL；本期以“完成即清理 + 对账任务标记 EXPIRED”为主（不依赖自动过期），可选显式 expire 兜底（见 §4.3 / §13 Q4）
```

---

## 6. 关键流程（原生 interrupt + 两段式 resume）

```
① POST /workflow/{graphId}/start
     → 计算 instanceId + threadId="wf:{tenantId}:{instanceId}"
     → GraphCompiler 编译（interruptBefore 已注册）
     → invokeAndGetResponse(init, RunnableConfig.builder().threadId(threadId).build())
② 检测 InterruptionMetadata（原生中断）
     → instance.status=INTERRUPTED + interrupted_at/current_node（W3）
     → TenantRedisCheckpointSaver 已自动存 checkpoint（key=threadId）
     → createTask(instanceId, node, role, PENDING)
     → 返回 {status:INTERRUPTED, nodeId, taskId}
③ 审批人 GET /approvals?status=PENDING&role=manager
④ POST /approvals/{id}/approve
     → 原子 PENDING→APPROVED（并发安全，非 PENDING→409）
     → instanceService.resume(instanceId, {approved:true})
         ├ 成功 → 实例落 COMPLETED（或下一 INTERRUPTED，回②）
         └ 失败 → 补偿回滚 task→PENDING，抛 ResumeFailedException（可重试，不 409 死锁）
⑤ 续跑可能命中下一 interrupt（回到②）或 COMPLETED（更新 instance.status）
⑥ 【W2】超时对账：
     → WorkflowReconcileJob 扫描 PENDING 且 created_at 超时 → 任务 EXPIRED + 实例 EXPIRED
     → 扫描 INTERRUPTED 但 checkpoint 丢失 → 实例 EXPIRED
```

- **多步审批**（如 经理→总监）：每命中一次 `interruptBefore` 重复 ②；`instance.status` 仅在最终 COMPLETED（或某步 EXPIRED）落定。
- **与 workflow-engine 审批页差异**：本期无前端页面，仅提供 REST；前端审批 UI 由独立仓库后续接入（不在本期）。

---

## 7. 租户隔离策略（CR 安全红线）

| 层 | 机制 | 证据/来源 |
|---|---|---|
| PG 业务表 | 表建租户 schema；`TenantSchemaInterceptor` 每条 SQL 前 `SET search_path` + `SET app.tenant_id`（RLS 深度防御） | `TenantSchemaInterceptor.java:54-114` |
| Redis checkpoint | **`threadId` 编码租户**（`wf:{tenantId}:{instanceId}`）→ 原生 `RedisSaver` key 天然租户作用域；wrapper 强制校验前缀防遗漏 | 本 spec §4.3 / §5.2；原生 RedisSaver key 由 threadId 决定（反编译证实） |
| Graph 执行线程 | `TenantContextSnapshot.captureNow()` → 透传进 `initState` → 节点内 `restore()` | `HybridRetrievalWorkflow.java:76-77` |
| 审批服务 | 所有读写先取 `TenantContext.getTenantId()`，零跨租户 | 沿用 `ToolApprovalService.java:53-64` 约定 |

---

## 8. 错误处理与并发 ——【修订·S1/W2/W3】

- **resume 失败（S1 修复）**：`approve` 走两段式，`resume` 抛错时 `task` 补偿回滚到 `PENDING`、`instance` 维持 `INTERRUPTED`；重试 `approve`（或 `resume-retry`）重新驱动 resume，使用 task 上已存的决策，**不再 409 死锁**。这与 v1.0.0 “维持 PENDING 可重试” 的目标一致，但修正了其实现矛盾。
- **重复/并发审批**：原子条件更新（`WHERE status=PENDING`），仅一个 `PENDING→APPROVED` 成功，其余 409（复用 `ToolApprovalService:116-130` 范式的并发部分；注意本模块额外有补偿回滚以支撑重试）。
- **checkpoint 丢失/过期（V1/W3）**：`resume` 时 `saver.get(rc)` 为空 → 返回 410 + 提示重新 start；同时 `reconcile` 将实例/任务标 `EXPIRED`。**不依赖 RedisSaver 的 TTL**（已证实原生无 TTL）。
- **租户串扰**：`threadId` 前缀 + schema 双保险；`TenantRedisCheckpointSaver.withTenant` 强制校验 `wf:` 前缀，遗漏即 fail-fast；单测覆盖“租户A读不到租户B checkpoint”。
- **【W2】孤儿单清理**：`WorkflowReconcileJob`（`@Scheduled`，可配置间隔）扫描 `workflow_approval_task` 中 `PENDING` 且 `created_at < now - TIMEOUT`（TIMEOUT 默认 30min，与 §4.3 TTL 期望对齐）→ 批量 `EXPIRED`，并联动 `instance.status=EXPIRED`。机制不再是“待定”，而是具体可落地的对账任务。

---

## 9. 测试策略

- **单测**
  - `GraphCompiler`：`compile(CompileConfig)` 含 `interruptBefore` 正确装配（节点/边/中断点）。
  - `TenantRedisCheckpointSaver`：① 转发至原生 `RedisSaver`；② `threadId` 未带 `wf:` 前缀时 fail-fast；③ **跨租户不可见**（A 租户 threadId 读不到 B 的 checkpoint）。
  - `WorkflowApprovalService.approve` 两段式：mock `resume` 抛错 → 断言 `task` 回滚 `PENDING` 且 `instance` 仍 `INTERRUPTED`（S1 核心用例）。
- **集成（真 Redis + 真 PG 租户 schema）**
  - 全链路：`start → interrupt(InterruptionMetadata) → approve → resume → complete`。
  - 双 approve 仅一个生效（并发安全）；**resume 失败后重试 approve 成功续跑**（S1 修复验证）。
  - checkpoint 过期/丢失场景返回 410 + reconcile 标记 EXPIRED（V1/W2/W3）。
- **并发**：两个线程同时 approve 同一 task → 仅一个 `APPROVED`，另一个 409。

---

## 10. 与现有模块/文档关系

| 既有资产 | 关系 |
|---|---|
| `HybridRetrievalWorkflow`（rag 模块） | 复用其 StateGraph 写法 + `TenantContextSnapshot` 透传模式 |
| `ToolApprovalService`（agent 模块） | 复用**原子条件更新 + 租户隔离**范式；本模块为其**异步长时**补集，且扩展为**两段式**（审批决策与流程续跑解耦，S1） |
| `ReactAgent` / `RagAgentService` | 负责开放推理；本模块负责确定性审批流，边界清晰 |
| `2026-09-14-human-in-the-loop-design.md` | 既有 HITL 顶层设计；本 spec 是其“异步长时可恢复”的工程落地补强 |
| `2026-09-19-approval-gate-design.md` | 既有审批门；本 spec 的 `WorkflowApprovalService` 是其基础设施化、跨请求化 |
| `2026-09-13-hybrid-retrieval-workflow-design.md` | 既有 StateGraph 用法设计；本 spec 沿用其结论 |
| **workflow-engine 仓库** | **v1.1.0 起不再依赖**；v1.0.0 误引的 `RedisCheckpointSaver`/`ConditionNode` 已删除（S2） |

---

## 11. 风险与缓解

| 风险 | 等级 | 缓解 | 状态 |
|---|---|---|---|
| graph-core 版本漂移（CR 1.1.2.0 vs WE 1.1.2.2） | 🟡 | 统一到同一 graph-core 版本（建议 1.1.2.2 或更高 patch），避免 classpath 双 jar | 待 M5 |
| 前端审批 UI 缺失 | 🟡 | 本期仅 REST；前端独立仓库后续接入，不影响后端落地 | 已知 |
| 租户串扰（Redis key 前缀遗漏） | 🔴 | `threadId` 强制 `wf:` 前缀 + wrapper fail-fast + 单测覆盖 | ✅ 已设计（S2） |
| checkpoint TTL 内未审批导致流程卡死 | 🟡 | **V1**：不依赖原生 TTL；靠完成即清理 + `WorkflowReconcileJob` 标记 EXPIRED（W2） | ✅ 已设计 |
| 双编排范式（ReactAgent vs StateGraph）混淆 | 🟡 | 明确边界（§2）；文档标注何时用何种 | 已知 |
| **自研 Saver 重复轮子 + 引用仓库外代码** | 🔴 | 改用原生 `RedisSaver` 组合 + `threadId` 租户编码（S2/D5） | ✅ 已修复 |
| **错误恢复死锁（approve 后 resume 失败即 409）** | 🔴 | 两段式 + 补偿回滚，可重试（S1/A2） | ✅ 已修复 |
| **绕过原生中断自造 suspend 节点** | 🟡 | 改用 `interruptBefore` + `InterruptionMetadata` 检测（W1） | ✅ 已修复 |
| **中间态仅 Redis、重启不可恢复** | 🟡 | 中断即落 `instance` INTERRUPTED + 节点；reconcile 扫描（W3） | ✅ 已修复 |
| **【V2】D3 是否应改走原生 PostgresSaver** | 🟢 | PG 厂 + 租户 schema 隔离 = 天然隔离 + 无 TTL 缺口 + checkpoint 落 PG（顺带解决 W3 过程轨迹）。D3 维持 Redis（用户已确认），本条作为后续优化项，不强制 | 待评估 |

---

## 12. 实施阶段建议（细化见 writing-plans）

1. **M1 骨架**：新建 `company-rag-workflow` 模块 + pom + 自动装配；`NodeAction` + `GraphCompiler`（用原生 `CompileConfig`，内存 invoke 验证图可跑）。
2. **M2 状态**：`TenantRedisCheckpointSaver`（组合原生 `RedisSaver`）+ `WorkflowInstance` 表/实体/Mapper（含 `thread_id`/`EXPIRED`）；`start` 落实例 + 中断落 checkpoint + **落 `instance` INTERRUPTED**（W3）。
3. **M3 审批**：`WorkflowApprovalTask` 表/实体/Mapper + `WorkflowApprovalService`（**两段式 + 补偿回滚**）+ 原生 `interruptBefore` 建单全流程；`approve→resume` 全链路 + 重试验证（S1）。
4. **M4 控制器 + 测试 + 对账**：两个 Controller（含 `resume-retry`）+ 单测/集成/并发测试 + `WorkflowReconcileJob`（W2）+ 租户隔离单测。
5. **M5 收尾**：与既有 HITL/approval-gate 文档对齐、补充 README/运维说明、统一 graph-core 版本、评估 V2（PostgresSaver）是否纳入。

---

## 13. 开放问题（待实现期确认）

- Q1：`WorkflowInstance` / `WorkflowApprovalTask` 是否需要在 `public` schema 建“全局索引表”以便跨租户运维？当前设计默认纯租户 schema，依赖 `tenant_id` 列 + 运维脚本。
- Q2：graph 的“边定义”由调用方以 Java builder 提供是否足够？还是需要最小 JSON DSL（本期 YAGNI，记录待定）。
- Q3：`approver_role` 的来源与校验（是否对接 CR 既有角色体系）？本期先存字符串，校验留待接入认证时统一。
- **Q4【V1】**：原生 `RedisSaver` 底层 Redisson 结构的前缀常量（`CHECKPOINT_PREFIX` 等）具体值需反编译 `RedisSaver` 字节码确认，才能决定“显式 expire 兜底”是否可行；否则一律走对账任务（推荐）。
- **Q5【W1】**：`InterruptionMetadata` 中 gate 节点的具体访问器（如 `metadata("nodeId")` 或 builder 首参）需在实现期对照 graph-core 源码确认，本 spec 仅约定“以 `InterruptionMetadata` 返回值为中断权威来源”。
- **Q6【V2】**：是否在 M5 评估将 D3 从 Redis 切换为原生 `PostgresSaver`（租户 schema 隔离 + 无 TTL 缺口 + checkpoint 落 PG）。当前维持 Redis。

---

## 14. 实证附录（jar 反编译，v1.0.0 → v1.1.0 修订依据）

对本地 Maven 仓库 `com/alibaba/cloud/ai/spring-ai-alibaba-graph-core/1.1.2.0/spring-ai-alibaba-graph-core-1.1.2.0.jar` 反编译（`jar tf` + `javap -p`）确认：

### 14.1 关键类存在性（均存在于 1.1.2.0，非必须升 1.1.2.2）

```
com/alibaba/cloud/ai/graph/checkpoint/savers/redis/RedisSaver.class            ✅ 原生 Redis Saver
com/alibaba/cloud/ai/graph/checkpoint/savers/redis/RedisSaver$Builder.class
com/alibaba/cloud/ai/graph/checkpoint/savers/postgresql/PostgresSaver.class   ✅ 原生 PG Saver（V2 依据）
com/alibaba/cloud/ai/graph/checkpoint/BaseCheckpointSaver.class               ✅ 接口（get/put/list/release）
com/alibaba/cloud/ai/graph/action/InterruptableAction.class                   ✅ 原生中断
com/alibaba/cloud/ai/graph/action/InterruptionMetadata.class                  ✅ extends NodeOutput
com/alibaba/cloud/ai/graph/exception/SubGraphInterruptionException.class
com/alibaba/cloud/ai/graph/CompileConfig.class                                ✅ interruptsBefore/interruptsAfter/checkpointSaver()
com/alibaba/cloud/ai/graph/GraphLifecycleListener.class                       ✅ onStart/before/after/onError/onComplete
com/alibaba/cloud/ai/graph/RunnableConfig.class                               ✅ threadId/checkPointId/interruptedNodes/withResume/addStateUpdate
```

### 14.2 原生 API 签名（支撑 A1/A3/W1）

- `CompileConfig$Builder`：`interruptBefore(String...)`、`interruptsBefore(Collection<String>)`、`saverConfig(SaverConfig)`、`build()`。
- `SaverConfig`：`register(BaseCheckpointSaver)`、`get()`、`getAll()`。
- `StateGraph`：`addNode(...)`、`addEdge(...)`、`compile(CompileConfig)` ✅（A1 依据）。
- `RedisSaver$Builder`：**仅** `redisson(RedissonClient)` + `stateSerializer(StateSerializer)` + `build()` —— **无 prefix/namespace/TTL 参数**（S2/V1 依据）。
- `BaseCheckpointSaver`：`get(RunnableConfig)`、`put(RunnableConfig, Checkpoint)`、`list(RunnableConfig)`、`release(RunnableConfig)` —— 全部以 `RunnableConfig` 为键，**key 由 `threadId` 决定**（A3 依据）。
- `RunnableConfig`：`threadId()`、`checkPointId()`、`interruptedNodes`、`isInterrupted(node)`、`interruptData(node)`、`markNodeAsInterrupted(node)`、`addHumanFeedback(InterruptionMetadata)`、`withResume()`、`addStateUpdate(Map)`、`resume()` ✅（W1/A3 resume 依据）。
- `InterruptionMetadata`：`extends NodeOutput`，含 `metadata(String)` / `toolFeedbacks()`；`builder(String, OverAllState)` ✅（W1 中断检测依据）。
- `RedisSaver`：类内**无 expire/ttl/pttl 方法**（`javap -p | grep -iE "expire|ttl"` 为空）—— **V1 TTL 缺口实证**。

> 本附录使 spec 的所有框架引用均可由本仓库依赖的 jar 实证，消除 v1.0.0 “引用仓库外代码” 的缺陷（S2）。
