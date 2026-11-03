---
title: "CompanyRag Agent 可选工作流第一期实施"
tags: []
confirmed_by_user: false
---

## What happened

在 `feat/agent-selectable-workflow` 分支上按 `docs/superpowers/plans/2026-10-27-agent-selectable-workflow.md`（spec v1.6）逐 Task 实施，采用「派实现子代理 + 主控复核 diff/测试/提交」的方式。已完成 Task 0–13 并分别提交（最新 `e90a728` Task 13 定义 CRUD REST + http 白名单 + Agent 缓存配置项；`d5e9d6b` Task 12 审批终态事件回写会话 + 定义/MCP 变更失效租户 Agent；`f3558d6` Task 11 WorkflowTool/WorkflowToolSource 按租户暴露）。

正在收口 Task 14（三个集成测试 IT）。`WorkflowDefinitionDdlIT`（4 测试，真 PG + 自建 `company_rag_app` 角色做 RLS 行为验证）与 `JsonGraphWorkflowIT`（4 测试，手写两份 DSL：单门 + 双门，手写事件收集 publisher）由子代理产出；`TenantAgentIsolationIT` 因连续两个子代理异常（一次工具参数流中断、一次空响应）由主控自己写。

## Next step

跑完全局收口剩余 3 条窄验证（workflow 全量、agent 全量、rag/web 定向），然后提交 Task 14，再派最终 code reviewer，最后走 finishing-a-development-branch。

## Critical context

- 租户隔离红线：`WorkflowTool` 刻意不加 `@Component`，否则被 `AgentToolRegistry` 的 `List<AgentTool>` 构造注入全局收集，对所有租户泄漏。`TenantAgentIsolationIT` 用 `assertFalse(WorkflowTool.class.isAnnotationPresent(Component.class))` + `assertFalse(registry.hasTool("wf-a"))` 把这条红线固化。
- workflow 侧 IT 用裸 `@Tag("integration-test")` 而非 `@com.company.rag.common.IntegrationTest`（后者带 `@SpringBootTest`，在 workflow 模块会拉起整个上下文）；`TenantAgentIsolationIT` 用 `@SpringBootTest(classes = 内部 TestApp.class)` 自建最小上下文，不依赖 Docker，已实测 4/4 全绿。
- `AgentToolRegistry` 有 `@Autowired private AuditLogService auditLogService` 字段注入，最小上下文必须提供该 mock bean，否则上下文起不来。
- 根 pom surefire 用 `<excludedGroups>${excludedGroups}</excludedGroups>`，所以手动跑 IT 要 `-DexcludedGroups=`（不是 `-Dgroups=integration-test`）。
- 窄验证 Maven 命令必须带 `-am`，否则用本地仓库旧快照报「找不到符号」；配合 `-Dtest` 时要加 `-Dsurefire.failIfNoSpecifiedTests=false`。

## Decisions

- 三个 IT 本期只要求编译通过；但 `TenantAgentIsolationIT` 不依赖外部中间件，故实际跑通作为常跑闸。
- DDL IT 的 RLS 采用「真角色行为验证」（建 `company_rag_app` 角色 + grant + 切 `app.tenant_id` 验证不可见），而非只查 `pg_policies`，因为 superuser 会绕过 RLS 使断言失真。

## Diff / result

工作区新增 3 个未跟踪 IT 文件；`mvn -o -pl company-rag-workflow -am test-compile` 与 `-pl company-rag-web -am test-compile` 均 BUILD SUCCESS；默认 `mvn test` 对三个 IT 均 Tests run: 0（tag 排除生效）。收口已完成 2/6：`check-module-deps.sh` exit 0；`WorkflowDdlTest` 9 全绿。
