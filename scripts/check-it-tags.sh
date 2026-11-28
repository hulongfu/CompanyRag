#!/usr/bin/env bash
# check-it-tags.sh —— *IT 集成测试标签静态自检（P-4 技术兜底）
#
# 背景：根 pom 的 surefire includes 显式包含 **/*IT.java（历史上不含，导致全部 *IT
# 「只编译、从未执行」，掩盖过中断节点解析错位、DDL 表名折叠等真实缺陷），同时默认
# excludedGroups=integration-test 把它们排除在默认 mvn test 之外，靠
# -Pintegration-test（excludedGroups=none）放开。
#
# 由此产生一条隐式约束：**任何新增/重命名的 *IT.java 必须打 @Tag("integration-test")
# 或 @IntegrationTest**，否则它会进默认 mvn test 并尝试起 Testcontainers / 连真库，
# 破坏面是「全仓库默认构建」而不限于它自己的模块。该约束此前只写在 pom 注释里，
# 靠人工遵守、机器不校验（P-4 登记的正是这一点），且本仓库无 CODEOWNERS、无 CI，
# 连「谁评审过」都不留痕迹。本脚本把这条纪律变成机器校验。
#
# 不引入 ArchUnit/JUnit 等任何新依赖：与 check-module-deps.sh、check-alert-metrics.sh
# 同构，纯本地、离线可用、带真实退出码。
#
# 例外机制（不是橡皮图章）：白名单内的文件改为强制校验「跳过守卫」
# @EnabledIfSystemProperty —— 它走的是「默认执行但无外部依赖时整类跳过」的另一套范式
# （见 deploy-log #27 的取舍：给这类文件补 tag 只会新增「静默跑 0 个」陷阱面）。
# 白名单同时校验文件存在性，防止文件删除/改名后白名单腐烂。
#
# 用法：
#   scripts/check-it-tags.sh
#   IT_SCAN_ROOT=<目录> scripts/check-it-tags.sh   # 覆盖扫描根（用于注入违例样本、验证红路灯）
#   退出码：0 全部合规；1 存在违例；2 扫描前置失败（找不到待检文件 = 扫描本身失效）

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SCAN_ROOT="${IT_SCAN_ROOT:-$ROOT_DIR}"

if [ ! -d "$SCAN_ROOT" ]; then
    echo "[it-tag] 错误：扫描根不存在 $SCAN_ROOT" >&2
    exit 2
fi

# 白名单（唯一一处定义，§44）：每行「仓库相对路径<TAB>必须出现的跳过守卫（ERE，
# 用 [(] 表示字面左括号，避免 awk -v 处理反斜杠）」。守卫文本同时是提示里的注解名
# （由 allowlist_guard_label 截取），因此新增条目只需在这里加一行 —— 以前 guard、
# label、腐烂检查三处各抄一遍同一路径，改一处漏两处就让白名单自己失真。
#
# 语义边界（刻意与 gate-it-manifest.sh 的豁免清单分开，不要合并）：
#   本白名单 = 「没有 @Tag/@IntegrationTest，但类级有跳过守卫，故放行标签纪律」；
#   manifest 豁免 = 「不进 CI 门禁，因为依赖本门禁不提供的环境」。
# 两者是交叉而非包含：KeywordRetrievalWiringIT / MultiRetrieveIntegrationIT 在 manifest
# 里被豁免，但都带 @IntegrationTest，本就不需要出现在这里。若从豁免清单派生本白名单，
# 任何新豁免类都会自动免掉标签纪律，本脚本的判别力归零。
allowlist_entries() {
    printf '%s\t%s\n' \
        company-rag-tenant/src/test/java/com/company/rag/tenant/AuditLogTenantIsolationIT.java \
        '@EnabledIfSystemProperty([^A-Za-z0-9_$]|$)'
}

allowlist_guard() {
    local entry path
    while IFS= read -r entry; do
        [ -n "$entry" ] || continue
        path="${entry%%$'\t'*}"
        [ "$path" = "$1" ] || continue
        printf '%s\n' "${entry#"$path"$'\t'}"
        return 0
    done < <(allowlist_entries)
    echo ""
}

