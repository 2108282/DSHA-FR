package com.deepseekharness.app.core;

import android.content.Context;
import android.text.TextUtils;
import android.util.Base64;

import org.json.JSONObject;
import org.json.JSONArray;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * SSH 远程主机与本机密钥管理器：
 * 1. 唯一真实源 (Single Source of Truth)：直接读写容器内物理文件 /data/adb/dsha/rootfs/root/.ssh/config；
 * 2. 密码安全托管：伴生物理文件 /data/adb/dsha/rootfs/root/.ssh/passwords.json (600 权限)；
 * 3. 密码以 stdin 传给 helper，再通过 SSH_ASKPASS 注入；留空使用公钥免密；
 * 4. 所有连接先核实主机指纹，使用标准 known_hosts 与严格检查。
 */
public final class SshManager {

    public static final String SSH_CONFIG_PATH = "/data/adb/dsha/rootfs/root/.ssh/config";
    public static final String PUBKEY_PATH = "/data/adb/dsha/rootfs/root/.ssh/id_ed25519.pub";
    public static final String PASSWORDS_JSON_PATH = "/data/adb/dsha/rootfs/root/.ssh/passwords.json";
    public static final String SSH_KEYS_DIR = "/data/adb/dsha/rootfs/root/.ssh/keys";
    public static final String CONTAINER_KEYS_DIR = "/root/.ssh/keys";
    public static final String SSH_ASKPASS_PATH = "/data/adb/dsha/rootfs/root/.ssh/askpass.sh";
    public static final String CONTAINER_ASKPASS = "/root/.ssh/askpass.sh";
    public static final String KNOWN_HOSTS_PATH = "/data/adb/dsha/rootfs/root/.ssh/known_hosts";
    private static final String HELPER_PATH = "/data/adb/dsha/rootfs/root/.ssh/dsha-ssh.py";
    private static final String LINUX_ENV = "/usr/bin/env HOME=/root USER=root LOGNAME=root PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
    private static final String STRICT_OPTIONS = "-o StrictHostKeyChecking=yes -o UserKnownHostsFile=/root/.ssh/known_hosts -o GlobalKnownHostsFile=/dev/null -o UpdateHostKeys=no -o KnownHostsCommand=none -o VerifyHostKeyDNS=no";

    private static volatile SshManager sInstance;
    private final Context context;

    private SshManager(Context context) {
        this.context = context.getApplicationContext();
        ensureConfigFileExists();
    }

    public static SshManager get(Context context) {
        if (sInstance == null) {
            synchronized (SshManager.class) {
                if (sInstance == null) {
                    sInstance = new SshManager(context);
                }
            }
        }
        return sInstance;
    }

    /** 远程主机对象数据结构 */
    public static class HostProfile {
        public String name;
        public String host;
        public int port;
        public String user;
        public String identityFile; // 专属私钥文件路径 (可选)
        public String password;     // 登录密码 (可选)

        public HostProfile(String name, String host, int port, String user) {
            this(name, host, port, user, null, null);
        }

        public HostProfile(String name, String host, int port, String user, String identityFile, String password) {
            this.name = name;
            this.host = host;
            this.port = port <= 0 ? 22 : port;
            this.user = TextUtils.isEmpty(user) ? "root" : user;
            this.identityFile = identityFile != null ? identityFile.trim() : "";
            this.password = password != null ? password : "";
        }

        public boolean hasPassword() {
            return !TextUtils.isEmpty(password);
        }

        public String getSshCommand() {
            if (!validateHost(this).isEmpty()) return "";
            return LINUX_ENV + " /usr/bin/ssh " + STRICT_OPTIONS + " -- " + shellQuote(name);
        }
    }

