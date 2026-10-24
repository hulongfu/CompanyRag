# Agent 运行期稳健性与敏感信息落库修复 — 设计文档

- 日期：2026-10-24
- 状态：已实现（本地窄范围验证全绿，见 plan §验收）
- 范围：ExecuteTool 子进程输出链路、工具入参敏感信息脱敏（2 处真实泄露面）
- 不在本文范围：审批门异步化（独立 spec，见 §6）、harness 规则引擎（见 `2026-10-24-agent-harness-runtime-design.md`，已延后）

## 1. 背景与问题

本文取代"harness 运行时整合"作为当前迭代目标。经代码核对，Agent 链路真正会打出事故的是下面三处，与"规则是否被机器化校验"无关。

### 问题 A：ExecuteTool 先 waitFor 再读流，存在管道缓冲阻塞导致的假超时与输出丢失

`ExecuteTool.runWithTimeout()`（ExecuteTool.java:501-528）当前顺序：

```java
Process process = processBuilder.start();
boolean completed = process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);  // :504 先等退出
if (!completed) { process.destroyForcibly(); return "错误：命令执行超时…"; }        // :506-508
String output = reader.lines().collect(Collectors.joining("\n"));                 // :511 才读流
```

`redirectErrorStream(true)`（:394）把 stderr 并入 stdout，全部走同一根管道。子进程输出超过 OS 管道缓冲（Linux 默认 64KB）后会**阻塞在 write 上**，永远等不到退出码 → 60 秒后被 `destroyForcibly` → 返回"命令执行超时"，且**已经产生的全部输出被丢弃**。

后果：技能脚本只要输出稍多（打印进度、dump 数据、异常堆栈刷屏），就会表现为"莫名超时 + 零诊断信息"，Agent 无法自我修正，运维无从定位。这是技能链路最可能的真实故障源。

附带缺陷：真超时分支同样丢弃已产生的输出，超时场景 100% 无诊断线索。

### 问题 B：工具返回给 LLM 的文本无长度上限

`AggregatedToolCallbackProvider.invokeTool()` 直接 `return result`，`ExecuteTool` 返回的子进程全文原样进对话上下文。`MAX_DIAG_READ_BYTES = 64KB`（ExecuteTool.java:48）只用于诊断读，不裁剪返回值。

后果：一次误用（如 `cat` 大文件、脚本刷屏）把数十 KB 文本灌进上下文，Token 成本失控、上下文溢出、后续调用连锁劣化。

### 问题 C：工具入参明文落库并渲染到浏览器（R9 真实违规）

两处真实可达的明文路径，均在工具链路上：

1. **审批单入参原文入库**：`ToolApprovalService.createRequest()` → `req.setArgsJson(toJson(params))`（ToolApprovalService.java:57, 167-172），`args_json TEXT` 无脱敏。且 `approval-center.html:53` 与 `:161` 把它直接渲染给审批人浏览器——泄露面不止数据库，还包括前端。
2. **工具入参进 INFO 日志**：`ToolCallRecorder.recordStart()` 把 `arguments.toString()` 前 50 字符打进 INFO（ToolCallRecorder.java:31-35），调用点 `KnowledgeBaseTool.java:69`。这是 R9「日志禁止记录敏感信息」的字面违规。

项目其它位置已有脱敏约定，但**词表实际存在三套、彼此基本不重叠**，唯独本次两个出口完全没脱敏：

| 词表 | 位置 | 成员 | 用途 |
|---|---|---|---|
| `DatabaseQueryTool.SENSITIVE_COLUMNS` | DatabaseQueryTool.java:58-62 | **11 个**：password, salt, secret, email, phone, mobile, contact_phone, contact_mobile, api_key, access_token, refresh_token | SQL 查询**结果值**脱敏 |
| `SqlSchemaValidator.SENSITIVE_NAMES` | SqlSchemaValidator.java:38-39 | **7 个**：password, passwd, secret, token, api_key, apikey, access_key | SQL 报错文本里**标识符名**脱敏（`mask()` → `[脱敏列]`，:334-335） |
| `JwtSecurityValidator` 弱密钥特征 | JwtSecurityValidator.java:95-97 | 弱口令/占位符特征串 | 启动期密钥强度校验 |

