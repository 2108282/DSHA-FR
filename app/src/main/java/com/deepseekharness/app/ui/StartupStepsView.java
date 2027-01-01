package com.deepseekharness.app.ui;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Animatable;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.transition.AutoTransition;
import android.transition.TransitionManager;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.deepseekharness.app.R;
import com.deepseekharness.app.util.StartupTrace;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 启动步骤清单渲染器（方案 A）：复用 ModernCardView 透明背景、日夜自适应；
 * 正常项右侧显示「耗时 + 绿勾」；异常项默认收起、无红底，右侧以柔色胶囊 + 小箭头取代 ✓，
 * 点击该行平滑展开/收起详情（无切换栏、无原始日志）。
 */
final class StartupStepsView {
    private static final long TICK_INTERVAL_MS = 100L;
    private static final int EXPECTED_STEP_COUNT = 11;

    private static final String VISUAL_RUNNING = "running";
    private static final String VISUAL_STOPPED = "stopped";
    private static final String VISUAL_OK = "ok";
    private static final String VISUAL_WARN = "warn";
    private static final String VISUAL_ERR = "err";

    private final Context context;
    private final LayoutInflater inflater;
    private final View statusDot;
    private final TextView titleView;
    private final TextView elapsedView;
    private final ProgressBar progressBar;
    private final ScrollView scrollView;
    private final TextView emptyView;
    private final LinearLayout container;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Map<String, RowHolder> rows = new LinkedHashMap<>();
    private final float slideDistancePx;

    private ObjectAnimator dotPulseAnimator;
    private long renderedGeneration = -1L;
    private long baseElapsedMs = 0L;
    private long baseClockMs = 0L;
    private boolean active = false;
    private boolean running = false;
    private boolean destroyed = false;
    private boolean lastProgressOk = false;
    private int lastDotState = -1;

    private static final class RowHolder {
        final View root;
        final TextView label;
        final TextView time;
        final ProgressBar spinner;
        final ImageView icon;
        final TextView issuePill;
        final ImageView chevron;
        final LinearLayout issuesBox;
        String visualState = "";
        String labelKey = "";
        String pillKey = "";
        String issuesSignature = "";
        long startMs = 0L;
        boolean expanded = false;
        boolean hasExpandableIssues = false;
        boolean isWarnOnly = false;

