#!/system/bin/sh
# DSHA-GUARD-EXECUTION-2
ROOTFS="/data/adb/dsha/rootfs"
RUN_DIR="/data/adb/dsha/run"
PID_FILE="$RUN_DIR/dsh.pid"
START_PID_FILE="$RUN_DIR/start.pid"
CANCEL_FILE="$RUN_DIR/start.cancel"
NODE_PID_FILE_HOST="$ROOTFS/root/.dsh/.dsh-node.pid"
PORT_FILE="$RUN_DIR/port"
LOG_FILE="$RUN_DIR/dsh-web.log"
SUPERVISOR_PID=""
NEW_PID=""
ABORTING_START=0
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

cleanup_start_pid() {
    if [ -f "$START_PID_FILE" ] && [ ! -L "$START_PID_FILE" ]; then
        _spid=$(cat "$START_PID_FILE" 2>/dev/null | tr -d " \r\n")
        [ "$_spid" = "$$" ] && rm -f "$START_PID_FILE" 2>/dev/null || true
    fi
}

is_start_cancelled() {
    [ -f "$CANCEL_FILE" ] && [ ! -L "$CANCEL_FILE" ]
}

kill_pid_tree() {
    _target_pid="$1"
    case "$_target_pid" in ""|*[!0-9]*) return 0 ;; esac
    if kill -0 "$_target_pid" 2>/dev/null; then
        pkill -9 -P "$_target_pid" 2>/dev/null || true
        kill -15 "$_target_pid" 2>/dev/null || true
        for _k in 1 2 3; do
            kill -0 "$_target_pid" 2>/dev/null || break
            sleep 0.1 2>/dev/null || sleep 1
        done
        kill -9 "$_target_pid" 2>/dev/null || true
    fi
}

is_node_pid() {
    _np="$1"
    case "$_np" in ""|*[!0-9]*) return 1 ;; esac
    [ -r "/proc/$_np/cmdline" ] || return 1
    tr "\0" " " < "/proc/$_np/cmdline" 2>/dev/null | grep -Eq "(dsha-node-supervisor|@deepseek-ai/dsh|/usr/local/bin/node)"
}

abort_cancelled() {
    [ "$ABORTING_START" = "1" ] && exit 130
    ABORTING_START=1
    trap - TERM INT
    if [ -n "$NEW_PID" ]; then
        kill_pid_tree "$NEW_PID"
    fi
    if [ -f "$NODE_PID_FILE_HOST" ] && [ ! -L "$NODE_PID_FILE_HOST" ]; then
        _node_pid=$(cat "$NODE_PID_FILE_HOST" 2>/dev/null | tr -d " \r\n")
        if [ -n "$_node_pid" ] && [ "$_node_pid" != "$NEW_PID" ] && is_node_pid "$_node_pid"; then
            kill_pid_tree "$_node_pid"
        fi
    fi
    if [ -n "$SUPERVISOR_PID" ]; then
        kill_pid_tree "$SUPERVISOR_PID"
    fi
    if [ -n "$NEW_PID" ] && [ -f "$PID_FILE" ] && [ ! -L "$PID_FILE" ]; then
        _recorded=$(cat "$PID_FILE" 2>/dev/null | tr -d " \r\n")
        [ "$_recorded" = "$NEW_PID" ] && rm -f "$PID_FILE" "$ROOTFS/root/.dsh/dsh.pid" 2>/dev/null || true
    fi
    rm -f "$NODE_PID_FILE_HOST" "$PORT_FILE" 2>/dev/null || true
    echo "STATUS:CANCELLED"
    exit 130
}

check_cancelled() {
    if is_start_cancelled; then
        abort_cancelled
    fi
}

trap "cleanup_start_pid" EXIT
trap "abort_cancelled" TERM INT
if [ ! -L "$START_PID_FILE" ]; then
    echo "$$" > "$START_PID_FILE" 2>/dev/null || true
fi
check_cancelled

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
check_cancelled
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
if [ ! -f "$STORAGE_GUARD" ] || ! sh "$STORAGE_GUARD" init-base >/dev/null 2>&1; then
    echo "警告：共享存储初始化失败，Download/DSHA 可能不可用；继续启动 DSH。" >&2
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

check_cancelled
emit_step guards "配置安全环境与工具" running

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

# 写入确认交互脚本（协议 2，执行协议 1，免审由统一策略与 APK 决定）
cat << 'CONFIRM_EOF' > "$ROOTFS/root/dsh-confirm.sh"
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
CONFIRM_EOF
chmod 755 "$ROOTFS/root/dsh-confirm.sh" 

