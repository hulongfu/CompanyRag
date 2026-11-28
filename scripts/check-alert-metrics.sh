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
# 第 5 步（§48）再补一层：规则里的**标签选择器**也要在端点上有样本。
# 上一代只比对家族名，把 decision="timeout" 写成 decision="approve" 时家族名仍对，
# 脚本给绿灯，而该表达式在真端点上匹配不到任何序列 ⇒ increase() 恒空 ⇒ 告警永不触发。
# 这也是 promtool 查不出来的形态（它只看语法），实测见计划 §47.5 / §48。
# 只校验等值匹配 =；!= / =~ / !~ 无法用「该值是否存在」判定，跳过并在汇总里计数。
#
# 退出码：
#   0 = 全部规则引用指标均存在，且标签选择器均有匹配序列
#   2 = 抓取失败（端点不可达 / 需鉴权）
#   3 = 存在未暴露的指标家族
#   4 = 家族已暴露，但标签选择器在端点上匹配不到任何样本
#   5 = 无法判定（规则文件不可读 / 一个引用名都没抽到）—— 与 2 同理，不给绿灯
#
# 用法：scripts/check-alert-metrics.sh [BASE_URL] [--rules PATH]
#   默认 BASE_URL=http://localhost:9081/actuator/prometheus
#   --rules PATH  指定规则文件，优先级 --rules > RULES_FILE > 仓库根 prometheus-rules.yml
#                 两条路径都给，是为了让「临时自检」不必污染环境变量
#                 （RULES_FILE 一旦 export 会串到后续所有调用）。
#   未知参数 → exit 5（无法判定），绝不当成 BASE_URL 吞掉。
# ================================================
set -uo pipefail

usage() {
  cat <<'EOF'
用法：check-alert-metrics.sh [BASE_URL] [--rules PATH]

  BASE_URL        指标端点，默认 http://localhost:9081/actuator/prometheus
  --rules PATH    规则文件，优先级 --rules > 环境变量 RULES_FILE > 仓库根 prometheus-rules.yml
  -h, --help      打印本帮助

退出码：0 通过 / 2 抓取失败 / 3 指标家族缺失 / 4 标签选择器无样本 / 5 无法判定
EOF
}

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

BASE_URL=""
RULES_ARG=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --rules)
      if [ "$#" -lt 2 ] || [ -z "$2" ]; then
        echo "[check-alert] --rules 缺少路径参数（无法判定）" >&2
        exit 5
      fi
      RULES_ARG="$2"
      shift 2
      ;;
    --rules=*)
      RULES_ARG="${1#*=}"
      if [ -z "$RULES_ARG" ]; then
        echo "[check-alert] --rules= 后面是空路径（无法判定）" >&2
        exit 5
      fi
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      echo "[check-alert] 未知参数：$1（无法判定，拒绝给出绿灯）" >&2
      usage >&2
      exit 5
      ;;
    *)
      if [ -n "$BASE_URL" ]; then
        echo "[check-alert] 多余的位置参数：$1（只接受一个 BASE_URL）" >&2
        exit 5
      fi
      BASE_URL="$1"
      shift
      ;;
  esac
done

BASE_URL="${BASE_URL:-http://localhost:9081/actuator/prometheus}"
# 规则文件优先级：--rules > RULES_FILE > 仓库默认（供自检/测试注入虚构指标，验证 exit 3 路径）
RULES="${RULES_ARG:-${RULES_FILE:-$ROOT_DIR/prometheus-rules.yml}}"

command -v curl >/dev/null 2>&1 || { echo "缺少 curl" >&2; exit 2; }

# 中间文件放私有临时目录并随进程销毁：固定 /tmp/rag-*.txt 会被并发运行的两个实例
# 互相覆盖（一次干净一次脏，结论随机），也会与上一轮残留混用（旧内容冒充本轮结果）。
TMP_DIR="$(mktemp -d)" || { echo "[check-alert] 无法创建临时目录（无法判定）" >&2; exit 5; }
trap 'rm -rf "$TMP_DIR"' EXIT INT TERM

# ---- 1) 抓取指标端点 ----
code=$(curl -s -o "$TMP_DIR/metrics.txt" -w '%{http_code}' "$BASE_URL")
if [ "$code" != "200" ]; then
  echo "[check-alert] 抓取失败：HTTP $code @ $BASE_URL（端点不可达或需鉴权）" >&2
  exit 2
fi

# ---- 2) 从端点提取 # TYPE 家族名 ----
# 形如 "# TYPE rag_llm_duration_seconds summary" -> rag_llm_duration_seconds
grep -E '^# TYPE ' "$TMP_DIR/metrics.txt" | awk '{print $3}' | sort -u > "$TMP_DIR/exposed-families.txt"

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
# 规则文件读不到时必须红：否则 sed 只打一行 stderr、引用集为空、差集恒空 → 静默 exit 0，
# 等于门禁整个失效（实测 RULES_FILE 指向不存在的文件，旧版仍给绿灯）。
if [ ! -r "$RULES" ]; then
  echo "[check-alert] 规则文件不可读：$RULES（无法判定，拒绝给出绿灯）" >&2
  exit 5
