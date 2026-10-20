# CompanyRag 通用工作流基础设施设计（Workflow Infra）

- **版本**：v1.7.1（v1.7.0 复核期修正之上再订正：测试基建归因以实证为准 + 单类隔离 + 模块 argLine 覆盖纠偏）
- **日期**：2026-10-20（v1.7.1 复验增补）
- **状态**：DESIGN_VERIFIED（已采纳 PostgresSaver 路线 + 解决 S1' + 关闭 Q4/Q6 + **修复 R1** + **M1–M4 已实现、含跨租户红线** + **遗留三项闭环（v1.7.0）**；实现期修正：saver 按 (graphId,tenantId) 分实例隔离 MemorySaver 内存缓存、initTable 参数顺序、invokeAndGetOutput 中断检测；复核期修正：workflow 模块补齐 mockito subclass 基建配置 + 单类隔离 TableInfo + 模块 argLine 覆盖纠偏，21/21 全绿成立（§16.7））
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
| D3 | 状态存储 | **原生 `PostgresSaver` + 租户 schema 建表**（v1.2.0 采纳原 V2：CR 是 PG 厂、schema 隔离与 §7 安全模型完全同构，消解 TTL 兜底/丢失对账/手工恢复大半复杂度） |
| D4 | 审批模型 | **异步 `interruptBefore` + `resume`**（长时可恢复） |
| D5 | 框架能力来源 | **全部复用原生 graph-core 能力**，不自研 checkpoint saver / 不引用本仓库外代码（评审 S2 结论） |
| D6 | 租户隔离实现 | **`TenantAwarePostgresSaver` 继承原生 `PostgresSaver` 并覆写 `getConnection()`** 返回 `TenantAwareDataSource`（CR Hikari + 按 `TenantContext` 设 `search_path`+`app.tenant_id`）；因 `PostgresSaver` 走原生 JDBC、**不经过 MyBatis `TenantSchemaInterceptor`**，且 Builder **无 `datasource` setter**（R1），隔离只能由子类覆写连接获取实现（见 V3/R1） |

> v1.3.0 → v1.4.0：用户确认 R1 修复正确（构造绕过 `Builder.build()`、`createTables(false)`、建表统一走 `ensureTablesForCurrentTenant` 已覆盖）；补充两处非阻塞实现级细节——① §4.3.2/§13 Q7 多实例并发建表 `SQLException` 已存在即忽略容错；② §13 Q9 将 `approve→resume` 的事务边界一致性列为 writing-plans 显式验证项（resume 半写入态靠 checkpoint 幂等重写覆盖）。
>
> v1.4.0 → v1.5.0：用户拍板表达"真正 OK"后，评审补充了 R1 方案的最后一个启动期隐患——`PostgresSaver(Builder)` 构造器无条件调 `getConnection()`（fail-fast），故 saver 必须**惰性构造**（§4.5「R1·构造时机」）；并新增 §12 M2 **探针测试当场复验运行期 jar（根 pom 锁 1.1.2.0）的 `getConnection()` 确为虚方法**，新增 §13 Q10。
>
> v1.2.0 修订依据：用户推荐切原生 `PostgresSaver`（消解 TTL 兜底/EXPIRED/手工恢复复杂度，与 §7 同构）；要求补“跨租户 checkpoint 互不可见”安全红线集成测试；补 S1'（start/resume 须用同一 saver）；关闭 Q4（Redis 前缀反编译不再必要）。v1.3.0 修订依据：用户证伪 v1.2.0 的“经 Builder.datasource() 注入代理”假设（R1，实码确认两个版本均无 setter、build() 自建 PGSimpleDataSource），改为**子类覆写 getConnection()** 注入租户路由。详见 §14 实证附录与各处 `【修订】` 标注。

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
- **版本同源**：根 `pom.xml:36` 管理 `spring-ai-alibaba.version=1.1.2.0`，`:77-78` 显式锁定 `graph-core=1.1.2.0`（全仓库无 1.1.2.2 覆盖，运行期真实 jar 即 1.1.2.0）。
- **【修订·实证】原生能力已齐备，无需自研/外引**：对 `spring-ai-alibaba-graph-core-1.1.2.0.jar` 反编译确认（见 §14）：
  - `checkpoint/savers/redis/RedisSaver` —— 原生 Redis checkpoint saver 已存在（v1.0.0 误称“移植 workflow-engine 的 RedisCheckpointSaver”并引用其 `:27`/`ConditionNode`，属无效引用，已删除）。
  - `checkpoint/savers/postgresql/PostgresSaver` —— **原生 PG Saver（v1.2.0 选定路线；v1.3.0 经 javap 复核其 Builder 无 `datasource` setter、build() 自建 PGSimpleDataSource，故改用子类覆写 `getConnection()` 注入租户路由，见 §4.3 R1）**。
  - `action/InterruptableAction`、`action/InterruptionMetadata`、`exception/SubGraphInterruptionException` —— **原生中断语义已存在**。
  - `CompileConfig.interruptBefore(String...)` / `interruptsBefore(Collection)` / `checkpointSaver()` —— **原生中断注册 + checkpoint 装配是一等公民**。
  - `GraphLifecycleListener`（onStart/before/after/onError/onComplete）—— **原生生命周期钩子**。
- **存储可复用**：pgVector/PostgreSQL（Hikari DataSource）+ Redis（Redisson）已具备；`TenantSchemaInterceptor`（`company-rag-tenant/.../interceptor/TenantSchemaInterceptor.java:54-114`）以 `SET search_path` + `SET app.tenant_id` 实现 schema 隔离 + RLS 深度防御（**MyBatis 层**，注意 V3）。
- **前端独立仓库**：本仓库仅 `templates/index.html`（SPA fallback），**无 `.vue`/`vite`**；可视化拖拽画布（VueFlow）在 workflow-engine 前端，本期不移植。

### 1.2 目标

为 CompanyRag 提供一套**通用、与业务解耦**的工作流底座，使任意“多步骤 + 含人工决策门 + 可能长时跨请求”的流程都能以 StateGraph 描述并被可靠执行：

- 节点/边/条件分支/人工中断的**编排能力**（复用 graph-core 原生 API）
- **状态管理**：checkpoint 持久化（PG）+ 租户隔离（schema）+ 可恢复（resume）
- **异步人工门**：`interruptBefore` → 检测中断 → 落审批单 → 审批人 approve → resume，跨 HTTP 请求
- **通用审批服务**：建单 / 列表 / 审批（并发安全 + 可重试恢复）/ 拒绝

### 1.3 非目标（YAGNI，本期不做）

- VueFlow 可视化拖拽画布（前端独立仓库，另案处理）
- JSON 图定义 / 动态图（本期图由 Java 代码定义）
- 工作流版本管理、回滚、灰度
- 具体业务节点逻辑（黑盒交给调用方）
- ❌ 自研 checkpoint saver（原生 `PostgresSaver` 组合+继承复用即可，见 D5；R1 修复后通过覆写 `getConnection()` 而非自研）
- ❌ 手写 `InterruptGateNode` + 手动 suspend（改用原生 `interruptBefore` + `InterruptionMetadata` 检测，见 W1）
- ❌ 依赖 Redis 做 checkpoint（v1.2.0 改为 PG，见 D3/V2）

---

## 2. 架构与模块边界

```
                  ┌─────────────────────────────────────────┐
   调用方业务模块 │  注册 NodeAction 实现（黑盒业务节点）      │
                  └───────────────┬─────────────────────────┘
                                  │ 依赖
                  ┌───────────────▼─────────────────────────┐
                  │        company-rag-workflow (新)          │
                  │  GraphCompiler / TenantAwarePostgresSaver │
                  │  (继承原生 PostgresSaver+覆写getConnection)│
                  │  / InstanceService / ApprovalService /    │
                  │  Controllers                             │
                  └───┬───────────────┬───────────────┬──────┘
                      │               │               │
            ┌─────────▼──┐   ┌────────▼──────┐  ┌─────▼─────────┐
            │ graph-core │   │ PG 租户 schema │  │ TenantAware   │
            │ (原生能力) │   │ checkpoint+    │  │ DataSource    │
            │            │   │ instance/task │  │ (search_path) │
            └────────────┘   └──────────────┘  └───────────────┘
```

