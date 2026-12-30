#!/usr/bin/env python3
"""Local source/Java regressions. No APK build, root, runtime changes, network, or dependencies."""
from pathlib import Path
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / "app/src/main/java/com/deepseekharness/app"


def source(path):
    return (MAIN / path).read_text(encoding="utf-8")


def block(text, marker):
    start = text.index(marker)
    opening = text.index("{", start)
    depth = 1
    for index in range(opening + 1, len(text)):
        depth += (text[index] == "{") - (text[index] == "}")
        if depth == 0:
            return text[opening + 1:index]
    raise AssertionError("missing closing brace: " + marker)


class NativeRemoteTests(unittest.TestCase):
    def test_dependency_free_java_policies(self):
        classes = [MAIN / "util" / (name + ".java") for name in (
            "DshNavigationPolicy", "RemoteConnectionPolicy", "LanStartPolicy", "LanAddressPolicy")]
        with tempfile.TemporaryDirectory(prefix=".native-remote-tests-", dir=ROOT) as temp:
            subprocess.run(["javac", "--release", "17", "-d", temp,
                            *map(str, classes), str(ROOT / "tools/java-tests/NativeRemotePolicyTest.java"),
                            str(ROOT / "tools/java-tests/JavaSyntaxTest.java")], check=True)
            subprocess.run(["java", "-cp", temp, "NativeRemotePolicyTest"], check=True)
            edited = [MAIN / path for path in ("LanProxyService.java", "core/HarnessController.java",
                "ui/CredentialsActivity.java", "ui/LaunchFragment.java", "ui/QuickChatSheetActivity.java",
                "ui/PureQuickChatSheetActivity.java", "ui/contract/LaunchPresenter.java", "util/Constants.java")]
            subprocess.run(["java", "-cp", temp, "JavaSyntaxTest", *map(str, edited + classes)], check=True)

    def test_cached_remote_viewport(self):
        # Run the real slot lifecycle and layout listener against a view-tree / renderer double.
        with tempfile.TemporaryDirectory(prefix=".viewport-tests-", dir=ROOT) as temp:
            fixture = ROOT / "tools/java-tests/RemoteSheetViewportTest.java"
            viewport = Path(temp) / "RemoteSheetViewport.java"
            text = source("ui/RemoteSheetViewport.java")
            viewport.write_text("\n".join(line for line in text.splitlines()
                                          if not line.startswith("import android.")), encoding="utf-8")
            body = block(source("ui/QuickChatSheetActivity.java"), "static final class SheetWebLifecycle")
            # Only the unrelated transport installation and Activity context cleanup need Android.
            body = (body[:body.index("static void installTransport(")]
                    + body[body.index("void syncPage("):body.index("static void detach(")])
            lifecycle = Path(temp) / "SheetWebLifecycle.java"
            lifecycle.write_text("package com.deepseekharness.app.ui;\nfinal class SheetWebLifecycle {"
                                 + body + "}\n", encoding="utf-8")
            subprocess.run(["javac", "--release", "17", "-d", temp, str(viewport), str(lifecycle),
                            str(fixture)], check=True)
            subprocess.run(["java", "-ea", "-cp", temp,
                            "com.deepseekharness.app.ui.RemoteSheetViewportTest"], check=True)

    def test_viewport_wiring_in_both_sheets(self):
        for path in ("ui/QuickChatSheetActivity.java", "ui/PureQuickChatSheetActivity.java"):
            text = source(path)
            shown = "sWebLifecycle.remoteShown(sRemoteWebView, sheetCard)"
            button = block(text, "private void toggleDshConnectionTarget()")
            self.assertLess(button.index("mountWebViewToContainer(sRemoteWebView)"),
                            button.index("updateWebViewSlotVisibility()"))
            self.assertLess(button.index("updateWebViewSlotVisibility()"), button.index(shown))
            self.assertIn("sRemoteWebLoaded) " + shown, button)
            switch = block(text, "private void updateWebViewSlotVisibility()")
            self.assertLess(switch.index("sRemoteWebView.setVisibility("), switch.index("sWebLifecycle.switchSlot("))
            resume = block(text, "protected void onResume()")
            self.assertIn("if (sIsRemoteActive && sRemoteWebLoaded) " + shown, resume)
            drag = block(text, "private void setupGesture()")
            self.assertLess(drag.index("sWebLifecycle.onManualResize(sheetCard)"),
                            drag.index("initialHeightOnTouch = currentHeight"))
            self.assertIn("showViewportMetrics(v, sWebLifecycle, sRemoteWebView)", text)
            for entry in ("protected void onPause()", "protected void onDestroy()"):
                self.assertIn("sWebLifecycle.pause()", block(text, entry))

    def test_lan_token_generation_and_display_retired(self):
        manager = source("LanProxyService.java")
        for obsolete in ("getLanToken", "regenerateLanToken", "SecureRandom", ".lan_token", ".bridge_token",
                         "KEY_LAN_TOKEN_V2", "syncTokenToRoot"):
            self.assertNotIn(obsolete, manager)
        for path in ("ui/CredentialsActivity.java", "ui/LaunchFragment.java"):
            self.assertNotIn("/?token=", source(path))
        layout = ET.parse(ROOT / "app/src/main/res/layout/activity_credentials.xml")
        ids = [element.attrib.get("{http://schemas.android.com/apk/res/android}id") for element in layout.iter()]
        self.assertNotIn("@+id/cred_regenerate_token", ids)
        self.assertNotIn("KEY_LAN_TOKEN_V2", source("util/Constants.java"))
        self.assertIn("HttpShellService.currentToken()", source("ui/CredentialsActivity.java"))

    def test_lan_control_remains_async_guarded_and_reports_failure(self):
        manager = source("LanProxyService.java")
        self.assertIn("ASYNC_EXEC.execute", manager)
        self.assertIn("!hc.isWebRunning()", block(manager, "public static void start(Context ctx)"))
        self.assertIn('execRootCmd(LAN_SCRIPT + " start", ctx.getApplicationContext())', manager)
        self.assertIn('execRootCmd(LAN_SCRIPT + " stop", null)', manager)
        self.assertIn("p.waitFor()", manager)
        self.assertIn("p.getInputStream()", manager)
        self.assertIn("Looper.getMainLooper()", manager)
        self.assertIn("LanStartPolicy.failureMessage", manager)
        self.assertIn('marker.startsWith("TOKEN:")', manager)
        self.assertIn('marker = "STATUS:UPDATE_REQUIRED"', manager)
        self.assertIn("new InetSocketAddress(ip, LAN_PORT)", manager)
        self.assertIn("LanAddressPolicy.select(candidates)", source("core/HarnessController.java"))

    def test_both_refresh_modes_preserve_configuration_and_cookies(self):
        for path in ("ui/QuickChatSheetActivity.java", "ui/PureQuickChatSheetActivity.java"):
            text = source(path)
            long_press = block(text, "btnRefresh.setOnLongClickListener")
            click = block(text, "btnRefresh.setOnClickListener")
            self.assertIn("getActiveRemoteDshUrl()", long_press)
            self.assertIn("ensureRemoteWebViewLoaded(activeUrl, true)", long_press)
            self.assertIn("forceReloadWithLatestToken()", long_press)
            self.assertIn(".reload()", click)
            for unsafe in ("removeAllCookies", "removeSessionCookies", "clearCache", "clearHistory"):
                self.assertNotIn(unsafe, long_press)
                parameter = "remoteUrl" if "Pure" not in path else "targetUrl"
                self.assertNotIn(unsafe, block(text,
                    "private void ensureRemoteWebViewLoaded(String " + parameter + ", boolean force)"))
            self.assertIn("DshNavigationPolicy.isInternal(configured, url)", text)
            self.assertIn("DshNavigationPolicy.homePath(sLoadedRemoteUrl)", text)
            self.assertIn("CookieManager.getInstance().flush()", text)

    def test_remote_401_403_never_reload_and_403_is_host_denial(self):
        text = source("ui/QuickChatSheetActivity.java")
        http = block(text, "public void onReceivedHttpError")
        remote = block(http, "if (view == sRemoteWebView && (code == 401 || code == 403))")
        self.assertNotIn("loadUrl", remote)
        self.assertNotIn(".reload(", remote)
        self.assertIn("return;", remote)
        self.assertIn("code == 403 ? View.VISIBLE : View.GONE", remote)
        pure = block(source("ui/PureQuickChatSheetActivity.java"), "public void onReceivedHttpError")
        self.assertNotIn("loadUrl", pure)
        self.assertNotIn(".reload", pure)
        self.assertIn("view != sRemoteWebView", pure)
        self.assertIn("RemoteConnectionPolicy.message(code)", pure)
        self.assertIn("if (!request.isForMainFrame()) return false", source("ui/PureQuickChatSheetActivity.java"))
        self.assertIn("if (request.hasGesture()) openExternal(url)", source("ui/PureQuickChatSheetActivity.java"))

    def test_connection_probe_does_not_claim_any_401_or_403_is_logged_in(self):
        probe = block(source("ui/CredentialsActivity.java"), "private void testSingleRemoteConnection")
        self.assertIn("setInstanceFollowRedirects(false)", probe)
        self.assertIn("RemoteConnectionPolicy.message(finalCode)", probe)
        self.assertNotIn("code < 500", probe)
        self.assertNotIn("连接成功", probe)
        self.assertNotIn("e.getMessage()", probe)
        self.assertIn("finally", probe)
        self.assertIn("conn.disconnect()", probe)


if __name__ == "__main__":
    unittest.main(verbosity=2)
