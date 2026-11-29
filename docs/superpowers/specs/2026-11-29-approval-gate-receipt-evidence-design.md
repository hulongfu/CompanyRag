# 审批域门禁「证据模式」—— 解除 CI 镜像 stage 串行阻断 — 设计文档 v1

日期：2026-11-29
状态：v1（待用户评审）
范围：`scripts/ci-approval-gate-it.sh` + 新增 `scripts/gate-receipt.sh` + 新增签入回执文件 + runbook §1.2 + 计划文档一节。**流水线 YAML 零改动。**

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
| B. 换验证口径 | 门禁清单换成不依赖 docker 的口径（H2 / mock / 外部真库） | 9 个门禁 IT 中 **8 个依赖 Testcontainers**（实测：仅 `TenantAgentIsolationIT` 不用），且真跑 PG 特性（`CREATE EXTENSION vector`、RLS、并发收敛）。§55.3 已裁决"改变验证对象 ⇒ 绿的意义打折" |
| C-lite. 调换 stage 顺序 | 门禁挪到镜像之后，镜像恢复自动产出 | 未过门禁的镜像会进 registry；`tag: latest` 是静态配置，要么接受 latest 未过门禁，要么另加 candidate tag + 人工晋升。属于"改门禁位置"而非"改门禁语义"，风险挪到了 registry |
| D'. D + candidate tag | 证据模式 + 镜像 tag 改 `ci-candidate` + 本机人工晋升 `latest` | 用户裁决：本轮不做。要动 YAML tag 与 runbook 发布流程，超出本轮目标 |

---

## 二、目标与非目标

**目标**

1. 托管 runner 无 docker 时，门禁 stage 不再必然红；下游镜像 stage 恢复自动产出。
2. 门禁语义保持"机器强制"：改动生产代码后未重跑门禁 ⇒ CI 红，不依赖人记得跑 runbook。
3. 现有实跑路径行为零变化（有 docker 时与今天逐字节一致）。

**非目标**

1. **不做密码学防伪**。回执可被手工伪造，本轮不引入签名/HMAC。残余风险见 §8。
2. 不动流水线 YAML、不动 `Dockerfile`、不动镜像 tag 策略。
3. 不给 `verify.sh` 加回执新鲜度检查。
4. 不改 `gate-it-manifest.sh` / `ci-assert-it-ran.sh` 一行。

---

## 三、核心设计：三态状态机

`ci-approval-gate-it.sh` 从两态（跑 / exit 1）改三态：

| 模式 | 触发条件 | 行为 | 退出码 |
|---|---|---|---|
| **实跑模式** | `command -v docker` 成功**且** `docker info` 成功 | 现状不变：取清单 → 清陈旧报告 → 跑 IT → `ci-assert-it-ran.sh` 独立断言；**全部通过后写回执** | 真跑结果（0/1） |
| **证据模式** | docker 命令不存在，或 daemon 不可达 | **不再 `exit 1`**。调 `gate-receipt.sh verify` 校验签入回执 | 回执成立 0；不成立 1；探测失效按 1 处理 |
| **本地排查** | `SKIP_DOCKER=1` | 现有语义不变；**不写回执、不校验回执** | 真跑结果 |

**证据模式不等于 `exit 0`。** 它把凭据从"我这个 runner 刚跑了一遍"换成"仓库里存在与当前代码严格匹配的门禁证据"。
四种情况仍红：回执文件不存在、清单哈希不符、影响面哈希不符、回执内逐类数字不合格。

### 3.1 P-5（假绿红线）边界的诚实说法

§55.4 的裁决依据是"`exit 0` = 假绿"。本设计不触碰该红线，但**必须承认假绿窗口从"不可能"变成"存在"**：

- 旧语义：托管 runner 上门禁**永不可能**绿。攻击面为 0，代价是镜像永不产出。
- 新语义：门禁绿 = 回执与代码哈希匹配。伪造一份内容自洽的回执文件可骗过 CI。

三层缓解（**属流程约束，不是机制约束**）：

1. **门禁脚本自身在影响面哈希内** —— 改 `ci-approval-gate-it.sh` / `gate-receipt.sh` 的判据来救活旧回执，当场红。
2. 回执是签入的独立小文件，任何手改在 `git diff` 里极显眼。
3. runbook 要求：回执变更必须与触发它的代码变更同一次提交。

这是本轮接受的真实代价，不粉饰。

---

## 四、回执文件

**路径**：`ci/approval-gate-receipt.properties`（新增目录，签入 git）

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

