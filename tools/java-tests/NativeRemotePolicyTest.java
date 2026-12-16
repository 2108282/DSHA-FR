import com.deepseekharness.app.util.DshNavigationPolicy;
import com.deepseekharness.app.util.LanAddressPolicy;
import com.deepseekharness.app.util.LanStartPolicy;
import com.deepseekharness.app.util.RemoteConnectionPolicy;
import java.util.Arrays;
import java.util.Collections;

/** Dependency-free regression tests; run with tools/test-native-remote.py. */
public final class NativeRemotePolicyTest {
    private static int assertions;

    private static void check(boolean condition) {
        assertions++;
        if (!condition) throw new AssertionError("policy assertion " + assertions);
    }

    private static LanAddressPolicy.Candidate address(String name, String ip) {
        return new LanAddressPolicy.Candidate(name, ip, false);
    }

    public static void main(String[] args) {
        String base = "https://DSH.example:8443/dsh/?token=legal-other-dsh-token";
        for (String target : new String[] {"https://dsh.example:8443/dsh/", "/dsh/login",
                "https://dsh.example:8443/dsh/pair?returnTo=%2Fdsh%2F", "#session", "login",
                "/dsh", "/dsh/chat?token=another-legal-token"}) {
            check(DshNavigationPolicy.isInternal(base, target));
        }
        for (String target : new String[] {"http://dsh.example:8443/dsh/", "https://dsh.example/dsh/",
                "https://dsh.example:8444/dsh/", "https://dsh.example.evil:8443/dsh/",
                "https://user@dsh.example:8443/dsh/", "//evil.example/dsh/", "/dsh-other/",
                "/login", "/dsh/../../outside", "/dsh/%2e%2e/outside", "/dsh%2fescape/",
                "/dsh/%5cescape", "/dsh//escape", "/dsh;escape/", "javascript:alert(1)",
                "file:///dsh/", "http://[malformed", "https://dsh.example:8443\\@evil/dsh/"}) {
            check(!DshNavigationPolicy.isInternal(base, target));
        }
        check(DshNavigationPolicy.isInternal("http://host/", "http://host:80/login"));
        check(DshNavigationPolicy.isInternal("https://host/", "https://host:443/login"));
        check(!DshNavigationPolicy.isInternal("http://host/", "http://host:81/login"));
        check(!DshNavigationPolicy.isInternal("http://127.0.0.1:3080/", "http://127.0.0.1:3095/"));
        check(!DshNavigationPolicy.isInternal("http://127.0.0.1:3080/", "https://127.0.0.1:3080/"));
        check(!DshNavigationPolicy.isInternal(null, "/"));
        check(!DshNavigationPolicy.isInternal(base, null));
        check(!DshNavigationPolicy.isInternal("https://host:0/", "https://host:0/"));
        check(DshNavigationPolicy.isInternal("http://[::1]:3081/", "http://[::1]:3081/pair"));
        check("/dsh/".equals(DshNavigationPolicy.homePath(base)));
        check("/dsh/".equals(DshNavigationPolicy.homePath("https://host/dsh?token=secret")));
        check("/".equals(DshNavigationPolicy.homePath("http://192.168.1.2:3081/?token=old")));

        check("192.168.1.2".equals(LanAddressPolicy.select(Arrays.asList(
                address("rmnet_data0", "10.1.1.1"), address("eth0", "10.3.3.3"),
                address("radio0", "172.16.1.1"), address("wlan0", "192.168.1.20"),
                address("wlan0", "192.168.1.2"), address("wlan1", "10.1.1.2")))));
        check("10.2.2.2".equals(LanAddressPolicy.select(Arrays.asList(
                address("wlan0", "10.3.3.3"), address("wifi0", "10.2.2.2")))));
        for (String ip : new String[] {"172.15.1.1", "172.32.1.1", "172.99.1.1", "192.169.1.1",
                "127.0.0.1", "169.254.2.3", "8.8.8.8", "10.0.0.256", "010.1.1.1", "::1"}) {
            check(LanAddressPolicy.select(Collections.singletonList(address("wlan0", ip))) == null);
        }
        for (String ip : new String[] {"10.0.0.1", "172.16.0.1", "172.31.255.254", "192.168.0.1"}) {
            check(ip.equals(LanAddressPolicy.select(Collections.singletonList(address("eth0", ip)))));
        }
        for (String name : new String[] {"rmnet0", "tun0", "wg0", "ap0", "usb0", "lo"}) {
            check(LanAddressPolicy.select(Collections.singletonList(address(name, "10.1.1.1"))) == null);
        }
        check(LanAddressPolicy.select(Collections.singletonList(
                new LanAddressPolicy.Candidate("wlan0", "10.1.1.1", true))) == null);
        check("10.1.1.1".equals(LanAddressPolicy.select(Arrays.asList(
                address("radio0", "10.2.2.2"), address("eth0", "10.1.1.1")))));

        check(RemoteConnectionPolicy.message(401).contains("尚未登录或配对"));
        check(!RemoteConnectionPolicy.message(401).contains("成功"));
        check(RemoteConnectionPolicy.message(403).contains("拒绝"));
        check(RemoteConnectionPolicy.message(403).contains("可信 Host"));
        check(!RemoteConnectionPolicy.message(403).contains("Token"));
        check(RemoteConnectionPolicy.message(200).contains("登录状态请以页面为准"));
        check(RemoteConnectionPolicy.message(302).contains("重定向"));
        check(RemoteConnectionPolicy.message(404).contains("错误"));
        check(RemoteConnectionPolicy.message(500).contains("错误"));

        check(LanStartPolicy.failureMessage(0, "STATUS:RUNNING\n").isEmpty());
        check(LanStartPolicy.failureMessage(0, "STATUS:RESTART_REQUIRED\n").contains("重启一次"));
        check(LanStartPolicy.failureMessage(1, "noise\nSTATUS:NO_LAN_ADDRESS\r\n").contains("WiFi"));
        check(LanStartPolicy.failureMessage(1, "STATUS:CORE_NOT_RUNNING\n").contains("先启动"));
        check(!LanStartPolicy.failureMessage(0, "STATUS:FAILED\n").isEmpty());
        check(!LanStartPolicy.failureMessage(1, "arbitrary secret output").contains("secret"));
        System.out.println("NativeRemotePolicyTest: " + assertions + " assertions passed");
    }
}
