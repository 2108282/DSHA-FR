package com.deepseekharness.app.core;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.TimeUnit;

/** 直接访问宿主冻结日志，核心休眠或未启动时也可使用。 */
public final class FreezeLogRepository {
    private static final int MAX_LOG_BYTES = 64 * 1024;
    private static final int MAX_PLAN_LINE_CHARS = 256;
    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    public static final String PATH = "/data/adb/dsha/run/idle-freezer.log";
    public static final String FALLBACK_PATH = "/data/adb/dsha/rootfs/root/.dsh/idle-freezer.log";
    // 宿主 run 中可保留指向 rootfs 的日志软链接；只允许解析到这两个既定目标。
    private static final String SELECT_LOG =
            "LOG=/data/adb/dsha/run/idle-freezer.log; "
            + "if [ ! -e \"$LOG\" ] && [ ! -L \"$LOG\" ] && [ -f /data/adb/dsha/rootfs/root/.dsh/idle-freezer.log ]; then "
            + "LOG=/data/adb/dsha/rootfs/root/.dsh/idle-freezer.log; fi; "
            + "REAL=$(readlink -f \"$LOG\") || { echo '无法解析冻结日志位置' >&2; exit 1; }; "
            + "case \"$REAL\" in /data/adb/dsha/run/idle-freezer.log|/data/adb/dsha/rootfs/root/.dsh/idle-freezer.log) ;; "
            + "*) echo '冻结日志目标异常，拒绝访问' >&2; exit 1 ;; esac; "
            + "[ ! -L \"$REAL\" ] || { echo '冻结日志目标发生变化' >&2; exit 1; }; "
            + "[ ! -e \"$REAL\" ] || [ -f \"$REAL\" ] || { echo '冻结日志目标不是普通文件' >&2; exit 1; }; "
            + "LOG=\"$REAL\"; ";

    private FreezeLogRepository() {}

    static String readCommand() {
        return SELECT_LOG + "if [ -f \"$LOG\" ]; then tail -c " + MAX_LOG_BYTES
                + " \"$LOG\"; else printf '暂无冻结日志'; fi";
    }

    static String clearCommand() {
        // 截断原文件，保留路径与权限；后续日志仍由守护脚本正常追加。
        return SELECT_LOG + "if [ -f \"$LOG\" ]; then : > \"$LOG\"; fi";
    }

    public static final class LocationInfo {
        public final String path;
        public final boolean exists;

        public LocationInfo(String path, boolean exists) {
            this.path = path;
            this.exists = exists;
        }
    }

    static String locationCommand() {
        return SELECT_LOG + "[ -d \"${LOG%/*}\" ] || { echo '冻结日志目录不存在' >&2; exit 1; }; printf '%s' \"$LOG\"";
    }

    static String locationInfoCommand() {
        return SELECT_LOG
                + "[ -d \"${LOG%/*}\" ] || { echo '冻结日志目录不存在' >&2; exit 1; }; "
                + "if [ -f \"$LOG\" ]; then printf '1\\n%s' \"$LOG\"; else printf '0\\n%s' \"$LOG\"; fi";
    }

    static String deleteCommand() {
        // 删除解析后的日志本体，保留 run 中既有软链接；下一次 >> 会重新建立日志本体。
        return SELECT_LOG + "rm -f -- \"$LOG\"";
    }