    /** 不允许配置指令、通配符或 shell 语法，中文别名可正常保存。 */
    public static String validateHost(HostProfile h) {
        if (h == null) return "目标主机配置无效";
        if (!validAlias(h.name)) return "主机别名不得为空或包含空白、通配符与命令字符";
        if (h.host == null || !h.host.matches("[A-Za-z0-9_.:\\[\\]-]+") || h.host.startsWith("-")) return "主机地址无效";
        if (h.port < 1 || h.port > 65535) return "端口必须在 1–65535 之间";
        if (h.user == null || !h.user.matches("[A-Za-z0-9_.-]+") || h.user.startsWith("-")) return "用户名无效";
        if (h.identityFile != null && (h.identityFile.matches("(?s).*[\\r\\n\\u0000'\"`;$|&<>\\\\].*") || (!h.identityFile.isEmpty() && !h.identityFile.startsWith("/")))) return "私钥路径必须是安全的绝对路径";
        return "";
    }

    private static boolean validAlias(String name) {
        return name != null && !name.isEmpty() && !name.startsWith("-")
                && !name.matches("(?s).*[\\s\\p{Cntrl}*?!,\\\\/\"'`;$|&<>\\[\\]{}()].*");
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    /** 只有 inspect 返回的原始对象可交给 confirm；私有字段不允许 UI 构造候选。 */
    public static final class HostTrust {
        public final String state;
        public final String oldFingerprints;
        public final String newFingerprints;
        public final String message;
        private final JSONObject candidate;
        private final String profile;
        private HostTrust(JSONObject data, String profile) {
            this.state = data.optString("state", "error");
            this.oldFingerprints = fingerprints(data.optJSONArray("oldFingerprints"));
            this.newFingerprints = fingerprints(data.optJSONArray("newFingerprints"));
            this.message = data.optString("message", "主机指纹检查失败");
            this.candidate = data;
            this.profile = profile;
        }
        private static String fingerprints(JSONArray values) {
            if (values == null) return "";
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < values.length(); i++) {
                if (out.length() > 0) out.append('\n');
                out.append(values.optString(i));
            }
            return out.toString();
        }
    }

    public HostTrust inspectHostTrust(HostProfile host) {
        String error = validateHost(host);
        JSONObject response = error.isEmpty() ? invokeHelper("inspect", hostJson(host)) : errorJson(error);
        return new HostTrust(response, host == null ? "" : hostJson(host).toString());
    }

    /** Local state invalidation only. This token never grants host trust. */
    public String readCheckSnapshot(HostProfile host) {
        if (!validateHost(host).isEmpty()) return "";
        return invokeHelper("check-snapshot", hostJsonWithPassword(host)).optString("snapshot", "");
    }

    public TestResult confirmHostTrust(HostProfile host, HostTrust trust) {
        String error = validateHost(host);
        if (!error.isEmpty()) return new TestResult(TestResult.CODE_FAILED, error);
        if (trust == null || !("unknown".equals(trust.state) || "changed".equals(trust.state))
                || !trust.profile.equals(hostJson(host).toString())) return new TestResult(TestResult.CODE_FAILED, "主机或待确认候选已变化，请重新检查指纹");
        try {
            JSONObject payload = new JSONObject(trust.candidate.toString());
            payload.put("host", host.host).put("port", host.port).put("alias", host.name).put("user", host.user);
            JSONObject out = invokeHelper("confirm", payload);
            return new TestResult(out.optBoolean("ok", false) ? TestResult.CODE_SUCCESS : TestResult.CODE_FAILED, out.optString("message", "保存主机指纹失败"));
        } catch (Exception e) { return new TestResult(TestResult.CODE_FAILED, "保存主机指纹失败"); }
    }

    private void ensureConfigFileExists() {
        execRoot("mkdir -p " + SSH_KEYS_DIR + " && chmod 700 /data/adb/dsha/rootfs/root/.ssh && chmod 700 " + SSH_KEYS_DIR);
        String check = execRoot("test -f " + SSH_CONFIG_PATH + " && echo 1 || echo 0").trim();
        if (!"1".equals(check)) {
            execRoot("printf '%s\\n' '# DSHA 外部连接配置文件' > " + SSH_CONFIG_PATH + " && chmod 600 " + SSH_CONFIG_PATH);
        }
        String checkPwd = execRoot("test -f " + PASSWORDS_JSON_PATH + " && echo 1 || echo 0").trim();
        if (!"1".equals(checkPwd)) {
            execRoot("echo '{}' > " + PASSWORDS_JSON_PATH + " && chmod 600 " + PASSWORDS_JSON_PATH);
        }
        // 实际连接前由受信 helper 原子覆盖固定 askpass 模板。
    }

