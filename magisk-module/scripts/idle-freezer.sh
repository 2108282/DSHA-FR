#!/system/bin/sh
# ============================================================
# DSHA 闲置深度冻结守护程序 (DSHA Idle Freezer Daemon - Turbo Edition)
# 
# 特性：
# 1. 动态双模阈值：息屏加速至 5 分钟 (300秒) 冻结；亮屏维持 30 分钟 (1800秒) 冻结；
# 2. 息屏内核电源锁：息屏期间临时持有 wake_lock，确保 5 分钟走时不被 CPU 挂起打断；
# 3. 每 10 分钟巡检，息屏事件中断等待；冻结前与 Host 进行一次带编号的复核；
# 4. 广播异步化；解冻成功需核对真实进程和守护接管，不用广播状态推断；
# 5. 内存换页与 ZRAM 压缩协同，唤醒时自动恢复物理内存保护；
# 6. 精确记录北京时间操作日志。
# ============================================================

# 路径自适应：检测宿主视角 vs 容器视角
if [ -d "/data/adb/dsha/rootfs" ]; then
    ROOTFS="/data/adb/dsha/rootfs"
    RUN_DIR="/data/adb/dsha/run"
    DSH_DIR="/data/adb/dsha/rootfs/root/.dsh"
else
    ROOTFS=""
    RUN_DIR="/data/adb/dsha/run"
    [ -d "$RUN_DIR" ] || RUN_DIR="/root/.dsh"
    DSH_DIR="/root/.dsh"
fi

ENABLED_FILE="$RUN_DIR/idle_freeze_enabled"
[ -f "$ENABLED_FILE" ] || ENABLED_FILE="$DSH_DIR/idle_freeze_enabled"

PID_FILE="$RUN_DIR/dsh.pid"
[ -f "$PID_FILE" ] || PID_FILE="$DSH_DIR/dsh.pid"

FREEZER_PID_FILE="$RUN_DIR/idle-freezer.pid"
FREEZER_LOG="$RUN_DIR/idle-freezer.log"
STATE_FILE="$RUN_DIR/freezer.state"
CONTROL_LOCK="$RUN_DIR/freezer-transition.flock"
GUARD="$DSH_DIR/freezer-v1"
CHILDREN="$GUARD/children"
ALARM="$RUN_DIR/freezer.alarm"
RESUMED="$RUN_DIR/freezer.resumed"
WHITELIST_FILE="$RUN_DIR/idle-freeze-whitelist.conf"
umask 077

SCRIPT_PATH="/data/adb/dsha/scripts/idle-freezer.sh"
[ -f "$SCRIPT_PATH" ] || SCRIPT_PATH="$(readlink -f "$0" 2>/dev/null || echo "$0")"

IDLE_THRESHOLD_SCREEN_ON=1800    # 亮屏闲置阈值：30 分钟 (秒)
IDLE_THRESHOLD_SCREEN_OFF=300    # 息屏闲置阈值：5 分钟 (秒)
CHECK_INTERVAL_SCREEN_ON=600     # 亮屏检查：10 分钟
CHECK_INTERVAL_SCREEN_OFF=600    # 息屏检查：10 分钟
WAKELOCK_NAME="dsha_freezer"

acquire_wakelock() {
    # 内核接口的超时单位是纳秒。用拼接，避免 Android mksh 的 32 位算术溢出。
    [ "$1" -gt 0 ] && [ "$1" -le 390 ] || return 1
    printf '%s %s000000000\n' "$WAKELOCK_NAME" "$1" 2>/dev/null > /sys/power/wake_lock
}

release_wakelock() {
    echo "$WAKELOCK_NAME" 2>/dev/null > /sys/power/wake_unlock || true
}

is_screen_on() {
    local wake=$(timeout 2 dumpsys power 2>/dev/null | grep -m1 'mWakefulness=' | cut -d= -f2)
    [ "$wake" = "Awake" ] && return 0
    [ "$wake" = "Asleep" ] || [ "$wake" = "Dozing" ] && return 1
    return 2
}

freezer_log_target() {
    # 宿主视角下统一把实体放在容器内 $DSH_DIR/idle-freezer.log，run 路径只作软链。
    if [ -n "$ROOTFS" ] && [ "$FREEZER_LOG" = "$RUN_DIR/idle-freezer.log" ]; then
        [ -d "$DSH_DIR" ] && [ ! -L "$DSH_DIR" ] || return 1
        local target="$DSH_DIR/idle-freezer.log"
        local link="$FREEZER_LOG"
        if [ -L "$target" ] || { [ -e "$target" ] && [ ! -f "$target" ]; }; then
            return 1
        fi
        if [ -d "$link" ] && [ ! -L "$link" ]; then
            return 1
        fi
        if [ ! -L "$link" ] && [ -f "$link" ]; then
            local tmp="$target.$$.tmp"
            if [ -f "$target" ]; then
                if [ ! -L "$tmp" ] && cat "$link" "$target" > "$tmp" 2>/dev/null && mv -f "$tmp" "$target" 2>/dev/null; then
                    rm -f "$link" 2>/dev/null || return 1
                else
                    rm -f "$tmp" 2>/dev/null
                    return 1
                fi
            elif cp "$link" "$target" 2>/dev/null; then
                rm -f "$link" 2>/dev/null || return 1
            else
                return 1
            fi
        fi
        if [ ! -e "$target" ]; then
            : > "$target" 2>/dev/null || return 1
        fi
        if [ -L "$link" ]; then
            [ "$(readlink "$link" 2>/dev/null)" = "$target" ] || ln -sfn "$target" "$link" 2>/dev/null || true
        elif [ ! -e "$link" ]; then
            ln -s "$target" "$link" 2>/dev/null || true
        fi
        printf '%s\n' "$target"
        return 0
    fi
    # 容器或测试覆盖路径：拒绝向软链写入，避免意外跟随。
    [ ! -L "$FREEZER_LOG" ] || return 1
    [ ! -e "$FREEZER_LOG" ] || [ -f "$FREEZER_LOG" ] || return 1
    printf '%s\n' "$FREEZER_LOG"
}

