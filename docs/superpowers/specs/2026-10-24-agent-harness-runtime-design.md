# Agent 调用链路 Harness 运行时整合 — 设计文档

- 日期：2026-10-24
- 状态：**已评审，延后实现**（决策依据见 §0；实现前的必要性评估结论）
- 范围：一期覆盖 Tool 运行期链路 + 技能元数据启动期自检；Workflow 链路与 SKILL 运行期维度二期实现（本期仅预留接口）

## 0. 为何延后（评审结论，2026-10-24）

设计本身自洽、可实施，但经代码核对后判定：**它不解决当前 Agent 链路的真实稳健性或安全问题，属于治理需求而非生产必需项**，故不进入本期实现。四条依据：

1. **首期唯一 BLOCK 规则不补漏洞。** `R2-tenant-required` 想防的越权，数据层已 fail-closed：`TenantSchemaInterceptor.applyTenantContext()`（TenantSchemaInterceptor.java:72-113）每条 SQL 前重设连接级 `search_path`，无租户上下文时落到 `search_path TO public` + `app.tenant_id = 0`，而租户业务表（含 `vector_store`）只存在于租户 schema。无上下文的结果是"访问不到租户表、SQL 失败"，不是跨租户读取。守卫的净收益仅是把报错提前一句，属诊断改进。
2. **首期三条规则里两条不产生拦截。** `secret-in-arg` 一期为 WARN 灰度（本设计 §11 自述"不提供执行前拦截"）；`arg-size-limit` 只限**入参**，而真实风险在**出参无上限**（见下）。为首期 1 条有实际拦截效果的规则交付 YAML 规则表 + RuleRegistry 两阶段校验 + checker 枚举 + 跨模块测试 + 文档一致性测试，性价比不成立。
3. **真实缺口不在本设计覆盖面内。** 实测三处：ExecuteTool 先 `waitFor` 后读流导致管道阻塞型假超时（ExecuteTool.java:504-511）、工具返回 LLM 文本无长度上限、工具入参明文入审批库与 INFO 日志（ToolApprovalService.java:57 / ToolCallRecorder.java:31-35）。本设计 §1 明确"不改动 ExecuteTool 现有安全模型"，恰好绕开最该动的一处；脱敏也只覆盖守卫自有 detail，未覆盖上述两个真实出口。
4. **企业落地必需项已由既有机制满足。** 租户隔离（Schema + RLS + 每 SQL 重设）、外部调用熔断（Resilience4j）、人在环审批、审计留痕、指标可观测均已具备。本设计独占解决的必需项为空。

**已替代落地**：上述第 3 条的真实缺口，改由 `2026-10-24-agent-runtime-robustness-design.md` 以最小改动修复（不引入规则内核）。

**重启条件**（满足任一再立项）：出现第 4 条具备真实拦截价值的运行期规则；对外暴露 Agent 入口需合规留痕；客户合同/等保条目明确要求"策略即代码 + 变更可追溯"。届时本设计的规则表与守卫内核结构可直接复用。

**评审中发现的一处待纠正文档矛盾**（与本设计无关，但由评审引出）：iron-rules.md R1 的线性依赖链与真实 pom 冲突——`company-rag-rag` 实际依赖 `company-rag-agent`（`AgentTool` 接口定义在 agent 模块），依赖图无环但方向与 R1 文本相反。任何照抄 R1 的 ArchUnit 断言会当场全红，需以真实 pom 为准把 R1 重写为"分层白名单 + 无环"。

## 1. 背景与目标

`.gientech/harness/` 下的 4 份规范文档（boundaries / conventions / api-contracts / iron-rules）目前只是"人读的 Markdown"，与项目运行时完全脱钩：CompanyRag Agent（ReactAgent + agent_skills 技能 + MCP 工具 + workflow 模块）在调用工具、技能、工作流时，任何一条铁律都不会被检查。

**目标**：把 harness 规范变成机器可读规则 + 统一守卫内核，在 Agent 的工具调用链路上强制执行，分级处置——安全类规则硬拦截（BLOCK），规范类规则软告警（WARN）。规则 ID 与 iron-rules.md 之间只建立**经人工确认的**映射（仅铁律直接投影可用 R 前缀，其余登记为派生规则），防止"看起来可追溯、实则语义不符"的文档漂移。

**非目标**：
- 不做构建期/启动期规则的运行化（R1 依赖方向、R3 熔断配置、R6 向量维度、R7 分层属 ArchUnit / 启动自检范畴，本设计只在 iron-rules.md 标注各规则的执行层归属）。
- 不做规则热更新（YAGNI，改动随发版生效）。
- 不引入外部策略引擎（SpEL / OPA sidecar 对 10 条规则是过度设计）。
- 不改动 ExecuteTool 现有安全模型（命令白名单、无 Shell、canonical 路径校验保留为硬编码底座）。

## 2. 总体架构