# 每次启动更新守卫策略，旧 rootfs 也会升级；此处为原生 chroot 内路径。
cat << 'POLICY_EOF' > "$ROOTFS/root/dsh-guard-policy.sh"
# DSHA-GUARD-V14: shared by function and PATH guards; no child process on flag reads.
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
# 直接检查 argv；审批后复核实际路径和文件标识。这是防误操作，不是原子文件系统隔离。
__dsha_decide() {
  /usr/bin/python3 -I - "$@" <<'DSHA_POLICY_PY'
import getopt, hashlib, os, re, stat, sys
from pathlib import Path

op, *args = sys.argv[1:]
cwd = Path.cwd()
workspace = Path('/root/workspaces')
critical = tuple(map(Path, ('/root/.dsh', '/usr/local/lib/node_modules', '/usr/local/bin',
    '/etc', '/usr/lib', '/system', '/data/data', '/sdcard', '/storage', '/mnt/手机存储', '/mnt/sdcard', '/root/内部存储')))
locked = tuple(map(Path, ('/dev/block', '/sys/fs/selinux', '/root/dsh-bin', '/root/dsh-confirm.sh',
    '/root/dsh-guard.sh', '/root/dsh-guard-policy.sh', '/root/.dsh/.bridge_token',
    '/root/.dsh/.guard_enabled', '/root/.dsh/.auth_lease', '/data/adb/dsha/scripts')))
mounts, snapshot = [], [cwd]
ask = False

def deny(reason):
    sys.exit('[POLICY_BLOCKED] ' + reason)

def under(a, b):
    return a == b or b in a.parents

def project(p):
    return p.relative_to(workspace).parts[0] if workspace in p.parents else None

def identity(p):
    try: st = p.lstat()
    except (FileNotFoundError, NotADirectoryError): return None
    if stat.S_ISBLK(st.st_mode): deny('禁止修改块设备')
    return st.st_dev, st.st_ino, st.st_mode, st.st_ctime_ns

def clean(p):
    if Path('/tmp') in p.parents: return True
    if not project(cwd) or project(p) != project(cwd): return False
    parts = p.relative_to(workspace / project(cwd)).parts
    outputs = {'build', 'dist', 'target', 'node_modules', '__pycache__', '.pytest_cache', '.cache', '.gradle'}
    return bool(parts) and (bool(set(parts) & outputs) or p.name.endswith(('.tmp', '.pyc')))

def inspect(arg, tree=False, append=False):
    global ask
    if not arg: deny('目标为空')
    raw = cwd / arg
    real = raw.resolve()
    lexical = Path(os.path.abspath(raw))
    entry = raw.parent.resolve() / raw.name if raw.name != '..' else real
    for p in {lexical, entry, real}:
        if any(under(p, x) or tree and under(x, p) for x in locked): deny('禁止修改设备或审批组件及其父目录')
        if tree and any(under(x, p) for x in mounts): deny('目标包含活动挂载点，请缩小范围')
        if not append and (any(under(p, x) or under(x, p) for x in critical)
                or p == workspace or p.parent == workspace
                or project(p) != project(cwd) and (project(p) is not None or op == 'mv')):
            ask = True
    snapshot.append((entry, real, identity(entry), identity(real)))
    if op in ('rm', 'rmdir', 'unlink'):
        if lexical != real or not clean(real) or any(under(real, m) for m in mounts): ask = True

if op in ('rm', 'rmdir', 'unlink', 'mv', 'find', 'wipe'):
    with open('/proc/self/mountinfo') as f:
        for line in f:
            m = Path(re.sub(r'\\([0-7]{3})', lambda t: chr(int(t[1], 8)), line.split()[4]))
            if m != Path('/'): mounts.append(m)

if op == 'find':
    roots, depth, mutate = [], None, False
    while args and (args[0] in ('-H','-L','-P','--','-D') or args[0].startswith('-O')):
        if args.pop(0) == '-D' and args: args.pop(0)
    while args and not args[0].startswith('-') and args[0] not in ('!', '('): roots.append(args.pop(0))
    while args:
        token = args.pop(0)
        if token == '-files0-from': deny('无法预检动态检索根目录')
        if token == '-maxdepth' and args: depth = args.pop(0)
        elif token in ('-exec','-execdir','-ok','-okdir'):
            mutate = True
            while args:
                value = args.pop(0)
                if value in (';', '+'): break
                if '/' in value: inspect(value.split('=',1)[-1])
        elif token == '-delete': mutate = True
        elif token in ('-fprint','-fprint0','-fprintf','-fls') and args:
            ask = True
            inspect(args.pop(0))
            if token == '-fprintf' and args: args.pop(0)
        elif token in ('-name','-iname','-path','-ipath','-regex','-iregex','-printf','-lname','-ilname','-wholename','-iwholename') and args: args.pop(0)
    for root in roots or ['.']:
        if str(Path(root).resolve()) in ('/', '/sdcard', '/mnt/手机存储', '/mnt/sdcard', '/storage', '/storage/emulated', '/storage/emulated/0', '/data', '/data/adb') and depth not in ('0','1','2','3'):
            deny('禁止全盘递归 find 扫描，请缩小范围')
        if mutate:
            ask = True
            inspect(root, tree=True)
elif op == 'mv':
    try:
        opts, paths = getopt.gnu_getopt(args, 'bfiunvS:t:TZ', ['backup=', 'force','interactive','no-clobber','strip-trailing-slashes','suffix=','target-directory=','no-target-directory','update','verbose','context','help','version'])
    except getopt.GetoptError: deny('无法确定 mv 目标，请使用明确的源和目标')
    targets = [v for k,v in opts if k in ('-t','--target-directory')]
    if len(targets) > 1 or not paths: deny('无法确定 mv 目标')
    dest = Path(targets[0] if targets else paths.pop())
    directory = targets or (dest.is_dir() and not any(k in ('-T','--no-target-directory') for k,v in opts))
    for src in paths:
        inspect(src, tree=True)
        inspect(str(dest / Path(src).name if directory else dest), tree=True)
elif op == 'redirect':
    for arg in args: inspect(arg[1:], append=arg[0] == '+')
else:
    cleanup = op in ('rm', 'rmdir', 'unlink')
    ask, options, seen = not cleanup, True, False
    for arg in args:
        if options and arg.startswith('-'):
            if arg == '--': options = False
            if arg not in ('-f','-v','-i','-I','--force','--verbose','--interactive','-r','-R','-rf','-fr','-rfi','-rif','-fir','-fRi','-Rfi','-frI','-rI','-Ir','--recursive','--one-file-system'): ask = True
            if op == 'rmdir' and (arg.startswith('--p') or not arg.startswith('--') and 'p' in arg): deny('不支持隐式逐层删除父目录')
            continue
        if op == 'dd':
            if not arg.startswith('of='): continue
            arg = arg[3:]
        inspect(arg, tree=op in ('rm','rmdir','wipe'))
        seen = True
    if not seen: ask = True
print('confirm:' + hashlib.sha256(os.fsencode(repr(snapshot))).hexdigest() if ask else 'allow')
DSHA_POLICY_PY
}

