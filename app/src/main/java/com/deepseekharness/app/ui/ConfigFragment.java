package com.deepseekharness.app.ui;

import android.Manifest;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;
import com.deepseekharness.app.util.ToastHelper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import com.deepseekharness.app.R;
import com.deepseekharness.app.core.ExactAlarmPolicy;
import com.deepseekharness.app.core.FreezeLogTimeline;
import com.deepseekharness.app.ui.contract.ConfigActions;
import com.deepseekharness.app.ui.contract.ConfigPresenter;
import com.deepseekharness.app.ui.contract.ConfigUiState;

/**
 * 详细配置二级页：1:1 像素级 Skia 现代卡片设计 (ModernCardView + DshaToggle)，纯渲染与契约驱动。
 */
public class ConfigFragment extends Fragment implements ConfigPresenter.ViewCallback {

    private ConfigPresenter presenter;
    private ConfigActions actions;

    private EditText tasksetInput;
    private Button tasksetSaveBtn;

    private DshaToggle restrictedRootToggle;
    private TextView restrictedRootStatus;
    private View restrictedRootRow;
    private androidx.appcompat.app.AlertDialog rootModeDialog;
    private DshaToggle confirmShellToggle;
    private DshaToggle storageGlobalToggle;
    private TextView storageStatusText;
    private View storageTempBar;
    private Button btnStorageRelease;
    private androidx.appcompat.app.AlertDialog storageConfirmDialog;
    private DshaToggle idleFreezeToggle;
    private DshaToggle sensorsToggle;
    private DshaToggle locationToggle;
    private DshaToggle blockGuardActiveToggle;
    private DshaToggle blockGuardGlobalToggle;
    private TextView blockGuardStatusText;
    private View blockGuardDotView;

    private View translateBtn;
    private View allFilesBtn;
    private TextView allFilesStatusText;
    private TextView rootStatusView;
    private Button rootAuthBtn;
    private View a11yBtn;
    private TextView a11yStatusText;

    private View freezeDotView;
    private TextView freezeStatusText;
    private Button btnTestFreeze;
    private Button btnTestWake;
    private View exactAlarmDotView;
    private TextView exactAlarmBadgeText;
    private TextView exactAlarmStatusText;
    private Button btnExactAlarmSettings;
    private Button btnExactAlarmRoot;
    private View btnViewFreezeLog;
    private androidx.appcompat.app.AlertDialog freezeLogDialog;
    private View btnFreezeWhitelist;
    private androidx.appcompat.app.AlertDialog freezeActionDialog;
    private View freezeLogRoot;
    private Button freezeLogDelete;
    private Button freezeLogLocation;

    private boolean isBinding = false;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_config, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        presenter = new ConfigPresenter(requireActivity(), this);
        actions = presenter;

        // 1. CPU 调度核心绑定（常驻展开 + 独立保存按钮）
        tasksetInput = view.findViewById(R.id.config_taskset);
        tasksetSaveBtn = view.findViewById(R.id.config_taskset_save);
        if (tasksetSaveBtn != null) {
            tasksetSaveBtn.setOnClickListener(v -> {
                if (actions != null && tasksetInput != null) {
                    actions.onSaveTaskset(tasksetInput.getText().toString());
                }
            });
        }

        // 2. 独立开关与整行联动 (DshaToggle 纯 Skia 自绘)
        restrictedRootToggle = view.findViewById(R.id.config_toggle_restricted_root);
        restrictedRootStatus = view.findViewById(R.id.config_restricted_root_status);
        restrictedRootRow = view.findViewById(R.id.config_row_restricted_root);
        restrictedRootRow.setEnabled(false);
        // 开关语义：关闭（OFF）= 受限 Root（默认），打开（ON）= 完整 Root。
        restrictedRootToggle.setChecked(false, false, false);
        restrictedRootToggle.setOnCheckedChangeListener((toggle, checked) -> {
            if (isBinding || actions == null) return;
            // 在确认和落盘前，保留已经保存的值。
            restrictedRootToggle.setChecked(!checked, false, false);
            if (checked) confirmEnableFullRoot();
            else actions.onToggleRestrictedRoot(true);
        });
        restrictedRootRow.setOnClickListener(v -> {
            if (restrictedRootToggle.isEnabled()) restrictedRootToggle.toggle();
            else if (actions != null) actions.onToggleRestrictedRoot(true);
        });

