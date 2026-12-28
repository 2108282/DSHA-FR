package com.deepseekharness.app;

import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 单计划状态机。调用方串行化所有变更；无 Android 依赖，便于用假时钟演练。 */
final class FreezeAlarmPlan {
    static final long LEAD_MS = 300_000L;
    private static final long MAX_SAFE = 9_007_199_254_740_991L;
    private static final Pattern ID = Pattern.compile("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}");
    private static final Pattern NUMBER = Pattern.compile("0|[1-9][0-9]{0,15}");

    interface Device {
        long now();
        boolean enabled();
        boolean exact();
        boolean registered();
        void cancel();
        void arm(Entry entry);
        void save(String snapshot) throws IOException;
        default void onPlanEvent(String code, long triggerMs, long dueMs) {}
    }

    static final class Entry {
        final String id;
        final long version, due, trigger;
        final int attempt;
        final String status;

        Entry(String id, long version, long due, String status, long trigger, int attempt) {
            this.id = id;
            this.version = version;
            this.due = due;
            this.status = status;
            this.trigger = trigger;
            this.attempt = attempt;
        }

        Entry with(String state) { return new Entry(id, version, due, state, trigger, attempt); }

        boolean matches(String id, long version, long due, long trigger, int attempt) {
            return this.id.equals(id) && this.version == version && this.due == due
                    && this.trigger == trigger && this.attempt == attempt;
        }
    }

    private final Device device;
    private final Set<String> previous = new LinkedHashSet<>();
    private boolean stopped;
    private Entry current = new Entry("-", 0, 0, "unknown", 0, 0);

    FreezeAlarmPlan(Device device, String snapshot) {
        this.device = device;
        if (snapshot == null) return;
        // 不把损坏的版本水位当成“首次启动”。只保存一个任务及有限数量的旧 ID 墓碑。
        String[] row = snapshot.split(" ", -1);
        if (row.length < 8 || row.length > 72 || !row[0].equals("1") || !row[1].matches("[01]")
                || !(ID.matcher(row[2]).matches() || row[2].equals("-"))
                || !row[5].matches("unknown|armed|fired|failed|permission|cancelled|dispatching|retry")
                || !row[7].matches("[012]")) throw new IllegalArgumentException();
        stopped = row[1].equals("1");
        current = new Entry(row[2], number(row[3]), number(row[4]), row[5], number(row[6]), Integer.parseInt(row[7]));
        if ((current.version == 0) != current.id.equals("-")
                || (current.version == 0) != current.status.equals("unknown")
                || ((restorable() || current.status.equals("dispatching")) && current.due <= 0)
                || ((current.status.equals("armed") || current.status.equals("retry")) && current.trigger <= 0)
                || (current.status.equals("dispatching") && current.attempt == 2 && current.trigger != 0)) {
            throw new IllegalArgumentException();
        }
        for (int i = 8; i < row.length; i++) {
            if (!ID.matcher(row[i]).matches()) throw new IllegalArgumentException();
            previous.add(row[i]);
        }
    }

    private static long number(String s) {
        if (s == null || !NUMBER.matcher(s).matches()) throw new IllegalArgumentException();
        long n = Long.parseLong(s);
        if (n > MAX_SAFE) throw new IllegalArgumentException();
        return n;
    }

    private void save(Entry e) throws IOException {
        device.save("1 " + (stopped ? 1 : 0) + " " + e.id + " " + e.version + " " + e.due + " "
                + e.status + " " + e.trigger + " " + e.attempt + (previous.isEmpty() ? "" : " " + String.join(" ", previous)));
        current = e;
    }

    private void emitPlanEvent(String code, long triggerMs, long dueMs) {
        try {
            device.onPlanEvent(code, triggerMs, dueMs);
        } catch (RuntimeException ignored) {
            // 日志回调异常绝不能破坏闹钟状态机或对外回执契约。
        }
    }

    void setStopped(boolean stop) throws IOException {
        boolean hadArmed = current.status.equals("armed") || current.status.equals("dispatching");
        stopped = stop;
        try {
            save(stop && current.due > 0 ? current.with("failed") : current);
        } finally {
            if (stop) device.cancel();
        }
        if (stop && hadArmed) {
            emitPlanEvent("cancelled", 0L, 0L);
        }
    }

    private boolean enabled() { return !stopped && device.enabled(); }