trim_freezer_log() {
    local target="${1:-}"
    [ -n "$target" ] || target=$(freezer_log_target) || return 0
    [ ! -L "$target" ] && [ -f "$target" ] || return 0
    local size
    size=$(wc -c < "$target" 2>/dev/null | tr -d ' \r\n')
    case "$size" in ''|*[!0-9]*) return 0 ;; esac
    # 超过 500KB 时裁剪为保留末尾 200KB，避免长期挂机日志无限增长；始终替换实体而非软链。
    if [ "$size" -gt 512000 ]; then
        local tmp="$target.$$.tmp"
        if [ ! -L "$tmp" ] && tail -c 204800 "$target" > "$tmp" 2>/dev/null; then
            mv -f "$tmp" "$target" 2>/dev/null || rm -f "$tmp" 2>/dev/null
        else
            rm -f "$tmp" 2>/dev/null
        fi
    fi
}

log_msg() {
    local ACTION="$1"
    local MSG="$2"
    local target
    target=$(freezer_log_target) || return 0
    local NOW_STR=$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || date)
    echo "[$NOW_STR] [$ACTION] $MSG" >> "$target" 2>/dev/null
    trim_freezer_log "$target"
}

notify_core_state() {
    local STATE="$1" # 1=RUNNING, 2=FROZEN, 3=STOPPED, 4=ERROR
    local REASON="$2"
    (
        am broadcast -a com.deepseekharness.app.ACTION_CORE_STATE --ei state "$STATE" --es reason "$REASON" -p com.dsha.fr >/dev/null 2>&1
    ) 9>&- &
}

# 活动时间和工作状态只来自 Host；不枚举历史、不解析会话或记录命令。
unsigned() {
    case "$1" in ''|*[!0-9]*|0?*) return 1 ;; esac
    [ "${#1}" -le 16 ]
}

proc_info() {
    local line
    unsigned "$1" && [ "${#1}" -le 7 ] && [ "$1" -gt 1 ] || return 1
    IFS= read -r line 2>/dev/null < "/proc/$1/stat" || return 1
    # comm 可能含空格和括号；最后一个右括号之后只包含状态和数字。
    set -- ${line##*) }
    PROC_STATE=$1 PROC_PARENT=$2 PROC_GROUP=$3 PROC_TTY=$5 PROC_FOREGROUND=$6 PROC_TICKS=${20}
    unsigned "$PROC_TICKS" && [ "$PROC_TICKS" != 0 ] && [ "$PROC_STATE" != Z ]
}

same_exe() {
    local exe
    exe=$(stat -Lc '%d:%i' "/proc/$1/exe" 2>/dev/null) && [ -n "$exe" ] &&
        [ "$exe" = "$(stat -Lc '%d:%i' "$ROOTFS$2" 2>/dev/null)" ]
}

same_main() {
    [ "$(cat "$PID_FILE" 2>/dev/null)" = "$MAIN_PID" ] &&
        proc_info "$MAIN_PID" && [ "$PROC_TICKS" = "$MAIN_TICKS" ]
}

read_main() {
    MAIN_PID=$(cat "$PID_FILE" 2>/dev/null)
    proc_info "$MAIN_PID" || return 1
    MAIN_TICKS=$PROC_TICKS
    same_exe "$MAIN_PID" /usr/local/bin/node &&
        tr '\n' '\t' < "/proc/$MAIN_PID/cmdline" | tr '\0' '\n' | grep -Fxq '/usr/local/lib/node_modules/@deepseek-ai/dsh/lib/bin.js'
}

snapshot() {
    local format pid ticks rest value
    [ -f "$GUARD/state" ] || return 1
    read -r format pid ticks REV UPDATED READY ACTIVE LAST DUE VERSION ACK REASON NONCE TTYS rest < "$GUARD/state" || return 1
    [ "$format" = 1 ] && [ "$pid" = "$MAIN_PID" ] && [ "$ticks" = "$MAIN_TICKS" ] && [ -z "$rest" ] || return 1
    for value in "$REV" "$UPDATED" "$ACTIVE" "$LAST" "$DUE" "$VERSION" "$ACK"; do
        unsigned "$value" || return 1
    done
    case "$READY" in 0|1) ;; *) return 1 ;; esac
    case "$REASON" in ''|*[!a-z_]*) return 1 ;; esac
    case "$NONCE" in ''|*[!a-zA-Z0-9_-]*) return 1 ;; esac
    case "$TTYS" in -) ;; ''|*[!0-9,]*|,*|*,|*,,*) return 1 ;; esac
    [ "$REV" != 0 ] && [ "${#UPDATED}" -le 10 ] && [ "${#LAST}" -le 10 ] && [ "${#DUE}" -le 10 ] || return 1
    printf '%s\n' "1 $pid $ticks $REV $UPDATED $READY $ACTIVE $LAST $DUE $VERSION $ACK $REASON $NONCE $TTYS" | cmp -s - "$GUARD/state"
}

publish() {
    printf '%s\n' "$2" > "$1.$$" && mv -f "$1.$$" "$1"
}

request_resume() {
    [ -d "$GUARD" ] && publish "$GUARD/resume" "1 $MAIN_PID $MAIN_TICKS"
}

fresh() {
    snapshot && [ "$UPDATED" -le "$NOW" ] && [ "$((NOW - UPDATED))" -le 360 ] &&
        [ "$LAST" -gt 0 ] && [ "$LAST" -le "$NOW" ] && [ "$DUE" -ge 0 ]
}

read_resumed() {
    local pid ticks
    [ -f "$RESUMED" ] && read -r pid ticks RESUME_TIME < "$RESUMED" &&
        [ "$pid:$ticks" = "$MAIN_PID:$MAIN_TICKS" ] && unsigned "$RESUME_TIME" && [ "${#RESUME_TIME}" -le 10 ]
}

