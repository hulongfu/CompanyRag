#!/usr/bin/env bash
# ci-approval-gate-it.sh —— 审批域集成测试门禁（灰度前必跑，P-3）
#
# 由 .gitee/workflows/ci.yml 的 approval-gate-it stage 调用，也可本地直接执行。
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
# 为什么不注入密钥：
#   本门禁的 7 个 IT 实测均不读 DASHSCOPE_API_KEY / SILICONFLOW_API_KEY，真库由
#   Testcontainers 自带容器提供；runner 上也不存在 .env（已被 .gitignore 忽略）。
#   零密钥即少一处泄露面。
#
# 用法：
#   scripts/ci-approval-gate-it.sh
#   环境变量：
#     MVN            maven 可执行文件（默认 mvn，走 runner 自带的在线仓库，不加 -o）
#     SKIP_DOCKER=1  跳过 Docker 探测（仅本地排查用；CI 上不要用）
#   退出码：0 门禁通过；1 任一步失败（含 runner 无 Docker）
#
# 注意：本脚本刻意不使用 `set -e`。需要分别采集 maven 与断言的退出码，
# 任何一个非 0 都要在末尾统一报出，不能让脚本在中途静默退出。

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR" || exit 1

MVN="${MVN:-mvn}"
GATE_IT_CLASSES="DocumentPublishApprovalPipelineIT,AgentApprovalResumeRealSaverIT,ToolApprovalConcurrencyIT,AgentApprovalResumeFallbackGateIT,JsonGraphWorkflowIT,WorkflowDefinitionDdlIT,TenantAgentIsolationIT"

# ---- 1) Docker 探测：没有可用 daemon 就明确失败，绝不静默跳过 ----
# Testcontainers 起真 PG 依赖 docker daemon。若这里只是 warn 后跳过，流水线会报绿，
# 而灰度前门禁实际一例未跑 —— 比没有门禁更危险。
if [ "${SKIP_DOCKER:-0}" = "1" ]; then
    echo "[approval-gate-it] 警告：SKIP_DOCKER=1，跳过 Docker 探测（本地排查用，CI 不要用）"
elif ! command -v docker >/dev/null 2>&1; then
    echo "[approval-gate-it] 失败：runner 未提供 docker 命令，集成测试无法执行。" >&2
    echo "[approval-gate-it] 请改用具备 Docker 的 runner，或把该 stage 迁到自建 runner。" >&2
    exit 1
elif ! docker info >/dev/null 2>&1; then
    echo "[approval-gate-it] 失败：docker 命令存在但访问不到 daemon，Testcontainers 起不了容器。" >&2
    exit 1
else
    echo "[approval-gate-it] docker daemon 可用：$(docker version --format '{{.Server.Version}}' 2>/dev/null || echo unknown)"
fi

# ---- 2) 实跑审批域集成测试 ----
# -pl 显式列出 5 个模块：DocumentPublishApprovalPipelineIT 在 document 模块，
# 只靠 -am 间接带入会让「该模块是否参与构建」依赖别人的依赖图，一旦依赖调整就静默漏跑。
# 不加 -o：runner 用默认本地仓库，需要联网拉依赖（与 build-and-test 一致）。
"$MVN" -B -Pintegration-test \
    -pl company-rag-agent,company-rag-rag,company-rag-web,company-rag-workflow,company-rag-document -am \
    -Dtest='ToolApproval*IT,AgentApproval*IT,TenantAgentIsolationIT,JsonGraphWorkflowIT,WorkflowDefinitionDdlIT,DocumentPublishApprovalPipelineIT' \
    -Dsurefire.failIfNoSpecifiedTests=false \
    test
MVN_RC=$?
echo "[approval-gate-it] maven 退出码 = $MVN_RC"

# ---- 3) 独立断言：期望的 IT 类真的执行了且零失败 ----
bash scripts/ci-assert-it-ran.sh "$GATE_IT_CLASSES"
ASSERT_RC=$?
echo "[approval-gate-it] 断言退出码 = $ASSERT_RC"

if [ "$MVN_RC" -ne 0 ] || [ "$ASSERT_RC" -ne 0 ]; then
    echo "[approval-gate-it] 门禁未通过：maven=$MVN_RC 断言=$ASSERT_RC" >&2
    exit 1
fi

echo "[approval-gate-it] 门禁通过：审批域集成测试已实跑且零失败"
exit 0
