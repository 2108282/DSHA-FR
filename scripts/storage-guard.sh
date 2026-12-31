#!/system/bin/sh
# ============================================================
# DSHA Storage Guard - 宿主侧共享存储按需挂载与生命周期状态机
#
# 架构约束：
# 1. 基础模式 (BASE)：仅挂载 /storage/emulated/0/Download/DSHA 至
#    $ROOTFS/sdcard/Download/DSHA 与 $ROOTFS/storage/emulated/0/Download/DSHA，
#    保留 /root/内部存储 -> /sdcard/Download/DSHA 与 /root/workspaces；
# 2. 完整共享存储：使用独立动态挂载点 /mnt/手机存储（软链别名 /mnt/sdcard），
#    严禁覆盖 /sdcard 父目录；未挂载时以只读空 tmpfs 守卫防止向空目录误写；
# 3. 状态机：BASE / PENDING / MOUNTING / TEMPORARY / GLOBAL / RELEASING / ERROR；
# 4. 串行互斥锁 + 授权批次 ID 校验 + 内核真实挂载校验 + 单调时钟 (/proc/uptime) 计时；
# 5. 临时挂载固定 10 分钟（挂载并校验成功后起算，不自动续期、普通访问不刷新），
#    到期立即普通解挂，若被占用进入 RELEASING 并每 30 秒重试一次；
# 6. 冻结前 (freeze-prep)：保留 GLOBAL；回收 TEMPORARY/RELEASING（优先普通解挂，
#    仍被占用时仅对独立动态挂载点 /mnt/手机存储 做延迟分离）。
# ============================================================

ROOTFS="${DSHA_ROOTFS:-/data/adb/dsha/rootfs}"
RUN_DIR="${DSHA_RUN_DIR:-/data/adb/dsha/run}"
STATE_DIR="$RUN_DIR/storage-guard"
LOCK_DIR="$STATE_DIR/lock"
LOCK_PID_FILE="$LOCK_DIR/pid"
STATE_FILE="$STATE_DIR/state"
BATCH_FILE="$STATE_DIR/batch_id"
GRANTED_MONO_FILE="$STATE_DIR/granted_mono"
EXPIRES_MONO_FILE="$STATE_DIR/expires_mono"
REASON_FILE="$STATE_DIR/reason"
ROOT_SESSION_FILE="$STATE_DIR/root_session_id"
WATCHER_PID_FILE="$STATE_DIR/watcher.pid"
GLOBAL_FLAG_FILE="$RUN_DIR/storage_global_enabled"

PROC_MOUNTS="${DSHA_PROC_MOUNTS:-/proc/mounts}"
MONO_UPTIME_FILE="${DSHA_MONO_UPTIME_FILE:-/proc/uptime}"
MOUNT_BIN="${DSHA_MOUNT_BIN:-mount}"
UMOUNT_BIN="${DSHA_UMOUNT_BIN:-umount}"
STAT_BIN="${DSHA_STAT_BIN:-stat}"
DEFAULT_TTL_SEC=600
RELEASE_RETRY_SEC="${DSHA_STORAGE_RETRY_SEC:-30}"
WATCH_SPAWN="${DSHA_STORAGE_WATCH_SPAWN:-1}"
SKIP_GUARD_TMPFS="${DSHA_STORAGE_SKIP_GUARD_TMPFS:-0}"

SCRIPT_PATH="${DSHA_STORAGE_GUARD_SCRIPT:-/data/adb/dsha/scripts/storage-guard.sh}"
if [ ! -f "$SCRIPT_PATH" ]; then
    SCRIPT_PATH="$0"
fi

if [ -n "${DSHA_HOST_STORAGE:-}" ]; then
    HOST_STORAGE="$DSHA_HOST_STORAGE"
elif [ -d "/storage/emulated/0" ]; then
    HOST_STORAGE="/storage/emulated/0"
elif [ -d "/sdcard" ]; then
    HOST_STORAGE="/sdcard"
else
    HOST_STORAGE="/storage/emulated/0"
fi

HOST_DSHA_DIR="$HOST_STORAGE/Download/DSHA"
BASE_SDCARD_DSHA="$ROOTFS/sdcard/Download/DSHA"
BASE_EMULATED_DSHA="$ROOTFS/storage/emulated/0/Download/DSHA"
FULL_MOUNT_POINT="$ROOTFS/mnt/手机存储"
FULL_ALIAS_LINK="$ROOTFS/mnt/sdcard"
GUARD_SOURCE="dsha_storage_guard"

mkdir -p "$RUN_DIR" "$STATE_DIR" 2>/dev/null || true

