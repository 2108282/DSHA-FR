package com.deepseekharness.app.ui;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import com.deepseekharness.app.R;
import com.deepseekharness.app.core.ConfigStore;
import com.deepseekharness.app.ui.dialog.OverlayStyleDialog;
import com.deepseekharness.app.util.Constants;

import java.util.LinkedHashMap;
import java.util.Map;

public final class ThemeNotifyFragment extends Fragment {

    private static final String PREF_KEY_MONET_INVERT = "theme_monet_inverted";
    private static final String PREF_KEY_PALETTE_STYLE = "theme_palette_style_selected";

    private TextView paletteStyleValueText;
    private LinearLayout paletteStyleDotsContainer;
    private TextView presetColorValueText;
    private LinearLayout presetColorPreview;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_theme_notify, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(v, savedInstanceState);
        ConfigStore cfg = ConfigStore.get(requireContext());

        // 拦截系统返回手势平滑退回设置页
        requireActivity().getOnBackPressedDispatcher().addCallback(
                getViewLifecycleOwner(),
                new OnBackPressedCallback(true) {
                    @Override
                    public void handleOnBackPressed() {
                        getParentFragmentManager().popBackStack();
                    }
                }
        );

        // ==================== 1. 常驻后台服务通知 ====================
        DshaToggle persistentToggle = v.findViewById(R.id.theme_notify_toggle_persistent);
        if (persistentToggle != null) {
            persistentToggle.setChecked(cfg.isPersistentNotificationEnabled(), false, false);
            persistentToggle.setOnCheckedChangeListener((btn, isChecked) -> {
                cfg.setPersistentNotificationEnabled(isChecked);
                com.deepseekharness.app.util.ToastHelper.show(requireContext(),
                        isChecked ? "常驻后台通知已开启" : "常驻后台通知已关闭");
            });
            View persistentRow = v.findViewById(R.id.theme_notify_row_persistent);
            if (persistentRow != null) {
                persistentRow.setOnClickListener(x -> persistentToggle.toggle());
            }
        }

        // ==================== 1.1 Toast 弹窗通知 ====================
        DshaToggle toastToggle = v.findViewById(R.id.theme_notify_toggle_toast);
        if (toastToggle != null) {
            toastToggle.setChecked(cfg.isToastNotificationEnabled(), false, false);
            toastToggle.setOnCheckedChangeListener((btn, isChecked) -> {
                cfg.setToastNotificationEnabled(isChecked);
                if (isChecked) {
                    com.deepseekharness.app.util.ToastHelper.show(requireContext(), "Toast 消息通知已开启");
                }
            });
            View toastRow = v.findViewById(R.id.theme_notify_row_toast);
            if (toastRow != null) {
                toastRow.setOnClickListener(x -> toastToggle.toggle());
            }
        }

        // ==================== 1.2 智能体任务通知总开关 ====================
        DshaToggle taskNotifyToggle = v.findViewById(R.id.theme_notify_toggle_task_notify);
        if (taskNotifyToggle != null) {
            taskNotifyToggle.setChecked(cfg.isTaskNotificationEnabled(), false, false);
            taskNotifyToggle.setOnCheckedChangeListener((btn, isChecked) -> {
                cfg.setTaskNotificationEnabled(isChecked);
                com.deepseekharness.app.util.ToastHelper.show(requireContext(),
                        isChecked ? "智能体任务通知已开启" : "智能体任务通知已关闭");
            });
            View taskNotifyRow = v.findViewById(R.id.theme_notify_row_task_notify);
            if (taskNotifyRow != null) {
                taskNotifyRow.setOnClickListener(x -> taskNotifyToggle.toggle());
            }
        }

        // ==================== 1.3 通知呈现样式 (普通通知 / AOSP / HyperOS 胶囊) ====================
        TextView styleText = v.findViewById(R.id.theme_notify_text_style);
        updateStyleLabel(styleText, cfg.getNotificationStyle());

        View styleRow = v.findViewById(R.id.theme_notify_row_notify_style);
        if (styleRow != null) {
            styleRow.setOnClickListener(anchor -> showNotificationStyleDropdown(anchor, cfg, styleText));
        }

        // ==================== 2. 主题配色来源（预设与莫奈互斥） ====================
        DshaToggle presetToggle = v.findViewById(R.id.theme_notify_toggle_preset);
        View presetRow = v.findViewById(R.id.theme_notify_row_preset);
        View presetSchemeRow = v.findViewById(R.id.theme_notify_row_preset_scheme);
        DshaToggle presetReversedToggle = v.findViewById(R.id.theme_notify_toggle_preset_reversed);
        View presetReversedRow = v.findViewById(R.id.theme_notify_row_preset_reversed);

