# Agent 工具审批异步化（方案 C：图挂起 + 框架原生 HITL）— 设计文档

- 日期：2026-11-11（v3，按评审报告 `2026-11-11-agent-tool-approval-async-hip-design-review.md` 修订）
- 状态：**设计中，未实施**。框架能力已反编译实证，另有 2 项待探针验证（见 §2.4）
- 本文取代 v2；v1/v2 的缺陷与修订见 §12 修订记录
- 前置依赖：§2.4 探针（P1/P2）必须先跑通

## 1. 背景与问题

当前审批门在 ReactAgent 工具回调内部**同步阻塞**：

```
会话输入 → LLM 调工具 → AggregatedToolCallbackProvider
  → ToolApprovalService.createRequest 落 PENDING → await() 阻塞占住线程
  → SSE 无帧 → 前端 3s 轮询 → 批准唤醒续跑 / 拒绝 / 120s 超时转 DENIED
```

### 缺陷 A：占线程

`ToolApprovalService.await()` 阻塞在框架 `boundedElastic-*` 调度线程上（工具回调在框架调度线程执行），`rag-agent-stream-*` 池线程因 `blockLast(...)` 被间接挂住。每个待审批调用都把线程从「等 LLM/工具结果」变成「无限期挂起」，有效并发被压到 `core=4` 以下。

### 缺陷 B：状态不持久，无法跨请求续跑

审批与续跑必须发生在**同一 Agent 线程内**。审批通常在另一请求线程（`ToolApprovalController`）、甚至另一实例完成，此时原线程已被超时结束，没有任何机制把「批准」交还给下一次执行。这是做不到「审批通过后同一轮继续推理、答案连续」的根本原因。

### 已否决的替代

- **方案 A（冻结现状）**：保留同步阻塞 + 前端轮询。不解决 A/B。
- **方案 B（新增原始参数列执行）**：`ToolApprovalService.toJson()` 已调用 `SensitiveDataRedactor.redact(...)`（`ToolApprovalService.java:218-225`，单测 `ToolApprovalServiceTest.java:144-146` 断言明文不入库），真正冲突不是「明文落库」而是「**脱敏后的值无法重放**」——审批通过后拿不到可执行的原始参数，否决。

## 2. 方案 C 总体思路

用 graph 框架原生 HITL 把审批从「工具回调内阻塞」改为「节点层挂起 + checkpoint 持久化 + 外部唤醒续跑」。

### 2.1 目标链路

```
① 会话输入 → 生成 threadId = ag:{tenantId}:{sessionId}:{UUID}（发起侧一轮一值）
   → CompiledGraph.stream(inputs, config(threadId=T))
② LLM 产出含需审批工具的 tool_calls
③ NodeExecutor 对 HITL 节点调 InterruptableAction.interrupt()
   → HumanInTheLoopHook 从 state 取 lastAssistantMessage 的 tool_calls
   → 返回 InterruptionMetadata（extend NodeOutput，但【不是】StreamingOutput）
④ 框架把 InterruptionMetadata 作为流元素发出（GraphResponse.done(im)），
   并把 checkpoint 写入租户 schema，键为 thread_name=T
⑤ NodeOutputMapper 识别 InterruptionMetadata → 发 APPROVAL_REQUIRED
⑥ 本流以 SUSPENDED 收尾（不发 DONE，不落库半截答案），SSE 立即 complete，线程释放
⑦ 审批人整批决策 POST /api/tool-approval/{threadId}/decide（任意线程/实例）
   → 事务内把该 threadId 下全部 PENDING 单原子翻转为 APPROVED/DENIED
   → 返回 resumeThreadId=T
⑧ 前端用 resumeThreadId 发起新 SSE：POST /api/chat/agent/resume
   → 服务端从 DB 重建完整 InterruptionMetadata（含全部 ToolFeedback）
   → RunnableConfig.builder().threadId(T).addHumanFeedback(im).build()
   → 复用 StreamingAgentExecutor 全部超时/背压/落库链路续跑
⑨ 续跑流正常产出 ANSWER_DELTA → DONE → 落库完整答案
```

### 2.2 框架能力实证结论（已反编译确认）

对 `spring-ai-alibaba-agent-framework:1.1.2.0` 与 `spring-ai-alibaba-graph-core:1.1.2.2` 反编译确认：

| 事实 | 证据 |
|---|---|
| `Builder.saver(BaseCheckpointSaver)` / `hooks(List<? extends Hook>)` / `hooks(Hook...)` / `compileConfig(CompileConfig)` 均存在 | `javap com.alibaba.cloud.ai.graph.agent.Builder` |
| `HumanInTheLoopHook extends ModelHook implements AsyncNodeActionWithConfig, InterruptableAction`，含 `interrupt(String, OverAllState, RunnableConfig) -> Optional<InterruptionMetadata>` | `javap HumanInTheLoopHook` |
| `approvalOn(...)` 三个重载在 **`HumanInTheLoopHook$Builder`**，不在 `ReactAgent.Builder` | `javap HumanInTheLoopHook$Builder` |
| `InterruptionMetadata extends NodeOutput`，**不继承 `StreamingOutput`**；含 `toolFeedbacks()`、`getToolsAutomaticallyApproved()` | `javap InterruptionMetadata` |
| `InterruptionMetadata.ToolFeedback{id,name,arguments,result,description}`，`FeedbackResult{APPROVED,REJECTED,EDITED}` | javap |
| `ReactAgent` 编译期把 hooks 逐个 `StateGraph.addNode(...)` 并 `setupHookEdges` | `javap -c ReactAgent` |
| `NodeExecutor` 在 node 层调 `InterruptableAction.interrupt(...)`，命中即 `GraphResponse.done(im)` 并终止该分支 | `javap -c NodeExecutor` |
| `PostgresSaver` 按 **`thread_name`** 读写（`WHERE thread_name=? AND is_released=FALSE`），`thread_id` 列为 UUID 由 `UUID.randomUUID()` 生成 | `javap -c PostgresSaver` |
| `RunnableConfig.Builder` **无** `withResume()`；`withResume()` 是 `RunnableConfig` 实例方法 | `javap RunnableConfig` |
| `withResume()` 与 `Builder.resume()` 字节码都是 `addMetadata("HUMAN_FEEDBACK", "placeholder")`（同键覆盖字符串） | `javap -c RunnableConfig` / `$Builder` |
| `Builder.addHumanFeedback(InterruptionMetadata)` 才把完整对象写入 `HUMAN_FEEDBACK` 键 | `javap -c RunnableConfig$Builder` |
| `interrupt()` 对该键 `instanceof InterruptionMetadata` 不通过即抛 `IllegalArgumentException("Human feedback metadata must be of type InterruptionMetadata.")` | `javap -c HumanInTheLoopHook` 偏移 44~57 |
| `validateFeedback` 对**每一个**需审批 tool_call 都要求匹配到 feedback 且 `getResult() != null`，否则返回 false 重新挂起（日志 `Missing feedback for tool {} (id={}); waiting for human input.`） | `javap -c HumanInTheLoopHook` 偏移 129~187 |

**版本归属（v2 写错，此处更正）**：

