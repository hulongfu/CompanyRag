#!/usr/bin/env bash
# 灰度前真机走查：§7-2/6/28/29/30/32 HTTP 完整链路（挂起→批准→续跑执行）一条龙。
# 单脚本执行是为了让 token 不落盘；输出全部打到 stdout，由调用方收集。
set -uo pipefail
BASE=http://localhost:8080
DEFAULT_QUERY='use the calculator skill to compute 555 * 666'
Q=""

# ============================================================
# 走查前清理历史 PENDING 审批单（计划 §20 建议 4 → T10）
#
# 为什么必须清：/pending 按 requesterUserId 过滤后仍会带回同用户的跨会话历史单，
# 构造 /decide 请求体时必须再按 threadId 二次过滤，否则整批决策会带上历史单、
# 或凑不齐本轮整批反馈而让框架重新挂起（§20 实测踩过）。
#
# 清理口径（**不得放宽，不得改成全表删**）：
#   ① 租户维度：只删 WALKTHROUGH_TENANT_ID 指定租户的 schema 与 tenant_id 行；
#      schema 名一律反查 public.sys_tenant，绝不按 tenant_<id> 猜（README:510 明确否定该形式）。
#   ② 状态维度：只删 status='PENDING'。APPROVED/EXECUTED/DENIED 是已落地决策，
#      resume_state='RUNNING' 的单按 runbook 5.2 第 2 条需人工核对结局，一律不碰。
#   ③ 时间维度：只删 requested_at 早于 PENDING_MAX_AGE_MINUTES 之前的（默认 60 分钟），
#      本轮走查刚产生的单必然在窗口内，不会被自己删掉。
#      注意时间列是 requested_at —— 本表没有 created_at/updated_at。
#   ④ 会话维度：--keep-thread-id 可显式保留指定 threadId（含其本轮整批单）。
#
# 默认 dry-run：只打印将要删除的行，不落 DELETE。必须显式
#   WALKTHROUGH_CLEAN_PENDING_APPLY=1 才真正删除。
# ============================================================
WALKTHROUGH_TENANT_ID="${WALKTHROUGH_TENANT_ID:-1}"
PENDING_MAX_AGE_MINUTES="${PENDING_MAX_AGE_MINUTES:-60}"
WALKTHROUGH_CLEAN_PENDING_APPLY="${WALKTHROUGH_CLEAN_PENDING_APPLY:-0}"
KEEP_THREAD_ID="${KEEP_THREAD_ID:-}"
PG_CONTAINER="${PG_CONTAINER:-docker-pgvector-1}"
PG_DB="${POSTGRES_DB:-company_rag}"
PG_USER="${POSTGRES_USER:-company_rag_app}"
PG_PASS="${POSTGRES_PASSWORD:-}"
CLEAN_ONLY=0

for arg in "$@"; do
    case "$arg" in
        --apply)      WALKTHROUGH_CLEAN_PENDING_APPLY=1 ;;
        --clean-only) CLEAN_ONLY=1 ;;
        --keep-thread-id=*) KEEP_THREAD_ID="${arg#*=}" ;;
        *) [ -z "$Q" ] && Q="$arg" ;;
    esac
done
# 走查话术取第一个非选项参数；缺省沿用原脚本的计算器话术。
Q="${Q:-$DEFAULT_QUERY}"

psql_tenant() {
    # 统一走 docker exec 里的 psql，与 scripts/run-it.sh:79-82 同一范式；
    # 密码经 -e PGPASSWORD 传入，不进命令行、不落盘。
    # --single-transaction 让整段成为单事务，SET LOCAL 的 app.tenant_id 才生效且不泄漏；
    # -q 抑制 BEGIN/SET/COMMIT 标签，否则计数会被这些行污染成不可解析的输出。
    docker exec -i -e PGPASSWORD="$PG_PASS" "$PG_CONTAINER" \
        psql -q -v ON_ERROR_STOP=1 --single-transaction -t -A -U "$PG_USER" -d "$PG_DB" -c "$1"
}

