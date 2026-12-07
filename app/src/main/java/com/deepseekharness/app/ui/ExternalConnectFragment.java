package com.deepseekharness.app.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import com.deepseekharness.app.R;
import com.deepseekharness.app.core.AdbManager;
import com.deepseekharness.app.core.SshManager;
import com.deepseekharness.app.core.SshCheckState;
import com.deepseekharness.app.util.ToastHelper;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 外部连接与远程管理二级页面：
 * 1. 顶部纯自绘 Skia 分段切换: [ ADB 调试互联 | SSH 远程管理 ]；
 * 2. 深度接入 MonetEngine 莫奈色彩体系；
 * 3. 严格禁止任何 emoji 字符，保证原生专业质感；
 * 4. 具备 ADB 有线/无线/设备互联与 SSH 本机密钥/资产对象/一键终端穿透全套能力。
 */
public final class ExternalConnectFragment extends Fragment {

    private final AdbManager adbManager = AdbManager.get();
    private SshManager sshManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Map<String, SshCheckState> sshCheckStates = new HashMap<>();
    private SharedPreferences sshCheckPreferences;
    private int sshConfigGeneration;
    private int sshStateRevision;
    private int sshRefreshSequence;
    private final Set<String> expandedSshHosts = new HashSet<>();
    private boolean sshTrustBusy;
    private int sshViewGeneration;
    private androidx.appcompat.app.AlertDialog sshTrustDialog;
    private final List<androidx.appcompat.app.AlertDialog> sshDialogs = new ArrayList<>();

    // 顶部公共组件
    private ModernSegmentedView segProtocol;
    private LinearLayout containerAdb;
    private LinearLayout containerSsh;

    // ADB 模块组件
    private TextView tvUsbStatus;
    private TextView btnCheckUsb;
    private LinearLayout layoutUsbInfo;
    private TextView btnCopyUsbShell;
    private TextView btnCopyUsbScrcpy;

    private TextView tvWirelessStatus;
    private DshaToggle toggleWireless;
    private LinearLayout layoutWirelessInfo;
    private TextView tvConnectCmd;
    private TextView btnCopyCmd;
    private TextView btnCopyWirelessShell;
    private TextView btnCopyWirelessScrcpy;

    private TextView btnCopyChrootCmd;
    private View rowCopyChrootCmd;

    private EditText etTarget;
    private TextView btnConnect;
    private TextView btnRefreshDevices;
    private TextView tvEmptyDevices;
    private LinearLayout layoutDevices;
    private TextView btnOpenAdbConfig;
    private TextView btnOpenSshConfig;

    // SSH 模块组件
    private TextView tvSshKeyStatus;
    private TextView tvSshPubkey;
    private TextView btnCopyPubkey;
    private TextView btnRegenKey;

    private EditText etSshName;
    private EditText etSshHost;
    private EditText etSshUser;
    private EditText etSshPort;
    private EditText etSshPassword;
    private EditText etSshKey;
    private EditText etSshKeyContent;
    private TextView btnSaveHost;
    private byte[] pendingImportedKeyBytes = null;

