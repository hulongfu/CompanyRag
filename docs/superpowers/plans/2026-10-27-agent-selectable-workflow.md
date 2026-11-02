# CompanyRag Agent 可选工作流（第一期）实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让租户以 JSON DSL 定义的多步骤工作流成为 ReactAgent 可像工具一样选中的能力——定义入库（租户级 + RLS）、JSON 编译为既有 `GraphDef` 复用全部 checkpoint/中断/审批链路、每租户一套 ReactAgent 只暴露本租户工作流、审批完成后结果自动回写发起人会话，并补齐 LLM 工具路径的审计缺口。

**Architecture:** 依赖方向红线（R1，`scripts/check-module-deps.sh` 白名单）零变更：`workflow → common,tenant`、`agent → common,tenant`、`rag → agent,common,document,mcp-client,tenant`、`web → agent,document,rag,tenant,workflow`。`WorkflowTool implements AgentTool` 只落 web；跨模块失效与结果回写全部经 common 事件解耦（`WorkflowDefinitionChangedEvent` / `WorkflowCompletedEvent`）；`WorkflowTool` 严禁注册为 Spring Bean，由 `WorkflowToolSource` 按租户 `new`，防止 `AgentToolRegistry` 自动收集造成跨租户泄漏。

**Tech Stack:** Java 17、Spring Boot 3.4.4、spring-ai-alibaba-graph-core 1.1.2.2、MyBatis-Plus 3.5.9（注解 Mapper，不新增 XML）、SpEL（受限 `EvaluationContext`）、Resilience4j 2.2.0（`llm`/`http` 节点熔断）、PostgreSQL 16 RLS、JUnit 5 + Mockito（subclass mock maker）。

**Spec 来源：** `docs/superpowers/specs/2026-10-27-agent-selectable-workflow-design.md`（v1.6）。本计划所有类名/方法签名/构造参数已对当前工作区实码逐条核对（见「关键实码事实」）。

---

## 关键实码事实（实施前必读，避免写错调用）

| # | 事实 | 证据 |
|---|---|---|
| F1 | `AgentTool` 接口：`getName()/getDescription()/getParameterSchema():Map<String,Object>/execute(Map):String`，`default boolean requiresApproval(){return false;}` | `company-rag-agent/.../tool/AgentTool.java` |
| F2 | `AgentToolRegistry` 构造注入 `List<AgentTool>` 自动收集；有 `getTool/hasTool/listTools():List<Map>/getAllTools()`；`executeTool()` 内 `recordToolAudit(name)` 的 `actionType="MCP_TOOL"`，其生产调用方仅 `McpToolAdapter` | `company-rag-agent/.../tool/AgentToolRegistry.java` |
| F3 | `AggregatedToolCallbackProvider` 构造函数现为 **3 参**（`AgentToolRegistry/McpClientRegistry/ToolApprovalService`），内部 `new ObjectMapper()`；`invokeTool()` 审批门后直接 `agentTool.execute(params)`，**全文无 audit** | `company-rag-rag/.../config/AggregatedToolCallbackProvider.java:38-46,144-186` |
| F4 | 既有测试 `AggregatedToolCallbackProviderTenantTest:69` 直接 `new AggregatedToolCallbackProvider(registry, mock(McpClientRegistry.class), approvalService)`——构造函数扩参后**必须同步改**；新测试类**不得复用该名** | `company-rag-rag/src/test/.../AggregatedToolCallbackProviderTenantTest.java` |
| F5 | `AgentConfig` 唯一 `@Bean reactAgent(ChatModel, ToolCallbackProvider, @Value("${app.skill-base:./agent_skills}"))`；`ReactAgent.builder().name("rag-agent").systemPrompt(...).model(...).toolCallbackProviders(...).hooks(List.of(skillsHook)).enableLogging(true)`；`:89-93` 有【线程模型约束，勿改】注释（禁并行工具执行/图内并行节点），**迁移到 AgentFactory 时原样保留** | `company-rag-agent/.../config/AgentConfig.java` |
| F6 | `StreamingAgentExecutor` 持 `private final ReactAgent reactAgent`（`@RequiredArgsConstructor`）；阻塞路径 `reactAgent.call(messages, configWithTenantSnapshot())`；流式路径 `reactAgent.getAndCompileGraph()`（注释明确**不可**改用 `getCompiledGraph()`，后者不懒加载） | `company-rag-agent/.../executor/StreamingAgentExecutor.java:60,81,273` |
| F7 | `ReactAgentToolRefresher` 只有一个 `@EventListener onMcpToolRegistryChanged`，反射刷 `llmNode/toolNode`；随每租户实例化整体删除，其职责由 rag 新监听器 `TenantAgentCache.invalidateAll()` 补偿 | `company-rag-rag/.../config/ReactAgentToolRefresher.java:50-54` |
| F8 | `WorkflowGraphRegistry`：`defs:Map<String,GraphDef>` **全局、无租户维度**；`cache/saverCache` 键 `graphId::tenantId`；`compile()` 只有 `sg.addEdge(e.from,e.to)`，无 `addConditionalEdges`；`approverRoleOf` 只查 `defs`；registry 由 `WorkflowAutoConfig` 的 `@Bean` 创建（非 `@Component`） | `company-rag-workflow/.../engine/WorkflowGraphRegistry.java`、`.../config/WorkflowAutoConfig.java:28-32` |
| F9 | `GraphDef` 接口方法：`graphId()/nodes()/edges()/interruptBeforeNodes()/default nodeRoles()`；`Edge` 仅 `from,to`；内置图 `demo-approval`（WorkflowAutoConfig）与 `doc-publish-approval`（web `DocPublishWorkflowConfig`） | 同 F8 |
| F10 | `WorkflowInstanceService.start`：预取 `nextInstanceId()` → `threadId="wf:{tenantId}:{instanceId}"` → `init.put(WorkflowKeys.TENANT_CONTEXT, TenantContextSnapshot.captureNow())` → `invokeAndGetOutput`；`WorkflowResult.completed(instanceId, out)` 的 `out` 是 `NodeOutput`；`resume` 成功分支一律 `updateInstance(COMPLETED)`，**不区分通过/拒绝** | `company-rag-workflow/.../service/WorkflowInstanceService.java:53-129` |
| F11 | `WorkflowApprovalService`：`approve:91`/`reject:116`/`resumeRetry:140` 三处 `instanceService.resume(...)` **全部丢弃返回值**，且都在 `@Transactional` 方法内；类中目前**没有** `WorkflowInstanceMapper` 与 `ApplicationEventPublisher` | `company-rag-workflow/.../service/WorkflowApprovalService.java` |
| F12 | `WorkflowResult` 已有 `interrupted()/instanceId()/taskId()/output()` | `company-rag-workflow/.../service/WorkflowResult.java` |
| F13 | `WorkflowDdl.TEMPLATE` 索引式 `%1$s`（**切勿改普通 `%s`**）；现含 4 个 `CREATE TABLE IF NOT EXISTS`、2 个 `ENABLE ROW LEVEL SECURITY`；`WorkflowDdlTest.build_isIdempotentReplaySafe` 断言 4、`build_containsCheckpointTables...` 断言 2 —— 加 `workflow_definition` 后需改为 **5 / 3** | `company-rag-common/.../constant/WorkflowDdl.java`、`.../WorkflowDdlTest.java` |
| F14 | `company-rag-common/pom.xml` **无 `<testResources>`**；`sql/init.sql` 与 `sql/migrations/` 在仓库根，不在 common 测试 classpath；挂载 `./sql` 后 classpath 路径是 `init.sql` 与 `migrations/V7__...sql`（spec 写的 `sql/migrations/...` 前缀有误，以实际挂载根为准） | `company-rag-common/pom.xml` |
| F15 | `sql/migrations/V6__document_approval_readability.sql` 头部注释即「Flyway 已 exclude、生产必须 DBA superuser 手动执行」的样板；`deploy-log.md:1452-1474` 是 V6 部署清单项样板 | `sql/migrations/V6__...sql:12-22`、`deploy-log.md` |
| F16 | `TenantAwareNodeAction`（web）：`apply` 里 `resolveSnapshot`（对象/Map 双形态）+ 保存并还原调用方上下文；继承方仅 `DocPublishApplyResultNode:26`、`DocPublishGateNode:16` | `company-rag-web/.../workflow/TenantAwareNodeAction.java` |
| F17 | `NodeAction`（workflow）：`nodeId()` + `apply(OverAllState)` + `default asAsync()`；`WorkflowKeys` 现仅 `TENANT_CONTEXT`/`APPROVED` | `company-rag-workflow/.../engine/` |
| F18 | `SimpleEvaluationContext` **不支持 `setVariable`**（SpEL `#var` 需 `EvaluationContext` 支持变量查找）→ 必须自建 `EvaluationContext` 实现：委托 `SimpleEvaluationContext.forReadOnlyDataBinding().build()` 的属性/方法访问器，`getTypeLocator()` 返回 `TypeLocator.NILL` 禁 `T(...)`，`getConstructorResolvers()` 返回空禁 `new`，`getVariableLookup()` 查变量表 | Spring 6 `SimpleEvaluationContext` 行为 |
| F19 | `TenantContext` 静态方法含 `getSessionId()/getUserId()/getTenantId()/getSchema()`；`TenantContextSnapshot.captureNow()/apply()/of(tenantId,schema)/fromMap(Map)` | `company-rag-tenant/.../context/` |
| F20 | `AuditLogContext`（builder）字段：`actionType/targetType/targetId/detail/tenantId(String)/userId/ipAddress`；`AuditLogService.recordAsync(ctx)` 在 common | `company-rag-common/.../model/AuditLogContext.java` |
| F21 | `RagSessionService.saveConversation(Long tenantId, String sessionId, Long userId, String query, String answer, String context, Integer tokensInput, Integer tokensOutput, Integer latencyMs):Long` | `company-rag-rag/.../service/RagSessionService.java` |
| F22 | `BizException(int code, String msg)`（`GlobalExceptionHandler` 不加 `@ResponseStatus`，HTTP 恒 200、冲突码在 `R.code`）；统一响应 `R.ok(data)/R.fail(code,msg)`，字段是 `msg` 不是 `message` | `company-rag-common/.../exception/BizException.java`、`.../model/R.java` |
| F23 | `WorkflowInstance` 实体现无 `originSessionId/originUserId`；`@TableId(type=IdType.INPUT)` 序列预取；`RagQuery` 有 `tenantId/query/topK/userId` 字段，`RagSearchService.retrieve(RagQuery):List<RagResult.ChunkResult>` | `company-rag-workflow/.../domain/model/WorkflowInstance.java`、`company-rag-rag/.../model/RagQuery.java` |
| F24 | workflow pom **无 resilience4j**；根 pom `dependencyManagement` 已有 `resilience4j-spring-boot3:2.2.0`，照 `company-rag-rag/pom.xml:52-53` 无版本引用即可 | `company-rag-workflow/pom.xml`、`pom.xml:100-102` |
| F25 | 集成测试注解 `@IntegrationTest`（`@SpringBootTest + @ActiveProfiles("dev") + @Tag("integration-test")`），默认被 surefire 排除 | `company-rag-common/src/test/java/com/company/rag/common/IntegrationTest.java` |
| F26 | 无 MP 分页插件 → 列表分页手写 `LIMIT/OFFSET` + 独立 count（先例 `EvalRegressionReportMapper`） | spec §4.4 |
| F27 | `-pl <模块> -am` 时 `-Dtest` 会作用到上游模块，无匹配即 BUILD FAILURE，**必须带** `-Dsurefire.failIfNoSpecifiedTests=false` | 既有计划实证 |

---

## 文件结构（File Structure）

**前置 PR（Task 0，单独提交，不夹带 DSL 代码）**

| 文件 | 动作 | 职责 |
|---|---|---|
| `company-rag-workflow/src/main/java/com/company/rag/workflow/engine/TenantAwareNodeAction.java` | 新建（自 web 原样下沉） | 节点租户快照基类（对象/Map 双形态还原 + 调用方上下文保存还原） |
| `company-rag-web/.../web/workflow/TenantAwareNodeAction.java` | **删除** | — |
| `company-rag-web/.../web/workflow/DocPublishGateNode.java` / `DocPublishApplyResultNode.java` | 修改 | import 改到 workflow.engine |

**第一期主体（Task 1–14）**

| 模块 | 文件 | 动作 | 职责 |
|---|---|---|---|
| common | `event/WorkflowDefinitionChangedEvent.java` | 新建 | 定义变更事件（自带 tenantId/graphId/changeType） |
| common | `event/WorkflowCompletedEvent.java` | 新建 | 工作流终态事件（回传发起人会话） |
| common | `constant/WorkflowDdl.java` | 修改 | TEMPLATE 追加 `workflow_definition` 表 + `workflow_instance` 两列 |
| common | `pom.xml` | 修改 | 挂载 `../sql` 为 testResource（保留默认） |
| common | `model/AuditLogContexts.java` | 新建 | 工具调用 `AuditLogContext` 共享构造（registry 与 provider 共用） |
| common(测试) | `constant/WorkflowDdlTest.java` | 修改 | 计数 4→5/2→3 + 三处同步包含式断言 |
| 仓库根 | `sql/init.sql` | 修改 | 追加 `workflow_definition` 裸名表 + 两列 |
| 仓库根 | `sql/migrations/V7__workflow_definition.sql` | 新建 | DBA 手动通道（DO LOOP 逐租户） |
| 仓库根 | `deploy-log.md` | 修改 | V7 部署前置项 |
| workflow | `engine/WorkflowKeys.java` | 修改 | `FINAL_OUTPUT="__final_output__"`、`INPUT="input"`、`ROUTE_PREFIX="_route_"`、`OUTPUT_SUFFIX="_output"`、`REVIEW_PREFIX="review_"` |
| workflow | `engine/WorkflowGraphRegistry.java` | 修改 | `GraphDef.conditionalEdges()`(default)+`ConditionalEdge`、`hasDef()`、`invalidate()`、`tenantDefs`、`defSource` 兜底加载、`@EventListener`、compile 条件边 |
| workflow | `dsl/GraphSpec/NodeSpec/EdgeSpec.java` | 新建 | JSON DSL 模型（record） |
| workflow | `dsl/VariableResolver.java` | 新建 | `resolveText` / `resolveValue` 双入口 |
| workflow | `dsl/GraphSpecValidator.java` | 新建 | 保存期静态校验 |
| workflow | `dsl/NodeSpecHandler.java`、`dsl/HandlerContext.java` | 新建 | handler SPI + Spring 懒取入口 |
| workflow | `dsl/handler/Start/End/Interrupt/Template/SetVar/Condition/Llm/Http NodeHandler.java` | 新建 | 能力无关 handler ×8 |
| workflow | `dsl/WorkflowLlmClient.java`、`dsl/WorkflowHttpClient.java` | 新建 | 熔断客户端（`workflow-llm`/`workflow-http`） |
| workflow | `dsl/JsonGraphCompiler.java`、`dsl/DynamicGraphDefSource.java` | 新建 | GraphSpec→GraphDef；按租户从 DB 兜底加载编译 |
| workflow | `domain/model/WorkflowDefinition.java`、`domain/repository/WorkflowDefinitionMapper.java` | 新建 | 定义持久化（注解 Mapper） |
| workflow | `service/WorkflowDefinitionService.java` | 新建 | CRUD+校验+撞名拒绝+提交后发事件 |
| workflow | `domain/model/WorkflowInstance.java` | 修改 | `originSessionId/originUserId` |
| workflow | `service/WorkflowInstanceService.java` | 修改 | start 落 origin 两列 |
| workflow | `service/WorkflowApprovalService.java` | 修改 | 三处 resume 按 `interrupted()` 发 `WorkflowCompletedEvent` |
| workflow | `pom.xml` | 修改 | `resilience4j-spring-boot3`、`spring-ai-client-chat` |
| agent | `tool/TenantToolSource.java`、`tool/TenantToolCallbackProvider.java`、`executor/TenantReactAgentProvider.java` | 新建 | SPI ×3 |
| agent | `config/AgentFactory.java` | 新建 | 由 `AgentConfig.reactAgent` Bean 方法改造（skills 共享单例） |
| agent | `config/TenantAgentCache.java` | 新建 | `TenantReactAgentProvider` 实现（有界 LRU） |
| agent | `config/AgentConfig.java` | **删除** | 单例 ReactAgent Bean 退役 |
| agent | `executor/StreamingAgentExecutor.java` | 修改 | `ReactAgent` 字段 → `TenantReactAgentProvider` |
| agent(测试) | `StreamingAgentExecutorTest/StreamTest` | 修改 | 改 mock provider |
| rag | `config/AggregatedToolCallbackProvider.java` | 修改 | 5 参构造、共享/租户工具分层、`toCallback` 提公开、审计点 |
| rag | `config/RagTenantToolCallbackProvider.java` | 新建 | `TenantToolCallbackProvider` 实现 |
| rag | `config/WorkflowDefinitionRefresher.java` | 新建 | 定义变更→单租户失效；MCP 变更→invalidateAll |
| rag | `config/ReactAgentToolRefresher.java` + `ReactAgentToolRefresherTest.java` | **删除** | 反射通道退役（与 `AgentConfig` 同批，Task 9 删，防启动失败窗口） |
| rag(测试) | `AggregatedToolCallbackProviderTenantTest.java` | 修改 | 构造点扩参 |
| rag(测试) | `AggregatedToolCallbackProviderTenantScopedTest.java` | 新建 | 租户维度工具集 + 审批门 |
| web | `web/workflow/WorkflowTool.java`、`WorkflowToolSource.java` | 新建 | 工作流工具（**非 Spring Bean**） |
| web | `web/workflow/definition/Knowledge/Tool/Agent NodeHandler.java` | 新建 | 跨能力 handler ×3 |
| web | `web/workflow/SessionWorkflowResultListener.java` | 新建 | AFTER_COMMIT 回写会话 |
| web | `web/controller/WorkflowDefinitionController.java` | 新建 | 定义 CRUD REST（`R<T>`） |
| bootstrap | `application.yml` | 修改 | `app.workflow.http-allowed-hosts`、`rag.agent.tenant-cache.max-entries` |

---

## 依赖注入总表（照此逐类补齐，否则按编号顺序实现必然卡编译）

| # | 类 | 需新增依赖 | 出自 Task |
|---|---|---|---|
| 1 | `WorkflowGraphRegistry`（`@Bean` 创建于 `WorkflowAutoConfig`） | `DynamicGraphDefSource`（setter 注入，`WorkflowAutoConfig` 里 `ObjectProvider.getIfAvailable()` 装配，防构造环）；`ApplicationEventPublisher` 无需注入（`@EventListener` 方法参数即可） | Task 5 / 7 |
| 2 | `GraphSpecValidator` | `List<NodeSpecHandler>`（取已注册 type 集合） | Task 4 |
| 3 | `JsonGraphCompiler` | `List<NodeSpecHandler>` | Task 7 |
| 4 | `WorkflowLlmClient` | `ObjectProvider<ChatModel>` | Task 6 |
| 5 | `WorkflowHttpClient` | `@Value("${app.workflow.http-allowed-hosts:}")`（自建 `RestClient.create()`，**不得注入容器现成 RestClient**） | Task 6 |
| 6 | `WorkflowDefinitionService` | `WorkflowDefinitionMapper`、`GraphSpecValidator`、`WorkflowGraphRegistry`、`ApplicationEventPublisher`、`ObjectMapper` | Task 8 |
| 7 | `DynamicGraphDefSource` | `WorkflowDefinitionMapper`、`JsonGraphCompiler`、`ObjectMapper` | Task 7 |
| 8 | `WorkflowApprovalService`（现为 `mapper` 构造 + `@Lazy` setter `instanceService`） | 构造新增 `WorkflowInstanceMapper`、`WorkflowDefinitionMapper`、`ApplicationEventPublisher`（**同步改 `WorkflowInfraIntegrationTest:116` 手动装配 `new WorkflowApprovalService(taskMapper)`**） | Task 12 |
| 9 | `TenantAgentCache` | `AgentFactory`、`TenantToolCallbackProvider`、`@Value("${rag.agent.tenant-cache.max-entries:64}")` | Task 9 |
| 10 | `StreamingAgentExecutor` | 字段 `ReactAgent reactAgent` → `TenantReactAgentProvider tenantReactAgentProvider`（`@RequiredArgsConstructor` 自动；`StreamingAgentExecutorTest:34`、`StreamingAgentExecutorStreamTest:70` 构造点同步改） | Task 9 |
| 11 | `AggregatedToolCallbackProvider` | `List<TenantToolSource>`、`AuditLogService`（构造 3→5 参；`AggregatedToolCallbackProviderTenantTest:69` 构造点同步改） | Task 10 |
| 12 | `WorkflowTool` | 构造入参：`WorkflowDefinition`、`WorkflowInstanceService`（非 Bean，由 ToolSource `new` 出来） | Task 11 |
| 13 | `WorkflowToolSource` | `WorkflowDefinitionMapper`、`WorkflowInstanceService` | Task 11 |
| 14 | `KnowledgeNodeHandler` | `RagSearchService`；`ToolNodeHandler`：`AgentToolRegistry`；`AgentNodeHandler`：`ChatModel` | Task 11 |
| 15 | `SessionWorkflowResultListener` | `RagSessionService`（web 已依赖 rag） | Task 12 |
| 16 | `WorkflowDefinitionRefresher`（rag） | `TenantReactAgentProvider` | Task 12 |

---

## Task 0（前置 PR）: `TenantAwareNodeAction` 下沉到 workflow/engine

> 独立提交，只动基类位置与继承关系，不夹带 DSL 代码。回归面实测只有 `DocPublishGateNode:16`、`DocPublishApplyResultNode:26` 两个继承方。真正的风险点在既有 `doc-publish-approval` 的 resume 路径（快照 Map 形态还原），DSL 测试碰不到，必须跑既有 4 个 DocPublish 测试。