```
.gientech/harness/harness-rules.yml     ← 机器可读规则表（单一事实源）
company-rag-common/harness/             ← 守卫内核（零模块依赖，不违反 R1；含 2 个无依赖检查器实现，见 §2.4）
    HarnessRule / RuleRegistry / HarnessGuard / GuardVerdict / HarnessChecker(接口) / HarnessViolationReporter(接口) / SensitiveDataRedactor
    SensitiveArgPatternChecker / ArgSizeLimitChecker
company-rag-rag/                        ← Tool 链路挂接（AggregatedToolCallbackProvider.invokeTool 前置守卫）
company-rag-tenant/                     ← TenantContextChecker 实现（依赖 TenantContext）
company-rag-agent/                      ← 技能元数据启动期自检（SkillMetaStartupChecker，不设运行期守卫，见 §4）
company-rag-bootstrap/                  ← 装配 + 规则文件加载 + 指标/审计 Reporter 实现
```

依赖方向不变：common 不依赖任何模块；rag / agent 依赖 common；bootstrap 依赖全部。符合 R1、R7。

### 2.1 规则模型（harness-rules.yml）

**规则 ID 命名纪律（防"R 前缀劫持"）**：只有当"违反本条运行期规则即必然违反某条铁律"（**直接投影**）时，才允许使用 `R<n>-` 前缀。首期仅 `R2-tenant-required` 满足——无租户上下文的工具调用必然导致无隔离的数据访问，即违反 R2。其余规则均为运行期派生规则，**一律不带 R 前缀**，登记在 iron-rules.md 的"运行期派生规则"小节。

> 反例（本设计初稿犯的错，已修正）：把"单参数体积超限"命名为 `R8-arg-size`、把"入参含密钥特征"命名为 `R5-sensitive-arg`。iron-rules.md:26 的 R8 是「文件上传单文件 ≤50MB / 总 ≤100MB」，iron-rules.md:17 的 R5 是「敏感信息禁止**硬编码在代码/配置**」，两者与"运行期入参体积""入参携带密钥"均无蕴含关系。冠以 R 前缀等于伪造可追溯性。

YAML 只做"规则 → 检查器 → 参数 → 处置"的编排：

```yaml
rules:
  - id: R2-tenant-required        # 直接投影 iron-rules R2（唯一带 R 前缀者）
    applies-to: [TOOL]            # SKILL 维度一期不启用（见 §4），二期扩展 WORKFLOW
    mode: BLOCK                   # BLOCK=硬拦截 / WARN=软告警
    check: TENANT_CONTEXT_PRESENT # 内置检查器类型，实现落点见 §2.4
  - id: secret-in-arg             # 派生规则：运行期入参携带密钥特征（非 R5 硬编码语义）
    applies-to: [TOOL]
    mode: WARN                    # 灰度期取 WARN，观察一周误拦率后转 BLOCK（见 §11）；iron-rules.md 同步该值
    check: SENSITIVE_ARG_PATTERN  # 仅用于"入参谓词判定"，与日志脱敏不是同一实现
    params: { patterns: ["sk-[A-Za-z0-9]+", "(?i)password\\s*="] }
```

- **检查器是内置策略枚举**（Java 类实现 `HarnessChecker` 接口并以枚举名注册），不引入脚本引擎。新增检查器 = 加一个 Java 类 + 一行 YAML。
- **检查器命名即语义边界**：`*_PATTERN` 类检查器一律是**谓词**（返回命中/未命中，用于拦截判定）；任何"改写内容"的需求（如落库前脱敏）**不得**建模为规则检查器，必须实现为链路上的必经步骤（见 §2.3）。避免同一枚举名掩盖"判定"与"变换"两种语义。
- iron-rules.md 保持人读版：`R<n>-` 规则与 `### R<n>:` 标题建立映射（首期仅 R2，且需在测试白名单中显式确认语义等价），派生规则登记在"运行期派生规则"小节；一致性由 `HarnessDocConsistencyTest` 单测断言（见 §9）。

### 2.2 守卫内核（common）

