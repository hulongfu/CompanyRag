# Agent 工具审批异步化（方案 C：图挂起 + 框架原生 HITL）— 设计文档

- 日期：2026-11-14（**v3.17**）
- 状态：**设计中，未实施**。框架能力已反编译实证，**Task 1 的 11 个探针已实跑全绿**（`AgentFrameworkHooksProbeTest`，v3.14）；**Task 2（租户 DDL 双轨）已实施完成并实跑绿**（v3.15）。探针总表 **13 项 = 12 项实施前必跑（P1/P2a/P2b/P2c/P3′/P4′/P5′/P7′/P14/P15/P16/P17）+ 1 项降级回归（P2d）**；另有 P6′ 实施后回归，不计入本表。其中 **P1/P2a/P2c/P4′/P5′/P7′/P14/P15/P16/P17 为 P0（10 项）**，P2b/P3′ 为高优先级但非阻断（P3′ 已降为回归断言，v3.6；P16/P17 为 v3.7 修 R1/R2 新增，v3.8 收窄 P16 边界为「写入侧 + 传递侧」）
- 本文取代 v2 与 v3；v1→v2→v3→v3.1→v3.2→v3.3→v3.4→v3.5→v3.6→v3.7→v3.8→v3.9→v3.10→v3.11→v3.12→v3.13→v3.14→v3.15→v3.16→v3.17 的全部缺陷与修订见 §12 修订记录。**修订依据全部内联在 §12，不依赖任何外部评审文件**（历史评审文档未纳入版本管理）
- 前置依赖：§2.4 的 **12 项实施前探针**必须先全部跑通（运行时 classpath），任一 P0 不成立即回退方案 A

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
① 会话输入 → 生成 threadId = ag:{tenantId}:{UUID}（约 45 字符，恒定长度；sessionId 不内嵌）
   → CompiledGraph.stream(inputs, config(threadId=T))   // 首次链路；T 由 ChatController 生成并逐层透传，
                                                        // config 由 executeStream 兜底构造（v3.7 修 G1，见 §5.4.3.2）
② LLM 产出含需审批工具的 tool_calls
③ NodeExecutor 对 HITL 节点调 InterruptableAction.interrupt()
   → HumanInTheLoopHook 从 state 取 lastAssistantMessage 的 tool_calls
   → 返回 InterruptionMetadata（extend NodeOutput，但【不是】StreamingOutput）
④ 框架把 InterruptionMetadata 作为流元素发出（GraphResponse.done(im)），
   并把 checkpoint 写入租户 schema，键为 thread_name=T
⑤ map() 内（入参即 NodeOutput）extractApproval 识别挂起帧并脱敏
   → 产出一条 APPROVAL_REQUIRED（frames 带整批 N 个，requestIds 为空）
   → :184 的 doOnNext 读 event.frames()，整批事务落单，补全 requestIds 后发出
⑥ 本流以 SUSPENDED 收尾（不发 DONE，不落库半截答案），SSE 立即 complete，线程释放
⑦ 审批人整批决策 POST /api/tool-approval/decide（body 带 threadId，任意线程/实例）
   → 事务内把该 threadId 下全部 PENDING 单原子翻转为 APPROVED/DENIED
   → 写 decided_at，返回 resumeThreadId=T
⑧ 前端轮询 GET /api/tool-approval/decision?threadId=T 获知 resumeReady=true
   → 发起新 SSE：POST /api/chat/agent/resume（body 带 resumeThreadId）
   → 服务端从 DB 重建完整 InterruptionMetadata（含全部 ToolFeedback）
   → RunnableConfig.builder().threadId(T).addHumanFeedback(im).build()
   → 复用 StreamingAgentExecutor 全部超时/背压链路续跑（rc 经 runStream 的 baseConfig 入参注入、state 经 ResumeInputs 走 streamFromInitialNode，见 §5.4.3.1/§5.4.4）；**落库不在此链路内**，由 `ChatController.resume()` 的 DONE 回调完成（v3.8 修 N1）
⑨ 续跑流正常产出 ANSWER_DELTA → DONE → 落库完整答案
```

> v3.1 关键变化：⑤ 的识别与脱敏合并为唯一出口（原 v3 存在重复事件 + 明文泄漏两条路径）；⑦⑧ 的 `threadId` 从路径参数改为 body/query（避免 `sessionId` 含 `/`、`.` 导致路径截断）；⑧ 的触发链是 v3.1 新增（原 v3 缺失，前端永不知道何时 resume）。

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
| `buildInterruptionMetadata` 把 `AssistantMessage$ToolCall.arguments()`（**LLM 原始明文**）直接写入 `ToolFeedback.arguments` | `javap -c HumanInTheLoopHook` 偏移 **151** |
| `Hook extends Prioritized`，`Prioritized` 有 `abstract int getOrder()` → hook 执行顺序由 **`getOrder()`** 决定，不靠 List 下标 | `javap Hook` / `javap Prioritized` |
| `MemorySaver` 的 `list/get/put/release` 均为 **`public final`**，`PostgresSaver` 未重声明 → **不可覆写**；可扩展点只有 `protected` 的 `loadedCheckpoints/insertedCheckpoint/updatedCheckpoint/releasedCheckpoints`（均接收 `RunnableConfig`） | `javap MemorySaver` / `javap PostgresSaver` |

**版本归属（v2 写错，此处更正）**：

- `company-rag-agent/pom.xml:47-49` 编译期显式声明 `agent-framework:1.1.2.0`。
- `company-rag-bootstrap/pom.xml:51-55` 运行时用 `${spring-ai-alibaba.version}` = **1.1.2.2**（`pom.xml:37`）。
- `graph-core:1.1.2.2` **不是**由 agent-framework 传递引入（AF 1.1.2.0 的 pom 声明的是 graph-core **1.1.2.0**），而是根 `pom.xml:77-83` 显式锁定。
- **推论：探针必须在运行时 classpath（bootstrap 实际依赖）执行**，用 agent 模块编译期 classpath 跑出的结论无效。

### 2.3 关键约束（从代码事实推导）

1. **`InterruptionMetadata` 不是 `StreamingOutput`** → `NodeOutputMapper.map()` 首行 `if (!(output instanceof StreamingOutput)) return List.of();` 会**静默丢弃挂起帧**。必须在该判断**之前**单独识别（见 §5.1）。
2. **`HumanInTheLoopHook.interrupt()` 不回调任何用户代码** → 无法在 Hook 内落审批单。落单必须由流消费侧（`StreamingAgentExecutor`）完成（见 §4.3）。
3. **`thread_name` 有唯一约束（仅未释放行）** → 同一 `sessionId` 多轮复用同一 thread_name 会命中 `ON CONFLICT DO NOTHING` 并复用上轮 checkpoint。threadId 必须一轮一值（见 §6.2）。
4. **`AgentToolRegistry.executeTool` 不在 ReactAgent 图内**（仅 MCP 通道），没有挂起能力 → 该通道必须保留同步 `await`（见 §4.1）。
5. **`validateFeedback` 要求整批反馈齐备** → 逐单审批会无限重复挂起。审批必须整批决策（见 §5.4）。
6. **`withResume()` / `resume()` 写入字符串占位符** → 在 **HITL hook 参与的场景**下续跑必须用 `addHumanFeedback(完整 InterruptionMetadata)`。
   - **禁令范围收窄（v3 过宽，此处纠正）**：workflow 侧 `interruptBefore` 是普通 `NodeAction`，没有 HITL hook 的 `instanceof` 校验，`.resume()` 在那里正常工作（`WorkflowInstanceService.java:114` 现有实现即如此，且有集成测试覆盖）。禁令仅限「HITL hook 参与的场景」，不得写成全项目禁用。
7. **`input()` 只合并 `keyStrategies` 登记过的键，其余静默丢弃**（`WorkflowInstanceService.java:138-146` 注释实证）→ 续跑**不得**依赖「空 inputs + `addStateUpdate`」自动恢复 state；必须自建完整 `OverAllState` 并显式 `registerKeyAndStrategy`（见 §5.4.4）。**v3.5 曾追加「`messages` 必须覆盖为 `ReplaceStrategy`，否则翻倍」，该结论已被 P4‴ 探针证伪并撤销（v3.13）**：自建 state 是**空基座**，`input(cp.getState())` 走 `AppendStrategy` 时基座为空，实测 `checkpointMessages=2 → rebuiltAfterInput=2`、内容 `identical=true`，不翻倍；翻倍只发生在「基座已含 messages」的 `stream(cp.getState(), rc)` 路径。**强制 REPLACE 反而会破坏 HITL**（见 §5.4.4）。
8. **`MemorySaver` 的 `put/get/list/release` 是 `final`** → saver 侧租户上下文无法通过覆写这四个方法注入，只能走 `protected` 钩子（见 §6.1）。
9. **`ToolFeedback.arguments` 是 LLM 原始明文** → 任何对外出口（SSE 事件、日志、前端）必须先脱敏，且只能有一个出口（见 §5.1）。**v3.4 补充**：`afterModel` 中 `ToolFeedback.getArguments()` 全方法仅 1 处调用（偏移 `:252`），位于 `EDITED` 分支内；APPROVED（`:204`）/REJECTED（`:275`）分支直接复用原 `ToolCall`，故本方案（只产出 APPROVED/REJECTED）不存在「脱敏副本被回填为执行参数」的风险。

### 2.4 待验证项（实施前必须先跑探针）

探针总表 **13 项**（P1/P2a/P2b/P2c/P2d/P3′/P4′/P5′/P7′/P14/P15/P16/P17），其中**实施前必跑 12 项**（扣除已降级为实施后回归的 P2d）。**P0 共 10 项：P1/P2a/P2c/P4′/P5′/P7′/P14/P15/P16/P17**，任一不成立即回退方案 A 的轮询提示层。**P3′ 已由 P0 降为「高置信 + 回归断言」**（v3.6，证据见下）。§8 的探针清单与本节**一一对应**（§8 另有 P6′ 实施后回归，不计入本表）。

> **P3′ 降级的字节码依据（v3.6 新增）**：`GraphRunnerContext` 构造器字节码 `:26-45` 是**互斥二分支**——
> ```
> 27: ldc "HUMAN_FEEDBACK"; 29: config.metadata("HUMAN_FEEDBACK").isPresent()
> 32: ifne 48            → initializeFromResume
> 38: config.checkPointId().isPresent(); 45: ifeq 57  → initializeFromStart
> 48: initializeFromResume(...)
> ```
> 且 `RunnableConfig.Builder.addHumanFeedback(im)` 字节码 `:0-7` 就是 `addMetadata("HUMAN_FEEDBACK", im)`，`HUMAN_FEEDBACK_METADATA_KEY` 常量值为 `"HUMAN_FEEDBACK"`（`javap -constants`）。**结论：只要 `addHumanFeedback(im)` 存在，恢复路径必然被触发，与是否调 `.resume()` 无关**——「能不能恢复」不再是未知项。P3′ 保留的是**回归断言**（`saver.get(rc)` 非空、`im` 覆盖全部 tool_call、`.resume()` 在 HITL 抛而在 workflow 普通门节点不抛），不再是「不知道会不会恢复」。
>
> **`.resume()` 禁令的根因也要写精确**：`.resume()` 写入的是 `"placeholder"` 字符串，**同样会触发恢复**；失败原因是 HITL hook 的 `instanceof InterruptionMetadata` 校验不通过（抛 `IllegalArgumentException("Human feedback metadata must be of type InterruptionMetadata.")`），**不是**「不恢复」。v3.4 曾把根因写成后者，属表述错误。

> **计数口径（v3.5 修正 Y6′，v3.6 更新，v3.7 同步，v3.8 复核，v3.9 复核不变）**：本节表格 **13 行** = 12 项实施前 + 1 项（P2d）实施后回归；§8 编号 1~10 为实施前 12 项的分组步骤（第 2 步内含 P2a/P2b/P2c/P2d 四个子项，其中 P2d 不在实施前执行；第 7/8/9/10 步为 P14/P15/P16/P17），第 11 步是附带测量、不计入 12 项。**P0 由 7 项降为 6 项**（P3′ 由 P0 降为高优先级回归断言），再因新增 P14/P15 升为 **8 项**，v3.7 又因 R1/R2 新增 P16/P17 升为 **10 项**（P1/P2a/P2c/P4′/P5′/P7′/P14/P15/P16/P17）。**v3.8 未改计数**：P16 只收窄断言边界（去掉 rag 模块的 `saveConversation`），P15 只把「`DONE` 落库链路」改称「`DONE` 事件产出」，二者仍为 P0。P3′ 仍在实施前跑，只是**不成立时不再触发回退方案 A**，而是记录为框架行为漂移。全文凡称「实施前探针」一律指这 12 项，不再出现「8 项」「10 项」「11 项」混用。

| 编号 | 优先级 | 待验证 | 不成立时的处置 |
|---|---|---|---|
| P1 | P0 | `CompiledGraph.stream()` 是否真的把 `InterruptionMetadata` 作为**流元素**产出（而非吞掉/仅作为最终值）；同时在 `:177` 的 `doOnNext` 内用 `AtomicReference<NodeOutput> lastOutput` 保存末帧，流终止后打印其实际类型（**仅诊断测量**） | 若 `stream()` 不产出该帧 → **直接回退方案 A，不设代码兜底**（v3.4）。`lastOutput` 只用于打印末帧类型写探针日志，不承担识别职责：它是在 `:177` 的 `doOnNext` 内 set 的，若框架把 `InterruptionMetadata` 仅作最终值返回，`onNext` 根本收不到它，`lastOutput` 最终只会是最后一个 `StreamingOutput`，`instanceof InterruptionMetadata` 恒 false。**注意：`blockLast` 作用在 `Flux<AgentStreamEvent>` 上，返回值类型是 `AgentStreamEvent`，判 `instanceof InterruptionMetadata` 同样恒 false，该兜底已整条删除** |
| **P2a** | **P0** | 挂起后 `AGENT_MODEL_FINISHED` 是否已产出（决定前端工具卡状态与 `roundFinishedText` 取值） | 调整前端状态机与落库口径 |
| P2b | 高 | `SkillsAgentHook` 与 `HumanInTheLoopHook` 的**定序依据**：两者 `getOrder()` 平序（均 0），真正主键是 `HookPosition`（技能 `BEFORE_AGENT`、HITL `AFTER_MODEL`），框架先按 position 分组、组内再按 `getOrder()` 稳定排序 | **已实证（v3.14）**：position 天然分属不同阶段，无需显式 `getOrder()` 定序，也**不依赖 hooks List 下标** |
| **P2c** | **P0** | REJECTED 分支下工具**是否真的不执行**（见下方字节码风险） | 若仍会执行 → §7-3「断言工具未执行」改为「断言工具被调用但被拒绝响应短路」，并在 §5.4.3 重建 `InterruptionMetadata` 时对 REJECTED 单不填 `arguments` |
| P2d | 回归 | **降级为实施后回归断言（v3.4）**：续跑后工具收到的参数与首次一致。字节码已定死「脱敏副本不会被回填」——`afterModel` 中 `ToolFeedback.getArguments()` **全方法仅 1 处调用**（偏移 `:252`），位于 `:225 EDITED` 分支内；APPROVED（`:204`）/REJECTED（`:275`）分支直接复用原 `ToolCall`，`validateFeedback` 只按 name+id 匹配、不读 arguments | 本方案只产出 `APPROVED`/`REJECTED`，**不会走 EDITED 分支**，故该风险在架构上不存在。保留为 §7 的一条回归断言，不再作为探针；原「`args_redacted`/`args_raw` 双列重设计」预案已删除 |
| **P3′** | 高（回归） | **降级为回归断言（v3.6）**：恢复触发条件已由 `GraphRunnerContext` 构造器字节码 `:26-45` 静态定死（`HUMAN_FEEDBACK` metadata 存在 → 必走 `initializeFromResume`）。保留三条运行时断言：① `saver.get(rc)` 非空；② `im` 覆盖全部需审批 tool_call；③ `.resume()` 在 HITL 抛 `IllegalArgumentException`、在 workflow 普通门节点不抛 | 断言任一失败 → 说明框架升级改变了行为，需重新评估 §5.4.3；**不再是「能不能恢复」的未知项** |
| **P4′** | **P0** | **续跑输入注入路径**：主验 (c) `streamFromInitialNode(OverAllState, rc)` 传自建 **空基座** state 且**保留图原生策略**；(a) `stream(Map, rc)` 传空 Map、(b) `stream(Map, rc)` 传 `checkpoint.getState()` **做反向回归**（预期 (b) 使 messages 翻倍、(a) 使 messages 丢失）。断言 `messages` / 租户快照 / 工具上下文均不丢失**且 `messages.size()` 与挂起前完全相等**；**并枚举 `graph.getKeyStrategyMap()` 中所有 `AppendStrategy` 键，逐一比对 `size()` 不翻倍**（v3.6 修 Y1：不能只盯 `messages`） | 固定走 (c)，见 §5.4.4（**v3.13 重写**）。**关键**：`messages` 的 KeyStrategy 是 `AppendStrategy`（`ReactAgent.buildMessagesKeyStrategyFactory` 偏移 `:55-69`），但**不得改成 `ReplaceStrategy`**——P2c 实测会让 HITL 的 `RemoveByHash` 标记无法被消费，`ReactAgent.java:801` 抛 `ClassCastException`。翻倍只发生在基座已含 messages 的 (b) 路径（实测 `before=2, after=5`）；空基座 (c) 实测 `2 → 2, identical=true`（P4‴）。**已实测通过（v3.13）**：(a) `after=3`、(b) `after=5`、(c) `before=2, after=5`，`appendKeysDelta={messages=0}` |
| **P14** | **P0** | **（v3.6 新增，v3.7 扩为五条）首次链路 config 构造与 ctx 归属可达性**：断言普通对话（非 resume）的 `RunnableConfig` 确实抵达 `graph.stream(inputs, config)`；`config.threadId()` 等于 `ChatController` 生成的 `ag:{tenantId}:{UUID}`；`metadata` 含 `rag.tenant-context-snapshot` 且 5 个业务键齐全；首次链路 `ctx` 是 `captureNow()` 产物；**resume 链路上 `ctx` 由 `forResume` 构造且 `ctx.userId()` == `requester_user_id`** | 若 config 未抵达或 threadId 不一致 → `executeStream` 的兜底构造点失效，首次链路无 checkpoint、挂起后无法 resume；若 resume 侧 `ctx` 是 `captureNow()` 产物 → `userId` 变审批操作人，违反 §7-31 |
| **P15** | **P0** | **（v3.6 新增，v3.7 收紧）state 构造点单一性**：断言 resume 期间 `saver.get(rc)` / `ResumeInputs.rebuild(...)` / `graph.streamFromInitialNode(...)` **各恰好 1 次**且调用栈均来自 `graphStream`；同时断言 `runStream` 的 SSE 事件流、idle/overall 超时、`DONE` **事件产出**均未被绕过 | 若出现两处调用或绕过 `runStream` → 违反 §5.4.4「state 构造点唯一」，会同时丢失 SSE 事件、超时与 `DONE` 事件（正是 v3.4 `:697` 自己否定的路径）。**注意 `runStream` 不负责落库**（v3.8 修 N1）：落库由 `ChatController.resume()` 的 `doOnNext(DONE)` 完成，`runStream` 只保证 DONE 事件被产出 |
| **P16** | **P0** | **（v3.7 新增，修 R1；v3.8 收窄边界，修 Y1）query 传递闭环**：断言 ① 挂起后 `tool_approval_request.query_text` 等于本轮用户原始输入（写入侧）；② `AgentApprovalResumeService.resume(...)` 返回的 `ResumeStream.queryText()` 非空且等于该值，且 `ResumeStream.sessionId()`/`requesterUserId()`/`snapshot()` 均非空（传递侧，**agent 模块内可测**） | 若任一不成立 → query 传不到 web 模块，续跑落库 query 恒空，§7-27 必失败。**只测写入侧抓不到该缺陷**。**本探针不涉及 `saveConversation`**（v3.8 修 Y1）：`saveConversation` 在 rag 模块 `RagSessionService`、由 web 模块 `ChatController` 调用，最小图 classpath 上不存在该 Bean；「`persistAndEvaluateStreamResult` 第 6 参 == `ResumeStream.queryText()`」由 §7-27 在完整链路上验证 |
| **P17** | **P0** | **（v3.7 新增，修 R2；v3.8 修 Y4）saver 可达性**：断言 `graph.compileConfig.checkpointSaver()` 返回非空 `Optional`，且与 `AgentFactory.create()` 内 `ReactAgent.builder().saver(...)` 注册的是同一实例（`assertSame`）；`saver.get(rc)` 对刚挂起的 threadId 返回非空 | 若为空或不同实例 → 文档里的 `saver` 无来源（`StreamingAgentExecutor` 无该字段），编译或运行时必挂。**这是编译期之外唯一能提前发现该缺陷的探针**。**注意 `saver(...)` 归属**：`AgentFactory` 是项目内 `@Component public class`，无嵌套 `Builder`；`saver(...)` 是框架 `com.alibaba.cloud.ai.graph.agent.Builder` 的方法，由 `ReactAgent.builder()` 返回后调用（v3.8 修 Y4） |
| **P5′** | **P0** | **saver 侧框架调度线程能否从 `RunnableConfig.metadata` 取快照并在 `protected` 钩子内 `apply()`**，使 checkpoint 写入租户 schema 而非 public / fail-fast。四个钩子**逐个**验证 | 若钩子拿不到 config → 回退「挂起前显式把 schema 写入 state」方案 |
| **P7′** | **P0** | **（v3.5 新增，v3.7 修 G8）`streamFromInitialNode` 的隐式契约**：该入口**跳过 `CompiledGraph.stateCreate(Map)`**（字节码 `:3` 直接调 `streamFromInitialNode`，无 `stateCreate`），因此**(a)** 不注入 `_graph_execution_id_` —— 该键只被 `GraphObservationLifecycleListener.startGraphObservation` 读取，缺失时 `:16 return` **静默跳过整条 graph 观测**（不报错）；**(b)** 不自带 `keyStrategies`，必须由调用方 `registerKeyAndStrategy(...)` 显式补齐，否则 `input()` 静默丢键。**探针须同时打印挂起前与续跑后该键的实际取值**：首次链路 `stateCreate` 已注入并随 checkpoint 持久化，故续跑会**复用**该值（`putIfAbsent` 恒不生效），不是新生成 | 若 (a) 导致观测/指标缺失不可接受 → 手工补 `_graph_execution_id_` 并登记 `ReplaceStrategy`（值为「已有则复用、缺失才新生成」，见 §5.4.4 第 4 步）；若 (b) 无法补齐 → 回退 (a)/(b) 路径并接受 messages 翻倍，改在 graph 出口去重（**不推荐**） |

> v3 的 P3（resume 反馈注入形式）只被定死了**值类型**，恢复行为未验证，故拆为 P3′；v3.3 曾升为 P0，**v3.6 又降为高优先级回归断言**（`GraphRunnerContext` 构造器字节码已定死恢复触发条件，见本节开头）。
> v3.2 的 P2 混了 4 件互不相关的事（时序 / hook 顺序 / REJECTED 是否执行 / 参数回填），无法判定单项通过或失败，v3.3 拆为 P2a~P2d。
> v3.2 的 P6′（DDL 权限 / 脱敏闭环 / 重复帧）三项均属「实施后回归」，不是「实施前未知」，v3.3 移出探针表，改为 §7-15/§7-17/§7-19 三条集成测试 + §8 末尾的 P6′ 回归项。

**关键字节码证据：`afterModel` 的 REJECTED 分支仍把原 toolCall 加入执行列表**

`javap -p -c`（AF 1.1.2.2 + GC 1.1.2.2 双 jar classpath）反编译 `HumanInTheLoopHook.afterModel`，偏移 `281-290`：

```
281: aload 6        // 局部变量 6 = 待执行 toolCall 列表
283: aload 10       // 局部变量 10 = 当前遍历到的原 ToolCall
285: List.add
290: pop
```

即 REJECTED 时**同时**做了两件事：把原 `ToolCall` 加入执行列表（`281-290`），又把对应的拒绝 `ToolResponse` 加入响应列表（`335-344`）；随后 `410-412` 用执行列表重建 `AssistantMessage.toolCalls(...)`。

**结论**：REJECTED 的工具是否真不执行，**不取决于 hook，而取决于下游工具节点如何消费「既有 toolCall 又有对应 ToolResponse」的消息**。v3.1 §7-3 直接断言「工具未执行」在当前证据下**无法保证成立**。故 P2c 必须显式测出该行为，再决定 §7-3 的断言口径（见上表 P2c 行）。这是本方案「拒绝语义正确性」的唯一承重假设。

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
- **hooks 装配必须保留 `SkillsAgentHook`**（`AgentFactory.java:141` 现为 `.hooks(List.of(skillsHook))`，直接写 `hooks(hitlHook)` 会移除技能功能）：
  ```java
  .hooks(List.of(skillsHook, hitlHook))   // 两个 Hook 都必须挂
  ```
- **顺序是待验证项，不是结论（v3 写成了结论，此处降级）**：`SkillsAgentHook extends AgentHook`、`HumanInTheLoopHook extends ModelHook`，二者平级（均 `implements Hook`），执行顺序由 `Hook extends Prioritized` 的 `getOrder()` 决定，**与 List 下标无关**。`AgentFactory.java:125-143` 无任何 hook 顺序约束注释。故：
  - 设计上不依赖顺序（技能注入与 HITL 拦截在语义上互不干扰）；
  - P2b 探针打印两者 `getOrder()` 与 `getHookPositions()`。**已实证（v3.14）**：`getOrder()` 平序（均 0），定序靠 `HookPosition`（技能 `BEFORE_AGENT` / HITL `AFTER_MODEL`），框架 `filterHooksByPosition` 先按 position 分组、组内按 `getOrder()` 稳定排序；两者 position 不同，故 **hooks List 的注册顺序不影响执行序**。
- `AgentFactory` 同时挂 `saver(...)` 与 `hooks(...)`。**saver 注册只走 `Builder.saver(...)` 一条路径**，不再同时设 `CompileConfig.saverConfig(...)`（workflow 侧用 `SaverConfig.register` 是另一套机制，见 `WorkflowGraphRegistry.java:217`；`CompileConfig` 在 agent 侧仅用于 `interruptBefore/After`，本方案不用）。

### 4.3 挂起时的审批单落库

`HumanInTheLoopHook.interrupt()` 不回调用户代码，无法在 Hook 内落单。落单点唯一可行位置是**流消费侧**：

```
StreamingAgentExecutor.runStream（池线程，租户上下文已恢复）
  └─ 事件管道（见 §5.1.2 落点）：
       :183 flatMapIterable(nodeOutputMapper::map)
         → map() 内部调 extractApproval(output) → List<ApprovalFrame>（已脱敏）
         → 产出一条 APPROVAL_REQUIRED（frames 带整批，requestIds 空）
       :184 doOnNext(event)
         → 读 event.frames()
         → 整批（一个事务内）逐条 createGraphRequest(name, params, sessionId, toolCallId, threadId, query)
            → 落 PENDING，返回 requestId（【不注册 latch】，见下）
         → 用 requestIds 重建一条 APPROVAL_REQUIRED 事件
         → 置 suspended=true，走 :194 唯一发射点
```

**`query` 的来源（v3.4 补，N3）**：`createGraphRequest` 必须接收原 query 才能落 `query_text` 列（resume 侧 `AgentApprovalResumeService` 要读它填 `ResumeStream.queryText`，§5.4.3）。来源是 `runStream` 已有的 `messages`——`graphStream.java:271` 已经在用 `lastUserText(messages)` 构造 `OverAllState.DEFAULT_INPUT_KEY`。落单链路复用同一个取值：

```
runStream 入口：String query = lastUserText(messages);   // 与 graphStream 同源，不重复解析
  → 作为局部变量传入 :184 的 doOnNext 闭包
  → createGraphRequest(..., query) 写入 query_text
```

> v3.3 的 `createGraphRequest` 只有 5 参（无 query），`persistApprovalAndRebuild(event, frames, threadId)` 也没有 query 入参，导致 `query_text` 列**有读无写**，续跑落库时 query 恒空。v3.4 补为 **6 参**并在管道图与 §5.1.2 示例中显式写出该参数。

**关键**：`map()` 的入参就是 `NodeOutput`，`extractApproval` 必须在 `map()` 内调用，**不能**放到 `:184` 的 `doOnNext`（那里只有 `AgentStreamEvent`）。v3.2/初版 v3.3 试图在 `:177` 前置捕获到 `pendingFrames` 再跨算子传递，属多余 side-channel——`map()` 自身即可完成识别与携带，`pendingFrames` 已删除。

**整批落单 + 单条事件（v3.3）**：v3.2 写「逐条 createGraphRequest」却只发一条事件，N 个 requestId 里只有 1 个能进入事件（`§7-19` 又断言「恰好一条」），多工具挂起时前端必然拿不全。v3.3 改为「一条事件携带 `requestIds` 列表 + `frames` 列表，二者同序等长」，与 §5.1.2、§5.3 一致。

**必须满足**：

- 落单在**池线程内**执行，`TenantContext` 已由 `restoreTenantContext(ctx)` 恢复（`StreamingAgentExecutor.java:164`，`doOnNext` 与 `blockLast` 同线程，全链路无 `subscribeOn/publishOn`），`ToolApprovalRequest.tenantId` 取自该上下文（与现有 `createRequest` 一致，不新起租户上下文）。
  - 该结论仍需探针兜底：若 P1 探针发现挂起帧来自框架 `boundedElastic-*` 线程，则改为从 `InterruptionMetadata` 携带的 metadata 快照显式 `apply`（见 §6.1）。
- **不注册 `waiters` latch**：现有 `createRequest` 会 `waiters.put(id, new CountDownLatch(1))`，而 latch 仅由 `await()` 的 `finally` 移除（`ToolApprovalService.java:53-56/78/133`）。GRAPH 通道不调 `await`，若复用 `createRequest` 会留下永不回收的 latch（内存泄漏 + `wakeUpWaiter` 空转）。故**新增独立方法 `createGraphRequest(...)`，不触碰 `waiters`**。
- **脱敏在这条路径上完成，且只在这条路径上完成**：`ApprovalFrame.redactedArguments` 由 `NodeOutputMapper.extractApproval` 内部调用 `SensitiveDataRedactor.redact(...)` 产出（见 §5.1）。`StreamingAgentExecutor` 只消费已脱敏的 `ApprovalFrame`，**不得**再直接读框架 `ToolFeedback.getArguments()`。
- 落单与发事件**幂等**：同一 `threadId + toolCallId` 重复进入不产生重复 PENDING 单（DB 唯一索引 + `ON CONFLICT DO NOTHING` 后回查，见 §6.5）。
- 落单失败（DB 异常）→ 抛异常，由 `:216` 的 catch 发 `ERROR` 事件。**不会出现「半批渲染」**：整批落单在一个事务内，失败即全部回滚，`APPROVAL_REQUIRED` 事件根本不会发出。
  - **v3.2 的表述错误已纠正**：v3.2 写「落单失败会与 `:209` 的 DONE 混发」。实际链路是 `doOnNext` 抛异常 → `onErrorResume` → `StreamFailure` → `blockLast` 抛出 → `:216` catch 发 ERROR，`:209` 的 `tryEmitNext(done)` **执行不到**（`StreamingAgentExecutor.java:200-218`）。真实风险不是「DONE 混发」，而是 v3.2 逐条落单时的「前 k-1 条已落库并已发出、第 k 条失败」，v3.3 用整批事务消除。

### 4.4 挂起后的线程释放

`GraphResponse.done(InterruptionMetadata)` 后该分支终止，`graph.stream` 正常 onComplete。`StreamingAgentExecutor` 走「SUSPENDED 收尾」路径（§5.2），池线程正常归还。缺陷 A 修复。

**缺陷 A 是否真正修复取决于 D1 的裁定**：v2 把 resume 放在 `approve` 接口内同步执行，阻塞只是从流式池搬到 Tomcat 工作线程，缺陷 A 未真正消除。v3 采用 D1(b)：approve 只翻转状态，续跑由新 SSE 请求发起并复用 `StreamingAgentExecutor`，故缺陷 A 真正消除。

## 5. 流事件与前端接线

### 5.1 `NodeOutputMapper` 前置识别 `InterruptionMetadata`，并接回真实管道

现状 `NodeOutputMapper.java:34-38`：

```java
if (!(output instanceof StreamingOutput<?> so)) {
    return List.of();          // ← InterruptionMetadata 在此被静默丢弃
}
```

**v3 的设计缺陷（v3.1 修正）**：v3 让 `map()` 返回 `APPROVAL_REQUIRED`，同时让 `extractApproval` 又给 `StreamingAgentExecutor` 去落单后**再发一次** `APPROVAL_REQUIRED`，同一挂起帧产生**两个事件**（一个无 `requestId`、一个有）。同时 v3 声称事件参数「已脱敏」，但 `InterruptionMetadata` 内的原始 `arguments` 并未被修改，`map()` 拿到的是明文帧 → **密钥会经 SSE 发给前端**。

**v3.1 的修正引入了新阻断（v3.2 修正）**：v3.1 让 `map()` 对挂起帧返回 `List.of()` 来消除重复事件，但**没有发现现有管道是 `flatMapIterable(map) → doOnNext(发事件)`**。空列表产生 0 个 `onNext`，挂起帧对下游**完全不可见**；而 `runStream` 收尾处 `:209` 是**无条件发 `DONE`**。按 v3.1 实施的结果是「挂起帧静默消失 → 发 DONE → 半截答案落库」，与 §5.2「不发 DONE、不落库」**正好相反**。

#### 5.1.1 真实管道结构（必须按此对齐）

`StreamingAgentExecutor.java:176-210` 的实际结构：

```mermaid
flowchart TD
    A["graphStream :174"] --> B["doOnNext :177-182<br/>NodeOutput 仍可见<br/>roundFinishedText 兜底 + lastOutput 存末帧"]
    B --> C["flatMapIterable(nodeOutputMapper::map) :183<br/>挂起帧 → 一条 APPROVAL_REQUIRED（frames 整批）"]
    C --> D["doOnNext :184-199<br/>唯一集中发射点 :194<br/>读 event.frames() 整批落单、补全 requestIds"]
    D --> E["timeout :200 → blockLast :205"]
    E --> F[":209 suspended ? SUSPENDED : DONE"]
    F --> G[":210 tryEmitComplete"]
    style F fill:#fff4d6,stroke:#c90,color:#222
```

硬事实（已核）：`sink.tryEmitNext` 全文件仅 3 处（`:194` 集中发射、`:209` DONE、`:349` error）；管道**无** `doOnComplete`/`doOnError`；无任何「本轮发生过挂起」标志位（局部状态只有 `answer`/`lastRoundText`/`toolStartNanos`/`cancelled`）；`restoreTenantContext(ctx)` 在管道**之外**的 `:164`。

#### 5.1.2 采用方案：`map()` 内识别，事件携带整批 `frames`

**v3.2 的阻断（v3.3 修正）**：v3.2 把「调 `extractApproval` 拿 `ApprovalFrame` 列表」放在 `:184-199` 的 `doOnNext` 内。但该 `doOnNext` 的参数是 `AgentStreamEvent`——`:183` 的 `flatMapIterable(nodeOutputMapper::map)` 已经完成了 `NodeOutput → AgentStreamEvent` 的类型转换，此处**拿不到原始 `NodeOutput`**。`persistApprovalAndRebuild(event, threadId)` 又没有 `frames` 入参，全文无 side-channel → 落单所需的 `toolCallId`/`toolName`/`redactedArguments` **无来源**。照 v3.2 实现必然编译不过或退化成猜字段。

v3.3 采用**`map()` 内识别 + 事件自带整批 frames**（评估意见 R1 与 R6 的联动解，选 R6 的 (b) 方案）：

| 步骤 | 位置 | 做法 |
|---|---|---|
| ① 识别 + 脱敏 | `NodeOutputMapper.extractApproval`（新增） | 返回 `List<ApprovalFrame>`，**空列表表示非挂起帧**。脱敏在内部完成 |
| ② 翻译 | `NodeOutputMapper.map` | 对挂起帧返回**一条** `APPROVAL_REQUIRED` 事件，`frames` 字段携带整批（已脱敏），`requestIds` 先留空。`map()` 自身持有 `NodeOutput`，**无需 side-channel** |
| ③ 兜底捕获 | `StreamingAgentExecutor` 的 `:177-182` `doOnNext` | 此处 `NodeOutput` 仍可见：用 `AtomicReference<NodeOutput> lastOutput` 存末帧，供 P1 兜底判类型（替代恒 false 的 `blockLast` 方案） |
| ④ 落单 + 补全 | `StreamingAgentExecutor` 的 `:184-199` `doOnNext` | 遇 `APPROVAL_REQUIRED`：直接读 `event.frames()` → 整批事务逐条 `createGraphRequest` → 用 `requestIds` 重建**一条**事件 → 置 `suspended=true` |
| ⑤ 发射 | 同一 `doOnNext` 的 `:194` | 与普通事件共用这一处 `tryEmitNext`，**不新增发射路径** |
| ⑥ 收尾 | `:209` | 改为 `suspended ? SUSPENDED : DONE` 条件分支 |

为什么选「一条事件带整批」而不是「一帧发 N 条」：

- `validateFeedback` 要求整批反馈齐备（§5.4.2），前端也必须**一次性**渲染整批审批卡，N 条独立事件会让前端出现「先到 1 张卡、再补 2 张」的中间态；
- 落单是**一个事务内的整批操作**，一条事件与一次落单天然对齐，失败时不会出现「前 k-1 条已发、第 k 条失败」的半批渲染（这是 v3.2 `§4.3` 未处理的真实问题）；
- `frames` 由 `map()` 直接带出，`StreamingAgentExecutor` 全程只接触自有类型 `ApprovalFrame`，不新增框架类型依赖（§5.1.4 铁律口径不变）。

```java
// NodeOutputMapper —— 唯一识别与脱敏出口，全项目只有这里接触框架挂起类型
/** 返回空列表表示非挂起帧；非空表示本轮挂起，元素已脱敏。 */
public List<ApprovalFrame> extractApproval(NodeOutput output) {
    if (!(output instanceof InterruptionMetadata im)) {
        return List.of();
    }
    return im.toolFeedbacks().stream()
            // 脱敏在此完成，且只此一处：ToolFeedback.arguments 是 LLM 原始明文
            .map(tf -> new ApprovalFrame(tf.getId(), tf.getName(),
                    SensitiveDataRedactor.redact(tf.getArguments())))
            .toList();
}

public List<AgentStreamEvent> map(NodeOutput output) {
    if (output instanceof InterruptionMetadata im) {
        // 唯一识别 + 唯一脱敏出口：frames 随事件带出，下游 doOnNext 无需再接触 NodeOutput
        // threadId 留 null：NodeOutputMapper 不持有运行上下文，由 :184 落单后重建补全
        return List.of(AgentStreamEvent.approvalRequired(List.of(), extractApproval(im), null));
    }
    if (!(output instanceof StreamingOutput<?> so)) {
        return List.of();
    }
    ...
}
```

```java
// StreamingAgentExecutor —— 识别在 map() 内完成，:177 只存诊断用末帧，落单在 :184

// v3.4：threadId 与 query 均为 runStream 作用域内的局部变量（N2/N3 的修法）
//   threadId = "ag:" + tenantId + ":" + UUID.randomUUID()   ← 首次链路，在 chatStream 入口生成后透传；
//                                                             resume 链路直接取审批单的 resumeThreadId
//   query    = lastUserText(messages)                        ← 与 graphStream 同一取值函数（§4.3）
String threadId = ...;   // 见 §5.4.3.1 的 runStream 签名改造
String query    = lastUserText(messages);

AtomicBoolean suspended = new AtomicBoolean(false);
AtomicReference<NodeOutput> lastOutput = new AtomicReference<>();   // 仅诊断：打印末帧类型

// :177-182 既有 doOnNext（roundFinishedText 兜底处）追加一行
.doOnNext(output -> {
    lastOutput.set(output);                          // v3.4：仅诊断测量，不承担识别职责
    // ... 既有 roundFinishedText 逻辑不变
})

// :184-199 既有 doOnNext：补全 requestIds，不新增发射路径
.doOnNext(event -> {
    if (cancelled.get()) { throw new CancellationException("client disconnected"); }
    AgentStreamEvent toEmit = event;
    if (event.type() == AgentStreamEventType.APPROVAL_REQUIRED) {
        List<ApprovalFrame> frames = event.frames();
        if (frames == null || frames.isEmpty()) {
            // map() 产出了 APPROVAL_REQUIRED 却不带 frames，说明管道被改坏，必须显式失败
            throw new IllegalStateException("APPROVAL_REQUIRED 缺少 frames");
        }
        // 落单失败必须显式报错，不能静默：否则用户看到「等待审批」却永远批不了。
        // 整批在一个事务内落单，不存在「前 k-1 条已发、第 k 条失败」的半批渲染。
        toEmit = persistApprovalAndRebuild(event, frames, threadId, query);   // query 见 §4.3
        suspended.set(true);
    } else if (event.type() == AgentStreamEventType.ANSWER_DELTA && event.text() != null) {
        answer.append(event.text());
    }
    toEmit = fillToolDuration(toEmit, toolStartNanos);
    Sinks.EmitResult r = sink.tryEmitNext(toEmit);
    ...
})
```

```java
// :209 条件收尾
if (suspended.get()) {
    sink.tryEmitNext(AgentStreamEvent.suspended(threadId));
} else {
    sink.tryEmitNext(AgentStreamEvent.done(buildResult(answer, lastRoundText.get())));
}
sink.tryEmitComplete();
```

#### 5.1.3 分工写死

| 角色 | 职责 | 禁止 |
|---|---|---|
| `NodeOutputMapper.extractApproval` | 识别挂起帧 + **脱敏** + 转成项目自有 `ApprovalFrame` | 不写库、不发事件 |
| `NodeOutputMapper.map` | 对挂起帧产出**一条** `APPROVAL_REQUIRED`，`frames` 字段带整批（已脱敏），`requestIds` 留空 | 不写库、不脱敏（已由 `extractApproval` 完成） |
| `StreamingAgentExecutor:177` | 用 `AtomicReference<NodeOutput> lastOutput` 存末帧（**仅诊断测量**，打印末帧类型；v3.4 起不承担识别职责） | 不解读 `ApprovalFrame` 内容 |
| `StreamingAgentExecutor:184` | 读 `event.frames()` → 整批落单（带 `threadId` 与 `query`）→ 补全 `requestIds` → 走 `:194` 发射；维护 `suspended` | 不直接读 `ToolFeedback.getArguments()`（只消费已脱敏的 `ApprovalFrame`） |

`ApprovalFrame` 为项目自有 record（**单条**，非批量容器）：

```java
/** 单条待审批工具调用。字段名带 redacted 前缀，从类型上阻断误用明文。 */
public record ApprovalFrame(String toolCallId, String toolName, String redactedArguments) {}
```

> v3.1 示例里 `Optional<ApprovalFrame>` 却 `return Optional.of(new ApprovalFrame.Batch(frames))`，且 `ApprovalFrame` 是 3 字段 record（`final`，不可被继承）→ **该示例不可编译**。v3.2 起统一为 `List<ApprovalFrame>`，空列表即「非挂起帧」，批量语义由 `List` 天然承载，不再引入 `Batch` 类型。

#### 5.1.4 「唯一框架类型出口」铁律的现状澄清

`NodeOutputMapper.java:18-19` 声明「全项目唯一允许 import 框架类型的类」，但 `StreamingAgentExecutor.java:12-17` **已经 import 了 6 个 graph 类型**（`CompiledGraph`/`NodeOutput`/`OverAllState`/`RunnableConfig`/`ReactAgent`/`GraphRunnerException`）。v3.1 写「铁律不破」是**对现状的误述**。

正确口径：**铁律现状已被打破，本次改动不扩大扩散面**。`extractApproval` 与 `map` 都放在 `NodeOutputMapper` 内，`StreamingAgentExecutor` 新增代码只消费 `ApprovalFrame`、`AgentStreamEvent` 与既有的 `NodeOutput`，不新增 `InterruptionMetadata` / `ToolFeedback` 的 import。

> **P1 兜底方案已重写（v3.3），并在 v3.4 彻底取消**：v3.2 写「用 `blockLast(...)` 返回值判 `instanceof InterruptionMetadata`」，但 `:205` 的 `blockLast` 作用在 `flatMapIterable(map)` 之后，返回值类型是 `AgentStreamEvent`，该判定**恒 false**，属死代码，已整条删除。v3.3 改为「`:177` 处保存的 `lastOutput`，流终止后判 `lastOutput.get() instanceof InterruptionMetadata`」，但该兜底在 P1 为否时同样不成立：`lastOutput` 是在 `:177` 的 `doOnNext` 内 set 的，而 P1 的否定结论恰是「`InterruptionMetadata` 只作最终值返回、不作流元素」，此时 `onNext` 收不到它，`lastOutput` 只会是最后一个 `StreamingOutput`，判定恒 false。且该判定若写在 executor 需 import `InterruptionMetadata`，与本节「不新增 import」冲突；若收在 `NodeOutputMapper`，executor 又无法据此置 `suspended`。
>
> **v3.4 结论**：P1 不成立 → **直接回退方案 A，不设代码兜底**。`lastOutput` 仅保留为**诊断测量**（打印末帧实际类型写探针日志），不承担识别职责。

### 5.2 挂起时的收尾语义

现状 `ChatController:335-341` 收到 `DONE` 就**无条件** `persistAndEvaluateStreamResult`。v2 说「发 DONE 带 pending 标记」，照做会把半截答案落库。

修订：**挂起时不发 `DONE`**，改发新事件 `SUSPENDED`（流终止事件，与 `DONE`/`ERROR` 三者互斥）：

| 事件 | 含义 | 落库 | 前端 |
|---|---|---|---|
| `DONE` | 正常完成 | 落库 | 结束 |
| `SUSPENDED` | 挂起待审批 | **不落库** | 显示待审批提示条，停止增量渲染，**转入决策轮询**（见 §5.5） |
| `ERROR` | 失败 | 不落库 | 报错 |

`ChatController` 只在 `DONE` 时落库的逻辑**无需改动**（`SUSPENDED` 不是 `DONE`），但 SSE 终止必须由 `StreamingAgentExecutor` 显式 `sink.tryEmitComplete()`（`ChatController` 本身无显式 `complete()`，终止完全依赖 executor 的 `:210/214/217` 三处）。

**前端必须同步改造**：

- `index.html:1159-1161`：`outcome.sawDone === false` 会误报「回答中断，请重试」。改为「收到 `DONE` 或 `SUSPENDED` 均视为正常收尾」。
- `index.html:1174`：`finally` 里 `stopApprovalPolling()` 会停掉 3s 轮询。`SUSPENDED` 分支必须**跳过该调用**，改启动 §5.5 的决策轮询。
- 工具卡状态：挂起时该工具卡停在 `running`，需按 `SUSPENDED` 覆盖为「等待审批」。
- 事件分发是 `if / else if` 链（`index.html:970-994`，全文件无 `switch(`），新增分支插在 `DONE` 之前；未知类型因无 `else` 兜底而被忽略，结论成立但依据是无 else 分支。

### 5.3 `AgentStreamEvent` 结构扩展

现 record 为 6 参（`type/text/toolName/durationMs/status/result`）。新增字段（全部 `@JsonInclude(NON_NULL)`，不影响既有帧）：

| 字段 | 用于 | 说明 |
|---|---|---|
| `requestIds` | `APPROVAL_REQUIRED` | 审批单 id 列表，**与 `frames` 同序等长**。v3.2 的单值 `requestId` 无法承载多工具挂起，已删除 |
| `frames` | `APPROVAL_REQUIRED` | `List<ApprovalFrame>`（`toolCallId`/`toolName`/`redactedArguments`），**已脱敏**，前端直接渲染 |
| `threadId` | `APPROVAL_REQUIRED` / `SUSPENDED` | 决策与续跑的关联键（放 body/query，不作路径参数，见 §5.4.2）。**`APPROVAL_REQUIRED` 上的值由 `:184` 落单后重建时补全，`map()` 内产出时为空**；前端一律以 `SUSPENDED.threadId` 为准 |

> `toolCallId` 与 `argsPreview` 两个 v3.2 字段被 `frames` 取代：`toolCallId` 在 `ApprovalFrame` 内已有，`argsPreview` 的截断由前端按 `redactedArguments` 渲染时处理，服务端不再重复截断（避免「服务端截 200、前端再截」两处口径）。

`AgentStreamEventType` 新增：`APPROVAL_REQUIRED`、`SUSPENDED`。

**破坏面与完整签名（v3.4 写死，Y3）**：record 加 3 字段后共 **9 参**，构造顺序固定为：

```java
record AgentStreamEvent(AgentStreamEventType type, String text, String toolName,
                        Long durationMs, String status, @JsonIgnore AgentResult result,
                        List<String> requestIds, List<ApprovalFrame> frames, String threadId)
```

既有 5 处静态工厂（`AgentStreamEvent.java:29/33/37/41/45`）必须同步补 3 个 `null`，否则编译失败：

| 工厂 | 现状行 | 改为 |
|---|---|---|
| `answerDelta(String text)` | `:29` | `new AgentStreamEvent(ANSWER_DELTA, text, null, null, null, null, null, null, null)` |
| `toolStart(String toolName)` | `:33` | `new AgentStreamEvent(TOOL_START, null, toolName, null, null, null, null, null, null)` |
| `toolEnd(String toolName, Long durationMs, String status)` | `:37` | `new AgentStreamEvent(TOOL_END, null, toolName, durationMs, status, null, null, null, null)` |
| `done(AgentResult result)` | `:41` | `new AgentStreamEvent(DONE, null, null, null, null, result, null, null, null)` |
| `error(String message)` | `:45` | `new AgentStreamEvent(ERROR, message, null, null, null, null, null, null, null)` |

新增 2 个工厂（签名写死，避免 `threadId` 来源口径漂移）：

```java
/** map() 内产出：frames 带整批（已脱敏），requestIds 与 threadId 留空，由 :184 落单后补全 */
public static AgentStreamEvent approvalRequired(List<String> requestIds,
                                                List<ApprovalFrame> frames,
                                                String threadId) {
    return new AgentStreamEvent(APPROVAL_REQUIRED, null, null, null, null, null,
            requestIds, frames, threadId);
}

/** :209 收尾：挂起待审批，不落库 */
public static AgentStreamEvent suspended(String threadId) {
    return new AgentStreamEvent(SUSPENDED, null, null, null, null, null,
            null, null, threadId);
}
```

- `map()` 内调用 `approvalRequired(List.of(), frames, null)`：此时 threadId 尚不可得（`NodeOutputMapper` 不持有运行上下文），**留空**；
- `:184` 的 `doOnNext` 落单后用 `approvalRequired(requestIds, frames, threadId)` **重建**一条完整事件再发射——这是 `APPROVAL_REQUIRED` 携带 `threadId` 的唯一来源；
- 前端不得依赖 `APPROVAL_REQUIRED` 的 `threadId` 做关联，**关联键统一取 `SUSPENDED.threadId`**（§5.5 已如此实现）；`APPROVAL_REQUIRED.threadId` 仅为服务端重建后的冗余字段。

### 5.4 审批与 resume 契约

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

`resume_state` 独立列（`NONE/RUNNING/DONE/FAILED`）+ `resume_attempts INT`，**不复用 `result`**。

> **v3.2 的 `PENDING` 是死枚举（v3.3 删除）**：文档内所有写入点只有 `NONE`（初始/超时）、`RUNNING`（抢占）、`DONE`（续跑成功）、`FAILED`（续跑失败/僵尸回收）四个值，**没有任何一处写 `PENDING`**。保留它会让实现者以为存在「已决策待续跑」的中间态，而实际该语义由 `status='APPROVED' AND resume_state='NONE'` 表达。四态已够用，删除 `PENDING`。
>
> **`resume_attempts` 上限必须显式定义（v3.2 只写「由 §6.5 把关」，但 §6.5 全文无任何上限判断）**：
>
> - 上限值 `MAX_RESUME_ATTEMPTS = 3`，配置项 `approval.max-resume-attempts`，默认 3；
> - 抢占 SQL 的 `WHERE` 追加 `AND resume_attempts < 3`（见 §6.5），达上限则抢占失败、`resumeReady` 返回 false；
> - 达上限后 `GET /decision` 的 `resumeReady` 恒 false，前端在 10 分钟轮询上限时提示「续跑多次失败，请联系管理员」，并给出 `resume_attempts` 数值；
> - 计数在**抢占成功时**递增（不是失败时），避免异常路径漏计导致无限重试。

**状态机同步面清单（v3 只列了影响，未列改动点；照 v3 实施会漏改）**：

| 改动点 | 现状 | 需要做什么 |
|---|---|---|
| `ToolApprovalStatus.java:13-19` | 仅 `PENDING/EXECUTED/DENIED` 三个常量 | **新增 `APPROVED` 常量**（v3.2 漏列此项，照抄会编译不过） |
| `ToolApprovalService.createRequest()` `:66-78` | 硬编码 `req.setStatus(ToolApprovalStatus.PENDING)`（`:73`） | **不改**：GRAPH 单落库时同样是 `PENDING`，只是后续流转目标不同。但需在方法注释说明「GRAPH 单的终态是 `APPROVED`，由整批接口写入」 |
| `ToolApprovalService.approve()` `:147-160` | 直接 `PENDING → EXECUTED` | GRAPH 单改走 `PENDING → APPROVED`；SYNC 单保持原样。按 `approval_mode` 分流 |
| `ToolApprovalService.deny()` `:169-184` | 直接 `PENDING → DENIED` | **不改**：GRAPH 单拒绝后终态同样是 `DENIED`（§5.4.1 已定 `REJECTED → DENIED` 映射），仅需注释说明「GRAPH 单由整批接口调用本方法」 |
| `ToolApprovalService.await()` `:111-116` | 认 `EXECUTED`（放行）/ `DENIED`（拒绝） | 行为不变，但注释需说明「仅 SYNC 通道」 |
| `ToolApprovalController.pending()` `:46-52` | 只按 `tenantId + requesterUserId + status=PENDING` 过滤，**无 `approval_mode` 条件** | 新增可选 `mode` query 参数，不传 = 不过滤（向后兼容），见 §5.4.2 末尾 |
| `ToolApprovalConverger` `:104-108` | `mapper.updateById(row)` 无 status 条件 | 改条件更新 `WHERE id=? AND status='PENDING'`（否则会把已 EXECUTED 的终态覆盖回 DENIED） |
| `ToolApprovalServiceTest` **9 处** | `:105/163/195/213/225/249/288/317/360` 直接赋/断言 `PENDING`/`EXECUTED`/`DENIED`（另有 `:322` 断言文案引用 `EXECUTED`） | SYNC 通道断言保留；新增 GRAPH 通道断言 `APPROVED`。**v3.5 只列了 `:163/213/288/317` 4 处，漏 5 处** |
| `approval-center.html:119-121` `historyStatus` 下拉 | 服务 **doc 发布审批历史** tab（`/api/approvals/history`），与工具审批无关 | **不改**。v3.1 曾把它列入同步面，属错配 |
| `approval-center.html:603/620/623` | `:603` 是 `/api/approvals/history` 的 fetch、`:620` `historyText`、`:623` `historyTagType`，**三者同属 doc 发布历史 tab** | **不改**。v3.5 只登记了 `:620`，漏 `:603`/`:623`；但三者语义一致，本次一并说明，避免实施者误以为是工具审批的状态映射 |
| `approval-center.html:46-71` 工具表格 | 无 status 列，只有工具名/参数/操作按钮 | **新增 status 列** + 按 `approval_mode` 分流文案（GRAPH 单 `APPROVED` 显示「已批准，等待续跑」） |
| `approval-center.html:339/356` 逐行 `/{id}/approve\|deny` 按钮 | 对每行都调逐单接口 | GRAPH 单必须**隐藏这两个按钮**，改为跳转「批量决策」（§5.4.2 整批接口），否则必然 400 |
| `approval-center.html:341` 文案「等待线程继续执行」 | 新链路下线程已释放 | 改为「已批准，请在对话页继续」 |
| `index.html:713-721` 第三套 `PUBLISH_STATUS_TEXT` | 文档**发布态**六态映射（`NONE/PENDING_APPROVAL/PUBLISHING/PUBLISHED/REJECTED/EXPIRED`），与 `ToolApprovalStatus` **完全无关** | **不改**。这是全仓**第三套**状态文案表（另两套是 `approval-center.html` 的 `historyText`/`historyTagType`），必须显式声明不改，否则实施者会以为漏改 |
| `ToolApprovalService` 决策值映射 | 状态用 `APPROVED/DENIED`，但 `ToolFeedback.FeedbackResult` 只有 `APPROVED/EDITED/REJECTED` | **必须显式映射 `DENIED → FeedbackResult.REJECTED`**（v3.1 未写，是 §5.4.3 重建 `InterruptionMetadata` 的隐含前提）。`EDITED` 本方案不使用 |

#### 5.4.2 整批决策接口（D3 已是硬约束，不是待决项）

`validateFeedback` 字节码证明：对每一个需审批 tool_call 都要求匹配到 feedback 且 `result != null`，否则返回 false → `interrupt()` 重新 `buildInterruptionMetadata` 再次挂起。**逐单审批会无限重复挂起 + 重复落 PENDING 单**。故审批必须整批：

```
POST /api/tool-approval/decide
body: { threadId, decisions: [ {toolCallId, decision: APPROVED|REJECTED, reason?} ] }
  → 鉴权：同租户 + 同发起用户（沿用现有校验口径）
  → 校验：decisions 必须覆盖该 threadId 下全部 PENDING 单的 toolCallId，缺一即 400 拒绝
  → 事务内逐单原子 UPDATE ... WHERE id=? AND status='PENDING' AND approval_mode='GRAPH'
  → 返回 R<DecideResult>{ resumeThreadId, total, approvedCount, rejectedCount, resumeReady }
```

**`DecideResult` 字段口径必须与 `ThreadDecision` 统一（v3.6 修 Y6）**：`DecideResult` 用的是 `approvedCount`/`rejectedCount`，`ThreadDecision` 用的是 `approved`/`rejected`（§5.4.2 末表），**同一语义两个名字**。实施时二选一，本方案定为**保留各自命名但显式声明等价**：

| `DecideResult` 字段 | `ThreadDecision` 字段 | 语义 | 来源 |
|---|---|---|---|
| `resumeThreadId` | `threadId` | 同一业务键，`DecideResult` 加 `resume` 前缀以强调「去调 resume 接口时原样回传」 | `tool_approval_request.thread_id` |
| `total` | `total` | 该 threadId 下审批单总数 | `COUNT(*)` |
| `approvedCount` | `approved` | 已批准数（`status='APPROVED'`） | `COUNT(status='APPROVED')` |
| `rejectedCount` | `rejected` | 已拒绝数（`status='DENIED'`） | `COUNT(status='DENIED')` |
| `resumeReady` | `resumeReady` | **两者必须由同一个方法计算**，不得各写一份判定式 | §5.5 的 `isResumeReady(...)` |

> `DecideResult.resumeReady` 与 `ThreadDecision.resumeReady` **必须调用同一个 `isResumeReady(threadId)` 方法**（§5.5），禁止把判定式内联到两个 DTO 的构造处——v3.5 的 `DecideResult` 完全没绑定判定式，实施时极易写成「决策完就 `true`」。

**计数口径必须写死（v3.3，评估意见 R5）**：v3.2 的 `GET /decision` 用 `approved + rejected == total` 作 `resumeReady` 判定，但 DB 四态里是 `DENIED` 不是 `REJECTED`，`ThreadDecision` 也只有 `rejected` 字段。按字面实现时 `rejected` 恒 0 → 判定恒 false → 前端永远等不到续跑。

口径定义（**全文档统一，不再出现第二种写法**）：

| 概念 | DB 值 | API 字段 | 说明 |
|---|---|---|---|
| 待决策 | `status='PENDING'` | `pending` | |
| 已批准 | `status='APPROVED'` | `approved` | |
| 已拒绝 | `status='DENIED'` | `rejected` | **`DENIED` 是 DB 值，`rejected` 是 API 字段名，二者一一对应** |
| 已执行 | `status='EXECUTED'` | `executed` | 仅 SYNC 通道与续跑成功后出现 |
| 总数 | `COUNT(*)` | `total` | |

- 决策请求里用户提交 `decision: APPROVED|REJECTED`（API 词汇），服务端落库时**必须显式映射 `REJECTED → DENIED`**（DB 词汇），与 §5.4.3 的 `DENIED → FeedbackResult.REJECTED` 是**反向**映射，两处都不可省；
- `resumeReady` 判定式统一为 §5.5 的完整式：`total > 0 && pending == 0 && (approved + rejected) == total && resume_state IN ('NONE','FAILED') && resume_attempts < 3`，其中 `rejected` 统计的是 `status='DENIED'` 的行（本节只定义字段口径，判定式以 §5.5 为准，不在此处另写一份）；
- `ThreadDecision` 字段定为 `threadId/approvalMode/total/pending/approved/rejected/executed/resumeState/resumeAttempts/resumeReady`（v3.2 缺 `executed`、`resumeAttempts`，且未列 `threadId`/`approvalMode`；`executed` 仅用于展示，不参与判定——续跑成功后 `total` 与 `approved+rejected` 不再相等，此时 `resume_state='DONE'` 已使 `resumeReady` 判定条件不成立（**不是**「先行短路」，而是判定式里 `resume_state IN ('NONE','FAILED')` 这一项不满足），故 `executed` 无需参与公式）。

  **`ThreadDecision` 的 10 个字段必须逐一列出（v3.7 修 G4）**：v3.6 只在本行文字里串列出字段名，没有字段表，实施时容易漏 `approvalMode`/`resumeAttempts`/`executed` 三个「看起来不参与判定」的字段（它们分别用于前端分流、重试上限提示、成功态展示）：

  | 字段 | 类型 | 来源 | 用途 |
  |---|---|---|---|
  | `threadId` | `String` | `tool_approval_request.thread_id` | 主键回传，前端调 resume 时原样带回 |
  | `approvalMode` | `String` | 同名列 | 前端按 `GRAPH`/`SYNC` 分流文案与按钮 |
  | `total` | `int` | `COUNT(*)` | 展示 |
  | `pending` | `int` | `COUNT(status='PENDING')` | 未决策数 |
  | `approved` | `int` | `COUNT(status IN ('APPROVED','EXECUTED'))` | 与 `DecideResult.approvedCount` 等价 |
  | `rejected` | `int` | `COUNT(status='DENIED')` | 与 `DecideResult.rejectedCount` 等价 |
  | `executed` | `int` | `COUNT(status='EXECUTED')` | **仅展示**，不参与判定 |
  | `resumeState` | `String` | 同名列 | 展示 `NONE/RUNNING/DONE/FAILED` |
  | `resumeAttempts` | `int` | 同名列 | 达 3 时前端提示「续跑多次失败」 |
  | `resumeReady` | `boolean` | `isResumeReady(threadId)` | **唯一判定式**，禁止内联 |

`threadId` 必须放 body，不能作 `@PathVariable`：`sessionId` 由前端任意传入（`ChatController.java:115` 无格式校验），含 `/` 会被 Spring 路径截断、含 `.` 可能被后缀匹配截断，且会污染访问日志。所有涉及 threadId 的新接口一律用 body 或 query。

**v3.2 的 `sessionId` 内嵌方案已废弃（v3.3）**：v3.2 把 `sessionId` 做 URL-safe Base64 后拼进 `threadId`，并给出 `≤ 512` 的长度上限。但 `GraphThread.thread_name` 是 **`VARCHAR(255)`**（`WorkflowDdl.java:110`），v3.2 给 `tool_approval_request.thread_id` 也写 `VARCHAR(255)`——`≤ 512` 与建表语句**直接矛盾**。且 128 个中文字符 Base64 后为 512 字符，加前缀必然超过 255，§7-18「中文 sessionId 正常工作」按 v3.2 必炸。

v3.3 改为**`sessionId` 完全不内嵌**：

```java
// threadId 只含租户与随机 UUID，与 sessionId 内容彻底解耦
// 长度恒定：3 + 19 + 1 + 36 ≈ 45 字符，远小于 VARCHAR(255)
String threadId = "ag:" + tenantId + ":" + UUID.randomUUID();
```

| 校验项 | 规则 | 理由 |
|---|---|---|
| 结构 | `^ag:\d{1,19}:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$` | 段数与字符集由构造规则决定，与 `sessionId` 无关 |
| 长度 | `≤ 64` | 实测构造结果约 45 字符；64 留余量，且远低于 `VARCHAR(255)` |
| 租户一致性 | 第二段解析出的 `tenantId` 必须等于当前请求租户 | 防止跨租户伪造 `threadId` 发起 resume |
| 归属校验 | 反查 `tool_approval_request.thread_id` 必须存在且属于当前用户 | `threadId` 本身不可伪造，但仍需业务归属校验 |

`sessionId` 只落 `tool_approval_request.session_id` 列（原始值，不编码），续跑时直接取列值，**不从 `threadId` 反解**。§7-18 的「含特殊字符正常工作」由**不内嵌**满足，不再需要任何字符白名单或 Base64。

> 代价：`threadId` 与 `sessionId` 失去字段级关联，排查时需查库。已在 `tool_approval_request` 同时落 `session_id` 与 `thread_id` 两列，`WHERE thread_id=?` 即可反查，可接受。

**`sessionId` 入口校验必须加在两个入口（v3.3）**：`ChatController` 有**两个**会话入口——`chat()`（`:107`，非流式）与 `chatStream()`（`:268`，SSE），两处都直接取 `request.getSessionId()`。v3.2 只写「`ChatController` 入口新增校验」，实施时极易只改 `chatStream()`。

- 校验内容：非空、长度 `≤ 128`、字符集不限（因不内嵌 `threadId`，无需限制）；
- 校验位置：抽成 `ChatRequest` 上的 `@Size(max=128)` + `@NotBlank` 约束（两个入口共用同一 DTO，自动覆盖双入口），**不要**在两个方法体内各写一遍；
- 超限返回 400，与既有参数校验口径一致。

**注解写法的唯一口径（v3.6 修 Y4）**：`@Valid` 与 `@Validated` 在这里不是二选一，而是**职责不同**：

| 注解 | 位置 | 作用 | 本方案用法 |
|---|---|---|---|
| `@Validated` | **参数上**（`@RequestBody @Validated ChatRequest req`） | Spring MVC 的**方法参数校验触发器**，等价于 `@Valid`，且支持分组 | ✅ 采用，与先例 `TenantController.java:31` 完全一致 |
| `@Valid` | 参数上 | 同为触发器，但不支持分组 | 可选，与 `@Validated` 互斥使用，**不要两个都加** |
| `@Validated` | **类上** | 开启**方法级**校验（`@NotNull` 等标在方法参数上），对 `@RequestBody` 的级联校验**不是必需** | ❌ 不加。`TenantController` 类上也没有，加了会误开方法级校验，改变其他端点的行为 |

结论：**只在 `chat()`（`:109`）、`chatStream()`（`:270`）与新增的 `resume()` 三处的 `@RequestBody` 前加参数级 `@Validated`，类上不加任何注解**（v3.10 修 C3——v3.9 只登记了前两处，漏了 resume 端点；其 `ResumeRequest.resumeThreadId` 的 `@NotBlank` 若不配 `@Validated` 则永不触发）。v3.5 原文「类上加 `@Validated` + 参数上加 `@Valid`」与先例不一致，且会引入非预期的方法级校验行为，已更正。**resume 端点签名即 `resume(@RequestBody @Validated ResumeRequest request, ...)`，`@NotBlank` 与 `@Validated` 落在同一参数上，`resumeThreadId` 直接取 `request.resumeThreadId()`**（v3.12 修 F3，§9 web 行 ② 明细）。

**旧接口保留**：`POST /{id}/approve`、`POST /{id}/deny` 继续服务 SYNC（MCP）通道，逻辑不变（写 `EXECUTED`/`DENIED` + `wakeUpWaiter`）。两套并存，靠 `approval_mode` 列区分：整批接口只接受 `mode=GRAPH` 的单，逐单接口只接受 `mode=SYNC` 的单，交叉调用返回 400。

**`/pending` 加 mode 过滤的连锁影响（v3.2 新增）**：现有 `ToolApprovalController.pending()` 只按 `tenantId + requesterUserId + status=PENDING` 过滤，**无 `approval_mode` 条件**；`index.html:923-936` 的聊天页 3s 轮询与 `approval-center.html` 的工具表格**调的是同一个 `/pending`**。若直接给 `/pending` 加 `mode=SYNC` 过滤：

| 调用方 | 加过滤后行为 | 处理 |
|---|---|---|
| `approval-center.html` 工具表格（`:46-71`） | 只剩 SYNC 单，GRAPH 单消失 | **新增 `?mode=GRAPH` 的独立 tab**，两 tab 各查各的 |
| `index.html:923-936` 聊天页轮询 | GRAPH 单消失，首次 `SUSPENDED` 到达前的窗口内看不到待审批 | **保持不传 mode（查全部）**，仅用于「有单就提示」，不区分通道 |
| `ToolApprovalService.await` 的 SYNC 等待 | 不受影响（走 `waiters` latch，不查 `/pending`） | 无需改动 |

即：`mode` 为**可选** query 参数，**不传 = 不过滤**（向后兼容），`approval-center` 两个 tab 显式传各自的值。这样既不破坏聊天页，又让工具 tab 能看全。

#### 5.4.3 续跑由新 SSE 请求发起（D1(b)）

```
POST /api/chat/agent/resume   (SSE)
body: { resumeThreadId }
```

服务端：

```java
1) 校验：按 resumeThreadId 反查审批单，全部属于当前租户 + 当前用户（不依赖请求线程残留）
   // 【v3.9 修 Y4；v3.10 修 A2 补取值来源】两个基准必须来自 ResumeCommand 入参，
   // 不得读 TenantContext（Controller 的 finally 已 clear，且本步明确「不依赖请求线程残留」）：
   //   审批单 tenant_id == command.headerTenantId()      （来自 @RequestHeader X-Tenant-Id）
   //   && 审批单 requester_user_id == command.currentUserId()（来自 SecurityUser.getUserId()）
   // 后续步骤改用 DB 快照的 getTenantId() 落库（而非 chatStream 的 verifiedTenantId），
   // 故「DB 值可信」这一前提必须在此处闭环，否则等于把租户来源从请求头悄悄换成 DB。
   // 任一不等 → 抛 AccessDeniedException（由 GlobalExceptionHandler 转 HTTP 403；
   //   不区分「不存在」与「无权」，防探测。出口口径见下方「两条错误出口」）
2) 用审批单的 tenant_id 反查租户拿 schema，构造【完整】快照
   // 构造器 private、非 record，不能 new；必须走公开工厂
   Map<String,Object> snapshotMap = new LinkedHashMap<>();
   snapshotMap.put("tenantId", tenantId);
   snapshotMap.put("tenantCode", tenantCode);
   snapshotMap.put("userId", requesterUserId);      // 来自审批单，不依赖当前线程
   snapshotMap.put("schema", schemaName);
   snapshotMap.put("sessionId", sessionId);         // 来自审批单 session_id 列
   snapshotMap.put("traceId", MDC.get("traceId"));  // v3.4 补：fromMap 读 7 键，缺则续跑日志 MDC 全空
   snapshotMap.put("spanId",  MDC.get("spanId"));
   TenantContextSnapshot snapshot = TenantContextSnapshot.fromMap(snapshotMap);
   if (snapshot == null) throw new IllegalStateException("租户快照重建失败，拒绝续跑");
   snapshot.apply();
   // 不能用 TenantContextSnapshot.of(tenantId, schema)：它只带 tenantId+schema，
   // userId/sessionId 为 null，后续落库会缺字段。
   // 也不能写 new TenantContextSnapshot(...)：7 参构造器是 private（编译失败）。
   // fromMap 的既有生产先例：TenantAwareNodeAction.java:59-66
3) 从 DB 重建完整 InterruptionMetadata：
   ToolFeedback.builder()
       .id(单.toolCallId).name(单.toolName).arguments(单.argsJson)   // argsJson 是落库的脱敏副本
       .result(APPROVED|REJECTED).description(单.result)
       .build()   // 每个需审批 tool_call 一条，一条不缺
4) RunnableConfig rc = RunnableConfig.builder()
       .threadId(resumeThreadId)
       .addHumanFeedback(interruptionMetadata)      // 唯一正确写法（HITL 场景）
       .addMetadata(TenantContextSnapshot.METADATA_KEY, snapshot)
       .build();
   // 禁止 withResume()/resume()：字节码证明二者写入字符串 "placeholder"，
   // HITL hook 的 instanceof InterruptionMetadata 校验必然失败并抛 IllegalArgumentException。
   // 注意：该禁令仅限 HITL 场景，workflow 普通门节点的 .resume() 仍有效。
5) 原 query 从 tool_approval_request.query_text 读出，放进 ResumeStream.queryText
   → 该值同时是续跑后 saveConversation 的 user 消息，**但落库不在 Service、也不在 runStream**：
     由 Service 随 ResumeStream 返回给 ChatController.resume()，由 Controller 的 DONE 回调落库（§9 web 行）
   → **不得**从请求体或 MDC 取
   → 若 query_text 为 null/空 → 直接 IllegalStateException 拒绝续跑（不允许落一条 query 为空的对话）
6) 复用 StreamingAgentExecutor 的既有链路消费续跑流——但**只能调 public 的 `executeStream(...)`，不得直接调 `runStream(...)`**
   → 原有 idleTimeoutSeconds / overallTimeoutMinutes / 背压 全部生效；**DONE 落库不在 `runStream` 内**，由 `ChatController.resume()` 的 `doOnNext(DONE)` 回调完成（**兜底三件套 `.doOnCancel`/`.onErrorResume`/`cancelled` 与 `chatStream()` `:335-348` 逐项对齐**，见 §9 web 行；v3.9 修 Y3——v3.8 此处称「同构」但 §9 只写了 `doOnNext`，名不副实）
   // 前提：executeStream/runStream 必须改造为接收外部 RunnableConfig 与 ResumeInputs，见下方「§5.4.3.1」
   // state 重建（ResumeInputs.rebuild + streamFromInitialNode）只在 graphStream 内发生一次（v3.6 修 R3）
   // TenantStreamContext 必须用 TenantStreamContext.forResume(snapshot) 构造，不得 captureNow()（§6.1.1）
   // ctx 必须作为 executeStream 的第 4 参显式传入（v3.7 修 R4），见下方「ctx 透传」
   // cancelled 必须作为 executeStream 的第 3 参显式传入，取值 = command.cancelled()（v3.10 修 A1）：
   //   Controller 在请求线程构造同一对象并 .doOnCancel(() -> cancelled.set(true))，
   //   Service 只透传、不 new、不替换——否则置位的是孤立对象，StreamingAgentExecutor.java:185
   //   的 cancelled.get() 恒假，客户端断开后仍会跑完并发 DONE 落库半截答案。
   // 后 3 参（streamExecutor / idleTimeoutSeconds / overallTimeoutMinutes）必须与首次链路
   //   共用同一份实例（v3.11 修 D4）：三者是 RagAgentService 的 private 字段且无 getter
   //   （RagAgentService.java:102 / :61 / :94），其中 streamExecutor 由该构造器内
   //   new ThreadPoolExecutor(...) 自建（:143-152），不是 Spring Bean（agent 模块无可注入的流式池 Bean；
   //   全仓唯一的 Executor 类型 @Bean 属 document 模块 DocumentPipelineConfig，语义不同不得复用）。
   //   【v3.12 修 G1】「后 3 参」按 executeStream **现状 7 参**（:137-143）计数；扩容 threadId/baseConfig/resumeInputs
   //   三参后为 10 参，三者不再居末，实施时一律**按实参名定位、不按位置**填这三个 getter 值。
   //   → 给 RagAgentService 补 getStreamExecutor()/getStreamIdleTimeoutSeconds()/getAgentTimeoutMinutes()
   //     三个 public getter，AgentApprovalResumeService 注入 RagAgentService 后取值（§9 Service 行已登记）
   //   → 禁止在 AgentApprovalResumeService 内 new 线程池或另读 @Value：那会让 resume 与首次链路
   //     跑在两个池上，"rag-agent-stream-" 线程命名断言与「流式池容量受控」语义双双失效
7) finally 清理 ThreadLocal（TenantContext + ToolCallRecorder）
   // 与 ChatController.resume() 的 finally 双重清理，实测无害（v3.10 修 C5）：
   //   resume 链路里 graphStream 由池线程执行，靠 ctx.snapshot().setThreadLocals() + restoreTenantContext(ctx)
   //   自建上下文；落库回调自带 snapshot.apply()。两者都不依赖请求线程 ThreadLocal，故任一处清理都不会
   //   影响另一处。保留双重清理是有意的：Service 侧兜住自身异常路径，Controller 侧兜住请求线程。
```

> **两条错误出口必须分开写死（v3.10 修 B1）**：v3.9 同时写了「任一不等 → 403」与「建流前失败必须复用 `streamFailBody(...)`」，二者冲突——`ChatController.java:364-368` 的 `streamFailBody` 是 `ResponseEntity.ok()`，**HTTP 恒为 200**，`code` 只落在 body。按 `chatStream()` 的既有分工（校验失败 `throw`，`:289`/`:305`；只有灰度关闭、池满才 `streamFailBody`，`:275`/`:324`）拆成两条：
>
> | 出口 | 触发场景 | 实现 | HTTP |
> |---|---|---|---|
> | **A. 校验失败** | 审批单不存在 / 跨租户 / 跨用户 / `query_text` 为空 | `throw`（`AccessDeniedException` 或 `IllegalStateException`），由 `GlobalExceptionHandler` 转统一响应体 | 403 / 500（由异常类型决定，**不是 200**） |
> | **B. 降级** | 灰度开关关闭 / 线程池满（`RejectedExecutionException`）/ 熔断打开（`CallNotPermittedException`） | `return streamFailBody(code, msg)` | **200**，`code` 在 body |
>
> §7-31 ① 断言的是**出口 A 的 HTTP status = 403**；§7-33 ① 断言的是**出口 B 的 HTTP 200 + body `code`**，两者不可混用。
>
> **出口 A 的 403 从哪来（v3.11 修 E1）**：不是「agent 模块拿不到 `SecurityContextHolder`」——`company-rag-common/pom.xml:47-52` 有 `spring-boot-starter-security`（compile 域），agent 模块经 common 传递**可以**用。403 的真实来源是 `GlobalExceptionHandler.java:107-110`：`@ExceptionHandler(AccessDeniedException.class)` + `@ResponseStatus(HttpStatus.FORBIDDEN)`，故 Service 只需 `throw new AccessDeniedException(...)`，**不得**在 Service 内手工构造响应体（Service 无 `HttpServletResponse`，也拿不到 `streamFailBody`，那是 Controller 的 private 方法）。

> **query 的来源必须写死（v3.7 修 R1；v3.8 修 N1 补齐传递链）**：v3.6 的 `ResumeInputs.queryText` 是**死字段**——`rebuild(Checkpoint, Map)` 的方法体（§5.4.3.1）从头到尾没有引用它，`ChatController` 也没有 resume 端点，`persistAndEvaluateStreamResult(...)` 的 `query` 参数在 resume 链路无人赋值，**续跑落库的 query 恒为 null，§7-27 必失败**。v3.7 只补了「从哪读」与「谁来落库」，**漏了「怎么从 agent 模块传到 web 模块」**——`executeStream(...)` 返回 `Flux<AgentStreamEvent>`（`StreamingAgentExecutor.java:136-142`），事件模型无 query 字段，`persistAndEvaluateStreamResult` 是 `ChatController.java:385` 的 private 方法，agent 模块无法调用。v3.8 补上传递链：
>
> | 环节 | 取值来源 | 落点 |
> |---|---|---|
> | 首次链路 | `ChatRequest.getQuery()`（`ChatController.chatStream()` 内现有局部变量 `query`，`:329`） | ① `ToolApprovalService.createGraphRequest(..., query)` 落 `tool_approval_request.query_text`；② `persistAndEvaluateStreamResult(...)` |
> | resume 链路（读） | `SELECT query_text FROM {schema}.tool_approval_request WHERE tenant_id=? AND thread_id=? AND approval_mode='GRAPH' LIMIT 1` | `ResumeStream.queryText`（**不再放 `ResumeInputs`**，见 §5.4.3.1） |
> | resume 链路（传） | `AgentApprovalResumeService.resume(...)` 的返回值 `ResumeStream` | 见下方「Service→Controller 的返回契约」 |
> | resume 链路（落） | `ResumeStream.queryText()` | `ChatController.resume()` 的 `doOnNext(DONE)` 透传给 `persistAndEvaluateStreamResult(...)` |
>
> **Service→Controller 的返回契约（v3.8 修 N1，全文唯一口径）**：`AgentApprovalResumeService.resume(...)` **不返回裸 `Flux`**，返回一个同时承载「流 + 落库所需元数据」的 record：
>
> ```java
> package com.company.rag.agent.approve;
>
> /**
>  * resume 链路的返回值：SSE 事件流 + 落库所需的完整元数据。
>  *
>  * <p>为什么不能只返回 {@code Flux<AgentStreamEvent>}（v3.8 修 N1）：agent 模块不能反向依赖
>  * web 模块的 {@code ChatController.persistAndEvaluateStreamResult(...)}，而落库所需的
>  * {@code queryText}/{@code sessionId}/{@code requesterUserId}/{@code snapshot} 在 agent 侧
>  * 才查得到（来自审批单与 DB 租户快照）。故由本 record 一次性带出，Controller 只做「订阅 + 落库」。</p>
>  */
> public record ResumeStream(Flux<AgentStreamEvent> events,
>                            String queryText,                  // 非 null：来自 tool_approval_request.query_text
>                            TenantContextSnapshot snapshot,     // 非 null：第 2 步用 requester_user_id 重建
>                            Long requesterUserId,               // 非 null：审批单上的原发起人
>                            String sessionId) {                 // 非 null：审批单上的会话 id
> }
> ```
>
> 该 record 的**四个字段直接充当** `persistAndEvaluateStreamResult(...)` 的落库元数据（`snapshot`/`requesterUserId`/`sessionId`/`queryText`），另两参各有固定来源：第 1 参 `event.result()` 来自 DONE 事件，第 3 参 `verifiedTenantId` 由 `snapshot.getTenantId()` 派生。Controller 侧无任何「再查一次」或「猜一个」的余地：`doOnNext(event -> if (event.type() == DONE) persistAndEvaluateStreamResult(event.result(), resumeStream.snapshot(), resumeStream.snapshot().getTenantId(), resumeStream.requesterUserId(), resumeStream.sessionId(), resumeStream.queryText()))`。
>
> **取值 API 必须写死（v3.9 修 N1）**：`TenantContextSnapshot` 是 `public final class`（`TenantContextSnapshot.java:16`），**不是 record**，公开 getter 只有 `getTenantId()`（`:167`，返回 `Long`）与 `getSchema()`（`:172`）。**禁止写 record 风格 getter**（`snapshot().tenantId()` / `.userId()` / `.sessionId()`），与 §6.1.1 的事实段同源——v3.6 修 R2 已在此处栽过一次，v3.8 又在新载体上原样复发，故本节显式写死。**JavaBean 风格不受此限**：`getTenantId()`/`getSchema()` 现已存在；`getUserId()`/`getTenantCode()`/`getSessionId()` 由本方案 §6.1.1 方案 A 新增（§9 tenant 行已登记），**新增后方可调用**，不属「编译不过」清单（v3.10 修 B2——v3.9 曾把方案自己要新增的 `.getTenantCode()` 误列入禁止清单）。`queryText`/`sessionId`/`requesterUserId`/`snapshot` 全部来自审批单与 DB 快照，**不信任请求体**（resume 请求体只有 `resumeThreadId`）。**`ChatController` 新增 resume 端点与其落库职责必须登记进 §9**（v3.6 的 §9 只写了「+`/api/chat/agent/resume`」，未写返回类型与落库职责）。
>
> **Service 入参契约（v3.10 修 A1/A2，全文唯一口径）**：`ResumeStream` 只承载**返回值**，**不承载** Controller 侧才有的三个对象。建流点已下沉到 Service（`:730` 第 6 步、§9 Service 行），若 Controller 只传 `resumeThreadId`，则 `cancelled`（取消标志）、`headerTenantId`（鉴权基准）、`currentUserId`（鉴权基准）三者在 Service 内**无来源**——`cancelled` 会变成 Controller 侧孤立对象（`StreamingAgentExecutor.java:185` 的 `cancelled.get()` 恒假，客户端断开后仍继续跑并发 DONE 落库半截答案）；`headerTenantId`/`currentUserId` 则只能退回 `TenantContext` 取值，与第 1 步「**不依赖请求线程残留**」自相矛盾（且 Controller 的 `finally` 会 clear）。故 `resume(...)` 必须收一个显式入参 record：
>
> ```java
> package com.company.rag.agent.approve;
>
> /**
>  * resume 链路的入参：Controller 侧才有的三个对象 + 业务键。
>  *
>  * <p>为什么必须显式传入（v3.10 修 A1/A2）：建流点在 Service 内部，
>  * 而 {@code cancelled} 由 Controller 在请求线程构造并在 {@code doOnCancel} 置位，
>  * {@code headerTenantId}/{@code currentUserId} 是请求级鉴权基准。
>  * 三者都无法在 Service 内自行获得——{@code TenantContext} 在 Controller 的
>  * {@code finally} 已 clear，且第 1 步要求「不依赖请求线程残留」。</p>
>  */
> public record ResumeCommand(String threadId,
>                             Long headerTenantId,     // 非 null：@RequestHeader X-Tenant-Id（已过 JwtAuthenticationFilter）
>                             Long currentUserId,      // 非 null：SecurityUser.getUserId()，与 ChatController.java:295-300 同源
>                             AtomicBoolean cancelled) {}  // 非 null：Controller 构造，Service 透传 executeStream 第 3 参
>
> // Service 签名（唯一入口，不得再有 resume(String) 重载）
> public ResumeStream resume(ResumeCommand command);
> ```
>
> **`ResumeStream` 保持 5 字段不变**——`cancelled` 是**入参**不是返回值，不塞进 `ResumeStream`（否则会牵动「四个落库元数据」口径、§7-27 传递侧断言与 §12 多处表述）。

> **`ctx` 透传职责必须登记（v3.7 修 R4；v3.8 校准行号）**：`TenantStreamContext ctx` 是 `executeStream(...)` 的第 4 参（`StreamingAgentExecutor.java:139`）、`runStream(...)` 的第 5 参（`:160`），`runStream` 第一句 `restoreTenantContext(ctx)`（`:164`）是**池线程恢复租户上下文的唯一来源**——`ContextSnapshot.Scope` 只覆盖 Observation/MDC，5 个租户字段靠 `ctx` 逐字段搬运。但 v3.6 的「必须同步改造的六处签名」表与 §9 的 Service 行**都没提 `ctx`**（v3.7 起该表已扩为七处），实施时 resume 侧极易写成 `TenantStreamContext.captureNow()`：
>
> - `captureNow()` 在 resume 请求线程执行 → `userId` 是**审批操作人**，`sessionId` 是当前请求的（可能为 null）
> - 后果：工具调用记录与落库对话的 `userId` 变成审批人，违反 §7-31「归属原发起人」红线
>
> 故 `AgentApprovalResumeService` 必须构造 `TenantStreamContext.forResume(snapshot)`（`snapshot` 是第 2 步用 `requester_user_id` 重建的那份），并作为第 4 参传入 `executeStream(...)`。§5.4.3.2 的七处表已补第 7 行（`ctx`），P14 已扩为五条断言（含首次侧 `captureNow` 对照与 resume 侧 `userId == requester_user_id`）。

> **`messages` 来源必须写死（v3.5 新增，R3）**：resume 请求体**只有** `resumeThreadId`，**不得**携带 `messages`。首次链路 `graphStream` 里的 `inputs.put("messages", messages)` 无条件覆盖，若 resume 传空列表会把 checkpoint 中的对话历史清空、并把 `DEFAULT_INPUT_KEY` 置空，导致模型在无历史无 query 的状态下续跑。故 §5.4.3.1 的 `graphStream` 改造**必须**区分两条链路：首次链路注入 `messages`，resume 链路**不注入** `messages`（交由 checkpoint 恢复），只注入 `query_text` 用于最终落库。

> **第 5 步的边界必须写死（v3.6 修 R3）**：`AgentApprovalResumeService` 只做上面 1~4 步 + 调 `executeStream(...)`，**不得自己调 `graph.stream` / `streamFromInitialNode` / `saver.get`**。state 重建与 graph 入口调用**只在 `graphStream` 内发生一次**（§5.4.4），否则会绕过 `runStream` 的 SSE 事件流、idle/overall 超时、**`DONE` 事件产出**与背压（落库由 `ChatController.resume()` 的 DONE 回调完成，不在 `runStream` 内，见 §9 web 行）。P15 直防该断点。

> 第 3 步的 `.arguments(单.argsJson)` 是**脱敏副本**。HITL 场景下 `arguments` 只用于 `validateFeedback` 的匹配与日志，工具真实执行使用 state 中的原始 tool_call，因此脱敏副本不影响执行正确性。**v3.4：该风险已由字节码定死为不存在**——`afterModel` 中 `ToolFeedback.getArguments()` 全方法仅 1 处调用（偏移 `:252`），位于 `:225 EDITED` 分支内；本方案只产出 `APPROVED`/`REJECTED`，永不进入该分支，参数不会被 feedback 回填。原「`args_redacted`/`args_raw` 双列重设计」预案已删除，仅保留 §7 的一条回归断言。

#### 5.4.3.1 配置与状态注入链（v3.4 建链，v3.5 补全 `inputs`/`messages` 与真实调用层）

**v3.3 的硬伤**：上面第 4 步构造的 `rc` **没有任何注入入口**。现有 `StreamingAgentExecutor` 的签名是封闭的：

```java
// StreamingAgentExecutor.java:156-163 —— 7 参，无 RunnableConfig、无 threadId
private void runStream(Sinks.Many<AgentStreamEvent> sink, List<Message> messages,
                       String sessionId, AtomicBoolean cancelled, TenantStreamContext ctx,
                       long idleTimeoutSeconds, long overallTimeoutMinutes)

// :269 / :285 —— graphStream 内部自建 config，签名不收外部 config
private Flux<NodeOutput> graphStream(List<Message> messages, String sessionId)
    → graph.stream(inputs, configWithTenantSnapshot(sessionId));

// :294-298 —— threadId 写死 sessionId，metadata 用当前线程 captureNow()
private RunnableConfig configWithTenantSnapshot(String sessionId) {
    return RunnableConfig.builder().threadId(sessionId)
            .addMetadata(TenantContextSnapshot.METADATA_KEY, TenantContextSnapshot.captureNow())
            .build();
}
```

两条路径互斥：复用 `runStream` → `rc` 被丢弃（无 `addHumanFeedback` → HITL 无法恢复；`.threadId(sessionId)` 指向错误 checkpoint；快照用错）；直接调 `graph.streamFromInitialNode(state, rc)` → 丢失 SSE 事件流、`DONE` **事件产出**（落库随之丢失，因落库挂在 Controller 的 DONE 回调上）、`:200` idle / `:205` overall 超时、背压与前端 `sawDone` 收尾（state 重建见 §5.4.4）。

**修订：把 `RunnableConfig` 提升为 `runStream` 的显式入参**，`graphStream` 不再自建 config：

```java
// 改造后签名：新增 threadId、baseConfig 与 inputs 语义开关
private void runStream(Sinks.Many<AgentStreamEvent> sink, List<Message> messages,
                       String sessionId, String threadId,      // ← 新增：本轮 graph 业务键
                       RunnableConfig baseConfig,               // ← 新增：外部构造的 config 模板
                       ResumeInputs resumeInputs,               // ← 新增（v3.5）：null=首次链路，非 null=resume
                       AtomicBoolean cancelled, TenantStreamContext ctx,
                       long idleTimeoutSeconds, long overallTimeoutMinutes)

// graphStream 改为接收 config 与 resumeInputs，不再自建 config
private Flux<NodeOutput> graphStream(List<Message> messages, RunnableConfig config,
                                     ResumeInputs resumeInputs)

// configWithTenantSnapshot 保留为「首次链路」的构造器，新增 threadId 入参
private RunnableConfig configWithTenantSnapshot(String threadId)
    → RunnableConfig.builder().threadId(threadId)
            .addMetadata(METADATA_KEY, TenantContextSnapshot.captureNow()).build()
```

**`inputs` 语义必须显式分叉（v3.5 新增，R1+R3）**。`graphStream` 现有实现是**无条件**写入：

```java
// StreamingAgentExecutor.java:270-271 —— 现状，resume 复用会清空历史
inputs.put("messages", messages);
inputs.put(OverAllState.DEFAULT_INPUT_KEY, lastUserText(messages));
```

resume 时 `messages` 只能来自 checkpoint（§5.4.4），若仍走这段代码，会把 checkpoint 中的对话历史覆盖为空、`DEFAULT_INPUT_KEY` 置空。改造后必须写成：

```java
Map<String,Object> inputs = new LinkedHashMap<>();
if (resumeInputs == null) {                       // 首次链路
    inputs.put("messages", messages);
    inputs.put(OverAllState.DEFAULT_INPUT_KEY, lastUserText(messages));
    return graph.stream(inputs, config);          // 走 stateCreate，自带 keyStrategies
}
// resume 链路：state 完全由 checkpoint 重建，见 §5.4.4
// saver 从同一个 graph 上取（CompiledGraph.compileConfig 是 public final），本类无 saver 字段
BaseCheckpointSaver saver = graph.compileConfig.checkpointSaver()
        .orElseThrow(() -> new IllegalStateException("图未配置 checkpointSaver，无法续跑"));
Checkpoint cp = saver.get(config).orElseThrow(() -> new IllegalStateException("checkpoint 已过期或不存在"));
OverAllState state = resumeInputs.rebuild(cp, graph.getKeyStrategyMap());
return graph.streamFromInitialNode(state, config);
```

**`saver` 的来源必须写死（v3.7 修 R2）**：v3.6 全文出现 `saver.get(rc)` **5 处**（**代码 2 处**：`§5.4.3.1` 与 `§5.4.4` 的 resume 分支；**说明性引用 3 处**：P3′ 断言、§5.4.3 第 5 步边界、§10 风险），但 `StreamingAgentExecutor` **没有 `saver` 字段**——实测其字段只有 4 个（`StreamingAgentExecutor.java:60-67`：`tenantReactAgentProvider`、`recorder`、`nodeOutputMapper`、`meterRegistry`），全类无 `BaseCheckpointSaver` / `compileConfig` / `AgentTenantPostgresSaver` 任何引用，**照 v3.6 写必然编译不过**。二选一，本方案定 (a)：

| 方案 | 写法 | 取舍 |
|---|---|---|
| **(a) 从图取（推荐）** | `BaseCheckpointSaver saver = graph.compileConfig.checkpointSaver().orElseThrow(() -> new IllegalStateException("图未配置 checkpointSaver，无法续跑"))` | `CompiledGraph.compileConfig` 是 **`public final`**（`javap -p` 实证），`CompileConfig.checkpointSaver()` 返回 `Optional<BaseCheckpointSaver>`。**不新增字段、不改构造器**，与「按线程租户就近取实例」的既有风格一致 |
| (b) 注入字段 | `private final AgentTenantPostgresSaver saver;` 加进 `@RequiredArgsConstructor` | 会破坏「saver 由 `ReactAgent.builder().saver(...)`（`AgentFactory.create()` 内调用） 统一注册」的单一路径（§4.2），且 `StreamingAgentExecutor` 变成有状态组件，与现有 4 字段无状态风格不符 |

> **`saver` 必须在 `graphStream` 内就近取**：`graph` 本身也是在此处 `tenantReactAgentProvider.agentFor(...)` + `getAndCompileGraph()` 取得的（`:277-284`），saver 从同一个 `graph` 上取可保证「谁编译的图、谁提供 checkpoint」，不会跨租户串 saver。**不得**在 `executeStream` / `runStream` 提前取（那时还没拿到 `graph`）。

**`ResumeInputs` 的完整契约（v3.6 修 R3，v3.5 只有调用无声明）**：

```java
package com.company.rag.agent.checkpoint;

/**
 * resume 链路的 state 重建载体。
 *
 * <p>职责边界：本类只负责「把 checkpoint 与本轮显式 updates 合并成一个可直接喂给
 * {@code streamFromInitialNode} 的 OverAllState」。**不读 saver、不碰 graph 实例**——
 * checkpoint 由 {@code graphStream} 在调用 {@link #rebuild} 前用 {@code saver.get(rc)}
 * 取好并作为参数传入，全链路只读一次（v3.6 修 R3）。</p>
 */
public record ResumeInputs(Map<String, Object> resumeUpdates) {  // 非 null：本轮显式更新（可为空 Map）

    /**
     * 合并 checkpoint state 与本轮 updates，构造可续跑的 state。
     *
     * <p><b>本类不含任何落库字段</b>（v3.8 修 N1）：v3.7 把 {@code queryText} 放在这里，
     * 但本 record 的消费者只有 {@code graphStream}（state 重建），而落库发生在
     * {@code ChatController.resume()}——agent 模块拿不到 web 模块的 Controller，
     * 字段因此永远读不出去。现改为：落库元数据全部走 {@code ResumeStream}
     * （§5.4.3「Service→Controller 的返回契约」），本 record 只承载 state 重建所需内容。</p>
     *
     * <p><b>方法体只在 §5.4.4 展开一次</b>（v3.7 修 G3）：本处只声明契约与签名，
     * 实现（合并 updates → 强制 Replace → 补 {@code _graph_execution_id_}）见 §5.4.4，
     * 避免同一逻辑两处维护、改一处漏一处。</p>
     *
     * @param checkpoint       {@code saver.get(rc)} 取到的最近 checkpoint，由 {@code graphStream} 传入
     * @param graphStrategies  {@code graph.getKeyStrategyMap()}，由调用方从 CompiledGraph 取
     */
    public OverAllState rebuild(Checkpoint checkpoint, Map<String, KeyStrategy> graphStrategies) {
        // 方法体见 §5.4.4「第 2~4 步」，本处不重复展开（v3.7 修 G3）
        throw new UnsupportedOperationException("实现见 §5.4.4");
    }
}
```

> **本节与 §5.4.4 的分工（v3.7 修 G3）**：v3.6 在 §5.4.3.1 给了 `rebuild` 的完整方法体、又在 §5.4.4 用「第 1~5 步」把同一段逻辑展开第二遍，两处措辞不同（`resumeUpdates` vs `data.putAll(resumeUpdates)`）、有漂移风险。现固定为：**§5.4.3.1 = 契约（record 签名 + 职责边界 + 参数含义），§5.4.4 = 唯一实现展开**。改实现只改 §5.4.4。

> **`resumeUpdates` 的定义（v3.5 全文缺失）**：本轮续跑需要显式写入 checkpoint state 的键值，**通常为空 Map**。本方案不依赖 `addStateUpdate` 通道（节点类型无关，`input()` 只合并已登记策略），若 HITL hook 的 `STATE_UPDATE` 确实产出内容，由 `AgentApprovalResumeService` 收集后放进这里；**`queryText` 不进 `resumeUpdates`**，它只用于落库，走 `ResumeStream`（§5.4.3）。
>
> **state 构造点唯一性（v3.6 修 R3，v3.7 修 G2）**：`saver.get(rc)`、`rebuild(...)` 与 `streamFromInitialNode(...)` **只在 `graphStream` 内各调用一次**。`AgentApprovalResumeService` 只负责「抢占 threadId → 重建 `InterruptionMetadata` → 从 DB 读 `query_text` → 构造 `RunnableConfig`、`ResumeInputs` 与 `TenantStreamContext.forResume(...)` → 调 `executeStream(...)`」，**不读 checkpoint、不调 graph**（v3.6 此处误写「读 checkpoint」，与下段「不得调 `saver.get`」自相矛盾，已删）。§5.4.4 的示例代码是 `graphStream` 内 `rebuild(...)` 与入口调用的展开，不是 Service 侧伪代码。

两条链路各自传什么：

| 链路 | `threadId` | `baseConfig` | `resumeInputs` | `messages` 来源 |
|---|---|---|---|---|
| 首次请求（`chat`/`chatStream`） | `ag:{tenantId}:{UUID}`，在 `chatStream` 入口生成后透传 | **`null`**（由 `executeStream` 兜底调 `configWithTenantSnapshot(threadId)`，见 §5.4.3.2） | `null` | 请求消息（现状） |
| resume（`/api/chat/agent/resume`） | 审批单里的 `resumeThreadId`（不重新生成） | §5.4.3 第 4 步构造的 `rc`（含 `addHumanFeedback(im)` + 从 DB 重建的 `snapshot`） | 非 null，由 `AgentApprovalResumeService` 构造 | **checkpoint state**，请求体不传 |

> `runStream` 内部**不得**再调用 `configWithTenantSnapshot(sessionId)`；`sessionId` 降级为纯业务字段（落 `rag_session` 与 `tool_approval_request.session_id` 列），**不再作 checkpoint 业务键**。这是 N1+N2 的同一个修法：`threadId` 与 `RunnableConfig` 一起从外部注入，一处生成、全程复用。

#### 5.4.3.2 真实调用链与透传职责（v3.5 新增，R2）

v3.4 只登记了 `runStream` / `graphStream` / `configWithTenantSnapshot` 三处 **private** 签名，但 `threadId` 必须在**请求入口**生成、逐层下传。真实链路（实测）：

```
ChatController.chatStream()                    ChatController.java:270（调用点在 :319）
  → RagAgentService.processWithHistoryStream()  RagAgentService.java:250（调用 executeStream 在 :269）
    → StreamingAgentExecutor.executeStream()    StreamingAgentExecutor.java:136-142（public，7 参）
      ── streamExecutor.execute(lambda) ──      StreamingAgentExecutor.java:145-146（异步线程池边界）
        → StreamingAgentExecutor.runStream()    StreamingAgentExecutor.java:156-162（private，7 参）
          → graphStream()                        StreamingAgentExecutor.java:269（现状签名 `(messages, sessionId)`）
```

> **`:145` 不是 `runStream` 的声明行，而是异步边界**：`executeStream` 在 `:145` 调 `streamExecutor.execute(() -> runStream(...))` 后立即返回 `Flux`，`runStream` 真正跑在池线程里。画成同步线性链会让人误以为调用返回时流已消费完。`runStream` 的 private 声明在 `:156-162`，`graphStream` 现状签名是 `(List<Message> messages, String sessionId)`（`:269`），**不是** `(messages, config)`。

**`threadId` 生成点定在 `ChatController.chatStream()`**，理由是：只有它同时掌握 `TenantContext`（租户 id）与本次请求的幂等边界（一次 HTTP 请求 = 一轮对话 = 一个 thread）。`RagAgentService` 只做**透传**，不生成、不改造。

必须同步改造的七处签名（v3.7 起含 `ctx` 行：前六行是「签名/职责改造」，其中第 2~6 行会新增或改写入参；第七行 `ctx` 不改签名，只登记「参数值由谁构造」）：

| 层 | 现状 | 改造 |
|---|---|---|
| `ChatController.chatStream()` | 无 threadId | 生成 `ag:{tenantId}:{UUID}`，传给下一层；同时透传给 `/decision` 与前端（经 `SUSPENDED` 事件） |
| `RagAgentService.processWithHistoryStream(...)` | `(history, userMessage, cancelled)` | 增 `String threadId` |
| `StreamingAgentExecutor.executeStream(...)` | public 7 参 | 增 `String threadId`、`RunnableConfig baseConfig`、`ResumeInputs resumeInputs`（首次链路两者均为 `null`，**由 `executeStream` 兜底构造 config**，见下方「首次链路 config 构造点」） |
| `StreamingAgentExecutor.runStream(...)` | private 7 参 | 同上 |
| `StreamingAgentExecutor.graphStream(...)` | `(messages, sessionId)` | 改为 `(messages, RunnableConfig config, ResumeInputs resumeInputs)`，且 `inputs` 分叉（首次注入 `messages`+`DEFAULT_INPUT_KEY`；resume 不注入 `messages`，走 `streamFromInitialNode`，§5.4.4） |
| `StreamingAgentExecutor.configWithTenantSnapshot(...)` | 入参 `sessionId`（`:294-298`） | 改为 `threadId`（无参重载 `:304` **不改**，仍服务阻塞链路 `:85`，§6.1.2） |
| `TenantStreamContext`（`ctx`） | 第 4 参，**v3.6 漏登记** | **不新增参数，但必须登记职责**（v3.7 修 R4）：resume 侧由 `AgentApprovalResumeService` 用 `TenantStreamContext.forResume(snapshot)` 构造后传入，**严禁 `captureNow()`**（否则 `userId` 变审批操作人）。首次侧沿用现有产物——`TenantStreamContext.captureNow()` 的**唯一生产调用点**是 `RagAgentService.java:267`（v3.8 修 Y2：v3.7 误写为「`ChatController.chatStream()` 现有 `captureNow()` 产物」；`ChatController.java:207`/`:329` 调的是**另一个类** `TenantContextSnapshot.captureNow()`，同名不同类，只产出 metadata 快照、不构造 `ctx`） |

> **`ctx` 为什么必须单独成行（v3.7 修 R4）**：上表其余 6 行改的是「签名或职责」，`ctx` 行改的是「参数值谁构造」。二者错法不同——前者漏了编译不过（有编译期保护），后者漏了**编译通过但语义错**（`captureNow()` 与 `forResume()` 同类型同签名），只能靠 §7-31 与 P14 的 `userId == requester_user_id` 断言兜住。这是本表唯一「静默错」的项，必须显式登记。

**首次链路 config 构造点必须写死（v3.6 修 R1）**：`configWithTenantSnapshot` 是 **private**（`:294`/`:304`），`ChatController` 与 `RagAgentService` 都无法调用；若首次链路也要求外部传入 `baseConfig`，则**普通对话（不只是 resume）的 `RunnableConfig` 无人构造**。因此兜底责任落在 `executeStream`：

```java
// executeStream 内，提交到线程池之前
RunnableConfig effectiveConfig = (baseConfig != null)
        ? baseConfig                              // resume：外部已带 addHumanFeedback + DB 重建快照
        : configWithTenantSnapshot(threadId);     // 首次：此处兜底构造，captureNow() 取请求线程快照
```

这样三条链路职责唯一：

| 链路 | `baseConfig` | `resumeInputs` | config 构造者 |
|---|---|---|---|
| 首次请求（`chat`/`chatStream`） | `null` | `null` | **`executeStream` 兜底**调 `configWithTenantSnapshot(threadId)` |
| resume（`/api/chat/agent/resume`） | 非 null（含 `addHumanFeedback(im)` + DB 重建快照） | 非 null | `AgentApprovalResumeService` |

> 原文 `:773` 的「后两者为 `null`/`configWithTenantSnapshot(...)`」歧义表述**已删除**：首次链路 `baseConfig` 恒为 `null`，config 由 `executeStream` 兜底构造，不由调用方传入。

**单测影响面（实测，必须同步改）**：签名扩参会让所有既有 matcher 失配，**按调用点分类计数**（v3.6 修 R4，原「合计 12 处」严重漏算）：

| 文件 | 模块 | 命中 | 性质 |
|---|---|---|---|
| `StreamingAgentExecutorStreamTest.java` | agent | `executeStream(` **5 处**（`:115/247/273/307/335`） | 直接调用被测方法 |
| `RagAgentServiceStreamTest.java` | agent | `processWithHistoryStream(` **7 处**（`:96/113/127/139/154/172/187`） | 直接调用被测方法 |
| `RagAgentServiceStreamTest.java` | agent | `executeStream(` **9 处**（`:88/123/135/149/159/169/174/181/192`，**6 处 `when` + 3 处 `verify`**） | mock matcher，7 参扩参后失配 |
| `ChatControllerStreamTest.java` | **web（跨模块）** | `processWithHistoryStream(` **11 处**（`:100/112/122/134/145/154/164/170/247/278/321`，**7 处 `when` + 4 处 `verify`**） | mock matcher，3 参扩 4 参后失配 |

**合计 32 处调用点/matcher 必须同步改**，其中 `ChatControllerStreamTest` 在 **web 模块**，v3.5 完全未列。

main 侧调用点同样必须改（否则编译失败）：

| 文件 | 行 | 现状 | 改造 |
|---|---|---|---|
| `ChatController.java` | `:319` | `processWithHistoryStream(historyMessages, request.getQuery(), cancelled)`（3 实参） | 补 `threadId`（第 4 实参） |
| `RagAgentService.java` | `:269` | `executeStream(...)`（7 实参） | 补 `threadId`、`baseConfig`、`resumeInputs`（首次传 `null, null`） |

> `when(...processWithHistoryStream(any(), anyString(), any()))` 在签名扩为 4 参后**直接编译失败**，`executeStream` 的 7 参 matcher 同理。**验收门槛由 `mvn -o compile` 改为 `mvn -o test-compile` 全绿**（§11 已同步）。

**注释口径必须同步改**：`StreamingAgentExecutor` 现有注释仍写「`sessionId` 作为 graph `threadId`」，与本节「`sessionId` 降级为纯业务字段」直接冲突，实施时必须一并更正，否则下一个维护者会按旧注释改回去。

> **§9 改动清单必须同步登记这七处签名改造（含 `ctx`）+ 三个测试类（共 32 处调用点）+ main 侧 2 处调用**，否则实施时必漏。

#### 5.4.4 续跑所需状态的重建来源（v3 此处有两处硬错，v3.1 重写）

`saveConversation(tenantId, sessionId, userId, query, answer, context, tokensInput, tokensOutput, latencyMs)` 共 9 参（`RagSessionServiceImpl.java:74`），且 `answer`/`toolStartNanos`/`lastRoundText` 都是 `runStream` 局部变量（`StreamingAgentExecutor.java:166-172`）。resume 请求里没有原 query 与 messages，必须明确来源：

| 需要的东西 | 来源 |
|---|---|
| `query`（落库用） | 挂起时把原 query 落 `tool_approval_request.query_text` 新列；resume 时由 `AgentApprovalResumeService` 读出并放进 `ResumeStream.queryText`（**不进 state、不进 `ResumeInputs`**，v3.8 修 N1） |
| `messages`（对话历史） | **只从 checkpoint state 恢复**；resume 请求体不携带，`graphStream` 的 resume 分支不得注入（§5.4.3.1） |
| `state`（graph inputs） | **`streamFromInitialNode` + 自建 `OverAllState`**，见下方「state 重建」 |
| `answer` | 续跑流的 `StringBuilder` 累加，与首次请求一致 |
| `tokensInput` / `tokensOutput` / `latencyMs` | 续跑链路自身重新统计；跨挂起点无法累计（见下方「删除项」） |

**state 重建（v3.5 重写：三条路径实测，v3 与 v3.4 的配方均不可直接照搬）**

v3 写「`graph.stream` 的空 inputs + `addStateUpdate` 合并 checkpoint state 是唯一可行路径」，v3.4 改为「手工合并 + `graph.addKeyStrategy(...)` + `graph.stream(merged, rc)`」。**v3.4 的示例代码在框架 API 上编译不过**，必须重写。

**实测的 API 事实（`graph-core 1.1.2.2`，javap 全量核对）**：

| 事实 | 证据 |
|---|---|
| `StateGraph` **没有** `addKeyStrategy` 方法，**也没有** `stream(...)` 方法 | `javap` 全量方法列表：只有 `addNode`/`addEdge`/`addConditionalEdges`/`compile`/`getKeyStrategyFactory`/`getGraph` |
| `CompiledGraph` **没有** `stream(OverAllState, RunnableConfig)`，只有 `stream(Map, rc)` 与 `streamFromInitialNode(OverAllState, rc)` | `CompiledGraph` 方法列表 |
| `stream(Map, rc)` 内部即 `streamFromInitialNode(stateCreate(map), rc)` | `CompiledGraph.stream(Map,RunnableConfig)` 字节码 `:3` → `stateCreate`，`:7` → `streamFromInitialNode` |
| `stateCreate(map)` 会注入 `_graph_execution_id_` 并套 `getKeyStrategyMap()` | 同方法字节码 `:13-58` |
| `messages` 的 KeyStrategy 是 **`AppendStrategy`**（不是 `ReplaceStrategy`） | `ReactAgent.buildMessagesKeyStrategyFactory` 的 lambda 字节码 `:55-69`：`messages → new AppendStrategy()` |
| `initializeFromResume` 对 checkpoint state 调 `input(...)`，`input()` 按**已登记策略**逐键合并 | `GraphRunnerContext.initializeFromResume` 字节码 `:146-156`；`OverAllState.input` 字节码 `:15-50`（`filter(keyStrategies::containsKey)`） |

**由此推出的关键结论（v3.4 与评审都漏了；v3.13 收窄适用范围）**：若按「`merged = cp.getState().data()` + 完整 keyStrategies + `stream(merged, rc)`」实现，`initializeFromResume` 会拿**已含 messages 的 state** 再 `input(cp.getState())`，而 `messages` 是 `AppendStrategy` → **checkpoint 里的 messages 被 append 第二次，消息翻倍**。且「messages 不丢失」这条断言**仍会通过**（消息确实在，只是多了一份），P4′ 若只断言「不丢失」抓不到。

> **该翻倍结论只对「基座已含 messages」的路径成立**（v3.13 修正）：上面说的 `merged = cp.getState().data()` 正是这种基座。(b) 路径 `stream(cp.getState(), rc)` 同理——P4′ 实测 `before=2, after=5`，确实翻倍。但自建**空** `OverAllState` 后 `input(cp.getState())` 的基座为空，P4‴ 实测 `2 → 2, identical=true`，**不翻倍**。v3.5 把「翻倍」当成 APPEND 的普遍属性、进而要求全量改 REPLACE，是过度推广，已撤销。

**修订（v3.13，P2c/P4′/P4″/P4‴ 四项探针实测后重写）：固定走 `streamFromInitialNode` + 自建空 state + 保留图原生策略（含 `AppendStrategy`）**：

> **v3.5~v3.12 的「所有 `AppendStrategy` 键强制改 `ReplaceStrategy`」方案已被证伪，必须撤销。** 两组实测证据（`AgentFrameworkHooksProbeTest`，AF 1.1.2.2 + GC 1.1.2.2 运行时 classpath）：
>
> | 探针 | 实测输出 | 结论 |
> |---|---|---|
> | P4‴ | `checkpointMessages=2 rebuiltAfterInput=2 identical=true` | 自建**空** `OverAllState` 后 `input(cp.getState())`，APPEND 的基座为空 → **不翻倍**。spec 原「APPEND 必然翻倍」的前提只对 (b) 路径成立 |
> | P2c | APPEND：REJECTED 后 `toolHits=0`；REPLACE：`ClassCastException: RemoveByHash cannot be cast to Message`（`ReactAgent.java:801`） | 强制 REPLACE 会让 HITL **直接崩溃** |
> | P4″ | 空 Map 续跑 `ok, before=2, after=4, toolHits=0`；自建 state+REPLACE 续跑 `FAILED: ClassCastException` | 真实带 feedback 的续跑语义下，REPLACE 不可用 |
>
> **REPLACE 崩溃的根因**：`HumanInTheLoopHook.afterModel` 会往 messages 追加 `RemoveByHash` 标记，靠 `AppendStrategy`/`AppenderChannel` 在合并时**消费**该标记以剔除被拒的 tool_call 消息（框架原生 HITL 设计）。改成 `REPLACE` 后标记不被消费、原样留在 list 里，`ReactAgent.makeModelToTools` 下一轮强转 `Message` 即抛 `ClassCastException`。**这是框架契约，不是可绕过的实现细节。**
>
> 因此正确配方是「**别动策略表**」：图策略是什么就用什么，`input()` 在空基座上按 APPEND 合并即幂等。下面第 3 步据此改写。

> **本段是 `ResumeInputs.rebuild(...)` 的实现展开，且 `rebuild(...)` 只在 `graphStream` 的 resume 分支被调用一次**（v3.6 修 R3）。`AgentApprovalResumeService` 只构造 `RunnableConfig` 与 `ResumeInputs`（§5.4.3.1），`saver.get(rc)` 与 `graph.streamFromInitialNode(...)` **都只在这里出现一次**；Service 侧不得复制本段代码。

```java
// ==== 第 1 步 = graphStream(...) 的 resume 分支（全链路唯一一次 saver 读取）====
// ==== 第 2~4 步 = ResumeInputs.rebuild(checkpoint, graphStrategies) 的方法体 ====
// ==== 第 5 步 = graphStream(...) 的 resume 分支 ====

// 1) 读最近 checkpoint（按 threadId）—— 全链路唯一一次 saver 读取
//    saver 的获取方式见 §5.4.3.1（graph.compileConfig.checkpointSaver()），本段不重复
Checkpoint cp = saver.get(rc).orElseThrow(() -> new IllegalStateException("checkpoint 已过期或不存在"));

// 2) 起点数据 = checkpoint state + 本轮显式 updates，不得丢键
Map<String,Object> data = new LinkedHashMap<>(cp.getState());
data.putAll(resumeUpdates);

// 3) 策略表：**原样复制图自身的策略，不得改写**（v3.13 撤销 v3.5~v3.12 的强制 REPLACE）
//    依据 P4‴：自建 state 是空基座，input(cp.getState()) 走 AppendStrategy 时基座为空，
//    实测 checkpoint 2 条 → 重建后仍 2 条且内容 identical，故不存在「翻倍」。
//    依据 P2c/P4″：把 AppendStrategy 改成 ReplaceStrategy 会让 HITL 的 RemoveByHash 标记
//    无法被 AppenderChannel 消费，ReactAgent.makeModelToTools 强转 Message 时抛
//    ClassCastException（ReactAgent.java:801），续跑直接失败。
//    input() 只合并已登记键，故仍必须全量登记图策略，否则 messages 会被静默丢弃。
Map<String, KeyStrategy> strategies = new HashMap<>(graph.getKeyStrategyMap());

// 4) 补齐 streamFromInitialNode 跳过的 stateCreate 职责（P7′）
//    v3.7 修 G8：putIfAbsent 实际恒不生效——checkpoint state 里**已经有**该键
//    （首次链路 stateCreate 注入并随 checkpoint 持久化），故续跑会**复用首次的 execution id**。
//    这是期望行为（同一条 graph 执行跨挂起点视为一次执行，观测/指标不分裂），
//    改为显式写法以消除「以为会新生成」的误解；仅在极端情况（旧 checkpoint 缺该键）才新生成。
if (data.get("_graph_execution_id_") == null) {
    data.put("_graph_execution_id_", UUID.randomUUID().toString());
}
strategies.put("_graph_execution_id_", new ReplaceStrategy());

OverAllState state = new OverAllState(data).registerKeyAndStrategy(strategies);

// 5) 绕过 stateCreate 的续跑入口（rc 已带 addHumanFeedback，initializeFromResume 会接管）
graph.streamFromInitialNode(state, rc);
```

> **「从初始节点续跑」这个说法不准确，必须纠正（v3.6 新增）**：`streamFromInitialNode` 只是「**跳过 `stateCreate` 的入口**」，恢复后**实际起点由 checkpoint 决定**，不是重跑整条图。`GraphRunnerContext.initializeFromResume` 字节码 `:137-143` 把 `nextNodeId` 设为 `checkpoint.getNextNodeId()`、`:159-165` 把 `resumeFrom` 设为 `checkpoint.getNodeId()`。若按字面理解成「从 START 重跑」，会误判重复执行风险与 token 消耗。全文凡「从初始节点续跑」一律理解为「从 checkpoint 记录的下一节点续跑」。

> **为什么「保留 APPEND」不会丢 messages、也不会翻倍（v3.13 重写，替换 v3.5 的 REPLACE 论证）**：两个方向各自有独立的失败模式，必须分开看。
>
> | 做法 | 丢历史？ | 翻倍？ | 结论 |
> |---|---|---|---|
> | 不登记 `messages` 策略 | **会**——`input()` 只合并已登记键，未登记的键被静默丢弃 | 否 | ❌ 不可用 |
> | 登记为 `ReplaceStrategy` | 否 | 否 | ⚠️ 仅在「基座为空」时可用；但会破坏 HITL（P2c） |
> | **登记为图原生 `AppendStrategy`（本方案）** | 否——已登记，`input()` 会合并 | 否——基座为空，append 等价于整体写入（P4‴ 实测 `identical=true`） | ✅ 采纳 |
>
> 「翻倍」只在**基座已含 messages** 时发生，即 `stream(cp.getState(), rc)` 路径（框架内部先 `stateCreate(map)` 再 `input(cp.getState())`，基座已含一份）。本方案自建的是**空** `OverAllState`，不构成该前提。P4′ 仍须断言 `messages.size()` 与挂起前完全相等——断言保留，只是实现手段从「改策略」变成「空基座」。

> **`_graph_execution_id_` 不能省，但「新生成」的预期必须纠正（P7′，v3.7 修 G8）**：`streamFromInitialNode` 不经过 `stateCreate`，不注入该键。`GraphObservationLifecycleListener.startGraphObservation` 第一句就是取该键、为 null 直接 `return`（字节码 `:0-16`），**不报错但整条 graph 观测（含 span 与指标）被静默跳过**。续跑链路会因此丢失可观测性，与 §6.4 的 trace 串联要求冲突。
>
> **但 v3.6 写的 `putIfAbsent(..., UUID.randomUUID())` 恒不生效**：首次链路走 `stateCreate` 时该键已被注入，并随 checkpoint 一起持久化；`rebuild` 拿到的 `data` 里**已经有值**，`putIfAbsent` 什么都不做 → **续跑实际复用首次的 execution id**。v3.6 的措辞让人以为每次续跑都会新生成 id，与运行时行为相反。修订为：
>
> | 期望语义 | 是否采纳 | 说明 |
> |---|---|---|
> | **复用首次 execution id（定为本方案行为）** | ✅ | 同一条 graph 执行跨挂起点视为一次执行，`startGraphObservation` 的 span 与指标不分裂；`_graph_execution_id_` 的用途是「关联一次 graph 运行」，挂起-续跑本就是同一次运行的暂停与继续 |
> | 每次续跑新生成 id | ❌ | 会让一次业务上连续的执行产生 N 个 execution id，观测侧无法把「挂起前」与「续跑后」的 span 归到同一次运行 |
>
> 因此 §7-30 的断言必须**双向**：① 续跑后该键**非空**（保证观测不被跳过）；② 该键**等于挂起前的值**（保证复用，不是误生成新 id）。只断言「非空」无法区分两种实现。

> **`streamFromInitialNode` 的另一处差异**：它不套 `compileConfig.getStore()`，`OverAllState` 的 store 为 null。本方案不使用 store，无影响；若将来启用 store 需回到 `stream(Map, rc)` 路径。

> agent 侧 HITL hook **确实实现 `InterruptableAction`**，与 workflow 的普通门节点不同，`STATE_UPDATE` 通道**可能**生效；但「`input()` 只合并 `keyStrategies`」与节点类型无关。故 updates 仍必须显式并入 `data`（第 2 步），不依赖 `addStateUpdate`。

> **与 `WorkflowInstanceService.resumeState` 的差异必须写明（v3.13 更新）**：workflow 侧走的是 `invokeAndGetOutput(OverAllState, rc)`，其内部同样不经过 `stateCreate`；workflow 图**没有 messages 键**，故既不存在 append 翻倍问题，也不存在 HITL 的 `RemoveByHash` 消费问题，其「先全 Replace、后用图策略覆盖」的写法可以照用。agent 侧**不能照抄**：`messages` 上同时挂着「APPEND 合并语义」，强制 REPLACE 会破坏 HITL 标记消费（P2c 实测崩溃）。agent 侧的正确做法是**原样复制 `graph.getKeyStrategyMap()`**，不做任何改写。

**删除项（v3 虚构的数据载体）**

v3 写「跨挂起点的累计值由 `ToolCallRecorder` 保留（挂起时不 `clearRecords`，改为 resume 成功后清理）」。实测不成立：

- `ToolCallRecorder.java:26` 是 `ThreadLocal<List<ToolCallRecord>>`，`:121-122` `clearRecords()` 即 `remove()`；
- `StreamingAgentExecutor.java:218-222` 的 `finally` **无条件**调用（正常/取消/异常三条路径全覆盖），单测 `StreamingAgentExecutorStreamTest.java:280/297` 均断言 `verify(recorder).clearRecords()`；
- resume 是新 HTTP 请求 → 新 Tomcat 线程 → 新池任务线程，ThreadLocal 必然为空；不清理只会造成线程池复用串号（正是 `:117-120` 注释要防的）；
- `ToolCallRecord.java:16-21` **根本没有** `tokensInput/tokensOutput/latencyMs` 字段；`ChatController.java:180/405` 落库后三参本来就是 `null, null, null`。

**结论**：该行删除。跨挂起点的 token/latency 统计本次**不做**，落库仍传 `null`（与现状一致）。若将来需要，须新增 DB 列并在 `tool_approval_request` 上累计，属独立需求。

### 5.5 前端 resume 触发链（v3 缺失，v3.1 新增）

v3 定义了服务端 `POST /api/chat/agent/resume`，但**没有定义「何时发起」**，导致端到端断链：

- 聊天页 3s 轮询 `GET /api/tool-approval/pending`（`index.html:923-936`），该接口恒过滤 `status=PENDING`（`ToolApprovalController.java:46`），决策完成后列表变空，**前端无法区分「还没批」与「已批完」**；
- 前端只消费 `toolName`（`index.html:916-921`），**不消费 status / 决策结果 / threadId**；
- 审批动作发生在**另一个页面** `approval-center.html:338-347`，批准后只 `ElMessage` + `loadToolPending()` 刷新本页，无跨页通知（无 `postMessage` / WebSocket / `storage` 事件）。

结果：用户批准后，聊天页永远停在「等待审批」，resume 永不发起。

**修订：新增决策状态查询接口 + 聊天页轮询切换**

```
GET /api/tool-approval/decision?threadId=T
  → 鉴权：同租户 + 同发起用户
  → R<ThreadDecision>{
        threadId,
        approvalMode,          // GRAPH
        total, pending, approved, rejected, executed,
        resumeState,           // NONE/RUNNING/DONE/FAILED（无 PENDING，见 §5.4.1）
        resumeAttempts,        // 已达上限时前端提示「续跑多次失败」
        resumeReady            // 见下方判定
    }
```

`resumeReady` 判定（服务端计算，前端不自己拼）。**判定式只允许存在一份实现**，即 `ToolApprovalService.isResumeReady(String threadId): boolean`（v3.6 修 Y6）：

```
resumeReady = total > 0
           && pending == 0
           && (approved + rejected) == total
           && resume_state IN ('NONE','FAILED')
           && resume_attempts < 3
```

> **`isResumeReady` 是唯一实现点（v3.6 修 Y6）**：`DecideResult.resumeReady`（§5.4.2 的 `POST /decide` 返回值）与 `ThreadDecision.resumeReady`（本节的 `GET /decision` 返回值）**必须调用同一个 `isResumeReady(threadId)`**，禁止把上面这段条件内联到两个 DTO 的构造处。实现时 `DecideResult` 侧不应「决策成功后直接置 true」——它同样要回查 DB 状态，因为可能只决策了部分单（校验应拦住，但兜底仍走同一判定）。

其中 `rejected` 统计 `status='DENIED'` 的行（映射口径见 §5.4.2 表格）。最后一项 `resume_attempts < 3` 是 v3.3 新增的硬闸门——v3.2 把重试上限的把关责任推给 §6.5，而 §6.5 并无任何上限判断，等于没有上限。

即：**全部决策完成（含全拒绝）且尚未续跑/续跑失败可重试**。全拒绝也必须 resume——`validateFeedback` 需要拿到 REJECTED 反馈才能让 graph 走完并 release thread；不 resume 会留下孤儿 checkpoint。

> `RUNNING` 若因进程崩溃永久停留，由 §6.6-4 的僵尸回收任务按 `resume_started_at` 超 5 分钟置 `FAILED`，届时 `resumeReady` 自动恢复为 true（前提 `resume_attempts < 3`）。前端第 4 步的「正在继续执行」必须带超时兜底，不能无限等待。

**聊天页逻辑**：

1. 收到 `SUSPENDED`（带 `threadId`）→ 停掉 `/pending` 轮询，启动 `decision` 轮询（3s）。
2. `resumeReady === true` → 停轮询，自动发起 `POST /api/chat/agent/resume`（body `{resumeThreadId}`，带 `X-Tenant-Id` 与 JWT），复用现有 SSE 消费逻辑渲染续跑答案。
3. `resumeState === 'DONE'` → 结束（答案已由 `ChatController.resume()` 的 DONE 回调落库）。
4. `resumeState === 'RUNNING'` → 显示「正在继续执行」。
5. `resumeAttempts >= 3` → 立即停轮询，提示「续跑多次失败（已尝试 3 次），请联系管理员」。**不能只在 10 分钟上限时才提示**，否则用户白等。
6. 轮询上限（如 10 分钟）→ 提示「审批已超时，请重新提问」，停轮询。

**跨页场景**：审批在 `approval-center.html` 完成、聊天页在等——无需跨页通知，聊天页轮询 `decision` 接口即可感知。**decide 与 resume 不要求同一浏览器会话**（resume 只依赖 `resumeThreadId` + 服务端鉴权）。

**`approval-center.html` 改动**：GRAPH 单的 `APPROVED` 文案改为「已批准，等待续跑」（见 §5.4.1 同步面清单），并在列表项提示「请在对话页查看继续执行的结果」。

## 6. 跨租户与数据正确性专项

### 6.1 租户上下文传播（v3 有两处事实错误，此处纠正）

- **发起侧**：`StreamingAgentExecutor.configWithTenantSnapshot()` 已把 `TenantContextSnapshot` 放进 metadata，框架工具节点可恢复。
- **落单侧**：`doOnNext` 与 `blockLast` 同线程（全链路无 `subscribeOn/publishOn`），`restoreTenantContext(ctx)` 已生效，`createGraphRequest` 取当前上下文成立。但**必须用探针断言**（§8 P1 附带），因为框架工具节点确实跑在 `boundedElastic-*`（`AggregatedToolCallbackProvider.java:146-151` 注释），挂起帧的产出线程需实测确认。

#### 6.1.1 resume 链路的 `TenantStreamContext` 优先级（v3.5 新增，Y4′）

`runStream` 现在有两条与租户上下文相关的动作，resume 时**二者会互相打架**：

```java
// StreamingAgentExecutor 内，runStream 起始处
ctx.snapshot().setThreadLocals();      // 用 TenantStreamContext 恢复（含 MDC）
restoreTenantContext(ctx);             // 用 ctx 的 5 个字段重建 TenantContext
```

`TenantStreamContext.captureNow()` 捕获的是**调用方线程**的上下文。resume 是新的 HTTP 请求，若沿用首次链路的写法在 resume 请求线程 `captureNow()`，得到的是 resume 请求自己的 `TenantContext`（`userId` 为**当前操作人**，不一定是原发起人；`sessionId` 可能为空）。

**必须写死的优先级**：

| 字段 | resume 时的来源 | 理由 |
|---|---|---|
| `schema` / `tenantId` / `tenantCode` | **审批单 + 租户表**（DB 重建），**不取** `captureNow()` | 跨租户红线：必须以审批单归属为准，不能信请求头 |
| `userId` | **审批单 `requester_user_id`（实体字段 `requesterUserId`）**，**不取** `captureNow()` | 续跑产生的工具调用与落库必须归属原发起人，否则审计链断裂 |
| `sessionId` | **审批单 `session_id` 列** | 同上 |
| `ContextSnapshot`（Observation + MDC） | **必须取 resume 请求自己的**（`ContextSnapshot.captureAll()`） | Observation 上下文不可跨请求伪造；MDC 取 resume 当前值即可（§6.4 已说明不承诺跨 trace 串联） |

即 resume 的 `TenantStreamContext` **不能**用 `captureNow()` 整体构造，必须新增一个显式工厂。

**先明确一个事实（v3.6 修 R2）**：`TenantContextSnapshot` 是 `public final class`（`:16`），**不是 record**，且当前只有 2 个 getter —— `getTenantId()`（`:167`）、`getSchema()`（`:172`）。`userId` / `tenantCode` / `sessionId` **无任何 getter**，字段在 `:35-41` 是 `private final`，构造器 `:43` 是 `private`，唯一入口是 `captureNow()`（`:57`）、`of(Long, String)`（`:76`）、`fromMap(Map)`（`:91`）。因此下例中的 `dbSnapshot.userId()` 等 **record 风格访问不存在**，必须二选一：

- **方案 A（推荐）**：给 `TenantContextSnapshot` 补 `getUserId()` / `getTenantCode()` / `getSessionId()` 三个 getter（最小改动，只加方法不改语义）；
- **方案 B**：`AgentApprovalResumeService` 从 DB 直接取原始值，不经 `TenantContextSnapshot` 中转，直接构造 `TenantStreamContext`。

```java
// 【本次新增工厂】TenantStreamContext 当前只有 captureNow()（:29-38），forResume 尚不存在
// 前 5 个业务字段来自 DB 重建值（方案 A 走 getter，方案 B 走原始值），
// ContextSnapshot 取当前 resume 请求
public static TenantStreamContext forResume(TenantContextSnapshot dbSnapshot) {
    return new TenantStreamContext(
            ContextSnapshot.captureAll(),
            dbSnapshot.getSchema(),        // 需新增 getter（方案 A）
            dbSnapshot.getTenantId(),      // 已存在 :167
            dbSnapshot.getUserId(),        // 需新增 getter（方案 A）
            dbSnapshot.getTenantCode(),    // 需新增 getter（方案 A）
            dbSnapshot.getSessionId());    // 需新增 getter（方案 A）
}
```

> `TenantStreamContext` 本身是 `record`（`:17-23`，6 字段：`snapshot/schema/tenantId/userId/tenantCode/sessionId`），参数**顺序与类型与上例一致**，这部分无需改动；缺的只是静态工厂 `forResume`。

> **顺序不能反**：`runStream` 内必须先 `ctx.snapshot().setThreadLocals()` 再 `restoreTenantContext(ctx)`，且 `ctx` 必须已经是 `forResume(...)` 构造的那个。若先调 `TenantContextSnapshot.captureNow()` 再覆盖，会把 resume 请求线程的 `userId` 写进 `TenantContext`，导致续跑工具调用记录归属到审批人而非发起人。

#### 6.1.2 无参 `configWithTenantSnapshot()` 保持不变（v3.5 新增，Y5′）

`StreamingAgentExecutor` 现有**两个**同名重载：

| 重载 | 位置 | 调用方 | 本次处置 |
|---|---|---|---|
| `configWithTenantSnapshot()`（无参） | `:304-308` 附近 | `:85` 的阻塞链路 `call()` | **不改**。该链路不涉及 threadId 与 HITL，无 checkpoint、无 resume，改动无收益且会牵连 `callAgentWithTimeout` |
| `configWithTenantSnapshot(String sessionId)` | `:294-298` | `graphStream` | 参数语义改为 `threadId`（§5.4.3.1） |

§9 改动清单只登记带参重载，**不得**顺手改无参版；实施时若 IDE 提示「两个重载参数语义不一致」属预期，不是缺陷。

- **saver 侧（真正的风险点）**：checkpoint 写入由框架内部调度线程触发，普通 `ThreadLocal` 无法跟随。`TenantAwareDataSource.java:32-37` 缺上下文即 fail-fast，不会静默落 public —— 这是好事，但意味着**上下文缺失会直接让挂起失败**。

  **apply 落点必须修正（v3 写「在 saver 的 `getConnection()` 前 apply」不可行）**：

  | 方案 | 可行性 | 结论 |
  |---|---|---|
  | 覆写 `put/get/list/release` | ❌ `MemorySaver` 声明为 `public final`，`PostgresSaver` 未重声明 → **编译期不可覆写**；`GraphCoreApiProbeTest.assertMemorySaverMethodsFinal()` 已固化此约束 | 不可用 |
  | 在 `TenantAwareDataSource.getConnection()` 前 apply | ❌ `getConnection()` 无参，拿不到 `RunnableConfig` | 不可用 |
  | 覆写 `protected` 钩子 `loadedCheckpoints/insertedCheckpoint/updatedCheckpoint/releasedCheckpoints`（均接收 `RunnableConfig`） | ✅ 非 final，可覆写，且都在 `getConnection()` 之前 | **采用** |

  实现形态（ThreadLocal 桥接）：

  ```java
  // AgentTenantPostgresSaver
  private static final ThreadLocal<TenantContextSnapshot> PENDING_SNAPSHOT = new ThreadLocal<>();

  @Override
  protected void insertedCheckpoint(RunnableConfig rc, LinkedList<Checkpoint> list, Checkpoint cp)
          throws Exception {
      applySnapshotFrom(rc);          // 从 rc.metadata 取快照 → apply()
      try {
          super.insertedCheckpoint(rc, list, cp);   // 内部 getConnection() 此时能读到 TenantContext
      } finally {
          PENDING_SNAPSHOT.remove();
          TenantContext.clear();      // 调度线程会被复用，必须清理
      }
  }
  ```

  四个钩子（`loadedCheckpoints` / `insertedCheckpoint` / `updatedCheckpoint` / `releasedCheckpoints`）**全部**需要同样的 apply/clear 包裹，漏一个就会在对应路径 fail-fast。P5′ 探针必须**逐钩子**验证。

- **resume 侧**：不依赖请求线程残留，用审批单 `tenant_id` 反查 schema 构造完整快照后 `apply()`（对齐 `ToolApprovalConverger` 的教训：只 setSchema 会落 public + tenant_id=null）。
- 多实例：checkpoint 在租户 schema 内，`threadId` 在租户内解析，天然带租户边界。

### 6.2 threadId 命名（v2 方案时序上不可实现）

`PostgresSaver` 按 `thread_name` 查，且有唯一索引 `idx_%1$s_unique_lg4jthread_thread_name_unreleased ... WHERE is_released = FALSE`（`WorkflowDdl.java:129-130`，索引名带 schema 前缀；无前缀名只存在于 graph-core `PostgresSaver.initTable` 内置 DDL）。workflow 用 `wf:{tenantId}:{instanceId}`，每实例唯一，安全。

**v2 的 `ag:{tenant}:{session}:{toolCallId}` 不可实现**：`StreamingAgentExecutor.java:294-298` 在建流**之前**就已 `.threadId(sessionId)`，而 `toolCallId` 要等 LLM 产出 tool_calls 后（挂起帧）才存在，时序上拿不到。

修订：**发起侧一轮一值，`sessionId` 不内嵌**（v3.3）

```
threadId = "ag:" + tenantId + ":" + UUID.randomUUID()
```

- 在建流前生成，随 `RunnableConfig.threadId(...)` 下发，同时落 `tool_approval_request.thread_id` 供 resume 反查。
- 前缀 `ag:` 与 workflow 的 `wf:` 区分，便于排查与批量清理。
- 长度恒定约 45 字符（`3 + tenantId + 1 + 36`），与 `sessionId` 内容彻底无关。
- 一次挂起可能含多个待审批工具（`toolFeedbacks` 为列表），此时**共用同一 threadId**（同一轮次），审批单各自带自己的 `toolCallId`。
- resume 用同一个 threadId 续跑，不重新生成。
- **该值不作 URL 路径段**，一律走 body/query + 服务端**结构白名单**校验（见 §5.4.2）。原始 `sessionId` 单独落 `session_id` 列，不从 `threadId` 反解。
- **v3.2 的 `Base64.urlEncode(sessionId)` 内嵌方案已废弃**：`VARCHAR(255)` 装不下 128 个中文字符 Base64 后的 512 字符（详见 §5.4.2）。

> `GraphThread.thread_id` 列是 UUID，但 `PostgresSaver` 实际用 `thread_name` 做业务键、`thread_id` 由 `UUID.randomUUID()` 生成。因此非 UUID 的 `thread_name` 合法（`javap -c PostgresSaver` 实证）。**故审批单的 `tool_approval_request.thread_id`（业务键）对应的是 `GraphThread.thread_name`，不是 `GraphThread.thread_id`（UUID）**，两者同名不同义，见 §6.3 的限定说明。

### 6.3 审批单 schema 扩展

`tool_approval_request` 现有列（`SchemaMigrationConfig.java:269-295`）：`id/tenant_id/tool_name/args_json/session_id/requester_user_id/status/result/requested_at/decided_at`。

**必须新增 7 列**（否则 resume 无法定位、状态机无法表达）：

| 列 | 类型 | 用途 |
|---|---|---|
| `tool_call_id` | `VARCHAR(128)` | 与 `InterruptionMetadata.ToolFeedback.id` 匹配，`validateFeedback` 要求一一对应 |
| `thread_id` | `VARCHAR(64)` | resume 时定位 checkpoint。**v3.2 写 `VARCHAR(255)` 但 threadId 实际约 45 字符**（`ag:{tenantId}:{UUID}`，§5.4.2），64 足够。**⚠ 同名不同类型（v3.4，Y7）**：本列存的是业务键 `ag:{tenantId}:{UUID}`，对应 `GraphThread.thread_name`（`VARCHAR(255)`）；而 `GraphThread.thread_id` / `GraphCheckpoint.thread_id` 是 **`UUID PRIMARY KEY` / `UUID` 外键**（`WorkflowDdl.java:109/…`），由 `PostgresSaver` 用 `UUID.randomUUID()` 生成，与本列**无任何对应关系**。全文凡出现「`thread_id`」必须带限定词：审批单列一律写 `tool_approval_request.thread_id`（业务键），框架表一律写 `GraphThread.thread_id`（UUID）。**严禁把本列的值灌入 `GraphCheckpoint.thread_id = ANY(uuid[])`**——§6.6-3 的清理 SQL 取的是 `t.thread_id`（UUID），不是 `t.thread_name` |
| `approval_mode` | `VARCHAR(16)` | `SYNC`（MCP 通道）/ `GRAPH`（方案 C），区分两条通道的审批单 |
| `resume_state` | `VARCHAR(16)` | `NONE/RUNNING/DONE/FAILED`，**不复用 `result`**（无 `PENDING`，见 §5.4.1） |
| `resume_attempts` | `INT DEFAULT 0` | 续跑重试计数，上限 3（§5.4.1） |
| `resume_started_at` | `TIMESTAMP WITH TIME ZONE` | **v3.3 新增**：僵尸 `RUNNING` 回收的判定基准。不能用 `decided_at`，否则决策后延迟续跑会被误判为僵尸导致高危工具重复执行（§6.5） |
| `query_text` | `TEXT` | 挂起时的原 query，续跑落库用（§5.4.4） |

索引：`(tenant_id, thread_id)` 供 resume 反查（**v3.5 修正 Y2′**：v3.4 正文声称有此索引但 DDL 未建；且 `CREATE INDEX ... (表名.列名)` 在 PostgreSQL 语法非法，列名**不得**带表限定）；`(tenant_id, tool_call_id)` 唯一，保证 §4.3 幂等。

> **`thread_id` 三义必须逐处限定（v3.7 修 G5）**：全文 `thread_id` 出现 25 处，其中 **2 处**是「框架表 UUID」、**1 处**是「审批单业务键」、其余 22 处虽上下文明确但裸写。三个同名不同义的东西：
>
> | 归属 | 类型 | 语义 | 限定写法 |
> |---|---|---|---|
> | `tool_approval_request.thread_id` | `VARCHAR(64)` | **业务键** `ag:{tenantId}:{UUID}`，由 `ChatController` 生成 | 一律写全 `tool_approval_request.thread_id` |
> | `GraphThread.thread_id` / `GraphCheckpoint.thread_id` | `UUID` | **框架主键**，由 `PostgresSaver` 内部生成，与本方案无关 | 一律写全 `GraphThread.thread_id` / `GraphCheckpoint.thread_id` |
> | `RunnableConfig.threadId()` | `String` | 传给框架的**业务键**（框架内部按 `thread_name` 匹配到 UUID） | 写 `RunnableConfig.threadId()` |
>
> **收窄规则（实施时必须遵守）**：① 凡出现 `= ANY(?)` / `IN (...)` 的 UUID 数组场景，只允许使用 `GraphThread.thread_id` / `GraphCheckpoint.thread_id`，**严禁**把业务键灌进去（类型不符，PG 直接报错）；② 凡出现 `WHERE tenant_id=? AND thread_id=?` 的审批单查询，只允许业务键；③ 两者**不得**在同一 SQL 中混用（`GraphCheckpoint c JOIN GraphThread t ON c.thread_id = t.thread_id` 是唯一例外，两侧都是 UUID）。v3.6 的 §6.6-3 清理 SQL 与 §5.4.4 读 `query_text` 的 SQL 分属两侧，混读会写错类型。

**存量迁移必须用 `ADD COLUMN IF NOT EXISTS`**：`SchemaMigrationConfig.java:270` 现为 `CREATE TABLE IF NOT EXISTS`，对已存在的表是 **no-op**，新增列不会落地，首次 GRAPH 落单即失败。项目先例是 `WorkflowDdl.java:75-76` 的 `ALTER TABLE ... ADD COLUMN IF NOT EXISTS`（`deploy-log.md:1523` 有明确结论）。故 DDL 改为：

```sql
CREATE TABLE IF NOT EXISTS %1$s.tool_approval_request ( ...原列... );
ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS tool_call_id VARCHAR(128);
ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS thread_id VARCHAR(64);
ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS approval_mode VARCHAR(16);
ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS resume_state VARCHAR(16);
ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS resume_attempts INT DEFAULT 0;
ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS resume_started_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE %1$s.tool_approval_request ADD COLUMN IF NOT EXISTS query_text TEXT;
CREATE UNIQUE INDEX IF NOT EXISTS idx_%1$s_tool_approval_toolcall
    ON %1$s.tool_approval_request (tenant_id, tool_call_id);
CREATE INDEX IF NOT EXISTS idx_%1$s_tool_approval_thread
    ON %1$s.tool_approval_request (tenant_id, thread_id);
```

**执行路径必须改造（v3 只改了 DDL 文本，未处理执行路径，会静默失败）**。`SchemaMigrationConfig.migrateToolApprovalTable` 现状：

- `:269-296` 一个 text block 内含 `CREATE TABLE` + 索引 + RLS + POLICY + GRANT，**一次 `jdbcTemplate.execute(ddl)` 整串提交**（新增 **8** 条 ALTER 会并入同一串，v3.16 修 I2）；
- `:256` `try` 包住**整个 for 循环**、`:302` `catch` 在循环外 → 任一 schema 抛异常会**跳出循环，后续所有租户 schema 全部跳过**；
- `isOwnerPrivilegeError`（`:302-306` + `:522-538`）匹配 `"permission denied"` → 42501 降为 **warn**、启动不失败、**列没加上且无任何阻断**；
- 本 runner **无** `information_schema.columns` 列存在性检查（对比同文件 `:55-62`、`:133-138` 的其他 runner 有）。

必须一并改造：

1. **per-schema try/catch**：把 `try` 移进 for 循环内，单个租户失败不中断其余租户；失败要 `log.error` 并**汇总**，循环结束后统一决定是否 fail-fast。
2. **逐条执行**：把 text block 拆成语句列表，逐条 `execute`，失败时能定位到具体语句（整串提交无法定位）。
3. **列存在性校验 fail-fast**：迁移后查 `information_schema.columns` 断言 **8 个**新列（含 `resume_started_at`、`resume_epoch`）齐全；缺失即抛异常终止启动（**不允许**降 warn 后继续跑）。（v3.16 修 I1：原写 7 个，T4 引入 `resume_epoch` 后实为 8 个，以代码为准）
4. **`isOwnerPrivilegeError` 不适用于本 runner**：`tool_approval_request` 的迁移失败属阻断，不得降级为 warn。

另一侧 `TenantServiceImpl.buildCreateTableSql` 有 **23 个 `%s` 实参计数硬约束**（`:185-326`，实测 23 个占位符 / 23 个实参），新增带 `%s` 的语句必须同步补参，否则 `MissingFormatArgumentException`；`TenantServiceImplSchemaTest.java:94-109` 只断言表名/策略名/无残留 `%s`，**无任何列名或跨文件一致性断言**。

**两份 DDL 的占位符风格不同，必须分开落地（v3.6 修 Y3）**：

| 位置 | 风格 | 现状 | 本次改造 |
|---|---|---|---|
| `SchemaMigrationConfig.migrateToolApprovalTable` | `%1$s`（单实参复用） | `:270-296` 一个 text block + `formatted(schemaName)` | **8** 条 ALTER + 2 个索引全部用 `%1$s`，实参仍只有 1 个，**计数不变**（v3.16 修 I2：ALTER 条数 7 → 8） |
| `TenantServiceImpl.buildCreateTableSql` | `%s`（顺序实参） | `:185-326`，**23 占位 / 23 实参** | 只加 **8** 条 ALTER（索引归索引段）→ 新增 **8 个占位符** → 23 → **31**（v3.16 修 I2：原写「7 条 → 30」，T4 引入 `resume_epoch` 后实为 8 条；实测 `:185-327` 段 **31 占位**、`:328-336` 实参 **31 个**，成对成立） |
| `TenantServiceImpl.buildCreateIndexSql` | `%s`（顺序实参） | `:351-377`，**24 占位 / 24 实参** | 新增 **2 个**索引（`idx_%s_tool_approval_toolcall`、`idx_%s_tool_approval_thread`），每个索引名 + 表名各 1 个 `%s` → 新增 **4 个占位符** → 24 → **28**（实测 `:364-389` 段 **28 占位**、`:390-397` 实参 **28 个**，与预测一致） |

**合计新增 12 个 `%s`（建表段 8 + 索引段 4）**，与「**8** 条 ALTER + 2 个索引」一一对应（v3.16 修 I2：原写「合计 11 个（7 + 4）」随 `resume_epoch` 一并订正），**不存在 9 或 32 的口径**（v3.7 修 R3：v3.6 的 `:1240` 写 30/26、`:1258` 写「9 个 `%s` → 32」，两处互相矛盾且都与实际不符）。

```java
// TenantServiceImpl.buildCreateTableSql 内，紧随 tool_approval_request 建表语句之后插入（7 个 %s）
ALTER TABLE %s.tool_approval_request ADD COLUMN IF NOT EXISTS tool_call_id VARCHAR(128);
ALTER TABLE %s.tool_approval_request ADD COLUMN IF NOT EXISTS thread_id VARCHAR(64);
ALTER TABLE %s.tool_approval_request ADD COLUMN IF NOT EXISTS approval_mode VARCHAR(16);
ALTER TABLE %s.tool_approval_request ADD COLUMN IF NOT EXISTS resume_state VARCHAR(16);
ALTER TABLE %s.tool_approval_request ADD COLUMN IF NOT EXISTS resume_attempts INT DEFAULT 0;
ALTER TABLE %s.tool_approval_request ADD COLUMN IF NOT EXISTS resume_started_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE %s.tool_approval_request ADD COLUMN IF NOT EXISTS query_text TEXT;
```

```java
// TenantServiceImpl.buildCreateIndexSql 内，紧随既有 idx_%s_tool_approval_time 之后插入（4 个 %s）
CREATE UNIQUE INDEX IF NOT EXISTS idx_%s_tool_approval_toolcall
    ON %s.tool_approval_request (tenant_id, tool_call_id);
CREATE INDEX IF NOT EXISTS idx_%s_tool_approval_thread
    ON %s.tool_approval_request (tenant_id, thread_id);
```

> **索引必须归 `buildCreateIndexSql`，不得留在建表段（v3.7 修 R3）**：`buildCreateTableSql` 的职责只有建表 + RLS + policy，索引统一归 `buildCreateIndexSql`，与既有 `idx_%s_tool_approval_status`/`idx_%s_tool_approval_time` 同处。v3.6 的示例把 2 个索引写进建表段，导致 `ToolApprovalDdlConsistencyTest` 断言「两份 DDL 索引名集合相同」时，`SchemaMigrationConfig` 侧（9 条语句一段）与 `TenantServiceImpl` 侧（索引在另一方法）无法机械对齐，**且 v3.6 漏建 `idx_%s_tool_approval_toolcall` 唯一索引**（只在 `SchemaMigrationConfig` 侧出现），一致性测试必挂。

**计数硬约束必须由测试守住（v3.6 修 Y3）**：`String.formatted` 的实参少一个就抛 `MissingFormatArgumentException`、多一个则静默忽略。既有 `TenantServiceImplSchemaTest` 不校验计数，本次必须新增断言：`buildCreateTableSql` 与 `buildCreateIndexSql` 的 `%s` 出现次数分别等于实参个数（用 `sql.split("%s", -1).length - 1` 计数比对）。这是唯一能防住「改 DDL 忘补参」的机械手段。

需同时改两处：`SchemaMigrationConfig`（存量租户）与 `TenantServiceImpl`（新建租户）。两处授权路径本就不同（bootstrap 是单表 GRANT，tenant 侧是 `ALL TABLES` + `DEFAULT PRIVILEGES`），**必须加跨文件 DDL 一致性断言测试**（断言两份 DDL 的新增列名集合、索引名集合完全一致）。

> 项目**不使用 Flyway**（`sql/migrations/README.md:5-9`），`SchemaMigrationConfig.java:454` 的「Flyway 已 exclude」注释已过期，本次不引入 Flyway。

### 6.4 审批鉴权（沿用既有 fail-closed）

`ToolApprovalController` 现有的「同租户 + 同发起用户」校验保留不变（`X-Tenant-Id` 请求头 + `UserContext`）。

**事实更正（v3 写错）**：`TenantContext` 并非由 `TenantInterceptor.preHandle` 从 JWT 写入。真实来源是 `JwtAuthenticationFilter.java:88-93`；`TenantInterceptor.java:31-32` 注释明说「直接沿用其结论，不再用未校验的请求头覆盖」。且 `JwtAuthenticationFilter.java:65-74` **显式设计了「未声明 X-Tenant-Id → 上下文为空」的 fail-closed 路径**，单测 `JwtAuthenticationFilterFailClosedTest.java:128/142-143` 断言为 null。

故风险表述应为：**鉴权不是「不会为 null」，而是「为 null 时下游必须拒绝」**。resume 内部构造的上下文必须**完整**，这是 §5.4.3 用 `fromMap` 显式构造的原因。

**「完整」的准确口径（v3.4 补 Y2；v3.5 修正 Y1′ 的证据）**：`TenantContextSnapshot.fromMap` 实际读取 **7 个 key**——`tenantId`、`tenantCode`、`userId`、`schema`、`sessionId`、`traceId`、`spanId`。前 5 项决定鉴权与落库正确性（缺失会直接导致续跑落库残缺或鉴权失败），必须齐全；后 2 项只影响日志 MDC，`apply()` 对 null 值跳过、不抛异常。

**traceId/spanId 的真实问题不是「没有值」，而是「属另一条 trace」（v3.5 修正）**：v3.4 曾按「生产代码只有 `TenantContextSnapshot.apply()` 写 MDC」推断 resume 取不到值，该推断**不成立**——`company-rag-bootstrap/pom.xml:69` 引入 `micrometer-tracing-bridge-otel`，`application.yml:205-206` 已开 `management.tracing.enabled=true`，框架会把 traceId/spanId 自动写入 MDC。因此 resume 请求**必然有值**，但那是 **resume 这条新 HTTP 请求自己的 trace**，与首次请求的 trace 不同。

后果与处置：`§5.4.3` 第 2 步从**决策请求线程**取 `MDC.get(...)` 只是让续跑日志自身可读，**不能**把首次与续跑串成一条 trace。要真正串联必须**落库**——把首次请求的 traceId 随审批单落盘，resume 时读回并作为 span 的父级（或至少打进日志字段）。本方案本次**不承诺跨请求 trace 串联**：§5.4.3 保留 `MDC.get(...)`（保证续跑日志非空），跨挂起点的链路追踪列为独立需求，避免文档承诺超出实现能力。

整批决策接口额外校验：`decisions` 必须覆盖全部 PENDING 单，缺一即拒绝，任一不符抛异常，**不静默 fallback**。

### 6.5 幂等

- 落单幂等：`(tenant_id, tool_call_id)` 唯一索引 + `INSERT ... ON CONFLICT DO NOTHING` 后回查。
- 决策幂等：`UPDATE ... WHERE id=? AND status='PENDING'` 原子条件更新（现状已是）。
- **resume 幂等必须按 threadId 整体抢占（v3 写成按单抢占，会产生半续跑）**：一轮 GRAPH 挂起含多个审批单，若逐单 `UPDATE ... WHERE id=?`，会出现「部分单抢到、部分没抢到」→ 半续跑（部分工具执行、部分不执行）。

  ```sql
  UPDATE {schema}.tool_approval_request
     SET resume_state = 'RUNNING',
         resume_attempts = resume_attempts + 1,
         resume_started_at = now()          -- v3.3 新增：僵尸回收的判定基准
   WHERE tenant_id = ?
     AND thread_id = ?
     AND approval_mode = 'GRAPH'
     AND resume_state IN ('NONE','FAILED')
     AND resume_attempts < 3;              -- v3.3 新增：重试上限硬闸门
  -- rows == 0 → 已有线程/实例在续跑，或已达重试上限，直接返回「正在续跑」，不重复执行
  -- rows > 0  → 本请求独占该 thread，继续构造 InterruptionMetadata 并续跑
  ```

  （`{schema}.` 前缀同 §6.6-3：`tool_approval_request` 虽带 `tenant_id` 列，但多租户下每 schema 各有一份，不带前缀会打到 `search_path` 首位，跨租户改写。）

  续跑成功后整批回填：`SET status='EXECUTED', resume_state='DONE' WHERE tenant_id=? AND thread_id=?`。
  续跑失败：`SET resume_state='FAILED' WHERE tenant_id=? AND thread_id=?`，`status` 保持 `APPROVED`，可重试。
  （两条语句同样带 `{schema}.` 前缀。）

  **必须新增 `resume_started_at` 列（v3.2 的僵尸回收用错了基准，会导致高危工具重复执行）**：v3.2 的僵尸回收（现 §6.6-4）用 `decided_at < now() - interval '5 minutes'` 判定僵尸 `RUNNING`。但 `decided_at` 是**决策时刻**，不是**续跑开始时刻**——用户在审批页决策后隔 10 分钟才回到聊天页点「继续」，此时抢占刚把 `resume_state` 置 `RUNNING`，清理任务立刻看到 `decided_at` 已超 5 分钟，把 `RUNNING` 打回 `FAILED` → `resumeReady` 恢复 true → **第二条续跑被放行，高危工具执行两次**。

  修订：抢占时同时写 `resume_started_at = now()`，僵尸回收改为按 `resume_started_at` 判定（见 §6.6-4）。`decided_at` 只用于展示与审批超时，不再参与任何回收判定。

### 6.6 超时与 checkpoint 回收

`ToolApprovalConverger` 超时转 DENIED（`ToolApprovalConverger.java:104-108`），但**不会 release checkpoint**，agent 侧会留下永不释放的孤儿 checkpoint。

修订（D2 选 (b)）：

1. **超时路径不跑续跑流（v3 写「一并触发 resume」会把调度线程占死）**：Converger 是 30s 单线程调度器（`:58-63`），在其中同步跑 `graph.stream` 会阻塞调度线程、拖垮所有租户的收敛。修订为：
   - 超时单 `UPDATE {schema}.tool_approval_request ... WHERE id=? AND status='PENDING' AND approval_mode='GRAPH'` 置 `DENIED` + `result='审批超时(...)，已自动拒绝'` + `resume_state='NONE'`（表名带 schema 前缀，同 §6.5/§6.6-3）；
   - **不在此处跑 graph**。由前端 `decision` 轮询拿到 `resumeReady=true` 后发起 resume（注入 REJECTED），graph 正常走完并 release thread；
   - 用户长时间不回来 → 由第 3 项的清理任务兜底回收 checkpoint。
2. **多实例互斥**：Converger 现为单实例单线程 30s 调度（`ToolApprovalConverger.java:58-63`），全仓无分布式锁（`getLock(` **0 命中**、`RLock` 仅在 `WorkflowDdl.java:56` 注释中出现，现有 `AnswerEvaluationService.java:340-344` 是进程内 `ReentrantLock`），且 `:107` 用 `mapper.updateById(row)` 无 status 条件，跨实例会重复收敛 → 高危工具可能执行两次。修订：
   - 收敛用条件更新 `UPDATE ... WHERE id=? AND status='PENDING'`，`rows==0` 即跳过（已在 §5.4.1 同步面清单）。
   - resume 用 §6.5 的 **threadId 整体抢占**。
   - 调度任务用 Redisson 分布式锁做多实例互斥，锁策略写死：
     - **前置条件：`company-rag-agent/pom.xml` 必须先加 `redisson` 依赖**。实测该模块依赖清单（common/tenant/web/jdbc/spring-ai-*/agent-framework/reactor-core/resilience4j/jsqlparser/lombok）**完全没有 redisson**，`RedissonClient` 仅出现在 `company-rag-rag`（`RagCacheManager.java:33`、`AnswerEvaluationService.java:38`，均为 `@RequiredArgsConstructor` 注入字段）；根 `pom.xml` 只有 `dependencyManagement`。**不加依赖则 §6.6 全部代码无法编译**。
     - 锁 key：收敛 `rag:lock:approval:converge:{tenantId}`；清理与僵尸回收 `rag:lock:checkpoint:reclaim:{tenantId}`
     - `tryLock(0, 30, TimeUnit.SECONDS)` —— `waitTime=0`（拿不到立即跳过本轮，不排队）、`leaseTime=30s`（**不启看门狗**，避免异常持有导致永久锁）；任务实际耗时必须远小于 30s，超时即视为异常并告警。
     - `finally` 中 `if (lock.isHeldByCurrentThread()) lock.unlock();`
3. **新增独立 checkpoint 清理任务**：按 `GraphCheckpoint.saved_at` 回收超过保留期的孤儿 checkpoint。孤儿判定（v3 未定义，此处写死）：

   ```
   -- 孤儿 = 有 checkpoint 但无对应审批单（或审批单已终态且超期）的 agent thread
   -- v3.3 修正：GraphThread.thread_id 是 UUID 主键、thread_name 是 VARCHAR，
   --   v3.2 的「SELECT thread_name 后 DELETE WHERE thread_id IN」类型与语义双错。
   --   此处直接取 thread_id（UUID）供后续 DELETE/UPDATE 使用，thread_name 仅用于过滤与日志。
   SELECT t.thread_id, t.thread_name, MAX(c.saved_at) AS last_saved
     FROM {schema}.GraphThread t
     JOIN {schema}.GraphCheckpoint c ON c.thread_id = t.thread_id
    WHERE t.is_released = FALSE
      AND t.thread_name LIKE 'ag:%'
    GROUP BY t.thread_id, t.thread_name
   HAVING MAX(c.saved_at) < now() - interval '{retentionDays} days'
   ```

   对命中的 `thread_id`（UUID 列表），清理语句**必须带 schema 限定**（v3.1 的 SELECT 有 `{schema}.` 前缀但 DELETE/UPDATE 没有，会打到 `search_path` 首位的 schema，跨租户误删）：

    ```sql
    DELETE FROM {schema}.GraphCheckpoint WHERE thread_id = ANY(?);
    UPDATE {schema}.GraphThread SET is_released = TRUE WHERE thread_id = ANY(?);
    ```

    （`WHERE is_released = FALSE` 可选，仅减少无效行更新，不是正确性要求；`DELETE`/`UPDATE` 的表名限定才是。）

    **参数绑定方式必须写死（v3.5 修正 Y3′，v3.6 修正 Y2）**：仓库内**无任何** `= ANY(?)` / `createArrayOf` 先例（Java 源码 0 命中；`agent_skills/code-generator/references/database_patterns.md:449` 有 `= ANY(tags)`，但那是参考文档不是 Java 代码），直接给 `JdbcTemplate` 传 `UUID[]` 在 PG 驱动下会退化为「按对象序列化」，报类型不匹配。

    **首选 `JdbcTemplate.execute(ConnectionCallback)`，不要引入 `DataSourceUtils`**：全仓 `DataSourceUtils` **0 命中**（v3.5 原文误把它当既有工具），而 `JdbcTemplate.execute((ConnectionCallback<...>))` 已有 **3 处生产先例**，直接照抄即可：

    | 先例 | 位置 |
    |---|---|
    | `DatabaseQueryTool` | `company-rag-agent/.../tool/DatabaseQueryTool.java:228` |
    | `DocumentPipelineCompensation` | `company-rag-document/.../pipeline/DocumentPipelineCompensation.java:203` |
    | `DocumentPublishingSelfHealer` | `company-rag-document/.../pipeline/DocumentPublishingSelfHealer.java:236` |

    ```java
    // 首选：JdbcTemplate.execute(ConnectionCallback)，仓内已有 3 处先例
    // SQL 侧写 ANY(?)，不再加 ::uuid[] 转型（createArrayOf 已带类型）
    jdbcTemplate.execute((ConnectionCallback<Integer>) conn -> {
        java.sql.Array uuidArray = conn.createArrayOf("uuid", threadIds.toArray());
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM " + schema + ".GraphCheckpoint WHERE thread_id = ANY(?)")) {
            ps.setArray(1, uuidArray);
            return ps.executeUpdate();
        } finally {
            uuidArray.free();
        }
    });
    ```

    若实施时不愿写 `ConnectionCallback`，退化方案是**逐条 DELETE**（租户内待清理 thread 数量远小于 1000，N+1 代价可接受），**不保留** `IN (?,?,...)` 动态拼参（易触发 PG 参数上限且拼接错误风险高）。P4′ 探针之外新增一项断言：清理任务在含 ≥2 个 thread 的租户上真实删除了全部目标行。

    **注意**：`GraphThread` / `GraphCheckpoint` 均**无 `tenant_id` 列**（隔离完全依赖 schema，`WorkflowDdl.java:107-108` 注释），`GraphCheckpoint` 也**无 `is_released`**（`is_released` 只在 `GraphThread` 上），故清理必须**按 schema 逐租户执行**，不能跨 schema 一条 SQL 搞定。
    **`release()` 语义未实证**（业务代码 0 调用），故本任务的释放动作不调用 `saver.release()`，直接改表；`release()` 的真实行为由 P1 探针附带观察，若确认可用再考虑替换。

4. **`resume_state='RUNNING'` 的超时回收（v3.1 缺失，无此机制会永久卡死）**：§6.5 的 threadId 整体抢占把 `resume_state` 置 `RUNNING`，但续跑进程若崩溃/被 kill，该 thread 会永久停在 `RUNNING`，`resumeReady` 恒为 false（判定要求 `resume_state IN ('NONE','FAILED')`），前端轮询到 10 分钟上限后放弃，**该轮审批永久悬挂**。

   修订：清理任务同时承担僵尸 `RUNNING` 回收：

   ```sql
   -- 续跑正常耗时远小于 5 分钟；超过即视为进程已死
   -- v3.3：基准从 decided_at 改为 resume_started_at（decided_at 是决策时刻，
   --       决策后延迟续跑会被误判为僵尸，导致高危工具重复执行）
   UPDATE {schema}.tool_approval_request
      SET resume_state = 'FAILED'
    WHERE approval_mode = 'GRAPH'
      AND resume_state = 'RUNNING'
      AND resume_started_at < now() - interval '5 minutes';
   ```

   - 阈值 5 分钟 > 续跑流 `overallTimeoutMinutes` 的合理取值，避免误杀正在跑的续跑；
   - 置 `FAILED` 后 `resumeReady` 恢复为 true（**前提是 `resume_attempts < 3`**，达上限则不再恢复），前端可重新发起 resume（§6.5 抢占允许 `IN ('NONE','FAILED')`）；
   - `resume_attempts` 不递增（本次不是真实续跑尝试），重试上限由 §6.5 抢占 SQL 的 `resume_attempts < 3` 把关（v3.2 写「由 §6.5 判定把关」但 §6.5 无该判断，v3.3 已补）；
   - 同一清理任务内执行，复用 `rag:lock:checkpoint:reclaim:{tenantId}` 锁。

5. **超时耦合**：`approval.timeout-seconds=120 < stream.idle-timeout-seconds=180` 的既有约束（`application.yml:121` 为 `idle-timeout-seconds: 180`；`approval` 段在 `:267-277`，其中 `timeout-seconds: 120`）在方案 C 下不再必要（挂起后连接已断），但续跑流仍受 `idleTimeoutSeconds` 约束，需确认续跑期间 LLM 长推理不会击穿。

> 编号说明：本节编号为 **1/2/3/4/5**，其中第 4 项即僵尸 `RUNNING` 回收（v3.2 正文曾写作 `§6.6-5`，已统一为 `§6.6-4`）。**v3.3 的编号错误已修正（v3.4）**：v3.3 正文实际为 1/2/3/4/6（缺 5）却声称「编号为 1/2/3/4/5/6」，属上一轮把原「5.」改成「4.」时留下的缺口，现已把「超时耦合」改为 5 并同步本说明。

## 7. 集成测试

参照 `WorkflowApprovalService` 补偿回滚 + `TenantAgentIsolationIT` 隔离红线：

1. **探针（§8 十二项实施前 P1/P2a/P2b/P2c/P3′/P4′/P5′/P7′/P14/P15/P16/P17 + P2d/P6′ 实施后回归）**：最小图 + 一个需审批工具，在**运行时 classpath**（bootstrap 实际依赖 AF 1.1.2.2 + GC 1.1.2.2）验证。**先跑此测试再动手实现**。
2. **挂起-批准-续跑闭环**：断言发 `APPROVAL_REQUIRED` + `SUSPENDED` 且不落库 → 整批 decide → `decision` 接口 `resumeReady=true` → 新 SSE resume 后工具真实执行、答案连续、`status=EXECUTED`。
3. **拒绝路径**：整批 REJECTED → `resumeReady` 仍为 true（全拒绝也必须 resume）→ resume 带 REJECTED → 断言工具**未执行**（断言口径以 P2c 探针实测结论为准，见 §2.4）、拒绝原因进入回答、checkpoint 被回收。
4. **超时路径**：Converger 转 DENIED 且 `resume_state='NONE'` → `decision` 接口 `resumeReady=true` → resume 幂等拒绝执行 → 断言 Converger **未**在调度线程内跑 graph（用线程名断言）。
5. **跨租户隔离红线**：租户 A 的审批单，租户 B 无法 decide、无法查 `decision`、无法 resume 到 A 的 checkpoint。
6. **thread 不串轮**：同一 sessionId 连续两轮挂起，断言两次 `threadId` 不同、checkpoint 互不覆盖。
7. **双通道不回归**：`AgentToolRegistry.executeTool`（MCP）通道仍需同步审批（断言高危工具未经审批不放行）；工作流工具走图内挂起通道。
8. **并发幂等**：同一 threadId 并发 decide，只有一次成功；并发 resume 只有一次抢占成功（threadId 整体抢占），工具不重复执行。
9. **补偿回滚**：resume 失败时 `status` 保持 `APPROVED`、`resume_state='FAILED'`（可重试），不留「已批准但永不续跑」的悬挂单。
10. **resume API 负向断言**：HITL 场景下 `.resume()` / `.withResume()` 必抛 `IllegalArgumentException("Human feedback metadata must be of type InterruptionMetadata.")`；**同时断言 workflow 普通门节点的 `.resume()` 不抛**（防止禁令被过度泛化）。
    > **v3.16 修 I5**：后半条「workflow 普通门节点 `.resume()` **不抛**」**当前无自动化载体**（`AgentFrameworkHooksProbeTest.p3prime_resumePreconditionsAndResumeFlagBan` 只断言了「必须抛」前半条）。缺口编号 **G-1**，补齐前不得把本项判为完全覆盖。
    > **v3.17 关闭 G-1**：`AgentFrameworkHooksProbeTest.p3doublePrime_workflowPlainGateResumeFlagDoesNotThrow` 已补，与 HITL「必须抛」形成双向钉死；本项两条子断言均有载体。
11. **整批约束**：只提交部分 `decisions` 时接口 400 拒绝；若强行续跑，`validateFeedback` 返回 false 重新挂起（断言不重复落 PENDING 单）。
    > **v3.16 修 I5**：后半条「强行续跑时 `validateFeedback` 重新挂起且**不重复落 PENDING 单**」**当前无自动化载体**（`ToolApprovalControllerTest.decide_rejectsPartialCoverage_ofPendingBatch` / `decide_rejectsDuplicatedToolCallId` 只覆盖 `/decide` 的 400 前半条；后半条需绕过 400 才触达）。缺口编号 **G-2**，补齐前不得把本项判为完全覆盖。
    > **v3.17 关闭 G-2**：`AgentApprovalResumeRealSaverIT.forcedResumeWithPartialFeedbackReSuspendsWithoutDuplicatingPendingRows` 已补 —— 真 saver + 真库基座上绕过 `/decide` 400、只带半批反馈强行续跑，断言末帧 `SUSPENDED`、无 `DONE`、工具零执行、审批单**行数 / `resume_epoch` / 主键集合三者不变**、已决策单不被改写回 `PENDING`。该用例属**集成 IT**（`-Pintegration-test`），门禁归属为灰度前门禁。
12. **总开关**：`agent.approval.enabled=false` 时零挂起、`AgentApprovalToolRegistry` 返回空集。
13. **skillsHook 不丢**：默认配置下 `SkillsAgentHook` 仍生效（技能可被调用）。
14. **前端收尾语义**：`SUSPENDED` 时前端不误报「回答中断」，且转入 `decision` 轮询而非停止轮询。
15. **DDL 一致性**：`SchemaMigrationConfig` 与 `TenantServiceImpl` 两份 DDL 的**列名集合、索引名集合**逐项一致（不只是表名/策略名）；对存量 schema 执行 `ADD COLUMN IF NOT EXISTS` 后 **8 个**新列存在（v3.16 修 I1：原写 7 个）；`information_schema.columns` 校验失败时启动**必须失败**（不得降 warn）。
16. **DDL 不中断**：模拟第 1 个租户 schema 迁移抛异常，断言后续租户 schema **仍被迁移**（per-schema try/catch 生效）。
17. **脱敏唯一出口**：构造含密钥的参数，断言 ① `APPROVAL_REQUIRED` 事件的 `frames[].redactedArguments` 已脱敏；② 同一挂起帧只产出**一条** `APPROVAL_REQUIRED`（无重复事件）；③ `StreamingAgentExecutor` 源码不出现 `ToolFeedback` / `getArguments`（可用架构测试断言 import 白名单）。
18. **threadId 字符安全**：`sessionId` 含 `/`、`.`、`%`、中文时，decide / decision / resume 三个接口均正常工作（body/query 传参 + 结构白名单校验），不出现路径截断或 400 之外的异常。**注意 v3.3 已不内嵌 sessionId，本用例实际验证的是「sessionId 任意字符不影响 threadId 生成与传参」**。
19. **管道落点回归（v3.2 新增，v3.3 按 R6 修正）**：挂起轮次断言 ① `SUSPENDED` 事件**确实发出**（不是静默发 `DONE`）；② 该轮**未落库**（`saveConversation` 未被调用）；③ `APPROVAL_REQUIRED` 事件**恰好一条**，且 `requestIds` 与 `frames` **同序等长、长度等于本轮待审批工具数**（v3.2 写「带非空 `requestId`」，无法覆盖多工具场景）。这三条同时成立才能证明「`:177` 前置捕获 → `map()` 产出事件 → `:184` 补全 → `:209` 条件收尾」这条链真的接上了。
20. **`/pending` 向后兼容**：不传 `mode` 时返回全部通道的单（聊天页依赖）；显式传 `mode=GRAPH`/`mode=SYNC` 时只返回对应通道。
21. **僵尸 `RUNNING` 回收**：伪造 `resume_state='RUNNING'` 且 **`resume_started_at`** 早于 5 分钟，跑清理任务后断言置为 `FAILED` 且 `decision` 接口 `resumeReady` 恢复 true。
22. **决策延迟不误杀（v3.3，防 R4 高危工具重复执行）**：伪造 `decided_at` 早于 10 分钟、但 `resume_started_at` 为当前时刻的 `RUNNING` 单，跑清理任务后断言 **仍为 `RUNNING`**（不得被打回 `FAILED`）；随后断言并发第二条 resume 抢占失败（`rows=0`）。
    > **v3.17 关闭 G-3**（同时覆盖第 21 项）：`ToolApprovalConcurrencyIT.staleDecidedAtWithFreshResumeStartedAtIsNotReclaimed` 与 `zombieRunningRowBeyondResumeStartedAtThresholdIsMarkedFailed` 已补，不再以「SQL 文本不含 `decided_at`」等价替代。红灯验证方式：把 `ToolApprovalRequestMapper.reclaimZombieResume` 的判定列整体替换为 `decided_at` 后两条用例同时转红（新鲜 `RUNNING` 被误杀、应命中的超时单未被命中），恢复后转绿。载体属集成 IT（`-Pintegration-test`），门禁归属为灰度前门禁。
23. **重试上限**：`resume_attempts=3` 时 `resumeReady` 恒 false、抢占 SQL `rows=0`，前端提示「续跑多次失败」。
24. **`DENIED`/`rejected` 映射**：decide 提交 `REJECTED` 后断言 DB 落 `status='DENIED'`；`GET /decision` 返回 `rejected=1`、`approved=0`；`resumeReady` 为 true（全拒绝也需续跑）。
25. **配置注入链可达（v3.4，N1；v3.6 修正入口表述）**：断言 resume 链路构造的 `RunnableConfig` **确实抵达** graph 入口——首次链路是 `graph.stream(inputs, config)`，resume 链路是 `graph.streamFromInitialNode(state, config)`（§5.4.4），**两处都要验**。用探针在 `graphStream` 内打印 `config.threadId()` 与 `config.metadata()` 是否含 `addHumanFeedback` 产物与 `TenantContextSnapshot.METADATA_KEY`；同时断言首次链路 `threadId` 为 `ag:{tenantId}:{UUID}` 而非 `sessionId`。**这是 v3.3「rc 无注入入口」的直接回归项**，也是 v3.6 R1「首次链路 config 无人构造」的守卫。
26. **threadId 五处一致（v3.4，N2）**：一次挂起后断言 `RunnableConfig.threadId()`、`tool_approval_request.thread_id`、`APPROVAL_REQUIRED.threadId`、`SUSPENDED.threadId`、resume 请求的 `resumeThreadId` **五处取值完全相同**，且均匹配 `^ag:\d{1,19}:{UUID}$`。
27. **query 闭环（v3.4，N3；v3.7 修 R1 升级为完整链路用例；v3.8 修 N1 明确三段分工）**：必须**三段都测**，只测一段抓不到 v3.6 的「`ResumeInputs.queryText` 是死字段」与 v3.7 的「Service→Controller 无传递链」两个缺陷。
    - **写入侧**：挂起后断言 `tool_approval_request.query_text` **非空且等于本轮用户原始输入**（由 `ToolApprovalService.createGraphRequest(..., query)` 落库）。
    - **传递侧**：构造 `ResumeCommand(threadId, headerTenantId, currentUserId, new AtomicBoolean(false))` 调 `AgentApprovalResumeService.resume(command)`（**v3.10 修 A1/A2：入参不再是裸 `threadId`**），断言返回的 `ResumeStream` 四个元数据字段（`queryText`/`sessionId`/`requesterUserId`/`snapshot`）**全部非空**，且 `queryText` 等于写入侧那个值。**这一段是 v3.7 的缺口**：v3.7 只定义了「从 DB 读到 `ResumeInputs.queryText`」，但 `executeStream(...)` 返回 `Flux<AgentStreamEvent>`，该字段没有任何出口能到达 web 模块。
    - **落库侧**：`ChatController.resume()` 的 `doOnNext(DONE)` 调 `persistAndEvaluateStreamResult(...)` 时第 6 参 `query` **非空且等于 `ResumeStream.queryText()`**；落库的对话记录中 user 消息即该 query。断言方式：`ArgumentCaptor` 捕获第 6 参，并对 `RagSessionService.saveConversation(...)` 做 `verify` 取 `query` 实参。
    - **禁止**从请求体取 query（resume 请求体只有 `resumeThreadId`，无 query 字段；若实现成「前端回传 query」则等于信任客户端，且刷新页面后前端无从得知）。
    - 对照探针 P16（§2.4/§8-9）：P16 在最小图上只验证**写入侧 + 传递侧**（agent 模块内可闭合），**落库侧**必须在本项验证——`saveConversation` 属 rag 模块、由 web 模块调用，最小图 classpath 上没有该 Bean（v3.8 修 Y1）。
28. **messages 不翻倍（v3.5，R1+R3）**：挂起前记录 checkpoint 内 `messages` 的 `size()` 与末条消息内容；resume 后断言 `messages.size()` **完全相等**（不是「≥」），且末条消息仍是挂起前的最后一条。**只断言「不丢失」会漏掉 `AppendStrategy` 二次 append**（§5.4.4）。
29. **resume 不注入 messages（v3.5，R3）**：resume 请求体只含 `resumeThreadId` 时，断言 `graphStream` 的 resume 分支**未**执行 `inputs.put("messages", ...)`、`DEFAULT_INPUT_KEY` 未被置空（用 spy/断言 state 内该键非空）；并断言若误传空列表，历史不会被清空（防御性断言）。
30. **`_graph_execution_id_` 语义（v3.5 建项，v3.7 修 G8 为双向断言）**：resume 后断言 ① state 内该键**非空**（保证 `GraphObservationLifecycleListener` 未静默跳过，观测/指标有产出）；② 该键**等于挂起前 checkpoint 内的值**（证明续跑复用首次 execution id，而非每次新生成）。仅断言「非空」无法区分两种实现，见 §5.4.4。
31. **resume 归属原发起人（v3.5，Y4′；v3.9 扩 Y4 租户断言；v3.10 修 A2/B1）**：由**另一用户**（同租户、有审批权）发起 resume，断言工具调用记录与落库对话的 `userId` 仍为**原发起人**（审批单 `requester_user_id`），不是 resume 请求的操作人；且 `TenantStreamContext` 不是 `captureNow()` 产物。**并断言租户取值闭环（v3.9 修 Y4）**：① 审批单 `tenant_id` 与请求头 `X-Tenant-Id` 不等时返回 **HTTP 403**（走 §5.4.3「出口 A」：`throw AccessDeniedException`，**不是 `streamFailBody` 的 HTTP 200**；不区分「不存在」与「无权」）——**该断言成立的前提是 `headerTenantId` 真的传进了 Service**，故本项同时必须验证 `ResumeCommand.headerTenantId()` 被消费（v3.10 修 A2：v3.9 的 Service 签名只有 `resume(threadId)`，该断言无从求值）；② 落库用的 `verifiedTenantId`（即 `snapshot.getTenantId()`）**等于**请求头值，证明「DB 快照可信」这一前提已在第 1 步闭环，而非绕过既有「只信请求头」约定。
32. **调用链透传（v3.5，R2）**：断言 `ChatController.chatStream()` 生成的 `threadId` 经 `RagAgentService.processWithHistoryStream` → `executeStream` → `runStream` → `graphStream` **逐层原值抵达**（每层打点比对），且 `sessionId` 与 `threadId` 不相等。
33. **resume 端点 SSE 兜底与返回类型（v3.9 新增，修 Y3/S1/S2；v3.10 修 B1；v3.11 修 D1/新增 ⑤；v3.12 修 G3）**：① 建流前失败须按**两条出口**分别断言（v3.10 修 B1：v3.9 把二者混为一条）——**出口 A（校验失败：审批单不存在 / 跨租户 / 跨用户 / `query_text` 为空）**：响应为 `GlobalExceptionHandler` 产出的统一响应体，**HTTP status 为 403 或 500，不得是 200**；**出口 B（降级：灰度关闭 / 线程池满 / 熔断打开）**：响应为 `streamFailBody(...)` 产出的统一响应体 `R<T>`（JSON）、**HTTP status 恒为 200 且 `code` 在 body**，且**不是 500**（证明端点返回类型是 `Object` 且未声明 `produces`）；② 客户端中途断开 → `.doOnCancel` 置 `cancelled=true`，`runStream` 内 `cancelled.get()` 命中后抛 `CancellationException`、**不发 DONE、不落库**——**该断言成立的前提是 Controller 的 `cancelled` 与 Service 传给 `executeStream(...)` 的是同一个对象**（v3.10 修 A1，见 §5.4.3 第 6 步）；③ 流内回调抛不可预期异常 → `.onErrorResume` 吞掉并返回 `Flux.empty()`，异常**不穿透**到 `GlobalExceptionHandler`（I4）；④ 端点返回后请求线程 `TenantContext` 已 `clear()`（`finally` 生效，非 `doFinally`），复用该线程的下一次请求上下文为空；**⑤ 熔断许可归还时机（v3.11 修 D1，v3.12 修 G3 措辞）**：`resume(...)` 返回后立即用 `CircuitBreaker.Metrics` 断言 **`onSuccess` 已在建流返回处同步记账**（`getNumberOfBufferedCalls()` 递增、`getNumberOfSuccessfulCalls()` 递增，**而非断言「许可池内部状态」——`Metrics` 并无「当前可用许可数」这类 getter**），**不等流 DONE**——与 `RagAgentService.java:271-275`「建流成功即 `onSuccess`」同构；建流阶段抛 `RuntimeException`（含池满 `RejectedExecutionException`）时断言 `getNumberOfFailedCalls()` 递增（走 `onError` 而非 `releasePermission()`，否则失败率恒 0、熔断器永不打开）；源码级断言 `AgentApprovalResumeService` 内 `onSuccess` 不与 `.doFinally(`/`.doOnTerminate(`/`.doOnComplete(` 同现。

## 8. 探针与自测步骤（探针先行，不改业务代码）

全部探针在**运行时 classpath**（bootstrap 的 AF 1.1.2.2 + GC 1.1.2.2）执行。

1. **P1 挂起帧可见性**：最小图 + 单个需审批工具，断言 `stream()` 是否产出 `InterruptionMetadata` 元素；并断言 `:177` 处 `lastOutput` 保存的末帧类型（**不要**断言 `blockLast` 返回值——它作用在 `Flux<AgentStreamEvent>` 上，类型恒为 `AgentStreamEvent`）；附带打印挂起与续跑前后 `GraphThread.is_released` 的变化，观察框架是否调用 `release()`。
2. **P2a 时序（P0）**：断言挂起后 `AGENT_MODEL_FINISHED` 是否已产出、`roundFinishedText` 取值。
   **P2b hook 顺序（高）**：打印 `SkillsAgentHook.getOrder()` 与 `HumanInTheLoopHook.getOrder()` 及实际执行序。
   **P2c REJECTED 是否真不执行（P0）**：构造 REJECTED 反馈，断言工具**是否真的未被调用**（若被调用，§7-3 的断言口径须改）。
   **P2d 参数回填（v3.4 降级为实施后回归，不在本节执行）**：字节码已定死 `ToolFeedback.getArguments()` 全方法仅 1 处调用（偏移 `:252`），位于 `EDITED` 分支内，本方案不走该分支，风险在架构上不存在。改为 §7 的一条回归断言。
   三项（P2a/P2b/P2c）**分别判定**——v3.2 把四件事合成一条 P2，任一项失败无法定位。
3. **P3′ 恢复触发（高，回归断言；v3.6 降级）**：恢复触发条件已由 `GraphRunnerContext` 构造器字节码 `:26-45` 静态定死（`HUMAN_FEEDBACK` metadata 存在 → 必走 `initializeFromResume`），**不再作为 P0 未知项**。本节只保留回归断言：① 只用 `addHumanFeedback(im)`（不调 `.resume()`）时 `saver.get(rc)` 非空；② `im` 覆盖全部需审批 tool_call；③ `.resume()` 在 HITL 场景抛 `IllegalArgumentException`、在 workflow 普通门节点不抛。任一条不成立说明框架升级改变了行为。
4. **P4′ 续跑输入注入路径（P0，v3.5 重写、v3.6 加固、v3.13 定案）**：主验 (c) `streamFromInitialNode(自建空基座 OverAllState, rc)` + **保留图原生策略**；(a) `stream(空 Map, rc)` 与 (b) `stream(cp.getState(), rc)` 作**反向回归**（预期 (a) 丢 messages、(b) 翻倍）。每条都断言 ① `messages` **不丢失** ② `messages.size()` **与挂起前完全相等**（防 `AppendStrategy` 二次 append）③ 租户快照 / 工具上下文完整 ④ **枚举 `graph.getKeyStrategyMap()` 中所有 `AppendStrategy` 键，逐一比对 `size()` 不翻倍**（v3.6 修 Y1）。**仅断言「不丢失」不足以判定通过**——(b) 会翻倍且仍然「不丢失」。
   > **v3.13 补充测得的实际数字**（`AgentFrameworkHooksProbeTest`，运行时 classpath AF 1.1.2.2 + GC 1.1.2.2）：(a) `frames=6, before=2, after=3`（丢历史）；(b) `frames=6, before=2, after=5`（翻倍）；(c) `frames=6, before=2, after=5`。**注意 (c) 的 `after=5` 不是翻倍**：这里的 `after` 是续跑后**新产生**的 state（含本轮新增的 user/tool/assistant 消息），而 `rebuildState` 阶段的空基座合并已由 P4‴ 单独验证为 `2 → 2, identical=true`。两者口径不同，判据以 P4‴ 为准。
5. **P5′ saver 上下文（P0）**：在框架调度线程内，对 `loadedCheckpoints` / `insertedCheckpoint` / `updatedCheckpoint` / `releasedCheckpoints` **四个钩子逐个**打印 `TenantContext.getSchema()/getTenantId()`，验证从 `rc.metadata` 取快照并 `apply()` 后 checkpoint 落在租户 schema 而非 public / fail-fast。
6. **P7′ `streamFromInitialNode` 隐式契约（P0，v3.5 新增，v3.7 修 G8）**：确认该入口**不经过** `stateCreate`，因此 ① 若 checkpoint state 内**已有** `_graph_execution_id_`（首次链路 `stateCreate` 注入并持久化），续跑会**复用**该值 —— `putIfAbsent` 恒不生效，**不要**期望新生成；② 未显式 `registerKeyAndStrategy` 的键会被 `input()` 静默丢弃；③ 缺失 `_graph_execution_id_` 时 `GraphObservationLifecycleListener.startGraphObservation` **静默 return**（无异常、无日志），graph 观测与指标全部缺失。探针须**同时打印挂起前与续跑后该键的实际取值**，据此确认「复用」而非「新生成」（§5.4.4 第 4 步）。
7. **P14 首次链路 config 构造与 ctx 归属可达性（P0，v3.6 新增，v3.7 扩为五条）**：普通对话（非 resume）跑一次，断言 ① `RunnableConfig` 确实抵达 `graph.stream(inputs, config)`（在 `graphStream` 内断点或日志）② `config.threadId()` 等于 `ChatController` 生成的 `ag:{tenantId}:{UUID}` ③ `metadata` 含 `rag.tenant-context-snapshot` 且 5 个业务键齐全；**④（v3.7 新增）首次链路 `TenantStreamContext` 是 `captureNow()` 产物**（本就该如此，作为与 resume 侧 `forResume` 的对照组）；**⑤（v3.7 新增）在 resume 链路上断言 `ctx.userId()` 等于审批单 `requester_user_id`、且该 `ctx` 来自 `forResume(snapshot)` 而非 `captureNow()`**（可通过 `ctx.snapshot()` 的 `sessionId`/`userId` 与请求线程 ThreadLocal 不一致来区分）。直防 R1「首次链路 config 无人构造」与 R4「resume 侧 ctx 用错工厂」。
8. **P15 state 构造点单一性（P0，v3.6 新增，v3.7 收紧）**：resume 期间统计 `graphStream` 内三个动作的调用次数（Mockito `verify(..., times(1))` 或字节码埋点），断言 ① `saver.get(rc)` **恰好 1 次** ② `ResumeInputs.rebuild(...)` **恰好 1 次** ③ `graph.streamFromInitialNode(...)` **恰好 1 次** ④ 三者调用栈均来自 `graphStream`（不是 `AgentApprovalResumeService`）⑤ `runStream` 的 SSE 事件流、idle/overall 超时、`DONE` **事件产出**均未被绕过（`runStream` 不负责落库，v3.8 修 N1）。直防 R3「两处构造 state」与 R2「saver 来源不明」。
9. **P16 query 传递闭环（P0，v3.7 新增修 R1；v3.8 收窄边界修 Y1；v3.10 随 A1/A2 改入参）**：最小图 + 需审批工具跑一轮挂起 → 断言 ① `tool_approval_request.query_text` **等于本轮用户原始输入**（写入侧）；② 构造 `ResumeCommand(threadId, 审批单.tenant_id, 审批单.requester_user_id, new AtomicBoolean(false))` 调 `AgentApprovalResumeService.resume(command)` → 断言返回的 `ResumeStream` 的 `queryText()` **非空且等于该 `query_text`**，且 `sessionId()`/`requesterUserId()`/`snapshot()` 均非空（传递侧）。**探针断言内容不变**，仅入参从 `resume(threadId)` 改为 `resume(command)`。**本探针不涉及 `saveConversation`**：该类在 rag 模块（`RagSessionServiceImpl.java:74`）、由 web 模块 `ChatController` 调用，最小图 classpath 上不存在该 Bean，断言它会让「最小图可跑」名不副实；落库侧由 §7-27 在完整链路上验证。**只测写入侧无法发现「query 传不到 web 模块」**——v3.6 断在「字段无消费点」，v3.7 断在「有消费点但无传递通道」（`executeStream` 返回 `Flux<AgentStreamEvent>`，事件模型无 query 字段）。
10. **P17 saver 可达性（P0，v3.7 新增，修 R2；v3.8 修 Y4 定位）**：在 `graphStream` 内断言 `graph.compileConfig.checkpointSaver()` **返回非空 Optional**，且该 saver 实例与 `AgentFactory.create()` 内 `ReactAgent.builder().saver(...)` 注册的是同一个（`assertSame`）；再断言 `saver.get(rc)` 对刚挂起的 threadId 返回非空。**这是唯一能在编译期之外发现「saver 无来源」的探针**——v3.6 的 `saver` 变量在文档里凭空出现，编译时才会炸，而编译失败会被误判为「签名改造没做完」。**本探针防的是「saver 未注册/注册到别的实例」，不是「`AgentFactory` 有 `Builder` 嵌套类」**：`AgentFactory` 是项目内 `@Component public class`（`AgentFactory.java:36-37`），无嵌套 `Builder`；`saver(...)` 是框架 `com.alibaba.cloud.ai.graph.agent.Builder` 的方法，由 `ReactAgent.builder()` 返回后调用。
11. **线程与超时探针（附带测量，不计入十二项）**：测量新 SSE resume 的线程占用，确认续跑流复用 `idleTimeoutSeconds` / `overallTimeoutMinutes`。

**P6′ 实施后回归（v3.3 从探针表移出）**：v3.2 把「DDL 权限 / 脱敏闭环 / 重复帧」列为探针，但三者都不是「实施前未知」，而是「实施后必须成立的断言」。改为 §7 第 15/17/19 项集成测试，在实现完成后回归。

> **探针载体必须先修（v3.2）**：仓库现有 `GraphCoreApiProbeTest.java:130` 的断言写作 `isAssignableFrom(...) || true`，**恒真**，且 `NodeOutput` 与 `InterruptionMetadata` 的 `isAssignableFrom` 方向写反。该测试当前**不构成任何约束**（全文件仅 1 个 `@Test`），§2.2 的反编译结论在仓库内无可复现载体。实施第一步是把它改成真实断言（去掉 `|| true`、修正方向），否则上述 P1~P5′（含 P2a~P2c）全部「跑通」也不代表任何东西。文件完整路径：`company-rag-workflow/src/test/java/com/company/rag/workflow/engine/GraphCoreApiProbeTest.java`。
>
> **✅ 已修复（v3.10，本文档范围外已落地）**：`assertInterruptionMetadataHasNode()` 已改为三条真实断言——① `NodeOutput.node()` 为 `public` 且返回 `String`；② `NodeOutput.isAssignableFrom(InterruptionMetadata)`（方向已修正）；③ `InterruptionMetadata` **未自行声明** `node()`（保证门节点 id 仍继承自 `NodeOutput`）。已实跑 `mvn -o -pl company-rag-workflow test -Dtest=GraphCoreApiProbeTest` → **Tests run: 1, Failures: 0, Errors: 0**，全仓库不再有 `|| true` 恒真式（`grep` 仅命中该行注释）。P1~P5′ 的可信度前提已满足。

## 9. 改动清单

| 模块 | 文件 | 动作 |
|---|---|---|
| tenant | 新增 `db/TenantAwareDataSource`（自 workflow 迁移） | 新增/迁移 |
| tenant | pom **不加** graph-core | 不变 |
| workflow | 删除 `engine/TenantAwareDataSource`；`WorkflowGraphRegistry` 改 import | 改 |
| workflow | `engine/TenantAwarePostgresSaver`、`engine/WorkflowStateSerializer` 保留 | 不变 |
| agent | 新增 `checkpoint/AgentTenantPostgresSaver`（含 `ensureTablesForCurrentTenant` 同语义；覆写 4 个 `protected` 钩子做快照 apply/clear） | 新增 |
| agent | 新增 `checkpoint/AgentGraphStateSerializer`（与 workflow 侧同口径，加一致性测试） | 新增 |
| agent | 新增 `approve/AgentApprovalToolRegistry`（受 `approval.enabled` 约束） | 新增 |
| agent | 新增 `approve/AgentApprovalResumeService`（**签名 `ResumeStream resume(ResumeCommand command)`，唯一入口、不得有 `resume(String)` 重载**（v3.10 修 A1/A2）；职责：threadId 整体抢占 + 从 DB 读 `query_text` + 重建 `InterruptionMetadata` + 构造 `RunnableConfig`/`ResumeInputs`/`TenantStreamContext.forResume(snapshot)` + 调 `executeStream(...)`（`cancelled` 取 `command.cancelled()` 作第 3 参、`ctx` 作第 4 参）续跑 + **返回 `ResumeStream`**；第 1 步鉴权用 `command.headerTenantId()` / `command.currentUserId()`；**不读 checkpoint、不调 graph、不落库**，state 重建归 `graphStream`、落库归 `ChatController.resume()`，§5.4.3/§5.4.4）；**依赖注入清单必须登记（v3.11 修 D2/D4）**——① `CircuitBreakerRegistry`（**与 `RagAgentService` 同一个 Spring Bean**，用于「熔断门控在 resume 链路的落点」方案 A 的 `tryAcquirePermission`/`onSuccess`/`onError`，见本表末尾）；② `StreamingAgentExecutor`；③ `ToolApprovalRequestMapper`；④ **流式运行时三值 `streamExecutor` / `streamIdleTimeoutSeconds` / `agentTimeoutMinutes`**——这三者当前是 `RagAgentService` 的 **private 字段且无 getter**（`RagAgentService.java:94`/`:102`/`:61`），其中 `streamExecutor` 更是 `RagAgentService` 构造器内 `new ThreadPoolExecutor(...)` 自建的实例池（`:143-152`，**不是 Spring Bean**；全仓唯一的 `@Bean` 流式池归属 document 模块的 `DocumentPipelineConfig.documentPipelineExecutor`（`ThreadPoolTaskExecutor`），**语义不同不得复用**），Service 侧无法自行获得；⑤ **注入 `RagAgentService`（独立依赖项，v3.12 提级登记）**——`AgentApprovalResumeService` 的构造器必须注入 `RagAgentService`，经其新增的三个 public getter（`getStreamExecutor()` / `getStreamIdleTimeoutSeconds()` / `getAgentTimeoutMinutes()`，见本表 `RagAgentService` 行）取上述三值——理由：零构造器改动、零既有测试影响，且保证 resume 与首次链路**共用同一个流式池**（若各自 `new` 一个池，`rag-agent-stream-` 线程命名断言与「流式池容量受控」语义双双失效）；**禁止**在 `AgentApprovalResumeService` 内自建线程池或另读 `@Value` | 新增 |
| agent | 新增 `approve/ResumeCommand`（`record(String threadId, Long headerTenantId, Long currentUserId, AtomicBoolean cancelled)`，**Controller→Service 的入参载体**，v3.10 修 A1/A2，§5.4.3） | 新增 |
| agent | 新增 `approve/ResumeStream`（`record(Flux<AgentStreamEvent> events, String queryText, TenantContextSnapshot snapshot, Long requesterUserId, String sessionId)`，**Service→Controller 的唯一传递载体**，v3.8 修 N1，§5.4.3） | 新增 |
| agent | `config/AgentFactory`：`ReactAgent.builder()` 的 `saver(...)` + `hooks(List.of(skillsHook, hitlHook))`（**注意**：`AgentFactory` 是项目内 `@Component public class`，**没有嵌套 `Builder`**；`saver(...)` 是框架 `com.alibaba.cloud.ai.graph.agent.Builder` 的方法，在 `AgentFactory.create()` 内由 `ReactAgent.builder()` 返回后调用，v3.8 修 Y4） | 改 |
| agent | `stream/NodeOutputMapper`：新增 `extractApproval`（**唯一识别 + 脱敏出口**，返回 `List<ApprovalFrame>`）；`map()` 对挂起帧产出**一条** `APPROVAL_REQUIRED`（`frames` 带整批、`requestIds` 留空），**不得返回空列表** | 改 |
| agent | `executor/StreamingAgentExecutor`：**签名与注入链改造（v3.5 扩为六处，v3.7 补第七处 `ctx` 职责登记）**——① `runStream(...)` 新增 `String threadId`、`RunnableConfig baseConfig`、`ResumeInputs resumeInputs` 三参；② `graphStream(messages, config, resumeInputs)` 不再自建 config，且 `inputs` 分叉（首次注入 `messages`+`DEFAULT_INPUT_KEY`，resume **不注入 messages**，走 `streamFromInitialNode`）；③ `configWithTenantSnapshot(threadId)` 参数由 `sessionId` 改为 `threadId`；④ `executeStream(...)` public 签名同步扩参；⑤ 类内注释「`sessionId` 作为 graph `threadId`」必须更正；⑥ 无参 `configWithTenantSnapshot()` **不改**（阻塞链路，§6.1.2）；⑦ **resume 分支内 `saver` 必须从 `graph.compileConfig.checkpointSaver()` 就近取**（本类无 `saver` 字段，§5.4.3.1/R2），`ctx` 值由调用方按 `forResume`/`captureNow` 分叉构造（§5.4.3.2/R4）。其余：`:177` 用 `AtomicReference<NodeOutput> lastOutput` 存末帧（**仅诊断**）；`:184` 读 `event.frames()` → **整批事务落单**（带 `threadId` 与 `query`）→ 补全 `requestIds` → 走 `:194` 发射；新增 `AtomicBoolean suspended`；`:209` 改条件 `SUSPENDED`/`DONE`；threadId 一轮一值（`ag:{tenantId}:{UUID}`，**不内嵌 sessionId**） | 改 |
| agent | `service/RagAgentService`：① `processWithHistoryStream(...)` 新增 `String threadId` 入参并透传（§5.4.3.2）；② **新增三个 public getter `getStreamExecutor()` / `getStreamIdleTimeoutSeconds()` / `getAgentTimeoutMinutes()`（纯读、不改字段与构造器语义），供 `AgentApprovalResumeService` 注入后取值**（D4 修法，§5.4.3 第 6 步已写死来源；getter 不属 `executeStream`/`runStream` 的 32 处签名影响面，计数不动） | 改 |
| agent | `stream/TenantStreamContext`：新增 `forResume(TenantContextSnapshot)` 工厂（业务字段取 DB 快照、`ContextSnapshot` 取当前请求，§6.1.1） | 改 |
| tenant | `context/TenantContextSnapshot`：**方案 A**，补 `getUserId()` / `getTenantCode()` / `getSessionId()` 三个 getter（当前仅 `getTenantId()`/`getSchema()`，`forResume` 会编译失败，§6.1.1）。只加方法、不改字段与构造器语义。**注意**：`company-rag-rag` 下另有同名 `workflow/TenantContextSnapshot`，本次**不动**它 | 改 |
| agent | 新增 `checkpoint/ResumeInputs`（**仅承载 `resumeUpdates`**，`rebuild(Checkpoint, Map<String,KeyStrategy>)` 生成 `OverAllState`，§5.4.3.1；**不含 `queryText`**——落库元数据走 `ResumeStream`，v3.8 修 N1） | 新增 |
| agent | `pom.xml`：**新增 `redisson` 依赖**（§6.6-2 的锁与 §6.6-3 的清理任务的前置条件，当前模块无此依赖） | 改 |
| agent | `stream/AgentStreamEventType`：+`APPROVAL_REQUIRED`、`SUSPENDED` | 改 |
| agent | `stream/AgentStreamEvent`：+`requestIds`（`List<String>`）/`frames`（`List<ApprovalFrame>`）/`threadId`（5 处工厂同步改，新增 `approvalRequired`/`suspended` 两个工厂） | 改 |
| agent | `approve/ToolApprovalService`：新增 `createGraphRequest(name, params, sessionId, toolCallId, threadId, query)`（**6 参，含 query**，不注册 latch）；**新增 `isResumeReady(String threadId): boolean`（v3.7 修 G4，§5.5 的唯一判定式实现点）**；`approve()` 按 `approval_mode` 分流；`await` 保留给 SYNC 通道 | 改 |
| agent | `approve/ToolApprovalStatus`：+`APPROVED`（**当前是 `final class` + `String` 常量，不是 enum**，新增常量即可，无需改类型）；`EXECUTED` 语义收窄 | 改 |
| agent | `approve/ToolApprovalRequest`：+7 字段（含 `resume_started_at`） | 改 |
| agent | `approve/ToolApprovalConverger`：条件更新（含 `approval_mode`）+ Redisson 锁 + 超时**不跑**续跑流 | 改 |
| agent | 新增 `checkpoint/CheckpointReclaimJob`（按 schema 逐租户、按 `saved_at` 清理、Redisson 锁） | 新增 |
| rag | `config/AggregatedToolCallbackProvider`：**移除 `await`**，保留 fail-closed 兜底判定 | 改 |
| agent | `tool/AgentToolRegistry.executeTool`：**不改**（保留同步审批） | 不变 |
| agent | `approve/ToolApprovalRequestMapper`：**当前是空 `BaseMapper`**，`ON CONFLICT DO NOTHING` 需新增自定义 `@Insert` 方法（无现成载体） | 改 |
| web | `controller/ToolApprovalController`：+`POST /decide`（body 带 threadId）、+`GET /decision?threadId=`；`/pending` 新增**可选** `mode` 参数（不传=不过滤，向后兼容）；旧 `/{id}/approve|deny` 限定 `mode=SYNC`；threadId **结构白名单**校验（`^ag:\d{1,19}:{UUID}$`，长度 ≤64）；`REJECTED → DENIED` 显式映射 | 改 |
| web | `controller/ChatController`：+`/api/chat/agent/resume`（SSE，body 带 resumeThreadId）；**返回类型与落库职责**（v3.7 修 R1；v3.8 修 N1 定死传递链；v3.9 修 N1/Y3/Y4/S1/S2；v3.10 修 A1/A2/B1/B3/C3）——① **返回类型必须是 `Object`**，与 `chatStream()`（`:270`）一致、且不声明 `produces`：否则建流前失败时错误响应体找不到 SSE 转换器 → `HttpMessageNotWritableException` → 500（源码注释 `ChatController.java:265-267` 已写明该陷阱）；**错误出口按 §5.4.3「两条错误出口」表分流**：校验失败 `throw` 走 `GlobalExceptionHandler`（HTTP 403/500），降级才 `return streamFailBody(...)`（`:364`，`ResponseEntity.ok()` → HTTP 200 + body `code`；内部已钉 `Content-Type: application/json`，因流式客户端带 `Accept: text/event-stream`，裸 `R` 会被协商成 SSE 而写不出去）；② **Controller 构造 `AtomicBoolean cancelled` 与 `ResumeCommand`**：resume 端点方法签名写死为 `public Object resume(@RequestBody @Validated ResumeRequest request, @RequestHeader(value="X-Tenant-Id", required=false) Long headerTenantId, HttpServletResponse response)`，`String resumeThreadId = request.resumeThreadId()`（**来源是 `ResumeRequest`，不再是裸变量**）；`currentUserId` 取 `SecurityContextHolder` 的 `SecurityUser.getUserId()`（与 `chatStream()` `:295-300` 同源），然后 `new ResumeCommand(resumeThreadId, headerTenantId, currentUserId, cancelled)`，再 `ResumeStream resumeStream = resumeService.resume(command)`，最后 `return resumeStream.events().doOnCancel(() -> cancelled.set(true)).doOnNext(DONE -> persistAndEvaluateStreamResult(event.result(), resumeStream.snapshot(), resumeStream.snapshot().getTenantId(), resumeStream.requesterUserId(), resumeStream.sessionId(), resumeStream.queryText())).onErrorResume(e -> { log.error(...); return Flux.empty(); })`——**`cancelled` 必须是传给 `resume(command)` 的同一个对象**（v3.10 修 A1：Service 把它作为 `executeStream(...)` 第 3 参传下去，若 Controller 另建一个，`doOnCancel` 置位的是孤立对象，`StreamingAgentExecutor.java:185` 的 `cancelled.get()` 恒假）；**三个兜底缺一不可**（`.doOnCancel` / `.onErrorResume` / `cancelled` 须与 `chatStream()` `:335-348` 逐项对齐，`:347` 的 I4 铁律「SSE 已开写后不得让异常穿透 GlobalExceptionHandler」同样适用）；**建流调用须包 `try/catch (RejectedExecutionException \| CallNotPermittedException)` 降级为 `streamFailBody(503, ...)`**（与 `chatStream()` `:318-326` 一致，I5）——其中 `RejectedExecutionException` 来自 `StreamingAgentExecutor.java:145` 的 `streamExecutor.execute(...)`（AbortPolicy），`CallNotPermittedException` **要求 resume 链路复用 `rag-agent` 这个 `CircuitBreaker`**（见下方「熔断门控」）；**快照一律取 `resumeStream.snapshot()`（DB 重建），禁止 `TenantContextSnapshot.captureNow()`**——后者会把 `userId` 记成审批人（§6.1.1、§7-31）；③ **`finally` 中调 `TenantContext.clear()`**，与 `chatStream()` `:350-355` 一致（不可挂 `doFinally`——终止信号可能落在池线程，会误清池线程自身上下文）；与 Service 第 7 步构成**双重清理，实测无害**（v3.10 修 C5，理由见 §5.4.3 第 7 步）；④ **鉴权**：`@PreAuthorize("isAuthenticated()")` + `@RequestHeader(value="X-Tenant-Id", required=false) Long headerTenantId`，为 null 即拒绝（fail-closed，§6.4）；`headerTenantId` **必须经 `ResumeCommand` 传入 Service**（v3.10 修 A2：v3.9 只登记了 Controller 侧取值，Service 侧无消费点，`审批单 tenant_id == X-Tenant-Id` 无法求值）；四个落库元数据**全部来自 `ResumeStream`**（其值源自审批单与 DB 快照，**不信任请求体**），Controller 侧不再查 DB、不再从 MDC 取；**`chatStream()` 入口生成 `threadId`（`ag:{tenantId}:{UUID}`）并透传**（§5.4.3.2）；**校验注解写法与既有先例对齐**（v3.6 修 Y4，详见下方说明）——`chat()`（`:109`）与 `chatStream()`（`:270`）的 `@RequestBody` 前加 **`@Validated`**（不是 `@Valid`），类上**不加**类级注解 | 改 |
| web | 新增 `controller/dto/ResumeRequest`（**v3.11 修 D3 补登记**——v3.10 的 C3 修订要求 resume 端点的 `@RequestBody` 配 `@Validated`，但该 DTO 本身从未在改动表出现，属「修订落不到地」）：`record ResumeRequest(@NotBlank String resumeThreadId)`，放在 web 模块 `controller/dto/` 下与 `ChatRequest` 同级约定；**只承载 `resumeThreadId` 一个字段**——`headerTenantId` 来自 `@RequestHeader`、`currentUserId` 来自 `SecurityContextHolder`，**都不得进请求体**（§6.4 fail-closed，防客户端伪造租户/用户）；`@NotBlank` 的触发前提是 `ChatController.resume()` 的参数级 `@Validated`（`:664` 结论段三处之一） | 新增 |
| rag | `response/ChatRequest`：**模块归属更正（Y1）**——该类在 `company-rag-rag/src/main/java/com/company/rag/rag/response/ChatRequest.java`，**不在 web 模块**，v3.3 的 §9 归错了模块。加 `sessionId` 的 `@NotBlank`+`@Size(max=128)`，需 import `jakarta.validation.constraints.*`（`spring-boot-starter-validation` 已由 `company-rag-common` 传递引入，无需新增依赖） | 改 |
| web | `templates/index.html`：消费 `APPROVAL_REQUIRED`/`SUSPENDED`；`sawDone` 判定；`SUSPENDED` 后切 `decision` 轮询并自动发起 resume；工具卡状态 | 改 |
| web | `templates/approval-center.html`：工具表格**新增 status 列**（`:46-71` 当前无此列）、GRAPH 单隐藏逐单 approve/deny 按钮（`:339/356`）改走整批决策、按 `approval_mode` 分流文案、`:341` 文案更正；doc 发布历史 tab（`:119-121`/`:620`）**不改** | 改 |
| bootstrap | `SchemaMigrationConfig`：`tool_approval_request` **+7 列**（含 `resume_started_at`）；**per-schema try/catch + 逐条执行 + 列存在性 fail-fast**，本 runner 不降 warn | 改 |
| tenant | `TenantServiceImpl`：同 DDL 同步改（`buildCreateTableSql` 实参 **23 → 31**，+**8** 条 ALTER；`buildCreateIndexSql` **24 → 28**，+2 个索引共 4 个 `%s`；**合计新增 12 个 `%s`**，见 §6.3 对照表。**必须补 `idx_%s_tool_approval_toolcall` 唯一索引**，v3.6 漏建该索引导致跨文件一致性测试必挂。v3.16 修 I2：原写 30/+7/合计 11，随 T4 新增 `resume_epoch` 订正为 31/+8/合计 12） | 改 |
| 测试 | §7 **三十三类**（v3.5 新增 28~32 五项；v3.9 新增 33 项「resume 端点 SSE 兜底与返回类型」）+ §8 **十二项实施前探针**（P1/P2a/P2b/P2c/P3′/P4′/P5′/P7′/P14/P15/P16/P17）+ 1 项附带测量 + P2d/P6′ 实施后回归 | 新增 |
| 测试 | `StreamingAgentExecutorStreamTest`（**5 处** `executeStream(...)`：`:115/247/273/307/335`）、`RagAgentServiceStreamTest`（**7 处** `processWithHistoryStream(...)`：`:96/113/127/139/154/172/187` + **9 处** `executeStream(...)` mock matcher：`:88/123/135/149/159/169/174/181/192`）与 `ChatControllerStreamTest`（**11 处** `processWithHistoryStream(...)`：`:100/112/122/134/145/154/164/170/247/278/321`，web 模块）因签名扩参必须同步改（§5.4.3.2），**合计 32 处** | 改 |
| 测试 | **DDL 跨文件一致性测试单列（v3.4，Y8）**：新增 `ToolApprovalDdlConsistencyTest`，解析 `SchemaMigrationConfig` 与 `TenantServiceImpl` 两份 DDL 文本，断言 `tool_approval_request` 的**列名集合（含 8 个新列，v3.16 修 I1）与索引名集合逐项相同**。现有 `TenantServiceImplSchemaTest:94-102` 只断言表名/策略名/无残留 `%s`，**无法防列名漂移**，不能替代 | 新增 |
| 测试 | `GraphCoreApiProbeTest.java:130`：去掉 `\|\| true` 恒真断言、修正 `isAssignableFrom` 方向（当前不构成任何约束）。**实施前必须先修**，否则 P1 探针结论不可信（Y6）。文件实际路径：`company-rag-workflow/src/test/java/com/company/rag/workflow/engine/GraphCoreApiProbeTest.java`。**✅ v3.10 已修完并实跑通过**（1 用例 0 失败），本条转为「已闭环」记录 | 改 |

**熔断门控在 resume 链路的落点（v3.10 修 B3）**：`CallNotPermittedException` 只由 `RagAgentService.java:252-255` 的手动门控抛出（`circuitBreaker.tryAcquirePermission()` 失败即抛），而 resume 链路**不经** `processWithHistoryStream(...)`，故 v3.9 在 resume 端点登记 `catch (CallNotPermittedException)` 时**没有异常来源**。两种收法只能选一，本方案选 A：

- **A（采用）**：`AgentApprovalResumeService` 调 `executeStream(...)` 前，用**同一个** `circuitBreakerRegistry.circuitBreaker("rag-agent")` 做一次 `tryAcquirePermission()` 门控，失败抛 `CallNotPermittedException`；**建流成功即刻 `onSuccess`、建流阶段抛异常即刻 `onError`，都不等流终止**（v3.11 修 D1）。这与 `RagAgentService.java:267-281` **完全同构**：

  ```java
  // 与 RagAgentService.processWithHistoryStream(...) 逐句对齐，不得改成「流终止回调」
  CircuitBreaker circuitBreaker = circuitBreakerRegistry.circuitBreaker("rag-agent");
  if (!circuitBreaker.tryAcquirePermission()) {
      throw CallNotPermittedException.createCallNotPermittedException(circuitBreaker);
  }
  long start = System.nanoTime();
  try {
      Flux<AgentStreamEvent> events = streamingAgentExecutor.executeStream(...);
      // 建流成功即记账并归还许可，不等流结束
      circuitBreaker.onSuccess(System.nanoTime() - start, TimeUnit.NANOSECONDS);
      return new ResumeStream(events, queryText, snapshot, requesterUserId, sessionId);
  } catch (RuntimeException e) {
      // 建流阶段失败（含池满 RejectedExecutionException）必须用 onError 而非 releasePermission：
      // 两者都归还许可，但只有 onError 计入失败率
      circuitBreaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, e);
      throw e;
  }
  ```

  **`onSuccess`/`onError` 的时机必须与首次链路一致（v3.11 修 D1）**：`RagAgentService.java:271-275` 在 `executeStream` 返回 `Flux` 后**立即** `onSuccess`，源码注释写明理由——「建流成功即记账并归还许可，**不等流结束**：若把许可挂到流终止回调，一条流会占住许可长达 `timeout-minutes`，HALF_OPEN 的探测名额会被长流占满」。v3.10 曾写「成功则在**流终止时**回写」并自称「与 `RagAgentService.java:252-281` 同一语义」，**恰是源码明确排除的反模式**：把许可挂到 `.doFinally(...)` 会让 `rag-agent` 的 HALF_OPEN 探测名额被长流独占，熔断器在长流期间无法闭环判定。**不得**用 `.doFinally` / `.doOnTerminate` / `.doOnComplete` 回写。

  这样 Controller 侧 `catch (CallNotPermittedException)` 有真实来源，且满足 `.gientech/harness/iron-rules.md:27` R3「LLM 调用必须熔断」。**注意**：`CircuitBreakerRegistry` 已在 agent 模块内（`RagAgentService` 构造器**第 3 参**，`RagAgentService.java:110-113`——v3.11 修 E2，v3.10 误写「第 4 参」，第 4 参实为 `corePoolSize`），`AgentApprovalResumeService` 直接注入即可，不新增依赖；**注入职责已在 §9 Service 行登记**（v3.11 修 D2）。
- **B（不采用）**：删掉 resume 端点的 `CallNotPermittedException` catch 分支。看似更简单，但会让 resume 绕过熔断——`iron-rules` R3 直接违规，且首次链路被熔断时用户仍能靠 resume 打进去，熔断形同虚设。

`RejectedExecutionException` 不受此影响，它由 `StreamingAgentExecutor.java:145` 的 `streamExecutor.execute(...)` 同步抛出，来源明确。

## 10. 风险与边界

- **P1/P2a/P2c/P4′/P5′/P7′/P14/P15/P16/P17 未验证**：任一 P0 不成立即回退方案 A 的轮询提示层，不强行推进。这是本方案最大的不确定性。P3′ 已由字节码降为回归断言（§2.4），P2b 为高优先级但非阻断。
- **P2d 参数回填风险已排除（v3.4）**：v3.3 曾把它列为「唯一可能推翻 §5.1 的风险点」，预案是拆 `args_redacted` / `args_raw`（后者加密）两列。字节码复核后该预案**整段删除**——`ToolFeedback.getArguments()` 全方法仅 1 处调用（偏移 `:252`），位于 `EDITED` 分支内，本方案只产出 `APPROVED`/`REJECTED`，永不进入该分支。§5.1「唯一脱敏出口」不再有被推翻的可能，仅保留 §7 的一条回归断言。
- **两份 saver + 两份 serializer 需保持同步**：agent 与 workflow 各一份，表结构一致但代码分叉，框架升级需同步改两处。已用一致性测试守卫。
- **续跑答案需新 SSE 请求**：原连接已断，用户需在 approve 后由前端自动发起 resume 请求（§5.5 触发链）。前端状态机复杂度上升，但换来缺陷 A 真正消除。
- **checkpoint 增长**：新增清理任务，需 Redisson 锁保证多实例不重复清理；且清理只能按 schema 逐租户执行（表无 `tenant_id`）。
- **`SUSPENDED` 语义新增**：前端与任何下游消费者需识别新事件类型，旧前端收到未知类型会被 if/else 链忽略而非报错。
- **`AgentStreamEvent` record 破坏面**：加 3 个字段（`requestIds`/`frames`/`threadId`），5 处静态工厂必须同步改，否则编译失败。
- **resume 的 state 重建**（§5.4.4）是本方案实施难度最高的一环：必须走 `streamFromInitialNode` + 自建 `OverAllState`，且 `messages` 必须强制 `ReplaceStrategy`（否则 `AppendStrategy` 导致消息翻倍），还必须手工补 `_graph_execution_id_`（否则 graph 观测静默失效）。P4′/P7′ 必须先验证。
- **`messages` 翻倍是「静默错误」**：断言「不丢失」会通过，只有断言 `size()` 相等才能抓到。§7-28 是唯一守卫，不得删减。
- **首次链路的 config 构造点只有一处（v3.6，R1）**：`configWithTenantSnapshot(...)` 是 private，`ChatController`/`RagAgentService` 都调不到，兜底责任落在 `executeStream`（§5.4.3.2）。若实施时改成「首次链路也由外部传 config」，普通对话会直接没有 `RunnableConfig`、无 checkpoint、挂起后无法 resume，且编译期不报错。P14 是唯一守卫。
- **state 构造点也必须唯一（v3.6，R3；v3.9 修 Y1）**：`saver.get(rc)`、`ResumeInputs.rebuild(...)`、`graph.streamFromInitialNode(...)` 只在 `graphStream` 内各出现一次。若 `AgentApprovalResumeService` 图省事自己调 graph，会绕过 SSE 事件流、idle/overall 超时与 `DONE` **事件产出**（落库随之丢失——落库挂在 `ChatController.resume()` 的 DONE 回调上，不在 `runStream` 内，见 §9 web 行），表现为「续跑能跑完但前端收不到任何事件、答案不落库」。P15 是唯一守卫。
- **`TenantContextSnapshot` 需补 3 个 getter（v3.6，R2）**：它是 `public final class` 而非 record，当前只有 `getTenantId()`/`getSchema()`。`forResume` 依赖 `getUserId()`/`getTenantCode()`/`getSessionId()`，不补则编译失败。**只加 getter，不改字段与构造器**，避免影响 `captureNow()`/`of()`/`fromMap()` 的既有语义。
- **resume 落库的 `query` 只能来自 DB（v3.7 修 R1；v3.8 修 N1 定死传递通道）**：`AgentApprovalResumeService` 查 `tool_approval_request.query_text` 后填进返回的 `ResumeStream.queryText`，再由 `ChatController.resume()` 的 `DONE` 回调传给 `persistAndEvaluateStreamResult(...)`。**不能放在 `ResumeInputs` 里**——`ResumeInputs` 只被 `graphStream` 消费（state 重建），而落库发生在 web 模块，agent 模块拿不到 `ChatController`，字段会再次变成死字段（v3.7 的错法）。若实施时图省事「从请求体取」或「干脆传 null」，续跑答案会以空 query 落库，前端历史里出现一条无提问的回答，且**编译期与运行期都不报错**。P16（传递侧）+ §7-27（落库侧）是唯一守卫。
- **`saver` 只能从 `graph.compileConfig.checkpointSaver()` 取（v3.7，R2）**：`StreamingAgentExecutor` 现有 4 个 final 字段里没有 `saver`，文档里的 `saver.get(rc)` 若无来源则**编译不过**；而编译失败在实施时极易被误判为「签名改造没做完」而反复返工。禁止改成构造器注入（会破坏 `ReactAgent.builder().saver(...)`（`AgentFactory.create()` 内调用） 的单一路径，并让 executor 从无状态变有状态）。P17 是唯一守卫。
- **跨挂起点 token/latency 统计本次不做**：`ToolCallRecorder` 是 ThreadLocal，无跨请求载体，落库仍传 `null`（与现状一致）。
- **hook 执行顺序未实证**：由 `getOrder()` 决定而非 List 下标，P2b 探针须打印实际顺序。
- **`threadId` 与 `sessionId` 解耦的代价**：排查时无法从 `threadId` 看出属于哪个会话，须查库 `WHERE thread_id=?`。换来的是 `threadId` 长度恒定约 45 字符、与 `sessionId` 任意字符彻底无关，避免 v3.2 的 `VARCHAR(255)` 溢出。

## 11. 验收口径

1. §8 **十二项实施前探针**（含 P1/P2a/P2c/P4′/P5′/P7′/P14/P15/P16/P17 十个 P0）全部通过（**前置门槛**，运行时 classpath）；P2d/P6′ 为实施后回归。
2. 受影响模块 `mvn -o test-compile` 通过（签名扩参会让既有 matcher 编译失败，`compile` 不足以暴露，见 §5.4.3.2）。
3. scoped 单测：`ToolApprovalServiceTest`、`NodeOutputMapperTest`（新增 `InterruptionMetadata` 用例 + 脱敏断言）、`ToolApprovalStatus` 状态机、新增 resume 相关单测（含 §7 第 33 项的**五项断言**：**建流前失败按两条出口分别断言**（校验失败 HTTP 403/500、降级 HTTP 200 + body `code`，v3.10 修 B1）、断连不落库、异常不穿透、`finally` 清上下文、**⑤ 熔断建流即归还许可**（`resume(...)` 返回后立即用 `CircuitBreaker.Metrics` 断言 `onSuccess` 已同步记账、不等 DONE；建流异常走 `onError` 使 `getNumberOfFailedCalls()` 递增，v3.11 修 D1））、`ToolApprovalDdlConsistencyTest`、改造后的 `StreamingAgentExecutorStreamTest`、`RagAgentServiceStreamTest` 与 `ChatControllerStreamTest` 全绿。

   > **v3.16 修 I3（执行口径，非设计变更）**：上述五项断言中，「异常不穿透」与「`finally` 清上下文」两项当前**只有 Service 层等价断言**（`AgentApprovalResumeServiceTest.resume_appliesSnapshotForOwnQueriesAndClearsThreadContextOnExit`、`AgentApprovalResumeServiceTest.resume_clearsThreadContextEvenWhenAuthorizationFails`），**Controller 层（`ChatController.resume()` 的 `finally` 清理、SSE 流内异常不落到 `GlobalExceptionHandler`）尚无任何正向断言**。故本项应表述为「**实质满足、两项子断言待补 Controller 层载体**」，**不得**表述为「§7-33 五项断言全绿」。补齐前 G-4 保持打开（缺口清单见计划文档 §23 v25）。
   > **v3.17 撤销 I3 的下调口径（G-4 已关闭）**：`ChatControllerResumeHttpTest.resume_streamError_isSwallowedByOnErrorResume_andNeverReachesGlobalExceptionHandler`（Service 返回 `Flux.error` 时端点不产生 500、不落到 `GlobalExceptionHandler`）与 `resume_returns_clearsRequestThreadTenantContext_soNextReuseSeesEmptyContext`（端点返回后请求线程 `TenantContext` 已清理）已在 **Controller 层**落地，`ChatControllerResumeHttpTest` 实测 `Tests run: 11, Failures: 0, Errors: 0`。两条断言均做过红灯验证（临时移除 `ChatController` 的 `onErrorResume` 与 `finally TenantContext.clear()` 等价保护后双双转红）。因此本项可表述为「§7-33 五项断言均有 Controller 层载体」，I3 的「两项子断言待补 Controller 层载体」表述**自 v3.17 起失效**。
4. 集成测试 §7 **第 2~33 项**（共 32 项）通过。**第 1 项（§8 十二项实施前探针组）不在本项范围**：它是探针，已单列在验收第 1 项「十二项实施前探针」中，不重复计入（v3.8 修 Y5；v3.9 修 G1 更正括注——原写「P1 挂起帧可见性」实为 §8 第 1 项，§7 第 1 项是整组探针；v3.9 新增第 33 项后同步为 2~33）。

   > **v3.16 修 I4（门禁归属，非设计变更）**：本项 32 项中，**§7-2/5/6/8/28/29/30 共 7 项**的载体是 Testcontainers 集成 IT，需 `-Pintegration-test` 才执行，**日常 `scripts/verify.sh`（第 6 项门禁）不含集成 IT**。按 T9 决策，这 7 项归**灰度前门禁**（runbook `docs/deployment/agent-tool-approval-gray-release.md` 第 1.2 节白名单命令），不得表述为「每次推送前已验证」；其余 25 项由日常门禁覆盖。
   > **v3.17 附注（不改 32 项计数）**：随 G-2 / G-3 补齐，**§7-11、§7-21、§7-22 三项的补强证据**（`AgentApprovalResumeRealSaverIT`、`ToolApprovalConcurrencyIT`）同属 Testcontainers 集成 IT，也归**灰度前门禁**；上表「7 项 / 25 项」的划分针对各条目的**主载体**，保持不变。
5. 全链路走读：`APPROVAL_REQUIRED`（一条事件带整批 `requestIds`/`frames`）→ 前端 awaiting → 整批 decide → `decision` 轮询 `resumeReady` → 新 SSE resume → 答案落库闭环。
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

### v2 → v3（9 项阻断 + 8 项缺口 + 8 项事实偏差）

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
| G7 | P1 兜底方案「流终止后读 checkpoint」成本高 | §2.4/§5.1 优先用 `blockLast` 返回值判类型（**该兜底在 v3.3 被证实恒 false，已改为 `lastOutput`，见 X2**） |
| G8 | D4「保持连接」不可行（`idleTimeoutSeconds` 是相邻事件间隔超时） | §5.2/§5.4 立即 complete |
| F1 | `approvalOn` 位置写错（在 `HumanInTheLoopHook$Builder`） | §2.2 更正 |
| F2 | `index.html` 是 if/else 链，无 `switch`/`default` | §5.2 更正依据 |
| F3 | 方案 B 否决理由写「明文落库」（实际已脱敏，冲突是脱敏值无法重放） | §1 更正 |
| F4 | `await()` 阻塞线程描述不准（实际阻塞在 `boundedElastic-*`） | §1 更正 |
| F5 | 索引名未带 schema 前缀 | §6.2 更正 |
| F6 | 「项目铁律禁并行工具」在 iron-rules 中不存在（实为 `AgentFactory.java:125-128` 注释） | 引用来源改为 `AgentFactory.java:125-128`（v3 误写为「§2.3/§6.2」，v3.1 再更正） |
| F7 | VERIFY_BASE「当前 tip」表述不精确 | §11 更正 |
| F8 | `WorkflowDdl` 位置与「Flyway 已 exclude」过期注释 | §6.3 更正 |

### v3 → v3.1（7 项阻断 + 8 项缺口 + 3 项事实治理）

| 编号 | v3 问题 | v3.1 修订 |
|---|---|---|
| R1 | §5.4.4「空 inputs + `addStateUpdate` 是唯一可行路径」与 `WorkflowInstanceService.java:138-146` 注释直接冲突（`input()` 只合并 `keyStrategies`） | §2.3-7 新增约束；§5.4.4 改为手工合并 + 逐键 `ReplaceStrategy`，空 inputs 降为 P4′ 待验证（**该处置已被 v3.5 取代：改为 `streamFromInitialNode` + `messages` 强制 `ReplaceStrategy`，见 Z15/Z16**） |
| R2 | §5.4.3 写 `TenantContextSnapshot(...).apply()`，7 参构造器 `private`、非 record → 编译失败 | §5.4.3 改用 `fromMap(Map)`（公开工厂，已有生产先例 `TenantAwareNodeAction.java:59-66`） |
| R3 | D1(b) 端到端断点：前端不知「何时发起 resume」，无按 threadId 查决策的接口 | 新增 §5.5 触发链 + `GET /api/tool-approval/decision` + 聊天页轮询切换与自动 resume |
| R4 | §5.4.4「`ToolCallRecorder` 跨挂起点保留累计值」不可能（ThreadLocal + finally 无条件 clear + 字段本身不存在） | §5.4.4 删除该项，明确本次不做跨挂起统计，落库仍传 `null` |
| R5 | `ADD COLUMN IF NOT EXISTS` 会被 `isOwnerPrivilegeError` 静默吞，且单 try 包整个 for 循环会中断后续所有租户 | §6.3 增加执行路径改造：per-schema try/catch + 逐条执行 + 列存在性 fail-fast + 本 runner 不降 warn |
| R6 | 「不调 `resume()` 也能恢复」未验证，P3 移出探针过早；且 `.resume()` 禁令范围过宽 | §2.4 恢复为 P3′ 并升 P0；§2.3-6 禁令限定 HITL 场景；§7-10 增加「workflow 普通门节点不抛」断言 |
| R7 | `APPROVAL_REQUIRED` 存在明文参数泄漏路径（`ToolFeedback.arguments` 是 LLM 原始明文） | §2.2 补字节码证据；§5.1 写死 `extractApproval` 唯一出口且脱敏在内；`ApprovalFrame` 字段名带 `redacted` 前缀 |
| Y1 | `map()` 与 executor 双路径发 `APPROVAL_REQUIRED`，同一帧产生两个事件 | §5.1 `map()` 对挂起帧返回 `List.of()`，事件统一由 executor 发（含分工表） |
| Y2 | §6.4「`TenantContext` 由 `TenantInterceptor` 写入、不会为 null」不实；saver 侧 apply 落点不可行 | §6.4 更正为 `JwtAuthenticationFilter.java:88-93` 写入 + fail-closed 为 null；§6.1 落点改为 `protected` 四钩子 + ThreadLocal 桥接（**并说明 `put/get/list/release` 是 `final` 不可覆写**） |
| Y3 | 四态状态机同步面比 v3 列的更广；`approval-center.html` 的 `APPROVED` 与 agent 侧同名不同义 | §5.4.1 新增「状态机同步面清单」6 行 |
| Y4 | `resume_state` 按单抢占会产生半续跑 | §6.5 改为按 `threadId` 整体抢占（一条 SQL 覆盖整批） |
| Y5 | Converger 超时触发 resume 会在 30s 单线程调度器内同步跑 `graph.stream` | §6.6-1 改为「置 DENIED + `resume_state='NONE'`，不跑续跑流」，由前端轮询触发 |
| Y6 | `threadId` 作 `@PathVariable`，`sessionId` 前端可控含 `/`、`.` 会截断 | §5.4.2 全部改 body/query + 白名单校验；§6.2 同步说明 |
| Y7 | `.hooks(List.of(skillsHook, hitlHook))` 的顺序依据不成立 | §2.2 补「顺序由 `getOrder()` 决定」；§4.2 降为待探针，删除结论式表述 |
| Y8 | Redisson 锁与 checkpoint 孤儿判定被低估 | §6.6-2 写死锁键/`tryLock(0,30s)`/不启看门狗/释放策略；§6.6-3 写死孤儿判定 SQL，并说明表无 `tenant_id`、`is_released` 仅在 `GraphThread`、`release()` 语义未实证 |
| G1 | §2.2 的 12 条反编译结论在仓库内无可复现载体（`GraphCoreApiProbeTest` 的 Q5 断言是 `|| true` 恒真式且方向写反） | §7 新增第 16~18 类；§8 探针即载体；§11 验收含探针全绿 |
| G2 | §12 F6 写「§2.3/§6.2 更正引用来源」，但正文无此内容 | §12 F6 行更正为「引用来源改为 `AgentFactory.java:125-128`」 |
| G3 | 头部引用外部评审文件已不在 specs 目录（断链） | 头部改为声明「修订依据全部内联在 §12，不依赖外部评审文件」（v3.7 起全文不再出现评审文件名） |

### v3 待决项收敛结果

| 编号 | 原待决 | 裁定 |
|---|---|---|
| D1 | 续跑答案如何呈现 | **(b)** 前端 approve 后重发带 `resumeThreadId` 的 SSE，复用现有链路，真正消除线程阻塞 |
| D2 | 孤儿 checkpoint 回收 | **(b)** 本次实现按 `saved_at` 清理任务 + Redisson 多实例互斥 |
| D3 | 多工具批量审批 | **删除待决项**，改为「整批决策」硬约束（`validateFeedback` 已裁定） |
| D4 | `SUSPENDED` 后 SSE 连接 | **立即 complete**（保持连接必被 `idleTimeoutSeconds` 击穿） |

v3.1 不保留待决项，仅剩 §2.4 的 6 项探针（P1/P2/P3′/P4′/P5′/P6′，其中 P1/P2/P3′/P4′/P5′ 为 P0 门槛）。（**该口径已被 v3.3 取代；再被 v3.5/v3.6 取代；现为 v3.7 的 13 项探针表 = 12 项实施前 + P2d 回归，见 v3.6→v3.7 表「探针表调整」**）

### v3.1 → v3.2（4 项阻断 + 8 项缺口 + 3 项论证瑕疵）

| 编号 | v3.1 问题 | v3.2 修订 |
|---|---|---|
| R1′ | §5.1 让 `map()` 对挂起帧返回 `List.of()`，但真实管道是 `flatMapIterable(map) → doOnNext(发事件)`，空列表产生 0 个 `onNext`，挂起帧对下游**完全不可见**；而 `:209` 无条件发 `DONE` → 变成「静默发 DONE + 半截答案落库」，与 §5.2 正好相反 | §5.1.1 补真实管道 mermaid 与硬事实；§5.1.2 改为 `map()` 照常产出一条 `APPROVAL_REQUIRED`（`requestId=null`），在既有 `:184-199` `doOnNext` 内落单补全后走 `:194` 唯一发射点，**不新增发射路径**；`:209` 改 `suspended ? SUSPENDED : DONE` |
| R2′ | §5.1 `extractApproval` 示例返回 `Optional<ApprovalFrame>` 却 `return Optional.of(new ApprovalFrame.Batch(frames))`，而 `ApprovalFrame` 是 3 字段 `final` record → **示例不可编译** | §5.1 统一为 `List<ApprovalFrame>`（空列表即非挂起帧），删除 `Batch` 类型；§9 改动清单同步 |
| R3′ | §6.6 的 Redisson 锁与 §6.6-3 清理任务在 `company-rag-agent` 模块**无法编译**：该模块 pom 无 redisson 依赖，`RedissonClient` 仅存在于 `company-rag-rag` | §6.6-2 补「前置条件：`company-rag-agent/pom.xml` 必须先加 redisson 依赖」；§9 新增该行 |
| R4′ | §5.4.2 的 `threadId` 字符白名单 `^[A-Za-z0-9_:.-]{1,200}$` 与 §7-18「`sessionId` 含 `/`、`.`、`%`、中文仍正常工作」**不可能同时满足** | §5.4.2 改为「`sessionId` 先做 URL-safe Base64 编码，白名单只校验 `threadId` 结构 + 可反解」；`sessionId` 原始值单独落列，不从 `threadId` 反解（**该方案在 v3.3 因 `VARCHAR(255)` 溢出而废弃，改为 `sessionId` 不内嵌，见 X3**） |
| Y1′ | §6.6-3 清理 SQL 的 `DELETE`/`UPDATE` 未带 `{schema}.` 前缀，会打到 `search_path` 首位 schema，跨租户误删 | §6.6-3 补 schema 限定，并说明 `WHERE is_released = FALSE` 只是优化、表名限定才是正确性要求 |
| Y2′ | §7-1 与 §8 探针载体 `GraphCoreApiProbeTest.java:125-131` 断言为 `isAssignableFrom(...) \|\| true`（恒真）且方向写反，§2.2 的 12 条结论在仓库内无可复现载体 | §8 末尾新增「探针载体必须先修」；§9 新增该测试的改动行 |
| Y3′ | §5.1.4 声称「唯一框架类型出口铁律不破」，但 `StreamingAgentExecutor.java:12-17` 已 import 6 个 graph 类型 | §5.1.4 改为「铁律现状已被打破，本次不扩大扩散面」，并给出可执行的约束口径 |
| Y4′ | `resumeReady` 命名混用（既表示「可续跑」又暗示「续跑完成」）；`DENIED → FeedbackResult.REJECTED` 映射未写 | §5.4.1 同步面清单新增映射行；§5.5 写死 `resumeReady` 判定式与 `resumeState` 四态消费 |
| Y5′ | `resume_state='RUNNING'` 若进程崩溃会永久卡死，`resumeReady` 恒 false | §6.6-4 新增僵尸 `RUNNING` 回收（`decided_at` 超 5 分钟置 `FAILED`，**该基准已被 X4 改为 `resume_started_at`**），复用 `rag:lock:checkpoint:reclaim` 锁 |
| Y6′ | §5.4.1 把 `approval-center.html:119-121`/`:620` 列为状态机同步面，但那是 doc 发布审批历史 tab，与工具审批无关 | §5.4.1 两行改为「不改」，并指出工具表格 `:46-71` **根本没有 status 列**（v3.1 的实质错误） |
| Y7′ | §5.4.1 未指出 REJECTED 分支仍把原 `ToolCall` 加入执行列表（字节码 `281-290`），「工具未执行」的断言口径无依据 | §2.4 新增字节码证据段，把「REJECTED 是否真不执行」定为 P2 必测项，并给出两种断言口径的处置 |
| Y8′ | §4.3 未说明 `createGraphRequest` 与 `createRequest` 的 latch 差异对 `waiters` 的影响面 | §4.3 补「不注册 latch」的完整理由与泄漏路径（`ToolApprovalService.java:53-56/78/133`） |
| G1′ | §5.4.2 未评估给 `/pending` 加 `mode` 过滤会连锁影响聊天页 `index.html:923-936` 的 3s 轮询（首次挂起前窗口） | §5.4.2 新增连锁影响表：`mode` 为**可选**参数，不传=不过滤；`approval-center` 两 tab 显式传值 |
| G2′ | §5.4.2 未说明 `sessionId` 长度上限，Base64 膨胀后无界 | §5.4.2 新增 `sessionId ≤ 128` 入口校验 + `threadId ≤ 512`（**`threadId ≤ 512` 已被 X3 推翻：改 `≤64` 且不内嵌 `sessionId`；`sessionId ≤ 128` 保留**） |
| G3′ | §5.4.4 未说明「手工合并 state」时 `graph` 实例从哪取（`addKeyStrategy` 需在编译前调用） | §5.4.4 示例补 `StateGraph graph = ...` 与 `addKeyStrategy` 时序说明（**该处置已被 v3.5 取代：`StateGraph` 根本没有 `addKeyStrategy`，改为 `CompiledGraph.streamFromInitialNode` + `OverAllState.registerKeyAndStrategy`，见 Z15**） |
| G4′ | §6.1 未说明四个 `protected` 钩子漏包一个的后果 | §6.1 补「漏一个即在对应路径 fail-fast」，P5′ 要求**逐钩子**验证 |
| G5′ | §6.3 未说明 `TenantServiceImpl` 23 个 `%s` 实参的维护风险 | §6.3 补实参计数硬约束与 `TenantServiceImplSchemaTest.java:94-102` 的断言盲区 |
| W1′ | §12 F6 行自称「v3.1 再更正」，但 v3.1 正文无对应修改 | 本表 Y6′/G1′ 已覆盖实质内容；F6 行保留历史记录，不再声称正文有改动 |
| W2′ | 头部「7 项待探针」与 §2.4 表格 6 行不一致（把 1 项附带测量算进探针） | 头部、§2.4、§7-1、§8 标题、§9、§11 统一为「6 项探针 + 1 项附带测量」（**该口径已被 v3.3 取代：现为 8 项探针 P1/P2a~P2d/P3′/P4′/P5′ + 1 项附带测量 + P6′ 回归，见 X12/X13；v3.4 起 P2d 降级，实际实施前为 7 项，见 Z5/Z12**） |
| W3′ | §2.4 P6′ 混合了三件互不相关的事（DDL 权限、脱敏闭环、重复帧），无法判定单项通过/失败 | 保留合并（三者同属「实施后回归」性质），但在 §7-15/§7-17/§7-19 拆成三条独立集成测试，探针只做初筛 |

### v3.2 → v3.3（6 项阻断 + 5 项缺口 + 2 项探针表调整）

**6 项阻断（🔴）**

| 编号 | v3.2 问题 | v3.3 修订 |
|---|---|---|
| X1 | **唯一出口数据断链**：§5.1.2 把「调 `extractApproval` 拿 `ApprovalFrame`」放在 `:184-199` 的 `doOnNext` 内，但该处参数是 `AgentStreamEvent`——`:183` 的 `flatMapIterable(map)` 已完成类型转换，`NodeOutput` 不可见；`persistApprovalAndRebuild(event, threadId)` 又无 `frames` 入参，全文无 side-channel → 落单所需字段无来源，必然编译不过或退化成猜字段 | §5.1.2 把 `extractApproval` 移入 `NodeOutputMapper.map()`（其入参就是 `NodeOutput`），frames 随事件带出；`:184` 只读 `event.frames()`；§4.3 管道图同步；§9 改动清单按新落点重写 |
| X2 | **`blockLast` 兜底恒不成立**：`:205` 的 `blockLast` 作用在 `Flux<AgentStreamEvent>` 上，返回 `AgentStreamEvent`，`instanceof InterruptionMetadata` 恒 false → 四处兜底（§2.4/§5.1.4/§8/§12 G7）均为死代码 | §2.4 P1、§5.1.4、§8 全部改为「`:177` 存 `AtomicReference<NodeOutput> lastOutput`，流终止后判类型」；`blockLast` 兜底整条删除 |
| X3 | **threadId 长度溢出且文档自相矛盾**：§5.4.2 写 `≤ 512`，但 `GraphThread.thread_name` 是 `VARCHAR(255)`（`WorkflowDdl.java:110`）、新增列也写 `VARCHAR(255)`；128 个中文 Base64 后 512 字符，§7-18 中文验收必炸 | §5.4.2 **`sessionId` 完全不内嵌**，`threadId = ag:{tenantId}:{UUID}`（约 45 字符，恒定）；白名单 `^ag:\d{1,19}:{UUID}$`、长度 `≤64`；`thread_id` 列改 `VARCHAR(64)`；§7-18 验收口径重写 |
| X4 | **高危工具重复执行**：§6.5 抢占只写 `resume_state`/`resume_attempts` 不刷 `decided_at`，而僵尸回收（§6.6-4）用 `decided_at < now()-5min` 判定 → 决策后延迟续跑会被立刻打回 `FAILED`，`resumeReady` 恢复 → 第二条续跑放行，高危工具执行两次 | 新增 `resume_started_at` 列，抢占时写 `now()`；僵尸回收改按 `resume_started_at` 判定（§6.5/§6.6-4）；§6.3 列数 6→7（7 条 ALTER）；§7 新增第 22 项「决策延迟不误杀」 |
| X5 | **`DENIED`/`rejected` 计数口径未定义**：§5.5 `resumeReady` 用 `approved + rejected == total`，但 DB 四态是 `DENIED` 无 `REJECTED`，`ThreadDecision` 只有 `rejected`；按字面实现 `rejected` 恒 0 → 判定恒 false | §5.4.2 新增「计数口径必须写死」表格（`DENIED`↔`rejected` 一一对应）+ 显式要求 `REJECTED→DENIED` 落库映射；`ThreadDecision` 补 `executed`/`resumeAttempts`；§7 新增第 24 项映射断言 |
| X6 | **一条事件承载不了 N 个审批单**：§4.3「逐条 `createGraphRequest`」却只发一条事件，`map()` 写死 `approvalRequired(null,null,null,null)`，N 个 requestId 只有 1 个能进事件；§7-19 又断言「恰好一条」 | §5.3 `requestId`/`toolCallId`/`argsPreview` 三个字段合并为 `requestIds: List<String>` + `frames: List<ApprovalFrame>`（同序等长）；§4.3 改**整批事务落单 + 单条事件**；§7-19 断言改为「长度等于本轮待审批工具数」 |

**5 项缺口（🟡）**

| 编号 | v3.2 问题 | v3.3 修订 |
|---|---|---|
| X7 | §5.4.1 同步面清单漏 `ToolApprovalStatus.java:13-19`（需新增 `APPROVED` 常量）与 `ToolApprovalController.pending():46-52`（无 `approval_mode` 条件） | §5.4.1 表格补两行 |
| X8 | `resume_state` 的 `PENDING` 是**死枚举**（全文无任何写入点）；`resume_attempts` 上限只写「由 §6.5 把关」而 §6.5 无任何上限判断 | §5.4.1 删 `PENDING` 改四态 + 显式定义 `MAX_RESUME_ATTEMPTS=3`；§6.5 抢占 SQL 加 `AND resume_attempts < 3`；§5.5 `resumeReady` 加该条件 + 前端第 5 步「达上限立即提示」 |
| X9 | §6.6-3 孤儿清理 SQL 类型与语义双错：`SELECT t.thread_name` 后 `DELETE ... WHERE thread_id IN (...)`（`thread_name` 是 VARCHAR、`thread_id` 是 UUID） | 改为 `SELECT t.thread_id, t.thread_name`、`GROUP BY` 两者、`WHERE thread_id = ANY(?::uuid[])` |
| X10 | §5.4.2 只写「`ChatController` 入口新增校验」，但 `ChatController` 有 `chat()`（`:107`）与 `chatStream()`（`:268`）**两个**入口 | 改为在 `ChatRequest` 上加 `@NotBlank`+`@Size(max=128)`，两个入口共用 DTO 自动覆盖 |
| X11 | §4.3 落单失败机理写错：称「会与 `:209` 的 DONE 混发」，实际 `doOnNext` 抛异常 → `onErrorResume` → `blockLast` 抛出 → `:216` catch 发 ERROR，`:209` 执行不到；真实风险是逐条落单的「前 k-1 条已落库并已发」半批渲染 | §4.3 重写该段：整批事务消除半批渲染，并保留对 v3.2 错误机理的更正说明 |

**探针表结构调整**

| 编号 | v3.2 问题 | v3.3 修订 |
|---|---|---|
| X12 | P2 混合 4 件互不相关的事（时序 / hook 顺序 / REJECTED 是否执行 / 参数回填），任一项失败无法定位 | 拆为 P2a（时序，P0）/ P2b（hook 顺序，高）/ P2c（REJECTED 是否真执行，P0）/ P2d（参数回填，高），§2.4 与 §8 同步 |
| X13 | P6′ 三项（DDL 权限 / 脱敏闭环 / 重复帧）均属「实施后回归」，不是「实施前未知」，占着探针位却无法在实施前跑 | 从 §2.4 探针表移出，改为 §7-15/§7-17/§7-19 三条集成测试 + §8 末尾「P6′ 实施后回归」说明；探针总数 6→8（P1/P2a/P2b/P2c/P2d/P3′/P4′/P5′），头部、§2.4、§7-1、§8、§9、§11 六处统一 |

### v3.3 → v3.4（3 项阻断 + 8 项缺口 + 1 项减负）

**3 项阻断（🔴）**——v3.3 的架构方向不变，全部是「配置与数据传递链」的断点，实施前必须补齐。

| 编号 | v3.3 问题 | v3.4 修订 |
|---|---|---|
| Z1 | **续跑 `RunnableConfig` 无注入入口 + `threadId` 在 `runStream` 内不存在**（复核 N1/N2 合并）：§5.4.3 要求 resume 构造 `RunnableConfig.builder().threadId(T).addHumanFeedback(im).addMetadata(snapshot)`，但 `StreamingAgentExecutor.runStream(...)`（`:156-163`，7 参）**不接收 `RunnableConfig`、也不接收 `threadId`**；`graphStream(messages, sessionId)`（`:269`）内部自建 config（`:294-298` 写死 `.threadId(sessionId)` + `captureNow()`）。两条路径互斥：复用 `runStream` → `rc` 被丢弃（无 `addHumanFeedback` → HITL 无法恢复、threadId 指向错误 checkpoint）；直接 `graph.stream(merged, rc)` → 丢失 SSE 事件流 / `DONE` 落库 / idle 与 overall 超时 / 背压。且 §9 未登记这三处签名改造 → 实施必漏。**连带**：v3.3 示例中 `persistApprovalAndRebuild(event, frames, threadId)` 与 `AgentStreamEvent.suspended(threadId)` 按字面编译不过，因为 `runStream` 作用域内根本没有 `threadId` 变量 | 新增 **§5.4.3.1 配置注入链**：`runStream` 增加 `String threadId` 与 `RunnableConfig baseConfig` 入参；`graphStream(messages, config)` 不再自建；`configWithTenantSnapshot(threadId)` 参数由 `sessionId` 改为 `threadId`；两条链路各自传什么的对照表；明确 `runStream` 内部**不得**再调 `configWithTenantSnapshot(sessionId)`，`sessionId` 降级为纯业务字段。§9 同步登记三处签名改造。§7 新增第 25 项（配置注入链可达）、第 26 项（threadId 五处一致）（**该口径已被 v3.5 取代：签名改造扩为六处、并补 `inputs` 分叉与 `threadId` 四层透传，见 Z13/Z14**） |
| Z2 | **`query_text` 有读无写**（复核 N3）：§5.4.4 要求续跑时从 `tool_approval_request.query_text` 重建原 query，§6.3 也新增了该列，但**全链路无任何写入点**——`ToolApprovalService.createRequest(String, Map)`（`:66`）无 query 参数，v3.3 新增的 `createGraphRequest(name, params, sessionId, toolCallId, threadId)`（5 参）同样无 query，`NodeOutputMapper.extractApproval` 与 `persistApprovalAndRebuild(event, frames, threadId)` 也都没有 query 来源 → 续跑落库时 query 恒空，违反 §5.4.4 | §4.3 定义 query 来源：复用 `runStream` 已有的 `messages`，用与 `graphStream:271` 同源的 `lastUserText(messages)` 取值，作为局部变量传入 `:184` 闭包；`createGraphRequest` 改 **6 参**（含 query）；§5.1.2 示例改为 `persistApprovalAndRebuild(event, frames, threadId, query)`；§9 的 `ToolApprovalService` 行写明 6 参签名。§7 新增第 27 项（query 闭环断言） |
| Z3 | **§6.6 编号缺 5**（复核 Y5）：正文实际为 1/2/3/4/**6**，而「编号说明」声称「为 1/2/3/4/5/6」。这是 v3.3 把原「5.」改成「4.」时留下的缺口，缺口从中间移到了末尾，说明文字却未同步 | 「超时耦合」改为 **5.**，编号说明改为「本节编号为 **1/2/3/4/5**」并注明该错误由 v3.4 修正 |

**8 项缺口（🟡）**

| 编号 | v3.3 问题 | v3.4 修订 |
|---|---|---|
| Z4 | **P1 失败兜底仍不成立**（复核 N4）：v3.3 写「若 `stream()` 不产出 `InterruptionMetadata`，用 `:177` 的 `lastOutput` 判类型兜底」。但 `lastOutput` 正是在 `:177` 的 `doOnNext` 内 set 的——P1 为否的含义恰是「该帧不作流元素」，此时 `onNext` 收不到它，`lastOutput` 只会是最后一个 `StreamingOutput`，**兜底恒 false**。若把判定写在 executor 又要 import `InterruptionMetadata`，与「不新增框架类型 import」冲突；写在 `NodeOutputMapper` 则 executor 无法据此置 `suspended` | P1 不成立 → **直接回退方案 A，不设代码兜底**。`lastOutput` 降为**纯诊断测量**（打印末帧类型），§2.4 P1 行、§5.1.4 说明、§5.1.3 职责表、§9 改动清单四处同步改写 |
| Z5 | **P2d 过度保守**（复核 Y4）：v3.3 把「参数回填」列为探针，并保留「`args_redacted`/`args_raw` 双列重设计」预案，称其为「唯一可能推翻 §5.1 的风险点」 | 字节码复核：`HumanInTheLoopHook.afterModel` 中 `ToolFeedback.getArguments()` **全方法仅 1 处调用**（偏移 `:252`），位于 `:225` 的 `EDITED` 分支内；APPROVED（`:204`）/REJECTED（`:275`）分支直接复用原 `ToolCall`，`validateFeedback` 只按 name+id 匹配、不读 arguments。本方案只产出 APPROVED/REJECTED，**永不进入 EDITED 分支** → 风险在架构上不存在。P2d 降级为实施后回归断言，双列预案**整段删除**（§2.4、§5.4.3、§8、§10 四处） |
| Z6 | **`@Valid` 不生效 + 模块归属错**（复核 Y1）：§9 把 `ChatRequest` 归到 web 模块并要求加校验注解，但该类实际在 `company-rag-rag`；且 `ChatController` 类上**无 `@Validated`**、`chat()`（`:109`）与 `chatStream()`（`:270`）的 `@RequestBody` 前**无 `@Valid`** → 即使加了约束注解也不会触发校验 | §9 拆成两行：`ChatController` 行补「类加 `@Validated`、两个入口的 `@RequestBody` 前加 `@Valid`」，并给出先例 `TenantController:31`；新增 `rag` 模块行指向 `company-rag-rag/.../rag/response/ChatRequest.java`，注明 `spring-boot-starter-validation` 已由 `company-rag-common` 传递引入（**该注解口径已被 v3.6 取代：改为两个入口 `@RequestBody` 前加参数级 `@Validated`、类上不加，见 v3.5→v3.6 表 Y4**） |
| Z7 | **快照缺 `traceId`/`spanId`**（复核 Y2）：`TenantContextSnapshot.fromMap` 实际读 **7 个 key**，§5.4.3 只 put 5 个。`apply()` 对 null 跳过不报错，但续跑链路日志 MDC 全空、无法与首次请求串联排查 | §5.4.3 补 `snapshotMap.put("traceId", MDC.get("traceId"))` 与 `spanId`；§6.4 把「完整」的准确口径改为「7 键，前 5 项决定鉴权与落库正确性、后 2 项决定日志可追溯性」 |
| Z8 | **事件工厂签名与表格不一致**（复核 Y3）：§5.3 表格称 `threadId` 用于 `APPROVAL_REQUIRED`/`SUSPENDED`，示例却是 `approvalRequired(List.of(), extractApproval(im))`（2 参，无 `threadId`）；且只写「新增 2 个工厂」未给签名，record 扩到 9 参后 5 处既有工厂的补 `null` 顺序也未写死 | §5.3 写死 9 参 record 完整构造顺序、5 处既有工厂的逐一改法（含行号与完整 `new` 表达式）、2 个新工厂的完整签名；明确「`map()` 内产出时 `threadId` 留空，由 `:184` 落单后重建补全；前端一律以 `SUSPENDED.threadId` 为准」 |
| Z9 | **`thread_id` 同名不同类型**（复核 Y7）：`GraphThread.thread_id` / `GraphCheckpoint.thread_id` 是 `UUID`（主键/外键），审批单 `tool_approval_request.thread_id` 是 `VARCHAR(64)` 存业务键 `ag:{tenantId}:{UUID}`，实际对应 `GraphThread.thread_name`。全文未加限定词，实施时存在把业务键灌入 `uuid[]` 的风险 | §6.3 的 `thread_id` 列说明加 ⚠ 限定段落（谁对应谁、严禁灌入 `uuid[]`）；§6.2 末尾注释补对应关系；§6.3 索引行与 §6.2 表述统一为 `tool_approval_request.thread_id` |
| Z10 | **DDL 跨文件一致性测试未单列**（复核 Y8）：§6.3 要求两份 DDL 的一致性断言，但 §9 测试项只写「§7 二十四类 + §8 探针」，未落改动清单；现有 `TenantServiceImplSchemaTest:94-102` 只断言表名/策略名/无残留 `%s`，**不能防列名漂移** | §9 新增独立行：新增 `ToolApprovalDdlConsistencyTest`，断言两份 DDL 的 `tool_approval_request` **列名集合（含 7 新列）与索引名集合逐项相同**；§11 验收补该类 |
| Z11 | **探针载体仍有恒真断言**（复核 Y6）：`GraphCoreApiProbeTest.java:130` 的 `\|\| true` 仍在，全文件仅 1 个 `@Test`。§9 已登记需修，但未强调「实施前必须先修」 | §8 末尾说明与 §9 测试行均补「**实施前必须先修，否则 P1 探针结论不可信**」，并写全实际路径 `company-rag-workflow/src/test/java/com/company/rag/workflow/engine/GraphCoreApiProbeTest.java`（v3.3 索引省略了 `engine/`） |

**1 项减负**

| 编号 | 项 | v3.4 处理 |
|---|---|---|
| Z12 | P2d 降级带来的连带调整 | 探针总数口径统一为「**8 项探针 = 7 项实施前必跑 + P2d 实施后回归**」，另有 P6′ 实施后回归。头部、§2.4 引言、§2.4 P2d 行、§8 第 2 项、§9 测试行、§11 第 1 项六处同步。§7 由二十四类扩为 **二十七类**（新增 25 配置注入链可达 / 26 threadId 五处一致 / 27 query 闭环）。（**该口径已被 v3.5/v3.6/v3.7 连续取代：现为 13 项探针表 = 12 项实施前 + P2d 回归，§7 三十二类，见 v3.6→v3.7 表「探针表调整」**） |

**复核中被否决的建议（不采纳，记录理由）**

| 建议 | 不采纳理由 |
|---|---|
| 把 `WorkflowApprovalTask` 的 `PENDING/APPROVED/REJECTED/EXPIRED` 状态机列为待同步 | 与 `ToolApprovalStatus` 是**两个独立业务域**，无共享代码、无共享表，v3.1 已论证不需同步，v3.3 维持 |
| 把 `approval-center.html:119-121` 的 `historyStatus` 下拉列为待同步 | 该下拉服务的是 **doc 发布审批历史** tab（`/api/approvals/history`），与工具审批无关。§5.4.1 同步面清单已注明「不改」 |
| 把 P11/P12/P13 计入 §8 探针总数（8 → 11） | 这三项（配置注入可达性、threadId 五处一致、query 闭环）**只有实施后才可测**，属集成测试而非实施前探针。归入 §7 第 25~27 项，探针总数仍为 8（7 必跑 + P2d 回归） |
| 把 N1/N2 计为两项 🔴 | N1 与 N2 是**同一断点的两面**（`runStream` 既不收 `RunnableConfig` 也不收 `threadId`），修法必然是同一个，合并为 Z1 |

### v3.4 → v3.5（4 项阻断 + 7 项缺口，其中 2 项阻断与 1 项缺口为评审未发现的新硬错）

**评审建议的采纳情况**：R1/R2/R3 与 Y2′~Y6′ 全部成立并采纳；**R3 与 R1 合并**（同一「续跑输入如何进入 graph」问题的两面，单列会重复计数）；**Y1′ 结论正确但证据错误**，已改写。另新增两项评审与 v3.4 都未发现的硬错（Z15/Z16），定级高于 R1。

**阻断项**

| 编号 | 问题 | v3.5 修订 |
|---|---|---|
| Z13（原 R1） | **只注入 `config`，未注入 `inputs`/state**。v3.4 把 `graphStream(messages, sessionId)` 改为 `graphStream(messages, config)`，但 `runStream`/`graphStream` 仍只收 `List<Message>`，无 state/inputs 入口；`graphStream` 内 `inputs.put("messages", ...)` 无条件执行，resume 复用会清空历史 | §5.4.3.1 重写：`runStream`/`graphStream` 增 `ResumeInputs` 入参；`inputs` **显式分叉**（首次注入 `messages`+`DEFAULT_INPUT_KEY`，resume 不注入 messages 且改走 `streamFromInitialNode`）；新增 `ResumeInputs` 类（§9） |
| Z14（原 R2） | **`threadId` 透传链漏两层**。真实链路是 `ChatController.chatStream` → `RagAgentService.processWithHistoryStream` → `executeStream` → `runStream`，v3.4 只登记了三处 private 签名；且类注释仍写「`sessionId` 作为 graph `threadId`」 | 新增 §5.4.3.2：写死 threadId **生成点**为 `ChatController.chatStream()`，逐层透传职责表；登记 `executeStream`/`processWithHistoryStream` 两处签名改造；列出单测影响面（`StreamingAgentExecutorStreamTest` 5 处、`RagAgentServiceStreamTest` 7 处，合计 12 处）；要求同步更正类注释（**该计数已被 v3.6 取代：实测 32 处 = 5 + 7 + 9 + 11，见 v3.5→v3.6 表 R4**） |
| Z15（**评审未发现**） | **§5.4.4 示例代码在框架 API 上不存在**。`StateGraph` **没有** `addKeyStrategy` 方法、**也没有** `stream(...)` 方法；`CompiledGraph` **没有** `stream(OverAllState, rc)`。v3.4 的 `graph.addKeyStrategy(...)` + `graph.stream(merged, rc)` **两行都编译不过** | §5.4.4 重写为 `streamFromInitialNode(new OverAllState(data).registerKeyAndStrategy(strategies), rc)`，并列出 javap 实测的 6 条 API 事实表 |
| Z16（**评审未发现**） | **按 v3.4 配方实现会让 `messages` 翻倍**。`ReactAgent.buildMessagesKeyStrategyFactory` 把 `messages` 登记为 **`AppendStrategy`**（字节码 `:55-69`）；`initializeFromResume` 对 checkpoint state 调 `input()` 会按策略**再 append 一次**。且「messages 不丢失」断言**仍会通过**（消息在，只是多一份），P4′ 原设计抓不到 | §5.4.4 写死：策略表 = 图策略在前、**`messages` 最后强制覆盖为 `ReplaceStrategy`**；说明「剔除 messages」会导致静默丢键，「ReplaceStrategy」是唯一同时满足不丢不重的写法；P4′ 改为必须断言 `messages.size()` 相等；§7 新增第 28 项；§10 标注为「静默错误」 |

**缺口项**

| 编号 | 问题 | v3.5 修订 |
|---|---|---|
| Z17（原 Y2′） | §6.3 正文声称新增 `(tenant_id, thread_id)` 索引，**DDL 里没有**；且 `CREATE INDEX ... (表名.列名)` 在 PG 语法非法 | §6.3 索引行改为 `(tenant_id, thread_id)` 并注明列名不得带表限定；DDL 补 `CREATE INDEX IF NOT EXISTS idx_%1$s_tool_approval_thread` |
| Z18（原 Y3′） | `= ANY(?)` 直接传 `UUID[]` 无载体（全仓 `createArrayOf` 0 命中），PG 驱动会类型不匹配 | §6.6-3 改为「SQL 写 `ANY(?)` + Java 侧 `conn.createArrayOf("uuid", ...)` 绑定」，二者成对，不再混用 `::uuid[]` 转型；给出「逐条 DELETE」退化方案；明确**禁止** `IN (?,?,...)` 动态拼参 |
| Z19（原 Y4′） | resume 时 `TenantStreamContext.captureNow()` 会覆盖 DB 重建的租户快照，`userId` 变成审批人而非原发起人 | 新增 §6.1.1：resume 的 `TenantStreamContext` **不得**用 `captureNow()`，须走新增的 `forResume(dbSnapshot)` 工厂——业务 5 字段取 DB、`ContextSnapshot` 取当前请求；给出优先级表与「顺序不能反」的告警；§7 新增第 31 项 |
| Z20（原 Y5′） | 无参 `configWithTenantSnapshot()` 未说明，实施时易被顺手改坏 | 新增 §6.1.2：明确无参版服务阻塞 `call()` 链路，**本次不改**；§9 只登记带参重载 |
| Z21（原 Y1′，**证据修正**） | 评审断言「生产代码无 MDC 写入点」**不成立**——`micrometer-tracing-bridge-otel` + `management.tracing.enabled=true` 会由框架自动写 MDC。真问题是 resume 属**另一条 trace** | §6.4 改写：resume **必然有** traceId，但属自己的 trace；`MDC.get(...)` 只保证续跑日志非空，**不承诺**跨请求 trace 串联；串联需落库首次 traceId，列为独立需求 |
| Z22（原 Y6′） | 探针计数口径混用：§2.4 同句并存「8 项」与「实际 7 项」；§8 只有 6 个编号步骤 | §2.4 引言重写并加「计数口径」说明块；§8 重排为 7 个编号步骤（1~6 为实施前 8 项的分组，第 2 步内含 P2a~P2d 四个子项且 P2d 不在实施前执行；第 7 步为附带测量、不计入 8 项）；头部、§9、§11 三处同步为「8 项实施前」 |
| Z23（**评审未发现**） | `streamFromInitialNode` **跳过 `stateCreate`**，不注入 `_graph_execution_id_`；该键缺失时 `GraphObservationLifecycleListener.startGraphObservation` **静默 return**，graph 观测与指标全部丢失且无任何报错 | 新增探针 **P7′（P0）**；§5.4.4 第 4 步要求显式补 `_graph_execution_id_` + 登记 `ReplaceStrategy`；§7 新增第 30 项；§9/§10/§11 同步 |

**新增测试与验收**

| 项 | 变更 |
|---|---|
| §7 | 二十七类 → **三十二类**（新增 28 messages 不翻倍 / 29 resume 不注入 messages / 30 `_graph_execution_id_` 存在 / 31 resume 归属原发起人 / 32 调用链透传）（**该口径在 v3.6 仍有效**，§7 共 32 项；**v3.9 起已被 33 项取代**，第 33 项「resume 端点 SSE 兜底与返回类型」见 §7） |
| §8 | 七项实施前 → **八项实施前**（新增 P7′）；P4′ 重写为三条注入路径对比并强制断言 `messages.size()`（**该口径已被 v3.6/v3.7 取代：现为十二项实施前，含 P14/P15/P16/P17，P3′ 降为回归，见 v3.6→v3.7 表「探针表调整」**） |
| §9 | 新增 `ResumeInputs`、`TenantStreamContext.forResume`、`RagAgentService.processWithHistoryStream` 三行；`StreamingAgentExecutor` 由「三处签名改造」扩为「六处」；`ChatController` 补 threadId 生成职责；新增两个测试类同步改的行（**该口径已被 v3.7 取代：现为七处签名（含 `ctx` 职责行），见 v3.6→v3.7 表 R4**） |
| §11 | 验收第 1 项改「八项实施前探针 / 七个 P0」；第 3 项补两个测试类；第 4 项改「第 2~32 项」（**该口径已被 v3.6/v3.7 取代：现为十二项实施前 / 十个 P0，见 v3.6→v3.7 表「探针表调整」**） |

**对第四轮评审的异议（记录理由）**

| 评审主张 | 不采纳/修正理由 |
|---|---|
| R1「§5.4.3.1 与 §5.4.4 互斥」 | 定性偏轻。真实情况是 §5.4.4 示例的三处 API **全部不存在**（Z15），且正确配方还会翻倍 messages（Z16）。仅「加 inputs 入参」修不好，必须同时改 KeyStrategy 口径与入口方法 |
| R3 单列为 🔴 | 与 R1 是同一问题的两面（state 怎么重建 / messages 从哪来），v3.4 已因 N1/N2 重复计数被批过一次，此处合并为 Z13，避免重犯 |
| Y1′「生产代码无 MDC 写入点」 | 证据错误（漏看 `micrometer-tracing-bridge-otel` 与 `management.tracing.enabled`）。结论（需落库才能串联）仍成立，已按正确证据改写为 Z21 |
| 「架构无需重开」 | 采纳。v3.5 未改动方案 C 架构，仅补齐续跑输入的注入链与 state 重建配方 |

### v3.5 → v3.6（4 项阻断 + 8 项缺口 + 5 项建议）

**总体判定**：v3.5 是六版中技术含量最高的一版——框架 API 黑盒已基本清空（`streamFromInitialNode` 契约、`AppendStrategy` 翻倍、`HUMAN_FEEDBACK` 恢复触发、`createArrayOf` 载体均已实证）。剩余问题**全部集中在工程落点**：谁构造 `config`、谁构造 `state`、改了哪些调用点、示例代码能否编译。**架构方向无需重开**，但必须先产出 v3.6 再开工。

**4 项阻断（🔴）**

| 编号 | v3.5 问题 | v3.6 修订 |
|---|---|---|
| R1 | **首次链路 `baseConfig` 无人构造**。§5.4.3.1 的对照表要求「首次请求 `baseConfig` = `configWithTenantSnapshot(...)`」，但该方法是 **private**（`:294`/`:304`），`ChatController` 与 `RagAgentService` 都调不到；§5.4.3.2 又写「后两者为 `null`/`configWithTenantSnapshot(...)`」，歧义且不可实现 → 普通对话（非 resume）的 `RunnableConfig` 无人构造，首次链路无 checkpoint、挂起后无法 resume | §5.4.3.2 写死：首次链路 `baseConfig = null`、`resumeInputs = null`，**由 `executeStream` 兜底构造** `configWithTenantSnapshot(threadId)`；三条链路职责表重写；新增探针 **P14（P0）** 直防该断点 |
| R3 | **state 构造点三处冲突**。§5.4.3.1 让 `ResumeInputs.rebuild(...)` 在 Service 侧生效、§5.4.4 又让 `graphStream` 调 `streamFromInitialNode`、§5.4.3 第 5 步又说「复用 `runStream`」——三处职责重叠。若 Service 直接调 graph，会绕过 `runStream` 的 SSE 事件流、idle/overall 超时、`DONE` 落库与背压（正是 v3.4 `:697` 自己否定的路径） | 写死**唯一构造点**：`rebuild(...)` 与 `streamFromInitialNode(...)` **只在 `graphStream` 内调用一次**；`AgentApprovalResumeService` 只负责「抢占 threadId → 读 checkpoint → 重建 `InterruptionMetadata` → 构造 `RunnableConfig` 与 `ResumeInputs` → 调 `executeStream`」，**不得自己调 graph**；§5.4.4 示例标注为「`graphStream` 内部实现展开，不是 Service 伪代码」；新增探针 **P15（P0）** 直防该断点 |
| R4 | **签名扩参影响面严重漏算**。v3.5 只登记 `StreamingAgentExecutorStreamTest` 5 处 + `RagAgentServiceStreamTest` 7 处 = 12 处，**漏了 `RagAgentServiceStreamTest` 的 9 处 `executeStream` mock matcher 与 `ChatControllerStreamTest`（web 模块）的 11 处** → 按 12 处改完仍编译失败 | §5.4.3.2 按调用点分类重列四类共 **32 处**（5 + 7 + 9 + 11），标注 `when`/`verify` 性质与模块归属；§9 同步；**验收门槛由 `mvn -o compile` 改为 `mvn -o test-compile` 全绿**（§11 第 2 项） |
| R2 | **`TenantStreamContext.forResume` 示例不可编译**。§6.1.1 示例调用 `dbSnapshot.userId()` / `getTenantCode()` / `getSessionId()`，但 `TenantContextSnapshot` 是 `public final class`（**不是 record**），字段 `private final`、构造器 `private`，当前**只有** `getTenantId()`（`:167`）与 `getSchema()`（`:172`）两个 getter，其余三个访问器**根本不存在** | §6.1.1 补事实段：明确「非 record、仅 2 个 getter」，给出两条落地路径——**方案 A（推荐）**补 3 个 getter（只加方法不改语义）/ **方案 B** 从 DB 取原始值直接构造 `TenantStreamContext`；示例代码标注「需新增 getter（方案 A）」；同时确认 `TenantStreamContext` 本身是 6 字段 record、参数顺序无需改动 |

**8 项缺口（🟡）**

| 编号 | v3.5 问题 | v3.6 修订 |
|---|---|---|
| Y1 | **`AppendStrategy` 只防了 `messages` 一个键**。`ReactAgent` 会把每个 Hook 的 `getKeyStrategys()` 整体 `putAll` 进策略表（lambda 偏移 `:103`/`:128`），`skillsHook`/`hitlHook` 若注册了别的 append 键，`input(cp.getState())` 时同样翻倍 | §5.4.4 第 3 步改为**遍历 `graphStrategies` 把所有 `AppendStrategy` 键强制改 `ReplaceStrategy`**，`messages` 单独兜底；`ResumeInputs.rebuild` 同步；探针 P4′ 与 §8 第 4 项要求**枚举全部 append 键逐一比对 `size()`** |
| Y2 | **`ANY(?)` 参数绑定无载体，且误引 `DataSourceUtils`**。全仓 Java 源码 `= ANY(?)` / `createArrayOf` **0 命中**，`DataSourceUtils` 也 **0 命中**（v3.5 把它当既有工具）。直接给 `JdbcTemplate` 传 `UUID[]` 在 PG 驱动下会退化为对象序列化，报类型不匹配 | §6.6-3 改用仓内**已有 3 处生产先例**的 `JdbcTemplate.execute(ConnectionCallback)` + `conn.createArrayOf("uuid", ...)`（先例：`DatabaseQueryTool.java:228`、`DocumentPipelineCompensation.java:203`、`DocumentPublishingSelfHealer.java:236`）；退化方案明确为**逐条 DELETE**，禁止 `IN (?,?,...)` 动态拼参 |
| Y3 | **DDL 占位符口径未区分，租户侧实参计数会炸**。`SchemaMigrationConfig` 用 `%1$s`（单实参复用），`TenantServiceImpl.buildCreateTableSql` 用 `%s`（**23 占位 / 23 实参**）、`buildCreateIndexSql`（**24 占位 / 24 实参**）。v3.5 只写「23 → 需重新核对」，未给准确目标值 → 少补一个即 `MissingFormatArgumentException` | §6.3 新增三行占位符风格对照表，写死目标计数：建表段 23 → **30**（+7 ALTER）、索引段 24 → **26**（+2 索引）；推荐「索引统一归 `buildCreateIndexSql`」；新增机械守卫：用 `sql.split("%s", -1).length - 1` 比对实参个数（**该行的 24 → 26 有误，已被 v3.7 修 R3 更正为 24 → 28、合计 +11，见 R3 行**） |
| Y4 | **`@Valid` 写法与先例不一致**。v3.5 要求「类上加 `@Validated` + 参数上加 `@Valid`」，但 `ChatController` 类上本来没有类级注解，`TenantController.java:31` 的先例是**参数级 `@Validated`**；加类级注解会误开方法级校验，改变其他端点行为 | §5.4.2 新增三行注解职责表：**只在 `chat()`（`:109`）与 `chatStream()`（`:270`）的 `@RequestBody` 前加参数级 `@Validated`，类上不加**；`@Valid` 与 `@Validated` 互斥不并用；§9 同步 |
| Y5 | **状态机同步面仍不完整**。v3.5 列了 `ToolApprovalServiceTest` 4 处（实测 9 处）、`approval-center.html:620`（漏 `:603`/`:623`），且未说明 GRAPH 单的 `APPROVED` 展示口径与逐单按钮必须隐藏 | §5.4.1 同步面清单补全：`ToolApprovalServiceTest` 改 **9 处**（`:105/163/195/213/225/249/288/317/360`）；`approval-center.html:603/620/623` 三者同属 doc 发布历史 tab，统一说明「不改」；工具表格 `:46-71` 必须**新增 status 列**、`:339/356` 逐单按钮对 GRAPH 单**隐藏**、`:341` 文案改为「已批准，请在对话页继续」 |
| Y6 | **`resumeReady` 口径未绑定到方法**。`DecideResult.resumeReady` 与 `ThreadDecision.resumeReady` 是同一语义两个 DTO，v3.5 未要求共用判定式，实施时极易写成「决策完就 `true`」 | §5.4.2 新增字段对照表（`resumeThreadId`↔`threadId`、`approvedCount`↔`approved`、`rejectedCount`↔`rejected`），并写死**两者必须调用同一个 `isResumeReady(threadId)`**（§5.5），禁止内联两份判定式 |
| Y7 | **`thread_id` 同名不同类型未加限定**（v3.4 Z9 已提，v3.5 正文仍有裸写） | §6.3 的 `thread_id` 行保留 ⚠ 段并强化：审批单列一律写 `tool_approval_request.thread_id`（业务键，`VARCHAR(64)`），框架表一律写 `GraphThread.thread_id`（`UUID`）；**严禁把业务键灌入 `GraphCheckpoint.thread_id = ANY(uuid[])`** |
| Y8 | **调用链行号与异步边界表述错误**。v3.5 把 `:145` 画成 `runStream` 的声明行，实际它是 `streamExecutor.execute(lambda)` 的**异步边界**（`runStream` 真正跑在池线程）；`runStream` 的 private 声明在 `:156-162`，`graphStream` 现状签名是 `(List<Message>, String)`（`:269`）而非 `(messages, config)` | §5.4.3.2 补「`:145` 不是声明行而是异步边界」的说明块，修正三处行号与现状签名 |

**5 项建议（🟢）**

| 编号 | 建议 | v3.6 处理 |
|---|---|---|
| G1 | 探针载体 `GraphCoreApiProbeTest` 的 `\|\| true` 恒真断言未修 | 维持 v3.4 Z11 的「实施前必须先修」结论，§8 末尾与 §9 已登记，本轮不重复改写 |
| G2 | `§12` 缺 `v3.5 → v3.6` 修订表 | 本节即该表 |
| G3 | 全文计数口径需回扫（探针 9→11、实施前 8→10、P0 7→8、测试 27→32、签名影响 12→32） | 头部、§2.4 引言与计数块、§7-1、§9、§10、§11 六处已同步为「11 项探针表 / 10 项实施前 / 8 个 P0 / 32 类测试 / 32 处签名影响」。**该口径已被 v3.7 取代**：现为 13 项 / 12 项实施前 / 10 个 P0，见 v3.6→v3.7 表「探针表调整」 |
| G4 | 历史修订段旧口径缺「已被取代」标注 | v3.1 段（6 项探针）、v3.2 段（8 项）、v3.4 段（8 项 = 7 必跑）三处已加「该口径已被 v3.5/v3.6 取代」标注 |
| G5 | `P3′` 是否仍应为 P0 | 采纳降级：`GraphRunnerContext` 构造器字节码 `:26-45` 已静态定死「`HUMAN_FEEDBACK` metadata 存在 → 必走 `initializeFromResume`」，恢复与否不再是未知项；P3′ 保留为**高优先级回归断言**（`saver.get(rc)` 非空、`im` 覆盖全部 tool_call、`.resume()` 在 HITL 抛而在 workflow 不抛），P0 名额让给 P14/P15 |

**对第五轮评审的异议（记录理由）**

| 评审主张 | 不采纳/修正理由 |
|---|---|
| 建议把 R1 与 R3 合并为一项 | 不合并。R1 是「config 谁构造」（`executeStream` 兜底），R3 是「state 谁构造」（`graphStream` 唯一），修法落点不同、回归探针也不同（P14 vs P15），合并会导致任一遗漏都无法定位 |
| 建议新增探针 P11/P12/P13 计入实施前 | 不采纳。这三项（配置注入可达、threadId 五处一致、query 闭环）**只有实施后才可测**，已归入 §7 第 25~27 项集成测试；实施前探针只增 P14/P15 两项（均可在最小图上跑） |
| 建议把 `P3′` 整条删除 | 不采纳。恢复触发虽已由字节码定死，但 `saver.get(rc)` 非空、`im` 覆盖完整性、`.resume()` 的异常类型仍会随框架升级漂移，保留为回归断言成本极低 |

### v3.6 → v3.7（4 项阻断 + 8 项缺口 + 6 项事实偏差）

**总体判定**：v3.6 把「框架黑盒」彻底清空后，暴露出的是**文档与代码的接缝**问题——不是架构错，而是「文档里写了一个变量，代码里没有这个字段」「文档里写了一个数字，实测是另一个数字」。4 项阻断全部属于此类：`saver` 凭空出现、resume 的 `query` 无消费链、§6.3 两处计数互相矛盾且漏建唯一索引、`ctx` 的构造工厂未登记。**这类缺陷的共同特征是「编译期才发现」，而编译失败在实施时极易被误判为「签名改造没做完」而反复返工。** 因此 v3.7 的重点不是加功能，而是把每个「凭空出现的名字」钉到具体来源上，并为每个「静默错」配一条探针。

**4 项阻断（🔴）**

| 编号 | v3.6 问题 | v3.7 修订 |
|---|---|---|
| R1 | **resume 的 `query` 是死字段**。`ResumeInputs.queryText` 在 §5.4.3.1 声明、§5.4.4 构造，但**没有任何消费点**：`persistAndEvaluateStreamResult(...)` 的 `query` 参数在首次链路取自 `request.getQuery()`（`ChatController.java` 内），而 resume 端点没有 `request`、请求体也不含 query → 续跑落库 query 恒空，§7-27 必失败。v3.6 还漏了「resume 端点根本不存在」这个前置事实 | ① 定义 query 来源链：`ToolApprovalService.createGraphRequest(..., query)` 落 `tool_approval_request.query_text` → `AgentApprovalResumeService` 按 `thread_id` 查 DB 读出 → 装进 `ResumeInputs.queryText` → `ChatController.resume()` 的 `doOnNext(DONE)` 传给 `persistAndEvaluateStreamResult(...)`；② §9 `ChatController` 行显式登记 resume 端点的落库职责与「query 取自 DB、不信任请求体」；③ §7-27 改为**写入侧 + 读取侧**完整链路用例；④ 新增探针 **P16（P0）** 直防该断点 |
| R2 | **`saver` 无来源，照写必编译不过**。v3.6 全文 5 处出现 `saver.get(rc)`，但 `StreamingAgentExecutor` 只有 4 个 final 字段（`tenantReactAgentProvider`/`recorder`/`nodeOutputMapper`/`meterRegistry`），**无 `saver`、无 `compileConfig`、无 `BaseCheckpointSaver` 任何引用** | §5.4.3.1/§5.4.4 写死 `BaseCheckpointSaver saver = graph.compileConfig.checkpointSaver().orElseThrow(...)`——`CompiledGraph.compileConfig` 是 `public final`（`javap -p` 实证），`CompileConfig.checkpointSaver()` 返回 `Optional<BaseCheckpointSaver>`，**不新增字段、不改构造器**；给出「从图取」vs「注入字段」的取舍表并说明为何选前者；新增探针 **P17（P0）** 断言 saver 可达且与 `ReactAgent.builder().saver(...)`（`AgentFactory.create()` 内调用） 注册同一实例 |
| R3 | **§6.3 计数自相矛盾且漏建唯一索引**。同一节 `:1240` 写「建表段 30 / 索引段 26」、`:1258` 写「9 个 `%s` → 32」，两处互相矛盾，且都与实测不符（实测 `buildCreateTableSql` **23/23**、`buildCreateIndexSql` **24/24**）；更严重的是 `idx_%s_tool_approval_toolcall` 唯一索引**只在 `SchemaMigrationConfig` 侧出现**，`TenantServiceImpl` 侧漏建 → 跨文件 DDL 一致性测试必挂 | ① 统一为：建表段 23 → **30**（+7 条 ALTER）、索引段 24 → **28**（+2 个索引 × 2 个 `%s`）、**合计 +11 个 `%s`**；② 明确「不存在 9 或 32 的口径」；③ 补 `idx_%s_tool_approval_toolcall` 唯一索引到 `buildCreateIndexSql`；④ 索引统一归 `buildCreateIndexSql`、不得留在建表段（否则两侧无法机械对齐）；⑤ §9 tenant 行同步为 30/28/+11 |
| R4 | **`ctx` 透传职责未登记**。§5.4.3.2 的「六处签名改造表」只列了「参数多加一个」的 6 行，`TenantStreamContext ctx` 的**值由谁构造**完全没写。这是本表唯一「编译通过但语义错」的项：`captureNow()` 与 `forResume()` 同类型同签名，resume 侧误用会让 `userId` 变成审批操作人，且无任何编译期或运行期报错 | ① 签名表新增 `ctx` 行，明确「不新增参数，但必须登记职责」；② 写死 resume 侧由 `AgentApprovalResumeService` 用 `TenantStreamContext.forResume(snapshot)` 构造、**严禁 `captureNow()`**，首次侧沿用 `ChatController.chatStream()` 的 `captureNow()` 产物；③ §9 `AgentApprovalResumeService` 行同步登记 `forResume(snapshot)`；④ P14 扩为 5 条断言，其中 ④⑤ 直防「resume 侧用错工厂」 |

**8 项缺口（🟡）**

| 编号 | v3.6 问题 | v3.7 修订 |
|---|---|---|
| G1 | **§2.1 与 §5.4.3.2 矛盾**。§2.1 `:39` 写「`T` 与 `config` 由 `ChatController` 生成、逐层透传」，但 §5.4.3.2 已定「首次链路 `baseConfig = null`，由 `executeStream` 兜底构造」——`ChatController` 只生成 `threadId`，不生成 `config` | §2.1 `:39` 改为「`T` 由 `ChatController` 生成并逐层透传，`config` 由 `executeStream` 兜底构造」 |
| G2 | **checkpoint 读取口径冲突**。§5.4.3.1 说 `AgentApprovalResumeService` 负责「读 checkpoint」，同节下段又说它「**不得**调 `saver.get`」；且全文 `saver.get` 实际出现 **2 次代码 + 3 次说明**，v3.6 未区分 | 删除 Service 侧的「读 checkpoint」职责，改为「从 DB 读 `query_text`」；明确 `saver.get(rc)` 只在 `graphStream` 内出现一次；R2 段补「5 处 = 2 处代码 + 3 处说明性引用」的口径 |
| G3 | **§5.4.3.1 与 §5.4.4 重复**。同一段 `rebuild` 逻辑在两节各写一遍完整方法体，措辞不同（`resumeUpdates` vs `data.putAll(resumeUpdates)`），改一处漏一处 | 固定分工：**§5.4.3.1 = 契约**（record 签名 + 职责边界 + 参数含义，方法体只留 `throw new UnsupportedOperationException("实现见 §5.4.4")`），**§5.4.4 = 唯一实现展开**；两节各加一句分工说明 |
| G4 | **`isResumeReady` 与 `ThreadDecision` 5 字段未登记 §9**。`isResumeReady(String)` 只在 §5.4.2/§5.5 正文出现，§9 改动清单无此方法；`ThreadDecision` 的 10 个字段只有文字串列、无字段表 | §9 `ToolApprovalService` 行补 `isResumeReady(String threadId): boolean`；§5.4.2 补 `ThreadDecision` **10 字段表**（字段/类型/来源/用途），标注 `approvalMode`/`resumeAttempts`/`executed` 三个「看起来不参与判定但必须实现」的字段 |
| G5 | **`thread_id` 24 行裸写**。同名三义（审批单业务键 `VARCHAR(64)` / 框架主键 `UUID` / `RunnableConfig.threadId()`），v3.6 仅 §6.3 有一句 ⚠ 提示，正文仍大量裸写 | §6.3 新增「`thread_id` 三义」对照表 + **三条收窄规则**（UUID 数组场景只允许框架列、审批单查询只允许业务键、两者不得同句混用，`JOIN` 是唯一例外） |
| G6 | **§12 引用外部评审文件**。5 处标题直接写出评审报告文件名（`<日期>-<主题>-` + `design` + `-review-vX.md` 形式），这些文件**未纳入版本管理**（`ls` 仅见 v3.6 一份），与头部「不依赖任何外部评审文件」的声明自相矛盾 | 5 处标题全部改为**纯版本对溯源标记**（`### vX → vY（N 项阻断 + …）`，不带轮次数字、不带文件名），全文检索该文件名片段 **0 命中**（v3.8 修 Y3：v3.7 该行自身含该字符串，检索恒命中 1，声称的 0 命中不成立；现本行亦不再出现该连续片段，故 0 命中可复验）；头部 G3 行同步改写为「改为声明不依赖外部评审文件」 |
| G7 | **§12 计数表述不实**。G3 行称「六处已同步为 11 项探针表 / 10 项实施前 / 8 个 P0」，但 v3.6 正文实际已是 11 项 / 10 项 / 8 个 P0——该行描述的是「同步动作」而非「当前值」，读者易误读为当前口径 | 该行改为描述「v3.7 起全文不再出现评审文件名」；计数口径统一由头部、§2.4 引言、§2.4 计数块、§8 第 1 项、§9、§10、§11 七处承载，均更新为 **13 项探针表 / 12 项实施前 / 10 个 P0 / 32 类测试 / 32 处签名影响** |
| G8 | **`_graph_execution_id_` 的 `putIfAbsent` 恒不生效**。首次链路 `stateCreate` 已注入该键并随 checkpoint 持久化，`rebuild` 拿到的 `data` 里**已有值** → `putIfAbsent` 什么都不做 → 续跑**复用**首次 id。但 v3.6 的措辞（`UUID.randomUUID()`）让人以为每次续跑都新生成，与运行时行为相反 | ① 代码改为显式 `if (data.get(...) == null) { data.put(...) }` 并注明「复用是期望行为」；② 新增「期望语义」对照表（复用 ✅ / 每次新生成 ❌）并说明理由（同一次执行跨挂起点不分裂观测）；③ §7-30 改为**双向断言**（非空 + 等于挂起前的值），只断言「非空」无法区分两种实现；④ P7′ 要求同时打印挂起前与续跑后的实际取值 |

**6 项事实偏差（🟢）**

| 编号 | v3.6 偏差 | v3.7 更正 |
|---|---|---|
| F1 | 头部日期写 2026-11-12，但文件 mtime 为 2026-11-13 10:24 | 头部改为 2026-11-13（v3.7） |
| F2 | §6.1.1 的 `TenantContextSnapshot` 行号偏移 | 已在 v3.6 修 R2 段更正（`getTenantId()` `:167`、`getSchema()` `:172`），本轮复核确认无误 |
| F3 | `GraphCoreApiProbeTest:129-130` 的 `isAssignableFrom(...) || true` 恒真断言**仍未修** | 维持「实施前必须先修」结论（§8 末尾已登记），v3.7 不重复改写；但**明确它是 P1~P5′ 全部探针的可信度前提**——不改则探针「跑通」不代表任何东西 |
| F4 | `company-rag-rag/.../TenantContextSnapshot.java` 是空占位文件 | 已在 v3.6 修 R2 段说明「`TenantContextSnapshot` 是 `public final class`、7 字段、仅 2 个 getter」，本轮确认 `company-rag-tenant` 侧才是权威定义 |
| F5 | 「`DataSourceUtils` 0 命中」措辞不够精确（易被读成「该类不存在」） | 已在 v3.6 修 Y2 段写明「全仓 Java 源码 `= ANY(?)` / `createArrayOf` / `DataSourceUtils` 均 **0 命中**」，改为「仓内无既有工具，改用 3 处生产先例的 `ConnectionCallback`」 |
| F6 | `:127`/`:130` 的优先级标注不清（同一行既写「P0」又写「高」） | 已在 v3.6 的 P3′ 降级段统一为「高优先级回归断言」，本轮复核确认 P3′ 不再出现在任何 P0 列表 |

**探针表调整（v3.7）**

| 项 | 调整 |
|---|---|
| P14 | 由 3 条扩为 **5 条**：新增 ④ 首次链路 `ctx` 是 `captureNow()` 产物、⑤ resume 链路 `ctx` 是 `forResume` 产物且 `userId == requester_user_id` |
| P15 | 措辞由「只被调用一次」收紧为「**各恰好 1 次**」，且明确三个动作（`saver.get` / `rebuild` / `streamFromInitialNode`）逐一计数 |
| **P16（新增，P0）** | **query 落库闭环**：写入侧 + 读取侧双侧断言，直防 R1 |
| **P17（新增，P0）** | **saver 可达性**：`compileConfig.checkpointSaver()` 非空 + `assertSame` 注册实例，直防 R2 |
| P7′ | 补 `_graph_execution_id_` 的「复用 vs 新生成」双向断言，直防 G8 |
| 计数 | 由「11 项探针表 / 10 项实施前 / 8 个 P0」改为「**13 项探针表 / 12 项实施前 / 10 个 P0**」，头部、§2.4 引言、§2.4 计数块、§8 第 1 项、§9、§10、§11 七处同步 |

**对第六轮评审的异议（记录理由）**

| 评审主张 | 不采纳/修正理由 |
|---|---|
| 建议把 R1 的 query 来源改为「前端在 resume 请求体回传」 | 不采纳。① resume 请求体只应有 `resumeThreadId`，回传 query 等于信任客户端，可被篡改为任意文本写入对话历史；② 用户刷新页面/换设备后前端已无从得知原 query，链路直接断；③ 服务端已有 `tool_approval_request.query_text` 权威副本，查 DB 是唯一可靠来源（P16 的读取侧断言正是防「图省事从请求体取」） |
| 建议把 `saver` 改为构造器注入字段 | 不采纳，见 §5.4.3.1 取舍表：会破坏「saver 由 `ReactAgent.builder().saver(...)`（`AgentFactory.create()` 内调用）统一注册」的单一路径，且让 `StreamingAgentExecutor` 从无状态变有状态。从 `graph.compileConfig.checkpointSaver()` 取可保证「谁编译的图、谁提供 checkpoint」，天然防跨租户串 saver |

### v3.7 → v3.8（1 项阻断 + 5 项缺口 + 4 项事实偏差）

**总体判定**：v3.7 的架构层与框架层已收敛（9 条承重前提经复核全部成立），本轮暴露的是**跨模块调用链**问题——R1 只修了「从哪读」和「谁来落库」，漏了「怎么从 agent 模块传到 web 模块」，导致 `queryText` 从死字段变成「有消费点但无传递通道」的死字段。

**1 项阻断（🔴）**

| 编号 | v3.7 问题 | v3.8 修订 |
|---|---|---|
| N1 | **query 的 Service→Controller 传递链缺失**。`AgentApprovalResumeService`（agent 模块）构造的 `ResumeInputs.queryText` 无出口到 `ChatController.resume()`（web 模块）：`executeStream(...)` 返回类型仅 `Flux<AgentStreamEvent>`（`StreamingAgentExecutor.java:136-142`），事件模型无 query 字段；`persistAndEvaluateStreamResult` 是 `ChatController.java:385` 的 private 方法，agent 侧无法调用。同时落库主体三处冲突（v3.7 行号 `:720`「`runStream` 落库」vs `:738`/`:1518`/`:1582`「`ChatController.resume()` 落库」）、query 来源两处冲突（`:738`「来自 `ResumeInputs.queryText`」vs `:1582`「取自 `tool_approval_request.query_text`」） | ① **新增 `approve/ResumeStream` record**（`events`/`queryText`/`snapshot`/`requesterUserId`/`sessionId`），作为 Service→Controller 的唯一传递载体，五字段与 `persistAndEvaluateStreamResult(...)` 实参一一对应（**v3.10 注：该「五字段」口径仍有效**——`cancelled` 是入参不是返回值，不进 `ResumeStream`，见 §5.4.3「Service 入参契约」）；② **`ResumeInputs` 删除 `queryText`**，只留 `resumeUpdates`（否则字段仍是死字段——它的唯一消费者是 `graphStream`）；③ 全文统一落库主体为 `ChatController.resume()`，删除「由 `runStream` 落库」（v3.7 行号 `:58`/`:720`/`:725`/`:1634`）；④ §9 登记 `ResumeStream` 与 Controller 落库职责；⑤ P16 增加「传递侧」断言，§7-27 改为写入/传递/落库三段 |

**5 项缺口（🟡）**

| 编号 | v3.7 问题 | v3.8 修订 |
|---|---|---|
| Y1 | **P16 自称「最小图可跑」，但读取侧断言含 `saveConversation`**（`RagSessionServiceImpl.java:74`，rag 模块），最小图 classpath 上无此 Bean | P16 收窄为「写入侧 + 传递侧」（agent 模块内可闭合），`saveConversation` 断言移交 §7-27（完整链路）；P16 与 §7-27 的分工显式写出 |
| Y2 | **§5.4.3.2 第七行 `:912` 把首次侧 `captureNow()` 归给 `ChatController.chatStream()`**，实际 `TenantStreamContext.captureNow()` 唯一生产调用点是 `RagAgentService.java:267`；`ChatController.java:207`/`:329` 调的是**另一个类** `TenantContextSnapshot.captureNow()` | 该行改为「首次侧沿用 `RagAgentService.java:267` 的 `TenantStreamContext.captureNow()` 产物」，并显式说明同名不同类 |
| Y3 | **§12 G6 只部分闭环**：三处标题（v3.7 的 `v2→v3`/`v3.1→v3.2`/`v3.3→v3.4`）仍保留「依据某轮评审报告/独立复核」式措辞，且 G6 行自称该文件名片段 0 命中而实测 1（该行自身） | 5 处标题统一改为纯版本对溯源标记（不带轮次数字、不带文件名），G6 行改写为「全文检索该文件名片段 0 命中」并自述 v3.7 的自指错误；实测现为 **0** |
| Y4 | **P17 措辞 `AgentFactory.Builder.saver(...)` 混淆项目类与框架类**：项目 `AgentFactory` 是 `@Component public class`（`AgentFactory.java:36-37`），无嵌套 `Builder` | 全文 4 处改为 `ReactAgent.builder().saver(...)`（`AgentFactory.create()` 内调用）；P17 定位改为「防 saver 未注册/注册到别的实例」，并显式说明 `AgentFactory` 无 `Builder` |
| Y5 | **§11 第 4 项「§7 第 2~32 项」= 31 项**，未说明为何排除第 1 项 | 补「共 31 项；第 1 项是探针，已单列在验收第 1 项，不重复计入」 |

**4 项事实偏差（🟢）**

| 编号 | v3.7 偏差 | v3.8 更正 |
|---|---|---|
| F1 | 行号偏移：`runStream` 第 5 参 `ctx` 实测 `:160`（v3.7 写 `:159`）、`restoreTenantContext(ctx)` 实测 `:164`（v3.7 写 `:170`） | 已改为 `:160` / `:164` |
| F2 | `:720`「由 `runStream` 落库」与源码不符（`runStream` 全类无 `saveConversation` 引用） | 随 N1 一并删除，改为「落库不在 Service、也不在 `runStream`」 |
| F3 | `GraphCoreApiProbeTest.java:130` 的 `.isAssignableFrom(...) || true` 恒真断言仍在 | 维持「实施前必须先修」结论（§8 末尾已登记），v3.8 不重复改写 |
| F4 | G6 行 grep 命中数（1 而非 0） | 已随 Y3 修正，现实测 0 |

**探针表调整（v3.8）**

| 项 | 调整 |
|---|---|
| P15 | 断言 ⑤ 由「`DONE` 落库链路未被绕过」改为「`DONE` **事件产出**未被绕过」（`runStream` 不负责落库） |
| P16 | 断言 ② 由「`ResumeInputs.queryText` 相等 + `saveConversation` 收到该值」改为「`ResumeStream` 四字段非空且 `queryText` 相等」；标题由「query 落库闭环」改为「query 传递闭环」 |
| 计数 | **不变**：13 项探针表 / 12 项实施前 / 10 个 P0（P16/P17 仍是 P0，仅断言口径收窄） |

**对第七轮评审的异议（记录理由）**

| 评审主张 | 不采纳/修正理由 |
|---|---|
| 建议 (a) Service 返回 `ResumeResult(events, query, snapshot, requesterUserId, sessionId)` **或** (b) 去掉 `ResumeInputs.queryText` 由 Controller 查 DB | **采用 (a) 且同时做 (b) 的一半**：命名用 `ResumeStream`（避免与 `ResumeInputs` 混淆），并**同时删除 `ResumeInputs.queryText`**。评审把 (a)(b) 当互斥二选一，但 (b) 的「Controller 查 DB」不可取——Controller 需要 schema 才能查 `tool_approval_request`，而 schema 只能从审批单反查租户得到，等于把租户解析逻辑复制到 web 层；故保留「agent 侧查 DB」，只补传递通道。删除 `ResumeInputs.queryText` 则是 (a) 的必然结果：该字段已无消费者 |
| 建议把 P16/P17 降为实施后回归 | 不采纳。两者都能在**最小图**上跑（不需要完整 Web 链路），且都是「文档写了个名字、代码里没有」的缺陷——实施后才发现等于返工。P0 名额从 8 增至 10 是可接受的代价 |

### v3.8 → v3.9（第 8 轮评审复核，全部采纳）

| 编号 | 缺陷 | 修订 |
|---|---|---|
| 🔴 N1 | **`ResumeStream` 示例编译不过**。`:763` 与 §9 `:1609` 均写 `resumeStream.snapshot().tenantId()`，但 `TenantContextSnapshot` 是 `public final class`（`TenantContextSnapshot.java:16`），公开 getter 只有 `getTenantId()`（`:167`）/`getSchema()`（`:172`），**无 `tenantId()`**。这是 v3.6 修 R2 的同类错误在新载体上原样复发 | 两处改 `snapshot().getTenantId()`；§5.4.3 增加「取值 API 必须写死」段，显式禁止 record 风格 getter，并交叉引用 §6.1.1 |
| 🟡 Y1 | `:774`/`:800` 仍留「`DONE` 落库」旧口径，与 `:134` P15 已改的「`DONE` **事件产出**」自相矛盾 | 两处改为「`DONE` 事件产出」，并注明「落库挂在 Controller 的 DONE 回调上，不在 `runStream` 内」 |
| 🟡 Y2 | `:763` 称「五字段与实参一一对应」不实——`persistAndEvaluateStreamResult(...)` 是 **6 参**（`ChatController.java:385-390`），`ResumeStream` 只有 5 字段；且 `:1609` 自称「四个落库元数据」，与 `:763` 口径不一 | `:763` 改为「4 个字段直接充当落库元数据 + 第 1 参来自 DONE 事件 + 第 3 参由 `snapshot.getTenantId()` 派生」；§9 统一为「四个落库元数据全部来自 `ResumeStream`」 |
| 🟡 Y3 | resume 端点称「与 `chatStream()` 同构」，但只写了 `doOnNext`，漏 `doOnCancel`/`onErrorResume`/`cancelled` 构造与传递（`chatStream()` `:335-348` 三者齐备，`cancelled` 是 `executeStream` 第 3 参） | §9 web 行补全三个兜底，并注明与 `:335-348` 逐项对齐、I4 铁律适用；§7 新增第 33 项做四项断言 |
| 🟡 Y4 | 租户来源从「只信请求头」（`chatStream()` `:288-292`）变为「DB 快照」，但 §5.4.3 第 1 步未断言二者相等，§9 resume 行也未登记鉴权 | §5.4.3 第 1 步补 `审批单 tenant_id == X-Tenant-Id` 且 `requester_user_id == 当前用户`、不等返回 403（不区分不存在/无权）；§9 补 `@PreAuthorize` + `X-Tenant-Id` fail-closed；§7-31 增租户闭环断言 |
| 🟢 G1 | §11 第 4 项把 §7 第 1 项误标为「P1 挂起帧可见性」——§7 第 1 项实为「探针（§8 十二项…）」整组，P1 是 §8 第 1 项 | 括注改为「§8 十二项实施前探针组」，并同步第 33 项带来的区间调整（2~32 → 2~33，共 32 项） |
| 🟢 S1 | （v3.9 自查）resume 端点返回类型未定。`chatStream()` 声明 `public Object` 且不写 `produces`，是因为建流前失败时错误响应体找不到 SSE 转换器会 500（源码注释 `ChatController.java:265-267`）；且失败响应必须走 `streamFailBody(...)`（`:364`，`ResponseEntity` 钉 JSON），裸 `R` 会被 `Accept: text/event-stream` 协商成 SSE 而写不出去 | §9 明确「返回类型必须是 `Object`，不声明 `produces`，失败复用 `streamFailBody(...)`」；§7-33 ① 断言该路径返回 JSON 而非 500 |
| 🟢 S2 | （v3.9 自查）resume 端点 `finally` 的 `TenantContext.clear()` 未登记。`chatStream()` `:350-355` 在请求线程 `finally` 清理，理由是不可挂 `doFinally`（终止信号可能落在池线程） | §9 补 `finally` 清理 + 理由；§7-33 ④ 断言返回后线程上下文已清空 |

**未变更**：探针 13 项 / 实施前 12 项 / P0 10 项计数全部不动（v3.9 未增删探针，仅新增 1 项集成测试 §7-33）；§8 探针表内容与顺序不变；§7 序号 1~33 连续。**遗留待办**：`GraphCoreApiProbeTest.java:130` 的 `|| true` 恒真断言仍须在跑 §2.4 探针前修掉（v3.7 已登记，未在本文档范围内）。

### v3.9 → v3.10（第 9 轮评审复核，全部采纳）

第 9 轮评审结论：架构层/框架层已收敛，但 v3.9 新补的工程契约留下 2 项 🔴 传递链缺口。根因同一个——**v3.9 把建流点从 Controller 下沉到 Service，但 Controller 侧才有的三个对象（`cancelled` / `headerTenantId` / `currentUserId`）没跟着下沉**，形成「编译能过、语义静默失效」的缺口，且恰好让 v3.9 新增的 §7-31① 与 §7-33② 两个用例必挂。

| 编号 | 缺陷 | 修订 |
|---|---|---|
| 🔴 A1 | **`cancelled` 无 Controller→Service 通道**。§9 `:1618`② 称 `cancelled` 由 Controller 构造并作为 `executeStream(...)` 第 3 参传入，但 `executeStream(...)` 由 Service 内部调用（§5.4.3 第 6 步、§9 Service 行），`ResumeStream` 5 字段（`:761-766`）不含 `cancelled` → `doOnCancel` 置位的是**孤立对象**，`StreamingAgentExecutor.java:185` 的 `cancelled.get()` 恒假，客户端断开后仍可能跑完并发 DONE 落库半截答案 | 新增 **`ResumeCommand(threadId, headerTenantId, currentUserId, cancelled)`** record 作为 Controller→Service 入参载体（§5.4.3「Service 入参契约」）；Service 签名定为 `ResumeStream resume(ResumeCommand)`、不得有 `resume(String)` 重载；§5.4.3 第 6 步写明 `cancelled` 取 `command.cancelled()` 作 `executeStream` 第 3 参、**只透传不 new**；§9 web 行 ② 改为「Controller 构造 `cancelled` 与 `ResumeCommand`，`cancelled` 必须是传给 `resume(command)` 的同一对象」；`ResumeStream` **保持 5 字段不变**（`cancelled` 是入参不是返回值） |
| 🔴 A2 | **鉴权基准 `headerTenantId`/`currentUserId` 无 Service 入参**。全文 Service 调用点只有 `resume(threadId)`（`:1551`/`:1578`）与 `resume(resumeThreadId)`（`:745`），Controller 的 `@RequestHeader` 值**无任何消费点** → §7-31① 的 403 断言无从求值，且 `company-rag-agent/pom.xml` 无 spring-security、agent 侧拿不到 `SecurityContextHolder`（**v3.11 修 E1：此论据错误**——`company-rag-common/pom.xml:47-52` 声明了 `spring-boot-starter-security`（compile 域），agent 模块依赖 common，`SecurityContextHolder` 实际**可用**；A2 结论仍成立，真实理由是「Service 不该从 `SecurityContextHolder` 取用户——续跑跑在池线程、且第 1 步要与请求线程解耦，故基准必须作为入参显式传入」），Service 只能退回 `TenantContext`（与第 1 步「不依赖请求线程残留」矛盾） | 同上，一次收口：§5.4.3 第 1 步改为 `command.headerTenantId()` / `command.currentUserId()` 两个基准；§9 Service 行登记签名与第 1 步取值来源；§9 web 行 ④ 注明 `headerTenantId` **必须经 `ResumeCommand` 传入 Service**；§7-27 传递侧与 §8 P16 的 `resume(threadId)` 同步改 `resume(command)`（**P16 断言内容不变**）；§7-31① 补「该断言成立的前提是 `headerTenantId` 真的传进了 Service」 |
| 🟡 B1 | **「403」与 `streamFailBody`（HTTP 200）语义冲突**。`ChatController.java:364-368` 的 `streamFailBody` 是 `ResponseEntity.ok()`，**HTTP 恒 200**；同句「`query_text` 为空抛 `IllegalStateException`」与「必须 `return streamFailBody`」自相矛盾；`chatStream()` 校验失败实为 `throw`（`:289`/`:305`），只有灰度关闭/池满才 `streamFailBody`（`:275`/`:324`） | §5.4.3 新增「**两条错误出口**」表：出口 A（校验失败）`throw` → HTTP 403/500；出口 B（灰度关闭/池满/熔断）`streamFailBody` → HTTP 200 + body `code`；§5.4.3 第 1 步改 `throw AccessDeniedException`；§9 web 行 ① 按两出口分流；§7-31① 明确断言 HTTP 403、§7-33① 明确断言 HTTP 200 + body `code` |
| 🟡 B2 | **`:771` 的「禁止 getter」清单自相矛盾**。把 `.getTenantCode()` 列为「编译不过」，但 `:1189`/`:1199-1203` 明确要新增 `getUserId()`/`getTenantCode()`/`getSessionId()` 并由 `forResume` 调用 | `:771` 拆清两层：**record 风格 getter**（`.tenantId()` 等）永久禁止；**JavaBean 风格** `getTenantId()`/`getSchema()` 已存在、`getUserId()`/`getTenantCode()`/`getSessionId()` 由本方案 §6.1.1 方案 A 新增，**新增后方可调用，不属编译不过清单** |
| 🟡 B3 | **`CallNotPermittedException` 在 resume 链路无来源**。该异常仅由 `RagAgentService.java:252-255` 的手动门控抛出，而 resume 不经 `processWithHistoryStream(...)` | §9 末尾新增「熔断门控在 resume 链路的落点」：**采用方案 A**——`AgentApprovalResumeService` 调 `executeStream(...)` 前用**同一个** `circuitBreakerRegistry.circuitBreaker("rag-agent")` 做 `tryAcquirePermission()` 门控、终止时回写 `onSuccess`/`onError`，使 Controller 的 catch 有真实来源，同时满足 `iron-rules.md:27` R3；**明确否决方案 B（删 catch）**——会让 resume 绕过熔断，与 R3 冲突且熔断形同虚设 |
| 🟢 C1 | `:1988` 历史段仍写「五字段一一对应」，未标已取代 | 该行补注「该『五字段』口径仍有效——`cancelled` 是入参不是返回值」 |
| 🟢 C2 | `:1867`「§7 共 32 项」未标已被 33 项取代 | 该行补「**v3.9 起已被 33 项取代**，第 33 项见 §7」（原文已有「该口径在 v3.6 仍有效」的作用域限定，属历史段正常写法，非硬缺陷） |
| 🟢 C3 | resume 端点自身 `@RequestBody` 的 `@Validated` 未登记 | `:664` 结论段由「`chat()` 与 `chatStream()` 两处」改为「三处」，并注明 `ResumeRequest.resumeThreadId` 的 `@NotBlank` 不配 `@Validated` 则永不触发 |
| 🟢 C4 | `GraphCoreApiProbeTest.java:130` 的 `\|\| true` 恒真断言仍在 | **✅ 本轮已修完**（v3.10 唯一代码改动）：`assertInterruptionMetadataHasNode()` 改为三条真实断言——`node()` 为 `public` 且返回 `String`、`NodeOutput.isAssignableFrom(InterruptionMetadata)`（方向修正）、`InterruptionMetadata` 未自行声明 `node()`；实跑 `mvn -o -pl company-rag-workflow test -Dtest=GraphCoreApiProbeTest` → 1 用例 0 失败。§8 末尾与 §9 测试行同步标为「已闭环」 |
| 🟢 C5 | 双重 `TenantContext.clear()` 未注明 | §5.4.3 第 7 步补「与 Controller `finally` 双重清理**实测无害**」及理由：resume 链路靠 `ctx.snapshot().setThreadLocals()` + `restoreTenantContext(ctx)` 自建上下文，落库回调自带 `snapshot.apply()`，均不依赖请求线程 ThreadLocal |

**未变更**：探针 13 项 / 实施前 12 项 / P0 10 项计数全部不动；§7 序号 1~33 连续、总数仍 33 项；§11 第 2~33 项共 32 项、32 处签名影响不变；`ResumeStream` 仍 5 字段；§5.4.3.2 七处签名表不变（`ResumeCommand` 是 Service 层入参，不进 `executeStream`/`runStream` 的签名改造表）。**本轮新增类 2 个**（v3.11 修 D3 由 1 个更正为 2 个）：`approve/ResumeCommand`（Controller→Service 入参载体）、`controller/dto/ResumeRequest`（resume 端点请求体，v3.10 漏登记）；`approve/ResumeStream`（v3.8）与 `approve/AgentApprovalResumeService`（v3.7 起）已在表内，本轮仅补签名与职责。**遗留待办已清空**：`GraphCoreApiProbeTest.java:130` 的 `|| true` 恒真断言（v3.7 起登记）已在本轮修完并实跑通过（1 用例 0 失败），P1~P5′ 探针的可信度前提已满足。

### v3.10 → v3.11（第 10 轮评审复核，全部采纳）

第 10 轮复核结论：架构层、框架层、工程契约层均已收敛，v3.10 的 A1/A2/B1/B2/C1/C2/C4/C5 修订经逐条核验**全部成立且无回归**，计数未漂移。本轮只收口 4 项「按字面实施会编译不过 / 语义静默相反」的接缝，**不新增探针、不改任何计数**。

| 编号 | 缺陷 | 修订 |
|---|---|---|
| 🟡 D1 | **熔断许可归还时机与源码相反**。v3.10 方案 A 写「成功则在**流终止时** `onSuccess`/`onError` 回写」并自称「与 `RagAgentService.java:252-281` 同一语义」，但 `RagAgentService.java:271-275` 实为**建流成功即 `onSuccess`**，源码注释明确「不等流结束……否则一条流会占住许可长达 `timeout-minutes`，HALF_OPEN 探测名额被长流占满」。文档写的恰是源码排除的反模式 | §9「熔断门控」方案 A 改为「建流成功即刻 `onSuccess`、建流阶段抛异常即刻 `onError`，都不等流终止」，补与 `RagAgentService.java:267-281` 同构的代码块，显式禁止 `.doFinally`/`.doOnTerminate`/`.doOnComplete` 回写；§7-33 新增 ⑤ 断言（`resume(...)` 返回后用 `CircuitBreaker.Metrics` 断言许可已归还、不等 DONE；建流异常走 `onError` 使 `getNumberOfFailedCalls()` 递增） |
| 🟡 D2 | **`circuitBreakerRegistry` 注入未登记**。§9 Service 行的职责清单里 `CircuitBreaker`/`熔断`/`注入` 三关键词均不出现，而方案 A 要求「同一个 `circuitBreakerRegistry`」 | §9 Service 行补**依赖注入清单**：`CircuitBreakerRegistry`（与 `RagAgentService` 同一个 Bean）+ `StreamingAgentExecutor` + `ToolApprovalRequestMapper` + 流式运行时三值 |
| 🟡 D3 | **`ResumeRequest` 未登记**。全仓 `*.java` 0 命中，文档仅 `:664`/`:2106` 提到，§9 改动表无该行，§12 却称「新增类 1 个」 | §9 新增 `controller/dto/ResumeRequest` 行（只含 `resumeThreadId`，租户/用户不得进请求体）；§12「新增类 1 个」→「2 个」 |
| 🟡 D4 | **`executeStream(...)` 后 3 参在 Service 侧无来源**。签名 7 参中 `streamExecutor`/`streamIdleTimeoutSeconds`/`agentTimeoutMinutes` 均为 `RagAgentService` 的 private 字段且无 getter（`:102`/`:61`/`:94`），且 `streamExecutor` 是构造器内 `new ThreadPoolExecutor(...)` 自建（`:143-152`）、**不是 Spring Bean**（全仓唯一的 `@Bean` 流式池属 document 模块 `DocumentPipelineConfig.documentPipelineExecutor`，语义不同不得复用）。文档中这两个超时参数出现 0 次，§9 与 §5.4.3 第 6 步均未写来源 → 按字面实施编译不过（与 v3.8 已修的 R2「`saver` 无来源」同类接缝） | §9 Service 行 + §5.4.3 第 6 步写死来源：**给 `RagAgentService` 补 `getStreamExecutor()`/`getStreamIdleTimeoutSeconds()`/`getAgentTimeoutMinutes()` 三个 public getter，`AgentApprovalResumeService` 注入 `RagAgentService` 后取值**；理由与禁令一并写明（共用同一个流式池，禁止自建池/另读 `@Value`） |
| 🟢 E1 | **A2 的论据错误（结论正确）**。v3.10 写「`company-rag-agent/pom.xml` 无 spring-security、agent 侧拿不到 `SecurityContextHolder`」，但 `company-rag-common/pom.xml:47-52` 声明了 `spring-boot-starter-security`（compile 域），agent 经 common 传递**可以**用 | §12 A2 行论据更正为「`SecurityContextHolder` 可用，但 Service 不该从它取用户——续跑跑在池线程、且第 1 步要与请求线程解耦，故基准必须作为入参显式传入」；§5.4.3「两条错误出口」补 E1 说明：出口 A 的 403 来自 `GlobalExceptionHandler.java:107-110` 的 `@ExceptionHandler(AccessDeniedException.class)` + `@ResponseStatus(FORBIDDEN)`，故 Service 只需 `throw` |
| 🟢 E2 | **构造器参数序号写错**。v3.10 称 `CircuitBreakerRegistry` 是 `RagAgentService` 构造器「第 4 参」 | 改为「**第 3 参**」（`RagAgentService.java:110-113`，第 4 参实为 `corePoolSize`） |

**计数一律不动**：13 探针 / 12 实施前 / 10 个 P0 / §7 三十三类 / §11 第 2~33 项共 32 项 / 32 处签名影响 / `ResumeStream` 5 字段 / §5.4.3.2 七处签名表。**本轮无代码改动**（v3.10 的 `GraphCoreApiProbeTest` 修复已闭环，本轮不触碰）。

### v3.11 → v3.12（第 11 轮评审复核，全部采纳）

第 11 轮复核结论：v3.11 **连续第二版零 🔴**，上一轮 3🟡 + 2🟢 全部实质闭环，用户另自查新增的 D4 亦已源码坐实。剩余 3 项 🟡 均为「改动表 / 验收清单登记」类收尾，3 项 🟢 为措辞精度，**不重开任何验证、不改架构与计数**。下表逐条核验属实后已全部修订落盘。

| 编号 | 缺陷 | 修订 |
|---|---|---|
| 🟡 F1 | **§11 验收清单未同步 §7-33 新增的 ⑤ 断言**。`:1742` 第 3 项仍写「四项断言」，而 §7-33 `:1614` 已因 v3.11 修 D1 扩为 ①~⑤ **五项**（新增 ⑤ 熔断建流即归还许可）。§11 是实施者判断「哪些单测必须全绿」的直接依据，不修则 D1 三条源码级断言在验收阶段重新失去保护。**用例总数未变（32 项），仅第 3 项子断言数应随 ⑤ 变化** | `:1742` 改「**五项断言**」并补 ⑤ 内容（含 `Metrics` 递增、不等 DONE、建流异常走 `onError`）；§12 `:2120`/`:2122` 历史段 Y3/C2 行的「四项断言」为 v3.9/v3.10 当时口径，保留但均有作用域限定，不改 |
| 🟡 F2 | **§9 改动表 `RagAgentService` 行漏登记「补三个 public getter」**。只有 `:1659` 一行 `processWithHistoryStream(...)` 增 `threadId`；D4 的 getter 方案只写在 `AgentApprovalResumeService` 行 ④ 与 §5.4.3 第 6 步注释里，§9 按文件列出、实施者按表改类时不会去改 `RagAgentService` → 三个 getter 不存在则 `AgentApprovalResumeService` **编译不过**，或误「就近」自建池/另读 `@Value` 命中 D4 禁令 | `:1659` 改为两件事：① `processWithHistoryStream(...)` 增 `threadId` 透传；② **新增三个 public getter（纯读、不改字段与构造器语义）**；同时把 §9 Service 行 ④ 的「注入 `RagAgentService`」提为独立编号项 ⑤。计数仍不动（getter 不在 32 处签名影响面内） |
| 🟡 F3 | **D3 的 DTO 已登记，但端点参数签名与取值链没写死**。§9 web 行 ② 仍写 `new ResumeCommand(resumeThreadId, ...)`，裸变量 `resumeThreadId` 无来源；全文无 `@RequestBody @Validated ResumeRequest request` / `request.resumeThreadId()`。`@NotBlank` 与 `@Validated` 是否配到同一参数、`resumeThreadId` 从哪取，按字面实施存在编译 / 校验静默失效可能 | §9 web 行 ② 开头补方法签名 `resume(@RequestBody @Validated ResumeRequest request, @RequestHeader(...) Long headerTenantId, ...)` 与 `resumeThreadId = request.resumeThreadId()`；`:664` 结论段补一句回指该签名 |
| 🟢 G1 | **「后 3 参」按现状序表述，扩参后会变成中间三参**。`executeStream` 现状 7 参属实，但 §5.4.3.2 要求增三参 → 改造后 10 参，三者不再居末 | §5.4.3 第 6 步补「按**现状 7 参**计数，扩参后按实参名定位、不按位置」，避免 getter 值错填末尾三参 |
| 🟢 G2 | **「全仓无 `Executor` 类型 `@Bean`」字面不严谨**。实测 `document/.../DocumentPipelineConfig.java:36` 有 `@Bean(name="documentPipelineExecutor")` 返回 `ThreadPoolTaskExecutor`。其属 document 模块文档处理池，不能作 agent resume 流式池，故 D4 结论仍成立 | §9 Service 行 ④ 与 §12 D4 行措辞改为「agent 模块无可注入的流式池 Bean；全仓唯一 Executor Bean 属 document 模块，语义不同不得复用」 |
| 🟢 G3 | **§7-33 ⑤ 措辞与 `Metrics` 能力边界**。`CircuitBreaker.Metrics` 无「当前可用许可数」getter，两个递增断言实际断的是「`onSuccess` 已在建流返回处同步记账」 | ⑤ 措辞由「许可已归还」改为「`onSuccess` 已在建流返回处同步记账」并注明不推断许可池内部状态；标题版本标记补 v3.11/v3.12 |

**未变更**：探针 13 项 / 实施前 12 项 / P0 10 项 / §7 三十三类 / §11 第 2~33 项共 32 项 / 32 处签名影响 / `ResumeStream` 5 字段 / §5.4.3.2 七处签名表 / §12「新增类 2 个」全部不变。**本轮仅登记收口**（F1/F2/F3/G1/G2/G3），**无代码改动、无新探针、不改任何计数**。

**自测指引（3 分钟）**：① grep `四项断言` → 仅 §12 历史段命中且带 v3.9/v3.10 作用域限定；② grep `getStreamExecutor` → §9 改动表、§9 Service 行 ⑤、§5.4.3 第 6 步三处齐备；③ grep `ResumeRequest` → 至少 `:664` 结论段 / §9 DTO 行 / §9 web 行 ② 三处，且 web 行含 `@Validated` 与 `request.resumeThreadId()`；④ grep `全仓无 Executor 类型 @Bean` → 0 命中（已被 document 模块澄清措辞取代）。

### v3.12 → v3.13（Task 1 探针实跑，推翻 §5.4.4 核心配方）

本轮**不是评审**，而是 Task 1（go/no-go 门槛）**实跑 10 个探针**后的回写。载体是新增的 `company-rag-workflow/src/test/java/com/company/rag/workflow/engine/AgentFrameworkHooksProbeTest.java`（10 个 `@Test`，运行时 classpath AF 1.1.2.2 + GC 1.1.2.2，`Tests run: 10, Failures: 0, Errors: 0`）。**结论：§5.4.4 从 v3.5 起延续 8 版的「强制 AppendStrategy → ReplaceStrategy」被证伪，方案 C 主链路改为「保留图原生策略」。**

| 级别 | 项 | 问题 | 修订 |
|---|---|---|---|
| 🔴 H1 | **强制 REPLACE 会让 HITL 续跑直接崩溃** | P2c 实测：REPLACE 策略下续跑抛 `ClassCastException: RemoveByHash cannot be cast to Message`，栈顶 `ReactAgent.lambda$makeModelToTools$16(ReactAgent.java:801)`。根因：`HumanInTheLoopHook.afterModel` 往 messages 追加 `RemoveByHash` 标记，靠 `AppendStrategy`/`AppenderChannel` 在合并时消费以剔除被拒的 tool_call；改 REPLACE 后标记不被消费、原样留在 list，下一轮强转 `Message` 即崩。**这是框架契约** | §5.4.4 第 3 步改为「原样复制 `graph.getKeyStrategyMap()`，不改写」；§2.3-7、§5.4.4 三处论证段、P4′ 表行、§8 第 4 步同步重写 |
| 🔴 H2 | **「APPEND 必然翻倍」是过度推广，前提不成立** | 新增 P4‴ 实测 `checkpointMessages=2 rebuiltAfterInput=2 identical=true`：自建**空** `OverAllState` 后 `input(cp.getState())`，APPEND 基座为空 → 不翻倍。翻倍只发生在基座已含 messages 的路径（P4′ 实测 (b) `before=2, after=5`） | §5.4.4「关键结论」段收窄适用范围；新增「丢/重」三行对照表；P4′ 断言保留（`size()` 相等），但实现手段从「改策略」改为「空基座」 |
| 🟡 H3 | **P2a 落库兜底口径需复核** | 实测 `AGENT_MODEL_FINISHED` 帧存在（`帧数=1`），但 `NodeOutputMapper.roundFinishedText(NodeOutput)` 对该帧返回 `null`（探针改用 `((StreamingOutput<?>) f).message().getText()` 得空串）。说明该帧文本为空，**不能**当整轮回答兜底 | **✅ v3.14 已闭环**（P2a′）：工具轮帧文本为空**属正常**（该轮 `message` 只带 `tool_calls`、`content` 为空串），末轮答案帧携带全文。§7 落库口径不变：`roundFinishedText` 只对末轮答案帧生效，`buildResult` 的 `answer.length() > 0 ? answer : lastRoundText` 兜底成立 |
| 🟡 H4 | **P2b 两 hook `getOrder()` 均为 0** | `SkillsAgentHook.getOrder()=0`、`HumanInTheLoopHook.getOrder()=0`，**平序**。执行序不能靠 order 值区分 | **✅ v3.14 已闭环**（P2b 加强断言）：真正的排序主键是 **`HookPosition`**（`getHookPositions()` 从类上 `@HookPositions` 注解读取）——技能=`BEFORE_AGENT`、HITL=`AFTER_MODEL`，框架 `ReactAgent.filterHooksByPosition` 先按 position 分组、组内再按 `getOrder()` 稳定排序。两者 position 不同，**顺序与 hooks List 下标无关**，v3.13 的「依赖注册顺序」表述**有误**，已改 |
| 🟢 H5 | **P5′ 通过方式需写清** | 四个钩子（`loadedCheckpoints`/`insertedCheckpoint`/`updatedCheckpoint`/`releasedCheckpoints`）在**框架调度线程**内能读到租户上下文，但**前提是钩子内显式从 `rc.metadata` 取快照并 `apply()`**——探针首版只打印 ThreadLocal 残留，实测末两次 `tenantId=null`。补 apply 后全部 `tenantId=7, schema=tenant_7` | §5.4.3.2 与 §9 saver 行须写明：**每个钩子都要独立 apply/clear**，不能只在入口 apply 一次（调度线程与请求线程不同，且钩子调用点分散） |
| 🟢 H6 | **P7′ 复用语义已实证** | `挂起前=686fad89-…`、`续跑后=686fad89-…`、`same=true`、`injectedByRebuild=false`，确认复用首次 execution id，v3.7 修 G8 的结论正确 | 无需改动，P7′ 由「须打印验证」升级为「已实测通过」 |

**关键实测输出（供后续复现对照）**：

```
[P1]  frames=5 interruptionFrame=true lastType=...InterruptionMetadata; checkpointPresent=true modelCalls=1
[P2a] AGENT_MODEL_FINISHED 帧数=1 roundFinishedText=""
[P2a'] 各轮 AGENT_MODEL_FINISHED 文本=["", 最终回答：审批流程已完成]（工具轮空、答案轮全文 → 兜底可用）
[P2b] SkillsAgentHook.getOrder()=0 positions=[BEFORE_AGENT] | HumanInTheLoopHook.getOrder()=0 positions=[AFTER_MODEL]
[P2c] APPEND 策略下 REJECTED 后工具执行次数=0
[P2c] REPLACE 策略下续跑结果=FAILED: ClassCastException: RemoveByHash cannot be cast to Message
[P3'] checkpointPresent=true toolFeedbacks=1 resumeFlagOutcome=IllegalArgumentException: Human feedback metadata must be of type InterruptionMetadata.
[P4'] (a)after=3 (b)before=2,after=5 (c)before=2,after=5; appendKeysDelta={messages=0}
[P4''] 空Map续跑=ok,before=2,after=4,toolHits=0; 自建state+REPLACE续跑=FAILED: ClassCastException
[P4'''] checkpointMessages=2 rebuiltAfterInput=2 identical=true
[P5'] hookCalls 全部 tenantId=7, schema=tenant_7（含 apply 后）
[P7'] 挂起前=续跑后，same=true，injectedByRebuild=false
```

**未变更**：探针 13 项 / 实施前 12 项 / P0 10 项计数不变（P4‴/P4″ 是 P4′ 的**分解子探针**，不新增条目，与「第 2 步内含 P2a~P2d 四个子项」同口径）；§7 三十三类不变；§11 32 项不变；`ResumeStream` 5 字段不变。**本轮无新增类、无新增依赖**（探针测试类不计入生产类）。方案 C 主链路（图挂起 + 框架原生 HITL + `streamFromInitialNode` 续跑）**结论不变，仅 state 重建配方简化**。

### v3.13 → v3.14（闭环 §12 遗留的两项 🟡 待复核）

v3.13 登记了 H3（P2a 落库兜底口径）与 H4（P2b hook 定序）两项「待复核」。本轮补两个加强探针（`AgentFrameworkHooksProbeTest` 由 10 → 11 个 `@Test`，`Tests run: 11, Failures: 0, Errors: 0`）后**两项均闭环，且 H4 的 v3.13 表述被证伪**。

| 级别 | 项 | 实测 | 修订 |
|---|---|---|---|
| 🟢 H3′ | **P2a′ 证明落库兜底成立** | 跑一条不挂起的完整链路（工具轮 → 答案轮），逐帧取文本：`["", "最终回答：审批流程已完成"]`。工具轮 `AGENT_MODEL_FINISHED` 文本为空（该轮 `AssistantMessage.content=""`、只带 `tool_calls`），**末轮答案帧携带全文** | H3 由「待 Task 2 复核」改为「**已闭环**」。§7 落库口径**不变**：`roundFinishedText` 只对末轮答案帧生效，`buildResult` 的 `answer.length() > 0 ? answer : lastRoundText` 兜底可用；工具轮空文本是框架正常行为，不得据此判「无回答」 |
| 🔴 H4′ | **v3.13 的「依赖 hooks List 注册顺序」是错的** | 加强 P2b 断言实测：`SkillsAgentHook` → `getOrder()=0, positions=[BEFORE_AGENT]`；`HumanInTheLoopHook` → `getOrder()=0, positions=[AFTER_MODEL]`。字节码佐证：`ReactAgent.filterHooksByPosition` 先 `filter` 出同 position 的 hook，再 `list.sort(Comparator.comparingInt(...))` 按 `getOrder()` 稳定排序，最后把非 `Prioritized` 的追加在后。**position 是主键，`getOrder()` 只在同 position 内生效** | §2.4 P2b 行、§5.4.2 第 232 行、§12 H4 行三处全部改写：定序依据 = `HookPosition`（技能 `BEFORE_AGENT` / HITL `AFTER_MODEL`），两者分属不同阶段，**与 hooks List 注册顺序无关**；Task 3 装配**无需**为定序操心 |

**关键实测输出**：

```
[P2a'] 各轮 AGENT_MODEL_FINISHED 文本=["", 最终回答：审批流程已完成]
[P2b] SkillsAgentHook.getOrder()=0 positions=[BEFORE_AGENT] | HumanInTheLoopHook.getOrder()=0 positions=[AFTER_MODEL]
```

**未变更**：探针总表 13 项 / 实施前 12 项 / P0 10 项计数不变（P2a′ 是 P2a 的加强子探针，不新增条目）；§7 三十三类、§11 32 项、32 处签名影响、`ResumeStream` 5 字段全部不变。**本轮无生产代码改动、无新增依赖**，仅探针 + 文档。

### v3.14 → v3.15（Task 2 落地后的实证修订）

Task 2（租户 DDL 双轨）已实施完成，窄跑全绿 + `scripts/verify.sh` exit=0。本轮修订**全部由实码/实跑驱动**，无设计变更。

| 级别 | 项 | 实证 | 修订 |
|---|---|---|---|
| 🟡 H5 | **`TenantAwareDataSource` 不宜硬删** | 计划原写「workflow 侧删除」；实测该类在 workflow 侧被 `WorkflowGraphRegistry:190`、`TenantAwarePostgresSaver` 及两个测试引用，硬删会连带改多处并让历史分支/文档引用断裂 | 新类下沉到 `com.company.rag.tenant.db.TenantAwareDataSource`（**只依赖 `TenantContext`、不依赖 graph-core**，符合 tenant→common 依赖白名单）；workflow 旧类改为 `@Deprecated` 子类壳，**零重复实现**，`WorkflowGraphRegistry`/`TenantAwarePostgresSaver` 的 import 改指新包 |
| 🟡 H6 | **双轨 DDL 一致性测试必须跨模块** | `SchemaMigrationConfig` 在 bootstrap、`TenantServiceImpl` 在 tenant，且后者的两个 `build*Sql` 是**包私有**，tenant 模块内看不到前者 | 拆两份：bootstrap 侧（7 个 `@Test`）做跨模块双轨一致性 + `ADD COLUMN IF NOT EXISTS` 全覆盖 + 迁移语句逐条非空无残留占位符；tenant 侧（6 个 `@Test`）守新建租户半侧 + 占位符/索引前缀。**bootstrap 是唯一能同时看到两侧实现的模块** |
| 🟢 H7 | 占位符计数断言的可观测形式 | 实参在方法体内 `.formatted(...)`，外部不可见，「出现次数 == 实参个数」无法直接断言 | 改为两条等价断言：① 调用不抛异常（多参 → `MissingFormatArgumentException`）；② 无残留 `%s`/`%1$s`（少参）。两条合起来等价于计数相等 |
| 🟢 H8 | 索引集合断言口径 | `buildCreateIndexSql` 同段还含既有 `tool_approval_status`/`tool_approval_time` | 新索引改用 `containsAll` 包含性断言，不用集合相等；唯一性单独断言 `CREATE UNIQUE INDEX ... toolcall` + 列 `(tenant_id, tool_call_id)` |

**实测**：`TenantServiceImpl` 占位符 30/30（表）、28/28（索引）；tenant `Tests run: 8`、bootstrap `Tests run: 7`、workflow `Tests run: 14`，全 `Failures: 0, Errors: 0`；`scripts/verify.sh` exit=0。

**新增构建约束**：workflow 通过**仓库 jar** 依赖 tenant，跨模块改 tenant 后须先 `mvn -o -pl company-rag-tenant -am -DskipTests install`，否则窄跑 workflow 报 `ClassNotFoundException: com.company.rag.tenant.db.TenantAwareDataSource`（`-am` 只编不装）。

**未变更**：探针 13 项 / 实施前 12 项 / P0 10 项、§7 三十三类、§11 32 项、32 处签名影响、`ResumeStream` 5 字段、方案 C 主链路结论。**本轮无新增依赖**。

### v3.15 → v3.16（T4~T7 落地后的文档口径订正，无设计变更）

本轮修订**全部由实码回查驱动**：spec 的 DDL 计数停留在 Task 2 时点，T4 引入 `resume_epoch` 后未同步；另有一项验收口径需按实际验证层级下调。**不改任何代码**。

| 级别 | 项 | 实证 | 修订 |
|---|---|---|---|
| 🟡 I1 | **新列数是 8 不是 7**。spec 三处写「7 个新列」（§6.3-3 fail-fast 校验、§7-15 DDL 一致性、§9 测试行），漏了 T4 为修「决策延迟误杀」新增的 `resume_epoch` | 代码唯一来源 `SchemaMigrationConfig.java:310-312` 的 `TOOL_APPROVAL_NEW_COLUMNS` 实测 **8 项**：`tool_call_id`/`thread_id`/`approval_mode`/`resume_state`/`resume_attempts`/`resume_epoch`/`resume_started_at`/`query_text`；`ToolApprovalDdlConsistencyTest` 亦按 8 列断言且实跑绿 | 三处统一改为 **8 个新列**，显式点名 `resume_epoch`；**以代码为准，代码不改** |
| 🟡 I2 | **建表段占位符是 31 不是 30，合计新增是 12 不是 11**。§6.3 对照表与 §9 tenant 行均按「7 条 ALTER → 23+7=30、合计 +11」登记 | 实测 `TenantServiceImpl`：建表段 `:185-327` **31 个 `%s`**、实参 `:328-336` **31 个 `schemaName`**（成对成立，无 `MissingFormatArgumentException`）；索引段 `:364-389` **28 个**、实参 `:390-397` **28 个**（与 spec 预测一致）；建表段 `ADD COLUMN IF NOT EXISTS` 实测 **8 条** | 建表段 23 → **31**（+8）、索引段 24 → **28**（+4，不变）、**合计新增 12 个 `%s`**；§9 tenant 行同步为 31/+8/合计 12。**注**：v3.15 的「实测 30/30」是 Task 2 时点的真实值，非笔误，随 T4 失效 |
| 🟡 I3 | **§11-3 对 §7-33 五项断言的满足程度被高估**。§11-3 要求五项断言全绿，其中「流内异常不穿透」与「`finally` 清上下文」实际只有 **Service 层**等价断言 | `AgentApprovalResumeServiceTest.resume_appliesSnapshotForOwnQueriesAndClearsThreadContextOnExit`（`:427`）与 `resume_clearsThreadContextEvenWhenAuthorizationFails`（`:440`）覆盖 Service 侧；`ChatControllerResumeHttpTest` 现有 8 个用例（`:106` 跨租户 403、`:121` 跨用户 403、`:136` 单不存在 403、`:155` `query_text` 缺失 500、`:172` 熔断打开 200+body code、`:193` 池满 200+body code、`:207` 缺租户头 400、`:221` 透传鉴权信息）**全部集中在建流前两条出口**，**无任何**「流内异常不穿透到 `GlobalExceptionHandler`」或「端点返回后请求线程 `TenantContext` 已清理」的正向断言 | §11-3 追加执行口径说明：该两项表述为「**实质满足、两项子断言待补 Controller 层载体**」，**不得**称「§7-33 五项断言全绿」；缺口 `G-4` 保持打开，载体与补齐方案见计划文档 §23 v25 |
| 🟢 I4 | **§11-4 的 32 项未区分门禁归属**，易被读成「32 项每次推送前都已验证」 | 其中 §7-2/5/6/8/28/29/30 共 **7 项**载体是 Testcontainers 集成 IT，需 `-Pintegration-test` 才执行；日常 `scripts/verify.sh`（验收第 6 项门禁）不含集成 IT（T9 决策已登记于计划文档与灰度 runbook） | §11-4 追加门禁归属限定：该 7 项归**灰度前门禁**（`docs/deployment/agent-tool-approval-gray-release.md` 第 1.2 节白名单命令），其余 25 项由日常门禁覆盖；**32 项计数不变** |
| 🟢 I5 | **§7-10 / §7-11 各含一条「后半条」子断言无自动化载体**，条目本身以整体待验口径书写，易被读成已闭环 | §7-10 后半条「workflow 普通门节点 `.resume()` **不抛**」无载体（缺口 G-1，探针 `p3prime_resumePreconditionsAndResumeFlagBan` 只断言前半条）；§7-11 后半条「强行续跑时 `validateFeedback` 重新挂起且不重复落 PENDING 单」无载体（缺口 G-2，`ToolApprovalControllerTest` 两支只覆盖 `/decide` 的 400） | 两条项下各加缩进续行引用块，显式标注「当前无自动化载体」并绑定缺口编号 G-1 / G-2；**§7 三十三类计数不变** |

**未变更（显式登记，防被本轮改动误伤）**：探针总表 **13 项**、实施前探针 **12 项**、P0 **10 项**、§7 **三十三类**、§11 第 2~33 项共 **32 项**、签名影响 **32 处**、`ResumeStream` **5 字段**、方案 C 主链路结论、§12 历史修订记录内的原值（v3.7 修 R3 的 30/+7/+11、v3.14 修 X4 的「列数 6→7」均为**当时时点的真实结论，不回改**）。**本轮无代码改动、无新增依赖**。

### v3.16 → v3.17（缺口 G-1 ~ G-4 补测落地后的口径回升，无设计变更）

本轮修订**全部由实跑测试驱动**：v3.16 标注的四个断言缺口（G-1 ~ G-4）已在既有测试基座上补齐载体并做过红灯验证。
**不改任何生产代码**，只新增测试用例；§7 三十三类与各固定计数**全部不变**。

| 级别 | 项 | 实证（用例名 + 实跑结果） | 修订 |
|---|---|---|---|
| ✅ I6 | **G-1 关闭**（§7-10 后半条） | `AgentFrameworkHooksProbeTest.p3doublePrime_workflowPlainGateResumeFlagDoesNotThrow`：workflow 普通门节点 `.resume()` 不抛，与 `p3prime` 的 HITL「必抛」形成双向钉死。scoped 实跑 `Tests run: 12, Failures: 0, Errors: 0`，探针输出 `[P3''] gateHits=1 resumedOutputType=com.alibaba.cloud.ai.graph.NodeOutput` | §7-10 项下追加「v3.17 关闭 G-1」续行；该两项子断言均有载体 |
| ✅ I7 | **G-2 关闭**（§7-11 后半条） | `AgentApprovalResumeRealSaverIT.forcedResumeWithPartialFeedbackReSuspendsWithoutDuplicatingPendingRows`：真 saver + 真库，一轮两个 `tool_call` 落两张 `PENDING`；只决策一张后**绕过 `/decide` 400** 手工拼半批 `InterruptionMetadata` 强行续跑 → 末帧 `SUSPENDED`、无 `DONE`、工具命中数 `0`、审批单**行数 / `latestResumeEpoch` / 主键集合三者不变**、已批准单不被改写回 `PENDING`、未决策单保持 `PENDING`。scoped 实跑 `Tests run: 6, Failures: 0, Errors: 0` | §7-11 项下追加「v3.17 关闭 G-2」续行，并标注该载体属集成 IT、门禁归灰度前门禁 |
| ✅ I8 | **G-3 关闭**（§7-21 / §7-22 真库伪造） | `ToolApprovalConcurrencyIT.staleDecidedAtWithFreshResumeStartedAtIsNotReclaimed`（伪造 `decided_at = now() - 10 days`、`resume_started_at = now()`、`resume_state='RUNNING'`，回收后仍为 `RUNNING`）与 `zombieRunningRowBeyondResumeStartedAtThresholdIsMarkedFailed`（超时单打回 `FAILED`、新鲜对照单保持 `RUNNING`、`resume_attempts` 不递增、回收后可重新抢占）。scoped 实跑 `Tests run: 10, Failures: 0, Errors: 0`。**红灯验证**：把 `ToolApprovalRequestMapper.reclaimZombieResume` 的判定列整体替换为 `decided_at` 后两条同时转红（新鲜单被误杀 / 应命中的超时单未命中），`git checkout` 恢复后重跑转绿 | §7-22 项下追加「v3.17 关闭 G-3」续行，登记红灯验证方式，废除「SQL 文本等价替代」口径 |
| ✅ I9 | **G-4 关闭，撤销 I3 的下调口径**（§7-33③④ / §11-3） | `ChatControllerResumeHttpTest.resume_streamError_isSwallowedByOnErrorResume_andNeverReachesGlobalExceptionHandler`（Service 返回 `Flux.error` → 端点不产生 500、不落到 `GlobalExceptionHandler`）与 `resume_returns_clearsRequestThreadTenantContext_soNextReuseSeesEmptyContext`（端点返回后请求线程 `TenantContext` 为空，防 Tomcat 线程复用残留租户）。scoped 实跑 `Tests run: 11, Failures: 0, Errors: 0`。**红灯验证**：临时移除 `ChatController` 的 `onErrorResume` 与 `finally TenantContext.clear()` 等价保护后两条同时转红，随后恢复生产代码 | §11-3 追加「v3.17 撤销 I3」说明：§7-33 五项断言均有 Controller 层载体，「两项子断言待补 Controller 层载体」的表述自 v3.17 起失效 |

**门禁归属（新增限定，不改 32 项计数）**：G-2 与 G-3 的新增载体（`AgentApprovalResumeRealSaverIT`、`ToolApprovalConcurrencyIT`）均为 Testcontainers 集成 IT，需 `-Pintegration-test` 才执行，与 I4 已登记的 §7-2/5/6/8/28/29/30 同属**灰度前门禁**（runbook 第 1.2 节白名单命令）。I4 的「7 项」计数与「其余 25 项由日常门禁覆盖」的表述**暂不改动**，但需知悉：§7-11、§7-21、§7-22 三项的**补强证据**同样只能在灰度前门禁出示，日常 `scripts/verify.sh` 不执行。

**测试工程侧新发现（非设计缺陷，登记以防复发）**：

1. `AgentApprovalResumeRealSaverIT` 中 `mapperSession()` 必须用 try-with-resources 关闭，否则连接泄漏会把 Hikari 池耗尽，表现为**无关用例**报 `Connection is not available, request timed out after 30009ms` 与末帧 `ERROR`，极易误判为生产缺陷。
2. `ToolApprovalConcurrencyIT` 与共享 Testcontainers PG 上其他用例共存时，僵尸回收 SQL **按租户全量扫描、不带 `threadId`**，全局计数断言会被跨用例残留数据污染。G-3 断言已改为「以回收前 `staleRunningRows()` 做基线 + 按 `threadId` 归因」，后续新增用例须沿用该口径。

**未变更（显式登记）**：探针总表 **13 项**、实施前探针 **12 项**、P0 **10 项**、§7 **三十三类**、§11 第 2~33 项共 **32 项**、签名影响 **32 处**、`ResumeStream` **5 字段**、§6.3 的 DDL 计数（8 列 / 31 占位 / 28 占位 / 合计 12 个 `%s`）、方案 C 主链路结论、§12 历史修订记录内 I1~I5 的原值（I3 的「待补 Controller 层载体」为 **v3.16 时点的真实结论，不回改**，仅在 v3.17 追加撤销说明）。**本轮无生产代码改动、无新增依赖、无 DDL 改动**。

**仍打开的缺口**：**无未闭合的断言缺口或流程缺口**（2026-11-28 复核订正，原口径「G-5、P-1 ~ P-5、L-1 ~ L-7 仍打开」已过时）：

- **G-5 已闭合**：前端侧零依赖 JS 测试设施已建立（`frontend-tests/`，`node --test`，26 用例）并做过 4 组变异判别力，见计划文档 §27（v29）。**§7-14 整体仍为「部分」**：Vue 渲染与浏览器交互必须真机走查，属口径限定而非缺口。
- **P-1 ~ P-5 全部闭合**：P-1 = `promtool check rules` 实跑 `SUCCESS: 11 rules found`（§26 / v28）；P-2 = 多实例聚合口径实测钉死为 `max()`（§34 / v34）；P-3 = 集成测试 CI stage 落地（§35 / v35，**其「runner 是否提供 docker」的前提另见计划文档 §53~§55，已知红为刻意保留，不属 P-3 本身**）；P-4 = `*IT` 标签纪律改为 `scripts/check-it-tags.sh` 机器拦截并接入 `verify.sh`（§31 / v31）；P-5 = rerank 真机测试补凭证守卫（§31 / v31，经用户裁决）。
- **L-1 ~ L-7 是「已裁决不改」的行为遗留，不是「未闭合的缺口」**：§30（v30）逐条判定并给出重开条件，其中 L-3 / L-7 已于 §32（v32）关闭、L-6 已于 §33（v33）关闭；L-1 / L-2 / L-4 / L-5 维持「不改」。**这些条目一律不得表述为「已修复」**，需产品/运维口径确认后按各自重开条件跟踪。