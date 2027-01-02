package com.deepseekharness.app;

import org.junit.Test;

import static org.junit.Assert.*;

public class TaskCapsuleTest {
    private static final String BLUE = "#58A6FF", AMBER = "#FFB800", RED = "#FF453A", GREEN = "#34C759";

    private static void check(String expected, String color, String actual) {
        assertEquals(expected, actual);
        assertTrue(actual, actual.codePointCount(0, actual.length()) <= 5);
        assertFalse(actual, actual.endsWith("中"));
        assertEquals(actual, color, TaskCapsule.color(actual));
    }

    @Test public void actionsUseShortPhrasesAndIgnoreDetails() {
        check("分析任务", BLUE, TaskCapsule.running("智能体正在分析并执行任务..."));
        check("读取文件", BLUE, TaskCapsule.running("正在读取文件: src/任务失败.js"));
        check("修改文件", BLUE, TaskCapsule.running("正在修改文件: 授权已通过.txt"));
        check("搜索文件", BLUE, TaskCapsule.running("正在搜索文件: 正在执行代码"));
        check("运行命令", BLUE, TaskCapsule.running("正在运行命令: git status"));
        check("运行命令", BLUE, TaskCapsule.running("正在执行命令: git status"));
        check("分析任务", BLUE, TaskCapsule.running("正在执行代码"));
        check("分析任务", BLUE, TaskCapsule.running("正在使用工具 run_code"));
        check("分析画面", BLUE, TaskCapsule.running("正在分析画面"));
        check("规划任务", BLUE, TaskCapsule.running("正在规划任务清单"));
        check("管理目标", BLUE, TaskCapsule.running("正在管理目标"));
        check("浏览网页", BLUE, TaskCapsule.running("正在浏览网页"));
        check("联网搜索", BLUE, TaskCapsule.running("正在联网查资料"));
        check("管理日程", BLUE, TaskCapsule.running("正在管理日程"));
        check("团队任务", BLUE, TaskCapsule.running("正在团队任务"));
        check("创建团队", BLUE, TaskCapsule.running("正在创建团队"));
        check("创建团队", BLUE, TaskCapsule.running("spawn_teammate"));
        check("团队协作", BLUE, TaskCapsule.running("正在团队协作"));
        check("处理子任务", BLUE, TaskCapsule.running("正在处理子任务"));
        check("处理子任务", BLUE, TaskCapsule.running("智能体正在处理子任务..."));
        check("处理子任务", BLUE, TaskCapsule.running("智能体正在调度子任务执行..."));
        check("切换目录", BLUE, TaskCapsule.running("正在切换工作区"));
        check("后台作业", BLUE, TaskCapsule.running("正在管理作业"));
        check("交付文件", BLUE, TaskCapsule.running("正在交付文件"));
        check("人工审阅", BLUE, TaskCapsule.running("正在人工审阅"));
        check("打开预览", BLUE, TaskCapsule.running("正在侧栏打开"));
        check("加载技能", BLUE, TaskCapsule.running("正在加载技能"));
        check("操作屏幕", BLUE, TaskCapsule.running("正在执行屏幕操作"));
        check("调用系统", BLUE, TaskCapsule.running("正在调用手机功能"));
        check("调用系统", BLUE, TaskCapsule.running("正在操作手机"));
        check("深度思考", BLUE, TaskCapsule.running("正在深度思考"));
        check("重新尝试", BLUE, TaskCapsule.running("正在重试"));
        check("调用工具", BLUE, TaskCapsule.running("正在使用工具"));
        check("调用工具", BLUE, TaskCapsule.running("新动作: 任务已完成"));
    }

    @Test public void oldPrefixesAndSeparatorsDoNotExposeArguments() {
        check("读取文件", BLUE, TaskCapsule.running("⚙ 正在读取文件: error.txt"));
        check("修改文件", BLUE, TaskCapsule.running("⚙️ 正在修改文件：任务已完成"));
        check("运行命令", BLUE, TaskCapsule.running("bash git commit -m 失败"));
        check("等待回答", AMBER, TaskCapsule.running("等待选择"));
        check("分析任务", BLUE, TaskCapsule.running(null));
    }

    @Test public void parallelCountsNeverSplitAWordOrNumber() {
        check("并行3项", BLUE, TaskCapsule.running("正在执行 3 项工具"));
        check("并行12项", BLUE, TaskCapsule.running("正在执行 12 项工具"));
        check("并行多项", BLUE, TaskCapsule.running("正在执行 100 项工具"));
    }

    @Test public void approvalsAndToolErrorsAreNotTaskResults() {
        check("授权已通过", BLUE, TaskCapsule.running("安全授权已通过，正在继续执行..."));
        check("授权已拒绝", AMBER, TaskCapsule.running("安全授权已拒绝"));
        check("授权已取消", AMBER, TaskCapsule.running("安全授权已取消"));
        check("审批不可用", AMBER, TaskCapsule.running("安全审批不可用"));
        check("审批未确认", AMBER, TaskCapsule.running("未确认安全审批结果"));
        check("等待授权", AMBER, TaskCapsule.running("等待安全审批"));
        check("等待回答", AMBER, TaskCapsule.running("助手提问"));
        check("单步失败", AMBER, TaskCapsule.running("工具执行失败，正在处理"));
        for (String prompt : new String[]{"等待确认", "等待决策", "安全确认"}) {
            assertEquals(AMBER, TaskCapsule.color(prompt));
        }
    }

    @Test public void onlyResultTitlesDetermineFinalState() {
        check("任务已完成", GREEN, TaskCapsule.result("任务已完成"));
        check("任务已停止", RED, TaskCapsule.result("⚠️ 任务已终止"));
        check("任务已失败", RED, TaskCapsule.result("❌ 模型请求失败"));
        check("长度已超限", AMBER, TaskCapsule.result("📏 达到最大长度"));
        check("任务已挂起", AMBER, TaskCapsule.result("🛡️ 任务已挂起"));
        check("连接已断开", RED, TaskCapsule.result("⚡ 连接异常中断"));
        check("任务已停止", RED, TaskCapsule.result("⚠️ 任务异常中断"));
        check("尚未完成", AMBER, TaskCapsule.result("尚未完成"));
        check("任务结果", BLUE, TaskCapsule.result("其他结果"));
    }
}
