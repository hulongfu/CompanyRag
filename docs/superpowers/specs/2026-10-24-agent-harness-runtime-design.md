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
    HarnessRule / RuleRegistry / HarnessGuard / GuardVerdict / HarnessViolationReporter(接口) / SensitiveDataRedactor
company-rag-rag/                        ← Tool 链路挂接（AggregatedToolCallbackProvider.doCall 前置守卫）
company-rag-agent/                      ← Skill 链路挂接（ExecuteTool 白名单校验后、进程启动前守卫）
company-rag-bootstrap/                  ← 装配 + 规则文件加载 + 指标/审计 Reporter 实现
```

依赖方向不变：common 不依赖任何模块；rag / agent 依赖 common；bootstrap 依赖全部。符合 R1、R7。

### 2.1 规则模型（harness-rules.yml）

规则 ID 以 `R<n>-` 开头的条目对应 iron-rules.md 的一条铁律，另有少量运行期派生规则（无 R 前缀）登记在 iron-rules.md 的"运行期派生规则"小节。YAML 只做"规则 → 检查器 → 参数 → 处置"的编排：

```yaml
rules:
  - id: R2-tenant-required        # 对应 iron-rules R2
    applies-to: [TOOL, SKILL]     # 二期扩展 WORKFLOW
    mode: BLOCK                   # BLOCK=硬拦截 / WARN=软告警
    check: TENANT_CONTEXT_PRESENT # 内置检查器类型，Java 侧注册实现
  - id: R5-sensitive-arg          # 对应 iron-rules R5
    applies-to: [TOOL, SKILL]
    mode: BLOCK
    check: SENSITIVE_ARG_PATTERN  # 仅用于"入参谓词判定"，与日志脱敏不是同一实现
    params: { patterns: ["sk-[A-Za-z0-9]+", "(?i)password\\s*="] }
