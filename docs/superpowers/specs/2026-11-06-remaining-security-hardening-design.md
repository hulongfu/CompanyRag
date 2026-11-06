# 遗留安全收口（审批去轮询 / 下载限流 / 租户白名单 / Python 执行）— 设计文档

- 日期：2026-11-06
- 状态：设计待评审
- 范围：4 项"急需优化清单"中经代码核对后**尚未收口**的条目（#4 审批等待、#6 下载限流、#9 租户缺省策略、#11 Python 执行路径与技能只读）
- 不在本文范围：清单中已修复的 7 项（JWT 用途隔离、RagController 删除、prod SQL 日志、向量通道 fail-closed、CodeSearch fail-closed、SpEL 沙箱、Flyway 双轨合一）；技能执行沙箱化（模式 3，见 §6 演进章节，单独立项）

## 1. 背景与问题

原"急需优化清单"11 项经逐条代码核对，8 项已在 `49fc06c` / `5c089c0` / `36bef96` 等提交修复，剩余 4 项分三档：

| 档 | 条目 | 现状 | 真实缺口 |
|---|---|---|---|
| 部分完成 | #4 MCP 审批门 | 审批已下沉到 `AgentToolRegistry.executeTool:87-96`（MCP 绕过已修） | `ToolApprovalService.await:86-105` 仍 `while + Thread.sleep` 死等 |
| 部分完成 | #6 下载归属 | `DownloadFileController:91-100` 已做带 JWT 时的租户强校验 | 无频率限制，匿名爆破随机文件名无阻拦 |
| 部分完成 | #9 租户缺省 | 登录 `tenantIds.get(0)` 回落已删（`5c089c0`） | `TenantSchemaInterceptor:101-107` 仍静默落 public，与 `TenantSqlHelper` 抛异常语义并存 |
| 未处理 | #11 Python 隔离 | — | `ExecuteTool.java:62` 与 `application.yml:241` 硬编码宿主 Python 默认值；技能目录随镜像打包但属 appuser 可写 |

### 问题 A：审批等待靠 DB 轮询

`ToolApprovalService.await()`（ToolApprovalService.java:86-105）用 `while (now < deadline) { selectById(); Thread.sleep(pollIntervalMs); }`。`ApprovalProperties` 实测默认 `timeoutSeconds=300`、`pollIntervalMs=500` ⇒ **单次审批最多约 600 次 `selectById`**；并发审批时是对目标租户 schema 的持续查询压力。且人工 approve 后最坏还要等一个 `pollIntervalMs` 才被发现。

`application.yml:263-265` 的既有注释明确写着「⚠ 启用前必读：`await()` 为同步轮询阻塞，Agent 线程池有效并发=4，4 个并发待审批即阻塞后续请求。先完成审批门异步化改造再开启本开关」。

### 问题 B：下载接口 permitAll 且无频率限制

`SecurityConfig.java:152` 对 `/api/download/**` `permitAll`（供外链直链下载）。`DownloadFileController` 已做"带 JWT 则强校验 tenant-N 目录段"（:91-97），但匿名态仍是纯 capability URL：安全性完全依赖文件名 timestamp+随机段的不可猜测性。无频率限制 ⇒ 可在 24h 清理窗口内高速爆破/遍历文件名。

### 问题 C：租户上下文缺失时两套语义并存

`TenantSchemaInterceptor.applyTenantContext()`（:101-107）在 schema/tenantId 缺失时静默 `SET search_path TO public`，而 `TenantSqlHelper`、`TenantAwareJdbcTemplate`（:38-41）对同一情形直接抛异常。语义不一致会掩盖"本该 fail-closed 却静默落 public"的 bug。

**核对出的真实依赖面（清单未写全，直接抛异常会踩坏）**：走 public 的不止登录。`AuditLogAsyncWriter:51` 的 flush 跑在自建后台线程、**无 TenantContext**，正是靠"上下文缺失→public"这条路才能写 `public.audit_log`；`recordAsync` 是异步的，异常不会冒到业务线程，改抛异常会让**全系统审计静默失效**。`JwtAuthenticationFilter:91` 的 `tenantService.getById` 调用时 tenantId 已设但 schema 未设，也落 public.sys_tenant。

**已核实的白名单依据**：psql 实测 public schema 下**只有 4 张表**——`sys_user`、`sys_tenant`、`sys_user_tenant_rel`、`audit_log`，对应 Mapper 全在 `com.company.rag.tenant.mapper` 包。`vector_store`、`tool_approval_request` 等均只存在于 `tenant_*` schema。

