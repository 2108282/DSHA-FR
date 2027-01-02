package com.deepseekharness.app;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 大岛右侧和 AOSP 实时活动的短语。只解析动作名；展开卡片的详情不能决定任务是否结束。 */
final class TaskCapsule {
    private TaskCapsule() {}

    private static final Pattern PARALLEL = Pattern.compile("(?:正在执行|并行)\\s*([1-9][0-9]*)\\s*项(?:工具)?");

    static String running(String text) {
        if (text == null || text.trim().isEmpty()) return "分析任务";
        String action = text.split("[:：]", 2)[0].trim().toLowerCase(Locale.ROOT);
        // 旧版齿轮前缀可能带 Emoji 变体选择符。先剥离前缀，再识别并行数和动作。
        if (action.startsWith("⚙")) action = action.substring(action.startsWith("⚙\uFE0F") ? 2 : 1).trim();
        Matcher parallel = PARALLEL.matcher(action);
        if (parallel.matches()) {
            String count = parallel.group(1);
            return count.length() <= 2 ? "并行" + count + "项" : "并行多项";
        }

        // 老版工具名和命令详情也可能以空格分隔，不把参数当成状态。
        if (action.equals("正在使用工具 run_code")) return "分析任务";
        int space = action.indexOf(' ');
        if (space > 0) action = action.substring(0, space);
        if (action.contains("授权已通过")) return "授权已通过";
        if (action.contains("授权已拒绝")) return "授权已拒绝";
        if (action.contains("授权已取消")) return "授权已取消";
        if (action.contains("审批不可用")) return "审批不可用";
        if (action.contains("未确认安全审批")) return "审批未确认";
        if (action.contains("等待回答") || action.contains("等待选择") || action.contains("助手提问") || action.startsWith("ask_")) return "等待回答";
        if (action.contains("授权") || action.contains("审批") || action.contains("安全确认")
                || action.contains("危险操作") || action.contains("特权执行") || action.contains("请求特权")
                || action.contains("敏感操作")) return "等待授权";
        if (action.contains("工具执行失败") || action.contains("单步失败")) return "单步失败";
        if (action.contains("重试") || action.contains("重新尝试")) return "重新尝试";
        if (action.contains("执行代码") || action.contains("运行代码") || action.equals("run_code")) return "分析任务";
        if (action.contains("修改") || action.contains("编辑") || action.contains("write") || action.contains("edit") || action.contains("patch")) return "修改文件";
        if (action.contains("画面") || action.contains("看图") || action.contains("截图") || action.contains("image") || action.contains("vision")) return "分析画面";
        if (action.contains("读取") || action.contains("查看") || action.contains("read") || action.equals("cat")) return "读取文件";
        if (action.contains("网页") || action.contains("浏览") || action.contains("browser")) return "浏览网页";
        if (action.contains("联网") || action.contains("查资料") || action.startsWith("web_") || action.contains("fetch") || action.contains("http") || action.contains("url")) return "联网搜索";
        if (action.contains("搜索") || action.contains("glob") || action.contains("grep") || action.contains("find")) return "搜索文件";
        if (action.contains("创建团队") || action.contains("spawn_teammate")) return "创建团队";
        if (action.contains("团队协作") || action.contains("队友") || action.contains("teammate")) return "团队协作";
        if (action.contains("团队任务") || action.contains("team_task")) return "团队任务";
        if (action.contains("目标") || action.contains("goal")) return "管理目标";
        if (action.contains("日程") || action.contains("提醒") || action.contains("schedule")) return "管理日程";
        if (action.contains("工作区") || action.contains("目录") || action.contains("worktree")) return "切换目录";
        if (action.contains("作业") || action.contains("job")) return "后台作业";
        if (action.contains("交付") || action.contains("present")) return "交付文件";
        if (action.contains("审阅") || action.contains("review")) return "人工审阅";
        if (action.contains("侧栏") || action.contains("sidebar")) return "打开预览";
        if (action.contains("技能") || action.contains("skill")) return "加载技能";
        if (action.contains("清单") || action.contains("规划") || action.contains("todo")) return "规划任务";
        if (action.contains("子任务") || action.contains("调度") || action.contains("subagent") || action.contains("workflow") || action.contains("ralph")) return "处理子任务";
        if (action.contains("屏幕") || action.contains("tap") || action.contains("swipe") || action.contains("dump") || action.contains("launch")) return "操作屏幕";
        if (action.contains("手机") || action.contains("系统") || action.contains("toast") || action.contains("clip") || action.contains("vibrate")) return "调用系统";
        if (action.contains("命令") || action.contains("bash") || action.contains("shell") || action.contains("exec") || action.contains("terminal")) return "运行命令";
        if (action.contains("思考") || action.contains("think") || action.contains("reason")) return "深度思考";
        if (action.contains("智能体") || action.contains("分析") || action.contains("执行任务") || action.contains("生成回复")) return "分析任务";
        return "调用工具";
    }

    // 只有结果通道可以发任务终态；未知标题不推断为成功。
    static String result(String title) {
        String s = title == null ? "" : title.toLowerCase(Locale.ROOT);
        if (s.contains("未完成")) return "尚未完成";
        if (s.contains("断开") || (s.contains("连接") && s.contains("中断")) || s.contains("interrupted")) return "连接已断开";
        if (s.contains("终止") || s.contains("中断") || s.contains("停止") || s.contains("cancel") || s.contains("abort")) return "任务已停止";
        if (s.contains("失败") || s.contains("错误") || s.contains("error") || s.contains("503") || s.contains("400")) return "任务已失败";
        if (s.contains("最大长度") || s.contains("max-tokens") || s.contains("超限")) return "长度已超限";
        if (s.contains("挂起") || s.contains("blocked")) return "任务已挂起";
        if (s.contains("完成") || s.contains("成功") || s.contains("done")) return "任务已完成";
        return "任务结果";
    }

    static String color(String label) {
        return switch (label == null ? "" : label) {
            case "任务已完成" -> "#34C759";
            case "任务已停止", "任务已失败", "连接已断开" -> "#FF453A";
            case "等待确认", "等待决策", "安全确认", "等待授权", "等待回答", "授权已拒绝", "授权已取消",
                 "审批不可用", "审批未确认", "单步失败", "任务已挂起", "长度已超限", "尚未完成" -> "#FFB800";
            default -> "#58A6FF";
        };
    }
}
