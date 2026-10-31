# Agent 可选工作流（DB 定义 + JSON DSL + 租户级 Agent 实例）设计

- **版本**：v1.6
- **日期**：2026-10-27
- **状态**：DRAFT_FOR_REVIEW（v1.0 四节设计经用户逐节确认后，自审发现「租户级定义 × 全局工具注册表」冲突，用户拍板选每租户一套 ReactAgent 实例，v1.1 据此重构 §2/§4/§5/§6/§7/§8；v1.2 为写实现计划做事实核查，补掉 4 处可行性偏差；v1.3 按外部评审复核修订 6 处，其中 3 处为严重：条件边路由语义与参考实现背离（§3.3）、中断结果无人回传（§5.2.2）、跨模块事件监听器无落点（§4.3.1）；**v1.4 按第二轮外部评审再修订 6 处，其中 3 处为严重：LLM 工具路径审计缺口被误写成「复用现有」（§6.1 / S12）、DDL 挂载方案与本仓真实的三处同步点不符（§3.1 / S1）、`condition` 表达式的文本替换写法会使集合类变量求值失真（§3.3.3）；另修正 reject 语义（§5.2.2 / S11）、租户快照基类下沉列为独立前置 PR（§2.3）、SpEL 受限上下文与可读性要求的矛盾（S4）**；**v1.5 按第三轮评审修订：1 处实质逻辑缺口 —— 事件发布必须按 `WorkflowResult.interrupted()` 判定，否则多 `interrupt` 场景会提前回写假完成（§5.2.2「发布条件」+ 新增测试类）；1 处守卫补强 —— S1 原「双兜底」实际只覆盖 TEMPLATE，新增 init.sql / V7 与 TEMPLATE 的包含式文本比对断言（§3.1 / §7.1 / S1），并如实声明 `WorkflowDefinitionDdlIT` 未覆盖生产 V7 路径（§7.2）；另修 3 处事实勘误：`listTools()` 非 `getAllTools()`（§4.3）、`StreamingAgentExecutor` 阻塞 `:81` / 流式 `:273` 非 `:60`（§5.5）、`OverAllState.value` 为三重载（§3.3.4）；**v1.6 按第四轮评审修订：1 处守卫落地前提修正 —— 三处一致性守卫须读取仓库根 `./sql/`，但该目录不在 common 测试 classpath，改为在 `company-rag-common/pom.xml` 显式挂载 `./sql/` 为 testResource 并以 `classpath:` 读取（§3.1「读文件的前提」/ §7.1），杜绝「取不到文件」与「真缺抄字段」混为一谈的 flaky 失败；另补 3 处低危：`WorkflowApprovalService` 发布前须显式读实例的 `origin_session_id/origin_user_id` 填入事件（§5.2.2）、V7 落点措辞改为仓库根 `./sql/migrations/`（§2.2）、`AggregatedToolCallbackProvider` 裸 `ObjectMapper` 记为可选优化（§4.3）**）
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
- 并行/扇出/循环节点（见 §3.3.1 硬约束）。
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
| `company-rag-common` | `constant/WorkflowDdl` 的 `TEMPLATE` 追加 `workflow_definition` 建表 + `workflow_instance` 两个 `origin_*` 列（§3.1，**不新建 DDL 类**）、`event/WorkflowDefinitionChangedEvent`（**必须自带 `tenantId` 与 `changeType` 字段**：rag 侧监听器要按租户失效 Agent 实例，而事件消费发生在可能的异步线程上，不能靠 `TenantContext` 现取）、`event/WorkflowCompletedEvent`（§5.2.2 回传） |
| `company-rag-agent` | `tool/TenantToolSource`（SPI）、`tool/TenantToolCallbackProvider`（SPI）、`executor/TenantReactAgentProvider`（SPI）、`config/AgentFactory`（由现 `AgentConfig` 的 Bean 方法改造）、`config/TenantAgentCache`（有界缓存实现） |
| `company-rag-workflow` | `dsl/` 包（DSL 模型、校验器、handler SPI、编译器、变量解析器、`HandlerContext`）、`WorkflowDefinitionService`、定义实体与 Mapper、能力无关 handler ×8、`WorkflowGraphRegistry` 新增 `hasDef()`/`invalidate()` 与 `GraphDef.conditionalEdges()`（§3.3，向后兼容）、`WorkflowKeys.FINAL_OUTPUT`（§3.2）、**租户快照节点基类下沉（§2.3）**、`resilience4j-spring-boot3` 库依赖 |
| `company-rag-rag` | `AggregatedToolCallbackProvider` 改造为支持租户维度取工具；**新增工具调用审计（§6.1，覆盖 LLM 路径全部工具，含既有共享工具）**；`TenantToolCallbackProvider` 实现；新增 `WorkflowDefinitionRefresher` 监听器（§4.3.1）；删除 `ReactAgentToolRefresher`（反射刷新通道，§4.3） |
| `company-rag-web` | `WorkflowTool`、`WorkflowToolSource`（实现 `TenantToolSource`）、跨模块 handler ×3、`SessionWorkflowResultListener`（监听 `WorkflowCompletedEvent` 回写会话，§5.2.2）、`WorkflowDefinitionController` |
| `company-rag-bootstrap` | **Java 代码零改动**（DDL 折叠进 `WorkflowDdl.TEMPLATE` 后，既有 `migrateWorkflowTables()` 自动覆盖，§3.1）。但**部署面有改动**：**仓库根 `./sql/init.sql`**（与 V6 同目录的纯部署目录，非模块文件夹）追加同构表与两列、新增**仓库根 `./sql/migrations/V7__workflow_definition.sql`**、`deploy-log.md` 增一条「生产须由 DBA 以 superuser 执行 V7」前置项（§3.1 第 3 同步点） |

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
| `tool` | `ToolNodeHandler` | **web** | `AgentToolRegistry`（**工具源只能用它**，天然不含 `WorkflowTool`，见 S6） |
| `agent` | `AgentNodeHandler` | **web** | 自建子 `ReactAgent`，工具源同样必须是 `AgentToolRegistry`（见 S6，**绝不能用 `TenantReactAgentProvider`**） |

`HandlerContext` 是 workflow 侧 handler 获取外部能力的唯一入口，内部按需懒取 Spring bean，避免 workflow 出现对 rag/agent 类型的编译期引用。

#### 租户快照包装：基类必须下沉到 workflow

框架不自动透传 `ThreadLocal` 租户上下文，节点可能跑在框架调度线程上，必须由 start 时写入 state 的 `TenantContextSnapshot` 显式恢复。仓库已有两套成熟实现：`TenantAwareNodeAction`（web）与 `HybridRetrievalWorkflow` 各节点（rag），二者都处理了两个非显然的坑 —— ① 节点**也可能就跑在请求线程**，此时须保存并还原调用方上下文、不能无条件 `clear()`；② 跨进程 resume 时快照经 checkpoint JSON 反序列化变成 `Map`，两种形态都要还原，否则审批通过后节点 fail-closed 卡死。

**问题**：`TenantAwareNodeAction` 在 **web**，而 workflow 侧的 8 个 handler（`llm`/`http` 需落审计与熔断日志、`template`/`setvar` 需读 state）无法继承它。若各自手写 apply/clear，等于把上述两个坑复制 8 遍。

**处置**：把该基类**下沉到 `company-rag-workflow/engine`**（它只依赖 `tenant` 模块，与 workflow 的依赖方向一致，不违反 R1），web 侧现有 `TenantAwareNodeAction` 改为继承或替换为它。DSL 侧规定：**所有 `NodeSpecHandler` 产出的 `NodeAction` 必须经此基类包装**，`JsonGraphCompiler` 在包装环节统一施加，handler 自身不碰快照。这条同时是 §7 `JsonGraphCompilerTest` 的断言项。

**这是改动既有代码的重构，必须作为独立前置 PR**：下沉会改到生产业务图 `doc-publish-approval` 各节点的父类，属本设计范围外的既有行为面。实测继承方只有两个 —— `DocPublishApplyResultNode:26` 与 `DocPublishGateNode:16`，回归面明确。要求（1）该 PR 单独提交、只动基类位置与继承关系，不夹带 DSL 代码；（2）回归覆盖**既有图节点**而非仅 DSL：既有 `DocPublishApplyResultNodeTest`、`DocPublishApprovalTriggerTest`、`DocPublishExpiryListenerTest`、`DocPublishSubmitGuardTest` 必须全部重跑通过，并补一条断言「`doc-publish-approval` 端到端（含中断 → resume）行为与下沉前一致」—— 真正的风险点在 resume 路径（快照 `Map` 形态还原，`WorkflowInfraIntegrationTest:304` 已把该点标为 🔴），DSL 侧测试碰不到它。

### 2.4 与既有 Java 注册路径的关系

`JsonGraphCompiler` 的产物就是 `WorkflowGraphRegistry.GraphDef`，即「另一种 GraphDef 来源」。既有 `doc-publish-approval` 与 `demo-approval` 的注册路径与语义**零改动**，不参与 DSL 迁移；它们也不作为 Agent 可选工具暴露（内置业务图不面向终端用户）。

