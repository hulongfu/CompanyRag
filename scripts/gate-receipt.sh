#!/usr/bin/env bash
# gate-receipt.sh —— 审批域门禁「证据回执」的**唯一实现**（spec 2026-11-29 §6）
#
# 要解决的问题：Gitee Go 托管 runner 无 docker ⇒ ci-approval-gate-it.sh 只能 exit 1，
# 而 stage 串行 ⇒ 门禁红时下游「Docker 镜像构建」连调度都不发生。本脚本把门禁的凭据
# 从「本 runner 刚实跑了一遍」换成「仓库里存在与当前代码严格匹配的门禁证据」，
# 既不解除门禁的机器强制，也不再让流水线常驻红。
#
# 单一实现、两个入口（对齐 check-boot-jar-fresh.sh 的「同一判据只此一份」原则）：
#   影响面哈希、清单哈希、surefire 汇总行解析都只在这里各一份。
#   任何一处抄第二份，就会重演 §42/§43/§44 消灭过的「多份手抄必然漂移」。
#
# ⚠️ 边界（必须写清，否则后来人会以为这里是密码学防伪）：
#   回执是纯文本，**可被手工伪造**，CI 无法识别（spec §9 风险 1）。本脚本提供的是
#   「改代码不重跑门禁 ⇒ 当场红」的机器强制，不是防伪。三层缓解全是流程约束：
#   门禁脚本自身在影响面哈希内 / 回执是独立小文件手改极显眼 / 要求与代码变更成对提交。
#
# 用法：
#   scripts/gate-receipt.sh write  <逗号分隔清单>     # 实跑绿后生成回执
#   scripts/gate-receipt.sh verify <逗号分隔清单>     # 证据模式校验回执
#   环境变量：
#     GATE_RECEIPT_FILE  回执路径（默认 scripts/approval-gate-receipt.properties）。
#                        本机调试/自检钩子，**不得**出现在流水线 YAML 或任何 CI 脚本中
#                        （与 SKIP_DOCKER 同一条禁令）。
#     IT_REPORT_ROOT     surefire 报告根（与 ci-assert-it-ran.sh 同一约定，默认仓库根）。
#   清单**必须由调用方传入**（spec §6.1 P1）：ci-approval-gate-it.sh 第 1 步已取过一次
#   清单，本脚本内部再独立取一次会在两次不一致时自相矛盾、报错指向错误的判据。
#   因此本脚本**绝不**调用 gate-it-manifest.sh，空清单参数按探测失效处理。
#
# 退出码（与 check-boot-jar-fresh.sh 降级矩阵同构，**2 绝不当通过处理**）：
#   0 证据成立
#   1 证据不成立（判据 1–6 任一）
#   2 探测失效（git/sha256sum 缺失、影响面条目数为 0、清单参数为空、
#     门禁 IT 路径匹配数 != 1、回执路径无法被 git 解析、write 时索引≠工作树）
#
# 日志措辞纪律（spec §7，本轮最容易写错的地方）：
#   前缀一律 [gate-receipt]；「证据不成立」与「探测失效」两种措辞**绝不混用**。
#   runbook §1.2 的四态判据靠这两个措辞区分「重跑门禁能救」与「重跑完全无效」，
#   一旦合并，四态立刻塌回两态。

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR" || exit 2

# 回执格式版本。判据 2 拿它拦「脚本改了但回执还是老格式」的漂移。
EXPECTED_RECEIPT_VERSION=1

MODE="${1:-}"
MANIFEST="${2:-}"

usage() {
    echo "用法: $0 <write|verify> <逗号分隔的门禁 IT 类名>" >&2
    echo "      清单必须来自调用方（scripts/gate-it-manifest.sh --classes），本脚本不去取。" >&2
}

if [ "$MODE" != "write" ] && [ "$MODE" != "verify" ]; then
    usage
    echo "[gate-receipt] 探测失效：未知子命令「$MODE」（只支持 write / verify）" >&2
    exit 2
fi

