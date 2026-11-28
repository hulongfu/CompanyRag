#!/usr/bin/env bash
# check-boot-jar-fresh.sh —— boot jar 新鲜度校验的**唯一实现**（计划 §45，闭合 §37 警告 1）
#
# 背景（§37 警告 1 实测）：`mvn -pl company-rag-bootstrap package` 会打印
# `Replacing main artifact ...` 并 **BUILD SUCCESS**，但 BOOT-INF/lib 里的嵌套模块 jar
# 根本没刷新（外层 jar mtime 停在 10:59，嵌套 company-rag-agent jar 停在上一轮 10:57）。
# 走查因此跑在旧代码上、结论全废，而构建日志一片绿 —— 属**假成功**，比直接失败危险得多。
#
# 判据（§37 钉死时间层，§45 警告 1 补哈希层，两层并存）：
# 外层 jar 的 mtime **不可信**。时间层唯一可信的是 `jar tvf <boot-jar>` 里
# `BOOT-INF/lib/company-rag-*.jar` 这些**嵌套条目的时间戳**；本脚本从不读外层 jar 的 mtime。
#
# 为什么现在还要哈希层（§45 警告 1）：时间层依赖 zip 条目时间。一旦根 pom 打开
# `project.build.outputTimestamp`（可复现构建），所有条目时间会被钉死成同一固定值，
# `--expect-epoch` 会恒红、`--vs-source` 会恒红或恒绿取决于那个固定值 —— 门禁失去判别力，
# 且是「脚本不给结论」的最坏形态。故新增内容判据：把 boot jar 里的嵌套条目字节
# （`unzip -p` 管道 sha256sum）与仓库内 `<module>/target/<同名 jar>` 的 sha256 比对。
# 内容不一致 = 重新打了模块却没 repackage，与「假成功」同义。
#
# 降级矩阵（**不得静默给绿**）：
#   哈希可用 + 时间可用        → 两层都判，任一不满足 → exit 1
#   哈希可用 + 时间不可用      → 只判哈希，打印「可复现构建时间戳…已由哈希判据接管」
#   哈希不可用 + 时间可用      → 只判时间，打印「哈希判据不可用：<原因>」
#   哈希不可用 + 时间不可用    → exit 2 PROBE_FAILED（无从判定，绝不给绿）
# 时间「不可用」的识别形态：所有嵌套条目时间完全相同，或全部早于 1980-01-02。
# 哈希「不可用」的形态：找不到 unzip（**不** exit 2，离线/精简环境误红比漏判更糟），
# 或某条目在 `<module>/target/` 下没有同名 jar。
# `BOOT-INF/classes` 没有对应单文件可哈希，始终只走时间层；时间不可用时按矩阵第 2/4 行处理。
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
#                      同时（哈希判据可用时）比对嵌套条目与各模块 target jar 的 sha256。
#   --vs-source        逐个模块比较：嵌套 jar 条目时间 ≥ 该模块「源码面」最新 mtime；
#                      BOOT-INF/classes 最新 .class ≥ bootstrap 模块「源码面」最新 mtime。
#                      「源码面」= `<module>/src/main` 下所有文件（含 src/main/resources，
#                      如 application.yml）+ `<module>/pom.xml` + 仓库根 `pom.xml`。
#                      含 pom 的理由（§45 警告 2）：改依赖版本 / dependencyManagement 也会让
#                      产物过期，根 pom 尤其影响全部模块。旧版只看 src/main，会静默漏判。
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

# 哈希判据要读 boot jar 里的嵌套条目字节。找不到 unzip 时**不** exit 2：
# 离线/精简环境没有 unzip 很常见，那会让门禁误红；按降级矩阵退到只判时间判据，
# 并显式打印「哈希判据不可用」——降级必须可见，不能静默给绿。
UNZIP_TOOL="$(command -v unzip 2>/dev/null || true)"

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

