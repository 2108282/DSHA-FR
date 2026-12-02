#!/usr/bin/env python3
"""Run JVM regressions against the production fixed-colour and config methods.

The production colour class is compiled as-is. Relevant ConfigStore methods and
their Constants declarations are extracted verbatim and run with in-memory
SharedPreferences; this does not build an APK or emulate Android UI behavior.
"""
from pathlib import Path
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
JAVA_ROOT = ROOT / "app/src/main/java"
PRESETS = JAVA_ROOT / "com/deepseekharness/app/ui/FixedColorPresets.java"
CONFIG = JAVA_ROOT / "com/deepseekharness/app/core/ConfigStore.java"
CONSTANTS = JAVA_ROOT / "com/deepseekharness/app/util/Constants.java"
FRAGMENT = JAVA_ROOT / "com/deepseekharness/app/ui/ThemeNotifyFragment.java"
LAYOUT = ROOT / "app/src/main/res/layout/fragment_theme_notify.xml"
ANDROID = "{http://schemas.android.com/apk/res/android}"


def extract_method(source, name):
    match = re.search(r"(?:private|protected|public)\s+(?:static\s+)?[\w.<>?]+\s+" +
                      re.escape(name) + r"\s*\([^)]*\)\s*\{", source)
    if not match:
        raise AssertionError(f"production method not found: {name}")
    start = source.index("{", match.start())
    depth, i, state = 0, start, "code"
    while i < len(source):
        ch = source[i]
        nxt = source[i + 1] if i + 1 < len(source) else ""
        if state == "code":
            if ch == '"':
                state = "string"
            elif ch == "'":
                state = "char"
            elif ch == "/" and nxt == "/":
                state = "line"
            elif ch == "/" and nxt == "*":
                state = "block"
                i += 1
            elif ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    return source[match.start():i + 1]
        elif state in ("string", "char"):
            if ch == "\\":
                i += 1
            elif (state == "string" and ch == '"') or (state == "char" and ch == "'"):
                state = "code"
        elif state == "line" and ch == "\n":
            state = "code"
        elif state == "block" and ch == "*" and nxt == "/":
            state = "code"
            i += 1
        i += 1
    raise AssertionError(f"unclosed production method: {name}")


def extract_constants(source, names):
    declarations = []
    for name in names:
        match = re.search(r"public\s+static\s+final\s+String\s+" + re.escape(name) +
                          r"\s*=\s*[^;]+;", source)
        if not match:
            raise AssertionError(f"production constant not found: {name}")
        declarations.append(match.group(0))
    return "\n".join(declarations)


def extract_block(source, opening_brace):
    depth, i = 0, opening_brace
    while i < len(source):
        if source[i] == "{":
            depth += 1
        elif source[i] == "}":
            depth -= 1
            if depth == 0:
                return source[opening_brace:i + 1]
        i += 1
    raise AssertionError("unclosed source block")