- `company-rag-agent/pom.xml:47-49` 编译期显式声明 `agent-framework:1.1.2.0`。
- `company-rag-bootstrap/pom.xml:51-55` 运行时用 `${spring-ai-alibaba.version}` = **1.1.2.2**（`pom.xml:37`）。
- `graph-core:1.1.2.2` **不是**由 agent-framework 传递引入（AF 1.1.2.0 的 pom 声明的是 graph-core **1.1.2.0**），而是根 `pom.xml:77-83` 显式锁定。
- **推论：探针必须在运行时 classpath（bootstrap 实际依赖）执行**，用 agent 模块编译期 classpath 跑出的 P1/P2 结论无效。

### 2.3 关键约束（从代码事实推导）

1. **`InterruptionMetadata` 不是 `StreamingOutput`** → `NodeOutputMapper.map()` 首行 `if (!(output instanceof StreamingOutput)) return List.of();` 会**静默丢弃挂起帧**。必须在该判断**之前**单独识别（见 §5.1）。
2. **`HumanInTheLoopHook.interrupt()` 不回调任何用户代码** → 无法在 Hook 内落审批单。落单必须由流消费侧（`StreamingAgentExecutor`）完成（见 §4.3）。
3. **`thread_name` 有唯一约束（仅未释放行）** → 同一 `sessionId` 多轮复用同一 thread_name 会命中 `ON CONFLICT DO NOTHING` 并复用上轮 checkpoint。threadId 必须一轮一值（见 §6.2）。
4. **`AgentToolRegistry.executeTool` 不在 ReactAgent 图内**（仅 MCP 通道），没有挂起能力 → 该通道必须保留同步 `await`（见 §4.1）。
5. **`validateFeedback` 要求整批反馈齐备** → 逐单审批会无限重复挂起。审批必须整批决策（见 §5.4）。
6. **`withResume()` / `resume()` 会写入字符串占位符** → 续跑必须用 `addHumanFeedback(完整 InterruptionMetadata)`（见 §5.4）。

### 2.4 待验证项（实施前必须先跑探针）

以下 2 点无法仅靠反编译确定，需先写最小探针集成测试验证，**任一项不成立即回退方案 A 的轮询提示层**：

| 编号 | 待验证 | 不成立时的处置 |
|---|---|---|
| P1 | `CompiledGraph.stream()` 是否真的把 `InterruptionMetadata` 作为**流元素**产出（而非吞掉/仅作为最终值）；同时记录 `blockLast(...)` 返回值的实际类型 | 优先用 `blockLast` 返回值判 `instanceof InterruptionMetadata`（现 `StreamingAgentExecutor.java:205` 丢弃了该返回值，改造成本极低）；仍不行则回退 |
| P2 | 挂起后 `AGENT_MODEL_FINISHED` 是否已产出（决定前端工具卡状态与 `roundFinishedText` 取值） | 调整前端状态机与落库口径 |

> v2 的 P3（resume 反馈注入形式）已由反编译**静态定死**，不再是待验证项：必须 `addHumanFeedback(完整 InterruptionMetadata)`，`withResume()`/`resume()` 必抛 `IllegalArgumentException`。改为回归断言（见 §7 第 10 项）。

## 3. 模块归属（R1 依赖铁律）

### 现状

- `company-rag-workflow/.../engine/TenantAwareDataSource`（依赖 tenant 的 `TenantContext`，**不依赖 graph-core**）
- `company-rag-workflow/.../engine/TenantAwarePostgresSaver`（依赖 graph-core 的 `PostgresSaver`）
- `company-rag-workflow/.../engine/WorkflowStateSerializer`（依赖 graph-core 的 `OverAllState` / `JacksonStateSerializer`）
- 三者仅被 `WorkflowGraphRegistry` 使用

### 依赖事实

- `workflow` → common + tenant + graph-core
- `agent` → common + tenant + agent-framework（编译期 1.1.2.0，运行时 1.1.2.2）
- `tenant` → common + web + jdbc + mybatis + redis + security（**无 graph-core**，`company-rag-tenant/pom.xml` 已核）
- `common` → 无 graph-core

### 决策（v2 的 Serializer 下沉方案会编译失败，此处纠正）

| 类 | 归属 | 理由 |
|---|---|---|
| `TenantAwareDataSource` | **下沉到 `company-rag-tenant`**（`com.company.rag.tenant.db`） | 只依赖 `TenantContext`，是纯多租户数据源基础设施，agent 与 workflow 都该复用 |
| `TenantAwarePostgresSaver` | workflow 保留原类；**agent 新建一份** `AgentTenantPostgresSaver` | 依赖 graph-core，下沉会把 spring-ai/graph 全家桶拉进 tenant，污染「多租户基础设施」职责边界 |
| `WorkflowStateSerializer` | **留在 workflow 不动**；**agent 新建一份** `AgentGraphStateSerializer` | 该类 import `OverAllState` / `JacksonStateSerializer`，**下沉 tenant 会直接编译失败**（tenant 无 graph-core）。tenant 保持零 graph 依赖是硬边界 |

> v2 把 `WorkflowStateSerializer` 下沉 tenant 并改名 `TenantGraphStateSerializer`，与「tenant pom 不加 graph-core」自相矛盾，属阻断级缺陷。现改为两侧各留一份。

### 两份实现的一致性要求

agent 侧与 workflow 侧的 saver / serializer 必须共用同一套 checkpoint 表结构与序列化口径，否则同租户 schema 内两类 checkpoint 互不可读：

- 表结构：均由 `WorkflowDdl.build(schema)` 预建（`GraphThread` / `GraphCheckpoint`），字段不可改。
- 序列化器：两侧各自实现，但必须同为 `JacksonStateSerializer` 子类、同一 `AgentStateFactory` 配置。
- **守卫**：新增一致性测试，断言两侧 serializer 对同一 `OverAllState` 产出的 `state_content_type` 与 JSON 结构一致（参照 `WorkflowDdlTest.java:149-160` 的断言风格）。
- 未来框架升级需同步改两处，已在 §9 记为已知成本。

### checkpoint 表预建

应用身份对租户 schema 只有 `USAGE` 无 `CREATE`，saver 自建必然 `42501`。表由 `WorkflowDdl` 以 superuser 预建，`TenantAwarePostgresSaver.ensureTablesForCurrentTenant` 吞 `42P07`/`42501`。agent 侧 saver 必须**复用同一 `ensureTablesForCurrentTenant` 语义**（同一份代码逻辑），否则首次挂起即失败。

**不迁移既有数据**，仅文档化：checkpoint 表自此同时承载 workflow 审批与 agent 工具审批两类挂起。

## 4. 挂起点设计

### 4.1 两条通道必须分开处置（安全红线）

| 通道 | 入口 | 是否在图内 | 处置 |
|---|---|---|---|
| LLM function-calling（含租户自建工作流工具） | `AggregatedToolCallbackProvider.invokeTool` | **是** | 改为图挂起：**移除 `await()`**，由 HITL hook 拦截 |
| MCP 适配器 | `AgentToolRegistry.executeTool`（唯一生产调用方 `McpToolAdapter.java:60`） | **否** | **保留同步 `createRequest + await`**，不改 |

