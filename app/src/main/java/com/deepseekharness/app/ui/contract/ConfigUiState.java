package com.deepseekharness.app.ui.contract;

public class ConfigUiState {
    public final String port;
    public final String taskset;
    public final boolean isConfirmShell;
    public final Boolean restrictedRoot;
    public final boolean rootModeBusy;
    public final boolean isStorageGlobalMount;
    public final String storageStatusText;
    public final boolean showStorageReleaseButton;
    public final boolean storageBusy;
    public final boolean isIdleFreeze;
    public final boolean isOverlayStream;
    public final boolean isCapSensors;
    public final boolean isCapLocation;
    public final boolean isBlockGuardActive;
    public final boolean isBlockGuardGlobal;
    public final String blockGuardStatusText;
    public final String allFilesStatusText;
    public final String a11yStatusText;
    public final String rootStatusText;
    public final int freezeStateCode;
    public final String freezeStatusText;
    public final boolean exactAlarmGranted;
    public final String exactAlarmStatusText;

    public ConfigUiState(String port, String taskset, boolean isConfirmShell,
                         Boolean restrictedRoot, boolean rootModeBusy,
                         boolean isStorageGlobalMount, String storageStatusText,
                         boolean showStorageReleaseButton, boolean storageBusy,
                         boolean isIdleFreeze,
                         boolean isOverlayStream, boolean isCapSensors, boolean isCapLocation,
                         boolean isBlockGuardActive, boolean isBlockGuardGlobal,
                         String blockGuardStatusText,
                         String allFilesStatusText,
                         String a11yStatusText, String rootStatusText,
                         int freezeStateCode, String freezeStatusText,
                         boolean exactAlarmGranted, String exactAlarmStatusText) {
        this.port = port;
        this.taskset = taskset;
        this.isConfirmShell = isConfirmShell;
        this.restrictedRoot = restrictedRoot;
        this.rootModeBusy = rootModeBusy;
        this.isStorageGlobalMount = isStorageGlobalMount;
        this.storageStatusText = storageStatusText;
        this.showStorageReleaseButton = showStorageReleaseButton;
        this.storageBusy = storageBusy;
        this.isIdleFreeze = isIdleFreeze;
        this.isOverlayStream = isOverlayStream;
        this.isCapSensors = isCapSensors;
        this.isCapLocation = isCapLocation;
        this.isBlockGuardActive = isBlockGuardActive;
        this.isBlockGuardGlobal = isBlockGuardGlobal;
        this.blockGuardStatusText = blockGuardStatusText;
        this.allFilesStatusText = allFilesStatusText;
        this.a11yStatusText = a11yStatusText;
        this.rootStatusText = rootStatusText;
        this.freezeStateCode = freezeStateCode;
        this.freezeStatusText = freezeStatusText;
        this.exactAlarmGranted = exactAlarmGranted;
        this.exactAlarmStatusText = exactAlarmStatusText;
    }
}