def verify_color_source_controls():
    source = FRAGMENT.read_text(encoding="utf-8")
    method = extract_method(source, "refreshColorSourceControls")
    xml_ids = {
        value.rsplit("/", 1)[-1]
        for node in ET.parse(LAYOUT).iter()
        if (value := node.get(ANDROID + "id"))
    }
    referenced_ids = set(re.findall(r"R\.id\.([A-Za-z_][A-Za-z_0-9]*)", method))
    missing = sorted(referenced_ids - xml_ids)
    if missing:
        raise AssertionError("refreshColorSourceControls references missing XML ids: " + ", ".join(missing))

    required_rules = (
        ("R.id.theme_notify_row_monet,\n                presetEnabled ? View.GONE : View.VISIBLE",
         "preset mode must hide the Monet entry"),
        ("boolean showMonetOptions = monetEnabled && !presetEnabled;",
         "Monet-only options must require Monet on and preset off"),
        ("R.id.theme_notify_row_monet_invert,\n                showMonetOptions ? View.VISIBLE : View.GONE",
         "preset mode must hide the Monet inversion entry"),
        ("R.id.theme_notify_monet_invert_divider,\n                showMonetOptions ? View.VISIBLE : View.GONE",
         "preset mode must hide the Monet inversion divider"),
        ("R.id.theme_notify_palette_style_divider,\n                presetEnabled ? View.GONE : View.VISIBLE",
         "preset mode must hide the Monet palette divider"),
        ("R.id.theme_notify_row_palette_style,\n                presetEnabled ? View.GONE : View.VISIBLE",
         "preset mode must hide the Monet palette entry"),
    )
    for source_text, message in required_rules:
        if source_text not in method:
            raise AssertionError(message)

    branch = method.find("if (!presetEnabled) {")
    wallpaper = method.find("MonetThemeHelper.getWallpaperSeedColor(requireContext())")
    if branch < 0 or wallpaper < 0:
        raise AssertionError("preset guard or wallpaper color lookup missing")
    brace = method.find("{", branch)
    guarded_code = extract_block(method, brace)
    if not (branch < wallpaper < brace + len(guarded_code)):
        raise AssertionError("wallpaper color lookup is not guarded by !presetEnabled")


CONFIG_METHODS = (
    "isThemePresetEnabled", "setThemePresetEnabled",
    "isThemeMonetEnabled", "setThemeMonetEnabled",
    "getThemePresetId", "setThemePresetId",
    "isThemePresetReversed", "setThemePresetReversed",
    "isSheetPresetEnabled", "setSheetPresetEnabled",
    "getSheetPresetId", "setSheetPresetId",
    "isSheetPresetReversed", "setSheetPresetReversed",
    "isSheetMonetColor", "setSheetMonetColor",
)

KEYS = (
    "KEY_THEME_MONET_COLOR", "KEY_THEME_PRESET_ENABLED", "KEY_THEME_PRESET_ID",
    "KEY_THEME_PRESET_REVERSED", "KEY_SHEET_MONET_COLOR", "KEY_SHEET_PRESET_ENABLED",
    "KEY_SHEET_PRESET_ID", "KEY_SHEET_PRESET_REVERSED",
)


JAVA_STUBS = r'''package android.content;
import java.util.Map;
public interface SharedPreferences {
  boolean getBoolean(String key, boolean fallback);
  String getString(String key, String fallback);
  Editor edit();
  interface Editor {
    Editor putBoolean(String key, boolean value);
    Editor putString(String key, String value);
    void apply();
  }
}
'''


