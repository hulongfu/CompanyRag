#!/usr/bin/env bash
# check-boot-jar-fresh.sh —— boot jar 新鲜度校验的**唯一实现**（计划 §45，闭合 §37 警告 1）
#
# 背景（§37 警告 1 实测）：`mvn -pl company-rag-bootstrap package` 会打印
# `Replacing main artifact ...` 并 **BUILD SUCCESS**，但 BOOT-INF/lib 里的嵌套模块 jar
# 根本没刷新（外层 jar mtime 停在 10:59，嵌套 company-rag-agent jar 停在上一轮 10:57）。
# 走查因此跑在旧代码上、结论全废，而构建日志一片绿 —— 属**假成功**，比直接失败危险得多。
#
# 判据（§37 已钉死）：外层 jar 的 mtime **不可信**。唯一可信的是
# `jar tvf <boot-jar>` 里 `BOOT-INF/lib/company-rag-*.jar` 这些**嵌套条目的时间戳**。
# 本脚本从不读外层 jar 的 mtime。
#
# 为什么单独成脚本：这条判据有两处非显然的细节 —— (1) jar 输出里的时区缩写 `CST` 有歧义，
# 实测本机 `date -d "Thu Nov 26 10:05:36 CST 2026" +%s` 会按美东解释、整体偏 8 小时，必须
# 丢掉时区名再按本地时区解析；(2) zip 的 DOS 时间戳只有 2 秒分辨率（实测 BOOT-INF/classes
# 条目秒数全为偶数），判定要给余量。这两点若在走查脚本里各抄一份，必然漂移（§42/§43/§44
# 消灭的就是这种「同一判据多份手抄」），故折叠成一个可被多个入口调用的单一实现。
#
# 两种模式：
#   --expect-epoch N   所有嵌套模块 jar 条目时间、以及 BOOT-INF/classes 里最新的 .class
#                      条目时间，都必须 ≥ N。用于「刚 clean package 完」：N 传构建开始时刻，
#                      任何一条早于它就说明 repackage 假成功。
#   --vs-source        逐个模块比较：嵌套 jar 条目时间 ≥ 该模块 `src/main` 下最新源文件 mtime；
#                      BOOT-INF/classes 最新 .class ≥ bootstrap 模块最新源文件 mtime。
#                      用于「没走打包入口、直接要起走查」的场景（walkthrough-resume-flow.sh），
#                      抓的是 §41 建议 2 记的同族陷阱：jar 里根本没有那处改动。
#
# 用法：
#   scripts/check-boot-jar-fresh.sh [--jar PATH] --expect-epoch <epoch>
#   scripts/check-boot-jar-fresh.sh [--jar PATH] --vs-source
#   环境变量：
#     NESTED_JAR_SLACK_SECONDS  判定余量，默认 4（DOS 时间戳 2s 分辨率 ×2）
#     WALKTHROUGH_JAR_BIN       指定 jar 可执行文件（自检钩子）
#
# 退出码（与 check-it-tags.sh / ci-assert-it-ran.sh 同构，严格区分「不通过」与「检查失效」）：
#   0 全部新鲜
#   1 STALE：存在陈旧条目 —— 即 §37 警告 1 的「假成功」形态
#   2 PROBE_FAILED：无法判定（jar 不存在 / 找不到 jar 命令 / 解析不出任何条目 /
#     条目时间或源文件 mtime 取不到）——**绝不允许当成通过**

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

BOOT_JAR="$ROOT_DIR/company-rag-bootstrap/target/company-rag-bootstrap-1.0.0-SNAPSHOT.jar"
MODE=""
EXPECT_EPOCH=""
NESTED_JAR_SLACK_SECONDS="${NESTED_JAR_SLACK_SECONDS:-4}"
WALKTHROUGH_JAR_BIN="${WALKTHROUGH_JAR_BIN:-}"

while [ $# -gt 0 ]; do
    case "$1" in
        --jar)
            BOOT_JAR="${2:-}"
            shift 2 || shift ;;
        --expect-epoch)
            MODE="epoch"
            EXPECT_EPOCH="${2:-}"
            shift 2 || shift ;;
        --vs-source)
            MODE="source"
            shift ;;
        *)
            echo "[jar-fresh] PROBE_FAILED：未知参数 '$1'（用法见脚本头注释）" >&2
            exit 2 ;;
    esac