**生成时机**：仅实跑模式、且 `ci-assert-it-ran.sh` 返回 0 之后写。写完打印路径并提示提交。
**证据模式永不写回执。** 回执不含任何密钥或环境变量值。

`GATE_TESTS_TOTAL` 与逐类数字同源（surefire 汇总行），便于人工扫一眼总量。
`GATE_RUN_AT` **仅信息用，verify 不做时效判定**（判据只有哈希与逐类数字）。
理由：一旦引入时效，"多久算过期"是新参数、新误红源，且不影响"当前代码是否被验证过"这个真问题
——代码没变，三天前的回执依然表达事实。

**清单哈希的字节约定**（不写清就会两边算出不同值）：
`printf '%s' "$(bash scripts/gate-it-manifest.sh --classes)" | sha256sum | cut -d' ' -f1`
—— 不带结尾换行（`printf '%s'` 而非 `echo`），`--classes` 输出由 `git ls-files` 排序派生，
本机与 CI 逐字相同。逐类数字取自 `ci-assert-it-ran.sh` 已验证过的 surefire 汇总行解析口径，
不另写第二份解析逻辑。

---

## 五、影响面哈希

### 5.1 覆盖范围

口径 = **"镜像内容面 + 门禁自身"**，三组：

| 组 | 路径 | 条目数（实测） | 理由 |
|---|---|---|---|
| 生产代码面 | `*/src/main/*`（10 个模块，含 `src/main/resources`） | 342 | 等于镜像里真正跑的代码。改任何一行生产代码 ⇒ 回执作废 |
| 构建定义 | 根 `pom.xml` + 各模块 `pom.xml` | 11 | 改依赖版本会改变产物，旧版 `check-boot-jar-fresh.sh` 曾因漏算 pom 静默漏判（§45 警告 2） |
| 门禁自身 | 门禁清单那 9 个 IT 的**具体路径** + `scripts/gate-it-manifest.sh` + `scripts/ci-approval-gate-it.sh` + `scripts/ci-assert-it-ran.sh` + `scripts/gate-receipt.sh` | 9 + 4 = 13 | 防伪支点：改门禁判据 ⇒ 回执立即失效 |

合计 **365 条**（`git ls-files` 实测）。

**门禁 IT 必须按类名派生具体路径，不能用 `*/src/test/java/*IT.java` 通配**：
仓库里 `*IT.java` 共 12 个，其中 3 个在豁免清单（走 `run-it.sh` 外部真库口径，不属门禁保护对象）。
用通配会把豁免类也纳入影响面 ⇒ 改一个跟门禁无关的 IT 也会让回执作废，语义错且平白增加重跑。
派生方式：对清单每个类名执行 `git ls-files -- "*/<类名>.java"`；
**匹配数 != 1 时 `exit 2`（探测失效）**，既不静默漏算也不静默多算。

**明确排除**（各有硬理由）：

- **回执文件自身** —— 否则写完回执哈希就变，自指死循环。
- 文档、前端、`docs/`、`*.md` —— 不影响产物，纳入会让改文档也被迫重跑 9 个 IT。
- 非门禁 IT、单元测试 —— 已由 stage 1 的 `mvn package` 覆盖，不属门禁保护对象。

**代价（登记，不隐藏）**：改门禁脚本的**注释**也必须重跑一次门禁。低频，接受。

### 5.2 算法：git blob SHA，不用文件内容哈希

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

**为什么不用 `sha256sum <file>`**（这是对早期草案的订正，关键）：
本机是 Windows 且 `core.autocrlf=true`（`.gitattributes` 只强制 `*.sh` 为 LF，Java 文件未约束），
工作树文件与 CI 检出文件可能存在换行符差异 ⇒ 内容哈希两边不一致 ⇒ 门禁**恒红**。
blob id 与换行符、mtime、文件权限位之外的一切本地状态无关，且 CI 检出的正是同一批 blob。

**稳定性前提**：CI 侧必须有 `.git` 与索引（Gitee Go 走 git clone，成立）。
`git` 不可用或输出为空 ⇒ `exit 2`（探测失效），门禁脚本按失败处理，**绝不给绿**。

实测影响面条目 **365** 条，`git ls-files` 单次调用毫秒级，无性能问题。

---

## 六、`scripts/gate-receipt.sh` 接口

单一实现，两个入口（对齐 `check-boot-jar-fresh.sh` 的"同一判据只此一份"原则）：

