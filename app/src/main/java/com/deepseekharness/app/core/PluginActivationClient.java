package com.deepseekharness.app.core;

import com.deepseekharness.app.util.DshAuthUrl;
import com.deepseekharness.app.util.PluginActivationProtocol;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 仅供安装完成后在后台调用；不启动、重启服务，不重复安装或修改安装脚本。 */
public final class PluginActivationClient {
    private static final int MAX_RESPONSE = 1024 * 1024;

    private PluginActivationClient() {}

    public static String activate(HarnessController controller, List<String> names) throws Exception {
        if (controller == null || names == null || names.isEmpty() || names.size() > 30) {
            throw new IOException("没有可立即启用的已安装插件。");
        }
        LinkedHashSet<String> targets = new LinkedHashSet<>(names);
        for (String name : targets) {
            if (!PluginActivationProtocol.validName(name)) throw new IOException("已安装插件名称无效，请重新读取安装结果。");
        }
        long generation = controller.getWebGeneration();
        String authUrl = controller.getWebAuthUrl();
        if (authUrl == null || authUrl.isEmpty()) {
            throw new IOException("DSH 服务未启动，请先到启动页启动服务。");
        }
        String base = PluginActivationProtocol.localBase(authUrl, controller.getPort());
        checkService(controller, generation, authUrl);
        String cookie;
        try {
            cookie = exchangeCookie(authUrl);
        } catch (IOException error) {
            throw new IOException("未连接到本机 DSH 鉴权服务，尚未发送启用请求；请到启动页检查服务。"
                    + "\n" + PluginActivationProtocol.safe(error.getMessage()));
        }
        checkService(controller, generation, authUrl);
        if (cookie == null || cookie.isEmpty()) {
            throw new IOException("本机 DSH 鉴权未完成，尚未发送启用请求；请到启动页检查服务。");
        }
        StringBuilder results = new StringBuilder();
        int completed = 0;
        for (String name : targets) {
            if (results.length() > 0) results.append("\n\n");
            try {
                checkService(controller, generation, authUrl);
                String id = UUID.randomUUID().toString();
                String response = request(base, cookie, PluginActivationProtocol.request(id, name));
                checkService(controller, generation, authUrl);
                PluginActivationProtocol.Outcome outcome = PluginActivationProtocol.response(response, id, name);
                results.append(outcome.message);
                completed++;
            } catch (Exception error) {
                // 请求可能已提交，连接错误、未知回执或服务换代都不能判为确定未启用。
                results.append(name).append("：启用结果未确认。\n")
                        .append(PluginActivationProtocol.safe(error.getMessage()))
                        .append("\n请先回查 DSH 插件状态，勿重复启用或根据此结果直接重启。");
                int remaining = targets.size() - completed - 1;
                if (remaining > 0) results.append("\n已停止后续 ").append(remaining).append(" 个插件的启用。");
                break;
            }
        }
        return results.toString();
    }

    private static void checkService(HarnessController controller, long generation, String authUrl) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("启用等待已中断。");
        if (generation != controller.getWebGeneration() || !authUrl.equals(controller.getWebAuthUrl())) {
            throw new IOException("DSH 服务已变化，请先回查当前插件状态。");
        }
        PluginActivationProtocol.localBase(authUrl, controller.getPort());
    }

    private static String exchangeCookie(String authUrl) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(authUrl).openConnection(Proxy.NO_PROXY);
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(4000);
            connection.setReadTimeout(5000);
            connection.setRequestMethod("GET");
            int status = connection.getResponseCode();
            if (status != 200 && status != 302 && status != 303) throw new IOException("HTTP " + status);
            return DshAuthUrl.extractCookie(connection.getHeaderFields());
        } finally {
            connection.disconnect();
        }
    }

    private static String request(String base, String cookie, String body) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(base + "/api/" + PluginActivationProtocol.METHOD)
                .openConnection(Proxy.NO_PROXY);
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(30000);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Cookie", cookie);
            connection.setRequestProperty("Origin", base);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Accept", "application/json");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(bytes);
            }
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("DSH 启用接口返回 HTTP " + status);
            if (connection.getContentLengthLong() > MAX_RESPONSE) throw new IOException("DSH 启用回执过大。");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (System.nanoTime() > deadline || Thread.currentThread().isInterrupted()) {
                        throw new IOException("DSH 启用回执等待超时或已中断。");
                    }
                    if (output.size() + count > MAX_RESPONSE) throw new IOException("DSH 启用回执过大。");
                    output.write(buffer, 0, count);
                }
                return output.toString("UTF-8");
            }
        } finally {
            connection.disconnect();
        }
    }
}