### 问题 D：Python 解释器路径硬编码宿主默认值

`ExecuteTool.java:62` `@Value("${agent.python-exec-path:D:/uv_project/mcp-server-docker/.venv/Scripts/python.exe}")`、`application.yml:241` 同样带此默认值。部署环境若忘配 `PYTHON_EXEC_PATH`，会静默使用一个宿主机绝对路径：Linux 下该路径不存在导致技能必然失败（无提示），Windows 下可能命中非预期解释器。`Dockerfile:80` 的 `chown -R appuser:appgroup /app` 连带把技能目录 `/app/agent_skills` 变成 appuser 可写，被入侵的应用可篡改技能脚本。

## 2. 决策记录

| 决策点 | 结论 | 理由 |
|---|---|---|
| #4 审批等待形态 | **方案 A：DB 仍是唯一真相源，把 sleep 换成 `CountDownLatch` 可唤醒等待**，同步返回契约不变 | 真异步挂起（方案 B）要重做 `invokeTool` 的同步返回契约与工作流挂起-恢复语义，属独立子项目；审批门默认仍 false、并发未知，B 属过度设计。A 解决真实痛点（DB 轮询压力 + 唤醒延迟）且调用点零改动 |
| #4 与既有"开启前置条件"的关系 | **明确：方案 A 不解除该前置条件**，`AGENT_APPROVAL_ENABLED` 仍不具备开启条件 | `application.yml:263-265` 要求"先完成异步化再开启"，针对的是**线程占用**（有效并发 4，4 个待审批即阻塞后续请求）。A 只降低 DB 轮询压力与唤醒延迟，`await` 仍占住 Agent 线程，该阻塞特性未变。故 A 是"减少审批期间的 DB 负载"，不是"让审批门可安全开启"；后者仍需方案 B，另案 |
| #4 是否引入 Redis Pub/Sub | **不引入**，保留兜底轮询（间隔放宽至 2s）覆盖跨实例 | `company-rag-agent` 模块 pom 无 Redisson 依赖，为单实例部署引入跨实例广播属过度设计；兜底轮询保证跨实例正确性，代价仅是异实例审批延迟最多 2s |
| #6 限流实现 | **Caffeine 按分桶计数的 Filter**（无新依赖） | resilience4j 全局桶（方案 B）会让一个脚本刷下载挤掉所有人，对匿名接口是反向 DoS；Redisson 令牌桶（方案 C）为动态 key 每请求多一次 Redis 往返 |
| #6 分桶键 | 已登录 `auth:userId`、匿名 `anon:clientIp`，额度分离 | 分开防止攻击者借已登录 IP 的额度；匿名 10/min、已登录 60/min（能力 URL 场景正常会话仅下载数个文件，10/min 足够，爆破者正是匿名态） |
| #6 超限响应 | 429 + WARN 日志（带分桶标识，**不记文件全路径**） | 避免日志本身泄露租户文件路径 |
| #6 限流可信度 | 明确标注为"提高爆破成本 + 留痕"，**非硬边界** | `X-Forwarded-For` 可伪造，项目当前无独立反代，该头不可信；若接 Nginx 需在 Nginx 层做权威限流。写进注释防止后来人误当可靠防线 |
| #9 缺省策略 | **拦截器内按 Mapper 全限定类名精确白名单**（4 个），命中放行 public，其余抛异常 | 与 `TenantSqlHelper` 对齐 fail-closed；保留登录/审计写入的 public 必需通路 |
| #9 白名单用类名而非包前缀 | 用**精确全限定类名**，不用 `com.company.rag.tenant.mapper.` 前缀 | 清单原文建议"按 MappedStatement 前缀"，但包前缀意味着未来往该包塞一个租户业务 Mapper 就自动获得 public 通行权——正是本次要消灭的静默降级。精确类名让新增 Mapper 强制作者显式决策 |
| #11 Python 未配置行为 | **工具级 fail-closed**：启动 ERROR + 禁用 Python 执行（诊断命令不受影响），不阻断启动 | 启动 fail-fast（方案 B）会让不带该变量的测试上下文和临时实例全起不来。现网行为不变（compose `environment` 已覆盖 `PYTHON_EXEC_PATH=/usr/bin/python`，IDE 直跑读 `.env`） |
| #11 技能只读形态 | **`Dockerfile` 内置只读**（`chown root:root` + `chmod a-w`），不用 bind mount | 保持模式 1（技能随镜像发布）；Windows 宿主 bind mount 权限语义不可靠，且 `chown -R appuser /app` 会把技能目录改回可写，只读设置必须后置。挂载卷路线见 §6 |
| 技能架构（本轮） | 维持模式 1（COPY 进镜像） | 当前 9 技能 506K、页面导入未进需求池；模式 1 安全边界最完整（可溯源、可回滚、依赖锁定），改挂载卷是为未发生的需求提前牺牲可溯源性 |
| 依赖瘦身 / 分层 | **本轮不做**（用户明确不动 Dockerfile 依赖相关） | 镜像 1.94GB 的大头是 `requirements.txt` 90+ 包（多数技能未用），非技能脚本；作为独立优化另案 |

