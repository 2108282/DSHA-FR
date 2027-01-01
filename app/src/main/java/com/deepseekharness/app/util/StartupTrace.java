package com.deepseekharness.app.util;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 有界、脱敏的启动时间线与步骤状态机；阶段和插件故障随任务保留，不依赖某个页面的回调。 */
public final class StartupTrace {
    private static final int MAX_CHARS = 48 * 1024;
    private static final int MAX_LINES = 300;
    private static final int MAX_STEPS = 48;
    private static final int MAX_STEP_ISSUES = 20;

    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private final LinkedHashMap<String, String> issues = new LinkedHashMap<>();
    private final LinkedHashMap<String, MutableStep> steps = new LinkedHashMap<>();
    private long generation, began, stageBegan, revision, finishedElapsedMs = -1L;
    private String stage = "尚未启动";
    private String activeStageStepId = "";
    private int length;
    private boolean safe, browserReady;

    public static final class IssueItem {
        public final String plugin;
        public final String level;
        public final String detail;

        public IssueItem(String plugin, String level, String detail) {
            this.plugin = plugin;
            this.level = level;
            this.detail = detail;
        }
    }

    public static final class StepItem {
        public final String id;
        public final String label;
        public final String detail;
        public final String status;
        public final long startMs;
        public final long durationMs;
        public final List<IssueItem> issues;

        public StepItem(String id, String label, String detail, String status,
                        long startMs, long durationMs, List<IssueItem> issues) {
            this.id = id;
            this.label = label;
            this.detail = detail;
            this.status = status;
            this.startMs = startMs;
            this.durationMs = durationMs;
            this.issues = Collections.unmodifiableList(issues);
        }

        public boolean hasWarningIssue() {
            for (IssueItem item : issues) {
                if ("warn".equals(item.level)) return true;
            }
            return false;
        }

        public boolean hasErrorIssue() {
            for (IssueItem item : issues) {
                if ("err".equals(item.level)) return true;
            }
            return false;
        }
    }

    private static final class MutableStep {
        final String id;
        String label;
        String detail = "";
        String status;
        long startMs;
        long durationMs = -1L;
        final List<IssueItem> issues = new ArrayList<>();

        MutableStep(String id, String label, String status, long startMs) {
            this.id = id;
            this.label = label;
            this.status = status;
            this.startMs = startMs;
        }

        StepItem freeze() {
            return new StepItem(id, label, detail, status, startMs, durationMs, new ArrayList<>(issues));
        }
    }

    public static final class Snapshot {
        public final long generation, revision, elapsedMs, stageElapsedMs;
        public final String stage, log;
        public final boolean safe, browserReady, finished;
        public final Map<String, String> issues;
        public final List<StepItem> steps;

        Snapshot(long generation, long revision, long elapsed, long stageElapsed, String stage, String log,
                 boolean safe, boolean ready, boolean finished, Map<String, String> issues, List<StepItem> steps) {
            this.generation = generation;
            this.revision = revision;
            elapsedMs = elapsed;
            stageElapsedMs = stageElapsed;
            this.stage = stage;
            this.log = log;
            this.safe = safe;
            browserReady = ready;
            this.finished = finished;
            this.issues = Collections.unmodifiableMap(issues);
            this.steps = Collections.unmodifiableList(steps);
        }
    }

    public synchronized void begin(long next, long now) {
        generation = next;
        began = stageBegan = now;
        finishedElapsedMs = -1L;
        stage = "排队启动";
        activeStageStepId = "";
        safe = false;
        browserReady = false;
        lines.clear();
        issues.clear();
        steps.clear();
        length = 0;
        revision++;
        add(next, now, "开始启动 DSH");
        openStageStep("排队启动", 0L);
    }

    public synchronized void begin(long next, long now, boolean safeMode) {
        begin(next, now);
    }

    public synchronized void stage(long expected, long now, String next) {
        if (expected != generation || next == null || next.equals(stage)) return;
        long rel = Math.max(0L, now - began);
        add(expected, now, "[成功] 完成「" + stage + "」，耗时 " + format(now - stageBegan));
        closeActiveStageStep(rel);
        stage = clean(next);
        stageBegan = now;
        add(expected, now, "[进行中] 正在" + stage + "…");
        if (isTerminalReadyStage(stage)) {
            if (finishedElapsedMs < 0L) finishedElapsedMs = rel;
        } else if (!isWrapperStage(stage)) {
            openStageStep(stage, rel);
        }
        revision++;
    }

