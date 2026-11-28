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
# 外部真库口径的取值出口（§44，闭合 §43 警告 1）：
#   run-it.sh 的租户 IT 与 bootstrap 全链路 IT 此前各自手抄一份 -Dtest，新增豁免类时
#   不会自动跟上 —— 该跑它的地方静默漏跑（与 §39/§42 同构，只是换了文件）。现把
#   「外部口径要跑哪些类」也收进本文件：
#       组成员 = 豁免清单条目（按所在模块归组）+ 显式登记的「非 *IT 附加类」
#   附加类是给 *Test 命名的真库测试留的登记位（RlsIsolationTest 就不叫 *IT，
#   IT 发现规则抓不到它，但 run-it.sh 必须跑它）。附加类与豁免同等对待：
#   必须文件存在、已在 git 索引、类级带 @EnabledIfSystemProperty 跳过守卫。
#   刻意**不**并入 check-it-tags.sh 的标签白名单：那份白名单的语义是「无 @Tag 但有跳过
#   守卫」，与这里的「不进 CI 门禁（依赖本门禁不提供的环境）」是交叉而非包含关系
#   （KeywordRetrievalWiringIT / MultiRetrieveIntegrationIT 带 @IntegrationTest，
#   本就不需要标签白名单）。合并会让任何新豁免类自动免掉标签纪律，判别力归零。
#
# 用法：
#   scripts/gate-it-manifest.sh                       # = --check：自检 + 打印清单明细
#   scripts/gate-it-manifest.sh --classes             # 只输出逗号分隔的简单类名（喂 -Dtest 与断言）
#   scripts/gate-it-manifest.sh --modules             # 只输出逗号分隔的模块名（喂 -pl）
#   scripts/gate-it-manifest.sh --external <组名>      # 只输出该外部真库组的逗号分隔类名（喂 run-it.sh）
#   环境变量：GATE_MANIFEST_EXTRA_EXEMPT 不提供任何旁路——豁免只能改本文件（改动即评审点）。
#
# 退出码（与 check-it-tags.sh / ci-assert-it-ran.sh 同构，严格区分「不通过」与「检查失效」）：
#   0 清单有效
#   1 登记纪律违例（未跟踪 IT / 豁免条目缺守卫 / 豁免文件已不存在 /
#     豁免所在模块未登记外部口径组 / 附加类不存在·未入索引·缺守卫·冒充 *IT）
#   2 扫描失效（git 不可用、索引里一个 *IT 都没有、RUN 集为空、外部口径组未知或为空）
#     ——不得当成通过

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR" || exit 2

MODE="check"
EXTERNAL_GROUP=""
case "${1:---check}" in
    --check)   MODE="check" ;;
    --classes) MODE="classes" ;;
    --modules) MODE="modules" ;;
    --external)
        MODE="external"
        EXTERNAL_GROUP="${2:-}"
        if [ -z "$EXTERNAL_GROUP" ]; then
            echo "[gate-manifest] 未知参数: --external 缺少组名（组名见 external_group_of_module）" >&2
            exit 2
        fi
        ;;
    *) echo "[gate-manifest] 未知参数: $1（支持 --check/--classes/--modules/--external <组名>）" >&2; exit 2 ;;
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

# 外部真库口径：模块 → run-it.sh 的组（§44）。
# run-it.sh 的两条 mvn 命令分属不同模块与前提（tenant 只带 -Dit.pg；bootstrap 还带
# -DargLine / -DREDIS_PASSWORD / -DJWT_SECRET），所以必须分组输出，不能给一个扁平清单。
# 豁免条目按「它所在模块」自动归组：新增豁免若落在这里没登记的模块，直接判违例 ——
# 豁免的语义是「交给 run-it.sh 那条口径跑」，没有对应组就等于谁都不跑，正是静默漏跑。
external_group_of_module() {
    case "$1" in
        company-rag-tenant)    echo "tenant" ;;
        company-rag-bootstrap) echo "bootstrap" ;;
        *) echo "" ;;
    esac
}

