# Agent 可选工作流（DB 定义 + JSON DSL + 租户级 Agent 实例）设计

- **版本**：v1.2
- **日期**：2026-10-27
- **状态**：DRAFT_FOR_REVIEW（v1.0 四节设计经用户逐节确认后，自审发现「租户级定义 × 全局工具注册表」冲突，用户拍板选每租户一套 ReactAgent 实例，v1.1 据此重构 §2/§4/§5/§6/§7/§8；v1.2 为写实现计划做事实核查，补掉 4 处可行性偏差：条件边无承载抽象（§3.3）、end 输出无约定键（§3.2）、异常类型与 HTTP 语义写错（§6）、改造面漏 3 个测试文件（§5.5））
- **范围**：第一期。画布编辑器、版本管理、SSE 节点进度、失败步骤重试明确推迟到第二期。
- **关联文档**：
  - `2026-10-19-workflow-infra-design.md` —— 本设计的地基。其 §1.3 非目标列的「JSON 图定义 / 动态图（本期图由 Java 代码定义）」正是本设计要补的那一块。
  - `2026-09-19-approval-gate-design.md`、`2026-09-14-human-in-the-loop-design.md` —— 审批门语义来源。
  - `2026-10-01-agent-stream-and-trace-design.md` —— 流式与工具轨迹的线程模型约束来源（§5.6 依赖它）。
  - `.gientech/harness/iron-rules.md` R1/R2/R3/R4、`.gientech/harness/api-contracts.md`。
- **外部参照**：`D:/code/workflow-engine`（README 顶部已声明被征用停更，架构迁往 bifrost-ai-platform）。仅借鉴其画布 JSON 形态与 `GraphBuilder` 的边路由/变量命名约定，**不引入**其 `engine/api` 契约层（`NodeSchema`/`AbstractNode`/`NodeResult`）。

---

## 0. 决策记录（用户已确认）

| # | 决策点 | 结论 |
|---|---|---|
| D1 | 总体节奏 | **分两期**：第一期打通「定义持久化 + JSON DSL 编译 + Agent 选工作流」，验证价值后第二期再做画布 |
| D2 | 第一期持久化深度 | **登记表 + 图结构（节点/边 JSON）都入库**，新增编译层把 JSON 编译成可执行图；第一期不做前端编辑器 |
| D3 | 节点类型集 | **中等集**：`start`/`end`/`llm`/`condition`/`tool`/`interrupt` + `knowledge`/`template`/`setvar`/`http` + `agent`（图内可再调工具） |
| D4 | Agent 选择机制 | **工作流包装成 `AgentTool`**，与现有工具同走 ReactAgent function-calling；并保留「工作流内部可再调工具」的 `agent` 节点 |
| D5 | 定义的多租户归属 | **完全租户级**：定义表建在每租户 schema 内，各租户自建自管，互不可见 |
| D6 | 第一期附加项 | 版本/发布状态机、SSE 节点级进度、失败步骤人工重试 **全部推迟**（用户选「都不要，只做最小链路」） |
| D7 | 引擎选型 | **不引入新引擎、不复用 document pipeline**，在既有 `company-rag-workflow` 底座上加 DSL 层 |
| D8 | 租户隔离与工具注册冲突 | **每租户一套 ReactAgent 实例**（按 tenantId 缓存，工具集只含该租户可见工具）。隔离最干净、LLM 能看到本租户具体工作流；代价是 ReactAgent 由单例 Bean 改为多实例缓存 |

---

## 1. 背景与目标

### 1.1 现状（实码证据）

**已有的一半：**

- `company-rag-workflow` 是已落地的通用编排底座，不是雏形：
  - `engine/WorkflowGraphRegistry.java` —— 按 `(graphId, tenantId)` 双键缓存 `CompiledGraph` + `TenantAwarePostgresSaver`；`getOrCompile()` 要求当前线程有 `TenantContext`（R1 惰性编译）。
  - `engine/NodeAction.java` —— 业务节点黑盒接口，`nodeId() + apply(OverAllState)`，`asAsync()` 桥接框架 `AsyncNodeAction`。
  - `service/WorkflowInstanceService.start/resume` —— 预取实例 id → `threadId = wf:{tenantId}:{instanceId}` → `invokeAndGetOutput` → 命中 `InterruptionMetadata` 则置 `INTERRUPTED` 并自动建审批任务。
  - `service/WorkflowApprovalService` + `job/WorkflowReconcileJob` —— 审批建单/裁决/续跑 + 超时对账。
  - 生产业务图 `doc-publish-approval`（`company-rag-web/.../web/workflow/DocPublishWorkflowConfig.java`）。
- Agent 侧：`agent/tool/AgentToolRegistry` 构造时注入 `List<AgentTool>` 自动注册，带 public `register/remove` 与 `volatile int version`；`rag/config/AggregatedToolCallbackProvider` 桥接成 Spring AI `ToolCallback`，并内嵌审批门与租户上下文还原。

**缺的一半：**

- **图定义 100% 写在 Java 代码里**（`@Configuration` + 匿名 `GraphDef`），全仓无流程定义文件、无 DSL、无定义表。`WorkflowGraphRegistry.defs` 是 `ConcurrentHashMap`，`register(GraphDef)` 只吃 Java 对象，无失效/热更机制。
- **工作流不是 Agent 可选的能力**。`AgentConfig.java:96-120` 的 systemPrompt 只让 LLM 在 Tool/Skill 之间选；`rag/router/` 的规则式意图识别三件套（`IntentType`/`IntentRecognizer`/`ChatRouter`）已 `@Deprecated` 且全仓无生产调用方。
- 前端无任何图形编辑器（`antv|x6|logicflow|bpmn|dagre` 全 0 命中），页面是 Vue 3 + Element Plus CDN 单文件内联，无构建工具。

### 1.2 目标

让**租户自己描述的、以 JSON 存储的多步骤流程**成为 Agent 可以像调用工具一样选中并执行的能力：