- **本模块只管流程骨架 + 状态 + 人工门**；业务节点通过 `NodeAction` 接口注入，模块不感知其逻辑。
- **与 `company-rag-agent` 边界**：`ReactAgent` 负责开放推理（ReAct 循环）；本模块负责确定性审批流。二者并存。
- **与 `ToolApprovalService` 边界**：前者服务 agent 工具级**同步**即时确认（保留）；本模块服务**异步长时**业务流程门（新增）。语义与并发范式可复用，但表与生命周期独立。
- **【修订·D3/D6】** checkpoint 落 PG 租户 schema；隔离由 `TenantAwarePostgresSaver` 覆写 `getConnection()` + `TenantAwareDataSource` 代理提供（因 `PostgresSaver` 走原生 JDBC、Builder 无 `datasource` setter，见 V3/R1）。不再依赖 Redis 做 checkpoint。

---

## 3. 模块结构与职责

```
company-rag-workflow/
├── pom.xml                      # 依赖 graph-core / tenant / mybatis-plus（复用 CR 既有 PG DataSource）
├── domain/
│   ├── model/
│   │   ├── WorkflowInstance.java        # 流程实例（PG，租户 schema）
│   │   └── WorkflowApprovalTask.java    # 审批任务（PG，租户 schema）
│   └── repository/
│       ├── WorkflowInstanceMapper.java
│       └── WorkflowApprovalTaskMapper.java
├── engine/
│   ├── GraphCompiler.java               # 组装 StateGraph + 原生 CompileConfig（A1）；图定义缓存为单例（S1'）
│   ├── TenantAwarePostgresSaver.java    # 【修订·D3/V2/R1】继承原生 PostgresSaver，覆写 getConnection() 注入租户路由
│   ├── TenantAwareDataSource.java       # 【新增·D6/V3】DataSource 代理，getConnection() 设 search_path+app.tenant_id
│   └── NodeAction.java (interface)      # 业务节点黑盒
├── service/
│   ├── WorkflowInstanceService.java     # start / 中断落库 / resume / 状态
│   └── WorkflowApprovalService.java     # createTask / listPending / approve→resume / reject（两段式，见 S1）
├── controller/
│   ├── WorkflowController.java          # POST start, GET status
│   └── WorkflowApprovalController.java  # GET list, POST approve/reject, POST resume-retry
├── scheduler/
│   └── WorkflowReconcileJob.java        # 【保留·W2】仅处理"审批人长期不处理"的孤儿 PENDING 单（不再含 checkpoint 丢失）
└── config/
    └── WorkflowAutoConfig.java          # 装配 DataSource 代理 + PostgresSaver 子类 + graph-core bean
```

> **【修订】** 移除 v1.0.0 的 `InterruptGateNode`（手写 suspend + 写 `{approved:false}`）与 v1.1.0 的 `TenantRedisCheckpointSaver`（Redis 路线）。中断完全由原生 `interruptBefore` + `InterruptionMetadata` 检测驱动（W1）；checkpoint 由原生 `PostgresSaver` 落 PG 租户 schema（D3），隔离经子类覆写 `getConnection()` 实现（R1）。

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

### 4.2 `GraphCompiler` ——【修订·A1 + S1'】

**直接复用原生 `StateGraph.compile(CompileConfig)`**，不再自造编译入口。**图定义为单例并缓存**（每个 `graphId` 对应一个 `CompiledGraph`），以保证 `start` 与 `resume` 复用同一编译产物（见 S1'）。

```java
// 图定义一次性编译并缓存为单例 bean
StateGraph sg = new StateGraph();
for (NodeAction a : actions) {
    sg.addNode(a.nodeId(), (AsyncNodeAction) a::apply);
}
sg.addEdge("start", "gateA");
sg.addEdge("gateA", "next");
// ... 边定义由调用方 builder 提供

CompileConfig cfg = CompileConfig.builder()
        .interruptBefore("gateA", "gateB")              // 原生中断注册（W1）
        .saverConfig(SaverConfig.builder()
                .register(tenantAwarePostgresSaver)     // 注入租户感知 PG saver（D3/R1）
                .build())
        .build();
CompiledGraph cg = sg.compile(cfg);                     // 原生编译，缓存为单例
```

- 复用 `HybridRetrievalWorkflow.java:43-60` 的 StateGraph 写法；区别仅是本模块额外传入 `CompileConfig`（含 `interruptBefore` + `checkpointSaver`）。
- **【S1'·saver 一致性约束】** start 与 resume **必须**使用同一个 `CompiledGraph` 实例（其 `CompileConfig` 内注册的 saver 恒定一致）。因图定义是静态 Java 代码（D2 范围），本设计把 `CompiledGraph` 缓存为 `graphId → CompiledGraph` 单例，从根上保证“resume 不会用不同 saver 去读 checkpoint”。**禁止**在每次 resume 时重新 `compile()` 一个未关联原 saver 的图。

### 4.3 `TenantAwarePostgresSaver`（继承原生 `PostgresSaver` + 覆写 `getConnection`）——【修订·D3 + D6 + V3 + R1】

**组合/继承原生 `PostgresSaver`，不自研。** 但 v1.2.0 的“经 `PostgresSaver$Builder.datasource(...)` 注入 `TenantAwareDataSource`”**已被实码证伪（R1）**：对 1.1.2.0 与 1.1.2.2 两个 jar 的 `javap -p` 均显示 `datasource` 仅为 `private` 字段、**无 public setter**；`build()` 字节码固定 `new org.postgresql.ds.PGSimpleDataSource()`（setDatabaseName/setUser/setPassword/setPortNumbers/setServerNames）后通过受保护构造器注入，**完全忽略任何外部 DataSource**。故隔离无法靠 Builder 注入，只能靠**覆写连接获取**。

#### 4.3.1 关键陷阱（V3 + R1）—— 原生 JDBC + 无 datasource setter

- `TenantSchemaInterceptor` 是 **MyBatis `@Intercepts`** 拦截器，只对经 MyBatis 执行的语句生效；`PostgresSaver` 用 `javax.sql.DataSource.getConnection()` 原生 JDBC，**不会触发**该拦截器。
- 且 `PostgresSaver$Builder` **无 `datasource(DataSource)` setter**（R1），`build()` 现造 `PGSimpleDataSource` 连默认库。若直接把 CR 的 Hikari DataSource 交给 `PostgresSaver`（或调 `b.build()`），checkpoint 表会落在默认 schema，租户隔离**不自动成立**且会游离于 CR 连接管理之外。
- **修复（R1）**：改用 `TenantAwarePostgresSaver extends PostgresSaver` 并**覆写 `getConnection()`**。实证依据：① `PostgresSaver.getConnection()` 为 `protected`；② 父类 `MemorySaver` 的 `get/put/list/release` 是 `final`，内部 DB 操作全部经受保护方法（`loadedCheckpoints`/`insertedCheckpoint`/`updatedCheckpoint`/`releasedCheckpoints`/`initTable`），而这些方法统一通过 `getConnection()` 取连接 → **覆写 `getConnection()` 即把全部 DB I/O 重定向到租户感知连接**；③ `PostgresSaver(Builder)` 为 `protected` 构造器 → 子类 `super(builder)` 即可构造；内部 `datasource`（PGSimpleDataSource）字段因覆写后**永不被引用，成为惰性死字段**。

#### 4.3.2 实现

```java
// 包装 CR 既有 Hikari DataSource：getConnection() 按 TenantContext 设 search_path + app.tenant_id
public class TenantAwareDataSource implements DataSource {
    private final DataSource delegate;                  // CR HikariDataSource
    @Override public Connection getConnection() throws SQLException {
        String tid = TenantContext.getTenantId();       // 线程级租户上下文
        if (tid == null) throw new IllegalStateException("tenantId required for workflow checkpoint");
        Connection c = delegate.getConnection();
        try (Statement st = c.createStatement()) {
            st.execute("SET search_path TO " + quoteSchema(tid) + "; SET app.tenant_id = '" + tid + "'");
        }
        return c;                                        // 与 TenantSchemaInterceptor.java:54-114 完全同构
    }
    // 其余 DataSource 方法转发 delegate
}

// 继承原生 PostgresSaver，仅覆写连接来源
public class TenantAwarePostgresSaver extends PostgresSaver {
    private final TenantAwareDataSource tenantDs;
    public TenantAwarePostgresSaver(PostgresSaver.Builder b, TenantAwareDataSource ds) throws SQLException {
        super(b); this.tenantDs = ds;                    // b 的 datasource 字段为 null，无妨（getConnection 被覆写）
    }
    @Override
    protected Connection getConnection() throws SQLException {
        return tenantDs.getConnection();                 // 全部 DB 操作经此 → 落当前租户 schema
    }
    public void ensureTablesForCurrentTenant(boolean dropFirst) throws Exception {
        initTable(true, dropFirst);                      // protected，经覆写的 getConnection → 在当前租户 schema 建表
    }
}
```