now_mono() {
    if [ -r "$MONO_UPTIME_FILE" ]; then
        local raw sec
        IFS=' ' read -r raw _ < "$MONO_UPTIME_FILE" 2>/dev/null || raw=""
        sec="${raw%%.*}"
        case "$sec" in
            ''|*[!0-9]*) ;;
            *) printf '%s\n' "$sec"; return 0 ;;
        esac
    fi
    return 1  # 不混用墙钟和 uptime
}

sanitize_token() {
    printf '%s' "$1" | tr -cd 'A-Za-z0-9_.:-' | cut -c1-200
}

sanitize_reason() {
    printf '%s' "$1" | tr '\r\n' '  ' | cut -c1-160
}

gen_batch_id() {
    local u=""
    if [ -r /proc/sys/kernel/random/uuid ]; then
        u=$(cat /proc/sys/kernel/random/uuid 2>/dev/null | tr 'A-F' 'a-f')
    fi
    if [ -z "$u" ]; then
        u="batch-$(now_mono)-$$"
    fi
    printf '%s\n' "$u"
}

read_file_trimmed() {
    [ -f "$1" ] || return 0
    tr -d '\r\n' < "$1" 2>/dev/null || true
}

write_atomic() {
    local target="$1"
    local value="$2"
    local tmp="${target}.tmp.$$"
    printf '%s\n' "$value" > "$tmp" 2>/dev/null && mv -f "$tmp" "$target" 2>/dev/null || rm -f "$tmp" 2>/dev/null
}

# 状态、重入和回收使用同一时钟，异常读数不得延长授权。
lease_remaining() {
    local now_m granted_m exp_m
    now_m=$(now_mono) || return 1
    granted_m=$(read_file_trimmed "$GRANTED_MONO_FILE")
    exp_m=$(read_file_trimmed "$EXPIRES_MONO_FILE")
    case "$granted_m" in ''|*[!0-9]*) return 1 ;; esac
    case "$exp_m" in ''|*[!0-9]*) return 1 ;; esac
    [ "$granted_m" -le "$now_m" ] && [ "$now_m" -lt "$exp_m" ] &&
        [ "$exp_m" -eq "$((granted_m + DEFAULT_TTL_SEC))" ] || return 1
    printf '%s\n' "$((exp_m - now_m))"
}

read_state() {
    local s
    s=$(read_file_trimmed "$STATE_FILE")
    case "$s" in
        BASE|PENDING|MOUNTING|TEMPORARY|GLOBAL|RELEASING|ERROR) printf '%s\n' "$s" ;;
        *) printf 'BASE\n' ;;
    esac
}

set_state() {
    local st="$1"
    local reason="${2:-}"
    write_atomic "$STATE_FILE" "$st"
    write_atomic "$REASON_FILE" "$(sanitize_reason "$reason")"
}

is_global_enabled() {
    [ -f "$GLOBAL_FLAG_FILE" ] && [ "$(read_file_trimmed "$GLOBAL_FLAG_FILE")" = "1" ]
}

LOCK_HELD=0
acquire_lock() {
    local tries=0
    while ! mkdir "$LOCK_DIR" 2>/dev/null; do
        tries=$((tries + 1))
        if [ "$tries" -ge 50 ]; then
            # 超过 5 秒仍未拿到锁，检查持锁进程是否已死
            local lpid
            lpid=$(read_file_trimmed "$LOCK_PID_FILE")
            if [ -z "$lpid" ] || ! kill -0 "$lpid" 2>/dev/null; then
                rm -rf "$LOCK_DIR" 2>/dev/null || true
                tries=0
                continue
            fi
            return 1
        fi
        sleep 0.1 2>/dev/null || sleep 1
    done
    LOCK_HELD=1
    printf '%s\n' "$$" > "$LOCK_PID_FILE" 2>/dev/null || true
    return 0
}

release_lock() {
    if [ "$LOCK_HELD" = "1" ]; then
        LOCK_HELD=0
        rm -rf "$LOCK_DIR" 2>/dev/null || true
    fi
}

# 检查指定路径在 /proc/mounts 中是否存在精确挂载项（不含 dsha_storage_guard）
has_non_guard_mount_entry() {
    local target="${1%/}"
    [ -r "$PROC_MOUNTS" ] || return 1
    if command -v awk >/dev/null 2>&1; then
        awk -v t="$target" -v g="$GUARD_SOURCE" '$2 == t && $1 != g { found=1; exit } END { exit !found }' "$PROC_MOUNTS" 2>/dev/null
    else
        grep -F " $target " "$PROC_MOUNTS" 2>/dev/null | grep -vq "^$GUARD_SOURCE "
    fi
}

