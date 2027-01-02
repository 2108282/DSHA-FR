#!/bin/bash
# 只负责传输审批；不得根据展示文本、租约文件或路径做免审判断。
FORCE=0
CATEGORY="danger_command"
CUSTOM_REQUEST_ID=""
HOST_PAYLOAD=""
while [ $# -gt 0 ]; do
  case "$1" in
    --force) FORCE=1; shift ;;
    --guard) FORCE=2; shift ;;
    --category) [ $# -ge 2 ] || { echo "已拒绝: --category 缺少参数" >&2; exit 1; }; CATEGORY="$2"; shift 2 ;;
    --host-payload)
      if [ "$#" -lt 2 ] || [ -n "$HOST_PAYLOAD" ] || ! [[ "$2" =~ ^[a-zA-Z0-9_-]+$ ]] || (( ${#2} > 32768 || ${#2} % 4 == 1 )); then
        echo "已拒绝: --host-payload 需要无填充 base64url 参数" >&2; exit 1
      fi
      HOST_PAYLOAD="$2"; shift 2 ;;
    --host-exec) CATEGORY="host_exec"; shift ;;
    --storage-mount) CATEGORY="storage_mount"; shift ;;
    --request-id) [ $# -ge 2 ] || { echo "已拒绝: --request-id 缺少参数" >&2; exit 1; }; CUSTOM_REQUEST_ID="$2"; shift 2 ;;
    --) shift; break ;;
    *) break ;;
  esac
done
case "$CATEGORY" in
  danger_command|host_exec|storage_mount) ;;
  *) echo "已拒绝: 非法审批分类 ($CATEGORY)" >&2; exit 1 ;;
esac
# 旧本地包装器只提交命令描述。仅 APK 核实当前启动快照后才接受它。
if [ "$CATEGORY" != host_exec ] && [ -n "$HOST_PAYLOAD" ]; then
  echo "已拒绝: --host-payload 仅限 host_exec" >&2; exit 1
fi
CMD="$*"
[ -n "$CMD" ] || { echo "已拒绝: 缺少审批描述" >&2; exit 1; }

TOKEN=$(cat /root/.dsh/.bridge_token 2>/dev/null)
if [ -z "$TOKEN" ]; then echo "已拒绝: $CMD（缺少手机确认鉴权令牌）" >&2; exit 1; fi
# UUID is immutable throughout this confirmation, including idempotent submit retries.
if [ -n "$CUSTOM_REQUEST_ID" ]; then
  REQUEST_ID="$CUSTOM_REQUEST_ID"
else
  REQUEST_ID=$(cat /proc/sys/kernel/random/uuid 2>/dev/null | tr 'A-F' 'a-f')
  case "$REQUEST_ID" in *-*) ;; *) REQUEST_ID="$(date +%s%N)-$$-${RANDOM}${RANDOM}" ;; esac
fi
ROOT_SESSION_ID=${DSH_APPROVAL_ROOT_SESSION_ID:-}
SESSION_ID=${DSH_SESSION_ID:-}
CONVERSATION_TITLE=${DSH_APPROVAL_CONVERSATION_TITLE:-}
AGENT_TITLE=${DSH_APPROVAL_AGENT_TITLE:-}
if [ "$CATEGORY" != "danger_command" ]; then
  if [ -z "$ROOT_SESSION_ID" ] || [ -z "$SESSION_ID" ]; then
    echo "已拒绝: $CMD（特权请求缺少有效会话标识，已默认拒绝）" >&2
    exit 1
  fi
fi

# Each call is a short HTTP transaction. All implementations URL encode every field.
approval_http() {
  local endpoint="$1"; shift
  local client="${DSH_CONFIRM_HTTP_CLIENT:-}"
  if [ -z "$client" ]; then
    if command -v curl >/dev/null 2>&1; then client=curl
    elif command -v python3 >/dev/null 2>&1; then client=python3
    elif command -v node >/dev/null 2>&1; then client=node
    fi
  fi
  case "$client" in
    curl)
      local args=() pair
      while [ $# -gt 0 ]; do pair="$1"; args+=(--data-urlencode "$pair"); shift; done
      curl -q --noproxy '*' -sS --max-time 5 -G "http://127.0.0.1:3095$endpoint" "${args[@]}" -H "X-Token: $TOKEN" 2>/dev/null
      ;;
    python3)
      python3 -c '
import sys, urllib.parse, urllib.request
endpoint, token = sys.argv[1], sys.argv[2]
params = dict(item.split("=", 1) for item in sys.argv[3:])
url = "http://127.0.0.1:3095" + endpoint + "?" + urllib.parse.urlencode(params)
req = urllib.request.Request(url, headers={"X-Token": token})
try:
    with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req, timeout=5) as r: sys.stdout.write(r.read().decode("utf-8", "replace"))
except Exception: pass
' "$endpoint" "$TOKEN" "$@" 2>/dev/null
      ;;
    node)
      node -e '
const http = require("http"); const [endpoint, token, ...items] = process.argv.slice(1);
const params = new URLSearchParams(); for (const item of items) { const i=item.indexOf("="); params.append(item.slice(0,i), item.slice(i+1)); }
const req=http.request({hostname:"127.0.0.1",port:3095,path:endpoint+"?"+params.toString(),headers:{"X-Token":token},timeout:5000},res=>{let b="";res.on("data",x=>b+=x);res.on("end",()=>process.stdout.write(b));});
req.on("error",()=>{}); req.on("timeout",()=>req.destroy()); req.end();
' "$endpoint" "$TOKEN" "$@" 2>/dev/null
      ;;
    *)
      echo "设备无可用的 curl、Python 或 Node 确认传输实现" >&2
      return 127
      ;;
  esac
}

