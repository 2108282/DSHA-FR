#!/system/bin/sh
ROOTFS="/data/adb/dsha/rootfs"
RUN_DIR="/data/adb/dsha/run"
PID_FILE="$RUN_DIR/dsh.pid"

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
if [ -f "$PID_FILE" ]; then
    MAIN_PID=$(cat "$PID_FILE" 2>/dev/null)
    if [ -n "$MAIN_PID" ] && kill -0 "$MAIN_PID" 2>/dev/null; then
        # 仅杀该主进程派生的子进程（绝不误伤其他容器或宿主进程）
        pkill -9 -P "$MAIN_PID" 2>/dev/null || true
        kill -15 "$MAIN_PID" 2>/dev/null
        for i in 1 2 3; do
            kill -0 "$MAIN_PID" 2>/dev/null || break
            sleep 0.1 2>/dev/null || sleep 1
        done
        kill -9 "$MAIN_PID" 2>/dev/null || true
    fi
    rm -f "$PID_FILE" 2>/dev/null || true
    rm -f "$ROOTFS/root/.dsh/dsh.pid" 2>/dev/null || true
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

echo "STATUS:STOPPED"
# 核心正常关闭：通过 Shell 广播通道通知常驻通知替换为「大肥鱼已关闭」
am broadcast -a com.deepseekharness.app.ACTION_CORE_STATE --ei state 3 -p com.dsha.fr >/dev/null 2>&1 || true
exit 0
