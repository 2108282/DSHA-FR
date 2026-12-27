#!/bin/bash
# 用法：dsh-confirm.sh [--force|--guard] <命令...>
# --guard: 终端已判危，服务仍负责动态开关、免审租约及主对话授权校验。

is_whitelisted_path() {
  local target="$1"
  [ -z "$target" ] && return 1
  if [ "$target" = "/root/.dsh/.auth_lease" ]; then return 0; fi
  local p
  p="$(realpath -m "$target" 2>/dev/null || echo "$target")"
  case "$p" in
    /|/root|/root/|/root/workspaces|/root/workspaces/|/sdcard|/sdcard/|/sdcard/Download|/sdcard/Download/|/sdcard/Download/DSHA|/sdcard/Download/DSHA/|/storage/emulated/0|/storage/emulated/0/|/storage/emulated/0/Download/DSHA|/storage/emulated/0/Download/DSHA/|/data/adb/dsha/rootfs/root/workspaces|/data/adb/dsha/rootfs/root/workspaces/|/data/adb/dsha/rootfs/root/内部存储|/data/adb/dsha/rootfs/root/内部存储/|/root/内部存储|/root/内部存储/|/tmp|/tmp/) return 1 ;;
  esac
  case "$p" in
    /root/workspaces/*|/data/adb/dsha/rootfs/root/workspaces/*|/sdcard/Download/DSHA/*|/storage/emulated/0/Download/DSHA/*|/root/内部存储/*|/data/adb/dsha/rootfs/root/内部存储/*|/tmp/*|/sdcard/Download/*.png|/sdcard/Download/*.jpg|/sdcard/Download/*.jpeg|/sdcard/Download/*.tmp|/storage/emulated/0/Download/*.png|/storage/emulated/0/Download/*.jpg|/storage/emulated/0/Download/*.jpeg|/storage/emulated/0/Download/*.tmp) return 0 ;;
  esac
  return 1
}

is_safe_cleanup() {
  local c="$1" arg
  local cmd_name="${c%% *}"
  case "$cmd_name" in rm|unlink|rmdir) ;; *) return 1 ;; esac
  local has_target=0
  for arg in $c; do
    case "$arg" in rm|unlink|rmdir|-f|-v|-i|-I|--force|--verbose|--interactive|-r|-R|-rf|-fr|-rfi|-rif|-fir|-fRi|-Rfi|-frI|-rI|-Ir|--recursive|--one-file-system) continue ;; -*) return 1 ;; esac
    has_target=1
    is_whitelisted_path "$arg" || return 1
  done
  [ "$has_target" -eq 1 ]
}

FORCE=0
CATEGORY="danger_command"
CUSTOM_REQUEST_ID=""
while [ $# -gt 0 ]; do
  case "$1" in
    --force) FORCE=1; shift ;;
    --guard) FORCE=2; shift ;;
    --category) [ $# -ge 2 ] || { echo "已拒绝: --category 缺少参数" >&2; exit 1; }; CATEGORY="$2"; shift 2 ;;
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
CMD="$*"
# force=1 or privileged categories bypass this local cleanup shortcut and are always validated by the service.
if [ "$CATEGORY" = "danger_command" ] && [ "$FORCE" != 1 ] && is_safe_cleanup "$CMD"; then exit 0; fi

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
      curl -sS --max-time 5 -G "http://127.0.0.1:3095$endpoint" "${args[@]}" -H "X-Token: $TOKEN" 2>/dev/null
      ;;
    python3)
      python3 -c '
import sys, urllib.parse, urllib.request
endpoint, token = sys.argv[1], sys.argv[2]
params = dict(item.split("=", 1) for item in sys.argv[3:])
url = "http://127.0.0.1:3095" + endpoint + "?" + urllib.parse.urlencode(params)
req = urllib.request.Request(url, headers={"X-Token": token})
try:
    with urllib.request.urlopen(req, timeout=5) as r: sys.stdout.write(r.read().decode("utf-8", "replace"))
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

approval_result() {
  # Capture the complete result string, including legacy parenthetical suffixes.
  printf '%s' "$1" | sed -n 's/^[[:space:]]*{[^{}]*"result"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n 1
}
approval_protocol() {
  printf '%s' "$1" | sed -n 's/^[[:space:]]*{[^{}]*"protocol"[[:space:]]*:[[:space:]]*2[[:space:]]*[,}].*/2/p' | head -n 1
}
approval_cancel() {
  [ -n "$REQUEST_ID" ] || return 0
  approval_http /confirm/cancel "request_id=$REQUEST_ID" "root_session_id=$ROOT_SESSION_ID" "session_id=$SESSION_ID" >/dev/null 2>&1 || true
}
trap 'approval_cancel; exit 1' INT TERM HUP

