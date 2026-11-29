# 审批域门禁「证据模式」—— 解除 CI 镜像 stage 串行阻断 — 设计文档 v2

日期：2026-11-29
状态：v2（已按独立评审订正，待用户复核）
范围：`scripts/ci-approval-gate-it.sh` + 新增 `scripts/gate-receipt.sh` + 新增签入回执文件 + runbook §1.2 + 计划文档一节。**流水线 YAML 零改动。**

> **v2 修订记录**（相对 v1，依据 2026-11-29 独立评审，逐条对应）：
> - **S1**：v1 §5.1 把影响面口径称作"镜像内容面"，但 `agent_skills/`（49 文件，`Dockerfile:79` COPY 且运行期执行）与 `maven-settings.xml`（`Dockerfile:15`，构建行为面）**都不在覆盖内** ⇒ 口径与实现不符。v2 改窄口径为**"Java 产物面 + 门禁自身"**并显式登记这两组为排除项（§5.1）。
> - **S2**：v1 全篇把"索引 blob"与"工作树"当同一事物，未写前置条件，存在可达假绿路径（`git add -p` 子集 / 未跟踪文件）。v2 给 `write` 加入干净度前置断言（§6.3）。
> - **S3**：v1 §8.2 的判别力自检"新增一个临时文件 ⇒ 哈希变"验证的是**集合大小**变化，对"改一行 src/main ⇒ 回执失效"这条**核心命题零判别力**。v2 改为内容变更型变异（§8.2）。
> - **W1**：v1 §8.1 第 2 条变异（`GATE_RECEIPT_FILE` 指向 `/tmp`）失败原因是"路径在仓库外"，**判据 1 从未被真正验证**。v2 改为仓库内未跟踪文件（§8.1）。
> - **W2**：v1 §7 三态表缺 `exit 2` 一行，会把"探测失效"误诊为"重跑门禁"，而重跑对此**完全无效**。v2 补第四态（§7）。
> - **W3**：v1 §11 判据 3/4 两次推送的**收尾动作与顺序未写**，落地后可能把仓库停在门禁红的状态。v2 补完整序列（§11.1）。
> - **W4**：v1 §5.2 的 CRLF 因果链不准：`core.autocrlf=true` 下转换发生在 **add 时**，blob 恒为 LF，CRLF 只出现在检出侧。v2 重写因果并附实测证据（§5.2）。
> - **W5**：`SKIP_DOCKER=1` 在新三态下的行为与旁路风险 v1 未登记。v2 明确其语义并进风险表（§3、§9 风险 6）。
> - **W6**：v1 §5.1 排除项称豁免 IT"已由 stage 1 覆盖"**不实** —— stage 1 带 `-DexcludedGroups=integration-test`，3 个豁免 IT 同样被排除，无任何机器保障。v2 订正（§5.1）。
> - **P1**：verify 的清单来源定为**由调用方传入**，避免同一次运行两次取清单自相矛盾（§6.1）。
> - **P2**：回执路径由 `ci/approval-gate-receipt.properties` 改为 `scripts/approval-gate-receipt.properties`，不新增只含一个文件的目录（§4）。
> - **P3**：登记"回执与代码变更成对出现"的提交层检测为未来项（§12）。
> - **计数订正**：v1 §5.1 写"9+4=13 / 合计 365"自相矛盾。实测 **342+11+9+3 = 365** 是 `gate-receipt.sh` 创建**前**的值，创建后为 **366**。

---

## 一、问题：门禁 stage 常驻红，导致镜像 stage 连调度都不发生

### 1.1 现状因果（已核实，非推测）

`.workflow/流水线 -202607241741.yml` 三个 stage 平铺串行、无并行声明：

```
Maven 构建与测试（行 5）→ 审批域集成测试门禁（行 26）→ Docker 镜像构建（行 38）
```

| 层 | 事实 | 证据 |
|---|---|---|
| 串行 | Gitee Go 上游 stage 失败不触发下游 ⇒ 门禁红时镜像 stage **连调度都不发生** | YAML 行 23 注释；runbook §1.2 三层因果 |
| 必红 | 门禁脚本 docker 探测失败即 `exit 1`，而托管 runner（`ubuntu:plugin-24`）无 docker 命令 | `scripts/ci-approval-gate-it.sh:90-93` |
| 无豁免位 | 平台下发的 stage 策略字段只有 `blocked/failFast/retry/timeout/triggerMode`，无 `allowFailure`/`continueOnError` | 计划 §55.5（从平台下发字段反推，**非官方文档确认**） |

