#!/system/bin/sh
ROOTFS="/data/adb/dsha/rootfs"
RUN_DIR="/data/adb/dsha/run"
PID_FILE="$RUN_DIR/dsh.pid"
PORT_FILE="$RUN_DIR/port"
LOG_FILE="$RUN_DIR/dsh-web.log"
LOCAL_AUTH_FILE="$ROOTFS/root/.dsh/.auth_url"
LAN_CONFIG_JS="$ROOTFS/root/.dsh/dsha-lan-config.js"

PORT="3080"
TASKSET_CPUS=""
EXTRA_ARGS=""

# 兼容传统位置参数与标准 CLI 选项
while [ $# -gt 0 ]; do
    case "$1" in
        --port)
            PORT="$2"
            shift 2
            ;;
        --taskset)
            TASKSET_CPUS="$2"
            shift 2
            ;;
        [0-9]*)
            PORT="$1"
            shift
            if [ $# -gt 0 ] && [ -z "$TASKSET_CPUS" ] && case "$1" in [0-9,-]*) true ;; *) false ;; esac; then
                TASKSET_CPUS="$1"
                shift
            fi
            ;;
        *)
            EXTRA_ARGS="$EXTRA_ARGS $1"
            shift
            ;;
    esac
done

case "$PORT" in
    ''|*[!0-9]*) PORT=3080 ;;
esac

# 启动进度事件：供 APK 启动页实时渲染（与 DiagnosticLog 共用 [DSHA_STARTUP] 协议）
STARTUP_EVENT_FILE="$ROOTFS/root/.dsh/logs/startup-events.jsonl"
SEEN_EVENT_LINES=0
PLUGIN_EVENT_DONE=0
PLUGIN_PATCH_ENABLED=0

json_escape() {
    printf '%s' "$1" | tr '\r\n' '  ' | sed 's/\\/\\\\/g; s/"/\\"/g'
}

emit_step() {
    _id=$(json_escape "$1")
    _label=$(json_escape "$2")
    _status=$(json_escape "$3")
    _message=$(json_escape "$4")
    if [ -n "$_message" ]; then
        printf '[DSHA_STARTUP] {"type":"step","id":"%s","label":"%s","status":"%s","message":"%s"}\n' \
            "$_id" "$_label" "$_status" "$_message"
    else
        printf '[DSHA_STARTUP] {"type":"step","id":"%s","label":"%s","status":"%s"}\n' \
            "$_id" "$_label" "$_status"
    fi
}

# 把容器诊断插件写入的 [DSHA_STARTUP] 事件实时转发到 start.sh 标准输出
forward_startup_events() {
    [ -f "$STARTUP_EVENT_FILE" ] || return 0
    _total=$(wc -l < "$STARTUP_EVENT_FILE" 2>/dev/null | tr -d ' \r\n')
    case "$_total" in ''|*[!0-9]*) return 0 ;; esac
    if [ "$_total" -gt "$SEEN_EVENT_LINES" ]; then
        _events=$(sed -n "$((SEEN_EVENT_LINES + 1)),${_total}p" "$STARTUP_EVENT_FILE" 2>/dev/null | grep '^\[DSHA_STARTUP\] ' || true)
        if [ -n "$_events" ]; then
            printf '%s\n' "$_events"
            if printf '%s\n' "$_events" | grep -Eq '"id":"plugins".*"status":"(ok|fail)"'; then
                PLUGIN_EVENT_DONE=1
            fi
        fi
        SEEN_EVENT_LINES=$_total
    fi
}

mkdir -p "$RUN_DIR"
chmod 777 "$RUN_DIR" 2>/dev/null || true

# 1. 检查是否已经在运行
if [ -f "$PID_FILE" ]; then
    OLD_PID=$(cat "$PID_FILE" 2>/dev/null)
    if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then
        ACTUAL_PORT=$(cat "$PORT_FILE" 2>/dev/null | tr -d ' \n\r')
        case "$ACTUAL_PORT" in ''|*[!0-9]*) ;; *) PORT="$ACTUAL_PORT" ;; esac
        echo "STATUS:ALREADY_RUNNING PID:$OLD_PID PORT:$PORT"
        TOKEN_FILE="$ROOTFS/root/.dsh/.bridge_token"
        [ -s "$TOKEN_FILE" ] && echo "BRIDGE_TOKEN:$(cat "$TOKEN_FILE" 2>/dev/null)"
        if [ -f "$RUN_DIR/lan_enabled" ]; then
            [ -f "/data/adb/dsha/scripts/lan-proxy.sh" ] && sh "/data/adb/dsha/scripts/lan-proxy.sh" start >/dev/null 2>&1 || true
            [ -f "$RUN_DIR/lan-proxy.pid" ] && kill -0 "$(cat "$RUN_DIR/lan-proxy.pid" 2>/dev/null)" 2>/dev/null && echo "LAN_STATUS:RUNNING PORT:3081"
        fi
        if [ -s "$LOCAL_AUTH_FILE" ]; then
            cat "$LOCAL_AUTH_FILE"
            echo
        else
            grep -o "http://127\.0\.0\.1:[0-9]*/?token=[^ ]*" "$LOG_FILE" 2>/dev/null | tail -n 1
        fi
        exit 0
    fi
    rm -f "$PID_FILE"
fi
echo "$PORT" > "$PORT_FILE" 2>/dev/null || true

emit_step preflight "检查运行环境" running

# 2. 解除 Android 12+ 幽灵进程限制
/system/bin/device_config put activity_manager max_phantom_processes 2147483647 2>/dev/null

# 2.3 深度破除残留死锁：清理上次异常退出遗留的 stale .lock 文件，防止 atomic-write 写入超时卡死
rm -f "$ROOTFS/root/.dsh/"*.lock 2>/dev/null || true
rm -f "$ROOTFS/root/.dsh/."*.lock 2>/dev/null || true
rm -f "$ROOTFS/root/.dsh/.credentials.yaml.lock" 2>/dev/null || true

# 2.5 自动补齐 CA 根证书（不修改官方前端产物）
mkdir -p "$ROOTFS/etc/ssl/certs" "$ROOTFS/usr/lib/ssl" 2>/dev/null || true
if [ -f "$ROOTFS/usr/local/share/dsha/ca-certificates.crt" ]; then
    if [ ! -f "$ROOTFS/etc/ssl/certs/ca-certificates.crt" ]; then
        cp -f "$ROOTFS/usr/local/share/dsha/ca-certificates.crt" "$ROOTFS/etc/ssl/certs/ca-certificates.crt" 2>/dev/null || true
        chmod 644 "$ROOTFS/etc/ssl/certs/ca-certificates.crt" 2>/dev/null || true
    fi
    if [ ! -f "$ROOTFS/usr/lib/ssl/cert.pem" ]; then
        cp -f "$ROOTFS/usr/local/share/dsha/ca-certificates.crt" "$ROOTFS/usr/lib/ssl/cert.pem" 2>/dev/null || true
        chmod 644 "$ROOTFS/usr/lib/ssl/cert.pem" 2>/dev/null || true
    fi
fi

# 3. 挂载原生虚拟文件系统（基于 /proc/mounts 精准判重，杜绝挂载泄漏与层叠）
emit_step preflight "检查运行环境" ok
emit_step mounts "挂载容器文件系统" running
is_mounted() {
    local target="${1%/}"
    grep -q " $target " /proc/mounts 2>/dev/null || mountpoint -q "$target" 2>/dev/null
}