> v2 把「工作流」归入图外通道，属归类错误：工作流工具经 `WorkflowToolSource`（`implements TenantToolSource`）→ `AggregatedToolCallbackProvider.tenantCallbacksForCurrentTenant()` → `ToolCallback` 进入图内 LLM 通道，与共享工具走同一条 `doCall`。`executeTool(` 的全仓生产调用方只有 `McpToolAdapter`（已 grep 实证）。

`AggregatedToolCallbackProvider` 在方案 C 下仍需保留**一层防御性判定**：若某工具名不在 HITL `approvalOn` 注册集合内（例如动态注册时序差异），则回退到同步 `await`。宁可阻塞也不放行（fail-closed）。

### 4.2 需审批工具集合的装配

- 新增 `AgentApprovalToolRegistry`（agent 模块）：汇总 `highRiskTools` 兜底集 ∪ 各 `AgentTool.requiresApproval()==true` 的工具名。
- **必须显式带上 `approval.enabled` 总开关**（`ApprovalProperties.java:17`，默认 `false`）：开关关闭时返回空集合，零挂起。否则按并集装配会绕过开关，默认配置下所有高危工具被挂起且无人审批。
- 判定规则复用 `ToolApprovalService.needsApproval(String, AgentTool)`，避免规则分叉（含 `props.isEnabled()` 判断与 `tool == null` 判空）。
- 装配时机：`AgentFactory.create(tenantId, tenantCallbacks)` 内，用同一批 `ToolCallback` 反查对应 `AgentTool`。`TenantAgentCache` 已强制「`agentFor(tenantId)` 与当前 `TenantContext` 同源」，集合装配在同一线程内完成，不存在跨租户串集合。
- 注册到 hook：
  ```java
  HumanInTheLoopHook hook = HumanInTheLoopHook.builder()
          .approvalOn(approvalToolNames.stream()
                  .collect(Collectors.toMap(n -> n, n -> ToolConfig.builder().description(...).build())))
          .build();
  ```
- **hooks 装配必须保留 `SkillsAgentHook` 并显式定序**（`AgentFactory.java:141` 现为 `.hooks(List.of(skillsHook))`，直接写 `hooks(hitlHook)` 会移除技能功能）：
  ```java
  .hooks(List.of(skillsHook, hitlHook))   // 顺序：技能注入在前，HITL 拦截在后
  ```
- `AgentFactory` 同时挂 `saver(...)` 与 `hooks(...)`。**saver 注册只走 `Builder.saver(...)` 一条路径**，不再同时设 `CompileConfig.saverConfig(...)`（workflow 侧用 `SaverConfig.register` 是另一套机制，见 `WorkflowGraphRegistry.java:217`；`CompileConfig` 在 agent 侧仅用于 `interruptBefore/After`，本方案不用）。

### 4.3 挂起时的审批单落库

`HumanInTheLoopHook.interrupt()` 不回调用户代码，无法在 Hook 内落单。落单点唯一可行位置是**流消费侧**：

```
StreamingAgentExecutor.runStream（池线程，租户上下文已恢复）
  └─ doOnNext(output):
       if (output instanceof InterruptionMetadata im) {
           ① 逐条 toolFeedbacks 提取 {toolCallId, name, arguments}
           ② arguments 先经 SensitiveDataRedactor 脱敏（只遮值不遮键）
           ③ toolApprovalService.createGraphRequest(name, params, sessionId, toolCallId, threadId)
              → 落 PENDING，返回 requestId（【不注册 latch】，见下）
           ④ 发 APPROVAL_REQUIRED 事件（含 requestId / toolCallId / 工具名 / 脱敏参数摘要）
       }
```

**必须满足**：

- 落单在**池线程内**执行，`TenantContext` 已由 `restoreTenantContext(ctx)` 恢复（`StreamingAgentExecutor.java:164`，`doOnNext` 与 `blockLast` 同线程，全链路无 `subscribeOn/publishOn`），`ToolApprovalRequest.tenantId` 取自该上下文（与现有 `createRequest` 一致，不新起租户上下文）。
  - 该结论仍需探针兜底：若 P1 探针发现挂起帧来自框架 `boundedElastic-*` 线程，则改为从 `InterruptionMetadata` 携带的 metadata 快照显式 `apply`（见 §6.1）。
- **不注册 `waiters` latch**：现有 `createRequest` 会 `waiters.put(id, new CountDownLatch(1))`，而 latch 仅由 `await()` 的 `finally` 移除（`ToolApprovalService.java:53-56/78/133`）。GRAPH 通道不调 `await`，若复用 `createRequest` 会留下永不回收的 latch（内存泄漏 + `wakeUpWaiter` 空转）。故**新增独立方法 `createGraphRequest(...)`，不触碰 `waiters`**。
- 落单与发事件**幂等**：同一 `threadId + toolCallId` 重复进入不产生重复 PENDING 单（DB 唯一索引 + `ON CONFLICT DO NOTHING` 后回查，见 §6.5）。
- 落单失败（DB 异常）→ 发 `ERROR` 事件，**不静默**：审批单缺失会让用户看到「等待审批」却永远批不了。

### 4.4 挂起后的线程释放

`GraphResponse.done(InterruptionMetadata)` 后该分支终止，`graph.stream` 正常 onComplete。`StreamingAgentExecutor` 走「SUSPENDED 收尾」路径（§5.2），池线程正常归还。缺陷 A 修复。

**缺陷 A 是否真正修复取决于 D1 的裁定**：v2 把 resume 放在 `approve` 接口内同步执行，阻塞只是从流式池搬到 Tomcat 工作线程，缺陷 A 未真正消除。v3 采用 D1(b)：approve 只翻转状态，续跑由新 SSE 请求发起并复用 `StreamingAgentExecutor`，故缺陷 A 真正消除。

## 5. 流事件与前端接线

### 5.1 `NodeOutputMapper` 必须前置识别 `InterruptionMetadata`

现状 `NodeOutputMapper.java:34-38`：

```java
if (!(output instanceof StreamingOutput<?> so)) {
    return List.of();          // ← InterruptionMetadata 在此被静默丢弃
}
```

修订后结构：

```java
public List<AgentStreamEvent> map(NodeOutput output) {
    // 必须在 StreamingOutput 判定之前：InterruptionMetadata 是 NodeOutput 的子类，
    // 但不是 StreamingOutput，落到下面的分支会被静默丢弃（挂起帧丢失 = 前端永不知情）
    if (output instanceof InterruptionMetadata im) {
        return mapInterruption(im);
    }
    if (!(output instanceof StreamingOutput<?> so)) {
        return List.of();
    }
    ...
}
```

`mapInterruption` 只做**纯翻译**，不写库：

- 返回 `APPROVAL_REQUIRED` 事件列表，携带 `toolFeedbacks` 的工具名与参数（**已脱敏**——脱敏在 §4.3 落单前完成，此处只搬运）。
- 审批单 `requestId` 由 `StreamingAgentExecutor` 在落单后补填（`AgentStreamEvent` 增加字段，见 §5.3）。

**与「唯一框架类型出口」铁律的冲突需显式豁免**：`NodeOutputMapper.java:18-19` 声明「全项目唯一允许 import 框架类型的类」，而 §4.3 要 `StreamingAgentExecutor` 直接 `instanceof InterruptionMetadata`。修订：把「识别挂起帧」的判定也收进 `NodeOutputMapper`，对外暴露 `Optional<ApprovalFrame> extractApproval(NodeOutput)`（`ApprovalFrame` 为项目自有 record，字段 `toolCallId/toolName/arguments`），`StreamingAgentExecutor` 只依赖 `ApprovalFrame`，不 import 框架类型。铁律不破。

