# Agent 工具审批（异步 HIP）灰度放开 runbook

> 适用范围：`agent.approval.*` 从默认关闭（`false`）放开到生产可用的全过程。
> 依据：`docs/superpowers/plans/2026-11-11-agent-tool-approval-async-hip.md`
> （§14 v16 真机走查、§20 v22 审批中心页走查、§21 v23 门禁归属决策）。
> 本文所有指标名、阈值、配置项、行为结论均来自代码与实跑，不含推测。

---

## 0. 一句话结论

开关 `agent.approval.enabled` 默认 `false`（`application.yml:271`）。放开前必须完成
第 1 节全部前置检查；放开按「单租户试点 → 观察窗口 → 全量」三档推进，
每档的进入/退出条件见第 3 节。**回滚不是「关掉开关就完事」，见第 5 节。**

---

## 1. 放开前置检查清单（逐项打勾，缺一不得放开）

### 1.1 环境前置

```bash
# Docker 守护进程必须在运行。审批域 IT 用 Testcontainers 自起 PG，
# 不依赖本机 docker-pgvector-1(5433)，但 Testcontainers 本身要连 Docker。
docker info >/dev/null && echo "docker OK" || echo "Docker 未运行 —— 门禁无法执行"
```

若 Docker 未起，Testcontainers 的报错形如
`Could not find a valid Docker environment` / `DockerClientProviderStrategy` 找不到环境，
**这是环境问题，不是审批逻辑缺陷**，不要去查审批代码。

### 1.2 灰度前门禁（T9 决策：集成 IT 在此强制执行，日常 verify.sh 不含）

**必须执行的命令（审批域限定版，已实跑通过）**：

```bash
cd D:/tmp/CompanyRag
JAVA_HOME=D:/programFile/java/jdk-17 \
  D:/programFile/java/apache-maven-3.6.3/bin/mvn -o \
  -Dmaven.repo.local=D:/programFile/ai-repository \
  -Pintegration-test \
  -pl company-rag-agent,company-rag-rag,company-rag-web,company-rag-workflow -am \
  -Dtest='ToolApproval*IT,AgentApproval*IT,TenantAgentIsolationIT,JsonGraphWorkflowIT,WorkflowDefinitionDdlIT,DocumentPublishApprovalPipelineIT' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

**2026-11-25 实跑结果**（cwd `D:/tmp/CompanyRag`，`real 1m52.773s`，`BUILD SUCCESS`）：

| 模块 | IT 类 | Tests run | 结果 |
| --- | --- | --- | --- |
| document | `DocumentPublishApprovalPipelineIT` | 8 | 绿 |
| agent | `AgentApprovalResumeRealSaverIT` | 5 | 绿 |
| agent | `ToolApprovalConcurrencyIT` | 8 | 绿 |
| rag | `AgentApprovalResumeFallbackGateIT` | 2 | 绿 |
| workflow | `JsonGraphWorkflowIT` | 4 | 绿 |
| workflow | `WorkflowDefinitionDdlIT` | 4 | 绿 |
| web | `TenantAgentIsolationIT` | 4 | 绿 |

合计 35 例，`Failures: 0, Errors: 0, Skipped: 0`。

> 该表是 2026-11-25 的快照，用例数会随后续提交增长（1.3 记录了 2026-11-26 同一批 IT 已为 38 例
> 及其成因），比对结果时以「Failures/Errors 为 0」为准，不要拿用例总数当固定基线。

> 日志里出现 `PostgresSaver -- error executing command` +
> `PSQLException: ERROR: permission denied for schema tenant_appr_saver_it` 属**预期输出**：
> `AgentApprovalResumeRealSaverIT:103` 用非特权应用身份连接，该报错正是被测行为的证据之一。
> 不要因它判定失败，判定只看 surefire 计数与 `BUILD` 结果。

### 1.3 整模块放开（P-5 已修复；四模块联合已实跑通过）

**历史症状**：直接用「`-Pintegration-test` 不加 `-Dtest`」的整模块放开时，`company-rag-rag`
会因 `SiliconFlowRerankClientIntegrationTest` 报

```
IllegalStateException: Unable to find a @SpringBootConfiguration by searching packages upwards from the test.
```

而 **BUILD FAILURE**。该类当时带 `@IntegrationTest`（含 `@SpringBootTest`）却无可用
`@SpringBootConfiguration`，属早于本方案的历史遗留缺陷（引入自 `be06da60`，因默认
`excludedGroups=integration-test` 从未被执行过，缺陷长期不可见）。

**已修复（P-5 关闭）**：该类不再起 Spring 容器 —— 被测对象本就只是一个由
`RerankConfigProperties` 构造的 `RestClient`，故改为直接 new；并加类级
`@EnabledIfEnvironmentVariable`，未配置真实 `SILICONFLOW_API_KEY`（未设置，或值等于
yml 占位符 `default_siliconflow_api_key`）时整类**跳过**而非失败。三态实测：

| 环境 | 结果 |
|------|------|
| 无 `SILICONFLOW_API_KEY` | `tests=4 skipped=4 failures=0`，EXIT=0 |
| 值为占位符 `default_siliconflow_api_key` | 同上（负向预查生效，不会拿占位符打真机） |
| 假的 `sk-…` 值 | `skipped=0 errors=4`（`401 Unauthorized`）—— 证明守卫确有放行能力，不是永久跳过 |

**修复后的实跑范围（2026-11-26 已补齐四模块联合）**：

- 单模块（P-5 关闭当轮）：`company-rag-rag` 整模块放开，`Tests run: 222, Failures: 0, Errors: 0, Skipped: 4` / **BUILD SUCCESS**。
- **四模块联合放开（本轮实跑，此前的限定已撤销）**：

```bash
cd D:/tmp/CompanyRag
JAVA_HOME=D:/programFile/java/jdk-17 \
  D:/programFile/java/apache-maven-3.6.3/bin/mvn -o \
  -Dmaven.repo.local=D:/programFile/ai-repository \
  -Pintegration-test \
  -pl company-rag-agent,company-rag-rag,company-rag-web,company-rag-workflow -am test
