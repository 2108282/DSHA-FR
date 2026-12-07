package com.deepseekharness.app.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Non-sensitive, historical SSH check results. Never stores credentials or diagnostic output. */
public final class SshCheckState {
    public enum Part { IDENTITY, AUTHENTICATION, ENVIRONMENT }
    public enum Result { UNKNOWN, PASSED, FAILED, UNTRUSTED, CHANGED, NEED_PASSWORD }

    public final String snapshot;
    private final Result[] results;
    private final long[] checkedAt;

    private SshCheckState(String snapshot, Result[] results, long[] checkedAt) {
        this.snapshot = snapshot;
        this.results = results;
        this.checkedAt = checkedAt;
    }

    public static SshCheckState empty(String snapshot) {
        return new SshCheckState(snapshot == null ? "" : snapshot,
                new Result[]{Result.UNKNOWN, Result.UNKNOWN, Result.UNKNOWN}, new long[3]);
    }

    /** Display persisted history without probing current configuration. Never authorizes a connection. */
    public static SshCheckState history(String encoded) {
        if (encoded == null) return empty("");
        String[] fields = encoded.split("\t", -1);
        return fields.length == 8 ? restore(encoded, fields[1]) : empty("");
    }

    /** Active operations compare their current snapshot before recording new results. */
    public static SshCheckState restore(String encoded, String currentSnapshot) {
        SshCheckState blank = empty(currentSnapshot);
        if (currentSnapshot == null || currentSnapshot.isEmpty() || encoded == null) return blank;
        try {
            String[] fields = encoded.split("\\t", -1);
            if (fields.length != 8 || !"1".equals(fields[0]) || !currentSnapshot.equals(fields[1])) return blank;
            Result[] results = new Result[3];
            long[] times = new long[3];
            for (int i = 0; i < 3; i++) {
                results[i] = Result.valueOf(fields[2 + i * 2]);
                times[i] = Long.parseLong(fields[3 + i * 2]);
                if (times[i] < 0 || (results[i] == Result.UNKNOWN) != (times[i] == 0)) return blank;
            }
            return new SshCheckState(currentSnapshot, results, times);
        } catch (RuntimeException invalidRecord) {
            return blank;
        }
    }

    public Result result(Part part) { return results[part.ordinal()]; }
    public long checkedAt(Part part) { return checkedAt[part.ordinal()]; }

    public SshCheckState with(Part part, Result result, long time) {
        Result[] next = results.clone();
        long[] times = checkedAt.clone();
        int index = part.ordinal();
        next[index] = result;
        times[index] = result == Result.UNKNOWN ? 0 : Math.max(1, time);
        // Identity/authentication failure invalidates dependent readiness claims.
        if (part == Part.IDENTITY && result != Result.PASSED) {
            next[1] = Result.UNKNOWN;
            times[1] = 0;
        }
        if ((part == Part.IDENTITY && result != Result.PASSED)
                || (part == Part.AUTHENTICATION && result != Result.PASSED)) {
            next[2] = Result.UNKNOWN;
            times[2] = 0;
        }
        return new SshCheckState(snapshot, next, times);
    }

    public String encode() {
        // Only opaque snapshot, fixed enum names and timestamps enter preferences.
        if (snapshot.isEmpty() || snapshot.indexOf('\t') >= 0 || snapshot.indexOf('\n') >= 0) return "";
        StringBuilder out = new StringBuilder("1\t").append(snapshot);
        for (int i = 0; i < 3; i++) out.append('\t').append(results[i].name()).append('\t').append(checkedAt[i]);
        return out.toString();
    }

    public String summary() {
        StringBuilder out = new StringBuilder("最近检查（历史结果，非实时状态）");
        String[] labels = {"主机身份", "登录认证", "Environment"};
        SimpleDateFormat date = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault());
        for (int i = 0; i < 3; i++) {
            out.append('\n').append(labels[i]).append("：").append(label(results[i]));
            if (checkedAt[i] > 0) out.append(" · ").append(date.format(new Date(checkedAt[i])));
        }
        return out.toString();
    }

    private static String label(Result result) {
        switch (result) {
            case PASSED: return "通过";
            case FAILED: return "未通过";
            case UNTRUSTED: return "尚未信任";
            case CHANGED: return "身份已变化，等待核实";
            case NEED_PASSWORD: return "密钥登录未通过，可验证密码";
            default: return "尚未检查";
        }
    }

    public static String storageKey(String alias) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(alias.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder("host_");
            for (byte value : bytes) out.append(String.format(Locale.ROOT, "%02x", value & 255));
            return out.toString();
        } catch (Exception unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }
}
