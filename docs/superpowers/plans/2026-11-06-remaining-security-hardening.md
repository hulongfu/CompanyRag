# 遗留安全收口（审批去轮询 / 下载限流 / 租户白名单 / Python fail-closed）— 实施计划

Spec: `docs/superpowers/specs/2026-11-06-remaining-security-hardening-design.md`
验证策略：窄范围——只跑改动/新增的测试类（`mvn -o -q -pl <module> test -Dtest=<类>`），不跑全仓套件。

## 改动清单

| 文件 | 改动 |
|---|---|
| `company-rag-agent/.../approve/ToolApprovalService.java` | 加 `waiters` map；`createRequest` 放 latch、`await` 用 `latch.await` 替代 sleep、`finally` remove；`approve/deny` 判空唤醒 |
| `company-rag-agent/.../config/ApprovalProperties.java` | `pollIntervalMs` 默认 500 → 2000 |
| `company-rag-bootstrap/.../resources/application.yml` | `:270` `poll-interval-ms` 默认 500→2000；`:262-266` 启用前必读注释同步；`:241` 去 python 默认值；`app` 段加 `download-rate-limit` |
| `company-rag-bootstrap/.../resources/application-dev.yml` | `:127` `poll-interval-ms` 默认 500→2000（**漏此处即回退**） |
| `company-rag-web/.../web/filter/DownloadRateLimitFilter.java`（新增） | Caffeine 固定分钟桶限流 |
| `company-rag-web/.../web/config/DownloadRateLimitProperties.java`（新增） | `app.download-rate-limit` 额度绑定 |
| `company-rag-bootstrap/.../config/SecurityConfig.java` | `addFilterAfter(downloadRateLimitFilter, JwtAuthenticationFilter.class)` |
| `company-rag-web/pom.xml` | 显式声明 `caffeine`（版本由 BOM 管，与 `company-rag-rag/pom.xml:59-62` 同型） |
| `company-rag-tenant/.../interceptor/TenantSchemaInterceptor.java` | `applyTenantContext` 签名加 `ms`；场景 2 改精确类名白名单，未命中抛异常 |
| `company-rag-agent/.../tool/ExecuteTool.java` | `:62` 去默认值；`:736` 判空（承重）；`normalizePythonPath` 三处拼接判空；插入未配置预检；`@PostConstruct` 打 ERROR |
| `Dockerfile` | `chown -R appuser:appgroup /app`（`:80`）**之后**追加技能目录只读层 |
| `company-rag-agent/src/test/.../approve/ToolApprovalServiceTest.java` | 追加 5 条唤醒/兜底/无残留/无 waiter 不抛用例 |
| `company-rag-web/src/test/.../web/filter/DownloadRateLimitFilterTest.java`（新增） | 额度、分桶隔离、跨桶恢复、epochMinute 语义 |
| `company-rag-tenant/src/test/.../interceptor/TenantSchemaInterceptorTest.java`（新增） | 白名单放行、非白名单抛、场景 1 回归、namespace 推导回归 |
| `company-rag-document/src/test/.../pipeline/DocumentMapperFailClosedTest.java`（新增） | 文档 Mapper 无上下文即拒绝（用 `.class.getName()` 拼 FQN） |
| `company-rag-document/src/test/.../pipeline/PipelineStepExecutorTemplateTest.java` | 追加 Step 内 `TenantContext.getSchema()` 非 null 探针 |
| `company-rag-agent/src/test/.../tool/ExecuteToolTest.java` | 追加 `pythonExecPath` 为空时的拒绝与 `ls` 放行用例 |

## 前置决策（已定，实施时不再讨论）