__dsha_review() {
  [ "${DSH_SHELL:-0}" = 1 ] || return 0
  local decision current description name="$1"
  if [ "$name" = redirect ]; then description="$2"; shift 2; set -- redirect "$@"
  else printf -v description '%q ' "$@"; description=${description% }; fi
  decision=$(__dsha_decide "$@") || return 1
  case "$decision" in allow) return 0 ;; confirm:*) ;; *) return 1 ;; esac
  __dsha_guard_active || return 0
  /root/dsh-confirm.sh --guard -- "$description" || return 1
  current=$(__dsha_decide "$@") || return 1
  [ "$current" = "$decision" ] || { echo '[POLICY_BLOCKED] 审批期间目标已变更，请重新确认' >&2; return 1; }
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

__dsha_dispatch() {
  local name="$1" real="$2" arg recursive=0 one_fs=0
  shift 2
  if [ "$name" = rm ]; then
    for arg in "$@"; do
      case "$arg" in
        --) break ;;
        --one-file-system) one_fs=1 ;;
        --r|--re|--rec|--recu|--recur|--recurs|--recursi|--recursiv|--recursive) recursive=1 ;;
        --*) ;;
        -*[rR]*) recursive=1 ;;
      esac
    done
    if [ "$recursive" = 1 ] && [ "$one_fs" = 0 ]; then set -- --one-file-system "$@"; fi
  fi
  __dsha_review "$name" "$@" || return 1
  exec "$real" "$@"
}
POLICY_EOF
cat << 'GUARD_EOF' > "$ROOTFS/root/dsh-guard.sh"
# DSHA-GUARD-V14: source repeatedly without stacking traps or changing BASH_ENV.
source /root/dsh-guard-policy.sh
rm() { /root/dsh-bin/rm "$@"; }
rmdir() { /root/dsh-bin/rmdir "$@"; }
unlink() { /root/dsh-bin/unlink "$@"; }
truncate() { /root/dsh-bin/truncate "$@"; }
find() { /root/dsh-bin/find "$@"; }
dd() { /root/dsh-bin/dd "$@"; }
mkfs() { /root/dsh-bin/mkfs "$@"; }
mkfs.ext4() { /root/dsh-bin/mkfs.ext4 "$@"; }
mkfs.vfat() { /root/dsh-bin/mkfs.vfat "$@"; }
fdisk() { /root/dsh-bin/fdisk "$@"; }
reboot() { /root/dsh-bin/reboot "$@"; }
shutdown() { /root/dsh-bin/shutdown "$@"; }
halt() { /root/dsh-bin/halt "$@"; }
poweroff() { /root/dsh-bin/poweroff "$@"; }
wipe() { /root/dsh-bin/wipe "$@"; }
mv() { /root/dsh-bin/mv "$@"; }
adb() { /root/dsh-bin/adb "$@"; }
nsenter() {
  if [[ ${DSH_SHELL:-0} == 1 || ${DSH_CONFIRM:-0} == 1 || -n ${DSH_SESSION_ID:-} ]]; then
    /root/dsh-bin/nsenter "$@"
  else
    command nsenter "$@"
  fi
}
# Lex only redirection operands, never eval the command. Quoted text containing '>'
# is data. >, >| and &> overwrite; >> appends and >& duplicates descriptors.
# Simple $var/${var} operands are resolved with indirect expansion, never eval.
__dsha_guard_redirection() {
  local __dsha_text="$1" __dsha_i=0 __dsha_ch __dsha_quote='' __dsha_word='' __dsha_target=0 __dsha_escaped=0 __dsha_var __dsha_rest
  [[ "$__dsha_text" == *'>'* ]] || return 0
  [[ "$__dsha_text" != '[['* ]] || return 0
  [ "${DSH_SHELL:-0}" = 1 ] || return 0
  local -a __dsha_writes=()
  local __dsha_mode='='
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
          if [ "$__dsha_target" = 1 ] && [ -n "$__dsha_word" ]; then __dsha_writes+=("$__dsha_mode$__dsha_word"); fi
          __dsha_word=''; __dsha_target=1; __dsha_mode='='
          case "${__dsha_text:__dsha_i:1}" in '>' ) __dsha_mode='+'; ((__dsha_i+=1)) ;; '&') __dsha_target=0; ((__dsha_i+=1)) ;; '|') ((__dsha_i+=1)) ;; esac
          continue ;;
        ' '|$'\t'|$'\n'|';'|'|'|'&'|'<'|')'|'(')
          if [ "$__dsha_target" = 1 ] && [ -n "$__dsha_word" ]; then
            __dsha_writes+=("$__dsha_mode$__dsha_word")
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
  if [ "$__dsha_target" = 1 ] && [ -n "$__dsha_word" ]; then __dsha_writes+=("$__dsha_mode$__dsha_word"); fi
  [ "${#__dsha_writes[@]}" -ne 0 ] || return 0
  if [ "${#__dsha_writes[@]}" = 1 ] && [ "${__dsha_writes[0]:1}" = /dev/null ]; then return 0; fi
  __dsha_review redirect "$__dsha_text" "${__dsha_writes[@]}"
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
SELF=${0##*/}
REAL=""
for p in /usr/local/bin /usr/bin /bin /usr/sbin /sbin; do
  if [ -x "$p/$SELF" ] && [ "$p/$SELF" != "$0" ]; then REAL="$p/$SELF"; break; fi
done
if [ -z "$REAL" ]; then echo "找不到真实命令: $SELF" >&2; exit 127; fi
source /root/dsh-guard-policy.sh || exit 1
__dsha_dispatch "$SELF" "$REAL" "$@"
RM_WRAPPER_EOF
chmod 755 "$DSH_BIN/rm"

# find 保留移动端功耗保护，再按动态策略确认修改操作
cat << 'FIND_WRAPPER_EOF' > "$DSH_BIN/find"
#!/bin/bash
SELF=${0##*/}
REAL=""
for p in /usr/local/bin /usr/bin /bin /usr/sbin /sbin; do
  if [ -x "$p/$SELF" ] && [ "$p/$SELF" != "$0" ]; then REAL="$p/$SELF"; break; fi
done
if [ -z "$REAL" ]; then echo "找不到真实命令: $SELF" >&2; exit 127; fi
source /root/dsh-guard-policy.sh || exit 1
__dsha_dispatch "$SELF" "$REAL" "$@"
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
source /root/dsh-guard-policy.sh || exit 1
__dsha_dispatch "$SELF" "$REAL" "$@"
WRAPPER_EOF
chmod 755 "$DSH_BIN/$C"
done
echo 14 > "$DSH_BIN/.version"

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
  exit 127
fi
source /root/dsh-guard-policy.sh || exit 1
if [ "${DSH_SHELL:-0}" = 1 ]; then
  for arg in "$@"; do
    case "$arg" in */dev/block*|*/sys/fs/selinux*) echo '[POLICY_BLOCKED] 禁止修改底层设备' >&2; exit 1 ;; esac
  done
fi
if __dsha_adb_danger "$@"; then
  printf -v description '%q ' adb "$@"
  /root/dsh-confirm.sh --guard -- "${description% }" || exit 1
fi
exec "$REAL" "$@"
ADB_WRAPPER_EOF
chmod 755 "$DSH_BIN/adb"

# DSHA-MODE-BEGIN: 一次启动一个快照。旧 guard-stage 只表示旧版本的裁剪进度，不是模式偏好。
read_root_mode() {
    local pref=/data/user/0/com.dsha.fr/no_backup/dsha-root-mode-v1
    DSHA_ROOT_MODE=restricted
    [ ! -L "${pref%/*}" ] && [ ! -L "$pref" ] || return 1
    [ -e "$pref" ] || return 0
    [ -f "$pref" ] || return 1
    if printf %s legacy | cmp -s - "$pref"; then
        DSHA_ROOT_MODE=legacy
    else
        printf %s restricted | cmp -s - "$pref" || return 1
    fi
}
# 检查真实容器依赖、鉴权与协议。响应不能选择模式，读取失败也不能降级。
check_guard_bridge() {
    chroot "$ROOTFS" /usr/bin/setpriv --no-new-privs --bounding-set="$DSH_DROP_CAPS" \
        --inh-caps=-all --ambient-caps=-all -- /usr/bin/python3 -I - "$DSHA_ROOT_MODE" << 'GUARD_READY_EOF'
import http.client, json, sys
from pathlib import Path
try:
    if 'DSHA-ORIGIN-1' not in Path('/root/dsha-device-shell-guide/lib/index.js').read_text():
        sys.exit(1)
    token = Path('/root/.dsh/.bridge_token').read_text().strip()
    conn = http.client.HTTPConnection('127.0.0.1:3095', timeout=5)
    conn.request('GET', '/app/guard/ready', headers={'X-Token': token})
    r = conn.getresponse()
    expected = dict(protocol=2, execution_protocol=1, guard_version=2, mode=sys.argv[1])
    reply = json.loads(r.read(4096))
    if not token or r.status != 200 or reply != expected or any(type(reply[k]) is not type(v) for k, v in expected.items()):
        sys.exit(1)
except Exception:
    sys.exit(1)
GUARD_READY_EOF
}
record_root_mode() (
    umask 077
    # A fresh key per launch. Only the runtime contributor gets an inherited descriptor.
    origin=/data/adb/dsha/guard-origin-v1
    [ ! -L "$origin" ] && [ ! -d "$origin" ] || exit 1
    pending=$(mktemp "$origin.XXXXXX") || exit 1
    od -An -N32 -tx1 /dev/urandom | tr -d ' \n' > "$pending" || exit 1
    [ "$(wc -c < "$pending")" -eq 64 ] && mv -f "$pending" "$origin" || exit 1
    active=/data/adb/dsha/guard-active-v1
    [ ! -L "$active" ] && [ ! -d "$active" ] || exit 1
    tmp=$(mktemp "$active.XXXXXX") || exit 1
    printf %s "$DSHA_ROOT_MODE" > "$tmp" && mv -f "$tmp" "$active"
)
DSH_DROP_CAPS='-sys_module,-sys_rawio,-sys_boot'
DSH_DROP_CAPS="$DSH_DROP_CAPS,-sys_admin,-sys_chroot"
if ! read_root_mode || ! check_guard_bridge; then
    echo "STATUS:FAILED 受限 Root 配置、依赖或 APK 审批协议不匹配，拒绝降级启动" >&2
    exit 1
fi
# DSHA-MODE-END

# 先安装受控客户端，再按本次可信快照选择本地兼容入口。
install_action_clients() {
    [ ! -L "$DSH_BIN" ] && [ ! -L "$DSH_BIN/dsha-action.py" ] || return 1
    cat << 'ACTION_CLIENT_EOF' > "$DSH_BIN/dsha-action.py" || return 1
#!/usr/bin/python3 -I
"""Approval client: never execute a host program here or retry an execution."""
import base64
import http.client
import json
import os
import signal
import subprocess
import sys
import uuid
from pathlib import Path
from urllib.parse import urlencode


def fail(message):
    sys.exit(message)


def bridge(endpoint, **params):
    conn = http.client.HTTPConnection('127.0.0.1:3095', timeout=19)
    try:
        conn.request('GET', endpoint + '?' + urlencode(params), headers={'X-Token': token})
        response = conn.getresponse()
        if response.status != 200:
            raise ValueError('bridge error')
        result = json.loads(response.read(192 * 1024))
        return result if isinstance(result, dict) else {}
    except (OSError, ValueError, http.client.HTTPException):
        return {}
    finally:
        conn.close()


def storage_state(reply):
    raw = reply.get('result', '')
    if not isinstance(raw, str):
        return {}
    fields = dict(line.split('=', 1) for line in raw.splitlines() if '=' in line)
    return fields


def mounted(reply, batch=None):
    fields = storage_state(reply)
    if fields.get('MOUNTED') != '1':
        return False
    if fields.get('STATE') == 'GLOBAL':
        return fields.get('GLOBAL_ENABLED') == '1'
    remaining = fields.get('REMAINING_SEC', '')
    return (batch and fields.get('STATE') == 'TEMPORARY' and fields.get('BATCH_ID') == batch
            and remaining.isdecimal() and len(remaining) <= 3 and 0 < int(remaining) <= 600)


def matches(reply):
    return (type(reply.get('protocol')) is int and reply['protocol'] == 2
            and type(reply.get('execution_protocol')) is int and reply['execution_protocol'] == 1
            and reply.get('request_id') == request_id and reply.get('category') == category)


def approve(*args):
    proc = subprocess.Popen(['/root/dsh-confirm.sh', '--category', category, '--request-id', request_id, *args])
    try:
        code = proc.wait()
    except (KeyboardInterrupt, SystemExit):
        proc.terminate()
        proc.wait(timeout=10)
        raise
    if code:
        sys.exit(1)


name, *args = sys.argv[1:]
if name == 'xdg-open':
    fail('请通过手机原生 open 打开应用或链接；文件请使用原生分享或导出。')
try:
    token = Path('/root/.dsh/.bridge_token').read_text().strip()
except OSError:
    token = ''
if not token:
    fail('缺少设备桥鉴权信息。')
owner = dict(root_session_id=os.getenv('DSH_APPROVAL_ROOT_SESSION_ID', ''),
             session_id=os.getenv('DSH_SESSION_ID', ''))
storage = name == 'dsha-storage'
action = args[0] if args else 'status'
if storage and action == 'status':
    reply = bridge('/app/storage/status')
    fields = storage_state(reply)
    print(reply.get('result') or '无法查询共享存储状态。')
    sys.exit(0 if fields.get('STATE') in ('BASE', 'TEMPORARY', 'GLOBAL', 'RELEASING') else 1)
if not all(owner.values()):
    fail('已拒绝：特权请求缺少会话标识。')
if storage and action == 'release':
    reply = bridge('/app/storage/release', **owner,
                   source_proof=os.getenv('DSH_APPROVAL_PROOF', ''),
                   conversation_title=os.getenv('DSH_APPROVAL_CONVERSATION_TITLE', ''),
                   agent_title=os.getenv('DSH_APPROVAL_AGENT_TITLE', ''))
    fields = storage_state(reply)
    print(reply.get('result') or '释放结果未知，请查询实际挂载状态。')
    sys.exit(0 if (fields.get('STATE') == 'BASE' and fields.get('MOUNTED') == '0') or mounted(reply) else 1)
if storage and action != 'mount':
    fail('用法：dsha-storage status|mount [原因]|release')

category = 'storage_mount' if storage else 'host_exec'
request_id = str(uuid.uuid4())
ref = dict(owner, category=category, request_id=request_id, execution_protocol=1)
signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
signal.signal(signal.SIGHUP, lambda *_: sys.exit(129))
if storage:
    status = bridge('/app/storage/status')
    if mounted(status):
        print(status['result'])
        sys.exit(0)
    approve('--', ' '.join(args[1:]) or '访问手机共享存储')
    reply = bridge('/app/storage/execute', **ref)
    if mounted(reply, request_id):
        print(reply['result'])
        sys.exit(0)
else:
    raw = json.dumps([name, *args], separators=(',', ':')).encode()
    payload = base64.urlsafe_b64encode(raw).decode().rstrip('=')
    approve('--host-payload', payload, '--', name)
    reply = bridge('/app/diagnostic/execute', **ref)
    if matches(reply) and type(reply.get('exit_code')) is int and 0 <= reply['exit_code'] <= 255:
        try:
            out, err = (base64.b64decode(reply[k], validate=True) for k in ('stdout', 'stderr'))
        except (ValueError, KeyError, TypeError):
            pass
        else:
            sys.stdout.buffer.write(out)
            sys.stderr.buffer.write(err)
            sys.exit(reply['exit_code'])

# A lost execution response is not an invitation to execute again.
status = bridge('/confirm/status', **ref)
state = status.get('execution_state') if matches(status) else 'UNKNOWN'
if state == 'NOT_STARTED':
    reason = status.get('state') or status.get('result')
    if reason in ('POLICY_BLOCKED', 'CANCELLED', 'FAILED', 'DENIED', 'STOPPED', 'QUEUE_TIMEOUT', 'CONFIRM_TIMEOUT'):
        fail(f'未执行：{reason}，未重试（request_id={request_id}）。')
if storage:
    actual = bridge('/app/storage/status')
    if state == 'SUCCEEDED' and mounted(actual, request_id):
        print(actual['result'])
        sys.exit(0)
    if actual.get('result'):
        print(actual['result'], file=sys.stderr)
if state == 'FAILED':
    fail(f'执行失败，未重试（request_id={request_id}）。')
if state == 'SUCCEEDED':
    fail(f'执行已完成，但结果未取回或挂载已变化，未重试（request_id={request_id}）。')
fail(f'执行结果未知，未重试（request_id={request_id}，{state}）。')
ACTION_CLIENT_EOF
    chmod 755 "$DSH_BIN/dsha-action.py" || return 1
    for HCMD in am pm cmd input screencap dumpsys getprop logcat nsenter xdg-open dsha-storage settings; do
        [ ! -L "$DSH_BIN/$HCMD" ] || return 1
        cat << 'ACTION_WRAPPER_EOF' > "$DSH_BIN/$HCMD" || return 1
#!/bin/bash
# DSHA-NSENTER-GUARD: no local host fallback
exec /usr/bin/python3 -I /root/dsh-bin/dsha-action.py "${0##*/}" "$@"
ACTION_WRAPPER_EOF
        chmod 755 "$DSH_BIN/$HCMD" || return 1
    done
    # 只保存发行版工具，绝不把历史包装器当原程序（会递归）。
    local saved="$ROOTFS/root/.dsh-real" system_bin="$ROOTFS/usr/bin/nsenter"
    [ ! -L "$saved" ] && [ ! -L "$saved/terminal" ] && [ ! -L "$saved/nsenter" ] || return 1
    mkdir -p "$saved/terminal" || return 1
    if [ -x "$system_bin" ] && [ ! -L "$system_bin" ] && ! grep -aq 'DSHA-NSENTER-GUARD' "$system_bin"; then
        cp -f "$system_bin" "$saved/nsenter" && chmod 755 "$saved/nsenter" || return 1
    fi
    if [ ! -x "$saved/nsenter" ] || grep -aq 'DSHA-NSENTER-GUARD' "$saved/nsenter"; then
        [ "$DSHA_ROOT_MODE" = restricted ] || return 1
    else
        # 非 DSH 手工终端有独立 PATH。仅在明确关闭时才安装到 DSH 的 PATH。
        for HCMD in nsenter am pm cmd input screencap dumpsys getprop logcat settings; do
            [ ! -L "$saved/terminal/$HCMD" ] || return 1
            cat << 'LOCAL_WRAPPER_EOF' > "$saved/terminal/$HCMD" || return 1
#!/bin/bash
# DSHA-NSENTER-GUARD: 旧模式只在本地执行，APK 仅处理 host_exec 审批。
# 受限进程不可切换到本地路径（NNP 由内核继承，子进程无法清除）。
/usr/bin/grep -q '^NoNewPrivs:[[:space:]]*0$' /proc/self/status || exit 1
cmd=${0##*/}
case "$cmd" in nsenter|am|pm|cmd|input|screencap|dumpsys|getprop|logcat|settings) ;; *) exit 1 ;; esac
if [[ ${DSH_SHELL:-0} == 1 || ${DSH_CONFIRM:-0} == 1 || -n ${DSH_SESSION_ID:-} ]]; then
    printf -v description '%q ' "$cmd" "$@"
    /root/dsh-confirm.sh --category host_exec -- "${description% }" || exit 1
fi
if [[ $cmd == nsenter ]]; then exec /root/.dsh-real/nsenter "$@"; fi
exec /root/.dsh-real/nsenter -t 1 -m "/system/bin/$cmd" "$@"
LOCAL_WRAPPER_EOF
            chmod 755 "$saved/terminal/$HCMD" || return 1
            if [ "$DSHA_ROOT_MODE" = legacy ]; then
                cp -f "$saved/terminal/$HCMD" "$DSH_BIN/$HCMD" || return 1
            fi
        done
        [ ! -L "$system_bin" ] && cp -f "$DSH_BIN/nsenter" "$system_bin" && chmod 755 "$system_bin" || return 1
    fi
    for old in usr/local/bin/xdg-open usr/bin/xdg-open; do
        slot="$ROOTFS/$old"
        [ -f "$slot" ] || continue
        # Do not replace distro utilities or the maintenance terminal's saved binary.
        # Only upgrade an old DSHA-generated script; absolute binaries have no DSH capabilities.
        if ! grep -aqE 'DSHA-NSENTER-GUARD|/.*nsenter .*system/bin/' "$slot"; then continue; fi
        [ ! -L "$slot" ] || return 1
        cp -f "$DSH_BIN/${old##*/}" "$slot" || return 1
        chmod 755 "$slot" || return 1
    done
}
if ! install_action_clients; then
    emit_step guards "配置安全环境与工具" fail "宿主审批客户端安装失败，请检查模块与底包"
    echo "STATUS:FAILED 宿主审批客户端安装失败，请检查模块与底包" >&2
    exit 1
