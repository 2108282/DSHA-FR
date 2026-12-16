package com.deepseekharness.app.util;

/** Fixed, credential-free messages for the LAN manager's machine-readable status. */
public final class LanStartPolicy {
    private LanStartPolicy() {}

    public static String failureMessage(int exitCode, String output) {
        String text = output == null ? "" : output;
        for (String line : text.split("\\r?\\n")) {
            if ("STATUS:UPDATE_REQUIRED".equals(line.trim()) || line.trim().startsWith("TOKEN:")) {
                return "请同时更新模块的容器文件和基础控制脚本后再开启局域网访问";
            }
            if ("STATUS:RESTART_REQUIRED".equals(line.trim())) {
                return "模块更新后请重启一次 DSH，再开启局域网访问";
            }
            if ("STATUS:NO_LAN_ADDRESS".equals(line.trim())) {
                return "未检测到可用局域网地址，请连接 WiFi 或有线局域网后重试";
            }
            if ("STATUS:CORE_NOT_RUNNING".equals(line.trim())) {
                return "DSH 核心未运行，请先启动 DSH 后再开启局域网访问";
            }
            if ("STATUS:FAILED".equals(line.trim())) {
                return "局域网代理启动失败，请检查 DSH 服务及局域网网络";
            }
        }
        return exitCode == 0 ? "" : "局域网代理启动失败，请检查 DSH 服务及局域网网络";
    }
}