1. **不引入 Redis Pub/Sub、不做真异步挂起**。`company-rag-agent` pom 无 Redisson；跨实例正确性由兜底轮询（2s）覆盖。`AGENT_APPROVAL_ENABLED` 默认仍 false，本次**不解除**"先异步化再开启"的前置条件（`await` 仍占 Agent 线程、有效并发 4）。
2. **限流用 Caffeine 固定窗口，不用 resilience4j**。后者是全局桶，对 permitAll 的下载接口是反向 DoS。XFF 可伪造 ⇒ 本限流定位是"提高爆破成本 + 留痕"，**必须在类注释写明非硬边界**，防后来人当可靠防线。
3. **白名单用精确全限定类名，不用包前缀**。包前缀意味着往 `tenant.mapper` 塞一个租户业务 Mapper 就自动获得 public 通行权，正是要消灭的静默降级。
4. **Python 用工具级 fail-closed，不做启动 fail-fast**。后者会让不带该变量的测试上下文与临时实例全起不来。
5. **技能维持模式 1**（COPY 进镜像）；不动 `requirements.txt`、不做依赖分层、不做沙箱容器（spec §6 另案）。

---

## 任务顺序（TDD）

### Task 1 — 红：`ToolApprovalServiceTest` 追加 5 条

沿用现有测试风格（Mockito mock Mapper，不依赖 DB）。`props.setPollIntervalMs(...)` 由各用例按需自设：常规用例沿用 `setUp` 的 10ms 短间隔，只有下面第 1 条为验证唤醒而专门调大。

1. `await_whenApproved_wakesUpFarFasterThanPollInterval`：设 `pollIntervalMs=5000`，另一线程 200ms 后 `approve(id)`；断言 `await` 在 **1s 内**返回 proceed。若仍走 sleep 分支，最快也要 5s ⇒ 该断言是"唤醒生效"的主证据。
2. `await_noLocalWaiter_fallsBackToPolling`：不进 `createRequest`（map 无 latch），mock `selectById` 首次返回 PENDING、第二次返回 EXECUTED；断言仍能收敛 proceed（证明兜底轮询路径未被删）。
3. `await_timeout_deniesAndRemovesWaiter`：`timeoutSeconds=0`（或极小）+ 先 `createRequest`；断言返回 deny、`mapper.update` 被调用收敛 DENIED，且 `waiters` 不含该 id（用 `ReflectionTestUtils.getField` 取 map 断言）。
4. **`approve_whenNoWaiter_doesNotThrow`**：不 `createRequest` 直接 `approve(id)`（mock 返回 `rows=1`）；断言不抛异常且返回 true。**这条锁死跨实例 NPE**，是本次最容易写错的一处。
5. 同理 `deny_whenNoWaiter_doesNotThrow`。

跑 `mvn -o -q -pl company-rag-agent test -Dtest=ToolApprovalServiceTest` → 1/3/4/5 红。

### Task 2 — 绿：latch 唤醒

- 字段：`private final ConcurrentHashMap<Long, CountDownLatch> waiters = new ConcurrentHashMap<>();`
  **注释必须写明不变式**："latch 由 `createRequest` 创建、仅由 `await` 的 `finally` 移除；调用方必须 `createRequest → await` 配对，否则该 id 的 latch 永不移除。"
- `createRequest`：`mapper.insert(req)` 之后 `waiters.put(req.getId(), new CountDownLatch(1));`
- `await`：**只替换循环体内的等待语句，其余骨架一律保留**——`while (System.currentTimeMillis() < deadline)`、循环开头的 `selectById`、`EXECUTED → return proceed`、`DENIED → return deny`、单不存在 deny、循环结束后 `timeoutSeconds` 到期的 `deny` 收敛（`:106-109`），全部不动。只把 `Thread.sleep(props.getPollIntervalMs())` 换成下面这段：