1. 定义以 JSON 存进租户 schema 内的表，可增删改查、可启停。
2. 新增 DSL 编译层，把 JSON 编译成既有 `WorkflowGraphRegistry.GraphDef`，复用全部 checkpoint / 中断 / 审批 / 租户隔离能力。
3. 每个「已启用」定义在**该租户的** Agent 工具集中呈现为一个工具，LLM 依据 `description` + `input_schema` 自主决定是否选用；**其他租户的 LLM 完全看不到它的存在**。
4. 第二期画布只需替换「谁来生产这份 JSON」，内核零改动。

### 1.3 非目标（YAGNI，本期不做）

- 前端可视化画布（节点库 / 属性面板 / 连线编辑 / 工具栏）。
- `NodeSchema` 元数据驱动的前端表单渲染与参数校验一体化（workflow-engine 的做法；第一期无前端消费者，属提前支付复杂度）。
- 定义版本管理、草稿/发布/下线状态机、回滚、灰度。
- 执行过程 SSE 节点级进度推送。
- 失败步骤的人工定位与 `retry-step`（document pipeline 已有该语义，第二期移植）。
- 并行/扇出/循环节点（见 §3.4 硬约束）。
- `code`/`database`/`extractor`/`classifier`/`text` 节点。
- 平台级共享定义与租户覆盖。

---

## 2. 整体架构与模块边界

### 2.1 调用全景

```
租户用户 ──► ChatController ──► RagAgentService ──► StreamingAgentExecutor
                                                          │ 按 TenantContext 取 Agent
                                                          ▼
                                              TenantReactAgentProvider（新增）
                                              tenantId → ReactAgent 实例缓存
                                                          │
                                        ┌─────────────────┴──────────────────┐
                                        │ 该租户工具集 = 共享工具 + 本租户工作流工具 │
                                        └─────────────────┬──────────────────┘
                                                          ▼
                                    AggregatedToolCallbackProvider（改造：租户维度取工具）
                                              │                        │
                                    共享 AgentTool              WorkflowTool（新增）
                              execute / database_query /   该租户每个「已启用」定义 = 一个工具
                              searchKnowledgeBase / MCP              │
                                                          WorkflowDefinitionService（租户级定义）
                                                                     │
                                                          JsonGraphCompiler：GraphSpec → GraphDef
                                                                     │
                                                          WorkflowGraphRegistry（现有 + invalidate）
                                                                     │
                                                          WorkflowInstanceService.start / resume（现有）
                                                          PostgresSaver checkpoint + interruptBefore 人工门
```

### 2.2 依赖现实与代码落点

实际 pom 依赖（逐 pom 校验，与 `scripts/check-module-deps.sh` 白名单一致）：

```
workflow → common, tenant          agent → common, tenant
rag      → agent, common, document, mcp-client, tenant
web      → agent, document, rag, tenant, workflow
```

**两条决定性的边界事实：**

1. `agent` 与 `rag` 都不依赖 `workflow`，`workflow` 也不能依赖它们（否则成环，R1 直接违规）。因此 `WorkflowTool implements AgentTool`（`AgentTool` 在 agent 模块）**只能落在 web** —— web 是唯一同时依赖 `workflow` + `agent` + `rag` 的模块，且已有先例：生产业务图 `DocPublishWorkflowConfig` 就注册在 web。
2. 反之，agent 侧需要的「租户维度工具视图」「租户级 Agent 实例」等能力，通过**接口定义在 agent、实现落在 rag/web** 的 SPI 方式注入，与 `AgentToolRegistry` 收集 `List<AgentTool>` 同构。

**第一期不修改任何模块间依赖方向**，`scripts/check-module-deps.sh` 必须保持通过。唯一新增的是第三方库依赖（§8.1）。

| 模块 | 新增内容 |
|---|---|
| `company-rag-common` | `constant/WorkflowDefinitionDdl`（DDL 单一来源）、`event/WorkflowDefinitionChangedEvent` |
| `company-rag-agent` | `tool/TenantToolSource`（SPI）、`tool/TenantToolCallbackProvider`（SPI）、`executor/TenantReactAgentProvider`（SPI）、`config/AgentFactory`（由现 `AgentConfig` 的 Bean 方法改造）、`config/TenantAgentCache`（有界缓存实现） |
| `company-rag-workflow` | `dsl/` 包（DSL 模型、校验器、handler SPI、编译器、变量解析器、`HandlerContext`）、`WorkflowDefinitionService`、定义实体与 Mapper、能力无关 handler ×8、`WorkflowGraphRegistry` 新增 `hasDef()`/`invalidate()` 与 `GraphDef.conditionalEdges()`（§3.3，向后兼容）、`WorkflowKeys.FINAL_OUTPUT`（§3.2）、`resilience4j-spring-boot3` 库依赖 |
| `company-rag-rag` | `AggregatedToolCallbackProvider` 改造为支持租户维度取工具；`TenantToolCallbackProvider` 实现；删除 `ReactAgentToolRefresher`（反射刷新通道，§4.3） |
| `company-rag-web` | `WorkflowTool`、`WorkflowToolSource`（实现 `TenantToolSource`）、跨模块 handler ×3、`WorkflowDefinitionController` |
| `company-rag-bootstrap` | `SchemaMigrationConfig` 新增 `migrateWorkflowDefinitionTable()` |

### 2.3 节点 handler SPI 与归属

`knowledge` 要调 rag 的检索、`tool`/`agent` 要调 agent 的工具注册表，而 workflow 不能依赖 rag/agent。解法：

- **接口 `NodeSpecHandler` 定义在 workflow**（返回 workflow 的 `NodeAction`）。
- **能力无关的 handler 放 workflow**：只依赖 Spring bean（`ChatModel`、`RestClient`、SpEL）或纯 state 操作。
- **需要 rag/agent 能力的 handler 放 web**：web 同时看得到三方，实现 workflow 的接口不违规。
- **靠 Spring 注入 `List<NodeSpecHandler>` 自动收集**，新增节点类型零注册代码。