---

## 3. 数据模型与 DSL

### 3.1 新表 `workflow_definition`

**DDL 不新建类，直接折叠进既有 `WorkflowDdl.TEMPLATE`**（`company-rag-common/.../constant/WorkflowDdl.java:22`，索引式 `%1$s` 模板；**切勿改成普通 `%s` 多参展开**，该类注释已记录该坑）。

理由（实测本仓真实挂载链，决定了只能这么做）：

- 新建租户走 `TenantServiceImpl:343 return WorkflowDdl.build(schemaName)`；
- 存量租户走 `bootstrap/SchemaMigrationConfig.migrateWorkflowTables()`（`:461`，注意在 `bootstrap` 包、方法名是复数 `Tables`），`:467` 同样调 `WorkflowDdl.build(schemaName)`；
- **两条路径共用这唯一一个 DDL 源**。因此往 `TEMPLATE` 里加内容 = 新建与存量自动同时覆盖，**零新增挂载点、零新增 runner 方法**；反之若另起一个 `WorkflowDefinitionDdl` 类，就必须再写一个 runner 并自己保证不漏挂，纯属新增缺陷面。这也是 `workflow_instance` / `workflow_approval_task` 当年的接入方式（见 `migrateWorkflowTables` 注释 `:452-458`）。

追加到 `TEMPLATE` 的内容：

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

同一批追加的还有 §5.2.2 需要的两列（`workflow_instance` 在 `TEMPLATE` 里已有 `CREATE TABLE IF NOT EXISTS`，对存量租户是 no-op，故**必须用 `ADD COLUMN IF NOT EXISTS` 单独补**）：

```sql
ALTER TABLE %1$s.workflow_instance ADD COLUMN IF NOT EXISTS origin_session_id VARCHAR(128);
ALTER TABLE %1$s.workflow_instance ADD COLUMN IF NOT EXISTS origin_user_id    BIGINT;
```

**挂载点：runner 侧零新增，但结构同步点共三处（易漏，实测）。**

`WorkflowDdlTest` 的类注释已自述该模板是「**三处**结构的单一来源」，本设计必须同步全部三处，漏任一处都会造成结构静默漂移：

| # | 同步点 | 本设计要做什么 | 漏掉的后果 |
|---|---|---|---|
| 1 | `WorkflowDdl.TEMPLATE` | 追加建表 + 两条 `ADD COLUMN` | 新建与存量租户都没有表 |
| 2 | `sql/init.sql`（`:159-208` 已有 `workflow_instance` / `workflow_approval_task` 裸名建表 + RLS + 索引） | 追加同名表与两列，**与 TEMPLATE 逐字段一致** | 全新环境（走 init.sql 建库）缺表 |
| 3 | `sql/migrations/V7__workflow_definition.sql`（**新建**，仿 V6） | 同结构 + `DO $$ ... FOR schema_record IN ... LIKE 'tenant_%' LOOP EXECUTE format(...) END LOOP` 逐租户展开 | **生产环境结构完全不落地** |

第 3 点不是可选项，是硬前提（实测 `V6` 文件头注释 + `deploy-log.md:1452`）：**Flyway 已在 bootstrap 中被 exclude**，`sql/migrations/*.sql` 不会自动执行；而 production 以非属主 `company_rag_app` 启动时，runner 的 DDL 会因 `must be owner` 被 `isOwnerPrivilegeError` 降级为 `log.warn`，**结构根本不落地**。因此既有约定是「生产必须由 DBA 以 superuser 手动执行对应 V 脚本」并记入 `deploy-log.md` 部署清单。本设计必须：新增 V7 脚本 + 在 `deploy-log.md` 增一条部署前置项，否则功能上线即 500。

**三处一致性必须有机器守卫，不能只靠"逐字段一致"这句话（否则 S1 等于没兜底）。**

`WorkflowDdlTest` 只断言 `WorkflowDdl.build(...)` 渲染出的**字符串**，而 `sql/init.sql` 与 `V7` 是**手抄副本**，二者与 TEMPLATE 之间没有任何自动化校验 —— 手抄漂移只能靠人眼，而这正是本仓已记录的既有病灶：`docs/known-improvements-inventory.md` D2 明确写了「历史上出现过"部署漂移"（Flyway 被 exclude）……后续新增列仍需三处同步」。因此本设计追加一条守卫（不新建测试类，仍加在 `WorkflowDdlTest`）：

- 从 `WorkflowDdl.build("tenant_a")` 渲染结果中取出 `workflow_definition` 的**列定义集合**（列名 + 类型 token）与 `workflow_instance` 的两条 `origin_*` 列；
- 读取 `./sql/init.sql` 与本设计新增的 `./sql/migrations/V7__workflow_definition.sql` 的**文本**（**必须以 `classpath:` 读取、与 CWD 解耦**，见下方「读文件的前提」），断言 TEMPLATE 里每个「列名 + 类型」**逐条出现**在两份 SQL 中（TEMPLATE 为基准的**包含式**校验，方向单一，不要求双向全文等值 —— 两份 SQL 各自带 `DO ... LOOP` / `format('%I')` 包装与索引/GRANT 差异，全文比对无意义且脆）；
- 该断言的失败信息要指明「TEMPLATE 有、init.sql 或 V7 缺」，即实现期最常见的漏抄方向。

**读文件的前提（B-new）：`./sql/` 不在 common 测试 classpath 内，必须先显式挂载这一层**，且必须用 `classpath:` 读取、与 CWD/相对路径解耦，否则守卫会在 SQL 完全正确时也 flaky 失败，把这个危险的失败语义和「真缺抄字段」混为一谈。

- 实测位置：`WorkflowDdlTest` 在 `company-rag-common/src/test/java/...`，而 `sql/init.sql` / `sql/migrations/` 在**仓库根 `./sql/`**，属于纯部署目录；Flyway 的 `classpath:db/migration`（bootstrap 资源，已 exclude、只到 V4）与 `./sql/migrations/` 是**两个不同目录**，均不进 common 测试 classpath。`company-rag-common/pom.xml` 当前无任何 `<testResources>` 配置，走默认 `src/test/resources`。
- 实现：在 `company-rag-common/pom.xml` 显式声明两组 `<testResource>`，把仓库根 `./sql/` 挂进 common 测试 classpath。**必须保留默认的 `src/test/resources` 那一组，否则会覆盖默认行为**，示例：

```xml
<testResources>
  <testResource><directory>${project.basedir}/src/test/resources</directory></testResource>
  <testResource>
    <directory>${project.basedir}/../sql</directory>
    <includes><include>init.sql</include><include>migrations/**</include></includes>
  </testResource>
</testResources>
```

- 读取路径随之确定为 `classpath:init.sql` 与 `classpath:sql/migrations/V7__workflow_definition.sql`（挂载目录为 `./sql`，故 classpath 前缀是 `sql/`）。「读不到文件即失败」只应表示仓库结构或 pom 挂载被破坏，不再代表 SQL 内容。

这条是**唯一**能在 CI 拦住 init.sql / V7 漂移的手段；不加则 S1 的"双兜底"实际只覆盖了 TEMPLATE 与 IT 两条路径，第 2、3 同步点仍是裸奔。

重放幂等性沿用既有前提：全部语句 `IF NOT EXISTS` / `DROP POLICY + CREATE POLICY` / `ADD COLUMN IF NOT EXISTS`。应用身份对租户 schema 只有 USAGE 无 CREATE，**不可能运行时自建**（`WorkflowDdl:74-77` 已实证 42501）。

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
     "config":{"query":"{{input.topic}}","topK":5,"maxPerDoc":2}},
    {"id":"llm_1","type":"llm","name":"生成回答",
     "config":{"userPrompt":"基于上下文{{kb_1_output}}起草通知，收件人{{input.receivers}}","temperature":0.3}},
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

含分支的片段（`sourceHandle` 是分支标签，不是节点 id，见 §3.3.2）：

```json
"nodes": [
  {"id":"c_1","type":"condition","name":"是否命中制度",
   "config":{"conditions":[{"expression":"{{kb_1_output}}.size() > 0"}]}}
],
"edges": [
  {"id":"e1","source":"kb_1","target":"c_1"},
  {"id":"e2","source":"c_1","target":"llm_1","sourceHandle":"case_0"},
  {"id":"e3","source":"c_1","target":"llm_2","sourceHandle":"else"}
]
```

#### 3.2.1 入参映射（`input_schema` → state）

`WorkflowTool` 拿到的 `params` 是 LLM 按 `input_schema` 生成的对象，映射规则固定为**整体挂到 `input` 键**：

```
state["input"] = params            // 整个对象，不摊平
```

因此 DSL 里的引用方式与 `input_schema` 结构严格对应：

| `input_schema` | DSL 中的引用 |
|---|---|
| `{"type":"object","properties":{"topic":{"type":"string"},"receivers":{"type":"array"}}}` | `{{input.topic}}`、`{{input.receivers}}` |
| 只有一个 `query` 字段的扁平对象 | `{{input.query}}`（**不要**写 `{{input}}`，那样渲染出的是整个对象的 JSON） |

