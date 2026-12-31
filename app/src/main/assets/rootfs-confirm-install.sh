#!/bin/bash
# 安装 rootfs 危险命令确认包装器（DSHA 安全）
# 只在模型 Shell 启用审批，不影响用户终端或安装流程。
set -e
DSH_BIN=/root/dsh-bin
mkdir -p "$DSH_BIN"

cat > /root/dsh-confirm.sh <<'EOF'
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
EOF
chmod +x /root/dsh-confirm.sh

# 生成可由 shell 显式 source 的函数级守卫 /root/dsh-guard.sh。
# 不用 BASH_ENV —— 它会污染插件初始化时的子 shell，导致 dsh web 加载插件失败。
# 函数优先于 PATH 查找，PATH 被覆盖/哈希缓存都无法绕过命令名拦截
cat > /root/dsh-guard-policy.sh <<'POLICY_EOF'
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

cat > /root/dsh-guard.sh <<'EOF'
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
source /root/dsh-guard-policy.sh || exit 1
__dsha_dispatch "$SELF" "$REAL" "$@"
EOF2
chmod +x "$DSH_BIN/$C"
done

echo "OK dsh-bin: $(ls "$DSH_BIN" | tr '\n' ' ')"
echo 14 > "$DSH_BIN/.version"