```

2026-11-26 08:36~08:38 实跑：**BUILD SUCCESS，`Total time: 02:44 min`**，`-am` 带入的 9 个模块
surefire 汇总 **合计 1309 例，Failures: 0，Errors: 0，Skipped: 11**：

| 模块 | tests | failures | errors | skipped |
|---|---|---|---|---|
| common | 88 | 0 | 0 | 0 |
| tenant | 121 | 0 | 0 | 7 |
| document | 127 | 0 | 0 | 0 |
| agent | 371 | 0 | 0 | 0 |
| mcp | 17 | 0 | 0 | 0 |
| mcp-client | 30 | 0 | 0 | 0 |
| rag | 225 | 0 | 0 | 4 |
| workflow | 145 | 0 | 0 | 0 |
| web | 185 | 0 | 0 | 0 |

11 例 skipped 全部可解释、且都不是审批域：`RlsIsolationTest` 6 例 + `AuditLogTenantIsolationIT`
1 例（均为 `@EnabledIfSystemProperty(named="it.pg", matches="true")`，未传 `-Dit.pg`）、
`SiliconFlowRerankClientIntegrationTest` 4 例（无真实 key，P-5 守卫按设计跳过）。

`*IT` 实际执行 8 个类、**38 例全绿**：`DocumentPublishApprovalPipelineIT` 8、
`AgentApprovalResumeRealSaverIT` 6、`ToolApprovalConcurrencyIT` 10、
`AgentApprovalResumeFallbackGateIT` 2、`JsonGraphWorkflowIT` 4、`WorkflowDefinitionDdlIT` 4、
`TenantAgentIsolationIT` 4，另有白名单 `AuditLogTenantIsolationIT` 1 例按设计跳过。

> 与 1.2 的 35 例差异说明（不是回归）：1.2 那张表是 2026-11-25 的快照，此后
> `a81b456` / `ed01f37` 给 `AgentApprovalResumeRealSaverIT`（5→6）与
> `ToolApprovalConcurrencyIT`（8→10）补过用例，故同一批 IT 现为 38 例。

**结论**：整模块放开（去掉 `-Dtest`）已实跑通过，1.2 的 `-Dtest` 白名单版**不再是因为
「联合放开没验证过」才保留**。两者现在的区别只是范围与耗时：白名单版只跑审批链路相关 IT
（约 1m50s），整模块放开跑全部 1309 例（约 2m44s）。按 1.2 的 T9 决策，日常仍可用白名单版做
门禁；整模块放开版已具备作为放开前最终验证的资格。

真机 rerank 的 `latency < 5000ms` 断言只在配了真实 key 时才会执行，属外网链路粗筛，
**不是性能 SLA**，不得作为性能结论引用。

### 1.4 可观测性前置

本机 PATH 里没有 `promtool`，但本地已有 `prom/prometheus:v2.53.1` 镜像，可直接借用其中的
`promtool` 二进制。用 stdin 管道喂规则文件，可绕开 Docker Desktop 目录共享未授权的问题：

```bash
# cwd = 仓库根目录
docker run -i --entrypoint promtool prom/prometheus:v2.53.1 \
  check rules /dev/stdin < prometheus-rules.yml