刻意不摊平成 `{{topic}}`：摊平会让用户自定义字段名与 `<nodeId>_output`、`_route_*`、`__final_output__` 等保留键冲突，且无法用校验器枚举保护。§3.2 主示例的 `input_schema` 即 `{topic, receivers}` 形态，引用写作 `{{input.topic}}` / `{{input.receivers}}`。

命名约定沿用 workflow-engine，第二期画布可直接复用：

- 节点输出写回 state 的键为 `<nodeId>_output`。
- 条件路由键为 `_route_<nodeId>`，其值是**分支标识（handle），不是目标节点 id**。路由表是 `handle → target`，与画布 JSON 的 `sourceHandle` 同构（详见 §3.3，此处不要误解为 identity 映射）。
- 最终输出键为 **`__final_output__`**（新增 `WorkflowKeys.FINAL_OUTPUT`）。**这是必需的，不是可选便利**：`WorkflowInstanceService` 的 `WorkflowResult.completed(instanceId, out)` 里 `out` 是框架 `NodeOutput`，`EndNodeHandler` 若不把 `config.outputVariable` 指向的值显式写进一个**约定键**，`WorkflowTool` 就没有任何稳定途径从 `NodeOutput.state()` 里取到「用户指定的那个变量」。故约定：`EndNodeHandler` 读 `outputVariable` → 取该键的 state 值 → 以 `__final_output__` 写回；`WorkflowTool` 只认 `__final_output__`。
- 中断审核意见键为 `review_<nodeId>`（对齐 workflow-engine 的坑：只认单一入参键会让模板静默渲染成空串，需同时接受 `userInput` 与 `review` 两个入参键）。
- `interrupt` 节点的 `approverRole` 进入 `GraphDef.nodeRoles()`，由现有 `registry.approverRoleOf()` 消费，审批时 fail-closed 校验角色。

### 3.3 边路由规则（比 workflow-engine 收窄）

#### 3.3.1 三分类判定（按**源节点的出边集合**整体判定，不是逐边判定）

| 类型 | 判定（对该源节点的全部出边） | 编译产物 |
|---|---|---|
| 简单边 | 出边数 ≤ 1，或全部指向 `end` | `sg.addEdge(from, to)` |
| 条件边 | 出边数 > 1 且**全部**带 `sourceHandle` | 一次 `addConditionalEdges(from, router, routes)` |
| 无条件扇出 | 出边数 > 1 且**全部无** `sourceHandle` | **校验期直接拒绝** |
| 混合 handle | 出边数 > 1 且**部分有** `sourceHandle` | **校验期直接拒绝** |

判定必须**以源节点为单位整组进行**，这一点是 `GraphDef` 拆成 `edges()` / `conditionalEdges()` 两个字段后最容易写错的地方：同一个源节点的出边**只能整体进一个字段**。若按单边 `sourceHandle` 逐条分流，混合场景会让同一节点既出现在 `edges()`（被 `compile()` 编译成 `addEdge`）又出现在 `conditionalEdges()`（`addConditionalEdges`），框架侧产生重复出边。参考实现 `GraphBuilder.buildBusinessEdges` 正是按 `out.size()` / `isFanOut(out)` 对整组出边做 if-else 分发，本设计保持同样的分组粒度，只是把「扇出」和「混合」两档从"支持/未定义"改为"校验期拒绝"。

#### 3.3.2 路由语义：`handle → target`（**不是** identity）

**明确决定**：`_route_<nodeId>` 的 state 值是**分支标识（handle）**，路由表是 `handle → 目标节点 id`。

理由（对照 workflow-engine 实测）：`GraphBuilder.buildRouteMap` 建的正是 `sourceHandle → target` 映射，而 `ConditionNode.doExecute` 返回的 handle 是 `"case_0"` / `"case_1"` / `"else"` 这类**分支标签，不是节点 id**。若本设计改用 identity mapping（路由值 == 节点 id），则同一个画布 JSON 在两套实现下语义不同，第二期引入画布时前端产出的 `sourceHandle` 会直接路由失效 —— 这是返工成本最高的一处，必须现在就对齐。

代价：`handle` 与目标节点的对应关系只存在于边里，因此**校验器必须保证 handle 到 target 是全覆盖的**（见 §3.3.5）。

#### 3.3.3 `condition` 节点 config schema

```json
{"id":"c_1","type":"condition","name":"是否命中制度",
 "config":{"conditions":[
   {"expression":"{{kb_1_output}}.size() > 0"},
   {"expression":"{{input.topic}}.contains('紧急')"}
 ]}}
```

（该 config 有 2 个分支，对应的出边必须恰好是 `case_0` / `case_1` / `else` 三条。）

求值规则（`ConditionNodeHandler`）：

- **`{{...}}` 必须走「变量绑定」，绝不能做文本替换**（实测陷阱）。若先把 `{{kb_1_output}}` 渲染成字符串 `"[{...}, {...}]"` 再交给 SpEL，则 `.size()` 拿到的是**字符串长度**而不是集合长度（或类型不匹配直接抛异常 → 按下一条判 FAILED）—— 即 §3.3.3 上面这个示例本身会失败。正确机制：
  1. 扫描表达式文本，把每个 `{{path}}` 占位符**替换成 SpEL 变量引用** `#v0`/`#v1`…（只替换占位符本身，表达式其余部分原样保留）；
  2. 用 `VariableResolver` 按 `path` 从 state 取出**原始类型的对象**（List / Map / Number / Boolean / String，不做 `toString`），绑定到 SpEL 变量表；
  3. 交给 SpEL 求值。于是 `#v0.size() > 0` 作用于真实 `List`，语义与 DSL 作者直觉一致。
  因此 `VariableResolver` 需提供两个入口：`resolveText(...)`（`llm`/`template` 用，返回字符串）与 `resolveValue(...)`（条件用，返回 `Object`）。只实现前者是错的。
- SpEL 用受限 `SimpleEvaluationContext`（S4）：禁 `T(...)`/`new`/bean 引用，但**必须允许属性/方法访问**（`#v0.size()`、`#v0.field`），否则绑定变量后仍取不到成员。
- **顺序求值，第一个为 true 的分支胜出**，输出 handle `case_<下标>`；全不命中输出 `else`。与 workflow-engine `ConditionNode` 行为一致。
- 表达式求值异常（类型不匹配、语法错）→ **抛异常使实例 FAILED**，不静默走 `else`。理由：`else` 是业务分支，不能兼作错误兜底，否则表达式写错会伪装成"条件不成立"走错分支。
- 节点输出仍按 §3.2 约定写 `<nodeId>_output`（布尔：命中 true / 未命中 false），与 handle 分离，供下游 `template` 引用。

#### 3.3.4 前置改造（阻塞项，实证）

现有 `WorkflowGraphRegistry.GraphDef` **承载不了条件边** —— 内部类 `Edge` 只有 `from`/`to` 两个 public 字段，`compile()` 里只有 `sg.addEdge(e.from, e.to)`，全类无 `addConditionalEdges` 调用。框架侧 `StateGraph.addConditionalEdges(String, AsyncEdgeAction, Map<String,String>)` 可用（`AsyncEdgeAction extends Function<OverAllState, CompletableFuture<String>>`，返回串经 mapping 映射到目标节点）。

因此 `GraphDef` 需**向后兼容地扩展**（default 方法，既有 `doc-publish-approval` / `demo-approval` 与 `WorkflowGraphRegistryTest` 零改动）：

```java
/** 条件边：运行时按 routeKey 的 state 值在 routes 中选路。默认空，既有 Java 图不受影响。 */
default List<ConditionalEdge> conditionalEdges() {
    return List.of();
}

class ConditionalEdge {
    public final String from;
    /** state 键，约定为 _route_<nodeId>，其值是分支 handle（不是节点 id） */
    public final String routeKey;
    /** handle -> 目标节点 id；end 节点编译成 StateGraph.END */
    public final Map<String, String> routes;
    /** routes 为空或路由值不在 routes 里时使用 */
    public final String fallbackTarget;
}
```

`compile()` 在既有 `for (Edge e : def.edges())` 之后追加一段：对每条 `ConditionalEdge` 调

```java
sg.addConditionalEdges(ce.from,
        AsyncEdgeAction.edge_async(s ->
                s.value(ce.routeKey)
                 .map(String::valueOf)
                 .filter(v -> ce.routes.containsKey(v))   // 未知 handle 也回落 fallback，防 mapping 缺键抛框架异常
                 .orElse(ce.fallbackTarget)),
        ce.routes);
```

注意 `OverAllState` 有**三个** `value` 重载（实测 `javap`：`<T> Optional<T> value(String)`、`<T> Optional<T> value(String, Class<T>)`、`<T> T value(String, T)`），只有第一个支持 `.map(...)`。**`fallbackTarget` 取该源节点第一条出边的 target**（而非抛异常）：路由缺失/未知 handle 时走第一条分支，与 workflow-engine 行为一致，避免整条工作流因一个未覆盖的分支值直接 FAILED。该兜底是**运行期防御**，不代表 DSL 可以写错 —— 校验期已按 §3.3.5 要求 handle 全覆盖，正常 DSL 不会触发兜底。