# 模块「源码面」最新 mtime：`<module>/src/main` 下所有文件 + `<module>/pom.xml` + 仓库根 `pom.xml`。
#
# 为什么必须含 pom.xml（§45 警告 2 闭合）：只比 src/main 时，改依赖版本、改
# dependencyManagement、改 resources 过滤都不会让本模式变红，而产物其实已经过期。
# 根 pom 尤其重要 —— 改它的 dependencyManagement 会让**所有**模块产物变旧。
# src/main/resources 本来就在 src/main 之下，随之一起纳入（application.yml 改动同理）。
#
# __NONE__ 语义不变：目录/文件缺失由调用方判 PROBE_FAILED。
# 但 `<module>/pom.xml` 缺失也返回 __NONE__：那说明模块目录与嵌套 jar 条目名对不上，
# 判据不可用，不能当成「没有源文件所以新鲜」。
newest_source_epoch_of() {
    local module_dir="$1" src="$1/src/main" v
    if [ ! -d "$src" ] || [ ! -f "$module_dir/pom.xml" ] || [ ! -f "$ROOT_DIR/pom.xml" ]; then
        printf '__NONE__'
        return 0
    fi
    v="$(find "$src" "$module_dir/pom.xml" "$ROOT_DIR/pom.xml" -type f -printf '%T@\n' 2>/dev/null \
        | sort -nr | head -1 | cut -d. -f1)"
    case "$v" in
        ''|*[!0-9]*) return 1 ;;
    esac
    printf '%s' "$v"
}

# 嵌套条目 base 名 → 仓库内的模块目录名（最长前缀匹配）。
# 不能用「砍掉最后一段 -xxx」反推：版本号本身带 `-`（-1.0.0-SNAPSHOT），砍完得到
# company-rag-web-1.0.0。取最长前缀还能保证 company-rag-mcp-client 不误配到 company-rag-mcp。
module_of_base() {
    local base="$1" module="" dir cand
    for dir in "$ROOT_DIR"/company-rag-*; do
        [ -d "$dir" ] || continue
        cand="${dir##*/}"
        case "$base" in
            "$cand"-*) [ "${#cand}" -gt "${#module}" ] && module="$cand" ;;
        esac
    done
    printf '%s' "$module"
}

# ---- 判据可用性探测（§45 警告 1：哈希层与时间层并存）----
# 时间层为什么可能不可用：一旦打开 project.build.outputTimestamp（可复现构建），
# zip 条目时间会被钉死成同一固定值，此时时间判据既可能恒红也可能恒绿 —— 失去判别力。
# 识别形态：所有嵌套条目时间完全相同，或全部早于 1980-01-02（zip 纪元起点）。
NESTED_EPOCHS=()
for spec in "${NESTED_RAW[@]}"; do
    name="${spec##*|}"
    ep="$(parse_entry_epoch "$spec")" || {
        echo "[jar-fresh] PROBE_FAILED：嵌套 jar 条目时间无法解析（$name -> '${spec%|*}'）" >&2
        exit 2
    }
    NESTED_EPOCHS+=("$ep")
done

time_usable=1
first_epoch="${NESTED_EPOCHS[0]}"
all_same=1
all_ancient=1
for ep in "${NESTED_EPOCHS[@]}"; do
    [ "$ep" = "$first_epoch" ] || all_same=0
    [ "$ep" -lt 315532800 ] || all_ancient=0
done
if [ "$all_same" = "1" ] || [ "$all_ancient" = "1" ]; then
    time_usable=0
fi

# 哈希层可用性：需要 unzip，且每个嵌套条目都能在 <module>/target/ 下找到同名 jar。
# 找不到 unzip 时**不** exit 2 —— 离线/精简环境误红比漏判更糟，按降级矩阵退到只判时间。
hash_available=1
hash_reason=""
if [ -z "$UNZIP_TOOL" ]; then
    hash_available=0
    hash_reason="找不到 unzip 命令"