```

- **检查器是内置策略枚举**（Java 类实现 `HarnessChecker` 接口并以枚举名注册），不引入脚本引擎。新增检查器 = 加一个 Java 类 + 一行 YAML。
- **检查器命名即语义边界**：`*_PATTERN` 类检查器一律是**谓词**（返回命中/未命中，用于拦截判定）；任何"改写内容"的需求（如落库前脱敏）**不得**建模为规则检查器，必须实现为链路上的必经步骤（见 §2.3）。避免同一枚举名掩盖"判定"与"变换"两种语义。
- iron-rules.md 保持人读版，每条规则标题带规则 ID 前缀，与 YAML 一一对应；一致性由 `HarnessDocConsistencyTest` 单测断言（见 §9）。

### 2.2 守卫内核（common）

- `HarnessGuard.evaluate(GuardContext)` → `GuardVerdict`：`PASS` / `BLOCK(blockFindings, warnFindings)` / `WARN(warnFindings)`。BLOCK 携带**全部** BLOCK findings（不只首个），供 §3 聚合回喂与审计使用。
- `GuardContext`：`{invocationType(TOOL/SKILL/WORKFLOW), targetName, params, tenantSnapshot}`——三条链路共用同一评估入口。
- 违规的上报由守卫内核统一完成（经 `HarnessViolationReporter` 接口，bootstrap 提供实现）：BLOCK 与 WARN 都上报指标，BLOCK 额外落审计；调用方只处理 verdict。
- **全量评估 + 结论聚合，不短路**：命中 BLOCK 违规后**继续评估剩余规则**，最后聚合出结论（存在任一 BLOCK 违规 → BLOCK，否则有 WARN findings → WARN，否则 PASS）。理由：短路会让排在 BLOCK 之后的 WARN 规则完全不被评估，同一规则集调整声明顺序就少一批观测数据，且回喂 LLM 的拦截原因也会随顺序漂移。首期仅个位数规则，全量评估的结论确定性收益明确；执行开销由下一条的检查器设界控制，而非由短路控制。
- **评估顺序与结论无关，但仍固定化以便日志可复现**：按 `检查器成本档（规模类廉价检查先跑）→ mode（BLOCK 先于 WARN）→ 规则 id 字典序` 排序后评估。不引入 `priority` 数字属性、也**不引入规则间互斥/依赖声明**（如"R8 命中则跳过 R5"）——首期仅个位数规则，依赖图机制属提前复杂化，且会让被跳过规则的违规永远无法反馈给 Agent（与 §3 的聚合回喂目标冲突）。
- **检查器自身成本有界（替代规则间短路）**：全量评估不对攻击者可控的入参做无界扫描。
  - 所有 `*_PATTERN` 类检查器对**单个参数值只扫描前 64KB**（常量 `MAX_SCANNED_BYTES_PER_ARG = 64 * 1024`，与 ExecuteTool 既有 `MAX_DIAG_READ_BYTES` 对齐），超出部分不参与匹配。
    **盲区可观测**：因截断导致尾部未扫描时，检查器输出一条 INFO 观测日志（`入参体积超过扫描上限，尾部未参与敏感词扫描`，带参数名与长度，不带参数值）。动机：R8 阈值为 1MB，64KB~1MB 区间的大参数存在敏感词盲区，需给运维留一条可用于识别绕过尝试的线索。该日志仅为观测，不改变判定结果。
  - 每个检查器单次评估产出**每参数至多 1 条 finding**，记录命中次数而非逐次列举，从源头封顶 findings 规模。
  - 理由：真正的风险不是"多跑一次正则"的毫秒开销，而是对最大 1MB 的攻击者可控入参跑正则带来的 **CPU 放大 / ReDoS 攻击面**。R8 只是事后判定超限，并不能阻止正则真的去扫那 1MB，因此必须由检查器自身设界。
- **BLOCK 回喂 LLM 的原因**聚合全部命中的 BLOCK 违规（见 §3），BLOCK/WARN 全部 findings 一并写入审计 detail（截断规则见 §8）。
- **成本档位的维护约定**：`检查器成本档` 目前由检查器实现类自带声明（Java 侧常量），不写进 YAML——首期个位数规则，人工分配成本可控。**二期若规则扩展到数十条**，再改为 YAML 显式标注 `cost_tier: LOW/MEDIUM/HIGH`，由 `RuleRegistry` 校验档位合法性，以避免依赖开发者记忆导致档位隐式退化。本期不引入该字段。

### 2.3 敏感信息脱敏（非规则，链路必经步骤）

R9 的落库脱敏**不进规则表**，而是实现为 `SensitiveDataRedactor`，由 `HarnessViolationReporter` 在构造审计 detail / 日志文案时**无条件调用**，不可经 YAML 关闭或降级：

- 它是变换（输入原文 → 输出脱敏文），不是谓词，因此不适用 BLOCK/WARN 语义；没有"放行原文"这条分支。
- **脱敏自身抛异常时**：把整个待写入字段替换为固定串 `[REDACTED]`（不可逆粗粒度遮掩），并记 ERROR 日志。绝不因脱敏失败而落库原文——这是与规则检查器 fail-open 策略的本质区别。
- 规则表因此不含 R9 条目；iron-rules.md 的"各规则执行层归属"小节把 R9 标注为"运行期·Reporter 无条件脱敏（非可配置规则）"。

## 3. Tool 链路挂接（一期）

挂接点：`AggregatedToolCallbackProvider.createToolCallback()` 内的 `doCall()`（company-rag-rag/src/main/java/com/company/rag/rag/config/AggregatedToolCallbackProvider.java）。

```
doCall() 时序：租户快照 apply → 【HarnessGuard.evaluate(TOOL, toolName, params)】→ 审批门 → agentTool.execute()
                                     │
                        BLOCK → 直接 return 结构化拒绝文本（不执行工具）
                        WARN  → 记指标，继续执行