| type | 实现类 | 模块 | 注入能力 |
|---|---|---|---|
| `start` / `end` | `StartNodeHandler` / `EndNodeHandler` | workflow | 无 |
| `interrupt` | `InterruptNodeHandler` | workflow | 无（靠 `interruptBefore` 生效，节点体只写 note 到 state） |
| `llm` | `LlmNodeHandler` | workflow | `ChatModel` + 熔断（§8.1） |
| `condition` | `ConditionNodeHandler` | workflow | `SpelExpressionParser`（受限 `SimpleEvaluationContext`） |
| `http` | `HttpNodeHandler` | workflow | `RestClient` + 熔断（§8.1）+ 域名白名单（S3） |
| `template` / `setvar` | `TemplateNodeHandler` / `SetVarNodeHandler` | workflow | 无 |
| `knowledge` | `KnowledgeNodeHandler` | **web** | rag 检索服务 |
| `tool` | `ToolNodeHandler` | **web** | `AgentToolRegistry`（排除工作流工具，见 S5） |
| `agent` | `AgentNodeHandler` | **web** | `ReactAgent`（图内再跑一轮 ReAct，D4 要求的能力） |

`HandlerContext` 是 workflow 侧 handler 获取外部能力的唯一入口，内部按需懒取 Spring bean，避免 workflow 出现对 rag/agent 类型的编译期引用。

### 2.4 与既有 Java 注册路径的关系

`JsonGraphCompiler` 的产物就是 `WorkflowGraphRegistry.GraphDef`，即「另一种 GraphDef 来源」。既有 `doc-publish-approval` 与 `demo-approval` 的注册路径与语义**零改动**，不参与 DSL 迁移；它们也不作为 Agent 可选工具暴露（内置业务图不面向终端用户）。

---

## 3. 数据模型与 DSL

### 3.1 新表 `workflow_definition`

DDL 单一来源放 `company-rag-common/.../constant/WorkflowDefinitionDdl.java`，与 `WorkflowDdl` 同款索引式 `%1$s` 模板（**切勿改成普通 `%s` 多参展开**，`WorkflowDdl` 注释已记录该坑）。

```sql
CREATE TABLE IF NOT EXISTS %1$s.workflow_definition (
    id            BIGSERIAL PRIMARY KEY,
    tenant_id     BIGINT NOT NULL,
    graph_id      VARCHAR(128) NOT NULL,   -- 与代码注册图共享同一命名空间
    name          VARCHAR(255) NOT NULL,
    description   VARCHAR(1000),           -- LLM 判断「该不该选这个工作流」的唯一依据
    input_schema  TEXT,                    -- JSON Schema，直接作为 AgentTool.getParameterSchema()
    spec_json     TEXT NOT NULL,           -- 节点/边 DSL
    status        VARCHAR(32) NOT NULL,    -- 第一期仅 ENABLED / DISABLED
    created_at    TIMESTAMP DEFAULT now(),
    updated_at    TIMESTAMP DEFAULT now()
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_wf_def_graph_id ON %1$s.workflow_definition (graph_id);

ALTER TABLE %1$s.workflow_definition ENABLE ROW LEVEL SECURITY;
ALTER TABLE %1$s.workflow_definition FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS tenant_isolation_wf_definition ON %1$s.workflow_definition;
CREATE POLICY tenant_isolation_wf_definition ON %1$s.workflow_definition
    FOR ALL TO company_rag_app
    USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id());
GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.workflow_definition TO company_rag_app;
GRANT USAGE, SELECT ON SEQUENCE %1$s.workflow_definition_id_seq TO company_rag_app;
```

**两处挂载（缺一即存量租户 500）**：`TenantServiceImpl.createTenantSchema` 与 `SchemaMigrationConfig.migrateWorkflowDefinitionTable()`。应用身份对租户 schema 只有 USAGE 无 CREATE，**不可能运行时自建**（`WorkflowDdl:74-77` 已实证 42501）。

三个刻意取舍：

1. **`graph_id` 租户内唯一，且与代码注册图共享命名空间**。好处是 `WorkflowGraphRegistry` 缓存键无需改造；代价是可能与内置图撞名。Service 层创建前检查 `registry.hasDef(graphId)`，撞内置名抛 `BizException(409, ...)`（HTTP 仍 200，冲突码在 `R.code`，见 §6），**不允许覆盖内置图**。
2. **不建 version / 草稿态**（D6）。但 `spec_json` 变更后必须让编译缓存与租户 Agent 实例同时失效（§3.4、§5.5）。
3. `description` 与 `input_schema` 决定 Agent 能否正确选中，创建/更新接口强制 `description` 非空、`input_schema` 为合法 JSON Schema。

### 3.2 DSL JSON 形态

```json
{
  "nodes": [
    {"id":"start_1","type":"start","name":"开始","config":{}},
    {"id":"kb_1","type":"knowledge","name":"知识库检索",
     "config":{"query":"{{input}}","topK":5,"maxPerDoc":2}},
    {"id":"llm_1","type":"llm","name":"生成回答",
     "config":{"userPrompt":"基于上下文{{kb_1_output}}回答{{input}}","temperature":0.3}},
    {"id":"gate_1","type":"interrupt","name":"人工审核",
     "config":{"approverRole":"manager","note":"对外发送前审核"}},
    {"id":"end_1","type":"end","name":"结束","config":{"outputVariable":"llm_1_output"}}
  ],
  "edges": [
    {"id":"e1","source":"start_1","target":"kb_1"},
    {"id":"e2","source":"kb_1","target":"llm_1"},
    {"id":"e3","source":"llm_1","target":"gate_1"},
    {"id":"e4","source":"gate_1","target":"end_1"}
  ]
}
```

命名约定沿用 workflow-engine，第二期画布可直接复用：