> 若 P1 验证发现 `stream()` 不产出该帧，则改用 `blockLast(...)` 返回值判 `instanceof InterruptionMetadata`（识别逻辑同样收在 `NodeOutputMapper` 内），`map()` 不变。此分支在 P1 结论出来后二选一。

### 5.2 挂起时的收尾语义

现状 `ChatController:335-341` 收到 `DONE` 就**无条件** `persistAndEvaluateStreamResult`。v2 说「发 DONE 带 pending 标记」，照做会把半截答案落库。

修订：**挂起时不发 `DONE`**，改发新事件 `SUSPENDED`（流终止事件，与 `DONE`/`ERROR` 三者互斥）：

| 事件 | 含义 | 落库 | 前端 |
|---|---|---|---|
| `DONE` | 正常完成 | 落库 | 结束 |
| `SUSPENDED` | 挂起待审批 | **不落库** | 显示待审批提示条，停止增量渲染，保留审批轮询 |
| `ERROR` | 失败 | 不落库 | 报错 |

`ChatController` 只在 `DONE` 时落库的逻辑**无需改动**（`SUSPENDED` 不是 `DONE`），但 SSE 终止必须由 `StreamingAgentExecutor` 显式 `sink.tryEmitComplete()`（`ChatController` 本身无显式 `complete()`，终止完全依赖 executor 的 `:210/214/217` 三处）。

**前端必须同步改造**（v2 称「现有逻辑已满足」是错的）：

- `index.html:1159-1161`：`outcome.sawDone === false` 会误报「回答中断，请重试」。改为「收到 `DONE` 或 `SUSPENDED` 均视为正常收尾」。
- `index.html:1174`：`finally` 里 `stopApprovalPolling()` 会停掉 3s 轮询。`SUSPENDED` 分支必须**跳过该调用**，保留轮询以获取审批结果。
- 工具卡状态：挂起时该工具卡停在 `running`，需按 `SUSPENDED` 覆盖为「等待审批」。
- 事件分发是 `if / else if` 链（`index.html:970-994`，全文件无 `switch(`），新增分支插在 `DONE` 之前；未知类型因无 `else` 兜底而被忽略，结论成立但依据是无 else 分支。

### 5.3 `AgentStreamEvent` 结构扩展

现 record 为 6 参（`type/text/toolName/durationMs/status/result`）。新增字段（全部 `@JsonInclude(NON_NULL)`，不影响既有帧）：

| 字段 | 用于 | 说明 |
|---|---|---|
| `requestId` | `APPROVAL_REQUIRED` | 审批单 id |
| `toolCallId` | `APPROVAL_REQUIRED` | 与 `ToolFeedback.id` 对应，整批决策提交时用 |
| `threadId` | `APPROVAL_REQUIRED` / `SUSPENDED` | 整批决策接口路径参数 + 续跑 `resumeThreadId` |
| `argsPreview` | `APPROVAL_REQUIRED` | 脱敏后的参数摘要（截断，如 200 字符） |

`AgentStreamEventType` 新增：`APPROVAL_REQUIRED`、`SUSPENDED`。

**破坏面**：record 加字段后，`AgentStreamEvent.java:29/33/37/41/45` 共 5 处静态工厂必须同步补 `null`，否则编译失败。建议改为紧凑构造 + 静态工厂内部 `new`，一次性改完。

### 5.4 审批与 resume 契约（v3 重写）

#### 5.4.1 状态机（v2 的 `APPROVED` 不存在，此处纠正）

现有状态机为 `PENDING → EXECUTED / DENIED`（`ToolApprovalStatus.java:13-19`），**无 `APPROVED`**；`result` 已被 deny 原因与超时原因占用，approve 不写 `result`。v2 用 `status=APPROVED AND result IS NULL` 作待 resume 条件**永不匹配**。

修订为四态 + 独立 resume 状态字段：

```
PENDING ──approve──> APPROVED ──resume成功──> EXECUTED
   │                    │
   └──deny/超时────────> DENIED          resume失败──> APPROVED（可重试）
```

| 常量 | 含义 |
|---|---|
| `PENDING` | 待人工决策 |
| `APPROVED` | 已批准，**待续跑**（新增） |
| `EXECUTED` | 工具已真实执行完成（语义收窄） |
| `DENIED` | 已拒绝或超时 |

`resume_state` 独立列（`NONE/PENDING/RUNNING/DONE/FAILED`）+ `resume_attempts INT`，**不复用 `result`**。

影响：
- `await()`（SYNC 通道）判定改为认 `EXECUTED`（放行）与 `DENIED`（拒绝），行为不变。
- 待 resume 条件：`status=APPROVED AND resume_state IN ('NONE','FAILED')`。
- resume 成功后：`status=EXECUTED, resume_state='DONE'`，回填 `result`。
- resume 失败：`status` 保持 `APPROVED`，`resume_state='FAILED'`，`resume_attempts+1`，可重试。**不需要** `atomicRollbackToPending`（该方法只存在于 workflow 侧 `WorkflowApprovalService.java:295-303`，agent 侧无落点）。

#### 5.4.2 整批决策接口（D3 已是硬约束，不是待决项）

`validateFeedback` 字节码证明：对每一个需审批 tool_call 都要求匹配到 feedback 且 `result != null`，否则返回 false → `interrupt()` 重新 `buildInterruptionMetadata` 再次挂起。**逐单审批会无限重复挂起 + 重复落 PENDING 单**。故审批必须整批：

```
POST /api/tool-approval/{threadId}/decide
body: { decisions: [ {toolCallId, decision: APPROVED|REJECTED, reason?} ] }
  → 鉴权：同租户 + 同发起用户（沿用现有校验口径）
  → 校验：decisions 必须覆盖该 threadId 下全部 PENDING 单的 toolCallId，缺一即 400 拒绝
  → 事务内逐单原子 UPDATE ... WHERE id=? AND status='PENDING'
  → 返回 R<DecideResult>{ resumeThreadId, approvedCount, rejectedCount }
```

**旧接口保留**：`POST /{id}/approve`、`POST /{id}/deny` 继续服务 SYNC（MCP）通道，逻辑不变（写 `EXECUTED`/`DENIED` + `wakeUpWaiter`）。两套并存，靠 `approval_mode` 列区分：整批接口只接受 `mode=GRAPH` 的单，逐单接口只接受 `mode=SYNC` 的单，交叉调用返回 400。

#### 5.4.3 续跑由新 SSE 请求发起（D1(b)）

```
POST /api/chat/agent/resume   (SSE)
body: { resumeThreadId }
```

服务端：

