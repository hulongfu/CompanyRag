# CompanyRag 通用工作流基础设施设计（Workflow Infra）

- **版本**：v1.0.0（设计稿，待评审）
- **日期**：2026-10-19
- **状态**：DESIGN_APPROVED（用户已确认方向，待书面评审）
- **作者**：WorkBuddy（基于实码探查 + 用户决策）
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
| D3 | 状态存储 | **Redis + 租户 key 前缀**（复用 Redisson） |
| D4 | 审批模型 | **异步 `interruptBefore` + `resume`**（长时可恢复） |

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
  - `createRequest`（PENDING 落库，租户隔离）、`needsApproval`、`await`（调用线程内轮询）、`approve/deny`（**原子条件更新 `WHERE status=PENDING`**，幂等/防并发，`:116-130`）。
  - 仅限 agent 工具级**同步**门，阻塞调用线程，不支持跨 HTTP 请求恢复。
- **版本同源**：根 `pom.xml:77-79` 管理 `spring-ai-alibaba-graph-core` 版本 `1.1.2.0`；候选并入的 workflow-engine 用 `1.1.2.2`（同 lineage，仅 patch 差，建议统一）。
- **存储可复用**：pgVector/PostgreSQL + Redis（Redisson）已具备；`TenantSchemaInterceptor`（`company-rag-tenant/.../interceptor/TenantSchemaInterceptor.java:54-114`）以 `SET search_path` + `SET app.tenant_id` 实现 schema 隔离 + RLS 深度防御。
- **前端独立仓库**：本仓库仅 `templates/index.html`（SPA fallback），**无 `.vue`/`vite`**；可视化拖拽画布（VueFlow）在 workflow-engine 前端，本期不移植。

### 1.2 目标

为 CompanyRag 提供一套**通用、与业务解耦**的工作流底座，使任意“多步骤 + 含人工决策门 + 可能长时跨请求”的流程都能以 StateGraph 描述并被可靠执行：

- 节点/边/条件分支/人工中断的**编排能力**（复用 graph-core）
- **状态管理**：checkpoint 持久化 + 租户隔离 + 可恢复（resume）
- **异步人工门**：interrupt → 落审批单 → 审批人 approve → resume，跨 HTTP 请求
- **通用审批服务**：建单 / 列表 / 审批（并发安全）/ 拒绝

### 1.3 非目标（YAGNI，本期不做）

- VueFlow 可视化拖拽画布（前端独立仓库，另案处理）
- JSON 图定义 / 动态图（本期图由 Java 代码定义）
- 工作流版本管理、回滚、灰度
- 具体业务节点逻辑（黑盒交给调用方）

---

## 2. 架构与模块边界

```
                  ┌─────────────────────────────────────────┐
   调用方业务模块 │  注册 NodeAction 实现（黑盒业务节点）      │
                  └───────────────┬─────────────────────────┘
                                  │ 依赖
                  ┌───────────────▼─────────────────────────┐
                  │        company-rag-workflow (新)          │
                  │  GraphCompiler / CheckpointSaver /        │
                  │  InterruptGateNode / InstanceService /    │
                  │  ApprovalService / Controllers            │
                  └───┬───────────────┬───────────────┬──────┘
                      │               │               │
            ┌─────────▼──┐   ┌────────▼──────┐  ┌─────▼─────────┐
            │ graph-core │   │ Redis(Redisson)│  │ PG 租户 schema │
            │ (已有)     │   │ checkpoint     │  │ instance/task │
            └────────────┘   └────────────────┘  └───────────────┘
```

