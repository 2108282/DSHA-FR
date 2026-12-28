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

    /** 按真实可用窗口尺寸和系统字号应用留白与底栏布局，绝不隐藏标题行，也不把四钮塞入横向滚动条。 */
    static void applyLayout(View root, FreezeLogDialogLayout.Spec spec) {
        if (root == null || spec == null) return;
        float density = root.getResources().getDisplayMetrics().density;
        int outerPad = Math.round(spec.outerPaddingDp * density);
        int cardPad = Math.round(spec.cardPaddingDp * density);
        int gap = Math.round(spec.sectionGapDp * density);

        root.setPadding(outerPad, outerPad, outerPad, outerPad);
        View card = root.findViewById(R.id.freeze_log_card);
        if (card != null) card.setPadding(cardPad, cardPad, cardPad, cardPad);
        View header = root.findViewById(R.id.freeze_log_header);
        if (header != null) header.setVisibility(View.VISIBLE);
        View hint = root.findViewById(R.id.freeze_log_hint);
        if (hint != null) hint.setVisibility(spec.showHint ? View.VISIBLE : View.GONE);

        setTopMargin(root.findViewById(R.id.freeze_log_entries), gap);
        setTopMargin(root.findViewById(R.id.freeze_log_scroll), gap);
        setTopMargin(root.findViewById(R.id.freeze_log_actions), gap);

        if (spec.singleRowFooter) {
            LinearLayout secondaryRow = root.findViewById(R.id.freeze_log_secondary_actions);
            Button delete = root.findViewById(R.id.freeze_log_delete);
            Button location = root.findViewById(R.id.freeze_log_location);
            Button close = root.findViewById(R.id.freeze_log_close);
            if (secondaryRow != null && close != null) {
                ViewGroup oldParent = (ViewGroup) close.getParent();
                if (oldParent != null && oldParent != secondaryRow) {
                    oldParent.removeView(close);
                }
                LinearLayout.LayoutParams closeParams = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                closeParams.setMarginStart(gap);
                if (close.getParent() != secondaryRow) {
                    secondaryRow.addView(close, closeParams);
                } else {
                    close.setLayoutParams(closeParams);
                }
                if (location != null && location.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                    ((ViewGroup.MarginLayoutParams) location.getLayoutParams()).setMarginStart(gap);
                }
                if (delete != null) delete.setTextSize(13f);
                if (location != null) location.setTextSize(13f);
                close.setTextSize(13f);
            }
        }
    }

    private static void setTopMargin(View view, int topMarginPx) {
        if (view != null && view.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams params = (ViewGroup.MarginLayoutParams) view.getLayoutParams();
            params.topMargin = topMarginPx;
            view.setLayoutParams(params);
        }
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
        mode.setVisibility(View.VISIBLE);
        mode.setText("看原文");
        list.setVisibility(View.VISIBLE);
        scroll.setVisibility(View.GONE);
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
