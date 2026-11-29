# 审批域门禁「证据模式」— 实施计划 v1

Spec: `docs/superpowers/specs/2026-11-29-approval-gate-receipt-evidence-design.md`（v2，已按独立评审订正）
范围：新增 `scripts/gate-receipt.sh` + 新增签入回执 `scripts/approval-gate-receipt.properties` + 改 `scripts/ci-approval-gate-it.sh` + runbook §1.2 + 计划文档新节。**流水线 YAML / Dockerfile / 任何 Java 代码 / 任何测试类零改动。**
验证策略：窄范围——两个脚本 `bash -n`、本机 `ci-approval-gate-it.sh` 实跑一次（本机有 docker）、`gate-receipt.sh` 变异自检逐条实跑。**不跑 `mvn test` 全仓、不跑多模块全量套件、不新建测试目录。**

> **实现时优先遵守 spec §3 三态表、§5.1 口径与排除项、§6.1 六道判据、§6.2 退出码、§6.3 干净度断言、§7 四态措辞的逐字约定。** 本文档只钉落地顺序、每步改动点与红绿判据。凡本文与 spec 冲突，以 spec 为准；本文对 spec 的**事实性订正与落地期新发现**在 §0.2 / §0.3 逐条登记。

---

## 0. 实施前核验（已实地确认，2026-11-29）

### 0.1 与 spec 一致的事实

| 项 | spec 记 | 实测（cwd `D:/tmp/CompanyRag`，HEAD `104ca15`，`main`，写本文档前影响面内干净） |
|---|---|---|
| 门禁清单类数 | 9 | `bash scripts/gate-it-manifest.sh --classes` → 9 个类，逗号分隔 |
| 门禁 IT 按类名派生路径的匹配数 | 需 == 1 | 9 个类**逐个** `git ls-files -- "*/<类名>.java"` 均 = **1** ⇒ §5.1 的 `exit 2` 分支当前是纯防御，不会误红 |
| 仓库内 `*IT.java` 总数 | 12（9 门禁 + 3 豁免） | `git ls-files -- '*/src/test/java/*IT.java'` = **12** ✓ |
| 回执路径是否被 gitignore 拦 | 不拦 | `git check-ignore -v scripts/approval-gate-receipt.properties` → **rc=1（未拦）** ✓ |
| 仓库 jq 依赖 | 零 | `grep -l "jq " scripts/*.sh` → **无命中** ✓ |
| 本机 docker | 需可用（决定 `write` 能否验证） | `command -v docker` 命中 + `docker info` **成功** ⇒ 本机走**实跑模式**，`write` 路径可完整验证 ✓ |
| `sha256sum` / `git` / `bash` | 需可用 | `/usr/bin/sha256sum`；`git 2.40.0.windows.1`；`bash 5.2.15(1)-msys` ✓ |
| CRLF 机制（spec §5.2 W4） | blob 恒 LF，CRLF 只在检出侧 | `core.autocrlf=true`；`.gitattributes` **只对 `*.sh` 与 `.githooks/*` 强制 `eol=lf`**，Java/properties 未约束 ✓ |
| stage 串行与 YAML 零改动前提 | 三 stage 平铺 | `.workflow/流水线 -202607241741.yml`：`Maven 构建与测试`(:5) → `审批域集成测试门禁`(:26) → `Docker 镜像构建`(:38)，`:23` 注释写明「上游失败不触发下游」✓ |
| `verify.sh` 是否会连带跑门禁 | 不涉及 | `scripts/verify.sh` 只调 `check-module-deps.sh` / `check-it-tags.sh` / `preflight.sh`，**不调** `ci-approval-gate-it.sh` ⇒ 本轮改动不影响日常预检 ✓ |
| 现有 surefire 报告存量 | — | `find . -path "*/surefire-reports/*.txt"` = **173 份** ⇒ 陈旧报告清理（`ci-approval-gate-it.sh:106-114`）只删门禁类报告这条窄口径**必须保留**，否则证据模式改完后实跑模式会被上一轮报告骗绿 |

基线哈希（HEAD `104ca15`，**`gate-receipt.sh` 创建之前**，spec §5.2 原样算法）：

| 项 | 值 |
|---|---|
| `GATE_MANIFEST_SHA256` 候选 | `fa2f400062b6b1179dd01963ab01792b3a7ad3833587c0132d1f59811effb960` |
| `GATE_IMPACT_SHA256` 候选 | `a3c85b3b3675985b95dd0a1c5a4402ea7f37c0906571123a00e3353fd6457f35` |

> 这两个值**不会**出现在首份回执里：落地后影响面多了 `scripts/gate-receipt.sh`、门禁脚本自身也被改写，哈希必然变。记在这里只为 Task 0 的判别力探针当基准，以及「Task 3 改完脚本后哈希确实变了」的反向核对。

**spec §8.2 的核心命题已实测通过（2026-11-29，原样输出见 Task 0）**：同一集合下把一个 `src/main` 路径的 blob 换掉，影响面哈希由
`a3c85b3b…` 变为 `d69c21ed3c01763d9d7b7fb38d808c74c2113146a56f84daea3bf538d3f164db`，**且条目数保持 366 不变**
⇒ 判别力来自**内容**而非集合大小，spec §8.2 对 v1 的 S3 批评在本实现里不成立。**设计前提成立，允许落地。**

### 0.2 对 spec 的事实性订正（不改 spec 任何结论）

1. **影响面条目数：`*/src/main/*` 现为 343 条，不是 342。** 实测分组：
   `*/src/main/*` = **343** + `pom.xml`/`*/pom.xml` = **11**（根 1 + 模块 10）+ 门禁 IT 派生路径 = **9** + 门禁脚本 = **3** ⇒ 合计 **366**。
   成因：spec 的 342 是在 `dc38a5b`（文档向量化熔断收口，新增 `EmbeddingGateway.java`）**之前**测的。
   ⇒ spec §5.1 的「365 → 创建后 366」应读作「**366 → 创建后 367**」。**这只是记账数字，不影响任何判据。**
2. **「已知红」23 处的分布已核实无误**：runbook **8** + 计划文档 **13** + `2026-11-11` spec **1** + `ci-approval-gate-it.sh` **1** = **23**，与 spec §10 提醒一致。本轮 spec 自身另有 4 处（全仓合计 27），属历史时点原值，**不回改**。
3. **spec §6.3 末段「当前工作树状态提醒」已过期**：spec 记录的 `DocumentPublishApprovalPipelineIT.java` 已修改未暂存、`EmbeddingGateway.java` 未跟踪，**现均已提交**（影响面内 `git ls-files --others --exclude-standard -- '*/src/main/*' 'pom.xml' '*/pom.xml'` 与 `git diff --name-only -- <同>` **均为空**；`git status --porcelain` 仅剩本轮新增的计划/spec 文档，均在影响面之外）。
   ⇒ spec §8.3 第 0 步「先提交本轮代码改动」**已天然满足**，但**不能当作恒真**：Task 4 之前仍必须重跑该检查，因为 Task 1/3 会新增与改写影响面内文件（见 §3 Task 4 第 1 步）。