if [ -z "$MANIFEST" ]; then
    echo "[gate-receipt] 探测失效：清单参数为空，拒绝判定" >&2
    echo "[gate-receipt]   清单只能由调用方传入；空清单去校验等于给一张没有成员的空白证据放行。" >&2
    exit 2
fi

# 工具缺失 ⇒ 哈希算不出来。算不出来绝不能给绿，按探测失效处理。
if ! command -v git >/dev/null 2>&1; then
    echo "[gate-receipt] 探测失效：git 不可用，无法计算影响面哈希" >&2
    exit 2
fi
if ! command -v sha256sum >/dev/null 2>&1; then
    echo "[gate-receipt] 探测失效：sha256sum 不可用，无法计算影响面哈希" >&2
    exit 2
fi

RECEIPT_FILE="${GATE_RECEIPT_FILE:-$ROOT_DIR/scripts/approval-gate-receipt.properties}"
case "$RECEIPT_FILE" in
    /*) : ;;
    *) RECEIPT_FILE="$ROOT_DIR/$RECEIPT_FILE" ;;
esac
# 归一到仓库相对形态，让判据 1 与下面三条干净度断言的 pathspec 保持同一形态。
RECEIPT_REL="${RECEIPT_FILE#"$ROOT_DIR"/}"
# 越界路径（../../x.properties 这类）必须在判据 1 之前就拦掉：它属于「GATE_RECEIPT_FILE
# 配错」这种探测配置失效，不是「证据不成立」。若不前置拦截，越界且不存在的路径会被判据 1a
# 抢先报成「回执文件不存在」，诱导人去重跑门禁 —— 而重跑对配置错误完全无效（spec §6.2 / N2）。
case "$RECEIPT_REL" in
    ../*|\.\.\\*|..|"$ROOT_DIR")
        echo "[gate-receipt] 探测失效：回执路径不在仓库内，GATE_RECEIPT_FILE 配置错误：$RECEIPT_FILE" >&2
        exit 2
        ;;
esac

# ---- 影响面 pathspec 的唯一定义（write / verify / 干净度断言三处共用，不许抄两份）----
# 口径是「Java 产物面 + 门禁自身」，**不是**「镜像内容面」（spec §5.1）：
# 哈希覆盖不得超过门禁 IT 的验证覆盖，否则「绿」会声称它没验证过的东西。
# 显式排除项（各有硬理由，不是遗漏）：
#   回执自身        —— 否则写完哈希就变，自指死循环
#   agent_skills/   —— 随镜像发版且运行期执行，但 9 个门禁 IT 无一验证技能脚本
#   maven-settings.xml —— 影响构建成败，但门禁不验证它
#   文档 / 前端 / docs —— 不进 Java 产物
#   非门禁 IT、单元测试 —— 单元测试由 stage 1 的 mvn package 真跑覆盖
GATE_SCRIPTS=(
    scripts/gate-it-manifest.sh
    scripts/ci-approval-gate-it.sh
    scripts/ci-assert-it-ran.sh
    scripts/gate-receipt.sh
)

# 清单拆成数组（顺带去掉空白，与 ci-assert-it-ran.sh 的入参口径一致）。
IFS=',' read -r -a GATE_CLASS_ARR <<< "$MANIFEST"
CLEAN_CLASSES=()
for c in "${GATE_CLASS_ARR[@]}"; do
    c="$(printf '%s' "$c" | tr -d '[:space:]')"
    [ -n "$c" ] && CLEAN_CLASSES+=("$c")
done
if [ "${#CLEAN_CLASSES[@]}" -eq 0 ]; then
    echo "[gate-receipt] 探测失效：清单参数为空，拒绝判定" >&2
    exit 2
fi

# 门禁 IT 路径**按类名逐个派生**，禁止用 '*/src/test/java/*IT.java' 通配：
# 仓库里 *IT.java 共 12 个，其中 3 个在豁免清单，用通配会把豁免类也卷进影响面
# ⇒ 改一个跟门禁无关的 IT 也让回执作废，语义错且平白增加重跑。
# 匹配数 != 1 一律 exit 2：既不静默漏算（0 条）也不静默多算（>1 条，重名）。
GATE_IT_PATHS=()
for c in "${CLEAN_CLASSES[@]}"; do
    matched="$(git ls-files -- "*/$c.java" 2>/dev/null)"
    n=0
    [ -z "$matched" ] || n="$(printf '%s\n' "$matched" | sed '/^$/d' | wc -l | tr -d '[:space:]')"
    if [ "$n" != "1" ]; then
        echo "[gate-receipt] 探测失效：门禁类 $c 在 git 索引里匹配到 $n 个文件（期望恰好 1），影响面无法确定" >&2
        [ -z "$matched" ] || printf '%s\n' "$matched" | sed '/^$/d' | sed 's/^/[gate-receipt]   /' >&2
        exit 2
    fi
    GATE_IT_PATHS+=("$(printf '%s\n' "$matched" | sed '/^$/d' | head -1)")