- `HarnessGuard.evaluate(GuardContext)` → `GuardVerdict`：`PASS` / `BLOCK(blockFindings, warnFindings)` / `WARN(warnFindings)`。BLOCK 携带**全部** BLOCK findings（不只首个），供 §3 聚合回喂与审计使用。
- `GuardContext`：`{invocationType(TOOL/SKILL/WORKFLOW), targetName, params, tenantSnapshot}`——三条链路共用同一评估入口（一期仅 TOOL 使用，SKILL/WORKFLOW 二期接入，内核零改动）。
- 违规的上报由守卫内核统一完成（经 `HarnessViolationReporter` 接口，bootstrap 提供实现）：BLOCK 与 WARN 都上报指标，BLOCK 额外落审计；调用方只处理 verdict。
- **全量评估 + 结论聚合，不短路**：命中 BLOCK 违规后**继续评估剩余规则**，最后聚合出结论（存在任一 BLOCK 违规 → BLOCK，否则有 WARN findings → WARN，否则 PASS）。理由：短路会让排在 BLOCK 之后的 WARN 规则完全不被评估，同一规则集调整声明顺序就少一批观测数据，且回喂 LLM 的拦截原因也会随顺序漂移。首期仅个位数规则，全量评估的结论确定性收益明确；执行开销由下一条的检查器设界控制，而非由短路控制。
- **评估顺序与结论无关，但仍固定化以便日志可复现**：按 `检查器成本档（规模类廉价检查先跑）→ mode（BLOCK 先于 WARN）→ 规则 id 字典序` 排序后评估。不引入 `priority` 数字属性、也**不引入规则间互斥/依赖声明**（如"arg-size-limit 命中则跳过 secret-in-arg"）——首期仅个位数规则，依赖图机制属提前复杂化，且会让被跳过规则的违规永远无法反馈给 Agent（与 §3 的聚合回喂目标冲突）。
- **检查器自身成本有界（替代规则间短路）**：全量评估不对攻击者可控的入参做无界扫描。
  - 所有 `*_PATTERN` 类检查器对**单个参数值只扫描前 64KB**（常量 `MAX_SCANNED_BYTES_PER_ARG = 64 * 1024`，与 ExecuteTool 既有 `MAX_DIAG_READ_BYTES` 对齐），超出部分不参与匹配。
    **盲区可观测**：因截断导致尾部未扫描时，检查器输出一条 INFO 观测日志（`入参体积超过扫描上限，尾部未参与敏感词扫描`，带参数名与长度，不带参数值）。动机：`arg-size-limit` 阈值为 1MB，64KB~1MB 区间的大参数存在敏感词盲区，需给运维留一条可用于识别绕过尝试的线索。该日志仅为观测，不改变判定结果。
  - 每个检查器单次评估产出**每参数至多 1 条 finding**，记录命中次数而非逐次列举，从源头封顶 findings 规模。
  - 理由：真正的风险不是"多跑一次正则"的毫秒开销，而是对最大 1MB 的攻击者可控入参跑正则带来的 **CPU 放大 / ReDoS 攻击面**。`arg-size-limit` 只是事后判定超限，并不能阻止正则真的去扫那 1MB，因此必须由检查器自身设界。
- **BLOCK 回喂 LLM 的原因**聚合全部命中的 BLOCK 违规（见 §3），BLOCK/WARN 全部 findings 一并写入审计 detail（截断规则见 §8）。
- **成本档位的维护约定**：`检查器成本档` 目前由检查器实现类自带声明（Java 侧常量），不写进 YAML——首期个位数规则，人工分配成本可控。**二期若规则扩展到数十条**，再改为 YAML 显式标注 `cost_tier: LOW/MEDIUM/HIGH`，由 `RuleRegistry` 校验档位合法性，以避免依赖开发者记忆导致档位隐式退化。本期不引入该字段。

### 2.3 敏感信息脱敏（非规则，链路必经步骤）

R9 的落库脱敏**不进规则表**，而是实现为 `SensitiveDataRedactor`，由 `HarnessViolationReporter` 在构造审计 detail / 日志文案时**无条件调用**，不可经 YAML 关闭或降级：

- 它是变换（输入原文 → 输出脱敏文），不是谓词，因此不适用 BLOCK/WARN 语义；没有"放行原文"这条分支。
- **脱敏自身抛异常时**：把整个待写入字段替换为固定串 `[REDACTED]`（不可逆粗粒度遮掩），并记 ERROR 日志。绝不因脱敏失败而落库原文——这是与规则检查器 fail-open 策略的本质区别。
- 规则表因此不含 R9 条目；iron-rules.md 的"各规则执行层归属"小节把 R9 标注为"运行期·Reporter 无条件脱敏（非可配置规则）"。
- **职责定位：防御纵深，不信任 Reporter**。§8 已要求 Reporter 只写参数名列表与截断哈希（正常路径下 detail 本就不含参数值），redactor 的存在不是与 Reporter 分工，而是**兜底**：无论 Reporter（含未来新增的 Reporter 实现或被改动的 detail 拼装逻辑）写入什么，redactor 都保证无值落库。因此"Reporter 不写值"与"redactor 无条件脱敏"不是重复劳动，而是同一目标的两层；§9 的"敏感串跨越 4KB 截断边界"用例正是为验证这层兜底真实生效。

### 2.4 检查器实现落点（避免 R1 违规）

common 的守卫内核**只定义 `HarnessChecker` 接口与规则模型**；依赖其他模块的检查器**实现**不得放在 common，否则 `TENANT_CONTEXT_PRESENT` 需读 `TenantContext`（tenant 模块）会让 common 反向依赖，直接违反 R1。

