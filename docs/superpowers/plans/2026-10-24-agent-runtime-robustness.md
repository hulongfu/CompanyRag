# Agent 运行期稳健性与敏感信息落库修复 — 实施计划

Spec: `docs/superpowers/specs/2026-10-24-agent-runtime-robustness-design.md`
验证策略：窄范围——只跑改动/新增的测试类，不跑全仓套件（888 个测试方法，全量非必需）。

## 改动清单

| 文件 | 改动 |
|---|---|
| `company-rag-common/.../constant/SensitiveFields.java`（新增） | 敏感字段名共享常量 = `DatabaseQueryTool.SENSITIVE_COLUMNS` ∪ `SqlSchemaValidator.SENSITIVE_NAMES`（15 个） |
| `company-rag-common/.../security/SensitiveDataRedactor.java`（新增） | 纯静态脱敏工具，fail-closed |
| `company-rag-agent/.../tool/ExecuteTool.java` | 读流改守护线程 + 32KB 保留上限 + 超时返回部分输出 |
| `company-rag-agent/.../tool/DatabaseQueryTool.java` | `SENSITIVE_COLUMNS` 改为引用共享常量 |
| `company-rag-agent/.../security/SqlSchemaValidator.java` | `SENSITIVE_NAMES` 改为引用共享常量（脱敏范围变宽，见 spec §2） |
| `company-rag-agent/.../approve/ToolApprovalService.java` | `toJson()` 出口接脱敏 |
| `company-rag-common/.../tool/ToolCallRecorder.java` | 入参日志改为「先脱敏后截断」 |
| `company-rag-common/src/test/.../security/SensitiveDataRedactorTest.java`（新增） | 正常/边界/异常三类 |
| `company-rag-agent/src/test/.../tool/ExecuteToolTest.java` | 追加输出链路用例 |
| `company-rag-agent/src/test/.../approve/ToolApprovalServiceTest.java` | 追加脱敏落库断言 |
| `company-rag-agent/src/test/.../security/SqlSchemaValidatorTest.java` | 追加并集生效断言（`email` 列也被脱敏） |
| `scripts/verify.sh`（新增） | 本地一键门禁：编译 + 受影响模块测试 + 依赖方向检查 |
| `scripts/check-module-deps.sh`（新增） | 解析 pom 校验 R1 无环 + 分层白名单（R7） |
| `.gientech/harness/iron-rules.md` | R1 依真实 pom 重写为「无环 + 分层白名单」 |
| `.githooks/pre-push`（新增） | 调 `scripts/verify.sh`，失败阻断 push |

## 前置决策（已定，实施时不再讨论）

**不引入 ArchUnit。** 实测本地 `~/.m2/repository/com/tngtech` 不存在，项目一贯用 `mvn -o`（离线）构建；为一个 10 条规则的静态检查引入需联网拉取的新依赖，与"GitHub 经常不通"的约束冲突。改用**解析 pom 的 shell 脚本**实现 R1/R7：零依赖、离线可跑、失败信息直读。

## 任务顺序（TDD）

### Task 1 — 红：SensitiveDataRedactor 单测
新建 `SensitiveDataRedactorTest`，覆盖：
- 正常：`{"password":"p@ss","keyword":"合同"}` → password 值变 `***`，keyword 原样保留（证明不是无差别打码）。
- 真实命令形态（**本组是有效性主证据**，因现有工具入参名无一命中词表，见 spec §3.2）：`curl -H "Authorization: Bearer sk-abcdefgh12345678" http://x` → 密钥被遮盖；`UPDATE users SET password='p@ss123'` → 值被遮盖；`python run.py --api-key sk-abcdefgh12345678` → 被遮盖。
- 已知边界（断言"不假装能覆盖"）：base64 编码密钥、拆串拼接 → 原样保留，用测试固化该边界，避免误以为脱敏是万能防线。
- 正常：`{"apikey":"xxx","refresh_token":"yyy"}` → 两个值都变 `***`（`apikey` 只存在于旧 `SENSITIVE_NAMES`、`refresh_token` 只存在于旧 `SENSITIVE_COLUMNS`，双向证明并集生效）。
- 边界：null / 空串 / 纯中文 → 原样返回，不抛。
- 边界：幂等——`redact(redact(x)).equals(redact(x))`。
- 边界：截断交互——敏感串位于第 40~60 字符，先 `redact` 再 `substring(0,50)` 后不含原文（锁定"先脱敏后截断"顺序）。
- 异常：构造使内部正则抛错的输入（如非法 JSON 片段）→ 返回 `[REDACTED]`，绝不返回原文。
跑 `mvn -o -q -pl company-rag-common test -Dtest=SensitiveDataRedactorTest` → 编译失败 = 红。