check_policy() {
    local limit="$1"
    NOW=$(date +%s)
    DENY=stale
    fresh || return 1
    DENY=$REASON
    [ "$REASON" = ok ] || return 1
    DENY=unknown
    [ "$READY" = 1 ] && [ "$ACTIVE" = 0 ] || return 1
    if [ "$DUE" != 0 ]; then
        DENY=overdue; [ "$DUE" -gt "$NOW" ] || return 1
        DENY=near; [ "$((DUE - NOW))" -gt 900 ] || return 1
        DENY=unconfirmed; [ "$ACK" != 0 ] && [ "$ACK" = "$VERSION" ] || return 1
    fi
    if read_resumed && [ "$RESUME_TIME" -gt "$NOW" ]; then
        # 时钟回拨后钳制未来时间戳，避免并发唤醒判断永久误报；不覆盖真实 LAST，也不加保护期。
        DENY=clock
        publish "$RESUMED" "$MAIN_PID $MAIN_TICKS $NOW" || return 1
        return 1
    fi
    IDLE=$((NOW - LAST))
    DENY=recent
    [ "$IDLE" -ge "$limit" ]
}

log_denied() {
    local why
    case "$DENY" in
        agent|job|interaction|schedule) why='任务仍在运行或等待交互' ;;
        terminal) why='终端忙或状态未知' ;;
        maintenance) why='会话维护中' ;;
        near) why='15 分钟内有自动化任务' ;;
        overdue) why='任务已到期，等待调度确认' ;;
        unconfirmed|permission) why='静默唤醒尚未确认' ;;
        stale|starting|disposed) why='任务状态缺失或过期' ;;
        clock) why='时钟变化，等待重新校准' ;;
        recent) why="闲置 $IDLE 秒，未满 $THRESHOLD 秒" ;;
        timeout) why='任务复核超时' ;;
        changed) why='复核时状态已变化' ;;
        *) why='无法确认任务空闲' ;;
    esac
    log_msg CHECK "未冻结：$why | code=$DENY | PID=$MAIN_PID"
}

approval_pending() {
    # 只接受明确非活跃的状态；文件缺失是正常的无审批状态。
    local file="$DSH_DIR/.approval_status.json"
    [ -e "$file" ] || return 1
    [ -f "$file" ] && grep -Eq '"active"[[:space:]]*:[[:space:]]*false' "$file" &&
        ! grep -Eq '"active"[[:space:]]*:[[:space:]]*true' "$file" && return 1
    log_msg CHECK '未冻结：等待审批或状态异常 | code=approval'
    return 0
}

# 每轮只加载一次自定义规则；整行首尾空白可省略，规则不作为 Shell 或正则执行。
load_worker_whitelist() {
    WORKER_WHITELIST=""
    WHITELIST_ERROR=""
    [ -e "$WHITELIST_FILE" ] || return 0
    if [ ! -f "$WHITELIST_FILE" ] || [ ! -r "$WHITELIST_FILE" ]; then
        WHITELIST_ERROR="白名单不是可读普通文件"
        return 0
    fi
    local bytes=$(wc -c < "$WHITELIST_FILE" 2>/dev/null)
    case "$bytes" in ''|*[!0-9]*) WHITELIST_ERROR="无法读取白名单大小"; return 0 ;; esac
    if [ "$bytes" -gt 16384 ]; then
        WHITELIST_ERROR="白名单超过16KiB，已忽略全部自定义规则"
        return 0
    fi
    # awk 保留规则中的空格和正则字符；非法文件整体拒绝，不能只应用一部分。
    local parsed
    parsed=$(LC_ALL=C awk '
        { sub(/\r$/, ""); sub(/^[ \t]+/, ""); sub(/[ \t]+$/, "") }
        /^$/ || /^#/ { next }
        {
            if (length($0) > 512 || $0 ~ /[[:cntrl:]]/ || ++count > 128) { bad=1; exit }
            if (index($0, "name:") == 1) {
                value=substr($0, 6)
                if (!length(value) || length(value) > 80 || index(value, "/")) { bad=1; exit }
            } else if (index($0, "script:/") != 1) { bad=1; exit }
            rules=rules $0 "\n"
        }
        END { if (bad) exit 1; printf "%s", rules }
    ' "$WHITELIST_FILE" 2>/dev/null)
    if [ "$?" -ne 0 ]; then
        WHITELIST_ERROR="白名单格式无效，已忽略全部自定义规则"
    else
        WORKER_WHITELIST="$parsed"
    fi
}

# 使用 NUL 分隔的 argv 精确匹配脚本路径，避免子串/通配符误放行其他工作。
worker_whitelist_match() {
    local cpid="$1" comm="$2" rule="" value=""
    MATCHED_WORKER_RULE=""
    [ -n "$WORKER_WHITELIST" ] || return 1
    while IFS= read -r rule; do
        case "$rule" in
            name:*)
                value="${rule#name:}"
                [ "$comm" = "$value" ] || continue
                ;;
            script:*)
                value="${rule#script:}"
                # BusyBox awk 不可靠支持 NUL 记录分隔；逐字节转十六进制后按00分割argv。
                local wanted_hex=$(printf '%s' "$value" | od -An -v -tx1 | tr -d ' \n')
                od -An -v -tx1 "/proc/$cpid/cmdline" 2>/dev/null | FREEZER_MATCH_HEX="$wanted_hex" awk '
                    BEGIN { wanted=ENVIRON["FREEZER_MATCH_HEX"]; arg="" }
                    { for (i=1; i<=NF; i++) {
                        if ($i == "00") {
                            if (arg == wanted) found=1
                            arg=""
                        } else arg=arg $i
                    } }
                    END { exit !found }
                ' || continue
                ;;
            *) continue ;;
        esac
        MATCHED_WORKER_RULE="$rule"
        return 0
    done <<FREEZER_WHITELIST_RULES
$WORKER_WHITELIST
FREEZER_WHITELIST_RULES
    return 1
}