- 节点输出写回 state 的键为 `<nodeId>_output`。
- 条件路由键为 `_route_<nodeId>`。
- 最终输出键为 **`__final_output__`**（新增 `WorkflowKeys.FINAL_OUTPUT`）。**这是必需的，不是可选便利**：`WorkflowInstanceService` 的 `WorkflowResult.completed(instanceId, out)` 里 `out` 是框架 `NodeOutput`，`EndNodeHandler` 若不把 `config.outputVariable` 指向的值显式写进一个**约定键**，`WorkflowTool` 就没有任何稳定途径从 `NodeOutput.state()` 里取到「用户指定的那个变量」。故约定：`EndNodeHandler` 读 `outputVariable` → 取该键的 state 值 → 以 `__final_output__` 写回；`WorkflowTool` 只认 `__final_output__`。
- 中断审核意见键为 `review_<nodeId>`（对齐 workflow-engine 的坑：只认单一入参键会让模板静默渲染成空串，需同时接受 `userInput` 与 `review` 两个入参键）。
- `interrupt` 节点的 `approverRole` 进入 `GraphDef.nodeRoles()`，由现有 `registry.approverRoleOf()` 消费，审批时 fail-closed 校验角色。

### 3.3 边路由规则（比 workflow-engine 收窄）

| 类型 | 判定 | 编译产物 |
|---|---|---|
| 简单边 | 单出边，或全部指向 `end` | `sg.addEdge(from, to)` |
| 条件边 | 多出边且存在 `sourceHandle` | `addConditionalEdges`，读 state 的 `_route_<nodeId>` |
| 无条件扇出 | 多出边且全部无 `sourceHandle` | **校验期直接拒绝** |

**前置改造（阻塞项，实证）：** 现有 `WorkflowGraphRegistry.GraphDef` **承载不了条件边** —— 内部类 `Edge` 只有 `from`/`to` 两个 public 字段，`compile()` 里只有 `sg.addEdge(e.from, e.to)`，全类无 `addConditionalEdges` 调用。框架侧 `StateGraph.addConditionalEdges(String, AsyncEdgeAction, Map<String,String>)` 可用（`AsyncEdgeAction extends Function<OverAllState, CompletableFuture<String>>`，返回串经 mapping 映射到目标节点）。

因此 `GraphDef` 需**向后兼容地扩展**（default 方法，既有 `doc-publish-approval` / `demo-approval` 与 `WorkflowGraphRegistryTest` 零改动）：

```java
/** 条件边：运行时按 routeKey 的 state 值在 mapping 中选路。默认空，既有 Java 图不受影响。 */
default List<ConditionalEdge> conditionalEdges() {
    return List.of();
}

class ConditionalEdge {
    public final String from;
    /** state 键，约定为 _route_<nodeId>，其值即目标节点 id */
    public final String routeKey;
    /** 候选目标节点 id；编译成 identity mapping（路由值 -> 节点 id） */
    public final List<String> targets;
}
```

`compile()` 在既有 `for (Edge e : def.edges())` 之后追加一段：对每条 `ConditionalEdge` 调

```java
sg.addConditionalEdges(ce.from,
        AsyncEdgeAction.edge_async(s ->
                s.value(ce.routeKey).map(String::valueOf).orElse(ce.targets.get(0))),
        ce.targets.stream().collect(Collectors.toMap(t -> t, t -> t)));  // identity mapping
```

注意 `OverAllState` 有两个重载：`<T> Optional<T> value(String)` 与 `<T> T value(String, T)`，只有前者支持 `.map(...)`。**兜底取 `targets.get(0)`**（而非抛异常）：路由缺失时走第一个分支，与 workflow-engine 行为一致，避免整条工作流因一个未覆盖的分支值直接 FAILED。

禁并行不是「暂不支持」，而是硬约束：`AgentConfig.java:89-93` 明确禁止开启 `parallelToolExecution` 与图内并行节点——流式链路、`ToolCallRecorder`、租户上下文透传全部按「同一线程顺序记录」设计。`GraphSpecValidator` 把该形态列为拒绝项。

### 3.4 校验时机与两级失效

`GraphSpecValidator` 静态校验，**在保存/更新时执行，失败即拒绝落库**，错误信息带节点 id：

- 有且仅有一个 `start`，至少一个 `end`；
- 边两端节点必须存在；无孤立节点；
- `interrupt` 节点必须有 `approverRole`；
- `{{var}}` 引用的节点 id 必须在当前节点的上游可达集合内（防前向引用）；
- 节点 type 必须已在 `NodeSpecHandler` 集合中注册；
- 无条件扇出出边 → 拒绝。

执行期只做 handler 缺失的兜底报错，不重复走图遍历。

定义变更后需要**两级失效**（`WorkflowDefinitionService` 在事务提交后发 `WorkflowDefinitionChangedEvent`）：

1. **图编译缓存**：`WorkflowGraphRegistry.invalidate(graphId)` 遍历移除该 graphId 下**所有**租户键。理由：缓存键含 tenantId，而更新请求线程只有当前租户上下文；租户间定义互不可见，跨租户多清一次只多一次重编译，不会串数据。定义变更是低频操作，不值得引入逐租户广播。
2. **租户 Agent 实例**：只失效**当前租户**的 ReactAgent 实例（§5.5）。这一级必须精确到租户——若也全局清空，租户 A 改一次定义会把所有租户正在使用的 Agent 实例打掉，形成不必要的重建风暴。

---

## 4. 组件清单

### 4.1 `company-rag-agent`（SPI 与租户级 Agent）