前两套交集只有 password / secret / api_key 三个：`passwd`、`token`、`apikey`、`access_key` 只在校验器有；`salt`、`email`、`phone`、`mobile`、`contact_phone`、`contact_mobile`、`refresh_token` 只在查询工具有。第三套是"密钥强度特征"，语义与"敏感字段名"不同。

## 2. 决策记录

| 决策点 | 结论 | 理由 |
|---|---|---|
| 读流方式 | **独立守护线程边跑边读**，不引入 temp 文件 | `redirectOutput` 到临时文件要处理生命周期、清理、容器内可写目录与权限，且失败模式更隐蔽；守护线程方案无外部资源、超时后流随进程关闭自然结束 |
| 输出保留策略 | **保留头部 32KB（`MAX_OUTPUT_RETAINED_BYTES`）+ 截断标记含总字节数**，超出部分继续读取但丢弃（必须继续读，否则子进程仍会阻塞） | 32KB ≈ 8K Token，是能进 LLM 上下文的上限量级；既有的 64KB 常量服务于"诊断读文件"，不是"喂 LLM"，两者不应混用。保留头部而非尾部：技能脚本的关键结果与首个报错通常在前面，与 `MAX_DIAG_READ_BYTES` 的取值直觉一致 |
| 是否继续保留 `COMMAND_TIMEOUT_SECONDS=60` | 保留不变 | 本次只修读流顺序与体积，不改超时语义（YAGNI，且 60s 与技能实际耗时分布匹配） |
| 超时分支是否返回部分输出 | **返回**：`超时提示 + 已捕获的输出片段` | 超时最需要诊断信息，现状 100% 丢弃是纯损失；改动量约 3 行 |
| 输出上限放在工具层还是守卫层 | **放在 ExecuteTool 内部**（唯一产生无界输出的工具），不建通用出参守卫 | 其余工具已有各自上限（`DatabaseQueryTool.MAX_ROWS=100`、`KnowledgeBaseTool` 的 topK）。为单一工具建通用机制属提前抽象 |
| 脱敏实现形态 | common 新增 `SensitiveDataRedactor`，**纯静态无依赖工具类**，在出口处显式调用 | 与 `JwtSecurityValidator.maskKey()` 同类定位；不引入规则引擎、不引入配置开关（脱敏必须无条件生效，可配置=可被关闭） |
| 脱敏词表统一 | 三套中**前两套取并集**（11 ∪ 7 = **15** 个，交集 3 个）下沉为 common 的单一共享常量 `SensitiveFields.NAMES`，`DatabaseQueryTool`、`SqlSchemaValidator`、`SensitiveDataRedactor` 三方共同引用；`JwtSecurityValidator` 的弱密钥特征**不并入** | 前两套交集仅 3 个词，任一方单独扩充都会静默漂移，正是本次要消除的隐患。JwtSecurityValidator 判定的是"密钥强度是否合格"，语义不同，并进来会让"敏感字段名表"变成语义混杂的二义表 |
| 并集对 `SqlSchemaValidator` 的行为影响 | **接受脱敏范围变宽**（新增 email/phone/mobile/salt/contact_*/refresh_token 等列名也显示为 `[脱敏列]`） | 并集是各旧集合的**超集**，脱敏只变严不变松，既有 `SqlSchemaValidatorTest.sensitiveColumn_appearsAsMasked_notRaw`（用 `passwd`）必然保持绿。**实现后实测修正：原先预估的代价不成立**，见下方 §5.1 |
| 值特征规则 | 补 `sk-[A-Za-z0-9]{8,}`、`Bearer\s+[A-Za-z0-9\-._~+/]{8,}`、`(?i)password\s*=\s*\S+` 三类 | 覆盖命令行参数与 Header 形态，键名规则覆盖不到 `--token sk-xxx` 这类无键名场景。Bearer 用显式字符类而非 `\S+`，避免吞掉尾随标点/空格边界歧义 |
| 脱敏失败时的行为 | **整个字段替换为 `[REDACTED]`**（fail-closed），不落原文 | 与"脱敏是安全边界"的定位一致；与 harness spec §2.3 的结论一致，此处独立成立无需依赖该 spec |
| 先脱敏还是先截断 | **先脱敏后截断** | `ToolCallRecorder` 现状先 `substring(0,50)`，敏感串跨越截断边界会漏脱敏；顺序固定为"脱敏 → 截断" |
| 审批人可读性 | 脱敏**只遮盖 value，保留 key 名与结构**（`{"password":"***"}`） | 审批人需要看到"这次调用带了 password 参数"才能判断是否放行；整条抹掉会让审批门失去意义。**已实测收口**：审批中心列表页 `args-cell` 省略号截断 + `:title` 悬浮全文（approval-center.html:53），详情弹窗全文展示（:161）；`ToolApprovalServiceTest` 断言命令意图（`curl`、域名）与非敏感字段保留，审批判断依据不受损 |
| 存量 `args_json` 历史数据 | **本次不清洗**，列为遗留风险 | 不可逆 DB 写；且历史审批单已看过即无新增暴露，收益低、风险高。若后续有合规要求另案处理 |
| CI 形态 | **不依赖 GitHub Actions**：本地 `scripts/verify.sh` + `core.hooksPath` pre-push 钩子；workflow 文件作为"网络可用时的免费增益"可选后置 | 用户环境 GitHub 经常不通，把质量门禁建在不可达的基础设施上等于没有门禁 |
| R1 依赖方向断言 | **先纠正文档再落断言**（见 §5） | 现有 pom 与 iron-rules.md R1 的链条矛盾，照文档写断言会当场全红 |

