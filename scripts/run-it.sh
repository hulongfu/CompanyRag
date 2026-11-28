#!/usr/bin/env bash
# ================================================
# CompanyRag 本地一键 IT 回归脚本
#
# 作用：
#   检测已在运行的 docker PG(5433)/Redis(6379)，幂等灌入 IT 种子数据，
#   然后以 -Dit.pg=true 运行真实数据库集成测试。要跑哪些类**不在本文件手抄**：
#   由 scripts/gate-it-manifest.sh --external <组> 取值（tenant 组 = 租户隔离口径，
#   bootstrap 组 = --all 全链路口径），新增豁免类时自动跟上（§44，闭合 §43 警告 1）。
#   后端 MultiRetrieve 强依赖外网 embedding，不稳定，
#   仅在 --all 且提供 DASHSCOPE_API_KEY / SILICONFLOW_API_KEY 时运行。
#
# 用法：
#   scripts/run-it.sh            # 仅跑租户 IT（推荐，稳定）
#   scripts/run-it.sh --seed      # 先灌种子数据再跑
#   scripts/run-it.sh --all       # 灌种子 + 租户 IT + MultiRetrieve（需外网 key）
#   scripts/run-it.sh --strict    # 租户 IT 未实际执行（PG 未运行）时以非零码失败，供关卡强制校验
#
# 可覆盖的环境变量：
#   POSTGRES_HOST / POSTGRES_PORT / POSTGRES_DB / POSTGRES_USER / POSTGRES_PASSWORD
#   REDIS_HOST / REDIS_PORT
#   DASHSCOPE_API_KEY / SILICONFLOW_API_KEY
#   RAG_APP_DB_USER / RAG_APP_DB_PASSWORD
#       可选。提供后 KeywordRetrievalWiringIT 会额外以该非特权身份实读 vector_store，
#       复现「RLS 误启导致生产角色检索恒空」这类 superuser 掩盖的缺陷；不提供则跳过该用例。
# ================================================
set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

# 默认容器名对齐 docker-compose.yml 的 container_name（设计 §4.7）。
# 本机旧容器（docker-pgvector-1 / docker-redis-1）场景用环境变量覆盖。
PG_CONTAINER="${PG_CONTAINER:-company-rag-postgres}"
REDIS_CONTAINER="${REDIS_CONTAINER:-company-rag-redis}"
PG_PORT="${POSTGRES_PORT:-5433}"
REDIS_PORT="${REDIS_PORT:-6379}"
PG_DB="${POSTGRES_DB:-company_rag}"
PG_USER="${POSTGRES_USER:-company_rag_app}"
PG_PASS="${POSTGRES_PASSWORD:-company_rag_app123456}"

DO_SEED=false
DO_ALL=false
DO_STRICT=false
for arg in "$@"; do
  case "$arg" in
    --seed)   DO_SEED=true ;;
    --all)    DO_ALL=true; DO_SEED=true ;;
    --strict) DO_STRICT=true ;;
    *) echo "未知参数: $arg(忽略)" ;;
  esac
done

RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; NC='\033[0m'
info()  { echo -e "${GREEN}[run-it]${NC} $*"; }
warn()  { echo -e "${YELLOW}[run-it]${NC} $*"; }
fail()  { echo -e "${RED}[run-it] 错误:${NC} $*" >&2; exit 1; }

# ---- 取外部真库口径的类清单（§44：唯一数据源，取不到就直接失败）----
# 这两条 -Dtest 以前是手抄的，新增依赖外部真库的 IT 时不会自动跟上（§43 警告 1）。
# 现在向 gate-it-manifest.sh 按组取值：tenant 组喂租户隔离口径，bootstrap 组喂 --all 口径。
# 刻意不提供任何硬编码兜底：兜底等于把「一份手抄 + 一条静默降级」重新请回来。
# 放在 docker 探测之前：清单不可信时，无论环境如何都不该继续（跑不了 = 判不出回归）。
if ! TENANT_IT_CLASSES="$(bash "$ROOT_DIR/scripts/gate-it-manifest.sh" --external tenant)"; then
  fail "外部口径取值失败（gate-it-manifest.sh --external tenant），拒绝继续。清单不可信时跑 IT 没有意义"
fi
if [ -z "$TENANT_IT_CLASSES" ]; then
  fail "外部口径取值为空（--external tenant），拒绝继续"
fi
if ! BOOTSTRAP_IT_CLASSES="$(bash "$ROOT_DIR/scripts/gate-it-manifest.sh" --external bootstrap)"; then
  fail "外部口径取值失败（gate-it-manifest.sh --external bootstrap），拒绝继续。清单不可信时跑 IT 没有意义"
fi
if [ -z "$BOOTSTRAP_IT_CLASSES" ]; then
  fail "外部口径取值为空（--external bootstrap），拒绝继续"
fi
info "租户隔离口径 IT：$TENANT_IT_CLASSES"
info "bootstrap 全链路口径 IT：$BOOTSTRAP_IT_CLASSES"

# ---- 0) 检测 docker ----
command -v docker >/dev/null 2>&1 || fail "未找到 docker 命令"

# ---- 1) 检测 PG / Redis 容器 ----
PG_RUNNING=false; REDIS_RUNNING=false
if docker ps --format '{{.Names}}' | grep -qx "$PG_CONTAINER"; then PG_RUNNING=true; fi
if docker ps --format '{{.Names}}' | grep -qx "$REDIS_CONTAINER"; then REDIS_RUNNING=true; fi

