package com.deepseekharness.app;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Validated host command tuples. Parse before approval and again before execution. */
final class HostAction {
    private static final int MAX_ARGS = 16;
    private static final int MAX_TOKEN_LEN = 256;

    private static final Set<String> DANGEROUS_TOKENS = new HashSet<>(Arrays.asList(
            "reboot", "shutdown", "poweroff", "halt", "recovery", "bootloader",
            "factory-reset", "factory_reset", "wipe", "format", "mkfs", "fdisk", "dd"));

    private static final Set<String> BLOCKED_CMD_SERVICES = new HashSet<>(Arrays.asList(
            "lock_settings", "device_policy", "vold", "recovery", "update_engine",
            "apexservice", "mount", "installd", "shell", "su", "magisk"));

    private static final Set<String> PM_READ_SUBS = new HashSet<>(Arrays.asList(
            "list", "path", "dump", "resolve-activity", "query-activities",
            "query-services", "query-receivers", "get-install-location",
            "get-max-users", "features", "libraries", "permission-groups",
            "permissions", "users"));

    private static final Set<String> PM_MANAGE_SUBS = new HashSet<>(Arrays.asList(
            "enable", "disable", "disable-user", "unhide", "clear",
            "grant", "revoke", "uninstall", "trim-caches"));

    private static final Set<String> AM_READ_SUBS = new HashSet<>(Arrays.asList(
            "get-current-user", "stack", "task", "display", "compat",
            "get-uid-state", "get-config", "list", "to-uri", "to-intent-uri"));

    private static final Set<String> AM_ACTION_SUBS = new HashSet<>(Arrays.asList(
            "force-stop", "kill", "start", "start-activity",
            "start-service", "start-foreground-service", "broadcast"));

    enum Kind { READ, SETTINGS_PUT, FORCE_STOP, MANAGE }

    final Kind kind;
    private final String[] argv;

    private HostAction(Kind kind, String... argv) {
        this.kind = kind;
        this.argv = argv;
    }