done

impact_pathspecs() {
    printf '%s\n' '*/src/main/*' 'pom.xml' '*/pom.xml'
    for p in "${GATE_IT_PATHS[@]}"; do printf '%s\n' "$p"; done
    printf '%s\n' "${GATE_SCRIPTS[@]}"
}

# 三组 pathspec 分别取 blob id，再 LC_ALL=C sort -u 合并。
# 用 git ls-files -s 的 **blob object id**，不用工作树内容哈希（spec §5.2）：
# core.autocrlf=true 下换行符转换发生在 git add 时，blob 恒为 LF，CRLF 只出现在
# 检出侧工作树；.gitattributes 只对 *.sh 强制 eol=lf，Java 文件未约束。
# ⇒ 工作树哈希会让 Windows 本机与 Linux CI 算出不同值，门禁恒红；blob id 两边同源。
# sort -u 而非 sort：多个 pathspec 理论上可命中同一文件，重复条目会让哈希随
# pathspec 书写顺序变化；LC_ALL=C 固定排序，防本机与 CI 的 locale 差异。
impact_blob_lines() {
    git ls-files -s -- '*/src/main/*' 'pom.xml' '*/pom.xml'
    local p
    for p in "${GATE_IT_PATHS[@]}"; do git ls-files -s -- "$p"; done
    git ls-files -s -- "${GATE_SCRIPTS[@]}"
}

# 输出 "<条目数> <sha256>"；条目数为 0 ⇒ 返回 1（调用方按探测失效处理）。
impact_hash() {
    local lines
    lines="$(impact_blob_lines | LC_ALL=C sort -u)"
    local n
    n="$(printf '%s\n' "$lines" | sed '/^$/d' | wc -l | tr -d '[:space:]')"
    if [ "$n" = "0" ]; then
        return 1
    fi
    printf '%s %s' "$n" "$(printf '%s\n' "$lines" | sha256sum | cut -d' ' -f1)"
}

# 清单哈希的字节约定（spec §4）：printf '%s' 不带结尾换行，否则两边算出不同值。
manifest_hash() {
    printf '%s' "$MANIFEST" | sha256sum | cut -d' ' -f1
}

REPORT_ROOT="${IT_REPORT_ROOT:-$ROOT_DIR}"