### 0.3 落地期新发现（spec v2 未覆盖，本计划必须处理）

| # | 发现 | 等级 | 处置 |
|---|---|---|---|
| N1 | **回执文件的 CRLF 陷阱（已实测证实）**：`git check-attr text eol -- scripts/approval-gate-receipt.properties` → **`text: unspecified` / `eol: unspecified`**（`.gitattributes` 只对 `*.sh` 与 `.githooks/*` 强制 `eol=lf`）。`core.autocrlf=true` 下 blob 是 LF，但**重新检出后 Windows 工作树会变成 CRLF**。若 verify 直接 `[ "$a" -eq 0 ]` 之类的宽松比较，`\r` 会让本机「刚写完绿、别人重新 clone 后红」——**潜伏型假红**，且 CI（Linux 检出 LF）永远复现不了 | **警告** | verify 解析回执**必须先 `tr -d '\r'`**（读一次、清洗一次、后续只用清洗后的变量）。Task 2 增加**变异 #12**：把工作树里的回执转成 CRLF，verify **必须仍 exit 0**。**不改 `.gitattributes`**（动它会影响全仓 `*.properties`，超出本轮边界） |
| N2 | **`git ls-files --error-unmatch` 的三态退出码未分类（机制与本文初稿假设相反，已实测订正）**：<br>· 仓库内**相对**路径 + 未跟踪 → rc=**1**，`error: pathspec '…' did not match any file(s) known to git`<br>· 仓库内**绝对**路径 + 未跟踪 → rc=**1**，**文案与相对路径逐字相同**（初稿「绝对路径会把原因劫持成路径在仓库外」的说法**被实测否证**）<br>· **仓库外**路径（绝对或 `../` 相对）→ rc=**128**，`fatal: … is outside repository at '…'` | **警告** | 真正的风险不是文案，是 **rc=128 落在 0/1/2 三值之外**：若写成 `if git ls-files --error-unmatch …; then`，128 会被静默归入「证据不成立」，而它其实是**探测配置失效**（`GATE_RECEIPT_FILE` 指到了仓库外），按 spec §6.2 应 `exit 2`。⇒ 必须**显式分流 rc=1 与 rc≥2**；同时仍做路径归一 `RECEIPT_REL="${GATE_RECEIPT_FILE#"$ROOT_DIR"/}"`，理由降级为「让报错文案与 §6.3 三条断言的 pathspec 保持同一形态」，**不再是**「防文案劫持」。判据 1 仍拆两步分别报错：不存在 → `…：回执文件不存在：<路径>`；存在但未跟踪（rc=1）→ `…：回执未被 git 跟踪，本地产物不算证据：<相对路径>`；rc≥2 → `探测失效：回执路径无法被 git 解析：<路径> / <git 原样报错>` |
| N3 | **`write` 必须先 `git add scripts/gate-receipt.sh`**：影响面哈希读**索引**。新脚本若只是磁盘文件而未入索引，`git ls-files -s -- scripts/gate-receipt.sh` 返回**空**，写出的回执**不含**该 blob ⇒ 提交后 CI 重算多一条 ⇒ **首份回执当场红** | **严重** | 顺序钉死在 Task 4：**先 `git add` 新脚本与改写脚本 → 再跑门禁实跑生成回执**。§6.3 的「无未跟踪文件」断言（pathspec 含 `scripts/gate-receipt.sh`）会**主动拦住**忘记 add 的情况，这是设计自洽的体现，不得为了让 write 跑通而把该文件从断言 pathspec 里摘掉 |
| N4 | **spec §6.2 与 §7 的字面前缀有重叠**：§6.2 要求门禁脚本在 rc=2 时打印 `[gate-receipt] 探测失效，不给绿：<原因>`，而 `gate-receipt.sh` 自己也打印 `[gate-receipt] 探测失效：<原因>` ⇒ 同一事件**两行同前缀** | **建议** | **两处措辞都按 spec 原样实现，不做「消重」优化**。runbook §1.2 第 3 态的匹配字面统一写成**前缀** `[gate-receipt] 探测失效`（不要求紧跟冒号），两行都能命中；第 2 态写前缀 `[gate-receipt] 证据不成立`。两者互斥，四态不塌。此写法写进 Task 5，避免实施者「顺手统一措辞」把四态改塌 |

---

## 1. 改动清单

| # | 文件 | 改动 | Task |
|---|---|---|---|
| 1 | `scripts/gate-receipt.sh`（新增） | `write` / `verify` 两入口 + 影响面哈希**单一实现** + `write` 干净度前置断言 + 六道判据 + 退出码 0/1/2 | Task 1/2 |
| 2 | `scripts/approval-gate-receipt.properties`（新增，签入产物） | 本机实跑绿后由 `write` 生成，**不手写** | Task 4 |
| 3 | `scripts/ci-approval-gate-it.sh` | 两态 → **三态**：docker 探测失败不再 `exit 1` 而调 `verify`；实跑绿后调 `write`；`SKIP_DOCKER=1` 不写不校验；头注释重写（含 `:5-8` 那段「已知红/不得改成 warn」的现行结论） | Task 3 |
| 4 | `docs/deployment/agent-tool-approval-gray-release.md` | §1.2 双判据 → **四态**；删除「镜像需本机产出」「临时注释门禁 stage」两段权宜手段（但保留「平台无 `allowFailure`」「不得 `exit 0` 式跳过」两条机制事实）；`:34` 的 🔴 裁决块改为指向本轮裁决；**并同步 `:750-753` 的 §6.3 章首阅读约定** —— 它写着「§1.2 是『灰度前必做 + 已知红判据』的现行口径」，本轮删掉已知红判据后该指针会指向不存在的内容 | Task 5 |
| 5 | `docs/superpowers/plans/2026-11-11-agent-tool-approval-async-hip.md` | 新增 **§62**：登记本轮裁决、实测证据（变异原样输出）、残余代价；在 §55.8 残余代价第 1 条旁注「已被 §62 取代」 | Task 6 |
| 6 | `.workflow/流水线 -202607241741.yml` / `scripts/gate-it-manifest.sh` / `scripts/ci-assert-it-ran.sh` / `Dockerfile` / `prometheus-rules.yml` / 任何 `*.java` | **零改动** | — |

---

## 2. 前置决策（已定，实施时不再讨论）

