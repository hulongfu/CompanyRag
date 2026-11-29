#!/usr/bin/env bash
# ci-approval-gate-it.sh —— 审批域集成测试门禁（灰度前必跑，P-3）
#
# 由 .workflow/流水线 -202607241741.yml 的「审批域集成测试门禁」stage 调用，也可本地直接执行。
#
# 三态语义（2026-11-29 起，取代原先「托管 runner 必然红」的常驻红裁决，见计划 §62）：
#   实跑模式  docker 命令与 daemon 都可用 → 真跑 9 类 IT + 独立断言，全绿后**写回执**。
#   证据模式  docker 命令不存在或 daemon 不可达 → **不跑测试**，改由 gate-receipt.sh verify
#             校验签入回执与当前代码哈希是否严格匹配。回执不成立仍是红。
#   本地排查  SKIP_DOCKER=1 → 跳过探测直接实跑，**既不写也不校验回执**（语义是
#             「我在排查，这次结果不可信」）。它不能用来绕过证据模式：无 docker 的
#             CI 上被注入只会因 Testcontainers 起不了容器而更红。
#
# 证据模式**不等于 exit 0**：它把凭据从「本 runner 刚跑了一遍」换成「仓库里存在与当前
# 代码严格匹配的门禁证据」。改任何 src/main 或门禁脚本而不重跑门禁 ⇒ 影响面哈希不符 ⇒ 红。
# ⚠️ **不得**把 Docker 探测或 verify 改成 exit 0 式跳过——那是假绿，触碰 P-5 红线。
#    证据模式是**换凭据**，不是取消门禁；后来人不要再把 verify 也去掉。
# 逻辑放脚本而不是写进 YAML 的 commands，原因有两个：
#   1) 本仓库已验证的 commands 写法是 `>-` 单行折叠，多行 `|-` 块标量在 Gitee Go
#      上是否被支持无法本地核实；写成脚本后 YAML 只剩一行调用，语法风险归零。
#   2) 脚本能 `bash -n` 与本地实跑，YAML 内嵌 shell 不能。
#
# 为什么需要这道门禁：
#   build-and-test 阶段显式带 -DexcludedGroups=integration-test，全部 *IT 被排除。
#   灰度前必须实跑的审批域 IT（并发收敛、中断恢复、租户隔离）因此没有机器保障，
#   只能靠人工执行 runbook 1.2 那条命令 —— 忘了跑就上线，没人拦得住。
#
# 为什么不只看 maven 退出码：
#   -am 带进来的模块没有匹配类，必须加 -Dsurefire.failIfNoSpecifiedTests=false，
#   而它同时让「一个测试都没匹配到」也变成 BUILD SUCCESS。类被改名、移包或被标签
#   整类排除时构建仍是绿的。故 maven 之后再独立核一遍 surefire 报告。
#
# 为什么门禁成员不再手写清单（§42，闭合 §35 警告 1）：
#   原先 -Dtest 与断言类名是同一文件里靠人同步的两份，且 -Dtest 用 glob。
#   新增 *IT 不匹配任何模式 → 既不被跑也不被断言 → 静默绿（§39 的
#   WorkflowInfraIntegrationIT 就是这么漏的）。现改为向 scripts/gate-it-manifest.sh
#   取唯一数据源（git 索引里的全部 *IT.java − 带理由的豁免清单），
#   -Dtest / -pl / 断言入参三者同源，构造上不可能再漂移。
#
# 为什么不注入密钥：
#   门禁清单里的 IT（现 9 个）实测均不读 DASHSCOPE_API_KEY / SILICONFLOW_API_KEY，真库由
#   Testcontainers 自带容器提供；runner 上也不存在 .env（已被 .gitignore 忽略）。
#   零密钥即少一处泄露面。需要外部依赖（5433 真库 / -Dit.pg / 外网 key）的 IT 一律走
#   gate-it-manifest.sh 的豁免清单，不进本门禁。
#
# 用法：
#   scripts/ci-approval-gate-it.sh
#   环境变量：
#     MVN            maven 可执行文件（默认 mvn，走 runner 自带的在线仓库，不加 -o）
#     MAVEN_REPO_LOCAL  本地 Maven 仓库路径；非空时追加 -Dmaven.repo.local（与
#                    scripts/verify.sh / scripts/walkthrough-run-app.sh 同一约定）。
#                    未设置则完全不传该参数，行为与旧版一致。
#     SKIP_DOCKER=1  跳过 Docker 探测，直接实跑；**不写也不校验回执**（仅本地排查用；
#                    CI 上不要用，也不要写进流水线 YAML —— 与 GATE_RECEIPT_FILE 同一条禁令）
#   退出码：
#     0 门禁通过（实跑全绿并已写回执 / 证据模式校验通过 / SKIP_DOCKER 下实跑全绿）
#     1 任一步失败：实跑失败、回执不可产出，或证据模式下回执不成立 / 探测失效
#   注：Gitee Go 的 stage 只区分 0 与非 0，所以 gate-receipt.sh 的 rc=2（探测失效）
#       在这里**统一折成 1**。四态的区分靠**日志措辞**（runbook §1.2 按前缀匹配），
#       不靠退出码 —— 别指望用退出码区分「证据不成立」和「探测失效」。
#
# 注意：本脚本刻意不使用 `set -e`。需要分别采集 maven 与断言的退出码，
# 任何一个非 0 都要在末尾统一报出，不能让脚本在中途静默退出。

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR" || exit 1