计划 §55 已裁决走方案 D（接受常驻红 + 本机手工执行），代价记录在 §55.8 残余代价：
**流水线路径上镜像永不自动产出**，只能本机 `docker build` 后推 registry，或临时注释门禁 stage 推一次（注释期间门禁失效）。

### 1.2 为什么现在重开这条路

§55.8 登记的三条升级触发条件（① 门禁类增长致本机超时 ② runner 提供 docker ③ 有验证过的免费 pgvector 实例）
**均未成立**。本轮重开的理由是第四条，当时未纳入评估：

**存在一条不改执行环境的出路** —— 门禁不必以"本 runner 刚实跑了一遍"作为唯一凭据。
§55.4 的裁决隐含假设"CI 上要么实跑、要么 exit 0 假绿"，漏掉了第三种：**在 CI 上机器校验一份由有 docker 的机器产出的门禁证据**。

### 1.3 被否决的替代方案

| 方案 | 内容 | 否决理由 |
|---|---|---|
| A. GitHub Actions | 门禁 + 镜像迁到 `ubuntu-latest`（自带 docker，Testcontainers 可起 PG） | 用户明确否决：GitHub 大部分时间因网络问题不可达 |
| B. 换验证口径 | 门禁清单换成不依赖 docker 的口径（H2 / mock / 外部真库） | 9 个门禁 IT 中 **8 个依赖 Testcontainers**（实测：仅 `TenantAgentIsolationIT` 不用，它是 `@SpringBootTest` 自建最小上下文），且真跑 PG 特性（`CREATE EXTENSION vector`、RLS、并发收敛）。§55.3 已裁决"改变验证对象 ⇒ 绿的意义打折" |
| C-lite. 调换 stage 顺序 | 门禁挪到镜像之后，镜像恢复自动产出 | 未过门禁的镜像会进 registry；`tag: latest` 是静态配置，要么接受 latest 未过门禁，要么另加 candidate tag + 人工晋升。属于"改门禁位置"而非"改门禁语义"，风险挪到了 registry |
| D'. D + candidate tag | 证据模式 + 镜像 tag 改 `ci-candidate` + 本机人工晋升 `latest` | 用户裁决：本轮不做。要动 YAML tag 与 runbook 发布流程，超出本轮目标 |

---

## 二、目标与非目标

**目标**

1. 托管 runner 无 docker 时，门禁 stage 不再必然红；下游镜像 stage 恢复自动产出。
2. 门禁语义保持"机器强制"：改动生产代码后未重跑门禁 ⇒ CI 红，不依赖人记得跑 runbook。
3. 现有实跑路径行为零变化（有 docker 时与今天逐字节一致）。

**非目标**

1. **不做密码学防伪**。回执可被手工伪造，本轮不引入签名/HMAC。残余风险见 §9。
2. 不动流水线 YAML、不动 `Dockerfile`、不动镜像 tag 策略。
3. 不给 `verify.sh` 加回执新鲜度检查。
4. 不改 `gate-it-manifest.sh` / `ci-assert-it-ran.sh` 一行。
5. **不覆盖技能脚本与构建配置的影响面**（见 §5.1 排除项，这是口径裁决不是遗漏）。

---

## 三、核心设计：三态状态机

`ci-approval-gate-it.sh` 从两态（跑 / exit 1）改三态：

| 模式 | 触发条件 | 行为 | 退出码 |
|---|---|---|---|
| **实跑模式** | `command -v docker` 成功**且** `docker info` 成功 | 现状不变：取清单 → 清陈旧报告 → 跑 IT → `ci-assert-it-ran.sh` 独立断言；**全部通过后调 `write`** | 真跑结果（0/1） |
| **证据模式** | docker 命令不存在，或 daemon 不可达 | **不再 `exit 1`**。调 `gate-receipt.sh verify` 校验签入回执 | 回执成立 0；不成立 1；探测失效（2）按 1 处理 |
| **本地排查** | `SKIP_DOCKER=1` | **跳过探测后进入实跑模式**（与今天一致），**既不写也不校验回执** | 真跑结果 |

**证据模式不等于 `exit 0`。** 它把凭据从"我这个 runner 刚跑了一遍"换成"仓库里存在与当前代码严格匹配的门禁证据"。
四种情况仍红：回执文件不存在、清单哈希不符、影响面哈希不符、回执内逐类数字不合格。

### 3.1 `SKIP_DOCKER=1` 的语义与旁路评估（W5）

新语义明确为：**跳过 docker 探测 → 直接走实跑模式 → 不写回执、不校验回执**。

