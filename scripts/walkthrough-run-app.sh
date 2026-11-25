#!/usr/bin/env bash
# 灰度前真机走查专用：以 .env 的环境加载方式启动应用（前台进程，由调用方后台化）。
# 单独成脚本的原因：.env 是 KEY=VALUE 明文，用 set -a + source 注入可避免逐个 export 漏项。
set -a
. ./.env
set +a
# 走查统一用 8080（README 与前端示例地址一致），覆盖 .env 里的 8081
export SERVER_PORT=8080
export LOG_PATH=./logs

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

exec "D:/programFile/java/jdk-17/bin/java" -jar company-rag-bootstrap/target/company-rag-bootstrap-1.0.0-SNAPSHOT.jar