- **本模块只管流程骨架 + 状态 + 人工门**；业务节点通过 `NodeAction` 接口注入，模块不感知其逻辑。
- **与 `company-rag-agent` 边界**：`ReactAgent` 负责开放推理（ReAct 循环）；本模块负责确定性审批流。二者并存。
- **与 `ToolApprovalService` 边界**：前者服务 agent 工具级**同步**即时确认（保留）；本模块服务**异步长时**业务流程门（新增）。语义与并发范式可复用，但表与生命周期独立。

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
│   ├── GraphCompiler.java               # 组装 + 编译 StateGraph
│   ├── TenantAwareRedisCheckpointSaver.java  # Redis checkpoint + 租户前缀
│   ├── InterruptGateNode.java           # 人工门节点
│   └── NodeAction.java (interface)      # 业务节点黑盒
├── service/
│   ├── WorkflowInstanceService.java     # start / resume / status
│   └── WorkflowApprovalService.java     # createTask / listPending / approve→resume / reject
├── controller/
│   ├── WorkflowController.java          # POST start, GET status
│   └── WorkflowApprovalController.java  # GET list, POST approve/reject
└── config/
    └── WorkflowAutoConfig.java          # 装配 + Redisson + graph-core bean
```

---

## 4. 核心组件设计

### 4.1 `NodeAction`（业务节点黑盒）

```java
public interface NodeAction {
    String nodeId();
    OverAllState apply(OverAllState input);   // 纯业务，不感知租户/持久化
}
```

调用方按节点实现并注册；`GraphCompiler` 把它们挂到 `StateGraph` 的对应节点。

### 4.2 `GraphCompiler`

- 输入：`List<NodeAction>` + `Set<String> interruptBeforeNodes` + 边定义（可由调用方以 builder 提供）。
- 行为：构造 `StateGraph` → `addNode` / `addEdge` → `compile(interruptBefore, checkpointSaver)`。
- 复用 `HybridRetrievalWorkflow.java:43-60` 的 StateGraph 写法。

### 4.3 `TenantAwareRedisCheckpointSaver`

- 移植 workflow-engine `RedisCheckpointSaver` 逻辑（TTL=30min，对应 `RedisCheckpointSaver.java:27` `TTL_MINUTES=30`）。
- **新增**：所有 key 强制前缀 `wf:ck:{tenantId}:{instanceId}`，`tenantId` 取自 `TenantContext.getTenantId()`。
- 隔离保证：A 租户无法读到 B 租户的 key（前缀物理隔离）；与 PG 的 schema 隔离双保险。

### 4.4 `InterruptGateNode`

- 命中即 suspend，并在 `initState` 写入 `{approved:false}` 初始态（供后续 ConditionNode/路由读取）。
- 由 `WorkflowInstanceService` 在 suspend 后落审批单（见 §6 流程②）。
- 路由判定沿用图引擎既有 SpEL/state-key 机制（参考 workflow-engine `ConditionNode` 读 `state.approved`）。

### 4.5 `WorkflowInstanceService`

- `start(graphId, initState)`：`initState` 注入 `TenantContextSnapshot`（沿用 `HybridRetrievalWorkflow.java:76-77`）→ 编译图 → `invoke()`；遇中断返回 `{status:INTERRUPTED, nodeId, taskId}`，否则 `{status:COMPLETED, result}`。
- `resume(instanceId, Map<String,Object> updates)`：读 Redis checkpoint → `addStateUpdate(updates)`（如 `approved=true`）→ 续跑 → 更新 `instance.status`。
- **纯后端，不写会话历史**（与 workflow-engine 的 `AgentChatService` 不同，CR 无对应会话模型，保持模块聚焦）。

### 4.6 `WorkflowApprovalService`

- `createTask(instanceId, nodeId, approverRole, payload)`：INSERT `WorkflowApprovalTask`（PENDING），租户取自 `TenantContext`。
- `listPending(role, tenantId)`：按角色 + 状态查询。
- `approve(taskId, decision)`：**原子条件更新**（`WHERE id=? AND status=PENDING`，复用 `ToolApprovalService.java:116-130` 范式）；成功则调 `instanceService.resume(instanceId, {approved:true})`；非 PENDING 返回 409。
- `reject(taskId, reason)`：同上范式 → `resume(instanceId, {approved:false})`。

---

## 5. 数据模型

### 5.1 PG（建在**租户 schema**，由 `TenantSchemaInterceptor` 自动路由隔离）

```sql
CREATE TABLE workflow_instance (
  id            BIGINT PRIMARY KEY,
  tenant_id     BIGINT NOT NULL,
  graph_id      VARCHAR(128) NOT NULL,
  status        VARCHAR(32)  NOT NULL,   -- RUNNING / INTERRUPTED / COMPLETED / FAILED
  current_node  VARCHAR(128),
  interrupted_at VARCHAR(128),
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
  status        VARCHAR(32) NOT NULL,   -- PENDING / APPROVED / REJECTED
  payload_json  TEXT,
  decided_at    TIMESTAMP,
  created_at    TIMESTAMP DEFAULT now()
);
CREATE INDEX idx_wf_task_tenant_status ON workflow_approval_task (tenant_id, status);
CREATE INDEX idx_wf_task_instance     ON workflow_approval_task (instance_id);
```

> 注：`tenant_id` 列虽由 schema 隔离已保证物理隔离，仍保留列以便跨租户运维查询与审计留痕（与 CR 既有 `sys_tenant` 审计习惯一致）。

### 5.2 Redis（租户前缀隔离，非 schema）

```
Key:   wf:ck:{tenantId}:{instanceId}
Value: OverAllState 序列化 (JSON / Kryo)
TTL:   30 min（与 workflow-engine 一致）
```

---

## 6. 关键流程（异步 interrupt + resume）

```
① POST /workflow/{graphId}/start
     → GraphCompiler 编译
     → initState 注入 TenantContextSnapshot（沿用 HybridRetrievalWorkflow:76-77）
     → invoke()