fi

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

emit_step guards "配置安全环境与工具" ok
check_cancelled
emit_step patches "准备启动补丁与日志" running

# 清空旧日志：实体放在容器内，宿主 run 路径通过软链访问同一文件。
# 旧版容器内绝对宿主路径软链在 chroot 中无法解析，先只移除该软链。
mkdir -p "$ROOTFS/root"
if [ -L "$ROOTFS/root/dsh-web.log" ]; then
    rm -f "$ROOTFS/root/dsh-web.log" || { emit_step patches "准备启动补丁与日志" fail "移除旧 dsh-web.log 软链失败"; exit 1; }
fi
> "$ROOTFS/root/dsh-web.log" || { emit_step patches "准备启动补丁与日志" fail "初始化容器内 dsh-web.log 失败"; exit 1; }
rm -f "$LOG_FILE" || { emit_step patches "准备启动补丁与日志" fail "清理旧宿主 dsh-web.log 失败"; exit 1; }
ln -s "$ROOTFS/root/dsh-web.log" "$LOG_FILE" || { emit_step patches "准备启动补丁与日志" fail "创建 dsh-web.log 软链失败"; exit 1; }

# 统一辅助日志布局：实体放在容器内 /root/.dsh/*.log，宿主 run 路径仅通过软链访问。
# 仅在目标目录和实体均非软链且类型正常时操作，防止容器内软链劫持宿主写入。
mkdir -p "$ROOTFS/root/.dsh" 2>/dev/null || true
if [ -d "$ROOTFS/root/.dsh" ] && [ ! -L "$ROOTFS/root/.dsh" ]; then
    for _log_name in idle-freezer.log lan-proxy.log; do
        _log_target="$ROOTFS/root/.dsh/$_log_name"
        _log_link="$RUN_DIR/$_log_name"
        if [ -L "$_log_target" ] || { [ -e "$_log_target" ] && [ ! -f "$_log_target" ]; }; then
            continue
        fi
        if [ -d "$_log_link" ] && [ ! -L "$_log_link" ]; then
            continue
        fi
        if [ ! -L "$_log_link" ] && [ -f "$_log_link" ]; then
            if [ -f "$_log_target" ]; then
                if [ "$_log_name" = "idle-freezer.log" ]; then
                    _log_tmp="$_log_target.$$.tmp"
                    if [ ! -L "$_log_tmp" ] && ( umask 077; cat "$_log_link" "$_log_target" > "$_log_tmp" ) 2>/dev/null && mv -f "$_log_tmp" "$_log_target" 2>/dev/null; then
                        _log_size=$(wc -c < "$_log_target" 2>/dev/null | tr -d ' \r\n')
                        case "$_log_size" in ''|*[!0-9]*) ;; *)
                            if [ "$_log_size" -gt 512000 ]; then
                                _log_tmp="$_log_target.$$.tmp"
                                if [ ! -L "$_log_tmp" ] && ( umask 077; tail -c 204800 "$_log_target" > "$_log_tmp" ) 2>/dev/null; then
                                    mv -f "$_log_tmp" "$_log_target" 2>/dev/null || rm -f "$_log_tmp" 2>/dev/null
                                else
                                    rm -f "$_log_tmp" 2>/dev/null
                                fi
                            fi ;;
                        esac
                        rm -f "$_log_link" 2>/dev/null || continue
                    else
                        rm -f "$_log_tmp" 2>/dev/null
                        continue
                    fi
                else
                    rm -f "$_log_link" 2>/dev/null || continue
                fi
            else
                if ( umask 077; cp "$_log_link" "$_log_target" ) 2>/dev/null; then
                    rm -f "$_log_link" 2>/dev/null || continue
                else
                    continue
                fi
            fi
        fi
        if [ ! -e "$_log_target" ]; then
            ( umask 077; : > "$_log_target" ) 2>/dev/null || continue
        fi
        if [ -L "$_log_link" ]; then
            [ "$(readlink "$_log_link" 2>/dev/null)" = "$_log_target" ] || ln -sfn "$_log_target" "$_log_link" 2>/dev/null || true
        elif [ ! -e "$_log_link" ]; then
            ln -s "$_log_target" "$_log_link" 2>/dev/null || true
        fi
    done
    unset _log_name _log_target _log_link _log_size _log_tmp
