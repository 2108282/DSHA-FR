package com.deepseekharness.app.util;

/**
 * 全局常量统一管理：端口 / 路径 / SharedPreferences 键 / dsh 版本。
 * 骨架阶段只保留框架不变式，其余（通知 ID、ADB、LAN token 等）按需回填。
 */
public final class Constants {

    private Constants() {
    }

    /** SharedPreferences 文件名（全 App 统一） */
    public static final String PREFS = "deepseekharness";

    // ================= 端口契约（框架不变式，见 AGENTS.md） =================
    /** WebUI 默认端口（界面可选，缺省为标准 3080） */
    public static final int DSH_WEB_PORT = 3080;
    /** App 能力桥（agent 调 Android）端口，Native 独立端口 3095，彻底与 PRoot 3090 隔离 */
    public static final int SHELL_BRIDGE_PORT = 3095;
    /** 局域网反向代理端口 */
    public static final int LAN_BRIDGE_PORT = 3081;
    /** ADB 传统连接端口（兜底，非可靠路径） */
    public static final int ADB_DEFAULT_CONNECT_PORT = 5555;

    // ================= 核心生命周期状态与 Shell 广播契约 =================
    public static final String ACTION_CORE_STATE = "com.deepseekharness.app.ACTION_CORE_STATE";
    public static final String EXTRA_CORE_STATE = "state";
    public static final int CORE_STATE_RUNNING = 1;
    public static final int CORE_STATE_FROZEN = 2;
    public static final int CORE_STATE_STOPPED = 3;
    public static final int CORE_STATE_ERROR = 4;

    // ================= 通知 ID（全局唯一，禁止重复） =================
    /** HarnessService 前台服务通知 */
    public static final int NOTIF_HARNESS_SERVICE = 1001;
    /** TaskNotifier 任务完成通知 */
    public static final int NOTIF_TASK = 2002;
    /** 智能体运行中实时状态通知（带停止按钮） */
    public static final int NOTIF_TASK_RUNNING = 2003;
    /** 智能体任务已终止通知（带重新输入框） */
    public static final int NOTIF_TASK_STOPPED = 2004;
    /** 危险命令确认通知（3095 桥） */
    public static final int NOTIF_SHELL_CONFIRM = 3003;
    /** HttpShellService 助手提问通知 */
    public static final int NOTIF_ASK_QUESTION = 3007;
    /** ConfigFragment ADB 配对卡 */
    public static final int NOTIF_ADB_PAIR_CARD = 3101;
    /** AdbPairReceiver 配对结果 */
    public static final int NOTIF_ADB_PAIR_RESULT = 3004;
    /** DeviceBridgeService 配对提醒 */
    public static final int NOTIF_ADB_WATCH = 3005;
    /** DeviceBridgeService 常驻设备桥卡 */
    public static final int NOTIF_ADB_CARD = 3006;

    // ================= 通知渠道 =================
    /** 智能体运行状态通知渠道（保持 IMPORTANCE_DEFAULT 避免触发大岛悬浮，直达收缩态胶囊） */
    public static final String CHANNEL_AGENT_RUNNING = "dsh_agent_channel_v3";
    /** 智能体任务结果与交互渠道（完成/报错/终止，带 RemoteInput 继续对话） */
    public static final String CHANNEL_TASK_RESULT = "dsh_task_result_v2";
    public static final String CHANNEL_TASK = "dsh_task_channel";
    public static final String CHANNEL_ADB_PAIR = "dsh_adbpair_channel";
    public static final String CHANNEL_ADB_WATCH = "dsh_adb_watch_channel";
    public static final String CHANNEL_SHELL_CONFIRM = "dsh_confirm_channel";

    // ================= dsh 版本（出厂内置版本） =================
    /**
     * 当前 APK 内置 dsh 核心版本。
     * 对应上游 deepseek-ai/deepseek-harness 仓库。
     */
    public static final String DSH_VERSION = "0.1.6-alpha.2";
    public static final String DSH_RUNTIME_ID = "dsh-v" + DSH_VERSION;
    /** 全局安装路径下的 dsh 入口（容器内路径，见 WebProcSel 的 cmdline 判据）。 */
    public static final String DSH_BIN_JS =
            "/usr/local/lib/node_modules/@deepseek-ai/dsh/lib/bin.js";

    // ================= 任务通知解耦与形态配置 =================
    /** 任务状态通知总开关（默认开启） */
    public static final String KEY_TASK_NOTIFICATION_ENABLED = "task_notification_enabled";
    /** 任务通知展示样式（normal / aosp / hyperos，默认 normal 普通通知） */
    public static final String KEY_NOTIFICATION_STYLE = "notification_style";
    public static final String NOTIF_STYLE_NORMAL = "normal";
    public static final String NOTIF_STYLE_AOSP = "aosp";
    public static final String NOTIF_STYLE_HYPEROS = "hyperos";