MVN="${MVN:-mvn}"

# 本地 Maven 仓库不在默认路径（~/.m2/repository）的机器上，离线/受限环境连 parent POM
# 都解析不到，门禁会以一屏 "Non-resolvable parent POM" 失败 —— 看起来像代码问题，
# 实则环境缺配置，等于门禁失效。约定与 scripts/verify.sh:28-34、
# scripts/walkthrough-run-app.sh 一致：MAVEN_REPO_LOCAL 非空才追加该参数，
# 未设置时一个参数都不多传（默认行为完全不变）。
MVN_ARGS=()
if [ -n "${MAVEN_REPO_LOCAL:-}" ]; then
    MVN_ARGS+=("-Dmaven.repo.local=$MAVEN_REPO_LOCAL")
fi

# ---- 1) 取门禁清单（唯一数据源）：失败即门禁失败，绝不退回到内置兜底清单 ----
# 兜底清单等于把「两份人工清单」换成「一份人工清单 + 一条静默降级路径」，
# 正是要消灭的东西，所以这里任何非 0 都直接 exit。
if ! GATE_IT_CLASSES="$(bash scripts/gate-it-manifest.sh --classes)"; then
    echo "[approval-gate-it] 失败：门禁清单不可信（见上方 gate-it-manifest 输出），拒绝继续。" >&2
    exit 1
fi
if [ -z "$GATE_IT_CLASSES" ]; then
    echo "[approval-gate-it] 失败：门禁清单为空（gate-it-manifest 未产出类名），拒绝继续。" >&2
    exit 1
fi
if ! GATE_MODULES="$(bash scripts/gate-it-manifest.sh --modules)"; then
    echo "[approval-gate-it] 失败：门禁模块集推导失败，拒绝继续。" >&2
    exit 1
fi
echo "[approval-gate-it] 门禁 IT（$(( $(printf '%s' "$GATE_IT_CLASSES" | tr ',' '\n' | grep -c .) )) 个）：$GATE_IT_CLASSES"
echo "[approval-gate-it] 门禁模块：$GATE_MODULES"

# ---- 2) 模式判定：实跑 / 证据 / 本地排查 ----
# Testcontainers 起真 PG 依赖 docker daemon。这里的分支只决定**凭据从哪来**，
# 不决定「要不要判绿」：三条路径都必须产出一份可核验的凭据，任何一条都不许
# 退化成 warn 后跳过（那正是 P-5 红线：比没有门禁更危险）。
#   evidence —— 无 docker：不跑测试，改为校验签入回执（凭据 = 仓库里的证据）
#   run       —— 有 docker：真跑，绿了写回执（凭据 = 本轮实跑）
#   skip      —— SKIP_DOCKER=1：真跑但不碰回执（凭据 = 无，结果仅供排查）
GATE_MODE=""
if [ "${SKIP_DOCKER:-0}" = "1" ]; then
    GATE_MODE="skip"
    echo "[approval-gate-it] 警告：SKIP_DOCKER=1，跳过 Docker 探测直接实跑（本地排查用，CI 不要用）"
    echo "[approval-gate-it] 本次**不写也不校验回执**：SKIP_DOCKER 的语义是「这次结果不可信」。"
elif ! command -v docker >/dev/null 2>&1; then
    GATE_MODE="evidence"
    echo "[approval-gate-it] runner 未提供 docker 命令 → 进入**证据模式**（不跑测试，校验签入回执）"
elif ! docker info >/dev/null 2>&1; then
    GATE_MODE="evidence"
    echo "[approval-gate-it] docker 命令存在但访问不到 daemon → 进入**证据模式**（不跑测试，校验签入回执）"
else
    GATE_MODE="run"
    echo "[approval-gate-it] docker daemon 可用：$(docker version --format '{{.Server.Version}}' 2>/dev/null || echo unknown)"
fi