```

**已实跑（v28 轮次，exit=0；L-7 加规则后本轮复跑，同为 exit=0）**：

```
Checking /proc/self/fd/0
  SUCCESS: 12 rules found
```

12 条 = 可用性 2 + 性能 2 + 容量 2 + **审批域 6**（`prometheus-rules.yml`，v28 时为 11 条/审批域 5，
本轮为 L-7 退化分支新增 `CompanyRagApprovalToolCallIdMissing` 后复跑），
即审批域 6 条告警的 PromQL 语法、`for` 时长格式、annotation 模板函数全部通过校验。

**判别力已验证**（对规则文件做临时变异、经管道送容器，仓库文件零改动）：

| 变异 | 结果 |
| --- | --- |
| `agent_approval_pending > 10` 改成非法操作符 `~*` | `FAILED: could not parse expression: parse error: unexpected character: '~'`，exit=1 |
| 审批组名改成与 `company-rag-availability` 重复 | `FAILED: groupname ... is repeated in the same file`，exit=1 |
| `for: 5m` 改成 `for: 5xx` | `FAILED: unknown unit "xx" in duration "5xx"`，exit=1 |
| annotation 里 `humanizePercentage` 改成不存在的函数 | `FAILED: function "humanizeBogus" not defined`，exit=1 |
| 删掉某条 alert 的 `expr` 字段 | `FAILED: field 'expr' must be set in rule`，exit=1 |

> 🔴 **promtool 的能力边界（必须在放开前用另一条命令兜住）**：把指标名改成根本不存在的
> `agent_approval_pending_TYPO`，promtool **仍然返回 `SUCCESS: 11 rules found`、exit=0**
> （11 为 v28 变异当时的规则条数，本轮新增 L-7 告警后为 12，不影响该结论）。
> 它不连接任何数据源，无法发现「规则引用的指标从未被应用暴露」——而这恰恰是审批告警
> 唯一会**静默永久失效**的形态。该盲区由 `scripts/check-alert-metrics.sh` 对着真实
> `/actuator/prometheus` 端点兜住（v28 起该脚本的抽取正则已扩到 `agent_approval_*`，
> 此前只匹配 `rag_*`，审批域 7 个指标家族完全不在其覆盖面内）。放开前必须补跑：
>
> ```bash
> bash scripts/check-alert-metrics.sh http://localhost:9081/actuator/prometheus
> # 期望 exit=0；exit=2 端点不可达；exit=3 存在规则引用但端点未暴露的指标
> ```
>
> 本轮**未执行**该命令：应用未运行（`curl` 实测 `HTTP=000`，脚本按设计返回 exit=2）。
> 静态对账已做过一轮并通过：规则里 8 个 `agent_approval_*` 引用名（v28 时为 7 个，本轮新增
> `agent_approval_toolcall_id_missing_total`），与
> `ToolApprovalMetrics` 的 Micrometer 注册名（点分名转下划线 + Timer/DistributionSummary
> 的 `_seconds_sum/_count`、`_sum/_count` 后缀；新 counter 为
> `agent.approval.toolcall.id.missing` → `agent_approval_toolcall_id_missing_total`）逐一对上，
> 无缺失。新 counter 在 `ToolApprovalMetrics` 构造期预注册且该 bean 无开关条件，端点必然暴露。

---

## 2. 配置开关与调整影响面

配置前缀 `agent.approval`（`company-rag-bootstrap/src/main/resources/application.yml:271~283`）。

| 配置项 | 环境变量 | 默认值 | 调整影响面 | 回滚值 |
| --- | --- | --- | --- | --- |
| `enabled` | `AGENT_APPROVAL_ENABLED` | `false` | 总开关。关→新请求一律不挂起（`ToolApprovalService.needsApproval:273` 直接返回 false） | `false` |
| `high-risk-tools` | `AGENT_APPROVAL_HIGH_RISK_TOOLS` | `execute` | 高危工具名逗号清单，与工具自身 `requiresApproval()` 取并集（`ToolApprovalService:276`）。**收窄它就是收窄审批覆盖面** | `execute` |
| `timeout-seconds` | `AGENT_APPROVAL_TIMEOUT` | `120` | PENDING 未决策即自动转 DENIED；同时是同步通道阻塞上限。**调小会让人工来不及决策**（审批中心页走查实测：人工停顿超过该值单就被超时拒绝） | `120` |
| `max-resume-attempts` | `AGENT_APPROVAL_MAX_RESUME_ATTEMPTS` | `3` | 同一审批轮次（按 `resume_epoch` 划断）的续跑重试上限。改后前端判定同步跟随：该值已由 `/decision` 下发 `maxResumeAttempts`（§20 v22 修复），前端不再硬编码 | `3` |
| `resume-zombie-minutes` | `AGENT_APPROVAL_RESUME_ZOMBIE_MINUTES` | `5` | `RUNNING` 超过该时长打回 `FAILED` 并放行二次续跑。**必须大于续跑流总超时**，否则续跑还在进行就被判僵尸、放行第二条续跑 → 高危工具重复执行 | `5` |

> 灰度期建议只动 `enabled`，其余各项保持默认。动 `resume-zombie-minutes` 前必须
> 先确认续跑流总超时是多少，二者关系反了就是数据正确性事故。

---

## 3. 灰度节奏（三档）

### 第 1 档：单租户试点

- **进入条件**：第 1 节全部通过。
- **做法**：仅试点租户走 `X-Tenant-Id`，确认该租户的高危工具确实会挂起、
  审批中心页（`/approval-center`）能看到并决策。
- **观察**：`agent_approval_requests_created_total{mode="graph"}` 必须**增长**。
  不增长说明高危工具集合为空：集合来源是 `agent.approval.high-risk-tools`
  （默认 `execute`，`application.yml:277`）与工具自身的 `requiresApproval()`
  （`ToolApprovalService:276`），且总开关关闭时恒为空集（`AgentApprovalToolRegistry:45~47`）。
- **退出（进入第 2 档）**：试点租户完成至少一轮完整的「挂起 → 决策 → 续跑 → `EXECUTED`」，
  且第 4 节指标无异常。
- **回滚条件**：出现任何一次「批准后工具未执行」或「同一工具重复执行」。

### 第 2 档：观察窗口

- **进入条件**：第 1 档退出条件达成。
- **做法**：放开到目标租户批次，观察**至少 2 个完整业务高峰**。
  `agent_approval_pending` 由收敛器每 30s 刷新（`ToolApprovalMetrics` 注释），
  观察窗口必须显著长于 30s 才有意义。
- **退出**：窗口内 6 条审批告警均未触发，且无 §4.2 的人工待办残留。
- **回滚条件**：`CompanyRagApprovalResumeFailing`（critical）触发。

### 第 3 档：全量

- **进入条件**：第 2 档窗口干净。
- **注意**：全量后仍需保留第 4 节的人工巡检，审批链路是**人在环**的，
  指标绿不等于有人在看审批单。

---

## 4. 观察窗口看什么

### 4.1 指标健康区间

指标由 `ToolApprovalMetrics` 注册，标签只有 `mode` / `decision` / `outcome`
（**严禁**加 tenantId/userId/threadId/工具名，会造成无界基数并把租户标识外泄到可抓取序列）。

| 指标（Prometheus 名） | 含义 | 健康 | 异常表现 → 处置 |
| --- | --- | --- | --- |
| `agent_approval_requests_created_total{mode}` | 待审批单创建数（按通道） | 随流量平稳增长 | `mode="graph"` 恒 0 → 高危工具集合为空，检查 `high-risk-tools` 配置与工具 `requiresApproval()`；陡增 → 模型在反复重试同一工具，先查执行失败原因（§19 技能脚本路径类问题就表现为审批单增殖） |
| `agent_approval_decisions_total{decision}` | 生效决策数 | `approved`/`rejected` 为主 | `decision="timeout"` 占比 > 0.5（告警 `CompanyRagApprovalTimeoutRateHigh`）→ 审批基本没人看，链路形同虚设，先解决值班而非调参 |
| `agent_approval_pending` | 当前 PENDING 总数，收敛器每 30s 刷新 | < 10 | > 10 持续 5m（`CompanyRagApprovalBacklogHigh`）→ 审批积压，120s 后会被自动拒绝 |
| `agent_approval_wait_duration_seconds_{sum,count}` | PENDING 落单 → 决策落地均时 | 均值 < 60s | 均值 > 60（`CompanyRagApprovalWaitTooLong`）→ 等待已被超时截断，等价于「审批没人及时看」 |
| `agent_approval_resume_attempts_{sum,count}` | 续跑尝试次数分布（已按 `resume_epoch` 划断） | 均值 ≈ 1 | 均值 > 2（`CompanyRagApprovalResumeAttemptsHigh`）→ 同一轮真在反复失败，查 checkpoint 与工具执行日志 |
| `agent_approval_resume_outcome_total{outcome}` | 续跑结果 | `success` 为主 | `failed` 10m 内 ≥ 3（critical）→ 用户侧表现为「批了但没执行」，**立即回滚** |
| `agent_approval_toolcall_id_missing_total` | GRAPH 放行缺 `toolCallId`、退化为按工具名匹配的次数（§30 L-7，与 warn 日志同源） | **恒 0**（探针已证明生产路径预期不触发） | 出现任意一次即触发 `CompanyRagApprovalToolCallIdMissing` → 拦截器装配或上游框架行为已变，放行精度降级（同名工具后续调用可能被前一次批准覆盖），立即排查，不得当噪声忽略 |

> 🔴 多实例下 `agent_approval_pending` 的聚合方式未定（T1 遗留）：该 gauge 由收敛器刷新，
> 多实例部署时是各实例各自上报还是取其一，**未验证**。多实例环境看这条指标前先确认口径，
> 否则可能把「N 倍重复计数」当成积压，或相反。

### 4.2 放开前必须清掉的人工待办

- ~~`promtool check rules prometheus-rules.yml` 未执行~~ → **已执行并通过**（v28，见 1.4：
  当时 `SUCCESS: 11 rules found`，含审批域 5 条；判别力已用 5 组变异验证。
  L-7 新增 counter 告警后本轮复跑为 `SUCCESS: 12 rules found`，含审批域 6 条）。
  **但其盲区未闭合**：1.4 红框里的 `scripts/check-alert-metrics.sh` 仍需对着运行中的
  应用补跑一次（本轮应用未启动，脚本返回 exit=2）。指标名写错 promtool 查不出来。
- 多实例下 `agent_approval_pending` 聚合口径未确认（见 4.1）。
- 若环境里存在**放开前遗留的 PENDING 审批单**，必须人工清理或决策掉，理由见 5.2 节。

---

## 5. 回滚步骤

### 5.1 关开关

```bash
AGENT_APPROVAL_ENABLED=false   # 然后重启应用
```

开关生效范围（代码事实）：

- `ToolApprovalService.needsApproval:273` 返回 false → **新请求不再挂起**，工具直接执行。
- `AgentApprovalToolRegistry:46` 返回空集 → 高危工具集合为空。
- `ToolApprovalConverger.start():80` 不启动调度器。
- `CheckpointReclaimJob.start():91` 不启动调度器。

### 5.2 关开关后已挂起的单会怎样（关键，别踩）

**已存在的 PENDING / APPROVED 单不会因为关开关而消失，且不会被自动收敛**：

- 超时收敛器随开关一起停掉 → **残留 PENDING 单成为孤儿**，既不会转 DENIED，
  也不会被清理，审批中心页会一直显示它们。
- 决策与续跑链路**不受开关约束**（`AgentApprovalResumeService` 不读该开关）→
  已挂起的轮次仍可以被 decide 并 resume 续跑。这是有意保留（不丢用户已发起的请求），
  但意味着**回滚不等于停止处理**。

因此回滚必须做完这两步，不能只改环境变量：

1. **处理残留单**：对每个租户 schema，把仍为 `PENDING` 的审批单人工决策掉
   （拒绝并写清原因），或在确认无业务影响后按单清理。
   查：`SELECT id, tenant_id, thread_id, tool_name, status, requested_at
   FROM tool_approval_request WHERE status='PENDING' ORDER BY requested_at;`
   （列名是 `requested_at`，本表**没有** `created_at`/`updated_at`；
   另需 `SET app.tenant_id` 或用 schema 全限定名，否则 FORCE RLS 下查不到也删不掉。）
   走查环境可用 `scripts/walkthrough-resume-flow.sh --clean-only [--apply]` 按
   租户 + 状态 + 年龄 + threadId 四条件精确清理，见计划文档 §28。
2. **确认无进行中的续跑**：`resume_state='RUNNING'` 的单在关开关后不再被僵尸回收，
   会永久停在 `RUNNING`。需人工核对其真实结局后再改状态。

### 5.3 用户侧表现

- 关开关前已挂起、尚未决策的会话：聊天页会一直等待（决策已无人处理，超时收敛已停），
  需提示用户重新发起。
- 关开关后新发起的请求：高危工具不再询问，**直接执行**。
  这是回滚的主要风险面——若回滚原因是「误拦正常工具」，可接受；
  若原因是「重复执行高危工具」，则关开关等于放弃这道门，必须同时用
  高危工具集合配置收窄范围，而不是只关总开关。

### 5.4 checkpoint

`CheckpointReclaimJob` 停启由开关控制（`:91`）。关开关后不再回收挂起轮次的 checkpoint。
本方案未实现「关开关时批量清理 checkpoint」，**残留 checkpoint 需人工评估**：
留着不丢数据但占存储，删掉则那些 threadId 无法再续跑。默认建议保留待观察，
不要为了「干净」直接删。

---

## 6. 已知缺口（不得省略、不得粉饰）

以下条目在放开决策时必须被知晓，其中多数**不是**本方案的代码缺陷，而是验证覆盖或流程约束缺口：

1. **§7 三十三类不得表述为「全部通过」**。计划文档 §13/:299 的纪律仍然有效。
2. **依赖 `-Pintegration-test` 的条目默认门禁不执行**（T9 决策 B：归灰度前门禁）。
   仓库无 CI，「灰度前必跑」目前是**流程约束而非技术约束**——靠人执行本文，不是靠机器拦。
3. **`-Pintegration-test` 是标签级放开**：任何人新增未打 `integration-test` 标签的 `*IT`，
   会进默认 `mvn test` 并尝试起容器而断构建。该约束**已由 `scripts/check-it-tags.sh` 机器校验**
   并接入 `scripts/verify.sh`（P-4 关闭），不再只靠 `pom.xml` 注释与人工遵守。
4. ~~`SiliconFlowRerankClientIntegrationTest` 是坏测试，会让整模块放开恒定失败~~
   → **P-5 已关闭**（见 1.3）：改为不起容器 + 凭证守卫跳过。
   ~~但**四模块联合放开未据此重跑**~~ → **已重跑并通过**（2026-11-26，见 1.3：
   四模块联合 + `-am`，1309 例 / Failures 0 / Errors 0 / Skipped 11，BUILD SUCCESS，
   `*IT` 38 例全绿）。1.2 的 `-Dtest` 白名单版仍保留，但保留理由已改为「范围更小、更快」，
   不再是「联合放开未验证」。
5. **审批中心页走查未覆盖**：`doc`/`flow` Tab 的非空渲染、`showDocDetail` 弹窗、
   以及「同一轮多 tool_call」的多行整批决策（真实链路本轮只产生 1 个 tool_call，
   多行分组仅有单测覆盖）。
6. **§7-13 口径限定**：高危工具集合若为空（`high-risk-tools` 配成空且无工具自报
   `requiresApproval()`），审批链路不会被触发。第 3 节第 1 档的
   「`mode="graph"` 计数必须增长」就是为抓这个。
7. **只读诊断命令（`ls`/`cat`/`dir`）仍按 cwd 基准**（§19 🟡 2），模型对它们用
   「项目根相对」写法会失败并可能重试，表现为审批单增殖。
8. **`toolStatusText` 的 APPROVED 分支在审批中心页不可达**（§20 🟡 1，`/pending` 服务端
   强制 `status=PENDING`），该文案未经真机验证。
9. **前端权限判定依赖可篡改的 `localStorage.role`**（§20 建议 2）。服务端有
   `@PreAuthorize` 兜底，属体验层问题，但审计时不要把它当访问控制。

---

## 7. 门禁命令的长期改进建议

1. 引入 CI runner，把第 1.2 节的限定版命令放进 CI——CI 有隔离环境承载 Docker 成本。
2. 在 CI 就绪前，**不要**把 `-Pintegration-test` 塞进 `scripts/verify.sh`：
   该脚本 `:7` 承诺的是「只编译并测试有改动的模块」的最快反馈，塞进去会让每次窄改动
   都要起 Docker，且无 Docker 的环境直接断构建。
3. ~~给 `*IT` 打标签加一道静态检查~~ → **已落地（P-4）**：`scripts/check-it-tags.sh`
   已接入 `scripts/verify.sh`，第 6 节第 3 条从人工约束变为机器约束。
   退出码 2 专门表示「扫描失效」（扫描根不存在或一个 `*IT.java` 都没找到），
   与「全部合规」严格区分，避免检查本身悄悄失效。