### Task 2 — 绿：SensitiveFields + SensitiveDataRedactor
- `SensitiveFields.NAMES` = **两套旧集合的并集，共 15 个**（交集 3 个：password/secret/api_key）：
  - 来自 `DatabaseQueryTool.SENSITIVE_COLUMNS`（11）：password, salt, secret, email, phone, mobile, contact_phone, contact_mobile, api_key, access_token, refresh_token
  - 来自 `SqlSchemaValidator.SENSITIVE_NAMES` 新增（4）：passwd, token, apikey, access_key
  - 并集是各旧集合的**超集**，脱敏只变严不变松；`JwtSecurityValidator` 的弱密钥特征不并入（语义不同）。
- `redact(String)`：① JSON 形态 `"(key)"\s*:\s*"([^"]*)"`；② `key=value` 形态；③ 值特征 `sk-[A-Za-z0-9]{8,}`、`Bearer\s+[A-Za-z0-9\-._~+/]{8,}`（与 spec §2 逐字一致，不用 `\S+`，避免吞掉尾随标点）、`(?i)password\s*=\s*\S+`。整体 try/catch → `[REDACTED]`。
- `DatabaseQueryTool` 删本地 `SENSITIVE_COLUMNS`、`SqlSchemaValidator` 删本地 `SENSITIVE_NAMES`，两者均改引用 `SensitiveFields.NAMES`。注意两者**脱敏形态不同但共用同一词表**：前者遮盖结果值，后者 `mask()` 遮盖标识符名（→ `[脱敏列]`），本次不改形态。
- 回归保护：`DatabaseQueryToolTest` 与 `SqlSchemaValidatorTest` 必须保持全绿（后者 `sensitiveColumn_appearsAsMasked_notRaw` 用 `passwd`，并集下必然仍命中）。
重跑 Task 1 → 绿。

### Task 3 — 红→绿：两个真实出口接入
先在 `ToolApprovalServiceTest` 追加两条（对应 spec §3.2 的两类规则各有真实证据）：
- `createRequest` 传 `{"command":"curl -H \"Authorization: Bearer sk-abcdefgh12345678\" http://x"}` → `ArgumentCaptor` 捕获 insert 实体，断言 `argsJson` **不含 `sk-abcdefgh12345678`**、仍含 `curl` 与 `command` 键名（有效性主证据：值特征规则）。
- `createRequest` 传 `{"password":"p@ss","keyword":"合同"}` → 断言 `argsJson` 不含 `p@ss`、含 `"password"` 与 `***`、`keyword` 原样（键名规则 + 不误伤）。
跑 → 红。
再改：
- `ToolApprovalService.toJson()` 返回 `SensitiveDataRedactor.redact(json)`（单点收口，所有审批单入参都过）。
- `ToolCallRecorder.recordStart()`：`redact(arguments.toString())` **再** `substring(0, 50)`（长度判断用脱敏后的串）。
重跑 → 绿。风险点：`approval-center.html:53/161` 展示脱敏后 JSON，需人工确认审批人仍能判断（spec §2 已定：保留 key 名与结构）。

### Task 4 — 红：ExecuteTool 输出链路用例
`ExecuteToolTest` 追加（用 python 命令构造，与现有用例同款解释器约定）：
- 输出 200KB 的脚本 → 断言返回**不含**"超时"、含截断标记、长度受控在 32KB + 标记范围内。
- 输出 < 1KB → 断言返回与脚本输出逐字节一致（回归保护）。
- 立即失败（exit≠0）且无输出 → 断言仍是"命令执行失败（退出码=…）"文案不变。
跑 → 红（大输出用例会因现有 waitFor 顺序而超时/丢输出）。

### Task 5 — 绿：runWithTimeout 改造
按 spec §3.1：守护线程 `execute-tool-output-drain` 持续读，前 `MAX_OUTPUT_RETAINED_BYTES=32768` 累积、超出只累加 `totalBytes`；主线程 `waitFor(60s)`；两分支均 `join(2000)`；读线程 IOException 静默视为终止；超时分支返回"超时提示 + 已捕获片段"。
注意：**超限后必须继续读并丢弃**，否则子进程仍阻塞——这是本任务唯一易错点，单测 Task 4 第一条专门锁它。
重跑 Task 4 → 绿。

### Task 6 — R1 文档纠正 + 依赖方向脚本
- 先跑 `scripts/check-module-deps.sh` 输出**当前真实依赖图**并与 pom 对照，确认无环（实测：rag→agent、mcp→agent、mcp-client→mcp、web→*、bootstrap→web/mcp/mcp-client，无环）。
- 脚本断言两条：① 内部模块依赖图无环；② 分层白名单——`common` 不得依赖任何内部模块、`tenant` 只依赖 common、`agent` 只依赖 common/tenant、`document`/`workflow` 只依赖 common/tenant、`rag` 允许 common/tenant/document/agent/mcp-client、`web` 允许除 bootstrap 外全部、`bootstrap` 不限制。白名单从当前 pom 实测结果生成，**只紧不松**（禁止新增反向边）。
- `iron-rules.md` R1 改写为「内部模块依赖无环 + 分层白名单，白名单由 `scripts/check-module-deps.sh` 机器校验」，删除与 pom 矛盾的线性链表述，并注明本次纠正原因。