**Files:**
- Create: `company-rag-workflow/src/main/java/com/company/rag/workflow/engine/TenantAwareNodeAction.java`
- Delete: `company-rag-web/src/main/java/com/company/rag/web/workflow/TenantAwareNodeAction.java`
- Modify: `company-rag-web/src/main/java/com/company/rag/web/workflow/DocPublishGateNode.java`、`DocPublishApplyResultNode.java`（import 换包名）

- [ ] **Step 1: 在 workflow 新建基类（内容原样照搬 web 版，仅改 package；类注释补一句下沉原因）**

```java
package com.company.rag.workflow.engine;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;

import java.util.Map;

/**
 * 业务节点基类：负责在节点执行前后恢复/清理租户上下文。
 *
 * <p>图节点经 {@code AsyncNodeAction.node_async} 包装后可能在非请求线程执行，
 * 请求线程的 {@code TenantContext}（ThreadLocal）不会自动透传，因此必须由
 * {@code start} 时写入 state 的 {@link TenantContextSnapshot} 显式恢复，否则
 * MyBatis 的 search_path 与 RLS 的 app.tenant_id 都会落到默认 schema（R2 风险）。</p>
 *
 * <p>自 web 模块下沉：workflow 侧 DSL handler 同样必须经本基类包装（租户快照统一施加于
 * {@code JsonGraphCompiler}），而 workflow 不得依赖 web，故基类落本模块（只依赖 tenant，方向合法）。</p>
 */
public abstract class TenantAwareNodeAction implements NodeAction {

    @Override
    public final Map<String, Object> apply(OverAllState state) throws Exception {
        TenantContextSnapshot snapshot = resolveSnapshot(state.data().get(WorkflowKeys.TENANT_CONTEXT));
        if (snapshot == null) {
            // 缺失快照说明该实例不是经 WorkflowInstanceService.start 启动的，直接失败比静默走默认 schema 安全
            throw new IllegalStateException("missing tenant context snapshot in workflow state, node=" + nodeId());
        }
        // 节点可能运行在请求线程（graph 同步执行），此时须保存并还原调用方上下文，
        // 不能无条件 clear，否则 start 后续的建审批任务会丢失 schema（R2 风险）。
        Long previousTenantId = TenantContext.getTenantId();
        String previousSchema = TenantContext.getSchema();
        snapshot.apply();
        try {
            return doApply(state, snapshot);
        } finally {
            if (previousTenantId != null) {
                TenantContext.setTenantId(previousTenantId);
                if (previousSchema != null) {
                    TenantContext.setSchema(previousSchema);
                }
            } else {
                // 执行前本线程无租户上下文，说明运行在共享线程池的 worker 上，必须清理防串扰
                TenantContext.clear();
            }
        }
    }

    /**
     * 解析 state 中的租户快照：同进程 start 拿到的是快照对象，跨进程 resume 经 checkpoint
     * JSON 反序列化后是 Map，两种形态都要还原，否则审批通过后节点会 fail-closed 卡死文档。
     */
    private static TenantContextSnapshot resolveSnapshot(Object snapshotObj) {
        if (snapshotObj instanceof TenantContextSnapshot snapshot) {
            return snapshot;
        }
        if (snapshotObj instanceof Map<?, ?> map) {
            Map<String, Object> typed = new java.util.HashMap<>();
            map.forEach((k, v) -> {
                if (k instanceof String key) {
                    typed.put(key, v);
                }
            });
            return TenantContextSnapshot.fromMap(typed);
        }
        return null;
    }

    /** 在已恢复租户上下文的线程内执行真实业务动作。 */
    protected abstract Map<String, Object> doApply(OverAllState state, TenantContextSnapshot snapshot) throws Exception;
}
```

- [ ] **Step 2: 删除 web 版基类，两个继承方 import 改为 `com.company.rag.workflow.engine.TenantAwareNodeAction`**

```bash
cd /d/tmp/CompanyRag && rm company-rag-web/src/main/java/com/company/rag/web/workflow/TenantAwareNodeAction.java
grep -rn "web.workflow.TenantAwareNodeAction" --include=*.java .   # 预期无输出（继承方同包引用，只删 import 行即可）
```

- [ ] **Step 3: 回归验证（基类下沉的全部风险面 = 既有图节点，不跑 web 全量）**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-web -am test -Dtest='DocPublish*Test' -Dsurefire.failIfNoSpecifiedTests=false
```
Expected: BUILD SUCCESS，`DocPublishApplyResultNodeTest`、`DocPublishApprovalTriggerTest`、`DocPublishExpiryListenerTest`、`DocPublishSubmitGuardTest` 全绿（其中断言 resume 路径行为与下沉前一致）。

- [ ] **Step 4: 提交（前置 PR 单独成 commit）**

```bash
cd /d/tmp/CompanyRag && git add -A && git commit -m "refactor(workflow): TenantAwareNodeAction 自 web 下沉到 workflow/engine，为 DSL handler 统一租户快照包装做前置"
```

---

## Task 1: common 事件两类（定义变更 + 工作流终态）

**Files:**
- Create: `company-rag-common/src/main/java/com/company/rag/common/event/WorkflowDefinitionChangedEvent.java`
- Create: `company-rag-common/src/main/java/com/company/rag/common/event/WorkflowCompletedEvent.java`

- [ ] **Step 1: 定义变更事件（必须自带 tenantId：消费发生在监听线程，不能靠 TenantContext 现取）**

```java
package com.company.rag.common.event;

import lombok.Getter;

/**
 * 工作流定义变更事件（创建/更新/删除/启停）。
 *
 * <p>两级失效的触发源：workflow 侧 {@code WorkflowGraphRegistry} 清图编译缓存，
 * rag 侧监听器失效当前租户 ReactAgent 实例。事件必须自带 tenantId——监听可能发生在
 * 非请求线程，不能依赖 TenantContext（ThreadLocal）现取。</p>
 */
@Getter
public class WorkflowDefinitionChangedEvent extends org.springframework.context.ApplicationEvent {

    public enum ChangeType { CREATED, UPDATED, DELETED, TOGGLED }

    private final Long tenantId;
    private final String graphId;
    private final ChangeType changeType;

    public WorkflowDefinitionChangedEvent(Object source, Long tenantId, String graphId, ChangeType changeType) {
        super(source);
        this.tenantId = tenantId;
        this.graphId = graphId;
        this.changeType = changeType;
    }
}
```

- [ ] **Step 2: 工作流终态事件（审批完成/拒绝后回写发起人会话；无监听者天然 no-op，`doc-publish-approval` 等无会话来源图行为零变化）**

```java
package com.company.rag.common.event;

import lombok.Getter;

/**
 * 工作流跑到终态（审批通过或拒绝后 resume 完成）事件。
 *
 * <p>workflow 不依赖 rag，经本事件解耦，由 web 侧监听器把结果追加进发起人会话。
 * terminalStatus 取自<b>审批判决</b>而非实例状态——引擎与实例状态不区分通过/拒绝
 * （reject 同样 resume、同样置 COMPLETED）。origin* 两字段来自启动时落库的发起人身份，
 * 审批人请求的 TenantContext 里没有发起人信息。</p>
 */
@Getter
public class WorkflowCompletedEvent extends org.springframework.context.ApplicationEvent {

    public enum TerminalStatus { COMPLETED, REJECTED }

    private final Long instanceId;
    private final String graphId;
    /** 定义名，定义可能已被删除，允许 null（监听器回落 graphId） */
    private final String graphName;
    private final Long tenantId;
    /** 发起人会话；非 Agent 发起（如 doc-publish-approval）为 null，监听器直接跳过 */
    private final String originSessionId;
    private final Long originUserId;
    private final TerminalStatus terminalStatus;
    /** COMPLETED 时为 __final_output__；REJECTED 时为 null */
    private final String outputText;
    /** REJECTED 时的审批理由 */
    private final String decisionReason;
    private final long latencyMs;