clean_stale_pending() {
    case "$WALKTHROUGH_TENANT_ID" in
        ''|*[!0-9]*) echo "[clean] 错误：WALKTHROUGH_TENANT_ID 必须是纯数字（当前='$WALKTHROUGH_TENANT_ID'）" >&2; return 1 ;;
    esac
    case "$PENDING_MAX_AGE_MINUTES" in
        ''|*[!0-9]*) echo "[clean] 错误：PENDING_MAX_AGE_MINUTES 必须是纯数字（当前='$PENDING_MAX_AGE_MINUTES'）" >&2; return 1 ;;
    esac
    if [ -n "$KEEP_THREAD_ID" ] && ! printf '%s' "$KEEP_THREAD_ID" | grep -Eq '^ag:[0-9]{1,19}:[0-9a-fA-F-]{36}$'; then
        # 与 ToolApprovalController:53 的 THREAD_ID_PATTERN 同口径，避免异常值拼进 SQL。
        echo "[clean] 错误：--keep-thread-id 不符合 ag:{tenantId}:{UUID} 形态" >&2
        return 1
    fi
    if ! command -v docker >/dev/null 2>&1; then
        echo "[clean] 跳过：本机无 docker，无法连库清理。历史 PENDING 需人工按 runbook 5.2 处理。" >&2
        return 0
    fi
    if [ -z "$PG_PASS" ]; then
        echo "[clean] 跳过：未提供 POSTGRES_PASSWORD（先 source .env 或显式传入）。" >&2
        return 0
    fi

    # schema 反查 + 白名单：只接受 public.sys_tenant 里登记过、且形如 tenant_xxx 的名字。
    local schema
    schema="$(psql_tenant "SELECT schema_name FROM public.sys_tenant
                           WHERE id = $WALKTHROUGH_TENANT_ID
                             AND schema_name ~ '^tenant_[a-z0-9_]+$'")"
    if [ -z "$schema" ]; then
        echo "[clean] 错误：租户 id=$WALKTHROUGH_TENANT_ID 在 public.sys_tenant 无合法 schema_name，拒绝清理" >&2
        return 1
    fi
    if ! docker ps --format '{{.Names}}' | grep -qx "$PG_CONTAINER"; then
        echo "[clean] 跳过：PG 容器 $PG_CONTAINER 未运行（可用 PG_CONTAINER=... 覆盖）" >&2
        return 0
    fi

    # FORCE ROW LEVEL SECURITY 的坑：该表对 company_rag_app 启用了 FORCE RLS，
    # 不清 app.tenant_id 时 current_tenant_id() 返回 0，DELETE 会**静默影响 0 行**
    # 且不报错。故每段 SQL 都在事务内先 SET LOCAL，作用域不泄漏到会话其它语句。
    local keep_clause="1=1"
    [ -n "$KEEP_THREAD_ID" ] && keep_clause="(thread_id IS NULL OR thread_id <> '$KEEP_THREAD_ID')"

    local age_pred="requested_at < localtimestamp - make_interval(mins => $PENDING_MAX_AGE_MINUTES)"
    local where="tenant_id = $WALKTHROUGH_TENANT_ID AND status = 'PENDING' AND $age_pred AND $keep_clause"

    echo "[clean] schema=$schema tenant_id=$WALKTHROUGH_TENANT_ID 状态=PENDING 年龄>${PENDING_MAX_AGE_MINUTES}min 保留 threadId=${KEEP_THREAD_ID:-<无>}"

    local total hit
    total="$(psql_tenant "SET LOCAL app.tenant_id = '$WALKTHROUGH_TENANT_ID';
                          SELECT count(*) FROM $schema.tool_approval_request
                           WHERE tenant_id = $WALKTHROUGH_TENANT_ID AND status = 'PENDING';")"
    hit="$(psql_tenant "SET LOCAL app.tenant_id = '$WALKTHROUGH_TENANT_ID';
                        SELECT count(*) FROM $schema.tool_approval_request WHERE $where;")"
    echo "[clean] 当前 PENDING 总数=$total，命中清理条件=$hit"

    # 计数必须是纯数字：psql 报错时命令替换会给出空串或多行文本，
    # 若不加这道校验，空串会被当成「未命中」而静默跳过清理（走查带着脏数据继续跑）。
    case "$total$hit" in
        ''|*[!0-9]*)
            echo "[clean] 错误：计数查询未返回纯数字（total='$total' hit='$hit'），数据库状态不可信，拒绝继续" >&2
            return 1 ;;
    esac

    if [ "$hit" = "0" ]; then
        echo "[clean] 无需清理"
        return 0
    fi

    # 先打印待删明细（id 升序，最多 20 行），让「删的是哪些单」在删之前就可核对。
    psql_tenant "SET LOCAL app.tenant_id = '$WALKTHROUGH_TENANT_ID';
                 SELECT id, tenant_id, thread_id, tool_name, requested_at
                   FROM $schema.tool_approval_request WHERE $where
                  ORDER BY id LIMIT 20;" | sed 's/^/[clean]   待删 /'

    if [ "$WALKTHROUGH_CLEAN_PENDING_APPLY" != "1" ]; then
        echo "[clean] dry-run：未执行删除。确认无误后加 WALKTHROUGH_CLEAN_PENDING_APPLY=1 或 --apply 重跑"
        return 0
    fi

    local deleted deleted_ids
    # 用 RETURNING 取回被删主键而不是依赖 psql 的「DELETE n」标签：
    # 上面 psql 带 -q（为了不让 BEGIN/SET/COMMIT 污染计数输出），该标签会被一起抑制，
    # 删除条数就变成不可观测的空行 —— 清理脚本报「删了但不知道删了几条」是不可接受的。
    deleted="$(psql_tenant "SET LOCAL app.tenant_id = '$WALKTHROUGH_TENANT_ID';
                            DELETE FROM $schema.tool_approval_request WHERE $where
                            RETURNING id;")"
    deleted_ids="$(printf '%s' "$deleted" | grep -c '[0-9]')"
    echo "[clean] 实际删除 $deleted_ids 行，id: $(echo $deleted)"

    local after
    after="$(psql_tenant "SET LOCAL app.tenant_id = '$WALKTHROUGH_TENANT_ID';
                          SELECT count(*) FROM $schema.tool_approval_request
                           WHERE tenant_id = $WALKTHROUGH_TENANT_ID AND status = 'PENDING';")"
    echo "[clean] 清理后该租户 PENDING 总数=$after（清理前 $total，预期减少 $hit）"
    if [ "$deleted_ids" != "$hit" ]; then
        # 预检与实删之间若有并发落单，两者会不一致；这里必须响，不能静默当成成功。
        echo "[clean] 错误：预检命中 $hit 行，实删 $deleted_ids 行，两者不一致（期间有并发写入？），请人工复核" >&2
        return 1
    fi
}