        confirmShellToggle = view.findViewById(R.id.config_toggle_confirm_shell);
        if (confirmShellToggle != null) {
            confirmShellToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                if (isBinding) return;
                actions.onToggleConfirmShell(isChecked);
            });
            View row = view.findViewById(R.id.config_row_confirm_shell);
            if (row != null) row.setOnClickListener(v -> confirmShellToggle.toggle());
        }

        storageGlobalToggle = view.findViewById(R.id.config_toggle_storage_global);
        storageStatusText = view.findViewById(R.id.config_storage_status);
        storageTempBar = view.findViewById(R.id.config_storage_temp_bar);
        btnStorageRelease = view.findViewById(R.id.config_btn_storage_release);
        if (storageGlobalToggle != null) {
            storageGlobalToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                if (isBinding) return;
                if (isChecked) {
                    isBinding = true;
                    storageGlobalToggle.setChecked(false, false, false);
                    isBinding = false;
                    confirmEnableStorageGlobalMount();
                } else {
                    actions.onToggleStorageGlobalMount(false);
                }
            });
            View row = view.findViewById(R.id.config_row_storage_global);
            if (row != null) row.setOnClickListener(v -> storageGlobalToggle.toggle());
        }
        if (btnStorageRelease != null) {
            btnStorageRelease.setOnClickListener(v -> {
                if (actions != null) actions.onReleaseStorageTempMount();
            });
        }

        idleFreezeToggle = view.findViewById(R.id.config_toggle_idle_freeze);
        if (idleFreezeToggle != null) {
            idleFreezeToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                if (isBinding) return;
                actions.onToggleIdleFreeze(isChecked);
            });
            View row = view.findViewById(R.id.config_row_idle_freeze);
            if (row != null) row.setOnClickListener(v -> idleFreezeToggle.toggle());
        }

        sensorsToggle = view.findViewById(R.id.config_toggle_sensors);
        if (sensorsToggle != null) {
            sensorsToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                if (isBinding) return;
                actions.onToggleSensors(isChecked);
            });
            View row = view.findViewById(R.id.config_row_sensors);
            if (row != null) row.setOnClickListener(v -> sensorsToggle.toggle());
        }

        locationToggle = view.findViewById(R.id.config_toggle_location);
        if (locationToggle != null) {
            locationToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                if (isBinding) return;
                actions.onToggleLocation(isChecked);
            });
            View row = view.findViewById(R.id.config_row_location);
            if (row != null) row.setOnClickListener(v -> locationToggle.toggle());
        }

        // 容器权限：物理块设备防砖隔离即时控制 (临时开关)
        blockGuardActiveToggle = view.findViewById(R.id.config_toggle_block_guard_active);
        if (blockGuardActiveToggle != null) {
            blockGuardActiveToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                if (isBinding) return;
                actions.onToggleBlockGuardActive(isChecked);
            });
            View row = view.findViewById(R.id.config_row_block_guard_active);
            if (row != null) row.setOnClickListener(v -> blockGuardActiveToggle.toggle());
        }

        // 容器权限：全局穿透隔离 (整机生效开关)
        blockGuardGlobalToggle = view.findViewById(R.id.config_toggle_block_guard_global);
        if (blockGuardGlobalToggle != null) {
            blockGuardGlobalToggle.setOnCheckedChangeListener((toggle, isChecked) -> {
                if (isBinding) return;
                actions.onToggleBlockGuardGlobal(isChecked);
            });
            View row = view.findViewById(R.id.config_row_block_guard_global);
            if (row != null) row.setOnClickListener(v -> blockGuardGlobalToggle.toggle());
        }

        blockGuardStatusText = view.findViewById(R.id.config_block_guard_status);
        blockGuardDotView = view.findViewById(R.id.config_block_guard_dot);

        // 3. 扩展功能与系统保活权限入口
        translateBtn = view.findViewById(R.id.config_translate);
        allFilesBtn = view.findViewById(R.id.config_all_files);
        allFilesStatusText = view.findViewById(R.id.config_all_files_status);
        rootStatusView = view.findViewById(R.id.config_root_status);
        rootAuthBtn = view.findViewById(R.id.config_root_auth);
        a11yBtn = view.findViewById(R.id.config_a11y);
        a11yStatusText = view.findViewById(R.id.config_a11y_status);

        freezeDotView = view.findViewById(R.id.config_freeze_dot);
        freezeStatusText = view.findViewById(R.id.config_freeze_status);
        btnTestFreeze = view.findViewById(R.id.config_btn_test_freeze);
        btnTestWake = view.findViewById(R.id.config_btn_test_wake);
        exactAlarmDotView = view.findViewById(R.id.config_exact_alarm_dot);
        exactAlarmBadgeText = view.findViewById(R.id.config_exact_alarm_badge);
        exactAlarmStatusText = view.findViewById(R.id.config_exact_alarm_status);
        btnExactAlarmSettings = view.findViewById(R.id.config_btn_exact_alarm_settings);
        btnExactAlarmRoot = view.findViewById(R.id.config_btn_exact_alarm_root);
        btnViewFreezeLog = view.findViewById(R.id.config_btn_view_freeze_log);
        btnFreezeWhitelist = view.findViewById(R.id.config_btn_freeze_whitelist);

        if (allFilesBtn != null) allFilesBtn.setOnClickListener(v -> actions.onOpenAllFilesSettings());
        if (rootAuthBtn != null) rootAuthBtn.setOnClickListener(v -> actions.onCheckRootClick());
        a11yBtn.setOnClickListener(v -> actions.onOpenA11ySettings());

        if (btnTestFreeze != null) btnTestFreeze.setOnClickListener(v -> actions.onTestFreeze());
        if (btnTestWake != null) btnTestWake.setOnClickListener(v -> actions.onTestWake());
        if (btnExactAlarmSettings != null) btnExactAlarmSettings.setOnClickListener(v -> actions.onOpenExactAlarmSettings());
        if (btnExactAlarmRoot != null) btnExactAlarmRoot.setOnClickListener(v -> actions.onGrantExactAlarmWithRoot());
        if (btnViewFreezeLog != null) btnViewFreezeLog.setOnClickListener(v -> actions.onViewFreezeLog());
        if (btnFreezeWhitelist != null) btnFreezeWhitelist.setOnClickListener(v -> actions.onOpenFreezeWhitelistLocation());

        translateBtn.setOnClickListener(v ->
                ToastHelper.makeText(requireContext(), "插件市场翻译组件已内置，后续版本开放自定义模型接口", Toast.LENGTH_SHORT).show());

        MonetEngine.PaletteInfo palette = MonetEngine.resolveCurrentPalette(requireContext());
        MonetEngine.applyToViewTree(view, palette);

        presenter.init();
    }

    @Override
    public void onResume() {
        super.onResume();
        syncActivityTitle(true);
        if (getView() != null) {
            MonetEngine.applyToViewTree(getView(), MonetEngine.resolveCurrentPalette(requireContext()));
        }
        if (freezeLogRoot != null) {
            MonetEngine.applyToViewTree(freezeLogRoot, MonetEngine.resolveCurrentPalette(requireContext()));
        }
        if (presenter != null) {
            presenter.refreshState();
            presenter.refreshStorageStatus();
        }
    }

    @Override
    public void onDestroyView() {
        syncActivityTitle(false);
        if (rootModeDialog != null) rootModeDialog.dismiss();
        rootModeDialog = null;
        if (restrictedRootToggle != null) restrictedRootToggle.setOnCheckedChangeListener(null);
        restrictedRootToggle = null;
        restrictedRootStatus = null;
        restrictedRootRow = null;
        if (confirmShellToggle != null) confirmShellToggle.setOnCheckedChangeListener(null);
        if (storageGlobalToggle != null) storageGlobalToggle.setOnCheckedChangeListener(null);
        if (idleFreezeToggle != null) idleFreezeToggle.setOnCheckedChangeListener(null);
        if (sensorsToggle != null) sensorsToggle.setOnCheckedChangeListener(null);
        if (locationToggle != null) locationToggle.setOnCheckedChangeListener(null);

        if (presenter != null) presenter.dispose();
        if (freezeLogDialog != null) freezeLogDialog.dismiss();
        freezeLogDialog = null;
        if (freezeActionDialog != null) freezeActionDialog.dismiss();
        freezeActionDialog = null;
        if (storageConfirmDialog != null) storageConfirmDialog.dismiss();
        storageConfirmDialog = null;
        freezeLogRoot = null;
        freezeLogDelete = null;
        freezeLogLocation = null;
        btnFreezeWhitelist = null;
        presenter = null;
        actions = null;
        tasksetInput = null;
        tasksetSaveBtn = null;
        confirmShellToggle = null;
        storageGlobalToggle = null;
        storageStatusText = null;
        storageTempBar = null;
        btnStorageRelease = null;
        idleFreezeToggle = null;
        sensorsToggle = null;
        locationToggle = null;
        translateBtn = null;
        allFilesBtn = null;
        allFilesStatusText = null;
        rootStatusView = null;
        rootAuthBtn = null;
        a11yBtn = null;
        a11yStatusText = null;
        freezeDotView = null;
        freezeStatusText = null;
        btnTestFreeze = null;
        btnTestWake = null;
        exactAlarmDotView = null;
        exactAlarmBadgeText = null;
        exactAlarmStatusText = null;
        btnExactAlarmSettings = null;
        btnExactAlarmRoot = null;
        btnViewFreezeLog = null;
        super.onDestroyView();
    }

    private void syncActivityTitle(boolean isSubpage) {
        if (!isAdded()) return;
        TextView activityTitle = requireActivity().findViewById(R.id.app_title);
        if (activityTitle != null) {
            activityTitle.setText(isSubpage ? "详细配置" : getString(R.string.nav_settings));
        }
    }

    @Override
    public void onRender(ConfigUiState state) {
        if (!isAdded() || getView() == null) return;

        isBinding = true;
        if (tasksetInput != null && !tasksetInput.hasFocus()) tasksetInput.setText(state.taskset);

        if (restrictedRootToggle != null) {
            restrictedRootRow.setEnabled(!state.rootModeBusy);
            restrictedRootToggle.setEnabled(!state.rootModeBusy && state.restrictedRoot != null);
            restrictedRootToggle.setVisibility(!state.rootModeBusy && state.restrictedRoot == null
                    ? View.INVISIBLE : View.VISIBLE);
            restrictedRootToggle.setChecked(Boolean.FALSE.equals(state.restrictedRoot), false, false);
            restrictedRootStatus.setText(state.rootModeBusy ? "正在保存设置…"
                    : state.restrictedRoot == null ? "设置不可读，点击此行恢复受限 Root"
                    : "修改后重启核心生效");
        }
        if (confirmShellToggle != null && confirmShellToggle.isChecked() != state.isConfirmShell) {
            confirmShellToggle.setChecked(state.isConfirmShell, false, false);
        }
        if (storageGlobalToggle != null && storageGlobalToggle.isChecked() != state.isStorageGlobalMount) {
            storageGlobalToggle.setChecked(state.isStorageGlobalMount, false, false);
        }
        if (idleFreezeToggle != null && idleFreezeToggle.isChecked() != state.isIdleFreeze) {
            idleFreezeToggle.setChecked(state.isIdleFreeze, false, false);
        }
        if (sensorsToggle != null && sensorsToggle.isChecked() != state.isCapSensors) {
            sensorsToggle.setChecked(state.isCapSensors, false, false);
        }
        if (locationToggle != null && locationToggle.isChecked() != state.isCapLocation) {
            locationToggle.setChecked(state.isCapLocation, false, false);
        }
        if (blockGuardActiveToggle != null && blockGuardActiveToggle.isChecked() != state.isBlockGuardActive) {
            blockGuardActiveToggle.setChecked(state.isBlockGuardActive, false, false);
        }
        if (blockGuardGlobalToggle != null && blockGuardGlobalToggle.isChecked() != state.isBlockGuardGlobal) {
            blockGuardGlobalToggle.setChecked(state.isBlockGuardGlobal, false, false);
        }
        isBinding = false;

        if (storageGlobalToggle != null) {
            storageGlobalToggle.setEnabled(!state.storageBusy);
        }
        if (storageStatusText != null && state.storageStatusText != null) {
            storageStatusText.setText(state.storageStatusText);
        }
        if (storageTempBar != null) {
            storageTempBar.setVisibility(state.showStorageReleaseButton ? View.VISIBLE : View.GONE);
        }
        if (btnStorageRelease != null) {
            btnStorageRelease.setEnabled(!state.storageBusy);
        }

        if (allFilesStatusText != null) allFilesStatusText.setText(state.allFilesStatusText);
        if (blockGuardStatusText != null && state.blockGuardStatusText != null) {
            blockGuardStatusText.setText(state.blockGuardStatusText);
        }
        if (blockGuardDotView != null) {
            blockGuardDotView.setBackgroundResource(state.isBlockGuardActive ? R.drawable.dot_active : R.drawable.dot_inactive);
        }
        if (a11yStatusText != null) a11yStatusText.setText(state.a11yStatusText);
        if (rootStatusView != null && state.rootStatusText != null) {
            rootStatusView.setText(state.rootStatusText);
        }

        if (freezeStatusText != null && state.freezeStatusText != null) {
            freezeStatusText.setText(state.freezeStatusText);
        }
        if (freezeDotView != null) {
            if (state.freezeStateCode == 1) {
                freezeDotView.setBackgroundResource(R.drawable.dot_warn);
            } else if (state.freezeStateCode == 0) {
                freezeDotView.setBackgroundResource(R.drawable.dot_active);
            } else {
                freezeDotView.setBackgroundResource(R.drawable.dot_inactive);
            }
        }

        if (exactAlarmDotView != null) {
            exactAlarmDotView.setBackgroundResource(state.exactAlarmGranted ? R.drawable.dot_active : R.drawable.dot_warn);
        }
        if (exactAlarmBadgeText != null) {
            exactAlarmBadgeText.setText(ExactAlarmPolicy.badgeText(state.exactAlarmGranted));
            int badgeBgColor = requireContext().getColor(state.exactAlarmGranted
                    ? R.color.m3_success_container : R.color.m3_warning_container);
            int badgeTextColor = requireContext().getColor(state.exactAlarmGranted
                    ? R.color.m3_on_success_container : R.color.m3_on_warning_container);
            android.graphics.drawable.GradientDrawable pill = new android.graphics.drawable.GradientDrawable();
            pill.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
            pill.setCornerRadius(999f * getResources().getDisplayMetrics().density);
            pill.setColor(badgeBgColor);
            exactAlarmBadgeText.setBackground(pill);
            exactAlarmBadgeText.setTextColor(badgeTextColor);
        }
        if (exactAlarmStatusText != null && state.exactAlarmStatusText != null) {
            exactAlarmStatusText.setText(state.exactAlarmStatusText);
        }
        if (btnExactAlarmSettings != null) {
            btnExactAlarmSettings.setText(ExactAlarmPolicy.settingsButtonText(state.exactAlarmGranted));
        }
        if (btnExactAlarmRoot != null) {
            btnExactAlarmRoot.setVisibility(state.exactAlarmGranted ? View.GONE : View.VISIBLE);
        }
    }

    @Override
    public void onFreezeTestBusy(boolean busy) {
        if (btnTestFreeze != null) btnTestFreeze.setEnabled(!busy);
        if (btnTestWake != null) btnTestWake.setEnabled(!busy);
    }

    @Override
    public void onExactAlarmBusy(boolean busy) {
        if (btnExactAlarmSettings != null) btnExactAlarmSettings.setEnabled(!busy);
        if (btnExactAlarmRoot != null) {
            btnExactAlarmRoot.setEnabled(!busy);
            btnExactAlarmRoot.setText(busy ? "授权中…" : "Root 兜底授权");
        }
    }

    @Override
    public void onFreezeLogBusy(boolean busy) {
        if (btnViewFreezeLog != null) {
            btnViewFreezeLog.setEnabled(!busy);
            btnViewFreezeLog.setAlpha(busy ? 0.55f : 1f);
        }
        if (freezeLogDelete != null) freezeLogDelete.setEnabled(!busy);
        if (freezeLogLocation != null) freezeLogLocation.setEnabled(!busy);
    }

    @Override
    public void onShowFreezeLog(FreezeLogTimeline log) {
        if (!isAdded() || getView() == null) return;
        if (freezeLogDialog != null) freezeLogDialog.dismiss();
        View root = getLayoutInflater().inflate(R.layout.dialog_freeze_log, null);
        MonetEngine.PaletteInfo palette = MonetEngine.resolveCurrentPalette(requireContext());
        android.view.WindowMetrics metrics = requireActivity().getWindowManager().getCurrentWindowMetrics();
        android.graphics.Rect bounds = metrics.getBounds();
        android.graphics.Insets bars = metrics.getWindowInsets()
                .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars());
        android.util.DisplayMetrics display = getResources().getDisplayMetrics();
        int availableWidth = bounds.width() - bars.left - bars.right;
        int availableHeight = bounds.height() - bars.top - bars.bottom;
        if (availableWidth <= 0) availableWidth = display.widthPixels;
        if (availableHeight <= 0) availableHeight = display.heightPixels;
        float fontScale = getResources().getConfiguration().fontScale;
        FreezeLogDialogLayout.Spec layoutSpec = FreezeLogDialogLayout.resolve(
                availableWidth, availableHeight, display.density, fontScale);
        FreezeLogAdapter.bind(root, log, palette.primaryColor);
        FreezeLogAdapter.applyLayout(root, layoutSpec);
        Button delete = root.findViewById(R.id.freeze_log_delete);
        Button location = root.findViewById(R.id.freeze_log_location);
        Button close = root.findViewById(R.id.freeze_log_close);
        androidx.appcompat.app.AlertDialog dialog = new DshaDialogBuilder(requireContext())
                .setPreferredHeight(layoutSpec.dialogHeightPx)
                .setView(root)
                .create();
        freezeLogDialog = dialog;
        freezeLogRoot = root;
        freezeLogDelete = delete;
        freezeLogLocation = location;
        delete.setOnClickListener(v -> confirmFreezeLogDeletion());
        location.setOnClickListener(v -> { if (actions != null) actions.onOpenFreezeLogLocation(); });
        close.setOnClickListener(v -> dialog.dismiss());
        dialog.setOnDismissListener(ignored -> {
            if (freezeLogDialog == dialog) {
                freezeLogDialog = null;
                freezeLogRoot = null;
                freezeLogDelete = null;
                freezeLogLocation = null;
            }
        });
        MonetEngine.applyToViewTree(root, palette);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setGravity(android.view.Gravity.CENTER);
            dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void confirmFreezeLogDeletion() {
        if (!isAdded() || actions == null || freezeActionDialog != null) return;
        View root = getLayoutInflater().inflate(R.layout.dialog_confirm_action, null);
        ((TextView) root.findViewById(R.id.dialogActionTitle)).setText("删除冻结日志？");
        ((TextView) root.findViewById(R.id.dialogActionMessage)).setText(
                "现有日志记录将被删除，无法恢复。冻结守护继续运行，后续检查会重新生成日志。");
        Button confirm = root.findViewById(R.id.btnActionConfirm);
        confirm.setText("确认删除");
        androidx.appcompat.app.AlertDialog dialog = new DshaDialogBuilder(requireContext()).setView(root).create();
        freezeActionDialog = dialog;
        confirm.setOnClickListener(v -> {
            dialog.dismiss();
            if (actions != null) actions.onDeleteFreezeLog();
        });
        root.findViewById(R.id.btnActionCancel).setOnClickListener(v -> dialog.dismiss());
        dialog.setOnDismissListener(ignored -> { if (freezeActionDialog == dialog) freezeActionDialog = null; });
        MonetEngine.applyToViewTree(root, MonetEngine.resolveCurrentPalette(requireContext()));
        dialog.show();
    }

    private void confirmEnableFullRoot() {
        if (!isAdded() || actions == null || rootModeDialog != null) return;
        View root = getLayoutInflater().inflate(R.layout.dialog_confirm_action, null);
        ((TextView) root.findViewById(R.id.dialogActionTitle)).setText("开启完整 Root？");
        ((TextView) root.findViewById(R.id.dialogActionMessage)).setText(
                "下次启动 DSH 时将关闭代执行窗口，开启完整 Root 并切换为弱拦截审批。"
                        + "所有拦截设置都有被绕过的风险。设置会持久化保存，重启手机或 DSH 不会自动重置回受限 Root。"
                        + "请只在信任运行环境时开启。不会自动重启 DSH 或手机。");
        Button confirm = root.findViewById(R.id.btnActionConfirm);
        confirm.setText("确认开启");
        confirm.setFilterTouchesWhenObscured(true);
        ((Button) root.findViewById(R.id.btnActionCancel)).setText("取消");
        androidx.appcompat.app.AlertDialog dialog = new DshaDialogBuilder(requireContext()).setView(root).create();
        rootModeDialog = dialog;
        confirm.setOnClickListener(v -> {
            dialog.dismiss();
            if (actions != null) actions.onToggleRestrictedRoot(false);
        });
        root.findViewById(R.id.btnActionCancel).setOnClickListener(v -> dialog.dismiss());
        dialog.setOnDismissListener(ignored -> {
            if (rootModeDialog == dialog) rootModeDialog = null;
        });
        MonetEngine.applyToViewTree(root, MonetEngine.resolveCurrentPalette(requireContext()));
        dialog.show();
    }

    private void confirmEnableStorageGlobalMount() {
        if (!isAdded() || actions == null || storageConfirmDialog != null) return;
        View root = getLayoutInflater().inflate(R.layout.dialog_confirm_action, null);
        ((TextView) root.findViewById(R.id.dialogActionTitle)).setText("开启全局挂载共享存储？");
        ((TextView) root.findViewById(R.id.dialogActionMessage)).setText(
                "开启后，容器将持续挂载完整手机共享存储（/mnt/手机存储），不再按次申请 10 分钟临时授权。\n\n"
                        + "智能体在容器内可直接读写手机相册、下载与文档等公共目录，仅建议在明确信任当前任务环境时开启。");
        Button confirm = root.findViewById(R.id.btnActionConfirm);
        confirm.setText("确认开启");
        ((Button) root.findViewById(R.id.btnActionCancel)).setText("取消");
        androidx.appcompat.app.AlertDialog dialog = new DshaDialogBuilder(requireContext()).setView(root).create();
        storageConfirmDialog = dialog;
        confirm.setOnClickListener(v -> {
            dialog.dismiss();
            if (actions != null) actions.onToggleStorageGlobalMount(true);
        });
        root.findViewById(R.id.btnActionCancel).setOnClickListener(v -> dialog.dismiss());
        dialog.setOnDismissListener(ignored -> {
            if (storageConfirmDialog == dialog) storageConfirmDialog = null;
        });
        MonetEngine.applyToViewTree(root, MonetEngine.resolveCurrentPalette(requireContext()));
        dialog.show();
    }

    @Override
    public void onFreezeLogDeleted() {
        if (freezeLogRoot != null) {
            FreezeLogAdapter.bind(freezeLogRoot, new FreezeLogTimeline("日志已删除，后续检查会重新生成。"),
                    MonetEngine.resolveCurrentPalette(requireContext()).primaryColor);
        }
    }

    @Override
    public void onFreezeWhitelistBusy(boolean busy) {
        if (btnFreezeWhitelist != null) {
            btnFreezeWhitelist.setEnabled(!busy);
            btnFreezeWhitelist.setAlpha(busy ? 0.55f : 1f);
        }
    }

    @Override
    public void onOpenFreezeLocation(String path) {
        onOpenFreezeLocation(path, true);
    }

    @Override
    public void onOpenFreezeLocation(String path, boolean exists) {
        if (!isAdded() || getView() == null) return;
        boolean whitelist = com.deepseekharness.app.core.FreezeWhitelistRepository.PATH.equals(path);
        if (whitelist && com.deepseekharness.app.util.RootFileLocation.open(requireContext(), path)) return;
        // 外部应用接受 Intent 不等于它有权限读取 Root 目录。先展示可复制的实际位置。
        View root = getLayoutInflater().inflate(R.layout.dialog_confirm_action, null);
        ((TextView) root.findViewById(R.id.dialogActionTitle)).setText(whitelist ? "白名单位置" : "冻结日志位置");
        TextView message = root.findViewById(R.id.dialogActionMessage);
        message.setTextIsSelectable(true);
        String detail;
        if (whitelist) {
            detail = "\n\n请使用已授权 Root 的文件管理器访问。白名单规则示例和教程保存在同目录《冻结白名单教程.md》。";
        } else if (exists) {
            detail = "\n\n请使用已授权 Root 的文件管理器访问。文件位于 Root 目录，系统自带文件管理器可能无权打开。";
        } else {
            detail = "\n\n当前日志文件尚未生成（或已被删除），后续冻结检查写入时会在此路径自动重建。";
        }
        message.setText(path + detail);
        Button copy = root.findViewById(R.id.btnActionConfirm);
        copy.setText("复制路径");
        Button secondary = root.findViewById(R.id.btnActionCancel);
        boolean allowExternalOpen = !whitelist && exists;
        secondary.setText(allowExternalOpen ? "外部打开" : "关闭");
        androidx.appcompat.app.AlertDialog dialog = new DshaDialogBuilder(requireContext()).setView(root).create();
        if (freezeActionDialog != null) freezeActionDialog.dismiss();
        freezeActionDialog = dialog;
        copy.setOnClickListener(v -> {
            android.content.ClipboardManager clipboard = (android.content.ClipboardManager) requireContext().getSystemService(android.content.Context.CLIPBOARD_SERVICE);
            if (clipboard != null) clipboard.setPrimaryClip(android.content.ClipData.newPlainText("文件路径", path));
            ToastHelper.show(requireContext(), "路径已复制");
            dialog.dismiss();
        });
        secondary.setOnClickListener(v -> {
            if (!allowExternalOpen) dialog.dismiss();
            else if (!com.deepseekharness.app.util.RootFileLocation.open(requireContext(), path)) {
                ToastHelper.show(requireContext(), "无法调用外部应用，请复制路径");
            }
        });
        dialog.setOnDismissListener(ignored -> { if (freezeActionDialog == dialog) freezeActionDialog = null; });
        MonetEngine.applyToViewTree(root, MonetEngine.resolveCurrentPalette(requireContext()));
        dialog.show();
    }

    @Override
    public void onGoBack() {
        getParentFragmentManager().popBackStack();
    }

    @Override
    public void onRequestLocationPermission() {
        requestPermissions(new String[]{
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
        }, 104);
    }
}
