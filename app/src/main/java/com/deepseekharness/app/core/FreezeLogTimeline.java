package com.deepseekharness.app.core;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 只解析仓库已读取的尾段。保留原始偏移，展开、复制和原文模式都不重建日志。 */
public final class FreezeLogTimeline {
    private static final Pattern HEADER = Pattern.compile(
            "(?m)^\\[(\\d{4}-\\d{2}-\\d{2}) (\\d{2}:\\d{2}:\\d{2})\\][ \\t]+\\[([A-Z0-9_-]{1,32})\\][ \\t]*([^\\r\\n]*)");
    private static final Pattern CODE = Pattern.compile("\\|[ \\t]*code=([a-z0-9_-]+)");
    private static final Pattern WORKER = Pattern.compile("进程=([^ ;|]{1,40})(?=[ ;|]|$)");
    private static final Pattern IDLE = Pattern.compile("闲置 (\\d{1,9}) 秒，未满(?:阈值)? (\\d{1,9}) 秒");
    private static final Pattern FROZEN_IDLE = Pattern.compile("\\| idle=([0-9]{1,9})(?= |$)");
    private static final Pattern ALARM_DUE = Pattern.compile("\\| due=([0-9]{10,11})(?= |$)");
    private static final Pattern PLAN_TRIGGER = Pattern.compile("\\| trigger=([0-9]{10,11})(?= |$)");
    private static final DateTimeFormatter LOCAL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter LOCAL_CLOCK = DateTimeFormatter.ofPattern("HH:mm");

    public final String raw;
    public final List<Entry> entries;

    public static final class Entry {
        public final String day;
        public final String title;
        public final String reason;
        private final String key;
        private final int start;
        private int end;

        private Entry(String day, String title, String reason, String key, int start) {
            this.day = day;
            this.title = title;
            this.reason = reason;
            this.key = key;
            this.start = start;
        }
    }

    public FreezeLogTimeline(String text) {
        raw = text;
        ArrayList<Entry> rows = new ArrayList<>();
        Matcher header = HEADER.matcher(text);
        Entry previous = null;
        int repeats = 0;
        while (header.find()) {
            String day = header.group(1), time = header.group(2), action = header.group(3);
            String message = header.group(4);
            Matcher code = CODE.matcher(message);
            String reasonCode = code.find() ? code.group(1) : "";
            String reason = summary(action, message, reasonCode);
            String result = result(action, message);
            String key = action + ":" + result + ":" + reasonCode + ":" + reason;
            int start = header.start();
            if (previous == null && start > 0) {
                // tail -c 可能截在 UTF-8 字符或一条记录中间，不猜测日期或事件。
                Entry prefix = new Entry("", "不完整记录", "日志开头已截断或格式未知", "", 0);
                prefix.end = start;
                rows.add(prefix);
            }
            if (previous != null && day.equals(previous.day) && key.equals(previous.key)) {
                start = previous.start;
                repeats++;
            } else {
                if (previous != null) {
                    previous.end = start;
                    rows.add(previous);
                }
                repeats = 1;
            }
            String title = time + "   " + result + (repeats > 1 ? "  ×" + repeats : "");
            previous = new Entry(day, title, reason, key, start);
        }
        if (previous != null) {
            previous.end = text.length();
            rows.add(previous);
        }
        // 按文件顺序反向展示，不用时钟排序；回拨或切换时区不改变真实先后关系。
        Collections.reverse(rows);
        entries = Collections.unmodifiableList(rows);
    }

    public String details(int position) {
        Entry row = entries.get(position);
        return raw.substring(row.start, row.end);
    }

    private static String result(String action, String message) {
        switch (action) {
            case "CHECK": return message.startsWith("未冻结") ? "未冻结" : "巡检";
            case "FREEZE": return "已冻结";
            case "FREEZE_TEST": return "手动冻结";
            case "WAKE": return "已解冻";
            case "DEAD": return "核心已退出";
            case "START": return "守护启动";
            case "WHITELIST": return "白名单";
            case "BLACKLIST": return "黑名单";
            case "STORAGE": return "共享存储";
            case "PLAN": return "唤醒计划";
            case "ALARM": return "定时唤醒";
            case "ERROR": return "异常";
            default: return action;
        }
    }