    /**
     * 读取本机的 Ed25519 公钥内容 (直接读取物理文件)
     */
    public String getPublicKey() {
        String out = execRoot("cat " + PUBKEY_PATH + " 2>/dev/null").trim();
        if (out.startsWith("ssh-ed25519") || out.startsWith("ssh-rsa")) {
            return out;
        }
        return "";
    }

    /**
     * 生成或重新生成本机 Ed25519 密钥对
     */
    public boolean generateKeyPair() {
        String cmd = "chroot /data/adb/dsha/rootfs " + LINUX_ENV + " /bin/bash -c '"
                + "mkdir -p /root/.ssh && chmod 700 /root/.ssh; "
                + "rm -f /root/.ssh/id_ed25519 /root/.ssh/id_ed25519.pub; "
                + "/usr/bin/ssh-keygen -t ed25519 -N \"\" -f /root/.ssh/id_ed25519 -C \"dsha-phone\"'";
        execRoot(cmd);
        return !TextUtils.isEmpty(getPublicKey());
    }

    /**
     * 使用已存密码自动向远程主机推送本机公钥
     */
    public String pushPublicKeyToHost(HostProfile host) {
        return pushPublicKeyToHost(host, null);
    }

    /**
     * 向远程主机推送本机公钥 (自适应兼容 Linux 与 Windows OpenSSH)
     */
    public String pushPublicKeyToHost(HostProfile host, String overridePassword) {
        return connectionOperation("push", host, overridePassword).message;
    }

    /**
     * SSH 连通性测试返回结果
     */
    public static class TestResult {
        public static final int CODE_SUCCESS = 0;
        public static final int CODE_NEED_PASSWORD = 1;
        public static final int CODE_AUTH_FAILED = 2;
        public static final int CODE_REFUSED = 3;
        public static final int CODE_TIMEOUT = 4;
        public static final int CODE_FAILED = 5;

        public final int code;
        public final String message;

        public TestResult(int code, String message) {
            this.code = code;
            this.message = message;
        }

        public boolean isSuccess() {
            return code == CODE_SUCCESS;
        }

        public boolean isNeedPassword() {
            return code == CODE_NEED_PASSWORD;
        }
    }

    /**
     * 测试与远程主机的 SSH 连通性 (采用 OpenSSH 原生 SSH_ASKPASS 注入，完全规避 PTY 与伪终端依赖)
     * @param host 目标主机配置
     * @param overridePassword 可选传入的临时密码（若为 null 则使用 host 自身保存的密码或公钥免密）
     */
    public TestResult testConnection(HostProfile host, String overridePassword) {
        return connectionOperation("test", host, overridePassword);
    }

    public TestResult testConnection(HostProfile host) {
        return testConnection(host, null);
    }

    public TestResult testKeyConnection(HostProfile host) {
        return connectionOperation("key-test", host, "");
    }

    /** 仅诊断，不安装或修改远程系统。Environment 只支持公钥免密的 POSIX 主机。 */
    public TestResult checkEnvironment(HostProfile host) {
        return connectionOperation("environment", host, "");
    }

    private TestResult connectionOperation(String mode, HostProfile host, String password) {
        String error = validateHost(host);
        if (!error.isEmpty()) return new TestResult(TestResult.CODE_FAILED, error);
        JSONObject payload = hostJson(host);
        try { payload.put("password", password != null ? password : host.password); }
        catch (Exception ignored) { return new TestResult(TestResult.CODE_FAILED, "目标主机配置无效"); }
        JSONObject response = invokeHelper(mode, payload);
        return new TestResult(response.optInt("code", TestResult.CODE_FAILED), response.optString("message", "SSH 操作失败"));
    }