else
    for spec in "${NESTED_RAW[@]}"; do
        name="${spec##*|}"
        base="${name##*/}"
        module="$(module_of_base "$base")"
        if [ -z "$module" ] || [ ! -f "$ROOT_DIR/$module/target/$base" ]; then
            hash_available=0
            hash_reason="条目 $name 没有对应的 $module/target/$base"
            break
        fi
    done
fi

if [ "$time_usable" = "0" ]; then
    echo "[jar-fresh] 提示：检测到可复现构建时间戳，时间判据不适用，已由哈希判据接管"
fi
if [ "$hash_available" = "0" ]; then
    echo "[jar-fresh] 提示：哈希判据不可用（$hash_reason），本次只判时间判据"
fi
# 降级矩阵最后一行：两层都不可用 = 无从判定，绝不给绿。
if [ "$time_usable" = "0" ] && [ "$hash_available" = "0" ]; then
    echo "[jar-fresh] PROBE_FAILED：时间判据（可复现构建时间戳）与哈希判据（$hash_reason）均不可用，无从判定" >&2
    exit 2
fi

stale_count=0

report_stale() {
    local name="$1" actual="$2" want="$3"
    printf '[jar-fresh]   实际 陈旧 %s -> %s  [%s]（落后 %ss，期望 ≥ %s [%s]）\n' \
        "$name" "$(fmt_epoch "$actual")" "$actual" "$((want - actual))" "$(fmt_epoch "$want")" "$want"
    stale_count=$((stale_count + 1))
}

# 哈希判据的红：内容不一致说明嵌套副本不是当前 target 产物（重新打了模块却没 repackage）。
report_hash_stale() {
    local name="$1" want_sha="$2" got_sha="$3"
    printf '[jar-fresh]   实际 内容不一致 %s（boot jar 内 %s ≠ target %s）\n' \
        "$name" "${got_sha:0:12}" "${want_sha:0:12}"
    stale_count=$((stale_count + 1))
}