#### 3.3.5 由此产生的校验义务

因为路由表是 `handle → target` 而非 identity，编译器无从推断"该走哪条边"，以下必须由 `GraphSpecValidator` 在保存期保证（详见 §3.4）：多出边源节点类型必须能产出 `_route_`、handle 不得重复、`condition` 的分支数与出边数必须对齐（`else` 必须有对应出边）。

禁并行不是「暂不支持」，而是硬约束：`AgentConfig.java:89-93` 明确禁止开启 `parallelToolExecution` 与图内并行节点——流式链路、`ToolCallRecorder`、租户上下文透传全部按「同一线程顺序记录」设计。`GraphSpecValidator` 把该形态列为拒绝项。

### 3.4 校验时机与两级失效

`GraphSpecValidator` 静态校验，**在保存/更新时执行，失败即拒绝落库**，错误信息带节点 id：

- 有且仅有一个 `start`，至少一个 `end`；
- 边两端节点必须存在；无孤立节点；
- `interrupt` 节点必须有 `approverRole`；
- `{{var}}` 引用的节点 id 必须在当前节点的上游可达集合内（防前向引用）；
- **`end` 节点的 `config.outputVariable` 同样纳入上游可达校验**。它是裸键名、不含 `{{}}`，不被上一条覆盖；若不校验，指向不存在或下游变量时 `__final_output__` 会静默为空串，用户收到空回答且无任何报错（§3.2 的取回链路整条失效）。校验规则：`outputVariable` 必须等于某个上游节点的 `<nodeId>_output`，或等于 `input` / 上游 `setvar` 显式声明的变量名；
- 节点 type 必须已在 `NodeSpecHandler` 集合中注册；
- 无条件扇出出边（多出边且全部无 `sourceHandle`）→ 拒绝；
- **混合 handle 出边**（多出边且部分有 `sourceHandle`）→ 拒绝（§3.3.1，否则同一源节点会同时进 `edges()` 与 `conditionalEdges()`）；
- **多出边的源节点类型必须能产出 `_route_`**：第一期即 `condition` 一种。非 `condition` 节点（如 `llm`/`http`）写出多出边一律拒绝 —— 它们没人写 `_route_<nodeId>`，运行期只会静默走 `fallbackTarget`，等于悄悄选错分支；
- **`condition` 节点的 handle 必须与出边一一对应**：出边的 `sourceHandle` 集合必须恰好等于 `{case_0 .. case_{n-1}, else}`（`n` = `config.conditions` 长度），且同一源节点内 `sourceHandle` 不得重复。多写、少写、拼错都拒绝落库。这是 `handle → target` 语义下唯一能保证「分支不会静默丢失」的地方。**这是刚性约束，须写进创建接口的帮助文案**：即使业务上确定"必然命中某个 case"，也必须为 `else` 画一条出边（最省事的做法是让 `else` 指向一个直接 `end`），否则保存被拒。理由是不给"条件全不命中时运行期无路可走"留任何路径。

执行期只做 handler 缺失的兜底报错，不重复走图遍历。

定义变更后需要**两级失效**（`WorkflowDefinitionService` 在事务提交后发 `WorkflowDefinitionChangedEvent`）：

1. **图编译缓存**：`WorkflowGraphRegistry.invalidate(graphId)` 遍历移除该 graphId 下**所有**租户键。理由：缓存键含 tenantId，而更新请求线程只有当前租户上下文；租户间定义互不可见，跨租户多清一次只多一次重编译，不会串数据。定义变更是低频操作，不值得引入逐租户广播。**监听器就在 workflow 模块内**（`WorkflowGraphRegistry` 自身 `@EventListener`），不跨模块。
2. **租户 Agent 实例**：只失效**当前租户**的 ReactAgent 实例（§5.5）。这一级必须精确到租户——若也全局清空，租户 A 改一次定义会把所有租户正在使用的 Agent 实例打掉，形成不必要的重建风暴。**监听器落 rag**（workflow 不依赖 agent，详见 §4.3.1）。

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

- `AggregatedToolCallbackProvider` —— 工具来源从「`registry.listTools()` 全量遍历再 `getTool(name)` 取实例」（实测 `:53` 起，`listTools()` 返回 `List<Map<String,Object>>` 元信息，provider 并不调 `getAllTools()`）改为「共享工具 + `List<TenantToolSource>` 按租户追加」。`getToolCallbacks()` 无租户上下文时**只返回共享工具**（安全默认值，宁少不多）。构造函数实测现为 **3 参**（`AgentToolRegistry` / `McpClientRegistry` / `ToolApprovalService`，`:39-46`），改造后变 **5 参**（新增 `List<TenantToolSource>` 与 `AuditLogService`，后者用于 §6.1 新增审计），需同步改既有 `AggregatedToolCallbackProviderTenantTest:69` 的 `new AggregatedToolCallbackProvider(...)` 调用点。**可选优化（非本设计引入，顺带一提）**：`:45` 的 `new ObjectMapper()` 是既有的裸 mapper（无注入、不可 mock、无日期/时区策略），改造构造函数时若把 `ObjectMapper` 一并改为注入参数，§6.1 审计与工具入参序列化就更可测；不做也不阻塞，仅作建议。
- `TenantToolCallbackProvider` —— **接口定义在 agent**（`tool/TenantToolCallbackProvider`：`List<ToolCallback> getToolCallbacks(Long tenantId)`），**实现落在 rag**。原因：`TenantAgentCache` 在 agent 模块，而 agent 不依赖 rag（§2.2），只能依赖 agent 内的接口，由 rag 提供实现、Spring 注入，与 `TenantToolSource` 同一套 SPI 手法。实现内部复用 `AggregatedToolCallbackProvider` 的 `AgentTool → ToolCallback` 转换与审批门、租户快照还原、审计（§6.1，**属本设计新增，非既有**）等横切逻辑，**保持同一处不分叉**：两个入口必须共用同一段 `AgentTool → ToolCallback` 转换代码，否则租户维度入口会再次漏掉审批门或审计。
- `ReactAgentToolRefresher` —— **整体废弃并删除**。实测它只有一个 `@EventListener`，监听 `McpToolRegistryChangedEvent`（`:50-54`），无其它触发方（`refreshFromCurrentRegistry()` 的生产调用方仅此一处）。它存在的唯一理由是「单例 ReactAgent 的工具集在 Bean 构建时被值快照冻结，无法换工具」，于是反射改 `llmNode` / `toolNode` / `llmNode.chatOptions` 三处私有字段 —— 类注释自己写明 `AgentLlmNode` 的工具来源是构建时固化的 `chatOptions`，不刷它则新增工具永远被 `filterToolCallbacks` 交集过滤掉。多实例化后这个前提消失：工具集变更 = 让对应租户实例失效、下次请求按新工具集重建。反射通道（含 `ReactAgentToolRefresherTest`）随之删除，去掉一处随框架升级即失效的脆弱点。**Skill 侧无需补偿**：技能由 `AgentConfig` 里 `FileSystemSkillRegistry` 扫目录构建，该反射类从未触碰技能注册表，不存在被删掉的热加载通道。

#### 4.3.1 事件监听器的落点（两处，都不许放错模块）

本设计有两个"变更事件 → 让租户 Agent 实例失效"的接线，**发事件方与消费方分属互不依赖的模块**，监听器落点必须显式规定，否则实现期一定卡住：

| 事件 | 发在哪个模块 | 消费动作所在模块 | 依赖方向是否允许直接调 | 监听器落点 |
|---|---|---|---|---|
| `WorkflowDefinitionChangedEvent` | `workflow`（`WorkflowDefinitionService` 事务提交后） | `workflow` 的 `invalidate(graphId)` **和** `agent` 的 `TenantReactAgentProvider.invalidate(tenantId)` | workflow **不依赖** agent → 不允许 | **rag** |
| `McpToolRegistryChangedEvent` | `mcp-client` | `agent` 的 `TenantAgentCache.invalidateAll()` | agent **不依赖** mcp-client → 不允许 | **rag** |

监听器类命名为 `WorkflowDefinitionRefresher`（与待删除的 `ReactAgentToolRefresher` 同目录、不同名，避免混淆），落 `company-rag-rag/.../config/`。理由：**rag 同时依赖 `agent`、`common`、`mcp-client`**（实测 `rag → agent, common, document, mcp-client, tenant`），它同时看得到 `McpToolRegistryChangedEvent`（mcp-client）、两个 SPI 接口（agent）与两个事件类（common）—— 而 agent 看不到后两者、workflow 看不到前两样。

但 `WorkflowGraphRegistry.invalidate()` 在 **workflow**，而 **rag 不依赖 workflow**（§2.2 实测清单）。因此这一级失效**不能由 rag 直接调**，改为：`WorkflowGraphRegistry` 自身用 `@EventListener` 消费 `WorkflowDefinitionChangedEvent` 清编译缓存（同模块，合法）；rag 侧的 `WorkflowDefinitionRefresher` **只负责** Agent 实例失效那一级。两级失效各自就近监听，不要为了"集中一处"去制造跨模块依赖。