```java
1) 校验：按 resumeThreadId 反查审批单，全部属于当前租户 + 当前用户（不依赖请求线程残留）
2) 用审批单的 tenant_id 反查租户拿 schema，构造【完整】快照
   TenantContextSnapshot(tenantId, tenantCode, userId, schema, sessionId, traceId, spanId).apply()
   // 不能用 TenantContextSnapshot.of(tenantId, schema)：它只带 tenantId+schema，
   // userId/sessionId 为 null，后续 createRequest/落库会缺字段
3) 从 DB 重建完整 InterruptionMetadata：
   ToolFeedback.builder()
       .id(单.toolCallId).name(单.toolName).arguments(单.argsJson)
       .result(APPROVED|REJECTED).description(单.result)
       .build()   // 每个需审批 tool_call 一条，一条不缺
4) RunnableConfig rc = RunnableConfig.builder()
       .threadId(resumeThreadId)
       .addHumanFeedback(interruptionMetadata)      // 唯一正确写法
       .addMetadata(TenantContextSnapshot.METADATA_KEY, 完整快照)
       .build();
   // 禁止 withResume()/resume()：字节码证明二者写入字符串 "placeholder"，
   // interrupt() 的 instanceof InterruptionMetadata 校验必然失败并抛 IllegalArgumentException
5) 复用 StreamingAgentExecutor.runStream(...) 消费续跑流
   → 原有 idleTimeoutSeconds / overallTimeoutMinutes / 背压 / DONE 落库 全部生效
6) 原 query 与 messages 从 rag_session + checkpoint state 重建（见 §5.4.4）
7) finally 清理 ThreadLocal
```

#### 5.4.4 续跑所需状态的重建来源

`saveConversation(tenantId, sessionId, userId, query, answer, context, tokensInput, tokensOutput, latencyMs)` 共 9 参（`RagSessionServiceImpl.java:74`），且 `answer`/`toolStartNanos`/`lastRoundText` 都是 `runStream` 局部变量（`StreamingAgentExecutor.java:166-172`）。resume 请求里没有原 query 与 messages，必须明确来源：

| 需要的东西 | 来源 |
|---|---|
| `query`（落库用） | 挂起时把原 query 落 `tool_approval_request.query_text` 新列（或从 `rag_session` 最近一轮取） |
| `messages`（graph inputs） | 续跑走 `addStateUpdate` 合并 checkpoint state，不从零构造 messages（参照 `WorkflowInstanceService.java:138-160` 的手工合并方式）；`graph.stream` 的 inputs 传空 Map |
| `answer` | 续跑流的 `StringBuilder` 累加，与首次请求一致 |
| `tokensInput` / `tokensOutput` / `latencyMs` | 续跑链路自身重新统计；跨挂起点的累计值由 `ToolCallRecorder` 保留（挂起时不 `clearRecords`，改为 resume 成功后清理） |

**这条是 v2 最大的实施空洞，v3 必须写死**：`graph.stream` 的空 inputs + `addStateUpdate` 合并 checkpoint state 是唯一可行路径，需在 P1 探针里一并验证。

## 6. 跨租户与数据正确性专项

### 6.1 租户上下文传播

- 发起侧：`StreamingAgentExecutor.configWithTenantSnapshot()` 已把 `TenantContextSnapshot` 放进 metadata，框架工具节点可恢复。
- **落单侧**：`doOnNext` 与 `blockLast` 同线程（全链路无 `subscribeOn/publishOn`），`restoreTenantContext(ctx)` 已生效，`createGraphRequest` 取当前上下文成立。但**必须用探针断言**（§8 第 3 项），因为框架工具节点确实跑在 `boundedElastic-*`（`AggregatedToolCallbackProvider.java:146-151` 注释），挂起帧的产出线程需实测确认。
- **saver 侧（真正的风险点）**：checkpoint 写入由框架内部调度线程触发，普通 `ThreadLocal` 无法跟随。必须在 saver 的 `getConnection()` 前用 metadata 里的快照显式 `apply()`，`finally` 清理。`TenantAwareDataSource.java:32-37` 缺上下文即 fail-fast，不会静默落 public —— 这是好事，但意味着**上下文缺失会直接让挂起失败**。
- **resume 侧**：不依赖请求线程残留，用审批单 `tenant_id` 反查 schema 构造完整快照后 `apply()`（对齐 `ToolApprovalConverger` 的教训：只 setSchema 会落 public + tenant_id=null）。
- 多实例：checkpoint 在租户 schema 内，`threadId` 在租户内解析，天然带租户边界。

### 6.2 threadId 命名（v2 方案时序上不可实现）

`PostgresSaver` 按 `thread_name` 查，且有唯一索引 `idx_%1$s_unique_lg4jthread_thread_name_unreleased ... WHERE is_released = FALSE`（`WorkflowDdl.java:129-130`，索引名带 schema 前缀；无前缀名只存在于 graph-core `PostgresSaver.initTable` 内置 DDL）。workflow 用 `wf:{tenantId}:{instanceId}`，每实例唯一，安全。

**v2 的 `ag:{tenant}:{session}:{toolCallId}` 不可实现**：`StreamingAgentExecutor.java:294-298` 在建流**之前**就已 `.threadId(sessionId)`，而 `toolCallId` 要等 LLM 产出 tool_calls 后（挂起帧）才存在，时序上拿不到。

修订：**发起侧一轮一值**

```
threadId = "ag:" + tenantId + ":" + sessionId + ":" + UUID.randomUUID()
```

- 在建流前生成，随 `RunnableConfig.threadId(...)` 下发，同时落 `tool_approval_request.thread_id` 供 resume 反查。
- 前缀 `ag:` 与 workflow 的 `wf:` 区分，便于排查与批量清理。
- 一次挂起可能含多个待审批工具（`toolFeedbacks` 为列表），此时**共用同一 threadId**（同一轮次），审批单各自带自己的 `toolCallId`。
- resume 用同一个 threadId 续跑，不重新生成。

> `thread_id` 列是 UUID，但 `PostgresSaver` 实际用 `thread_name` 做业务键、`thread_id` 由 `UUID.randomUUID()` 生成。因此非 UUID 的 `thread_name` 合法（`javap -c PostgresSaver` 实证）。

### 6.3 审批单 schema 扩展

`tool_approval_request` 现有列（`SchemaMigrationConfig.java:269-295`）：`id/tenant_id/tool_name/args_json/session_id/requester_user_id/status/result/requested_at/decided_at`。

**必须新增 6 列**（否则 resume 无法定位、状态机无法表达）：

| 列 | 类型 | 用途 |
|---|---|---|
| `tool_call_id` | `VARCHAR(128)` | 与 `InterruptionMetadata.ToolFeedback.id` 匹配，`validateFeedback` 要求一一对应 |
| `thread_id` | `VARCHAR(255)` | resume 时定位 checkpoint |
| `approval_mode` | `VARCHAR(16)` | `SYNC`（MCP 通道）/ `GRAPH`（方案 C），区分两条通道的审批单 |
| `resume_state` | `VARCHAR(16)` | `NONE/PENDING/RUNNING/DONE/FAILED`，**不复用 `result`** |
| `resume_attempts` | `INT DEFAULT 0` | 续跑重试计数 |
| `query_text` | `TEXT` | 挂起时的原 query，续跑落库用（§5.4.4） |

索引：`(tenant_id, thread_id)` 供 resume 反查；`(tenant_id, tool_call_id)` 唯一，保证 §4.3 幂等。