if [ "$PG_RUNNING" = false ]; then
  if [ "$DO_STRICT" = true ]; then
    fail "strict 模式：未检测到 PG 容器($PG_CONTAINER)，租户 IT 无法执行。请先 docker compose up -d postgres"
  fi
  warn "未检测到 PG 容器($PG_CONTAINER)，租户 IT 将被跳过。可先 docker compose up -d postgres"
fi
if [ "$REDIS_RUNNING" = false ]; then
  warn "未检测到 Redis 容器($REDIS_CONTAINER)；RAG 检索链路的缓存相关测试可能不可用"
fi

# ---- 2) 幂等灌入种子数据 ----
seed_pg() {
  info "灌入 IT 种子数据 (db=$PG_DB user=$PG_USER)..."
  # seed-it.sql 使用 SET LOCAL，需以单事务执行才生效
  docker exec -i -e PGPASSWORD="$PG_PASS" "$PG_CONTAINER" \
    psql -v ON_ERROR_STOP=1 --single-transaction -U "$PG_USER" -d "$PG_DB" \
    -f /dev/stdin < "$ROOT_DIR/sql/seed-it.sql" \
    && info "种子数据灌入完成" \
    || warn "种子数据灌入失败，请检查表结构(flyway 是否已执行)"
}
if [ "$DO_SEED" = true ]; then
  [ "$PG_RUNNING" = true ] && seed_pg || warn "PG 未运行，跳过种子数据"
fi

# ---- 3) 运行真实库租户 IT ----
RUN_TENANT_IT=false
if [ "$PG_RUNNING" = true ]; then
  RUN_TENANT_IT=true
  info "运行租户隔离 IT (-Dit.pg=true)..."
  # -DexcludedGroups= 必须显式清空：被点名的 IT 带 @Tag("integration-test")，
  # 默认 excludedGroups 会把它整类排除；又因 failIfNoSpecifiedTests=false，
  # 结果是一个测试都没跑仍报成功（静默假绿）。
  mvn -q -pl company-rag-tenant -am test \
      -Dit.pg=true \
      -Dtest="$TENANT_IT_CLASSES" \
      -DexcludedGroups= \
      -Dsurefire.failIfNoSpecifiedTests=false
  RC=$?
  if [ $RC -ne 0 ]; then
    fail "租户隔离 IT 未通过(exit=$RC)。查看 target/surefire-reports 获取详情"
  fi
  info "租户隔离 IT 全部通过 ✅"
fi

# ---- 4) 可选：MultiRetrieve 全链路（强依赖外网 embedding，默认跳过）----
if [ "$DO_ALL" = true ]; then
  if [ -n "${DASHSCOPE_API_KEY:-}" ] || [ -n "${SILICONFLOW_API_KEY:-}" ]; then
    info "检测到 LLM/Embedding key，尝试运行 MultiRetrieve 全链路集成测试..."
    # 该测试(multiRetrieveIntegrationIT)加载完整 bootstrap 上下文：
    #   - 需 Redis 运行：REDIS_PASSWORD 从 .env 读取（否则 Redisson 连接失败）
    #   - 需 JWT_SECRET：application-dev.yml 默认空串，JwtSecurityValidator 启动即校验
    #   - 本机 JDK17 旧版 Mockito self-attach 受限，注入 allowAttachSelf 规避
    #   - 必须带 -am：KeywordRetrievalWiringIT 引用 rag 模块新增类，
    #     单模块构建会解析 ~/.m2 里的旧 rag jar 而编译失败
    REDIS_PSWD="${REDIS_PASSWORD:-difyai123456}"
    [ -f "$ROOT_DIR/company-rag-bootstrap/.env" ] \
      && REDIS_PSWD="$(grep -E '^REDIS_PASSWORD=' "$ROOT_DIR/company-rag-bootstrap/.env" | head -1 | cut -d= -f2-)"
    JWT_SECRET="${JWT_SECRET:-$(openssl rand -base64 32)}"
    mvn -q -pl company-rag-bootstrap -am test \
        -Dit.pg=true \
        -Dtest="$BOOTSTRAP_IT_CLASSES" \
        -DexcludedGroups= \
        -Dsurefire.failIfNoSpecifiedTests=false \
        -DargLine="-Djdk.attach.allowAttachSelf=true" \
        -DREDIS_PASSWORD="$REDIS_PSWD" -DJWT_SECRET="$JWT_SECRET"
    RC=$?
    if [ $RC -ne 0 ]; then
      warn "bootstrap 集成测试未通过(exit=$RC)。MultiRetrieve 强依赖真实向量数据与外网 embedding，仅供参考；KeywordRetrievalWiringIT 失败则说明关键词召回的容器装配或真库召回回归"
    else
      info "bootstrap 集成测试全部通过 ✅"
    fi
  else
    warn "未提供 DASHSCOPE_API_KEY / SILICONFLOW_API_KEY，跳过 MultiRetrieve 可选验证"
  fi
else
  info "未指定 --all，跳过 MultiRetrieve 可选验证（如需运行请 --all 并提供外网 key）"
fi

if [ "$RUN_TENANT_IT" = true ]; then
  info "完成。核心租户隔离回归已通过 ✅"
else
  if [ "$DO_STRICT" = true ]; then
    fail "strict 模式：租户 IT 未执行，无法判定回归通过"
  fi
  warn "完成。未执行租户隔离回归（PG 未运行）；如属关卡请用 --strict 强制校验"
fi
