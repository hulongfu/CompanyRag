#!/usr/bin/env bash
# ================================================
# 指标名自检脚本（设计 §3.4）
#
# 从 prometheus-rules.yml 抽取所有 rag_* 与 agent_approval_* 指标引用，与 /actuator/prometheus
# 输出的 # TYPE 家族名集合比对，凡「规则引用但端点未暴露」→ 打印差异并以非零码退出。
#
# 为什么必须包含 agent_approval_*：promtool check rules 只校验 PromQL 语法与 annotation 模板，
# 对「规则引用的指标名根本不存在」一律 SUCCESS（实测把 agent_approval_pending 改成
# agent_approval_pending_TYPO 仍是 SUCCESS: 11 rules found）。指标名写错是审批告警唯一
# 会静默永久失效的形态，只能靠本脚本对着真实端点兜。
#
# 退出码：
#   0 = 全部规则引用指标均存在
#   2 = 抓取失败（端点不可达 / 需鉴权）
#   3 = 存在未暴露的指标
#
# 用法：scripts/check-alert-metrics.sh [BASE_URL]
#   默认 BASE_URL=http://localhost:9081/actuator/prometheus
# ================================================
set -uo pipefail

BASE_URL="${1:-http://localhost:9081/actuator/prometheus}"
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# 规则文件可用 RULES_FILE 覆盖（供自检/测试注入虚构指标，验证 exit 3 路径）
RULES="${RULES_FILE:-$ROOT_DIR/prometheus-rules.yml}"

command -v curl >/dev/null 2>&1 || { echo "缺少 curl" >&2; exit 2; }

# ---- 1) 抓取指标端点 ----
code=$(curl -s -o /tmp/rag-metrics.txt -w '%{http_code}' "$BASE_URL")
if [ "$code" != "200" ]; then
  echo "[check-alert] 抓取失败：HTTP $code @ $BASE_URL（端点不可达或需鉴权）" >&2
  exit 2
fi

# ---- 2) 从端点提取 # TYPE 家族名 ----
# 形如 "# TYPE rag_llm_duration_seconds summary" -> rag_llm_duration_seconds
grep -E '^# TYPE ' /tmp/rag-metrics.txt | awk '{print $3}' | sort -u > /tmp/rag-exposed-families.txt

# ---- 3) 从规则文件提取 rag_* / agent_approval_* 引用并归并到家族名 ----
# 剥离 _bucket / _count / _sum / _max 后缀（设计 §3.4 名称归一化规则）
# ⚠️ _total 不可剥离：Counter 在端点上暴露的家族名本身以 _total 结尾
# ⚠️ _seconds 也不可剥离：Micrometer Timer 的 Prometheus 家族名保留该后缀
#    （agent.approval.wait.duration → agent_approval_wait_duration_seconds_{sum,count}）
extract_referenced() {
  # 先剔除注释（整行 # 与行内 #），否则规则文件头部注释里列举的指标名会被当成规则引用，
  # 产生"指标缺失"假阳性（实测 prometheus-rules.yml:5 的注释导致 exit 3）。
  sed -E 's/\s#.*$//; /^\s*#/d' "$RULES" \
    | grep -oE '(rag|agent_approval)_[a-zA-Z0-9_]+' \
    | sed -E 's/_bucket$//; s/_count$//; s/_sum$//; s/_max$//' \
    | sort -u
}
extract_referenced > /tmp/rag-referenced.txt

# ---- 4) 求差集：规则引用但端点未暴露 ----
missing=$(comm -23 /tmp/rag-referenced.txt /tmp/rag-exposed-families.txt)
if [ -n "$missing" ]; then
  echo "[check-alert] 规则引用了但端点未暴露的指标家族：" >&2
  echo "$missing" | sed 's/^/  - /' >&2
  exit 3
fi

echo "[check-alert] 通过：所有规则引用的指标家族均已在 $BASE_URL 暴露"
exit 0