- 在**有** docker 的机器上：等价于今天的"跳过探测直接跑"，行为零变化；不写回执是因为该变量语义是"我在排查，这次结果不可信"。
- 在**无** docker 的 CI 上若被注入：走实跑 → Testcontainers 报 `Could not find a valid Docker environment` → **红**。
  即它**不能**用来绕过证据模式，方向是安全的（更红，不是变绿）。
- 该变量**不得**出现在流水线 YAML 与任何 CI 脚本中；`gate-it-manifest.sh` 的"环境变量不提供旁路"原则同样适用于此。

### 3.2 P-5（假绿红线）边界的诚实说法

§55.4 的裁决依据是"`exit 0` = 假绿"。本设计不触碰该红线，但**必须承认假绿窗口从"不可能"变成"存在"**：

- 旧语义：托管 runner 上门禁**永不可能**绿。攻击面为 0，代价是镜像永不产出。
- 新语义：门禁绿 = 回执与代码哈希匹配。伪造一份内容自洽的回执文件可骗过 CI。

三层缓解（**属流程约束，不是机制约束**）：

1. **门禁脚本自身在影响面哈希内** —— 改 `ci-approval-gate-it.sh` / `gate-receipt.sh` 的判据来救活旧回执，当场红。
2. 回执是签入的独立小文件，任何手改在 `git diff` 里极显眼。
3. runbook 要求：回执变更必须与触发它的代码变更同一次提交（机制化检测见 §12 未来项）。

这是本轮接受的真实代价，不粉饰。

---

## 四、回执文件

**路径**：`scripts/approval-gate-receipt.properties`

放 `scripts/` 而不是新建 `ci/` 目录：与它唯一的消费者 `gate-receipt.sh` 同目录，不新增只含一个文件的目录。
实测 `git check-ignore` 不拦该路径；且影响面按**具体文件名**列脚本（不是 `scripts/*` 通配），
故回执**不会**被卷进影响面，自指问题不存在（见 §5.1 排除项）。

**格式**：纯 `key=value`，不引入 `jq`（仓库当前零 jq 依赖，实测 `grep -l "jq " scripts/*.sh` 无命中）。

```properties
GATE_RECEIPT_VERSION=1
GATE_MANIFEST_SHA256=<对 gate-it-manifest.sh --classes 输出求 sha256>
GATE_IMPACT_SHA256=<影响面哈希，算法见 §5>
GATE_RUN_AT=2026-11-29T15:10:03+08:00
GATE_TESTS_TOTAL=46
GATE_CLASS_AgentApprovalResumeFallbackGateIT=4/0/0
GATE_CLASS_AgentApprovalResumeRealSaverIT=6/0/0
```

（上例中 `46`、`4/0/0`、`6/0/0` 均为**格式示例**，实际值由实跑产出。
逐类行共 9 条 = 门禁清单类数，格式固定 `run/failures/errors`，键名固定 `GATE_CLASS_<简单类名>`。）

**生成时机**：仅实跑模式、且 `ci-assert-it-ran.sh` 返回 0 之后写；写完打印路径并提示提交。
**证据模式与 `SKIP_DOCKER=1` 路径永不写回执。** 回执不含任何密钥或环境变量值。

`GATE_TESTS_TOTAL` 与逐类数字同源（surefire 汇总行），便于人工扫一眼总量。
`GATE_RUN_AT` **仅信息用，verify 不做时效判定**（判据只有哈希与逐类数字）。
理由：一旦引入时效，"多久算过期"是新参数、新误红源，且不影响"当前代码是否被验证过"这个真问题
——代码没变，三天前的回执依然表达事实。

**清单哈希的字节约定**（不写清就会两边算出不同值）：
`printf '%s' "<清单>" | sha256sum | cut -d' ' -f1`
—— 不带结尾换行（`printf '%s'` 而非 `echo`）。清单本身**由调用方传入**，见 §6.1 P1。
逐类数字取自 `ci-assert-it-ran.sh` 已验证过的 surefire 汇总行解析口径，不另写第二份解析逻辑。

---

## 五、影响面哈希

### 5.1 覆盖范围：口径是"Java 产物面 + 门禁自身"

**口径名称很重要**（v2 订正）。它**不是**"镜像内容面"，因为镜像内容大于 Java 产物，
而门禁 IT 也**不验证**技能脚本 —— 影响面不应超过门禁的验证能力，
虚张声势的宽口径会让"绿"表达超出实际的信心。