# 非 *IT 命名的外部口径附加类（§44）：每行「组名<TAB>仓库相对路径」，此处唯一一处登记。
# 为什么需要这一位：IT 发现规则是 '*/src/test/java/*IT.java'，抓不到 *Test 命名的真库测试，
# 而 RlsIsolationTest（直连 5433 验 RLS）必须由 run-it.sh 跑到。登记在这里而不是硬编码进
# run-it.sh：硬编码等于把「新增外部口径类静默漏跑」原样留在 run-it.sh 里，且这类文件
# 享受不到任何机器校验；登记后可与豁免同等核对（存在 / 入索引 / 类级跳过守卫）。
external_extra_classes() {
    printf '%s\t%s\n' \
        tenant company-rag-tenant/src/test/java/com/company/rag/tenant/RlsIsolationTest.java
}

# 类级注解判定：与 check-it-tags.sh 同一实现（只认类声明之前的注解，方法级不算；
# ERE 显式字符类边界，POSIX awk 不支持 \b）。豁免类必须过这一关。
# 第 3 参 = 类声明行的类名正则（§44）：默认只认 *IT，附加类要按登记的具体类名匹配，
# 否则 `class RlsIsolationTest` 匹配不上声明行 → 一路扫到文件末尾 → 把方法级注解当数。
class_level_annotation() {
    local file="$1" pattern="$2" name_pattern="${3:-[A-Za-z0-9_\$]*IT}"
    awk -v pattern="$pattern" -v name_pattern="$name_pattern" '
        BEGIN {
            found = 0; saw_decl = 0
            decl = "^[[:space:]]*(public[[:space:]]+|final[[:space:]]+|abstract[[:space:]]+|sealed[[:space:]]+|strictfp[[:space:]]+)*(class|interface|enum|record)[[:space:]]+" name_pattern "([[:space:]]|\\{|\\()"
        }
        $0 ~ /^[[:space:]]*@/ && match($0, pattern) { found = 1 }
        $0 ~ decl {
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
exempt_files=""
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
        # 豁免 = 「交给 run-it.sh 的外部真库口径跑」。所在模块没有对应组 → 没有任何脚本会跑它。
        grp="$(external_group_of_module "$(cut -d/ -f1 <<< "$f")")"
        if [ -z "$grp" ]; then
            echo "[gate-manifest] 违例：$f 被豁免但其模块没有登记外部真库口径组（external_group_of_module）—— 门禁不跑、run-it.sh 也不会跑，等于彻底静默漏跑" >&2
            violations=$((violations + 1))
            continue
        fi
        exempt_files+="$f"$'\n'
        exempt_lines+="$f  [$grp] ← $reason"$'\n'
        continue
    fi
    run_files+="$f"$'\n'
done <<< "$tracked"

if [ "$violations" -ne 0 ]; then
    echo "[gate-manifest] 失败：$violations 个登记纪律违例 —— 门禁清单不可信，宁可红" >&2
    exit 1
fi

# ---- 4) 外部真库口径（§44）：附加类机器校验 + 组成员推导 ----
# 组内成员 = 该组模块的豁免条目 + 该组登记的附加类，每行一个简单类名（已排序）。
external_group_names() {
    local group="$1" out="" f g cls
    while IFS= read -r f; do
        [ -n "$f" ] || continue
        if [ "$(external_group_of_module "${f%%/*}")" = "$group" ]; then
            out+="${f%.java}"$'\n'
        fi
    done <<< "$exempt_files"
    while IFS=$'\t' read -r g cls; do
        [ -n "$cls" ] || continue
        [ "$g" = "$group" ] && out+="$cls"$'\n'
    done <<< "$extra_entries"
    printf '%s' "$out" | sed '/^$/d' | sed 's|.*/||' | sort
}

external_group_classes() {
    external_group_names "$1" | paste -sd, -
}

# 已知组名 = 有豁免条目的组 ∪ 附加类登记到的组。只有这两处能产生组成员，
# 因此「未知组」与「有名字但没成员的组」在这里是同一件事，都按取值失效处理。
known_groups="$(
    {
        while IFS= read -r f; do
            [ -n "$f" ] || continue
            external_group_of_module "${f%%/*}"
        done <<< "$exempt_files"
        while IFS=$'\t' read -r g _p; do printf '%s\n' "$g"; done < <(external_extra_classes)
    } | grep -v '^$' | sort -u
)"

extra_entries=""
while IFS=$'\t' read -r grp path; do
    [ -n "$grp" ] || continue
    [ -n "$path" ] || continue
    cls="$(basename "$path" .java)"
    if [ ! -f "$path" ]; then
        echo "[gate-manifest] 违例：附加类文件不存在（登记位腐烂，须同步删除条目）：$path" >&2
        violations=$((violations + 1)); continue
    fi
    if ! git ls-files --error-unmatch "$path" >/dev/null 2>&1; then
        echo "[gate-manifest] 违例：附加类 $path 未入 git 索引 —— 外部口径同样只能跑被跟踪的文件" >&2
        violations=$((violations + 1)); continue
    fi
    # 附加类的存在理由就是「IT 发现规则抓不到我」。若它其实叫 *IT，登记在这里会让
    # 同一个类既被门禁 RUN/ASSERT 又被 run-it.sh 跑，且绕过豁免守卫语义 —— 判违例。
    case "$cls" in
        *IT)
            echo "[gate-manifest] 违例：附加类 $path 是 *IT 命名 —— 它会被 IT 发现规则自动纳入，不该登记为附加类" >&2
            violations=$((violations + 1)); continue ;;
    esac
    if [ -z "$(grep -x "$grp" <<< "$known_groups")" ]; then
        echo "[gate-manifest] 违例：附加类 $path 登记到未知组「$grp」（可用组：$(tr '\n' ' ' <<< "$known_groups")）" >&2
        violations=$((violations + 1)); continue
    fi
    if ! class_level_annotation "$path" '@EnabledIfSystemProperty([^A-Za-z0-9_$]|$)' "$cls"; then
        echo "[gate-manifest] 违例：附加类 $path 类级没有 @EnabledIfSystemProperty 跳过守卫 —— 它会被 run-it.sh 之外的入口（默认 mvn test）执行，无守卫就是断构建" >&2
        violations=$((violations + 1)); continue
    fi
    extra_entries+="$grp"$'\t'"$cls"$'\n'
done < <(external_extra_classes)

# 组内简单类名唯一性：同组会拼进同一条 -Dtest，重名等于跑两份、结果只认一份（§43 同构）。
while IFS= read -r g; do
    [ -n "$g" ] || continue
    ext_dup="$(external_group_names "$g" | uniq -d)"
    [ -n "$ext_dup" ] || continue
    while IFS= read -r d; do
        [ -n "$d" ] || continue
        echo "[gate-manifest] 违例：外部口径组「$g」内简单类名 $d 重复 —— 同一条 -Dtest 里会出现两次，跑两份却只能断言一份" >&2
    done <<< "$ext_dup"
    violations=$((violations + 1))
done <<< "$(printf '%s\n' "$known_groups" | grep -v '^$' | sort -u)"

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
    external)
        if [ -z "$(grep -x "$EXTERNAL_GROUP" <<< "$known_groups")" ]; then
            # 组名写错（或调用方自己手抄了一个不存在的组）必须按「取值失效」处理，
            # 绝不能返回空串让调用方以为「这个组没有要跑的类」。
            echo "[gate-manifest] 扫描失效：未知的外部口径组「$EXTERNAL_GROUP」（可用组：$(tr '\n' ' ' <<< "$known_groups")）" >&2
            exit 2
        fi
        ext_classes="$(external_group_classes "$EXTERNAL_GROUP")"
        if [ -z "$ext_classes" ]; then
            echo "[gate-manifest] 扫描失效：外部口径组「$EXTERNAL_GROUP」成员为空 —— 要么登记被清空，要么规则坏了" >&2
            exit 2
        fi
        printf '%s\n' "$ext_classes"
        exit 0
        ;;
esac

echo "[gate-manifest] 门禁成员（$(( $(printf '%s' "$run_files" | grep -c '.') )) 个，RUN≡ASSERT，来自 git 索引 − 豁免清单）："
printf '%s' "$run_files" | sort | sed 's/^/  - /'
echo "[gate-manifest] 豁免（$(printf '%s' "$exempt_lines" | grep -c '.') 个，均有类级跳过守卫，[] 内为外部真库口径组）："
printf '%s' "$exempt_lines" | sed 's/^/  - /'
echo "[gate-manifest] -Dtest  ← $classes"
echo "[gate-manifest] -pl     ← $modules"
for g in $(printf '%s\n' "$known_groups" | grep -v '^$' | sort -u); do
    echo "[gate-manifest] --external $g ← $(external_group_classes "$g")"
done
exit 0
