#!/system/bin/sh
ROOTFS="/data/adb/dsha/rootfs"
RUN_DIR="/data/adb/dsha/run"
PID_FILE="$RUN_DIR/dsh.pid"
START_PID_FILE="$RUN_DIR/start.pid"
CANCEL_FILE="$RUN_DIR/start.cancel"
NODE_PID_FILE="$ROOTFS/root/.dsh/.dsh-node.pid"

mkdir -p "$RUN_DIR" 2>/dev/null || true
# 0. 立即写入取消标记并终止仍在准备阶段的 start.sh，堵死启动中点击停止的竞态窗口
if [ ! -L "$CANCEL_FILE" ]; then
    echo "$$" > "$CANCEL_FILE" 2>/dev/null || true
fi

kill_pid_tree() {
    local _target_pid="$1"
    case "$_target_pid" in ""|*[!0-9]*) return 0 ;; esac
    if kill -0 "$_target_pid" 2>/dev/null; then
        pkill -9 -P "$_target_pid" 2>/dev/null || true
        kill -15 "$_target_pid" 2>/dev/null || true
        for _i in 1 2 3 4 5; do
            kill -0 "$_target_pid" 2>/dev/null || break
            sleep 0.1 2>/dev/null || sleep 1
        done
        kill -9 "$_target_pid" 2>/dev/null || true
    fi
}

is_pid_matching() {
    local _pid="$1"
    local _pattern="$2"
    case "$_pid" in ""|*[!0-9]*) return 1 ;; esac
    [ -r "/proc/$_pid/cmdline" ] || return 1
    tr "\0" " " < "/proc/$_pid/cmdline" 2>/dev/null | grep -Eq "$_pattern"
}

if [ -f "$START_PID_FILE" ] && [ ! -L "$START_PID_FILE" ]; then
    START_PID=$(cat "$START_PID_FILE" 2>/dev/null | tr -d " \r\n")
    if [ -n "$START_PID" ] && [ "$START_PID" != "$$" ] && is_pid_matching "$START_PID" "start\.sh"; then
        kill -15 "$START_PID" 2>/dev/null || true
        for _w in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
            kill -0 "$START_PID" 2>/dev/null || break
            sleep 0.1 2>/dev/null || sleep 1
        done
        if kill -0 "$START_PID" 2>/dev/null; then
            pkill -9 -P "$START_PID" 2>/dev/null || true
            kill -9 "$START_PID" 2>/dev/null || true
        fi
    fi
    rm -f "$START_PID_FILE" 2>/dev/null || true
fi

is_mounted() {
    local target="${1%/}"
    grep -q " $target " /proc/mounts 2>/dev/null || mountpoint -q "$target" 2>/dev/null
}

clean_umount() {
    local target="$1"
    while is_mounted "$target"; do
        umount -l "$target" 2>/dev/null || break
    done
}

# 1. 终止局域网反向代理守护进程（若存在）
if [ -f "/data/adb/dsha/scripts/lan-proxy.sh" ]; then
    sh "/data/adb/dsha/scripts/lan-proxy.sh" stop >/dev/null 2>&1 || true
else
    pkill -9 -f "dsha-lan-proxy.js" >/dev/null 2>&1 || true
    rm -f "$RUN_DIR/lan-proxy.pid" 2>/dev/null || true
fi

# 1.5 终止闲置休眠守护进程（若存在）
if [ -f "/data/adb/dsha/scripts/idle-freezer.sh" ]; then
    sh "/data/adb/dsha/scripts/idle-freezer.sh" stop >/dev/null 2>&1 || true
fi

# 2. 优先按 PID 精准终止主进程与属于该容器的直接子进程（毫秒级完成，杜绝遍历 /proc 的巨大卡死开销）
MAIN_PID=""
if [ -f "$PID_FILE" ] && [ ! -L "$PID_FILE" ]; then
    MAIN_PID=$(cat "$PID_FILE" 2>/dev/null | tr -d " \r\n")
    kill_pid_tree "$MAIN_PID"
    rm -f "$PID_FILE" 2>/dev/null || true
    rm -f "$ROOTFS/root/.dsh/dsh.pid" 2>/dev/null || true
