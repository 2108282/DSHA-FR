package com.deepseekharness.app.ui.contract;

import com.deepseekharness.app.core.PluginRepository;

/**
 * 插件页用户交互契约：所有按钮及列表条目操作行为定义。
 */
public interface PluginActions {
    void onSelectTab(boolean showMarket);
    void onRefreshClick();
    void onLinkChanged(String link);
    void onPasteLinkClick();
    void onInstallLinkClick();
    void onChinaRegistryChanged(boolean enabled);
    void onImportClick(boolean alternative);
    void onExportClick();
    void onSearchQueryChanged(String query);
    void onHideBuiltinChanged(boolean hide);
    void onToggleSortClick();
    void onStatusMessageClick();
    void onToggleItem(PluginRepository.Item item, boolean enabled);
    void onUninstallClick(PluginRepository.Item item);
    void onUpdateClick(PluginRepository.Item item);
    void onRollbackClick(PluginRepository.Item item);
}
