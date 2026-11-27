#!/usr/bin/env bash
# gate-it-manifest.sh —— 审批域 IT 门禁的**单一数据源**（§42，闭合 §35 警告 1）
#
# 背景：门禁的「实跑哪些 IT」（-Dtest）与「断言哪些 IT 真跑了」（ci-assert-it-ran.sh 入参）
# 此前是 ci-approval-gate-it.sh 里靠人同步的两份清单，且 -Dtest 用 glob ——
# 新增 *IT 若不匹配任何模式，既不会被跑也不会被断言，**静默绿**（§39 真实踩到：
# WorkflowInfraIntegrationIT 不在任何清单，缺 idempotency_key 列仍可能一路绿）。
#
# 本脚本把两份清单折叠成一份推导规则：
#     门禁成员 = git 索引里的全部 *IT.java − 显式豁免清单
# -Dtest（精确类名，杜绝 glob 漏跑）、-pl（模块集）、断言入参三者都从这里派生，
# 构造上保证「实跑集合 ≡ 断言集合」，不再存在第二份人工清单。
#
# 核心不变量：**新增 *IT 若既未登记豁免、又没跑过，门禁必须红**。实现路径：
#   1) 发现以 git 索引为准 → 新 IT 提交即自动进门禁（RUN + ASSERT 同时多一条）；
#      没跑过 → ci-assert-it-ran.sh 报「无报告」exit 1。
#   2) 磁盘有但未入索引（忘 git add）→ 「未跟踪 IT」违例 exit 1，防本地静默漏跑。
#   3) 豁免清单不是橡皮图章：每条必须带理由 + 文件级类上确有
#      @EnabledIfSystemProperty 跳过守卫（机器校验），且文件存在（防豁免清单腐烂）。
#
# 豁免判据（不是「懒得跑」，而是「本门禁环境刻意不提供其依赖」）：
#   门禁 = Testcontainers 自带容器 + 零密钥；豁免类依赖外部 5433 PG / -Dit.pg=true /
#   外网 embedding key，属 run-it.sh 那条口径，混进来只会新增「静默跑 0 个」陷阱面。
#
# 用法：
#   scripts/gate-it-manifest.sh              # = --check：自检 + 打印清单明细
#   scripts/gate-it-manifest.sh --classes    # 只输出逗号分隔的简单类名（喂 -Dtest 与断言）
#   scripts/gate-it-manifest.sh --modules    # 只输出逗号分隔的模块名（喂 -pl）
#   环境变量：GATE_MANIFEST_EXTRA_EXEMPT 不提供任何旁路——豁免只能改本文件（改动即评审点）。
#
# 退出码（与 check-it-tags.sh / ci-assert-it-ran.sh 同构，严格区分「不通过」与「检查失效」）：
#   0 清单有效
#   1 登记纪律违例（未跟踪 IT / 豁免条目缺守卫 / 豁免文件已不存在）
#   2 扫描失效（git 不可用、索引里一个 *IT 都没有、RUN 集为空）——不得当成通过

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR" || exit 2

MODE="check"
case "${1:---check}" in
    --check)   MODE="check" ;;
    --classes) MODE="classes" ;;
    --modules) MODE="modules" ;;
    *) echo "[gate-manifest] 未知参数: $1（支持 --check/--classes/--modules）" >&2; exit 2 ;;
esac

# ---- 豁免清单（唯一一处，新增条目必须同时给出理由与守卫，git diff 即评审记录）----
# 键 = git 索引相对路径；值 = 豁免理由（空 = 不豁免）。
exempt_reason() {
    case "$1" in
        company-rag-tenant/src/test/java/com/company/rag/tenant/AuditLogTenantIsolationIT.java)
            echo "依赖外部 5433 PG + -Dit.pg=true（run-it.sh 口径），门禁的 Testcontainers 容器满足不了它" ;;
        company-rag-bootstrap/src/test/java/com/company/rag/bootstrap/KeywordRetrievalWiringIT.java)
            echo "依赖 -Dit.pg=true 真库 + 外网 embedding key（run-it.sh --all 口径），与门禁零密钥前提冲突" ;;
        company-rag-bootstrap/src/test/java/com/company/rag/bootstrap/MultiRetrieveIntegrationIT.java)
            echo "依赖 -Dit.pg=true + 外网 embedding key（run-it.sh --all 口径），与门禁零密钥前提冲突" ;;
        *) echo "" ;;
    esac
}