| 组 | 路径 | 条目数（实测） | 理由 |
|---|---|---|---|
| 生产代码面 | `*/src/main/*`（10 个模块，含 `src/main/resources`） | 342 | Java 产物源码面。改任何一行生产代码 ⇒ 回执作废 |
| 构建定义 | 根 `pom.xml` + 各模块 `pom.xml` | 11 | 改依赖版本会改变产物，旧版 `check-boot-jar-fresh.sh` 曾因漏算 pom 静默漏判（§45 警告 2） |
| 门禁自身 | 门禁清单那 9 个 IT 的**具体路径** + `gate-it-manifest.sh` + `ci-approval-gate-it.sh` + `ci-assert-it-ran.sh` | 9 + 3 = 12 | 防伪支点：改门禁判据 ⇒ 回执立即失效 |

合计 **365 条**（实测）。`scripts/gate-receipt.sh` 创建后进入第 3 组，变 **366 条**。

**门禁 IT 必须按类名派生具体路径，不能用 `*/src/test/java/*IT.java` 通配**：
仓库里 `*IT.java` 共 12 个，其中 3 个在豁免清单。用通配会把豁免类也纳入影响面
⇒ 改一个跟门禁无关的 IT 也会让回执作废，语义错且平白增加重跑。
派生方式：对清单每个类名执行 `git ls-files -- "*/<类名>.java"`；
**匹配数 != 1 时 `exit 2`（探测失效）**，既不静默漏算也不静默多算。

**明确排除**（各有硬理由，v2 把 S1/W6 两处分歧写实）：

| 排除项 | 理由 | 代价（承认） |
|---|---|---|
| **回执文件自身** | 否则写完回执哈希就变，自指死循环 | 无 |
| **`agent_skills/`（49 文件）** | 随镜像发版且运行期执行（`Dockerfile:79`，COPY 后 `chown root` + `chmod a-w`），但**门禁 9 个 IT 无一验证技能脚本**；纳入 = 哈希覆盖 > 验证覆盖，会让"绿"声称它没验证过的东西 | 改技能脚本不会让回执失效。该风险**不由本门禁承担**，属技能脚本自身测试范围 |
| **`maven-settings.xml`** | 同上：影响构建成败与耗时（`Dockerfile` 注释实测 mirrorOf 配错 → 3 小时未完成），但门禁不验证它 | 改它不会让回执失效 |
| 文档、前端、`docs/`、`*.md` | 不进 Java 产物 | 无 |
| 非门禁 IT、单元测试 | 单元测试由 stage 1 的 `mvn package` 真跑覆盖。**但豁免的 3 个 IT 不在此列**：stage 1 带 `-DexcludedGroups=integration-test`，它们同样被排除，只走 `run-it.sh` 人工链路，**无任何机器保障** | 豁免类的保护强度低于门禁类，这是 §55 既有裁决，本轮不改变 |

**代价（登记，不隐藏）**：改门禁脚本的**注释**也必须重跑一次门禁。低频，接受。

> **S1 是可翻转的口径决策**：若你认为"镜像内容变了就该重跑"优先于"哈希覆盖不得超过验证覆盖"，
> 把 `agent_skills/` 与 `maven-settings.xml` 加进第 3 组即可（+50 条），其余设计不受影响。
> 但那样必须同时在 runbook 写明"门禁绿 ≠ 技能脚本被验证过"。

### 5.2 算法：git blob SHA

```bash
{ git ls-files -s -- '*/src/main/*' 'pom.xml' '*/pom.xml'
  # 门禁 IT 按类名逐个派生（见 §5.1），匹配数 != 1 即 exit 2
  git ls-files -s -- '*/ToolApprovalConcurrencyIT.java'   # …每个清单类一条
  git ls-files -s -- scripts/gate-it-manifest.sh scripts/ci-approval-gate-it.sh \
                     scripts/ci-assert-it-ran.sh scripts/gate-receipt.sh
} | LC_ALL=C sort -u | sha256sum | cut -d' ' -f1
```

`git ls-files -s` 输出 `<mode> <blob-sha> <stage>\t<path>`，取的是**索引里的 blob object id**。

**`sort -u` 而非 `sort`**：多个 pathspec 理论上可命中同一文件（如将来有人把 IT 放进 `src/main` 下），
重复条目会让哈希随 pathspec 书写顺序变化。去重后哈希只取决于文件集合本身。
`LC_ALL=C` 固定排序，避免本机与 CI 的 locale 差异导致同一集合排出不同序列。

**为什么用 blob id 而不是 `sha256sum <文件>`**（v2 重写因果，v1 的机制表述不准）：