clean_umount() {
    local target="${1%/}"
    while grep -q " $target " /proc/mounts 2>/dev/null || mountpoint -q "$target" 2>/dev/null; do
        umount -l "$target" 2>/dev/null || break
    done
}

# 专用于 FUSE/外部存储的安全探活：同时校验内核设备号与子目录读取，防范挂载点缓存误判
is_storage_alive() {
    local target="${1%/}"
    local source="${2:-/storage/emulated/0}"
    if ! grep -q " $target " /proc/mounts 2>/dev/null; then
        return 1
    fi
    local host_dev=$(stat -c %d "$source" 2>/dev/null)
    local target_dev=$(stat -c %d "$target" 2>/dev/null)
    if [ -z "$host_dev" ] || [ -z "$target_dev" ] || [ "$host_dev" != "$target_dev" ]; then
        return 1
    fi
    timeout 1 ls -d "$target/Download" >/dev/null 2>&1
}

# 外部存储自愈挂载闭环：断开时自动解挂重建，健康时绝不重复挂载
mount_storage_safe() {
    local target="$1"
    local source="$2"

    if grep -q " $target " /proc/mounts 2>/dev/null; then
        if is_storage_alive "$target" "$source"; then
            return 0
        fi
        # 探测到 FUSE Socket 断开、设备号脱节或子目录打不开，强制解挂清理现场
        clean_umount "$target"
    fi

    mkdir -p "$target" 2>/dev/null
    mount -o bind "$source" "$target"
}

mount_if_needed() {
    local target="$1"
    shift
    if ! is_mounted "$target"; then
        mkdir -p "$target" 2>/dev/null
        mount "$@" "$target"
        # 严禁对 FUSE 文件系统（/sdcard、/storage）或虚拟设备（/dev）追加 remount，否则会导致 Android vold abort FUSE 连接引发热重启
        case "$target" in
            */sdcard*|*/storage*|*/dev*)
                ;;
            *)
                case "$*" in
                    *bind*)
                        mount -o remount,bind,noatime,nodiratime "$target" 2>/dev/null || true
                        ;;
                esac
                ;;
        esac
    fi
}

# 优化 rootfs 宿主挂载参数，消除访问时间写回损耗
mount -o remount,noatime,nodiratime "$ROOTFS" 2>/dev/null || true

mount_if_needed "$ROOTFS/dev" -o bind /dev

# 物理块设备隔离与挂载传播控制：
# 默认不穿透（mount --make-rslave）：阻断容器内部的 tmpfs 屏蔽反向传播至 Android 宿主，确保 KonaBess 等宿主工具正常工作；
# 若开启全局穿透标志（$RUN_DIR/block_guard_global == 1），则不执行 rslave，将屏蔽同步扩散至宿主全局。
GLOBAL_BLOCK_FLAG="$RUN_DIR/block_guard_global"
if [ -f "$GLOBAL_BLOCK_FLAG" ] && [ "$(cat "$GLOBAL_BLOCK_FLAG" 2>/dev/null)" = "1" ]; then
    # 全局穿透模式：保持 shared，不设 rslave
    :
else
    # 默认模式：阻断反向穿透，容器为从属挂载（适配 Android Toybox 与 Busybox 双语法）
    mount -o rslave none "$ROOTFS/dev" 2>/dev/null || /data/adb/ksu/bin/busybox mount --make-rslave "$ROOTFS/dev" 2>/dev/null || true
fi

mount_if_needed "$ROOTFS/dev/pts" -o bind /dev/pts
mkdir -p "$ROOTFS/dev/shm"
mount_if_needed "$ROOTFS/dev/shm" -t tmpfs tmpfs -o mode=1777,noatime,nodiratime

# 物理块设备防砖隔离（核心每次启动强制开启防护并重置状态，保障防砖安全）
mkdir -p "$ROOTFS/dev/block"
mount_if_needed "$ROOTFS/dev/block" -t tmpfs tmpfs -o ro,mode=000
if [ -f "$GLOBAL_BLOCK_FLAG" ] && [ "$(cat "$GLOBAL_BLOCK_FLAG" 2>/dev/null)" = "1" ]; then
    mkdir -p "/dev/block"
    mount_if_needed "/dev/block" -t tmpfs tmpfs -o ro,mode=000
else
    # 默认模式：阻断反向穿透，并确保宿主物理块设备完全解挂放行（彻底根治重启复发）
    clean_umount "/dev/block"
fi
echo "1" > "$RUN_DIR/block_guard_state" 2>/dev/null || true
rm -f "/data/data/com.dsha.fr/files/.block_guard_disabled" 2>/dev/null || true
mount_if_needed "$ROOTFS/proc" -t proc proc
mount_if_needed "$ROOTFS/sys" -t sysfs sysfs

# 挂载基础共享存储（由 storage-guard.sh 统一托管：默认仅挂 Download/DSHA，全局开关开启时再挂 /mnt/手机存储）
STORAGE_GUARD="/data/adb/dsha/scripts/storage-guard.sh"
[ -f "$STORAGE_GUARD" ] || STORAGE_GUARD="$(cd "$(dirname "$0")" && pwd)/storage-guard.sh"
if [ -f "$STORAGE_GUARD" ]; then
    sh "$STORAGE_GUARD" init-base >/dev/null 2>&1 || true
else
    mkdir -p "$ROOTFS/sdcard/Download/DSHA/工作区" "$ROOTFS/root" "$ROOTFS/mnt/手机存储" 2>/dev/null || true
    ln -sfn /sdcard/Download/DSHA "$ROOTFS/root/内部存储" 2>/dev/null || true
    ln -sfn /mnt/手机存储 "$ROOTFS/mnt/sdcard" 2>/dev/null || true
fi

# 挂载宿主字体目录至容器内，供给 DSH LibreOfficeKit WASM 引擎完整系统字库
if [ -d "/system/fonts" ]; then
    mkdir -p "$ROOTFS/usr/share/fonts/android" 2>/dev/null || true
    mount_if_needed "$ROOTFS/usr/share/fonts/android" -o bind /system/fonts
fi

emit_step mounts "挂载容器文件系统" ok

# 4. 修复 DNS 配置（若缺失则写入稳定公共 DNS）
mkdir -p "$ROOTFS/etc"
if [ ! -f "$ROOTFS/etc/resolv.conf" ] || [ ! -s "$ROOTFS/etc/resolv.conf" ]; then
    rm -f "$ROOTFS/etc/resolv.conf" 2>/dev/null || true
    cat << 'DNS_EOF' > "$ROOTFS/etc/resolv.conf"
nameserver 223.5.5.5
nameserver 119.29.29.29
nameserver 1.1.1.1
DNS_EOF
fi

emit_step guards "生成安全守卫与工具包装" running

# 5. 部署守护包装器与安全策略（按需生成，免除每次重复 I/O）
DSH_BIN="$ROOTFS/root/dsh-bin"
mkdir -p "$DSH_BIN"
mkdir -p "$ROOTFS/root/.dsh"
chmod 777 "$ROOTFS/root/.dsh" 2>/dev/null || true

TOKEN_FILE="$ROOTFS/root/.dsh/.bridge_token"
if [ ! -s "$TOKEN_FILE" ]; then
    tr -dc 'a-zA-Z0-9' < /dev/urandom 2>/dev/null | head -c 32 > "$TOKEN_FILE" 2>/dev/null || echo "dsha_$(date +%s%N)" > "$TOKEN_FILE"
fi
chmod 666 "$TOKEN_FILE" 2>/dev/null || true
CURRENT_TOKEN=$(cat "$TOKEN_FILE" 2>/dev/null)

