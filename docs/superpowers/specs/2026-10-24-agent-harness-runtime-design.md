# Agent 调用链路 Harness 运行时整合 — 设计文档

- 日期：2026-10-24
- 状态：已确认（用户逐段批准）
- 范围：一期覆盖 Tool 链路 + Skill 链路；Workflow 链路二期实现（本期仅预留接口）

## 1. 背景与目标

`.gientech/harness/` 下的 4 份规范文档（boundaries / conventions / api-contracts / iron-rules）目前只是"人读的 Markdown"，与项目运行时完全脱钩：CompanyRag Agent（ReactAgent + agent_skills 技能 + MCP 工具 + workflow 模块）在调用工具、技能、工作流时，任何一条铁律都不会被检查。

**目标**：把 harness 铁律变成机器可读规则 + 统一守卫内核，在 Agent 的调用链路上强制执行，分级处置——安全类规则硬拦截（BLOCK），规范类规则软告警（WARN）。同时让规则表与 iron-rules.md 保持同源映射，防止文档漂移。

**非目标**：
- 不做构建期/启动期规则的运行化（R1 依赖方向、R3 熔断配置、R6 向量维度、R7 分层属 ArchUnit / 启动自检范畴，本设计只在 iron-rules.md 标注各规则的执行层归属）。
- 不做规则热更新（YAGNI，改动随发版生效）。
- 不引入外部策略引擎（SpEL / OPA sidecar 对 10 条规则是过度设计）。
- 不改动 ExecuteTool 现有安全模型（命令白名单、无 Shell、canonical 路径校验保留为硬编码底座）。

## 2. 总体架构

```
.gientech/harness/harness-rules.yml     ← 机器可读规则表（单一事实源）
company-rag-common/harness/             ← 守卫内核（纯 POJO + 接口，零模块依赖，不违反 R1）
    HarnessRule / RuleRegistry / HarnessGuard / GuardVerdict / HarnessViolationReporter(接口)
company-rag-rag/                        ← Tool 链路挂接（AggregatedToolCallbackProvider.doCall 前置守卫）
company-rag-agent/                      ← Skill 链路挂接（ExecuteTool 白名单校验后、进程启动前守卫）
company-rag-bootstrap/                  ← 装配 + 规则文件加载 + 指标/审计 Reporter 实现
```

依赖方向不变：common 不依赖任何模块；rag / agent 依赖 common；bootstrap 依赖全部。符合 R1、R7。

### 2.1 规则模型（harness-rules.yml）

每条规则对应 iron-rules.md 的一条铁律，YAML 只做"规则 → 检查器 → 参数 → 处置"的编排：

```yaml
rules:
  - id: R2-tenant-required        # 对应 iron-rules R2
    applies-to: [TOOL, SKILL]     # 二期扩展 WORKFLOW
    mode: BLOCK                   # BLOCK=硬拦截 / WARN=软告警
    check: TENANT_CONTEXT_PRESENT # 内置检查器类型，Java 侧注册实现
  - id: R9-log-sanitize
    applies-to: [TOOL]
    mode: WARN
    check: SENSITIVE_PATTERN      # 参数/结果中出现敏感模式
    params: { patterns: ["sk-[A-Za-z0-9]+", "(?i)password\\s*="] }
```

- **检查器是内置策略枚举**（Java 类实现 `HarnessChecker` 接口并以枚举名注册），不引入脚本引擎。新增检查器 = 加一个 Java 类 + 一行 YAML。
- iron-rules.md 保持人读版，每条规则标题带规则 ID 前缀，与 YAML 一一对应；一致性由 `HarnessDocConsistencyTest` 单测断言（见 §9）。

### 2.2 守卫内核（common）

- `HarnessGuard.evaluate(GuardContext)` → `GuardVerdict`：PASS / BLOCK(reason) / WARN(findings)。
- `GuardContext`：`{invocationType(TOOL/SKILL/WORKFLOW), targetName, params, tenantSnapshot}`——三条链路共用同一评估入口。
- BLOCK 时守卫内核内部完成 审计落库 + 指标上报（经 `HarnessViolationReporter` 接口，bootstrap 提供实现），调用方只处理 verdict。
- 规则按声明顺序评估；命中 BLOCK 立即短路返回，不再评估后续规则。

