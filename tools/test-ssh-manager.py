#!/usr/bin/env python3
"""Compile the real manager and exercise its copied command locally; no APK/network."""
from pathlib import Path
import os
import shlex
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
MANAGER = ROOT / "app/src/main/java/com/deepseekharness/app/core/SshManager.java"

STUBS = {
    "android/content/Context.java": """package android.content;
public class Context {
 public Context getApplicationContext() { return this; }
 public android.content.res.AssetManager getAssets() { return null; }
}""",
    "android/content/res/AssetManager.java": """package android.content.res;
public class AssetManager {
 public java.io.InputStream open(String name) throws java.io.IOException { return null; }
}""",
    "android/text/TextUtils.java": """package android.text;
public class TextUtils { public static boolean isEmpty(CharSequence s) { return s == null || s.length() == 0; } }""",
    "android/util/Base64.java": """package android.util;
public class Base64 {
 public static final int NO_WRAP = 2;
 public static String encodeToString(byte[] b, int flags) { return java.util.Base64.getEncoder().encodeToString(b); }
}""",
    "org/json/JSONObject.java": """package org.json;
public class JSONObject {
 public JSONObject() {} public JSONObject(String text) {}
 public JSONObject put(String key, Object value) { return this; }
 public String optString(String key) { return ""; }
 public String optString(String key, String fallback) { return fallback; }
 public int optInt(String key, int fallback) { return fallback; }
 public boolean optBoolean(String key, boolean fallback) { return fallback; }
 public JSONArray optJSONArray(String key) { return null; }
}""",
    "org/json/JSONArray.java": """package org.json;
public class JSONArray {
 public int length() { return 0; }
 public String optString(int i) { return ""; }
 public JSONObject optJSONObject(int i) { return null; }
}""",
    "ManagerCheck.java": """import com.deepseekharness.app.core.SshManager;
import java.lang.reflect.Modifier;
public class ManagerCheck {
 public static void main(String[] args) throws Exception {
  Class<?> snapshot = SshManager.ConfigSnapshot.class;
  for (String name : new String[] {"content", "snapshot", "error"}) {
   if (snapshot.getField(name).getType() != String.class ||
       !Modifier.isFinal(snapshot.getField(name).getModifiers())) throw new AssertionError(name);
  }
  if (SshManager.class.getMethod("readConfigSnapshot").getReturnType() != snapshot) throw new AssertionError();
  if (SshManager.class.getMethod("readCheckSnapshot", SshManager.HostProfile.class).getReturnType() != String.class) throw new AssertionError();
  if (SshManager.class.getMethod("saveConfigIfUnchanged", snapshot, String.class).getReturnType() != SshManager.TestResult.class) throw new AssertionError();
  for (var constructor : snapshot.getDeclaredConstructors()) {
   if (!Modifier.isPrivate(constructor.getModifiers())) throw new AssertionError("snapshot is forgeable");
  }
  SshManager.HostProfile host = new SshManager.HostProfile("家", "example.invalid", 2222, "tester");
  String command = host.getSshCommand();
  if (!command.startsWith("/usr/bin/env HOME=/root USER=root LOGNAME=root PATH=")) throw new AssertionError(command);
  if (!command.contains(" /usr/bin/ssh ") || !command.contains("StrictHostKeyChecking=yes") ||
      !command.contains("GlobalKnownHostsFile=/dev/null") || !command.contains("KnownHostsCommand=none") ||
      !command.contains("VerifyHostKeyDNS=no") || !command.endsWith(" -- '家'")) throw new AssertionError(command);
  if (!new SshManager.TestResult(0, "ok").isSuccess()) throw new AssertionError();
  System.out.print(command);
 }
}""",
}


class ManagerTests(unittest.TestCase):
    def test_real_manager_compiles_and_copied_command_resolves_with_android_path(self):
        with tempfile.TemporaryDirectory(prefix="dsha-ssh-manager-") as temporary:
            directory = Path(temporary)
            sources = []
            for name, text in STUBS.items():
                path = directory / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text)
                sources.append(str(path))
            compiled = subprocess.run(["javac", "-encoding", "UTF-8", "-d", str(directory), str(MANAGER)] + sources,
                                      text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30, check=False)
            self.assertEqual(compiled.returncode, 0, compiled.stderr)
            checked = subprocess.run(["java", "-cp", str(directory), "ManagerCheck"],
                                     text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10, check=False)
            self.assertEqual(checked.returncode, 0, checked.stderr)
            config = directory / "config"
            config.write_text("Host 家\n HostName example.invalid\n User tester\n Port 2222\n")
            # The copied command has fixed env + absolute ssh; insert only -G
            # and a temp -F so the production command is checked without a
            # connection or any access to live user/system SSH configuration.
            command = checked.stdout.replace(" /usr/bin/ssh ",
                                             " /usr/bin/ssh -G -F " + shlex.quote(str(config)) + " ", 1)
            env = dict(os.environ, PATH="/system/bin:/system/xbin", HOME="/data/local/tmp")
            dumped = subprocess.run(["/bin/sh", "-c", command], env=env,
                                    text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10, check=False)
            self.assertEqual(dumped.returncode, 0, dumped.stderr)
            self.assertIn("hostname example.invalid\n", dumped.stdout)
            self.assertIn("port 2222\n", dumped.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)