JAVA_TEST = r'''package com.deepseekharness.app.core;
import android.content.SharedPreferences;
import com.deepseekharness.app.ui.FixedColorPresets;
import com.deepseekharness.app.util.Constants;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;

public final class ColorPresetRegression {
  private static final class MemoryPreferences implements SharedPreferences {
    final Map<String,Object> values = new LinkedHashMap<>();
    final List<Map<String,Object>> commits = new ArrayList<>();
    @Override public boolean getBoolean(String key, boolean fallback) {
      Object value = values.get(key);
      return value instanceof Boolean ? (Boolean)value : fallback;
    }
    @Override public String getString(String key, String fallback) {
      Object value = values.get(key);
      return value instanceof String ? (String)value : fallback;
    }
    @Override public Editor edit() {
      return new MemoryEditor();
    }
    private final class MemoryEditor implements Editor {
      final Map<String,Object> staged = new LinkedHashMap<>();
      @Override public Editor putBoolean(String key, boolean value) { staged.put(key,value); return this; }
      @Override public Editor putString(String key, String value) { staged.put(key,value); return this; }
      @Override public void apply() {
        // Publish the whole staged editor as one observable in-memory transaction.
        values.putAll(staged);
        commits.add(new LinkedHashMap<>(staged));
      }
    }
  }

  private static final class ConfigProbe {
    final SharedPreferences prefs;
    ConfigProbe(SharedPreferences prefs) { this.prefs = prefs; }
    /* EXTRACTED_CONFIG_METHODS */
  }

  private static void check(boolean ok, String message) {
    if (!ok) throw new AssertionError(message);
  }
  private static int argb(String hex) { return (int)Long.parseLong(hex, 16); }
  private static double channel(int value) {
    double c = value / 255.0;
    return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
  }
  private static double luminance(int c) {
    return channel((c >>> 16) & 255) * 0.2126 + channel((c >>> 8) & 255) * 0.7152
        + channel(c & 255) * 0.0722;
  }
  private static double contrast(int a, int b) {
    double x=luminance(a), y=luminance(b);
    return (Math.max(x,y)+0.05)/(Math.min(x,y)+0.05);
  }
  private static void contrastAtLeast(int foreground,int background,double minimum,String label) {
    double actual=contrast(foreground,background);
    check(actual+1e-9>=minimum,label+" contrast "+actual+" < "+minimum);
  }
  private static void equal(int actual,int expected,String label) {
    check(actual==expected,label+" expected 0x"+Integer.toHexString(expected)+" got 0x"+Integer.toHexString(actual));
  }
  private static void verifyPalette(String id,String name,int start,int end) {
    FixedColorPresets.Preset p=FixedColorPresets.get(id);
    check(p.id.equals(id),id+" id"); check(p.name.equals(name),id+" name");
    equal(p.startColor,start,id+" start endpoint"); equal(p.endColor,end,id+" end endpoint");
    check((p.startColor>>>24)==255 && (p.endColor>>>24)==255,id+" endpoint alpha is not opaque");
    for(boolean reversed:new boolean[]{false,true}) {
      FixedColorPresets.Colors c=FixedColorPresets.resolve(id,reversed);
      int[] roleColors={c.primaryColor,c.containerColor,c.cardColor,c.textColor,
          c.textSecondaryColor,c.inputColor,c.menuColor,c.outlineColor,c.handleColor};
      for(int color:roleColors) check((color>>>24)==255,id+" reversed="+reversed+" has translucent output");
      contrastAtLeast(c.primaryColor,c.containerColor,5.0,id+" primary/container reversed="+reversed);
      for(int surface:new int[]{c.cardColor,c.inputColor,c.menuColor}) {
        contrastAtLeast(c.textColor,surface,4.5,id+" body text reversed="+reversed);
        contrastAtLeast(c.textSecondaryColor,surface,4.5,id+" secondary text reversed="+reversed);
      }
      contrastAtLeast(0xFFFFFFFF,c.primaryColor,4.5,id+" white/primary reversed="+reversed);
    }
  }
  private static Map<String,Object> snapshot(MemoryPreferences p) { return new LinkedHashMap<>(p.values); }
  private static Map<String,Object> without(Map<String,Object> input,String... keys) {
    Map<String,Object> copy=new LinkedHashMap<>(input); for(String key:keys)copy.remove(key); return copy;
  }
  private static void checkLastCommit(MemoryPreferences p,String first,String second,
                                      boolean firstValue,boolean secondValue,String label) {
    Map<String,Object> commit=p.commits.get(p.commits.size()-1);
    check(commit.size()==2 && Objects.equals(commit.get(first),firstValue)
        && Objects.equals(commit.get(second),secondValue),label+" was not one atomic two-key edit: "+commit);
  }
  private static void palettesAndCache() throws Exception {
    verifyPalette("lime_lilac","青柠浅紫",argb("FFDDFFC2"),argb("FFEEE1FF"));
    verifyPalette("peach_ice","蜜桃冰蓝",argb("FFFFEAE1"),argb("FFB6FAFF"));
    verifyPalette("spring_mist","春绿雾蓝",argb("FFCFFFBD"),argb("FFB9DFFF"));
    verifyPalette("lilac_blush","蓝紫樱粉",argb("FFDBDDFF"),argb("FFFFD0D0"));
    verifyPalette("mint_rose","薄荷玫瑰",argb("FFACFFF1"),argb("FFFFDCDC"));
    verifyPalette("cream_sky","奶油晴空",argb("FFFFFFD0"),argb("FFD8EFFF"));
    verifyPalette("cream_lavender","奶油薰衣草",argb("FFFFFFD0"),argb("FFD2CDFF"));

    FixedColorPresets.Preset[] first=FixedColorPresets.all();
    check(first.length==7,"preset count must remain seven");
    FixedColorPresets.Preset[] expected=first.clone();
    first[0]=null;
    FixedColorPresets.Preset[] second=FixedColorPresets.all();
    check(second[0]==expected[0],"all() leaked its cached array");
    check(FixedColorPresets.get(null).id.equals(FixedColorPresets.DEFAULT_ID),"null id must fall back to default");
    check(FixedColorPresets.get("").id.equals(FixedColorPresets.DEFAULT_ID),"empty id must fall back to default");
    check(FixedColorPresets.get("not-a-preset").id.equals(FixedColorPresets.DEFAULT_ID),"unknown id must fall back to default");
    for(FixedColorPresets.Preset p:second) {
      check(FixedColorPresets.resolve(p.id,false)==FixedColorPresets.resolve(p.id,false),p.id+" forward result not cached");
      check(FixedColorPresets.resolve(p.id,true)==FixedColorPresets.resolve(p.id,true),p.id+" reverse result not cached");
      check(FixedColorPresets.resolve(p.id,false)!=FixedColorPresets.resolve(p.id,true),p.id+" orientations share mutable result");
    }
    for(Field f:FixedColorPresets.Colors.class.getFields())
      check(Modifier.isFinal(f.getModifiers()),"color cache exposes mutable field "+f.getName());
    for(Field f:FixedColorPresets.Preset.class.getFields())
      check(Modifier.isFinal(f.getModifiers()),"preset exposes mutable field "+f.getName());
  }

  private static void mainThemeTransactionsAndIsolation() {
    MemoryPreferences p=new MemoryPreferences(); ConfigProbe c=new ConfigProbe(p);
    p.values.put(Constants.KEY_SHEET_PRESET_ENABLED,true);
    p.values.put(Constants.KEY_SHEET_PRESET_ID,"mint_rose");
    p.values.put(Constants.KEY_SHEET_PRESET_REVERSED,true);
    p.values.put(Constants.KEY_SHEET_MONET_COLOR,true); // deliberately conflicting legacy/raw source
    p.values.put(Constants.KEY_THEME_PRESET_ID,"peach_ice");
    p.values.put(Constants.KEY_THEME_PRESET_REVERSED,true);
    p.values.put(Constants.KEY_THEME_MONET_COLOR,true);
    Map<String,Object> before=snapshot(p); int commits=p.commits.size();
    c.setThemePresetEnabled(true);
    check(p.commits.size()==commits+1,"enabling main preset must use exactly one write");
    checkLastCommit(p,Constants.KEY_THEME_PRESET_ENABLED,Constants.KEY_THEME_MONET_COLOR,true,false,"main preset enable");
    check(c.isThemePresetEnabled(),"main preset did not enable");
    check(!c.isThemeMonetEnabled(),"main preset did not take precedence over raw Monet=true");
    check(without(snapshot(p),Constants.KEY_THEME_PRESET_ENABLED,Constants.KEY_THEME_MONET_COLOR)
        .equals(without(before,Constants.KEY_THEME_PRESET_ENABLED,Constants.KEY_THEME_MONET_COLOR)),"main setting changed sheet or unrelated keys");

    check(c.getThemePresetId().equals("peach_ice") && c.isThemePresetReversed(),"main id/reversal not retained");
    check(c.getSheetPresetId().equals("mint_rose") && c.isSheetPresetReversed(),"main operations changed sheet preset settings");
    commits=p.commits.size(); c.setThemePresetEnabled(false);
    check(p.commits.size()==commits+1,"disabling main preset should write once");
    check(!c.isThemePresetEnabled() && !c.isThemeMonetEnabled(),"turning preset off unexpectedly restarted Monet");
    check(!p.getBoolean(Constants.KEY_THEME_MONET_COLOR,true),"turning preset off changed raw Monet source");
    c.setThemeMonetEnabled(true);
    check(!c.isThemePresetEnabled() && c.isThemeMonetEnabled(),"explicit Monet enable must disable main preset");
    checkLastCommit(p,Constants.KEY_THEME_MONET_COLOR,Constants.KEY_THEME_PRESET_ENABLED,true,false,"main Monet enable");

    c.setThemePresetId("lilac_blush"); c.setThemePresetReversed(false);
    check(c.getThemePresetId().equals("lilac_blush") && !c.isThemePresetReversed(),"main id/reversal save failed");
    check(c.getSheetPresetId().equals("mint_rose") && c.isSheetPresetReversed(),"main id/reversal leaked into sheet");
    c.setThemePresetId("unknown");
    check(c.getThemePresetId().equals(FixedColorPresets.DEFAULT_ID),"unknown main id did not normalize to default");
    c.setThemePresetId("");
    check(c.getThemePresetId().equals(FixedColorPresets.DEFAULT_ID),"empty main id did not normalize to default");
  }

  private static void sheetTransactionsAndIsolation() {
    MemoryPreferences p=new MemoryPreferences(); ConfigProbe c=new ConfigProbe(p);
    p.values.put(Constants.KEY_THEME_PRESET_ENABLED,true);
    p.values.put(Constants.KEY_THEME_PRESET_ID,"spring_mist");
    p.values.put(Constants.KEY_THEME_PRESET_REVERSED,true);
    p.values.put(Constants.KEY_THEME_MONET_COLOR,true);
    p.values.put(Constants.KEY_SHEET_PRESET_ID,"cream_sky");
    p.values.put(Constants.KEY_SHEET_PRESET_REVERSED,true);
    p.values.put(Constants.KEY_SHEET_MONET_COLOR,true);
    Map<String,Object> before=snapshot(p); int commits=p.commits.size();
    c.setSheetPresetEnabled(true);
    check(p.commits.size()==commits+1,"enabling sheet preset must use exactly one write");
    checkLastCommit(p,Constants.KEY_SHEET_PRESET_ENABLED,Constants.KEY_SHEET_MONET_COLOR,true,false,"sheet preset enable");
    check(c.isSheetPresetEnabled() && !c.isSheetMonetColor(),"sheet preset did not take precedence over raw Monet=true");
    check(without(snapshot(p),Constants.KEY_SHEET_PRESET_ENABLED,Constants.KEY_SHEET_MONET_COLOR)
        .equals(without(before,Constants.KEY_SHEET_PRESET_ENABLED,Constants.KEY_SHEET_MONET_COLOR)),"sheet setting changed main or unrelated keys");
    check(c.getThemePresetId().equals("spring_mist") && c.isThemePresetReversed(),"sheet operations changed main preset settings");
    check(c.getSheetPresetId().equals("cream_sky") && c.isSheetPresetReversed(),"sheet id/reversal not retained");

    commits=p.commits.size(); c.setSheetPresetEnabled(false);
    check(p.commits.size()==commits+1,"disabling sheet preset should write once");
    check(!c.isSheetPresetEnabled() && !c.isSheetMonetColor(),"turning sheet preset off unexpectedly restarted Monet");
    check(!p.getBoolean(Constants.KEY_SHEET_MONET_COLOR,true),"turning sheet preset off changed raw Monet source");
    c.setSheetMonetColor(true);
    check(!c.isSheetPresetEnabled() && c.isSheetMonetColor(),"explicit sheet Monet enable must disable preset");
    checkLastCommit(p,Constants.KEY_SHEET_MONET_COLOR,Constants.KEY_SHEET_PRESET_ENABLED,true,false,"sheet Monet enable");

    c.setSheetPresetId("lime_lilac"); c.setSheetPresetReversed(false);
    check(c.getSheetPresetId().equals("lime_lilac") && !c.isSheetPresetReversed(),"sheet id/reversal save failed");
    check(c.getThemePresetId().equals("spring_mist") && c.isThemePresetReversed(),"sheet id/reversal leaked into main");
    c.setSheetPresetId("unknown");
    check(c.getSheetPresetId().equals(FixedColorPresets.DEFAULT_ID),"unknown sheet id did not normalize to default");
    c.setSheetPresetId("");
    check(c.getSheetPresetId().equals(FixedColorPresets.DEFAULT_ID),"empty sheet id did not normalize to default");
  }

  private static void legacyDefaultsAndRawConflict() {
    MemoryPreferences p=new MemoryPreferences(); ConfigProbe c=new ConfigProbe(p);
    p.values.put(Constants.KEY_THEME_MONET_COLOR,true);
    p.values.put(Constants.KEY_SHEET_MONET_COLOR,true);
    check(!c.isThemePresetEnabled() && c.getThemePresetId().equals(FixedColorPresets.DEFAULT_ID)
        && !c.isThemePresetReversed(),"missing main preset keys changed legacy defaults");
    check(c.isThemeMonetEnabled(),"legacy main Monet preference was not preserved");
    check(!c.isSheetPresetEnabled() && c.getSheetPresetId().equals(FixedColorPresets.DEFAULT_ID)
        && !c.isSheetPresetReversed(),"missing sheet preset keys changed legacy defaults");
    check(c.isSheetMonetColor(),"legacy sheet Monet preference was not preserved");

    p.values.put(Constants.KEY_THEME_PRESET_ENABLED,true);
    p.values.put(Constants.KEY_SHEET_PRESET_ENABLED,true);
    check(!c.isThemeMonetEnabled() && !c.isSheetMonetColor(),"enabled presets must win when stored raw Monet flags conflict");
  }

  public static void main(String[] args) throws Exception {
    palettesAndCache();
    mainThemeTransactionsAndIsolation();
    sheetTransactionsAndIsolation();
    legacyDefaultsAndRawConflict();
    System.out.println("Color preset regression tests passed (production Java methods + XML visibility/ID checks; JVM only).");
  }
}
'''