1. **口径是「Java 产物面 + 门禁自身」**，不是「镜像内容面」。`agent_skills/`（49 文件）与 `maven-settings.xml` 是**显式排除项**，不是遗漏（spec §5.1 S1）。**不得**「顺手加宽」——加宽等于让哈希声称门禁没验证过的东西。
2. **算法只用 `git ls-files -s` 的 blob id**，不用工作树内容哈希（spec §5.2）。`LC_ALL=C sort -u` 两个限定词都不可省：前者防 locale 漂移，后者防 pathspec 交叉命中导致哈希随书写顺序变。
3. **清单只由调用方传入**（spec §6.1 P1）。`gate-receipt.sh` 内部**绝不**调 `gate-it-manifest.sh`；空清单参数 ⇒ `exit 2`。
4. **退出码三值，2 绝不当通过处理**（与 `check-boot-jar-fresh.sh` 降级矩阵同构）。`ci-approval-gate-it.sh` 收到 2 一律 `exit 1`。
5. **`GATE_RUN_AT` 不做时效判定**（spec §4）。判据只有哈希与逐类数字，**不得**新增「多久算过期」参数。
6. **`SKIP_DOCKER=1` 既不写也不校验回执**（spec §3.1）。它的语义是「我在排查，结果不可信」，方向安全（无 docker 的 CI 上被注入只会更红）。
7. **门禁 IT 路径按类名逐个派生**，匹配数 != 1 ⇒ `exit 2`。**禁止**用 `*/src/test/java/*IT.java` 通配（会把 3 个豁免类卷进影响面）。
8. **回执的 `GATE_CLASS_*` 逐类数字取自 `ci-assert-it-ran.sh` 已验证过的 surefire 汇总行口径**，`write` 内部**复用同一份解析式**（同文件内实现，不另写第二份语义不同的解析）。
9. **不改 `.gitattributes`**（N1 用 `tr -d '\r'` 解决）；**不给 `verify.sh` 加回执新鲜度检查**（spec §2 非目标 3）。

---

## 3. 任务顺序（顺序有硬依赖，不能调换）

> **推送目标已实测确认（2026-11-29）**：本仓库有**两个远端** —— `gitee` = `https://gitee.com/LongHuDaoChang/CompanyRag.git`（**Gitee Go 流水线跑在这里**）与 `origin` = `https://github.com/hulongfu/CompanyRag.git`。**Task 7 的所有推送必须是 `git push gitee main`**；推到 `origin` 不会触发流水线，会让人误判「证据模式没生效」。
> 当前 `main...gitee/main` **ahead 1**（spec v2 的 docs 提交未推），Task 7 第 1 步会把它与实现一起带上去 —— 该提交只动 `docs/superpowers/specs/`，在影响面之外，**不会**让门禁红。
> 生效的唯一流水线文件是 **`.workflow/流水线 -202607241741.yml`**；runbook 6.3 第 18 条提到的 `.gitee/workflows/ci.yml` **目录已不存在**（6.3 第 19 条记录的那次「平台加载的是另一个 YAML」的结论仍成立），本轮同样不新建。

### Task 0 — go/no-go：影响面哈希判别力前置探针（spec §8.2，先于任何代码）

**为什么排在写代码之前**：spec §8.2 明写「『内容变』这一项若测不出哈希变化，说明整个设计前提不成立，**必须停止落地**」。这一步失败，后面全部作废。

**状态：✅ 已通过（2026-11-29，实测见本节末）。** 本 Task 从「落地前置闸门」降级为**可复现的判别力自证**：Task 3 改写完门禁脚本、Task 1 新增 `gate-receipt.sh` 之后，影响面哈希必然相对 §0.1 基线变化，届时**复跑本段**确认「变化来自预期的两条脚本 + 新脚本」而不是意外漂移。

用 `GIT_INDEX_FILE` 指向**由 `git read-tree HEAD` 重建的副本索引**做变异（**不要用 `cp .git/index`**：既被 agent harness 的写文件禁令拦下，又会把 stat 缓存一起带进副本，反而更难解释），全程不动真实索引与工作树：

```bash
cd D:/tmp/CompanyRag
export GIT_INDEX_FILE="$LOCALAPPDATA/Temp/gate-probe-idx"   # 副本索引，git 自己创建
git read-tree HEAD
IMP() { { git ls-files -s -- '*/src/main/*' 'pom.xml' '*/pom.xml'
    for c in $(bash scripts/gate-it-manifest.sh --classes | tr ',' ' '); do
        git ls-files -s -- "*/$c.java"; done
    git ls-files -s -- scripts/gate-it-manifest.sh scripts/ci-approval-gate-it.sh scripts/ci-assert-it-ran.sh
  } | LC_ALL=C sort -u | sha256sum | cut -d' ' -f1'; }

echo "① 不变（基准）: $(IMP)"                  # 期望 == a3c85b3b…（§0.1 基线）
echo "② 再算一次   : $(IMP)"                  # 期望与 ① 逐字相同

# ③ 内容变（核心命题）：文件集合不变，只有 blob 变。
#    用仓库里已存在的另一个 blob（README.md）顶替，不造新对象、不写任何文件
P=company-rag-document/src/main/java/com/company/rag/document/pipeline/VectorizeStep.java
git update-index --cacheinfo 100644,$(git rev-parse HEAD:README.md),$P
echo "④ 内容变后   : $(IMP)"                  # 期望与 ① 不同 —— 本轮设计的命根子

# ⑤ 失效：空索引
GIT_INDEX_FILE="$LOCALAPPDATA/Temp/gate-probe-empty" git read-tree --empty
echo "⑤ 空索引条目数: $(GIT_INDEX_FILE="$LOCALAPPDATA/Temp/gate-probe-empty" git ls-files -s | wc -l)"  # 期望 0 ⇒ 脚本必须 exit 2

unset GIT_INDEX_FILE
echo "⑥ 真实索引未受影响: $(git status --porcelain | wc -l) 行"   # 期望 = 本轮新增文档数，且不含 P
git ls-files -s -- "$P"                                              # 期望 blob 仍是原值
```

判据：**④ 与 ① 不同**、**② 与 ① 相同**、**⑤ = 0**、**⑥ 不含 `$P`**。缺一即停，回 spec §8.2 重议。

**实测结论（2026-11-29，计划编写阶段已实跑，原样输出）**：