    private String receipt(String id, String state) {
        boolean same = current.id.equals(id);
        // id 已通过 UUID 白名单；不拼接请求正文、异常或令牌。
        return "{\"v\":1,\"request_id\":\"" + id + "\",\"version\":" + (same ? current.version : 0)
                + ",\"due_ms\":" + (same ? current.due : 0) + ",\"status\":\"" + state
                + "\",\"current_version\":" + current.version + "}";
    }

    private String status(String id) {
        if (!id.equals(current.id)) return previous.contains(id) ? "stale" : "unknown";
        if (current.status.equals("dispatching")) return "fired";
        if (current.status.equals("retry")) return "failed";
        if (!current.status.equals("armed")) return current.status;
        if (!enabled()) return "failed";
        if (!device.exact()) return "permission";
        long now = device.now();
        if (!device.registered() || current.due <= now) return "failed";
        if (now < current.due - LEAD_MS && current.trigger > current.due - LEAD_MS) return "failed";
        return "armed";
    }

    String request(String path) {
        String id = "";
        try {
            int q = path.indexOf('?');
            if (q < 0 || path.length() > 256) return receipt(id, "failed");
            String route = path.substring(0, q);
            Map<String, String> params = new HashMap<>();
            for (String part : path.substring(q + 1).split("&", -1)) {
                int i = part.indexOf('=');
                if (i < 1 || params.put(part.substring(0, i), part.substring(i + 1)) != null) {
                    return receipt(id, "failed");
                }
            }
            String candidate = params.getOrDefault("request_id", "");
            if (!ID.matcher(candidate).matches()) return receipt(id, "failed");
            id = candidate;
            if (!"1".equals(params.get("v"))) return receipt(id, "failed");
            if (route.equals("/app/freeze/status") && params.size() == 2) return receipt(id, status(id));
            if (!route.equals("/app/freeze/plan") || params.size() != 4) return receipt(id, "failed");
            long version = number(params.get("version")), due = number(params.get("due_ms"));
            if (id.equals(current.id)) {
                return receipt(id, current.version == version && current.due == due ? status(id) : "stale");
            }
            if (version <= current.version || previous.contains(id)) return receipt(id, "stale");
            if (current.version > 0) {
                previous.add(current.id);
                if (previous.size() > 64) previous.remove(previous.iterator().next());
            }
            boolean hadArmed = current.status.equals("armed") || current.status.equals("dispatching");
            boolean hadPlan = hadArmed || current.status.equals("permission") || current.status.equals("retry");
            // 先持久化新的拒冻水位，再操作系统。任一步崩溃都不能复用旧成功回执。
            save(new Entry(id, version, due, "failed", 0, 0));
            device.cancel();
            long now = device.now();
            if (due == 0) {
                save(current.with("cancelled"));
                if (hadPlan) {
                    emitPlanEvent("cancelled", 0L, 0L);
                }
            } else if (due > now) {
                register(due - LEAD_MS > now ? due - LEAD_MS : now + 1000L, 0);
                if (current.status.equals("armed")) {
                    emitPlanEvent("armed", current.trigger, current.due);
                } else if (current.status.equals("permission")) {
                    emitPlanEvent("permission", 0L, due);
                } else if (enabled()) {
                    emitPlanEvent("failed", 0L, due);
                } else if (hadArmed) {
                    emitPlanEvent("cancelled", 0L, 0L);
                }
            } else if (enabled()) {
                emitPlanEvent("failed", 0L, due);
            } else if (hadArmed) {
                emitPlanEvent("cancelled", 0L, 0L);
            }
            return receipt(id, status(id));
        } catch (IOException | RuntimeException e) {
            return receipt(id, "failed");
        }
    }

    private void register(long at, int attempt) throws IOException {
        if (!enabled()) {
            save(current.with("failed"));
            return;
        }
        if (!device.exact()) {
            save(current.with("permission"));
            return;
        }
        Entry armed = new Entry(current.id, current.version, current.due, "armed", at, attempt);
        try {
            device.arm(armed);
            save(armed);
        } catch (IOException | RuntimeException e) {
            device.cancel(); // AlarmManager 成功但回执落盘失败也不能留下孤立闹钟。
            // 已确认过的计划仍可在下次启动或系统广播时恢复；初次登记失败不能冒充曾经确认。
            save(current.with(e instanceof SecurityException ? "permission" : current.trigger > 0 ? "retry" : "failed"));
        }
    }