准确机制是 —— `core.autocrlf=true` 下，换行符转换发生在 **`git add` 时**，
所以**未受 `.gitattributes` 约束的文件，其 blob 恒为 LF**；CRLF 只出现在**检出侧的工作树**。
`.gitattributes` 只对 `*.sh` 强制 `eol=lf`，Java 文件未约束。实测坐实现象：

```
README.md 工作树首行结尾：\r\n
git show HEAD:README.md 同一行结尾：\n
```

⇒ 若用工作树内容哈希，本机（Windows 检出带 CRLF）与 CI（Linux 检出）会算出不同值 ⇒ 门禁**恒红**。
blob id 不受检出侧换行符影响，且 CI 检出的正是同一批 blob。**结论不变，v1 的因果链写反了方向。**

**稳定性前提**：CI 侧必须有 `.git` 与索引（Gitee Go 走 git clone，成立）。
`git` 不可用或输出为空 ⇒ `exit 2`（探测失效），门禁脚本按失败处理，**绝不给绿**。

实测影响面条目 365 条，`git ls-files` 单次调用毫秒级，无性能问题。

---

## 六、`scripts/gate-receipt.sh` 接口

单一实现，两个入口（对齐 `check-boot-jar-fresh.sh` 的"同一判据只此一份"原则）：

```
scripts/gate-receipt.sh write  <逗号分隔清单>     # 实跑绿后生成回执
scripts/gate-receipt.sh verify <逗号分隔清单>     # 证据模式校验回执
```

**清单必须由调用方传入，verify/write 不得自己去取**（v2 P1）：
`ci-approval-gate-it.sh` 现有流程第 1 步已经从 `gate-it-manifest.sh --classes` 取过一次清单。
若 verify 内部再独立取一次，两次不一致时会自相矛盾且报错会指向错误的判据。
**空清单参数 ⇒ `exit 2`**（探测失效，不给绿）。

环境变量钩子：`GATE_RECEIPT_FILE` 指定回执路径（默认 `scripts/approval-gate-receipt.properties`）。
对齐 `ci-assert-it-ran.sh:22` 的 `IT_REPORT_ROOT` 约定，供判别力自检重定向。

### 6.1 `verify` 的六道判据

任一不满足即红，**逐条打印类名与原因**，不允许只报"校验失败"：

| # | 判据 | 不满足时的语义 |
|---|---|---|
| 1 | 回执存在**且被 git 跟踪**（`git ls-files --error-unmatch <回执路径>`） | 未跟踪的本地产物不算证据 |
| 2 | `GATE_RECEIPT_VERSION` == 脚本期望值 `1` | 格式漂移 |
| 3 | 现场重算清单哈希 == `GATE_MANIFEST_SHA256` | 门禁成员变了（新增/豁免 IT） |
| 4 | 现场重算影响面哈希 == `GATE_IMPACT_SHA256` | 生产代码或门禁脚本变了 ⇒ 必须重跑 |
| 5 | 清单每个类都有 `GATE_CLASS_<类名>=n/0/0` 且 `n > 0` | 缺类 / 整类被跳过 / 有失败 |
| 6 | 回执 `GATE_CLASS_*` 行数 == 清单类数 | 防"少写几行"或"多塞幽灵类" |

### 6.2 退出码（沿用仓库约定）

```
0 证据成立
1 证据不成立（判据 1–6 任一）
2 探测失效（git 不可用 / sha256sum 缺失 / 影响面条目数为 0 / 清单参数为空 / 门禁 IT 路径匹配数 != 1）
```

与 `check-boot-jar-fresh.sh` 的降级矩阵同构：**2 绝不当通过处理**。
`ci-approval-gate-it.sh` 收到 2 时打印 `[gate-receipt] 探测失效，不给绿：<原因>` 并 `exit 1`。

### 6.3 `write` 的干净度前置断言（v2 新增，S2）

**根因**：`git ls-files -s` 读的是**索引**，而 `mvn` 编译的是**工作树**。两者可以不同。
不写这条，存在两条可达的假绿路径：

| 路径 | 后果 |
|---|---|
| `git add -p` 只暂存一个改动子集，工作树是超集 | 门禁验证的是**超集**，回执哈希对应**子集**。提交子集后 CI 哈希匹配 ⇒ **绿，但被提交的那个子集从未被单独验证** |
| 影响面内存在**未跟踪**文件 | 未跟踪文件不在 `git ls-files` 里 ⇒ 不进哈希，但 `mvn` 会编译它 ⇒ 验证结果与哈希描述的对象不对应 |

**断言内容**（`write` 的第一件事，任一不满足 ⇒ `exit 2`，不写回执）：

