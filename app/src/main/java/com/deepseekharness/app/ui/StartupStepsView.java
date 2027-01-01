package com.deepseekharness.app.ui;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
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
 * 启动步骤清单渲染器：复用 ModernCardView 透明背景，日/夜自适应，
 * 原地更新步骤状态、实时计时、打勾绘制动画与异常平滑展开（无切换、无原始日志）。
 */
final class StartupStepsView {
    private static final long TICK_INTERVAL_MS = 100L;
    private static final int EXPECTED_STEP_COUNT = 11;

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
        final ProgressBar spinner;
        final ImageView icon;
        final TextView label;
        final TextView time;
        final LinearLayout issuesBox;
        String status = "";
        String labelKey = "";
        String issuesSignature = "";
        long startMs = 0L;
        long durationMs = -1L;

        RowHolder(View root) {
            this.root = root;
            this.spinner = root.findViewById(R.id.step_spinner);
            this.icon = root.findViewById(R.id.step_icon);
            this.label = root.findViewById(R.id.step_label);
            this.time = root.findViewById(R.id.step_time);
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
                if ("running".equals(holder.status)) {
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
        boolean shouldScroll = false;
        int completedCount = 0;

        for (StartupTrace.StepItem step : steps) {
            if (!"running".equals(step.status)) completedCount++;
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
                shouldScroll = true;
            }
            if (bindRow(holder, step, isNew)) {
                shouldScroll = true;
            }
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
        } else if (completedCount < steps.size()) {
            setDotState(0, R.drawable.dot_inactive);
            titleView.setText("启动已中断");
            int pct = Math.min(96, Math.max(4, Math.round((completedCount * 100f) / EXPECTED_STEP_COUNT)));
            setProgress(pct, false);
        } else {
            setDotState(3, R.drawable.dot_active);
            titleView.setText("DSH 已就绪");
            setProgress(100, true);
        }

        if (shouldScroll) {
            scrollView.post(() -> {
                if (!destroyed) scrollView.fullScroll(View.FOCUS_DOWN);
            });
        }
        syncAnimations();
    }

    private boolean bindRow(RowHolder holder, StartupTrace.StepItem step, boolean isNew) {
        boolean expanded = false;
        holder.startMs = step.startMs;
        holder.durationMs = step.durationMs;

        String newLabelKey = step.label + "\n" + step.detail + "\n" + step.status;
        if (!newLabelKey.equals(holder.labelKey)) {
            holder.labelKey = newLabelKey;
            holder.label.setText(formatLabel(step));
            holder.label.setTypeface(null, "running".equals(step.status) ? Typeface.BOLD : Typeface.NORMAL);
        }

        boolean statusChanged = !step.status.equals(holder.status);
        if (statusChanged) {
            holder.status = step.status;
            applyStatusVisuals(holder, step, !isNew);
        }

        if ("running".equals(step.status)) {
            long live = Math.max(0L, baseElapsedMs - step.startMs);
            holder.time.setText(StartupTrace.formatDuration(live));
            holder.time.setTextColor(ContextCompat.getColor(context, R.color.text_muted));
            holder.time.setTypeface(null, Typeface.NORMAL);
        } else {
            holder.time.setText(StartupTrace.formatDuration(Math.max(0L, step.durationMs)));
            if ("fail".equals(step.status)) {
                holder.time.setTextColor(ContextCompat.getColor(context, R.color.err));
                holder.time.setTypeface(null, Typeface.BOLD);
            } else {
                holder.time.setTextColor(ContextCompat.getColor(context, R.color.ok));
                holder.time.setTypeface(null, Typeface.NORMAL);
            }
        }

        if (!step.issues.isEmpty()) {
            String sig = buildIssuesSignature(step.issues);
            if (!sig.equals(holder.issuesSignature)) {
                holder.issuesSignature = sig;
                AutoTransition transition = new AutoTransition();
                transition.setDuration(220L);
                TransitionManager.beginDelayedTransition(container, transition);
                populateIssues(holder.issuesBox, step.issues);
                holder.issuesBox.setVisibility(View.VISIBLE);
                expanded = true;
            }
        } else if (holder.issuesBox.getVisibility() != View.GONE) {
            holder.issuesSignature = "";
            holder.issuesBox.removeAllViews();
            holder.issuesBox.setVisibility(View.GONE);
        }

        return expanded;
    }

    private void applyStatusVisuals(RowHolder holder, StartupTrace.StepItem step, boolean animateSwap) {
        if ("running".equals(step.status)) {
            holder.root.setBackgroundResource(R.drawable.bg_startup_step_running);
            holder.spinner.setVisibility(View.VISIBLE);
            holder.icon.setVisibility(View.GONE);
        } else if ("fail".equals(step.status)) {
            holder.root.setBackgroundResource(R.drawable.bg_startup_step_err);
            holder.spinner.setVisibility(View.GONE);
            holder.icon.setImageResource(R.drawable.ic_startup_error);
            holder.icon.setVisibility(View.VISIBLE);
            if (animateSwap) popIcon(holder.icon);
        } else {
            holder.root.setBackground(null);
            holder.spinner.setVisibility(View.GONE);
            holder.icon.setVisibility(View.VISIBLE);
            if (animateSwap) {
                holder.icon.setImageResource(R.drawable.avd_startup_check);
                Drawable d = holder.icon.getDrawable();
                if (d instanceof Animatable) {
                    ((Animatable) d).start();
                }
                popIcon(holder.icon);
            } else {
                holder.icon.setImageResource(R.drawable.ic_startup_check);
            }
        }
    }

    private void popIcon(View view) {
        view.animate().cancel();
        view.setScaleX(0.62f);
        view.setScaleY(0.62f);
        view.setAlpha(0.2f);
        view.animate()
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(240L)
                .setInterpolator(new OvershootInterpolator(1.3f))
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
            tag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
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
            text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            text.setLineSpacing(0f, 1.32f);
            text.setTextColor(secText);
            LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            text.setLayoutParams(xlp);
            SpannableStringBuilder sb = new SpannableStringBuilder();
            if (item.plugin != null && !item.plugin.isEmpty()) {
                sb.append(item.plugin);
                sb.setSpan(new ForegroundColorSpan(primaryText), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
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