resident_worker() {
    local pid="$1" comm="$2" arg child
    proc_info "$pid" && [ "$PROC_PARENT" = "$MAIN_PID" ] || return 1
    case "$comm" in
        bash|sh|dash|zsh|fish)
            case ",$TTYS," in *",$pid,"*) ;; *) return 1 ;; esac
            [ "$PROC_TTY" != 0 ] && [ "$PROC_GROUP:$PROC_FOREGROUND" = "$pid:$pid" ] &&
                same_exe "$pid" "/usr/bin/$comm" || return 1 ;;
        *)
            # 仅认指定二进制和 argv[1]，不依赖可被运行时改名的 /proc/PID/comm（如 Node 24 的 MainThread）。
            arg=$(tr '\n' '\t' < "/proc/$pid/cmdline" 2>/dev/null | tr '\0' '\n' | sed -n '2p')
            case "$arg" in
                acp) same_exe "$pid" /root/.local/bin/agy || return 1 ;;
                /opt/dsh-app/phone/relay.cjs) same_exe "$pid" /usr/local/bin/node || return 1 ;;
                *) return 1 ;;
            esac ;;
    esac
    # 即使前台回到 shell，自建后台作业仍不能被当成空终端。
    child=$(pgrep -P "$pid" 2>/dev/null)
    [ "$?" = 1 ] && [ -z "$child" ]
}

control_worker() {
    [ "$1" = "$$" ] && return 0
    if [ "$1" = "$(cat "$RUN_DIR/lan-proxy.pid" 2>/dev/null)" ] && same_exe "$1" /usr/local/bin/node; then
        [ "$(tr '\n' '\t' < "/proc/$1/cmdline" | tr '\0' '\n' | sed -n '2p')" = /root/.dsh/dsha-lan-proxy.js ] && return 0
    fi
    return 1
}

# 检测主进程是否有活跃的工作子进程（排除僵尸进程 Z 与自身白名单）
has_active_workers() {
    ACTIVE_WORKER_COUNT=0
    ACTIVE_WORKER_DETAILS=""
    IGNORED_WORKER_COUNT=0
    IGNORED_WORKER_DETAILS=""
    load_worker_whitelist
    local mpid="$1"
    [ -z "$mpid" ] && return 1
    local children rc
    children=$(pgrep -P "$mpid" 2>/dev/null); rc=$?
    if [ "$rc" -gt 1 ]; then
        ACTIVE_WORKER_DETAILS='无法查询子进程'
        return 0
    fi
    for cpid in $children; do
        control_worker "$cpid" && continue
        # comm 允许含空格/括号，从 stat 最后一个右括号后提取进程状态。
        local cstat=$(sed 's/.*) //' "/proc/$cpid/stat" 2>/dev/null | cut -d ' ' -f1)
        if [ "$cstat" != "Z" ]; then
            local raw_comm=$(cat "/proc/$cpid/comm" 2>/dev/null)
            resident_worker "$cpid" "$raw_comm" && continue
            local comm=$(printf '%s' "$raw_comm" | tr '\n\r\t|' '    ' | cut -c1-80)
            if worker_whitelist_match "$cpid" "$raw_comm"; then
                IGNORED_WORKER_COUNT=$((IGNORED_WORKER_COUNT + 1))
                if [ "$IGNORED_WORKER_COUNT" -le 8 ]; then
                    IGNORED_WORKER_DETAILS="${IGNORED_WORKER_DETAILS}${IGNORED_WORKER_DETAILS:+; }PID=$cpid 进程=${comm:-未知} 规则=$MATCHED_WORKER_RULE"
                fi
                continue
            fi
            ACTIVE_WORKER_COUNT=$((ACTIVE_WORKER_COUNT + 1))
            # 只保留前 8 个对象，避免常驻子进程较多时刷满日志。
            if [ "$ACTIVE_WORKER_COUNT" -le 8 ]; then
                local exe=$(readlink "/proc/$cpid/exe" 2>/dev/null)
                exe="${exe##*/}"
                ACTIVE_WORKER_DETAILS="${ACTIVE_WORKER_DETAILS}${ACTIVE_WORKER_DETAILS:+; }PID=$cpid PPID=$mpid 状态=$cstat 进程=${comm:-未知} 可执行文件=${exe:-不可读}"
            fi
        fi
    done
    [ "$ACTIVE_WORKER_COUNT" -gt 0 ]
}

workers_busy() {
    local busy=0
    has_active_workers "$MAIN_PID" && busy=1
    if [ "$1" = report ]; then
        [ -z "$WHITELIST_ERROR" ] || log_msg WHITELIST "$WHITELIST_ERROR | code=bad_rules"
        [ "$IGNORED_WORKER_COUNT" = 0 ] || log_msg WHITELIST "白名单已忽略 $IGNORED_WORKER_COUNT 个子进程 | code=ignored | $IGNORED_WORKER_DETAILS"
    fi
    [ "$busy" = 1 ] || return 1
    log_msg CHECK "未冻结：存在工作子进程 | code=worker | 数量: $ACTIVE_WORKER_COUNT | $ACTIVE_WORKER_DETAILS"
    return 0
}

wait_main() {
    local n=0
    while same_main; do
        if [ "$1" = stopped ]; then
            [ "$PROC_STATE" = T ] && return 0
        else
            [ "$PROC_STATE" != T ] && [ "$PROC_STATE" != t ] && return 0
        fi
        [ "$n" -lt 10 ] || break
        sleep 0.04; n=$((n + 1))
    done
    return 1
}