## 3. 设计

### 3.1 ExecuteTool 输出链路

`runWithTimeout()` 改为：

```
start()
  → 守护线程持续 read 全量字节流：前 32KB 累积进 StringBuilder，超出后仅累加 totalBytes 计数
  → 主线程 waitFor(60s)
     ├─ 正常退出：join 读线程（上限 2s，防止 close 竞态挂住）→ 按 exitCode 组装返回
     └─ 超时：destroyForcibly() → join 读线程 → 返回「超时提示 + 已捕获输出片段」
```

- 读线程内 IOException（进程被强杀导致流断开）视为正常终止，不打 ERROR 噪音。
- 读线程必须 `setDaemon(true)`，避免 JVM 关闭被卡。
- 返回文本在**超限时**追加固定标记：`（输出共 {totalBytes} 字节，仅返回前 {32768} 字节）`；未超限不加任何装饰，保持既有输出契约不变。
- 线程命名 `execute-tool-output-drain`，便于线程 dump 定位。

### 3.2 SensitiveDataRedactor（common）

```java
public final class SensitiveDataRedactor {
    /** 无条件脱敏；内部异常时返回固定串 [REDACTED]，绝不返回原文 */
    public static String redact(String raw) { ... }
}
```

- 键名规则：JSON 形态 `"key"\s*:\s*"value"` 与 `key=value` 两种形态，key 命中共享敏感名集合 → value 替换为 `***`（保留长度信息不必要，统一 `***`）。
- 值特征规则：`sk-[A-Za-z0-9]{8,}`、`Bearer\s+[A-Za-z0-9\-._~+/]{8,}`、`(?i)password\s*=\s*\S+`。
- 幂等：对已脱敏文本再次 redact 结果不变（由单测锁定）。
- 敏感名常量下沉：`SensitiveFields.NAMES` = `DatabaseQueryTool.SENSITIVE_COLUMNS` ∪ `SqlSchemaValidator.SENSITIVE_NAMES`（15 个，见 §1 表格）。`DatabaseQueryTool` 与 `SqlSchemaValidator` 均改为引用它，**三套词表收敛为一套**（`JwtSecurityValidator` 语义不同，保持独立）。
- 两个消费方的**脱敏形态不同但共用同一词表**：`DatabaseQueryTool` 遮盖结果**值**，`SqlSchemaValidator.mask()` 遮盖标识符**名**（→ `[脱敏列]`）。本次只统一词表来源，不统一输出形态。
**为什么必须同时有"值特征"规则（关键，否则本次脱敏基本无效）**：实测全部工具的入参名为 `command` / `content` / `contentType` / `ext` / `filename` / `filter` / `keyword` / `limit` / `question` / `sql` / `topK`——**没有一个会命中敏感字段名表**。真实风险形态是密钥藏在 `command` 或 `sql` 的**值**里（如 `curl -H "Authorization: Bearer sk-xxx"`、`UPDATE users SET password='…'`）。因此：