    private boolean restorable() {
        return current.status.equals("armed") || current.status.equals("permission") || current.status.equals("retry");
    }

    /** 返回需要即时复核的登记；调用者在锁外交给与真实广播相同的 begin 门禁。 */
    Entry restore(boolean force) throws IOException {
        if (!restorable()) return null;
        String prevStatus = current.status;
        boolean active = enabled();
        if (!active || !device.exact()) {
            device.cancel();
            save(current.with(active ? "permission" : "failed"));
            if (!active && prevStatus.equals("armed")) {
                emitPlanEvent("cancelled", 0L, 0L);
            } else if (active && !device.exact() && !prevStatus.equals("permission")) {
                emitPlanEvent("permission", 0L, current.due);
            }
            return null;
        }
        long now = device.now();
        if (current.due <= now && current.trigger == 0) {
            // 从未登记成功的计划不能因事后授权而产生迟到唤醒。
            save(current.with("failed"));
            return null;
        }
        boolean early = now < current.due - LEAD_MS;
        long at = early ? current.due - LEAD_MS : current.trigger > 0 ? current.trigger : now + 1000L;
        long prevTrigger = current.trigger;
        boolean wasRegistered = device.registered();
        // 时区变化不会改变 UTC 目标。保持有效令牌，避免先撤后建的失效窗口。
        if (!force && prevStatus.equals("armed") && at == prevTrigger && wasRegistered) return null;
        device.cancel();
        // 一次性令牌可能已消费而广播还在路上。使用持久化身份立即交接，不改写触发时间；
        // 即使启动桥先于广播，两条路径也只能有一条通过 begin。迟到只复核，不补投任务。
        if (at <= now) return current;
        register(at, early ? 0 : current.attempt);
        if (current.status.equals("armed")) {
            if (!prevStatus.equals("armed") || prevTrigger != current.trigger || !wasRegistered) {
                emitPlanEvent("restored", current.trigger, current.due);
            }
        } else if (current.status.equals("permission") && !prevStatus.equals("permission")) {
            emitPlanEvent("permission", 0L, current.due);
        } else if (enabled() && !prevStatus.equals("retry")) {
            emitPlanEvent("failed", 0L, current.due);
        }
        return null;
    }

    /** 仅限进程重建，不能将同一进程中尚在执行的脚本当成失败。 */
    Entry recover(boolean force) throws IOException {
        if (current.status.equals("dispatching")) {
            save(current.trigger == 0 ? current.with("failed") : fallback());
        }
        return restore(force);
    }

    private Entry fallback() {
        return new Entry(current.id, current.version, current.due, "armed", current.trigger, current.attempt + 1);
    }

    Entry begin(String id, long version, long due, long trigger, int attempt) throws IOException {
        // 若原进程在交接中途消失，此次广播就是备用闹钟。前一轮的迟到结果不能覆盖这一轮。
        if (current.status.equals("dispatching") && current.trigger > 0
                && fallback().matches(id, version, due, trigger, attempt)) save(fallback());
        if (!restorable() || current.trigger <= 0 || !current.matches(id, version, due, trigger, attempt)) return null;
        if (!enabled() || !device.exact() || device.now() < trigger) {
            restore(false);
            return null;
        }
        // 原一次性令牌已消费。用同一个槽位做限次兜底，不另持电源锁；正常完成立即撤销。
        long next = device.now() + (attempt == 0 ? 30_000L : 120_000L);
        if (attempt >= 2 || next >= due) next = 0;
        save(new Entry(id, version, due, "dispatching", next, attempt));
        if (next > 0) {
            try { device.arm(fallback()); }
            catch (RuntimeException e) { device.cancel(); } // 不让兜底失败阻断当前交接。
        }
        return current;
    }

    void finish(Entry e, boolean success) throws IOException {
        if (!current.status.equals("dispatching") || !current.matches(e.id, e.version, e.due, e.trigger, e.attempt)) return;
        if (success || e.trigger == 0) {
            save(current.with(success ? "fired" : "failed"));
            device.cancel();
        } else {
            save(fallback());
            // 保留原始身份，即使备用广播已在路上也不会因重新定时被拒。
            if (!device.registered()) register(current.trigger, current.attempt);
        }
    }
}