```

- 守卫放在**租户快照恢复之后**（检查器能读到已 apply 的 TenantContext）、**审批门之前**（违规调用不产生 PENDING 审批单污染审批中心）。
- 参数复用 `doCall` 中已解析的 `Map<String, Object> params`，不重复解析。
- **BLOCK 回喂 LLM（聚合全部 BLOCK 违规）**：沿用该文件"工具结果字符串即反馈"的既有约定（审批门拦截同款机制）。**固定模板渲染**——每条 BLOCK 违规渲染为 `[规则ID] 内置原因短语`，多条目以 `；` 连接，**禁止拼接任何入参内容**：
  `harness 规则拦截：[R2-tenant-required] 当前调用缺少租户上下文；[R5-sensitive-arg] 入参含敏感特征。工具未执行。请全部修正后重试或告知用户。`
  聚合动机：若只报首个违规，Agent 修正租户后重试会再次被 R5 拦下，多轮无效重试的 Token/延迟成本高于"文本略长"的代价，且 findings 本已在 verdict 中，零额外计算。
  **条目上限**：最多渲染前 3 条 BLOCK 违规，超出追加 `（另有 N 项违规）`，防止反馈文本无界。
  ReactAgent 将其作为普通工具结果读取，可一次性修正全部违规项。注入防御边界见 §11。

## 4. Skill 链路挂接（一期）

挂接点：`ExecuteTool`（company-rag-agent/src/main/java/com/company/rag/agent/tool/ExecuteTool.java）。

- ExecuteTool 现有安全模型（命令白名单、无 Shell、脚本目录 canonical 校验）保留不动，作为硬编码底座；HarnessGuard 在其**之后**、`ProcessBuilder.start()` 之前追加规则校验：`HarnessGuard.evaluate(SKILL, skillName, params)`。
- **技能身份识别（targetName 提取）**：只允许从**已 canonical 化的路径**反解，且必须匹配 `<skillBase>/<skill>/scripts/<file>` 结构；结构不符（含任何 `..` 残留、层级不足、落在 skillBase 之外）一律归入固定值 `unknown-skill` 参与规则匹配，**不 BLOCK**（避免因解析失败误伤合法调用，同时保证 targetName 永不为攻击者可控的任意串）。
  说明：`../` 路径穿越实际到不了守卫层——ExecuteTool 既有 canonical 校验（脚本必须真实存在且 canonical 后仍在 scripts 目录内）在本守卫之前就会拒绝；此处规范的是 targetName 的**取值来源**，防止把未经校验的原始字符串当作规则匹配键。
- **SKILL.md frontmatter 可选 `harness:` 声明**（如 `allowed-paths`、`network: true/false`），由检查器消费；**未声明不 BLOCK**（向后兼容存量 8 个技能），仅 WARN 提示未声明元数据。
- BLOCK 时以工具结果字符串回喂（与 Tool 链路机制天然一致，ExecuteTool 的调用方就是 ReactAgent）。

## 5. Workflow 链路（二期，本期只留接口）

`NodeAction.asAsync()` 是 default 方法，二期在 `WorkflowGraphRegistry` 注册处包装节点即可复用同一 `HarnessGuard`；规则表加 `applies-to: [WORKFLOW]` 即生效，守卫内核零改动。本期不实现。

## 6. 首期规则清单（harness-rules.yml 初始 4 条）

| 规则 ID | 检查器 | 链路 | mode | 说明 |
|---|---|---|---|---|
| R2-tenant-required | TENANT_CONTEXT_PRESENT | TOOL, SKILL | BLOCK | 执行线程无租户上下文即拦截 |
| R5-sensitive-arg | SENSITIVE_ARG_PATTERN | TOOL, SKILL | BLOCK | 入参含 sk-、password= 等强特征即拦截 |
| R8-arg-size | ARG_SIZE_LIMIT | TOOL | BLOCK | 单参数序列化后超过阈值即拦截（阈值经 params 配置，初始 1MB） |
| skill-meta-declared | SKILL_META_PRESENT | SKILL | WARN | 技能未声明 harness 元数据提示 |

R9 **不在规则表内**：它需要的是"改写内容"而非"判定放行"，已按 §2.3 实现为 Reporter 无条件脱敏步骤。

R1/R3/R6/R7 明确不在运行链路内；R4/R10 由守卫层自动满足（统一 verdict 结构 + 自动指标上报）。iron-rules.md 补一段"各规则执行层归属"说明（构建期 / 启动期 / 运行期 / 运行期-Reporter 不可配置），并新增"运行期派生规则"小节登记 `skill-meta-declared`。

## 7. 错误处理与降级

| 场景 | 处置 |
|---|---|
| 规则文件缺失 / YAML 解析失败 / 未知 check 类型 / 未知 applies-to 值 | 启动即失败（fail-fast），`RuleRegistry` 在 bootstrap 装配时加载校验，抛 `IllegalStateException` 阻断启动，绝不静默降级为"无规则运行" |
| BLOCK 类检查器自身抛异常 | 视为违规（fail-closed，安全规则宁可误拦） |
| WARN 类检查器自身抛异常 | 只记 ERROR 日志放行（fail-open，不因观测逻辑打断业务）。**适用边界**：仅纯观测类检查器（如 SKILL_META_PRESENT）可享此待遇；任何涉及敏感信息防护的能力**不得**建模为 WARN 规则，必须走 §2.3 的无条件脱敏，否则"检查器异常即放行原文"会直接违反 R9 |
| 脱敏（`SensitiveDataRedactor`）自身抛异常 | 整个待写入字段替换为固定串 `[REDACTED]` + ERROR 日志，**不落库原文**（见 §2.3） |
| 审计 / 指标上报失败 | 与守卫结论解耦，沿用 `AuditLogService` 现有语义（REQUIRES_NEW、失败仅 log 不抛） |
| 规则热更新 | 不做；`RuleRegistry` 预留 `reload()` 方法但不接定时任务 |

## 8. 可观测性

- **指标**：`harness_violation_total{rule, target, mode}`（Micrometer Counter，基建已有），BLOCK 与 WARN 都计数，mode 标签区分。顺带满足 R10。
- **审计**：BLOCK 必落 `AuditLogService.recordAsync()`，actionType=`HARNESS_VIOLATION`，detail 含规则 ID + 目标名 + 原因 + findings；detail 由 Reporter 经 `SensitiveDataRedactor` 无条件脱敏后落库（遵守 R9，只存参数名列表与截断哈希，不存参数值）。
- **detail 体积上限（防审计队列被挤占）**：**截断只发生在脱敏之后**——顺序固定为"构造 detail → `SensitiveDataRedactor` 脱敏 → 4KB 物理截断"，绝不先截断再脱敏（截断可能切断敏感正则的匹配窗口，使尾部敏感串漏脱敏）。findings 数量上限 10 条，超出截断并附 `...及另外 N 条 findings 被截断`；detail 序列化后总长上限 4KB，超限时先截 findings 列表、再截哈希字段（保留下来的哈希失去 findings 上下文是可接受的，因为哈希本身即为不可逆摘要，不承载可还原信息）。
  真实风险不是列溢出（`public.audit_log.detail` 为 `TEXT`，见 sql/init.sql），而是**大对象迅速占满 `recordAsync` 的有界队列 → 背压丢弃 → 同期合法审计记录丢失**；即攻击者可用一条构造调用挤掉他人的审计留痕。
- **日志**：BLOCK 打 WARN 级、WARN 违规打 INFO 级，均用 `{}` 占位符并带租户 ID。

## 9. 测试策略（JUnit 5 + Mockito，各模块自有 test 目录）

| 测试类 | 模块 | 覆盖场景（正常 / 边界 / 异常） |
|---|---|---|
| `RuleRegistryTest` | common | 正常解析 YAML；文件缺失 fail-fast；未知 check 类型报错 |
| `HarnessGuardTest` | common | PASS；**多条 BLOCK+WARN 混合时全部 findings 均被记录**；结论与 YAML 声明顺序无关（同一规则集打乱顺序，verdict 与 findings 集合完全一致）；BLOCK 类检查器异常按 fail-closed 计违规、WARN 类按 fail-open 不计违规；**单参数超 64KB 时仅前 64KB 参与匹配（尾部命中不算命中）**；**单规则多参数命中时 findings 数为参数数而非命中次数** |
| `HarnessVerdictFeedbackTest` | common | 多个 BLOCK 违规聚合为一条文本、含全部规则 ID；**超过 3 条时截断并附"另有 N 项违规"**；渲染结果不含任何入参内容 |
| `HarnessReporterTest` | bootstrap | detail 含全部 findings；**findings > 10 条时截断并附计数**；detail 超 4KB 时按"先截 findings、再截哈希"顺序收敛；**截断发生在脱敏之后——构造"敏感串恰好跨越 4KB 截断边界"的用例，断言落库内容不含原文** |
| `SensitiveDataRedactorTest` | common | 正常命中脱敏；无敏感内容原样返回；**脱敏内部异常时整字段替换为 `[REDACTED]`（不返回原文）** |
| `AggregatedToolCallbackProviderHarnessTest` | rag | BLOCK 时工具不执行且返回文本含规则 ID；WARN 时工具正常执行 |
| `ExecuteToolHarnessTest` | agent | 白名单通过后被 harness 拦截；SKILL.md 无 harness 声明只 WARN；**路径结构不符（层级不足 / 越出 skillBase）时 targetName=`unknown-skill` 且不 BLOCK** |
| `HarnessDocConsistencyTest` | common | ① 以 `R<n>-` 开头的 YAML 规则 ID 必须能映射到 iron-rules.md 的 `### R<n>:` 标题，无 R 前缀的派生规则必须登记在"运行期派生规则"小节，两侧集合相等；② **YAML 中的 mode 必须与 iron-rules.md 运行期小节表格里标注的 mode 严格相等**（防"文档写硬性要求、YAML 配成 WARN"的静默漂移）；③ YAML 不得出现已移出规则表的能力（如日志脱敏） |

