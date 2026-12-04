package com.deepseekharness.app.util;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;

public class PluginActivationProtocolTest {
    private static String reply(String application, boolean changed, String extra) {
        return "{\"type\":\"server-response\",\"rpcId\":\"r1\",\"result\":{\"ok\":true,\"value\":{"
                + "\"stage\":\"enable\",\"target\":\"dsh-demo\",\"enabled\":true,\"changed\":" + changed
                + ",\"application\":\"" + application + "\"" + extra + "}}}";
    }

    @Test public void appliedDoesNotDependOnDiskChanged() throws Exception {
        PluginActivationProtocol.Outcome result = PluginActivationProtocol.response(reply("applied", false, ""), "r1", "dsh-demo");
        assertEquals("applied", result.application);
        assertTrue(result.message.contains("已启用"));
        assertFalse(PluginActivationProtocol.response(reply("failed", true, ""), "r1", "dsh-demo").message.contains("已启用"));
    }

    @Test public void restartReasonAndDiagnosticsArePreservedAndRedacted() throws Exception {
        String message = PluginActivationProtocol.response(reply("restart-required", true,
                ",\"restartReason\":\"host-module\",\"warnings\":[\"https://example.org/?token=secret123\"]"), "r1", "dsh-demo").message;
        assertTrue(message.contains("需重启 DSH"));
        assertTrue(message.contains("宿主模块"));
        assertFalse(message.contains("secret123"));
        String failure = PluginActivationProtocol.response(reply("failed", true,
                ",\"error\":{\"code\":\"incompatible-version\",\"diagnostic\":\"password=secret123\"}"), "r1", "dsh-demo").message;
        assertTrue(failure.contains("incompatible-version"));
        assertFalse(failure.contains("secret123"));
    }

    @Test public void rejectsAmbiguousOrWrongReceipts() {
        expectUnknown(reply("applied", false, "").replace("r1", "other"));
        expectUnknown(reply("applied", false, "").replace("dsh-demo", "other"));
        expectUnknown(reply("applied", false, "").replace("\"enabled\":true", "\"enabled\":false"));
        expectUnknown(reply("applied", false, "").replace("\"ok\":true", "\"ok\":\"true\""));
        expectUnknown(reply("unknown", true, ""));
        expectUnknown("{\"type\":\"server-response\",\"rpcId\":\"r1\",\"result\":{\"ok\":false,\"error\":{\"code\":\"gateway/internal\"}}}");
        expectUnknown("{}");
        expectUnknown("not json");
    }

    @Test public void handlesOverriddenAndCancelledWithoutCallingThemApplied() throws Exception {
        assertTrue(PluginActivationProtocol.response(reply("overridden", true, ""), "r1", "dsh-demo").message.contains("覆盖"));
        assertTrue(PluginActivationProtocol.response(reply("cancelled", false, ""), "r1", "dsh-demo").message.contains("取消"));
    }

    @Test public void originIsRestrictedToCurrentLoopbackService() throws Exception {
        String token = "a".repeat(43);
        assertEquals("http://127.0.0.1:3088", PluginActivationProtocol.localBase("http://127.0.0.1:3088/?token=" + token, 3088));
        for (String url : new String[] {"http://localhost:3088/?token=" + token,
                "https://127.0.0.1:3088/?token=" + token, "http://127.0.0.1:3080/?token=" + token,
                "http://user@127.0.0.1:3088/?token=" + token, "http://127.0.0.1:3088/?token=" + token + "#frag",
                "http://127.0.0.1:3088/api?token=" + token, "http://127.0.0.1:3088/?token=" + token + "&x=1"}) {
            try { PluginActivationProtocol.localBase(url, 3088); fail(url); }
            catch (IOException expected) { }
        }
    }

    @Test public void requestUsesOfficialNamedArgumentsAndValidatesPackageNames() {
        JsonObject request = JsonParser.parseString(PluginActivationProtocol.request("r1", "@scope/plugin")).getAsJsonObject();
        assertEquals("pluginManager/setBundleEnabled", request.get("method").getAsString());
        JsonObject args = request.getAsJsonObject("payload").getAsJsonObject("args");
        assertEquals("@scope/plugin", args.get("name").getAsString());
        assertTrue(args.get("enabled").getAsBoolean());
        assertTrue(PluginActivationProtocol.validName("@scope/plugin"));
        assertFalse(PluginActivationProtocol.validName("file:/tmp/plugin"));
        assertFalse(PluginActivationProtocol.validName("../plugin"));
        assertFalse(PluginActivationProtocol.validName("plugin\nother"));
    }

    private static void expectUnknown(String reply) {
        try { PluginActivationProtocol.response(reply, "r1", "dsh-demo"); fail("必须拒绝未知回执"); }
        catch (IOException expected) { }
    }
}