- **构造方式**：`PostgresSaver.Builder b = (PostgresSaver.Builder) PostgresSaver.builder().stateSerializer(ser).createTables(false);` → `new TenantAwarePostgresSaver(b, tenantDs)`。**不直接调 `b.build()`**（其返回父类实例且会造 `PGSimpleDataSource`）。
- **隔离保证**：覆写的 `getConnection()` 按 `TenantContext` 设 `search_path`+`app.tenant_id` → `PostgresSaver` 的表与行天然落在当前租户 schema，与 CR 既有 RLS 模型**完全同构**；与 `workflow_instance`/`workflow_approval_task` 业务表共用同一隔离机制。
- **【V3/R1·红线】** `TenantContext.getTenantId()` 为空时 `getConnection()` **fail-fast**，杜绝漏带租户导致跨 schema 串写。
  - **【容错 fallback】** 若实现期集成测试发现某受保护方法**直接读 `this.datasource`**（而非 `getConnection()`）导致 NPE，则降级为**完全自研 `BaseCheckpointSaver`**（按 `GraphThread`/`GraphCheckpoint` 语义自建表与 `get/put/list/release`，仍经 `TenantAwareDataSource`）—— 该降级路径仍以 §9 红线测试为唯一验收门槛，预计 B' 成立（框架 DB 访问统一走 `getConnection()`），二选一以测试通过为准。
  - **【容错·建表并发】** 多实例部署时，多个进程可能同时调用 `ensureTablesForCurrentTenant` 并发执行 `CREATE TABLE`。框架 DDL 为 `CREATE TABLE IF NOT EXISTS`（表名见 §5.2 / Q7，以 graph-core 源码为准），本身幂等；但建议在 `ensureTablesForCurrentTenant` 内对 `SQLException` 做一次“**已存在即忽略**”的容错（捕获 `SQLState=42P07` 或 message 含 `already exists`），避免启动抖动。详见 §13 Q7。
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
    String node = /* 从 im.metadata()/node 定位 gate 节点，待实现期确认具体访问器（§13 Q5） */;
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

- `start(graphId, initState)`：`initState` 注入 `TenantContextSnapshot`（沿用 `HybridRetrievalWorkflow.java:76-77`）→ 计算 `threadId = "wf:"+tenantId+":"+instanceId` → **取缓存的 `CompiledGraph`（S1'）** → `invokeAndGetResponse(init, RunnableConfig.builder().threadId(threadId).build())`；**遇中断即落库 `instance.status=INTERRUPTED, interrupted_at=node, current_node=node, updated_at=now`**；返回 `{INTERRUPTED, nodeId, taskId}` 或 `{COMPLETED, result}`。
- `resume(instanceId, Map<String,Object> updates)`：`threadId` 重建 → **取同一缓存 `CompiledGraph`（S1' 一致性保证）** → `RunnableConfig.builder().threadId(threadId).resume().addStateUpdate(updates).build()` → `invokeAndGetResponse(OverAllState.empty(), rc)`；成功后续跑可能命中下一中断（回 `start` 的中断分支）或 COMPLETED（更新 `instance.status`）。
  - **【S1'】** resume 与 start 共用缓存的 `CompiledGraph` 及其内部 saver，故 checkpoint 读写始终一致；无需、也不得为 resume 另行 `compile()`。
- **纯后端，不写会话历史**（CR 无对应会话模型，保持模块聚焦）。
- 表初始化：模块启动/租户首次启用工作流时调用 `TenantAwarePostgresSaver.ensureTablesForCurrentTenant(false)` 在当前租户 schema 建 checkpoint 表（见 §13 Q8）。
- **【R1·构造时机 · 惰性构造】**
  - **约束链（javap 实码）**：`PostgresSaver(Builder)` 构造器**无条件**调用 `initTable`（字节码 offset 29 `invokevirtual initTable`），而 `initTable` 又在方法开头**无条件**调用虚方法 `getConnection()`（offset 11 `invokevirtual getConnection`）。因 `getConnection()` 被覆写为 `TenantAwareDataSource`，而后者在 `TenantContext.getTenantId()==null` 时 **fail-fast**（§4.3 红线）——**因此 `TenantAwarePostgresSaver` 绝不能在没有租户上下文的启动装配期 `super(b)` 构造，否则应用启动即抛 `IllegalStateException`**；`createTables(false)` 并无法避免（`initTable` 取连接是硬性的）。
  - **方案 A（本设计采纳，推荐）**：**惰性构造**——模块/`GraphCompiler` 只持有 saver 的**懒引用**，首个 `start`（或首个 `ensureTablesForCurrentTenant`，此时线程已有 `TenantContext`）时才执行 `TenantAwarePostgresSaver` 的实际构造（`super(b)`）并 compile 图。因 `CompiledGraph` 在 compile 时就 attach saver（§4.2 `SaverConfig.register`），故**惰性构造必须发生在 compile 之前**，与 S1'（图定义单例缓存）时序衔接；compile 后 saver 立即固化，后续 resume 复用同一编译产物及内部 saver（S1' 一致性不变）。
  - **方案 B（否决）**：`TenantAwareDataSource.getConnection()` 在无租户上下文时连"元 schema"建全局表以迁就启动期构造——破坏 fail-fast 红线、引入跨租户污染风险，**不采用**。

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

### 5.1 PG 业务表（建在**租户 schema**，由 `TenantSchemaInterceptor` + `TenantAwareDataSource` 自动路由隔离）

```sql
CREATE TABLE workflow_instance (
  id            BIGINT PRIMARY KEY,
  tenant_id     BIGINT NOT NULL,
  graph_id      VARCHAR(128) NOT NULL,
  status        VARCHAR(32)  NOT NULL,   -- RUNNING / INTERRUPTED / COMPLETED / FAILED / EXPIRED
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
  status        VARCHAR(32) NOT NULL,   -- PENDING / APPROVED / REJECTED / EXPIRED
  payload_json  TEXT,
  decided_at    TIMESTAMP,
  created_at    TIMESTAMP DEFAULT now()
);
CREATE INDEX idx_wf_task_tenant_status ON workflow_approval_task (tenant_id, status);
CREATE INDEX idx_wf_task_instance     ON workflow_approval_task (instance_id);
CREATE INDEX idx_wf_inst_status       ON workflow_instance (tenant_id, status);
```

> 注：`tenant_id` 列虽由 schema 隔离已保证物理隔离，仍保留列以便跨租户运维查询与审计留痕（与 CR 既有 `sys_tenant` 审计习惯一致）。

### 5.2 PG Checkpoint 表（原生 `PostgresSaver`，**租户 schema**）

- **不再使用 Redis**（D3/V2）。checkpoint 由原生 `PostgresSaver` 持久化到 PG。
- **表名由 `PostgresSaver` 定义并自建**（如 `GraphThread` / `GraphCheckpoint` 之类，具体以实现为准），**无需本模块管理**；通过 `ensureTablesForCurrentTenant(false)` / `initTable` 在当前租户 schema 内建表（见 §4.3 / §13 Q7）。表名未 schema-qualified，故**落点完全取决于 `getConnection()` 的 `search_path`**（这正是 R1 覆写方案生效的关键）。
- **寻址键**：`RunnableConfig.threadId = "wf:{tenantId}:{instanceId}"`；因 `TenantAwareDataSource` 在连接级设 `search_path`，同一 `threadId` 在不同租户上下文指向各自 schema 内的行，**天然隔离**。
- **无 TTL / 无自动过期**：PG 行持久存在，完成/终止时由本模块显式清理（见 §8），或随租户 schema 生命周期管理；不再需要“TTL 兜底 + 丢失对账”（V1 已消解）。

---

## 6. 关键流程（原生 interrupt + 两段式 resume + PG checkpoint）

```
① POST /workflow/{graphId}/start
     → 计算 instanceId + threadId="wf:{tenantId}:{instanceId}"
     → 取缓存 CompiledGraph（interruptBefore 已注册，saver 已绑定，S1'）
     → invokeAndGetResponse(init, RunnableConfig.builder().threadId(threadId).build())
② 检测 InterruptionMetadata（原生中断）
     → instance.status=INTERRUPTED + interrupted_at/current_node（业务态落库）
     → PostgresSaver 已自动存 checkpoint（key=threadId，落当前租户 schema，经覆写 getConnection）
     → createTask(instanceId, node, role, PENDING)
     → 返回 {status:INTERRUPTED, nodeId, taskId}
③ 审批人 GET /approvals?status=PENDING&role=manager
④ POST /approvals/{id}/approve
     → 原子 PENDING→APPROVED（并发安全，非 PENDING→409）
     → instanceService.resume(instanceId, {approved:true})  ← 同一缓存 CompiledGraph
         ├ 成功 → 实例落 COMPLETED（或下一 INTERRUPTED，回②）
         └ 失败 → 补偿回滚 task→PENDING，抛 ResumeFailedException（可重试，不 409 死锁）
⑤ 续跑可能命中下一 interrupt（回到②）或 COMPLETED（更新 instance.status）
⑥ 【W2·仅孤儿单】超时对账：
     → WorkflowReconcileJob 扫描 PENDING 且 created_at 超时（审批人长期不处理）→ 任务 EXPIRED + 实例 EXPIRED
     → 不再含"checkpoint 丢失"分支（PG 行持久，不会随机丢失）
```

