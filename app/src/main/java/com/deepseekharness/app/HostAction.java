package com.deepseekharness.app;

/** Validated host command tuple. Parse before approval and again before execution. */
final class HostAction {
    static final int MAX_ARGS = 128;
    static final int MAX_TOKEN_LEN = 8192;

    private final String[] argv;

    private HostAction(String... argv) {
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
        return new HostAction(a);
    }

    private static boolean isSafeToken(String token) {
        if (token == null || token.isEmpty() || token.length() > MAX_TOKEN_LEN) return false;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c < 0x20 || c == 0x7f) return false;
        }
        return true;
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
