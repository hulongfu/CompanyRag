#!/usr/bin/env bash
# 灰度前真机走查专用：以 .env 的环境加载方式启动应用（前台进程，由调用方后台化）。
# 单独成脚本的原因：.env 是 KEY=VALUE 明文，用 set -a + source 注入可避免逐个 export 漏项。
set -a
. ./.env
set +a
# 走查统一用 8080（README 与前端示例地址一致），覆盖 .env 里的 8081
export SERVER_PORT=8080
export LOG_PATH=./logs

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

# ============================================================
# 走查前停实例（计划 §20 建议 2 → T10）
#
# 为什么必须停：上一轮走查遗留的 java 进程仍占着 8080 时，新实例启动失败但
# 旧实例照常应答 curl，表现为「改了配置/换了 jar 却看不到任何效果」——
# 走查结论会建立在一个根本没被替换掉的进程上，等于白走查。
#
# 停的口径：只按**监听端口**精确定位 PID，不按进程名批量杀。
# 按名字杀 java 会连带命中 IDE、Gradle daemon 等无关 JVM。
# ============================================================
pids_listening_on_port() {
    # netstat 列序：协议 本地地址 外部地址 状态 PID。
    # 本地地址形如 0.0.0.0:8080 或 [::]:8080，故按后缀匹配端口。
    netstat -ano -p tcp 2>/dev/null | awk -v port=":${SERVER_PORT}" '
        $1 == "TCP" && $4 == "LISTENING" && $2 ~ (port "$") && $5 ~ /^[0-9]+$/ { print $5 }
    ' | sort -u
}

stop_instance_on_port() {
    local pids pid waited
    pids="$(pids_listening_on_port)"
    if [ -z "$pids" ]; then
        echo "[walkthrough] 端口 $SERVER_PORT 无监听实例，无需停"
        return 0
    fi
    echo "[walkthrough] 端口 $SERVER_PORT 上存在残留实例，PID: $(echo $pids)"

    if ! command -v taskkill >/dev/null 2>&1; then
        echo "[walkthrough] 错误：本机无 taskkill（非 Windows），无法按端口停实例。" >&2
        echo "[walkthrough] 请手工停止上述 PID 后重试，不要带着旧实例走查。" >&2
        return 1
    fi

    # 先试温和退出（不带 /F）。实测事实：Windows 下 taskkill 不带 /F 只能关 GUI 窗口，
    # 对 `java -jar` 这类控制台进程一律失败，因此这一步实际只是给「恰好是 GUI 启动器」
    # 的场景留一次机会，绝大多数情况下会在下面超时后走强杀。窗口给 5s 而非更长，
    # 避免每次走查都为注定失败的尝试干等。
    for pid in $pids; do
        taskkill //PID "$pid" >/dev/null 2>&1 \
            || echo "[walkthrough] PID=$pid 温和停止未生效（控制台 JVM 属预期），将强制结束"
    done

    waited=0
    while [ "$waited" -lt 5 ]; do
        pids="$(pids_listening_on_port)"
        [ -z "$pids" ] && { echo "[walkthrough] 残留实例已退出（等待 ${waited}s）"; return 0; }
        sleep 1
        waited=$((waited + 1))
    done

    # 温和退出超时：强制结束整棵进程树，避免留下占端口的子进程。
    # 代价是跳过 Spring 优雅关闭钩子（连接池/调度器不会正常 close）。走查环境是本地
    # 开发库 + 单机实例，可接受；生产实例绝不能用本脚本停，请按部署方式优雅下线。
    echo "[walkthrough] 5s 内端口仍被占用，强制结束 PID: $(echo $pids)"
    for pid in $pids; do
        taskkill //F //T //PID "$pid" >/dev/null 2>&1 || echo "[walkthrough] PID=$pid 强制结束失败" >&2
    done

    pids="$(pids_listening_on_port)"
    if [ -n "$pids" ]; then
        echo "[walkthrough] 错误：强制结束后端口 $SERVER_PORT 仍被占用（PID: $(echo $pids)），终止启动" >&2
        return 1
    fi
    echo "[walkthrough] 端口 $SERVER_PORT 已释放"
}

stop_instance_on_port || exit 1

# 只停不启：给「先清环境、稍后再手工起」的走查节奏用，也让停实例这段可被单独验证。
if [ "${WALKTHROUGH_STOP_ONLY:-0}" = "1" ]; then
    echo "[walkthrough] WALKTHROUGH_STOP_ONLY=1，仅停实例不启动"
    exit 0
fi