done

if [ -z "$MODE" ]; then
    echo "[jar-fresh] PROBE_FAILED：必须指定 --expect-epoch <epoch> 或 --vs-source" >&2
    exit 2
fi
if [ "$MODE" = "epoch" ]; then
    case "$EXPECT_EPOCH" in
        ''|*[!0-9]*)
            echo "[jar-fresh] PROBE_FAILED：--expect-epoch 必须是纯数字（当前='$EXPECT_EPOCH'）" >&2
            exit 2 ;;
    esac
fi
case "$NESTED_JAR_SLACK_SECONDS" in
    ''|*[!0-9]*)
        echo "[jar-fresh] PROBE_FAILED：NESTED_JAR_SLACK_SECONDS 必须是非负整数（当前='$NESTED_JAR_SLACK_SECONDS'）" >&2
        exit 2 ;;
esac

if [ ! -f "$BOOT_JAR" ]; then
    echo "[jar-fresh] PROBE_FAILED：boot jar 不存在：$BOOT_JAR" >&2
    echo "[jar-fresh]   没有产物可校验，不能把「无从判定」当成「校验通过」。" >&2
    exit 2
fi

fmt_epoch() {
    date -d "@$1" '+%Y-%m-%d %H:%M:%S' 2>/dev/null || printf 'epoch(%s)' "$1"
}

resolve_jar_tool() {
    local cand
    if [ -n "$WALKTHROUGH_JAR_BIN" ]; then
        printf '%s' "$WALKTHROUGH_JAR_BIN"
        return 0
    fi
    if [ -n "${JAVA_HOME:-}" ]; then
        cand="${JAVA_HOME}/bin/jar"
        # JAVA_HOME 常是 D:\...\jdk-17 这种反斜杠形态，Git Bash 下要先转成 POSIX 路径。
        if command -v cygpath >/dev/null 2>&1; then
            cand="$(cygpath -u "$JAVA_HOME")/bin/jar"
        fi
        if [ -x "$cand" ]; then
            printf '%s' "$cand"
            return 0
        fi
    fi
    cand="$(command -v jar 2>/dev/null)"
    if [ -n "$cand" ]; then
        printf '%s' "$cand"
        return 0
    fi
    return 1
}

JAR_TOOL="$(resolve_jar_tool)"
if [ -z "$JAR_TOOL" ]; then
    echo "[jar-fresh] PROBE_FAILED：找不到 jar 命令（设 JAVA_HOME 或 WALKTHROUGH_JAR_BIN）" >&2
    exit 2
fi

# jar tvf 的列序：$1 大小 $2 星期 $3 月 $4 日 $5 时间 $6 时区 $7 年 $8 条目名。
# 丢掉 $6（时区缩写有歧义，见头注释）后用「月 日 时间 年」按本地时区解析。
JAR_LISTING="$("$JAR_TOOL" tvf "$BOOT_JAR" 2>/dev/null)"
if [ -z "$JAR_LISTING" ]; then
    echo "[jar-fresh] PROBE_FAILED：'$JAR_TOOL' tvf 对 $BOOT_JAR 无输出，无法判定" >&2
    exit 2
fi

mapfile -t NESTED_RAW < <(printf '%s\n' "$JAR_LISTING" \
    | awk '$8 ~ /^BOOT-INF\/lib\/company-rag-.*\.jar$/ { print $3"|"$4"|"$5"|"$7"|"$8 }')
if [ "${#NESTED_RAW[@]}" -eq 0 ]; then
    echo "[jar-fresh] PROBE_FAILED：$BOOT_JAR 里没有任何 BOOT-INF/lib/company-rag-*.jar 条目" >&2
    echo "[jar-fresh]   说明它不是 repackage 后的 boot jar（或 jar 工具版本不兼容），判定不可用。" >&2
    exit 2
fi

