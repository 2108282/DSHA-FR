package com.deepseekharness.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Only validated HostAction tuples may reach Android tools. Never execute the displayed text. */
final class HostDiagnostics {
    private static final int MAX_PAYLOAD_LEN = 2048;
    private static final int MAX_STDOUT_BYTES = 1024 * 1024;
    private static final int MAX_STDERR_BYTES = 64 * 1024;

    private HostDiagnostics() {}

    // Wire format: unpadded base64url of a compact JSON array of strings.
    static HostAction decode(String payload) {
        if (payload == null || payload.isEmpty() || payload.length() > MAX_PAYLOAD_LEN
                || !payload.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException();
        }
        byte[] bytes = Base64.getUrlDecoder().decode(payload);
        if (!Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(payload)) {
            throw new IllegalArgumentException();
        }
        String json = new String(bytes, StandardCharsets.UTF_8);
        return HostAction.parse(parseJsonStringArray(json));
    }

    private static String[] parseJsonStringArray(String s) {
        int n = s.length();
        if (n < 4 || s.charAt(0) != '[' || s.charAt(n - 1) != ']') {
            throw new IllegalArgumentException();
        }
        List<String> out = new ArrayList<>();
        int i = 1;
        while (true) {
            if (i >= n - 1 || s.charAt(i) != '"') throw new IllegalArgumentException();
            i++;
            StringBuilder token = new StringBuilder();
            boolean closed = false;
            while (i < n - 1) {
                char c = s.charAt(i++);
                if (c == '"') { closed = true; break; }
                if (c < 0x20 || c == 0x7f) throw new IllegalArgumentException();
                if (c == '\\') {
                    if (i >= n - 1) throw new IllegalArgumentException();
                    char esc = s.charAt(i++);
                    switch (esc) {
                        case '"': case '\\': case '/': token.append(esc); break;
                        case 'u': {
                            if (i + 4 > n - 1) throw new IllegalArgumentException();
                            int code;
                            try { code = Integer.parseInt(s.substring(i, i + 4), 16); }
                            catch (NumberFormatException e) { throw new IllegalArgumentException(); }
                            if (code < 0x20 || code == 0x7f || (code >= 0xD800 && code <= 0xDFFF)) {
                                throw new IllegalArgumentException();
                            }
                            token.append((char) code);
                            i += 4;
                            break;
                        }
                        default: throw new IllegalArgumentException();
                    }
                } else {
                    token.append(c);
                }
            }
            if (!closed || token.length() == 0) throw new IllegalArgumentException();
            out.add(token.toString());
            if (out.size() > 16) throw new IllegalArgumentException();
            if (i == n - 1) break;
            if (s.charAt(i++) != ',') throw new IllegalArgumentException();
        }
        return out.toArray(new String[0]);
    }

    static final class Result {
        final int code;
        final String stdout;
        final String stderr;
        final boolean unknown;

        Result(int code, byte[] stdout, byte[] stderr) {
            this(code, stdout, stderr, false);
        }

        private Result(int code, byte[] stdout, byte[] stderr, boolean unknown) {
            this.unknown = unknown;
            this.code = code;
            this.stdout = Base64.getEncoder().encodeToString(stdout);
            this.stderr = Base64.getEncoder().encodeToString(stderr);
        }

        static Result ok(String message) {
            return new Result(0, (message + "\n").getBytes(StandardCharsets.UTF_8), new byte[0]);
        }

        static Result unknown(String message) {
            return new Result(75, new byte[0], (message + "，请勿重试。\n").getBytes(StandardCharsets.UTF_8), true);
        }

        String output() {
            return code == 0 ? new String(Base64.getDecoder().decode(stdout), StandardCharsets.UTF_8).trim() : "";
        }

        static Result error(int code, String message) {
            return new Result(code, new byte[0], (message + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    private static final class Capture extends Thread {
        private final InputStream stream;
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        boolean complete;
        private final int limit;

        Capture(InputStream stream, int limit) {
            super("dsha-diagnostic-reader");
            this.stream = stream;
            this.limit = limit;
            setDaemon(true);
        }

        @Override public void run() {
            try (InputStream input = stream) {
                byte[] buffer = new byte[4096];
                int n;
                while ((n = input.read(buffer)) != -1) {
                    if (data.size() + n > limit) return;
                    data.write(buffer, 0, n);
                }
                complete = true;
            } catch (IOException ignored) { /* never report partial reads as success */ }
        }
    }

    interface Runner { Result call(String... args); }

    static Result run(HostAction action) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        return perform(action, args -> invoke(deadline, args));
    }

    static Result perform(HostAction action, Runner runner) {
        String[] a = action.argv();
        if (action.kind == HostAction.Kind.FORCE_STOP) {
            return runner.call("am", "force-stop", "--user", "0", a[2]);
        }
        if (a[0].equals("settings") && !a[2].equals("global")) {
            if (!"0".equals(runner.call("am", "get-current-user").output())) {
                return Result.error(126, "仅支持前台为机主（用户 0）时访问该设置");
            }
            String[] pinned = new String[a.length + 2];
            pinned[0] = "settings";
            pinned[1] = "--user";
            pinned[2] = "0";
            System.arraycopy(a, 1, pinned, 3, a.length - 1);
            return runner.call(pinned);
        }
        return runner.call(a);
    }

    static String shellQuote(String token) {
        return "'" + token.replace("'", "'\\''") + "'";
    }

    private static Result invoke(long deadline, String[] args) {
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remaining < 1000) return Result.error(124, "宿主操作超时");
        for (String token : args) {
            if (token == null || token.isEmpty()) throw new IllegalArgumentException();
            for (int i = 0; i < token.length(); i++) {
                char c = token.charAt(i);
                if (c < 0x20 || c == 0x7f) throw new IllegalArgumentException();
            }
        }
        String[] execArgs = args.clone();
        execArgs[0] = "/system/bin/" + execArgs[0];
        ProcessBuilder builder;
        if (execArgs[0].equals("/system/bin/getprop")) {
            builder = new ProcessBuilder(execArgs);
        } else {
            StringBuilder cmdLine = new StringBuilder("exec /system/bin/timeout -s KILL 10");
            for (String token : execArgs) cmdLine.append(' ').append(shellQuote(token));
            builder = new ProcessBuilder("su", "-c", cmdLine.toString());
        }
        Process process = null;
        try {
            process = builder.start();
            process.getOutputStream().close();
            Capture out = new Capture(process.getInputStream(), MAX_STDOUT_BYTES);
            Capture err = new Capture(process.getErrorStream(), MAX_STDERR_BYTES);
            out.start();
            err.start();
            if (!process.waitFor(Math.min(12000, remaining), TimeUnit.MILLISECONDS)) {
                return Result.error(124, "宿主操作超时");
            }
            out.join(500);
            err.join(500);
            if (out.isAlive() || err.isAlive() || !out.complete || !err.complete) {
                return Result.error(125, "输出过长或读取失败");
            }
            return new Result(process.exitValue(), out.data.toByteArray(), err.data.toByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.error(130, "宿主操作中断");
        } catch (IOException | SecurityException e) {
            return Result.error(126, "宿主操作不可用");
        } finally {
            if (process != null) process.destroyForcibly();
        }
    }
}