# 写入确认交互脚本（支持 10 分钟临时免打扰租约、临时文件白名单放行与双端口兼容）
cat << 'CONFIRM_EOF' > "$ROOTFS/root/dsh-confirm.sh"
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
CONFIRM_EOF
chmod 755 "$ROOTFS/root/dsh-confirm.sh" 

# 每次启动更新守卫策略，旧 rootfs 也会升级；此处为原生 chroot 内路径。
cat << 'POLICY_EOF' > "$ROOTFS/root/dsh-guard-policy.sh"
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
cat << 'GUARD_EOF' > "$ROOTFS/root/dsh-guard.sh"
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
GUARD_EOF
chmod 755 "$ROOTFS/root/dsh-guard.sh"

# 注入 bashrc 自动加载
if ! grep -q "dsh-guard.sh" "$ROOTFS/root/.bashrc" 2>/dev/null; then
    echo '[ -f /root/dsh-guard.sh ] && source /root/dsh-guard.sh' >> "$ROOTFS/root/.bashrc"
fi

# PATH 级命令守卫包装：每次启动更新，保留模块递归跨挂载保护
# 针对 rm 注入专属的 --one-file-system 自动防护逻辑
cat << 'RM_WRAPPER_EOF' > "$DSH_BIN/rm"
#!/bin/bash
SELF="rm"
REAL="/bin/rm"
[ ! -x "$REAL" ] && REAL="/usr/bin/rm"

# 1. 递归删除（-r/-R/--recursive）自动追加 --one-file-system
IS_RECURSIVE=0
for arg in "$@"; do
  case "$arg" in
    -*r*|-*R*|--recursive) IS_RECURSIVE=1 ;;
  esac
done

if [ "$IS_RECURSIVE" = "1" ]; then
  case " $* " in
    *" --one-file-system "*) ;;
    *) set -- --one-file-system "$@" ;;
  esac
fi

# 2. 与函数级守卫共享动态开关
source /root/dsh-guard-policy.sh
if __dsha_needs_confirm "$SELF" "$@"; then
  if ! /root/dsh-confirm.sh "$SELF $*"; then
    echo "已拒绝: $SELF $*" >&2
    exit 1
  fi
fi

# 3. 执行真实命令并捕获跨设备跳过提示（纯文本输出）
ERR_LOG=$(mktemp 2>/dev/null || echo "/tmp/.rm_err_$$")
"$REAL" "$@" 2>"$ERR_LOG"
STATUS=$?

if [ -s "$ERR_LOG" ]; then
  cat "$ERR_LOG" >&2
  if grep -E -q "different device|different file system" "$ERR_LOG"; then
    echo "[DSHA 提示]: 检测到目标路径包含活动挂载目录，已安全跳过，请检查是否需要进一步手动卸载清理！" >&2
  fi
fi
"$REAL" -f "$ERR_LOG" 2>/dev/null || true
exit $STATUS
RM_WRAPPER_EOF
chmod 755 "$DSH_BIN/rm"

# find 保留移动端功耗保护，再按动态策略确认修改操作
cat << 'FIND_WRAPPER_EOF' > "$DSH_BIN/find"
#!/bin/bash
# DSHA 移动端性能与能耗守护拦截器：禁止全盘/大范围递归 find 扫盘
SELF=$(basename "$0")
REAL=""
for p in /usr/local/bin /usr/bin /bin /usr/sbin /sbin; do
  if [ -x "$p/$SELF" ] && [ "$p/$SELF" != "$0" ]; then REAL="$p/$SELF"; break; fi
done
[ -z "$REAL" ] && REAL=$(ls /usr/local/bin/$SELF /usr/bin/$SELF /bin/$SELF 2>/dev/null | grep -v "$0" | head -1)
if [ -z "$REAL" ]; then echo "找不到真实命令: $SELF" >&2; exit 127; fi

IS_DANGEROUS=0
HAS_MAXDEPTH=0
MAXDEPTH_VAL=999
PREV=""
PATHS=()

for arg in "$@"; do
  if [ "$PREV" = "-maxdepth" ]; then
    HAS_MAXDEPTH=1
    MAXDEPTH_VAL="$arg"
    PREV=""
    continue
  fi
  if [ "$arg" = "-maxdepth" ]; then
    PREV="-maxdepth"
    continue
  fi
  if [[ ! "$arg" =~ ^- ]] && [ "$arg" != "!" ] && [ "$arg" != "(" ] && [ "$arg" != ")" ]; then
    PATHS+=("$arg")
  fi
done

