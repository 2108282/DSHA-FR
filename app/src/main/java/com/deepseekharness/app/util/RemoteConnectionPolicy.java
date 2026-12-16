package com.deepseekharness.app.util;

/** HTTP reachability is not proof of a paired/logged-in DSH session. */
public final class RemoteConnectionPolicy {
    private RemoteConnectionPolicy() {}

    public static String message(int code) {
        if (code == 401) return "远端可达，但尚未登录或配对 (HTTP 401)，请打开远端页面完成认证";
        if (code == 403) return "远端拒绝访问 (HTTP 403)，请检查访问地址及服务端可信 Host 配置";
        if (code >= 200 && code < 300) return "✓ 远端可达 (HTTP " + code + ")，登录状态请以页面为准";
        if (code >= 300 && code < 400) return "远端可达，但返回重定向 (HTTP " + code + ")，请检查访问地址";
        return "远端响应错误 (HTTP " + code + ")，请检查服务和访问地址";
    }
}
