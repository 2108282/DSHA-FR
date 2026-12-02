package com.deepseekharness.app.ui;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;
import androidx.fragment.app.Fragment;

import com.deepseekharness.app.R;
import com.deepseekharness.app.core.ConfigStore;
import com.deepseekharness.app.util.ChromiumFlagsHelper;
import com.deepseekharness.app.util.Constants;
import com.deepseekharness.app.util.ToastHelper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 快捷抽屉二级设置页：1:1 像素级 Skia 现代卡片设计 (ModernCardView + DshaToggle + 原生悬浮下拉条)，纯渲染与契约驱动。
 */
public class SheetSettingsFragment extends Fragment {

    private TextView styleValue;
    private LinearLayout styleDots;
    private TextView specValue;
    private DshaToggle chromiumFlagsToggle;
    private DshaToggle cornerGestureToggle;
    private TextView cornerGestureStatus;
    private final Runnable cornerGestureListener = this::refreshCornerGestureState;

    private void refreshCornerGestureState() {
        if (!isAdded() || cornerGestureToggle == null) return;
        cornerGestureToggle.setChecked(
                com.deepseekharness.app.gesture.CornerGesturePreview.isEnabled(requireContext()), false, false);
        if (cornerGestureStatus != null) {
            cornerGestureStatus.setText(com.deepseekharness.app.gesture.CornerGesturePreview.getStatus());
        }
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        View v = inflater.inflate(R.layout.fragment_sheet_settings, container, false);

        ConfigStore cfg = new ConfigStore(requireContext());

        // Chromium 实验性参数沿用原偏好键与宿主命令行同步逻辑。
        SharedPreferences preferences = requireContext().getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE);
        chromiumFlagsToggle = v.findViewById(R.id.sheet_settings_chromium_flags_toggle);
        if (chromiumFlagsToggle != null) {
            chromiumFlagsToggle.setChecked(preferences.getBoolean(Constants.KEY_CHROMIUM_FLAGS, false), false, false);
            chromiumFlagsToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                preferences.edit().putBoolean(Constants.KEY_CHROMIUM_FLAGS, isChecked).apply();
                ChromiumFlagsHelper.syncSystemCommandLine(requireContext().getApplicationContext(), isChecked);
                ToastHelper.show(requireContext(), isChecked
                        ? "已开启 Chromium 实验性参数（重启应用后生效）"
                        : "已关闭 Chromium 实验性参数（重启应用后生效）");
            });
            View chromiumFlagsRow = v.findViewById(R.id.sheet_settings_chromium_flags_row);
            if (chromiumFlagsRow != null) {
                chromiumFlagsRow.setOnClickListener(x -> chromiumFlagsToggle.toggle());
            }
        }

        // 0. 抽屉纯净模式开关（纯净实体浏览器窗口，无毛玻璃与半透特效）
        DshaToggle pureModeToggle = v.findViewById(R.id.sheet_settings_pure_mode_toggle);
        View pureModeRow = v.findViewById(R.id.sheet_settings_pure_mode_row);
        boolean isPureMode = cfg.isSheetPureMode();
        if (pureModeToggle != null) {
            pureModeToggle.setChecked(isPureMode, false, false);
            pureModeToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                cfg.setSheetPureMode(isChecked);
                syncAppearanceStates(v, cfg);
                com.deepseekharness.app.util.ToastHelper.show(requireContext(),
                        isChecked ? "已启用纯净模式（标准浏览器窗口样式）" : "已恢复特效模式（毛玻璃与动态材质）");
            });
            if (pureModeRow != null) {
                pureModeRow.setOnClickListener(x -> pureModeToggle.toggle());
            }
        }

        // 1. 抽屉正反色开关（DshaToggle 纯 Skia 自绘）
        DshaToggle invertToggle = v.findViewById(R.id.sheet_settings_invert_toggle);
        if (invertToggle != null) {
            invertToggle.setChecked(cfg.isSheetInvertColor(), false, false);
            invertToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                cfg.setSheetInvertColor(isChecked);
                QuickChatSheetActivity.refreshThemeFromConfig(requireContext());
                com.deepseekharness.app.util.ToastHelper.show(requireContext(),
                        isChecked ? "抽屉反色已开启（深色反色视觉）" : "抽屉反色已关闭（常规浅色视觉）");
            });
            View invertRow = v.findViewById(R.id.sheet_settings_invert_row);
            if (invertRow != null) {
                invertRow.setOnClickListener(x -> invertToggle.toggle());
            }
        }

        // 2. 预设配色与莫奈取色（两者由 ConfigStore 原子互斥）
        DshaToggle presetToggle = v.findViewById(R.id.sheet_settings_preset_toggle);
        View presetRow = v.findViewById(R.id.sheet_settings_preset_row);
        View presetSelectionRow = v.findViewById(R.id.sheet_settings_preset_selection_row);
        View presetInvertRow = v.findViewById(R.id.sheet_settings_preset_invert_row);
        DshaToggle presetInvertToggle = v.findViewById(R.id.sheet_settings_preset_invert_toggle);

        if (presetToggle != null) {
            presetToggle.setChecked(cfg.isSheetPresetEnabled(), false, false);
            presetToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                cfg.setSheetPresetEnabled(isChecked);
                syncAppearanceStates(v, cfg);
                QuickChatSheetActivity.refreshThemeFromConfig(requireContext());
                com.deepseekharness.app.util.ToastHelper.show(requireContext(),
                        isChecked ? "预设配色已开启" : "预设配色已关闭（莫奈取色保持关闭）");
            });
            if (presetRow != null) {
                presetRow.setOnClickListener(x -> presetToggle.toggle());
            }
        }

        if (presetSelectionRow != null) {
            presetSelectionRow.setOnClickListener(anchor -> PresetColorPicker.show(
                    requireContext(), anchor, cfg.getSheetPresetId(), cfg.isSheetPresetReversed(), selectedId -> {
                        cfg.setSheetPresetId(selectedId);
                        updatePresetPreview(v, cfg);
                        QuickChatSheetActivity.refreshThemeFromConfig(requireContext());
                    }));
        }

        if (presetInvertToggle != null) {
            presetInvertToggle.setChecked(cfg.isSheetPresetReversed(), false, false);
            presetInvertToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                cfg.setSheetPresetReversed(isChecked);
                updatePresetPreview(v, cfg);
                QuickChatSheetActivity.refreshThemeFromConfig(requireContext());
            });
            if (presetInvertRow != null) {
                presetInvertRow.setOnClickListener(x -> presetInvertToggle.toggle());
            }
        }
        updatePresetPreview(v, cfg);

        // 2.1 莫奈取色开关（DshaToggle 纯 Skia 自绘）
        DshaToggle monetToggle = v.findViewById(R.id.sheet_settings_monet_toggle);
        View monetInvertRow = v.findViewById(R.id.sheet_settings_monet_invert_row);
        View monetInvertDivider = v.findViewById(R.id.sheet_settings_monet_invert_divider);
        DshaToggle monetInvertToggle = v.findViewById(R.id.sheet_settings_monet_invert_toggle);
        styleValue = v.findViewById(R.id.sheet_settings_palette_style_value);
        styleDots = v.findViewById(R.id.sheet_settings_palette_style_dots);
        specValue = v.findViewById(R.id.sheet_settings_color_spec_value);

        boolean monetEnabled = cfg.isSheetMonetColor();
        if (styleDots != null && monetEnabled && !cfg.isSheetPureMode()) {
            updatePaletteStyleDots(styleDots, cfg.getSheetPaletteStyle(),
                    MonetThemeHelper.getWallpaperSeedColor(requireContext()));
        }

        if (styleValue != null) {
            styleValue.setText(getPaletteStyleTitle(cfg.getSheetPaletteStyle()));
        }
        if (specValue != null) {
            specValue.setText(getColorSpecTitle(cfg.getSheetColorSpec()));
        }

        if (monetToggle != null) {
            monetToggle.setChecked(monetEnabled, false, false);
            monetToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                cfg.setSheetMonetColor(isChecked);
                syncAppearanceStates(v, cfg);
                MonetThemeHelper.clearCache(requireContext());
                QuickChatSheetActivity.refreshThemeFromConfig(requireContext());
                if (isChecked && styleDots != null && !cfg.isSheetPureMode()) {
                    // 清除旧缓存后再更新预览，与抽屉读取同一壁纸种子；预设路径不读取壁纸。
                    updatePaletteStyleDots(styleDots, cfg.getSheetPaletteStyle(),
                            MonetThemeHelper.getWallpaperSeedColor(requireContext()));
                }
                MonetEngine.applyToViewTree(v, MonetEngine.resolveCurrentPalette(requireContext()));
                com.deepseekharness.app.util.ToastHelper.show(requireContext(),
                        isChecked ? "莫奈取色已开启（跟随系统壁纸调色，仅浅色生效）" : "莫奈取色已关闭（恢复经典浅色）");
            });
            View monetRow = v.findViewById(R.id.sheet_settings_monet_row);
            if (monetRow != null) {
                monetRow.setOnClickListener(x -> monetToggle.toggle());
            }
        }

        // 2.0 主题样式卡片内的莫奈取反开关
        if (monetInvertToggle != null) {
            monetInvertToggle.setChecked(cfg.isSheetMonetInvert(), false, false);
            monetInvertToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                cfg.setSheetMonetInvert(isChecked);
                if (styleDots != null && cfg.isSheetMonetColor() && !cfg.isSheetPureMode()) {
                    updatePaletteStyleDots(styleDots, cfg.getSheetPaletteStyle(),
                            MonetThemeHelper.getWallpaperSeedColor(requireContext()));
                }
                MonetThemeHelper.clearCache(requireContext());
                QuickChatSheetActivity.refreshThemeFromConfig(requireContext());
                MonetEngine.applyToViewTree(v, MonetEngine.resolveCurrentPalette(requireContext()));
                com.deepseekharness.app.util.ToastHelper.show(requireContext(),
                        isChecked ? "已启用莫奈三色倒序" : "已恢复莫奈三色正常顺序");
            });
            if (monetInvertRow != null) {
                monetInvertRow.setOnClickListener(x -> monetInvertToggle.toggle());
            }
        }

        // 2.1 色彩风格原生下拉选项条（参考截图）
        View styleRow = v.findViewById(R.id.sheet_settings_palette_style_row);
        if (styleRow != null) {
            styleRow.setOnClickListener(anchor -> showPaletteStyleDropdown(anchor, cfg));
        }

        // 2.2 色彩标准原生下拉选项条（参考截图）
        View specRow = v.findViewById(R.id.sheet_settings_color_spec_row);
        if (specRow != null) {
            specRow.setOnClickListener(anchor -> showColorSpecDropdown(anchor, cfg));
        }

        // 3. 圈定即搜重定向开关（DshaToggle 纯 Skia 自绘）
        DshaToggle ctsToggle = v.findViewById(R.id.sheet_settings_cts_redirect_toggle);
        if (ctsToggle != null) {
            ctsToggle.setChecked(cfg.isCtsRedirectEnabled(), false, false);
            ctsToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                cfg.setCtsRedirectEnabled(isChecked);
                com.deepseekharness.app.util.ToastHelper.show(requireContext(),
                        isChecked ? "圈定即搜重定向已开启（手势唤起抽屉）" : "圈定即搜已回退系统默认（Google）");
            });
            View ctsRow = v.findViewById(R.id.sheet_settings_cts_redirect_row);
            if (ctsRow != null) {
                ctsRow.setOnClickListener(x -> ctsToggle.toggle());
            }
        }

        // Independent Root gesture uses the same row/toggle contract as adjacent settings.
        cornerGestureToggle = v.findViewById(R.id.sheet_settings_corner_gesture_toggle);
        cornerGestureStatus = v.findViewById(R.id.sheet_settings_corner_gesture_status);
        if (cornerGestureToggle != null) {
            refreshCornerGestureState();
            cornerGestureToggle.setOnCheckedChangeListener((toggle, isChecked) ->
                    com.deepseekharness.app.gesture.CornerGesturePreview.setEnabled(requireContext(), isChecked));
            View cornerRow = v.findViewById(R.id.sheet_settings_corner_gesture_row);
            if (cornerRow != null) cornerRow.setOnClickListener(x -> cornerGestureToggle.toggle());
        }

        // 4. 低位自动恢复默认高度开关（DshaToggle 纯 Skia 自绘）
        DshaToggle autoRestoreToggle = v.findViewById(R.id.sheet_settings_auto_restore_toggle);
        if (autoRestoreToggle != null) {
            autoRestoreToggle.setChecked(cfg.isSheetAutoRestoreDefault(), false, false);
            autoRestoreToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                cfg.setSheetAutoRestoreDefault(isChecked);
                com.deepseekharness.app.util.ToastHelper.show(requireContext(),
                        isChecked ? "已开启：抽屉低于 45% 时下次自动回弹至默认高度" : "已关闭：抽屉保持上次停留高度");
            });
            View autoRestoreRow = v.findViewById(R.id.sheet_settings_auto_restore_row);
            if (autoRestoreRow != null) {
                autoRestoreRow.setOnClickListener(x -> autoRestoreToggle.toggle());
            }
        }

        // 4.5 渐变材质开关（DshaToggle 纯 Skia 自绘）
        DshaToggle liquidToggle = v.findViewById(R.id.sheet_settings_liquid_glass_toggle);
        if (liquidToggle != null) {
            liquidToggle.setChecked(cfg.isSheetLiquidGlass(), false, false);
            liquidToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                cfg.setSheetLiquidGlass(isChecked);
                QuickChatSheetActivity.refreshThemeFromConfig(requireContext());
                com.deepseekharness.app.util.ToastHelper.show(requireContext(),
                        isChecked ? "已开启渐变材质（顶部柔和反光与晶体渐变）" : "已切换为经典平铺半透卡片");
            });
            View liquidRow = v.findViewById(R.id.sheet_settings_liquid_glass_row);
            if (liquidRow != null) {
                liquidRow.setOnClickListener(x -> liquidToggle.toggle());
            }
        }

        // 5. 抽屉不透明度（白天/黑夜独立可调，统一单排保存）
        EditText opacityDayInput = v.findViewById(R.id.sheet_settings_opacity_day_input);
        EditText opacityNightInput = v.findViewById(R.id.sheet_settings_opacity_night_input);
        Button opacitySave = v.findViewById(R.id.sheet_settings_opacity_save);
        if (opacityDayInput != null && opacityNightInput != null) {
            opacityDayInput.setText(String.valueOf(cfg.getSheetOpacityDay()));
            opacityNightInput.setText(String.valueOf(cfg.getSheetOpacityNight()));
        }
        if (opacitySave != null) {
            opacitySave.setOnClickListener(x -> {
                int day = 88, night = 80;
                try {
                    day = Integer.parseInt(opacityDayInput.getText().toString().trim());
                    night = Integer.parseInt(opacityNightInput.getText().toString().trim());
                } catch (Exception ignored) {}
                if (day < 30 || day > 100 || night < 30 || night > 100) {
                    com.deepseekharness.app.util.ToastHelper.show(requireContext(), "请输入 30 ~ 100 之间的数值");
                    return;
                }
                cfg.setSheetOpacityDay(day);
                cfg.setSheetOpacityNight(night);
                MonetThemeHelper.clearCache(requireContext());
                QuickChatSheetActivity.refreshThemeFromConfig(requireContext());
                com.deepseekharness.app.util.ToastHelper.show(requireContext(),
                        "不透明度已保存：白天 " + day + "%，黑夜 " + night + "%");
            });
        }

        // 7. 抽屉默认展开高度与吸附档位 (30~95%)
        EditText heightInput = v.findViewById(R.id.sheet_settings_height_input);
        Button heightSave = v.findViewById(R.id.sheet_settings_height_save);
        if (heightInput != null) {
            heightInput.setText(String.valueOf(cfg.getSheetHeightPercent()));
        }
        if (heightSave != null) {
            heightSave.setOnClickListener(x -> {
                int val = 75;
                try {
                    val = Integer.parseInt(heightInput.getText().toString().trim());
                } catch (Exception ignored) {}
                if (val < 30 || val > 95) {
                    com.deepseekharness.app.util.ToastHelper.show(requireContext(), "请输入 30 ~ 95 之间的百分比");
                    return;
                }
                cfg.setSheetHeightPercent(val);
                com.deepseekharness.app.util.ToastHelper.show(requireContext(), "已将默认高度与吸附档位设为 " + val + "%");
            });
        }

        // 8. 左右屏幕独立边距 (0~100 dp)
        EditText marginLeftInput = v.findViewById(R.id.sheet_settings_margin_left_input);
        EditText marginRightInput = v.findViewById(R.id.sheet_settings_margin_right_input);
        Button marginSave = v.findViewById(R.id.sheet_settings_margin_save);
        if (marginLeftInput != null && marginRightInput != null) {
            marginLeftInput.setText(String.valueOf(cfg.getSheetMarginLeft()));
            marginRightInput.setText(String.valueOf(cfg.getSheetMarginRight()));
        }
        if (marginSave != null) {
            marginSave.setOnClickListener(x -> {
                int l = 0, r = 0;
                try {
                    l = Integer.parseInt(marginLeftInput.getText().toString().trim());
                    r = Integer.parseInt(marginRightInput.getText().toString().trim());
                } catch (Exception ignored) {}
                if (l < 0 || l > 100 || r < 0 || r > 100) {
                    com.deepseekharness.app.util.ToastHelper.show(requireContext(), "边距建议在 0 ~ 100 dp 之间");
                    return;
                }
                cfg.setSheetMarginLeft(l);
                cfg.setSheetMarginRight(r);
                com.deepseekharness.app.util.ToastHelper.show(requireContext(), "边距已保存：左 " + l + "dp，右 " + r + "dp（下次唤起生效）");
            });
        }

        // 9. 抽屉背景压暗蒙版 (白天/黑夜独立可调 0~100%)
        EditText dimDayInput = v.findViewById(R.id.sheet_settings_dim_day_input);
        EditText dimNightInput = v.findViewById(R.id.sheet_settings_dim_night_input);
        Button dimSave = v.findViewById(R.id.sheet_settings_dim_save);
        if (dimDayInput != null && dimNightInput != null) {
            dimDayInput.setText(String.valueOf(cfg.getSheetDimDay()));
            dimNightInput.setText(String.valueOf(cfg.getSheetDimNight()));
        }
        if (dimSave != null) {
            dimSave.setOnClickListener(x -> {
                int day = 20, night = 0;
                try {
                    day = Integer.parseInt(dimDayInput.getText().toString().trim());
                    night = Integer.parseInt(dimNightInput.getText().toString().trim());
                } catch (Exception ignored) {}
                if (day < 0 || day > 100 || night < 0 || night > 100) {
                    com.deepseekharness.app.util.ToastHelper.show(requireContext(), "压暗百分比需在 0 ~ 100 之间");
                    return;
                }
                cfg.setSheetDimDay(day);
                cfg.setSheetDimNight(night);
                QuickChatSheetActivity.refreshThemeFromConfig(requireContext());
                com.deepseekharness.app.util.ToastHelper.show(requireContext(),
                        "背景压暗已保存：白天 " + day + "%，黑夜 " + night + "%");
            });
        }

        // 统一注入莫奈取色（图标、胶囊开关与保存按钮）
        MonetEngine.PaletteInfo palette = MonetEngine.resolveCurrentPalette(requireContext());
        MonetEngine.applyToViewTree(v, palette);

        // 初始化纯净模式、预设配色与莫奈取色的整组可见性
        syncAppearanceStates(v, cfg);

        return v;
    }

    /**
     * 统一同步抽屉外观分组可见性：纯净模式、预设配色与莫奈取色保持互斥且不留空分隔线。
     */
    private void syncAppearanceStates(View v, ConfigStore cfg) {
        if (v == null) return;
        boolean isPureMode = cfg.isSheetPureMode();
        boolean presetEnabled = cfg.isSheetPresetEnabled();
        boolean monetEnabled = !presetEnabled && cfg.isSheetMonetColor();
        int visibility = isPureMode ? View.GONE : View.VISIBLE;

        DshaToggle pureToggle = v.findViewById(R.id.sheet_settings_pure_mode_toggle);
        if (pureToggle != null) pureToggle.setChecked(isPureMode, false, false);
        DshaToggle presetToggle = v.findViewById(R.id.sheet_settings_preset_toggle);
        if (presetToggle != null) presetToggle.setChecked(presetEnabled, false, false);
        DshaToggle monetToggle = v.findViewById(R.id.sheet_settings_monet_toggle);
        if (monetToggle != null) monetToggle.setChecked(monetEnabled, false, false);
        DshaToggle presetInvertToggle = v.findViewById(R.id.sheet_settings_preset_invert_toggle);
        if (presetInvertToggle != null) {
            presetInvertToggle.setChecked(cfg.isSheetPresetReversed(), false, false);
        }
        DshaToggle monetInvertToggle = v.findViewById(R.id.sheet_settings_monet_invert_toggle);
        if (monetInvertToggle != null) {
            monetInvertToggle.setChecked(cfg.isSheetMonetInvert(), false, false);
        }

        // 主题样式整组折叠，避免留下空卡片、标题或分割线。
        View themeStyleContainer = v.findViewById(R.id.sheet_settings_theme_style_container);
        View themeStyleLabel = v.findViewById(R.id.sheet_settings_theme_style_label);
        if (themeStyleContainer != null) themeStyleContainer.setVisibility(visibility);
        if (themeStyleLabel != null) themeStyleLabel.setVisibility(visibility);

        // 预设配色入口始终与主题样式卡片同组；开启后显示自己的双色与取反卡片。
        View presetOptionsContainer = v.findViewById(R.id.sheet_settings_preset_options_container);
        View presetOptionsLabel = v.findViewById(R.id.sheet_settings_preset_options_label);
        View presetInvertDivider = v.findViewById(R.id.sheet_settings_preset_invert_divider);
        if (presetOptionsContainer != null) {
            presetOptionsContainer.setVisibility(!isPureMode && presetEnabled ? View.VISIBLE : View.GONE);
        }
        if (presetOptionsLabel != null) {
            presetOptionsLabel.setVisibility(!isPureMode && presetEnabled ? View.VISIBLE : View.GONE);
        }
        if (presetInvertDivider != null) {
            presetInvertDivider.setVisibility(!isPureMode && presetEnabled ? View.VISIBLE : View.GONE);
        }

        // 预设开启时隐藏整个莫奈入口，关闭预设后只恢复入口本身，不自动打开莫奈。
        View presetRow = v.findViewById(R.id.sheet_settings_preset_row);
        View presetDivider = v.findViewById(R.id.sheet_settings_preset_divider);
        View monetRow = v.findViewById(R.id.sheet_settings_monet_row);
        View monetDivider = v.findViewById(R.id.sheet_settings_monet_divider);
        if (presetRow != null) presetRow.setVisibility(visibility);
        if (presetDivider != null) presetDivider.setVisibility(visibility);
        if (monetRow != null) monetRow.setVisibility(!isPureMode && !presetEnabled ? View.VISIBLE : View.GONE);
        if (monetDivider != null) monetDivider.setVisibility(!isPureMode && !presetEnabled ? View.VISIBLE : View.GONE);

        // 莫奈二级选项卡片与标签
        View monetOptionsContainer = v.findViewById(R.id.sheet_settings_monet_options_container);
        View monetOptionsLabel = v.findViewById(R.id.sheet_settings_monet_options_label);
        View monetInvertRow = v.findViewById(R.id.sheet_settings_monet_invert_row);
        View monetInvertDivider = v.findViewById(R.id.sheet_settings_monet_invert_divider);
        if (isPureMode || presetEnabled) {
            if (monetOptionsContainer != null) monetOptionsContainer.setVisibility(View.GONE);
            if (monetOptionsLabel != null) monetOptionsLabel.setVisibility(View.GONE);
            if (monetInvertRow != null) monetInvertRow.setVisibility(View.GONE);
            if (monetInvertDivider != null) monetInvertDivider.setVisibility(View.GONE);
        } else {
            if (monetOptionsContainer != null) monetOptionsContainer.setVisibility(monetEnabled ? View.VISIBLE : View.GONE);
            if (monetOptionsLabel != null) monetOptionsLabel.setVisibility(monetEnabled ? View.VISIBLE : View.GONE);
            if (monetInvertRow != null) monetInvertRow.setVisibility(monetEnabled ? View.VISIBLE : View.GONE);
            if (monetInvertDivider != null) monetInvertDivider.setVisibility(monetEnabled ? View.VISIBLE : View.GONE);
        }

        // 4. 背景压暗蒙版
        View dimLabel = v.findViewById(R.id.sheet_settings_dim_label);
        View dimContainer = v.findViewById(R.id.sheet_settings_dim_container);
        if (dimLabel != null) dimLabel.setVisibility(visibility);
        if (dimContainer != null) dimContainer.setVisibility(visibility);

        // 5. 抽屉不透明度
        View opacityLabel = v.findViewById(R.id.sheet_settings_opacity_label);
        View opacityContainer = v.findViewById(R.id.sheet_settings_opacity_container);
        if (opacityLabel != null) opacityLabel.setVisibility(visibility);
        if (opacityContainer != null) opacityContainer.setVisibility(visibility);

        View presetInvertOptionsRow = v.findViewById(R.id.sheet_settings_preset_invert_row);
        if (presetInvertOptionsRow != null) {
            presetInvertOptionsRow.setVisibility(!isPureMode && presetEnabled ? View.VISIBLE : View.GONE);
        }
    }

    private void updatePresetPreview(View v, ConfigStore cfg) {
        if (v == null || cfg == null) return;
        TextView presetValue = v.findViewById(R.id.sheet_settings_preset_value);
        if (presetValue != null) {
            presetValue.setText(FixedColorPresets.get(cfg.getSheetPresetId()).name);
        }
        LinearLayout presetPreview = v.findViewById(R.id.sheet_settings_preset_preview);
        if (presetPreview != null) {
            PresetColorPicker.updatePreview(presetPreview, cfg.getSheetPresetId(), cfg.isSheetPresetReversed());
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        com.deepseekharness.app.gesture.CornerGesturePreview.addListener(cornerGestureListener);
        refreshCornerGestureState();
        syncActivityTitle(true);
        if (chromiumFlagsToggle != null) {
            boolean enabled = requireContext().getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE)
                    .getBoolean(Constants.KEY_CHROMIUM_FLAGS, false);
            chromiumFlagsToggle.setChecked(enabled, false, false);
        }
        if (getView() != null) {
            ConfigStore cfg = new ConfigStore(requireContext());
            syncAppearanceStates(getView(), cfg);
            updatePresetPreview(getView(), cfg);
            MonetEngine.applyToViewTree(getView(), MonetEngine.resolveCurrentPalette(requireContext()));
        }
    }

    @Override
    public void onPause() {
        com.deepseekharness.app.gesture.CornerGesturePreview.removeListener(cornerGestureListener);
        super.onPause();
    }

    @Override
    public void onDestroyView() {
        com.deepseekharness.app.gesture.CornerGesturePreview.removeListener(cornerGestureListener);
        cornerGestureToggle = null;
        cornerGestureStatus = null;
        if (chromiumFlagsToggle != null) chromiumFlagsToggle.setOnCheckedChangeListener(null);
        chromiumFlagsToggle = null;
        syncActivityTitle(false);
        styleValue = null;
        styleDots = null;
        specValue = null;
        super.onDestroyView();
    }

    private void syncActivityTitle(boolean isSubpage) {
        if (!isAdded()) return;
        TextView activityTitle = requireActivity().findViewById(R.id.app_title);
        if (activityTitle != null) {
            activityTitle.setText(isSubpage ? "快捷对话设置" : getString(R.string.nav_settings));
        }
    }

    // ==================== 1:1 对齐截图：原生悬浮下拉菜单 ====================

    private void showPaletteStyleDropdown(View anchor, ConfigStore cfg) {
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

        String current = cfg.getSheetPaletteStyle();
        int seedColor = MonetThemeHelper.getWallpaperSeedColor(context);

        showModernDropdown(anchor, styles, current, true, seedColor, key -> {
            cfg.setSheetPaletteStyle(key);
            if (styleValue != null) {
                styleValue.setText(styles.get(key));
            }
            if (styleDots != null) {
                updatePaletteStyleDots(styleDots, key, seedColor);
            }
            MonetThemeHelper.clearCache(context);
            QuickChatSheetActivity.refreshThemeFromConfig(context);
        });
    }

    private void showColorSpecDropdown(View anchor, ConfigStore cfg) {
        Map<String, String> specs = new LinkedHashMap<>();
        specs.put("spec_2025", "Material 3 Expressive 2025");
        specs.put("spec_2021", "Material 3 2021");

        String current = cfg.getSheetColorSpec();

        showModernDropdown(anchor, specs, current, false, 0, key -> {
            cfg.setSheetColorSpec(key);
            if (specValue != null) {
                specValue.setText(specs.get(key));
            }
            MonetThemeHelper.clearCache(requireContext());
            QuickChatSheetActivity.refreshThemeFromConfig(requireContext());
        });
    }

    private interface OnDropdownSelectedListener {
        void onSelected(String key);
    }

    /**
     * 1:1 像素复刻截图样式的悬浮下拉菜单：
     * - 圆角微阴影浮层 (bg_dropdown_popup)
     * - 点击即选、无全屏遮罩阻断
     * - 选中项主题色高亮，右侧带蓝色对号 ✓
     */
    private void showModernDropdown(View anchor, Map<String, String> items, String currentKey,
                                    boolean showPaletteDots, int seedColor,
                                    OnDropdownSelectedListener listener) {
        Context context = requireContext();
        PopupWindow popup = new PopupWindow(context);
        popup.setOutsideTouchable(true);
        popup.setFocusable(true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));

        // 浮层根容器：16dp 圆角卡片底，精细边框与微阴影
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        MonetEngine.PaletteInfo popupPalette = DshaPopupTheme.apply(context, root);
        root.setElevation(dp(context, 8));
        int padV = dp(context, 6);
        root.setPadding(0, padV, 0, padV);

        ScrollView scroll = new ScrollView(context);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout list = new LinearLayout(context);
        list.setOrientation(LinearLayout.VERTICAL);

        int minWidth = dp(context, 220);
        int itemHeight = dp(context, 48);

        for (Map.Entry<String, String> entry : items.entrySet()) {
            final String key = entry.getKey();
            final String title = entry.getValue();
            final boolean isSelected = key.equalsIgnoreCase(currentKey);

            LinearLayout item = new LinearLayout(context);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(context, 20), 0, dp(context, 16), 0);
            item.setMinimumHeight(itemHeight);
            item.setClickable(true);
            item.setFocusable(true);

            item.setBackground(DshaPopupTheme.itemBackground(
                    context, popupPalette.primaryColor, 12));

            // 选项文字：选中时强调色高亮且加粗，未选中时使用主题正文色
            TextView label = new TextView(context);
            label.setText(title);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            label.setTextColor(isSelected ? popupPalette.primaryColor : context.getColor(R.color.text));
            if (isSelected) {
                label.setTypeface(null, android.graphics.Typeface.BOLD);
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            label.setLayoutParams(lp);
            if (showPaletteDots) {
                boolean invert = ConfigStore.get(context).isSheetMonetInvert();
                int[] previewColors = getStylePreviewColors(key, seedColor, invert);
                View dotsView = createPaletteDotsView(context, previewColors);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                dlp.setMarginEnd(dp(context, 12));
                dotsView.setLayoutParams(dlp);
                item.addView(dotsView);
            }

            item.addView(label);

            // 选中项右侧蓝色对勾 ✓（1:1 对齐截图）
            if (isSelected) {
                ImageView check = new ImageView(context);
                check.setImageResource(R.drawable.ic_check_mini);
                check.setImageTintList(android.content.res.ColorStateList.valueOf(popupPalette.primaryColor));
                int checkSize = dp(context, 18);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(checkSize, checkSize);
                check.setLayoutParams(clp);
                item.addView(check);
            } else if (showPaletteDots) {
                View placeholder = new View(context);
                item.addView(placeholder, new LinearLayout.LayoutParams(dp(context, 18), dp(context, 18)));
            }

            item.setOnClickListener(v -> {
                popup.dismiss();
                if (listener != null) {
                    listener.onSelected(key);
                }
            });

            list.addView(item, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, itemHeight));
        }

        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        popup.setContentView(root);
        popup.setWidth(Math.max(minWidth, anchor.getWidth() / 2 + dp(context, 60)));
        popup.setHeight(ViewGroup.LayoutParams.WRAP_CONTENT);

        // 锚定在 anchor 视图的右侧下方弹出
        int xOffset = anchor.getWidth() - popup.getWidth() - dp(context, 8);
        popup.showAsDropDown(anchor, xOffset, dp(context, 2));
    }

    // ==================== 调色板预览辅助 ====================

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    public static String getPaletteStyleTitle(String style) {
        if (style == null) return "Tonal Spot";
        switch (style.toLowerCase()) {
            case "neutral": return "Neutral";
            case "vibrant": return "Vibrant";
            case "expressive": return "Expressive";
            case "rainbow": return "Rainbow";
            case "fruit_salad": return "Fruit Salad";
            case "monochrome": return "Monochrome";
            case "fidelity": return "Fidelity";
            case "tonal_spot":
            default:
                return "Tonal Spot";
        }
    }

    public static String getColorSpecTitle(String spec) {
        if ("spec_2021".equalsIgnoreCase(spec)) {
            return "Material 3 2021";
        }
        return "Material 3 Expressive 2025";
    }

    public static int[] getStylePreviewColors(String style, int seedColor) {
        return getStylePreviewColors(style, seedColor, false);
    }

    public static int[] getStylePreviewColors(String style, int seedColor, boolean invertColors) {
        float[] hsl = new float[3];
        ColorUtils.colorToHSL(seedColor, hsl);
        float h = hsl[0];
        String s = style != null ? style.toLowerCase() : "tonal_spot";
        int[] result;
        switch (s) {
            case "neutral":
                result = new int[]{
                        ColorUtils.HSLToColor(new float[]{h, 0.12f, 0.45f}),
                        ColorUtils.HSLToColor(new float[]{h, 0.08f, 0.72f}),
                        ColorUtils.HSLToColor(new float[]{(h + 15f) % 360f, 0.18f, 0.85f})
                };
                break;
            case "vibrant":
                result = new int[]{
                        ColorUtils.HSLToColor(new float[]{h, 0.95f, 0.48f}),
                        ColorUtils.HSLToColor(new float[]{h, 0.65f, 0.72f}),
                        ColorUtils.HSLToColor(new float[]{(h + 50f) % 360f, 0.75f, 0.85f})
                };
                break;
            case "expressive":
                float eh = (h + 120f) % 360f;
                result = new int[]{
                        ColorUtils.HSLToColor(new float[]{eh, 0.85f, 0.42f}),
                        ColorUtils.HSLToColor(new float[]{eh, 0.45f, 0.72f}),
                        ColorUtils.HSLToColor(new float[]{(eh + 120f) % 360f, 0.55f, 0.85f})
                };
                break;
            case "rainbow":
                result = new int[]{
                        ColorUtils.HSLToColor(new float[]{h, 0.85f, 0.45f}),
                        ColorUtils.HSLToColor(new float[]{(h + 30f) % 360f, 0.35f, 0.72f}),
                        ColorUtils.HSLToColor(new float[]{(h + 300f) % 360f, 0.65f, 0.85f})
                };
                break;
            case "fruit_salad":
                float fh = (h - 50f + 360f) % 360f;
                result = new int[]{
                        ColorUtils.HSLToColor(new float[]{fh, 0.85f, 0.40f}),
                        ColorUtils.HSLToColor(new float[]{fh, 0.45f, 0.72f}),
                        ColorUtils.HSLToColor(new float[]{(fh + 70f) % 360f, 0.55f, 0.85f})
                };
                break;
            case "monochrome":
                result = new int[]{
                        Color.parseColor("#1E293B"),
                        Color.parseColor("#64748B"),
                        Color.parseColor("#94A3B8")
                };
                break;
            case "fidelity":
                result = new int[]{
                        ColorUtils.HSLToColor(new float[]{h, 0.85f, 0.45f}),
                        ColorUtils.HSLToColor(new float[]{h, 0.45f, 0.72f}),
                        ColorUtils.HSLToColor(new float[]{(h + 180f) % 360f, 0.65f, 0.48f})
                };
                break;
            case "content":
                result = new int[]{
                        ColorUtils.HSLToColor(new float[]{h, Math.min(1.0f, hsl[1] * 1.1f), 0.46f}),
                        ColorUtils.HSLToColor(new float[]{h, Math.min(1.0f, hsl[1] * 0.7f), 0.72f}),
                        ColorUtils.HSLToColor(new float[]{(h + 30f) % 360f, Math.min(1.0f, hsl[1] * 0.8f), 0.85f})
                };
                break;
            case "tonal_spot":
            default:
                result = new int[]{
                        ColorUtils.HSLToColor(new float[]{h, 0.75f, 0.45f}),
                        ColorUtils.HSLToColor(new float[]{h, 0.35f, 0.72f}),
                        ColorUtils.HSLToColor(new float[]{(h + 60f) % 360f, 0.45f, 0.85f})
                };
                break;
        }

        // 打开莫奈取反时，将 3 个主色的顺序彻底倒过来 (Color 2 与 Color 0 互换)
        if (invertColors && result != null && result.length == 3) {
            return new int[]{result[2], result[1], result[0]};
        }
        return result;
    }

    private static View createPaletteDotsView(Context context, int[] colors) {
        LinearLayout dots = new LinearLayout(context);
        dots.setOrientation(LinearLayout.HORIZONTAL);
        dots.setGravity(Gravity.CENTER_VERTICAL);
        int size = dp(context, 8);
        int gap = dp(context, 4);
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

    private void updatePaletteStyleDots(LinearLayout dotsContainer, String style, int seedColor) {
        if (dotsContainer == null || getContext() == null) return;
        dotsContainer.removeAllViews();
        boolean invert = ConfigStore.get(getContext()).isSheetMonetInvert();
        int[] colors = getStylePreviewColors(style, seedColor, invert);
        dotsContainer.addView(createPaletteDotsView(getContext(), colors));
    }
}