原 §3.4 提到的 `McpToolRegistryChangedEvent` 监听职责"改由 `TenantAgentCache.invalidateAll()` 承接"，准确表述是：**由 rag 侧新增的监听器调用** `TenantAgentCache.invalidateAll()`（`TenantAgentCache` 实现 agent 的 `TenantReactAgentProvider`，注入接口即可）。`ReactAgentToolRefresher` 删除后，mcp 工具变更这条链路必须有新监听器接上，否则 MCP 新增工具在重启前对任何租户都不可见 —— 这是删除反射通道带来的**必须补偿**的行为变化。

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
  ↓ 主管在 approval-center.html 点通过 → 现有 WorkflowApprovalController.approve（在 workflow 模块，非 web）
    → WorkflowInstanceService.resume → 图从中断点继续跑完
  ↓ 事务提交后发 WorkflowCompletedEvent → web 侧监听器把 __final_output__ 追加进发起人会话
    → 用户刷新会话即见结果（§5.2.2）
```

### 5.2 判断①：中断节点不阻塞工具调用

`ToolApprovalService.await()` 是调用线程内同步轮询。工作流中断的恢复入口在审批中心、由**另一个人、另一次 HTTP 请求**触发，阻塞等待会占死 Agent 流式线程（`rag.agent.stream.core-pool-size` 默认仅 4，且 `blockLast()` 全程占住线程）。

因此 `WorkflowTool` 遇到 `InterruptionMetadata` **立即返回说明文本**，不 await。用户体验是「已进入人工审核，审批后自动完成」，而不是界面卡住。这是第一期明确的语义取舍，必须写进 README（S7）。

**但"不阻塞"只是把问题从"卡住"变成"结果没人收"，回传机制本身是第一期必须交付的一环，见本节末「中断后最终结果回传会话」。**

#### 5.2.1 双重人工确认是刻意取舍，不是疏漏

`WorkflowTool.requiresApproval() = true`（§5.3）与图内 `interrupt` 节点会在同一次调用里产生**两次**人工介入（§5.1 示例正是这种形态）。二者防的不是同一件事：

| 门 | 决策人 | 决策对象 |
|---|---|---|
| 工具审批门（`ToolApprovalService`） | 发起人的授权人 | **要不要启动**这个含外部副作用的多步流程 |
| 图内 `interrupt` | `approverRole` 指定角色 | **这一份具体产出**能不能对外 |

第一期不提供"关掉工具审批门"的开关（§5.3 已述：避免用一个 flag 打开任意多步副作用）。若某工作流确实只需一次确认，正确做法是**不要放 `interrupt` 节点**，只留工具审批门。该取舍需写进 README 与创建接口的帮助文案。

#### 5.2.2 中断后最终结果回传会话（第一期必交付，不可后置）

##### 缺口的确切形状（实测）

`WorkflowApprovalService.approve` → `instanceService.resume()` 跑完图后，`__final_output__` 只落进 checkpoint，**全仓 `resume` 的生产调用方只有审批服务自己**，没有任何一处把结果写回会话或通知发起人。原始 chat 请求在中断那一刻就已返回并关闭 SSE。用户视角：卡在"待审批"，审批通过后永远收不到结果。

两个实现约束（实测，决定了方案形态）：

1. **`sessionId` 不需要新增透传通道**。`TenantContextSnapshot` 已含 `sessionId` 字段（`TenantContextSnapshot:36`，`apply()` 会 `TenantContext.setSessionId`），且 `StreamingAgentExecutor:331` 在流式执行前已 `TenantContext.setSessionId(ctx.sessionId())`。`WorkflowTool.execute` 所在线程可直接 `TenantContext.getSessionId()` 取到 —— **`AgentTool.execute(Map)` 签名零改动**。
2. **但必须在 `start` 时持久化**：审批由**另一个人、另一次 HTTP 请求**触发，那一刻的 `TenantContext` 属于审批人（`userId` 是审批人，`sessionId` 为空）。要写回**发起人**的会话，发起人身份只能在启动时存下。现有 `workflow_instance` 只有 `created_by VARCHAR(64)`，**无 session 列**（`WorkflowDdl:23-34`）。

##### 选定方案：写入会话消息表，前端刷新可见

比较三种回传形态后选第 3 种：

| 方案 | 结论 |
|---|---|
| 前端对未完成实例轮询状态端点 | 需新增轮询端点 + 前端定时器，且用户关掉页面即失效；第一期不做 |
| 审批通过后推 SSE 给发起人 | 发起人的 SSE 早已关闭，要做反向推送需引入在线会话注册表与跨实例广播，复杂度与本期"最小链路"边界冲突 |
| **审批完成后向 `rag_session` 追加一行，用户下次进入/刷新该会话即见** | ✅ **选定**。复用现有表与 `RagSessionService.saveConversation`，无新增长连接、无新表、天然持久化、天然带租户 RLS |

##### 落点：事件解耦，方向仍是 `web → {workflow, rag}`

`RagSessionService` 在 rag，而 **rag 不依赖 workflow**（§2.2），`WorkflowApprovalService` 在 workflow 也调不到 rag。故沿用本设计一贯的手法 —— **与 `WorkflowDefinitionChangedEvent` 完全同构的事件解耦**：

- **事件 `WorkflowCompletedEvent` 定义在 `common/event`**：携带 `instanceId / graphId / graphName / tenantId / originSessionId / originUserId / terminalStatus(COMPLETED|REJECTED) / outputText / decisionReason / latencyMs`。`terminalStatus` 取自**审批判决**而非实例状态（见「写回内容与边界」）；不含 FAILED —— 理由见同节。
- **workflow 侧只发事件**：`WorkflowApprovalService` 的三个 resume 终态点用现有 `ApplicationEventPublisher` 发布。**发布前必须先显式读实例填 `originSessionId` / `originUserId`**：事件在 workflow 模块发布，而这两列在 `workflow_instance` 表上（审批人那次请求的 `TenantContext` 里没有发起人身份，唯一来源是启动时落库的那两列），故发布路径应为「`resume()` 返回 `!interrupted()` → 查 `workflow_instance.origin_session_id/origin_user_id` → 连同 `decision` 判定出的 `terminalStatus` 一起 `publishEvent`」。漏这一步会回写时 `originSessionId` 恒为 null、消息永远落不进发起人会话。无监听者时天然是 no-op，因此 `doc-publish-approval` 等无会话来源的图**行为零变化**，不需要额外的 `ObjectProvider` 判空。
- **web 侧监听并落库**（web 同时依赖 workflow + rag）：新增 `SessionWorkflowResultListener`，内部调 `RagSessionService.saveConversation`。

刻意不引入 `WorkflowResultSink` 接口：本场景只有一个消费方，且事务时机正是关键约束，事件 + `@TransactionalEventListener` 一个机制同时解决"跨模块解耦"和"提交后执行"，再加一层 SPI 接口属于多余抽象。

**必须在事务提交后执行，且失败只记日志**：`approve` 带 `@Transactional`，若在事务内写会话，会话写失败会连带回滚审批决策 —— 而 `resume` 已把图跑到终点、checkpoint 不可回滚，会形成"审批被回滚但工作流已完成"的错乱状态。用 `@TransactionalEventListener(phase = AFTER_COMMIT)`，异常 `catch` 后 `log.warn`，**绝不向审批链路抛出**。

触发点穷举（实测：`instanceService.resume(...)` 的**生产调用方只有 3 个**，全部在 `WorkflowApprovalService`，且都处在 `@Transactional` 方法内）：`approve:91`、`reject:116`、`resumeRetry:140`。三处都必须是事件发布点，漏一处就漏一种终态。`WorkflowReconcileJob.expireTask` **不** 调 resume（只把任务置过期），故超时过期不产生会话回写 —— 第一期如实接受该行为并在 README 声明，不扩范围。

##### 发布条件：必须按 `WorkflowResult` 判定，不能无条件发（多 `interrupt` 场景）

上表把「resume 后再次中断」列为 ❌ 不回写，但**若在三处无条件发事件，该条会被直接违反** —— 这是本设计的一处实现约束，必须显式写明，否则含 2 个以上 `interrupt` 的 DSL 会提前收到一条假的「已完成」。

实测依据：`WorkflowInstanceService.resume` **本来就区分两种返回**（`:117-123` 命中 `InterruptionMetadata` → `updateInstance(INTERRUPTED)` + `createTask(...)` + `return WorkflowResult.interrupted(...)`；`:125-126` → `return WorkflowResult.completed(...)`），`WorkflowResult` 也已暴露 `interrupted()` 判定方法。**问题是三个调用点现在全部把返回值丢弃**：`instanceService.resume(t.getInstanceId(), Map.of("approved", decision));`（`:91`、`:116`、`:140` 三处同形）。

实现规定（改动极小，无需新增任何结构）：

```java
WorkflowResult r = instanceService.resume(t.getInstanceId(), Map.of("approved", decision));
if (!r.interrupted()) {                       // 仅真正跑到终点才回写
    publisher.publishEvent(new WorkflowCompletedEvent(... terminalStatus = decision ? COMPLETED : REJECTED ...));
}
// r.interrupted() == true：实例已回到 INTERRUPTED 并新建了审批单，
// 终态回写由该新审批单的裁决触发，本次什么都不发。
```

两条要点：

1. **判定只认 `r.interrupted()`，不认实例状态字符串**。`resume` 内部两条分支分别写 `INTERRUPTED` / `COMPLETED`，读返回值比再查一次库更直接且无竞态。
2. **`terminalStatus` 仍由判决布尔决定，与 `r` 无关**（§5.2.2「拒绝这一格的准确机制」）：`r.interrupted()==false && decision==true` → `COMPLETED`；`r.interrupted()==false && decision==false` → `REJECTED`。两个维度正交，不可合并成一个判断。
3. `resumeRetry:140` 的 `decision` 取自任务既有判决，同样能定出 `terminalStatus`，不因走重试路径而退化成只有 `COMPLETED`。

##### 数据变更：`workflow_instance` 加两列

```sql
ALTER TABLE %1$s.workflow_instance ADD COLUMN IF NOT EXISTS origin_session_id VARCHAR(128);
ALTER TABLE %1$s.workflow_instance ADD COLUMN IF NOT EXISTS origin_user_id    BIGINT;
```

写入时机：`WorkflowInstanceService.start` 里与 `TENANT_CONTEXT` 快照同源，取 `TenantContext.getSessionId()` / `getUserId()`。**非 Agent 发起的图（如 `doc-publish-approval`）两列为 NULL，监听器直接跳过**，现有语义零变化。RLS 策略不变（列级不新增策略需求）。**DDL 同步点同 §3.1 的三处**（TEMPLATE / `init.sql` / V7 脚本）—— 其中「存量租户」这一条尤其关键：`workflow_instance` 在 `TEMPLATE` 里已有 `CREATE TABLE IF NOT EXISTS`，对存量租户是 no-op，若把两列只写在建表语句里，存量租户永远拿不到，§5.2.2 的回写在存量环境会直接 `column does not exist` 报错；生产还依赖 DBA 执行 V7 才落地。

##### 写回内容与边界

| 情形 | 是否回写 | 回传文本 |
|---|---|---|
| 审批**通过**且 resume 跑到终点 | ✅ | `[工作流结果] <graph name>：\n<__final_output__>` |
| 审批**拒绝** | ✅ | `[工作流结果] <graph name>：审批未通过，流程终止。理由：<decision_reason>` |
| resume 后**再次中断**（多个 `interrupt`） | ❌ 不写回 | 等最终态，否则用户在中间态收到无意义消息。**该条由「发布条件」小节在发布侧实现，不靠监听器过滤** |
| resume **抛异常** | ❌ **拿不到，第一期如实接受** | 见下 |
| 审批任务超时过期（`WorkflowReconcileJob.expireTask`） | ❌ 不调 resume | 第一期不回写，README 声明 |

**拒绝这一格的准确机制（实测，不要写成"拒绝不跑图"）**：`WorkflowApprovalService.reject:116` 调的是 `instanceService.resume(instanceId, Map.of("approved", false))` —— **拒绝同样会 resume、图同样会继续往下跑**，`WorkflowInstanceService.resume` 内部一律 `updateInstance(instanceId, "COMPLETED", ...)`（`:124`），**框架与实例状态都不区分通过还是拒绝**。因此：

1. **回传文案必须由"判决"决定，不能由"是否跑到终点"决定**。事件里带 `terminalStatus(COMPLETED|REJECTED)`，其值取自审批判决（`approved` 布尔），与实例状态无关；拒绝时**不取 `__final_output__`**，只取 `decision_reason`。
2. 由此暴露一条 DSL 硬约束（S11）：`interrupt` 之后若还有会产生副作用的节点（`http` / `tool` / `agent`），**DSL 必须自己用 `condition` 判 `{{<interruptNodeId>_output}}` 或 `approved` 分流**，否则拒绝等于照常执行到底 —— 引擎层不做拦截（静态判定"是否检查了 approved"不可判定，且 `approved` 是保留键而非节点输出，校验器无从推断）。该约束必须写进创建接口帮助文案与 README。

**为什么 resume 失败拿不到（实测，不要写成"能回写"）**：`WorkflowInstanceService.resume` 的 catch 是 `throw new RuntimeException("workflow resume failed", e)`（`:127-129`），**不把实例置 FAILED**；`approve` 的 catch 随即 `atomicRollbackToPending` 并抛 `ResumeFailedException` → **事务回滚** → `@TransactionalEventListener(AFTER_COMMIT)` 不触发。

因此第一期对"执行失败"这一格**不做回写**，改为两处既有可见性兜底：审批人在审批中心看到 `ResumeFailedException` 并可走 `resumeRetry`；发起人侧的观感是"一直待审批"。若要做到失败也回写，得先改 `resume` 的异常语义与 `approve` 的补偿策略 —— 那是审批链路的既有行为变更，超出本期范围，列入 §9。

`saveConversation` 的 `query` 传固定说明串、`answer` 传上述文本、`tokensInput/Output` 传 0、`latencyMs` 传实例总耗时。

**两个必须知会的副作用**：

1. 追加的行会进入 `getRecentSessionDetail` 的上下文窗口，即**后续对话会把工作流结果当作历史喂给 LLM**。这是期望行为（用户能追问结果细节），但意味着 `__final_output__` 的体积直接进入后续 token 成本 —— DSL 作者需对 `end.outputVariable` 的内容规模负责。
2. 这些行会出现在按会话导出的问答记录里，且 `feedback` 默认 0。第一期**不加 `role`/`msg_type` 列**区分来源，用 `[工作流结果]` 前缀标识；若第二期需要按类型过滤或统计，届时 `ALTER TABLE` 增列（与 §9 第 5 条同一处置原则）。

##### 用户可见性说明（写进返回文本，不能只写文档）

`WorkflowTool` 中断时的返回文本必须显式包含"结果去向"，例如：

> 工作流已执行至[人工审核]节点，实例 ID=123，等待主管审批。**审批通过后结果会自动出现在本会话中，请刷新查看。**

仅说"审批后自动继续"不足以让用户知道去哪看结果（S7 的完整形态）。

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

**改造面（实测收敛）**：`ReactAgent` 的**生产代码**消费方只有三处 —— 构建 `agent/config/AgentConfig.java:49`；`agent/executor/StreamingAgentExecutor.java` 持有字段 `:60`，**阻塞**调用在 `:81`（`reactAgent.call(...)`）、**流式**入口在 `:273`（`reactAgent.getAndCompileGraph()`，该类注释 `:270` 明确不可改用 `getCompiledGraph()`，后者不懒加载）；反射刷新 `rag/config/ReactAgentToolRefresher.java:36`。另有 **3 个测试文件**需同步改造（易漏）：`agent/executor/StreamingAgentExecutorTest`、`agent/executor/StreamingAgentExecutorStreamTest`（两处 `mock(ReactAgent.class)` 注入被测对象）、`rag/config/ReactAgentToolRefresherTest`（真实 `ReactAgent.builder()` 构造 + 反射断言）。改造后前两者改为 mock `TenantReactAgentProvider`，第三者随反射通道删除而整体废弃。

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
| `condition` 表达式求值抛异常 | 实例 `FAILED`，**不静默走 `else`**（`else` 是业务分支，不能兼作错误兜底） | `ConditionNodeHandler` |
| 路由值缺失或 handle 不在路由表 | 走 `fallbackTarget`（源节点首条出边）。校验期已保证正常 DSL 不触发 | `WorkflowGraphRegistry.compile` |
| resume 抛异常 | 任务回滚 `PENDING`、事务回滚，**不回写会话**（`AFTER_COMMIT` 不触发）。审批中心可见 + `resumeRetry` | 现有逻辑，见 §5.2.2 |
| 工作流跑到终点/拒绝 | 事务提交后发 `WorkflowCompletedEvent` → 追加会话消息；写失败仅 `log.warn` | §5.2.2 |
| 租户上下文缺失 | 返回错误文本，不进入工作流；Agent 取默认实例（仅共享工具） | `WorkflowTool` / `TenantAgentCache` |
| 工具调用审计 | **当前 LLM 工具路径零审计**（`AggregatedToolCallbackProvider` 全文无 audit），本设计新增补齐；`actionType` 现值 `MCP_TOOL` 名不副实，须修正 | 见 §6.1（新增实现项，非复用） |
| Agent 实例缓存超上限 | LRU 淘汰，仅日志 INFO，不影响正确性 | `TenantAgentCache` |

统一原则：**Agent 链路里工作流的失败永远是一段给 LLM 看的文本，不是异常。**

### 6.1 LLM 工具调用审计：既有缺口，本设计必须补齐（不是「复用现有」）

**实测结论（v1.3 表格「同样落审计 / 复用现有」的说法已作废）**：`AggregatedToolCallbackProvider` 全文检索 `audit` **零命中** —— `doCall(:119) → invokeTool(:144) → agentTool.execute(params)(:177)` 全程没有任何审计调用。唯一审计写入点是 `AgentToolRegistry.recordToolAudit()`，仅由 `executeTool()` 调用；而 `executeTool()` 的**生产调用方只有 `McpToolAdapter:60` 一个**。

缺口的真实形状比「工作流工具没审计」大得多：

| 调用路径 | 是否经 `executeTool` | 是否落审计 |
|---|---|---|
| MCP 工具经 `McpToolAdapter` | 是 | 是 |
| **LLM function-calling 调用任意 `AgentTool`**（`execute` / `database_query` / `code_search` / `api_doc` / `download_file` / `searchKnowledgeBase`） | 否，走 `AggregatedToolCallbackProvider` | **全部不落** |
| 本设计新增的 `WorkflowTool` | 否，同上 | 不落 |

即高危本地工具（`execute` 可执行命令、`database_query` 可查库）在 LLM 路径上一条审计都不落。若不补，工作流工具上线等于把该合规缺口默认带进新能力，且新增的 `http` 节点同样不可追溯。

**处置（新增实现项）**：

1. 在 `AggregatedToolCallbackProvider` 的 `doCall` 内、**通过审批门之后、`agentTool.execute()` 之前**统一记审计。放这一层而非各 `AgentTool.execute` 内部：一处覆盖全部工具，且此处已还原租户上下文，`AuditLogContext` 的 `tenantId`/`userId`/`sessionId` 才取得到。
2. `AuditLogService` 在 **common**（`common/service/AuditLogService`），rag 依赖 common，可直接注入，**无需新增 SPI**。
3. **`actionType` 必须修正**：现值 `"MCP_TOOL"` 把本地工具也记成 MCP，属数据错误。按来源区分 —— LLM 路径记 `"AGENT_TOOL"`，`McpToolAdapter` 保留 `"MCP_TOOL"`；若担心历史审计查询兼容，则两处统一 `"TOOL_CALL"` 并在 `detail` 标来源。**不得沿用 `MCP_TOOL` 记录 LLM 本地工具调用。**
4. 抽为共享方法（`AgentToolRegistry` 与 provider 共用同一份 `AuditLogContext` 构造逻辑），避免两处字段漂移。审计失败一律 `catch` + `log.warn`，**不得影响工具执行**（沿用 `recordToolAudit` 现有语义）。
5. 语义与「尝试即记录」对齐：工具存在即记，执行抛异常也要记（视为一次风险调用尝试），与 `ToolApprovalService` 的 `TOOL_APPROVAL_DENIED` 记录点保持互补。

---

## 7. 测试策略

沿用仓库现有约定：单测默认执行；集成测试用 `@IntegrationTest`（`@Tag("integration-test")`，默认被 surefire `excludedGroups=integration-test` 排除，本地 `mvn test -Pintegration-test`）。

### 7.1 单元测试（正常 / 边界 / 异常）

| 测试类 | 覆盖 |
|---|---|
| `GraphSpecValidatorTest` | 正常串行图；缺 `start`；多 `start`；无 `end`；孤立节点；悬空边；未知 type；前向 `{{var}}` 引用；`end.outputVariable` 指向上游不可达/不存在变量（拒绝）；无条件扇出（拒绝）；**混合 handle 出边（部分有 `sourceHandle`，拒绝）**；**非 `condition` 节点多出边（拒绝）**；**`condition` 出边 handle 集合 ≠ `{case_0..case_{n-1}, else}`（多写/少写/重复，各一例拒绝）** |
| `JsonGraphCompilerTest` | spec → GraphDef 的节点/边/`interruptBefore`/`nodeRoles` 映射；**条件边路由表是 `handle → target` 而非 identity**（断言 `routes.get("case_0")` 等于目标节点 id，防实现者写成 identity）；**同一源节点的出边整体只进 `edges()` 或 `conditionalEdges()` 之一**；`end` 节点编译成 `StateGraph.END`；handler 缺失报错；**产出的 `NodeAction` 一律经租户快照基类包装（§2.3）** |
| `VariableResolverTest` | `{{input}}`；`{{input.field}}`；`{{nodeId_output.field}}`；缺失变量；null 值；自引用；嵌套路径越界；**`resolveValue` 返回原始类型不被 `toString` 化**（List 传入后仍是 `List`，`.size()` 得集合长度而非字符串长度 —— §3.3.3 的决定性断言） |
| `ConditionNodeHandlerTest` | 第一个 true 分支胜出并输出 `case_<下标>`；全 false 输出 `else`；表达式求值抛异常 → **节点抛异常而非回落 `else`**；受限上下文下 `T(...)`/`new` 被拒；**`{{kb_1_output}}.size() > 0` 对 List 变量成立**（验证走变量绑定而非文本替换，§3.3.3）；**`forReadOnlyDataBinding()` 下 `#v0.size()` / `#v0.field` 可用**（验证 S4 的宽松项没被一起关掉） |
| `TemplateNodeHandlerTest` / `SetVarNodeHandlerTest` | 渲染正确性；string→number 转换失败边界；多中断场景 `review_<nid>` 与 `userInput`/`review` 双键注入 |
| `HttpNodeHandlerTest` | 白名单放行；白名单外拒绝；内网/回环地址拒绝；`file://` 及其他非 http(s) scheme 拒绝；重定向不被跟随；熔断降级返回文本 |
| `WorkflowToolTest` | schema 透传；`requiresApproval()` 为 true；租户缺失返回错误文本；中断时返回说明文本而非阻塞且文本含"结果会自动出现在本会话"（§5.2.2） |
| `WorkflowToolSourceTest` | 仅返回 `ENABLED` 定义；DISABLED 不出现；查询异常降级为空列表 |
| `WorkflowDefinitionServiceTest` | 撞内置 graphId 拒绝；非法 spec 不落库；更新后发事件且事件带正确变更类型与 tenantId |
| `TenantAgentCacheTest` | 同租户复用同一实例；不同租户实例工具集互不含对方工作流；`invalidate` 后重建；LRU 超上限淘汰 |
| `AggregatedToolCallbackProviderTenantScopedTest` | 无租户上下文时只返回共享工具；有租户时追加该租户工作流工具；审批门仍生效。**注意命名**：`AggregatedToolCallbackProviderTenantTest` 已存在（commit `4b4da18`，验租户快照跨线程传播与还原），**不可复用该名**，否则会把既有回归覆盖掉 |
| `SessionWorkflowResultListenerTest` | 完成 → 按 `originSessionId`/`originUserId` 调 `saveConversation` 且文本带 `[工作流结果]` 前缀；`originSessionId` 为 null（非 Agent 发起）→ 跳过；写库抛异常 → 吞掉并 `log.warn`，不向上传播 |
| `WorkflowApprovalServiceResumeEventTest` | **按 `WorkflowResult` 决定是否发事件（§5.2.2「发布条件」）**：`resume` 返回 `completed()` + `decision=true` → 发 1 条 `COMPLETED`；返回 `completed()` + `decision=false` → 发 1 条 `REJECTED`；**返回 `interrupted()` → 一条都不发**（多 `interrupt` 场景防提前回写）；`resumeRetry` 路径同样按判决定 `terminalStatus`。三处调用点（`approve` / `reject` / `resumeRetry`）逐一覆盖 |
| `WorkflowDdlTest`（**既有类，扩展**） | 该类现已是「三处结构单一来源」的守卫（`build_containsBothTablesAndKeyParts` 等）。需追加两组断言：**(a) TEMPLATE 自身** —— `workflow_definition` 建表与 RLS / policy / GRANT 渲染到每个限定名、两条 `ADD COLUMN IF NOT EXISTS ... origin_session_id` / `origin_user_id` 存在、**无残留 `%s` 占位符**（沿用该类既有 `PLACEHOLDER` 正则）；**(b) 三处同步（§3.1「三处一致性必须有机器守卫」）** —— 以 `classpath:init.sql` / `classpath:sql/migrations/V7__workflow_definition.sql` 读取（**前置：`company-rag-common/pom.xml` 按 §3.1「读文件的前提」挂载 `./sql/` 为 testResource**，否则会因取不到文件而 flaky 失败），断言 TEMPLATE 的每个列名+类型逐条出现，读不到文件即失败。这是唯一能在 CI 拦住 DDL 漂移的自动化点（S1） |