fi
# 兜底：若 Node 刚拉起、尚未写入 dsh.pid，按 .dsh-node.pid 精准终止（校验 cmdline 防误杀复用 PID）
if [ -f "$NODE_PID_FILE" ] && [ ! -L "$NODE_PID_FILE" ]; then
    NODE_PID=$(cat "$NODE_PID_FILE" 2>/dev/null | tr -d " \r\n")
    if [ -n "$NODE_PID" ] && [ "$NODE_PID" != "$MAIN_PID" ] && is_pid_matching "$NODE_PID" "(dsha-node-supervisor|@deepseek-ai/dsh|/usr/local/bin/node)"; then
        kill_pid_tree "$NODE_PID"
    fi
    rm -f "$NODE_PID_FILE" 2>/dev/null || true
fi
rm -f "$RUN_DIR/port" 2>/dev/null || true
rm -f "$ROOTFS/root/.dsh/.auth_url" "$ROOTFS/root/.dsh/.launch_token" "$ROOTFS/root/.dsh/.lan_public_host" "$ROOTFS/root/.dsh/.lan_public_pid" "$ROOTFS/root/.dsh/.lan_native_pid" 2>/dev/null || true
rm -f "/data/data/com.dsha.fr/files/.auth_url" "/data/data/com.dsha.fr/files/.launch_token" 2>/dev/null || true

# 无论是否传入 --umount，停止核心时必须自动释放宿主与容器的物理块设备隔离，
# 确保外部底层调优工具（KonaBess、Scene、备份工具等）完全恢复正常访问！
clean_umount "$ROOTFS/dev/block"
clean_umount "/dev/block"
rm -f "$RUN_DIR/block_guard_state" 2>/dev/null || true
rm -f "/data/data/com.dsha.fr/files/.block_guard_disabled" 2>/dev/null || true

STORAGE_GUARD="/data/adb/dsha/scripts/storage-guard.sh"
[ -f "$STORAGE_GUARD" ] || STORAGE_GUARD="$(cd "$(dirname "$0")" && pwd)/storage-guard.sh"

# 3. 共享存储回收与可选完整卸载：
# - 普通停止：仅回收临时完整共享存储挂载，保留用户全局开关挂载及基础挂载点；
# - 显式传入 --umount：卸载全部共享存储与内核挂载点。
if [ "$1" = "--umount" ]; then
    if [ -f "$STORAGE_GUARD" ]; then
        sh "$STORAGE_GUARD" umount-all >/dev/null 2>&1 || true
    fi
    clean_umount "$ROOTFS/usr/share/fonts/android"
    clean_umount "$ROOTFS/mnt/手机存储"
    clean_umount "$ROOTFS/storage/emulated/0/Download/DSHA"
    clean_umount "$ROOTFS/sdcard/Download/DSHA"
    clean_umount "$ROOTFS/storage/emulated/0"
    clean_umount "$ROOTFS/sdcard"
    clean_umount "$ROOTFS/dev/block"
    clean_umount "$ROOTFS/dev/shm"
    clean_umount "$ROOTFS/dev/pts"
    clean_umount "$ROOTFS/dev"
    clean_umount "$ROOTFS/proc"
    clean_umount "$ROOTFS/sys"
else
    if [ -f "$STORAGE_GUARD" ]; then
        sh "$STORAGE_GUARD" freeze-prep >/dev/null 2>&1 || true
    fi
fi

# 动态同步 KernelSU / Magisk 模块描述状态
for p_mod in "/data/adb/modules/dsha_native/module.prop" \
             "/data/adb/modules_update/dsha_native/module.prop"; do
    if [ -f "$p_mod" ]; then
        sed -i "s|^description=.*|description=[⚪ 已停止] DSH for chroot 核心模块|" "$p_mod" 2>/dev/null || true
    fi
done

# 仅当取消标记仍归本次 stop.sh 所有时才清理，避免冲掉并发的新停止请求
if [ -f "$CANCEL_FILE" ] && [ ! -L "$CANCEL_FILE" ]; then
    _cancel_owner=$(cat "$CANCEL_FILE" 2>/dev/null | tr -d " \r\n")
    [ "$_cancel_owner" = "$$" ] && rm -f "$CANCEL_FILE" 2>/dev/null || true
fi

echo "STATUS:STOPPED"
# 核心正常关闭：通过 Shell 广播通道通知常驻通知替换为「大肥鱼已关闭」
am broadcast -a com.deepseekharness.app.ACTION_CORE_STATE --ei state 3 -p com.dsha.fr >/dev/null 2>&1 || true
exit 0
