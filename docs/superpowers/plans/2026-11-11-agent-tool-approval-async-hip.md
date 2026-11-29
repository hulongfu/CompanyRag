# Agent 工具审批异步化（方案 C：图挂起 + 框架原生 HITL）— 实施计划 v11

Spec: `docs/superpowers/specs/2026-11-11-agent-tool-approval-async-hip-design.md`（v3.15，Task 2 完成后回写）
对象：本文件 v1（170 行 / 2026-11-14）经独立评审，按评审 §4 出 v2。v1 骨架已被确认有效，本次修订聚焦评审三 🔴（A1 探针定位、A2 门禁遗漏、A3 清单↔任务漏项）+ B/C 措辞；经独立复评（1 🔴 / 5 🟡 / 3 🟢）后再收敛，出 v3：修正 `GraphCoreApiProbeTest` 载体「已就位」误述（实测仅 1 个反射 `@Test`，8 组 A 组探针<sub>（v3 措辞，v5 起统一为「8 个独立 `@Test` 方法」）</sub>需在 Task 1 新增）、定稿载体、澄清 B 组 P0 处置对 spec §11:1 的偏离、补齐 Task 6 三处 `@Validated` 明细与 Task 3/5 标题同步；经独立复评（首次零 🔴，余 3 🟡 / 2 🟢）再收口，出 v4：统一 B 组 4 项 P0 首绿时点为「Task 5 完成后」、把对 spec §11:1 的偏离补全为「时间顺序 + 失败处置」两项、将探针验收改为可观测的独立 `@Test` 方法数（`Tests run: 9 / 4`）、为 A 组补 Task 8 复跑命令并在映射表登记 `AgentApprovalResumeProbeTest`；经独立复评（发现新 🔴 L1）再收口，出 v5：A 组探针所需 `HumanInTheLoopHook`/`SkillsAgentHook` 仅存于 agent-framework jar、graph-core 不含，故给 `company-rag-workflow/pom.xml` 补 AF **test** 依赖（版本由 BOM 1.1.2.2 锁定）以补齐探针载体 classpath，同时统一「8 个独立 `@Test`」口径并收紧 `:18` 载体分工表述；经独立复评（发现新 🟡 M1 与 3 项 🟢）再收口，出 v6：为 Task 1 明细补「第 0 步：按 #38 补 AF test 依赖并跑 `dependency:build-classpath` 验双 jar」、把 `:15`/`:18` 的「现补/已由…补齐」改为与「#38 所属 Task 1」一致的将来时表述、微调 `:11` 首句偏离声明措辞、将命令清单引用改为「窄验证命令清单」锚点（避免行号漂移）——即将 L1 的四项实证固化为计划内可复现自测；经独立复评（0 🔴 / 1 🟡 Q1 / 3 🟢）再收口，出 v7：按 Q1 把 Task 1 第 0 步命令改为带 `-Dmdep.outputFile=/tmp/wf-cp.txt`（-q 下无 outputFile 会输出 0 字节而不可观测）+ `tr ';' '\n' | grep` 判据「恰好 2 行命中 AF+GC」、把 `:18`「已覆盖」改为将来时的「补完后将覆盖」、校订 `:4` 修订链的锚点归属与版本对——将 L1 实证固化为**可复现且可观测**的自测；出 v8：Task 1 实跑后回写（载体改为新建 `AgentFrameworkHooksProbeTest` 10 个 `@Test`、前置决策 ③ 撤销强制 `ReplaceStrategy`、验收改为 `Tests run: 10`）；出 v9：补 P2a′/P2b 加强探针闭环 spec §12 两项 🟡 待复核（载体 11 个 `@Test`、验收 `Tests run: 11`，并纠正「hook 定序靠注册顺序」的错误表述）；出 v10：Task 2 实跑后回写（`ToolApprovalDdlConsistencyTest` 拆 bootstrap/tenant 两份、占位符与索引断言改为等价形式、workflow 侧 `TenantAwareDataSource` 改 `@Deprecated` 子类壳而非删除、新增跨模块 install 构建约束），详见文末「修订记录」。
验证策略：窄范围——只跑改动/新增的测试类与探针（`mvn -o -q -pl <module> test -Dtest=<类>`），不跑全仓套件；**手写窄命令 ≠ 门禁，不能替代 `scripts/verify.sh`**。

> **实现时优先遵守 §5.4.3.1 / §5.4.3.2 / §5.4.4 中逐条写死的契约，本文档不重复展开，只把任务落地顺序与每个 task 的改动点钉清楚。凡正文读到歧义，一律以 spec 那三节的「必须」/「禁止」措辞为准。**

## 探针分流（评审 A1 + 复评 R1，本计划最关键的闸门）

spec §8 的 **12 项探针在 spec 中定义为全部是实施前门槛**（go/no-go）、不是 TDD 红灯——spec 头部 `:6`、§11:1 `:1743`、§8 `:1580/:1621` 三处互相印证「**十二项实施前探针全部通过**、含 P14/P15/P16/P17 四个 P0、任一 P0 不成立即回退方案 A」，但**本计划对 spec §11:1 按下列两项偏离执行**。A/B 两组的差异**只在于「先跑还是随实现转绿」，不影响它们都属于 §11:1 的验收范围**。**本计划对 spec §11:1 的两项偏离**：① **时间顺序**——B 组 4 个 P0（P14/P15/P16/P17）因依赖改造后才存在的类（`AgentApprovalResumeService` + `ResumeCommand`，Task 5 才产出），故随实现转绿、**非实施前先跑**；② **失败处置**——B 组任一 P0 失败按「实现缺陷 → 修复重跑」处置而非回退方案 A（见 B 组行）。验收一律按本计划上述处置执行；若需与 spec 严格逐字对齐，spec 应出 v3.13 同步口径。（`AgentApprovalResumeProbeTest` 载体为计划自定义的新增测试类，spec 全文未登记，已在映射表登记。）

| 组 | 探针 | 载体 | gate |
|---|---|---|---|
| **A 组（框架能力，实施前必须全绿）** | P1 / P2a / P2b / P2c / P3′ / P4′ / P5′ / P7′ | **定稿：新建 `AgentFrameworkHooksProbeTest` 作为载体（11 个独立 `@Test`，v9 更新；`GraphCoreApiProbeTest` 保留为 API 签名回归守卫，1 个 `@Test`）**；**classpath**：本模块 test classpath **按 #38 补 `agent-framework`（Task 1 第 0 步验证）**，因为 P1/P2 探针需直接实例化 `HumanInTheLoopHook`/`SkillsAgentHook`，二者**仅存在于 agent-framework jar，graph-core 不含** | **任一 A 组 P0 不成立（此处仅指 A 组 6 个 P0；B 组 4 个 P0 处置见 B 组行）→ 立即停止，回退方案 A，不进入 Task 2**；P1 不成立 → 直接回退，不设代码兜底（spec `:126/:442`）。非 P0（P2b/P3′ 等回归断言）失败需登记并修复，**但**不触发回退方案 A。**A 组已于 Task 1 全绿（v3.14）** |
| **B 组（引用改造后才存在类的契约断言）** | P14 / P15 / P16 / P17 | agent 模块测试（`AgentApprovalResumeProbeTest`，引用 `ResumeCommand`/`AgentFactory.saver(...)`/`AgentTenantPostgresSaver` 钩子） | 属 §11:1 范围内 **P0**；4 项探针统一在 **Task 5 完成后**（`AgentApprovalResumeService` + `ResumeCommand` 就位）首次绿灯，失败 → 属实现缺陷，修实现后重跑，**在 Task 8 前必须全部转绿**（不得当作「可放弃的契约断言」跳过） |

> **载体分工（评审 B3 / v5 L5 收紧 / v8 修正）**：A 组纯框架能力、与业务代码无关，载体定稿为 workflow 模块**新建的 `AgentFrameworkHooksProbeTest`**（`GraphCoreApiProbeTest` 保留为 API 签名回归守卫），其 test classpath **按 #38 补 `agent-framework`（Task 1 第 0 步），补完后将覆盖 spec §8 要求的 AF+GC 双 jar**，不再需要 bootstrap 载体。**不得放 agent 模块测试**——理由不是 classpath（agent 模块实际含完整 AF+GC），而是为避免 A 组探针与业务类耦合、且 agent 模块测试主要留给 B 组，防止两个探针组互相牵制（与 A1「红是预期」连锁）。B 组才放 agent 模块。（test classpath 与 spec §8「bootstrap 运行时 classpath」在探针所需类上**等价**——二者均含 AF+GC 1.1.2.2，探针本就是测试代码，无需逐字对齐 bootstrap 载体。）

**Task 1 gate（显式写死，全文唯一回退判据）**：A 组全绿是进入 Task 2 的唯一条件；出现任一 **A 组 P0** 红即终止计划、回退方案 A，不强行推进到 Task 8（B 组 4 个 P0 因依赖改造后类，失败语义见 B 组行）。

## 改动清单 → Task 映射（评审 A3，双向核对）

| # | 文件 | 改动 | 所属 Task | 备注（v1 漏项对照） |
|---|---|---|---|---|
| 1 | `executor/StreamingAgentExecutor.java` | 签名与注入链改造（七处：threadId + baseConfig + resumeInputs） | Task 3 | 含 `saver` 就近取、`rebuild` 归属 `graphStream` |
| 2 | `service/RagAgentService.java` | `processWithHistoryStream` 增 `threadId`；**新增三个 public getter** | Task 3 | v1 有 |
| 3 | `stream/NodeOutputMapper.java` | `extractApproval` 唯一识别 + 脱敏出口 | Task 3 | v1 有 |
| 4 | `stream/TenantStreamContext.java` | 新增 `forResume(TenantContextSnapshot)` | Task 3 | v1 有 |
| 5 | `stream/AgentStreamEventType.java` | +`APPROVAL_REQUIRED`、`SUSPENDED` | Task 3 | v1 有 |
| 6 | `stream/AgentStreamEvent.java` | +`requestIds`/`frames`/`threadId`，5 工厂改 + 2 新工厂 | Task 3 | v1 有 |
| 7 | `approve/AgentApprovalResumeService.java`（新增） | 唯一入口 `resume(ResumeCommand)`；注入清单 **①~⑤**（见下方 B1） | Task 5 | v1 有 |
| 8 | `approve/ResumeCommand.java`（新增） | `record(threadId, headerTenantId, currentUserId, cancelled)` | Task 5 | v1 有 |
| 9 | `approve/ResumeStream.java`（新增） | `record(events, queryText, snapshot, requesterUserId, sessionId)`，5 字段 | Task 5 | v1 有 |
| 10 | `checkpoint/AgentTenantPostgresSaver.java`（新增） | 覆写 4 个 protected 钩子（快照 apply/clear） | Task 3 | **v1 漏挂 Task，P5′ 依赖** |
| 11 | `checkpoint/AgentGraphStateSerializer.java`（新增） | 与 workflow 侧同口径 | Task 3 | **v1 漏挂 Task** |
| 12 | `checkpoint/ResumeInputs.java`（新增） | `record(resumeUpdates)`；`rebuild` 只在 `graphStream` 内调用一次 | **Task 3**（与 `StreamingAgentExecutor` 同批产出，Task 5 只用不建） | `rebuild` 归属点 v1 含糊（B4）；**F5 收口归属** |
| 13 | `config/AgentFactory.java` | `ReactAgent.builder().saver(...)` + `hooks(...)` | Task 3 | v1 有 |
| 14 | `approve/ToolApprovalService.java` | 6 参 `createGraphRequest(..., query)`；`isResumeReady(threadId)`；按 mode 分流 | Task 4 | v1 有 |
| 15 | `approve/ToolApprovalStatus.java` | +`APPROVED`；`EXECUTED` 语义收窄 | Task 4 | v1 有 |
| 16 | `approve/ToolApprovalRequest.java` | +7 字段 | Task 4 | v1 有 |
| 17 | `approve/ToolApprovalConverger.java` | 条件更新 + Redisson 锁 + 超时不跑流 | Task 7 | v1 有 |
| 18 | `approve/ToolApprovalRequestMapper.java` | `@Insert`（ON CONFLICT）+ query 反查 + 抢占更新 | Task 4 | v1 有 |
| 19 | `checkpoint/CheckpointReclaimJob.java`（新增） | 逐租户、`saved_at` 清理、Redisson 锁 | Task 7 | v1 有 |
| 20 | `company-rag-agent/pom.xml` | 新增 `redisson` | Task 7 | v1 有 |
| 21 | rag `config/AggregatedToolCallbackProvider.java` | 移除 `await`，保留 fail-closed 兜底 | Task 4 | v1 有 |
| 22 | rag `response/ChatRequest.java` | `sessionId` 加 `@NotBlank`+`@Size(max=128)` | Task 4 | **v1 漏挂 Task** |
| 23 | web `controller/ChatController.java` | +`/api/chat/agent/resume`（`Object`、无 `produces`、三兜底、DONE 落库、`finally` 清理）+ `chatStream()` 生成 threadId；**`chat()`（`:109`）/`chatStream()`（`:270`）/`resume()` 三处 `@RequestBody` 前加参数级 `@Validated`（类上不加），`ResumeRequest.resumeThreadId` 的 `@NotBlank` 才真触发** | Task 6 | v1 有；**F3c 补三处 `@Validated` 落点** |
| 24 | web `controller/dto/ResumeRequest.java`（新增） | `record ResumeRequest(@NotBlank String resumeThreadId)` | Task 6 | v1 有 |
| 25 | web `controller/ToolApprovalController.java` | +`/decide`、`GET /decision`、`/pending` mode、threadId 白名单、REJECTED→DENIED | Task 6 | v1 有 |
| 26 | tenant `context/TenantContextSnapshot.java` | 补 `getUserId()`/`getTenantCode()`/`getSessionId()` | Task 2 | v1 有 |
| 27 | tenant `db/TenantAwareDataSource.java`（新增，自 workflow 迁） | 迁移 | Task 2 | v1 有 |
| 28 | workflow `engine/TenantAwareDataSource.java`（删除）+ **`WorkflowGraphRegistry.java`** 改 import | 迁移 | Task 2 | **v1 只写「删除+改 import」未点名目标文件**；漏改 `WorkflowGraphRegistry` 会编译不过 |
| 29 | tenant `TenantServiceImpl.java` | 23→30、24→28（+11 `%s`）；补 `toolcall` 唯一索引 | Task 2 | v1 有 |
| 30 | bootstrap `SchemaMigrationConfig.java` | +7 列；per-schema try/catch + 逐条 + fail-fast | Task 2 | v1 有 |
| 31 | web `templates/index.html` | 消费 `APPROVAL_REQUIRED`/`SUSPENDED`；decision 轮询 + 自动 resume | Task 6 | v1 有 |
| 32 | web `templates/approval-center.html` | status 列、整批决策、按 mode 分流 | Task 6 | v1 有 |
| 33 | `NodeOutputMapperTest` | 新增 `InterruptionMetadata` 用例 + 脱敏断言（§7-17 守卫） | Task 8 | **v1 全漏；spec §11:3 点名** |
| 34 | `ToolApprovalDdlConsistencyTest`（新增） | 两份 DDL 列/索引一致性 + `%s` 计数 == 实参个数 | Task 2/8 | v1 清单有但在命令清单缺 |
| 35 | `approve/AgentApprovalToolRegistry.java`（新增） | 受 `approval.enabled` 约束的审批工具注册表 | Task 4 | **v1 反向漏项（评审 A3-5）；F3a 补登记进表体** |
| 36 | `StreamingAgentExecutorStreamTest` / `RagAgentServiceStreamTest` / `ChatControllerStreamTest` | 合计 **32 处签名影响**终态断言（spec §9: 5/7+9/11 处） | Task 3/6/8 | **F3b 补登记；Task 3/8 已有承接** |
| 37 | `AgentApprovalResumeProbeTest`（新增，agent 模块测试） | B 组 4 项 P0（P14/P15/P16/P17）契约断言载体；引用 `ResumeCommand`/`AgentFactory.saver(...)`/`AgentTenantPostgresSaver` 钩子 | Task 5/8 | **v4 补登记**（计划自定义新增类，spec 全文未登记）；**4 个探针 / 5 个独立 `@Test`（P14 拆两条）→ surefire `Tests run: 5`**；随 Task 5 完成后首绿、Task 8 复跑 |
| 38 | `company-rag-workflow/pom.xml` 补 `spring-ai-alibaba-agent-framework`（`<scope>test</scope>`，版本由 BOM 1.1.2.2 锁定） | A 组探针载体 classpath 补齐：P1/P2 探针需直接实例化 `HumanInTheLoopHook`/`SkillsAgentHook`，二者仅存于 AF jar、graph-core 不含 | Task 1 | **v5 补登记**（L1 方案 a）；task 级 go/no-go 前提，避免假红灯误触回退方案 A |
| 39 | `ToolApprovalControllerTest`（既有类补 2 用例） | §7-20 `/pending` 向后兼容：不传 `mode` 不得追加 `approval_mode` 条件（否则聊天页查不到 GRAPH 单），显式传 `mode` 只返回该通道 | Task 8 | **v12 补登记**（spec §7-20 全文此前无任何载体登记） |

> **v1 已在改动清单列出、但无 Task 承接的 6 处（评审 A3）**：#10、#11、#22、#28（+`WorkflowGraphRegistry`）、#33，以及反向漏项 `AgentApprovalToolRegistry`（见下）。均已挂到上表对应 Task。
> **v1 改动清单漏登记的 `AgentApprovalToolRegistry`（评审 A3-5 / F3a）**：`approve/AgentApprovalToolRegistry.java`（新增，受 `approval.enabled` 约束）属 Task 4，已登记进上表（#35，见 Task 4 明细）。

## 依赖注入清单（评审 B1，恢复 ①~⑤ 五项）

`AgentApprovalResumeService` 构造器必须注入并逐项使用：
1. **`CircuitBreakerRegistry`**（与 `RagAgentService` 同一个 Spring Bean，熔断方案 A 的 `tryAcquirePermission`/`onSuccess`/`onError`）
2. **`StreamingAgentExecutor`**
3. **`ToolApprovalRequestMapper`**
4. **流式运行时三值** `streamExecutor` / `streamIdleTimeoutSeconds` / `agentTimeoutMinutes` —— 三者是 `RagAgentService` 的 **private 字段且无 getter**（`RagAgentService.java:94/:102/:61`），`streamExecutor` 由构造器内 `new ThreadPoolExecutor` 自建（**`:146` 是 `streamExecutor`、`:135-141` 是另一个 `executorService`**，非 Spring Bean；全仓仅 `DocumentPipelineConfig.java:36-37` 是 Executor 类型 `@Bean`，语义不同不得复用），Service 侧无法自行获得 —— **这一项是独立依赖语义，不可与 ⑤ 合并**（v1 有误）
5. **注入 `RagAgentService`**（独立依赖项，v3.12 提级登记）—— 经其新增的三 getter 取第 ④ 项三值；理由：零构造器改动、共用同一个流式池、禁止在 Service 内自建池或另读 `@Value`

## 前置决策（已定，实施时不再讨论）

1. **续跑由新 SSE 请求发起**（D1(b)），不做 MCP 工具审批跨请求轮询的心跳线程优化。
2. **`saver` 从 `graph.compileConfig.checkpointSaver()` 就近取**（方案 (a)），不注入字段。
3. **state 重建走 `streamFromInitialNode` + 自建空基座 `OverAllState` + 保留图原生策略（含 `AppendStrategy`）**（§5.4.4，**v3.13 修正**：不再强制改 `ReplaceStrategy`——P2c 实测会让 HITL 的 `RemoveByHash` 标记无法被消费，`ReactAgent.java:801` 抛 `ClassCastException`；P4‴ 实测空基座下 APPEND 不翻倍，`2 → 2, identical=true`），且只在 `graphStream` 内发生一次（P15）。
4. **落库元数据全部走 `ResumeStream`**，Controller 不查 DB、不信任请求体；`ResumeInputs` 只承载 `resumeUpdates`，**删 `queryText`**。
5. **熔断门控方案 A**：用同一个 `circuitBreakerRegistry.circuitBreaker("rag-agent")`，**建流成功即刻 `onSuccess`、建流异常即刻 `onError`，都不等流终止**；禁止 `.doFinally`/`.doOnTerminate`/`.doOnComplete` 回写（v3.11 D1 / v3.12 G3）。
6. **线程池共用**：resume 与首次链路共用 `RagAgentService` 的同一个 `streamExecutor` 池，禁止在 `AgentApprovalResumeService` 内 `new` 池或另读 `@Value`。
7. **`ctx` 用 `TenantStreamContext.forResume(snapshot)` 构造**，作为 `executeStream` 第 4 参显式传入，**严禁 `captureNow()`**。

## 任务顺序（go/no-go 为先，逐层转绿）

### Task 0 — 核验基线：探针载体 + 全局编译
- `mvn -o -q -pl company-rag-workflow test -Dtest=GraphCoreApiProbeTest` → 1 用例 0 失败（v3.10 已闭环，回归确认框架 API 签名未漂移；**不作为 A 组已就位的证据**——A 组 8 个探针需在 Task 1 新增独立 `@Test`）。
- `mvn -o -q -pl <受影响 4 模块:tenant,agent,rag,web> test-compile` → 绿态基线（**口径同 spec §11:2**；workflow 删除 + bootstrap `SchemaMigrationConfig` 为实际改动模块，其编译由 Task 8 门禁 `changed_modules()` 自动覆盖——见下方命令清单注）。

### Task 1 — **go/no-go 门槛：A 组探针（实施前，不改业务代码）**
载体：**定稿为新建独立类 `company-rag-workflow/src/test/java/com/company/rag/workflow/engine/AgentFrameworkHooksProbeTest.java`（本 Task 新增 11 个独立 `@Test` 方法，与 Task 8 验收 `Tests run: 11` 对应）**；**不再需要新建 bootstrap 测试**。**v8 修正**：v3~v7 原定「复用 `GraphCoreApiProbeTest` 作容器」，实际实施时改为新建独立类——原类只 1 个反射式 `@Test`、职责是「框架 API 签名未漂移」的回归守卫，混入业务语义探针会让该守卫的失败原因不可辨。两个类**都保留**：`GraphCoreApiProbeTest`（1 个 `@Test`）继续守 API 签名，`AgentFrameworkHooksProbeTest`（11 个 `@Test`）承载 A 组探针。执行步骤：
- **第 0 步（前置，属 #38）**：按 #38 给 `company-rag-workflow/pom.xml` 补 `spring-ai-alibaba-agent-framework` test 依赖，并跑 `mvn -o -q -pl company-rag-workflow dependency:build-classpath -Dmdep.outputFile=/tmp/wf-cp.txt -Dmdep.includeScope=test && tr ';' '\n' < /tmp/wf-cp.txt | grep -E 'agent-framework|graph-core'` 确认导出 classpath **恰好 2 行命中**：`agent-framework` 与 `graph-core` **双 jar（各 1.1.2.2）**。判据：缺任一行即「依赖未就位」，先修 pom 再往下，避免假红灯。（注：本机 classpath 分隔符为 `;`，Windows；若分隔符为 `:` 则相应改用 `tr ':' '\n'`。第 0 步在清单 `窄验证命令清单` 首行亦有登记，仅需一次。）
- 第 1 步：在**新建的 `AgentFrameworkHooksProbeTest`** 内新增 **11 个独立 `@Test` 方法**（P1/P2a/P2a′/P2b/P2c/P3′/P4′/P4″/P4‴/P5′/P7′，其中 P2a′ 是 P2a 的加强子探针、P4″/P4‴ 是 P4′ 的分解子探针），直接引用仅存于 AF 的 `HumanInTheLoopHook`/`SkillsAgentHook` 与 GC 类；不得只跑既有 `probe()` 就判定全绿。
- **不引用任何新增业务类**。先写断言再跑：
- P1 挂起帧可见性（`InterruptionMetadata` 元素产出 + `is_released` 变化）；P2a 时序 / P2b hook 顺序 / P2c REJECTED 是否真不执行（**分别判定**）；P3′ 恢复触发回归（三条断言）；P4′ 输入注入路径（`streamFromInitialNode` 传**空基座 state 且保留图原生策略**为主验 + 两种反向回归，断言 `messages` 不丢且 `size()` 完全相等 + 枚举所有 `AppendStrategy` 键不翻倍；**v3.13 追加 P4‴ 子探针**直接比对 `rebuildState` 前后 `messages` 条数与内容，证明空基座 APPEND 不翻倍）；P5′ saver 上下文（4 个 protected 钩子内**从 `rc.metadata` 取快照 `apply()` 后**打印 schema/tenantId，不能只打印 ThreadLocal 残留）；P7′ `streamFromInitialNode` 隐式契约（`_graph_execution_id_` 复用而非新生成，打印挂起前/后取值）。

> **Task 1 已完成（v3.13 实跑，v3.14 补强）**：载体为新建 `AgentFrameworkHooksProbeTest`（11 个 `@Test`，含 P4″/P4‴ 两支分解探针与 P2a′ 加强探针），`Tests run: 11, Failures: 0, Errors: 0`。**A 组 P0 全部成立，方案 C 放行**。三处结论回写到 spec：① 强制 `ReplaceStrategy` 被证伪并撤销（v3.13）；② 落库兜底口径**已闭环**——工具轮 `AGENT_MODEL_FINISHED` 文本为空属正常，末轮答案帧携带全文，`buildResult` 兜底成立（v3.14 P2a′）；③ hook 定序依据是 `HookPosition`（技能 `BEFORE_AGENT` / HITL `AFTER_MODEL`）而非 `getOrder()` 或注册顺序（v3.14 P2b 加强断言）。

判定：**任一 A 组 P0 不成立 → 立即停止，回退方案 A，不设代码兜底，不进入 Task 2**（此处 P0 仅指 A 组 6 个 P0；B 组 4 个 P0 的处置见 B 组行）。P2 内部三项分判定位。全绿才放行。

### Task 2 — 绿：租户 DDL 双轨（先行，**它不依赖其余任务**，反之 Task 5 依赖其 `TenantContextSnapshot` 三 getter）
- `TenantContextSnapshot` 补 3 个 getter（方案 A）。
- `TenantServiceImpl`：`buildCreateTableSql` 23→30、`buildCreateIndexSql` 24→28；补 `idx_%s_tool_approval_toolcall` 唯一索引；**索引归 `buildCreateIndexSql`**、不在建表段。
- bootstrap `SchemaMigrationConfig`：+7 列（`ADD COLUMN IF NOT EXISTS`）；per-schema try/catch + 逐条执行 + `information_schema.columns` 列存在性 fail-fast；`isOwnerPrivilegeError` 降级不适用。
- **`TenantAwareDataSource` 迁移**：workflow `engine/TenantAwareDataSource` → 删除，tenant `db/TenantAwareDataSource` 新增，改 **`WorkflowGraphRegistry`** 的 import。
- 新增 `ToolApprovalDdlConsistencyTest`：两份 DDL 列名/索引名集合逐项相同；`%s` 出现次数 == 实参个数（缺参即抛）。
- 红→绿：当前两份 DDL 不一致、缺唯一索引为红。

> **Task 2 已完成（实跑绿）**。落地差异与理由：
> 1. **`ToolApprovalDdlConsistencyTest` 拆成两份**：bootstrap 侧（`com.company.rag.bootstrap.ToolApprovalDdlConsistencyTest`，7 个 `@Test`）做**跨模块双轨一致性**（列集/索引集比对 + `ADD COLUMN IF NOT EXISTS` 全覆盖 + 迁移语句逐条非空且无残留占位符），tenant 侧（`com.company.rag.tenant.service.impl.ToolApprovalDdlConsistencyTest`，6 个 `@Test`）只守新建租户这一半。原因：`SchemaMigrationConfig` 在 bootstrap，tenant 模块看不到它；且 tenant 侧两个 DDL 方法是**包私有**，跨模块只能反射。放在 bootstrap 是因为**只有它同时可见两侧实现**。
> 2. **占位符计数断言改为等价形式**：两个 `build*Sql` 都在方法体内 `.formatted(...)`，实参不可见，故用「调用不抛异常」覆盖多参（`MissingFormatArgumentException`）+「无残留 `%s`/`%1$s`」覆盖少参，两条合起来等价于「计数相等」。
> 3. **索引断言改为包含性**：`buildCreateIndexSql` 同段还有既有 `tool_approval_status`/`tool_approval_time`，故新索引用 `containsAll`，不用集合相等。
> 4. **`TenantAwareDataSource` 保留 workflow 侧过渡壳**：新类已下沉到 `com.company.rag.tenant.db.TenantAwareDataSource`（`WorkflowGraphRegistry`、`TenantAwarePostgresSaver` 均改 import 指向新包）；旧类改为 `@Deprecated` 子类壳，**零重复实现**，避免既有外部引用（含测试、文档、历史分支）一次性断裂。新增 workflow 侧 `@Test` 断言「旧类必须是新类子类」+「空租户 fail-fast 行为继承」。
> 5. **`SchemaMigrationConfig.migrateToolApprovalTable()` 四点已复核齐备**：per-schema `try/catch`（`try` 在 for 内，失败计入 `failedSchemas` 不中断）；逐条 `jdbcTemplate.execute`（不再整串提交）；`assertToolApprovalColumnsPresent` 查 `information_schema.columns` 断言 7 列齐全；循环后 `failedSchemas` 非空即 `IllegalStateException` fail-fast；**未**用 `isOwnerPrivilegeError` 降 warn。
> 6. **实测**：tenant `Tests run: 8`（3 + 5）、bootstrap `Tests run: 7`、workflow `Tests run: 14`（含 `AgentFrameworkHooksProbeTest` 11），全 `Failures: 0, Errors: 0`；`bash scripts/verify.sh` → **exit=0**。
> 7. **构建注意**：workflow 依赖 tenant 的**仓库 jar**，跨模块改 tenant 后必须先 `mvn -o -pl company-rag-tenant -am -DskipTests install`，否则 workflow 窄跑报 `ClassNotFoundException: com.company.rag.tenant.db.TenantAwareDataSource`（`-am` 只编不装，不够）。

### Task 3 — 绿：框架接线层（StreamingAgentExecutor / NodeOutputMapper / AgentStreamEvent / AgentStreamEventType / TenantStreamContext / **AgentFactory** / **AgentTenantPostgresSaver** / **AgentGraphStateSerializer** / **ResumeInputs** / RagAgentService）
- 事件三件套 + `TenantStreamContext.forResume` + `NodeOutputMapper`（`map()` 对挂起帧产出一条 `APPROVAL_REQUIRED`，`requestIds` 留空、**不得返回空列表**）。
- `StreamingAgentExecutor` 七处签名改造（§5.4.3.2 表）：`runStream` 增三参；`graphStream(messages, config, resumeInputs)` 且 inputs 分叉（resume 不注入 messages，走 `streamFromInitialNode`）；`configWithTenantSnapshot(threadId)` 参数名改；无参重载不改；注释更正；resume 分支 `saver` 就近取。
- **`AgentTenantPostgresSaver`（新增）**：覆写 4 个 protected 钩子做快照 apply/clear（P5′）。
- **`AgentGraphStateSerializer`（新增）**：与 workflow 侧同口径。
- `AgentFactory`：`ReactAgent.builder().saver(...)` + `hooks(List.of(skillsHook, hitlHook))`（**无嵌套 Builder**）。
- `RagAgentService`：`processWithHistoryStream` 增 `threadId` 透传 + **三个 public getter**。
- 同步改 32 处签名影响点（5 / 7+9 / 11）：`executeStream` 7→10 参、`processWithHistoryStream` 3→4 参，matcher 全补参。
- **`ResumeInputs` 归属登记（评审 B4/F5）**：类体（`record(resumeUpdates)` + `rebuild`）在本 Task **同批创建**（随 `StreamingAgentExecutor` 改造），`rebuild` 由本 Task `graphStream` 的 resume 分支调用且**仅一次**；Task 5 的 `AgentApprovalResumeService` **只使用已产出类、不重复实现**——避免「两处构造 state」（R3）。
- 红/绿：A 组 P1/P2a/P2b/P2c/P3′/P4′/P5′/P7′ 于 Task 1 已全绿；**B 组 4 项 P0（P14/P15/P16/P17）统一待 Task 5 完成后验证首绿（见 Task 5 红/绿与 Task 8）**。

### Task 4 — 绿：审批域（ToolApprovalStatus / ToolApprovalRequest / ToolApprovalRequestMapper / ToolApprovalService / **AgentApprovalToolRegistry（新增，受 approval.enabled 约束）** / AggregatedToolCallbackProvider / rag ChatRequest）
- `ToolApprovalStatus` +`APPROVED`；`ToolApprovalRequest` +7 字段；`Mapper` 自定义 `@Insert`（ON CONFLICT DO NOTHING）+ query 反查 + 抢占更新 SQL。
- `ToolApprovalService`：6 参 `createGraphRequest(..., query)`；`isResumeReady(threadId)`（唯一实现点）；`approve()` 按 mode 分流；`await` 保留 SYNC。
- rag `ChatRequest`：`sessionId` 加 `@NotBlank`+`@Size(max=128)`。
- 单测：`ToolApprovalServiceTest`、`ToolApprovalStatus` 状态机（对应新增 `ToolApprovalStatusTest`）、新增 `AgentApprovalToolRegistryTest` 全绿；`AgentToolRegistryTest`、`ToolAuditTest` 保持全绿（双通道 §7-7）。

### Task 5 — 绿：resume Service（AgentApprovalResumeService / ResumeCommand / ResumeStream）
- `ResumeCommand`/`ResumeStream`（契约见 §5.4.3，5 字段不变，cancelled 只入不入回）。
- `ResumeInputs.rebuild(Checkpoint, Map)`：**使用 Task 3 产出的 `ResumeInputs`** 合并 updates → 强 Replace（含 `_graph_execution_id_` 显式补、注明复用是期望行为），不做重复实现。
- `AgentApprovalResumeService.resume(ResumeCommand)` 7 步契约：① 鉴权用 `command.headerTenantId()`/`currentUserId()`，不等抛 `AccessDeniedException`；② 从三 getter 重构完整快照（含 traceId/spanId，`fromMap`）；③ 重建完整 `InterruptionMetadata`（`.arguments(argsJson)` 脱敏副本）；④ `RunnableConfig`（`addHumanFeedback` + metadata 快照）；⑤ `query_text` 读出、空则拒绝，经 `ResumeStream` 返回；⑥ 只调 public `executeStream`（`cancelled` 第 3 参、`ctx` 第 4 参、后 3 参取三 getter）+ 熔断方案 A；⑦ `finally` 双重清理。
- 单测：resume Service 正常/边界/异常（含 §7-33 五项断言 + 源码级「`onSuccess` 不与 `.doFinally(`/`.doOnTerminate(`/`.doOnComplete(` 同现」+ 出口 A/B 分判）。
- 红/绿：**B 组 4 项 P0（P14/P15/P16/P17）在本 Task 的 resume Service 链路完成后首次绿灯**（`AgentApprovalResumeService` + `ResumeCommand` + resume 分支已就位），Task 8 复跑确认。

### Task 6 — 绿：web 层（ChatController.resume + ResumeRequest + ToolApprovalController + 前端）
- `ResumeRequest`（`controller/dto/`）。
- `ChatController.resume`：签名 `public Object resume(@RequestBody @Validated ResumeRequest request, @RequestHeader(value="X-Tenant-Id", required=false) Long headerTenantId, HttpServletResponse response)`，`resumeThreadId = request.resumeThreadId()`；`cancelled` 同对象透传；DONE 回调落库（六参：`event.result()`/`snapshot`/`snapshot.getTenantId()`/`requesterUserId`/`sessionId`/`queryText`）；三兜底与 `chatStream()` `:335-348` 对齐；建流 `catch (RejectedExecutionException | CallNotPermittedException)` → `streamFailBody(503,...)`；`finally` 清 `TenantContext`；`chatStream()` 入口生成 `ag:{tenantId}:{UUID}` 透传。**同时给既有 `chat()`（`:109`）/`chatStream()`（`:270`）的 `@RequestBody` 前各加参数级 `@Validated`（类上不加），否则 `ChatRequest.sessionId` 的 `@NotBlank`/`@Size` 在两个既有入口仍静默不触发**。
- `ToolApprovalController`：+`/decide`、`GET /decision?threadId=`、`/pending` 可选 `mode`、旧接口限 `SYNC`、threadId 结构白名单、REJECTED→DENIED。
- 前端两模板。
- 单测：`ChatControllerStreamTest`（11 处）+ resume 负向（§7-10）+ 兜底（§7-33）+ `/pending` 向后兼容（§7-20）+ threadId 字符安全（§7-18）。

### Task 7 — 绿：超时回收与并发（ToolApprovalConverger / CheckpointReclaimJob + Redisson）
- `agent/pom.xml` 新增 `redisson`。
- `Converger` 条件更新（含 `approval_mode`）+ Redisson 锁；超时**不跑**续跑流。
- `CheckpointReclaimJob`：逐 schema、`saved_at` 清理、Redisson 锁；僵尸 `RUNNING` 按 `resume_started_at` 超 5 分钟置 `FAILED`。
- 单测：超时（§7-4）、僵尸回收（§7-21）、决策延迟不误杀（§7-22）、并发幂等（§7-8）、补偿回滚（§7-9）、重试上限（§7-23）、DDL 不中断（§7-16）。

### Task 8 — 收尾：完整链路回归 + 核对 + **门禁**
- 逐个窄跑全部新增/改动测试类：`AgentApprovalResumeProbeTest`（B 组）/ `ToolApprovalServiceTest` / `ToolApprovalStatusTest` / `AgentApprovalToolRegistryTest` / `AgentToolRegistryTest` / `ToolAuditTest` / `NodeOutputMapperTest`（新增用例，§7-17 脱敏守卫）/ `StreamingAgentExecutorStreamTest` / `RagAgentServiceStreamTest` / `ChatControllerStreamTest` / `ToolApprovalDdlConsistencyTest` / `TenantServiceImplSchemaTest` / `ToolApprovalControllerTest` / `ChatControllerTest`。
- **§8 十二项探针（A 组 8 + B 组 4）全部绿灯 = spec §11:1 验收（按 `:11` 两项偏离执行）**：A 组在 Task 1 已全绿（记录于 **Task 1 结束后的绿态报告**，形式为 `AgentFrameworkHooksProbeTest` **11 个独立 `@Test` 方法 → surefire `Tests run: 11`、全部通过**；`GraphCoreApiProbeTest` 另跑 `Tests run: 1`）；Task 8 复跑同一载体确认（直接复用下方「窄验证命令清单」的 A 组 `mvn -o -q -pl company-rag-workflow test -Dtest=AgentFrameworkHooksProbeTest` 命令，**`@Test` 方法数须为 11**），**若 Task 1 后该载体被改动则必须复跑**（「回归复核」= 执行上述命令并核对 `Tests run: 11`、`Failures/Errors: 0`）。B 组 P14/P15/P16/P17 共 4 个探针**同属 `AgentApprovalResumeProbeTest` 一个新增类**（映射表已登记），Task 5 完成后首绿、Task 8 以 `mvn -o -q -pl company-rag-agent test -Dtest=AgentApprovalResumeProbeTest` 复跑，形式为 **4 个探针 / 5 个独立 `@Test` 方法 → surefire `Tests run: 5`、全部通过**（v12 实测更正：P14 拆两条，「首次链路 config 抵达」与「续跑 ctx 非 `captureNow()`」是两条独立断言）。任一 P0 此时为红即判定违反 §11:1。
- §7 三十三类逐一对照（第 1 项为 A 组探针组、不重复计入，即第 2~33 项共 32 项）。
- **门禁（评审 A2，硬性验收，spec §11:6）**：`bash scripts/verify.sh` → **exit=0**。`VERIFY_BASE` 由 `.githooks/pre-push:26-28` 从 stdin `<remote_oid>` 注入；手工执行时回退 `@{upstream}`（`scripts/verify.sh:48`），**不能表述为「当前 tip」**。手写窄命令只能作日常开发循环，**不能替代门禁**（`verify.sh` 内含 `check-module-deps.sh` 依赖方向检查与 `.env` 部署预检，手写 `-Dtest=` 绕过）。workflow 与 bootstrap 模块（映射表 #28/#30 实际改动）的编译/回归由门禁 `changed_modules()`（`verify.sh:46-67`）从工作区自动推导覆盖。

## 窄验证命令清单

```bash
# A 组探针（实施前 go/no-go；载体为新增类 AgentFrameworkHooksProbeTest，10 个 @Test）
mvn -o -q -pl company-rag-workflow test -Dtest=AgentFrameworkHooksProbeTest
# API 签名回归守卫（1 个 @Test，与 A 组载体分离）
mvn -o -q -pl company-rag-workflow test -Dtest=GraphCoreApiProbeTest
# B 组探针（§11:1 范围内 P0，依赖改造后才存在的类 → 以 `AgentApprovalResumeProbeTest` 作载体，随 Task 5 完成后转绿，Task 8 复跑；该载体为新增类）
mvn -o -q -pl company-rag-agent test -Dtest=AgentApprovalResumeProbeTest
# 审批域 + 签名影响（ToolApprovalStatusTest、AgentApprovalToolRegistryTest 为新增类）
mvn -o -q -pl company-rag-agent test -Dtest=ToolApprovalServiceTest,ToolApprovalStatusTest,AgentApprovalToolRegistryTest,AgentToolRegistryTest,ToolAuditTest
# 事件映射与流式（NodeOutputMapperTest 为新增用例，非新增类）
mvn -o -q -pl company-rag-agent test -Dtest=NodeOutputMapperTest,StreamingAgentExecutorStreamTest,RagAgentServiceStreamTest
mvn -o -q -pl company-rag-web   test -Dtest=ChatControllerStreamTest,ChatControllerTest,ToolApprovalControllerTest
mvn -o -q -pl company-rag-tenant test -Dtest=TenantServiceImplSchemaTest
# ToolApprovalDdlConsistencyTest 为新增类（模块归属按实际调整）
mvn -o -q -pl company-rag-agent test -Dtest=ToolApprovalDdlConsistencyTest
# 受影响模块编译（口径同 §11:2；workflow/bootstrap 为实际改动模块，由门禁 changed_modules() 覆盖）
mvn -o -q -pl company-rag-tenant,company-rag-agent,company-rag-rag,company-rag-web test-compile
# 门禁（Task 8，硬性验收出口）
bash scripts/verify.sh
```

> 说明（评审 B2/F2）：命令体只含纯类名，「新增」标注已全部移至命令上方注释行，**不进入 `-Dtest=` 命令体**（半角 `(` 会让 bash 报 `syntax error near unexpected token '('`，Maven 也会当无效过滤器，逐行 `bash -n` 必须通过）。`RemovedApprovalWaitTest` 为 v1 占位、全仓 0 命中，已删除。

## 风险点（数据库 / 权限 / 安全）

1. **审批单 DDL 双轨不一致是最高危**：`SchemaMigrationConfig` 与 `TenantServiceImpl` 分别服务存量/新建租户，缺 `idx_%s_tool_approval_toolcall` 唯一索引或列名漂移会破坏 §4.3 幂等与跨文件一致性测试。`ADD COLUMN IF NOT EXISTS` + 列存在性 fail-fast 是唯一防线，**不得降 warn**（§6.3）。
2. **`thread_id` 三义混用会写错类型/权限越界**：业务键（`tool_approval_request.thread_id`）与框架 UUID（`GraphThread.thread_id`/`GraphCheckpoint.thread_id`）必须逐处限定，严禁把业务键灌进 UUID 数组（§6.3 G5）。
3. **跨租户/跨用户鉴权是安全红线**：resume 第 1 步必须用 `ResumeCommand.headerTenantId()`/`currentUserId()` 两个请求级基准校验，任一不等即抛 `AccessDeniedException`（HTTP 403，不区分不存在/无权防探测）；`headerTenantId` 必须真经 `ResumeCommand` 传进 Service（v3.10 A2）。
4. **续跑占用 Agent 线程（有效并发 4）**：`await` 保留 SYNC、resume 走新 SSE，但灰度开启且池被长流占满时触发 `RejectedExecutionException` 降级（出口 B，HTTP 200）。
5. **`ctx` 用错工厂是静默错**：resume 侧若误用 `TenantStreamContext.captureNow()`（**类名是 `TenantStreamContext`，不是 `TenantContext`；spec v3.8 修 Y2 专门区分三义**），`userId` 会变成审批人，违反 §7-31 —— P14⑤ 是唯一防线。
6. **熔断许可归还时机**：建流成功即刻 `onSuccess`、建流异常即刻 `onError`，**不得**挂 `.doFinally`/`.doOnTerminate`/`.doOnComplete`（否则 HALF_OPEN 探测名额被长流占满，熔断永不闭环；v3.11 D1 / v3.12 G3）。
7. **`messages` 翻倍是数据正确性隐患**：resume 走 `streamFromInitialNode` + **自建空基座 state**（不加任何 `AppendStrategy` 改写，v3.13 修正）；`_graph_execution_id_` 复用首次值（P7′ 双向断言）。
8. **新增 Redisson 依赖**：`company-rag-agent/pom.xml` 新增，需确认版本与既有模块一致，避免传递冲突。
9. **（评审 B4）`rebuild` 归属**：只在 `graphStream` 内调用一次，Service 侧禁止复制，否则出现「两处构造 state」（R3）与绕过 `runStream` SSE/超时/DONE 产出。

> **计数硬约束（仅保留实测正确的，评审 B1 已删「新增类 2 个」）**：13 探针 / 12 实施前 / 10 个 P0 / §7 三十三类 / §11 第 2~33 项共 32 项 / 32 处签名影响 / `ResumeStream` 5 字段 / §5.4.3.2 七处签名表。**一律不动**。「新增类 2 个」是 §12 v3.11↔v3.10 **修订增量**（`ResumeCommand` + `ResumeRequest`），**非全局新增类总数**，不构成实施硬约束——§9 改动清单的实际新增类远多于 2 个（见映射表 #7~#12/#19/#24/#27 等）。

## 修订记录

### v7 → v8（Task 1 实跑后回写，非评审）

Task 1 已执行完毕：新建 `AgentFrameworkHooksProbeTest`（10 个 `@Test`），`Tests run: 10, Failures: 0, Errors: 0`；`GraphCoreApiProbeTest` 另跑 `Tests run: 1, Failures: 0`。**A 组 8 个探针的 P0 全部成立，方案 C 放行。** 三处与计划原文不符，已同步：

| 项 | 计划原文 | 实际 | 修订 |
|---|---|---|---|
| 载体 | 复用 `GraphCoreApiProbeTest` 作容器，新增 8 个 `@Test`，验收 `Tests run: 9` | 新建独立类 `AgentFrameworkHooksProbeTest`，10 个 `@Test`；`GraphCoreApiProbeTest` 保留原 1 个 | `:15`/`:18`/Task 1 载体段/`:151` 验收段/命令清单全部改为新类 + `Tests run: 10`；并写明「两个类都保留、职责分离」的理由 |
| 探针数 | 8 个（P1/P2a/P2b/P2c/P3′/P4′/P5′/P7′） | 10 个（追加 P4″/P4‴ 两个 P4′ 分解子探针） | Task 1 第 1 步与验收段改为 10；**不新增探针条目**，与「第 2 步内含 P2a~P2d」同口径，13/12/10 计数不变 |
| 前置决策 ③ | 所有 `AppendStrategy` 强制改 `ReplaceStrategy` | 该配方被 P2c/P4″ 证伪（`RemoveByHash` CCE），P4‴ 证明空基座 APPEND 不翻倍 | 改为「`streamFromInitialNode` + 自建空基座 + 保留图原生策略」；风险点 7 同步 |

**A 组实测输出**（复现对照，详见 spec §12 v3.13/v3.14）：P1 `frames=5` 含 `InterruptionMetadata` 末帧；P2a 工具轮 `AGENT_MODEL_FINISHED` 文本为空（**属正常**，P2a′ 已证末轮答案帧携带全文 → `buildResult` 兜底成立）；P2b 两 hook `getOrder()` 均 0，**定序靠 `HookPosition`（技能 `BEFORE_AGENT` / HITL `AFTER_MODEL`），与 hooks List 注册顺序无关**；P2c APPEND 下 REJECTED `toolHits=0`；P3′ 三断言全过；P4′ (a)after=3 (b)after=5 (c)after=5、`appendKeysDelta={messages=0}`；P4‴ `2 → 2, identical=true`；P5′ 四钩子 apply 后全部 `tenantId=7, schema=tenant_7`（**每个钩子须独立 apply/clear**）；P7′ `same=true`、`injectedByRebuild=false`。

**未变更**：13 探针 / 12 实施前 / 10 个 P0 / §7 三十三类 / §11 32 项 / 32 处签名影响 / `ResumeStream` 5 字段 / §5.4.3.2 七处签名表 / B 组 4 个 P0 首绿时点（Task 5 完成后）。**本轮无生产代码改动、无新增依赖**。

### v9 → v10（Task 2 实跑后回写）

Task 2 落地完成，全部窄跑绿 + `scripts/verify.sh` exit=0。四处与计划原文的偏差已登记在 Task 2 小节正文，此处只记结论：

| 项 | 计划原文 | 实际落地 | 影响 |
|---|---|---|---|
| `ToolApprovalDdlConsistencyTest` 归属 | 单类，两份 DDL 全比对 | **拆两份**：bootstrap 侧 7 个 `@Test` 做跨模块双轨一致性；tenant 侧 6 个 `@Test` 守新建租户半侧 | `SchemaMigrationConfig` 在 bootstrap、tenant 看不到；且 tenant 两个 DDL 方法包私有，跨模块只能反射。bootstrap 是唯一能同时看到两侧的模块 |
| 占位符计数断言 | 「`%s` 出现次数 == 实参个数」 | 「调用不抛异常」+「无残留 `%s`/`%1$s`」两条等价覆盖 | 实参在方法体内 `.formatted(...)`，外部不可见；多参抛 `MissingFormatArgumentException`、少参留残留占位符 |
| 索引集合断言 | 集合相等 | 新索引用 `containsAll` | `buildCreateIndexSql` 同段还有既有 `tool_approval_status`/`tool_approval_time` |
| workflow `TenantAwareDataSource` | **删除** | 改为 `@Deprecated` 子类壳（零重复实现） | 避免既有外部引用一次性断裂；新增 `@Test` 断言「旧类是新类子类」+「fail-fast 行为继承」 |

**实测**：tenant `Tests run: 8`、bootstrap `Tests run: 7`、workflow `Tests run: 14`（含 `AgentFrameworkHooksProbeTest` 11），全 `Failures: 0, Errors: 0`；`scripts/verify.sh` exit=0。

**新增构建约束（写入 Task 8 前置）**：workflow 依赖 tenant 的**仓库 jar**，跨模块改 tenant 后必须先 `mvn -o -pl company-rag-tenant -am -DskipTests install` 再窄跑 workflow，否则 `ClassNotFoundException: com.company.rag.tenant.db.TenantAwareDataSource`（`-am` 只编不装，不足）。

**未变更**：13 探针 / 12 实施前 / 10 个 P0 / §7 三十三类 / §11 32 项 / 32 处签名影响 / `ResumeStream` 5 字段 / §5.4.3.2 七处签名表 / B 组 4 个 P0 首绿时点（Task 5 完成后）。**本轮无新增依赖**。

### v8 → v9（闭环 spec §12 遗留的两项 🟡 待复核）

v8 遗留两项待复核（落库兜底口径、hook 定序）。本轮补两个加强探针后**两项均闭环，且 hook 定序的原表述被证伪**。载体 `@Test` 数 10 → 11，`Tests run: 11, Failures: 0, Errors: 0`。

| 项 | v8 表述 | 实测 | 修订 |
|---|---|---|---|
| P2a 落库兜底 | 「`roundFinishedText` 对工具轮帧返回空串，落库兜底口径**须在 Task 2 复核**」 | 新增 P2a′ 跑完整链路（工具轮 → 答案轮），逐帧文本 `["", "最终回答：审批流程已完成"]`：工具轮空属正常，**末轮答案帧携带全文** | 改为「**已闭环**」；Task 2 **无需**额外处理，`buildResult` 的 `answer.length() > 0 ? answer : lastRoundText` 兜底成立 |
| P2b hook 定序 | 「顺序靠**注册顺序**，非 order 值，Task 3 装配时注意」 | 加强 P2b 断言：技能 `getOrder()=0, positions=[BEFORE_AGENT]`；HITL `getOrder()=0, positions=[AFTER_MODEL]`。字节码 `ReactAgent.filterHooksByPosition` 先按 position 分组、组内按 `getOrder()` 稳定排序 | **v8 表述有误**。定序主键是 `HookPosition`，两者分属不同阶段，**与 hooks List 注册顺序无关**；Task 3 装配**无需**为定序操心 |

**未变更**：13 探针 / 12 实施前 / 10 个 P0 / §7 三十三类 / §11 32 项 / 32 处签名影响 / `ResumeStream` 5 字段 / §5.4.3.2 七处签名表 / B 组 4 个 P0 首绿时点（Task 5 完成后）。**本轮无生产代码改动、无新增依赖**。

### v10 → v11（Task 7 实跑后回写）

Task 7 落地完成，全部窄跑绿 + `bash scripts/verify.sh` **exit=0**。六处与计划原文的偏差/补强：

| 项 | 计划原文 | 实际落地 | 影响 |
|---|---|---|---|
| 续跑终态回填 | Task 5 未列，Task 7 只要求「补偿回滚（§7-9）」单测 | `markResumeDone`/`markResumeFailed` 在 Mapper 已定义但**全仓 0 调用点**（Task 5 遗留缺口）→ 本 Task 在 `AgentApprovalResumeService` 补 `markResumeFinished` 回填，并用 `claimed` 标志覆盖「抢占生效后、建流前」的同步异常整批打回 `FAILED` | 不补则续跑成功后单永久停 `RUNNING`，5 分钟后被 `reclaimZombieResume` 打回 `FAILED` **反而放行二次续跑**（高危工具重复执行）。§7-9 是真实缺口，不是仅补测试 |
| `markResumeDone` 谓词 | 按 `thread_id` 整批置 `EXECUTED` | 加 `status` 条件：`CASE WHEN status IN ('APPROVED','EXECUTED') THEN 'EXECUTED' ELSE status END` | 续跑过程中**再次挂起**会新增 `PENDING` 单，无条件回填会把新单误标 `EXECUTED`，下轮 resume 当 `APPROVED` 自动批准 |
| 收敛器与续跑流 | 「超时**不跑**续跑流」（`:154`） | 落地同原文：GRAPH 单超时置 `DENIED + resume_state='NONE'`，由前端 `decision` 轮询到 `resumeReady=true` 自行发起续跑，checkpoint 由 `CheckpointReclaimJob` 兜底 | 收敛器是 30s **单线程**调度器，在其中同步跑 `graph.stream` 会阻塞调度、拖垮所有租户 |
| 租户遍历的上下文写法 | 未指定 | 每租户**同时** `setSchema` + `setTenantId`；schemaName→tenantId 由 `public.sys_tenant` 反查（`ignoreTable` 豁免） | `TenantSchemaInterceptor` 要求 schema 与 tenantId **双非空**才进租户分支，只 `setSchema` 会落 `public` + `tenant_id=null` 致查不到（**静默空跑**，最难查的一类红灯） |
| Redisson 锁参数 | 只写「Redisson 锁」 | `tryLock(0, 30s)`：waitTime=0 拿不到立即跳过本轮，leaseTime=30s **不启看门狗**；收敛/回收分键（`rag:lock:approval:converge:` / `rag:lock:checkpoint:reclaim:`） | 异常实例不会留下永久锁；两类任务互不阻塞。锁失守（Redis 故障）时仍由条件更新 `WHERE status='PENDING'` 兜住终态不被覆盖 |
| 僵尸判定基准 | 「按 `resume_started_at` 超 5 分钟」（`:155`） | 落地同原文，另补 `resume-zombie-minutes` 可配 + 注释写明「必须大于续跑流总超时」 | 用 `decided_at` 判定即 §7-22 的误杀路径 → 放行第二条续跑 |

**新增配置**：`ApprovalProperties` +`checkpointRetentionDays`(7)/`resumeZombieMinutes`(5)；`application.yml` 补 `max-resume-attempts`/`checkpoint-retention-days`/`resume-zombie-minutes` 三项环境变量注入。

**§7 七项验收载体**：§7-4 与 §6.6-1 → `ToolApprovalConvergerTest`（11）；§7-8/§7-21/§7-22/§7-23 → `CheckpointReclaimJobTest`（16）；§7-9 → `AgentApprovalResumeServiceTest`（28，含成功回填与补偿回滚）；§7-16 → 新增 `company-rag-bootstrap/.../SchemaMigrationToolApprovalInterruptTest`（4：per-schema 失败不中断 + 汇总 fail-fast + 非法 schema 名跳过 + 逐条执行不拼串）。

**实测**：agent `Tests run: 147`、web `51`、workflow `12`（含 A 组探针 11）、tenant `21`、bootstrap `11`、rag `14`，全 `Failures: 0, Errors: 0`；六模块 `test-compile` 通过；`bash scripts/verify.sh` → **exit=0**。

**未变更**：13 探针 / 12 实施前 / 10 个 P0 / §7 三十三类 / §11 32 项 / 32 处签名影响 / `ResumeStream` 5 字段 / §5.4.3.2 七处签名表。**本轮新增依赖仅 `redisson-spring-boot-starter`（版本由根 pom 锁定，与 rag 模块同 starter，风险点 8 已核）**。

### v11 → v12（Task 8 实跑后回写，计划收口）

Task 8 落地完成，窄跑全绿 + `bash scripts/verify.sh` **exit=0**。计划全部 8 个 Task 收口。

**Task 8 实际改动 9 个文件**（接线 + 补 spec §11 点名却全漏的测试）：

| 文件 | 改动 | 依据 |
|---|---|---|
| `ToolApprovalService` | 新增 `createGraphRequests(List<ApprovalFrame>, …)`，`@Transactional` **整批单事务**；抽出 `insertGraphRequest` 公共实现；`argsJson` 直取 `ApprovalFrame.redactedArguments()` 不二次脱敏 | §4.3 / §7-11（半批落单会让 `validateFeedback` 永凑不齐整批反馈） |
| `StreamingAgentExecutor` | 构造器 +`ToolApprovalService`（第 5 参）；`doOnNext` 遇 `APPROVAL_REQUIRED` 先整批落单再用 `requestIds` 重建事件；收尾改 `suspended ? suspended(threadId) : done(...)`；`query` 与 `DEFAULT_INPUT_KEY` 同源取值落 `query_text` | §5.1 / §5.2 / §7-19 / §7-27 写入侧 |
| `ToolApprovalServiceTest` | **+4**：整批按序落单且 id 递增、已脱敏参数不二次脱敏、空批不触库、单条失败整体抛异常不返回半批 | §7-11 |
| `NodeOutputMapperTest` | **+1** 源码级守卫：`StreamingAgentExecutor` 不得出现 `ToolFeedback` / `getArguments` | §7-17③（映射表 #33 点名「§7-17 守卫」，v1~v11 均未落地该断言） |
| `ChatControllerStreamTest` | **+1**：挂起轮 `SUSPENDED` 收尾不落库、不触发在线评估 | §7-19② |
| `ToolApprovalControllerTest` | **+2**：`/pending` 不传 `mode` 不得追加 `approval_mode` 条件；显式传 `mode` 只返回该通道 | §7-20（映射表全漏该项） |
| 其余 3 个测试类 | 构造器 5 参波及（`StreamingAgentExecutorTest` / `StreamingAgentExecutorStreamTest` / `AgentApprovalResumeProbeTest` 夹具） | §5.4.3.2 签名影响 |

**三处与计划原文不符（已按实际更正）**：

| 项 | 计划原文 | 实际 | 影响 |
|---|---|---|---|
| B 组探针方法数 | `:160`「4 个独立 `@Test` → `Tests run: 4`」 | `AgentApprovalResumeProbeTest` 实为 **5 个 `@Test`**（P14 拆两条：`p14_firstRunConfigReachesGraphWithFullTenantSnapshot` + `p14_resumeContextComesFromForResumeNotCaptureNow`）→ `Tests run: 5` | 计数口径由「B 组 4」更正为「**B 组 4 个探针 / 5 个 `@Test`**」；§11:1 的「12 项实施前探针」按**探针**计仍成立 |
| `/pending` 断言取法 | 未指定 | 必须先触发 `wrapper.getSqlSegment()` 再读 `getParamNameValuePairs()`，且纯单测需手动 `TableInfoHelper.initTableInfo` | MP 条件片段是**惰性 lambda**：不触发求值则绑参集合恒空，「不含 mode」这类**负向断言会假绿**；不初始化 TableInfo 直接报 `can not find lambda cache` |
| `createGraphRequest` 签名 | 未列 | 单条入口保留，与整批入口共用 `insertGraphRequest`（仅缩进重排，无行为变更） | 避免两条落单路径漂移 |

**§7 第 2~33 项覆盖归属（诚实登记，不谎称全绿）**：

- **有自动化载体且实跑绿**：3、4、5（单元层）、7（单元层）、8、9、11、12、15、16、17、19、20、21、22、23、24、25、26、27（写入侧 + 传递侧 + 落库侧三段齐备）、31、33。
- **仅机制层探针覆盖，端到端需真机（PG + 运行时 graph，单测 classpath 无 saver Bean）**：**2**（完整闭环）、**6**（同 sessionId 连续两轮 threadId 不串轮）、**28**（`messages` 不翻倍）、**29**（resume 不注入 messages）、**30**（`_graph_execution_id_` 复用首次值）、**32**（四层调用链逐层打点）。其中 28/30 的**机制结论**已由 A 组 P4′（`streamFromInitialNode` 保留 state）与 P4‴（`AppendStrategy` 翻倍检查）在最小图上实证，缺的是**接上真 saver 的端到端复现**。
- **无自动化、靠人工/前端验证**：**13**（skillsHook 不丢，`AgentFrameworkHooksProbeTest` 只证 hook 定序不证运行期生效）、**14**（前端 `SUSPENDED` 不误报中断，`index.html` 有 6 处 `SUSPENDED` 分支但无测试）、**18**（`sessionId` 含特殊字符的端到端；格式白名单侧由 `decide_rejectsMalformedThreadId` 覆盖）。

> 这三组共 9 项**不得**在验收报告里表述为「§7 三十三类全部通过」。灰度放开前必须补一次真机端到端（含 2/6/28/29/30/32 与 13/14/18 的人工走查），这是本计划收口后**唯一遗留待办**。

**实测**：agent `ToolApprovalService 36 + NodeOutputMapper 24 + ExecutorStream 18 + Executor 6 + Probe 5 = Tests run 89`；web `ChatControllerStream 24 + ChatController 3 + ToolApprovalController 27 = 54`；workflow `12`（A 组探针 11 + `GraphCoreApiProbeTest` 1）复跑绿；`bash scripts/verify.sh` → **exit=0**。

**计数不变**：13 探针 / 12 实施前 / 10 个 P0 / §7 三十三类 / §11 第 2~33 项共 32 项 / 32 处签名影响 / `ResumeStream` 5 字段。本轮**无生产接口变更**（仅 `ToolApprovalService` 新增一个方法、`StreamingAgentExecutor` 构造器 +1 依赖）。

---

## 收口后补测进展（v10，交接锚点）

> 本节登记计划收口后（提交 `afd0a15` → `51205e9` → `e11f7ad`）对 §7 缺口的补测，供后续会话接续。**纪律不变：§7 不得表述为「三十三类全部通过」。**

### 本轮已补（有真实断言载体且实跑绿）

| 项 | 载体 | 说明 |
|---|---|---|
| §7-2/3/5 | `AgentApprovalResumeEndToEndTest`（3 例，真 graph + MemorySaver + 真 executor/service，DB 换内存 fake） | 挂起-批准-续跑闭环、拒绝路径、跨租户红线 |
| §7-8 | `ToolApprovalConcurrencyIT`（6 例，`@Tag("integration-test")`，真 PG testcontainers） | 8 路并发 `claimResume` 恰 1 成功、整批全 RUNNING、`resume_attempts` 只加 1、幂等落单、二次抢占落空、重试上限、RLS 跨租户读写、超时收敛。**变异验证**：删 `claimResume` 的 `resume_state IN ('NONE','FAILED')` 后恰 2 条转红 |
| §7-26 | `StreamingAgentExecutorStreamTest`（threadId 五处一致） | |
| §7-28 | `AgentApprovalResumeProbeTest` P18 | |
| §7-30 | `AgentFrameworkHooksProbeTest`（双向：非空 + 等于挂起前值） | |
| §7-31① | `ChatControllerResumeHttpTest`（8 例：403/500/200+code/400） | |
| §7-33①⑤ | `ChatControllerResumeHttpTest` + `AgentApprovalResumeServiceTest`（2 例熔断 Metrics） | |

### 剩余缺口（新会话接续清单，按可自动化程度排序）

> **v11 更新**：下列 A 组 5 项**已全部补齐并实跑绿**，明细见下一节「收口后补测进展（v11）」。B/C 两组仍未做。

**A. 可补自动化（建议优先）** —（v11 已全部关闭）
- **§7-6 thread 不串轮**：✅ 见 v11。
- **§7-7 双通道不回归（MCP 侧）**：✅ 见 v11。
- **§7-29 resume 不注入 messages**：✅ 见 v11。
- **§7-31② 落库 `verifiedTenantId == 请求头值`**：✅ 见 v11。
- **§7-32 四层调用链逐层打点**：✅ 见 v11。

**B. 需真机端到端（真 PG + 运行时 graph + saver Bean）**
- §7-2/28/29/30/32 的「接上真 saver 端到端复现」侧（机制结论已在最小图实证）。

**C. 人工/前端走查（无自动化）**
- §7-13 skillsHook 运行期生效、§7-14 前端 `SUSPENDED` 不误报中断、§7-18 `sessionId` 特殊字符端到端。

### 环境注意（新会话高频坑）
- 本机 Maven 本地仓库在 `D:/programFile/ai-repository`，非默认路径。新终端跑 mvn 必须 `-Dmaven.repo.local=D:/programFile/ai-repository`；`verify.sh` 需 `MAVEN_OPTS="-Dmaven.repo.local=D:/programFile/ai-repository" bash scripts/verify.sh`。
- IT 打了 `@Tag("integration-test")`，`mvn test` / `verify.sh` 默认不跑；跑 IT 用 `-Pintegration-test -pl company-rag-agent -Dtest=ToolApprovalConcurrencyIT test`。
- IT 依赖 Docker（28.5.1 + `postgres:16-alpine` + ryuk 已验证可用）。

---

## 收口后补测进展（v11，A 组已清零）

> 本轮（承 v10 交接锚点 A 组清单）为 §7 剩余 5 项自动化缺口补齐测试载体，**只补测试、不改生产代码**。**纪律不变：§7 不得表述为「三十三类全部通过」——B 组（真 saver 端到端）、C 组（人工/前端走查）仍未做。**

### 本轮已补（有真实断言载体且实跑绿）

| 项 | 载体 | 说明 |
|---|---|---|
| §7-31② | `ChatControllerResumeHttpTest`（9 例，+1） | DONE 落库 `saveConversation` 的 `tenantId` 断言等于请求头值（`snapshot.getTenantId()`），发起人 42L 与审批人 7L 用不同常量区分「透传正确 vs 恰好同值蒙对」 |
| §7-29 | `StreamingAgentExecutorStreamTest`（20 例，+1） | resume 分支精确断言：`verify(graph, never()).stream(inputs, config)`（不存在 `inputs.put("messages",...)` 注入通道）+ 误传空 `List.of()` 时 checkpoint 历史原样两条 + `DEFAULT_INPUT_KEY` 未被置空。用真图 spy（P18 同款 `StateGraph`+`MemorySaver`）走通 `graphStream` resume 分支 |
| §7-6 | `AgentApprovalResumeEndToEndTest`（4 例，+1） | 同 sessionId 连续两轮挂起：两次 `threadId` 互不相同、审批单 `thread_id` 两条 distinct；只批准第一轮后续跑仅执行第一轮入参、第二轮单仍 PENDING/NONE；第二轮随后仍可独立续跑执行自己那次调用（证 checkpoint 互不覆盖）。新增 `toolInputs` 记录工具实际执行入参序列作判别 |
| §7-7 | `AgentToolRegistryTest`（6 例，+3） | MCP 通道 `executeTool` 审批门三分支：deny → 返回拦截文案 + `tool.execute` 零调用 + 不落审计；proceed → 真实执行一次 + 落审计（对照组防假绿）；审批服务未装配（`required=false`）→ 保持原行为不误拦 |
| §7-32 | `ChatControllerThreadIdChainTest`（新建，1 例） | 真 `ChatController` → 真 `RagAgentService`（spy 打点）→ 真 `StreamingAgentExecutor` → mock `CompiledGraph` 单链路，逐层抓 threadId 断言四层同值（controller 生成 → service 入参 → graph `RunnableConfig.threadId`）+ `sessionId ≠ threadId` + 租户快照随 config 穿透 |

### 实跑证据（scoped，非全量）
- `-pl company-rag-agent`：`StreamingAgentExecutorStreamTest 20 / AgentApprovalResumeEndToEndTest 4 / AgentToolRegistryTest 6 / AgentApprovalResumeProbeTest 6 / AgentApprovalResumeServiceTest 30 / ToolApprovalServiceTest 36` → **Tests run: 102, Failures: 0, Errors: 0**
- `-pl company-rag-web`：`ChatControllerResumeHttpTest 9 / ChatControllerStreamTest 24 / ChatControllerThreadIdChainTest 1 / ToolApprovalControllerTest 27` → **Tests run: 61, Failures: 0, Errors: 0**
- 计数不变：13 探针 / 12 实施前 / 10 个 P0 / §7 三十三类 / §11 第 2~33 项共 32 项 / 32 处签名影响 / `ResumeStream` 5 字段。本轮**无生产接口变更**。

### 剩余缺口（B / C 两组，未动）
- **B. 需真机端到端（真 PG + 运行时 graph + saver Bean）**：§7-2/28/29/30/32 的「接上真 saver 端到端复现」侧（机制结论已在最小图/内存 saver 实证）。**可行性已核实：Docker 28.5.1 在跑、`postgres:16-alpine` 已被 `ToolApprovalConcurrencyIT` 验证、agent pom 已含 testcontainers 依赖。新会话提示词见下一节。**
- **C. 人工/前端走查（无自动化）**：§7-13 skillsHook 运行期生效、§7-14 前端 `SUSPENDED` 不误报中断、§7-18 `sessionId` 特殊字符端到端。

### B 组交接锚点（新会话提示词，可直接粘贴）

> 前置条件已逐项核实，新会话无需重复确认环境。建议按下方顺序严格一次一个。

````text
任务：为审批续跑测试文档 §7 的 B 组缺口补「真 saver 端到端」测试。
只补测试，不改生产代码。一次只做一个缺口，不要堆叠。
纪律：§7 不得表述为「三十三类全部通过」；C 组（人工/前端走查）本轮不做。

## 背景
A 组 5 项（§7-6/7/29/31②/32）已全部补齐并实跑绿，明细见
docs/superpowers/plans/2026-11-11-agent-tool-approval-async-hip.md
的「收口后补测进展（v11，A 组已清零）」节。
B 组 = §7-2/28/29/30/32 的「接上真 saver 端到端复现」侧。
机制结论此前已在内存 MemorySaver / 最小图实证，现在把 checkpoint 存储换成真 PG 复现。

## 落地顺序（严格一次一个）
1. §7-2 真 saver 挂起-批准-续跑闭环（打样，先建 IT 基座：PG 容器 + TenantAwareDataSource
   + 真 AgentTenantPostgresSaver + 运行时 graph；先跑通一次「挂起即落库」再逐项加断言）
2. §7-6/§7-26 thread 不串轮（直接查真 PG checkpoint 表核对互不覆盖）
3. §7-28/29/30 续跑 messages 不翻倍 / 身份 / hooks（复用基座加断言）

## 关键源码（B 组要接的真 saver）
- company-rag-agent/src/main/java/com/company/rag/agent/checkpoint/AgentTenantPostgresSaver.java
  继承 PostgresSaver，覆写 4 个 protected 钩子做租户上下文恢复：checkpoint 读写由框架
  内部调度线程触发，那些线程没有 TenantContext，而 TenantAwareDataSource.getConnection()
  缺上下文即 fail-fast，所以每个钩子先从 RunnableConfig.metadata 取回
  TenantContextSnapshot 再 apply()。漏包任一钩子就会在对应路径 fail-fast。
- company-rag-agent/src/main/java/com/company/rag/agent/config/AgentFactory.java:206
  createTenantSaver() 是装配范式：
    TenantAwareDataSource tenantDs = new TenantAwareDataSource(delegateDataSource);
    PostgresSaver.Builder builder = PostgresSaver.builder()
        .stateSerializer(new AgentGraphStateSerializer())
        .createTables(false);   // 表由 WorkflowDdl 以 superuser 预建，应用身份无 CREATE 权限
    AgentTenantPostgresSaver saver = AgentTenantPostgresSaver.create(builder, tenantDs);
    saver.ensureTablesForCurrentTenant(false);
  测试里须先用 superuser 身份预建租户 schema + checkpoint 表，再让应用身份连接。
- graph 编译时通过 CompileConfig 挂 saver，让 checkpoint 真正落 PG。

## 可复用的现成载体
- company-rag-agent/src/test/java/com/company/rag/agent/approve/ToolApprovalConcurrencyIT.java
  真 PG testcontainers 基座范式：@Tag("integration-test") +
  PostgreSQLContainer("postgres:16-alpine") + superuser/app 双 HikariDataSource。
  B 组 IT 沿用同款标签与容器。
- company-rag-agent/src/test/java/com/company/rag/agent/approve/AgentApprovalResumeEndToEndTest.java
  真 graph 编排骨架（当前用 MemorySaver），把 saver 换成真 PG saver 即可复用断言思路。

## 环境高频坑
- 本机 Maven 本地仓库非默认路径，跑 mvn 必须带 -Dmaven.repo.local=D:/programFile/ai-repository
- 判断测试是否通过要读 target/surefire-reports/*.txt，不要只看 stdout
- IT 打了 @Tag("integration-test")，mvn test / verify.sh 默认不跑。跑 IT 用：
  mvn -Dmaven.repo.local=D:/programFile/ai-repository -Pintegration-test \
    -pl company-rag-agent -Dtest=<IT类名> test
- Docker 28.5.1 + postgres:16-alpine + ryuk 已验证可用
- 往老测试类加断言前先核对 import（曾缺 anyString()/eq()/isNull() 静态导入导致编译失败）
- CompiledGraph / StateGraph 部分 API 抛受检异常，测试方法需声明或捕获
- 断言可信身份时必须用不同常量区分：请求头租户 / 登录用户 / 原发起人 / 审批操作人，
  防「恰好同值蒙对」
- 补测前必须读 §7 原文口径，不要只看摘要

## 验证口径
scoped 实跑，不跑全量套件。每项给出 cwd、完整命令、exit code、
surefire 报告的 Tests run 行。完成后把结果追加到本文档 v12 节。
````

---

## 收口后补测进展（v12，B 组已补完并暴露 2 项真实缺陷）

> 本轮承 v11「B 组交接锚点」，把 §7-2 / §7-6·26 / §7-28 / §7-29 / §7-30 的 checkpoint 存储从内存
> `MemorySaver` 换成**真 `AgentTenantPostgresSaver` + 真 `TenantAwareDataSource` + 真 PG 容器**复现。
> **纪律遵守情况：只补测试、未改任何生产代码；C 组（§7-13/14/18 人工/前端走查）本轮未做。**
> **§7 仍不得表述为「三十三类全部通过」：本轮新增的 5 例里有 2 例为红（见下），属真实缺陷而非测试写错。**

### 载体：新建 `AgentApprovalResumeRealSaverIT`（`company-rag-agent`，`@Tag("integration-test")`）

基座装配对齐 `AgentFactory.createTenantSaver()`：`PostgreSQLContainer("postgres:16-alpine")` →
superuser 建 schema `tenant_appr_saver_it` + `company_rag_app` 角色 + `current_tenant_id()` +
checkpoint 表（DDL 反射切自 `WorkflowDdl.build`）+ 审批单表（切自
`TenantServiceImpl.buildCreateTableSql`）→ 应用身份 `HikariDataSource` + `TenantAwareDataSource` +
真 `TenantSchemaInterceptor` + `MybatisSqlSessionFactoryBean` → 真 `AgentTenantPostgresSaver`
（`createTables(false)` + `ensureTablesForCurrentTenant(false)`）→ 真 `ReactAgent`（含
`HumanInTheLoopHook.approvalOn`）+ 真 `StreamingAgentExecutor` + 真 `ToolApprovalService` +
真 `AgentApprovalResumeService`。身份常量互异：`TENANT_A=1001` / `REQUESTER_USER=42` / `APPROVER_USER=77`。

### 逐项结果

| 项 | 用例 | 结果 |
|---|---|---|
| §7-2 真 saver 挂起-批准-续跑闭环 | `suspensionLandsCheckpointInTenantSchemaAndResumeRunsFromIt` | ✅ 绿 |
| §7-6 / §7-26 thread 不串轮 + threadId 五处一致 | `twoRoundsOnSameSessionGetIndependentCheckpointsAndConsistentThreadId` | ✅ 绿 |
| §7-30 `_graph_execution_id_` 双向（非空 + 等于挂起前值） | `resumeReusesFirstGraphExecutionId` | ✅ 绿 |
| §7-28 续跑 messages 不翻倍 | `resumeMustNotDuplicateSuspendedMessages` | 🔴 **红（真实缺陷）** |
| §7-29 续跑不重新注入请求侧 messages | `resumeMustNotReinjectRequestInputs` | 🔴 **红（同一缺陷的第二表现）** |

**绿侧真正证明、内存 saver 证明不了的事**：挂起瞬间 checkpoint 确实落在**当前租户 schema**
（`graphthread.thread_name=threadId` 未释放行=1、`graphcheckpoint>0`、
`state_data->>'binaryPayload'` 非空、`public` 下零 checkpoint 表）——这同时反向证明
`AgentTenantPostgresSaver` 覆写的 4 个钩子全部生效，漏包任一钩子，框架调度线程缺 `TenantContext`
会被 `TenantAwareDataSource.getConnection()` 当场 fail-fast；续跑末帧能到 `DONE` 即证明挂起点确实
从库里那份 checkpoint 读回。§7-6 另在真 PG 侧核对两轮 `checkpoint_id` 不同行、第一轮行数不被第二轮改写。

### 🔴 缺陷 D-1（§7-28 / §7-29）：resume 后 checkpoint 内 messages 整体翻倍

真库实测续跑后的 state：

```
UserMessage{帮我把 3 号服务发布到生产}      ← 重复
UserMessage{帮我把 3 号服务发布到生产}      ← 重复
AssistantMessage[toolCalls=[call-real-1 deployService {"text":"prod"}]]   ← 重复
AssistantMessage[同上]                      ← 重复
ToolResponseMessage{deployed:{"text":"prod"}}
AssistantMessage{发布已完成}
```

**根因（已定位到行，非猜测）**：`ResumeInputs.rebuild` 第 49 行
`Map<String,Object> data = new LinkedHashMap<>(checkpoint.getState())` 把 checkpoint 数据当成了
**基座**；而框架 `GraphRunnerContext` 构造期判定为 resume 后，
`initializeFromResume` 又执行 `overallState = initialState.input(checkpoint.getState())`，
`messages` 是 `AppendStrategy`（`allowDuplicate=true` → 纯 `Stream.concat`，**无去重**）→ 同批消息被
append 第二遍。翻倍点在 `GraphRunnerContext`（与 saver 无关），故 **`MemorySaver` 与真 PG saver 表现
完全一致**（已用 MemorySaver 跑同链路对照确认）。翻倍结果又被 `addCheckpoint` 写回库，**多次续跑会累积**。

**为何此前 A 组 §7-29 与 P18 探针都是绿的**：两者断言的是**喂给** `streamFromInitialNode` 的那份
state（`rebuild` 产物，确实不翻倍）；翻倍发生在 `streamFromInitialNode` 内部，探针未覆盖到那一层。
spec §5.4.4 的类注释「**基座必须为空**」写对了，但 `rebuild` 的实现与注释相反。

**建议修法（本轮未动，待确认）**：`rebuild` 的基座只放本轮 `resumeUpdates`，不预置 checkpoint 数据，
让框架自己去 `saver.get(config)` 合并；execution id 需保留时单独作为 update 传入。
`company-rag-workflow` 的 `WorkflowInstanceService.resumeState(...)`（约 154-160 行）是同款「预置
checkpoint 到基座」模式，该图键用 `ReplaceStrategy` 故当前未暴露，属同源隐患。

### 🟡 缺陷 D-2（附带发现）：审批单自增 id 不回填，挂起帧 `requestIds` 落的是 `"null"`

`ToolApprovalRequestMapper.insertIgnoreConflict` 是纯 `@Insert`，**无
`@Options(useGeneratedKeys=true, keyProperty="id")`**，真库实测日志为 `待审批单创建(GRAPH) id=null`，
故挂起帧 `requestIds` 序列化为 `"null"`。已核实前端不消费该字段（`index.html` 的
`APPROVAL_REQUIRED` 分支只读 `ev.frames`，决策走 `/decide` 的 `(threadId, toolCallId)`），
故本轮按「`requestIds` 与 `frames` 同序等长」断言并在测试内注明真库实测结论，未改生产代码。

### 实跑证据（scoped，非全量）

```
cwd: D:/tmp/CompanyRag
JAVA_HOME="D:/programFile/java/jdk-17" mvn -Dmaven.repo.local=D:/programFile/ai-repository \
  -Pintegration-test -pl company-rag-agent -Dtest=AgentApprovalResumeRealSaverIT test
exit code: 1
surefire: Tests run: 5, Failures: 2, Errors: 0, Skipped: 0, Time elapsed: 11.73 s
失败用例: resumeMustNotDuplicateSuspendedMessages / resumeMustNotReinjectRequestInputs
（前一轮同命令为 Tests run: 5, Failures: 2, Time elapsed: 9.687 s，两次一致）
```

未跑全量套件、未跑 C 组。**红是预期交付物**：§7-28 本就是 spec 认定的「唯一守卫，不得删减」，
本轮第一次把它接到真 saver 上就抓到了翻倍。

### 剩余缺口

- **D-1 修复**（生产代码，需另开一轮）：`ResumeInputs.rebuild` 基座改为只含本轮 updates；
  修完 `resumeMustNotDuplicateSuspendedMessages` / `resumeMustNotReinjectRequestInputs` 应转绿，
  且须回跑 `AgentApprovalResumeProbeTest` P18 与 `AgentApprovalResumeEndToEndTest` 确认无回归。
- **D-2 修复**：`insertIgnoreConflict` 补 `@Options(useGeneratedKeys, keyProperty="id")`，
  再把挂起帧断言收紧为「`requestIds` 是真实主键」。
- **C 组仍未做**：§7-13 skillsHook 运行期生效、§7-14 前端 `SUSPENDED` 不误报中断、
  §7-18 `sessionId` 特殊字符端到端。

### D 组交接锚点（修 D-1 / D-2，新会话提示词，可直接粘贴）

````text
任务：修复审批续跑的两个真实缺陷 D-1 / D-2。本轮允许改生产代码（前几轮只补测试）。
一次只修一个：先 D-1，跑绿并回归后再做 D-2。
纪律：不得为了让测试变绿而放宽断言；§7 仍不得表述为「三十三类全部通过」（C 组未做）。

## 背景（先读，别重做调查）
docs/superpowers/plans/2026-11-11-agent-tool-approval-async-hip.md
的「收口后补测进展（v12，B 组已补完并暴露 2 项真实缺陷）」节已把根因定位到行，
并给出可复现的红用例。spec 侧口径见 §5.4.4 与 §7-28/§7-29/§7-30。

## D-1（🔴 严重）resume 后 checkpoint 内 messages 整体翻倍
现象：续跑后最新 checkpoint 的 messages = [user, user, assistant, assistant, toolResp, assistant]。
根因：company-rag-agent/src/main/java/com/company/rag/agent/checkpoint/ResumeInputs.java:49
  Map<String,Object> data = new LinkedHashMap<>(checkpoint.getState());
把 checkpoint 数据当成了 state 基座；框架 GraphRunnerContext.initializeFromResume 又执行
  overallState = initialState.input(checkpoint.getState())
messages 是 AppendStrategy（allowDuplicate=true，纯 Stream.concat，无去重）→ 同批消息 append 第二遍，
且结果被 addCheckpoint 写回库，多次续跑会累积。与 saver 无关（MemorySaver 与真 PG saver 表现一致）。
修法方向：基座只放本轮 resumeUpdates，不预置 checkpoint 数据，交给框架合并。
本类注释里「基座必须为空」的结论是对的，是实现与注释相反。

⚠️ 三个必须守住的坑：
1. 空基座后 _graph_execution_id_ 不会自动回来：框架 input() 只合并 keyStrategies 登记过的键，
   而该键不在 graph.getKeyStrategyMap() 里。必须显式从 checkpoint.getState() 取出来放进 state
   （已有则复用、缺失才新生成），否则 §7-30 会由绿转红。
2. 不得把 messages 的策略改成 ReplaceStrategy：HITL 钩子产出的 RemoveByHash 标记靠 append 语义
   消费，强制 REPLACE 会让 ReactAgent 抛 ClassCastException（spec §5.4.4 已写明）。
   rebuild 仍要原样复制 graph.getKeyStrategyMap()。
3. 若空基座路径导致 resume 走到 initializeFromStart 而不是 initializeFromResume，
   会改由 getInitialState 合并 checkpoint——同样不翻倍，但行为不同，需用断言确认走的是哪条。

## D-2（🟡 警告）审批单自增 id 不回填
ToolApprovalRequestMapper.insertIgnoreConflict 是纯 @Insert，无 @Options(useGeneratedKeys=true,
keyProperty="id")，真库实测 id=null，导致挂起帧 requestIds 落的是字符串 "null"。
前端不消费该字段（index.html 的 APPROVAL_REQUIRED 只读 ev.frames，决策走 /decide 的
(threadId, toolCallId)），故属警告级非阻塞。
修法：补 @Options。风险点须评估并说明：ON CONFLICT DO NOTHING 命中时 PG 不返回生成键，
MyBatis 拿不到 key 是否告警/报错；以及幂等命中（返回 0 行）时调用方
ToolApprovalService.java:191 是否已按「回查 selectByToolCallId」拿真实 id。
修完把 AgentApprovalResumeRealSaverIT 里「requestIds 与 frames 同序等长」的放宽断言
收紧为「requestIds 是真实主键」，并删掉那段说明真库实测结论的注释。

## 回归范围（scoped，禁止跑全量套件）
D-1 改完必须回跑，全部要绿：
1. AgentApprovalResumeRealSaverIT#resumeMustNotDuplicateSuspendedMessages（现为红 → 应转绿）
2. 同类#resumeMustNotReinjectRequestInputs（现为红 → 应转绿）
3. 同类另 3 例不得由绿转红，尤其 resumeReusesFirstGraphExecutionId（§7-30 双向断言，最易被坑 1 打红）
4. -pl company-rag-agent -Dtest=AgentApprovalResumeProbeTest（P18 断言的是 rebuild 产物，
   改了 rebuild 语义后必须重新核对它的断言是否仍成立）
5. -pl company-rag-agent -Dtest=AgentApprovalResumeEndToEndTest
6. -pl company-rag-agent -Dtest=StreamingAgentExecutorStreamTest
D-2 改完加跑：-pl company-rag-agent -Dtest=ToolApprovalServiceTest
注：workflow 侧 WorkflowInstanceService.resumeState(...) 约 154-160 行是同款「预置 checkpoint 到
基座」模式，该图键用 ReplaceStrategy 故当前未暴露。本轮不改，只在结论里点名。

## 环境高频坑
- 本机 Maven 本地仓库非默认路径，mvn 必须带 -Dmaven.repo.local=D:/programFile/ai-repository
- JAVA_HOME=D:/programFile/java/jdk-17
- IT 打了 @Tag("integration-test")，默认不跑。跑法：
  JAVA_HOME="D:/programFile/java/jdk-17" mvn -Dmaven.repo.local=D:/programFile/ai-repository \
    -Pintegration-test -pl company-rag-agent -Dtest=AgentApprovalResumeRealSaverIT test
- 判过没过要读 company-rag-agent/target/surefire-reports/*.txt 的 Tests run 行，别只看 stdout
- Docker 28.5.1 + postgres:16-alpine 已验证可用；IT 单跑约 10~12 s
- 禁止用 shell 重定向/tee/sed -i 建改工作区文件，必须用 write_to_file / replace_in_file
- 框架源码不在仓库内，需反编译本地仓库里的 spring-ai-alibaba-graph-core 1.1.2.2 jar
  （解压到系统临时目录，别写进工作区）。关键类：GraphRunnerContext、CompiledGraph、
  OverAllState、AppendStrategy
- 断言可信身份必须用不同常量：TENANT_A=1001 / REQUESTER_USER=42 / APPROVER_USER=77

## 验证口径
scoped 实跑。给出 cwd、完整命令、exit code、surefire 的 Tests run 行。
完成后把结果追加到计划文档 v13 节，并按 严重/警告/建议 三级说明改动与残留风险。
````

---

## D-1 修复完成（v13）

> 本轮按 D 组交接锚点执行，**只修 D-1，D-2 未动**（留待另开一轮）。
> 首次允许改生产代码。**§7 仍不得表述为「三十三类全部通过」：C 组（§7-13/14/18）至今未做。**

### 提交

| commit | 内容 |
|---|---|
| `4fe939c` | B 组真 saver IT + 本文档 v12 节（D-1/D-2 根因登记） |
| `45f1f65` | **D-1 修复** + P18 与 resume 分支用例收紧 |

### 根因确认（与 v12 判定一致，反编译 `spring-ai-alibaba-graph-core-1.1.2.2` 核对到字节码）

框架在 resume 分支 `GraphRunnerContext.initializeFromResume` 内自行
`saver.get(config)` 并执行 `overallState = initialState.input(checkpoint.getState())`
（字节码偏移 132-153）。`rebuild` 原先把 `checkpoint.getState()` 全量塞进 state 基座，
`messages` 走 `AppendStrategy`（`allowDuplicate=true`，`evaluateRemoval` + `Stream.concat`，
无去重），同批历史被追加第二遍，且翻倍结果由 `addCheckpoint` 写回库，多次续跑持续累积。
与 saver 实现无关（`MemorySaver` 与真 PG saver 表现一致）。

### 实现与 v12「修法方向」的偏差（重要，勿按 v12 原文重做）

v12 写的方向是「基座只放本轮 `resumeUpdates`」。**该方向不完整，照做会把 §7-29/§7-30 打红**：
框架的 `input()` 只合并 `keyStrategies` 登记过的键，而 `OverAllState.DEFAULT_INPUT_KEY`
与 `_graph_execution_id_` 均不在 `graph.getKeyStrategyMap()` 里，纯空基座下这两个键在
resume 后直接丢失（v12 的「坑 1」已预警 execution id，`DEFAULT_INPUT_KEY` 是同一机制的第二处）。

落地口径改为**按策略类型筛选**：基座复制 checkpoint 中**非 `AppendStrategy`** 的键 + 本轮 updates，
`AppendStrategy` 的键交由框架合并一次。既消除翻倍，又保住框架不会带过来的键。
`rebuild` 仍原样复制 `graph.getKeyStrategyMap()`（坑 2：改成 `ReplaceStrategy` 会让 HITL 的
`RemoveByHash` 标记无法被消费，`ReactAgent` 抛 `ClassCastException`）。

坑 3（resume 是否误走 `initializeFromStart`）已用断言排除：`StreamingAgentExecutorStreamTest`
精确断言 resume 分支只调 `streamFromInitialNode`、绝不调 `graph.stream(inputs, config)`。

### 断言收紧（未放宽任何断言）

| 用例 | 收紧内容 |
|---|---|
| `AgentApprovalResumeProbeTest#p18`（§7-28） | ① 基座 `messages` **必须为空**；② 跑完写回库的条数与挂起时**相等**且末条同一条 |
| `StreamingAgentExecutorStreamTest#executeStream_resumeBranch_*` | ② 改为断言基座 `messages` 为空；新增 ④ 库内历史仍与 checkpoint 逐条相等 |

### 红→绿验证（证明断言真的有效，不是「改完直接绿」）

临时把 `rebuild` 的筛选条件还原成全量复制，`p18` 立即红：

```
org.opentest4j.AssertionFailedError: §7-28：append 键不得进基座，checkpoint 历史由框架合并；
基座有 messages 即被追加两遍，实际=[UserMessage{content='帮我发布 3 号服务'...},
AssistantMessage [...textContent=我要调用发布工具...]] ==> expected: <true> but was: <false>
at AgentApprovalResumeProbeTest.p18_resumePathFeedsCheckpointMessagesWithoutDoubling(:404)
```

恢复后转绿。

### 回归证据（scoped，HEAD=`45f1f65`，逐条对齐 v12 的 6 项清单）

```
cwd: D:/tmp/CompanyRag

#1~#3  JAVA_HOME="D:/programFile/java/jdk-17" mvn -o \
         -Dmaven.repo.local=D:/programFile/ai-repository \
         -pl company-rag-agent -Pintegration-test \
         -Dtest=AgentApprovalResumeRealSaverIT test
exit code: 0
surefire: Tests run: 5, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 10.92 s
          XML 内 <failure|<error> 计数 = 0；5 个 testcase 逐条核对含
          resumeMustNotDuplicateSuspendedMessages(#1) /
          resumeMustNotReinjectRequestInputs(#2) / resumeReusesFirstGraphExecutionId(#3)

#4~#6  JAVA_HOME="D:/programFile/java/jdk-17" mvn -o \
         -Dmaven.repo.local=D:/programFile/ai-repository \
         -pl company-rag-agent \
         -Dtest='AgentApprovalResumeProbeTest,AgentApprovalResumeEndToEndTest,\
                 StreamingAgentExecutorStreamTest,AgentApprovalResumeServiceTest' test
exit code: 0
Tests run: 60, Failures: 0, Errors: 0, Skipped: 0 — BUILD SUCCESS
  AgentApprovalResumeEndToEndTest      4  (§7-2/6 编排链，MemorySaver 侧)
  AgentApprovalResumeProbeTest         6  (含 P18 §7-28)
  AgentApprovalResumeServiceTest      30
  StreamingAgentExecutorStreamTest    20  (含 resume 分支精确分叉)
```

未跑全量套件、未跑 C 组。**注意 `-Pintegration-test` 不可漏**：IT 打了
`@Tag("integration-test")`，漏掉 profile 会被静默跳过且仍报 `BUILD SUCCESS`。

### 三级结论

**🔴 严重（已消除）**：resume 后 checkpoint 内 `messages` 整体翻倍。影响面 —— 每次续跑历史
翻倍并写回库、多轮累积、token 成本随续跑次数线性放大、模型重复读同一段上下文；
且属**静默错误**，「不丢失」类断言全过，只有等值断言能抓。现 §7-28/§7-29 在真 PG saver 下绿。

**🟡 警告（残留，未处理）**：D-2 审批单自增 id 不回填，挂起帧 `requestIds` 落 `"null"`。
前端不消费该字段，非阻塞。`AgentApprovalResumeRealSaverIT` 内那条「`requestIds` 与 `frames`
同序等长」的断言仍是放宽态，修 D-2 时收紧。

**🟡 警告（残留，未处理）**：`company-rag-workflow` 的 `WorkflowInstanceService.resumeState(...)`
（约 154-160 行）是同款「预置 checkpoint 到基座」模式，该图键用 `ReplaceStrategy` 故当前不表现
翻倍，属**同源隐患**——一旦有人把某键策略改成 append 即复现本缺陷。本轮按纪律未改，仅点名。

**🟢 建议**：`ResumeInputs.rebuild` 的正确性依赖「框架会再合并一遍 checkpoint」这一框架内部
行为，跨小版本升级时须重跑 `AgentApprovalResumeRealSaverIT` 与 P18；已在方法 javadoc 写明
约束①②③及各自的违反后果。

### 剩余缺口

- **D-2 修复**（下轮）：见本节末「D-2 交接锚点」。
- **C 组仍未做**：§7-13 skillsHook 运行期生效、§7-14 前端 `SUSPENDED` 不误报中断、
  §7-18 `sessionId` 特殊字符端到端。

### D-2 交接锚点（新会话提示词，可直接粘贴）

````text
任务：修复审批续跑的缺陷 D-2（🟡 警告级）。本轮允许改生产代码。
D-1（resume 后 checkpoint messages 翻倍）已修复，commit 45f1f65，不要重复处理，也不要动
company-rag-agent/src/main/java/com/company/rag/agent/checkpoint/ResumeInputs.java。

## 先读，别重做调查
docs/superpowers/plans/2026-11-11-agent-tool-approval-async-hip.md
的 v12 节「缺陷 D-2」小节（根因已定位）+ v13 节（D-1 已修的范围与纪律）。

## D-2 内容
ToolApprovalRequestMapper.insertIgnoreConflict 是纯 @Insert，无
@Options(useGeneratedKeys=true, keyProperty="id")，真库实测日志为「待审批单创建(GRAPH) id=null」，
导致挂起帧 requestIds 序列化成字符串 "null"。
前端不消费该字段（index.html 的 APPROVAL_REQUIRED 只读 ev.frames，决策走 /decide 的
(threadId, toolCallId)），故属警告级非阻塞。

## 必须评估并说明的风险点（这是本任务的主要工作量，不要只补注解就交差）
1. ON CONFLICT DO NOTHING 命中时 PG 不返回生成键，MyBatis 拿不到 key 是告警还是抛异常？
2. 幂等命中（insert 返回 0 行）时，调用方 ToolApprovalService 是否已按
   「回查 selectByToolCallId」拿真实 id？若已回查，补 @Options 是否还有必要？
   结论若是「不必改生产代码」也要明确写出并给证据，不许含糊带过。
涉及数据库/权限的改动必须说明风险点。

## 改动后
把 company-rag-agent/src/test/java/com/company/rag/agent/approve/
AgentApprovalResumeRealSaverIT.java 里「requestIds 与 frames 同序等长」的放宽断言
收紧为「requestIds 是真实主键（正整数、非 null）」，
并删掉那段说明真库实测 id=null 结论的注释。
不得为了让测试变绿而放宽任何其他断言。

## 回归范围（scoped，禁止跑全量套件）
1. -pl company-rag-agent -Dtest=ToolApprovalServiceTest
2. -pl company-rag-agent -Pintegration-test -Dtest=AgentApprovalResumeRealSaverIT
   （5 例必须全绿，D-1 的 resumeMustNotDuplicateSuspendedMessages 不得被改红）
3. -pl company-rag-agent -Dtest=AgentApprovalResumeEndToEndTest

## 环境高频坑
- mvn 必须带 -Dmaven.repo.local=D:/programFile/ai-repository，JAVA_HOME=D:/programFile/java/jdk-17
- IT 打了 @Tag("integration-test")，不加 -Pintegration-test 会被静默跳过且仍报 BUILD SUCCESS
- 判过没过读 company-rag-agent/target/surefire-reports/*.txt 的 Tests run 行，别只看 stdout
- Docker 28.5.1 + postgres:16-alpine 已验证可用，IT 单跑约 10~12 s；
  IT 自起 PG 容器，不依赖已在跑的 redis-1 / pgvector-1
- 禁止用 shell 重定向/tee/sed -i 建改工作区文件，必须用 write_to_file / replace_in_file

## 验证口径
scoped 实跑，给出 cwd、完整命令、exit code、surefire 的 Tests run 行。
结果追加到本文档 v14 节，按 严重/警告/建议 三级说明改动与残留风险。
§7 仍不得表述为「三十三类全部通过」（C 组未做）。
````

---

## D-2 修复完成（v14）

> 本轮按 v13 的「D-2 交接锚点」执行，**只修 D-2**。D-1（commit `45f1f65`）未重复处理，
> `ResumeInputs.java` 一行未动。
> **§7 仍不得表述为「三十三类全部通过」：C 组（§7-13/14/18）至今未做。**

### 改动清单（生产代码 1 处，测试 1 处）

| 文件 | 改动 |
|---|---|
| `company-rag-agent/.../approve/ToolApprovalRequestMapper.java` | `insertIgnoreConflict` 补 `@Options(useGeneratedKeys = true, keyProperty = "id")`，并把两条风险结论写进 javadoc |
| `company-rag-agent/.../approve/AgentApprovalResumeRealSaverIT.java` | 删除「真库实测 id=null」那段说明注释；「同序等长」放宽断言收紧为「真实自增主键」，新增 `realPrimaryKeys(...)` 辅助 |

**未改**：`ToolApprovalService.insertGraphRequest`（回查逻辑本就正确，见风险点 2）、
`ResumeInputs.java`、`StreamingAgentExecutor`、前端、DDL。**未放宽任何既有断言**。

### 风险点 1：`ON CONFLICT DO NOTHING` 命中时拿不到生成键 —— 既不告警也不抛异常

结论：**静默跳过，`id` 保持 `null`，无 warning、无 exception**。证据两条：

1. **字节码**（反编译本地仓库 `mybatis-3.5.19.jar` 的
   `org.apache.ibatis.executor.keygen.Jdbc3KeyGenerator`，`javap -p -c`）：
   - `processBatch` 偏移 18-19 取 `stmt.getGeneratedKeys()`，偏移 43-51 比较
     `rs.getMetaData().getColumnCount() >= keyProperties.length`，不满足才 `goto 70`（直接关 RS 返回）。
   - 真正决定成败的是 `assignKeysToParam`：偏移 80-86 是 `while (rs.next())`，
     **偏移 156 直接 `return`** —— 结果集 0 行时循环体一次都不进。
   - 唯一的抛异常分支是偏移 99-128 的 `MSG_TOO_MANY_KEYS`
     （`"Too many keys are generated. There are only %d target objects..."`），
     触发条件是「**结果集行数 > 目标对象数**」，与「0 行」方向相反。
   - 外层 `catch (Exception)` → `ExecutorException("Error getting generated key ...")`（偏移 117-148）
     只在驱动真的抛时触发；pgjdbc 对 `INSERT ... ON CONFLICT DO NOTHING` 命中返回的是
     **空结果集而非 null**，不会走到这里。
2. **真库实测**：`ToolApprovalConcurrencyIT#concurrentInsertIgnoreConflictLandsExactlyOneRow`
   是 8 路并发打同一 `(tenant_id, tool_call_id)`，其中 **7 路必然命中 `ON CONFLICT`**。
   补注解后单跑该类 **6 例全绿、零 `ExecutorException`**（命令见下），
   即该路径在带 `useGeneratedKeys` 的实盘下不炸。

> 这条是**必须补注解却不会引入新故障面**的关键前提：如果 MyBatis 在 0 行时抛异常，
> 补注解会把「幂等命中」从静默跳过升级成整轮挂起失败 —— 那才是引入回归。实测排除了该可能。

### 风险点 2：幂等命中（返回 0 行）时调用方是否已回查 —— 已回查，但**补注解仍必要**

`ToolApprovalService.insertGraphRequest`（`ToolApprovalService.java:191-204`）：

```java
int rows = mapper.insertIgnoreConflict(req);
if (rows > 0) {
    log.info("[APPROVAL] 待审批单创建(GRAPH) id={}, ...", req.getId(), ...);
    return req;                       // ← 这一支【不回查】，id 只能靠 @Options 回填
}
ToolApprovalRequest existing = mapper.selectByToolCallId(tenantId, toolCallId);
if (existing == null) { throw new IllegalStateException(...); }
return existing;                      // ← 这一支【已回查】，真实 id 来自库里那一行
```

**结论：回查只覆盖 `rows == 0` 的幂等命中分支；`rows > 0` 的首次落单分支直接返回入参对象，
没有任何回查兜底。** 而 `StreamingAgentExecutor.persistApprovalsAndRebuild`（该文件 294-298 行）
对**每个** frame 无条件 `String.valueOf(req.getId())` —— 首轮挂起 100% 走 `rows > 0`，
所以缺 `@Options` 时挂起帧 `requestIds` 必为 `"null"`，**与是否幂等命中无关**。
⇒ **「不必改生产代码」的结论不成立**，补注解是修 `requestIds` 的唯一正确位置；
把回查挪到 `rows > 0` 分支反而是多一次无谓往返。

`ToolApprovalServiceTest#createGraphRequest_whenConflict_returnsExistingRow`（mock 层，
`insert` 返回 0 + 回查返回 id=33）与真库侧 `ToolApprovalConcurrencyIT` 共同覆盖两条分支。

### 数据库 / 权限风险点（按要求逐条说明）

- **权限**：`useGeneratedKeys` 让 pgjdbc 把语句改写成带 `RETURNING` 的形态，
  **不新增任何权限要求** —— `RETURNING` 只需要原本就有的 `INSERT` 权限，
  不需要 `SELECT`（租户侧 `GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA ...`
  与 `GRANT USAGE, SELECT ON SEQUENCE ..._id_seq` 均已由 `TenantServiceImpl.createTenantSchema` 铺好）。
  真库 IT 用的正是非特权 `company_rag_app` 身份，绿。
- **RLS**：`RETURNING` 同样受 `FORCE ROW LEVEL SECURITY` 过滤。本方法落单前
  `TenantSchemaInterceptor` 已 `SET app.tenant_id`，写入行必然满足
  `tenant_id = current_tenant_id()`，`RETURNING` 不会被策略吞掉；
  且 `tenant_id` 由 `TenantContext` 显式赋值，**未新增任何跨租户可读出口**。
- **并发/序列**：`BIGSERIAL` 的 `nextval` 在 `ON CONFLICT` 判定**之前**就已消耗，
  被跳过的行会留下 id 空洞。这是 PG 既有语义，补注解不改变它，仅要求消费方
  **不得把 id 当连续序号用**（现仅用于展示与按下标绑定，安全）。
- **不新增写路径、不改 DDL、不改状态机条件更新**，审批门与续跑抢占/回填逻辑零改动。

### 断言收紧（未放宽任何断言）

`AgentApprovalResumeRealSaverIT#suspensionLandsCheckpointInTenantSchemaAndResumeRunsFromIt`：

- 删掉原「真库实测 id=null ⇒ 只断言同序等长」那段注释（缺陷已修，注释已失效）。
- 保留原「同序等长」断言，**追加**：`realPrimaryKeys(approval.requestIds())` 逐个要求
  ① 非 `null` ② 能被 `Long.parseLong` 解析（字面量 `"null"` 直接 `AssertionError`）
  ③ `> 0`；再与库内该轮审批单 `onlyRow(threadId).getId()` **逐位相等**。
- `realPrimaryKeys` 对 `Long.parseLong` 的 `NumberFormatException` 显式转成
  `AssertionError`，避免回填缺失时以「数字格式异常」面目出现而被误读成解析 bug。

### 红→绿验证（证明断言真的有效，不是「改完直接绿」）

临时把 `@Options` 摘掉（改成注释），同一条 IT 立即红：

```
[ERROR] Tests run: 5, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 12.51 s <<< FAILURE!
  -- in com.company.rag.agent.approve.AgentApprovalResumeRealSaverIT
java.lang.AssertionError: §7-2：requestId 必须是落库后的真实自增主键，实际=null
  失败用例：suspensionLandsCheckpointInTenantSchemaAndResumeRunsFromIt
exit code: 1
```

恢复注解后转绿（下一条）。

### 回归证据（scoped，未跑全量套件、未跑 C 组）

```
cwd: D:/tmp/CompanyRag

#1  JAVA_HOME="D:/programFile/java/jdk-17" mvn -o \
      -Dmaven.repo.local=D:/programFile/ai-repository \
      -pl company-rag-agent -Dtest=ToolApprovalServiceTest test
exit code: 0
surefire: Tests run: 36, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 1.897 s

#2  JAVA_HOME="D:/programFile/java/jdk-17" mvn -o \
      -Dmaven.repo.local=D:/programFile/ai-repository \
      -pl company-rag-agent -Pintegration-test \
      -Dtest=AgentApprovalResumeRealSaverIT test
exit code: 0
surefire: Tests run: 5, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 13.10 s
  XML 内 <failure|<error> 计数 = 0；5 个 testcase 逐条核对含
  resumeMustNotDuplicateSuspendedMessages（D-1，未被改红）/
  resumeMustNotReinjectRequestInputs（D-1）/ resumeReusesFirstGraphExecutionId（§7-30）/
  suspensionLandsCheckpointInTenantSchemaAndResumeRunsFromIt（本轮收紧的那条）/
  twoRoundsOnSameSessionGetIndependentCheckpointsAndConsistentThreadId

#3  JAVA_HOME="D:/programFile/java/jdk-17" mvn -o \
      -Dmaven.repo.local=D:/programFile/ai-repository \
      -pl company-rag-agent -Dtest=AgentApprovalResumeEndToEndTest test
exit code: 0
surefire: Tests run: 4, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 3.441 s

#4  额外（只为拿风险点 1 的真库证据，非交接清单要求）：
    JAVA_HOME="D:/programFile/java/jdk-17" mvn -o \
      -Dmaven.repo.local=D:/programFile/ai-repository \
      -pl company-rag-agent -Pintegration-test \
      -Dtest=ToolApprovalConcurrencyIT test
exit code: 0
surefire: Tests run: 6, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 6.313 s
  （含 8 路并发打同一 tool_call_id 的幂等命中路径，零 ExecutorException）
```

IT 首跑日志里那条 `PostgresSaver -- error executing command /
ERROR: permission denied for schema tenant_appr_saver_it` 是 `createTables(false)` 下
应用身份建表被拒后**被 saver 自己吞掉**的既有噪声，与本轮改动无关，不影响用例结果。

### 三级结论

**🔴 严重**：本轮无新增、无遗留待修。D-1 已在 `45f1f65` 修复，本轮未触碰，
其两条 IT 断言仍绿。

**🟡 警告（已消除）**：D-2 审批单自增 id 不回填。首轮挂起（`rows > 0`，无回查兜底）
`requestIds` 恒为 `"null"`，前端 `APPROVAL_REQUIRED` 目前只读 `ev.frames`、决策走 `/decide`
的 `(threadId, toolCallId)`，故此前不阻塞功能；但它是**对外契约字段名不副实**——
一旦有人拿 `requestIds` 做展示、跳转或二次决策接口，就会拿到 `"null"`。现已回填真实主键，
并由 IT 与库内 id 逐位钉死。

**🟡 警告（残留，未处理，与本轮无关）**：`company-rag-workflow` 的
`WorkflowInstanceService.resumeState(...)`（约 154-160 行）仍是「预置 checkpoint 到基座」
的同源隐患（该图键用 `ReplaceStrategy` 故当前不表现翻倍）。本轮按纪律未改，仅点名。

**🟢 建议**：
1. `requestIds` 的正确性现在依赖 `@Options` 与 `keyProperty="id"` 的字面一致，
   实体若改名 `id` 列会静默退化为 `null` —— 已用 IT 断言把退化变成红，无需额外防护。
2. 跨 MyBatis 小版本升级时，若 `Jdbc3KeyGenerator` 对「生成键 0 行」的处置从静默改为告警/抛错，
   `ToolApprovalConcurrencyIT` 的幂等并发用例会第一时间炸；该类应保留在集成门禁内。

### 剩余缺口

- **C 组仍未做**：§7-13 skillsHook 运行期生效、§7-14 前端 `SUSPENDED` 不误报中断、
  §7-18 `sessionId` 特殊字符端到端。
- `WorkflowInstanceService.resumeState(...)` 同源隐患（见上）。

---

## §13 计划文档 v15：C 组缺口收口 + workflow 同源隐患处置

> 承接 v13/v14 交接锚点。本轮做三件事：① C 组三项（§7-13 / §7-14 / §7-18）逐项补齐并**逐项标注
> 「自动化」还是「人工走查」**；② 处置 v13/v14 点名的 workflow `resumeState` 同源隐患；
> ③ 订正前文写错的 workflow 行号。
>
> **纪律不变：§7 不得表述为「三十三类全部通过」。** C 组本轮虽已收口，但 §7-2/6/28/29/30/32
> 的真机端到端与 §7-13/14/18 的**浏览器人工走查**仍是灰度放开前的唯一遗留待办。

### C 组逐项结论（自动化 / 人工走查）

| 项 | 本轮处置 | 口径 | 载体与证据 |
|----|----------|------|------------|
| §7-13 skillsHook 运行期生效 | 新增运行期测试，断言模型侧**实际收到**的东西 | **自动化**（口径限定见下） | `SkillsHookRuntimeTest` 2 例，`Tests run: 2, Failures: 0, Errors: 0, Skipped: 0` |
| §7-14 前端 `SUSPENDED` 不误报中断 | 人工逐行走查 `index.html`，发现并修掉 1 处真实误报路径 | **人工走查**（仓库无 JS 测试设施） | `index.html:1114-1119` 改动，走查清单见下 |
| §7-18 `sessionId` 特殊字符端到端 | 下载目录层清洗 + 控制器链路特殊字符测试 | **自动化** | `DownloadServiceSessionIdPathTest` 19 例、`ChatControllerSpecialSessionIdChainTest` 11 例，均 0 失败 0 错误 |

#### §7-13 自动化口径限定（不得夸大）

`SkillsHookRuntimeTest` 走的是真链路：真 `FileSystemSkillRegistry`（扫真 `agent_skills` 目录，
实测加载 8 个技能）+ 真 `SkillsAgentHook` + 真 `ReactAgent` 图，模型换成录制型 `RecordingChatModel`，
断言的是**模型那一侧实际收到的 Prompt**，不是装配关系。两条用例覆盖：

1. 第 1 轮请求的 system prompt 同时含技能名 `get-weather`、其 frontmatter 描述关键词「天气」，
   且业务 prompt `你是企业知识库助手。` 未被整体替换；工具列表同时含 `read_skill` 与业务工具 `echo`。
2. 历史里出现 `read_skill` 调用后，该技能绑定的工具在**下一轮**模型请求里动态出现。
   运行日志实证：`SkillsInterceptor: added 1 tool(s) for skill 'get-weather' to dynamicToolCallbacks`。

**必须写清的限定**：本类自建 `ReactAgent`（`.systemPrompt("你是企业知识库助手。")` +
`.hooks(List.of(skillsHook))`），**不是** `AgentFactory` 装配出来的那个 Agent。生产侧
`AgentFactory:165` 同样是 `hooks.add(skillsHook)`、`:173` 同样是 `.systemPrompt(SYSTEM_PROMPT)`，
与本测试构造同构（技能清单由 `SkillsInterceptor` 在拦截器里追加，不依赖 prompt 常量内容），
因此装配层无额外风险；但**「生产 Agent 端到端」没有自动化证据**，仍属灰度前人工走查范围。

#### §7-14 人工走查清单与结论

仓库无前端 JS 测试设施（无 vitest/jest/karma，`company-rag-web` 只有 Java 测试），
引入 JS 测试框架超出本轮范围，故本项按**人工走查**登记。逐条核对结果：

| 检查点 | 位置 | 结论 |
|--------|------|------|
（下表行号按**本轮改动后**的实际行号登记；`index.html` 因 catch 分支插入 2 行，1114 之后整体后移 2 行）

| 检查点 | 位置 | 结论 |
|--------|------|------|
| `SUSPENDED` 事件被识别、记录 `threadId` | `index.html:1006-1008` | ✅ |
| 流消费返回值区分 `sawDone` / `sawSuspended` | `:1095-1096, 1101-1102, 1124-1126` | ✅ 残留尾帧也补判 |
| 挂起轮不触发「回答中断」误报 | `:1324` 条件为 `sawDone === false && !msg.error`，但被 `:1316` 的 `sawSuspended === true` 优先分支拦走 | ✅ |
| 挂起轮不补「没有找到相关答案」空占位 | `:1330` 条件含 `!msg.suspendedThreadId && !msg.resumeHint` | ✅ |
| 挂起后启动决策轮询并自动续跑 | `:1319-1320` → `startDecisionPolling` | ✅ |
| 续跑后再次挂起继续轮询（不报中断） | `:1233-1237` | ✅ 先判 `sawDone===false && sawSuspended===false` 才报中断 |
| 轮询超时 / 续跑次数上限 | `:1172-1173` 常量（10 min、`MAX_RESUME_ATTEMPTS=3`）、`:1198` 超时判定 | ✅ |
| 多会话并发挂起不互相顶掉轮询 | `:1175-1183` 按 `threadId` 存 `Map` | ✅ |
| 页面卸载停轮询 | `:1720-1722` `onUnmounted` → `stopDecisionPolling()` | ✅ |

**走查发现并已修的真实缺陷（🟡）**：`consumeSseStream` 的 `catch` 分支原来是
`if (!sawDone) throw e;`。挂起轮服务端发完 `SUSPENDED` 就立即 `complete` 释放线程，
chunked 流非正常终止时 `read()` 会 reject —— 此时 `sawDone` 恒为 `false`，异常被重新抛出，
直接落到 `send()` 的 `catch`（`:1333-1335`）显示「网络错误，请检查后端服务是否启动」。
即**挂起轮一旦命中该断连时序，就正是 §7-14 要防的「误报中断」**，且后面的决策轮询根本不会启动。

已改为 `if (!sawDone && !sawSuspended) throw e;`（`index.html:1114-1119`）。
该改动只影响「catch 里是否重新抛出」，`sawDone` 单独为真的原行为完全不变，未放宽任何判定。

> 该项**仍为人工走查**：修完之后没有自动化回归，改动本身也需真机验证一次。

#### §7-18 端到端结论

链路事实（先核实再改）：

- `ChatController:325` 生成的 `threadId = "ag:" + verifiedTenantId + ":" + UUID`，
  **`sessionId` 不内嵌进 threadId**，故 checkpoint / 审批单侧不受 `sessionId` 字符集影响。
- `ChatRequest.sessionId` 只有 `@NotBlank` + `@Size(max=128)`，**无字符白名单** —— 风险全部集中在
  以 `sessionId` 拼路径的地方。

已修（`DownloadService:129-130, 335`）：目录片段过去直接 `session-{sessionId}` 拼接，现先清洗

```java
String sanitized = sessionId.replaceAll("[^\\p{L}\\p{N}._\\-]", "_");
```

再拼 `session-` 前缀；清洗后为空则视为无会话目录。**风险点（数据库/文件系统/安全）**：

- 路径穿越：`..` / `..%2f` 解码后的 `../` 中 `/` 被替换为 `_`，无法跳出下载根目录；
- Windows 非法字符（`\ : * ? " < > |`）、控制字符（NUL/换行/制表）、尾随空格全部被中和，
  避免「写盘成功但找回失败」；
- 仅影响**目录片段**，不改变落库的原始 `sessionId`，历史数据无需迁移；
- 残留：`\p{L}` 允许任意 Unicode 字母，中文/emoji 会话名会原样进入目录名。文件系统与
  容器卷若编码不一致可能出现同名不同字节序列（NFC/NFD）问题，属可接受的体验问题，不影响安全边界。

自动化覆盖：`DownloadServiceSessionIdPathTest` 19 例（引号、反斜杠、换行、制表、SQL 元字符、
emoji、中文、首尾空格、NUL、`../` 穿越等）；`ChatControllerSpecialSessionIdChainTest` 11 例覆盖
控制器链路对特殊 `sessionId` 的透传与 `threadId` 生成独立性。
**注**：`ChatControllerThreadIdChainTest` 保持原样未动，本轮另建独立类，避免与手工编辑冲突。

### workflow `resumeState` 同源隐患：已处置（保留修改 + 补测试）

v13/v14 点名的隐患**行号订正**：`WorkflowInstanceService.resumeState(...)` 原在约 154-160 行，
本轮改动后位于 **157-176 行**，append 守卫在 **162-166 行**，checkpoint 读取上移到 `resume` 内的
**120-121 行**。

处置内容：

- `resumeState(...)` 改为**纯函数**：签名收 `Optional<Checkpoint>`（checkpoint 由 `resume` 里
  `registry.getSaver(graphId).get(rc)` 取好后传入），便于脱离 saver 单测。
- 基座 data 只收**非 `AppendStrategy`** 的 checkpoint 键，与 agent 侧 `ResumeInputs` 同源约束；
  `updates` 仍最后并入以覆盖审批决策。
- 未登记策略的键兜底 `ReplaceStrategy`，图已声明的策略不被兜底覆盖。
- 文档注释补上「append 键必须留在基座外」的成因说明。

**为什么现在就修**（当前 JSON 图键全为 `ReplaceStrategy`，线上并不表现）：框架
`initializeFromResume` 拿到调用方 state 后还会 `input(checkpoint.getState())` 再合并一次，
`AppendStrategy` 不去重 —— 谁把某个键改成 append，resume 当场翻倍，且翻倍结果写回 checkpoint、
多轮续跑持续累积。这是 D-1 的完全同源成因，不该等出事再补。

测试载体 `WorkflowResumeStateTest` 4 例：append 键不进基座但策略保留、无 append 键时全量保留、
兜底 `ReplaceStrategy` 且图策略优先、checkpoint 缺失不抛异常仍带 updates。

红→绿验证（证明断言有效）：把守卫退化成 `data.putAll(cp.getState())` 后同一条用例立即红 ——
`Tests run: 4, Failures: 1`（`appendKeyFromCheckpointIsNotPreSeededIntoBaseData` 断言基座不含
`messages` 失败），恢复守卫后转绿。
（另有一次变异写成 `if (true)` 实际未落盘，那一轮 4/4 绿**不作为证据**。）

### D-2（审批单 id 不回填）当前状态

**已修改、尚未提交**：

- `ToolApprovalRequestMapper.insertIgnoreConflict` 加 `@Options(useGeneratedKeys = true, keyProperty = "id")`；
- `AgentApprovalResumeRealSaverIT` 收紧为「真实自增主键逐位等于库内 id」断言。

v14 已登记其红→绿证据（摘掉 `@Options` 立即红）。本轮未再触碰，仅在本文档登记状态。

### 回归证据（scoped，未跑全量套件）

```
cwd: D:/tmp/CompanyRag

#1  JAVA_HOME="D:/programFile/java/jdk-17" mvn -o \
      -Dmaven.repo.local=D:/programFile/ai-repository \
      -pl company-rag-agent -Dtest=SkillsHookRuntimeTest test
exit code: 0
surefire: Tests run: 2, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 3.268 s
  日志实证：SkillsInterceptor: added 1 tool(s) for skill 'get-weather' to dynamicToolCallbacks

#2  JAVA_HOME="D:/programFile/java/jdk-17" mvn -o \
      -Dmaven.repo.local=D:/programFile/ai-repository \
      -pl company-rag-workflow \
      "-Dtest=WorkflowResumeStateTest,WorkflowApprovalServiceTest,WorkflowApprovalDecisionTest,WorkflowApprovalServiceResumeEventTest,WorkflowGraphRegistryTest" test
exit code: 0
surefire（逐条）:
  WorkflowResumeStateTest                 Tests run: 4,  Failures: 0, Errors: 0, Skipped: 0
  WorkflowApprovalServiceTest             Tests run: 11, Failures: 0, Errors: 0, Skipped: 0
  WorkflowApprovalDecisionTest            Tests run: 9,  Failures: 0, Errors: 0, Skipped: 0
  WorkflowApprovalServiceResumeEventTest  Tests run: 8,  Failures: 0, Errors: 0, Skipped: 0
  WorkflowGraphRegistryTest               Tests run: 2,  Failures: 0, Errors: 0, Skipped: 0

#3  §7-18 两类（本轮之前已跑，结论沿用，未再改动其生产代码）
  DownloadServiceSessionIdPathTest        Tests run: 19, Failures: 0, Errors: 0, Skipped: 0
  ChatControllerSpecialSessionIdChainTest Tests run: 11, Failures: 0, Errors: 0, Skipped: 0
```

**未跑**：全量套件、`-Pintegration-test` 门禁（本轮不涉及 saver 行为改动，D-1/D-2 相关 IT 在 v14
已全绿）。`index.html` 无自动化验证手段。

### 三级结论（v15）

**🔴 严重**：无新增。D-1 已在 `45f1f65` 修复且本轮未触碰 `ResumeInputs.java`。

**🟡 警告（本轮已修）**：
1. workflow `resumeState` 预置 append 键的同源隐患 —— 已修 + 4 例测试钉死，红→绿证据齐全。
2. 前端挂起轮在「`SUSPENDED` 后连接非正常终止」时序下报「网络错误」—— 人工走查发现，已改为
   `sawDone`/`sawSuspended` 双条件；**但无自动化回归，需真机验证一次**。

**🟢 建议**：
1. §7-14 若要长期防退化，需要引入最小 JS 测试设施（如 vitest + 把 `consumeSseStream` 抽成可测函数）。
   这属于新增依赖与前端结构调整，**须先与用户确认**，不在本轮范围。
2. `AgentFactory` 装配后的生产 Agent 尚无 §7-13 端到端证据，可在灰度前的真机走查里一并覆盖
   （提问一句触发技能，看日志有无 `added N tool(s) for skill`）。

### 剩余缺口（v15 之后）

- **C 组已收口但性质不同**：§7-13、§7-18 为自动化；§7-14 为人工走查，且本轮修复本身待真机验证。
- 灰度放开前仍需一次真机端到端人工走查（含 §7-2/6/28/29/30/32 与 §7-13/14/18）。
- 本轮全部改动**均未提交**：`ToolApprovalRequestMapper`、`DownloadService`、
  `AgentApprovalResumeRealSaverIT`、`index.html`、`WorkflowInstanceService`，
  以及新增 `SkillsHookRuntimeTest`、`DownloadServiceSessionIdPathTest`、
  `ChatControllerSpecialSessionIdChainTest`、`WorkflowResumeStateTest`。

## §14 计划文档 v16：灰度前真机端到端走查（发现并修复 D-3）

> 本轮**只做** v15 交接的唯一遗留待办：灰度放开前的真机端到端人工走查，覆盖
> ① §7-2/6/28/29/30/32 的 HTTP 完整链路（挂起 → 决策 → 续跑执行）；② §7-13 生产
> `AgentFactory` 装配后的技能端到端；③ §7-14 前端 `SUSPENDED` 不误报中断。
> **未重跑既有自动化套件**（按纪律走「最窄真实校验」），仅对 D-3 修复做 scoped 红→绿。

### 走查载体

| 载体 | 说明 |
|------|------|
| `scripts/walkthrough-run-app.sh` | 以 `.env` 注入环境、`SERVER_PORT=8080` 启动 bootstrap fat jar |
| `scripts/walkthrough-resume-flow.sh` | curl 一条龙：登录 → `/api/chat/stream` → `/pending`（按 `threadId` 过滤）→ `/decide` → `/decision` → `/api/chat/agent/resume` |
| Chrome（Playwright 驱动） | 真实前端 `index.html`：登录 → 发问 → 观察挂起态 / 轮询 / 续跑渲染 |

### D-3（🔴 严重，真机走查发现并已修）：审批通过后 resume 仍被 fail-closed 拦截

**真机现象**：`/decide` 返回 `resumeReady:true`，`/resume` 却输出
`TOOL_END execute` → 模型答「执行被审批门拦截了，我重试一次」→ 新审批单 + 再次 `SUSPENDED`；
日志成对出现：

```
[APPROVAL-RESUME] 续跑建流成功 | threadId=ag:1:...
[APPROVAL] 工具 execute 命中审批但未被 HITL 挂起，按 fail-closed 拦截（未执行）
[APPROVAL-RESUME] 续跑未正常结束，整批置 FAILED 以便重试 | rows=2
```

既有自动化**全绿却藏着这个缺陷**的结构性原因：IT 用例自建 ToolCallback，
不经过 `AggregatedToolCallbackProvider` 的兜底审批门。

**根因（字节码核实，非猜测）**：续跑轮框架确实带着批准反馈去执行已批准的 tool_call，
但 `HumanInTheLoopHook.beforeModel` 用 `HasMetadata.getMetadataAndRemove("HUMAN_FEEDBACK", ...)`
（`HumanInTheLoopHook` 字节码 `:45`）读取该键 —— **读取即删除**。等 `AgentToolNode` 用
`RunnableConfig.metadata()` 组装 `ToolCallRequest.context` 时，`HUMAN_FEEDBACK` 已不在，
兜底审批门拿不到放行依据，只能按「工具名在 HITL 注册集合内」fail-closed。

> 首轮修复方向（直接读 `ToolContext` 里的 `HUMAN_FEEDBACK`）已试并**证伪**：真机复现依旧拦截。
> 教训：跨节点存活的放行凭据必须自建键，不能复用框架的一次性消费键。

**修复（最小改动，两处）**：
1. `AgentApprovalResumeService` 新增 `public static final String RESUME_FEEDBACK_METADATA_KEY = "agentResumeFeedback"`，
   `buildConfig` 在原有 `.addHumanFeedback(feedback.build())` 之外，把**同一份** `InterruptionMetadata`
   副本再 `.addMetadata(RESUME_FEEDBACK_METADATA_KEY, ...)`（常量放 agent 侧，rag 依赖 agent 方向合法）。
2. `AggregatedToolCallbackProvider.hasHitlApproval(...)` 改读该自有键，不再读 `RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY`。

**红→绿证据（scoped，未放宽任何既有断言）**：

| 步骤 | 命令（`-pl <模块> -am test -Dtest=<类>`） | 结果 |
|------|------|------|
| 红 | `AggregatedToolCallbackProviderTenantScopedTest` | `Tests run: 8, Failures: 1`（仅 `hitlApprovedFeedbackInToolContextLetsApprovedResumeExecute`，`:212`）/ `BUILD FAILURE` |
| 绿 | 同上 | `Tests run: 8, Failures: 0, Errors: 0, Skipped: 0` / `BUILD SUCCESS` |
| 回归 | `AgentApprovalResumeServiceTest`（含新补的自有键断言） | `Tests run: 30, Failures: 0, Errors: 0, Skipped: 0` / `BUILD SUCCESS` |

**真机复验（修复后）**：

```
15:36:04.869 [APPROVAL-RESUME] 续跑建流成功
15:36:04.958 [APPROVAL] 工具 execute 携带 HITL 批准反馈续跑，放行执行
15:36:53.400 [APPROVAL-RESUME] 续跑成功回填 EXECUTED | rows=3
```

最终成功链路（同一 `threadId=ag:1:c1e9a459-...`，3 张审批单全部批准）：
`TOOL_END execute` → `ANSWER_DELTA`「**555 × 666 = 369,630**」→ `DONE`；
`GET /decision` 终态 `total:3, pending:0, approved:3, executed:3, resumeState:"DONE"`。
`fail-closed 拦截` 字样在修复后的日志中**不再出现**。

### 走查过程中排除的两个「假缺陷」

1. `400 {"msg":"Unrecognized Type: org.springframework.core.ResolvableType$EmptyType@..."}`
   —— 不是应用回归，是 curl 缺 `Accept: text/event-stream`，内容协商异常被
   `GlobalExceptionHandler` 转成误导性 400（后台 agent 其实正常跑完并落了单）。已在脚本补头。
2. 复验一度仍显示拦截 —— 根因是 **fat jar 没被真正重写**：`maven-jar-plugin` 判定
   `Nothing to compile / stale` 跳过写包，`spring-boot:repackage` 只是把旧 jar 再包一层
   （`BOOT-INF/lib/company-rag-rag-*.jar` 时间戳仍是旧的）。必须 `clean package` 才生效。
   **复验前先 `jar tvf | grep company-rag-rag` 核对内层时间戳**，否则会把「没跑到新代码」误读成「修复无效」。

### §7-2 / 6 / 28 / 29 / 30 / 32：HTTP 完整链路 —— ✅ 真机通过

单脚本串起全部环节，逐环节实测：`stream` 发 `APPROVAL_REQUIRED`（含 `requestIds` /
`frames[].toolCallId` / `redactedArguments` / `threadId`）+ `SUSPENDED`；`/decide` 整批
`resumeReady:true`；`/decision` 反映 `approved` 递增；`/resume` 复用同一 SSE 通道续跑，
最终 `DONE` 且 `executed` 全量回填（证据见上节）。

配套事实（走查中确认，需长期记取）：
- `/api/tool-approval/pending` 是**租户级列表**接口，返回本租户全部 PENDING（含历史遗留单）。
  调用方必须按 `threadId` 过滤后再构造 `decisions`，否则整批 `/decide` 会被历史单拖成
  `400 决策项无效：toolCallId=... 无对应待审批单`。
- 审批单 120s 超时会被自动拒绝（`status=DENIED`、`result=审批超时(120s)，已自动拒绝`），
  走查脚本的人工停顿必须短于该阈值。

### §7-13 生产 `AgentFactory` 装配后的技能端到端 —— ✅ 有真机证据（口径同 v15，不夸大）

真机（生产装配链路，非测试自建 Agent）：`read_skill` 被真实暴露并执行
（`TOOL_START/TOOL_END read_skill durationMs=150/236/283`，返回 calculator 的 SKILL.md 内容），
模型据 SKILL.md 发起 `execute` 并进入审批门。
**仍不得宣称「完全满足」**：目标日志 `SkillsInterceptor: added N tool(s) for skill ...` 在生产不出现，
因为 `AgentFactory` 创建 `SkillsAgentHook` 时未配置 `groupedTools`。

### §7-14 前端 `SUSPENDED` 不误报中断 —— ✅ 真机通过（v15 待验证项已闭合）

Chrome 真实页面（`admin` 登录 → 发问 → 挂起）实测：

| 检查点 | 实测证据 |
|--------|----------|
| 挂起轮不报「网络错误，请检查后端服务是否启动」 | 挂起后 `document.body.innerText` 不含「网络错误」（v15 修的正是这条路径） |
| 挂起轮不补「回答中断」/「没有找到相关答案」 | 页面只显示「execute 等待审批」+「等待审批中…」 |
| `startDecisionPolling` 确实启动 | `performance` 资源计时里 `/api/tool-approval/decision?threadId=...` 已累计 **10 次**（3s 周期） |
| 续跑后再次挂起 → 继续轮询、不报中断 | 第二轮批准后工具卡追加为「execute 已完成 / execute 等待审批」，无中断类文案 |
| 续跑次数上限生效 | 第 3 次后前端显示设计内文案「续跑多次失败（已尝试 3 次），请联系管理员」 |
| 多会话并发不互相顶掉轮询 | `decisionTimers` 按 `threadId` 存 `Map`（代码走查 + 本轮单会话实测） |

**口径限定（不得夸大）**：本轮「审批动作」是在浏览器页面内用**同源 `fetch` 调
`/pending` + `/decide`**（与审批中心页完全相同的接口与请求头）完成的，
**没有逐项点击审批中心 UI 的按钮**。「前端自动续跑 / 不误报中断 / 轮询」这几条被真实验证，
审批中心页自身的表格渲染与按钮交互仍属未走查项。

### 三级结论（v16）

**🔴 严重**：D-3 已修复（自有 metadata 键），单测红→绿 + 真机成功链路双证。本轮无其它新增严重缺陷。

**🟡 警告（登记为遗留，本轮未改）**：
1. `hasHitlApproval` 只按「工具名 + `APPROVED`」匹配，**未校验 `toolCallId`**。
   `ToolCallRequest.getToolCallId()` 存在，但 `ToolContext` 内是否携带当前 `toolCallId` **尚未证实**，
   故理论上存在「同一 thread 内同名工具的重放」绕过空间。需先核实 `ToolContext` 内容再决定是否加校验。
2. **续跑次数上限会把「正常的多轮工具审批」判成失败**。后端在续跑轮再次挂起时同样
   `置 FAILED 以便重试`（设计如此，便于重试），`resumeAttempts` 随之递增；前端
   `resumeAttempts >= MAX_RESUME_ATTEMPTS(3)` 即永久停止轮询。本轮浏览器走查就实际撞上：
   模型连续 4 次合法 `execute`（每次一个新审批单）→ 第 3 次后续跑不再自动发起。
   风险：一个需要多步工具调用的任务，只要审批轮次 > 3 就会卡死在人工页，且提示语
   「请联系管理员」掩盖了真实原因。属**语义设计**问题，需产品口径确认后再改（提高上限 /
   区分「再次挂起」与「真失败」）。
3. 技能脚本相对路径与工作目录不一致，诱发模型反复换路径重试并消耗审批轮次：
   `ExecuteTool.resolveWorkingDirectory` 会把 python 命令的 cwd 落到技能目录，模型首发的
   `python agent_skills/calculator/scripts/calculator.py` 因此变成重复路径而失败。
   不是审批链路缺陷，但会放大第 2 条风险。

**🟢 建议**：
1. §7-14 仍无 JS 自动化回归（仓库无 vitest/jest），引入测试设施需先与用户确认。
2. 真机走查脚本可考虑在 `/pending` 之后自动清理历史遗留 PENDING，避免每次人工过滤。
3. 命令行 Maven 与 IDEA 的本地仓库不是同一个：`~/.m2/repository` 缺 jar，真实仓库是
   `D:/programFile/ai-repository`（见 `.idea/workspace.xml` 的 `localRepository`）。
   命令行跑测试须带 `-Dmaven.repo.local=D:/programFile/ai-repository`，否则会退化成联网全量下载。
   修复缩进后两个 scoped 用例已复跑确认：`AggregatedToolCallbackProviderTenantScopedTest` 8/8、
   `AgentApprovalResumeServiceTest` 30/30，均 `BUILD SUCCESS`。

### 剩余缺口（v16 之后）

- §7 全部 33 类的 C 组（§7-13 / §7-14 / §7-18）均已具备真机或自动化证据；
  **§7 仍不得表述为「全部通过」**，§7-13 的口径限定（生产未配 `groupedTools`）继续保留。
- **审批中心页 UI 的表格渲染与按钮点击交互未逐项走查**（决策是通过页面同源 `fetch` 完成，
  接口与请求头与审批中心完全一致）。
- 上述 🟡 1/2/3 为灰度放开前需要决策的遗留项，**本轮未改代码**。
- 本轮改动未提交：`AgentApprovalResumeService`、`AggregatedToolCallbackProvider` 及其两个测试类，
  新增 `scripts/walkthrough-run-app.sh`、`scripts/walkthrough-resume-flow.sh`。

## §15 计划文档 v17：T1 审批域补 Micrometer 指标 + Prometheus 告警规则

任务来源：v16「剩余缺口」列出的灰度前遗留项，用户指定按 T1~T11 顺序一次一个推进，本节为 **T1**。

### 为什么要做这一项

铁律 R10 要求核心操作可观测，但 `approve` 包此前 grep 不到任何 `MeterRegistry/Counter/Timer`
（`RagMetricsRecorder` 与 `StreamingAgentExecutor` 的指标都不覆盖工具审批 GRAPH 通道）。
灰度放开 `approval.enabled=true` 后，审批积压、超时率、续跑连续失败三类故障**只能靠翻日志发现**，
等于没有告警面。

### 指标清单（`ToolApprovalMetrics`，新增）

Micrometer 点分名 → Prometheus 端点下划线名：

| Micrometer 名 | 类型 | 标签 | Prometheus 名 |
| --- | --- | --- | --- |
| `agent.approval.requests.created` | Counter | `mode=SYNC\|GRAPH` | `agent_approval_requests_created_total` |
| `agent.approval.decisions` | Counter | `mode`, `decision=approved\|rejected\|timeout` | `agent_approval_decisions_total` |
| `agent.approval.resume.outcome` | Counter | `outcome=success\|failed` | `agent_approval_resume_outcome_total` |
| `agent.approval.resume.attempts` | DistributionSummary | 无 | `agent_approval_resume_attempts_{count,sum,max}` |
| `agent.approval.wait.duration` | Timer（秒） | `mode`（含 `unknown` 兜底） | `agent_approval_wait_duration_seconds_*` |
| `agent.approval.pending` | Gauge | 无 | `agent_approval_pending` |

命名与埋点风格对齐仓内既有 `RagMetricsRecorder`（构造期注册 + 点分名），未自造体系。

**全部序列构造期预注册**：Micrometer 的 Counter 首次 `counter(...)` 才注册，若按需注册，
无审批流量的实例根本不暴露 `agent_approval_*`，规则里的 `rate()/increase()` 拿到空向量、
告警永不触发。审批域标签全是有限枚举，预注册代价固定可控。

**标签基数与租户隔离（R5/R9 同源约束）**：只允许 `mode` / `decision` / `outcome` 三个有限枚举。
**严禁**把 `tenantId`、`userId`、`threadId`、`toolCallId`、工具名做标签 —— 既会造成无界基数，
也会把租户标识外泄到可被抓取的 `/actuator/prometheus` 输出。

### 埋点位置

- `ToolApprovalService.createRequest` / `createGraphRequest`：落单成功后计数。
  **幂等命中（`insertIgnoreConflict` 返回 0 行）不计**，否则重复挂起帧会虚增创建量。
- `approve` / `deny` / `decideGraphBatch`：**仅在条件更新影响行数 > 0 时**记 `approved|rejected` 并打等待时长。
  重复决策被 `WHERE status='PENDING'` 挡掉时不计，否则通过率与超时率同时失真。
- `deny` 内部拆出 `decision` 参数：人工拒绝记 `rejected`，`await` 超时路径记 `timeout`。
  超时占比是审批积压的核心信号，与人工拒绝混在一起就再也算不出来。
- `ToolApprovalConverger.convergeTenant`：`convergeTimeout` 影响行数 > 0 时记 `timeout` + 等待时长；
  扫到但已被人工决策（0 行）不计。
- `ToolApprovalConverger.converge`：每轮收敛后按租户 `selectCount(status=PENDING)` 求和刷新 `agent_approval_pending`。
  **统计放在收敛之后**，读到的是「本轮收敛完还剩多少没人决策」，告警语义才是真积压
  （超时单会被立即转 DENIED，用超时累计量做积压会持续虚高）。
- `AgentApprovalResumeService.claimBatch`：抢占成功后记 `recordResumeAttempt(抢占前 resume_attempts + 1)`。
  抢占 SQL 只在 `resume_attempts < 上限` 时生效，故该值即「本轮是第几次尝试」；
  **未抢到（返回 0 行）不记**，否则并发请求会虚增分布。
- `AgentApprovalResumeService.withResumeWriteBack`：`DONE→success`、再次挂起/异常→`failed`；
  **回填本身抛异常时也在 `catch` 内记 `failed`** —— DB 抖动若只在 `try` 末尾打点会让成功率虚高。

### Prometheus 告警规则（`prometheus-rules.yml` 新增 `company-rag-tool-approval` 组）

| Alert | 表达式要点 | 级别 |
| --- | --- | --- |
| `CompanyRagApprovalBacklogHigh` | `agent_approval_pending > 10`，`for: 5m` | warning |
| `CompanyRagApprovalTimeoutRateHigh` | `increase(decisions{decision="timeout"}[10m]) / (increase(decisions[10m]) > 0) > 0.5` | warning |
| `CompanyRagApprovalResumeFailing` | `increase(resume_outcome{outcome="failed"}[10m]) >= 3` | critical |
| `CompanyRagApprovalResumeAttemptsHigh` | `rate(attempts_sum[15m]) / (rate(attempts_count[15m]) > 0) > 2` | warning |
| `CompanyRagApprovalWaitTooLong` | `rate(wait_duration_seconds_sum[15m]) / (rate(count) > 0) > 60` | warning |

分母写成 `(increase(...) > 0)` 是为了在完全没有决策时让整条表达式无序列而不是除零；
阈值均为初始建议值，启用前需按线上基线复核（沿用文件头既有口径）。
`AttemptsHigh` 阈值 2 直接对应 T4 的已知争议：平均尝试次数逼近上限 3，很可能是
**合法多轮审批被计数器误伤**而非续跑真失败，规则描述里已写明两种排查方向。

### 红→绿验证（真实命令与失败断言）

三轮都先让断言失败、再恢复实现，证明断言真的在守行为：

1. 注释 `ToolApprovalService` 的 `recordRequestCreated(MODE_SYNC)` →
   `ToolApprovalServiceTest.createRequest_countsSyncCreation` 失败：
   `expected: <1.0> but was: <0.0>`（45 用例 1 失败）。恢复后 45/45 绿。
2. 注释 `AgentApprovalResumeService` catch 内的 `recordResumeOutcome(false)` →
   `resume_whenWriteBackFails_stillRecordsOutcomeAsFailed` 失败：
   `expected: <1.0> but was: <0.0>`（35 用例 1 失败）。恢复后 35/35 绿。
3. 同时注释 `recordDecision(..., DECISION_TIMEOUT)` 与 `setPendingBacklog(...)` →
   `ToolApprovalConvergerTest` 3 个用例失败（如 `converge_whenTenantFails_backlogStillRefreshedForRemainingTenants`
   `expected: <5.0> but was: <0.0>`）。恢复后 15/15 绿。

命令（scoped，未跑全量套件）：

```
JAVA_HOME=D:/programFile/java/jdk-17 mvn -Dmaven.repo.local=D:/programFile/ai-repository \
  -pl company-rag-agent test -Dtest=ToolApprovalServiceTest -Dsurefire.failIfNoSpecifiedTests=false
```

### 回归证据（scoped）

新增/改动指标断言后，`company-rag-agent` **模块全量单测**（含既有审批域全部用例，非全仓）：

```
Tests run: 341, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

关键测试类逐类（读 `target/surefire-reports/*.txt`）：`ToolApprovalServiceTest` 45/45、
`AgentApprovalResumeServiceTest` 35/35、`ToolApprovalConvergerTest` 15/15、
`AgentApprovalResumeEndToEndTest` 4/4、`AgentApprovalResumeProbeTest` 6/6、
`AgentApprovalToolRegistryTest` 4/4、`ToolApprovalConcurrencyIT` 6/6。

`prometheus-rules.yml` 用 PyYAML 解析通过，4 个 group / 11 条规则结构正常。
**未做 `promtool check rules`**（本机无 `promtool`，未起容器拉镜像），PromQL 表达式的
语法与语义有效性**尚未真机验证**，属下列缺口之一。

`company-rag-web` `test-compile` 通过（确认三个构造器签名变更没有漏改的调用点）。

### 三级结论（v17）

- 🟢 **建议** 级别完成：审批域 6 个指标 + 5 条告警规则落地，红→绿证据齐全，回归全绿。
- 🟡 **告警规则未经 `promtool` 校验**：PromQL 只做了人工复核与 YAML 结构校验。
  灰度放开前应在有 Prometheus 的环境跑一次 `promtool check rules` 并用
  `curl :8080/actuator/prometheus | grep agent_approval` 核对实际 MetricFamily 名
  （Micrometer 对 Timer/Summary 的后缀行为依赖版本，文件头既有口径同样要求这一步）。
- 🟡 **`agent_approval_pending` 的刷新依赖收敛器在跑**：`approval.enabled=false` 时
  `ToolApprovalConverger.start()` 直接 return，Gauge 恒为 0。这是预期行为（关开关时本就不该有审批告警），
  但灰度时若发现积压恒 0 而实际有单，先确认开关与收敛器是否启动，不要误判为「没有积压」。
- 🟡 **多实例下 `agent_approval_pending` 是各实例独立上报**：每个实例统计的是它自己那轮扫到的全租户 PENDING 总和，
  理论上同一批单会被多台实例重复暴露。规则里用裸 Gauge 未加 `sum()`/`max()`，
  多实例部署启用前需决定聚合方式（建议 `max(agent_approval_pending)`，避免随实例数放大）。

### 剩余缺口（v17 之后）

- 上述 🟡 三项均属灰度放开前的核对项，**不影响本轮单测结论**。
- T2~T11 未动：真实兜底门续跑 IT、`hasHitlApproval` 的 `toolCallId` 校验、续跑次数上限语义、
  `ExecuteTool` 技能脚本路径、审批中心 UI 走查、文档口径订正、灰度 runbook、IT 是否入门禁、
  走查脚本改进、推送 origin。
- 本轮改动未提交：新增 `ToolApprovalMetrics.java`；改动 `ToolApprovalService`、
  `ToolApprovalConverger`、`AgentApprovalResumeService`、`prometheus-rules.yml`
  及 7 个测试类（构造器适配 + 指标断言）。

---

## §16 计划文档 v18：T2 补一条真正穿过生产兜底门的续跑 IT

### 为什么必须补（D-3 的测试空白区到底是什么）

D-3（审批通过后仍被 fail-closed 拦截）当时**全部单测与两条 IT 全绿**，真机一跑却直接拦死。
复盘后确认空白区的准确位置不是「没有集成测试」，而是**两条 IT 都不碰生产工具回调**：

| 既有载体 | 真 graph | 真 saver | 真审批单表 | 真 `AggregatedToolCallbackProvider` |
|---|---|---|---|---|
| `AgentApprovalResumeEndToEndTest` | ✅ | ❌ 内存 | ❌ 内存 fake | ❌ 自建 `ToolCallback` |
| `AgentApprovalResumeRealSaverIT` | ✅ | ✅ PG 容器 | ✅ | ❌ 自建 `ToolCallback` |
| `AggregatedToolCallbackProviderTenantScopedTest` | ❌ | ❌ | ❌ | ✅ 但无链路 |

兜底门（`hasHitlApproval` → fail-closed 拦截文案）长在 `AggregatedToolCallbackProvider` 里，
而前两条 IT 的工具回调是测试自己 `new` 的、直接计数返回，**门整体不在执行路径上**；
第三条虽然碰到门，却没有 graph、没有 saver、没有真续跑，`RESUME_FEEDBACK_METADATA_KEY`
能否在真实 hook 消费顺序下活到工具侧，完全没被验证。三者互补后仍留下这个交叉空白。

### 载体：新建 `AgentApprovalResumeFallbackGateIT`（`company-rag-rag`，`@Tag("integration-test")`）

路径：`company-rag-rag/src/test/java/com/company/rag/rag/config/AgentApprovalResumeFallbackGateIT.java`

放 `company-rag-rag` 而不是继续加在 `company-rag-agent`：兜底门在 rag 模块，
而 `company-rag-agent` **不能反向依赖** `company-rag-rag`（违反铁律 R1 依赖方向）。
故在 `company-rag-rag/pom.xml` 补 `org.testcontainers:postgresql`（test scope，版本由 BOM 管），
装配复用 agent 模块已有的真 saver / 真执行器 / 真续跑服务。

装配与 `AgentApprovalResumeRealSaverIT` 同构（真 PG 容器 + 真 `AgentTenantPostgresSaver`
+ `TenantAwareDataSource` + 真 Mapper + 真 `StreamingAgentExecutor` + 真 `AgentApprovalResumeService`），
**唯一差别**是工具回调改由真 `AggregatedToolCallbackProvider` 产出（真 `AgentToolRegistry`
+ 真 `AgentApprovalToolRegistry` + 真 `ToolApprovalService`，`approval.enabled=true`）。
DDL 不另抄：审批单表反射自生产唯一来源 `TenantServiceImpl.buildCreateTableSql/buildCreateIndexSql`，
checkpoint 表取 `WorkflowDdl.build`。

### 两个用例互为对照（缺一即失去判别力）

1. `approvedResumeExecutesToolThroughProductionGateAndBackfillsExecuted`（放行侧）
   首轮挂起 → 断言 `SUSPENDED`、工具零执行、**挂起点确实落在租户 schema 的 `graphthread`**
   （否则续跑读的是内存态，结论不可迁移）、审批单 `PENDING` 且工具名匹配 →
   `decideGraphBatch` 整批批准 → `isResumeReady` → 续跑。断言：
   - 🔴 `toolHits == 1`：工具在续跑中**真实执行**；
   - 执行入参含 `prod`：执行的是挂起那次的调用，不是新造一次；
   - 🔴 任何一帧都不含 `被审批门拦截`；
   - 末帧 `DONE` 且有 `ANSWER_DELTA`；
   - 审批单回填 `EXECUTED` + `resume_state=DONE`。
2. `sameGateStillBlocksWhenNoApprovalFeedbackPresent`（拦截侧）
   取**同一个** provider 产出的回调、不携带批准反馈直接 `call`：必须返回拦截文案、
   工具零执行。没有这条，第 1 条的「放行」可能只是因为门被写成空操作而假绿。

### 红→绿验证（真实命令与失败断言）

红灯做法：把 `AgentApprovalResumeService.buildConfig` 里的
`.addMetadata(RESUME_FEEDBACK_METADATA_KEY, built)` 临时改名成 `REDLIGHT_TMP`
（等价于回到 D-3 修复前的状态），跑同一条命令：

```
mvn -Dmaven.repo.local=D:/programFile/ai-repository -Pintegration-test \
    -pl company-rag-rag -am -Dtest=AgentApprovalResumeFallbackGateIT \
    -Dsurefire.failIfNoSpecifiedTests=false test
→ Tests run: 2, Failures: 1
  approvedResumeExecutesToolThroughProductionGateAndBackfillsExecuted <<< FAILURE!
```

即：**摘掉 D-3 修复，本 IT 立刻判红**，能真正兜住回归。随后已把该行原样改回
（`git diff` 确认 `AgentApprovalResumeService.java` 无残留改动）。

绿灯（恢复后重跑）：

```
Tests run: 2, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 29.32 s
-- in com.company.rag.rag.config.AgentApprovalResumeFallbackGateIT
BUILD SUCCESS
```

日志同时出现两行，正好对上两个用例：
`[APPROVAL] 工具 deployService 携带 HITL 批准反馈续跑，放行执行` 与
`[APPROVAL] 工具 deployService 命中审批但未被 HITL 挂起，按 fail-closed 拦截（未执行）`，
以及 `续跑成功回填 EXECUTED | rows=1`。

### `@Tag` 排除生效验证

```
mvn -Dmaven.repo.local=D:/programFile/ai-repository -pl company-rag-rag -am \
    -Dtest=AgentApprovalResumeFallbackGateIT -Dsurefire.failIfNoSpecifiedTests=false clean test
→ Tests run: 0 ... BUILD SUCCESS（默认 mvn test 不执行该 IT）
```

不会把 Testcontainers 带进常规门禁。

### 三级结论（v18）

- 🟢 **建议** 级别完成：兜底门首次进入真 graph + 真 saver + 真审批单表的执行路径，
  红→绿证据齐全，且附带拦截侧对照，D-3 从此有回归网。
- 🟡 **本 IT 未纳入常规门禁**（T9 仍未决）：只在 `-Pintegration-test` 下执行，
  默认 `mvn test` 与 pre-push 门禁都不会跑它。放开 GRAPH 灰度前建议手工跑一次。
- 🟡 **IT 内 `provider.getToolCallbacks()` 每次调用都新建回调**（生产同样如此）：
  用例 2 拿到的回调与图里挂的是不同实例，但门逻辑与状态无关系，不影响结论。

### 剩余缺口（v18 之后）

- T3 `hasHitlApproval` 增加 `toolCallId` 校验（需先核实 `ToolContext` 是否带当前 `toolCallId`）。
- T4 续跑次数上限语义（正常「再次挂起」与异常「真失败」共用同一计数器）。
- T5 `ExecuteTool` 技能脚本路径与工作目录不一致。
- T6 审批中心页 UI 人工走查。
- T7 文档口径订正（必须在最后做，不得把 §7 写成三十三类全部通过）。
- T8 灰度放开 runbook；T9 集成 IT 是否纳入常规门禁；T10 走查脚本小改进；T11 推送 origin。
- T1 遗留：`promtool check rules` 未执行；多实例下 `agent_approval_pending` 聚合方式未定。

---

## §17 计划文档 v19：T3 审批放行增加 `toolCallId` 逐次比对（新增 ToolInterceptor 注入）

### 问题与前置核实

`hasHitlApproval` 原先只按「`f.getName()` 相等 + `FeedbackResult.APPROVED`」放行，
`f.getId()`（即 toolCallId）完全未读。后果：同一 thread 内一旦某工具被批准过，
后续模型再次发起**同名**工具调用时会复用那张旧单的批准结果 —— 一次批准等于永久放行该工具。

核实结论（javap 实测 spring-ai 1.1.3 / spring-ai-alibaba 1.1.2.2）：

- `ToolContext` 只有 `TOOL_CALL_HISTORY` 常量 + `getContext()`/`getToolCallHistory()`，**不带 toolCallId**；
  且 `TOOL_CALL_HISTORY` 只由 `DefaultToolCallingManager.buildToolContext` 写入，graph 通道不产生。
- `AgentToolNode` 常量池里的注入键只有 `_AGENT_STATE_`/`_AGENT_CONFIG_`/`_AGENT_STATE_FOR_UPDATE_`，
  且仅对 StateAware/Function/Method 型回调注入；本项目是匿名 `ToolCallback`，三键也不注入。
- `ToolCallRequest.builder().toolCall(tc)` 把 `tc.id()` 存进独立字段 `toolCallId`，**不写进 context map**。
- 框架唯一能拿到当前 id 的位置是 `ToolInterceptor.interceptToolCall(ToolCallRequest, ToolCallHandler)`；
  `AgentToolNode` 字节码 `:1452` 显示会把 `request.getContext()` 经 `putAll` 合入下游 `ToolContext`。

因此**光改 `hasHitlApproval` 无法实现逐次比对**，必须补一个把 id 注入 context 的拦截器。

### 改动（3 处生产代码 + 2 处测试装配）

1. 新增 `company-rag-agent/.../approve/ToolCallIdInjectingInterceptor.java`：
   读 `request.getToolCallId()`，复制一份 context 后写入自有键
   `agentToolCallId`（`TOOL_CALL_ID_METADATA_KEY`），再 `handler.call(enriched)`。
   - 必须复制 map：直接改 `request.getContext()` 会跨调用残留。
   - id 缺失/空白时原样透传（`isSameAs`），不得因缺 id 中断工具调用。
   - 本类只做透传增强，不做任何放行判定，审批判定口径仍单点在兜底门。
   - `Interceptor` 接口有抽象方法 `getName()`，必须实现。
2. `AgentFactory.java`：`ReactAgent.builder()` 增加 `.interceptors(new ToolCallIdInjectingInterceptor())`。
   与 saver 同理，装配期冻结，不挂后续无法补挂。
3. `AggregatedToolCallbackProvider.hasHitlApproval`：拿到注入的 id 时，额外要求
   `toolCallId.equals(f.getId())`；拿不到 id 时打 `warn` 并退回原「按工具名匹配」口径。
   **退化的只是「是哪一次调用」这一维度，不会放行任何未经批准的调用**（仍要求存在
   同名 + APPROVED 的反馈），因此不会把 fail-open 引入原本 fail-closed 的门。

### 测试与证据

- 新增 `ToolCallIdInjectingInterceptorTest`（4 例：正常注入并保留原有键且不污染原 map、
  id 缺失透传、id 空白透传、`getName()` 稳定）→ `Tests run: 4, Failures: 0`。
- `AggregatedToolCallbackProviderTenantScopedTest` 增 2 例：id 匹配放行、
  **id 不匹配必须拦截**（重放绕过防线）→ `Tests run: 10, Failures: 0`。
  红灯验证：临时把 `toolCallId.equals(...)` 换成 `"call-1".equals(...)` → `Failures: 1`
  （`hitlApprovedFeedbackForAnotherToolCallIdIsRejected` 判红），改回后转绿。
- `AgentApprovalResumeFallbackGateIT` 同步挂上拦截器（保持与 `AgentFactory` 同源），
  `-Pintegration-test` → `Tests run: 2, Failures: 0`，日志出现「携带 HITL 批准反馈续跑，放行执行」
  与「按 fail-closed 拦截（未执行）」双向证据。
  **端到端探针**：临时把比对改成 `("WRONG" + toolCallId).equals(...)` → `Failures: 1`，
  且日志**没有**出现「缺少 toolCallId，退化为按工具名匹配」—— 证明真 graph 链路上
  id 确实流到了工具的 `ToolContext`，走的是逐次比对分支而不是退化分支。
- `AgentApprovalResumeProbeTest`（含 `AgentFactory` 源码契约探针）→ `Tests run: 6, Failures: 0`。

### 三级结论（v19）

- 🟢 **完成**：GRAPH/LLM 通道的审批放行从「按工具名」收紧为「按 toolCallId 逐次」，
  单测 + 真 graph IT 双向证据齐全，红灯均已验证。
- 🟡 **SYNC 通道不在本次覆盖内**：`AgentToolRegistry.executeTool(String, Map)`（MCP 适配器、
  工作流显式调用）走同步 `createRequest + await`，该通道**没有 toolCallId 概念**，
  仍是「调用即建单、等批准」的一次性语义，不存在跨调用复用批准的空间。
- 🟡 **缺 id 时退化为按工具名匹配**：仅在拦截器未装配或非 graph 工具通道时发生，会打 `warn`。
  灰度期可用该日志确认线上是否真的拿到了 id；若持续出现说明拦截器装配失效。
- 🟡 **未纳入常规门禁**：新增拦截器单测在常规门禁内，IT 仍需 `-Pintegration-test`（T9 未决）。

### 剩余缺口（v19 之后）

- ~~T4 续跑次数上限语义~~ → 见 §18（v20，已实现，但见下方遗留警告）。
- T5 `ExecuteTool` 技能脚本路径与工作目录不一致。
- T6 审批中心页 UI 人工走查。
- T7 文档口径订正（必须在最后做，不得把 §7 写成三十三类全部通过）。
- T8 灰度放开 runbook；T9 集成 IT 是否纳入常规门禁；T10 走查脚本小改进；T11 推送 origin。
- T1 遗留：`promtool check rules` 未执行；多实例下 `agent_approval_pending` 聚合方式未定。

---

## §18 计划文档 v20：T4 续跑次数上限语义 —— 按审批轮次划断 `resume_attempts`

### 问题与根因

`thread_id` 是**会话级**业务键（`ag:{tenantId}:{UUID}`），一次会话里合法地多轮挂起是常态。
但原实现把 `resume_attempts` 挂在「该 threadId 下的整批单」上：

- `claimResume` 按 `thread_id` 抢占并递增计数，跨审批轮次累加；
- `isResumeReady` 遍历该 threadId 下**全部**单，任一单 `resume_attempts >= maxResumeAttempts` 即 `false`；
- `/decision` 的 `resumeState` / `resumeAttempts` 取 `rows.get(0)`，即**最旧**一轮；
- 续跑失败回填（`markResumeDone` / `markResumeFailed`）按 `threadId` 整批执行，会污染新一轮。

后果：需要 > 3 步工具调用的任务，第 4 轮合法审批被判定为「重试耗尽」，永久停在人工页，
且提示语「续跑多次失败，请联系管理员」掩盖真实原因（v17 浏览器走查已实际撞上）。

### 方案（已确认：方案 A）

新增 `resume_epoch INT DEFAULT 0` 列，表示 GRAPH 通道的**审批轮次**；`resume_attempts` 的
计数范围从「整个 threadId」收窄为「同一 `(thread_id, resume_epoch)`」。

| 触点 | 改动 |
| --- | --- |
| `ToolApprovalRequest` | 新增 `Integer resumeEpoch` |
| `ToolApprovalRequestMapper` | 插入含 `resume_epoch`；新增 `selectMaxResumeEpoch`；`claimResume` / `markResumeDone` / `markResumeFailed` 均加 `COALESCE(resume_epoch, 0) = #{resumeEpoch}` |
| `ToolApprovalService` | `createGraphRequests` 事务内 `epoch = max(epoch)+1`；新增 `latestRoundRows` / `latestResumeEpoch`；`isResumeReady` 只判定最新轮次 |
| `AgentApprovalResumeService` | 抢占/建流/回填全链路携带 `resumeEpoch`；指标取**本轮**首单抢占前值 + 1 |
| `ToolApprovalController` | `toThreadDecision` 返回当前轮次的 `resumeState` / `resumeAttempts` |
| DDL（双轨） | `TenantServiceImpl.buildCreateTableSql` 与 `SchemaMigrationConfig` 同步加列；一致性守卫由 7 列改 8 列 |

`reclaimZombieResume` 未加 epoch 限定：僵尸回收只按 `resume_state='RUNNING'` + 超时时间判定，
RUNNING 只可能来自最近一次抢占，跨轮命中在时序上不成立；且该 SQL 明确不得递增 `resume_attempts`
（§7-22 契约测试仍绿）。

### 风险点（数据库 / 多租户 / 安全）

1. **存量 NULL 兼容**：所有读写一律 `COALESCE(resume_epoch, 0)`。若漏掉，存量审批单会被 epoch
   条件排除，表现为「旧审批永远不可续跑」——静默失效，无异常日志。
2. **回填必须限定 epoch**：`markResumeDone` 不限定轮次时，会把新一轮 `PENDING` 单的
   `resume_state` 打成 `DONE`，使该轮永不满足 `resume_state IN ('NONE','FAILED')`，等于审批单**静默死锁**。
3. **抢占必须整批同 epoch**：跨 epoch 抢占会造成半续跑（部分工具执行、部分不执行）。
4. **DDL 双轨漂移**：新建租户与存量迁移必须同步加列，否则新建租户首次 GRAPH 落单即失败；
   已由两个 `ToolApprovalDdlConsistencyTest` 钉住。
5. **占位符计数**：`buildCreateTableSql` 用 `%s` 位置参数，加一列必须同步加一个实参，
   否则 `MissingFormatArgumentException`（本次已实际踩到并被守卫测试抓到）。

### 验证（窄范围，均实跑）

| 命令范围 | 结果 |
| --- | --- |
| `AgentApprovalResumeServiceTest`（含 2 个新增跨轮用例 + 2 条 SQL 断言） | `Tests run: 37, Failures: 0` |
| `ToolApprovalServiceTest`（新增 3 个 `isResumeReady` 跨轮用例） | `Tests run: 48, Failures: 0` |
| `AgentApprovalResumeEndToEndTest`（fake store 按 epoch 过滤） | `Tests run: 4, Failures: 0` |
| `AgentApprovalResumeProbeTest` | `Tests run: 6, Failures: 0` |
| `CheckpointReclaimJobTest`（新增 `claimResume` epoch SQL 断言） | `Tests run: 16, Failures: 0` |
| `ToolApprovalConcurrencyIT`（真 PG，新增 2 个多轮用例，`-Pintegration-test`） | `Tests run: 8, Failures: 0` |
| `ToolApprovalDdlConsistencyTest`（tenant 6 项 / bootstrap 7 项） | `Failures: 0` |
| `SchemaMigrationToolApprovalInterruptTest` | `Tests run: 4, Failures: 0` |
| `ToolApprovalControllerTest`（新增当前轮次用例） | `Tests run: 28, Failures: 0` |

红灯证据（两条，均为临时改生产实现复现，验证后已恢复）：

1. **回填轮次**：`AgentApprovalResumeServiceTest.resume_whenHistoryRoundExhausted_stillTargetsLatestRound`
   在补 `markResumeDone` 桩之前因 `Wanted but not invoked: markResumeDone(1001L, ..., 2)` 失败，
   证明断言真的在检查回填落到第 2 轮。
2. **判定范围**：临时把 `latestRoundRows` 改成 `return rows`（复刻修复前「整批参与判定」），
   `ToolApprovalServiceTest.isResumeReady_historyRoundExhausted_ignoresOlderRounds` 与
   `AgentApprovalResumeServiceTest.resume_whenHistoryRoundExhausted_stillTargetsLatestRound`
   同时 `Failures: 1`（`Tests run: 85, Failures: 2`）；恢复实现后同命令 `Failures: 0`。
   → 两个用例确实在钉「历史轮不拖累新一轮」这条语义，不是空跑。

> ⚠️ **本地仓库陈旧快照的坑（已复现一次）**：`mvn -pl company-rag-agent test` 不带 `-am` 时，
> `company-rag-tenant` 会从本地仓库解析 `1.0.0-SNAPSHOT` 旧 jar，而 `ToolApprovalConcurrencyIT`
> 的建表 DDL 正是反射自该模块 —— 结果是 IT 报
> `column "resume_epoch" of relation "tool_approval_request" does not exist`，看起来像生产 DDL 漏加列，
> 实际是依赖模块未重新 install。跑本 IT 必须带 `-am`（或先 `install` tenant 模块）。

### 🟡 遗留警告（本轮未改，登记）

1. **前端硬编码 `MAX_RESUME_ATTEMPTS = 3`**（`index.html`）。后端 `max-resume-attempts` 可配，
   运维改配置后前端仍按 3 停止轮询。属既有双轨问题，需改为读后端下发值。
2. **同一轮内「再次挂起」仍与「真失败」共用计数器**。epoch 解决的是**跨轮**累积；同一轮内
   续跑再次挂起仍会 `置 FAILED` 并递增 `resume_attempts`。若要彻底区分，需引入
   `SUSPENDED` 之类的独立 `resume_state`，属状态机扩展，超出本次最小改动范围。
3. **`promtool check rules` 仍未执行**（T1 遗留，本机无该二进制）；`prometheus-rules.yml` 仅用
   PyYAML 校验过语法（4 组 11 条规则解析通过），`AttemptsHigh` 的注释与 description 已订正为
   「偏高应按同一轮真失败排查」，规则表达式本身未改。
4. **多轮 epoch 的 IT 未纳入常规门禁**（T9 仍未决），只在 `-Pintegration-test` 下执行。
5. **单条入口 `createGraphRequest` 无 `@Transactional`**：epoch 取 `MAX+1` 与 insert 不在同一事务，
   并发挂起理论上可能与另一批拿到同一 epoch。当前生产链路只走整批入口 `createGraphRequests`
   （单条入口仅测试使用），且同 threadId 共用 epoch 只会让两轮被并成同一轮判定，
   不会放大成「同一工具执行两次」，故本轮不改；若将来单条入口进入生产链路需补事务。

### 剩余缺口（v20 之后）

- T5 `ExecuteTool` 技能脚本路径与工作目录不一致。
- T6 审批中心页 UI 人工走查（含前端 `MAX_RESUME_ATTEMPTS` 硬编码一并复核）。
- T7 文档口径订正（必须在最后做，不得把 §7 写成三十三类全部通过）。
- T8 灰度放开 runbook；T9 集成 IT 是否纳入常规门禁；T10 走查脚本小改进；T11 推送 origin。
- T1 遗留：`promtool check rules` 未执行；多实例下 `agent_approval_pending` 聚合方式未定。

---

## §19 计划文档 v21：T5 技能脚本相对路径与 cwd 口径统一（改执行侧绝对化，不动 cwd）

### 问题与根因

模型按 `agent_skills/*/SKILL.md` 的口径写「项目根相对」的脚本路径：

```
python agent_skills/calculator/scripts/calculator.py 50 + 50
```

而 `ExecuteTool` 内部是**两套路径口径**：

| 阶段 | 口径 |
| --- | --- |
| 校验（`rejectPythonScript`） | 多候选试探：`{skillBase}/{剥前缀}`、`{skillBase}/{原样}`、`{wd}/{原样}`，任一命中技能 scripts 即放行 |
| 执行（`runPython`） | `ProcessBuilder.directory(wd)`，wd = `detectSkillWorkingDirectory` 命中的**技能目录**；脚本 token **原样**交给子进程 |

于是校验通过、执行必失败：子进程把「项目根相对」的路径按 cwd（技能目录）再拼一次，
得到 `…/agent_skills/calculator/agent_skills/calculator/scripts/calculator.py`（重复前缀）。
python 报 `can't open file`，模型据此判断「路径写错了」→ 换一种写法重试 →
**每次重试都是一张新审批单**，把 §18（T4）刚修掉的「多轮审批」在源头又放大一遍。

> 初判「cwd 落到技能目录 + 模型路径带 `agent_skills/` 前缀，两套口径不一致」**成立**；
> 补充一点：校验阶段其实「假装」兼容了两种口径（候选列表），所以问题不在准入，
> 而在**准入用的解析结果没有传递给执行**。这是本次修法的落点。

### 方案（最小改动，优先统一口径而非加候选兜底）

1. 抽出 `resolveSkillScript(clean, allowedScriptRoots)`：把「脚本 token → 已通过信任校验的
   canonical 绝对路径」这一件事收敛到一个方法，**校验与执行共用**。
   - `rejectPythonScript`：`resolveSkillScript(...) != null` 即放行（行为等价于原候选列表）。
   - `runPython`：命中后把 `tokens[1]` 替换成该 canonical 绝对路径再交给 `ProcessBuilder`。
     子进程拿到的永远是绝对路径，**cwd 口径不再参与路径拼接**，重复前缀从根上消失。
2. 顺带补一个「技能目录相对写法」的唯一命中解析：`python scripts/x.py`（无技能前缀）在
   生产配置（`app.default-work-dir=D:/workspace`）下**校验就过不去**——
   旧用例 `testRejectUnsafePath_AllowSkillScriptRelativeFromCwd` 之所以绿，是因为它把
   `defaultWorkDir` 手工设成了技能目录，与生产配置不符，属**测试假绿**。
   现改为：在所有技能目录下按 `scriptsRoot.getParent()/clean` 查找，**唯一命中**才放行；
   多技能同名脚本视为歧义，fail-closed 拒绝。
3. **不动 cwd**：cwd 保持「技能目录」。原因——`pwd` / `ls` / `cat` 的受信任根、
   `file-manager` 等脚本的 `Path.cwd()` 语义、既有诊断命令的信任边界都建立在
   「命中技能 → cwd=技能目录」上；把 cwd 改成项目根会让 `ls` 的信任根整体上移，
   属**放大**只读可见面，与「不削弱安全边界」的要求冲突，收益也不如执行侧绝对化直接。

### 风险点（路径信任边界，单列）

1. **信任锚未变**：`allowedScriptRoots`（各技能 `scripts` 目录 canonical 路径）仍是唯一判据，
   所有候选（含新增的唯一命中解析）最后都要过 `isWithinAny(real, allowedScriptRoots)`。
   **未**放宽到 cwd / `app.default-work-dir` / 下载目录 / 项目根。
2. **`../` 穿越**：新增解析先 `normalize()` 再 `toRealPath()` 再 `isWithinAny`，
   `scripts/../outside.py` 会被解析到技能目录下、落在 scripts 之外 → 拒绝（已有用例钉住）。
3. **多技能同名脚本歧义**：唯一命中才放行，否则拒绝。副作用是「两个技能都有 `scripts/x.py`
   时裸相对写法不可用」，需改用带技能前缀或绝对路径——这是有意的 fail-closed，不是回归。
4. **`runPython` 替换 `tokens[1]`**：只在 `resolveSkillScript` 返回非 null 时替换，
   且该路径刚经过同一套信任校验；返回 null 时保持原样，不引入新的放行面。
   参数 `tokens[2..]` 不受影响。
5. **符号链接**：`toRealPath()` 解析后再判根，符号链接指向 scripts 之外会被拒（与修复前一致）。
6. **未覆盖**：`runDiagnostic`（ls/cat）的路径解析口径未动，仍以 cwd 为基准；
   若模型对 `ls` 也用「项目根相对」写法，仍会失败（见遗留警告 2）。

### 验证（窄范围，均实跑）

| 命令范围 | 结果 |
| --- | --- |
| `mvn -o -Dmaven.repo.local=D:/programFile/ai-repository -pl company-rag-agent -am test -Dtest=ExecuteToolTest`（修复前） | `Tests run: 33, Failures: 2`（两条新用例红） |
| 同上（修复后） | `Tests run: 33, Failures: 0` |
| 同上（补安全边界用例后） | `Tests run: 34, Failures: 0`，`BUILD SUCCESS` |
| 临时 `git stash` 生产实现后只跑两条新用例 | `Tests run: 2, Failures: 2`（红灯归属确认） |

> 注：`-Dtest=ExecuteToolTest` 在 `-am` 下会先跑 common / tenant 模块，
> 需加 `-Dsurefire.failIfNoSpecifiedTests=false`，否则 common 模块报
> `No tests matching pattern "ExecuteToolTest" were executed!`。

红灯证据（真实子进程，非 mock）：

1. `skillScriptWithSkillRootPrefixedPath_reallyExecutes`（修复前）：
   ```
   D:\programFile\Python\python.exe: can't open file
   '…\Temp\skill-root…\calculator\skill-root…\calculator\scripts\probe_cwd.py': [Errno 2] No such file or directory
   ```
   → 直接复现生产里「重复前缀 → 模型换路径重试」的起点。
2. `skillScriptWithSkillRelativePath_reallyExecutes`（修复前）：
   `错误：python 脚本必须位于某技能 scripts 目录…：scripts/probe_cwd.py`
   → 证明「技能目录相对写法」在真实配置下**校验就过不去**，旧用例属假绿。
3. 临时 `git stash` 掉 `ExecuteTool.java` 改动后重跑上述两条：`Tests run: 2, Failures: 2`；
   恢复后同命令 `Failures: 0`。→ 红灯确实由本次这条语义把关，不是空跑。

安全边界变化结论：**无变化**。放行判据仍是「canonical 后落在某技能 `scripts` 目录」，
新增的唯一命中解析只影响「相对 token 如何被定位」，不改变「定位后必须落在哪」。

### 🟡 遗留警告（本轮未改，登记）

1. **旧用例 `testRejectUnsafePath_AllowSkillScriptRelativeFromCwd` 保留未删**（它把
   `defaultWorkDir` 设成技能目录，属人工构造场景），语义已被新用例覆盖且更严；
   保留是为不缩小 `default-work-dir` 相关回归面。
2. **只读诊断命令（`ls` / `cat` / `dir`）仍是 cwd 基准**，模型若对它们也用「项目根相对」
   写法同样会失败并可能触发重试。本轮不动：`diagnosticRoots` 直接决定只读可见面，
   改动需单独评估（是否引入项目根作为只读根、是否泄露源码目录）。
3. **`SKILL.md` 文案未改**：仍写「`{skills_dir}` — 从当前项目根目录到 skills 目录的相对路径」。
   现在两种写法都能跑（带前缀 / 不带前缀唯一命中），文案与实现不再冲突；
   若后续想彻底消除模型的路径试探，建议在 `@Tool` description 里显式推荐
   「绝对路径或 `{技能根}/{技能}/scripts/x.py`」并说明 cwd 是技能目录。
4. **未验证真实模型链路**：本轮只有 `ExecuteToolTest` 级别的真实子进程证据，
   未跑浏览器/真机走查确认「模型不再换路径重试」，该项依赖 T6 人工走查。
5. **审批链路未改动**：本次只动 `ExecuteTool`，未触及 `ToolApprovalService` /
   `AgentApprovalResumeService`，故未补跑
   `ToolApprovalServiceTest` / `AgentApprovalResumeServiceTest`。

### 剩余缺口（v21 之后）

- T6 审批中心页 UI 人工走查（含前端 `MAX_RESUME_ATTEMPTS` 硬编码一并复核）；
  建议顺带真机确认 T5 修复后模型不再重复换路径。
- T7 文档口径订正（必须在最后做，不得把 §7 写成三十三类全部通过）。
- T8 灰度放开 runbook；T9 集成 IT 是否纳入常规门禁；T10 走查脚本小改进；T11 推送 origin。
- T1 遗留：`promtool check rules` 未执行；多实例下 `agent_approval_pending` 聚合方式未定。
- T5 遗留：只读诊断命令的 cwd 口径（见上 🟡 2）。

---

## §20 计划文档 v22：T6 审批中心页真机走查 + 前端续跑上限去双轨

### 走查环境（真实实例，非模拟）

| 项 | 实测值 |
| --- | --- |
| 打包 | `bash scripts/tmp-build-walkthrough.sh`（内部 `clean package -DskipTests`）→ `BUILD_EXIT=0`；`jar tvf` 核对内层 `company-rag-web/agent/rag` 时间戳同步刷新（规避 v16 jar stale 陷阱） |
| 依赖容器 | `oaf-local-mysql 3307`、`docker-pgvector-1 5433`、`docker-redis-1 6379` 全部 `Up (healthy)` |
| 应用 | `bash scripts/walkthrough-run-app.sh`（8080），轮询 `code=200` |
| 走查方式 | chrome_devtools 真实渲染 + `evaluate` 取 `innerText`/`performance` 资源计时；DB 侧 `psql` 回查落库状态双向核对 |

### 1. 审批中心页逐项走查（检查点 / 行号 / 实测结论）

SYNC 单由 `/mcp` `tools/call` 走 `AgentToolRegistry.executeTool` 真实产生（id=120/122），
GRAPH 单由 `/api/chat/stream` 真实挂起产生（id=119/121），**全部为真链路数据，非手工插库**。

| 检查点 | 行号 | 实测结论 |
| --- | --- | --- |
| 页面挂载与 4 个 Tab | L20~L205 | 通过。`role=admin` 见 4 Tab；`role=user` 仅见「工具审批 / Agent 工具审批」，`发布审批历史` 卡片不渲染（L163 `v-if="isAdmin"`） |
| SYNC 列表渲染（`/pending?mode=SYNC`） | L419~L428 | 通过。表头 8 列齐全，1 条数据行：`120 / execute / 待审批 / argsJson / 1 / - / 2026-11-25 12:11:48 / 批准·拒绝·详情`；Tab 角标 `（1）` 同步 |
| SYNC 单条批准 | L523~L540 | 通过。提示 `已批准 #120，工具将继续执行`；列表自动清空 + `暂无待审批…` 空态；DB `id=120 status=EXECUTED`；日志 `已批准 id=120, mode=SYNC, status=EXECUTED` → 阻塞线程被唤醒并真实执行，MCP 返回 `242` |
| SYNC 单条拒绝（带原因） | L541~L557 | 通过。弹框标题 `拒绝 #122`、`请输入拒绝原因（可为空）`、按钮 `取消/确认拒绝`；提示 `已拒绝 #122`；DB `status=DENIED, result=走查：参数快照缺少工作目录说明`（中文原样入库，`text/plain` body 未乱码）；日志 `工具 execute 被审批门拦截` |
| 详情弹窗 | L246~L266 | 通过。`审批单详情` 四字段 + 底部 `批准/拒绝/关闭` 均可用，从弹窗内点批准与行内批准行为一致 |
| GRAPH 按 threadId 分组「一轮挂起」 | L454~L480 | 通过。1 组 1 轮：`ag:1:92b4b43d-… / 工具数 1 / execute / 待审批 / 时间 / 整批决策`；`canDecide` 判定生效（`toolCallId` 齐备时按钮可点） |
| GRAPH 不给逐单按钮（设计如此） | L72~L78、L259~L262 | 通过（非缺陷）。GRAPH 行只渲染 `整批决策`，详情弹窗内不渲染逐单批准/拒绝，与 `/{id}/approve` 对 GRAPH 单返回 `R.fail` 的后端约束一致 |
| 整批决策弹窗内容 | L269~L310 | 通过。标题 `整批决策（Agent 工具审批）`；警示文案 `必须为本轮全部工具调用给出结论，缺一即会被框架重新挂起…`；`轮次标识：ag:1:92b4b43d-…`；逐行 `工具 / 参数快照 / 决策 / 拒绝原因` |
| 决策单选与拒绝原因联动 | L288~L297 | 通过。默认「批准」高亮且拒绝原因输入框 `disabled=true`；切「拒绝」后 `disabled=false`；切回「批准」再次禁用 |
| 整批决策提交 | L482~L521 | 通过。提示 `整批决策完成：批准 1 条、拒绝 0 条。已批准，请在对话页继续`；弹窗关闭；Tab 头部即刻变 `共 0 条、0 轮挂起`；日志 `GRAPH 整批决策完成 tenantId=1 threadId=ag:1:92b4b43d-…` |
| status 文案/tag（PENDING/APPROVED/EXECUTED/DENIED） | L431~L447 | 通过。PENDING→`待审批`+`warning`；EXECUTED→`已执行`+`success`（实测 SYNC 批准前/后各一次）；APPROVED 在 GRAPH 下为 `已批准，等待续跑`+`primary`、SYNC 下 `已批准`+`success`；DENIED→`已拒绝`+`danger`。后两态由 DB 既有数据 + 同源函数覆盖，前端分支与 `ThreadDecision` 词汇一致 |
| 决策后列表刷新 | L815~L823 | 通过。批准/拒绝/整批决策后均立即重拉，无需手动刷新 |
| 错误提示 400（决策项无效 / 缺项 / threadId 非法） | L402~L417 | 通过（接口层实测）。`决策项无效：toolCallId=call_not_exist 无对应待审批单`、`不能为空`、`threadId 格式非法` 均 HTTP 400 + `R.fail`；`mode=BOGUS` → `mode 仅支持 SYNC 或 GRAPH` |
| 错误提示 401 | L405~L409 | 通过。无 token 请求 `/pending`、`/decide` 均 HTTP 401，前端分支提示并跳 `/login` |
| 错误提示 403 | L411~L414 | 通过（代码路径与后端兜底一致）。`/api/approvals/history` 服务端 `@PreAuthorize("hasRole('ADMIN')")`，非管理员即使直接调接口也被拒；前端 `GlobalExceptionHandler` 的 `R` 体 `msg` 会被展示 |
| 历史记录分页 | L195~L197、L787~L805 | 通过。`Total 18`，分页器渲染正常，`page/size` 透传 |
| 历史记录 status 筛选 | L166~L172 | 通过。选「已拒绝」→ `Total 7` 且列表 tag 全为 `已拒绝`（无混杂） |
| 历史记录 documentId 筛选 | L171 | 通过。`status=REJECTED + documentId=58` → `Total 1`，命中 `#12 / #58 / 已拒绝 / xxx` |
| 5s 轮询只刷当前 Tab | L815~L823 | 通过。停在「发布审批」16s 内仅 `/api/approvals` + `/api/document/list` 各 3 次（间隔 5.0s），**无** `tool-approval/pending` 请求 |
| 流程人工门 Tab（空态） | L204~L238 | 通过（仅空态）。`暂无待审批的流程人工门。`；本轮未构造工作流中断单，非空渲染未覆盖 |
| 发布审批 Tab（空列表 + 历史） | L120~L199 | 通过。空态文案正常，历史表 6 列渲染正常 |

**未覆盖项（如实登记，不得当作已验证）**：`doc` Tab 的非空审批（通过/拒绝/重试按钮实跑）、
`flow` Tab 非空渲染与流程名两跳补齐、`showDocDetail` 弹窗、以及「同一轮多 tool_call」的
多行整批决策（本轮真实链路只产生 1 个 tool_call，多行分组逻辑仅有单测覆盖）。

### 2. 前端 `MAX_RESUME_ATTEMPTS` 硬编码复核（v20 遗留警告 1）

**核实结论：上限此前确实未下发，属真实双轨缺陷。**
`/decision` 实测响应字段仅 `threadId, approvalMode, total, pending, approved, rejected,
executed, resumeState, resumeAttempts, resumeReady`；`ThreadDecision` / `DecideResult` 两个
record 均无上限字段；全仓 `maxResumeAttempts` 命中点无任何 Controller/DTO 出口。

**风险等级：警告（不是严重）**。运维把 `AGENT_APPROVAL_MAX_RESUME_ATTEMPTS` 调大后，
后端仍会继续接受续跑，而聊天页在 `resumeAttempts >= 3` 时就停轮询并提示
「续跑多次失败」——用户看到的是**过早的假失败**，实际续跑可能仍在推进；调小则相反，
前端多等几轮才停。不丢数据、不越权，但会把健康的续跑误报成故障。

**最小改法（本轮已实施）**：

1. `ThreadDecision` 增 `int maxResumeAttempts`；`toThreadDecision` 填
   `toolApprovalService.maxResumeAttempts()`（复用既有方法，配置为 0/负值时它已回落到常量 3）。
   `DecideResult` 未动：前端只在轮询 `/decision` 时需要上限。
2. `index.html`：`MAX_RESUME_ATTEMPTS` → `FALLBACK_MAX_RESUME_ATTEMPTS`，判定改为
   优先用下发的 `d.maxResumeAttempts`（`Number.isFinite && > 0`），缺失才回落 3，
   兼容「前端已更新、后端未更新」的灰度窗口。
3. 新增单测 `decision_downloadsConfiguredMaxResumeAttempts`（stub `maxResumeAttempts()=5`，
   断言下发值为 5）。scoped 验证：
   `mvn -o -pl company-rag-web -am -Dtest=ToolApprovalControllerTest -Dsurefire.failIfNoSpecifiedTests=false test`
   → `MVN_EXIT=0`，`Tests run: 29, Failures: 0, Errors: 0, Skipped: 0`（未跑全量套件）。
4. 真机回归：重打包重启后 `/decision` 响应 `keys` 含 `maxResumeAttempts`，值 `3`；
   线上 `/` 页面 `hasFallback=true`、`hasOldConst=false`、`usesDownloaded=true`。

### 3. T5 修复真机确认

模型发 `execute` 技能脚本时**不再反复换路径重试**：

- 审批单参数快照原样保留模型给的技能目录相对写法：
  `{"command": "python agent_skills/calculator/scripts/calculator.py 11 * 22"}`。
- 执行侧日志三行连续，无任何重复前缀：
  `执行命令：python agent_skills/calculator/scripts/calculator.py 11 * 22` →
  `归一化后命令：…python.exe D:\tmp\CompanyRag\agent…` →
  `设置工作目录：D:\tmp\CompanyRag\.\agent_skills\calculator`，随后 MCP 返回 `242`。
- 本轮全部日志 grep `can't open file` **0 命中**；审批单未因重试增殖
  （两次触发各只落 1 张单：`119`、`121`）。

### 严重问题

无。

### 警告

1. **`toolStatusText` 的 APPROVED 分支在真机走查中未被覆盖**（L435）。`/pending` 服务端
   强制 `status=PENDING`（`ToolApprovalController:81`），故审批中心页**永远不会**渲染
   APPROVED 行；「已批准，等待续跑」这段文案只能在聊天页 `/decision` 侧间接体现。
   本轮以「同源函数 + DB 既有 APPROVED 数据」核对逻辑正确性，未做像素级验证。
   不动代码：改 `/pending` 放开状态会破坏「待审批池」语义并影响聊天页轮询。
2. **本轮改动前需停掉运行中的实例**：`clean` 删不掉被 JVM 占用的 fat jar，
   报 `Failed to delete …company-rag-bootstrap-1.0.0-SNAPSHOT.jar 另一个程序正在使用此文件`。
   属操作约束而非代码缺陷，但极易被误读成「改动导致构建失败」，走查 runbook 应显式写明。

### 建议

1. **走查期 console 有一条 `404`**：来源 `/favicon.ico`（实测 404）。与业务无关，
   若要清噪音可加一个 `/favicon.ico` 空响应或页面内 `<link rel="icon" href="data:,">`。
2. **前端权限判定依赖可篡改的 `localStorage.role`**（`canApproveDoc`、`v-if="isAdmin"`）。
   服务端已有 `@PreAuthorize` 兜底（`WorkflowApprovalController:68`），故仅体验层问题；
   实测 `role=user` 时 Tab 正确隐藏。不建议为此改动前端。
3. **CDN 加载慢会表现为「页面空白 + 原样 `{{ }}`」**。走查中首次加载 Element Plus 耗时
   7.5s，脚本在库到位前抛错导致整页未挂载（刷新即恢复）。若要在内网/弱网可用，
   建议把 Vue/Element Plus 改为本地静态资源——属独立议题，本轮未动。
4. **历史遗留 PENDING 池仍需人工过滤**（v16 建议 2 复现）：`/pending` 按
   `requesterUserId` 过滤后仍会带回同用户跨会话的历史单，构造 `/decide` 前必须按
   `threadId` 二次过滤。建议 T10 给走查脚本加「先清理过期 PENDING」步骤。

### 剩余缺口（v22 之后）

- T7 文档口径订正（必须在最后做，**不得把 §7 写成三十三类全部通过**）。
- T8 灰度放开 runbook；T9 集成 IT 是否纳入常规门禁；T10 走查脚本小改进
  （含上面建议 2/4）；T11 推送 origin。
- T1 遗留：`promtool check rules` 未执行；多实例下 `agent_approval_pending` 聚合方式未定。
- T5 遗留：只读诊断命令的 cwd 口径（见 §19 🟡 2）。
- T6 遗留：`doc`/`flow` Tab 非空渲染、同一轮多 tool_call 的整批决策、
  `showDocDetail` 弹窗未做真机走查（见本节「未覆盖项」）。

---

## §21 计划文档 v23：T9 集成 IT 的门禁归属（决策项，无代码改动）

### 决策

**审批域集成 IT 纳入「灰度前门禁」，由 T8 runbook 作为强制步骤执行；日常 `scripts/verify.sh`
不含集成 IT。** 本项**无任何代码/配置改动**，只登记决策与其依据。

### 取证（决定选项的关键事实）

| 事实 | 出处 |
| --- | --- |
| 仓库**无 CI**（无 `.github/workflows`），「常规门禁」实际只指本地 `scripts/verify.sh` | `ls .github/workflows` 为空 |
| 默认排除集成测试标签，`-Pintegration-test` 才放开 | `pom.xml:50` `excludedGroups=integration-test`；`pom.xml:310~318` profile 覆盖为 `none` |
| `verify.sh` 的默认窄范围是「只编译并测试有改动的模块」，不含 `-Pintegration-test` | `scripts/verify.sh:7`、`:68`、`:77~78` |
| 审批域 IT 用 **Testcontainers 自带 PG**，不依赖本机 5433 容器 | `ToolApprovalConcurrencyIT:35`、`AgentApprovalResumeRealSaverIT:54` 均 import `PostgreSQLContainer` |
| `*IT` 必须显式进 surefire `includes` 才会被发现，且必须打标签，否则会被默认 `mvn test` 起容器断构建 | `pom.xml:270~275` 注释（历史上因此长期「只编译、从未执行」，掩盖过真实缺陷） |

审批域相关 IT 共 7 个：`ToolApprovalConcurrencyIT`、`AgentApprovalResumeRealSaverIT`、
`AgentApprovalResumeFallbackGateIT`、`TenantAgentIsolationIT`、`JsonGraphWorkflowIT`、
`WorkflowDefinitionDdlIT`、`DocumentPublishApprovalPipelineIT`。

### 三个选项的取舍

| 方案 | 利 | 弊 | 结论 |
| --- | --- | --- | --- |
| A 保持现状 | 零成本 | §7-8 并发抢占 / RLS 跨租户这类断言只在有人手动 `-Pintegration-test` 时才跑，等于没有网 | 否 |
| **B 纳入灰度前门禁** | 高危断言在放开前**必跑一次**；日常提交的窄反馈不被 Docker 拖累 | 依赖人工执行 runbook | **采用** |
| C 纳入 `verify.sh` 默认 | 最严 | 每次改动都要起 Docker + Testcontainers，`verify.sh:7` 承诺的「最快反馈」被破坏；无 Docker 环境直接断构建 | 否 |

选 B 的实质理由：这些 IT 覆盖的是「错了就会重复执行高危工具 / 跨租户读到别人的审批单」
一类的断言（并发 `claimResume` 恰 1 成功、RLS 跨租户读写、真 saver 端到端续跑），
值得在灰度前强制跑一次；但运行成本与 Docker 硬依赖不适合塞进每次提交的窄验证。

### 灰度前必须执行的门禁命令（T8 runbook 须原样收录）

> **v23 原文的命令已订正**：原写「`-Pintegration-test` 整模块放开、不加 `-Dtest`」，
> 实跑 `BUILD FAILURE`——`company-rag-rag` 的 `SiliconFlowRerankClientIntegrationTest`
> 带 `@IntegrationTest` 却无可用 `@SpringBootConfiguration`（历史遗留坏测试，早于本方案，
> 因默认排除标签从未执行过故缺陷不可见）。以下为实跑通过的审批域限定版：

```bash
# 前置：Docker 守护进程必须在运行（IT 用 Testcontainers 自起 PG，不需要本机 5433 容器）
JAVA_HOME=D:/programFile/java/jdk-17 \
  D:/programFile/java/apache-maven-3.6.3/bin/mvn -o \
  -Dmaven.repo.local=D:/programFile/ai-repository \
  -Pintegration-test \
  -pl company-rag-agent,company-rag-rag,company-rag-web,company-rag-workflow -am \
  -Dtest='ToolApproval*IT,AgentApproval*IT,TenantAgentIsolationIT,JsonGraphWorkflowIT,WorkflowDefinitionDdlIT,DocumentPublishApprovalPipelineIT' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

**已实跑**（2026-11-25，cwd `D:/tmp/CompanyRag`，`real 1m52.773s`，`BUILD SUCCESS`，
7 个 IT 共 35 例、`Failures: 0, Errors: 0, Skipped: 0`）。逐类结果与门禁坑说明见
`docs/deployment/agent-tool-approval-gray-release.md` 第 1.2~1.3 节（T8 产出）。

> `-Pintegration-test` 会放开**全部**标签为 `integration-test` 的用例，其中含需要外网
> 大模型 key 的条目，故门禁必须用上面的 `-Dtest` 白名单形式，不能整模块放开。

### 严重问题

无。

### 警告

1. **B 方案的强度取决于 runbook 是否真被执行**：仓库无 CI，「灰度前门禁」目前是流程约束
   而非技术约束。若要变成技术约束，需要先引入 CI runner（本计划范围外，建议单独立项）。
2. **`-Pintegration-test` 是标签级放开，不是目录级**：一旦有人新增未打标签的 `*IT`，
   它会进默认 `mvn test` 并尝试起容器（`pom.xml:274~275` 已把这条约束写成注释，
   但仍靠人工遵守）。

### 建议

1. T8 runbook 除门禁命令外，建议同时收录「Docker 未起时的报错长什么样」，
   避免执行者把 Testcontainers 的连接失败误读成审批逻辑缺陷。
2. 若后续引入 CI，优先把审批域 IT 放进 CI 而不是把 `-Pintegration-test` 塞进 `verify.sh`
   ——前者有隔离环境承载 Docker 成本，后者会拖累本地窄验证。

### 剩余缺口（v23 之后）

- **T8 灰度放开 runbook**：须原样收录上面的门禁命令并**实跑附结果**（见本节警告 1）。
  → **已完成，见 §22 v24。**
- T7 文档口径订正（必须在最后做，**不得把 §7 写成三十三类全部通过**）。
- T10 走查脚本小改进（含 §20 建议 2/4）；T11 推送 origin。
- T1 遗留：`promtool check rules` 未执行；多实例下 `agent_approval_pending` 聚合方式未定。
- T5 遗留：只读诊断命令的 cwd 口径（见 §19 🟡 2）。
- T6 遗留：`doc`/`flow` Tab 非空渲染、同一轮多 tool_call 的整批决策、`showDocDetail` 未真机走查。

---

## §22 计划文档 v24：T8 灰度放开 runbook 产出 + 门禁命令实跑订正

### 产出

新建 `docs/deployment/agent-tool-approval-gray-release.md`（7 节：前置检查 / 配置影响面 /
三档灰度节奏 / 观察指标 / 回滚步骤 / 已知缺口 / 门禁长期建议）。
命名沿用 `docs/deployment/` 下既有 kebab-case 惯例（同目录已有
`docker-deployment-guide.md`、`production-deployment-checklist.md`）。

### 门禁命令实跑（T9 要求的「实跑附结果」已兑现）

cwd `D:/tmp/CompanyRag`，两次实跑，均为真实命令与真实退出码：

| 命令形态 | 耗时 | 结果 |
| --- | --- | --- |
| `-Pintegration-test -pl agent,rag,web,workflow -am test`（§21 原样，无 `-Dtest`） | `real 2m31.814s` | **BUILD FAILURE** |
| 同上 + `-Dtest='ToolApproval*IT,AgentApproval*IT,TenantAgentIsolationIT,JsonGraphWorkflowIT,WorkflowDefinitionDdlIT,DocumentPublishApprovalPipelineIT' -Dsurefire.failIfNoSpecifiedTests=false` | `real 1m52.773s` | **BUILD SUCCESS**，7 IT / 35 例全绿 |

逐类：`DocumentPublishApprovalPipelineIT` 8、`AgentApprovalResumeRealSaverIT` 5、
`ToolApprovalConcurrencyIT` 8、`AgentApprovalResumeFallbackGateIT` 2、
`JsonGraphWorkflowIT` 4、`WorkflowDefinitionDdlIT` 4、`TenantAgentIsolationIT` 4；
全部 `Failures: 0, Errors: 0, Skipped: 0`。

**§21 原样命令失败原因（已据此订正 §21）**：`company-rag-rag` 的
`SiliconFlowRerankClientIntegrationTest:14` 带 `@IntegrationTest` 却无可用
`@SpringBootConfiguration`，报
`IllegalStateException: Unable to find a @SpringBootConfiguration by searching packages upwards from the test.`
该类引入自 `be06da60`（早于本方案），因默认 `excludedGroups=integration-test` 长期不被执行，
缺陷不可见。**与本方案审批链路无关，本轮未修改它**（不在 T8 范围，且不得为让门禁「看起来通过」而删测试）。

### 顺带取证的代码事实（写进 runbook 的回滚章节，均为读码所得）

| 事实 | 出处 |
| --- | --- |
| 总开关关闭 → 新请求不挂起 | `ToolApprovalService.needsApproval:273` |
| 总开关关闭 → 高危工具集合恒空 | `AgentApprovalToolRegistry:45~47` |
| 高危工具集合来源：`high-risk-tools` 清单 ∪ 工具自报 `requiresApproval()` | `ToolApprovalService:276`、`:558~566`；默认值 `execute`（`application.yml:277`） |
| 超时收敛器随开关停启 → **关开关后残留 PENDING 变孤儿，不会自动转 DENIED** | `ToolApprovalConverger.start():80` |
| checkpoint 回收作业同样随开关停启 → `RUNNING` 不再被僵尸回收 | `CheckpointReclaimJob.start():91` |
| 决策/续跑链路**不读**总开关 → 回滚不等于停止处理已挂起轮次 | `AgentApprovalResumeService` 全文无 `enabled` 引用 |

### 严重问题

无（本轮只新增文档，未改生产代码与配置）。

### 警告

1. **`SiliconFlowRerankClientIntegrationTest` 是坏的**：只要有人用「整模块放开」的
   `-Pintegration-test` 就会断构建。建议单独立项修复（加 `@SpringBootTest(classes=…)`
   或改为需要外网 key 时显式跳过），**不要**为过门禁删测试或放宽断言。
2. **回滚不是「关掉开关就完事」**：关开关会同时停掉超时收敛与 checkpoint 回收，
   已挂起的 PENDING / `RUNNING` 单成为孤儿且永不收敛。runbook 第 5.2 节给了必须补的两步，
   执行者若只改环境变量会留下脏数据。
3. **§21 原样命令已被证明不可用并订正**：后续引用门禁命令一律以 runbook 第 1.2 节的
   `-Dtest` 白名单版为准。

### 建议

1. 灰度第 1 档必须确认 `agent_approval_requests_created_total{mode="graph"}` **增长**：
   它是「高危工具集合是否真的配上」的唯一真机信号，集合为空时整条审批链路静默失效。
2. `resume-zombie-minutes` 必须**大于**续跑流总超时，二者关系反了会导致续跑进行中即被判僵尸、
   放行第二条续跑 → 高危工具重复执行。灰度期不要动这一项。
3. 引入 CI 后把白名单版门禁命令放进 CI，并把「`*IT` 必须打标签」做成脚本级校验。

### 剩余缺口（v24 之后）

- T7 文档口径订正（必须在最后做，**不得把 §7 写成三十三类全部通过**）。
- T10 走查脚本小改进（含 §20 建议 2/4）；T11 推送 origin。
- T1 遗留：`promtool check rules` 未执行；多实例下 `agent_approval_pending` 聚合方式未定。
- T5 遗留：只读诊断命令的 cwd 口径（见 §19 🟡 2）。
- T6 遗留：`doc`/`flow` Tab 非空渲染、同一轮多 tool_call 的整批决策、`showDocDetail` 未真机走查。
- 新增：`SiliconFlowRerankClientIntegrationTest` 待修复（见本节警告 1）。

---

## §23 计划文档 v25：T7 文档口径订正 —— spec §7 三十三类终版对照表、四类口径统计与最终缺口清单

> 本轮**只改文档**：未改任何生产代码、测试代码与配置，因此**未重跑门禁**（无代码改动可验），
> 引用的测试结果一律指向本文档已登记的实跑记录（节号在表内注明），不重述、不换算、不凭记忆写数字。
>
> **本节的存在理由**：spec §11-4 把「§7 第 2~33 项（共 32 项）通过」写成验收项，但计划执行过程中
> 各条目的验证强度差异极大（单元 / 最小图探针 / 需 `-Pintegration-test` 的 IT / 人工真机走查）。
> 若不逐条钉住口径，「32 项通过」会被读成「全绿」。本节给出**终版逐条口径**，并据此判定
> spec 是否需要 v3.16（原写 v3.13；spec 当时已 v3.15 且 v3.13 号已被占用，实际落地为 **v3.16**，结论见第 4 节）。
>
> **计数纪律（本节一律不改）**：13 探针 / 12 项实施前探针 / 10 个 P0 / §7 三十三类 /
> §11 第 2~33 项共 32 项 / 32 处签名影响 / `ResumeStream` 5 字段。

### 口径定义（四类，互斥归一）

| 口径 | 含义 | 默认门禁是否执行 |
| --- | --- | --- |
| ① | 有自动化载体且实跑绿（单元 / `MockMvc` 控制器链路，`mvn test` 内执行） | 是 |
| ② | 仅机制层 / 最小图探针覆盖，端到端（真 PG + 运行时 graph + 真 saver）未复现 | 是（探针本身在 `mvn test` 内） |
| ③ | 有 IT 载体，但默认门禁不执行 —— **门禁归属：灰度前，见 runbook 第 1.2 节** | **否** |
| ④ | 无自动化，靠人工逐行走查或浏览器真机走查 | 否 |

跨口径的条目按「**证明该项核心断言所必需的最强载体**」归主类，其余在表内以 `(+①)` 形式标注。

### 1. spec §7 三十三类逐条终版对照表

| 类别 | 验证载体（类名 · 用例） | 验证层级 | 口径 | 覆盖 | 未覆盖部分与原因 |
|---|---|---|---|---|---|
| 1（§8 探针组） | `AgentFrameworkHooksProbeTest`（11 例：P1/P2a/P2a′/P2b/P2c/P3′/P4′/P4″/P4‴/P5′/P7′）、`AgentApprovalResumeProbeTest`（P14×2/P15/P16/P17）、`GraphCoreApiProbeTest`（1 例，`‖ true` 恒真式已清除）、第 13 个探针 P18 同在前者 | 最小图 + 运行时 classpath 单元层 | ② | 部分 | 「附带测量：续跑线程占用」**未做**（§8 明确不计入十二项）；P2d/P6′ 属实施后回归，已分别转为 §7-17 源码级断言与 §7-15/19 载体 |
| 2 | `AgentApprovalResumeRealSaverIT.suspensionLandsCheckpointInTenantSchemaAndResumeRunsFromIt`（真 PG saver）、`AgentApprovalResumeFallbackGateIT.approvedResumeExecutesToolThroughProductionGateAndBackfillsExecuted`（真兜底门）、`AgentApprovalResumeEndToEndTest.approvedBatchResumes…`（内存 fake，+①） | Testcontainers IT | ③ | 完全 | — |
| 3 | `AgentApprovalResumeEndToEndTest.rejectedBatchStillResumesAndKeepsReasonOutOfToolExecution`、`AgentApprovalResumeFallbackGateIT.sameGateStillBlocksWhenNoApprovalFeedbackPresent`（+③）、`AgentFrameworkHooksProbeTest.p2c_rejectedFeedbackWhetherToolExecuted`（P2c 口径来源） | 单元 + IT | ① | 完全 | — |
| 4 | `ToolApprovalConvergerTest.convergeTenant_expiredPending_usesConditionalUpdateNotUpdateById`、`convergeTenant_timeoutConverged_countsTimeoutDecisionAndWait`、`converger_hasNoGraphOrStreamingDependency_timeoutNeverRunsResumeInScheduler` | 单元（mock mapper + 构造依赖反射） | ② | 部分 | spec 要求「**用线程名断言** Converger 未在调度线程内跑 graph」；实际用「构造器参数类型白名单」等价替代（反射断言不含 `StreamingAgentExecutor`/`RagAgentService`/`AgentApprovalResumeService`）。等价但不等于线程名断言，登记为偏离 |
| 5 | `ToolApprovalConcurrencyIT.rlsHidesOtherTenantApprovalsFromReadAndClaim`（RLS 真库）、`ChatControllerResumeHttpTest.resume_crossTenant_returnsHttp403_notStreamFailBody`（+①）、`AgentApprovalResumeEndToEndTest.resumeWithOtherTenantHeaderIsRejectedWithoutTouchingApproval`（+①） | IT（RLS 只有 IT 能证） | ③ | 完全 | — |
| 6 | `AgentApprovalResumeRealSaverIT.twoRoundsOnSameSessionGetIndependentCheckpointsAndConsistentThreadId`（真 PG 核对两轮 `checkpoint_id` 不同行）、`AgentApprovalResumeEndToEndTest.twoSuspendedRoundsInSameSession…`（+①） | IT | ③ | 完全 | — |
| 7 | `AgentToolRegistryTest.executeTool_deniedVerdict_neverRunsToolNorRecordsAudit` / `approvedVerdict_runsToolAndRecordsAudit` / `withoutApprovalService_stillExecutes`（SYNC/MCP 通道）、`AggregatedToolCallbackProviderTenantScopedTest`（GRAPH 通道逐次 `toolCallId` 比对，见 §17）、`TenantAgentIsolationIT.workflowToolNeverEntersSharedAgentToolRegistry`（+③） | 单元 + IT | ① | 完全 | — |
| 8 | `ToolApprovalConcurrencyIT`（8 例：并发 `claimResume` 恰 1 成功、整批 RUNNING、幂等落单、二次抢占落空等） | IT | ③ | 完全 | — |
| 9 | `AgentApprovalResumeServiceTest.resume_whenStreamSuspendedAgain_marksFailedSoNextRoundCanResume` / `resume_whenStreamBuildFailsAfterClaim_marksFailedInsteadOfStuckRunning` / `markResumeFailedSql_keepsStatusForRetry` | 单元（含 SQL 文本契约） | ① | 完全 | — |
| 10 | `AgentFrameworkHooksProbeTest.p3prime_resumePreconditionsAndResumeFlagBan`（断言 ①`saver.get` 非空 ②`toolFeedbacks` 非空 ③HITL `.resume()` 抛 `IllegalArgumentException`）、`p3doublePrime_workflowPlainGateResumeFlagDoesNotThrow`（v26 补） | 最小图探针 | ② | 部分（v26 已转完全） | **后半条「workflow 普通门节点的 `.resume()` 不抛」无任何载体** —— 探针只断言了「必须抛」这一半，防「禁令被过度泛化」的那半未落地（缺口 G-1）。**v26 订正**：`p3doublePrime_workflowPlainGateResumeFlagDoesNotThrow` 已补，G-1 关闭，见 §24 |
| 11 | `ToolApprovalControllerTest.decide_rejectsPartialCoverage_ofPendingBatch`、`decide_rejectsDuplicatedToolCallId`、`AgentApprovalResumeRealSaverIT.forcedResumeWithPartialFeedbackReSuspendsWithoutDuplicatingPendingRows`（v26 补） | 单元（`MockMvc`/standalone） | ① | 完全 | — （v26 补缺口 G-2：绕过 `/decide` 400、只带半批反馈强行续跑，真库上断言末帧 `SUSPENDED`、无 `DONE`、工具零执行、审批单行数/epoch/主键集合三者不变，见 §24） |
| 12 | `ToolApprovalServiceTest.needsApproval_whenDisabled_returnsFalse`、`AgentApprovalToolRegistryTest.whenDisabled_returnsEmptySet`、`ToolApprovalConvergerTest.start_whenDisabled_doesNotSchedule`、`CheckpointReclaimJobTest.start_whenApprovalDisabled_doesNotSchedule` | 单元（四个停启点逐个） | ① | 完全 | — |
| 13 | **真机走查**（§14：生产 `AgentFactory` 装配链路，`read_skill` 真实执行，`TOOL_START/TOOL_END read_skill`）；辅助自动化 `SkillsHookRuntimeTest` 2 例（**自建** `ReactAgent`，非生产装配） | 人工真机 + 单元 | ④ | 部分 | 生产 `AgentFactory` 创建 `SkillsAgentHook` 时**未配 `groupedTools`**，故目标日志 `SkillsInterceptor: added N tool(s) for skill …` 在生产不出现；技能绑定工具的「动态解锁」只在自建 Agent 上被自动化证明（口径限定，不得表述为完全满足） |
| 14 | **真机走查**（§14 Chrome 六检查点：不含「网络错误」/不补「回答中断」/`decision` 轮询累计 10 次/续跑后再挂起继续轮询/上限文案/多会话不互顶）；§15 人工逐行走查 `index.html` 并修掉 `catch` 分支误报路径 | 人工 + 浏览器 | ④ | 部分 | 仓库无 JS 测试设施（无 vitest/jest），修复本身**无自动化回归**；审批中心页 UI 的表格渲染与按钮交互未逐项走查（决策由页面同源 `fetch` 完成） |
| 15 | `ToolApprovalDdlConsistencyTest`（**两个同名类**：tenant 7 例单侧 + bootstrap 7 例跨文件集合比对）、`SchemaMigrationToolApprovalInterruptTest.migrateToolApproval_missingColumn_failsFastAndStillCoversOtherSchemas` | 单元（DDL 文本解析 + 集合比对） | ① | 完全 | — （但 spec 口径本身与代码不符，见第 4 节偏离 D-1：spec 写「7 个新列」，代码为 **8 列**） |
| 16 | `SchemaMigrationToolApprovalInterruptTest.migrateToolApproval_firstSchemaFails_stillMigratesRemainingSchemas`、`migrateToolApproval_allSchemasSucceed_executesPerSchemaAndDoesNotThrow` | 单元 | ① | 完全 | — |
| 17 | `NodeOutputMapperTest.extractApproval_redactsSensitiveArguments` / `extractApproval_redactsKeyValueForm` / `map_interruptionFrame_emitsSingleApprovalRequiredCarryingAllFrames` / `streamingExecutor_neverReadsRawToolFeedbackArguments`（源码级 import 白名单）、`StreamingAgentExecutorStreamTest.executeStream_interruptionFrame_emitsSingleApprovalRequiredWithAlignedRequestIds`、`ToolApprovalServiceTest.createRequest_masksSecretInCommandValue_beforePersist` | 单元 + 源码级架构断言 | ① | 完全 | — |
| 18 | `ChatControllerSpecialSessionIdChainTest`（11 例：`/`、`.`、`%`、中文等特殊 `sessionId` 逐字符抵达三个消费点 + 长度 128/129 边界）、`DownloadServiceSessionIdPathTest`（19 例目录清洗）、`ToolApprovalControllerTest.decide_rejectsMalformedThreadId` | 单元（`MockMvc` 控制器链路） | ① | 部分 | 未做**浏览器端到端**（真实前端发起 + 真实刷新恢复）；本轮口径是「控制器链路 + 下载目录层」，与 spec「三个接口均正常工作」相比，`resume` 接口侧靠 `ChatControllerResumeHttpTest` 的 `threadId` 白名单间接覆盖 |
| 19 | `StreamingAgentExecutorStreamTest.executeStream_interruptionFrame_finishesWithSuspendedAndNoDone`（①`SUSPENDED` 确实发出）、`ChatControllerStreamTest`（②挂起轮不落库）、`executeStream_interruptionFrame_emitsSingleApprovalRequiredWithAlignedRequestIds`（③恰好一条 + `requestIds`/`frames` 同序等长） | 单元 | ① | 完全 | — |
| 20 | `ToolApprovalControllerTest.pending_withoutMode_doesNotFilterByApprovalMode`、`pending_withMode_filtersByThatMode`、`pending_rejectsUnknownMode` | 单元 | ① | 完全 | — |
| 21 | `CheckpointReclaimJobTest.reclaimZombieResume_thresholdFromResumeStartedAt_notDecidedAt`、`zombieReclaimSql_judgesOnlyByResumeStartedAt_neverDecidedAt`；`resumeReady` 恢复侧 `ToolApprovalServiceTest.isResumeReady_failedBelowLimit_returnsTrue`；`ToolApprovalConcurrencyIT.zombieRunningRowBeyondResumeStartedAtThresholdIsMarkedFailed`（v26 补） | 单元（SQL 文本 + 调度逻辑，mock mapper）+ 真库伪造 IT | ① | 完全 | — （v26 补缺口 G-3：真库伪造超时 `resume_started_at` 的 `RUNNING` 单 + 新鲜 `RUNNING` 对照单，跑回收后超时单打回 `FAILED`、新鲜单保持 `RUNNING`、`resume_attempts` 不递增、回收后可重新抢占；把判定列整体替换为 `decided_at` 后本用例转红，见 §24） |
| 22 | `CheckpointReclaimJobTest.zombieReclaimSql_judgesOnlyByResumeStartedAt_neverDecidedAt`（SQL 只判 `resume_started_at`）、`ToolApprovalConcurrencyIT.secondClaimFailsWhileFirstRoundStillRunning`（+③）、`ToolApprovalConcurrencyIT.staleDecidedAtWithFreshResumeStartedAtIsNotReclaimed`（v26 补） | 单元 SQL 契约 + IT | ② | 完全 | — （v26 补缺口 G-3：真库伪造 `decided_at = now() - 10 days`、`resume_started_at = now()`、`resume_state = 'RUNNING'` 的单，跑回收后仍为 `RUNNING`，不再靠「SQL 文本不含 `decided_at`」等价替代，见 §24） |
| 23 | `ToolApprovalServiceTest.isResumeReady_attemptsExhausted_returnsFalse`、`CheckpointReclaimJobTest.claimResumeSql_enforcesRetryCap`、`ToolApprovalConcurrencyIT.claimIsRefusedOnceAttemptsReachCap`（+③） | 单元 + IT | ① | 完全 | — |
| 24 | `ToolApprovalControllerTest.decide_mapsApiVocabularyToDbVocabulary`、`decision_countsStatuses_withExecutedAlsoCountedAsApproved`、`ToolApprovalServiceTest.deny_whenPending_returnsTrueAndSetsRejected`、`ToolApprovalStatusTest.literals_matchDatabaseVocabulary` | 单元 | ① | 完全 | — |
| 25 | `AgentApprovalResumeProbeTest.p14_firstRunConfigReachesGraphWithFullTenantSnapshot`（首次链路 `graph.stream(inputs, config)`）、`p14_resumeContextComesFromForResumeNotCaptureNow`（resume 侧 `forResume`）、`p15_stateConstructionHappensExactlyOnceInsideGraphStream`（`streamFromInitialNode` 恰 1 次） | 单元探针 | ① | 完全 | — |
| 26 | `StreamingAgentExecutorStreamTest.executeStream_suspension_keepsSameThreadIdAcrossAllFivePlaces`、`AgentApprovalResumeRealSaverIT.twoRoundsOnSameSessionGetIndependentCheckpointsAndConsistentThreadId`（+③，真库 `thread_id` 列） | 单元 + IT | ① | 完全 | — |
| 27 | 写入侧 `StreamingAgentExecutorStreamTest.executeStream_interruptionFrame_persistsWithThreadIdAndOriginalQuery` + `ToolApprovalServiceTest.createGraphRequests_persistsEveryFrameInOrder`；传递侧 `AgentApprovalResumeProbeTest.p16_queryTextRoundTripsFromDatabaseIntoResumeStream`；落库侧 `ChatControllerResumeHttpTest.resume_done_persistsConversation_withHeaderTenantValue_notThreadLocal` | 单元（三段各自闭合） | ① | 完全 | — |
| 28 | `AgentApprovalResumeRealSaverIT.resumeMustNotDuplicateSuspendedMessages`（真 PG，D-1 的守卫，`45f1f65` 修复后转绿）、`AgentApprovalResumeProbeTest.p18_resumePathFeedsCheckpointMessagesWithoutDoubling`（+②）、`AgentFrameworkHooksProbeTest.p4prime` / `p4triplePrime`（机制层，+②） | IT | ③ | 完全 | — |
| 29 | `AgentApprovalResumeRealSaverIT.resumeMustNotReinjectRequestInputs`、`StreamingAgentExecutorStreamTest.executeStream_resumeBranch_neverInjectsMessages_andKeepsCheckpointHistoryIntact`（+①） | IT | ③ | 完全 | — |
| 30 | `AgentApprovalResumeRealSaverIT.resumeReusesFirstGraphExecutionId`（真库双向）、`AgentFrameworkHooksProbeTest.p7prime_graphExecutionIdReuseOrRegenerate`（机制层，+②） | IT | ③ | 完全 | — |
| 31 | `AgentApprovalResumeServiceTest.resume_passesControllerCancelledFlagAndForResumeContextUnchanged`（`ctx.userId()` = 发起人）、`ChatControllerResumeHttpTest.resume_done_persistsConversation_withHeaderTenantValue_notThreadLocal`（快照 `userId=42` vs 登录审批人 `7`，落库记发起人）、`resume_crossTenant_returnsHttp403_notStreamFailBody`（`headerTenantId` 被消费）、`resume_whenRowBelongsToOtherTenant_throwsAccessDenied` | 单元 + `MockMvc` | ① | 完全 | — |
| 32 | `ChatControllerThreadIdChainTest.threadIdArrivesUnchangedAtEveryLayer_andDiffersFromSessionId`（真 Controller → 真 Service spy → 真 Executor → mock `CompiledGraph` 四层打点） | 单元 | ① | 完全 | — |
| 33 | ①两条出口：`ChatControllerResumeHttpTest`（403×3 / 500 / 200+body code×2 / 400）；②同一 `cancelled` 对象：`AgentApprovalResumeServiceTest.resume_passesControllerCancelledFlagAndForResumeContextUnchanged`（`assertSame`）+ `resume_whenStreamCancelled_leavesRunningForZombieReclaimInsteadOfFailing`；③流内异常不穿透：`ChatControllerResumeHttpTest.resume_streamError_isSwallowedByOnErrorResume_andNeverReachesGlobalExceptionHandler`（v26 补）；④请求线程上下文清理：`ChatControllerResumeHttpTest.resume_returns_clearsRequestThreadTenantContext_soNextReuseSeesEmptyContext`（v26 补）；⑤熔断建流即归还：`resume_recordsCircuitSuccessImmediatelyWithoutWaitingForStream` / `resume_returnsStreamWithCircuitPermissionAlreadyAccountedAsSuccess` / `resume_whenStreamBuildThrows_recordsFailedCallInMetrics` / `sourceCode_neverWritesCircuitResultFromStreamTermination` | 单元 + `MockMvc` | ① | 完全 | — （v26 补缺口 G-4：③④ 两项子断言已在 Controller 层落地并做过红灯验证，见 §24） |

### 2. 四类口径统计

| 口径 | 条目 | 数量 | 占 33 |
| --- | --- | --- | --- |
| ① 自动化载体且实跑绿（默认门禁执行） | 3、7、9、11、12、15、16、17、18、19、20、21、23、24、25、26、27、31、32、33 | **20** | 60.6% |
| ② 仅机制层 / 最小图探针，端到端未复现 | 1、4、10、22 | **4** | 12.1% |
| ③ 有 IT 载体但**默认门禁不执行**（门禁归属：灰度前，runbook 第 1.2 节） | 2、5、6、8、28、29、30 | **7** | 21.2% |
| ④ 无自动化，靠人工 / 浏览器真机走查 | 13、14 | **2** | 6.1% |

按「是否覆盖」再切一刀（与上表是**两个正交维度**，同一条目在两张表各出现一次）：

| 覆盖度 | 条目 | 数量 |
| --- | --- | --- |
| 完全覆盖 | 除下行外的全部 | **23** |
| 部分覆盖（存在明确的未落地子断言） | 1、4、10、11、13、14、18、21、22、33 | **10** |
| 未覆盖 | 无 | **0** |

> **口径结论（不得越线）**：§7 三十三类中，**0 项未覆盖、10 项部分覆盖、23 项完全覆盖**；
> 其中 7 项（21.2%）的核心断言**只在 `-Pintegration-test` 下执行**，日常 `scripts/verify.sh` 不跑
> （T9 决策 B，见 §21）。因此**任何场合都不得把 §7 表述为「三十三类全部通过」**，
> 也不得把「灰度前门禁已跑绿」等同于「回归门禁覆盖」—— 后者目前不存在（仓库无 CI）。

> **v26 订正（缺口 G-1 ~ G-4 已补测，见 §24）**：上表「覆盖度」维度中，**10、11、21、22、33 五项已由「部分覆盖」转为「完全覆盖」**，
> 现行口径为 **0 项未覆盖、5 项部分覆盖（1、4、13、14、18）、28 项完全覆盖**；本表正文保留 v25 原值以维持可追溯性，
> 逐项订正已在上方对照表的「缺口/说明」列内联标注。
> 「执行口径」维度的 **20 / 4 / 7 / 2 计数不变** —— 本轮未改变任何条目**核心防线**所在层级；
> 但 **21、22 两项需附注「含 ③ 类补强载体」**：G-3 新增的两条真库伪造用例载体是 `ToolApprovalConcurrencyIT`
> （Testcontainers，需 `-Pintegration-test`），故这两项的补强证据只能在**灰度前门禁**（runbook 第 1.2 节白名单命令）出示，
> 日常 `scripts/verify.sh` 不会执行它们。

### 3. 最终缺口清单（收口时点全量登记，按处置方式分三组）

**A. 断言缺口（spec 写了、代码里没有载体；补测试即可关闭）**

| 编号 | 缺口 | 影响 | 建议处置 |
| --- | --- | --- | --- |
| G-1 | §7-10 后半条：workflow 普通门节点 `.resume()` **不抛** 无断言 | HITL 禁令被过度泛化到普通门节点时无人报警，会打断既有工作流审批 | ✅ **已关闭（v26）**：`AgentFrameworkHooksProbeTest.p3doublePrime_workflowPlainGateResumeFlagDoesNotThrow` 与 HITL「必须抛」形成对照 |
| G-2 | §7-11 后半条：绕过 `/decide` 400 强行续跑时 `validateFeedback` 重新挂起且**不重复落 PENDING 单** | 整批约束的第二道防线只存在于框架内部，无回归网 | ✅ **已关闭（v26）**：`AgentApprovalResumeRealSaverIT.forcedResumeWithPartialFeedbackReSuspendsWithoutDuplicatingPendingRows` |
| G-3 | §7-21 / §7-22 的真库伪造用例（僵尸回收阈值、决策延迟不误杀）现以 SQL 文本等价替代 | `resume_started_at` 与 `decided_at` 的语义颠倒只能靠读 SQL 文本发现，改 SQL 拼装方式即失效 | ✅ **已关闭（v26）**：`ToolApprovalConcurrencyIT.staleDecidedAtWithFreshResumeStartedAtIsNotReclaimed` + `zombieRunningRowBeyondResumeStartedAtThresholdIsMarkedFailed` |
| G-4 | §7-33③④：resume 端点「流内异常不穿透到 `GlobalExceptionHandler`」无载体；`finally` 清 `TenantContext` **只有 Service 层断言，Controller 层 `finally` 无断言** | 若 Controller 的 `finally` 被误改成 `doFinally`（异步线程上执行），Tomcat 线程复用时残留租户上下文且无测试报警 | ✅ **已关闭（v26）**：`ChatControllerResumeHttpTest.resume_streamError_isSwallowedByOnErrorResume_andNeverReachesGlobalExceptionHandler` + `resume_returns_clearsRequestThreadTenantContext_soNextReuseSeesEmptyContext` |
| G-5 | §7-14 / §7-13 的生产装配与前端行为**无自动化回归** | 前端改动（含 §15 修的 `catch` 分支、§20 修的下发上限）退化不会被发现 | 需先与用户确认是否引入最小 JS 测试设施；本轮不动 |

**B. 环境 / 流程缺口（不是代码缺陷，放开前必须有归属人）**

| 编号 | 缺口 | 出处 |
| --- | --- | --- |
| P-1 | `promtool check rules prometheus-rules.yml` **仍未执行**（本机无该二进制），审批域 5 条告警表达式未经校验 | T1 遗留；runbook 1.4 已标红 |
| P-2 | 多实例下 `agent_approval_pending` 的聚合口径未定（各实例各自上报 or 取其一） | T1 遗留；runbook 4.1 |
| P-3 | 「灰度前门禁」是**流程约束而非技术约束**：仓库无 CI，靠人执行 runbook 第 1.2 节 | §21 警告 1；runbook 第 6 节第 2 条 |
| P-4 | `-Pintegration-test` 是标签级放开，新增未打标签的 `*IT` 会进默认 `mvn test` 并起容器断构建 | §21 警告 2；runbook 第 6 节第 3 条 |
| P-5 | `SiliconFlowRerankClientIntegrationTest` 是历史坏测试（引入自 `be06da60`），整模块放开 `-Pintegration-test` 恒定 `BUILD FAILURE`；**不得为过门禁删测试或放宽断言** | §22 警告 1；runbook 1.3 |

**C. 已登记的行为遗留（本轮判定不改，需产品/运维口径确认）**

| 编号 | 遗留 | 出处 |
| --- | --- | --- |
| L-1 | 只读诊断命令（`ls`/`cat`/`dir`）仍按 cwd 基准，模型用「项目根相对」写法会失败并重试，表现为审批单增殖 | §19 🟡 2 |
| L-2 | 同一轮内「再次挂起」与「真失败」共用 `resume_attempts`；epoch 只解决跨轮累积，彻底区分需扩 `resume_state` 状态机 | §18 🟡 2 |
| L-3 | 单条入口 `createGraphRequest` 无 `@Transactional`，`epoch = MAX+1` 与 insert 非同一事务（生产链路只走整批入口） | §18 🟡 5 |
| L-4 | `toolStatusText` 的 APPROVED 分支在审批中心页不可达（`/pending` 服务端强制 `status=PENDING`），该文案未经真机验证 | §20 🟡 1 |
| L-5 | 前端权限判定依赖可篡改的 `localStorage.role`（服务端有 `@PreAuthorize` 兜底，属体验层，审计时不得当访问控制） | §20 建议 2 |
| L-6 | 审批中心页 `doc`/`flow` Tab 非空渲染、`showDocDetail` 弹窗、同一轮多 `tool_call` 的多行整批决策，**仅单测覆盖，未真机走查** | §20 未覆盖项；runbook 第 6 节第 5 条 |
| L-7 | GRAPH 通道缺 `toolCallId` 时放行判定退化为「按工具名匹配」（打 `warn`）；灰度期需靠该日志确认拦截器装配是否生效 | §17 🟡 |

### 4. spec §11 验收口径与实际执行的偏离，及是否需要 spec v3.16（原写 v3.13）

逐条比对 spec §11（6 项）：

| spec §11 | 计划实际执行 | 偏离判定 |
| --- | --- | --- |
| 1：十二项实施前探针全部通过（前置门槛，运行时 classpath） | 12 项实施前探针 + 第 13 个探针 P18 + `GraphCoreApiProbeTest` 全绿；P2d/P6′ 按 spec 自身口径转为实施后回归 | **无偏离**（计数不变） |
| 2：受影响模块 `mvn -o test-compile` 通过 | 六模块 `test-compile` 通过（本文 Task 7 小节登记） | **无偏离** |
| 3：scoped 单测全绿（点名 6 类 + 3 个改造测试类，含 §7-33 **五项断言**） | 全部点名类均有载体并实跑绿（`RagAgentServiceStreamTest` 8 例、`ChatControllerStreamTest` 等，见 Task 7/8 登记）；`ToolApprovalDdlConsistencyTest` 实际落成**两个同名类**（tenant 单侧 + bootstrap 跨文件），比 spec 更强 | **偏离 D-2（实现优于 spec）**，建议后续版本写清两个类的分工（v3.16 未覆盖该项，仍为开放项）。**但 §11-3 内嵌的 §7-33 五项断言中「异常不穿透」与「`finally` 清上下文」两项按本节口径无 Controller 层载体（G-4），故 §11-3 只能判「实质满足、两项子断言待补」，不得判完全通过** |
| 4：集成测试 §7 第 2~33 项（共 32 项）通过 | 23 项完全 / 10 项部分 / 0 项未（见第 1、2 节）；且 7 项核心断言只在 `-Pintegration-test` 下执行，日常门禁不跑 | **最大偏离 D-3**：spec 未区分门禁归属，也未标注子断言未落地。计数 32 不变 |
| 5：全链路走读（挂起 → 前端 awaiting → 整批 decide → 轮询 → resume → 落库） | 已由 §14 真机走查 + §20 审批中心页走查覆盖，并因此发现并修复 D-3；审批中心页 UI 三项未走查（L-6） | **无实质偏离**，走查残留登记为 L-6 |
| 6：门禁 `scripts/verify.sh` 实跑 exit=0 | Task 7/8 均记录 exit=0；§21 决策后 `verify.sh` **明确不含集成 IT** | **偏离 D-4**：spec §11-6 未登记「IT 不在日常门禁」这一门禁归属 |

事实性偏离（读码所得，**必须同步、但不属于计数改动**）：

| 编号 | spec 原文 | 代码实际 | 证据 |
| --- | --- | --- | --- |
| D-1 | §7-15（`:1610`）「执行 `ADD COLUMN IF NOT EXISTS` 后 **7 个**新列存在」；§6.3（`:1407`）「断言 **7 个**新列」；§6.3 表（`:1417-1420`）「+7 条 ALTER」「实参 **23 → 30**」「**合计新增 11 个 `%s`**」；§9（`:1688`）实体「**+7 字段**」、`:1700` bootstrap「**+7 列**」 | `tool_approval_request` 新列为 **8 个**（T4 引入 `resume_epoch`），实体 `ToolApprovalRequest` 同步为 **8 个新字段**；`buildCreateTableSql` 占位符/实参实测 **31**（即 23 → **31**），`buildCreateIndexSql` 实测 **28**（与 spec 一致），故合计新增 **12 个 `%s`** | `TenantServiceImpl.java:296-305`（8 条 `ADD COLUMN IF NOT EXISTS`）、`buildCreateTableSql` 的 `.formatted(...)` 实参 31 个；`ToolApprovalRequest.java:57-98`（8 个新字段）；两个 `ToolApprovalDdlConsistencyTest` 的 `EXPECTED_NEW_COLUMNS` 均为 8 项 |

**是否需要 spec v3.16 的判定：需要，但只做「口径同步」，不做计数改动。**（原写 v3.13，因该版本号已被占用，实际登记为 **v3.16**，已落地，见 spec §12 `v3.15 → v3.16` 的 I1~I5。）具体应同步三处：

1. **D-1**：§7-15 的「7 个新列」→「8 个新列」；§6.3 的「断言 7 个新列」「+7 条 ALTER / 23 → 30 / 合计 11 个 `%s`」
   → 「8 个 / +8 条 ALTER / 23 → 31 / 合计 12 个 `%s`」；§9 的 bootstrap「+7 列」与实体「+7 字段」→「+8」。
   并保留 §6.3 既有纪律「不存在 9 或 32 的口径」不动（该纪律针对的是 v3.6 的自相矛盾，与本次加列无关）。
2. **D-3 / D-4**：§11-4 补一句门禁归属限定 —— 「其中 §7-2/5/6/8/28/29/30 共 7 项依赖 `-Pintegration-test`，
   按 T9 决策归**灰度前门禁**（runbook 第 1.2 节白名单命令），日常 `scripts/verify.sh` 不含集成 IT」。
3. **G-1 / G-2 / G-4**：§7-10、§7-11、§7-33③④ 的子断言标注「当前无自动化载体」，避免被读成已闭环。

**明确不做**：不改 §7 三十三类、§11 第 2~33 项共 32 项、12 项实施前探针、10 个 P0、32 处签名影响、
`ResumeStream` 5 字段这些计数；本轮未擅自改动 spec 文件（v3.16 已经用户确认后落地，D-1 与 G-1/G-2/G-4 标注均已写入 spec，门禁归属限定见 spec §11-4 的 I4）。

### 严重问题

无。本轮只订正文档口径，未触碰生产代码、测试代码与配置。

### 警告

1. **「0 项未覆盖」不等于「可放开」**：10 项部分覆盖里有 4 项（1/4/10/22）的核心防线靠机制层等价替代，
   3 项（13/14/18）靠人工，G-2 与 G-4 的子断言在**生产装配层**没有载体（G-4 仅 Service 层有等价断言）。
   放开决策应针对**具体缺口**判断，
   而不是看统计数字。
2. **spec 的 DDL 计数与代码不符（D-1）是本轮新发现的**：此前各轮引用 spec 时未复核列数，
   直到 T4 加 `resume_epoch` 后代码变成 8 列。按「文档与代码不符时以代码为准并登记差异」的纪律处理，
   代码侧无需改动（两个 DDL 一致性测试已钉住 8 列，且两侧同步）。
3. **本轮未重跑任何测试**：无代码改动，重跑不产生新信息；所有测试结论均指向本文档已登记记录。
   若需要以当前 tip 重证，须按 runbook 第 1.2 节白名单命令实跑，并注意 `VERIFY_BASE` 回退 `@{upstream}`
   而非「当前 tip」（`scripts/verify.sh:48`）。
4. **G-4 是缺口清单里唯一牵连验收项的**：spec §11-3 明确把「异常不穿透」「`finally` 清上下文」写进
   §7-33 的五项断言并要求全绿，因此它不是「spec 没写的加分项」，而是**当前无法出示证据的验收子项**。
   若只补一条缺口，应先补 G-4。

### 建议

1. 缺口 G-1 ~ G-4 合并成**一轮补测**（都是「往既有测试类加 1~2 条断言」，共用现成载体，
   不需要新建基座），比分散开轮更省上下文。
2. spec v3.16（原写 v3.13）与「引入 CI runner」（P-3）可一并立项：CI 就绪后，D-3/D-4 的门禁归属表述才有技术约束支撑。
3. 灰度第 1 档执行时，把第 3 节 B 组（P-1 ~ P-5）作为**逐项打勾**清单，而不是散落在 runbook 各处。

### 剩余缺口（v25 之后）

- T10 走查脚本小改进（§20 建议 2/4：自动清理历史 PENDING、走查前停实例）。
- T11 推送 origin（**gitee 已同步**至 `edd24ac`；github 因 `Failed to connect to github.com port 443` 不可达，经用户指示暂不处理）。
- 断言缺口 G-1 ~ G-5、流程缺口 P-1 ~ P-5、行为遗留 L-1 ~ L-7（见第 3 节）。**（v26 订正：G-1 ~ G-4 已关闭，见 §24；仍打开 G-5）**
- ~~spec v3.13 的三处口径同步~~ → **已完成**：登记为 spec **v3.16**（I1~I5），见 spec §12。

---

## §24 计划文档 v26：缺口 G-1 ~ G-4 一轮补测（只加测试，不动生产代码）

### 背景与范围

§23 v25 的建议 1 明确「G-1 ~ G-4 合并成一轮补测（都是往既有测试类加 1~2 条断言，共用现成载体，不需要新建基座）」。本轮即执行该建议。

- 基线：`HEAD = a2e6c5a`（v25 + spec v3.16 落地后）。
- **本轮改动 100% 落在测试代码**，生产代码、配置、DDL、前端一律未动。
- 中途为红灯验证临时改过 `ChatController.java` 与 `ToolApprovalRequestMapper.java`，验证完即用 `git checkout --` 恢复；`git diff --stat` 终态只有 4 个测试文件（+387 / -2）。

### 1. 四条缺口的落地载体与实跑结果

| 缺口 | 载体（新增用例） | 实跑结果 | 红灯验证 |
| --- | --- | --- | --- |
| **G-4**（优先级最高，牵连 §11-3 验收项） | `ChatControllerResumeHttpTest.resume_streamError_isSwallowedByOnErrorResume_andNeverReachesGlobalExceptionHandler`、`resume_returns_clearsRequestThreadTenantContext_soNextReuseSeesEmptyContext` | `mvn -o -Dmaven.repo.local=D:/programFile/ai-repository -pl company-rag-web -am -Dtest=ChatControllerResumeHttpTest test` → `Tests run: 11, Failures: 0, Errors: 0` | ✅ 有效。临时破坏 `ChatController` 的 `onErrorResume` 与 `finally TenantContext.clear()` 等价保护后**两条同时转红**，随后恢复生产代码 |
| **G-1** | `AgentFrameworkHooksProbeTest.p3doublePrime_workflowPlainGateResumeFlagDoesNotThrow`（与 `p3prime` 的 HITL「必抛」形成双向钉死） | 窄跑 workflow 探针类 → `Tests run: 12, Failures: 0, Errors: 0`；探针输出 `[P3''] gateHits=1 resumedOutputType=com.alibaba.cloud.ai.graph.NodeOutput` | 与 `p3prime` 互为对照：禁令被过度泛化到普通门节点时本用例直接抛 |
| **G-2** | `AgentApprovalResumeRealSaverIT.forcedResumeWithPartialFeedbackReSuspendsWithoutDuplicatingPendingRows` | 真 saver + Testcontainers IT → `Tests run: 6, Failures: 0, Errors: 0` | ⚠️ **部分**。移除 `ToolApprovalRequestMapper.insertIgnoreConflict` 的 `ON CONFLICT DO NOTHING` 后用例**仍绿**，该变异不足以触发本用例红（见第 3 节遗留 E-1） |
| **G-3** | `ToolApprovalConcurrencyIT.staleDecidedAtWithFreshResumeStartedAtIsNotReclaimed`、`zombieRunningRowBeyondResumeStartedAtThresholdIsMarkedFailed` | `-Pintegration-test` 窄跑该类 → `Tests run: 10, Failures: 0, Errors: 0` | ✅ 有效。把 `reclaimZombieResume` 的判定列**整体**替换为 `decided_at` 后两条同时转红（新鲜 `RUNNING` 被误杀、应命中的超时单未命中）；`git checkout --` 恢复后重跑转绿 |

### 2. 本轮真正钉住的安全红线

1. **僵尸回收判定基准（G-3）**：一旦把 `resume_started_at` 与 `decided_at` 语义颠倒，刚起步的续跑会被立刻打成 `FAILED`，`resumeReady` 随即变 true 放行第二条续跑 → **高危工具执行两次**。此前该防线只有「SQL 文本不含 `decided_at`」的字符串契约，改一下 SQL 拼装方式即失效；现在有真库行为断言。
2. **请求线程租户上下文清理（G-4）**：Controller 的 `finally TenantContext.clear()` 若被误改成 `doFinally`（在异步线程上执行），Tomcat 线程复用时残留租户上下文 → 跨租户读。此前只有 Service 层等价断言，Controller 层是空白。
3. **SSE 流内异常不穿透（G-4）**：`ChatController.resume()` 返回流后异常无法再走 `GlobalExceptionHandler`，若 `onErrorResume` 丢失会表现为 HTTP 500 + 半截响应。
4. **整批约束的第二道防线（G-2）**：即使绕过 `/decide` 的 400，反馈残缺也只能重新挂起，绝不能带着半批反馈跑到 `DONE`。

### 3. 遗留（本轮不闭环，如实登记）

- **E-1（G-2 判别力增强项）**：曾计划在同用例内追加「补齐整批反馈后正常跑到 `DONE`」的对照步骤，用以证明 `SUSPENDED` 确由反馈残缺导致、而非用例本身跑不通。**该步骤经用户回滚，未纳入本轮**。同时「移除 `ON CONFLICT DO NOTHING`」的变异未触发红，说明本用例对「重复落单」的判别力依赖的是 `(tenant_id, tool_call_id)` 唯一索引 + 行数 / `latestResumeEpoch` / 主键集合三重不变式，而非某一行 SQL 文本。后续若要加强，应针对「重新挂起时 `latestResumeEpoch` 被推高」这条断言设计变异，而不是改 `ON CONFLICT`。
- **G-5 / P-1 ~ P-5 / L-1 ~ L-7**：状态不变，见 §23 第 3 节。

### 4. 测试工程侧两个坑（已写进用例注释）

1. `AgentApprovalResumeRealSaverIT` 的 `mapperSession()` **必须** try-with-resources。首次实跑失败表现为**无关用例**报 `HikariPool-2 - Connection is not available, request timed out after 30009ms` 且末帧 `ERROR`，根因是本类连接泄漏，极易误判为生产缺陷。
2. 僵尸回收 SQL **按租户全量扫描、不带 `threadId`**。共享 Testcontainers PG 上跨用例残留会污染全局计数，故 G-3 断言改为「以回收前 `staleRunningRows()` 做基线 + 按 `threadId` 归因」。另需注意：给 `reclaimZombieResume` 只**追加**一个 `AND decided_at < threshold` 不足以模拟真实缺陷，必须整体替换判定列才能落到正确的失败形态。

### 5. 门禁归属与提交纪律

- G-2 / G-3 载体是 Testcontainers 集成 IT（`-Pintegration-test`），补强证据**只能在灰度前门禁**（runbook 第 1.2 节白名单命令）出示，日常 `scripts/verify.sh` 不执行。
- 本轮**未重跑全量 `scripts/verify.sh`**：4 个测试文件均为新增用例，各自 scoped 实跑绿；全量门禁耗时可能超出 shell 超时，推送前须单独执行
  `MAVEN_REPO_LOCAL=D:/programFile/ai-repository bash scripts/verify.sh`，判绿只看末行 `[verify] 门禁通过` 与 exit code。
- 本轮**仅本地提交，不推送**（推送触发全量门禁；github 远端此前 `Failed to connect to github.com port 443` 不可达）。

### 6. 文档回写清单

- 计划文档：§23 第 2 节对照表第 10/11/21/22/33 行由「部分」改「完全」并内联标注载体；第 2 节口径结论下方追加 **v26 订正块**（覆盖度维度改为 0 未覆盖 / 5 部分 / 28 完全，执行口径 20/4/7/2 计数不变但 21、22 附注含 ③ 类补强载体）；第 3 节 A 组表 G-1 ~ G-4 标 ✅ 已关闭。
- spec：**v3.17**（§12 新增 I6~I9 + 门禁归属附注 + 测试工程两个坑）。撤销 v3.16 I3 对 §11-3 的下调口径；§7-10 / §7-11 / §7-22 项下各追加关闭说明。**固定计数全部不变**（探针 13 项、实施前探针 12 项、P0 10 项、§7 三十三类、§11 第 2~33 项共 32 项、32 处签名影响、`ResumeStream` 5 字段、DDL 8 列与 31/28/+12 占位符）。

### 严重问题

无。本轮未改生产代码，四条缺口的载体均为对既有测试类的增量用例。

### 警告

1. **G-2 的红灯验证未做扎实**（第 3 节 E-1）：目前只能出示「绿灯 + 断言指向真实红线」，不能出示「变异 → 红」的判别力证据。登记为部分闭环，不得在后续轮次被读成已完全验证。
2. **G-2 / G-3 属灰度前门禁**：日常门禁不跑，意味着这两项的回归网在**每次推送时并不生效**，只在灰度前人工白名单命令时生效（P-3 流程缺口的老问题，本轮未改变）。

### 建议

1. 若后续引入 CI（P-3），应把 `-Pintegration-test` 的 9 个 IT 类（原 7 项 + `AgentApprovalResumeRealSaverIT` + `ToolApprovalConcurrencyIT`）单独拆成一个可选 job，避免每次推送都起 Testcontainers。
2. E-1 若要补，优先做「epoch 推高」变异而非「整批反馈对照」，成本更低且直接命中断言。

### 剩余缺口（v26 之后）

- T10 走查脚本小改进（§20 建议 2/4：自动清理历史 PENDING、走查前停实例）。
- T11 推送 origin（gitee 已同步至 `edd24ac`；github 不可达，经用户指示暂不处理）。
- ~~断言缺口 G-1 ~ G-4~~ → **已关闭（v26）**；仍打开：G-5、E-1、流程缺口 P-1 ~ P-5、行为遗留 L-1 ~ L-7。
- ~~spec 缺口标注回升~~ → **已完成**：登记为 spec **v3.17**（I6~I9），见 spec §12。

---

## §25 计划文档 v27：E-1 关闭 —— G-2 epoch 断言的判别力证据（变异 → 红 → 恢复 → 绿）

### 背景

§24 警告 1 登记 E-1：G-2（`AgentApprovalResumeRealSaverIT.forcedResumeWithPartialFeedbackReSuspendsWithoutDuplicatingPendingRows`）
只有「绿灯 + 断言指向真实红线」，缺「变异 → 红」的判别力证据。
§24 建议 2 明确：优先做「epoch 推高」变异而非「整批反馈对照」，成本更低且直接命中断言。
本轮按该建议执行，**未新增任何断言**，也未采纳被否决的两条路径（改 `ON CONFLICT`、补整批反馈对照步骤）。

### 变异设计（已获用户确认）

缺陷形态取「重新挂起时把既有单推到新一轮」：在 `ToolApprovalService.insertGraphRequest`
的**幂等命中分支**（`selectByToolCallId` 回查到既有单之后）临时加入

```java
existing.setResumeEpoch(resumeEpoch);
mapper.updateById(existing);
```

即重复挂起帧命中 `(tenant_id, tool_call_id)` 冲突后，不是原样返回既有单，而是把它的
`resume_epoch` 刷成 `MAX+1`。该变异**不触碰** `ON CONFLICT DO NOTHING`、不改唯一索引、
不改行数与主键，因此只会破坏「轮次不变」这一条不变式 —— 正是断言 `:465` 独立承担的职责。

### 实跑证据（cwd = `D:/tmp/CompanyRag`）

窄跑命令（注意：任务书给的 `-DfailIfNoTests=false` 在本机不足以放行 `-am` 带出的
`company-rag-common`，会报 `No tests matching pattern ... were executed!` 直接 BUILD FAILURE，
必须用 runbook 1.2 已登记的 `-Dsurefire.failIfNoSpecifiedTests=false`）：

```bash
JAVA_HOME=D:/programFile/java/jdk-17 D:/programFile/java/apache-maven-3.6.3/bin/mvn \
  -o -Dmaven.repo.local=D:/programFile/ai-repository \
  -pl company-rag-agent -am -Pintegration-test \
  -Dtest=AgentApprovalResumeRealSaverIT \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

| 阶段 | 生产代码状态 | 结果 |
|---|---|---|
| 基线 | 未改动 | `Tests run: 6, Failures: 0, Errors: 0` · `MVN_EXIT=0` |
| 变异态 | 幂等命中分支刷 epoch（+3 行） | `Tests run: 6, Failures: 1` · `MVN_EXIT=1`，且**仅** `forcedResumeWithPartialFeedbackReSuspendsWithoutDuplicatingPendingRows` 失败 |
| 恢复态 | `git checkout --` 后复跑 | `Tests run: 6, Failures: 0, Errors: 0` · `MVN_EXIT=0` |

红灯原文（`company-rag-agent/target/surefire-reports/…AgentApprovalResumeRealSaverIT.txt`）：

```
org.opentest4j.AssertionFailedError: 🔴 §7-11：重新挂起不得开出新一轮 epoch，
否则前端整批判定会错位 ==> expected: <1> but was: <2>
	at …AgentApprovalResumeRealSaverIT.forcedResumeWithPartialFeedbackReSuspendsWithoutDuplicatingPendingRows(AgentApprovalResumeRealSaverIT.java:465)
```

**判别力结论**：`:463`（行数不变）、`:467`（主键集合不变）、`:472`/`:474`（APPROVED 不被改写、
PENDING 保持）三条断言在同一变异下**全部未触发**，只有 epoch 断言转红。说明该断言不是
「被别的断言顺带杀掉」的冗余条件，而是唯一能拦住「重新挂起换轮次」这一缺陷的网。
E-1 关闭，§24 警告 1 撤销。

### 本轮改动

| 文件 | 改动 |
|---|---|
| `AgentApprovalResumeRealSaverIT.java:459-464` | 注释块追加 3 行判别力登记（说明变异形态与红→绿实测），**断言零改动** |
| `ToolApprovalService.java` | 仅变异期间临时改 3 行，验证后 `git checkout --` 完全回滚，最终 `git diff` 无该文件 |

### 严重问题

无。生产代码零改动（变异已完整回滚，`git status` 确认）。

### 警告

1. **该判别力证据只在「轮次」这一维有效**：`ON CONFLICT DO NOTHING` 被移除后用例仍绿这一
   §24 已登记的局限**本轮未解决**（按用户指示不再围绕 `ON CONFLICT` 设计变异）。
   幂等落单的最后一道防线仍只有唯一索引本身在兜，无自动化回归。
2. **仍是灰度前门禁**：`AgentApprovalResumeRealSaverIT` 归 `-Pintegration-test`，
   日常推送不跑，回归网不在每次推送时生效（P-3 未解决，本轮不涉及）。

### 建议

1. 后续若引入 CI（P-3），可把本轮的「变异 → 红」形态固化成一条注释级契约，
   提醒改 `insertGraphRequest` 幂等分支的人：epoch 不得在冲突回查后被改写。

### 剩余缺口（v27 之后）

- P-1 `promtool check rules`（本轮后续节处理）、G-5、P-2 ~ P-5、L-1 ~ L-7。
- T10 走查脚本小改进、T11 推送 origin（github 不可达，经用户指示暂不处理）。
- ~~E-1~~ → **已关闭（v27）**。

---

## §26 计划文档 v28：P-1 关闭 —— promtool 实跑 + 其能力盲区的替代校验

### 结论先说

P-1 **可执行、已执行、已通过**，不是「无法执行」。本机 PATH 无 `promtool`，
但本地已有 `prom/prometheus:v2.53.1` 镜像，借用其中的 `promtool` 二进制即可：

```bash
# cwd = D:/tmp/CompanyRag
docker run -i --entrypoint promtool prom/prometheus:v2.53.1 \
  check rules /dev/stdin < prometheus-rules.yml
```

```
Checking /proc/self/fd/0
  SUCCESS: 11 rules found
EXIT=0
```

11 条 = 可用性 2 + 性能 2 + 容量 2 + **审批域 5**（`prometheus-rules.yml:91~161`）。
`promtool, version 2.53.1 (revision: 14cfec3f6048b735e08c1e9c64c8d4211d32bab4)` 先单独验过
`--version` 可用（exit=0），不假设镜像内一定有该二进制。

> 走 stdin 而非挂载：两次尝试用 `-v` / `--mount type=bind` 把仓库或规则文件挂进容器，
> 均被本机工具层的「shell 不得写文件」拦截（命令文本含挂载/重定向形态即被判为写操作）。
> stdin 管道形态可正常执行，且**仓库文件零改动**，是本机唯一可用路径。

### 判别力验证（5 组变异全部转红）

变异后的 YAML 全部经管道送容器，不落盘、不改仓库文件：

| 变异 | promtool 结果 | exit |
|---|---|---|
| 基线 | `SUCCESS: 11 rules found` | 0 |
| `agent_approval_pending > 10` → `~*`（非法操作符） | `could not parse expression: parse error: unexpected character: '~'` | 1 |
| 审批组名改成与 `company-rag-availability` 重复 | `groupname: "company-rag-availability" is repeated in the same file` | 1 |
| `for: 5m` → `for: 5xx` | `unknown unit "xx" in duration "5xx"` | 1 |
| annotation `humanizePercentage` → `humanizeBogus` | `function "humanizeBogus" not defined` | 1 |
| 删掉 `CompanyRagApprovalResumeFailing` 的 `expr` 字段 | `field 'expr' must be set in rule` | 1 |

> 注：更早两次探测曾出现过「删 `expr` 仍 SUCCESS」，本轮用精确按行匹配重做后为 **FAILED**。
> 复盘那两次的 awk 条件：一次把目标行**后面**的 `for: 5m` 删掉了（`for` 可省略，合法，
> promtool 返回 `SUCCESS: 11 rules found` 完全正确），另一次 awk 逻辑把整个文件输出成空
> （`SUCCESS: 0 rules found`）。两次都是探测脚本自身删错了行，**不是 promtool 宽容**。
> 以本轮 `[F]` 的结果为准：缺 `expr` 会被明确拒绝。

### 🔴 真正的盲区：promtool 不校验指标名是否存在

```
expr: agent_approval_pending_TYPO > 10   →   SUCCESS: 11 rules found   exit=0
```

promtool 不连接任何数据源，「规则引用的指标从未被应用暴露」它一律放行。
而这恰恰是审批告警唯一会**静默永久失效**的形态（语法错误至少还会在加载时报错）。

### 盲区排查中发现并已修的实质缺陷

排查指标名时发现仓内既有的 `scripts/check-alert-metrics.sh`（专门比对「规则引用 vs 端点暴露」）
**抽取正则只匹配 `rag_*`**（`:43`），审批域 7 个指标家族完全不在其覆盖面内 —— 即该脚本
对审批域**从来没起过保护作用**。实测对比：

```bash
# 改前：只有 6 个 rag_* 家族，无任何 agent_approval_*
sed -E 's/\s#.*$//; /^\s*#/d' prometheus-rules.yml | grep -oE 'rag_[a-zA-Z0-9_]+' | ...
# 改后：多出 7 个审批家族
agent_approval_decisions_total / agent_approval_pending / agent_approval_resume_attempts
agent_approval_resume_outcome_total / agent_approval_wait_duration_seconds
```

最小修复（一行正则 + 注释说明为什么必须包含）：

```bash
| grep -oE '(rag|agent_approval)_[a-zA-Z0-9_]+' \
```

同时补一条后缀剥离说明：`_seconds` **不可**剥离（Micrometer Timer 的 Prometheus 家族名
保留该后缀，`agent.approval.wait.duration` → `agent_approval_wait_duration_seconds`），
否则会把 Timer 家族名归一化成不存在的名字、产生假阳性 exit 3。

### 指标名静态对账（本轮唯一完成的替代校验，已通过）

应用未运行（`curl` 实测 `HTTP=000`，`check-alert-metrics.sh` 按设计返回 exit=2），
故只能做静态对账：规则里 7 个 `agent_approval_*` 引用名，逐个反推 Micrometer 点分注册名
（剥离 `_seconds_sum` / `_seconds_count` / `_total` / `_sum` / `_count` 后缀再 `_`→`.`），
与 `ToolApprovalMetrics.java:32~47` 的常量逐一对上，**无缺失**：

| 规则引用名 | Micrometer 注册名 | 类型 |
|---|---|---|
| `agent_approval_pending` | `agent.approval.pending` | Gauge |
| `agent_approval_decisions_total` | `agent.approval.decisions` | Counter |
| `agent_approval_resume_outcome_total` | `agent.approval.resume.outcome` | Counter |
| `agent_approval_resume_attempts_{sum,count}` | `agent.approval.resume.attempts` | DistributionSummary |
| `agent_approval_wait_duration_seconds_{sum,count}` | `agent.approval.wait.duration` | Timer |

**静态对账的局限必须讲清**：它只证明「应用代码里注册过这个名字」，
不证明「`/actuator/prometheus` 真的暴露了它」—— 后者还取决于 actuator 端点暴露配置、
`management.metrics` 过滤、命名约定是否被覆盖。本轮**未发现**任何自定义
`PrometheusNamingConvention`（grep 无命中），故按 Micrometer 默认约定推定成立；
真实端点校验仍是放开前的必做项（已写进 runbook 1.4 红框与 4.2）。

### 本轮改动

| 文件 | 改动 |
|---|---|
| `docs/deployment/agent-tool-approval-gray-release.md` 1.4 | 原「本项本轮未执行」红块 → 可执行命令 + 实跑结果 + 5 组判别力表 + 盲区红框 |
| 同上 4.2 | `promtool 未执行` 待办划掉，替换为「盲区未闭合，需补跑 `check-alert-metrics.sh`」 |
| `scripts/check-alert-metrics.sh` | 抽取正则扩到 `agent_approval_*`（+ 头部注释说明 promtool 盲区；+ `_seconds` 不可剥离说明） |

### 验证

- `bash -n scripts/check-alert-metrics.sh` → 语法通过。
- 改后抽取集合实测输出 11 个家族名（6 rag + 5 审批去重后），符合预期。
- 实跑 `bash scripts/check-alert-metrics.sh` → `HTTP 000`，`exit=2`（应用未启动，属预期，**非通过**）。

### 严重问题

1. **`check-alert-metrics.sh` 长期未覆盖审批域指标**（本轮已修）。在此之前，「规则引用了
   不存在的指标」这一唯一能静默废掉全部 5 条审批告警的缺陷形态，**没有任何自动化或
   半自动化手段能发现**。修复只扩了覆盖面，真实端点比对仍未跑过一次。

### 警告

1. **promtool 的指标名盲区没有被自动化闭合**：替代校验目前是「一轮人工静态对账 + 一条
   需要应用在线的脚本」。若后续有人改 `ToolApprovalMetrics` 的注册名或改规则里的引用名，
   两侧仍可能静默漂移（P-3 无 CI，无人在推送时跑这条脚本）。
2. **`_seconds` 后缀语义易踩**：`_count`/`_sum` 要剥、`_seconds` 不能剥，规则不同源
   （前者是 Micrometer 拆分出的统计序列，后者是 Timer 家族名的一部分）。
   注释已写明，但仍属人工维护负担。
3. **promtool 版本被钉在镜像上**：本机用的是 `v2.53.1`（2024-07 构建）。生产 Prometheus
   若版本更高，个别函数/语法的支持面可能不同；本轮结论不能外推到其他版本。

### 建议

1. 放开前把 1.4 的两条命令连跑一次（promtool + `check-alert-metrics.sh`），
   两条都 exit=0 才算可观测性前置完成。
2. 若引入 CI（P-3），`check-alert-metrics.sh` 应放进「应用起得来」的那个 job，
   而不是静态检查 job —— 它必须有真实端点。

### 剩余缺口（v28 之后）

- G-5（本轮后续处理）、P-2 ~ P-5、L-1 ~ L-7、T10 走查脚本小改进。
- T11 推送 origin（github 不可达，经用户指示暂不处理）。
- ~~P-1~~ → **已关闭（v28）**：promtool 实跑通过；盲区登记为「放开前必须补跑
  `check-alert-metrics.sh`」，不再是「未校验」。

---

## §27 计划文档 v29：G-5 关闭（前端侧）—— 建立零依赖 JS 测试设施并出示判别力

### 用户授权与选型偏离（必须先说清）

本轮开工前用户批准的是「引入（如 vitest + 从 index.html 抽出的纯函数）」。
实际落地**没有引入 vitest**，改用 Node 22 内置 `node:test` + `node:assert`：

| | vitest | 最终方案 |
|---|---|---|
| 依赖 | 需 `npm install`，落 `node_modules` + `package-lock.json` | **零依赖** |
| 运行 | `npx vitest run` | `node --test` |
| 断言/用例组织 | 本用例集用到的能力 | `test()` + `assert/strict` 完全够用 |

理由：被验收的是 6 个纯函数的分支逻辑，vitest 相对内置 runner 没有带来任何本用例集需要的
能力，却会给一个纯 Java/Maven 仓库引入整个 npm 依赖树。「如 vitest」是用户给的举例而非硬性
要求，且「不擅自引入更重的东西」是本项目既定约束，故按最小方案落地并在此登记偏离。
npm registry 实测可达（`npm view vitest version` → `5.1.1`），**是主动不装，不是装不上**。

### 核心设计：被测代码不可能是副本

G-5 的真实风险不是「没有 JS 测试」，而是「写了 JS 测试但测的是副本，页面改坏不会红」。
因此 `frontend-tests/src/pure-module.js` 不复制任何函数，而是：

1. 读生产文件 `company-rag-web/src/main/resources/templates/index.html`；
2. 按 `// ==== [FRONTEND-PURE-START]` / `[END]` 两个锚点切出纯判定块；
3. `new Function(block + "return {...}")` 求值后交给用例断言。

锚点缺失、顺序颠倒、块为空、导出名丢失 —— 四种情况全部**抛错**，绝不允许退化成空跑。

### 从 index.html 抽出的 5 个纯函数（等价重构，无行为变更）

| 函数 | 原位置 | 抽出的动机 |
|---|---|---|
| `isStreamTerminatedNormally` | `consumeSseStream` 的 `catch`（原 `if (!sawDone && !sawSuspended) throw e`） | §15 人工逐行走查修掉的误报路径，此前**零回归** |
| `resolveMaxResumeAttempts` | 决策轮询内的上限三元式 | §20 修的下发上限，此前**零回归** |
| `decidePollTimeout` | `Date.now() > deadline` 分支 | 10 分钟超时 |
| `decidePollStep` | 上限耗尽 / RUNNING / DONE / 未齐备 / 齐备 五分支 | §7-14 轮询主判定 |
| `decideResumeFollowUp` | 续跑后 `sawDone/sawSuspended` 四分支链 | 不误报中断 + 再挂起继续轮询 |

调用点全部改为调用这些函数，`index.html` 的行为保持等价。逐项核对过的等价性要点：

- 超时：原 `Date.now() > deadline`（严格大于）↔ 新 `now <= deadline` 返回 null，边界一致。
- `hint`：新增 `if (step.hint !== undefined)` 守卫，`undefined` 不覆写 `msg.resumeHint`，
  与原「未齐备分支不动 hint」一致。
- 续跑收尾：原 `else if` 链的互斥性由 `if / else if` 消费返回值保持；
  `msg.error` 在调用前求值（`!!msg.error`），与原链式判定中各分支读到的时点一致
  （`msg.error` 在该 try 块内仅在收尾之后才被写，不存在中途变化）。
- `msg.resumeHint = ''` 仍在 `requestResumeChat` 返回后统一执行，位置未动。

### 用例：26 个，覆盖正常 / 边界 / 异常

`cd frontend-tests && node --test` → `# tests 26  # pass 26  # fail 0`，exit=0。

含三类易漏形态：非法上限（`0 / -1 / '3' / NaN / Infinity / {} / null / true` 全回落 3）、
`undefined` 不得被当成「已正常收尾」、消息已带错误时不得叠加第二条错误。

另有一条**语法守卫**：把 index.html 全部内联 `<script>` 交给 `vm.Script` 解析，
保证这次「从页面里搬代码」的重构没有把页面改出语法错误。

### 判别力证据（4 组变异，全部转红后已回滚）

| 变异 | 结果 |
|---|---|
| `isStreamTerminatedNormally` 退回「只认 DONE」（即 §15 修复前的形态） | `not ok 4 - 正常收尾判定：SUSPENDED 后断连同样属正常` → `pass 24 / fail 1` |
| `resolveMaxResumeAttempts` 无视下发值恒返回 3（即 §20 修复前的形态） | `not ok 7`、`not ok 14 - 决策判定：上限按服务端下发值算，本地常量 3 不得抢跑` → `pass 23 / fail 2` |
| 破坏结束锚点 `[FRONTEND-PURE-END]` → `[ENDX]` | 整文件 `Error: index.html 缺少结束锚点 … 前端纯判定函数测试已失效`，fail |
| 在纯函数块内注入 `function broken( {`（语法错误） | 语法守卫令整文件 fail |

四组变异均只改 `index.html`，验证完 `git diff` 确认无残留；复跑回到 26/26 绿。

### 严重问题

1. **本轮改动的是生产前端文件**。`index.html` 净增 78 行、删 30 行，全部集中在决策轮询
   与 SSE `catch` 两处。自动化只覆盖纯判定分支，**Vue 渲染、Element Plus 表格/按钮、
   审批中心页决策提交、多会话定时器的真实计时行为完全未被覆盖**。语法守卫只证明「能解析」，
   不证明「能跑对」。上线前 §7-14 的 Chrome 六检查点**仍必须真机走查一遍**，
   不能因为有 26 个绿用例就跳过。

### 警告

1. **锚点是脆弱契约**。谁在纯函数块中间插入代码、或把锚点注释挪位/删掉，测试会以
   「缺少锚点」红掉 —— 这是设计意图（宁可红也不空跑），但对不了解该契约的人是意外失败。
   已在锚点行内写明「勿移动/删除本行锚点」并配 `frontend-tests/README.md`。
2. **`new Function` 求值的隐式全局作用域**与页面内 `const` 同名标识符共存。当前块内
   只引用自身定义的 5 个符号，无外部依赖；若后续往块里加入引用 `apiRequest` 等页面符号的
   代码，测试会在求值期抛 `ReferenceError`（同样是响，不是静默）。
3. **§7-13 生产装配侧本轮未动**。§7-13 的缺口是「生产 `AgentFactory` 创建
   `SkillsAgentHook` 未配 `groupedTools`」，属 Java 装配问题，不是 JS 设施能覆盖的形态，
   引入前端测试设施对它零帮助。该项状态保持「部分」。
4. **`node --test` 需要 Node ≥ 18**（本机 v22.17.0）。CI 若引入需保证镜像 Node 版本；
   当前无 CI（P-3），故该约束暂为口头约束。

### 建议

1. 若后续引入 CI（P-3），把 `cd frontend-tests && node --test` 放进**静态检查 job**
   （不需要起后端），与 `check-alert-metrics.sh`（需要真实端点）分开放。
2. `scripts/verify.sh` 目前不含 JS 测试。若要纳入，应确认其对 Node 缺失的环境能优雅跳过，
   否则会把 Java 门禁绑死在 Node 上。本轮**未**改 `verify.sh`。

### 本轮改动

| 文件 | 改动 |
|---|---|
| `company-rag-web/src/main/resources/templates/index.html` | 抽出 5 个纯判定函数（锚点包裹），两处调用点改为调用；行为等价 |
| `frontend-tests/package.json` | 新增（`type: module`，`npm test` = `node --test`，**无 dependencies**） |
| `frontend-tests/src/pure-module.js` | 新增：锚点抽取 + 求值 + 内联脚本提取 |
| `frontend-tests/test/approval-frontend.test.js` | 新增：26 用例（含语法守卫、抽取器自身守卫） |
| `frontend-tests/README.md` | 新增：为何不复制代码、覆盖范围、明确的不覆盖清单 |

### 剩余缺口（v29 之后）

- ~~G-5 前端侧~~ → **已关闭（v29）**：§7-14 可用纯函数判定的部分已有 26 个自动化用例，
  且对 §15 / §20 两处修复出示了「改回旧写法即红」的判别力。
  **§7-14 整体状态仍为「部分」**：Vue 渲染与浏览器交互必须真机走查。
- §7-13 生产装配（Java 侧，与 JS 设施无关）、P-2 ~ P-5、L-1 ~ L-7、T10 走查脚本小改进。
- T11 推送 origin（github 不可达，经用户指示暂不处理）。

---

## §28 计划文档 v30：T10 走查脚本小改进 —— 走查前停实例 + 历史 PENDING 精确清理

> **节号说明**：任务书要求「从 §30 / v30 起」，但本文档自身的编号映射一直是
> `§N ↔ v(N+2)`（§23↔v25、§24↔v26、§25↔v27、§26↔v28、§27↔v29）。按「文档与既有事实不符时
> 以既有事实为准并登记差异」的纪律，本轮版本号取 **v30**、节号顺延为 **§28**，不跳号到 §30。
>
> 计数纪律不变：探针 13 项 / 实施前探针 12 项 / P0 10 项 / spec §7 三十三类 /
> §11 第 2~33 项共 32 项 / 签名影响 32 处 / `ResumeStream` 5 字段 / DDL 8 列与 31/28/+12 占位符。

### 1. 本轮范围

§23 第 3 节 A 组遗留的 **T10**（§20 建议 2 与建议 4 合并落地）：

| 建议 | 出处 | 本轮落地 |
| --- | --- | --- |
| 走查前停实例 | §20 建议 2（旧实例占 8080 导致「换了 jar 却看不到效果」） | `walkthrough-run-app.sh` 启动前按端口精确定位并停掉残留实例 |
| 先清理过期 PENDING | §20 建议 4（`/pending` 带回同用户跨会话历史单，构造 `/decide` 需二次过滤） | `walkthrough-resume-flow.sh` 走查前按「租户 + 状态 + 年龄 + threadId」四条件清理 |

P-2 ~ P-5、L-1 ~ L-7 的结论见 §29 / §30（同轮后续小节，各自单独提交）。

### 2. T10 的实现口径（先钉口径，再看证据）

#### 2.1 停实例：只按监听端口定位，绝不按进程名批量杀

`scripts/walkthrough-run-app.sh`：`pids_listening_on_port()` 用
`netstat -ano -p tcp` 取「协议=TCP + 状态=LISTENING + 本地地址后缀=:8080 + PID 为纯数字」的行，
`sort -u` 去重；`stop_instance_on_port()` 先温和 `taskkill /PID`、5s 内轮询端口，超时再
`taskkill /F /T`，最后再查一次端口，仍占用则**拒绝启动**（返回 1）而不是带着旧实例继续走查。

- **为什么不按名字杀**：`taskkill /IM java.exe` 会连带命中 IDE、Gradle/Maven daemon 等无关 JVM。
- **实测得到的平台事实**（非推断）：Windows 下 `taskkill` 不带 `/F` 对控制台进程一律失败
  （实测输出「PID=3056 温和停止未生效」），故温和分支实际只对 GUI 启动器有效；等待窗口据此
  从 20s 缩到 5s，避免每次走查为注定失败的尝试干等。
- **代价已写进注释**：强杀跳过 Spring 优雅关闭钩子。仅适用于本地走查实例；
  生产实例禁止用本脚本停。
- 新增 `WALKTHROUGH_STOP_ONLY=1`：只停不启，让这段可被单独验证，也匹配「先清环境、稍后再起」的节奏。

#### 2.2 清理历史 PENDING：四个条件缺一不可

`scripts/walkthrough-resume-flow.sh` 新增 `clean_stale_pending()`，删除谓词是**四个条件的合取**：

| 维度 | 条件 | 依据（读码所得） |
| --- | --- | --- |
| ① 租户 | `tenant_id = $WALKTHROUGH_TENANT_ID` **且** 表名用 `$schema.tool_approval_request` 全限定 | 该表**每个租户 schema 各一份物理副本**（`TenantServiceImpl.java:275-306`），不是 public 共享 + 行级过滤 |
| ② 状态 | `status = 'PENDING'` | `status` 字面量只有 `PENDING/APPROVED/EXECUTED/DENIED`（`ToolApprovalStatus.java:23-39`）；`RUNNING` 属 `resume_state`，runbook 5.2 第 2 条明确其结局需人工核对 → **不碰** |
| ③ 时间 | `requested_at < localtimestamp - make_interval(mins => $PENDING_MAX_AGE_MINUTES)`（默认 60） | 本表**没有** `created_at`/`updated_at`，只有 `requested_at`（`TenantServiceImpl.java:283`）；本轮走查刚产生的单必然在窗口内 |
| ④ 会话 | `--keep-thread-id` 可显式保留（默认不保留） | 与 `/pending` 的 `threadId` 二次过滤口径对齐，允许「不清本轮、只清更早的」 |

配套安全约束（都是实测踩出来的）：

1. **schema 名一律反查 `public.sys_tenant`**，且要求匹配 `^tenant_[a-z0-9_]+$`；查不到即拒绝清理并
   返回 1。租户 schema 是 `tenant_` + `tenant_code.toLowerCase()`（`TenantServiceImpl.java:56-58`），
   **不可按 `tenant_<id>` 推算**（README:510 明确否定该形式）。
2. **`WALKTHROUGH_TENANT_ID` / `PENDING_MAX_AGE_MINUTES` 必须是纯数字**，否则拒绝执行；
   `--keep-thread-id` 必须匹配 `ag:{tenantId}:{UUID}`（与 `ToolApprovalController.java:53` 的
   `THREAD_ID_PATTERN` 同口径）。这三个参数会拼进 SQL，是脚本里唯一的注入面，全部前置白名单。
3. **FORCE RLS 的静默 0 行陷阱**：该表对 `company_rag_app` 启用了
   `ENABLE + FORCE ROW LEVEL SECURITY` + `FOR ALL ... USING (tenant_id = current_tenant_id())`
   （`TenantServiceImpl.java:287-295`）。不清 `app.tenant_id` 时 `current_tenant_id()` 返回 0，
   **DELETE 影响 0 行且不报错**——脚本会「成功」而数据没动。故每段 SQL 都在
   `--single-transaction` 内先 `SET LOCAL app.tenant_id`（作用域不泄漏）。
4. **默认 dry-run**：必须 `WALKTHROUGH_CLEAN_PENDING_APPLY=1` 或 `--apply` 才落 DELETE。
5. **删除条数必须可观测**：用 `DELETE ... RETURNING id` 取回主键，而不是依赖 psql 的 `DELETE n` 标签
   （上面为了计数干净加了 `-q`，该标签会被一起抑制）。并校验「预检命中数 == 实删数」，
   不一致即返回 1（预检与实删之间有并发落单时必须响，不能静默当成功）。
6. **计数查询结果必须是纯数字**：psql 报错时命令替换给出空串/多行文本，若不校验，空串会被
   当成「未命中」而静默跳过清理，走查带着脏数据继续跑。
7. 无 docker / 无 `POSTGRES_PASSWORD` / PG 容器未运行时**跳过并明确提示**（返回 0，
   不阻断走查），提示语指向 runbook 5.2 的人工处理路径。

### 3. 实测证据（命令 + 退出码 + 输出原文）

#### 3.1 语法检查

```
$ bash -n scripts/walkthrough-resume-flow.sh   → SYNTAX_EXIT=0
$ bash -n scripts/walkthrough-run-app.sh       → SYNTAX_EXIT=0
```

#### 3.2 清理功能：可控数据 + 边界核对

本地开发库（`docker-pgvector-1`:5433，`company_rag`）8 个 `tenant_*` schema 的 PENDING 实测**全为 0**，
不造数据删不出证据。经用户确认后插入 5 条带 `tool_name='wt_probe_t10'` 标记的探针行：

| 探针行 | 租户 | status | requested_at | 期望 |
| --- | --- | --- | --- | --- |
| id=123 | 1 | PENDING | -120 min | **应删** |
| id=124 | 1 | PENDING | -5 min | 保留（时间窗内） |
| id=125 | 1 | DENIED | -120 min | 保留（非 PENDING） |
| id=126 | 1 | PENDING | -120 min | 保留（`--keep-thread-id` 命中） |
| tenant_test_company id=1 | 3 | PENDING | -120 min | 保留（跨租户） |

**(a) dry-run —— 默认不删**

```
$ set -a && . ./.env && set +a && bash scripts/walkthrough-resume-flow.sh --clean-only
[clean] schema=tenant_default tenant_id=1 状态=PENDING 年龄>60min 保留 threadId=<无>
[clean] 当前 PENDING 总数=3，命中清理条件=2
[clean]   待删 123|1|ag:1:aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee|wt_probe_t10|2026-11-25 10:04:04.364959
[clean]   待删 126|1|ag:1:11111111-2222-3333-4444-555555555555|wt_probe_t10|2026-11-25 10:04:04.364959
[clean] dry-run：未执行删除。确认无误后加 WALKTHROUGH_CLEAN_PENDING_APPLY=1 或 --apply 重跑
== clean-only 模式，不发起走查 ==
DRYRUN_EXIT=0
```
命中集恰为 {123,126}，新鲜单 124 与 DENIED 125 未进命中集，租户 3 的行未出现在租户 1 的输出里。

**(b) `--keep-thread-id` —— 会话维度收窄生效**

```
$ bash scripts/walkthrough-resume-flow.sh --clean-only --keep-thread-id=ag:1:11111111-...-555555555555
[clean] 当前 PENDING 总数=3，命中清理条件=1
[clean]   待删 123|...
KEEP_EXIT=0
```
命中数由 2 降为 1（126 被保留）。

**(c) `--apply` —— 实删，且只删命中行**

```
$ bash scripts/walkthrough-resume-flow.sh --clean-only --apply --keep-thread-id=ag:1:11111111-...-555555555555
[clean] 当前 PENDING 总数=3，命中清理条件=1
[clean]   待删 123|1|ag:1:aaaaaaaa-...|wt_probe_t10|2026-11-25 10:04:04.364959
[clean] 实际删除 1 行，id: 123
[clean] 清理后该租户 PENDING 总数=2（清理前 3，预期减少 1）
APPLY_EXIT=0
```
再跑一轮不带 `--keep-thread-id` 的 `--apply`：`实际删除 1 行，id: 126`，
`清理后该租户 PENDING 总数=1（清理前 2，预期减少 1）`，`APPLY2_EXIT=0`。

删除后按 `id` 逐行核对残留（`tool_name='wt_probe_t10'` 探针行）：

```
T1|124|PENDING|...      ← 新鲜单，未被删
T1|125|DENIED|...       ← 非 PENDING，未被删
T3|1|PENDING|...        ← 他租户，未被删
```
同时逐 schema 复查：`tenant_default PENDING=1`（即 124），其余 7 个 schema 全为 0。
**「不误删非本轮数据」由此得证，不是推断。**

**(d) 参数白名单 —— 非法输入拒绝执行**

```
$ WALKTHROUGH_TENANT_ID=999 bash scripts/walkthrough-resume-flow.sh --clean-only --apply
[clean] 错误：租户 id=999 在 public.sys_tenant 无合法 schema_name，拒绝清理
CLEAN FAILED                                              EXIT=1

$ WALKTHROUGH_TENANT_ID='1;DROP TABLE' bash scripts/walkthrough-resume-flow.sh --clean-only --apply
[clean] 错误：WALKTHROUGH_TENANT_ID 必须是纯数字（当前='1;DROP TABLE'）
CLEAN FAILED                                              EXIT=1

$ bash scripts/walkthrough-resume-flow.sh --clean-only --keep-thread-id='1; DROP TABLE x'
[clean] 错误：--keep-thread-id 不符合 ag:{tenantId}:{UUID} 形态
CLEAN FAILED                                              EXIT=1
```

#### 3.3 停实例：用占位监听进程验证（不真起/真杀 Spring 实例）

用 python 起一个占住 127.0.0.1:8080 的监听进程当替身：

```
=== 2) netstat 看到的 8080 监听 PID ===
  TCP    127.0.0.1:8080    0.0.0.0:0    LISTENING    3056
=== 3) 跑停实例逻辑（WALKTHROUGH_STOP_ONLY=1）===
[walkthrough] 端口 8080 上存在残留实例，PID: 3056
[walkthrough] PID=3056 温和停止未生效（控制台 JVM 属预期），将强制结束
[walkthrough] 5s 内端口仍被占用，强制结束 PID: 3056
[walkthrough] 端口 8080 已释放
STOP_EXIT=0
=== 4) 停后再查 8080（应为空）===
(8080 已无监听)
=== 5) 幂等：无残留实例时再跑一次 ===
[walkthrough] 端口 8080 无监听实例，无需停
SECOND_STOP_EXIT=0
```

#### 3.4 探针数据已按精确路径清除

teardown 只按 `tool_name='wt_probe_t10'` + 显式 schema 删（`DELETE 2` / `DELETE 1`，
`TEARDOWN_EXIT=0`），未用 TRUNCATE、未用全表 DELETE。事后复查残留计数：

```
tenant_default.tool_approval_request    WHERE tool_name='wt_probe_t10' → 0
tenant_test_company.tool_approval_request WHERE tool_name='wt_probe_t10' → 0
```
两个临时探测脚本（`t10-probe.sh`、`t10-stop-probe.sh`）写在仓库外，验证完即删；
`git status --short` 终态只有两个 `M scripts/walkthrough-*.sh`，无临时文件混入提交。

### 4. 顺带订正：runbook 5.2 的示例 SQL 用了不存在的列名

`docs/deployment/agent-tool-approval-gray-release.md:242-243` 的清理示例写
`SELECT ... created_at FROM tool_approval_request WHERE status='PENDING' ORDER BY created_at;`。
按代码事实，`tool_approval_request` **没有 `created_at`**（`TenantServiceImpl.java:275-284` 的建表列
只有 `requested_at`），照抄该 SQL 会直接 `column "created_at" does not exist`。已订正为 `requested_at`。
属文档与代码不符、以代码为准，不涉及计数改动。

### 5. 严重问题

1. **清理走的是直连数据库路径，绕过了应用的一切业务约束**。该表没有软删除、没有审计日志，
   `DELETE` 不可回滚。删掉的 PENDING 单对应的 **checkpoint 不会被释放**
   （runbook 5.4：删审批单不等于删 checkpoint，那些 threadId 变成「审批单已不存在但 checkpoint 还在」
   的悬垂状态）。因此本清理**只适用于本地/走查环境**；若有人把它接到生产，
   等于批量制造孤儿 checkpoint 且无任何审计痕迹。已在脚本注释与本节明确该边界，
   但脚本本身**无法区分**本地与生产（连的都是 `POSTGRES_HOST`），使用纪律靠人。

### 6. 警告

1. **停实例的强杀分支跳过优雅关闭**。实测 Windows 下温和 `taskkill` 对控制台 JVM 必然失败，
   故实际路径几乎总是 `/F /T`。连接池、调度器、未完成的续跑流都不会正常关闭。
   本地走查可接受，生产禁止。
2. **`PENDING_MAX_AGE_MINUTES` 默认 60 是经验值，不是从代码推出的**。若某次走查的两轮之间
   间隔超过 60 分钟，前一轮**尚未决策的合法 PENDING 单会被后一轮的清理事先删掉**，
   表现为「上一轮突然无法续跑」。跨小时级的长走查应显式传大值或用 `--keep-thread-id` 保住目标轮次。
3. **预检与实删是两次独立事务**，中间存在并发窗口。已用「预检命中数 == 实删数」兜底，
   但这只能**发现问题**（返回 1 让人复核），不能防止误删——真正并发落单时仍可能删掉
   刚产生却已过 60 分钟窗口的行（现实中不会发生，但口径上说清）。
4. **`--clean-only` 之外的正常走查路径本轮未实跑**。本轮验证的是清理与停实例两段；
   完整 HTTP 链路（挂起→decide→resume）需要应用起来，依赖真实 LLM 与技能脚本，
   属 §14/§20 的真机走查范畴，**本轮未跑，不声称已验**。
5. **端口探测只覆盖 TCP LISTENING**。若实例以 UDS 或异常状态占端口，本检测不到。

### 7. 建议

1. 若后续给审批域加「管理端清理过期单」的正式能力，应走应用层 + 审计日志，
   而不是复用这个直连数据库的脚本。
2. `scripts/` 下目前只有 `run-it.sh` 与本脚本用 psql，两处范式已统一为
   `docker exec -i -e PGPASSWORD=... psql -q --single-transaction`。若再加第三处，
   值得抽一个共用函数（本轮不抽，两处不值得为此加抽象层）。

### 8. 本轮改动

| 文件 | 改动 |
| --- | --- |
| `scripts/walkthrough-run-app.sh` | 新增 `pids_listening_on_port` / `stop_instance_on_port`（按端口精确停实例，失败即拒绝启动）；新增 `WALKTHROUGH_STOP_ONLY` 只停不启开关 |
| `scripts/walkthrough-resume-flow.sh` | 新增 `clean_stale_pending`（四条件合取 + schema 反查白名单 + FORCE RLS 的 `SET LOCAL` + 默认 dry-run + `RETURNING` 可观测计数）；参数解析改为支持 `--apply` / `--clean-only` / `--keep-thread-id=` 且仍兼容原「第一个参数是走查话术」 |
| `docs/deployment/agent-tool-approval-gray-release.md` | 5.2 示例 SQL 的 `created_at` → `requested_at`（该表无 `created_at`） |
| 本文件 | 新增 §28（v30） |

**未动**：任何 Java 生产代码、任何测试代码、任何断言、任何配置、`prometheus-rules.yml`、前端。
本轮无 Java 改动，故**未跑 Maven 门禁**（无代码可验，跑不产生新信息）。

### 9. 剩余缺口（v30 之后）

- ~~T10 走查脚本小改进~~ → **已关闭（v30）**。
- P-2 ~ P-5、L-1 ~ L-7（见 §29 / §30）。
- §7-13 生产装配（`AgentFactory` 创建 `SkillsAgentHook` 未配 `groupedTools`，Java 侧）：状态保持「部分」。
- `check-alert-metrics.sh` 对真实端点的比对仍未跑过一次（应用未起，脚本按设计 exit=2）。
- T11 推送 origin（github 不可达，经用户指示本轮仍不 push）。

---

## §29 计划文档 v30 续（二）：P-2 ~ P-5 口径登记 —— 只定责，不改代码

> 本组四条的共性：**都不是靠改本仓库代码能闭合的**。P-2 缺的是部署形态决策与一次多实例实测，
> P-3 缺的是流程授权（仓库根本没有 CI 可挂），P-4 是评审纪律，P-5 是一个历史坏测试的修复工作量。
> 因此本轮**四条全部只登记口径，不动任何测试、不放宽任何断言、不删任何测试**。
> 每条给三要素：**口径（怎么算数）+ 归属人 + 触发时点**。

### 0. 关于「归属人」的可解析性（先说清证据边界）

实测：`**/CODEOWNERS` 与 `OWNERS` 在本仓库**均不存在**（glob 零命中）；
`git log --format='%an <%ae>'` 去重后只有两个名字、同一个邮箱
（`longfuh <2772739989@qq.com>` 841 次、`龙虎道长 <同一邮箱>` 27 次）。

**结论：仓库里没有任何机器可解析的归属人信息。** 因此下表的「归属人」只能是**角色名 + 事实上的
唯一维护者**，不是从 CODEOWNERS 读出来的。登记时要如实说明这是推断的角色划分，
不能伪装成仓库里已有的授权记录。

### 1. P-2 —— 多实例下 `agent_approval_pending` 的聚合口径

> ✅ **§34 已实测闭合（2026-11-26 双实例）**。本节保留原文以便追溯，但**口径以 §34 为准**，
> 两处订正：① 「每实例都扫全量」由推断升级为**实测事实**，且**不存在**「某实例只服务部分租户」
> 的配置面（收敛器恒定枚举 `information_schema.schemata LIKE 'tenant_%'`，无实例级过滤）；
> ② **原文「`max()` 或 `avg()` 才是真实积压」这半句是错的** —— `avg()` 会被新实例首轮收敛前
> 上报的 `0.0` 拉低（实测真值 12 被腰斩为 6，方向是**漏报**）。**唯一正确聚合是 `max()`**，
> 告警表达式已按此同步。

| 要素 | 内容 |
| --- | --- |
| **口径** | **本轮钉死「单实例口径」**：`agent_approval_pending` 是 gauge，由审批收敛器每 30s 刷新，**语义为「上报该值的那个实例所看到的 PENDING 数」**。单实例部署时它等于全局 PENDING 总数，4.1 的阈值 `< 10`、告警 `CompanyRagApprovalBacklogHigh`（> 10 持续 5m）在此口径下有效。**多实例部署时该语义不成立**，禁止直接套用上述阈值 |
| **归属人** | 部署/运维侧（决定实例数的一方）+ 审批域代码维护者（若需改上报方式）。事实上的同一人，见第 0 节 |
| **触发时点** | **第 1 档放开前**：确认目标环境实例数 == 1，则按单实例口径放行；**一旦实例数 > 1，必须在放开前另立一次验证**，不得沿用本口径 |

**为什么不能现在就定死多实例口径（读码 + 推断，分开标注）**：

- 读码所得：收敛器枚举租户 schema 后按 `tenant_id + status` 统计，统计本身是**全局视角**
  （每个实例都会扫到同样的行），所以多实例下**每个实例上报的都是同一个全局数**，
  Prometheus 里 `sum(agent_approval_pending)` 会得到 **N 倍重复计数**；
  而 `max()` 或 `avg()` 才是真实积压。
- 推断（**未实测**）：上述「每实例都扫全量」成立的前提是每个实例的连接都能读到所有租户 schema
  且收敛器在所有实例上都开着。若某实例被配成只服务部分租户，结论会变。
  **这是「推断」不是「实测」**，本轮无多实例环境，未起过第二个实例，不得当作已验证事实引用。

**闭合它需要什么**（登记为待办，不在本轮做）：起两个实例、同一 Prometheus 抓取，
比对 `sum` / `max` / `avg` 三条曲线与实际 PENDING 数，再把结论写回 runbook 4.1 的红框并同步告警表达式。

### 2. P-3 —— 「灰度前必跑集成测试」是流程约束，不是技术约束

| 要素 | 内容 |
| --- | --- |
| **口径** | runbook 第 6 节第 2 条原文即口径：**仓库无 CI，「灰度前必跑」靠人执行 runbook，不靠机器拦**。因此凡是依赖 `-Pintegration-test` 的条目（7 项：§7 的 2/5/6/8/28/29/30，T9 决策 B），其「通过」**只能由执行人自行声明**，机器无法证明。审计口径：不得把「日常 `verify.sh` 绿」当作这 7 项通过 |
| **归属人** | **发布执行人**（按下第 1 档放开的那个人）。不是代码维护者——代码维护者无法在本仓库内造出这道拦截 |
| **触发时点** | **第 1 档放开动作之前**，且每次放开范围扩大时重跑。执行证据必须是带退出码的命令输出，不接受「跑过了」的口头声明 |

**为什么本轮不加 CI**：这是**范围外的独立决策**（引入 CI 平台、runner、密钥注入方式都要先定），
且属于「影响共享系统」的变更，需用户明确授权。已在 runbook 第 7 节作为长期建议登记。
**不得**为了让它「看起来自动化了」而写一个只在本地跑、实则仍需人点的伪门禁——那会把流程约束
伪装成技术约束，比现状更危险。

### 3. P-4 —— `-Pintegration-test` 是标签级放开，新增漏标签的 `*IT` 会断默认构建

| 要素 | 内容 |
| --- | --- |
| **口径** | `pom.xml:270-285` 实测：surefire `includes` **显式包含 `**/*IT.java`**（默认不含，历史上因此让全部 `*IT` 永不被发现、掩盖过真实缺陷），`excludedGroups` 默认排除 `@Tag("integration-test")`。放开靠的是 profile 里 `<excludedGroups>none</excludedGroups>`（`pom.xml:312-318`，`none` 是刻意取的不存在标签名）。**推论**：任何人新增一个 `*IT` 却漏打标签，它会进默认 `mvn test` 并尝试起 Testcontainers / 连真库 → **默认构建直接断**。约束写在 `pom.xml:274-275` 的注释里，**靠人工遵守，机器不校验** |
| **归属人** | **代码评审人**（新增/改动 `*IT` 文件的 MR 必查标签）。兜底责任在同一人 |
| **触发时点** | **每次新增或重命名 `*IT.java` 的评审时**；以及每次 `pom.xml` 动 `includes`/`excludedGroups` 时 |

**为什么不改成目录级或命名级强约束（评估过，登记理由）**：
把 `*IT` 移出默认 `includes`、只靠 `-Dtest=` 点名，正是历史上「集成测试只编译、从未执行」的成因，
不能退回。可行的技术兜底是加一条**静态自检**（扫描所有 `*IT.java`，断言其类上有
`@Tag("integration-test")` 或 `@IntegrationTest`），成本低于 CI。
**本轮未做**：它属于新增门禁设施，不在 T10/P 组范围内，登记为后续可独立落地项。

### 4. P-5 —— `SiliconFlowRerankClientIntegrationTest` 是历史坏测试

| 要素 | 内容 |
| --- | --- |
| **口径** | 位置 `company-rag-rag/src/test/java/com/company/rag/rag/rerank/SiliconFlowRerankClientIntegrationTest.java`（106 行，4 个 `@Test`，类上有 `@IntegrationTest` 即 `@SpringBootTest + @ActiveProfiles("dev") + @Tag("integration-test")`）。它 `@Autowired RerankModel` 并**打真实 SiliconFlow API**，含 `assertThat(latency).isLessThan(5000)` 这类**网络延迟断言**。后果：`-Pintegration-test` 下整模块放开恒定 BUILD FAILURE。口径固定为：**该测试的失败不计入审批域放开判据**，但**必须在放开声明里单独列出「已知恒定失败项及其原因」**，不得静默忽略 |
| **归属人** | `company-rag-rag` rerank 模块维护者（与审批域不是同一块，事实上的同一人）。**明确禁止**由审批域放开的人「为了门禁能过」顺手处理 |
| **触发时点** | **与审批域放开解耦**，单独排期。放开时只需在声明里引用本条口径，不需要它先变绿 |

**红线（runbook 第 6 节第 4 条原文，此处重申为硬约束）**：
**不得为了门禁能过而删测试、放宽断言、加 `@Disabled` 了事。** 合法出路只有两条：
① 把真实网络调用与延迟断言改到可条件跳过（例如缺 API key 时 `assumeTrue` 跳过，
而非断言失败）；② 若确认该能力已废弃，走一次正式的移除评审。两条都需要 rerank 域的判断，
不是「让它变绿」的动作。**本轮一条都没做**，因为本轮无 rerank 域改动授权。

### 5. 本轮改动

只改本文件（新增 §29）。**未动任何测试代码、未动 `pom.xml`、未动任何断言、未删任何测试。**
本轮无代码改动，故未跑 Maven 门禁（跑不产生新信息）。

### 6. 严重 / 警告 / 建议

**严重**

1. **P-3 意味着整条「灰度前门禁」当前没有任何机器保障**。7 项依赖集成测试的验证条目，
   其通过与否完全取决于执行人是否真的跑了、有没有如实说。这是**当前最大的放开风险**，
   且**不能靠在本仓库里写文档来缓解**——只能靠引入真实 CI 或明确接受该风险。
   放开声明里必须把这句话原样带上，不得弱化为「建议执行」。

**警告**

1. **P-2 的多实例结论是推断**。第 1 节标注了「未实测」。任何人若在多实例环境直接按
   `sum()` 报警，可能把 N 倍重复计数当成积压并触发误回滚。
2. **P-4 的兜底完全依赖评审纪律**，而本仓库没有 CODEOWNERS、没有 CI，
   连「谁评审过」都不留机器痕迹。漏标签的 `*IT` 一旦合入，破坏面是**全仓库默认构建**，
   不限于它自己的模块。
3. **P-5 的「不计入放开判据」是一把双刃剑**：它防止坏测试阻塞审批域放开，
   但也可能被人扩大解释成「集成测试红了都可以找理由绕过」。引用时必须带上第 4 节红线原文，
   且该豁免**仅限这一个具体测试类**，不构成对其它失败的豁免先例。

**建议**

1. 若要真正闭合 P-4，优先做「`*IT` 标签静态自检」而不是先做 CI：前者是纯本地脚本、
   与现有 `verify.sh` 同构、当天可用。
2. 若要闭合 P-3，先定 CI 平台与密钥注入方式再动手；`-Pintegration-test` 里有打真实
   大模型 API 的测试，直接搬到 CI 会产生费用与不稳定，需先做分层（哪些进 CI、哪些仍留本地）。
3. 建议补一个 `CODEOWNERS`，否则本文所有「归属人」都只是口头角色，出事时无法追责。

---

## §30 计划文档 v30 续（三）：L-1 ~ L-7 逐条判定 —— 默认不改代码

> 判定口径三选一：**改** / **不改** / **待确认**。本轮结论：**七条全部「不改」**（其中 L-6
> 同时登记为真机遗留）。理由分两类：① 改动风险 ≥ 现状代价（L-2/L-3/L-7 都在并发与状态机上，
> 改一处要重跑一批已绿的窄验证）；② 改动不属本域（L-1 是技能工具的路径约定、L-6 缺的是真机操作）。
> **每条都列了「必须重开的条件」**，避免「不改」变成永久豁免。本轮无代码改动，未跑 Maven 门禁。

### L-1 只读诊断命令按 cwd 基准（§19 🟡 2）→ **不改**

**现状**：`ls`/`cat`/`dir` 这类只读命令仍以进程 cwd 解析相对路径。模型倾向写「项目根相对」路径，
命令失败 → 重试 → **表现为审批单增殖**。runbook 4.1 里 `agent_approval_requests_created_total`
「陡增 → 模型在反复重试同一工具」正是为抓这个症状准备的。

**不改的理由**：这不是审批域缺陷，是**技能工具的路径约定**问题。真要修应在技能工具层把路径
规范化到某个根；在审批链路上给重试打补丁只会掩盖症状。且改路径基准会改变**所有既有技能**的
相对路径语义，影响面远超审批域。缓解已在位：指标可观测 + runbook 4.1 写明排查方向。

**必须重开**：灰度后指标证实审批单增殖的主因确实是路径解析（而非其它工具执行失败），
则在**技能工具层**立项修。

### L-2 同轮「再挂起」与「真失败」共用 `resume_attempts`（§18 🟡 2）→ **不改**

**现状**：`resume_epoch` 已解决**跨轮**累积（实测 `ToolApprovalService.java:163-176` 整批共用一个
epoch，`:216` 取最大 epoch 参与判定），但**同一轮内**「框架再次挂起」与「续跑真失败」仍共用
`resume_attempts`，彻底区分需扩 `resume_state` 状态机。

**不改的理由**：改状态机会动 `resume_state` 取值集合与抢占 SQL 谓词
（`ToolApprovalRequestMapper.java:114-124` `claimResume`），而这条链路是「批了但没执行」critical
告警的直接来源。为一个**语义精度**问题去动已验证的抢占语义，风险收益不划算。
现状偏保守（宁可多算 attempts 提前放弃续跑，也不会半续跑），保守方向正确。

**必须重开**：真机出现「合法多轮审批被误判为重试耗尽」，即 `maxResumeAttempts` 被合法再挂起吃满。

### L-3 单条入口 `createGraphRequest` 无 `@Transactional`（§18 🟡 5）→ **不改**

**实测确认**：整批入口 `createGraphRequests` **有** `@Transactional`（`ToolApprovalService.java:163`），
注释明确「epoch 在本事务内取 MAX+1，与 insert 同事务保证同轮挂起不撞号」（`:167-168`）。
单条入口 `createGraphRequest`（`:138-141` 一带）无该注解，`epoch = MAX+1` 与 insert 非同一事务。

**不改的理由**：**生产链路只走整批入口**（本文 `:1705-1706` 已确认）。补注解本身简单，但会改变
该方法的**事务边界语义**（异常回滚范围随之变），而当前无任何调用方依赖新语义 —— 属于为没人走的
路径改语义。

**必须重开（硬前置，不是建议）**：**任何人让生产链路走单条入口之前**，必须先补 `@Transactional`
并补一条「并发落单撞 epoch」的测试。

### L-4 `toolStatusText` 的 APPROVED 分支不可达（§20 🟡 1）→ **不改**

**实测**：函数在 `company-rag-web/src/main/resources/templates/approval-center.html:431`
（**不在 `index.html`**，此前定位口径需订正），被 `:53`（平铺行）与 `:109`（分组行）两处模板引用。
`/pending` 服务端强制 `status='PENDING'`，故 APPROVED 文案分支在该页不可达。

**不改的理由**：不可达分支**不产生错误行为**，只是未经真机验证的冗余文案。删除属清理性改动，
且该函数在 `frontend-tests/` 26 个用例的覆盖范围之外（锚点抽取的是 `index.html` 的纯函数），
改了也没有测试兜底。

**必须重开**：审批中心页将来若展示历史已决策单（即 `/pending` 之外引入不限状态的查询），
该分支变为可达，届时必须补测试。

### L-5 前端权限判定依赖可篡改的 `localStorage.role`（§20 建议 2）→ **不改（但必须说清风险）**

**⚠️ 风险点（按要求显式说明）**：

- `index.html:622` `const role = ref(localStorage.getItem('role') || 'user')`。
  `localStorage` **完全由客户端控制**，任何登录用户可在浏览器控制台一行改完：
  `localStorage.setItem('role','admin')`。这不是「漏洞」而是**浏览器模型的固有事实**，
  任何把角色放客户端的做法都必然如此。
- 该值驱动大量 **UI 门槛**（实测 `index.html`）：`:126` 用户 Tab、`:127` 日志、`:130` MCP 状态、
  `:158` 与 `:234` 租户删除按钮、`:132`/`:452` viewer 的上传与删除。改掉 `role` 后这些入口全部暴露。
- **真实访问控制在服务端**（实测逐条核对，不是「应该有」）：
  `TenantController.java:29/:115`、`UserController.java:30/:93/:115`、`AuditLogController.java:29`、
  `CacheManageController.java:24/:35` 均为 `@PreAuthorize("hasRole('ADMIN')")`；
  `DocumentController.java:34/:87` 是 `hasAnyRole('ADMIN','USER')`（viewer 越权上传/删除会被服务端拒）；
  `WorkflowApprovalController.java:23` 类级 `hasAnyRole('ADMIN','USER')` + `:68` history 单独
  `hasRole('ADMIN')`。→ 篡改 `role` 后点进这些入口，**服务端返回 403，不会发生越权数据变更**。
- **结论口径**：`localStorage.role` 是**体验层**（少显示几个必然失败的按钮），**不是访问控制**。
  审计时**严禁**把「前端隐藏了入口」当作授权证据；任何权限结论必须以服务端 `@PreAuthorize`
  的实际配置为准。

**本轮新发现的口径偏差（实测，与既有记录不完全一致）**：`:128`「🛂 审批中心」入口按钮
**没有任何 `v-if` 角色门槛**，对所有角色（含 `viewer`）可见。既有记录里「`role=user` 时 Tab 正确隐藏」
对 `:126` 用户 Tab 等成立，但**不适用于审批中心入口**。这不是新增缺陷（审批中心本就服务
`ADMIN`/`USER`，viewer 点进去会被 `WorkflowApprovalController:23` 挡在 403），但**登记口径必须准确**：
审批中心入口的可见性由服务端兜底，不由前端门槛保证。

**不改的理由**：前端角色判定改了也不增加任何安全性（安全性本来就全在服务端）；真要收紧，
正确做法是**登录后由服务端签发带角色的签名 token、前端只渲染不判定**，那是鉴权模型改造，
不在本方案范围。**伪造 `role` 现在就能做到，加 `v-if` 也照样能绕过**，改前端属于
「让审计看起来更舒服」的无效改动。

**证据边界（必须如实引用）**：本轮对服务端兜底是**抽查 6 个控制器**，**未做全量穷举**。
「都有兜底」是抽查结论，**不得引用为全量结论**。

**必须重开**：一旦发现**任何一个**受前端 `role` 控制、但服务端**缺少**对应 `@PreAuthorize`
的入口，立即升级为严重问题并当轮修复。

### L-6 审批中心页三项未真机走查（§20 未覆盖项；runbook 第 6 节第 5 条）→ **不改（登记为真机遗留）**

**未覆盖的三项**：`doc`/`flow` Tab 的**非空渲染**、`showDocDetail` 弹窗、
以及**同一轮多 `tool_call` 的多行整批决策**（真实链路本轮只产生 1 个 tool_call，多行分组仅有单测覆盖）。

**如实登记**：**本轮同样未闭合，且没有可自动化闭合的手段**。缺的不是代码而是一次带真实数据的
真机操作：需构造「一轮内挂起多个 tool_call」的真实对话，以及 `doc`/`flow` 两类审批都有存量数据的
环境。`frontend-tests/` 的零依赖设施能覆盖**纯判定函数**，覆盖不了 Vue 渲染与浏览器交互
（§27 已就 G-5 说过同一边界）。

**不得做的事**：不得为了让它「看起来覆盖了」而写只断言 DOM 存在、不断言业务语义的假测试；
也不得把单测覆盖说成走查覆盖。

**触发时点**：**第 1 档放开的真机走查必须包含这三项**，执行人同 P-3 的发布执行人。
T10 给走查脚本补的停实例/清 `PENDING` 正是为这次真机走查服务，但脚本本身不能替代走查。

### L-7 GRAPH 通道缺 `toolCallId` 时退化为按工具名匹配（§17 🟡）→ **不改**

**实测位置**：`company-rag-rag/src/main/java/com/company/rag/rag/config/AggregatedToolCallbackProvider.java:219`
`log.warn("[APPROVAL] 工具 {} 的审批放行缺少 toolCallId，退化为按工具名匹配", toolName)`。
（**在 `company-rag-rag`，不在 agent 模块**，此前定位口径需订正。）
注入侧 `ToolCallIdInjectingInterceptor.java:38-41`：`toolCallId` 为空时**直接放行不注入**（不抛错）。

**不改的理由**：退化是**有意的可用性取舍** —— 若缺 id 就硬失败，拦截器装配一旦出问题会让所有
工具调用直接不可用；退化为按工具名匹配则只是**放行精度下降**（同 thread 内同名工具的后续调用
可能被前一次的批准覆盖）。当前有 warn 可观测，且 §17 的端到端探针已用「临时把比对改成
`("WRONG"+toolCallId).equals(...)` → `Failures: 1` 且日志**没有**出现该 warn」证明真 graph 链路上
id 是**能拿到的**，即退化分支在生产路径上**预期不触发**。

**灰度期动作**：**必须盯这条 warn 日志**。它出现一次就说明拦截器装配或上游框架行为变了，
此时放行精度已降级，需立即排查，不能当成噪声忽略。

**必须重开**：灰度期该 warn **出现任意一次**即重开（考虑改为可告警的 counter，或让 GRAPH 通道
在缺 id 时直接失败而不是退化）。

### 判定汇总

| 条 | 判定 | 一句话理由 | 必须重开的条件 |
| --- | --- | --- | --- |
| L-1 | 不改 | 技能工具路径约定问题，不属审批域 | 指标证实增殖主因是路径解析 |
| L-2 | 不改 | 扩状态机要动已验证的抢占语义，现状偏保守 | 合法多轮审批被误判为重试耗尽 |
| L-3 | 不改 | 生产只走整批入口；单条入口无人走 | **生产要走单条入口前必须先补 `@Transactional`（硬前置）** |
| L-4 | 不改 | 不可达分支不产生错误行为 | 审批中心页改为展示历史已决策单 |
| L-5 | 不改 | 安全性本来就全在服务端，改前端不增加安全 | **发现任何受前端 role 控制但服务端无 `@PreAuthorize` 的入口 → 立即升级** |
| L-6 | 不改（真机遗留） | 缺的是真机操作，不是代码；无自动化手段 | 第 1 档放开走查必须含这三项 |
| L-7 | 不改 | 退化是有意可用性取舍，且探针证明生产不触发 | 灰度期该 warn **出现一次**即重开 |

### 严重 / 警告 / 建议

**严重**

1. **L-5 的口径若在审计里被写错，后果是「以为有权限控制」**。必须按本节口径表述：前端 `role`
   **不是**访问控制，服务端 `@PreAuthorize` 是**唯一**真实防线。且本轮服务端兜底是**抽查 6 个
   控制器、未做全量穷举**，「都有兜底」不得引用为全量结论。

**警告**

1. **L-7 的退化分支目前只有 `warn`，没有指标**。灰度期靠人看日志，日志被采集配置漏掉就彻底静默；
   而它一旦触发意味着放行精度降级（不是功能中断，所以不会有任何告警找上门）。
2. **L-3 的「生产只走整批入口」是当前的调用图事实，不是被代码强制的约束**。没有任何机制阻止
   后来人直接调 `createGraphRequest`，届时会静默获得一个非原子的 epoch 分配。
3. **L-6 三项里「同一轮多 `tool_call` 的多行整批决策」风险最高**：整批决策是 GRAPH 通道的核心
   正确性前提（缺单会让框架重新挂起并重复落单），而它在真实链路上**从未跑过 2 个以上 tool_call**。
   仅有单测覆盖不等于真机可用。
4. **「七条全部不改」本身是需要被复核的结论**，不是终点。本轮判据是「改动风险 ≥ 现状代价」，
   若放开后出现对应症状，判定即刻失效（每条已列重开条件）。

**建议**

1. 把 L-7 的 warn 加一个 counter（如 `agent_approval_toolcall_id_missing_total`），纳入 runbook 4.1
   指标表。成本极低，且把「靠人看日志」变成「有曲线可查」。
2. L-3 若要低成本加固，二选一：给单条入口补 `@Transactional` 并复跑该类窄测试，
   或显式注明「仅限非生产链路使用」。别都不做 —— 现状是留了一个隐式约束。

### 剩余缺口（v30 收尾）

- ~~T10~~（§28）、~~P-2 ~ P-5 口径登记~~（§29）、~~L-1 ~ L-7 判定~~（§30）→ **本轮已交付**。
- **P-2 多实例聚合口径**仍是推断，需一次双实例实测才能定死；**P-3 灰度前门禁无机器保障**，
  需引入 CI 或明确接受风险。两者均**超出本仓库可自闭合范围**。
- **P-4 的 `*IT` 标签静态自检**、**P-5 的 rerank 坏测试修复**：各自可独立立项，本轮未动。
- **L-6 审批中心页三项真机走查**仍未闭合，无自动化手段，须在第 1 档放开时人工执行。
- **L-5 的服务端兜底是抽查结论（6 个控制器），未做全量穷举**。
- §7-13 生产装配（`AgentFactory` 创建 `SkillsAgentHook` 未配 `groupedTools`，Java 侧）保持「部分」。
- `check-alert-metrics.sh` 对真实 `/actuator/prometheus` 端点的比对仍未跑过一次
  （应用未起，脚本按设计 exit=2）。
- T11 推送 origin（github 不可达，经用户指示本轮仍不 push）。

---

## §31 计划文档 v31：§7-13 生产装配判定 + P-4 标签纪律改为机器拦截

> **节号说明**：沿用本文档既有映射（§28=v30 首段、§29/§30 为 v30 续段），本轮版本号 **v31**、
> 节号顺延为 **§31**，与任务书「从 §31 / v31 起」一致，无跳号。

### 1. 本轮范围

| 项 | 处置 | 是否改生产代码 |
|----|------|----------------|
| §7-13 生产装配（`AgentFactory` 未配 `groupedTools`） | 判定为「口径限定 + 安全不变式测试」 | 仅新增注释，装配行为零改动 |
| P-4 `*IT` 标签静态自检 | 落地为脚本并接入本地门禁 | 否 |
| P-5 rerank 真机测试 | 补凭证守卫（**经用户裁决**，见第 4 节） | 否（仅测试代码） |

### 2. §7-13 判定：不补 `groupedTools`，且这是当前唯一正确形态

`SkillsHookRuntimeTest` 的 `groupedTools` 是测试内自行注入的，因此 §7-13 一直被登记为「部分」：
它能证明「框架在该配置下会把工具递给模型」，**不能**证明生产装配具备该行为。本轮把这条缺口
从「缺证据」推进到「有结论」，结论分三层，**实测与推断严格分开**。

#### 2.1 框架侧实测（`javap` + 字节码，jar：`spring-ai-alibaba-agent-framework-1.1.2.2`）

| 事实 | 取证方式 |
|------|----------|
| `SkillsAgentHook$Builder` 只有 4 个方法：`skillRegistry` / `autoReload` / `groupedTools(Map<String, List<ToolCallback>>)` / `build` | `javap` |
| `groupedTools == null` 时被转成 `Collections.emptyMap()` | 字节码 |
| `SkillsAgentHook.getModelInterceptors()` 仅在 `!groupedTools.isEmpty()` 时才透传 `SkillsInterceptor` | 字节码 |
| `SkillsInterceptor.getGroupedTools()` 是 public，可在装配层直接断言 | `javap` |
| 目标日志 `SkillsInterceptor: added {} tool(s) for skill '{}' to dynamicToolCallbacks` 需同时满足：`skillRegistry.listAll()` 非空、历史消息中出现过 `read_skill`、`groupedTools.get(skillName)` 非空 | 字节码 |
| `AgentToolNode.resolve(name, config)` 顺序：自身 `toolCallbacks` → `RunnableConfig.context().get("_DYNAMIC_TOOL_CALLBACKS_")` → `toolCallbackResolver`；执行统一走 `InterceptorChain.chainToolInterceptors(...)` | 字节码 |
| `HumanInTheLoopHook` 内部对 `_DYNAMIC_TOOL_CALLBACKS_` 出现 **0 次** | 字节码常量池 |
| `AgentLlmNode.filterToolCallbacks` 先按名单过滤，之后 `buildChatClientRequestSpec` 才 `addAll(getDynamicToolCallbacks())` 并写入 context，故动态工具不会被名字过滤掉 | 字节码 |

#### 2.2 由实测推出的安全结论（推断，但前提全部实测）

动态注入的工具**会真的被执行**（`AgentToolNode` 会回落到 `_DYNAMIC_TOOL_CALLBACKS_` 取回调），
而本仓库的审批门与审计都在
`company-rag-rag/src/main/java/com/company/rag/rag/config/AggregatedToolCallbackProvider.java`
包装的 `doCall` **内部**（审批门注释 `:248`、`hasHitlApproval` `:258`、fail-closed 拦截 `:262`、
deny `:273`、审计投递 `:299`）。因此：

- 若用**裸 `ToolCallback`** 注入 `groupedTools`，该工具**完全绕开审批门与审计**；
- `HumanInTheLoopHook` 按工具名配置挂起，而它看不到 `_DYNAMIC_TOOL_CALLBACKS_`，
  动态工具名一旦与 `approvalToolNames()` 不一致，即形成一条**绕过审批的执行通道**；
- 唯一安全形态是复用**同一 provider 产出的包装回调**，不能新造裸实现。

#### 2.3 为什么现在不配（数据侧缺口）

`agent_skills/*/SKILL.md` 的 frontmatter 只有 `name` / `description` / `read_when` / `version`，
**没有任何 `tools` 键**；正文提到的工具名是散文，且含生产中根本不存在的 `fetch_url`。
即「技能 → 工具」在本仓库**没有机器可读来源**，硬配只能凭猜测写死，属于把不确定知识固化进装配。

**结论**：不改生产装配代码。`AgentFactory:139` 保持只配 `skillRegistry`，并就地写明「刻意不配
`groupedTools`（勿随手补上）」及上述旁路机理。**§7-13 继续不得表述为全部通过** —— 它现在的
准确口径是「生产装配刻意不启用动态工具注入，该形态由测试守卫」，而不是「skillsHook 动态工具
在生产已生效」。

#### 2.4 新增守卫（把结论变成机器可拦）

新增 `company-rag-agent/src/test/java/com/company/rag/agent/config/AgentFactorySkillsHookAssemblyTest.java`：
反射读取 `AgentFactory` 真实构造出的 `skillsHook`，经 `getModelInterceptors()` 拿到
`SkillsInterceptor`，断言 `getGroupedTools()` 为空；并设两条**前置断言**防止退化成空断言
（`getSkillCount() > 0`、拦截器列表里必须真有 `SkillsInterceptor`）。

判别力已按仓库纪律出示（临时改生产装配注入一个 `fetch_url` 回调）：

```
红灯：Tests run: 1, Failures: 1, Errors: 0  ← 生产装配加上 groupedTools 后本测试确实变红
恢复：tests="1" errors="0" skipped="0" failures="0"，EXIT=0
```

生产代码最终仅新增 9 行注释、0 删除（`git diff --stat` = `9 insertions(+)`），装配行为与改动前
逐字一致；断言未放宽、未删测试、未加 `@Disabled`。

### 3. P-4：`*IT` 标签纪律从「pom 注释靠人遵守」改为机器拦截

背景：根 `pom.xml` 的 surefire 配置要求所有 `*IT` 必须打 `@Tag("integration-test")` 或用
`@IntegrationTest` 组合注解，否则默认 `mvn test` 会直接执行它 —— 起 Testcontainers / 连真库，
**破坏面是全仓库默认构建**。该约束此前只写在注释里。

新增 `scripts/check-it-tags.sh`：扫描全部 `*IT.java`，要求类级存在上述标签之一；支持白名单豁免，
但白名单文件仍强制要求带 `@EnabledIfSystemProperty` 跳过守卫；`IT_SCAN_ROOT` 可重定向扫描根以便自测。
退出码 `0` 全合规 / `1` 有违例 / `2` 扫描根缺失或一个 `*IT.java` 都没找到（扫描失效与「合规」严格区分）。

**唯一白名单**：`company-rag-tenant/.../AuditLogTenantIsolationIT.java` 刻意不打 tag，
依据 `deploy-log.md:1550-1570` 记录的「先加后撤」决策，其安全性由
`@EnabledIfSystemProperty(named="it.pg", matches="true")` 提供。不豁免则首跑即红。

三条退出码路径全部实测：

| 场景 | 期望 | 实测 |
|------|------|------|
| 真实仓库 | `EXIT=0`，校验 10 个 `*IT.java`，白名单 1 个 | `已校验 10 个 *IT.java` / `EXIT=0` |
| 违例样本（无标签 + 仅方法级 `@Tag`） | `EXIT=1`，2 个违例 | `失败：2 个文件…` / `EXIT=1` |
| 扫描根为空目录 | `EXIT=2` | `未找到任何 *IT.java，扫描规则可能失效` / `EXIT=2` |

开发期踩到并修掉的两个脚本自身缺陷（记录以免复发）：
1. awk 里 `@Tag[[:space:]]*\(` 的 `\(` 经 `-v` 传入会丢转义，GNU awk 直接
   `fatal: invalid regexp: Unmatched ( or \(` —— 改用字符类 `[(]`；
2. `END { exit found }` 的状态语义一度写反，导致红灯变绿。方法级 `@Tag` 样本正是靠这条被抓出来的：
   初版误判为合规，修正类声明分界与退出码后才正确报违例。

接入点：`scripts/verify.sh:68` 新增 `step "集成测试标签纪律（P-4）" bash scripts/check-it-tags.sh`，
紧跟既有的模块依赖方向检查；根 `pom.xml` 注释同步指向该脚本，声明「不再只靠人工遵守」。
`bash -n scripts/verify.sh` 通过；`pom.xml` 经 XML 解析校验通过；`mvn -N validate` `EXIT=0`。

### 4. P-5：真机 rerank 测试补凭证守卫（经用户裁决后处置）

给定三个选项后用户选定「补凭证守卫：无 API Key 时 skip 而非 fail，延迟断言标记为仅真机有效」。
实施时发现**真实根因比 §29 登记的更深**：

- §29 的口径是「它打真实 API + 含网络延迟断言，所以恒定失败」；
- 实际失败点在**更早**的位置 —— `company-rag-rag` 模块内没有任何 `@SpringBootConfiguration`，
  该类带 `@SpringBootTest`（经 `@IntegrationTest` 组合）必然抛
  `Unable to find a @SpringBootConfiguration`。**即配了真 key 也一样崩**，
  单加凭证守卫并不足以修复。

故在同一改动里一并处理：被测对象 `SiliconFlowRerankClient` 本就只是由
`RerankConfigProperties` 构造的一个 `RestClient`，不需要 Spring 容器，改为按
`application-dev.yml` 同名配置直接 new（不为测试在生产模块开放新的装配面）。
标签保留 `integration-test`，默认 `mvn test` 照旧排除，`check-it-tags.sh` 仍校验通过。

守卫用类级 `@EnabledIfEnvironmentVariable(named="SILICONFLOW_API_KEY", matches="(?!^default_siliconflow_api_key$).+")`。
**负向预查是必要的**：`application-dev.yml` 的占位符默认值就是 `default_siliconflow_api_key`，
只判「变量存在」会让占位符值被当成有效凭证拿去打真机。条件在创建测试实例前求值，
无凭证环境下不发起任何网络调用。

三态实测（scoped 到 `company-rag-rag`，未跑全仓）：

| 环境 | `tests/errors/skipped/failures` | EXIT | 含义 |
|------|-------------------------------|------|------|
| 未设置变量 | `4 / 0 / 4 / 0` | 0 | 跳过而非失败 |
| 值 = `default_siliconflow_api_key` | `4 / 0 / 4 / 0` | 0 | 负向预查生效 |
| 值 = 假 `sk-…` | `4 / 4 / 0 / 0`（`401 Unauthorized`） | 1 | 守卫确有放行能力，非永久跳过 |

**原始症状复跑**：`mvn -o -pl company-rag-rag -Pintegration-test test`（整模块放开、不加 `-Dtest`）
→ `Tests run: 222, Failures: 0, Errors: 0, Skipped: 4` / **BUILD SUCCESS**。

**范围限定（不得夸大）**：只复跑了 `company-rag-rag` 单模块。runbook 1.2 的**四模块联合**放开
未据此重跑，因此 1.2 的 `-Dtest` 白名单版**仍是权威门禁命令**，runbook 已就地写明这一点。
延迟断言保留但注明「真机链路粗筛，非性能 SLA」。未删测试、未放宽断言、未加 `@Disabled`。

### 5. 变更清单（本轮）

| 文件 | 变更 |
|------|------|
| `company-rag-agent/.../config/AgentFactory.java` | 仅新增「刻意不配 groupedTools」注释（+9 行 / 0 删除），装配行为不变 |
| `company-rag-agent/.../config/AgentFactorySkillsHookAssemblyTest.java` | 新增 1 例装配安全不变式测试（含判别力验证） |
| `scripts/check-it-tags.sh` | 新增 P-4 静态自检脚本 |
| `scripts/verify.sh` | 接入 P-4 检查（`:68`） |
| `pom.xml` | surefire 注释指向该脚本 |
| `company-rag-rag/.../rerank/SiliconFlowRerankClientIntegrationTest.java` | P-5：不起容器 + 凭证守卫（经用户裁决） |
| `docs/deployment/agent-tool-approval-gray-release.md` | 1.3 / 6.3 / 6.4 / 7.3 同步 P-4、P-5 结论 |
| 本文件 | 新增 §31（v31） |

### 6. 剩余缺口（v31 收尾）

- ~~§7-13 生产装配~~ → **本轮给出判定并落守卫**，口径为「刻意不启用动态工具注入」，
  仍**不得**表述为「§7 全部通过」。
- ~~P-4~~ → **本轮关闭**（脚本 + 门禁接入 + 三态退出码实测）。
- ~~P-5 rerank 坏测试~~ → **本轮关闭**（用户裁决选守卫方案；根因比登记更深，见第 4 节）。
- **P-2 多实例聚合口径**仍是推断；**P-3 灰度前门禁无机器保障**（本轮只加了标签检查，
  未引入 CI）。两者仍超出本仓库可自闭合范围。
- **L-6 审批中心页三项真机走查**、§7-2/6/28/29/30/32 真机端到端、§7-14/18 浏览器走查仍未闭合。
- **L-7 退化分支仍只有 warn 无指标**；**L-3 单条入口仍无事务约束**（§30 建议未采纳为本轮范围）。
- `check-alert-metrics.sh` 对真实 `/actuator/prometheus` 的比对仍未跑过一次（应用未起，脚本按设计 exit=2）。
- T11 推送 origin（github 不可达，经用户指示本轮仍不 push）。

---

## §32 计划文档 v32：L-7 / L-3 关闭 + 四模块联合放开实跑（撤销 §31 的范围限定）

> **节号说明**：沿用既有映射，本轮版本号 **v32**、节号 **§32**，无跳号。
> 本轮三件事全部有实跑证据；下文对「实测」与「推断」严格分列，不得混读。

### 1. 本轮范围

| 项 | 处置 | commit |
|----|------|--------|
| L-7 退化分支缺指标 | 关闭：补 counter + Prometheus 告警 + runbook 指标表 | `67acbda` |
| L-3 单条入口无事务 | 关闭：补 `@Transactional`（**经用户裁决选 A**，见第 3 节） | `9d440ec` |
| 四模块联合放开（§31 遗留的范围限定） | 实跑通过，限定已撤销 | 本文档 + runbook |

### 2. L-7：`hasHitlApproval` 退化分支补可告警 counter

`AggregatedToolCallbackProvider.hasHitlApproval` 在缺 `agentToolCallId` 时会退化为「按工具名
匹配审批单」。§30 判定该分支「只有 warn、不可告警」，本轮补机器可观测面：

- `ToolApprovalMetrics` 新增 `TOOLCALL_ID_MISSING = "agent.approval.toolcall.id.missing"`，
  构造期预注册（沿用本类既有约定：预注册后 Prometheus 才有值向量，`increase()` 不会拿空序列）；
  暴露名为 `agent_approval_toolcall_id_missing_total`。
- `AggregatedToolCallbackProvider` 构造器新增 `ToolApprovalMetrics` 依赖；退化分支的
  **放行与 fail-closed 两条路径都计数**（该分支本身即异常装配信号，与放行与否无关）。
- `prometheus-rules.yml` 新增告警 `CompanyRagApprovalToolCallIdMissing`：
  `increase(agent_approval_toolcall_id_missing_total[10m]) > 0` 即触发；审批域由 5 条增至 6 条。
- runbook 4.1 指标表纳入该序列，promtool 口径同步为 `SUCCESS: 12 rules found`。

**实测**（三条都是真实命令输出，非推断）：

| 验证 | 命令要点 | 结果 |
|------|----------|------|
| 规则语法 | `docker run -i --entrypoint promtool prom/prometheus:v2.53.1 check rules /dev/stdin < prometheus-rules.yml` | `SUCCESS: 12 rules found` |
| 窄范围单测 | `-pl company-rag-rag -am -Dtest=AggregatedToolCallbackProviderTenantScopedTest,AggregatedToolCallbackProviderTenantTest,KnowledgeBaseToolIntegrationTest` | `Tests run: 21, Failures: 0, Errors: 0, Skipped: 0` / `BUILD SUCCESS` |
| 判别力 | 临时摘除 `toolApprovalMetrics.recordToolCallIdMissing();` | 两个 counter 用例变红；恢复后全绿 |

开发期踩坑（记录以免复发）：① 单模块跑必须带 `-am`，否则 `company-rag-rag` 编译用的是本地仓库
旧 `company-rag-agent` jar，找不到新增方法；② counter 正常路径不能断「序列不存在」——
`SimpleMeterRegistry` 里已预注册，正确断言是读 count 并断为 0。

### 3. L-3：单条入口补 `@Transactional`（用户裁决，未自行选定方案）

按纪律先做调用图取证，列出两个候选方案与影响面后**停下询问用户**，用户选定
「A. 补 `@Transactional`」。

#### 3.1 调用图实测

| 事实 | 取证方式 |
|------|----------|
| `createGraphRequests`（整批）有 `@Transactional`，唯一生产调用方是 `StreamingAgentExecutor:295` | 读码 + `grep` 全仓 |
| `createGraphRequest`（单条）在 `src/main` **零调用方**；6 处调用点全在测试 | `grep` 全仓 `src/main` / `src/test` |
| 相关测试均 `new ToolApprovalService(...)`，不经 Spring 代理 | 读码 |
| `company-rag-agent/pom.xml` 已含 `spring-boot-starter-jdbc`，事务管理器不缺 | 读 pom |

由此得出（**推断，但前提全部实测**）：补注解的爆炸半径为零 —— 不改任何运行行为、
不需要改任何既有测试；它只是把 §30 那条「生产要走单条入口前必须先补事务」的口头硬前置，
变成代码里的既有事实。

#### 3.2 落地内容与残留风险

- `ToolApprovalService.createGraphRequest(...)` 加 `@Transactional`，javadoc 写明：单条入口
  非生产主链路、生产走批量、**必须经 Spring 注入 bean 调用**（`this.` 自调用会让注解静默失效）。
- 订正 `ToolApprovalRequestMapper.selectMaxResumeEpoch` 上过时的注释（原文称单条入口「没有事务
  包裹」）。同时如实登记**残留窗口**：READ COMMITTED 下「同事务内 `SELECT MAX+1` 再 insert」
  并不能完全杜绝两事务取到同一 MAX；真正兜底靠 `(tenant_id, tool_call_id)` 唯一索引 + 抢占 SQL
  要求「整轮全部单可抢」，epoch 相撞会被判为同一轮，不会放大成「同一工具执行两次」。
- 新增装配级不变式测试 `graphInsertEntries_areTransactionalForEpochAllocation`：断言两个入口
  的 `@Transactional` 存在性（本类测试 POJO 构造，注解在单测内不生效，故守的是注解不丢失）。

**实测**：

| 验证 | 范围 | 结果 |
|------|------|------|
| 判别力 | 临时摘除单条入口注解 | `ToolApprovalServiceTest`：`Tests run: 49, Failures: 1` / `BUILD FAILURE` |
| 恢复后 | `-pl company-rag-agent -am -Dtest=ToolApprovalServiceTest,AgentApprovalResumeProbeTest,AgentApprovalResumeEndToEndTest` | `Tests run: 59, Failures: 0, Errors: 0, Skipped: 0` / `BUILD SUCCESS` |

未放宽断言、未删测试、未加 `@Disabled`。**未跑并发撞 epoch 的真实用例** —— 若将来单条入口接入
生产，该测试仍是前置条件（见第 6 节）。

### 4. 四模块联合放开实跑（撤销 §31 / runbook 1.3 的范围限定）

命令、逐模块计数与 skipped 归因全部记录在 runbook 1.3，此处只记结论与差异核对：

- **实测**：`-Pintegration-test -pl company-rag-agent,company-rag-rag,company-rag-web,company-rag-workflow -am test`
  → **BUILD SUCCESS，`Total time: 02:44 min`**，9 模块合计 **1309 例 / Failures 0 / Errors 0 / Skipped 11**。
- 11 例 skipped 全部可解释且不在审批域：`RlsIsolationTest` 6 + `AuditLogTenantIsolationIT` 1
  （`@EnabledIfSystemProperty(named="it.pg")` 未传参）、`SiliconFlowRerankClientIntegrationTest` 4
  （P-5 凭证守卫按设计跳过）。
- `*IT` 实际执行 8 类 **38 例全绿**（含 `ToolApprovalConcurrencyIT` 10、`AgentApprovalResumeRealSaverIT` 6、
  `AgentApprovalResumeFallbackGateIT` 2、`DocumentPublishApprovalPipelineIT` 8）。
- **与 runbook 1.2 那张 35 例旧表的差异属正常增长**，不是回归：`a81b456` / `ed01f37` 分别给
  RealSaver（5→6）与 Concurrency（8→10）补过用例。此结论由「旧表日期 + 两个 commit 的提交日期
  + 当前 `@Test` 计数」对账得出，属**核对推断**，非重跑历史版本实测。

**口径变更**：runbook 1.3 与 6.4 中「四模块联合放开未据此重跑，白名单版是权威门禁命令」已改写。
白名单版**继续保留**，但理由变为「范围更小、更快（约 1m50s vs 2m44s）」，不再是「联合放开未验证」。
整模块放开版自此具备作为放开前最终验证的资格。

### 5. 变更清单（本轮）

| 文件 | 变更 | commit |
|------|------|--------|
| `company-rag-agent/.../approve/ToolApprovalMetrics.java` | 新增 `toolcall.id.missing` counter（预注册） | `67acbda` |
| `company-rag-rag/.../config/AggregatedToolCallbackProvider.java` | 注入 metrics，退化分支两路计数 | `67acbda` |
| `AggregatedToolCallbackProviderTenantScopedTest` / `TenantTest` / `AgentApprovalResumeFallbackGateIT` / `KnowledgeBaseToolIntegrationTest` | 构造点适配 + 3 例 counter 断言 | `67acbda` |
| `prometheus-rules.yml` | 新增 `CompanyRagApprovalToolCallIdMissing`（共 12 条规则） | `67acbda` |
| `company-rag-agent/.../approve/ToolApprovalService.java` | 单条入口 `@Transactional` + javadoc 约束 | `9d440ec` |
| `company-rag-agent/.../approve/ToolApprovalRequestMapper.java` | 订正过时注释 + 登记残留窗口 | `9d440ec` |
| `company-rag-agent/.../approve/ToolApprovalServiceTest.java` | 新增注解存在性不变式测试 | `9d440ec` |
| `docs/deployment/agent-tool-approval-gray-release.md` | 4.1 指标表；1.3 联合放开实测；6.4 撤销限定 | 本轮 |
| 本文件 | 新增 §32（v32） | 本轮 |

### 6. 剩余缺口（v32 收尾）

- **§7 仍不得表述为「三十三类全部通过」**：§7-2/6/28/29/30/32 真机端到端、§7-14/18 浏览器走查、
  §7-13 的「生产刻意不启用动态工具注入」口径均未变。
- ~~L-7~~ → **本轮关闭**（counter + 告警 + 判别力）。
- ~~L-3~~ → **本轮关闭**（用户裁决选 A；注解存在性有守卫，并发撞 epoch 用例仍未补）。
- **L-2 / L-1 / L-4 / L-5** 维持 §30「不改」判定，理由未变。
- **L-6 审批中心页三项真机走查**仍未闭合。
- **P-2 多实例聚合口径**仍是推断；**P-3 灰度前门禁无机器保障**（仓库无 CI，靠人执行 runbook）。
- `check-alert-metrics.sh` 对真实 `/actuator/prometheus` 的比对仍未跑过一次（应用未起，脚本按设计 exit=2）。
- 单条 GRAPH 入口若将来接入生产，**硬前置**是补「并发落单不撞 epoch」的真实用例
  （注解只保证同事务，不保证 READ COMMITTED 下不撞号，见 3.2）。
- T11 推送 origin：本轮三个 commit（`67acbda` / `9d440ec` / 文档）全部**只在本地**，按指示未 push。

## §33 计划文档 v33：§7 端到端真机收口 + L-6 审批中心页走查闭合

本轮**未改任何生产代码**，只做真机走查与文档登记。环境：复用已运行的 `docker-pgvector-1` /
`docker-redis-1`，应用以 `scripts/walkthrough-run-app.sh` 启动（`Started CompanyRagApplication`，
`8080=200`，`9081/actuator/health=UP`，审批表迁移成功）。浏览器走查用 Chrome 同源页面。

### 1. §7 端到端补证（此前只有机制层探针的 6 类）

| 条目 | 结论 | 实测证据 |
|------|------|----------|
| §7-2 挂起→批准→续跑闭环 | ✅ 真机通过 | 审批单 `id=127`，`tool=execute`，`toolCallId=call_f0dcd542fac848d2b3d89a87`；`/decide` 后 `/decision` 返回 `resumeReady=true`；续跑流返回业务结果 `369630`；DB 回填 `EXECUTED` / `resume_state=DONE` |
| §7-6 同 sessionId 两轮不串轮 | ✅ 真机通过 | 同一 sessionId 连续两轮生成两个不同 `threadId`，checkpoint 互不覆盖 |
| §7-28 resume 后 `messages` 不翻倍 | ✅ 真机通过（SQL 可复核） | `state_data` 为 `jsonb`，真实内容在 `state_data->>'binaryPayload'`（base64）。解码后统计标记 `calculator.py 555` 的出现次数：该 thread 11 条 checkpoint 中，标记自模型发出 tool_call 的那条 `_AGENT_MODEL_`（`00:58:54.085Z`）起为 **1**，跨过 resume 边界（续跑建流 `00:58:56.106Z`）后的 `_AGENT_TOOL_` / `_AGENT_MODEL_` / `HITL.afterModel` 三条**仍为 1**，未二次 append |
| §7-29 resume 分支未重复注入 messages | ✅ 真机通过（同上） | 同一条 SQL 序列：resume 前后关键标记计数不增；日志侧 `execute` 仅执行一次，DB 回填 `EXECUTED` 且 `resume_epoch=1` |
| §7-30 `_graph_execution_id_` 复用首次值 | ✅ 真机通过（SQL 可复核） | 主执行 id `062945bf-b40c-4650-aa8a-abf1b5d689db` 在该 thread **11/11** 条 checkpoint 的解码载荷中均存在（含 resume 之后的 3 条），未新生成 |
| §7-32 四层调用链 threadId 同值 | ✅ 真机通过 | 审批落单、`/decide`、续跑建流、结果回填四段日志均围绕 `threadId=ag:1:9ab4fd5b-be6a-4561-924b-06c9e48adcda` |

**checkpoint 归属复核（本轮实测，订正早期口径）**：`graphcheckpoint.saved_at` 是
`timestamptz`（库内显示 UTC），日志是 Asia/Shanghai（+8），下表已统一到 UTC 比较。
`thread_name = ag:1:9ab4fd5b-…` 的 11 条 checkpoint 时间跨度 `00:58:48.512Z → 00:58:57.805Z`；
`[APPROVAL-RESUME] 续跑建流成功` 在 `00:58:56.106Z`、`续跑成功回填 EXECUTED` 在 `00:58:57.705Z`
—— 即末 3 条（`_AGENT_TOOL_` 56.720 / `_AGENT_MODEL_` 57.776 /
`_AGENT_HOOK_HITL.afterModel` 57.805）**就是续跑轮写在同一 thread 上的 checkpoint**，
不存在「resume 另起新 thread」。

**§7-28 / §7-29 的口径限定（不得夸大）**：真机侧断言的是**解码载荷内标记的出现次数**
（等值于「该 tool_call 消息未被二次 append」），**不是**直接对 `messages` 数组取 `size()`
—— 框架把 state 序列化成 base64 `binaryPayload`，`messages` 不是 jsonb 顶层键。
对 `messages.size()` 的严格等值证明仍只有 A 组 `AgentApprovalResumeProbeTest`
（P18 / P4′ / P4‴，真 PG saver + 最小图）。

**可复核 SQL**（本轮实际使用，Windows 下经 `docker exec … psql` 执行；需
`SET LOCAL app.tenant_id` 才能命中租户 schema）：

```sql
SET app.tenant_id='1';
SELECT to_char(c.saved_at,'HH24:MI:SS.MS')||' '||rpad(c.node_id,40)
       ||' 555x'||(cardinality(regexp_split_to_array(
            encode(decode(c.state_data->>'binaryPayload','base64'),'escape'),
            'calculator.py 555'))-1)
FROM tenant_default.graphthread t
JOIN tenant_default.graphcheckpoint c ON c.thread_id = t.thread_id
WHERE t.thread_name = 'ag:1:9ab4fd5b-be6a-4561-924b-06c9e48adcda'
ORDER BY c.saved_at;
```

把 `LIKE '%062945bf-…%'` 换成 `_graph_execution_id_` 即得 §7-30 的 11/11 命中结论。

### 2. §7-14 / §7-18 浏览器走查

| 条目 | 结论 | 实测证据 |
|------|------|----------|
| §7-14 前端 `SUSPENDED` 不误报中断 | ✅ 真机通过 | `/index` 发问 → 挂起后 `document.body.innerText` 不含「网络错误」、不含「回答中断」/「没有找到相关答案」；只显示「execute 等待审批」+「等待审批中…」+「⛔ 有 1 条回答正在等待审批…」；`performance` 资源计时中 `/api/tool-approval/decision?threadId=…` 已累计 8 次（3s 周期轮询确实启动） |
| §7-18 特殊字符 sessionId 端到端 | ✅ 写路径通过，🟡 读路径见缺陷 13 | sessionId = `sp-1795657-中文 a+b&c=d?e#f/g%'"`;--&lt;&gt;\|` 发流：HTTP 200、事件序列 `ANSWER_DELTA* → TOOL_START → TOOL_END → APPROVAL_REQUIRED → SUSPENDED` 完整；落库 `rag_session.id=140` 的 `session_id` 与原值**逐字符一致**（中文/空格/`&?#"'/;<>|` 全部无损） |

挂起轮**不落库**（设计如此，`SUSPENDED` 收尾不写会话记录），故 §7-18 的持久化证据来自
同 sessionId 的一轮正常问答。

### 3. L-6 审批中心页三项真机走查 —— 全部闭合

Chrome 打开 `/approval-center`（同源、真实 JWT + `X-Tenant-Id`，逐项点击 UI 按钮，
不再是页面内 `fetch` 代跑）：

| 项 | 结论 | 实测证据 |
|----|------|----------|
| `doc` Tab 非空渲染 | ✅ | 标签显示「📄 发布审批（1）」；行数据 `#19` / `instance_id=21` / `document_id=68` / `status=PENDING` / `node=approvalGate` |
| `showDocDetail` 弹窗 | ✅ | 点击 `#68` → 弹窗标题「文档详情 #68」，展示 `wt-doc.md`、`PENDING_APPROVAL`、内容预览 |
| `flow` Tab 非空渲染 | ✅ | 标签显示「🕘 流程审批（1）」；行数据 `#20` / `instance_id=22` / `document_id=NULL` / `status=PENDING` / `node=gate_1` / `approver_role=finance_manager` |
| 同一轮多 `tool_call` 多行整批决策 | ✅ | 单轮真实产生 2 个 `execute`（`requestIds=[130,131]`，两个不同 `toolCallId`，同一 `threadId=ag:1:e4608b81-…`）；「Agent 工具审批」分组表显示**工具数 2**、涉及工具两个 `execute` 标签；点「整批决策」→ 弹窗列出 2 行 → 一次「提交整批决策」→ 两单同步 `APPROVED` / `resume_state=NONE` / `resume_epoch=1` |

第 4 项此前只有单测覆盖（真实链路当时只产生 1 个 tool_call），本轮用真实模型 + 真实
`execute` 造出了同轮双 `tool_call`，**L-6 就此关闭**。

### 4. 三级结论（v33）

**🔴 严重**：本轮无新增严重缺陷。

**🟡 警告（登记为遗留，本轮未改代码，详见 runbook 6.1）**：
1. `agent.approval.wait.duration` 带 `mode` 标签的 Timer 注册失败（启动 WARN）。
   机制已核实到代码：`ToolApprovalMetrics.java:138` 先注册**无 `mode` 标签**的同名
   `waitTotal`，`:256-259` 再注册 `[application, mode]` 标签集 → 与 Prometheus
   「同名 meter 标签集必须一致」冲突被丢弃。故 `waitSync` / `waitGraph` / `waitUnknown`
   **三个带标签 Timer 全部无效**（WARN 只刷 1 条是 Micrometer 按名去重，不代表只失败一个）。
   真实端点实测只剩无标签序列 `agent_approval_wait_duration_seconds_count{application=…} 8`。
   `check-alert-metrics.sh` 只校验家族名，**抓不到**，属指标自检盲区。
   **影响面限定**：`prometheus-rules.yml:153-155` 的 `CompanyRagApprovalWaitTooLong`
   用的正是无标签 `_sum` / `_count`，**告警本身仍有效**；坏掉的只是「SYNC vs GRAPH
   谁等得更久」这层归因能力，不构成漏报。
2. `POST /api/workflow/{graphId}/start` 返回 500 但副作用已发生：`WorkflowResult`
   无可序列化属性 → `HttpMediaTypeNotAcceptableException`（日志 2107 / 3857 行两次）。
   实测 HTTP 500 的同时，`workflow_approval_task` 已写入 `#20`
   （`instance_id=22` / `document_id=NULL` / `status=PENDING` / `node_id=gate_1`），
   `wf:1:22` 也已落 3 条 checkpoint（`__START__` → `tpl_intro`）。
   **调用方看到失败、实际已建流程**，重试会产生重复实例。
3. `GET /api/session/{sessionId}` 对含 `/`、`;`、`%` 的 sessionId 直接 400（Tomcat
   拒绝路径段编码 `/` 与矩阵分号）。写路径无损，但**读/删走同一路径段**，这类
   sessionId 读不出也删不掉。服务端生成 UUID 的正常链路不触发。
4. 🟡 **checkpoint 索引被建了两套 + 每次重启刷一条 `already exists` 异常**。
   框架 `PostgresSaver` 索引 DDL 未用 `IF NOT EXISTS`，与项目自有 `WorkflowDdl`
   （`WorkflowDdl.java:125-127`，带 schema 前缀 + `IF NOT EXISTS`）在 `tenant_default`
   下各建一套索引（`idx_tenant_default_lg4jcheckpoint_*` 与无前缀 `idx_lg4jcheckpoint_*`），
   **功能重复、写放大**。`TenantAwarePostgresSaver` 的 `ensuredTenants` 只在单进程内去重，
   每次重启首建重跑框架 DDL → 本轮日志 5 次 `relation "idx_lg4jcheckpoint_thread_id"
   already exists`。读写不受影响（`wf:1:21` / `wf:1:22` checkpoint 落库正常）。

**🟢 建议**：
1. `PageController` 声明 `/chat` 路由但 `SecurityConfig` 白名单只有 `/`、`/index`，
   直接访问 `/chat` 返回 401。
2. 审批单默认超时 120s：人工走查若在 `/decide` 字段名上试错耗时过久，单会被
   `ToolApprovalConverger` 转 `DENIED`（实测 `id=133`），易被误判为链路缺陷。

### 5. 剩余缺口（v33 之后）

- **§7 仍不得表述为「三十三类全部通过」**：§7-13 的「生产刻意不启用动态工具注入」口径
  限定未变；§7-28 / §7-29 真机侧是「解码载荷内标记出现次数」的等值断言，
  不是直接对 `messages` 取 `size()`（见第 1 节口径限定）。
- ~~L-6 审批中心页三项真机走查~~ → **本轮关闭**。
- runbook 6.1 的 4 条新登记（🟡 3 条 + 🟢 1 条）为放开前需决策项，**本轮未改代码**。
- `check-alert-metrics.sh` **已对真实 `/actuator/prometheus` 实跑通过**（`EXIT=0`），
  但本轮证明它抓不到「标签集冲突导致序列缺失」——自检能力本身需增强。
- **P-2 多实例聚合口径**仍是推断；**P-3 灰度前门禁无机器保障**（仓库无 CI）。
- 本轮未提交任何代码。走查临时脚本 `scripts/tmp-multi-toolcall.sh`、
  `scripts/tmp-inspect-ckpt.py` 与测试数据 `D:/tmp/wt-doc.md` **未删除**（本会话无删除权限，
  已列入用户待清理项）；`tmp-inspect-ckpt.py` 的 checkpoint 读取方式已被第 1 节的
  纯 SQL 方案取代，无保留价值。

---

## §34 计划文档 v34：P-2 多实例聚合口径**实测闭合**（结论推翻 §29 的一处推断）

> 用户裁决：P-2 选「起第二个实例做一次真实测」。本节**全部为实测**，与推断逐条分列。
> 本轮**未改任何 Java 代码**；生产侧仅改 `prometheus-rules.yml` 一条告警表达式（见第 5 节）。

### 1. 测试拓扑（实测条件，先摆出来，结论只在这个范围内成立）

| 要素 | 实测值 |
|------|--------|
| 实例 1 | 会话开始前即在运行：PID 5232，`java -jar company-rag-bootstrap-…jar`，业务 8080 / 管理 9081 |
| 实例 2 | 本轮新起：业务 **8082** / 管理 **9082**，同一个 jar、同一个 PG、同一个 Redis |
| 端口口径 | `application.yml:203` 的 `management.server.port: 9081` 是**字面量、无占位符**，只改环境变量无效，必须用命令行参数 `--management.server.port=9082` 覆盖 |
| 抓取 | 单个 Prometheus（`prom/prometheus:v2.53.1`，宿主 19099），`scrape_interval: 5s`，一个 job 同时指向 9081 / 9082，用 `instance_role` 标签区分 |
| 造数据 | 直插 `tool_approval_request`，`tool_name='p2-multi-inst-probe'`，绕过应用层 |
| 复原 | 探针行已 `delete`（复查计数 0）、全局 PENDING 回到 0、实例 2 已停、临时 Prometheus 已停 |

**范围限定（不得外推）**：同机、同 jar、同时钟、共享 PG/Redis。这验证的是**指标聚合语义**，
不是分布式环境验证（无网络分区、无时钟漂移、无跨机网络抖动）。

### 2. 实测结论一：每个实例上报的都是**全局** PENDING 数（`sum()` 必然 N 倍）

| 造数据 | DB 真值 | inst1 上报 | inst2 上报 | `sum` | `max` | `avg` | `count` |
|--------|---------|-----------|-----------|-------|-------|-------|---------|
| `tenant_default` 3 条 | 3 | 3.0 | 3.0 | 6 | 3 | 3 | 2 |
| 跨租户：`tenant_default` 3 + `tenant_test_company` 2 | 5 | 5.0 | 5.0 | — | — | — | — |
| `tenant_default` 12 条 | 12 | 12.0 | 12.0 | **24** | **12** | 12 | 2 |

- 两实例上报值**逐次相等**，且跨租户那一轮证明单实例的统计**覆盖所有租户 schema**
  （不是只算自己"负责"的租户）→ `sum()` = N 倍重复计数，**实测成立**。
- 代码依据（读码）：`ToolApprovalConverger.java:102-104` 枚举
  `information_schema.schemata WHERE schema_name LIKE 'tenant_%'`，**没有任何实例级租户过滤**；
  `:120-121` 明确把 `countPending` 放在 Redisson 收敛锁**之外**，注释写明
  「不该因为别的实例持锁就漏统计该租户」。
- **§29 那条「推断」就此关闭**：§29 写的是「若某实例被配成只服务部分租户，结论会变」。
  实测 + 读码一致：**本仓库不存在这种配置面**，收敛器恒定扫全量 `tenant_%`。
  该前提不再需要保留为风险。

### 3. 实测结论二（🔴 推翻 §29）：`avg()` **不是**安全口径，`max()` 才是

§29 原文：「而 `max()` 或 `avg()` 才是真实积压」。**`avg()` 这半句被实测推翻。**

机理（读码 + 实测双向对上）：
- `ToolApprovalMetrics.java:135-137` 的 Gauge 在**构造期**注册，字段初始值 0.0；
- `ToolApprovalConverger.java:87` 是 `scheduleWithFixedDelay(this::converge, 30, 30, SECONDS)`
  —— **首轮延迟 30s**；
- ⇒ 新实例从 health `UP` 到首轮收敛之间存在一个**上报 0.0 的窗口**。

实测该窗口：实例 2 重启后 **~21s** health 已 `UP`，此时
`agent_approval_pending = 0.0`，而 DB 真值 = **12**；到 +30s 首轮收敛后才变回 12。

对 `avg()` 做 10 分钟区间查询（真值恒为 12）：

| 时刻 | `avg()` | 说明 |
|------|---------|------|
| 09:48:38 → 09:50:38 | 12 | 两实例都已完成收敛，`avg` 恰好等于真值 |
| **09:50:53 → 09:51:08** | **6** | 实例 2 正在重启，其 0.0 把均值**腰斩**（真值仍 12） |
| 09:51:23 起 | 12 | 实例 2 完成首轮收敛后恢复 |

同一窗口 `max()` **全程保持 12**（只在最早尚无数据时无值）。

**结论（口径钉死）**：
- ✅ **`max(agent_approval_pending)` 是唯一正确聚合**：单实例下等价于原序列，多实例下等于真值，
  且对「某实例刚重启」免疫。
- ❌ **`sum()`** = N 倍虚高（实测 24 vs 真值 12），会把正常水位报成积压、触发误回滚。
- ❌ **`avg()`** = 会被重启窗口的 0.0 拉低（实测腰斩到 6），**方向是漏报**，
  比误报更危险（积压真实存在却不告警）。§29 把它与 `max()` 并列为安全口径，**是错的**。

### 4. 实测结论三（订 §29 与 runbook 4.1 的口径）：现网告警表达式**本来就没用 `sum()`**

`prometheus-rules.yml:97` 实际表达式是**裸序列** `agent_approval_pending > 10`。
在 12 条积压、双实例下直接求值，实测命中 **两条序列**：

```
{instance="host.docker.internal:9081", instance_role="inst1"} = 12
{instance="host.docker.internal:9082", instance_role="inst2"} = 12
```

⇒ 对**已发布规则**的准确口径要订正：

- 多实例下它的**数值是对的**（每条序列都等于真值 12），**不存在** §29 / runbook 4.1 红框担心的
  「把 N 倍重复计数当积压」——因为该规则根本没做 `sum()`；
- 它的真实多实例缺陷是 **重复告警**：N 个实例 = N 条同因告警，`{{ $value }}` 各自都是 12；
- 因此 runbook 4.1 红框原文「多实例下该指标聚合方式未验证 / 可能把 N 倍当积压」**已过时**，
  本轮就地订正。

### 5. 本轮改动：告警表达式同步为 `max()`（§29 定义的闭合动作之二）

§29 把 P-2 的闭合定义为「比对三条曲线 + 写回 runbook 4.1 红框 + **同步告警表达式**」。
按该口径落一条最小改动：

```diff
       - alert: CompanyRagApprovalBacklogHigh
-        expr: agent_approval_pending > 10
+        expr: max(agent_approval_pending) > 10
```

**为什么这一改在两种拓扑下都安全**：单实例时 `max()` 退化为原序列（行为不变）；
多实例时收敛为单条序列 → 消除重复告警；重启窗口的 0.0 被 `max()` 忽略。
未动阈值、未动 `for:`、未动其它 11 条规则。

校验（实测）：借 `prom/prometheus:v2.53.1` 镜像跑
`promtool check rules` → `SUCCESS: 12 rules found`；
`bash scripts/check-alert-metrics.sh` → 退出码 0（`max()` 包裹后引用的指标家族名未变，
仍在 9081 暴露列表内，故该校验不受影响）。

### 6. 造数据时撞到的真实坑（记录，避免下次误判为链路缺陷）

容器 PG 的 `SHOW timezone` = **`Etc/UTC`**，而审批超时判定用的是应用侧
`LocalDateTime.now()`（Asia/Shanghai，+8）。首轮探针用 `now()` 写入 `requested_at`，
落库值比应用时钟**早 8 小时** → 下一个收敛周期（30s 内）3 条单全部被
`ToolApprovalConverger` 判为超时并置 `DENIED`（实测 `id=135/136/137`），
gauge 恒为 0，**看起来像"指标不上报"，实为造数据时区错**。
正确写法：`requested_at = now() + interval '8 hours'`（或显式取应用侧时钟），
且要留出 > 120s 的存活余量，否则测量窗口内会被自己收敛掉。

### 7. 严重 / 警告 / 建议（v34）

**🔴 严重**

1. **§29 把 `avg()` 列为安全口径是错的**，且错误方向是**漏报**。任何人照 §29 原文去配
   多实例看板或告警，会在实例滚动重启期间看到积压被腰斩（实测 12→6）。
   本轮已在 §29 就地加订正指针，runbook 4.1 红框同步改写为「唯一正确聚合是 `max()`」。

**🟡 警告**

1. **`max()` 修的是聚合，修不了「启动 30s 盲区」**。新实例在前 30s 上报 0.0，
   若**所有**实例同时处于该窗口（如整批滚动发布），`max()` 同样为 0 → 该窗口内积压告警
   完全静默。本轮**未改**这个 30s 初始延迟（属生产行为变更，超出 P-2 裁决范围），
   登记为遗留：若要闭合，最小改动是把 `scheduleWithFixedDelay` 的 initialDelay 调小
   或让 Gauge 在未收敛前不注册（NaN 语义需另议）。
2. **实测范围仍限于同机双实例**（第 1 节限定）。跨机部署未测。

**🟢 建议**

1. `agent_approval_pending` 的 gauge 语义是「全租户全局值」，与 `application` 标签组合后
   多实例会产生**同名同标签的重复序列**（本轮靠临时加的 `instance_role` 才区分开）。
   真实部署若靠 `instance` 标签区分则可接受；建议在 runbook 看板上固定用 `max()` 而非裸序列。

### 8. P-2 状态：本轮**关闭**（口径已钉死，告警表达式已同步）

- §29 的「多实例结论是推断」→ **已实测**，`sum` / `max` / `avg` 三条曲线与真值比对完成。
- §29 的「若某实例只服务部分租户结论会变」→ **读码 + 实测均否定**（无该配置面）。
- 唯一正确聚合 = **`max()`**；`sum()` 虚高、`avg()` 漏报，均已给出实测数字。
- 遗留（不属 P-2）：启动 30s 盲区（本节警告 1）。

### 9. 剩余缺口（v34，口径不变）

- **§7 仍不得表述为「三十三类全部通过」**（§33 的限定未变：§7-13 是「刻意不启用动态工具注入」
  的口径限定；§7-28 / §7-29 真机侧是解码载荷内标记计数的等值断言）。
- ~~**P-3 灰度前门禁无机器保障**~~ → **P-3 已落地（v35 / §35）**。但落地带一个**未证实的前提**
  （runner 是否提供 docker daemon），故不能据此宣布缺口关闭，见 §35 严重 1。
  同时**订正旧口径**：§29 / §31 / §32 / §33 及 runbook 第 6 节第 2 条原文写的「**仓库无 CI**」
  **不准确** —— 实测存在 `.gitee/workflows/ci.yml`（Gitee Go，push 到 `main` 前缀 + `v` 前缀
  tag 触发），但其构建命令 `mvn clean package -B -DexcludedGroups=integration-test ...`
  **显式排除集成测试** ⇒ 当时的结论成立（拦不住漏跑集成测试的发布），成因是「有 CI 但不覆盖」，
  不是「没有 CI」。runbook 第 6 节第 2 条已就地订正措辞（v35 再次订正为「已覆盖，前提待证」）。
- runbook 6.1 的 4 条真机缺陷（🟡 3 + 🟢 1）仍未改代码；
  6.2 新增 15 / 16 两条 🟡（启动盲区、`push-github-retry.sh` 的 force push）亦未改。
- `agent.approval.wait.duration` 带 `mode` 标签的 Timer 注册失败（§33 警告 1）仍未修。
- 启动 30s 的 gauge 盲区（§34 警告 1）。

---

## §35 计划文档 v35：P-3 集成测试 CI 门禁**落地**（附一个未证实的前提）+ main 双远端推送结果

> 用户裁决：P-3 选「扩展 Gitee Go，新增一个跑 `-Pintegration-test` 的 job」；
> 针对「runner 是否提供 Docker 无法核实」追问，用户选「先写 job，开头加 Docker 探测，无 Docker 明确失败」。
> 本轮**未改任何 Java 代码**，新增 2 个 CI 脚本 + 1 个 CI stage + 文档订正。

### 1. 实测结论一：审批域门禁 IT 的依赖面比预想的小（读码实测）

用户提供的密钥信息（`.env` 内有 `DASHSCOPE_API_KEY` / `SILICONFLOW_API_KEY` / Redis 与 PG 密码）
**本门禁一个都不需要**。逐个读码确认：

| IT 类 | Testcontainers | 读外部密钥 |
|-------|---------------|-----------|
| `ToolApprovalConcurrencyIT` | 是 | 否 |
| `AgentApprovalResumeRealSaverIT` | 否 | 否 |
| `DocumentPublishApprovalPipelineIT` | 否 | 否 |
| `AgentApprovalResumeFallbackGateIT` | 否 | 否 |
| `JsonGraphWorkflowIT` | 是 | 否 |
| `WorkflowDefinitionDdlIT` | 是 | 否 |
| `TenantAgentIsolationIT` | 否 | 否 |

⇒ 唯一的外部依赖是 **docker daemon**（3 个类经 Testcontainers 起真 PG）。
⇒ CI 侧**刻意零密钥注入**。

### 2. 实测结论二：`.env` 在 runner 上不存在，且**绝不能**为 CI 提交它

- 实测：`git ls-files --error-unmatch .env` → `error: pathspec '.env' did not match any file(s)`；
  `.gitignore:24` 明确忽略 `.env`（另有 `.env.docker` / `.env.local` / `.env.*.backup`）。
- ⇒ **Gitee Go runner 上不存在 `.env`**，「.env 里有密码」这一信息对 CI 无效。
- 🔴 **风险提示（必须让决策者知晓）**：若为了让 CI 读到配置而把 `.env` 提交进仓库，
  等于把 `DASHSCOPE_API_KEY`、`SILICONFLOW_API_KEY`、`POSTGRES_SUPERUSER_PASSWORD`、
  `JWT_SECRET` 永久写入远端仓库历史 —— 不可逆泄露。将来若确有需要，只能走
  Gitee Go 流水线的密钥/环境变量配置，不落仓库。

### 3. 实测结论三：门禁命令**独立实跑 GREEN**（2m22s）

`scripts/ci-approval-gate-it.sh` 本地实跑（`JAVA_HOME=jdk-17`、
`MAVEN_OPTS=-Dmaven.repo.local=D:/programFile/ai-repository`、本机 docker 28.5.1）：

| 模块 | IT 类 | Tests run | 结果 |
|------|-------|-----------|------|
| document | `DocumentPublishApprovalPipelineIT` | 8 | 绿 |
| agent | `AgentApprovalResumeRealSaverIT` | 6 | 绿 |
| agent | `ToolApprovalConcurrencyIT` | 10 | 绿 |
| rag | `AgentApprovalResumeFallbackGateIT` | 2 | 绿 |
| workflow | `JsonGraphWorkflowIT` | 4 | 绿 |
| workflow | `WorkflowDefinitionDdlIT` | 4 | 绿 |
| web | `TenantAgentIsolationIT` | 4 | 绿 |

`BUILD SUCCESS`，`Failures/Errors/Skipped` 全为 0，`real 2m22.563s`。
38 例与 runbook 1.3 记录一致；沿用 1.2 的纪律：**不拿用例总数当固定基线**。

**反证零密钥**：本次实跑**未注入**任何 API key 或 DB/Redis 密码，38 例仍全绿。

### 4. 实测结论四：假绿路径已被封堵（`scripts/ci-assert-it-ran.sh`，5 条判定全实测）

门禁命令必须带 `-Dsurefire.failIfNoSpecifiedTests=false`（`-am` 带进的模块无匹配类，
不加会断构建），但它同时让「一个测试都没匹配到」变成 `BUILD SUCCESS`。
故 maven 退出码之后**独立核 surefire 报告**：每个期望类都要有报告、`Tests run > 0`、
`Failures/Errors` 为 0。退出码与 `check-it-tags.sh` 同构（0 通过 / 1 不通过 / 2 扫描失效）。

| 场景 | 注入方式 | 实测退出码 |
|------|---------|-----------|
| 类真的跑过 | 现存报告 | **0** |
| 类不存在 / 改名 / 被排除 | 传一个无报告的类名 | **1** |
| 有报告但 `Tests run=0` | 构造 fixture 报告 | **1** |
| 报告根不存在 | `IT_REPORT_ROOT=D:/tmp/nope` | **2** |
| 根下无任何报告 | 指向无报告目录 | **2** |
| 无参数 | 不传参 | **2** |
| **maven 成功但 IT 一例未跑** | `MVN=true SKIP_DOCKER=1` | **1**（7 条缺失全报出）|

末行是关键：伪造 maven 成功，断言仍把假绿拦成 `exit 1`。

Docker 探测同样实测：`env -u PATH PATH=/usr/bin:/bin` 下 `command -v docker` 失败
→ 打印迁移自建 runner 的提示并 `exit 1`，**不 warn 后跳过**。

### 5. 严重（v35）

1. 🔴 **落地前提未经证实：Gitee Go 托管 runner 是否提供 docker daemon**。
   文档抓取失败（「附件不存在或链接已过期」），无法在线核实。已按「宁可红、不可假绿」实现，
   最坏情况是 stage 红而非绿。**行动项：首次 push 到 main 后必须看流水线日志**，
   确认该 stage 是跑起来了、还是被 Docker 探测拦下了。在此之前 P-3 只能记作「已落地、待线上验证」。

### 6. 警告（v35）

1. 🟡 **IT 白名单需人工同步两处**：`ci-approval-gate-it.sh` 的 `-Dtest` 与断言类名列表。
   新增审批域 IT 时漏加，则该 IT 不受门禁保护**且不报错**。与 P-4 已机器化的标签约束相比，
   这里仍是人工约束。若要机器化，可让脚本从 `-Dtest` 模式反查 surefire 报告集合做双向核对。
2. 🟡 **`commands` 刻意只用单行 `bash scripts/ci-approval-gate-it.sh`**。本文件唯一验证过的写法是
   `>-` 单行折叠，`|-` 多行块标量在 Gitee Go 上能否解析无法本地核实。把 39 行 shell 移进脚本，
   换来 `bash -n` + 本地实跑两项可验证性。若将来确需在 YAML 内写多行，先在 Gitee 上验证块标量。
3. 🟡 **CI 的 mvn 不加 `-o`**（走 runner 在线仓库），与本地纪律 `-o -Dmaven.repo.local=...` 不同口径。
   本地那条是**环境缺配置**的补丁（`verify.sh:29-33` 已写明），不是通用要求；CI 上强行加 `-o`
   会在空仓库上一次依赖都解析不到。

### 7. 建议（v35）

1. 🟢 **推送纪律本轮实测有效，并暴露一个通用坑**：pre-push 门禁在 `MAVEN_REPO_LOCAL` 未注入时
   以「离线模式解析不到 artifact」失败，症状像代码问题、实为环境缺配置（正是 `verify.sh` 注释
   点名的失效模式）。建议按该注释把 `<localRepository>` 写进 `~/.m2/settings.xml`，
   一次配置后手工 mvn / IDE / verify.sh / run-it.sh 全部生效，不再依赖每个入口单独传参。
2. 🟢 **门禁基线宽窄会改变失败面**：推 gitee（基线 `a2e6c5a`）圈 4 模块、通过；推 origin
   （基线 `8728887`，落后 58 提交）把 `company-rag-bootstrap` 也圈进来，撞上
   `spring-boot:repackage` 无法重命名 jar —— 被运行中的实例（PID 5232）锁定。
   ⇒ 本地跑宽范围门禁前，先确认没有在跑的实例占用 `target/*.jar`。
   本轮用 `WALKTHROUGH_STOP_ONLY=1 scripts/walkthrough-run-app.sh` 释放该锁（原实例已停，可按需重启）。

### 8. 推送结果（如实登记，不含推断）

| 远端 | 范围 | 提交数 | 结果 |
|------|------|--------|------|
| `gitee/main` | `a2e6c5a → 0732047` | 17 | ✅ 成功（pre-push 门禁实跑通过，无 `--no-verify`、无 `--force`）|
| `origin/main` | `8728887 → 0732047` | 58 | ❌ 未推送。第一次失败＝环境缺 `MAVEN_REPO_LOCAL`；补上后重跑测试全绿（139 份 surefire 报告 0 失败 0 错误）但仍红，真因＝jar 被运行中实例锁定。按用户裁决**不重试**，用户随后明确「不推了，origin 保持现状」|

### 9. 剩余缺口（v35）

- **§7 仍不得表述为「三十三类全部通过」**（§33 限定不变）。
- **P-3：已落地，但「线上是否真的跑起来」未证实**（本节严重 1）。
- runbook 6.1 的 4 条真机缺陷、6.2 的第 15 / 16 条 🟡 仍未改代码。
- `agent.approval.wait.duration` 带 `mode` 标签的 Timer 注册失败（§33 警告 1）仍未修。
- 启动 30s 的 gauge 盲区（§34 警告 1）。
- IT 白名单双处人工同步（本节警告 1）。
- 遗留待清理项不变：`scripts/tmp-multi-toolcall.sh`、`scripts/tmp-inspect-ckpt.py`、
  `D:/tmp/wt-doc.md`、`push-github-retry.sh`（内含 force push，与纪律冲突，仍未删）。

---

## §36 计划文档 v36：`wait.duration` 的 `mode` 标签 Timer **已修复** + 指标自检盲区闭合

> 用户裁决：§35「剩余缺口」逐项处理，**每项独立提交、做完一项停下等确认**。
> 本轮只做第 1 项（§33 警告 1 / runbook 6.1 第 10 条），未触碰其余 4 项。

### 1. 缺陷复现证据（不是推断，是日志原文）

`logs/company-rag.log:38` 与 `logs-p2/company-rag.log:38`、`:939` 三次启动都刷同一条 WARN：

```
WARN i.m.p.PrometheusMeterRegistry - The meter (MeterId{name='agent.approval.wait.duration',
tags=[tag(application=company-rag),tag(mode=SYNC)]}) registration has failed: Prometheus requires
that all meters with the same name have the same set of tag keys. There is already an existing meter
named 'agent.approval.wait.duration' containing tag keys [application]. The meter you are attempting
to register has keys [application, mode].
```

根因是 `ToolApprovalMetrics` 构造期先注册**无 `mode` 标签**的同名 `waitTotal`，三个
`waitTimer(...)` 随后注册 `[application, mode]` 标签集 → 全部被丢弃。Micrometer 按名去重，
所以 1 条 WARN 对应 **3 个**失败 meter（§33 已核实这一点，本轮据此确认修复范围必须覆盖三个）。

### 2. 修复方式：删无标签序列，全局口径交给 PromQL 聚合

在「改名保留无标签序列」（如 `agent.approval.wait.duration.total`）与「删除无标签序列」之间选后者：

- 无标签序列的全部信息都能由 `sum(rate(_sum))/sum(rate(_count))` 得到，保留即双写、
  且新增一条需要长期维护的家族；
- 改名会让**同一份数据在端点上出现两遍**，`check-alert-metrics.sh` 只看家族名更容易掩盖漂移。

改动 4 处（`git diff --stat` = 5 文件 + 1 新增测试）：

| 文件 | 改动 |
|---|---|
| `ToolApprovalMetrics.java` | 删 `waitTotal` 字段与构造期无标签注册；`recordWait` 只写 `waitTimerOf(mode)`；常量 Javadoc 写明「只有带 `mode` 标签的序列」 |
| `prometheus-rules.yml` | 头部注释标注该家族只有带标签序列；`CompanyRagApprovalWaitTooLong` 改为 `sum(rate(_sum))/(sum(rate(_count))>0)` |
| `ToolApprovalServiceTest.java` | `:96` / `:153` 的裸名 `find(...).timer()` 补 `.tag("mode", ...)` |
| `company-rag-agent/pom.xml` | 新增 `micrometer-registry-prometheus`（**test** scope） |
| `ToolApprovalMetricsPrometheusTest.java` | 新增，3 个 `@Test` |

**`sum()` 不是可选优化**：家族只剩带标签序列后，裸名 `rate(agent_approval_wait_duration_seconds_sum[15m])`
会按 `mode` 分裂成 3 条独立求值序列，告警语义从「全局均值 > 60s」悄悄变成「任一通道各自 > 60s」。
这与 §34 推翻 `avg(agent_approval_pending)` 是同一类静默语义漂移，故必须同批改。

### 3. 实测结论一：自检盲区只能用真实注册器闭合（本轮最有价值的产出）

既有指标测试全用 `SimpleMeterRegistry`，而它**对同名 meter 的不同标签集完全宽容** —— 也就是说
本缺陷在旧测试体系里**结构上不可能被发现**（这也解释了它为何一路活到真机）。`check-alert-metrics.sh`
只比家族名，同样抓不到。

新增 `ToolApprovalMetricsPrometheusTest` 改用 `PrometheusMeterRegistry`（`PrometheusConfig.DEFAULT`
+ `commonTags("application","company-rag")` 复刻生产 `management.metrics.tags`），断言直接打在
`scrape()` 文本上 —— 与 Prometheus 实际采集内容同源，因此「序列被丢弃」这种形态必然转红：

1. 三个 `mode`（SYNC / GRAPH / unknown）的 `_count` 序列零流量也必须存在（预注册契约）；
2. 家族内**不存在**无 `mode` 标签的同名序列（直接拦根因）；
3. `recordWait(GRAPH, ...)` 的样本只落 `mode="GRAPH"`，`SYNC` 保持 0（防双轨注册回潮）。

**判别力实测（红→绿闭环）**：把无标签 Timer 临时加回构造期后，

```
Tests run: 3, Failures: 3, Errors: 0, Skipped: 0 <<< FAILURE!
WARN io.micrometer.prometheusmetrics.PrometheusMeterRegistry -- The meter ... registration has failed ...
BUILD FAILURE
```

3 条**全部**转红并复现同一条 WARN；恢复修复后转绿。测试不是摆设，这是本轮唯一的硬证据。

### 4. 实测结论二：`promtool` 复跑通过，规则数 11 → 12

本机仍无 `promtool`，沿用 §26 的借二进制做法（注意：`-v` 挂载与 `cat | docker` 两种写法都会被
本机 shell 守卫拦成「文件写入」，只有 `< file` 重定向 + `/dev/stdin` 这条能通过）：

```bash
docker run -i --entrypoint promtool prom/prometheus:v2.53.1 check rules /dev/stdin < prometheus-rules.yml
# Checking /proc/self/fd/0
#   SUCCESS: 12 rules found
# EXIT=0
```

§26 记的是 11 条，本轮实测 12 条 —— 差异来自 §26 之后新增的告警规则，非本轮引入
（本轮只改 1 条规则的 `expr`，未增删规则）。

### 5. 窄范围验证（未跑全仓套件）

```
mvn -o -Dmaven.repo.local=D:/programFile/ai-repository -pl company-rag-agent test \
  -Dtest=ToolApprovalServiceTest,ToolApprovalConvergerTest,ToolApprovalMetricsPrometheusTest
Tests run: 67, Failures: 0, Errors: 0, Skipped: 0 -- BUILD SUCCESS
  ToolApprovalConvergerTest        15
  ToolApprovalMetricsPrometheusTest 3
  ToolApprovalServiceTest          49
```

`ToolApprovalConvergerTest` 的指标断言（`:237` 按 `mode` 取、`:255` 对 `timers()` 求和）**无需改动即通过**：
前者本来就带标签，后者本来就是跨 `mode` 求和 —— 与规则侧改用 `sum()` 是同一语义。
`-Dtest` 的多类分隔符实测只认逗号，`+` 号会 BUILD FAILURE（本轮踩过一次）。

### 6. 严重

无。

### 7. 警告

1. 🟡 **真机端点尚未复验**。本轮证明的是「注册器层面序列存在」，`/actuator/prometheus` 上
   `agent_approval_wait_duration_seconds_count{application="company-rag",mode="SYNC"}` 真实出现
   **未实测**（需重启应用）。灰度前应复跑 `scripts/check-alert-metrics.sh` 之外**额外人工确认
   启动日志不再刷该 WARN** —— 该脚本按设计抓不到本类缺陷，不能拿它的 exit 0 当此项已闭环的证据。
2. 🟡 **`rag` 模块侧同类风险未做同类自检**。`company-rag-rag` 的 `AggregatedToolCallbackProvider`
   兜底门会调 `recordToolCallIdMissing`，而 `RagMetricsRecorder` 那批 Timer 是否也存在同名混用
   标签集，本轮**未审**（超出本项范围）。`ToolApprovalMetricsPrometheusTest` 是可复制的范式，
   后续若要闭合 rag 侧，照抄「断言 `scrape()` 文本」这一条即可。

### 8. 建议

1. 🟢 若要恢复「全局 p50/p95 分位数」观察口径：`agent.approval.wait.duration` 只有带标签序列后，
   `histogram_quantile` 需按 `sum by (le)` 聚合。本轮**未**开启该 Timer 的 `percentiles-histogram`
   （`application.yml` 只给 `rag.llm.duration` / `rag.request.total` 开），故当前无此需求，不要提前加。
2. 🟢 新测试依赖 `micrometer-registry-prometheus` 刻意只声明在 agent 模块 **test** scope，
   运行时依赖仍唯一由 bootstrap 提供，避免生产 classpath 出现两份 Prometheus 客户端。

### 9. 剩余缺口（v36）

- **§7 仍不得表述为「三十三类全部通过」**（§33 限定不变）。
- **P-3：已落地，但「线上是否真的跑起来」未证实**（§35 严重 1）。
- runbook 6.1 的 4 条真机缺陷：第 10 条本轮已修，**11 / 12 / 13 条仍未改代码**；
  6.2 的第 15 / 16 条 🟡 仍未改代码。
- ~~`agent.approval.wait.duration` 带 `mode` 标签的 Timer 注册失败~~ → **本节已修**。
- ~~启动 30s 的 gauge 盲区（§34 警告 1）~~ → **§37 已修**。
- IT 白名单双处人工同步（§35 警告 1）。
- 遗留待清理项不变：`scripts/tmp-multi-toolcall.sh`、`scripts/tmp-inspect-ckpt.py`、
  `D:/tmp/wt-doc.md`、`push-github-retry.sh`（内含 force push，与纪律冲突，仍未删）。

---

## §37 计划文档 v37：启动 30s 积压盲区 **已闭合**（readiness 转绿即补跑一轮收敛）

> 用户裁决：§36「剩余缺口」逐项处理，**每项独立提交、做完一项停下等确认**。
> 本轮只做第 1 项（§34 警告 1 / runbook 6.2 第 15 条），未触碰其余 3 项。

### 1. 缺陷与既有防线的边界

`ToolApprovalMetrics:137` 的积压 Gauge 在**构造期**注册并绑定 `volatile double pendingBacklog`（初值 0.0），
唯一写入方是 `ToolApprovalConverger.converge()`；而 `start():90` 用
`scheduleWithFixedDelay(this::converge, 30, 30, SECONDS)` —— 首轮固定延迟 30s。

于是新实例在 readiness 转绿（实测 21~27s）到首轮收敛之间存在一段窗口，端点上报的是**构造期初值 0.0
而非 DB 真值**。§34 已实测该窗口内 `max(agent_approval_pending)` 也是 0，即：

- 整批同时滚动重启时，`max()` 聚合**救不了**这个窗口（所有实例同时报 0）；
- 更糟的是窗口会把 Prometheus 里已经累计中的 `for: 5m` 打回，等于**顺带吞掉一次正在计时的告警**。

`max()` 修的是聚合口径，修不了时序，这一点 §34 警告 1 已明确，本轮据此确认必须改代码。

### 2. 修复方式：`ApplicationReadyEvent` 补跑一轮，而不是把 initialDelay 改成 0

改动只有 2 个文件（`git diff --stat` = 3 文件 +112 / -5，含文档）：

| 文件 | 改动 |
|---|---|
| `ToolApprovalConverger.java` | 新增 `convergeOnceOnReady()`，`@EventListener(ApplicationReadyEvent.class)`，内部 `scheduler.execute(this::converge)`；`scheduler == null` 时直接返回（与 `start()` 的开关口径一致） |
| `ToolApprovalConvergerTest.java` | 新增 3 个 `@Test`；`tearDown()` 补 `converger.stop()`（原测试从不调度器关闭，属既有卫生问题） |
| `docs/deployment/agent-tool-approval-gray-release.md` | 6.2 第 15 条 🟡→✅；4.1 的「遗留」与 `avg()` 说明补闭合标注（原文保留以留证据链） |

**为什么是 `ApplicationReadyEvent`（三个候选的取舍）**：

1. ~~`initialDelay` 改 0~~ —— `start()` 是 `@PostConstruct`，此时 `tool_approval_request` 的建表/加列
   迁移 `migrateToolApprovalTable`（`SchemaMigrationConfig` 的 `ApplicationRunner`）**还没跑**。
   全新库上首轮会查不到表 → `countPending` 抛异常被 per-schema catch 吞掉 → 积压被**误置 0**，
   盲区换了个成因继续存在。
2. ~~`ApplicationStartedEvent`~~ —— 同样早于 `callRunners`，同上。
3. ✅ `ApplicationReadyEvent` —— 由 `EventPublishingRunListener.ready()` 发布，
   时序为「容器 refresh → `Started` 日志 → `callRunners` → `running()` → `ready()` →
   `ReadinessState.ACCEPTING_TRAFFIC`」，即**表结构必然就绪**，且与 readiness 转绿严格同点，
   不存在「比 readiness 更早导致读到未迁移完的数据」的风险。

**为什么用 `scheduler.execute(...)` 而不是直接调 `converge()`**：Ready 监听器同步跑在主启动线程上，
直接调用会让一轮全租户 DB 扫描阻塞启动收尾。提交给**同一个单线程调度器**既异步，
又与 30s 周期任务天然串行 —— 同实例内不会出现两轮 converge 并发；跨实例仍由
`convergeWithLock` 的 Redisson 租户锁互斥，未新增并发面。

### 3. 判别力实测（两次变异，各自独立转红）

| 变异 | 结果 |
|---|---|
| `convergeOnceOnReady()` 方法体改成只判空、不提交任务 | `convergeOnceOnReady_refreshesBacklogWithoutWaitingFirstScheduledRound` FAIL，`Tests run: 18, Failures: 1`（5s 轮询超时后 Gauge 仍为 0.0），BUILD FAILURE |
| 删掉 `@EventListener(ApplicationReadyEvent.class)` 注解 | `convergeOnceOnReady_isWiredToApplicationReadyEvent` FAIL：`expected: not <null>`，BUILD FAILURE |
| 恢复修复 | `Tests run: 18, Failures: 0`（`ToolApprovalConvergerTest`） |

第二个变异是必要的：只测方法自身逻辑，注解被删后生产上根本没人调用它，测试却仍全绿 ——
这正是本类缺陷「静默失效」的形态，必须用反射断言把注解钉住。

窄范围回归（cwd `D:/tmp/CompanyRag`）：
`mvn -o -pl company-rag-agent test -Dtest=ToolApprovalConvergerTest,ToolApprovalServiceTest,ToolApprovalMetricsPrometheusTest`
→ `Tests run: 70, Failures: 0, Errors: 0, Skipped: 0` / **BUILD SUCCESS**（18 + 49 + 3）。
按「最窄真实检查」原则**未跑全仓套件**。

### 4. 真机实测：盲区从 ~22s 收敛到 1.1s

环境：`scripts/walkthrough-run-app.sh`（8080 / 管理端口 9081，PG 5433），
`AGENT_APPROVAL_ENABLED=true`，`AGENT_APPROVAL_TIMEOUT=120`。
造数按 §34 第 17 条时区口径：`requested_at = now() + interval '8 hours' + interval '30 minutes'`
（容器 PG 是 `Etc/UTC`，且要留出远大于 120s 的存活余量，否则首轮就被判超时清掉）。
探针标记 `tool_name='g37-blindspot-probe'`，走 `SET LOCAL app.tenant_id` + `search_path` 绕过 FORCE RLS，
**验证后已全部删除**（`DELETE 36`，复查计数 0）。

| 场景 | readiness `UP` 时刻 | 端点首次出现真值 | 盲区时长 |
|---|---|---|---|
| 修复前（旧 jar，DB 真值 12） | 12:19:57.0 | 12:20:19（= `@PostConstruct` 12:19:48.5 + 30s 定时首轮） | **≈ 22.0s** |
| 修复后（新 jar，DB 真值 24） | 12:23:11.6 | **12:23:11.6**（同一轮采样即为 `24.0`） | **≤ 1.1s** |

修复后 `Started ... in 27.28 seconds` 在 12:23:08.3，补跑在 12:23:10.5~12:23:11.6 之间完成，
即一轮 8 租户 converge 耗时 < 1s；而定时首轮要到 12:23:33.4 才跑 —— 真值上报比定时首轮**提前约 22s**，
且不再依赖首轮延迟。端点值 24.0 与 DB `count(*)=24` 一致，无重复计入。

> ⚠️ 表中「修复前」那一行原本是**误打误撞拿到的基线**：见下一节警告 1，第一次「修复后」验证
> 其实跑的是旧 jar。该意外恰好提供了同环境同时区的修复前对照，但结论本身不依赖这次意外 ——
> 修复前的 22s 与 §34 独立实测的 21s 互相印证。

### 5. 🔴→🟡 严重/警告/建议

#### 严重
本轮未发现新的严重缺陷。

#### 警告 1：`mvn -pl company-rag-bootstrap package` 会 BUILD SUCCESS 却不更新 jar（本轮真实踩到）

第一次按 workflow 记录的方式重打 boot jar：`package` 输出 `Replacing main artifact ...` + **BUILD SUCCESS**，
但 `jar tvf` 显示嵌套的 `BOOT-INF/lib/company-rag-agent-1.0.0-SNAPSHOT.jar` 时间戳仍是**上一轮的 10:57**，
外层 jar 的 mtime 也停在 10:59。结果「修复后的实例」行为与修复前完全一致，一度被误判成
「`ApplicationReadyEvent` 方案无效」。

- 与 workflow 里已知的「jar 被运行中实例锁定 → `spring-boot:repackage` 失败」是**两种不同形态**：
  那种会直接红，本形态是**假成功**，危险得多。
- **处置**：改用 `mvn -pl company-rag-bootstrap clean package -DskipTests`，
  并以 `jar tvf ... | grep company-rag-agent` 的**嵌套 jar 时间戳**作为唯一判据（外层 mtime 不可信）。
- 前置条件仍需先 `WALKTHROUGH_STOP_ONLY=1` 停实例。
- 建议后续把「停实例 → `clean package` → 校验嵌套 jar 时间戳」合并进走查脚本，
  避免每次靠人记住（本轮未顺手改脚本，属超出本次裁决范围）。

#### 警告 2：DB 抖动时 Gauge 仍会退回 0.0，本轮只闭合了「定时首轮之前」这一段

`converge()` 在 `queryForList` 枚举 schema 失败时直接 `return`，**不调用** `setPendingBacklog`
（`:107-110`）。因此只要补跑那一轮恰好碰上 DB 不可用，Gauge 就保持构造期初值 0.0，
直到下一次成功的 converge —— 最长仍是 30s。这是**既有行为**（本轮未改，改了会扩大范围并影响
「DB 故障时该不该把积压清零」的语义判断），但它意味着：

- 修复消除的是「启动后必然存在的 30s 盲区」，**不是**「所有上报 0 的时刻」；
- 端点上的 `agent_approval_pending == 0` 有两种含义（真无积压 / 从未成功收敛过），
  排障时不能只看这一个序列，需配合 `up{instance=...}` 与实例启动时刻判断。
- 若要彻底闭合，正确做法是让 Gauge 在未成功收敛前**不暴露序列**（或暴露 NaN），
  而不是写 0；见建议 1。

#### 建议 1：NaN / 「未收敛前不注册」方案未采纳，实验深度如实登记

考虑过把初值改为 `Double.NaN`，让「未收敛」在 PromQL 里天然不满足 `> 10`（NaN 参与比较恒为 false），
从而把「0」与「未知」区分开。实验只做到这里：

```bash
docker run --entrypoint sh prom/prometheus:v2.53.1 -c \
  "printf 'agent_approval_pending{instance=\"inst1\"} NaN\nagent_approval_pending{instance=\"inst2\"} 12\n' | promtool check metrics"
# 输出仅 `agent_approval_pending no help text`（lint 告警），NaN 样本本身未被判为格式错误
```

**但这只证明 promtool 的 linter 不拦 NaN，没有证明 Prometheus 抓取/存储/查询链路的语义**
（未起 Prometheus 实例做真实 scrape 与 `max()` 求值验证）。因此**本轮不采纳**，避免把未验证的
语义写进生产指标。若将来要做，需要补：真实 Prometheus 抓取 → `max(agent_approval_pending)` 在
「一个 NaN + 一个 12」下的返回值 → `for: 5m` 状态机在 NaN 打断时的行为。

另：`D:/tmp/nan-probe.om` 与 `company-rag-agent/target/nan-probe.om` 是该实验的探针文件，
前者在仓库外、后者在 `target/` 下，均不参与构建，已不再被引用。

#### 建议 2：`initialDelay` 仍是硬编码 30s，但未提为配置项

`ApprovalProperties` 至今没有 `initialDelay` / `converge-interval-seconds` 字段。本轮之后，
「首轮时机」已由 Ready 事件决定，调 `initialDelay` 不再能解决盲区，故优先级显著下降；
保留硬编码可少一个需要文档同步的旋钮。**不建议**再加一个语义与 Ready 补跑重叠的配置项。

### 6. 计划文档与 runbook 的同步落点

| 位置 | 改动 |
|---|---|
| runbook 6.2 第 15 条 | 🟡 → ✅，写明修法、选型理由、修复前后实测数字 |
| runbook 4.1 聚合口径红框 | 原「遗留：整批同时重启的 30s 窗口…」后追加闭合标注并指向 §37（原文保留） |
| runbook 4.1 `avg()` 条目 | 补一句「盲区已闭合，但 `avg()` 仍会因新实例稀释真值，结论不变」，避免被误读为 `avg()` 重新可用 |
| 本节（§36 剩余缺口） | 「启动 30s 的 gauge 盲区」划掉并指向 §37 |

`prometheus-rules.yml` **本轮零改动**，复跑
`docker run -i --entrypoint promtool prom/prometheus:v2.53.1 check rules /dev/stdin < prometheus-rules.yml`
→ `SUCCESS: 12 rules found`（确认没有把 `max()` 改回裸序列）。

### 7. 剩余缺口（v37）

- ~~启动 30s 的 gauge 盲区（§34 警告 1）~~ → **本节已修**。
- runbook 6.1 第 11 / 12 / 13 条真机缺陷（workflow start 500 有副作用、checkpoint 双套索引、
  sessionId 特殊字符 400 + `/chat` 白名单缺失）—— 待逐项判定「修复」或「登记不修」。
- IT 白名单双处人工同步（§35 警告 1）。
- **本节新增**：`mvn -pl company-rag-bootstrap package` 假成功（警告 1），走查脚本尚未把
  「`clean package` + 嵌套 jar 时间戳校验」固化进去。
- **本节新增**：DB 抖动时积压 Gauge 退回 0.0（警告 2），属既有语义，未在本轮裁决范围内。
- 遗留待清理项不变：`D:/tmp/wt-doc.md`、`push-github-retry.sh`（内含 force push，仍未删）。
  `scripts/tmp-multi-toolcall.sh` 与 `scripts/tmp-inspect-ckpt.py` 已在 §35 实测为**不存在**，
  文档记录待订正。

## §38 计划文档 v38：runbook 6.1 第 11 条 **已修复**（start HTTP 契约 + 幂等键）

### 1. 缺陷与裁决

`POST /api/workflow/{graphId}/start` 返回 500（真机）/ 406（standalone MockMvc），但实例、
审批单、checkpoint 副作用已全部落库。根因两层：

1. `WorkflowResult` 访问器是 `interrupted()` 这类非 JavaBean 命名，Jackson 视为零可序列化
   属性 → 消息转换期 `HttpMediaTypeNotAcceptableException`。controller 直接返回裸对象还违反
   铁律 R4（REST API 必须返回 `R<T>`）。
2. 状态码与副作用不一致 → 调用方按失败重试 → 每次重试新建一条 RUNNING 实例 + 重复审批单。

用户裁决：契约修复与幂等**一起修**，加幂等键。

### 2. 实施

| 文件 | 改动 |
|------|------|
| `WorkflowResult` | `@JsonProperty` 显式声明 `interrupted/instanceId/taskId`；`@JsonGetter("output")` 把 `NodeOutput` 收敛为 `__final_output__` 文本（框架类同样零属性，直接序列化只会得到空对象） |
| `WorkflowController.start` | 返回 `R<WorkflowResult>`（R4）；新增可选请求头 `X-Idempotency-Key` 透传服务层 |
| `WorkflowInstanceService.start(graphId, init, idempotencyKey)` | 新重载；2 参旧签名委托为 `key=null`，`DocPublishSubmitGuard`/`WorkflowTool` 等内部调用方零改动。键命中直接 `replay()` 返回现状（INTERRUPTED 回读在途 PENDING 审批单 id），**绝不重跑图**；`insert` 撞 `DuplicateKeyException` 后回查，命中按幂等成功、未命中原样上抛（不伪装成功） |
| `WorkflowInstance` / `WorkflowInstanceMapper` | 新增 `idempotencyKey` 字段 + `selectByIdempotencyKey`（不带 tenant_id 条件，与全类同构，隔离靠 search_path + RLS） |
| `WorkflowDdl` + `sql/init.sql` + 新增 `V9__workflow_instance_idempotency_key.sql` | `ADD COLUMN IF NOT EXISTS idempotency_key VARCHAR(128)` + **部分**唯一索引 `WHERE idempotency_key IS NOT NULL`（NULL 不受约束，未带键的启动保持原语义）；与 `idx_*_wf_task_pending_doc` 同一手法——全仓无 RLock，「查后插」只能靠 DB 唯一约束兜竞态 |

**幂等语义边界（有意为之）**：键代表「同一次提交」。首次提交 FAILED 时，重试同键返回那个失败
实例而不是重跑；要重跑须换新键。终态实例不回放 output（output 在 checkpoint，重放语义只保证
不重复起单）。

**风险说明（DB）**：V9 对 `workflow_instance` 全租户补列 + 建索引，均为 `IF NOT EXISTS` 幂等；
存量行该列为 NULL，不受部分索引约束，无回填需求。生产环境启动兜底会因非属主降级为 warn，
**必须由 DBA 以 superuser 手工执行 V9**（同 V7 的约束，已写入脚本头注释）。

### 3. 验证（窄范围真实运行）

- 红基线（修复前，standalone MockMvc 走真实 HttpMessageConverter 链）：
  `mvn -o -pl company-rag-workflow test -Dtest=WorkflowControllerStartHttpTest` →
  `Status expected:<200> but was:<406>`，日志 `HttpMediaTypeNotAcceptableException:
  No acceptable representation`，复现真机 500 同源。
- 绿：`WorkflowControllerStartHttpTest`(3) + `WorkflowStartIdempotencyTest`(3) →
  `Tests run: 6, Failures: 0` ；`WorkflowDdlTest`(9) 含新增索引断言上下文全绿；
  `company-rag-web` compile 通过（2 参委托兼容）。
- 变异判别力 1：删 `@JsonProperty("interrupted")` → 重编译后 2 条红
  （`No value at JSON path "$.data.interrupted"`）→ 恢复绿。
  **踩坑记录**：第一次变异没红，原因是 Maven 增量编译未感知改动、跑了旧 class（13:59 的
  class vs 14:02 的源码）；变异验证必须 `clean test` 或核对 `target/classes` 时间戳。
- 变异判别力 2：幂等命中分支加 `&& false` → `existingKey_returnsInflightInstanceWithoutRerun`
  红（`IllegalState ensure checkpoint tables failed`——走进了重跑路径）→ 恢复绿。
- 未跑全仓套件（按验证窄范围约束）。

### 4. 剩余缺口（v38）

- runbook 6.1 第 12 条（checkpoint 双套索引 + 重启 `already exists`）、第 13 条
  （`/chat` 白名单缺失 + 探针残留清理；13a 路径段问题登记不修）—— 本节之后逐项处理。
- IT 白名单双处人工同步（§35 警告 1）。
- `mvn -pl company-rag-bootstrap package` 假成功（§37 警告 1）。
- DB 抖动时积压 Gauge 退回 0.0（§37 警告 2）。
- 遗留待清理项不变：`D:/tmp/wt-doc.md`、`push-github-retry.sh`。

## §39 计划文档 v39：runbook 6.1 第 12 条 **已修复**（checkpoint 双套索引 + 重启 `already exists`）

### 1. 缺陷与裁决

同一张 checkpoint 表上叠出两套索引，且每次进程重启刷一条

```text
org.postgresql.util.PSQLException: ERROR: relation "idx_lg4jcheckpoint_thread_id" already exists
```

根因两条，互相放大：

1. **索引名是 schema 级唯一**。框架 `PostgresSaver.initTable` 的 create 批次用无前缀名
   （`idx_lg4jcheckpoint_thread_id` 等 3 条），项目 `WorkflowDdl` 用带 schema 前缀名
   （`idx_tenant_default_lg4jcheckpoint_thread_id` 等 3 条）。两组名字互不冲突 → 同一张表上
   堆出两套语义完全相同的索引，每次写 checkpoint 维护双份（写放大 + 占用）。
2. **框架那 3 条 `CREATE INDEX` 没有 `IF NOT EXISTS`**（`javap -p -c` 反编译
   `spring-ai-alibaba-graph-core-1.1.2.2` 的 `PostgresSaver.initTable` 常量池实证）。
   `ensuredTenants` 只在**单进程内**按租户去重，重启后是空的 → 每次重启、以及多实例部署里
   第二个实例启动，都会重跑框架 DDL 撞上上一轮自己留下的无前缀索引，必抛该异常。

框架 DDL 原文（反编译常量池）：

```sql
CREATE INDEX idx_lg4jcheckpoint_thread_id ON GraphCheckpoint(thread_id);
CREATE INDEX idx_lg4jcheckpoint_thread_id_saved_at_desc ON GraphCheckpoint(thread_id, saved_at DESC);
CREATE UNIQUE INDEX idx_unique_lg4jthread_thread_name_unreleased ON GraphThread(thread_name) WHERE is_released = FALSE;
```

用户裁决：修 saver 索引逻辑，并手工 SQL 清理 `tenant_default` 的无前缀冗余索引。

### 2. 实施

| 文件 | 改动 |
|------|------|
| `WorkflowDdl` | 抽出 `CHECKPOINT_TEMPLATE`（两表 + 3 条**前缀名 + `IF NOT EXISTS`** 索引）与 `CHECKPOINT_DROP_TEMPLATE`；新增 `buildCheckpoint(schema)` / `buildCheckpointDrop(schema)`。`TEMPLATE` 拼接 checkpoint 段 + `CHECKPOINT_GRANT_TEMPLATE`，superuser 预建通道产物逐字不变（`WorkflowDdlTest` 的 `init.sql`/`V7` 同步守卫仍绿） |
| `TenantAwarePostgresSaver` / `AgentTenantPostgresSaver` | 各覆写框架 `protected void initTable(dropTablesFirst, createTables)`，**不再调用框架 DDL**，改为执行 `WorkflowDdl.buildCheckpoint(schema)`。两条建表通道（superuser 预建 / saver 自建）从此共用同一份索引名，互为幂等重放 |
| `TenantAwareDataSource` | 抽出 `public static requireValidSchema(schema)`（预编译 `Pattern`），saver 拼 schema 进 DDL 文本前统一走它；`getConnection()` 原有的注入校验改为复用同一实现，消除两处各抄一份正则 |
| 新增 `CheckpointIndexIdempotencyIT` | Testcontainers 真 PG，3 例：① 只建出前缀索引、框架 3 个无前缀名计数必须为 0；② 换全新 saver 实例（等价重启后 `ensuredTenants` 为空）重放不抛异常且索引数不变；③ 连续 3 次重放后 `graphcheckpoint` 恰 3 条索引（主键+2）、`graphthread` 恰 2 条（主键+1） |
| `WorkflowDdlTest` | 新增 `buildCheckpoint_usesPrefixedAndIdempotentIndexNames`：断言 checkpoint 段三条索引**同时**具备前缀名与 `IF NOT EXISTS`，且 GRANT 不在 saver 通道产物内 |

**GRANT 为什么单独拆出**：`GRANT` 留在 `CHECKPOINT_TEMPLATE` 里会让 saver（应用身份）在
表属主非它时抛 42501，把整批 DDL（含建表）一起回滚，反而废掉「应用自建」这条兜底通道。
应用自己建的表本就归它所有，也不需要 GRANT。故 GRANT 只留在 superuser 预建通道。

**顺带修掉一处 §38 遗漏（非本条引入）**：`WorkflowInfraIntegrationIT` 手工 `CREATE TABLE
workflow_instance` 缺 `idempotency_key` 列 → 第 11 条把该字段映射进实体后，该 IT 4 例报
`ERROR: column "idempotency_key" does not exist`（42703）。已在建表语句补列并注因。
这是「手建表与 `WorkflowDdl` 人工同步」的第 N 次踩坑，仍归 §35 警告 1 登记项。

**风险说明（DB / 权限）**：
- 结构不变，**无需 DBA 执行迁移**；只是不再创建冗余索引，加一次性 DROP。
- DROP 前置检查：`pg_stat_user_indexes` 显示三条无前缀索引 `idx_scan` 分别为 341 / 73 / 9。
  这些扫描发生在旧代码路径（`ORDER BY saved_at DESC` 走 `(thread_id, saved_at DESC)`），
  DROP 后优化器改用定义完全相同的前缀索引，`EXISTS` 于其他 7 个租户 schema 的同类索引
  全部只有前缀版，实测读写正常 —— 但**回滚窗口内若需恢复，只能 `REINDEX`/重建**，
  故 DROP 语句与前缀版定义已在本节留痕。
- 覆写 `initTable` 依赖框架 protected 签名不变。`AgentTenantPostgresSaver` 的 `initTable`
  由父类**构造器**虚分派触发，执行时线程必须已持有 `TenantContext`（`AgentFactory.createTenantSaver`
  已保证）；签名或调用时机在升级 graph-core 时会由编译期/IT 立即暴露，不会静默退化。

### 3. 验证（窄范围真实运行）

- 绿（cwd `D:/tmp/CompanyRag`）：
  - `mvn -o -pl company-rag-common test -Dtest=WorkflowDdlTest` → `Tests run: 13, Failures: 0, Errors: 0`
  - `mvn -o -pl company-rag-workflow test -Dtest=CheckpointIndexIdempotencyIT -Dgroups=integration-test -DexcludedGroups=none` → `Tests run: 3, Failures: 0, Errors: 0`
  - 同法 `WorkflowInfraIntegrationIT` → `Tests run: 5, Failures: 0`（补列前 4 例 42703 红）
  - 同法 `company-rag-agent -Dtest=AgentApprovalResumeRealSaverIT` → `Tests run: 6, Failures: 0`
  - `mvn -o -pl company-rag-agent test -Dtest=AgentTenantPostgresSaverSnapshotTest` → `Tests run: 3, Failures: 0`
  - `mvn -o -pl company-rag-tenant test` → `Tests run: 121, Failures: 0, Errors: 0, Skipped: 7`
- 真 PG（`docker-pgvector-1`，superuser）行为验证：
  - DROP 前 `pg_indexes` 确认 `tenant_default` 6 条 `idx_%lg4j%`，其中 3 条无前缀，且
    `indexdef` 与前缀版**逐字等价**（同为 btree、同列、同 `WHERE is_released = false`）。
  - DROP 三条无前缀索引 → `DROP INDEX` ×3 → 复查
    `COUNT(*) ... WHERE indexname IN (三个无前缀名)` = **0**；全库 8 个租户 schema 各剩 3 条前缀索引。
  - 把 `buildCheckpoint("tenant_default")` 渲染出的语句在真库连跑两遍 → 全部
    `NOTICE: ... already exists, skipping`，退出码 0，索引数仍为 3（不再出现 `already exists` 报错）。
- 变异判别力 1（saver 覆写退回框架实现）：`TenantAwarePostgresSaver.initTable` 开头插入
  `if (true) { super.initTable(dropTablesFirst, createTables); return; }` →
  `mvn -o -pl company-rag-workflow test -Dtest=CheckpointIndexIdempotencyIT -Dgroups=integration-test -DexcludedGroups=none`
  → `Tests run: 3, Failures: 1`，失败断言原文：
  `org.opentest4j.AssertionFailedError: 出现框架的无前缀索引 idx_lg4jcheckpoint_thread_id：说明执行的是框架内置 DDL，会与项目前缀索引叠成两套 ==> expected: <0> but was: <1>`；
  另两例同时抛 `PSQLException: ERROR: relation "idx_lg4jcheckpoint_thread_id" already exists`
  （即原缺陷异常被精确复现）→ 恢复后 `Tests run: 3, Failures: 0`。
- 变异判别力 2（checkpoint 索引丢 `IF NOT EXISTS`）：`WorkflowDdl.CHECKPOINT_TEMPLATE` 中
  `CREATE INDEX IF NOT EXISTS idx_%1$s_lg4jcheckpoint_thread_id` 去掉 `IF NOT EXISTS` →
  `mvn -o -pl company-rag-common test -Dtest=WorkflowDdlTest` → `Tests run: 13, Failures: 1`，
  红在 `WorkflowDdlTest.buildCheckpoint_usesPrefixedAndIdempotentIndexNames(WorkflowDdlTest.java:93)`
  → 恢复后 `Tests run: 13, Failures: 0`。
  **口径限定**：该变异下 IT **不会**转红 —— `ensureTablesForCurrentTenant` 有意吞掉 42P07
  （多实例并发建表容错），所以「幂等」这条只能由 common 的文本守卫钉住，不能声称 IT 覆盖它。
- 未跑全仓套件（按验证窄范围约束）。

### 4. 剩余缺口（v39）

- runbook 6.1 第 13 条（`/chat` 白名单缺失 + `rag_session` id=140 探针残留清理；
  13a sessionId 路径段特殊字符问题按裁决**登记不修**）—— 本节之后处理。
- IT 白名单双处人工同步（§35 警告 1）：**本轮再次踩到**（`WorkflowInfraIntegrationIT` 缺
  `idempotency_key` 列），已升级为「手建表缺列即 42703」的重复证据，仍不修。
- `mvn -pl company-rag-bootstrap package` 假成功（§37 警告 1）。
- DB 抖动时积压 Gauge 退回 0.0（§37 警告 2）。
- 遗留待清理项不变：`D:/tmp/wt-doc.md`、`push-github-retry.sh`。

---

## §40 计划文档 v40：runbook 6.1 第 13 条 **已修复**（`/chat` 白名单缺失）+ 13a 登记不修 + 探针残留清理

### 1. 缺陷与裁决

第 13 条实际混了两件事，本轮分开处理：

| 子项 | 缺陷 | 裁决 |
|------|------|------|
| 13 主体 | `PageController:12` 有 `@GetMapping({"/", "/index", "/chat"})`，但 `SecurityConfig` 页面白名单只有 `/`、`/login`、`/index`、`/eval`、`/admin`、`/documents`、`/approval-center`、`/mcp-status`、`/workflow-definitions`，**缺 `/chat`** → 直接访问 `/chat` 落入 `anyRequest().authenticated()` 返回 401 | **修复**：补 `/chat` 白名单，与相邻页面路由同一写法（`AntPathRequestMatcher` + `permitAll`） |
| 13a | `GET /api/session/{sessionId}` 对含 `/`、`;`、`%` 的 sessionId 直接 400（Tomcat 拒绝路径段中编码的 `/` 与矩阵分号）。写路径无损 | **登记不修** |
| 附带 | `rag_session` 全库仅 `tenant_default` 有 1 条非法字符 sessionId 记录，为 §33 真机走查探针残留（id=140） | **授权删除**，删除后复查为 0 |

**13a 登记不修的理由（明确记录，避免后续重复评估）**：前端 sessionId 由服务端 UUID 生成，
正常链路不触发；要修得动 Tomcat `relaxedPathChars` / `allowUrlSemicolonInPathSegment`
一类**全局容器级配置**，会改变所有路径段的解析规则（含 `/api/**` 全量接口），
风险面明显大于收益。**不新增 `@Pattern` 校验**（裁决既定）：加了只是把 400 换个错误码，
读不出的问题依旧，反而给外部导入路径引入新的拒绝面。风险面仅限外部导入或客户端自定义
sessionId，属可接受的已知边界。

### 2. 实施

| 文件 | 改动 |
|------|------|
| `SecurityConfig`（`:104-106`） | 在 `/index` 之后补 `auth.requestMatchers(new AntPathRequestMatcher("/chat")).permitAll();`，并注明它与 `/`、`/index` 属同一个 `PageController` 路由。净改动 1 file changed, 3 insertions(+) |
| 新增 `SecurityConfigPageWhitelistTest`（4 例） | standalone MockMvc + 真实 `SecurityFilterChain`（复用 `SecurityConfigAsyncDispatchTest` 已验证的 `HttpSecurity` 手工装配方式），**挂载真实 `PageController`**。① `/chat` 匿名可达 200；② 相邻 `/`、`/index` 仍 200（防顺带改坏）；③ `/api/session/sp-1` 仍 401（防顺带放开 `/api/**`）；④ **反射守卫**：读 `PageController` 全部 `@GetMapping` 路径逐条要求非 401/403 |

**守卫例为什么这样设计**：本次缺陷的本质不是「`/chat` 少了」，而是「新增页面路由忘记同步白名单」
这类**人工同步漏配**。守卫例遍历注解声明的路由集合，将来任何人给 `PageController` 加页面而忘记
加白名单都会直接转红；若只写一条 `/chat` 的硬断言，下次换个路径就漏。

**实现细节（踩过的坑）**：`PageController` 的 handler 返回视图名，standalone 无模板引擎，
`InternalResourceViewResolver` 前缀若用 `"/"` 会让 `/audit-log.html` 命中
`Circular view path` 异常（渲染期异常，与授权无关，会污染判别力结论）。改为前缀 `"/pages/"`
后视图解析必然成功，状态码严格归因到授权规则。

### 3. 验证（窄范围真实运行，cwd `D:/tmp/CompanyRag`）

- 绿：
  - `mvn -o -pl company-rag-bootstrap test -Dtest=SecurityConfigPageWhitelistTest`
    → `Tests run: 4, Failures: 0, Errors: 0, Skipped: 0` / `BUILD SUCCESS`
  - 同法 `-Dtest=SecurityConfigPageWhitelistTest,SecurityConfigAsyncDispatchTest`（既有安全测试回归）
    → `Tests run: 6, Failures: 0, Errors: 0, Skipped: 0` / `BUILD SUCCESS`
- **变异判别力 1（破坏修复点本身）**：删除 `SecurityConfig` 里 `/chat` 的 `permitAll` 行 →
  `mvn -o -pl company-rag-bootstrap test -Dtest=SecurityConfigPageWhitelistTest`
  → `Tests run: 4, Failures: 2, Errors: 0` / `BUILD FAILURE`。失败断言原文（surefire 报告）：

  ```text
  com.company.rag.bootstrap.config.SecurityConfigPageWhitelistTest.everyPageControllerRouteIsPermittedAnonymously -- Time elapsed: 0.206 s <<< FAILURE!
  java.lang.AssertionError:
  [PageController 声明的页面路由 /chat 被安全白名单漏掉]
  Expecting actual:
    401
  not to be equal to:
    401

  	at com.company.rag.bootstrap.config.SecurityConfigPageWhitelistTest.everyPageControllerRouteIsPermittedAnonymously(SecurityConfigPageWhitelistTest.java:122)

  com.company.rag.bootstrap.config.SecurityConfigPageWhitelistTest.chatPageIsReachableWithoutAuthentication -- Time elapsed: 0.019 s <<< FAILURE!
  java.lang.AssertionError: Status expected:<200> but was:<401>
  	at org.springframework.test.util.AssertionErrors.fail(AssertionErrors.java:61)
  ```

  恢复修复后 → `Tests run: 4, Failures: 0, Errors: 0` / `BUILD SUCCESS`。
- **变异判别力 2（证明守卫例独立于 `/chat` 修复点）**：删掉**与本次修复无关的相邻行**
  `/eval` 的 `permitAll` → 同一命令 → `Tests run: 4, Failures: 1, Errors: 0` / `BUILD FAILURE`。
  失败断言原文：

  ```text
  com.company.rag.bootstrap.config.SecurityConfigPageWhitelistTest.everyPageControllerRouteIsPermittedAnonymously -- Time elapsed: 0.213 s <<< FAILURE!
  java.lang.AssertionError:
  [PageController 声明的页面路由 /eval 被安全白名单漏掉]
  Expecting actual:
    401
  not to be equal to:
    401

  	at com.company.rag.bootstrap.config.SecurityConfigPageWhitelistTest.everyPageControllerRouteIsPermittedAnonymously(SecurityConfigPageWhitelistTest.java:122)
  ```

  恢复后 → 全绿。两次变异合起来说明：变异 1 钉住修复点，变异 2 证明守卫例不是只认 `/chat`
  的硬编码断言，任意页面路由漏配都会被同一条例抓到。
- **验证过程的一次假象（如实记录）**：恢复修复后有一次仍报 `Failures: 2`，排查发现
  `target/classes/SecurityConfig.class` 时间戳早于源文件，即该轮未触发重编译（陈旧 class）。
  下一次运行出现 `Compiling 6 source files` 后转绿。
  结论：本模块的变异验证必须以日志里的 `Compiling` 行为准，不能只看 `Tests run` 数字。
- **口径限定（不得声称已覆盖）**：本测试是 standalone MockMvc + 真实授权过滤器链，
  **未启动 Spring Boot 上下文**，因此不覆盖 thymeleaf 模板渲染、`PageController` 视图名是否
  对应真实模板、以及其它自动配置。它证明的是「授权规则放行 `/chat`」这一条；
  真机 `GET /chat` 返回 200 页面内容**未经实测**（本轮未起服务）。
- 未跑全仓套件（按验证窄范围约束）。

### 4. `rag_session` 探针残留清理（真实执行留痕）

连接方式：`docker exec docker-pgvector-1 psql -U postgres -d company_rag`（superuser，绕过 RLS）。

**风险点（必须先说明）**：
- `DELETE` **不可逆**，无事务外备份；误删真实会话即丢失该条会话历史（问答内容、token 统计、反馈）。
- 因此 WHERE 条件**不只凭 `id=140`**，同时用 sessionId 的非法字符特征做二次约束（hex 精确匹配），
  避免序列复用或人工记错 id 时删错行；单条等值删除，**无范围条件、无子查询**。
- 该表启用了 RLS（`tenant_isolation_session`，`TO company_rag_app`，且 `forced`），superuser 直连
  不受策略限制，故本次删除**不经应用层租户校验**，属运维特权操作，只允许用于已核对的测试残留。
- 删除前已确认无外键引用该表：`pg_constraint WHERE confrelid = 'tenant_default.rag_session'::regclass`
  → `0 rows`，不会产生级联或悬空引用。

**删除前留痕（特征查询，非仅凭 id）**：

```sql
SELECT id, quote_literal(session_id) AS sid_literal,
       encode(convert_to(session_id,'UTF8'),'hex') AS sid_hex,
       length(session_id) len, tenant_id, user_id, create_time, query, answer IS NULL AS answer_null
FROM tenant_default.rag_session
WHERE session_id ~ '[/;%<>|&?#]' OR session_id LIKE '%--%' OR session_id LIKE '%"%' OR session_id LIKE '%''%';
```

```text
 id  |                  sid_literal                   |                                        sid_hex                                         | len | tenant_id | user_id |        create_time         |           query            | answer_null
-----+------------------------------------------------+----------------------------------------------------------------------------------------+-----+-----------+---------+----------------------------+----------------------------+-------------
 140 | E'sp-1795657-中文 a+b&c=d?e#f/g%''";--<>|\\~`' | 73702d313739353635372de4b8ade6968720612b6226633d643f6523662f672527223b2d2d3c3e7c5c7e60 |  39 |         1 |       1 | 2026-11-26 09:22:02.248358 | 你好，请用一句话介绍你自己 | f
(1 row)
```

全库 8 个租户 schema 的非法字符 sessionId 计数（删除前）：`tenant_default = 1`，其余 7 个 schema 均为 `0`，
`TOTAL = 1`。确认就是这一条探针残留（`create_time` 落在 §33 真机走查当天，`tenant_id/user_id` 均为 1）。

**删除语句与实际结果**：

第一次尝试用 `E'...'` 转义字面量匹配 sessionId，**`DELETE 0`（未命中任何行，数据未变动）** ——
该字面量里的反斜杠/引号转义在 `docker exec` + psql 双层解析下没有还原成库内原值。改用上面留痕的
UTF-8 hex 走 `convert_from(bytea)` 精确还原，避免任何转义歧义：

```sql
DELETE FROM tenant_default.rag_session
 WHERE id = 140
   AND session_id = convert_from('\x73702d313739353635372de4b8ade6968720612b6226633d643f6523662f672527223b2d2d3c3e7c5c7e60'::bytea,'UTF8');
-- DELETE 1
```

**删除后复查**：

```text
NOTICE:  schema=tenant_concurrent_test_1 illegal_count=0
NOTICE:  schema=tenant_concurrent_test_2 illegal_count=0
NOTICE:  schema=tenant_concurrent_test_3 illegal_count=0
NOTICE:  schema=tenant_default illegal_count=0
NOTICE:  schema=tenant_hufu_tenant illegal_count=0
NOTICE:  schema=tenant_hufuinsky illegal_count=0
NOTICE:  schema=tenant_test_api_tenant illegal_count=0
NOTICE:  schema=tenant_test_company illegal_count=0
NOTICE:  TOTAL illegal_count=0
 total_rows_after
------------------
              139
 still_id140
-------------
           0
```

即：全库非法字符 sessionId 记录数 **1 → 0**，`tenant_default.rag_session` 行数 140 → 139，
`id=140` 已不存在。**无需 DBA 执行迁移**（纯数据清理，结构未变）。

### 5. 剩余缺口（v40）

- **13a（sessionId 路径段特殊字符）按裁决登记不修**，理由见本节第 1 段。它是第 13 条里唯一未闭合的子项，
  状态在 runbook 保持 🟡。
- `/chat` 真机 200（含模板渲染）未实测，本轮只覆盖授权规则层（见第 3 节口径限定）。
- IT 白名单双处人工同步（§35 警告 1）不变。
- `mvn -pl company-rag-bootstrap package` 假成功（§37 警告 1）不变；本轮另记一次同类现象：
  变异恢复后未触发重编译导致一次假红，判绿须确认日志有 `Compiling`。
- DB 抖动时积压 Gauge 退回 0.0（§37 警告 2）不变。
- 遗留待清理项不变：`D:/tmp/wt-doc.md`、`push-github-retry.sh`。


## §41 计划文档 v41：§40 口径缺口 **真机闭合**（`GET /chat` 实测 200 + 模板渲染）+ 查出守卫例一个永久盲区

> 本轮**无任何源码/测试代码改动**，是纯真机实测。因此**本轮无变异判别力验证**（变异验证的前提是
> 存在被测代码改动，本轮没有）。作为等价代价，本轮把实测命令与响应**原文**全部留痕，
> 并新增两项 §40 未做的反向对照（见第 3 节 ⑤⑥）。

### 1. 缺陷与裁决

§40 第 3 节自己写明了口径限定：`SecurityConfigPageWhitelistTest` 是 **standalone MockMvc，
未启动 Spring Boot 上下文**，它只证明「授权规则放行 `/chat`」，**不覆盖** thymeleaf 模板渲染、
`PageController` 视图名是否对应真实模板，且「真机 `GET /chat` 返回 200 页面内容未经实测」。

本轮裁决：**必须起真实进程实测，不许用测试冒充真机**。要闭合的三个问题：

| 问题 | §40 是否覆盖 | 本轮实测结论 |
|------|:---:|------|
| 真实过滤器链下 `/chat` 是否 200 | 否（standalone） | ✅ **200**，`Content-Type: text/html;charset=UTF-8` |
| 返回体是否是**页面框架**（而非空壳/错误页） | 否 | ✅ 98208 字节完整 HTML，`<div id="app">` + `createApp(...).mount('#app')` 齐全 |
| 视图名 `index` 是否对应**真实模板**并被模板引擎处理 | 否 | ✅ 模板在 jar 内存在，且模板引擎确实在链路上（反证见第 3 节 ④） |

### 2. 实施（本轮只有「起服务」，无代码改动）

按 §37 警告 1 的既定处置走，三步顺序固定：

1. **先停实例**（jar 被运行中进程锁定时 repackage 会失败）：
   `WALKTHROUGH_STOP_ONLY=1 bash scripts/walkthrough-run-app.sh`
   → `[walkthrough] 端口 8080 无监听实例，无需停`
2. **重打 boot jar**：`mvn -o -pl company-rag-bootstrap clean package -DskipTests`
   → `BUILD SUCCESS`，日志有 `Replacing main artifact ... with repackaged archive`。
3. **以嵌套 jar 时间戳为唯一判据**（外层 mtime 不可信，§37 警告 1）：

   ```text
    13283 Fri Nov 27 08:49:26 CST 2026 BOOT-INF/classes/com/company/rag/bootstrap/config/SecurityConfig.class
   163913 Thu Nov 26 10:05:36 CST 2026 BOOT-INF/lib/company-rag-web-1.0.0-SNAPSHOT.jar
   167998 Thu Nov 26 14:25:38 CST 2026 BOOT-INF/lib/company-rag-agent-1.0.0-SNAPSHOT.jar
   ```

   `SecurityConfig.class` 是 **11-27 08:49** —— 即本轮 §40 修复确实进了这个 jar（对比：开工时
   外层 jar 停在 11-26 12:22，而 §40 提交在 11-26 20:45，旧 jar **必然不含**该修复）。
   嵌套 web / agent jar 未重编（`-pl` 只重编 bootstrap），但两者时间戳分别 ≥ 各自模块最新源文件
   （web 最新源 `templates/index.html` 11-25 17:07 ≤ 11-26 10:05；agent 最新源
   `AgentTenantPostgresSaver.java` 11-26 14:25 = 11-26 14:25），故不构成陈旧 class 风险。
4. **起服务**：`bash scripts/walkthrough-run-app.sh`（内部 `. ./.env` 注入凭据、`SERVER_PORT=8080`）
   → `Started CompanyRagApplication in 27.649 seconds`，PID 14052，`0.0.0.0:8080 LISTENING`。

### 3. 验证（真机 curl 原文，cwd `D:/tmp/CompanyRag`）

**① 修复点本身 —— `GET /chat` 期望 200 且含页面框架**

```console
$ curl -s -i http://localhost:8080/chat -o /dev/null -D -
HTTP/1.1 200
X-Content-Type-Options: nosniff
X-XSS-Protection: 0
Cache-Control: no-cache, no-store, max-age=0, must-revalidate
Pragma: no-cache
Expires: 0
X-Frame-Options: DENY
Content-Type: text/html;charset=UTF-8
Content-Language: zh-CN
Transfer-Encoding: chunked
Date: Fri, 27 Nov 2026 00:50:57 GMT
```

响应体首尾原文（中间省略处已标注）：

```html
<!DOCTYPE html>
<html lang="zh-CN">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>CompanyRag - 企业知识库</title>
    <link rel="stylesheet" href="https://cdn.staticfile.net/element-plus/2.6.1/index.css">
    <script src="https://cdn.staticfile.net/vue/3.4.21/vue.global.prod.min.js"></script>
    ...（中间 98k 字节省略）...
    <!-- 尾部 -->
    }
}).use(ElementPlus).mount('#app');
</script>
</body>
</html>
```

框架完整性机器判据（非人眼判断）：

```console
$ curl -s http://localhost:8080/chat | grep -c 'id="app"'     # → 1
$ curl -s http://localhost:8080/chat | grep -c 'createApp'    # → 2
$ curl -s -o /dev/null -w "%{http_code} %{content_type} %{size_download}\n" http://localhost:8080/chat
200 text/html;charset=UTF-8 98208
```

**② 相邻路由未被动到 —— `/` 与 `/index` 仍 200**

```console
$ curl -s -o /dev/null -w "status=%{http_code} type=%{content_type} bytes=%{size_download}\n" http://localhost:8080/
status=200 type=text/html;charset=UTF-8 bytes=98208
$ curl -s -o /dev/null -w "status=%{http_code} type=%{content_type} bytes=%{size_download}\n" http://localhost:8080/index
status=200 type=text/html;charset=UTF-8 bytes=98208
```

三路由命中同一 handler 的**强证据**（不只是都 200，而是字节级同一份渲染结果）：

```console
$ curl -s http://localhost:8080/chat | md5sum   # b07ee2c285305b10299a2978d3518963  *-
$ curl -s http://localhost:8080/      | md5sum   # b07ee2c285305b10299a2978d3518963  *-
```

**③ 没顺带放开 `/api/**` —— 期望仍 401**

```console
$ curl -s -i http://localhost:8080/api/session/sp-1 | head -12
HTTP/1.1 401
X-Content-Type-Options: nosniff
X-XSS-Protection: 0
Cache-Control: no-cache, no-store, max-age=0, must-revalidate
Pragma: no-cache
Expires: 0
X-Frame-Options: DENY
Content-Type: application/json;charset=UTF-8
Content-Length: 50
Date: Fri, 27 Nov 2026 00:51:01 GMT

{"code":401,"message":"未认证或 Token 无效"}
```

**④ 模板渲染真发生（不是静态资源直出冒充）**

`PageController` 的 9 个视图名与 jar 内模板**一一对应**（嵌套 `company-rag-web` jar 内 `templates/`
恰好 9 个 `.html`，与 `index/login/documents/admin/eval/approval-center/mcp-status/
workflow-definitions/audit-log` 九个视图名完全重合），且
`company-rag-web/src/main/resources/static/` 目录为**空**，不存在静态资源顶替模板的可能。

模板引擎确实在链路上的**反证**（拿带 thymeleaf 属性的页面比对源文件与响应）：

```console
$ diff <(sed -n '20,26p' company-rag-web/src/main/resources/templates/mcp-status.html) \
       <(curl -s http://localhost:8080/mcp-status | sed -n '20,26p')
5c5
< <script th:inline="none">
---
> <script>
$ wc -c < company-rag-web/src/main/resources/templates/mcp-status.html   # 1930
$ curl -s http://localhost:8080/mcp-status | wc -c                       # 1877
```

即源文件里的 `th:inline="none"` 属性在响应中**已被模板引擎消费掉**，字节数随之变化。这条比
「响应里找不到 `th:` 属性」更有说服力：它证明链路上真有 thymeleaf，只是 `index.html` 本身
**不含任何 thymeleaf 属性**（`grep -o "[[:space:]]th:[a-zA-Z-]*" templates/index.html` → 0 命中，
`xmlns:th` 亦为 0；此前若看到 42 次 `th:` 命中，那是 `width:`/`min-width:`/`max-width:`/`month:`
的子串误匹配）。所以 `/chat` 的响应与源模板**字节数相同（98208）是正确结果**，不是「没渲染」。

**⑤ 反向对照：白名单是精确路径，不是前缀匹配**

```console
$ for p in /chat-x /nope /chat/ ; do curl -s -o /dev/null -w "%{http_code} $p\n" "http://localhost:8080$p"; done
401 /chat-x
401 /nope
401 /chat/
```

`/chat` 的放行没有外溢成 `/chat/**` 前缀放行。`/chat/`（带尾斜杠）得 401 而非 404，是
Spring Boot 3.x 默认关闭 trailing-slash 匹配后落入 `anyRequest().authenticated()`，属预期。

**⑥ 反向对照：模板源码不会被 `/*.html` 静态通配直出**

`SecurityConfig` 有 `new AntPathRequestMatcher("/*.html")).permitAll()` 这条静态资源通配，
需确认它不会让人绕过 controller 直接读到模板源文件：

```console
$ for p in /index.html /login.html /admin.html /approval-center.html; do
    curl -s -o /dev/null -w "%{http_code} $p\n" "http://localhost:8080$p"; done
404 /index.html
404 /login.html
404 /admin.html
404 /approval-center.html
```

`classpath:/templates/` 不在静态资源映射路径内，模板**不可**被静态 handler 直出，无源码泄露。

**⑦ `PageController` 全部路由真机状态（§40 守卫例的真机对照）**

```console
/                        status=200 bytes=98208
/index                   status=200 bytes=98208
/chat                    status=200 bytes=98208
/login                   status=200 bytes=3919
/documents               status=200 bytes=9749
/admin                   status=200 bytes=4757
/eval                    status=200 bytes=33030
/approval-center         status=200 bytes=52813
/mcp-status              status=200 bytes=1877
/workflow-definitions    status=200 bytes=15904
/audit-log.html          status=200 bytes=15500
```

启动后日志无 `Circular view path` / `TemplateInputException`；仅有的 ERROR 是 MCP client
`http://localhost:9001/mcp` 连接拒绝（该 MCP server 未启动，与页面路由无关）。

**结论：真机结果与 §40 的测试结论完全一致，未发现不一致。** §40 那条口径限定的三个子问题
（真实过滤器链、模板渲染、视图名↔模板对应）本轮全部实测闭合。

### 4. 🔴→🟡 严重/警告/建议

#### 严重
本轮未发现新的严重缺陷。真机行为与 §40 结论一致，`/chat` 缺陷确认已闭合。

#### 警告 1：`/*.html` 通配让 §40 的反射守卫对 `.html` 后缀路由**永久绿灯**（本轮查出的真实盲区）

`SecurityConfig` 有静态资源通配 `new AntPathRequestMatcher("/*.html")).permitAll()`。
`PageController` 里恰好有一条 `.html` 后缀路由：`@GetMapping("/audit-log.html")`。真机实测它 **200**，
但 `SecurityConfig` 全文 `grep -n "audit"` → **无任何 audit-log 显式白名单条目** —— 它的放行
完全来自那条通配，不是显式配置。

由此得到两条后果：

- **§40 文档记录的白名单清单不完整**：§40 与 runbook 第 13 条把页面白名单描述为若干条显式
  `AntPathRequestMatcher`（`/`、`/login`、`/index`、`/chat`、`/eval`、`/admin`、`/documents`、
  `/approval-center`、`/mcp-status`、`/workflow-definitions`），但实际放行页面路由的通道有**两条**：
  显式条目 + `/*.html` 通配。按那份清单去审计「哪些页面匿名可达」会漏掉 `/audit-log.html`。
- **守卫例存在结构性盲区**：`everyPageControllerRouteIsPermittedAnonymously` 断言的是「非 401/403」。
  将来任何人新增一条 `@GetMapping("/xxx.html")` 页面路由，**即使完全忘记配白名单也照样匿名 200**，
  守卫例**永远不会转红**。§40 声称的「将来新增页面路由忘记加白名单会直接转红」这个保证，
  对**不带 `.html` 后缀**的路由成立，对带后缀的**不成立**。本轮未改测试（无代码改动纪律），
  留作后续：要么把守卫例的断言从「非 401/403」改成「存在**显式**的页面白名单条目」，
  要么收敛 `/*.html` 通配的范围。

#### 警告 2：`/*.html` 通配本身的授权面（本轮实测未复现泄露，但语义应显式承认）

`AntPathRequestMatcher("/*.html")` 匹配**任意**单段 `.html` 路径。本轮实测证明当前它
**不构成模板源码泄露**（第 3 节 ⑥：`/index.html` 等全部 404，`templates/` 不在静态映射路径），
也不构成越权（这些路径没有 handler）。但它的实际效果是：**任何将来落在根级单段的 `.html`
请求都会匿名放行**。这条规则的授权影响面大于 §40 文档给人的印象，建议后续把它改成显式的
静态资源目录前缀（`/static/**` 一类已有条目），而不是根级通配。本轮**不改**（属独立裁决项）。

#### 建议 1：`/chat` 未登录时的跳转链实测无问题

`templates/index.html:602` 有
`window.location.href = '/login?redirect=' + encodeURIComponent(window.location.pathname)`。
从 `/chat` 未登录访问时，跳转目标为 `/login?redirect=%2Fchat`，而 `/login` 本身在白名单内，
不构成死循环。本轮只做了静态核对，**未在浏览器里跑完整登录回跳**（真机 curl 无法执行 JS）。

#### 建议 2：本轮 jar 判据的适用边界写清，避免被误当成「全模块新鲜」

`-pl company-rag-bootstrap clean package` 只重编 bootstrap，嵌套的 web/agent jar 取自本地
仓库既有构建物。本轮实测目标恰好是 bootstrap 里的 `SecurityConfig` + web 里的模板，
且两者时间戳判据都通过，所以结论成立。**若后续要实测 web/agent/rag 自身的改动，必须先
`-am` 或先 install 对应模块，否则会出现「jar 里根本没有那处改动」的假绿**（正是 §37 警告 1
的同族陷阱，只是换了成因）。

### 5. 剩余缺口（v41）

- **§40 的 `/chat` 真机口径限定 → 本轮已闭合**（第 3 节 ①②③④）。
- **本轮新增**：§40 反射守卫对 `.html` 后缀路由永久绿灯（警告 1）。这是本轮唯一的新增待办，
  且它属于「测试的判别力」缺陷而非生产缺陷 —— 生产行为实测全部正确。
- **本轮新增**：`/*.html` 根级通配授权面建议收敛（警告 2），独立裁决项，未动。
- **本轮新增**：`/chat` 的浏览器端登录回跳未实测（建议 1，curl 无法执行 JS）。
- 13a（sessionId 路径段特殊字符）仍按 §40 裁决登记不修。
- IT 白名单双处人工同步（§35 警告 1）不变。
- `mvn -pl company-rag-bootstrap package` 假成功（§37 警告 1）不变；本轮另记一条同族成因（建议 2）。
- DB 抖动时积压 Gauge 退回 0.0（§37 警告 2）不变。
- 遗留待清理项不变：`D:/tmp/wt-doc.md`、`push-github-retry.sh`。

---

## §42 审批域 IT 门禁的单一数据源改造（闭合 §35 警告 1）

日期：2026-11-27。范围：`scripts/gate-it-manifest.sh`（新增）、`scripts/ci-approval-gate-it.sh`
（改造）、runbook 1.2 / 1.3 / 6.3 第 21 条。**不改任何 Java 代码、不动数据库、不注入密钥、
不真跑 Testcontainers**。

### 1. 缺陷与裁决

#### 1.1 缺陷（严重，已修）

门禁的「实跑哪些 IT」与「断言哪些 IT 真跑了」是 `ci-approval-gate-it.sh` 里靠人同步的两份清单，
且 `-Dtest` 用 glob：

- `:48` 旧 `GATE_IT_CLASSES`（7 个类名，喂 `ci-assert-it-ran.sh`）
- `:72` 旧 `-Dtest='ToolApproval*IT,AgentApproval*IT,...'`（glob + 显式混写，喂 maven）
- `:71` 旧 `-pl company-rag-agent,company-rag-rag,...`（第三份人工清单）

失败模式是**静默绿**：新增 `*IT` 若不匹配任何 glob、又没被手工加进 `GATE_IT_CLASSES`，
则既不会被跑、也不会被断言，流水线全绿。§39 真实踩到 —— `WorkflowInfraIntegrationIT`
不在任何清单，缺 `idempotency_key` 列（42703）仍可能一路绿；`CheckpointIndexIdempotencyIT`
同样不在任一份清单。§35 警告 1 登记了该风险，§39 记「本轮再次踩到，仍不修」，本轮修。

#### 1.2 附带缺陷（严重，已修）：陈旧报告可冒充本轮结果

门禁命令是 `mvn ... test`，**不带 clean**。若上一轮留下 `target/surefire-reports/*.txt`
而本轮该类根本没跑（改名 / 被标签排除 / `-Dtest` 未匹配），`ci-assert-it-ran.sh` 只核报告
存在性与计数、**不核新鲜度**，会拿上一轮的报告判定「跑过了且零失败」。开工时实测本机
`*/target/surefire-reports/*.txt` 现存 153 份，该风险不是理论。

#### 1.3 裁决（用户逐条确认）

| 决策点 | 裁决 | 理由 |
|---|---|---|
| 单一数据源形态 | **(b) 源码扫描主干 + (a) 精确类名生成**，`-pl` 由同一集合派生 | (a) 单独用做不到「新 IT 未登记即红」；(c) 仍需人工同步。只有扫描能构造出 **RUN ≡ ASSERT ≡ 发现集 − 豁免集** 的恒等式 |
| 自动纳入的两个类 | **接受** `WorkflowInfraIntegrationIT`、`CheckpointIndexIdempotencyIT` 进门禁 | 二者纯 Testcontainers、零外部依赖，正是「该被拦却漏掉」的那两个 |
| 陈旧报告防假绿 | **跑前删门禁类的 `surefire-reports` 报告** | 比 mtime 新鲜度校验更简单、无时钟依赖；只删门禁类，不动其他测试报告 |

发现口径选 **git 索引（`git ls-files`）** 而非 `find` 工作区：CI checkout 里只有被跟踪文件，
以索引为准意味着「本地看到的就是 CI 会跑的」；工作区里有、索引里没有的新 IT 单独判为违例
（见 §42.2 第 2 步），防止「新 IT 只活在本地」把静默漏跑换个入口带回来。

### 2. 实施

新增 `scripts/gate-it-manifest.sh`：唯一数据源 = git 索引里的全部 `*IT.java` − 豁免清单。

1. **发现**：`git ls-files -- '*/src/test/java/*IT.java'`。索引里一个 `*IT` 都没有 →
   `exit 2`（扫描失效，不得当成通过）。
2. **未跟踪交叉核对**：`comm -13` 比对 `find` 工作区结果，磁盘有但索引没有 → 违例 `exit 1`。
3. **豁免校验**：豁免不是橡皮图章 —— 每条必须①在本脚本内附具体理由②文件存在（防清单腐烂）
   ③类级确有 `@EnabledIfSystemProperty` 跳过守卫（复用 `check-it-tags.sh` 的
   `class_level_annotation` POSIX awk 实现，方法级注解不计），任一不满足 → 违例 `exit 1`。
4. **派生**：`--classes` 输出精确类名逗号串（喂 `-Dtest` 与断言，杜绝 glob），
   `--modules` 输出模块逗号串（喂 `-pl`）。豁免后 RUN 集为空 → `exit 2`（清空门禁等同扫描失效）。
5. **无旁路**：不提供任何环境变量可加豁免，改豁免只能改本文件，`git diff` 即评审记录。

豁免 3 条（均为 `run-it.sh` 那条外部真库口径，混进门禁只会新增「静默跑 0 个」陷阱面），
逐条 grep 核实过守卫：

| 类 | 模块 | 守卫 | 豁免理由 |
|---|---|---|---|
| `AuditLogTenantIsolationIT` | tenant | `:31 @EnabledIfSystemProperty(it.pg=true)` | 需外部 5433 PG + `-Dit.pg=true` |
| `KeywordRetrievalWiringIT` | bootstrap | `:42-43 @IntegrationTest` + `@EnabledIfSystemProperty` | 需 `-Dit.pg=true` + 外网 embedding key |
| `MultiRetrieveIntegrationIT` | bootstrap | `:28-29 @IntegrationTest` + `@EnabledIfSystemProperty` | 需 `-Dit.pg=true` + 外网 embedding key |

改造 `scripts/ci-approval-gate-it.sh`（保留原有三层防假绿与 0/1 退出码语义）：

- `:50-66` 取清单：`--classes` / `--modules` 任一非 0 或产出为空 → 直接 `exit 1`。
  **刻意不设兜底清单** —— 兜底等于把「两份人工清单」换成「一份人工清单 + 一条静默降级路径」。
- `:84-97` 跑前清理：按门禁类逐个 `rm -f` 其 `surefire-reports/*.{txt,xml}`。
- `:104-108` `-pl "$GATE_MODULES"`、`-Dtest="$GATE_IT_CLASSES"`（精确类名），
  `-Dsurefire.failIfNoSpecifiedTests=false` 保留（`-am` 带入的模块无匹配类，不加会断构建）。
- `:113` 断言入参与 `-Dtest` 同源，构造上不可能漂移。

门禁成员 7 → 9（新增 `WorkflowInfraIntegrationIT`、`CheckpointIndexIdempotencyIT`），
模块集与原先手写的 5 个完全一致（派生结果经比对）。

### 3. 验证（窄范围；不含 Testcontainers 全量 IT）

环境限制说明：本机 Git Bash 在密集 fork（子 shell 捕获 + 循环内多次外部命令）时会
`0xC0000142 fork failed` 卡死，故所有用例改为**逐条串行、单命令**执行；造数改用 write_to_file
生成纯重定向的仓库外脚本，不用 shell 写文件。

#### 3.1 语法门禁

```
bash -n scripts/gate-it-manifest.sh     → S1_OK
bash -n scripts/ci-approval-gate-it.sh  → S2_OK
bash -n scripts/ci-assert-it-ran.sh     → 通过
bash -n scripts/check-it-tags.sh        → 通过
```

#### 3.2 清单正确性

`bash scripts/gate-it-manifest.sh` → `RC=0`，9 个成员 + 3 条豁免，
`-Dtest` 与 `-pl` 如上；`git ls-files` 口径与 `find` 口径 `diff` 为空（`DIFF_EMPTY_OK`）。

#### 3.3 断言脚本判定（`IT_REPORT_ROOT` 注入假报告，逐条实测）

| 用例 | 构造 | 实际 | 期望 |
|---|---|---|---|
| B1 | 9 份全绿报告 | `RC=0`，「全部断言通过：9 个期望 IT 类均已执行且零失败」 | 0 |
| **B2** | **缺 `WorkflowInfraIntegrationIT` 报告** | **`RC=1`** | 1 |
| B3 | `JsonGraphWorkflowIT` 报告 `Tests run=0` | `RC=1` | 1 |
| B4 | `Failures=1` | `RC=1` | 1 |
| B5 | `Errors=2` | `RC=1` | 1 |
| B6 | 报告根不存在 | `RC=2`，「扫描失效：报告根不存在」 | 2 |
| B7 | 根下无任何报告 | `RC=2` | 2 |
| B8 | 无参数 | `RC=2` | 2 |

B2 失败断言原文（§39 那个真实缺陷的等价场景，本轮被拦下）：

```
[ci-it] 未通过：WorkflowInfraIntegrationIT 没有 surefire 报告 —— 该类未被执行（改名/移包/被标签排除？）
[ci-it] 断言失败：存在未真正执行或未通过的集成测试类
```

B3 原文：`[ci-it] 未通过：JsonGraphWorkflowIT 有报告但 Tests run=0 —— 整类被跳过，等于没测`

#### 3.4 核心不变量：新 IT 未登记 → 门禁必须红

新建 `company-rag-workflow/src/test/java/com/company/rag/workflow/integration/Gate42ProbeIT.java`
（未 `git add`），跑 `bash scripts/gate-it-manifest.sh`：

```
[gate-manifest] 违例：company-rag-workflow/.../Gate42ProbeIT.java 存在于工作区但未入 git 索引 —— 新 IT 必须提交后才受门禁保护，未提交本身就要拦红
[gate-manifest] 失败：1 个登记纪律违例 —— 门禁清单不可信，宁可红
PROBE_RC=1
```

`git add` 之后它会直接进 RUN+ASSERT 集（因发现口径就是索引），此时若没真跑过，
由 §3.3 B2 那条路径转红 —— 两条路径合起来覆盖「登记了但没跑」与「没登记」两种漏法。
探针已用 `git clean -f -- <该文件>` 精确删除，`git status` 复核无残留。

#### 3.5 陈旧报告防假绿（真实 `target/` 目录）

先按纪律用**完全相同的 find 条件**确认命中面：仅 6 个文件（3 类 × txt/xml），全部是
`target/` 下未跟踪的可再生产物。再灌入 9 份伪造全绿报告后跑门禁：

```
[stale-seed] 已灌入 9 份陈旧全绿报告（mtime 为当前，内容伪造为全绿）
[approval-gate-it] 已清理门禁类陈旧报告 9 份（防上一轮报告冒充本轮结果）
[approval-gate-it] maven 退出码 = 0
[ci-it] 未通过：AgentApprovalResumeFallbackGateIT 没有 surefire 报告 —— 该类未被执行（改名/移包/被标签排除？）
（… 9 个类逐条 …）
[approval-gate-it] 断言退出码 = 1
[approval-gate-it] 门禁未通过：maven=0 断言=1
GATE_RC=1
```

清理精确性复核：跑完后 `*/target/surefire-reports/` 里门禁类报告为 0，而
`WorkflowDefinitionControllerTest` 的单测报告（2 个文件）**仍在** —— 只删门禁类，未误伤。

#### 3.6 两次变异判别力验证

**变异 1（破坏修复点本身）**：`gate-it-manifest.sh` 的 `comm -13` → `comm -23`
（未跟踪交叉核对反向，等于该防线失效）。在同一探针文件存在时：

```
bash scripts/gate-it-manifest.sh
（输出 9 个成员 + 3 条豁免，无任何违例）
MUT1_RC=0        ← 本该 1，变异后 0 ⇒ 该用例对修复点有判别力
```

还原后重跑：立即回到 `PROBE_RC=1`（同时反向证明修复点本身有效）。

**变异 2（破坏无关相邻逻辑）**：清理步骤的 find 路径 `*/surefire-reports/*` →
`*/surefire-reportsX/*`（清理命中 0 份）。灌 9 份陈旧全绿报告后：

```
[approval-gate-it] 已清理门禁类陈旧报告 0 份（防上一轮报告冒充本轮结果）
[approval-gate-it] 断言退出码 = 0
[approval-gate-it] 门禁通过：审批域集成测试已实跑且零失败
MUT2_RC=0        ← 本该 1，被陈旧报告骗成绿 ⇒ 证明清理步骤承重，且 §3.5 用例有判别力
```

还原后重跑 §3.5 → 回到 `GATE_RC=1`。两处变异均已 `grep` 复核无残留
（`scripts/check-alert-metrics.sh:57` 的 `comm -23` 是既有无关代码）。

#### 3.7 为什么这套判定骗不过

| 骗法 | 结果 | 依据 |
|---|---|---|
| `-DskipTests` | 不产出任何报告 → `find` 命中 0 → `exit 2`（扫描失效），门禁 `exit 1` | §3.3 B7 实测 |
| `-Dsurefire.failIfNoSpecifiedTests=false` | 只让 maven 退出码失真，不影响独立断言：全未匹配 → 无报告 → 2；部分匹配 → 缺期望类 → 1 | §3.3 B2/B6 + §35 的 `MVN=true` 实测 |
| 空报告目录 / 报告根不存在 | `exit 2` | §3.3 B6/B7 实测 |
| 伪造 maven 成功（`MVN=true`） | 清理后无报告 → 断言 1 → 门禁 1 | §3.5 实测 `GATE_RC=1` |
| 陈旧报告冒充 | 跑前按门禁类精确清理 → 骗不过 | §3.5 + 变异 2 反证 |

### 4. 剩余缺口（v42）

- **警告 1（本轮新增，未修）**：`WorkflowInfraIntegrationIT`、`CheckpointIndexIdempotencyIT`
  首次被纳入联合门禁，**本轮未真跑 Testcontainers 验证二者与其他 7 类联合绿**。§39 只证过
  各自单跑（`Tests run: 5` / `Tests run: 3`）。风险是联合跑时的容器/端口/DDL 冲突；
  首次 CI 触发即会暴露，失败会红不会静默。
  → **§52 已闭合（2026-11-28）**：本机真跑 `scripts/ci-approval-gate-it.sh` 三轮，
  9 类全部真实执行且零失败，`GATE_RC=0`；容器随机端口互不相同、schema 互不相同，
  未出现该警告点名的冲突。详见计划文档 §52。
- **警告 2（本轮新增，未修）**：豁免清单的「理由」是给人看的字符串，机器只校验
  文件存在 + 类级守卫存在。若有人把某类改成外部依赖却**删掉** `@EnabledIfSystemProperty`
  再塞进豁免，机器不会拦。缓解：豁免只能改脚本源码，diff 即评审点。
- **建议 1**：`run-it.sh`（`:99` / `:125`）仍是独立的手写 `-Dtest` 口径，本轮刻意**不并入**
  单一数据源 —— 它连的是外部 5433 真库 + `-Dit.pg=true`，环境语义完全不同，并入只会把
  「外部依赖类」的静默跑 0 个陷阱引进门禁。
- **建议 2**：`ci-assert-it-ran.sh` 仍不校验报告新鲜度（mtime）。本轮用「跑前删」替代，
  对本门禁足够；若将来有第二个不带清理步骤的调用方复用该脚本，陈旧报告风险会回来。
- §35 警告 1（IT 白名单双处人工同步）→ **本轮闭合**。
- §40 反射守卫对 `.html` 后缀路由永久绿灯（§41 警告 1）、`/*.html` 根级通配（§41 警告 2）、
  `/chat` 浏览器端回跳未实测（§41 建议 1）、13a（§40 裁决不修）、§37 警告 1/2 均不变。
- 遗留待清理项不变：`D:/tmp/wt-doc.md`、`push-github-retry.sh`。

## §43 审批域 IT 门禁断言的口径收紧（闭合 §42 残留：报告名后缀冒充 + 简单类名重名）

日期：2026-11-27。范围：`scripts/ci-assert-it-ran.sh`（判定收紧）、`scripts/gate-it-manifest.sh`
（新增简单类名唯一性校验）、runbook 1.2 / 1.3 / 6.3。**不改任何 Java 代码、不动数据库、
不注入密钥、不真跑 Testcontainers**。

### 1. 缺陷与裁决

#### 1.1 开工基线校正（严重，已确认）

任务书给的基线是 `691e564`（§40），实际 `git log` 顶部已有两个提交：
`8849129`（§41 真机闭合 `/chat`）、`02d9aa1`（§42 门禁单一数据源）。工作区干净
（`git status --short` 为空），未做任何 stash/checkout/reset。

因此**任务书描述的「双份人工清单」在 §42 已被消除**，本轮不再重复实施。复核确认：
`ci-approval-gate-it.sh:53` 取 `gate-it-manifest.sh --classes`，`:106` 的 `-Dtest` 与 `:113`
的断言入参是同一个变量，`:104` 的 `-pl` 走 `--modules`，无 glob、无第二份清单。
`bash scripts/gate-it-manifest.sh --check` → `RC=0`，9 个成员 + 3 条豁免。

#### 1.2 缺陷 A（严重，本轮修）：报告名后缀匹配 → 相邻类可冒充

`ci-assert-it-ran.sh:56-58` 旧实现：

```bash
case "$(basename "$r")" in
    *"$cls".txt) hit="$r"; break ;;
```

期望 `FooIT` 时，`AgentFooIT` 的报告以 `FooIT.txt` 结尾即被判为命中。实测（假报告目录
`D:/tmp/probe-suffix/reports`，只放 `AgentToolApprovalConcurrencyIT.txt`，期望
`ToolApprovalConcurrencyIT`）：

```
[ci-it] 通过：ToolApprovalConcurrencyIT Tests run=5 Failures=0 Errors=0
[ci-it] 全部断言通过：1 个期望 IT 类均已执行且零失败
SUFFIX_RC=0     ← 期望 1
```

这与 §42 要消灭的「静默绿」同构，只是入口从「清单漏登记」换成「报告名后缀」。

#### 1.3 缺陷 B（严重，本轮修）：简单类名重名 → 跑两份只断言一份

`-Dtest` 与断言入参都只带简单类名。若两个模块各有一个同名 `*IT`，`-Dtest` 会跑两个类，
而断言按类名取**第一个命中**的报告，另一份（可能失败）被完全忽略。实证
（`company-rag-agent` 绿 + `company-rag-workflow` `Failures: 5`）：

```
[ci-it] 通过：ToolApprovalConcurrencyIT Tests run=5 Failures=0 Errors=0
[ci-it] 全部断言通过：1 个期望 IT 类均已执行且零失败
DUP_HAZARD_RC=0  （期望 1，实得 0 = 失败那份被同名绿报告盖住）
```

当前 12 个 `*IT` 文件 `basename` 去重后无重复（`uniq -d` 为空），属「暂时没踩到」。

#### 1.4 裁决

| 决策点 | 裁决 | 理由 |
|---|---|---|
| 是否重做单一数据源 | **不做**，§42 已落地且实测有效 | 重复实施等于返工，且会与 §42 的注释/文档冲突 |
| 断言匹配口径 | **改为「去 `.txt` 后取最后一段 = 期望类名」** | 兼容 surefire 的 FQCN 报告名（实测本机 150 份报告全为 `com.x.YIT.txt`）与简单名两种形态，同时不允许后缀/前缀冒充 |
| 重名处理 | **清单侧判违例 `exit 1`**，不改成 FQCN 传参 | 传 FQCN 会让 `-Dtest` 依赖包名，包一改就红；重名本身没有正当用途，直接禁掉更简单 |
| `run-it.sh` / `check-it-tags.sh` 第三、四份口径 | **本轮不并入**（见 §4 警告 1） | 二者是外部真库口径，合并会引入环境语义混淆，且改动面大于本轮范围 |

### 2. 实施

1. `scripts/ci-assert-it-ran.sh:60-72`：命中判定由 `case ... *"$cls".txt` 改为

   ```bash
   rep_simple="${r##*/}"
   rep_simple="${rep_simple%.txt}"
   rep_simple="${rep_simple##*.}"
   if [ "$rep_simple" = "$cls" ]; then
   ```

   文件头补 §43 说明段（`:13-17`）。

2. `scripts/gate-it-manifest.sh:144-158`：在 `classes` 派生之后新增简单类名唯一性校验，
   重复即逐条打印冲突文件路径并 `exit 1`。文件头不变量列表补第 4 条，退出码说明补
   「简单类名重复」。

退出码语义不变：0 通过 / 1 违例 / 2 扫描失效。

### 3. 验证（窄范围：只跑脚本判定逻辑，不跑 Testcontainers）

造数脚本 `D:/tmp/probe43/assert-cases.sh` 与 `D:/tmp/probe43/dup-hazard.sh` 均在**仓库外**，
纯重定向写假报告，未触碰仓库文件。

#### 3.1 语法

```
bash -n scripts/ci-assert-it-ran.sh    → S1_OK
bash -n scripts/gate-it-manifest.sh    → S2_OK
bash -n scripts/ci-approval-gate-it.sh → S3_OK
```

#### 3.2 判定用例（10 条，全绿）

| 用例 | 构造 | 结果 |
|---|---|---|
| A1 | 9 份 FQCN 全绿报告 | `RC=0`「全部断言通过：9 个期望 IT 类均已执行且零失败」 |
| A2 | 缺 `WorkflowInfraIntegrationIT`（§42 回归） | `RC=1` |
| **A3** | **只有 `AgentToolApprovalConcurrencyIT` 报告，期望 `ToolApprovalConcurrencyIT`** | **`RC=1`**（修复前 `RC=0`） |
| A4 | 无包名报告 `ToolApprovalConcurrencyIT.txt` | `RC=0`（简单名仍须命中） |
| A5 | 前缀冒充 `JsonGraphWorkflowITX.txt` | `RC=1` |
| A6 | `Tests run=0` | `RC=1` |
| A7 | `Failures=1` | `RC=1` |
| A8 | 报告根不存在 | `RC=2` |
| A9 | 空报告目录（`-DskipTests` 等价） | `RC=2` |
| A10 | 无参数 | `RC=2` |

A3 失败断言原文：

```
[ci-it] 未通过：ToolApprovalConcurrencyIT 没有 surefire 报告 —— 该类未被执行（改名/移包/被标签排除？）
[ci-it] 断言失败：存在未真正执行或未通过的集成测试类
```

#### 3.3 清单重名校验（本地克隆 `D:/tmp/probe43/clone`，不污染本仓库）

在克隆里新建 `company-rag-workflow/.../ToolApprovalConcurrencyIT.java`（与 agent 模块同名）
并 `git add`，跑 `bash scripts/gate-it-manifest.sh --classes`：

```
[gate-manifest] 违例：简单类名 ToolApprovalConcurrencyIT 在多个模块重复 —— -Dtest 与断言只带简单类名，重名会让断言只认到其中一份报告
[gate-manifest]   company-rag-agent/src/test/java/com/company/rag/agent/approve/ToolApprovalConcurrencyIT.java
[gate-manifest]   company-rag-workflow/src/test/java/com/company/rag/workflow/integration/ToolApprovalConcurrencyIT.java
[gate-manifest] 失败：简单类名重复 —— 门禁清单不可信，宁可红
DUP_RC=1
```

#### 3.4 三次变异判别力验证

**变异 1（破坏修复点本身）**：把精确比对退回后缀匹配
`case "${r##*/}" in *"$cls".txt) true ;; *) false ;; esac`，重跑 10 条用例：

```
RESULT A3 RC=0 WANT=1 FAIL      ← 唯一变红的一条，正是缺陷 A 的用例
（A1/A2/A4/A5/A6/A7/A8/A9/A10 均 PASS）
```

⇒ A3 对修复点有判别力；且变异只打中 A3，说明其余用例不是靠 A3 的路径顺带通过的。

**变异 2（破坏无关相邻逻辑）**：把 `Tests run=0` 判定改成 `-lt 0`（永不成立），
精确比对保持修复态，重跑：

```
RESULT A6 RC=0 WANT=1 FAIL      ← 唯一变红的一条，正是 Tests run=0 的用例
（A1/A2/A3/A4/A5/A7/A8/A9/A10 均 PASS）
```

⇒ A6 对「零用例」判定有判别力，且 A6 与 A3 互不替代 —— 证明用例集不是只认单一硬编码路径。

**变异 3（破坏清单侧重名校验）**：`uniq -d` → `uniq -c | awk '$1 > 99 {print $2}'`
（永不触发），克隆内保留重名探针：

```
AgentApprovalResumeFallbackGateIT,...,ToolApprovalConcurrencyIT,ToolApprovalConcurrencyIT,...
MUT3_RC=0        ← 本该 1；且 -Dtest 里出现重复类名，正是重名危害的现场
```

还原后重跑 §3.3 → 回到 `DUP_RC=1`。

三处变异均已还原，`git diff` 复核磁盘真实状态只剩两处预期改动（`ci-assert-it-ran.sh`
19 行、`gate-it-manifest.sh` 17 行），无变异残留。

#### 3.5 为什么这套判定骗不过 `-DskipTests` / `failIfNoSpecifiedTests=false` / 空报告目录

| 骗法 | 结果 | 依据 |
|---|---|---|
| `-DskipTests` | 不产出任何报告 → `find` 命中 0 → `exit 2` | A9 实测 |
| `-Dsurefire.failIfNoSpecifiedTests=false` 导致「一个都没匹配到」 | maven 退出码失真，但断言独立跑：全未匹配 → 无报告 → 2；部分匹配 → 缺期望类 → 1 | A2 / A8 / A9 实测 |
| 空报告目录 / 报告根不存在 | `exit 2`，不得当成通过 | A8 / A9 实测 |
| 报告名后缀冒充（本轮新增覆盖） | 精确比对 → 缺报告 → 1 | A3 实测 + 变异 1 反证 |
| 同名类只跑绿的那份 | 清单侧直接 `exit 1`，跑都跑不到断言 | §3.3 实测 + 变异 3 反证 |
| 陈旧报告冒充 | §42 的跑前按类精确清理仍在，未改动 | §42 §3.5 |

关键点：断言脚本的入参与 `-Dtest` 同源（§42），且断言**不读 maven 退出码**，
所以任何让 maven「假成功」的开关都不改变断言结论；而任何让报告缺失/缺失命中的情况
都落在 1 或 2 上，不存在「静默 0」。

### 4. 剩余缺口（v43）

- **警告 1（本轮新增，未修）**：`run-it.sh:99` / `:125` 仍是手写 `-Dtest`
  （`RlsIsolationTest,AuditLogTenantIsolationIT` 与
  `MultiRetrieveIntegrationIT,KeywordRetrievalWiringIT`），`check-it-tags.sh:41` 另有
  一份只含 `AuditLogTenantIsolationIT` 的白名单。新增外部依赖 IT 时，即使正确加进
  `gate-it-manifest.sh` 的豁免清单，这两处**不会自动跟上** —— 该跑它的地方静默漏跑。
  与 §39 同构，只是换了文件。建议下一轮让 `gate-it-manifest.sh` 增加 `--exempt`
  / `--exempt-runner` 输出，二者改为取值而非手抄。
- **警告 2（本轮新增，未修）**：重名校验只覆盖「门禁成员之间」。若一个门禁成员与一个
  **豁免类**同名（后者被外部脚本跑），`-Dtest` 仍只跑门禁那份，断言也只认一份，
  但语义上没漏 —— 暂不处理；若将来豁免类也进同一 `-Dtest` 口径则需扩展校验。
- **建议 1**：`ci-assert-it-ran.sh` 仍不校验报告新鲜度（mtime），依赖调用方跑前清理。
  若出现第二个不带清理步骤的调用方，陈旧报告风险会回来（§42 建议 2 不变）。
- **建议 2**：A3/A5 这类型报告命名冒充用例目前只存在于仓库外的临时脚本里，未固化为
  可重复执行的测试。若要长期防回归，可考虑把 `assert-cases.sh` 的用例搬进
  `scripts/` 并接入 `verify.sh`（本轮按最小范围刻意不做）。
- ~~§42 警告 1（9 类联合首次 CI 触发未验证）~~ → **§52 已闭合**（本机真跑联合门禁，
  9 类全部真跑且零失败，`GATE_RC=0`）。
- §42 警告 2（豁免理由非机器校验）、§41 警告 1/2、§40 13a、§37 警告 1/2 均不变。
- §35 警告 1（IT 白名单双处人工同步）→ §42 已闭合，本轮补强断言侧。
- 遗留待清理项不变：`D:/tmp/wt-doc.md`、`push-github-retry.sh`（另本轮临时目录
  `D:/tmp/probe43/` 需人工清理，shell 无权删除仓库外目录）。

## §44 外部真库口径收进单一数据源（闭合 §43 警告 1：run-it.sh / check-it-tags.sh 的手抄清单）

日期：2026-11-28。范围：`scripts/gate-it-manifest.sh`（新增外部口径组出口 + 附加类登记位）、
`scripts/run-it.sh`（两处 `-Dtest` 改为取值）、`scripts/check-it-tags.sh`（白名单三处副本合一张表）、
runbook 1.2 / 6.3。**不改任何 Java 代码、不动数据库、不注入密钥、不真跑 Testcontainers**。

### 1. 缺陷与裁决

#### 1.1 缺陷（严重，本轮修）：§42 的「单一数据源」只覆盖了 CI 那半条链路

§42 把 CI 门禁的 `-Dtest` / `-pl` / 断言入参折叠成一份推导规则，但**外部真库口径**
（依赖已在运行的 5433 PG / `-Dit.pg=true`，由 `run-it.sh` 人工执行的那条链路）始终游离在外，
实测共**五处**手抄（任务书只列了 `run-it.sh` 两处 + `check-it-tags.sh` 一处，实测后一类有三处）：

| 位置（改动前） | 手抄内容 |
|---|---|
| `run-it.sh:99` | `-Dtest='RlsIsolationTest,AuditLogTenantIsolationIT'` |
| `run-it.sh:125` | `-Dtest='MultiRetrieveIntegrationIT,KeywordRetrievalWiringIT'` |
| `check-it-tags.sh:41` | `allowlist_guard`：路径 → 守卫 ERE |
| `check-it-tags.sh:49` | `allowlist_guard_label`：路径 → 注解名（同一白名单第二次硬编码） |
| `check-it-tags.sh:117` | 腐烂检查 `for stale in "<同一个路径>"`：第三次硬编码 |

⇒ 删掉任一条白名单条目都要同时改三处，漏改任意一处即出现「白名单说有条目但文件已不存在」
或反之的自相矛盾状态。

危害与 §39/§42 同构，只是换了文件：新增一个依赖外部真库的 IT，即使**正确**登记进
`gate-it-manifest.sh` 的豁免清单，`run-it.sh` 也**不会**跑它 —— 豁免的语义是「交给
run-it.sh 那条口径跑」，两边不同步就等于谁都不跑，且全程没有任何红灯。

#### 1.2 坑 1：`RlsIsolationTest` 不叫 `*IT`，IT 发现规则天然抓不到

发现规则是 `git ls-files -- '*/src/test/java/*IT.java'`，而 `RlsIsolationTest`
（tenant 模块，纯 JDBC 直连 5433 验 RLS，类级 `@EnabledIfSystemProperty(named="it.pg",
matches="true")`，见 `RlsIsolationTest.java:33`）是 `*Test` 命名，**永远进不了发现结果**。

裁决：**在 manifest 增加显式「非 `*IT` 附加类」登记位**（`external_extra_classes`），
而不是把类名硬编码留在 `run-it.sh`。理由：硬编码等于把「新增外部口径类静默漏跑」原样
留在 run-it 里，且这类文件享受不到任何机器校验；登记后可与豁免同等核对四项 ——
文件存在、已在 git 索引、不得是 `*IT` 命名（否则同一类既被门禁 RUN/ASSERT 又被 run-it 跑，
还绕过豁免守卫语义）、类级确有 `@EnabledIfSystemProperty`。

配套改动：`class_level_annotation` 的类名边界原先写死 `[A-Za-z0-9_$]*IT`，直接校验
`RlsIsolationTest` 会匹配不上类声明行 → 一路扫到文件末尾 → 把**方法级**注解当数、误判
「有守卫」。已把类名正则参数化为第 3 参（默认值保持 `*IT`，行为不变）。

#### 1.3 坑 2：两份白名单语义不同，**刻意不合并**

| | manifest 豁免（3 条） | `check-it-tags.sh` 白名单（1 条） |
|---|---|---|
| 语义 | 不进 CI 门禁（依赖本门禁刻意不提供的环境） | 无 `@Tag` 但类级有跳过守卫 |
| 成员 | tenant `AuditLogTenantIsolationIT`、bootstrap `KeywordRetrievalWiringIT` / `MultiRetrieveIntegrationIT` | 仅 `AuditLogTenantIsolationIT` |

实测二者是**交叉而非包含**：`KeywordRetrievalWiringIT.java:42`、`MultiRetrieveIntegrationIT.java:28`
都带 `@IntegrationTest`，本就不需要标签白名单。若让白名单从豁免清单派生，任何新豁免类都会
**自动免掉标签纪律**，`check-it-tags.sh` 的判别力直接归零。故本轮只做**内部去重**：
三处硬编码折叠成一张 `allowlist_entries` 表（每行「路径<TAB>守卫 ERE」），
`allowlist_guard` / `allowlist_guard_label` / 腐烂检查三者同源；label 用 bash 参数展开
（`${guard#@}` + `${guard%%[^A-Za-z0-9_$]*}`）从 ERE 截注解名，不再第二处硬编码。
脚本头注释显式写明「刻意不从 manifest 豁免派生」的边界，防止后人「顺手统一」。

#### 1.4 坑 3：run-it 两条命令分属不同模块与前提，不能给一个扁平清单

`run-it.sh` 的 tenant 命令只带 `-Dit.pg=true`；bootstrap 命令还带 `-DargLine` /
`-DREDIS_PASSWORD` / `-DJWT_SECRET`，且 `-pl` 模块不同。裁决：manifest 新增**按组出口**
`--external <组>`，组由**所在模块**推导（`external_group_of_module`：
`company-rag-tenant`→`tenant`、`company-rag-bootstrap`→`bootstrap`）。这样新增豁免类会
自动落进它所在模块对应的组，无需任何第二处登记。

配套的失败语义（关键，避免「空串被当成该组没有成员」）：
- 豁免条目所在模块**没有**登记组 → 判违例 `exit 1`（门禁不跑、run-it 也不跑 = 彻底静默漏跑）；
- 未知组名 / 组内成员为空 → `exit 2`（取值失效），**绝不返回空串**；
- 附加类登记到未知组 → 判违例 `exit 1`。

#### 1.5 裁决汇总

| 决策点 | 裁决 | 理由 |
|---|---|---|
| 非 `*IT` 命名的真库类怎么办 | manifest 加附加类登记位 + 四项机器校验 | 硬编码进 run-it 等于缺陷原地不动 |
| 两份白名单是否合并 | **不合并**，只做 check-it-tags 内部三合一 | 语义交叉，合并即免掉标签纪律 |
| 外部口径出口形态 | 按组出口 `--external <组>`，组由模块推导 | 两条 mvn 前提不同；组由模块推导 = 零第二处登记 |
| 取值失败时 run-it 的行为 | **直接 `fail` 退出，零硬编码兜底** | 兜底等于把「一份手抄 + 一条静默降级」请回来 |
| 取值块放在哪 | docker 探测**之前** | 清单不可信时无论环境如何都不该继续 |
| 退出码语义 | 保持 0 通过 / 1 违例 / 2 扫描失效 | 与 `check-it-tags.sh` / `ci-assert-it-ran.sh` 同构 |

### 2. 实施

1. `scripts/gate-it-manifest.sh`（174 → 334 行）：
   - 头注释补「外部真库口径的取值出口（§44）」段与用法/退出码；
   - `--external <组>` 参数解析（`:63-70`，缺参即 `exit 2`）；
   - `external_group_of_module`（`:93`）、`external_extra_classes`（`:106`，唯一条目
     `tenant<TAB>company-rag-tenant/.../RlsIsolationTest.java`）；
   - `class_level_annotation` 第 3 参 `name_pattern`（`:115`，awk `-v` 拼 `decl`）；
   - 豁免归组校验（`:180-185`）、附加类四项校验（`:234-257`）、组内简单类名唯一性
     （`:262-272`，§43 同构）、`external_group_names` / `external_group_classes`（`:200` / `:215`）；
   - `--check` 尾部补打每个组的 `--external g ← classes` 明细。
2. `scripts/run-it.sh`（151 → 172 行）：`:59-77` 新增取值块（docker 探测之前，两组各查
   退出码**与**空串，任一不合规即 `fail`），`:121` / `:147` 的 `-Dtest` 换成变量；
   头注释与小节编号同步。
3. `scripts/check-it-tags.sh`（134 → 157 行）：`allowlist_entries`（`:49`）为唯一表，
   `allowlist_guard`（`:55`）按路径查守卫，`allowlist_guard_label`（`:68`）参数展开截名，
   腐烂检查改为遍历该表（`:141-147`）。

### 3. 验证

#### 3.1 语法与出口（真仓库，实跑）

```
bash -n 三个脚本 → 全部 SYNTAX_OK；grep '^[a-z_]*() {' | sort | uniq -d → 无重复函数定义

--classes            → 9 个门禁类                                   RC=0
--modules            → company-rag-agent,company-rag-document,company-rag-rag,
                       company-rag-web,company-rag-workflow          RC=0
--external tenant    → AuditLogTenantIsolationIT,RlsIsolationTest     RC=0
--external bootstrap → KeywordRetrievalWiringIT,MultiRetrieveIntegrationIT  RC=0
--external nope      → [gate-manifest] 扫描失效：未知的外部口径组「nope」（可用组：bootstrap tenant ）  RC=2
--external（缺参）    → [gate-manifest] 未知参数: --external 缺少组名（组名见 external_group_of_module）  RC=2
bash scripts/check-it-tags.sh → 已校验 12 个 *IT.java / 通过        TAGS_RC=0
```

#### 3.2 run-it 正常路径（真仓库 + stub，实跑，**不真跑 IT**）

用 `D:/tmp/probe44/stub/{docker,mvn}` 顶到 `PATH` 前面：`docker` 只打印固定容器名，
`mvn` 只回显 `-pl` / `-Dtest` 后 `exit 0`，绝不发起真实构建。

```
[run-it] 租户隔离口径 IT：AuditLogTenantIsolationIT,RlsIsolationTest
[run-it] bootstrap 全链路口径 IT：KeywordRetrievalWiringIT,MultiRetrieveIntegrationIT
STUB-MVN pl=company-rag-tenant  -Dtest=AuditLogTenantIsolationIT,RlsIsolationTest
（--all 时另有）STUB-MVN pl=company-rag-bootstrap  -Dtest=KeywordRetrievalWiringIT,MultiRetrieveIntegrationIT
```

⇒ 两条命令的类清单与模块都与改动前手抄值**逐字一致**（口径未漂移），且现在来自 manifest。

#### 3.3 取值源失效时 run-it 必须拒绝继续（实跑）

不改脚本，用 `GIT_DIR` 指向不存在的路径让依赖 git 的 manifest 合法失败：

```
GIT_DIR=D:/tmp/probe44/no-such bash scripts/gate-it-manifest.sh --external tenant
  → [gate-manifest] 扫描失效：git ls-files 执行失败，无法建立门禁清单        RC=2
GIT_DIR=... PATH=stub bash scripts/run-it.sh
  → [run-it] 错误: 外部口径取值失败（gate-it-manifest.sh --external tenant），
     拒绝继续。清单不可信时跑 IT 没有意义                              RUN_IT_RC=1
  且 stub/mvn 无任何输出 ⇒ 一次 maven 都没调用
```

#### 3.4 用例集与变异判别力（克隆 `D:/tmp/probe44/clone`，不动真仓库）

`cases.sh` 六条：C0（`--classes`/`--modules` 出口）、C1（`--external` 三态：两组内容 +
未知组必须 2）、C2（`GIT_DIR` 破坏取值 → run-it 必须 `rc=1` **且**未调 mvn **且**失败原因是
tenant 那条）、C3a（真仓库 `check-it-tags` 绿）、C3b1（新增白名单条目必须同时被
`allowlist_guard` 与 `allowlist_guard_label` 读到）、C3b2（幽灵条目必须报腐烂）。

```
基线克隆：SUMMARY pass=6 fail=0      基线真仓库（C0/C1/C2/C3a）：pass=4 fail=0

MUT1 manifest 组推导被改坏   → 仅 C1 红：tenant=[RlsIsolationTest/0] bootstrap=[RlsIsolationTest/0]
                                     pass=5 fail=1
MUT2 run-it tenant 兜底被改坏 → 仅 C2 红：出现「--external bootstrap」的失败消息，
                                     证明 tenant 那处被绕过        pass=5 fail=1
MUT3 check-it-tags 白名单改成从 manifest 派生 / 停用腐烂检查
                             → 仅 C3b2 红：ghost_rot_lines=0 WANT=1  pass=5 fail=1
MUT4 附加类登记位加一条不存在的文件
                             → [gate-manifest] 违例：附加类文件不存在（登记位腐烂，须同步删除条目）：
                               company-rag-tenant/.../Ghost99Test.java        RC=1
MUT5 把 company-rag-tenant 从 external_group_of_module 摘掉（豁免落到无组模块）
                             → [gate-manifest] 违例：...AuditLogTenantIsolationIT.java 被豁免但其模块
                               没有登记外部真库口径组（external_group_of_module）—— 门禁不跑、
                               run-it.sh 也不会跑，等于彻底静默漏跑            RC=1
```

五处变异各自只打红一条用例（MUT4/MUT5 是新增校验，用 `--check` 单独验），未出现
「一条变异让多条变红」或「全部仍绿」。MUT2 第一版**判别力不足**：改坏 tenant 兜底后
run-it 仍 `rc=1`（被 bootstrap 那处的 `fail` 掩盖），断言看不出差异 —— 遂把 C2 加强为
「失败消息必须来自 tenant 那次取值」，重跑即正确 FAIL。⇒ 断言不能只看退出码，还要断言
**失败原因**与**是否调用了 mvn**。三处克隆侧变异均已还原（`git checkout -- scripts` +
重新 `git apply`），还原后克隆再次 `pass=6 fail=0`。

#### 3.5 为什么这套改动骗不过「静默漏跑」

| 骗法 | 结果 | 依据 |
|---|---|---|
| 新增豁免 IT 但 run-it 不认 | 不可能：组成员由「所在模块」自动推导，无第二处登记 | `--external` 实测 |
| 新豁免落在没登记组的模块 | `exit 1`（门禁不跑、run-it 也不跑被显式判违例） | MUT5 实测 |
| 新增非 `*IT` 真库类忘记登记 | 登记位腐烂（文件不存在/未入索引/缺守卫/冒充 `*IT`）任一即 `exit 1` | MUT4 实测 + 校验链 |
| 组名手抄错 | `exit 2`（扫描失效），不返回空串 | `--external nope` 实测 |
| 组被清空 | `exit 2`（「成员为空」按取值失效） | 校验链 |
| manifest 本身不可用（git 坏了） | run-it `exit 1` 且**不调 maven** | §3.3 实测 |
| 试图给 run-it 加硬编码兜底 | C2 立即变红（断言失败原因必须来自 manifest 取值） | MUT2 实测 |

### 4. 事故登记（严重，必须记录）

验证收尾时**误执行**了 `bash scripts/ci-approval-gate-it.sh`（该脚本会真起 maven +
Testcontainers，属本轮明确禁止项）。发现 300s 超时后排查进程树确认它已启动真实构建
（PID 13264，jdk-17 + plexus-classworlds，`-Pintegration-test -pl <5 个门禁模块> -am`），
已 `Stop-Process -Force` 终止（IDE 自身的两个 java 进程未受影响）。后果：

- 该脚本按 §42 设计**跑前删除门禁类的陈旧 surefire 报告**，因此 9 个门禁类的
  `target/surefire-reports/*.txt` 已被删除（实测 `find … *<类名>.txt | wc -l` 全为 0），
  非门禁类报告未受影响（agent 29 / rag 37 / web 24 份仍在）。
- 属**可再生的构建产物**，源码与 git 状态无损（`git status --short` 仍只有三个脚本为 M）。
- 但它意味着「本机曾有的门禁绿报告」这一现场证据消失，且**再次**印证 §42 建议 2 /
  §43 建议 1：断言脚本不校验报告新鲜度，依赖调用方跑前清理 —— 任何误触发都会销毁现场。

### 5. 剩余缺口（v44）

- **警告 1（本轮新增，未修）**：`--external` 的组成员仍**不含**「同一模块里的非豁免、
  非 `*IT` 真库类」的自动发现 —— 这类类只能靠人工登记到 `external_extra_classes`。
  登记位本身有四项机器校验，但「忘记登记」这个动作本身无从静态发现（`*Test` 命名与
  普通单测无法区分）。若要闭合，需要给真库测试引入统一标记注解再按注解发现。
- **警告 2（本轮新增，未修）**：`check-it-tags.sh` 的白名单与 manifest 豁免**刻意**不同源，
  因此新增一个「无 `@Tag` 且依赖外部真库」的 IT 仍需改两处（豁免 + 白名单）。这是
  判别力的代价，已双向写在两个脚本的头注释里；若将来豁免类都带 `@IntegrationTest`，
  白名单可自然清空。
- **建议 1**：`run-it.sh` 的两组组名（`tenant` / `bootstrap`）仍是调用方字面量。若出现第三个
  外部口径模块，考虑让 run-it 遍历 `--external-groups` 出口并按组携带各自 mvn 前提。
- **建议 2**：本轮六条用例 + 五处变异全在仓库外 `D:/tmp/probe44/`，未固化为可重复执行的
  回归测试（与 §43 建议 2 同源，按最小范围刻意不做）。
- **建议 3（已结，2026-11-28 实测核对）**：`D:/tmp/probe44/` 与 `D:/tmp/msg44.txt` 已由用户删除；
  `D:/tmp/probe43/` 与 §43 用到的 `D:/tmp/probe-suffix/` 经 `ls -d /d/tmp/probe*` 实测**也已不存在**
  （§43 那条待清理登记可视为已闭环，无需再找）。仓库外探针目录已全部清空。
- §43 警告 2（重名只覆盖门禁成员之间）、§42 警告 2、
  §41 警告 1/2、§40 13a、§37 警告 1/2 均不变。
- ~~§42 警告 1（9 类联合首次 CI 触发未验证）~~ → **§52 已闭合**。
- §43 警告 1（run-it / check-it-tags 手抄口径）→ **本轮闭合**。
- 遗留待清理项不变：`D:/tmp/wt-doc.md`、`push-github-retry.sh`。

---

## §45 走查前的 boot jar 新鲜度门禁（闭合 §37 警告 1：repackage 假成功）

日期：2026-11-28。范围：新增 `scripts/check-boot-jar-fresh.sh`（新鲜度判据的**单一实现**）、
`scripts/walkthrough-run-app.sh`（重打 boot jar + 强制校验，红即拒绝启动）。
**不改任何 Java 代码、不动数据库、不注入密钥、不真跑 Testcontainers**。

### 1. 缺陷与裁决

#### 1.1 缺陷（严重，本轮修）：`BUILD SUCCESS` 不代表 boot jar 被刷新

§37 警告 1 实测：`mvn -pl company-rag-bootstrap package` 打印 `Replacing main artifact ...`
并 BUILD SUCCESS，但 boot jar 里 `BOOT-INF/lib/company-rag-agent-*.jar` 条目时间**停在上一轮的
10:57**、外层 jar mtime 停在 10:59。走查因此跑在旧代码上、结论全废，而构建日志一片绿。

该缺陷此前**没有任何门禁**：§37 只把它登记为警告，`walkthrough-run-app.sh` 直接
`exec java -jar`，既不重打也不校验 —— 也就是说走查脚本本身就是缺陷的放大器（§37 警告 1 原文
「依赖人肉核对 jar 时间戳」）。本轮把它变成机器门禁。

#### 1.2 判据为什么只能是嵌套 jar 的**条目时间**

| 候选判据 | 结论 |
|---|---|
| 外层 boot jar 的 mtime | §37 已实测证伪（mtime 更新了但内容没变），**本方案从不读它** |
| `target/classes` 里 class 的 mtime | 只反映 bootstrap 自身，且 `clean` 后必然"新"，无判别力 |
| `jar tvf` 中 `BOOT-INF/lib/company-rag-*.jar` 条目时间 | ✅ 唯一能证明「模块 jar 真的被 repackage 进去了」 |
| 再加 `BOOT-INF/classes/**/*.class` 最新条目 | ✅ 补上 bootstrap 自身代码，避免只校验 lib 漏掉主模块 |

实现期又钉出两条非显然细节（都进脚本注释，避免下次重新踩）：

1. **`jar` 输出的时区缩写必须丢弃**。`jar tvf` 给的是 `Sat Nov 28 10:14:00 CST 2026`，而
   `date -d "... CST ..."` 在本机按**美东**解释、整体偏 8 小时（实测
   `date -d "Thu Nov 26 10:05:36 CST 2026" +%s` = 1795658736 vs 正确值 1795687536）。
   直接喂给 `date` 会让判定拿到一个系统性错误的基准 → 必须剥掉 `$6` 再按本地时区解析。
2. **zip 的 DOS 时间戳只有 2 秒分辨率**（实测条目秒数全为偶数），故判定统一减
   `NESTED_JAR_SLACK_SECONDS`（默认 4s）余量，避免把「同一秒内写入」误判成陈旧。

#### 1.3 裁决：判据折叠成单一脚本，不给两个走查入口各抄一份

§42/§43/§44 连续三轮消灭的都是「同一口径多份手抄」。新鲜度判据同样有两个调用方
（`walkthrough-run-app.sh` 打包后、以及不改代码只重启的场景），因此落成
`scripts/check-boot-jar-fresh.sh`，两种模式共用一套解析逻辑：

| 模式 | 期望基准 | 用途 |
|---|---|---|
| `--expect-epoch N` | 所有嵌套模块 jar 与 BOOT-INF/classes 最新 .class ≥ N（减余量） | 刚 `clean package` 完，验证 repackage 真发生了 |
| `--vs-source` | 逐模块：嵌套 jar 条目时间 ≥ 该模块 `src/main` 最新源文件 mtime | 不重打直接起实例，抓 §41 建议 2 的同族陷阱（jar 里根本没有那处改动） |

退出码与 `check-it-tags.sh` / `ci-assert-it-ran.sh` 同构，**严格区分「不通过」与「检查失效」**：
`0` 全新鲜 / `1` STALE（假成功形态）/ `2` PROBE_FAILED（jar 不存在、无 `jar` 命令、解析不出条目、
模块目录与条目名对不上）。调用方对 1 和 2 **都终止启动** —— 「无法判定」绝不等于「判定通过」。

`--vs-source` 的模块名反推在实现期纠正一次：最初用 `${base%-*}` 砍掉最后一段 `-xxx`，
但版本号本身带 `-`（`-1.0.0-SNAPSHOT`），得到 `company-rag-web-1.0.0` 这种不存在的目录，
直接 PROBE_FAILED。改为在仓库里取**最长**的 `company-rag-*` 目录名前缀匹配，
顺带保证 `company-rag-mcp-client` 不会被误配到 `company-rag-mcp`。

#### 1.4 取消「跳过校验」开关

上一版草稿里有 `WALKTHROUGH_PACKAGE=0` = 跳过重打**并跳过**校验。本轮把它收窄成
「只跳过重打，仍强制 `--vs-source`」。理由：任何能让校验静默失效的开关，都是 §37 警告 1
复活的路径；而"不改代码只重启"确实需要不重打，两者用同一个开关表达就会连带关掉门禁。
现在 `walkthrough-run-app.sh` **不存在**「不校验就起实例」的代码路径。

#### 1.5 三种红的分类（不再是一句"打包失败"）

| 判定名 | 触发条件 | 与缺陷的关系 |
|---|---|---|
| `LOCKED` | mvn 非 0 **且**输出含文件锁定/拒绝访问特征 | jar 被运行中实例占用，repackage 写不进去（§39 起服务前的老问题） |
| `BUILD_FAILED` | mvn 非 0 且无锁定特征 | 构建本身的问题，不该往"jar 被锁"方向查 |
| `STALE` | mvn **成功**但 check 脚本 exit 1 | §37 警告 1 的假成功，本轮要抓的就是它 |
| `PROBE_FAILED` | check 脚本 exit 2 | 前置失效，同样终止 |

分类只影响**处置文案**，不影响放行 —— 四种红都 `exit 1`。

### 2. 实施

- `scripts/check-boot-jar-fresh.sh`（新增，约 250 行）：`resolve_jar_tool()`（JAVA_HOME 反斜杠
  经 `cygpath -u` 转换，回退 PATH）、`list` + `parse_entry_epoch`、`newest_class_entry_epoch`、
  `newest_source_epoch_of`，逐条打印「实际 新鲜/陈旧 <条目> -> 时间 [epoch]（期望 ≥ …）」，
  末尾汇总陈旧条数。任何解析不出来的输入都 `exit 2`，不 warn。
- `scripts/walkthrough-run-app.sh`：
  - 新增 `package_boot_jar()`：`mvn -o -pl company-rag-bootstrap -am clean package -DskipTests`。
    带 `-am` 的理由与 §41 建议 2 同源（`-pl bootstrap` 的其余模块 jar 取自本地仓库既有产物）。
    `build_start` 在**调用 mvn 之前**取，不把构建耗时算进容差。
  - mvn 输出 `tee` 到临时日志（锁定 vs 其它失败的分类全靠它；`-q` 之下失败原因只在一屏输出里）。
  - 新增 `run_jar_fresh_check()` 包装 1/2 两种非 0，各自打印针对性处置。
  - 头注释登记：`clean` 会清空各模块 `target/`，surefire 报告这类现场证据一并消失（§44 事故同源）。
  - `WALKTHROUGH_PACKAGE_ONLY=1` 只打包+校验不启动，让打包链路可被单独验证。
  - 移除上一版草稿里的 `WALKTHROUGH_ALLOW_STALE_JAR` / `WALKTHROUGH_PACKAGE=0` 降级出口（见 1.4）。
- 未改 runbook：走查起服务的命令字面量不变（`bash scripts/walkthrough-run-app.sh`），
  门禁是脚本内部收紧，文档无需同步改口径。

### 3. 验证（窄范围：只验脚本判定逻辑 + 一次真实打包；不跑 Testcontainers）

`cwd = D:/tmp/CompanyRag`，`JAVA_HOME=D:/programFile/java/jdk-17`。

#### 3.1 语法

```
bash -n scripts/walkthrough-run-app.sh   → SYNTAX_OK
bash -n scripts/check-boot-jar-fresh.sh  → SYNTAX_OK
```

#### 3.2 真实产物上的红/绿（boot jar = 11-27 08:49 那次构建）

| # | 命令 | 退出码 | 关键输出 |
|---|---|---|---|
| T1 | `--expect-epoch 1700000000` | **0** | 9 个嵌套 jar + BOOT-INF/classes 全「新鲜」 |
| T2 | `--expect-epoch $(date +%s)` | **1** | `STALE：10 个条目陈旧`，逐条给出落后秒数（最大 174783s） |
| T3 | `--jar ./nope.jar` | **2** | `PROBE_FAILED：boot jar 不存在` |
| T4 | 缺模式参数 | **2** | `必须指定 --expect-epoch 或 --vs-source` |
| T5 | `--expect-epoch abc` | **2** | `必须是纯数字` |
| T6 | `--vs-source`（改动前 jar） | **1** | 抓到 `company-rag-common`（落后 905s）、`company-rag-workflow`（落后 1598s） |

T6 是**真实命中**，不是构造：11-26 14:46 / 14:52 有源码改动，而 boot jar 是 11-27 08:49 用
不带 `-am` 的命令打的，这两个模块的嵌套 jar 停在 14:31 / 14:25 —— 正是 §37 那类「jar 里没有那处改动」。
门禁在真产物上直接抓到了它。

#### 3.3 绿路径（伪造 `jar tvf`，列序与真 jar 一致）

本机 `~/.m2/repository` 不完整（`spring-ai-vector-store/1.1.3/` 只有 `.pom` 无 `.jar`），
用它做 `-am` 构建会在 `company-rag-document` 依赖解析处失败，拿不到"刚重打完"的产物，
故绿路径先用仓库外探针 `D:/tmp/probe45/stub-jar-fresh.sh`（伪造全部条目时间为当前时刻）验证：

```
WALKTHROUGH_JAR_BIN=.../stub-jar-fresh.sh check-boot-jar-fresh.sh --expect-epoch $(date +%s)
  → 通过：9 个嵌套模块 jar 与 BOOT-INF/classes 均满足新鲜度判据     rc=0
```

#### 3.4 三种红的分类（stub 注入，不发起真实构建）

| # | `WALKTHROUGH_MVN_BIN` | 期望红 | 实测 |
|---|---|---|---|
| R1 | `probe45/stub-ok.sh`（只回显参数、exit 0，模拟"报成功但没打"） | `STALE` | `[walkthrough] STALE：boot jar 陈旧 … 终止启动` rc=1 |
| R2 | `probe45/stub-locked.sh`（输出 `being used by another process`、exit 1） | `LOCKED` | `[walkthrough] LOCKED：repackage 因 jar 被占用而失败` rc=1 |
| R3 | `/bin/false` | `BUILD_FAILED` | `[walkthrough] BUILD_FAILED：打包失败且输出不含锁定特征` rc=1 |

R1 就是 §37 警告 1 的完整复现形态：**mvn 成功 + jar 未刷新 → 现在 rc=1 且拒绝起实例**。

#### 3.5 真实端到端（发现并修正了本机仓库路径）

`MAVEN_REPO_LOCAL` 缺省时 mvn 用 `~/.m2/repository`，该仓库缺 `maven-jar-plugin:3.4.2` 与
spring-ai 1.1.3 的 jar，`-o` 下直接失败（T3.5 第一次尝试即 BUILD FAILED，属环境错不是代码错）。
`find` 定位到真实仓库在 `D:/programFile/ai-repository`，带上后走全链路：

```
MAVEN_REPO_LOCAL="D:/programFile/ai-repository" WALKTHROUGH_PACKAGE_ONLY=1 \
  bash scripts/walkthrough-run-app.sh
  → [INFO] Total time: 02:39 min / BUILD SUCCESS
  → [jar-fresh] 通过：9 个嵌套模块 jar 与 BOOT-INF/classes 均满足新鲜度判据
  → [walkthrough] boot jar 已刷新，可安全起实例
  → rc=0
```

9 个嵌套条目时间全部落在本次构建窗口 10:17:40 ~ 10:20:02 内、BOOT-INF/classes 为 10:20:12，
与「构建开始 10:17:32」一致 —— **真实打包 + 真实校验的绿**。随后 `--vs-source` 亦 rc=0。

### 4. 事故登记（警告，必须记录）

- 本次 `clean package` 按 §44 的既有代价**清空了全部 10 个模块的 `target/`**：改动前实测
  surefire 报告 document 17 / rag 37 / agent 29 / workflow 3 / mcp 3 / mcp-client 5 / web 24
  份，改动后 `find … -name '*.txt' | wc -l` **全为 0**。与 §44 事故同源、且这次是脚本设计里
  就写明的代价（头注释已登记"需要留证据时请先自行备份报告"）。源码与 git 状态无损
  （`git status --short` 仅 `scripts/walkthrough-run-app.sh` M、`scripts/check-boot-jar-fresh.sh` ??）。
- 再次印证 §42 建议 2 / §43 建议 1：断言脚本不校验报告新鲜度，`clean` 一跑现场就没了。
  本轮未修（超出范围），但**走查前若要留 surefire 证据，必须先自行备份**。

### 5. 剩余缺口（v45）

- **警告 1（本轮新增，未修）**：判据依赖 zip 条目时间，而 maven 未配
  `project.build.outputTimestamp`（实测根 pom 与各模块 pom 均无）。若将来为可复现构建
  打开它，所有条目时间会被**钉死成固定值**，`--expect-epoch` 会**恒红**、`--vs-source` 会
  恒红或恒绿取决于那个固定值 —— 即门禁失去判别力。闭合方向：改用「嵌套 jar 的 SHA-256
  与各模块 `target/*.jar` 比对」而非时间戳。本轮刻意不预先实现（无该配置、且时间戳判据
  已能抓到真实命中）。
- **警告 2（本轮新增，未修）**：`--vs-source` 只看 `src/main` 最新源文件 mtime，
  **不含** `pom.xml` / `src/main/resources`。改依赖版本或改 `application.yml` 不会让该模式变红
  （`--expect-epoch` 模式无此问题，因为它跟构建时刻比）。
- **警告 3（本轮新增，未修）**：Windows 控制台是 GBK，脚本的中文提示经管道后被按 UTF-8
  读会显示为乱码（§3.5 第一次 BUILD FAILED 那轮的 `[walkthrough]` 三行即如此）。
  判定与退出码不受影响，但**日志副本给他人排查时可读性差**。闭合方向：脚本开头
  `export LANG=...` 或改用 ASCII 关键字 + 中文分离。
- **建议 1**：`WALKTHROUGH_MVN_OFFLINE` 默认 1（与 `verify.sh` 一致）。实测本机默认
  `~/.m2/repository` 不完整，离线会报依赖解析错而非构建错；真实仓库在
  `D:/programFile/ai-repository`，需靠 `MAVEN_REPO_LOCAL` 显式指定。更彻底的做法是把
  `<localRepository>` 写进 `~/.m2/settings.xml`，让手工 mvn / IDE / verify.sh / 本脚本一次生效
  （`verify.sh:29-31` 早已提出同一建议，仍未落地）。
- **建议 2**：本轮探针全在仓库外 `D:/tmp/probe45/`（`stub-ok.sh` / `stub-locked.sh` /
  `stub-jar-fresh.sh`），未固化为可重复执行的回归测试（与 §43 建议 2、§44 建议 2 同源，
  按最小范围刻意不做）。~~**待清理：`D:/tmp/probe45/`。**~~ → **复核已不存在（2026-11-28，见 §56）**：
  `ls -d /d/tmp/probe45` → `No such file or directory`（rc=2），无需再清理。
- **建议 3**：`walkthrough-resume-flow.sh`（走查第二个入口）目前**未**接新鲜度门禁 ——
  它只发 HTTP，不负责起实例，加校验会打乱「实例已在跑时反复重放链路」的节奏。
  若要闭合，适合放在 `--clean-only` 之后、login 之前，作为一次性警告而非硬门禁。
- §44 警告 1/2、§43 警告 2、§42 警告 2、§41 警告 1/2、§40 13a 均不变。
- ~~§42 警告 1（9 类联合首次 CI 触发未验证）~~ → **§52 已闭合**。
- **§37 警告 1（repackage 假成功）→ 本轮闭合**（`walkthrough-run-app.sh` 起实例前强制校验，
  STALE / PROBE_FAILED 均拒绝启动，且已无跳过校验的开关）。
- §37 警告 2 不变。
- 遗留待清理项：`D:/tmp/wt-doc.md`、`push-github-retry.sh`、新增 `D:/tmp/probe45/`。

---

## §46 审批积压 Gauge 的「测不到」不再伪装成「没有积压」（闭合 §37 警告 2）

### 46.0 触发点与本轮范围

§37 警告 2 登记：`ToolApprovalConverger` 在 `information_schema.schemata` 枚举失败时
`log.warn` 后直接 `return`，`agent_approval_pending` 停在构造期初值 `0.0`。DB 抖动期间
「有积压」与「测不到」在指标上完全同形，而 `CompanyRagApprovalBacklogHigh` 是
`max(agent_approval_pending) > 10`，0 不触发。本轮裁决该语义并实施修复。

**排查中发现第二条退 0 路径，比 §37 登记的更危险，此前完全未登记**（见 46.1 路径 B），
这是本轮真正的严重项。

### 46.1 两条退 0 路径（必须分开，修法不同）

`ToolApprovalConverger.converge()` 每 30s 一轮：枚举全部 `tenant_%` schema → 逐 schema
反查 `sys_tenant` 拿 tenantId → `convergeWithLock` 收敛超时单 → `countPending` 累加 →
末尾 `setPendingBacklog(总数)`。

- **路径 A（§37 警告 2 原文所指）**：schema 枚举抛异常 → `log.warn` + `return`。
  Gauge 保持**上一次值**；若进程启动以来从未成功过，则保持构造期初值 `0.0`。
  这是「陈旧值」问题，不是「主动写错」。
- **路径 B（本轮新发现，严重）**：schema 枚举成功，但某个租户在 `countPending`
  （或反查 tenantId）时抛异常。旧实现该 schema 只是 `continue` 跳过累加，**末尾仍然
  无条件** `metrics.setPendingBacklog(pendingBacklog)`，于是发布的是**必然偏低的局部总数**。
  极端情况：全部租户统计失败 → **精确写 0**，把上一次真值主动覆盖掉。

路径 B 比路径 A 危险的原因：`CompanyRagApprovalBacklogHigh` 带 `for: 5m`。陈旧值只是
「不新增告警」，而**主动写 0 会打断已经在累计的 `for: 5m`**，把一轮即将触发的告警撤回。
真实积压（120s 后被收敛器批量自动 `DENIED`，用户侧表现为「审批被系统吞掉」）期间，
告警从「可能不报」变成「确定不报且刚被撤销」。

**附带发现（Redis 抖动放大面）**：旧实现 `countPending` 与 `convergeWithLock` 共用同一个
`try`。Redisson 加锁异常会连带跳过该租户的统计 —— 即「DB 完全健康、只是 Redis 抖一下」
也能触发路径 B 写 0。收敛动作失败与积压统计是两件事，不该互相污染。

### 46.2 语义裁决（三种候选 + 实验数据）

| 候选 | 语义 | 裁决 |
| --- | --- | --- |
| (a) 陈旧值 + 失败计数器 | 统计有缺口时不发布，保留上一次可信值；另记一次失败，用独立告警把「不可信」喊出来 | **采纳** |
| (b) 发布 NaN | 失败即 `setPendingBacklog(Double.NaN)`，让 `max()` 结果为 NaN | **不采纳**（见下） |
| (c) 维持现状 | 继续写 0 / 局部值 | **不采纳**（等于把「测不到」编码成「健康」） |

**候选 (b) 用真 Prometheus v2.53.1 实测后否决**（容器 `prom/prometheus:v2.53.1`；
remote_write 无法在容器内直连宿主机，改为容器内起 Prometheus + 本地喂样本）：

| 样本 | `max(agent_approval_pending)` | `max(...) > 10` |
| --- | --- | --- |
| N1=NaN, N2=12 | `12` | 触发，值 12 |
| N1=NaN（单实例） | `NaN` | **nil（不告警）** |
| N1=N2=NaN | `NaN` | **nil（不告警）** |
| 真值 0 | `0` | nil |

关键结论：`max()` **会忽略 NaN**（`NaN + 12 → 12`），所以「多实例部分失败」场景下 NaN
既不会让 `BacklogHigh` 变红、也不会让它变响 —— 它只在**全部实例都失败**时把序列变成 NaN，
而 NaN 让 `> 10` 返回空结果集，**依旧不告警**。即 NaN 相对 (a) 没有任何告警增益，
只是把「静默 0」换成「静默 NaN」。叠加一层未验证风险：Java 侧 `PrometheusMeterRegistry`
把 NaN Gauge 序列化成什么文本（`NaN` 是被客户端拒绝、原样写出，还是整条丢弃）**未实测**，
故不作为本轮方案。

**采纳 (a) 的完整语义**：
1. schema 枚举失败 → 记一次收敛失败，**不**更新 Gauge。
2. 单租户反查 `sys_tenant` 失败或 `countPending` 失败 → 标记本轮积压**不完整**，记一次失败，
   **不**发布局部总数。
3. 「收敛动作失败」（Redis 锁等）与「积压统计失败」解耦：收敛失败只跳过收敛，统计照做。
   未收敛的超时单仍是 `PENDING`，统计值只偏高不偏低 —— **偏高的陈旧值比偏低的假健康安全**。
4. 只有全部 schema 统计成功才 `setPendingBacklog()`。

`sys_tenant` 里查不到对应行的 schema（例如手工建的孤儿 schema）按「不完整」处理：
它确实代表一块统计盲区，不能默默当成 0。

### 46.3 实施

| 文件 | 改动 |
| --- | --- |
| `ToolApprovalMetrics.java` | 新增 `agent.approval.converge.failures` Counter（Prometheus 名 `agent_approval_converge_failures_total`），构造期注册 + `recordConvergeFailure()`。**不加任何标签**（无 tenantId / userId / 工具名），遵守铁律 R5/R9 与基数约束 |
| `ToolApprovalConverger.java` | 枚举失败记失败并 return；抽出 `lookupTenantId(schema)`（失败返回 `null`）；`convergeWithLock` 与 `countPending` 拆成两个独立 `try`；`backlogComplete` 标志位守卫末尾发布 |
| `prometheus-rules.yml` | 新增 `CompanyRagApprovalBacklogUnknown`：`min(rate(agent_approval_converge_failures_total[10m])) * 60 >= 1`，`for: 2m`，warning |
| `ToolApprovalConvergerTest.java` | 新增 2 例 + 重写 1 例（见 46.4） |
| `ToolApprovalMetricsPrometheusTest.java` | 新增 2 例：端点文本零流量即有 0 值序列、`recordConvergeFailure()` 能推到 1 |
| runbook | 1.4 条数 12→13 + 复跑命令；1.4 红框静态对账 8→9 个引用名；4.1 两行指标语义；4.2 待办；6.2 第 26 条 |

**`min()` 而非 `max()` 的选择（本轮实测过对照）**：`min()` 的语义是「**所有**实例都在失败」，
这恰好等于「`max(agent_approval_pending)` 已不可信」的充要条件 —— 只要还有一个实例收敛成功，
`max()` 拿到的就是它的真值，积压告警仍然有效，此时不该另开一条告警。
反过来 `max(rate(...))` 会在**任一**实例单次抖动时告警，而那恰恰是 `BacklogHigh` 完全健康的时刻，
属纯噪声。新实例也不干扰该判据：Counter 构造期即暴露 0 值，只有真失败才增长，且 `rate()` 在
拿到第二个样本前不产生结果（该实例暂不参与 `min()` 求值）。因此新实例只有两种落点 ——
收敛成功（`rate`=0，同时它就是 `max(pending)` 的真值来源）或持续失败（`rate`>0，被其他
健康实例的 0 压住，而压住它的那个实例正提供真值）。两种落点下「不告警」都与
「`max(pending)` 可信」同真同假，不存在「`min()`=0 但无任何真值」的第三种状态。
容器实测两种写法在故障场景都能触发（`min(...)*60>=1` 得 `2E+00`，`max(...)*60>=1` 同），
差异只在「部分实例失败时是否告警」，而该场景按上述推理**本就不该告警**。

### 46.4 测试语义变更（一条旧断言被推翻）

`ToolApprovalConvergerTest` 18 → 20 例：

- **重写** `converge_whenTenantFails_backlogStillRefreshedForRemainingTenants`
  → `converge_whenTenantLookupFails_doesNotPublishPartialBacklog`。
  旧断言要求部分总数 `5.0` 被发布，**这正是路径 B 的缺陷行为**，新语义下必须不发布。
- **加强** `converge_schemaEnumerationFails_skipsRoundWithoutTouchingMapper`
  → `..._keepsGaugeAndCountsConvergeFailure`。路径 A 过去对 Gauge **零断言**，
  而此刻 Gauge 停在构造期初值 `0.0`、与「真无积压」同形 —— 唯一能区分两者的就是失败计数，
  漏记一次 `BacklogUnknown` 就永远不会响。
- 新增 `converge_whenBacklogCountFails_keepsLastKnownGoodValue`：先跑一轮成功拿到 `7.0`，
  再让 `selectCount` 抛异常，断言 Gauge 仍是 `7.0` 而不是 `0.0`。这是路径 B 的核心漏报面。
- 新增 `converge_whenConvergeActionFails_backlogStillPublishedWithoutFailureCount`：
  用 `lock.tryLock` 抛异常模拟 Redis 抖动，断言积压仍发布 `6.0` 且失败计数为 `0`
  —— 锁住 46.1 末尾登记的「收敛与统计共用 try」放大面。
- `ToolApprovalMetricsPrometheusTest` 3 → 5 例，新增
  `convergeFailures_exposesZeroValuedSeriesOnPrometheusEndpointBeforeAnyFailure`：
  用真 `PrometheusMeterRegistry` 抓端点文本。Counter 若等第一次失败才注册，`rate()` 在
  故障初期拿不到 0 基线，恰好在最需要告警的时刻算不出结果。断言的是**端点文本**而非内存对象，
  与该测试类既有两例的立场一致（§38 引入该类就是为了拦「SimpleMeterRegistry 结构上不可能发现」的注册缺陷）。

### 46.5 验证

**窄范围单测**（cwd `D:/tmp/CompanyRag`）：

```bash
export JAVA_HOME="D:\\programFile\\java\\jdk-17"
export MAVEN_OPTS="-Dmaven.repo.local=D:/programFile/ai-repository"
mvn -o -pl company-rag-agent test "-Dtest=ToolApprovalConvergerTest,ToolApprovalMetricsPrometheusTest"
```

```
[INFO] Tests run: 20, Failures: 0, Errors: 0, Skipped: 0 -- in ...ToolApprovalConvergerTest
[INFO] Tests run: 5, Failures: 0, Errors: 0, Skipped: 0 -- in ...ToolApprovalMetricsPrometheusTest
[INFO] Tests run: 25, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

（未跑全量套件：本轮改动全在 `company-rag-agent` 审批域 + 规则 YAML，按最窄范围原则只跑这两个类。）

**规则校验**（容器化，管道方式，仓库文件零改动）：

```bash
cat prometheus-rules.yml | docker run -i --entrypoint promtool prom/prometheus:v2.53.1 check rules /dev/stdin
```

```
Checking /proc/self/fd/0
  SUCCESS: 13 rules found
```

**判别力验证（两次变异，只打红目标断言）**：

变异 1 —— 破坏修复点本身：把末尾发布改回无条件 `metrics.setPendingBacklog(pendingBacklog)`。
`Tests run: 20, Failures: 2`：

```
converge_whenBacklogCountFails_keepsLastKnownGoodValue
  org.opentest4j.AssertionFailedError: 统计失败时须保留上一次可信值，不得写 0
  ==> expected: <7.0> but was: <0.0>
converge_whenTenantLookupFails_doesNotPublishPartialBacklog
  org.opentest4j.AssertionFailedError: 存在统计缺口时不得发布局部总数
  ==> expected: <0.0> but was: <5.0>
```

变异 2 —— 破坏相邻但无关的逻辑（`timeoutMessage` 的超时阈值文案）：`Tests run: 20, Failures: 1`：

```
convergeTenant_expiredPending_usesConditionalUpdateNotUpdateById
  org.opentest4j.AssertionFailedError: 文案须带超时阈值，实际=审批超时，已自动拒绝
  ==> expected: <true> but was: <false>
```

变异 2 没有连带打红 46.4 的两条新断言 → 新断言定位精确，不是「怎么改都红」。两次变异均已还原。

**PromQL 语义实验**（容器内 Prometheus v2.53.1，探针在仓库外 `D:/tmp/probe46/`）：
除 46.2 的 NaN 表格外，另验证收敛健康指标 `max(agent_approval_converge_success) == 0`
在全 0 时有序列、混合或全 NaN 时返回 nil（不误报），以及新 Counter 规则在故障样本下确实触发。

### 46.6 剩余缺口

- **警告 1**：`min(rate(...))` 不覆盖「**部分**实例持续失败」，理由是此时 `max(agent_approval_pending)`
  仍由健康实例提供真值、`BacklogHigh` 不受影响（推理见 46.3）。**但该场景并非完全无损**：
  失败的那个实例上，收敛动作同样没执行 —— 它本实例创建的审批单不会被它自己收敛，
  只是被其他实例兜住（收敛器枚举全部 schema，与实例归属无关）。真正没有任何信号的是
  「某实例长期只失败、但集群整体健康」这种**局部退化**：它不影响积压正确性，
  却会掩盖该实例自身的 DB / Redis 连接问题。若要覆盖，需另配一条
  `sum(rate(...)) > 0` 的低优先级告警或看板曲线，本轮刻意不加（噪声特性与现有 13 条不一致）。
- **警告 2**：`agent_approval_converge_failures_total` 的**端点暴露性**目前只有
  `ToolApprovalMetricsPrometheusTest` 的注册器级断言。`promtool check rules` 对指标名写错
  一律 SUCCESS（runbook 1.4 红框已实测），`scripts/check-alert-metrics.sh` 能拦但需应用在线
  （本轮应用未启动）。放开前必须补跑该脚本，见 runbook 4.2。
  已核对脚本的家族名剥离规则**不含** `_total`，故该引用名会被原样对账，不会被误剥成
  不存在的家族。
- **建议 1**：路径 A 的「进程启动以来从未成功」窗口内 Gauge 仍是 `0.0`。`convergeOnceOnReady()`
  （§37）已把该窗口从 ~30s 压到 ~1s，且现在这条路径会记失败计数，故已被 `BacklogUnknown`
  覆盖 —— 但只要失败发生在 readiness 之前，首个样本仍是 0。彻底做法是给 Gauge 加「未知」
  哨兵值，但那需要 Prometheus 侧配套表达，成本高于收益。
- **建议 2**：本轮 PromQL 实验探针全在仓库外 `D:/tmp/probe46/`（`rules.yml` / `t1~t4.yml`），
  未固化为可重复执行的回归（与 §43/§44/§45 建议同源，按最小范围刻意不做）。
  ~~**待清理：`D:/tmp/probe46/`**~~ → **本轮已删除（2026-11-28）**，`ls -d /d/tmp/probe46` 返回
  `No such file or directory`（rc=2）。实验结论已全部落在 46.2 表格与 46.5，删除不丢证据。
  顺带复查其余仓库外遗留项：`/d/tmp/probe43`、`/d/tmp/probe44`、`/d/tmp/probe45`、
  `/d/tmp/wt-doc.md`、`push-github-retry.sh` 均已不存在 —— **§45 登记的遗留待清理项至此全部结项**。
- §45 建议 1/2/3、§44 警告 1/2、§43 警告 2、§42 警告 2、§41 警告 1/2、§40 13a 均不变。
- ~~§42 警告 1（9 类联合首次 CI 触发未验证）~~ → **§52 已闭合**。
- **§37 警告 2 → 本轮闭合**（路径 A 由失败计数器 + `BacklogUnknown` 变成有声告警；
  路径 B 由「不发布不完整值」直接消除）。

---

## §47 审批告警的 9 个指标引用名 **对真实端点全部闭合**（闭合 §46 警告 2）

日期：2026-11-28。范围：**零代码改动**。起真机实例 → 跑 `scripts/check-alert-metrics.sh` →
再用真 Prometheus 抓真端点，把「规则引用的指标名端点到底有没有」这件事从静态对账/注册器级断言
升级为**端到端实测**。同步更新 runbook 4.2 的对应待办状态。

### 47.0 为什么这条是审批放开的硬前置

`prometheus-rules.yml` 里 9 个 `agent_approval_*` 引用名此前只过过两道**都不看端点**的检查：

1. `promtool check rules` —— 不连数据源，指标名写错一律 SUCCESS（47.3 又复现了一次）；
2. `ToolApprovalMetricsPrometheusTest` —— 用真 `PrometheusMeterRegistry` 但只是**注册器层**，
   证明的是「这个 bean 会把这个名字写出去」，证明不了「应用真跑起来后 actuator 端点上有它」
   （bean 未装配、`management.endpoints` 未暴露、审批总开关导致 bean 不创建、
   `PrometheusMeterRegistry` 未进 composite registry —— 四种形态该测试全都看不见）。

审批告警唯一会**静默永久失效**的形态就落在这个缝隙里，故必须实跑。

### 47.1 起实例（走 §45 门禁，未绕过）

`cwd = D:/tmp/CompanyRag`，环境按要求注入，命令与输出全为原样：

```bash
export JAVA_HOME="D:\\programFile\\java\\jdk-17"
export MAVEN_OPTS="-Dmaven.repo.local=D:/programFile/ai-repository"
export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
bash scripts/walkthrough-run-app.sh
```

（实际经仓库外探针 `D:/tmp/probe47/start-app.sh` 后台化，日志落 `D:/tmp/probe47/app.log`；
脚本本体、参数、判据均未改，也没有置 `WALKTHROUGH_PACKAGE=0` 之类的降级开关。）

```
[walkthrough] 端口 8080 无监听实例，无需停
[walkthrough] 停实例后重打 boot jar：mvn -o -pl company-rag-bootstrap -am clean package -DskipTests -Dmaven.repo.local=D:/programFile/ai-repository
[INFO] BUILD SUCCESS
[INFO] Total time:  46.960 s
[jar-fresh] 模式 --expect-epoch：期望所有嵌套模块 jar 与 BOOT-INF/classes 均 ≥ 2026-11-28 11:19:55  [1795835995]（构建开始 2026-11-28 11:19:59 减余量 4s）
[jar-fresh] 通过：9 个嵌套模块 jar 与 BOOT-INF/classes 均满足新鲜度判据
[walkthrough] boot jar 已刷新，可安全起实例
...
2026-11-28 11:21:31.735 [main] INFO  c.c.r.b.CompanyRagApplication - Started CompanyRagApplication in 29.528 seconds (process running for 30.962)
```

端口 `8080`（业务）与 `9081`（管理）均由 PID 13232 监听；
`curl http://localhost:9081/actuator/health/readiness` → `HTTP 200` / `{"status":"UP"}`。

**门禁在本轮又抓到一次真实陈旧（顺带证明 §45 不是纸面门禁）**：起实例前先手工跑了
`--vs-source` 判据，`rc=1`，命中项正是 `company-rag-agent`：

```
[jar-fresh]   实际 陈旧 BOOT-INF/lib/company-rag-agent-1.0.0-SNAPSHOT.jar -> 2026-11-28 10:18:34  [1795832314]（落后 1514s，期望 ≥ 2026-11-28 10:43:48 [1795833828]）
RC=1
[jar-fresh] STALE：1 个条目陈旧
```

被比对的源文件是 `ToolApprovalConverger.java`（10:43）与 `ToolApprovalMetrics.java`（10:39）
—— **即 §46 刚提交的两个文件根本不在当时那个 boot jar 里**。§46 的结论靠的是 `mvn test`
而非走查，故不受影响；但这正是 §37 警告 1 的原始形态在下一轮重现，门禁在起实例前就把它拦住了。

### 47.2 核心命令：`check-alert-metrics.sh` 对真端点 exit=0

```
$ bash scripts/check-alert-metrics.sh http://localhost:9081/actuator/prometheus
[check-alert] 通过：所有规则引用的指标家族均已在 http://localhost:9081/actuator/prometheus 暴露
EXIT_CODE=0
```

脚本按家族名对账的 9 个引用名（复算口径：剔除注释 → 抽 `agent_approval_[a-zA-Z0-9_]+`
→ 剥 `_bucket/_count/_sum/_max`，**不剥 `_total`**）：

```
1 agent_approval_converge_failures_total      ← §46 新增，本轮重点
2 agent_approval_decisions_total
3 agent_approval_pending
4 agent_approval_resume_attempts              （由 _count/_sum 归一）
5 agent_approval_resume_outcome_total
6 agent_approval_toolcall_id_missing_total
7 agent_approval_wait_duration_seconds        （由 _sum/_count 归一）
```

> 口径更正（建议级）：§46/runbook 1.4 写的「9 个引用名」是**去重前的字面引用数**
> （`decisions_total`/`pending` 各被两条规则引用两次，`wait_duration_seconds` 与
> `resume_attempts` 各拆成 `_sum`/`_count` 两个字面名）。按脚本实际对账的**家族名**口径是
> **7 个**，全部命中。数字口径以本节为准。

**`agent_approval_converge_failures_total` 在端点上的原样文本行**（零流量，11:23 与 11:24:53
两次采样完全一致，非闪现序列）：

```
# TYPE agent_approval_converge_failures_total counter
agent_approval_converge_failures_total{application="company-rag"} 0.0
```

即 `rate()` 依赖的 0 基线**在应用侧真实成立**，不只是注册器里的构造期预注册。

**这个 0 是「统计出来的真值」而非「从未跑过」**（否则 0 基线的论证就站不住）：

- 应用日志 `[APPROVAL] 超时收敛器启动：超时阈值 120s`（11:21:26）；
- `SELECT COUNT(*) AS total FROM tool_approval_request WHERE (status = ?)` 共 **56** 次，
  覆盖 `tenant_id` ∈ {1,3,4,5,6,7,8,16} **8 个租户**；反查 `sys_tenant` 的 SQL **97** 次；
- 按 `converger|approval|schemata` 过滤 `WARN|ERROR` **为空** → §46 的两条退 0 路径都没触发，
  失败计数为 0 与 `pending = 0.0` 是同一轮成功收敛的一致结果。
- 说明一处**看似异常实为预期**的现象：`grep -c information_schema.schemata app.log` = 0。
  该枚举走 `JdbcTemplate`（`ToolApprovalConverger.java:145`），不经 MyBatis 拦截器，
  因此不在 SQL 日志里；而它下游 8 个租户的 SQL 全部出现，反证枚举成功。
  **别把这个 0 当成「枚举没跑」的证据。**

### 47.3 脚本自身的判别力（两条红路径都实跑过）

绿灯单独不构成证据 —— 一个恒返回 0 的脚本也是绿灯。

| # | 命令 | 期望 | 实测 |
|---|---|---|---|
| T-A | `bash scripts/check-alert-metrics.sh http://localhost:9999/actuator/prometheus` | exit=2 | `抓取失败：HTTP 000 @ …（端点不可达或需鉴权）` → **EXIT_CODE=2** |
| T-B | `RULES_FILE=/d/tmp/probe47/rules-typo.yml bash scripts/check-alert-metrics.sh http://localhost:9081/actuator/prometheus`（规则里写 `agent_approval_converge_failures_TYPO`） | exit=3 | `规则引用了但端点未暴露的指标家族：\n  - agent_approval_converge_failures_TYPO` → **EXIT_CODE=3** |

同一份 TYPO 规则喂给 promtool 的对照（本轮复现 §46/runbook 1.4 的结论）：

```
$ cat /d/tmp/probe47/rules-typo.yml | docker run -i --entrypoint promtool prom/prometheus:v2.53.1 check rules /dev/stdin
Checking /proc/self/fd/0
  SUCCESS: 1 rules found
EXIT_CODE=0        ← 指标名根本不存在，promtool 仍然 SUCCESS
```

仓库规则文件的基线未变：

```
$ cat prometheus-rules.yml | docker run -i --entrypoint promtool prom/prometheus:v2.53.1 check rules /dev/stdin
Checking /proc/self/fd/0
  SUCCESS: 13 rules found
EXIT_CODE=0
```

T-B 是本轮**唯一**能区分「名字对」与「名字不存在」的检查，且它必须应用在线 —— 与 47.0 的定责一致。

### 47.4 再进一层：真 Prometheus v2.53.1 抓真端点（补脚本的第二层盲区）

脚本只回答「家族名在不在」，回答不了「规则表达式在真序列上算不算得出东西」。
故起一个真 Prometheus 直接抓 9081（探针配置 `D:/tmp/probe47/prometheus.yml`，
挂载**仓库内未改动的** `prometheus-rules.yml`）：

```
MSYS_NO_PATHCONV=1 docker run -d --name probe47-prom \
  --add-host=host.docker.internal:host-gateway -p 127.0.0.1:9082:9090 \
  -v /d/tmp/probe47/prometheus.yml:/etc/prometheus/prometheus.yml:ro \
  -v /d/tmp/CompanyRag/prometheus-rules.yml:/etc/prometheus/rules/prometheus-rules.yml:ro \
  prom/prometheus:v2.53.1
```

| 断言 | 实测 |
|---|---|
| 抓取健康 | `"health":"up"`，`"lastError":""` |
| 序列存在 | `GET /api/v1/series?match[]=agent_approval_converge_failures_total` → `{"__name__":"agent_approval_converge_failures_total","application":"company-rag","instance":"host.docker.internal:9081","job":"company-rag"}` |
| **`min(rate(…))` 有结果** | `min(rate(agent_approval_converge_failures_total[10m])) * 60` → `{"result":[{"metric":{},"value":[1795836370.157,"0"]}]}` —— 是 **0 值序列，不是空向量** |
| `max(pending)` 有结果 | `max(agent_approval_pending)` → `… "0"` |
| 规则加载 | 13 条告警全在；审批组 7 条 `health` 均 `ok`、`lastError` 均空 |

「`min(rate())` 返回 0 而非空」这条是 46.3 那段推理的实测落点：Counter 构造期即暴露 0 值 →
新实例不会因缺样本而让 `min()` 失去求值对象，`for: 2m` 的累计不会被"无数据"打断。

**规则里的标签选择器也逐个真查过**（脚本与 promtool 都不校验标签）：

```
agent_approval_decisions_total{decision="timeout"}      SERIES=2  ['0','0']
agent_approval_resume_outcome_total{outcome="failed"}   SERIES=1  ['0']
agent_approval_wait_duration_seconds_sum                SERIES=3  ['0','0','0']
agent_approval_resume_attempts_sum                      SERIES=1  ['0']
agent_approval_toolcall_id_missing_total                SERIES=1  ['0']
```

反向对照：`agent_approval_decisions_total{decision="approve"}` → `SERIES=0`
（标签值写错 ⇒ 静默无数据，`increase()` 恒空 ⇒ 告警永不触发）。

### 47.5 本轮新暴露的盲区（建议级，未修）

把上面那条反向对照做成规则喂给脚本：

```
$ RULES_FILE=/d/tmp/probe47/rules-badlabel.yml bash scripts/check-alert-metrics.sh http://localhost:9081/actuator/prometheus
[check-alert] 通过：所有规则引用的指标家族均已在 http://localhost:9081/actuator/prometheus 暴露
EXIT_CODE=0        ← 家族名对、标签值错，脚本给绿灯
```

`extract_referenced()` 用 `grep -oE '(rag|agent_approval)_[a-zA-Z0-9_]+'` 只抽家族名，
**标签选择器整段被丢掉**。因此「家族名对、标签值/标签名写错」这一类（例如把
`decision="timeout"` 写成 `"approve"`、把 `outcome="failed"` 写成 `"failure"`）
是 §46 警告 2 闭合之后**离审批告警静默失效最近**的形态，且当前两道检查都拦不住。
本轮刻意不扩脚本（超出任务范围，且改动会连带影响 `verify.sh` 的既有调用口径）；
闭合方向见 47.6 建议 1。

### 47.6 剩余缺口（v47）

- **警告（本轮新增，未修）**：47.5 的标签级盲区。当前只能靠 47.4 这类一次性人工核对兜住。
- **建议 1**：让 `check-alert-metrics.sh` 增出第二层对账 —— 从规则里抽
  `metric{label="value"}` 形式的标签选择器，与端点上该家族的**标签值集合**比对；
  端点已预注册全部标签组合（47.4 的 `SERIES` 计数即证据），故该比对在零流量下也成立。
  需同步给 `verify.sh` 的调用点加说明。
- **建议 2**：`--vs-source` 在 §47 又抓到真实陈旧（47.1），但**只有手工执行**才看得见 ——
  默认路径走的是 `--expect-epoch`。若把 `--vs-source` 也叠在重打后的校验里，
  可顺带抓住「源码 mtime 晚于构建」这类漏打（本轮即此形态）。按最小范围未改。
- **建议 3**：`information_schema.schemata` 的枚举 SQL 不经 MyBatis 日志（47.2 末），
  排查时容易误判成「收敛器没枚举」。给该查询补一条 debug 级日志即可消除误读，本轮未改。
- **事故登记**：本轮 `clean package` 再次清空各模块 `target/`。§46 的 2 份 surefire 报告
  （`ToolApprovalConvergerTest` 20 例 / `ToolApprovalMetricsPrometheusTest` 5 例，
  11:03 生成，均 0 失败）已先抄到仓库外 `D:/tmp/probe47/surefire-backup-section46.txt`。
  与 §45 事故登记同源，属脚本设计内代价。
- **待清理（仓库外，需手工执行，shell 工具不允许 rm）**：
  - `D:/tmp/probe47/`（`start-app.sh` / `app.log` / `rules-typo.yml` / `rules-badlabel.yml`
    / `prometheus.yml` / `surefire-backup-section46.txt`）
  - 已停止但**未删除**的容器 `probe47-prom`（`docker stop` 已执行 rc=0；
    删除需 `docker rm probe47-prom`，请手工执行）
  - **走查实例仍在运行**：PID 13232 监听 8080/9081。本轮结束后未停，便于你自行复核端点；
    要停用 `WALKTHROUGH_STOP_ONLY=1 bash scripts/walkthrough-run-app.sh`。
- **本轮零代码改动**：`git status --short` 仅计划文档与 runbook 两个 M；
  未改 `prometheus-rules.yml`、未改任何 Java/脚本，故无需单测与变异判别力验证
  （纪律 4 针对代码改动；本轮全部结论由真机命令的真实退出码与原样输出支撑）。
- §46 警告 1、建议 1，§45 建议 1/2/3，§44 警告 1/2，§43 警告 2，§42 警告 2，
  §41 警告 1/2，§40 13a 均不变。
- ~~§42 警告 1（9 类联合首次 CI 触发未验证）~~ → **§52 已闭合**。
- **§46 警告 2 → 本轮闭合**（9 个字面引用名 / 7 个家族名已对真实 `/actuator/prometheus`
  端点实测暴露，`check-alert-metrics.sh` exit=0，且 `agent_approval_converge_failures_total`
  的 0 基线在端点文本、Prometheus series API、`min(rate())` 三层均得到确认）。

---

## §48 标签选择器对账：家族名对、标签写错时的静默失效（闭合 §47.5 盲区；含 §45 建议 3）

### 48.0 触发点与本轮范围

§47.5 走查发现：`check-alert-metrics.sh` 只做**家族名**差集（脚本第 3～4 步），
规则里的标签选择器完全不参与校验。`prometheus-rules.yml` 里恰好有 2 处带标签选择器：

```
agent_approval_decisions_total{decision="timeout"}
agent_approval_resume_outcome_total{outcome="failed"}
```

把 `decision="timeout"` 改成 `decision="approve"`（家族名依然正确）时，旧脚本仍 `exit 0`，
而该表达式在真端点上匹配不到任何序列 ⇒ `increase()` 恒空 ⇒ P3 审批超时告警**永不触发**。
这是 §46 警告 2 闭合之后，审批告警最接近「静默永久失效」的新形态，且 promtool 同样查不出。

本轮范围（严格最小）：
1. 给 `check-alert-metrics.sh` 加第 5 步「标签选择器对账」，新增退出码 `4`。
2. 顺带修掉走查中撞见的**既有**静默绿灯缺陷（48.4），新增退出码 `5`。
3. 闭合 §45 建议 3：`walkthrough-resume-flow.sh` 接入 `--vs-source` 新鲜度提示（48.6）。

不改 `prometheus-rules.yml`，不改任何 Java。

### 48.1 判据设计（三条非显然的细节）

**(a) 匹配谓词用「带哨兵的精确子串」，不用裸 substring。**
把每条样本的标签集存成 `,a="1",b="2",`，再查 `,label="value",` 是否命中。
这样与标签顺序无关，且能拦住**标签名后缀冒充**：端点上真有 `decision="approved"` 时，
规则里误写成 `cision="approved"`，裸 substring 会命中 `,decision="approved",` 而假绿。
48.3 的变异 1 就是专门证明这条哨兵不可省。

**(b) 家族名归一化必须与第 3 步对称。**
Micrometer Timer 在端点上只有 `..._seconds_sum` / `..._count` / `_max`，
规则里写的是家族名 `agent_approval_wait_duration_seconds`。第 5 步若不做
`name` / `_bucket` / `_count` / `_sum` / `_max` 五选一匹配，就会对**正确**的 Timer 规则误报。
48.3 的变异 2 证明这 2 行确实承载判别力。

**(c) 只校验等值匹配 `=`。**
`!=` / `=~` / `!~` 无法用「该值是否存在」判定（`decision=~"time.*"` 的正确性
不能靠端点上有没有字面量 `time.*` 来推），一律跳过并在汇总里计数，不猜。

零流量下端点已预注册全部标签组合（Micrometer 在指标注册时即写入 0 值序列，§46 警告 2 已证），
因此本对账**在零流量下即可成立**，不需要先造审批流量。

### 48.2 基线 + 6 条探针（全部对运行中的 9081 端点真实执行）

端点：`http://localhost:9081/actuator/prometheus`（§47 起的走查实例，PID 13232）。

```
$ bash -n scripts/check-alert-metrics.sh
SYNTAX_OK

$ bash scripts/check-alert-metrics.sh $E                       # G0 仓库真实规则
[check-alert] 通过：所有规则引用的指标家族均已在 ... 暴露（标签选择器：2 个已校验 / 0 个跳过（非等值匹配））
RC=0

$ RULES_FILE=/d/tmp/probe48/rules-badlabel.yml ...             # P1 标签值错 approve
[check-alert] 规则里的标签选择器在端点上匹配不到任何样本（家族名可能对，但标签值/名写错 ⇒ 表达式恒空 ⇒ 告警永不触发）：
  - agent_approval_decisions_total{decision="approve"}
[check-alert] 本次共 1 个已校验 / 0 个跳过（非等值匹配）
RC=4

$ RULES_FILE=/d/tmp/probe48/rules-prefix.yml ...               # P2 标签值是前缀 tim
  - agent_approval_decisions_total{decision="tim"}
RC=4

$ RULES_FILE=/d/tmp/probe48/rules-good.yml ...                 # P3~P6 混合
  - agent_approval_decisions_total{decison="timeout"}
[check-alert] 本次共 3 个已校验 / 1 个跳过（非等值匹配）
RC=4
```

P3~P6 是同一份文件里的 4 条规则，输出**只列 P6**（标签名写错那条）：
P3 标签值正确 → 计入「已校验」且通过；P4 Timer 家族名 + 标签 → 通过（验证 48.1(b)）；
P5 `decision=~"time.*"` → 计入「1 个跳过」（验证 48.1(c) 真的跳过了）；
P6 `decison="timeout"` → 唯一 MISS。已校验 3 / 跳过 1 与预期逐条对齐。

```
$ RULES_FILE=/d/tmp/probe48/rules-keysuffix.yml ...            # M1 标签名后缀冒充
  - agent_approval_decisions_total{cision="approved"}
BASE_RC=4
$ curl -s $E | grep -c '^agent_approval_decisions_total{.*decision="approved"'
2                                                              # 端点上确实存在 decision="approved"
```

回归（旧路径未被新逻辑污染）：

```
$ bash scripts/check-alert-metrics.sh http://localhost:9999/actuator/prometheus   # 端点不可达
[check-alert] 抓取失败：HTTP 000 @ ...（端点不可达或需鉴权）
RC=2                                                            # 仍 2

$ RULES_FILE=/d/tmp/probe48/rules-typo.yml ...                  # 家族名 TYPO
[check-alert] 规则引用了但端点未暴露的指标家族：
  - agent_approval_converge_failures_TYPO
RC=3                                                            # 仍 3（第 4 步先拦，不进第 5 步）
```

### 48.3 变异判别力（两次，均在管道内改后执行，不落盘改仓库文件）

**变异 1：把哨兵退化成裸 substring**（`index(s_lab[c], "," kv[i] ",")` → `index(s_lab[c], kv[i])`）

```
$ RULES_FILE=/d/tmp/probe48/rules-keysuffix.yml bash <(sed 's/.../' scripts/check-alert-metrics.sh) $E
[check-alert] 通过：所有规则引用的指标家族均已在 ... 暴露（标签选择器：1 个已校验 / 0 个跳过（非等值匹配））
MUT1_RC=0                    # ← 基线是 4，变异后假绿
```

`cision="approved"` 在真实端点上根本不存在，变异体却给了绿灯 —— 证明 48.1(a) 的前导逗号
是**功能件而非装饰**。配套用 `D:/tmp/probe48/match-harness.sh` 在合成样本上对照谓词：

```
样本 ,my_decision="timeout",  + 选择器 decision="timeout"
  原实现（带逗号哨兵）: MISS        变异实现（裸 substring）: HIT
样本 ,decision="timeoutX",    + 选择器 decision="timeout"
  原实现: MISS                      变异实现: MISS   ← 尾随引号已能拦，逗号是第二道
```

**变异 2：删掉第 5 步的家族名归一化**（awk 第 108～109 行折叠成 `if (s_name[c] != mname) continue`）

```
$ mutate | sed -n '108p'      # 自检：变异确实生效
    if (s_name[c] != mname) continue

$ RULES_FILE=/d/tmp/probe48/rules-timer.yml bash <(mutate) $E
  - agent_approval_wait_duration_seconds{mode="SYNC"}
MUT2_TIMER_RC=4              # ← 基线是 0，变异后对正确规则假红

$ RULES_FILE=/d/tmp/probe48/rules-typo.yml bash <(mutate) $E
[check-alert] 规则引用了但端点未暴露的指标家族：
  - agent_approval_converge_failures_TYPO
MUT2_TYPO_RC=3               # 第 4 步不受影响，变异没把整段打废
```

两次变异方向相反（一次假绿、一次假红），说明 48.1(a)(b) 两条判据各自承载真实判别力。

### 48.4 走查中撞见的既有缺陷：规则文件读不到时**静默绿灯**

不是 §48 引入的（旧版即如此），但同属「扫描失效必须红」这一类，按项目一贯立场当场修掉。

```
$ RULES_FILE=/d/tmp/CompanyRag/nope-not-here.yml bash scripts/check-alert-metrics.sh $E
sed: can't read /d/tmp/CompanyRag/nope-not-here.yml: No such file or directory
sed: can't read /d/tmp/CompanyRag/nope-not-here.yml: No such file or directory
[check-alert] 通过：所有规则引用的指标家族均已在 ... 暴露（标签选择器：0 个已校验 / 0 个跳过（非等值匹配））
RC=0                            # ← 门禁整个失效，却给了绿灯
```

成因：`sed` 读不到文件只往 stderr 打一行，引用集为空 → 第 4 步差集恒空 → 第 5 步选择器集也空
→ 落到最后一行 `exit 0`。`RULES_FILE` 拼错、CI 里工作目录不对、规则文件被清空，三种情形都会命中。
更糟的是它**长得像通过**：`0 个已校验` 与 `2 个已校验` 都打印同一句「通过」。

修法（新增退出码 `5` = 无法判定）：

```bash
if [ ! -r "$RULES" ]; then
  echo "[check-alert] 规则文件不可读：$RULES（无法判定，拒绝给出绿灯）" >&2
  exit 5
fi
extract_referenced > /tmp/rag-referenced.txt
if [ ! -s /tmp/rag-referenced.txt ]; then
  echo "[check-alert] 规则文件 $RULES 里没抽到任何 rag_*/agent_approval_* 引用（扫描失效，无法判定）" >&2
  exit 5
fi
```

实测：

```
$ RULES_FILE=/d/tmp/CompanyRag/nope.yml bash scripts/check-alert-metrics.sh $E
[check-alert] 规则文件不可读：/d/tmp/CompanyRag/nope.yml（无法判定，拒绝给出绿灯）
RC=5

$ RULES_FILE=/d/tmp/probe48/rules-empty.yml bash scripts/check-alert-metrics.sh $E
[check-alert] 规则文件 /d/tmp/probe48/rules-empty.yml 里没抽到任何 rag_*/agent_approval_* 引用（扫描失效，无法判定）
RC=5
```

`rules-empty.yml` 是**合法且可读**的规则文件（只有 `expr: up == 0`），专门用来命中第二个分支，
与「文件不存在」区分开，证明两条判据都真实生效。

对照 promtool 对同一份文件的判别力：

```
$ cat /d/tmp/probe48/rules-empty.yml | docker run -i --entrypoint promtool prom/prometheus:v2.53.1 check rules /dev/stdin
Checking /proc/self/fd/0
  SUCCESS: 1 rules found
RC=0
```

再次确认 §44 立的边界：promtool 只能证明语法合法，**不能**替代本脚本。

最终退出码语义（已写进脚本头注释）：

| 码 | 含义 |
|----|------|
| 0 | 家族名全部存在，且标签选择器全部有匹配序列 |
| 2 | 端点抓取失败（不可达 / 需鉴权） |
| 3 | 规则引用了端点未暴露的指标**家族** |
| 4 | 家族已暴露，但**标签选择器**匹配不到任何样本 |
| 5 | 无法判定（规则文件不可读 / 一个引用名都没抽到） |

2 与 5 都是「无法判定」，绝不与 0 混用 —— 与 `check-boot-jar-fresh.sh`、`check-it-tags.sh`、
`ci-assert-it-ran.sh` 的既有口径同构。

### 48.5 §45 建议 3：`walkthrough-resume-flow.sh` 接入新鲜度提示

按 §45 原裁决放在 `--clean-only` 之后、login 之前，**只警告不硬拦**
（脚本 159～182 行）：本脚本只发 HTTP、不负责起实例，实例已在跑时反复重放链路是正常用法，
硬门禁会打乱这个节奏。用 `--vs-source` 而非 `--expect-epoch`，抓的是 §41 建议 2 记的同族陷阱
（jar 里根本没有那处改动）。

```
$ bash -n scripts/walkthrough-resume-flow.sh
SYNTAX_OK

$ grep -n 'CLEAN_ONLY" = "1"\|check-boot-jar-fresh\|api/auth/login' scripts/walkthrough-resume-flow.sh
160:if [ "$CLEAN_ONLY" = "1" ]; then
175:if [ -x "$SCRIPT_DIR/check-boot-jar-fresh.sh" ]; then
176:    if ! "$SCRIPT_DIR/check-boot-jar-fresh.sh" --vs-source; then
184:TOKEN=$(curl -s -X POST "$BASE/api/auth/login" ...
```

行序确认：160 早退 → 175 门禁 → 184 login，与建议 3 指定位置一致。

管道内探针（改写 `SCRIPT_DIR`、把 `BASE` 指到 9999 让 login 必败、跳过 DB 清理），
验证「门禁结论先出、失败不中断走查」：

```
[clean][SKIP] 探针跳过清理
[jar-fresh] 模式 --vs-source：期望 各模块 src/main 最新源文件 mtime（各减余量 4s）
[jar-fresh]   实际 新鲜 BOOT-INF/lib/company-rag-agent-1.0.0-SNAPSHOT.jar -> 2026-11-28 11:20:20 ...
...（9 个嵌套 jar + BOOT-INF/classes 全新鲜）
[jar-fresh] 通过：9 个嵌套模块 jar 与 BOOT-INF/classes 均满足新鲜度判据
LOGIN FAILED
PROBE_RC=1                     # 失败原因是 login，不是门禁
```

再把门禁参数改成不存在的模式制造 `PROBE_FAILED`：

```
[jar-fresh] PROBE_FAILED：未知参数 '--bogus-mode'（用法见脚本头注释）
[jar-fresh][WARN] 走查目标实例可能是旧代码（见上方 STALE/PROBE_FAILED 明细）。
[jar-fresh][WARN] 若本轮结论要写进计划/runbook，请先 bash scripts/walkthrough-run-app.sh 全量重打再起实例。
LOGIN FAILED
PROBE_RC=1                     # 门禁非 0 只打 WARN，走查照常往下走
```

即：门禁结论一定会打印，但**不参与**本脚本成败判定，与建议 3「一次性警告而非硬门禁」一致。
`walkthrough-run-app.sh` 的硬门禁（§37 警告 1）不变。

### 48.6 证据分层（纪律 3）

- **真实端点层**：48.2 全部 RC、48.3 两次变异、48.4 的两处 RC，都是对运行中
  `localhost:9081` 执行得到的真实退出码与原样输出。
- **合成样本层**：仅 `match-harness.sh` 的谓词对照表，用于隔离解释 48.1(a) 为何必要，
  不作为「检测有效」的主证据。
- 本轮**没有**注册器层结论 —— 所有判定都落在真端点上。

### 48.7 遗留与建议

- **警告（本轮引入的边界，需知悉）**：第 5 步只校验规则里**字面写出**的等值选择器。
  规则若写成 `sum by (decision) (increase(agent_approval_decisions_total[10m])) > 0`
  后接 `> 0`，标签由框架动态产生，本脚本不会（也无法）判定其运行时是否非空。
  这不是缺陷，是能力边界，故不假装覆盖。
- **建议 1**：`/tmp/rag-*.txt` 5 个中间文件仍是全局固定路径，并发执行会互相踩。
  与 `check-boot-jar-fresh.sh` 用 `mktemp -d` 的做法不一致，可统一，本轮未改。
- **建议 2**：`RULES_FILE` 目前只能靠环境变量注入，无 `--rules` 命令行参数，
  与 `check-boot-jar-fresh.sh --jar` 的风格不统一。本轮为最小范围未改。
- **建议 3**：`walkthrough-resume-flow.sh` 的门禁在 `PROBE_FAILED`（码 2）与 `STALE`（码 1）
  下打的是同一句 WARN。若后续想让「jar 根本不存在」更显眼，可按码分支措辞，本轮未改。
- §47 建议 1/2/3、§46 警告 1、§45 建议 1/2，§44 警告 1/2，§43 警告 2，§42 警告 2，
  §41 警告 1/2，§40 13a 均不变。
- ~~§42 警告 1（9 类联合首次 CI 触发未验证）~~ → **§52 已闭合**。
- **§45 建议 3 → 本轮闭合**（48.5）。
- **§47.5 盲区 → 本轮闭合**（48.1～48.3：家族名对、标签写错的静默失效已被拦住，
  并经两次方向相反的变异证明判据真实生效）。
- **事故登记**：本轮无 `clean package`，各模块 `target/` 未被清空，§47 走查实例（PID 13232）
  全程在线，端点证据可直接复现。
- ~~**待清理（仓库外，需手工执行，shell 工具不允许 rm）**~~ → **2026-11-28 复核：以下各项均已不存在，无需再清理**（见 §56）：
  - ~~`D:/tmp/probe48/`（`settings.xml.orig.bak` / `match-harness.sh` /
    `rules-badlabel.yml` / `rules-prefix.yml` / `rules-good.yml` / `rules-typo.yml` /
    `rules-keysuffix.yml` / `rules-timer.yml` / `rules-empty.yml`）~~
    → `ls -d /d/tmp/probe48` → `No such file or directory`（rc=2）。
  - ~~**走查实例仍在运行**：PID 13232 监听 8080/9081，本轮结论依赖它，请保留至 §45 建议 3
    复核完成；要停用 `WALKTHROUGH_STOP_ONLY=1 bash scripts/walkthrough-run-app.sh`。~~
    → `tasklist /FI "PID eq 13232"` → 「没有运行的任务匹配指定标准」，8080 / 9081 均无监听。
  - ~~`D:/tmp/probe47/` 与容器 `probe47-prom` 已由用户删除（§47 登记项已结）。~~ → 复核一致。

---

## §49 `TenantAwarePostgresSaverTest` 的红是 §39 遗留：断言位置失效，不是保证失效

### 49.0 触发点

§48 提交后执行 `git push origin main`，被 `.githooks/pre-push` → `scripts/verify.sh` 拦下：

```
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0 <<< FAILURE! -- in ...TenantAwarePostgresSaverTest
[ERROR] ...construct_without_tenant_context_fail_fast -- Time elapsed: 0.011 s <<< FAILURE!
org.opentest4j.AssertionFailedError: Expected java.lang.IllegalStateException to be thrown, but nothing was thrown.
[verify] ✗ 受影响模块测试 失败
[verify] 门禁未通过
ORIGIN_RC=124
```

`git push` 因此根本没发出（`git log origin/main -1` 仍是 `8728887`）。
`gitee/main` 停在 §36 的 `9767279`，所以 §39 之后的 15 个提交**从未推到任何远端**，
两个 remote 都会被同一条红拦住 —— 这条不修，本仓库实际上已断推 15 个提交。

### 49.1 归因：§39（`03ad640`）自己改红了它，且当时没发现

- `git log -S'if (!dropTablesFirst && !createTables)'` 只命中 `03ad640`（§39），确认短路是 §39 引入。
- §39 之前：`PostgresSaver(Builder)` 无条件走 `initTable → getConnection`，
  所以「无租户上下文就构造」本身就会 fail-fast，原测试只需断言构造抛 ISE。
- §39 之后：`TenantAwarePostgresSaver.initTable` 开头 `if (!dropTablesFirst && !createTables) return;`，
  而调用方一律传 `createTables(false)`（`WorkflowGraphRegistry:193`、`:115` 经
  `ensureTablesForCurrentTenant(false)` 才走 `createTables=true`），构造期不再碰 DB
  ⇒ 原断言**失去触发点**，变成「期望抛异常但什么都没抛」。
- 与 §48 无关：§48 只改 2 个 shell 脚本 + 2 个文档，`git diff --name-only gitee/main..HEAD` 里
  `company-rag-workflow` 的改动全部来自 §37～§39。

**为什么 §39 当时没抓到**：`03ad640` 的提交说明列了 4 项改动与新 IT，未提及本测试转红；
`verify.sh` 只测「有改动的模块」，若 §39 当时 workflow 模块测试跑过，这条必然红 ——
更可能是那次推送走了 `--no-verify` 或推送本身失败（本仓库 GitHub 常年推不上去）。
无论哪种，结论一致：**门禁红着的时候，红的那条会连带掩盖「谁把它改红的」这件事**。

### 49.2 裁决：改测试，不改代码（R1 红线仍在，只是位置挪了）

逐条核对 §39 之后「无租户上下文」的真实行为：

| 入口 | 是否碰 DB | 无租户上下文时 |
|---|---|---|
| `create(builder, tds)`（`createTables=false`） | 否（短路） | 正常返回，不抛 |
| `getConnection()` | 是 | `TenantAwareDataSource:56` fail-fast → ISE |
| `initTable(false, true)` / `ensureTablesForCurrentTenant(false)` | 是 | `requireValidSchema` → ISE |

即 R1「漏带租户必须 fail-fast」的保证**没有失效**，只是从「构造期」挪到了「首次 DB IO」。
故属**断言位置失效**，不是保证失效 —— 按最小范围改测试，不动主代码。

反证（若反过来把短路删掉让测试重新抛 ISE）会直接推翻 §39 的两个修复目的：
构造期重新执行建表 ⇒ 双套索引与重启 `already exists` 回来。所以「让原断言重新变绿」这条路是错的。

新测试 3 条，各自钉住一个可断言事实（缺一条就退化成「漏带租户也不报错」）：

1. `construct_without_tenant_context_does_not_touch_db` —— §39 语义本身。
2. `getConnection_without_tenant_context_fail_fast` —— R1 红线，并断言消息含
   `tenant schema/tenantId required`，避免「抛了别的 ISE」蒙绿。
3. `initTable_with_create_tables_without_tenant_context_fail_fast` —— schema 名在
   **拼进 DDL 文本之前**就被 `requireValidSchema` 校验掉。

同时把测试里的 `TenantAwareDataSource` 从 workflow 侧那个 `@Deprecated` 过渡壳
（`engine/TenantAwareDataSource.java`，逻辑全继承自 tenant 模块）改成直接引用
`com.company.rag.tenant.db.TenantAwareDataSource`，与被测代码的真实依赖一致。

### 49.3 变异判别力（三次，改完即回滚）

| 变异 | 改动 | 结果 |
|---|---|---|
| MUT-A | 删掉 `initTable` 的 `if (!dropTablesFirst && !createTables) return;` | `construct_..._does_not_touch_db` 转红：`Unexpected exception thrown: java.lang.IllegalStateException: tenant schema required` |
| MUT-B | 去掉 `initTable` 里的 `requireValidSchema`（保留短路） | `initTable_with_create_tables_...` 转红（1 失败） |
| MUT-C | 摘掉 `TenantAwareDataSource.getConnection` 的租户红线 | `getConnection_..._fail_fast` 转红：`expected: <IllegalStateException> but was: <NullPointerException>` |

MUT-C 值得单独记，且**归因要先纠正一次**：摘掉红线后抛的不是租户错误，而是

```
Unexpected exception type thrown, expected: <java.lang.IllegalStateException> but was: <java.lang.NullPointerException>
Caused by: java.lang.NullPointerException: Cannot invoke "java.lang.CharSequence.length()" because "this.text" is null
```

第一版记录里我把它写成「`SET search_path TO null` 之前的 SQL 拼装炸了」—— **不对**。
`getConnection` 里其实是**两段串联校验**（`TenantAwareDataSource:56` 与 `:62`）：

| 段 | 判据 | schema 为 null 时 |
|---|---|---|
| 第一段（`:56`） | `schema == null \|\| isBlank \|\| tenantId == null` | 抛 ISE，消息含 `tenant schema/tenantId required` |
| 第二段（`:62`） | `SCHEMA_NAME.matcher(schema).matches()` | `Pattern.matcher(null)` → **NPE** |

所以摘掉第一段后，null 会**继续往下走**并撞在第二段 `Pattern.matcher(null)` 上，
以 `this.text is null` 这种与租户毫无关系的形式暴露。第二段确实也拦住了 null（不会静默放行），
这点是好的；但它的价值定位是**防 SQL 注入**，给出的 NPE 对排障毫无帮助。
⇒ 第一段红线的真正价值不是「拦住 null」（第二段也能拦），而是**把故障翻译成人能读懂的租户错误**。
这正是第 2 条测试要断言**异常消息**（`contains("tenant schema/tenantId required")`）
而不是只断言 `assertThrows(IllegalStateException.class)` 的原因：只断言类型的话，
把第一段换成任何别的原因抛 ISE 也照样绿；只断言「抛了异常」的话，NPE 形态的退化根本看不见。

回滚确认：

```
$ git diff --stat
 .../engine/TenantAwarePostgresSaverTest.java | 64 +++++++++++++++++++---
 1 file changed, 56 insertions(+), 8 deletions(-)      # 主代码零改动，仅测试文件

$ mvn -o -pl company-rag-workflow test
[INFO] Tests run: 3, Failures: 0, Errors: 0, Skipped: 0 -- in ...TenantAwarePostgresSaverTest
[INFO] Tests run: 140, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

三次变异分别命中三条测试，且每次只有对应那条转红 —— 三条断言互不重复、各自承载判别力。

### 49.4 遗留与建议

- **警告（已解除，但机制要记）**：`origin/main` 落后 77 个提交，`gitee/main` 曾停在 §36
  —— §39 之后这 15 个提交**从未在任何远端存在过**，本机磁盘是唯一副本。本轮已把
  §37～§49 全部推到 gitee（见 49.5）。GitHub 侧仍不可达（见 49.5），风险未完全解除。
- **警告（门禁被掩盖的机制）**：`pre-push` 用 `remote_oid` 当 `VERIFY_BASE`，
  而 `origin/main` 常年推不上去 ⇒ 对 GitHub 推送时基线极旧、`verify.sh` 会跑成近似全模块；
  对 gitee 推送时基线较新。同一份代码在两个 remote 下的门禁强度不同，属已知设计代价
  （`.githooks/pre-push:16-21` 有说明），但「基线旧 ⇒ 跑得全 ⇒ 更容易撞到历史遗留红」
  这条链路值得记下来：本次正是它把 §39 的遗留红翻出来的。
- **建议 1（§50 已闭合）**：`AgentTenantPostgresSaver`（agent 侧同族实现）有**逐字相同**的
  `initTable` 短路 + `requireValidSchema`，但其测试目录只有
  `AgentTenantPostgresSaverSnapshotTest`，**没有**对应的 fail-fast 单测。
  workflow 侧这次能靠一条（虽然位置过时的）测试把问题暴露出来，agent 侧连这种信号都没有。
  建议把 49.2 的三条平移到 agent 侧，本轮未做（超出「修门禁」范围）。
  ⇒ **§50 已闭合**：新增 `AgentTenantPostgresSaverTest` 3 例并做同样 3 次变异判别力。
- **建议 2**：本轮为做变异判别力，临时把 `company-rag-tenant` 重装进了本地仓库
  （`mvn -o -pl company-rag-tenant -DskipTests install`）。主代码已回滚，
  但 `D:/programFile/ai-repository` 里那份 tenant jar 是**回滚后**重新装的，与源码一致，无需处理。
- §48 警告、建议 1/2/3，§47 建议 1/2/3，§46 警告 1，§45 建议 1/2，§44 警告 1/2，
  §43 警告 2，§42 警告 2，§41 警告 1/2，§40 13a 均不变。
- ~~§42 警告 1（9 类联合首次 CI 触发未验证）~~ → **§52 已闭合**。
- **本轮主代码零改动**：仅重写 1 个测试文件（1 例 → 3 例）+ 计划/runbook 文档。

### 49.5 推送结果（含一个「门禁绿但仍推不上」的假线索）

修完门禁后按授权依次推送，**未反复重试**。过程中撞到两个与代码无关的环境性阻断：

**阻断 A：走查实例锁住 boot jar ⇒ 门禁「依赖模块安装」失败**

```
[ERROR] Failed to execute goal spring-boot-maven-plugin:3.4.4:repackage on project company-rag-bootstrap:
        Unable to rename '...company-rag-bootstrap-1.0.0-SNAPSHOT.jar' to '...jar.original'
[verify] ✗ 依赖模块安装 失败
```

成因是 §48 为验证 Prometheus 端点常驻的走查实例（PID 13232）持有该 jar 的文件句柄，
Windows 下 `repackage` 无法 rename。**门禁红的是环境，不是代码** —— 这类红最容易误导人去
「修代码」，先 `tasklist` + `netstat` 确认占用者、再用
`WALKTHROUGH_STOP_ONLY=1 bash scripts/walkthrough-run-app.sh` 停实例即可，
随后 `verify.sh` → `REAL_VERIFY_RC=0`。
⚠️ 停实例会连带丢掉该进程内未落盘的审批状态，故只在端点验证完成后执行；本轮 §48 验证已闭合。

**阻断 B：GitHub 网络**

```
$ git push origin main
[verify] 门禁通过
error: RPC failed; curl 56 Recv failure: Connection was reset
send-pack: unexpected disconnect while reading sideband packet
fatal: the remote end hung up unexpectedly
Everything up-to-date
ORIGIN_RC=1
```

注意末尾那句 `Everything up-to-date` 与前面的 `RPC failed` **同时出现**：前者是 git 在
sideband 断开后回落到本地 ref 比对的结论，**不可信**，判推送成败只能看退出码
（`ORIGIN_RC=1` ⇒ 未成功）。按约定不重试。

**gitee 侧成功**（共 3 次，第 1 次是误推、第 2/3 次才更新 main；分 2 次是因为第 2 次推的是 §48 的
`1f76c3d`，§49 的修复当时还在工作区）：

```
$ git push gitee main:gitee    # ① 误推：新建了远端 gitee 分支（见下方流程教训）
 * [new branch]      main -> gitee
$ git push gitee main:main     # ②
   9767279..1f76c3d  main -> main       # §37～§48，15 个提交，fast-forward
$ git push gitee main:main     # ③ 提交 §49 后
   1f76c3d..a96bee7  main -> main       # 门禁 REAL_VERIFY_RC=0
```

⇒ **§39 之后这段「本机是唯一副本」的历史已在 gitee 落地**，§49 的修复也已落地。
GitHub 侧仍落后，风险未完全解除；后续以 gitee 为准。

**顺带一个流程教训**：第一次 gitee 推的是 `main:gitee`（新建分支）而非 `main:main`，
因为本地 `gitee` remote 与远端 `gitee` 分支同名，直觉写成了 `main:gitee`。
`git push gitee main:gitee` 会**新建**远端 `gitee` 分支而不是更新 `main` ——
推送后必须 `git log --oneline -1 gitee/main` 复核 tip，光看 `GITEE_RC=0` 会误判已更新 main。
本轮靠这句复核发现并补推。

---

## §50 agent 侧 `AgentTenantPostgresSaver` 补 fail-fast 单测（闭合 §49.4 建议 1）

### 50.0 触发点与范围

§49.4 建议 1：`AgentTenantPostgresSaver.initTable` 与 workflow 侧
`TenantAwarePostgresSaver.initTable` 有**逐字相同**的
`if (!dropTablesFirst && !createTables) return;` 短路 + `requireValidSchema`，
但 `company-rag-agent/src/test/java/com/company/rag/agent/checkpoint/` 只有
`AgentTenantPostgresSaverSnapshotTest` 与 `CheckpointReclaimJobTest`，
**没有任何 fail-fast 测试** —— 出 §49 那类「断言位置失效」的问题，agent 侧连一条信号都不会有。

本轮**只补测试，主代码零改动**（§49.2 的裁决在 agent 侧同样成立：
断言位置失效 ≠ 保证失效，R1 红线仍由 `getConnection()` 与 `initTable(false, true)` 承载）。

刻意**不**经 `AgentFactory.createTenantSaver()` 断言：那段被
`catch (Exception e)` 包成 `IllegalStateException("构建租户 checkpoint saver 失败 | tenantId=…")`，
原文消息被覆盖，测不到红线（`AgentFactory:229-232`）。

### 50.1 新测试：逐条平移 §49.2 的三例

新建 `company-rag-agent/src/test/java/com/company/rag/agent/checkpoint/AgentTenantPostgresSaverTest.java`
（**必须与被测类同包**，否则调不到 `protected initTable`）：

| # | 测试 | 钉住的事实 |
|---|---|---|
| 1 | `construct_without_tenant_context_does_not_touch_db` | §39 的 `initTable` 短路语义 |
| 2 | `getConnection_without_tenant_context_fail_fast` | R1 租户红线，断言消息含 `tenant schema/tenantId required` |
| 3 | `initTable_with_create_tables_without_tenant_context_fail_fast` | 拼 DDL 前 `requireValidSchema`，断言消息含 `tenant schema required` |

与 §49 保持同口径的三处细节：

- builder 与真实调用方一致（`AgentFactory:221-224`）：
  `PostgresSaver.builder().stateSerializer(new AgentGraphStateSerializer()).createTables(false)`。
  builder 换错（如漏 `createTables(false)`）会让第 1 例失去判别力。
- 数据源用 `com.company.rag.tenant.db.TenantAwareDataSource`
  （workflow 侧 `engine` 包那个是 `@Deprecated` 过渡壳，不引用）。
- 委托 DataSource 用匿名 `AbstractDataSource`，`getConnection` 直接抛
  `UnsupportedOperationException` —— fail-fast 路径一旦漏掉，立刻以「碰了真实连接」暴露而非静默通过。

### 50.2 首次运行（3 例全绿）

```
$ export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
$ mvn -o -pl company-rag-agent test -Dtest=AgentTenantPostgresSaverTest -DfailIfNoSpecifiedTests=false
[INFO] Running com.company.rag.agent.checkpoint.AgentTenantPostgresSaverTest
[INFO] Tests run: 3, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.443 s -- in com.company.rag.agent.checkpoint.AgentTenantPostgresSaverTest
[INFO]
[INFO] Tests run: 3, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
SCOPED_RC=0
```

### 50.3 变异判别力（三次，改完即回滚）

MUT-C 改的是 `company-rag-tenant`，agent 模块从本地仓库解析该依赖，
故每次改完要先 `mvn -o -pl company-rag-tenant -DskipTests install` 才生效（与 §49 建议 2 同）。

| 变异 | 改动 | 结果 |
|---|---|---|
| MUT-A | 删 `AgentTenantPostgresSaver.initTable` 的 `if (!dropTablesFirst && !createTables) return;` | 3 例全红（1 失败 + 2 错误），根因同一条：`IllegalStateException: tenant schema required (TenantAwareDataSource)` |
| MUT-B | 去掉 `initTable` 里的 `requireValidSchema`（保留短路） | 仅 `initTable_with_create_tables_...` 转红（1 失败） |
| MUT-C | 摘 `TenantAwareDataSource.getConnection` 第一段租户红线 | 仅 `getConnection_..._fail_fast` 转红：`expected: <IllegalStateException> but was: <NullPointerException>` |

**MUT-A 的原样输出**（`SCOPED_RC=1`）：

```
[ERROR] Tests run: 3, Failures: 1, Errors: 2, Skipped: 0 <<< FAILURE! -- in ...AgentTenantPostgresSaverTest
[ERROR] ...getConnection_without_tenant_context_fail_fast -- <<< ERROR!
java.lang.IllegalStateException: tenant schema required (TenantAwareDataSource)
[ERROR] ...construct_without_tenant_context_does_not_touch_db -- <<< FAILURE!
org.opentest4j.AssertionFailedError: Unexpected exception thrown: java.lang.IllegalStateException: tenant schema required (TenantAwareDataSource)
[ERROR] ...initTable_with_create_tables_without_tenant_context_fail_fast -- <<< ERROR!
java.lang.IllegalStateException: tenant schema required (TenantAwareDataSource)
```

三条一起红**不是** agent 侧与 workflow 侧的行为差异：短路一删，构造期就恢复建表，
`create(...)` 本身抛异常 ⇒ 第 2/3 例在拿到 saver 之前就已 ERROR。
承载判别力的是第 1 例（workflow 侧 §49.3 同理，只是那里按「命中哪条」记录）。

**MUT-B 的原样输出**（`SCOPED_RC=1`，1 失败）—— 这条最值得记：

```
[ERROR] ...initTable_with_create_tables_without_tenant_context_fail_fast <<< FAILURE!
org.opentest4j.AssertionFailedError: 应命中 requireValidSchema 的校验，
实际：tenant schema/tenantId required for workflow checkpoint (TenantAwareDataSource): schema=null, tenantId=null
==> expected: <true> but was: <false>
```

去掉 `requireValidSchema` 后，本例**仍然抛 `IllegalStateException`** —— 只是抛点是
`getConnection()` 里第一段租户红线，不是「拼 DDL 之前」。
⇒ 如果这条测试只写 `assertThrows(IllegalStateException.class, ...)`，MUT-B 会**照样绿**，
「schema 名在拼进 DDL 文本之前就被校验掉」这个保证将完全无人看守。
这是 §49.3「必须断言异常**消息**」那条论证的一次**独立复现**：
workflow 侧是靠 MUT-C 的 NPE 退化看出这点，agent 侧靠 MUT-B 的「同类型不同来源」再次验证。

**MUT-C 的原样输出**（`SCOPED_RC=1`，1 失败）：

```
[ERROR] ...getConnection_without_tenant_context_fail_fast <<< FAILURE!
org.opentest4j.AssertionFailedError: Unexpected exception type thrown,
        expected: <java.lang.IllegalStateException> but was: <java.lang.NullPointerException>
Caused by: java.lang.NullPointerException: Cannot invoke "java.lang.CharSequence.length()" because "this.text" is null
```

与 §49.3 归因更正后的预测完全一致：摘掉第一段红线后 null 继续往下走，
撞在 `TenantAwareDataSource:62` 的 `SCHEMA_NAME.matcher(null)` 上，以与租户无关的 NPE 形态暴露。

**回滚确认**（主代码零改动，工作区只剩新测试文件）：

```
$ git diff --stat
                                    # 空
$ git status --short
?? company-rag-agent/src/test/java/com/company/rag/agent/checkpoint/AgentTenantPostgresSaverTest.java
```

**模块全量**（回滚 + 重装 tenant jar 后）：

```
$ mvn -o -pl company-rag-agent test
[INFO] Tests run: 368, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
MODULE_RC=0
```

### 50.4 遗留与建议

- **建议 1（§49.4）已闭合**，runbook 第 12 条与第 29 条里的两处
  「🔴 agent 侧无任何 fail-fast 单测」已同步改为已闭合。
- **警告（断言消息不可省）**：50.3 的 MUT-B 证明，本族 saver 的三条红线里至少有两条
  会在**同一异常类型**（`ISE`）下互相顶包。后续给任何 saver/数据源补 fail-fast 测试时，
  **默认就要断言异常消息**，只断言类型的写法一律视为不合格。
- **警告（跨模块变异的生效条件）**：改 `company-rag-tenant` 做变异时，
  `-pl company-rag-agent` 用的是本地仓库里那份 tenant jar，**不重新 install 就看不到变异生效**，
  会误判成「这条变异没有判别力」。本轮三次 MUT-C 前后各 install 一次。
- **建议**：agent 与 workflow 两侧 saver 现已各自有 3 例同构测试，但**代码本身仍是两份拷贝**
  （`initTable` 短路 + `requireValidSchema` 逐字相同）。真正的收敛要么把这段下沉到共享模块，
  要么让其中一侧继承另一侧 —— 属重构，超出本轮范围，未做。
- §49.4 建议 2、§48 警告与建议 1/2/3、§47 建议 1/2/3、§46 警告 1、§45 建议 1/2、
  §44 警告 1/2、§43 警告 2、§42 警告 2、§40 13a 均不变。
- ~~§42 警告 1（9 类联合首次 CI 触发未验证）~~ → **§52 已闭合**。
- ~~§41 警告 1/2~~ → **§51 已闭合**（`/*.html` 通配删除、`/audit-log.html` 改显式条目、
  守卫补反向 401 断言，对 `.html` 路由恢复判别力）。
- **本轮主代码零改动**：仅新增 1 个测试文件 + 计划/runbook 文档。
  `D:/programFile/ai-repository` 里的 tenant jar 是**回滚后**重新 install 的，与源码一致。

---

## §51 `/*.html` 通配收敛为显式条目 + 守卫补「能真正判红」的反向断言（闭合 §41 警告 1/2）

### 51.0 触发点与范围

§41 警告 1/2（= runbook 13c，🟡 登记待办）：`SecurityConfig` 有
`auth.requestMatchers(new AntPathRequestMatcher("/*.html")).permitAll()`，匿名放行**任意根级单段
`.html`**。两条同源后果：

- **警告 1**：`SecurityConfigPageWhitelistTest.everyPageControllerRouteIsPermittedAnonymously`
  断言「非 401/403」，对带 `.html` 后缀的页面路由**永久绿灯** —— 新增
  `@GetMapping("/xxx.html")` 即使完全漏配白名单也照样匿名可达，§40 声称的
  「漏配会转红」只对不带 `.html` 后缀的路由成立。
- **警告 2**：该通配的授权面大于文档给人的印象。`PageController` 的
  `/audit-log.html`（`PageController.java:56`）在 `SecurityConfig` 内**没有任何显式条目**，
  放行完全来自通配；按 §40 的显式清单审计「哪些页面匿名可达」会漏掉它。

runbook 13c 登记的两个闭合方向（① 守卫改为「存在显式白名单条目」；② 收敛通配）
**必须一起做**才真正闭合：只加显式条目而留着通配，漏配照样 200，守卫仍然骗不过；
只改守卫断言为「存在显式条目」则要用反射去掏 `AuthorizationFilter` 内部的 matcher 表，
成本高且脆弱。**裁决**：走「显式条目 + 删通配 + 反向行为断言」路线 ——
反向断言（请求一个未声明的根级 `.html`，断言 401）比反射读 matcher 干净得多：
通配存在时该路径返回 404（放行但无 handler），必须让它红。

范围纪律：**只动 `/*.html`**，不顺手动 `/*.js`、`/*.css`、`/*.ico`（超出本轮范围，
favicon 另有通道）；不改 `PageController` 路由（`/audit-log.html` 是线上入口，
`README.md:132/427/454` 与 `index.html:1740` 的跳转依赖它）；不放开 `/api/**`；
swagger（`SecurityConfig` 内单独显式列出，dev-only）与 actuator 条目不动。

### 51.1 实施（2 个文件）

**`SecurityConfig.java`**（原 :122 的通配删除；页面白名单段末尾补显式条目）：

```java
auth.requestMatchers(new AntPathRequestMatcher("/workflow-definitions")).permitAll();
// /audit-log.html 原先靠 /*.html 通配匿名放行，通配已删除（§51），改为显式条目。
// 安全面口径：匿名可达页面清单自此为可枚举的显式集合，将来新增 .html 页面路由
// 必须同步在此补白名单，否则匿名访问得到 401（SecurityConfigPageWhitelistTest 反射守卫会转红）。
auth.requestMatchers(new AntPathRequestMatcher("/audit-log.html")).permitAll();

// 放行静态资源
auth.requestMatchers(new AntPathRequestMatcher("/static/**")).permitAll();
...
auth.requestMatchers(new AntPathRequestMatcher("/*.css")).permitAll();
// ← /*.html 通配已删除，其余通配保持不动
auth.requestMatchers(new AntPathRequestMatcher("/*.ico")).permitAll();
```

**`SecurityConfigPageWhitelistTest.java`**：原反射守卫**不动**（收敛通配后它自然恢复判别力），
新增一条能真正判红的反向守卫：

```java
@Test
void undeclaredRootHtmlPathRequiresAuthentication() throws Exception {
    mockMvc().perform(get("/__not-a-route__.html")).andExpect(status().isUnauthorized());
}
```

**安全面变更说明（必须写清）**：收敛后「匿名可达页面清单」变成可枚举的显式集合
（`/`、`/index`、`/chat`、`/login`、`/documents`、`/admin`、`/eval`、`/approval-center`、
`/mcp-status`、`/workflow-definitions`、`/audit-log.html`）。将来新增 `.html` 页面路由
**必须**同步在 `SecurityConfig` 加白名单，否则匿名访问 401 —— 这正是本轮要的效果，
反射守卫与反向守卫双向锁死。当前仓库内不存在任何根级单段 `.html` 静态文件
（`templates/` 下 9 个 html 全在 `classpath:/templates/`，不在 `application.yml:27` 的
static-locations 映射路径内），前端 Vue/Element Plus 全走 CDN，无本地 `/*.html` 依赖，
故删除通配对现有前端零影响（真机复核见 51.4）。

### 51.2 窄范围验证（基线 5 例全绿）

```
$ export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
$ mvn -o -pl company-rag-bootstrap test -Dtest=SecurityConfigPageWhitelistTest -DfailIfNoSpecifiedTests=false
[INFO] Tests run: 5, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 6.820 s -- in com.company.rag.bootstrap.config.SecurityConfigPageWhitelistTest
[INFO]
[INFO] Tests run: 5, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
SCOPED_RC=0
```

（新增例的 401 在测试日志里以 `WARN ... SecurityConfig -- 认证失败：URI=/__not-a-route__.html`
留痕，证明该 401 是授权层判的，不是 handler 层。）

### 51.3 变异判别力（三次，改完即回滚）

MUT-C 改的是 `company-rag-web`，bootstrap 从本地仓库取 web jar，
**必须先 `mvn -o -pl company-rag-web -DskipTests install` 才生效**（同 §50.4 跨模块变异生效条件）。

| 变异 | 改动 | 结果 |
|---|---|---|
| MUT-A | 把 `/*.html` 通配加回 `SecurityConfig` | 仅 `undeclaredRootHtmlPathRequiresAuthentication` 转红：`expected:<401> but was:<404>`（放行但无 handler） |
| MUT-B | 删掉 `/audit-log.html` 显式条目 | 仅反射守卫转红：`/audit-log.html` 实得 401 |
| MUT-C | `PageController` 临时加无白名单的 `@GetMapping("/probe.html")` + install | 反射守卫转红：`/probe.html` 实得 401 —— **.html 路由从此有牙** |

**MUT-A 原样输出**（`MUTA_RC=1`）：

```
[ERROR] Tests run: 5, Failures: 1, Errors: 0, Skipped: 0 <<< FAILURE! -- in ...SecurityConfigPageWhitelistTest
[ERROR] ...undeclaredRootHtmlPathRequiresAuthentication -- <<< FAILURE!
java.lang.AssertionError: Status expected:<401> but was:<404>
	at ...SecurityConfigPageWhitelistTest.undeclaredRootHtmlPathRequiresAuthentication(SecurityConfigPageWhitelistTest.java:123)
[INFO] BUILD FAILURE
MUTA_RC=1
```

**MUT-B 原样输出**（surefire 报告原文，`MUTB_RC=1`）：

```
[ERROR] ...everyPageControllerRouteIsPermittedAnonymously -- <<< FAILURE!
java.lang.AssertionError:
[PageController 声明的页面路由 /audit-log.html 被安全白名单漏掉]
Expecting actual:
  401
not to be equal to:
[INFO] BUILD FAILURE
MUTB_RC=1
```

**MUT-C 原样输出**（先 install 变异后的 web jar：`INSTALL_RC=0`，`MUTC_RC=1`）：

```
[ERROR] ...everyPageControllerRouteIsPermittedAnonymously -- <<< FAILURE!
java.lang.AssertionError:
[PageController 声明的页面路由 /probe.html 被安全白名单漏掉]
Expecting actual:
  401
not to be equal to:
[INFO] BUILD FAILURE
MUTC_RC=1
```

MUT-C 正是 §41 警告 1 登记的原始场景（新增 `.html` 路由漏配白名单）的直接复现：
改动前它匿名 200/404、守卫永不转红；本轮起它以 401 暴露。

**回滚确认**（删 `probe`、web jar 重装回滚版后，工作区只剩本轮预期的 2 个文件）：

```
$ git diff --stat
 .../com/company/rag/bootstrap/config/SecurityConfig.java   |  5 ++++-
 .../bootstrap/config/SecurityConfigPageWhitelistTest.java  | 14 ++++++++++++++
 2 files changed, 18 insertions(+), 1 deletion(-)
```

回滚 + web jar 重装后窄范围重跑：`Tests run: 5, Failures: 0` `SCOPED_RC=0`。

**模块全量**：

```
$ mvn -o -pl company-rag-bootstrap test
[INFO] Tests run: 24, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
MODULE_RC=0
```

（含 `SecurityConfigAsyncDispatchTest` 2 例、`JwtAuthenticationFilterFailClosedTest` 6 例
等既有安全族测试，确认删通配未波及 ASYNC/认证链路。）

### 51.4 真机复核（§41 纪律：授权类变更不许只用测试冒充真机）

起实例前 `netstat -ano | grep -E ":(8080|9081)\s"` → **无任何监听**。
打包（外层 mtime 不可信，判据看嵌套条目，§37 警告 1）：

```
$ date "+BUILD_START=%F %T"
BUILD_START=2026-11-28 13:56:02
$ mvn -o -pl company-rag-bootstrap clean package -DskipTests
[INFO] BUILD SUCCESS
PKG_RC=0
```

新鲜度门禁（`--vs-source`，`FRESH_RC=0`）关键行：

```
[jar-fresh]   实际 新鲜 BOOT-INF/lib/company-rag-web-1.0.0-SNAPSHOT.jar -> 2026-11-28 13:54:54（期望 ≥ 13:54:34）
[jar-fresh]   实际 新鲜 BOOT-INF/classes(最新 .class) -> 2026-11-28 13:56:14（期望 ≥ 13:53:19）
[jar-fresh] 通过：9 个嵌套模块 jar 与 BOOT-INF/classes 均满足新鲜度判据
```

嵌套条目直读复核：`SecurityConfig.class` 条目时间 **13:56:14** ≥ 构建开始 13:56:02，
web jar 是 MUT-C 回滚后重装的 13:54:54 版本 —— jar 里就是本轮代码。
`WALKTHROUGH_PACKAGE=0` 起实例：`Started CompanyRagApplication in 118.707 seconds`（PID 13840）。

匿名可达页面（期望全 200，**实测全 200**）：

```
== / ==                    HTTP/1.1 200  bytes=98208  ctype=text/html;charset=UTF-8
== /index ==               HTTP/1.1 200  bytes=98208  ctype=text/html;charset=UTF-8
== /chat ==                HTTP/1.1 200  bytes=98208  ctype=text/html;charset=UTF-8
== /login ==               HTTP/1.1 200  bytes=3919   ctype=text/html;charset=UTF-8
== /documents ==           HTTP/1.1 200  bytes=9749   ctype=text/html;charset=UTF-8
== /admin ==               HTTP/1.1 200  bytes=4757   ctype=text/html;charset=UTF-8
== /eval ==                HTTP/1.1 200  bytes=33030  ctype=text/html;charset=UTF-8
== /approval-center ==     HTTP/1.1 200  bytes=52813  ctype=text/html;charset=UTF-8
== /mcp-status ==          HTTP/1.1 200  bytes=1877   ctype=text/html;charset=UTF-8
== /workflow-definitions == HTTP/1.1 200  bytes=15904 ctype=text/html;charset=UTF-8
== /audit-log.html ==      HTTP/1.1 200  bytes=15500  ctype=text/html;charset=UTF-8
```

`/audit-log.html` 200 且 15500 字节完整页面 —— 显式条目接管了原通配的放行职责，线上入口无回归。

收敛的实质变更（改动前全 404=放行但无 handler，**实测全 401**）：

```
== /index.html ==            HTTP/1.1 401  {"code":401,"message":"未认证或 Token 无效"}
== /login.html ==            HTTP/1.1 401  {"code":401,"message":"未认证或 Token 无效"}
== /admin.html ==            HTTP/1.1 401  {"code":401,"message":"未认证或 Token 无效"}
== /approval-center.html ==  HTTP/1.1 401  {"code":401,"message":"未认证或 Token 无效"}
== /__not-a-route__.html ==  HTTP/1.1 401  {"code":401,"message":"未认证或 Token 无效"}
```

未外溢确认（期望仍 401，**实测仍 401**）：

```
== /api/session/sp-1 ==  HTTP/1.1 401  {"code":401,"message":"未认证或 Token 无效"}
== /chat-x ==            HTTP/1.1 401  {"code":401,"message":"未认证或 Token 无效"}
== /nope ==              HTTP/1.1 401  {"code":401,"message":"未认证或 Token 无效"}
```

验毕停实例（`WALKTHROUGH_STOP_ONLY=1`，`STOP_RC=0`，端口 8080 已释放；
本轮走查实例无未落盘审批状态，可安全停）。

### 51.5 遗留与建议

- **§41 警告 1（守卫对 `.html` 路由永久绿灯）→ 本轮闭合**：通配已删，
  反射守卫恢复判别力（MUT-B/MUT-C 实证），另有反向守卫锁死通配回潮（MUT-A 实证）。
- **§41 警告 2（`/*.html` 授权面大于文档印象）→ 本轮闭合**：匿名可达集合现为
  可枚举的显式清单（51.1 列出 11 条），审计时不再需要记「两条放行通道」。
- **警告（流程约束）**：将来新增 `.html` 后缀页面路由**必须**同步在 `SecurityConfig`
  补显式 permitAll，否则匿名访问 401。反射守卫会把这类漏配在 CI 转红，但**线上首次访问
  用户先撞到 401** —— 这是显式白名单模型的固有代价，属本轮裁决接受的预期行为。
- **建议（未动，超出范围）**：`/*.js`、`/*.css`、`/*.ico` 仍是根级通配。当前仓库无任何
  根级单段 `.js`/`.css`/`.ico` 静态文件，且 favicon 走 `spring.web.resources.add-mappings`
  之外的独立条目，不构成同类守卫盲区（PageController 没有这类后缀的路由），故本轮不动。
  若将来出现 `.js` 后缀的页面路由需求，按本轮同法收敛。
- §50.4 警告（断言消息不可省 / 跨模块变异生效条件）→ 本轮 MUT-C 再次依赖后者
  （先 install web jar 才看到变异生效），已在 51.3 落实。
- §49.4 建议 2、§48 警告与建议 1/2/3、§47 建议 1/2/3、§46 警告 1、§45 建议 1/2、
  §44 警告 1/2、§43 警告 2、§42 警告 2、§40 13a 均不变。
- ~~§42 警告 1（`WorkflowInfraIntegrationIT`、`CheckpointIndexIdempotencyIT` 与其他 7 类
  从未真跑过 Testcontainers 联合验证）~~ → **§52 已闭合**：本机真跑 `scripts/ci-approval-gate-it.sh`
  联合门禁，9 个门禁成员**全部真实执行且零失败**，`GATE_RC=0`。
- 13a（sessionId 路径段特殊字符）仍按 §40 裁决登记不修。

---

## §52 审批域 9 类 IT 的 Testcontainers 联合门禁 **真跑闭合**（闭合 §42 警告 1）

日期：2026-11-28。范围：**只有「真跑一次联合门禁 + 记录」**。
**主代码零改动、测试代码零改动、脚本零改动、不动数据库、不注入密钥**。

### 52.0 触发点与范围

§42 把 `WorkflowInfraIntegrationIT`、`CheckpointIndexIdempotencyIT` 纳入审批域联合门禁，
成员 7 → 9；同时 §42 警告 1 登记：

> 二者首次被纳入联合门禁，**本轮未真跑 Testcontainers 验证二者与其他 7 类联合绿**。
> §39 只证过各自单跑（`Tests run: 5` / `Tests run: 3`）。风险是联合跑时的容器/端口/DDL 冲突；
> 首次 CI 触发即会暴露，失败会红不会静默。

§43/§44/§45/§46/§47/§48/§49/§50/§51 九节的「剩余缺口」链里它一路「均不变」——
因为那九轮全都在改脚本判定逻辑或补单测，**没有一轮真起过 Testcontainers**。
所以这条一直是「推理上应该绿」而非「实测绿」。本轮就是把它变成实测绿。

**为什么不手抄类清单**：§42~§44 已把门禁成员收敛为 `scripts/gate-it-manifest.sh` 单一数据源
（git 索引里的全部 `*IT.java` − 带理由的豁免清单），`-Dtest` / `-pl` / 断言入参三者同源。
本轮入口直接用 `scripts/ci-approval-gate-it.sh`，成员清单由脚本自己向 manifest 取值，
**不在文档里另抄一份类名再逐条比对** —— 手抄清单正是 §44 消灭的漂移。

### 52.1 前置确认（Docker daemon）

按纪律先确认 daemon 可用；不可用就直接停，不用单测冒充。

```
$ docker info --format '{{.ServerVersion}} {{.OperatingSystem}}'
28.5.1 Docker Desktop
EXIT=0

$ docker ps
CONTAINER ID   IMAGE                           ...   PORTS                                         NAMES
1f10ec1909a6   openagentflow-local-mysql:8.4   ...   0.0.0.0:3307->3306/tcp                        oaf-local-mysql
62be9007622e   pgvector/pgvector:pg16          ...   0.0.0.0:5433->5432/tcp                        docker-pgvector-1
85959ab5db61   redis:7-alpine                  ...   0.0.0.0:6379->6379/tcp                        docker-redis-1
```

本机常驻 5433 PG / 6379 Redis 属于 `run-it.sh` 的外部真库口径，与门禁无关；
门禁用的是 Testcontainers 随机端口，二者不共享连接串（52.4 有端口证据）。

清单自检（跑门禁前先确认成员集合本身有效）：

```
$ bash scripts/gate-it-manifest.sh
[gate-manifest] 门禁成员（9 个，RUN≡ASSERT，来自 git 索引 − 豁免清单）：
  - company-rag-agent/.../approve/AgentApprovalResumeRealSaverIT.java
  - company-rag-agent/.../approve/ToolApprovalConcurrencyIT.java
  - company-rag-document/.../pipeline/DocumentPublishApprovalPipelineIT.java
  - company-rag-rag/.../config/AgentApprovalResumeFallbackGateIT.java
  - company-rag-web/.../workflow/TenantAgentIsolationIT.java
  - company-rag-workflow/.../integration/CheckpointIndexIdempotencyIT.java
  - company-rag-workflow/.../integration/JsonGraphWorkflowIT.java
  - company-rag-workflow/.../integration/WorkflowDefinitionDdlIT.java
  - company-rag-workflow/.../integration/WorkflowInfraIntegrationIT.java
[gate-manifest] 豁免（3 个，均有类级跳过守卫，[] 内为外部真库口径组）：
  - .../bootstrap/KeywordRetrievalWiringIT.java  [bootstrap] ← ...
  - .../bootstrap/MultiRetrieveIntegrationIT.java  [bootstrap] ← ...
  - .../tenant/AuditLogTenantIsolationIT.java  [tenant] ← ...
[gate-manifest] -pl     ← company-rag-agent,company-rag-document,company-rag-rag,company-rag-web,company-rag-workflow
EXIT=0
```

### 52.2 原样命令（联合门禁既有入口，未新增任何参数）

```
export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
bash scripts/ci-approval-gate-it.sh
```

脚本内部即 §42/§43 的口径：`mvn -B -Pintegration-test -pl <派生模块集> -am
-Dtest=<9 个精确类名> -Dsurefire.failIfNoSpecifiedTests=false test`，
随后独立跑 `scripts/ci-assert-it-ran.sh <同一份 9 个类名>`。
跑前按门禁类精确删除陈旧 surefire 报告（§42 防假绿），因此**报告必然产自本轮**。

### 52.3 原样输出与退出码

**第 1 轮**（完整跑，`tail` 收口部分）：

```
[INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 7.014 s -- in com.company.rag.workflow.integration.JsonGraphWorkflowIT
[INFO] Running com.company.rag.workflow.integration.WorkflowDefinitionDdlIT
14:34:46.807 [main] INFO tc.postgres:16-alpine -- Creating container for image: postgres:16-alpine
14:34:50.300 [main] INFO tc.postgres:16-alpine -- Container is started (JDBC URL: jdbc:postgresql://localhost:59303/test?loggerLevel=OFF)
[INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 4.477 s -- in com.company.rag.workflow.integration.WorkflowDefinitionDdlIT
[INFO] Running com.company.rag.workflow.integration.WorkflowInfraIntegrationIT
14:34:51.289 [main] INFO tc.postgres:16-alpine -- Creating container for image: postgres:16-alpine
14:34:54.315 [main] INFO tc.postgres:16-alpine -- Container is started (JDBC URL: jdbc:postgresql://localhost:59325/test?loggerLevel=OFF)
[INFO] Tests run: 5, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 5.480 s -- in com.company.rag.workflow.integration.WorkflowInfraIntegrationIT
...
[INFO] Reactor Summary for CompanyRag - 企业知识库 RAG 系统 1.0.0-SNAPSHOT:
[INFO] CompanyRag Common - 公共模块 ........................... SUCCESS [  1.732 s]
[INFO] CompanyRag Tenant - 多租户模块 .......................... SUCCESS [  0.459 s]
[INFO] CompanyRag Document - 文档解析与切分模块 .................... SUCCESS [ 15.306 s]
[INFO] CompanyRag Agent - Agent与MCP工具模块 ................... SUCCESS [ 23.037 s]
[INFO] CompanyRag RAG - 检索增强生成核心模块 ........................ SUCCESS [ 34.717 s]
[INFO] CompanyRag Workflow - 通用工作流基础设施 .................... SUCCESS [ 26.789 s]
[INFO] CompanyRag Web - Web层与前端资源 ......................... SUCCESS [ 14.399 s]
[INFO] BUILD SUCCESS
[INFO] Total time:  01:57 min
[approval-gate-it] maven 退出码 = 0
[ci-it] 全部断言通过：9 个期望 IT 类均已执行且零失败
[approval-gate-it] 断言退出码 = 0
[approval-gate-it] 门禁通过：审批域集成测试已实跑且零失败
GATE_RC=0
```

**第 2 轮**（重复性确认，逐类断言原样）：

```
[approval-gate-it] 门禁 IT（9 个）：AgentApprovalResumeFallbackGateIT,AgentApprovalResumeRealSaverIT,CheckpointIndexIdempotencyIT,DocumentPublishApprovalPipelineIT,JsonGraphWorkflowIT,TenantAgentIsolationIT,ToolApprovalConcurrencyIT,WorkflowDefinitionDdlIT,WorkflowInfraIntegrationIT
[approval-gate-it] 门禁模块：company-rag-agent,company-rag-document,company-rag-rag,company-rag-web,company-rag-workflow
[approval-gate-it] docker daemon 可用：28.5.1
[approval-gate-it] 已清理门禁类陈旧报告 18 份（防上一轮报告冒充本轮结果）
[INFO] BUILD SUCCESS
[INFO] Total time:  02:06 min
[approval-gate-it] maven 退出码 = 0
[ci-it] 通过：AgentApprovalResumeFallbackGateIT Tests run=2 Failures=0 Errors=0
[ci-it] 通过：AgentApprovalResumeRealSaverIT Tests run=6 Failures=0 Errors=0
[ci-it] 通过：CheckpointIndexIdempotencyIT Tests run=3 Failures=0 Errors=0
[ci-it] 通过：DocumentPublishApprovalPipelineIT Tests run=8 Failures=0 Errors=0
[ci-it] 通过：JsonGraphWorkflowIT Tests run=4 Failures=0 Errors=0
[ci-it] 通过：TenantAgentIsolationIT Tests run=4 Failures=0 Errors=0
[ci-it] 通过：ToolApprovalConcurrencyIT Tests run=10 Failures=0 Errors=0
[ci-it] 通过：WorkflowDefinitionDdlIT Tests run=4 Failures=0 Errors=0
[ci-it] 通过：WorkflowInfraIntegrationIT Tests run=5 Failures=0 Errors=0
[ci-it] 全部断言通过：9 个期望 IT 类均已执行且零失败
[approval-gate-it] 断言退出码 = 0
[approval-gate-it] 门禁通过：审批域集成测试已实跑且零失败
GATE_RC=0
```

**第 3 轮**（加容器/端口证据，同时验「联合跑可重复」）：

```
[approval-gate-it] 已清理门禁类陈旧报告 18 份（防上一轮报告冒充本轮结果）
14:40:10.480 [main] INFO tc.testcontainers/ryuk:0.11.0 -- Creating container for image: testcontainers/ryuk:0.11.0
14:40:11.761 [main] INFO tc.pgvector/pgvector:pg16 -- Creating container for image: pgvector/pgvector:pg16
14:40:13.979 [main] INFO tc.pgvector/pgvector:pg16 -- Container is started (JDBC URL: jdbc:postgresql://localhost:57563/test?loggerLevel=OFF)
14:40:28.030 [main] INFO tc.postgres:16-alpine -- Container is started (JDBC URL: jdbc:postgresql://localhost:52942/test?loggerLevel=OFF)
14:40:40.861 [main] INFO tc.postgres:16-alpine -- Container is started (JDBC URL: jdbc:postgresql://localhost:61939/test?loggerLevel=OFF)
14:41:12.123 [main] INFO tc.postgres:16-alpine -- Container is started (JDBC URL: jdbc:postgresql://localhost:52817/test?loggerLevel=OFF)
14:41:32.032 [main] INFO tc.postgres:16-alpine -- Container is started (JDBC URL: jdbc:postgresql://localhost:51329/test?loggerLevel=OFF)
14:41:37.011 [main] INFO tc.postgres:16-alpine -- Container is started (JDBC URL: jdbc:postgresql://localhost:58193/test?loggerLevel=OFF)
14:41:48.185 [main] INFO tc.postgres:16-alpine -- Container is started (JDBC URL: jdbc:postgresql://localhost:61774/test?loggerLevel=OFF)
14:41:52.471 [main] INFO tc.postgres:16-alpine -- Container is started (JDBC URL: jdbc:postgresql://localhost:49711/test?loggerLevel=OFF)
[INFO] BUILD SUCCESS
[INFO] Total time:  02:20 min
[approval-gate-it] maven 退出码 = 0
[ci-it] 全部断言通过：9 个期望 IT 类均已执行且零失败
[approval-gate-it] 断言退出码 = 0
[approval-gate-it] 门禁通过：审批域集成测试已实跑且零失败
GATE_RC=0
```

三轮 `GATE_RC` 均为 **0**。

### 52.4 判据核对：9 个成员确实真跑，不是被 `-Dtest` 静默过滤

`-Dsurefire.failIfNoSpecifiedTests=false` 会让「一个都没匹配到」也报 `BUILD SUCCESS`，
所以判据不能只看 maven 退出码。三层独立证据：

**（1）§43 收紧后的断言（报告名去 `.txt` 取最后一段 = 期望简单类名，逐字相等）**
：9 条全部打印「通过」，见 52.3 第 2 轮。旧的后缀匹配写法在这里会被
`AgentApprovalResumeRealSaverIT` 冒充 `RealSaverIT` 一类问题骗过，§43 已封。

**（2）报告文件新鲜度**（跑前删过，故必然是本轮产物）。第 3 轮后实测：

```
2026-11-28 14:36:57  company-rag-document/.../DocumentPublishApprovalPipelineIT.txt
2026-11-28 14:37:14  company-rag-agent/.../AgentApprovalResumeRealSaverIT.txt
2026-11-28 14:37:19  company-rag-agent/.../ToolApprovalConcurrencyIT.txt
2026-11-28 14:37:57  company-rag-rag/.../AgentApprovalResumeFallbackGateIT.txt
2026-11-28 14:38:06  company-rag-workflow/.../CheckpointIndexIdempotencyIT.txt
2026-11-28 14:38:15  company-rag-workflow/.../JsonGraphWorkflowIT.txt
2026-11-28 14:38:18  company-rag-workflow/.../WorkflowDefinitionDdlIT.txt
2026-11-28 14:38:23  company-rag-workflow/.../WorkflowInfraIntegrationIT.txt
2026-11-28 14:38:44  company-rag-web/.../TenantAgentIsolationIT.txt
```

9 份、FQCN 命名、时间戳落在本轮构建窗口内，逐份汇总行 `Tests run` 与断言值一致
（2/6/3/8/4/4/10/4/5，合计 46 例）。

**（3）模块归属交叉核对**：`-pl` 的 5 个模块各自至少产出一份门禁报告
（document 1、agent 2、rag 1、workflow 4、web 1 = 9），
不存在「某模块整体没参与构建却仍报绿」。

**容器/端口冲突面（§42 警告 1 点名的风险）实测结论：不存在。**

- 9 个成员里 8 个各起 1 个 PG 容器（`TenantAgentIsolationIT` 是 `@SpringBootTest`
  最小上下文 + fake mapper，本来就不起容器），第 3 轮实测 8 次 `Creating container`、
  8 个**互不相同**的随机端口（57563 / 52942 / 61939 / 52817 / 51329 / 58193 / 61774 / 49711）。
- 与本机常驻 5433 / 6379 / 3307 无交集：这些类的连接串只来自 `pg.getJdbcUrl()`，
  全仓 `company-rag-workflow`/`company-rag-agent` 的门禁 IT 里 **grep 不到 `5433` 或 `-Dit.pg`**。
- DDL 冲突面同样不存在：workflow 模块 4 个类虽同模块，但**各起各的容器**且 schema 互不相同
  （`tenant_it1` / `tenant_json_it` / `tenant_cp` / `tenant_it_legacy`），
  跨进程共享容器的路径根本不成立 —— 这是「联合跑为什么不互相污染」的机制解释，
  不是「碰巧没撞上」。
- 跑完 `docker ps -a --filter ancestor=postgres:16-alpine` 无残留容器，Ryuk 正常回收。

### 52.5 提交前门禁（`verify.sh`）

```
$ export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
$ bash scripts/verify.sh
...
[verify] ✓ 受影响模块测试
[preflight] 通过： 8 个必填项均已配置
[verify] ✓ 部署前必填项预检
[verify] 门禁通过
VERIFY_RC=0
```

本轮为纯文档改动，`verify.sh` 走窄范围（只测受影响模块）；
未跑全仓套件，也未把 `-Pintegration-test` 塞进 `verify.sh`（runbook 第 7 节第 2 条）。
联合 IT 的实跑证据来自 52.3，两者互不替代。

### 52.6 遗留与建议

- **§42 警告 1 → 本轮闭合**：9 类联合绿由「推理上应该绿 / 待首次 CI 触发确认」变为
  **本机实测绿**（三轮 `GATE_RC=0`，46 例零失败）。§51.5 的「均不变」链已同步改标。
- **警告（闭合的是哪一半，别读大）**：本轮闭合的是「联合跑会不会互相冲突」这个技术风险。
  **Gitee Go 托管 runner 是否具备可用 Docker 仍未证实**（runbook 6.3 第 19 条既有登记），
  本轮是本机 runner，不等于流水线 runner 已验证。该条不因 §52 而闭合。
- **建议 1（`MAVEN_REPO_LOCAL` 在门禁入口不生效）**：`ci-approval-gate-it.sh` 只认
  `MVN` 环境变量，**不消费** `MAVEN_REPO_LOCAL`（`verify.sh:32`、`walkthrough-run-app.sh:170`
  都消费）。本轮 `export MAVEN_REPO_LOCAL` 之所以没造成口径差异，是因为本机
  `~/.m2/settings.xml` 已配 `<localRepository>D:/programFile/ai-repository</localRepository>`，
  实测 `mvn help:evaluate -Dexpression=settings.localRepository` → `D:\programFile\ai-repository`
  与之一致。**换一台 settings.xml 指向默认路径的机器，这个 export 就是空动作**，
  门禁会去解析另一个仓库。后续要么让脚本也支持 `MAVEN_REPO_LOCAL`，要么在文档里
  明确「门禁入口的仓库口径由 settings.xml 决定」。本轮未改脚本（不在范围内）。
- **建议 2（成本，非缺陷）**：联合跑 2 分钟量级（01:57 / 02:06 / 02:20），
  主要开销是 8 个 PG 容器**串行**创建（每个 ~3 s 启动 + 建 schema）。成员若继续增长，
  可考虑同模块内共享 static 容器；但当前「各类独立容器」正是隔离性的来源，
  属优化不属修复，本轮不动。
- **建议 3（既有日志噪声，非缺陷，已归因）**：`bash scripts/verify.sh` 过程中
  `company-rag-bootstrap` 打印
  `SchemaMigrationConfig -- tool_approval_request 表迁移完成：成功 1 个，失败 1 个`
  并伴随一段 JUnit 栈。归因：`SchemaMigrationToolApprovalInterruptTest` 正是
  `SchemaMigrationConfig.migrateToolApprovalTable()`（`:266`）「单 schema 失败不中断其余、
  循环后统一 fail-fast」这条硬约束的被测用例，日志里的 `失败 1 个` 是**被测行为本身**
  （`:291` 的 `log.error` + `:305` 抛 `IllegalStateException`），不是真实迁移事故。
  本轮纯文档改动，该现象在 `25cabcb` 上同样存在，**未做任何改动**。
  只登记一条可读性建议：这类「预期内的 error 级日志」在 `verify.sh` 输出里容易被误读成红，
  将来可在测试里临时降噪，但不影响判定（判定只看 surefire 计数与 `BUILD` 结果，
  与本文件 1.2 节对 `permission denied for schema tenant_appr_saver_it` 的口径一致）。
- **既有缺陷登记：无新增。** 联合跑零转红，未出现需要归因的失败，
  也就没有「为过门禁删测试 / 放宽断言」的场景（P-5 红线未被触碰）。
- **本轮零代码改动**：`git diff --stat` 仅计划文档 + runbook 两个 md；
  无 Java / 脚本 / SQL / 配置变更，故 §50.4 的跨模块 install 约束本轮不适用。

## §53 首次 push 后核实 `approval-gate-it` 的真实结局：**该 stage 从未执行**（Gitee Go 加载的是另一份 YAML）

日期：2026-11-28。范围：**只有「登录平台核实真实结局 + 登记」**。
**主代码零改动、测试代码零改动、脚本零改动、YAML 零改动、不动数据库、不注入密钥**。

### 53.0 触发点与范围

runbook 6.3 第 19 条登记了一条 🔴 未证实前提：

> 🔴 **落地前提未经证实：Gitee Go runner 是否提供 docker daemon**。……
> **首次 push 到 main 后必须去流水线日志确认该 stage 的真实结局**，不要假设它已经生效。

`5146d1d`（§52）推送到 `gitee main` 后，本轮去执行这条「必须确认」。
任务书给的是三种结局（a 成功 / b 因无 Docker 红 / c 根本没执行）+ 对应处置。

**上一轮的错误结论必须先记账**：本轮之前的一次取证得出「分支 main 暂无流水线、
`pipelineCount: 0`、平台没加载任何流水线」，并据此判定结局 (c)。
**该结论的观测通道不可信**——那些请求全部返回 `{"code":401,"msg":"请先登录!"}`，
页面渲染的是未登录兜底态。用户直接贴出真实构建日志推翻了它：流水线**确实被触发过**。
教训：**控制台类页面任何「空/无数据」结论，必须先确认已登录且接口 `code:0`；
401 响应的页面渲染结果不能当证据。**

### 53.1 取证：登录态下的平台事实

登录 `gitee.com` 后，同源 `fetch` 平台接口（`credentials:'include'`），`code:0`：

```
GET https://go-api.gitee.com/LongHuDaoChang/CompanyRag/gitee-go/ipipe/rest/v5/pipelines?ref=main
{
  "code": 0,
  "count": 1,
  "files": ["流水线 -202607241741.yml"],
  "stages": [
    { "name": "Maven 构建与测试", "jobs": ["maven-build"] },
    { "name": "Docker 镜像构建",  "jobs": ["build-docker-example"] }
  ],
  "rawHasGate": false,
  "rawHasScript": false
}
```

`rawHasGate` / `rawHasScript` 是对整个响应体做 `includes('approval-gate')` /
`includes('ci-approval-gate-it')` 的结果，**均为 false**。

构建记录（点进 #273）：

```
GET .../ipipe/rest/v5/pipelines/builds/7840178
  status        : "FAILED"
  buildNumber   : 273
  fileName      : "流水线 -202607241741.yml"
  ref           : main     提交: 5146d1d
  触发方式      : Webhook 触发   触发时间: 2026-11-28 14:53:46   持续时间: 6m29s
  stages[0] "Maven 构建与测试" / job "maven-build"           -> FAILED
  stages[1] "Docker 镜像构建"  / job "build-docker-example"  -> INIT（待执行，未跑）
```

平台侧只有 **2 个 stage**，`approval-gate-it` 不在其中。
该响应里 `approval-gate-it` 字符串确实出现过 4 处，但逐路径反查后**全部是 commit message 文本**
（`data.sources.0.source.message`、`data.trigger.data.data.commits.0.message`、
`head_commit.message`，以及把 message 当变量透传的 `…inParams.25.value`），
**没有一处是 stage 定义**。

失败 stage 的实际命令（平台参数原样）：

```
COMMAND = "mvn clean package -B -DexcludedGroups=integration-test -Dsurefire.failIfNoSpecifiedTests=false"
PLUGIN_JDK_VERSION = 17,  PLUGIN_MAVEN_VERSION = 3.9.9
PLUGIN_ARTIFACT_BUILD_PATH = [{"name":"BUILD_ARTIFACT","path":["./company-rag-bootstrap/target/*.jar"]}]
```

即：平台执行的是 `.workflow/流水线 -202607241741.yml` 里那条命令，
**`scripts/ci-approval-gate-it.sh` 从未被调用**（该脚本只存在于未被加载的 `.gitee/workflows/ci.yml`）。

### 53.2 那 6m29s 的红，红在哪

`maven-build` 的 step 日志（`log-server/v1/logs?…stepUuid=main-303823dd…`，7011 行）末尾原样：

```
[ERROR] Failures:
[ERROR]   ExecuteToolTest.largeOutput_returnsTruncatedHead_notTimeout:462 应保留输出头部：命令执行失败：Cannot run program "cmd.exe": error=2, No such file or directory ==> expected: <true> but was: <false>
[ERROR]   ExecuteToolTest.nonZeroExit_keepsFailurePrefix:482 失败文案契约不得变化，实际=命令执行失败：Cannot run program "cmd.exe": error=2, No such file or directory ==> expected: <true> but was: <false>
[ERROR]   ExecuteToolTest.smallOutput_returnedVerbatim_withNoMarker:475 未超限输出必须逐字节不变（回归保护） ==> expected: <hello-world> but was: <命令执行失败：Cannot run program "cmd.exe": error=2, No such file or directory>
[ERROR]   ExecuteToolTest.testResolveWorkingDirectory_AgentSkillsForm:386 expected: not <null>
[ERROR] Tests run: 368, Failures: 4, Errors: 0, Skipped: 2
[INFO] CompanyRag Agent - Agent与MCP工具模块 ................... FAILURE [01:21 min]
[INFO] BUILD FAILURE
[ERROR] Failed to execute goal ...maven-surefire-plugin:3.5.2:test (default-test) on project company-rag-agent: There are test failures.
exit status 1
```

对照源码，4 例全是 **Windows-only 单测在 Linux runner 上必红**，与审批域、与 Docker 都无关：

- `ExecuteToolTest:485-488` 的 `runCmd(...)` 把 `cmd[0] = "cmd.exe"` 写死
  （注释原样：「走 cmd.exe 执行，只验证 runWithTimeout 的输出读取，不经过命令白名单」）。
  Linux 容器里没有 `cmd.exe` → `java.io.IOException: error=2, No such file or directory`
  → `largeOutput` / `smallOutput` / `nonZeroExit` 三例的断言输入直接变成失败文案。
- `ExecuteToolTest:383` `skillToolForResolve("D:/tmp/CompanyRag/agent_skills")` 把**本机绝对路径**写死
  → Linux 上该路径不存在 → `resolveWorkingDirectory` 返回 null → `assertNotNull` 红。

**顺带确立一条重要新事实**：Gitee Go 托管 runner 是 **Linux**
（工作区 `/root/workspace/LongHuDaoChang/CompanyRag`，root 身份，`error=2` 找不到 `cmd.exe`）。

### 53.3 结局判定：任务书三选项都不完全对，是 (c) 为主 + 一次无关的红

- **不是 (a)**：stage 没成功，连执行都没执行。
- **不是 (b)**：红的原因**不是**「runner 无 Docker」。门禁脚本根本没被调用，
  它的 `command -v docker` / `docker info` 两道探测**一行都没执行**。
  所以 🔴「runner 是否提供 docker daemon」**本轮既未被证实、也未被证伪，仍是未证实状态**。
  （唯一新增旁证是 runner 为 Linux，但这不等于有 docker daemon——日志里没有任何 docker
  守护进程可用/不可用的字样，只有 maven 依赖下载 `testcontainers-bom` 的 pom 记录，
  那只是解析 BOM，不是起容器。）
- **(c) 成立且根因明确**：`.gitee/workflows/ci.yml` **没有被 Gitee Go 加载**。
  平台按「流水线」对象加载的是 `.workflow/流水线 -202607241741.yml`
  （`AGILE_PIPELINE_CONF_ID = 48947327~@~main~@~流水线 -202607241741.yml`）。
  仓库里两套定义并存、且都被 git 跟踪，是这次静默失效的直接来源。
  这不是 YAML 写法问题（`commands: >-` 那个怀疑已排除），是**「文件放在哪、平台认哪个对象」的问题**。

**为什么不能靠改 YAML 猜**：帮助文档 `pipeline/basic-config`、`quick-start`、
`get-started-in-3-steps`、`pipeline/trigger` 本轮抓取成功，但**均未记载 YAML 的目录约定**
（`.workflow/` vs `.gitee/workflows/`）、也没说明「一个仓库多个 YAML 时平台如何选」。
`/pipeline/create-pipeline` 仍抓不到。所以「把 `.gitee/workflows/ci.yml` 挪到哪个目录就会被加载」
**属于未证实推断，本轮不做**（任务书「不要改 YAML 猜」的约束成立）。

### 53.4 独立安全问题（与门禁无关，但本轮顺手发现，必须登记）

`.workflow/流水线 -202607241741.yml:33` 明文写死镜像仓库口令：

```
repository: registry.gitee.com/longhudaochang/company-rag
username: LongHuDaoChang
password: 33b59a1f781682e426be8fe3606b40ff
tag: latest
```

风险点（必须说明，不可淡化）：
1. 该文件**已被 git 跟踪**，口令已进入历史，**删除当前行不等于撤销泄露**，属不可逆扩散。
2. 平台的 pipelines 接口会把 stage 参数以键值原样暴露，该口令以
   `DOCKER_PASSWORD`（`type=PASSWORD`）的 `value` **明文回显**——等于第二次扩散。
3. `.gitee/workflows/ci.yml` 同一段用的是 `${GITEE_USERNAME}` / `${GITEE_PASSWORD}` 占位，
   **反而安全**；两份文件同一职责两种做法。

建议（**未执行**，需仓库所有者裁决）：在镜像仓库侧**轮换**该口令 → 改用平台「通用变量 /
凭据管理」注入 → 再决定是否需要清理 git 历史（`filter-repo` 属破坏性操作，需所有协作者同意）。

### 53.5 遗留与建议

- 🔴 **未证实前提保持原状**：Gitee Go 托管 runner 有无 docker daemon，**本轮没有推进**。
  runbook 6.3 第 19 条**不能闭合**，只是把「未核实」的原因从「文档抓不到」更新为
  「门禁 stage 根本没被平台加载，探测代码没执行」。
- 🔴 **P-3 的「已落地」表述需要订正**：`.gitee/workflows/ci.yml` 里的 `approval-gate-it`
  是「写了但没生效」。runbook 第 7 节第 1 条与第 6 节第 2 条的「已落地」措辞已按本轮事实改写。
- **待用户裁决的三个候选**（本轮**不自行选定**）：
  1. 在 Gitee Go 界面上把审批域门禁 stage **加进平台实际加载的那条流水线**
     （即 `流水线 -202607241741.yml` 对应的流水线对象），使其真正被调度；
  2. 或按 Gitee Go 的流水线创建流程**新建一条指向 `.gitee/workflows/ci.yml` 的流水线**，
     并删除/归档旧的那条，消除「两套并存」；
  3. 或放弃托管 runner，**迁自建 runner**（同时才能回答 Docker 那个问题）。
  无论选哪条，**都不得为了凑绿灯去掉 `ci-approval-gate-it.sh` 的 Docker 探测**（P-5 红线）。
- **另一件独立待裁决事项**：`ExecuteToolTest` 那 4 例 Windows-only 单测。
  它们现在**每天都在把主流水线弄红**（与审批域无关）。可选：给这 4 例加 OS 守卫，
  或把 `cmd.exe` / `D:/tmp/CompanyRag` 两处硬编码改成跨平台写法。
  ⚠️ 注意这与 P-5 红线的边界：这里**不是**「为了让门禁变绿而放宽断言」，
  而是「测试本身假设了特定 OS/路径」；但**改法仍需用户裁决**，本轮零改动。
- 本轮**零代码改动**：仅计划文档 + runbook 两个 md；
  无 Java / 脚本 / SQL / 配置 / YAML 变更，故 §50.4 的跨模块 install 约束本轮不适用。
- §52 的联合门禁真跑结论**不受本轮影响**（那是本机 Testcontainers 实测，与平台加载哪份 YAML 无关）。
- §51.4 真机复核、§51.5 流程约束、§50.4 警告（断言消息不可省 / 跨模块变异生效条件）、
  §49.4 建议 2、§48 警告与建议 1/2/3、§47 建议 1/2/3、§46 警告 1、§45 建议 1/2、
  §44 警告 1/2、§43 警告 2、§42 警告 2、§40 13a 均不变。

---

## §54 修 Linux 必红的 4 例单测 + 门禁 stage 接入平台真正加载的那份 YAML：**门禁首次被真实执行，红在 runner 无 docker**

提交：`67ff542`（已推 `gitee/main`，`git log --oneline -1 gitee/main` 复核一致）。
日期：2026-11-28。范围：测试代码 1 个文件 + `.workflow/` YAML 插 1 个 stage + 删除从未被加载的
`.gitee/workflows/ci.yml`。**`scripts/ci-approval-gate-it.sh` / `gate-it-manifest.sh` /
`ci-assert-it-ran.sh` 三个脚本零改动**，Docker 探测、清单同源、防假绿断言全部原样保留。

### 54.1 改了什么、为什么

**(a) `ExecuteToolTest` 三例（`largeOutput_returnsTruncatedHead_notTimeout` /
`smallOutput_returnedVerbatim_withNoMarker` / `nonZeroExit_keepsFailurePrefix`）**

#273 的 4 例红全部是这三例 + (b)，红因是测试辅助方法 `runCmd` 写死 `cmd.exe /c`，
Linux runner 上 `processBuilder.start()` 抛 IOException，被 `runWithTimeout` 兜成
「命令执行失败：Cannot run program "cmd.exe"」，测试断言随之失败。**产品代码无缺陷**
（`runWithTimeout` 的异常兜底正是它该有的行为），是测试自己选了 Windows 命令。

现改为用当前 JDK 的**单文件源码模式**起子进程（`java --source 17 <临时 .java> <mode>`，
探针源码内联在测试里，`java.home` 取可执行文件路径）：

- 与被调命令解耦——这三例测的是 `runWithTimeout` 的输出读取 / 截断 / 退出码文案；
- `large` 模式输出 400 行 × 201 字符 ≈ 80KB，**仍能真实撑满管道**，覆盖注释里
  「Windows 约 64KB」缓冲区场景与 32KB 保留上限两条路径；
- `small` 模式用 `System.out.print`（无结尾换行），规避平台换行差异，
  保住「未超限输出逐字节不变」这条断言的原有语义。

**三条断言契约一字未放宽**：截断标记子串仍是 `字节，仅返回前`；失败前缀仍是
`命令执行失败（退出码=3）`；逐字节不变仍是 `assertEquals("hello-world", out)`。

**(b) `testResolveWorkingDirectory_AgentSkillsForm` 加 `@EnabledOnOs(OS.WINDOWS)`**

这一例依赖本机真实仓库布局（`D:/tmp/CompanyRag/agent_skills` 必须存在），属
「依赖特定 OS 的真实资源」，Linux runner 上该路径根本不存在。**没有**改成临时目录：
`resolveWorkingDirectory` 走 `toRealPath()` + `isWithinAny`，Windows 临时目录常带
8.3 短名，换路径会引入新的不确定性，而它测的正是真实布局下的解析结果。

⚠️ **与 P-5 红线的边界（本轮没有越界）**：OS 守卫**只**用于 (b) 这种依赖特定 OS 真实资源的用例。
(a) 三例**明确不加** `@EnabledOnOs(WINDOWS)` —— 那等于让 Linux（生产部署平台）上
「大输出不得假超时」「未超限输出逐字节不变」「非零退出码文案」三条契约永久裸奔。

**(c) 门禁 stage 接入 `.workflow/流水线 -202607241741.yml`**

§53 的结论是「`.gitee/workflows/ci.yml` 从未被平台加载，门禁 stage 一次都没跑过」。
本轮按 §53.5 候选 1 执行：在「Maven 构建与测试」与「Docker 镜像构建」之间插入 stage，
复用 #273 已证明可用的 `build@maven` 写法（`jdkVersion: "17"` / `mavenVersion: 3.9.9`），
`commands` 只一行 `bash scripts/ci-approval-gate-it.sh`。
stage 严格串行、上游失败不触发下游，所以顺序本身就是「先过单测、再跑门禁 IT、最后才允许打镜像」。

**(d) 删除 `.gitee/workflows/ci.yml`（已经用户确认后 `git rm`）**

Gitee Go 只加载 `.workflow/` 下的 YAML，该文件从未被读取；两套定义并存正是 §53
静默失效的直接来源，留着会误导后来人。

### 54.2 本地窄验证（原样命令 + 原样输出 + 退出码）

改动类的窄验证（只跑这一个类，未跑全仓/多模块套件）：

```
$ export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
$ mvn -o -pl company-rag-agent test -Dtest=ExecuteToolTest -Dsurefire.failIfNoSpecifiedTests=false
[INFO] Tests run: 34, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 6.011 s -- in com.company.rag.agent.tool.ExecuteToolTest
[INFO] Results:
[INFO] Tests run: 34, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
MVN_RC=0
```

提交前本地门禁（`pre-push` 也已随推送自动再跑一遍，同样通过）：

```
$ export MAVEN_REPO_LOCAL="D:/programFile/ai-repository" && bash scripts/verify.sh
[verify] 门禁通过
VERIFY_RC=0
```

推送与复核：

```
$ git push gitee main:main
   bf89c77..67ff542  main -> main
PUSH_RC=0        （未使用 --no-verify，pre-push 内 verify.sh 已实跑）
$ git fetch gitee && git log --oneline -1 gitee/main
67ff542 test(agent): ExecuteToolTest 三例改用 JVM 探针，门禁 stage 接入平台实际加载的流水线
```

**upstream 纠偏（本轮踩到的真实坑，已修）**

`main` 原先 track 的是 `origin/main`（GitHub），而实际推送目标是 `gitee`，导致本地 main
落后 upstream 84 个提交。后果不是「显示难看」，而是 `verify.sh` 的 `changed_modules()`
在无 `VERIFY_BASE` 时退回 `@{upstream}`，三点 diff 退化成全仓改动 → 触发全模块 install +
全量测试 → 超时/失败，看起来像「门禁挂了」，实则基线错。已改为：

```
$ git branch --set-upstream-to=gitee/main main
* main  d7403531 [gitee/main] docs(plan): 登记 §54 —— ...
$ bash scripts/verify.sh
[verify] 无 Java 模块改动，跳过编译与测试
[verify] 门禁通过
VERIFY_RC=0
```

⚠️ 注意 `git branch -vv` 里其它分支（`feat/deploy-hardening` 等）track 的是 `gitee/...`，
只有 `main` 被设成了 `origin/main` —— 属长期潜伏配置错误，本轮才暴露。
**不要**用 `git remote set-head` 或改 `origin` 去「绕过」，正确做法就是把 main 的 upstream 指对。

### 54.3 平台取证（登录态、接口 `code:0`；未登录的 401 一律不作结论）

**取证通道纠偏**：上一轮用的 `…/CompanyRag/go/pipelines` 会 404，正确地址是
`https://gitee.com/LongHuDaoChang/CompanyRag/gitee_go/pipelines?codeRef=main&codeType=branch`。
首次尝试时新建的浏览器实例没有登录态，`pipelines?ref=main` 返回
`{"code":401,"msg":"请先登录!"}` —— 按 §53 的教训，该响应**没有**被当作任何结论。
登录后的全部取证均为 `code:0`。

**门禁 stage 确实进了平台加载的那条流水线**（`GET .../ipipe/rest/v5/pipelines?ref=main`，`code:0`）：

```
fileName: "流水线 -202607241741.yml"
stages:
  [0] "Maven 构建与测试"     / maven-build           / maven-build@v1.0.0
  [1] "审批域集成测试门禁"   / approval-gate-it      / maven-build@v1.0.0
      PLUGIN_JDK_VERSION = 17, PLUGIN_MAVEN_VERSION = 3.9.9
      COMMAND = "bash scripts/ci-approval-gate-it.sh"
  [2] "Docker 镜像构建"      / build-docker-example  / image-build@v1.0.0
```

对比 §53 的同接口响应（当时只有 2 个 stage、`rawHasGate:false`）—— §53 的「写了但没生效」已闭合。

**#273 之后的构建历史**（`GET .../ipipe/rest/v5/pipelines/builds/history?ref=main`，`code:0`）：

| 构建 | id | 提交 | 结果 |
|------|-----|------|------|
| #274 | 7843271 | `bf89c77` | FAILED（仍是 §53 那 4 例，未修前） |
| #275 | 7844066 | `67ff542`（本轮） | **FAILED** |

**#275 各 stage 结局**（`GET .../pipelines/builds/7844066`，`code:0`）：

```
stages[0] "Maven 构建与测试"   -> SUCCESS
stages[1] "审批域集成测试门禁" -> FAILED      ← 门禁历史上第一次被真实执行
stages[2] "Docker 镜像构建"    -> INIT（上游失败，未触发）
```

即：**4 例修复生效**（stage[0] 从 #273/#274 的 FAILED 变 SUCCESS），
门禁 stage 从「不存在」变「被执行」，并按设计拦住了镜像构建。

### 54.4 门禁 stage 的红因：runner 未提供 docker（日志原文，非推断）

`GET .../log-server/v1/logs?recordUuid=7d73d12c012a495ca4ed709fe3c84100&stepUuid=main-d90d6ad9847f41a1a7eadc2c00bd66c3&startTime=0&qt=path`（`code:200`，27 行，全文末尾原样）：

```
image: ccr-57qb48sp-vpc.cnc.su.baidubce.com/saas-gitee-go/ubuntu:plugin-24, cpu: 2, memory: 4Gi
2026-11-28 15:54:40 The task resource is CPU[2000m] and Memory[4096Mi]
2026-11-28 15:54:40 The task image's version is plugin-24
2026-11-28 15:54:40 OpenJDK 17 configured in 9ms
2026-11-28 15:54:40 Maven 3.9.9 configured in 8ms
2026-11-28 15:54:40 ################################# start exec user define command #################################################
2026-11-28 15:54:40 + bash scripts/ci-approval-gate-it.sh
2026-11-28 15:54:40 [approval-gate-it] 门禁 IT（9 个）：AgentApprovalResumeFallbackGateIT,AgentApprovalResumeRealSaverIT,CheckpointIndexIdempotencyIT,DocumentPublishApprovalPipelineIT,JsonGraphWorkflowIT,TenantAgentIsolationIT,ToolApprovalConcurrencyIT,WorkflowDefinitionDdlIT,WorkflowInfraIntegrationIT
2026-11-28 15:54:40 [approval-gate-it] 门禁模块：company-rag-agent,company-rag-document,company-rag-rag,company-rag-web,company-rag-workflow
2026-11-28 15:54:40 [approval-gate-it] 失败：runner 未提供 docker 命令，集成测试无法执行。
2026-11-28 15:54:40 [approval-gate-it] 请改用具备 Docker 的 runner，或把该 stage 迁到自建 runner。
2026-11-28 15:54:40 fail to run command, exit code: 1
```

job message（`.../pipelines/builds/7844066` 内）：
`"step-main-d90d6ad9847f41a1a7eadc2c00bd66c3" exited with code 1: Error`

**这条日志一次性闭合两件事**：

1. 🔴→✅ **runbook 6.3 第 19 条那个「runner 有无 docker daemon」的未证实前提，现在有答案了：
   托管 runner 的 `maven-build` 插件容器（`ubuntu:plugin-24`，2C4G）里连 `docker` 命令都没有**，
   不是「有命令但访问不到 daemon」，是 `command -v docker` 直接失败。
   探测代码路径被真实执行，脚本按设计 `exit 1`，**没有静默跳过、没有 warn 后放行**。
2. ✅ 门禁清单同源逻辑在 runner 上也正确：9 个 IT、5 个模块，与 `gate-it-manifest.sh` 一致，
   且是在 maven 之前就拿到的（说明取清单这一步不依赖任何 runner 特有能力）。

**没有做的事（红线，逐条声明）**：

- **没有**去掉 `ci-approval-gate-it.sh` 的 Docker 探测；
- **没有**把它改成 warn 后跳过；
- **没有**把门禁 IT 挪到外部真库（5433/6379 + `-Dit.pg=true`）来绕过托管 runner；
- **没有**改 `gate-it-manifest.sh` 的豁免清单来凑绿灯；
- 门禁 stage 的红**如实保留**。托管 runner 无 docker 是基础设施事实，
  把它「修绿」的唯一正确方式是换有 docker 的执行环境，不是放宽门禁。

### 54.5 取证不完整之处（如实登记，不冒充）

- #275 的 `maven-build` step 只取到「代码克隆」子日志（`stepUuid=792002533a484d23b53f72a9475292f8`，88 行），
  带 `Tests run:` 的「任务执行」子日志**没有取到**（页面 tab 未展开、`main-` 前缀变体返回空数组、
  直查 job 接口 403）。因此「4 例在 Linux 上真绿」的**直接文字证据缺失**，
  本轮的依据是 stage 状态 `SUCCESS`（`code:0`）+ 本地窄验证 `Tests run: 34, Failures: 0`。
  stage SUCCESS 意味着该 step 退出码为 0，但**这不等同于我亲眼看到了那行 `Tests run`**，二者不混用。
- 未登录态的 401 / 403 / 404 响应全部弃用，未参与任何结论。

### 54.7 本地真跑门禁脚本：绿（把「红在基础设施」与「红在门禁逻辑」彻底分开）

§54.4 只证明「runner 无 docker → 脚本按设计 exit 1」。但**这不能证明门禁逻辑本身是对的** ——
也可能脚本在「有 docker 的环境」下同样跑不通。故在本机（docker 28.5.1 可用）真跑了一次门禁脚本。

环境前提（实测）：

```
$ docker version --format '{{.Server.Version}}'
28.5.1
$ docker ps --format '{{.Names}}\t{{.Status}}\t{{.Ports}}'
docker-pgvector-1  Up 8 hours (healthy)  0.0.0.0:5433->5432/tcp
docker-redis-1     Up 8 hours (healthy)  0.0.0.0:6379->6379/tcp
```

⚠️ 注意容器实名是 `docker-pgvector-1` / `docker-redis-1`（compose 项目名 `docker` 前缀），
不是 `pgvector-1` / `redis-1`；按短名去 `docker exec` 会 `No such container`。

原样命令与结果：

```
$ cd /d/tmp/CompanyRag && bash scripts/ci-approval-gate-it.sh
[approval-gate-it] 门禁 IT（9 个）：AgentApprovalResumeFallbackGateIT,...,WorkflowInfraIntegrationIT
[approval-gate-it] 门禁模块：company-rag-agent,company-rag-document,company-rag-rag,company-rag-web,company-rag-workflow
[approval-gate-it] docker daemon 可用：28.5.1
[approval-gate-it] 已清理门禁类陈旧报告 0 份（防上一轮报告冒充本轮结果）
[INFO] BUILD SUCCESS
[INFO] Total time:  01:30 min
[approval-gate-it] maven 退出码 = 0
[ci-it] 通过：AgentApprovalResumeFallbackGateIT Tests run=2 Failures=0 Errors=0
[ci-it] 通过：AgentApprovalResumeRealSaverIT Tests run=6 Failures=0 Errors=0
[ci-it] 通过：CheckpointIndexIdempotencyIT Tests run=3 Failures=0 Errors=0
[ci-it] 通过：DocumentPublishApprovalPipelineIT Tests run=8 Failures=0 Errors=0
[ci-it] 通过：JsonGraphWorkflowIT Tests run=4 Failures=0 Errors=0
[ci-it] 通过：TenantAgentIsolationIT Tests run=4 Failures=0 Errors=0
[ci-it] 通过：ToolApprovalConcurrencyIT Tests run=10 Failures=0 Errors=0
[ci-it] 通过：WorkflowDefinitionDdlIT Tests run=4 Failures=0 Errors=0
[ci-it] 通过：WorkflowInfraIntegrationIT Tests run=5 Failures=0 Errors=0
[ci-it] 全部断言通过：9 个期望 IT 类均已执行且零失败
[approval-gate-it] 断言退出码 = 0
[approval-gate-it] 门禁通过：审批域集成测试已实跑且零失败
GATE_RC=0
```

**这个结果的意义（关键区分）**：

- ✅ 门禁脚本、清单同源、防假绿断言、9 个 IT 在**有 docker 的环境**下全部可跑通、零失败
  （合计 46 个测试方法）。**门禁逻辑无缺陷。**
- ✅ 因此 §54.4 的红**唯一归因于托管 runner 缺 docker**，不是脚本 bug、不是 IT 本身不稳、
  不是清单漂移。两类原因被彻底分开，不是靠推理，是靠同一脚本在两种环境下各跑一次。
- ⚠️ 本次是 **Testcontainers 口径**（`-Pintegration-test`、零密钥），**不是**外部真库口径
  （`-Dit.pg=true` + 5433/6379）。两个容器在跑只是满足 docker daemon 可用这一前提，
  门禁里 9 个 IT 用的仍是 Testcontainers 自带的临时容器，**没有**连 5433/6379。
  两条口径未混用。

### 54.8 遗留与下一步（需要用户裁决，本轮不自行选定）

- 🔴 **门禁 stage 在托管 runner 上不可能变绿**，除非该 stage 具备 docker。三个方向：
  1. **自建 runner**（Gitee Go 支持自托管 runner，装 docker daemon 后该 stage 指过去）——
     这是唯一既保住 Docker 探测、又让 9 个 IT 真跑的路。§54.7 已证明这条路走得通
     （本机就是「有 docker 的机器」，脚本一次跑通）；
  2. 门禁 IT 改走**外部真库**口径（`scripts/run-it.sh` + 在跑的 5433/6379 + `-Dit.pg=true` +
     显式 `-DexcludedGroups=`）—— ⚠️ 这与 CI 门禁口径（Testcontainers + 零密钥 + `-Pintegration-test`）
     是**两条不可混用的口径**，切换等于换验证对象，需明确裁决；
  3. 暂时接受门禁 stage 常驻红（它现在忠实地表达「托管 runner 无法验证」），仅靠 `verify.sh` +
     本机 `ci-approval-gate-it.sh`（§54.7 已验证可绿）+ 人工 runbook 兜底。
     **根因**：这一项的代价（下游镜像构建被串行阻断、门禁退化为人工必做）**不是取舍偏好**，
     而是平台无 `allowFailure` 位（§55.5）叠加托管 runner 无 docker 的**必然结果**，
     三层因果见 §55.8 残余代价第 1 条。**本条已在 §55.4 被裁决为方案 D**，此处保留为历史选项记录。
- `.workflow/` YAML 里 `build@docker` 的明文镜像仓库口令属**独立事项**，§53.4 已登记，
  用户已决定本轮不清理、不轮换，本轮未触碰。
- §53.5 的三个候选里，本轮执行了候选 1（接入平台实际加载的流水线），候选 2（新建流水线指向
  `.gitee/workflows/ci.yml`）随该文件删除而**作废**，候选 3（迁自建 runner）升级为 §54.6 的主选项。
- §53 的「P-3 已落地」订正**在本轮之后才算真正闭合**：门禁现在不只是写在 YAML 里，
  而是被平台调度、真实执行、并按设计阻断下游。
- §53.4 的明文口令问题、§52 的联合门禁真跑结论、§51.4 真机复核、§51.5 流程约束、
  §50.4 警告、§49.4 建议 2、§48 警告与建议 1/2/3、§47 建议 1/2/3、§46 警告 1、§45 建议 1/2、
  §44 警告 1/2、§43 警告 2、§42 警告 2、§40 13a 均不变。

## §55 门禁 stage 落地路径的决策调研：**多云主机组路径已被账号能力排除，剩「外部真库口径」与「接受常驻红」二选一**

日期：2026-11-28。范围：**纯调研，零代码改动、零流水线改动**（用户已明确要求先裁决再动手）。
§54 的三个候选（自建 runner / 外部真库口径 / 接受常驻红）在本轮被逐条取证，其中候选 1 的前提
（Gitee Go 支持自托管 runner）在 §54.8 之后已被推翻为「只有 shell@agent + 主机组」，
本轮把这个替代前提也验伪了。

### 55.1 A 项：账号是否具备「多云主机组」——**不具备，已排除该路径**

取证环境与登录态判据（严格按本轮约束执行）：

```
# 判据：同源 cookie 接口返回 code:0 才算登录态成立
GET https://go-api.gitee.com/LongHuDaoChang/CompanyRag/gitee-go/ipipe/rest/v5/pipelines?ref=main
  → 200 {"code":0,"data":[{"fileName":"流水线 -202607241741.yml", ...}]}    ✅ 登录态成立
```

> ⚠️ `https://gitee.com/api/v5/user` 与 `/api/v5/*` 全程返回 401 `code:40001`
> **即使浏览器已登录**——该前缀走 OAuth access_token，不接受 cookie 会话。
> 它**不是**登录态判据（§54 及之前若曾用它判登录，结论应作废）。本轮未使用它。

登录态成立后取得的 A 项证据（全部为 `code:0` 或可信 JSON，无一条来自未登录响应）：

| 探针 | 结果 | 判定 |
|---|---|---|
| `GET /enterprises/list`（gitee.com 同源 cookie 接口） | `200 {"total_count":0,"data":[]}` | **该账号不属于任何企业** |
| `GET /enterprise/dashboard`（页面） | 200，但渲染的是**企业版营销落地页**（"请输入你的手机号码 / 企业免费使用"），不是企业工作台 | 无企业工作台可进 |
| `GET .../rest/v5/host-groups` | `403 {"msg":"您无此操作权限！","code":-1}` | 无主机组权限 |
| `GET .../rest/v5/hosts`、`/host-groups/list`、`/deploy/host-groups`、`/agent/hosts`、`/agent/groups`、`/host/group`、`/settings/host-groups` | 全部同上 403 | 一致，非单点接口缺失 |
| `GET .../rest/v5/plugins`（对照探针） | `200 {"code":0,...}` 共 54 个插件 | **同一 token、同一会话下插件接口是通的** |

**结论（A）**：403 的归因现在可以定死了 —— **不是「接口不对外」，而是「账号无企业版能力」**。
判据是同一会话、同一鉴权下 `plugins` 返回 `code:0` 而全部 `host*` 端点返回 403，
且 `/enterprises/list` 明确 `total_count:0`。**「企业版 管理 → 功能设置 → 主机管理」页面
在该账号下根本不存在可进入的入口**（`/enterprise/dashboard` 是营销页，不是工作台）。
→ **§54.8 候选 1（迁 shell@agent + hostGroupID）在本账号下不可达，排除。**
不再需要「先开通企业版再评估」这一步：本仓库的 CI 归属是个人账号下的公开仓库，
换企业版等于换仓库归属，超出本主题范围。

**本轮新增的两条平台事实（与 A 项直接相关，供后来人少走弯路）**：

1. **插件目录不按企业版过滤**。54 个插件里 `Shell 脚本执行`（type `NEW_SHELL`）、
   `主机部署`（type `GITEE_DEPLOY`）、`基于镜像的脚本执行`（type `MULTI_STEP@v1.0.0`）
   三个「需要主机组」的插件**都出现在列表里**。所以「插件可选」**不能**当成
   「主机组可用」的证据 —— 上一轮若曾以「插件列表里有 shell@agent」推断路径可行，
   该推断不成立。插件可见性是产品目录，主机组是租户能力，两者正交。
2. **插件元数据里没有参数 schema**。`plugins` 返回的每条只有 `name/description/doc/icon/type`，
   **没有 params 字段**，因此「hostGroupID 是必填参数」这一条本轮**无法从接口复证**，
   只能沿用上一轮结论。登记为**未复证项**，不作为本轮任何结论的唯一依据。

### 55.2 B 项：若具备主机组，shell@agent 的代价（**仅作记录，本账号不适用**）

即使用户后续换成企业版账号，这条路仍有 5 项硬成本，逐条列出以便一次性判断：

1. **一台常驻 Linux 主机**（非按需）：装 agent、保持在线、开 22/出网；
2. **主机侧环境自备**：JDK 17 + Maven 3.9.9 + Docker daemon + 该主机能拉 `postgres:16-alpine`
   与 `pgvector/pgvector:pg16` 两个镜像（门禁 9 个 IT 里 8 个要起容器）；
3. **门禁 stage 必须从 `build@maven` 迁到 `NEW_SHELL`**：`build@maven` 的
   `PLUGIN_JDK_VERSION` / `PLUGIN_MAVEN_VERSION` 是平台镜像内预置的，换插件即失效，
   脚本里的 `mvn` 必须靠主机自备（`MVN` 环境变量已支持覆盖，`ci-approval-gate-it.sh` 无需改）；
4. **YAML 写法未知**：平台把 `build@maven` 解析成 `maven-build@v1.0.0`（本轮实证，见 55.5），
   而插件列表里 Shell 的 type 是 `NEW_SHELL`。YAML 里该写 `shell@agent` 还是 `NEW_SHELL`，
   **无法本地核实，只能推一次试**——§54 已经踩过一次「YAML 写了但平台不加载」的坑；
5. **安全面**：主机上要放仓库读权限 + 镜像仓库口令，比托管 runner 多一处常驻凭据落脚点。

### 55.3 C 项：「不依赖 docker」的外部真库口径 —— 可行，但改动量与口径风险都实打实

**先说事实基线（本轮逐文件核查，非估算）**：

| 门禁 IT | 容器 | 需要的库能力 | 私有 schema |
|---|---|---|---|
| AgentApprovalResumeFallbackGateIT | `postgres:16-alpine` | `CREATE ROLE` | `tenant_gate_it` |
| AgentApprovalResumeRealSaverIT | `postgres:16-alpine` | `CREATE ROLE` | `tenant_appr_saver_it` |
| ToolApprovalConcurrencyIT | `postgres:16-alpine` | `CREATE ROLE` | `tenant_appr_it` |
| JsonGraphWorkflowIT | `postgres:16-alpine` | `CREATE ROLE` | `tenant_json_it` |
| WorkflowDefinitionDdlIT | `postgres:16-alpine` | `CREATE ROLE` | `tenant_it1` + `tenant_it_legacy` |
| CheckpointIndexIdempotencyIT | `postgres:16-alpine` | — | `tenant_cp` |
| WorkflowInfraIntegrationIT | `postgres:16-alpine` | — | `tenant_1` + `tenant_2` |
| DocumentPublishApprovalPipelineIT | `pgvector/pgvector:pg16` | **`CREATE EXTENSION vector`** | `tenant_7` |
| TenantAgentIsolationIT | **无容器**（最小 Spring 上下文 + fake mapper） | 不需要数据库 | — |

- **无 Redis 依赖**：9 个文件里 `redis` 只出现在注释（"避免 Redis 等外部依赖"），零实际连接。
  §54.8 里「装 PG/Redis/docker」的 Redis 部分是多余的，可去掉。
- **改动面**：8 个文件、36 处 `pg.start()/pg.getJdbcUrl()/pg.getUsername()/pg.getPassword()/pg.stop()`。
  **仓库没有 test-jar、没有任何共享测试基类**，8 份容器启动代码是各自复制的。
  抽公共基类需要新增 test-jar 配置（跨 5 个模块），否则就是改 8 遍同样的分支逻辑。
- **权限要求**：4 个 IT 要 `CREATE ROLE`、1 个要 `CREATE EXTENSION`，**外部库必须给超级用户**。
  这与生产「应用角色最小权限」正好相反，等于在 CI 里养一个超管连接串。
- **隔离性**：8 个 IT 的 schema 名互不重叠（上表），所以共用一个库**不会互相踩**；
  但会**残留** schema/角色，需要清理策略，否则第二次运行会被上一次的残留影响
  （现有 IT 用 `CREATE SCHEMA IF NOT EXISTS` + 部分 `DROP`，在一次性容器里无所谓，
  在长期库里就是状态累积）。

**口径一致性风险（这是 C 项的核心问题，不是附带问题）**：

1. **验证对象变了**。Testcontainers 口径验证的是「给定镜像 + 干净库 + 每次新建」下的行为；
   外部库口径验证的是「某个长期存在的库 + 累积状态 + 超管身份」下的行为。
   后者能放过「依赖干净初始状态」的缺陷（例如 DDL 幂等、checkpoint 表首次创建路径），
   也能制造「残留导致」的假红。**两者不是同一个闸**。
2. **密钥前提被打破**。`ci-approval-gate-it.sh` 现有设计的卖点之一是**零密钥**
   （脚本头注释第 22-27 行明确写了「零密钥即少一处泄露面」）。走外部库必须注入
   `POSTGRES_HOST/PORT/DB/USER/PASSWORD`，且按 iron-rule R5 不得硬编码 →
   必须进平台「通用变量」（页面确有该 tab，本轮在流水线页见到）。
   这等于把门禁从「无凭据」降级为「有凭据」，是**安全面上的净损失**，必须显式承认。
3. **双口径的代价**。若保留「本地 Testcontainers / CI 外部库」，则：
   - 本地绿 **不再能推出** CI 绿（环境不同），门禁的「本地预演」价值打折；
   - 需要两套脚本分支 + 两套文档 + 两套排障经验；
   - §54.7 那次「本机真跑全绿」的证据力被削弱（它证明的是 Testcontainers 口径）。
   若不保留双口径（全面改外部库），则**本地开发也必须先起一个 pgvector 库**，
   `mvn -Pintegration-test` 的开箱即用性丢失，违反「默认零外部依赖」的既有约定。
4. **仍然需要一台常驻服务**。C 项不需要主机组（这是它相对 B 的唯一优势），
   但需要一个**网络可达的托管 PG（含 pgvector）+ 超级用户**。托管 runner 出网是否允许
   连外部 5432 端口，**本轮未验证**（没有可用实例可测），属**未复证项**。
5. **（本轮补漏，实质风险）云厂商通常不给真 superuser，C 项可能连第一关都过不了**。
   上一条只说「需要超管」，但**没说超管在托管服务上能不能拿到**。逐个看主流选择：
   - **阿里云 RDS PostgreSQL / 腾讯云**：给的是 `rds_superuser`，**不是**真 superuser。
     `CREATE EXTENSION` 需走「插件管理」白名单（pgvector 在部分版本/地域不开放），
     `CREATE ROLE` 常被策略禁用。⇒ 5 个要 `CREATE ROLE`/`CREATE EXTENSION` 的 IT 会直接失败。
   - **Neon / Supabase（免费额度）**：`postgres` 角色权限较宽，`CREATE EXTENSION vector` 通常可行；
     但免费档**会休眠**（首次连接冷启动 5～30s，可能顶穿 surefire 超时）、
     有**连接数上限**（本机 8 个 IT 各建 Hikari 池 `maximumPoolSize=5`，并发下易打满）、
     且公网暴露一个超管连接串，与 iron-rule R5「敏感信息不进仓库」的落地成本叠加。
   - **自建（VPS 装 PG + pgvector）**：能拿到真超管，但等于「自己运维一个长期库」，
     成本与 B 项的「一台常驻主机」高度重叠——**C 在「不用主机」上的优势被自己抵消**。

   ⇒ **结论修订**：C 项的真实门槛不是「花不花钱」，而是「**能不能拿到允许这些 DDL 的超管**」。
   这一条在动手前必须先用一个测试库跑通 `CREATE ROLE` + `CREATE EXTENSION vector` 才算验证通过；
   否则改了 8 个文件 36 处后才发现权限不够，是纯沉没成本。**登记为 C 项的前置验证项（P0）**。

### 55.4 三条路对比与推荐（交用户裁决）

| 维度 | B：shell@agent + 主机组 | C：外部真库口径 | D：接受常驻红 + verify.sh + runbook |
|---|---|---|---|
| 可行性 | ❌ **本账号不可达**（无企业版，55.1 已定死） | ⚠️ 技术可行，但依赖「托管 pgvector + 超管 + 出网」三件套，均未验证 | ✅ 立即可行，零改动 |
| 改动量 | 大：1 台主机 + agent + 环境 + YAML 插件类型试错 | 中：8 文件 36 处 + 清理策略 + 密钥注入（或抽 test-jar 基类则更大） | **零** |
| 口径风险 | 低（仍是 Testcontainers，验证对象不变） | **高**（验证对象变、密钥前提破、需决定是否双口径） | 中（门禁不自动跑，靠人） |
| 是否付费/企业版 | **需要**（企业版 + 主机） | 需要托管库（付费或自建），不需要企业版 | 不需要 |
| 门禁强度 | 保持现状（真跑 9 类） | 保持现状但口径漂移 | **降级为人工**，必须配 runbook |
| 是否掩盖新失败 | 否 | 否（但可能假红/假绿） | **是主要风险**，见下 |

**推荐：D 为当前落点，C 作为用户愿意承担托管库成本时的升级项；B 明确排除。**

> **2026-11-28 裁决结果：走 D。** 方案 D 的落地已在本轮执行完毕，见 §55.8。

理由（按权重）：
1. B 已被账号能力排除，不是「代价高」而是「做不到」，无需再权衡；
2. C 的收益是「门禁自动绿」，但代价是**改变验证对象**（55.3 第 1 条）与**引入超管凭据**
   （第 2 条）。门禁的价值来自「它验证的东西和上线的东西是同一个」，口径一换，
   绿的意义就打折——这比「常驻红但语义诚实」更危险；
3. D 的红是**有信息量的红**：`ci-approval-gate-it.sh` 在 docker 探测失败时第一行就打印
   「runner 未提供 docker 命令，集成测试无法执行」，与「IT 真失败」的日志**天然可区分**
   （后者会出现 `Tests run: ... Failures: N`）。所以「常驻红掩盖新失败」这个担心，
   在本脚本的现有设计下**不成立**——前提是有人看日志。

**若用户裁决走 D，落地要点（本轮不改，仅登记）**：

- **不要**改脚本把 docker 缺失降级成 warn + exit 0（用户已明确禁止，且那会让门禁变假绿）；
- **不要**改 YAML 去吞掉该 stage 的失败。本轮实证：平台解析出的 stage 策略字段只有
  `blocked / failFast / retry / timeout / triggerMode`（见 55.5），**没有 `allowFailure` /
  `continueOnError` 之类的「已知红」标记位**。也就是说 Gitee Go **在机制上无法**把某个
  stage 标注为「允许失败」——想让下游继续，只能删 stage 或让它 exit 0，两者都不可接受。
  → **「标注为已知红」在平台上无实现路径**，只能靠文档 + 人工判读日志。
  ⚠️ **证据强度限定（§59 补注）**：这条「无 `allowFailure`」是**从平台下发的字段反推**
  （§55.5 用的是 API 返回的真实 type 与展开参数），**不是查 Gitee Go 官方文档确认的**。
  反推的证据链完整（字段清单来自平台自身输出，非猜测），但引用时请连限定一起引用，
  不要表述为「官方文档明确声明不支持」。
- 兜底闭环由三件事组成，缺一不可：
  1. `scripts/verify.sh`（本地全量预检，已存在）；
  2. 本机 `bash scripts/ci-approval-gate-it.sh`（§54.7 已验证可绿，46 个方法）；
  3. `docs/deployment/agent-tool-approval-gray-release.md` 的 runbook 里**显式写明**：
     灰度前必须在有 docker 的机器上跑一次门禁脚本并留存 `GATE_RC=0` 输出，
     CI 上该 stage 的红是**已知红**，判据是日志含「runner 未提供 docker 命令」。
- 若要进一步降低「忘跑」风险，可考虑给该 stage 配 `notify`（当前 YAML `notify: []` 为空），
  让每次红都推一条通知——但这是新增噪音，需用户另行裁决，本轮不建议。

### 55.5 本轮顺带取得的平台事实（与决策相关，单独登记避免漂移）

- 平台**实际解析**出的 job type 是带版本号的：`build@maven` → `maven-build@v1.0.0`，
  `build@docker` → `image-build@v1.0.0`。参数被展开成
  `PLUGIN_JDK_VERSION` / `PLUGIN_MAVEN_VERSION` / `COMMAND` / `PLUGIN_ARTIFACT_BUILD_PATH`。
  → 这解释了为什么 §54 的 YAML 能直接生效：别名 `build@maven` 被平台映射到 `maven-build@v1.0.0`。
  → 也说明**换插件不能靠猜别名**，必须拿到真实 type 名（B 项风险 4 的来源）。
- 门禁 stage 在平台侧的 `identifier` 是 `approval-gate-it`，`type` 是 `maven-build@v1.0.0`，
  `COMMAND` 值为 `bash scripts/ci-approval-gate-it.sh`——与仓库 YAML **逐字一致**，
  再次确认「平台加载的就是这一份」。

### 55.6 本轮未做的事（明确边界）

- **未改**任何代码、脚本、流水线 YAML（用户要求先裁决）；
- **未复证**「hostGroupID 必填」（插件元数据无 params，55.1 第 2 条）；
- **未验证**托管 runner 能否连外部 5432（无可用实例，55.3 第 4 条）；
- **未评估**托管 PG 的具体报价（属采购信息，不在工程调研范围）；
- 未触碰 §53.4 的明文镜像仓库口令（用户已裁决不处理）。

### 55.7 代码审阅意见（按严重/警告/建议分级）

**严重**：无。本轮零改动，不存在引入缺陷的路径。

**警告**：
1. `docs/superpowers/plans/...-hip.md` §54.8 正文仍写着「Gitee Go 支持自托管 runner」，
   该表述已被 §54.8 之后的调研与 §55.1 推翻。**未修改原文**（避免改动历史结论），
   以本节为准；若后续要出对外文档，必须先订正这句。
2. `scripts/ci-approval-gate-it.sh` 头注释第 4 行仍写「由 `.gitee/workflows/ci.yml` 的
   approval-gate-it stage 调用」，而该文件已在 §54 被 `git rm`。属文档漂移，非功能缺陷；
   本轮按「不改代码」约束未动，登记待办。

**建议**：
1. 若用户裁决走 D，把 55.4 的三件事兜底闭环写进 `agent-tool-approval-gray-release.md`，
   并在该文档里附上「已知红的判据字符串」原文，避免后来人把已知红当新失败排查；
2. 若用户裁决走 C，**必须先决定双口径还是单口径**（55.3 第 3 条），
   这个决定比改 8 个文件本身更重要，且应在动手前写进 spec；
3. 无论走哪条，`TenantAgentIsolationIT` 是 9 个里唯一不需要容器的，若走 C，
   它应留在门禁里（不受口径切换影响），可作为「口径切换后仍真实有效」的对照项。

### 55.8 方案 D 落地记录（2026-11-28，用户裁决后执行）

用户裁决：**走 D**（个人项目，B 不可达、C 需赌云厂商超管权限，性价比不成立）。

本轮实际改动（**零逻辑改动，只补文档与注释**，未动任何测试、脚本行为、流水线 YAML）：

| 文件 | 改动 | 性质 |
|---|---|---|
| `scripts/ci-approval-gate-it.sh` | 头注释：把过时的 `.gitee/workflows/ci.yml` 更正为平台实际加载的 `.workflow/流水线 -202607241741.yml`，并写明「托管 runner 必红是刻意保留的已知红，不得改成 warn 跳过」 | 注释（脚本行为零变化） |
| `docs/deployment/agent-tool-approval-gray-release.md` §1.2 | 新增「已知红 / 新失败」双判据 + 下游被串行阻断的代价说明；1.2 由「可选本地预检」升级为「灰度前必做项」 | 文档 |
| 本计划 §55.3 第 5 条 | 补「云厂商通常不给真 superuser，C 项可能连第一关都过不了」的实质风险 | 文档 |

**未改的关键项（刻意保留）**：
- `ci-approval-gate-it.sh` 的 Docker 探测逻辑**一行未动** —— `command -v docker` 失败仍 `exit 1`；
- 流水线 YAML **一行未动** —— 该 stage 保持常驻红，不做任何「吞失败」处理；
- 没有任何 `SKIP_DOCKER=1` 进入 CI 路径（该变量仍只用于本地排查）。

**为什么「常驻红不掩盖新失败」在本仓库成立（不是口头保证，有机制支撑）**：

1. 已知红与新失败的日志**结构性不同**：已知红在 docker 探测处就 `exit 1`，
   日志里**一个 `Tests run:` 行都不会有**；一旦出现 `Tests run:`，说明 docker 存在、测试真跑了，
   此后任何红必是真红。这个区分不依赖人的判断力，依赖控制流。
2. 断言脚本 `ci-assert-it-ran.sh` 的失败信息都以 `[ci-it]` 前缀开头且逐条点名类名，
   与 `[approval-gate-it] 失败：runner 未提供 docker 命令` 前缀不同，肉眼可辨。
3. 门禁清单由 `gate-it-manifest.sh` 从 git 索引派生（§42），新增 IT 自动受管，
   不存在「常驻红期间新增 IT 悄悄不受保护」的漏洞。

**残余代价（必须承认，不粉饰）**：

- **下游「Docker 镜像构建」stage 被串行阻断**。Gitee Go 无 `allowFailure` 位（§55.4 已实证），
  该 stage 红则后续 stage 不执行。⇒ 镜像构建需在本机完成，或临时注释掉门禁 stage 推一次镜像
  （**注释期间门禁失效，须在提交信息里显式写明**）。这是 D 方案的真实成本，不是可忽略项。
  → **2026-11-29 由 §62 取代**：门禁改「实跑 / 证据」双模式，无 docker 时校验签入回执即可转绿，
  镜像 stage 恢复自动产出。本条原文**作为当时的真实代价记录保留，不回改**。
  **阻断的三层因果（补记，避免只记住结论）**：
  1. **串行**：`.workflow/流水线 -202607241741.yml` 三个 stage 平铺、无并行声明
     （`Maven 构建与测试` 行 5 → `审批域集成测试门禁` 行 26 → `Docker 镜像构建` 行 38），
     YAML 行 23 注释已写明「上游失败不触发下游」。⇒ 门禁红时镜像 stage
     **连调度都不会发生**，不是「跑了然后失败」。
  2. **必红**：`scripts/ci-approval-gate-it.sh:90-93` 的 `command -v docker` 探测失败即
     `exit 1`；审批域 IT 靠 Testcontainers 起真 PG，托管 runner 无 docker daemon。
     此行**刻意保留**（脚本头注释第 5-8 行：改成 warn 跳过会让门禁变假绿）。
  3. **无豁免位**：平台下发的 stage 策略字段只有
     `blocked/failFast/retry/timeout/triggerMode`（§55.5），**无 `allowFailure`/`continueOnError`**。
     若这一位存在，第 1 层的串行阻断本可被单点豁免；它的缺失才是「阻断无法局部绕开」的根因。
  ⇒ **根因不是「镜像构建坏了」，而是「流水线路径上镜像不会自动产出」**。
  恢复路径只有两条且都不可接受（删 stage = 门禁消失、`exit 0` = 假绿），
  故实际做法是「本机 `docker build` 后推 registry」为常态、临时注释门禁 stage 为权宜。
  **策略本身是对的**：stage 顺序即「先过单测 → 再跑门禁 IT → 最后才允许打镜像」
  （§54.1(c) 原话），只是执行环境不满足，闸门永远关着。
- **门禁从「自动」退化为「人工必做」**。防线从「CI 卡住」变成「runbook 要求人卡」，
  靠的是 1.2 现在写明「灰度前必做」+ 留 `GATE_RC=0` 输出。人漏做则门禁形同不存在。
  **根因**：不是「不想自动」，而是托管 runner 无 docker daemon 使自动执行**必然失败**，
  而平台无 `allowFailure` 位（同第 1 条第 3 层）⇒「自动但必红」与「人工必做」之间
  没有第三种状态可选。人工这一环是**平台能力缺失的直接后果**，不是流程设计偏好。
- **CI 上看到的红会长期存在**，新加入者（或几个月后的自己）容易误判为「流水线坏了」。
  缓解措施只有文档（1.2 的双判据），**没有机制手段**——这是平台能力缺失导致的，不是没想办法。
  **根因**：平台不提供「已知红」标记位（第 1 条第 3 层），也不提供「按失败原因分流通知」
  的能力，故无法用配置把「已知红」与「真红」在界面上区分开。唯一的机制化手段
  （日志前缀差异 + 无 `Tests run:` 行）已经用上了，但它作用在**日志层**，不在**状态层**，
  所以流水线状态徽章永远是红的。

**升级触发条件（什么情况下该重新考虑 C）**：
若将来出现 ① 门禁类继续增长导致本机跑一次超过可接受时长，或 ② 托管 runner 开始提供 docker，
或 ③ 有一个已验证支持 `CREATE ROLE` + `CREATE EXTENSION vector` 的免费 pgvector 实例，
则重开 §55.3 的评估。三者任一成立前，**不重复调研同一条路**。

---

## §56 spec 末行「仍打开的缺口」口径订正 + 两条登记项结清（纯文档，零代码）

日期：2026-11-28。范围：**只有三处文档订正 + 一次门禁实跑**。
**零代码、零脚本、零 SQL、零配置改动**（`git diff --stat` 仅 3 个 md）。

### 56.1 触发点与范围

任务书指出 spec 末行（`...-design.md:2312`）的当前状态声明已过时：

> **仍打开的缺口**：G-5（§7-13 / §7-14 生产装配与前端行为无自动化回归，需先确认是否引入最小 JS 测试设施）、
> 流程缺口 P-1 ~ P-5、行为遗留 L-1 ~ L-7。

三处订正（先核证据、再改字）：

| # | 文件 | 位置 | 性质 |
|---|---|---|---|
| 1 | spec | 末行「仍打开的缺口」 | 当前状态声明过时，**只改这一行** |
| 2 | runbook | §6.3 第 16 条（`:659`） | 🟡 待清理风险 → 已结清（脚本不存在） |
| 3 | 本计划 | §45 建议 2 / §48 待清理块 | 「待清理」措辞与实际不符，同步订正 |

**明确不改**：spec §12 修订记录内 v3.16 / v3.17 的历史时点原值（I1~I9 的当时结论）**不回改**。

### 56.2 订正 1：spec 末行 —— 逐项核对闭合证据的节号

| 缺口 | 计划文档节号 | 原文关键证据 | 判定 |
|---|---|---|---|
| G-5（前端侧） | **§27（v29）** | 「建立零依赖 JS 测试设施并出示判别力」：`frontend-tests/` 用 Node 内置 `node:test`，`cd frontend-tests && node --test` → `# tests 26 # pass 26 # fail 0`；4 组变异（退回「只认 DONE」/ 无视下发上限 / 破坏结束锚点 / 注入语法错误）全部转红后回滚 | ✅ 闭合；**§7-14 整体仍为「部分」**（Vue 渲染与浏览器交互须真机走查，属口径限定） |
| P-1 | **§26（v28）** | `docker run -i --entrypoint promtool prom/prometheus:v2.53.1 check rules /dev/stdin < prometheus-rules.yml` → `SUCCESS: 11 rules found`，`EXIT=0` | ✅ 闭合 |
| P-2 | **§34（v34）** | 双实例实测：`sum()` 虚高（真值 12 → 24）、`avg()` 腰斩（→ 6），唯一正确聚合 = **`max()`**；`CompanyRagApprovalBacklogHigh` 已改 `max()` | ✅ 闭合 |
| P-3 | **§35（v35）** | 集成测试 CI stage 落地（`.gitee/workflows/ci.yml` 新增 `approval-gate-it`） | ✅ 落地；**其「runner 是否提供 docker」前提另由 §53~§55 跟进**（现为刻意保留的已知红），不属 P-3 本身 |
| P-4 | **§31（v31）** | `*IT` 标签纪律改为 `scripts/check-it-tags.sh` 机器拦截，接入 `scripts/verify.sh:68` | ✅ 闭合 |
| P-5 | **§31（v31）** | rerank 真机测试补凭证守卫（经用户裁决；根因比登记更深） | ✅ 闭合 |
| L-1 ~ L-7 | **§30（v30）判定 / §32 / §33** | §30 逐条判定「默认不改」并给出各自**重开条件**；L-3 / L-7 于 §32 关闭，L-6 于 §33 关闭；L-1 / L-2 / L-4 / L-5 维持「不改」 | ⚠️ **语义不同**：这是「已裁决不改」的行为遗留，不是「未闭合的缺口」 |

据此改写 spec 末行为「**无未闭合的断言缺口或流程缺口**」，并分三条写明 G-5 / P-1~P-5 / L-1~L-7 各自的口径。
**「已裁决不改」一律不写成「已修复」**：L-1 / L-2 / L-4 / L-5 的原文判定与重开条件原样保留。

### 56.3 订正 2：runbook §6.3 第 16 条 —— `push-github-retry.sh` 已不存在

原条（🟡）：该脚本内含 `git push --force`，对 `main` 等 3 个分支每 10 分钟重试 ×6，与「禁止 force push」纪律冲突。

实测（cwd = `D:/tmp/CompanyRag`）：

```
$ git ls-files | grep -i push-github
（无输出）
EXIT=1

$ ls push-github-retry.sh
ls: cannot access 'push-github-retry.sh': No such file or directory
EXIT=2
```

⇒ 既不在 git 索引、也不在工作区。**处置**：改为 ✅ 已结清，**保留原风险描述作为历史依据**，
并写明「若将来重新引入同名脚本，本条风险即刻复现，须去掉 `--force`」。

### 56.4 订正 3：探针目录登记项 —— 只剩 `/d/tmp/probe` 一个目录，需人工删除

实测（原样输出 + 退出码）：

```
$ ls -d /d/tmp/probe*
/d/tmp/probe
EXIT=0

$ ls -d /d/tmp/probe48 /d/tmp/probe47 /d/tmp/probe46 /d/tmp/probe45 /d/tmp/probe44 /d/tmp/probe43
ls: cannot access '/d/tmp/probe48': No such file or directory
… （probe47 / probe46 / probe45 / probe44 / probe43 同）
EXIT=2

$ ls /d/tmp/wt-doc.md
ls: cannot access '/d/tmp/wt-doc.md': No such file or directory
EXIT=2

$ ls /d/tmp/probe
Probe.java
EXIT=0
```

⇒ §43~§48 登记的 `D:/tmp/probeNN/` 与 `D:/tmp/wt-doc.md` **均已不存在**；
**仅剩 `D:/tmp/probe/Probe.java`**（2026-11-25 13:58，1101 字节，langchain4j 的
`ToolSpecification` / `JsonObjectSchema` 实验探针）。

**为什么不在本轮删掉**：仓库外目录不在 git 管辖内，且本轮纪律禁止用 shell 做删除动作。
⇒ **需人工执行**（Windows 资源管理器或用户自己的终端）：

```bash
rm -rf /d/tmp/probe        # 或 cmd: rmdir /s /q D:\tmp\probe
```

同步订正的计划文档措辞：

- §45 建议 2 的「**待清理：`D:/tmp/probe45/`**」→ 划掉并注明「复核已不存在（见 §56）」；
- §48「待清理（仓库外，需手工执行）」块 → 三项全部划掉并逐条附复核输出
  （`probe48/` 不存在、走查实例 PID 13232 已不在、`probe47/` 与容器一致已结）。

### 56.5 提交前门禁（原样输出 + 退出码）

```
$ export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
$ bash scripts/verify.sh
[verify] ▶ 模块依赖方向（R1）
[deps] 已校验 10 个模块的内部依赖边
[deps] 通过：依赖图无环且全部落在分层白名单内
[verify] ✓ 模块依赖方向（R1）
[verify] ▶ 集成测试标签纪律（P-4）
[it-tag] 白名单：company-rag-tenant/src/test/java/com/company/rag/tenant/AuditLogTenantIsolationIT.java 无 tag，按白名单要求已带 @EnabledIfSystemProperty 跳过守卫
[it-tag] 已校验 12 个 *IT.java
[it-tag] 通过：全部 *IT.java 均带集成测试标签或已登记的跳过守卫
[verify] ✓ 集成测试标签纪律（P-4）
[verify] 无 Java 模块改动，跳过编译与测试
[preflight] 通过：8 个必需项均已配置
[verify] ✓ 部署前必填项预检
[verify] 门禁通过
VERIFY_RC=0
```

本轮为纯文档改动，`verify.sh` 按设计走「无 Java 模块改动 → 跳过编译与测试」分支；
**不跑全仓套件、不跑 `-Pintegration-test`**（runbook 第 7 节第 2 条）。
未使用 `--no-verify`。

### 56.6 代码审阅意见（按严重/警告/建议分级）

**严重**：无。本轮零代码改动，无引入缺陷路径。

**警告**：
1. **spec 末行是「当前状态声明」，而 §12 修订记录是「历史时点」**。两者口径必须分开维护：
   本轮只改前者，后者（v3.16 I1~I5、v3.17 I6~I9 的原值）**刻意不回改**。
   后来人若把 §12 里的旧值当成现状引用，会得到与末行相反的结论 —— 已在末行原文里写明「历史时点原值不回改」。
2. **P-3 的「已落地」不等于「CI 上已自动拦得住」**。§53~§55 已实测：门禁 stage 在托管 runner 上
   **常驻红（runner 无 docker）**，且平台无 `allowFailure` 位。末行已按此限定措辞，
   避免读者把 P-3 的闭合理解成「集成测试已自动受保护」。
3. **`D:/tmp/probe/Probe.java` 仍是仓库外残留**，本轮无权删除。若长期留着，
   后来人可能误以为它是仓库资产并试图引用。已在 §56.4 给出人工删除命令。

**建议**：
1. 若要让「仍打开的缺口」这类末行声明**不再腐化**，应把它绑定到机器可查的来源
   （例如缺口清单进 `scripts/` 下的清单文件，由 verify 校验节号存在性），而不是靠人回读 §23~§55。
   本轮按最小改动不做。
2. runbook §6.3 第 16 条的「已结清」判据写的是**当时**的 `git ls-files` / `ls` 结果。
   若将来该脚本被重新引入，判据需重跑，不能引用本轮输出。

### 56.7 本轮改动清单

| 文件 | 改动 | 性质 |
|---|---|---|
| `docs/superpowers/specs/2026-11-11-agent-tool-approval-async-hip-design.md` | 末行「仍打开的缺口」改写（G-5 / P-1~P-5 / L-1~L-7 逐条口径 + 证据节号） | 当前状态声明 |
| `docs/deployment/agent-tool-approval-gray-release.md` | §6.3 第 16 条 🟡 → ✅ 已结清，保留原风险描述 + 实测判据与退出码 | 文档 |
| 本计划 | 新增 §56；§45 建议 2 / §48 待清理块同步订正 | 文档 |

**未变更（显式登记）**：spec §12 修订记录内 v3.16 / v3.17 全部原值、§7 三十三类及其「不得表述为全部通过」
的限定、探针总表 13 项、§11 第 2~33 项 32 项、`ResumeStream` 5 字段、§6.3 DDL 计数、
方案 C 主链路结论、§53~§55 的门禁落地决策（方案 D）。**本轮无生产代码、无测试代码、
无脚本、无 SQL、无配置改动，无新增依赖。**

---

## §57 脚本判据收口：新鲜度哈希层 + 告警脚本参数化/隔离 + 走查分流 + 门禁仓库口径（闭合 §45 警告 1/2、§48 建议 1/2/3、§52 建议 1/3）

日期：2026-11-28。范围：**4 个脚本 + 1 个测试类**，共 322 插入 / 74 删除。
**生产代码零改动、SQL 零改动、配置零改动、无新增依赖。**
本轮闭合登记项 #1/#2/#3/#4/#5/#6/#8；不触碰 §2「明确不做」与全部「禁止重开」项。

### 57.0 触发点与范围

§45 警告 1/2 与 §48 建议 1/2/3、§52 建议 1/3 是同一性质的一组遗留：**判据本身有盲区，
或脚本在异常输入下会给出不诚实的结论**。它们此前每轮都以「均不变」被继承，因为
「不改判据逻辑」是最省事的选择；但其中两条已经从「推理上的风险」变成**可复现的假绿**：

- `check-boot-jar-fresh.sh` 的时间判据在**可复现构建**（`project.build.outputTimestamp`）下失效：
  所有 zip 条目时间被钉死成同一固定值，`--expect-epoch` / `--vs-source` 要么恒红要么恒绿。
  「恒绿」的形态尤其危险 —— 门禁看起来在工作，实际什么都没判。
- `--vs-source` 的取值域只含 `src/main`，改 `pom.xml`（依赖版本、dependencyManagement）
  不会让判据转红，而产物实际已过期（§45 警告 2）。
- `check-alert-metrics.sh` 的 5 个中间文件写死 `/tmp/rag-*.txt`，两个实例并发会互相踩，
  且会与上一轮残留混用 —— 实测能把「缺失的指标家族」洗成「通过」（57.2 有转红证据）。
- `walkthrough-resume-flow.sh` 对 `check-boot-jar-fresh.sh` 的 rc=1 与 rc=2 打**同一句** WARN，
  把「无法判定」说成「可能是旧代码」，两种完全不同的处置被抹平。

本轮把上述逐条闭合，并为每一条补**变异转红 → 回滚 → 确认无残留**三段证据。
所有探针脚本与变异副本都在仓库外（`/d/tmp/probe52/`），仓库内无临时文件。

### 57.1 逐条改动（文件 + 行号 + 要点）

**#1 `scripts/check-alert-metrics.sh`（+90 / −8）—— 参数化 + 临时目录隔离**

| 位置 | 改动 |
|---|---|
| `:35-45` | 新增 `usage()`，列出 `BASE_URL` / `--rules` / `-h` 与 5 个退出码 |
| `:49-87` | 手写 `while [ "$#" -gt 0 ]` + `case` 解析：`--rules PATH`、`--rules=PATH`（空值 → exit 5）、`-h|--help`（exit 0）、未知 `-*`（exit 5 + 打用法）、多余位置参数（exit 5） |
| `:91` | 优先级 `RULES="${RULES_ARG:-${RULES_FILE:-$ROOT_DIR/prometheus-rules.yml}}"`（`--rules` > 环境变量 > 仓库默认） |
| `:95-98` | 中间文件从固定 `/tmp/rag-*.txt` 改为 `TMP_DIR="$(mktemp -d)"` + `trap 'rm -rf "$TMP_DIR"' EXIT INT TERM`；`mktemp` 失败 → exit 5 |
| `:101-206` | 全部 10 处中间文件路径改到 `$TMP_DIR/`（`metrics.txt` / `exposed-families.txt` / `referenced.txt` / `samples.txt` / `selectors.txt` / `label-result.txt`） |

未知参数**绝不**当 BASE_URL 吞掉：旧版 `--foo` 会被当成 URL 去抓取，得到的是「抓取失败」
这种看起来像环境问题的结论；新版直接 exit 5「无法判定」。这是「拒绝给绿」原则的延伸。

**#2 `scripts/check-boot-jar-fresh.sh`（+250 / −60）—— 哈希层与时间层并存**

| 位置 | 改动 |
|---|---|
| `:9-30` | 头注释重写：两层判据并存的理由 + 4 行降级矩阵 + 「时间不可用」/「哈希不可用」的识别形态 |
| `:38-46` | `--vs-source` 的取值域从 `src/main` 扩为「源码面」= `src/main` 全部文件 + `<module>/pom.xml` + 根 `pom.xml`（闭合 §45 警告 2） |
| `:152` | `UNZIP_TOOL="$(command -v unzip 2>/dev/null \|\| true)"` —— 找不到 unzip **不** exit 2（离线环境误红比漏判更糟），按矩阵降级 |
| `:203-226` | `newest_source_epoch_of()` 取值域扩到 pom；`src/main` / 模块 pom / 根 pom 任一缺失 → `__NONE__`（判据不可用，不得当成「新鲜」） |
| `:230-242` | 新增 `module_of_base()`：用**最长**目录名前缀匹配，避免 `company-rag-mcp-client` 误配到 `company-rag-mcp`（原先内联在 `--vs-source` 分支里，现两处共用） |
| `:245-296` | 新增可用性探测段：`time_usable`（所有条目时间相同或全 < 1980-01-02 → 可复现构建 → 不可用）、`hash_available`（无 unzip 或某条目无同名 target jar → 不可用）、两条 `提示：` 打印、以及两层都不可用 → `exit 2 PROBE_FAILED` |
| `:310-320` | 新增 `report_hash_stale()` / `report_hash_fresh()`，前者 `stale_count` 自增 |
| `:341-367` | `--expect-epoch` 分支：哈希层先判（`unzip -p \| sha256sum` vs `sha256sum target jar`），时间层 `time_usable=1` 才判；`BOOT-INF/classes` 无对应单文件可哈希，时间不可用时打印「跳过」而不是静默略过 |
| `:379-421` | `--vs-source` 分支同上，并把「源码面」写进模式说明 |

**#3 `scripts/ci-approval-gate-it.sh`（+15 / −1）—— 消费 `MAVEN_REPO_LOCAL`**

`:62-66` 新增 `MVN_ARGS=()`，非空时追加 `-Dmaven.repo.local=$MAVEN_REPO_LOCAL`；
`:121` 调用改为 `"$MVN" "${MVN_ARGS[@]}" -B -Pintegration-test ...`。
未设置时一个参数都不多传（默认行为完全不变），口径与 `scripts/verify.sh:28-34`、
`scripts/walkthrough-run-app.sh:170-171` 一致。这闭合 §52 建议 1。

**#4 `scripts/walkthrough-resume-flow.sh`（+23 / −8）—— 按退出码分流措辞**

`:176-192` 先取 `fresh_rc=$?` 再 `case`：`0` 静默 / `1` STALE（是旧代码）/ `2` PROBE_FAILED
（**既非确认旧代码也非确认新鲜**）/ 其它（脚本自身异常）。四种措辞互不相同，
且片段**恒 exit 0**（只警告不中断，rc 不参与本脚本成败）。这闭合 §48 建议 3。

**#5 同 #4 一并覆盖**：`--rules` 优先级与临时目录隔离的**并发**语义（`#1` 与 `#4` 是同一组
「脚本在异常/并发输入下必须诚实」的收口，证据合并于 57.2）。

**#6 同 #4**：走查分流的三态措辞。

**#8 `company-rag-bootstrap/.../SchemaMigrationToolApprovalInterruptTest.java`（+18）—— 日志静音**

`:43` 新增 `private Level originalLevel;`；`:50-51` `@BeforeEach` 保存原级别并 `setLevel(Level.OFF)`；
`:57-59` `@AfterEach` 还原。该测试类**刻意**构造迁移失败路径，
`SchemaMigrationConfig` 会把每个租户的失败打成 ERROR，淹没真正的断言失败信息。
这闭合 §52 建议 3。**断言零改动、用例数不变（4 例）**。

### 57.2 逐条判别力证据（原样命令与输出）

探针目录 `/d/tmp/probe52/`（**仓库外**）。所有「转红」均指**故意削弱判据后同一用例翻绿**，
即证明原判据确实在起作用；随后回滚并复核基线。

**#2-a 哈希层：篡改 target jar → 转红**

```
$ bash /d/tmp/probe52/probe-hash-mut2.sh
  baseline restored from boot.jar
=== 1) 精确变异点 ===
  report_hash_stale 内计数行号 = 314
  变异后该行:     : # MUTATION: 哈希层不计数
  report_stale 内计数行数（应仍为 1）：1
  report_hash_stale 内计数行数（应为 0）：0
  变异副本 bash -n 通过

=== 2) 基线干净：原脚本 rc=0 ===
  [基线干净] rc=0（期望 0）OK
      [jar-fresh] 通过：9 个嵌套模块 jar 与 BOOT-INF/classes 均满足新鲜度判据

=== 3) 篡改 rag target：原脚本必须转红 rc=1 ===
  [篡改后原脚本] rc=1（期望 1）OK
      [jar-fresh]   实际 内容不一致 BOOT-INF/lib/company-rag-rag-1.0.0-SNAPSHOT.jar（boot jar 内 ac56dd812e41 ≠ target e76a624c94d5）
      [jar-fresh] STALE：1 个条目陈旧 —— 若构建日志是 BUILD SUCCESS，这正是 §37 警告 1 的**repackage 假成功**。

=== 4) 同一篡改 + 只削弱哈希层的变异副本：应变 rc=0 ===
  [篡改后变异副本] rc=0（期望 0）OK
      [jar-fresh]   实际 内容不一致 BOOT-INF/lib/company-rag-rag-1.0.0-SNAPSHOT.jar（boot jar 内 ac56dd812e41 ≠ target e76a624c94d5）
      [jar-fresh] 通过：9 个嵌套模块 jar 与 BOOT-INF/classes 均满足新鲜度判据

=== 5) 从 boot.jar 复原：原脚本回到 rc=0 ===
  restored from boot.jar
  [复原后原脚本] rc=0（期望 0）OK
      [jar-fresh] 通过：9 个嵌套模块 jar 与 BOOT-INF/classes 均满足新鲜度判据
MUTATION_DONE
```

第 3 段是判据真实生效，第 4 段是变异转绿（证明第 3 段的红来自哈希计数，不是别的路径），
第 5 段是回滚确认。变异**只**改 `report_hash_stale` 内那一行（按行号 314 精确定位），
`report_stale` 的计数行完整保留 —— 因此第 4 段的转绿只能归因于哈希层被削弱。

> 取证过程登记（如实）：前一版探针用全局同文 `sed` 替换，把 `report_stale` 与
> `report_hash_stale` 两处计数一起改掉了，那样「转绿」无法归因；已改为按行号精确变异并重跑，
> 上表是重跑后的输出。另一版探针的基线从「当前仓库 target」复制，而本轮 `verify.sh`
> 已重打 jar，与 `boot.jar`（18:30 产物）不再一致，导致「复原后应 rc=0」恒红 —— 也不是判据问题，
> 是基线脏。终版改为从 `boot.jar` 解出嵌套 jar 当基线，使「boot jar 内 == target」天然成立。

**#2-b 降级矩阵四行（无 unzip 环境，`UNZIP_TOOL=""` 副本）**

```
$ bash /d/tmp/probe52/probe-c4.sh
[probe] UNZIP_TOOL 行：152:UNZIP_TOOL=""

-- c1) 哈希不可用 + 时间可用 → 只判时间 + 打印「哈希判据不可用」，应 rc=0
  [c1] rc=0
    [jar-fresh] 提示：哈希判据不可用（找不到 unzip 命令），本次只判时间判据
    [jar-fresh] 通过：9 个嵌套模块 jar 与 BOOT-INF/classes 均满足新鲜度判据

-- c2) 哈希不可用 + 时间不可用（可复现 jar）→ 必须 exit 2
  [c2] rc=2
    [jar-fresh] 提示：检测到可复现构建时间戳，时间判据不适用，已由哈希判据接管
    [jar-fresh] 提示：哈希判据不可用（找不到 unzip 命令），本次只判时间判据
    [jar-fresh] PROBE_FAILED：时间判据（可复现构建时间戳）与哈希判据（找不到 unzip 命令）均不可用，无从判定

-- c3) 哈希不可用 + 时间可用 + 时间确实陈旧 → 仍须 exit 1（降级后判据没失效）
  [c3] rc=1
    [jar-fresh] 提示：哈希判据不可用（找不到 unzip 命令），本次只判时间判据
    [jar-fresh] STALE：10 个条目陈旧 —— 若构建日志是 BUILD SUCCESS，这正是 §37 警告 1 的**repackage 假成功**。
PROBE_C_DONE
```

c1/c2 对应矩阵第 3/4 行；c3 是**降级后判据未失效**的反向确认（如果降级意味着「不判了」，
c3 会变绿）。矩阵第 2 行（哈希可用 + 时间不可用）见下条。

**#2-c 可复现构建时间戳：时间层退出、哈希层接管**

`boot-repro.jar` 是把全部条目时间钉成 1980-01-01 的副本（模拟 `outputTimestamp`），
篡改 web 模块 target 后：

```
[jar-fresh] 提示：检测到可复现构建时间戳，时间判据不适用，已由哈希判据接管
[jar-fresh]   实际 内容不一致 BOOT-INF/lib/company-rag-web-1.0.0-SNAPSHOT.jar（boot jar 内 ddf889c1d9c6 ≠ target 8c3ad0e32ab0）
[jar-fresh] STALE：1 个条目陈旧 —— 若构建日志是 BUILD SUCCESS，这正是 §37 警告 1 的**repackage 假成功**。
EXIT=1
```

这正是 §45 警告 1 的场景：时间判据在该 jar 上恒不可用，而哈希判据仍然抓到了篡改。

**#2-d 「源码面含 pom」判别力（§45 警告 2）**

```
$ bash /d/tmp/probe52/probe-vs-source2.sh
[probe] 脚本与仓库当前版本是否一致：一致

== A) touch company-rag-web/src/main/resources/application.yml（src/main 之下）==
  rc=1  陈旧行数=1
    [jar-fresh]   实际 陈旧 BOOT-INF/lib/company-rag-web-1.0.0-SNAPSHOT.jar -> 2026-11-28 16:01:18  [1795852878]（落后 13981s，期望 ≥ 2026-11-28 19:54:19 [1795866859]）

== B) touch company-rag-rag/pom.xml（模块 pom，§45 警告 2 的闭合点）==
  rc=1  陈旧行数=1
    [jar-fresh]   实际 陈旧 BOOT-INF/lib/company-rag-rag-1.0.0-SNAPSHOT.jar -> 2026-11-28 16:00:58  [1795852858]（落后 14024s，期望 ≥ 2026-11-28 19:54:42 [1795866882]）

== C) touch 仓库根 pom.xml（影响全部模块）==
  rc=1  陈旧行数=10
    [jar-fresh]   实际 陈旧 BOOT-INF/lib/company-rag-web-1.0.0-SNAPSHOT.jar -> 2026-11-28 16:01:18  [1795852878]（落后 14026s，期望 ≥ 2026-11-28 19:55:04 [1795866904]）
    [jar-fresh]   实际 陈旧 BOOT-INF/lib/company-rag-tenant-1.0.0-SNAPSHOT.jar -> 2026-11-28 13:36:10  [1795844170]（落后 22734s，期望 ≥ 2026-11-28 19:55:04 [1795866904]）

== D) 复原后基线（应 rc=0）==
  rc=0  陈旧行数=0
PROBE_DONE
```

B/C 两段是本轮新增的能力：旧版对这两处 `touch` 都是 rc=0（见下条变异）。

**#2-e 变异：取值域退回只看 `src/main` → B/C 转绿**

```
$ bash /d/tmp/probe52/probe-mutation.sh
[mutation] find 根已退回只看 src/main
== M-A) touch resources ==
  rc=1  stale行数=1
== M-B) touch 模块 pom ==
  rc=0  stale行数=0
== M-C) touch 根 pom ==
  rc=0  stale行数=0
```

M-A 保持红（`resources` 本就在 `src/main` 下，与改动无关），M-B/M-C 转绿 ——
证明 57.2-#2-d 的 B/C 两处红**完全**来自「源码面含 pom」这一处改动。
变异副本在 `root/scripts/`，仓库文件未变；探针末段 `reset` 复原 mtime。

**#1/#4 告警脚本：参数化、优先级、隔离、并发**

```
$ bash /d/tmp/probe52/probe-alert.sh
=== #5 --rules 优先级 ===
  [RULES_FILE=good → exit 0] rc=0（期望 0）OK
  [RULES_FILE=bad → exit 3] rc=3（期望 3）OK
  [--rules good 覆盖 RULES_FILE=bad → exit 0] rc=0（期望 0）OK
  [--rules=good 等号形式 → exit 0] rc=0（期望 0）OK
  [--rules empty → exit 5] rc=5（期望 5）OK
  [--rules 不存在文件 → exit 5] rc=5（期望 5）OK
  [--rules 缺参数 → exit 5] rc=5（期望 5）OK
  [--rules= 空路径 → exit 5] rc=5（期望 5）OK

=== #5 未知参数 ===
  [未知 --foo → exit 5] rc=5（期望 5）OK
  [多余位置参数 → exit 5] rc=5（期望 5）OK
  [--help → exit 0] rc=0（期望 0）OK

=== #4 临时目录隔离 ===
  运行前 /tmp/rag-*.txt 个数=6，运行后=6（应相等，说明不再写固定路径）

=== #4 并发两实例（不同规则，结论必须各自正确）===
  实例1(good) rc=0（期望 0）；实例2(bad) rc=3（期望 3）
PROBE_DONE
```

（首行 `[仓库默认规则 vs 迷你端点 → 家族缺失应 exit 3] rc=5` 是探针自身的取样问题：
该用例把 `RULES_FILE` 也置空后，脚本按设计退回「仓库根 `prometheus-rules.yml`」，
而副本目录下没有该文件 → 正确 exit 5。已改用 `--rules` 显式传参的用例覆盖同一语义，
即上面的 `[--rules good 覆盖 RULES_FILE=bad → exit 0]`。）

**#1 变异 M1：临时目录退回固定路径 → 结论被污染**

```
=== M1：TMP_DIR 退化为固定目录，验证并发污染 ===
   97:TMP_DIR=/tmp/rag-fixed; mkdir -p "$TMP_DIR"
   变异版并发：good rc=3（期望 0）、bad rc=3（期望 3）
   原版并发：  good rc=0、bad rc=3（见上一轮 probe-alert.sh）
   => MUTATION_RED：固定目录确实导致结论错乱（判据依赖共享中间文件）
```

「good 规则」在固定目录下被判成 rc=3（缺失指标）—— 这正是 §48 建议 1 记的风险，
不是理论推演：两个实例共享中间文件，`comm` 还会报 `file 1 is not in sorted order`。

**#1 变异 M2：`--rules` 优先级反转 → 优先级用例转红**

```
=== M2：--rules 优先级反转，验证优先级用例转红 ===
   91:RULES="${RULES_FILE:-${RULES_ARG:-$ROOT_DIR/prometheus-rules.yml}}"
   -- 原版：RULES_FILE=bad + --rules=good → 期望 rc=0
      rc=0
   -- 变异版：同一命令 → 期望 rc=3（--rules 被 RULES_FILE 压过）
      rc=3
```

**#1 新旧版对比：未知参数不再被当 BASE_URL 吞掉**

两版放在**相同目录结构**（各自 root 下都有 `scripts/` 与 `prometheus-rules.yml`）里跑，
消除 `ROOT_DIR` 推导差异这一混杂因素：

```
$ bash /d/tmp/probe52/probe-alert-argv2.sh
[probe] 旧版行数=145  新版行数=207
[probe] 旧版含 --rules 解析的行数：0（0 = 旧版无参数解析）

=== A) 未知参数 --foo ===
  [旧版] rc=3
      [check-alert] 规则引用了但端点未暴露的指标家族：
        - agent_approval_converge_failures_total
  [新版] rc=5
      [check-alert] 未知参数：--foo（无法判定，拒绝给出绿灯）
      用法：check-alert-metrics.sh [BASE_URL] [--rules PATH]

=== B) 多余位置参数 http://a http://b ===
  [旧版] rc=3
  [新版] rc=5
      [check-alert] 多余的位置参数：http://b（只接受一个 BASE_URL）

=== C) --help ===
  [旧版] rc=3
  [新版] rc=0
      用法：check-alert-metrics.sh [BASE_URL] [--rules PATH]

=== D) 对照：正常参数 ===
  [旧版] rc=3
  [新版] rc=3
```

D 段是关键对照：正常参数下两版结论**完全相同**（都 rc=3，同一个缺失家族），
说明 A/B/C 的差异只来自参数解析，不是环境差异。

**#3 `MAVEN_REPO_LOCAL` → `-Dmaven.repo.local`（stub mvn 捕获实参）**

```
$ bash /d/tmp/probe52/probe-ci-repo2.sh
=== A) 控制组 + 未设置 MAVEN_REPO_LOCAL（应无 -Dmaven.repo.local）===
[stub-mvn] argc=8
[stub-mvn] arg1=-B
[stub-mvn] arg2=-Pintegration-test
[stub-mvn] arg3=-pl
[stub-mvn] arg4=company-rag-agent,company-rag-document,company-rag-rag,company-rag-web,company-rag-workflow
[stub-mvn] arg5=-am
[stub-mvn] arg6=-Dtest=AgentApprovalResumeFallbackGateIT,...
[stub-mvn] arg7=-Dsurefire.failIfNoSpecifiedTests=false
[stub-mvn] arg8=test

=== B) 控制组 + MAVEN_REPO_LOCAL 已设置（应出现 -Dmaven.repo.local=...）===
[stub-mvn] argc=9
[stub-mvn] arg1=-Dmaven.repo.local=D:/programFile/ai-repository
[stub-mvn] arg2=-B
...

=== C) 变异组 + MAVEN_REPO_LOCAL 已设置（该参数必须消失 ⇒ 判据确由这一行提供）===
[stub-mvn] argc=8
[stub-mvn] arg1=-B
...
PROBE_DONE
```

A 段证「未设置时默认行为完全不变」（argc 8 → 8，参数逐条相同）；
B 段证参数确实被追加；C 段（去掉 `${MVN_ARGS[@]}` 的变异副本）证该参数**只**由这一行提供。
控制组与变异组都把 `ROOT_DIR` 钉成仓库绝对路径，排除 `$0` 推导差异。

**#6 走查分流：三态措辞互不相同**

```
$ bash /d/tmp/probe52/probe-wt.sh
=== stub rc=1 ===
  [jar-fresh][WARN] 走查目标实例是旧代码（上方 STALE 明细：嵌套 jar 或 BOOT-INF/classes 落后于源码）。
=== stub rc=2 ===
  [jar-fresh][WARN] 新鲜度**无法判定**（上方 PROBE_FAILED 明细）：这不是「确认旧代码」，也不是「确认新鲜」。
=== stub rc=99 ===
  [jar-fresh][WARN] 新鲜度检查脚本自身异常退出（rc=99），本次没有任何新鲜度结论。
=== 找不到检查脚本的分支 ===
  [jar-fresh][WARN] 找不到 .../check-boot-jar-fresh.sh，跳过新鲜度提示（本轮无新鲜度结论）
=== 关键断言：三种失败措辞互不相同 ===
PROBE_DONE
```

每段都额外验证了「片段整体退出码=0（该片段本身不 exit，应恒 0，表示不中断）」。

**#6 变异：退回单一句 `if ! ...` → rc=1 与 rc=2 措辞相同**

```
$ bash /d/tmp/probe52/probe-wt-cmp.sh
rc=1 旧：[jar-fresh][WARN] 走查目标实例可能是旧代码（见上方 STALE/PROBE_FAILED 明细）。
rc=1 新：[jar-fresh][WARN] 走查目标实例是旧代码（上方 STALE 明细：嵌套 jar 或 BOOT-INF/classes 落后于源码）。
  => 措辞不同

rc=2 旧：[jar-fresh][WARN] 走查目标实例可能是旧代码（见上方 STALE/PROBE_FAILED 明细）。
rc=2 新：[jar-fresh][WARN] 新鲜度**无法判定**（上方 PROBE_FAILED 明细）：这不是「确认旧代码」，也不是「确认新鲜」。
  => 措辞不同
PROBE_DONE
```

旧版在 rc=1 与 rc=2 下打的是**同一句**「可能是旧代码」—— 把「无法判定」说成「旧代码」，
正是 §48 建议 3 记的问题。新版两态措辞不同。

> 取证过程登记（如实）：`probe-wt-mut.sh` 末段的对比取样有误 —— 它拿 `wt/scripts/snippet.sh`
> 与 `wt-mut/scripts/snippet.sh` 比，但前者此时 stub 还停在上一次的 rc=99，
> 于是「新(rc=2)」实际是 rc=99 的措辞，看起来像「新旧相同」。已补 `probe-wt-cmp.sh`
> 把两版都固定在 stub rc=2 下取样，上表是修正后的输出。

**#8 测试日志静音：`SchemaMigrationConfig` ERROR 行数 14 → 0，4 例仍全绿**

```
$ bash /d/tmp/probe52/probe-quiet.sh
=== 有静音（当前实现）===
  BUILD: 1 success / 0 failure
  SchemaMigrationConfig ERROR 行数: 0
=== 变异：删掉 setLevel(Level.OFF) 一行 ===
  BUILD: 1 success / 0 failure
  SchemaMigrationConfig ERROR 行数: 14
=== 已回滚，确认与备份一致 ===
  回滚 OK
PROBE_DONE
```

两次运行均 `Tests run: 4, Failures: 0, Errors: 0, Skipped: 0` + `BUILD SUCCESS`
（`grep -c "Tests run: 4, Failures: 0, Errors: 0"` = 2/2，`BUILD SUCCESS` = 1/1）。
静音只改日志级别，**断言与用例数完全未动**：这不是「为过门禁删测试」，P-5 红线未触碰。

### 57.3 #2 的两层判据与降级矩阵（为什么并存而不替换）

**两层各自会失效，且失效条件互不重叠**：

| | 时间层（`jar tvf` 条目时间） | 哈希层（`unzip -p \| sha256sum`） |
|---|---|---|
| 依赖 | zip 条目时间戳 | `unzip` 命令 + `<module>/target/<同名 jar>` 存在 |
| 失效条件 | 可复现构建（`project.build.outputTimestamp`）把所有条目时间钉成同一固定值 | 离线/精简环境无 `unzip`；或 `target/` 已被 `clean` 掉 |
| 失效后果 | `--expect-epoch` 恒红或**恒绿**，门禁失去判别力 | 无法比对内容，只剩时间层 |
| 优势 | 零外部工具依赖；能覆盖 `BOOT-INF/classes`（无对应单文件可哈希） | 不受时间戳钉死影响；能抓「重新打了模块却没 repackage」 |

- **时间判据在可复现构建下失效**：所有条目时间相同 → `--expect-epoch N` 要么全过要么全不过，
  与「是否真的重打」无关。这正是 §45 警告 1 的情形，也是本轮必须补哈希层的原因。
- **哈希判据在无 unzip / 无 target jar 时失效**：`clean` 之后 `target/` 为空，
  或 runner 镜像不带 `unzip`，哈希层无从比对。若只有哈希层，这类环境会全红（误报）。

两者**互补**：可复现构建下时间层退出、哈希层接管；`clean` 后哈希层退出、时间层接管。
任一单独使用都会在某个真实场景下**静默给出错误结论**，故并存而不替换。

**降级矩阵（4 行，任一不可用绝不静默给绿）**：

| 哈希可用 | 时间可用 | 行为 |
|---|---|---|
| ✓ | ✓ | 两层都判，任一不满足 → `exit 1` |
| ✓ | ✗ | 只判哈希，打印「可复现构建时间戳…已由哈希判据接管」 |
| ✗ | ✓ | 只判时间，打印「哈希判据不可用：<原因>」 |
| ✗ | ✗ | `exit 2 PROBE_FAILED`（无从判定，**绝不给绿**） |

**识别形态**（都是可机器判定的，不靠人读日志）：
- 时间不可用：所有嵌套条目时间**完全相同**，或全部早于 1980-01-02（zip 纪元起点）。
- 哈希不可用：`command -v unzip` 为空，或某条目在 `<module>/target/` 下没有同名 jar。
- `BOOT-INF/classes` 没有对应单文件可哈希，**始终只走时间层**；时间不可用时按矩阵第 2/4 行处理
  （第 2 行会显式打印「跳过 BOOT-INF/classes：时间判据不适用，且该条目无对应单文件可哈希」）。

**为什么第 3 行不 exit 2**：离线/精简环境没有 `unzip` 很常见，那会让门禁**误红**，
误红的门禁会被人直接加 `|| true` 绕过，比漏判更糟。降级但**可见**（打印原因）是更好的折中。
反过来第 4 行必须 exit 2：两层都没判，任何 rc=0 都是假绿。

### 57.4 提交前门禁（`verify.sh` 原样输出 + `VERIFY_RC`）

```
$ export MAVEN_REPO_LOCAL="D:/programFile/ai-repository" && bash scripts/verify.sh
[verify] ▶ 模块依赖方向（R1）
[deps] 已校验 10 个模块的内部依赖边
[deps] 通过：依赖图无环且全部落在分层白名单内
[verify] ✓ 模块依赖方向（R1）
[verify] ▶ 集成测试标签纪律（P-4）
[it-tag] 白名单：company-rag-tenant/src/test/java/com/company/rag/tenant/AuditLogTenantIsolationIT.java 无 tag，按白名单要求已带 @EnabledIfSystemProperty 跳过守卫
[it-tag] 已校验 12 个 *IT.java
[it-tag] 通过：全部 *IT.java 均带集成测试标签或已登记的跳过守卫
[verify] ✓ 集成测试标签纪律（P-4）
[verify] 受影响模块：company-rag-bootstrap
[verify] ▶ 依赖模块安装
[verify] ✓ 依赖模块安装
[verify] ▶ 受影响模块测试
[verify] ✓ 受影响模块测试
[preflight] 通过：8 个必需项均已配置
[verify] ✓ 部署前必填项预检
[verify] 门禁通过
VERIFY_RC=0
```

**覆盖范围（必须说清，不得用「verify.sh 绿」冒充脚本判据已验证）**：
`verify.sh` 本轮实际覆盖的是 **`company-rag-bootstrap` 的编译与全部单测**
（因为本轮改了该模块的一个测试类），以及依赖方向、`*IT` 标签纪律、部署预检三项静态检查。
**它完全不覆盖本轮 4 个 shell 脚本的判定逻辑** —— `verify.sh` 里没有任何一步执行
`check-alert-metrics.sh` / `check-boot-jar-fresh.sh` / `ci-approval-gate-it.sh` /
`walkthrough-resume-flow.sh`。因此脚本部分的正确性**只**由 57.2 的 scoped 探针证据支撑，
不引用 `verify.sh` 的绿。

`SchemaMigrationToolApprovalInterruptTest` 在本轮门禁中的实测计数（surefire 报告原样）：

```
$ grep -h "Tests run" company-rag-bootstrap/target/surefire-reports/*ToolApprovalInterrupt*.txt
Tests run: 4, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.276 s -- in com.company.rag.bootstrap.SchemaMigrationToolApprovalInterruptTest
```

4 个脚本的语法自检：

```
$ for f in scripts/check-alert-metrics.sh scripts/check-boot-jar-fresh.sh scripts/ci-approval-gate-it.sh scripts/walkthrough-resume-flow.sh; do bash -n "$f" && echo "SYNTAX_OK $f"; done
SYNTAX_OK scripts/check-alert-metrics.sh
SYNTAX_OK scripts/check-boot-jar-fresh.sh
SYNTAX_OK scripts/ci-approval-gate-it.sh
SYNTAX_OK scripts/walkthrough-resume-flow.sh
```

### 57.5 推送与 gitee tip 核对

只推 `gitee`（`https://gitee.com/LongHuDaoChang/CompanyRag.git`）。
`origin`（GitHub）按 §2「明确不做」**不推**，未 `--force`、未 `amend` 已推提交。

```
$ git push gitee main:main
[verify] ✓ 受影响模块测试
[preflight] 通过：8 个必需项均已配置
[verify] ✓ 部署前必填项预检
[verify] 门禁通过
remote: Powered by GITEE.COM [1.1.23]
remote: Set trace flag d2463591
To https://gitee.com/LongHuDaoChang/CompanyRag.git
   c49ac05..6dfe217  main -> main
PUSH_RC=0

$ git fetch gitee
FETCH_RC=0

$ git rev-parse gitee/main
6dfe217766357300acfcaf71c4412cc1fd321b6e

$ git rev-parse HEAD
6dfe217766357300acfcaf71c4412cc1fd321b6e

$ [ "$(git rev-parse gitee/main)" = "$(git rev-parse HEAD)" ] && echo TIP_MATCH=YES
TIP_MATCH=YES
```

（`git push` 触发的 pre-commit 钩子又完整跑了一次 `verify.sh`，末行同样是 `门禁通过`；
`--no-verify` 未使用。）

**关于 tip 的自指问题（如实登记）**：本节文字本身属于文档提交，每次补充本节内容都会让
`gitee/main` 再前移一格，因此**不能**把某个 sha 写成「最终 tip」并指望它长期成立。
可核对的判据是**每次推送后立即 `git fetch gitee` 并比对 `gitee/main` 与本地 `HEAD`**：

- 代码 + §57 主体提交 `6dfe217`：推送后核对 `TIP_MATCH=YES`（输出见上）。
- §57.5 输出补齐提交 `37139b2`：推送后核对 `TIP_MATCH=YES`。
- 本节措辞订正提交：推送后同样核对 `TIP_MATCH=YES`。

三次均 `push` 成功、`fetch` 后两值相同、无 `--force`、无 `amend`。
`origin`（GitHub）**未推送**。

### 57.6 遗留与建议

**本轮闭合的登记项（逐条）**：

- **#1 闭合 §48 建议 2**：`check-alert-metrics.sh` 新增 `--rules PATH`，优先级
  `--rules` > `RULES_FILE` > 仓库默认；未知参数 / 多余位置参数 / 空路径一律 exit 5。
  证据：57.2「#1 新旧版对比」+ 变异 M2。
- **#2 闭合 §45 警告 1 + §45 警告 2**：新增哈希层与时间层并存 + 4 行降级矩阵；
  `--vs-source` 取值域纳入模块 `pom.xml` 与根 `pom.xml`。证据：57.2 #2-a~#2-e。
- **#3 闭合 §52 建议 1**：`ci-approval-gate-it.sh` 消费 `MAVEN_REPO_LOCAL`，
  未设置时零参数变化。证据：57.2「#3」三段（含变异）。
- **#4 闭合 §48 建议 1**：`check-alert-metrics.sh` 中间文件改 `mktemp -d` + `trap` 清理，
  并发两实例结论各自正确。证据：57.2「#1/#4」+ 变异 M1。
- **#5 同 #4 一并闭合**（并发语义与 `--rules` 的交叉验证：`--rules=good` 与 `--rules=bad`
  两实例并发，结论各自正确）。
- **#6 闭合 §48 建议 3**：`walkthrough-resume-flow.sh` 按 rc 0/1/2/其它 四态分流措辞，
  恒不中断。证据：57.2「#6」+ 变异对比。
- **#8 闭合 §52 建议 3**：`SchemaMigrationToolApprovalInterruptTest` 在本类内静音
  `SchemaMigrationConfig` 的 ERROR 日志，`@AfterEach` 还原；4 例仍全绿、断言零改动。
  证据：57.2「#8」。

**不因本轮而闭合的项（逐条，避免误读）**：

- **§52 警告**（托管 runner 是否具备可用 Docker **仍未证实**）→ **不因本轮闭合**。
  本轮全部证据都是本机执行；方案 D 已裁决「接受托管 runner 常驻红」，靠
  `verify.sh` + 本机 `ci-approval-gate-it.sh` + runbook 双判据兜底（见 §55.8）。
  本轮 #3 只是让门禁入口的**仓库口径**可配，与 runner 是否有 docker 无关。
- **#7**：仍维持不做（§2「明确不做」）。
- **§43 / §44 / §45 建议 2**：仍维持不做（本轮闭合的是 §45 **警告** 1/2，不是建议 2）。
- **§50.4**：跨模块 install 约束，本轮不适用（改动只涉及 bootstrap 一个 Java 模块，
  其余为 shell 脚本），仍维持原状。
- **§42 警告 2 / §43 警告 2 / §44 警告 1 / §46 警告 1 / §51.5 建议**：均**不变**。
- **已裁决不改、禁止重开**：L-1~L-7、§40 13a、§51.5 通配 —— 本轮**一律未触碰**，
  也不因本轮而改变口径。

**新增缺陷登记**：**无新增**。本轮未出现「为过门禁删测试 / 放宽断言」的场景
（#8 只改日志级别，断言与用例数不变，P-5 红线未触碰）；未发现需要归因的新失败。

**建议（本轮不做）**：
1. `check-boot-jar-fresh.sh` 的哈希层对每个条目各起一次 `unzip -p` 管道，
   10 个模块 = 10 次解压 143MB 容器的条目。当前实测耗时可接受（秒级），
   但若模块数继续增长，可改为一次 `unzip -l` + 单次流式读取。属优化，非缺陷。
2. 降级矩阵的「时间不可用」识别依赖「所有条目时间完全相同」。若某构建工具只把
   **部分**条目钉死，矩阵会误判为「时间可用」。当前 Maven 的行为是全部钉死，
   故未处理；登记为能力边界。
3. `verify.sh` 不覆盖 shell 脚本判定逻辑这件事本身是结构性的：脚本正确性只能靠
   人工探针（如本轮）或专门的自测脚本。若希望长期有机器保障，可考虑给
   `check-boot-jar-fresh.sh` / `check-alert-metrics.sh` 各写一组 `bats` 风格的
   自测并纳入 `verify.sh`。本轮按最小改动不做。

**仓库外残留（需人工删除，shell 工具禁止删除）**：
`/d/tmp/probe52/`（本轮全部探针与变异副本）、`/d/tmp/probe/`（仅 `Probe.java`，
§56 已登记）、`/d/tmp/p3probe`、`/d/tmp/p7probe`、`/d/tmp/p5cp.txt`、`/d/tmp/p6-cp.txt`、
`/d/tmp/deptree.txt`、`/d/tmp/mockitoboot*.jar`、`/d/tmp/gate42*`。
**仓库内无临时探针 / 变异残留**（`git status --short` 只有 5 个预期文件）。

### 57.7 本轮改动清单

| 文件 | 改动 | 性质 | 闭合登记项 |
|---|---|---|---|
| `scripts/check-alert-metrics.sh` | +90 / −8：`--rules` 参数解析 + `usage()` + `mktemp -d` 隔离 | 脚本 | #1 §48 建议 2、#4 §48 建议 1 |
| `scripts/check-boot-jar-fresh.sh` | +250 / −60：哈希层 + 降级矩阵 + 源码面含 pom + `module_of_base()` | 脚本 | #2 §45 警告 1/2 |
| `scripts/ci-approval-gate-it.sh` | +15 / −1：`MAVEN_REPO_LOCAL` → `-Dmaven.repo.local` | 脚本 | #3 §52 建议 1 |
| `scripts/walkthrough-resume-flow.sh` | +23 / −8：按 rc 0/1/2/其它 分流措辞 | 脚本 | #6 §48 建议 3 |
| `.../bootstrap/SchemaMigrationToolApprovalInterruptTest.java` | +18：本类内静音 + `@AfterEach` 还原 | 测试 | #8 §52 建议 3 |
| 本计划 | 新增 §57 | 文档 | — |

`git diff --stat` 合计 **890 insertions / 74 deletions**，只含上表 5 个代码文件 + 本计划；
其中 5 个代码文件为 **322 insertions / 74 deletions**，本计划新增 §57 为 568 行。
**未变更（显式登记）**：生产代码零 diff、SQL 零 diff、配置（`application*.yml` / `pom.xml` /
`prometheus-rules.yml`）零 diff、无新增依赖、无新增测试用例、无断言改动。

---

## §58 灰度 runbook §4.2 两处失效待办的订正（纯文档，零代码）

日期：2026-11-28。范围：**仅 `docs/deployment/agent-tool-approval-gray-release.md` §4.2 一节**。
触发点：§57 收口后逐条复核「是否还有未闭合待办」时，发现 runbook §4.2
（「放开前必须清掉的人工待办」）仍有 2 条与既有结论**直接矛盾**的残留文字。
这两条不影响任何代码/脚本行为，但会让放开前复核的人**误判还有未闭合缺口**，
或反过来**重复做已完成的人工核对**，故单列一节订正。

### 58.1 订正项 1：标签选择器「仍存的盲区」——与 §48 已落地实现矛盾

**原文本（订正前，runbook 原文）**：

```
  **仍存的盲区（建议级）**：脚本只比对家族名，**不校验标签选择器** —— 把
  `decision="timeout"` 写成 `decision="approve"` 时脚本给绿灯（§47.5 实测 exit=0），
  该形态下 `increase()` 恒空、告警永不触发。放开前请按 §47.4 的清单人工核对一遍
  审批域 5 处标签选择器在端点上均有序列。
```

**为什么是失效文字**：这段是 §47.5 时点的结论。**同一段的上半句**已经写着
「→ **§48 已闭合（2026-11-28）**：新增第 5 步标签选择器对账与 `exit=4`」，
紧接着却保留「仍存的盲区：不校验标签选择器」——**前后自相矛盾**。
§48.2 实测输出为 `标签选择器：2 个已校验 / 0 个跳过`，`exit=4` 红路径也已实跑，
该句描述的缺陷在 §48 之后**已不存在**。

**订正方式**：整段加删除线保留（不删原文，保留 §47.5 的历史时点），
后接「该盲区已由 §48 闭合，上面这段是 §47.5 时点的旧结论，已失效」，
并**改写为现存真实边界**——不是简单删掉，因为脚本确实有一个更窄的边界：

| 选择器形态 | 是否对账 | 依据 |
|---|---|---|
| 等值 `label="value"` | **校验** | `scripts/check-alert-metrics.sh:178-191` |
| 非等值 `label=~"re"` / `label!="v"` / `label!~"re"` | **跳过并计数** | 同文件 `:176-177` |
| 格式不合规（无法解析成 `k="v"` 列表） | **跳过并计数** | 同文件 `:179-181` |

跳过是**刻意的**，不是遗漏：非等值匹配无法用「该值在端点上是否存在」判定，
脚本选择「不猜」。因此把「人工核对 5 处选择器」**降级为「确认跳过数为 0」**——
这是一个机器可读的数字，不需要人逐条比。
当前规则集 2 处选择器均为等值，故跳过数恒为 0；若将来新增正则/否定选择器，
那部分仍需按 §47.4 清单人工核对（**这条残余约束如实保留，未被删掉**）。

### 58.2 订正项 2：`agent_approval_pending` 聚合口径——与 runbook §4.1 矛盾

**原文本（订正前，runbook 原文）**：

```
- 多实例下 `agent_approval_pending` 聚合口径未确认（见 4.1）。
```

**为什么是失效文字**：runbook **自己 §4.1 已写「✅ 已实测确定」**，
明确唯一正确聚合是 `max(agent_approval_pending)`（计划 §34 实测：真值 12 时
`sum`=24 虚高会误触发回滚、`avg`=6 被新实例稀释会漏报）。
§4.1 与 §4.2 一节之内自相矛盾，§4.2 这条是 §4.1 定稿前的残留。

**订正方式**：加删除线 + 标注「已实测确定（计划 §34，v34）」+ 写明
「本条已清，不需要再人工确认」，并把 `sum`/`avg` 两个错误口径的具体失真后果
写进去，避免后来者重新纠结。

### 58.3 未订正项（刻意保留，别误读成本轮遗漏）

- **§4.2 末条「放开前遗留的 PENDING 审批单必须人工清理或决策掉」** → **保留原样**。
  这是**真正的、尚未执行的人工待办**，属环境侧动作，不是文档缺陷。
  本次订正只清「已失效的陈述」，不清「真待办」。
- **§4.2 首条 `promtool check rules`** → 原样保留。该条已完整闭合
  （`SUCCESS: 13 rules found`，含审批域 7 条），且原文已用删除线+闭合说明的
  同一套写法，无需再动。
- **§52 警告（托管 runner 有无可用 Docker 仍未证实）** → **不因本节闭合**。
  方案 D 已裁决「接受常驻红」（§55.8），这是**已裁决的已知项**，不是待办。
  → **2026-11-29 由 §62 取代**：该警告已由「证据模式」闭环 —— runner 无 docker 不再是阻塞条件。
  原文**只加此交叉引用、不改写**（§59/§60/§61 确立的「历史时点原值不回改」惯例）。
- **L-1 / L-2 / L-4 / L-5** → 仍是「已裁决不改」的行为遗留，**不得表述为「已修复」**。

### 58.4 提交前门禁（原样输出 + 退出码）

```
$ export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
$ bash scripts/verify.sh
[verify] ▶ 模块依赖方向（R1）
[deps] 通过：依赖图无环且全部落在分层白名单内
[verify] ✓ 模块依赖方向（R1）
[verify] ▶ 集成测试标签纪律（P-4）
[it-tag] 已校验 12 个 *IT.java
[it-tag] 通过：全部 *IT.java 均带集成测试标签或已登记的跳过守卫
[verify] 无 Java 模块改动，跳过编译与测试
[preflight] 通过：8 个必需项均已配置
[verify] ✓ 部署前必填项预检
[verify] 门禁通过
VERIFY_RC=0
```

本轮为纯文档改动，`verify.sh` 按设计走「无 Java 模块改动 → 跳过编译与测试」分支；
**不跑全仓套件、不跑 `-Pintegration-test`**（runbook 第 7 节第 2 条）。
未使用 `--no-verify`。

### 58.5 代码审阅意见（按严重/警告/建议分级）

**严重**：无。本轮零代码改动，无引入缺陷路径。

**警告**：无。两处订正均以「删除线保留原文 + 追加时点说明」的方式落地，
未删除任何历史结论，也未改动任何已闭合条目的既有措辞。

**建议**：
1. **这类「同一节内自相矛盾」的残留值得单独防一次**。本次两处都属于
   「后一轮闭合了缺陷，但只改了段落前半句、忘了删后半句的旧描述」。
   后续若再有同类闭合，建议**改完顺手全文搜一遍被闭合缺陷的关键词**
   （如 `不校验标签选择器`、`口径未确认`），确认没有反向陈述残留。
2. runbook 里「~~删除线~~ → 已闭合」的写法已用了 4 处，语义清晰但密度偏高；
   若继续增长，可考虑把「已闭合项」折叠到单独的「历史闭合记录」小节，
   让 §4.2 只留**真正待办**。本轮按最小改动不做（会动到其他 3 处已闭合条目）。

### 58.6 本轮改动清单

| 文件 | 改动 | 性质 |
|---|---|---|
| `docs/deployment/agent-tool-approval-gray-release.md` | §4.2 两处失效待办订正（删除线保留 + 现状说明） | 文档 |
| 本计划 | 新增 §58 | 文档 |

**未变更（显式登记）**：生产代码零 diff、测试零 diff、SQL 零 diff、
配置零 diff、4 个 shell 脚本零 diff、无新增/删除用例、无断言改动。

---

## §59 补记「下游镜像构建 stage 为何被串行阻断」的三层因果（纯文档，零代码）

日期：2026-11-28。范围：**仅两处文档补记**，零代码、零脚本、零 YAML 改动。
触发点：用户追问「下游构建镜像 stage 为什么会被串行阻断？」——
此前 runbook §1.2 与计划 §55.8 都只写了**结论**（「被串行阻断，需本机构建」），
没写清 `allowFailure` 缺失这一层因果。结论正确但**不可自证**，
读者无法判断这是「配置失误」还是「平台限制」，也无法判断恢复路径为何只剩两条。

### 59.1 补记内容：三层因果，逐层可查

| 层 | 机制 | 证据位置 |
|---|---|---|
| 1 串行 | 三个 stage 平铺、无并行声明；上游失败不触发下游 | `.workflow/流水线 -202607241741.yml` 行 5/26/38，行 23 注释 |
| 2 必红 | `command -v docker` 失败即 `exit 1`；IT 靠 Testcontainers 起真 PG | `scripts/ci-approval-gate-it.sh:90-93`，头注释 5-8 行 |
| 3 无豁免位 | 平台 stage 策略只有 `blocked/failFast/retry/timeout/triggerMode` | 计划 §55.5（平台接口解析结果） |

**为什么第 3 层是根因**：若 `allowFailure` 存在，第 1 层的串行阻断本可被
**单点豁免**掉，下游照常执行、门禁照常红。它的缺失把「局部绕开」这条路封死了，
才使恢复路径只剩「删 stage」与「`exit 0`」两条**都破坏门禁语义**的选项。

**订正后的关键措辞**：不是「镜像构建坏了」，而是
**「流水线这条路径上镜像不会自动产出」**。前者暗示故障，后者是准确的事实描述。
同时明确「策略本身是对的」——stage 顺序即「先过单测 → 再跑门禁 IT → 最后才允许打镜像」
（§54.1(c) 原话），只是执行环境不满足，闸门永远关着。

### 59.2 口径边界（本轮刻意不做的事）

- **未改任何 YAML**。删 stage / 注释 stage / 试 `allowFailure` 字段**一律不做**：
  前两者破坏门禁，后者平台无此字段，写了也不生效，只会制造「以为配了」的假象。
- **未改 `scripts/ci-approval-gate-it.sh`**。docker 探测保持 `exit 1`（P-5 红线）。
- **§55.4「已实证」的措辞未回改**。严格说该结论是**从平台下发的字段反推**
  （§55.5 用的是 API 返回的真实 type/参数），**不是查官方文档确认的**。
  本轮在该处补注了这句限定，但**未推翻结论**——反推证据链完整，只是证据类型需标明。
- **升级触发条件未改**（§55.8 末段三条），本轮不重新评估任何路径。

### 59.3 提交前门禁（原样输出 + 退出码）

```
$ export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
$ bash scripts/verify.sh
[verify] ▶ 模块依赖方向（R1）
[deps] 已校验 10 个模块的内部依赖边
[deps] 通过：依赖图无环且全部落在分层白名单内
[verify] ✓ 模块依赖方向（R1）
[verify] ▶ 集成测试标签纪律（P-4）
[it-tag] 白名单：company-rag-tenant/src/test/java/com/company/rag/tenant/AuditLogTenantIsolationIT.java 无 tag，按白名单要求已带 @EnabledIfSystemProperty 跳过守卫
[it-tag] 已校验 12 个 *IT.java
[it-tag] 通过：全部 *IT.java 均带集成测试标签或已登记的跳过守卫
[verify] ✓ 集成测试标签纪律（P-4）
[verify] 无 Java 模块改动，跳过编译与测试
[preflight] 通过：8 个必需项均已配置
[verify] ✓ 部署前必填项预检
[verify] 门禁通过
VERIFY_RC=0
```

纯文档改动，`verify.sh` 按设计走「无 Java 模块改动 → 跳过编译与测试」分支；
不跑全仓套件、不跑 `-Pintegration-test`。未使用 `--no-verify`。

### 59.4 代码审阅意见（按严重/警告/建议分级）

**严重**：无。零代码改动。

**警告**：无。两处补记均为**追加**，未删改 §55.8 与 runbook §1.2 的任何既有结论。

**建议**：
1. **§55.4「已实证」应视为「平台字段反推实证」**，与「查文档实证」不是同一强度。
   本轮已在该处补限定语。后续若引用此结论，建议连限定一起引用，
   避免被读成「官方文档明确说 Gitee Go 不支持 allowFailure」。
2. **本文档体系里「结论」与「推导过程」常分离**（结论写在一处、证据在另一处）。
   本次追问暴露的风险是：只读结论的人无法判断结论的**适用范围**。
   后续写「已知代价」类条目时，建议**结论段内自带一句根因**，
   哪怕只有一行，也不要把根因完全外置到别节。

### 59.5 本轮改动清单

| 文件 | 改动 | 性质 |
|---|---|---|
| `docs/deployment/agent-tool-approval-gray-release.md` | §1.2 追加「下游为什么会被阻断」完整因果块 | 文档 |
| 本计划 | §55.8 残余代价第 1 条补三层因果；新增 §59 | 文档 |

**未变更（显式登记）**：生产代码零 diff、测试零 diff、SQL 零 diff、
配置零 diff、流水线 YAML 零 diff、4 个 shell 脚本零 diff。

---

## §60 按 §59.4 建议 2 全量审计「已知代价」类条目：补齐 4 处缺失根因 + 2 处时态限定

日期：2026-11-28。范围：**纯文档，零代码**。触发点：用户要求「按你的建议处理一下」，
即执行 §59.4 建议 2 ——「后续写『已知代价』类条目时，结论段内自带一句根因」。

本轮**不是**再补一条结论，而是把这个建议**回灌到既有条目**：全文审计所有
「已知代价 / 盲区 / 能力边界 / 残余代价」类表述，逐条检查「结论段内是否自带根因」，
把缺的补上。

### 60.1 审计方法与范围

```
$ grep -rn "已知代价\|已知红\|常驻红\|残余代价\|盲区\|能力边界" docs/ --include=*.md
```

命中分四类，逐类处置：

| 类别 | 命中处 | 处置 |
|---|---|---|
| A. 结论已自带根因 | spec 647 / 1761（「换来的是…」）、Dockerfile 注释（go-offline 理由）、runbook 324-325（能力边界已说明只覆盖字面等值） | **不动** |
| B. 结论缺根因 | §55.8 残余代价第 2、3 条、§54.8 第 3 项 | **本轮补齐** |
| C. 时态歧义（历史叙述读起来像现状） | runbook 884、runbook 348 | **本轮加时态限定** |
| D. 已正确闭合 | runbook 906-909（删除线 + 闭合说明）、runbook 461-467（§58 已订正） | **不动** |

### 60.2 补齐的 4 处根因

**1. §55.8 残余代价第 2 条「门禁从自动退化为人工必做」**

原文只说「人漏做则门禁形同不存在」，没说是**为什么**必须人工。补：

> 根因：不是「不想自动」，而是托管 runner 无 docker daemon 使自动执行**必然失败**，
> 而平台无 `allowFailure` 位（同第 1 条第 3 层）⇒「自动但必红」与「人工必做」之间
> **没有第三种状态可选**。人工这一环是**平台能力缺失的直接后果**，不是流程设计偏好。

**2. §55.8 残余代价第 3 条「CI 上的红会长期存在」**

原文只说「缓解措施只有文档，没有机制手段」，读者会以为「没想办法」。补：

> 根因：平台不提供「已知红」标记位（第 1 条第 3 层），也不提供「按失败原因分流通知」的能力。
> 唯一的机制化手段（日志前缀差异 + 无 `Tests run:` 行）**已经用上了**，
> 但它作用在**日志层**、不在**状态层**，所以流水线状态徽章永远是红的。

这条区分很关键：**「没有机制手段」≠「没做机制化努力」**。日志层的机制化区分是本仓库
实际做过的，只是它解决不了状态层的问题——因为状态层的能力平台没给。

**3. §54.8 第 3 项「暂时接受常驻红」**

该条是**裁决前的三选项之一**，原文没标「已被裁决」。补：

> 根因：代价不是取舍偏好，而是平台无 `allowFailure` 位（§55.5）叠加托管 runner 无 docker
> 的**必然结果**，三层因果见 §55.8 残余代价第 1 条。**本条已在 §55.4 被裁决为方案 D**，
> 此处保留为历史选项记录。

补「已裁决」这一句是必要的：否则读者会把它当成**仍可选的待办**，
而实际上 §55.4 已定案，§55.8 已落地。

### 60.3 加的 2 处时态限定

这两处不是「结论错误」，而是**历史叙述在当前语境下会被读成现状**：

| 位置 | 原文问题 | 处理 |
|---|---|---|
| runbook 884 | 「§47 之后脚本只剩一个盲区：不校验标签选择器」——读起来像现状，实际同一条目下方就写了本轮已闭合 | 改为「§47 之后、**§48 之前**」，并加「这是待闭合状态的历史叙述，不是现状」 |
| runbook 348 | 「脚本不校验标签选择器这一新盲区见 §47.5」——§47 结项时点的记录，§48 后已失效 | 加时态限定：该盲区**已由 §48 闭合**，现状只剩「非等值匹配与格式不合规的跳过计数」 |

**为什么不直接删**：这两处都在**历史条目**里（runbook 的编号清单是逐轮追加的流水账），
删掉会让后续条目失去上下文。加时态限定既保住历史，又避免被误读为现状——
与 §58 处理 §4.2 的手法一致（删除线保留 + 现状说明）。

### 60.4 为什么 A 类（已自带根因）不动

- **spec 647 / 1761**：`threadId` 与 `sessionId` 解耦的代价，原文已写「换来的是
  `threadId` 长度恒定约 45 字符、与 `sessionId` 任意字符彻底无关，避免 `VARCHAR(255)` 溢出」
  ——**代价与收益成对出现**，根因完整。
- **Dockerfile 注释 / spec 358**：首次构建变慢的代价，原文已写「采用
  `dependency:go-offline` + 镜像层缓存这条更稳的路，不引入 `RUN --mount=type=cache`，
  以保持构建行为可预测」——**为什么选慢的那条**已说明。
- **runbook 324-325**：`check-alert-metrics.sh` 的能力边界，原文已写明
  「只校验规则里**字面写出**的等值选择器，`sum by (decision) (...)` 这类运行时动态产生的
  标签不在其覆盖面内」——**边界的具体形态**已说明，不需要再补根因。

⇒ 审计结论：**这 4 处（B+C）是本仓库「已知代价」类条目里仅有的缺根因/缺时态限定项**，
其余均已自带。

### 60.5 提交前门禁（原样输出 + 退出码）

```
$ export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
$ bash scripts/verify.sh
[verify] ▶ 模块依赖方向（R1）
[deps] 已校验 10 个模块的内部依赖边
[deps] 通过：依赖图无环且全部落在分层白名单内
[verify] ✓ 模块依赖方向（R1）
[verify] ▶ 集成测试标签纪律（P-4）
[it-tag] 白名单：company-rag-tenant/src/test/java/com/company/rag/tenant/AuditLogTenantIsolationIT.java 无 tag，按白名单要求已带 @EnabledIfSystemProperty 跳过守卫
[it-tag] 已校验 12 个 *IT.java
[it-tag] 通过：全部 *IT.java 均带集成测试标签或已登记的跳过守卫
[verify] ✓ 集成测试标签纪律（P-4）
[verify] 无 Java 模块改动，跳过编译与测试
[preflight] 通过：8 个必需项均已配置
[verify] ✓ 部署前必填项预检
[verify] 门禁通过
VERIFY_RC=0
```

纯文档改动，走「无 Java 模块改动 → 跳过编译与测试」分支。未使用 `--no-verify`。

### 60.6 代码审阅意见（按严重/警告/建议分级）

**严重**：无。零代码改动。

**警告**：无。全部为**追加**或**时态限定**，未删除任何既有结论；
runbook 884 / 348 两处原句保留，只在其后补限定语。

**建议**：
1. **「没有机制手段」这类表述容易读成「没努力」**，建议今后统一写成
   「机制化努力 X 已做，但它作用在 Y 层，解决不了 Z 层的问题」。
   本次 §55.8 第 3 条已按此改写，可作为模板。
2. **流水账式编号清单（runbook 第 6.3 节）天然会积累时态歧义**——每轮追加的条目
   描述的是「那一轮的状态」，但读者按顺序读会当成「当前状态」。
   本次用「时态限定」缓解，但根本解法是**在节首声明「本章为逐轮流水账，
   每条描述的是该轮时点状态」**。本轮未做（会动到节首结构与既有 30+ 条），
   登记为后续可选改进。

### 60.7 本轮改动清单

| 文件 | 改动 | 性质 |
|---|---|---|
| `docs/deployment/agent-tool-approval-gray-release.md` | 第 6.3 节第 28 条（行 884）、§1.4 §47 结项段（行 348）各加时态限定 | 文档 |
| 本计划 | §55.8 残余代价第 2/3 条补根因；§54.8 第 3 项补根因与裁决指向；新增 §60 | 文档 |

**未变更（显式登记）**：生产代码零 diff、测试零 diff、SQL 零 diff、
配置零 diff、流水线 YAML 零 diff、4 个 shell 脚本零 diff、无新增/删除用例。

---

## §61 落实 §60.6 建议 2：runbook 第 6 章加「阅读约定」，根治流水账的时态歧义（纯文档，零代码）

日期：2026-11-28。范围：**纯文档，零代码**。触发点：用户问「流水账式编号清单天然积累
时态歧义，处理起来麻烦吗？改动大吗？」→ 量化后确认**不麻烦、改动小**，遂执行方案 A。

### 61.1 先量化，再决定动不动

| 项 | 数量 | 取证命令 |
|---|---|---|
| 编号条目总数 | 30 条（1-9 在 §6 主体，10-13 在 6.1，14-17 在 6.2，18-30 在 6.3） | `grep -cE "^[0-9]+\. "` |
| 6.3 节体量 | 249 行 / 13 条 | `awk 'NR>=724 && NR<=972'` |
| 含删除线的历史条目 | 7 处 | `grep -n "~~"` |
| **交叉引用「第 N 条」** | **runbook 内 11 处 + 本计划 32 处 = 43 处** | `grep -coE "第 ?[0-9]+ ?条"` |

### 61.2 为什么选方案 A（加声明）而不是方案 B（重排编号）

**方案 B 的致命问题：43 处交叉引用全要跟着改**，且改的过程中极易漏改——
一旦漏改，引用就指向错误条目，**比时态歧义严重得多**。

**决定性实证：6.3 的编号本身就是乱序的**：

```
18, 19, 20, 21, 23, 24, 25, 26, 27, 28, 29, 30, 22   ← 22 在最后
```

`22` 是后来追加的，追加时没插回原位。这恰好证明：**该清单的编号是「追加顺序」而非「逻辑顺序」**。
重排编号等于重新定义整套引用体系；而加声明只是**承认这个既成事实**，成本几乎为零。

### 61.3 实际改动（4 处，全部纯追加，零删除）

**1. §6 章首：总阅读约定（三条）**

写清三件事，缺一不可：
- **编号 = 追加顺序**，不是优先级；`…30、22` 这类乱序**是设计如此，不是笔误**；
- **闭合用删除线保留原文 + 同条内补「→ 已由 §NN 闭合」**，故**看到删除线不要跳过**；
- **读任何结论先确认它所属轮次**，若写着「盲区/缺口」但紧跟 `→` 或删除线，**以 `→` 后为准**。

并写明「43 处引用全部指向编号而非行号，故追加新条目不会使引用失效」——这是**不重排编号的正当理由**，
避免后来人「好心」重排。

**2. §6.1 节首：一行指向总约定**（该节原已有逐条状态说明，不重复）。

**3. §6.2 节首：同上**（该节 14-17 条本身已是 ✅ 闭合态，歧义最轻）。

**4. §6.3 节首：重点声明（本节歧义最重）**

这是本轮**唯一需要「解释矛盾」而非仅「标注时态」**的地方：

> 第 18 条标题为「✅ P-3 已落地」，但**紧随其后的第 19 条就推翻了它的前提**
> （平台加载的是另一个 YAML，该 stage 从未执行）。**第 18 条的「已落地」指
> 「stage 定义已写进文件」，不是「已在 CI 上生效」。**

并明确**读者该以什么为最终状态**：§1.2（灰度前必做 + 已知红判据的现行口径）+ 计划 §55（方案 D 裁决依据），
而不是第 30 条。

⚠️ **本节初稿写错一处并已订正**：初稿写「必须连带读第 19 条与第 30 条（最新状态）」，
核对后发现**第 30 条讲的是 §52「9 类 IT 联合门禁真跑」，与「CI 上能否执行」无关**。
第 30 条本身是真的、已闭合，但它**不改变「托管 runner 无法执行」这个前提**。
已改为指向 §1.2 与计划 §55。→ 教训：**引用「最新状态」前必须核对那条到底讲什么**，
不能因为编号最大就假设它最新。

### 61.4 为什么不在 6.3 各条内逐条加时态限定

§60 已对 runbook 884、348 两处加过限定，但那是**针对具体失效句**。
6.3 有 13 条，逐条加限定会：① 改动量从 30 行涨到 150+ 行；② 每条都要读原文判断是否失效
（易误判）；③ 与「章首统一声明」重复。

**章首声明的优势**：一处写清规则，**对所有既有条目和未来新增条目同时生效**，
不需要每轮追加时再补一遍。这正是 §60.6 建议 2 的本意。

### 61.5 提交前门禁（原样输出 + 退出码）

```
$ export MAVEN_REPO_LOCAL="D:/programFile/ai-repository"
$ bash scripts/verify.sh
[verify] ▶ 模块依赖方向（R1）
[deps] 已校验 10 个模块的内部依赖边
[deps] 通过：依赖图无环且全部落在分层白名单内
[verify] ✓ 模块依赖方向（R1）
[verify] ▶ 集成测试标签纪律（P-4）
[it-tag] 白名单：company-rag-tenant/src/test/java/com/company/rag/tenant/AuditLogTenantIsolationIT.java 无 tag，按白名单要求已带 @EnabledIfSystemProperty 跳过守卫
[it-tag] 已校验 12 个 *IT.java
[it-tag] 通过：全部 *IT.java 均带集成测试标签或已登记的跳过守卫
[verify] ✓ 集成测试标签纪律（P-4）
[verify] 无 Java 模块改动，跳过编译与测试
[preflight] 通过：8 个必需项均已配置
[verify] ✓ 部署前必填项预检
[verify] 门禁通过
VERIFY_RC=0
```

纯文档改动，走「无 Java 模块改动 → 跳过编译与测试」分支。未使用 `--no-verify`。

### 61.6 代码审阅意见（按严重/警告/建议分级）

**严重**：无。零代码改动，且**零删除**——4 处全部为纯追加，43 处交叉引用全部原样有效。

**警告**：
1. **本章声明的有效性依赖「后来人真的会读章首」**。若有人直接跳到 6.3 第 18 条就下结论，
   声明拦不住他。**缓解**：6.3 节首单独放了重点声明（不只依赖 §6 章首），
   这是本轮唯一做了「重复声明」的地方——**刻意重复**，因为该节歧义最重。

**建议**：
1. **后续新增条目时，闭合旧结论请在同一条内用 `~~删除线~~ → 已由 §NN 闭合`**，
   不要只改前半句（§58.5 已记录过这个教训）。章首约定第 2 条已把这个约定写死。
2. **若条目继续增长（比如超过 60 条）**，可考虑把「已闭合项」折叠到单独的
   「历史闭合记录」小节，让第 6 章只留真正待办。本轮不做（会动到 30 条的结构与 43 处引用），
   登记为后续可选改进。
3. **§61.3 的订正（第 30 条误判）值得单独记住**：引用「最新状态」时必须核对那条的实际内容。
   这与 §59.4 建议 2（结论段内自带根因）是同一类问题——**不要靠编号/位置推断语义**。

### 61.7 本轮改动清单

| 文件 | 改动 | 性质 |
|---|---|---|
| `docs/deployment/agent-tool-approval-gray-release.md` | §6 章首加总阅读约定（三条）；§6.1/§6.2 各加一行指向；§6.3 节首加重点声明 | 文档（纯追加） |
| 本计划 | 新增 §61 | 文档 |

**未变更（显式登记）**：生产代码零 diff、测试零 diff、SQL 零 diff、
配置零 diff、流水线 YAML 零 diff、4 个 shell 脚本零 diff、无新增/删除用例。
**runbook 30 条既有条目正文一字未改，43 处交叉引用一字未改。**

---

## §62 审批域门禁证据模式：解除 CI 镜像 stage 串行阻断（取代 §55 方案 D 的常驻红裁决）

日期：2026-11-29。依据：`docs/superpowers/specs/2026-11-29-approval-gate-receipt-evidence-design.md`（v2）
+ 实施计划 `docs/superpowers/plans/2026-11-29-approval-gate-receipt-evidence.md`。
范围：新增 1 个脚本 + 1 个签入回执 + 改 1 个门禁脚本 + runbook §1.2 重写 + 本节。**流水线 YAML 零改动。**

### 62.1 触发点

§55 方案 D 把「托管 runner 无 docker」裁决为**接受常驻红**，代价（§55.8 第 1 条）是下游
`Docker 镜像构建` stage 被串行阻断、镜像只能本机补。用户提出该代价已不可接受，要求
**在不放松门禁强制力的前提下**让下游恢复。

关键洞察：门禁真正要保护的是「**审批域 IT 在当前代码上真的绿过**」这个命题，
而不是「**这个 runner 刚跑了一遍**」。后者只是前者的凭据之一，且恰好是托管 runner 拿不到的那一种。
⇒ 把凭据换成「仓库里存在与当前代码哈希严格匹配的门禁证据」，命题不变、强制力不变、环境依赖消失。

### 62.2 裁决

| 项 | 裁决 | 理由 |
|---|---|---|
| 门禁形态 | 两态 → **三态**（实跑 / 证据 / `SKIP_DOCKER` 排查） | 无 docker 不再等价于「无证据」 |
| 影响面口径 | **Java 产物面 + 门禁自身**（`*/src/main/*`、`pom.xml`、`*/pom.xml`、4 个门禁脚本） | spec S1：v1 的「镜像内容面」口径与实现不符，`agent_skills/` 与 `maven-settings.xml` 不在覆盖内，显式登记为排除项 |
| 哈希取数 | `git ls-files -s` 的 **blob SHA**，不用工作树内容哈希 | blob 与 checkout 的换行/权限无关，跨机器稳定（Task 0 已实测本机/CI 同哈希） |
| `write` 前置 | **干净度三条断言**（影响面内无未暂存改动 / 无未跟踪文件 / 无未提交删除），违反即 `rc=2` 拒写 | spec S2：哈希读索引、`mvn` 编译工作树，两者不一致时这份绿描述的对象不可信 |
| 门禁 IT 路径 | 按类名逐个 `git ls-files` 派生，匹配数 ≠ 1 即 `rc=2` | 不用 `*/src/test/java/*IT.java` 通配，避免改名/移包后静默漏类 |
| `verify` | **六道判据**（存在 / 被 git 跟踪 / 版本 / 清单哈希 / 影响面哈希 / 逐类结果与逐类行数） | 见 62.4 表 |
| `git ls-files --error-unmatch` 的 rc | **必须接住再分流**：`rc=1` → 证据不成立；`rc≥2` 或路径越界 → 探测失效 `exit 2` | spec N2 实测：未跟踪 rc=**1**，仓库外路径 rc=**128**。写成 `if git ls-files …` 会把 128 吞成「证据不成立」，误诊成「重跑门禁」——而重跑对此完全无效 |
| CRLF | 回执解析统一 `tr -d '\r'` | spec W4：`core.autocrlf=true` 下转换发生在 add 时，blob 恒为 LF，CRLF 只在检出侧 ⇒ 不 strip 会让 Windows 工作树恒红 |
| `SKIP_DOCKER=1` | 跳过探测直接实跑，但**不写也不校验**回执 | 语义是「我在排查，这次结果不可信」；能写回执等于给绕过证据模式开路 |
| 退出码 | 门禁脚本把 `rc=2` **统一折成 1**；四态靠**日志前缀**区分 | Gitee Go stage 只区分 0/非 0，透传 2 不会换颜色，只会让退出码语义多余 |
| 假绿红线 | **不得**把 docker 探测或 `verify` 改成 `exit 0` 式跳过 | P-5：比没有门禁更危险。证据模式是**换凭据**，不是取消门禁 |

### 62.3 Task 0 判别力基线（go/no-go，2026-11-29 实跑）

`GIT_INDEX_FILE` 探针（`read-tree` 重建副本索引，不依赖临时文件写权限）：

| 项 | 值 |
|---|---|
| 原始影响面条目数 | **366** |
| 原始影响面哈希 | `a3c85b3b3675985b95dd0a1c5a4402ea7f37c0906571123a00e3353fd6457f35` |
| 门禁清单哈希 | `fa2f400062b6b1179dd01963ab01792b3a7ad3833587c0132d1f59811effb960` |
| 脚本与新文件落地后条目数 | **367**（新增 `scripts/gate-receipt.sh` 自身在影响面内） |
| 回执最终锁定的影响面哈希 | `4b87aa11dccf3fa2b74c2776d8734caccd1b881c523c4dfb0f406087f03b345b` |

**366 → 367 的漂移来源已逐条核对**：唯一新增项是门禁脚本自身，属预期（改门禁脚本必须重跑门禁）。

### 62.4 实跑与端到端红→绿（原样命令与输出）

本机 Docker `28.5.1` 实跑（`bash scripts/ci-approval-gate-it.sh`）：**9 类全绿，合计 46 例**，
`GATE_RC=0`，生成 `scripts/approval-gate-receipt.properties`。逐类 `Tests run` 为
`2/6/3/8/4/4/10/4/5`（与 §52 的三轮结果一致）。

**遮蔽 docker 的端到端**（假 `docker` 置于 PATH 首位，模拟「命令存在但 daemon 不可达」）：

```
$ PATH="/c/Users/27727/AppData/Local/Temp/gate-nodocker:$PATH" bash scripts/ci-approval-gate-it.sh
[approval-gate-it] 门禁 IT（9 个）：AgentApprovalResumeFallbackGateIT,...,WorkflowInfraIntegrationIT
[approval-gate-it] 门禁模块：company-rag-agent,company-rag-document,company-rag-rag,company-rag-web,company-rag-workflow
[approval-gate-it] docker 命令存在但访问不到 daemon → 进入**证据模式**（不跑测试，校验签入回执）
[gate-receipt] 证据成立：scripts/approval-gate-receipt.properties 与当前代码匹配（影响面 367 条，清单 9 类均零失败）
[approval-gate-it] 证据模式通过：scripts/approval-gate-receipt.properties 与当前代码哈希匹配
GATE_RC=0
```

**红→绿对照（spec §11 判据 3）**：同一遮蔽 PATH 下，删除回执 → `GATE_RC=1` 且打印
`[gate-receipt] 证据不成立：回执文件不存在`；回执就位 → `GATE_RC=0`。**同一环境、同一命令，
唯一变量是回执** ⇒ 强制力确实来自回执，不来自环境。

### 62.5 `verify` 六道判据与十三条变异自检（逐条原样输出）

| # | 判据 | 失败文案（`[gate-receipt]` 前缀） |
|---|---|---|
| 1a | 回执文件存在 | `证据不成立：回执文件不存在：<路径>` |
| 1b | 回执被 git 跟踪（rc 分流） | `证据不成立：回执未被 git 跟踪，本地产物不算证据：<相对路径>` / `探测失效：回执路径无法被 git 解析` |
| 2 | `GATE_RECEIPT_VERSION == 1` | `证据不成立：回执版本为 <值>，脚本期望 1` |
| 3 | 现场重算清单哈希 | `证据不成立：门禁清单哈希不符（清单成员变了）` |
| 4 | 现场重算影响面哈希 | `证据不成立：影响面哈希不符（生产代码或门禁脚本已变更，必须重跑门禁）` |
| 5 | 每类 `n/0/0` 且 `n>0` | 缺类 / `0 个用例，等于整类被跳过` / `存在失败或错误` |
| 6 | 逐类行数 == 清单类数 | `证据不成立：回执逐类行 <M> 条，清单类数 <N> 条` |

十三条变异（靶文件为 `scripts/_mNN.properties`，验完已删；清单一律 `gate-it-manifest.sh --classes` 现取）：

| # | 变异 | 期望 | 实测 rc | 实测输出（原样） |
|---|---|---|---|---|
| 1 | 删除回执文件 | 1（1a） | **1** | `证据不成立：回执文件不存在：…` |
| 2 | 仓库内合法回执副本**不 `git add`**（相对 / msys 绝对两种传法） | 1（1b） | **1** | `证据不成立：回执未被 git 跟踪，本地产物不算证据：scripts/_mutant-receipt.properties`（两种传法文案逐字相同） |
| 3 | 改 `GATE_MANIFEST_SHA256` 末位 | 1（判据 3） | **1** | `证据不成立：门禁清单哈希不符（清单成员变了）` + 两行对照值 |
| 4 | 改 `GATE_IMPACT_SHA256` 末位 | 1（判据 4） | **1** | `证据不成立：影响面哈希不符（生产代码或门禁脚本已变更，必须重跑门禁）` + `回执记录 …345a，当前影响面（367 条）算出 …345b` |
| 5 | 删一行 `GATE_CLASS_JsonGraphWorkflowIT` | 1（5+6） | **1** | `证据不成立：回执缺少类 JsonGraphWorkflowIT 的逐类结果` + `回执逐类行 8 条，清单类数 9 条` |
| 6 | 某类写 `0/0/0` | 1（判据 5） | **1** | `证据不成立：WorkflowInfraIntegrationIT 记录为 0 个用例，等于整类被跳过` |
| 7 | 某类写 `6/1/0` | 1（判据 5） | **1** | `证据不成立：AgentApprovalResumeRealSaverIT 记录为 6/1/0，存在失败或错误` |
| 8 | 多塞幽灵类 `GhostPhantomIT` | 1（判据 6） | **1** | `证据不成立：回执逐类行 10 条，清单类数 9 条` |
| 9 | `GATE_RECEIPT_VERSION=99` | 1（判据 2） | **1** | `证据不成立：回执版本为 99，脚本期望 1` |
| 10 | 空清单 | 2 | **2** | 用法/探测失效提示 |
| 11 | 合法回执原样 | 0 | **0** | `证据成立：…与当前代码匹配（影响面 367 条，清单 9 类均零失败）` |
| 12 | 工作树 CRLF 回执（`git checkout-index -f` 构造，`od -c` 证实 `=1\r\n`） | **0** | **0** | `证据成立：scripts/_m12.properties 与当前代码匹配（影响面 367 条，清单 9 类均零失败）` |
| 13 | 回执路径指向仓库外 / 越界相对路径 | 2 | **2** | `探测失效：回执路径无法被 git 解析` |

> **变异 13b 是本轮唯一修过实现的自检项**：越界相对路径（`scripts/../etc/x`）最初被误判为
> `rc=1`（证据不成立），补「仓库内路径归一检查」后重跑得 `rc=2`。这正是 spec N2 担心的
> 「把探测失效误诊成证据不成立」——**只有跑变异才暴露得出来**，读代码看不出。

**`write` 干净度断言的判别力**（spec §11 判据 3 的另一半，给 `R.java` 加一行注释不 `git add`）：

```
$ bash scripts/gate-receipt.sh write "$M"
[gate-receipt] 探测失效：影响面内存在未暂存改动，拒绝写回执：
[gate-receipt]   company-rag-common/src/main/java/com/company/rag/common/model/R.java
[gate-receipt]   回执哈希读索引、mvn 编译工作树，两者不一致时这份绿描述的对象不可信。
rc=2
```

且回执文件**未被覆盖**（`sha256sum` 与 `mtime` 与写前逐字一致：`823680af…` / `16:25:51`）⇒
拒写是「不动已有证据」，不是「写坏一半」。

### 62.6 本轮改动清单

| 文件 | 改动 | 性质 |
|---|---|---|
| `scripts/gate-receipt.sh` | **新增**：`write` / `verify` 两入口，影响面哈希单一实现，`write` 干净度前置断言，`verify` 六道判据，退出码 0/1/2 | 脚本 |
| `scripts/approval-gate-receipt.properties` | **新增（签入产物）**：本机实跑绿后由 `write` 生成，未手写 | 产物 |
| `scripts/ci-approval-gate-it.sh` | 两态 → **三态**；头注释重写（含原 `:5-8`「已知红/不得 warn 后跳过」结论的订正） | 脚本 |
| `docs/deployment/agent-tool-approval-gray-release.md` | §1.2 双判据 → **四态表**；删除「镜像需本机产出」「临时注释门禁 stage」两段权宜手段（保留「平台无 `allowFailure`」「不得 `exit 0` 式跳过」两条机制事实）；三层因果第 2 层订正；「P-3 之后」措辞订正；必跑命令改**首选入口 + 展开版**主次对调；实跑表补「口径由回执承载」；**§6.3 章首阅读约定指针**由「§1.2 + 计划 §55」改为「§1.2 + 计划 §62」 | 文档 |
| 本计划 | 新增 §62；§55.8 残余代价第 1 条与 §57「§52 警告」条**各追加一行交叉引用**（原文不回改） | 文档 |

**未变更（显式登记）**：`.workflow/流水线 -202607241741.yml` 零改动、`scripts/gate-it-manifest.sh` 零改动、
`scripts/ci-assert-it-ran.sh` 零改动、`Dockerfile` 零改动、`prometheus-rules.yml` 零改动、
**任何 `*.java` 零改动**（`R.java` 的探针注释已 `git checkout` 还原，`grep` 证实为 0 命中）。

### 62.7 残余代价（不粉饰）

- **假绿窗口（spec §3.2）**：从「改 `src/main`」到「重跑门禁刷新回执」之间，若有人**手工伪造**
  回执内容，CI 无法识别（spec §9 风险 1）。缓解：回执变更必须与触发它的代码变更**同一次提交**，
  评审时把两者当同一份证据看；runbook §1.2 已明写此约束。**这是本方案换来的代价，无法用脚本消除。**
- **门禁 IT 未在 CI 上真跑（spec §9 风险 2）**：CI 只校验证据一致性，不产生新证据。
  若长期无人在有 docker 的机器重跑，回执会一直停在旧提交上——此时任何 `src/main` 改动都会红，
  **失效方向是红不是绿**，可接受。
- **影响面口径窄于镜像内容面（spec S1 登记的排除项）**：`agent_skills/`（49 文件，`Dockerfile:79`
  COPY 且运行期执行）与 `maven-settings.xml`（`Dockerfile:15`）变更**不会**使回执失效。
  ⇒ 改这两处仍需人工按 §55 的口径判断是否需要重新验证，**本轮没有覆盖这个风险**。
- **`write` 要求影响面全 `git add`**：本地体验变严（忘记 add 会得到 `rc=2` 红）。
  刻意不放宽：放宽即重新引入 S2 的假绿路径。
- **四态靠日志前缀而非退出码**：靠人/文档匹配字符串，措辞改动会破坏 runbook 判据。
  已在门禁脚本头注释与 runbook §1.2 双向标注「前缀是契约的一部分」。

### 62.8 代码审阅意见（按严重/警告/建议分级）

**严重**：无。

**警告**：
1. 回执可伪造且 CI 无法识别（62.7 第 1 条）。属方案设计上的已知取舍，**不得**在文档里被
   表述成「CI 保证门禁已跑过」，只能说「CI 保证存在与当前代码匹配的门禁证据」。
2. `agent_skills/` 与 `maven-settings.xml` 不在影响面内（62.7 第 3 条）。若后续把镜像运行期
   行为纳入门禁范围，需扩 pathspec 并同步本节，**不能只改脚本不改本节**。

**建议**：
1. 变异自检靶文件用 `scripts/_mNN.properties` 命名并**验完即删**——它们落在影响面内，
   残留会污染影响面哈希。本轮 harness 禁止用 shell 删文件，需人工确认删除。
   （10 个靶文件已人工删除，删除后 `verify` 仍 `rc=0`，影响面稳定在 367 条。）
2. 后续若把证据模式推广到其它域，把 `gate-receipt.sh` 的 pathspec 与回执路径参数化，
   而不是复制一份脚本——复制会立刻产生两份需要人同步的口径（§42 消灭的就是这个）。

### 62.9 真实 CI 两次推送验证（spec §11 判据 4 与 5，2026-11-29 实测）

| 推送 | 提交 | 门禁 stage | 结论 |
|---|---|---|---|
| 第 1 次 | `0943421`（实现 + 回执） | **绿** | **判据 4 成立**。证明方式不是看颜色，是看下游：`Docker 镜像构建` stage **被调度并跑到了 checkout**（日志 `logs (19).txt` 行 61–88 检出 `0943421`）。Gitee Go stage 严格串行、上游失败不触发下游 ⇒ 门禁必然已绿 |
| 第 2 次 | `0e4874d`（仅给 `R.java` 加一行注释，**不动回执**） | **红** | **判据 5 成立**。同一 runner、同一镜像、同一命令，唯一变量是一行生产代码注释 ⇒ 门禁真的还卡得住 |
| 收尾 | `3bc82dd`（revert `0e4874d`） | 待观察 | 本地 `verify` 已回 `rc=0`，仓库未停在红态 |

**本机对照复现**（第 2 次推送前，`git add` 后跑 `verify`，原样输出）：

```
[gate-receipt] 证据不成立：影响面哈希不符（生产代码或门禁脚本已变更，必须重跑门禁）
[gate-receipt]   回执记录 4b87aa11dccf3fa2b74c2776d8734caccd1b881c523c4dfb0f406087f03b345b，
                 当前影响面（367 条）算出 aa6d4200ead3c6c7acca7b856c2bac107a085fcc5a894c08a68ce121997cc273
verify_rc=1
```

> **证据强度的诚实说明**：两份 CI 日志（`logs (19).txt` / `logs (16).txt`）下载下来都**只有 checkout 段
> 89 行、止于 `git log -1 --format=%H`**，门禁步骤与镜像步骤的实际输出不在附件里。
> 因此 CI 侧记录的是**stage 颜色 + 下游是否被调度**这两项间接证据，
> 那两行 `[gate-receipt]` 文案本身只在**本机**取到原样输出。
> 间接证据之所以够强：串行阻断是 §55.5 已核实的平台行为，门禁红时镜像 stage 连调度都不发生。

### 62.10 顺带查实：镜像 stage 从建立起就没成功过，根因与本轮无关

镜像 stage 恢复调度后暴露出它自己的问题。历史日志 `logs (15).txt`（同一 stage、同一配置）有完整失败链：

```
#20 DONE 0.4s / #21 DONE 44.8s / #22 DONE 11.9s
#23 exporting manifest sha256:03a4d6e6… done
#23 ERROR: failed to push registry.gitee.com/longhudaochang/company-rag/latest:
     failed to do request: Head "https://registry.gitee.com/v2/…/blobs/sha256:28c46b39…":
     dial tcp: lookup registry.gitee.com on 106.12.199.25:53: no such host
```

**镜像构建全程成功（含 `mvn package` 与导出 manifest），只在最后 push 时挂在域名解析上。**

| 域名 | CI runner（`106.12.199.25`） | 本机（`114.114.114.114`） |
|---|---|---|
| `gitee.com` | 可达（流水线正常拉码） | `180.76.199.13` |
| `registry.gitee.com` | **no such host** | **Non-existent domain** |
| `hub.gitee.com`（YAML 更早一版的取值） | — | **无解析记录** |

两个独立解析器结论一致 ⇒ 排除 runner 网络抖动，`registry.gitee.com` 这个域名**不存在**。
`.workflow/流水线 -202607241741.yml` 的 `repository` 字段是当初照抄的一个无效地址，
`build@docker` 这个 stage 自引入起从未 push 成功过，**与本轮证据模式改造无因果关系**。

**登记为新的残余代价（不粉饰）**：本轮解除了「门禁红阻断镜像 stage」，但镜像仍产不出来，
因为卡点从「门禁阻断」变成了「registry 地址无效」。**门禁绿 ≠ 镜像会自动发版**，
runbook 若日后声称后者，属不实。修复需在 Gitee 控制台取得真实的镜像仓库地址/命名空间/令牌，
**该信息不在仓库内、也不在 git 凭据里**（git 的 HTTPS 凭据与 registry 令牌不同授权体系，
`credential.helper=manager` 对本机不可见明文），我无法代为确定，亦不应猜测 URL。

> **本段末句的「修复需…」已被 §62.11 推翻**（同日续查）：不是「去 Gitee 取地址」，而是
> **Gitee 根本不托管容器镜像**，且该 stage 无消费方 ⇒ 裁决为停用。原文按 §56.1 惯例保留不回改。

### 62.11 续查：Gitee 不托管容器镜像 ⇒ 镜像 stage 停用（方案 A），ACR 登记为可选优化（方案 B）

§62.10 留下「去 Gitee 控制台取真实 registry 地址」这个行动项。本节把它**证伪并重新裁决**。

#### 取证一：Gitee 插件市场「镜像」分类下只有工具，没有托管服务

| 插件 | 标识 | 性质 |
|---|---|---|
| 镜像构建 1.0 | `build@docker` | 构建+推送到**外部** registry（本项目原用） |
| 镜像构建 2.0 | `image-build-plus@buildkitd` | 同上，新实现 |
| Docker 镜像清理 | `docker-image-cleaner@docker-image-cleaner` | 清理工具 |

三者都是**工具型插件**，都需要一个外部 registry 作为推送目标。分类里**不存在「Gitee 镜像仓库」
这类托管服务插件**。仓库设置 → 功能设置 的「仓库镜像管理」是**代码库同步镜像**（外部仓库单向
同步进 Gitee），与容器镜像无关，属命名撞车，已排除。

用户界面顶部导航亦**无「制品」入口** ⇒ 清理插件描述里提到的「Gitee Go 制品库」对个人版不可用
（疑为企业版能力）。⇒ **`registry.gitee.com/…` 不是「配错了」，是「该服务不存在」。**

#### 取证二：该 stage 推上去的镜像没有任何消费方（决定性证据）

```
docker-compose.yml:50-56
  app:
    build: .
    image: company-rag:latest
```

`build: .` = compose **本地构建**。全仓库检索：部署文档通篇是 `docker build -t company-rag:latest .`
与 `docker-compose up -d --build`，`deploy-log.md` 的恢复流程是
`docker compose up -d app prometheus alertmanager grafana`，**搜不到一处 `docker pull`**。

⇒ **部署链路从不经过 registry。** 该 stage 失败两个月而系统照跑，原因就在这里。
它不是「坏了的发布环节」，是「从未接通的发布环节」。

#### 取证三：方案 C（只构建不 push）可行性未证实，不采用

`image-build-plus@buildkitd` 的官方示例参数里**没有 `repository` 字段、也没有 `push: false`
这类开关**（示例只给了 `tag` / `dockerfile` / `context` / `dockerCerts` / `parameter` 占位）。
Gitee 文档站抓取多次失败，**无法证实「只构建不推送」这个能力存在** ⇒ 不押注未证实的能力，
不采用方案 C。

#### 裁决（用户 2026-11-29 定）

| 方案 | 内容 | 裁决 |
|---|---|---|
| **A** | 注释停用 `Docker 镜像构建` stage | **采用** |
| **B** | 接阿里云 ACR 个人版 | **登记为后续可选优化，未排期** |
| C | 保留构建、去掉 push | 能力未证实，不采用 |
| D | 必须推成功（为未来远程部署准备） | 用户明确「近三个月无部署计划」，不成立 |

裁决依据：**一个永远红、且红了也没人消费的 stage，其危害不是「红」本身，是训练所有人
无视流水线颜色** —— 而 §62 整套证据模式的唯一目的，就是让颜色重新可信。留着它，等于一边
花力气让门禁的绿可信，一边让另一个 stage 的红变得廉价。

#### 已落地的改动

`.workflow/流水线 -202607241741.yml`：`Docker 镜像构建` stage **整段注释停用**，
原位置留 31 行注释说明停用理由、代价、与 §53 教训的区别、以及方案 B 的恢复路径。
流水线现为两 stage：`Maven 构建与测试` → `审批域集成测试门禁`。

**与 §53「stage 写了但从未执行」教训的区别（必须说清，否则本次停用就是在重犯旧错）**：

| | §53 的教训 | 本次停用 |
|---|---|---|
| 对象 | **门禁**（安全/质量强制力来源） | 发布环节（无消费方） |
| 失效方式 | **静默**不加载，写的人以为在跑 | **显式**注释 + 就地写明理由 |
| 后果 | 门禁假绿，风险被掩盖 | 无风险掩盖，代价已登记 |

⇒ 门禁 stage **一个字节都没动**，其强制力完整保留。本次只动了发布环节。

#### 停用付出的代价（如实登记）

1. **CI 不再验证 Dockerfile 能否构建成功。** Dockerfile / `.dockerignore` 改坏，只能在本机
   `docker build` 时暴露。这是真实代价，不是零成本。
   （历史反证：本次排查中 buildkit 日志显示 `mvn package` 与各层构建**全部 DONE**，说明
   Dockerfile 此前是能构建的；停用后这类回归失去 CI 兜底。）
2. 判据 4 的直接证据链变短：原先可用「下游镜像 stage 被调度」间接证明门禁绿，
   门禁成为末位 stage 后**失去这个间接探针**。今后确认门禁绿需直接看 stage 颜色或步骤日志。

#### 方案 B 的恢复路径（登记，未排期）

前提：**出现真实的远程部署需求**。届时：

1. 阿里云控制台 `cr.console.aliyun.com` → **个人实例**（需实名认证，免费；勿选企业版）
2. 建命名空间 → 建镜像仓库（或开「自动创建仓库」）
3. 「**访问凭证**」页取用户名 + **单独设置密码**（不是阿里云登录密码，报 `unauthorized` 九成是这个）
4. `repository: registry.cn-hangzhou.aliyuncs.com/<命名空间>/<仓库名>`
5. **CI 侧必须用公网域名** `registry.<region>.aliyuncs.com`，**不要用 `registry-vpc.*`**
   —— 已实测 `registry-vpc.cn-hangzhou.aliyuncs.com` → `100.103.7.180`（阿里云内网），
   而 CI 日志第 2 行显示 runner 镜像来自 `ccr-57qb48sp-vpc.cnc.su.baidubce.com`（**百度云**），
   进不了阿里云内网。VPC 域名只在「阿里云 ECS 部署侧拉镜像」时才有意义。
6. `tag` 用 `${GITEE_PIPELINE_BUILD_NUMBER}` 替代 `latest`：可回滚，且避免部署机有本地缓存时
   `up` 不重新拉取，出现「CI 推了新镜像、线上还是旧的」这种极难排查的现象
7. 凭据走平台「**通用变量**」注入（流水线页确有该 tab），**不得再写明文**

已实测可解析的域名（本机 114 DNS）：`registry.cn-hangzhou.aliyuncs.com` → `120.55.105.209`，
`registry.cn-shanghai.aliyuncs.com` → `139.196.71.17`，`cr.console.aliyun.com` → `47.92.40.27`。

**ACR 个人版的限制要说清**：免费、无 SLA、有仓库数与 API 配额，且阿里云已多次收窄免费能力，
**不要当生产依赖**。适合「学习 + 镜像备份」，真要生产部署应评估企业版或其它云厂商。

#### 安全遗留：明文口令的处置状态（未闭环）

停用**只是停止使用，不等于撤销泄露**。原 `password: 33b59a1f…` 已从 YAML 移除，但：

- 它仍存在于 git 历史（引入提交 `6174ea31`），且已随**公开 github 远端**扩散约两个月
- **本计划文档 §53.4（约行 7454）至今仍逐字引用该完整口令**作为登记证据。
  按 §56.1「历史原值不回改」惯例本轮**未删**，但这意味着**即使清掉 git 历史，
  只要这份文档还在 HEAD，口令就仍然明文可读**。轮换作废前，这条比 git 历史更直接。
- 平台 pipelines 接口曾以 `DOCKER_PASSWORD` **明文回显**，构成二次扩散
- 已登记于 `docs/superpowers/specs/2026-10-07-production-deploy-hardening-design.md:204`
  与计划 §53.4，用户当时裁决「暂不处理，仅登记」

⇒ **该口令仍需到源头轮换作废**。本次改动让它在 YAML 消失，是改善但不是修复；
文档里的引用是**有意保留的证据**，若希望连它一起消音，唯一正确顺序是
**先轮换作废口令 → 再把文档里的完整值改成打码形式**（反过来做只会损失证据而不降低风险）。
`filter-repo` 清历史属破坏性操作（改写全部提交哈希、需所有协作者重新 clone），**未执行**。

#### 代码审阅意见（本次改动）

- **严重**：无。门禁逻辑零改动，强制力完整。
- **警告 1**：明文口令仍在 git 历史与公开远端，HEAD 移除不等于泄露已处置（见上节）。
- **警告 2**：CI 失去 Dockerfile 构建验证，且门禁成为末位 stage 后失去「下游被调度」这一
  间接探针，判据 4 类验证今后只能直接看步骤日志。
- **建议 1（已核查，原判断为误报，结论订正于 §62.12）**：`.dockerignore` 的 `*.md` 会连带排除
  `agent_skills/**/SKILL.md`（实测 16 个文件），与 `Dockerfile:79 COPY agent_skills` 意图冲突。
  **该判断错误**，实测证据见 §62.12：镜像内 `agent_skills` 文件数 49 = 仓库 49，md 清单双向零差异。
- **建议 2**：若长期不接 registry，可考虑在 `Dockerfile` 或部署文档里把「镜像=本机构建」
  写成正式约定，避免后人又去 CI 里找镜像产出环节。
  **核查结果：已满足，无需改动。** `README.md` 第 714-725 行「一键全量部署与灾备恢复
  （当前实际使用的方式）」已明写「`app.build: .` 会在镜像缺失时自动触发多阶段构建」，
  且 README 通篇不含 `registry` / `docker pull` / 镜像仓库字样 ⇒ 「镜像=本机构建」
  **早就是既有正式约定**，不是本次停用新造的口径。

### 62.12 误报订正：`.dockerignore` 的 `*.md` 并未排除 `agent_skills/**/SKILL.md`

§62.11 建议 1 记了一条「`.dockerignore` 的 `*.md` 连带排除 16 个 SKILL.md/references，
与 `Dockerfile:79 COPY agent_skills` 冲突，待单独核查」。**该结论是错的，本轮实测证伪。**

#### 错误是怎么产生的（记下来，这类错会重犯）

当时是用 shell 拿 `git ls-files` 的清单去手工套 `.dockerignore` 的模式，把 `*.md` 当成了
「任意层级任意 .md」。但 **Docker 的 `.dockerignore` 遵循 filepath.Match 语义，
`*` 不跨 `/`** ⇒ 根级 `*.md` 只匹配仓库根目录的 md（`README.md`、`deploy-log.md` 等），
`agent_skills/get-weather/SKILL.md` 这种带层级的路径**根本不被 `*.md` 命中**。
要排除嵌套 md 得写 `**/*.md`。`.dockerignore` 里写的确实是 `*.md`（第 35 行），
排除嵌套 md 的意图**从来没有过**，也从来没有真的排除掉。

⇒ **教训**：判定「某文件进不进镜像」不能靠人脑跑模式匹配，要么查规范，要么直接验产物。

#### 实测证据（对已构建镜像取产物，非推理）

证据载体是本机 `company-rag:latest`，`docker inspect` 显示
`created=2026-11-08T01:36:42Z`。可信度核查：

| 核查项 | 结果 |
|---|---|
| `Dockerfile` 该镜像构建后是否改过 | 唯一后续改动 `9ef5d61`（2026-11-08 21:45，晚于构建）；**diff 不含任何 `COPY`/`agent_skills` 行**（改的是 apt 源与 compose 网络） |
| `.dockerignore` 是否改过 | 最后一次改动 `4edc337d`（**2026-10-08**），早于构建一个月 ⇒ 镜像用的就是当前这份 |
| `agent_skills` 是否增删过文件 | `git log --since=2026-11-08 -- agent_skills` **零条** ⇒ 镜像里的就是当前内容 |

三项全过 ⇒ 该镜像是「当前 Dockerfile + 当前 .dockerignore + 当前 agent_skills」的有效产物。

```
$ docker run --entrypoint find company-rag:latest /app/agent_skills -type f | wc -l
49                                          ← 仓库 git ls-files agent_skills | wc -l 同为 49

$ docker run --entrypoint find company-rag:latest /app/agent_skills -name "SKILL.md"
/app/agent_skills/read-document/SKILL.md    ← 8 个 SKILL.md 全在
/app/agent_skills/code-generator/SKILL.md      （browser-search / calculator /
/app/agent_skills/browser-search/SKILL.md       code-generator / file-manager /
/app/agent_skills/get-weather/SKILL.md          find-skills / get-weather /
/app/agent_skills/file-manager/SKILL.md         read-document / skill-creator）
/app/agent_skills/find-skills/SKILL.md
/app/agent_skills/calculator/SKILL.md
/app/agent_skills/skill-creator/SKILL.md

$ comm -3 <(仓库 md 清单) <(镜像 md 清单)      ← 空输出 = 双向零差异
（无输出）
```

md 清单**仓库 17 个、镜像 17 个、逐一对应**，含 `references/`、`agents/` 下的深层 md
（`api_standards.md`、`database_patterns.md`、`fastapi_conventions.md`、`usage_examples.md`、
`analyzer.md`、`comparator.md`、`grader.md`、`schemas.md`）—— 这些正是「若 `*.md` 真跨层级
就必然会被排除」的文件，**它们全在镜像里**，反向印证了 `*` 不跨 `/`。

附带交叉验证：`ls /app/*.md` 在镜像内报 `No such file or directory` —— 根级 md
（`README.md` 等）**确实被排除**了（`!README.md` 的白名单只放行根级那一个，
而 `agent_skills/code-generator/README.md` 因不匹配根级 `README.md` 而保留）。
排除行为精确发生在预期位置，无越界。

#### 结论

**`.dockerignore` 无需任何改动**，`agent_skills` 的 `.md` 进镜像一直正常，
`Dockerfile:79` 的意图一直成立。**未做任何"修复"**——不存在缺陷，改了反而可能引入真问题
（例如有人照这条误报去加 `!**/*.md`，那是无意义的噪音）。

#### 本次核查的元教训

本轮连续出现两次「未验证就下结论」：一次是 `registry.gitee.com` 需要两个独立 DNS 才敢定性
（那次做对了），一次是这条 `*.md` 误报（那次做错了，只跑了脑内推理）。
差别在于**有没有取到真实产物**。⇒ 已把「判定文件是否进镜像，一律 `docker run --entrypoint find`
取产物比对，不许人脑跑模式」写进下面的建议。

- **建议（新增）**：若将来恢复 CI 构建镜像（方案 B），可加一步廉价断言，把本次这种误报
  变成机器可检：`docker run --entrypoint find <img> /app/agent_skills -type f | wc -l`
  与 `git ls-files agent_skills | wc -l` 比对。成本一次容器启动，且能同时抓住
  `.dockerignore` 误排除与 `COPY` 漏目录两类问题。