    static HostAction parse(String[] input) {
        if (input == null || input.length < 1 || input.length > MAX_ARGS) {
            throw new IllegalArgumentException("Unsupported host action");
        }
        String[] a = input.clone();
        for (String token : a) {
            if (!isSafeToken(token)) {
                throw new IllegalArgumentException("Invalid host action token");
            }
        }
        String cmd = a[0];
        switch (cmd) {
            case "getprop":
                if (a.length == 1 || (a.length == 2 && a[1].matches("[A-Za-z0-9._-]+"))) {
                    return new HostAction(Kind.READ, a);
                }
                break;
            case "dumpsys":
                if (a.length >= 2 && (a[1].equals("-l") || a[1].matches("[A-Za-z0-9._-]+"))) {
                    return new HostAction(Kind.READ, a);
                }
                break;
            case "logcat": {
                boolean dump = false;
                for (int i = 1; i < a.length; i++) {
                    String t = a[i];
                    if (t.equals("-d") || t.equals("--dump")) dump = true;
                    else if (t.equals("-c") || t.equals("--clear") || t.equals("-f") || t.equals("--file")
                            || t.startsWith("-f") || t.startsWith("--file=")) {
                        throw new IllegalArgumentException("Unsupported logcat flag");
                    } else if (t.startsWith("-") && !t.startsWith("--") && t.length() > 2 && !t.startsWith("-b")
                            && !t.startsWith("-v") && !t.startsWith("-t") && !t.startsWith("-T") && !t.startsWith("-m")) {
                        if (t.indexOf('c') >= 0 || t.indexOf('f') >= 0) {
                            throw new IllegalArgumentException("Unsupported logcat flag");
                        }
                        if (t.indexOf('d') >= 0) dump = true;
                    }
                }
                if (dump) return new HostAction(Kind.READ, a);
                break;
            }
            case "settings":
                if (a.length == 3 && a[1].equals("list") && isNamespace(a[2])) {
                    return new HostAction(Kind.READ, a);
                }
                if (a.length == 4 && a[1].equals("get") && isNamespace(a[2]) && a[3].matches("[A-Za-z0-9._-]+")) {
                    return new HostAction(Kind.READ, a);
                }
                if (a.length == 5 && a[1].equals("put") && isNamespace(a[2]) && a[3].matches("[A-Za-z0-9._-]+")) {
                    return new HostAction(Kind.SETTINGS_PUT, a);
                }
                break;
            case "pm":
                if (a.length >= 2) {
                    String sub = a[1];
                    if (PM_READ_SUBS.contains(sub)) return new HostAction(Kind.READ, a);
                    if (PM_MANAGE_SUBS.contains(sub)) {
                        rejectSelfTarget(a, 2);
                        return new HostAction(Kind.MANAGE, a);
                    }
                }
                break;
            case "am":
                if (a.length >= 2) {
                    String sub = a[1];
                    if (AM_READ_SUBS.contains(sub)) return new HostAction(Kind.READ, a);
                    if (sub.equals("force-stop") && a.length == 3 && isPackageName(a[2])) {
                        rejectSelfTarget(a, 2);
                        return new HostAction(Kind.FORCE_STOP, a);
                    }
                    if (AM_ACTION_SUBS.contains(sub) && !sub.equals("force-stop")) {
                        rejectDangerousTokens(a, 1);
                        if (sub.equals("kill")) rejectSelfTarget(a, 2);
                        return new HostAction(Kind.MANAGE, a);
                    }
                }
                break;
            case "cmd":
                if (a.length >= 2 && a[1].matches("[A-Za-z0-9._-]+") && !BLOCKED_CMD_SERVICES.contains(a[1])) {
                    rejectDangerousTokens(a, 1);
                    if (a[1].equals("package") && a.length >= 3 && PM_MANAGE_SUBS.contains(a[2])) {
                        rejectSelfTarget(a, 3);
                    }
                    if (a[1].equals("activity") && a.length >= 3 && (a[2].equals("force-stop") || a[2].equals("kill"))) {
                        rejectSelfTarget(a, 3);
                    }
                    if (a[1].equals("package") && a.length >= 3 && (a[2].equals("install") || a[2].startsWith("install-"))) {
                        throw new IllegalArgumentException("Unsupported cmd package install");
                    }
                    return new HostAction(Kind.MANAGE, a);
                }
                break;
            default:
                break;
        }
        throw new IllegalArgumentException("Unsupported host action");
    }

    private static boolean isSafeToken(String token) {
        if (token == null || token.isEmpty() || token.length() > MAX_TOKEN_LEN) return false;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c < 0x20 || c == 0x7f) return false;
        }
        return true;
    }

    private static boolean isNamespace(String ns) {
        return ns.equals("system") || ns.equals("secure") || ns.equals("global");
    }

    private static boolean isPackageName(String pkg) {
        return pkg.matches("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+");
    }

    private static void rejectDangerousTokens(String[] argv, int from) {
        for (int i = from; i < argv.length; i++) {
            String lower = argv[i].toLowerCase(java.util.Locale.ROOT);
            if (DANGEROUS_TOKENS.contains(lower)) {
                throw new IllegalArgumentException("Forbidden host action");
            }
        }
    }

    private static void rejectSelfTarget(String[] argv, int from) {
        for (int i = from; i < argv.length; i++) {
            String t = argv[i];
            if (t.equals("com.dsha.fr") || t.startsWith("com.dsha.fr/") || t.startsWith("com.dsha.fr:")) {
                throw new IllegalArgumentException("Cannot target DSHA itself");
            }
        }
    }

    String[] argv() { return argv.clone(); }

    String display() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < argv.length; i++) {
            if (i > 0) sb.append(' ');
            String t = argv[i];
            if (t.matches("[A-Za-z0-9._/:=,+-]+")) sb.append(t);
            else sb.append('\'').append(t.replace("'", "'\\''")).append('\'');
        }
        return sb.toString();
    }
}