        presetColorValueText = v.findViewById(R.id.theme_notify_preset_value);
        presetColorPreview = v.findViewById(R.id.theme_notify_preset_preview);

        if (presetToggle != null) {
            presetToggle.setOnCheckedChangeListener((btn, isChecked) -> {
                // ConfigStore 负责原子互斥：启用 preset 时同时停用主应用莫奈。
                cfg.setThemePresetEnabled(isChecked);
                com.deepseekharness.app.util.ToastHelper.show(requireContext(),
                        isChecked ? "已启用预设配色" : "已停用预设配色");
                refreshColorSourceControls(v, cfg);
                if (getActivity() != null) MonetEngine.applyToActivity(requireActivity());
            });
            if (presetRow != null) presetRow.setOnClickListener(x -> presetToggle.toggle());
        }

        if (presetSchemeRow != null) {
            presetSchemeRow.setOnClickListener(anchor -> PresetColorPicker.show(
                    requireContext(), anchor, cfg.getThemePresetId(), cfg.isThemePresetReversed(), id -> {
                        cfg.setThemePresetId(id);
                        refreshColorSourceControls(v, cfg);
                        if (getActivity() != null) MonetEngine.applyToActivity(requireActivity());
                    }));
        }

        if (presetReversedToggle != null) {
            presetReversedToggle.setOnCheckedChangeListener((btn, isChecked) -> {
                cfg.setThemePresetReversed(isChecked);
                updatePresetPreview(cfg);
                if (getActivity() != null) MonetEngine.applyToActivity(requireActivity());
            });
            if (presetReversedRow != null) {
                presetReversedRow.setOnClickListener(x -> presetReversedToggle.toggle());
            }
        }

        // ==================== 2.1 莫奈取色开关（保存偏好并刷新当前 Activity 配色） ====================
        DshaToggle monetToggle = v.findViewById(R.id.theme_notify_toggle_monet);
        View monetInvertRow = v.findViewById(R.id.theme_notify_row_monet_invert);
        View monetInvertDivider = v.findViewById(R.id.theme_notify_monet_invert_divider);
        DshaToggle monetInvertToggle = v.findViewById(R.id.theme_notify_toggle_monet_invert);

        if (monetToggle != null) {
            monetToggle.setOnCheckedChangeListener((btn, isChecked) -> {
                // ConfigStore 保证与预设配色互斥；不要直接写莫奈旧布尔键。
                cfg.setThemeMonetEnabled(isChecked);
                com.deepseekharness.app.util.ToastHelper.show(requireContext(),
                        isChecked ? "已启用莫奈动态取色" : "已停用莫奈动态取色");
                refreshColorSourceControls(v, cfg);
                if (getActivity() != null) {
                    MonetEngine.applyToActivity(requireActivity());
                }
            });
            View monetRow = v.findViewById(R.id.theme_notify_row_monet);
            if (monetRow != null) {
                monetRow.setOnClickListener(x -> monetToggle.toggle());
            }
        }

