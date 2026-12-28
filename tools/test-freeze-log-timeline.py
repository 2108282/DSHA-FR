#!/usr/bin/env python3
"""运行纯 Java 日志解析器、窗口尺寸策略与弹窗结构模拟测试；不调用 su、APK 或系统服务。"""
from pathlib import Path
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET

MAIN = Path(__file__).resolve().parents[1] / 'app/src/main'
APP = MAIN / 'java/com/deepseekharness/app'
ANDROID = '{http://schemas.android.com/apk/res/android}'

FIXTURE = r'''
import com.deepseekharness.app.core.FreezeLogTimeline;
import com.deepseekharness.app.ui.FreezeLogDialogLayout;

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

    private static void checkLayoutPolicy() {
        // 1. 复现用户截图设备：1200x2670 竖屏 (density=3.0，扣系统栏约 1200x2430)，仅 1 条日志也不得进入紧凑或塌缩。
        FreezeLogDialogLayout.Spec portrait = FreezeLogDialogLayout.resolve(1200, 2430, 3.0f, 1.0f);
        assert !portrait.compact : "portrait 1200x2430 must stay normal";
        assert portrait.showHint : "portrait must keep hint visible";
        assert !portrait.singleRowFooter : "portrait must keep 2-row footer";
        assert portrait.dialogHeightPx >= 1900 && portrait.dialogHeightPx <= 2430
                : "unexpected portrait height: " + portrait.dialogHeightPx;

        // 2. 竖屏大字号 1.5x：仍保持正常两行底栏与充足高度。
        FreezeLogDialogLayout.Spec portraitLargeFont = FreezeLogDialogLayout.resolve(1200, 2430, 3.0f, 1.5f);
        assert !portraitLargeFont.compact : "portrait 1.5x font should stay normal";
        assert portraitLargeFont.showHint && !portraitLargeFont.singleRowFooter;

        // 3. 常规小屏竖屏 (360x600dp @ 2x)：正常模式。
        FreezeLogDialogLayout.Spec smallPortrait = FreezeLogDialogLayout.resolve(720, 1200, 2.0f, 1.0f);
        assert !smallPortrait.compact && smallPortrait.showHint && !smallPortrait.singleRowFooter;

        // 4. 小屏竖屏 + 特大字号 (360x600dp, fontScale=1.8)：自动切紧凑单行底栏保正文空间。
        FreezeLogDialogLayout.Spec smallHugeFont = FreezeLogDialogLayout.resolve(720, 1200, 2.0f, 1.8f);
        assert smallHugeFont.compact : "small portrait + 1.8x font should switch compact";
        assert !smallHugeFont.showHint && smallHugeFont.singleRowFooter;
        assert smallHugeFont.dialogHeightPx > smallPortrait.dialogHeightPx;
        assert smallHugeFont.dialogHeightPx <= 1200;

        // 5. 横屏 (2670x1200 扣系统栏约 2520x1080 @ 3x -> 840x360dp)：紧凑模式，保留充足正文空间。
        FreezeLogDialogLayout.Spec landscape = FreezeLogDialogLayout.resolve(2520, 1080, 3.0f, 1.0f);
        assert landscape.compact : "landscape 360dp height must use compact mode";
        assert !landscape.showHint && landscape.singleRowFooter;
        assert landscape.dialogHeightPx >= 950 && landscape.dialogHeightPx <= 1080;
        assert landscape.outerPaddingDp == 10 && landscape.cardPaddingDp == 12;

        // 6. 分屏矮窗 (360x380dp @ 3x)：紧凑模式且不超界。
        FreezeLogDialogLayout.Spec split = FreezeLogDialogLayout.resolve(1080, 1140, 3.0f, 1.0f);
        assert split.compact && split.singleRowFooter && split.dialogHeightPx <= 1140;

        // 7. 平板高屏 (800x1200dp @ 2x)：正常模式且限制最大高度不拉得过长。
        FreezeLogDialogLayout.Spec tablet = FreezeLogDialogLayout.resolve(1600, 2400, 2.0f, 1.0f);
        assert !tablet.compact && tablet.dialogHeightPx == 760 * 2;

        // 8. 异常参数保护：0/负值/NaN 不崩溃不负值。
        FreezeLogDialogLayout.Spec zero = FreezeLogDialogLayout.resolve(0, 0, 0f, Float.NaN);
        assert zero.dialogHeightPx == 0;
        FreezeLogDialogLayout.Spec neg = FreezeLogDialogLayout.resolve(-100, -200, -2f, -1f);
        assert neg.dialogHeightPx == 0;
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

        // [PLAN] 唤醒计划日志：创建（同日/跨日精确格式）、恢复、取消、缺权限（有/无 due）与失败（有/无 due）解析及同类折叠
        String planArmed = time + "[PLAN] 已创建定时唤醒闹钟 | code=armed | trigger=1704066900 | due=1704067200\n";
        String planCrossDay = time + "[PLAN] 已创建定时唤醒闹钟 | code=armed | trigger=1704038160 | due=1704038460\n";
        String planRestored = time + "[PLAN] 已恢复定时唤醒闹钟 | code=restored | trigger=1704066900 | due=1704067200\n";
        String planCancelled = time + "[PLAN] 已取消定时唤醒闹钟 | code=cancelled\n";
        String planPerm = time + "[PLAN] 未能创建定时唤醒闹钟：缺少精确闹钟权限 | code=permission | due=1704067200\n";
        String planPermNoDue = time + "[PLAN] 未能创建定时唤醒闹钟：缺少精确闹钟权限 | code=permission\n";
        String planFailed = time + "[PLAN] 未能创建定时唤醒闹钟 | code=failed | due=1704067200\n";
        String planFailedNoDue = time + "[PLAN] 未能创建定时唤醒闹钟 | code=failed\n";
        log = parse(planArmed + planCrossDay + planRestored + planCancelled
                + planPerm + planPerm + planPermNoDue + planFailed + planFailedNoDue);
        assert log.entries.size() == 8 : "expected 8 PLAN entries, got " + log.entries.size();
        assert log.entries.get(0).reason.equals("未能创建定时唤醒闹钟") : log.entries.get(0).reason;
        assert log.entries.get(1).title.endsWith("唤醒计划")
                && log.entries.get(1).reason.equals("未能创建定时唤醒闹钟 · 任务 2024-01-01 08:00") : log.entries.get(1).reason;
        assert log.entries.get(2).reason.equals("缺少精确闹钟权限，未能创建闹钟") : log.entries.get(2).reason;
        assert log.entries.get(3).title.endsWith("唤醒计划  ×2")
                && log.entries.get(3).reason.equals("缺少精确闹钟权限，未能创建闹钟 · 任务 2024-01-01 08:00") : log.entries.get(3).reason;
        assert log.entries.get(4).reason.equals("已取消定时唤醒闹钟") : log.entries.get(4).reason;
        assert log.entries.get(5).reason.equals("已恢复闹钟 · 唤醒 2024-01-01 07:55 · 任务 08:00") : log.entries.get(5).reason;
        assert log.entries.get(6).reason.equals("已创建闹钟 · 唤醒 2023-12-31 23:56 · 任务 2024-01-01 00:01") : log.entries.get(6).reason;
        assert log.entries.get(7).reason.equals("已创建闹钟 · 唤醒 2024-01-01 07:55 · 任务 08:00") : log.entries.get(7).reason;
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
        checkLayoutPolicy();
        System.out.println("PASS 冻结日志：新旧格式、分日、连续合并、截断无损 + 竖屏/横屏/大字/分屏尺寸策略");
    }
}
'''