# 从守卫 ERE 里截注解名用于人读提示：去掉前导 @ 后取到第一个非标识符字符为止。
allowlist_guard_label() {
    local guard
    guard="$(allowlist_guard "$1")"
    [ -n "$guard" ] || { echo ""; return 0; }
    guard="${guard#@}"
    printf '@%s\n' "${guard%%[^A-Za-z0-9_$]*}"
}

# 只认「类声明之前」的注解。四个易错点，均已在样本上验证过：
#   ① POSIX awk 不支持 \b，类名边界必须用字符类显式写（用 \b 会让类声明行永不匹配，
#      于是扫到文件末尾、把方法级注解也算数）；
#   ② awk 的 exit 会跳到 END，退出码由 END 决定，故状态判定统一放在 END；
#      写成 exit found 会把退出码写反（found=1 → 退出码 1 → shell 判为「未命中」）；
#   ③ 方法级注解不计入：方法级 tag 挡不住整类被默认构建执行；
#   ④ 用 ERE 而非 index 子串匹配：子串会让 @IntegrationTestFoo 这类无关注解被当成合规。
# 注释行以 // 或 * 开头，天然被 /^[[:space:]]*@/ 排除。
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

files="$(find "$SCAN_ROOT" -type f -path '*/src/test/java/*' -name '*IT.java' \
            -not -path '*/target/*' | sort)"

if [ -z "$files" ]; then
    # 一个 *IT 都扫不到，几乎只可能是扫描规则坏了（或该根不是本仓库）。
    # 静默返回成功等于把本脚本自己变成 P-4 要防的那种「假绿门禁」。
    echo "[it-tag] 错误：在 $SCAN_ROOT 下未找到任何 *IT.java，扫描规则可能失效" >&2
    exit 2
fi

count=0
violations=0
while IFS= read -r file; do
    [ -n "$file" ] || continue
    count=$((count + 1))
    rel="${file#"$ROOT_DIR"/}"

    if class_level_annotation "$file" '@Tag[[:space:]]*[(][[:space:]]*"integration-test"' \
        || class_level_annotation "$file" '@IntegrationTest([^A-Za-z0-9_$]|$)'; then
        continue
    fi

    guard="$(allowlist_guard "$rel")"
    if [ -n "$guard" ]; then
        if class_level_annotation "$file" "$guard"; then
            echo "[it-tag] 白名单：$rel 无 tag，按白名单要求已带 $(allowlist_guard_label "$rel") 跳过守卫"
            continue
        fi
        echo "[it-tag] 违例：$rel 既无集成测试标签，白名单要求的 $(allowlist_guard_label "$rel") 也不存在" >&2
        violations=$((violations + 1))
        continue
    fi

    echo "[it-tag] 违例：$rel 缺少类级 @Tag(\"integration-test\") 或 @IntegrationTest" >&2
    echo "         后果：默认 mvn test 会执行它，起 Testcontainers / 连真库 → 全仓库默认构建断掉" >&2
    echo "         处置：二选一 —— ① 补类级 @Tag(\"integration-test\")；② 走无外部依赖 + 跳过守卫范式并登记白名单理由" >&2
    violations=$((violations + 1))
done <<< "$files"

# 白名单腐烂检查：仅在扫描真实仓库根时做（IT_SCAN_ROOT 指向样本目录时不适用）。
# 条目直接来自 allowlist_entries，不再另抄一遍路径（§44）。
if [ "$SCAN_ROOT" = "$ROOT_DIR" ]; then
    while IFS= read -r entry; do
        [ -n "$entry" ] || continue
        stale="${entry%%$'\t'*}"
        if [ ! -f "$ROOT_DIR/$stale" ]; then
            echo "[it-tag] 违例：白名单条目已不存在，须同步清理白名单：$stale" >&2
            violations=$((violations + 1))
        fi
    done < <(allowlist_entries)
fi

echo "[it-tag] 已校验 $count 个 *IT.java"

if [ "$violations" -ne 0 ]; then
    echo "[it-tag] 失败：$violations 个文件不符合集成测试标签纪律" >&2
    exit 1
fi

echo "[it-tag] 通过：全部 *IT.java 均带集成测试标签或已登记的跳过守卫"
exit 0