- **多步审批**（如 经理→总监）：每命中一次 `interruptBefore` 重复 ②；`instance.status` 仅在最终 COMPLETED（或某步 EXPIRED）落定。
- **与 workflow-engine 审批页差异**：本期无前端页面，仅提供 REST；前端审批 UI 由独立仓库后续接入（不在本期）。

---

## 7. 租户隔离策略（CR 安全红线）

| 层 | 机制 | 证据/来源 |
|---|---|---|
| PG 业务表 | 表建租户 schema；`TenantSchemaInterceptor` 每条 MyBatis SQL 前 `SET search_path` + `SET app.tenant_id` | `TenantSchemaInterceptor.java:54-114` |
| PG checkpoint | **`TenantAwarePostgresSaver` 覆写 `getConnection()` 返回 `TenantAwareDataSource`（按 `TenantContext` 设 `search_path`+`app.tenant_id`）**（与原生 MyBatis 拦截器**完全同构**的安全模型）→ `PostgresSaver` 的全部 DB I/O 经覆写连接落在当前租户 schema；空租户 **fail-fast** | 本 spec §4.3 / §5.2；**V3/R1**：`PostgresSaver` 走原生 JDBC 且 Builder 无 `datasource` setter，隔离只能由子类覆写 `getConnection()` 强制 |
| Graph 执行线程 | `TenantContextSnapshot.captureNow()` → 透传进 `initState` → 节点内 `restore()` | `HybridRetrievalWorkflow.java:76-77` |
| 审批服务 | 所有读写先取 `TenantContext.getTenantId()`，零跨租户 | 沿用 `ToolApprovalService.java:53-64` 约定 |

> **安全红线验收**：见 §9「跨租户 checkpoint 互不可见」集成测试——以租户 B 的上下文读取租户 A 的 `threadId`，断言读不到（PG 层 search_path 隔离），与现有 `vector_store` RLS 教训一致。R1 修复后该测试前提成立。

---

## 8. 错误处理与并发 ——【修订·S1/W2/W3 + D3/V2】

- **resume 失败（S1 修复）**：`approve` 走两段式，`resume` 抛错时 `task` 补偿回滚到 `PENDING`、`instance` 维持 `INTERRUPTED`；重试 `approve`（或 `resume-retry`）重新驱动 resume，使用 task 上已存的决策，**不再 409 死锁**。这与 v1.0.0 “维持 PENDING 可重试” 的目标一致，但修正了其实现矛盾。
- **重复/并发审批**：原子条件更新（`WHERE status=PENDING`），仅一个 `PENDING→APPROVED` 成功，其余 409（复用 `ToolApprovalService:116-130` 范式的并发部分；注意本模块额外有补偿回滚以支撑重试）。
- **checkpoint 持久化（D3/V2 已消解原 V1 风险）**：PG 行持久存在，**不依赖任何 TTL**，也不存在“Redis 过期导致 checkpoint 丢失”场景；完成/终止时显式清理对应 checkpoint 行即可。
- **重启恢复（W3 简化）**：checkpoint 与业务表同库同 schema，`instance.status=INTERRUPTED` 落库后，进程重启可直接读 PG `workflow_instance` + `PostgresSaver` 行恢复续跑，**不再需要“扫描 Redis 丢失”的对账**。对账任务仅保留“孤儿审批单超时”（W2）。
- **孤儿审批单（W2）**：`WorkflowReconcileJob`（`@Scheduled`）扫描 `workflow_approval_task` 中 `PENDING` 且 `created_at < now - TIMEOUT`（默认如 24h，业务可配）→ 批量 `EXPIRED`，联动 `instance.status=EXPIRED`。这是“审批人长期不处理”的唯一残留复杂度，无法被 PG 路线消解。
- **租户串扰（V3/R1 红线）**：`TenantAwareDataSource.getConnection()` 强制设 `search_path`+`app.tenant_id`，空租户 fail-fast；单测覆盖“租户A读不到租户B checkpoint”（§9）。

---

## 9. 测试策略

- **单测**
  - `GraphCompiler`：`compile(CompileConfig)` 含 `interruptBefore` 正确装配（节点/边/中断点）；图定义缓存为单例（S1'）。
  - `TenantAwareDataSource`：`getConnection()` 对空 `TenantContext` fail-fast（V3/R1 红线）。
  - `TenantAwarePostgresSaver`：覆写 `getConnection()` 生效（put/get 经租户连接，落点正确）；**fallback 验证**——若个别方法直读 `this.datasource` 则触发自研路径（R1）。
  - `WorkflowApprovalService.approve` 两段式：mock `resume` 抛错 → 断言 `task` 回滚 `PENDING` 且 `instance` 仍 `INTERRUPTED`（S1 核心用例）。
- **集成（真 PG 租户 schema，真 DataSource 代理）**
  - 全链路：`start → interrupt(InterruptionMetadata) → approve → resume → complete`。
  - 双 approve 仅一个生效（并发安全）；**resume 失败后重试 approve 成功续跑**（S1 修复验证）。
  - 重启恢复：kill 实例进程 → 重启 → 读 PG 恢复 INTERRUPTED 实例并 resume 成功（W3 简化验证）。
  - **🔴 跨租户 checkpoint 互不可见（安全红线验收项，R1 修复后前提成立）**：
    ```java
    // 租户 A 写入 checkpoint
    TenantContext.set(tenantA);
    String tidA = "wf:" + tenantA + ":inst1";
    saver.put(RunnableConfig.builder().threadId(tidA).build(), cpA);
    // 租户 B 以 A 的 threadId 读取 —— 必须读不到（search_path 指向 B 的 schema，行不存在）
    TenantContext.set(tenantB);
    Optional<Checkpoint> got = saver.get(RunnableConfig.builder().threadId(tidA).build());
    assertThat(got).isEmpty();
    ```
    本测试与现有 `vector_store` RLS 教训一致，作为租户隔离的强制验收门槛；**同时验证 R1 覆写方案确实生效**（若 `getConnection()` 未接管，A 的行会落在默认 schema，B 反而可能读到或污染）。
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
| **workflow-engine 仓库** | 自 v1.1.0 起不再依赖；v1.0.0 误引的 `RedisCheckpointSaver`/`ConditionNode` 已删除（S2） |

---

## 11. 风险与缓解

| 风险 | 等级 | 缓解 | 状态 |
|---|---|---|---|
| graph-core 版本漂移（CR 1.1.2.0 vs WE 1.1.2.2） | 🟡 | 统一到同一 graph-core 版本（建议 1.1.2.2 或更高 patch），避免 classpath 双 jar | 待 M5 |
| 前端审批 UI 缺失 | 🟡 | 本期仅 REST；前端独立仓库后续接入，不影响后端落地 | 已知 |
| **R1（新·实码证伪）`PostgresSaver$Builder` 无 `datasource` setter、`build()` 字节码固定 `new PGSimpleDataSource()`** → v1.2.0“经 Builder 注入代理”假设不成立，隔离会落默认 schema、跨租户互见 | 🔴 | 改为 `TenantAwarePostgresSaver` **继承 + 覆写 `getConnection()`** 注入租户路由（见 V3 同条/§4.3） | ✅ 已修复 |
| 租户串扰（checkpoint 跨 schema） | 🔴 | **V3/R1**：`TenantAwarePostgresSaver` 覆写 `getConnection()` 强制 `search_path`+`app.tenant_id`，空租户 fail-fast；单测覆盖跨租户不可见（§9 红线） | ✅ 已设计 |
| 双编排范式（ReactAgent vs StateGraph）混淆 | 🟡 | 明确边界（§2）；文档标注何时用何种 | 已知 |
| 自研 Saver 重复轮子 + 引用仓库外代码 | 🔴 | 改用原生 `PostgresSaver` 组合+继承（覆写 getConnection）、租户 DataSource 代理（S2/D5/D3） | ✅ 已修复 |
| 错误恢复死锁（approve 后 resume 失败即 409） | 🔴 | 两段式 + 补偿回滚，可重试（S1/A2） | ✅ 已修复 |
| 绕过原生中断自造 suspend 节点 | 🟡 | 改用 `interruptBefore` + `InterruptionMetadata` 检测（W1） | ✅ 已修复 |
| 中间态仅 Redis、重启不可恢复 | 🟡 | checkpoint 落 PG 同 schema，中断即落 `instance` INTERRUPTED，重启直接读 PG 恢复（W3，已简化） | ✅ 已修复 |
| **V3·PostgresSaver 走原生 JDBC 不经过 MyBatis 拦截器 + Builder 无 datasource setter（R1）** | 🔴 | 改为 `TenantAwarePostgresSaver` **继承并覆写 `getConnection()`** 返回 `TenantAwareDataSource`；内部 PGSimpleDataSource 字段因覆写而惰性无效；若个别受保护方法直读 `this.datasource` 则降级为自研 `BaseCheckpointSaver`（§4.3 fallback） | ✅ 已识别并修复（B'） |
| checkpoint TTL 内未审批导致流程卡死 | 🟢 | **已消解**：PG 无 TTL；仅残留“审批人长期不处理”的孤儿单超时（W2） | ✅ 已消解 |
| 每租户 checkpoint 表建表时机 | 🟡 | `ensureTablesForCurrentTenant` 在租户启用工作流时调用（见 §13 Q8） | 待定 |

