package com.deepseekharness.app.ui;

import android.app.Dialog;
import android.content.DialogInterface;
import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.fragment.app.DialogFragment;
import androidx.fragment.app.FragmentActivity;
import androidx.fragment.app.FragmentManager;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.ViewModelProvider;

import com.deepseekharness.app.R;
import com.deepseekharness.app.core.PluginRepository;

/** 安装完成后的两个动作；沿用统一 Skia 卡片、莫奈主题和弹窗高度约束。 */
public final class PluginInstalledDialog extends DialogFragment {
    private static final String TAG = "plugin-installed";

    public static void showIfPending(FragmentActivity activity, PluginRepository repository) {
        // 生命周期回调中 FragmentManager 可能仍在执行事务，等本轮回调结束再展示。
        activity.getWindow().getDecorView().post(() -> showPending(activity, repository));
    }

    private static void showPending(FragmentActivity activity, PluginRepository repository) {
        PluginRepository.Installed installed = repository.pendingActivation().getValue();
        FragmentManager manager = activity.getSupportFragmentManager();
        if (installed == null || repository.isBusy() || activity.isFinishing()
                || !activity.getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED)
                || manager.isStateSaved() || manager.findFragmentByTag(TAG) != null) return;
        Bundle args = new Bundle();
        args.putString("installation", installed.id);
        PluginInstalledDialog dialog = new PluginInstalledDialog();
        dialog.setArguments(args);
        dialog.showNow(manager, TAG);
    }

    private PluginRepository repository() {
        return new ViewModelProvider(requireActivity()).get(PluginRepository.class);
    }

    private String installationId() {
        return requireArguments().getString("installation", "");
    }

    @NonNull
    @Override
    public Dialog onCreateDialog(Bundle savedInstanceState) {
        PluginRepository repository = repository();
        PluginRepository.Installed installed = repository.pendingActivation().getValue();
        String names = installed == null ? "" : android.text.TextUtils.join("、", installed.names);
        return DshaCardDialogs.confirm(requireContext(), "插件安装完成",
                names + "\n\n立即启用会尝试热加载；也可以重启 DSH，使已保存的插件配置生效。",
                "重启 DSH", "立即启用", R.drawable.ic_plugins,
                () -> repository.restartAfterInstall(installationId()),
                () -> {
                    PluginRepository.Installed current = repository.pendingActivation().getValue();
                    if (current != null && current.id.equals(installationId())) repository.activateInstalled(current);
                });
    }

    @Override
    public void onResume() {
        super.onResume();
        PluginRepository.Installed installed = repository().pendingActivation().getValue();
        // 进程重建后没有可信安装结果时，不保留可以操作的旧弹窗。
        if (installed == null || !installed.id.equals(installationId())) dismiss();
    }

    @Override
    public void onCancel(@NonNull DialogInterface dialog) {
        repository().dismissActivation(installationId());
        super.onCancel(dialog);
    }
}
