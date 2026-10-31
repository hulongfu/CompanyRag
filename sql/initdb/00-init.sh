#!/usr/bin/env bash
# ================================================
# 数据库初始化包装（docker-entrypoint-initdb.d/00-init.sh）
#
# 官方镜像以超级用户执行本目录内 .sh，本脚本负责把 /opt/rag/init.sql 模板
# 中的 ${RAG_DB_PASSWORD} 占位符渲染成真实口令后执行。
#
# ⚠️ 只做"白名单"替换：仅替换 ${RAG_DB_PASSWORD} 这一个占位符，其余 $ 文本
#   （admin 的 bcrypt 哈希 $2a$10$...、DO $$ ... $$ 块）必须原样保留。
#   裸 envsubst 会把这些 $ 文本静默替换为空（实测哈希被截成 $2a$10），导致
#   admin 永久无法登录且 SQL 无报错 —— 这是最常见的"账面成功"形态（设计 §4.6）。
#
# 为何用 bash 字面替换而非 envsubst：pgvector/pgvector:pg16 镜像未安装
#   gettext-base，容器内没有 envsubst 命令（实测 command not found）。
#   bash 的 ${line//"$PLACEHOLDER"/...} 为字面替换，语义等价白名单 envsubst，
#   且不引入额外系统依赖。
# ================================================
set -euo pipefail

# 前置断言：口令缺失/为空时显式失败，避免静默建出空口令用户
test -n "${RAG_DB_PASSWORD:-}" || {
  echo "[00-init] 错误：环境变量 RAG_DB_PASSWORD 未设置或为空，终止初始化" >&2
  exit 1
}

SRC=/opt/rag/init.sql
TMP=/tmp/rag-init.sql
PLACEHOLDER='${RAG_DB_PASSWORD}'

# 渲染产物含明文口令，无论成功、失败还是 ON_ERROR_STOP 中断都必须清理，
# 避免残留在容器文件系统里（set -e 下 psql 失败会直接退出，走不到脚本末尾的 rm）。
trap 'rm -f "${TMP}"' EXIT

echo "[00-init] 渲染 ${SRC} -> ${TMP}（白名单替换，仅替换 RAG_DB_PASSWORD）..."
# 逐行读取并对占位符做字面替换，其余内容（含 $ 文本）原样输出。
# "|| [ -n "$line" ]" 兼容文件末尾无换行的最后一行，避免丢行。
: > "${TMP}"
while IFS= read -r line || [ -n "$line" ]; do
  printf '%s\n' "${line//"$PLACEHOLDER"/$RAG_DB_PASSWORD}" >> "${TMP}"
done < "${SRC}" || {
  echo "[00-init] 错误：渲染失败" >&2
  exit 1
}

echo "[00-init] 以超级用户执行初始化脚本..."
psql -v ON_ERROR_STOP=1 -U postgres -d company_rag -f "${TMP}"
rm -f "${TMP}"
echo "[00-init] 数据库初始化完成"