fi

extract_referenced > "$TMP_DIR/referenced.txt"

# 一个引用名都没抽到 = 扫描失效（规则文件被清空、前缀整体改名、或 RULES_FILE 指错文件），
# 与「全部通过」是两件事，绝不能混在 exit 0 里。
if [ ! -s "$TMP_DIR/referenced.txt" ]; then
  echo "[check-alert] 规则文件 $RULES 里没抽到任何 rag_*/agent_approval_* 引用（扫描失效，无法判定）" >&2
  exit 5
fi

# ---- 4) 求差集：规则引用但端点未暴露 ----
missing=$(comm -23 "$TMP_DIR/referenced.txt" "$TMP_DIR/exposed-families.txt")
if [ -n "$missing" ]; then
  echo "[check-alert] 规则引用了但端点未暴露的指标家族：" >&2
  echo "$missing" | sed 's/^/  - /' >&2
  exit 3
fi

# ---- 5) 标签选择器对账 ----
# 抽出规则里 metric{label="value"} 形式的选择器，逐个确认端点上存在**同时满足这些标签**的样本。
# 判据用「带哨兵的精确子串」：把样本标签集存成 ,a="1",b="2",，再查 ,label="value", 是否命中，
# 这样既与标签顺序无关，也不会把 decision="tim" 误判成命中 decision="timeout"。
# 家族名允许命中 name 或 name_{bucket,count,sum,max}，与第 3 步的归一化口径对称，
# 否则规则里写 Timer 家族名（端点只有 _sum/_count）会误报。
grep -E '^(rag|agent_approval)[a-zA-Z0-9_]*\{' "$TMP_DIR/metrics.txt" > "$TMP_DIR/samples.txt" || true
sed -E 's/\s#.*$//; /^\s*#/d' "$RULES" \
  | grep -oE '(rag|agent_approval)[a-zA-Z0-9_]*\{[^}]*\}' \
  | sort -u > "$TMP_DIR/selectors.txt" || true

awk '
NR == FNR {
  ob = index($0, "{"); cb = index($0, "}")
  if (ob == 0 || cb == 0) next
  n_samp++
  s_name[n_samp]  = substr($0, 1, ob - 1)
  lab = substr($0, ob + 1, cb - ob - 1)
  gsub(/[ \t]/, "", lab)
  s_lab[n_samp]   = "," lab ","
  next
}
{
  sel = $0
  ob = index(sel, "{"); cb = index(sel, "}")
  mname = substr(sel, 1, ob - 1)
  body  = substr(sel, ob + 1, cb - ob - 1)
  gsub(/[ \t]/, "", body)
  # 非等值匹配（!= / =~ / !~）无法用「该值是否存在」判定，跳过并计数，不猜
  if (body ~ /!=|=~|!~/) { n_skip++; print "SKIP\t" sel; next }
  n = split(body, kv, ",")
  wellformed = 1
  for (i = 1; i <= n; i++) if (kv[i] !~ /^[a-zA-Z_][a-zA-Z0-9_]*="[^"]*"$/) { wellformed = 0; break }
  if (!wellformed) { n_skip++; print "SKIP\t" sel; next }
  n_check++
  found = 0
  for (c = 1; c <= n_samp && !found; c++) {
    if (s_name[c] != mname && s_name[c] != mname "_bucket" && s_name[c] != mname "_count" \
        && s_name[c] != mname "_sum"   && s_name[c] != mname "_max") continue
    hit = 1
    for (i = 1; i <= n; i++) if (index(s_lab[c], "," kv[i] ",") == 0) { hit = 0; break }
    if (hit) found = 1
  }
  if (!found) print "MISS\t" sel
}
END { printf "STAT\t%d\t%d\t%d\n", n_check + 0, n_skip + 0, n_samp + 0 }
' "$TMP_DIR/samples.txt" "$TMP_DIR/selectors.txt" > "$TMP_DIR/label-result.txt"

label_missing=$(awk -F'\t' '$1 == "MISS" { print $2 }' "$TMP_DIR/label-result.txt")
label_stats=$(awk -F'\t' '$1 == "STAT" { print $2 " 个已校验 / " $3 " 个跳过（非等值匹配）" }' "$TMP_DIR/label-result.txt")

if [ -n "$label_missing" ]; then
  echo "[check-alert] 规则里的标签选择器在端点上匹配不到任何样本（家族名可能对，但标签值/名写错 ⇒ 表达式恒空 ⇒ 告警永不触发）：" >&2
  echo "$label_missing" | sed 's/^/  - /' >&2
  echo "[check-alert] 本次共 $label_stats" >&2
  exit 4
fi

echo "[check-alert] 通过：所有规则引用的指标家族均已在 $BASE_URL 暴露（标签选择器：$label_stats）"
exit 0