| 类 | 职责 |
|---|---|
| `tool/TenantToolSource`（接口） | `List<AgentTool> toolsFor(Long tenantId)`；由 web 实现，为指定租户追加工作流工具 |
| `tool/TenantToolCallbackProvider`（接口） | `List<ToolCallback> getToolCallbacks(Long tenantId)`；由 rag 实现，供 `TenantAgentCache` 按租户取工具（§4.3，解决 agent 不依赖 rag 的方向问题） |
| `executor/TenantReactAgentProvider`（接口） | `ReactAgent agentFor(Long tenantId)`；替换 `StreamingAgentExecutor` 里对单例 `ReactAgent` 的直接依赖 |
| `config/AgentFactory` | 由现 `AgentConfig.reactAgent(...)` 的 Bean 方法改造而来。实测 `ReactAgent.builder()` 返回 `com.alibaba.cloud.ai.graph.agent.Builder`（抽象类，非内部类），同时支持 `.toolCallbackProviders(...)` 与 `.tools(List<ToolCallback>)`；多实例场景改用后者按租户传工具，`name`/`systemPrompt`/`model`/`hooks`/`enableLogging` 全部保持现值，**线程模型约束注释（现 `AgentConfig.java:89-93`）原样迁移，不得删** |
| `config/TenantAgentCache` | `TenantReactAgentProvider` 默认实现：`ConcurrentHashMap` + 有界 LRU（`rag.agent.tenant-cache.max-entries`，默认 64），`invalidate(tenantId)` / `invalidateAll()` |

`SkillsAgentHook` 与 `FileSystemSkillRegistry` 读的是文件系统全局技能目录，**无租户差异，全租户共享同一实例**，不随 Agent 实例数倍增。

### 4.2 `company-rag-workflow`（DSL 与定义）

| 类 | 职责 |
|---|---|
| `dsl/GraphSpec` / `NodeSpec` / `EdgeSpec` | JSON 映射模型（record） |
| `dsl/GraphSpecValidator` | 静态校验，返回带节点 id 的错误列表 |
| `dsl/NodeSpecHandler` | SPI：`type()` + `create(NodeSpec, HandlerContext)` → `NodeAction` |
| `dsl/JsonGraphCompiler` | `GraphSpec` → `WorkflowGraphRegistry.GraphDef` |
| `dsl/VariableResolver` | `{{input}}` / `{{nodeId_output.field}}` 渲染 |
| `dsl/HandlerContext` | handler 获取外部能力的唯一入口（懒取 Spring bean） |
| `service/WorkflowDefinitionService` | CRUD + 校验 + 撞内置名拒绝 + 发变更事件 |
| `domain/model/WorkflowDefinition` + `domain/repository/WorkflowDefinitionMapper` | 持久化（MyBatis-Plus 注解 Mapper，不新增 XML） |
| 能力无关 handler ×8 | `start`/`end`/`interrupt`/`llm`/`condition`/`http`/`template`/`setvar` |

### 4.3 `company-rag-rag`（改造）

- `AggregatedToolCallbackProvider` —— 工具来源从「`registry.getAllTools()` 全量」改为「共享工具 + `List<TenantToolSource>` 按租户追加」。`getToolCallbacks()` 无租户上下文时**只返回共享工具**（安全默认值，宁少不多）。构造函数将从 3 参变 4 参，需同步改既有 `AggregatedToolCallbackProviderTenantTest:69` 的 `new AggregatedToolCallbackProvider(...)` 调用点。
- `TenantToolCallbackProvider` —— **接口定义在 agent**（`tool/TenantToolCallbackProvider`：`List<ToolCallback> getToolCallbacks(Long tenantId)`），**实现落在 rag**。原因：`TenantAgentCache` 在 agent 模块，而 agent 不依赖 rag（§2.2），只能依赖 agent 内的接口，由 rag 提供实现、Spring 注入，与 `TenantToolSource` 同一套 SPI 手法。实现内部复用 `AggregatedToolCallbackProvider` 的 `AgentTool → ToolCallback` 转换与审批门、租户快照还原、审计等既有横切逻辑，**保持同一处不分叉**。
- `ReactAgentToolRefresher` —— **整体废弃并删除**。它存在的唯一理由是「单例 ReactAgent 的工具集在 Bean 构建时被值快照冻结，无法换工具」，于是用反射改 `llmNode`/`toolNode` 的私有字段。多实例化后这个前提消失：工具集变更 = 让对应租户实例失效、下次请求按新工具集重建。反射通道（含 `ReactAgentToolRefresherTest`）随之删除，去掉一处随框架升级即失效的脆弱点。`McpToolRegistryChangedEvent` 的监听职责改由 `TenantAgentCache.invalidateAll()` 承接（MCP 工具变更影响所有租户的共享工具集，故全量失效）。

### 4.4 `company-rag-web`

- `workflow/WorkflowTool`（实现 agent 的 `AgentTool`）—— `getName()` = 定义 graphId；`getDescription()` = 定义 description；`getParameterSchema()` = 定义 `input_schema`；`requiresApproval()` 返回 `true`（§5.3）；`execute()` 调 `WorkflowInstanceService`。
  **禁止注册为 Spring Bean**（不加 `@Component`/`@Bean`，由 `WorkflowToolSource` 按租户 `new`）。原因：`AgentToolRegistry` 构造函数注入 `List<AgentTool>` 会自动收集容器内**所有** `AgentTool`，一旦 `WorkflowTool` 成为 Bean，全部租户的工作流工具会立刻回流到全局注册表，§5.5 想消除的跨租户泄漏原地复发，且 `graphId` 还会与租户内唯一性检查相互干扰。类注释必须写明这条约束，并在 `TenantAgentIsolationIT` 断言 `AgentToolRegistry.hasTool(租户工作流graphId) == false`。
- `workflow/WorkflowToolSource`（实现 agent 的 `TenantToolSource`）—— 按 tenantId 查已启用定义，产出 `WorkflowTool` 列表。
- `workflow/definition/` 下 `KnowledgeNodeHandler` / `ToolNodeHandler` / `AgentNodeHandler`。
- `controller/WorkflowDefinitionController`：