# 检查指定路径是否挂载了 dsha_storage_guard 只读空目录防误写保护
has_guard_mount_entry() {
    local target="${1%/}"
    [ -r "$PROC_MOUNTS" ] || return 1
    if command -v awk >/dev/null 2>&1; then
        awk -v t="$target" -v g="$GUARD_SOURCE" '$2 == t && $1 == g { found=1; exit } END { exit !found }' "$PROC_MOUNTS" 2>/dev/null
    else
        grep -F "$GUARD_SOURCE $target " "$PROC_MOUNTS" >/dev/null 2>&1
    fi
}

has_any_mount_entry() {
    local target="${1%/}"
    [ -r "$PROC_MOUNTS" ] || return 1
    if command -v awk >/dev/null 2>&1; then
        awk -v t="$target" '$2 == t { found=1; exit } END { exit !found }' "$PROC_MOUNTS" 2>/dev/null
    else
        grep -Fq " $target " "$PROC_MOUNTS" 2>/dev/null
    fi
}

# 真实挂载校验：同时校验挂载表、内核设备号及 inode 一致与目录可读探活
is_bind_mount_alive() {
    local target="${1%/}"
    local source="${2%/}"
    has_non_guard_mount_entry "$target" || return 1
    [ -d "$source" ] || return 1
    [ -d "$target" ] || return 1
    local host_dev target_dev
    host_dev=$("$STAT_BIN" -Lc %d:%i "$source" 2>/dev/null)
    target_dev=$("$STAT_BIN" -Lc %d:%i "$target" 2>/dev/null)
    if [ -z "$host_dev" ] || [ -z "$target_dev" ] || [ "$host_dev" != "$target_dev" ]; then
        return 1
    fi
    if command -v timeout >/dev/null 2>&1; then
        timeout 2 ls -d "$target" >/dev/null 2>&1
    else
        ls -d "$target" >/dev/null 2>&1
    fi
}

is_full_mounted_real() {
    is_bind_mount_alive "$FULL_MOUNT_POINT" "$HOST_STORAGE"
}

install_empty_dir_guard() {
    mkdir -p "$FULL_MOUNT_POINT" 2>/dev/null || true
    [ "$SKIP_GUARD_TMPFS" = "1" ] && return 0
    if has_non_guard_mount_entry "$FULL_MOUNT_POINT"; then
        return 0
    fi
    if ! has_guard_mount_entry "$FULL_MOUNT_POINT"; then
        "$MOUNT_BIN" -t tmpfs -o ro,mode=000,size=4k "$GUARD_SOURCE" "$FULL_MOUNT_POINT" >/dev/null 2>&1 || true
    fi
}

remove_empty_dir_guard() {
    local guard_tries=0
    while has_guard_mount_entry "$FULL_MOUNT_POINT"; do
        guard_tries=$((guard_tries + 1))
        [ "$guard_tries" -gt 5 ] && break
        "$UMOUNT_BIN" "$FULL_MOUNT_POINT" >/dev/null 2>&1 || "$UMOUNT_BIN" -l "$FULL_MOUNT_POINT" >/dev/null 2>&1 || break
    done
}

# 清理独立动态挂载点上的全部非守卫层（仅用普通解挂，绝不静默 umount -l）
try_normal_umount_full() {
    local tries=0
    while has_non_guard_mount_entry "$FULL_MOUNT_POINT"; do
        tries=$((tries + 1))
        [ "$tries" -gt 8 ] && return 1
        if ! "$UMOUNT_BIN" "$FULL_MOUNT_POINT" >/dev/null 2>&1; then
            return 1
        fi
    done
    ! has_non_guard_mount_entry "$FULL_MOUNT_POINT"
}

# 冻结兜底专用：仅在普通解挂失败后，对独立动态挂载点执行延迟分离
force_lazy_umount_full() {
    local tries=0
    while has_non_guard_mount_entry "$FULL_MOUNT_POINT"; do
        tries=$((tries + 1))
        [ "$tries" -gt 8 ] && break
        "$UMOUNT_BIN" -l "$FULL_MOUNT_POINT" >/dev/null 2>&1 || break
    done
    ! has_non_guard_mount_entry "$FULL_MOUNT_POINT"
}

stop_watcher() {
    local wpid
    wpid=$(read_file_trimmed "$WATCHER_PID_FILE")
    if [ -n "$wpid" ] && [ "$wpid" != "$$" ] && kill -0 "$wpid" 2>/dev/null; then
        kill "$wpid" 2>/dev/null || true
    fi
    rm -f "$WATCHER_PID_FILE" 2>/dev/null || true
}