# 挂起主进程及其残留休眠子进程。仅在 STOP 已确实生效后才发布冻结结果。
freeze_process_tree() {
    local mpid="$1" mode="$2" cpid children rc ticks n
    same_main && [ "$PROC_STATE" != T ] && [ "$PROC_STATE" != t ] || return 1
    : > "$CHILDREN" || return 1
    kill -STOP "$mpid" 2>/dev/null || return 1
    STOP_SENT=1
    wait_main stopped || return 1
    if [ "$mode" = auto ]; then
        # 封闭从回复到 STOP 的窗口。变更、审批、新子进程均需恢复而不是误报成功。
        permit_current && ! approval_pending && ! workers_busy quiet || return 1
    fi
    children=$(pgrep -P "$mpid" 2>/dev/null); rc=$?
    [ "$rc" -le 1 ] || return 1
    for cpid in $children; do
        proc_info "$cpid" && [ "$PROC_PARENT" = "$mpid" ] || continue
        control_worker "$cpid" && continue
        [ "$PROC_STATE" != T ] && [ "$PROC_STATE" != t ] || continue
        # 只恢复我们确实暂停过的子进程；保留原来就被用户暂停的作业。
        ticks=$PROC_TICKS
        printf '%s %s\n' "$cpid" "$ticks" >> "$CHILDREN" || return 1
        kill -STOP "$cpid" 2>/dev/null || return 1
        n=0
        while proc_info "$cpid" && [ "$PROC_PARENT:$PROC_TICKS" = "$mpid:$ticks" ] && [ "$PROC_STATE" != T ]; do
            n=$((n + 1)); [ "$n" -le 5 ] || return 1
            sleep 0.04
        done
    done

    # 放开压缩权限：允许系统在内存紧张时将闲置页面压缩进 zram
    if [ -d "/dev/memcg/dsh" ]; then
        echo 100 > /dev/memcg/dsh/memory.swappiness 2>/dev/null || true
        if [ -d "/dev/memcg/apps" ]; then
            echo "$mpid" > /dev/memcg/apps/cgroup.procs 2>/dev/null || true
            for cpid in $(pgrep -P "$mpid" 2>/dev/null); do
                echo "$cpid" > /dev/memcg/apps/cgroup.procs 2>/dev/null || true
            done
        fi
    fi
    same_main && [ "$PROC_STATE" = T ] || return 1
    [ "$mode" != auto ] || permit_current screen
}

# 仅重试同一主进程下、身份仍匹配且确实被挂起的子进程。退出或 PID 复用不发信号。
resume_child() {
    local n=0
    unsigned "$1" && unsigned "$2" || return 1
    while :; do
        PROC_STATE=''
        if ! proc_info "$1"; then
            [ ! -d "/proc/$1" ] || [ "$PROC_STATE" = Z ]
            return $?
        fi
        [ "$PROC_PARENT:$PROC_TICKS" = "$MAIN_PID:$2" ] || return 0
        case "$PROC_STATE" in
            T) ;;
            t) return 1 ;;
            *)
                # STOP 可能仍在等待不可中断的系统调用返回。回滚时用 CONT 抵消尚未生效
                # 的 STOP；普通解冻则不能重复触碰已恢复的进程。
                [ "$3" != rollback ] || [ "$n" != 0 ] || kill -CONT "$1" 2>/dev/null || return 1
                return 0 ;;
        esac
        if [ "$n" = 0 ]; then
            kill -CONT "$1" 2>/dev/null || return 1
            n=1
            continue
        fi
        n=$((n + 1)); [ "$n" -le 6 ] || return 1
        sleep 0.04
    done
}

resume_children() {
    local cpid ticks children rc failed=0
    if [ -f "$CHILDREN" ]; then
        while read -r cpid ticks; do
            resume_child "$cpid" "$ticks" "$1" || failed=1
        done < "$CHILDREN" || return 1
    elif [ -f "$STATE_FILE" ]; then
        # 兼容尚未记录子进程身份的旧版冻结。
        children=$(pgrep -P "$MAIN_PID" 2>/dev/null); rc=$?
        [ "$rc" -le 1 ] || return 1
        for cpid in $children; do
            proc_info "$cpid" && [ "$PROC_PARENT:$PROC_STATE" = "$MAIN_PID:T" ] || continue
            resume_child "$cpid" "$PROC_TICKS" || failed=1
        done
    fi
    [ "$failed" = 0 ]
}

# 主进程即使已运行也可能遗留失败的子进程；全部复核通过后调用方才可清理清单。
thaw_process_tree() {
    local mpid="$1" failed=0
    same_main || return 1
    resume_children "$2" || failed=1
    same_main || return 1
    if [ "$PROC_STATE" = T ] || [ "$2" = rollback ]; then
        kill -CONT "$mpid" 2>/dev/null || return 1
    fi
    wait_main running || return 1

    # 异步恢复物理内存保护
    (
        if [ -d "/dev/memcg/dsh" ]; then
            echo 0 > /dev/memcg/dsh/memory.swappiness 2>/dev/null || true
            [ -w "/dev/memcg/dsh/memory.anno_writeback_protected" ] && echo 1 > /dev/memcg/dsh/memory.anno_writeback_protected 2>/dev/null || true
            echo "$mpid" > /dev/memcg/dsh/cgroup.procs 2>/dev/null || true
            for cpid in $(pgrep -P "$mpid" 2>/dev/null); do
                echo "$cpid" > /dev/memcg/dsh/cgroup.procs 2>/dev/null || true
            done
        fi
    ) 9>&- &
    [ "$failed" = 0 ]
}

is_daemon_alive() {
    DAEMON_PID=$(cat "$FREEZER_PID_FILE" 2>/dev/null)
    proc_info "$DAEMON_PID" && [ "$PROC_STATE" != T ] &&
        [ "$(tr '\n' '\t' < "/proc/$DAEMON_PID/cmdline" | tr '\0' '\n')" = "sh
$SCRIPT_PATH
daemon" ]
}

# 对稳定的同一 inode 加锁，不删锁文件。进程退出后内核自动回收，无需猜测 PID 或争抢清锁。
# Android 工具集不含 flock 时，使用模块 rootfs 的 util-linux。后台任务一律关闭 fd 9。
enter_control() {
    local action="$1" n=0 retries=20
    case "$action" in
        wake|stop) retries=55 ;;
        scheduled) retries=30 ;;
        screen-off) retries=15 ;;
    esac
    if command -v flock >/dev/null 2>&1; then
        set -- flock
    elif [ -n "$ROOTFS" ] && [ -x "$ROOTFS/usr/bin/flock" ]; then
        set -- chroot "$ROOTFS" /usr/bin/flock
    else
        log_msg ERROR '无法串行化冻结操作 | code=control_unavailable'
        return 1
    fi
    # mksh 的 exec 9>> 默认对外部命令关闭 fd，且 exec 9>&- 可能留下持锁副本。
    # 由调用方按事务作用域打开，显式传给 flock，离开作用域即释放。
    while ! "$@" -n 9 9>&9 2>/dev/null; do
        # 显式进入优先于正在排队的自动冻结。即使调用方等不到回执，事务也能看到这次活动。
        if [ "$n" = 0 ] && [ "$action" = wake ] && read_main; then
            publish "$RESUMED" "$MAIN_PID $MAIN_TICKS $(date +%s)" || true
            is_daemon_alive && kill -USR1 "$DAEMON_PID" 2>/dev/null || true
        fi
        n=$((n + 1)); [ "$n" -le "$retries" ] || {
            log_msg ERROR '冻结控制锁未取得 | code=control_timeout'
            return 1
        }
        sleep 0.1
    done
}

