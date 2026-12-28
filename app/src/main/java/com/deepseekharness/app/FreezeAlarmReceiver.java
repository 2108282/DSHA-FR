package com.deepseekharness.app;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.AtomicFile;
import android.util.Log;

import com.deepseekharness.app.core.ConfigStore;
import com.deepseekharness.app.core.FreezeLogRepository;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 非导出接收器。闹钟只通知守护脚本，不启动服务、不投递任务、不持有准备锁。 */
public final class FreezeAlarmReceiver extends BroadcastReceiver {
    private static final String WAKE = "com.deepseekharness.app.FREEZER_WAKE";
    private static final int FLAGS = PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_IMMUTABLE;
    private static final Object LOCK = new Object();
    private static final ThreadPoolExecutor PLAN_LOG_EXECUTOR = createPlanLogExecutor();
    private static boolean recovered;

    private static ThreadPoolExecutor createPlanLogExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                1, 1, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(32),
                runnable -> {
                    Thread thread = new Thread(runnable, "dsha-plan-log");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.DiscardOldestPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static final class AndroidDevice implements FreezeAlarmPlan.Device {
        final Context context;
        final AlarmManager alarms;
        final AtomicFile file;
        volatile Future<?> lastLogTask;

        AndroidDevice(Context context) {
            this.context = context;
            alarms = context.getSystemService(AlarmManager.class);
            file = new AtomicFile(new File(context.getNoBackupFilesDir(), "freeze-alarm-v1"));
        }

        FreezeAlarmPlan load() throws IOException {
            return new FreezeAlarmPlan(this, file.getBaseFile().exists()
                    ? new String(file.readFully(), StandardCharsets.US_ASCII) : null);
        }

        @Override public void save(String text) throws IOException {
            FileOutputStream output = file.startWrite();
            try {
                output.write(text.getBytes(StandardCharsets.US_ASCII));
                output.getFD().sync();
                file.finishWrite(output);
            } catch (IOException | RuntimeException e) {
                file.failWrite(output);
                throw e;
            }
            // AtomicFile 某些版本在 rename 失败时只记日志；不能向 Host 回成功。
            if (!text.equals(new String(file.readFully(), StandardCharsets.US_ASCII))) {
                throw new IOException("闹钟回执未持久化");
            }
        }

        @Override public long now() { return System.currentTimeMillis(); }
        @Override public boolean enabled() { return new ConfigStore(context).isIdleFreezeEnabled(); }
        @Override public boolean exact() { return alarms != null && alarms.canScheduleExactAlarms(); }

        private Intent intent() { return new Intent(context, FreezeAlarmReceiver.class).setAction(WAKE); }

        private PendingIntent pending() {
            return PendingIntent.getBroadcast(context, 0, intent(), FLAGS | PendingIntent.FLAG_NO_CREATE);
        }

        // Android 不提供任意闹钟的枚举 API；还须结合持久登记结果、权限和广播恢复判断。
        @Override public boolean registered() { return pending() != null; }

        @Override public void cancel() {
            PendingIntent token = pending();
            if (token == null) return;
            try { if (alarms != null) alarms.cancel(token); }
            finally { token.cancel(); }
        }

        @Override public void arm(FreezeAlarmPlan.Entry entry) {
            Intent intent = intent().putExtra("id", entry.id).putExtra("version", entry.version)
                    .putExtra("due", entry.due).putExtra("trigger", entry.trigger).putExtra("attempt", entry.attempt);
            PendingIntent token = PendingIntent.getBroadcast(context, 0, intent, FLAGS | PendingIntent.FLAG_CANCEL_CURRENT);
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, entry.trigger, token);
        }

        @Override public void onPlanEvent(String code, long triggerMs, long dueMs) {
            long nowMs = System.currentTimeMillis();
            try {
                lastLogTask = PLAN_LOG_EXECUTOR.submit(() -> {
                    if (!FreezeLogRepository.appendPlanQuietly(code, triggerMs, dueMs, nowMs)) {
                        Log.w("DSHA", "[PLAN] 写入唤醒计划日志失败");
                    }
                });
            } catch (Throwable ignored) {
                Log.w("DSHA", "[PLAN] 唤醒计划日志入队失败");
            }
        }

        void awaitLastPlanLog(long timeout, TimeUnit unit) {
            Future<?> task = lastLogTask;
            if (task == null) return;
            try {
                task.get(timeout, unit);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (TimeoutException | ExecutionException | RuntimeException ignored) {
            }
        }
    }

    static String request(Context context, String path) {
        synchronized (LOCK) {
            try {
                return new AndroidDevice(context).load().request(path);
            } catch (IOException | RuntimeException e) {
                Log.w("DSHA", "[PLAN] 无法读取静默唤醒回执");
                return "{\"v\":1,\"status\":\"failed\",\"request_id\":\"\",\"version\":0,\"due_ms\":0,\"current_version\":0}";
            }
        }
    }

    static void recover(Context context) {
        synchronized (LOCK) {
            if (recovered) return;
            try {
                AndroidDevice device = new AndroidDevice(context.getApplicationContext());
                FreezeAlarmPlan.Entry missed = device.load().recover(false);
                recovered = true;
                // Application 冷启动时桥可能早于接收器运行；不阻塞桥监听，也不另设一次闹钟。
                if (missed != null) new Thread(() -> {
                    try { dispatch(device, missed); }
                    catch (IOException | RuntimeException e) { Log.w("DSHA", "[ALARM] 恢复交接失败"); }
                }, "dsha-freeze-recover").start();
            } catch (IOException | RuntimeException e) {
                Log.w("DSHA", "[PLAN] 恢复静默唤醒回执失败");
            }
        }
    }

    public static void disable(Context context) { setStopped(context, true); }
    public static void enable(Context context) { setStopped(context, false); }

    /** 权限变化后（例如 Root 兜底授权完成）主动恢复已有定时唤醒计划，避免部分 ROM 延迟广播。 */
    public static void restoreAfterPermissionChange(Context context) {
        if (context == null) return;
        new Thread(() -> {
            try {
                AndroidDevice device = new AndroidDevice(context.getApplicationContext());
                FreezeAlarmPlan.Entry candidate;
                synchronized (LOCK) {
                    FreezeAlarmPlan plan = device.load();
                    candidate = recovered ? plan.restore(true) : plan.recover(true);
                    recovered = true;
                }
                if (candidate != null) dispatch(device, candidate);
            } catch (IOException | RuntimeException e) {
                Log.w("DSHA", "[PLAN] 权限变化后恢复静默唤醒失败");
            }
        }, "dsha-freeze-perm-restore").start();
    }

    private static void setStopped(Context context, boolean stopped) {
        synchronized (LOCK) {
            try {
                new AndroidDevice(context).load().setStopped(stopped);
            } catch (IOException | RuntimeException e) {
                Log.w("DSHA", "[PLAN] 同步静默唤醒开关失败");
            }
        }
    }

    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        PendingResult result = goAsync();
        new Thread(() -> {
            try {
                AndroidDevice device = new AndroidDevice(context.getApplicationContext());
                FreezeAlarmPlan.Entry candidate;
                if (WAKE.equals(intent.getAction())) {
                    candidate = new FreezeAlarmPlan.Entry(intent.getStringExtra("id"), intent.getLongExtra("version", -1),
                            intent.getLongExtra("due", -1), "armed", intent.getLongExtra("trigger", -1),
                            intent.getIntExtra("attempt", -1));
                } else {
                    // 系统撤销精确闹钟权限时会删除闹钟，不能仅凭 PendingIntent 存在推断仍已登记。
                    boolean force = AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED.equals(intent.getAction())
                            || Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())
                            || Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction());
                    synchronized (LOCK) {
                        FreezeAlarmPlan plan = device.load();
                        candidate = recovered ? plan.restore(force) : plan.recover(force);
                        recovered = true;
                    }
                }
                if (candidate != null) dispatch(device, candidate);
                else device.awaitLastPlanLog(3, TimeUnit.SECONDS);
            } catch (IOException | RuntimeException e) {
                Log.w("DSHA", "[ALARM] 静默唤醒处理失败");
            } finally {
                result.finish();
            }
        }, "dsha-freeze-alarm").start();
    }

    private static void dispatch(AndroidDevice device, FreezeAlarmPlan.Entry candidate) throws IOException {
        FreezeAlarmPlan.Entry entry;
        File out = null;
        try {
            Process process;
            synchronized (LOCK) {
                entry = device.load().begin(candidate.id, candidate.version, candidate.due, candidate.trigger, candidate.attempt);
                if (entry == null) return;
                recovered = true;
                // 只有持久化并匹配的两个正整数能进入固定命令。脚本检查开关、PID、实例及真实冻结状态。
                String command = "sh /data/adb/dsha/scripts/idle-freezer.sh scheduled " + entry.version + " " + entry.due / 1000;
                try {
                    // 缓存目录不可写也必须走 finish(false)，保留 begin 已登记的限次兜底。
                    out = File.createTempFile("freeze-alarm-", ".log", device.context.getCacheDir());
                    process = new ProcessBuilder("su", "-c", command).redirectErrorStream(true).redirectOutput(out).start();
                } catch (IOException | RuntimeException e) {
                    device.load().finish(entry, false);
                    throw e;
                }
            }
            boolean ok = false;
            try {
                if (process.waitFor(6, TimeUnit.SECONDS) && process.exitValue() == 0 && out.length() <= 4096) {
                    try (BufferedReader lines = Files.newBufferedReader(out.toPath(), StandardCharsets.UTF_8)) {
                        ok = lines.lines().anyMatch("OK: scheduled"::equals);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                if (process.isAlive()) process.destroy();
                synchronized (LOCK) { device.load().finish(entry, ok); }
                if (!ok) Log.w("DSHA", "[ALARM] 未确认脚本接管");
            }
        } finally {
            if (out != null) out.delete();
        }
    }
}