start_watcher() {
    local batch_id="$1"
    stop_watcher
    [ "$WATCH_SPAWN" = "1" ] || return 0
    if command -v setsid >/dev/null 2>&1; then
        setsid sh "$SCRIPT_PATH" watch "$batch_id" </dev/null >/dev/null 2>&1 &
    else
        sh "$SCRIPT_PATH" watch "$batch_id" </dev/null >/dev/null 2>&1 &
    fi
    write_atomic "$WATCHER_PID_FILE" "$!"
}

ensure_symlinks() {
    mkdir -p "$ROOTFS/mnt" "$ROOTFS/root" 2>/dev/null || true
    mkdir -p "$FULL_MOUNT_POINT" 2>/dev/null || true
    # 非重复别名软链 /mnt/sdcard -> /mnt/手机存储，严禁覆盖 /sdcard 父目录
    ln -sfn "/mnt/手机存储" "$FULL_ALIAS_LINK" 2>/dev/null || true
    # 保留 /root/内部存储 -> /sdcard/Download/DSHA
    ln -sfn "/sdcard/Download/DSHA" "$ROOTFS/root/内部存储" 2>/dev/null || true
}

# 清理旧版本可能遗留在 /sdcard 或 /storage/emulated/0 父目录的全盘 bind 挂载
cleanup_legacy_parent_full_mounts() {
    for legacy_mp in "$ROOTFS/sdcard" "$ROOTFS/storage/emulated/0"; do
        if has_any_mount_entry "$legacy_mp"; then
            "$UMOUNT_BIN" "$legacy_mp" >/dev/null 2>&1 || "$UMOUNT_BIN" -l "$legacy_mp" >/dev/null 2>&1 || true
        fi
    done
}

base_ready() {
    is_bind_mount_alive "$BASE_SDCARD_DSHA" "$HOST_DSHA_DIR" &&
        is_bind_mount_alive "$BASE_EMULATED_DSHA" "$HOST_DSHA_DIR" &&
        [ "$(readlink "$ROOTFS/root/内部存储" 2>/dev/null)" = /sdcard/Download/DSHA ]
}

mount_base_dsha() {
    local target
    [ -r "$PROC_MOUNTS" ] && [ -d "$HOST_STORAGE" ] || return 1
    # 工作区只在宿主源创建；未挂载时绝不向容器内同名空目录写入。
    mkdir -p "$HOST_DSHA_DIR/工作区" 2>/dev/null || return 1
    cleanup_legacy_parent_full_mounts
    if has_any_mount_entry "$ROOTFS/sdcard" || has_any_mount_entry "$ROOTFS/storage/emulated/0"; then
        return 1
    fi
    for target in "$BASE_SDCARD_DSHA" "$BASE_EMULATED_DSHA"; do
        [ ! -L "$target" ] || return 1
        if has_non_guard_mount_entry "$target"; then
            if is_bind_mount_alive "$target" "$HOST_DSHA_DIR"; then
                continue
            fi
            "$UMOUNT_BIN" "$target" >/dev/null 2>&1 || "$UMOUNT_BIN" -l "$target" >/dev/null 2>&1 || return 1
        fi
        mkdir -p "$target" 2>/dev/null || return 1
        "$MOUNT_BIN" -o bind "$HOST_DSHA_DIR" "$target" >/dev/null 2>&1 || return 1
        is_bind_mount_alive "$target" "$HOST_DSHA_DIR" || return 1
    done
    ensure_symlinks
    [ "$(readlink "$ROOTFS/root/内部存储" 2>/dev/null)" = /sdcard/Download/DSHA ]
}

require_base() {
    mount_base_dsha && return 0
    # 不覆盖已有租约或回收状态，避免 watcher 丢失仍需回收的动态挂载。
    emit_status "base_mount_failed"
    return 1
}

