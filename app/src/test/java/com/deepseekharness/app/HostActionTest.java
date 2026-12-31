package com.deepseekharness.app;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

/** Standalone assertions for HostAction and HostDiagnostics pass-through mode. */
public final class HostActionTest {
    private static int allowed;
    private static int rejected;

    public static void main(String[] args) {
        // Standard and privileged commands are all passed through (no whitelist/blacklist or self-target block).
        accepted("getprop");
        accepted("getprop", "ro.build.version.release");
        accepted("dumpsys", "-l");
        accepted("logcat", "-d", "-t", "20");
        accepted("logcat", "-c");
        accepted("logcat", "-d", "-f", "/sdcard/x.log");
        accepted("settings", "get", "system", "screen_brightness");
        accepted("settings", "delete", "system", "screen_brightness");
        accepted("pm", "install", "/sdcard/a.apk");
        accepted("pm", "clear", "com.dsha.fr");
        accepted("pm", "uninstall", "com.dsha.fr");
        accepted("am", "force-stop", "com.dsha.fr");
        accepted("cmd", "package", "install", "/sdcard/a.apk");
        accepted("cmd", "lock_settings", "clear");
        accepted("nsenter", "-t", "1", "-m", "/system/bin/sh", "-c", "ls -la /data");
        accepted("input", "tap", "1", "2");
        accepted("screencap", "-p");
        accepted("reboot");

        // Only protocol/format violations are rejected.
        rejected();
        rejected("");
        rejected("dumpsys", "");
        rejected("dumpsys", "battery\nid");
        String[] tooMany = new String[HostAction.MAX_ARGS + 1];
        Arrays.fill(tooMany, "a");
        rejected(tooMany);
        char[] tooLong = new char[HostAction.MAX_TOKEN_LEN + 1];
        Arrays.fill(tooLong, 'x');
        rejected("nsenter", new String(tooLong));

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
        HostAction decoded = HostDiagnostics.decode(encodeJson("[\"nsenter\",\"-t\",\"1\",\"-m\",\"sh\",\"-c\",\"a b'c; $(id)\"]"));
        check(decoded.argv()[6].equals("a b'c; $(id)"), "decode mismatch");
        check(HostDiagnostics.shellQuote("a'b").equals("'a'\\''b'"), "quote mismatch");
        // Long nsenter command (>512 payload chars) decodes cleanly
        StringBuilder longCmd = new StringBuilder("echo ");
        for (int i = 0; i < 600; i++) longCmd.append('x');
        HostAction longAction = HostDiagnostics.decode(encodeJson("[\"nsenter\",\"-t\",\"1\",\"-m\",\"sh\",\"-c\",\"" + longCmd + "\"]"));
        check(longAction.argv()[6].length() == 605, "long nsenter decode mismatch");
        // Malformed JSON payloads rejected
        for (String bad : new String[]{"[]", "[1]", "[\"dumpsys\", \"battery\"]", "[\"dumpsys\",\"a\\nb\"]", "not-json"}) {
            try { HostDiagnostics.decode(encodeJson(bad)); throw new AssertionError("Should reject payload: " + bad); }
            catch (IllegalArgumentException expected) { rejected++; }
        }
        // Pass-through perform() does not rewrite args
        HostDiagnostics.Result pass = HostDiagnostics.perform(HostAction.parse(new String[]{"am", "force-stop", "com.dsha.fr"}),
                args -> HostDiagnostics.Result.ok(String.join(" ", args)));
        check(pass.output().equals("am force-stop com.dsha.fr"), "perform should pass through unchanged");
    }
}