```
scripts/gate-receipt.sh write     # 实跑绿后生成回执
scripts/gate-receipt.sh verify    # 证据模式校验回执
```

环境变量钩子：`GATE_RECEIPT_FILE` 指定回执路径（默认 `ci/approval-gate-receipt.properties`）。
对齐 `ci-assert-it-ran.sh:22` 的 `IT_REPORT_ROOT` 约定，供判别力自检重定向。

### 6.1 `verify` 的六道判据

任一不满足即红，**逐条打印类名与原因**，不允许只报"校验失败"：

| # | 判据 | 不满足时的语义 |
|---|---|---|
| 1 | 回执存在**且被 git 跟踪**（`git ls-files --error-unmatch`） | 未跟踪的本地产物不算证据 |
| 2 | `GATE_RECEIPT_VERSION` == 脚本期望值 `1` | 格式漂移 |
| 3 | 现场重算清单哈希 == `GATE_MANIFEST_SHA256` | 门禁成员变了（新增/豁免 IT） |
| 4 | 现场重算影响面哈希 == `GATE_IMPACT_SHA256` | 生产代码或门禁脚本变了 ⇒ 必须重跑 |
| 5 | 清单每个类都有 `GATE_CLASS_<类名>=n/0/0` 且 `n > 0` | 缺类 / 整类被跳过 / 有失败 |
| 6 | 回执 `GATE_CLASS_*` 行数 == 清单类数 | 防"少写几行"或"多塞幽灵类" |

### 6.2 退出码（沿用仓库约定）

```
0 证据成立
1 证据不成立（判据 1–6 任一）
2 探测失效（git 不可用 / sha256sum 缺失 / 影响面条目数为 0）
```

与 `check-boot-jar-fresh.sh` 的降级矩阵同构：**2 绝不当通过处理**。
`ci-approval-gate-it.sh` 收到 2 时打印"探测失效，不给绿"并 `exit 1`。

---

## 七、日志三态与 runbook 判据重写

runbook §1.2 现有的"已知红 / 新失败"双判据作废，改为三态：

| 日志特征（逐字比对） | 含义 | 处置 |
|---|---|---|
| `[approval-gate-it] 证据模式通过：…` | runner 无 docker，回执校验成立 | 正常。下游镜像 stage 自动执行 |
| `[gate-receipt] 证据不成立：<具体判据/类名>` | 代码变了但没重跑门禁，或回执被手改 | **本机重跑门禁并提交新回执**，不是审批缺陷 |
| `[ci-it] 未通过：` / `[ci-it] 断言失败：` / `Tests run: N, Failures: M`（M>0 或 Errors>0） | 真回归 | 查代码 |

**"已知红"这一态消失** —— 这是本设计的主要收益。

**实现约束**：`[gate-receipt]` 前缀与 `[ci-it]` 前缀必须在脚本里严格分开。
若两者混用，三态判据塌回两态，runbook 判据立刻失效。这是本轮最容易写错的地方。

runbook §1.2 需同步删除的内容：
"镜像构建需在本机或其它途径完成"、"临时注释掉门禁 stage 推一次"两条权宜手段 —— 落地后不再需要。

---

## 八、测试与判别力自检

沿用仓库现有约定（环境变量钩子 + 变异自检 + 结果记进计划文档），**不新建测试目录**。

### 8.1 `verify` 判据的变异（每条要求转红，逐条记录实测）

| 变异 | 期望 |
|---|---|
| 删除回执文件 | exit 1 |
| 回执未被 git 跟踪（`GATE_RECEIPT_FILE` 指向 `/tmp` 副本） | exit 1 |
| 改 `GATE_MANIFEST_SHA256` 一个字符 | exit 1 |
| 改 `GATE_IMPACT_SHA256` 一个字符 | exit 1 |
| 删除某一行 `GATE_CLASS_*` | exit 1（判据 5+6） |
| 某类写 `0/0/0` | exit 1（Tests run=0） |
| 某类写 `6/1/0` | exit 1（Failures>0） |
| 多塞一行不存在的幽灵类 | exit 1（判据 6） |
| `GATE_RECEIPT_VERSION=99` | exit 1 |
| 回执内容全部合法 | exit 0 |

### 8.2 影响面哈希的判别力

- **会变**：用 `GIT_INDEX_FILE` 指向临时索引副本，`git add` 一个临时 `src/main` 文件后重算 ⇒ 哈希必须变。
  全程不动真实工作树与索引。
- **不变**：同一索引连续两次调用 ⇒ 哈希必须逐字相同。
- **失效**：`git ls-files` 输出为空时 ⇒ exit 2，不得给绿。