# surefire 汇总行解析：与 ci-assert-it-ran.sh 同一口径（类名去掉 .txt 取最后一段后
# **逐字相等**，取最后一条 Tests run 汇总行）。同一份语义只此一处，不另写第二份。
# 输出 "<run> <failures> <errors>"；找不到报告或解析不出 ⇒ 返回 1。
surefire_counts_for() {
    local cls="$1" r hit="" rep_simple summary run failures errors
    while IFS= read -r r; do
        [ -n "$r" ] || continue
        rep_simple="${r##*/}"
        rep_simple="${rep_simple%.txt}"
        rep_simple="${rep_simple##*.}"
        if [ "$rep_simple" = "$cls" ]; then
            hit="$r"
            break
        fi
    done < <(find "$REPORT_ROOT" -type f -path "*/surefire-reports/*.txt" 2>/dev/null | sort)
    if [ -z "$hit" ]; then
        echo "[gate-receipt]   $cls 没有 surefire 报告：$REPORT_ROOT" >&2
        return 1
    fi
    summary="$(grep -E 'Tests run:' "$hit" | tail -1)"
    run="$(printf '%s' "$summary" | sed -n 's/.*Tests run:[[:space:]]*\([0-9]*\).*/\1/p')"
    failures="$(printf '%s' "$summary" | sed -n 's/.*Failures:[[:space:]]*\([0-9]*\).*/\1/p')"
    errors="$(printf '%s' "$summary" | sed -n 's/.*Errors:[[:space:]]*\([0-9]*\).*/\1/p')"
    if [ -z "$run" ] || [ -z "$failures" ] || [ -z "$errors" ]; then
        echo "[gate-receipt]   $cls 汇总行无法解析：$summary" >&2
        return 1
    fi
    printf '%s %s %s' "$run" "$failures" "$errors"
}

# ============================================================================
# write：实跑绿后生成回执
# ============================================================================
do_write() {
    # ---- 干净度前置断言（spec §6.3，第一件事）----
    # 根因：git ls-files -s 读的是**索引**，而 mvn 编译的是**工作树**，两者可以不同。
    # 不拦这两条就有可达的假绿路径：
    #   · git add -p 只暂存一个改动子集 ⇒ 门禁验证超集、回执哈希对应子集 ⇒ 提交子集后 CI 绿，
    #     但被提交的那个子集从未被单独验证；
    #   · 影响面内有未跟踪文件 ⇒ 不进哈希但 mvn 会编译它 ⇒ 验证结果与哈希描述的对象不对应。
    # 即 write 只允许在「索引 == 工作树 == 即将被提交的内容」时产出回执。
    local -a ps=()
    local p
    while IFS= read -r p; do ps+=("$p"); done < <(impact_pathspecs)

    local unstaged untracked del_work del_index
    unstaged="$(git diff --name-only -- "${ps[@]}" 2>/dev/null)"
    untracked="$(git ls-files --others --exclude-standard -- "${ps[@]}" 2>/dev/null)"
    del_work="$(git diff --name-only --diff-filter=D -- "${ps[@]}" 2>/dev/null)"
    del_index="$(git diff --cached --name-only --diff-filter=D -- "${ps[@]}" 2>/dev/null)"

    if [ -n "$unstaged" ]; then
        echo "[gate-receipt] 探测失效：影响面内存在未暂存改动，拒绝写回执：" >&2
        printf '%s\n' "$unstaged" | sed '/^$/d' | sed 's/^/[gate-receipt]   /' >&2
        echo "[gate-receipt]   回执哈希读索引、mvn 编译工作树，两者不一致时这份绿描述的对象不可信。" >&2
        return 2
    fi
    if [ -n "$untracked" ]; then
        echo "[gate-receipt] 探测失效：影响面内存在未跟踪文件，拒绝写回执：" >&2
        printf '%s\n' "$untracked" | sed '/^$/d' | sed 's/^/[gate-receipt]   /' >&2
        echo "[gate-receipt]   未跟踪文件不进影响面哈希却会被 mvn 编译。新脚本/新文件必须先 git add。" >&2
        return 2
    fi
    if [ -n "$del_work" ] || [ -n "$del_index" ]; then
        echo "[gate-receipt] 探测失效：影响面内存在未提交的删除，拒绝写回执：" >&2
        printf '%s\n' "$del_work"$'\n'"$del_index" | sed '/^$/d' | sed 's/^/[gate-receipt]   /' >&2
        return 2
    fi

    local n="" sha="" out
    out="$(impact_hash)"
    if [ -n "$out" ]; then read -r n sha <<< "$out"; fi
    if [ -z "$n" ] || [ -z "$sha" ]; then
        echo "[gate-receipt] 探测失效：影响面条目数为 0，算不出哈希（git 索引不可用或 pathspec 全不命中）" >&2
        return 2
    fi

    local total=0
    local -a class_lines=()
    local c counts run failures errors
    for c in "${CLEAN_CLASSES[@]}"; do
        if ! counts="$(surefire_counts_for "$c")"; then
            echo "[gate-receipt] 探测失效：门禁类 $c 的 surefire 数字取不到，拒绝写回执" >&2
            return 2
        fi
        read -r run failures errors <<< "$counts"
        total=$((total + run))
        class_lines+=("GATE_CLASS_$c=$run/$failures/$errors")
    done

    {
        printf 'GATE_RECEIPT_VERSION=%s\n' "$EXPECTED_RECEIPT_VERSION"
        printf 'GATE_MANIFEST_SHA256=%s\n' "$(manifest_hash)"
        printf 'GATE_IMPACT_SHA256=%s\n' "$sha"
        printf 'GATE_RUN_AT=%s\n' "$(date +%Y-%m-%dT%H:%M:%S%:z)"
        printf 'GATE_TESTS_TOTAL=%s\n' "$total"
        printf '%s\n' "${class_lines[@]}"
    } > "$RECEIPT_FILE" || {
        echo "[gate-receipt] 探测失效：回执写入失败：$RECEIPT_REL" >&2
        return 2
    }

    echo "[gate-receipt] 回执已生成：$RECEIPT_REL（影响面 ${n} 条，用例合计 ${total}）"
    echo "[gate-receipt] 请 git add $RECEIPT_REL，并与触发它的代码变更**同一次提交**。"
    return 0
}