    public synchronized void step(long expected, long now, String id, String label, String status, String message) {
        if (expected != generation) return;
        String cleanId = clean(id);
        String cleanLabel = normalizeLabel(cleanId, clean(label), clean(status));
        if (cleanId.isEmpty()) cleanId = cleanLabel;
        if (cleanLabel.isEmpty()) cleanLabel = cleanId;
        if (cleanId.isEmpty()) return;

        String rawStatus = clean(status);
        String normStatus = normalizeStatus(rawStatus);
        String cleanedMessage = clean(message);
        String detail = formatDetail(cleanId, normStatus, cleanedMessage);
        long rel = Math.max(0L, now - began);

        MutableStep item = steps.get(cleanId);
        if (item == null) {
            if (steps.size() >= MAX_STEPS) return;
            item = new MutableStep(cleanId, cleanLabel, normStatus, rel);
            item.detail = detail;
            if (!"running".equals(normStatus)) {
                item.durationMs = 0L;
            }
            if ("fail".equals(normStatus) && !cleanedMessage.isEmpty()) {
                attachStepIssue(item, cleanedMessage);
            }
            steps.put(cleanId, item);
            revision++;
            return;
        }

        boolean changed = false;
        if (!cleanLabel.equals(item.label)) {
            item.label = cleanLabel;
            changed = true;
        }
        if ("running".equals(normStatus)) {
            // Already running: keep original startMs so duration ticks smoothly.
            if (!"running".equals(item.status)) {
                item.status = "running";
                item.startMs = rel;
                item.durationMs = -1L;
                changed = true;
            }
        } else {
            if (!normStatus.equals(item.status)) {
                item.status = normStatus;
                if (item.durationMs < 0L) {
                    item.durationMs = Math.max(0L, rel - item.startMs);
                }
                changed = true;
            }
        }
        if ("fail".equals(normStatus) && !cleanedMessage.isEmpty() && (!"plugins".equals(cleanId) || item.issues.isEmpty())) {
            if (attachStepIssue(item, cleanedMessage)) {
                changed = true;
            }
        }
        if (!detail.isEmpty() && !detail.equals(item.detail)) {
            item.detail = detail;
            changed = true;
        }
        if (changed) revision++;
    }

    public synchronized void add(long expected, long now, String text) {
        if (expected != generation || text == null) return;
        for (String raw : text.replace('\r', '\n').split("\n")) {
            String value = clean(raw);
            if (value.isEmpty()) continue;
            if (value.length() > 3000) value = value.substring(0, 3000) + "…";
            String line = "[" + format(now - began) + "] " + value;
            if (!lines.isEmpty() && lines.peekLast().equals(line)) continue;
            lines.addLast(line);
            length += line.length() + 1;
            while (length > MAX_CHARS || lines.size() > MAX_LINES) length -= lines.removeFirst().length() + 1;
            revision++;
        }
    }

    public synchronized void issue(long expected, long now, String plugin, String detail) {
        if (expected != generation) return;
        String name = plugin == null ? "" : clean(plugin);
        String reason = clean(detail);
        if (name.length() > 180 || reason.isEmpty()) return;
        if (reason.length() > 1200) reason = reason.substring(0, 1200) + "…";
        if (reason.equals(issues.get(name))) return;
        issues.put(name, reason);
        while (issues.size() > 20) issues.remove(issues.keySet().iterator().next());
        add(expected, now, (name.isEmpty() ? "插件加载异常" : "插件「" + name + "」异常") + "：" + reason);
        attachPluginIssue(now, name, reason);
    }

    public synchronized void browserReady(long expected, long now) {
        if (expected != generation || browserReady) return;
        browserReady = true;
        stage(expected, now, "网页已就绪");
        revision++;
    }

    /** 停止、超时或提前退出时冻结总耗时，并把所有仍在进行中的步骤标记为已中断。 */
    public synchronized void cancel(long expected, long now) {
        if (expected != generation || expected <= 0L) return;
        long rel = Math.max(0L, now - began);
        boolean changed = !activeStageStepId.isEmpty();
        if (finishedElapsedMs < 0L) {
            finishedElapsedMs = rel;
            changed = true;
        }
        for (MutableStep item : steps.values()) {
            if ("running".equals(item.status)) {
                item.status = "cancelled";
                changed = true;
                if (item.durationMs < 0L) {
                    item.durationMs = Math.max(0L, rel - item.startMs);
                }
            }
        }
        activeStageStepId = "";
        if (changed) revision++;
    }

    public synchronized Snapshot snapshot(long now) {
        List<StepItem> frozen = new ArrayList<>(steps.size());
        for (MutableStep s : steps.values()) {
            frozen.add(s.freeze());
        }
        long elapsed = generation <= 0L ? 0L : (finishedElapsedMs >= 0L ? finishedElapsedMs : Math.max(0L, now - began));
        long stageElapsed = generation <= 0L ? 0L : Math.max(0L, now - stageBegan);
        return new Snapshot(generation, revision, elapsed, stageElapsed,
                stage, String.join("\n", lines), safe, browserReady, finishedElapsedMs >= 0L,
                new LinkedHashMap<>(issues), frozen);
    }