## 3. 设计

### 3.1 #4 审批等待去轮询（ToolApprovalService）

`await()` 改造，**调用方契约不变**（`AggregatedToolCallbackProvider:201-210` 与 `AgentToolRegistry:87-96` 两处调用点零改动）：

```
createRequest(): 插入 PENDING 后  → waiters.put(id, new CountDownLatch(1))
await(id):
  while (now < deadline):
    row = selectById(id)                    // DB 仍是唯一真相源
    if EXECUTED → return proceed
    if DENIED   → return deny
    latch = waiters.get(id)
    if latch != null: latch.await(pollIntervalMs)   // 可被唤醒，替代 sleep
    else:             Thread.sleep(pollIntervalMs)  // 兜底（异实例场景无本地 latch）
  超时 → deny(id, 超时); return deny
  finally: waiters.remove(id)               // 退出即清理，防泄漏
approve()/deny() 成功更新后 → waiters.get(id).countDown()
```

- `waiters` 用 `ConcurrentHashMap<Long, CountDownLatch>`，与现有 `mapper` 字段并列，无需新 bean。
- 兜底轮询间隔配置项从 500ms 调整为默认 2000ms（**`ApprovalProperties.pollIntervalMs` 默认值与 `application.yml:269` 的 `${AGENT_APPROVAL_POLL_INTERVAL:500}` 占位默认值需同步修改**，否则 yml 会把新默认值覆盖回 500），覆盖"审批请求打到另一实例、本实例无 latch"的情形。
- 同实例 approve 因 countDown 即时唤醒，延迟从"最多一个轮询间隔"降为近零。
- **同步更新 `application.yml:263-265` 的"启用前必读"注释**：本次改造降低了审批期间的 DB 轮询负载，但 `await` 仍占用 Agent 线程、"有效并发 4"的阻塞特性未变，该开启前置条件依然成立（解除需方案 B）。注释与实际语义必须一致，否则后来人会把 A 当成 B 直接开开关。
- 超时收敛逻辑（`deny(requestId, msg)`）与幂等/并发（原子条件更新）完全不动。

### 3.2 #6 下载限流（DownloadRateLimitFilter）

新增 `company-rag-web`（或 bootstrap）下 `DownloadRateLimitFilter extends OncePerRequestFilter`，`SecurityConfig` 中 `addFilterAfter(..., JwtAuthenticationFilter.class)`——**必须在 JWT 过滤器之后**才能读到认证状态区分匿名/登录。

- 计数容器：`Cache<String, AtomicInteger>`，`expireAfterWrite(2min)` + `maximumSize(10_000)` 防膨胀。
- key：已登录 `auth:{userId}`、匿名 `anon:{clientIp}`。
- clientIp 取法沿用 `AuditLogAspect:82-91`：`X-Forwarded-For` 首段 → `X-Real-IP` → `getRemoteAddr`。
- 额度配置项：`app.download-rate-limit.anonymous-per-minute`（默认 10）、`authenticated-per-minute`（默认 60）。
- 超限：`response.setStatus(429)` + `log.warn` 带分桶标识（不含文件路径），**不放行到 controller**。
- 依赖：`company-rag-bootstrap`/`web` 需显式声明 `com.github.ben-manes.caffeine:caffeine`（版本由 Spring Boot BOM 管），当前仅 `company-rag-rag` 显式声明。属编译期显式化，非新增第三方库。

### 3.3 #9 租户缺省白名单（TenantSchemaInterceptor）

`applyTenantContext()` 的"场景 2（上下文缺失）"分支改为：

```
if (schema 缺失 || tenantId 缺失):
    mapperClass = ms.getId() 去掉末尾方法名后的全限定类名
    if SYSTEM_MODE_MAPPERS.contains(mapperClass):   // 精确匹配
        SET search_path TO public; SET app.tenant_id = 0     // 登录/审计写入/sys_tenant 通路
    else:
        throw IllegalStateException(租户上下文缺失且非系统模式 Mapper，拒绝执行)
```