def extract_method(source, name):
    match = re.search(
        r'(?:(?:private|protected|public)\s+)?(?:static\s+)?[\w.<>?]+\s+'
        + re.escape(name) + r'\s*\([^)]*\)\s*\{',
        source,
    )
    assert match, f'method not found: {name}'
    start = source.index('{', match.start())
    depth, i, state = 0, start, 'code'
    while i < len(source):
        ch = source[i]
        nxt = source[i + 1] if i + 1 < len(source) else ''
        if state == 'code':
            if ch == '"': state = 'string'
            elif ch == "'": state = 'char'
            elif ch == '/' and nxt == '/': state = 'line'
            elif ch == '/' and nxt == '*': state = 'block'; i += 1
            elif ch == '{': depth += 1
            elif ch == '}':
                depth -= 1
                if depth == 0:
                    return source[match.start():i + 1]
        elif state in ('string', 'char'):
            if ch == '\\': i += 1
            elif (state == 'string' and ch == '"') or (state == 'char' and ch == "'"):
                state = 'code'
        elif state == 'line' and ch == '\n': state = 'code'
        elif state == 'block' and ch == '*' and nxt == '/': state = 'code'; i += 1
        i += 1
    raise AssertionError(f'unclosed method: {name}')


def run_layout_dom_simulation(directory):
    """抽取真实 FreezeLogAdapter.applyLayout 与 DshaDialogBuilder.constrainHeight，对真实 dialog_freeze_log.xml 做结构/约束回归（非真实 Android 渲染）。"""
    adapter_src = (APP / 'ui/FreezeLogAdapter.java').read_text(encoding='utf-8')
    builder_src = (APP / 'ui/DshaDialogBuilder.java').read_text(encoding='utf-8')
    apply_layout = extract_method(adapter_src, 'applyLayout')
    set_top_margin = extract_method(adapter_src, 'setTopMargin')
    constrain_height = extract_method(builder_src, 'constrainHeight')

    root_el = ET.parse(MAIN / 'res/layout/dialog_freeze_log.xml').getroot()
    ids = []
    for n in root_el.iter():
        vid = n.get(ANDROID + 'id')
        if vid and vid.startswith('@+id/'):
            name = vid.split('/', 1)[1]
            if name not in ids:
                ids.append(name)

    id_consts = '\n'.join(f'        static final int {name} = {i + 1};' for i, name in enumerate(ids))

    lines = ['    private static View buildFreezeLogXml(Context ctx) {']
    refs, counter = {}, [0]

    def emit(node, parent=None):
        idx = counter[0]
        counter[0] += 1
        ref = f'v{idx}'
        refs[node] = ref
        tag = node.tag.rsplit('}', 1)[-1].rsplit('.', 1)[-1]
        cls = tag if tag in ('FrameLayout', 'ModernCardView', 'LinearLayout', 'ListView', 'ScrollView', 'Button', 'TextView', 'ImageView') else 'View'
        lines.append(f'        {cls} {ref} = new {cls}(ctx);')
        vid = node.get(ANDROID + 'id')
        if vid and vid.startswith('@+id/'):
            lines.append(f'        {ref}.id = R.id.{vid.split("/", 1)[1]};')
        if node.get(ANDROID + 'visibility') == 'gone':
            lines.append(f'        {ref}.setVisibility(View.GONE);')
        if parent is not None:
            w = -1 if node.get(ANDROID + 'layout_width') == 'match_parent' else (-2 if node.get(ANDROID + 'layout_width') == 'wrap_content' else 0)
            h = -1 if node.get(ANDROID + 'layout_height') == 'match_parent' else (-2 if node.get(ANDROID + 'layout_height') == 'wrap_content' else 0)
            wt = node.get(ANDROID + 'layout_weight', '0')
            p_tag = parent.tag.rsplit('}', 1)[-1].rsplit('.', 1)[-1]
            if p_tag in ('LinearLayout', 'ModernCardView'):
                lines.append(f'        {refs[parent]}.addView({ref}, new LinearLayout.LayoutParams({w}, {h}, {wt}f));')
            else:
                lines.append(f'        {refs[parent]}.addView({ref}, new FrameLayout.LayoutParams({w}, {h}));')
        for child in node:
            emit(child, node)

    emit(root_el)
    lines.append('        return v0;')
    lines.append('    }')
    xml_builder = '\n'.join(lines)

    harness = f'''
import java.util.*;
import com.deepseekharness.app.ui.FreezeLogDialogLayout;

public class DialogLayoutSim {{
    static final class R {{
        static final class id {{
{id_consts}
        }}
    }}
    static final class DisplayMetrics {{
        float density = 3.0f;
        int heightPixels = 2670;
    }}
    static final class Resources {{
        final DisplayMetrics dm = new DisplayMetrics();
        DisplayMetrics getDisplayMetrics() {{ return dm; }}
    }}
    static final class Context {{
        final Resources res = new Resources();
        Resources getResources() {{ return res; }}
    }}
    static class View {{
        static final int VISIBLE = 0, GONE = 8;
        int id, visibility = VISIBLE, padL, padT, padR, padB;
        int lastMeasuredHeightSpec;
        ViewGroup parent;
        ViewGroup.LayoutParams lp;
        final Context ctx;
        View(Context ctx) {{ this.ctx = ctx; }}
        Resources getResources() {{ return ctx.getResources(); }}
        void setPadding(int l, int t, int r, int b) {{ padL = l; padT = t; padR = r; padB = b; }}
        void setVisibility(int v) {{ visibility = v; }}
        int getVisibility() {{ return visibility; }}
        ViewGroup getParent() {{ return parent; }}
        ViewGroup.LayoutParams getLayoutParams() {{ return lp; }}
        void setLayoutParams(ViewGroup.LayoutParams p) {{ lp = p; }}
        void setClipChildren(boolean c) {{}}
        void setClipToPadding(boolean c) {{}}
        @SuppressWarnings("unchecked")
        <T extends View> T findViewById(int target) {{ return id == target ? (T) this : null; }}
        protected void onMeasure(int wSpec, int hSpec) {{ lastMeasuredHeightSpec = hSpec; }}
        static final class MeasureSpec {{
            static final int UNSPECIFIED = 0, EXACTLY = 1 << 30, AT_MOST = 2 << 30, MASK = 3 << 30;
            static int makeMeasureSpec(int size, int mode) {{ return (size & ~MASK) | mode; }}
            static int getMode(int spec) {{ return spec & MASK; }}
            static int getSize(int spec) {{ return spec & ~MASK; }}
        }}
    }}
    static class ViewGroup extends View {{
        static class LayoutParams {{
            static final int MATCH_PARENT = -1, WRAP_CONTENT = -2;
            int width, height;
            LayoutParams(int w, int h) {{ width = w; height = h; }}
        }}
        static class MarginLayoutParams extends LayoutParams {{
            int topMargin, marginStart;
            MarginLayoutParams(int w, int h) {{ super(w, h); }}
            void setMarginStart(int m) {{ marginStart = m; }}
        }}
        final List<View> children = new ArrayList<>();
        ViewGroup(Context ctx) {{ super(ctx); }}
        void addView(View v, LayoutParams p) {{ v.lp = p; v.parent = this; children.add(v); }}
        void removeView(View v) {{ children.remove(v); v.parent = null; }}
        @Override @SuppressWarnings("unchecked")
        <T extends View> T findViewById(int target) {{
            if (id == target) return (T) this;
            for (View c : children) {{
                T found = c.findViewById(target);
                if (found != null) return found;
            }}
            return null;
        }}
    }}
    static class FrameLayout extends ViewGroup {{
        static class LayoutParams extends MarginLayoutParams {{
            LayoutParams(int w, int h) {{ super(w, h); }}
        }}
        FrameLayout(Context ctx) {{ super(ctx); }}
    }}
    static class LinearLayout extends ViewGroup {{
        static class LayoutParams extends MarginLayoutParams {{
            float weight;
            LayoutParams(int w, int h, float wt) {{ super(w, h); weight = wt; }}
        }}
        LinearLayout(Context ctx) {{ super(ctx); }}
    }}
    static class ModernCardView extends LinearLayout {{ ModernCardView(Context ctx) {{ super(ctx); }} }}
    static class ListView extends ViewGroup {{ ListView(Context ctx) {{ super(ctx); }} }}
    static class ScrollView extends ViewGroup {{ ScrollView(Context ctx) {{ super(ctx); }} }}
    static class TextView extends View {{
        float textSize;
        TextView(Context ctx) {{ super(ctx); }}
        void setTextSize(float s) {{ textSize = s; }}
    }}
    static class Button extends TextView {{ Button(Context ctx) {{ super(ctx); }} }}
    static class ImageView extends View {{ ImageView(Context ctx) {{ super(ctx); }} }}

    private final Context context = new Context();
    private int preferredHeightPx = 0;

    {apply_layout}
    {set_top_margin}
    {constrain_height}
    {xml_builder}

    public static void main(String[] args) {{
        DialogLayoutSim sim = new DialogLayoutSim();

        // 1. 竖屏 1200x2430 (含单条日志场景)：标题/提示保留，底部两行，constrainHeight 给 EXACTLY 定高 + MATCH_PARENT。
        FreezeLogDialogLayout.Spec portrait = FreezeLogDialogLayout.resolve(1200, 2430, 3.0f, 1.0f);
        View portraitRoot = buildFreezeLogXml(sim.context);
        applyLayout(portraitRoot, portrait);
        LinearLayout pHeader = portraitRoot.findViewById(R.id.freeze_log_header);
        View pTitle = portraitRoot.findViewById(R.id.freeze_log_title);
        View pMode = portraitRoot.findViewById(R.id.freeze_log_mode);
        View pHint = portraitRoot.findViewById(R.id.freeze_log_hint);
        LinearLayout pSec = portraitRoot.findViewById(R.id.freeze_log_secondary_actions);
        LinearLayout pAct = portraitRoot.findViewById(R.id.freeze_log_actions);
        View pClose = portraitRoot.findViewById(R.id.freeze_log_close);
        assert pHeader.getVisibility() == View.VISIBLE;
        assert pTitle.getParent() == pHeader && pMode.getParent() == pHeader;
        assert pHint.getVisibility() == View.VISIBLE;
        assert pSec.children.size() == 2 && pClose.getParent() == pAct;

        sim.preferredHeightPx = portrait.dialogHeightPx;
        View wrapped = sim.constrainHeight(portraitRoot);
        assert portraitRoot.getLayoutParams().height == ViewGroup.LayoutParams.MATCH_PARENT;
        wrapped.onMeasure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2430, View.MeasureSpec.AT_MOST));
        assert View.MeasureSpec.getMode(wrapped.lastMeasuredHeightSpec) == View.MeasureSpec.EXACTLY;
        assert View.MeasureSpec.getSize(wrapped.lastMeasuredHeightSpec) == portrait.dialogHeightPx;
        // 窗口缩窄/软键盘压缩时必须向下钳制，不溢出。
        wrapped.onMeasure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.AT_MOST));
        assert View.MeasureSpec.getMode(wrapped.lastMeasuredHeightSpec) == View.MeasureSpec.EXACTLY;
        assert View.MeasureSpec.getSize(wrapped.lastMeasuredHeightSpec) == 900;

        // 2. 其他未指定定高的弹窗：仍保持 AT_MOST + WRAP_CONTENT，不受影响。
        sim.preferredHeightPx = 0;
        View other = new FrameLayout(sim.context);
        View wrappedOther = sim.constrainHeight(other);
        assert other.getLayoutParams().height == ViewGroup.LayoutParams.WRAP_CONTENT;
        wrappedOther.onMeasure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2430, View.MeasureSpec.AT_MOST));
        assert View.MeasureSpec.getMode(wrappedOther.lastMeasuredHeightSpec) == View.MeasureSpec.AT_MOST;

        // 3. 横屏 2520x1080：紧凑模式绝不隐藏标题行，模式按钮留在标题行，仅底部三钮合并为单行。
        FreezeLogDialogLayout.Spec landscape = FreezeLogDialogLayout.resolve(2520, 1080, 3.0f, 1.0f);
        View landRoot = buildFreezeLogXml(sim.context);
        applyLayout(landRoot, landscape);
        LinearLayout lHeader = landRoot.findViewById(R.id.freeze_log_header);
        View lTitle = landRoot.findViewById(R.id.freeze_log_title);
        View lMode = landRoot.findViewById(R.id.freeze_log_mode);
        View lHint = landRoot.findViewById(R.id.freeze_log_hint);
        LinearLayout lSec = landRoot.findViewById(R.id.freeze_log_secondary_actions);
        View lClose = landRoot.findViewById(R.id.freeze_log_close);
        assert lHeader.getVisibility() == View.VISIBLE : "compact mode must NEVER hide header";
        assert lTitle.getParent() == lHeader && lMode.getParent() == lHeader;
        assert lHint.getVisibility() == View.GONE;
        assert lSec.children.size() == 3 && lClose.getParent() == lSec;
        assert ((LinearLayout.LayoutParams) lClose.getLayoutParams()).weight == 1f;
        System.out.println("PASS 真实 applyLayout + constrainHeight 竖屏定高/横屏紧凑/其他弹窗隔离模拟回归（非真机渲染）");
    }}
}}
'''
    sim_file = Path(directory) / 'DialogLayoutSim.java'
    sim_file.write_text(harness, encoding='utf-8')
    subprocess.run(['javac', '--release', '17', '-encoding', 'UTF-8', '-d', directory,
                    str(APP / 'ui/FreezeLogDialogLayout.java'), str(sim_file)], check=True)
    subprocess.run(['java', '-ea', '-cp', directory, 'DialogLayoutSim'], check=True)


