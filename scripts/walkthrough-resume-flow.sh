#!/usr/bin/env bash
# 灰度前真机走查：§7-2/6/28/29/30/32 HTTP 完整链路（挂起→批准→续跑执行）一条龙。
# 单脚本执行是为了让 token 不落盘；输出全部打到 stdout，由调用方收集。
set -uo pipefail
BASE=http://localhost:8080
Q="${1:-use the calculator skill to compute 555 * 666}"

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