if [ "$GATE_MODE" = "evidence" ]; then
    # 证据模式：门禁的强制力完全来自这里，verify 非 0 必须判红，绝不 exit 0。
    # rc=2 也 exit 1：Gitee Go stage 只区分 0/非 0，四态的区分靠**日志措辞**
    # （runbook §1.2 用前缀 [gate-receipt] 探测失效 / 证据不成立 命中不同处置），
    # 不靠退出码。透传 2 不会让 stage 变成另一种颜色，只会让退出码语义多余。
    bash scripts/gate-receipt.sh verify "$GATE_IT_CLASSES"
    VERIFY_RC=$?
    if [ "$VERIFY_RC" -eq 0 ]; then
        echo "[approval-gate-it] 证据模式通过：scripts/approval-gate-receipt.properties 与当前代码哈希匹配"
        exit 0
    elif [ "$VERIFY_RC" -eq 2 ]; then
        echo "[gate-receipt] 探测失效，不给绿：见上方 gate-receipt.sh 输出" >&2
        echo "[approval-gate-it] 注意：这一态**重跑门禁完全无效**，必须按 runbook §1.2 第四态单独处置环境。" >&2
        exit 1
    else
        echo "[approval-gate-it] 证据模式未通过：回执与当前代码不匹配，需在有 Docker 的机器重跑门禁并提交新回执" >&2
        exit 1
    fi
fi

# ---- 3) 跑前清掉门禁类的陈旧 surefire 报告（§42 防假绿）----
# 本脚本不带 clean。若上一次运行留下报告而本次该类根本没跑（改名 / 被标签排除 /
# -Dtest 没匹配到），ci-assert-it-ran.sh 会拿**上一轮**的报告判定「跑过了且零失败」，
# 整套断言被陈旧报告骗成绿。只删门禁类的报告，不动其他测试的报告（窄范围，
# 且都是 target/ 下的可再生构建产物）。
stale=0
IFS=',' read -r -a CLS_ARR <<< "$GATE_IT_CLASSES"
for cls in "${CLS_ARR[@]}"; do
    while IFS= read -r rep; do
        [ -n "$rep" ] || continue
        rm -f "$rep" && stale=$((stale + 1))
    done < <(find . -type f \( -path "*/surefire-reports/*${cls}.txt" -o -path "*/surefire-reports/*${cls}.xml" \) 2>/dev/null)
done
echo "[approval-gate-it] 已清理门禁类陈旧报告 $stale 份（防上一轮报告冒充本轮结果）"

# ---- 4) 实跑审批域集成测试 ----
# -pl 由门禁清单派生（等价于原先手写的 5 个模块）：手写模块清单本身也是第三份清单，
# DocumentPublishApprovalPipelineIT 在 document 模块，只靠 -am 间接带入会让「该模块是否
# 参与构建」依赖别人的依赖图，一旦依赖调整就静默漏跑 —— 派生同样能保证显式列出。
# 不加 -o：runner 用默认本地仓库，需要联网拉依赖（与 build-and-test 一致）。
"$MVN" "${MVN_ARGS[@]}" -B -Pintegration-test \
    -pl "$GATE_MODULES" -am \
    -Dtest="$GATE_IT_CLASSES" \
    -Dsurefire.failIfNoSpecifiedTests=false \
    test
MVN_RC=$?
echo "[approval-gate-it] maven 退出码 = $MVN_RC"

# ---- 5) 独立断言：期望的 IT 类真的执行了且零失败 ----
bash scripts/ci-assert-it-ran.sh "$GATE_IT_CLASSES"
ASSERT_RC=$?
echo "[approval-gate-it] 断言退出码 = $ASSERT_RC"

if [ "$MVN_RC" -ne 0 ] || [ "$ASSERT_RC" -ne 0 ]; then
    echo "[approval-gate-it] 门禁未通过：maven=$MVN_RC 断言=$ASSERT_RC" >&2
    exit 1
fi

# ---- 6) 实跑全绿 → 写回执（仅 run 模式）----
# write 内部先做「索引 == 工作树」三条干净度断言，不干净会 rc=2 拒写：
# 那时**不能**把门禁判绿。绿 = 本轮实跑通过 **且** 凭据落盘成功；写不出凭据的绿
# 在 CI 上无法复现，等于把常驻红换成不可复现的绿（spec §6.3）。
# skip 模式刻意跳过这一步：SKIP_DOCKER 的语义就是「这次结果不可信」，
# 让它能写回执等于给绕过证据模式开一条路。
if [ "$GATE_MODE" = "run" ]; then
    bash scripts/gate-receipt.sh write "$GATE_IT_CLASSES"
    WRITE_RC=$?
    if [ "$WRITE_RC" -ne 0 ]; then
        echo "[approval-gate-it] 门禁已实跑通过，但回执不可产出：<见上方 gate-receipt 输出>" >&2
        if [ "$WRITE_RC" -eq 2 ]; then
            echo "[approval-gate-it] 常见原因：影响面内有未暂存改动 / 未跟踪文件 / 未提交的删除。" >&2
            echo "[approval-gate-it] 处置：先 git add 影响面内的全部改动，再重跑本门禁。" >&2
        fi
        exit 1
    fi
    echo "[approval-gate-it] 门禁通过：审批域集成测试已实跑且零失败，回执已更新（记得 git add 并与代码变更同提交）"
else
    echo "[approval-gate-it] 门禁通过（SKIP_DOCKER 排查模式）：实跑全绿，但**未写回执**，该结果不构成 CI 证据"
fi
exit 0