    // ================= SharedPreferences 键（历史键名保持兼容，见 AGENTS.md） =================
    public static final String KEY_API_KEY = "api_key";
    public static final String KEY_PORT = "port";
    public static final String KEY_MODEL = "model";
    public static final String KEY_WORKDIR = "workdir";
    public static final String KEY_PERMISSION_MODE = "permission_mode";
    public static final String KEY_WELCOMED = "welcomed";
    /** 强制用 GeckoView 内核（系统 WebView 过旧时兜底）。 */
    public static final String KEY_GECKO_CORE = "gecko_core";
    /** Chromium 实验性参数（GPU 硬件光栅化、零拷贝渲染、解除低端限制）。 */
    public static final String KEY_CHROMIUM_FLAGS = "chromium_flags";
    /** 危险 shell 操作需确认（DSH_CONFIRM）。 */
    public static final String KEY_CONFIRM_SHELL = "confirm_shell";
    /** 允许 root shell（--su 提权）。 */
    public static final String KEY_ALLOW_ROOT_SHELL = "allow_root_shell";
    /** 启动时检查更新。 */
    public static final String KEY_CHECK_UPDATE = "check_update";
    /** 电脑模式（预览用桌面浏览器 UA）。 */
    public static final String KEY_DESKTOP_MODE = "desktop_mode";
    /** 备份是否包含 API key。 */
    public static final String KEY_BACKUP_KEY = "backup_key";
    /** 局域网访问开关。 */
    public static final String KEY_LAN_MODE = "lan_mode";
    /** 闲置休眠模式开关（30分钟无任务自动冻结）。 */
    public static final String KEY_IDLE_FREEZE_ENABLED = "idle_freeze_enabled";
    /** 远端 DSH 连接开关。 */
    public static final String KEY_REMOTE_DSH_ENABLED = "remote_dsh_enabled";
    /** 远端 DSH 目标地址。 */
    public static final String KEY_REMOTE_DSH_URL = "remote_dsh_url";
    /** 多远端 DSH 连接配置列表（JSON 数组）。 */
    public static final String KEY_REMOTE_DSH_LIST = "remote_dsh_list";
    /** 局域网桥凭据（256-bit，等长比对，v2 键名）。 */
    public static final String KEY_LAN_TOKEN_V2 = "lan_token_v2";
    /** 容器运行时类型键名。 */
    public static final String KEY_CONTAINER_RUNTIME = "container_runtime";
    /** 常驻后台服务通知（检测核心运转）。 */
    public static final String KEY_PERSISTENT_NOTIFICATION = "persistent_notification";
    /** Toast 弹窗通知开关。 */
    public static final String KEY_TOAST_NOTIFICATION = "toast_notification";
    /** Main application colour sources; keep the historical Monet key for upgrades. */
    public static final String KEY_THEME_MONET_COLOR = "theme_monet_extracted";
    public static final String KEY_THEME_PRESET_ENABLED = "theme_preset_enabled";
    public static final String KEY_THEME_PRESET_ID = "theme_preset_id";
    public static final String KEY_THEME_PRESET_REVERSED = "theme_preset_reversed";
    /** 快捷抽屉纯净模式开关（标准实体浏览器窗口，无毛玻璃与透明变色特效）。 */
    public static final String KEY_SHEET_PURE_MODE = "sheet_pure_mode";
    /** 快捷抽屉反色开关（独立深色反色，与主应用黑夜白天按钮完全分离）。 */
    public static final String KEY_SHEET_INVERT_COLOR = "sheet_invert_color";
    /** 快捷抽屉莫奈取色开关（提取系统壁纸 Material You 调色板）。 */
    public static final String KEY_SHEET_MONET_COLOR = "sheet_monet_color";
    /** 快捷抽屉莫奈色彩取反开关（三色倒序）。 */
    public static final String KEY_SHEET_MONET_INVERT = "sheet_monet_invert";
    /** 快捷抽屉莫奈色彩风格（tonal_spot, neutral, vibrant, expressive, rainbow, fruit_salad, monochrome, fidelity）。 */
    public static final String KEY_SHEET_PALETTE_STYLE = "sheet_palette_style";
    /** 快捷抽屉莫奈色彩标准（spec_2021, spec_2025）。 */
    public static final String KEY_SHEET_COLOR_SPEC = "sheet_color_spec";
    /** Sheet colour selections are independent of the main application's theme. */
    public static final String KEY_SHEET_PRESET_ENABLED = "sheet_preset_enabled";
    public static final String KEY_SHEET_PRESET_ID = "sheet_preset_id";
    public static final String KEY_SHEET_PRESET_REVERSED = "sheet_preset_reversed";

    /** 快捷抽屉左边距（dp，默认 0 为紧贴左边框）。 */
    public static final String KEY_SHEET_MARGIN_LEFT = "sheet_margin_left";
    /** 快捷抽屉右边距（dp，默认 0 为紧贴右边框）。 */
    public static final String KEY_SHEET_MARGIN_RIGHT = "sheet_margin_right";
    /** 快捷抽屉默认高度百分比（30~95，默认 75%）。 */
    public static final String KEY_SHEET_HEIGHT_PERCENT = "sheet_height_percent";
    /** 快捷抽屉低于 45% 时下次打开自动恢复默认高度开关（默认开启）。 */
    public static final String KEY_SHEET_AUTO_RESTORE_DEFAULT = "sheet_auto_restore_def";
    /** 快捷抽屉背景压暗蒙版百分比（0~100，默认 42%）。 */
    public static final String KEY_SHEET_DIM_PERCENT = "sheet_dim_percent";
    /** 快捷抽屉白天背景压暗蒙版百分比（0~100，默认 0%）。 */
    public static final String KEY_SHEET_DIM_DAY = "sheet_dim_day";
    /** 快捷抽屉黑夜背景压暗蒙版百分比（0~100，默认 42%）。 */
    public static final String KEY_SHEET_DIM_NIGHT = "sheet_dim_night";
    /** 快捷抽屉液态玻璃拟态开关（默认开启）。 */
    public static final String KEY_SHEET_LIQUID_GLASS = "sheet_liquid_glass";

    /** 默认工作目录（容器内路径，直通手机物理存储 Download/DSHA/工作区）。 */
    public static final String DEFAULT_WORKDIR = "/root/内部存储/工作区";
}