```
① 基准      = a3c85b3b3675985b95dd0a1c5a4402ea7f37c0906571123a00e3353fd6457f35
② 再算      = a3c85b3b3675985b95dd0a1c5a4402ea7f37c0906571123a00e3353fd6457f35   ← 与 ① 逐字相同
③ 变异      VectorizeStep blob  d344fb0168d7be987939043ed5252c264d36601b
                                → 087c711f96a5cb56fce62f83f2cd7f635e780c3c (= HEAD:README.md)
④ 内容变后  = d69c21ed3c01763d9d7b7fb38d808c74c2113146a56f84daea3bf538d3f164db   ← 与 ① 不同 ✓
   变异后集合条目数 = 366（与变异前相同）  ← 判别力来自内容，不是集合大小（spec §8.2 S3 不成立）
⑤ 空索引    = 0 条                                                              ← 脚本必须 exit 2 ✓
⑥ git status --porcelain = 仅本计划文档一行；VectorizeStep 真实 blob 仍 d344fb01…；
   .git/index mtime 早于本次探针 ⇒ 真实索引未被写过 ✓
```

⇒ **spec §8.2 的 go/no-go 已通过，设计前提成立，允许落地。** 上面那份命令是**可复现**的（不依赖临时文件写权限），Task 4 之后若有人怀疑哈希可信度，直接复跑本段。

### Task 1 — `scripts/gate-receipt.sh`：骨架 + 影响面哈希单一实现

单一实现、两个入口（对齐 `check-boot-jar-fresh.sh`「同一判据只此一份」原则）。

```
scripts/gate-receipt.sh write  <逗号分隔清单>     # 实跑绿后生成回执
scripts/gate-receipt.sh verify <逗号分隔清单>     # 证据模式校验回执
环境变量：GATE_RECEIPT_FILE  回执路径（默认 scripts/approval-gate-receipt.properties）
退出码：0 证据成立 / 1 证据不成立（判据 1–6）/ 2 探测失效
```

**必须先写对的四件基础设施**（Task 2 的六道判据全建立在它们之上）：

1. **参数与路径归一**
   - 第 1 参非 `write|verify` ⇒ 打印用法并 `exit 2`。
   - 第 2 参（清单）为空 ⇒ `[gate-receipt] 探测失效：清单参数为空，拒绝判定` 并 `exit 2`。**不得**自己去取清单。
   - `cd "$ROOT_DIR"` 后 `RECEIPT_REL="${GATE_RECEIPT_FILE#"$ROOT_DIR"/}"`，后续 git 调用只用 `RECEIPT_REL`。归一的理由是**让判据 1 与 §6.3 三条断言的 pathspec 保持同一形态**（N2 实测订正：绝对/相对路径的「未跟踪」报错文案逐字相同，故归一**不是**为了防文案劫持）。
2. **工具可用性探测**：`git` / `sha256sum` 任一缺失 ⇒ `exit 2`。
3. **影响面 pathspec 的唯一定义**（写成一个函数/数组，`write`/`verify`/§6.3 断言三处共用，**不许抄两份**）：
   - `'*/src/main/*'`、`'pom.xml'`、`'*/pom.xml'`
   - 清单每个类名 → `"*/<类名>.java"`；**每个类单独 `git ls-files` 数一遍，!= 1 即 `exit 2` 并点名该类**
   - `scripts/gate-it-manifest.sh`、`scripts/ci-approval-gate-it.sh`、`scripts/ci-assert-it-ran.sh`、`scripts/gate-receipt.sh`
   - **不含** `scripts/approval-gate-receipt.properties`（自指排除，spec §5.1）
4. **哈希函数**：三组 pathspec 的 `git ls-files -s` 输出合并 → `LC_ALL=C sort -u` → `sha256sum | cut -d' ' -f1`；**条目数为 0 ⇒ `exit 2`**。
   清单哈希：`printf '%s' "<清单>" | sha256sum | cut -d' ' -f1`（**`printf '%s'` 不带结尾换行**，spec §4 字节约定）。

判据：

```bash
bash -n scripts/gate-receipt.sh                                    # 语法
bash scripts/gate-receipt.sh;                    echo "rc=$?"      # 期望 rc=2（用法/无参数）
bash scripts/gate-receipt.sh verify "";          echo "rc=$?"      # 期望 rc=2（空清单）
bash scripts/gate-receipt.sh write  "FooIT";     echo "rc=$?"      # 期望 rc=2（IT 路径匹配数!=1）
```

> 第三条同时验证「匹配数 != 1 ⇒ exit 2」这条防御分支**真的可达**（否则它只是纸面判据）。

### Task 2 — `verify` 六道判据 + `write` 干净度断言 + 变异自检

**`verify` 六道判据（spec §6.1，逐条打印类名与原因，不允许只报「校验失败」）**，全部读**同一份清洗后的回执内容**（`tr -d '\r'`，N1）：

| # | 判据 | 报错前缀与措辞（**逐字实现**） |
|---|---|---|
| 1a | 回执文件存在 | `[gate-receipt] 证据不成立：回执文件不存在：<路径>` |
| 1b | 回执被 git 跟踪：`git ls-files --error-unmatch "$RECEIPT_REL"`，**必须接住 rc 再分流**（N2 实测：未跟踪 rc=**1**，仓库外路径 rc=**128**） | rc=1 → `[gate-receipt] 证据不成立：回执未被 git 跟踪，本地产物不算证据：<相对路径>`；rc≥2 → `[gate-receipt] 探测失效：回执路径无法被 git 解析：<路径>` + git 原样报错。**禁止**写成 `if git ls-files …; then`，那会把 128 静默吞成「证据不成立」 |
| 2 | `GATE_RECEIPT_VERSION` == `1` | `[gate-receipt] 证据不成立：回执版本为 <值>，脚本期望 1` |
| 3 | 现场重算清单哈希 == `GATE_MANIFEST_SHA256` | `[gate-receipt] 证据不成立：门禁清单哈希不符（清单成员变了）` |
| 4 | 现场重算影响面哈希 == `GATE_IMPACT_SHA256` | `[gate-receipt] 证据不成立：影响面哈希不符（生产代码或门禁脚本已变更，必须重跑门禁）` |
| 5 | 清单每个类都有 `GATE_CLASS_<类名>=n/0/0` 且 `n > 0` | 缺类：`…：回执缺少类 <X> 的逐类结果`；`n=0`：`…：<X> 记录为 0 个用例，等于整类被跳过`；`f/e≠0`：`…：<X> 记录为 <n>/<f>/<e>，存在失败或错误` |
| 6 | `GATE_CLASS_*` 行数 == 清单类数 | `[gate-receipt] 证据不成立：回执逐类行 <M> 条，清单类数 <N> 条` |

**`write` 的干净度前置断言（spec §6.3，第一件事，任一不满足 ⇒ `exit 2` 且不写文件）**：三条检查**必须用与哈希完全相同的 pathspec 集合**（含 `scripts/gate-receipt.sh`，**不含回执自身**，N3）：