    /** 仅查询变更号，避免通知去重时构造整份日志和步骤快照。 */
    public synchronized long revision() { return revision; }

    public synchronized boolean isCurrent(long expected) {
        return expected > 0 && expected == generation;
    }

    private void openStageStep(String stageLabel, long relMs) {
        if (stageLabel == null || stageLabel.isEmpty()) return;
        String id = "stage:" + stageLabel;
        activeStageStepId = id;
        if (!steps.containsKey(id) && steps.size() < MAX_STEPS) {
            steps.put(id, new MutableStep(id, stageLabel, "running", relMs));
        }
    }

    private void closeActiveStageStep(long relMs) {
        if (activeStageStepId.isEmpty()) return;
        MutableStep item = steps.get(activeStageStepId);
        if (item != null && "running".equals(item.status)) {
            item.status = "ok";
            item.durationMs = Math.max(0L, relMs - item.startMs);
        }
        activeStageStepId = "";
    }

    private void attachPluginIssue(long now, String plugin, String reason) {
        MutableStep pluginStep = steps.get("plugins");
        if (pluginStep == null) {
            if (steps.size() >= MAX_STEPS) return;
            pluginStep = new MutableStep("plugins", "加载 DSH 插件", "running", Math.max(0L, now - began));
            steps.put("plugins", pluginStep);
        }
        String level = classifyIssueLevel(reason);
        for (IssueItem existing : pluginStep.issues) {
            if (existing.plugin.equals(plugin) && existing.detail.equals(reason)) {
                return;
            }
        }
        if (pluginStep.issues.size() >= MAX_STEP_ISSUES) {
            pluginStep.issues.remove(0);
        }
        pluginStep.issues.add(new IssueItem(plugin, level, reason));
        revision++;
    }

    private static boolean attachStepIssue(MutableStep step, String rawReason) {
        String reason = rawReason.replace('\r', ' ').replace('\n', ' ').trim();
        if (reason.isEmpty()) return false;
        if (reason.length() > 1200) reason = reason.substring(0, 1200) + "…";
        for (IssueItem existing : step.issues) {
            if (existing.plugin.isEmpty() && existing.detail.equals(reason)) {
                return false;
            }
        }
        if (step.issues.size() >= MAX_STEP_ISSUES) {
            step.issues.remove(0);
        }
        step.issues.add(new IssueItem("", "err", reason));
        return true;
    }

    private static boolean isTerminalReadyStage(String name) {
        return "服务已就绪，等待进入网页".equals(name)
                || "网页已就绪".equals(name);
    }

    private static boolean isWrapperStage(String name) {
        return "等待鉴权链接".equals(name) || isTerminalReadyStage(name);
    }

    private static String normalizeLabel(String id, String label, String status) {
        if ("guards".equals(id) || "生成安全守卫与工具包装".equals(label)) {
            return "配置安全环境与工具";
        }
        if ("ready".equals(id) && "ok".equals(status)) {
            return "服务就绪";
        }
        if ("ready".equals(id) && "等待服务就绪".equals(label)) {
            return "服务就绪";
        }
        return label;
    }

    private static String normalizeStatus(String raw) {
        if ("ok".equals(raw) || "fail".equals(raw) || "running".equals(raw)) {
            return raw;
        }
        return raw.isEmpty() ? "running" : raw;
    }

    private static String formatDetail(String id, String status, String message) {
        if (message.isEmpty()) return "";
        if ("fail".equals(status)) {
            // Full failure details expand inside the collapsible issue box below this row.
            return "";
        }
        String detail = message.replace('\r', ' ').replace('\n', ' ').trim();
        if (detail.startsWith("PID:")) {
            detail = "PID " + detail.substring(4).trim();
        }
        if (detail.length() > 80) detail = detail.substring(0, 80) + "…";
        return detail;
    }

    private static String classifyIssueLevel(String reason) {
        String lower = reason.toLowerCase(Locale.ROOT);
        if (lower.contains("pending") || lower.contains("缺少服务")
                || lower.contains("did not activate") || lower.contains("failed")
                || lower.contains("error") || lower.contains("cannot")) {
            return "err";
        }
        if (lower.contains("no register()") || lower.contains("deprecated")
                || lower.contains("warning") || lower.contains("警告") || lower.contains("(#677)")) {
            return "warn";
        }
        return "err";
    }

    public static String formatDuration(long ms) {
        return format(ms);
    }

    private static String format(long ms) {
        return String.format(Locale.ROOT, "%.1fs", Math.max(0, ms) / 1000.0);
    }

    private static String clean(String text) {
        return SensitiveData.redact(text == null ? "" : text.replaceAll("\u001B\\[[0-?]*[ -/]*[@-~]", ""))
                .replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "").trim();
    }
}
