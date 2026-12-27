#!/system/bin/sh
ROOTFS="/data/adb/dsha/rootfs"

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

mount_if_needed() {
    local target="$1"
    shift
    if ! is_mounted "$target"; then
        mkdir -p "$target" 2>/dev/null
        mount "$@" "$target"
    fi
}

# 确保必要的挂载点存在
mount_if_needed "$ROOTFS/dev" -o bind /dev

# 确保 $ROOTFS/dev/pts 与宿主 /dev/pts 共享一致的 bind 挂载
if grep -q " $ROOTFS/dev/pts devpts " /proc/mounts 2>/dev/null; then
    umount -l "$ROOTFS/dev/pts" 2>/dev/null || true
fi
mount_if_needed "$ROOTFS/dev/pts" -o bind /dev/pts

mkdir -p "$ROOTFS/dev/shm"
mount_if_needed "$ROOTFS/dev/shm" -t tmpfs tmpfs -o mode=1777
mkdir -p "$ROOTFS/dev/block"
mount_if_needed "$ROOTFS/dev/block" -t tmpfs tmpfs -o ro,mode=000
mount_if_needed "$ROOTFS/proc" -t proc proc
mount_if_needed "$ROOTFS/sys" -t sysfs sysfs
# 基础共享存储按需托管：仅确保 Download/DSHA 与软链，绝不在 term.sh 主动全盘挂载 /sdcard
STORAGE_GUARD="/data/adb/dsha/scripts/storage-guard.sh"
[ -f "$STORAGE_GUARD" ] || STORAGE_GUARD="$(cd "$(dirname "$0")" && pwd)/storage-guard.sh"
if [ -f "$STORAGE_GUARD" ]; then
    sh "$STORAGE_GUARD" init-base >/dev/null 2>&1 || true
else
    mkdir -p "$ROOTFS/sdcard/Download/DSHA/工作区" "$ROOTFS/root" "$ROOTFS/mnt/手机存储" 2>/dev/null || true
    ln -sfn /sdcard/Download/DSHA "$ROOTFS/root/内部存储" 2>/dev/null || true
    ln -sfn /mnt/手机存储 "$ROOTFS/mnt/sdcard" 2>/dev/null || true
fi

# 恢复标准终端设置
stty sane 2>/dev/null || true

# 智能终端调度：
# 1. 只有在标准输入为字符终端 ([ -t 0 ]) 时才调用 setsid -c -w；
# 2. 在管道/简易终端 (如 ProcessBuilder / Pipe) 中直接以 bash 运行，绝不执行 setsid 避免 ioctl 退出！
if [ -t 0 ] && [ -x "$ROOTFS/usr/bin/setsid" ]; then
    if [ $# -eq 0 ]; then
        exec chroot "$ROOTFS" /usr/bin/env -i \
            HOME=/root USER=root LOGNAME=root \
            PATH=/root/dsh-bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
            TERM="${TERM:-xterm-256color}" LANG=C.UTF-8 LC_ALL=C.UTF-8 \
            /usr/bin/setsid -c -w /bin/bash -c "cd /root && exec /bin/bash +m -l"
    else
        exec chroot "$ROOTFS" /usr/bin/env -i \
            HOME=/root USER=root LOGNAME=root \
            PATH=/root/dsh-bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
            TERM="${TERM:-xterm-256color}" LANG=C.UTF-8 LC_ALL=C.UTF-8 \
            /usr/bin/setsid -c -w /bin/bash "$@"
    fi
else
    # 简易终端或非 tty 环境：直接进入交互/执行模式，完全规避 setsid 的 ioctl 致命报错
    if [ $# -eq 0 ]; then
        exec chroot "$ROOTFS" /usr/bin/env -i \
            HOME=/root USER=root LOGNAME=root \
            PATH=/root/dsh-bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
            TERM="${TERM:-xterm-256color}" LANG=C.UTF-8 LC_ALL=C.UTF-8 \
            /bin/bash -c "cd /root && exec /bin/bash +m -l"
    else
        exec chroot "$ROOTFS" /usr/bin/env -i \
            HOME=/root USER=root LOGNAME=root \
            PATH=/root/dsh-bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
            TERM="${TERM:-xterm-256color}" LANG=C.UTF-8 LC_ALL=C.UTF-8 \
            /bin/bash "$@"
    fi
fi