SUBMIT_FIELDS=("request_id=$REQUEST_ID" "cmd=$CMD" "force=$FORCE" "category=$CATEGORY" "root_session_id=$ROOT_SESSION_ID" "session_id=$SESSION_ID" "conversation_title=$CONVERSATION_TITLE" "agent_title=$AGENT_TITLE")
ACCEPTED=0
RESULT=
# Same ID and byte-for-byte payload on retries; never switch ports or mint a replacement ID.
for attempt in 1 2 3; do
  RESPONSE=$(approval_http /confirm/submit "${SUBMIT_FIELDS[@]}")
  if [ -n "$RESPONSE" ] && [ "$(approval_protocol "$RESPONSE")" != 2 ]; then
    echo "审批协议不兼容；请升级 App，拒绝未经 protocol:2 确认的响应" >&2
    approval_cancel
    trap - INT TERM HUP
    exit 1
  fi
  RESULT=$(approval_result "$RESPONSE")
  case "$RESULT" in
    YES) trap - INT TERM HUP; exit 0 ;;
    NO) echo "已拒绝: $CMD（用户在手机端拒绝了该操作）" >&2; trap - INT TERM HUP; exit 1 ;;
    QUEUED|SHOWING) ACCEPTED=1; break ;;
    POLICY_BLOCKED*|CANCELLED*|QUEUE_TIMEOUT*|CONFIRM_TIMEOUT*|QUEUE_FULL*|INVALID_REQUEST*|CONFLICT*|NOT_FOUND*|FORBIDDEN*|STOPPED*|FAILED*|UNAUTHORIZED*) echo "审批服务拒绝 $CMD: $RESULT" >&2; trap - INT TERM HUP; exit 1 ;;
    *)
      if [ -n "$RESPONSE" ]; then
        echo "审批协议不兼容或响应无效；请升级 App，已失败关闭: $RESPONSE" >&2
        approval_cancel
        trap - INT TERM HUP
        exit 1
      fi
      sleep 1
      ;;
  esac
done
if [ "$ACCEPTED" != 1 ]; then
  echo "审批提交结果未知；为避免重复执行，已关闭请求（request_id=$REQUEST_ID）" >&2
  approval_cancel
  trap - INT TERM HUP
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
  RESPONSE=$(approval_http /confirm/status "request_id=$REQUEST_ID" "root_session_id=$ROOT_SESSION_ID" "session_id=$SESSION_ID")
  if [ -n "$RESPONSE" ] && [ "$(approval_protocol "$RESPONSE")" != 2 ]; then
    echo "审批协议不兼容；请升级 App，拒绝未经 protocol:2 确认的响应" >&2
    approval_cancel
    trap - INT TERM HUP
    exit 1
  fi
  RESULT=$(approval_result "$RESPONSE")
  case "$RESULT" in
    YES) trap - INT TERM HUP; exit 0 ;;
    NO) echo "已拒绝: $CMD（用户在手机端拒绝了该操作）" >&2; trap - INT TERM HUP; exit 1 ;;
    QUEUED|SHOWING|'') ;;
    POLICY_BLOCKED*|CANCELLED*|QUEUE_TIMEOUT*|CONFIRM_TIMEOUT*|QUEUE_FULL*|INVALID_REQUEST*|CONFLICT*|NOT_FOUND*|FORBIDDEN*|STOPPED*|FAILED*|UNAUTHORIZED*) echo "审批失败关闭: $RESULT ($CMD)" >&2; trap - INT TERM HUP; exit 1 ;;
    *)
      if [ -n "$RESPONSE" ]; then
        echo "审批协议不兼容或响应无效；请升级 App，已失败关闭: $RESPONSE" >&2
        approval_cancel
        trap - INT TERM HUP
        exit 1
      fi
      ;;
  esac
  NOW=$(date +%s)
  if [ $((NOW - START_TIME)) -ge "$WAIT_LIMIT" ]; then
    echo "审批等待超时，已取消请求: $REQUEST_ID" >&2
    approval_cancel
    trap - INT TERM HUP
    exit 1
  fi
  sleep "$POLL_INTERVAL"
done