| 检查器 | 实现所在模块 | 依赖理由 |
|---|---|---|
| `TENANT_CONTEXT_PRESENT` | company-rag-tenant | 需读 `TenantContext`，实现在 tenant 模块自身，方向合规 |
| `SENSITIVE_ARG_PATTERN` | company-rag-common | 纯字符串/正则谓词，零模块依赖，可留在内核 |
| `ARG_SIZE_LIMIT` | company-rag-common | 纯序列化体积计算，零模块依赖，可留在内核 |

装配方式：各检查器实现类标 `@Component`，bootstrap 以 `List<HarnessChecker>` 注入并注册进 `RuleRegistry`。

**校验时机约束**：§7 的"未知 check 类型 fail-fast"必须在 bootstrap **收齐全部 checker 实现之后**执行（不能在 common 或 rag 侧提前校验，那时看不到全量实现）。`RuleRegistry` 因此提供两阶段：`register(checker)` → `validateAgainstRules(rules)`，后者由 bootstrap 在装配末尾调用一次。

`SKILL_META_PRESENT` 不再是运行期检查器，改为启动期自检组件（见 §4），落点在 company-rag-agent。

## 3. Tool 链路挂接（一期）

挂接点：`AggregatedToolCallbackProvider.createToolCallback()` 内的 `invokeTool()`（company-rag-rag/src/main/java/com/company/rag/rag/config/AggregatedToolCallbackProvider.java）。

**覆盖范围（重要）**：`AgentToolRegistry` 构造器自动注册所有 `AgentTool` 实现（AgentToolRegistry.java:27-32），而 `AgentConfig` 只通过 `.toolCallbackProviders(toolCallbackProvider)` 暴露工具（AgentConfig.java:122，无 `.tools(...)` 直挂路径）。因此**所有工具——含 `ExecuteTool`——必经本处的 TOOL 守卫，且仅此一条入口**。这是 §4 不再在 ExecuteTool 内重复设守卫的依据。

```
invokeTool() 内部时序（被 doCall 在租户快照 apply 之后调用）：
  解析 JSON → params → 【HarnessGuard.evaluate(TOOL, toolName, params)】→ 审批门 → agentTool.execute()
                                        │
                           BLOCK → 直接 return 结构化拒绝文本（不执行工具、不产生审批单）
                           WARN  → 记指标，继续执行
```

- **精确插入位置**：守卫插在 `invokeTool()` 内 **params 解析之后、审批门（`toolApprovalService.needsApproval`）之前**。注意 `doCall()` 手上只有 JSON 字符串 `input`，`params` 在 `invokeTool()` 内才解析出来（AggregatedToolCallbackProvider.java 约 :150-160），因此**不能**把守卫写在 `doCall()` 里（约 :119），否则要么重复解析 JSON、要么拿不到 params。
- 守卫仍在**租户快照恢复之后**执行（`doCall` 已 apply，检查器能读到 `TenantContext`）、**审批门之前**（违规调用不产生 PENDING 审批单污染审批中心）。
- **BLOCK 回喂 LLM（聚合全部 BLOCK 违规）**：沿用该文件"工具结果字符串即反馈"的既有约定（审批门拦截同款机制）。**固定模板渲染**——每条 BLOCK 违规渲染为 `[规则ID] 内置原因短语`，多条目以 `；` 连接，**禁止拼接任何入参内容**：
  `harness 规则拦截：[R2-tenant-required] 当前调用缺少租户上下文；[arg-size-limit] 入参体积超限。工具未执行。请全部修正后重试或告知用户。`
  （示例仅取首期 mode=BLOCK 的规则；`secret-in-arg` 灰度期为 WARN，按本模板规则**不会**出现在拦截文本中，见 §6 / §11。）
  聚合动机：若只报首个违规，Agent 修正租户后重试会再次被 arg-size-limit 拦下，多轮无效重试的 Token/延迟成本高于"文本略长"的代价，且 findings 本已在 verdict 中，零额外计算。
  **条目上限**：最多渲染前 3 条 BLOCK 违规，超出追加 `（另有 N 项违规）`，防止反馈文本无界。
  ReactAgent 将其作为普通工具结果读取，可一次性修正全部违规项。注入防御边界见 §11。

## 4. Skill 链路（一期改为启动期自检，不设运行期守卫）

**结论：一期不在 `ExecuteTool` 内设置运行期守卫。**

依据（代码核对）：`ExecuteTool` 是 `@Component implements AgentTool`（ExecuteTool.java:42），必经 §3 的 TOOL 守卫；若再在其内部叠加 SKILL 守卫，同一次调用会出现三个问题：