② 命中 interruptBefore 节点
     → TenantAwareRedisCheckpointSaver 存 state（key=wf:ck:{tenantId}:{instanceId}）
     → WorkflowApprovalService.createTask(instanceId, nodeId, approverRole, PENDING)
     → 返回 {status:INTERRUPTED, nodeId, taskId}
③ 审批人 GET /approvals?status=PENDING&role=manager
④ POST /approvals/{id}/approve
     → 原子 WHERE status=PENDING 更新为 APPROVED（并发安全，非 PENDING → 409）
     → 读 Redis checkpoint → addStateUpdate(approved=true) → resume()
⑤ 续跑可能命中下一 interrupt（回到②）或 COMPLETED（更新 instance.status）
```

- **多步审批**（如 经理→总监）：每命中一次 interrupt 重复 ②；`instance.status` 仅在最终 COMPLETED 落定。
- **与 workflow-engine 审批页差异**：本期无前端页面，仅提供 REST；前端审批 UI 由独立仓库后续接入（不在本期）。

---

## 7. 租户隔离策略（CR 安全红线）

| 层 | 机制 | 证据/来源 |
|---|---|---|
| PG 业务表 | 表建租户 schema；`TenantSchemaInterceptor` 每条 SQL 前 `SET search_path` + `SET app.tenant_id`（RLS 深度防御） | `TenantSchemaInterceptor.java:54-114` |
| Redis checkpoint | key 强制 `wf:ck:{tenantId}:{instanceId}` 前缀 | 本 spec §4.3 / §5.2 |
| Graph 执行线程 | `TenantContextSnapshot.captureNow()` → 透传进 `initState` → 节点内 `restore()` | `HybridRetrievalWorkflow.java:76-77` |
| 审批服务 | 所有读写先取 `TenantContext.getTenantId()`，零跨租户 | 沿用 `ToolApprovalService.java:53-64` 约定 |

---

## 8. 错误处理与并发

- **resume 失败**：`instance` 维持 `INTERRUPTED`，审批单维持 `PENDING`，可重试（幂等）。
- **重复审批**：原子条件更新，仅一个 `PENDING→APPROVED` 成功，其余 409（复用 `ToolApprovalService:116-130`）。
- **checkpoint 丢失/过期**（TTL 30min 内未审批）：resume 时 Redis key 不存在 → 返回 410 + 提示重新 start。
- **租户串扰**：key 前缀 + schema 双保险；单测覆盖“租户A读不到租户B checkpoint”。

---

## 9. 测试策略

- **单测**
  - `GraphCompiler` 组装/编译正确性（节点/边/interruptBefore）。
  - `TenantAwareRedisCheckpointSaver` 存读 roundtrip + **跨租户不可见**。
- **集成（真 Redis + 真 PG 租户 schema）**
  - 全链路：`start → interrupt → approve → resume → complete`。
  - 双 approve 仅一个生效（并发安全）。
  - checkpoint 过期场景返回 410。
- **并发**
  - 两个线程同时 approve 同一 task → 仅一个 `APPROVED`，另一个 409。

---

## 10. 与现有模块/文档关系

| 既有资产 | 关系 |
|---|---|
| `HybridRetrievalWorkflow`（rag 模块） | 复用其 StateGraph 写法 + `TenantContextSnapshot` 透传模式 |
| `ToolApprovalService`（agent 模块） | 复用**原子条件更新**范式；本模块为其**异步长时**补集，表/生命周期独立 |
| `ReactAgent` / `RagAgentService` | 负责开放推理；本模块负责确定性审批流，边界清晰 |
| `2026-09-14-human-in-the-loop-design.md` | 既有 HITL 顶层设计；本 spec 是其“异步长时可恢复”的工程落地补强 |
| `2026-09-19-approval-gate-design.md` | 既有审批门；本 spec 的 `WorkflowApprovalService` 是其基础设施化、跨请求化 |
| `2026-09-13-hybrid-retrieval-workflow-design.md` | 既有 StateGraph 用法设计；本 spec 沿用其结论 |

---

## 11. 风险与缓解

| 风险 | 等级 | 缓解 |
|---|---|---|
| graph-core 版本漂移（CR 1.1.2.0 vs WE 1.1.2.2） | 🟡 | 统一到同一 graph-core 版本（建议 1.1.2.2 或更高 patch），避免 classpath 双 jar |
| 前端审批 UI 缺失 | 🟡 | 本期仅 REST；前端独立仓库后续接入，不影响后端落地 |
| 租户串扰（Redis key 前缀遗漏） | 🔴 | 单测覆盖 + saver 构造时强制校验 tenantId 非空，否则抛错（fail-fast） |
| checkpoint TTL 内未审批导致流程卡死 | 🟡 | 返回 410 + 提示重新 start；后续可加超时自动拒绝（参考 `ToolApprovalService` 超时收敛） |
| 双编排范式（ReactAgent vs StateGraph）混淆 | 🟡 | 明确边界（§2）；文档标注何时用何种 |

---

## 12. 实施阶段建议（细化见 writing-plans）

1. **M1 骨架**：新建 `company-rag-workflow` 模块 + pom + 自动装配；`NodeAction` + `GraphCompiler`（仅内存 invoke，验证图可跑）。
2. **M2 状态**：`TenantAwareRedisCheckpointSaver` + `WorkflowInstance` 表/实体/Mapper；`start` 落实例 + interrupt 落 checkpoint。
3. **M3 审批**：`WorkflowApprovalTask` 表/实体/Mapper + `WorkflowApprovalService`（原子更新范式）+ `InterruptGateNode`；`approve→resume` 全链路。
4. **M4 控制器 + 测试**：两个 Controller + 单测/集成/并发测试；租户隔离单测。
5. **M5 收尾**：与既有 HITL/approval-gate 文档对齐、补充 README/运维说明、统一 graph-core 版本。

---

## 13. 开放问题（待实现期确认，不影响设计方向）

- Q1：`WorkflowInstance` / `WorkflowApprovalTask` 是否需要在 `public` schema 建“全局索引表”以便跨租户运维？当前设计默认纯租户 schema，依赖 `tenant_id` 列 + 运维脚本。
- Q2：graph 的“边定义”由调用方以 Java builder 提供是否足够？还是需要最小 JSON DSL（本期 YAGNI，记录待定）。
- Q3：`approver_role` 的来源与校验（是否对接 CR 既有角色体系）？本期先存字符串，校验留待接入认证时统一。