- 键名规则（①②）对**当前**工具集几乎不生效，保留是为了防未来新增带 password/token 参数的工具。
- 值特征规则（③）才是本次真正起作用的部分，其覆盖度直接决定脱敏是否达标，单测必须按真实命令形态构造用例。
- 已知无法覆盖的形态：base64 编码后密钥、拆串拼接、非 `sk-` 前缀的自定义密钥。列为脱敏能力边界，不做混淆式补救（无意义且不解决根因）。

- 接入点（**只有这两处**，不做全局拦截）：
  1. `ToolApprovalService.toJson()` 返回前 `redact(...)`。
  2. `ToolCallRecorder.recordStart()`：改为 `redact(arguments.toString())` **再** `substring(0, 50)`。

### 3.3 不做的事

- 不引入 YAML 规则表 / RuleRegistry / checker 枚举（harness spec 已延后）。
- 不改 `agent.approval.enabled` 默认值（仍为 false，application.yml:279）。
- 不改 `AggregatedToolCallbackProvider` 的异常处理与返回语义。

## 4. 验收标准

1. 构造输出 > 64KB 的命令（如 `python -c "print('x'*200000)"`）：命令**正常退出**、不被误判超时、返回头部 32KB + 截断标记与真实总字节数。
2. 构造 60s 不退出但有输出的命令：返回超时提示**且包含已捕获的输出**。
3. 输出 < 32KB 时返回文本与改动前逐字节一致（回归保护，不破坏现有 `ExecuteToolTest` 断言）。
4. 入参为含密钥的真实命令（`command` = `curl -H "Authorization: Bearer sk-…"`）走审批门：`args_json` 中检索不到密钥原文，但 `command` 键名与普通部分保留；审批中心页面能看到"这是一条 curl 命令"，只是密钥被 `***` 替换。
5. `ToolCallRecorder` 的 INFO 日志中检索不到敏感值原文。
6. 人为让 redactor 内部抛异常：落库/落日志字段为 `[REDACTED]`，不出现原文。
7. 词表统一回归：`SqlSchemaValidatorTest` 全绿（其 `passwd` 用例必须仍命中 `[脱敏列]`）；`DatabaseQueryToolTest` 全绿；新增断言证明 `email` 列在校验器侧也被脱敏、`apikey` 在 redactor 侧也被识别（双向证明并集真的生效）。
8. 新增单测全部通过，且只跑受影响的测试类（不跑全仓套件）。

## 5. 附带发现：iron-rules.md R1 与真实 pom 矛盾（需在写断言前先定）

R1 原文（iron-rules.md:5-6）：「依赖方向必须为：common → tenant/document → rag → agent → web → bootstrap」。

按"左侧被右侧依赖"解读，rag 不得依赖 agent。但实测 pom：

| 模块 | 实际依赖的内部模块 |
|---|---|
| rag | **agent**, common, document, mcp-client, tenant |
| agent | common, tenant |
| mcp | **agent**, tenant |
| mcp-client | agent, mcp |
| web | agent, document, rag, tenant, workflow |
| bootstrap | mcp, mcp-client, web |

即 `rag → agent` 与文档方向相反（因为 `AgentTool` / `AgentToolRegistry` 接口定义在 agent 模块，rag 的 `AggregatedToolCallbackProvider` 必须引用它）。**依赖图本身无环**，R1 真正可机器化的部分是"无环"，而不是那条线性链。

结论：任何照抄 R1 文本的 ArchUnit 断言都会当场全红。第 4 项的做法是——**以真实 pom 为准重写 R1 为"分层白名单 + 无环"**，并在 iron-rules.md 记录这次纠正；具体落点见 plan，本文不展开。

### 5.1 实现后实测：并集脱敏不影响 LLM 自我修正（推翻 §3 的预估代价）