1. 影响面 pathspec 内**无未暂存改动**：`git diff --name-only -- <影响面路径...>` 必须为空。
2. 影响面 pathspec 内**无未跟踪文件**：`git ls-files --others --exclude-standard -- <影响面路径...>` 必须为空。
3. 影响面 pathspec 内**无已删除未提交项**：`git diff --name-only --diff-filter=D --cached` 与未暂存删除均需为空。

即 **`write` 只允许在"索引 == 工作树 == 即将被提交的内容"时产出回执**。
违反时报错必须点名文件，例如
`[gate-receipt] 探测失效：影响面内存在未暂存改动，拒绝写回执：<文件列表>`。

**已知残留（承认，不假装已解决）**：本机 `docker build` 用 `COPY . .`，会把工作树里未跟踪的文件
一并打进镜像，而 CI 的 build context 是 commit 内容 ⇒ 本机镜像与 CI 镜像在此情形下不同。
这属 `Dockerfile` 既有性质，不由本门禁引入，本轮不改 `Dockerfile`，仅在 runbook 提示。

**当前工作树状态提醒（2026-11-29 实测）**：`DocumentPublishApprovalPipelineIT.java`（门禁 9 员之一）
处于已修改未暂存状态，另有未跟踪的 `EmbeddingGateway.java` 等。
⇒ 落地时**必须先完成本轮代码改动的提交**，再跑 `write`；否则首份回执当场被本断言拒绝。

---

## 七、日志四态与 runbook 判据重写

runbook §1.2 现有的"已知红 / 新失败"双判据作废，改为四态（v2 补第四态，W2）：

| 日志特征（逐字比对） | 含义 | 处置 |
|---|---|---|
| `[approval-gate-it] 证据模式通过：…` | runner 无 docker，回执校验成立 | 正常。下游镜像 stage 自动执行 |
| `[gate-receipt] 证据不成立：<具体判据/类名>` | 代码变了但没重跑门禁，或回执被手改 | **本机重跑门禁并提交新回执**，不是审批缺陷 |
| `[gate-receipt] 探测失效：<原因>` | 环境层面算不出哈希（无 git / 无 sha256sum / 索引为空 / 清单参数为空） | **重跑门禁完全无效**（问题在环境不在代码）。按原因修环境；若发生在 CI，按 §8.4 判定是否回退本设计 |
| `[ci-it] 未通过：` / `[ci-it] 断言失败：` / `Tests run: N, Failures: M`（M>0 或 Errors>0） | 真回归 | 查代码 |

**"已知红"这一态消失** —— 这是本设计的主要收益。

**实现约束**：`[gate-receipt]` 与 `[ci-it]` 两个前缀必须在脚本里严格分开，
且"证据不成立"与"探测失效"两种措辞不得混用。若混用，四态判据塌回两态，runbook 判据立刻失效。
这是本轮最容易写错的地方。

runbook §1.2 需同步删除的内容：
"镜像构建需在本机或其它途径完成"、"临时注释掉门禁 stage 推一次"两条权宜手段 —— 落地后不再需要。

---

## 八、测试与判别力自检

沿用仓库现有约定（环境变量钩子 + 变异自检 + 结果记进计划文档），**不新建测试目录**。

### 8.1 `verify` 判据的变异（每条要求转红，逐条记录实测）

| 变异 | 期望 | 备注 |
|---|---|---|
| 删除回执文件 | exit 1 | |
| **在仓库内新建**一份合法内容的回执副本且**不 `git add`**，`GATE_RECEIPT_FILE` 指向它 | exit 1 | v2 订正 W1。原方案指向 `/tmp` 时失败原因是"路径在仓库外"，判据 1 从未被真正执行 |
| 改 `GATE_MANIFEST_SHA256` 一个字符 | exit 1 | |
| 改 `GATE_IMPACT_SHA256` 一个字符 | exit 1 | |
| 删除某一行 `GATE_CLASS_*` | exit 1 | 判据 5+6 |
| 某类写 `0/0/0` | exit 1 | Tests run=0 |
| 某类写 `6/1/0` | exit 1 | Failures>0 |
| 多塞一行不存在的幽灵类 | exit 1 | 判据 6 |
| `GATE_RECEIPT_VERSION=99` | exit 1 | |
| `verify` 传空清单参数 | **exit 2** | 探测失效路径，非判据失败 |
| 回执内容全部合法 | exit 0 | 反向对照 |

### 8.2 影响面哈希的判别力（v2 重写，S3）

**v1 的自检无效**：原方案"`git add` 一个临时新文件 ⇒ 哈希变"验证的是**文件集合大小**变化。
而本轮核心命题是"**修改**一行 src/main（文件集合不变，只有 blob 变）⇒ 回执失效"。
集合大小的变异对后者**零判别力**，全绿也证明不了设计有效。