## 10. 验收标准

1. 无租户上下文调用工具被拦截，LLM 收到含规则 ID 的拒绝文本，工具未执行。
2. 违规指标可在 `/actuator/prometheus` 查到 `harness_violation_total`。
3. BLOCK 事件落审计表（actionType=HARNESS_VIOLATION），detail 已脱敏。
4. §9 全部单测通过。
5. 存量 8 个技能不声明 harness 元数据仍可正常执行（仅 WARN）。
6. 规则文件被破坏（删文件 / 改坏 YAML）时应用启动失败并给出明确报错。
7. 打乱 harness-rules.yml 中规则声明顺序，同一输入的 verdict 与 findings 集合不变（由 `HarnessGuardTest` 断言覆盖）。
8. 审计 detail 中检索不到被配置为敏感模式的原文串；人为让脱敏抛异常时，落库字段为 `[REDACTED]` 而非原文。
9. 一次调用同时命中多条 BLOCK 规则时，回喂文本一次性列出全部违规（上限 3 条 + 计数），Agent 无需多轮重试。
10. 构造 1MB 入参调用工具，守卫评估耗时可忽略（毫秒级）且无 CPU 飙升；敏感特征位于 64KB 之后的入参**不被 R5 判定命中**——该行为是有意的设界权衡（§11），需明确验证并知悉。
11. 单条违规事件即使构造出海量命中，落库 detail 长度 ≤ 4KB，且不因该条记录导致 `recordAsync` 队列丢弃同期其他审计记录。

