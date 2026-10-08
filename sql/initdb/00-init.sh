#!/usr/bin/env bash
# ================================================
# 数据库初始化包装（docker-entrypoint-initdb.d/00-init.sh）
#
# 官方镜像以超级用户执行本目录内 .sh，本脚本负责把 /opt/rag/init.sql 模板
# 中的 ${RAG_DB_PASSWORD} 占位符渲染成真实口令后执行。
#
# ⚠️ 必须使用白名单形式 envsubst '${RAG_DB_PASSWORD}'，禁止裸 envsubst：
#   init.sql 内含大量 $ 文本（admin 的 bcrypt 哈希 $2a$10$...、DO $$ ... $$ 块），
#   裸 envsubst 会把它们静默替换为空（实测：哈希被截成 $2a$10），导致 admin
#   永久无法登录且 SQL 无任何报错 —— 这是最常见的"账面成功"形态（设计 §4.6）。
# ================================================
set -euo pipefail

# 前置断言：口令缺失/为空时显式失败，避免静默建出空口令用户
test -n "${RAG_DB_PASSWORD:-}" || {
  echo "[00-init] 错误：环境变量 RAG_DB_PASSWORD 未设置或为空，终止初始化" >&2
  exit 1
}

SRC=/opt/rag/init.sql
TMP=/tmp/rag-init.sql

echo "[00-init] 渲染 ${SRC} -> ${TMP}（白名单 envsubst，仅替换 RAG_DB_PASSWORD）..."
envsubst '${RAG_DB_PASSWORD}' < "${SRC}" > "${TMP}" || {
  echo "[00-init] 错误：envsubst 渲染失败" >&2
  exit 1
}

echo "[00-init] 以超级用户执行初始化脚本..."
psql -v ON_ERROR_STOP=1 -U postgres -d company_rag -f "${TMP}"
rm -f "${TMP}"
echo "[00-init] 数据库初始化完成"