| 端点 | 说明 |
|---|---|
| `POST /api/workflow/definition` | 创建（校验 DSL + 撞名检查） |
| `GET /api/workflow/definition/list` | 列表，手写 `LIMIT/OFFSET` + 独立 count（仓库未引入分页插件） |
| `GET /api/workflow/definition/{graphId}` | 详情 |
| `PUT /api/workflow/definition/{graphId}` | 更新（触发两级失效） |
| `DELETE /api/workflow/definition/{graphId}` | 删除（触发两级失效） |
| `POST /api/workflow/definition/{graphId}/toggle` | 启停 |

全部包 `R<T>`（R4）。注意 `/api/approvals` 裸返回是已知历史遗留，**不得照抄**。

---

## 5. 执行链路与关键判断

### 5.1 完整链路

```
用户:「帮我查一下报销制度，生成一封通知邮件，主管审核后发出」
  ↓ POST /api/chat/stream → RagAgentService → StreamingAgentExecutor
  ↓ TenantReactAgentProvider.agentFor(tenantId)      命中缓存则复用，否则按该租户工具集构建
  ↓ LLM 在本租户工具列表里看到 notify-email-workflow（描述 + 入参 schema 来自定义表）
  ↓ LLM 产出参数 {topic:"报销制度", receivers:[...]}
  ↓ AggregatedToolCallbackProvider 的 ToolCallback.doCall()  ← 现有：从 ToolContext 还原 TenantContext
  ↓ invokeTool() → requiresApproval()=true → 现有工具审批门
  ↓ WorkflowTool.execute(params)
       → WorkflowDefinitionService.get(graphId)              租户级定义（RLS 兜底）
       → WorkflowInstanceService.start(graphId, {input: params, tenantContext: 快照})
       → JsonGraphCompiler 编译（首次）/ 命中 (graphId,tenantId) 缓存
       → 顺序执行 knowledge → llm → interrupt …
       → 命中 interrupt：现有逻辑建 workflow_approval_task + 实例置 INTERRUPTED
         → 立即返回文本「工作流已执行至[人工审核]节点，实例ID=123，等待主管审批后自动继续」
       → 无 interrupt：返回 state 的 __final_output__（由 end 节点写入，见 §3.2）
  ↓ 结果回给 LLM → 组织成人话 → SSE 推给前端
  ↓ 主管在 approval-center.html 点通过 → 现有 WorkflowApprovalController.approve
    → WorkflowInstanceService.resume → 图从中断点继续跑完
```

### 5.2 判断①：中断节点不阻塞工具调用

`ToolApprovalService.await()` 是调用线程内同步轮询。工作流中断的恢复入口在审批中心、由**另一个人、另一次 HTTP 请求**触发，阻塞等待会占死 Agent 流式线程（`rag.agent.stream.core-pool-size` 默认仅 4，且 `blockLast()` 全程占住线程）。

因此 `WorkflowTool` 遇到 `InterruptionMetadata` **立即返回说明文本**，不 await。用户体验是「已进入人工审核，审批后自动完成」，而不是界面卡住。这是第一期明确的语义取舍，必须写进 README（S7）。

### 5.3 判断②：`WorkflowTool.requiresApproval()` 返回 true

工作流是「多步骤 + 可能含外部副作用（`http` 节点）」的复合动作，风险高于单个 `execute`。与 `ToolApprovalService.highRiskTools()` 高危兜底集同一思路。第一期不提供按定义关闭的开关，避免「用一个 flag 打开任意多步副作用」。

### 5.4 判断③：失败对 LLM 呈现为文本，不抛异常

Agent 链路里工作流失败一律返回「给 LLM 看的可读文本」，让模型有机会改参数重试或转述给用户；裸抛异常只会打断整轮对话。唯一例外是租户上下文缺失，直接返回错误文本且不进入工作流（防跨租户误编译）。

### 5.5 判断④（D8）：每租户一套 ReactAgent

**问题**：`AgentToolRegistry` 是全局单例，工具列表对所有租户共享。若把租户自建工作流注册进去，租户 A 的工作流名称与描述会出现在租户 B 的 LLM 工具列表 —— 跨租户元数据泄漏，违反 R2。且 `ReactAgent` 的工具集是 Bean 构建时的值快照，`ReactAgentToolRefresher` 的反射刷新改的是**全局字段**，并发多租户请求下按租户刷新会互相踩踏，无法靠刷新绕过。

**方案**：`StreamingAgentExecutor` 不再持有 `ReactAgent`，改持 `TenantReactAgentProvider`，按 `TenantContext.getTenantId()` 取实例。每个实例的工具集 = 共享工具（`execute`/`database_query`/`code_search`/`api_doc`/`download_file`/`searchKnowledgeBase`/MCP 工具）+ **仅该租户**的 `WorkflowTool`。

**代价与对策（必须如实评估）**：

| 代价 | 对策 |
|---|---|
| 每租户一个 ReactAgent + CompiledGraph，内存随租户数线性增长 | 有界 LRU 缓存（`max-entries` 默认 64），超出按最近最少使用淘汰；命中率随租户活跃数决定，未命中只是重建一次 |
| 重建需重新编译图，有 CPU 成本 | 只在「该租户定义变更」或「MCP 工具表变更」或「缓存淘汰」时发生，均低频；构建逻辑与现在完全相同 |
| 反射刷新通道（`ReactAgentToolRefresher`）失效 | 改为 `invalidateAll()`，语义更直白，去掉一处反射脆弱点 |
| `SkillsAgentHook`/`FileSystemSkillRegistry` 若每实例重建会重复扫盘 | 显式共享单例，只扫一次目录 |
| 租户上下文缺失时无法取 Agent（如后台任务、评估器） | `agentFor(null)` 返回「仅共享工具」的默认实例，保持现有非会话链路行为不变 |