```java
CountDownLatch latch = waiters.get(requestId);
try {
    if (latch != null) {
        latch.await(props.getPollIntervalMs(), TimeUnit.MILLISECONDS);
    } else {
        Thread.sleep(props.getPollIntervalMs());   // 兜底：异实例审批由本实例轮询发现
    }
} catch (InterruptedException e) {
    Thread.currentThread().interrupt();
    return ApprovalVerdict.deny("等待被中断");
}
```

  `try/finally` 的 `try` 必须**包住整个 `while` 循环**（不是只包住这段等待语句），否则超时 `deny` 收敛路径与中断提前 return 都会漏掉 `remove`，在 map 里留下永久残留的 latch。另注意 `latch.await(timeout)` **必须带超时**，否则同实例误唤醒/无审批时会永久挂死。

  > **完整 `await` 重构骨架（实现以此为准）**：切勿只把上面片段塞进原 `while` 内部的 `try`（那样 `finally` 在第一次 `latch.await` 返回后就 `remove`，后续迭代拿到 null 退回 sleep，丢失中途即时唤醒）。正确做法是把 `try` 上移到包住整个 `while`，`finally` 放在 `while` 之外、`超时 `deny` 之前：

```java
public ApprovalVerdict await(Long requestId, String toolName) {
    long deadline = System.currentTimeMillis() + props.getTimeoutSeconds() * 1000L;
    try {
        while (System.currentTimeMillis() < deadline) {
            ToolApprovalRequest row = mapper.selectById(requestId);
            if (row == null) {
                log.warn("[APPROVAL] 审批单不存在 id={}", requestId);
                return ApprovalVerdict.deny("审批单不存在");
            }
            if (ToolApprovalStatus.EXECUTED.equals(row.getStatus())) {
                return ApprovalVerdict.proceed();
            }
            if (ToolApprovalStatus.DENIED.equals(row.getStatus())) {
                return ApprovalVerdict.deny(row.getResult());
            }
            CountDownLatch latch = waiters.get(requestId);   // 循环体内取，允许 createRequest 晚于 await 启动
            if (latch != null) {
                latch.await(props.getPollIntervalMs(), TimeUnit.MILLISECONDS);
            } else {
                Thread.sleep(props.getPollIntervalMs());     // 兜底：跨实例审批由本实例轮询发现
            }
        }
    } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return ApprovalVerdict.deny("等待被中断");
    } finally {
        waiters.remove(requestId);                           // 移除由 await 独家负责，approve/deny 不 remove
    }
    // 超时：直接收敛为 DENIED（沿用 :106-109 原逻辑，位于 finally 之后）
    String msg = timeoutMessage(props.getTimeoutSeconds());
    deny(requestId, msg);
    return ApprovalVerdict.deny(msg);
}
```

  骨架与 `:85-109` 逐行对齐（`ToolApprovalStatus.` 全限定、日志文案、`timeoutMessage` 均保持原样），仅新增 `try/finally` 与 latch 分支，可直接照抄后编译。超时 `deny` 落在 `finally` **之后**，此时本线程的 latch 已被移除，`deny` 内的 `waiters.get` 拿到 null 直接跳过 countDown —— 正确，等待方就是本线程且已放弃。
- `approve` / `deny` 的 `if (rows > 0)` 块内：

```java
CountDownLatch latch = waiters.get(id);
if (latch != null) {
    latch.countDown();   // 只唤醒不 remove：移除由 await 的 finally 独家负责
}
```

  **不要用 `computeIfPresent`/`remove`**：approve 抢先 remove 会让尚未进入 `latch.await` 的等待线程退回 sleep 兜底，白丢同实例即时唤醒。重复 countDown 幂等。
- `ApprovalProperties.pollIntervalMs` 默认 2000，并同步 `application.yml:270` 与 `application-dev.yml:127` 的占位符默认值（**三处，profile yml 会静默覆盖 Java 默认值**）。
- 同步改写 `application.yml:262-266` 的"启用前必读"注释：说明本次已把同步轮询改为 latch 唤醒（DB 负载显著下降、同实例近零延迟），但 `await` **仍占用 Agent 线程、有效并发 4 未变**，"先完成异步化再开启"的前置条件依然成立。

重跑 Task 1 → 绿。

### Task 3 — 红：`DownloadRateLimitFilterTest`（新增）

`OncePerRequestFilter` 可脱离 Spring 直接单测（`MockHttpServletRequest/Response` + `MockFilterChain`）。注入 `LongSupplier minuteProvider` 以便推进时钟。

> 依赖前提（已核实，无需改 pom）：`company-rag-web` 未声明 `spring-boot-starter-test`，但 `company-rag-common/pom.xml:29-32` 以 **compile scope** 引入它（注释写明是为 `@IntegrationTest`），经 `tenant/rag/agent → common` 传递而来，故 JUnit/Mockito/`spring-test`（`MockHttpServletRequest`）在 web 测试类路径可用——`ToolApprovalControllerTest` 即为此形态。

1. 匿名同 IP 同分钟：前 10 次 `chain` 被调用，第 11 次 `response.getStatus()==429` 且 `chain` **未**被调用。
2. 已登录（`SecurityContextHolder` 塞 `UsernamePasswordAuthenticationToken`）不受匿名额度约束：`auth:userId` 独立计数，11 次仍放行。
3. 跨分钟桶恢复：同一 IP 打满 10 次后，把 `minuteProvider` 推进 1，第 11 次恢复放行。
4. **`epochMinute` 语义回归**：mock 时钟从 `epochMinute=X` 推进到 `X+60`（模拟跨小时，如 10:00→11:00），断言额度恢复。若实现误用 `LocalDateTime.now().getMinute()`（0–59 循环），同一"0"桶会跨小时碰撞 ⇒ 本条失败。

跑 → 编译失败 = 红。

### Task 4 — 绿：`DownloadRateLimitFilter` + 注册

- 位置 `com.company.rag.web.filter.DownloadRateLimitFilter`（与 controller 同模块，bootstrap 依赖 web 故可注入）。
- **必须标 `@Component`**（`@Slf4j @Component @RequiredArgsConstructor extends OncePerRequestFilter`，与 `JwtAuthenticationFilter:23-26` 完全同型），否则 `SecurityConfig` 构造注入拿不到 bean、启动即失败。
  标了 `@Component` 会被 Spring Boot 额外自动注册成 servlet 级 filter，形成"安全链内 + servlet 级"两条路径，但**不会重复计数**：普通 Filter bean 的自动注册顺序是最低优先级，排在 `springSecurityFilterChain` 之后，而 `OncePerRequestFilter` 用请求属性去重，第二条路径直接跳过 ⇒ 实际只在安全链内（JWT 之后）执行一次。全仓无 `FilterRegistrationBean`（已核实），`JwtAuthenticationFilter` 长期就是这套写法，**不需要** `setEnabled(false)` 之类的额外注册类。此结论仍需在 Task 10 用一次真实下载实测确认。
- `Cache<String, AtomicInteger> hits = Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(60)).maximumSize(10_000).build();`
- **key = `{auth|anon}:{userId|clientIp}:{epochMinute}`**，其中

```java
long epochMinute = minuteProvider.getAsLong();   // 默认实现：System.currentTimeMillis() / 60_000L
```

  **绝不可用 `LocalDateTime.now().getMinute()`**（值域 0–59 是"小时内序号"，10:00 与 11:00 同 key ⇒ 额度跨小时碰撞失效）。类注释写明这一点。
  `minuteProvider` 是**为可测性而注入的接缝**：生产默认值直接写成字段初始值 `private LongSupplier minuteProvider = () -> System.currentTimeMillis() / 60_000L;`（配一个包级 setter 或构造重载供测试推进时钟），**不要**额外造一个 `@Bean LongSupplier`——全仓无同类裸 `LongSupplier` bean，凭空引入反而增加理解成本。
- 身份判定：`SecurityContextHolder` 取 `SecurityUser`，有则 `auth:userId`（额度 60），无则 `anon:clientIp`（额度 10）。clientIp 取法照抄 `AuditLogAspect:82-91`（XFF 首段 → X-Real-IP → getRemoteAddr）。
- 超限：`response.setStatus(429)` + `log.warn` 带分桶标识（**不含文件路径**，防日志泄露租户文件位置），**不放行 chain**。
- `DownloadRateLimitProperties`（放 `com.company.rag.web.config`）：**必须 `@Data @Component @ConfigurationProperties(prefix = "app.download-rate-limit")` 三件套**，与 `ApprovalProperties:12-14`、`KeywordSearchProperties:13-15` 同范式——本仓库无 `@EnableConfigurationProperties`，只写 `@ConfigurationProperties` 不会注册成 bean。启动类 `@ComponentScan(basePackages = "com.company.rag")` 覆盖 `web.filter` / `web.config`，无需额外扫描配置。字段 `anonymousPerMinute=10`、`authenticatedPerMinute=60`；`application.yml` 的 `app:` 段（`:275` 起）加对应两项，风格对齐既有 `app.code-search.src-base`。
- `SecurityConfig`：`.addFilterAfter(downloadRateLimitFilter, JwtAuthenticationFilter.class)`——**必须在 JWT 之后**才能读到认证状态。
- `company-rag-web/pom.xml` 加 caffeine（无 version，BOM 管），与 `company-rag-rag/pom.xml:59-62` 同型。属编译期显式化，非新增第三方库。

重跑 Task 3 → 绿。

### Task 5 — 红：`TenantSchemaInterceptorTest`（新增）

`InnerInterceptor` 的 `beforeQuery` 需 mock `Executor` + `MappedStatement`。用 `ArgumentCaptor<String>` 捕获 `Statement.execute(...)` 的 SQL 文本来断言走向。

> **切入点（已读实现后确定，`TenantSchemaInterceptor:72-113`）**：SET 语句走的是 `executor.getTransaction().getConnection()` → `connection.createStatement()` → `stmt.execute(String)` 三级链，故必须 mock `Executor` / `SpringManagedTransaction`（或 `Transaction`）/ `Connection` / `Statement` 四层，`ArgumentCaptor` 挂在 `Statement.execute` 上。
> **两个会让测试假绿的坑**：① `:84-86` 在 `connection == null` 时**直接 return**，mock 若漏桩 `getConnection()` 返回 null，所有 SQL 断言都会因"从未调用"而静默通过 ⇒ 每条用例必须额外 `verify(stmt, atLeastOnce()).execute(captor.capture())`；② `:109-112` 只捕 `SQLException` 并重包成 `IllegalStateException`，白名单分支新抛的 `IllegalStateException` 不被它吞掉、可正常向上传播，所以 `assertThrows` 断言的是**自己抛的那个**（用 message 含 `ms.getId()` 区分），别只断言异常类型。

1. `whitelistMapper_withoutContext_usesPublic`：`ms.getId()` = `com.company.rag.tenant.mapper.AuditLogMapper.insert`，`TenantContext` 清空 → 捕获到 `SET search_path TO public`，不抛。**这条保护后台审计写入不被打死**。
2. `nonWhitelistMapper_withoutContext_throws`：`ms.getId()` = `com.company.rag.document.mapper.DocumentMapper.selectById` → 抛 `IllegalStateException`。
3. `contextPresent_usesTenantSchema`：set schema/tenantId → `SET search_path TO tenant_x, public` + `SET app.tenant_id = 1001`（场景 1 回归）。
4. **namespace 推导回归**：对现存 4 个系统 Mapper，用 `ms.getId()` 形式字符串（`类FQN + "." + 方法名`）断言推导结果**恰等于**白名单 4 项。把"namespace = 接口 FQN"约定钉进测试。
5. **文档管线上下文不变式**（拆到 Task 6.5，放 document 模块）：本模块只保留"白名单外 Mapper 无上下文即拒绝"的通用能力断言（用例 2），跨模块的 FQN 断言留在这里会退化成硬编码字符串，无法随 Mapper 改名失效。

跑 → 编译/断言失败 = 红。

### Task 6 — 绿：拦截器白名单

- **前置改动**：`applyTenantContext(Executor)` 签名不含 `ms`，必须改为 `applyTenantContext(Executor executor, MappedStatement ms)`，并同步 `beforeQuery:59` 与 `beforeUpdate:64` 两处调用点。**先做这步再接白名单**，否则无处取 `ms.getId()`。
- 类常量：

```java
private static final Set<String> SYSTEM_MODE_MAPPERS = Set.of(
        "com.company.rag.tenant.mapper.UserMapper",
        "com.company.rag.tenant.mapper.TenantMapper",
        "com.company.rag.tenant.mapper.UserTenantRelMapper",
        "com.company.rag.tenant.mapper.AuditLogMapper");