**存量迁移必须用 `ADD COLUMN IF NOT EXISTS`**：`SchemaMigrationConfig.java:270` 现为 `CREATE TABLE IF NOT EXISTS`，对已存在的表是 **no-op**，新增列不会落地，首次 GRAPH 落单即失败。项目先例是 `WorkflowDdl.java:75-76` 的 `ALTER TABLE ... ADD COLUMN IF NOT EXISTS`（`deploy-log.md:1523` 有明确结论）。故 DDL 改为：

```sql
CREATE TABLE IF NOT EXISTS %1$s.tool_approval_request ( ...原列... );
ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS tool_call_id VARCHAR(128);
ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS thread_id VARCHAR(255);
ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS approval_mode VARCHAR(16);
ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS resume_state VARCHAR(16);
ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS resume_attempts INT DEFAULT 0;
ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS query_text TEXT;
CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_tool_approval_toolcall
    ON %1$s.tool_approval_request (tenant_id, tool_call_id);
```

需同时改两处：`SchemaMigrationConfig`（存量租户）与 `TenantServiceImpl`（新建租户）。两处授权路径本就不同（bootstrap 是单表 GRANT，tenant 侧是 `ALL TABLES` + `DEFAULT PRIVILEGES`），**必须加跨文件 DDL 一致性断言测试**。

> 项目**不使用 Flyway**（`sql/migrations/README.md:5-9`），`SchemaMigrationConfig.java:454` 的「Flyway 已 exclude」注释已过期，本次不引入 Flyway。

### 6.4 审批鉴权（沿用既有 fail-closed）

`ToolApprovalController` 现有的「同租户 + 同发起用户」校验保留不变（`X-Tenant-Id` 请求头 + `UserContext`）。注意：已认证请求的 `TenantContext` 由 `TenantInterceptor.preHandle` 从 JWT 写入，不会为 null；风险不在鉴权，而在于 resume 内部构造的上下文是否**完整**（见 §6.1）。

整批决策接口额外校验：`decisions` 必须覆盖全部 PENDING 单，缺一即拒绝，任一不符抛异常，**不静默 fallback**。

### 6.5 幂等

- 落单幂等：`(tenant_id, tool_call_id)` 唯一索引 + `INSERT ... ON CONFLICT DO NOTHING` 后回查。
- 决策幂等：`UPDATE ... WHERE id=? AND status='PENDING'` 原子条件更新（现状已是）。
- resume 幂等：以 `status=APPROVED AND resume_state IN ('NONE','FAILED')` 作「待 resume」条件，用 `UPDATE ... SET resume_state='RUNNING', resume_attempts=resume_attempts+1 WHERE id=? AND resume_state IN ('NONE','FAILED')` 抢占；抢占失败即说明别的线程/实例在跑，直接返回。resume 成功后回填 `status='EXECUTED', resume_state='DONE'`。

### 6.6 超时与 checkpoint 回收

`ToolApprovalConverger` 超时转 DENIED（`ToolApprovalConverger.java:104-108`），但**不会 release checkpoint**，agent 侧会留下永不释放的孤儿 checkpoint。

修订（D2 选 (b)）：

1. Converger 对 `approval_mode=GRAPH` 的超时单，转 DENIED 后**一并触发 resume（注入 REJECTED/超时原因）**，让 graph 正常走完并 release thread。
2. **多实例互斥**：Converger 现为单实例单线程 30s 调度（`ToolApprovalConverger.java:58-63`），全仓无分布式锁，且 `:107` 用 `mapper.updateById(row)` 无 status 条件，跨实例会重复收敛 / 重复 resume → 高危工具可能执行两次。修订：
   - 收敛用条件更新 `UPDATE ... WHERE id=? AND status='PENDING'`，`rows==0` 即跳过。
   - resume 用 §6.5 的 `resume_state` 抢占。
   - 清理任务用 Redisson 分布式锁（项目已有 `RedissonClient`，`RagCacheManager.java:33`）做多实例互斥。
3. 新增独立 checkpoint 清理任务：按 `GraphCheckpoint.saved_at` 回收超过保留期的孤儿 checkpoint（对应 `GraphThread` 无业务引用的行），加 Redisson 锁。`GraphCheckpoint` 无 `is_released` 列，`release()` 在业务代码无调用，`WorkflowReconcileJob` 只清 workflow 审批单 —— 现无任何 checkpoint 清理任务，本项为净新增。
4. **超时耦合**：`approval.timeout-seconds=120 < stream.idle-timeout-seconds=180` 的既有约束（`application.yml:267-277`）在方案 C 下不再必要（挂起后连接已断），但续跑流仍受 `idleTimeoutSeconds` 约束，需确认续跑期间 LLM 长推理不会击穿。

## 7. 集成测试

参照 `WorkflowApprovalService` 补偿回滚 + `TenantAgentIsolationIT` 隔离红线：

1. **探针（P1/P2）**：最小图 + 一个需审批工具，在**运行时 classpath**（bootstrap 实际依赖 AF 1.1.2.2 + GC 1.1.2.2）验证挂起帧可见性、`blockLast` 返回值类型、`AGENT_MODEL_FINISHED` 时序、`addStateUpdate` 合并 checkpoint state 的可行性。**先跑此测试再动手实现**。
2. **挂起-批准-续跑闭环**：断言发 `APPROVAL_REQUIRED` + `SUSPENDED` 且不落库 → 整批 decide → 新 SSE resume 后工具真实执行、答案连续、`status=EXECUTED`。
3. **拒绝路径**：整批 REJECTED → resume 带 REJECTED → 断言工具**未执行**、拒绝原因进入回答。
4. **超时路径**：Converger 转 DENIED → resume 幂等拒绝 → checkpoint 被 release。
5. **跨租户隔离红线**：租户 A 的审批单，租户 B 无法 decide、无法 resume 到 A 的 checkpoint。
6. **thread 不串轮**：同一 sessionId 连续两轮挂起，断言两次 `threadId` 不同、checkpoint 互不覆盖。
7. **双通道不回归**：`AgentToolRegistry.executeTool`（MCP）通道仍需同步审批（断言高危工具未经审批不放行）；工作流工具走图内挂起通道。
8. **并发幂等**：同一 threadId 并发 decide，只有一次成功；重复 resume 不重复执行工具（`resume_state` 抢占）。
9. **补偿回滚**：resume 失败时 `status` 保持 `APPROVED`、`resume_state='FAILED'`（可重试），不留「已批准但永不续跑」的悬挂单。
10. **resume API 负向断言**：`.resume()` / `.withResume()` 必抛 `IllegalArgumentException("Human feedback metadata must be of type InterruptionMetadata.")`，固化为回归测试（替代 v2 的 P3）。
11. **整批约束**：只提交部分 `decisions` 时接口 400 拒绝；若强行续跑，`validateFeedback` 返回 false 重新挂起（断言不重复落 PENDING 单）。
12. **总开关**：`agent.approval.enabled=false` 时零挂起、`AgentApprovalToolRegistry` 返回空集。
13. **skillsHook 不丢**：默认配置下 `SkillsAgentHook` 仍生效（技能可被调用）。
14. **前端收尾语义**：`SUSPENDED` 时前端不误报「回答中断」，且保留审批轮询。
15. **DDL 一致性**：`SchemaMigrationConfig` 与 `TenantServiceImpl` 两份 DDL 的列/索引集合一致；对存量 schema 执行 `ADD COLUMN IF NOT EXISTS` 后新列存在。