mount_full_storage_locked() {
    local target_state="$1"
    local batch_id="$2"
    local ttl_sec="$3"
    local root_session="$4"
    local reason="$5"

    ensure_symlinks
    set_state "PENDING" "$reason"
    set_state "MOUNTING" "$reason"

    if [ ! -d "$HOST_STORAGE" ]; then
        install_empty_dir_guard
        set_state "ERROR" "host_storage_missing"
        return 1
    fi

    remove_empty_dir_guard

    if has_non_guard_mount_entry "$FULL_MOUNT_POINT"; then
        if ! is_full_mounted_real; then
            # 清理失效 FUSE 挂载层后再重建
            "$UMOUNT_BIN" "$FULL_MOUNT_POINT" >/dev/null 2>&1 || "$UMOUNT_BIN" -l "$FULL_MOUNT_POINT" >/dev/null 2>&1 || true
        fi
    fi

    if ! is_full_mounted_real; then
        mkdir -p "$FULL_MOUNT_POINT" 2>/dev/null || true
        if ! "$MOUNT_BIN" -o bind "$HOST_STORAGE" "$FULL_MOUNT_POINT" >/dev/null 2>&1; then
            install_empty_dir_guard
            set_state "ERROR" "bind_mount_failed"
            return 1
        fi
    fi

    if ! is_full_mounted_real; then
        "$UMOUNT_BIN" "$FULL_MOUNT_POINT" >/dev/null 2>&1 || "$UMOUNT_BIN" -l "$FULL_MOUNT_POINT" >/dev/null 2>&1 || true
        install_empty_dir_guard
        set_state "ERROR" "mount_verify_failed"
        return 1
    fi

    local now_m
    if ! now_m=$(now_mono) && [ "$target_state" = "TEMPORARY" ]; then
        if try_normal_umount_full; then
            install_empty_dir_guard
            set_state "ERROR" "monotonic_clock_unavailable"
        else
            defer_release "clock_error_waiting_release"
        fi
        return 1
    fi
    write_atomic "$BATCH_FILE" "$batch_id"
    write_atomic "$GRANTED_MONO_FILE" "$now_m"
    write_atomic "$ROOT_SESSION_FILE" "$root_session"

    if [ "$target_state" = "GLOBAL" ]; then
        write_atomic "$EXPIRES_MONO_FILE" "0"
        set_state "GLOBAL" "$reason"
        stop_watcher
    else
        local exp=$((now_m + ttl_sec))
        write_atomic "$EXPIRES_MONO_FILE" "$exp"
        set_state "TEMPORARY" "$reason"
        start_watcher "$batch_id"
    fi
    return 0
}

emit_status() {
    local st global_en mounted rem batch reason base_ok=0
    base_ready && base_ok=1
    st=$(read_state)
    global_en=0
    is_global_enabled && global_en=1
    mounted=0
    is_full_mounted_real && mounted=1
    batch=$(read_file_trimmed "$BATCH_FILE")
    reason=$(read_file_trimmed "$REASON_FILE")
    rem=0

    if [ -n "${1:-}" ]; then
        st="ERROR"
        reason="$1"
    elif [ "$st" = "BASE" ] && [ "$base_ok" = 0 ] && [ "$ACTION" != umount-all ]; then
        st="ERROR"
        reason="base_mount_unavailable"
    elif [ "$st" = "TEMPORARY" ]; then
        rem=$(lease_remaining) || rem=0
    fi

    printf 'STATE=%s\n' "$st"
    printf 'GLOBAL_ENABLED=%s\n' "$global_en"
    printf 'MOUNTED=%s\n' "$mounted"
    printf 'PATH=/mnt/手机存储\n'
    printf 'ALIAS=/mnt/sdcard\n'
    printf 'BASE_READY=%s\n' "$base_ok"
    printf 'BASE_PATH=/sdcard/Download/DSHA\n'
    printf 'REMAINING_SEC=%s\n' "$rem"
    printf 'BATCH_ID=%s\n' "$batch"
    printf 'REASON=%s\n' "$reason"
}

cmd_init_base() {
    local rc=0
    acquire_lock || exit 1
    trap 'release_lock' EXIT INT TERM
    require_base || return 1
    if is_global_enabled; then
        local batch_id
        batch_id=$(read_file_trimmed "$BATCH_FILE")
        [ -n "$batch_id" ] || batch_id=$(gen_batch_id)
        if is_full_mounted_real; then
            write_atomic "$BATCH_FILE" "$batch_id"
            write_atomic "$EXPIRES_MONO_FILE" "0"
            set_state "GLOBAL" "global_enabled"
            stop_watcher
        else
            mount_full_storage_locked "GLOBAL" "$batch_id" 0 "" "global_init" || rc=$?
        fi
    else
        local st
        st=$(read_state)
        if [ "$st" = "TEMPORARY" ] && is_full_mounted_real; then
            if lease_remaining >/dev/null; then
                # 仍在有效临时租约期内的 term.sh 等重入，保持当前状态不刷新计时
                release_lock
                trap - EXIT INT TERM
                emit_status
                return 0
            fi
        fi
        stop_watcher
        if has_non_guard_mount_entry "$FULL_MOUNT_POINT"; then
            if try_normal_umount_full; then
                install_empty_dir_guard
                write_atomic "$EXPIRES_MONO_FILE" "0"
                write_atomic "$BATCH_FILE" ""
                set_state "BASE" "base_only"
            else
                local rbatch
                rbatch=$(gen_batch_id)
                write_atomic "$BATCH_FILE" "$rbatch"
                write_atomic "$EXPIRES_MONO_FILE" "0"
                set_state "RELEASING" "init_busy_waiting_release"
                start_watcher "$rbatch"
            fi
        else
            install_empty_dir_guard
            write_atomic "$EXPIRES_MONO_FILE" "0"
            write_atomic "$BATCH_FILE" ""
            set_state "BASE" "base_only"
        fi
    fi
    release_lock
    trap - EXIT INT TERM
    emit_status
    return "$rc"
}