### 7.2 集成测试

| 测试类 | 覆盖 |
|---|---|
| `WorkflowDefinitionDdlIT` | 建租户后表存在、RLS 生效、租户 A 读不到租户 B 的定义；**`workflow_instance.origin_session_id` / `origin_user_id` 两列在存量租户迁移后存在（§5.2.2「数据变更」，与 S1 同类风险）**。**覆盖范围须如实声明**：本 IT 走的是 runner / `WorkflowDdl.build` 路径（TEMPLATE），而生产实际依赖 DBA 手动执行 V7（Flyway 被 exclude），**即 IT 验证的不是生产路径**，V7 真路径零自动化覆盖 —— 这是与 V6 同源的架构性残留，本期不试图用测试解决，改由两道非测试手段兜：① `WorkflowDdlTest` 的三处同步断言（§3.1）在合并前拦住 V7 与 TEMPLATE 字段漂移；② `deploy-log.md` 部署清单增一条「执行 V7 前，先对照 `WorkflowDdl.build('tenant_x')` 输出做字段预检」，把人工核对变成有基准的核对 |
| `JsonGraphWorkflowIT` | DB 读定义 → 编译 → 跑到 interrupt → 审批 → resume 完成，全链路带 checkpoint；**并断言完成后发起人会话新增一行 `[工作流结果]`（§5.2.2 端到端）** |
| `TenantAgentIsolationIT` | 两个租户各建一个工作流，断言各自 Agent 工具集只含自己的、且互相看不到对方 graphId；**并断言 `AgentToolRegistry.hasTool(租户工作流 graphId) == false`（S10）** |