**改造面（实测收敛）**：`ReactAgent` 的**生产代码**消费方只有三处 —— 构建 `agent/config/AgentConfig.java:49`、阻塞与流式调用 `agent/executor/StreamingAgentExecutor.java:60`、反射刷新 `rag/config/ReactAgentToolRefresher.java:36`。另有 **3 个测试文件**需同步改造（易漏）：`agent/executor/StreamingAgentExecutorTest`、`agent/executor/StreamingAgentExecutorStreamTest`（两处 `mock(ReactAgent.class)` 注入被测对象）、`rag/config/ReactAgentToolRefresherTest`（真实 `ReactAgent.builder()` 构造 + 反射断言）。改造后前两者改为 mock `TenantReactAgentProvider`，第三者随反射通道删除而整体废弃。

### 5.6 不变量：线程模型不得破坏

`AgentConfig.java:89-93` 的注释约束（禁并行工具执行、禁图内并行节点）在多实例化后**依然成立且更重要**：`ToolCallRecorder` 是 ThreadLocal 记录，`StreamingAgentExecutor.execute()` 的 `finally` 里 `recorder.clearRecords()` 防线程池复用串号。多实例只改「谁的 Agent」，不改「一次请求内单线程顺序执行」，因此工具轨迹与租户快照语义不变。

---

## 6. 错误处理

| 场景 | 处理 | 落点 |
|---|---|---|
| 保存时 DSL 非法 | `BizException(400)`，msg 带节点 id 与原因，**不落库** | `GraphSpecValidator` |
| `graph_id` 撞内置图或已存在 | `BizException(409, msg)`。**注意**：仓库无 `ConflictException` 类，且 `GlobalExceptionHandler.handleBizException` 不加 `@ResponseStatus`，故 HTTP 状态恒为 200、冲突码只体现在 `R.code=409`（与全仓既有约定一致，不为本功能单开异常类型） | `WorkflowDefinitionService` |
| LLM 入参不符合 `input_schema` | 返回可读错误文本让 LLM 重试，与现有工具失败语义一致 | `WorkflowTool` |
| 节点执行抛异常 | 实例置 `FAILED`（现有逻辑），`WorkflowTool` 返回「工作流执行失败：{原因}」 | 复用现有 |
| `llm` 节点模型不可用 | 熔断打开 → `CallNotPermittedException` → 转文本；实例名 `workflow-llm`（R3） | `LlmNodeHandler` |
| `http` 节点外部服务不可用 | 熔断打开 → 转文本；实例名 `workflow-http`，超时 30s（R3） | `HttpNodeHandler` |
| `http` 目标不在白名单 | 直接拒绝，不发起连接，返回明确原因 | `HttpNodeHandler` |
| 编译失败（handler 缺失 / spec 与表内容不一致） | `IllegalStateException`，日志带 graphId+tenantId，**不缓存失败结果** | `JsonGraphCompiler` |
| 定义更新后读到旧图/旧工具集 | 事务提交后发事件 → 图缓存全局失效 + Agent 实例单租户失效 | §3.4 |
| 租户上下文缺失 | 返回错误文本，不进入工作流；Agent 取默认实例（仅共享工具） | `WorkflowTool` / `TenantAgentCache` |
| 工具调用审计 | `AgentToolRegistry.executeTool` 已有异步审计（`actionType=MCP_TOOL`）；工作流工具经 `AggregatedToolCallbackProvider` 同样落审计 | 复用现有 |
| Agent 实例缓存超上限 | LRU 淘汰，仅日志 INFO，不影响正确性 | `TenantAgentCache` |

统一原则：**Agent 链路里工作流的失败永远是一段给 LLM 看的文本，不是异常。**

---

## 7. 测试策略

沿用仓库现有约定：单测默认执行；集成测试用 `@IntegrationTest`（`@Tag("integration-test")`，默认被 surefire `excludedGroups=integration-test` 排除，本地 `mvn test -Pintegration-test`）。

### 7.1 单元测试（正常 / 边界 / 异常）

| 测试类 | 覆盖 |
|---|---|
| `GraphSpecValidatorTest` | 正常串行图；缺 `start`；多 `start`；无 `end`；孤立节点；悬空边；未知 type；前向 `{{var}}` 引用；无条件扇出（拒绝） |
| `JsonGraphCompilerTest` | spec → GraphDef 的节点/边/`interruptBefore`/`nodeRoles` 映射；条件边生成 `_route_<nodeId>` 路由键；handler 缺失报错 |
| `VariableResolverTest` | `{{input}}`；`{{nodeId_output.field}}`；缺失变量；null 值；自引用；嵌套路径越界 |
| `ConditionNodeHandlerTest` | SpEL true/false；表达式非法；受限上下文下 `T(...)`/`new` 被拒 |
| `TemplateNodeHandlerTest` / `SetVarNodeHandlerTest` | 渲染正确性；string→number 转换失败边界；多中断场景 `review_<nid>` 与 `userInput`/`review` 双键注入 |
| `HttpNodeHandlerTest` | 白名单放行；白名单外拒绝；内网/回环地址拒绝；`file://` 拒绝；熔断降级返回文本 |
| `WorkflowToolTest` | schema 透传；`requiresApproval()` 为 true；租户缺失返回错误文本；中断时返回说明文本而非阻塞 |
| `WorkflowToolSourceTest` | 仅返回 `ENABLED` 定义；DISABLED 不出现；查询异常降级为空列表 |
| `WorkflowDefinitionServiceTest` | 撞内置 graphId 拒绝；非法 spec 不落库；更新后发事件且事件带正确变更类型 |
| `TenantAgentCacheTest` | 同租户复用同一实例；不同租户实例工具集互不含对方工作流；`invalidate` 后重建；LRU 超上限淘汰 |
| `AggregatedToolCallbackProviderTenantScopedTest` | 无租户上下文时只返回共享工具；有租户时追加该租户工作流工具；审批门仍生效。**注意命名**：`AggregatedToolCallbackProviderTenantTest` 已存在（commit `4b4da18`，验租户快照跨线程传播与还原），**不可复用该名**，否则会把既有回归覆盖掉 |

### 7.2 集成测试