1. **重复评估与指标双计**：`R2-tenant-required` / `secret-in-arg` 对同一次调用评估两次，`harness_violation_total{rule=...}` 计数翻倍，Prometheus 告警阈值失真。
2. **独有规则拿不到有效 targetName**：SKILL 守卫唯一的增值是 `skill-meta-declared`，但它的匹配键需从 canonical 路径反解，而 `ExecuteTool.rejectPythonScript()` 的 `toRealPath()` 结果是方法内局部变量（ExecuteTool.java:346），不外传到守卫可见的位置。在守卫可见的点上只有原始命令 token，普通写法（`python agent_skills/calculator/scripts/calculator.py`）与绝对路径写法混杂，绝大多数会落入 `unknown-skill`，规则实际匹配不到任何技能。
3. **两个反馈出口**：BLOCK 需同时决定"从 ExecuteTool 返回字符串"还是"从 ToolCallback 返回字符串"，增加语义歧义。

**改法：技能元数据自检移到启动期。** 新增 `SkillMetaStartupChecker`（company-rag-agent），在应用启动时扫描 `app.skill-base` 下各 `*/SKILL.md`：

- 解析 frontmatter，检查是否含可选 `harness:` 声明（如 `allowed-paths`、`network: true/false`）。
  **本期只检查"是否声明"，不消费这些字段的值**——`allowed-paths` / `network` 是为二期 SKILL 运行期守卫预留的 schema，一期不产生任何权限约束效果。需在 `SKILL.md` 模板注释与本节明确标注，避免被误读为"声明了 allowed-paths 就等于限制了文件访问"；一期的文件访问边界仍完全由 ExecuteTool 既有的 canonical 路径校验承担。
- **未声明只 WARN，绝不影响启动**（向后兼容存量 8 个技能），每条未声明技能打一条 WARN 日志并计数。
- 指标：`harness_skill_meta_missing{skill=<目录名>}`（Gauge，0=已声明 / 1=未声明），使"哪些技能还没有 harness 元数据"可被看板长期跟踪。
- 理由：技能"是否声明 harness 元数据"是**静态属性**，与运行时入参无关，无需每次调用重复判定；启动期一次扫描即可，运行期零开销。

**运行期的技能安全由谁保证**：技能执行必经 `execute` 工具（唯一入口），因此入参层面的检查（租户、密钥、体积）已由 §3 的 TOOL 守卫统一覆盖，无遗漏——但各条规则的实际强度取决于其 mode：一期 `R2-tenant-required` / `arg-size-limit` 为 BLOCK，`secret-in-arg` 为 WARN（只观测不拦截，见 §11）。

**`applies-to` 的 `SKILL` 维度保留在枚举中但一期无规则使用**，与 `WORKFLOW`（§5）一并在二期接入；`HarnessGuard` 内核与 `GuardContext` 无需为此改动。

## 5. Workflow 链路（二期，本期只留接口）

`NodeAction.asAsync()` 是 default 方法，二期在 `WorkflowGraphRegistry` 注册处包装节点即可复用同一 `HarnessGuard`；规则表加 `applies-to: [WORKFLOW]` 即生效，守卫内核零改动。本期不实现。

## 6. 首期规则清单（harness-rules.yml 初始 3 条）

| 规则 ID | 类型 | 检查器 | 链路 | mode | 说明 |
|---|---|---|---|---|---|
| R2-tenant-required | 铁律直接投影 | TENANT_CONTEXT_PRESENT | TOOL | BLOCK | 执行线程无租户上下文即拦截 |
| secret-in-arg | 运行期派生 | SENSITIVE_ARG_PATTERN | TOOL | WARN（灰度）→ BLOCK | 入参含 sk-、password= 等强特征即告警；观察一周后转 BLOCK（§11） |
| arg-size-limit | 运行期派生 | ARG_SIZE_LIMIT | TOOL | BLOCK | 单参数序列化后超过阈值即拦截（阈值经 params 配置，初始 1MB） |

三条规则 `applies-to` 均为 `[TOOL]`（§4 决定一期不启用 SKILL 运行期维度）。

**移出规则表的能力**：

| 能力 | 原命名 | 现归属 | 原因 |
|---|---|---|---|
| 日志/审计脱敏 | R9 | §2.3 Reporter 无条件脱敏步骤 | 需要的是"改写"而非"判定"，不适用 BLOCK/WARN |
| 技能元数据声明检查 | skill-meta-declared（SKILL 规则） | §4 `SkillMetaStartupChecker` 启动期自检 | 静态属性，运行期重复判定无收益；且运行期拿不到有效 targetName |

**关于 iron-rules 映射的诚实说明**：首期 3 条规则中，只有 `R2-tenant-required` 是铁律的直接投影；`secret-in-arg` 与 `arg-size-limit` 是运行期新增约束，与 R5（禁止硬编码）、R8（文件上传体积）只是**主题相关**而非语义等价，故均登记为派生规则。本设计的主要价值是"运行时新增守卫"，"文档同源防漂移"仅对 R2 一条成立，不应被夸大。

iron-rules.md 需补两段：① "各规则执行层归属"（构建期 / 启动期 / 运行期 / 运行期-Reporter 不可配置），R1/R3/R6/R7 标注为构建期或启动期、不在本设计范围；② "运行期派生规则"小节，登记 `secret-in-arg`、`arg-size-limit` 及其 mode。

