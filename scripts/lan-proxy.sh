#!/system/bin/sh
# ============================================================
# DSHA Native - 局域网反向代理守护管理器 (LAN Reverse Proxy Manager)
# 保持 0.0.0.0:3081 监听，逐请求确认当前 LAN 接口/Host；认证由 DSH 原生负责。
# 支持操作: start | stop | restart | status；旧 token 操作仅返回退役提示。
# ============================================================

ACTION="${1:-status}"

# 环境自适应：检测是在宿主环境还是在容器内部运行
if [ -d "/data/adb/dsha/rootfs" ]; then
    ROOTFS="/data/adb/dsha/rootfs"
    RUN_DIR="/data/adb/dsha/run"
    IN_CONTAINER=0
else
    ROOTFS=""
    RUN_DIR="/data/adb/dsha/run"
    [ -d "$RUN_DIR" ] || RUN_DIR="/root/.dsh"
    IN_CONTAINER=1
fi

PID_FILE="$RUN_DIR/lan-proxy.pid"
ENABLED_FILE="$RUN_DIR/lan_enabled"
PORT_FILE="$RUN_DIR/port"
LAN_LOG="$RUN_DIR/lan-proxy.log"

if [ "$IN_CONTAINER" = "0" ]; then
    PROXY_JS="$ROOTFS/root/.dsh/dsha-lan-proxy.js"
    CONFIG_JS="$ROOTFS/root/.dsh/dsha-lan-config.js"
    RUNTIME_JS="$ROOTFS/root/.dsh/dsha-lan-runtime.js"
    NATIVE_PID_FILE="$ROOTFS/root/.dsh/.lan_native_pid"
else
    PROXY_JS="/root/.dsh/dsha-lan-proxy.js"
    CONFIG_JS="/root/.dsh/dsha-lan-config.js"
    RUNTIME_JS="/root/.dsh/dsha-lan-runtime.js"
    NATIVE_PID_FILE="/root/.dsh/.lan_native_pid"
fi
BOUND_HOST_FILE="$RUN_DIR/lan-proxy.host"

mkdir -p "$RUN_DIR" 2>/dev/null || true

get_lan_host() {
    [ -f "$CONFIG_JS" ] || return 1
    if [ "$IN_CONTAINER" = "0" ]; then
        chroot "$ROOTFS" /usr/local/bin/node /root/.dsh/dsha-lan-config.js address
    else
        /usr/local/bin/node "$CONFIG_JS" address
    fi
}

is_running() {
    if [ -f "$PID_FILE" ]; then
        PID=$(cat "$PID_FILE" 2>/dev/null)
        if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then
            return 0
        fi
    fi
    # 双重检查进程名
    if pgrep -f "dsha-lan-proxy.js" >/dev/null 2>&1; then
        return 0
    fi
    return 1
}

do_status() {
    if is_running; then
        PID=$(cat "$PID_FILE" 2>/dev/null)
        [ -z "$PID" ] && PID=$(pgrep -f "dsha-lan-proxy.js" 2>/dev/null | head -1)
        echo "STATUS:RUNNING PID:${PID:-未知} PORT:3081"
        HOST=$(get_lan_host 2>/dev/null)
        [ -n "$HOST" ] && echo "URL:http://$HOST:3081/"
        [ -z "$HOST" ] && echo "MESSAGE:监听已开启，等待局域网地址。"
        exit 0
    else
        echo "STATUS:STOPPED"
        exit 1
    fi
}

do_stop() {
    rm -f "$ENABLED_FILE" 2>/dev/null || true
    if [ -f "$PID_FILE" ]; then
        PID=$(cat "$PID_FILE" 2>/dev/null)
        if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then
            kill -15 "$PID" 2>/dev/null
            for i in 1 2 3; do
                kill -0 "$PID" 2>/dev/null || break
                sleep 0.1 2>/dev/null || sleep 1
            done
            kill -9 "$PID" 2>/dev/null || true
        fi
        rm -f "$PID_FILE" 2>/dev/null || true
    fi
    pkill -9 -f "dsha-lan-proxy.js" >/dev/null 2>&1 || true
    rm -f "$BOUND_HOST_FILE" 2>/dev/null || true
    echo "STATUS:STOPPED"
    return 0
}

do_token() {
    # 兼容旧 APK 的调用，但不再写入任何 LAN/设备桥凭据，不发送轮换信号。
    echo "STATUS:TOKEN_RETIRED"
    echo "MESSAGE:请打开局域网根地址并使用 DSH 原生配对登录。"
    exit 0
}