写这份 spec 时预估「LLM 收到`缺失列：[脱敏列]`后看不到列名，自我修正提示变弱」。实现后回查调用链，该预估不成立：

1. `buildErrorText` 的 `mask()` 只作用于 `missingTables` / `missingColumns`（SqlSchemaValidator.java:317、328），即**LLM 自己写错、库里根本不存在的名字**。真实列名走不到这个遮罩分支——它若存在就不会进 missing 列表。
2. 因此并集变宽遮蔽的仍是"LLM 凭空编造的名字"，与旧 7 词集合语义一致，只是覆盖面变宽；LLM 本就无法从"不存在的名字"获得修正信息。
3. 真正给修正提示的是 `可用表`（全量未过滤）与 `近似候选`（表名编辑距离前 3），二者均不经 `mask()`。

同时暴露两个**既有问题**（非本次改动引入，本次不修，见 §6）：LLM 全程无列名清单可依据，且结果表头会把敏感列名原样回吐。

## 6. 遗留（本次不做，需显式跟踪）

| 项 | 说明 | 触发时机 |
|---|---|---|
| 审批门同步轮询阻塞调用线程 | `ToolApprovalService.await()` 在 Agent 线程内 `Thread.sleep` 轮询，默认 `timeoutSeconds=300`；Agent 线程池 `core=4/max=8/queue=100`（RagAgentService.java:113-116），按 JDK 语义队列未满不扩容，**有效并发=4**。4 个并发待审批即让后续请求排队 | 当前 `approval.enabled=false` 处于休眠；**启用审批门前必须先做**，届时单独出 spec。**已处置**：`application.yml:278` 审批段补"启用前必读"警示注释，防止误开 |
| 存量 `args_json` 明文 | **2026-10-24 实测盘点后关闭**：全库 8 个租户 schema 共 135 条，逐条按脱敏器同款规则扫描（值特征 sk-/Bearer/password= + 15 个敏感键名），**零命中**——存量全是文件管理/探测类命令，无密钥入参。清洗无对象，决策维持不清洗 | 已关闭，无触发条件；若未来开启审批门后积累了含密钥的真实入参再议 |
| 工具异常被降级为字符串返回 | `invokeTool()` catch-all 返回 `"工具调用失败："`，无指标无告警 | 待有告警需求时 |
| harness 规则引擎 | 见 `2026-10-24-agent-harness-runtime-design.md`（已标延后） | 出现第 4 条真有拦截价值的运行期规则时 |
| **NL2SQL 无列名可依据** | LLM 全程拿不到列名清单：全仓无 NL2SQL prompt 组装器（system prompt 仅通用约束 `AgentConfig.java:96-120`），工具描述只举 2 个表名（`DatabaseQueryTool.java:133`）；`describeTable()`（:281）无 `@Tool`、无调用方，LLM 无法触发。`SqlSchemaValidator` 错误文本只给「可用表 + 表的近似候选」，**无「可用列」**，与 `2026-09-14-nl2sql-tool-hardening-design.md:104` 要求不一致。后果是列名写错基本靠撞 | 出现真实"SQL 反复失败"观测时；正解是补可用列提示（并让 `describeTable` 成为可调用工具），而非回退词表 |
| **敏感列名随结果表头回吐** | `formatResult()` 直接 `String.join(" | ", rows.get(0).keySet())`（`DatabaseQueryTool.java:659`），值被 `maskSensitive()` 遮成 `***`，但**列名本身原样进入 LLM 上下文**。等于向模型确认"该表存在名为 password 的列" | 属既有行为、本次未改动；若要收口需连同表头一并遮名，注意会削弱 LLM 对结果集的理解，需单独评估 |
| **PG 原始报错未脱敏回灌** | `DatabaseQueryTool.java:214` 兜底分支 `"查询失败：" + e.getMessage()` 把数据库原始异常直接返回，绕过 `SqlSchemaValidator.mask()`；PG 报错常含 schema/列名甚至 SQL 片段 | 同上，既有行为。收口方式是在该分支套一层标识符遮蔽，需先确认不吞掉 LLM 修正所需的错误信息 |

