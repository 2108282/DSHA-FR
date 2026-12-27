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

COORDINATED_LIST="$MODPATH/coordinated-update.list"
HAS_COORDINATED=0
if unzip -l "$ZIPFILE" 2>/dev/null | grep -q " coordinated-update.list$"; then
    unzip -o "$ZIPFILE" 'coordinated-update.list' -d "$MODPATH" >&2 || abort "无法解压协同更新清单"
    while IFS= read -r entry || [ -n "$entry" ]; do
        case "$entry" in ''|\#*) continue ;; esac
        case "$entry" in scripts/*|rootfs-overlay/*) ;; *) abort "无效协同更新路径" ;; esac
        case "/$entry/" in */../*|*/./*|*//*) abort "不安全协同更新路径" ;; esac
        [ -f "$MODPATH/$entry" ] || [ -L "$MODPATH/$entry" ] || abort "缺少协同更新载荷"
    done < "$COORDINATED_LIST"
    HAS_COORDINATED=1
fi

ACTIVE_MOD="/data/adb/modules/dsha_native"
if [ -d "$ACTIVE_MOD" ] && [ "$MODPATH" != "$ACTIVE_MOD" ]; then
    cp -f "$MODPATH/module.prop" "$ACTIVE_MOD/module.prop" 2>/dev/null || true
    cp -f "$MODPATH/action.sh" "$ACTIVE_MOD/action.sh" 2>/dev/null || true
    chmod 755 "$ACTIVE_MOD/action.sh" 2>/dev/null || true
fi

APPLY_ROOTFS=0
APPLY_SCRIPTS=0
if [ "$HAS_ROOTFS_UPDATE" = "1" ] && [ -d "$MODPATH/rootfs-overlay" ] && [ -n "$(ls -A "$MODPATH/rootfs-overlay" 2>/dev/null)" ]; then
    [ -d "$ROOTFS_DIR/usr" ] || abort "未发现已有 RootFS，请先安装 Full 包"
    if choose_step "【第 1 步】：是否应用 rootfs-overlay 容器文件更新？"; then
        APPLY_ROOTFS=1
    else
        ui_print "已跳过 rootfs-overlay。"
    fi
else
    ui_print "包内没有容器文件更新，跳过第 1 步。"
fi

if [ "$HAS_SCRIPT_UPDATE" = "1" ] && [ -d "$MODPATH/scripts" ] && [ -n "$(ls -A "$MODPATH/scripts" 2>/dev/null)" ]; then
    [ -d "$ROOTFS_DIR/usr" ] || abort "未发现已有 RootFS，请先安装 Full 包"
    if choose_step "【第 2 步】：是否覆盖基础控制脚本？"; then
        APPLY_SCRIPTS=1
    else
        ui_print "已跳过基础脚本覆盖。"
    fi
else
    ui_print "包内没有基础脚本更新，跳过第 2 步。"
fi

skip_coordinated() {
    [ "$HAS_COORDINATED" = "1" ] || return 1
    [ "$APPLY_ROOTFS" = "1" ] && [ "$APPLY_SCRIPTS" = "1" ] && return 1
    grep -Fqx "$1" "$COORDINATED_LIST"
}
if [ "$HAS_COORDINATED" = "1" ] && { [ "$APPLY_ROOTFS" != "1" ] || [ "$APPLY_SCRIPTS" != "1" ]; }; then
    ui_print "跨层协同更新需要两步都确认；相关文件保留原版，其他已确认更新照常应用。"
fi

if [ "$APPLY_ROOTFS" = "1" ]; then
    # 没有需要保留的协同文件时维持原来的整树 cp -af，保留目录元数据。
    # 单侧确认才按文件筛选；空目录、目录权限也不能因筛选而丢失。
    if [ "$HAS_COORDINATED" != "1" ] || [ "$APPLY_SCRIPTS" = "1" ]; then
        cp -af "$MODPATH/rootfs-overlay/." "$ROOTFS_DIR/" || abort "容器文件未完整复制，请检查可用空间后重新刷入"
    else
        find "$MODPATH/rootfs-overlay" -type d > "$MODPATH/.overlay-dirs" || abort "无法列出容器目录"
        while IFS= read -r d; do
            rel_path="${d#$MODPATH/rootfs-overlay/}"
            [ "$d" = "$MODPATH/rootfs-overlay" ] && continue
            mkdir -p "$ROOTFS_DIR/$rel_path" || abort "无法创建容器目录"
            chown "$(stat -c '%u:%g' "$d")" "$ROOTFS_DIR/$rel_path" || abort "无法保留容器目录属主"
            chmod "$(stat -c '%a' "$d")" "$ROOTFS_DIR/$rel_path" || abort "无法保留容器目录权限"
        done < "$MODPATH/.overlay-dirs"
    fi
    find "$MODPATH/rootfs-overlay" \( -type f -o -type l \) > "$MODPATH/.overlay-files" || abort "无法列出容器载荷"
    while IFS= read -r f; do
        rel_path="${f#$MODPATH/rootfs-overlay/}"
        if skip_coordinated "rootfs-overlay/$rel_path"; then
            ui_print "  保留协同文件: $rel_path"
            continue
        fi
        if [ "$HAS_COORDINATED" = "1" ] && [ "$APPLY_SCRIPTS" != "1" ]; then
            cp -af "$f" "$ROOTFS_DIR/$rel_path" || abort "容器文件未完整复制，请检查可用空间后重新刷入"
        fi
        case "$rel_path" in *.sh|*.js|*.py) [ -L "$f" ] || chmod 755 "$ROOTFS_DIR/$rel_path" 2>/dev/null || true ;; esac
    done < "$MODPATH/.overlay-files"
    if [ "$HAS_COORDINATED" = "1" ] && [ "$APPLY_SCRIPTS" != "1" ]; then
        while IFS= read -r d; do
            [ "$d" = "$MODPATH/rootfs-overlay" ] && continue
            rel_path="${d#$MODPATH/rootfs-overlay/}"
            touch -r "$d" "$ROOTFS_DIR/$rel_path" || abort "无法保留容器目录时间"
        done < "$MODPATH/.overlay-dirs"
    fi
    ui_print "✓ rootfs-overlay 已应用（协同文件按两步确认结果选择）。"
fi
if [ "$APPLY_SCRIPTS" = "1" ]; then
    mkdir -p "$SCRIPTS_DIR"
    for base_script in start.sh stop.sh status.sh term.sh lan-proxy.sh idle-freezer.sh block-guard.sh storage-guard.sh; do
        if skip_coordinated "scripts/$base_script"; then
            ui_print "  保留协同文件: $base_script"
            continue
        fi
        if [ -f "$MODPATH/scripts/$base_script" ]; then
            cp -f "$MODPATH/scripts/$base_script" "$SCRIPTS_DIR/$base_script" || abort "基础脚本未完整复制"
            chmod 755 "$SCRIPTS_DIR/$base_script" "$MODPATH/scripts/$base_script"
            ui_print "  ✓ 已更新基础脚本: $base_script"
        fi
    done
fi

chmod 755 "$MODPATH/service.sh" "$MODPATH/action.sh" "$MODPATH/uninstall.sh" 2>/dev/null || true
ui_print "✓ Lite 安装完成（仅应用包内显式携带的更新）。"
ui_print "*****************************************"