    public WorkflowCompletedEvent(Object source, Long instanceId, String graphId, String graphName,
                                  Long tenantId, String originSessionId, Long originUserId,
                                  TerminalStatus terminalStatus, String outputText,
                                  String decisionReason, long latencyMs) {
        super(source);
        this.instanceId = instanceId;
        this.graphId = graphId;
        this.graphName = graphName;
        this.tenantId = tenantId;
        this.originSessionId = originSessionId;
        this.originUserId = originUserId;
        this.terminalStatus = terminalStatus;
        this.outputText = outputText;
        this.decisionReason = decisionReason;
        this.latencyMs = latencyMs;
    }
}
```

- [ ] **Step 3: 编译验证**

```bash
cd /d/tmp/CompanyRag && mvn -q -o -pl company-rag-common compile
```
Expected: BUILD SUCCESS。

- [ ] **Step 4: 提交**

```bash
cd /d/tmp/CompanyRag && git add company-rag-common/src/main/java/com/company/rag/common/event/ && git commit -m "feat(common): 新增 WorkflowDefinitionChangedEvent / WorkflowCompletedEvent 跨模块解耦事件"
```

---

## Task 2: DDL 三处同步 + common 测试挂载 + `WorkflowDdlTest` 守卫（S1）

> 三处同步点：`WorkflowDdl.TEMPLATE` / `sql/init.sql` / 新建 `sql/migrations/V7__workflow_definition.sql`。Flyway 已 exclude、production 非属主启动 runner 降级 warn，**生产必须 DBA superuser 执行 V7**。一致性守卫读 `classpath:init.sql` 与 `classpath:migrations/V7__workflow_definition.sql`（挂载根是 `./sql`，classpath 前缀**没有** `sql/`）。

**Files:**
- Modify: `company-rag-common/src/main/java/com/company/rag/common/constant/WorkflowDdl.java`
- Modify: `company-rag-common/pom.xml`
- Modify: `company-rag-common/src/test/java/com/company/rag/common/constant/WorkflowDdlTest.java`
- Modify: `sql/init.sql`（`:159-208` workflow 段之后追加）
- Create: `sql/migrations/V7__workflow_definition.sql`
- Modify: `deploy-log.md`

- [ ] **Step 1: 先扩守卫测试（红灯）**

在 `WorkflowDdlTest` 追加（并把 `build_isIdempotentReplaySafe` 的 `assertEquals(4, ...)` 改为 `assertEquals(5, ...)`，`build_containsCheckpointTablesMatchingFrameworkSaverSchema` 的 `assertEquals(2, ...ENABLE ROW LEVEL SECURITY...)` 改为 `3`）：

```java
    /** 从 TEMPLATE 渲染结果提取「列名 + 类型 token」清单（以 TEMPLATE 为基准做包含式比对） */
    private static final java.util.List<String> DEFINITION_COLUMNS = java.util.List.of(
            "graph_id VARCHAR(128) NOT NULL",
            "name VARCHAR(255) NOT NULL",
            "description VARCHAR(1000)",
            "input_schema TEXT",
            "spec_json TEXT NOT NULL",
            "status VARCHAR(32) NOT NULL");
    private static final java.util.List<String> INSTANCE_ORIGIN_COLUMNS = java.util.List.of(
            "origin_session_id VARCHAR(128)",
            "origin_user_id BIGINT");

    private static String readClasspath(String path) throws Exception {
        try (var in = new org.springframework.core.io.ClassPathResource(path).getInputStream()) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    @Test
    void build_containsWorkflowDefinitionTableWithRlsAndOriginColumns() {
        String ddl = WorkflowDdl.build("tenant_a");
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS tenant_a.workflow_definition"));
        for (String col : DEFINITION_COLUMNS) {
            assertTrue(ddl.contains(col), "workflow_definition 缺列定义：" + col);
        }
        assertTrue(ddl.contains("CREATE UNIQUE INDEX IF NOT EXISTS idx_tenant_a_wf_def_graph_id ON tenant_a.workflow_definition (graph_id)"));
        assertTrue(ddl.contains("ALTER TABLE tenant_a.workflow_definition ENABLE ROW LEVEL SECURITY"));
        assertTrue(ddl.contains("ALTER TABLE tenant_a.workflow_definition FORCE ROW LEVEL SECURITY"));
        assertTrue(ddl.contains("CREATE POLICY tenant_isolation_wf_definition ON tenant_a.workflow_definition"));
        assertTrue(ddl.contains("GRANT SELECT, INSERT, UPDATE, DELETE ON tenant_a.workflow_definition TO company_rag_app"));
        assertTrue(ddl.contains("GRANT USAGE, SELECT ON SEQUENCE tenant_a.workflow_definition_id_seq TO company_rag_app"));
        // 存量租户补列：workflow_instance 建表语句对存量租户是 no-op，两列必须 ADD COLUMN IF NOT EXISTS 单独补
        assertTrue(ddl.contains("ALTER TABLE tenant_a.workflow_instance ADD COLUMN IF NOT EXISTS origin_session_id VARCHAR(128)"));
        assertTrue(ddl.contains("ALTER TABLE tenant_a.workflow_instance ADD COLUMN IF NOT EXISTS origin_user_id BIGINT"));
    }

    @Test
    void initSqlAndV7MigrationContainEveryTemplateColumn() throws Exception {
        // S1 机器守卫：TEMPLATE 有、init.sql 或 V7 缺 = 实现期最常见的漏抄方向（读不到文件即失败）
        String initSql = readClasspath("init.sql");
        String v7 = readClasspath("migrations/V7__workflow_definition.sql");
        for (String col : DEFINITION_COLUMNS) {
            assertTrue(initSql.contains(col), "TEMPLATE 有、sql/init.sql 缺 workflow_definition 列：" + col);
            assertTrue(v7.contains(col), "TEMPLATE 有、sql/migrations/V7__workflow_definition.sql 缺列：" + col);
        }
        for (String col : INSTANCE_ORIGIN_COLUMNS) {
            assertTrue(initSql.contains("ADD COLUMN IF NOT EXISTS " + col), "init.sql 缺 workflow_instance 补列：" + col);
            assertTrue(v7.contains("ADD COLUMN IF NOT EXISTS " + col), "V7 缺 workflow_instance 补列：" + col);
        }
        // 无残留占位符守卫：V7 是「未渲染模板原文」，合法含 %1$I / %1$s（format 位置参数），
        // 不能用 WorkflowDdlTest.PLACEHOLDER（%(?:\d+\$)?s 会连 %1$s 一起命中，恒红）。
        // 只想拦「漏写位置参数的裸 %s」——而 "%1$s".contains("%s")==false，故字面量子串判定即可。
        assertFalse(v7.contains("%s"), "V7 存在未带位置参数的裸 %s 占位符");
    }
```

- [ ] **Step 2: 挂载 `./sql` 为 common testResource（必须保留默认组，否则覆盖默认行为）**

`company-rag-common/pom.xml` 的 `<build>` 内加：

```xml
        <!-- DDL 三处一致性守卫（WorkflowDdlTest）需读取仓库根 ./sql 下的部署 SQL 文本；
             该目录不在默认测试 classpath，显式挂载并与 CWD 解耦（classpath: 读取）。
             必须保留默认 src/test/resources 一组，否则覆盖默认行为。 -->
        <testResources>
            <testResource><directory>${project.basedir}/src/test/resources</directory></testResource>
            <testResource>
                <directory>${project.basedir}/../sql</directory>
                <includes><include>init.sql</include><include>migrations/**</include></includes>
            </testResource>
        </testResources>
```

- [ ] **Step 3: 跑守卫确认红灯**

```bash
cd /d/tmp/CompanyRag && mvn -o -am -pl company-rag-common test -Dtest=WorkflowDdlTest -Dsurefire.failIfNoSpecifiedTests=false
```
Expected: FAIL（新断言缺表/缺列、计数 4≠5）。

- [ ] **Step 4: `WorkflowDdl.TEMPLATE` 追加（放在 `workflow_approval_task` 段之后、RLS 集中段之前后各自归位；占位符全部 `%1$s`）**

```sql
            CREATE TABLE IF NOT EXISTS %1$s.workflow_definition (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                graph_id VARCHAR(128) NOT NULL,
                name VARCHAR(255) NOT NULL,
                description VARCHAR(1000),
                input_schema TEXT,
                spec_json TEXT NOT NULL,
                status VARCHAR(32) NOT NULL,
                created_at TIMESTAMP DEFAULT now(),
                updated_at TIMESTAMP DEFAULT now()
            );
            CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_wf_def_graph_id ON %1$s.workflow_definition (graph_id);

            -- 发起人回传定位列（Agent 发起时落库；非 Agent 发起为 NULL）
            ALTER TABLE %1$s.workflow_instance ADD COLUMN IF NOT EXISTS origin_session_id VARCHAR(128);
            ALTER TABLE %1$s.workflow_instance ADD COLUMN IF NOT EXISTS origin_user_id BIGINT;
```

RLS 段追加（与既有两表同构）：

```sql
            ALTER TABLE %1$s.workflow_definition ENABLE ROW LEVEL SECURITY;
            ALTER TABLE %1$s.workflow_definition FORCE ROW LEVEL SECURITY;
            DROP POLICY IF EXISTS tenant_isolation_wf_definition ON %1$s.workflow_definition;
            CREATE POLICY tenant_isolation_wf_definition ON %1$s.workflow_definition
                FOR ALL TO company_rag_app
                USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id());
            GRANT SELECT, INSERT, UPDATE, DELETE ON %1$s.workflow_definition TO company_rag_app;
            GRANT USAGE, SELECT ON SEQUENCE %1$s.workflow_definition_id_seq TO company_rag_app;
```

同时更新类 Javadoc：「三张表」（`workflow_instance` / `workflow_approval_task` / `workflow_definition`）。

- [ ] **Step 5: `sql/init.sql` 追加裸名版（无 schema 前缀，与既有 `workflow_instance` 段同款风格）**

```sql
-- Agent 可选工作流：租户自建流程定义（结构单一来源：WorkflowDdl.TEMPLATE，逐字段一致）
CREATE TABLE IF NOT EXISTS workflow_definition (
    id BIGSERIAL PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    graph_id VARCHAR(128) NOT NULL,
    name VARCHAR(255) NOT NULL,
    description VARCHAR(1000),
    input_schema TEXT,
    spec_json TEXT NOT NULL,
    status VARCHAR(32) NOT NULL,
    created_at TIMESTAMP DEFAULT now(),
    updated_at TIMESTAMP DEFAULT now()
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_wf_def_graph_id ON workflow_definition (graph_id);
ALTER TABLE workflow_instance ADD COLUMN IF NOT EXISTS origin_session_id VARCHAR(128);
ALTER TABLE workflow_instance ADD COLUMN IF NOT EXISTS origin_user_id BIGINT;
ALTER TABLE workflow_definition ENABLE ROW LEVEL SECURITY;
ALTER TABLE workflow_definition FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS tenant_isolation_wf_definition ON workflow_definition;
CREATE POLICY tenant_isolation_wf_definition ON workflow_definition
    FOR ALL TO company_rag_app
    USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id());
GRANT SELECT, INSERT, UPDATE, DELETE ON workflow_definition TO company_rag_app;
GRANT USAGE, SELECT ON SEQUENCE workflow_definition_id_seq TO company_rag_app;
```

- [ ] **Step 6: 新建 `sql/migrations/V7__workflow_definition.sql`（仿 V6 头注释 + DO LOOP 逐租户）**

```sql
-- ================================================
-- Agent 可选工作流（定义表 + 发起人回传列）- 数据库迁移 V7
-- 目的：
--   1. 为每个租户 schema 创建 workflow_definition 表（含唯一索引 + RLS + policy + GRANT）
--   2. 为 workflow_instance 增加 origin_session_id / origin_user_id 两列（审批完成后回写发起人会话）
-- 日期：2026-10-27
--
-- ⚠ 本脚本【不会自动执行】：Flyway 已在 bootstrap 中被 exclude。
--   自动生效路径是应用启动 runner SchemaMigrationConfig.migrateWorkflowTables（渲染 WorkflowDdl）。
--   但 production 以非属主 company_rag_app 启动时，DDL 会因 must be owner 被降级为 warn，
--   结构不会落地 —— 因此【生产环境必须由 DBA 以 superuser 手动执行本文件】，
--   否则工作流定义接口会报 relation does not exist（该依赖已写入 deploy-log.md 部署清单）。
--
-- 结构单一来源：company-rag-common 模块 constant.WorkflowDdl（本文件与它逐字段一致，
--   由 WorkflowDdlTest.initSqlAndV7MigrationContainEveryTemplateColumn 机器守卫）。
-- ADD COLUMN IF NOT EXISTS / CREATE ... IF NOT EXISTS 保证重复执行幂等。
-- ================================================

DO $$
DECLARE
    schema_record RECORD;
BEGIN
    FOR schema_record IN
        SELECT schema_name
        FROM information_schema.schemata
        WHERE schema_name LIKE 'tenant_%'
    LOOP
        EXECUTE format('
            CREATE TABLE IF NOT EXISTS %1$I.workflow_definition (
                id BIGSERIAL PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                graph_id VARCHAR(128) NOT NULL,
                name VARCHAR(255) NOT NULL,
                description VARCHAR(1000),
                input_schema TEXT,
                spec_json TEXT NOT NULL,
                status VARCHAR(32) NOT NULL,
                created_at TIMESTAMP DEFAULT now(),
                updated_at TIMESTAMP DEFAULT now()
            )', schema_record.schema_name);
        EXECUTE format('CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_wf_def_graph_id ON %1$I.workflow_definition (graph_id)', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_instance ADD COLUMN IF NOT EXISTS origin_session_id VARCHAR(128)', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_instance ADD COLUMN IF NOT EXISTS origin_user_id BIGINT', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_definition ENABLE ROW LEVEL SECURITY', schema_record.schema_name);
        EXECUTE format('ALTER TABLE %1$I.workflow_definition FORCE ROW LEVEL SECURITY', schema_record.schema_name);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation_wf_definition ON %1$I.workflow_definition', schema_record.schema_name);
        EXECUTE format('CREATE POLICY tenant_isolation_wf_definition ON %1$I.workflow_definition FOR ALL TO company_rag_app USING (tenant_id = current_tenant_id()) WITH CHECK (tenant_id = current_tenant_id())', schema_record.schema_name);
        EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON %1$I.workflow_definition TO company_rag_app', schema_record.schema_name);
        EXECUTE format('GRANT USAGE, SELECT ON SEQUENCE %1$I.workflow_definition_id_seq TO company_rag_app', schema_record.schema_name);
    END LOOP;
END $$;
```

> 注意：`format` 内 `%1$I`（标识符）/`%1$s`（索引式，避免残留 `%s`）与 V6 同款；索引名里 schema 段用 `%1$s`（小写拼接），与 `WorkflowDdl.TEMPLATE` 的 `idx_%1$s_wf_def_graph_id` 渲染结果一致。

- [ ] **Step 7: `deploy-log.md` 追加部署前置项（照该文件自身 `:1452-1474` 的 V6 条目格式：superuser 执行原因 / 不执行后果 / 迁移内容 / 结构单一来源 / DML 注意 五段式）**

追加一条：「生产须由 DBA 以 superuser 执行 `sql/migrations/V7__workflow_definition.sql`（workflow_definition 表 + workflow_instance 两列）；执行前先对照 `WorkflowDdl.build('tenant_x')` 输出做字段预检（IT 走 runner 路径，不覆盖本手动通道）」。

- [ ] **Step 8: 守卫转绿**

```bash
cd /d/tmp/CompanyRag && mvn -o -am -pl company-rag-common test -Dtest=WorkflowDdlTest -Dsurefire.failIfNoSpecifiedTests=false
```
Expected: BUILD SUCCESS（含计数 5/3、三处同步断言、无残留占位符）。

- [ ] **Step 9: 提交**

```bash
cd /d/tmp/CompanyRag && git add company-rag-common sql/ deploy-log.md && git commit -m "feat(common): workflow_definition 表 + workflow_instance origin 两列，DDL 三处同步并加机器守卫（S1）"
```

---

## Task 3: DSL 模型 + `VariableResolver`（双入口，决定条件语义）

**Files:**
- Modify: `company-rag-workflow/src/main/java/com/company/rag/workflow/engine/WorkflowKeys.java`
- Create: `company-rag-workflow/src/main/java/com/company/rag/workflow/dsl/GraphSpec.java`、`NodeSpec.java`、`EdgeSpec.java`
- Create: `company-rag-workflow/src/main/java/com/company/rag/workflow/dsl/VariableResolver.java`
- Test: `company-rag-workflow/src/test/java/com/company/rag/workflow/dsl/VariableResolverTest.java`

- [ ] **Step 1: `WorkflowKeys` 追加常量**

```java
    /** 最终输出键：EndNodeHandler 把 config.outputVariable 指向的值写到这里，WorkflowTool 只认这个键 */
    public static final String FINAL_OUTPUT = "__final_output__";
    /** 工具入参整体挂载键（不摊平，DSL 引用写 input.xxx，见设计 §3.2.1） */
    public static final String INPUT = "input";
    /** 条件路由键前缀：_route_<nodeId>，值是分支 handle（case_0/else），不是目标节点 id */
    public static final String ROUTE_PREFIX = "_route_";
    /** 节点输出键后缀：<nodeId>_output */
    public static final String OUTPUT_SUFFIX = "_output";
    /** 审批意见键前缀：review_<nodeId> */
    public static final String REVIEW_PREFIX = "review_";
```

- [ ] **Step 2: DSL 模型（record，Jackson 反序列化目标；config 用 `Map<String,Object>` 由各 handler 自解析）**

```java
package com.company.rag.workflow.dsl;

import java.util.List;

/** JSON DSL 根模型（workflow_definition.spec_json 的映射，Jackson 用无参构造需 @JsonCreator 或字段 final + jackson-databind record 支持） */
public record GraphSpec(List<NodeSpec> nodes, List<EdgeSpec> edges) {
}
```

```java
package com.company.rag.workflow.dsl;

import java.util.Map;

/** 节点声明：id 在图内唯一；config 语义由各 NodeSpecHandler 自解释 */
public record NodeSpec(String id, String type, String name, Map<String, Object> config) {
}
```

```java
package com.company.rag.workflow.dsl;

/** 边声明：sourceHandle 是分支标签（case_0/else），不是节点 id（设计 §3.3.2） */
public record EdgeSpec(String id, String source, String target, String sourceHandle) {
}
```

- [ ] **Step 3: 写 `VariableResolverTest`（红灯）。决定性断言：`resolveValue` 不被 `toString` 化**

```java
package com.company.rag.workflow.dsl;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 变量解析双入口语义锁定：
 * resolveValue 必须返回原始类型（List 传入后仍是 List，.size() 得集合长度而非字符串长度），
 * 否则 §3.3.3 的 {{kb_1_output}}.size() > 0 条件示例会静默失真。
 */
class VariableResolverTest {

    private final VariableResolver resolver = new VariableResolver();
    private final Map<String, Object> state = Map.of(
            "input", Map.of("topic", "报销制度", "receivers", List.of("a@x.com", "b@x.com")),
            "kb_1_output", List.of("chunk1", "chunk2"),
            "llm_1_output", "正文");

    @Test
    void resolveValueKeepsOriginalType() {
        Object v = resolver.resolveValue(state, "kb_1_output");
        assertThat(v).isInstanceOf(List.class);
        assertThat((List<?>) v).hasSize(2);
        assertThat(resolver.resolveValue(state, "input.receivers")).isInstanceOf(List.class);
        assertThat(resolver.resolveValue(state, "input.topic")).isEqualTo("报销制度");
    }

    @Test
    void resolveValueMissingPathReturnsNull() {
        assertThat(resolver.resolveValue(state, "missing")).isNull();
        assertThat(resolver.resolveValue(state, "input.nope")).isNull();
        // 嵌套路径越界：对 String 再取子路径 → null，不抛
        assertThat(resolver.resolveValue(state, "llm_1_output.deeper")).isNull();
    }

    @Test
    void resolveTextRendersPlaceholdersAndKeepsLiterals() {
        String out = resolver.resolveText(state, "主题{{input.topic}}，收件人{{input.receivers}}，缺失[{{nope}}]");
        assertThat(out).contains("主题报销制度");
        assertThat(out).contains("收件人[a@x.com, b@x.com]");
        assertThat(out).contains("缺失[]");   // 缺失变量渲染为空串，不渲染 {{nope}} 原文
    }

    @Test
    void scanPlaceholdersReturnsPathsInOrder() {
        assertThat(resolver.scanPlaceholders("{{a.b}} 与 {{ c }} 与 {{a.b}}"))
                .containsExactly("a.b", "c", "a.b");
    }

    @Test
    void resolveValueSupportsListIndex() {
        assertThat(resolver.resolveValue(state, "kb_1_output.0")).isEqualTo("chunk1");
    }
}
```

- [ ] **Step 4: 跑测试确认失败（类不存在编译错即红灯）**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-workflow test -Dtest=VariableResolverTest -Dsurefire.failIfNoSpecifiedTests=false
```

- [ ] **Step 5: 实现 `VariableResolver`**

```java
package com.company.rag.workflow.dsl;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {{path}} 变量解析。两个入口语义不同，缺一不可（设计 §3.3.3）：
 * <ul>
 *   <li>{@link #resolveText} —— llm/template 用，渲染为字符串，缺失变量渲染为空串；</li>
 *   <li>{@link #resolveValue} —— condition 用，返回<b>原始类型对象</b>（List/Map/Number/Boolean），
 *       绝不做 toString，否则 {{list}}.size() 变成字符串长度。</li>
 * </ul>
 * 路径形态：{@code input.topic}、{@code kb_1_output}、{@code kb_1_output.0}（List 下标）、
 * {@code review_gate_1}；解析不到即 null，不抛。
 */
@Component
public class VariableResolver {

    /** 占位符：{{ 允许两侧空白，路径允许单词字符/点/中划线/下标数字 }} */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([\\w.\\-]+)\\s*}}");

    public List<String> scanPlaceholders(String text) {
        List<String> paths = new ArrayList<>();
        if (text == null) {
            return paths;
        }
        Matcher m = PLACEHOLDER.matcher(text);
        while (m.find()) {
            paths.add(m.group(1));
        }
        return paths;
    }

    public String resolveText(Map<String, Object> state, String text) {
        if (text == null) {
            return null;
        }
        Matcher m = PLACEHOLDER.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            Object v = resolveValue(state, m.group(1));
            m.appendReplacement(sb, Matcher.quoteReplacement(v == null ? "" : String.valueOf(v)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 按点分路径从 state 取值：第一段是 state 键，后续段对 Map 取键、对 List 取数字下标。 */
    public Object resolveValue(Map<String, Object> state, String path) {
        if (state == null || path == null || path.isBlank()) {
            return null;
        }
        String[] segs = path.split("\\.");
        Object cur = state.get(segs[0]);
        for (int i = 1; i < segs.length && cur != null; i++) {
            if (cur instanceof Map<?, ?> map) {
                cur = map.get(segs[i]);
            } else if (cur instanceof List<?> list) {
                try {
                    int idx = Integer.parseInt(segs[i]);
                    cur = idx >= 0 && idx < list.size() ? list.get(idx) : null;
                } catch (NumberFormatException e) {
                    return null;
                }
            } else {
                return null;
            }
        }
        return cur;
    }
}
```

- [ ] **Step 6: 转绿 + 提交**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-workflow test -Dtest=VariableResolverTest -Dsurefire.failIfNoSpecifiedTests=false
git add company-rag-workflow && git commit -m "feat(workflow): DSL 模型与 VariableResolver（resolveText/resolveValue 双入口）"
```

---

## Task 4: `GraphSpecValidator`（保存期静态校验，失败拒绝落库）

**Files:**
- Create: `company-rag-workflow/src/main/java/com/company/rag/workflow/dsl/GraphSpecValidator.java`
- Test: `company-rag-workflow/src/test/java/com/company/rag/workflow/dsl/GraphSpecValidatorTest.java`

- [ ] **Step 1: 写失败测试（覆盖 spec §7.1 全清单）**

```java
package com.company.rag.workflow.dsl;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 校验器是 handle→target 路由语义下「分支不会静默丢失」的唯一保证（设计 §3.3.5），
 * 每个拒绝项都必须独立可测，错误信息必须带节点 id。
 */
class GraphSpecValidatorTest {

    private final GraphSpecValidator validator = new GraphSpecValidator(Set.of(
            "start", "end", "interrupt", "llm", "condition", "http", "template", "setvar",
            "knowledge", "tool", "agent"));

    private static NodeSpec n(String id, String type, Map<String, Object> config) {
        return new NodeSpec(id, type, id, config == null ? Map.of() : config);
    }
    private static EdgeSpec e(String source, String target, String handle) {
        return new EdgeSpec(source + "->" + target, source, target, handle);
    }

    private List<String> errors(List<NodeSpec> nodes, List<EdgeSpec> edges) {
        return validator.validate(new GraphSpec(nodes, edges));
    }

    @Test
    void validSerialGraphPasses() {
        assertThat(errors(List.of(
                n("start_1", "start", null), n("llm_1", "llm", null), n("end_1", "end", Map.of("outputVariable", "llm_1_output"))),
                List.of(e("start_1", "llm_1", null), e("llm_1", "end_1", null)))).isEmpty();
    }

    @Test
    void missingStartRejected() {
        assertThat(errors(List.of(n("end_1", "end", Map.of("outputVariable", "x"))), List.of())).isNotEmpty();
    }

    @Test
    void multipleStartRejected() {
        assertThat(errors(List.of(n("s1", "start", null), n("s2", "start", null),
                n("end_1", "end", Map.of("outputVariable", "x"))),
                List.of(e("s1", "end_1", null), e("s2", "end_1", null)))).isNotEmpty();
    }

    @Test
    void noEndRejected() {
        assertThat(errors(List.of(n("s1", "start", null), n("a", "llm", null)),
                List.of(e("s1", "a", null), e("a", "s1", null)))).isNotEmpty();
    }

    @Test
    void danglingEdgeAndOrphanNodeRejected() {
        assertThat(errors(List.of(n("s1", "start", null), n("end_1", "end", Map.of("outputVariable", "x")),
                n("orphan", "llm", null)),
                List.of(e("s1", "ghost", null), e("s1", "end_1", null))).hasSizeGreaterThanOrEqualTo(2);
    }

    @Test
    void unknownTypeRejected() {
        assertThat(errors(List.of(n("s1", "start", null), n("x", "quantum", null),
                n("end_1", "end", Map.of("outputVariable", "x_output"))),
                List.of(e("s1", "x", null), e("x", "end_1", null)))
                .anySatisfy(msg -> assertThat(msg).contains("x").contains("quantum"));
    }

    @Test
    void interruptWithoutApproverRoleRejected() {
        assertThat(errors(List.of(n("s1", "start", null), n("g", "interrupt", Map.of("note", "n")),
                n("end_1", "end", Map.of("outputVariable", "g_output"))),
                List.of(e("s1", "g", null), e("g", "end_1", null)))
                .anySatisfy(msg -> assertThat(msg).contains("g").contains("approverRole"));
    }

    @Test
    void forwardVariableReferenceRejected() {
        // llm_1 引用了下游 kb_1 的输出 → 前向引用拒绝
        assertThat(errors(List.of(n("s1", "start", null),
                n("llm_1", "llm", Map.of("userPrompt", "看{{kb_1_output}}")),
                n("kb_1", "knowledge", Map.of("query", "q")),
                n("end_1", "end", Map.of("outputVariable", "kb_1_output"))),
                List.of(e("s1", "llm_1", null), e("llm_1", "kb_1", null), e("kb_1", "end_1", null)))
                .anySatisfy(msg -> assertThat(msg).contains("llm_1").contains("kb_1_output"));
    }

    @Test
    void endOutputVariableMustBeUpstream() {
        // outputVariable 指向下游节点输出 → 拒绝（否则 __final_output__ 静默为空）
        assertThat(errors(List.of(n("s1", "start", null),
                n("a", "llm", null), n("b", "llm", null),
                n("end_1", "end", Map.of("outputVariable", "b_output"))),
                List.of(e("s1", "a", null), e("a", "end_1", null), e("end_1", "b", null)))
                .isNotEmpty();
        // 指向上游 setvar 声明的变量名 → 通过
        assertThat(errors(List.of(n("s1", "start", null),
                n("sv", "setvar", Map.of("variables", Map.of("greeting", "hi"))),
                n("end_1", "end", Map.of("outputVariable", "greeting"))),
                List.of(e("s1", "sv", null), e("sv", "end_1", null))).isEmpty();
    }

    @Test
    void unconditionalFanOutRejected() {
        assertThat(errors(List.of(n("s1", "start", null), n("a", "llm", null), n("b", "llm", null),
                n("end_1", "end", Map.of("outputVariable", "a_output"))),
                List.of(e("s1", "a", null), e("s1", "b", null), e("a", "end_1", null), e("b", "end_1", null)))
                .anySatisfy(msg -> assertThat(msg).contains("s1"));
    }

    @Test
    void mixedHandleEdgesRejected() {
        assertThat(errors(List.of(n("s1", "start", null), n("c", "condition", Map.of("conditions", List.of(Map.of("expression", "true"))))),
                List.of(e("s1", "c", null), e("c", "s1", "case_0"), e("c", "s1", null)))
                .anySatisfy(msg -> assertThat(msg).contains("c"));
    }

    @Test
    void nonConditionNodeWithMultipleOutEdgesRejected() {
        assertThat(errors(List.of(n("s1", "start", null), n("l", "llm", null),
                n("end_1", "end", Map.of("outputVariable", "l_output"))),
                List.of(e("s1", "l", null), e("l", "end_1", "case_0"), e("l", "end_1", "else")))
                .anySatisfy(msg -> assertThat(msg).contains("l"));
    }

    @Test
    void conditionHandleSetMustBeExactlyCasesPlusElse() {
        List<NodeSpec> nodes = List.of(n("s1", "start", null),
                n("c", "condition", Map.of("conditions", List.of(Map.of("expression", "{{x}}"), Map.of("expression", "{{y}}")))),
                n("a", "llm", null), n("b", "llm", null), n("d", "llm", null),
                n("end_1", "end", Map.of("outputVariable", "a_output")));
        // 少 else
        assertThat(errors(nodes, List.of(e("s1", "c", null), e("c", "a", "case_0"), e("c", "b", "case_1"),
                e("a", "end_1", null), e("b", "end_1", null), e("d", "end_1", null)))).isNotEmpty();
        // 重复 handle
        assertThat(errors(nodes, List.of(e("s1", "c", null), e("c", "a", "case_0"), e("c", "b", "case_0"),
                e("c", "d", "else"), e("a", "end_1", null), e("b", "end_1", null), e("d", "end_1", null)))).isNotEmpty();
        // 正确形态（2 case + else）
        assertThat(errors(nodes, List.of(e("s1", "c", null), e("c", "a", "case_0"), e("c", "b", "case_1"),
                e("c", "d", "else"), e("a", "end_1", null), e("b", "end_1", null), e("d", "end_1", null))))
                .filteredOn(msg -> msg.contains("c")).isEmpty();
    }
}
```

- [ ] **Step 2: 确认红灯**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-workflow test -Dtest=GraphSpecValidatorTest -Dsurefire.failIfNoSpecifiedTests=false
```

- [ ] **Step 3: 实现 `GraphSpecValidator`（@Component，生产构造注入 `List<NodeSpecHandler>` 取 type 集合）**

核心逻辑（完整实现要点，按此写出，不留 TODO）：

```java
package com.company.rag.workflow.dsl;

import org.springframework.stereotype.Component;

import java.util.*;

/**
 * DSL 保存期静态校验（设计 §3.4）：失败即拒绝落库，错误信息必须带节点 id。
 * 执行期只做 handler 缺失兜底，不重复图遍历。
 */
@Component
public class GraphSpecValidator {

    private final Set<String> knownTypes;

    public GraphSpecValidator(List<NodeSpecHandler> handlers) {
        this(handlers.stream().map(NodeSpecHandler::type).collect(java.util.stream.Collectors.toSet()));
    }

    GraphSpecValidator(Set<String> knownTypes) {
        this.knownTypes = knownTypes;
    }

    /** @return 错误列表；空 = 合法 */
    public List<String> validate(GraphSpec spec) {
        List<String> errors = new ArrayList<>();
        // 1. 节点基础：id 唯一、type 已注册、恰好一个 start、至少一个 end
        // 2. 边两端存在；除 start 外每个节点必须有入边；除 end 外每个节点必须出边（end 出边由编译器补 END）
        // 3. interrupt 节点 config.approverRole 非空
        // 4. 出边整组判定（设计 §3.3.1，以源节点为单位）：
        //    出边>1 且全无 handle → 拒「无条件扇出」；部分有 handle → 拒「混合 handle」；
        //    出边>1 且全有 handle → 源节点 type 必须为 condition，且 handle 集合恰好
        //    {case_0..case_{n-1}, else}（n=config.conditions 长度），不得重复。
        // 5. 变量引用可达性：对每个节点的 config 里所有字符串值扫 {{path}}：
        //    path 首段 ∈ {input}、{<祖先节点id>_output}、{review_<祖先id>}、
        //    {上游 setvar variables 键、上游 template/llm 的 <id>_output}；否则报「前向引用/未知变量」。
        // 6. end 节点 config.outputVariable：必须等于某上游 <nodeId>_output、input 或上游 setvar 声明的变量名。
        return errors;
    }
}
```

实现细则（逐条对应测试）：
- 祖先集合：对目标节点做反向 BFS（沿 edges 的 target→source），不含自身；
- 扫描 config 字符串值时递归进 `Map`/`List`（condition 的 `expression`、llm 的 `userPrompt` 都在其中）；
- `{{review_gate_1}}` 允许，条件是 `gate_1` 为祖先且 type=interrupt；
- `input.xxx` 只校验首段为 `input`；
- 多出边 condition 的 handle 校验用 `Set` 比对 + 逐边查重（重复 handle 单独报「重复 sourceHandle」）。

- [ ] **Step 4: 转绿 + 提交**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-workflow test -Dtest=GraphSpecValidatorTest -Dsurefire.failIfNoSpecifiedTests=false
git add company-rag-workflow && git commit -m "feat(workflow): GraphSpecValidator 保存期静态校验（扇出/混合handle/前向引用/end输出变量全量拒绝项）"
```

---

## Task 5: `WorkflowGraphRegistry` 扩展——条件边、租户级 def、失效（向后兼容）

**Files:**
- Modify: `company-rag-workflow/src/main/java/com/company/rag/workflow/engine/WorkflowGraphRegistry.java`
- Test: `company-rag-workflow/src/test/java/com/company/rag/workflow/engine/WorkflowGraphRegistryConditionalTest.java`

- [ ] **Step 1: 写失败测试**

```java
package com.company.rag.workflow.engine;

import com.company.rag.common.event.WorkflowDefinitionChangedEvent;
import com.company.rag.tenant.context.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 条件边扩展必须向后兼容：既有 Java 图（不实现 conditionalEdges()）零改动。
 * invalidate 必须按 graphId 清掉所有租户键（缓存键含 tenantId，跨租户多清一次只多一次重编译）。
 */
class WorkflowGraphRegistryConditionalTest {

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void graphDefConditionalEdgesDefaultsEmpty() {
        WorkflowGraphRegistry.GraphDef def = new WorkflowGraphRegistry.GraphDef() {
            public String graphId() { return "g1"; }
            public List<NodeAction> nodes() { return List.of(); }
            public List<WorkflowGraphRegistry.Edge> edges() { return List.of(); }
            public List<String> interruptBeforeNodes() { return List.of(); }
        };
        assertThat(def.conditionalEdges()).isEmpty();
    }

    @Test
    void hasDefOnlyCoversJavaRegisteredDefs() {
        WorkflowGraphRegistry registry = new WorkflowGraphRegistry(null);
        assertThat(registry.hasDef("nope")).isFalse();
        registry.register(defOf("builtin"));
        assertThat(registry.hasDef("builtin")).isTrue();
    }

    @Test
    void invalidateRemovesAllTenantKeysButKeepsBuiltinDef() {
        WorkflowGraphRegistry registry = new WorkflowGraphRegistry(null);
        registry.register(defOf("wf-x"));
        // 直接触达失效路径（缓存未命中时 invalidate 也必须无异常完成，且 def 仍在——内置图不许被清）
        registry.onDefinitionChanged(new WorkflowDefinitionChangedEvent(
                this, 1L, "wf-x", WorkflowDefinitionChangedEvent.ChangeType.UPDATED));
        assertThat(registry.hasDef("wf-x")).isTrue();
    }

    private static WorkflowGraphRegistry.GraphDef defOf(String id) {
        return new WorkflowGraphRegistry.GraphDef() {
            public String graphId() { return id; }
            public List<NodeAction> nodes() { return List.of(); }
            public List<WorkflowGraphRegistry.Edge> edges() { return List.of(); }
            public List<String> interruptBeforeNodes() { return List.of(); }
        };
    }
}
```

- [ ] **Step 2: 确认红灯后改造 registry（要点逐条）**

```java
// GraphDef 接口内新增（default，既有实现零改动）：
        /** 条件边：运行时按 routeKey 的 state 值在 routes（handle→目标节点 id）中选路。默认空。 */
        default List<ConditionalEdge> conditionalEdges() {
            return List.of();
        }

// 新增 public 静态类：
    /** 条件边：routes 是 handle→目标节点 id（不是 identity，设计 §3.3.2）；end 目标已由编译器换成 StateGraph.END */
    public static class ConditionalEdge {
        public final String from;
        /** state 键，约定 _route_<nodeId>，其值是分支 handle */
        public final String routeKey;
        public final Map<String, String> routes;
        /** routes 为空或路由值不在 routes 里时使用（源节点首条出边 target，运行期防御） */
        public final String fallbackTarget;

        public ConditionalEdge(String from, String routeKey, Map<String, String> routes, String fallbackTarget) {
            this.from = from;
            this.routeKey = routeKey;
            this.routes = routes;
            this.fallbackTarget = fallbackTarget;
        }
    }
```

其余改动（同一文件内）：

```java
    /** 租户级（DSL）图定义：defs 是全局命名空间，租户定义绝不能放进去（同 graphId 不同租户内容不同） */
    private final Map<String, GraphDef> tenantDefs = new ConcurrentHashMap<>();

    /** DSL 定义的按租户兜底加载器（workflow 内部实现，setter 注入防与 @Bean 的构造环；可缺省） */
    private GraphDefSource defSource;

    /** graphId 是否存在 Java 代码注册的内置图（撞内置名检查用，不含 DSL 定义） */
    public boolean hasDef(String graphId) {
        return defs.containsKey(graphId);
    }

    public void setDefSource(GraphDefSource defSource) {
        this.defSource = defSource;
    }

    /** 定义变更后清该 graphId 下所有租户的编译缓存与租户级 def（内置 defs 不动）。低频操作，全租户清一次可接受。 */
    public void invalidate(String graphId) {
        String prefix = graphId + "::";
        cache.keySet().removeIf(k -> k.startsWith(prefix));
        saverCache.keySet().removeIf(k -> k.startsWith(prefix));
        tenantDefs.keySet().removeIf(k -> k.startsWith(prefix));
    }

    @org.springframework.context.event.EventListener
    public void onDefinitionChanged(com.company.rag.common.event.WorkflowDefinitionChangedEvent event) {
        invalidate(event.getGraphId());
    }

    /** SPI：按当前线程租户从 DB 加载 DSL 图定义（DynamicGraphDefSource 实现） */
    public interface GraphDefSource {
        java.util.Optional<GraphDef> load(String graphId);
    }
```

`approverRoleOf` 改为先查 `defs`，再按当前租户查 `tenantDefs`：

```java
    public String approverRoleOf(String graphId, String nodeId) {
        GraphDef def = defs.get(graphId);
        if (def == null) {
            Long tenantId = TenantContext.getTenantId();
            if (tenantId != null) {
                def = tenantDefs.get(cacheKey(graphId, tenantId));
            }
        }
        if (def == null) {
            return "manager";
        }
        return def.nodeRoles().getOrDefault(nodeId, "manager");
    }
```

`compile(graphId, key)` 内取 def 处改为三级（内置 → 租户缓存 → defSource，失败不落缓存由 `computeIfAbsent` 天然保证）：

```java
        GraphDef def = defs.get(graphId);
        if (def == null) {
            def = tenantDefs.get(key);
        }
        if (def == null && defSource != null) {
            def = defSource.load(graphId).orElse(null);
            if (def != null) {
                tenantDefs.put(key, def);
            }
        }
        if (def == null) {
            throw new IllegalStateException("unknown graphId (no java def, no db def for current tenant): " + graphId);
        }
```

`compile` 在既有 `for (Edge e : def.edges())` 之后追加条件边编译（`OverAllState` 只有 `value(String):Optional` 重载支持 `.map`）：

```java
            for (ConditionalEdge ce : def.conditionalEdges()) {
                sg.addConditionalEdges(ce.from,
                        com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async(s ->
                                s.value(ce.routeKey)
                                        .map(String::valueOf)
                                        // 未知 handle 回落 fallback，防 mapping 缺键抛框架异常（运行期防御）
                                        .filter(v -> ce.routes.containsKey(v))
                                        .orElse(ce.fallbackTarget)),
                        ce.routes);
            }
```

- [ ] **Step 3: 转绿 + workflow 模块既有测试回归（`WorkflowGraphRegistryTest` 等零改动必须仍绿）**

```bash
cd /d/tmp/CompanyRag && mvn -o -am -pl company-rag-workflow test
```
Expected: BUILD SUCCESS（含 `WorkflowGraphRegistryTest` 与 `WorkflowInfraIntegrationTest` 之外的全部单测；集成测试默认排除）。

- [ ] **Step 4: 提交**

```bash
cd /d/tmp/CompanyRag && git add company-rag-workflow && git commit -m "feat(workflow): GraphRegistry 支持条件边/租户级def兜底/定义变更失效（default 方法向后兼容）"
```

## Task 6: workflow 内置 handler 八件套（start/end/interrupt/template/setvar/condition/llm/http）

> handler 输出统一 `Map.of(nodeId + "_output", value)`（end 例外写 `__final_output__`）；除 start/end 外全部经 `TenantAwareNodeAction` 包装（包装动作在 Task 8 编译器统一施加，handler 本身只写 `doApply` 逻辑的等价物——handler 返回的 `NodeAction` 直接就是 `TenantAwareNodeAction` 匿名子类的形态，见 HandlerContext）。

**Files:**
- Create: `company-rag-workflow/src/main/java/com/company/rag/workflow/dsl/NodeSpecHandler.java`
- Create: `company-rag-workflow/src/main/java/com/company/rag/workflow/dsl/HandlerContext.java`
- Create: `company-rag-workflow/src/main/java/com/company/rag/workflow/dsl/handler/StartNodeHandler.java`、`EndNodeHandler.java`、`InterruptNodeHandler.java`、`TemplateNodeHandler.java`、`SetVarNodeHandler.java`、`ConditionNodeHandler.java`、`LlmNodeHandler.java`、`HttpNodeHandler.java`
- Create: `company-rag-workflow/src/main/java/com/company/rag/workflow/dsl/WorkflowLlmClient.java`、`WorkflowHttpClient.java`
- Modify: `company-rag-workflow/pom.xml`
- Test: `company-rag-workflow/src/test/java/com/company/rag/workflow/dsl/handler/TemplateNodeHandlerTest.java`、`SetVarNodeHandlerTest.java`、`ConditionNodeHandlerTest.java`、`HttpNodeHandlerTest.java`、`EndNodeHandlerTest.java`

- [ ] **Step 1: SPI 与上下文**

```java
package com.company.rag.workflow.dsl;

import com.company.rag.workflow.engine.NodeAction;

/**
 * 节点类型处理器 SPI：workflow 模块注册能力无关类型（start/end/interrupt/llm/condition/http/template/setvar），
 * web 模块注册依赖 rag 能力的类型（knowledge/tool/agent）。
 * JsonGraphCompiler 按 type 分发；缺 handler 由 GraphSpecValidator 在保存期拦截，执行期只做兜底。
 */
public interface NodeSpecHandler {

    /** DSL 里的 type 字面量，全局唯一 */
    String type();

    /**
     * 把节点声明编译为图节点动作。
     * 实现方拿到的 state 已含租户快照，返回的 Map 会被框架按 KeyStrategy 合并进全局 state。
     */
    NodeAction compile(NodeSpec spec, HandlerContext ctx);
}
```

```java
package com.company.rag.workflow.dsl;

import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.TenantAwareNodeAction;

import java.util.Map;
import java.util.function.Function;

/**
 * handler 编译期上下文：变量解析器 + 租户包装入口。
 * wrap() 是强制通道——handler 只需实现纯逻辑，租户快照恢复/清理由基类统一负责，
 * 避免每个 handler 重复实现快照逻辑（R2 风险集中管控）。
 */
public record HandlerContext(VariableResolver resolver) {

    /** 把「纯逻辑函数」包装成带租户上下文的图节点动作 */
    public NodeAction wrap(NodeSpec spec, Function<Map<String, Object>, Map<String, Object>> logic) {
        VariableResolver r = resolver;
        return new TenantAwareNodeAction() {
            @Override
            public String nodeId() {
                return spec.id();
            }

            @Override
            protected Map<String, Object> doApply(com.alibaba.cloud.ai.graph.OverAllState state,
                                                  com.company.rag.tenant.context.TenantContextSnapshot snapshot) {
                return logic.apply(state.data());
            }
        };
    }
}
```

- [ ] **Step 2: 写 5 个纯逻辑 handler 的失败测试（红灯）**

`TemplateNodeHandlerTest` / `SetVarNodeHandlerTest` / `EndNodeHandlerTest`（`TemplateNodeHandlerTest` 为代表，其余同构写出，断言点见注释）：

```java
package com.company.rag.workflow.dsl.handler;

import com.company.rag.workflow.dsl.GraphSpec;
import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.VariableResolver;
import com.company.rag.workflow.engine.NodeAction;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TemplateNodeHandlerTest {

    private final TemplateNodeHandler handler = new TemplateNodeHandler();
    private final HandlerContext ctx = new HandlerContext(new VariableResolver());

    @Test
    void rendersTemplateIntoNodeIdOutput() throws Exception {
        NodeAction action = handler.compile(
                new NodeSpec("tpl_1", "template", "拼接", Map.of("template", "主题：{{input.topic}}，正文：{{llm_1_output}}")), ctx);
        Map<String, Object> out = action.apply(new com.alibaba.cloud.ai.graph.OverAllState(Map.of(
                com.company.rag.workflow.engine.WorkflowKeys.TENANT_CONTEXT,
                com.company.rag.tenant.context.TenantContextSnapshot.of(1L, "tenant_1"),
                "input", Map.of("topic", "报销"),
                "llm_1_output", "正文内容")));
        // 输出键必须是 <nodeId>_output，DSL 下游 {{tpl_1_output}} 才取得到
        assertThat(out).containsEntry("tpl_1_output", "主题：报销，正文：正文内容");
    }
}
```

`SetVarNodeHandlerTest` 断言：`config.variables = {"greeting": "hi {{input.name}}"}` → 输出 `{greeting: "hi 张三", sv_1_output: {greeting: "hi 张三"}}`（既写变量名又写节点输出键，end 节点可引用变量名）。

`EndNodeHandlerTest` 断言：`config.outputVariable = "llm_1_output"` → 输出含 `__final_output__`；`outputVariable = "input"` → 写入整个入参 Map 的字符串形态；缺失键 → `__final_output__` 为空串（校验器已保证指向合法，运行期只兜底）。

`ConditionNodeHandlerTest`（决定性测试，见 Step 3 代码）。

`HttpNodeHandlerTest`：URL 白名单拒绝（`http://evil.internal/x` 不在 allowlist → 输出错误文本、不发起请求）、变量渲染进 URL/body、`allowedHosts` 空 = 拒绝一切（fail-closed）。

- [ ] **Step 3: `ConditionNodeHandler` 完整实现（SpEL 受限上下文 + 变量绑定，本任务核心）**

```java
package com.company.rag.workflow.dsl.handler;

import com.company.rag.workflow.dsl.HandlerContext;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.dsl.NodeSpecHandler;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.expression.Expression;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * condition 节点：按序求值 config.conditions[].expression，首个 true 走 case_i，全 false 走 else。
 * 输出 {"_route_<nodeId>": "case_i"|"else"} —— 值是 handle，不是目标节点 id（设计 §3.3.2）。
 *
 * <p>表达式求值必须把 {{path}} 绑定为 SpEL <b>变量</b>（#p0 形态）而不是文本替换：
 * 文本替换会把 List 变成 "a, b"，{{kb_1_output}}.size() 随之失真（设计 §3.3.3）。</p>
 */
@Slf4j
@Component
public class ConditionNodeHandler implements NodeSpecHandler {

    private final SpelExpressionParser parser = new SpelExpressionParser();

    @Override
    public String type() {
        return "condition";
    }

    @Override
    public NodeAction compile(NodeSpec spec, HandlerContext ctx) {
        List<Map<String, Object>> conditions = extractConditions(spec);
        return ctx.wrap(spec, state -> {
            // 完整语义见下方代码块：pathToVar 稳定映射 → {{path}} 替换为 #vN → 受限上下文求值，
            // 命中第一条 true 输出 handle 到 WorkflowKeys.ROUTE_PREFIX + spec.id()，全 false 走 "else"。
            ...
        });
    }
}
```

`...` 处的完整语义（实现时逐条落实，不留悬念）：

```java
// 变量绑定：path -> 变量名（稳定映射，用 LinkedHashMap<String,String> pathToVar 维护，
// 变量名 v0/v1/...；resolveValue 结果可 null，null 也要绑定，SpEL 里 null.size() 会抛，
// 由 catch 统一按 false 处理并 log.warn）
String varName = pathToVar.computeIfAbsent(path, p -> "v" + pathToVar.size());
String spel = placeholder 替换后表达式;   // {{input.score}} > 80  →  #v0 > 80
// 受限上下文：SimpleEvaluationContext 不支持 setVariable，自建委托（F18）：
org.springframework.expression.EvaluationContext ec = new AbstractVariableEvaluationContext(vars) {
    private final SimpleEvaluationContext delegate =
            SimpleEvaluationContext.forReadOnlyDataBinding().withMethodResolvers(DataBindingMethodResolver.forInstanceMethodInvocation()).build();
    // getPropertyAccessors()/getMethodResolvers()/getBeanResolver()=null 全部委托 delegate；
    // getTypeLocator() 返回 TypeLocator.NILL（禁 T(...)）；getConstructorResolvers() 返回空 List（禁 new）；
    // getVariable(name) 查 vars —— 这是唯一比裸 SimpleEvaluationContext 多出来的能力
};
try {
    Expression exp = parser.parseExpression(spel);
    if (Boolean.TRUE.equals(exp.getValue(ec, Boolean.class))) {
        return Map.of(WorkflowKeys.ROUTE_PREFIX + spec.id(), "case_" + i);
    }
} catch (Exception e) {
    // 表达式求值失败（如对 null 调方法）按 false 继续下一分支，绝不中断整图
    log.warn("[condition:{}] 表达式求值失败按 false 处理 | expr={} | err={}", spec.id(), spel, e.toString());
}
// 全 false → else
return Map.of(WorkflowKeys.ROUTE_PREFIX + spec.id(), "else");
```

配套新建 `company-rag-workflow/src/main/java/com/company/rag/workflow/dsl/VariableBoundEvaluationContext.java`（F18 的自建实现，`AbstractEvaluationContext` 不可用时直接实现 `EvaluationContext` 接口全部 8 个方法：`convertValue` 委托 delegate、其余按上文规则）。类注释写明：**禁 `T(...)`/`new`/bean 引用是安全红线（DSL 由租户提供，等同用户输入），但必须放行属性读取与集合方法调用，否则 `.size()` 条件示例失效**。

- [ ] **Step 4: 其余 4 个内置 handler（逻辑均 ≤30 行，直接给出）**

`StartNodeHandler`（type=start）：`ctx.wrap(spec, s -> Map.of(spec.id() + "_output", "started"))`。

`EndNodeHandler`（type=end）：

```java
    @Override
    public NodeAction compile(NodeSpec spec, HandlerContext ctx) {
        String outputVariable = String.valueOf(spec.config().getOrDefault("outputVariable", ""));
        return ctx.wrap(spec, state -> {
            // 只认 outputVariable 指向的值；WorkflowTool 只读 __final_output__（设计 §3.2.2）
            Object v = ctx.resolver().resolveValue(state, outputVariable);
            String text = v == null ? "" : (v instanceof String str ? str : String.valueOf(v));
            return Map.of(WorkflowKeys.FINAL_OUTPUT, text);
        });
    }
```

`InterruptNodeHandler`（type=interrupt）：图以 `interruptBefore` 方式在该节点<b>之前</b>暂停，节点体只在 resume 后执行——把审批意见（`approved` 键）投影为 `<nodeId>_output` 供下游条件引用：

```java
    @Override
    public NodeAction compile(NodeSpec spec, HandlerContext ctx) {
        return ctx.wrap(spec, state -> {
            Object approved = state.get(WorkflowKeys.APPROVED);
            Map<String, Object> out = new HashMap<>();
            out.put(spec.id() + "_output", Boolean.TRUE.equals(approved) ? "approved" : "rejected");
            if (state.get(WorkflowKeys.APPROVED) != null) {
                out.put(WorkflowKeys.REVIEW_PREFIX + spec.id(), String.valueOf(approved));
            }
            return out;
        });
    }
```

`TemplateNodeHandler`（type=template）：`config.template` 经 `resolveText` 渲染 → `Map.of(spec.id()+"_output", rendered)`。

`SetVarNodeHandler`（type=setvar）：`config.variables` 逐项 `resolveText` → 每项以变量名为键写入输出 + `spec.id()+"_output"` 放整个渲染后 Map。

- [ ] **Step 5: `WorkflowLlmClient` / `WorkflowHttpClient`（熔断 + fail-closed 白名单）**

`company-rag-workflow/pom.xml` 追加（F24：版本走根 pom 管理；`spring-ai-client-chat` 供 `ChatModel/ChatClient` 类型）：

```xml
        <dependency>
            <groupId>io.github.resilience4j</groupId>
            <artifactId>resilience4j-spring-boot3</artifactId>
        </dependency>
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-client-chat</artifactId>
        </dependency>
```

`WorkflowLlmClient`（`@Component`，构造 `ObjectProvider<ChatModel>`；`@CircuitBreaker(name="workflow-llm", fallbackMethod="llmFallback")`，fallback 返回降级文本「LLM 服务暂不可用，请稍后重试」而非抛穿——工作流实例不该被上游抖动打死）：

```java
    public String chat(String systemPrompt, String userPrompt) {
        ChatModel model = chatModelProvider.getIfAvailable();
        if (model == null) {
            return "LLM 服务未配置";
        }
        return ChatClient.create(model).prompt()
                .system(systemPrompt == null || systemPrompt.isBlank() ? "你是工作流执行助手。" : systemPrompt)
                .user(userPrompt)
                .call().content();
    }

    @SuppressWarnings("unused")
    private String llmFallback(String systemPrompt, String userPrompt, Throwable t) {
        log.warn("[workflow-llm] 熔断/异常降级 | err={}", t.toString());
        return "LLM 服务暂不可用，请稍后重试";
    }
```

`WorkflowHttpClient`（`@Component`，自建 `RestClient.create()`，**不注入容器 RestClient**——容器实例带租户拦截器语义混淆；构造 `@Value("${app.workflow.http-allowed-hosts:}")` 逗号分隔，空值 = 拒绝一切）：

```java
    /** @return 响应体；host 不在白名单时返回明确错误文本（不抛穿，让 DSL 下游 condition 可判） */
    public String exchange(String method, String url, Map<String, String> headers, String body) {
        String host;
        try {
            host = java.net.URI.create(url).getHost();
        } catch (Exception e) {
            return "HTTP 节点 URL 非法: " + url;
        }
        if (host == null || !allowedHosts.contains(host.toLowerCase(Locale.ROOT))) {
            log.warn("[workflow-http] 拒绝白名单外请求 | host={} | url={}", host, url);
            return "HTTP 节点目标不在白名单内: " + host;
        }
        try {
            RestClient.RequestBodySpec spec = restClient.method(HttpMethod.valueOf(method.toUpperCase(Locale.ROOT)))
                    .uri(url);
            if (headers != null) {
                headers.forEach(spec::header);
            }
            if (body != null && !body.isBlank()) {
                spec.body(body);
            }
            return spec.retrieve().body(String.class);
        } catch (Exception e) {
            log.warn("[workflow-http] 请求失败 | url={} | err={}", url, e.toString());
            return "HTTP 节点请求失败: " + e.getMessage();
        }
    }
```

`LlmNodeHandler`（type=llm）：`config.systemPrompt/userPrompt` 各自 `resolveText` → `llmClient.chat(...)` → `Map.of(id+"_output", result)`。
`HttpNodeHandler`（type=http）：`config.method/url/headers/body` 渲染后 → `httpClient.exchange(...)` → `Map.of(id+"_output", result)`。

- [ ] **Step 6: 转绿 + 提交**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-workflow test -Dtest='*NodeHandlerTest' -Dsurefire.failIfNoSpecifiedTests=false
git add company-rag-workflow && git commit -m "feat(workflow): DSL 内置 handler 八件套 + 受限 SpEL 条件求值 + llm/http 熔断与白名单客户端"
```

---

## Task 7: `JsonGraphCompiler` + `DynamicGraphDefSource` + registry 装配（JSON → GraphDef）

**Files:**
- Create: `company-rag-workflow/src/main/java/com/company/rag/workflow/dsl/JsonGraphCompiler.java`
- Create: `company-rag-workflow/src/main/java/com/company/rag/workflow/dsl/DynamicGraphDefSource.java`
- Create: `company-rag-workflow/src/main/java/com/company/rag/workflow/domain/model/WorkflowDefinition.java`
- Create: `company-rag-workflow/src/main/java/com/company/rag/workflow/domain/repository/WorkflowDefinitionMapper.java`
- Modify: `company-rag-workflow/src/main/java/com/company/rag/workflow/config/WorkflowAutoConfig.java`
- Test: `company-rag-workflow/src/test/java/com/company/rag/workflow/dsl/JsonGraphCompilerTest.java`

- [ ] **Step 1: 实体与注解 Mapper（不新增 XML，先例 `EvalRegressionReportMapper` 手写 LIMIT/OFFSET）**

```java
package com.company.rag.workflow.domain.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 租户自建工作流定义（workflow_definition 表；租户隔离靠 RLS，实体不冗余 tenantId 查询条件） */
@Data
@TableName("workflow_definition")
public class WorkflowDefinition {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private String graphId;
    private String name;
    private String description;
    /** LLM 选流程的 JSON Schema（工具 parameters 直接来源） */
    private String inputSchema;
    /** GraphSpec 的 JSON 序列化 */
    private String specJson;
    /** ENABLED / DISABLED */
    private String status;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
```

```java
package com.company.rag.workflow.domain.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface WorkflowDefinitionMapper extends BaseMapper<WorkflowDefinition> {

    /** 当前租户全部定义（RLS 兜底，SQL 不写 tenant_id 条件也无法越权） */
    @Select("SELECT * FROM workflow_definition ORDER BY updated_at DESC")
    List<WorkflowDefinition> selectAllForTenant();

    @Select("SELECT * FROM workflow_definition WHERE graph_id = #{graphId}")
    WorkflowDefinition selectByGraphId(@Param("graphId") String graphId);

    /** 分页列表（无 MP 分页插件，手写 LIMIT/OFFSET，F26） */
    @Select("SELECT * FROM workflow_definition ORDER BY updated_at DESC LIMIT #{limit} OFFSET #{offset}")
    List<WorkflowDefinition> selectPageForTenant(@Param("limit") int limit, @Param("offset") int offset);

    @Select("SELECT COUNT(*) FROM workflow_definition")
    long countForTenant();
}
```

- [ ] **Step 2: `JsonGraphCompilerTest`（红灯）——核心断言：条件边 handle→target 映射、END 补边、interruptBefore 收集**

```java
package com.company.rag.workflow.dsl;

import com.company.rag.workflow.dsl.handler.*;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import com.company.rag.workflow.engine.WorkflowKeys;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 编译产物的路由语义必须逐条锁定：routes 的值是目标节点 id、键是 handle（设计 §3.3.2） */
class JsonGraphCompilerTest {

    private final JsonGraphCompiler compiler = new JsonGraphCompiler(List.of(
            new StartNodeHandler(), new EndNodeHandler(), new InterruptNodeHandler(),
            new TemplateNodeHandler(), new SetVarNodeHandler(), new ConditionNodeHandler(),
            new LlmNodeHandler(mock(WorkflowLlmClient.class)), new HttpNodeHandler(mock(WorkflowHttpClient.class))));

    @Test
    void compilesConditionGraphIntoConditionalEdgesWithHandleRoutes() {
        GraphSpec spec = new GraphSpec(List.of(
                new NodeSpec("start_1", "start", "开始", Map.of()),
                new NodeSpec("c_1", "condition", "分流", Map.of("conditions", List.of(Map.of("expression", "{{input.score}} > 80")))),
                new NodeSpec("a_1", "template", "高分", Map.of("template", "优秀")),
                new NodeSpec("b_1", "template", "低分", Map.of("template", "待改进")),
                new NodeSpec("end_1", "end", "结束", Map.of("outputVariable", "a_1_output"))),
                List.of(new EdgeSpec("e1", "start_1", "c_1", null),
                        new EdgeSpec("e2", "c_1", "a_1", "case_0"),
                        new EdgeSpec("e3", "c_1", "b_1", "else"),
                        new EdgeSpec("e4", "a_1", "end_1", null),
                        new EdgeSpec("e5", "b_1", "end_1", null)));
        WorkflowGraphRegistry.GraphDef def = compiler.compile("wf-demo", spec);

        assertThat(def.graphId()).isEqualTo("wf-demo");
        assertThat(def.nodes()).extracting(n -> n.nodeId())
                .containsExactlyInAnyOrder("start_1", "c_1", "a_1", "b_1", "end_1");
        // 普通边共 4 条：DSL 显式 e1(start_1→c_1)/e4(a_1→end_1)/e5(b_1→end_1)
        // + 编译器为 end 节点补的 end_1→END（断言用 StateGraph.END 常量拼接，不硬编码字面值）
        assertThat(def.edges()).extracting(e -> e.from + "->" + e.to)
                .containsExactlyInAnyOrder(
                        "start_1->c_1",
                        "a_1->end_1",
                        "b_1->end_1",
                        "end_1->" + com.alibaba.cloud.ai.graph.StateGraph.END);
        // 条件边：routes 键是 handle、值是目标；fallback 取首条出边 target
        assertThat(def.conditionalEdges()).hasSize(1);
        WorkflowGraphRegistry.ConditionalEdge ce = def.conditionalEdges().get(0);
        assertThat(ce.from).isEqualTo("c_1");
        assertThat(ce.routeKey).isEqualTo(WorkflowKeys.ROUTE_PREFIX + "c_1");
        assertThat(ce.routes).containsEntry("case_0", "a_1").containsEntry("else", "b_1");
        assertThat(ce.fallbackTarget).isEqualTo("a_1");
        assertThat(def.interruptBeforeNodes()).isEmpty();
    }

    @Test
    void collectsInterruptNodesIntoInterruptBeforeAndRoles() {
        GraphSpec spec = new GraphSpec(List.of(
                new NodeSpec("start_1", "start", "开始", Map.of()),
                new NodeSpec("gate_1", "interrupt", "审批", Map.of("approverRole", "admin", "note", "确认发送")),
                new NodeSpec("end_1", "end", "结束", Map.of("outputVariable", "gate_1_output"))),
                List.of(new EdgeSpec("e1", "start_1", "gate_1", null),
                        new EdgeSpec("e2", "gate_1", "end_1", null)));
        WorkflowGraphRegistry.GraphDef def = compiler.compile("wf-int", spec);
        assertThat(def.interruptBeforeNodes()).containsExactly("gate_1");
        assertThat(def.nodeRoles()).containsEntry("gate_1", "admin");
    }
}
```

- [ ] **Step 3: `JsonGraphCompiler`（@Component）**

```java
package com.company.rag.workflow.dsl;

import com.alibaba.cloud.ai.graph.StateGraph;
import com.company.rag.workflow.engine.NodeAction;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * GraphSpec → GraphDef 编译器（设计 §3.3）：
 * 单出边（含无 handle 多出边已被校验器拒）→ 普通边；多出边全带 handle → 条件边（handle→target）。
 * end 节点出边统一换成 StateGraph.END；节点动作经 HandlerContext.wrap 强制带租户快照。
 */
@Component
public class JsonGraphCompiler {

    private final Map<String, NodeSpecHandler> handlers;
    private final HandlerContext ctx = new HandlerContext(new VariableResolver());

    public JsonGraphCompiler(List<NodeSpecHandler> handlers) {
        this.handlers = new HashMap<>();
        handlers.forEach(h -> this.handlers.put(h.type(), h));
    }

    public WorkflowGraphRegistry.GraphDef compile(String graphId, GraphSpec spec) {
        List<NodeAction> nodes = new ArrayList<>();
        List<WorkflowGraphRegistry.Edge> edges = new ArrayList<>();
        List<WorkflowGraphRegistry.ConditionalEdge> conditional = new ArrayList<>();
        List<String> interrupts = new ArrayList<>();
        Map<String, String> roles = new HashMap<>();

        Map<String, List<EdgeSpec>> outgoing = new LinkedHashMap<>();
        spec.edges().forEach(e -> outgoing.computeIfAbsent(e.source(), k -> new ArrayList<>()).add(e));

        for (NodeSpec node : spec.nodes()) {
            NodeSpecHandler handler = handlers.get(node.type());
            if (handler == null) {
                // 校验器保存期已拦截；此处兜底防历史脏数据把整图打穿
                throw new IllegalArgumentException("no handler for node type: " + node.type() + " (node " + node.id() + ")");
            }
            nodes.add(handler.compile(node, ctx));
            if ("interrupt".equals(node.type())) {
                interrupts.add(node.id());
                roles.put(node.id(), String.valueOf(node.config().getOrDefault("approverRole", "manager")));
            }
        }
        for (NodeSpec node : spec.nodes()) {
            List<EdgeSpec> outs = outgoing.getOrDefault(node.id(), List.of());
            if ("end".equals(node.type())) {
                continue; // end 出边由编译器补 END
            }
            boolean conditionalGroup = outs.size() > 1;
            if (conditionalGroup) {
                Map<String, String> routes = new LinkedHashMap<>();
                outs.forEach(e -> routes.put(e.sourceHandle(), e.target()));
                conditional.add(new WorkflowGraphRegistry.ConditionalEdge(
                        node.id(),
                        com.company.rag.workflow.engine.WorkflowKeys.ROUTE_PREFIX + node.id(),
                        routes,
                        outs.get(0).target()));
            } else {
                for (EdgeSpec e : outs) {
                    edges.add(new WorkflowGraphRegistry.Edge(node.id(), e.target()));
                }
            }
        }
        for (NodeSpec node : spec.nodes()) {
            if ("end".equals(node.type())) {
                edges.add(new WorkflowGraphRegistry.Edge(node.id(), StateGraph.END));
            }
        }

        return new WorkflowGraphRegistry.GraphDef() {
            @Override
            public String graphId() {
                return graphId;
            }

            @Override
            public List<NodeAction> nodes() {
                return nodes;
            }

            @Override
            public List<WorkflowGraphRegistry.Edge> edges() {
                return edges;
            }

            @Override
            public List<WorkflowGraphRegistry.ConditionalEdge> conditionalEdges() {
                return conditional;
            }

            @Override
            public List<String> interruptBeforeNodes() {
                return interrupts;
            }

            @Override
            public Map<String, String> nodeRoles() {
                return roles;
            }
        };
    }
}
```

（注：`edges()` 方法只保留一个；END 目标一律用 `StateGraph.END` 常量引用，测试断言用字符串拼接常量而非字面量。）

- [ ] **Step 4: `DynamicGraphDefSource`（@Component，实现 `WorkflowGraphRegistry.GraphDefSource`）**

```java
package com.company.rag.workflow.dsl;

import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * DSL 定义的按租户兜底加载器：resume 可能发生在定义未预热的新进程/新租户键上，
 * compile() 未命中内置与租户缓存时经此从 DB 读取并编译（RLS 天然限定当前租户）。
 * 任何异常返回 empty，由 registry 抛 unknown graphId——绝不回落他租户定义。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DynamicGraphDefSource implements WorkflowGraphRegistry.GraphDefSource {

    private final WorkflowDefinitionMapper definitionMapper;
    private final JsonGraphCompiler compiler;
    private final ObjectMapper objectMapper;

    @Override
    public Optional<WorkflowGraphRegistry.GraphDef> load(String graphId) {
        try {
            var def = definitionMapper.selectByGraphId(graphId);
            if (def == null || !"ENABLED".equals(def.getStatus())) {
                return Optional.empty();
            }
            GraphSpec spec = objectMapper.readValue(def.getSpecJson(), GraphSpec.class);
            return Optional.of(compiler.compile(graphId, spec));
        } catch (Exception e) {
            log.warn("[workflow-def] 按租户加载 DSL 定义失败 | graphId={} | err={}", graphId, e.toString());
            return Optional.empty();
        }
    }
}
```

- [ ] **Step 5: `WorkflowAutoConfig` 装配（setter 注入防构造环）**

```java
    @Bean
    public WorkflowGraphRegistry workflowGraphRegistry(
            DataSource dataSource,
            org.springframework.beans.factory.ObjectProvider<com.company.rag.workflow.dsl.DynamicGraphDefSource> defSourceProvider) {
        WorkflowGraphRegistry registry = new WorkflowGraphRegistry(dataSource);
        // getIfAvailable() 返回可空 bean（不是 Optional，不能链式 ifPresent）：
        // 单元测试手工 new registry、或本模块脱离 DB 单独装配时不炸
        DynamicGraphDefSource defSource = defSourceProvider.getIfAvailable();
        if (defSource != null) {
            registry.setDefSource(defSource);
        }
        registry.register(demoApprovalGraphDef());
        return registry;
    }
```

（`DynamicGraphDefSource` 依赖 mapper/compiler，registry 若构造注入会形成 Bean 创建环——先建 registry 的模块启动顺序敏感，故走 setter。）

- [ ] **Step 6: 转绿 + 提交**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-workflow test -Dtest='JsonGraphCompilerTest,WorkflowGraphRegistryConditionalTest' -Dsurefire.failIfNoSpecifiedTests=false
git add company-rag-workflow && git commit -m "feat(workflow): JsonGraphCompiler 编译 DSL 为 GraphDef + 租户级定义 DB 兜底加载"
```

---

## Task 8: `WorkflowDefinitionService`（CRUD + 校验 + 撞内置名拒绝 + 提交后发事件）

**Files:**
- Create: `company-rag-workflow/src/main/java/com/company/rag/workflow/service/WorkflowDefinitionService.java`
- Test: `company-rag-workflow/src/test/java/com/company/rag/workflow/service/WorkflowDefinitionServiceTest.java`

- [ ] **Step 1: 失败测试（要点）**

```java
package com.company.rag.workflow.service;

// imports 略（Mockito + AssertJ）
/**
 * 关键点：graphId 撞内置图必须拒绝（否则租户定义永远不生效——defs 优先于租户缓存）；
 * 事件必须在事务提交后才发（回滚了还通知失效 = 幽灵失效）；
 * 事件必须自带 tenantId（监听线程无 TenantContext）。
 */
class WorkflowDefinitionServiceTest {

    private WorkflowDefinitionMapper mapper;
    private WorkflowGraphRegistry registry;
    private ApplicationEventPublisher publisher;
    private WorkflowDefinitionService service;

    @BeforeEach
    void setUp() {
        mapper = mock(WorkflowDefinitionMapper.class);
        registry = mock(WorkflowGraphRegistry.class);
        publisher = mock(ApplicationEventPublisher.class);
        service = new WorkflowDefinitionService(mapper,
                new GraphSpecValidator(Set.of("start", "end", "llm", "condition", "interrupt", "template", "setvar")),
                registry, publisher, new ObjectMapper());
        TenantContext.setTenantId(1L);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        TransactionSynchronizationManager.clearSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void createRejectsBuiltinGraphIdCollision() {
        when(registry.hasDef("demo-approval")).thenReturn(true);
        WorkflowDefinition dto = validDto("demo-approval");
        assertThatThrownBy(() -> service.create(dto))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("内置");
        verify(mapper, never()).insert(any());
    }

    @Test
    void createRejectsInvalidSpecBeforeInsert() {
        when(registry.hasDef(any())).thenReturn(false);
        when(mapper.selectByGraphId(any())).thenReturn(null);
        WorkflowDefinition dto = validDto("wf-x");
        dto.setSpecJson("{\"nodes\":[],\"edges\":[]}");   // 无 start → 校验失败
        assertThatThrownBy(() -> service.create(dto)).isInstanceOf(BizException.class);
        verify(mapper, never()).insert(any());
    }

    @Test
    void createPublishesEventAfterCommitWithTenantId() {
        when(registry.hasDef(any())).thenReturn(false);
        when(mapper.selectByGraphId(any())).thenReturn(null);
        service.create(validDto("wf-x"));
        verify(publisher, never()).publishEvent(any());   // 未提交不得发
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(s -> s.afterCommit());
        ArgumentCaptor<WorkflowDefinitionChangedEvent> captor =
                ArgumentCaptor.forClass(WorkflowDefinitionChangedEvent.class);
        verify(publisher).publishEvent(captor.capture());
        assertThat(captor.getValue().getTenantId()).isEqualTo(1L);
        assertThat(captor.getValue().getGraphId()).isEqualTo("wf-x");
        assertThat(captor.getValue().getChangeType()).isEqualTo(WorkflowDefinitionChangedEvent.ChangeType.CREATED);
    }

    @Test
    void updateRejectsMissingAndKeepsGraphIdImmutable() { /* getById→null 抛 BizException；graphId 传不同值被忽略仍用原值 */ }

    @Test
    void toggleFlipsStatusAndPublishesToggled() { /* selectById 返回 ENABLED → updateById 后状态 DISABLED、事件 TOGGLED */ }

    @Test
    void deleteRemovesAndPublishesDeleted() { /* mapper.deleteById + 事件 DELETED */ }

    @Test
    void missingTenantContextRejected() {
        TenantContext.clear();
        assertThatThrownBy(() -> service.create(validDto("wf-x")))
                .isInstanceOf(IllegalStateException.class);
    }
}
```

`validDto` 与 `updateRejectsMissing...` 等省略体按注释语义补全（测试数据用 serial 图：start→llm_1→end，`spec_json` 完整内联，不留 TODO）。

- [ ] **Step 2: 实现 `WorkflowDefinitionService`（@Service，`@Transactional` 写路径）**

核心约束（完整实现按此写出）：

```java
@Service
@RequiredArgsConstructor
public class WorkflowDefinitionService {

    private final WorkflowDefinitionMapper definitionMapper;
    private final GraphSpecValidator validator;
    private final WorkflowGraphRegistry registry;
    private final ApplicationEventPublisher publisher;
    private final ObjectMapper objectMapper;

    public WorkflowDefinition create(WorkflowDefinition dto) {
        Long tenantId = requireTenantId();
        requireNonBlank(dto.getGraphId(), "graphId 不能为空");
        requireNonBlank(dto.getName(), "name 不能为空");
        // description 与 input_schema 是 LLM 选流程的唯一依据（设计 §4.2），缺失直接拒绝
        requireNonBlank(dto.getDescription(), "description 不能为空（LLM 依赖它选择工作流）");
        requireNonBlank(dto.getInputSchema(), "input_schema 不能为空（LLM 依赖它生成参数）");
        validateJsonSchema(dto.getInputSchema());
        if (registry.hasDef(dto.getGraphId())) {
            // 内置 defs 查找优先，撞名定义永远不生效，必须保存期拒绝
            throw new BizException(409, "graphId 与内置工作流冲突: " + dto.getGraphId());
        }
        GraphSpec spec = parseSpec(dto.getSpecJson());
        List<String> errors = validator.validate(spec);
        if (!errors.isEmpty()) {
            throw new BizException(400, "工作流定义校验失败：" + String.join("；", errors));
        }
        WorkflowDefinition entity = ...;   // status 缺省 DISABLED（新建默认停用，显式启用才暴露给 LLM）
        definitionMapper.insert(entity);
        publishAfterCommit(tenantId, dto.getGraphId(), ChangeType.CREATED);
        return entity;
    }

    /** 事务提交后发事件：回滚不得通知失效（幽灵失效会打断正在跑的实例） */
    private void publishAfterCommit(Long tenantId, String graphId, ChangeType type) {
        WorkflowDefinitionChangedEvent event = new WorkflowDefinitionChangedEvent(this, tenantId, graphId, type);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publisher.publishEvent(event);
                }
            });
        } else {
            publisher.publishEvent(event);
        }
    }

    // update: selectById 判存在 + graphId 不可变（忽略入参 graphId）+ 重新校验 spec + 事件 UPDATED
    // toggle: selectById → 翻转 ENABLED/DISABLED → updateById → 事件 TOGGLED
    // delete: selectById 判存在 → deleteById → 事件 DELETED
    // get/list: selectByGraphId / selectPageForTenant + countForTenant（手写分页 F26）
    // validateJsonSchema: objectMapper.readTree 能解析且根节点 isObject 即通过（第一期只做结构合法性，不做严格 JSON Schema 语义校验）
}
```

- [ ] **Step 3: 转绿 + 提交**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-workflow test -Dtest=WorkflowDefinitionServiceTest -Dsurefire.failIfNoSpecifiedTests=false
git add company-rag-workflow && git commit -m "feat(workflow): WorkflowDefinitionService CRUD/启停/撞内置名拒绝/提交后发变更事件"
```

---

## Task 9: 每租户 ReactAgent——`AgentFactory` + `TenantAgentCache` + executor 切换（删单例 Bean）

> 实测：`AgentConfig` 唯一 `@Bean reactAgent(ChatModel, ToolCallbackProvider, @Value skillBase)`（F5），`StreamingAgentExecutor` 直接持有 `ReactAgent`（F6）。本任务把「单例」改成「按租户工厂 + 有界缓存」，skills 注册表共享。

**Files:**
- Create: `company-rag-agent/src/main/java/com/company/rag/agent/tool/TenantToolSource.java`
- Create: `company-rag-agent/src/main/java/com/company/rag/agent/tool/TenantToolCallbackProvider.java`
- Create: `company-rag-agent/src/main/java/com/company/rag/agent/executor/TenantReactAgentProvider.java`
- Create: `company-rag-agent/src/main/java/com/company/rag/agent/config/AgentFactory.java`
- Create: `company-rag-agent/src/main/java/com/company/rag/agent/config/TenantAgentCache.java`
- Delete: `company-rag-agent/src/main/java/com/company/rag/agent/config/AgentConfig.java`
- Delete: `company-rag-rag/src/main/java/com/company/rag/rag/config/ReactAgentToolRefresher.java` + `company-rag-rag/src/test/java/com/company/rag/rag/config/ReactAgentToolRefresherTest.java`（**必须与本任务同批删**：它 `@Component` 构造注入 `ReactAgent`（实测 `ReactAgentToolRefresher.java:33,42`），单例 Bean 一删，下个 commit 就 `NoSuchBeanDefinition` 启动失败；编译能过所以窄验证抓不到。单例死亡即反射通道作废，属同一件事。代价：本任务到 Task 12 之间 MCP 工具变更无失效补偿，窗口一个任务周期，可接受）
- Modify: `company-rag-agent/src/main/java/com/company/rag/agent/executor/StreamingAgentExecutor.java`
- Test: `company-rag-agent/src/test/java/com/company/rag/agent/config/TenantAgentCacheTest.java`
- Modify: `company-rag-agent/src/test/java/com/company/rag/agent/executor/StreamingAgentExecutorTest.java`（及 `StreamingAgentExecutorStreamTest`，构造点同步）

- [ ] **Step 1: 三个 SPI（agent 模块只定义接口，实现落 rag/web，方向合法）**

```java
package com.company.rag.agent.tool;

import java.util.List;

/**
 * 租户工具源：按当前线程租户返回该租户专属工具（第一期唯一实现是 web 的 WorkflowToolSource）。
 * agent/rag 只依赖本接口，不依赖 workflow —— 依赖方向红线（R1）的落点。
 */
public interface TenantToolSource {

    /** 必须在有 TenantContext 的线程调用；无租户上下文返回空列表 */
    List<AgentTool> toolsForCurrentTenant();
}
```

```java
package com.company.rag.agent.tool;

import org.springframework.ai.tool.ToolCallback;

/** 租户工具 → Spring AI ToolCallback 的转换入口（实现落 rag，复用 AggregatedToolCallbackProvider 的回调包装） */
public interface TenantToolCallbackProvider {

    /** 共享工具之外的租户专属回调（含审批门与审计包装，与共享工具同一条 doCall 通道） */
    List<ToolCallback> tenantCallbacks();
}
```

```java
package com.company.rag.agent.executor;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;

/** 按租户取 ReactAgent 实例（实现：agent 模块 TenantAgentCache） */
public interface TenantReactAgentProvider {

    /** tenantId 为 null 时返回仅含共享工具的默认实例（后台任务/无租户入口用） */
    ReactAgent agentFor(Long tenantId);

    /** 单租户定义变更失效 */
    void invalidate(Long tenantId);

    /** MCP 工具集变更等全局事件：全部失效 */
    void invalidateAll();
}
```

- [ ] **Step 2: `TenantAgentCacheTest`（红灯）**

```java
package com.company.rag.agent.config;

// imports 略
class TenantAgentCacheTest {

    private AgentFactory factory;
    private TenantToolCallbackProvider toolProvider;
    private TenantAgentCache cache;

    @BeforeEach
    void setUp() {
        factory = mock(AgentFactory.class);
        toolProvider = mock(TenantToolCallbackProvider.class);
        when(factory.create(any(), any())).thenAnswer(inv -> new ReactAgentStubHolder().build()); // 见 Step4：factory.create 返回真实 ReactAgent 成本高，用 thenAnswer 计数即可
        cache = new TenantAgentCache(factory, toolProvider, 2);
    }

    @Test
    void sameTenantReturnsSameInstance() {
        assertThat(cache.agentFor(1L)).isSameAs(cache.agentFor(1L));
        verify(factory, times(1)).create(eq(1L), any());
    }

    @Test
    void nullTenantBuildsDefaultWithoutTenantTools() {
        cache.agentFor(null);
        cache.agentFor(null);
        verify(factory, times(1)).create(eq(null), any());
        verify(toolProvider, never()).tenantCallbacks();
    }

    @Test
    void differentTenantsGetDifferentInstances() {
        assertThat(cache.agentFor(1L)).isNotSameAs(cache.agentFor(2L));
    }

    @Test
    void invalidateOnlyRemovesTargetTenant() {
        ReactAgent a1 = cache.agentFor(1L);
        ReactAgent a2 = cache.agentFor(2L);
        cache.invalidate(1L);
        assertThat(cache.agentFor(1L)).isNotSameAs(a1);
        assertThat(cache.agentFor(2L)).isSameAs(a2);
    }

    @Test
    void invalidateAllClearsEverything() {
        ReactAgent a1 = cache.agentFor(1L);
        cache.invalidateAll();
        assertThat(cache.agentFor(1L)).isNotSameAs(a1);
    }

    @Test
    void lruEvictsOldestWhenOverCapacity() {
        cache.agentFor(1L);
        cache.agentFor(2L);
        cache.agentFor(1L);          // 1 变最近使用
        cache.agentFor(3L);          // 容量 2 → 驱逐 2
        ReactAgent a2 = cache.agentFor(2L);
        // 2 被驱逐后重建必然新实例：用 factory 调用次数佐证（create 共 4 次）
        verify(factory, times(4)).create(any(), any());
    }
}
```

（`isSameAs` 断言要求 mock 的 `factory.create` 对同一入参返回稳定引用——Step 4 实现里 factory 是 mock 时 `when(...).thenAnswer` 每次 new 会破坏 isSameAs；把 stub 改为 `when(factory.create(any(), any())).thenReturn(sharedStubAgent)` 且「重建产生新实例」的测试单独用 `thenReturn(a, b)` 变参写法。实现测试时按此落地，不留模糊。）

> **一致性守卫适配（中-2 引入）**：`agentFor(tenantId)` 现要求入参与当前线程 `TenantContext.getTenantId()` 同源，否则抛 `IllegalStateException`。故所有调用 `agentFor(1L/2L/3L)` 的测试用例，调用前必须 `TenantContext.setTenantId(对应值)`，`@AfterEach` 里 `TenantContext.clear()`。`nullTenantBuildsDefaultWithoutTenantTools` 保持不 set（null 走默认实例分支不校验）。并新增一条守卫测试：

```java
    @Test
    void agentForRejectsTenantMismatchWithCurrentContext() {
        TenantContext.setTenantId(9L);
        assertThatThrownBy(() -> cache.agentFor(1L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不一致");
        verify(factory, never()).create(any(), any());
    }
```

- [ ] **Step 3: `AgentFactory`（@Component；`AgentConfig` 的 Bean 方法体整体迁入，`【线程模型约束，勿改】`注释原样保留（F5））**

```java
package com.company.rag.agent.config;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.skills.SkillsAgentHook;
import com.alibaba.cloud.ai.graph.skills.registry.filesystem.FileSystemSkillRegistry;
import com.company.rag.agent.tool.TenantToolCallbackProvider;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * ReactAgent 工厂：原 AgentConfig 单例 Bean 的构建逻辑迁入，改为按租户产出实例。
 * skills 注册表与 Hook 无租户状态，进程内共享一份（FileSystemSkillRegistry 每次 new 会重复扫盘）。
 */
@Slf4j
@Component
public class AgentFactory {

    private final ChatModel chatModel;
    private final ToolCallbackProvider sharedToolCallbackProvider;
    private final TenantToolCallbackProvider tenantToolCallbackProvider;
    private final SkillsAgentHook skillsHook;

    public AgentFactory(ChatModel chatModel,
                        ToolCallbackProvider sharedToolCallbackProvider,
                        TenantToolCallbackProvider tenantToolCallbackProvider,
                        @Value("${app.skill-base:./agent_skills}") String skillBase) {
        this.chatModel = chatModel;
        this.sharedToolCallbackProvider = sharedToolCallbackProvider;
        this.tenantToolCallbackProvider = tenantToolCallbackProvider;
        // 与原 AgentConfig 相同的启动日志（目录不存在只 warn，不阻塞启动）
        logSkillsDirectory(skillBase);
        FileSystemSkillRegistry skillRegistry = FileSystemSkillRegistry.builder()
                .userSkillsDirectory(skillBase)
                .build();
        this.skillsHook = SkillsAgentHook.builder().skillRegistry(skillRegistry).build();
    }

    /** 构建租户实例：共享工具回调 + 该租户专属回调合并进一个 provider（构建期快照，定义变更靠缓存失效重建） */
    public ReactAgent create(Long tenantId, List<ToolCallback> tenantCallbacks) {
        // 【线程模型约束，勿改】不得开启 parallelToolExecution 或图内并行节点：
        // 流式链路依赖 graph 流在单一订阅线程上顺序产出 NodeOutput，
        // ToolCallRecorder 与租户上下文均按「同一线程顺序记录」的前提设计，
        // 并行执行会让工具轨迹乱序、上下文串扰。（原 AgentConfig:89-93，迁移保留）
        ToolCallbackProvider merged = () -> mergeCallbacks(
                sharedToolCallbackProvider.getToolCallbacks(),
                tenantCallbacks.toArray(new ToolCallback[0]));
        return ReactAgent.builder()
                .name("rag-agent")
                .systemPrompt(SYSTEM_PROMPT)   // 原 AgentConfig 文本块原样迁移，一字不改
                .model(chatModel)
                .toolCallbackProviders(merged)
                .hooks(List.of(skillsHook))
                .enableLogging(true)
                .build();
    }

    private static ToolCallback[] mergeCallbacks(ToolCallback[] shared, ToolCallback[] tenant) {
        ToolCallback[] merged = new ToolCallback[shared.length + tenant.length];
        System.arraycopy(shared, 0, merged, 0, shared.length);
        System.arraycopy(tenant, 0, merged, shared.length, tenant.length);
        return merged;
    }
}
```

`SYSTEM_PROMPT` 为原 `AgentConfig:96-120` 文本块常量原样迁移；`logSkillsDirectory` 为原 `:57-69` 日志逻辑迁为私有方法。

- [ ] **Step 4: `TenantAgentCache`（@Component，实现 `TenantReactAgentProvider`；accessOrder LRU + 同步，低频操作 synchronized 足够）**

```java
package com.company.rag.agent.config;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.company.rag.agent.executor.TenantReactAgentProvider;
import com.company.rag.agent.tool.TenantToolCallbackProvider;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 租户 ReactAgent 实例缓存：LinkedHashMap(accessOrder=true) 实现的有界 LRU。
 * 上限默认 64（租户数远小于该值，超限驱逐只多付一次重建成本，无正确性影响）。
 * key 用 -1L 表示「无租户默认实例」。
 */
@Slf4j
@Component
public class TenantAgentCache implements TenantReactAgentProvider {

    private static final Long DEFAULT_KEY = -1L;

    private final AgentFactory agentFactory;
    private final TenantToolCallbackProvider tenantToolCallbackProvider;
    private final int maxEntries;
    private final Map<Long, ReactAgent> cache;

    public TenantAgentCache(AgentFactory agentFactory,
                            TenantToolCallbackProvider tenantToolCallbackProvider,
                            @Value("${rag.agent.tenant-cache.max-entries:64}") int maxEntries) {
        this.agentFactory = agentFactory;
        this.tenantToolCallbackProvider = tenantToolCallbackProvider;
        this.maxEntries = maxEntries;
        this.cache = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, ReactAgent> eldest) {
                boolean evict = size() > TenantAgentCache.this.maxEntries;
                if (evict) {
                    log.info("[tenant-agent] LRU 驱逐租户 Agent 实例 | tenantKey={}", eldest.getKey());
                }
                return evict;
            }
        };
    }

    @Override
    public ReactAgent agentFor(Long tenantId) {
        // 一致性红线：租户专属工具集经 TenantToolCallbackProvider 读「当前线程」TenantContext，
        // 与入参 tenantId 必须同源，否则 A 上下文线程调 agentFor(B) 会把 B 的工具集缓存在 A 键下（跨租户泄漏）。
        if (tenantId != null && !java.util.Objects.equals(tenantId, TenantContext.getTenantId())) {
            throw new IllegalStateException("agentFor 入参租户与当前线程 TenantContext 不一致：tenantId="
                    + tenantId + ", current=" + TenantContext.getTenantId());
        }
        Long key = tenantId == null ? DEFAULT_KEY : tenantId;
        synchronized (cache) {
            return cache.computeIfAbsent(key, k -> {
                List<ToolCallback> tenantCallbacks = tenantId == null
                        ? List.of()                                  // 无租户入口不暴露任何租户工作流
                        : tenantToolCallbackProvider.tenantCallbacks();
                log.info("[tenant-agent] 构建租户 Agent 实例 | tenantId={} | 专属工具数={}",
                        k, tenantCallbacks.size());
                return agentFactory.create(tenantId, tenantCallbacks);
            });
        }
    }

    @Override
    public void invalidate(Long tenantId) {
        if (tenantId == null) {
            return;
        }
        synchronized (cache) {
            cache.remove(tenantId);
        }
        log.info("[tenant-agent] 失效租户 Agent 实例 | tenantId={}", tenantId);
    }

    @Override
    public void invalidateAll() {
        synchronized (cache) {
            cache.clear();
        }
        log.info("[tenant-agent] 全量失效租户 Agent 实例缓存");
    }
}
```

- [ ] **Step 5: `StreamingAgentExecutor` 切换 + 删除 `AgentConfig`**

```java
    // 字段替换（F6）：
    private final TenantReactAgentProvider tenantReactAgentProvider;   // 原 private final ReactAgent reactAgent;

    // execute() 内（原 :81）：
    Long tenantId = TenantContext.getTenantId();
    ReactAgent reactAgent = tenantReactAgentProvider.agentFor(tenantId);
    AssistantMessage response = reactAgent.call(messages, configWithTenantSnapshot());

    // 流式路径（原 :273）同样先局部取实例，且保持 getAndCompileGraph()（注释明确不可改用 getCompiledGraph()）：
    ReactAgent reactAgent = tenantReactAgentProvider.agentFor(tenantId);
    CompiledGraph graph = reactAgent.getAndCompileGraph();
```

（流式方法体内 tenantId 从其已有的 `TenantStreamContext`/入参处取，实现时就近取当前线程 `TenantContext.getTenantId()`，与阻塞路径同源。）

```bash
cd /d/tmp/CompanyRag && rm company-rag-agent/src/main/java/com/company/rag/agent/config/AgentConfig.java \
  company-rag-rag/src/main/java/com/company/rag/rag/config/ReactAgentToolRefresher.java \
  company-rag-rag/src/test/java/com/company/rag/rag/config/ReactAgentToolRefresherTest.java
grep -rn "ReactAgent reactAgent\|AgentConfig\|ReactAgentToolRefresher" --include=*.java company-rag-agent company-rag-rag company-rag-web company-rag-bootstrap | grep -v test
mvn -o -pl company-rag-rag -am compile   # 确认 rag 主代码对 Refresher/单例无残留引用
```
Expected: grep 主代码无残留（bootstrap 若有 `@Import(AgentConfig)` 一并删）；rag 编译通过。

- [ ] **Step 6: 修既有 executor 测试构造点（mock provider 返回 mock ReactAgent）**

`StreamingAgentExecutorTest` / `StreamingAgentExecutorStreamTest`：`new StreamingAgentExecutor(mock(ReactAgent.class), ...)` → `new StreamingAgentExecutor(providerMock, ...)`，`when(providerMock.agentFor(any())).thenReturn(reactAgentMock)`。

- [ ] **Step 7: agent 模块回归 + 提交**

```bash
cd /d/tmp/CompanyRag && mvn -o -am -pl company-rag-agent test
mvn -o -pl company-rag-rag -am test-compile   # rag 主+测试代码对已删 Refresher/单例无残留引用
git add company-rag-agent company-rag-rag && git commit -m "feat(agent): ReactAgent 单例改为 AgentFactory+TenantAgentCache 每租户实例（同批删反射刷新通道，保启动可用）"
```

---

## Task 10: `AggregatedToolCallbackProvider`——租户分层 + 统一 `toCallback` + LLM 工具路径审计（S3 缺口）

> 实测（F3/F4）：3 参构造、`invokeTool()` 审批门后直接 `agentTool.execute()`、全类无 audit；既有测试 `AggregatedToolCallbackProviderTenantTest:69` 直接 new 3 参构造，扩参后必须同步改。

**Files:**
- Create: `company-rag-common/src/main/java/com/company/rag/common/model/AuditLogContexts.java`
- Modify: `company-rag-rag/src/main/java/com/company/rag/rag/config/AggregatedToolCallbackProvider.java`
- Create: `company-rag-rag/src/main/java/com/company/rag/rag/config/RagTenantToolCallbackProvider.java`
- Modify: `company-rag-agent/src/main/java/com/company/rag/agent/tool/AgentToolRegistry.java`（`recordToolAudit` 的 `actionType` 改用 `AuditLogContexts.TOOL_CALL_ACTION`，Step 1 末尾）
- Modify: `company-rag-rag/src/test/java/com/company/rag/rag/config/AggregatedToolCallbackProviderTenantTest.java`
- Test: `company-rag-rag/src/test/java/com/company/rag/rag/config/AggregatedToolCallbackProviderTenantScopedTest.java`

- [ ] **Step 1: common 共享审计构造（registry 与 provider 两处 actionType 必须同源，禁止各写各的）**

```java
package com.company.rag.common.model;

/**
 * 工具调用审计上下文的统一构造：actionType 语义修正，两处调用点（AgentToolRegistry 显式路径、
 * AggregatedToolCallbackProvider LLM 路径）共用同一常量，禁止各写各的。
 * tenantId/userId 由调用方从 TenantContext 现取传入——common 白名单禁止依赖 tenant 模块（实测复核过 pom）。
 */
public final class AuditLogContexts {

    /** LLM function-calling 与显式执行统一用该类型（原 "MCP_TOOL" 名不副实——本地 AgentTool 与 MCP 工具都经此路径） */
    public static final String TOOL_CALL_ACTION = "AGENT_TOOL";
    public static final String TOOL_TARGET_TYPE = "TOOL";

    private AuditLogContexts() {
    }

    /**
     * @param source 调用来源标记："llm-function-calling" 或 "explicit-call"
     * @param tenantId 当前租户（可 null，如无租户后台路径），内部转 String 对齐 AuditLogContext.tenantId
     */
    public static AuditLogContext toolCall(String toolName, String source, Long tenantId, Long userId) {
        return AuditLogContext.builder()
                .actionType(TOOL_CALL_ACTION)
                .targetType(TOOL_TARGET_TYPE)
                .targetId(toolName)
                .detail("{\"source\":\"" + source + "\"}")
                .tenantId(tenantId == null ? null : String.valueOf(tenantId))
                .userId(userId)
                .build();
    }
}
```

- [ ] **Step 2: provider 扩 5 参 + `toCallback` 公开 + 租户工具分层 + 审计点（红灯测试先行）**

新测试 `AggregatedToolCallbackProviderTenantScopedTest`（断言四点）：
1. `getToolCallbacks()` 只含共享工具，**不含**任何 TenantToolSource 工具；
2. `tenantCallbacksForCurrentTenant()` = 共享 + 各 `TenantToolSource.toolsForCurrentTenant()` 映射出的 callback；
3. `toCallback(tool)` 产出的 callback `call()` 会调 `agentTool.execute` 且 `auditLogService.recordAsync` 收到 `actionType=AGENT_TOOL` 的上下文（ArgumentCaptor）；
4. 审批拦截路径**不记**审计（未执行不记）、`recordAsync` 抛异常时工具结果不受影响。

provider 改造要点（完整落地清单）：

```java
    // 构造 3→5 参（F3）：
    public AggregatedToolCallbackProvider(AgentToolRegistry agentToolRegistry,
                                          McpClientRegistry mcpClientRegistry,
                                          ToolApprovalService toolApprovalService,
                                          List<TenantToolSource> tenantToolSources,
                                          AuditLogService auditLogService) { ... }

    // getToolCallbacks() 语义收窄为「仅共享工具」（每租户实例在构建期已合并专属工具）：
    //   现有遍历 AgentToolRegistry 的逻辑保持不变，TenantToolSource 工具不在 registry，天然不出现。

    /** 租户专属回调（供 AgentFactory 构建每租户实例时合并；实现 TenantToolCallbackProvider 的 Rag 实现转调本方法） */
    public List<ToolCallback> tenantCallbacksForCurrentTenant() {
        List<ToolCallback> tenant = new ArrayList<>();
        for (TenantToolSource source : tenantToolSources) {
            for (AgentTool tool : source.toolsForCurrentTenant()) {
                tenant.add(toCallback(tool));
            }
        }
        return tenant;
    }

    /** 原 private createToolCallback 提升为 public，签名不变（name/description 从 tool 自取），共享与租户工具同一条 doCall 通道 */
    public ToolCallback toCallback(AgentTool agentTool) {
        return createToolCallback(agentTool, agentTool.getName(), agentTool.getDescription());
    }

    // invokeTool() 内、审批门之后、agentTool.execute(params) 之前插入（S3 缺口闭合）：
    recordToolAudit(name);
    String result = agentTool.execute(params);

    /** 审计失败绝不影响工具执行（LLM 调用路径主链路优先） */
    private void recordToolAudit(String toolName) {
        try {
            auditLogService.recordAsync(AuditLogContexts.toolCall(toolName, "llm-function-calling",
                    com.company.rag.tenant.context.TenantContext.getTenantId(),
                    com.company.rag.tenant.context.TenantContext.getUserId()));
        } catch (Exception e) {
            log.warn("[audit] 工具调用审计投递失败，忽略 | tool={} | err={}", toolName, e.toString());
        }
    }
```

同步 `AgentToolRegistry.executeTool()` 内 `recordToolAudit` 的 `actionType` 从 `"MCP_TOOL"` 改为 `AuditLogContexts.TOOL_CALL_ACTION`（detail 标 `"explicit-call"`），两处同源常量。

既有 `AggregatedToolCallbackProviderTenantTest:69` 构造点补两个新参（`List.of()` 与 `mock(AuditLogService.class)`）。

- [ ] **Step 3: `RagTenantToolCallbackProvider`（@Component，实现 agent 模块 SPI）**

```java
package com.company.rag.rag.config;

import com.company.rag.agent.tool.TenantToolCallbackProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import java.util.List;

/** agent 模块 TenantToolCallbackProvider 的 rag 实现：转调聚合 provider，保持 agent 不依赖 rag（R1） */
@Component
@RequiredArgsConstructor
public class RagTenantToolCallbackProvider implements TenantToolCallbackProvider {

    private final AggregatedToolCallbackProvider aggregatedToolCallbackProvider;

    @Override
    public List<ToolCallback> tenantCallbacks() {
        return aggregatedToolCallbackProvider.tenantCallbacksForCurrentTenant();
    }
}
```

- [ ] **Step 4: 转绿（两个测试类都要跑）+ 提交**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-rag -am test -Dtest='AggregatedToolCallbackProvider*Test' -Dsurefire.failIfNoSpecifiedTests=false
git add company-rag-common company-rag-rag company-rag-agent/src/main/java/com/company/rag/agent/tool/AgentToolRegistry.java && git commit -m "feat(rag): 工具回调租户分层 + LLM 工具路径补审计（actionType 统一 AGENT_TOOL，S3 缺口）"
```

## Task 11: web 侧 `WorkflowTool` + `WorkflowToolSource` + 跨能力 handler（knowledge/tool/agent）

> `WorkflowTool` **严禁 `@Component`**——`AgentToolRegistry` 构造注入 `List<AgentTool>` 自动收集（F2），一旦成 Bean，所有租户的 ReactAgent 都会看到它（跨租户泄漏）。只能由 `WorkflowToolSource`（`TenantToolSource` 实现）按当前租户 `new`。

**Files:**
- Create: `company-rag-web/src/main/java/com/company/rag/web/workflow/WorkflowTool.java`
- Create: `company-rag-web/src/main/java/com/company/rag/web/workflow/WorkflowToolSource.java`
- Create: `company-rag-web/src/main/java/com/company/rag/web/workflow/handler/KnowledgeNodeHandler.java`、`ToolNodeHandler.java`、`AgentNodeHandler.java`
- Test: `company-rag-web/src/test/java/com/company/rag/web/workflow/WorkflowToolTest.java`、`WorkflowToolSourceTest.java`

- [ ] **Step 1: `WorkflowToolTest`（红灯，决定性断言：中断不阻塞、只认 `__final_output__`）**

```java
package com.company.rag.web.workflow;

// imports 略（Mockito + AssertJ）
class WorkflowToolTest {

    private WorkflowInstanceService instanceService;
    private WorkflowTool tool;

    private static WorkflowDefinition def(String graphId, String name, String desc, String inputSchema) {
        WorkflowDefinition d = new WorkflowDefinition();
        d.setGraphId(graphId);
        d.setName(name);
        d.setDescription(desc);
        d.setInputSchema(inputSchema);
        d.setStatus("ENABLED");
        return d;
    }

    @BeforeEach
    void setUp() {
        instanceService = mock(WorkflowInstanceService.class);
        tool = new WorkflowTool(
                def("wf-send", "发送周报邮件", "按主题和收件人编排发送周报邮件的流程",
                        "{\"type\":\"object\",\"properties\":{\"topic\":{\"type\":\"string\"}},\"required\":[\"topic\"]}"),
                instanceService);
    }

    @Test
    void nameIsGraphIdAndSchemaIsDefinitionInputSchema() throws Exception {
        assertThat(tool.getName()).isEqualTo("wf-send");
        // getParameterSchema 必须是 input_schema 反序列化结果——LLM 据此生成参数
        new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(tool.getParameterSchema()));
        assertThat(tool.getParameterSchema()).containsEntry("type", "object");
        assertThat(tool.getDescription()).contains("发送周报邮件");
    }

    @Test
    void malformedInputSchemaFallsBackToEmptyObjectSchema() {
        WorkflowTool broken = new WorkflowTool(
                def("wf-x", "n", "d", "{not json"), instanceService);
        // 解析失败不能抛穿（LLM 侧报错无法自愈），回落空 schema 并 warn
        assertThat(broken.getParameterSchema()).containsEntry("type", "object");
        assertThat(broken.getParameterSchema()).containsKey("properties");
    }

    @Test
    void paramsMountedUnderInputKey() {
        when(instanceService.start(eq("wf-send"), any())).thenReturn(
                WorkflowResult.completed(1L, nodeOutputWith(Map.of(WorkflowKeys.FINAL_OUTPUT, "已发送"))));
        tool.execute(Map.of("topic", "报销"));
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(instanceService).start(eq("wf-send"), captor.capture());
        // 整体挂 input 键（不摊平），DSL 引用统一 {{input.xxx}}
        assertThat(captor.getValue()).containsEntry(WorkflowKeys.INPUT, Map.of("topic", "报销"));
    }

    @Test
    void completedReturnsFinalOutput() {
        when(instanceService.start(eq("wf-send"), any())).thenReturn(
                WorkflowResult.completed(7L, nodeOutputWith(Map.of(WorkflowKeys.FINAL_OUTPUT, "最终结果文本"))));
        assertThat(tool.execute(Map.of("topic", "t"))).isEqualTo("最终结果文本");
    }

    @Test
    void interruptedReturnsExplanationWithoutBlocking() {
        when(instanceService.start(eq("wf-send"), any()))
                .thenReturn(WorkflowResult.interrupted(7L, "gate_1", 99L));
        String out = tool.execute(Map.of("topic", "t"));
        // 中断立即返回说明文本给 LLM（不 await），审批完成后经事件回写会话
        assertThat(out).contains("已提交审批").contains("7");
    }

    @Test
    void missingFinalOutputReturnsReadableHint() {
        when(instanceService.start(eq("wf-send"), any())).thenReturn(
                WorkflowResult.completed(7L, nodeOutputWith(Map.of())));
        assertThat(tool.execute(Map.of("topic", "t"))).contains("未产出最终输出");
    }

    @Test
    void startFailureReturnsErrorTextNotException() {
        when(instanceService.start(any(), any())).thenThrow(new RuntimeException("db down"));
        // 工具异常必须以文本回给 LLM（LLM 可自纠/换工具），不得打穿整轮对话
        assertThat(tool.execute(Map.of("topic", "t"))).contains("工作流执行失败");
    }

    /** NodeOutput.state() 是 public 访问器（javap 实测），用真实 OverAllState 包装 */
    private static com.alibaba.cloud.ai.graph.NodeOutput nodeOutputWith(Map<String, Object> data) {
        return new com.alibaba.cloud.ai.graph.NodeOutput("end",
                new com.alibaba.cloud.ai.graph.OverAllState(new java.util.HashMap<>(data)));
    }
}
```

（`NodeOutput(String node, OverAllState state)` protected 构造实测存在但不可跨包调用——若编译报 protected，改用 `NodeOutput.of("end", "end", state, null)` 静态工厂，javap 已确认 public。）

- [ ] **Step 2: `WorkflowTool` 实现（非 Bean，普通类）**

```java
package com.company.rag.web.workflow;

import com.alibaba.cloud.ai.graph.NodeOutput;
import com.company.rag.agent.tool.AgentTool;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.engine.WorkflowKeys;
import com.company.rag.workflow.service.WorkflowInstanceService;
import com.company.rag.workflow.service.WorkflowResult;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.Map;

/**
 * 把一个租户工作流伪装成 AgentTool 暴露给 LLM（LLM 自主选流程的入口）。
 *
 * <p><b>严禁注册为 Spring Bean</b>：AgentToolRegistry 会自动收集所有 AgentTool Bean，
 * 租户工作流工具一旦成 Bean 就泄漏给全部租户。实例只能由 WorkflowToolSource 按租户 new。</p>
 */
@Slf4j
public class WorkflowTool implements AgentTool {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final WorkflowDefinition definition;
    private final WorkflowInstanceService instanceService;

    public WorkflowTool(WorkflowDefinition definition, WorkflowInstanceService instanceService) {
        this.definition = definition;
        this.instanceService = instanceService;
    }

    @Override
    public String getName() {
        // graphId 即工具名：租户内唯一（唯一索引）+ 撞内置名保存期已拒（WorkflowDefinitionService）
        return definition.getGraphId();
    }

    @Override
    public String getDescription() {
        return definition.getDescription();
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> getParameterSchema() {
        try {
            return MAPPER.readValue(definition.getInputSchema(), new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            log.warn("[workflow-tool] input_schema 解析失败，回落空 schema | graphId={} | err={}",
                    definition.getGraphId(), e.toString());
            return Map.of("type", "object", "properties", Map.of());
        }
    }

    @Override
    public String execute(Map<String, Object> params) {
        try {
            // 入参整体挂 input 键（设计 §3.2.1）：DSL 统一 {{input.xxx}} 引用，避免与节点输出键撞名
            WorkflowResult r = instanceService.start(definition.getGraphId(),
                    Map.of(WorkflowKeys.INPUT, params == null ? Map.of() : params));
            if (r.interrupted()) {
                // 不阻塞等审批：立即回说明文本，审批终态后经 WorkflowCompletedEvent 回写发起人会话
                return "工作流「" + definition.getName() + "」已提交审批（实例 " + r.instanceId()
                        + "），等待人工批准后会自动把结果发回本会话，无需重复调用本工具。";
            }
            Object finalOutput = ((NodeOutput) r.output()).state()
                    .value(WorkflowKeys.FINAL_OUTPUT).orElse(null);
            if (finalOutput == null) {
                return "工作流「" + definition.getName() + "」执行完成但未产出最终输出（end 节点 outputVariable 可能为空）。";
            }
            return String.valueOf(finalOutput);
        } catch (Exception e) {
            log.error("[workflow-tool] 工作流执行失败 | graphId={}", definition.getGraphId(), e);
            return "工作流执行失败：" + e.getMessage();
        }
    }
}
```

（`OverAllState.value(String)` 返回 `Optional`，与 `WorkflowInstanceService` 内既有用法一致；~~`WorkflowTool` 不需要 `requiresApproval()`~~ **实现期修订**：按 spec §5.3 恢复 `requiresApproval()=true`——工具门拦「LLM 自主选流程」，图内 interrupt 拦「流程中段」，二者防不同的事，见 spec :542。）

- [ ] **Step 3: `WorkflowToolSourceTest` + 实现（`TenantToolSource` 唯一实现）**

测试断言（Mockito 单测）：
1. 无租户上下文（`TenantContext.getTenantId()==null`）→ 返回空列表；
2. mapper 返回 `[ENABLED wf-a, DISABLED wf-b]` → 只产出 `wf-a` 的工具；
3. 返回的工具 `getName()` == graphId；
4. **返回实例不是 Spring Bean**：断言 `workflowTool.getClass()` 上无 `@Component` 注解（`assertFalse(WorkflowTool.class.isAnnotationPresent(Component.class))`，防后人手滑加注解）。

实现：

```java
package com.company.rag.web.workflow;

import com.company.rag.agent.tool.AgentTool;
import com.company.rag.agent.tool.TenantToolSource;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.service.WorkflowInstanceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 当前租户的工作流工具源：AgentFactory 构建每租户 ReactAgent 时调用一次（快照式）。
 * 定义变更经 WorkflowDefinitionChangedEvent 失效 Agent 缓存后重新调用，天然拿到最新定义。
 * selectAllForTenant 走 RLS，SQL 无需 tenant_id 条件（纵深防御见 workflow_definition 的 policy）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WorkflowToolSource implements TenantToolSource {

    private final WorkflowDefinitionMapper definitionMapper;
    private final WorkflowInstanceService instanceService;

    @Override
    public List<AgentTool> toolsForCurrentTenant() {
        if (TenantContext.getTenantId() == null) {
            return List.of();
        }
        try {
            return definitionMapper.selectAllForTenant().stream()
                    .filter(d -> "ENABLED".equals(d.getStatus()))
                    .<AgentTool>map(d -> new WorkflowTool(d, instanceService))
                    .toList();
        } catch (Exception e) {
            // 定义表缺失（DDL 未部署）等异常不能打穿 Agent 构建——共享工具仍须可用
            log.warn("[workflow-tool-source] 加载租户工作流失败，本轮不暴露工作流 | err={}", e.toString());
            return List.of();
        }
    }
}
```

- [ ] **Step 4: web 侧三个跨能力 handler（`@Component`，成 Bean 无害——编译器按 `List<NodeSpecHandler>` 收集，不是 AgentTool）**

`KnowledgeNodeHandler`（type=knowledge）：

```java
package com.company.rag.web.workflow.handler;

// imports: RagQuery/RagResult/RagSearchService/NodeSpecHandler/... 
/**
 * 知识库检索节点：config.query（支持 {{...}}）→ RagSearchService.retrieve → 拼接 chunk 文本。
 * RagQuery.tenantId 必须显式 set（retrieve 不走请求线程），从 TenantContext 现取——
 * 本 handler 产出的动作经 HandlerContext.wrap 包装，执行线程已有租户快照。
 */
@Component
@RequiredArgsConstructor
public class KnowledgeNodeHandler implements NodeSpecHandler {

    private final RagSearchService ragSearchService;

    @Override
    public String type() {
        return "knowledge";
    }

    @Override
    public NodeAction compile(NodeSpec spec, HandlerContext ctx) {
        String queryTemplate = String.valueOf(spec.config().getOrDefault("query", ""));
        Object topK = spec.config().getOrDefault("topK", 5);
        return ctx.wrap(spec, state -> {
            RagQuery query = new RagQuery();
            query.setTenantId(com.company.rag.tenant.context.TenantContext.getTenantId());
            query.setQuery(ctx.resolver().resolveText(state, queryTemplate));
            query.setTopK(topK instanceof Number n ? n.intValue() : 5);
            String joined = ragSearchService.retrieve(query).stream()
                    .map(c -> c.getContent())
                    .collect(java.util.stream.Collectors.joining("\n---\n"));
            return Map.of(spec.id() + "_output", joined);
        });
    }
}
```

`ToolNodeHandler`（type=tool）：`config.toolName` 从 `AgentToolRegistry.getTool()` 取共享工具（**只允许共享工具**：`registry.hasTool(name)` 为 false 直接输出错误文本——租户工作流工具不在 registry，天然不可能被套娃调用），`config.params`（Map，逐项 `resolveText`）→ `tool.execute(params)` → `Map.of(id+"_output", result)`。类注释写明该安全约束。

`AgentNodeHandler`（type=agent）：`config.systemPrompt/userPrompt` 渲染后 `ChatClient.create(chatModel).prompt()...call().content()`（与 `WorkflowLlmClient` 的区别：agent 节点允许配置 `config.model` 温度等扩展，第一期语义与 llm 节点相同但保留独立 type 以便后续挂工具循环；实现直接委托 `WorkflowLlmClient`，构造注入它而非重复实现）。

- [ ] **Step 5: web 模块编译 + 相关测试 + 提交**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-web -am test -Dtest='WorkflowTool*Test' -Dsurefire.failIfNoSpecifiedTests=false
git add company-rag-web && git commit -m "feat(web): WorkflowTool/WorkflowToolSource 按租户暴露工作流工具 + knowledge/tool/agent handler"
```

---

## Task 12: 审批终态事件 + 会话回写 + rag 失效监听（`ReactAgentToolRefresher` 已在 Task 9 删除）

**Files:**
- Modify: `company-rag-workflow/src/main/java/com/company/rag/workflow/service/WorkflowInstanceService.java`（start 落 origin 两列）
- Modify: `company-rag-workflow/src/main/java/com/company/rag/workflow/domain/model/WorkflowInstance.java`
- Modify: `company-rag-workflow/src/main/java/com/company/rag/workflow/service/WorkflowApprovalService.java`
- Create: `company-rag-web/src/main/java/com/company/rag/web/workflow/SessionWorkflowResultListener.java`
- Create: `company-rag-rag/src/main/java/com/company/rag/rag/config/WorkflowDefinitionRefresher.java`
- （`ReactAgentToolRefresher` 及其测试已随 Task 9 删除——单例 Bean 删除的同批次，见 Task 9 Files；本任务只接管失效链路）
- Test: `company-rag-workflow/src/test/java/com/company/rag/workflow/service/WorkflowApprovalServiceResumeEventTest.java`、`company-rag-web/src/test/java/com/company/rag/web/workflow/SessionWorkflowResultListenerTest.java`

- [ ] **Step 1: `WorkflowInstance` 加两字段 + `start` 落库**

```java
    // WorkflowInstance 实体追加：
    /** 发起人会话（Agent 发起时落库，审批终态回写定位；非 Agent 发起为 null） */
    private String originSessionId;
    /** 发起人用户 ID */
    private Long originUserId;
```

`WorkflowInstanceService.start` 在 `inst.setCreatedAt(...)` 前追加（快照来源 = 当前线程 TenantContext，ChatController 已 `setSessionId`）：

```java
        // 发起人回传定位：审批可能在别的请求/别的进程完成，届时只能靠实例上落库的 origin 字段找回会话
        inst.setOriginSessionId(TenantContext.getSessionId());
        inst.setOriginUserId(TenantContext.getUserId());
```

- [ ] **Step 2: `WorkflowApprovalServiceResumeEventTest`（红灯）——三处 resume 全部收口**

```java
package com.company.rag.workflow.service;

// imports 略
/**
 * 事件语义三条红线：
 * 1. resume 后再中断（多 interrupt 图）→ 不得发完成事件；
 * 2. terminalStatus 由判决决定（reject 也 resume 到终点 → REJECTED）；
 * 3. originSessionId 为 null（非 Agent 发起，如 doc-publish-approval）→ 仍发事件但 origin 为空，
 *    由监听器跳过，workflow 不做业务判断。
 */
class WorkflowApprovalServiceResumeEventTest {

    private WorkflowApprovalTaskMapper taskMapper;
    private WorkflowInstanceMapper instanceMapper;
    private WorkflowDefinitionMapper definitionMapper;
    private ApplicationEventPublisher publisher;
    private WorkflowInstanceService instanceService;
    private WorkflowApprovalService service;

    @BeforeEach
    void setUp() {
        taskMapper = mock(WorkflowApprovalTaskMapper.class);
        instanceMapper = mock(WorkflowInstanceMapper.class);
        definitionMapper = mock(WorkflowDefinitionMapper.class);
        publisher = mock(ApplicationEventPublisher.class);
        instanceService = mock(WorkflowInstanceService.class);
        service = new WorkflowApprovalService(taskMapper, instanceMapper, definitionMapper, publisher);
        service.setInstanceService(instanceService);
        TenantContext.setTenantId(1L);
        when(taskMapper.atomicFlipDecision(any(), any(), any(), any())).thenReturn(1);
        WorkflowApprovalTask t = pendingTask(10L, 7L);
        when(taskMapper.selectById(10L)).thenReturn(t);
        WorkflowInstance inst = new WorkflowInstance();
        inst.setId(7L);
        inst.setTenantId(1L);
        inst.setGraphId("wf-send");
        inst.setOriginSessionId("sess-1");
        inst.setOriginUserId(42L);
        when(instanceMapper.selectById(7L)).thenReturn(inst);
        when(definitionMapper.selectByGraphId("wf-send")).thenReturn(definitionNamed("wf-send", "发送周报"));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void approveToTerminalPublishesCompletedWithFinalOutput() {
        when(instanceService.resume(eq(7L), any())).thenReturn(
                WorkflowResult.completed(7L, nodeOutputWith(Map.of(WorkflowKeys.FINAL_OUTPUT, "已发送"))));
        service.approve(10L, true);
        ArgumentCaptor<WorkflowCompletedEvent> captor = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
        verify(publisher).publishEvent(captor.capture());
        WorkflowCompletedEvent e = captor.getValue();
        assertThat(e.getTerminalStatus()).isEqualTo(TerminalStatus.COMPLETED);
        assertThat(e.getOutputText()).isEqualTo("已发送");
        assertThat(e.getOriginSessionId()).isEqualTo("sess-1");
        assertThat(e.getGraphName()).isEqualTo("发送周报");
    }

    @Test
    void rejectToTerminalPublishesRejectedWithReason() {
        when(instanceService.resume(eq(7L), any())).thenReturn(WorkflowResult.completed(7L, nodeOutputWith(Map.of())));
        service.reject(10L, "内容不合规");
        ArgumentCaptor<WorkflowCompletedEvent> captor = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
        verify(publisher).publishEvent(captor.capture());
        assertThat(captor.getValue().getTerminalStatus()).isEqualTo(TerminalStatus.REJECTED);
        assertThat(captor.getValue().getDecisionReason()).isEqualTo("内容不合规");
        assertThat(captor.getValue().getOutputText()).isNull();
    }

    @Test
    void resumeInterruptedAgainPublishesNothing() {
        when(instanceService.resume(eq(7L), any())).thenReturn(WorkflowResult.interrupted(7L, "gate_2", 11L));
        service.approve(10L, true);
        verify(publisher, never()).publishEvent(any());
    }

    @Test
    void resumeRetryHonorsExplicitDecision() {
        // 重试传 false：即使 approve 语义的入口也不得默认通过（历史权限级缺陷回归位）
        when(instanceService.resume(eq(7L), any())).thenReturn(WorkflowResult.completed(7L, nodeOutputWith(Map.of())));
        service.resumeRetry(10L, false);
        ArgumentCaptor<WorkflowCompletedEvent> captor = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
        verify(publisher).publishEvent(captor.capture());
        assertThat(captor.getValue().getTerminalStatus()).isEqualTo(TerminalStatus.REJECTED);
    }

    @Test
    void resumeFailurePublishesNothingAndThrows() {
        when(instanceService.resume(eq(7L), any())).thenThrow(new RuntimeException("boom"));
        assertThatThrownBy(() -> service.approve(10L, true)).isInstanceOf(ResumeFailedException.class);
        verify(publisher, never()).publishEvent(any());
    }
}
```

（`pendingTask/definitionNamed/nodeOutputWith` 按前述同款 helper 补全；`atomicFlipDecision` 若是 Mapper 默认方法则按实际方法名 stub——实现前 `read_file` 该方法签名，不猜。）

- [ ] **Step 3: `WorkflowApprovalService` 改造（三处 resume 收口到私有方法）**

构造改为 4 参（保留 `@Lazy` setter 打破环，F11/装配表 #8），新增：

```java
    private final WorkflowInstanceMapper instanceMapper;
    private final WorkflowDefinitionMapper definitionMapper;
    private final ApplicationEventPublisher publisher;

    /**
     * resume 终态统一收口：只有跑到终点（interrupted()==false）才发 WorkflowCompletedEvent。
     * 多 interrupt 图 resume 后再中断属于「继续等人」，不是终态，绝不发事件。
     * terminalStatus 由判决决定——引擎与实例状态不区分通过/拒绝（reject 同样 resume 到 COMPLETED）。
     */
    private ApproveResult resumeAndPublish(WorkflowApprovalTask t, boolean decision, String reason) {
        WorkflowResult r = instanceService.resume(t.getInstanceId(), Map.of("approved", decision));
        if (!r.interrupted()) {
            publishCompleted(t.getInstanceId(), decision, reason, r);
        }
        return ApproveResult.ok(t.getInstanceId());
    }

    private void publishCompleted(Long instanceId, boolean decision, String reason, WorkflowResult r) {
        try {
            WorkflowInstance inst = instanceMapper.selectById(instanceId);
            if (inst == null) {
                return;
            }
            WorkflowDefinition def = definitionMapper.selectByGraphId(inst.getGraphId());
            String outputText = null;
            if (decision && r.output() instanceof com.alibaba.cloud.ai.graph.NodeOutput out) {
                outputText = out.state().value(com.company.rag.workflow.engine.WorkflowKeys.FINAL_OUTPUT)
                        .map(String::valueOf).orElse(null);
            }
            // 时延语义 = 实例创建 → 终态（跨审批等待的真实耗时）；createdAt 缺失时回落 0
            long latencyMs = inst.getCreatedAt() == null ? 0L
                    : Math.max(0L, java.time.Duration.between(inst.getCreatedAt(),
                            java.time.LocalDateTime.now()).toMillis());
            publisher.publishEvent(new WorkflowCompletedEvent(this, instanceId, inst.getGraphId(),
                    def != null ? def.getName() : null, inst.getTenantId(),
                    inst.getOriginSessionId(), inst.getOriginUserId(),
                    decision ? WorkflowCompletedEvent.TerminalStatus.COMPLETED
                            : WorkflowCompletedEvent.TerminalStatus.REJECTED,
                    outputText, reason, latencyMs));
        } catch (Exception e) {
            // 事件发布失败不能把审批事务带崩（审批已生效、resume 已成功）
            log.warn("[workflow-approval] 终态事件发布失败 | instanceId={} | err={}", instanceId, e.toString());
        }
    }
```

`approve:91` → `return resumeAndPublish(t, decision, null);`；`reject:116` → `return resumeAndPublish(t, false, reason);`；`resumeRetry:140` → `return resumeAndPublish(t, decision, null);`（三处 try/catch 补偿逻辑保持原位不动，只是把 `instanceService.resume(...)` 换成 `resumeAndPublish(...)`）。

同步 `WorkflowInfraIntegrationTest:116`：`new WorkflowApprovalService(taskMapper)` → 补 3 个 mock 参数（`mock(WorkflowInstanceMapper.class), mock(WorkflowDefinitionMapper.class), mock(ApplicationEventPublisher.class)`）。

- [ ] **Step 4: `SessionWorkflowResultListener`（web，AFTER_COMMIT + 失败仅 warn）**

```java
package com.company.rag.web.workflow;

import com.company.rag.common.event.WorkflowCompletedEvent;
import com.company.rag.rag.service.RagSessionService;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 审批终态 → 发起人会话回写。
 *
 * <p>AFTER_COMMIT：审批事务回滚不得留下「已完成」消息；发布点在 WorkflowApprovalService
 * 的 @Transactional 内，fallbackExecution=false 保证无事务上下文时不执行（防旁路路径双写时机错乱）。</p>
 * <p>回写失败只 warn：结果已在 workflow 侧落库，会话消息是尽力而为的 UX 补偿，
 * 绝不能把监听异常回灌成审批接口 500。</p>
 * <p>租户上下文：AFTER_COMMIT 仍在审批请求线程上执行，TenantContext 是审批人的（同租户），
 * RLS 可用；但 saveConversation 显式传 tenantId，不依赖 ThreadLocal 语义。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SessionWorkflowResultListener {

    private final RagSessionService ragSessionService;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = false)
    public void onWorkflowCompleted(WorkflowCompletedEvent event) {
        if (event.getOriginSessionId() == null || event.getTenantId() == null) {
            return;   // 非 Agent 发起（doc-publish-approval 等），静默跳过
        }
        try {
            String answer = event.getTerminalStatus() == WorkflowCompletedEvent.TerminalStatus.COMPLETED
                    ? "✅ 工作流「" + displayName(event) + "」已审批通过并执行完成。\n\n" + event.getOutputText()
                    : "❌ 工作流「" + displayName(event) + "」审批被拒绝。理由：" + event.getDecisionReason();
            ragSessionService.saveConversation(event.getTenantId(), event.getOriginSessionId(),
                    event.getOriginUserId(), "[系统通知] 工作流审批结果", answer,
                    "{\"workflowInstanceId\":" + event.getInstanceId() + "}",
                    0, 0, (int) Math.min(event.getLatencyMs(), Integer.MAX_VALUE));
            log.info("[workflow-callback] 审批结果已回写发起人会话 | instanceId={} | sessionId={}",
                    event.getInstanceId(), event.getOriginSessionId());
        } catch (Exception e) {
            log.warn("[workflow-callback] 回写会话失败（不影响审批结果） | instanceId={} | err={}",
                    event.getInstanceId(), e.toString());
        }
    }

    private static String displayName(WorkflowCompletedEvent event) {
        return event.getGraphName() != null ? event.getGraphName() : event.getGraphId();
    }
}
```

测试 `SessionWorkflowResultListenerTest`（纯单测直接调方法）：COMPLETED 回写含输出文本、REJECTED 回写含理由、`originSessionId==null` 跳过、`saveConversation` 抛异常不外泄。

- [ ] **Step 5: rag `WorkflowDefinitionRefresher`（接管原 `ReactAgentToolRefresher` 的失效职责；源文件已在 Task 9 删除）**

```java
package com.company.rag.rag.config;

import com.company.rag.agent.executor.TenantReactAgentProvider;
import com.company.rag.common.event.McpToolRegistryChangedEvent;
import com.company.rag.common.event.WorkflowDefinitionChangedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 工具集变更 → ReactAgent 实例失效（每租户实例化后，原 ReactAgentToolRefresher 的
 * 反射刷新通道退役：ReactAgent 构建期冻结工具快照，唯一可靠补偿是重建实例）。
 *
 * <p>两条链路：
 * ① 工作流定义变更 → 只失效该租户实例（事件自带 tenantId，监听线程无 TenantContext）；
 * ② MCP 工具表变更 → invalidateAll（共享工具变了，所有租户实例都过期），补偿被删监听器的职责。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WorkflowDefinitionRefresher {

    private final TenantReactAgentProvider tenantReactAgentProvider;

    @EventListener
    public void onWorkflowDefinitionChanged(WorkflowDefinitionChangedEvent event) {
        log.info("[rag-agent-refresh] 工作流定义变更，失效租户 Agent 实例 | tenantId={} | graphId={} | type={}",
                event.getTenantId(), event.getGraphId(), event.getChangeType());
        tenantReactAgentProvider.invalidate(event.getTenantId());
    }

    @EventListener
    public void onMcpToolRegistryChanged(McpToolRegistryChangedEvent event) {
        log.info("[rag-agent-refresh] MCP 工具表变更，全量失效租户 Agent 实例 | clientId={}", event.getClientId());
        tenantReactAgentProvider.invalidateAll();
    }
}
```

```bash
cd /d/tmp/CompanyRag && grep -rn "ReactAgentToolRefresher" --include=*.java .   # 预期无输出（Task 9 已删源文件）
```

- [ ] **Step 6: 窄验证（workflow 审批测试 + web 监听器测试 + rag 编译）**

```bash
cd /d/tmp/CompanyRag && mvn -o -am -pl company-rag-workflow test -Dtest=WorkflowApprovalServiceResumeEventTest -Dsurefire.failIfNoSpecifiedTests=false
mvn -o -pl company-rag-web -am test -Dtest='SessionWorkflowResultListenerTest,WorkflowApprovalServiceResumeEventTest' -Dsurefire.failIfNoSpecifiedTests=false
```
Expected: 全绿（第二条同时覆盖 rag 主代码编译——web -am 链上编译 rag，确认删 Refresher 无残留引用）。

- [ ] **Step 7: 提交**

```bash
cd /d/tmp/CompanyRag && git add -A && git commit -m "feat: 审批终态事件回写发起人会话 + 定义/MCP变更失效租户Agent（删反射刷新通道）"
```

---

## Task 13: `WorkflowDefinitionController` + 配置项

**Files:**
- Create: `company-rag-web/src/main/java/com/company/rag/web/controller/WorkflowDefinitionController.java`
- Modify: `company-rag-bootstrap/src/main/resources/application.yml`
- Test: `company-rag-web/src/test/java/com/company/rag/web/controller/WorkflowDefinitionControllerTest.java`

- [ ] **Step 1: Controller（先例 `ToolApprovalController`：`R<T>` + `X-Tenant-Id` 头 fail-fast + `@PreAuthorize`）**

```java
package com.company.rag.web.controller;

import com.company.rag.common.exception.BizException;
import com.company.rag.common.model.R;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.service.WorkflowDefinitionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 工作流定义 CRUD + 启停（租户管理面，不碰执行链路）。
 * 租户 ID 仅取请求头 X-Tenant-Id 并写入 TenantContext（铁律，同 ToolApprovalController），
 * Service 层从 TenantContext 读取，避免双通道不一致。
 */
@Slf4j
@RestController
@RequestMapping("/api/workflow/definitions")
@RequiredArgsConstructor
public class WorkflowDefinitionController {

    private final WorkflowDefinitionService definitionService;

    @PostMapping
    @PreAuthorize("isAuthenticated()")
    public R<WorkflowDefinition> create(@RequestHeader(value = "X-Tenant-Id", required = false) Long headerTenantId,
                                        @RequestBody WorkflowDefinition dto) {
        try (var ignored = TenantContext.bindForRequest(headerTenantId)) {   // 见下方注：若项目无此工具方法则手动 set/clear
            return R.ok(definitionService.create(dto));
        }
    }

    // GET  /api/workflow/definitions?page=&size=          列表（分页）
    // GET  /api/workflow/definitions/{graphId}            详情（不存在 → R.fail(404,...)）
    // PUT  /api/workflow/definitions/{graphId}            更新（graphId 路径为准，body 内 graphId 忽略）
    // POST /api/workflow/definitions/{graphId}/toggle     启停
    // DELETE /api/workflow/definitions/{graphId}          删除
    // 全部同款 try/finally：set TenantContext → 调 service → finally clear
    // BizException 由 GlobalExceptionHandler 统一转 R.fail，Controller 不自行 catch
}
```

> **实现前必查**：`grep -rn "TenantInterceptor\|addInterceptors" company-rag-tenant company-rag-web --include=*.java -l`。若 `TenantInterceptor` 已对 `/api/**` 统一注入 TenantContext（先例 ToolApprovalController 就没有手动 set），则 Controller **不需要**任何 bind/clear，直接调 service 即可——以实测为准，二选一，不留两套。

- [ ] **Step 2: `application.yml` 追加（`app:` 段内与 approval 配置同级）**

```yaml
  workflow:
    # http 节点目标 host 白名单（逗号分隔；空 = 拒绝一切 HTTP 节点，fail-closed）
    http-allowed-hosts: ${WORKFLOW_HTTP_ALLOWED_HOSTS:}
```

`rag.agent` 缓存上限放在 `app:` 之外独立顶层键时注意 yml 现有结构——按 Task 9 的 `@Value("${rag.agent.tenant-cache.max-entries:64}")`，在文件顶层追加：

```yaml
rag:
  agent:
    tenant-cache:
      max-entries: 64
```

- [ ] **Step 3: Controller 测试（Mockito standalone，不拉 Spring 上下文）**

`WorkflowDefinitionControllerTest`：mock service——create 成功返回 `R.code==200`、service 抛 `BizException(409,...)` 时异常原样上抛（GlobalExceptionHandler 职责，不在 Controller 测）；断言 service 收到的 DTO 透传无损。

- [ ] **Step 4: 验证 + 提交**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-web -am test -Dtest=WorkflowDefinitionControllerTest -Dsurefire.failIfNoSpecifiedTests=false
git add company-rag-web company-rag-bootstrap && git commit -m "feat(web): 工作流定义 CRUD/启停 REST 接口与 http 白名单、Agent 缓存配置项"
```

---

## Task 14: 集成测试 + 全局窄验证收口

> 三个 IT 全部 `@IntegrationTest`（默认排除，需 Docker PG + `-Dgroups=integration-test` 手动跑，本计划只保证**编译通过**）；收口验证只跑单测 + 依赖门禁。

**Files:**
- Create: `company-rag-workflow/src/test/java/com/company/rag/workflow/integration/WorkflowDefinitionDdlIT.java`
- Create: `company-rag-workflow/src/test/java/com/company/rag/workflow/integration/JsonGraphWorkflowIT.java`
- Create: `company-rag-web/src/test/java/com/company/rag/web/workflow/TenantAgentIsolationIT.java`

- [ ] **Step 1: `WorkflowDefinitionDdlIT`（仿 `WorkflowInfraIntegrationTest` 的 Testcontainers/本地 PG 装配风格，实现前 read_file 该 IT 头部 60 行照抄基建）**

覆盖断言：
1. `WorkflowDdl.build("tenant_it1")` 经 runner 执行后 `workflow_definition` 存在、唯一索引存在、`workflow_instance.origin_session_id` 列存在；
2. RLS 生效：以 `company_rag_app` 身份 set app.tenant_id=1 插入后，切 tenant_id=2 查询不可见；
3. 重复执行 DDL 幂等（两次无异常）；
4. `ADD COLUMN IF NOT EXISTS` 对存量表补列成功（先建旧结构实例表再跑新 DDL）。

- [ ] **Step 2: `JsonGraphWorkflowIT`（端到端：DSL 定义 → 启动 → 中断 → 审批 → 事件）**

用真实 `WorkflowGraphRegistry` + H2 不适用的 PG saver（照抄 `WorkflowInfraIntegrationTest` 的 datasource 装配）。链路：注册含 `interrupt`+`condition` 的 DSL 定义（直接 `registry.register(compiler.compile(...))` 绕过 DB）→ `start` 返回 `interrupted()` → 断言审批任务已建、`approverRoleOf` 返回 DSL 声明角色 → `approve` → 断言 resume 到终点、`WorkflowCompletedEvent` 被 `@RecordApplicationEvents`（或注册捕获 listener）捕获且 `terminalStatus=COMPLETED`、`outputText` 等于 end 节点 `outputVariable` 指向值；拒绝分支断言 `REJECTED` 且副作用分支未执行（condition 按 `approved` 分流）。

- [ ] **Step 3: `TenantAgentIsolationIT`（泄漏红线，spec 验收 #1/#10）**

`@SpringBootTest`（dev profile）：租户 A 经 `WorkflowDefinitionService.create` + toggle 启用 `wf-a`；租户 B 构建 Agent。断言：
1. B 的 `agentFor(B)` 构建过程中 `WorkflowToolSource.toolsForCurrentTenant()` 不含 `wf-a`（切 TenantContext 直接调 source 断言）；
2. **`registry.hasTool("wf-a") == false`**（F2 红线的机器化表达）；
3. A 的定义 toggle DISABLED 后事件驱动 `invalidate(A)`，重建后的 A 实例不再含 `wf-a`。

- [ ] **Step 4: IT 编译验证（不运行）**

```bash
cd /d/tmp/CompanyRag && mvn -o -pl company-rag-workflow -am test-compile && mvn -o -pl company-rag-web -am test-compile
```
Expected: BUILD SUCCESS（IT 运行需 Docker PG，按项目惯例由开发者本地 `-Dgroups=integration-test` 手动执行，见 `.gientech/docs` 验证协议）。

- [ ] **Step 5: 全局收口验证（全部窄命令，逐条真实退出码）**

```bash
cd /d/tmp/CompanyRag
scripts/check-module-deps.sh                                                    # 依赖方向红线 R1
mvn -o -am -pl company-rag-common test -Dtest='WorkflowDdlTest' -Dsurefire.failIfNoSpecifiedTests=false
mvn -o -am -pl company-rag-workflow test                                        # DSL 全量 + 审批事件 + 既有回归
mvn -o -am -pl company-rag-agent test                                           # TenantAgentCache + executor 改造后全量
mvn -o -pl company-rag-rag -am test -Dtest='AggregatedToolCallbackProvider*Test' -Dsurefire.failIfNoSpecifiedTests=false
mvn -o -pl company-rag-web -am test -Dtest='WorkflowTool*Test,WorkflowDefinitionControllerTest,SessionWorkflowResultListenerTest,DocPublish*Test' -Dsurefire.failIfNoSpecifiedTests=false
```
Expected: 6 条全部 exit 0。任何一条失败 → 修复后**只重跑失败的那条**。

- [ ] **Step 6: 最终提交**

```bash
cd /d/tmp/CompanyRag && git add -A && git commit -m "test: 工作流 DSL/DDL/租户隔离集成测试与第一期收口"
```

---

## 风险点与说明（数据库 / 权限 / 安全）

1. **DDL 部署风险（数据库）**：Flyway 已 exclude，production 非属主启动时自动 runner 降级 warn，**结构不会落地**——必须 DBA superuser 执行 `sql/migrations/V7__workflow_definition.sql` 并登记 `deploy-log.md`，否则定义 CRUD 直接 `relation does not exist`。存量租户补列只能 `ADD COLUMN IF NOT EXISTS`（`CREATE TABLE IF NOT EXISTS` 对存量表是 no-op）。
2. **RLS 与权限**：`workflow_definition` 与既有两表同构（ENABLE+FORCE+policy+GRANT 四件套），FORCE 防表属主绕过；Mapper SQL 一律不写 tenant_id 条件也不写 schema 前缀，隔离完全交给 RLS + search_path 双层；租户越权读定义的唯一通道是 `graph_id` 撞内置名，已由保存期 `hasDef()` 拒绝。
3. **DSL 即用户输入（安全）**：condition 表达式经自建受限 `EvaluationContext`——`TypeLocator.NILL` 禁 `T(...)`、空构造器列表禁 `new`、无 bean resolver 禁 `@beanRef`，仅放行只读属性与实例方法；http 节点 host 白名单 fail-closed（空值拒绝一切）；`WorkflowTool` 非 Bean + `ToolNodeHandler` 只查 `AgentToolRegistry` 双保险防套娃调用他租户工具。
4. **跨租户泄漏（权限级）**：泄漏面只有两个——`AgentToolRegistry` 自动收集（靠非 Bean 约束 + `TenantAgentIsolationIT` 断言 `hasTool==false` 机器拦截）与 `WorkflowGraphRegistry.defs` 全局命名空间（DSL 定义只进 `tenantDefs`，`defs` 仅 Java 内置图）。
5. **审计语义变更**：`actionType` 从 `"MCP_TOOL"` 改为 `"AGENT_TOOL"`——若下游报表按旧值过滤需同步；历史行不回刷（detail 的 source 字段可区分新旧路径）。
6. **行为兼容**：`doc-publish-approval` 无 origin 会话 → 事件监听器静默跳过，链路零变化；`resumeRetry` 显式 decision 语义不变；`getAndCompileGraph()` 流式入口与【线程模型约束，勿改】注释原样保留。

---

## 自审清单（计划完成度对照 spec v1.6）

- [x] 第一期范围全部落任务：定义表/DSL 编译/CRUD 启停/每租户 Agent/工具暴露/审批回写/审计补齐（spec §1.3 排除项均未实现：无画布、无版本状态机、无 SSE 进度、无失败重试、无并行节点、无平台共享定义）
- [x] §3.2.1 `input` 整体挂载（Task 11）；§3.2.2 `__final_output__` 唯一出口（Task 6 EndNodeHandler + Task 11 WorkflowTool）
- [x] §3.3 handle→target 路由全链（Task 5 ConditionalEdge 语义、Task 6 route 输出、Task 7 编译、Task 4 handle 集合校验）
- [x] §3.3.3 resolveValue 保类型 + SpEL 受限上下文（Task 3 决定性测试 + Task 6 F18 实现）
- [x] §3.4 校验清单 10 项全落 `GraphSpecValidatorTest`（Task 4）
- [x] §4 每租户 ReactAgent、TenantToolSource 链路、Refresher 退役（Task 9/10/12）
- [x] §5 事件、AFTER_COMMIT、再中断不发事件、terminalStatus 由判决决定（Task 12）
- [x] §6 DDL 三处同步 + V7 + deploy-log + 计数守卫（Task 2）
- [x] §7 测试清单 15 单测 + 3 IT 全覆盖，验证命令逐条窄化（含 `-Dsurefire.failIfNoSpecifiedTests=false`）
- [x] 依赖方向：workflow 不依赖 rag/agent（handler SPI）、rag/web 经事件与 SPI 解耦、`check-module-deps.sh` 白名单零放宽
- [x] 无 TBD/TODO/占位实现；所有「实现前必查/实测」点均给出 grep 命令与两种落法