fi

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
check_cancelled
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
exec 9<&-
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
# 只给本次 DSH 进程树设置限制；仅匹配可信的显式关闭值才保留原启动权限。
if ! record_root_mode; then
    emit_step node "启动 DSH 主进程" fail "无法保存本次启动模式"
    echo "STATUS:FAILED 无法保存本次启动模式" >&2
    exit 1
fi
check_cancelled
case "$DSHA_ROOT_MODE" in
    restricted) set -- /usr/bin/setpriv --no-new-privs --bounding-set="$DSH_DROP_CAPS" --inh-caps=-all --ambient-caps=-all -- ;;
    legacy) set -- ;;
    *) emit_step node "启动 DSH 主进程" fail "未知启动模式: $DSHA_ROOT_MODE"; exit 1 ;;
esac
chroot "$ROOTFS" "$@" /usr/bin/setsid /usr/bin/env -i \
    HOME=/root \
    USER=root \
    LOGNAME=root \
    PATH=/root/dsh-bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    SSL_CERT_FILE=/usr/lib/ssl/cert.pem \
    TERM=xterm-256color \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8 \
    DSH_CONFIRM=1 DSHA_ORIGIN_FD=9 \
    DSH_BUNDLED_SKILL_DIR=/root/dsha-device-shell-guide/skills \
    NODE_PATH=/usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules \
    UV_THREADPOOL_SIZE=3 \
    $PRELOAD_OPT \
    /bin/sh /root/.dsh/dsha-node-supervisor.sh /usr/local/bin/node --v8-pool-size=2 /usr/local/lib/node_modules/@deepseek-ai/dsh/lib/bin.js web $PATCH_ARG --no-open --port "$PORT" --host 127.0.0.1 $EXTRA_ARGS 9</data/adb/dsha/guard-origin-v1 > "$LOG_FILE" 2>&1 &