    /** 构造脱敏单行 [PLAN] 冻结日志，不记录 token、任务正文或会话内容。 */
    public static String formatPlanLine(String code, long triggerMs, long dueMs, long nowMs) {
        if (code == null || nowMs <= 0L) return null;
        long triggerSec = triggerMs > 0L ? triggerMs / 1000L : 0L;
        long dueSec = dueMs > 0L ? dueMs / 1000L : 0L;
        String detail;
        switch (code) {
            case "armed":
                if (triggerSec <= 0L || dueSec <= 0L) return null;
                detail = "已创建定时唤醒闹钟 | code=armed | trigger=" + triggerSec + " | due=" + dueSec;
                break;
            case "restored":
                if (triggerSec <= 0L || dueSec <= 0L) return null;
                detail = "已恢复定时唤醒闹钟 | code=restored | trigger=" + triggerSec + " | due=" + dueSec;
                break;
            case "cancelled":
                detail = "已取消定时唤醒闹钟 | code=cancelled";
                break;
            case "permission":
                detail = "未能创建定时唤醒闹钟：缺少精确闹钟权限 | code=permission"
                        + (dueSec > 0L ? " | due=" + dueSec : "");
                break;
            case "failed":
                detail = "未能创建定时唤醒闹钟 | code=failed"
                        + (dueSec > 0L ? " | due=" + dueSec : "");
                break;
            default:
                return null;
        }
        String ts = LOG_TIME.format(Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()));
        return "[" + ts + "] [PLAN] " + detail;
    }

    static String appendPlanCommand(String line) {
        if (line == null || line.isEmpty() || line.length() > MAX_PLAN_LINE_CHARS
                || line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0 || line.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("非法的计划日志行");
        }
        String quoted = "'" + line.replace("'", "'\\''") + "'";
        // 守护脚本在 512KB 处裁剪；APK 仅设 640KB 兜底上限，避免同阈值竞态裁剪。
        return "umask 077; " + SELECT_LOG
                + "[ -d \"${LOG%/*}\" ] || exit 1; "
                + "printf '%s\\n' " + quoted + " >> \"$LOG\" || exit 1; "
                + "SIZE=$(wc -c < \"$LOG\" 2>/dev/null | tr -d ' \\r\\n'); "
                + "case \"$SIZE\" in ''|*[!0-9]*) ;; *) "
                + "if [ \"$SIZE\" -gt 655360 ]; then "
                + "tail -c 204800 \"$LOG\" > \"$LOG.$$.tmp\" 2>/dev/null "
                + "&& mv -f \"$LOG.$$.tmp\" \"$LOG\" 2>/dev/null "
                + "|| rm -f \"$LOG.$$.tmp\" 2>/dev/null; "
                + "fi ;; esac";
    }

    /** 异步调用方专用：尽力向宿主冻结日志追加一行 [PLAN] 记录，不抛出异常、不阻塞主链路。 */
    public static boolean appendPlanQuietly(String code, long triggerMs, long dueMs, long nowMs) {
        String line = formatPlanLine(code, triggerMs, dueMs, nowMs);
        if (line == null) return false;
        Process process = null;
        try {
            String command = appendPlanCommand(line);
            process = new ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .redirectOutput(new File("/dev/null"))
                    .start();
            closeQuietly(process.getOutputStream());
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (process != null) {
                if (process.isAlive()) process.destroyForcibly();
                closeQuietly(process.getOutputStream());
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
            }
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (IOException ignored) {
        }
    }

    static LocationInfo parseLocationInfo(String raw) throws IOException {
        if (raw == null || raw.length() < 3 || raw.charAt(1) != '\n'
                || (raw.charAt(0) != '0' && raw.charAt(0) != '1')) {
            throw new IOException("冻结日志返回了异常位置");
        }
        String path = raw.substring(2);
        if (!PATH.equals(path) && !FALLBACK_PATH.equals(path)) {
            throw new IOException("冻结日志返回了异常位置");
        }
        return new LocationInfo(path, raw.charAt(0) == '1');
    }

    /** 返回宿主真实文件位置，不创建副本。 */
    public static String location(File cacheDir) throws IOException, InterruptedException {
        String result = execute(cacheDir, locationCommand());
        if (!PATH.equals(result) && !FALLBACK_PATH.equals(result)) throw new IOException("冻结日志返回了异常位置");
        return result;
    }

    /** 返回宿主真实文件位置及当前是否存在（仅核对普通文件，不把目录/权限错误误报为缺失）。 */
    public static LocationInfo locationInfo(File cacheDir) throws IOException, InterruptedException {
        return parseLocationInfo(execute(cacheDir, locationInfoCommand()));
    }

    public static void delete(File cacheDir) throws IOException, InterruptedException {
        execute(cacheDir, deleteCommand());
    }

    public static String read(File cacheDir) throws IOException, InterruptedException {
        String text = execute(cacheDir, readCommand());
        return text.isEmpty() ? "冻结日志为空" : text;
    }

    public static void clear(File cacheDir) throws IOException, InterruptedException {
        execute(cacheDir, clearCommand());
    }

    private static String execute(File cacheDir, String command) throws IOException, InterruptedException {
        File output = File.createTempFile("freeze-log-", ".txt", cacheDir);
        Process process = null;
        try {
            process = new ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true).redirectOutput(output).start();
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                throw new IOException("操作超时，请检查 Root 授权");
            }
            if (process.exitValue() != 0) {
                throw new IOException("无法访问冻结日志，请检查 Root 权限（退出码 " + process.exitValue() + "）");
            }
            // 命令已限制输出；再次限制读取，避免意外输出占用过多界面内存。
            try (java.io.InputStream input = Files.newInputStream(output.toPath())) {
                byte[] bytes = new byte[MAX_LOG_BYTES];
                int size = 0;
                int count;
                while (size < bytes.length && (count = input.read(bytes, size, bytes.length - size)) != -1) {
                    size += count;
                }
                return new String(bytes, 0, size, StandardCharsets.UTF_8);
            }
        } finally {
            if (process != null && process.isAlive()) process.destroy();
            output.delete();
        }
    }
}