def main():
    with tempfile.TemporaryDirectory(prefix='freeze-log-timeline-') as directory:
        test = Path(directory) / 'CheckFreezeLog.java'
        test.write_text(FIXTURE, encoding='utf-8')
        subprocess.run(['javac', '--release', '17', '-encoding', 'UTF-8', '-d', directory,
                        str(APP / 'core/FreezeLogTimeline.java'),
                        str(APP / 'ui/FreezeLogDialogLayout.java'),
                        str(test)], check=True)
        subprocess.run(['java', '-Duser.timezone=Asia/Shanghai', '-ea', '-cp', directory, 'CheckFreezeLog'], check=True)
        run_layout_dom_simulation(directory)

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
    fragment = (APP / 'ui/ConfigFragment.java').read_text()
    assert 'FreezeLogAdapter.applyLayout(root, layoutSpec)' in fragment
    assert 'fitShortWindow' not in fragment and 'fitShortWindow' not in adapter
    assert 'HorizontalScrollView' not in adapter and 'body.getHeight()' not in adapter
    assert 'setOnItemLongClickListener' in adapter and 'log.details(position)' in adapter
    assert 'setOnItemClickListener' in adapter and 'setStateDescription(' in adapter
    assert 'content.setText(log.raw)' in adapter and 'list.setAdapter(null)' in adapter
    print('PASS 摘要/原文、删除清理、长按复制及自适应弹窗契约验证完成（隔离验证，非真机）')


if __name__ == '__main__':
    main()
