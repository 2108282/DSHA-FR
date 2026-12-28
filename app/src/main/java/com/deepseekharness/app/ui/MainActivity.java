package com.deepseekharness.app.ui;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentFactory;
import androidx.fragment.app.FragmentManager;

import com.deepseekharness.app.R;
import com.deepseekharness.app.core.ConfigStore;
import com.deepseekharness.app.core.HarnessController;
import com.google.android.material.bottomnavigation.BottomNavigationView;

/**
 * 主界面外壳：启动门禁 + 底部导航（启动 / 插件 / 设置 / 终端）+ 顶栏标题 + 关于入口。
 */
public class MainActivity extends AppCompatActivity {

    public static volatile MainActivity current;
    private boolean requestingLocalNetwork;
    private boolean pendingNotificationPrompt;
    private boolean launchedPendingLink;
    private boolean exactAlarmRootBusy;
    private androidx.appcompat.app.AlertDialog exactAlarmDialog;
    private boolean topLevelSwipeEnabled = true;
    private int tabTransitionDirection = 0;
    private final androidx.activity.result.ActivityResultLauncher<String> localNetworkPermission =
            registerForActivityResult(new androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
                    granted -> {
                        requestingLocalNetwork = false;
                        if (granted) com.deepseekharness.app.bridge.LocalNetworkAccess.applyConfiguredFeatures(this);
                        else com.deepseekharness.app.util.ToastHelper.show(this,
                                "未允许局域网访问；本机对话仍可使用，LAN / 无线 ADB 需在系统权限设置中开启",
                                android.widget.Toast.LENGTH_LONG);
                    });