### 7.3 验证范围（窄化执行）

改动落在 common/agent/workflow/rag/web，实现期按模块跑，**不跑全仓套件**：

```bash
mvn -o -am -pl company-rag-common test -Dtest=WorkflowDdlTest \
    -Dsurefire.failIfNoSpecifiedTests=false      # S1：DDL 三处同步点的唯一 CI 守卫
mvn -o -am -pl company-rag-workflow test
mvn -o -am -pl company-rag-agent test
# §2.3 基类下沉 PR 的回归面（只跑 web 侧既有 4 个 DocPublish 测试，不跑 web 全量）
mvn -o -pl company-rag-web -am test \
    -Dtest='DocPublish*Test' -Dsurefire.failIfNoSpecifiedTests=false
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
| S1 | 新表结构漂移：DDL 有 **3 个同步点**（`WorkflowDdl.TEMPLATE` / `sql/init.sql` / 手动 V 脚本），且 Flyway 被 exclude、生产以非属主启动时 runner 降级为 warn 不落地 → 存量租户与生产环境 500 | 严重 | 三处逐字段一致 + 新建 `V7__workflow_definition.sql` + `deploy-log.md` 记 DBA superuser 前置项；**一致性由 `WorkflowDdlTest` 新增的「读 init.sql / V7 文本做包含式比对」断言机器守卫**（仅测 TEMPLATE 字符串不足以覆盖手抄副本，§3.1）；`WorkflowDefinitionDdlIT` 另须声明其只覆盖 runner 路径（§7.2） |
| S2 | 漏 `FORCE ROW LEVEL SECURITY`/policy → 跨租户读定义（内含提示词与内部接口地址，属敏感数据） | 严重 | 与 `workflow_instance` 同构 + IT 断言跨租户不可见（R2） |
| S3 | `http` 节点是 SSRF 入口 | 严重 | 新增配置 `app.workflow.http-allowed-hosts`（逗号分隔，白名单式，默认空=全部拒绝），参照 `ExecuteTool` 的 `app.trusted-dirs` 白名单思路；解析后拒绝私有/回环/链路本地地址；禁 `file://`、禁重定向跟随。**实现约束（实测）**：全仓 pom **无 Apache HttpClient5 依赖**，RestClient 仅 `SpringAiTimeoutConfig` 与 `SiliconFlowRerankClient` 两处使用，故本节点必须**自建显式配置的 `RestClient`**，不得复用容器里现成的那个。是否跟随重定向**取决于底层工厂**：`SimpleClientHttpRequestFactory`（`HttpURLConnection`）同协议自动跟随，`JdkClientHttpRequestFactory` 默认 `Redirect.NEVER`。因此"禁重定向"不能只写一句话，必须钉死工厂选型并显式设策略；`file://` 同理 —— `SimpleClientHttpRequestFactory` 对 `file:` URL 经 `URL.openConnection()` 能真的读到本地文件，仅做 URI 解析校验不够，须在发起连接前按 scheme 白名单（只允许 `http`/`https`）拒绝 |
| S4 | `condition` 的 SpEL 等于代码执行 | 严重 | 用 `SimpleEvaluationContext.forReadOnlyDataBinding()`：禁 `T(...)`/`new`/bean 引用/属性写入，但**必须开属性与方法读取**（否则绑定变量后 `#v0.size()`、`#v0.field` 取不到，§3.3.3 的示例直接失效）。安全边界靠「禁类型引用与构造」而非「禁成员访问」实现 |
| S5 | 租户级定义热更与在跑实例混用不同版本图 | 警告 | 第一期接受该行为并在文档声明；第二期由版本管理闭环 |
| S6 | `agent` 节点内可再调工作流工具 → 无限递归 | 警告 | **必须规定子 agent 的工具来源，光写"排除 WorkflowTool"不够**：`AgentNodeHandler` 若图省事走 `TenantReactAgentProvider.agentFor(tenantId)` 拿现成实例，而该实例的工具集按 §5.5 定义**本来就包含本租户全部 `WorkflowTool`**，白名单形同虚设。规定：`ToolNodeHandler` 与 `AgentNodeHandler` 的工具源**只能是 `AgentToolRegistry`**（全局注册表，因 S10 天然不含 `WorkflowTool`），并显式禁止注入 `TenantReactAgentProvider` / `TenantToolCallbackProvider`；另按类型判定排除（不靠命名约定）+ 递归深度限 1 兜底 |
| S7 | 中断语义变化：工作流中断不阻塞，用户可能误以为流程已结束 | 警告 | 返回文本必须显式带「等待审批」「实例 ID」；README 与 API 文档同步说明 |
| S8 | 每租户 Agent 实例导致内存/重建成本上升 | 警告 | 有界 LRU + 命中率日志；实例构建复用现有逻辑，不引入新分配模式 |
| S9 | 定义 `description` 写不好 → LLM 选错或永不选中 | 建议 | 创建接口强制非空；第二期提供「试跑」端点辅助调优 |
| S10 | `WorkflowTool` 被误注册为 Spring Bean → `AgentToolRegistry` 的 `List<AgentTool>` 自动收集，跨租户泄漏原地复发 | 严重 | 类不加任何 stereotype 注解、只由 `WorkflowToolSource` 按租户 `new`；类注释写明约束 + `TenantAgentIsolationIT` 断言全局注册表不含该 graphId |
| S11 | `interrupt` 之后的副作用节点（`http`/`tool`/`agent`）在**审批拒绝后照常执行** —— `reject:116` 同样 `resume(approved=false)`，引擎与实例状态都不区分通过/拒绝 | 严重 | DSL 硬约束：`interrupt` 后若有副作用节点，必须由 `condition` 判 `approved` 或 `{{<interruptNodeId>_output}}` 分流。引擎层不做静态拦截（不可判定），约束写进创建接口帮助文案与 README；回传文案由判决而非「是否跑到终点」决定（§5.2.2） |
| S12 | LLM 路径工具调用零审计（含 `execute`/`database_query` 等高危本地工具），本设计新增的 `http` 节点与 `WorkflowTool` 同样不可追溯 | 严重 | §6.1 新增统一审计点，并修正 `actionType=MCP_TOOL` 的名不副实；审计失败仅 `log.warn`，不影响工具执行 |

