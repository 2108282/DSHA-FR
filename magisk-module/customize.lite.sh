SKIPUNZIP=1
ui_print "*****************************************"
ui_print "      DSHA Native 极速热更新包           "
ui_print "      容器文件与基础脚本分别确认更新      "
ui_print "*****************************************"

DATA_DIR="/data/adb/dsha"
ROOTFS_DIR="$DATA_DIR/rootfs"
SCRIPTS_DIR="$DATA_DIR/scripts"

choose_step() {
    local title="$1"
    local timeout=15
    local start_time
    start_time=$(date +%s)
    ui_print ""
    ui_print "-----------------------------------------"
    ui_print " $title"
    ui_print " 音量 +：应用；音量 -：跳过；超时默认跳过"
    ui_print "-----------------------------------------"
    timeout 0.3 getevent -l >/dev/null 2>&1 || true
    while [ $(( $(date +%s) - start_time )) -lt $timeout ]; do
        local events
        events=$(timeout 1 getevent -l 2>/dev/null || true)
        case "$events" in
            *KEY_VOLUMEUP*|*"0001 0073"*|*key_volumeup*) return 0 ;;
            *KEY_VOLUMEDOWN*|*"0001 0072"*|*key_volumedown*) return 1 ;;
        esac
    done
    ui_print "⏱ 超时，跳过此步骤。"
    return 1
}

mkdir -p "$MODPATH"
unzip -o "$ZIPFILE" 'module.prop' 'service.sh' 'action.sh' 'uninstall.sh' -d "$MODPATH" >&2
# 基础 scripts 随包保留，容器热更新仅提取实际携带的载荷。
HAS_ROOTFS_UPDATE=0
HAS_SCRIPT_UPDATE=0
for payload in scripts rootfs-overlay; do
    if unzip -l "$ZIPFILE" 2>/dev/null | grep -q " $payload/"; then
        unzip -o "$ZIPFILE" "$payload/*" -d "$MODPATH" >&2 || abort "无法解压 $payload 更新载荷"
        case "$payload" in
            scripts) HAS_SCRIPT_UPDATE=1 ;;
            rootfs-overlay) HAS_ROOTFS_UPDATE=1 ;;
        esac
    fi
done

ACTIVE_MOD="/data/adb/modules/dsha_native"
if [ -d "$ACTIVE_MOD" ] && [ "$MODPATH" != "$ACTIVE_MOD" ]; then
    cp -f "$MODPATH/module.prop" "$ACTIVE_MOD/module.prop" 2>/dev/null || true
    cp -f "$MODPATH/action.sh" "$ACTIVE_MOD/action.sh" 2>/dev/null || true
    chmod 755 "$ACTIVE_MOD/action.sh" 2>/dev/null || true
fi

if [ "$HAS_ROOTFS_UPDATE" = "1" ] && [ -d "$MODPATH/rootfs-overlay" ] && [ -n "$(ls -A "$MODPATH/rootfs-overlay" 2>/dev/null)" ]; then
    [ -d "$ROOTFS_DIR/usr" ] || abort "未发现已有 RootFS，请先安装 Full 包"
    if choose_step "【第 1 步】：是否应用 rootfs-overlay 容器文件更新？"; then
        cp -af "$MODPATH/rootfs-overlay/." "$ROOTFS_DIR/" || abort "容器文件未完整复制，请检查可用空间后重新刷入"
        find "$MODPATH/rootfs-overlay" -type f \( -name "*.sh" -o -name "*.js" -o -name "*.py" \) 2>/dev/null | while read -r f; do
            rel_path="${f#$MODPATH/rootfs-overlay/}"
            [ -f "$ROOTFS_DIR/$rel_path" ] && chmod 755 "$ROOTFS_DIR/$rel_path" 2>/dev/null || true
        done
        ui_print "✓ rootfs-overlay 已应用。"
    else
        ui_print "已跳过 rootfs-overlay。"
    fi
else
    ui_print "包内没有容器文件更新，跳过第 1 步。"
fi

if [ "$HAS_SCRIPT_UPDATE" = "1" ] && [ -d "$MODPATH/scripts" ] && [ -n "$(ls -A "$MODPATH/scripts" 2>/dev/null)" ]; then
    [ -d "$ROOTFS_DIR/usr" ] || abort "未发现已有 RootFS，请先安装 Full 包"
    if choose_step "【第 2 步】：是否覆盖基础控制脚本？"; then
        mkdir -p "$SCRIPTS_DIR"
        for base_script in start.sh stop.sh status.sh term.sh lan-proxy.sh idle-freezer.sh block-guard.sh; do
            if [ -f "$MODPATH/scripts/$base_script" ]; then
                cp -f "$MODPATH/scripts/$base_script" "$SCRIPTS_DIR/$base_script"
                chmod 755 "$SCRIPTS_DIR/$base_script" "$MODPATH/scripts/$base_script"
                ui_print "  ✓ 已更新基础脚本: $base_script"
            fi
        done
    else
        ui_print "已跳过基础脚本覆盖。"
    fi
else
    ui_print "包内没有基础脚本更新，跳过第 2 步。"
fi

chmod 755 "$MODPATH/service.sh" "$MODPATH/action.sh" "$MODPATH/uninstall.sh" 2>/dev/null || true
ui_print "✓ Lite 安装完成（仅应用包内显式携带的更新）。"
ui_print "*****************************************"
