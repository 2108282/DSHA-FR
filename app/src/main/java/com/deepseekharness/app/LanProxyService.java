package com.deepseekharness.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.deepseekharness.app.util.LanStartPolicy;
import com.deepseekharness.app.util.ToastHelper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 局域网访问控制器 (LAN Manager).
 *
 * <p>遵循架构契约：局域网 3081 监听与转发功能完全交由底层核心模块 (lan-proxy.sh) 运行与守护。
 * APK 仅负责：
 * 1. 局域网访问功能的开启与关闭开关；
 * 2. 展示不带独立 Token 的局域网地址；远端认证由 DSH 原生配对页面负责。</p>
 */
public final class LanProxyService {

    private static final String TAG = "DSHA-LanManager";
    private static final ExecutorService ASYNC_EXEC = Executors.newSingleThreadExecutor();
    private static final AtomicLong REQUEST_SEQUENCE = new AtomicLong();

    public static final int LAN_PORT = 3081;
    public static final int DEFAULT_BACKEND_PORT = 3080;

    private static final String LAN_SCRIPT = "/data/adb/dsha/scripts/lan-proxy.sh";
    private static volatile String startFailure = "";

    private LanProxyService() {
    }

    /** 核心模块命令执行（后台静默完成） */
    private static void execRootCmd(String cmd, Context context) {
        long request = REQUEST_SEQUENCE.incrementAndGet();
        ASYNC_EXEC.execute(() -> {
            String failure = "";
            try {
                Process p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
                StringBuilder status = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        // Drain all output, retaining only machine statuses, never command output/secrets.
                        String marker = line.trim();
                        if (marker.startsWith("TOKEN:")) marker = "STATUS:UPDATE_REQUIRED";
                        if (marker.startsWith("STATUS:") && status.length() < 4096) {
                            status.append(marker).append('\n');
                        }
                    }
                }
                int exitCode = p.waitFor();
                if (context != null) failure = LanStartPolicy.failureMessage(exitCode, status.toString());
            } catch (Throwable t) {
                Log.w(TAG, "局域网管理命令执行失败");
                if (context != null) failure = LanStartPolicy.failureMessage(-1, "");
            }
            if (context != null && request == REQUEST_SEQUENCE.get()) {
                startFailure = failure;
                if (!failure.isEmpty()) {
                    String message = failure;
                    new Handler(Looper.getMainLooper()).post(() -> {
                        if (request == REQUEST_SEQUENCE.get()) {
                            ToastHelper.show(context, message, android.widget.Toast.LENGTH_LONG);
                        }
                    });
                }
            }
        });
    }

    /** 启动核心模块 3081 局域网反向代理（严格门禁：仅在核心真正运行时才执行） */
    public static void start(Context ctx) {
        if (ctx == null) return;
        try {
            com.deepseekharness.app.core.HarnessController hc = com.deepseekharness.app.core.HarnessController.get(ctx);
            if (hc != null && !hc.isWebRunning()) {
                return; // 核心未运行，坚决不偷跑 su 进程
            }
        } catch (Throwable ignored) {}
        startFailure = "";
        execRootCmd(LAN_SCRIPT + " start", ctx.getApplicationContext());
    }

    public static void start(String rootfsDir, Context ctx) {
        start(ctx);
    }

    public static void start(String rootfsDir, Context ctx, int backend) {
        start(ctx);
    }

    public static void start(String rootfsDir, Context ctx, int backend, long generation) {
        start(ctx);
    }

    /** 停止核心模块 3081 局域网反向代理 */
    public static void stop() {
        startFailure = "";
        execRootCmd(LAN_SCRIPT + " stop", null);
    }

    public static void stop(long generation) {
        stop();
    }

    /** 检测局域网 3081 端口是否处于监听可用状态（轻量探测，毫秒级返回） */
    public static boolean isBound() {
        String ip = com.deepseekharness.app.core.HarnessController.getLanAddress();
        // New modules keep a wildcard listener while WiFi is disconnected; legacy modules may
        // bind only the selected LAN IP. Probe that IP when present and loopback otherwise.
        if (ip == null || ip.isEmpty()) ip = "127.0.0.1";
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, LAN_PORT), 150);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String getStartFailure() {
        return startFailure;
    }
}