1. `git diff --name-only -- <pathspec…>` 为空（无未暂存改动）
2. `git ls-files --others --exclude-standard -- <pathspec…>` 为空（无未跟踪文件）
3. `git diff --name-only --diff-filter=D -- <pathspec…>` 与 `git diff --cached --name-only --diff-filter=D -- <pathspec…>` 均为空（无未提交删除）

违反时报错**必须点名文件**，形如 `[gate-receipt] 探测失效：影响面内存在未暂存改动，拒绝写回执：` + 逐行文件列表。

`write` 的其余动作：`GATE_RUN_AT` 用 `date +%Y-%m-%dT%H:%M:%S%:z`；逐类数字按 §2 决策 8 从 surefire 汇总行解析；写完打印路径并提示「请 `git add` 后与触发它的代码变更同一次提交」。

**变异自检（spec §8.1 十一条 + 本文 N1/N2 各一条 = 13 条，逐条实跑并把原样输出记进计划 §62）**：

| # | 变异 | 期望 |
|---|---|---|
| 1 | 删除回执文件 | 1（1a） |
| 2 | **在仓库内**新建合法内容回执副本且**不 `git add`**，`GATE_RECEIPT_FILE` 指向它 | 1（1b）—— 报错文案必须是「回执未被 git 跟踪」（spec W1）。绝对与相对两种传法**都要跑**，实测两者 git rc 均为 1 且文案逐字相同 |
| 3 | 改 `GATE_MANIFEST_SHA256` 一个字符 | 1（判据 3） |
| 4 | 改 `GATE_IMPACT_SHA256` 一个字符 | 1（判据 4） |
| 5 | 删除某一行 `GATE_CLASS_*` | 1（判据 5+6） |
| 6 | 某类写 `0/0/0` | 1（判据 5） |
| 7 | 某类写 `6/1/0` | 1（判据 5） |
| 8 | 多塞一行不存在的幽灵类 | 1（判据 6） |
| 9 | `GATE_RECEIPT_VERSION=99` | 1（判据 2） |
| 10 | `verify` 传空清单参数 | **2** |
| 11 | 回执内容全部合法 | **0**（反向对照） |
| 12 | **（N1）把工作树里的回执转成 CRLF**（`git add` 之后改，索引保持 LF） | **0** —— 证明换行符不影响判定。改完必须还原并 `git status` 确认干净 |
| 13 | **（N2）`GATE_RECEIPT_FILE` 指向仓库外路径**，如 `/c/Windows/win.ini` 或 `../../x.properties` | **2**（探测失效）—— 实测 git rc=**128**；若脚本写成 `if` 判断会得到 1，本条即为此而设 |

> 变异 2/12 会真的动仓库文件：**在临时分支上做**，做完 `git checkout --` / `git clean -f` 还原，并确认 `git status --porcelain` 回到影响面内为空。变异 13 只指仓库外只读路径，不动仓库文件。

`write` 干净度断言的判别力（spec §11 判据 3）：人为 `echo "" >> <某个 src/main 文件>` 后调 `write`，必须 **`exit 2` 且不生成/不覆盖回执文件**；随后 `git checkout --` 还原并复跑一次断言通过。

### Task 3 — `scripts/ci-approval-gate-it.sh`：两态 → 三态

改动点只有三处，**其余一行不动**（清单获取、陈旧报告清理、`-pl` 派生、`ci-assert-it-ran.sh` 独立断言全部保持原样）。锚点按 `104ca15` 版实测行号（全文件 140 行）：

1. **第 2 步 docker 探测的 `if/elif/else` 块（`:88-98`）改为置模式位，不再 `exit 1`**（现有两处 `exit 1` 在 `:93` 与 `:96`）：
   ```
   SKIP_DOCKER=1            → RECEIPT_MODE=none     （打印原有 warn 行，直接进实跑）
   command -v docker 失败    → RECEIPT_MODE=verify   （不再 exit 1）
   docker info 失败         → RECEIPT_MODE=verify   （不再 exit 1）
   两者都可用               → RECEIPT_MODE=write    （打印现有 docker 版本行）
   ```
   `RECEIPT_MODE=verify` 时**必须在 docker 探测分支内就地完成 verify 调用并 `exit`**，**绝不能**继续往下走到清报告 / `mvn`（证据模式不跑测试）。
   - rc=0 → 打印 `[approval-gate-it] 证据模式通过：<回执路径> 与当前代码哈希匹配` 后 `exit 0`
   - rc=1 → `exit 1`（判据细节由 `gate-receipt.sh` 自己打印，本脚本不重复）
   - rc=2 → 打印 `[gate-receipt] 探测失效，不给绿：见上方 gate-receipt.sh 输出`（spec §6.2 字面）后 `exit 1`
2. **末尾实跑绿之后（`:139` 之前）追加 `write`**：仅当 `RECEIPT_MODE=write`。`write` 非 0 时**门禁整体判红**（`exit 1`）并打印 `[approval-gate-it] 门禁已实跑通过，但回执不可产出：<见上方 gate-receipt 输出>`。理由：回执写不出 = 索引/工作树不一致 = 这次绿描述的对象不可信（spec §6.3）。
3. **头注释重写（`:1-48`）**：删掉 `:5-8`「该 stage 必然红 / 刻意保留的已知红」的**当前状态声明**，改写为三态说明；`SKIP_DOCKER=1` 的注释补「既不写也不校验回执」；退出码注释从「0 门禁通过；1 任一步失败（含 runner 无 Docker）」改为三态语义。
   **保留**「不得把 Docker 探测改成 warn 后跳过——那会让门禁变成假绿」这句的**精神但改其指**：现在禁止的是「`exit 0` 式跳过」，证据模式是**换凭据**不是跳过。措辞不得让后来人以为可以再把 verify 也去掉。

**日志前缀纪律（spec §7，本轮最容易写错的地方）**：`[gate-receipt]` 与 `[ci-it]` 与 `[approval-gate-it]` 三个前缀严格分工；「证据不成立」与「探测失效」两种措辞**绝不混用**；一旦混用，runbook 四态立刻塌回两态。

判据：