---

## 12. 实施阶段建议（细化见 writing-plans）

1. **M1 骨架**：新建 `company-rag-workflow` 模块 + pom + 自动装配；`NodeAction` + `GraphCompiler`（用原生 `CompileConfig`，内存 invoke 验证图可跑）；图定义单例缓存（S1'）。
2. **M2 状态**：`TenantAwareDataSource`（包装 CR Hikari + search_path）+ `TenantAwarePostgresSaver`（**继承原生 `PostgresSaver` 并覆写 `getConnection()`**，R1 修复）+ `WorkflowInstance` 表/实体/Mapper（含 `thread_id`）；`start` 落实例 + 中断落 checkpoint（PG 租户 schema）+ 落 `instance` INTERRUPTED；`ensureTablesForCurrentTenant` 在当前租户 schema 建表；**M2 验收门槛：§9 跨租户不可见红线测试 + getConnection 覆写生效验证**。
   - **【R1·M2 探针测试 · 当场复验运行期 jar】**：因根 pom 锁定 `graph-core 1.1.2.0`（`pom.xml:36/:77-78`），而上述 `PostgresSaver` 构造器/`getConnection()`/`MemorySaver` final 化等字节码结论系本机 1.1.2.2 jar 实证（§14 标注两版本已比对一致，但运行期真实 jar 为 1.1.2.0）——**M2 必须以运行期 1.1.2.0 的 `javap -p`/`-c` 或等价反射探针，当场复核三件事**：① `PostgresSaver.getConnection()` 为 `protected` 且内部所有 DB 方法经**虚调用**（`invokevirtual`）走它；② `MemorySaver` 的 `get/put/list/release` 为 `final`；③ `PostgresSaver(Builder)` 构造器无条件调 `initTable`、`initTable` 开头无条件调 `getConnection()`（支撑 §4.5 惰性构造理由）。探针通过方可进入 M3。
3. **M3 审批**：`WorkflowApprovalTask` 表/实体/Mapper + `WorkflowApprovalService`（**两段式 + 补偿回滚**）+ 原生 `interruptBefore` 建单全流程；`approve→resume` 全链路 + 重试验证（S1）。
4. **M4 控制器 + 测试 + 对账 + 红线**：两个 Controller（含 `resume-retry`）+ 单测/集成/并发测试 + **跨租户 checkpoint 不可见红线测试** + `WorkflowReconcileJob`（仅孤儿单，W2）。
5. **M5 收尾**：与既有 HITL/approval-gate 文档对齐、补充 README/运维说明、统一 graph-core 版本、确认每租户建表时机策略（Q8）。

---

## 13. 开放问题（待实现期确认）

- Q1：`WorkflowInstance` / `WorkflowApprovalTask` 是否需要在 `public` schema 建“全局索引表”以便跨租户运维？当前设计默认纯租户 schema，依赖 `tenant_id` 列 + 运维脚本。
- Q2：graph 的“边定义”由调用方以 Java builder 提供是否足够？还是需要最小 JSON DSL（本期 YAGNI，记录待定）。
- Q3：`approver_role` 的来源与校验（是否对接 CR 既有角色体系）？本期先存字符串，校验留待接入认证时统一。
- **Q4【已关闭·V1】**：原生 `RedisSaver` 底层 Redisson 结构前缀常量反编译——**切 PG 后不再必要，关闭**。
- **Q5【W1 · 已闭合 v1.6.0】**：`InterruptionMetadata` 中 gate 节点的具体访问器（如 `metadata("nodeId")` 或 builder 首参）需在实现期对照 graph-core 源码确认，本 spec 仅约定“以 `InterruptionMetadata` 返回值为中断权威来源”。
- **Q6【已采纳·V2】**：是否在 M5 评估将 D3 从 Redis 切换为原生 `PostgresSaver`——**v1.2.0 已采纳，关闭**。
- **Q7【impl】**：`PostgresSaver.initTable(boolean, boolean)`（受保护，经 `TenantAwarePostgresSaver.ensureTablesForCurrentTenant` 调用）的参数语义（`createIfNotExists` / `dropFirst` 顺序）与自建 checkpoint 表的具体表名（`GraphThread`/`GraphCheckpoint` 之类，以 graph-core 源码为准），需在实现期核对；本 spec 以 `initTable(true, false)` 示意在当前租户 schema 建表（R1 修复后，`getConnection()` 已指向租户 schema，建表落点正确）；**另含建表并发容错**（多实例并发 `CREATE TABLE` 的 `SQLException` 已存在即忽略，见 §4.3.2 容错·建表并发）。
- **Q8【V3/R1】**：每租户 schema 的 checkpoint 表建表时机——建议在“租户首次启动工作流”时惰性 `ensureTablesForCurrentTenant(false)`（经覆写的 `getConnection()` 落正确 schema），或在租户开通时统一初始化；需与 CR 既有租户开通流程对齐。R1 修复后本条可落地。
- **Q9【plan·显式验证项·事务边界一致性】**：`approve → resume` 两段式中，`resume` 内部会写 PG checkpoint 行（走覆写的 `getConnection()`，可能为框架内部独立事务/连接），而 `task` 状态回滚（`atomicRollbackToPending`，`WHERE status='APPROVED'`）是另一条业务 SQL（在 `approve` 的 `@Transactional` 内）。二者事务边界需明确：**resume 失败后 checkpoint 可能处于半写入态**；补偿回滚只回滚业务 `task` 状态（不回滚 checkpoint）；后续重试 `approve` 时 `resume` 应**幂等重写 checkpoint 覆盖半写入态**（graph-core 的 `put` 以 `threadId` 为键覆盖写）。writing-plans 须将此列为明确的集成验证项，含用例“resume 中途抛错后检查 checkpoint 行状态 + 重试 `approve` 续跑成功、终态正确”。
- **Q10【impl·R1 惰性构造时序 · 已闭合 v1.6.0】**：`TenantAwarePostgresSaver` 惰性构造发生在首个 `start`（有 `TenantContext` 时），且须在 `CompiledGraph` compile 前完成（因 compile 即 attach saver）。须确认：① 单例缓存（S1'）下该"惰性构造 + compile"的原子性/并发（多线程首启）；② compile 后实例状态（RUNNING）与 saver 构造失败（DB 不可用）时的降级与重试语义；③ 与 Q8 每租户建表时机的衔接（`ensureTablesForCurrentTenant` 与惰性构造可合并为一次"租户首次启用"初始化）。

---

## 14. 实证附录（jar 反编译，v1.0.0 → v1.3.0 修订依据）

对本地 Maven 仓库 `com/alibaba/cloud/ai/spring-ai-alibaba-graph-core/1.1.2.0/spring-ai-alibaba-graph-core-1.1.2.0.jar` 反编译（`jar tf` + `javap -p` / `javap -c`）确认：

### 14.1 关键类存在性（均存在于 1.1.2.0）