# ============================================================
# 走查前重打 boot jar，并校验它**真的**被刷新（计划 §45，闭合 §37 警告 1）
#
# 缺陷：`mvn -pl company-rag-bootstrap package` 会打印 `Replacing main artifact ...`
# 并 BUILD SUCCESS，但 BOOT-INF/lib 里的嵌套模块 jar 根本没刷新 —— §37 实测外层 jar
# mtime 停在 10:59、嵌套 company-rag-agent jar 停在上一轮的 10:57。走查因此跑在旧代码
# 上、结论全废，而构建日志一片绿。这是**假成功**，比直接失败危险得多。
#
# 本段的立场：**红即退出非 0，绝不 warn 后继续**（warn-and-continue 正是该缺陷的成因）。
# 新鲜度判据本身不在这里实现，统一调 `scripts/check-boot-jar-fresh.sh`（单一实现，
# 走查的两个入口共用），避免同一判据多份手抄（§42/§43/§44 消灭的就是这种漂移）。
#
# 三种必须可区分的红（各自带一个判定名，便于日志里直接 grep 定位）：
#   LOCKED          jar 被运行中实例锁定 → repackage 写不进去。mvn 非 0 且输出含锁定特征。
#                   与下面两种不同：这是「打包直接失败」，不会给出假绿。
#   BUILD_FAILED    mvn 非 0 但输出不含锁定特征 → 构建本身的问题。
#   STALE           mvn 报成功，但嵌套 jar / BOOT-INF/classes 条目时间未刷新
#                   （check-boot-jar-fresh.sh exit 1）—— 即 §37 警告 1 的假成功形态。
#   另有 exit 2 = PROBE_FAILED（jar 不存在 / 无 jar 命令 / 解析不出条目），
#   按「检查失效」处理，同样终止启动。
#
# 为什么打包带 -am：`-pl company-rag-bootstrap clean package` 只重编 bootstrap，其余模块
# jar 取自本地仓库既有产物（§41 建议 2 记的同族陷阱：jar 里根本没有那处改动）。带 -am +
# clean 后全部内部模块 jar 都是本次产物，「每个嵌套条目 ≥ 本次构建开始时刻」才成立，
# 顺带消灭 target/classes 陈旧 class 造成的假绿/假红。
# 代价：clean 会清掉各模块 target/，surefire 报告这类「现场证据」一并消失（§44 事故同源），
# 需要留证据时请先自行备份报告。
#
# WALKTHROUGH_PACKAGE=0 只做「不重打」，**不关闭校验**：改走 --vs-source 判据（jar 必须
# 不比源码旧）。所以本脚本不存在「跳过校验直接起」的路径。
# ============================================================

# boot jar 路径（可用 BOOT_JAR 覆盖，供自检把校验指向别的产物）
BOOT_JAR="${BOOT_JAR:-$ROOT_DIR/company-rag-bootstrap/target/company-rag-bootstrap-1.0.0-SNAPSHOT.jar}"
# 打包模块集（默认 bootstrap，配合 -am 拉全部内部模块）
PACKAGE_PL="${PACKAGE_PL:-company-rag-bootstrap}"
# 默认重打；置 0 表示沿用现有 jar，但仍强制做 --vs-source 新鲜度校验。
WALKTHROUGH_PACKAGE="${WALKTHROUGH_PACKAGE:-1}"
# 只打包+校验不启动，用于「先验证打包链路、稍后再起实例」的走查节奏。
WALKTHROUGH_PACKAGE_ONLY="${WALKTHROUGH_PACKAGE_ONLY:-0}"
# 测试钩子：WALKTHROUGH_MVN_BIN 可指向 stub，用于在不发起真实构建的前提下复现
# 「BUILD SUCCESS 但 jar 未刷新」等形态（§45 的验证用例即依赖它）。
WALKTHROUGH_MVN_BIN="${WALKTHROUGH_MVN_BIN:-mvn}"
JAR_FRESH_CHECK="$ROOT_DIR/scripts/check-boot-jar-fresh.sh"

# repackage 因文件被占用而失败时的输出特征（Windows 中英文 + 常见 maven 措辞）。
# 只用于**分类**，不用于放行：无论是否命中，mvn 非 0 都是红。
LOCK_OUTPUT_PATTERN='being used by another process|另一个程序正在使用此文件|used by another process|Access is denied|拒绝访问|Permission denied|Failed to delete|Failed to rename|Failed to filter'

run_jar_fresh_check() {
    local rc
    bash "$JAR_FRESH_CHECK" --jar "$BOOT_JAR" "$@"
    rc=$?
    case "$rc" in
        0) return 0 ;;
        1)
            echo "[walkthrough] STALE：boot jar 陈旧（check-boot-jar-fresh.sh exit 1）—— 终止启动。" >&2
            echo "[walkthrough]   若上面 maven 是 BUILD SUCCESS，这就是 §37 警告 1 的 **repackage 假成功**；" >&2
            echo "[walkthrough]   外层 jar 的 mtime 不可信，判据只看 BOOT-INF/lib 嵌套 jar 条目时间。" >&2
            return 1 ;;
        *)
            echo "[walkthrough] PROBE_FAILED：新鲜度校验本身失效（exit $rc）—— 终止启动。" >&2
            echo "[walkthrough]   「无法判定」不等于「判定通过」，不得带着未知状态的 jar 走查。" >&2
            return 1 ;;
    esac
}