必须做内容变更型变异，三项各出原样输出：

| 项 | 做法 | 期望 |
|---|---|---|
| **内容变（核心）** | `GIT_INDEX_FILE=<索引副本>`，对副本 `git add` 一个**已存在的 src/main 文件的内容修改版**（集合不变、blob 变） | 哈希**必须变** |
| **不变** | 同一索引连续两次调用 | 哈希**逐字相同** |
| **失效** | 构造 `git ls-files` 输出为空（如指向空索引副本） | **exit 2**，不得给绿 |

全程用 `GIT_INDEX_FILE` 指向临时副本，不动真实索引与工作树。
"内容变"这一项若测不出哈希变化，说明整个设计前提不成立，**必须停止落地**。

### 8.3 窄范围实跑（本轮实际执行的验证，非全量）

前置事实（2026-11-29 实测）：本机 `docker info` 可达 ⇒ 本机走**实跑模式**，
`write` 路径可完整验证；`verify` 与 docker 无关，可独立直接调用。

顺序有依赖，不能调换：

0. **先提交本轮代码改动**，使影响面内无未暂存/未跟踪项 —— 否则第 2 步被 §6.3 断言当场拒绝。
1. `bash -n` 语法检查两个脚本。
2. 本机 `bash scripts/ci-approval-gate-it.sh` 一次：走实跑模式，生成首份回执，验证 `write` 路径。
   —— 这是唯一能证明 `write` 与真实 surefire 报告对得上的检查。
3. `git add scripts/approval-gate-receipt.properties` 后（进入判据 1 要求的"已被跟踪"状态），
   `bash scripts/gate-receipt.sh verify "<清单>"` 必须绿。此步是"哈希两边同源"的本机等价验证。
4. 8.1 / 8.2 全部变异逐条实跑并记录原样输出。
5. **不跑**全量 `mvn test`、不跑多模块全量套件。

### 8.4 无法本机验证、必须靠一次真实推送观察的项

CI 侧证据模式的真实行为（`git ls-files -s` 在 Gitee Go checkout 里的输出是否与本机一致）。

- 判据：推送后门禁 stage 日志出现 `[approval-gate-it] 证据模式通过`，且镜像 stage 被调度。
- 若出现 `[gate-receipt] 探测失效` ⇒ CI checkout 无索引或缺工具，**本设计前提不成立**，
  须回退到方案 D 原状（门禁 stage 恢复常驻红），并回写 runbook。
- 若出现 `[gate-receipt] 证据不成立：影响面哈希不符` 且本地无对应改动 ⇒
  blob 层仍有本机/CI 差异（可能是 pathspec 命中集不同），须逐条 diff 两侧文件清单定位。

对应 §9 风险 3。

---

## 九、风险

| # | 风险 | 强度 | 处置 |
|---|---|---|---|
| 1 | 回执可被手工伪造，CI 无法识别 | **确定存在** | §3.2 三层缓解，均属流程约束。接受为方案代价；机制化检测见 §12 |
| 2 | 影响面含门禁脚本自身 ⇒ 改注释也要重跑门禁 | 确定，低频 | 接受。换取"改判据救旧回执"这条路被封 |
| 3 | CI checkout 若无 git 索引，`git ls-files -s` 失败 → 门禁恒红（退化为现状） | 中 | 失败模式是**红不是绿**，安全。§8.4 给出观察判据与回退条件 |
| 4 | 日志前缀/措辞混用导致四态 runbook 判据失效 | 中 | §7 实现约束 + §8.1 变异覆盖每条前缀与 exit 2 路径 |
| 5 | 门禁清单变更（新增 IT）后忘记更新回执 → CI 红 | 确定，良性 | 正是设计意图；红信息会点名"清单哈希不符" |
| 6 | `SKIP_DOCKER=1` 被注入 CI 试图绕过 | 低 | §3.1：它走实跑而非证据模式，无 docker 时更红，**方向安全**。禁止其进入 YAML 与 CI 脚本 |
| 7 | 索引与工作树不一致导致回执描述的对象 ≠ 被验证的对象 | 中 | §6.3 `write` 干净度前置断言（`exit 2` 拒绝）。残留：本机 `docker build` 的 `COPY . .` 差异属 `Dockerfile` 既有性质，仅 runbook 提示 |

---

## 十、改动清单

