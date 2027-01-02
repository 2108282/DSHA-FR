package com.deepseekharness.app;
import com.deepseekharness.app.util.Compat;

import com.deepseekharness.app.util.Constants;
import com.deepseekharness.app.util.Query;
import com.deepseekharness.app.core.HarnessController;
import com.deepseekharness.app.runtime.TarGzipExtractor;
import com.deepseekharness.app.ui.MainActivity;
import com.deepseekharness.app.ui.QuickChatSheetActivity;
import com.deepseekharness.app.ui.WebPreviewActivity;
import com.deepseekharness.app.util.SensitiveData;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import androidx.core.app.NotificationCompat;

import android.widget.Toast;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 宿主侧 HTTP 设备与运行时桥（端口 3095），仅处理经鉴权的结构化操作与确认，不提供通用命令接口。
 * rootfs 内的 agent 可用 bash 工具执行：
 *   curl -s "http://127.0.0.1:3095/app/help?token=$T"
 * 其中 T 取自 /root/.dsh/.bridge_token；返回 JSON：{"result":"..."}
 *
 * 安全：命中危险命令（删除/格式化/卸载/重启等）时，若设置开启"需确认"，
 * 前台弹窗 / 后台高优先级通知（允许/拒绝按钮），300 秒超时默认拒绝。
 */
public final class HttpShellService {

    public static final int PORT = Constants.SHELL_BRIDGE_PORT;
    private static final String CONFIRM_CHANNEL = "dsh_confirm_channel";
    private static final int CONFIRM_NOTIF_ID = Constants.NOTIF_SHELL_CONFIRM;
    private static final long CONFIRM_TIMEOUT_S = 300;

    /** Error text can echo a URL/header supplied by the caller; responses and
     * diagnostics must never expose credentials. This only sanitizes text for
     * display/logging and is never used for the command or network request. */
    private static String safeError(Throwable e) {
        return SensitiveData.redact(String.valueOf(e));
    }

    private static String safeDisplay(String value) {
        return SensitiveData.redact(value == null ? "" : value);
    }

    private static volatile HttpShellService instance;
    /** 全局「已有桥在监听」标志。应用初始化与前台服务都可能创建实例并调用
     *  start()，实例字段 running 挡不住跨实例的重复启动 —— 第二个实例会
     *  因端口占用绑定失败，进而把活着的那个从 instance 里抹掉（通知按钮全废）。
     *  （吸收上游 PR#24） */
    private static final java.util.concurrent.atomic.AtomicBoolean STARTED =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /** 本实例是否真正持有监听：只有持有者的 stop() 才做清理，
     *  否则那个没绑上端口的实例一被销毁就会把真桥的状态清掉。 */
    private volatile boolean owner;

    /** 宿主当前是否有后台任务正在活跃运行（供息屏自动休眠判定用） */
    public static volatile boolean isTaskActive = false;
    /** 当前是否有安全审批/危险权限确认正在挂起等待用户决断 */
    public static volatile boolean isApprovalWaiting = false;
    public static volatile AuthPromptInfo sCurrentApprovalInfo = null;
    public static volatile long sCurrentApprovalEpoch = -1L;
    /** 当前是否有助手提问正在挂起等待用户回答 */
    public static volatile boolean isAskWaiting = false;
    public static volatile String sCurrentAskText = "";

    /** 当前是否处于任何交互等待态（安全审批或助手提问） */
    public static boolean isInteractiveWaiting() {
        return isApprovalWaiting || isAskWaiting;
    }

    private final Context ctx;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** UI generation is separate from request IDs. A stale notification can never
     *  decide the next queued request, including after a service replacement. */
    private final ApprovalRequestGate approvalRequests = new ApprovalRequestGate();
    /** Core decision persistence holds the generation gate during bounded I/O;
     *  keep that lock separate so polling and UI scheduling remain responsive. */
    private final Object approvalState = new Object();
    private final CommandApprovalQueue commandApprovals;
    private final java.util.Map<String, CoreApproval> coreApprovals = new java.util.HashMap<>();
    private String coreApprovalId = "";
    private ActiveApproval activeApproval;
    private boolean coreDecisionWriting;
    /** All approval UI transitions run on the main thread under approvalState. */
    private final Runnable approvalPump = this::pumpApprovals;

    private static final class CoreApproval {
        final String title;
        final String reason;
        CoreApproval(String title, String reason) {
            this.title = title;
            this.reason = reason;
        }
    }

    private static final class ActiveApproval {
        final CommandApprovalQueue.Request request;
        final long epoch;
        final boolean core;
        final ApprovalTouchGuard touchGuard;
        ActiveApproval(CommandApprovalQueue.Request request, long epoch, boolean core) {
            this.request = request;
            this.epoch = epoch;
            this.core = core;
            // The legacy Web/core permission surface is outside native command approval policy.
            this.touchGuard = core ? null : new ApprovalTouchGuard(android.os.SystemClock::uptimeMillis);
        }
    }
    /** 当前挂起的弹窗：setCancelable(false) 后它自己关不掉，确认完必须主动 dismiss */
    private volatile androidx.appcompat.app.AlertDialog pendingDialog;
    /** /app/ask 的一次性问答状态（支持前台弹窗与通知栏快捷按钮双通道同步回答）。 */
    private final java.util.concurrent.atomic.AtomicLong askEpoch =
            new java.util.concurrent.atomic.AtomicLong();
    private volatile androidx.appcompat.app.AlertDialog pendingAskDialog;
    private volatile CountDownLatch pendingAskLatch;
    private final java.util.concurrent.atomic.AtomicBoolean askResolved =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile String askAnswer = "";
    private final java.util.concurrent.atomic.AtomicBoolean askBusy =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private final CountDownLatch bound = new CountDownLatch(1);
    private ServerSocket server;

    /** Called by the APK launch worker, never the UI thread. IPv6 alone is insufficient. */
    public static boolean awaitApprovalBridge() throws InterruptedException {
        HttpShellService current = instance;
        if (current == null || !current.bound.await(5, TimeUnit.SECONDS)) return false;
        ServerSocket listener = current.server;
        return instance == current && current.running && listener != null && listener.isBound()
                && !listener.isClosed() && !authToken.isEmpty();
    }
    /** IPv6 回环监听（兼容脚本用 localhost 解析成 ::1 的场景；绑不上则忽略） */
    private ServerSocket server6;
    private volatile boolean running;
    /** 连接处理线程池（请求可能阻塞等用户确认 300s，必须并发处理，否则一个确认卡死全部请求） */
    private java.util.concurrent.ExecutorService pool;
    /** 鉴权 token（随机生成，rootfs 内 agent 通过它访问；外部网络无法到达 127.0.0.1）。
     *  初始化依次读取内存、App 首选项与可访问的 token 文件，均无有效值时生成；
     *  rootfs 写回由 syncTokenToRootfsSync() 单独完成，鉴权失败时也会重读文件核验。 */
    private static volatile String authToken = "";

    public HttpShellService(Context ctx) {
        this.ctx = ctx;
        commandApprovals = new CommandApprovalQueue(android.os.SystemClock::elapsedRealtime,
                new CommandApprovalQueue.Policy() {
                    @Override public boolean isBlocked(String command) {
                        return DangerShellGuard.isPolicyBlocked(command);
                    }
                    @Override public boolean needsConfirmation(CommandApprovalQueue.Request request) {
                        return needsCommandConfirmation(request);
                    }
                    @Override public void grantGlobal() {
                        grantAuthLease(UI_GRANT_MS);
                    }
                    @Override public void grantGlobal(CommandApprovalQueue.Category category) {
                        if (category == CommandApprovalQueue.Category.DANGER_COMMAND) {
                            grantAuthLease(UI_GRANT_MS);
                        }
                    }
                },
                CommandApprovalQueue.DEFAULT_MAX_PENDING,
                CommandApprovalQueue.DEFAULT_QUEUE_WAIT_MS, CONFIRM_TIMEOUT_S * 1000L,
                CommandApprovalQueue.DEFAULT_TERMINAL_RETENTION_MS,
                CommandApprovalQueue.DEFAULT_MAX_RESULTS);
    }

    public static HttpShellService instance() {
        return instance;
    }

    /** 确保 3095 桥独立常驻启动（不依赖 ADB 开关，跨实例互斥保护）。 */
    public static void ensureStarted(Context ctx) {
        if (!STARTED.get() && ctx != null) {
            try {
                new HttpShellService(ctx.getApplicationContext()).start();
            } catch (Throwable ignored) {}
        }
    }

    /** 桥还没启动过时的兜底 Context。
     *
     *  <p>{@link #tokenFileIfPossible()} 原先只从 {@code instance().ctx} 取 Context，
     *  于是桥没启动过时（比如用户把「设备桥」和「悬浮条」都关着）它返回 null，
     *  {@link #ensureToken()} 只改内存、**静默不写文件**。自检因此谎报「已重新写入」，
     *  而容器侧 selftest 同时报「缺 .bridge_token」—— 两份报告自相矛盾，真机上出现过。 */
    private static volatile Context tokenCtx;

    /** 自检、恢复备份这类在桥启动前就要对齐 token 的场合，先把 Context 交给它。 */
    static void bindTokenContext(Context ctx) {
        if (ctx != null) tokenCtx = ctx.getApplicationContext();
    }

