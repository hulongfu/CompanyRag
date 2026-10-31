#!/usr/bin/env bash
# preflight.sh —— 部署前必填项预检脚本
#
# 设计 §1.2：必需 key 列表从模板（.env.example）解析，脚本不硬编码清单。
#   模板中 key 上方标注 "# preflight:required" 的行即声明该 key 为必填。
# 占位符判定规则（与 Java ProductionConfigValidator 逐字一致，务必保持一致）：
#   - startswith: sk-your-
#   - contains: your- / your_ / < / default_
#   判定顺序：先 startswith 再 contains；空值 / 全空白视为占位符。
#
# 安全铁律 R9：本脚本禁止打印任何变量值（值一律省略展示）。
#
# 用法：
#   scripts/preflight.sh [ENV_FILE]
#     ENV_FILE 默认 .env；模板默认 .env.example，可用环境变量 PREFLIGHT_TEMPLATE 覆盖。
#   退出码：0 全部通过；1 存在失败 / env 或模板缺失。

set -uo pipefail

ENV_FILE="${1:-.env}"
TEMPLATE_FILE="${PREFLIGHT_TEMPLATE:-.env.example}"

if [ ! -f "$ENV_FILE" ]; then
    echo "[preflight] 错误：ENV 文件不存在：$ENV_FILE" >&2
    exit 1
fi

if [ ! -f "$TEMPLATE_FILE" ]; then
    echo "[preflight] 错误：模板文件不存在：$TEMPLATE_FILE" >&2
    exit 1
fi

# ---- 1. 从模板解析必需 key 列表 ----
REQUIRED_KEYS=()
need=0
while IFS= read -r line || [ -n "$line" ]; do
    # 去除行首空白
    trimmed_leading="${line#"${line%%[![:space:]]*}"}"
    # 先检测 "# preflight:required" 标记（允许前导空白/井号后空白）
    case "$trimmed_leading" in
        '#'*preflight:required*) need=1 ;;
    esac
    # 跳过注释行与空行
    case "$trimmed_leading" in
        ''|'#'*) continue ;;
    esac
    # 若已置 flag，且为第一个 KEY=VALUE 行则收集 key 并清 flag
    if [ "$need" -eq 1 ]; then
        case "$line" in
            *=*)
                key="${line%%=*}"
                key="${key//$'\r'/}"
                key="${key#"${key%%[![:space:]]*}"}"
                key="${key%"${key##*[![:space:]]}"}"
                REQUIRED_KEYS+=("$key")
                need=0
                ;;
        esac
    fi
done < "$TEMPLATE_FILE"

# ---- 辅助：判定值是否为占位符（先 startswith 再 contains）----
is_placeholder() {
    local v="$1"
    case "$v" in
        sk-your-*)
            return 0 ;;
    esac
    case "$v" in
        *your-*|*your_*|*\<*|*default_*)
            return 0 ;;
    esac
    return 1
}

# ---- 2. 从 ENV 读取每个必需 key 的值 ----
fail_count=0
for key in "${REQUIRED_KEYS[@]}"; do
    value=""
    # 取最后一次出现
    while IFS= read -r line || [ -n "$line" ]; do
        case "$line" in
            "$key"=*)
                v="${line#*=}"
                v="${v//$'\r'/}"
                v="${v#"${v%%[![:space:]]*}"}"
                v="${v%"${v##*[![:space:]]}"}"
                case "$v" in
                    \'*\'|\"*\") v="${v:1:${#v}-2}" ;;
                esac
                value="$v"
                ;;
        esac
    done < "$ENV_FILE"

    stripped="${value// /}"   # 用于全空白检测
    stripped="${stripped//$'\t'/}"
    if [ -z "$stripped" ] || is_placeholder "$value"; then
        echo "[preflight] ✗ $key 缺失或为占位符（值已按安全规范省略）" >&2
        fail_count=$((fail_count+1))
    fi
done

# ---- 3. 汇总 ----
if [ "$fail_count" -gt 0 ]; then
    echo "[preflight] 共 $fail_count 项未通过；请编辑 ENV 填入真实值后重试" >&2
    exit 1
fi

echo "[preflight] 通过：${#REQUIRED_KEYS[@]} 个必需项均已配置"
exit 0