**关于 R4 / R10**：守卫层**不**"自动满足"这两条。R4（REST 统一 `R<T>`）与工具调用链路无关；R10 明确要求覆盖 RAG 检索、LLM 调用、文档解析三类指标，`harness_violation_total` 不在其列。守卫层只是新增一个 harness 自有指标，R4/R10 的合规由各业务模块自身保证，本设计不代为声明。

## 7. 错误处理与降级

| 场景 | 处置 |
|---|---|
| 规则文件缺失 / YAML 解析失败 / 未知 check 类型 / 未知 applies-to 值 | 启动即失败（fail-fast），`RuleRegistry` 在 bootstrap 装配末尾调用 `validateAgainstRules()` 校验（须在全量 checker 收齐后，见 §2.4），抛 `IllegalStateException` 阻断启动，绝不静默降级为"无规则运行" |
| BLOCK 类检查器自身抛异常 | 视为违规（fail-closed，安全规则宁可误拦） |
| WARN 类检查器自身抛异常 | 只记 ERROR 日志放行（fail-open，不因观测逻辑打断业务）。**适用边界**：WARN 意味着"该规则不参与拦截"，因此其异常放行不会削弱任何强制约束；真正承载 R9 保护的**落库脱敏**（§2.3）是 Reporter 的无条件步骤，与规则 mode 无关，**绝不可**改为"由某条 WARN 规则负责脱敏"。注：`secret-in-arg` 灰度期取 WARN（§11）符合本条——它只做告警上报，敏感值防泄露由 redactor 兜底 |
| 脱敏（`SensitiveDataRedactor`）自身抛异常 | 整个待写入字段替换为固定串 `[REDACTED]` + ERROR 日志，**不落库原文**（见 §2.3） |
| 审计 / 指标上报失败 | 与守卫结论解耦，沿用 `AuditLogService` 现有语义（REQUIRES_NEW、失败仅 log 不抛） |
| 规则热更新 | 不做；`RuleRegistry` 预留 `reload()` 方法但不接定时任务 |

## 8. 可观测性

- **指标**：`harness_violation_total{rule, target, mode}`（Micrometer Counter，基建已有），BLOCK 与 WARN 都计数，mode 标签区分。该指标是 harness 自有观测，**不等于满足 R10**（R10 要求覆盖 RAG 检索 / LLM 调用 / 文档解析，由各模块自身埋点，见 §6）。
- **指标**：`harness_skill_meta_missing{skill}`（Gauge，见 §4 启动期自检）。
- **审计**：BLOCK 必落 `AuditLogService.recordAsync()`，actionType=`HARNESS_VIOLATION`，detail 含规则 ID + 目标名 + 原因 + findings；detail 由 Reporter 经 `SensitiveDataRedactor` 无条件脱敏后落库（遵守 R9，只存参数名列表与截断哈希，不存参数值）。
- **detail 体积上限（防审计队列被挤占）**：**截断只发生在脱敏之后**——顺序固定为"构造 detail → `SensitiveDataRedactor` 脱敏 → 4KB 物理截断"，绝不先截断再脱敏（截断可能切断敏感正则的匹配窗口，使尾部敏感串漏脱敏）。findings 数量上限 10 条，超出截断并附 `...及另外 N 条 findings 被截断`；detail 序列化后总长上限 4KB，超限时先截 findings 列表、再截哈希字段（保留下来的哈希失去 findings 上下文是可接受的，因为哈希本身即为不可逆摘要，不承载可还原信息）。
  真实风险不是列溢出（`public.audit_log.detail` 为 `TEXT`，见 sql/init.sql），而是**大对象迅速占满 `recordAsync` 的有界队列 → 背压丢弃 → 同期合法审计记录丢失**；即攻击者可用一条构造调用挤掉他人的审计留痕。
- **日志**：BLOCK 打 WARN 级、WARN 违规打 INFO 级，均用 `{}` 占位符并带租户 ID。

## 9. 测试策略（JUnit 5 + Mockito，各模块自有 test 目录）

