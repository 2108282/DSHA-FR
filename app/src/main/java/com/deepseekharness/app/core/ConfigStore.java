package com.deepseekharness.app.core;

import android.content.Context;
import android.content.SharedPreferences;

import com.deepseekharness.app.data.KeyVault;
import com.deepseekharness.app.util.Constants;
import com.deepseekharness.app.ui.FixedColorPresets;

/**
 * 配置的唯一读写入口：SharedPreferences + Keystore 加密的 API key。
 * 所有「设置」页的开关最终都落到这里，键名沿用历史值保证升级不丢。
 */
public class ConfigStore {

    private final Context ctx;
    private final SharedPreferences prefs;
    private final KeyVault vault;

    public ConfigStore(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = ctx.getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE);
        this.vault = new KeyVault(ctx);
    }

    public static ConfigStore get(Context ctx) {
        return new ConfigStore(ctx);
    }

    public boolean isWelcomed() {
        return prefs.getBoolean(Constants.KEY_WELCOMED, false);
    }

    public void setWelcomed(boolean v) {
        prefs.edit().putBoolean(Constants.KEY_WELCOMED, v).apply();
    }

    // ================= 接入 =================

    public String getApiKey() {
        return vault.decrypt(prefs.getString(Constants.KEY_API_KEY, ""));
    }

    public void setApiKey(String v) {
        prefs.edit().putString(Constants.KEY_API_KEY, vault.encrypt(v)).apply();
    }

    public String getPort() {
        return String.valueOf(getPortInt());
    }

    public int getPortInt() {
        int p = parsePort(prefs.getString(Constants.KEY_PORT, String.valueOf(Constants.DSH_WEB_PORT)));
        return p == Constants.LAN_BRIDGE_PORT ? Constants.DSH_WEB_PORT : p;
    }

    public String getTaskset() {
        return prefs.getString("taskset_cpus", "").trim();
    }

    public void setTaskset(String v) {
        String clean = (v == null ? "" : v.trim()).replaceAll("[^0-9,-]", "");
        prefs.edit().putString("taskset_cpus", clean).apply();
    }

    public void setPort(String v) {
        int p = parsePort(v);
        prefs.edit().putString(Constants.KEY_PORT, String.valueOf(p)).apply();
    }

    private int parsePort(String v) {
        try {
            int p = Integer.parseInt(v == null ? "" : v.trim());
            return (p >= 1 && p <= 65535) ? p : Constants.DSH_WEB_PORT;
        } catch (NumberFormatException e) {
            return Constants.DSH_WEB_PORT;
        }
    }

    // ================= 行为 =================

    public boolean isPluginChinaRegistryEnabled() {
        return prefs.getBoolean("plugin_china_registry", false);
    }

    public void setPluginChinaRegistryEnabled(boolean enabled) {
        prefs.edit().putBoolean("plugin_china_registry", enabled).apply();
    }

    public boolean isTaskNotificationEnabled() {
        return prefs.getBoolean(Constants.KEY_TASK_NOTIFICATION_ENABLED, true);
    }

    public void setTaskNotificationEnabled(boolean v) {
        prefs.edit().putBoolean(Constants.KEY_TASK_NOTIFICATION_ENABLED, v).apply();
    }

    public String getNotificationStyle() {
        return prefs.getString(Constants.KEY_NOTIFICATION_STYLE, Constants.NOTIF_STYLE_NORMAL);
    }

    public void setNotificationStyle(String style) {
        prefs.edit().putString(Constants.KEY_NOTIFICATION_STYLE, style).apply();
    }

    public boolean isConfirmShell() {
        return prefs.getBoolean(Constants.KEY_CONFIRM_SHELL, true);
    }

    public void setConfirmShell(boolean v) {
        prefs.edit().putBoolean(Constants.KEY_CONFIRM_SHELL, v).apply();
    }

    public boolean isRootShellAllowed() {
        return prefs.getBoolean(Constants.KEY_ALLOW_ROOT_SHELL, false);
    }

    public void setRootShellAllowed(boolean v) {
        prefs.edit().putBoolean(Constants.KEY_ALLOW_ROOT_SHELL, v).apply();
    }

    public boolean isCheckUpdate() {
        return prefs.getBoolean(Constants.KEY_CHECK_UPDATE, true);
    }

    public void setCheckUpdate(boolean v) {
        prefs.edit().putBoolean(Constants.KEY_CHECK_UPDATE, v).apply();
    }

    public boolean isDesktopMode() {
        return prefs.getBoolean(Constants.KEY_DESKTOP_MODE, false);
    }

    public void setDesktopMode(boolean v) {
        prefs.edit().putBoolean(Constants.KEY_DESKTOP_MODE, v).apply();
    }

    public boolean isBackupKey() {
        return prefs.getBoolean(Constants.KEY_BACKUP_KEY, true);
    }

    public void setBackupKey(boolean v) {
        prefs.edit().putBoolean(Constants.KEY_BACKUP_KEY, v).apply();
    }

    public boolean isGeckoCore() {
        return prefs.getBoolean(Constants.KEY_GECKO_CORE, false);
    }

    public void setGeckoCore(boolean v) {
        prefs.edit().putBoolean(Constants.KEY_GECKO_CORE, v).apply();
    }

    public boolean isLanMode() {
        return prefs.getBoolean(Constants.KEY_LAN_MODE, false);
    }

    public void setLanMode(boolean v) {
        prefs.edit().putBoolean(Constants.KEY_LAN_MODE, v).apply();
    }

    public boolean isIdleFreezeEnabled() {
        return prefs.getBoolean(Constants.KEY_IDLE_FREEZE_ENABLED, false);
    }

    public void setIdleFreezeEnabled(boolean v) {
        prefs.edit().putBoolean(Constants.KEY_IDLE_FREEZE_ENABLED, v).apply();
    }

    // ================= 其他 =================

    public String getPermissionMode() {
        return prefs.getString(Constants.KEY_PERMISSION_MODE, "danger-full-access");
    }

    public void setPermissionMode(String v) {
        prefs.edit().putString(Constants.KEY_PERMISSION_MODE, v).apply();
    }

    public String getWorkdir() {
        String val = prefs.getString(Constants.KEY_WORKDIR, Constants.DEFAULT_WORKDIR);
        if ("deepseek-harness".equals(val) || "/root/deepseek-harness".equals(val)) {
            val = Constants.DEFAULT_WORKDIR;
            prefs.edit().putString(Constants.KEY_WORKDIR, val).apply();
        }
        return val;
    }

    public void setWorkdir(String v) {
        prefs.edit().putString(Constants.KEY_WORKDIR, v).apply();
    }

    public String getUiTheme() {
        return com.deepseekharness.app.util.UiThemePreference.normalize(prefs.getString("ui_theme", "system"));
    }

    public void setUiTheme(String v) {
        prefs.edit().putString("ui_theme", com.deepseekharness.app.util.UiThemePreference.normalize(v)).apply();
    }

    public int getSheetOpacity() {
        return getSheetOpacityDay();
    }

    public void setSheetOpacity(int percent) {
        setSheetOpacityDay(percent);
    }

    public int getSheetOpacityDay() {
        return prefs.getInt("sheet_opacity_day", prefs.getInt("sheet_opacity_percent", 88));
    }

    public void setSheetOpacityDay(int percent) {
        int p = Math.max(30, Math.min(100, percent));
        prefs.edit().putInt("sheet_opacity_day", p).apply();
    }

    public int getSheetOpacityNight() {
        return prefs.getInt("sheet_opacity_night", prefs.getInt("sheet_opacity_percent", 80));
    }

    public void setSheetOpacityNight(int percent) {
        int p = Math.max(30, Math.min(100, percent));
        prefs.edit().putInt("sheet_opacity_night", p).apply();
    }

    public boolean isSheetImmersive() {
        return true;
    }

    public void setSheetImmersive(boolean v) {
        prefs.edit().putBoolean("sheet_immersive", v).apply();
    }

    // ================= 常驻后台服务通知 =================

    public boolean isPersistentNotificationEnabled() {
        return prefs.getBoolean(Constants.KEY_PERSISTENT_NOTIFICATION, true);
    }

    public void setPersistentNotificationEnabled(boolean enabled) {
        prefs.edit().putBoolean(Constants.KEY_PERSISTENT_NOTIFICATION, enabled).apply();
    }

    // ================= Toast 弹窗通知 =================

    public boolean isToastNotificationEnabled() {
        return prefs.getBoolean(Constants.KEY_TOAST_NOTIFICATION, true);
    }

    public void setToastNotificationEnabled(boolean enabled) {
        prefs.edit().putBoolean(Constants.KEY_TOAST_NOTIFICATION, enabled).apply();
        com.deepseekharness.app.util.ToastHelper.syncEnabled(enabled);
    }

    // Main theme and quick sheet share the renderer, never the source selection.
    // Change the mutually exclusive flags in one editor transaction; turning a preset
    // off deliberately leaves Monet off until the user explicitly enables it again.
    public boolean isThemePresetEnabled() {
        return prefs.getBoolean(Constants.KEY_THEME_PRESET_ENABLED, false);
    }

    public void setThemePresetEnabled(boolean enabled) {
        SharedPreferences.Editor editor = prefs.edit().putBoolean(Constants.KEY_THEME_PRESET_ENABLED, enabled);
        if (enabled) editor.putBoolean(Constants.KEY_THEME_MONET_COLOR, false);
        editor.apply();
    }

    public boolean isThemeMonetEnabled() {
        return !isThemePresetEnabled() && prefs.getBoolean(Constants.KEY_THEME_MONET_COLOR, false);
    }

    public void setThemeMonetEnabled(boolean enabled) {
        SharedPreferences.Editor editor = prefs.edit().putBoolean(Constants.KEY_THEME_MONET_COLOR, enabled);
        if (enabled) editor.putBoolean(Constants.KEY_THEME_PRESET_ENABLED, false);
        editor.apply();
    }

    public String getThemePresetId() {
        return FixedColorPresets.get(prefs.getString(Constants.KEY_THEME_PRESET_ID, FixedColorPresets.DEFAULT_ID)).id;
    }

    public void setThemePresetId(String id) {
        prefs.edit().putString(Constants.KEY_THEME_PRESET_ID, FixedColorPresets.get(id).id).apply();
    }

    public boolean isThemePresetReversed() {
        return prefs.getBoolean(Constants.KEY_THEME_PRESET_REVERSED, false);
    }

    public void setThemePresetReversed(boolean reversed) {
        prefs.edit().putBoolean(Constants.KEY_THEME_PRESET_REVERSED, reversed).apply();
    }

    // ================= 快捷抽屉纯净模式与特效开关 =================

    public boolean isSheetPresetEnabled() {
        return prefs.getBoolean(Constants.KEY_SHEET_PRESET_ENABLED, false);
    }

    public void setSheetPresetEnabled(boolean enabled) {
        SharedPreferences.Editor editor = prefs.edit().putBoolean(Constants.KEY_SHEET_PRESET_ENABLED, enabled);
        if (enabled) editor.putBoolean(Constants.KEY_SHEET_MONET_COLOR, false);
        editor.apply();
    }

    public String getSheetPresetId() {
        return FixedColorPresets.get(prefs.getString(Constants.KEY_SHEET_PRESET_ID, FixedColorPresets.DEFAULT_ID)).id;
    }

    public void setSheetPresetId(String id) {
        prefs.edit().putString(Constants.KEY_SHEET_PRESET_ID, FixedColorPresets.get(id).id).apply();
    }

    public boolean isSheetPresetReversed() {
        return prefs.getBoolean(Constants.KEY_SHEET_PRESET_REVERSED, false);
    }

    public void setSheetPresetReversed(boolean reversed) {
        prefs.edit().putBoolean(Constants.KEY_SHEET_PRESET_REVERSED, reversed).apply();
    }

    public boolean isSheetPureMode() {
        return prefs.getBoolean(Constants.KEY_SHEET_PURE_MODE, false);
    }

    public void setSheetPureMode(boolean enabled) {
        prefs.edit().putBoolean(Constants.KEY_SHEET_PURE_MODE, enabled).apply();
    }

    public boolean isSheetInvertColor() {
        return prefs.getBoolean(Constants.KEY_SHEET_INVERT_COLOR, false);
    }

    public void setSheetInvertColor(boolean enabled) {
        prefs.edit().putBoolean(Constants.KEY_SHEET_INVERT_COLOR, enabled).apply();
    }

    public boolean isSheetMonetColor() {
        return !isSheetPresetEnabled() && prefs.getBoolean(Constants.KEY_SHEET_MONET_COLOR, false);
    }

    public void setSheetMonetColor(boolean enabled) {
        SharedPreferences.Editor editor = prefs.edit().putBoolean(Constants.KEY_SHEET_MONET_COLOR, enabled);
        if (enabled) editor.putBoolean(Constants.KEY_SHEET_PRESET_ENABLED, false);
        editor.apply();
    }

    public boolean isSheetMonetInvert() {
        return prefs.getBoolean(Constants.KEY_SHEET_MONET_INVERT, false);
    }

    public void setSheetMonetInvert(boolean enabled) {
        prefs.edit().putBoolean(Constants.KEY_SHEET_MONET_INVERT, enabled).apply();
    }

    public String getSheetPaletteStyle() {
        return prefs.getString(Constants.KEY_SHEET_PALETTE_STYLE, "tonal_spot");
    }

    public void setSheetPaletteStyle(String style) {
        prefs.edit().putString(Constants.KEY_SHEET_PALETTE_STYLE, style != null ? style : "tonal_spot").apply();
    }

    public String getSheetColorSpec() {
        return prefs.getString(Constants.KEY_SHEET_COLOR_SPEC, "spec_2025");
    }

    public void setSheetColorSpec(String spec) {
        prefs.edit().putString(Constants.KEY_SHEET_COLOR_SPEC, spec != null ? spec : "spec_2025").apply();
    }

    // ================= 快捷抽屉尺寸与形态 =================

    public int getSheetHeightPercent() {
        return prefs.getInt(Constants.KEY_SHEET_HEIGHT_PERCENT, 75);
    }

    public void setSheetHeightPercent(int percent) {
        int clamped = Math.max(30, Math.min(95, percent));
        prefs.edit().putInt(Constants.KEY_SHEET_HEIGHT_PERCENT, clamped).apply();
    }

    public int getSheetMarginLeft() {
        return prefs.getInt(Constants.KEY_SHEET_MARGIN_LEFT, 0);
    }

    public void setSheetMarginLeft(int dp) {
        prefs.edit().putInt(Constants.KEY_SHEET_MARGIN_LEFT, Math.max(0, dp)).apply();
    }

    public int getSheetMarginRight() {
        return prefs.getInt(Constants.KEY_SHEET_MARGIN_RIGHT, 0);
    }

    public void setSheetMarginRight(int dp) {
        prefs.edit().putInt(Constants.KEY_SHEET_MARGIN_RIGHT, Math.max(0, dp)).apply();
    }

    public boolean isSheetAutoRestoreDefault() {
        return prefs.getBoolean(Constants.KEY_SHEET_AUTO_RESTORE_DEFAULT, true);
    }

    public void setSheetAutoRestoreDefault(boolean enabled) {
        prefs.edit().putBoolean(Constants.KEY_SHEET_AUTO_RESTORE_DEFAULT, enabled).apply();
    }

    public int getSheetDimPercent() {
        return getSheetDimNight();
    }

    public void setSheetDimPercent(int percent) {
        setSheetDimNight(percent);
    }

    public int getSheetDimDay() {
        return prefs.getInt(Constants.KEY_SHEET_DIM_DAY, 20);
    }

    public void setSheetDimDay(int percent) {
        int clamped = Math.max(0, Math.min(100, percent));
        prefs.edit().putInt(Constants.KEY_SHEET_DIM_DAY, clamped).apply();
    }

    public int getSheetDimNight() {
        return prefs.getInt(Constants.KEY_SHEET_DIM_NIGHT, prefs.getInt(Constants.KEY_SHEET_DIM_PERCENT, 0));
    }

    public void setSheetDimNight(int percent) {
        int clamped = Math.max(0, Math.min(100, percent));
        prefs.edit().putInt(Constants.KEY_SHEET_DIM_NIGHT, clamped).apply();
    }

    public boolean isSheetLiquidGlass() {
        return prefs.getBoolean(Constants.KEY_SHEET_LIQUID_GLASS, true);
    }

    public void setSheetLiquidGlass(boolean enabled) {
        prefs.edit().putBoolean(Constants.KEY_SHEET_LIQUID_GLASS, enabled).apply();
    }

    // ================= 远端 DSH 连接（支持多远端动态管理与开关互斥） =================

    public static class RemoteDshEntry {
        public String id;
        public String name;
        public String url;
        public boolean enabled;

        public RemoteDshEntry() {
            this.id = java.util.UUID.randomUUID().toString();
            this.name = "";
            this.url = "";
            this.enabled = false;
        }

        public RemoteDshEntry(String id, String name, String url, boolean enabled) {
            this.id = (id != null && !id.isEmpty()) ? id : java.util.UUID.randomUUID().toString();
            this.name = name != null ? name : "";
            this.url = url != null ? url.trim() : "";
            this.enabled = enabled;
        }
    }

    public java.util.List<RemoteDshEntry> getRemoteDshList() {
        java.util.List<RemoteDshEntry> list = new java.util.ArrayList<>();
        String json = prefs.getString(Constants.KEY_REMOTE_DSH_LIST, "");
        if (json != null && !json.trim().isEmpty()) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject obj = arr.getJSONObject(i);
                    String id = obj.optString("id", java.util.UUID.randomUUID().toString());
                    String name = obj.optString("name", "");
                    String url = obj.optString("url", "");
                    boolean enabled = obj.optBoolean("enabled", false);
                    list.add(new RemoteDshEntry(id, name, url, enabled));
                }
            } catch (Throwable ignored) {}
        }

        // 历史数据平滑迁移：若多配置列表为空，但存在旧的单一远端配置，自动作为第一项迁移进来
        if (list.isEmpty()) {
            String legacyUrl = getRemoteDshUrl();
            boolean legacyEnabled = isRemoteDshEnabled();
            if (legacyUrl != null && !legacyUrl.isEmpty()) {
                list.add(new RemoteDshEntry(java.util.UUID.randomUUID().toString(), "远端 1", legacyUrl, legacyEnabled));
                saveRemoteDshList(list);
            }
        }
        return list;
    }

    public void saveRemoteDshList(java.util.List<RemoteDshEntry> list) {
        if (list == null) list = new java.util.ArrayList<>();
        org.json.JSONArray arr = new org.json.JSONArray();
        String activeUrl = "";
        boolean anyEnabled = false;

        for (RemoteDshEntry e : list) {
            if (e == null) continue;
            org.json.JSONObject obj = new org.json.JSONObject();
            try {
                obj.put("id", e.id);
                obj.put("name", e.name);
                obj.put("url", e.url != null ? e.url.trim() : "");
                obj.put("enabled", e.enabled);
                arr.put(obj);
                if (e.enabled && !anyEnabled && e.url != null && !e.url.trim().isEmpty()) {
                    activeUrl = e.url.trim();
                    anyEnabled = true;
                }
            } catch (Throwable ignored) {}
        }

        prefs.edit()
                .putString(Constants.KEY_REMOTE_DSH_LIST, arr.toString())
                .putString(Constants.KEY_REMOTE_DSH_URL, activeUrl)
                .putBoolean(Constants.KEY_REMOTE_DSH_ENABLED, anyEnabled)
                .apply();
    }

    public RemoteDshEntry getActiveRemoteDshEntry() {
        java.util.List<RemoteDshEntry> list = getRemoteDshList();
        for (RemoteDshEntry e : list) {
            if (e != null && e.enabled && e.url != null && !e.url.trim().isEmpty()) {
                return e;
            }
        }
        return null;
    }

    public String getActiveRemoteDshUrl() {
        RemoteDshEntry entry = getActiveRemoteDshEntry();
        return entry != null ? entry.url : "";
    }

    public boolean isAnyRemoteDshActive() {
        return getActiveRemoteDshEntry() != null;
    }

    public boolean isRemoteDshEnabled() {
        return prefs.getBoolean(Constants.KEY_REMOTE_DSH_ENABLED, false);
    }

    public void setRemoteDshEnabled(boolean enabled) {
        prefs.edit().putBoolean(Constants.KEY_REMOTE_DSH_ENABLED, enabled).apply();
    }

    public String getRemoteDshUrl() {
        return prefs.getString(Constants.KEY_REMOTE_DSH_URL, "");
    }

    public void setRemoteDshUrl(String url) {
        prefs.edit().putString(Constants.KEY_REMOTE_DSH_URL, url != null ? url.trim() : "").apply();
    }

    // ================= 圈定即搜重定向 =================

    /**
     * 圈定即搜重定向开关。读自独立配置文件 cts_redirect_config，
     * 与 Xposed 模块侧 {@code CtsModuleMain} 的 getRemotePreferences 同名同键，
     * LSPosed 负责跨进程同步，开关改动即时生效、无需重启。
     */
    private SharedPreferences ctsPrefs() {
        return ctx.getSharedPreferences("cts_redirect_config", Context.MODE_PRIVATE);
    }

    public boolean isCtsRedirectEnabled() {
        return ctsPrefs().getBoolean("enabled", true);
    }

    public void setCtsRedirectEnabled(boolean v) {
        ctsPrefs().edit().putBoolean("enabled", v).apply();
    }

    // ================= 独立 Root 底角手势 =================

    public boolean isCornerGestureEnabled() {
        return prefs.getBoolean("corner_gesture_enabled", false);
    }

    public void setCornerGestureEnabled(boolean enabled) {
        prefs.edit().putBoolean("corner_gesture_enabled", enabled).apply();
    }

    // ================= 高危操作：物理块设备防砖隔离 =================

    /**
     * 全局穿透隔离（默认关闭，即默认启用 mount --make-rslave 阻断反向穿透）。
     * 打开后，容器启动时不设 rslave，将屏蔽扩散至宿主整机。
     */
    public boolean isBlockGuardGlobal() {
        return prefs.getBoolean("block_guard_global", false);
    }

    public void setBlockGuardGlobal(boolean global) {
        prefs.edit().putBoolean("block_guard_global", global).apply();
    }
}