def main():
    verify_color_source_controls()
    presets_source = PRESETS.read_text(encoding="utf-8")
    config_source = CONFIG.read_text(encoding="utf-8")
    constants_source = CONSTANTS.read_text(encoding="utf-8")
    methods = "\n".join(extract_method(config_source, name) for name in CONFIG_METHODS)
    constants_class = ("package com.deepseekharness.app.util;\npublic final class Constants {\n" +
                       extract_constants(constants_source, KEYS) + "\n}\n")
    java_test = JAVA_TEST.replace("/* EXTRACTED_CONFIG_METHODS */", methods)

    with tempfile.TemporaryDirectory(prefix="dsha-color-presets-") as tmp:
        base = Path(tmp)
        preset_path = base / "com/deepseekharness/app/ui/FixedColorPresets.java"
        constants_path = base / "com/deepseekharness/app/util/Constants.java"
        probe_path = base / "com/deepseekharness/app/core/ColorPresetRegression.java"
        prefs_path = base / "android/content/SharedPreferences.java"
        for path in (preset_path, constants_path, probe_path, prefs_path):
            path.parent.mkdir(parents=True, exist_ok=True)
        preset_path.write_text(presets_source, encoding="utf-8")
        constants_path.write_text(constants_class, encoding="utf-8")
        probe_path.write_text(java_test, encoding="utf-8")
        prefs_path.write_text(JAVA_STUBS, encoding="utf-8")
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", tmp,
                        str(preset_path), str(constants_path), str(probe_path), str(prefs_path)], check=True)
        subprocess.run(["java", "-cp", tmp, "com.deepseekharness.app.core.ColorPresetRegression"], check=True)


if __name__ == "__main__":
    main()