start_daemon() {
    local n=0 child retries=${1:-15}
    is_daemon_alive && return 0
    [ -f "$ENABLED_FILE" ] && same_main && [ "$PROC_STATE" != T ] || return 1
    sh "$SCRIPT_PATH" daemon 9>&- </dev/null >/dev/null 2>&1 &
    child=$!
    # 只有子进程装好事件处理器后才会发布 PID；不把后台启动返回当作接管成功。
    while :; do
        [ -f "$FREEZER_PID_FILE" ] && is_daemon_alive && [ "$DAEMON_PID" = "$child" ] && return 0
        [ "$n" -lt "$retries" ] || break
        sleep 0.05; n=$((n + 1))
    done
    log_msg ERROR '等待冻结守护就绪超时 | code=daemon_timeout'
    return 1
}

stop_daemon() {
    if is_daemon_alive; then
        kill -TERM "$DAEMON_PID" 2>/dev/null || return 1
    fi
    rm -f "$FREEZER_PID_FILE"
}

clear_frozen() {
    rm -f "$STATE_FILE" "$DSH_DIR/freezer.state" "$CHILDREN"
}

# 同一把内核锁优先交给已核对的静默闹钟，普通亮屏、巡检与重复 wake 不得提前释放。
alarm_holds() {
    local pid ticks version due until
    [ -f "$ALARM" ] && read -r pid ticks version due until < "$ALARM" &&
        [ "$pid:$ticks" = "$MAIN_PID:$MAIN_TICKS" ] && unsigned "$until" || return 1
    ALARM_WAIT=$((until - $(date +%s) - 12))
    [ "$ALARM_WAIT" -gt 0 ] && [ "$ALARM_WAIT" -le 378 ]
}

arm_handoff() {
    local now hold until
    now=$(date +%s)
    [ -f "$ENABLED_FILE" ] && snapshot && [ "$VERSION:$DUE" = "$1:$2" ] &&
        [ "$VERSION" != 0 ] && [ "$DUE" -gt 0 ] && [ "$((DUE - now))" -le 300 ] || return 1
    if alarm_holds && grep -Fq " $VERSION $DUE " "$ALARM"; then return 0; fi
    # 迟到的合法广播只提供短暂接管窗口，不由脚本补投任务。
    hold=$((DUE - now + 90)); [ "$hold" -ge 60 ] || hold=60
    until=$((now + hold))
    # 广播已通过实例、时间和版本校验。即使内核拒绝持锁，也要尽力解冻并通知
    # 官方调度器校准，但绝不能向 APK 确认已接管。
    if ! acquire_wakelock "$hold" || ! publish "$ALARM" "$MAIN_PID $MAIN_TICKS $VERSION $DUE $until"; then
        HANDOFF_FAILED=1
        log_msg ERROR '定时唤醒锁不可用，尝试恢复核心 | code=lock_failed'
    fi
    return 0
}

do_wake() {
    local mode="$1" thawed=0
    HANDOFF_FAILED=0
    if ! read_main; then
        if [ ! -e "$PID_FILE" ] || { unsigned "$MAIN_PID" && [ ! -d "/proc/$MAIN_PID" ]; }; then
            echo 'ERR: stopped'
        fi
        return 1
    fi
    if [ "$mode" = scheduled ]; then
        arm_handoff "$2" "$3" || return 1
    elif [ "$PROC_STATE" != T ] && [ ! -f "$STATE_FILE" ] && [ ! -f "$CHILDREN" ] && is_daemon_alive; then
        # 运行中的重复唤醒不动锁、不重启守护，也不重新开始倒计时。
        wait_main running || return 1
        echo 'OK: wake'
        return 0
    fi
    same_main || return 1
    if [ "$PROC_STATE" = T ] || [ -f "$CHILDREN" ] || [ -f "$STATE_FILE" ]; then
        thaw_process_tree "$MAIN_PID" || return 1
        # 旧版也补建空清单：接管失败后重试不得再扫描并恢复用户后来暂停的作业。
        [ -d "$GUARD" ] || mkdir -p "$GUARD" || return 1
        : > "$CHILDREN" || return 1
        thawed=1
    fi
    wait_main running || return 1
    publish "$RESUMED" "$MAIN_PID $MAIN_TICKS $(date +%s)" || return 1
    # 已运行也必须通知 Host 校准深睡后的时钟；旧版没有 Host 时不破坏显式唤醒。
    if [ "$mode" = scheduled ]; then
        request_resume || return 1
    elif [ "$thawed" = 1 ] || ! is_daemon_alive; then
        request_resume || true
    fi
    if [ -f "$ENABLED_FILE" ]; then
        # 唤醒允许守护冷启动等待 40 × 50ms；仅确认存活，不发 USR1 触发首检。
        start_daemon 40 && is_daemon_alive && kill -0 "$DAEMON_PID" 2>/dev/null || return 1
    elif [ "$mode" = scheduled ]; then
        return 1
    fi
    wait_main running || return 1
    # 先确认守护接管和主进程实例，再提交解冻；失败时下次 wake 不能走运行中快路径。
    clear_frozen || return 1
    if [ "$thawed" = 1 ]; then
        log_msg WAKE "核心已解冻 | code=wake | PID=$MAIN_PID | source=$mode"
        notify_core_state 1 '解冻恢复'
    fi
    [ "$HANDOFF_FAILED" = 0 ] || return 1
    [ "$mode" != scheduled ] || log_msg ALARM "已接管定时唤醒 | code=scheduled | due=$3"
    echo "OK: $mode"
}