```
com/alibaba/cloud/ai/graph/checkpoint/savers/redis/RedisSaver.class            ✅ 原生 Redis Saver（v1.0 误用的依据，现已弃用）
com/alibaba/cloud/ai/graph/checkpoint/savers/postgresql/PostgresSaver.class   ✅ 原生 PG Saver（v1.2.0 选定）
com/alibaba/cloud/ai/graph/checkpoint/savers/postgresql/PostgresSaver$Builder.class
com/alibaba/cloud/ai/graph/checkpoint/BaseCheckpointSaver.class               ✅ 接口（get/put/list/release）
com/alibaba/cloud/ai/graph/action/InterruptableAction.class                   ✅ 原生中断
com/alibaba/cloud/ai/graph/action/InterruptionMetadata.class                  ✅ extends NodeOutput
com/alibaba/cloud/ai/graph/exception/SubGraphInterruptionException.class
com/alibaba/cloud/ai/graph/CompileConfig.class                                ✅ interruptsBefore/interruptsAfter/checkpointSaver()
com/alibaba/cloud/ai/graph/GraphLifecycleListener.class                       ✅ onStart/before/after/onError/onComplete
com/alibaba/cloud/ai/graph/RunnableConfig.class                               ✅ threadId/checkPointId/interruptedNodes/withResume/addStateUpdate
```

### 14.2 原生 API 签名（支撑 A1/A3/W1/D3/R1）

- `CompileConfig$Builder`：`interruptBefore(String...)`、`interruptsBefore(Collection<String>)`、`saverConfig(SaverConfig)`、`build()`。
- `SaverConfig`：`register(BaseCheckpointSaver)`、`get()`、`getAll()`。
- `StateGraph`：`addNode(...)`、`addEdge(...)`、`compile(CompileConfig)` ✅（A1 依据）。
- `PostgresSaver$Builder`：`stateSerializer`、`host`、`port`、`user`、`password`、`database`、`createTables(boolean)`、`dropTablesFirst(boolean)`、`build()`（**注意：无 `datasource(DataSource)` setter**——`datasource` 仅为 `private` 字段，v1.2.0 误把该字段当方法写入，已修正为 R1）。`build()` 字节码固定 `new org.postgresql.ds.PGSimpleDataSource()` 并用 host/port/user/password/database 现造连接，**忽略外部 DataSource**——故无法经 Builder 注入代理。
- `PostgresSaver`：`extends MemorySaver`；`protected final javax.sql.DataSource datasource`（字段，非 setter 入口）；`protected PostgresSaver(Builder)` 构造器（子类 `super(builder)` 可用）；`protected void initTable(boolean, boolean)`；**`protected java.sql.Connection getConnection()`** ✅（R1 修复依据：**覆写此方法即可把全部 DB I/O 重定向到租户感知连接**）。
- `MemorySaver`：`get/put/list/release` 为 `final`，内部 DB 操作经受保护方法 `loadedCheckpoints`/`insertedCheckpoint`/`updatedCheckpoint`/`releasedCheckpoints`（统一调用 `getConnection()`）—— **证明覆写 `getConnection()` 足以接管全部持久化**（R1 修复的实证核心）。
- `BaseCheckpointSaver`：`get(RunnableConfig)`、`put(RunnableConfig, Checkpoint)`、`list(RunnableConfig)`、`release(RunnableConfig)` —— 全部以 `RunnableConfig` 为键，**key 由 `threadId` 决定**（A3 依据）。
- `RunnableConfig`：`threadId()`、`checkPointId()`、`interruptedNodes`、`isInterrupted(node)`、`interruptData(node)`、`markNodeAsInterrupted(node)`、`addHumanFeedback(InterruptionMetadata)`、`withResume()`、`addStateUpdate(Map)`、`resume()` ✅（W1/A3 resume 依据；S1' 一致性约束对象）。
- `InterruptionMetadata`：`extends NodeOutput`，含 `metadata(String)` / `toolFeedbacks()`；`builder(String, OverAllState)` ✅（W1 中断检测依据）。

### 14.3 各版本修订依据小结

- **v1.0.0 → v1.1.0**：S1（两段式+补偿）、S2（弃自研 Saver/删仓库外引用）、W1（原生 interrupt）、A1–A3、W2/W3、V1（Redis 无 TTL）、V2（发现原生 PostgresSaver）。
- **v1.1.0 → v1.2.0**：采纳 V2 → D3 切原生 `PostgresSaver`；新增 D6/V3（`TenantAwareDataSource` 代理，因 `PostgresSaver` 走原生 JDBC 不经过 MyBatis 拦截器）；§5.2 改 PG 表、§8 消解 TTL/丢失对账、§9 加跨租户不可见红线测试、§4.5 补 S1' saver 一致性、§13 关闭 Q4/Q6。
- **v1.3.0 → v1.4.0**：用户确认 R1 方案正确；补充非阻塞实现细节——§4.3.2 新增「容错·建表并发」（`ensureTablesForCurrentTenant` 对 `SQLException` 已存在即忽略，防多实例启动抖动）、§13 Q7 关联、§13 Q9 新增「事务边界一致性」显式 plan 验证项（resume 半写入态靠 checkpoint 幂等重写覆盖，补偿回滚仅回业务 task 状态）。
- **v1.4.0 → v1.5.0**：补充 R1 方案的**启动期构造时机隐患**——`PostgresSaver(Builder)` 构造器无条件调 `initTable`→`getConnection()`（fail-fast），故 `TenantAwarePostgresSaver` 必须**惰性构造**（首个 `start`、有租户上下文时、compile 之前），见 §4.5「R1·构造时机」新增节；§12 M2 增补「探针测试」，要求以运行期 1.1.2.0 jar 当场复核 `getConnection()` 虚调用/`MemorySaver` final 化/构造器无条件建表链；§13 新增 Q10（惰性构造+compile 的并发原子性、DB 不可用降级重试、与 Q8 建表时机衔接）。
- **v1.2.0 → v1.3.0**：**修复 R1（实码证伪 v1.2.0 的“经 Builder.datasource() 注入代理”假设）**——对 1.1.2.0/1.1.2.2 两 jar 的 `javap -p` 确认 `PostgresSaver$Builder` 无 `datasource` setter、`build()` 字节码 `new PGSimpleDataSource()`；改为 **`TenantAwarePostgresSaver` 继承原生 `PostgresSaver` 并覆写 `getConnection()`** 返回 `TenantAwareDataSource`（CR Hikari + 按 `TenantContext` 设 `search_path`+`app.tenant_id`），内部 PGSimpleDataSource 字段惰性无效；同步修正 §14.2 关于 `datasource(DataSource)` 的错误 API 描述、§7 隔离行、§11 风险表（新增 R1、V3 标已修复）、§13 Q7/Q8 在 R1 框架下可落地。

> 本附录使 spec 的所有框架引用均可由本仓库依赖的 jar 实证，消除“引用仓库外代码”与“假设自动隔离/误写 API”的缺陷（S2/V3/R1）。

---

## 15. 实现期实证与修正（M1–M4，v1.6.0）

> M1–M4 已实现，并对 graph-core **1.1.2.0**（根 pom 锁定）运行期 jar `javap -c` 实证 + Testcontainers 真 PG 集成测试验证（14 测试全绿）。以下为对早期文本的修正，均以实码/测试为准。

### 15.1 🔴 架构级修正：saver 必须按 (graphId, tenantId) 分实例（修订 S1'）

- **实证**：`PostgresSaver extends MemorySaver`；`MemorySaver._checkpointsByThread`（`Map<threadId, LinkedList<Checkpoint>>`）为实例字段，且 `get/put/list/release` 与 `loadOrInitCheckpoints` 均 **`final`、不可覆写**（§14.2 记录了 final 化，但未推论其隔离后果）。
- **后果**：若按早期 S1'「单 saver per graphId」全局共享一个 `TenantAwarePostgresSaver`，则 `_checkpointsByThread` 跨租户共享——租户2 以租户1 的 threadId 调 `get` 会**命中内存缓存直接返回**，短路 DB 层 `search_path` 隔离（集成测试 `cross_tenant_checkpoint_invisible` 实测复现：`expected: <true> but was: <false>`）。
- **修正**：`WorkflowGraphRegistry` 缓存键由 `graphId` 改为 **`(graphId, tenantId)`**，每租户独立 `TenantAwarePostgresSaver` 实例 → 内存缓存天然隔离。**S1' 收窄为「同一 (graphId, tenantId) 内 start/resume 复用同一 saver」**（同租户一致性不变，跨租户强制隔离）。

### 15.2 initTable 参数顺序（修复建表缺陷）

- `PostgresSaver.initTable(dropTablesFirst, createTables)`：**第一参 drop、第二参 create**（javap offset 25 `iload_1`→DROP、offset 53 `iload_2`→CREATE）。早期 `ensureTablesForCurrentTenant` 误写 `initTable(true, dropFirst)` = 只 DROP 不 CREATE，致 `graphthread` 表从未建出（`relation "graphthread" does not exist`）。已修正 `initTable(dropFirst, true)`。

### 15.3 中断检测改用 invokeAndGetOutput（闭合 Q5）

