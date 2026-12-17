package com.deepseekharness.app.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import com.deepseekharness.app.util.ToastHelper;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.widget.NestedScrollView;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.ViewModelProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.deepseekharness.app.R;
import com.deepseekharness.app.core.PluginRepository;
import com.deepseekharness.app.ui.contract.PluginActions;
import com.deepseekharness.app.ui.contract.PluginPresenter;
import com.deepseekharness.app.ui.contract.PluginUiState;
import com.deepseekharness.app.util.PluginInstallPath;

import java.util.ArrayList;
import java.util.List;

/**
 * 插件页：负责 UI 表现层挂载与纯渲染，所有交互派发至 PluginActions 契约。
 */
public class PluginFragment extends Fragment implements PluginPresenter.ViewCallback {

    private PluginRepository repository;
    private PluginPresenter presenter;
    private PluginActions actions;

    private View root;
    private NestedScrollView pluginScroll;
    private ModernSegmentedView modernSegmentedTabs;
    private ImageView btnRefresh;
    private View pluginLinkSection;
    private EditText linkInput;
    private TextView linkHint;
    private TextView btnPluginPaste;
    private TextView btnPluginInstall;
    private View pluginRegistryRow;
    private DshaToggle pluginChinaRegistry;
    private TextView btnImport;
    private TextView btnExport;
    private TextView btnImportFallback;
    private View pluginStatusCard;
    private View pluginStatusDot;
    private CapsuleProgressView pluginBusy;
    private TextView statusText;
    private View marketHelp;
    private View panelMarketContainer;
    private LinearLayout installedControls;
    private EditText searchInput;
    private TextView btnOnlyCustom;
    private TextView pluginCount;
    private TextView btnSort;
    private TextView pluginEmpty;
    private RecyclerView pluginList;

    private final List<PluginRepository.Item> visibleItems = new ArrayList<>();
    private final Adapter adapter = new Adapter();
    private String checkingPluginName;
    private String lastCheckedPluginName;
    private boolean lastPluginCheckFailed;

    private ArrayList<String> pendingExports = new ArrayList<>();
    private String pendingExportMode = "";
    private Uri pendingImport;
    private AlertDialog previewDialog;