SUPERVISOR_PID=$!
NEW_PID=""
for i in $(seq 1 50); do
    check_cancelled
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
check_cancelled
emit_step node "启动 DSH 主进程" ok "PID:$NEW_PID"
echo "$NEW_PID" > "$PID_FILE"
echo "$NEW_PID" > "$ROOTFS/root/.dsh/dsh.pid" 2>/dev/null || true
echo -800 > "/proc/$NEW_PID/oom_score_adj" 2>/dev/null || true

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
    check_cancelled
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

check_cancelled
# 核心冷启动完成后再纳入系统后台 cpuctl 组（仅限制频率上限与能耗调度，不改 nice、不干预核心亲和性）
if [ -n "$NEW_PID" ] && kill -0 "$NEW_PID" 2>/dev/null && [ -d "/dev/cpuctl/background" ]; then
    echo "$NEW_PID" > /dev/cpuctl/background/cgroup.procs 2>/dev/null || true
fi

echo "STATUS:STARTED PID:$NEW_PID PORT:$PORT"
# 核心启动完成：通过 Shell 广播通道通知常驻通知显示「大肥鱼运行中」
am broadcast -a com.deepseekharness.app.ACTION_CORE_STATE --ei state 1 -p com.dsha.fr >/dev/null 2>&1 || true
[ -n "$CURRENT_TOKEN" ] && echo "BRIDGE_TOKEN:$CURRENT_TOKEN"
emit_step helpers "启动辅助服务" running
HELPER_FAILED=0
HELPER_DETAIL=""
check_cancelled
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
check_cancelled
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