    private static java.io.File tokenFileIfPossible() {
        Context c = null;
        try {
            c = instance().ctx;
        } catch (Throwable ignored) {
        }
        if (c == null) c = tokenCtx;
        if (c == null) return null;
        // 1. 优先读取底层 start.sh 安全直投到 App 私有沙盒的文件（0 提权、0 功耗）
        try {
            java.io.File privateToken = new java.io.File(c.getFilesDir(), ".bridge_token");
            if (privateToken.isFile() && privateToken.canRead()) {
                return privateToken;
            }
        } catch (Throwable ignored) {}
        // 2. 次选：直接访问 chroot 底座（若父目录具备检索权限，如 Magisk 宽松通道）
        try {
            java.io.File chrootToken = new java.io.File("/data/adb/dsha/rootfs/root/.dsh/.bridge_token");
            if (chrootToken.isFile() && chrootToken.canRead()) {
                return chrootToken;
            }
        } catch (Throwable ignored) {}
        // 3. 通过运行时兼容入口取得 rootfs 路径（当前仍指向原生 chroot 底座）
        try {
            HarnessController hc = HarnessController.get(c);
            if (hc != null && hc.getProot() != null && hc.getProot().getRootfsDir() != null) {
                return new java.io.File(hc.getProot().getRootfsDir(), "root/.dsh/.bridge_token");
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 读取 rootfs 内 token 文件（只读，不修改内容）。 */
    private static String readTokenFromFile(java.io.File tf) {
        if (tf == null || !tf.isFile()) return null;
        try {
            String s = new String(Compat.readAllBytes(tf),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            if (s.isEmpty() || s.length() > 128) return null;
            // 只允许可安全放入 URL/Header 的一半字符，拒绝换行等脏内容
            if (!s.matches("[A-Za-z0-9_-]+")) return null;
            return s;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 生成/对账 token（内存/首选项优先，通过 root 权限同步到 rootfs）。 */
    public static String ensureToken() {
        synchronized (HttpShellService.class) {
            if (authToken != null && !authToken.isEmpty()) {
                return authToken;
            }
            Context c = null;
            try {
                if (instance() != null) c = instance().ctx;
            } catch (Throwable ignored) {}
            if (c == null) c = tokenCtx;
            if (c != null) {
                android.content.SharedPreferences sp = c.getSharedPreferences("dsha_bridge", Context.MODE_PRIVATE);
                String saved = sp.getString("token", "");
                if (saved.matches("[A-Za-z0-9_-]{16,64}")) {
                    authToken = saved;
                    return authToken;
                }
            }
            java.io.File tf = tokenFileIfPossible();
            String fromFile = readTokenFromFile(tf);
            if (fromFile != null && !fromFile.isEmpty()) {
                authToken = fromFile;
                if (c != null) {
                    c.getSharedPreferences("dsha_bridge", Context.MODE_PRIVATE).edit().putString("token", authToken).apply();
                }
                return authToken;
            }
            // 无文件或内容无效 → 轮换并存入本地私有存储（绝不主动调用 su）
            String t = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 32);
            authToken = t;
            if (c != null) {
                c.getSharedPreferences("dsha_bridge", Context.MODE_PRIVATE).edit().putString("token", authToken).apply();
            }
            return authToken;
        }
    }

    public static void syncTokenToRootfsSync() {
        String t = authToken;
        if (t == null || t.isEmpty()) return;
        Context c = instance() != null ? instance().ctx : tokenCtx;
        // 1. 同步镜像到 App 私有沙盒，确保后续零 Root 秒读
        if (c != null) {
            try {
                java.io.File privateToken = new java.io.File(c.getFilesDir(), ".bridge_token");
                Compat.write(privateToken, t.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch (Throwable ignored) {}
        }

        // 2. 检查底座根目录是否可直通进入（如 Magisk 宽松环境，canExecute 耗时 <0.001ms，不抛异常）
        java.io.File adbDir = new java.io.File("/data/adb");
        boolean canTraverseAdb = adbDir.canExecute();
        if (canTraverseAdb) {
            try {
                java.io.File target = new java.io.File("/data/adb/dsha/rootfs/root/.dsh/.bridge_token");
                if (target.exists() && target.canWrite()) {
                    // 内容一致则跳过写入
                    String existing = readTokenFromFile(target);
                    if (t.equals(existing)) return;
                    Compat.write(target, t.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    return;
                }
            } catch (Throwable ignored) {}
        }

        // 3. 严格隔离通道（如 KernelSU 700 根目录）：明确无法直通时，走已授权的 su 写入
        try {
            String cmd = "mkdir -p /data/adb/dsha/rootfs/root/.dsh && echo -n '" + t
                    + "' > /data/adb/dsha/rootfs/root/.dsh/.bridge_token && chmod 666 /data/adb/dsha/rootfs/root/.dsh/.bridge_token";
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
            p.waitFor();
        } catch (Throwable ignored) {}
    }

    public static void syncTokenToRootfs() {
        new Thread(HttpShellService::syncTokenToRootfsSync, "dsha-token-sync").start();
    }

    /** 最近一次绑定结果：空 = 正常；非空 = 失败原因（自检与诊断读它）。
     *  端口被别的应用占掉时，症状和当年那个「只绑 ::1」的 bug 一模一样
     *  （agent 调什么都超时、确认弹窗不出现），所以必须留下明确的失败原因。 */
    private static volatile String bindError = "";

    public static String bindError() {
        return bindError;
    }

    private void noteBindOk() {
        bindError = "";
        writeBridgeStatus("ok port=" + PORT);
    }

    private void noteBindError(String why) {
        bindError = why;
        String safe = safeDisplay(why);
        android.util.Log.e("DSHA", "3090 桥绑定失败：" + safe);
        writeBridgeStatus("fail " + safe);
    }

    /** 桥状态落到 rootfs 的 /root/.dsh/.bridge_status，容器里 cat 一下就知道桥为什么不通 */
    private void writeBridgeStatus(String s) {
        try {
            java.io.File tf = tokenFileIfPossible();
            if (tf == null || tf.getParentFile() == null) return;
            java.io.File f = new java.io.File(tf.getParentFile(), ".bridge_status");
            if (!f.getParentFile().isDirectory() && !f.getParentFile().mkdirs()) return;
            Compat.write(f, (s + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    public void start() {
        if (running) return;
        // 跨实例互斥：已经有桥在监听就直接返回，别去抢端口把活着的那个搞坏
        if (!STARTED.compareAndSet(false, true)) {
            android.util.Log.i("DSHA", "3090 桥已在运行，跳过重复启动");
            return;
        }
        owner = true;
        running = true;
        instance = this;
        ensureToken();
        // 固定小线程池：请求可能挂起等用户确认（300s），串行处理会互相阻塞
        pool = java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "http-shell");
            t.setDaemon(true);
            return t;
        });
        mainHandler.post(approvalPump);
        Thread t = new Thread(() -> {
            FreezeAlarmReceiver.recover(ctx);
            try {
                // 安全：仅绑定回环（loopback），外部网络无法访问！
                // 关键：必须显式绑 IPv4 127.0.0.1 —— InetAddress.getLoopbackAddress()
                // 在 Android（IPv6 优先）上可能返回 ::1；若只监听 [::1]:3095，而 rootfs 内
                // 客户端使用 127.0.0.1，就会连接失败
                // → Connection refused → 确认弹窗永不出现，命令被判 USER_REJECTED。
                server = new ServerSocket();
                server.setReuseAddress(true);
                server.bind(new java.net.InetSocketAddress(
                        java.net.InetAddress.getByName("127.0.0.1"), PORT));
                bound.countDown();
                noteBindOk();
                acceptLoop(server);
            } catch (java.net.BindException e) {
                noteBindError("端口 " + PORT + " 已被其它应用占用（" + safeError(e)
                        + "）—— 关掉占用它的应用，或重启手机后重开 DSHA");
            } catch (IOException e) {
                noteBindError(e.getClass().getSimpleName() + ": " + safeError(e));
            }
        }, "http-shell-accept");
        t.setDaemon(true);
        t.start();
        // 附加监听 [::1]:3095：脚本/插件若用 localhost（可能解析成 IPv6）也能命中。
        // 绑不上（无 IPv6 栈/被占）时静默跳过，IPv4 主监听已足够。
        Thread t6 = new Thread(() -> {
            try {
                server6 = new ServerSocket();
                server6.setReuseAddress(true);
                server6.bind(new java.net.InetSocketAddress(
                        java.net.InetAddress.getByName("::1"), PORT));
                acceptLoop(server6);
            } catch (Throwable e) {
                // IPv6 绑不上不算故障（有些设备没有 IPv6 栈），IPv4 那条是主通道
                android.util.Log.i("DSHA", "3090 的 [::1] 附加监听未启用: " + safeError(e));
            }
        }, "http-shell-accept6");
        t6.setDaemon(true);
        t6.start();
    }

    /** 接受连接并分发到线程池（IPv4/IPv6 两个监听共用） */
    private void acceptLoop(ServerSocket ss) {
        while (running) {
            try {
                Socket client = ss.accept();
                // 读超时 15 秒（原来 120 秒）。这个超时只管「读请求头」这一段 ——
                // 命令执行与等用户点确认期间并不 read，不受影响。
                // 而池子只有 4 个线程：同一台手机上任何 App 都能连 loopback，
                // 4 个「连上不说话」的连接就能让桥停摆两分钟，agent 的确认弹窗和
                // 命令全部超时。请求头 15 秒到不齐的客户端本来也不正常。
                client.setSoTimeout(15_000);
                java.util.concurrent.ExecutorService p = pool;
                if (p == null) {
                    try { client.close(); } catch (IOException ignored) { }
                    return;
                }
                p.execute(() -> handle(client));
            } catch (IOException e) {
                if (!running) return;
            }
        }
    }

    public void stop() {
        if (!owner) return; // 非持有者：什么都别动，否则会把真桥的状态清掉
        owner = false;
        running = false;
        bound.countDown();
        revokeAuthLease();
        mainHandler.removeCallbacks(approvalPump);
        isTaskActive = false;
        HarnessService.onTaskStateChanged(ctx, false);
        writeBridgeStatus("stopped");
        instance = null;
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        try {
            if (server6 != null) server6.close();
        } catch (IOException ignored) {
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
        commandApprovals.shutdown();
        synchronized (approvalState) {
            approvalRequests.invalidate();
            coreApprovals.clear();
            coreApprovalId = "";
        }
        // Wait for old UI removal before another service may publish a new generation.
        runOnApprovalUi(() -> {
            synchronized (approvalState) {
                clearActiveApprovalUi();
            }
        });
        STARTED.set(false); // 释放跨实例启动标志，允许后续 start() / ensureStarted() 重新拉起
    }

    /** 当前桥 token；首次读取会按需初始化，初始化失败时返回空串。
     *  WebView 首帧 URL 与局域网代理都要用它 —— dsh 的 Web 服务使用 token 鉴权，
     *  不带 token 会 403。 */
    public static String currentToken() {
        try {
            String t = authToken.isEmpty() ? ensureToken() : authToken;
            return t == null ? "" : t;
        } catch (Throwable e) {
            return "";
        }
    }

    /** 自检用：当前内存里的桥 token 快照（空串 = 桥还没起来过）。
     *  故意不触发生成或同步，避免自检改变凭据。 */
    static String tokenSnapshot() {
        return authToken == null ? "" : authToken;
    }

    /** 恢复备份后重载 3095 桥的 token。
     *
     *  <p>老备份包里带着**备份那台机器**的 {@code .dsh/.bridge_token}（新版备份已经把它
     *  排除了）。恢复出来之后 rootfs 里是旧 token，而 App 进程内的 {@link #authToken}
     *  还是当前那个 —— 它是静态字段，{@link #ensureToken()} 只在缓存为空时才读文件。
     *  于是 App 用自己的 token 拼 WebView 首帧 URL，dsh 后端却按恢复出来的旧 token 校验，
     *  用户看到的就是「DSHA：需要 token，请在 DSHA 应用内打开」。
     *
     *  <p>处理：删除可访问的 token 文件并清空内存缓存，再通过 ensureToken 恢复或生成
     *  App 凭据；rootfs 写回由 syncTokenToRootfsSync() 单独负责。历史上 dsh 后端也会缓存鉴权 token，
     *  所以要重启 Web 才彻底生效 —— 恢复流程本来就提示重启。 */
    public static void resetTokenAfterRestore() {
        try {
            java.io.File tf = tokenFileIfPossible();
            if (tf != null && tf.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                tf.delete();
            }
            authToken = "";
            ensureToken();
            android.util.Log.i("DSHA", "恢复后已重置 3090 桥 token（老备份里带的是别的机器的）");
        } catch (Throwable e) {
            android.util.Log.w("DSHA", "恢复后重置桥 token 失败: " + safeError(e));
        }
    }

    private static boolean tokenMatch(String presented) {
        String token = authToken.isEmpty() ? ensureToken() : authToken;
        if (token != null && !token.isEmpty() && LanAuth.constantTimeEquals(token, presented)) {
            return true;
        }
        // 自动自愈：若内存 token 比对未命中，尝试从底层 bridge_token 文件重新核验一次，彻底防止通知/审批通道失效
        try {
            java.io.File tf = tokenFileIfPossible();
            String fromFile = readTokenFromFile(tf);
            if (fromFile != null && !fromFile.isEmpty() && LanAuth.constantTimeEquals(fromFile, presented)) {
                authToken = fromFile;
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void handle(Socket client) {
        try {
            Socket c = client;
            BufferedReader reader = new BufferedReader(new InputStreamReader(c.getInputStream()));
            String line = reader.readLine();
            if (line == null) return;
            String[] parts = line.split(" ");
            String path = parts.length > 1 ? parts[1] : "/";
            String endpoint = path.split("\\?", 2)[0];
            boolean freezePlan = endpoint.equals("/app/freeze/plan") || endpoint.equals("/app/freeze/status");
            // 鉴权：token 必须匹配（通过 ?token= 或 X-Token header）
            boolean authed = false;
            String t = "";
            // 解析与 LanProxyService 共用 LanAuth 那一份。原来这里是
            // query.indexOf("token=")，没有参数名边界：?xtoken=junk&token=真值
            // 会先命中 xtoken= 取到 junk 而误拒。两处各写一套判断正是本项目
            // 反复栽的模式，合并后由 tools/pure-logic-test.sh 一起覆盖。
            String qt = LanAuth.queryTokenFromTarget(path);
            if (!freezePlan && qt != null && !qt.isEmpty()) {
                try { qt = URLDecoder.decode(qt, "UTF-8"); } catch (Exception ignored) { }
                t = qt;
                authed = tokenMatch(qt.trim());
            }
            if (!authed) {
                // 也支持 header 传 token（agent 引导用 curl -H）
                try {
                    String hdr;
                    int lines = 0;
                    while ((hdr = reader.readLine()) != null && !hdr.isEmpty()) {
                        // 桥绑在 loopback，但同一台手机上任何 App 都能连 loopback。
                        // 池子只有 4 个线程 —— 不设上限的话，一个只管发头不发空行的
                        // 连接就能占住一个线程直到读超时。行数封顶 + 下面的读超时兜底。
                        if (++lines > 64) break;
                        if (hdr.toLowerCase().startsWith("x-token:")) {
                            String hv = hdr.substring(8).trim();
                            if (!hv.isEmpty() && tokenMatch(hv)) authed = true;
                            break;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            String result;
            String responseJson = null;
            if (!authed) {
                result = "[UNAUTHORIZED]";
            } else if (endpoint.equals("/confirm/submit") || endpoint.equals("/confirm/status")
                    || endpoint.equals("/confirm/cancel")) {
                result = "";
                responseJson = commandApprovalProtocol(endpoint, path);
            } else if (freezePlan) {
                // 新协议只接受 X-Token，避免密钥出现在请求行中。回执是顶层 JSON。
                result = "";
                responseJson = FreezeAlarmReceiver.request(ctx, "GET".equals(parts[0]) ? path : "");
            } else if (endpoint.equals("/app/guard/ready")) {
                result = "";
                responseJson = guardReadiness();
            } else if (endpoint.equals("/app/diagnostic/execute")) {
                result = "";
                responseJson = appDiagnosticExecute(path);
            } else if (endpoint.equals("/app/storage/status")) {
                result = appStorageStatus();
            } else if (endpoint.equals("/app/storage/execute")) {
                result = appStorageExecute(path);
            } else if (endpoint.equals("/app/storage/release")) {
                result = appStorageRelease(path);
            } else if (retiredPhoneAction(path) != null) {
                // Compatibility tombstones never execute a phone action or a shell fallback.
                result = retiredPhoneAction(path);
            } else if (path.startsWith("/app/task/confirm/cancel")) {
                cancelCoreApproval();
                result = "OK";
            } else if (path.startsWith("/app/task/confirm")) {
                result = appTaskConfirm(path);
            } else if (path.startsWith("/app/task/ask")) {
                result = appTaskAsk(path);
            } else if (path.startsWith("/app/task/running")) {
                result = appTaskRunning(path);
            } else if (path.startsWith("/app/task/cancel")) {
                result = appTaskCancel(path);
            } else if (path.startsWith("/app/freeze/state")) {
                String q = queryOf(path);
                boolean dead = "1".equals(getParam(q, "dead", "0"));
                boolean frozen = "1".equals(getParam(q, "frozen", "0"));
                try {
                    HarnessController hc = HarnessController.get(ctx);
                    if (hc != null) {
                        if (dead) {
                            hc.setFrozenState(false);
                        } else if (frozen) {
                            hc.setFrozenState(true);
                        } else {
                            hc.resumeIfFrozen("局域网代理唤醒");
                        }
                    }
                } catch (Throwable ignored) {}
                HarnessService.updateFreezeState(ctx, frozen, dead);
                result = "OK";
            } else if (path.startsWith("/app/notify")) {
                // agent 通过 App 发通知栏提醒（App 层交互）
                result = appNotify(path);
            } else if (path.startsWith("/app/toast")) {
                // agent 弹 App 内 Toast
                result = appToast(path);
            } else if (path.startsWith("/app/readfile")) {
                // agent 读外部文件（rootfs 挂载 /sdcard 的补充；支持路径参数）
                result = appReadFile(path);
            } else if (path.startsWith("/health")) {
                result = "OK"; // 存活探测（仍需 token）：客户端可据此区分「桥没起」与「命令失败」
            } else if (path.startsWith("/app/device")) {
                result = appDevice();
            } else if (path.startsWith("/app/apps")) {
                result = appList(path);
            } else if (path.startsWith("/app/vibrate")) {
                result = appVibrate(path);
            } else if (path.startsWith("/app/ask")) {
                result = appAsk(path);
            } else if (path.startsWith("/app/version")) {
                result = appVersion();
            } else if (path.startsWith("/app/help")) {
                result = appHelp();
            } else if (path.startsWith("/app/plugins")) {
                result = appPlugins(path);
            } else if (path.startsWith("/app/overlay")) {
                result = appOverlay(path);
            } else if (path.startsWith("/app/location")) {
                // 位置 / 传感器 / 手电：手机相对服务器真正独有的那几样能力。
                // 顺序要紧 —— /app/sensors 必须在 /app/sensor 之前判，
                // 否则 startsWith 会让「列表」被「读单个」抢走。
                result = DeviceSense.location(ctx, "1".equals(getParam(queryOf(path), "fresh", "")));
            } else if (path.startsWith("/app/sensors")) {
                result = DeviceSense.sensorList(ctx);
            } else if (path.startsWith("/app/sensor")) {
                result = DeviceSense.sensorRead(ctx, getParam(queryOf(path), "name", "light"));
            } else if (path.startsWith("/app/torch")) {
                String on = getParam(queryOf(path), "on", "1");
                result = DeviceSense.torch(ctx, !"0".equals(on) && !"off".equalsIgnoreCase(on));
            } else if (path.startsWith("/app/export")) {
                result = appExport(path);
            } else {
                result = "[UNKNOWN_ENDPOINT]";
            }
            // 关键：result 必须包引号 —— 旧实现输出 {"result":YES} 是非法 JSON，
            // 客户端（adb-shell.py 判 '"YES"' in body / agent 用 json 解析）全部失效：
            // 用户点「允许」也会被当成拒绝。
            writeBridgeResponse(c, responseJson != null ? responseJson
                    : "{\"result\":\"" + jsonEscape(result) + "\"}");
        } catch (Exception ignored) {
        } finally {
            try { client.close(); } catch (IOException ignored) {}
        }
    }

    // ================= App 层交互端点（agent 通过 3095 桥调用） =================

    /** /app/notify?title=&text= ：发通知栏提醒（三轨灵动胶囊接力与前台 Toast） */
    private String appNotify(String path) {
        try {
            String q = queryOf(path);
            String title = getParam(q, "title", "任务完成");
            String text = getParam(q, "text", "");
            if (text.isEmpty()) text = "智能体已结束任务，点击查看结果";
            title = safeDisplay(title);
            text = safeDisplay(text);
            String compactDetail = text.replaceAll("[\\r\\n]+", " ").trim();
            if (compactDetail.length() > 60) compactDetail = compactDetail.substring(0, 59) + "…";
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);

            if (nm != null) {
                if (Build.VERSION.SDK_INT >= 26) {
                    NotificationChannel ch = new NotificationChannel(
                            Constants.CHANNEL_TASK_RESULT, "任务结果与交互",
                            NotificationManager.IMPORTANCE_HIGH);
                    ch.setDescription("智能体任务完成、异常结束或终止时的结果通知");
                    nm.createNotificationChannel(ch);
                }

                // 拔除运行中胶囊(2003)，无缝接力到结果胶囊(2002)
                nm.cancel(Constants.NOTIF_TASK_RUNNING);
                nm.cancel(Constants.NOTIF_TASK_STOPPED);
                isTaskActive = false;
                HarnessService.onTaskStateChanged(ctx, false);

                Intent openAppIntent = QuickChatSheetActivity.createLaunchIntent(ctx);
                PendingIntent contentPi = PendingIntent.getActivity(ctx, 201, openAppIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

                Intent actionIntent = QuickChatSheetActivity.createLaunchIntent(ctx);
                PendingIntent actionPi = PendingIntent.getActivity(ctx, 202, actionIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

                String statusLabel = "任务完成";
                String btnText = "返回对话";
                if (title.contains("失败") || title.contains("中断") || title.contains("异常") || title.contains("终止") || title.contains("挂起")) {
                    statusLabel = "任务状态";
                    btnText = "返回对话";
                }

                String capsuleText = TaskCapsule.result(title);
                ModelBrand brand = ModelBrand.resolve(getParam(q, "provider", ""), getParam(q, "model", ""));

                NotificationCompat.Action replyAction = new NotificationCompat.Action.Builder(
                        R.drawable.ic_alarm_white, "💬 " + btnText, actionPi)
                        .build();

                NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, Constants.CHANNEL_TASK_RESULT)
                        .setSmallIcon(R.drawable.ic_whale_logo)
                        .setContentTitle(title)
                        .setContentText(compactDetail)
                        .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                        .setContentIntent(contentPi)
                        .addAction(replyAction)
                        .setOngoing(true)
                        .setAutoCancel(true);

                attachFocusCapsule(ctx, b, title, compactDetail, statusLabel, btnText, capsuleText, actionPi, true, brand);
                b.setOnlyAlertOnce(false);

                try {
                    nm.notify(Constants.NOTIF_TASK, b.build());
                } catch (Throwable ignored) {}
            }

            // 前台提示用户
            if (TaskNotifier.appInForeground) {
                final String finalTitle = title;
                final String finalText = text;
                com.deepseekharness.app.util.ToastHelper.show(
                        ctx,
                        "✓ " + finalTitle + "：" + (finalText.length() > 30 ? finalText.substring(0, 30) + "…" : finalText),
                        Toast.LENGTH_SHORT
                );
            }

            return "OK";
        } catch (Throwable e) {
            return "ERROR: " + safeError(e);
        }
    }

    // 命令确认租约：/confirm 与原生确认浮层仍共用，手机动作已迁至 MCP。
    private static volatile long uiGrantUntil = 0L;
    /** 容器内 nsenter / 宿主操作独立 10 分钟租约（单调时钟，完全独立于危险命令开关与普通租约）。 */
    private static volatile long hostExecGrantUntil = 0L;
    private static final long UI_GRANT_MS = 10 * 60 * 1000L;
    public static final String STORAGE_GUARD_SCRIPT = "/data/adb/dsha/scripts/storage-guard.sh";

    // Both leases are monotonic and process-local. A writable guest/shared file is not approval.
    public static void grantAuthLease(long durationMs) {
        uiGrantUntil = android.os.SystemClock.elapsedRealtime() + Math.max(0L, Math.min(UI_GRANT_MS, durationMs));
    }

    public static void revokeAuthLease() {
        uiGrantUntil = 0L;
        revokeHostExecLease();
    }

    public static boolean isLeaseActive() {
        return android.os.SystemClock.elapsedRealtime() < uiGrantUntil;
    }

    /** 授予容器宿主操作独立 10 分钟租约（绝不影响危险命令或共享存储挂载）。 */
    public static void grantHostExecLease(long durationMs) {
        hostExecGrantUntil = android.os.SystemClock.elapsedRealtime() + Math.max(0L, Math.min(UI_GRANT_MS, durationMs));
    }

    /** 清除容器宿主操作 10 分钟租约。 */
    public static void revokeHostExecLease() {
        hostExecGrantUntil = 0L;
    }

    /** 检查容器宿主操作独立 10 分钟租约是否有效。 */
    public static boolean isHostExecLeaseActive() {
        return android.os.SystemClock.elapsedRealtime() < hostExecGrantUntil;
    }

    /** 用户关闭全局共享存储挂载开关时，同步清除本进程内已记住的对话级挂载免确认资格。 */
    public static void revokeStorageConversationGrants() {
        HttpShellService svc = instance;
        if (svc != null) {
            svc.commandApprovals.revokeConversationGrants(CommandApprovalQueue.Category.STORAGE_MOUNT);
        }
    }

    private static String sanitizeStorageToken(String value) {
        if (value == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < value.length() && sb.length() < 200; i++) {
            char ch = value.charAt(i);
            if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')
                    || (ch >= '0' && ch <= '9') || ch == '_' || ch == '.' || ch == ':' || ch == '-') {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    /** 在宿主侧调用统一挂载管理器 storage-guard.sh（供 3095 桥与配置页共用）。 */
    public static String runStorageGuard(String... args) {
        StringBuilder cmd = new StringBuilder("sh ").append(STORAGE_GUARD_SCRIPT);
        if (args != null) {
            for (String arg : args) {
                if (arg == null || arg.isEmpty()) continue;
                String safe = sanitizeStorageToken(arg);
                if (!safe.isEmpty()) {
                    cmd.append(' ').append(safe);
                }
            }
        }
        String shellCmd = cmd.toString();
        try {
            // 必须优先使用 su -mm 进入全局主挂载命名空间，与 start.sh 保持同一命名空间，
            // 否则 bind mount 仅在 App 私有挂载命名空间生效，chroot 容器内不可见。
            Process p;
            try {
                ProcessBuilder pb = new ProcessBuilder("su", "-mm", "-c", shellCmd);
                pb.redirectErrorStream(true);
                p = pb.start();
            } catch (Throwable ignored) {
                ProcessBuilder fallback = new ProcessBuilder("su", "-c", shellCmd);
                fallback.redirectErrorStream(true);
                p = fallback.start();
            }
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            java.io.InputStream in = p.getInputStream();
            Thread reader = new Thread(() -> {
                byte[] buf = new byte[4096];
                try {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        bos.write(buf, 0, n);
                        if (bos.size() > 64 * 1024) break;
                    }
                } catch (Throwable ignored) {}
            }, "storage-guard-reader");
            reader.start();
            boolean finished = p.waitFor(15, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                reader.join(500);
                return "STATE=ERROR\nMOUNTED=UNKNOWN\nREASON=storage_guard_timeout";
            }
            reader.join(2000);
            String out = bos.toString("UTF-8").trim();
            if (reader.isAlive() || p.exitValue() != 0) {
                // A failed command may still describe a live mount. Never report it as detached.
                return "STATE=ERROR\nMOUNTED=UNKNOWN\nREASON=storage_guard_exit_" + p.exitValue();
            }
            if (out.isEmpty()) {
                return "STATE=ERROR\nMOUNTED=UNKNOWN\nREASON=empty_output_exit_" + p.exitValue();
            }
            return out;
        } catch (Throwable e) {
            return "STATE=ERROR\nMOUNTED=UNKNOWN\nREASON=" + safeError(e);
        }
    }

    /** GET /app/storage/status ：查询宿主侧共享存储真实挂载状态。 */
    private String appStorageStatus() {
        return runStorageGuard("status");
    }

    /** Read-only handshake. Neither this route nor any submitted command can set the mode. */
    private String guardReadiness() {
        if (!running || instance != this || !android.os.Process.myUserHandle().equals(android.os.UserHandle.getUserHandleForUid(0))) {
            return approvalErrorJson("NOT_READY");
        }
        try {
            boolean restricted = new com.deepseekharness.app.core.ConfigStore(ctx).isRestrictedRoot();
            return "{\"protocol\":2,\"execution_protocol\":1,\"guard_version\":2,\"mode\":\""
                    + (restricted ? "restricted" : "legacy") + "\"}";
        } catch (RuntimeException invalidSetting) {
            return approvalErrorJson("INVALID_GUARD_MODE");
        }
    }

    // The switch is for NEXT startup. Only the module's protected, atomically published
    // snapshot describes this launch. Never infer legacy from a missing payload or a failed read.
    private String readLaunch() {
        Process process = null;
        try {
            process = new ProcessBuilder("su", "-mm", "-c",
                    "f=/data/adb/dsha/guard-active-v1; k=/data/adb/dsha/guard-origin-v1; "
                    + "[ -f \"$f\" ] && [ ! -L \"$f\" ] && [ -f \"$k\" ] && [ ! -L \"$k\" ] || exit 1; "
                    + "if printf %s restricted | cmp -s - \"$f\"; then printf restricted:; "
                    + "elif printf %s legacy | cmp -s - \"$f\"; then printf legacy:; else exit 1; fi; "
                    + "head -c 65 \"$k\"").start();
            process.getOutputStream().close();
            if (!process.waitFor(4, TimeUnit.SECONDS) || process.exitValue() != 0) return null;
            try (BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String launch = in.readLine();
                if (launch != null && launch.matches("(restricted|legacy):[0-9a-f]{64}")) return launch;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | SecurityException unavailable) {
            // No fallback to a guest file, environment flag or request parameter.
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
        return null;
    }

    // An origin proof binds the routing tuple to the DSH contributor, not to a particular
    // human or command. It never replaces the bridge token or the immutable approval record.
    private static boolean validOrigin(String query, String launch) {
        String proof = getParam(query, "source_proof", "");
        if (launch == null || !proof.matches("[A-Za-z0-9_-]{43}")) return false;
        String[] fields = {"DSHA-ORIGIN-1", getParam(query, "root_session_id", ""),
                getParam(query, "session_id", ""), getParam(query, "conversation_title", ""),
                getParam(query, "agent_title", "")};
        for (String field : fields) if (field.indexOf('\0') >= 0) return false;
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(launch.substring(launch.indexOf(':') + 1)
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII), "HmacSHA256"));
            byte[] tag = mac.doFinal(String.join("\0", fields).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.security.MessageDigest.isEqual(java.util.Base64.getUrlEncoder().withoutPadding().encode(tag),
                    proof.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        } catch (java.security.GeneralSecurityException error) {
            return false;
        }
    }

    private String lastLaunch;

    private String currentLaunch() {
        String launch = readLaunch();
        if (launch == null) return null;
        synchronized (approvalState) {
            if (!launch.equals(lastLaunch)) {
                // Do not carry pending actions or grants across a restart or a mode change.
                if (lastLaunch != null) commandApprovals.cancelAll();
                revokeAuthLease();
                for (CommandApprovalQueue.Category kind : CommandApprovalQueue.Category.values()) {
                    commandApprovals.revokeConversationGrants(kind);
                }
                lastLaunch = launch;
            }
            return launch;
        }
    }

    /** Execution receives only a reference. Never accept replacement arguments. */
    private CommandApprovalQueue.Request claimAction(String path, CommandApprovalQueue.Category category) {
        String q = queryOf(path);
        if (!"1".equals(getParam(q, "execution_protocol", ""))
                || !category.name().toLowerCase(java.util.Locale.ROOT).equals(getParam(q, "category", ""))
                || Query.raw(q, "cmd") != null || Query.raw(q, "host_payload") != null) return null;
        String launch = currentLaunch();
        if (launch == null || (category == CommandApprovalQueue.Category.HOST_EXEC
                && !launch.startsWith("restricted:"))) return null;
        return commandApprovals.claimApproved(getParam(q, "request_id", ""),
                getParam(q, "root_session_id", ""), getParam(q, "session_id", ""), category);
    }

    private String appDiagnosticExecute(String path) {
        CommandApprovalQueue.Request request = claimAction(path, CommandApprovalQueue.Category.HOST_EXEC);
        if (request == null) return approvalErrorJson("FORBIDDEN");
        boolean success = false;
        boolean unknown = true;
        try {
            HostAction action = HostDiagnostics.decode(request.payload);
            if (!action.display().equals(request.command)) {
                unknown = false;
                return approvalErrorJson("CONFLICT");
            }
            HostDiagnostics.Result result = runDiagnostic(action);
            unknown = result.unknown;
            success = result.code == 0;
            return "{\"protocol\":2,\"execution_protocol\":1,\"category\":\"host_exec\",\"request_id\":\""
                    + request.id + "\",\"exit_code\":" + result.code + ",\"stdout\":\"" + result.stdout
                    + "\",\"stderr\":\"" + result.stderr + "\"}";
        } finally {
            if (unknown) commandApprovals.finishUnknown(request);
            else commandApprovals.finishExecution(request, success);
        }
    }

    private HostDiagnostics.Result runDiagnostic(HostAction action) {
        return HostDiagnostics.run(action);
    }

    private String appStorageExecute(String path) {
        CommandApprovalQueue.Request request = claimAction(path, CommandApprovalQueue.Category.STORAGE_MOUNT);
        if (request == null) return "[FORBIDDEN: 缺少有效且未消费的共享存储审批记录]";
        boolean success = false;
        boolean unknown = true;
        try {
            String result = runStorageGuard("mount-temp", "--batch", request.id,
                    "--root-session", request.source.getRootSessionId());
            java.util.List<String> lines = java.util.Arrays.asList(result.split("\n"));
            unknown = lines.contains("MOUNTED=UNKNOWN");
            success = lines.contains("MOUNTED=1") && ((lines.contains("STATE=GLOBAL") && lines.contains("GLOBAL_ENABLED=1"))
                    || (lines.contains("STATE=TEMPORARY") && lines.contains("BATCH_ID=" + request.id)
                    && lines.stream().anyMatch(v -> v.matches("REMAINING_SEC=([1-9][0-9]?|[1-5][0-9]{2}|600)"))));
            return success || lines.contains("STATE=ERROR") ? result : "[FAILED: 挂载状态未确认，请查询原请求]";
        } finally {
            if (unknown) commandApprovals.finishUnknown(request);
            else commandApprovals.finishExecution(request, success);
        }
    }

    /** GET /app/storage/release?root_session_id=&session_id= ：
     *  校验有效会话后提前解除当前临时挂载（绝不改动用户手动全局开关）。 */
    private String appStorageRelease(String path) {
        String query = queryOf(path);
        CommandApprovalSource source = commandSource(query);
        if (!source.hasConversation() || !validOrigin(query, currentLaunch())) {
            return "[FORBIDDEN: 缺少有效会话来源]";
        }
        return runStorageGuard("release", "--root-session", source.getRootSessionId());
    }

    /**
     * Retired phone routes keep a stable, side-effect-free error for older callers.
     * Authentication still runs before this lookup; do not forward through a second UI executor.
     */
    static String retiredPhoneAction(String target) {
        String endpoint = target.split("\\?", 2)[0];
        String replacement;
        if (endpoint.equals("/app/ui") || endpoint.startsWith("/app/ui/")) {
            replacement = "mcp__phone__screen / tap / type / scroll / key / tap_xy";
        } else if (endpoint.startsWith("/app/launch") || endpoint.startsWith("/app/open")) {
            replacement = "mcp__phone__open";
        } else if (endpoint.startsWith("/app/clip")) {
            replacement = "mcp__phone__clipboard";
        } else if (endpoint.startsWith("/app/share")) {
            replacement = "mcp__phone__intent(kind=share)";
        } else {
            return null;
        }
        return "[RETIRED_USE_MCP] " + endpoint + " 已退役；请使用 " + replacement
                + "。本请求未执行手机动作，不提供 HTTP / Root 操作后备。";
    }

    /**
     * {@code /app/overlay?session=&kind=delta|tool|text|done|clear&text=} ——
     * 把 agent 正在生成的内容送到屏幕顶部的流式悬浮条（{@link OverlayController}）。
     *
     * <p>返回值刻意分三种，让插件侧能自己降级：{@code DISABLED}（用户没开这个功能）、
     * {@code NO_PERMISSION}（没给悬浮窗权限）、{@code OK}。插件拿到前两种就该停止推送 ——
     * 流式增量是高频调用，白发一路 HTTP 纯属烧电。
     */
    /**
     * {@code /app/plugins}：让 dsh 进程内的插件把<b>真实加载状态</b>报给 App，
     * 也可以只读回上一次上报。
     *
     * <p><b>为什么要走桥，而不是 App 自己读文件</b>：App 只能读 profile 的 package.json
     * 猜「注册了没有」，而<b>注册了不等于加载成功</b> —— 入口文件缺失、inject 的服务不存在、
     * patch 里的 name 与目标行对不上，都会让插件静静地不生效，而 package.json 看起来一切正常。
     * 只有跑在 dsh 进程里的插件能通过 cordis 上下文看到真实状态。这正是「插件装了没反应」
     * 一直缺的那份证据 —— 缺了它，App 只能猜，用户只能重装。
     *
     * <p>约定：
     * <ul>
     *   <li>{@code ?loaded=a,b&failed=c}（逗号分隔）→ 上报，存起来给插件页与自检用；</li>
     *   <li>不带参数 → 只读，返回 {@code LOADED:… / FAILED:… / AT:<毫秒时间戳>}。</li>
     * </ul>
     */
    /**
     * {@code /app/help}：3095 桥的完整端点清单，纯文本、给 agent 读。
     *
     * <p><b>为什么要有这个端点</b>：这份清单原来整份写在 device-shell-guide 的注入提示词里
     * （12KB，约几千 token），而它是<b>每一轮对话都要付的成本</b> —— 哪怕这轮根本不碰设备。
     * 挪到运行时按需查之后，提示词只留骨架，agent 要用设备能力时 curl 一次就拿到全部细节。
     *
     * <p>还有个额外好处：这份清单跟端点实现<b>在同一个文件里</b>，加端点时顺手就更新了；
     * 写在插件的提示词里则要改 assets、bump 版本、重签清单，于是必然脱节
     * （AGENTS.md 里「文档说 14 个端点、实际 26 个」就是这么来的）。
     */
    /**
     * 桥协议版本 —— 插件侧靠它判断「这台 App 支持哪些端点」。
     *
     * <p><b>什么时候该涨</b>（写清楚，否则这个号形同虚设）：
     * <ul>
     *   <li><b>加新端点：不涨。</b>老插件不知道新端点，行为不变；新插件想用新端点，
     *       自己 try 一下拿 404 就知道了；</li>
     *   <li><b>改已有端点的参数含义、返回格式，或删端点：涨。</b>这类改动会让按老约定
     *       写的插件静默拿到错东西 —— 那正是版本号要挡的事。</li>
     * </ul>
     *
     * <p>所以插件的正确写法是 {@code if (protocol >= N)} 而不是 {@code == N}。
     */
    private static final int BRIDGE_PROTOCOL = 2;

    /**
     * {@code /app/version}：桥协议与 App 版本，给插件做特性检测。
     *
     * <p>没有这个端点时，插件只能靠「试着调一下看会不会 404」来猜 App 的能力，
     * 而 dsh 与 DSHA 是各自升级的 —— 用户完全可能拿新插件配旧 App。
     */
    private String appVersion() {
        return "BRIDGE_PROTOCOL=" + BRIDGE_PROTOCOL + "\n"
                + "APP_VERSION=" + BuildConfig.VERSION_NAME + "\n"
                + "APP_CODE=" + BuildConfig.VERSION_CODE + "\n"
                + "HINT=端点清单见 /app/help；判版本请用 >= 而不是 ==\n";
    }

    private String appHelp() {
        return "DSHA " + PORT + " 设备与运行时桥（BRIDGE_PROTOCOL=" + BRIDGE_PROTOCOL + "）\n"
            + "token 取自 /root/.dsh/.bridge_token，下面记为 $T。\n"
            + "带中文/空格的参数一律用 -G --data-urlencode，别手写 URL 编码。\n"
            + "\n"
            + "== 手机任务统一使用 MCP ==\n"
            + "打开应用或链接用 mcp__phone__open；读屏、点击、输入、滚动、截图用相应手机 MCP 工具。\n"
            + "原生事务优先；没有可用业务接口才用 GUI。请求已发出不等于事务完成，结果未知时先核对，不重复执行。\n"
            + "协议 2 已退役旧 HTTP 手机动作；旧调用返回 [RETIRED_USE_MCP]，不执行动作。\n"
            + "不要把设备桥、/exec、ADB 或 Root 命令当手机 MCP 拒绝或不可用时的操作后备。\n"
            + "\n"
            + "== 独立设备与文件能力（不属于手机操作 MCP）==\n"
            + "/app/device                     机型/系统/电量/网络/屏幕/存储/内存\n"
            + "/app/readfile?path=/sdcard/…    读外部文件\n"
            + "/app/export?path=/root/report.md  导出产物到 Download/DSHA\n"
            + "\n"
            + "== 共享存储按需挂载（默认仅挂 /sdcard/Download/DSHA）==\n"
            + "默认仅挂载 /sdcard/Download/DSHA（软链 /root/内部存储），完整存储使用独立挂载点 /mnt/手机存储（别名 /mnt/sdcard）\n"
            + "容器内优先使用命令：dsha-storage status | mount [原因] | release\n"
            + "/app/storage/status                      查询真实挂载状态与剩余秒数\n"
            + "/app/diagnostic/execute                 仅执行已批准的结构化宿主操作（getprop/dumpsys/logcat/settings/pm/am/cmd），不接受通用 Shell 或重启\n"
            + "/app/storage/execute                    仅执行已批准的单次 10 分钟挂载；两者均须原 ID、会话、类别及执行协议\n"
            + "/app/storage/release                     提前解除当前临时挂载（不影响用户手动全局开关）\n"
            + "\n"
            + "== 与用户交互及任务运行时 ==\n"
            + "/app/ask?options=继续|取消 + q=…  弹窗阻塞等回答（最多三个选项）\n"
            + "/app/notify?title=… + text=…      任务结果通知（会结束运行通知，不是 MCP 普通提醒）\n"
            + "/app/toast + text=…               App 内提示\n"
            + "/app/vibrate?ms=300               震动\n"
            + "/app/task/*、/app/overlay、/app/freeze/state 为既有插件/运行时调用保留\n"
            + "/confirm/submit、/confirm/status、/confirm/cancel 为命令审批协议 2（category=danger_command|host_exec|storage_mount 三类完全隔离，特权分类须带有效会话标识）；危险命令本地执行；受限宿主操作和临时挂载要求 execution_protocol=1，批准后按原 ID 领取一次。原有模式的宿主命令只审批、本地执行\n"
            + "/health 检查桥连通性；不再提供旧 /confirm 或 /exec 执行入口\n"
            + "\n"
            + "== 传感器与位置（默认关闭，需用户在配置页勾选）==\n"
            + "/app/location（加 fresh=1 强制重新定位，可能等数秒）\n"
            + "/app/sensors 列表 · /app/sensor?name=light 读值\n"
            + "（light 环境光 lux / accel / gyro / magnet / pressure / proximity /\n"
            + " gravity / rotation 姿态四元数 / steps 开机后步数）\n"
            + "/app/torch?on=1 手电\n"
            + "返回 DISABLED 或 NO_PERMISSION 时停止该能力，不能用另一通道绕过。\n"
            + "\n"
            + "== 插件状态与特性检测 ==\n"
            + "/app/plugins                          读回上次上报的加载状态\n"
            + "/app/plugins?loaded=a,b&failed=c      上报（插件侧用）\n"
            + "/app/version                          桥协议版本 + App 版本（按 >= 判断）\n"
            + "/app/help                             本清单\n";
    }

    private String appPlugins(String path) {
        try {
            String q = queryOf(path);
            String loaded = getParam(q, "loaded", null);
            String failed = getParam(q, "failed", null);
            String safeLoaded = loaded == null ? null : safeDisplay(loaded.trim());
            String safeFailed = failed == null ? null : safeDisplay(failed.trim());
            android.content.SharedPreferences sp =
                    ctx.getSharedPreferences("deepseekharness", Context.MODE_PRIVATE);
            if (loaded == null && failed == null) {
                return "LOADED:" + sp.getString("plugin_loaded", "")
                        + "\nFAILED:" + sp.getString("plugin_failed", "")
                        + "\nAT:" + sp.getLong("plugin_report_ts", 0L);
            }
            sp.edit()
                    .putString("plugin_loaded", safeLoaded == null ? "" : safeLoaded)
                    .putString("plugin_failed", safeFailed == null ? "" : safeFailed)
                    .putLong("plugin_report_ts", System.currentTimeMillis())
                    .apply();
            // 有加载失败的就写进活动日志 —— 那是用户唯一能看到「插件为什么没反应」的地方
            if (failed != null && !failed.trim().isEmpty()) {
                try {
                    HarnessController.get(ctx).logActivity("插件加载失败：" + safeFailed);
                } catch (Throwable ignored) {
                }
            }
            return "OK";
        } catch (Throwable e) {
            return "ERROR: " + safeError(e);
        }
    }

    private String appOverlay(String path) {
        try {
            String q = queryOf(path);
            String kind = getParam(q, "kind", "delta");
            String text = getParam(q, "text", "");
            String session = getParam(q, "session", "");
            String displayText = safeDisplay(text);
            if (!OverlayController.enabled(ctx)) return "DISABLED";
            if (!OverlayController.permitted(ctx)) return "NO_PERMISSION";
            // 让插件知道用户想不想看这两类内容，省得白发一路 HTTP
            if ("reasoning".equals(kind) && !OverlayController.showReasoning(ctx)) {
                return "SKIP_REASONING";
            }
            OverlayController.push(ctx, session, kind, displayText);
            return OverlayController.showCommand(ctx) ? "OK" : "OK_NO_CMD";
        } catch (Throwable e) {
            return "ERROR: " + safeError(e);
        }
    }

    private String appToast(String path) {
        try {
            final String text = getParam(queryOf(path), "text", "");
            if (text.isEmpty()) return "NO_TEXT";
            final String displayText = safeDisplay(text);
            com.deepseekharness.app.util.ToastHelper.show(ctx, displayText, android.widget.Toast.LENGTH_LONG);
            return "OK";
        } catch (Throwable e) {
            return "ERROR: " + safeError(e);
        }
    }

    /** /app/readfile?path= ：读外部文件（文本，限制 256KB）。路径如 /sdcard/Download/x.txt
     *  安全：禁止读凭据文件（.env / .bridge_token / settings.yaml —— 含 API key/对话密钥）。 */
    private String appReadFile(String path) {
        try {
            String p = getParam(queryOf(path), "path", "");
            if (p.isEmpty()) return "NO_PATH";
            String lower = p.toLowerCase();
            if (lower.endsWith("/.env") || lower.contains("/.env/")
                    || lower.contains(".bridge_token") || lower.contains("settings.yaml")) {
                return "FORBIDDEN: 凭据文件不可读（.env/.bridge_token/settings.yaml）";
            }
            java.io.File f = new java.io.File(p);
            // 只允许读取外部存储（/sdcard 或 /storage/emulated/0）：
            // 否则 agent 可绕过过滤直接读 App 私有目录（SharedPreferences 里含 API key）
            String canon;
            try {
                canon = f.getCanonicalPath();
            } catch (Exception e) {
                return "FORBIDDEN: 路径无法解析（" + p + "）";
            }
            // 前缀匹配必须带路径分隔符，否则 /sdcardEVIL/x、/storage/emulated/0abc/x
            // 这类路径会被当成外部存储放行。原实现算了 external 又不用它，
            // 实际生效的是下面那个不带斜杠的宽松判断 —— 等于白名单形同虚设。
            // （TarGzipExtractor.linkSafeWithin 里的同类校验就做对了：前缀 + 分隔符）
            boolean external = canon.equals("/sdcard") || canon.startsWith("/sdcard/")
                    || canon.equals("/storage/emulated/0") || canon.startsWith("/storage/emulated/0/");
            if (!external) {
                return "FORBIDDEN: 仅允许读取 /sdcard 外部存储（" + p + "）";
            }
            if (!f.isFile()) return "NOT_FOUND: " + p;
            if (f.length() > 256 * 1024) return "TOO_LARGE: " + f.length();
            byte[] bytes = new byte[(int) f.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int off = 0;
                while (off < bytes.length) {
                    int n = in.read(bytes, off, bytes.length - off);
                    if (n < 0) break;
                    off += n;
                }
            }
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable e) {
            return "ERROR: " + safeError(e);
        }
    }

    // ================= App 层能力（不需要 ADB / Shizuku，agent 直接调） =================

    /** /app/device ：设备状态一览（机型/系统/电量/网络/屏幕/存储/内存） */
    private String appDevice() {
        StringBuilder sb = new StringBuilder();
        try {
            sb.append("model=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
            sb.append("android=").append(Build.VERSION.RELEASE)
                    .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");
            try {
                android.os.BatteryManager bm =
                        (android.os.BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
                android.content.Intent st = ctx.registerReceiver(null,
                        new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
                int status = st == null ? -1 : st.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
                boolean charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING
                        || status == android.os.BatteryManager.BATTERY_STATUS_FULL;
                int level = bm == null ? -1
                        : bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
                sb.append("battery=").append(level).append("% charging=").append(charging).append('\n');
            } catch (Throwable ignored) {
            }
            try {
                android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                        ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                String net = "none";
                if (cm != null) {
                    android.net.Network n = cm.getActiveNetwork();
                    android.net.NetworkCapabilities nc = n == null ? null : cm.getNetworkCapabilities(n);
                    if (nc != null) {
                        if (nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) net = "wifi";
                        else if (nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) net = "cellular";
                        else if (nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) net = "ethernet";
                        else net = "other";
                    }
                }
                sb.append("network=").append(net).append('\n');
            } catch (Throwable ignored) {
            }
            try {
                android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                sb.append("screen=").append(pm != null && pm.isInteractive() ? "on" : "off").append('\n');
            } catch (Throwable ignored) {
            }
            sb.append("app_foreground=").append(MainActivity.current != null).append('\n');
            try {
                android.os.StatFs fs = new android.os.StatFs(
                        android.os.Environment.getExternalStorageDirectory().getPath());
                long free = fs.getAvailableBytes(), total = fs.getTotalBytes();
                sb.append("storage_free=").append(HarnessController.fmtBytes(free))
                        .append(" total=").append(HarnessController.fmtBytes(total)).append('\n');
            } catch (Throwable ignored) {
            }
            try {
                android.app.ActivityManager am =
                        (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
                android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
                if (am != null) {
                    am.getMemoryInfo(mi);
                    sb.append("memory_free=").append(HarnessController.fmtBytes(mi.availMem))
                            .append(" total=").append(HarnessController.fmtBytes(mi.totalMem)).append('\n');
                }
            } catch (Throwable ignored) {
            }
        } catch (Throwable e) {
            return "ERROR: " + safeError(e);
        }
        return sb.toString().trim();
    }

    /** /app/apps?q=关键字&limit=50 ：已装应用列表（每行「包名<TAB>应用名」） */
    private String appList(String path) {
        try {
            String q = getParam(queryOf(path), "q", "").toLowerCase();
            int limit = 50;
            try {
                limit = Math.max(1, Math.min(300, Integer.parseInt(getParam(queryOf(path), "limit", "50"))));
            } catch (Exception ignored) {
            }
            boolean userOnly = !"0".equals(getParam(queryOf(path), "user", "1")); // 默认只列第三方应用
            android.content.pm.PackageManager pm = ctx.getPackageManager();
            java.util.List<android.content.pm.PackageInfo> all = pm.getInstalledPackages(0);
            StringBuilder sb = new StringBuilder();
            int n = 0;
            for (android.content.pm.PackageInfo pi : all) {
                if (pi.applicationInfo == null) continue;
                boolean sys = (pi.applicationInfo.flags
                        & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0;
                if (userOnly && sys) continue;
                String label = String.valueOf(pm.getApplicationLabel(pi.applicationInfo));
                if (!q.isEmpty() && !pi.packageName.toLowerCase().contains(q)
                        && !label.toLowerCase().contains(q)) {
                    continue;
                }
                sb.append(pi.packageName).append('\t').append(label).append('\n');
                if (++n >= limit) break;
            }
            if (n == 0) return "（没有匹配的应用）";
            return sb.append("共 ").append(n).append(" 个").toString();
        } catch (Throwable e) {
            return "ERROR: " + safeError(e);
        }
    }

    /** /app/vibrate?ms=300 ：震动提醒（长任务跑完叫醒用户） */
    private String appVibrate(String path) {
        try {
            long ms = 300;
            try {
                ms = Math.max(30, Math.min(2000, Long.parseLong(getParam(queryOf(path), "ms", "300"))));
            } catch (Exception ignored) {
            }
            android.os.Vibrator v;
            if (Build.VERSION.SDK_INT >= 31) {
                android.os.VibratorManager vm =
                        (android.os.VibratorManager) ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                v = vm == null ? null : vm.getDefaultVibrator();
            } else {
                v = (android.os.Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (v == null) return "NO_VIBRATOR";
            if (Build.VERSION.SDK_INT >= 26) {
                v.vibrate(android.os.VibrationEffect.createOneShot(ms,
                        android.os.VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                // Android 6：VibrationEffect 是 API 26，退回旧式 vibrate(ms)
                v.vibrate(ms);
            }
            return "OK: 震动 " + ms + "ms";
        } catch (Throwable e) {
            return "ERROR: " + safeError(e);
        }
    }

    /** /app/ask?q=问题&options=选项A|选项B|选项C ：弹窗 + 通知栏双通道问用户，阻塞等回答（最多 3 个选项，120 秒超时） */
    private String appAsk(String path) {
        String q = getParam(queryOf(path), "q", "");
        String optRaw = getParam(queryOf(path), "options", "");
        if (q.isEmpty()) return "NO_QUESTION";
        String[] parts = optRaw.isEmpty() ? new String[] { "好" } : optRaw.split("\\|");
        final String[] opts = parts.length <= 3 ? parts : new String[] { parts[0], parts[1], parts[2] };
        final String displayQuestion = safeDisplay(q);
        final String[] displayOptions = new String[opts.length];
        for (int i = 0; i < opts.length; i++) displayOptions[i] = safeDisplay(opts[i]);
        // 检查与置位必须原子（见 askBusy 声明处）。CAS 成功之后立刻进 try，
        // 保证任何返回路径都会在 finally 里放开它。
        if (!askBusy.compareAndSet(false, true)) {
            return "[BUSY] 上一次提问还在等待用户回答";
        }
        try {
            final CountDownLatch latch = new CountDownLatch(1);
            final long myEpoch = askEpoch.incrementAndGet();
            askAnswer = "";
            askResolved.set(false);
            pendingAskLatch = latch;

            // 1. 发送高优先级常驻通知（带选项快捷操作按钮，前台、后台与锁屏均可一键回答）
            showAskNotification(q, opts, myEpoch);

            // 2. 若前台 Activity 活跃，同时展示弹窗
            final MainActivity act = MainActivity.current;
            if (act != null) {
                final AuthPromptInfo info = parseAuthPrompt(q, "💬 助手提问", opts);
                act.runOnUiThread(() -> {
                    try {
                        if (act.isFinishing() || act.isDestroyed()) return;
                        androidx.appcompat.app.AlertDialog.Builder b =
                                new com.deepseekharness.app.ui.DshaDialogBuilder(act)
                                        .setTitle(info.title).setMessage(info.detail);
                        b.setPositiveButton(info.primaryBtn, (d, w) -> resolveAsk(opts[0], myEpoch));
                        if (opts.length > 1) {
                            b.setNegativeButton(info.secondaryBtn, (d, w) -> resolveAsk(opts[1], myEpoch));
                        }
                        if (opts.length > 2) {
                            b.setNeutralButton(displayOptions[2], (d, w) -> resolveAsk(opts[2], myEpoch));
                        }
                        b.setCancelable(false);
                        pendingAskDialog = b.show();
                    } catch (Throwable e) {
                        android.util.Log.w("DSHA", "提问弹窗弹出失败，仍可从通知回答：" + safeError(e));
                    }
                });
            }

            try {
                boolean answered = latch.await(120, TimeUnit.SECONDS);
                if (!answered) return "[TIMEOUT] 用户 120 秒内没有回答";
                return askAnswer.isEmpty() ? "[DISMISSED] 用户关掉了提问框" : askAnswer;
            } catch (InterruptedException e) {
                return "[INTERRUPTED]";
            }
        } finally {
            pendingAskLatch = null;
            dismissAskDialog();
            cancelAskNotification();
            askBusy.set(false);
        }
    }

    public static class AuthPromptInfo {
        public final String title;
        public final String detail;
        public final String statusLabel;
        public final String capsuleText;
        public final String primaryBtn;
        public final String secondaryBtn;

        public AuthPromptInfo(String title, String detail, String statusLabel, String capsuleText, String primaryBtn, String secondaryBtn) {
            this.title = title;
            this.detail = detail;
            this.statusLabel = statusLabel;
            this.capsuleText = capsuleText;
            this.primaryBtn = primaryBtn;
            this.secondaryBtn = secondaryBtn;
        }
    }

    private static AuthPromptInfo parseAuthPrompt(String raw, String defaultTitle, String[] opts) {
        String s = raw == null ? "" : raw.trim();
        String btn0 = (opts != null && opts.length > 0 && !opts[0].isEmpty()) ? opts[0] : "允许";
        String btn1 = (opts != null && opts.length > 1 && !opts[1].isEmpty()) ? opts[1] : "拒绝";

        // 1. DSH 沙箱提权审批（escalate sandbox to ... / danger-full-access / workspace-write）
        if (s.contains("escalate sandbox") || s.contains("danger-full-access") || s.contains("workspace-write") || s.contains("escalate")) {
            String detail = s;
            if (detail.startsWith("escalate sandbox to danger-full-access:")) {
                detail = detail.substring("escalate sandbox to danger-full-access:".length()).trim();
            } else if (detail.startsWith("escalate sandbox to workspace-write:")) {
                detail = detail.substring("escalate sandbox to workspace-write:".length()).trim();
            } else if (detail.startsWith("escalate sandbox to")) {
                int colonIdx = detail.indexOf(":");
                if (colonIdx != -1) {
                    detail = detail.substring(colonIdx + 1).trim();
                }
            }
            if (detail.length() > 60) detail = detail.substring(0, 59) + "…";
            if (detail.isEmpty()) detail = "模型申请提升沙箱特权，等待你的审批";
            return new AuthPromptInfo("危险权限授权申请", detail, "权限申请", "等待授权", btn0, btn1);
        }

        // 2. 高危系统破坏性指令
        if (s.contains("reboot") || s.contains("shutdown") || s.contains("mkfs") || s.contains("wipe") || s.contains("dd if=") || s.contains("toybox") || s.contains("fdisk")) {
            String cmd = s.replace("模型试图在设备上执行：", "").replace("模型试图在设备上执行:", "").replace("是否允许？", "").trim();
            if (cmd.startsWith("`") && cmd.endsWith("`") && cmd.length() > 2) cmd = cmd.substring(1, cmd.length() - 1);
            return new AuthPromptInfo("高危系统指令确认", cmd, "指令确认", "等待确认", btn0, btn1);
        }

        // 3. 模型执行命令确认（支持 rm, node, curl, python, su, pm, am, cmd, chmod, 等全部特权与宿主命令）
        if (s.contains("模型试图在设备上执行") || s.contains("模型试图执行") ||
            s.contains("rm ") || s.contains("node ") || s.contains("curl ") || s.contains("python") ||
            s.contains("kill") || s.contains("pm ") || s.contains("cmd ") || s.contains("am ") ||
            s.contains("su ") || s.contains("chmod") || s.contains("chown") || s.contains("bash ") || s.contains("sh ")) {
            String cmd = s;
            if (cmd.contains("模型试图在设备上执行：")) {
                cmd = cmd.substring(cmd.indexOf("模型试图在设备上执行：") + "模型试图在设备上执行：".length());
            } else if (cmd.contains("模型试图在设备上执行:")) {
                cmd = cmd.substring(cmd.indexOf("模型试图在设备上执行:") + "模型试图在设备上执行:".length());
            } else if (cmd.contains("模型试图执行：")) {
                cmd = cmd.substring(cmd.indexOf("模型试图执行：") + "模型试图执行：".length());
            }
            if (cmd.contains("是否允许？")) {
                cmd = cmd.substring(0, cmd.indexOf("是否允许？"));
            }
            cmd = cmd.trim();
            if (cmd.startsWith("`") && cmd.endsWith("`") && cmd.length() > 2) {
                cmd = cmd.substring(1, cmd.length() - 1);
            }
            return new AuthPromptInfo("特权命令执行确认", cmd, "命令确认", "等待确认", btn0, btn1);
        }

        // 4. 敏感应用与支付环境
        if (s.contains("涉及支付或隐私") || (s.contains("在【") && s.contains("】里："))) {
            String target = s;
            if (target.contains("#")) target = target.substring(0, target.indexOf("#")).trim();
            if (target.startsWith("在【当前界面】里：")) target = target.substring("在【当前界面】里：".length()).trim();
            else if (target.startsWith("在【") && target.contains("】里：")) target = target.replace("在【", "").replace("】里：", ": ");
            target = target.replace("读取当前屏幕上的文字与控件", "读取当前屏幕文字与控件").trim();
            return new AuthPromptInfo("敏感操作确认", target, "敏感操作", "等待确认", btn0, btn1);
        }

        // 5. 危险权限、免打扰租约与审批
        if (s.contains("危险操作") || s.contains("高危操作") || s.contains("高危") || s.contains("危险")
                || s.contains("等待审批") || s.contains("安全审批") || s.contains("敏感操作") || s.contains("审批")
                || s.contains("授权") || s.contains("免打扰") || s.contains("租约") || s.contains("权限")) {
            String target = s;
            target = target.replace("【危险操作授权】", "")
                           .replace("【安全确认】", "")
                           .replace("是否允许本次授权？", "")
                           .replace("是否允许？", "")
                           .replace("DeepSeek-Harness 请求", "请求")
                           .replace("在【当前界面】里：", "")
                           .trim();
            if (target.contains("#")) target = target.substring(0, target.indexOf("#")).trim();
            if (target.endsWith("，") || target.endsWith(",")) target = target.substring(0, target.length() - 1).trim();
            target = target.replace("读取当前屏幕上的文字与控件", "读取当前屏幕文字与控件").trim();
            if (target.isEmpty()) target = "模型申请高危执行权限，等待你的审批";
            return new AuthPromptInfo("危险权限授权申请", target, "权限请求", "等待授权", btn0, btn1);
        }

        // 6. 屏幕操作授权
        if (s.contains("屏幕") || s.contains("文字与控件") || s.contains("读屏") || s.contains("点按")) {
            String target = s;
            if (target.contains("#")) target = target.substring(0, target.indexOf("#")).trim();
            target = target.replace("【屏幕操作】", "").replace("在【当前界面】里：", "").replace("读取当前屏幕上的文字与控件", "读取当前屏幕文字与控件").trim();
            return new AuthPromptInfo("屏幕操作授权申请", target, "权限请求", "等待授权", btn0, btn1);
        }

        // 7. 助手提问场景（明确带有提问/询问特征）
        if (s.contains("助手提问") || s.contains("ask_user") || s.contains("ask_question") || s.contains("请选择") || s.contains("多选")) {
            String cleanText = s.replace("请问", "").trim();
            if (cleanText.length() > 30) cleanText = cleanText.substring(0, 29) + "…";
            return new AuthPromptInfo("💬 助手提问", cleanText, "等待回答", "等待回答", "返回对话", "");
        }

        // 8. 文件修改确认
        if (s.contains("文件") || s.contains("覆盖") || s.contains("修改") || s.contains("本地") || s.contains("检测")) {
            String target = s;
            target = target.replace("检测到本地存在修改", "")
                           .replace("检测到本地修改", "")
                           .replace("检测到修改", "")
                           .replace("是否确认", "")
                           .replace("请确认", "")
                           .replace("？", "?")
                           .trim();
            if (target.startsWith("，") || target.startsWith(",")) target = target.substring(1).trim();
            if (!target.endsWith("?") && !target.endsWith("？")) target = target + "？";
            if (target.length() > 25) target = target.substring(0, 24) + "…";
            return new AuthPromptInfo("确认本地文件修改", target, "文件确认", "等待决策", btn0, btn1);
        }

        // 兜底：若是确认/审批流程触发，必须是安全审批！绝不能把未知授权误判为提问！
        String clean = s.length() > 30 ? s.substring(0, 29) + "…" : s;
        if (clean.isEmpty()) clean = "模型请求执行敏感操作，等待审批";
        String def = (defaultTitle != null && !defaultTitle.isEmpty()) ? defaultTitle : "⚠️ 安全确认";
        return new AuthPromptInfo(def, clean, "安全审批", "安全确认", btn0, btn1);
    }

    private void showAskNotification(String q, String[] opts, long epoch) {
        isAskWaiting = true;
        sCurrentAskText = q != null ? q : "";
        createConfirmChannel();
        AuthPromptInfo info = parseAuthPrompt(q, "💬 助手提问", opts);
        Intent openAppIntent = QuickChatSheetActivity.createLaunchIntent(ctx);
        PendingIntent contentPi = PendingIntent.getActivity(ctx, 39, openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        NotificationCompat.Builder nb = new NotificationCompat.Builder(ctx, CONFIRM_CHANNEL)
                .setSmallIcon(R.drawable.ic_whale_logo)
                .setContentTitle(info.title)
                .setContentText(info.detail)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(info.detail))
                .setContentIntent(contentPi)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOngoing(true)
                .setAutoCancel(false);

        PendingIntent pi0 = null;
        PendingIntent pi1 = null;
        if (opts.length > 0) {
            Intent intent0 = new Intent(ctx, ConfirmReceiver.class)
                    .setAction(ConfirmReceiver.ACTION_ASK_ANSWER)
                    .putExtra(ConfirmReceiver.EXTRA_EPOCH, epoch)
                    .putExtra(ConfirmReceiver.EXTRA_ANSWER, opts[0]);
            pi0 = PendingIntent.getBroadcast(ctx, 40, intent0,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            nb.addAction(0, info.primaryBtn, pi0);
        }
        if (opts.length > 1) {
            Intent intent1 = new Intent(ctx, ConfirmReceiver.class)
                    .setAction(ConfirmReceiver.ACTION_ASK_ANSWER)
                    .putExtra(ConfirmReceiver.EXTRA_EPOCH, epoch)
                    .putExtra(ConfirmReceiver.EXTRA_ANSWER, opts[1]);
            pi1 = PendingIntent.getBroadcast(ctx, 41, intent1,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            nb.addAction(0, info.secondaryBtn, pi1);
        }
        for (int i = 2; i < opts.length; i++) {
            String opt = opts[i];
            Intent intent = new Intent(ctx, ConfirmReceiver.class)
                    .setAction(ConfirmReceiver.ACTION_ASK_ANSWER)
                    .putExtra(ConfirmReceiver.EXTRA_EPOCH, epoch)
                    .putExtra(ConfirmReceiver.EXTRA_ANSWER, opt);
            PendingIntent pi = PendingIntent.getBroadcast(ctx, 40 + i, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            nb.addAction(0, opt, pi);
        }

        attachFocusCapsule(ctx, nb, "💬 助手提问", info.detail, "等待回答", "返回对话", "等待回答", contentPi, true);

        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(Constants.NOTIF_ASK_QUESTION);
                nm.notify(Constants.NOTIF_ASK_QUESTION, nb.build());
            }
        } catch (Throwable ignored) {}
    }

    private void cancelAskNotification() {
        try {
            isAskWaiting = false;
            sCurrentAskText = "";
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(Constants.NOTIF_ASK_QUESTION);
        } catch (Throwable ignored) {}
    }

    private void dismissAskDialog() {
        final androidx.appcompat.app.AlertDialog d = pendingAskDialog;
        if (d == null) return;
        pendingAskDialog = null;
        try {
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    if (d.isShowing()) d.dismiss();
                } catch (Throwable ignored) {}
            });
        } catch (Throwable ignored) {}
    }

    public void resolveAsk(String answer, long epoch) {
        if (epoch != askEpoch.get()) {
            android.util.Log.i("DSHA", "忽略过期的提问点击（epoch " + epoch + "）");
            return;
        }
        CountDownLatch l = pendingAskLatch;
        if (l == null || l.getCount() == 0) return;
        if (!askResolved.compareAndSet(false, true)) return;
        askAnswer = answer;
        l.countDown();
        dismissAskDialog();
        cancelAskNotification();
    }

    /** /app/export?path=/root/x.md&name=x.md ：把文件导出到 Download/DSHA（走 MediaStore，用户可直接在文件管理器看到） */
    private String appExport(String path) {
        try {
            String q = queryOf(path);
            String src = getParam(q, "path", "");
            if (src.isEmpty()) return "NO_PATH";
            String name = getParam(q, "name", "");
            java.io.File f = new java.io.File(src);
            if (!f.isFile()) {
                // 允许传 rootfs 内的 guest 路径（/root/... → 映射到 App 私有目录）
                try {
                    HarnessController hc = HarnessController.get(ctx);
                    java.io.File guess = new java.io.File(hc.getProot().getRootfsDir(),
                            src.startsWith("/") ? src.substring(1) : src);
                    if (guess.isFile()) f = guess;
                } catch (Throwable ignored) {
                }
            }
            if (!f.isFile()) return "NOT_FOUND: " + SensitiveData.redact(src);
            if (f.length() > 64L * 1024 * 1024) return "TOO_LARGE: " + f.length();
            if (name.isEmpty()) name = f.getName();
            if (name.contains("/") || name.contains("..")) return "BAD_NAME";
            String out = BackupManager.exportToDownloads(ctx, f, name);
            return out == null ? "ERROR: 导出失败（存储权限或空间不足）"
                    : "OK: " + SensitiveData.redact(out);
        } catch (Throwable e) {
            return "ERROR: " + safeError(e);
        }
    }

/** 从（仅含 query 的）查询串提取参数。调用方务必先截取 '?' 之后的内容。 */
    private static String getParam(String q, String key, String def) {
        return Query.param(q, key, def);
    }

    // 便捷包装：路径中取 query 部分
    private static String queryOf(String path) {
        return Query.of(path);
    }

    private boolean confirmEnabled() {
        return ctx.getSharedPreferences("deepseekharness", Context.MODE_PRIVATE)
                .getBoolean("confirm_shell", true);
    }

    /** 执行 Root 命令并获取返回结果（合并标准输出与错误，30秒超时保护） */
    public static String execRootCommand(String cmd) {
        if (cmd == null || cmd.trim().isEmpty()) return "[NO_CMD]";
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            java.io.InputStream in = p.getInputStream();
            byte[] buf = new byte[4096];
            boolean finished = p.waitFor(30, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return "[TIMEOUT: 宿主命令执行超过 30 秒]";
            }
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
                if (bos.size() > 256 * 1024) break;
            }
            String out = bos.toString("UTF-8").trim();
            int exitCode = p.exitValue();
            if (exitCode != 0 && out.isEmpty()) {
                return "[EXIT_CODE: " + exitCode + "]";
            }
            return out;
        } catch (Throwable e) {
            return "EXEC_ERROR: " + safeError(e);
        }
    }

    /** Resolve the current switch/lease at submission AND again when leaving the queue.
     *  The queue separately applies conversation grants, and always checks hard blocks first. */
    private boolean needsCommandConfirmation(CommandApprovalQueue.Request request) {
        if (!confirmEnabled()) {
            // 总开关「危险命令拦截」关闭时，危险命令、代执行/弱拦截、按需挂载均免弹窗放行。
            return false;
        }
        if (request.category == CommandApprovalQueue.Category.STORAGE_MOUNT) {
            // 共享存储挂载审批独立于 10 分钟危险命令租约。
            return true;
        }
        if (request.category == CommandApprovalQueue.Category.HOST_EXEC) {
            // 宿主操作独立于 10 分钟危险命令租约，仅支持本次/本对话/完整授权。
            return true;
        }
        return request.force || ((request.guarded || DangerShellGuard.isDangerous(request.command))
                && !isLeaseActive());
    }

    private static CommandApprovalSource commandSource(String query) {
        return new CommandApprovalSource(getParam(query, "root_session_id", ""),
                getParam(query, "session_id", ""),
                getParam(query, "conversation_title", ""), getParam(query, "agent_title", ""));
    }

    /** Authenticated, side-effect-free polling. Only submit creates a request;
     *  cancellation/status require the same immutable owner as submission. */
    private String commandApprovalProtocol(String endpoint, String path) {
        String query = queryOf(path);
        String id = getParam(query, "request_id", "");
        CommandApprovalSource source = commandSource(query);
        CommandApprovalQueue.Category category = CommandApprovalQueue.Category.parse(
                getParam(query, "category", ""));
        if (category == null) return approvalErrorJson("INVALID_REQUEST");
        String rootId = source.getRootSessionId();
        String sessionId = source.getSessionId();
        CommandApprovalQueue.Snapshot snapshot;
        if (endpoint.equals("/confirm/submit")) {
            String mode = getParam(query, "force", "0");
            if (!mode.equals("0") && !mode.equals("1") && !mode.equals("2")) {
                return approvalErrorJson("INVALID_REQUEST");
            }
            if (category.isPrivileged() && !"1".equals(getParam(query, "execution_protocol", ""))) {
                return approvalErrorJson("UPGRADE_REQUIRED");
            }
            String launch = null;
            if (category.isPrivileged() || !rootId.isEmpty() || !sessionId.isEmpty()) {
                if (!source.hasConversation()) return approvalErrorJson("INVALID_REQUEST");
                launch = currentLaunch();
                if (!validOrigin(query, launch)) return approvalErrorJson("ORIGIN_MISMATCH");
            }
            String payload = getParam(query, "host_payload", "");
            String command = getParam(query, "cmd", "");
            if (category == CommandApprovalQueue.Category.HOST_EXEC) {
                boolean structured = Query.raw(query, "host_payload") != null;
                if (launch == null || launch.startsWith("restricted:") != structured) return approvalErrorJson("FORBIDDEN");
                if (structured) {
                    try {
                        HostAction action = HostDiagnostics.decode(payload);
                        command = action.display();
                    } catch (IllegalArgumentException unsupported) {
                        return approvalErrorJson("UNSUPPORTED_ACTION");
                    }
                } else if (!command.matches("(?s)(nsenter|am|pm|cmd|input|screencap|dumpsys|getprop|logcat|settings)( .*)?")) {
                    return approvalErrorJson("UNSUPPORTED_ACTION");
                }
            } else if (Query.raw(query, "host_payload") != null) {
                return approvalErrorJson("INVALID_REQUEST");
            } else if (category == CommandApprovalQueue.Category.STORAGE_MOUNT) {
                command = "挂载完整手机共享存储 /mnt/手机存储（整个容器临时可见，10 分钟）"
                        + (command.isEmpty() ? "" : "\n申请原因：" + safeDisplay(command));
            }
            snapshot = commandApprovals.submit(new CommandApprovalQueue.Request(id,
                    command, source, mode.equals("1"), mode.equals("2"), category, payload));
        } else if (endpoint.equals("/confirm/cancel")) {
            snapshot = commandApprovals.cancel(id, rootId, sessionId, category);
        } else {
            snapshot = commandApprovals.status(id, rootId, sessionId, category);
        }
        requestApprovalPump();
        String execution = category.isPrivileged() && snapshot.request != null
                ? commandApprovals.executionState(id, rootId, sessionId, category) : "UNKNOWN";
        return approvalSnapshotJson(snapshot, execution);
    }

    private static String approvalErrorJson(String result) {
        return "{\"protocol\":2,\"result\":\"" + jsonEscape(result) + "\"}";
    }

    private static String approvalWireResult(CommandApprovalQueue.State state) {
        if (state == CommandApprovalQueue.State.ALLOWED) return "YES";
        if (state == CommandApprovalQueue.State.DENIED) return "NO";
        return state.name();
    }

    private static String approvalSnapshotJson(CommandApprovalQueue.Snapshot snapshot, String execution) {
        String id = snapshot.request == null ? "" : snapshot.request.id;
        String category = snapshot.request == null ? "" : snapshot.request.category.name().toLowerCase(java.util.Locale.ROOT);
        return "{\"protocol\":2,\"result\":\"" + approvalWireResult(snapshot.state)
                + "\",\"state\":\"" + snapshot.state.name()
                + "\",\"request_id\":\"" + jsonEscape(id)
                + "\",\"category\":\"" + category + "\",\"execution_protocol\":1,\"execution_state\":\"" + execution
                + "\",\"queue_position\":" + snapshot.queuePosition + "}";
    }

    private static void writeBridgeResponse(Socket client, String body) throws IOException {
        byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String header = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\nConnection: close\r\n\r\n";
        client.getOutputStream().write(header.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        client.getOutputStream().write(bytes);
        client.getOutputStream().flush();
    }

    private void runOnApprovalUi(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) action.run();
        else mainHandler.post(action);
    }

    private void requestApprovalPump() {
        if (!running) return;
        mainHandler.removeCallbacks(approvalPump);
        mainHandler.post(approvalPump);
    }

    /** One UI owner for both native command approvals and existing core permissions. */
    private void pumpApprovals() {
        try {
            synchronized (approvalState) {
                if (!running || instance != this) return;
                commandApprovals.tick();
                if (coreDecisionWriting) return;
                if (activeApproval != null) {
                    CommandApprovalQueue.Request previous = activeApproval.request;
                    CommandApprovalQueue.Snapshot current = commandApprovals.status(previous.id,
                            previous.source.getRootSessionId(), previous.source.getSessionId());
                    if (!current.isTerminal()) return;
                    clearActiveApprovalUi();
                }
                CommandApprovalQueue.Request next = commandApprovals.next();
                if (next == null) return;
                long epoch = approvalRequests.begin();
                CoreApproval core = coreApprovals.get(next.id);
                activeApproval = new ActiveApproval(next, epoch, core != null);
                isApprovalWaiting = true;
                sCurrentApprovalEpoch = epoch;
                if (core != null) {
                    showApprovalWaitingNotification(core.title, core.reason, epoch);
                } else {
                    boolean shown = DangerConfirmOverlay.show(ctx, safeDisplay(next.command), next.source,
                            epoch, CONFIRM_TIMEOUT_S, next.category,
                            activeApproval.touchGuard,
                            this::resolveConfirm);
                    if (!shown) {
                        showConfirmNotification(next, epoch);
                        activeApproval.touchGuard.presented();
                        if (!notificationsEnabled()) {
                            android.util.Log.w("DSHA", "确认浮层和通知均不可用，当前请求将在确认时限后过期");
                        }
                    }
                }
            }
        } catch (Throwable failure) {
            android.util.Log.w("DSHA", "审批界面异常: " + safeError(failure));
            synchronized (approvalState) {
                if (activeApproval != null) {
                    CommandApprovalQueue.Request request = activeApproval.request;
                    commandApprovals.cancel(request.id, request.source.getRootSessionId(), request.source.getSessionId());
                    clearActiveApprovalUi();
                }
            }
        } finally {
            if (running) {
                mainHandler.removeCallbacks(approvalPump);
                mainHandler.postDelayed(approvalPump, 500L);
            }
        }
    }

    /** Main-thread, request-scoped cleanup. Native decisions never dismiss or approve Web permissions. */
    private void clearActiveApprovalUi() {
        ActiveApproval previous = activeApproval;
        activeApproval = null;
        if (previous == null) return;
        approvalRequests.expire(previous.epoch);
        coreApprovals.remove(previous.request.id);
        if (coreApprovalId.equals(previous.request.id)) coreApprovalId = "";
        DangerConfirmOverlay.dismiss(previous.epoch);
        if (instance != null && instance != this) return;
        dismissConfirmDialog();
        cancelConfirmNotification();
        OverlayController.dismissConfirm(ctx);
    }

    private boolean notificationsEnabled() {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            // framework API 24+，比运行时权限检查更准（用户在设置里关掉通知也算）
            return nm == null || androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled();
        } catch (Throwable e) {
            return true; // 判断不了就别妄下结论
        }
    }

    /** Explicit cancellation of the legacy core-permission surface only.
     *  A core cancel must not hide an unrelated command at the queue head. */
    public void dismissAllApprovalUi() {
        cancelCoreApproval();
    }

    /** Four native decisions, bound to the visible request's immutable source and generation. */
    public boolean resolveConfirm(ShellDecision decision, long epoch) {
        synchronized (approvalState) {
            ActiveApproval visible = activeApproval;
            if (decision == null || visible == null || visible.epoch != epoch || coreDecisionWriting) return false;
            // Enforce the same delay for every native allow entry point, not just the card buttons.
            // Do not claim the request when a premature click is ignored; DENY remains immediate.
            if (!visible.core && decision != ShellDecision.DENY && !visible.touchGuard.canApprove()) return false;
            if (visible.core
                    && decision != ShellDecision.ALLOW_ONCE && decision != ShellDecision.DENY) return false;
            if (decision == ShellDecision.ALLOW_CONVERSATION && !visible.request.source.hasConversation()) return false;
            if (decision == ShellDecision.ALLOW_CONVERSATION_FULL
                    && (!visible.request.source.hasConversation() || !visible.request.category.isPrivileged())) return false;
            if (decision == ShellDecision.ALLOW_10MIN && !visible.request.category.allowsGlobalLease()) return false;
            CommandApprovalQueue.Snapshot before = commandApprovals.status(visible.request.id,
                    visible.request.source.getRootSessionId(), visible.request.source.getSessionId());
            if (before.state != CommandApprovalQueue.State.SHOWING || !approvalRequests.claim(epoch)) {
                requestApprovalPump();
                return false;
            }
            CommandApprovalQueue.Decision choice;
            if (decision == ShellDecision.ALLOW_ONCE) choice = CommandApprovalQueue.Decision.ALLOW_ONCE;
            else if (decision == ShellDecision.ALLOW_CONVERSATION) choice = CommandApprovalQueue.Decision.ALLOW_CONVERSATION;
            else if (decision == ShellDecision.ALLOW_CONVERSATION_FULL) choice = CommandApprovalQueue.Decision.ALLOW_CONVERSATION_FULL;
            else if (decision == ShellDecision.ALLOW_10MIN) choice = CommandApprovalQueue.Decision.ALLOW_GLOBAL;
            else choice = CommandApprovalQueue.Decision.DENY;
            CommandApprovalQueue.Snapshot outcome = commandApprovals.decide(visible.request.id, choice);
            if (visible.core) {
                // Only the core permission adapter writes its global decision file. Native
                // command approvals are returned exclusively through their own request ID.
                coreDecisionWriting = true;
                String value = outcome.state == CommandApprovalQueue.State.ALLOWED ? "allowed-once" : "rejected";
                ConfirmReceiver.writeApprovalDecision(value, approvalRequests, epoch, () -> {
                    synchronized (approvalState) {
                        coreDecisionWriting = false;
                    }
                    requestApprovalPump();
                });
            }
            requestApprovalPump();
            return true;
        }
    }

    /** 兼容原有 boolean 回调 */
    public boolean resolveConfirm(boolean allow, long epoch) {
        return resolveConfirm(allow ? ShellDecision.ALLOW_ONCE : ShellDecision.DENY, epoch);
    }

    /** Legacy drawer banners also display command notifications. Only core
     *  permission banners may mirror a decision into the Web permission UI. */
    public boolean isCoreApproval(long epoch) {
        synchronized (approvalState) {
            return activeApproval != null && activeApproval.epoch == epoch && activeApproval.core;
        }
    }

    /** 关掉挂起的弹窗：setCancelable(false) 让它自己关不掉，确认完成后必须主动 dismiss，
     *  否则它会滞留在屏幕上，用户后来点它就把授权打到下一个请求上了。
     *  先把引用摘到局部变量再置 null，这样即使下一个请求已设好新弹窗也不会误关它。 */
    private void dismissConfirmDialog() {
        final androidx.appcompat.app.AlertDialog d = pendingDialog;
        if (d == null) return;
        pendingDialog = null;
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                try {
                    if (d.isShowing()) d.dismiss();
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static volatile android.graphics.Bitmap sCachedWhaleBmp = null;
    private static volatile android.graphics.drawable.Icon sCachedWhaleIcon = null;
    private static final java.util.Map<String, android.graphics.Bitmap> sCachedBrandBmps = new java.util.HashMap<>();
    private static final java.util.Map<String, android.graphics.drawable.Icon> sCachedBrandIcons = new java.util.HashMap<>();
    private static final java.util.Map<String, android.graphics.drawable.Icon> sCachedBrandIslandIcons = new java.util.HashMap<>();
    private static volatile android.graphics.drawable.Icon sCachedCheckIcon = null;
    private static volatile android.graphics.drawable.Icon sCachedCloseIcon = null;
    private static volatile long sLastRunningNotifTime = 0L;

    private static int modelIconRes(ModelBrand brand) {
        if (brand == null) return R.drawable.ic_whale_logo;
        return switch (brand.id) {
            case "deepseek" -> R.drawable.ic_model_deepseek;
            case "gemini"   -> R.drawable.ic_model_gemini;
            case "claude"   -> R.drawable.ic_model_claude;
            case "gpt"      -> R.drawable.ic_model_gpt;
            case "grok"     -> R.drawable.ic_model_grok;
            case "qwen"     -> R.drawable.ic_model_qwen;
            case "kimi"     -> R.drawable.ic_model_kimi;
            case "glm"      -> R.drawable.ic_model_glm;
            case "mimo"     -> R.drawable.ic_model_mimo;
            case "hunyuan"  -> R.drawable.ic_model_hunyuan;
            case "meta"     -> R.drawable.ic_model_meta;
            case "minimax"  -> R.drawable.ic_model_minimax;
            default         -> R.drawable.ic_whale_logo;
        };
    }

    private static synchronized android.graphics.Bitmap getBrandBitmap(Context ctx, ModelBrand brand) {
        ensureCachedIcons(ctx);
        ModelBrand active = (brand != null) ? brand : ModelBrand.DEFAULT;
        if (ModelBrand.DEFAULT.id.equals(active.id)) return sCachedWhaleBmp;
        if (sCachedBrandBmps.containsKey(active.id)) return sCachedBrandBmps.get(active.id);
        try {
            android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeResource(ctx.getResources(), modelIconRes(active));
            if (bmp != null) {
                sCachedBrandBmps.put(active.id, bmp);
                if (Build.VERSION.SDK_INT >= 23) {
                    sCachedBrandIcons.put(active.id, android.graphics.drawable.Icon.createWithBitmap(bmp));
                }
                return bmp;
            }
        } catch (Throwable ignored) {}
        return sCachedWhaleBmp;
    }

    private static synchronized android.graphics.drawable.Icon getBrandIcon(Context ctx, ModelBrand brand) {
        getBrandBitmap(ctx, brand);
        ModelBrand active = (brand != null) ? brand : ModelBrand.DEFAULT;
        if (Build.VERSION.SDK_INT >= 23) {
            android.graphics.drawable.Icon ic = sCachedBrandIcons.get(active.id);
            if (ic != null) return ic;
            if (sCachedWhaleIcon != null) return sCachedWhaleIcon;
        }
        return Build.VERSION.SDK_INT >= 23 ? android.graphics.drawable.Icon.createWithResource(ctx, R.drawable.ic_whale_logo) : null;
    }

    /** 大岛左侧图标视觉尺寸归一化比例（仅用于 imageTextInfoLeft，不影响小岛、AOD 和展开卡片）。 */
    private static float islandIconScale(ModelBrand brand) {
        if (brand == null) return 0.96f;
        return switch (brand.id) {
            case "gemini"   -> 0.91f; // 原图 92%×92% → 约 83%×83%
            case "claude"   -> 0.92f; // 原图 91%×91% → 约 83%×83%
            case "qwen"     -> 0.94f; // 原图 89%×89% → 约 83%×83%
            case "gpt"      -> 0.95f; // 原图 88%×87% → 约 83%×83%
            case "grok"     -> 0.94f; // 原图 90%×86% → 约 84%×81%
            case "kimi"     -> 0.96f; // 原图 86%×83% → 约 83%×80%
            case "glm"      -> 1.00f; // 原图 90%×75% → 约 90%×75%
            case "deepseek" -> 1.00f; // 原图 92%×68% → 约 92%×68%
            case "hunyuan"  -> 0.92f; // 原图 91%×91% → 约 83%×83%
            case "minimax"  -> 0.98f; // 原图 92%×77% → 约 90%×75%
            case "meta"     -> 1.00f; // 原图 92%×61% → 约 92%×61%
            case "mimo"     -> 0.92f; // 原图 91%×91% → 约 83%×83%
            default         -> 0.96f; // 原版鲸鱼 97%×73% → 约 93%×70%
        };
    }

    private static android.graphics.drawable.Icon createPaddedIslandIcon(android.graphics.Bitmap src, float scale) {
        if (Build.VERSION.SDK_INT < 23 || src == null) return null;
        try {
            int w = src.getWidth();
            int h = src.getHeight();
            if (w <= 0 || h <= 0) return null;
            float s = Math.max(0.4f, Math.min(1.0f, scale));
            android.graphics.Bitmap out = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas = new android.graphics.Canvas(out);
            float dw = w * s;
            float dh = h * s;
            float left = (w - dw) / 2f;
            float top = (h - dh) / 2f;
            android.graphics.RectF dst = new android.graphics.RectF(left, top, left + dw, top + dh);
            android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.FILTER_BITMAP_FLAG);
            canvas.drawBitmap(src, null, dst, paint);
            return android.graphics.drawable.Icon.createWithBitmap(out);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static synchronized android.graphics.drawable.Icon getBrandIslandIcon(Context ctx, ModelBrand brand) {
        android.graphics.Bitmap src = getBrandBitmap(ctx, brand);
        ModelBrand active = (brand != null) ? brand : ModelBrand.DEFAULT;
        if (Build.VERSION.SDK_INT >= 23) {
            android.graphics.drawable.Icon cached = sCachedBrandIslandIcons.get(active.id);
            if (cached != null) return cached;
            android.graphics.drawable.Icon padded = createPaddedIslandIcon(src, islandIconScale(active));
            if (padded != null) {
                sCachedBrandIslandIcons.put(active.id, padded);
                return padded;
            }
        }
        return getBrandIcon(ctx, active);
    }

    private static android.graphics.drawable.Icon createRoundedBackgroundIcon(Context context, int drawableResId, int iconColor, int backgroundColor, float paddingFactor) {
        if (Build.VERSION.SDK_INT < 23 || context == null) return null;
        try {
            int size = 128;
            android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
            android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            paint.setColor(backgroundColor);
            paint.setStyle(android.graphics.Paint.Style.FILL);
            canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint);

            android.graphics.drawable.Drawable drawable = androidx.core.content.ContextCompat.getDrawable(context, drawableResId);
            if (drawable != null) {
                drawable = drawable.mutate();
                int pad = (int) (size * paddingFactor);
                drawable.setBounds(pad, pad, size - pad, size - pad);
                drawable.setColorFilter(new android.graphics.PorterDuffColorFilter(iconColor, android.graphics.PorterDuff.Mode.SRC_IN));
                drawable.draw(canvas);
            }
            return android.graphics.drawable.Icon.createWithBitmap(bitmap);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static synchronized void ensureCachedIcons(Context ctx) {
        if (ctx == null) return;
        if (sCachedWhaleBmp == null) {
            try {
                sCachedWhaleBmp = android.graphics.BitmapFactory.decodeResource(ctx.getResources(), R.drawable.ic_whale_logo);
                if (sCachedWhaleBmp != null && Build.VERSION.SDK_INT >= 23) {
                    sCachedWhaleIcon = android.graphics.drawable.Icon.createWithBitmap(sCachedWhaleBmp);
                }
            } catch (Throwable ignored) {}
        }
        if (sCachedCheckIcon == null && Build.VERSION.SDK_INT >= 23) {
            sCachedCheckIcon = createRoundedBackgroundIcon(ctx, R.drawable.ic_check_white, 0xFFFFFFFF, 0xFF34C759, 0.15f);
            sCachedCloseIcon = createRoundedBackgroundIcon(ctx, R.drawable.ic_close_white, 0xFFFFFFFF, 0xFFFF3B30, 0.15f);
        }
    }

    public static void attachFocusCapsule(Context ctx, NotificationCompat.Builder b, String title, String detail, String statusLabel, String actionTitle, String capsuleText, PendingIntent primaryActionPi, boolean enableFloat) {
        attachFocusCapsule(ctx, b, title, detail, statusLabel, actionTitle, capsuleText, primaryActionPi, null, null, enableFloat, enableFloat, ModelBrand.DEFAULT);
    }

    public static void attachFocusCapsule(Context ctx, NotificationCompat.Builder b, String title, String detail, String statusLabel, String actionTitle, String capsuleText, PendingIntent primaryActionPi, boolean enableFloat, ModelBrand brand) {
        attachFocusCapsule(ctx, b, title, detail, statusLabel, actionTitle, capsuleText, primaryActionPi, null, null, enableFloat, enableFloat, brand);
    }

    public static void attachFocusCapsule(Context ctx, NotificationCompat.Builder b, String title, String detail, String statusLabel, String actionTitle, String capsuleText, PendingIntent primaryActionPi, String secondaryActionTitle, PendingIntent secondaryActionPi, boolean enableFloat) {
        attachFocusCapsule(ctx, b, title, detail, statusLabel, actionTitle, capsuleText, primaryActionPi, secondaryActionTitle, secondaryActionPi, enableFloat, enableFloat, ModelBrand.DEFAULT);
    }

    public static void attachFocusCapsule(Context ctx, NotificationCompat.Builder b, String title, String detail, String statusLabel, String actionTitle, String capsuleText, PendingIntent primaryActionPi, String secondaryActionTitle, PendingIntent secondaryActionPi, boolean enableFloat, boolean islandFirstFloat) {
        attachFocusCapsule(ctx, b, title, detail, statusLabel, actionTitle, capsuleText, primaryActionPi, secondaryActionTitle, secondaryActionPi, enableFloat, islandFirstFloat, ModelBrand.DEFAULT);
    }

    public static void attachFocusCapsule(Context ctx, NotificationCompat.Builder b, String title, String detail, String statusLabel, String actionTitle, String capsuleText, PendingIntent primaryActionPi, String secondaryActionTitle, PendingIntent secondaryActionPi, boolean enableFloat, boolean islandFirstFloat, ModelBrand brand) {
        ModelBrand activeBrand = (brand != null) ? brand : ModelBrand.DEFAULT;
        b.setSubText(activeBrand.label);
        b.setOnlyAlertOnce(true);
        b.setShowWhen(false);
        b.setVisibility(NotificationCompat.VISIBILITY_PUBLIC);
        b.setCategory(NotificationCompat.CATEGORY_STATUS);

        com.deepseekharness.app.core.ConfigStore cfg = new com.deepseekharness.app.core.ConfigStore(ctx);
        String notifStyle = cfg.getNotificationStyle();

        // 样式 1：经典普通通知（默认开启）—— 坚决不注入任何 AOSP 胶囊或 HyperOS 焦点协议，保持纯正 Android 通知
        if (Constants.NOTIF_STYLE_NORMAL.equals(notifStyle)) {
            b.setPriority(NotificationCompat.PRIORITY_DEFAULT);
            return;
        }

        b.setPriority(enableFloat ? NotificationCompat.PRIORITY_HIGH : NotificationCompat.PRIORITY_DEFAULT);
        android.graphics.Bitmap brandBmp = getBrandBitmap(ctx, activeBrand);
        boolean hasDualActions = (secondaryActionPi != null && secondaryActionTitle != null && !secondaryActionTitle.isEmpty());

        if (!hasDualActions && brandBmp != null) {
            try { b.setLargeIcon(brandBmp); } catch (Throwable ignored) {}
        }

        android.os.Bundle extras = b.getExtras();

        // 样式 2：Google AOSP 16 (API 36) 原生实时活动标准 (Live Updates / Promoted Ongoing)
        if (Constants.NOTIF_STYLE_AOSP.equals(notifStyle)) {
            if (extras != null) {
                extras.putBoolean("android.requestPromotedOngoing", true);
                extras.putString("android.shortCriticalText", capsuleText != null ? capsuleText : "正在执行");
            }
            try {
                java.lang.reflect.Method m = b.getClass().getMethod("setRequestPromotedOngoing", boolean.class);
                m.invoke(b, true);
            } catch (Throwable ignored) {}
            return; // AOSP 样式到此即可，不继续注入小米 HyperOS 协议
        }

        // 样式 3：小米澎湃 OS (HyperOS / HyperIsland 灵动岛) 焦点通知标准协议
        try {
            org.json.JSONObject paramV2 = new org.json.JSONObject();
            paramV2.put("protocol", 1);
            paramV2.put("business", "schedule_reminder");
            paramV2.put("enableFloat", enableFloat);
            paramV2.put("islandFirstFloat", islandFirstFloat);
            paramV2.put("ticker", activeBrand.label + " " + (capsuleText != null ? capsuleText : "正在执行"));
            paramV2.put("aodTitle", title != null ? title : "DSHA");
            paramV2.put("aodPic", "miui.focus.pic_big_island");

            String statusColor = TaskCapsule.color(capsuleText);
            boolean statusHighlight = ModelBrand.isStatusHighlight(capsuleText);
            String highlightColor = ModelBrand.islandHighlightColor(activeBrand, capsuleText);

            org.json.JSONObject island = new org.json.JSONObject();
            island.put("islandProperty", 1);
            island.put("islandPriority", 2);
            island.put("highlightColor", highlightColor);

            org.json.JSONObject bigIslandArea = new org.json.JSONObject();
            org.json.JSONObject leftImgText = new org.json.JSONObject();
            leftImgText.put("type", 1);
            if (brandBmp != null) {
                org.json.JSONObject leftPicInfo = new org.json.JSONObject();
                leftPicInfo.put("type", 1);
                leftPicInfo.put("pic", "miui.focus.pic_island_left");
                leftImgText.put("picInfo", leftPicInfo);
            }

            org.json.JSONObject leftTextInfo = new org.json.JSONObject();
            leftTextInfo.put("title", activeBrand.label);
            leftTextInfo.put("showHighlightColor", !statusHighlight);
            leftImgText.put("textInfo", leftTextInfo);
            bigIslandArea.put("imageTextInfoLeft", leftImgText);

            org.json.JSONObject imageTextInfoRight = new org.json.JSONObject();
            imageTextInfoRight.put("type", 2);
            org.json.JSONObject rightTextInfo = new org.json.JSONObject();
            rightTextInfo.put("title", ModelBrand.islandRightText(activeBrand, capsuleText));
            rightTextInfo.put("showHighlightColor", statusHighlight);
            imageTextInfoRight.put("textInfo", rightTextInfo);

            bigIslandArea.put("imageTextInfoRight", imageTextInfoRight);
            bigIslandArea.put("textInfo", rightTextInfo);
            bigIslandArea.put("islandTimeout", 900);

            island.put("bigIslandArea", bigIslandArea);
            if (brandBmp != null) {
                org.json.JSONObject smallIsland = new org.json.JSONObject();
                org.json.JSONObject smallPicInfo = new org.json.JSONObject();
                smallPicInfo.put("type", 1);
                smallPicInfo.put("pic", "miui.focus.pic_small_island");
                smallIsland.put("picInfo", smallPicInfo);
                island.put("smallIslandArea", smallIsland);
            }

            paramV2.put("param_island", island);

            org.json.JSONObject baseInfo = new org.json.JSONObject();
            baseInfo.put("type", 2);
            baseInfo.put("title", title != null ? title : "DSHA");

            if (hasDualActions) {
                baseInfo.put("content", detail != null ? detail : "");
                paramV2.put("baseInfo", baseInfo);

                org.json.JSONArray actionsArr = new org.json.JSONArray();
                if (primaryActionPi != null && actionTitle != null && !actionTitle.isEmpty()) {
                    org.json.JSONObject a1 = new org.json.JSONObject();
                    a1.put("type", 1);
                    a1.put("action", "miui.focus.action_1");
                    a1.put("actionTitle", actionTitle);
                    a1.put("actionIcon", "miui.focus.pic_check");
                    a1.put("actionIconDark", "miui.focus.pic_check");
                    a1.put("actionBgColor", "#34C759");
                    a1.put("actionBgColorDark", "#34C759");
                    a1.put("actionIntentType", 2);
                    actionsArr.put(a1);
                }
                org.json.JSONObject a2 = new org.json.JSONObject();
                a2.put("type", 1);
                a2.put("action", "miui.focus.action_2");
                a2.put("actionTitle", secondaryActionTitle);
                a2.put("actionIcon", "miui.focus.pic_close");
                a2.put("actionIconDark", "miui.focus.pic_close");
                a2.put("actionBgColor", "#FF3B30");
                a2.put("actionBgColorDark", "#FF3B30");
                a2.put("actionIntentType", 2);
                actionsArr.put(a2);

                paramV2.put("actions", actionsArr);
            } else {
                paramV2.put("baseInfo", baseInfo);

                org.json.JSONObject hintInfo = new org.json.JSONObject();
                hintInfo.put("title", detail != null ? detail : "");
                hintInfo.put("content", statusLabel != null ? statusLabel : "实时状态");
                hintInfo.put("type", 2);
                hintInfo.put("colorContent", statusColor);
                hintInfo.put("colorContentDark", statusColor);

                if (primaryActionPi != null && actionTitle != null && !actionTitle.isEmpty()) {
                    org.json.JSONObject actionInfo = new org.json.JSONObject();
                    actionInfo.put("action", "miui.focus.action_1");
                    actionInfo.put("actionIcon", "miui.focus.pic_action");
                    actionInfo.put("actionIconDark", "miui.focus.pic_action");
                    actionInfo.put("actionIntentType", 2);
                    hintInfo.put("actionInfo", actionInfo);
                }
                paramV2.put("hintInfo", hintInfo);

                if (brandBmp != null) {
                    org.json.JSONObject picInfo = new org.json.JSONObject();
                    picInfo.put("type", 1);
                    picInfo.put("pic", "miui.focus.icon_feature");
                    picInfo.put("picDark", "miui.focus.icon_feature");
                    paramV2.put("picInfo", picInfo);
                }
            }

            org.json.JSONObject root = new org.json.JSONObject();
            root.put("param_v2", paramV2);

            if (extras != null) {
                extras.putString("miui.focus.param", root.toString());
                extras.putBoolean("enableFloat", enableFloat);
                extras.putBoolean("islandFirstFloat", islandFirstFloat);

                if (Build.VERSION.SDK_INT >= 23) {
                    android.os.Bundle pics = new android.os.Bundle();
                    android.graphics.drawable.Icon brandIcon = getBrandIcon(ctx, activeBrand);
                    android.graphics.drawable.Icon brandIslandIcon = getBrandIslandIcon(ctx, activeBrand);
                    android.graphics.drawable.Icon alarmIcon = android.graphics.drawable.Icon.createWithResource(ctx, R.drawable.ic_alarm_white);
                    android.graphics.drawable.Icon checkIcon = (sCachedCheckIcon != null) ? sCachedCheckIcon : android.graphics.drawable.Icon.createWithResource(ctx, R.drawable.ic_check_white);
                    android.graphics.drawable.Icon closeIcon = (sCachedCloseIcon != null) ? sCachedCloseIcon : android.graphics.drawable.Icon.createWithResource(ctx, R.drawable.ic_close_white);

                    pics.putParcelable("miui.focus.pic_island_left", brandIslandIcon);
                    pics.putParcelable("miui.focus.pic_big_island", brandIcon);
                    pics.putParcelable("miui.focus.pic_small_island", brandIcon);
                    pics.putParcelable("miui.focus.icon_feature", brandIcon);
                    pics.putParcelable("miui.focus.pic_action", alarmIcon);
                    pics.putParcelable("miui.focus.pic_check", checkIcon);
                    pics.putParcelable("miui.focus.pic_close", closeIcon);
                    extras.putBundle("miui.focus.pics", pics);

                    if (primaryActionPi != null) {
                        android.os.Bundle actionBundle = new android.os.Bundle();
                        android.app.Notification.Action a1 = new android.app.Notification.Action.Builder(
                                hasDualActions ? checkIcon : alarmIcon, actionTitle, primaryActionPi).build();
                        actionBundle.putParcelable("miui.focus.action_1", a1);

                        if (hasDualActions) {
                            android.app.Notification.Action a2 = new android.app.Notification.Action.Builder(
                                    closeIcon, secondaryActionTitle, secondaryActionPi).build();
                            actionBundle.putParcelable("miui.focus.action_2", a2);
                        }
                        extras.putBundle("miui.focus.actions", actionBundle);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private String appTaskRunning(String path) {
        try {
            String q = queryOf(path);
            String title = getParam(q, "title", "正在执行");
            String text = getParam(q, "text", "智能体正在执行自动化任务...");
            ModelBrand brand = ModelBrand.resolve(getParam(q, "provider", ""), getParam(q, "model", ""));
            isTaskActive = true;
            HarnessService.onTaskStateChanged(ctx, true);
            showRunningNotification(title, text, brand);
            return "OK";
        } catch (Throwable e) {
            return "ERROR: " + safeError(e);
        }
    }

    private String appTaskCancel(String path) {
        try {
            String query = queryOf(path);
            String rootId = getParam(query, "root_session_id", "");
            String sessionId = getParam(query, "session_id", "");
            // Older task-status notifications have no owner; never cancel unrelated
            // command requests merely because one conversation stopped reporting.
            if (!rootId.isEmpty() || !sessionId.isEmpty()) {
                commandApprovals.cancelOwner(rootId, sessionId);
                requestApprovalPump();
            }
            cancelRunningNotification();
            return "OK";
        } catch (Throwable e) {
            return "ERROR: " + safeError(e);
        }
    }

    private static String compactActionDetail(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "正在分析执行任务";
        String s = raw.trim();
        if (s.startsWith("智能体正在分析") || s.startsWith("智能体正在执行") || s.startsWith("正在分析并执行")) {
            return "正在分析执行任务";
        }
        String[] prefixes = new String[]{
            "⚙ 正在运行命令: ", "正在运行命令: ", "⚙ 正在运行命令 ", "正在运行命令 ",
            "⚙ 正在执行命令: ", "正在执行命令: ", "⚙ 正在执行命令 ", "正在执行命令 ",
            "⚙ 正在使用工具 ", "正在使用工具 ", "⚙ 正在使用 ", "正在使用 ",
            "⚙ 正在修改文件: ", "正在修改文件: ",
            "⚙ 正在读取文件: ", "正在读取文件: ",
            "⚙ 正在搜索文件: ", "正在搜索文件: ", "⚙ 正在搜索: ", "正在搜索: ",
            "⚙ 正在浏览网页: ", "正在浏览网页: ", "⚙ 正在浏览: ", "正在浏览: ",
            "⚙ 正在联网查资料: ", "正在联网查资料: ",
            "⚙ 正在分析画面: ", "正在分析画面: ", "⚙ 正在看图: ", "正在看图: ",
            "⚙ 正在规划任务清单: ", "正在规划任务清单: ", "⚙ 正在整理任务清单: ", "正在整理任务清单: ",
            "⚙ 正在处理子任务: ", "正在处理子任务: ", "⚙ 正在调度子任务: ", "正在调度子任务: ", "⚙ 正在派子任务: ", "正在派子任务: ",
            "⚙ 正在创建团队: ", "正在创建团队: ",
            "⚙ 正在团队协作: ", "正在团队协作: ",
            "⚙ 正在团队任务: ", "正在团队任务: ",
            "⚙ 正在管理目标: ", "正在管理目标: ",
            "⚙ 正在管理日程: ", "正在管理日程: ",
            "⚙ 正在切换工作区: ", "正在切换工作区: ", "⚙ 正在切换目录: ", "正在切换目录: ",
            "⚙ 正在管理作业: ", "正在管理作业: ",
            "⚙ 正在交付文件: ", "正在交付文件: ",
            "⚙ 正在人工审阅: ", "正在人工审阅: ",
            "⚙ 正在侧栏打开: ", "正在侧栏打开: ",
            "⚙ 正在执行屏幕操作: ", "正在执行屏幕操作: ",
            "⚙ 正在调用手机功能: ", "正在调用手机功能: ", "⚙ 正在调用手机系统功能: ", "正在调用手机系统功能: ",
            "⚙ 正在加载技能: ", "正在加载技能: "
        };
        for (String p : prefixes) {
            if (s.startsWith(p)) {
                String remain = s.substring(p.length()).trim();
                if (p.contains("修改")) return "修改: " + remain;
                if (p.contains("读取")) return "读取: " + remain;
                if (p.contains("搜索")) return "搜索: " + remain;
                if (p.contains("网页") || p.contains("浏览")) return "网页: " + remain;
                if (p.contains("联网")) return "联网: " + remain;
                if (p.contains("画面") || p.contains("看图")) return "看图: " + remain;
                if (p.contains("清单") || p.contains("规划")) return "清单: " + remain;
                if (p.contains("协作")) return "协作: " + remain;
                if (p.contains("团队")) return "团队: " + remain;
                if (p.contains("子任务") || p.contains("调度")) return "调度: " + remain;
                if (p.contains("目标")) return "目标: " + remain;
                if (p.contains("日程")) return "日程: " + remain;
                if (p.contains("工作区") || p.contains("目录")) return "目录: " + remain;
                if (p.contains("作业")) return "作业: " + remain;
                if (p.contains("交付")) return "交付: " + remain;
                if (p.contains("审阅")) return "审阅: " + remain;
                if (p.contains("侧栏")) return "侧栏: " + remain;
                if (p.contains("屏幕")) return "屏幕: " + remain;
                if (p.contains("手机") || p.contains("系统")) return "系统: " + remain;
                if (p.contains("技能")) return "技能: " + remain;
                if (p.contains("命令")) return "命令: " + remain;
                return remain;
            }
        }
        return s;
    }

    private void showAskWaitingNotification(String customQuestion) {
        try {
            isAskWaiting = true;
            sCurrentAskText = customQuestion != null ? customQuestion : "";
            createConfirmChannel();
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            Intent openAppIntent = QuickChatSheetActivity.createLaunchIntent(ctx);
            PendingIntent contentPi = PendingIntent.getActivity(ctx, 110, openAppIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            NotificationCompat.Action returnAction = new NotificationCompat.Action.Builder(
                    R.drawable.ic_alarm_white, "💬 返回对话", contentPi)
                    .build();

            String displayDesc = (customQuestion != null && !customQuestion.trim().isEmpty() && !customQuestion.equals("智能体正在等待你的回答与选择"))
                    ? safeDisplay(customQuestion)
                    : "智能体正在等待你的回答与选择，点击返回对话";

            NotificationCompat.Builder nb = new NotificationCompat.Builder(ctx, CONFIRM_CHANNEL)
                    .setSmallIcon(R.drawable.ic_whale_logo)
                    .setContentTitle("💬 助手提问")
                    .setContentText(displayDesc)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(displayDesc))
                    .setContentIntent(contentPi)
                    .addAction(returnAction)
                    .setAutoCancel(false)
                    .setOngoing(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH);

            attachFocusCapsule(ctx, nb, "💬 助手提问", displayDesc, "等待回答", "返回对话", "等待回答", contentPi, true);
            nb.setOnlyAlertOnce(false);

            if (nm != null) {
                nm.cancel(Constants.NOTIF_TASK_RUNNING);
                nm.notify(Constants.NOTIF_TASK_RUNNING, nb.build());
            }
        } catch (Throwable ignored) {}
    }

    private String appTaskConfirm(String path) {
        try {
            cancelRunningNotification();
            String q = queryOf(path);
            String title = getParam(q, "title", "危险权限授权申请");
            String text = getParam(q, "text", "模型请求执行敏感操作，请确认是否允许");
            return enqueueCoreApproval(title, text);
        } catch (Throwable e) {
            return "ERROR: " + safeError(e);
        }
    }

    private String appTaskAsk(String path) {
        try {
            cancelRunningNotification();
            String q = queryOf(path);
            String text = getParam(q, "text", "智能体正在等待你的回答与选择");
            showAskWaitingNotification(text);
            return "OK";
        } catch (Throwable e) {
            return "ERROR: " + safeError(e);
        }
    }

    /** The existing core-permission UI participates in the same FIFO but does not
     *  consume or create command conversation/global grants. */
    private String enqueueCoreApproval(String title, String reason) {
        synchronized (approvalState) {
            CoreApproval previous = coreApprovals.get(coreApprovalId);
            if (previous != null && previous.title.equals(title) && previous.reason.equals(reason)) {
                CommandApprovalQueue.Snapshot status = commandApprovals.status(coreApprovalId, "", "");
                if (!status.isTerminal() || coreDecisionWriting) return "OK";
            }
            if (!coreApprovalId.isEmpty()) {
                commandApprovals.cancel(coreApprovalId, "", "");
                if (activeApproval == null || !activeApproval.request.id.equals(coreApprovalId)) {
                    coreApprovals.remove(coreApprovalId);
                }
            }
            String id = java.util.UUID.randomUUID().toString().replace("-", "");
            CoreApproval core = new CoreApproval(title, reason);
            coreApprovals.put(id, core);
            // The display text is metadata, never a shell command to classify or execute.
            CommandApprovalQueue.Snapshot snapshot = commandApprovals.submit(new CommandApprovalQueue.Request(
                    id, "DSH 核心权限审批", CommandApprovalSource.UNKNOWN, true, false));
            if (snapshot.isTerminal()) {
                coreApprovals.remove(id);
                coreApprovalId = "";
                return approvalWireResult(snapshot.state);
            }
            coreApprovalId = id;
            requestApprovalPump();
            return "OK";
        }
    }

    private void cancelCoreApproval() {
        synchronized (approvalState) {
            if (!coreApprovalId.isEmpty()) {
                commandApprovals.cancel(coreApprovalId, "", "");
                if (activeApproval == null || !activeApproval.request.id.equals(coreApprovalId)) {
                    coreApprovals.remove(coreApprovalId);
                }
                coreApprovalId = "";
            }
        }
        requestApprovalPump();
    }

    /** Explicit global emergency-stop action. Preserve conversation grants across task stops. */
    public void cancelPendingApprovals() {
        commandApprovals.cancelAll();
        synchronized (approvalState) {
            coreApprovalId = "";
        }
        requestApprovalPump();
    }

    private void showApprovalWaitingNotification(String title, String reason, long myEpoch) {
        try {
            String rawPrompt = (reason != null && !reason.trim().isEmpty()) ? reason : title;
            AuthPromptInfo info = parseAuthPrompt(rawPrompt, "危险权限授权申请", new String[]{"允许", "拒绝"});

            createConfirmChannel();
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            Intent openAppIntent = QuickChatSheetActivity.createLaunchIntent(ctx);
            PendingIntent contentPi = PendingIntent.getActivity(ctx, 115, openAppIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            sCurrentApprovalEpoch = myEpoch;
            sCurrentApprovalInfo = info;
            Intent allowI = new Intent(ctx, ConfirmReceiver.class).setAction(ConfirmReceiver.ACTION_ALLOW)
                    .setData(Uri.parse("dsha://approval/" + myEpoch))
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(ConfirmReceiver.EXTRA_EPOCH, myEpoch);
            Intent denyI = new Intent(ctx, ConfirmReceiver.class).setAction(ConfirmReceiver.ACTION_DENY)
                    .setData(Uri.parse("dsha://approval/" + myEpoch))
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(ConfirmReceiver.EXTRA_EPOCH, myEpoch);
            PendingIntent allowPi = PendingIntent.getBroadcast(ctx, 131, allowI,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            PendingIntent denyPi = PendingIntent.getBroadcast(ctx, 132, denyI,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            NotificationCompat.Builder nb = new NotificationCompat.Builder(ctx, CONFIRM_CHANNEL)
                    .setSmallIcon(R.drawable.ic_whale_logo)
                    .setContentTitle(info.title)
                    .setContentText(info.detail)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(info.detail))
                    .setContentIntent(contentPi)
                    .addAction(0, info.primaryBtn, allowPi)
                    .addAction(0, info.secondaryBtn, denyPi)
                    .setOngoing(true)
                    .setAutoCancel(false)
                    .setPriority(NotificationCompat.PRIORITY_HIGH);

            attachFocusCapsule(ctx, nb, info.title, info.detail, info.statusLabel, info.primaryBtn, info.capsuleText, allowPi, info.secondaryBtn, denyPi, true);

            // 桌面悬浮条同步就地展开审批按钮，并绑定同一 myEpoch（与通知栏、Web 端小黄窗构成三级联动）
            OverlayController.askConfirm(ctx, safeDisplay(info.detail),
                    () -> {
                        if (resolveConfirm(true, myEpoch)) ConfirmReceiver.triggerVibrate(ctx, 50);
                    },
                    () -> {
                        if (resolveConfirm(false, myEpoch)) ConfirmReceiver.triggerVibrate(ctx, 50);
                    });

            if (nm != null) {
                nm.cancel(Constants.NOTIF_TASK_RUNNING);
                nm.cancel(CONFIRM_NOTIF_ID);
                nm.notify(CONFIRM_NOTIF_ID, nb.build());
            }
            // 抽屉内部同步展开原生审批条（若抽屉已在前台）
            com.deepseekharness.app.ui.QuickChatSheetActivity.showNativeApprovalBanner(info, myEpoch);
        } catch (Throwable ignored) {}
    }

    public static void postRunning(Context ctx, String title, String text) {
        postRunning(ctx, title, text, ModelBrand.DEFAULT);
    }

    public static void postRunning(Context ctx, String title, String text, ModelBrand brand) {
        if (ctx == null) return;
        try {
            long nowTime = System.currentTimeMillis();
            if (nowTime - sLastRunningNotifTime < 800L) return;
            sLastRunningNotifTime = nowTime;
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        Constants.CHANNEL_AGENT_RUNNING, "Agent 运行状态",
                        NotificationManager.IMPORTANCE_DEFAULT);
                ch.setDescription("智能体运行中实时操作步骤通知");
                nm.createNotificationChannel(ch);
            }

            Intent openAppIntent = QuickChatSheetActivity.createLaunchIntent(ctx);
            PendingIntent contentPi = PendingIntent.getActivity(ctx, 120, openAppIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Intent stopIntent = new Intent(ctx, ConfirmReceiver.class)
                    .setAction(ConfirmReceiver.ACTION_STOP_TASK)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            PendingIntent stopPi = PendingIntent.getBroadcast(ctx, 121, stopIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            String raw = text != null && !text.isEmpty() ? text : title;
            String compactDetail = safeDisplay(compactActionDetail(raw));
            String capsuleText = TaskCapsule.running(raw);

            if (nm != null) {
                nm.cancel(Constants.NOTIF_TASK);
                nm.cancel(Constants.NOTIF_TASK_STOPPED);
                nm.cancel(Constants.NOTIF_ASK_QUESTION);
            }

            String displayTitle = "正在执行";
            String displayDetail = compactDetail;

            NotificationCompat.Action stopAction = new NotificationCompat.Action.Builder(
                    R.drawable.ic_alarm_white, "🛑 停止任务", stopPi)
                    .build();

            NotificationCompat.Builder nb = new NotificationCompat.Builder(ctx, Constants.CHANNEL_AGENT_RUNNING)
                    .setSmallIcon(R.drawable.ic_whale_logo)
                    .setContentTitle(displayTitle)
                    .setContentText(displayDetail)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(displayDetail))
                    .setContentIntent(contentPi)
                    .addAction(stopAction)
                    .setOngoing(true);

            attachFocusCapsule(ctx, nb, displayTitle, displayDetail, "实时状态", "停止任务", capsuleText, stopPi, false, brand);

            if (nm != null) nm.notify(Constants.NOTIF_TASK_RUNNING, nb.build());
        } catch (Throwable ignored) {}
    }

    public static void cancelRunning(Context ctx) {
        if (ctx == null) return;
        try {
            isTaskActive = false;
            HarnessService.onTaskStateChanged(ctx, false);
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(Constants.NOTIF_TASK_RUNNING);
        } catch (Throwable ignored) {}
    }

    private void showRunningNotification(String title, String text, ModelBrand brand) {
        postRunning(ctx, title, text, brand);
    }

    private void cancelRunningNotification() {
        cancelRunning(ctx);
    }

    private void showConfirmNotification(CommandApprovalQueue.Request request, long epoch) {
        String cmd = request.command;
        CommandApprovalQueue.Category category = request.category;
        isApprovalWaiting = true;
        sCurrentApprovalEpoch = epoch;
        String defaultTitle;
        String allowLabel;
        String overlayPrefix;
        String overlayHint;
        if (category == CommandApprovalQueue.Category.HOST_EXEC) {
            defaultTitle = "宿主操作确认";
            allowLabel = "允许本次";
            overlayPrefix = "宿主操作：";
            overlayHint = "Agent操作手机外部环境";
        } else if (category == CommandApprovalQueue.Category.STORAGE_MOUNT) {
            defaultTitle = "共享存储挂载确认";
            allowLabel = "临时授权(10分钟)";
            overlayPrefix = "挂载共享存储：";
            overlayHint = "申请挂载完整手机共享存储（本次10分钟），是否允许？";
        } else {
            defaultTitle = "危险命令确认";
            allowLabel = "允许一次";
            overlayPrefix = "请求执行：";
            overlayHint = "守门人：这条命令要执行吗？";
        }
        // Never reinterpret user-provided storage reasons or legacy arguments as UI instructions.
        sCurrentApprovalInfo = category.isPrivileged()
                ? new AuthPromptInfo(defaultTitle, safeDisplay(cmd), "操作确认", "等待确认", allowLabel, "拒绝")
                : parseAuthPrompt(cmd, defaultTitle, new String[]{allowLabel, "拒绝"});
        AuthPromptInfo info = sCurrentApprovalInfo;
        createConfirmChannel();

        Intent openAppIntent = QuickChatSheetActivity.createLaunchIntent(ctx);
        PendingIntent contentPi = PendingIntent.getActivity(ctx, 30, openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent allowI = new Intent(ctx, ConfirmReceiver.class).setAction(ConfirmReceiver.ACTION_ALLOW)
                .setData(Uri.parse("dsha://approval/" + epoch))
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(ConfirmReceiver.EXTRA_EPOCH, epoch);
        Intent allow10MinI = new Intent(ctx, ConfirmReceiver.class).setAction(ConfirmReceiver.ACTION_ALLOW_10MIN)
                .setData(Uri.parse("dsha://approval/" + epoch))
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(ConfirmReceiver.EXTRA_EPOCH, epoch);
        Intent allowConvI = new Intent(ctx, ConfirmReceiver.class).setAction(ConfirmReceiver.ACTION_ALLOW_CONVERSATION)
                .setData(Uri.parse("dsha://approval/" + epoch))
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(ConfirmReceiver.EXTRA_EPOCH, epoch);
        Intent allowFullI = new Intent(ctx, ConfirmReceiver.class).setAction(ConfirmReceiver.ACTION_ALLOW_CONVERSATION_FULL)
                .setData(Uri.parse("dsha://approval/" + epoch))
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(ConfirmReceiver.EXTRA_EPOCH, epoch);
        Intent denyI = new Intent(ctx, ConfirmReceiver.class).setAction(ConfirmReceiver.ACTION_DENY)
                .setData(Uri.parse("dsha://approval/" + epoch))
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(ConfirmReceiver.EXTRA_EPOCH, epoch);

        PendingIntent allowPi = PendingIntent.getBroadcast(ctx, 31, allowI,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent allow10MinPi = PendingIntent.getBroadcast(ctx, 33, allow10MinI,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent allowConvPi = PendingIntent.getBroadcast(ctx, 34, allowConvI,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent allowFullPi = PendingIntent.getBroadcast(ctx, 35, allowFullI,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent denyPi = PendingIntent.getBroadcast(ctx, 32, denyI,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        NotificationCompat.Builder cb = new NotificationCompat.Builder(ctx, CONFIRM_CHANNEL)
                .setSmallIcon(R.drawable.ic_whale_logo)
                .setContentTitle(info.title)
                .setContentText(info.detail)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(info.detail))
                .setContentIntent(contentPi)
                .addAction(0, allowLabel, allowPi);
        if (category.isPrivileged()) {
            if (request.source.hasConversation()) {
                cb.addAction(0, "完整授权", allowFullPi);
            }
        } else {
            cb.addAction(0, "10分钟授权", allow10MinPi);
        }
        cb
                .addAction(0, "拒绝", denyPi)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOngoing(true)
                .setAutoCancel(false);

        attachFocusCapsule(ctx, cb, info.title, info.detail, info.statusLabel, allowLabel, info.capsuleText, allowPi, "拒绝", denyPi, true);

        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(Constants.NOTIF_TASK_RUNNING);
                nm.cancel(CONFIRM_NOTIF_ID);
                nm.notify(CONFIRM_NOTIF_ID, cb.build());
            }
        } catch (Throwable ignored) {}
        // 抽屉内部同步展开原生审批条（若抽屉已在前台）
        com.deepseekharness.app.ui.QuickChatSheetActivity.showNativeApprovalBanner(info, epoch);

        // 桌面悬浮条同步就地展开审批按钮（与通知栏、抽屉构成完整联动）
        OverlayController.askConfirm(ctx, overlayPrefix, overlayHint, safeDisplay(cmd),
                () -> {
                    if (resolveConfirm(true, epoch)) ConfirmReceiver.triggerVibrate(ctx, 50);
                },
                () -> {
                    if (resolveConfirm(false, epoch)) ConfirmReceiver.triggerVibrate(ctx, 50);
                });
    }

    private void cancelConfirmNotification() {
        isApprovalWaiting = false;
        sCurrentApprovalInfo = null;
        sCurrentApprovalEpoch = -1L;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(CONFIRM_NOTIF_ID);
        com.deepseekharness.app.ui.QuickChatSheetActivity.dismissNativeApprovalBanner();
    }

    private void createConfirmChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CONFIRM_CHANNEL, "安全确认",
                    NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("模型执行危险操作时的确认提醒");
            ch.enableVibration(true);
            ch.enableLights(true);
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private static String jsonEscape(String s) {
        StringBuilder sb = new StringBuilder();
        for (char ch : s.toCharArray()) {
            switch (ch) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch);
            }
        }
        return sb.toString();
    }
}