if [ ${#PATHS[@]} -eq 0 ]; then
  PATHS+=(".")
fi

for p in "${PATHS[@]}"; do
  ABS_P=""
  if [ "$p" = "." ]; then
    ABS_P="$PWD"
  elif [[ "$p" = /* ]]; then
    ABS_P="$p"
  else
    ABS_P="$PWD/$p"
  fi
  ABS_P="${ABS_P%/}"
  [ -z "$ABS_P" ] && ABS_P="/"

  # 检测是否为根目录、系统根或海量 FUSE 用户数据目录（含动态共享存储挂载点与别名）
  if [ "$ABS_P" = "/" ] || \
     [ "$ABS_P" = "/sdcard" ] || \
     [ "$ABS_P" = "/mnt/手机存储" ] || \
     [ "$ABS_P" = "/mnt/sdcard" ] || \
     [ "$ABS_P" = "/storage" ] || \
     [ "$ABS_P" = "/storage/emulated" ] || \
     [ "$ABS_P" = "/storage/emulated/0" ] || \
     [ "$ABS_P" = "/data" ] || \
     [ "$ABS_P" = "/data/adb" ]; then
    if [ "$HAS_MAXDEPTH" -eq 0 ] || [ "$MAXDEPTH_VAL" -gt 3 ]; then
      IS_DANGEROUS=1
      break
    fi
  fi
done

source /root/dsh-guard-policy.sh
# 全盘扫盘拦截与确认拦截共用同一开关（含 DSH_SHELL 作用域），
# 用户自己的终端不再被常驻拦截；agent 的 shell 调用仍会被拦下。
if [ "$IS_DANGEROUS" = 1 ] && __dsha_guard_active; then
  cat >&2 << 'EOF'
[POLICY_BLOCKED] 移动端功耗与性能安全拦截：
检测到试图对 Android 根目录、/sdcard 或 /mnt/手机存储（含 /mnt/sdcard）全盘执行无限制递归 find 扫描！
原因：手机端共享存储挂载于 FUSE 用户态文件系统，扫描数百 GB 海量文件会导致 CPU 持续满载、发热严重并引起整机系统卡死。

解决方案（请选择以下安全方式）：
  1. 优先使用 DSH 内置原生工具：glob（找文件）或 grep（搜内容，带 include 过滤）；
  2. 收敛检索范围：限定在当前工作区、/data/adb/dsha/ 或 /sdcard/Download/DSHA/ 等明确子目录；
  3. 若必须使用 find，请显式限制检索深度（例如加上 -maxdepth 2）；
  4. 如需在手机中查询图片/视频/音频，使用 Android 原生零 I/O 媒体库命令：
     content query --uri content://media/external/file --projection _data --where "_display_name LIKE '%name%'"
EOF
  exit 1
fi
if __dsha_needs_confirm find "$@"; then
  /root/dsh-confirm.sh "find $*" || exit 1
fi
exec "$REAL" "$@"
FIND_WRAPPER_EOF
chmod 755 "$DSH_BIN/find"

for C in rmdir unlink truncate dd mkfs mkfs.ext4 mkfs.vfat fdisk reboot shutdown halt poweroff wipe mv; do
cat << 'WRAPPER_EOF' > "$DSH_BIN/$C"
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
WRAPPER_EOF
chmod 755 "$DSH_BIN/$C"
done
echo 12 > "$DSH_BIN/.version"

# adb 包装也读取统一动态策略，已有 rootfs 不再保留静态环境开关版本。
cat << 'ADB_WRAPPER_EOF' > "$DSH_BIN/adb"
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
ADB_WRAPPER_EOF
chmod 755 "$DSH_BIN/adb"

# 容器内 nsenter 独立审批守卫（仅作用于 Chroot 容器内，绝不改动宿主 nsenter 或宿主 Root 权限）
mkdir -p "$ROOTFS/root/.dsh-real" 2>/dev/null || true
if [ -f "$ROOTFS/usr/bin/nsenter" ] && ! grep -q "DSHA-NSENTER-GUARD" "$ROOTFS/usr/bin/nsenter" 2>/dev/null; then
    cp -af "$ROOTFS/usr/bin/nsenter" "$ROOTFS/root/.dsh-real/nsenter" 2>/dev/null || true
    chmod 755 "$ROOTFS/root/.dsh-real/nsenter" 2>/dev/null || true
fi
cat << 'NSENTER_WRAPPER_EOF' > "$DSH_BIN/nsenter"
#!/bin/bash
# DSHA-NSENTER-GUARD: 容器内 nsenter 独立审批包装器（独立于普通危险命令开关）
REAL="/root/.dsh-real/nsenter"
if [ ! -x "$REAL" ]; then
  if [ -x /usr/bin/nsenter ] && ! grep -q "DSHA-NSENTER-GUARD" /usr/bin/nsenter 2>/dev/null; then
    REAL="/usr/bin/nsenter"
  else
    echo "找不到容器真实 nsenter 二进制" >&2
    exit 127
  fi
fi
if [ "${DSH_SHELL:-0}" = 1 ]; then
  /root/dsh-confirm.sh --category host_exec "nsenter $*" || exit 1
fi
exec "$REAL" "$@"
NSENTER_WRAPPER_EOF
chmod 755 "$DSH_BIN/nsenter"
if [ -x "$ROOTFS/root/.dsh-real/nsenter" ]; then
    cp -f "$DSH_BIN/nsenter" "$ROOTFS/usr/bin/nsenter" 2>/dev/null || true
    chmod 755 "$ROOTFS/usr/bin/nsenter" 2>/dev/null || true
fi

# 宿主 Android 命令穿透包装（统一走容器宿主操作 host_exec 独立审批，绝不绕过 nsenter 审批）
for HCMD in am pm cmd input screencap dumpsys getprop logcat; do
cat << HCMD_EOF > "$DSH_BIN/$HCMD"
#!/bin/bash
REAL_NSENTER="/root/.dsh-real/nsenter"
if [ ! -x "\$REAL_NSENTER" ]; then
  REAL_NSENTER="/usr/bin/nsenter"
fi
if [ "\${DSH_SHELL:-0}" = 1 ]; then
  /root/dsh-confirm.sh --category host_exec "$HCMD \$*" || exit 1
fi
exec "\$REAL_NSENTER" -t 1 -m /system/bin/$HCMD "\$@"
HCMD_EOF
chmod 755 "$DSH_BIN/$HCMD"
done

# 容器内共享存储按需挂载助手：状态查询 / 独立审批申请 / 临时解挂（经 3095 桥 + storage-guard.sh）
cat << 'STORAGE_CLI_EOF' > "$DSH_BIN/dsha-storage"
#!/bin/bash
# 用法：
#   dsha-storage status              查询当前共享存储真实挂载状态与剩余时间
#   dsha-storage mount [说明原因]    按需申请完整手机共享存储（/mnt/手机存储，单次10分钟）
#   dsha-storage release             提前解除当前临时挂载（不影响用户手动全局开关）
set -u

TOKEN=$(cat /root/.dsh/.bridge_token 2>/dev/null || true)
if [ -z "$TOKEN" ]; then
  echo "缺少 3095 桥鉴权令牌 (/root/.dsh/.bridge_token)" >&2
  exit 1
fi

bridge_get() {
  local endpoint="$1"; shift
  if command -v curl >/dev/null 2>&1; then
    local args=() pair
    while [ $# -gt 0 ]; do pair="$1"; args+=(--data-urlencode "$pair"); shift; done
    curl -sS --max-time 15 -G "http://127.0.0.1:3095$endpoint" "${args[@]}" -H "X-Token: $TOKEN" 2>/dev/null
  elif command -v python3 >/dev/null 2>&1; then
    python3 -c '
import sys, urllib.parse, urllib.request
endpoint, token = sys.argv[1], sys.argv[2]
params = dict(item.split("=", 1) for item in sys.argv[3:])
qs = ("?" + urllib.parse.urlencode(params)) if params else ""
req = urllib.request.Request("http://127.0.0.1:3095" + endpoint + qs, headers={"X-Token": token})
with urllib.request.urlopen(req, timeout=15) as r:
    sys.stdout.write(r.read().decode("utf-8", "replace"))
' "$endpoint" "$TOKEN" "$@" 2>/dev/null
  else
    node -e '
const http = require("http"); const [endpoint, token, ...items] = process.argv.slice(1);
const params = new URLSearchParams(); for (const item of items) { const i=item.indexOf("="); params.append(item.slice(0,i), item.slice(i+1)); }
const qs = params.toString() ? "?" + params.toString() : "";
const req=http.request({hostname:"127.0.0.1",port:3095,path:endpoint+qs,headers:{"X-Token":token},timeout:15000},res=>{let b="";res.on("data",x=>b+=x);res.on("end",()=>process.stdout.write(b));});
req.on("error",()=>{}); req.end();
' "$endpoint" "$TOKEN" "$@" 2>/dev/null
  fi
}

extract_result() {
  if command -v python3 >/dev/null 2>&1; then
    python3 -c 'import json,sys; d=json.loads(sys.stdin.read()); print(d.get("result",""))' 2>/dev/null
  else
    node -e 'const fs=require("fs"); const d=JSON.parse(fs.readFileSync(0,"utf8")); console.log(d.result||"");' 2>/dev/null
  fi
}

ACTION="${1:-status}"
shift 2>/dev/null || true

case "$ACTION" in
  status)
    RESP=$(bridge_get /app/storage/status)
    [ -n "$RESP" ] || { echo "无法连接 3095 设备桥" >&2; exit 1; }
    printf '%s' "$RESP" | extract_result
    ;;
  mount)
    ROOT_SESSION_ID=${DSH_APPROVAL_ROOT_SESSION_ID:-}
    SESSION_ID=${DSH_SESSION_ID:-}
    if [ -z "$ROOT_SESSION_ID" ] || [ -z "$SESSION_ID" ]; then
      echo "已拒绝: 共享存储挂载申请缺少有效会话标识（DSH_APPROVAL_ROOT_SESSION_ID / DSH_SESSION_ID）" >&2
      exit 1
    fi
    STATUS_TEXT=$(bridge_get /app/storage/status | extract_result)
    if printf '%s\n' "$STATUS_TEXT" | grep -q '^STATE=GLOBAL$' && printf '%s\n' "$STATUS_TEXT" | grep -q '^MOUNTED=1$'; then
      printf '%s\n' "$STATUS_TEXT"
      exit 0
    fi
    REASON="$*"
    REQUEST_ID=$(cat /proc/sys/kernel/random/uuid 2>/dev/null | tr 'A-F' 'a-f')
    case "$REQUEST_ID" in *-*) ;; *) REQUEST_ID="$(date +%s%N)-$$-${RANDOM}${RANDOM}" ;; esac
    DESC="挂载完整手机共享存储 /mnt/手机存储"
    [ -n "$REASON" ] && DESC="$DESC（原因：$REASON）"
    /root/dsh-confirm.sh --category storage_mount --request-id "$REQUEST_ID" "$DESC" || exit 1
    EXEC_RESP=$(bridge_get /app/storage/execute \
      "request_id=$REQUEST_ID" \
      "root_session_id=$ROOT_SESSION_ID" \
      "session_id=$SESSION_ID")
    [ -n "$EXEC_RESP" ] || { echo "共享存储挂载执行失败：3095 桥无响应" >&2; exit 1; }
    EXEC_TEXT=$(printf '%s' "$EXEC_RESP" | extract_result)
    printf '%s\n' "$EXEC_TEXT"
    if printf '%s\n' "$EXEC_TEXT" | grep -q '^MOUNTED=1$'; then
      exit 0
    fi
    exit 1
    ;;
  release)
    ROOT_SESSION_ID=${DSH_APPROVAL_ROOT_SESSION_ID:-}
    SESSION_ID=${DSH_SESSION_ID:-}
    if [ -z "$ROOT_SESSION_ID" ] || [ -z "$SESSION_ID" ]; then
      echo "已拒绝: 缺少有效会话标识" >&2
      exit 1
    fi
    RESP=$(bridge_get /app/storage/release "root_session_id=$ROOT_SESSION_ID" "session_id=$SESSION_ID")
    [ -n "$RESP" ] || { echo "无法连接 3095 设备桥" >&2; exit 1; }
    printf '%s' "$RESP" | extract_result
    ;;
  *)
    echo "Usage: $0 {status|mount [reason]|release}" >&2
    exit 1
    ;;
esac
STORAGE_CLI_EOF
chmod 755 "$DSH_BIN/dsha-storage"

# pnpm 安全包装器（多工作区白名单放行，非工作区禁止 build / run build）
cat << 'PNPM_EOF' > "$DSH_BIN/pnpm"
#!/bin/bash
# DSHA: 仅允许在工作区执行 pnpm build / pnpm run build，非工作区一律禁止

REAL_PNPM="/usr/local/bin/node /usr/local/lib/dsha-pnpm/bin/pnpm.cjs"

in_workspace() {
  local p="$(pwd)"
  local rp
  rp="$(realpath "$p" 2>/dev/null || pwd -P 2>/dev/null || echo "$p")"
  case "$p" in
    /sdcard/Download/DSHA/工作区*|/storage/emulated/0/Download/DSHA/工作区*|/root/workspaces*|/data/adb/dsha/rootfs/root/workspaces*) return 0 ;;
  esac
  case "$rp" in
    /sdcard/Download/DSHA/工作区*|/storage/emulated/0/Download/DSHA/工作区*|/root/workspaces*|/data/adb/dsha/rootfs/root/workspaces*) return 0 ;;
  esac
  return 1
}

# 仅精确判定 build 与 run build
if [ "$1" = "build" ] || ([ "$1" = "run" ] && [ "$2" = "build" ]); then
  if ! in_workspace; then
    echo "❌ [DSHA 拦截] 已禁止运行 pnpm $*：仅允许在工作区执行编译！" >&2
    exit 1
  fi
fi

# 在工作区内的编译命令，以及其他所有命令完全原样放行
exec $REAL_PNPM "$@"
PNPM_EOF
chmod 755 "$DSH_BIN/pnpm"

emit_step guards "生成安全守卫与工具包装" ok
emit_step patches "准备启动补丁与日志" running

# 清空旧日志：实体放在容器内，宿主 run 路径通过软链访问同一文件。
# 旧版容器内绝对宿主路径软链在 chroot 中无法解析，先只移除该软链。
mkdir -p "$ROOTFS/root"
if [ -L "$ROOTFS/root/dsh-web.log" ]; then
    rm -f "$ROOTFS/root/dsh-web.log" || exit 1
fi
> "$ROOTFS/root/dsh-web.log" || exit 1
rm -f "$LOG_FILE" || exit 1
ln -s "$ROOTFS/root/dsh-web.log" "$LOG_FILE" || exit 1

# 确保本机极速低功耗心跳与轮询补丁就绪（彻底抑制 client-hmr 500ms 磁盘轮询与 skill-filesystem 轮询）
mkdir -p "$ROOTFS/root/.dsh" 2>/dev/null || true
mkdir -p "$ROOTFS/root/.agents/skills" 2>/dev/null || true
cat << 'HB_EOF' > "$ROOTFS/root/.dsh/heartbeat-patch.yml"
- id: typert-gateway
  config:
    websocketHeartbeatIntervalMs: 2147483647
- id: client-hmr
  config:
    pollIntervalMs: 2147483647
- id: skill-filesystem
  config:
    watch: false
    watchPollIntervalMs: 2147483647
HB_EOF
chmod 600 "$ROOTFS/root/.dsh/heartbeat-patch.yml" 2>/dev/null || true

PATCH_ARG=""
if [ -f "$ROOTFS/root/.dsh/heartbeat-patch.yml" ]; then
    PATCH_ARG="--patch /root/.dsh/heartbeat-patch.yml"
fi

# 5.8 部署手机操控 MCP 转发器 (relay.cjs) 与 Cordis 叠加补丁 (phone.patch.yml)
mkdir -p "$ROOTFS/opt/dsh-app/phone" "$ROOTFS/var/lib/dsh-app/phone" "$ROOTFS/root/.dsh/profiles/web/node_modules/@deepseek-ai" "$ROOTFS/usr/local/lib/node_modules/@deepseek-ai" 2>/dev/null || true
ln -sfn /usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai/dsh-mcp-client "$ROOTFS/root/.dsh/profiles/web/node_modules/@deepseek-ai/dsh-mcp-client" 2>/dev/null || true
ln -sfn /usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai/dsh-mcp-client "$ROOTFS/usr/local/lib/node_modules/@deepseek-ai/dsh-mcp-client" 2>/dev/null || true
chmod 700 "$ROOTFS/var/lib/dsh-app/phone" 2>/dev/null || true
cat << 'PHONE_RELAY_EOF' > "$ROOTFS/opt/dsh-app/phone/relay.cjs"
#!/usr/bin/env node
'use strict'
const fs = require('fs')
const net = require('net')

const CONFIG = process.argv[2] || '/var/lib/dsh-app/phone/bridge.json'
function say (line) { try { process.stderr.write('[phone-relay] ' + line + '\n') } catch (e) {} }

let cfg
try {
  cfg = JSON.parse(fs.readFileSync(CONFIG, 'utf8'))
} catch (e) {
  say('phone control is not available (' + CONFIG + ': ' + (e.code || e.message) + ')')
  process.exit(1)
}
const targets = []
if (typeof cfg.abstract === 'string' && cfg.abstract) targets.push({ path: '\0' + cfg.abstract, what: 'unix @' + cfg.abstract })
if (Number.isInteger(cfg.tcpPort) && cfg.tcpPort > 0) targets.push({ host: '127.0.0.1', port: cfg.tcpPort, what: 'tcp 127.0.0.1:' + cfg.tcpPort })

process.stdout.on('error', function (e) { process.exit(e.code === 'EPIPE' ? 0 : 1) })

function attempt (i) {
  if (i >= targets.length) { say('phone bridge unreachable'); process.exit(1) }
  const t = targets[i]
  const sock = net.connect(t.port ? { host: t.host, port: t.port } : { path: t.path })
  let up = false
  const timer = setTimeout(function () { sock.destroy(new Error('connect timeout')) }, 3000)
  sock.once('connect', function () {
    up = true
    clearTimeout(timer)
    if (sock.setNoDelay) sock.setNoDelay(true)
    sock.write(JSON.stringify({ dshPhone: 1, token: String(cfg.token || '') }) + '\n')
    process.stdin.pipe(sock)
    sock.pipe(process.stdout)
  })
  sock.on('error', function (e) {
    clearTimeout(timer)
    if (!up) { say(t.what + ': ' + (e.code || e.message)); attempt(i + 1); return }
    say('bridge connection error: ' + (e.code || e.message))
    process.exit(1)
  })
  sock.on('close', function () { if (up) process.exit(0) })
}
attempt(0)
PHONE_RELAY_EOF
chmod 644 "$ROOTFS/opt/dsh-app/phone/relay.cjs" 2>/dev/null || true

cat << 'PHONE_PATCH_EOF' > "$ROOTFS/opt/dsh-app/phone/phone.patch.yml"
- insert:
    - id: dsh-app-phone
      name: '@deepseek-ai/dsh-mcp-client'
      config:
        serverName: phone
        transport: stdio
        command: !!js process.execPath
        args:
          - /opt/dsh-app/phone/relay.cjs
          - /var/lib/dsh-app/phone/bridge.json
        toolCallTimeoutMs: 660000
        failOnStartupError: false
PHONE_PATCH_EOF
# Lite 会沿用用户的核心版本。只校验随该核心安装的公开 Config，不连接手机。
# 旧版可能原样透传未知字段，因此同时验证默认值；失败或超时保留原来的 eager 配置。
if [ ! -f "$RUN_DIR/phone_control_disabled" ] && [ ! -f "$RUN_DIR/phone_tools_eager" ] &&
    timeout 4 chroot "$ROOTFS" /usr/bin/env -i HOME=/root PATH=/usr/local/bin:/usr/bin:/bin /usr/local/bin/node -e '
        const { Config } = require("/usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai/dsh-mcp-client")
        const base = { serverName: "phone", transport: "stdio", command: process.execPath }
        const defaults = Config({ ...base })
        const lazy = Config({ ...base, toolLoading: "on-demand" })
        if (defaults.toolLoading !== "eager" || lazy.toolLoading !== "on-demand") process.exitCode = 1
    ' >/dev/null 2>&1; then
    printf '%s\n' '        toolLoading: on-demand' >> "$ROOTFS/opt/dsh-app/phone/phone.patch.yml"
fi
chmod 644 "$ROOTFS/opt/dsh-app/phone/phone.patch.yml" 2>/dev/null || true

# PTC 长等待兼容：只在当前 profile 的 ptc-runtime 没有用户自定义 config 时提高上限。
# 普通 run_code 默认仍为 120 秒；720 秒只是允许需要手机接管的调用显式申请更长预算。
PTC_PATCH_FILE="/opt/dsh-app/phone/ptc-runtime.patch.yml"
if [ ! -f "$RUN_DIR/phone_control_disabled" ] &&
    timeout 4 chroot "$ROOTFS" /usr/bin/env -i HOME=/root PATH=/usr/local/bin:/usr/bin:/bin /usr/local/bin/node -e '
        const a = "/usr/local/lib/node_modules/@deepseek-ai/dsh/package.json"
        const r = require("node:module").createRequire(a)
        const b = r("@deepseek-ai/dsh-app-boot")
        const n = "@deepseek-ai/dsh-ptc-runtime-node"
        const h = "/root/.dsh", d = h + "/profiles/web", k = "dsha"
        const manifest = b.readProfileManifest(k, d)
        const layers = manifest.dsh.profile.bundles.flatMap(id => {
            const p = b.resolveBundleDir(k, id, a, d)
            return b.bundlePatchPaths(p, b.readProfileManifest(k, p).dsh.bundle)
                .flatMap(file => b.loadOverlayPatches(k, file))
        })
        for (const p of [d, h]) layers.push(b.loadOptionalPatches(k, p + "/cordis.patch.yml") ?? [])
        const rows = b.composeEntries(layers).filter(x => x.id === "ptc-runtime")
        if (rows.length !== 1 || rows[0].name !== n || rows[0].disabled || rows[0].config != null) process.exit(1)
        const C = r(n).default.Config
        const old = C({}), next = C({ maxTimeoutMs: 720000 })
        if (old.timeoutMs !== 120000 || old.maxTimeoutMs !== 600000 ||
            next.timeoutMs !== 120000 || next.maxTimeoutMs !== 720000) process.exit(1)
    ' >/dev/null 2>&1; then
    # 按 ID 更新现有行；insert 会重复注册运行时。仅在本次写入成功时传给 DSH。
    if cat << 'PTC_PATCH_EOF' > "$ROOTFS$PTC_PATCH_FILE"
- id: ptc-runtime
  name: '@deepseek-ai/dsh-ptc-runtime-node'
  config:
    maxTimeoutMs: 720000
PTC_PATCH_EOF
    then
        chmod 644 "$ROOTFS$PTC_PATCH_FILE" 2>/dev/null || true
        PATCH_ARG="$PATCH_ARG --patch $PTC_PATCH_FILE"
    fi
fi

if [ -f "/data/data/com.dsha.fr/files/phone/bridge.json" ] && [ ! -f "$RUN_DIR/phone_control_disabled" ]; then
    cp -f "/data/data/com.dsha.fr/files/phone/bridge.json" "$ROOTFS/var/lib/dsh-app/phone/bridge.json" 2>/dev/null || true
    chmod 600 "$ROOTFS/var/lib/dsh-app/phone/bridge.json" 2>/dev/null || true
fi

if [ ! -f "$RUN_DIR/phone_control_disabled" ] && [ -f "$ROOTFS/opt/dsh-app/phone/phone.patch.yml" ]; then
    PATCH_ARG="$PATCH_ARG --patch /opt/dsh-app/phone/phone.patch.yml"
fi

# 内存防碎片治理：自适应检测 jemalloc，存在则定向注入 Node 主进程压制长时间挂机内存碎片
PRELOAD_OPT=""
if [ -f "$ROOTFS/usr/lib/aarch64-linux-gnu/libjemalloc.so.2" ]; then
    PRELOAD_OPT="LD_PRELOAD=/usr/lib/aarch64-linux-gnu/libjemalloc.so.2"
fi

# 5.9 核心 Bundle 完整性自愈锁：杜绝因误操作导致 @deepseek-ai/dsh-web-app 丢失而使启动器报未知参数
PKG_JSON="$ROOTFS/root/.dsh/profiles/web/package.json"
if [ -f "$PKG_JSON" ] && ! grep -q "@deepseek-ai/dsh-web-app" "$PKG_JSON" 2>/dev/null; then
    sed -i 's|"bundles": \[\s*|"bundles": \[\n        "@deepseek-ai/dsh-base",\n        "@deepseek-ai/dsh-web-app",\n|' "$PKG_JSON" 2>/dev/null || true
fi

# 动态 LAN 适配只接管外部地址公告/来源检查，身份仍由原生凭据提供。
# 3081 保持 wildcard 监听；切换 Wi-Fi 不重启 DSH，也不改变本机 3080 监听。
if [ -f "$LAN_CONFIG_JS" ] && [ -f "$ROOTFS/root/.dsh/dsha-lan-runtime.js" ] && [ -f "$ROOTFS/root/.dsh/dsha-lan.patch.yml" ]; then
    PATCH_ARG="$PATCH_ARG --patch /root/.dsh/dsha-lan.patch.yml"
fi
if [ -f "$ROOTFS/root/.dsh/dsha-startup-log.js" ] && [ -f "$ROOTFS/root/.dsh/dsha-startup.patch.yml" ]; then
    PATCH_ARG="$PATCH_ARG --patch /root/.dsh/dsha-startup.patch.yml"
    PLUGIN_PATCH_ENABLED=1
fi
# 独立 Host 监控，不覆盖底包通知插件。载荷不完整时不阻断启动；脚本缺少实时许可会拒绝自动冻结。
if [ -f "$ROOTFS/root/.dsh/dsha-freezer.patch.yml" ] && [ -f "$ROOTFS/root/.dsh/dsha-freezer.cjs" ] &&
    [ -f "$ROOTFS/root/.dsh/freezer-activity.cjs" ] && [ -f "$ROOTFS/root/.dsh/freezer-bridge.cjs" ]; then
    PATCH_ARG="$PATCH_ARG --patch /root/.dsh/dsha-freezer.patch.yml"
fi
mkdir -p "$ROOTFS/root/.dsh/logs" 2>/dev/null || true
: > "$STARTUP_EVENT_FILE" 2>/dev/null || true
rm -f "$LOCAL_AUTH_FILE" "$ROOTFS/root/.dsh/.launch_token" "$ROOTFS/root/.dsh/.lan_public_host" "$ROOTFS/root/.dsh/.lan_public_pid" "$ROOTFS/root/.dsh/.lan_native_pid" 2>/dev/null || true

emit_step patches "准备启动补丁与日志" ok
emit_step node "启动 DSH 主进程" running

# 6. 原生拉起 Node.js DSH Web 服务 (独立 Session 隔离 + SIGHUP 免疫，彻底根除孤儿进程组误杀)
cat << 'NODE_SUPERVISOR_EOF' > "$ROOTFS/root/.dsh/dsha-node-supervisor.sh"
#!/bin/sh
# DSH 主进程薄包装：记录真实 node PID 与退出码，信号透传，不改变 DSH 运行逻辑
NODE_PID_FILE="/root/.dsh/.dsh-node.pid"
EXIT_FILE="/root/.dsh/logs/last-exit.json"
mkdir -p /root/.dsh/logs 2>/dev/null || true
rm -f "$NODE_PID_FILE" "$EXIT_FILE" 2>/dev/null || true
"$@" &
child=$!
echo "$child" > "$NODE_PID_FILE" 2>/dev/null || true
trap 'kill -TERM "$child" 2>/dev/null' TERM INT HUP
wait "$child"
rc=$?
while kill -0 "$child" 2>/dev/null; do
    wait "$child"
    rc=$?
done
rm -f "$NODE_PID_FILE" 2>/dev/null || true
now=$(date +%s 2>/dev/null || echo 0)
printf '{"code":%s,"at":%s}\n' "$rc" "$now" > "$EXIT_FILE" 2>/dev/null || true
exit "$rc"
NODE_SUPERVISOR_EOF
chmod 755 "$ROOTFS/root/.dsh/dsha-node-supervisor.sh"
rm -f "$ROOTFS/root/.dsh/.dsh-node.pid" "$ROOTFS/root/.dsh/logs/last-exit.json" 2>/dev/null || true
trap '' HUP 2>/dev/null || true
chroot "$ROOTFS" /usr/bin/setsid /usr/bin/env -i \
    HOME=/root \
    USER=root \
    LOGNAME=root \
    PATH=/root/dsh-bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    SSL_CERT_FILE=/usr/lib/ssl/cert.pem \
    TERM=xterm-256color \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8 \
    DSH_CONFIRM=1 \
    DSH_BUNDLED_SKILL_DIR=/root/dsha-device-shell-guide/skills \
    NODE_PATH=/usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules \
    UV_THREADPOOL_SIZE=3 \
    $PRELOAD_OPT \
    nice -n 10 /bin/sh /root/.dsh/dsha-node-supervisor.sh /usr/local/bin/node --v8-pool-size=2 /usr/local/lib/node_modules/@deepseek-ai/dsh/lib/bin.js web $PATCH_ARG --no-open --port "$PORT" --host 127.0.0.1 $EXTRA_ARGS > "$LOG_FILE" 2>&1 &

SUPERVISOR_PID=$!
NEW_PID=""
for i in $(seq 1 50); do
    if [ -s "$ROOTFS/root/.dsh/.dsh-node.pid" ]; then
        NEW_PID=$(cat "$ROOTFS/root/.dsh/.dsh-node.pid" 2>/dev/null | tr -d ' \n\r')
        [ -n "$NEW_PID" ] && break
    fi
    kill -0 "$SUPERVISOR_PID" 2>/dev/null || break
    sleep 0.1
done
if [ -z "$NEW_PID" ] || ! kill -0 "$NEW_PID" 2>/dev/null; then
    _detail=$(tail -n 6 "$LOG_FILE" 2>/dev/null | tr '\n' ' ' | cut -c1-800)
    [ -n "$_detail" ] || _detail="无法拉起 DSH 主进程"
    emit_step node "启动 DSH 主进程" fail "$_detail"
    emit_step ready "等待服务就绪" fail "$_detail"
    echo "STATUS:FAILED"
    cat "$LOG_FILE"
    exit 1
fi
emit_step node "启动 DSH 主进程" ok "PID:$NEW_PID"
echo "$NEW_PID" > "$PID_FILE"
echo "$NEW_PID" > "$ROOTFS/root/.dsh/dsh.pid" 2>/dev/null || true
echo -800 > "/proc/$NEW_PID/oom_score_adj" 2>/dev/null || true

# 纳入系统后台 cpuctl 组（仅限制频率上限与能耗调度，绝对不覆盖/干预核心亲和性）
if [ -d "/dev/cpuctl/background" ]; then
    echo "$NEW_PID" > /dev/cpuctl/background/cgroup.procs 2>/dev/null || true
fi

# 尝试配置较低换页倾向；不锁页、不设置内存硬上限，具体效果取决于宿主内核
mkdir -p /dev/memcg/dsh 2>/dev/null || true
echo 0 > /dev/memcg/dsh/memory.swappiness 2>/dev/null || true
echo 1 > /dev/memcg/dsh/memory.anno_writeback_protected 2>/dev/null || true
echo "$NEW_PID" > /dev/memcg/dsh/cgroup.procs 2>/dev/null || true

# 确保进程进入根 cpuset，解除受限核心屏蔽，使后续 taskset 可以自由绑定任意 0-7 核心
if [ -f "/dev/cpuset/cgroup.procs" ]; then
    echo "$NEW_PID" > /dev/cpuset/cgroup.procs 2>/dev/null || true
fi

# 核心亲和性：100% 严格遵循用户在 APK 设置中配置的 Taskset（留空则不干预，由系统全核自由调度）
if [ -z "$TASKSET_CPUS" ]; then
    if [ -s "$RUN_DIR/taskset" ]; then
        TASKSET_CPUS=$(cat "$RUN_DIR/taskset" 2>/dev/null | tr -d ' \n\r')
    elif [ -s "$ROOTFS/root/.dsh/taskset" ]; then
        TASKSET_CPUS=$(cat "$ROOTFS/root/.dsh/taskset" 2>/dev/null | tr -d ' \n\r')
    fi
fi
if [ -n "$TASKSET_CPUS" ]; then
    chroot "$ROOTFS" /usr/bin/taskset -a -p -c "$TASKSET_CPUS" "$NEW_PID" >/dev/null 2>&1 || true
fi

# 7. 等待服务启动并提取鉴权 Token 链接（0.2s 极速轮询 300 次，就绪即刻返回，消除 1s 量子化延迟）
AUTH_URL=""
emit_step ready "等待服务就绪" running
for i in $(seq 1 300); do
    forward_startup_events
    # DSH 可能打印 3081 的公告地址；给 APK 的地址始终重新构造为本机 3080/自定义端口。
    ENTRY_URL=$(grep '^dsh web: http' "$LOG_FILE" 2>/dev/null | grep -o 'https\{0,1\}://[^ ]*/?token=[A-Za-z0-9_-]*' | tail -n 1)
    if [ -n "$ENTRY_URL" ] && [ -f "$LAN_CONFIG_JS" ]; then
        AUTH_URL=$(chroot "$ROOTFS" /usr/local/bin/node /root/.dsh/dsha-lan-config.js local-url "$PORT" "$ENTRY_URL" 2>/dev/null)
    else
        AUTH_URL=$(grep -o "http://127\.0\.0\.1:${PORT}/?token=[^ ]*" "$LOG_FILE" 2>/dev/null | tail -n 1)
    fi
    if [ -n "$AUTH_URL" ]; then
        break
    fi
    if ! kill -0 "$NEW_PID" 2>/dev/null; then
        forward_startup_events
        _exit_info=""
        if [ -f "$ROOTFS/root/.dsh/logs/last-exit.json" ]; then
            _exit_info=$(tr -d '\r\n' < "$ROOTFS/root/.dsh/logs/last-exit.json" 2>/dev/null)
        fi
        _tail=$(tail -n 6 "$LOG_FILE" 2>/dev/null | tr '\n' ' ' | cut -c1-800)
        _detail="进程已退出 ${_exit_info}${_tail:+：$_tail}"
        emit_step ready "等待服务就绪" fail "$_detail"
        if [ "$PLUGIN_EVENT_DONE" != "1" ]; then
            emit_step plugins "加载 DSH 插件" fail "$_detail"
        fi
        echo "STATUS:FAILED"
        cat "$LOG_FILE"
        exit 1
    fi
    sleep 0.2
done

if [ -n "$AUTH_URL" ]; then
    # 给容器诊断插件留一点时间把最后一批插件事件写入事件文件
    for i in 1 2 3; do
        sleep 0.2
        forward_startup_events
    done
    emit_step ready "等待服务就绪" ok "端口 $PORT"
    if [ "$PLUGIN_EVENT_DONE" != "1" ]; then
        if [ "$PLUGIN_PATCH_ENABLED" = "1" ]; then
            emit_step plugins "加载 DSH 插件" fail "插件加载状态未上报"
        else
            emit_step plugins "加载 DSH 插件" ok "核心已就绪"
        fi
    fi
else
    forward_startup_events
    emit_step ready "等待服务就绪" fail "未在日志中捕获到鉴权链接"
fi

echo "STATUS:STARTED PID:$NEW_PID PORT:$PORT"
# 核心启动完成：通过 Shell 广播通道通知常驻通知显示「大肥鱼运行中」
am broadcast -a com.deepseekharness.app.ACTION_CORE_STATE --ei state 1 -p com.dsha.fr >/dev/null 2>&1 || true
[ -n "$CURRENT_TOKEN" ] && echo "BRIDGE_TOKEN:$CURRENT_TOKEN"
emit_step helpers "启动辅助服务" running
HELPER_FAILED=0
HELPER_DETAIL=""
if [ -f "$RUN_DIR/lan_enabled" ]; then
    if [ -f "/data/adb/dsha/scripts/lan-proxy.sh" ]; then
        sh "/data/adb/dsha/scripts/lan-proxy.sh" start >/dev/null 2>&1 || true
    fi
    if [ -f "$RUN_DIR/lan-proxy.pid" ] && kill -0 "$(cat "$RUN_DIR/lan-proxy.pid" 2>/dev/null)" 2>/dev/null; then
        echo "LAN_STATUS:RUNNING PORT:3081"
        HELPER_DETAIL="局域网代理已启动"
    else
        HELPER_FAILED=1
        HELPER_DETAIL="局域网代理启动失败"
    fi
fi

# 联动闲置休眠模式守护
if [ -f "$RUN_DIR/idle_freeze_enabled" ]; then
    if [ -f "/data/adb/dsha/scripts/idle-freezer.sh" ]; then
        sh "/data/adb/dsha/scripts/idle-freezer.sh" start >/dev/null 2>&1 || true
    fi
    if [ -n "$HELPER_DETAIL" ]; then
        HELPER_DETAIL="$HELPER_DETAIL；闲置守护已启动"
    else
        HELPER_DETAIL="闲置守护已启动"
    fi
fi
if [ "$HELPER_FAILED" = "1" ]; then
    emit_step helpers "启动辅助服务" fail "$HELPER_DETAIL"
else
    [ -n "$HELPER_DETAIL" ] || HELPER_DETAIL="无附加辅助服务"
    emit_step helpers "启动辅助服务" ok "$HELPER_DETAIL"
fi

# 动态同步 KernelSU / Magisk 模块描述状态
for p_mod in "/data/adb/modules/dsha_native/module.prop" \
             "/data/adb/modules_update/dsha_native/module.prop"; do
    if [ -f "$p_mod" ]; then
        sed -i "s|^description=.*|description=[🟢 运行中 :${PORT}] DSH for chroot 核心模块|" "$p_mod" 2>/dev/null || true
    fi
done

if [ -n "$AUTH_URL" ]; then
    printf '%s' "$AUTH_URL" > "$LOCAL_AUTH_FILE" 2>/dev/null || true
    chmod 600 "$LOCAL_AUTH_FILE" 2>/dev/null || true
    LAUNCH_TOKEN=$(echo "$AUTH_URL" | sed -n 's/.*token=\([^ &]*\).*/\1/p')
    if [ -n "$LAUNCH_TOKEN" ]; then
        echo -n "$LAUNCH_TOKEN" > "$ROOTFS/root/.dsh/.launch_token" 2>/dev/null || true
        chmod 600 "$ROOTFS/root/.dsh/.launch_token" 2>/dev/null || true
    fi

    # 安全直投：将完整的鉴权 URL 与 Token 写入 DSHA 专属私有沙盒目录
    # 设为 600 权限并赋予 App 自身 UID，Android 内核 UID/SELinux 物理防御，其他任何 App 绝对无法越界访问
    APP_FILES="/data/data/com.dsha.fr/files"
    if [ -d "$APP_FILES" ]; then
        echo -n "$AUTH_URL" > "$APP_FILES/.auth_url" 2>/dev/null || true
        [ -n "$LAUNCH_TOKEN" ] && echo -n "$LAUNCH_TOKEN" > "$APP_FILES/.launch_token" 2>/dev/null || true
        chmod 600 "$APP_FILES/.auth_url" "$APP_FILES/.launch_token" 2>/dev/null || true
        APP_UID=$(stat -c '%u:%g' "$APP_FILES" 2>/dev/null)
        [ -n "$APP_UID" ] && chown "$APP_UID" "$APP_FILES/.auth_url" "$APP_FILES/.launch_token" 2>/dev/null || true
    fi

    echo "=========================================================="
    echo "进入 Web 鉴权链接 (直接在手机浏览器打开):"
    echo "$AUTH_URL"
    echo "=========================================================="
else
    echo "提示: 尚未在日志中捕获到 Token，后台仍正常启动中，日志见 $LOG_FILE"
fi