```

- 场景 2 分支：取 `ms.getId()` 最后一个 `.` 之前的部分作为 Mapper 类名；命中白名单 → 保持现状 `SET search_path TO public` + `SET app.tenant_id = 0`；否则 `throw new IllegalStateException("租户上下文缺失且非系统模式 Mapper，拒绝执行 SQL：" + ms.getId())`。
- 注释写清两件事：① "id 去末尾方法名 = 接口 FQN"仅在 namespace 为接口 FQN 时成立，失配方向是白名单不命中→抛异常（**fail-closed 侧**，不是误放行）；② `app.tenant_id = 0` 的既有约束——实测 `public.audit_log` 只有 GRANT（`sql/init.sql:76`）、全仓无 audit_log 的 `CREATE POLICY`，故不会被 RLS 过滤；**若将来给 public 表加 RLS 需复查此常量**。
- 白名单理由须在注释中点名三个消费方：`JwtAuthenticationFilter:91`（sys_tenant 反查）、`AuditLogAsyncWriter:51`（后台线程无上下文写 audit_log）、`ToolApprovalConverger:86-88`（调度线程故意无上下文反查 schema→tenant）。删任一项都会打死对应链路。

重跑 Task 5 → 绿。

### Task 6.5 — 文档管线上下文不变式（放 document 模块，不在 tenant 模块）

spec 验收第 12 条要钉的是"**文档 Mapper 调用发生在场景 1**"这一事实。跨模块断言放 tenant 测试里只能硬编码 FQN 字符串（document 依赖 tenant，反向不可依赖），改名即静默失效，故落在 document 侧：

1. 新增 `company-rag-document/src/test/java/com/company/rag/document/pipeline/DocumentMapperFailClosedTest.java`：直接 `new TenantSchemaInterceptor()`，用 **`DocumentMapper.class.getName() + ".selectById"`**（同理 `DocumentChunkMapper`、`DocumentPipelineStateMapper`）作 `ms.getId()`，`TenantContext.clear()` 后断言 `beforeQuery` 抛 `IllegalStateException`。用 `.class.getName()` 而非字面量，Mapper 改名/移包时测试自动跟随，不会退化成假绿灯。
2. 在既有 `PipelineStepExecutorTemplateTest` 追加探针用例：向 `runSteps` 注入一个断言型 Step，在其 `execute()` 内断言 `TenantContext.getSchema() != null`，把"所有 Step 内 Mapper 调用都发生在 `snapshot.apply()` 之后"钉进测试。若将来有人在 `apply()` 之前插入 Mapper 调用，本条与第 1 条共同在 CI 暴露，而不是线上炸。

跑 `mvn -o -q -pl company-rag-document test -Dtest=DocumentMapperFailClosedTest,PipelineStepExecutorTemplateTest` → 两条都应绿（第 1 条若在 Task 6 落地前先写则应为红：当前场景 2 静默落 public、不抛）。

### Task 7 — 红：`ExecuteToolTest` 追加未配置场景

现有 `setUp` 固定注入 `pythonExecPath`，新增用例需单独构造实例：

1. `pythonExecPathBlank_rejectsPythonCommand`：`pythonExecPath=null`（或 `""`），`executeCommand("python scripts/x.py")` → 返回含"未启用"的提示，不含 Traceback/NPE。
2. **`pythonExecPathBlank_stillAllowsDiagnosticCommand`**：`executeCommand("ls")` → **不抛异常**、正常返回或给出白名单类提示。这条同时锁死 `:736` 判空——若无承重 fix，`ls` 走 `rejectUnsafePath:160 → classify:225 → isPythonExecutable:736` 直接 NPE，本条以 NPE 失败。
3. `normalizePythonPath_whenPathNull_doesNotPrefixLiteralNull`：断言返回值不含 `"null "` 前缀。

跑 → 红（预期 1、2 NPE）。

### Task 8 — 绿：Python fail-closed

- `ExecuteTool.java:62` → `@Value("${agent.python-exec-path:#{null}}")`；`application.yml:241` → `python-exec-path: ${PYTHON_EXEC_PATH:}`。
- **fix 1（承重）** `isPythonExecutable():736` → `return pythonExecPath != null && lower.equals(pythonExecPath.toLowerCase());`
- **fix 2（非承重）** `normalizePythonPath():751/758/766` 三处 `pythonExecPath + " " + ...` 前判空，未配置时原样返回命令。字符串拼接不会 NPE，但会把命令拼成 `"null x.py"` 扭曲报错原因。
- **预检**插在 `executeCommand()` 中 `rejectUnsafePath`（调用点 `:160`）之后、`normalizePythonPath`（`:168`）之前：

```java
if ((pythonExecPath == null || pythonExecPath.isBlank()) && looksLikePythonCommand(command)) {
    log.warn("未配置 agent.python-exec-path，拒绝执行 Python 命令：{}", command);
    recordExecuteAudit(command, "拒绝：Python 执行未启用");
    return "错误：Python 技能执行未启用（未配置 agent.python-exec-path）";
}
```

  `looksLikePythonCommand` 取首 token（经 `unquote`）判断 `python`/`python3`/含 `python.exe`，**不得依赖 `pythonExecPath`**。位置必须在 `rejectUnsafePath` 之后以复用既有审计出口；且其正确性**依赖 fix 1 先落地**（`rejectUnsafePath` 内部已 `classify → :736`），顺序不可反。
- `@PostConstruct`（当前类无该 import，需新增）：未配置时打 ERROR「未配置 agent.python-exec-path，Python 技能执行已禁用」。
- 已知边界（写进注释，不扩启发式）：`env python x.py` 首 token 非 python，会绕过预检、在 `rejectUnsafePath` 的 UNKNOWN 分支以"命令不在白名单"被拒——fail-closed 仍成立，仅文案不指向配置缺失。

### Task 9 — 技能目录只读（Dockerfile）

在 `chown -R appuser:appgroup /app`（`:80`）**之后**追加一层：

```dockerfile
# 技能目录只读：技能随镜像发布（模式 1），运行期不应被应用写入。
# 必须排在上面的 chown -R appuser /app 之后，否则会被其改回 appuser 可写。
RUN chown -R root:root /app/agent_skills && chmod -R a-w /app/agent_skills
```

验证：`docker build` 后 `docker exec company-rag-app ls -la /app/agent_skills` 属主 root、appuser 无写位；`docker exec company-rag-app touch /app/agent_skills/x` 失败。

已知行为变化（须接受，勿当 bug 修）：`skill-creator` 在生产无法写技能目录——与模式 1"技能变更等同发版"一致。读取不受影响（`a-w` 只去写位）；`file-manager` 的 `write`/`write-large` 目标是 `D:/output`、`shared` 等外部路径，不受影响。

### Task 10 — 收尾核对

- `grep -rn "poll-interval-ms" company-rag-bootstrap/src/main/resources` → 确认两处 yml 均已是 2000。
- `grep -rn "D:/uv_project" --include=*.java --include=*.yml .` → 确认代码与主 yml 无残留（`.env` 属本地开发配置，保留）。
- 逐个窄跑（本次新增/改动的类）：`ToolApprovalServiceTest` / `DownloadRateLimitFilterTest` / `TenantSchemaInterceptorTest` / `ExecuteToolTest` / `DocumentMapperFailClosedTest` / `PipelineStepExecutorTemplateTest`。
- **§3.3（租户白名单）的回归守卫只有两个，且都是本次新建的**：`TenantSchemaInterceptorTest`（tenant）+ `DocumentMapperFailClosedTest`（document）。既有 `TenantInterceptorTest` 测的是 Spring MVC 的 `TenantInterceptor`（按 JWT/请求头建立 `TenantContext`），与本次改的 MyBatis `TenantSchemaInterceptor` 是**两个不同的类**，本次未改动它，跑绿只是不引入连带破坏，**不可当作 §3.3 已被覆盖**。
- 审批门回归：`AgentToolRegistryTest`、`ToolAuditTest` 保持全绿（两处调用点零改动，应无需修改即通过）。
- **限流手动验证（`@Component` 自动注册带来的双路径只能靠实测确认，见 Task 4）**：`docker compose up` 后分别用匿名与带 JWT 两种方式对同一目标连续下载 11 次，观察第 11 次是否 429、前 10 次是否正常，并确认 `hits` 计数每请求只 +1（看日志或临时打印）。

## 窄验证命令清单

```bash
mvn -o -q -pl company-rag-agent   test -Dtest=ToolApprovalServiceTest
mvn -o -q -pl company-rag-web     test -Dtest=DownloadRateLimitFilterTest
mvn -o -q -pl company-rag-tenant  test -Dtest=TenantSchemaInterceptorTest
mvn -o -q -pl company-rag-agent   test -Dtest=ExecuteToolTest
mvn -o -q -pl company-rag-agent   test -Dtest=AgentToolRegistryTest,ToolAuditTest
mvn -o -q -pl company-rag-tenant  test -Dtest=TenantInterceptorTest
```

不跑全仓套件（888+ 测试方法，本次改动不横跨模块契约）。

## 风险点（数据库 / 权限 / 安全）

1. **#9 是本次破坏面最大的一项**：改错会让**全系统审计静默失效**——`AuditLogAsyncWriter` 的异常发生在自建后台线程，不会冒到业务线程，线上表现为"审计悄悄没了"而非报错。Task 6 的三个白名单消费方注释 + Task 5 用例 1 是唯一防线，不可省略。
2. **#9 白名单是安全边界**：新增 public 系统表时需要人工把其 Mapper 加入白名单，这是**故意的摩擦**（强制显式决策）。若有人为图省事改成包前缀匹配，等于恢复本次要消灭的静默降级。
3. **限流不是硬边界**：项目无独立反代、XFF 可伪造。真正的强边界是 `DownloadFileController:91-100` 的租户归属校验（带 JWT 时）。若接 Nginx，权威限流应上移到 Nginx。
4. **`app.tenant_id = 0` 与 RLS**：现状即如此，本次不改变。已实测 `public.audit_log` 无 RLS 策略；若将来给 public 表加 RLS，白名单分支的写入会被按 tenant 0 过滤，需同步复查。
5. **技能只读会改变 skill-creator 行为**，且只读层必须排在 `chown -R appuser /app` 之后，顺序写反等于没做。
6. **审批开关仍不具备开启条件**：Task 2 只降 DB 负载与唤醒延迟，`await` 仍占 Agent 线程（有效并发 4）。若有人误读为"已异步化"直接开 `AGENT_APPROVAL_ENABLED`，会复现 4 个待审批即阻塞后续请求的问题——故注释改写与 yml 说明属必做项，不是可选文档工作。
