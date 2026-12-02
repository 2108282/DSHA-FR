package com.deepseekharness.app.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import com.deepseekharness.app.R;

import java.util.Locale;
import java.util.function.Consumer;

/** Reuses the existing themed popup surface; the swatch is a preview, not a new UI theme layer. */
public final class PresetColorPicker {
    private PresetColorPicker() { }

    public static void updatePreview(LinearLayout container, String id, boolean reversed) {
        if (container == null) return;
        container.removeAllViews();
        Context context = container.getContext();
        container.addView(new SwatchView(context, FixedColorPresets.get(id), reversed),
                new LinearLayout.LayoutParams(dp(context, 48), dp(context, 16)));
    }

    public static void show(Context context, View anchor, String selectedId, boolean reversed,
                            Consumer<String> onSelected) {
        if (anchor == null || !anchor.isAttachedToWindow()) return;
        PopupWindow popup = new PopupWindow(context);
        popup.setOutsideTouchable(true);
        popup.setFocusable(true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));

        LinearLayout surface = new LinearLayout(context);
        surface.setOrientation(LinearLayout.VERTICAL);
        surface.setPadding(0, dp(context, 6), 0, dp(context, 6));
        surface.setElevation(dp(context, 8));
        MonetEngine.PaletteInfo palette = DshaPopupTheme.apply(context, surface);

        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout list = new LinearLayout(context);
        list.setOrientation(LinearLayout.VERTICAL);
        String currentId = FixedColorPresets.get(selectedId).id;
        for (FixedColorPresets.Preset preset : FixedColorPresets.all()) {
            boolean selected = preset.id.equals(currentId);
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(context, 56));
            row.setPadding(dp(context, 16), dp(context, 8), dp(context, 16), dp(context, 8));
            row.setClickable(true);
            row.setFocusable(true);
            row.setSelected(selected);
            row.setBackground(DshaPopupTheme.itemBackground(context, palette.primaryColor, 12));

            SwatchView swatch = new SwatchView(context, preset, reversed);
            LinearLayout.LayoutParams swatchParams = new LinearLayout.LayoutParams(dp(context, 54), dp(context, 20));
            swatchParams.setMarginEnd(dp(context, 12));
            row.addView(swatch, swatchParams);

            TextView label = new TextView(context);
            label.setText(preset.name);
            label.setTextSize(15);
            label.setMaxLines(2);
            label.setEllipsize(TextUtils.TruncateAt.END);
            label.setTextColor(selected ? palette.primaryColor : context.getColor(R.color.text));
            if (selected) label.setTypeface(null, Typeface.BOLD);
            row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

            ImageView check = new ImageView(context);
            check.setImageResource(R.drawable.ic_check_mini);
            check.setImageTintList(ColorStateList.valueOf(palette.primaryColor));
            check.setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
            check.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams checkParams = new LinearLayout.LayoutParams(dp(context, 18), dp(context, 18));
            checkParams.setMarginStart(dp(context, 8));
            row.addView(check, checkParams);
            row.setOnClickListener(view -> {
                popup.dismiss();
                onSelected.accept(preset.id);
            });
            list.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        scroll.addView(list);
        surface.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        int screenWidth = context.getResources().getDisplayMetrics().widthPixels;
        int screenHeight = context.getResources().getDisplayMetrics().heightPixels;
        int width = Math.min(dp(context, 320), Math.max(dp(context, 120), screenWidth - dp(context, 32)));
        popup.setContentView(surface);
        popup.setWidth(width);
        popup.setHeight(Math.min(dp(context, 404), Math.max(dp(context, 100), screenHeight / 2)));
        popup.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        popup.showAsDropDown(anchor, anchor.getWidth() - width - dp(context, 8), dp(context, 2));
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private static final class SwatchView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bounds = new RectF();
        private final int start;
        private final int end;

        SwatchView(Context context, FixedColorPresets.Preset preset, boolean reversed) {
            super(context);
            start = reversed ? preset.endColor : preset.startColor;
            end = reversed ? preset.startColor : preset.endColor;
            outline.setStyle(Paint.Style.STROKE);
            outline.setStrokeWidth(context.getResources().getDisplayMetrics().density);
            outline.setColor(context.getColor(R.color.line_soft));
            setContentDescription(String.format(Locale.ROOT, "%s #%06X → #%06X", preset.name,
                    start & 0xFFFFFF, end & 0xFFFFFF));
        }

        @Override
        protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            super.onSizeChanged(width, height, oldWidth, oldHeight);
            float inset = outline.getStrokeWidth() / 2;
            bounds.set(inset, inset, Math.max(inset, width - inset), Math.max(inset, height - inset));
            if (width > 0) paint.setShader(new LinearGradient(0, 0, width, 0, start, end, Shader.TileMode.CLAMP));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float radius = bounds.height() / 2;
            canvas.drawRoundRect(bounds, radius, radius, paint);
            canvas.drawRoundRect(bounds, radius, radius, outline);
        }
    }
}