# ============================================================================
# verify：证据模式校验回执（六道判据，逐条打印类名与原因）
# ============================================================================
do_verify() {
    # ---- 判据 1：回执存在，且被 git 跟踪 ----
    if [ ! -f "$RECEIPT_FILE" ]; then
        echo "[gate-receipt] 证据不成立：回执文件不存在：$RECEIPT_REL" >&2
        return 1
    fi
    # --error-unmatch 的退出码必须接住再分流：未跟踪是 rc=1，**仓库外路径是 rc=128**。
    # 写成 `if git ls-files …; then` 会把 128 静默归入「证据不成立」，而它其实是
    # 探测配置失效（GATE_RECEIPT_FILE 指到了仓库外），按 spec §6.2 应 exit 2 ——
    # 让人去重跑门禁，而重跑对此完全无效。
    local unmatch_out unmatch_rc
    unmatch_out="$(git ls-files --error-unmatch "$RECEIPT_REL" 2>&1)"
    unmatch_rc=$?
    if [ "$unmatch_rc" -ge 2 ]; then
        echo "[gate-receipt] 探测失效：回执路径无法被 git 解析：$RECEIPT_REL" >&2
        [ -z "$unmatch_out" ] || printf '%s\n' "$unmatch_out" | sed 's/^/[gate-receipt]   /' >&2
        return 2
    fi
    if [ "$unmatch_rc" -ne 0 ]; then
        echo "[gate-receipt] 证据不成立：回执未被 git 跟踪，本地产物不算证据：$RECEIPT_REL" >&2
        return 1
    fi

    # 读一次、清洗一次，后续只用清洗后的变量。
    # 必须 tr -d '\r'：scripts/*.properties 不受 .gitattributes 约束（text: unspecified），
    # core.autocrlf=true 下重新检出后 Windows 工作树是 CRLF，\r 会渗进数值比较
    # ⇒ 「本机刚写完绿、别人重新 clone 后红」的潜伏型假红，而 Linux CI 恒复现不了。
    local content
    content="$(tr -d '\r' < "$RECEIPT_FILE")"

    receipt_value() {
        printf '%s\n' "$content" | grep -E "^$1=" | head -1 | cut -d= -f2- || true
    }

    # ---- 判据 2：格式版本 ----
    local version
    version="$(receipt_value GATE_RECEIPT_VERSION)"
    if [ "$version" != "$EXPECTED_RECEIPT_VERSION" ]; then
        echo "[gate-receipt] 证据不成立：回执版本为 ${version:-（缺失）}，脚本期望 $EXPECTED_RECEIPT_VERSION" >&2
        return 1
    fi

    # ---- 判据 3：清单哈希 ----
    local want_manifest got_manifest
    want_manifest="$(receipt_value GATE_MANIFEST_SHA256)"
    got_manifest="$(manifest_hash)"
    if [ "$got_manifest" != "$want_manifest" ]; then
        echo "[gate-receipt] 证据不成立：门禁清单哈希不符（清单成员变了）" >&2
        echo "[gate-receipt]   回执记录 ${want_manifest:-（缺失）}，当前清单算出 $got_manifest" >&2
        return 1
    fi

    # ---- 判据 4：影响面哈希 ----
    local n sha want_impact
    if ! read -r n sha <<< "$(impact_hash)"; then
        echo "[gate-receipt] 探测失效：影响面条目数为 0，算不出哈希（git 索引不可用或 pathspec 全不命中）" >&2
        return 2
    fi
    want_impact="$(receipt_value GATE_IMPACT_SHA256)"
    if [ "$sha" != "$want_impact" ]; then
        echo "[gate-receipt] 证据不成立：影响面哈希不符（生产代码或门禁脚本已变更，必须重跑门禁）" >&2
        echo "[gate-receipt]   回执记录 ${want_impact:-（缺失）}，当前影响面（${n} 条）算出 $sha" >&2
        return 1
    fi

    # ---- 判据 5：清单每个类都有 n/0/0 且 n > 0 ----
    local fail=0 c value run failures errors
    for c in "${CLEAN_CLASSES[@]}"; do
        value="$(receipt_value "GATE_CLASS_$c")"
        if [ -z "$value" ]; then
            echo "[gate-receipt] 证据不成立：回执缺少类 $c 的逐类结果" >&2
            fail=1
            continue
        fi
        case "$value" in
            */*/*) : ;;
            *)
                echo "[gate-receipt] 证据不成立：$c 的逐类结果格式非法：$value（期望 run/failures/errors）" >&2
                fail=1
                continue ;;
        esac
        run="${value%%/*}"
        failures="${value#*/}"
        errors="${failures#*/}"
        failures="${failures%%/*}"
        errors="${errors##*/}"
        case "$run/$failures/$errors" in
            *[!0-9/]*|*//*)
                echo "[gate-receipt] 证据不成立：$c 的逐类结果含非数字：$value" >&2
                fail=1
                continue ;;
        esac
        if [ "$run" -eq 0 ]; then
            echo "[gate-receipt] 证据不成立：$c 记录为 0 个用例，等于整类被跳过" >&2
            fail=1
            continue
        fi
        if [ "$failures" -ne 0 ] || [ "$errors" -ne 0 ]; then
            echo "[gate-receipt] 证据不成立：$c 记录为 $run/$failures/$errors，存在失败或错误" >&2
            fail=1
        fi
    done

    # ---- 判据 6：逐类行数 == 清单类数（防「少写几行」与「多塞幽灵类」）----
    local got_lines
    got_lines="$(printf '%s\n' "$content" | grep -c '^GATE_CLASS_' || true)"
    if [ "$got_lines" -ne "${#CLEAN_CLASSES[@]}" ]; then
        echo "[gate-receipt] 证据不成立：回执逐类行 $got_lines 条，清单类数 ${#CLEAN_CLASSES[@]} 条" >&2
        fail=1
    fi

    if [ "$fail" -ne 0 ]; then
        return 1
    fi

    echo "[gate-receipt] 证据成立：$RECEIPT_REL 与当前代码匹配（影响面 ${n} 条，清单 ${#CLEAN_CLASSES[@]} 类均零失败）"
    return 0
}

case "$MODE" in
    write)
        do_write
        rc=$?
        ;;
    verify)
        do_verify
        rc=$?
        ;;
esac

case "$rc" in
    0) exit 0 ;;
    2) exit 2 ;;
    *) exit 1 ;;
esac