| 测试类 | 模块 | 覆盖场景（正常 / 边界 / 异常） |
|---|---|---|
| `RuleRegistryTest` | common | 正常解析 YAML；文件缺失 fail-fast；未知 check 类型报错；**`register()` 未收齐时调用 `validateAgainstRules()` 不误报未知 check（两阶段语义）** |
| `HarnessGuardTest` | common | PASS；**多条 BLOCK+WARN 混合时全部 findings 均被记录**；结论与 YAML 声明顺序无关（同一规则集打乱顺序，verdict 与 findings 集合完全一致）；BLOCK 类检查器异常按 fail-closed 计违规、WARN 类按 fail-open 不计违规；**单参数超 64KB 时仅前 64KB 参与匹配（尾部命中不算命中）**；**单规则多参数命中时 findings 数为参数数而非命中次数**；**每次 evaluate 对 Reporter 的调用恰好一次（指标不因内核逻辑翻倍）** |
| `SensitiveArgPatternCheckerTest` | common | 正常命中 `sk-` / `password=`；无敏感内容放行；**恰好 64KB 边界（64KB 内命中 / 64KB 后命中）两种情形** |
| `ArgSizeLimitCheckerTest` | common | 阈值内放行；恰好等于阈值放行；超阈值 BLOCK；null / 空 params 放行 |
| `HarnessVerdictFeedbackTest` | common | 多个 BLOCK 违规聚合为一条文本、含全部规则 ID；**超过 3 条时截断并附"另有 N 项违规"**；渲染结果不含任何入参内容 |
| `SensitiveDataRedactorTest` | common | 正常命中脱敏；无敏感内容原样返回；**脱敏内部异常时整字段替换为 `[REDACTED]`（不返回原文）** |
| `TenantContextCheckerTest` | tenant | 线程有租户上下文放行；无租户上下文判违规；**只读不写 `TenantContext`（评估后 ThreadLocal 值不变）** |
| `HarnessReporterTest` | bootstrap | detail 含全部 findings；**findings > 10 条时截断并附计数**；detail 超 4KB 时按"先截 findings、再截哈希"顺序收敛；**截断发生在脱敏之后——构造"敏感串恰好跨越 4KB 截断边界"的用例，断言落库内容不含原文**；**单个 verdict 只上报一次指标（回归防线：防止未来重引入双链路时重复计数）** |
| `AggregatedToolCallbackProviderHarnessTest` | rag | BLOCK 时工具不执行且返回文本含规则 ID；WARN 时工具正常执行；**BLOCK 时审批门未被调用（`verify(approvalService, never()).createRequest(...)`）**；**守卫位于 params 解析之后（断言拿到的 params 与 JSON 入参一致）** |
| `SkillMetaStartupCheckerTest` | agent | 有 `harness:` 声明的技能不计缺失；无声明的技能记 WARN 且 Gauge 置 1；**SKILL.md 缺失 / frontmatter 解析失败时只 WARN，不抛异常、不影响启动**；**声明了 `allowed-paths` 但内容非法时一期不校验其值（锁定"惰性预留"语义，防止实现者提前引入未设计的权限判定）** |
| `HarnessDocConsistencyTest` | common | ① 以 `R<n>-` 开头的 YAML 规则 ID 必须能映射到 iron-rules.md 的 `### R<n>:` 标题，且**必须在该测试内显式维护的"已人工确认语义等价"白名单中（首期白名单只含 `R2`）**——这是对"R 前缀劫持"的机械化防线，新增 R 前缀规则若未同步白名单则测试失败，强制开发者做一次语义核对；② 无 R 前缀的派生规则必须登记在"运行期派生规则"小节，两侧集合相等；③ **YAML 中的 mode 必须与 iron-rules.md 运行期小节表格里标注的 mode 严格相等**；④ YAML 不得出现已移出规则表的能力（如日志脱敏、`skill-meta-declared`），且 `applies-to` 不得出现一期未启用的 `SKILL` |

## 10. 验收标准

1. 无租户上下文调用工具被拦截，LLM 收到含规则 ID 的拒绝文本，工具未执行。
2. 违规指标可在 `/actuator/prometheus` 查到 `harness_violation_total`。
3. BLOCK 事件落审计表（actionType=HARNESS_VIOLATION），detail 已脱敏。
4. §9 全部单测通过。
5. 存量 8 个技能不声明 harness 元数据仍可正常执行；启动日志列出缺失声明的技能清单，`harness_skill_meta_missing` 可查询，且应用正常启动。
6. 规则文件被破坏（删文件 / 改坏 YAML）时应用启动失败并给出明确报错。
7. 打乱 harness-rules.yml 中规则声明顺序，同一输入的 verdict 与 findings 集合不变（由 `HarnessGuardTest` 断言覆盖）。
8. 审计 detail 中检索不到被配置为敏感模式的原文串；人为让脱敏抛异常时，落库字段为 `[REDACTED]` 而非原文。
9. 一次调用同时命中多条 BLOCK 规则时，回喂文本一次性列出全部违规（上限 3 条 + 计数），Agent 无需多轮重试。
10. 构造 1MB 入参调用工具，守卫评估耗时可忽略（毫秒级）且无 CPU 飙升；敏感特征位于 64KB 之后的入参**不被 secret-in-arg 判定命中**——该行为是有意的设界权衡（§11），需明确验证并知悉。
11. 单条违规事件即使构造出海量命中，落库 detail 长度 ≤ 4KB，且不因该条记录导致 `recordAsync` 队列丢弃同期其他审计记录。
12. **通过 `execute` 工具调用一次技能脚本且入参含密钥特征时，守卫只评估一次、`harness_violation_total{rule="secret-in-arg"}` 计数恰好 +1**（验证 §4 未引入双守卫；该用例在测试内把 mode 显式设为 BLOCK 以同时验证拦截路径，不受生产灰度 mode 影响）。
13. `harness-rules.yml` 中新增一条带 `R5-` / `R8-` 前缀的规则后，`HarnessDocConsistencyTest` **失败**（验证 R 前缀白名单这道机械防线有效）。

