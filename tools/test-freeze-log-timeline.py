#!/usr/bin/env python3
"""运行真实纯 Java 日志解析器和 XML/交互契约检查；不调用 su、APK 或系统服务。"""
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET

MAIN = Path(__file__).resolve().parents[1] / 'app/src/main'
APP = MAIN / 'java/com/deepseekharness/app'
ANDROID = '{http://schemas.android.com/apk/res/android}'

FIXTURE = r'''
import com.deepseekharness.app.core.FreezeLogTimeline;

public class CheckFreezeLog {
    private static FreezeLogTimeline parse(String input) {
        FreezeLogTimeline log = new FreezeLogTimeline(input);
        assert input.equals(log.raw);
        if (!log.entries.isEmpty()) {
            StringBuilder reconstructed = new StringBuilder();
            for (int i = log.entries.size() - 1; i >= 0; i--) reconstructed.append(log.details(i));
            assert input.contentEquals(reconstructed) : "record lost";
        }
        return log;
    }

    public static void main(String[] args) {
        String first = "[2026-12-26 23:55:00] [CHECK] 未冻结: 等待活跃审批 | 审批ID: 1\r\n";
        String second = "[2026-12-26 23:56:00] [CHECK] 未冻结: 等待活跃审批 | 审批ID: 2\r\n";
        String nextDay = first.replace("26 23:55:00", "27 00:00:00");
        String fragment = "\uFFFD.../" + "长路径/".repeat(1800) + "\r\n";
        FreezeLogTimeline log = parse(fragment + first + second + nextDay);
        assert log.entries.size() == 3;
        assert log.entries.get(0).day.equals("2026-12-27");
        assert !log.entries.get(0).title.contains("×");
        assert log.entries.get(1).title.equals("23:56:00   未冻结  ×2");
        assert log.entries.get(1).reason.equals("正在等待审批");
        assert log.details(1).equals(first + second);
        assert log.details(2).equals(fragment);
        String time = "[2026-12-27 00:03:00] ";
        String worker = time + "[CHECK] 未冻结: 存在非白名单且非僵尸的工作子进程 | 数量: 1 | PID=212 状态=S 进程=agy 可执行文件=agy\n";
        String idle = time + "[CHECK] 未冻结：闲置 240 秒，未满 300 秒 | code=recent | PID=31\n";
        String legacy = time + "[CHECK] 未冻结: 亮屏 闲置 90 秒，未满阈值 1800 秒 | 文件: /root/...\n";
        String wake = time + "[WAKE] 主进程已原地解冻恢复 (PID: 3) | 唤醒源: [快捷抽屉]\n";
        log = parse(worker + worker.replace("agy", "python") + legacy + idle + wake);
        assert log.entries.size() == 5;
        assert log.entries.get(0).reason.equals("唤醒来源：快捷抽屉");
        assert log.entries.get(1).reason.equals("息屏已闲置 4 分钟，未满 5 分钟");
        assert log.entries.get(2).reason.equals("亮屏已闲置 1 分 30 秒，未满 30 分钟");
        assert log.entries.get(4).reason.endsWith("agy");
        String event = time + "[CHECK] 未冻结：任务仍在运行或等待交互 | code=agent | PID=81\n";
        String other = time + "[ALARM] 已接管定时唤醒 | code=scheduled\n";
        log = parse(event + event.replace("agent", "job") + other + event + other);
        assert log.entries.size() == 5 : "events must not merge across actions";
        assert log.entries.get(0).title.endsWith("定时唤醒");
        assert log.entries.get(3).reason.contains("命令");
        assert log.entries.get(4).reason.contains("智能体");
        String frozen = time + "[FREEZE] 息屏闲置，核心已冻结 | code=frozen | idle=362 | PID=33\n";
        String resume = time + "[WAKE] 核心已解冻 | code=wake | PID=33 | source=scheduled\n";
        String alarm = time + "[ALARM] 已接管定时唤醒 | code=scheduled | due=1704067200\n";
        log = parse(frozen + resume + alarm + resume.replace("scheduled", "wake"));
        assert log.entries.get(0).reason.contains("应用或代理");
        assert log.entries.get(1).reason.contains("2024-01-01 08:00");
        assert log.entries.get(2).reason.contains("自动化任务");
        assert log.entries.get(3).reason.contains("息屏时已闲置 6 分 2 秒");
        log = parse(time + "[START] 闲置冻结守护已拉起 (检测周期: 10分钟, 闲置阈值: 30分钟)\n"
                + time + "[FREEZE] 闲置检测: 会话已闲置 1801 秒 (满30分钟)，满足冻结条件\n");
        assert !log.entries.get(0).reason.contains("亮屏") && !log.entries.get(1).reason.contains("息屏");
        assert log.entries.get(0).reason.contains("1801 秒");
        log = parse(frozen.replace("息屏", "") + time + "[START] 守护启动 | code=start | 巡检 20 分钟，统一 40 分钟\n");
        assert log.entries.get(0).reason.equals("巡检 20 分钟，统一 40 分钟");
        assert log.entries.get(1).reason.equals("已闲置 6 分 2 秒");
        log = parse((time + "[CHECK] 未冻结：等待审批 | code=approval\n").repeat(900));
        assert log.entries.size() == 1 && log.entries.get(0).title.endsWith("×900");
        log = parse(time + "[FUTURE] 原因 | code=future\n多行详情\n" + time + "[CHECK] 未冻结：闲置 999999999999999 秒，未满 300 秒");
        assert log.entries.get(1).title.contains("FUTURE") && log.details(1).contains("多行详情");
        for (String raw : new String[]{"", "日志已删除", "无法解析\n".repeat(100), "x".repeat(65536)}) {
            assert parse(raw).entries.isEmpty();
        }
        System.out.println("PASS 冻结日志：新旧格式、分日、连续合并、状态区分、截断/长路径及原文无损");
    }
}
'''