| 测试类 | 覆盖 |
|---|---|
| `WorkflowDefinitionDdlIT` | 建租户后表存在、RLS 生效、租户 A 读不到租户 B 的定义 |
| `JsonGraphWorkflowIT` | DB 读定义 → 编译 → 跑到 interrupt → 审批 → resume 完成，全链路带 checkpoint |
| `TenantAgentIsolationIT` | 两个租户各建一个工作流，断言各自 Agent 工具集只含自己的、且互相看不到对方 graphId |

### 7.3 验证范围（窄化执行）

改动落在 common/agent/workflow/rag/web，实现期按模块跑，**不跑全仓套件**：

```bash
mvn -o -am -pl company-rag-workflow test
mvn -o -am -pl company-rag-agent test
# 实测坑：-pl 带 -am 时 -Dtest 会作用到上游模块，无匹配即 BUILD FAILURE，
# 必须带 -Dsurefire.failIfNoSpecifiedTests=false（已实证）
mvn -o -pl company-rag-rag -am test -Dtest=AggregatedToolCallbackProviderTenantScopedTest \
    -Dsurefire.failIfNoSpecifiedTests=false
scripts/check-module-deps.sh        # R1 依赖方向机器校验
```

---

## 8. 依赖与安全

### 8.1 依赖变更（仅第三方库，不动模块方向）

- `company-rag-workflow` 需新增 `resilience4j-spring-boot3`：现有 pom 无该依赖，但 R3 要求 LLM/外部调用必须熔断。`llm` 与 `http` 两个 handler 是本设计新引入的外部调用点，必须自带熔断。
- `spring-ai-alibaba-graph-core` 实测解析版本为 **1.1.2.2**（非旧 spec 记录的 1.1.2.0），`spring-ai` 为 1.1.3。DSL 编译器实现时以运行期真实 jar 为准。
- 模块间依赖方向零变更，`scripts/check-module-deps.sh` 白名单不动。

### 8.2 风险清单（数据库 / 权限 / 安全）

| # | 风险 | 等级 | 处置 |
|---|---|---|---|
| S1 | 新表漏挂 `SchemaMigrationConfig` → 存量租户 500；且应用身份对租户 schema 无 CREATE，无法运行时自建 | 严重 | DDL 单一来源 + 两处挂载 + `WorkflowDefinitionDdlIT` 兜底 |
| S2 | 漏 `FORCE ROW LEVEL SECURITY`/policy → 跨租户读定义（内含提示词与内部接口地址，属敏感数据） | 严重 | 与 `workflow_instance` 同构 + IT 断言跨租户不可见（R2） |
| S3 | `http` 节点是 SSRF 入口 | 严重 | 新增配置 `app.workflow.http-allowed-hosts`（逗号分隔，白名单式，默认空=全部拒绝），参照 `ExecuteTool` 的 `app.trusted-dirs` 白名单思路；解析后拒绝私有/回环/链路本地地址；禁 `file://`、禁重定向跟随 |
| S4 | `condition` 的 SpEL 等于代码执行 | 严重 | 用 `SimpleEvaluationContext`，禁 `T(...)`/`new`/bean 引用，只允许字面量与 state 变量比较 |
| S5 | 租户级定义热更与在跑实例混用不同版本图 | 警告 | 第一期接受该行为并在文档声明；第二期由版本管理闭环 |
| S6 | `agent` 节点内可再调工作流工具 → 无限递归 | 警告 | `ToolNodeHandler`/`AgentNodeHandler` 的工具白名单排除所有 `WorkflowTool` 实例（按类型判定，不靠命名约定），递归深度限 1 |
| S7 | 中断语义变化：工作流中断不阻塞，用户可能误以为流程已结束 | 警告 | 返回文本必须显式带「等待审批」「实例 ID」；README 与 API 文档同步说明 |
| S8 | 每租户 Agent 实例导致内存/重建成本上升 | 警告 | 有界 LRU + 命中率日志；实例构建复用现有逻辑，不引入新分配模式 |
| S9 | 定义 `description` 写不好 → LLM 选错或永不选中 | 建议 | 创建接口强制非空；第二期提供「试跑」端点辅助调优 |
| S10 | `WorkflowTool` 被误注册为 Spring Bean → `AgentToolRegistry` 的 `List<AgentTool>` 自动收集，跨租户泄漏原地复发 | 严重 | 类不加任何 stereotype 注解、只由 `WorkflowToolSource` 按租户 `new`；类注释写明约束 + `TenantAgentIsolationIT` 断言全局注册表不含该 graphId |

---

## 9. 第二期清单（本期不实现，仅锚定不返工）

1. 前端画布（Vue Flow CDN UMD 引入，与现有 Vue3 + Element Plus 无构建架构兼容）。
2. `NodeSchema` 元数据层：一份声明同时驱动前端表单渲染 + 后端校验 + JSON 编辑。
3. 定义版本与发布状态机、SSE 节点级进度、失败步骤 `retry-step`。
4. 并行/循环节点（需先解除 `AgentConfig.java:89-93` 的单线程约束，属独立议题）。
5. 平台级共享定义 + 租户覆盖（本期**不预留** `source`/`is_builtin` 列，避免无用字段；届时用 `ALTER TABLE` 增列即可）。

---

## 10. 文档漂移提醒（实现时不要踩）

- `.gientech/harness/boundaries.md` 只描述 7 个模块（实际 10 个），且 `rag`/`agent` 依赖方向写反；`.gientech/docs/DESIGN-PHILOSOPHY-v8.md` 的线性依赖链与「统一使用 MyBatis-Plus Page」均已过期。
- 权威依据：`iron-rules.md` R1 白名单表 + `scripts/check-module-deps.sh` + `api-contracts.md`（分页手写、响应字段是 `msg` 不是 `message`）。
- 顺带发现、本期不修的既有缺陷：前端 `chatMode` 三选（`templates/index.html:138-144`）传到 `ChatRequest.mode` 但后端从未消费；`agent_skills/get-weather/SKILL.md:14` 依赖的 `fetch_url` 工具在注册表中不存在。