parse_entry_epoch() {
    # 入参形如 "Nov|26|10:05:36|2026|BOOT-INF/lib/..." → 输出 epoch；解析失败返回非 0。
    local spec="$1" m d t y name epoch
    IFS='|' read -r m d t y name <<< "$spec"
    epoch="$(date -d "$m $d $t $y" +%s 2>/dev/null)"
    case "$epoch" in
        ''|*[!0-9]*) return 1 ;;
    esac
    printf '%s' "$epoch"
}

newest_class_entry_epoch() {
    # BOOT-INF/classes 下最新 .class 的条目时间（bootstrap 自身代码是否真被重打）。
    local line m d t y name epoch best=""
    while IFS= read -r line; do
        [ -z "$line" ] && continue
        IFS='|' read -r m d t y name <<< "$line"
        epoch="$(date -d "$m $d $t $y" +%s 2>/dev/null)"
        case "$epoch" in
            ''|*[!0-9]*) return 1 ;;
        esac
        if [ -z "$best" ] || [ "$epoch" -gt "$best" ]; then
            best="$epoch"
        fi
    done < <(printf '%s\n' "$JAR_LISTING" \
        | awk '$8 ~ /^BOOT-INF\/classes\/.*\.class$/ { print $3"|"$4"|"$5"|"$7"|"$8 }')
    if [ -z "$best" ]; then
        echo "__NONE__"
        return 0
    fi
    printf '%s' "$best"
}

# 模块 src/main 下最新源文件 mtime；目录不存在返回 __NONE__（由调用方决定语义）。
newest_source_epoch_of() {
    local module_dir="$1" src="$1/src/main" v
    if [ ! -d "$src" ]; then
        printf '__NONE__'
        return 0
    fi
    v="$(find "$src" -type f -printf '%T@\n' 2>/dev/null | sort -nr | head -1 | cut -d. -f1)"
    case "$v" in
        ''|*[!0-9]*) return 1 ;;
    esac
    printf '%s' "$v"
}

stale_count=0

report_stale() {
    local name="$1" actual="$2" want="$3"
    printf '[jar-fresh]   实际 陈旧 %s -> %s  [%s]（落后 %ss，期望 ≥ %s [%s]）\n' \
        "$name" "$(fmt_epoch "$actual")" "$actual" "$((want - actual))" "$(fmt_epoch "$want")" "$want"
    stale_count=$((stale_count + 1))
}

report_fresh() {
    local name="$1" actual="$2" want="$3"
    printf '[jar-fresh]   实际 新鲜 %s -> %s  [%s]（期望 ≥ %s [%s]）\n' \
        "$name" "$(fmt_epoch "$actual")" "$actual" "$(fmt_epoch "$want")" "$want"
}

CLASS_EPOCH="$(newest_class_entry_epoch)" || {
    echo "[jar-fresh] PROBE_FAILED：BOOT-INF/classes 条目时间无法解析" >&2
    exit 2
}

if [ "$MODE" = "epoch" ]; then
    want=$((EXPECT_EPOCH - NESTED_JAR_SLACK_SECONDS))
    echo "[jar-fresh] 模式 --expect-epoch：期望所有嵌套模块 jar 与 BOOT-INF/classes 均 ≥ $(fmt_epoch "$want")  [$want]（构建开始 $(fmt_epoch "$EXPECT_EPOCH") 减余量 ${NESTED_JAR_SLACK_SECONDS}s）"
    for spec in "${NESTED_RAW[@]}"; do
        name="${spec##*|}"
        ep="$(parse_entry_epoch "$spec")" || {
            echo "[jar-fresh] PROBE_FAILED：嵌套 jar 条目时间无法解析（$name -> '${spec%|*}'）" >&2
            exit 2
        }
        if [ "$ep" -lt "$want" ]; then report_stale "$name" "$ep" "$want"; else report_fresh "$name" "$ep" "$want"; fi
    done
    if [ "$CLASS_EPOCH" = "__NONE__" ]; then
        echo "[jar-fresh] PROBE_FAILED：boot jar 里没有 BOOT-INF/classes/**/*.class 条目，无法判定 bootstrap 自身代码是否被重打" >&2
        exit 2
    fi
    if [ "$CLASS_EPOCH" -lt "$want" ]; then
        report_stale "BOOT-INF/classes(最新 .class)" "$CLASS_EPOCH" "$want"
    else
        report_fresh "BOOT-INF/classes(最新 .class)" "$CLASS_EPOCH" "$want"
    fi