cmd_mount_temp() {
    local batch_id="" ttl_sec="$DEFAULT_TTL_SEC" root_session=""
    while [ $# -gt 0 ]; do
        case "$1" in
            --batch) [ $# -ge 2 ] || { shift; break; }; batch_id=$(sanitize_token "$2"); shift 2 ;;
            --ttl) [ $# -ge 2 ] || { shift; break; }; ttl_sec="$2"; shift 2 ;;
            --root-session) [ $# -ge 2 ] || { shift; break; }; root_session=$(sanitize_token "$2"); shift 2 ;;
            *) shift ;;
        esac
    done
    if [ "$ttl_sec" != "$DEFAULT_TTL_SEC" ] || [ -z "$batch_id" ] || [ -z "$root_session" ]; then
        emit_status "invalid_temp_request"
        return 1
    fi

    acquire_lock || exit 1
    trap 'release_lock' EXIT INT TERM
    require_base || return 1

    # 已处于用户开启的全局挂载态：绝不降级为临时挂载
    if is_global_enabled; then
        if ! is_full_mounted_real; then
            emit_status "global_mount_unavailable"
            return 1
        fi
        set_state "GLOBAL" "already_global"
        release_lock
        trap - EXIT INT TERM
        emit_status
        return 0
    fi

    # 同批次只可查询尚有效的同一租约，不换归属、不重挂、不续期。
    if [ "$(read_file_trimmed "$BATCH_FILE")" = "$batch_id" ]; then
        if [ "$(read_state)" != "TEMPORARY" ] ||
            [ "$(read_file_trimmed "$ROOT_SESSION_FILE")" != "$root_session" ] ||
            ! lease_remaining >/dev/null || ! is_full_mounted_real; then
            emit_status "batch_unavailable"
            return 1
        fi
        emit_status
        return 0
    fi
    if ! now_mono >/dev/null; then
        emit_status "monotonic_clock_unavailable"
        return 1
    fi

    local rc=0
    mount_full_storage_locked "TEMPORARY" "$batch_id" "$ttl_sec" "$root_session" "temp_mount" || rc=$?
    release_lock
    trap - EXIT INT TERM
    emit_status
    return "$rc"
}

cmd_global_on() {
    acquire_lock || exit 1
    trap 'release_lock' EXIT INT TERM
    require_base || return 1
    write_atomic "$GLOBAL_FLAG_FILE" "1"
    local batch_id
    batch_id=$(gen_batch_id)
    local rc=0
    mount_full_storage_locked "GLOBAL" "$batch_id" 0 "" "global_enabled" || rc=$?
    release_lock
    trap - EXIT INT TERM
    emit_status
    return "$rc"
}

cmd_global_off() {
    acquire_lock || exit 1
    trap 'release_lock' EXIT INT TERM
    write_atomic "$GLOBAL_FLAG_FILE" "0"
    stop_watcher
    write_atomic "$EXPIRES_MONO_FILE" "0"
    write_atomic "$ROOT_SESSION_FILE" ""

    if has_non_guard_mount_entry "$FULL_MOUNT_POINT"; then
        if try_normal_umount_full; then
            install_empty_dir_guard
            write_atomic "$BATCH_FILE" ""
            set_state "BASE" "global_disabled"
        else
            local rbatch
            rbatch=$(gen_batch_id)
            write_atomic "$BATCH_FILE" "$rbatch"
            set_state "RELEASING" "busy_waiting_release"
            start_watcher "$rbatch"
        fi
    else
        install_empty_dir_guard
        write_atomic "$BATCH_FILE" ""
        set_state "BASE" "global_disabled"
    fi
    release_lock
    trap - EXIT INT TERM
    emit_status
}