        RowHolder(View root) {
            this.root = root;
            this.label = root.findViewById(R.id.step_label);
            this.time = root.findViewById(R.id.step_time);
            this.spinner = root.findViewById(R.id.step_spinner);
            this.icon = root.findViewById(R.id.step_icon);
            this.issuePill = root.findViewById(R.id.step_issue_pill);
            this.chevron = root.findViewById(R.id.step_chevron);
            this.issuesBox = root.findViewById(R.id.step_issues);
        }
    }

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (destroyed || !active || !running) return;
            long nowElapsed = baseElapsedMs + Math.max(0L, SystemClock.elapsedRealtime() - baseClockMs);
            elapsedView.setText(StartupTrace.formatDuration(nowElapsed));
            for (RowHolder holder : rows.values()) {
                if (VISUAL_RUNNING.equals(holder.visualState)) {
                    holder.time.setText(StartupTrace.formatDuration(Math.max(0L, nowElapsed - holder.startMs)));
                }
            }
            handler.postDelayed(this, TICK_INTERVAL_MS);
        }
    };

    StartupStepsView(View root) {
        this.context = root.getContext();
        this.inflater = LayoutInflater.from(context);
        this.statusDot = root.findViewById(R.id.launch_steps_dot);
        this.titleView = root.findViewById(R.id.launch_steps_title);
        this.elapsedView = root.findViewById(R.id.launch_steps_elapsed);
        this.progressBar = root.findViewById(R.id.launch_steps_progress);
        this.scrollView = root.findViewById(R.id.launch_steps_scroll);
        this.emptyView = root.findViewById(R.id.launch_steps_empty);
        this.container = root.findViewById(R.id.launch_steps_container);
        this.slideDistancePx = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, 8f, context.getResources().getDisplayMetrics());
    }

    void start() {
        if (destroyed) return;
        active = true;
        syncAnimations();
    }

    void stop() {
        active = false;
        handler.removeCallbacks(ticker);
        updateDotPulse(false);
    }

    void destroy() {
        destroyed = true;
        stop();
        if (dotPulseAnimator != null) {
            dotPulseAnimator.cancel();
            dotPulseAnimator = null;
        }
        rows.clear();
        container.removeAllViews();
    }

    void render(List<StartupTrace.StepItem> steps, long elapsedMs, long generation,
                boolean isRunning, int issueStepCount) {
        if (destroyed) return;

        if (generation != renderedGeneration) {
            renderedGeneration = generation;
            resetRows();
        }

        this.running = isRunning;
        this.baseElapsedMs = Math.max(0L, elapsedMs);
        this.baseClockMs = SystemClock.elapsedRealtime();

        if (steps == null || steps.isEmpty()) {
            emptyView.setVisibility(View.VISIBLE);
            setDotState(0, R.drawable.dot_inactive);
            titleView.setText("启动进度");
            elapsedView.setText("0.0s");
            setProgress(0, false);
            syncAnimations();
            return;
        }

        emptyView.setVisibility(View.GONE);
        boolean addedRow = false;
        int completedCount = 0;
        int stoppedCount = 0;

        for (StartupTrace.StepItem step : steps) {
            if ("cancelled".equals(step.status) || ("running".equals(step.status) && !isRunning)) {
                stoppedCount++;
            } else if (!"running".equals(step.status)) {
                completedCount++;
            }
            RowHolder holder = rows.get(step.id);
            boolean isNew = holder == null;
            if (isNew) {
                View rowView = inflater.inflate(R.layout.item_startup_step, container, false);
                holder = new RowHolder(rowView);
                rows.put(step.id, holder);
                container.addView(rowView);
                rowView.setAlpha(0f);
                rowView.setTranslationY(slideDistancePx);
                rowView.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(260L)
                        .setInterpolator(new DecelerateInterpolator())
                        .start();
                addedRow = true;
            }
            bindRow(holder, step, isNew);
        }

        elapsedView.setText(StartupTrace.formatDuration(baseElapsedMs));
        if (isRunning) {
            setDotState(1, R.drawable.dot_warn);
            titleView.setText("正在启动 DSH…");
            int pct = Math.min(96, Math.max(4, Math.round((completedCount * 100f) / EXPECTED_STEP_COUNT)));
            setProgress(pct, false);
        } else if (issueStepCount > 0) {
            setDotState(2, R.drawable.dot_warn);
            titleView.setText("启动完成（" + issueStepCount + " 项异常）");
            setProgress(100, false);
        } else if (stoppedCount > 0 || completedCount < steps.size()) {
            setDotState(0, R.drawable.dot_inactive);
            titleView.setText("启动已中断");
            int pct = Math.min(96, Math.max(4, Math.round((completedCount * 100f) / EXPECTED_STEP_COUNT)));
            setProgress(pct, false);
        } else {
            setDotState(3, R.drawable.dot_active);
            titleView.setText("DSH 已就绪");
            setProgress(100, true);
        }

        if (addedRow) {
            scrollView.post(() -> {
                if (!destroyed) scrollView.fullScroll(View.FOCUS_DOWN);
            });
        }
        syncAnimations();
    }

    private void bindRow(RowHolder holder, StartupTrace.StepItem step, boolean isNew) {
        holder.startMs = step.startMs;

        int errCount = 0;
        int warnCount = 0;
        for (StartupTrace.IssueItem issue : step.issues) {
            if ("warn".equals(issue.level)) warnCount++;
            else errCount++;
        }

        boolean isCancelledStep = "cancelled".equals(step.status) || ("running".equals(step.status) && !running);
        boolean isRunningStep = "running".equals(step.status) && running;
        boolean isErr = !isCancelledStep && ("fail".equals(step.status) || errCount > 0);
        boolean isWarnOnly = !isCancelledStep && !isErr && warnCount > 0;
        String visualState;
        if (isRunningStep) {
            visualState = VISUAL_RUNNING;
        } else if (isCancelledStep) {
            visualState = VISUAL_STOPPED;
        } else if (isErr) {
            visualState = VISUAL_ERR;
        } else if (isWarnOnly) {
            visualState = VISUAL_WARN;
        } else {
            visualState = VISUAL_OK;
        }

        holder.isWarnOnly = isWarnOnly;
        holder.hasExpandableIssues = !step.issues.isEmpty();

        String newLabelKey = step.label + "\n" + step.detail + "\n" + visualState;
        if (!newLabelKey.equals(holder.labelKey)) {
            holder.labelKey = newLabelKey;
            holder.label.setText(formatLabel(step));
            boolean bold = VISUAL_RUNNING.equals(visualState)
                    || VISUAL_ERR.equals(visualState)
                    || VISUAL_WARN.equals(visualState);
            holder.label.setTypeface(null, bold ? Typeface.BOLD : Typeface.NORMAL);
        }

        if (VISUAL_RUNNING.equals(visualState)) {
            long live = Math.max(0L, baseElapsedMs - step.startMs);
            holder.time.setText(StartupTrace.formatDuration(live));
            holder.time.setTextColor(ContextCompat.getColor(context, R.color.text_muted));
            holder.time.setTypeface(null, Typeface.NORMAL);
        } else if (VISUAL_STOPPED.equals(visualState)) {
            long stoppedDuration = step.durationMs >= 0L ? step.durationMs
                    : Math.max(0L, baseElapsedMs - step.startMs);
            holder.time.setText(StartupTrace.formatDuration(stoppedDuration));
            holder.time.setTextColor(ContextCompat.getColor(context, R.color.text_muted));
            holder.time.setTypeface(null, Typeface.NORMAL);
        } else {
            holder.time.setText(StartupTrace.formatDuration(Math.max(0L, step.durationMs)));
            if (VISUAL_ERR.equals(visualState)) {
                holder.time.setTextColor(ContextCompat.getColor(context, R.color.err));
                holder.time.setTypeface(null, Typeface.BOLD);
            } else if (VISUAL_WARN.equals(visualState)) {
                holder.time.setTextColor(ContextCompat.getColor(context, R.color.warn));
                holder.time.setTypeface(null, Typeface.BOLD);
            } else {
                holder.time.setTextColor(ContextCompat.getColor(context, R.color.text_muted));
                holder.time.setTypeface(null, Typeface.NORMAL);
            }
        }

        // Prepare expandable issue box content silently (stays collapsed by default).
        if (holder.hasExpandableIssues) {
            String sig = buildIssuesSignature(step.issues);
            if (!sig.equals(holder.issuesSignature)) {
                holder.issuesSignature = sig;
                populateIssues(holder.issuesBox, step.issues);
                holder.issuesBox.setBackgroundResource(
                        isWarnOnly ? R.drawable.bg_startup_issue_box_warn : R.drawable.bg_startup_issue_box);
            }
            holder.root.setClickable(true);
            holder.root.setFocusable(true);
            holder.root.setOnClickListener(v -> toggleExpanded(holder));
        } else {
            holder.expanded = false;
            holder.issuesSignature = "";
            holder.issuesBox.removeAllViews();
            holder.issuesBox.setVisibility(View.GONE);
            holder.root.setOnClickListener(null);
            holder.root.setClickable(false);
            holder.root.setFocusable(false);
        }

        boolean stateChanged = !visualState.equals(holder.visualState);
        if (stateChanged) {
            holder.visualState = visualState;
            applyTrailingVisuals(holder, visualState, errCount, warnCount, !isNew);
        } else if (VISUAL_ERR.equals(visualState) || VISUAL_WARN.equals(visualState)) {
            String pillText = buildPillText(visualState, errCount, warnCount);
            String newPillKey = pillText + "|" + holder.hasExpandableIssues;
            if (!newPillKey.equals(holder.pillKey)) {
                holder.pillKey = newPillKey;
                holder.issuePill.setText(pillText);
                holder.chevron.setVisibility(holder.hasExpandableIssues ? View.VISIBLE : View.GONE);
            }
        }

        applyRowBackground(holder);
        syncExpandedState(holder);
    }

    private void applyTrailingVisuals(RowHolder holder, String visualState,
                                      int errCount, int warnCount, boolean animateSwap) {
        if (VISUAL_RUNNING.equals(visualState)) {
            holder.spinner.setVisibility(View.VISIBLE);
            holder.icon.setVisibility(View.GONE);
            holder.issuePill.setVisibility(View.GONE);
            holder.chevron.setVisibility(View.GONE);
            holder.pillKey = "";
            return;
        }

        holder.spinner.setVisibility(View.GONE);
        if (VISUAL_STOPPED.equals(visualState)) {
            holder.icon.setVisibility(View.GONE);
            holder.chevron.setVisibility(View.GONE);
            holder.pillKey = "stopped";
            holder.issuePill.setText("已中断");
            holder.issuePill.setTextColor(ContextCompat.getColor(context, R.color.text_muted));
            holder.issuePill.setBackgroundResource(R.drawable.bg_startup_pill_muted);
            holder.issuePill.setVisibility(View.VISIBLE);
            return;
        }
        if (VISUAL_OK.equals(visualState)) {
            holder.issuePill.setVisibility(View.GONE);
            holder.chevron.setVisibility(View.GONE);
            holder.pillKey = "";
            holder.icon.setVisibility(View.VISIBLE);
            if (animateSwap) {
                holder.icon.setImageResource(R.drawable.avd_startup_check);
                Drawable d = holder.icon.getDrawable();
                if (d instanceof Animatable) {
                    ((Animatable) d).start();
                }
            } else {
                holder.icon.setImageResource(R.drawable.ic_startup_check);
            }
            return;
        }

        // Anomaly state (err or warn-only): soft pill + rotating chevron instead of checkmark.
        holder.icon.setVisibility(View.GONE);
        boolean isWarn = VISUAL_WARN.equals(visualState);
        String pillText = buildPillText(visualState, errCount, warnCount);
        holder.pillKey = pillText + "|" + holder.hasExpandableIssues;
        holder.issuePill.setText(pillText);
        holder.issuePill.setTextColor(ContextCompat.getColor(context, isWarn ? R.color.warn : R.color.err));
        holder.issuePill.setBackgroundResource(
                isWarn ? R.drawable.bg_startup_pill_warn : R.drawable.bg_startup_pill_err);
        holder.issuePill.setVisibility(View.VISIBLE);
        holder.chevron.setVisibility(holder.hasExpandableIssues ? View.VISIBLE : View.GONE);
        if (animateSwap) {
            popView(holder.issuePill);
        }
    }

    private void toggleExpanded(RowHolder holder) {
        if (destroyed || !holder.hasExpandableIssues) return;
        holder.expanded = !holder.expanded;
        AutoTransition transition = new AutoTransition();
        transition.setDuration(240L);
        TransitionManager.beginDelayedTransition(container, transition);
        applyRowBackground(holder);
        syncExpandedState(holder);
        if (holder.expanded) {
            scrollView.post(() -> {
                if (!destroyed) {
                    int bottom = holder.root.getBottom() + container.getPaddingBottom();
                    int visibleBottom = scrollView.getScrollY() + scrollView.getHeight();
                    if (bottom > visibleBottom) {
                        scrollView.smoothScrollTo(0, Math.max(0, bottom - scrollView.getHeight() + dp(12)));
                    }
                }
            });
        }
    }

    private void applyRowBackground(RowHolder holder) {
        if (VISUAL_RUNNING.equals(holder.visualState)) {
            holder.root.setBackgroundResource(R.drawable.bg_startup_step_running);
        } else if (holder.expanded && holder.hasExpandableIssues) {
            holder.root.setBackgroundResource(
                    holder.isWarnOnly ? R.drawable.bg_startup_step_warn : R.drawable.bg_startup_step_err);
        } else {
            holder.root.setBackground(null);
        }
    }

    private void syncExpandedState(RowHolder holder) {
        boolean showBox = holder.expanded && holder.hasExpandableIssues;
        holder.issuesBox.setVisibility(showBox ? View.VISIBLE : View.GONE);
        if (holder.hasExpandableIssues) {
            float targetRotation = showBox ? 90f : 0f;
            if (Math.abs(holder.chevron.getRotation() - targetRotation) > 0.5f) {
                holder.chevron.animate().cancel();
                holder.chevron.animate()
                        .rotation(targetRotation)
                        .setDuration(220L)
                        .setInterpolator(new DecelerateInterpolator())
                        .start();
            }
            int tintColor = ContextCompat.getColor(
                    context,
                    showBox ? (holder.isWarnOnly ? R.color.warn : R.color.err) : R.color.text_muted);
            holder.chevron.setImageTintList(ColorStateList.valueOf(tintColor));
        }
    }

    private static String buildPillText(String visualState, int errCount, int warnCount) {
        int total = errCount + warnCount;
        if (total > 0) {
            return total + " 异常";
        }
        return "异常";
    }

    private void popView(View view) {
        view.animate().cancel();
        view.setScaleX(0.68f);
        view.setScaleY(0.68f);
        view.setAlpha(0.25f);
        view.animate()
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(240L)
                .setInterpolator(new OvershootInterpolator(1.25f))
                .start();
    }

    private CharSequence formatLabel(StartupTrace.StepItem step) {
        if (step.detail == null || step.detail.isEmpty()) {
            return step.label;
        }
        SpannableStringBuilder sb = new SpannableStringBuilder(step.label);
        int start = sb.length();
        sb.append(" · ").append(step.detail);
        sb.setSpan(new ForegroundColorSpan(ContextCompat.getColor(context, R.color.text_muted)),
                start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new RelativeSizeSpan(0.88f),
                start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sb;
    }

    private void populateIssues(LinearLayout box, List<StartupTrace.IssueItem> issues) {
        box.removeAllViews();
        int primaryText = ContextCompat.getColor(context, R.color.text);
        int secText = ContextCompat.getColor(context, R.color.text_secondary);
        int errColor = ContextCompat.getColor(context, R.color.err);
        int warnColor = ContextCompat.getColor(context, R.color.warn);
        int lineSoft = ContextCompat.getColor(context, R.color.line_soft);
        int padH = dp(5);
        int padV = dp(1);

        for (int i = 0; i < issues.size(); i++) {
            StartupTrace.IssueItem item = issues.get(i);
            if (i > 0) {
                View divider = new View(context);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
                dlp.topMargin = dp(5);
                dlp.bottomMargin = dp(5);
                divider.setLayoutParams(dlp);
                divider.setBackgroundColor(lineSoft);
                box.addView(divider);
            }

            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            boolean isWarn = "warn".equals(item.level);
            TextView tag = new TextView(context);
            tag.setText(isWarn ? "警告" : "失败");
            tag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            tag.setTypeface(null, Typeface.BOLD);
            tag.setTextColor(isWarn ? warnColor : errColor);
            tag.setBackgroundResource(isWarn ? R.drawable.bg_startup_tag_warn : R.drawable.bg_startup_tag_err);
            tag.setPadding(padH, padV, padH, padV);
            tag.setIncludeFontPadding(false);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = dp(1);
            tlp.setMarginEnd(dp(6));
            tag.setLayoutParams(tlp);

            TextView text = new TextView(context);
            text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f);
            text.setLineSpacing(0f, 1.32f);
            text.setTextColor(secText);
            LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            text.setLayoutParams(xlp);
            SpannableStringBuilder sb = new SpannableStringBuilder();
            if (item.plugin != null && !item.plugin.isEmpty()) {
                sb.append(item.plugin);
                sb.setSpan(new ForegroundColorSpan(primaryText), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new StyleSpan(Typeface.BOLD), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.append("：");
            }
            sb.append(item.detail);
            text.setText(sb);

            row.addView(tag);
            row.addView(text);
            box.addView(row);
        }
    }

    private void setDotState(int state, int drawableRes) {
        if (state == lastDotState) return;
        lastDotState = state;
        statusDot.setBackgroundResource(drawableRes);
    }

    private void setProgress(int value, boolean okStyle) {
        int clamped = Math.max(0, Math.min(100, value));
        boolean swapped = okStyle != lastProgressOk;
        if (swapped) {
            lastProgressOk = okStyle;
            Drawable next = ContextCompat.getDrawable(
                    context, okStyle ? R.drawable.bg_startup_progress_ok : R.drawable.bg_startup_progress);
            if (next != null) {
                next.setLevel(clamped * 100);
                progressBar.setProgressDrawable(next);
            }
        }
        if (clamped == 0 || swapped) {
            progressBar.setProgress(clamped, false);
            return;
        }
        progressBar.setProgress(clamped, true);
    }

    private void resetRows() {
        handler.removeCallbacks(ticker);
        for (RowHolder holder : rows.values()) {
            holder.root.animate().cancel();
            holder.icon.animate().cancel();
            holder.issuePill.animate().cancel();
            holder.chevron.animate().cancel();
        }
        rows.clear();
        container.removeAllViews();
    }

    private void syncAnimations() {
        handler.removeCallbacks(ticker);
        if (active && running) {
            handler.postDelayed(ticker, TICK_INTERVAL_MS);
            updateDotPulse(true);
        } else {
            updateDotPulse(false);
        }
    }

    private void updateDotPulse(boolean pulse) {
        if (pulse) {
            if (dotPulseAnimator == null) {
                dotPulseAnimator = ObjectAnimator.ofFloat(statusDot, "alpha", 1f, 0.35f);
                dotPulseAnimator.setDuration(550L);
                dotPulseAnimator.setRepeatMode(ValueAnimator.REVERSE);
                dotPulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
                dotPulseAnimator.setInterpolator(new AccelerateDecelerateInterpolator());
            }
            if (!dotPulseAnimator.isRunning()) {
                dotPulseAnimator.start();
            }
        } else {
            if (dotPulseAnimator != null && dotPulseAnimator.isRunning()) {
                dotPulseAnimator.cancel();
            }
            statusDot.setAlpha(1f);
        }
    }

    private static String buildIssuesSignature(List<StartupTrace.IssueItem> issues) {
        StringBuilder sb = new StringBuilder();
        for (StartupTrace.IssueItem item : issues) {
            sb.append(item.level).append('|').append(item.plugin).append('|').append(item.detail).append('\n');
        }
        return sb.toString();
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics()));
    }
}