    private static String summary(String action, String message, String code) {
        int separator = message.indexOf('|');
        String brief = (separator < 0 ? message : message.substring(0, separator)).trim();
        if (action.equals("CHECK")) {
            switch (code) {
                case "agent": return "智能体仍在处理任务";
                case "job": return "命令仍在运行或正在停止";
                case "interaction": return "正在等待交互";
                case "maintenance": return "会话正在初始化或整理上下文";
                case "permission": return "无法确认精确闹钟权限";
                case "unconfirmed": return "尚未确认手机上的静默唤醒计划已同步";
            }
            brief = brief.replaceFirst("^未冻结[:：] *", "");
            if (brief.contains("工作子进程")) {
                Matcher worker = WORKER.matcher(message);
                return worker.find() ? "工作进程尚未退出：" + worker.group(1) : "工作进程尚未退出";
            }
            Matcher idle = IDLE.matcher(brief);
            if (idle.find()) {
                String screen = brief.contains("息屏") ? "息屏" : brief.contains("亮屏") ? "亮屏" : "";
                if (screen.isEmpty() && code.equals("recent")) {
                    if (idle.group(2).equals("300")) screen = "息屏";
                    if (idle.group(2).equals("1800")) screen = "亮屏";
                }
                return screen + "已闲置 " + duration(idle.group(1)) + "，未满 " + duration(idle.group(2));
            }
            if (brief.startsWith("等待活跃审批")) return "正在等待审批";
            if (brief.startsWith("无法取得有效活动时间戳")) return "无法确认上次活动时间";
        }
        if (action.equals("FREEZE") && code.equals("frozen")) {
            Matcher idle = FROZEN_IDLE.matcher(message);
            if (idle.find()) {
                String screen = brief.startsWith("息屏") ? "息屏时" : brief.startsWith("亮屏") ? "亮屏时" : "";
                return screen + "已闲置 " + duration(idle.group(1));
            }
        }
        if (action.equals("WAKE") && code.equals("wake")) {
            if (message.contains("| source=scheduled")) return "自动化任务即将开始";
            if (message.contains("| source=wake")) return "收到应用或代理的唤醒请求";
        }
        if (action.equals("PLAN")) {
            String times = formatPlanTimes(message);
            switch (code) {
                case "armed":
                    return times.isEmpty() ? "已创建定时唤醒闹钟" : "已创建闹钟 · " + times;
                case "restored":
                    return times.isEmpty() ? "已恢复定时唤醒闹钟" : "已恢复闹钟 · " + times;
                case "cancelled":
                    return "已取消定时唤醒闹钟";
                case "permission":
                    return times.isEmpty() ? "缺少精确闹钟权限，未能创建闹钟" : "缺少精确闹钟权限，未能创建闹钟 · " + times;
                case "failed":
                    return times.isEmpty() ? "未能创建定时唤醒闹钟" : "未能创建定时唤醒闹钟 · " + times;
            }
        }
        if (action.equals("ALARM") && code.equals("scheduled")) {
            Matcher due = ALARM_DUE.matcher(message);
            if (due.find()) {
                Instant at = Instant.ofEpochSecond(Long.parseLong(due.group(1)));
                return "已接管唤醒 · 任务时间 " + LOCAL_TIME.format(at.atZone(ZoneId.systemDefault()));
            }
        }
        if (action.equals("WAKE") && message.contains("唤醒源: [")) {
            int source = message.indexOf("唤醒源: [") + "唤醒源: [".length();
            int end = message.indexOf(']', source);
            if (end > source) return "唤醒来源：" + message.substring(source, end);
        }
        if (action.equals("START") && code.equals("start")) {
            int policy = message.indexOf("| 巡检 ");
            if (policy >= 0) return message.substring(policy + 2).trim();
        }
        return brief.isEmpty() ? "点按查看原文" : brief;
    }

    private static String formatPlanTimes(String message) {
        ZoneId zone = ZoneId.systemDefault();
        Matcher trigger = PLAN_TRIGGER.matcher(message);
        Matcher due = ALARM_DUE.matcher(message);
        ZonedDateTime triggerAt = trigger.find()
                ? Instant.ofEpochSecond(Long.parseLong(trigger.group(1))).atZone(zone) : null;
        ZonedDateTime dueAt = due.find()
                ? Instant.ofEpochSecond(Long.parseLong(due.group(1))).atZone(zone) : null;
        if (triggerAt != null && dueAt != null) {
            String dueText = triggerAt.toLocalDate().equals(dueAt.toLocalDate())
                    ? LOCAL_CLOCK.format(dueAt) : LOCAL_TIME.format(dueAt);
            return "唤醒 " + LOCAL_TIME.format(triggerAt) + " · 任务 " + dueText;
        }
        if (dueAt != null) return "任务 " + LOCAL_TIME.format(dueAt);
        if (triggerAt != null) return "唤醒 " + LOCAL_TIME.format(triggerAt);
        return "";
    }

    private static String duration(String seconds) {
        int value = Integer.parseInt(seconds);
        if (value < 60) return value + " 秒";
        return value / 60 + (value % 60 == 0 ? " 分钟" : " 分 " + value % 60 + " 秒");
    }
}