## 8. 探针与自测步骤（探针先行，不改业务代码）

1. **运行时 classpath 探针**：用 bootstrap 实际依赖起最小图 + 单个需审批工具，断言 P1（挂起帧是否为流元素）、`blockLast` 返回值类型、P2（`AGENT_MODEL_FINISHED` 时序）。
2. **resume 契约探针**：构造含**全部** `ToolFeedback`（每个 `result` 非空）的完整 `InterruptionMetadata`，用 `RunnableConfig.builder().threadId(T).addHumanFeedback(im).build()` 续跑，断言 APPROVED 时工具真实执行、REJECTED 时工具未执行；并固化 `.resume()`/`.withResume()` 抛异常的回归断言。
3. **租户上下文探针**：在框架调度线程与 `doOnNext` 线程分别打印 `TenantContext.getSchema()/getTenantId()`，验证 checkpoint 写入与落单侧能否取到上下文；若不跟随，在 saver 与落单侧显式 `apply` 完整快照。
4. **state 合并探针**：验证 `graph.stream(空 inputs, addStateUpdate(合并后的 checkpoint state))` 能让 ReAct 从挂起点继续，且原 query/messages 可重建。
5. **线程与超时探针**：测量新 SSE resume 的线程占用，确认续跑流复用 `idleTimeoutSeconds` / `overallTimeoutMinutes`。
6. **DDL 探针**：对存量 `tenant_%` schema 执行 `ADD COLUMN IF NOT EXISTS`，验证 RLS policy / GRANT / 新增唯一索引；补两处 DDL 一致性断言测试。

## 9. 改动清单

| 模块 | 文件 | 动作 |
|---|---|---|
| tenant | 新增 `db/TenantAwareDataSource`（自 workflow 迁移） | 新增/迁移 |
| tenant | pom **不加** graph-core | 不变 |
| workflow | 删除 `engine/TenantAwareDataSource`；`WorkflowGraphRegistry` 改 import | 改 |
| workflow | `engine/TenantAwarePostgresSaver`、`engine/WorkflowStateSerializer` 保留 | 不变 |
| agent | 新增 `checkpoint/AgentTenantPostgresSaver`（含 `ensureTablesForCurrentTenant` 同语义） | 新增 |
| agent | 新增 `checkpoint/AgentGraphStateSerializer`（与 workflow 侧同口径，加一致性测试） | 新增 |
| agent | 新增 `approve/AgentApprovalToolRegistry`（受 `approval.enabled` 约束） | 新增 |
| agent | 新增 `approve/AgentApprovalResumeService`（重建 InterruptionMetadata + 抢占 + 续跑） | 新增 |
| agent | `config/AgentFactory`：`Builder.saver(...)` + `hooks(List.of(skillsHook, hitlHook))` | 改 |
| agent | `stream/AgentStreamEventType`：+`APPROVAL_REQUIRED`、`SUSPENDED` | 改 |
| agent | `stream/AgentStreamEvent`：+`requestId`/`toolCallId`/`threadId`/`argsPreview`（5 处工厂同步改） | 改 |
| agent | `stream/NodeOutputMapper`：**前置**识别 `InterruptionMetadata`；新增 `extractApproval` 返回自有 `ApprovalFrame` | 改 |
| agent | `executor/StreamingAgentExecutor`：挂起分支落单 + 发事件 + `SUSPENDED` 收尾；threadId 一轮一值 | 改 |
| agent | `approve/ToolApprovalService`：新增 `createGraphRequest(...)`（**不注册 latch**）；`await` 保留给 SYNC 通道 | 改 |
| agent | `approve/ToolApprovalStatus`：+`APPROVED`，`EXECUTED` 语义收窄 | 改 |
| agent | `approve/ToolApprovalRequest`：+6 字段 | 改 |
| agent | `approve/ToolApprovalConverger`：条件更新 + GRAPH 单超时触发 resume（Redisson 互斥） | 改 |
| agent | 新增 `checkpoint/CheckpointReclaimJob`（按 `saved_at` 清理，Redisson 锁） | 新增 |
| rag | `config/AggregatedToolCallbackProvider`：**移除 `await`**，保留 fail-closed 兜底判定 | 改 |
| agent | `tool/AgentToolRegistry.executeTool`：**不改**（保留同步审批） | 不变 |
| web | `controller/ToolApprovalController`：+`/{threadId}/decide` 整批接口；旧接口限定 `mode=SYNC` | 改 |
| web | `controller/ChatController`：+`/api/chat/agent/resume`（SSE）；`SUSPENDED` 不落库（现有逻辑已满足，需加断言） | 改 |
| web | `templates/index.html`：消费 `APPROVAL_REQUIRED`/`SUSPENDED`；`sawDone` 判定、轮询保留、工具卡状态 | 改 |
| bootstrap | `SchemaMigrationConfig`：`tool_approval_request` +6 列（`ADD COLUMN IF NOT EXISTS`）+ 索引 | 改 |
| tenant | `TenantServiceImpl`：同 DDL 同步改 | 改 |
| 测试 | §7 十五类 + §8 六项探针 | 新增 |

## 10. 风险与边界

- **P1/P2 未验证**：任一不成立即回退方案 A 的轮询提示层，不强行推进。这是本方案最大的不确定性。
- **两份 saver + 两份 serializer 需保持同步**：agent 与 workflow 各一份，表结构一致但代码分叉，框架升级需同步改两处。已用一致性测试守卫。
- **续跑答案需新 SSE 请求**：原连接已断，用户需在 approve 后由前端自动发起 resume 请求。前端状态机复杂度上升，但换来缺陷 A 真正消除。
- **checkpoint 增长**：新增清理任务，需 Redisson 锁保证多实例不重复清理。
- **`SUSPENDED` 语义新增**：前端与任何下游消费者需识别新事件类型，旧前端收到未知类型会被 if/else 链忽略而非报错。
- **`AgentStreamEvent` record 破坏面**：加 4 个字段，5 处静态工厂必须同步改，否则编译失败。
- **resume 的 state 重建**（§5.4.4）是本方案实施难度最高的一环，`addStateUpdate` 合并 checkpoint state 必须由探针先验证。

## 11. 验收口径

1. 探针 P1/P2 全部通过（**前置门槛**，运行时 classpath）。
2. 受影响模块 `mvn -o compile` 通过。
3. scoped 单测：`ToolApprovalServiceTest`、`NodeOutputMapperTest`（新增 `InterruptionMetadata` 用例）、`ToolApprovalStatus` 状态机、新增 resume 相关单测全绿。
4. 集成测试 §7 第 2~15 项通过。
5. 全链路走读：`APPROVAL_REQUIRED` → 前端 awaiting → 整批 decide → 新 SSE resume → 答案落库闭环。
6. 门禁 `scripts/verify.sh` 实跑 exit=0。`VERIFY_BASE` 由 `.githooks/pre-push:26-28` 从 stdin 的 `<remote_oid>` 注入；手工执行时回退 `@{upstream}`（`scripts/verify.sh:48`），不能表述为「当前 tip」。

## 12. 修订记录

### v1 → v2