report_hash_fresh() {
    local name="$1" sha="$2"
    printf '[jar-fresh]   实际 内容一致 %s（sha256 %s）\n' "$name" "${sha:0:12}"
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
    idx=0
    for spec in "${NESTED_RAW[@]}"; do
        name="${spec##*|}"
        ep="${NESTED_EPOCHS[$idx]}"
        idx=$((idx + 1))
        if [ "$hash_available" = "1" ]; then
            base="${name##*/}"
            module="$(module_of_base "$base")"
            got_sha="$("$UNZIP_TOOL" -p "$BOOT_JAR" "$name" 2>/dev/null | sha256sum | cut -d' ' -f1)"
            want_sha="$(sha256sum "$ROOT_DIR/$module/target/$base" 2>/dev/null | cut -d' ' -f1)"
            if [ -z "$got_sha" ] || [ -z "$want_sha" ]; then
                echo "[jar-fresh] PROBE_FAILED：取不到 $name 或 $module/target/$base 的 sha256" >&2
                exit 2
            fi
            if [ "$got_sha" != "$want_sha" ]; then report_hash_stale "$name" "$want_sha" "$got_sha"; else report_hash_fresh "$name" "$got_sha"; fi
        fi
        if [ "$time_usable" = "1" ]; then
            if [ "$ep" -lt "$want" ]; then report_stale "$name" "$ep" "$want"; else report_fresh "$name" "$ep" "$want"; fi
        fi
    done
    if [ "$CLASS_EPOCH" = "__NONE__" ]; then
        echo "[jar-fresh] PROBE_FAILED：boot jar 里没有 BOOT-INF/classes/**/*.class 条目，无法判定 bootstrap 自身代码是否被重打" >&2
        exit 2
    fi
    if [ "$time_usable" = "1" ]; then
        if [ "$CLASS_EPOCH" -lt "$want" ]; then
            report_stale "BOOT-INF/classes(最新 .class)" "$CLASS_EPOCH" "$want"
        else
            report_fresh "BOOT-INF/classes(最新 .class)" "$CLASS_EPOCH" "$want"
        fi
    else
        echo "[jar-fresh]   跳过 BOOT-INF/classes：时间判据不适用，且该条目无对应单文件可哈希"
    fi
else
    want_desc="各模块「源码面」最新 mtime（src/main 全部文件 + 模块 pom.xml + 根 pom.xml，各减余量 ${NESTED_JAR_SLACK_SECONDS}s）"
    echo "[jar-fresh] 模式 --vs-source：期望 $want_desc"
    idx=0
    for spec in "${NESTED_RAW[@]}"; do
        name="${spec##*|}"
        ep="${NESTED_EPOCHS[$idx]}"
        idx=$((idx + 1))
        base="${name##*/}"
        module="$(module_of_base "$base")"
        if [ "$hash_available" = "1" ]; then
            got_sha="$("$UNZIP_TOOL" -p "$BOOT_JAR" "$name" 2>/dev/null | sha256sum | cut -d' ' -f1)"
            want_sha="$(sha256sum "$ROOT_DIR/$module/target/$base" 2>/dev/null | cut -d' ' -f1)"
            if [ -z "$got_sha" ] || [ -z "$want_sha" ]; then
                echo "[jar-fresh] PROBE_FAILED：取不到 $name 或 $module/target/$base 的 sha256" >&2
                exit 2
            fi
            if [ "$got_sha" != "$want_sha" ]; then report_hash_stale "$name" "$want_sha" "$got_sha"; else report_hash_fresh "$name" "$got_sha"; fi
        fi
        if [ "$time_usable" = "1" ]; then
            src_epoch="$(newest_source_epoch_of "$ROOT_DIR/$module")" || {
                echo "[jar-fresh] PROBE_FAILED：$module 的源码面取不到 mtime" >&2
                exit 2
            }
            if [ "$src_epoch" = "__NONE__" ]; then
                echo "[jar-fresh] PROBE_FAILED：$ROOT_DIR/$module/src/main 或 $module/pom.xml 缺失 —— 模块目录与嵌套 jar 条目名对不上，判定不可用" >&2
                exit 2
            fi
            want=$((src_epoch - NESTED_JAR_SLACK_SECONDS))
            if [ "$ep" -lt "$want" ]; then report_stale "$name" "$ep" "$want"; else report_fresh "$name" "$ep" "$want"; fi
        fi
    done
    if [ "$CLASS_EPOCH" = "__NONE__" ]; then
        echo "[jar-fresh] PROBE_FAILED：boot jar 里没有 BOOT-INF/classes/**/*.class 条目" >&2
        exit 2
    fi
    if [ "$time_usable" = "1" ]; then
        src_epoch="$(newest_source_epoch_of "$ROOT_DIR/company-rag-bootstrap")" || {
            echo "[jar-fresh] PROBE_FAILED：company-rag-bootstrap 的源码面取不到 mtime" >&2
            exit 2
        }
        if [ "$src_epoch" = "__NONE__" ]; then
            echo "[jar-fresh] PROBE_FAILED：company-rag-bootstrap/src/main 或 company-rag-bootstrap/pom.xml 缺失" >&2
            exit 2
        fi
        want=$((src_epoch - NESTED_JAR_SLACK_SECONDS))
        if [ "$CLASS_EPOCH" -lt "$want" ]; then
            report_stale "BOOT-INF/classes(最新 .class)" "$CLASS_EPOCH" "$want"
        else
            report_fresh "BOOT-INF/classes(最新 .class)" "$CLASS_EPOCH" "$want"
        fi
    else
        echo "[jar-fresh]   跳过 BOOT-INF/classes：时间判据不适用，且该条目无对应单文件可哈希"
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
