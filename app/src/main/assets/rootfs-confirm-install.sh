#!/bin/bash
# 安装 rootfs 危险命令确认包装器（DSHA 安全）
# 包装器：DSH_CONFIRM=1 时危险命令先确认（App 弹窗 / 终端交互），否则直接放行（安装流程不受影响）
set -e
DSH_BIN=/root/dsh-bin
mkdir -p "$DSH_BIN"

cat > /root/dsh-confirm.sh <<'EOF'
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

EOF
chmod +x /root/dsh-confirm.sh

# 生成可由 shell 显式 source 的函数级守卫 /root/dsh-guard.sh。
# 不用 BASH_ENV —— 它会污染插件初始化时的子 shell，导致 dsh web 加载插件失败。
# 函数优先于 PATH 查找，PATH 被覆盖/哈希缓存都无法绕过命令名拦截
cat > /root/dsh-guard-policy.sh <<'POLICY_EOF'
# DSHA-GUARD-V13: shared by function and PATH guards; no child process on flag reads.
# 作用域仅限 agent 发起的模型 shell 调用，不得扩散到全环境：
#  - DSH_SHELL 由 DSH 核心的 shellEnv 每次调用时注入，只贴给 model 的 bash/pwsh 执行，
#    不继承给 pnpm、插件、start.sh/stop.sh 等程序派生的子进程 —— 唯一可靠的判据。
#  - DSH_CONFIRM 是 start.sh 传给 node 主进程的进程级变量，会继承给上述所有子进程，
#    用它判危会让插件安装和系统清理脚本一起弹窗，故不参与判定。
#  - .guard_enabled 是 App 的开关，只做减法（写 0 才关），不能让守卫在无 DSH_SHELL 时激活。
__dsha_guard_active() {
  [ "${DSH_SHELL:-0}" = 1 ] || return 1
  local value
  if [ -e /root/.dsh/.guard_enabled ]; then
    value=''
    IFS= read -r value < /root/.dsh/.guard_enabled || :
    [ "$value" = 0 ] && return 1
  fi
  return 0
}
__dsha_critical_path() {
  local target="$1" path
  [ -n "$target" ] || return 1
  target="$(/usr/bin/realpath -m -- "$target" 2>/dev/null)" || return 1
  for path in /root/.dsh /usr/local/lib/node_modules /usr/local/bin /etc /usr/lib /system /data/data; do
    case "$target" in "$path"|"$path"/*) return 0 ;; esac
    # Moving an ancestor also moves its protected descendants.
    case "$path/" in "${target%/}/"*) return 0 ;; esac
  done
  return 1
}
__dsha_needs_confirm() {
  local name="$1" arg
  shift
  __dsha_guard_active || return 1
  case "$name" in
    mv)
      for arg in "$@"; do
        case "$arg" in --target-directory=*) arg="${arg#*=}" ;; -t?*) arg="${arg#-t}" ;; -*) continue ;; esac
        __dsha_critical_path "$arg" && return 0
      done
      return 1 ;;
    find)
      for arg in "$@"; do
        case "$arg" in -delete|-exec|-execdir|-ok|-okdir) return 0 ;; esac
      done
      return 1 ;;
    *) return 0 ;;
  esac
}
__dsha_adb_danger() {
  local arg found=0 text=''
  __dsha_guard_active || return 1
  for arg in "$@"; do
    [ "$found" = 1 ] && text="$text $arg"
    case "$arg" in shell|exec-out|exec-in) found=1 ;; esac
  done
  [ -n "$text" ] || return 1
  [[ "$text" =~ (^|[^a-z])(rm|rmdir|unlink|truncate|wipe|dd|mkfs|fdisk|format|reboot|shutdown|poweroff|halt)([^a-z]|$)|-delete|base64|\|[[:space:]]*(sh|bash)|eval|sh[[:space:]]+-c|toybox|pm[[:space:]]+clear|uninstall ]]
}
POLICY_EOF

cat > /root/dsh-guard.sh <<'EOF'
# DSHA-GUARD-V12: source repeatedly without stacking traps or changing BASH_ENV.
source /root/dsh-guard-policy.sh
__dsha_run_guarded() {
  local name="$1" executable="$2"
  shift 2
  if __dsha_needs_confirm "$name" "$@"; then
    if [ "$name" = mv ]; then /root/dsh-confirm.sh --guard "$name $*" || return 1
    else /root/dsh-confirm.sh "$name $*" || return 1; fi
  fi
  "$executable" "$@"
}
rm() { __dsha_run_guarded rm /usr/bin/rm "$@"; }
rmdir() { __dsha_run_guarded rmdir /usr/bin/rmdir "$@"; }
unlink() { __dsha_run_guarded unlink /usr/bin/unlink "$@"; }
truncate() { __dsha_run_guarded truncate /usr/bin/truncate "$@"; }
find() { __dsha_run_guarded find /usr/bin/find "$@"; }
dd() { __dsha_run_guarded dd /usr/bin/dd "$@"; }
mkfs() { __dsha_run_guarded mkfs /usr/sbin/mkfs "$@"; }
mkfs.ext4() { __dsha_run_guarded mkfs.ext4 /usr/sbin/mkfs.ext4 "$@"; }
mkfs.vfat() { __dsha_run_guarded mkfs.vfat /usr/sbin/mkfs.vfat "$@"; }
fdisk() { __dsha_run_guarded fdisk /usr/sbin/fdisk "$@"; }
reboot() { __dsha_run_guarded reboot /usr/sbin/reboot "$@"; }
shutdown() { __dsha_run_guarded shutdown /usr/sbin/shutdown "$@"; }
halt() { __dsha_run_guarded halt /usr/sbin/halt "$@"; }
poweroff() { __dsha_run_guarded poweroff /usr/sbin/poweroff "$@"; }
wipe() { __dsha_run_guarded wipe /usr/sbin/wipe "$@"; }
mv() { __dsha_run_guarded mv /usr/bin/mv "$@"; }
adb() {
  if __dsha_adb_danger "$@"; then /root/dsh-confirm.sh "adb $*" || return 1; fi
  # The PATH wrapper performs the same check; call the real binary only once.
  if [ -x /root/.dsh-real/adb ]; then /root/.dsh-real/adb "$@"; else command adb "$@"; fi
}
nsenter() {
  /root/dsh-bin/nsenter "$@"
}
# Lex only redirection operands, never eval the command. Quoted text containing '>'
# is data. >, >| and &> overwrite; >> appends and >& duplicates descriptors.
# Simple $var/${var} operands are resolved with indirect expansion, never eval.
__dsha_guard_redirection() {
  local __dsha_text="$1" __dsha_i=0 __dsha_ch __dsha_quote='' __dsha_word='' __dsha_target=0 __dsha_escaped=0 __dsha_var __dsha_rest
  [[ "$__dsha_text" == *'>'* ]] || return 0
  [[ "$__dsha_text" != '[['* ]] || return 0
  __dsha_guard_active || return 0
  while (( __dsha_i < ${#__dsha_text} )); do
    __dsha_ch="${__dsha_text:__dsha_i:1}"
    ((__dsha_i+=1))
    if [ "$__dsha_escaped" = 1 ]; then __dsha_word+="$__dsha_ch"; __dsha_escaped=0; continue; fi
    if [ "$__dsha_ch" = '\' ] && [ "$__dsha_quote" != "'" ]; then __dsha_escaped=1; continue; fi
    if [ -n "$__dsha_quote" ]; then
      if [ "$__dsha_ch" = "$__dsha_quote" ]; then __dsha_quote=''; continue; fi
    else
      case "$__dsha_ch" in
        "'"|'"') __dsha_quote="$__dsha_ch"; continue ;;
        '>')
          if [ "$__dsha_target" = 1 ] && __dsha_critical_path "$__dsha_word"; then
            /root/dsh-confirm.sh --guard "$__dsha_text"; return $?
          fi
          __dsha_word=''; __dsha_target=1
          case "${__dsha_text:__dsha_i:1}" in '>'|'&') __dsha_target=0; ((__dsha_i+=1)) ;; '|') ((__dsha_i+=1)) ;; esac
          continue ;;
        ' '|$'\t'|$'\n'|';'|'|'|'&'|'<'|')'|'(')
          if [ "$__dsha_target" = 1 ] && [ -n "$__dsha_word" ]; then
            if __dsha_critical_path "$__dsha_word"; then /root/dsh-confirm.sh --guard "$__dsha_text"; return $?; fi
            __dsha_target=0
          fi
          __dsha_word=''; continue ;;
      esac
    fi
    if [ "$__dsha_target" = 1 ] && [ "$__dsha_ch" = '$' ] && [ "$__dsha_quote" != "'" ]; then
      __dsha_rest="${__dsha_text:__dsha_i}"
      if [[ "$__dsha_rest" =~ ^\{([a-zA-Z_][a-zA-Z_0-9]*)\} ]]; then
        __dsha_var="${BASH_REMATCH[1]}"; __dsha_word+="${!__dsha_var-}"; ((__dsha_i+=${#__dsha_var}+2)); continue
      elif [[ "$__dsha_rest" =~ ^([a-zA-Z_][a-zA-Z_0-9]*) ]]; then
        __dsha_var="${BASH_REMATCH[1]}"; __dsha_word+="${!__dsha_var-}"; ((__dsha_i+=${#__dsha_var})); continue
      fi
    fi
    __dsha_word+="$__dsha_ch"
  done
  if [ "$__dsha_target" = 1 ] && __dsha_critical_path "$__dsha_word"; then
    /root/dsh-confirm.sh --guard "$__dsha_text"; return $?
  fi
  return 0
}
__dsha_guard_debug() {
  [[ "$1" == *'>'* ]] || return 0
  # Regex matching in the parser must not clobber the caller's BASH_REMATCH.
  local -a __dsha_saved_match=("${BASH_REMATCH[@]}")
  local __dsha_result=0
  __dsha_guard_redirection "$1" || __dsha_result=$?
  BASH_REMATCH=("${__dsha_saved_match[@]}")
  return "$__dsha_result"
}
# extdebug is required for a nonzero DEBUG result to skip the pending command.
# Bash suppresses DEBUG re-entry while its handler runs; do not untrap/retrap.
# Preserve an inherited DEBUG trap (bash hides non-inherited traps while sourcing).
if [ -z "$(trap -p DEBUG)" ] || [[ "$(trap -p DEBUG)" == *'__dsha_guard_debug'* ]]; then
  shopt -s extdebug
  trap '__dsha_guard_debug "$BASH_COMMAND"' DEBUG
fi
EOF
chmod +x /root/dsh-guard.sh


# adb 特殊包装：远端危险命令确认，与函数级守卫使用相同动态开关。
# 真实 adb 被移到 /root/.dsh-real/，绝对路径调用也命中包装器
cat > "$DSH_BIN/adb" <<'EOF2'
#!/bin/bash
SELF=$(basename "$0")
REAL=""
for p in /root/.dsh-real /usr/local/bin /usr/bin /bin /system/bin /data/data/com.termux/files/usr/bin; do
  # 只需排除「自己」，不能顺手排除 /root/.dsh-real/adb —— 那恰好是真实 adb 的标准存放位置，
  # 排掉之后只能靠后面的 ls 兜底，兜不到就直接报「找不到真实 adb」
  if [ -x "$p/$SELF" ] && [ "$p/$SELF" != "$0" ]; then REAL="$p/$SELF"; break; fi
done
[ -z "$REAL" ] && REAL=$(ls /root/.dsh-real/adb /usr/local/bin/adb /usr/bin/adb /system/bin/adb 2>/dev/null | head -1)
if [ -z "$REAL" ]; then
  REAL=$(PATH=/usr/local/bin:/usr/bin:/bin:/system/bin command -v "$SELF" 2>/dev/null | grep -v "^$DSH_BIN" | head -1)
fi
if [ -z "$REAL" ]; then
  echo "找不到真实 $SELF：rootfs 里没装它（App 的 ADB 功能走 Android 侧，不依赖这个）。" >&2
  echo "想看系统日志可以直接用 /system/bin/logcat" >&2
  exit 127
fi
source /root/dsh-guard-policy.sh
if __dsha_adb_danger "$@"; then
  /root/dsh-confirm.sh "adb $*" || exit 1
fi
exec "$REAL" "$@"
EOF2
chmod +x "$DSH_BIN/adb"

# 把真实 adb 藏到 /root/.dsh-real/（幂等：已藏过则跳过）
REAL_ADB=$(command -v adb 2>/dev/null | grep -v dsh-bin | head -1)
if [ -n "$REAL_ADB" ] && [ ! -e /root/.dsh-real/adb ]; then
  mkdir -p /root/.dsh-real
  mv "$REAL_ADB" /root/.dsh-real/adb 2>/dev/null || true
fi

for C in rm rmdir unlink truncate dd mkfs mkfs.ext4 mkfs.vfat fdisk reboot shutdown halt poweroff wipe find mv; do
cat > "$DSH_BIN/$C" <<'EOF2'
#!/bin/bash
SELF=${0##*/}
REAL=""
for p in /usr/local/bin /usr/bin /bin /usr/sbin /sbin; do
  if [ -x "$p/$SELF" ] && [ "$p/$SELF" != "$0" ]; then REAL="$p/$SELF"; break; fi
done
if [ -z "$REAL" ]; then echo "找不到真实命令: $SELF" >&2; exit 127; fi
source /root/dsh-guard-policy.sh
if __dsha_needs_confirm "$SELF" "$@"; then
  if [ "$SELF" = mv ]; then /root/dsh-confirm.sh --guard "$SELF $*" || exit 1
  else /root/dsh-confirm.sh "$SELF $*" || exit 1; fi
fi
exec "$REAL" "$@"
EOF2
chmod +x "$DSH_BIN/$C"
done

echo "OK dsh-bin: $(ls "$DSH_BIN" | tr '\n' ' ')"
echo 12 > "$DSH_BIN/.version"