clean_stale_pending || { echo "CLEAN FAILED"; exit 1; }
if [ "$CLEAN_ONLY" = "1" ]; then
    echo "== clean-only 模式，不发起走查 =="
    exit 0
fi

# ============================================================
# boot jar 新鲜度提示（计划 §45 建议 3）
#
# 本脚本只发 HTTP、不负责起实例，所以**不能**照搬 walkthrough-run-app.sh 的硬门禁：
# 实例已在跑时反复重放链路是正常用法，此时 jar 的 mtime 与当前源码无关。
# 用 --vs-source（嵌套 jar 条目时间 ≥ 该模块最新源文件 mtime）做一次性提示，
# 抓的是 §41 建议 2 记的同族陷阱：跑在根本不含这处改动的旧 jar 上、结论却当成新代码的。
# 只警告不中断，退出码不参与本脚本的成败判定。
# ============================================================
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ -x "$SCRIPT_DIR/check-boot-jar-fresh.sh" ]; then
    "$SCRIPT_DIR/check-boot-jar-fresh.sh" --vs-source
    fresh_rc=$?
    # 三种退出码的处置完全不同，必须分开说，否则「无法判定」会被读成「确认是旧代码」：
    #   1 = STALE，确实陈旧 → 结论可能跑在旧代码上，重打
    #   2 = PROBE_FAILED，判据失效（jar 缺失 / 条目解析不了 / 两层判据都不可用）→ 无从判断，
    #       不能据此断言旧代码，但同样不能当成新鲜：先查探针本身
    #   其它 = 脚本异常退出（语法错、权限、依赖缺失）→ 提示脚本自身有问题
    # 三种情况都只警告不中断，退出码不参与本脚本的成败判定。
    case "$fresh_rc" in
        0) ;;
        1) echo "[jar-fresh][WARN] 走查目标实例是旧代码（上方 STALE 明细：嵌套 jar 或 BOOT-INF/classes 落后于源码）。" >&2
           echo "[jar-fresh][WARN] 若本轮结论要写进计划/runbook，请先 bash scripts/walkthrough-run-app.sh 全量重打再起实例。" >&2 ;;
        2) echo "[jar-fresh][WARN] 新鲜度**无法判定**（上方 PROBE_FAILED 明细）：这不是「确认旧代码」，也不是「确认新鲜」。" >&2
           echo "[jar-fresh][WARN] 先按 PROBE_FAILED 的提示修好探针（boot jar 是否存在、条目能否解析、unzip 是否可用），再决定是否重打。" >&2 ;;
        *) echo "[jar-fresh][WARN] 新鲜度检查脚本自身异常退出（rc=$fresh_rc），本次没有任何新鲜度结论。" >&2
           echo "[jar-fresh][WARN] 请先单独跑 bash scripts/check-boot-jar-fresh.sh --vs-source 定位脚本问题。" >&2 ;;
    esac
