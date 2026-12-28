package com.deepseekharness.app.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import com.deepseekharness.app.R;
import com.deepseekharness.app.core.FreezeLogTimeline;
import com.deepseekharness.app.util.ToastHelper;

/** 只为可见记录创建视图；在同一弹窗内切换摘要和可选择的完整原文。 */
final class FreezeLogAdapter extends BaseAdapter {
    private final FreezeLogTimeline log;
    private final int accent;
    private int expanded = -1;

    private FreezeLogAdapter(FreezeLogTimeline log, int accent) {
        this.log = log;
        this.accent = accent;
    }

    /** 横屏、分屏或系统大字挤占正文时，四个操作合并为一行，可横向滚动。 */
    static void fitShortWindow(View root) {
        root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                 int oldL, int oldT, int oldR, int oldB) {
                View body = root.findViewById(R.id.freeze_log_entries);
                if (body.getVisibility() == View.GONE) body = root.findViewById(R.id.freeze_log_scroll);
                float density = root.getResources().getDisplayMetrics().density;
                if (b <= t || body.getHeight() >= 116 * density) return;
                root.removeOnLayoutChangeListener(this);
                int gap = Math.round(6 * density);
                LinearLayout card = (LinearLayout) body.getParent();
                root.setPadding(gap, gap, gap, gap);
                card.setPadding(gap * 2, gap, gap * 2, gap);
                root.findViewById(R.id.freeze_log_hint).setVisibility(View.GONE);
                android.widget.HorizontalScrollView bar = new android.widget.HorizontalScrollView(root.getContext());
                LinearLayout row = new LinearLayout(root.getContext());
                bar.addView(row);
                for (int id : new int[]{R.id.freeze_log_mode, R.id.freeze_log_close,
                        R.id.freeze_log_location, R.id.freeze_log_delete}) {
                    Button button = root.findViewById(id);
                    ViewGroup parent = (ViewGroup) button.getParent();
                    if (parent != card) parent.setVisibility(View.GONE);
                    parent.removeView(button);
                    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    params.setMarginEnd(gap);
                    row.addView(button, params);
                }
                card.addView(bar, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            }
        });
    }

    static void bind(View root, FreezeLogTimeline log, int accent) {
        ListView list = root.findViewById(R.id.freeze_log_entries);
        ScrollView scroll = root.findViewById(R.id.freeze_log_scroll);
        TextView content = root.findViewById(R.id.freeze_log_content);
        TextView hint = root.findViewById(R.id.freeze_log_hint);
        Button mode = root.findViewById(R.id.freeze_log_mode);
        if (log.entries.isEmpty()) {
            // 包含空日志、已删除、整段无法解析的历史格式；不要留下可复制的旧记录。
            list.setAdapter(null);
            list.setOnItemClickListener(null);
            list.setOnItemLongClickListener(null);
            mode.setOnClickListener(null);
            mode.setVisibility(View.GONE);
            hint.setText("显示末尾最多 64 KiB，长按选择原文");
            list.setVisibility(View.GONE);
            scroll.setVisibility(View.VISIBLE);
            content.setText(log.raw);
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
            return;
        }

        FreezeLogAdapter adapter = new FreezeLogAdapter(log, accent);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, row, position, id) -> {
            adapter.expanded = adapter.expanded == position ? -1 : position;
            adapter.notifyDataSetChanged();
            list.setSelectionFromTop(position, Math.max(0, row.getTop() - list.getPaddingTop()));
        });
        list.setOnItemLongClickListener((parent, row, position, id) -> {
            Context context = root.getContext();
            ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("冻结日志", log.details(position)));
                ToastHelper.show(context, "已复制该组原文");
            }
            return true;
        });
        CharSequence summaryHint = hint.getText();
        mode.setOnClickListener(v -> {
            boolean raw = list.getVisibility() == View.VISIBLE;
            list.setVisibility(raw ? View.GONE : View.VISIBLE);
            scroll.setVisibility(raw ? View.VISIBLE : View.GONE);
            mode.setText(raw ? "看摘要" : "看原文");
            hint.setText(raw ? "显示末尾最多 64 KiB，长按选择原文" : summaryHint);
            if (raw) {
                content.setText(log.raw);
                scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
            }
        });
    }

    @Override public int getCount() { return log.entries.size(); }
    @Override public FreezeLogTimeline.Entry getItem(int position) { return log.entries.get(position); }
    @Override public long getItemId(int position) { return position; }

    @Override
    public View getView(int position, View recycled, ViewGroup parent) {
        Row row = recycled instanceof Row ? (Row) recycled : new Row(parent.getContext(), accent);
        FreezeLogTimeline.Entry entry = getItem(position);
        boolean newDay = !entry.day.isEmpty() && (position == 0 || !entry.day.equals(getItem(position - 1).day));
        row.date.setVisibility(newDay ? View.VISIBLE : View.GONE);
        row.date.setText(entry.day);
        boolean open = expanded == position;
        row.setStateDescription(open ? "已展开" : "已收起");
        row.title.setText(entry.title + (open ? "  ▴" : "  ▾"));
        row.reason.setText(entry.reason);
        row.detail.setVisibility(open ? View.VISIBLE : View.GONE);
        row.detail.setText(open ? log.details(position) : null);
        return row;
    }

    private static final class Row extends LinearLayout {
        final TextView date, title, reason, detail;

        Row(Context context, int accent) {
            super(context);
            setOrientation(VERTICAL);
            int gap = Math.round(4 * getResources().getDisplayMetrics().density);
            setPadding(0, gap * 2, 0, gap * 2);
            date = line(14, accent);
            date.setTypeface(Typeface.DEFAULT_BOLD);
            date.setAccessibilityHeading(true);
            date.setPadding(0, gap, 0, gap * 2);
            title = line(14, context.getColor(R.color.text));
            title.setTypeface(Typeface.DEFAULT_BOLD);
            reason = line(14, context.getColor(R.color.text_secondary));
            reason.setPadding(0, gap, 0, 0);
            reason.setMaxLines(3);
            reason.setEllipsize(TextUtils.TruncateAt.END);
            detail = line(12, context.getColor(R.color.text_secondary));
            detail.setPadding(0, gap * 2, 0, 0);
            detail.setTypeface(Typeface.MONOSPACE);
        }

        private TextView line(int size, int color) {
            TextView text = new TextView(getContext());
            text.setTextSize(size);
            text.setTextColor(color);
            text.setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE);
            addView(text, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            return text;
        }
    }
}
