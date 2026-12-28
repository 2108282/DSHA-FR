package com.deepseekharness.app.core;

import android.app.Activity;
import android.app.AlarmManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Process;
import android.provider.Settings;

import com.deepseekharness.app.FreezeAlarmReceiver;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 精确闹钟权限（闹钟和提醒）运行时工具：状态检测、系统设置三级回退跳转与用户显式点击触发的 Root 兜底授权。
 */
public final class ExactAlarmPermission {

    private static final int MAX_OUTPUT_BYTES = 4096;
    private static final AtomicBoolean GRANT_IN_FLIGHT = new AtomicBoolean(false);

    public enum OpenResult {
        EXACT_ALARM_APP,
        EXACT_ALARM_LIST,
        APP_DETAILS,
        FAILED
    }

    public static final class GrantResult {
        public final boolean granted;
        public final String message;

        public GrantResult(boolean granted, String message) {
            this.granted = granted;
            this.message = message;
        }
    }

    private ExactAlarmPermission() {
    }

    public static boolean isGranted(Context context) {
        if (context == null) return false;
        try {
            AlarmManager alarms = context.getSystemService(AlarmManager.class);
            return alarms != null && alarms.canScheduleExactAlarms();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /**
     * 三级回退打开系统精确闹钟权限设置，兼容不同国产 ROM 对特殊应用权限页的裁剪。
     */
    public static OpenResult openSettings(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return OpenResult.FAILED;
        }
        String pkg = activity.getPackageName();
        try {
            Intent direct = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM);
            direct.setData(Uri.parse("package:" + pkg));
            activity.startActivity(direct);
            return OpenResult.EXACT_ALARM_APP;
        } catch (Throwable ignored) {
        }
        try {
            Intent list = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM);
            activity.startActivity(list);
            return OpenResult.EXACT_ALARM_LIST;
        } catch (Throwable ignored) {
        }
        try {
            Intent details = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            details.setData(Uri.parse("package:" + pkg));
            activity.startActivity(details);
            return OpenResult.APP_DETAILS;
        } catch (Throwable ignored) {
            return OpenResult.FAILED;
        }
    }

    public static String openSettingsHint(OpenResult result) {
        if (result == OpenResult.EXACT_ALARM_LIST) {
            return "请在列表中找到本应用并开启「允许设置闹钟和提醒」";
        }
        if (result == OpenResult.APP_DETAILS) {
            return "已打开应用详情页，请查找「闹钟和提醒」；若系统隐藏了入口，可返回使用 Root 兜底授权";
        }
        if (result == OpenResult.FAILED) {
            return "无法打开系统闹钟设置，请直接点击「Root 兜底授权」";
        }
        return "";
    }

    /**
     * 仅在用户显式点击「Root 兜底授权」时调用：执行 appops 放行并以系统 canScheduleExactAlarms() 实测核验。
     */
    public static GrantResult grantWithRoot(Context context) {
        if (context == null) {
            return new GrantResult(false, "无法获取应用上下文");
        }
        Context app = context.getApplicationContext();
        if (isGranted(app)) {
            FreezeAlarmReceiver.restoreAfterPermissionChange(app);
            return new GrantResult(true, "已具备精确闹钟权限");
        }
        if (!GRANT_IN_FLIGHT.compareAndSet(false, true)) {
            return new GrantResult(false, "Root 授权正在执行中，请稍候");
        }
        java.lang.Process process = null;
        try {
            int userId = Process.myUid() / 100000;
            String command = ExactAlarmPolicy.grantCommand(app.getPackageName(), userId);
            process = new ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .start();
            closeQuietly(process.getOutputStream());
            final java.lang.Process running = process;
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> drainBounded(running.getInputStream(), buffer), "exact-alarm-root-io");
            reader.setDaemon(true);
            reader.start();

            boolean finished = process.waitFor(15, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                closeProcessStreams(process);
                reader.join(300);
                return new GrantResult(false, "Root 授权超时，请检查 Root 管理器是否拦截弹窗");
            }
            reader.join(500);

            boolean granted = isGranted(app);
            if (!granted && process.exitValue() == 0) {
                // 部分 ROM 的 AppOps 变更同步存在毫秒级延迟，做一次短等待后复检。
                Thread.sleep(150);
                granted = isGranted(app);
            }
            if (granted) {
                FreezeAlarmReceiver.restoreAfterPermissionChange(app);
                return new GrantResult(true, "已通过 Root 授予精确闹钟权限");
            }
            String detail = ExactAlarmPolicy.sanitizeOutput(buffer.toString(StandardCharsets.UTF_8.name()));
            if (!detail.isEmpty()) {
                return new GrantResult(false, "Root 授权未生效：" + detail);
            }
            return new GrantResult(false, "Root 授权未生效，请检查 Root 权限或前往系统设置开启");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new GrantResult(false, "Root 授权已中断");
        } catch (Throwable t) {
            String msg = ExactAlarmPolicy.sanitizeOutput(t.getMessage());
            return new GrantResult(false, "Root 授权失败：" + (msg.isEmpty() ? "请检查 Root 权限" : msg));
        } finally {
            if (process != null) {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
                closeProcessStreams(process);
            }
            GRANT_IN_FLIGHT.set(false);
        }
    }

    private static void closeProcessStreams(java.lang.Process process) {
        closeQuietly(process.getOutputStream());
        closeQuietly(process.getInputStream());
        closeQuietly(process.getErrorStream());
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (IOException ignored) {
        }
    }

    private static void drainBounded(InputStream input, ByteArrayOutputStream target) {
        if (input == null) return;
        byte[] chunk = new byte[512];
        int total = 0;
        try {
            int n;
            while ((n = input.read(chunk)) != -1) {
                if (total < MAX_OUTPUT_BYTES) {
                    int take = Math.min(n, MAX_OUTPUT_BYTES - total);
                    target.write(chunk, 0, take);
                    total += take;
                }
            }
        } catch (IOException ignored) {
        }
    }
}