    public void requestLocalNetwork() {
        if (com.deepseekharness.app.bridge.LocalNetworkAccess.granted(this)) {
            com.deepseekharness.app.bridge.LocalNetworkAccess.applyConfiguredFeatures(this);
        } else if (!requestingLocalNetwork) {
            requestingLocalNetwork = true;
            getSharedPreferences(com.deepseekharness.app.util.Constants.PREFS, MODE_PRIVATE)
                    .edit().putBoolean("local_network_permission_asked", true).apply();
            localNetworkPermission.launch(com.deepseekharness.app.bridge.LocalNetworkAccess.PERMISSION);
        }
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        if (!isTaskRoot()) {
            Intent intent = getIntent();
            String action = intent != null ? intent.getAction() : null;
            if (intent != null && intent.hasCategory(Intent.CATEGORY_LAUNCHER) && Intent.ACTION_MAIN.equals(action)) {
                finish();
                return;
            }
        }
        // 覆盖安装后，旧版保存的简易终端页面状态直接恢复为 PTY。
        FragmentManager fragmentManager = getSupportFragmentManager();
        FragmentFactory originalFactory = fragmentManager.getFragmentFactory();
        fragmentManager.setFragmentFactory(new FragmentFactory() {
            @NonNull
            @Override
            public Fragment instantiate(@NonNull ClassLoader classLoader, @NonNull String className) {
                if ("com.deepseekharness.app.ui.TerminalFragment".equals(className)) {
                    className = PtyTerminalFragment.class.getName();
                }
                return originalFactory.instantiate(classLoader, className);
            }
        });
        super.onCreate(savedInstanceState);
        current = this;

        ConfigStore config = new ConfigStore(this);
        HarnessController controller = HarnessController.get(this);
        boolean skipExtract = getIntent().getBooleanExtra("skip_extract", false);

        // 启动门禁：未欢迎 → Welcome
        if (!config.isWelcomed()) {
            startActivity(new Intent(this, WelcomeActivity.class));
            finish();
            return;
        }

        // Android 13+ (API 33+) 动态申请通知权限，避免重装后系统默认禁用导致通知与胶囊彻底哑火
        boolean requestingNotifications = false;
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestingNotifications = true;
                pendingNotificationPrompt = true;
                requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 101);
            }
        }

        setContentView(R.layout.activity_main);

        // 1:1 对齐 HTML .aurora { filter: blur(100px); } 硬件加速高斯物理漫射
        android.view.View auroraView = findViewById(R.id.global_aurora);
        if (auroraView != null && Build.VERSION.SDK_INT >= 31) {
            float blurPx = 80f * getResources().getDisplayMetrics().density;
            try {
                auroraView.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(
                        blurPx, blurPx, android.graphics.Shader.TileMode.CLAMP));
            } catch (Throwable ignored) { }
        }

        String pendingLink = getSharedPreferences("dsha-install-link", MODE_PRIVATE).getString("pending", "");
        if (!pendingLink.isEmpty()) {
            getSharedPreferences("dsha-install-link", MODE_PRIVATE).edit().remove("pending").apply();
            try {
                com.deepseekharness.app.util.PluginInstallLink.parse(pendingLink);
                launchedPendingLink = true;
                startActivity(new Intent(this, PluginInstallActivity.class).setData(android.net.Uri.parse(pendingLink)));
            } catch (IllegalArgumentException ignored) { }
        }

        TextView title = findViewById(R.id.app_title);
        View themeBtn = findViewById(R.id.btn_theme);
        ImageView themeIcon = findViewById(R.id.img_theme_icon);
        if (themeBtn != null && themeIcon != null) {
            boolean dark = ThemeController.isDark(this);
            themeIcon.setImageResource(dark ? R.drawable.ic_moon : R.drawable.ic_sun);
            themeIcon.setContentDescription(dark ? "夜间模式" : "日间模式");
            themeBtn.setOnClickListener(v -> ThemeController.toggle(this));
        }

        // 全局 Fragment 视图创建莫奈自动注入 (杜绝切页/切 Tab 莫奈失效)
        getSupportFragmentManager().registerFragmentLifecycleCallbacks(
                new androidx.fragment.app.FragmentManager.FragmentLifecycleCallbacks() {
                    @Override
                    public void onFragmentViewCreated(
                            @androidx.annotation.NonNull androidx.fragment.app.FragmentManager fm,
                            @androidx.annotation.NonNull androidx.fragment.app.Fragment f,
                            @androidx.annotation.NonNull View v,
                            @androidx.annotation.Nullable Bundle savedInstanceState) {
                        MonetEngine.applyToViewTree(v, MonetEngine.resolveCurrentPalette(MainActivity.this));
                    }
                }, true);

        BottomNavigationView nav = findViewById(R.id.bottom_nav);
        SwipeFrameLayout swipeContainer = findViewById(R.id.fragment_container);
        swipeContainer.setOnSwipeListener(new SwipeFrameLayout.OnSwipeListener() {
            @Override
            public void onSwipeLeft() {
                if (topLevelSwipeEnabled) handleTabSwipe(nav, 1);
            }

            @Override
            public void onSwipeRight() {
                if (topLevelSwipeEnabled) handleTabSwipe(nav, -1);
            }
        });
        nav.setOnItemSelectedListener(item -> {
            // 关键安全守卫：切换顶层 Tab 时，坚决清空 FragmentManager 所有二级页面返回栈，彻底杜绝跨 Tab 返回泄漏与幽灵 Fragment 叠加
            if (getSupportFragmentManager().getBackStackEntryCount() > 0) {
                getSupportFragmentManager().popBackStackImmediate(null, FragmentManager.POP_BACK_STACK_INCLUSIVE);
            }
            setTopLevelSwipeEnabled(true);
            switchTab(item.getItemId());
            return true;
        });

        // 重选当前 Tab 监听：如果在设置二级页面重复点击设置 Tab，立即回滚返回栈回到设置首页
        getSupportFragmentManager().addOnBackStackChangedListener(() -> {
            setTopLevelSwipeEnabled(getSupportFragmentManager().getBackStackEntryCount() == 0);
        });
        setTopLevelSwipeEnabled(getSupportFragmentManager().getBackStackEntryCount() == 0);
        nav.setOnItemReselectedListener(item -> {
            if (getSupportFragmentManager().getBackStackEntryCount() > 0) {
                getSupportFragmentManager().popBackStackImmediate(null, FragmentManager.POP_BACK_STACK_INCLUSIVE);
                if (item.getItemId() == R.id.nav_settings) {
                    title.setText(R.string.nav_settings);
                }
            }
        });

        // 统一全局系统侧滑返回手势拦截：
        // 1. 若当前在二级子页面（设置子页等），正常退回设置页
        // 2. 若当前在顶层非首页 Tab（插件、设置首页、终端），侧滑返回平滑导航回【启动】首页
        // 3. 若已在【启动】首页，侧滑返回退出应用
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                FragmentManager fm = getSupportFragmentManager();
                if (fm.getBackStackEntryCount() > 0) {
                    // 若有二级页面在栈中，安全回退
                    fm.popBackStack();
                    return;
                }
                int currentTab = nav.getSelectedItemId();
                if (currentTab != R.id.nav_launch) {
                    nav.setSelectedItemId(R.id.nav_launch);
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                }
            }
        });

        if (savedInstanceState == null) {
            int targetId = R.id.nav_launch;
            if (getIntent().getBooleanExtra("open_terminal", false)) {
                targetId = R.id.nav_terminal;
            } else if (getIntent().getBooleanExtra("open_plugins", false)) {
                targetId = R.id.nav_plugins;
            } else if (getIntent().getBooleanExtra("open_phone_unlocks", false)) {
                targetId = R.id.nav_settings;
            }
            nav.setSelectedItemId(targetId);
            // 核心修复：显式确保冷启动时初始 Fragment 立即加载挂载，杜绝 setSelectedItemId 同 ID 未触发监听导致的白板
            if (getSupportFragmentManager().findFragmentById(R.id.fragment_container) == null) {
                switchTab(targetId);
            }
            if (getIntent().getBooleanExtra("open_phone_unlocks", false)) {
                getIntent().removeExtra("open_phone_unlocks");
                nav.post(() -> getSupportFragmentManager().beginTransaction()
                        .replace(R.id.fragment_container, new PhoneControlFragment())
                        .addToBackStack("settings")
                        .commitAllowingStateLoss());
            }
        } else {
            // 重建时（如切换主题），根据当前恢复的 tab 状态同步更新标题，避免错乱停留在“启动”
            int selectedId = nav.getSelectedItemId();
            if (selectedId == R.id.nav_plugins) {
                title.setText(R.string.nav_plugins);
            } else if (selectedId == R.id.nav_settings) {
                title.setText(R.string.nav_settings);
            } else if (selectedId == R.id.nav_terminal) {
                title.setText(R.string.nav_terminal);
            } else {
                title.setText(R.string.nav_launch);
            }
        }

        if (!launchedPendingLink && !requestingNotifications) {
            getWindow().getDecorView().post(this::maybePromptExactAlarmOnStartup);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 101) {
            pendingNotificationPrompt = false;
            if (!launchedPendingLink) {
                getWindow().getDecorView().post(this::maybePromptExactAlarmOnStartup);
            }
        }
    }

    private void markExactAlarmStartupPrompted() {
        getSharedPreferences(com.deepseekharness.app.util.Constants.PREFS, MODE_PRIVATE)
                .edit()
                .putBoolean(com.deepseekharness.app.core.ExactAlarmPolicy.PREF_STARTUP_PROMPTED, true)
                .apply();
    }

    private void maybePromptExactAlarmOnStartup() {
        if (isFinishing() || isDestroyed() || pendingNotificationPrompt
                || launchedPendingLink || exactAlarmDialog != null) return;
        if (!getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return;
        ConfigStore config = new ConfigStore(this);
        android.content.SharedPreferences prefs = getSharedPreferences(com.deepseekharness.app.util.Constants.PREFS, MODE_PRIVATE);
        boolean granted = com.deepseekharness.app.core.ExactAlarmPermission.isGranted(this);
        if (granted) {
            if (!prefs.getBoolean(com.deepseekharness.app.core.ExactAlarmPolicy.PREF_STARTUP_PROMPTED, false)) {
                markExactAlarmStartupPrompted();
            }
            return;
        }
        boolean alreadyPrompted = prefs.getBoolean(com.deepseekharness.app.core.ExactAlarmPolicy.PREF_STARTUP_PROMPTED, false);
        if (!com.deepseekharness.app.core.ExactAlarmPolicy.shouldPromptOnStartup(config.isWelcomed(), false, alreadyPrompted)) {
            return;
        }

        View root = getLayoutInflater().inflate(R.layout.dialog_exact_alarm_permission, null);
        android.widget.Button btnSettings = root.findViewById(R.id.exact_alarm_dialog_settings);
        android.widget.Button btnRoot = root.findViewById(R.id.exact_alarm_dialog_root);
        android.widget.Button btnLater = root.findViewById(R.id.exact_alarm_dialog_later);
        androidx.appcompat.app.AlertDialog dialog = new DshaDialogBuilder(this).setView(root).create();
        exactAlarmDialog = dialog;

        btnSettings.setOnClickListener(v -> {
            com.deepseekharness.app.core.ExactAlarmPermission.OpenResult openRes =
                    com.deepseekharness.app.core.ExactAlarmPermission.openSettings(MainActivity.this);
            String hint = com.deepseekharness.app.core.ExactAlarmPermission.openSettingsHint(openRes);
            if (!hint.isEmpty()) {
                com.deepseekharness.app.util.ToastHelper.show(MainActivity.this, hint, android.widget.Toast.LENGTH_LONG);
            }
        });
        btnRoot.setOnClickListener(v -> {
            if (exactAlarmRootBusy) return;
            exactAlarmRootBusy = true;
            dialog.setCancelable(false);
            dialog.setCanceledOnTouchOutside(false);
            btnSettings.setEnabled(false);
            btnRoot.setEnabled(false);
            btnLater.setEnabled(false);
            btnRoot.setText("授权中…");
            new Thread(() -> {
                com.deepseekharness.app.core.ExactAlarmPermission.GrantResult result =
                        com.deepseekharness.app.core.ExactAlarmPermission.grantWithRoot(getApplicationContext());
                runOnUiThread(() -> {
                    exactAlarmRootBusy = false;
                    if (isFinishing() || isDestroyed()) return;
                    com.deepseekharness.app.util.ToastHelper.show(MainActivity.this, result.message, android.widget.Toast.LENGTH_LONG);
                    if (result.granted) {
                        markExactAlarmStartupPrompted();
                        dialog.dismiss();
                    } else {
                        dialog.setCancelable(true);
                        dialog.setCanceledOnTouchOutside(true);
                        btnSettings.setEnabled(true);
                        btnRoot.setEnabled(true);
                        btnLater.setEnabled(true);
                        btnRoot.setText("Root 兜底授权");
                    }
                });
            }, "startup-exact-alarm-root").start();
        });
        btnLater.setOnClickListener(v -> {
            markExactAlarmStartupPrompted();
            dialog.dismiss();
        });
        dialog.setOnCancelListener(ignored -> markExactAlarmStartupPrompted());
        dialog.setOnDismissListener(ignored -> {
            if (exactAlarmDialog == dialog) exactAlarmDialog = null;
        });
        MonetEngine.applyToViewTree(root, MonetEngine.resolveCurrentPalette(this));
        dialog.show();
    }

    private void switchTab(int id) {
        TextView title = findViewById(R.id.app_title);
        Fragment f;
        if (id == R.id.nav_launch) {
            f = new LaunchFragment();
            if (title != null) title.setText(R.string.nav_launch);
        } else if (id == R.id.nav_plugins) {
            f = new PluginFragment();
            if (getIntent().getBooleanExtra("open_plugins", false)) {
                Bundle args = new Bundle(); args.putBoolean("show_installed", true); f.setArguments(args);
                getIntent().removeExtra("open_plugins");
            }
            if (title != null) title.setText(R.string.nav_plugins);
        } else if (id == R.id.nav_settings) {
            f = new SettingsFragment();
            if (title != null) title.setText(R.string.nav_settings);
        } else {
            // 终端统一使用 PTY，旧版的简易模式偏好不再参与页面选择。
            f = new PtyTerminalFragment();
            if (title != null) title.setText(R.string.nav_terminal);
        }
        SwipeFrameLayout container = findViewById(R.id.fragment_container);
        if (container != null) container.setSwipeEnabled(true);
        FragmentManager fm = getSupportFragmentManager();
        Fragment currentFragment = fm.findFragmentById(R.id.fragment_container);
        boolean forward = tabTransitionDirection != 0
                ? tabTransitionDirection > 0
                : currentFragment == null || tabPosition(id) > tabPosition(navIdForFragment(currentFragment));
        tabTransitionDirection = 0;
        int enter = forward ? R.anim.tab_forward_enter : R.anim.tab_backward_enter;
        int exit = forward ? R.anim.tab_forward_exit : R.anim.tab_backward_exit;
        getSupportFragmentManager().beginTransaction()
                .setCustomAnimations(enter, exit, R.anim.fragment_pop_enter, R.anim.fragment_pop_exit)
                .replace(R.id.fragment_container, f)
                .commit();
    }

    private void handleTabSwipe(BottomNavigationView nav, int offset) {
        Fragment current = getSupportFragmentManager().findFragmentById(R.id.fragment_container);
        // 一个手势只切换一层：插件内层有相邻页时优先消费，到边界后才切底部标签。
        if (current instanceof PluginFragment && ((PluginFragment) current).selectAdjacentPluginTab(offset)) return;
        selectAdjacentTab(nav, offset);
    }

    private void selectAdjacentTab(BottomNavigationView nav, int offset) {
        int[] tabs = {R.id.nav_launch, R.id.nav_plugins, R.id.nav_settings, R.id.nav_terminal};
        int current = nav.getSelectedItemId();
        int position = tabPosition(current);
        int next = position + offset;
        if (position < 0 || next < 0 || next >= tabs.length) return;
        tabTransitionDirection = offset;
        nav.setSelectedItemId(tabs[next]);
    }

    private int tabPosition(int id) {
        if (id == R.id.nav_launch) return 0;
        if (id == R.id.nav_plugins) return 1;
        if (id == R.id.nav_settings) return 2;
        if (id == R.id.nav_terminal) return 3;
        return -1;
    }

    private int navIdForFragment(Fragment fragment) {
        if (fragment instanceof PluginFragment) return R.id.nav_plugins;
        if (fragment instanceof SettingsFragment) return R.id.nav_settings;
        if (fragment instanceof PtyTerminalFragment) return R.id.nav_terminal;
        return R.id.nav_launch;
    }

    public void setTopLevelSwipeEnabled(boolean enabled) {
        topLevelSwipeEnabled = enabled;
        SwipeFrameLayout container = findViewById(R.id.fragment_container);
        if (container != null) container.setSwipeEnabled(enabled);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent); setIntent(intent);
        BottomNavigationView nav = findViewById(R.id.bottom_nav);
        if (nav != null) {
            if (intent.getBooleanExtra("open_terminal", false)) {
                nav.setSelectedItemId(R.id.nav_terminal);
            } else if (intent.getBooleanExtra("open_plugins", false)) {
                nav.setSelectedItemId(R.id.nav_plugins);
            } else if (intent.getBooleanExtra("open_phone_unlocks", false)) {
                intent.removeExtra("open_phone_unlocks");
                nav.setSelectedItemId(R.id.nav_settings);
                nav.post(() -> getSupportFragmentManager().beginTransaction()
                        .replace(R.id.fragment_container, new PhoneControlFragment())
                        .addToBackStack("settings")
                        .commitAllowingStateLoss());
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (exactAlarmDialog != null && exactAlarmDialog.isShowing()
                && com.deepseekharness.app.core.ExactAlarmPermission.isGranted(this)) {
            markExactAlarmStartupPrompted();
            com.deepseekharness.app.FreezeAlarmReceiver.restoreAfterPermissionChange(this);
            exactAlarmDialog.dismiss();
            exactAlarmDialog = null;
        }
        com.deepseekharness.app.HarnessService.checkAndSyncService(this);
        if (!isFinishing() && findViewById(R.id.bottom_nav) != null
                && new ConfigStore(this).isLanMode()
                && !com.deepseekharness.app.bridge.LocalNetworkAccess.granted(this)
                && !getSharedPreferences(com.deepseekharness.app.util.Constants.PREFS, MODE_PRIVATE)
                .getBoolean("local_network_permission_asked", false)) requestLocalNetwork();
    }

    @Override
    protected void onDestroy() {
        if (exactAlarmDialog != null) {
            exactAlarmDialog.dismiss();
            exactAlarmDialog = null;
        }
        if (current == this) current = null;
        if (isFinishing()) {
            // 仅在 Activity 真正关闭退出时收掉 PTY 会话（防在容器里留孤儿 bash）
            // 因主题切换或旋转屏幕触发的 recreate 不应杀灭用户正在运行的终端任务！
            try {
                PtyTerminalFragment.shutdown();
            } catch (Throwable ignored) {
            }
        }
        super.onDestroy();
    }

    public static void start(Context ctx) {
        ctx.startActivity(new Intent(ctx, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
    }
}