## 3. Tool 链路挂接（一期）

挂接点：`AggregatedToolCallbackProvider.createToolCallback()` 内的 `doCall()`（company-rag-rag/src/main/java/com/company/rag/rag/config/AggregatedToolCallbackProvider.java）。

```
doCall() 时序：租户快照 apply → 【HarnessGuard.evaluate(TOOL, toolName, params)】→ 审批门 → agentTool.execute()
                                     │
                        BLOCK → 直接 return 结构化拒绝文本（不执行工具）
                        WARN  → 记审计+指标，继续执行
```

- 守卫放在**租户快照恢复之后**（检查器能读到已 apply 的 TenantContext）、**审批门之前**（违规调用不产生 PENDING 审批单污染审批中心）。
- 参数复用 `doCall` 中已解析的 `Map<String, Object> params`，不重复解析。
- **BLOCK 回喂 LLM**：沿用该文件"工具结果字符串即反馈"的既有约定（审批门拦截同款机制）。统一格式：
  `harness 规则拦截：[R2-tenant-required] 当前调用缺少租户上下文，工具未执行。请补充租户信息后重试或告知用户。`
  ReactAgent 将其作为普通工具结果读取，可自修正。

## 4. Skill 链路挂接（一期）

挂接点：`ExecuteTool`（company-rag-agent/src/main/java/com/company/rag/agent/tool/ExecuteTool.java）。

- ExecuteTool 现有安全模型（命令白名单、无 Shell、脚本目录 canonical 校验）保留不动，作为硬编码底座；HarnessGuard 在其**之后**、`ProcessBuilder.start()` 之前追加规则校验：`HarnessGuard.evaluate(SKILL, skillName, params)`。
- **技能身份识别**：命令首参即 `agent_skills/<skill>/scripts/xxx.py` 路径，从路径解析出 skill 名作为 targetName。
- **SKILL.md frontmatter 可选 `harness:` 声明**（如 `allowed-paths`、`network: true/false`），由检查器消费；**未声明不 BLOCK**（向后兼容存量 8 个技能），仅 WARN 提示未声明元数据。
- BLOCK 时以工具结果字符串回喂（与 Tool 链路机制天然一致，ExecuteTool 的调用方就是 ReactAgent）。

## 5. Workflow 链路（二期，本期只留接口）

`NodeAction.asAsync()` 是 default 方法，二期在 `WorkflowGraphRegistry` 注册处包装节点即可复用同一 `HarnessGuard`；规则表加 `applies-to: [WORKFLOW]` 即生效，守卫内核零改动。本期不实现。

## 6. 首期规则清单（harness-rules.yml 初始 5 条）

| 规则 ID | 检查器 | 链路 | mode | 说明 |
|---|---|---|---|---|
| R2-tenant-required | TENANT_CONTEXT_PRESENT | TOOL, SKILL | BLOCK | 执行线程无租户上下文即拦截 |
| R5-sensitive-arg | SENSITIVE_PATTERN | TOOL, SKILL | BLOCK | 参数含 sk-、password= 等模式即拦截 |
| R8-arg-size | ARG_SIZE_LIMIT | TOOL | BLOCK | 单参数序列化后超过阈值即拦截（阈值经 params 配置，初始 1MB） |
| R9-log-sanitize | SENSITIVE_PATTERN | TOOL, SKILL | WARN | 审计 detail 生成前扫描，命中敏感模式则 WARN 并对 detail 脱敏后落库 |
| skill-meta-declared | SKILL_META_PRESENT | SKILL | WARN | 技能未声明 harness 元数据提示 |

R1/R3/R6/R7 明确不在运行链路内；R4/R10 由守卫层自动满足（统一 verdict 结构 + 自动指标上报）。iron-rules.md 补一段"各规则执行层归属"说明（构建期 / 启动期 / 运行期）。

## 7. 错误处理与降级

