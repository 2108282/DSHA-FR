package com.deepseekharness.app.ui.contract;

public interface ConfigActions {
    void onSaveTaskset(String taskset);
    void onToggleRestrictedRoot(boolean enabled);
    void onToggleConfirmShell(boolean enabled);
    void onToggleStorageGlobalMount(boolean enabled);
    void onReleaseStorageTempMount();
    void onToggleIdleFreeze(boolean enabled);
    void onToggleSensors(boolean enabled);
    void onToggleLocation(boolean enabled);
    void onBack();
    void onOpenAllFilesSettings();
    void onOpenA11ySettings();
    void onCheckRootClick();
    void onToggleBlockGuardActive(boolean enabled);
    void onToggleBlockGuardGlobal(boolean enabled);
    void onTestFreeze();
    void onTestWake();
    void onViewFreezeLog();
    void onDeleteFreezeLog();
    void onOpenFreezeLogLocation();
    void onOpenFreezeWhitelistLocation();
    void onOpenExactAlarmSettings();
    void onGrantExactAlarmWithRoot();
}
