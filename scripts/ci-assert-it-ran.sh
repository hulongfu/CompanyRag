#!/usr/bin/env bash
# ci-assert-it-ran.sh —— 断言「指定的集成测试类真的跑了」
#
# 为什么需要它：灰度前门禁命令用的是 -Dtest='ToolApproval*IT,...' 加上
# -Dsurefire.failIfNoSpecifiedTests=false。后者是必需的（-am 带进来的模块里没有
# 匹配类，不关掉 surefire 会直接断构建），但它同时把「一个测试都没匹配到」也变成了
# 成功 —— 类被改名、被移包、或被标签整类排除，CI 都会报绿。run-it.sh 的注释里
# 就记着同一件事曾造成「静默假绿」。
#
# 所以门禁 job 必须独立于 maven 退出码，再核一遍 surefire 报告：
# 期望的每个 IT 类都要有报告、Tests run 大于 0、Failures 与 Errors 均为 0。
#
# 报告名与期望类名的比对必须是**类名精确相等**（§43，闭合 §42 残留）：
# surefire 的汇总报告名是 FQCN（com.company.rag.agent.approve.FooIT.txt），
# 早先实现用 `*"$cls".txt` 后缀匹配，于是期望 FooIT 时，AgentFooIT 的报告
# 会被当成 FooIT 的报告判绿（实测 SUFFIX_RC=0）。现改为「去掉 .txt 后取最后一段
# 与期望类名逐字相等」——既兼容 FQCN 与简单名两种报告命名，又不允许后缀冒充。
#
# 用法：
#   scripts/ci-assert-it-ran.sh <简单类名>[,<简单类名>...]
#   例：scripts/ci-assert-it-ran.sh ToolApprovalConcurrencyIT,JsonGraphWorkflowIT
#   环境变量 IT_REPORT_ROOT 可指定报告根目录（默认仓库根），供自检重定向。
#
# 退出码（与 check-it-tags.sh 同构，严格区分「不通过」与「检查本身失效」）：
#   0 全部期望类均已执行且零失败
#   1 存在未执行 / 零用例 / 有失败的类
#   2 扫描失效（报告根不存在，或一份 surefire 报告都没找到）——不得当成通过

set -uo pipefail

EXPECTED_RAW="${1:-}"
if [ -z "$EXPECTED_RAW" ]; then
    echo "[ci-it] 用法: $0 <IT类名[,类名...]>" >&2
    exit 2
fi

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
REPORT_ROOT="${IT_REPORT_ROOT:-$ROOT_DIR}"

if [ ! -d "$REPORT_ROOT" ]; then
    echo "[ci-it] 扫描失效：报告根不存在 $REPORT_ROOT" >&2
    exit 2
fi

# 收集 surefire 文本报告（*.txt 汇总报告，非 xml，避免依赖 XML 解析）。
mapfile -t REPORTS < <(find "$REPORT_ROOT" -type f -path "*/surefire-reports/*.txt" 2>/dev/null | sort)
if [ "${#REPORTS[@]}" -eq 0 ]; then
    echo "[ci-it] 扫描失效：$REPORT_ROOT 下没有任何 surefire 报告。" >&2
    echo "[ci-it] 可能是测试阶段根本没执行，或报告目录被清理——绝不能当成通过。" >&2
    exit 2
fi

fail=0
IFS=',' read -r -a EXPECTED <<< "$EXPECTED_RAW"

for cls in "${EXPECTED[@]}"; do
    cls="$(printf '%s' "$cls" | tr -d '[:space:]')"
    [ -z "$cls" ] && continue

    hit=""
    for r in "${REPORTS[@]}"; do
        # 报告名去掉 .txt 后取最后一段：FQCN 报告 …approve.FooIT.txt → FooIT，
        # 简单名报告 FooIT.txt → FooIT。与期望类名逐字相等才算命中，
        # 杜绝 AgentFooIT 的报告冒充 FooIT（§43）。
        rep_simple="${r##*/}"
        rep_simple="${rep_simple%.txt}"
        rep_simple="${rep_simple##*.}"
        if [ "$rep_simple" = "$cls" ]; then
            hit="$r"
            break
        fi
    done

    if [ -z "$hit" ]; then
        echo "[ci-it] 未通过：$cls 没有 surefire 报告 —— 该类未被执行（改名/移包/被标签排除？）" >&2
        fail=1
        continue
    fi

    # surefire 汇总行形如：
    #   Tests run: 8, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 1.23 s
    # 取最后一条汇总行（同一份报告里可能出现多条）。
    summary="$(grep -E 'Tests run:' "$hit" | tail -1)"
    if [ -z "$summary" ]; then
        echo "[ci-it] 未通过：$cls 报告里找不到 Tests run 汇总行：$hit" >&2
        fail=1
        continue
    fi

    run="$(printf '%s' "$summary" | sed -n 's/.*Tests run:[[:space:]]*\([0-9]*\).*/\1/p')"
    failures="$(printf '%s' "$summary" | sed -n 's/.*Failures:[[:space:]]*\([0-9]*\).*/\1/p')"
    errors="$(printf '%s' "$summary" | sed -n 's/.*Errors:[[:space:]]*\([0-9]*\).*/\1/p')"

    if [ -z "$run" ] || [ -z "$failures" ] || [ -z "$errors" ]; then
        echo "[ci-it] 未通过：$cls 汇总行无法解析：$summary" >&2
        fail=1
        continue
    fi
    if [ "$run" -eq 0 ]; then
        echo "[ci-it] 未通过：$cls 有报告但 Tests run=0 —— 整类被跳过，等于没测" >&2
        fail=1
        continue
    fi
    if [ "$failures" -ne 0 ] || [ "$errors" -ne 0 ]; then
        echo "[ci-it] 未通过：$cls Tests run=$run Failures=$failures Errors=$errors" >&2
        fail=1
        continue
    fi

    echo "[ci-it] 通过：$cls Tests run=$run Failures=0 Errors=0"
done

if [ "$fail" -ne 0 ]; then
    echo "[ci-it] 断言失败：存在未真正执行或未通过的集成测试类" >&2
    exit 1
fi

echo "[ci-it] 全部断言通过：${#EXPECTED[@]} 个期望 IT 类均已执行且零失败"
exit 0