```bash
bash -n scripts/ci-approval-gate-it.sh
git add scripts/gate-receipt.sh scripts/ci-approval-gate-it.sh    # 入索引，N3
# 影响面哈希必须已相对 §0.1 基线变化（脚本自身在影响面内）
{ git ls-files -s -- '*/src/main/*' 'pom.xml' '*/pom.xml'
  for c in $(bash scripts/gate-it-manifest.sh --classes | tr ',' ' '); do git ls-files -s -- "*/$c.java"; done
  git ls-files -s -- scripts/gate-it-manifest.sh scripts/ci-approval-gate-it.sh scripts/ci-assert-it-ran.sh scripts/gate-receipt.sh;
} | LC_ALL=C sort -u | sha256sum | cut -d' ' -f1                 # 期望 != a3c85b3b…
# 证据模式当前必须红（还没有回执）：用「有 git 无 docker」的 PATH 精确复现托管 runner
env -i PATH="/mingw64/bin:/usr/bin:/bin" bash -c 'command -v docker >/dev/null && echo "遮蔽失败" || echo "docker 已遮蔽"'
env -i PATH="/mingw64/bin:/usr/bin:/bin" bash scripts/ci-approval-gate-it.sh; echo "GATE_RC=$?"
```

**本地复现 runner 的遮蔽 PATH 已实测找到（2026-11-29）**：

| PATH | git | sha256sum | docker | 用途 |
|---|---|---|---|---|
| `/usr/bin:/bin` | **MISSING** | 有 | 无 | ✗ 会先撞「git 缺失」⇒ 只能验 `exit 2` 探测失效分支，验不到证据模式 |
| **`/mingw64/bin:/usr/bin:/bin`** | `/mingw64/bin/git` | 有 | **MISSING** | ✓ **精确复现「runner 有 git、无 docker」**，`git ls-files -s` 在该 PATH 下实测正常输出 |

⇒ **三态切换分支可在 CI 之外完整验证**，不必只依赖 spec §8.4 的一次真实推送观察。期望：无回执时 `GATE_RC=1` 且日志含 `[gate-receipt] 证据不成立：回执文件不存在`；Task 4 生成并 `git add` 回执后，同一条命令应变成 `GATE_RC=0` 且日志含 `[approval-gate-it] 证据模式通过`。这条「同一命令、仅回执存在与否导致红→绿」的对照，是 Task 4 判据 5 之外**最强的一次端到端验证**，务必留存原样输出。

> 遮蔽只改子进程 PATH，**不要**为此给脚本加任何测试钩子环境变量。

### Task 4 — 本机实跑生成首份回执（`write` 路径的唯一真实验证）

**顺序不可调换**（spec §8.3）：

1. **确认影响面内干净**：`git diff --name-only -- '*/src/main/*' 'pom.xml' '*/pom.xml'` 与 `git ls-files --others --exclude-standard -- <同上>` 均为空。
   —— §0.2 第 3 条记录的「工作树已干净」是**计划编写时点**的事实，Task 1/3 动过脚本后**必须重跑**本步。
2. `git add scripts/gate-receipt.sh scripts/ci-approval-gate-it.sh`（N3：`write` 前新脚本必须已入索引，否则首份回执当场被 §6.3 断言拒绝或写出少一条 blob 的回执）。
3. 本机实跑一次门禁（约 2 分钟量级，9 类 IT + Testcontainers）：
   ```bash
   JAVA_HOME=D:/programFile/java/jdk-17 \
   MAVEN_REPO_LOCAL=D:/programFile/ai-repository \
     bash scripts/ci-approval-gate-it.sh; echo "GATE_RC=$?"
   ```
   判据：`GATE_RC=0`、9 类 `[ci-it] 通过`、`scripts/approval-gate-receipt.properties` 已生成、逐类数字与 surefire 汇总行**逐字对得上**。
4. `git add scripts/approval-gate-receipt.properties`（进入判据 1 要求的「已被跟踪」状态。`git ls-files --error-unmatch` 读的是**索引**而非 HEAD，故 `git add` 即满足、不必先 commit；该语义由本步第 5 步的 `rc=0` 顺带证实 —— 若它要求已提交，此处必然红）。
5. `bash scripts/gate-receipt.sh verify "$(bash scripts/gate-it-manifest.sh --classes)"; echo "rc=$?"` ⇒ **期望 0**。
   这一步是「哈希两边同源」的**本机等价验证**，也是首份回执的自校验。
5b. **端到端红→绿对照（Task 3 判据的后半，最强的一条验证）**：
    ```bash
    env -i PATH="/mingw64/bin:/usr/bin:/bin" bash scripts/ci-approval-gate-it.sh; echo "GATE_RC=$?"
    ```
    期望 **`GATE_RC=0`** 且日志含 `[approval-gate-it] 证据模式通过`。
    与 Task 3 判据里**同一条命令**在无回执时的 `GATE_RC=1` 构成对照 ⇒ 证明「三态切换 + 判据 1–6 + 哈希同源」整条链路成立，而不只是 `verify` 单点可用。
6. 跑 Task 2 的全部 13 条变异 + 干净度断言判别力，原样输出留存给 Task 6。

### Task 5 — runbook §1.2：双判据 → 四态

改 `docs/deployment/agent-tool-approval-gray-release.md`（全文件 1029 行）。锚点按 `104ca15` 版**实测行号**：

1. **`:34`** 的 🔴 块（「2026-11-28 裁决（计划文档 §55）：CI 上该 stage 是『已知红』，本节命令必须在本地手工执行」）→ 改为「🟢 2026-11-29 裁决（计划 §62）：CI 无 docker 时走**证据模式**，校验签入回执；本地实跑仍是**产出回执**的唯一途径，故本节命令从『灰度前必做的验证』改为『改动生产代码后必做的回执产出』」。
2. **`:40-45`「已知红的判据」+ `:47-55`「新失败的判据」** 两段 → 替换为 spec §7 的**四态表**，字面前缀按 N4 的写法：
   | 日志前缀（逐字） | 含义 | 处置 |
   |---|---|---|
   | `[approval-gate-it] 证据模式通过` | runner 无 docker，回执校验成立 | 正常，下游镜像 stage 自动执行 |
   | `[gate-receipt] 证据不成立` | 代码变了没重跑门禁，或回执被手改 | **本机重跑门禁并提交新回执**，不是审批缺陷 |
   | `[gate-receipt] 探测失效` | 环境层面算不出哈希 | **重跑门禁完全无效**，按原因修环境；发生在 CI 则按 spec §8.4 判定是否回退 |
   | `[ci-it] 未通过：` / `[ci-it] 断言失败：` / `Tests run: N, Failures: M`(M>0 或 Errors>0) | 真回归 | 查代码 |
   并明写一句：**「已知红」这一态自 2026-11-29 起不存在**；前三个前缀互斥，出现任一个就不要再按另一个处置。
   `:54-55` 那句「已知红**必然**先打印 docker 缺失那行且**完全没有** `Tests run:` 行」的**区分技巧要保留其形、改其神**：改为「证据模式与实跑模式互斥 —— 出现 `证据模式通过` 时必然没有任何 `Tests run:` 行」，否则新同学会拿它去判一个已不存在的态。