### 8.3 窄范围实跑（本轮实际执行的验证，非全量）

前置事实（2026-11-29 实测）：本机 `docker info` 可达 ⇒ 本机走**实跑模式**，
`write` 路径可完整验证；`verify` 与 docker 无关，可独立直接调用。

顺序有依赖，不能调换（判据 1 要求回执已被 git 跟踪）：

1. `bash -n` 语法检查两个脚本。
2. 本机 `bash scripts/ci-approval-gate-it.sh` 一次：走实跑模式，生成首份回执，顺带验证 `write` 路径。
   —— 这是唯一能证明 `write` 与真实 surefire 报告对得上的检查。
3. `git add ci/approval-gate-receipt.properties` 后（进入判据 1 要求的"已被跟踪"状态），
   `bash scripts/gate-receipt.sh verify` 必须绿。此步是"哈希两边同源"的本机等价验证。
4. 8.1 / 8.2 全部变异逐条实跑并记录原样输出。
5. **不跑**全量 `mvn test`、不跑多模块全量套件。

### 8.4 无法本机验证、必须靠一次真实推送观察的项

CI 侧证据模式的真实行为（`git ls-files -s` 在 Gitee Go checkout 里的输出是否与本机一致）。
判据：推送后门禁 stage 日志出现 `[approval-gate-it] 证据模式通过`，且镜像 stage 被调度。
若出现 `[gate-receipt] 影响面哈希计算失效` ⇒ 说明 CI checkout 无索引，本设计前提不成立，须回退重议。
此风险登记在 §9 风险 3。

---

## 九、风险

| # | 风险 | 强度 | 处置 |
|---|---|---|---|
| 1 | 回执可被手工伪造，CI 无法识别 | **确定存在** | §3.1 三层缓解，均属流程约束。接受为方案代价 |
| 2 | 影响面含门禁脚本自身 ⇒ 改注释也要重跑门禁 | 确定，低频 | 接受。换取"改判据救旧回执"这条路被封 |
| 3 | CI checkout 若无 git 索引，`git ls-files -s` 失败 → 门禁恒红（退化为现状） | 中 | 失败模式是**红不是绿**，安全。§8.4 给出观察判据与回退条件 |
| 4 | 三态日志前缀混用导致 runbook 判据失效 | 中 | §7 实现约束 + §8.1 变异覆盖每条前缀 |
| 5 | 门禁清单变更（新增 IT）后忘记更新回执 → CI 红 | 确定，良性 | 正是设计意图；红信息会点名"清单哈希不符" |

---

## 十、改动清单

| 文件 | 改动 | 性质 |
|---|---|---|
| `scripts/gate-receipt.sh` | 新增：`write` / `verify` 两入口 + 影响面哈希单一实现 | 新脚本 |
| `ci/approval-gate-receipt.properties` | 新增：首份回执（本机实跑绿后生成） | 签入产物 |
| `scripts/ci-approval-gate-it.sh` | docker 探测分支 `exit 1` → 调 `gate-receipt.sh verify`；实跑绿后调 `write`；头注释重写 | 逻辑改动 |
| `docs/deployment/agent-tool-approval-gray-release.md` | §1.2 双判据 → 三态判据；删除"镜像需本机产出"及"临时注释 stage"两段 | 文档 |
| `docs/superpowers/plans/2026-11-11-agent-tool-approval-async-hip.md` | 新增一节：登记本轮裁决、实测证据、残余代价；§55.8 残余代价标注被本设计取代 | 文档 |

**零改动**：`.workflow/流水线 -202607241741.yml`、`scripts/gate-it-manifest.sh`、`scripts/ci-assert-it-ran.sh`、
`Dockerfile`、任何测试类、任何生产 Java 代码。

---

## 十一、成功判据

1. 本机实跑：`bash scripts/ci-approval-gate-it.sh` → `GATE_RC=0` 且生成回执文件。
2. 判别力：§8.1 十条变异全部转红、合法回执绿；§8.2 三项全部符合预期。原样输出记入计划文档。
3. CI（一次真实推送后）：门禁 stage 日志出现 `[approval-gate-it] 证据模式通过`，**且 `Docker 镜像构建` stage 被调度执行**。
4. 反向验证：改动任一 `src/main` 文件推送后（不重跑门禁），门禁 stage 必须红且报"影响面哈希不符"。
   —— 这一条证明门禁真的还卡得住，是本轮最重要的判据。