do_stop() {
    stop_daemon || return 1
    if read_main && { [ "$PROC_STATE" = T ] || [ -f "$CHILDREN" ] || [ -f "$STATE_FILE" ]; }; then
        thaw_process_tree "$MAIN_PID" || return 1
        request_resume || true
    fi
    release_wakelock
    rm -f "$ALARM" "$RESUMED"
    clear_frozen
}

permit_current() {
    local screen=0
    [ -f "$ENABLED_FILE" ] && [ "${PENDING:-0}" = 0 ] && [ "${EXITING:-0}" = 0 ] &&
        same_main && check_policy "$THRESHOLD" && [ "$REV:$NONCE" = "$WANT_REV:$WANT_NONCE" ] &&
        [ "$NOW" -ge "$REQUEST_AT" ] && [ "$((NOW - REQUEST_AT))" -lt 4 ] &&
        cmp -s "$GUARD/state" "$GUARD/reply" || return 1
    [ "$1" = screen ] || return 0
    if is_screen_on; then screen=1; else [ "$?" = 1 ] || return 1; fi
    # dumpsys 可能阻塞；返回后重新校验许可、用户操作和审批。
    [ "$screen" = "$SCREEN" ] && ! approval_pending && permit_current
}

request_permit() {
    local n=0
    WANT_REV=$REV
    REQUEST_AT=$(date +%s)
    WANT_NONCE=$(cat /proc/sys/kernel/random/uuid 2>/dev/null)
    if [ -z "$WANT_NONCE" ] || ! publish "$GUARD/request" "1 $MAIN_PID $MAIN_TICKS $REV $WANT_NONCE"; then
        DENY=unknown; log_denied; return 1
    fi
    while [ "$n" -lt 37 ]; do
        if [ -f "$GUARD/reply" ] && grep -Fq " $WANT_NONCE " "$GUARD/reply"; then
            permit_current && return 0
            DENY=changed; log_denied; return 1
        fi
        [ "${PENDING:-0}" = 0 ] && [ "${EXITING:-0}" = 0 ] || break
        n=$((n + 1)); sleep 0.1
    done
    DENY=timeout; log_denied; return 1
}

commit_freeze() {
    local mode="$1" label='亮屏'
    mkdir -p "$GUARD" || return 1
    # LAN 代理或上轮回滚可能已经恢复主进程，不能覆盖尚未恢复的子进程记录。
    if [ -f "$CHILDREN" ] && ! resume_children; then
        log_msg ERROR '仍有子进程未恢复 | code=rollback_failed'
        return 1
    fi
    STOP_SENT=0
    # 不可逆的租期回收只能发生在 STOP 和最终复核都通过后。
    if ! freeze_process_tree "$MAIN_PID" "$mode" || ! same_main || [ "$PROC_STATE" != T ] ||
        ! echo FROZEN > "$STATE_FILE" || ! prepare_storage_for_freeze; then
        if [ "$STOP_SENT" = 1 ] && ! thaw_process_tree "$MAIN_PID" rollback; then
            log_msg ERROR '冻结异常，恢复未确认 | code=rollback_failed'
            notify_core_state 4 '冻结恢复未确认'
            return 1
        fi
        clear_frozen
        log_msg ERROR '冻结失败，已撤销 | code=freeze_failed'
        return 1
    fi
    # 若在等待存储锁时用户明确进入，立即恢复；普通亮屏的 PENDING 绝不能触发此路径。
    if ! same_main || [ "$PROC_STATE" != T ] ||
        { [ "$mode" = auto ] && read_resumed && [ "$RESUME_TIME" -ge "$REQUEST_AT" ]; }; then
        if ! thaw_process_tree "$MAIN_PID"; then
            log_msg ERROR '冻结期间接管失败 | code=rollback_failed'
            return 1
        fi
        clear_frozen
        request_resume || true
        PENDING=1
        log_msg CHECK '冻结期间用户已进入，核心已恢复 | code=changed'
        return 1
    fi
    echo FROZEN > "$DSH_DIR/freezer.state" 2>/dev/null || true
    if [ "$mode" = auto ]; then
        [ "$SCREEN" = 1 ] || label='息屏'
        log_msg FREEZE "${label}闲置，核心已冻结 | code=frozen | idle=$IDLE | PID=$MAIN_PID"
    else
        log_msg FREEZE_TEST "手动测试，核心已冻结 | code=manual | PID=$MAIN_PID"
    fi
    notify_core_state 2 '核心已冻结'
    rm -f "$ALARM"
    [ "$mode" = auto ] || release_wakelock
}

check_idle() {
    local n=0
    SCREEN=0 THRESHOLD=$IDLE_THRESHOLD_SCREEN_OFF NEXT=$CHECK_INTERVAL_SCREEN_OFF
    if ! read_main || [ ! -f "$ENABLED_FILE" ] || [ "$PROC_STATE" = T ]; then
        EXITING=1
        return
    fi
    # 在脚本锁到期前再次判断，避免任务在交接窗口内完成却要等到系统下次自然唤醒。
    if alarm_holds; then NEXT=$ALARM_WAIT; return; fi
    if is_screen_on; then
        SCREEN=1 THRESHOLD=$IDLE_THRESHOLD_SCREEN_ON NEXT=$CHECK_INTERVAL_SCREEN_ON
    elif [ "$?" != 1 ]; then
        log_msg CHECK '未冻结：无法确认屏幕状态 | code=screen_unknown'
        return
    fi
    if [ "$SCREEN" = 0 ]; then
        # 仅覆盖本轮复核。故障路径不会续成长锁，进程异常退出时由内核超时回收。
        acquire_wakelock 12 || log_msg ERROR '未取得息屏临时锁 | code=lock_failed'
    fi
    NOW=$(date +%s)
    if { ! fresh && request_resume; } || { [ "$SCREEN" = 0 ] && [ "$REASON" = agent ]; }; then
        # 任务完成和息屏广播可能略早于 Host 的去抖发布，仅在此交接窗口限时等待。
        while [ "$n" -lt 15 ]; do
            sleep 0.1; n=$((n + 1)); NOW=$(date +%s)
            fresh && [ "$REASON" != starting ] && [ "$REASON" != agent ] && break
        done
    fi
    approval_pending && return
    if ! check_policy "$THRESHOLD"; then
        log_denied
        if [ "$DENY" = recent ] && [ "$IDLE" -ge 0 ]; then
            [ "$((THRESHOLD - IDLE))" -ge "$NEXT" ] || NEXT=$((THRESHOLD - IDLE))
            if [ "$SCREEN" = 0 ] && acquire_wakelock "$((NEXT + 12))"; then KEEP_LOCK=1; fi
        fi
        return
    fi
    workers_busy report && return
    # 亮屏冻结也可能跨越深睡。无法取得限时内核锁时不要把未来的调度交给
    # 一个无法保证走时的唤醒流程；无计划时仍保留原有的主动冻结能力。
    if [ "$DUE" != 0 ] && ! acquire_wakelock 12; then
        log_msg CHECK '未冻结：无法确认定时唤醒锁可用 | code=lock_failed'
        return
    fi
    request_permit && ! approval_pending && ! workers_busy quiet && permit_current screen &&
        commit_freeze auto && EXITING=1
}