        // ==================== 2.5 莫奈取反独立卡片开关 ====================
        if (monetInvertToggle != null) {
            monetInvertToggle.setOnCheckedChangeListener((btn, isChecked) -> {
                requireContext().getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE).edit()
                        .putBoolean(PREF_KEY_MONET_INVERT, isChecked).apply();
                String saved = requireContext().getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE)
                        .getString(PREF_KEY_PALETTE_STYLE, "tonal_spot");
                if (!cfg.isThemePresetEnabled()) {
                    int seed = MonetThemeHelper.getWallpaperSeedColor(requireContext());
                    updateDots(paletteStyleDotsContainer, saved, seed);
                }
                com.deepseekharness.app.util.ToastHelper.show(requireContext(),
                        isChecked ? "已启用莫奈三色倒序" : "已恢复莫奈三色正常顺序");
                if (getActivity() != null) {
                    MonetEngine.applyToActivity(requireActivity());
                }
            });
            if (monetInvertRow != null) {
                monetInvertRow.setOnClickListener(x -> monetInvertToggle.toggle());
            }
        }

        // ==================== 3. 色彩风格行 (1:1 对齐快捷对话设置页) ====================
        paletteStyleValueText = v.findViewById(R.id.theme_notify_palette_style_value);
        paletteStyleDotsContainer = v.findViewById(R.id.theme_notify_palette_style_dots);

        View paletteStyleRow = v.findViewById(R.id.theme_notify_row_palette_style);
        if (paletteStyleRow != null) {
            paletteStyleRow.setOnClickListener(anchor -> showPaletteStyleDropdown(anchor));
        }

        refreshColorSourceControls(v, cfg);

        // ==================== 4. 启用悬浮栏开关 ====================
        DshaToggle floatingToggle = v.findViewById(R.id.theme_notify_toggle_floating);
        if (floatingToggle != null) {
            boolean isOverlay = requireContext().getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE)
                    .getBoolean("overlay_stream", false);
            floatingToggle.setChecked(isOverlay, false, false);
            floatingToggle.setOnCheckedChangeListener((btn, isChecked) -> {
                requireContext().getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE).edit()
                        .putBoolean("overlay_stream", isChecked).apply();
                com.deepseekharness.app.util.ToastHelper.show(requireContext(),
                        isChecked ? "屏幕顶部悬浮栏已启用" : "屏幕顶部悬浮栏已关闭");
            });
            View floatingRow = v.findViewById(R.id.theme_notify_row_floating);
            if (floatingRow != null) {
                floatingRow.setOnClickListener(x -> floatingToggle.toggle());
            }
        }

        // ==================== 5. 悬浮条外观与行为配置 ====================
        View floatingSettingsRow = v.findViewById(R.id.theme_notify_row_floating_settings);
        if (floatingSettingsRow != null) {
            floatingSettingsRow.setOnClickListener(x -> OverlayStyleDialog.show(requireActivity()));
        }
    }

    /** 同步主题来源控件，preset 激活时不访问壁纸色并隐藏整套莫奈控件。 */
    private void refreshColorSourceControls(@NonNull View root, @NonNull ConfigStore cfg) {
        boolean presetEnabled = cfg.isThemePresetEnabled();
        boolean monetEnabled = cfg.isThemeMonetEnabled();

        DshaToggle presetToggle = root.findViewById(R.id.theme_notify_toggle_preset);
        DshaToggle monetToggle = root.findViewById(R.id.theme_notify_toggle_monet);
        DshaToggle monetInvertToggle = root.findViewById(R.id.theme_notify_toggle_monet_invert);
        DshaToggle presetReversedToggle = root.findViewById(R.id.theme_notify_toggle_preset_reversed);
        if (presetToggle != null) presetToggle.setChecked(presetEnabled, false, false);
        if (monetToggle != null) monetToggle.setChecked(monetEnabled, false, false);
        if (monetInvertToggle != null) {
            boolean inverted = requireContext().getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE)
                    .getBoolean(PREF_KEY_MONET_INVERT, false);
            monetInvertToggle.setChecked(inverted, false, false);
        }
        if (presetReversedToggle != null) {
            presetReversedToggle.setChecked(cfg.isThemePresetReversed(), false, false);
        }

        setVisibility(root, R.id.theme_notify_preset_divider, View.VISIBLE);
        setVisibility(root, R.id.theme_notify_row_preset_scheme,
                presetEnabled ? View.VISIBLE : View.GONE);
        setVisibility(root, R.id.theme_notify_preset_scheme_divider,
                presetEnabled ? View.VISIBLE : View.GONE);
        setVisibility(root, R.id.theme_notify_row_preset_reversed,
                presetEnabled ? View.VISIBLE : View.GONE);

        setVisibility(root, R.id.theme_notify_row_monet,
                presetEnabled ? View.GONE : View.VISIBLE);
        boolean showMonetOptions = monetEnabled && !presetEnabled;
        setVisibility(root, R.id.theme_notify_row_monet_invert,
                showMonetOptions ? View.VISIBLE : View.GONE);
        setVisibility(root, R.id.theme_notify_monet_invert_divider,
                showMonetOptions ? View.VISIBLE : View.GONE);
        setVisibility(root, R.id.theme_notify_palette_style_divider,
                presetEnabled ? View.GONE : View.VISIBLE);
        setVisibility(root, R.id.theme_notify_row_palette_style,
                presetEnabled ? View.GONE : View.VISIBLE);

        updatePresetPreview(cfg);
        if (!presetEnabled) {
            String savedStyle = requireContext().getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE)
                    .getString(PREF_KEY_PALETTE_STYLE, "tonal_spot");
            if (paletteStyleValueText != null) {
                paletteStyleValueText.setText(getStyleDisplayName(savedStyle));
            }
            int seedColor = MonetThemeHelper.getWallpaperSeedColor(requireContext());
            updateDots(paletteStyleDotsContainer, savedStyle, seedColor);
        }
    }

    private void setVisibility(@NonNull View root, int viewId, int visibility) {
        View view = root.findViewById(viewId);
        if (view != null) view.setVisibility(visibility);
    }

    private void updatePresetPreview(@NonNull ConfigStore cfg) {
        String presetId = cfg.getThemePresetId();
        FixedColorPresets.Preset preset = FixedColorPresets.get(presetId);
        if (presetColorValueText != null) presetColorValueText.setText(preset.name);
        if (presetColorPreview != null) {
            PresetColorPicker.updatePreview(presetColorPreview, presetId, cfg.isThemePresetReversed());
        }
    }

    private void updateDots(LinearLayout container, String style, int seedColor) {
        if (container == null || getContext() == null) return;
        container.removeAllViews();
        boolean inverted = ThemeController.isMonetInverted(requireContext());
        int[] colors = SheetSettingsFragment.getStylePreviewColors(style, seedColor, inverted);
        container.addView(createDotsView(requireContext(), colors));
    }

    private View createDotsView(Context context, int[] colors) {
        LinearLayout dots = new LinearLayout(context);
        dots.setOrientation(LinearLayout.HORIZONTAL);
        dots.setGravity(Gravity.CENTER_VERTICAL);
        int size = dp(8);
        int gap = dp(4);
        for (int i = 0; i < colors.length; i++) {
            View dot = new View(context);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
            if (i > 0) lp.setMarginStart(gap);
            dot.setLayoutParams(lp);
            GradientDrawable d = new GradientDrawable();
            d.setShape(GradientDrawable.OVAL);
            d.setColor(colors[i]);
            dot.setBackground(d);
            dots.addView(dot);
        }
        return dots;
    }

    private String getStyleDisplayName(String key) {
        if ("neutral".equals(key)) return "Neutral";
        if ("vibrant".equals(key)) return "Vibrant";
        if ("expressive".equals(key)) return "Expressive";
        if ("rainbow".equals(key)) return "Rainbow";
        if ("fruit_salad".equals(key)) return "Fruit Salad";
        if ("monochrome".equals(key)) return "Monochrome";
        if ("fidelity".equals(key)) return "Fidelity";
        if ("content".equals(key)) return "Content";
        return "Tonal Spot";
    }

    private void showPaletteStyleDropdown(View anchor) {
        Context context = requireContext();
        Map<String, String> styles = new LinkedHashMap<>();
        styles.put("tonal_spot", "Tonal Spot");
        styles.put("neutral", "Neutral");
        styles.put("vibrant", "Vibrant");
        styles.put("expressive", "Expressive");
        styles.put("rainbow", "Rainbow");
        styles.put("fruit_salad", "Fruit Salad");
        styles.put("monochrome", "Monochrome");
        styles.put("fidelity", "Fidelity");
        styles.put("content", "Content");

        String currentKey = context.getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE)
                .getString(PREF_KEY_PALETTE_STYLE, "tonal_spot");
        int seedColor = MonetThemeHelper.getWallpaperSeedColor(context);

        showModernDropdown(anchor, styles, currentKey, true, seedColor, key -> {
            context.getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE).edit()
                    .putString(PREF_KEY_PALETTE_STYLE, key).apply();
            if (paletteStyleValueText != null) {
                paletteStyleValueText.setText(styles.get(key));
            }
            updateDots(paletteStyleDotsContainer, key, seedColor);
            if (getActivity() != null) {
                MonetEngine.applyToActivity(requireActivity());
            }
        });
    }

    private void showNotificationStyleDropdown(View anchor, ConfigStore cfg, TextView labelView) {
        Context context = requireContext();
        Map<String, String> styles = new LinkedHashMap<>();
        styles.put(Constants.NOTIF_STYLE_NORMAL, "普通通知样式");
        styles.put(Constants.NOTIF_STYLE_AOSP, "AOSP实时动态");
        styles.put(Constants.NOTIF_STYLE_HYPEROS, "HyperOS灵动胶囊");

        String current = cfg.getNotificationStyle();

        showModernDropdown(anchor, styles, current, false, 0, key -> {
            cfg.setNotificationStyle(key);
            updateStyleLabel(labelView, key);
            com.deepseekharness.app.util.ToastHelper.show(context,
                    "已切换为：" + styles.get(key));
        });
    }

    private void showModernDropdown(View anchor, Map<String, String> options, String selectedKey,
                                    boolean showPaletteDots, int seedColor,
                                    OnOptionSelectedListener listener) {
        Context context = requireContext();
        int popupWidth = showPaletteDots ? dp(240) : dp(210);
        int maxMenuHeight = dp(320);

        ScrollView scrollView = new ScrollView(context);
        scrollView.setVerticalScrollBarEnabled(false);
        scrollView.setOverScrollMode(View.OVER_SCROLL_NEVER);

        LinearLayout menuLayout = new LinearLayout(context);
        menuLayout.setOrientation(LinearLayout.VERTICAL);
        menuLayout.setPadding(0, dp(6), 0, dp(6));
        MonetEngine.PaletteInfo popupPalette = DshaPopupTheme.apply(context, scrollView);
        scrollView.addView(menuLayout);

        PopupWindow popupWindow = new PopupWindow(
                scrollView,
                popupWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                true
        );
        popupWindow.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popupWindow.setElevation(dp(10));
        popupWindow.setOutsideTouchable(true);


        for (Map.Entry<String, String> entry : options.entrySet()) {
            final String key = entry.getKey();
            final String label = entry.getValue();
            boolean isSelected = key.equalsIgnoreCase(selectedKey);

            LinearLayout item = new LinearLayout(context);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(16), dp(11), dp(16), dp(11));
            item.setBackground(DshaPopupTheme.itemBackground(
                    context, popupPalette.primaryColor, 12));
            item.setClickable(true);
            item.setFocusable(true);

            if (showPaletteDots) {
                // ★ 核心功能：3 个主色小圆圈放在最左侧（支持取反倒序）！
                boolean inverted = ThemeController.isMonetInverted(context);
                int[] previewColors = SheetSettingsFragment.getStylePreviewColors(key, seedColor, inverted);
                View dotsView = createDotsView(context, previewColors);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                dlp.setMarginEnd(dp(12));
                dotsView.setLayoutParams(dlp);
                item.addView(dotsView);
            }

            TextView tv = new TextView(context);
            tv.setText(label);
            tv.setTextSize(14);
            tv.setTextColor(isSelected ? popupPalette.primaryColor : context.getColor(R.color.text));
            if (isSelected) {
                tv.setTypeface(null, android.graphics.Typeface.BOLD);
            }

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
            item.addView(tv, lp);

            if (isSelected) {
                ImageView check = new ImageView(context);
                check.setImageResource(R.drawable.ic_check_mini);
                check.setImageTintList(android.content.res.ColorStateList.valueOf(popupPalette.primaryColor));
                item.addView(check, new LinearLayout.LayoutParams(dp(18), dp(18)));
            } else {
                View placeholder = new View(context);
                item.addView(placeholder, new LinearLayout.LayoutParams(dp(18), dp(18)));
            }

            item.setOnClickListener(v -> {
                popupWindow.dismiss();
                if (listener != null) listener.onSelected(key);
            });

            menuLayout.addView(item);
        }

        scrollView.measure(
                View.MeasureSpec.makeMeasureSpec(popupWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(maxMenuHeight, View.MeasureSpec.AT_MOST)
        );
        if (scrollView.getMeasuredHeight() > maxMenuHeight) {
            popupWindow.setHeight(maxMenuHeight);
        }

        int xOff = anchor.getWidth() - popupWidth;
        int yOff = dp(4);
        popupWindow.showAsDropDown(anchor, xOff, yOff);
    }

    private interface OnOptionSelectedListener {
        void onSelected(String key);
    }

    private void updateStyleLabel(TextView view, String style) {
        if (view == null) return;
        String label = "普通通知样式";
        if (Constants.NOTIF_STYLE_AOSP.equals(style)) {
            label = "AOSP实时动态";
        } else if (Constants.NOTIF_STYLE_HYPEROS.equals(style)) {
            label = "HyperOS灵动胶囊";
        }
        view.setText(label);
    }

    @Override
    public void onResume() {
        super.onResume();
        View root = getView();
        if (root != null && isAdded()) {
            refreshColorSourceControls(root, ConfigStore.get(requireContext()));
            if (getActivity() != null) MonetEngine.applyToActivity(requireActivity());
        }
        syncActivityTitle(true);
    }

    @Override
    public void onDestroyView() {
        syncActivityTitle(false);
        paletteStyleValueText = null;
        paletteStyleDotsContainer = null;
        presetColorValueText = null;
        presetColorPreview = null;
        super.onDestroyView();
    }

    private void syncActivityTitle(boolean isSubpage) {
        if (!isAdded()) return;
        TextView activityTitle = requireActivity().findViewById(R.id.app_title);
        if (activityTitle != null) {
            activityTitle.setText(isSubpage ? "主题与通知" : getString(R.string.nav_settings));
        }
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                v,
                getResources().getDisplayMetrics()
        );
    }
}