| 场景 | 处置 |
|---|---|
| 规则文件缺失 / YAML 解析失败 / 未知 check 类型 / 未知 applies-to 值 | 启动即失败（fail-fast），`RuleRegistry` 在 bootstrap 装配时加载校验，抛 `IllegalStateException` 阻断启动，绝不静默降级为"无规则运行" |
| BLOCK 类检查器自身抛异常 | 视为违规（fail-closed，安全规则宁可误拦） |
| WARN 类检查器自身抛异常 | 只记 ERROR 日志放行（fail-open，不因观测逻辑打断业务） |
| 审计 / 指标上报失败 | 与守卫结论解耦，沿用 `AuditLogService` 现有语义（REQUIRES_NEW、失败仅 log 不抛） |
| 规则热更新 | 不做；`RuleRegistry` 预留 `reload()` 方法但不接定时任务 |

## 8. 可观测性

- **指标**：`harness_violation_total{rule, target, mode}`（Micrometer Counter，基建已有），BLOCK 与 WARN 都计数，mode 标签区分。顺带满足 R10。
- **审计**：BLOCK 必落 `AuditLogService.recordAsync()`，actionType=`HARNESS_VIOLATION`，detail 含规则 ID + 目标名 + 原因；**不含敏感参数值**（遵守 R9，detail 只存参数名列表与截断哈希）。
- **日志**：BLOCK 打 WARN 级、WARN 违规打 INFO 级，均用 `{}` 占位符并带租户 ID。

## 9. 测试策略（JUnit 5 + Mockito，各模块自有 test 目录）

| 测试类 | 模块 | 覆盖场景（正常 / 边界 / 异常） |
|---|---|---|
| `RuleRegistryTest` | common | 正常解析 YAML；文件缺失 fail-fast；未知 check 类型报错 |
| `HarnessGuardTest` | common | PASS；BLOCK 短路后续规则；WARN 聚合多 findings；检查器异常按 mode 分级处置 |
| `AggregatedToolCallbackProviderHarnessTest` | rag | BLOCK 时工具不执行且返回文本含规则 ID；WARN 时工具正常执行 |
| `ExecuteToolHarnessTest` | agent | 白名单通过后被 harness 拦截；SKILL.md 无 harness 声明只 WARN |
| `HarnessDocConsistencyTest` | common | 以 `R<n>-` 开头的 YAML 规则 ID 必须能映射到 iron-rules.md 的 `### R<n>:` 标题；无 R 前缀的派生规则（如 skill-meta-declared）必须登记在 iron-rules.md 新增的"运行期派生规则"小节，两侧集合相等，防文档漂移 |

## 10. 验收标准

1. 无租户上下文调用工具被拦截，LLM 收到含规则 ID 的拒绝文本，工具未执行。
2. 违规指标可在 `/actuator/prometheus` 查到 `harness_violation_total`。
3. BLOCK 事件落审计表（actionType=HARNESS_VIOLATION）。
4. §9 全部单测通过。
5. 存量 8 个技能不声明 harness 元数据仍可正常执行（仅 WARN）。
6. 规则文件被破坏（删文件 / 改坏 YAML）时应用启动失败并给出明确报错。

## 11. 风险点说明（数据库 / 权限 / 安全）

- **审计表写入**：BLOCK 审计走既有 `AuditLogService`（REQUIRES_NEW），不新增表、不改 schema；风险为审计量增大，已由 recordAsync 有界队列 + 背压丢弃兜底。
- **租户隔离**：TENANT_CONTEXT_PRESENT 检查器只读取 `TenantContext`，不写；跨线程快照传播沿用 `TenantContextSnapshot` 既有机制，不新增传播路径。
- **安全**：SENSITIVE_PATTERN 的 patterns 来自受版本控制的 YAML（非用户输入），正则由开发维护，无反射式注入面；BLOCK 返回文本只含规则 ID 与原因短语，不回显参数值，避免经 LLM 泄露敏感入参。
- **误拦风险**：R5 为 BLOCK，存在合法参数命中敏感词的可能；缓解：规则 ID 化 + 首周观察 WARN-only 灰度可选（部署时把 mode 临时改 WARN 即可，无需改代码）。