`SYSTEM_MODE_MAPPERS`（不可变 Set，精确全限定类名）：

```
com.company.rag.tenant.mapper.UserMapper
com.company.rag.tenant.mapper.TenantMapper
com.company.rag.tenant.mapper.UserTenantRelMapper
com.company.rag.tenant.mapper.AuditLogMapper
```

- 场景 1（上下文齐全→租户 schema）逻辑不变。
- 已核对不受影响：`WorkflowReconcileJob:64-95` 显式 set/clear（走场景 1）；`McpHealthScheduler` 不碰 DB；`SchemaMigrationConfig` 用原生 JDBC 不经 MyBatis。

### 3.4 #11 Python 路径 fail-closed + 技能目录只读

**改动 1（去硬编码默认值）**：
- `ExecuteTool.java:62` → `@Value("${agent.python-exec-path:#{null}}")`
- `application.yml:241` → `python-exec-path: ${PYTHON_EXEC_PATH:}`

**两处必须同时判空，否则去掉默认值会引入 NPE 与误导性报错（核对到的真实故障点）**：

1. `isPythonExecutable():736` — `return lower.equals(pythonExecPath.toLowerCase());`，`pythonExecPath` 为 null 时**直接 NPE**。该方法被 `classify():225` 调用，而 `classify` 在 `executeCommand` 主链路上 ⇒ 未配置时任何命令都会抛 NPE，连 `ls` 也一起挂。修法：`pythonExecPath != null && lower.equals(...)`。
2. `normalizePythonPath():751` — `pythonExecPath + " " + scriptAndArgs`，null 会被拼成字面量 `"null ..."`，再经 classify 落到 UNKNOWN 分支，返回"命令不在白名单"——**fail-closed 生效但原因完全误导**，运维无法定位是配置缺失。

因此在 `executeCommand()` 中 `normalizePythonPath(command)`（:166）**之前**插入显式前置检查，位置在白名单校验 `rejectUnsafePath`（:161-166）之后：

```java
if ((pythonExecPath == null || pythonExecPath.isBlank()) && looksLikePythonCommand(command)) {
    log.warn("未配置 agent.python-exec-path，拒绝执行 Python 命令：{}", command);
    recordExecuteAudit(command, "拒绝：Python 执行未启用");
    return "错误：Python 技能执行未启用（未配置 agent.python-exec-path）";
}
```

`looksLikePythonCommand(command)` 取首 token（经 `unquote`）后判断是否为 `python`/`python3`/含 `python.exe`/以 `python3?w?` 结尾——即 `isPythonExecutable` 的语义，但不依赖 `pythonExecPath`。放这个位置是为了让拒绝路径仍走既有审计（`recordExecuteAudit`），与其他拒绝分支一致。只读诊断命令（`ls`/`cat`/`pwd`/`echo`）不经过此检查，不受影响。

`@PostConstruct`：`pythonExecPath` 为空 → 打一条 ERROR「未配置 agent.python-exec-path，Python 技能执行已禁用」，让配置缺失在启动期就可见，而非等到首次调用。

**改动 2（技能目录只读）**：`Dockerfile` 在 `chown -R appuser:appgroup /app`（第 80 行）**之后**追加一层：

```dockerfile
RUN chown -R root:root /app/agent_skills && chmod -R a-w /app/agent_skills
```

root 属主 + 去写位后，以 appuser（UID 1000）运行的应用即使被写入也无法篡改技能脚本。顺序是关键：若置于 `chown -R appuser /app` 之前会被后者覆盖回可写。

**已知行为变化（不可回避，需接受）**：`agent_skills/skill-creator` 的用途是"创建/修改技能"，技能目录转只读后，它在生产容器内**无法再把新技能写进技能目录**。这与模式 1 的前提一致——技能变更等同一次代码发版，本就不该在运行期发生。技能内容仍可由 `read-document`/`file-manager` 正常**读取**（`a-w` 去的是写位，读权限保留）；`file-manager` 的 `write`/`write-large` 实测目标为 `D:/output`、`shared` 等外部路径，不写技能目录，不受影响。若将来要让 skill-creator 在生产真正产出技能，那是模式 3 的范畴（导入→审核→落库），不在本文。

### 3.5 不做的事

