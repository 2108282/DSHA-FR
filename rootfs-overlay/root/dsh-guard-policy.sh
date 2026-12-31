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