    /**
     * 从物理文件 ~/.ssh/config 全量解析所有已保存的远程主机列表
     */
    public synchronized List<HostProfile> getSavedHosts() {
        List<HostProfile> hosts = new ArrayList<>();
        JSONArray data = invokeHelper("config-get", new JSONObject()).optJSONArray("hosts");
        if (data == null) return hosts;
        for (int i = 0; i < data.length(); i++) {
            JSONObject h = data.optJSONObject(i);
            if (h == null) continue;
            hosts.add(new HostProfile(h.optString("name"), h.optString("host"),
                    h.optInt("port", 22), h.optString("user", "root"),
                    h.optString("identityFile"), h.optString("password")));
        }
        return hosts;
    }

    /** Raw UTF-8 config only; no passwords or private keys are loaded. */
    public static final class ConfigSnapshot {
        public final String content;
        public final String snapshot;
        public final String error;

        private ConfigSnapshot(String content, String snapshot, String error) {
            this.content = content;
            this.snapshot = snapshot;
            this.error = error;
        }
    }

    public synchronized ConfigSnapshot readConfigSnapshot() {
        JSONObject out = invokeHelper("config-read", new JSONObject());
        if (!out.optBoolean("ok", false)) {
            return new ConfigSnapshot("", "", out.optString("error", out.optString("message", "读取 SSH 配置失败")));
        }
        return new ConfigSnapshot(out.optString("content"), out.optString("snapshot"), "");
    }

    /** CAS save; validation rejects Match exec and does not expand Include. */
    public synchronized TestResult saveConfigIfUnchanged(ConfigSnapshot expected, String text) {
        if (expected == null || !expected.error.isEmpty() || expected.snapshot.isEmpty() || text == null) {
            return new TestResult(TestResult.CODE_FAILED, "缺少有效配置快照，请重新读取");
        }
        JSONObject request = new JSONObject();
        try { request.put("snapshot", expected.snapshot).put("content", text); }
        catch (Exception ignored) { return new TestResult(TestResult.CODE_FAILED, "SSH 配置内容无效"); }
        JSONObject out = invokeHelper("config-write", request);
        return new TestResult(out.optBoolean("ok", false) ? TestResult.CODE_SUCCESS : TestResult.CODE_FAILED,
                out.optString("message", "保存 SSH 配置失败"));
    }

    /**
     * 保存或更新远程主机配置 (直接回写物理文件 ~/.ssh/config 与 passwords.json)
     */
    public synchronized boolean saveHost(HostProfile host) {
        if (!validateHost(host).isEmpty()) return false;
        JSONObject out = invokeHelper("config-update", hostJsonWithPassword(host));
        return out.optBoolean("ok", false);
    }

    /** 密码测试在后台执行后，仅在原主机快照仍存在且未修改时写回。 */
    public synchronized boolean savePasswordIfUnchanged(HostProfile expected, String password) {
        if (!validateHost(expected).isEmpty()) return false;
        for (HostProfile current : getSavedHosts()) {
            if (Objects.equals(current.name, expected.name)
                    && Objects.equals(current.host, expected.host) && current.port == expected.port
                    && Objects.equals(current.user, expected.user)
                    && Objects.equals(current.identityFile, expected.identityFile)
                    && Objects.equals(current.password, expected.password)) {
                JSONObject request = hostJsonWithPassword(expected);
                try { request.put("newPassword", password == null ? "" : password); }
                catch (Exception ignored) { return false; }
                return invokeHelper("password-update", request).optBoolean("ok", false);
            }
        }
        return false;
    }

    public synchronized void deleteHost(String hostName) {
        if (!validAlias(hostName)) return;
        JSONObject request = new JSONObject();
        try { request.put("name", hostName); }
        catch (Exception ignored) { return; }
        invokeHelper("config-delete", request);
    }

    /**
     * 生成安全的主机私钥文件名
     */
    public static String getSafeKeyFileName(String hostName) {
        // Hash the full Unicode alias to avoid two Chinese names overwriting
        // each other's managed private key after ASCII sanitisation.
        String name = hostName == null ? "" : hostName;
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(name.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder("id_");
            for (byte b : digest) hex.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
            return hex.toString();
        } catch (Exception ignored) { return "id_" + java.util.UUID.randomUUID().toString(); }
    }

