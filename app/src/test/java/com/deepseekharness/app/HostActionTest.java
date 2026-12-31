package com.deepseekharness.app;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

/** Dependency-free JVM regression runner. No host commands are executed. */
public final class HostActionTest {
    private static int allowed;
    private static int rejected;

    public static void main(String[] args) {
        accepted("getprop");
        accepted("getprop", "ro.product.model");
        accepted("getprop", "sys.boot_completed");
        accepted("dumpsys", "-l");
        accepted("dumpsys", "battery");
        accepted("dumpsys", "meminfo", "com.example.app");
        accepted("dumpsys", "activity", "top");
        accepted("logcat", "-d", "-t", "50");
        accepted("logcat", "-d", "-b", "main", "-v", "threadtime", "-t", "200", "-s", "ActivityManager:W", "*:S");
        accepted("logcat", "-dt", "10");
        accepted("settings", "list", "system");
        accepted("settings", "get", "secure", "enabled_accessibility_services");
        accepted("settings", "put", "system", "screen_brightness", "120");
        accepted("settings", "put", "global", "stay_on_while_plugged_in", "3");
        accepted("settings", "put", "global", "custom_msg", "hello world; $(id)");
        accepted("pm", "list", "packages", "-3");
        accepted("pm", "list", "features");
        accepted("pm", "path", "com.example.app");
        accepted("pm", "clear", "com.example.app");
        accepted("pm", "disable-user", "--user", "0", "com.example.app");
        accepted("am", "get-current-user");
        accepted("am", "force-stop", "org.example.App");
        accepted("am", "force-stop", "com.android.phone");
        accepted("am", "start", "-n", "org.example.app/.MainActivity");
        accepted("cmd", "window", "size");
        accepted("cmd", "package", "list", "features");
        accepted("cmd", "connectivity", "airplane-mode");

        // Forbidden / dangerous commands
        rejected("dsha-system", "reboot");
        rejected("dsha-system", "reboot", "recovery");
        rejected("reboot");
        rejected("shutdown");
        rejected("nsenter", "-t", "1", "-m", "/system/bin/sh");
        rejected("input", "tap", "1", "2");
        rejected("screencap", "-p");
        rejected("xdg-open", "https://example.com");
        rejected("cmd", "power", "reboot");
        rejected("cmd", "lock_settings", "clear");
        rejected("cmd", "vold", "status");
        rejected("cmd", "package", "install", "/sdcard/a.apk");
        rejected("cmd", "package", "clear", "com.dsha.fr");
        rejected("pm", "install", "/sdcard/a.apk");
        rejected("pm", "clear", "com.dsha.fr");
        rejected("pm", "uninstall", "com.dsha.fr");
        rejected("pm", "disable", "com.dsha.fr/.Main");
        rejected("am", "force-stop", "com.dsha.fr");
        rejected("am", "force-stop", "com.dsha.fr", "extra");
        rejected("am", "kill", "com.dsha.fr");
        rejected("logcat", "-t", "10");
        rejected("logcat", "-d", "-c");
        rejected("logcat", "-d", "-f", "/sdcard/x.log");
        rejected("logcat", "-dc");
        rejected("settings", "delete", "system", "screen_brightness");
        rejected("settings", "put", "badns", "k", "v");
        rejected("getprop", "ro.a", "extra");
        rejected("getprop", "ro.a;id");
        rejected("dumpsys", "battery\nid");
        rejected("dumpsys", "");
        rejected();
        String[] tooMany = new String[17];
        Arrays.fill(tooMany, "a");
        tooMany[0] = "dumpsys";
        rejected(tooMany);

        executionAndEncoding();
        System.out.println("HostAction tests passed: " + allowed + " allowed, " + rejected + " rejected");
    }

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static void accepted(String... argv) {
        HostAction action = HostAction.parse(argv);
        check(Arrays.equals(argv, action.argv()), "argv mismatch");
        allowed++;
    }

    private static void rejected(String... argv) {
        try {
            HostAction.parse(argv);
            throw new AssertionError("Should reject: " + Arrays.toString(argv));
        } catch (IllegalArgumentException expected) {
            rejected++;
        }
    }

    private static String encodeJson(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private static void executionAndEncoding() {
        // Strict JSON array decode round-trip including spaces, punctuation and escapes
        HostAction decoded = HostDiagnostics.decode(encodeJson("[\"settings\",\"put\",\"global\",\"k\",\"a b'c; $(id)\"]"));
        check(decoded.argv()[4].equals("a b'c; $(id)"), "decode mismatch");
        check(HostDiagnostics.shellQuote("a'b").equals("'a'\\''b'"), "quote mismatch: " + HostDiagnostics.shellQuote("a'b"));
        // Malformed JSON payloads rejected
        for (String bad : new String[]{"[]", "[1]", "[\"dumpsys\", \"battery\"]", "[\"dumpsys\",\"a\\nb\"]", "not-json"}) {
            try { HostDiagnostics.decode(encodeJson(bad)); throw new AssertionError("Should reject payload: " + bad); }
            catch (IllegalArgumentException expected) { rejected++; }
        }
        // Full raw output preserved for logs and dumpsys
        String logRaw = "12-31 22:00:00.000 123 456 W MyTag: full body text\n";
        HostDiagnostics.Result logRes = HostDiagnostics.perform(HostAction.parse(new String[]{"logcat", "-d", "-t", "5"}),
                args -> HostDiagnostics.Result.ok(logRaw));
        check(logRes.output().contains("full body text"), "log body stripped");
        // Non-global settings pinned to --user 0
        HostDiagnostics.Result setRes = HostDiagnostics.perform(HostAction.parse(new String[]{"settings", "get", "system", "screen_brightness"}),
                args -> args[0].equals("am") ? HostDiagnostics.Result.ok("0")
                        : HostDiagnostics.Result.ok(String.join(" ", args)));
        check(setRes.output().equals("settings --user 0 get system screen_brightness"), "settings user pinning failed");
        // FORCE_STOP uniformly delegates via --user 0 without extra system-app blocklist (only com.dsha.fr hard-blocked)
        HostDiagnostics.Result stopped = HostDiagnostics.perform(HostAction.parse(new String[]{"am", "force-stop", "com.android.phone"}),
                args -> HostDiagnostics.Result.ok(String.join(" ", args)));
        check(stopped.output().equals("am force-stop --user 0 com.android.phone"), "force-stop failed");
    }
}