| 编号 | v1 问题 | v2 修订 |
|---|---|---|
| S1 | 版本号写 1.1.2.2（实为 agent-framework 1.1.2.0） | §2.2 更正并说明依赖树 |
| S2 | 未发现 `InterruptionMetadata` 不是 `StreamingOutput`，挂起帧会被静默丢弃 | §2.3-1、§5.1 前置识别 |
| S3 | 直接用 sessionId 作 threadId，撞 `thread_name` 唯一索引导致串轮 | §6.2 改为带 toolCallId 的 threadId |
| S4 | 笼统「移除 await」，会让 MCP 通道审批门失效 | §4.1 双通道分开处置表 |
| S5 | 未定义挂起时落 PENDING 单的位置（Hook 无扩展点） | §4.3 落到 `StreamingAgentExecutor` 流消费侧 |
| W1 | saver 与 DataSource 一起下沉 tenant，把 graph-core 拉进 tenant | §3 拆分归属 |
| W2 | 「挂起发 DONE」与 `ChatController` 无条件落库矛盾 | §5.2 新增 `SUSPENDED` |
| W3 | resume 无发起方与接口 | §5.4 approve/deny 同步触发 resume |
| W4 | `ToolFeedback.id` 需匹配 tool_call id，但无持久化列 | §6.3 新增列 |
| N1 | 挂起后工具卡停「执行中」、FIFO 队列残留 | §5.2 前端按 `SUSPENDED` 覆盖状态 |
| N2 | 多工具批量语义未定 | §10 D3 |
| N3 | 超时转 DENIED 不 release checkpoint | §6.6 |
| N4 | 两条 saver 注册路径冲突 | §4.2 只用 `Builder.saver(...)` |
| N5 | `WorkflowStateSerializer` 归属未定 | §3 下沉为 `TenantGraphStateSerializer` |
| N6 | 状态栏「已实证」过于乐观 | 头部状态改为「部分实证 + 待验证」 |

### v2 → v3（依据评审报告，9 项阻断 + 8 项缺口 + 8 项事实偏差）

| 编号 | v2 问题 | v3 修订 |
|---|---|---|
| B1 | `withResume()` 不在 `Builder` 上；`withResume()`/`resume()` 都写字符串占位符，`interrupt()` 必抛异常 | §2.2/§2.3-6/§5.4.3 改为 `addHumanFeedback(完整 InterruptionMetadata)`；P3 移出待验证项，改回归断言 |
| B2 | 状态机无 `APPROVED`，`status=APPROVED AND result IS NULL` 永不匹配；`result` 已被占用 | §5.4.1 四态 + `resume_state`/`resume_attempts` 独立字段 |
| B3 | `WorkflowStateSerializer` 下沉 tenant 会编译失败（tenant 无 graph-core） | §3 改为两侧各留一份 + 一致性测试 |
| B4 | `CREATE TABLE IF NOT EXISTS` 对存量表是 no-op，新列不落地 | §6.3 改 `ADD COLUMN IF NOT EXISTS` + 双份 DDL 一致性断言 |
| B5 | 只 `createRequest` 不 `await` 会让 `waiters` latch 永久泄漏 | §4.3 新增 `createGraphRequest(...)`，不注册 latch |
| B6 | `threadId` 含 `toolCallId` 时序上不可生成 | §6.2 改为发起侧一轮一值 UUID，落 `thread_id` 列 |
| B7 | 续跑落库参数（query/messages/answer/tokens）无来源；同步 resume 把阻塞搬到 Web 线程 | §5.4.3/§5.4.4 改 D1(b) 新 SSE 发起 + 明确各参数重建来源 |
| B8 | 「落单在池线程内 `TenantContext` 已恢复」未经证实；saver 侧线程上下文才是真风险 | §6.1 区分落单侧（降为探针项）与 saver 侧（显式 apply 快照） |
| B9 | 逐单审批会因 `validateFeedback` 整批约束无限重复挂起 | §5.4.2 整批决策接口；D3 从待决项改为硬约束 |
| B10 | 前端 `sawDone===false` 误报「回答中断」、3s 轮询被停；`ChatController` 无显式 `complete()` | §5.2 前端状态机改造清单 + executor 显式 complete |
| G1 | `hooks(hitlHook)` 会丢 `SkillsAgentHook`；并集装配绕过 `approval.enabled` 总开关 | §4.2 保留 skillsHook 并定序；集合装配受总开关约束 |
| G2 | 工作流工具被误归入图外通道 | §4.1 表格更正，图外只剩 MCP |
| G3 | `TenantContextSnapshot.of()` 只恢复 tenantId+schema，userId/sessionId 为 null | §5.4.3 用完整快照构造 |
| G4 | Converger 无分布式锁、`updateById` 无 status 条件，跨实例重复收敛/重复 resume | §6.6 条件更新 + `resume_state` 抢占 + Redisson 锁 |
| G5 | `StreamingAgentExecutor` 直接 `instanceof` 框架类型，破坏「唯一出口」铁律；record 5 处工厂需同步改 | §5.1 `extractApproval` 返回自有 `ApprovalFrame`；§5.3 明示破坏面 |
| G6 | 探针未指定运行时 classpath；版本归属错误（graph-core 非传递引入） | §2.2 版本归属更正 + 探针必须在 bootstrap classpath |
| G7 | P1 兜底方案「流终止后读 checkpoint」成本高 | §2.4/§5.1 优先用 `blockLast` 返回值判类型 |
| G8 | D4「保持连接」不可行（`idleTimeoutSeconds` 是相邻事件间隔超时） | §5.2/§5.4 立即 complete |
| F1 | `approvalOn` 位置写错（在 `HumanInTheLoopHook$Builder`） | §2.2 更正 |
| F2 | `index.html` 是 if/else 链，无 `switch`/`default` | §5.2 更正依据 |
| F3 | 方案 B 否决理由写「明文落库」（实际已脱敏，冲突是脱敏值无法重放） | §1 更正 |
| F4 | `await()` 阻塞线程描述不准（实际阻塞在 `boundedElastic-*`） | §1 更正 |
| F5 | 索引名未带 schema 前缀 | §6.2 更正 |
| F6 | 「项目铁律禁并行工具」在 iron-rules 中不存在（实为 `AgentFactory.java:125-128` 注释） | §2.3/§6.2 更正引用来源 |
| F7 | VERIFY_BASE「当前 tip」表述不精确 | §11 更正 |
| F8 | `WorkflowDdl` 位置与「Flyway 已 exclude」过期注释 | §6.3 更正 |

### v3 待决项收敛结果

| 编号 | 原待决 | v3 裁定 |
|---|---|---|
| D1 | 续跑答案如何呈现 | **(b)** 前端 approve 后重发带 `resumeThreadId` 的 SSE，复用现有链路，真正消除线程阻塞 |
| D2 | 孤儿 checkpoint 回收 | **(b)** 本次实现按 `saved_at` 清理任务 + Redisson 多实例互斥 |
| D3 | 多工具批量审批 | **删除待决项**，改为「整批决策」硬约束（`validateFeedback` 已裁定） |
| D4 | `SUSPENDED` 后 SSE 连接 | **立即 complete**（保持连接必被 `idleTimeoutSeconds` 击穿） |

v3 不再保留待决项，仅剩 §2.4 的 P1/P2 两项探针。