# 严格解析顶层协议字段；特权请求还须绑定原 ID 与类别。
approval_result() {
  [ -n "$1" ] || return 0
  printf '%s' "$1" | /usr/bin/python3 -I -c '
import json, sys
def unique(items):
    obj = dict(items)
    if len(items) != len(obj): raise ValueError()
    return obj
request_id, category = sys.argv[1:]
obj = json.load(sys.stdin, object_pairs_hook=unique)
if type(obj) is not dict or type(obj.get("protocol")) is not int or obj["protocol"] != 2: sys.exit(1)
result = obj.get("result")
if type(result) is not str or not result or not result.isprintable(): sys.exit(1)
if category != "danger_command" and result not in ("UNSUPPORTED_ACTION", "UPGRADE_REQUIRED", "ORIGIN_MISMATCH"):
    if type(obj.get("execution_protocol")) is not int or obj["execution_protocol"] != 1: sys.exit(1)
    if obj.get("request_id") != request_id or obj.get("category") != category: sys.exit(1)
sys.stdout.write(result)
' "$REQUEST_ID" "$CATEGORY" 2>/dev/null
}
OWNER_FIELDS=("request_id=$REQUEST_ID" "root_session_id=$ROOT_SESSION_ID" "session_id=$SESSION_ID" "category=$CATEGORY")
approval_cancel() {
  approval_http /confirm/cancel "${OWNER_FIELDS[@]}" >/dev/null 2>&1 || true
}
trap 'approval_cancel; exit 1' INT TERM HUP

SUBMIT_FIELDS=("${OWNER_FIELDS[@]}" "cmd=$CMD" "force=$FORCE" "conversation_title=$CONVERSATION_TITLE" "agent_title=$AGENT_TITLE" "source_proof=${DSH_APPROVAL_PROOF:-}")
if [ "$CATEGORY" != danger_command ]; then SUBMIT_FIELDS+=("execution_protocol=1"); fi
if [ -n "$HOST_PAYLOAD" ]; then SUBMIT_FIELDS+=("host_payload=$HOST_PAYLOAD"); fi

check_response() {
  if ! RESULT=$(approval_result "$1"); then
    echo "审批协议或请求归属不兼容；请升级 App（需要 protocol:2，特权请求还需要 execution_protocol:1）" >&2
    approval_cancel
    exit 1
  fi
  case "$RESULT" in
    YES) trap - INT TERM HUP; exit 0 ;;
    NO) echo "已拒绝: $CMD（用户在手机端拒绝了该操作）" >&2; exit 1 ;;
    QUEUED|SHOWING|'') return 0 ;;
    ORIGIN_MISMATCH) echo '已拒绝: 无法核对本次启动的会话来源，请检查模块与 APK 版本' >&2; exit 1 ;;
    UNSUPPORTED_ACTION) echo '已拒绝: 未支持此宿主操作，只接受 APK 支持的结构化操作' >&2; exit 1 ;;
    UPGRADE_REQUIRED) echo '请升级 APK 和模块后再申请' >&2; exit 1 ;;
    *) echo "审批服务拒绝 $CMD: $RESULT" >&2; exit 1 ;;
  esac
}
# 仅空响应可重试提交，同一 ID、原封不动的参数，不重试执行。
for attempt in 1 2 3; do
  check_response "$(approval_http /confirm/submit "${SUBMIT_FIELDS[@]}")"
  [ -z "$RESULT" ] || break
  [ "$attempt" = 3 ] || sleep 1
done
if [ -z "$RESULT" ]; then
  echo "审批提交结果未知，已请求取消（request_id=$REQUEST_ID）" >&2
  approval_cancel
  exit 1
fi

WAIT_LIMIT=${DSH_CONFIRM_TIMEOUT_SECONDS:-700}
POLL_INTERVAL=${DSH_CONFIRM_POLL_INTERVAL:-1}
case "$WAIT_LIMIT" in ''|*[!0-9]*) WAIT_LIMIT=700 ;; esac
[ "$WAIT_LIMIT" -ge 1 ] 2>/dev/null && [ "$WAIT_LIMIT" -le 720 ] 2>/dev/null || WAIT_LIMIT=700
case "$POLL_INTERVAL" in ''|*[!0-9]*) POLL_INTERVAL=1 ;; esac
[ "$POLL_INTERVAL" -ge 1 ] 2>/dev/null && [ "$POLL_INTERVAL" -le 5 ] 2>/dev/null || POLL_INTERVAL=1
START_TIME=$(date +%s)
while :; do
  check_response "$(approval_http /confirm/status "${OWNER_FIELDS[@]}")"
  NOW=$(date +%s)
  if [ $((NOW - START_TIME)) -ge "$WAIT_LIMIT" ]; then
    echo "审批等待超时，已取消请求: $REQUEST_ID" >&2
    approval_cancel
    trap - INT TERM HUP
    exit 1
  fi
  sleep "$POLL_INTERVAL"
done