- 不改 `AGENT_APPROVAL_ENABLED` 默认值（仍 false；绕过既已修复，开关是否打开属运维决策，不在本次）。
- 不引入 Redis Pub/Sub、不引入技能热加载、不改 `FileSystemSkillRegistry` 的启动期一次性扫描。
- 不动 `requirements.txt`、不做依赖分层（本轮明确排除）。
- 不做技能执行沙箱容器（模式 3，见 §6）。

## 4. 验收标准

**#4（`ToolApprovalServiceTest`，窄范围单跑）**
1. approve 后 `await` 在远小于一个轮询间隔内返回 proceed（证明走唤醒而非 sleep）。
2. 无本地 waiter（模拟异实例）时，兜底轮询仍能读到 EXECUTED 收敛。
3. 超时仍收敛为 DENIED，`waiters` 无残留（`await` 返回后 map 不含该 id）。

**#6（新增 `DownloadRateLimitFilterTest`）**
4. 匿名同一 IP 第 11 次请求返回 429，前 10 次放行。
5. 已登录用户不受匿名额度约束（`auth:userId` 独立计数）。
6. 计数窗口过期后恢复放行（用 Caffeine `expireAfterWrite` + 可控时钟或直接断言 key 结构）。

**#9（`TenantSchemaInterceptorTest`）**
7. 白名单 Mapper（`AuditLogMapper`）无上下文 → 放行 public（审计写入不被破坏，回归保护）。
8. 非白名单 Mapper（如 `DocumentMapper`）无上下文 → 抛 `IllegalStateException`。
9. 上下文齐全时仍走租户 schema（回归）。

**#11（`ExecuteToolTest` + 镜像验证）**
10. `pythonExecPath` 为空时，Python 命令返回禁用提示且不执行；`ls` 等诊断命令仍放行。
11. `docker build` 后 `docker exec company-rag-app ls -la /app/agent_skills` 属主为 root、appuser 无写位；`docker exec ... touch /app/agent_skills/x` 失败。

**范围声明**：仅跑上述受影响的测试类（`mvn -pl <module> -Dtest=<类> test`），不跑全仓套件。

## 5. 附带发现

- **`FileSystemSkillRegistry` 启动期一次性扫描**（`AgentFactory.java:94-97`）：技能目录在构造时扫一次，无运行期刷新入口。这直接决定了"改挂载卷"当前只能让启动时读到新技能，运行中丢技能进卷不生效——是 §6 模式 2/3 的前置依赖。
- **镜像 1.94GB 的体积大头是 Python 依赖而非技能脚本**：技能脚本仅 506K，`requirements.txt` 90+ 包（含 pymupdf/pandas/numpy/pillow 等大编译产物，且多数技能未 import）。"技能变多→镜像变大"的直觉方向对、对象错。作为独立优化项，本轮不动。

## 6. 技能架构演进（模式 2/3 的触发条件与影响）

当前为**模式 1**：技能 `COPY` 进镜像，走 git→审查→CI→镜像→部署，天然只读、可溯源、可回滚、依赖锁定。

| 模式 | 触发条件 | 关键影响 / 前置依赖 |
|---|---|---|
| 模式 2：挂载卷（`:ro`） | 技能数量增长到"每次加技能都发版"不可接受，但技能仍由开发/运维添加、Linux 宿主 | ① 只读保护改由 `:ro` 挂载提供，本文 §3.4 的 `chmod` 与挂载二选一；② **必须先解决 §5 的启动期一次性扫描**，否则换卷不重启不生效；③ 信任边界从 git 审查转移到"谁能写那个目录" |
| 模式 3：技能存 DB/对象存储 + 沙箱执行 | 需要**页面上导入技能**（多租户自助） | ① 挂载卷是全实例共享一份，无法做租户级技能隔离，与本项目 Schema 级多租户冲突，故模式 2 不够用；② 页面上传脚本 = 不可信代码，`#11` 中列为中期的**独立执行容器（无网络 + cgroup 限额）从可选变必须**；③ 需热加载且按租户过滤；④ 依赖仍不能复用宿主 Python，须随技能预置基础镜像或沙箱内锁定。**单独立项，不并入本 spec** |

**Python 环境结论**：模式 1/2/3 下，生产均不把"复用宿主 Python"作为方案——依赖装在镜像/沙箱镜像内以保自包含与可回滚。本地开发可用本机 Python（`PYTHON_EXEC_PATH` 指 `D:\programFile\Python\python.exe` 并在其中装好技能依赖），这是模式 1 的标准本地形态。生产若要"少构建"，正解是"预装依赖的版本化 base 镜像"，属依赖分层优化，与本轮排除项同类，另案。