3. **删除**两段权宜手段：**`:56-61`**（「所以『需本机构建镜像』的真实含义…只有『删 stage』或『让脚本 exit 0』两条路」）与 **`:86-93`**（「⚠️ Gitee Go 在机制上无法把 stage 标注为允许失败」+「两个可选操作：本机 `docker build` 推 registry / 临时注释掉门禁 stage 推一次」）。删除处补一句指向四态表，并保留两句**仍然成立的机制事实**（它们是本轮方案的出发点，不能当成错误删掉）：① 平台 stage 策略只有 `blocked/failFast/retry/timeout/triggerMode`，**无 `allowFailure`/`continueOnError`** ⇒ 只能靠「换凭据」而非「标记允许失败」解绕；② **不得**把 docker 探测改成 `exit 0` 式跳过（假绿，触碰 P-5 红线）。再加一句诚实残余：**回执可被手工伪造，CI 无法识别（spec §9 风险 1），故回执变更必须与触发它的代码变更同一次提交**。
4. **`:101-105`「P-3 之后」与 `:106-118`「§42 之后 / `run-it.sh` 外部口径」** 两块**保留**（清单同源、外部口径的结论仍然成立），只把「该 stage 在托管 runner 上必然红，**故本节由可选预检升级为灰度前必做项**」的措辞订正为「无 docker 时走证据模式；本节的本机执行仍是**产出/刷新回执**的必做项」。
5. **`:119-136`** 的必跑命令块保留，把 `bash scripts/ci-approval-gate-it.sh` 提为**首选入口**（它会顺手写回执，且自带陈旧报告清理与独立断言），展开的 `mvn` 命令降级为「需要自定义 `-o` / 仓库路径时使用」——`:134-136` 现有那句建议正好是反过来的主次，需对调。
6. **`:138-157`** 的 2026-11-25 实跑结果表与 `:155-157` 的 §52 快照**原值保留**（历史时点），只补一行「2026-11-29 起该表口径由回执文件承载，见 `scripts/approval-gate-receipt.properties`」。
7. **新增第 7 处（原计划漏项，实测发现）**：`:750-753` 的 §6.3 章首阅读约定写着「**§1.2 是『灰度前必做 + 已知红判据』的现行口径**，计划 §55 是方案 D 的裁决依据」。本轮把 §1.2 的「已知红判据」删掉后，**这句话会变成指向不存在内容的失效指针** —— 必须同步改为「§1.2 是『回执产出 + 四态判据』的现行口径，计划 §62 是证据模式的裁决依据（§55 的常驻红裁决已被其取代）」。这是 §61 刚立的「不要靠编号/位置推断语义」惯例的直接应用。

> **历史时点原值不回改**（spec §10 提醒 + 计划 §56.1 惯例）：runbook 6.3 各条、计划 §54/§55/§59、`2026-11-11` spec 里那 23 处「已知红」**一字不动**，只在计划新节说明哪些**当前状态声明**已被本轮取代。

### Task 6 — 计划文档新增 §62 + spec 状态回写

1. `docs/superpowers/plans/2026-11-11-agent-tool-approval-async-hip.md` 末尾追加 **§62「审批域门禁证据模式：解除 CI 镜像 stage 串行阻断（取代 §55 方案 D 的常驻红裁决）」**（现有最大节号为 §61，`:9148`，故 §62 顺号正确），按该文档既有体例写：触发点 → 裁决 → 实测证据（Task 0 探针原样输出、Task 2 十三条变异、Task 3/4 的遮蔽 PATH 端到端红→绿对照，**原样贴命令与输出**）→ 改动清单表 → 残余代价（spec §3.2 假绿窗口 + §9 风险 1/2/7）→ 未变更项显式登记。
   并在 **§55.8 残余代价第 1 条（`:8012`「下游『Docker 镜像构建』stage 被串行阻断」）** 下方**追加**一行交叉引用：「→ 2026-11-29 由 §62 取代，镜像 stage 恢复自动产出」。**不改写 `:8012` 原文**（它是当时的真实代价记录）。同理 `:8873`「方案 D 已裁决接受常驻红，这是已裁决的已知项，不是待办」也**只加交叉引用不改原文**，否则 §59/§60/§61 刚建立的「历史时点原值不回改」惯例就被破坏了。
2. spec 头部 `状态：v2（已按独立评审订正，待用户复核）`（实测在 `:4`）→ `v2（已实施 2026-11-29，实施计划见 docs/superpowers/plans/2026-11-29-approval-gate-receipt-evidence.md）`；并在 §5.1 / §10 旁注 §0.2 的三条订正（343/366/367、工作树提醒已过期）与 §0.3 的 N2 机制订正。**spec 结论与判据一字不改。**

### Task 7 — 推送与收尾（spec §11 判据 4/5，含 §11.1 硬收尾）

两次推送**都必须做**，且第 2 次之后**不得留置红状态**：

| 步 | 动作 | 期望 |
|---|---|---|
| 1 | 提交本轮实现（新脚本 + 首份回执 + 两个文档）推 `main` | 门禁 stage 日志出现 `[approval-gate-it] 证据模式通过`，**且 `Docker 镜像构建` stage 被调度** ⇒ 判据 4 |
| 2 | 单独提交一次**仅改 `src/main` 一行注释**、**不动回执**的改动，推 `main` | 门禁红且报 `[gate-receipt] 证据不成立：影响面哈希不符` ⇒ 判据 5（**本轮最重要的一条**） |
| 3 | **立即收尾**（二选一）：(a) `git revert` 第 2 步那次提交；(b) 本机重跑门禁产出新回执并与该改动一起提交 | 门禁恢复绿 |
| 4 | 推收尾提交，确认日志回到 `[approval-gate-it] 证据模式通过` | 仓库不停在红状态 |

CI 侧异常处置（spec §8.4）：
- 出现 `[gate-receipt] 探测失效` ⇒ Gitee Go checkout 无索引或缺 `sha256sum`，**设计前提不成立**，回退方案 D 原状并回写 runbook §1.2 与计划 §62。
- 出现「影响面哈希不符」且本地无对应改动 ⇒ blob 层仍有本机/CI 差异（最可能 pathspec 命中集不同），逐条 diff 两侧 `git ls-files -s` 清单定位，**不要靠改判据救活**。

---

## 4. 窄验证命令清单

