package com.deepseekharness.app.util;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;

/** 安装后启用所用的官方 RPC 协议；不以磁盘 changed 标志判断运行结果。 */
public final class PluginActivationProtocol {
    public static final String METHOD = "pluginManager/setBundleEnabled";

    private PluginActivationProtocol() {}

    public static String localBase(String authUrl, int port) throws IOException {
        try {
            URI uri = new URI(authUrl);
            if (port < 1 || port > 65535 || !"http".equals(uri.getScheme())
                    || !"127.0.0.1".equals(uri.getHost()) || uri.getPort() != port
                    || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                    || !"/".equals(uri.getRawPath()) || uri.getRawQuery() == null
                    || !uri.getRawQuery().matches("token=[A-Za-z0-9_-]{20,120}")) {
                throw new IOException("启用只允许连接当前本机 DSH 服务，请到启动页检查服务状态。");
            }
            return "http://127.0.0.1:" + port;
        } catch (java.net.URISyntaxException | NullPointerException error) {
            throw new IOException("本机 DSH 鉴权地址无效，请到启动页检查服务状态。");
        }
    }

    public static boolean validName(String name) {
        return name != null && name.length() <= 214
                && name.matches("(?:@[A-Za-z0-9][A-Za-z0-9._-]*/)?[A-Za-z0-9][A-Za-z0-9._-]*");
    }

    public static String request(String id, String name) {
        JsonObject args = new JsonObject();
        args.addProperty("name", name);
        args.addProperty("enabled", true);
        JsonObject payload = new JsonObject();
        payload.add("args", args);
        JsonObject request = new JsonObject();
        request.addProperty("type", "client-request");
        request.addProperty("rpcId", id);
        request.addProperty("method", METHOD);
        request.add("payload", payload);
        return request.toString();
    }

    public static final class Outcome {
        public final String application;
        public final String message;

        private Outcome(String application, String message) {
            this.application = application;
            this.message = message;
        }
    }

    public static Outcome response(String json, String id, String name) throws IOException {
        try {
            JsonObject response = JsonParser.parseString(json).getAsJsonObject();
            if (!"server-response".equals(text(response, "type"))
                    || !id.equals(text(response, "rpcId"))) {
                throw new IOException("DSH 返回的启用回执不匹配。");
            }
            JsonObject result = object(response.get("result"));
            JsonElement ok = result.get("ok");
            if (ok == null || !ok.isJsonPrimitive() || !ok.getAsJsonPrimitive().isBoolean()) {
                throw new IOException("DSH 返回的启用回执不完整。");
            }
            if (!ok.getAsBoolean()) {
                throw new IOException("DSH 未返回确定的启用结果：" + diagnostic(object(result.get("error"))));
            }
            JsonObject value = object(result.get("value"));
            JsonElement enabled = value.get("enabled");
            if (!name.equals(text(value, "target")) || !"enable".equals(text(value, "stage"))
                    || enabled == null || !enabled.isJsonPrimitive()
                    || !enabled.getAsJsonPrimitive().isBoolean() || !enabled.getAsBoolean()) {
                throw new IOException("DSH 返回的启用目标或操作不匹配。");
            }
            String application = text(value, "application");
            String message;
            switch (application) {
                case "applied": message = "已启用，当前 DSH 已应用"; break;
                case "restart-required":
                    message = "已保存，需重启 DSH 生效（" + restartReason(text(value, "restartReason")) + "）";
                    break;
                case "failed": message = "启用失败：" + diagnostic(object(value.get("error"))); break;
                case "overridden": message = "启用设置被其他配置覆盖，请检查 DSH 插件配置"; break;
                case "cancelled": message = "启用操作已取消"; break;
                default: throw new IOException("DSH 返回了无法识别的启用状态。");
            }
            JsonElement warnings = value.get("warnings");
            if (warnings != null && warnings.isJsonArray()) {
                int count = 0;
                for (JsonElement warning : warnings.getAsJsonArray()) {
                    if (++count > 5) break;
                    if (warning.isJsonPrimitive() && warning.getAsJsonPrimitive().isString()) {
                        message += "\n提示：" + safe(warning.getAsString());
                    }
                }
            }
            return new Outcome(application, name + "：" + message);
        } catch (IllegalArgumentException | IllegalStateException | com.google.gson.JsonParseException error) {
            throw new IOException("DSH 返回的启用回执无法解析。");
        }
    }

    private static String restartReason(String reason) {
        switch (reason) {
            case "no-hmr": return "当前服务未提供热加载";
            case "package-moved": return "插件安装位置已变化";
            case "host-module": return "宿主模块需要重新加载";
            case "unmanaged-plugin": return "插件不在热加载管理范围内";
            case "module-comparison": return "模块变化需要通过重启应用";
            default: return reason.isEmpty() ? "服务要求重启" : safe(reason);
        }
    }

    private static String diagnostic(JsonObject error) {
        String code = text(error, "code");
        String detail = text(error, "diagnostic");
        if (detail.isEmpty()) detail = text(error, "message");
        return safe(code.isEmpty() ? (detail.isEmpty() ? "服务未提供详细原因" : detail)
                : code + (detail.isEmpty() ? "" : "：" + detail));
    }

    private static JsonObject object(JsonElement value) {
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : new JsonObject();
    }

    private static String text(JsonObject value, String key) {
        JsonElement item = value.get(key);
        return item != null && item.isJsonPrimitive() && item.getAsJsonPrimitive().isString()
                ? item.getAsString() : "";
    }

    public static String safe(String message) {
        String value = SensitiveData.redact(message == null ? "未知原因" : message);
        return value.length() > 1600 ? value.substring(0, 1600) + "…" : value;
    }
}