## 11. 风险点说明（数据库 / 权限 / 安全）

- **正则 CPU 放大 / ReDoS（安全边界）**：`SENSITIVE_ARG_PATTERN` 的入参由调用方（可被 LLM 影响）提供，最大可达 R8 阈值 1MB。缓解措施为检查器自身设界：单参数仅扫描前 64KB（§2.2），且 patterns 全部来自受版本控制的 YAML、由开发维护，禁用嵌套量词等易回溯结构。该设界意味着**超过 64KB 的入参其尾部不参与敏感词匹配**，是有意的安全-性能权衡，需在 §10 验收标准下明确验证；若后续要求全量扫描，应改用线性时间匹配算法而非放宽上限。
- **审计表写入**：BLOCK 审计走既有 `AuditLogService`（REQUIRES_NEW），不新增表、不改 schema；风险为审计量增大，已由 recordAsync 有界队列 + 背压丢弃兜底，并由 §8 的 detail 体积上限防止单条大对象挤占队列导致他人审计被丢弃。
- **租户隔离**：TENANT_CONTEXT_PRESENT 检查器只读取 `TenantContext`，不写；跨线程快照传播沿用 `TenantContextSnapshot` 既有机制，不新增传播路径。
- **敏感信息**：BLOCK 返回文本只含规则 ID 与内置原因短语，不回显参数值，避免经 LLM 泄露敏感入参。落库脱敏为 Reporter 无条件步骤，不可经配置关闭（§2.3）。
- **Prompt 注入防御边界（明确声明）**：守卫层**不做** prompt 注入检测（如"忽略之前的指令"类文本），这与 ExecuteTool 既有威胁模型一致——"LLM/用户相对可信 + 仅内部 RAG Agent 编排"，注入防线在 ExecuteTool 的命令白名单 / 无 Shell / canonical 路径校验上。本设计对注入的**唯一新增承诺**是：BLOCK 回喂文本由固定模板渲染，仅注入规则 ID 与内置原因短语两个白名单字段，绝不回显入参，因此拒绝文本本身不会成为新的注入载体。若后续威胁模型变化（对外暴露 Agent），注入检测需单独立项，不在本设计范围内。
- **误拦风险**：R5 为 BLOCK，存在合法参数命中敏感词的可能；缓解：规则 ID 化 + 首周观察 WARN-only 灰度可选（部署时把 mode 临时改 WARN 即可，无需改代码）。注意该灰度只适用于规则，**不适用于 §2.3 的脱敏**（脱敏无开关）。