```bash
# 语法
bash -n scripts/gate-receipt.sh
bash -n scripts/ci-approval-gate-it.sh

# 探测失效路径（不依赖 docker / 不依赖回执）
bash scripts/gate-receipt.sh;               echo rc=$?   # 2 用法
bash scripts/gate-receipt.sh verify "";     echo rc=$?   # 2 空清单
bash scripts/gate-receipt.sh write  FooIT;  echo rc=$?   # 2 IT 路径匹配数!=1

# 判别力（Task 0，go/no-go —— 已通过 2026-11-29，脚本/新文件落地后复跑本段核对漂移来源）
#   —— 见 §3 Task 0 的 GIT_INDEX_FILE 探针（read-tree 重建副本索引，不依赖临时文件写权限）

# 首份回执（Task 4，本机有 docker）
JAVA_HOME=D:/programFile/java/jdk-17 MAVEN_REPO_LOCAL=D:/programFile/ai-repository \
  bash scripts/ci-approval-gate-it.sh; echo GATE_RC=$?
git add scripts/approval-gate-receipt.properties
bash scripts/gate-receipt.sh verify "$(bash scripts/gate-it-manifest.sh --classes)"; echo rc=$?   # 0

# 既有门禁脚本零改动确认
bash scripts/gate-it-manifest.sh            # rc=0，9 门禁 + 3 豁免
git diff --name-only HEAD -- scripts/gate-it-manifest.sh scripts/ci-assert-it-ran.sh   # 空
```

**不跑** `mvn test` 全仓、**不跑**多模块全量套件、**不新建测试目录**；`mvn` 只在 Task 4 的门禁实跑里出现一次（9 类 IT，本身就是本轮唯一需要的真实验证）。

---

## 5. 风险点（含数据库 / 权限 / 安全）

1. ~~**严重 — 影响面哈希的判别力前提未实测**~~ → **已消除（2026-11-29）**：spec §8.2 的「内容变 ⇒ 哈希变」是整套设计唯一支点，**已实测通过**（Task 0 原样输出：`a3c85b3b…` → `d69c21ed…`，集合条目数保持 366 不变）。残余风险降级为**中**：该探针只证明**算法本身**有判别力，不证明**首份回执写入的值**与 CI 端算出的一致 —— 后者只能靠 Task 4 第 5 步的本机 `verify` 同源校验 + Task 7 的一次真实推送观察。
2. **严重 — 首份回执少算 `gate-receipt.sh` 的 blob（N3）**：`git ls-files -s` 读索引，新脚本未 `git add` 就 `write` ⇒ 回执哈希比 CI 少一条 ⇒ **首推当场红**。防线是 §6.3 断言第 2 条（未跟踪文件 ⇒ `exit 2`）+ Task 4 第 2 步的显式 `git add`。**禁止**为了绕过该断言把 `gate-receipt.sh` 从 pathspec 里摘掉 —— 那等于拆掉「改判据救旧回执当场红」这个防伪支点。
3. **警告 — 回执 CRLF 潜伏假红（N1）**：`scripts/*.properties` 不受 `.gitattributes` 约束，`core.autocrlf=true` 下**重新检出后 Windows 工作树变 CRLF**，宽松解析会把 `\r` 带进数值比较 ⇒ 本机刚写完绿、别人重开仓库就红，而 Linux CI 恒复现不了。防线是 `tr -d '\r'` + 变异 #12。**不改 `.gitattributes`**（影响面远超本轮）。
4. **警告 — 判据 1 的 git 退出码 128 被误归为「证据不成立」（N2，机制已实测订正）**：`--error-unmatch` 对**仓库外**路径返回 **rc=128**（`fatal: … is outside repository`），与「未跟踪」的 rc=1 语义完全不同；写成 `if` 判断会把「`GATE_RECEIPT_FILE` 配错到仓库外」这个**探测失效**静默降级成证据不成立，诱导人去重跑门禁而实际无效。防线是**显式分流 rc=1 / rc≥2** + 1a/1b/1c 三态分别报错 + 变异 #2 校验**报错文案**而不只是退出码。（初稿归因于「绝对路径劫持文案」，实测否证：绝对与相对路径的未跟踪报错文案逐字相同。）
5. **中 — 四态判据被措辞合并而塌回两态（spec 风险 4）**：`[gate-receipt]` 与 `[ci-it]` 前缀、「证据不成立」与「探测失效」文案，任何一次「顺手统一」都会让 runbook §1.2 失效。N4 的写法（runbook 用前缀匹配、两处字面都保留 spec 原文）是为避免实施者为了「去重」而改坏。
6. **中 — 假绿窗口从「不可能」变成「存在」（spec §3.2 / §9 风险 1）**：伪造一份内容自洽的回执文件可骗过 CI，本轮**不做密码学防伪**。三层缓解（门禁脚本自身在影响面内 / 回执是独立小文件手改极显眼 / runbook 要求成对提交）**全是流程约束，不是机制约束**。这是本轮接受的真实代价，不得在验收话术里粉饰成「机器强制」。
7. **中 — CI checkout 无索引 ⇒ 恒红（spec §9 风险 3）**：失败模式是红不是绿，方向安全；观察判据与回退条件在 Task 7。
8. **中 — `write` 与 `mvn` 描述的对象可能不一致（spec §6.3 / §9 风险 7）**：`mvn` 编译工作树，哈希读索引。三条干净度断言把「索引 == 工作树 == 即将提交的内容」钉成 `write` 的前置条件。**已知残留**：本机 `docker build` 的 `COPY . .` 会把未跟踪文件打进镜像，而 CI build context 是 commit 内容 —— 属 `Dockerfile` 既有性质，本轮不改，只在 runbook 提示（spec §12 F4）。
9. **低 — 改门禁脚本注释也要重跑门禁（spec §9 风险 2）**：门禁脚本自身在影响面内，低频，接受。
10. **低 — 索引存在合并冲突条目（stage ≠ 0）**：`git ls-files -s` 会输出 stage 1/2/3 条目，哈希仍可算但语义混乱。本计划**不加**额外判据（spec §6.2 的 exit 2 清单未含此项，加它属于超范围）；`write` 的三条干净度断言在冲突态下本就会红，足够。
11. **技能脚本与构建配置不在覆盖内（spec §5.1 S1，口径裁决不是遗漏）**：改 `agent_skills/`（49 文件，随镜像发版且运行期执行）与 `maven-settings.xml` **不会**让回执失效。这是「哈希覆盖不得超过验证覆盖」的自觉取舍，翻转条件与配套 runbook 措辞见 spec §5.1 末段与 §12 F2。
12. **数据库 / 权限**：本轮**零**库表、SQL、权限模型、租户隔离改动；`sql/`、`company-rag-tenant`、流水线 YAML 零 diff。
13. **安全**：回执**不含**任何密钥或环境变量值（spec §4）；`gate-receipt.sh` 的日志只允许出现路径、类名、哈希与计数，**禁止**打印任何环境变量内容；`GATE_RECEIPT_FILE` 是本机调试钩子，**不得**出现在流水线 YAML 或任何 CI 脚本中（与 `SKIP_DOCKER` 同一条禁令）。