## 11. 风险点说明（数据库 / 权限 / 安全）

- **正则 CPU 放大 / ReDoS（安全边界）**：`SENSITIVE_ARG_PATTERN` 的入参由调用方（可被 LLM 影响）提供，最大可达 `arg-size-limit` 阈值 1MB。缓解措施为检查器自身设界：单参数仅扫描前 64KB（§2.2），且 patterns 全部来自受版本控制的 YAML、由开发维护，禁用嵌套量词等易回溯结构。
- **64KB~1MB 敏感词盲区（已知漏检面）**：入参超过 64KB 时其尾部不参与敏感词匹配，而 `arg-size-limit` 要到 1MB 才拦截，因此 **64KB~1MB 区间尾随的密钥既不被 `secret-in-arg` 命中、也不被 `arg-size-limit` 拦截**。这是有意的安全-性能权衡，不做静默处理：
  - 可观测：§2.2 的 INFO 观测日志暴露"存在超大入参未被全量扫描"这一事实。
  - **上线路径（明确开关）**：`secret-in-arg` **首期以 `mode: WARN` 灰度上线**，观察一周确认误拦率与盲区日志后，再改 `mode: BLOCK`（只改 YAML 一行，无需改代码）。理由：该规则同时存在误拦（合法入参含 `password=`）与漏检（盲区）两类风险，先以 WARN 收集真实分布再决定阻断，比直接 BLOCK 更稳。iron-rules.md 运行期派生规则小节的 mode 列必须同步为灰度期实际值，由 `HarnessDocConsistencyTest` 断言严格相等（§9③）。
  - **灰度期的保护强度（务必勿高估）**：`mode: WARN` 阶段 `secret-in-arg` **不提供执行前拦截**——命中后工具照常执行，含密钥的入参仍会原样传给工具，进而可能出现在工具 stdout、第三方服务日志等本设计管不到的位置。§2.3 的 R9 脱敏**仅覆盖 harness 自己的审计落库**，不兜底上述任何一处。即灰度期的价值是"事后告警 + 留痕"，不是"阻止密钥外流"；若某场景要求密钥绝不出境，须等 mode 转 BLOCK 后再上线。（注：WARN 的违规上报本就发生在工具执行之前，因此若观测期内出现明确滥用，把"是否升级为 BLOCK"的决策提前于"一周"是允许的。）
  - 若后续要求全量扫描，应改用线性时间匹配算法（如 Aho-Corasick）而非放宽 64KB 上限。
- **审计表写入**：BLOCK 审计走既有 `AuditLogService`（REQUIRES_NEW），不新增表、不改 schema；风险为审计量增大，已由 recordAsync 有界队列 + 背压丢弃兜底，并由 §8 的 detail 体积上限防止单条大对象挤占队列导致他人审计被丢弃。
- **租户隔离**：TENANT_CONTEXT_PRESENT 检查器只读取 `TenantContext`，不写（§9 有断言）；跨线程快照传播沿用 `TenantContextSnapshot` 既有机制，不新增传播路径。检查器实现落点在 tenant 模块，common 保持零模块依赖（§2.4，R1）。
- **敏感信息**：BLOCK 返回文本只含规则 ID 与内置原因短语，不回显参数值，避免经 LLM 泄露敏感入参。落库脱敏为 Reporter 无条件步骤，不可经配置关闭（§2.3）。
- **Prompt 注入防御边界（明确声明）**：守卫层**不做** prompt 注入检测（如"忽略之前的指令"类文本），这与 ExecuteTool 既有威胁模型一致——"LLM/用户相对可信 + 仅内部 RAG Agent 编排"，注入防线在 ExecuteTool 的命令白名单 / 无 Shell / canonical 路径校验上。本设计对注入的**唯一新增承诺**是：BLOCK 回喂文本由固定模板渲染，仅注入规则 ID 与内置原因短语两个白名单字段，绝不回显入参，因此拒绝文本本身不会成为新的注入载体。若后续威胁模型变化（对外暴露 Agent），注入检测需单独立项，不在本设计范围内。
- **误拦风险**：`secret-in-arg` 最终目标是 BLOCK，存在合法参数命中敏感词（如正常业务文本含 `password=`）的可能；缓解即上方"上线路径"的 WARN 灰度——先观测真实命中分布再决定是否阻断。注意该灰度只适用于规则，**不适用于 §2.3 的脱敏**（脱敏无开关）。