| 文件 | 改动 | 性质 |
|---|---|---|
| `scripts/gate-receipt.sh` | 新增：`write` / `verify` 两入口 + 影响面哈希单一实现 + `write` 干净度前置断言 | 新脚本 |
| `scripts/approval-gate-receipt.properties` | 新增：首份回执（本机实跑绿后生成） | 签入产物 |
| `scripts/ci-approval-gate-it.sh` | docker 探测分支 `exit 1` → 调 `gate-receipt.sh verify`；实跑绿后调 `write`；头注释重写（现有 23 处"已知红"表述之一） | 逻辑改动 |
| `docs/deployment/agent-tool-approval-gray-release.md` | §1.2 双判据 → **四态**判据；删除"镜像需本机产出"及"临时注释 stage"两段 | 文档 |
| `docs/superpowers/plans/2026-11-11-agent-tool-approval-async-hip.md` | 新增一节：登记本轮裁决、实测证据、残余代价；§55.8 残余代价标注被本设计取代 | 文档 |

**零改动**：`.workflow/流水线 -202607241741.yml`、`scripts/gate-it-manifest.sh`、`scripts/ci-assert-it-ran.sh`、
`Dockerfile`、任何测试类、任何生产 Java 代码。

> **落地时的文档一致性提醒**：`已知红` 一词在仓库内共 23 处，分布于
> `docs/deployment/agent-tool-approval-gray-release.md`、计划文档、`docs/superpowers/specs/2026-11-11-agent-tool-approval-async-hip-design.md`、
> `scripts/ci-approval-gate-it.sh` 四处。按仓库既有惯例（§56.1），**历史时点的原值不回改**，
> 只订正"当前状态声明"，并在计划文档新节说明哪些历史结论已被本设计取代。

---

## 十一、成功判据

1. 本机实跑：`bash scripts/ci-approval-gate-it.sh` → `GATE_RC=0` 且生成回执文件。
2. 判别力：§8.1 十一条变异全部符合期望（含 `exit 2` 路径）；§8.2 三项全部符合，
   **其中"内容变 ⇒ 哈希变"必须实测通过**。原样输出记入计划文档。
3. `write` 干净度断言：在人为制造一个未暂存改动的状态下调用 `write`，必须 `exit 2` 且不写文件。
4. CI（一次真实推送后）：门禁 stage 日志出现 `[approval-gate-it] 证据模式通过`，**且 `Docker 镜像构建` stage 被调度执行**。
5. 反向验证：改动任一 `src/main` 文件推送后（不重跑门禁），门禁 stage 必须红且报"影响面哈希不符"。
   —— 这一条证明门禁真的还卡得住，是本轮最重要的判据。

### 11.1 两次推送的顺序与收尾（v2 新增，W3）

判据 4 与判据 5 各需一次独立推送，**且判据 5 的推送本身会让门禁红**，故必须显式收尾：

| 步 | 动作 | 期望 |
|---|---|---|
| 1 | 提交本轮实现（含新脚本、首份回执、文档订正），推 `main` | 门禁绿（证据模式通过），镜像 stage 被调度 ⇒ 判据 4 |
| 2 | 单独提交一次仅改 `src/main` 一行注释的改动，**不动回执**，推 `main` | 门禁红且报"影响面哈希不符" ⇒ 判据 5 |
| 3 | **立即收尾**（二选一，不得留置）：(a) `git revert` 第 2 步那次提交；或 (b) 本机重跑门禁产出新回执并连同该改动一起提交 | 门禁恢复绿 |
| 4 | 推送收尾提交后确认门禁恢复 `[approval-gate-it] 证据模式通过` | 仓库不停在红状态 |

第 3 步是硬要求：本轮的目的就是消灭"常驻红"，若验证完把仓库留在红状态，等于本轮目标未达成。
两次推送均针对 `main`（流水线触发器只监听 `main` 前缀分支）。

---

## 十二、未来项（本轮不做，仅登记）

| # | 项 | 为什么本轮不做 |
|---|---|---|
| F1 | 提交层检测"回执变更与 `src/main` 变更必须成对出现" | 需要新增 git hook 或 CI 步骤。§3.2 缓解 3 目前是纯口头要求，这是它唯一的机制化路径 |
| F2 | 技能脚本的独立门禁 | 一旦把 `agent_skills/` 纳入影响面就必须先有它（见 §5.1 S1 可翻转决策） |
| F3 | 回执签名（HMAC / minisign） | 需要密钥分发与托管，个人项目性价比不成立；§9 风险 1 接受 |
| F4 | `Dockerfile` 的 `COPY . .` 收口为按 commit 内容构建 | 属 `Dockerfile` 既有性质，与本轮无关（§6.3 残留段） |
