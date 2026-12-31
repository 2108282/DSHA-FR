#!/usr/bin/env python3
# Offline JVM file contract + Android config wiring. No device or APK build.
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET

main = Path(__file__).resolve().parents[1] / "app/src/main"
app = main / "java/com/deepseekharness/app"
layout = ET.parse(main / "res/layout/fragment_config.xml")
android = "{http://schemas.android.com/apk/res/android}"
fragment = (app / "ui/ConfigFragment.java").read_text()
presenter = (app / "ui/contract/ConfigPresenter.java").read_text()
store = (app / "core/ConfigStore.java").read_text()
for name in ("config_row_restricted_root", "config_toggle_restricted_root", "config_restricted_root_status"):
    assert len([e for e in layout.iter() if e.get(android + "id") == "@+id/" + name]) == 1
    assert "R.id." + name in fragment
assert fragment.count("actions.onToggleRestrictedRoot(false)") == 1
assert "confirm.setFilterTouchesWhenObscured(true)" in fragment
assert "RestrictedRootSetting.read(ctx.getNoBackupFilesDir())" in store
assert "RestrictedRootSetting.write(ctx.getNoBackupFilesDir(), restricted)" in store
assert "config.isRestrictedRoot()" in presenter and "config.setRestrictedRoot(requested)" in presenter
assert "!enabled && restrictedRoot == null" in presenter

probe = r"""
package com.deepseekharness.app.core;
import java.io.File;
import java.io.IOException;
import java.nio.file.*;

class RootSettingProbe {
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    static void invalid(File dir) {
        try { RestrictedRootSetting.read(dir); throw new AssertionError("invalid mode accepted"); }
        catch (IllegalStateException expected) { }
    }
    public static void main(String[] args) throws IOException {
        File dir = new File(args[0]);
        Path mode = dir.toPath().resolve("dsha-root-mode-v1");
        check(RestrictedRootSetting.read(dir) && Files.notExists(mode));
        for (boolean value : new boolean[] {false, true, false}) {
            RestrictedRootSetting.write(dir, value);
            check(RestrictedRootSetting.read(dir) == value);
            check(Files.readString(mode).equals(value ? "restricted" : "legacy"));
            check(dir.list().length == 1);
        }
        for (String bad : new String[] {"", "legacy\n", " legacy", "LEGACY", "2", "restricted!", "legacy\0"}) {
            Files.writeString(mode, bad);
            invalid(dir);
        }
        Files.delete(mode);
        Path other = dir.toPath().resolve("other");
        Files.writeString(other, "legacy");
        Files.createSymbolicLink(mode, other);
        invalid(dir);
        RestrictedRootSetting.write(dir, true);
        check(RestrictedRootSetting.read(dir) && Files.readString(other).equals("legacy"));
        Files.delete(mode);
        Files.createDirectory(mode);
        invalid(dir);
        try { RestrictedRootSetting.write(dir, false); throw new AssertionError("write looked successful"); }
        catch (IOException expected) { check(Files.isDirectory(mode) && dir.list().length == 2); }
    }
}
"""
with tempfile.TemporaryDirectory() as tmp:
    root = Path(tmp)
    test = root / "RootSettingProbe.java"
    test.write_text(probe)
    private = root / "no_backup"
    private.mkdir()
    subprocess.run(["javac", "--release", "17", "-d", root, app / "core/RestrictedRootSetting.java", test,
                    app / "ui/contract/ConfigActions.java", app / "ui/contract/ConfigUiState.java"], check=True)
    subprocess.run(["java", "-cp", root, "com.deepseekharness.app.core.RootSettingProbe", private], check=True)
print("PASS restricted root: config wiring, default, round trip, malformed, symlink, write failure")