def main():
    with tempfile.TemporaryDirectory(prefix='freeze-log-timeline-') as directory:
        test = Path(directory) / 'CheckFreezeLog.java'
        test.write_text(FIXTURE, encoding='utf-8')
        subprocess.run(['javac', '--release', '17', '-encoding', 'UTF-8', '-d', directory,
                        str(APP / 'core/FreezeLogTimeline.java'), str(test)], check=True)
        subprocess.run(['java', '-Duser.timezone=Asia/Shanghai', '-ea', '-cp', directory, 'CheckFreezeLog'], check=True)

    layout = ET.parse(MAIN / 'res/layout/dialog_freeze_log.xml')
    nodes = {n.get(ANDROID + 'id'): n for n in layout.iter()}
    for key in ('entries', 'scroll'):
        assert nodes['@+id/freeze_log_' + key].get(ANDROID + 'layout_weight') == '1'
    assert nodes['@+id/freeze_log_content'].get(ANDROID + 'textIsSelectable') == 'true'
    for key in ('mode', 'location', 'delete', 'close'):
        button = nodes['@+id/freeze_log_' + key]
        assert button.get(ANDROID + 'layout_height') == 'wrap_content'
        assert button.get(ANDROID + 'minHeight') == '48dp'
    adapter = (APP / 'ui/FreezeLogAdapter.java').read_text()
    assert 'FreezeLogAdapter.fitShortWindow(root)' in (APP / 'ui/ConfigFragment.java').read_text()
    assert 'body.getHeight()' in adapter and 'HorizontalScrollView' in adapter and 'row.addView(button, params)' in adapter
    assert 'setOnItemLongClickListener' in adapter and 'log.details(position)' in adapter
    assert 'setOnItemClickListener' in adapter and 'setStateDescription(' in adapter
    assert 'content.setText(log.raw)' in adapter and 'list.setAdapter(null)' in adapter
    print('PASS 摘要/原文、删除清理、长按复制及字号自适应静态契约（非渲染）')


if __name__ == '__main__':
    main()