package_boot_jar() {
    local build_start mvn_args=() build_log rc
    if ! command -v "$WALKTHROUGH_MVN_BIN" >/dev/null 2>&1 && [ ! -x "$WALKTHROUGH_MVN_BIN" ]; then
        echo "[walkthrough] BUILD_FAILED：找不到 maven 可执行文件（$WALKTHROUGH_MVN_BIN）" >&2
        return 1
    fi
    # 默认 -o（与 scripts/verify.sh 一致）。注意 -o 的隐含前提：本地仓库里必须有构建插件，
    # 否则报的是 `Cannot access aliyunmaven ... in offline mode` 这类依赖解析错，
    # 与 §37 的假成功无关、却会把排查带偏。实测本机 2026-11-28 就因缺 maven-jar-plugin:3.4.2
    # 踩到过一次；补拉一次后即恢复。若再次遇到，置 WALKTHROUGH_MVN_OFFLINE=0 联网构建一次。
    mvn_args=(-o -pl "$PACKAGE_PL" -am clean package -DskipTests)
    if [ "${WALKTHROUGH_MVN_OFFLINE:-1}" = "0" ]; then
        mvn_args=("${mvn_args[@]:1}")
    fi
    # 与 scripts/verify.sh 同一约定：本地仓库不在默认路径时必须显式指定，否则离线模式
    # 连 parent POM 都解析不到，报出来的是一屏环境错而非构建错。
    if [ -n "${MAVEN_REPO_LOCAL:-}" ]; then
        mvn_args+=("-Dmaven.repo.local=$MAVEN_REPO_LOCAL")
    fi

    # 期望时间戳在**调用 maven 之前**取，避免把构建耗时算进容差；
    # DOS 时间戳 2s 分辨率带来的余量由 check-boot-jar-fresh.sh 统一处理。
    build_start="$(date +%s)"
    echo "[walkthrough] 停实例后重打 boot jar：$WALKTHROUGH_MVN_BIN ${mvn_args[*]}"
    echo "[walkthrough] 提醒：clean 会清空各模块 target/（含 surefire 报告等现场证据，§44 同源）"
    build_log="$(mktemp "${TMPDIR:-/tmp}/walkthrough-package.XXXXXX")"
    # 必须 tee 留痕：锁定 vs 其它失败的分类全靠这份输出，丢了就没法区分两种红。
    "$WALKTHROUGH_MVN_BIN" "${mvn_args[@]}" 2>&1 | tee "$build_log"
    rc=${PIPESTATUS[0]}
    if [ "$rc" -ne 0 ]; then
        echo "[walkthrough] maven 退出码=$rc，日志副本：$build_log" >&2
        if grep -Eiq "$LOCK_OUTPUT_PATTERN" "$build_log"; then
            echo "[walkthrough] LOCKED：repackage 因 jar 被占用而失败（输出含文件锁定/拒绝访问特征）。" >&2
            echo "[walkthrough]   这是「jar 被运行中实例锁定」的形态，与 §37 的假成功是两种缺陷。" >&2
            echo "[walkthrough]   处置：WALKTHROUGH_STOP_ONLY=1 bash scripts/walkthrough-run-app.sh" >&2
            echo "[walkthrough]   确认端口无监听，并检查 IDE / 其它 java 进程是否仍打开该 jar，然后重跑。" >&2
        else
            echo "[walkthrough] BUILD_FAILED：打包失败且输出不含锁定特征 —— 属构建本身的问题。" >&2
            echo "[walkthrough]   处置：看上面 maven 输出定位编译/依赖错误，不要往「jar 被锁」方向查。" >&2
        fi
        return 1
    fi
    run_jar_fresh_check --expect-epoch "$build_start" || return 1
    echo "[walkthrough] boot jar 已刷新，可安全起实例"
    return 0
}

if [ "$WALKTHROUGH_PACKAGE" = "0" ]; then
    echo "[walkthrough] WALKTHROUGH_PACKAGE=0：不重打，改为校验现有 jar 不比源码陈旧"
    run_jar_fresh_check --vs-source || exit 1
elif ! package_boot_jar; then
    exit 1
fi

# 只打包不启动：让「打包链路本身」可被单独验证（§45 的验证用例即走这条出口）。
if [ "$WALKTHROUGH_PACKAGE_ONLY" = "1" ]; then
    echo "[walkthrough] WALKTHROUGH_PACKAGE_ONLY=1，仅打包并校验，不启动实例"
    exit 0
fi

exec "D:/programFile/java/jdk-17/bin/java" -jar "$BOOT_JAR"
