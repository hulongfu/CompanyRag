#!/usr/bin/env bash
# verify.sh —— 提交/推送前的本地门禁（替代 GitHub Actions）
#
# 为什么不用 Actions：本仓库部署形态为 docker-compose 单机、GitHub 网络常不可达，
# 建在不可达基础设施上的门禁等于没有门禁。故门禁落在本地，零新依赖、离线可用。
#
# 默认窄范围：只编译并测试「有改动的模块」（mvn -o -pl <模块> -am），
# 全仓 888 个测试方法非必要不跑；确需全量时显式加 --full。
#
# 用法：
#   scripts/verify.sh [--full]
#   退出码：0 全部通过；1 任一步骤失败。
#
# 启用推送拦截（属本地仓库配置，需自行执行一次）：
#   git config core.hooksPath .githooks

set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

FULL=0
[ "${1:-}" = "--full" ] && FULL=1

MVN_ARGS=(-o -q)

# 本地 Maven 仓库不在默认路径（~/.m2/repository）的机器上，离线模式连 parent POM
# 都解析不到，门禁会以一屏 "Non-resolvable parent POM" 失败——看起来像代码问题，
# 实则环境缺配置，等于门禁失效。用 MAVEN_REPO_LOCAL 指定即可，未指定则完全沿用
# Maven 自身 settings.xml 的解析结果（不传该参数，默认行为不变）。
# 注：更彻底的做法是在 ~/.m2/settings.xml 里配 <localRepository>，一次配置后
# 手工 mvn、IDE、本脚本、run-it.sh 全部生效，无需每个入口单独传参。
if [ -n "${MAVEN_REPO_LOCAL:-}" ]; then
    MVN_ARGS+=("-Dmaven.repo.local=$MAVEN_REPO_LOCAL")
fi

fail=0

step() {
    local name="$1"; shift
    echo "[verify] ▶ $name"
    if "$@"; then
        echo "[verify] ✓ $name"
    else
        echo "[verify] ✗ $name 失败" >&2
        fail=1
    fi
}

# 从工作区 + 暂存区 + 未推送提交推导受影响模块，避免全仓跑测试
#
# 基线选择（VERIFY_BASE 优先）：
#   VERIFY_BASE 由 pre-push 从 hook stdin 的 <remote_oid> 注入，即「本次推送目标分支的远端当前 tip」，
#   是最准确的基线。手工执行时无此变量，退回 @{upstream}。
#   不能无条件用 @{upstream}：origin(GitHub) 常年网络不可达，本地 main 的 upstream 又指向它，
#   基线会落后上百个提交（这些提交其实早已推到 gitee），三点 diff 退化成全仓改动，
#   门禁每次变成全模块 install + 全量测试，慢到超时、等于没有门禁。
changed_modules() {
    local base files
    base="${VERIFY_BASE:-$(git rev-parse --abbrev-ref '@{upstream}' 2>/dev/null || echo HEAD)}"
    files="$( { git diff --name-only HEAD; git diff --name-only --cached; git diff --name-only "$base"...HEAD 2>/dev/null; } \
        | sort -u | grep '^company-rag-' || true )"
    printf '%s\n' "$files" | cut -d/ -f1 | sort -u | grep '^company-rag-' || true
}

# 前端改动范围：模板与静态资源会直接影响页面行为，但不在 Maven 模块图里，
# changed_modules 永远看不到它们，必须单独识别。
changed_frontend() {
    local base files
    base="${VERIFY_BASE:-$(git rev-parse --abbrev-ref '@{upstream}' 2>/dev/null || echo HEAD)}"
    files="$( { git diff --name-only HEAD; git diff --name-only --cached; git diff --name-only "$base"...HEAD 2>/dev/null; } \
        | sort -u )"
    printf '%s\n' "$files" \
        | grep -E '^(frontend-tests/|company-rag-web/src/main/resources/(templates|static)/)' || true
}

step "模块依赖方向（R1）" bash scripts/check-module-deps.sh
# 集成测试标签纪律（P-4）：漏标的 *IT 会进默认 mvn test 起 Testcontainers / 连真库，
# 破坏面是全仓库默认构建。该约束原先只写在 pom 注释里靠人遵守，此处改为机器拦。
step "集成测试标签纪律（P-4）" bash scripts/check-it-tags.sh

if [ "$FULL" -eq 1 ]; then
    step "全仓测试" mvn "${MVN_ARGS[@]}" test
else
    MODULES="$(changed_modules | paste -sd, -)"
    if [ -z "$MODULES" ]; then
        echo "[verify] 无 Java 模块改动，跳过编译与测试"
    else
        echo "[verify] 受影响模块：$MODULES"
        # 先把依赖模块装到本地仓库（跳过其测试），再只对受影响模块跑测试，
        # 否则 -am 会把依赖模块的全部测试重跑一遍，窄范围就失去意义
        step "依赖模块安装" mvn "${MVN_ARGS[@]}" -pl "$MODULES" -am install -DskipTests
        step "受影响模块测试" mvn "${MVN_ARGS[@]}" -pl "$MODULES" test
    fi
fi

# 前端纯判定逻辑回归（frontend-tests/，零依赖 node:test）：
# 这些断言从模板现场抽取源码执行，覆盖 SSE 误报、续跑上限、状态映射、vendor 本地化等
# Java 单测查不到的问题。它不在 Maven 模块图内，必须单独触发，否则改了模板也不会有红灯。
# 未安装 node 时只告警不阻断：门禁的硬约束是后端正确性，不能因为缺 node 让人无法推送。
FRONTEND_CHANGED="$(changed_frontend)"
if [ "$FULL" -eq 1 ] || [ -n "$FRONTEND_CHANGED" ]; then
    if command -v node >/dev/null 2>&1; then
        if [ -n "$FRONTEND_CHANGED" ]; then
            echo "[verify] 前端改动：$(printf '%s\n' "$FRONTEND_CHANGED" | wc -l | tr -d ' ') 个文件"
        fi
        ( cd frontend-tests && node --test ) && echo "[verify] ✓ 前端纯判定回归" \
            || { echo "[verify] ✗ 前端纯判定回归 失败" >&2; fail=1; }
    else
        echo "[verify] ! 未找到 node，跳过前端纯判定回归（请自行 cd frontend-tests && node --test）" >&2
    fi
else
    echo "[verify] 无前端模板/静态资源改动，跳过前端纯判定回归"
fi

# 部署预检查的是 .env 填写完整性，属部署期约束而非代码正确性：
# 本地 .env 不全很常见，若据此阻断推送，等于没配全部署变量的人永远无法提交代码。
# 故此处只告警不置失败，真正部署前仍需单独跑 scripts/preflight.sh。
if [ -f .env ]; then
    if bash scripts/preflight.sh; then
        echo "[verify] ✓ 部署前必填项预检"
    else
        echo "[verify] ! 部署前预检未通过（仅告警，不阻断推送；部署前必须单独跑通 scripts/preflight.sh）" >&2
    fi
else
    echo "[verify] 跳过部署预检：无 .env"
fi

if [ "$fail" -ne 0 ]; then
    echo "[verify] 门禁未通过" >&2
    exit 1
fi
echo "[verify] 门禁通过"
exit 0
