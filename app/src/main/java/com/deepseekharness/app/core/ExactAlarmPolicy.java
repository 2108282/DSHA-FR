package com.deepseekharness.app.core;

import com.deepseekharness.app.util.ShellQuote;

import java.util.regex.Pattern;

/**
 * 精确闹钟（定时唤醒）权限的纯 Java 策略与命令构造逻辑，便于脱离 Android SDK 做隔离单测。
 */
public final class ExactAlarmPolicy {

    public static final String PREF_STARTUP_PROMPTED = "exact_alarm_startup_prompted";
    private static final Pattern PACKAGE_NAME_PATTERN =
            Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$");

    private ExactAlarmPolicy() {
    }

    public static boolean isValidPackageName(String packageName) {
        return packageName != null
                && packageName.length() <= 255
                && PACKAGE_NAME_PATTERN.matcher(packageName).matches();
    }

    /**
     * 构造 Root 兜底授予 SCHEDULE_EXACT_ALARM 的单行 POSIX shell 命令。
     * 仅接受合法 Android 包名与非负多用户 ID，严禁拼接任意未校验字符串。
     */
    public static String grantCommand(String packageName, int userId) {
        if (!isValidPackageName(packageName)) {
            throw new IllegalArgumentException("非法应用包名");
        }
        if (userId < 0) {
            throw new IllegalArgumentException("非法用户 ID");
        }
        String quotedPkg = ShellQuote.arg(packageName);
        String uidGrant = "(cmd appops set --user " + userId + " --uid " + quotedPkg + " SCHEDULE_EXACT_ALARM allow"
                + " || cmd appops set --user " + userId + " --uid " + quotedPkg + " android:schedule_exact_alarm allow"
                + " || cmd appops set --uid " + quotedPkg + " SCHEDULE_EXACT_ALARM allow)";
        String pkgGrant = "(cmd appops set --user " + userId + " " + quotedPkg + " SCHEDULE_EXACT_ALARM allow"
                + " || cmd appops set --user " + userId + " " + quotedPkg + " android:schedule_exact_alarm allow"
                + " || cmd appops set " + quotedPkg + " SCHEDULE_EXACT_ALARM allow"
                + " || appops set " + quotedPkg + " SCHEDULE_EXACT_ALARM allow)";
        return "{ ok=0; " + uidGrant + " && ok=1; " + pkgGrant + " && ok=1; [ \"$ok\" -eq 1 ]; } 2>&1";
    }

    public static boolean shouldPromptOnStartup(boolean welcomed, boolean granted, boolean alreadyPrompted) {
        return welcomed && !granted && !alreadyPrompted;
    }

    public static String badgeText(boolean granted) {
        return granted ? "已开启" : "未开启";
    }

    public static String statusSummary(boolean granted) {
        return granted
                ? "已具备精确闹钟权限，有自动化任务时可提前 5 分钟静默唤醒核心。"
                : "未开启系统「闹钟和提醒」权限：有自动化任务时会保持运行不自动冻结。若系统设置隐藏了入口，可点右侧 Root 兜底授权。";
    }

    public static String settingsButtonText(boolean granted) {
        return granted ? "管理闹钟权限" : "前往系统开启";
    }

    public static String sanitizeOutput(String raw) {
        if (raw == null) return "";
        String cleaned = raw.replace('\r', ' ').replace('\n', ' ').trim();
        if (cleaned.length() > 140) {
            return cleaned.substring(0, 140) + "…";
        }
        return cleaned;
    }
}