    /** 私钥只经 stdin 传入；helper 原子落盘，不在 argv 中暴露密钥内容。 */
    public synchronized String saveCustomPrivateKey(String hostName, String keyContent) {
        if (TextUtils.isEmpty(keyContent)) return "";
        return importPrivateKeyFromBytes(hostName, (keyContent.trim() + "\n").getBytes(StandardCharsets.UTF_8));
    }

    public synchronized String importPrivateKeyFromBytes(String hostName, byte[] keyBytes) {
        if (!validAlias(hostName) || keyBytes == null || keyBytes.length == 0) return "";
        JSONObject payload = new JSONObject();
        try {
            payload.put("name", hostName).put("fileName", getSafeKeyFileName(hostName))
                    .put("key", Base64.encodeToString(keyBytes, Base64.NO_WRAP));
        } catch (Exception ignored) { return ""; }
        return invokeHelper("key-import", payload).optString("path", "");
    }

    private static JSONObject hostJson(HostProfile host) {
        JSONObject value = new JSONObject();
        if (host != null) try {
            value.put("name", host.name).put("alias", host.name).put("host", host.host)
                    .put("port", host.port).put("user", host.user)
                    .put("identityFile", host.identityFile == null ? "" : host.identityFile);
        } catch (Exception ignored) { }
        return value;
    }

    private static JSONObject hostJsonWithPassword(HostProfile host) {
        JSONObject value = hostJson(host);
        try { value.put("password", host.password == null ? "" : host.password); }
        catch (Exception ignored) { }
        return value;
    }

    private static JSONObject errorJson(String message) {
        JSONObject value = new JSONObject();
        try { value.put("state", "error").put("ok", false).put("message", message); }
        catch (Exception ignored) { }
        return value;
    }

    /** 所有可变用户数据通过 stdin 进入 Python，密码不出现在 su/chroot argv。 */
    private synchronized JSONObject invokeHelper(String mode, JSONObject payload) {
        Process process = null;
        try {
            byte[] trusted;
            try (InputStream input = context.getAssets().open("dsha-ssh.py")) {
                trusted = readBytes(input);
            }
            String encoded = Base64.encodeToString(trusted, Base64.NO_WRAP);
            // APK asset 是唯一执行脚本来源，不能执行备份恢复出来的任意脚本。
            String deploy = "mkdir -p " + SSH_KEYS_DIR + " && chmod 700 " + SSH_KEYS_DIR
                    + " /data/adb/dsha/rootfs/root/.ssh && stage=$(mktemp /data/adb/dsha/rootfs/root/.ssh/.dsha-ssh-XXXXXX)"
                    + " && printf '%s' " + shellQuote(encoded) + " | base64 -d > \"$stage\""
                    + " && chmod 700 \"$stage\" && mv -f \"$stage\" " + HELPER_PATH
                    + " && chroot /data/adb/dsha/rootfs " + LINUX_ENV + " /usr/bin/python3 /root/.ssh/dsha-ssh.py " + shellQuote(mode);
            process = new ProcessBuilder("su", "-c", deploy).redirectErrorStream(true).start();
            try (OutputStream input = process.getOutputStream()) {
                input.write(payload.toString().getBytes(StandardCharsets.UTF_8));
                input.write('\n');
            }
            String output;
            try (InputStream stream = process.getInputStream()) {
                output = new String(readBytes(stream), StandardCharsets.UTF_8).trim();
            }
            process.waitFor();
            // Never echo raw stderr or malformed helper output: it could include
            // terminal banners, remote commands or confidential user input.
            if (output.startsWith("{")) return new JSONObject(output);
            return errorJson("SSH 工具执行失败，请检查 Root 与 Python/OpenSSH 是否可用");
        } catch (Exception e) {
            return errorJson("SSH 工具不可用，请检查 Root 与容器运行状态");
        } finally {
            if (process != null) process.destroy();
        }
    }

    private static byte[] readBytes(InputStream input) throws java.io.IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        return output.toByteArray();
    }

    public String execRoot(String cmd) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append(line);
                }
            }
            p.waitFor();
        } catch (Throwable e) {
            return "";
        }
        return sb.toString();
    }
}
