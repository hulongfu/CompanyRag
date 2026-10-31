#!/usr/bin/env bash
# check-module-deps.sh —— 模块依赖方向机器校验（替代架构测试）
#
# 背景：工程化规范 iron-rules R1 原本描述为线性链 common→tenant/document→rag→agent→web→bootstrap，
# 与真实 pom 矛盾（rag 依赖 agent，因为 AgentTool / AgentToolRegistry 接口定义在 agent 模块）。
# 文档与代码长期漂移，人工审阅又无法稳定拦住反向依赖，故改为机器校验两条硬约束：
#   ① 内部模块依赖图无环；
#   ② 每个模块的内部依赖必须落在白名单内（白名单按当前 pom 实测结果生成，只紧不松：
#      新增反向边或跨层边一律失败；确需放宽时必须显式改本白名单，改动即评审点）。
#
# 不引入 ArchUnit 等任何新依赖：本仓库一贯离线构建（mvn -o），门禁必须能在无网络时可用。
#
# 用法：
#   scripts/check-module-deps.sh
#   退出码：0 通过；1 存在越界依赖或成环。

set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

PREFIX="company-rag-"

# 白名单：模块名（去前缀） -> 允许依赖的内部模块（去前缀），空格分隔。
# 空串表示不得依赖任何内部模块。
allow_list() {
    case "$1" in
        common)     echo "" ;;
        tenant)     echo "common" ;;
        document)   echo "common tenant" ;;
        workflow)   echo "common tenant" ;;
        agent)      echo "common tenant" ;;
        rag)        echo "agent common document mcp-client tenant" ;;
        mcp)        echo "agent tenant" ;;
        mcp-client) echo "agent mcp" ;;
        web)        echo "agent document rag tenant workflow" ;;
        bootstrap)  echo "mcp mcp-client web" ;;
        *)          echo "__UNKNOWN_MODULE__" ;;
    esac
}

# 解析单个 pom 的内部直接依赖：只认 <dependency> 块内的 artifactId，
# 避免把模块自身坐标、继承的 parent 或 dependencyManagement 版本声明误判为依赖边。
module_deps() {
    local pom="$1"
    awk '
        /<dependency>/             { in_dep = 1 }
        /<\/dependency>/           { in_dep = 0; next }
        in_dep && match($0, /<artifactId>company-rag-[a-z-]+<\/artifactId>/) {
            s = substr($0, RSTART + 12, RLENGTH - 12 - 13)
            sub(/^company-rag-/, "", s)
            print s
        }
    ' "$pom" | sort -u
}

modules=()
for dir in ${PREFIX}*; do
    [ -f "$dir/pom.xml" ] && modules+=("${dir#$PREFIX}")
done

if [ "${#modules[@]}" -eq 0 ]; then
    echo "[deps] 错误：未找到任何 ${PREFIX}* 模块" >&2
    exit 1
fi

# 收集全部边，供环检测复用
EDGES=""
violations=0

for m in "${modules[@]}"; do
    deps="$(module_deps "$PREFIX$m/pom.xml")"
    allowed=" $(allow_list "$m") "
    self="${m}"
    for d in $deps; do
        EDGES+="$m -> $d"$'\n'
        if [ "$d" = "$self" ]; then
            echo "[deps] 越界：$m 依赖自身" >&2
            violations=$((violations + 1))
            continue
        fi
        case "$allowed" in
            *" $d "*) ;;
            *)
                echo "[deps] 越界：$m -> $d 不在白名单（允许：${allowed// /, }）" >&2
                violations=$((violations + 1))
                ;;
        esac
    done
done

# 环检测：对白名单图做 DFS，遇到回边即报环。图很小（10 节点），bash 实现足够。
detect_cycle() {
    local node="$1" path="$2"
    case " $path " in
        *" $node "*)
            echo "[deps] 成环：$path -> $node" >&2
            return 1 ;;
    esac
    local targets
    targets="$(printf '%s\n' "$EDGES" | awk -F' -> ' -v n="$node" '$1 == n { print $2 }')"
    local t
    for t in $targets; do
        detect_cycle "$t" "$path $node" || return 1
    done
    return 0
}

cycle_found=0
for m in "${modules[@]}"; do
    detect_cycle "$m" "" || cycle_found=1
done

echo "[deps] 已校验 ${#modules[@]} 个模块的内部依赖边"

if [ "$violations" -ne 0 ] || [ "$cycle_found" -ne 0 ]; then
    echo "[deps] 失败：越界 $violations 条，环检测 $([ "$cycle_found" -eq 0 ] && echo 通过 || echo 失败)" >&2
    exit 1
fi

echo "[deps] 通过：依赖图无环且全部落在分层白名单内"
exit 0