# 类级注解判定：与 check-it-tags.sh 同一实现（只认类声明之前的注解，方法级不算；
# ERE 显式字符类边界，POSIX awk 不支持 \b）。豁免类必须过这一关。
class_level_annotation() {
    local file="$1" pattern="$2"
    awk -v pattern="$pattern" '
        BEGIN { found = 0; saw_decl = 0 }
        $0 ~ /^[[:space:]]*@/ && match($0, pattern) { found = 1 }
        /^[[:space:]]*(public[[:space:]]+|final[[:space:]]+|abstract[[:space:]]+|sealed[[:space:]]+|strictfp[[:space:]]+)*(class|interface|enum|record)[[:space:]]+[A-Za-z0-9_$]*IT([[:space:]]|\{|\()/ {
            saw_decl = 1
            exit
        }
        END { if (found && saw_decl) exit 0; exit 1 }
    ' "$file"
}

# ---- 1) 发现：以 git 索引为准 ----
# 为什么用 git ls-files 而不是 find：CI checkout 里只有被跟踪文件，以索引为准意味着
# 「本地看到的就是 CI 会跑的」；磁盘上未提交的新 IT 走第 2 步的未跟踪交叉核对单独拦。
if ! tracked="$(git ls-files -- '*/src/test/java/*IT.java' 2>/dev/null)"; then
    echo "[gate-manifest] 扫描失效：git ls-files 执行失败，无法建立门禁清单" >&2
    exit 2
fi
if [ -z "$tracked" ]; then
    # 一个 *IT 都扫不到，几乎只可能是发现规则坏了（或不在本仓库）。
    # 静默返回成功等于把本脚本变成它自己要防的「假绿门禁」。
    echo "[gate-manifest] 扫描失效：git 索引里没有任何 *IT.java，发现规则可能失效" >&2
    exit 2
fi

violations=0

# ---- 2) 未跟踪交叉核对：磁盘有、索引没有 = 忘 git add 的新 IT ----
# 不拦这一条的话，「新 IT 只活在本地工作区」会让本地预检与 CI 看到两套成员，
# 且开发者本地跑门禁时它也不在清单里——正是本脚本要消灭的静默漏跑换了个入口。
disk_files="$(find . -type f -path '*/src/test/java/*' -name '*IT.java' -not -path '*/target/*' \
              | sed 's|^\./||' | sort)"
untracked="$(comm -13 <(printf '%s\n' "$tracked" | sort) <(printf '%s\n' "$disk_files"))"
if [ -n "$untracked" ]; then
    while IFS= read -r u; do
        [ -n "$u" ] || continue
        echo "[gate-manifest] 违例：$u 存在于工作区但未入 git 索引 —— 新 IT 必须提交后才受门禁保护，未提交本身就要拦红" >&2
        violations=$((violations + 1))
    done <<< "$untracked"
fi

# ---- 3) 分组：门禁成员 / 豁免 ----
run_files=""
exempt_lines=""
while IFS= read -r f; do
    [ -n "$f" ] || continue
    reason="$(exempt_reason "$f")"
    if [ -n "$reason" ]; then
        if [ ! -f "$f" ]; then
            echo "[gate-manifest] 违例：豁免条目对应的文件已不存在（豁免清单腐烂，须同步删除条目）：$f" >&2
            violations=$((violations + 1))
            continue
        fi
        if ! class_level_annotation "$f" '@EnabledIfSystemProperty([^A-Za-z0-9_$]|$)'; then
            echo "[gate-manifest] 违例：$f 被豁免但类级没有 @EnabledIfSystemProperty 跳过守卫 —— 豁免的前提是它在任何构建里都会自跳过，而不是被人跳过" >&2
            violations=$((violations + 1))
            continue
        fi
        exempt_lines+="$f  ← $reason"$'\n'
        continue
    fi
    run_files+="$f"$'\n'
done <<< "$tracked"

if [ "$violations" -ne 0 ]; then
    echo "[gate-manifest] 失败：$violations 个登记纪律违例 —— 门禁清单不可信，宁可红" >&2
    exit 1
fi

# RUN 集为空同样按扫描失效处理：门禁成员被整体清空只可能是规则坏了，不是「没有要跑的」。
if [ -z "$run_files" ]; then
    echo "[gate-manifest] 扫描失效：豁免之后门禁成员为空 —— 要么规则坏了，要么有人在清空门禁" >&2
    exit 2
fi

classes="$(printf '%s' "$run_files" | while IFS= read -r f; do basename "$f" .java; done | sort | paste -sd, -)"

# ---- 简单类名唯一性（§43）----
# -Dtest 与 ci-assert-it-ran.sh 的入参都只带简单类名（不带包名）。若两个模块各有一个
# 同名 *IT，-Dtest 会跑两个类，而断言按类名只能认到一份报告 —— 等于「跑了两份、只断言
# 一份」，其中一份失败也可能被另一份的绿报告盖住（ci-assert-it-ran.sh 取第一个命中）。
# 这类重名没有正当用途，一律判违例，逼开发者改类名而不是让门禁静默失准。
dups="$(printf '%s' "$run_files" | while IFS= read -r f; do basename "$f" .java; done | sort | uniq -d)"
if [ -n "$dups" ]; then
    while IFS= read -r d; do
        [ -n "$d" ] || continue
        echo "[gate-manifest] 违例：简单类名 $d 在多个模块重复 —— -Dtest 与断言只带简单类名，重名会让断言只认到其中一份报告" >&2
        printf '%s' "$run_files" | grep "/$d.java$" | sed 's/^/[gate-manifest]   /' >&2
    done <<< "$dups"
    echo "[gate-manifest] 失败：简单类名重复 —— 门禁清单不可信，宁可红" >&2
    exit 1
fi

modules="$(printf '%s' "$run_files" | cut -d/ -f1 | sort -u | paste -sd, -)"

case "$MODE" in
    classes) printf '%s\n' "$classes"; exit 0 ;;
    modules) printf '%s\n' "$modules"; exit 0 ;;
esac

echo "[gate-manifest] 门禁成员（$(( $(printf '%s' "$run_files" | grep -c '.') )) 个，RUN≡ASSERT，来自 git 索引 − 豁免清单）："
printf '%s' "$run_files" | sort | sed 's/^/  - /'
echo "[gate-manifest] 豁免（$(printf '%s' "$exempt_lines" | grep -c '.') 个，均有类级跳过守卫）："
printf '%s' "$exempt_lines" | sed 's/^/  - /'
echo "[gate-manifest] -Dtest  ← $classes"
echo "[gate-manifest] -pl     ← $modules"
exit 0