    private final ActivityResultLauncher<Intent> sshKeyPicker = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (!isAdded()) return;
                Intent data = result.getData();
                Uri uri = data == null ? null : data.getData();
                if (uri == null && data != null && data.getClipData() != null && data.getClipData().getItemCount() > 0) {
                    uri = data.getClipData().getItemAt(0).getUri();
                }
                if (result.getResultCode() != Activity.RESULT_OK || uri == null) {
                    return;
                }
                handleSelectedSshKey(uri);
            });

    private TextView tvEmptyHosts;
    private LinearLayout layoutHosts;

    private boolean isUpdatingUi = false;
    private NsdManager nsdManager;
    private NsdManager.DiscoveryListener pairingDiscoveryListener;
    private NsdManager.DiscoveryListener connectDiscoveryListener;
    private final Map<String, DiscoveredDevice> discoveredDevices = new ConcurrentHashMap<>();

    public static class DiscoveredDevice {
        public final String name;
        public final String host;
        public final int port;
        public final boolean isPairing;

        public DiscoveredDevice(String name, String host, int port, boolean isPairing) {
            this.name = name;
            this.host = host;
            this.port = port;
            this.isPairing = isPairing;
        }
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_external_connect, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(v, savedInstanceState);
        sshViewGeneration++;
        if (executor.isShutdown()) executor = Executors.newSingleThreadExecutor();
        sshManager = SshManager.get(requireContext());
        sshCheckPreferences = requireContext().getSharedPreferences("ssh_recent_checks", Context.MODE_PRIVATE);

        // 拦截系统返回手势
        requireActivity().getOnBackPressedDispatcher().addCallback(
                getViewLifecycleOwner(),
                new OnBackPressedCallback(true) {
                    @Override
                    public void handleOnBackPressed() {
                        getParentFragmentManager().popBackStack();
                    }
                }
        );

        syncActivityTitle(true);
        initViews(v);
        applyTheme(v);
        bindEvents();
        ((SwipeFrameLayout) v).setOnSwipeListener(new SwipeFrameLayout.OnSwipeListener() {
            @Override public void onSwipeLeft() { selectProtocolTab(1, true); }
            @Override public void onSwipeRight() { selectProtocolTab(0, true); }
        });
        selectProtocolTab(savedInstanceState == null ? 0 : savedInstanceState.getInt("protocolTab", 0), false);
        refreshAllAsync();
        refreshSshAllAsync();
    }

    private void initViews(View v) {
        segProtocol = v.findViewById(R.id.ext_seg_protocol);
        if (segProtocol != null) {
            segProtocol.setTabs("ADB 调试互联", "SSH 远程管理");
            segProtocol.setSelectedIndex(0, false);
        }
        containerAdb = v.findViewById(R.id.ext_container_adb);
        containerSsh = v.findViewById(R.id.ext_container_ssh);

        // ADB 控件
        tvUsbStatus = v.findViewById(R.id.ext_tv_usb_status);
        btnCheckUsb = v.findViewById(R.id.ext_btn_check_usb);
        layoutUsbInfo = v.findViewById(R.id.ext_layout_usb_info);
        btnCopyUsbShell = v.findViewById(R.id.ext_btn_copy_usb_shell);
        btnCopyUsbScrcpy = v.findViewById(R.id.ext_btn_copy_usb_scrcpy);

        tvWirelessStatus = v.findViewById(R.id.ext_tv_wireless_status);
        toggleWireless = v.findViewById(R.id.ext_toggle_wireless);
        layoutWirelessInfo = v.findViewById(R.id.ext_layout_wireless_info);
        tvConnectCmd = v.findViewById(R.id.ext_tv_connect_cmd);
        btnCopyCmd = v.findViewById(R.id.ext_btn_copy_cmd);
        btnCopyWirelessShell = v.findViewById(R.id.ext_btn_copy_wireless_shell);
        btnCopyWirelessScrcpy = v.findViewById(R.id.ext_btn_copy_wireless_scrcpy);

        btnCopyChrootCmd = v.findViewById(R.id.ext_btn_copy_chroot_cmd);
        rowCopyChrootCmd = v.findViewById(R.id.ext_row_copy_chroot_cmd);

        etTarget = v.findViewById(R.id.ext_et_target);
        btnConnect = v.findViewById(R.id.ext_btn_connect);
        btnRefreshDevices = v.findViewById(R.id.ext_btn_refresh_devices);
        tvEmptyDevices = v.findViewById(R.id.ext_tv_empty_devices);
        layoutDevices = v.findViewById(R.id.ext_layout_devices);
        btnOpenAdbConfig = v.findViewById(R.id.ext_btn_open_adb_config);

        // SSH 控件
        tvSshKeyStatus = v.findViewById(R.id.ssh_tv_key_status);
        tvSshPubkey = v.findViewById(R.id.ssh_tv_pubkey);
        btnCopyPubkey = v.findViewById(R.id.ssh_btn_copy_pubkey);
        btnRegenKey = v.findViewById(R.id.ssh_btn_regen_key);

        etSshName = v.findViewById(R.id.ssh_et_name);
        etSshHost = v.findViewById(R.id.ssh_et_host);
        etSshUser = v.findViewById(R.id.ssh_et_user);
        etSshPort = v.findViewById(R.id.ssh_et_port);
        etSshPassword = v.findViewById(R.id.ssh_et_password);
        etSshKey = v.findViewById(R.id.ssh_et_key);
        etSshKeyContent = v.findViewById(R.id.ssh_et_key_content);
        btnSaveHost = v.findViewById(R.id.ssh_btn_save_host);
 
        tvEmptyHosts = v.findViewById(R.id.ssh_tv_empty_hosts);
        layoutHosts = v.findViewById(R.id.ssh_layout_hosts);
        btnOpenSshConfig = v.findViewById(R.id.ssh_btn_open_config);
    }

    private void selectProtocolTab(int index, boolean animate) {
        if (index != 0 && index != 1) return;
        if (segProtocol != null && segProtocol.getSelectedIndex() != index) {
            segProtocol.setSelectedIndex(index, animate);
        }
        if (containerAdb != null) containerAdb.setVisibility(index == 0 ? View.VISIBLE : View.GONE);
        if (containerSsh != null) containerSsh.setVisibility(index == 1 ? View.VISIBLE : View.GONE);
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle state) {
        super.onSaveInstanceState(state);
        if (segProtocol != null) state.putInt("protocolTab", segProtocol.getSelectedIndex());
    }

    private void applyTheme(View root) {
        if (!isAdded()) return;
        Context ctx = requireContext();
        MonetEngine.PaletteInfo palette = MonetEngine.resolveCurrentPalette(ctx);
        MonetEngine.applyToViewTree(root, palette);

        if (segProtocol != null) {
            segProtocol.setPrimaryColor(palette.primaryColor);
        }
        if (palette.isMonetActive) {
            ColorStateList csl = ColorStateList.valueOf(palette.primaryColor);
            if (btnConnect != null) btnConnect.setBackgroundTintList(csl);
            if (btnCopyPubkey != null) btnCopyPubkey.setBackgroundTintList(csl);
            if (btnSaveHost != null) btnSaveHost.setBackgroundTintList(csl);
        }
    }

    private void bindEvents() {
        // 协议 Tab 切换
        if (segProtocol != null) {
            segProtocol.setOnTabSelectedListener(index -> selectProtocolTab(index, true));
        }

        // ADB 事件
        if (btnCheckUsb != null) {
            btnCheckUsb.setOnClickListener(x -> checkUsbAsync(true));
        }
        if (toggleWireless != null) {
            toggleWireless.setOnCheckedChangeListener((btn, isChecked) -> {
                if (isUpdatingUi) return;
                toggleWirelessAsync(isChecked);
            });
        }
        if (btnCopyCmd != null) {
            btnCopyCmd.setOnClickListener(x -> {
                if (tvConnectCmd != null) copyToClipboard(tvConnectCmd.getText().toString());
            });
        }
        if (btnCopyUsbShell != null) {
            btnCopyUsbShell.setOnClickListener(x -> copyToClipboard("adb -d shell"));
        }
        if (btnCopyUsbScrcpy != null) {
            btnCopyUsbScrcpy.setOnClickListener(x -> copyToClipboard("scrcpy -d"));
        }
        if (btnCopyWirelessShell != null) {
            btnCopyWirelessShell.setOnClickListener(x -> copyToClipboard("adb shell"));
        }
        if (btnCopyWirelessScrcpy != null) {
            btnCopyWirelessScrcpy.setOnClickListener(x -> {
                AdbManager.WirelessStatus st = adbManager.getWirelessStatus();
                copyToClipboard("scrcpy -s " + st.ipAddress + ":" + st.port);
            });
        }
        if (btnCopyChrootCmd != null) {
            btnCopyChrootCmd.setOnClickListener(x -> copyToClipboard(containerShellCommand()));
        }
        if (rowCopyChrootCmd != null) {
            rowCopyChrootCmd.setOnClickListener(x -> copyToClipboard(containerShellCommand()));
        }
        if (btnConnect != null) {
            btnConnect.setOnClickListener(x -> connectRemoteAsync());
        }
        if (btnRefreshDevices != null) {
            btnRefreshDevices.setOnClickListener(x -> refreshDevicesAsync(true));
        }

        // SSH 事件
        if (btnCopyPubkey != null) {
            btnCopyPubkey.setOnClickListener(x -> {
                if (tvSshPubkey != null) copyToClipboard(tvSshPubkey.getText().toString());
            });
        }
        if (btnRegenKey != null) {
            btnRegenKey.setOnClickListener(x -> showRegenKeyConfirmDialog());
        }
        if (etSshKey != null) {
            etSshKey.setOnClickListener(x -> {
                String current = etSshKey.getText().toString().trim();
                if (!TextUtils.isEmpty(current)) {
                    new DshaDialogBuilder(requireContext())
                            .setTitle("私钥文件")
                            .setMessage("当前已选择：\n" + current + "\n\n是否重新选择文件，或清除以使用本机默认公钥？")
                            .setPositiveButton("重新选择", (d, w) -> launchSshKeyPicker())
                            .setNeutralButton("清除 (默认公钥)", (d, w) -> {
                                etSshKey.setText("");
                                pendingImportedKeyBytes = null;
                                if (etSshKeyContent != null) etSshKeyContent.setText("");
                                ToastHelper.show(requireContext(), "已清除私钥，将使用本机默认公钥");
                            })
                            .setNegativeButton("取消", null)
                            .show();
                } else {
                    launchSshKeyPicker();
                }
            });
        }
        if (btnSaveHost != null) {
            btnSaveHost.setOnClickListener(x -> saveSshHost());
        }

        // 打开外部配置文件
        if (btnOpenAdbConfig != null) {
            btnOpenAdbConfig.setOnClickListener(x -> openFileWithExternalApp(AdbManager.CONNECTED_DEVICES_JSON_PATH));
        }
        if (btnOpenSshConfig != null) {
            btnOpenSshConfig.setOnClickListener(x -> openSshConfigEditor());
        }
    }

    /** 异步刷新 ADB 状态 */
    private void refreshAllAsync() {
        executor.execute(() -> {
            AdbManager.UsbStatus usb = adbManager.getUsbStatus();
            AdbManager.WirelessStatus wireless = adbManager.getWirelessStatus();
            List<AdbManager.AdbDevice> devices = adbManager.getConnectedDevices();

            mainHandler.post(() -> {
                if (!isAdded()) return;
                isUpdatingUi = true;
                try {
                    if (tvUsbStatus != null) tvUsbStatus.setText(usb.stateDescription);
                    if (layoutUsbInfo != null) {
                        layoutUsbInfo.setVisibility(usb.isConnected && usb.adbEnabled ? View.VISIBLE : View.GONE);
                    }

                    if (toggleWireless != null) {
                        toggleWireless.setChecked(wireless.isEnabled, false, false);
                    }
                    if (tvWirelessStatus != null) {
                        if (wireless.isEnabled) {
                            if (!wireless.inboundClients.isEmpty()) {
                                tvWirelessStatus.setText("正在监听 " + wireless.port + " 端口 (已连入: " + String.join(", ", wireless.inboundClients) + ")");
                            } else {
                                tvWirelessStatus.setText("正在监听 " + wireless.port + " 端口 (" + wireless.ipAddress + ")");
                            }
                        } else {
                            tvWirelessStatus.setText("未开启 (仅允许有线连接)");
                        }
                    }
                    if (layoutWirelessInfo != null) {
                        layoutWirelessInfo.setVisibility(wireless.isEnabled ? View.VISIBLE : View.GONE);
                    }
                    if (tvConnectCmd != null) tvConnectCmd.setText(wireless.connectCommand);

                    renderDeviceList(devices);
                } finally {
                    isUpdatingUi = false;
                }
            });
        });
    }

    /** 异步刷新 SSH 状态与主机列表 */
    private void refreshSshAllAsync() {
        final int generation = sshViewGeneration;
        final int configGeneration = sshConfigGeneration;
        final int stateRevision = sshStateRevision;
        final int sequence = ++sshRefreshSequence;
        executor.execute(() -> {
            String pubKey = sshManager.getPublicKey();
            List<SshManager.HostProfile> hosts = sshManager.getSavedHosts();
            Map<String, SshCheckState> states = new HashMap<>();
            for (SshManager.HostProfile h : hosts) {
                // Listing hosts only displays history. Probe configuration and
                // credentials when the user explicitly starts an operation.
                states.put(h.name, SshCheckState.history(sshCheckPreferences.getString(
                        SshCheckState.storageKey(h.name), "")));
            }
            mainHandler.post(() -> {
                if (!isCurrentSshOperation(generation, configGeneration)
                        || stateRevision != sshStateRevision || sequence != sshRefreshSequence) return;
                sshCheckStates.clear();
                sshCheckStates.putAll(states);
                // Remove history for deleted aliases without probing remaining accounts.
                Set<String> validKeys = new HashSet<>();
                SharedPreferences.Editor editor = sshCheckPreferences.edit();
                for (Map.Entry<String, SshCheckState> entry : states.entrySet()) {
                    String key = SshCheckState.storageKey(entry.getKey());
                    validKeys.add(key);
                }
                for (String key : sshCheckPreferences.getAll().keySet()) {
                    if (!validKeys.contains(key)) editor.remove(key);
                }
                editor.apply();
                if (tvSshPubkey != null) {
                    if (TextUtils.isEmpty(pubKey)) {
                        tvSshPubkey.setText("尚未生成本机公钥，点击右侧按钮生成");
                    } else {
                        tvSshPubkey.setText(pubKey);
                    }
                }
                renderHostList(hosts);
            });
        });
    }

    private void showRegenKeyConfirmDialog() {
        if (!isAdded()) return;
        Context ctx = requireContext();
        View dialogView = LayoutInflater.from(ctx).inflate(R.layout.dialog_ssh_regen_key, null);
        MonetEngine.PaletteInfo palette = MonetEngine.resolveCurrentPalette(ctx);
        MonetEngine.applyToViewTree(dialogView, palette);

        ImageView iconView = dialogView.findViewById(R.id.dialogRegenKeyIcon);
        if (iconView != null) {
            iconView.setImageTintList(ColorStateList.valueOf(palette.primaryColor));
        }

        android.widget.Button btnCancel = dialogView.findViewById(R.id.btnDialogRegenCancel);
        android.widget.Button btnConfirm = dialogView.findViewById(R.id.btnDialogRegenConfirm);
        if (btnConfirm != null && palette.isMonetActive) {
            btnConfirm.setBackgroundTintList(ColorStateList.valueOf(palette.primaryColor));
        }

        androidx.appcompat.app.AlertDialog dialog = new DshaDialogBuilder(ctx)
                .setView(dialogView)
                .setCancelable(true)
                .create();

        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
        }

        if (btnCancel != null) btnCancel.setOnClickListener(v -> dialog.dismiss());
        if (btnConfirm != null) {
            btnConfirm.setOnClickListener(v -> {
                dialog.dismiss();
                regenSshKeyAsync();
            });
        }
        dialog.show();
    }

    private void regenSshKeyAsync() {
        final int generation = sshViewGeneration;
        invalidateSshOperations();
        clearSshChecks();
        if (tvSshPubkey != null) tvSshPubkey.setText("正在生成 Ed25519 密钥对...");
        executor.execute(() -> {
            boolean ok = sshManager.generateKeyPair();
            String key = sshManager.getPublicKey();
            mainHandler.post(() -> {
                if (!isCurrentSshView(generation)) return;
                if (tvSshPubkey != null) tvSshPubkey.setText(key);
                refreshSshAllAsync();
                ToastHelper.show(requireContext(), ok ? "密钥对已生成" : "密钥生成失败");
            });
        });
    }

    private void launchSshKeyPicker() {
        if (!isAdded()) return;
        try {
            sshKeyPicker.launch(PluginFilePicker.intent(requireContext(), false));
        } catch (Throwable t) {
            try {
                sshKeyPicker.launch(PluginFilePicker.intent(requireContext(), true));
            } catch (Throwable t2) {
                ToastHelper.show(requireContext(), "无法呼起文件选择器: " + t2.getMessage());
            }
        }
    }

    private void handleSelectedSshKey(Uri uri) {
        if (uri == null || !isAdded()) return;
        executor.execute(() -> {
            String displayName = null;
            byte[] bytes = null;
            try {
                try (android.database.Cursor cursor = requireContext().getContentResolver()
                        .query(uri, null, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst()) {
                        int nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                        if (nameIndex != -1) {
                            displayName = cursor.getString(nameIndex);
                        }
                    }
                }
            } catch (Throwable ignored) {}

            if (TextUtils.isEmpty(displayName)) {
                displayName = uri.getLastPathSegment();
            }
            if (TextUtils.isEmpty(displayName)) {
                displayName = "id_custom_key";
            }

            try (InputStream is = requireContext().getContentResolver().openInputStream(uri);
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                if (is != null) {
                    byte[] buf = new byte[8192];
                    int len;
                    while ((len = is.read(buf)) != -1) {
                        bos.write(buf, 0, len);
                    }
                    bytes = bos.toByteArray();
                }
            } catch (Throwable t) {
                final String errMsg = t.getMessage();
                mainHandler.post(() -> {
                    if (isAdded()) ToastHelper.show(requireContext(), "读取私钥文件失败: " + errMsg);
                });
                return;
            }

            final String finalName = displayName;
            final byte[] finalBytes = bytes;
            mainHandler.post(() -> {
                if (!isAdded()) return;
                pendingImportedKeyBytes = finalBytes;
                if (etSshKey != null) {
                    etSshKey.setText(finalName);
                }
                if (finalBytes != null && finalBytes.length > 0) {
                    try {
                        String text = new String(finalBytes, StandardCharsets.UTF_8);
                        if (text.contains("BEGIN ") || text.contains("PRIVATE KEY")) {
                            if (etSshKeyContent != null) {
                                etSshKeyContent.setText(text.trim());
                            }
                        }
                    } catch (Throwable ignored) {}
                }
                ToastHelper.show(requireContext(), "已选择私钥文件: " + finalName);
            });
        });
    }

    private void saveSshHost() {
        String name = etSshName != null ? etSshName.getText().toString().trim() : "";
        String host = etSshHost != null ? etSshHost.getText().toString().trim() : "";
        String user = etSshUser != null ? etSshUser.getText().toString().trim() : "root";
        String portStr = etSshPort != null ? etSshPort.getText().toString().trim() : "22";
        String pwd = etSshPassword != null ? etSshPassword.getText().toString() : "";
        String keyPath = etSshKey != null ? etSshKey.getText().toString().trim() : "";
        String keyContent = etSshKeyContent != null ? etSshKeyContent.getText().toString().trim() : "";

        if (TextUtils.isEmpty(host)) {
            ToastHelper.show(requireContext(), "主机地址不能为空");
            return;
        }
        if (TextUtils.isEmpty(name)) {
            name = host;
        }
        if (TextUtils.isEmpty(user)) {
            user = "root";
        }
        int port = 22;
        try {
            port = TextUtils.isEmpty(portStr) ? 22 : Integer.parseInt(portStr);
        } catch (NumberFormatException invalidPort) {
            ToastHelper.show(requireContext(), "端口必须为 1–65535 的整数");
            return;
        }
        if (port < 1 || port > 65535) {
            ToastHelper.show(requireContext(), "端口必须为 1–65535 的整数");
            return;
        }
        final SshManager.HostProfile profile = new SshManager.HostProfile(name, host, port, user, "", pwd);
        // 验证主机字段后再导入私钥，避免无效主机生成托管文件。
        String validation = SshManager.validateHost(profile);
        if (!TextUtils.isEmpty(validation)) {
            ToastHelper.show(requireContext(), validation);
            return;
        }
        final byte[] importedBytes = pendingImportedKeyBytes;
        final int generation = sshViewGeneration;
        invalidateSshOperations();
        setSshFormEnabled(false);
        executor.execute(() -> {
            String identityFile = "";
            if (!TextUtils.isEmpty(keyContent)) {
                // 用户在文本框内直接粘贴/输入了私钥
                identityFile = sshManager.saveCustomPrivateKey(profile.name, keyContent);
            } else if (importedBytes != null && importedBytes.length > 0) {
                // 用户通过文件选择器导入了私钥
                identityFile = sshManager.importPrivateKeyFromBytes(profile.name, importedBytes);
            } else if (!TextUtils.isEmpty(keyPath)) {
                // 用户填写的现存路径
                identityFile = keyPath;
            }
            boolean keyRequired = !TextUtils.isEmpty(keyContent)
                    || (importedBytes != null && importedBytes.length > 0);
            profile.identityFile = identityFile;
            boolean saved = (!keyRequired || !TextUtils.isEmpty(identityFile)) && sshManager.saveHost(profile);
            mainHandler.post(() -> {
                if (!isCurrentSshView(generation)) return;
                setSshFormEnabled(true);
                if (!saved) {
                    ToastHelper.show(requireContext(), "保存失败，请检查主机配置、私钥与文件权限；输入已保留");
                    return;
                }
                pendingImportedKeyBytes = null;
                if (etSshName != null) etSshName.setText("");
                if (etSshHost != null) etSshHost.setText("");
                if (etSshPassword != null) etSshPassword.setText("");
                if (etSshKey != null) etSshKey.setText("");
                if (etSshKeyContent != null) etSshKeyContent.setText("");
                removeSshCheck(profile.name);
                refreshSshAllAsync();
                ToastHelper.show(requireContext(), "已保存远程主机：" + profile.name);
            });
        });
    }

    private void setSshFormEnabled(boolean enabled) {
        for (View field : new View[]{etSshName, etSshHost, etSshUser, etSshPort,
                etSshPassword, etSshKey, etSshKeyContent, btnSaveHost}) {
            if (field != null) field.setEnabled(enabled);
        }
    }

    private void renderHostList(List<SshManager.HostProfile> hosts) {
        if (layoutHosts == null || tvEmptyHosts == null) return;
        layoutHosts.removeAllViews();

        if (hosts == null || hosts.isEmpty()) {
            expandedSshHosts.clear();
            tvEmptyHosts.setVisibility(View.VISIBLE);
            return;
        }

        tvEmptyHosts.setVisibility(View.GONE);
        Set<String> hostNames = new HashSet<>();
        for (SshManager.HostProfile host : hosts) hostNames.add(host.name);
        expandedSshHosts.retainAll(hostNames);
        Context ctx = requireContext();
        float density = ctx.getResources().getDisplayMetrics().density;

        for (SshManager.HostProfile h : hosts) {
            boolean expanded = expandedSshHosts.contains(h.name);
            ModernCardView item = new ModernCardView(ctx);
            item.setOrientation(LinearLayout.VERTICAL);
            int p = Math.round(16f * density);
            item.setPadding(p, p, p, p);
            item.setCardRadius(18f);
            item.setClipToOutline(true);

            LinearLayout.LayoutParams lpItem = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lpItem.setMargins(0, 0, 0, Math.round(8f * density));
            item.setLayoutParams(lpItem);

            // 插件卡片式头部：主机名、已保存凭据说明和展开指示。
            LinearLayout header = new LinearLayout(ctx);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setOrientation(LinearLayout.HORIZONTAL);

            LinearLayout heading = new LinearLayout(ctx);
            heading.setOrientation(LinearLayout.VERTICAL);
            heading.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView tvName = new TextView(ctx);
            tvName.setText(h.name);
            tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
            tvName.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            tvName.setTextColor(ctx.getColor(R.color.text));
            tvName.setMaxLines(2);
            tvName.setEllipsize(android.text.TextUtils.TruncateAt.END);
            heading.addView(tvName);

            TextView tvCmd = new TextView(ctx);
            tvCmd.setText(h.user + "@" + h.host + ":" + h.port);
            tvCmd.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            tvCmd.setTextColor(ctx.getColor(R.color.text_muted));
            tvCmd.setMaxLines(2);
            tvCmd.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tvCmd.setPadding(0, Math.round(2f * density), 0, 0);
            heading.addView(tvCmd);
            header.addView(heading);

            ModernBadgeView authBadge = new ModernBadgeView(ctx);
            authBadge.setBadge(false, h.hasPassword() ? "已存密码" : "未存密码");
            authBadge.setContentDescription(h.hasPassword()
                    ? "已保存密码；实际认证方式与免密状态请检查"
                    : "未保存密码；不代表密钥可用，认证状态请检查");
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Math.round(20f * density));
            badgeLp.setMarginStart(Math.round(8f * density));
            authBadge.setLayoutParams(badgeLp);
            header.addView(authBadge);

            ImageView expandIcon = new ImageView(ctx);
            expandIcon.setImageResource(R.drawable.ic_chevron_down);
            expandIcon.setRotation(expanded ? 180f : 0f);
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                    Math.round(20f * density), Math.round(20f * density));
            iconLp.setMarginStart(Math.round(8f * density));
            expandIcon.setLayoutParams(iconLp);
            header.addView(expandIcon);
            header.setContentDescription(h.name + (expanded ? "，已展开操作" : "，点击展开操作"));
            header.setClickable(true);
            header.setFocusable(true);
            item.addView(header);

            // 保留原有头部，检查历史与操作一同展开。
            LinearLayout details = new LinearLayout(ctx);
            details.setOrientation(LinearLayout.VERTICAL);
            details.setBackgroundResource(R.drawable.bg_input);
            details.setPadding(Math.round(12f * density), Math.round(12f * density),
                    Math.round(12f * density), Math.round(12f * density));
            LinearLayout.LayoutParams detailsLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            detailsLp.setMargins(0, Math.round(10f * density), 0, 0);
            details.setLayoutParams(detailsLp);

            TextView tvStatus = new TextView(ctx);
            tvStatus.setText(sshCheckStates.getOrDefault(h.name, SshCheckState.empty("")).summary());
            tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            tvStatus.setTextColor(ctx.getColor(R.color.text_muted));
            tvStatus.setMaxLines(Integer.MAX_VALUE);
            tvStatus.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tvStatus.setPadding(0, Math.round(8f * density), 0, 0);
            details.addView(tvStatus);

            int px = Math.round(12f * density);
            int btnH = Math.round(34f * density);

            TextView btnTest = new TextView(ctx);
            btnTest.setText("测试连接");
            btnTest.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            btnTest.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            btnTest.setTextColor(ctx.getColor(R.color.primary));
            btnTest.setBackgroundResource(R.drawable.m3_btn_tonal_small);
            btnTest.setGravity(Gravity.CENTER);
            btnTest.setLayoutParams(new LinearLayout.LayoutParams(0, btnH, 1f));
            btnTest.setPadding(px, 0, px, 0);
            btnTest.setClickable(true);
            btnTest.setFocusable(true);
            btnTest.setOnClickListener(x -> testSshConnectionAsync(h));

            TextView btnCopy = new TextView(ctx);
            btnCopy.setText("复制命令");
            btnCopy.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            btnCopy.setTextColor(ctx.getColor(R.color.primary));
            btnCopy.setBackgroundResource(R.drawable.m3_btn_tonal_small);
            btnCopy.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams lpCopy = new LinearLayout.LayoutParams(0, btnH, 1f);
            lpCopy.setMarginStart(Math.round(8f * density));
            btnCopy.setLayoutParams(lpCopy);
            btnCopy.setPadding(px, 0, px, 0);
            btnCopy.setClickable(true);
            btnCopy.setFocusable(true);
            btnCopy.setOnClickListener(x -> withTrustedSshHost(h,
                    () -> copyToClipboard(h.getSshCommand())));
            details.addView(sshActionRow(ctx, density, btnTest, btnCopy));

            TextView btnPush = new TextView(ctx);
            btnPush.setText("推送公钥");
            btnPush.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            btnPush.setTextColor(ctx.getColor(R.color.primary));
            btnPush.setBackgroundResource(R.drawable.m3_btn_tonal_small);
            btnPush.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams lpPush = new LinearLayout.LayoutParams(0, btnH, 1f);
            btnPush.setLayoutParams(lpPush);
            btnPush.setPadding(px, 0, px, 0);
            btnPush.setClickable(true);
            btnPush.setFocusable(true);
            btnPush.setOnClickListener(x -> {
                withTrustedSshHost(h, () -> {
                    if (h.hasPassword()) {
                        pushKeyToHostAsync(h, null);
                    } else {
                        showSshPasswordDialog(h);
                    }
                });
            });

            TextView btnDel = new TextView(ctx);
            btnDel.setText("删除");
            btnDel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            btnDel.setTextColor(ctx.getColor(R.color.err));
            btnDel.setBackgroundResource(R.drawable.bg_btn_danger_small);
            btnDel.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams lpDelete = new LinearLayout.LayoutParams(0, btnH, 1f);
            lpDelete.setMarginStart(Math.round(8f * density));
            btnDel.setLayoutParams(lpDelete);
            btnDel.setPadding(px, 0, px, 0);
            btnDel.setClickable(true);
            btnDel.setFocusable(true);
            btnDel.setOnClickListener(x -> {
                invalidateSshOperations();
                removeSshCheck(h.name);
                sshManager.deleteHost(h.name);
                expandedSshHosts.remove(h.name);
                renderHostList(sshManager.getSavedHosts());
                ToastHelper.show(ctx, "已删除主机：" + h.name);
            });

            TextView btnEnvironment = sshSecondaryButton(ctx, "环境检查", btnH, px);
            btnEnvironment.setOnClickListener(x -> withTrustedSshHost(h,
                    () -> checkSshEnvironmentAsync(h)));
            TextView btnIdentity = sshSecondaryButton(ctx, "主机身份", btnH, px);
            btnIdentity.setOnClickListener(x -> withTrustedSshHost(h, () ->
                    showSshDetails("主机身份已信任", h.host + ":" + h.port
                            + "\n已使用本机保存的主机公钥完成校验。SSH 与 Environment 共用此信任记录。")));
            details.addView(sshActionRow(ctx, density, btnEnvironment, btnIdentity));
            details.addView(sshActionRow(ctx, density, btnPush, btnDel));
            details.setVisibility(expanded ? View.VISIBLE : View.GONE);
            item.addView(details);
            header.setOnClickListener(v -> {
                boolean open = !expandedSshHosts.contains(h.name);
                if (open) expandedSshHosts.add(h.name);
                else expandedSshHosts.remove(h.name);
                details.setVisibility(open ? View.VISIBLE : View.GONE);
                expandIcon.animate().rotation(open ? 180f : 0f).setDuration(180).start();
                header.setContentDescription(h.name + (open ? "，已展开操作" : "，点击展开操作"));
            });
            MonetEngine.applyToViewTree(item, MonetEngine.resolveCurrentPalette(ctx));
            layoutHosts.addView(item);
        }
    }

    private LinearLayout sshActionRow(Context ctx, float density, View first, View second) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, Math.round(6f * density), 0, 0);
        row.setLayoutParams(rowLp);
        int buttonHeight = Math.round(36f * density);
        first.setMinimumHeight(buttonHeight);
        second.setMinimumHeight(buttonHeight);
        int verticalPadding = Math.round(6f * density);
        first.setPadding(first.getPaddingLeft(), verticalPadding, first.getPaddingRight(), verticalPadding);
        second.setPadding(second.getPaddingLeft(), verticalPadding, second.getPaddingRight(), verticalPadding);
        first.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams secondLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        secondLp.setMarginStart(Math.round(8f * density));
        second.setLayoutParams(secondLp);
        row.addView(first);
        row.addView(second);
        return row;
    }

    private TextView sshSecondaryButton(Context ctx, String label, int height, int padding) {
        TextView button = new TextView(ctx);
        button.setText(label);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        button.setTextColor(ctx.getColor(R.color.primary));
        button.setBackgroundResource(R.drawable.m3_btn_tonal_small);
        button.setGravity(Gravity.CENTER);
        button.setPadding(padding, 0, padding, 0);
        button.setLayoutParams(new LinearLayout.LayoutParams(0, height, 1f));
        button.setClickable(true);
        button.setFocusable(true);
        return button;
    }

    private void checkUsbAsync(boolean showToast) {
        if (tvUsbStatus != null) tvUsbStatus.setText("检测状态中...");
        executor.execute(() -> {
            AdbManager.UsbStatus usb = adbManager.getUsbStatus();
            mainHandler.post(() -> {
                if (!isAdded()) return;
                if (tvUsbStatus != null) tvUsbStatus.setText(usb.stateDescription);
                if (layoutUsbInfo != null) {
                    layoutUsbInfo.setVisibility(usb.isConnected && usb.adbEnabled ? View.VISIBLE : View.GONE);
                }
                if (showToast) {
                    ToastHelper.show(requireContext(), "USB 状态：" + usb.stateDescription);
                }
            });
        });
    }

    private void toggleWirelessAsync(boolean enable) {
        if (tvWirelessStatus != null) {
            tvWirelessStatus.setText(enable ? "正在开启无线调试..." : "正在关闭无线调试...");
        }
        executor.execute(() -> {
            boolean success = adbManager.setWirelessEnabled(enable);
            AdbManager.WirelessStatus status = adbManager.getWirelessStatus();
            mainHandler.post(() -> {
                if (!isAdded()) return;
                isUpdatingUi = true;
                try {
                    if (toggleWireless != null) {
                        toggleWireless.setChecked(status.isEnabled, false, false);
                    }
                    if (tvWirelessStatus != null) {
                        if (status.isEnabled) {
                            tvWirelessStatus.setText("正在监听 " + status.port + " 端口 (" + status.ipAddress + ")");
                        } else {
                            tvWirelessStatus.setText("未开启 (仅允许有线连接)");
                        }
                    }
                    if (layoutWirelessInfo != null) {
                        layoutWirelessInfo.setVisibility(status.isEnabled ? View.VISIBLE : View.GONE);
                    }
                    if (tvConnectCmd != null) {
                        tvConnectCmd.setText(status.connectCommand);
                    }
                    ToastHelper.show(requireContext(), status.isEnabled ? "无线调试已就绪" : "无线调试已关闭");
                } finally {
                    isUpdatingUi = false;
                }
            });
        });
    }

    private String containerShellCommand() {
        return "adb shell -t \"su -c '/data/adb/dsha/scripts/term.sh'\"";
    }

    private void connectRemoteAsync() {
        if (etTarget == null) return;
        String target = etTarget.getText().toString().trim();
        if (TextUtils.isEmpty(target)) {
            ToastHelper.show(requireContext(), "请输入目标设备地址");
            return;
        }

        btnConnect.setEnabled(false);
        btnConnect.setText("正在连接...");
        executor.execute(() -> {
            String result = adbManager.connectRemote(target);
            try {
                Thread.sleep(400);
            } catch (InterruptedException ignored) {}
            List<AdbManager.AdbDevice> devices = adbManager.getConnectedDevices();
            mainHandler.post(() -> {
                if (!isAdded()) return;
                btnConnect.setEnabled(true);
                btnConnect.setText("连接设备");
                ToastHelper.show(requireContext(), result.isEmpty() ? "连接指令已发送" : result);
                renderDeviceList(devices);
            });
        });
    }

    private void refreshDevicesAsync(boolean showToast) {
        startNsdDiscovery();
        if (btnRefreshDevices != null) btnRefreshDevices.setText("刷新中...");
        executor.execute(() -> {
            List<AdbManager.AdbDevice> devices = adbManager.getConnectedDevices();
            mainHandler.post(() -> {
                if (!isAdded()) return;
                if (btnRefreshDevices != null) btnRefreshDevices.setText("识别与刷新");
                renderDeviceList(devices);
                if (showToast) {
                    ToastHelper.show(requireContext(), "设备列表已刷新 (" + devices.size() + "台)");
                }
            });
        });
    }

    private void disconnectRemoteAsync(String target) {
        executor.execute(() -> {
            String result = adbManager.disconnectRemote(target);
            mainHandler.post(() -> {
                if (!isAdded()) return;
                ToastHelper.show(requireContext(), result.isEmpty() ? "已断开连接" : result);
                refreshDevicesAsync(false);
            });
        });
    }

    /** 动态渲染设备列表 */
    private void renderDeviceList(List<AdbManager.AdbDevice> devices) {
        if (layoutDevices == null || tvEmptyDevices == null) return;
        layoutDevices.removeAllViews();

        boolean hasDiscovered = (discoveredDevices != null && !discoveredDevices.isEmpty());
        boolean hasConnected = (devices != null && !devices.isEmpty());

        if (!hasDiscovered && !hasConnected) {
            tvEmptyDevices.setVisibility(View.VISIBLE);
            return;
        }

        tvEmptyDevices.setVisibility(View.GONE);
        Context ctx = requireContext();
        float density = ctx.getResources().getDisplayMetrics().density;

        // 渲染局域网通过 mDNS 发现的设备
        for (DiscoveredDevice disc : discoveredDevices.values()) {
            LinearLayout item = new LinearLayout(ctx);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            int py = Math.round(10f * density);
            item.setPadding(0, py, 0, py);

            LinearLayout infoBox = new LinearLayout(ctx);
            infoBox.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams lpInfo = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            infoBox.setLayoutParams(lpInfo);

            TextView tvAddress = new TextView(ctx);
            tvAddress.setText(disc.name + " (" + disc.host + ":" + disc.port + ")");
            tvAddress.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            tvAddress.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            tvAddress.setTextColor(ctx.getColor(R.color.text));
            infoBox.addView(tvAddress);

            TextView tvState = new TextView(ctx);
            tvState.setText(disc.isPairing ? "发现可配对设备 (点击配对)" : "发现可连接设备 (点击连接)");
            tvState.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            tvState.setTextColor(ctx.getColor(R.color.primary));
            infoBox.addView(tvState);

            item.addView(infoBox);

            TextView btnAction = new TextView(ctx);
            btnAction.setText(disc.isPairing ? "配对" : "连接");
            btnAction.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            btnAction.setTextColor(ctx.getColor(R.color.accent_on));
            btnAction.setBackgroundResource(R.drawable.m3_btn_primary_expressive);
            btnAction.setGravity(Gravity.CENTER);
            int px = Math.round(14f * density);
            int h = Math.round(30f * density);
            LinearLayout.LayoutParams lpBtn = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, h);
            btnAction.setLayoutParams(lpBtn);
            btnAction.setPadding(px, 0, px, 0);
            btnAction.setClickable(true);
            btnAction.setFocusable(true);
            btnAction.setOnClickListener(x -> {
                if (disc.isPairing) {
                    showPairDialog(disc);
                } else {
                    if (etTarget != null) etTarget.setText(disc.host + ":" + disc.port);
                    connectRemoteAsync();
                }
            });

            item.addView(btnAction);
            layoutDevices.addView(item);
        }

        if (devices != null) {
            for (AdbManager.AdbDevice dev : devices) {
                LinearLayout item = new LinearLayout(ctx);
                item.setOrientation(LinearLayout.HORIZONTAL);
                item.setGravity(Gravity.CENTER_VERTICAL);
                int py = Math.round(10f * density);
                item.setPadding(0, py, 0, py);

                LinearLayout infoBox = new LinearLayout(ctx);
                infoBox.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams lpInfo = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                infoBox.setLayoutParams(lpInfo);

                TextView tvAddress = new TextView(ctx);
                tvAddress.setText(dev.address);
                tvAddress.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                tvAddress.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
                tvAddress.setTextColor(ctx.getColor(R.color.text));
                infoBox.addView(tvAddress);

                TextView tvState = new TextView(ctx);
                String stateDesc = "device".equalsIgnoreCase(dev.state) ? "已连接并就绪" : ("状态: " + dev.state);
                if (!TextUtils.isEmpty(dev.extraInfo)) {
                    stateDesc += " (" + dev.extraInfo + ")";
                }
                tvState.setText(stateDesc);
                tvState.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                tvState.setTextColor(ctx.getColor("device".equalsIgnoreCase(dev.state) ? R.color.primary : R.color.text_muted));
                infoBox.addView(tvState);

                item.addView(infoBox);

                // 断开按钮
                TextView btnDisconnect = new TextView(ctx);
                btnDisconnect.setText("断开");
                btnDisconnect.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                btnDisconnect.setTextColor(ctx.getColor(R.color.err));
                btnDisconnect.setBackgroundResource(R.drawable.bg_btn_danger_small);
                btnDisconnect.setGravity(Gravity.CENTER);
                int px = Math.round(12f * density);
                int h = Math.round(30f * density);
                LinearLayout.LayoutParams lpBtn = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, h);
                btnDisconnect.setLayoutParams(lpBtn);
                btnDisconnect.setPadding(px, 0, px, 0);
                btnDisconnect.setClickable(true);
                btnDisconnect.setFocusable(true);
                btnDisconnect.setOnClickListener(x -> disconnectRemoteAsync(dev.address));

                item.addView(btnDisconnect);
                layoutDevices.addView(item);
            }
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        // 核心同步机制：每次从外部编辑器切回 App 时，自动重新解析底层物理文件，实现 100% 实时双向同步
        refreshAllAsync();
        refreshSshAllAsync();
    }

    private void openFileWithExternalApp(String absolutePath) {
        if (!isAdded()) return;
        executor.execute(() -> {
            // 确保物理文件已落盘
            if (absolutePath.contains("ssh")) {
                sshManager.getSavedHosts();
            } else {
                adbManager.getConnectedDevices();
            }

            // 方式 1: 直接通过系统的 Root 特权发送广播/命令呼起外部应用选择器 (不受沙箱与 FileUriExposedException 限制)
            String amCmd = "am start -a android.intent.action.VIEW -d \"file://" + absolutePath + "\" -t \"*/*\" 2>&1";
            String res = adbManager.execRoot(amCmd);

            mainHandler.post(() -> {
                if (!isAdded()) return;
                if (res != null && (res.contains("Starting: Intent") || res.contains("Warning: Activity not started"))) {
                    ToastHelper.show(requireContext(), "已呼起外部应用");
                } else {
                    // 方式 2: 降级尝试标准 Android 选择器
                    try {
                        android.os.StrictMode.setVmPolicy(new android.os.StrictMode.VmPolicy.Builder().build());
                        android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                        intent.setDataAndType(android.net.Uri.fromFile(new java.io.File(absolutePath)), "*/*");
                        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(android.content.Intent.createChooser(intent, "选择外部应用打开"));
                    } catch (Throwable t) {
                        ToastHelper.show(requireContext(), "调用外部应用失败：" + t.getMessage());
                    }
                }
            });
        });
    }

    private void openSshConfigEditor() {
        if (!isAdded() || getView() == null || executor.isShutdown()) return;
        final int generation = sshViewGeneration;
        if (btnOpenSshConfig != null) btnOpenSshConfig.setEnabled(false);
        executor.execute(() -> {
            SshManager.ConfigSnapshot snapshot = sshManager.readConfigSnapshot();
            mainHandler.post(() -> {
                if (!isCurrentSshView(generation)) return;
                if (btnOpenSshConfig != null) btnOpenSshConfig.setEnabled(true);
                if (!TextUtils.isEmpty(snapshot.error)) {
                    showSshDetails("无法读取 SSH 配置", snapshot.error);
                    return;
                }
                showSshConfigEditor(snapshot);
            });
        });
    }

    private void showSshConfigEditor(SshManager.ConfigSnapshot snapshot) {
        if (!isAdded() || getView() == null) return;
        final int generation = sshViewGeneration;
        Context ctx = requireContext();
        SshDialogContent content = new SshDialogContent(ctx, "编辑 SSH 配置", "校验并保存", "取消");
        content.body.addView(sshDialogBody("修改 /root/.ssh/config。保存前检查语法；若文件已被其他操作修改，将保留输入并拒绝覆盖。"));
        EditText editor = new EditText(ctx);
        editor.setText(snapshot.content);
        editor.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        editor.setTypeface(android.graphics.Typeface.MONOSPACE);
        editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        editor.setGravity(Gravity.TOP | Gravity.START);
        editor.setMinLines(8);
        editor.setBackgroundResource(R.drawable.bg_input);
        editor.setTextColor(ctx.getColor(R.color.text));
        int padding = Math.round(12f * ctx.getResources().getDisplayMetrics().density);
        editor.setPadding(padding, padding, padding, padding);
        content.body.addView(editor, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView status = sshDialogBody("");
        content.body.addView(status);
        androidx.appcompat.app.AlertDialog dialog = new DshaDialogBuilder(ctx)
                .setView(content.root).create();
        content.negative.setOnClickListener(v -> dialog.dismiss());
        content.positive.setOnClickListener(v -> {
            if (!isCurrentSshView(generation) || executor.isShutdown()) return;
            final String text = editor.getText().toString();
            invalidateSshOperations();
            editor.setEnabled(false);
            content.positive.setEnabled(false);
            content.negative.setEnabled(false);
            dialog.setCancelable(false);
            status.setText("正在校验并保存…");
            executor.execute(() -> {
                SshManager.TestResult result = sshManager.saveConfigIfUnchanged(snapshot, text);
                mainHandler.post(() -> {
                    if (!isCurrentSshView(generation) || !dialog.isShowing()) return;
                    editor.setEnabled(true);
                    content.positive.setEnabled(true);
                    content.negative.setEnabled(true);
                    dialog.setCancelable(true);
                    if (result.isSuccess()) {
                        clearSshChecks();
                        dialog.dismiss();
                        refreshSshAllAsync();
                        showSshDetails("SSH 配置已保存", result.message);
                    } else {
                        status.setText(result.message);
                    }
                });
            });
        });
        trackSshDialog(dialog);
        dialog.show();
    }

    private TextView sshDialogBody(String message) {
        Context ctx = requireContext();
        TextView body = new TextView(ctx);
        int padding = Math.round(8f * ctx.getResources().getDisplayMetrics().density);
        body.setPadding(padding, padding, padding, padding);
        body.setText(message);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        body.setTextColor(ctx.getColor(R.color.text));
        body.setTextIsSelectable(true);
        return body;
    }

    private void showSshDetails(String title, String message) {
        if (!isAdded() || getView() == null) return;
        SshDialogContent content = new SshDialogContent(requireContext(), title, "关闭", null);
        content.body.addView(sshDialogBody(message));
        androidx.appcompat.app.AlertDialog dialog = new DshaDialogBuilder(requireContext())
                .setView(content.root)
                .create();
        content.positive.setOnClickListener(v -> dialog.dismiss());
        trackSshDialog(dialog);
        dialog.show();
    }

    private void trackSshDialog(androidx.appcompat.app.AlertDialog dialog) {
        sshDialogs.add(dialog);
        dialog.setOnDismissListener(d -> sshDialogs.remove(dialog));
    }

    /** No login credentials are sent until the user has verified an unknown/changed host. */
    private void withTrustedSshHost(SshManager.HostProfile h, Runnable action) {
        if (!isAdded() || getView() == null || executor.isShutdown()) return;
        if (sshTrustBusy) {
            ToastHelper.show(requireContext(), "正在校验主机身份，请等待当前检查或关闭确认窗口");
            return;
        }
        final int generation = sshViewGeneration;
        final int configGeneration = sshConfigGeneration;
        sshTrustBusy = true;
        ToastHelper.show(requireContext(), "正在校验 " + h.name + " 的主机身份…");
        executor.execute(() -> {
            String snapshot = sshManager.readCheckSnapshot(h);
            if (TextUtils.isEmpty(snapshot)) {
                mainHandler.post(() -> {
                    if (!isCurrentSshOperation(generation, configGeneration)) return;
                    sshTrustBusy = false;
                    rejectStaleSshResult();
                });
                return;
            }
            SshManager.HostTrust trust = sshManager.inspectHostTrust(h);
            String after = sshManager.readCheckSnapshot(h);
            mainHandler.post(() -> {
                if (!isCurrentSshOperation(generation, configGeneration)) return;
                if (!sameSshSnapshot(snapshot, after)) {
                    sshTrustBusy = false;
                    rejectStaleSshResult();
                    return;
                }
                if ("known".equals(trust.state)) {
                    sshTrustBusy = false;
                    recordSshCheck(h, snapshot, SshCheckState.Part.IDENTITY, SshCheckState.Result.PASSED);
                    refreshSshAllAsync();
                    action.run();
                    return;
                }
                if (!"unknown".equals(trust.state) && !"changed".equals(trust.state)) {
                    sshTrustBusy = false;
                    recordSshCheck(h, snapshot, SshCheckState.Part.IDENTITY, SshCheckState.Result.FAILED);
                    refreshSshAllAsync();
                    showSshDetails("主机身份校验失败", trust.message);
                    return;
                }
                boolean changed = "changed".equals(trust.state);
                recordSshCheck(h, snapshot, SshCheckState.Part.IDENTITY,
                        changed ? SshCheckState.Result.CHANGED : SshCheckState.Result.UNTRUSTED);
                refreshSshAllAsync();
                String message = h.name + " · " + h.host + ":" + h.port
                        + (changed ? "\n\n服务器身份与已保存记录不同。请先确认是否重装系统或更换主机。"
                                   : "\n\n首次连接，需要先核对服务器身份。")
                        + (TextUtils.isEmpty(trust.oldFingerprints) ? ""
                                : "\n\n已保存指纹：\n" + trust.oldFingerprints)
                        + "\n\n本次指纹：\n" + trust.newFingerprints
                        + "\n\n请通过可信的服务器控制台核对以上指纹。核对一致后才能确认；仅能收到指纹不代表已验证身份。";
                SshDialogContent content = new SshDialogContent(requireContext(),
                        changed ? "服务器身份发生变化" : "确认服务器身份",
                        changed ? "已核对，更新信任" : "已核对，信任并继续", "取消");
                content.body.addView(sshDialogBody(message));
                androidx.appcompat.app.AlertDialog dialog = new DshaDialogBuilder(requireContext())
                        .setView(content.root)
                        .create();
                content.negative.setOnClickListener(v -> dialog.dismiss());
                sshTrustDialog = dialog;
                dialog.setOnDismissListener(d -> {
                    if (sshTrustDialog != dialog) return;
                    sshTrustDialog = null;
                    if (isCurrentSshOperation(generation, configGeneration)) sshTrustBusy = false;
                });
                dialog.show();
                content.positive.setOnClickListener(v -> {
                            if (!isCurrentSshOperation(generation, configGeneration)) return;
                            // Dismiss notifications may arrive later; only the confirm callback unlocks.
                            sshTrustDialog = null;
                            sshTrustBusy = true;
                            dialog.dismiss();
                            executor.execute(() -> {
                                if (!sameSshSnapshot(snapshot, sshManager.readCheckSnapshot(h))) {
                                    mainHandler.post(() -> {
                                        if (!isCurrentSshOperation(generation, configGeneration)) return;
                                        sshTrustBusy = false;
                                        rejectStaleSshResult();
                                    });
                                    return;
                                }
                                SshManager.TestResult result = sshManager.confirmHostTrust(h, trust);
                                String confirmedSnapshot = sshManager.readCheckSnapshot(h);
                                mainHandler.post(() -> {
                                    if (!isCurrentSshOperation(generation, configGeneration)) return;
                                    sshTrustBusy = false;
                                    if (TextUtils.isEmpty(confirmedSnapshot)) {
                                        rejectStaleSshResult();
                                        return;
                                    }
                                    if (result.isSuccess()) {
                                        recordSshCheck(h, confirmedSnapshot, SshCheckState.Part.IDENTITY, SshCheckState.Result.PASSED);
                                        refreshSshAllAsync();
                                        action.run();
                                    } else {
                                        recordSshCheck(h, confirmedSnapshot, SshCheckState.Part.IDENTITY, SshCheckState.Result.FAILED);
                                        refreshSshAllAsync();
                                        showSshDetails("保存信任失败", result.message);
                                    }
                                });
                            });
                        });
            });
        });
    }

    private boolean isCurrentSshView(int generation) {
        return generation == sshViewGeneration && isAdded() && getView() != null;
    }

    private boolean isCurrentSshOperation(int generation, int configGeneration) {
        return isCurrentSshView(generation) && configGeneration == sshConfigGeneration;
    }

    private boolean sameSshSnapshot(String before, String after) {
        return !TextUtils.isEmpty(before) && before.equals(after);
    }

    private boolean requireSshSnapshot(String snapshot, int generation, int configGeneration) {
        if (!TextUtils.isEmpty(snapshot)) return true;
        mainHandler.post(() -> {
            if (isCurrentSshOperation(generation, configGeneration)) rejectStaleSshResult();
        });
        return false;
    }

    private void invalidateSshOperations() {
        sshConfigGeneration++;
        sshTrustBusy = false;
        if (sshTrustDialog != null) {
            sshTrustDialog.dismiss();
            sshTrustDialog = null;
        }
    }

    private void rejectStaleSshResult() {
        clearSshChecks();
        refreshSshAllAsync();
        ToastHelper.show(requireContext(), "主机配置已变化或无法读取快照，请重新检查；旧结果未保存");
    }

    private void showUnrecordedSshResult(String title, String message) {
        clearSshChecks();
        refreshSshAllAsync();
        showSshDetails(title, message + "\n\n凭据或配置在操作期间发生变化（例如首次生成本机密钥），"
                + "本次结果未写入最近检查。请重新检查认证与 Environment 状态。");
    }

    private void recordSshCheck(SshManager.HostProfile h, String snapshot,
                                SshCheckState.Part part, SshCheckState.Result result) {
        if (TextUtils.isEmpty(snapshot)) return;
        String key = SshCheckState.storageKey(h.name);
        SshCheckState state = SshCheckState.restore(sshCheckPreferences.getString(key, ""), snapshot)
                .with(part, result, System.currentTimeMillis());
        sshCheckStates.put(h.name, state);
        sshStateRevision++;
        sshCheckPreferences.edit().putString(key, state.encode()).apply();
    }

    private void removeSshCheck(String name) {
        sshCheckStates.remove(name);
        sshStateRevision++;
        sshCheckPreferences.edit().remove(SshCheckState.storageKey(name)).apply();
    }

    private void clearSshChecks() {
        sshCheckStates.clear();
        sshStateRevision++;
        sshCheckPreferences.edit().clear().apply();
    }

    private void checkSshEnvironmentAsync(SshManager.HostProfile h) {
        if (!isAdded() || getView() == null) return;
        final int generation = sshViewGeneration;
        final int configGeneration = sshConfigGeneration;
        ToastHelper.show(requireContext(), "正在检查 " + h.name + " 的 Environment 条件…");
        executor.execute(() -> {
            String snapshot = sshManager.readCheckSnapshot(h);
            if (!requireSshSnapshot(snapshot, generation, configGeneration)) return;
            SshManager.TestResult result = sshManager.checkEnvironment(h);
            String after = sshManager.readCheckSnapshot(h);
            mainHandler.post(() -> {
                if (!isCurrentSshOperation(generation, configGeneration)) return;
                if (!sameSshSnapshot(snapshot, after)) { rejectStaleSshResult(); return; }
                recordSshCheck(h, snapshot, SshCheckState.Part.ENVIRONMENT,
                        result.isSuccess() ? SshCheckState.Result.PASSED : SshCheckState.Result.FAILED);
                refreshSshAllAsync();
                showSshDetails("Environment 检查 · " + h.name, result.message);
            });
        });
    }

    private void pushKeyToHostAsync(SshManager.HostProfile h, String overridePassword) {
        if (!isAdded() || getView() == null) return;
        final int generation = sshViewGeneration;
        final int configGeneration = sshConfigGeneration;
        ToastHelper.show(requireContext(), "正在向 " + h.name + " 推送本机公钥并配对...");
        executor.execute(() -> {
            String snapshot = sshManager.readCheckSnapshot(h);
            if (!requireSshSnapshot(snapshot, generation, configGeneration)) return;
            String res = sshManager.pushPublicKeyToHost(h, overridePassword);
            String after = sshManager.readCheckSnapshot(h);
            mainHandler.post(() -> {
                if (!isCurrentSshOperation(generation, configGeneration)) return;
                if (!sameSshSnapshot(snapshot, after)) {
                    showUnrecordedSshResult("推送公钥 · " + h.name, res);
                    return;
                }
                // Push is not an authentication/Environment check; recheck after remote changes.
                recordSshCheck(h, snapshot, SshCheckState.Part.AUTHENTICATION, SshCheckState.Result.UNKNOWN);
                showSshDetails("推送公钥 · " + h.name, res);
                refreshSshAllAsync();
            });
        });
    }

    private void testSshConnectionAsync(SshManager.HostProfile h) {
        withTrustedSshHost(h, () -> testTrustedSshConnectionAsync(h));
    }

    private void testTrustedSshConnectionAsync(SshManager.HostProfile h) {
        if (!isAdded() || getView() == null) return;
        final int generation = sshViewGeneration;
        final int configGeneration = sshConfigGeneration;
        ToastHelper.show(requireContext(), "正在测试与 " + h.name + " 的连接...");
        executor.execute(() -> {
            String snapshot = sshManager.readCheckSnapshot(h);
            if (!requireSshSnapshot(snapshot, generation, configGeneration)) return;
            SshManager.TestResult res = sshManager.testConnection(h, null);
            String after = sshManager.readCheckSnapshot(h);
            mainHandler.post(() -> {
                if (!isCurrentSshOperation(generation, configGeneration)) return;
                if (!sameSshSnapshot(snapshot, after)) { rejectStaleSshResult(); return; }
                if (res.isSuccess()) {
                    recordSshCheck(h, snapshot, SshCheckState.Part.AUTHENTICATION, SshCheckState.Result.PASSED);
                    refreshSshAllAsync();
                    showSshDetails("SSH 登录测试通过", res.message);
                } else if (res.isNeedPassword()) {
                    recordSshCheck(h, snapshot, SshCheckState.Part.AUTHENTICATION, SshCheckState.Result.NEED_PASSWORD);
                    refreshSshAllAsync();
                    showSshPasswordDialog(h);
                } else {
                    recordSshCheck(h, snapshot, SshCheckState.Part.AUTHENTICATION, SshCheckState.Result.FAILED);
                    refreshSshAllAsync();
                    showSshDetails("SSH 登录测试失败", res.message);
                }
            });
        });
    }

    private void showSshPasswordDialog(SshManager.HostProfile h) {
        if (!isAdded() || getView() == null) return;
        final int generation = sshViewGeneration;
        final int configGeneration = sshConfigGeneration;
        Context ctx = requireContext();
        float density = ctx.getResources().getDisplayMetrics().density;

        SshDialogContent content = new SshDialogContent(ctx,
                "SSH 密码验证与配对 · " + h.name, "测试连接", "取消");
        LinearLayout layout = content.body;

        TextView tvSub = new TextView(ctx);
        String targetUser = TextUtils.isEmpty(h.user) ? "root" : h.user;
        tvSub.setText("目标地址: " + targetUser + "@" + h.host + ":" + h.port + "\n公钥免密未通过或该主机需要密码验证，请输入密码：");
        tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvSub.setTextColor(ctx.getColor(R.color.text_muted));
        tvSub.setPadding(0, Math.round(6f * density), 0, Math.round(12f * density));
        layout.addView(tvSub);

        EditText etPassword = new EditText(ctx);
        etPassword.setHint("远程主机密码");
        etPassword.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        etPassword.setBackgroundResource(R.drawable.bg_input);
        etPassword.setTextColor(ctx.getColor(R.color.text));
        etPassword.setHintTextColor(ctx.getColor(R.color.text_muted));
        int padH = Math.round(14f * density);
        int padV = Math.round(10f * density);
        etPassword.setPadding(padH, padV, padH, padV);
        layout.addView(etPassword);

        CheckBox cbPushKey = new CheckBox(ctx);
        cbPushKey.setText("同时推送公钥到该主机（实现后续免密直连）");
        cbPushKey.setChecked(true);
        cbPushKey.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        cbPushKey.setTextColor(ctx.getColor(R.color.text_muted));
        cbPushKey.setPadding(Math.round(4f * density), Math.round(8f * density), 0, Math.round(2f * density));
        layout.addView(cbPushKey);

        CheckBox cbSave = new CheckBox(ctx);
        cbSave.setText("保存此密码（后续直连与免输）");
        cbSave.setChecked(true);
        cbSave.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        cbSave.setTextColor(ctx.getColor(R.color.text_muted));
        cbSave.setPadding(Math.round(4f * density), Math.round(4f * density), 0, Math.round(4f * density));
        layout.addView(cbSave);

        androidx.appcompat.app.AlertDialog dialog = new DshaDialogBuilder(ctx)
                .setView(content.root)
                .create();
        content.negative.setOnClickListener(v -> dialog.dismiss());

        trackSshDialog(dialog);
        dialog.show();

        content.positive.setOnClickListener(view -> {
            if (!isCurrentSshOperation(generation, configGeneration)) return;
            String password = etPassword.getText().toString();
            if (TextUtils.isEmpty(password)) {
                ToastHelper.show(ctx, "请输入远程主机密码");
                return;
            }
            dialog.dismiss();
            ToastHelper.show(ctx, "正在验证 " + h.name + " 连接...");
            final boolean pushKey = cbPushKey.isChecked();
            final boolean savePassword = cbSave.isChecked();
            withTrustedSshHost(h, () -> executor.execute(() -> {
                String snapshot = sshManager.readCheckSnapshot(h);
                if (!requireSshSnapshot(snapshot, generation, configGeneration)) return;
                SshManager.TestResult res = sshManager.testConnection(h, password);
                if (!sameSshSnapshot(snapshot, sshManager.readCheckSnapshot(h))) {
                    mainHandler.post(() -> {
                        if (!isCurrentSshOperation(generation, configGeneration)) return;
                        showUnrecordedSshResult("SSH 登录结果 · " + h.name,
                                res.message + "\n后续公钥推送与密码保存未执行。");
                    });
                    return;
                }
                String pushResult = res.isSuccess() && pushKey
                        ? sshManager.pushPublicKeyToHost(h, password) : "";
                boolean saved = false;
                if (res.isSuccess() && savePassword) {
                    saved = sshManager.savePasswordIfUnchanged(h, password);
                    if (saved) h.password = password;
                }
                final boolean passwordSaved = saved;
                String after = sshManager.readCheckSnapshot(h);
                mainHandler.post(() -> {
                    if (!isCurrentSshOperation(generation, configGeneration)) return;
                    String message = res.message
                            + (savePassword ? (passwordSaved ? "\n密码已保存。" : "\n密码未保存。") : "")
                            + (pushKey && !TextUtils.isEmpty(pushResult) ? "\n" + pushResult : "");
                    if (!sameSshSnapshot(snapshot, after)) {
                        showUnrecordedSshResult("SSH 登录与配对结果 · " + h.name, message);
                        return;
                    }
                    if (res.isSuccess()) {
                        // OpenSSH may succeed with a key even when a password was supplied.
                        recordSshCheck(h, after, SshCheckState.Part.AUTHENTICATION, SshCheckState.Result.PASSED);
                        recordSshCheck(h, after, SshCheckState.Part.ENVIRONMENT, SshCheckState.Result.UNKNOWN);
                        refreshSshAllAsync();
                        showSshDetails("SSH 登录测试通过", message
                                + "\nEnvironment 请使用主机卡片上的检查按钮单独检测。");
                    } else {
                        recordSshCheck(h, after, SshCheckState.Part.AUTHENTICATION, SshCheckState.Result.FAILED);
                        refreshSshAllAsync();
                        showSshDetails("SSH 登录测试失败", res.message);
                    }
                });
            }));
        });
    }

    private void syncActivityTitle(boolean isSubpage) {
        if (!isAdded()) return;
        TextView activityTitle = requireActivity().findViewById(R.id.app_title);
        if (activityTitle != null) {
            activityTitle.setText(isSubpage ? "外部连接" : getString(R.string.nav_settings));
        }
    }

    private void startNsdDiscovery() {
        if (nsdManager == null) {
            try {
                nsdManager = (NsdManager) requireContext().getSystemService(Context.NSD_SERVICE);
            } catch (Throwable ignored) {}
        }
        if (nsdManager == null) return;

        stopNsdDiscovery();
        discoveredDevices.clear();

        pairingDiscoveryListener = new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {}
            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
            @Override
            public void onDiscoveryStarted(String serviceType) {}
            @Override
            public void onDiscoveryStopped(String serviceType) {}
            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                resolveNsdService(serviceInfo, true);
            }
            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {}
        };

        connectDiscoveryListener = new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {}
            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
            @Override
            public void onDiscoveryStarted(String serviceType) {}
            @Override
            public void onDiscoveryStopped(String serviceType) {}
            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                resolveNsdService(serviceInfo, false);
            }
            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {}
        };

        try {
            nsdManager.discoverServices("_adb-tls-pairing._tcp", NsdManager.PROTOCOL_DNS_SD, pairingDiscoveryListener);
            nsdManager.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, connectDiscoveryListener);
        } catch (Throwable ignored) {}
    }

    private void resolveNsdService(NsdServiceInfo serviceInfo, boolean isPairing) {
        if (nsdManager == null) return;
        try {
            nsdManager.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {}
                @Override
                public void onServiceResolved(NsdServiceInfo resolved) {
                    InetAddress host = resolved.getHost();
                    if (host != null) {
                        String ip = host.getHostAddress();
                        int port = resolved.getPort();
                        String name = resolved.getServiceName();
                        if (name == null || name.isEmpty()) name = "Android设备";
                        discoveredDevices.put(ip + ":" + port, new DiscoveredDevice(name, ip, port, isPairing));
                        mainHandler.post(() -> {
                            if (!isAdded()) return;
                            refreshAllAsync();
                        });
                    }
                }
            });
        } catch (Throwable ignored) {}
    }

    private void stopNsdDiscovery() {
        if (nsdManager != null) {
            try {
                if (pairingDiscoveryListener != null) {
                    nsdManager.stopServiceDiscovery(pairingDiscoveryListener);
                    pairingDiscoveryListener = null;
                }
                if (connectDiscoveryListener != null) {
                    nsdManager.stopServiceDiscovery(connectDiscoveryListener);
                    connectDiscoveryListener = null;
                }
            } catch (Throwable ignored) {}
        }
    }

    private void showPairDialog(DiscoveredDevice dev) {
        if (!isAdded()) return;
        Context ctx = requireContext();
        float density = ctx.getResources().getDisplayMetrics().density;

        LinearLayout layout = new LinearLayout(ctx);
        layout.setOrientation(LinearLayout.VERTICAL);
        int p = Math.round(18f * density);
        layout.setPadding(p, p, p, p);

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText("配对设备: " + dev.name);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tvTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tvTitle.setTextColor(ctx.getColor(R.color.text));
        layout.addView(tvTitle);

        TextView tvSub = new TextView(ctx);
        tvSub.setText("目标地址: " + dev.host + ":" + dev.port + "\n请输入目标手机上显示的 6 位配对码");
        tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvSub.setTextColor(ctx.getColor(R.color.text_muted));
        tvSub.setPadding(0, Math.round(6f * density), 0, Math.round(12f * density));
        layout.addView(tvSub);

        EditText etCode = new EditText(ctx);
        etCode.setHint("6 位数字配对码");
        etCode.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        etCode.setBackgroundResource(R.drawable.bg_input);
        etCode.setPadding(Math.round(14f * density), Math.round(10f * density), Math.round(14f * density), Math.round(10f * density));
        layout.addView(etCode);

        androidx.appcompat.app.AlertDialog dialog = new DshaDialogBuilder(ctx)
                .setView(layout)
                .setPositiveButton("配对并连接", null)
                .setNegativeButton("取消", null)
                .create();

        dialog.show();

        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String code = etCode.getText().toString().trim();
            if (code.length() < 6) {
                ToastHelper.show(ctx, "请输入完整的 6 位配对码");
                return;
            }
            dialog.dismiss();
            ToastHelper.show(ctx, "正在配对 " + dev.name + "...");
            executor.execute(() -> {
                String pairRes = adbManager.pairRemote(dev.host + ":" + dev.port, code);
                boolean isPairSuccess = pairRes.contains("成功") || pairRes.contains("建立 TLS");

                String autoConnectMsg = null;
                if (isPairSuccess) {
                    // 自动搜寻同主机的 Connect 连接端口
                    String connectTarget = null;
                    for (DiscoveredDevice d : discoveredDevices.values()) {
                        if (!d.isPairing && d.host.equals(dev.host)) {
                            connectTarget = d.host + ":" + d.port;
                            break;
                        }
                    }
                    if (connectTarget != null) {
                        String connRes = adbManager.connectRemote(connectTarget);
                        autoConnectMsg = "配对成功，已自动连接: " + connRes;
                    } else {
                        autoConnectMsg = "配对成功！请在上方输入该手机显示的调试端口点击连接";
                    }
                    try {
                        Thread.sleep(400);
                    } catch (InterruptedException ignored) {}
                }

                String finalMsg = autoConnectMsg != null ? autoConnectMsg : pairRes;
                mainHandler.post(() -> {
                    if (!isAdded()) return;
                    ToastHelper.show(requireContext(), finalMsg.isEmpty() ? "配对请求已发送" : finalMsg);
                    refreshAllAsync();
                });
            });
        });
    }

    private void copyToClipboard(String text) {
        if (TextUtils.isEmpty(text)) return;
        try {
            ClipboardManager cm = (ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("连接命令", text));
                ToastHelper.show(requireContext(), "命令/公钥已复制到剪贴板");
            }
        } catch (Throwable e) {
            ToastHelper.show(requireContext(), "复制失败");
        }
    }

    @Override
    public void onDestroyView() {
        sshViewGeneration++;
        sshTrustBusy = false;
        if (sshTrustDialog != null) {
            sshTrustDialog.dismiss();
            sshTrustDialog = null;
        }
        for (androidx.appcompat.app.AlertDialog dialog : new ArrayList<>(sshDialogs)) dialog.dismiss();
        sshDialogs.clear();
        super.onDestroyView();
        stopNsdDiscovery();
        syncActivityTitle(false);
        executor.shutdown();
    }
}