# 后台 sleep + 前台 wait：mksh 可在 wait 中立即响应 trap，且事件发生在
# wait 之前也会设置 PENDING。仅终止此守护自己的计时子进程。
interrupt_wait() {
    PENDING=1
    if [ -n "$WAITER" ] && proc_info "$WAITER" && [ "$PROC_PARENT" = "$$" ]; then
        kill -TERM "$WAITER" 2>/dev/null || true
    fi
}

wait_event() {
    [ "$PENDING" = 0 ] || return 0
    sleep "$1" & WAITER=$!
    [ "$PENDING" = 0 ] || interrupt_wait
    wait "$WAITER" 2>/dev/null || true
    WAITER=''
}

do_daemon() {
    PENDING=0 EXITING=0 WAITER=''
    trap 'interrupt_wait' USR1
    trap 'EXITING=1; interrupt_wait' TERM INT
    publish "$FREEZER_PID_FILE" "$$" || return 1
    log_msg START '闲置冻结守护已启动 | code=start | 巡检 10 分钟，息屏 5 分钟，亮屏 30 分钟'
    # 启动后先等 10 分钟再首次巡检，不做首检。
    wait_event "$CHECK_INTERVAL_SCREEN_ON"
    while [ "$EXITING" = 0 ]; do
        PENDING=0 KEEP_LOCK=0 NEXT=$CHECK_INTERVAL_SCREEN_ON
        if enter_control; then
            [ "$(cat "$FREEZER_PID_FILE" 2>/dev/null)" = "$$" ] || break
            check_idle
            [ "$KEEP_LOCK" = 1 ] || alarm_holds || release_wakelock
            [ "$EXITING" = 0 ] || rm -f "$FREEZER_PID_FILE"
        fi 9>>"$CONTROL_LOCK"
        [ "$EXITING" = 0 ] && wait_event "$NEXT"
    done
    return 0
}

prepare_storage_for_freeze() {
    local sg="/data/adb/dsha/scripts/storage-guard.sh"
    [ -f "$sg" ] || sg="$(cd "$(dirname "$0")" && pwd)/storage-guard.sh"
    [ -f "$sg" ] || return 0
    local out action
    out=$(sh "$sg" freeze-prep 9>&- 2>/dev/null) || {
        log_msg STORAGE '共享存储回收未确认 | code=storage_failed'
        return 1
    }
    action=$(printf '%s\n' "$out" | sed -n 's/^ACTION=//p' | head -n 1)
    if [ -n "$action" ]; then
        log_msg "STORAGE" "冻结时共享存储处理: $action"
    fi
}

do_freeze_now() {
    read_main || { log_msg ERROR '测试冻结未执行：无法确认核心进程 | code=main_unverified'; return 1; }
    [ "$PROC_STATE" != T ] || { log_msg CHECK '测试冻结未执行：核心已暂停 | code=already_frozen'; return 1; }
    commit_freeze manual || return 1
    stop_daemon
    echo "OK: Frozen PID $MAIN_PID"
}

do_command() {
    case "$1" in
        start|screen-off|screen-on)
            [ -f "$ENABLED_FILE" ] && read_main && [ "$PROC_STATE" != T ] || return 0
            if [ "$1" = screen-off ] && ! alarm_holds; then
                # 在 APK 的广播/任务锁交还之前先接管；最终期限由守护按实际闲置重设。
                acquire_wakelock 12 || log_msg ERROR '未取得息屏临时锁 | code=lock_failed'
            fi
            if [ "$1" != start ] && is_daemon_alive; then
                kill -USR1 "$DAEMON_PID" 2>/dev/null
                return $?
            fi
            start_daemon ;;
        stop) do_stop ;;
        wake|scheduled) do_wake "$@" ;;
        freeze-now) do_freeze_now ;;
        *) echo "Usage: $0 {start|stop|screen-off|screen-on|wake|scheduled version due|freeze-now|daemon}"; return 1 ;;
    esac
}

run_controlled() {
    if enter_control "$1"; then
        do_command "$@"
    elif [ "$1" = screen-off ] && is_daemon_alive; then
        kill -USR1 "$DAEMON_PID" 2>/dev/null
    else
        return 1
    fi 9>>"$CONTROL_LOCK"
}

case "$1" in
    daemon) do_daemon; exit $? ;;
    screen-on)
        # 提前使复核失效，避免亮屏事件卡在冻结事务之后。仅通知守护，绝不解冻。
        if is_daemon_alive && kill -USR1 "$DAEMON_PID" 2>/dev/null; then exit 0; fi ;;
esac
run_controlled "$@"; rc=$?
if [ "$rc" != 0 ]; then
    case "$1" in
        wake) log_msg ERROR '解冻接管失败 | code=wake_failed' ;;
        scheduled) log_msg ERROR '定时唤醒接管失败 | code=alarm_failed' ;;
    esac
fi
exit "$rc"