---

## 9. 第二期清单（本期不实现，仅锚定不返工）

1. 前端画布（Vue Flow CDN UMD 引入，与现有 Vue3 + Element Plus 无构建架构兼容）。
2. `NodeSchema` 元数据层：一份声明同时驱动前端表单渲染 + 后端校验 + JSON 编辑。
3. 定义版本与发布状态机、SSE 节点级进度、失败步骤 `retry-step`。
4. 并行/循环节点（需先解除 `AgentConfig.java:89-93` 的单线程约束，属独立议题）。
5. 平台级共享定义 + 租户覆盖（本期**不预留** `source`/`is_builtin` 列，避免无用字段；届时用 `ALTER TABLE` 增列即可）。
6. resume 失败也回写会话：需先改 `WorkflowInstanceService.resume` 的异常语义（失败时置实例 FAILED 而非只抛 `RuntimeException`）与 `WorkflowApprovalService.approve` 的补偿策略，使失败终态能进入 `AFTER_COMMIT` 事件（§5.2.2）。

---

## 10. 文档漂移提醒（实现时不要踩）

- `.gientech/harness/boundaries.md` 只描述 7 个模块（实际 10 个），且 `rag`/`agent` 依赖方向写反；`.gientech/docs/DESIGN-PHILOSOPHY-v8.md` 的线性依赖链与「统一使用 MyBatis-Plus Page」均已过期。
- 权威依据：`iron-rules.md` R1 白名单表 + `scripts/check-module-deps.sh` + `api-contracts.md`（分页手写、响应字段是 `msg` 不是 `message`）。
- 顺带发现、本期不修的既有缺陷：前端 `chatMode` 三选（`templates/index.html:138-144`）传到 `ChatRequest.mode` 但后端从未消费；`agent_skills/get-weather/SKILL.md:14` 依赖的 `fetch_url` 工具在注册表中不存在。