else
    want_desc="各模块 src/main 最新源文件 mtime（各减余量 ${NESTED_JAR_SLACK_SECONDS}s）"
    echo "[jar-fresh] 模式 --vs-source：期望 $want_desc"
    for spec in "${NESTED_RAW[@]}"; do
        name="${spec##*|}"
        ep="$(parse_entry_epoch "$spec")" || {
            echo "[jar-fresh] PROBE_FAILED：嵌套 jar 条目时间无法解析（$name -> '${spec%|*}'）" >&2
            exit 2
        }
        # 条目名形如 BOOT-INF/lib/company-rag-agent-1.0.0-SNAPSHOT.jar。
        # 不能用「砍掉最后一段 -xxx」反推模块名：版本号本身带 `-`（-1.0.0-SNAPSHOT），
        # 砍完得到 company-rag-web-1.0.0。改为在仓库里找**最长**的目录名前缀匹配，
        # 这样 company-rag-mcp-client 不会被误配到 company-rag-mcp。
        base="${name##*/}"
        module=""
        for dir in "$ROOT_DIR"/company-rag-*; do
            [ -d "$dir" ] || continue
            cand="${dir##*/}"
            case "$base" in
                "$cand"-*) [ "${#cand}" -gt "${#module}" ] && module="$cand" ;;
            esac
        done
        src_epoch="$(newest_source_epoch_of "$ROOT_DIR/$module")" || {
            echo "[jar-fresh] PROBE_FAILED：$module/src/main 下取不到源文件 mtime" >&2
            exit 2
        }
        if [ "$src_epoch" = "__NONE__" ]; then
            echo "[jar-fresh] PROBE_FAILED：$ROOT_DIR/$module/src/main 不存在 —— 模块目录与嵌套 jar 条目名对不上，判定不可用" >&2
            exit 2
        fi
        want=$((src_epoch - NESTED_JAR_SLACK_SECONDS))
        if [ "$ep" -lt "$want" ]; then report_stale "$name" "$ep" "$want"; else report_fresh "$name" "$ep" "$want"; fi
    done
    if [ "$CLASS_EPOCH" = "__NONE__" ]; then
        echo "[jar-fresh] PROBE_FAILED：boot jar 里没有 BOOT-INF/classes/**/*.class 条目" >&2
        exit 2
    fi
    src_epoch="$(newest_source_epoch_of "$ROOT_DIR/company-rag-bootstrap")" || {
        echo "[jar-fresh] PROBE_FAILED：company-rag-bootstrap/src/main 取不到源文件 mtime" >&2
        exit 2
    }
    if [ "$src_epoch" = "__NONE__" ]; then
        echo "[jar-fresh] PROBE_FAILED：company-rag-bootstrap/src/main 不存在" >&2
        exit 2
    fi
    want=$((src_epoch - NESTED_JAR_SLACK_SECONDS))
    if [ "$CLASS_EPOCH" -lt "$want" ]; then
        report_stale "BOOT-INF/classes(最新 .class)" "$CLASS_EPOCH" "$want"
    else
        report_fresh "BOOT-INF/classes(最新 .class)" "$CLASS_EPOCH" "$want"
    fi
fi

if [ "$stale_count" -ne 0 ]; then
    echo "[jar-fresh] STALE：$stale_count 个条目陈旧 —— 若构建日志是 BUILD SUCCESS，这正是 §37 警告 1 的**repackage 假成功**。" >&2
    echo "[jar-fresh]   外层 jar 的 mtime 不可信，这里只看 BOOT-INF/lib 嵌套条目与 BOOT-INF/classes 条目。" >&2
    echo "[jar-fresh]   后果：走查/复验会跑在旧代码上。先停实例，再 clean package（必要时 -am）重打。" >&2
    exit 1
fi
echo "[jar-fresh] 通过：${#NESTED_RAW[@]} 个嵌套模块 jar 与 BOOT-INF/classes 均满足新鲜度判据"
exit 0