    private final ActivityResultLauncher<String> readPermission = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), allowed -> {
                Uri selected = pendingImport;
                pendingImport = null;
                if (allowed && selected != null) repository.importArchive(selected);
                else repository.selectionMessage("未获得文件读取权限，请改用系统文件选择器导入。");
            });

    private final ActivityResultLauncher<Intent> importPicker = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (repository == null) repository = new ViewModelProvider(requireActivity()).get(PluginRepository.class);
                Intent data = result.getData();
                Uri uri = data == null ? null : data.getData();
                if (uri == null && data != null && data.getClipData() != null && data.getClipData().getItemCount() > 0) {
                    uri = data.getClipData().getItemAt(0).getUri();
                }
                if (result.getResultCode() != android.app.Activity.RESULT_OK || uri == null) {
                    repository.selectionMessage("未选择文件或文件管理器未返回文件。可点「其他文件选择器」重试，选择 ZIP / TAR.GZ 插件包。");
                    return;
                }
                if (!"content".equals(uri.getScheme()) && !"file".equals(uri.getScheme())) {
                    repository.selectionMessage("文件管理器返回的地址无法读取，请改用系统文件选择器。");
                    return;
                }
                if ("file".equals(uri.getScheme()) && android.os.Build.VERSION.SDK_INT < 30
                        && requireContext().checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    pendingImport = uri;
                    readPermission.launch(android.Manifest.permission.READ_EXTERNAL_STORAGE);
                    return;
                }
                repository.importArchive(uri);
            });

    private final ActivityResultLauncher<String> exportPicker = registerForActivityResult(
            new ActivityResultContracts.CreateDocument("application/gzip"), uri -> {
                String mode = pendingExportMode;
                ArrayList<String> exports = new ArrayList<>(pendingExports);
                pendingExports.clear();
                pendingExportMode = "";
                if (uri == null || exports.isEmpty()) return;
                if (repository == null) repository = new ViewModelProvider(requireActivity()).get(PluginRepository.class);
                if (PluginPresenter.EXPORT_OFFICIAL_SINGLE.equals(mode)) {
                    repository.exportOfficialArchive(exports.get(0), uri);
                } else {
                    repository.exportArchives(exports, uri);
                }
            });

    private final ActivityResultLauncher<Intent> exportTreePicker = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (repository == null) repository = new ViewModelProvider(requireActivity()).get(PluginRepository.class);
                Intent data = result.getData();
                Uri treeUri = data == null ? null : data.getData();
                ArrayList<String> exports = new ArrayList<>(pendingExports);
                String mode = pendingExportMode;
                pendingExports.clear();
                pendingExportMode = "";
                if (result.getResultCode() != android.app.Activity.RESULT_OK || treeUri == null) {
                    repository.selectionMessage("未选择保存目录，官方兼容插件包未导出。");
                    return;
                }
                if (PluginPresenter.EXPORT_OFFICIAL_MULTI.equals(mode) && !exports.isEmpty()) {
                    repository.exportOfficialPackages(exports, treeUri);
                }
            });

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle state) {
        return inflater.inflate(R.layout.fragment_plugins, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle saved) {
        root = view;
        repository = new ViewModelProvider(requireActivity()).get(PluginRepository.class);
        presenter = new PluginPresenter(requireActivity(), repository, this);
        actions = presenter;

        // 1. 获取所有控件引用
        pluginScroll = view.findViewById(R.id.pluginScroll);
        modernSegmentedTabs = view.findViewById(R.id.modernSegmentedTabs);
        if (modernSegmentedTabs != null) {
            modernSegmentedTabs.setOnTabSelectedListener(index -> {
                if (actions != null) actions.onSelectTab(index == 0);
            });
        }
        btnRefresh = view.findViewById(R.id.btnRefresh);
        pluginLinkSection = view.findViewById(R.id.pluginLinkSection);
        linkInput = view.findViewById(R.id.appbar_github_input);
        linkHint = view.findViewById(R.id.pluginLinkHint);
        btnPluginPaste = view.findViewById(R.id.btnPluginPaste);
        btnPluginInstall = view.findViewById(R.id.btnPluginInstall);
        pluginRegistryRow = view.findViewById(R.id.pluginRegistryRow);
        pluginChinaRegistry = view.findViewById(R.id.pluginChinaRegistry);
        pluginChinaRegistry.setChecked(repository.isChinaRegistryEnabled(), false, false);
        pluginChinaRegistry.setOnCheckedChangeListener((toggle, checked) -> actions.onChinaRegistryChanged(checked));
        pluginRegistryRow.setOnClickListener(v -> pluginChinaRegistry.toggle());
        btnImport = view.findViewById(R.id.btnImport);
        btnExport = view.findViewById(R.id.btnExport);
        btnImportFallback = view.findViewById(R.id.btnImportFallback);
        if (btnImportFallback != null) {
            btnImportFallback.setPaintFlags(btnImportFallback.getPaintFlags() | android.graphics.Paint.UNDERLINE_TEXT_FLAG);
        }
        pluginStatusCard = view.findViewById(R.id.pluginStatusCard);
        pluginStatusDot = view.findViewById(R.id.pluginStatusDot);
        pluginBusy = view.findViewById(R.id.pluginBusy);
        statusText = view.findViewById(R.id.statusText);
        marketHelp = view.findViewById(R.id.marketHelp);
        panelMarketContainer = view.findViewById(R.id.panelMarketContainer);
        installedControls = view.findViewById(R.id.installedControls);
        searchInput = view.findViewById(R.id.pluginSearch);
        btnOnlyCustom = view.findViewById(R.id.btnOnlyCustom);
        pluginCount = view.findViewById(R.id.pluginCount);
        btnSort = view.findViewById(R.id.btnSort);
        pluginEmpty = view.findViewById(R.id.pluginEmpty);
        pluginList = view.findViewById(R.id.pluginList);

        pluginList.setLayoutManager(new LinearLayoutManager(requireContext()));
        pluginList.setNestedScrollingEnabled(false);
        pluginList.setItemAnimator(null);
        pluginList.setAdapter(adapter);

        // 2. 恢复状态或处理参数
        if (getArguments() != null && getArguments().getBoolean("show_installed", false)) {
            presenter.setMarket(false);
        }
        if (saved != null) {
            presenter.setMarket(saved.getBoolean("market", true));
            presenter.setEnabledFirst(saved.getBoolean("enabledFirst", false));
            ArrayList<String> names = saved.getStringArrayList("pendingExports");
            if (names != null) pendingExports = names;
            pendingExportMode = saved.getString("pendingExportMode", "");
            String imported = saved.getString("pendingImport");
            if (imported != null) pendingImport = Uri.parse(imported);
        }

        // 3. 事件契约绑定（单行派发，业务与视图完全解耦）
        btnRefresh.setOnClickListener(v -> actions.onRefreshClick());
        btnPluginInstall.setOnClickListener(v -> actions.onInstallLinkClick());
        btnPluginPaste.setOnClickListener(v -> actions.onPasteLinkClick());
        btnImport.setOnClickListener(v -> actions.onImportClick(false));
        btnImportFallback.setOnClickListener(v -> actions.onImportClick(true));
        btnExport.setOnClickListener(v -> actions.onExportClick());
        btnSort.setOnClickListener(v -> actions.onToggleSortClick());
        statusText.setOnClickListener(v -> actions.onStatusMessageClick());

        if (btnOnlyCustom != null) {
            btnOnlyCustom.setOnClickListener(v -> {
                boolean currentHide = presenter != null && presenter.isHideBuiltin();
                if (actions != null) actions.onHideBuiltinChanged(!currentHide);
            });
        }

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                actions.onSearchQueryChanged(s.toString());
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        linkInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                actions.onLinkChanged(s.toString());
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        linkInput.setOnEditorActionListener((v, action, event) -> {
            if (action == EditorInfo.IME_ACTION_GO || action == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_UP)) {
                actions.onInstallLinkClick();
                return true;
            }
            return false;
        });

        // 4. 观察 Repository 状态流
        repository.state().observe(getViewLifecycleOwner(), state -> {
            presenter.updateRepoState(state);
            checkShowInstallPreview();
            if (!state.busy) PluginInstalledDialog.showIfPending(requireActivity(), repository);
        });
        repository.preview().observe(getViewLifecycleOwner(), preview -> {
            if (preview != null) checkShowInstallPreview();
        });
        repository.pendingActivation().observe(getViewLifecycleOwner(), installed -> {
            if (installed != null) PluginInstalledDialog.showIfPending(requireActivity(), repository);
        });

        if (!repository.isBusy() && ((saved == null && getArguments() != null && getArguments().getBoolean("show_installed", false))
                || repository.state().getValue() == null
                || repository.state().getValue().items.isEmpty())) {
            repository.refresh();
        }

        presenter.recalculateState();
        MonetEngine.applyToViewTree(view, MonetEngine.resolveCurrentPalette(requireContext()));
    }

    @Override
    public void onResume() {
        super.onResume();
        if (repository != null) PluginInstalledDialog.showIfPending(requireActivity(), repository);
    }

    boolean selectAdjacentPluginTab(int offset) {
        if (root == null || presenter == null || actions == null) return false;
        int current = presenter.isMarket() ? 0 : 1;
        int target = current + offset;
        if (target < 0 || target > 1) return false;
        actions.onSelectTab(target == 0);
        return true;
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle state) {
        super.onSaveInstanceState(state);
        if (presenter != null) {
            state.putBoolean("market", presenter.isMarket());
            state.putBoolean("enabledFirst", presenter.isEnabledFirst());
        }
        state.putStringArrayList("pendingExports", pendingExports);
        state.putString("pendingExportMode", pendingExportMode);
        if (pendingImport != null) state.putString("pendingImport", pendingImport.toString());
    }

    @Override
    public void onDestroyView() {
        if (previewDialog != null) {
            previewDialog.dismiss();
            previewDialog = null;
        }
        if (pluginList != null) pluginList.setAdapter(null);
        root = null;
        pluginScroll = null;
        modernSegmentedTabs = null;
        btnRefresh = null;
        pluginLinkSection = null;
        linkInput = null;
        linkHint = null;
        btnPluginPaste = null;
        btnPluginInstall = null;
        pluginRegistryRow = null;
        pluginChinaRegistry = null;
        btnImport = null;
        btnExport = null;
        btnImportFallback = null;
        pluginStatusCard = null;
        pluginStatusDot = null;
        pluginBusy = null;
        statusText = null;
        marketHelp = null;
        panelMarketContainer = null;
        installedControls = null;
        searchInput = null;
        btnOnlyCustom = null;
        pluginCount = null;
        btnSort = null;
        pluginEmpty = null;
        pluginList = null;
        presenter = null;
        actions = null;
        super.onDestroyView();
    }

    /**
     * 单一渲染入口：集中将 PluginUiState 的状态快照映射到各个 View 上。
     */
    @Override
    public void onRender(PluginUiState state) {
        if (!isAdded() || root == null) return;

        // 1. Tab 切换与区块显隐
        if (panelMarketContainer != null) panelMarketContainer.setVisibility(state.isMarketTab ? View.VISIBLE : View.GONE);
        if (installedControls != null) installedControls.setVisibility(state.isMarketTab ? View.GONE : View.VISIBLE);

        if (modernSegmentedTabs != null) {
            int targetIndex = state.isMarketTab ? 0 : 1;
            if (modernSegmentedTabs.getSelectedIndex() != targetIndex) {
                modernSegmentedTabs.setSelectedIndex(targetIndex, true);
            }
        }

        // 2. 状态条与加载进度 (在市场页面操作时平滑浮现精致状态卡片)
        boolean hasStatusMsg = state.statusMessage != null && !state.statusMessage.trim().isEmpty();
        boolean showStatusCard = state.isBusy || (hasStatusMsg && (state.isMarketTab
                || !"插件管理功能正常".equals(state.statusMessage)));
        if (pluginStatusCard != null) {
            pluginStatusCard.setVisibility(showStatusCard ? View.VISIBLE : View.GONE);
        }
        if (pluginStatusDot != null) {
            pluginStatusDot.setBackgroundResource(state.isBusy ? R.drawable.dot_warn : R.drawable.dot_active);
        }
        if (pluginBusy != null) {
            pluginBusy.setVisibility(state.isBusy ? View.VISIBLE : View.GONE);
            if (state.isBusy) pluginBusy.start(); else pluginBusy.stop();
        }
        if (statusText != null) {
            statusText.setText(state.statusMessage);
        }

        // 3. 按钮可用态 (保持 HTML 原画鲜亮 primary 色)
        if (btnPluginInstall != null) btnPluginInstall.setEnabled(!state.isBusy);
        if (linkHint != null) linkHint.setText(state.linkHintText);

        boolean notBusy = !state.isBusy;
        if (pluginRegistryRow != null) pluginRegistryRow.setEnabled(notBusy);
        if (pluginChinaRegistry != null) {
            pluginChinaRegistry.setEnabled(notBusy);
            pluginChinaRegistry.setAlpha(notBusy ? 1f : 0.5f);
        }
        if (btnImport != null) btnImport.setEnabled(notBusy);
        if (btnImportFallback != null) btnImportFallback.setEnabled(notBusy);
        if (btnExport != null) btnExport.setEnabled(notBusy);
        if (btnRefresh != null) btnRefresh.setEnabled(notBusy);

        // 4. 排序与统计
        if (btnSort != null) btnSort.setText(state.sortButtonText);
        if (btnOnlyCustom != null) {
            boolean isCustomOnly = presenter != null && presenter.isHideBuiltin();
            btnOnlyCustom.setText(isCustomOnly ? "显示全部" : "只看自己装的");
            btnOnlyCustom.setTextColor(requireContext().getColor(isCustomOnly ? R.color.primary : R.color.text_secondary));
        }
        if (pluginCount != null) pluginCount.setText(state.countText);

        // 5. 空状态提示
        if (pluginEmpty != null) {
            pluginEmpty.setVisibility(state.isEmptyVisible ? View.VISIBLE : View.GONE);
            pluginEmpty.setText(state.emptyText);
        }

        // 6. 列表数据刷新 (智能比对，坚决杜绝无谓的整表暴力重绘掐死动画)
        boolean itemsChanged = isItemsDifferent(visibleItems, state.displayItems);
        boolean checkingFinished = !state.isBusy && checkingPluginName != null;
        if (checkingFinished) {
            lastCheckedPluginName = checkingPluginName;
            lastPluginCheckFailed = isUpdateCheckError(state.statusMessage);
            checkingPluginName = null;
        }
        if (itemsChanged) {
            visibleItems.clear();
            visibleItems.addAll(state.displayItems);
        }
        if (itemsChanged || checkingFinished || checkingPluginName != null) {
            adapter.notifyDataSetChanged();
        }

        // 7. 安装确认弹窗检测（解析完成时立即弹出）
        checkShowInstallPreview();
    }

    private boolean isUpdateCheckError(String message) {
        if (message == null || message.trim().isEmpty()) return false;
        String text = message.trim();
        return text.contains("失败") || text.contains("错误") || text.contains("网络")
                || text.contains("连接") || text.contains("无法") || text.contains("格式不同")
                || text.contains("不存在") || text.contains("超时");
    }

    private boolean isItemsDifferent(List<PluginRepository.Item> oldList, List<PluginRepository.Item> newList) {
        if (oldList.size() != newList.size()) return true;
        for (int i = 0; i < oldList.size(); i++) {
            PluginRepository.Item a = oldList.get(i);
            PluginRepository.Item b = newList.get(i);
            if (!a.name.equals(b.name) || a.enabled != b.enabled || a.available != b.available
                    || a.updateAvailable != b.updateAvailable || !a.version.equals(b.version)
                    || !a.latestVersion.equals(b.latestVersion)
                    || !a.updatePreviewId.equals(b.updatePreviewId)
                    || !a.updateMessage.equals(b.updateMessage)
                    || !a.installPath.equals(b.installPath)
                    || !a.rollbackVersion.equals(b.rollbackVersion)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void onLaunchImport(Intent intent) {
        importPicker.launch(intent);
    }

    @Override
    public void onLaunchExport(String mode, String fileName, ArrayList<String> selectedPlugins) {
        this.pendingExports = selectedPlugins;
        this.pendingExportMode = mode == null ? PluginPresenter.EXPORT_LOCAL : mode;
        try {
            if (PluginPresenter.EXPORT_OFFICIAL_MULTI.equals(this.pendingExportMode)) {
                exportTreePicker.launch(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE));
            } else {
                exportPicker.launch(fileName == null || fileName.isEmpty() ? "plugins.tar.gz" : fileName);
            }
        } catch (Exception error) {
            pendingExports.clear();
            pendingExportMode = "";
            ToastHelper.makeText(requireContext(), "无法打开保存位置选择器", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onShowInstallPreview(PluginRepository.Preview preview) {
        if (preview != null && repository != null && !repository.isBusy()) {
            showInstallPreview(preview);
        } else {
            checkShowInstallPreview();
        }
    }

    private void checkShowInstallPreview() {
        if (!isAdded() || root == null || previewDialog != null || repository == null) return;
        PluginRepository.Preview preview = repository.preview().getValue();
        if (preview == null || repository.isBusy()) return;
        showInstallPreview(preview);
    }

    private void showInstallPreview(PluginRepository.Preview preview) {
        if (!isAdded() || root == null || previewDialog != null || preview == null) return;

        View dialogView = LayoutInflater.from(requireContext()).inflate(R.layout.dialog_plugin_install_preview, null);
        MonetEngine.PaletteInfo palette = MonetEngine.resolveCurrentPalette(requireContext());
        MonetEngine.applyToViewTree(dialogView, palette);

        TextView tvName = dialogView.findViewById(R.id.dialogPluginName);
        ModernBadgeView badgeVersion = dialogView.findViewById(R.id.dialogPluginVersionBadge);
        ModernBadgeView badgeAuthor = dialogView.findViewById(R.id.dialogPluginAuthorBadge);
        TextView tvDesc = dialogView.findViewById(R.id.dialogPluginDesc);
        TextView tvCompat = dialogView.findViewById(R.id.dialogPluginCompat);
        Button btnCancel = dialogView.findViewById(R.id.btnDialogCancel);
        Button btnConfirm = dialogView.findViewById(R.id.btnDialogConfirm);

        // 解析 preview 文本提取结构化信息
        String raw = preview.description != null ? preview.description.trim() : "";
        String[] lines = raw.split("\n");
        String name = "插件安装包";
        String version = "未知版本";
        String author = "未注明作者";
        StringBuilder descBuilder = new StringBuilder();

        if (lines.length > 0 && lines[0].contains(" · ")) {
            String[] parts = lines[0].split(" · ");
            if (parts.length > 0) name = parts[0].trim();
            if (parts.length > 1) version = parts[1].trim();
        } else if (lines.length > 0 && !lines[0].isEmpty()) {
            name = lines[0].trim();
        }

        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.startsWith("作者：") || line.startsWith("作者:")) {
                author = line.substring(3).trim();
            } else if (!line.isEmpty()) {
                if (descBuilder.length() > 0) descBuilder.append("\n");
                descBuilder.append(line);
            }
        }

        if (tvName != null) tvName.setText(name);
        if (badgeVersion != null) badgeVersion.setBadge(true, version);
        if (badgeAuthor != null) badgeAuthor.setBadge(false, author);
        if (tvDesc != null) {
            tvDesc.setText(descBuilder.length() > 0 ? descBuilder.toString() : "DSHA 官方 / 社区插件扩展包，点击确认即可写入内置运行环境。");
        }
        if (tvCompat != null) {
            tvCompat.setText("• 安装后生效：安装成功后请至启动页重启 DSH 核心服务\n• 隔离安全：独立安装至插件目录，不污染物理宿主系统");
        }

        AlertDialog dialog = new DshaDialogBuilder(requireContext())
                .setView(dialogView)
                .setCancelable(true)
                .setOnCancelListener(d -> repository.discardPreview())
                .create();

        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
        }

        if (btnCancel != null) {
            btnCancel.setOnClickListener(v -> {
                dialog.dismiss();
                repository.discardPreview();
            });
        }
        if (btnConfirm != null) {
            if (palette.isMonetActive) {
                btnConfirm.setBackgroundTintList(android.content.res.ColorStateList.valueOf(palette.primaryColor));
            }
            btnConfirm.setOnClickListener(v -> {
                dialog.dismiss();
                repository.confirmPreview();
            });
        }

        previewDialog = dialog;
        previewDialog.setOnDismissListener(d -> previewDialog = null);
        previewDialog.show();
    }

    @Override
    public void onScrollToTop() {
        if (root == null) return;
        if (linkInput != null) linkInput.clearFocus();
        if (searchInput != null) searchInput.clearFocus();
        InputMethodManager imm = (InputMethodManager) requireContext().getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(root.getWindowToken(), 0);
        if (pluginScroll != null) {
            pluginScroll.post(() -> pluginScroll.scrollTo(0, 0));
        }
    }

    @Override
    public void onSetLinkInputText(String text) {
        if (linkInput != null) linkInput.setText(text);
    }

    private void copyText(String label, String text) {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(android.content.ClipData.newPlainText(label, text));
                ToastHelper.makeText(requireContext(), label + " 已复制", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            ToastHelper.makeText(requireContext(), "复制失败：" + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private class Adapter extends RecyclerView.Adapter<Adapter.Holder> {
        private final java.util.Set<String> expandedPlugins = new java.util.HashSet<>();

        class Holder extends RecyclerView.ViewHolder {
            final TextView name, meta, description;
            final ModernBadgeView statusBadge;
            final DshaToggle toggle;
            final ImageView expandIcon;
            final View detailsPanel;
            ValueAnimator expansionAnimator;
            final TextView detailText;
            final Button btnUpdate, btnRollback;
            final ProgressBar updateProgress;
            final Button btnAddr, btnRename, btnExport, btnUninstall;

            Holder(View view) {
                super(view);
                name = view.findViewById(R.id.pluginName);
                statusBadge = view.findViewById(R.id.pluginStatusBadge);
                meta = view.findViewById(R.id.pluginStatus);
                description = view.findViewById(R.id.pluginDesc);
                toggle = view.findViewById(R.id.pluginToggle);
                expandIcon = view.findViewById(R.id.pluginExpandIcon);
                detailsPanel = view.findViewById(R.id.pluginDetailsPanel);
                detailText = view.findViewById(R.id.pluginDetailText);
                btnUpdate = view.findViewById(R.id.btnPluginUpdate);
                btnRollback = view.findViewById(R.id.btnPluginRollback);
                updateProgress = view.findViewById(R.id.pluginUpdateProgress);
                btnAddr = view.findViewById(R.id.btnPluginAddr);
                btnRename = view.findViewById(R.id.btnPluginRename);
                btnExport = view.findViewById(R.id.btnPluginExport);
                btnUninstall = view.findViewById(R.id.btnPluginUninstall);
            }
        }

        private void cancelExpansion(Holder holder) {
            if (holder.expansionAnimator != null) {
                holder.expansionAnimator.removeAllListeners();
                holder.expansionAnimator.cancel();
                holder.expansionAnimator = null;
            }
            if (holder.expandIcon != null) holder.expandIcon.animate().cancel();
        }

        private void setExpanded(Holder holder, boolean expanded, boolean animate) {
            cancelExpansion(holder);
            View panel = holder.detailsPanel;
            if (panel == null) return;
            ViewGroup.LayoutParams params = panel.getLayoutParams();
            if (!animate || holder.itemView.getWidth() == 0) {
                params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                panel.setLayoutParams(params);
                panel.setAlpha(1f);
                panel.setVisibility(expanded ? View.VISIBLE : View.GONE);
                if (holder.expandIcon != null) holder.expandIcon.setRotation(expanded ? 180f : 0f);
                return;
            }

            int from = panel.getVisibility() == View.VISIBLE ? panel.getHeight() : 0;
            float fromAlpha = panel.getVisibility() == View.VISIBLE ? panel.getAlpha() : 0f;
            int to = 0;
            if (expanded) {
                int width = holder.itemView.getWidth() - holder.itemView.getPaddingLeft()
                        - holder.itemView.getPaddingRight();
                if (params instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams margins = (ViewGroup.MarginLayoutParams) params;
                    width -= margins.leftMargin + margins.rightMargin;
                }
                panel.measure(View.MeasureSpec.makeMeasureSpec(Math.max(0, width), View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                to = panel.getMeasuredHeight();
            }
            params.height = from;
            panel.setLayoutParams(params);
            panel.setAlpha(fromAlpha);
            panel.setVisibility(View.VISIBLE);
            android.view.animation.Interpolator easing =
                    new android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f);
            ValueAnimator animator = ValueAnimator.ofInt(from, to);
            holder.expansionAnimator = animator;
            animator.setDuration(220);
            animator.setInterpolator(easing);
            animator.addUpdateListener(frame -> {
                ViewGroup.LayoutParams current = panel.getLayoutParams();
                current.height = (int) frame.getAnimatedValue();
                panel.setLayoutParams(current);
                panel.setAlpha(fromAlpha + ((expanded ? 1f : 0f) - fromAlpha) * frame.getAnimatedFraction());
            });
            animator.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator animation) {
                    holder.expansionAnimator = null;
                    ViewGroup.LayoutParams current = panel.getLayoutParams();
                    current.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    panel.setVisibility(expanded ? View.VISIBLE : View.GONE);
                    panel.setLayoutParams(current);
                    panel.setAlpha(1f);
                }
            });
            if (holder.expandIcon != null) {
                holder.expandIcon.animate().rotation(expanded ? 180f : 0f)
                        .setDuration(220).setInterpolator(easing).start();
            }
            animator.start();
        }

        @Override
        public void onViewRecycled(@NonNull Holder holder) {
            cancelExpansion(holder);
            super.onViewRecycled(holder);
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int type) {
            return new Holder(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_plugin, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            PluginRepository.Item item = visibleItems.get(position);
            holder.name.setText(item.name);

            // 1. 胶囊状态徽章 (.badge: 纯 Skia 自绘 ModernBadgeView)
            boolean isEnabled = item.enabled;
            if (holder.statusBadge != null) {
                holder.statusBadge.setBadge(isEnabled, isEnabled ? "已启用" : (item.available ? "已禁用" : "缺失"));
            }

            // 2. 元信息
            String typeLabel = item.builtin ? "DSHA 内置插件" : item.official ? "官方核心" : "第三方插件";
            String versionStr = item.version.isEmpty() ? "" : item.version + " · ";
            String updateStr = item.updateAvailable ? " · 可更新：" + item.latestVersion : "";
            holder.meta.setText(versionStr + typeLabel + updateStr);

            // 3. 详细描述
            holder.description.setText(item.description.isEmpty()
                    ? (item.official ? "官方核心" : item.builtin ? "DSHA 内置插件" : "第三方插件") : item.description);

            // 4. 自绘胶囊开关 (DshaToggle - 保护平滑位移动画不被列表刷新打断，严格解绑杜绝复用穿透)
            if (holder.toggle != null) {
                holder.toggle.setOnCheckedChangeListener(null);
                if (holder.toggle.isChecked() != item.enabled) {
                    holder.toggle.setChecked(item.enabled, false);
                }
                holder.toggle.setEnabled(!repository.isBusy() && (item.available || item.enabled));
                holder.toggle.setOnCheckedChangeListener((t, checked) -> {
                    if (actions != null && checked != item.enabled) {
                        if (holder.statusBadge != null) {
                            holder.statusBadge.setBadge(checked, checked ? "已启用" : "已禁用");
                        }
                        actions.onToggleItem(item, checked);
                    }
                });
            }

            // 5. 点击卡片展开折叠内嵌详情；开关与详情中的操作按钮保持独立。
            boolean isExpanded = expandedPlugins.contains(item.name);
            setExpanded(holder, isExpanded, false);
            holder.itemView.setContentDescription(item.name + (isExpanded ? "，已展开详情" : "，点击查看详情"));
            holder.itemView.setOnClickListener(v -> {
                int pos = holder.getAdapterPosition();
                if (pos == RecyclerView.NO_POSITION) return;
                if (expandedPlugins.contains(item.name)) {
                    expandedPlugins.remove(item.name);
                } else {
                    expandedPlugins.add(item.name);
                }
                boolean expanded = expandedPlugins.contains(item.name);
                holder.itemView.setContentDescription(item.name + (expanded ? "，已展开详情" : "，点击查看详情"));
                setExpanded(holder, expanded, true);
            });

            // 6. 展开抽屉内的详情与 4 个小按钮
            String installPath = PluginInstallPath.display(item.installPath);
            if (holder.detailText != null) {
                String curVer = item.version.isEmpty() ? "未知" : "v" + item.version.replace("v", "");
                String latestVerStr;
                if (item.updateAvailable && !item.latestVersion.isEmpty()) {
                    latestVerStr = "v" + item.latestVersion.replace("v", "") + " (有可用更新)";
                } else if (!item.latestVersion.isEmpty()) {
                    latestVerStr = "v" + item.latestVersion.replace("v", "") + " (已是最新)";
                } else if (item.official) {
                    latestVerStr = curVer + " (官方核心)";
                } else {
                    latestVerStr = curVer + " (已就绪)";
                }

                String checkMessage = item.updateMessage == null ? "" : item.updateMessage.trim();
                if (item.name.equals(lastCheckedPluginName) && lastPluginCheckFailed && checkMessage.isEmpty()) {
                    checkMessage = "检查失败，请查看上方操作结果后重试";
                }
                holder.detailText.setText("当前版本：" + curVer
                        + "\n最新版本：" + latestVerStr
                        + (checkMessage.isEmpty() ? "" : "\n检查结果：" + checkMessage)
                        + "\n安装路径：" + installPath);
            }

            if (holder.btnUpdate != null) {
                if (item.official) {
                    holder.btnUpdate.setVisibility(View.GONE);
                    if (holder.updateProgress != null) holder.updateProgress.setVisibility(View.GONE);
                } else {
                    holder.btnUpdate.setVisibility(View.VISIBLE);
                    boolean checking = item.name.equals(checkingPluginName) && repository.isBusy();
                    if (holder.updateProgress != null) {
                        holder.updateProgress.setVisibility(checking ? View.VISIBLE : View.GONE);
                    }
                    holder.btnUpdate.setEnabled(!repository.isBusy());
                    if (checking) {
                        holder.btnUpdate.setText("检查中…");
                    } else if (item.updateAvailable) {
                        holder.btnUpdate.setText("更新至 v" + item.latestVersion.replace("v", ""));
                    } else if ((item.name.equals(lastCheckedPluginName) && lastPluginCheckFailed)
                            || isUpdateCheckError(item.updateMessage)) {
                        holder.btnUpdate.setText("检查失败，重试");
                    } else if (item.updateMessage.contains("来源未提供更高版本")
                            || item.updateMessage.contains("已是最新")) {
                        holder.btnUpdate.setText("暂无更新");
                    } else {
                        holder.btnUpdate.setText("检查更新");
                    }
                    holder.btnUpdate.setOnClickListener(v -> {
                        if (actions != null) {
                            if (!item.updateAvailable) checkingPluginName = item.name;
                            actions.onUpdateClick(item);
                            adapter.notifyDataSetChanged();
                        }
                    });
                }
            }

            if (holder.btnRollback != null) {
                if (item.rollbackVersion != null && !item.rollbackVersion.isEmpty()) {
                    holder.btnRollback.setVisibility(View.VISIBLE);
                    holder.btnRollback.setText("回退至 v" + item.rollbackVersion.replace("v", ""));
                    holder.btnRollback.setEnabled(!repository.isBusy());
                    holder.btnRollback.setOnClickListener(v -> {
                        if (actions != null) actions.onRollbackClick(item);
                    });
                } else {
                    holder.btnRollback.setVisibility(View.GONE);
                }
            }

            if (holder.btnAddr != null) {
                holder.btnAddr.setOnClickListener(v -> {
                    if (!item.source.isEmpty()) {
                        copyText("来源网址", item.source);
                    } else if (item.builtin || item.official) {
                        copyText("来源网址", "https://dsha.cc/");
                    } else {
                        ToastHelper.makeText(requireContext(), "该插件为本地包导入，无在线来源网址", Toast.LENGTH_SHORT).show();
                    }
                });
            }
            if (holder.btnRename != null) {
                holder.btnRename.setOnClickListener(v -> copyText("插件名称", item.name));
            }
            if (holder.btnExport != null) {
                holder.btnExport.setOnClickListener(v -> {
                    ArrayList<String> list = new ArrayList<>();
                    list.add(item.name);
                    if (item.officialExportable) {
                        onLaunchExport(PluginPresenter.EXPORT_OFFICIAL_SINGLE,
                                PluginPresenter.officialFileName(item.name, item.version), list);
                    } else {
                        onLaunchExport(PluginPresenter.EXPORT_LOCAL,
                                PluginPresenter.localArchiveBase(item.name) + ".tar.gz", list);
                    }
                });
            }
            if (holder.btnUninstall != null) {
                holder.btnUninstall.setOnClickListener(v -> {
                    if (item.builtin) {
                        ToastHelper.makeText(requireContext(), "DSHA 系统内置核心插件无法卸载", Toast.LENGTH_SHORT).show();
                    } else if (actions != null) {
                        actions.onUninstallClick(item);
                    }
                });
            }

            // 莫奈全景动态演色适配 (图标盒、图标、更多展开按钮、地址/名称/导出按钮、Toggle 开关)
            MonetEngine.applyToViewTree(holder.itemView, MonetEngine.resolveCurrentPalette(holder.itemView.getContext()));
        }

        @Override
        public int getItemCount() {
            return visibleItems.size();
        }
    }
}