- `CompiledGraph.invokeAndGetResponse(...)` 的中断路径 `GraphResponse.getOutput()` 返回 **null**（实测 NPE）；`invokeAndGetOutput = streamFromInitialNode().last().block()`，中断时 last 即 `InterruptionMetadata`。门节点 id 取 **`im.node()`**（继承自 `NodeOutput`）。
- **Q5 闭合**：gate 节点访问器为 `NodeOutput.node()`，**非** `metadata("nodeId")`。

### 15.4 其他实现期修正

- `TenantAwareDataSource`：`DelegatingDataSource` 无 `DelegatingDataSource(DataSource)` 构造器，须 `super(); setTargetDataSource(delegate)`；schema 取 `TenantContext.getSchema()`（非 `tenant_<id>`），`app.tenant_id` 为数值不加引号，`search_path TO <schema>, public`（对齐 `TenantSchemaInterceptor:96/98`）。
- `TenantAwarePostgresSaver` 构造期桥接：`super(b)` 先于字段赋值且父类构造即调 `getConnection()`，用静态工厂 `create()` + 线程局部临时持有 `TenantAwareDataSource`（`finally` 清除）。
- 图定义需显式入口边 `StateGraph.START → 首节点`，否则 `compile` 抛 `missing Entry Point`。
- `WorkflowApprovalService` 反依赖 `WorkflowInstanceService` 用 `@Lazy` setter 注入破循环。

### 15.5 验收状态

| 里程碑 | 内容 | 状态 |
|---|---|---|
| M1 | 模块骨架 + 实体/Mapper/租户 schema DDL + @MapperScan | ✅ |
| M2 | 引擎核心（DataSource/Saver/Serializer/Registry/InstanceService）+ 运行期探针 | ✅ |
| M3 | WorkflowApprovalService 两段式+补偿 | ✅ |
| M4 | 装配 + 控制器 + 对账任务 + 真 PG 集成测试（全链路/双 approve/🔴跨租户红线/Q9 重试） | ✅ 14 测试绿 |
| M5 | 文档对齐（spec v1.6.0 + 模块 README）+ 全量验证 | ✅ |
| M6 | §15.5 遗留三项加固（租户收敛 + 角色鉴权 + graph-core 1.1.2.2） | ✅ 21 测试绿（workflow） |

> §15.5 遗留三项已于 v1.7.0 全部闭环（详见 §16）。

---

## 16. §15.5 遗留三项闭环记录（v1.7.0，2026-10-19）

### 16.1 遗留①：approve UPDATE 补 tenantId 收敛

- `WorkflowApprovalService.atomicFlipToApproved/atomicRollbackToPending` 的 `LambdaUpdateWrapper` 增加 `.eq(tenantId)` 条件；`approve/resumeRetry` 在 `selectById` 后增加 `assertOwned` 归属校验（纵深防御：即使 `search_path` 路由失效，他租户 taskId 也不可驱动 resume，抛 `ConflictException` 409 语义）。
- 无 `TenantContext` 时 `requireTenant()` fail-fast（`IllegalStateException`）。
- 测试：`approve_update_wrapper_carries_tenant_convergence`（断言 SQL 片段与参数对含 tenant_id）、`approve_cross_tenant_task_rejected_by_ownership_assert`、`approve_without_tenant_context_fails_fast`。

### 16.2 遗留②：roleOf 接细粒度鉴权（fail-closed）

- **角色来源数据化**：`WorkflowGraphRegistry.GraphDef` 新增 `nodeRoles()`（节点→审批角色声明，缺省 `manager`）；`WorkflowInstanceService` 原硬编码 `roleOf(node)` 改为 `registry.approverRoleOf(graphId, node)`，创建审批任务时落库真实 `approverRole`。
- **审批时校验**：`WorkflowApprovalService.assertCanApprove(task)`——`UserContext.getCurrentUserRole()`（common 模块既有）为空 → 抛 `ForbiddenException`（403，**fail-closed**，防绕过 JWT 过滤器直连 Service）；与 `task.approverRole` 不一致且非 `ADMIN` → 拒绝（大小写不敏感）。
- **入口层**：`WorkflowApprovalController` 类级 `@PreAuthorize("hasAnyRole('ADMIN','USER')")`，对齐仓库既有惯例（README §权限）。
- 测试：`approve_forbidden_role_rejected`、`approve_without_security_context_rejected`、`approve_admin_bypasses_role_check`、`resume_retry_applies_same_guards`；集成测试 `ctx()` 同步注入认证上下文。

### 16.3 遗留③：graph-core 统一至 1.1.2.2

- 根 pom `spring-ai-alibaba.version`：1.1.2.0 → **1.1.2.2**；`dependency:tree` 确认 classpath 唯一版本（无双 jar）。
- 全量验证：21 个 workflow 测试（含 4 个真 PG 集成用例）在 1.1.2.2 下全绿；§14 探针结论（`invokeAndGetOutput`/`im.node()`/`initTable(dropFirst, createTables)` 等）经 1.1.2.2 运行期复验**全部仍成立**（升级未改这些 API 语义）。
- 副作用：1.1.2.2 bom 引入 `spring-ai-alibaba-agent-framework:1.1.2.2`（`company-rag-mcp` 需要），已在线入库本地仓库。

### 16.4 顺带修复（首批两个）：既有测试环境/残留问题（全量测试暴露）

| 问题 | 根因 | 处理 |
|---|---|---|
| `AuditLogAspectTest` 8 例 `MockMaker` 初始化失败 | byte-buddy 在 JDK17 + Windows 下 external-process self-attach 偶发失败（`Could not self-attach to current VM`）——**A/B 实证与 graph-core 版本无关**（1.1.2.0/1.1.2.2 均复现） | 根 pom surefire 固化 `-Djdk.attach.allowAttachSelf=true`（走 self-attach 路径） |
| `PasswordVerificationTest.testAdminPassword` 失败 | 手工验证残留：硬编码数据库真实 BCrypt 哈希 + 生产明文密码（`admin123`），环境变更后必失败，且把凭据泄露进源码 | 改写为自洽 round-trip 测试（encode/matches/盐随机性三条契约断言），不依赖真实凭据 |

> 两项均为既有问题（非本次改动引入），修复它们是为使「全量测试通过」成为遗留③可验收的闭环条件；除此之外未改动任何其他模块的业务逻辑。

### 16.5 另三项既有缺陷修复（MCP 链路 + mcp-client 测试基础设施）

全量验证继续暴露三处**与本次工作流改动无关**的既有问题，均已在本次一并修复（否则「全量测试通过」无法作为验收条件成立）：

| # | 问题 | 根因（实证） | 处理 |
|---|---|---|---|
| 4 | `McpControllerIntegrationTest` 2 例失败：`tools/call` 一律返回 `-32602 Invalid request parameters` | `JsonRpcRequest.params` 声明为 `Object`，Jackson 只会反序列化成 `LinkedHashMap`；`McpController.handleToolsCall` 的 `instanceof JsonRpcParams` 判断永远为假 → **tools/call 端点实际不可用**（既有功能缺陷，非测试问题） | `JsonRpcHandler.parseRequest` 对 `tools/call` 显式 `convertValue` 为 `JsonRpcParams`（`initialize` 等仍保留原始 Map）；`JsonRpcHandlerTest` 增加正反两个回归用例（原被注释掉的断言即为该缺陷现场） |
| 5 | `HttpMcpClientIntegrationTest` 报 `NoClassDefFoundError: javax/servlet/DispatcherType` / `org/eclipse/jetty/util/log/Log` | `wiremock-jre8:2.35.2` 依赖 Jetty 9.4（javax.servlet + `jetty-util` 旧包名），而 Spring Boot 3 BOM 将 `jetty-util` 提升到 11.x（移除了 `Log` 类） | 改用 `wiremock-jre8-standalone:2.35.2`（fat jar，自带 Jetty/servlet，不受 BOM 覆盖）；并把静态 DSL `configureFor("localhost", 8089)` 指向实例端口（原来默认打 8080 必连不上） |
| 6 | `LocalMcpServerIntegrationTest` 3 例失败 | 硬依赖外部已在运行的 `127.0.0.1:9001` MCP Server，测试自身不拉起服务 → CI 必然失败 | `@BeforeAll` 用 500ms TCP 探测，不可达则 `Assumptions.assumeTrue(false)` 整类 skip；本地起服务后仍可正常执行 |

> 结论：`mvn test` 全量（common/tenant/document/rag/agent/mcp/mcp-client/workflow/web/bootstrap）通过；`LocalMcpServerIntegrationTest` 为**显式跳过**（环境依赖，非缺陷）。

### 16.6 rag/web 模块既有测试失配修复 + 构建配置纠偏

