package com.deepseekharness.app.core;

import android.content.Context;
import android.os.SystemClock;
import com.deepseekharness.app.util.StartupTrace;
import com.deepseekharness.app.util.SensitiveData;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.json.JSONObject;

/** 将实际运行输出和网页错误合并为有界时间线；不根据日志自动修改插件。 */
public final class StartupDiagnostics {
    /** 只发失效通知；监听方异步获取完整快照，不在输出线程直接渲染。 */
    public interface ChangeListener {
        void onDiagnosticsChanged();
    }

    private final StartupTrace trace = new StartupTrace();
    private final CopyOnWriteArrayList<ChangeListener> changeListeners = new CopyOnWriteArrayList<>();
    private final Map<String, String> owners = new LinkedHashMap<>();
    private final Map<String, String> stepStates = new LinkedHashMap<>();
    private final Context context;
    private String recentError = "";
    private int errorLines;
    public StartupDiagnostics(Context context) { this.context = context.getApplicationContext(); }
    public void addChangeListener(ChangeListener listener) {
        if (listener != null) changeListeners.addIfAbsent(listener);
    }
    public void removeChangeListener(ChangeListener listener) {
        if (listener != null) changeListeners.remove(listener);
    }
    private void notifyChanged(long previousRevision) {
        if (trace.revision() == previousRevision) return;
        for (ChangeListener listener : changeListeners) {
            try { listener.onDiagnosticsChanged(); } catch (RuntimeException ignored) { }
        }
    }
    public synchronized void begin(long generation) {
        begin(generation, false);
    }
    public synchronized void begin(long generation, boolean safe) {
        long previousRevision = trace.revision();
        owners.clear(); stepStates.clear(); recentError = ""; errorLines = 0;
        trace.begin(generation, SystemClock.elapsedRealtime(), safe);
        notifyChanged(previousRevision);
    }
    public StartupTrace.Snapshot snapshot() { return trace.snapshot(SystemClock.elapsedRealtime()); }
    public synchronized void stage(long generation, String stage) {
        if (!trace.isCurrent(generation)) return;
        long previousRevision = trace.revision();
        trace.stage(generation, SystemClock.elapsedRealtime(), stage);
        DiagnosticLog.record(context, "STARTUP_STAGE", stage);
        notifyChanged(previousRevision);
    }
    public synchronized void output(long generation, String chunk) {
        if (!trace.isCurrent(generation) || chunk == null) return;
        for (String line : chunk.split("\n")) {
            if (line.startsWith("[DSHA_STARTUP] ")) {
                try {
                    JSONObject event = new JSONObject(line.substring(15));
                    String type = event.optString("type"), name = event.optString("plugin"), message = event.optString("message");
                    if (name.length() > 214) name = "";
                    String path = event.optString("path");
                    if (!name.isEmpty() && path.startsWith("/") && owners.size() < 3000) owners.put(path + "/", name);
                    if (!name.isEmpty() && owners.size() < 3000) owners.put("\"" + name + "\"", name);
                    org.json.JSONArray ids = event.optJSONArray("ids");
                    if (ids != null) for (int i = 0; i < ids.length() && i < 100 && owners.size() < 3000; i++) {
                        String id = ids.optString(i);
                        String key = "\"" + id + "\"";
                        if (!id.isEmpty()) owners.put(key, owners.containsKey(key) && !name.equals(owners.get(key)) ? "" : name);
                    }
                    if ("stage".equals(type)) stage(generation, message);
                    else if ("step".equals(type)) step(generation, event.optString("id"), event.optString("label"),
                            event.optString("status"), event.optString("message"));
                    else if ("issue".equals(type)) issue(generation, name, message);
                    else if (!message.isEmpty()) trace.add(generation, SystemClock.elapsedRealtime(), message);
                    continue;
                } catch (Exception ignored) { }
            }
            trace.add(generation, SystemClock.elapsedRealtime(), line);
            if (line.matches("(?i).*(error|failed|cannot|did not activate|missing).*")) {
                recentError = line; errorLines = 12;
                String name = owner(line);
                if (!name.isEmpty()) issue(generation, name, line);
            } else if (errorLines-- > 0) {
                String name = owner(line);
                if (!name.isEmpty()) issue(generation, name, recentError + "\n" + line);
            }
        }
    }
    private String owner(String text) {
        return com.deepseekharness.app.util.PluginFailureOwner.find(owners, text);
    }
    public synchronized void browser(long generation, String detail) {
        if (!trace.isCurrent(generation)) return;
        issue(generation, owner(detail), detail);
    }
    public synchronized boolean pageEvent(long generation, JSONObject event) {
        if (!trace.isCurrent(generation)) return false;
        String type = event.optString("type"), detail = event.optString("message");
        String id = event.optString("id");
        if ("ready".equals(type)) { browserReady(generation); return false; }
        if ("issue".equals(type)) {
            String name = owner("\"" + id + "\" " + detail);
            issue(generation, name, (id.isEmpty() ? "" : id + "：") + detail);
            if (name.isEmpty()) for (String line : detail.split("\n")) {
                String candidate = owner(line);
                if (!candidate.isEmpty()) issue(generation, candidate, line);
            }
            return event.optBoolean("fatal") && !snapshot().browserReady;
        }
        trace.add(generation, SystemClock.elapsedRealtime(), detail);
        return false;
    }
    public synchronized void issue(long generation, String name, String detail) {
        if (!trace.isCurrent(generation)) return;
        long previousRevision = trace.revision();
        trace.issue(generation, SystemClock.elapsedRealtime(), name, detail);
        DiagnosticLog.record(context, "STARTUP_ERROR", name + ": " + SensitiveData.redact(detail));
        notifyChanged(previousRevision);
    }
    /** 启动阶段步骤事件：进行中/成功/失败；同一 id 只在状态变化时落一条。 */
    public synchronized void step(long generation, String id, String label, String status, String message) {
        if (!trace.isCurrent(generation)) return;
        if (id == null || id.trim().isEmpty()) id = label == null ? "" : label.trim();
        if (label == null || label.trim().isEmpty()) label = id;
        if (status == null) status = "";
        if (id.isEmpty() && label.isEmpty()) return;
        long previousRevision = trace.revision();
        long now = SystemClock.elapsedRealtime();
        trace.step(generation, now, id, label, status, message);
        String previous = stepStates.get(id);
        if (status.equals(previous)) {
            // 状态相同但详情/异常可能变化，仍须让页面取得新快照。
            notifyChanged(previousRevision);
            return;
        }
        stepStates.put(id, status);
        String detail = message == null ? "" : message.replace('\r', ' ').replace('\n', ' ').trim();
        if (detail.length() > 1200) detail = detail.substring(0, 1200) + "…";
        String line;
        if ("running".equals(status)) {
            line = "[进行中] 启动「" + label + "」…";
        } else if ("ok".equals(status)) {
            line = "[成功] " + label + (detail.isEmpty() ? "" : "：" + detail);
        } else if ("fail".equals(status)) {
            line = "[失败] " + label + (detail.isEmpty() ? "" : "：" + detail);
        } else {
            line = label + (detail.isEmpty() ? "" : "：" + detail);
        }
        trace.add(generation, now, line);
        DiagnosticLog.record(context, "STARTUP_STEP", SensitiveData.redact(line));
        notifyChanged(previousRevision);
    }
    public synchronized void browserReady(long generation) {
        long previousRevision = trace.revision();
        trace.browserReady(generation, SystemClock.elapsedRealtime());
        notifyChanged(previousRevision);
    }
    public synchronized void cancel(long generation) {
        long previousRevision = trace.revision();
        trace.cancel(generation, SystemClock.elapsedRealtime());
        notifyChanged(previousRevision);
    }

    /** 成功重试不得覆盖上次失败证据，供旧设备无输出退出时排查。 */
    public void preserveFailure(java.io.File runtimeLog, String reason) {
        try {
            String text = "最近启动失败\n" + new java.util.Date() + "\n" + reason
                    + "\n\n" + snapshot().log + "\n\n=== 进程输出 ===\n";
            if (runtimeLog.isFile() && !com.deepseekharness.app.util.Compat.isSymbolicLink(runtimeLog))
                text += com.deepseekharness.app.util.TextLogTail.read(runtimeLog, 256 * 1024);
            com.deepseekharness.app.util.Compat.write(new java.io.File(context.getFilesDir(), "last-startup-failure.log"),
                    SensitiveData.redact(text).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception ignored) { }
    }

    public static String lastFailure(Context context) {
        try {
            java.io.File file = new java.io.File(context.getFilesDir(), "last-startup-failure.log");
            return file.isFile() ? SensitiveData.redact(com.deepseekharness.app.util.TextLogTail.read(file, 384 * 1024)) : "暂无保留的失败记录\n";
        } catch (Exception error) { return "失败记录暂不可读\n"; }
    }
}