else
    echo "[jar-fresh][WARN] 找不到 $SCRIPT_DIR/check-boot-jar-fresh.sh，跳过新鲜度提示（本轮无新鲜度结论）" >&2
fi

TOKEN=$(curl -s -X POST "$BASE/api/auth/login" -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"admin123"}' \
  | python -c "import sys,json;print(json.load(sys.stdin)['data']['token'])")
if [ -z "$TOKEN" ]; then echo "LOGIN FAILED"; exit 1; fi
echo "== login ok =="

SESSION=$(python -c "import uuid;print(uuid.uuid4().hex)")
echo "== session: $SESSION =="

echo "== trigger stream =="
curl -s -N --max-time 120 -X POST "$BASE/api/chat/stream" \
  -H "Authorization: Bearer $TOKEN" -H 'X-Tenant-Id: 1' -H 'Content-Type: application/json' -H 'Accept: text/event-stream' \
  -d "{\"sessionId\":\"$SESSION\",\"query\":$(python -c "import json,sys;print(json.dumps(sys.argv[1]))" "$Q")}" \
  | tee /tmp/wt-stream1.txt | grep -E "APPROVAL_REQUIRED|SUSPENDED|TOOL_START|TOOL_END" | head -10

THREAD=$(grep -o '"threadId":"[^"]*"' /tmp/wt-stream1.txt | tail -1 | cut -d'"' -f4)
REQIDS=$(grep -o '"requestIds":\[[^]]*\]' /tmp/wt-stream1.txt | tail -1)
echo "== threadId=$THREAD requestIds=$REQIDS =="
[ -z "$THREAD" ] && { echo "NO SUSPENSION"; exit 1; }

echo "== pending =="
curl -s "$BASE/api/tool-approval/pending?threadId=$THREAD" \
  -H "Authorization: Bearer $TOKEN" -H 'X-Tenant-Id: 1' | python -m json.tool | head -30

# 从 pending 响应提取 toolCallId 列表，整批 APPROVED（DecideRequest: {threadId, decisions:[{toolCallId,decision}]}）
DECIDE=$(curl -s "$BASE/api/tool-approval/pending?threadId=$THREAD" \
  -H "Authorization: Bearer $TOKEN" -H 'X-Tenant-Id: 1' \
  | python -c "import sys,json;d=json.load(sys.stdin);rows=[r for r in d['data'] if r['threadId']=='$THREAD'];print(json.dumps({'threadId':'$THREAD','decisions':[{'toolCallId':r['toolCallId'],'decision':'APPROVED'} for r in rows]}))")
echo "== decide body: $DECIDE =="
curl -s -X POST "$BASE/api/tool-approval/decide" \
  -H "Authorization: Bearer $TOKEN" -H 'X-Tenant-Id: 1' -H 'Content-Type: application/json' \
  -d "$DECIDE" | python -m json.tool

echo "== decision =="
curl -s "$BASE/api/tool-approval/decision?threadId=$THREAD" \
  -H "Authorization: Bearer $TOKEN" -H 'X-Tenant-Id: 1' | python -m json.tool

echo "== resume stream =="
curl -s -N --max-time 180 -X POST "$BASE/api/chat/agent/resume" \
  -H "Authorization: Bearer $TOKEN" -H 'X-Tenant-Id: 1' -H 'Content-Type: application/json' -H 'Accept: text/event-stream' \
  -d "{\"resumeThreadId\":\"$THREAD\"}" | tee /tmp/wt-resume.txt \
  | grep -E "TOOL_START|TOOL_END|APPROVAL_REQUIRED|SUSPENDED|DONE|ANSWER_DELTA|ERROR" | head -40

echo "== resume tail (last lines) =="
tail -c 800 /tmp/wt-resume.txt