全量验证依次推进到各模块后，继续暴露三类问题（同样与工作流改动无关，但阻断「全量通过」）：

| # | 问题 | 根因（实证） | 处理 |
|---|---|---|---|
| 7 | `IntentRecognizerTest.testRecognizeCodeIntent` 失败（expected CODE but DOCUMENT） | 规则集仅覆盖「函数**怎么写**」，`这段代码怎么写` 未命中任何 CODE 规则 → 落到默认 DOCUMENT。**属真实规则缺口**，不是测试过时 | `IntentRecognizer` CODE 规则新增 `.*代码.*怎么写.*`、`.*这段代码.*`、`.*代码.*咋写.*` |
| 8 | `ChatRouterIntegrationTest` 10 例全错 | `ChatRouter` 构造器新增 `RagSessionService`，而测试 `TestConfig` 只扫描 `rag.router` 包，取不到 `rag.service` 实现 | 补 `@MockBean RagSessionService`（`ChatRouter` 内仅持有该引用） |
| 9 | `KnowledgeBaseToolIntegrationTest` 4 例错 | ① 该类以**包级私有类**声明在 `agent/service/RagAgentServiceToolIntegrationTest.java`（文件名/包路径与类名三重错位）；② `KnowledgeBaseTool` 新增 `@Autowired AuditLogService` 未提供；③ `AgentToolConfig#toolCallbackProvider` 有 `@DependsOn("mcpClientAutoConfig")` 且依赖 `AggregatedToolCallbackProvider`，测试上下文缺失 | 迁移为 `rag/tools/KnowledgeBaseToolIntegrationTest.java` 同名类；`@MockBean AuditLogService`；`@Import(StubConfig)` 提供占位 `mcpClientAutoConfig` + `AgentToolRegistry`(装入 KB 工具) + `McpClientRegistry` + mock `ToolApprovalService`，并把 `AggregatedToolCallbackProvider` 纳入测试上下文 |
| 10 | `ChatControllerTest` / `ChatControllerIntegrationTest` 各 3 例装配失败 | 控制器早已从「ChatRouter 同步路由」演进为「RagAgentService 编排 + 请求头租户校验 + SecurityUser 用户校验 + RagChatMemory 历史 + 会话落库」，两个测试仍只 mock `ChatRouter` 且不提供租户头/认证主体 | 按现契约重写为纯 Mockito 直调（与已通过的 `ChatControllerStreamTest` 同风格）：断言请求头租户覆盖请求体伪造值、用户取自认证主体、历史经 `RagChatMemory` 透传、会话落库参数、请求后 ThreadLocal 清理 |
| 11 | `SiliconFlowRerankClientIntegrationTest` 等外部依赖测试在默认构建中执行并失败 | `@IntegrationTest`（`@Tag("integration-test")`）的设计意图是「默认排除、`-Pintegration-test` 显式运行」，但根 pom 的 `integration-test` profile 只设了 `skipTests=false`，**从未真正配置 `excludedGroups`** | 根 pom 新增属性 `excludedGroups=integration-test` 并在 surefire 配置 `excludedGroups`；`integration-test` profile 覆盖为 `none`（等价不排除） |
| 12 | `KnowledgeBaseToolIntegrationTest` 在 `mvn clean` 后仍被执行 | 非残留 class，而是上述「类名与文件不一致」导致的编译产物（源码在另一文件名下） | 随 #9 迁移归位后消失 |

> 最终验收：`mvn clean test` **BUILD SUCCESS**，各模块用例数 common 58 / tenant 98 / document 26 / rag 208 / agent 168 / mcp 17 / mcp-client 13 / web 54 / workflow 21（含 4 例真 PG 集成 + 跨租户红线）；`LocalMcpServerIntegrationTest` 因外部服务未启动被显式跳过（Assumption），`@IntegrationTest` 组默认排除。

### 16.7 独立复核：workflow 测试基建缺失（v1.7.0 记录 + v1.7.1 复验订正）

复核 workflow 模块测试环境时发现 README §7 的「21 个测试全绿」声明在本机（Oracle JDK 17.0.8 + Windows 11）执行不绿，当时记录如下：

| # | 问题 | 根因（记录） | 处理 |
|---|---|---|---|
| 13 | `WorkflowApprovalServiceTest` 11 例 + `TenantAwareDataSourceTest` 2 例共 13 例 `Error`：`Could not self-attach to current VM using external process`（Mockito 初始化 Byte Buddy inline mock maker 失败） | workflow 模块**缺失** `src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker`，Mockito 回退到默认 **inline** mock maker，触发 Byte Buddy 在 Oracle JDK 17 + Windows 下无法 external-process self-attach（与 §16.4 `AuditLogAspectTest` 同类根因） | 补齐 `company-rag-workflow/src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker`，内容 `org.mockito.internal.creation.bytebuddy.SubclassByteBuddyMockMaker` |

#### 16.7.1 v1.7.1 复验：归因订正（实证优先于叙述）

对上述结论做了 A/B 复验，两处表述需要按实码/实测订正：

| 项 | 复验实证 | 订正结论 |
|---|---|---|
| 缺失配置是否「必然」导致 13 例失败 | 删除 `src/test/resources` 后 `mvn -pl company-rag-workflow clean test -Pintegration-test`：**21/21 仍全绿**；探针打印 `MOCKMAKER=InlineByteBuddyMockMaker`、`ALLOW_ATTACH=null`，连 final 类 mock 亦成功 | CLI 下「缺文件 → 必然 self-attach 失败」**不可复现**。self-attach 失败属**环境相关**：① byte-buddy 经 external process attach 本身偶发失败（§16.4 已记为「偶发」）；② IDE 直跑测试类不经 surefire `argLine`，缺 `-Djdk.attach.allowAttachSelf=true` 兜底时更易命中 |
| 「其余 8 个模块均有该文件」 | 实际 5 个模块有：`agent`/`mcp-client`/`rag`/`web` 为 `SubclassByteBuddyMockMaker`，**`tenant` 为 `mock-maker-inline`** | 表述订正；本文件定位为**环境鲁棒性加固**（彻底消除 inline maker 对 byte-buddy agent 的依赖，IDE 直跑/attach 受限机器上稳定），而非 CLI 构建的必需项 |

> 结论：`MockMaker` 配置保留（与同仓库多数模块一致、无害且提升稳定性），但不再声称「缺它必然 13 例失败」。

#### 16.7.2 v1.7.1 复验新发现并修复的两处真实缺陷

复验过程另外暴露两处**可稳定复现**的测试基建缺陷（均非业务逻辑问题）：

| # | 问题 | 根因（实证） | 处理 |
|---|---|---|---|
| 14 | `WorkflowApprovalServiceTest` **单类/单方法运行必失败**：`MybatisPlusException: can not find lambda cache for this entity [WorkflowApprovalTask]`（`-Dtest=WorkflowApprovalServiceTest` → 11 例中 1 例 Error；整类同跑却通过） | 纯单测无 Spring 上下文，`LambdaUpdateWrapper.getSqlSegment()` 需要 MyBatis-Plus `TableInfo` 缓存；该缓存此前是由同 JVM 内**其他测试类**（先加载 MyBatis-Plus 者）顺带注册的，属于「蹭缓存」侥幸通过；IDE 单类运行/`-Dtest=` 定向运行即必现 | 新增 `@BeforeAll initEntityTableInfo()`：`TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), WorkflowApprovalTask.class)`，与 tenant 模块 `AuditLogQueryServiceTest` 同一写法。修复后单类 **11/11 绿** |
| 15 | 根 pom 固化的 `-Djdk.attach.allowAttachSelf=true` 兜底在 workflow 模块**静默失效** | 模块级 `<argLine>` 会**整体覆盖**父 `pluginManagement` 中的同名配置：`help:effective-pom` 实证修复前为 `<argLine>--add-opens java.base/java.lang=ALL-UNNAMED ...</argLine>`（无该属性）；对照 `company-rag-tenant/pom.xml:71` 是「属性 + add-opens」两者皆带 | `company-rag-workflow/pom.xml` 的 argLine 补回 `-Djdk.attach.allowAttachSelf=true` 并加注释说明「模块级 argLine 覆盖父配置，须显式重复」；`effective-pom` 复验已含该属性，`excludedGroups=integration-test` 的继承不受影响 |

> 最终验收（v1.7.1）：`mvn clean test` 全量 **BUILD SUCCESS**（工作流 21/21，合计 663 例，tenant 6 例 Assumption 跳过）；`-Dtest=WorkflowApprovalServiceTest` 单类 **11/11**；`mvn -pl company-rag-workflow test -Pintegration-test` **21/21**。此修复仅涉及测试基建与构建配置，**不涉及任何业务代码**。