### Task 7 — 本地门禁（替代 GitHub Actions）
- `scripts/verify.sh`：`mvn -o -q -pl <改动模块> -am test` + `check-module-deps.sh` + `preflight.sh`（存在 .env 时）。支持 `--full` 才跑全仓。风格对齐 `scripts/preflight.sh`（`set -uo pipefail`、退出码约定、中文注释头）。
- `.githooks/pre-push`：调 `scripts/verify.sh`（默认窄范围），失败 exit 1 阻断。
- 启用方式写入脚本头注释：`git config core.hooksPath .githooks`（**该命令属本地仓库配置，实施时由你确认后我再执行，不擅自改你的 git 配置**）。
- 可选后置：`.github/workflows/ci.yml`（跑 `verify.sh --full`）——网络可用时是免费增益，不可用也不影响门禁生效。**默认不做**，等你要时再加。

## 验收（对应 spec §4）

逐条跑，记录命令 + 退出码 + 关键输出：
1. `mvn -o -q -pl company-rag-common test -Dtest=SensitiveDataRedactorTest`
2. `mvn -o -q -pl company-rag-agent test -Dtest=ExecuteToolTest`
3. `mvn -o -q -pl company-rag-agent test -Dtest=ToolApprovalServiceTest`
4. `mvn -o -q -pl company-rag-agent test -Dtest=DatabaseQueryToolTest`（词表下沉回归）
5. `mvn -o -q -pl company-rag-agent test -Dtest=SqlSchemaValidatorTest`（词表并集回归，含新增 email 脱敏断言）
6. `bash scripts/check-module-deps.sh`
7. `bash scripts/verify.sh`

全绿后提交，spec 状态由「待实现」改为「已实现」。

## 验收记录（实测，cwd = 仓库根）

| # | 命令 | 退出码 | 关键输出 |
|---|---|---|---|
| 1 | `mvn -o -pl company-rag-common test -Dtest=SensitiveDataRedactorTest` | 0 | Tests run: 13, Failures: 0, Errors: 0 |
| 2 | `mvn -o -pl company-rag-agent test -Dtest=ExecuteToolTest` | 0 | Tests run: 27, Failures: 0（改造前同命令 2 failures，大输出用例耗时 60.07s） |
| 3 | `mvn -o -pl company-rag-agent test -Dtest=ToolApprovalServiceTest` | 0 | Tests run: 16, Failures: 0 |
| 4 | `mvn -o -pl company-rag-agent test -Dtest=DatabaseQueryToolTest` | 0 | Tests run: 38, Failures: 0 |
| 5 | `mvn -o -pl company-rag-agent test -Dtest=SqlSchemaValidatorTest` | 0 | Tests run: 19, Failures: 0 |
| 6 | `bash scripts/check-module-deps.sh` | 0 | 已校验 10 个模块；无环且全部落在白名单内 |
| 7 | `bash scripts/verify.sh` | 0 | 门禁通过（受影响模块 agent/common，约 66s） |

补充证据（spec §4 逐条）：

- 验收 1：`python -c "print('x'*200000)"` 形态用例返回截断头部 + 截断标记，用例耗时从 60.07s 降到 0.94s。
- 验收 2：60s 不退出且持续输出的命令，实测 60.19s 返回，含超时提示与 2399 字符已捕获输出。
  该用例需真等 60s，不常驻测试套件，用一次性探针验证后删除。
- 验收 3：小输出逐字节一致用例通过。
- 验收 4/5：红→绿双向锁定——未脱敏时 `args_json` 含密钥原文（红），接入后检索不到（绿）。
- 验收 6：redactor 规则内抛异常 → 输出 `[REDACTED]`，不回落原文。
- 验收 7：`email` 在校验器侧、`apikey` 在 redactor 侧均被识别，证明并集生效。

一处偏离 plan 的取舍：`preflight.sh` 在 `verify.sh` 中降级为**告警不阻断**。
它校验的是 `.env` 填写完整性（本机 `POSTGRES_SUPERUSER_PASSWORD` 仍是占位符），属部署期约束而非代码正确性；
据此阻断推送会让没配全部署变量的人无法提交代码。部署前仍需单独跑通 `scripts/preflight.sh`。

## 明确不做

- 审批门异步化（spec §6 遗留，启用审批门前另案）。
- 存量 `args_json` 清洗（不可逆 DB 写，需你单独批准）。
- 引入 ArchUnit / 任何新依赖。
- harness 规则内核（另一份 spec，已延后）。