# 普通和延迟解挂均未完成时维持回收，不能报 BASE。
defer_release() {
    local rbatch
    rbatch=$(gen_batch_id)
    write_atomic "$BATCH_FILE" "$rbatch"
    write_atomic "$EXPIRES_MONO_FILE" "0"
    write_atomic "$ROOT_SESSION_FILE" ""
    set_state "RELEASING" "$1"
    start_watcher "$rbatch"
}

cmd_release() {
    local force_lazy=0 rc=0 owner=""
    while [ $# -gt 0 ]; do
        case "$1" in
            --force-lazy) force_lazy=1; shift ;;
            --root-session) [ -n "${2:-}" ] || return 1; owner="$2"; shift 2 ;;
            *) shift ;;
        esac
    done

    acquire_lock || exit 1
    trap 'release_lock' EXIT INT TERM
    if is_global_enabled; then
        # 全局挂载开关开启时，release 不擅自改写用户全局开关
        release_lock
        trap - EXIT INT TERM
        emit_status
        return 0
    fi
    # 仅管理端可不带归属；普通请求不得提前解除另一个对话的有效挂载。
    if [ -n "$owner" ] && [ "$(read_state)" = TEMPORARY ] &&
       [ "$(read_file_trimmed "$ROOT_SESSION_FILE")" != "$owner" ]; then
        emit_status "wrong_owner"
        return 1
    fi
    stop_watcher
    write_atomic "$EXPIRES_MONO_FILE" "0"
    write_atomic "$ROOT_SESSION_FILE" ""

    if has_non_guard_mount_entry "$FULL_MOUNT_POINT"; then
        if try_normal_umount_full; then
            install_empty_dir_guard
            write_atomic "$BATCH_FILE" ""
            set_state "BASE" "released"
        elif [ "$force_lazy" = "1" ] && force_lazy_umount_full; then
            install_empty_dir_guard
            write_atomic "$BATCH_FILE" ""
            set_state "BASE" "released_lazy"
        else
            defer_release "busy_waiting_release"
            [ "$force_lazy" = "1" ] && rc=1
        fi
    else
        install_empty_dir_guard
        write_atomic "$BATCH_FILE" ""
        set_state "BASE" "released"
    fi
    release_lock
    trap - EXIT INT TERM
    emit_status
    return "$rc"
}

# 冻结前安全回收：全局挂载保留；临时/等待解挂优先普通解挂，仍被占用时仅对独立动态挂载点做延迟分离
cmd_freeze_prep() {
    acquire_lock || exit 1
    trap 'release_lock' EXIT INT TERM
    if is_global_enabled; then
        release_lock
        trap - EXIT INT TERM
        printf 'ACTION=PRESERVED_GLOBAL\n'
        emit_status
        return 0
    fi

    stop_watcher
    write_atomic "$EXPIRES_MONO_FILE" "0"
    write_atomic "$ROOT_SESSION_FILE" ""
    local action="ALREADY_BASE"
    if has_non_guard_mount_entry "$FULL_MOUNT_POINT"; then
        if try_normal_umount_full; then
            action="RELEASED_NORMAL"
        elif force_lazy_umount_full; then
            action="RELEASED_LAZY_DETACH"
        else
            defer_release "freeze_waiting_release"
            printf 'ACTION=RELEASE_PENDING\n'
            emit_status
            return 1
        fi
    fi
    install_empty_dir_guard
    write_atomic "$BATCH_FILE" ""
    set_state "BASE" "frozen_released"
    release_lock
    trap - EXIT INT TERM
    printf 'ACTION=%s\n' "$action"
    emit_status
}