do_start() {
    touch "$ENABLED_FILE" 2>/dev/null || true

    if [ ! -f "$CONFIG_JS" ] || [ ! -f "$RUNTIME_JS" ]; then
        echo "STATUS:UPDATE_REQUIRED"
        echo "MESSAGE:请同时更新容器文件和基础控制脚本。"
        exit 1
    fi
    LAN_HOST=$(get_lan_host 2>/dev/null)
    NATIVE_PID=$(cat "$NATIVE_PID_FILE" 2>/dev/null)
    DSH_PID=$(cat "$RUN_DIR/dsh.pid" 2>/dev/null)
    if [ -z "$DSH_PID" ]; then
        DSH_PID=$(cat "$ROOTFS/root/.dsh/dsh.pid" 2>/dev/null)
    fi
    if [ -z "$DSH_PID" ] || ! kill -0 "$DSH_PID" 2>/dev/null; then
        echo "STATUS:CORE_NOT_RUNNING"
        exit 1
    fi
    if [ -z "$NATIVE_PID" ] || [ "$NATIVE_PID" != "$DSH_PID" ]; then
        echo "STATUS:RESTART_REQUIRED"
        echo "MESSAGE:模块更新后请重启一次 DSH 以装载原生局域网适配。"
        exit 1
    fi

    if is_running; then
        PID=$(cat "$PID_FILE" 2>/dev/null)
        [ -z "$PID" ] && PID=$(pgrep -f "dsha-lan-proxy.js" 2>/dev/null | head -1)
        BOUND_HOST=$(cat "$BOUND_HOST_FILE" 2>/dev/null)
        if [ "$BOUND_HOST" = "0.0.0.0" ]; then
            echo "STATUS:ALREADY_RUNNING PID:${PID:-未知} PORT:3081"
            [ -n "$LAN_HOST" ] && echo "URL:http://$LAN_HOST:3081/"
            [ -z "$LAN_HOST" ] && echo "MESSAGE:监听已开启，等待局域网地址。"
            exit 0
        fi
        # 只替换旧版/具体地址绑定的代理；切换网络绝不重启 DSH 主进程。
        do_stop
        touch "$ENABLED_FILE" 2>/dev/null || true
    fi

    # 获取 DSH 实际运行的主端口
    DSH_PORT="3080"
    [ -f "$PORT_FILE" ] && DSH_PORT=$(cat "$PORT_FILE" 2>/dev/null | tr -d " \n\r")
    case "$DSH_PORT" in ""|*[!0-9]*) DSH_PORT=3080 ;; esac

    # 确保 proxy 脚本存在
    if [ ! -f "$PROXY_JS" ]; then
        echo "ERROR: 找不到代理脚本 $PROXY_JS" >&2
        exit 1
    fi

    # 动态获取并写入宿主 App 真实 UID (自动替换旧的，自适应任何机型与重装)
    APP_UID=""
    if [ -d "/data/data/com.dsha.fr" ]; then
        APP_UID=$(stat -c "%u" /data/data/com.dsha.fr 2>/dev/null || echo "")
    fi
    if [ -z "$APP_UID" ]; then
        APP_UID=$(pm list packages -U 2>/dev/null | grep "package:com.dsha.fr " | cut -d: -f3 2>/dev/null || echo "")
    fi
    if [ -n "$APP_UID" ]; then
        echo -n "$APP_UID" > "$RUN_DIR/app.uid" 2>/dev/null || true
        [ "$IN_CONTAINER" = "0" ] && echo -n "$APP_UID" > "$ROOTFS/root/.dsh/app.uid" 2>/dev/null || true
        chmod 666 "$RUN_DIR/app.uid" 2>/dev/null || true
        [ "$IN_CONTAINER" = "0" ] && chmod 666 "$ROOTFS/root/.dsh/app.uid" 2>/dev/null || true
    fi

    # 统一代理日志：宿主模式下实体放容器内 /root/.dsh/lan-proxy.log，宿主 run 路径保留软链。
    LAN_LOG_TARGET="$LAN_LOG"
    if [ "$IN_CONTAINER" = "0" ] && [ "$LAN_LOG" = "$RUN_DIR/lan-proxy.log" ]; then
        _dsh_dir="$ROOTFS/root/.dsh"
        _lan_target="$_dsh_dir/lan-proxy.log"
        if [ ! -d "$_dsh_dir" ] || [ -L "$_dsh_dir" ] || [ -L "$_lan_target" ] || { [ -e "$_lan_target" ] && [ ! -f "$_lan_target" ]; }; then
            echo "STATUS:FAILED" >&2
            echo "ERROR: 代理日志目标异常，拒绝写入 $_lan_target" >&2
            exit 1
        fi
        if [ -d "$LAN_LOG" ] && [ ! -L "$LAN_LOG" ]; then
            echo "STATUS:FAILED" >&2
            echo "ERROR: 代理日志路径是目录，拒绝覆盖 $LAN_LOG" >&2
            exit 1
        fi
        if [ ! -L "$LAN_LOG" ] && [ -e "$LAN_LOG" ]; then
            rm -f "$LAN_LOG" 2>/dev/null || true
        fi
        if [ ! -e "$_lan_target" ]; then
            ( umask 077; : > "$_lan_target" ) 2>/dev/null || {
                echo "STATUS:FAILED" >&2
                echo "ERROR: 无法创建代理日志 $_lan_target" >&2
                exit 1
            }
        fi
        if [ -L "$LAN_LOG" ]; then
            [ "$(readlink "$LAN_LOG" 2>/dev/null)" = "$_lan_target" ] || ln -sfn "$_lan_target" "$LAN_LOG" 2>/dev/null || true
        elif [ ! -e "$LAN_LOG" ]; then
            ln -s "$_lan_target" "$LAN_LOG" 2>/dev/null || true
        fi
        LAN_LOG_TARGET="$_lan_target"
    elif [ -L "$LAN_LOG_TARGET" ] || { [ -e "$LAN_LOG_TARGET" ] && [ ! -f "$LAN_LOG_TARGET" ]; }; then
        echo "STATUS:FAILED" >&2
        echo "ERROR: 代理日志目标异常，拒绝写入 $LAN_LOG_TARGET" >&2
        exit 1
    fi

    # 清空或初始化日志（直写已校验的实体文件，不盲目跟随软链）
    : > "$LAN_LOG_TARGET" 2>/dev/null || true

    if [ "$IN_CONTAINER" = "0" ]; then
        # 宿主环境下，通过 chroot 隔离拉起 Node 代理
        chroot "$ROOTFS" /usr/bin/env -i \
            HOME=/root \
            USER=root \
            LOGNAME=root \
            PATH=/root/dsh-bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
            SSL_CERT_FILE=/usr/lib/ssl/cert.pem \
            LANG=C.UTF-8 \
            LC_ALL=C.UTF-8 \
            LAN_DYNAMIC=1 \
            LAN_HOST=0.0.0.0 \
            LAN_PORT=3081 \
            DSH_PORT="$DSH_PORT" \
            DSHA_APP_UID="$APP_UID" \
            nice -n 10 /usr/local/bin/node /root/.dsh/dsha-lan-proxy.js > "$LAN_LOG_TARGET" 2>&1 &
        NEW_PID=$!
    else
        # 容器内直接拉起
        LAN_DYNAMIC=1 LAN_HOST=0.0.0.0 LAN_PORT=3081 DSH_PORT="$DSH_PORT" DSHA_APP_UID="$APP_UID" nice -n 10 /usr/local/bin/node /root/.dsh/dsha-lan-proxy.js > "$LAN_LOG_TARGET" 2>&1 &
        NEW_PID=$!
    fi

    echo "$NEW_PID" > "$PID_FILE" 2>/dev/null || true
    printf '%s' '0.0.0.0' > "$BOUND_HOST_FILE" 2>/dev/null || true
    echo -800 > "/proc/$NEW_PID/oom_score_adj" 2>/dev/null || true

    # 调度纳入系统后台组
    if [ -d "/dev/cpuctl/background" ]; then
        echo "$NEW_PID" > /dev/cpuctl/background/cgroup.procs 2>/dev/null || true
    fi
    if [ -d "/dev/cpuset/background" ]; then
        echo "$NEW_PID" > /dev/cpuset/background/cgroup.procs 2>/dev/null || true
    fi

    # 轮询等待端口就绪（最多 3 秒）
    STARTED=0
    for i in 1 2 3 4 5 6; do
        if kill -0 "$NEW_PID" 2>/dev/null; then
            if grep -q "已启动" "$LAN_LOG_TARGET" 2>/dev/null; then
                STARTED=1
                break
            fi
        else
            break
        fi
        sleep 0.5
    done

    if [ "$STARTED" = "1" ] && kill -0 "$NEW_PID" 2>/dev/null; then
        echo "STATUS:STARTED PID:$NEW_PID PORT:3081"
        [ -n "$LAN_HOST" ] && echo "URL:http://$LAN_HOST:3081/"
        [ -z "$LAN_HOST" ] && echo "MESSAGE:监听已开启，等待局域网地址。"
        exit 0
    else
        echo "STATUS:FAILED" >&2
        cat "$LAN_LOG_TARGET" >&2
        rm -f "$PID_FILE" "$BOUND_HOST_FILE" 2>/dev/null || true
        exit 1
    fi
}

case "$ACTION" in
    start)
        do_start
        ;;
    stop)
        do_stop
        ;;
    restart)
        do_stop
        do_start
        ;;
    status)
        do_status
        ;;
    token)
        do_token "$@"
        ;;
    *)
        echo "Usage: $0 {start|stop|restart|status}" >&2
        exit 1
        ;;
esac