# 单次到期/占用解挂检查（供 watch 守护进程和单测调用）
cmd_tick() {
    local expected_batch="${1:-}"
    acquire_lock || return 1
    trap 'release_lock' EXIT INT TERM

    local st cur_batch rem
    st=$(read_state)
    cur_batch=$(read_file_trimmed "$BATCH_FILE")

    if [ -n "$expected_batch" ] && [ "$cur_batch" != "$expected_batch" ]; then
        release_lock
        trap - EXIT INT TERM
        printf 'TICK=STALE_BATCH\n'
        return 0
    fi

    if is_global_enabled || [ "$st" = "GLOBAL" ]; then
        release_lock
        trap - EXIT INT TERM
        printf 'TICK=GLOBAL_ACTIVE\n'
        return 0
    fi

    if [ "$st" = "TEMPORARY" ]; then
        if rem=$(lease_remaining); then
            release_lock
            trap - EXIT INT TERM
            printf 'TICK=WAIT:%s\n' "$rem"
            return 0
        fi
        # 租约到期：立即尝试普通解挂（严禁普通到期直接 umount -l）
        if try_normal_umount_full; then
            install_empty_dir_guard
            write_atomic "$EXPIRES_MONO_FILE" "0"
            write_atomic "$BATCH_FILE" ""
            write_atomic "$ROOT_SESSION_FILE" ""
            set_state "BASE" "expired_released"
            release_lock
            trap - EXIT INT TERM
            printf 'TICK=RELEASED\n'
            return 0
        else
            set_state "RELEASING" "busy_waiting_release"
            release_lock
            trap - EXIT INT TERM
            printf 'TICK=RETRY:%s\n' "$RELEASE_RETRY_SEC"
            return 0
        fi
    elif [ "$st" = "RELEASING" ]; then
        if try_normal_umount_full; then
            install_empty_dir_guard
            write_atomic "$EXPIRES_MONO_FILE" "0"
            write_atomic "$BATCH_FILE" ""
            write_atomic "$ROOT_SESSION_FILE" ""
            set_state "BASE" "delayed_released"
            release_lock
            trap - EXIT INT TERM
            printf 'TICK=RELEASED\n'
            return 0
        else
            set_state "RELEASING" "busy_waiting_release"
            release_lock
            trap - EXIT INT TERM
            printf 'TICK=RETRY:%s\n' "$RELEASE_RETRY_SEC"
            return 0
        fi
    fi

    release_lock
    trap - EXIT INT TERM
    printf 'TICK=IDLE\n'
}

cmd_watch() {
    local batch_id="$1"
    [ -n "$batch_id" ] || exit 0
    while true; do
        local res
        res=$(cmd_tick "$batch_id" 2>/dev/null) || res="TICK=RETRY:$RELEASE_RETRY_SEC"
        case "$res" in
            TICK=WAIT:*)
                local wait_s="${res#TICK=WAIT:}"
                case "$wait_s" in ''|*[!0-9]*) wait_s=5 ;; esac
                [ "$wait_s" -gt 30 ] && wait_s=30
                [ "$wait_s" -lt 1 ] && wait_s=1
                sleep "$wait_s"
                ;;
            TICK=RETRY:*)
                local retry_s="${res#TICK=RETRY:}"
                case "$retry_s" in ''|*[!0-9]*) retry_s="$RELEASE_RETRY_SEC" ;; esac
                [ "$retry_s" -lt 1 ] && retry_s="$RELEASE_RETRY_SEC"
                sleep "$retry_s"
                ;;
            *)
                if [ "$(read_file_trimmed "$WATCHER_PID_FILE")" = "$$" ]; then
                    rm -f "$WATCHER_PID_FILE" 2>/dev/null || true
                fi
                exit 0
                ;;
        esac
    done
}

cmd_umount_all() {
    acquire_lock || exit 1
    trap 'release_lock' EXIT INT TERM
    if ! force_lazy_umount_full; then
        emit_status "umount_all_failed"
        return 1
    fi
    stop_watcher
    remove_empty_dir_guard
    for target in "$BASE_EMULATED_DSHA" "$BASE_SDCARD_DSHA" "$ROOTFS/storage/emulated/0" "$ROOTFS/sdcard"; do
        local tries=0
        while has_any_mount_entry "$target"; do
            tries=$((tries + 1))
            [ "$tries" -gt 8 ] && break
            "$UMOUNT_BIN" -l "$target" >/dev/null 2>&1 || break
        done
    done
    write_atomic "$EXPIRES_MONO_FILE" "0"
    write_atomic "$BATCH_FILE" ""
    write_atomic "$ROOT_SESSION_FILE" ""
    set_state "BASE" "umount_all"
    release_lock
    trap - EXIT INT TERM
    emit_status
}

ACTION="${1:-status}"
shift 2>/dev/null || true

case "$ACTION" in
    init-base)   cmd_init_base "$@" ;;
    mount-temp)  cmd_mount_temp "$@" ;;
    global-on)   cmd_global_on "$@" ;;
    global-off)  cmd_global_off "$@" ;;
    release)     cmd_release "$@" ;;
    freeze-prep) cmd_freeze_prep "$@" ;;
    tick)        cmd_tick "$@" ;;
    watch)       cmd_watch "$@" ;;
    umount-all)  cmd_umount_all "$@" ;;
    status)      emit_status ;;
    *)
        echo "Usage: $0 {init-base|mount-temp|global-on|global-off|release|freeze-prep|tick|watch|umount-all|status}" >&2
        exit 1
        ;;
esac
