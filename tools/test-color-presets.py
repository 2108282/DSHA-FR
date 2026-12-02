#!/usr/bin/env python3
"""Run JVM regressions against production fixed-colour, config and card methods.

The production colour class is compiled as-is. Relevant ConfigStore methods and
the sheet's actual background/corner/dp methods are extracted verbatim and run
with in-memory SharedPreferences and small recording Drawable/Resources stubs.
This does not build an APK or emulate Android drawing or measure/layout.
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
CONTROLLER = JAVA_ROOT / "com/deepseekharness/app/ui/ThemeController.java"
ENGINE = JAVA_ROOT / "com/deepseekharness/app/ui/MonetEngine.java"
SHEET = JAVA_ROOT / "com/deepseekharness/app/ui/QuickChatSheetActivity.java"
HELPER = JAVA_ROOT / "com/deepseekharness/app/ui/MonetThemeHelper.java"
PICKER = JAVA_ROOT / "com/deepseekharness/app/ui/PresetColorPicker.java"
LAYOUT = ROOT / "app/src/main/res/layout/fragment_theme_notify.xml"
RES = ROOT / "app/src/main/res"
ANDROID = "{http://schemas.android.com/apk/res/android}"


def extract_method(source, name):
    match = re.search(r"(?:private|protected|public)\s+(?:static\s+)?[\w.<>?\[\]]+\s+" +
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


def verify_main_theme_and_resources(config_source, constants_source):
    source = FRAGMENT.read_text(encoding="utf-8")
    layout = ET.parse(LAYOUT)
    xml_ids = {
        value.rsplit("/", 1)[-1]
        for node in layout.iter()
        if (value := node.get(ANDROID + "id"))
    }
    # The fragment also updates the Activity's app_title; only its own view IDs
    # belong to this layout and should participate in the XML linkage check.
    referenced_ids = set(re.findall(r"R\.id\.(theme_notify_[A-Za-z_0-9]+)", source))
    missing = sorted(referenced_ids - xml_ids)
    if missing:
        raise AssertionError("main theme references missing XML ids: " + ", ".join(missing))
    required_ids = {
        "theme_notify_row_monet", "theme_notify_toggle_monet",
        "theme_notify_row_monet_invert", "theme_notify_toggle_monet_invert",
        "theme_notify_monet_invert_divider", "theme_notify_row_palette_style",
        "theme_notify_palette_style_dots", "theme_notify_palette_style_value",
    }
    if not required_ids <= xml_ids:
        raise AssertionError("original main Monet controls were removed")
    if any("preset" in node_id.lower() for node_id in xml_ids):
        raise AssertionError("main theme XML still exposes preset controls")
    for node in layout.iter():
        if node.get(ANDROID + "id", "").endswith("/theme_notify_row_monet"):
            if node.get(ANDROID + "visibility", "visible") != "visible":
                raise AssertionError("original main Monet entry must remain visible")

    if re.search(r"\b(?:is|get|set)Theme(?:Preset\w*|MonetEnabled)\s*\(", config_source):
        raise AssertionError("removed main theme preset/Monet ConfigStore API returned")
    if re.search(r"\bKEY_THEME_(?:MONET_COLOR|PRESET_\w+)\b", constants_source):
        raise AssertionError("removed main theme Constants keys returned")
    for path in (FRAGMENT, CONTROLLER, ENGINE):
        theme_source = path.read_text(encoding="utf-8")
        if re.search(r"FixedColorPresets|PresetColorPicker|ThemePreset|theme_preset_", theme_source):
            raise AssertionError(f"main theme preset resolver/UI remains in {path.name}")
    if not re.search(r'PREF_KEY_MONET\s*=\s*"theme_monet_extracted"', source):
        raise AssertionError("original main Monet preference key changed")
    for operation in ("getBoolean(PREF_KEY_MONET, false)", "putBoolean(PREF_KEY_MONET, isChecked)"):
        if operation not in source:
            raise AssertionError("original main Monet preference read/write compatibility lost")
    monet_method = extract_method(CONTROLLER.read_text(encoding="utf-8"), "isMonetEnabled")
    if '.getBoolean("theme_monet_extracted", false)' not in monet_method:
        raise AssertionError("main theme resolver no longer reads original Monet preference")
    resolver = extract_method(ENGINE.read_text(encoding="utf-8"), "resolveCurrentPalette")
    if "ThemeController.isMonetEnabled(context)" not in resolver:
        raise AssertionError("main theme engine no longer uses original Monet source")

    def color_value(folder, name):
        for node in ET.parse(RES / folder / "colors.xml").getroot():
            if node.tag == "color" and node.get("name") == name:
                return (node.text or "").strip().upper()
        raise AssertionError(f"missing {folder}/{name}")

    if color_value("values", "card_glass") != "#B3FFFFFF":
        raise AssertionError("light card_glass must be 70% white (#B3FFFFFF)")
    if color_value("values-night", "card_glass") != "#E0161B24":
        raise AssertionError("dark card_glass changed")
    aurora = extract_method(ENGINE.read_text(encoding="utf-8"), "updateAuroraGradient")
    if not re.search(r"setGradientRadius\(dp\(context,\s*400\)\)", aurora):
        raise AssertionError("Aurora radius must be 400dp")


def verify_preset_consumers():
    helper = HELPER.read_text(encoding="utf-8")
    start = helper.index("if (!isDarkMode && ctx != null) {")
    end = helper.index("// 打开反色", start)
    branch = helper[start:end]
    # Lock the production call site too: testing Colors alone missed the old
    # accent/companion vs preview-order mismatch in the rendered sheet.
    if not re.search(
        r"FixedColorPresets\.resolve\(\s*cfg\.getSheetPresetId\(\),\s*"
        r"cfg\.isSheetPresetReversed\(\),\s*cfg\.isSheetLiquidGlass\(\)\)", branch
    ):
        raise AssertionError("sheet resolver must select the cache for the current material")
    for mapping in (
        "ColorUtils.setAlphaComponent(colors.cardColor, alpha)",
        "colors.textColor, colors.textSecondaryColor",
        "toHexString(colors.textColor), toHexString(colors.textSecondaryColor)",
        "toHexString(colors.primaryColor), toHexString(colors.cardColor)",
    ):
        if mapping not in branch:
            raise AssertionError("preset Palette channel changed: " + mapping)
    if "getWallpaperSeedColor" in branch or start > helper.index("int seed = getWallpaperSeedColor(ctx)"):
        raise AssertionError("preset path must resolve before wallpaper extraction")
    picker = PICKER.read_text(encoding="utf-8")
    for statement in (
        "for (FixedColorPresets.Preset preset : FixedColorPresets.all())",
        "start = reversed ? preset.endColor : preset.startColor;",
        "end = reversed ? preset.startColor : preset.endColor;",
    ):
        if statement not in picker:
            raise AssertionError("picker lost complete preset list or preview ordering")


CONFIG_METHODS = (
    "isSheetPresetEnabled", "setSheetPresetEnabled",
    "getSheetPresetId", "setSheetPresetId",
    "isSheetPresetReversed", "setSheetPresetReversed",
    "isSheetMonetColor", "setSheetMonetColor",
    "getSheetMarginLeft", "getSheetMarginRight", "isSheetLiquidGlass",
)

KEYS = (
    "KEY_SHEET_MONET_COLOR", "KEY_SHEET_PRESET_ENABLED",
    "KEY_SHEET_PRESET_ID", "KEY_SHEET_PRESET_REVERSED", "KEY_SHEET_MARGIN_LEFT",
    "KEY_SHEET_MARGIN_RIGHT", "KEY_SHEET_LIQUID_GLASS",
)


JAVA_STUBS = r'''package android.content;
import java.util.Map;
public interface SharedPreferences {
  boolean getBoolean(String key, boolean fallback);
  String getString(String key, String fallback);
  int getInt(String key, int fallback);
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
  private static final String LEGACY_MAIN_MONET_KEY = "theme_monet_extracted";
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
    @Override public int getInt(String key, int fallback) {
      Object value = values.get(key);
      return value instanceof Integer ? (Integer)value : fallback;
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

  private static final class ConfigStore {
    final SharedPreferences prefs;
    ConfigStore(SharedPreferences prefs) { this.prefs = prefs; }
    /* EXTRACTED_CONFIG_METHODS */
  }

  // Recording Android API stubs only: all branching/color selection under test
  // lives in the verbatim production methods inserted into CardProbe below.
  private static final class Color {
    static final int WHITE=0xFFFFFFFF;
    static int alpha(int color){return color>>>24;}
    static int red(int color){return (color>>>16)&255;}
    static int green(int color){return (color>>>8)&255;}
    static int blue(int color){return color&255;}
    static int argb(int a,int r,int g,int b){return (a<<24)|(r<<16)|(g<<8)|b;}
  }
  private static class Drawable {}
  private static final class GradientDrawable extends Drawable {
    static final int RECTANGLE=0;
    static final int LINEAR_GRADIENT=0, RADIAL_GRADIENT=1;
    enum Orientation { TOP_BOTTOM }
    int shape=-1, solidColor, strokeWidth=-1, strokeColor;
    int gradientType=LINEAR_GRADIENT;
    float centerX,centerY,gradientRadius;
    boolean centerSet,radiusSet;
    boolean solidColorSet;
    int[] colors;
    float[] radii;
    Orientation orientation;
    GradientDrawable(){}
    GradientDrawable(Orientation direction,int[] colors){this.orientation=direction;this.colors=colors.clone();}
    void setShape(int value){shape=value;}
    void setCornerRadii(float[] value){radii=value.clone();}
    void setColor(int value){solidColor=value;solidColorSet=true;}
    void setStroke(int width,int color){strokeWidth=width;strokeColor=color;}
    void setGradientType(int value){gradientType=value;}
    void setGradientCenter(float x,float y){centerX=x;centerY=y;centerSet=true;}
    void setGradientRadius(float value){gradientRadius=value;radiusSet=true;}
  }
  private static final class MonetThemeHelper {
    private static final class Palette {
      final int cardBgColor,borderColor;
      Palette(int card,int border){cardBgColor=card;borderColor=border;}
    }
  }
  private static final class DisplayMetrics { float density; }
  private static final class Resources {
    final DisplayMetrics metrics=new DisplayMetrics();
    DisplayMetrics getDisplayMetrics(){return metrics;}
  }
  private static final class CardProbe {
    boolean isDarkMode;
    final Resources resources=new Resources();
    Resources getResources(){return resources;}
    /* EXTRACTED_CARD_METHODS */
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
  private static int mix(int a,int b,double ratio) {
    int result=0xFF000000;
    for(int shift:new int[]{16,8,0})
      result|=((int)Math.round(((a>>>shift)&255)*(1-ratio)+((b>>>shift)&255)*ratio))<<shift;
    return result;
  }
  private static void glassEndpoints(String id,boolean reversed,FixedColorPresets.Colors c) {
    FixedColorPresets.Preset p=FixedColorPresets.get(id);
    int first=reversed?p.endColor:p.startColor, second=reversed?p.startColor:p.endColor;
    equal(c.cardColor,mix(0xFFFFFFFF,first,0.32),id+" glass base must derive from preview first");
    check(c.cardColor!=mix(0xFFFFFFFF,second,0.32),id+" glass base and highlight share the second source");
    if(contrast(c.textColor,second)>=5.0) {
      equal(c.highlightColor,second,id+" readable original endpoint must remain exact");
    } else {
      check(c.highlightColor!=second && c.highlightColor!=0xFFFFFFFF,id+" dark endpoint was not minimally protected");
      contrastAtLeast(c.textColor,c.highlightColor,5.0,id+" dark highlight guard");
      int firstSafe=0;
      for(int step=1;step<=4096;step++) {
        firstSafe=mix(second,0xFFFFFFFF,step/4096.0);
        if(contrast(c.textColor,firstSafe)>=5.0)break;
      }
      for(int shift:new int[]{16,8,0})
        check(Math.abs(((c.highlightColor>>>shift)&255)-((firstSafe>>>shift)&255))<=1,
            id+" guard exceeds necessary white lift or changes hue");
    }
    contrastAtLeast(c.handleColor,c.highlightColor,3.0,id+" drag handle/top");
    MemoryPreferences prefs=new MemoryPreferences();
    prefs.values.put(Constants.KEY_SHEET_PRESET_ID,id);
    prefs.values.put(Constants.KEY_SHEET_PRESET_REVERSED,reversed);
    prefs.values.put(Constants.KEY_SHEET_PRESET_ENABLED,true);
    prefs.values.put(Constants.KEY_SHEET_LIQUID_GLASS,true);
    CardProbe probe=new CardProbe(); probe.resources.metrics.density=1f;
    GradientDrawable drawn=(GradientDrawable)probe.buildCardBackground(
        new ConfigStore(prefs),new MonetThemeHelper.Palette(c.cardColor,0x40303030));
    equal(drawn.colors[0],c.highlightColor,id+" production top must consume protected second");
    equal(drawn.colors[1],mix(0xFFFFFFFF,first,0.32),id+" production middle must consume first");
    // Nominal RGB contrast only. Existing user alpha and unknown content behind
    // the transparent sheet are deliberately not changed or claimed as measured.
    for(int segment=0;segment<2;segment++)for(int step=0;step<=256;step++) {
      int surface=mix(drawn.colors[segment],drawn.colors[segment+1],step/256.0);
      for(int foreground:new int[]{c.textColor,c.textSecondaryColor,c.primaryColor})
        contrastAtLeast(foreground,surface,4.5,id+" transparent Web/native gradient text reversed="+reversed);
    }
  }
  private static void verifyPalette(String id,String name,int start,int end) {
    FixedColorPresets.Preset p=FixedColorPresets.get(id);
    check(p.id.equals(id),id+" id"); check(p.name.equals(name),id+" name");
    equal(p.startColor,start,id+" start endpoint"); equal(p.endColor,end,id+" end endpoint");
    check((p.startColor>>>24)==255 && (p.endColor>>>24)==255,id+" endpoint alpha is not opaque");
    for(boolean reversed:new boolean[]{false,true})for(boolean liquid:new boolean[]{false,true}) {
      FixedColorPresets.Colors c=FixedColorPresets.resolve(id,reversed,liquid);
      int[] roleColors={c.primaryColor,c.containerColor,c.cardColor,c.textColor,
          c.textSecondaryColor,c.inputColor,c.menuColor,c.outlineColor,c.handleColor,c.highlightColor};
      for(int color:roleColors) check((color>>>24)==255,id+" reversed="+reversed+" has translucent output");
      contrastAtLeast(c.primaryColor,c.containerColor,5.0,id+" primary/container reversed="+reversed);
      for(int surface:new int[]{c.cardColor,c.inputColor,c.menuColor}) {
        contrastAtLeast(c.textColor,surface,4.5,id+" body text reversed="+reversed);
        contrastAtLeast(c.textSecondaryColor,surface,4.5,id+" secondary text reversed="+reversed);
      }
      contrastAtLeast(0xFFFFFFFF,c.primaryColor,4.5,id+" white/primary reversed="+reversed);
      if(liquid)glassEndpoints(id,reversed,c);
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
    verifyPalette("orange_navy","橙蓝撞色",argb("FFFF770F"),argb("FF01013E"));
    verifyPalette("mars_rose","马尔斯玫瑰",argb("FF01847F"),argb("FFF9D2E4"));
    verifyPalette("tuoyan_ivory","酡颜牙色",argb("FFED9874"),argb("FFE9EEB9"));
    verifyPalette("forest_spring","幽绿春辰",argb("FF56765E"),argb("FFCBDA99"));
    verifyPalette("royal_sky","皇家碧落",argb("FF28517F"),argb("FFC7E1FA"));
    verifyPalette("slate_lotus","黛蓝藕粉",argb("FF425066"),argb("FFE4C6D0"));
    verifyPalette("indigo_apricot","靛蓝赤香",argb("FF0C567D"),argb("FFEDB79C"));
    verifyPalette("verdigris_cream","铜绿蒸栗",argb("FF549688"),argb("FFF4EAC5"));

    FixedColorPresets.Preset[] first=FixedColorPresets.all();
    check(first.length==15,"preset count must be fifteen");
    String[] ids={"lime_lilac","peach_ice","spring_mist","lilac_blush","mint_rose","cream_sky",
        "cream_lavender","orange_navy","mars_rose","tuoyan_ivory","forest_spring","royal_sky",
        "slate_lotus","indigo_apricot","verdigris_cream"};
    for(int i=0;i<ids.length;i++)check(first[i].id.equals(ids[i]),"preset order or legacy id changed at "+i);
    check(FixedColorPresets.DEFAULT_ID.equals("cream_lavender"),"legacy default changed");
    FixedColorPresets.Preset[] expected=first.clone();
    first[0]=null;
    FixedColorPresets.Preset[] second=FixedColorPresets.all();
    check(second[0]==expected[0],"all() leaked its cached array");
    check(FixedColorPresets.get(null).id.equals(FixedColorPresets.DEFAULT_ID),"null id must fall back to default");
    check(FixedColorPresets.get("").id.equals(FixedColorPresets.DEFAULT_ID),"empty id must fall back to default");
    check(FixedColorPresets.get("not-a-preset").id.equals(FixedColorPresets.DEFAULT_ID),"unknown id must fall back to default");
    Set<FixedColorPresets.Colors> cached=Collections.newSetFromMap(new IdentityHashMap<>());
    for(FixedColorPresets.Preset p:second) {
      check(FixedColorPresets.resolve(p.id,false)==FixedColorPresets.resolve(p.id,false),p.id+" forward result not cached");
      check(FixedColorPresets.resolve(p.id,true)==FixedColorPresets.resolve(p.id,true),p.id+" reverse result not cached");
      check(FixedColorPresets.resolve(p.id,false)!=FixedColorPresets.resolve(p.id,true),p.id+" orientations share mutable result");
      for(boolean reversed:new boolean[]{false,true})for(boolean liquid:new boolean[]{false,true}) {
        FixedColorPresets.Colors c=FixedColorPresets.resolve(p.id,reversed,liquid);
        check(c==FixedColorPresets.resolve(p.id,reversed,liquid),p.id+" material result not cached");
        check(cached.add(c),p.id+" material/direction cache unexpectedly shared");
        if(!liquid)check(c==FixedColorPresets.resolve(p.id,reversed),p.id+" classic API compatibility lost");
        check(FixedColorPresets.resolve("unknown",reversed,liquid)==
            FixedColorPresets.resolve(FixedColorPresets.DEFAULT_ID,reversed,liquid),"unknown material fallback changed");
      }
    }
    check(cached.size()==60,"expected sixty immutable material/direction cache entries");
    for(int i=0;i<7;i++)for(boolean reversed:new boolean[]{false,true}) {
      FixedColorPresets.Preset p=second[i];
      equal(FixedColorPresets.resolve(p.id,reversed,true).highlightColor,
          reversed?p.startColor:p.endColor,p.id+" old seven top endpoints changed");
    }
    for(Field f:FixedColorPresets.Colors.class.getFields())
      check(Modifier.isFinal(f.getModifiers()),"color cache exposes mutable field "+f.getName());
    for(Field f:FixedColorPresets.Preset.class.getFields())
      check(Modifier.isFinal(f.getModifiers()),"preset exposes mutable field "+f.getName());
  }

  private static void sheetTransactionsAndIsolation() {
    for(boolean mainMonet:new boolean[]{false,true}) {
    MemoryPreferences p=new MemoryPreferences(); ConfigStore c=new ConfigStore(p);
    p.values.put(LEGACY_MAIN_MONET_KEY,mainMonet);
    p.values.put("unrelated_preference","untouched");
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
    check(c.getSheetPresetId().equals("cream_sky") && c.isSheetPresetReversed(),"sheet id/reversal not retained");

    commits=p.commits.size(); c.setSheetPresetEnabled(false);
    check(p.commits.size()==commits+1,"disabling sheet preset should write once");
    check(p.commits.get(p.commits.size()-1).equals(Collections.singletonMap(Constants.KEY_SHEET_PRESET_ENABLED,false)),
        "disabling sheet preset changed another preference");
    check(!c.isSheetPresetEnabled() && !c.isSheetMonetColor(),"turning sheet preset off unexpectedly restarted Monet");
    check(!p.getBoolean(Constants.KEY_SHEET_MONET_COLOR,true),"turning sheet preset off changed raw Monet source");
    commits=p.commits.size(); c.setSheetMonetColor(true);
    check(p.commits.size()==commits+1,"enabling sheet Monet must use exactly one write");
    check(!c.isSheetPresetEnabled() && c.isSheetMonetColor(),"explicit sheet Monet enable must disable preset");
    checkLastCommit(p,Constants.KEY_SHEET_MONET_COLOR,Constants.KEY_SHEET_PRESET_ENABLED,true,false,"sheet Monet enable");

    c.setSheetPresetId("lime_lilac"); c.setSheetPresetReversed(false);
    check(c.getSheetPresetId().equals("lime_lilac") && !c.isSheetPresetReversed(),"sheet id/reversal save failed");
    for(FixedColorPresets.Preset preset:FixedColorPresets.all()) {
      c.setSheetPresetId(preset.id);
      check(c.getSheetPresetId().equals(preset.id),"preset id failed to round-trip: "+preset.id);
    }
    for(String id:new String[]{"unknown","",null}) {
      c.setSheetPresetId(id);
      check(c.getSheetPresetId().equals(FixedColorPresets.DEFAULT_ID),"invalid sheet id did not normalize to default: "+id);
      check(FixedColorPresets.DEFAULT_ID.equals(p.values.get(Constants.KEY_SHEET_PRESET_ID)),"invalid sheet id was stored raw");
    }
    // Turning sheet Monet off must not enable a preset or touch other sources.
    commits=p.commits.size(); c.setSheetMonetColor(false);
    check(p.commits.size()==commits+1,"disabling sheet Monet should write once");
    check(p.commits.get(p.commits.size()-1).equals(Collections.singletonMap(Constants.KEY_SHEET_MONET_COLOR,false)),
        "disabling sheet Monet changed another preference");
    check(!c.isSheetPresetEnabled() && !c.isSheetMonetColor(),"disabling sheet Monet unexpectedly enabled another source");
    check(without(snapshot(p),Constants.KEY_SHEET_PRESET_ENABLED,Constants.KEY_SHEET_MONET_COLOR,
        Constants.KEY_SHEET_PRESET_ID,Constants.KEY_SHEET_PRESET_REVERSED)
        .equals(without(before,Constants.KEY_SHEET_PRESET_ENABLED,Constants.KEY_SHEET_MONET_COLOR,
        Constants.KEY_SHEET_PRESET_ID,Constants.KEY_SHEET_PRESET_REVERSED)),"sheet edits changed original main Monet or unrelated preferences");
    for(Map<String,Object> commit:p.commits)
      check(!commit.containsKey(LEGACY_MAIN_MONET_KEY),"sheet transaction wrote the original main Monet preference");
    }
  }

  private static void legacyDefaultsAndRawConflict() {
    MemoryPreferences p=new MemoryPreferences(); ConfigStore c=new ConfigStore(p);
    check(!c.isSheetPresetEnabled() && c.getSheetPresetId().equals(FixedColorPresets.DEFAULT_ID)
        && !c.isSheetPresetReversed() && !c.isSheetMonetColor(),"empty preferences changed original color defaults");
    check(c.isSheetLiquidGlass() && c.getSheetMarginLeft()==0 && c.getSheetMarginRight()==0,
        "original sheet material or margin defaults changed");
    p.values.put(LEGACY_MAIN_MONET_KEY,true);
    p.values.put(Constants.KEY_SHEET_MONET_COLOR,true);
    check(!c.isSheetPresetEnabled() && c.getSheetPresetId().equals(FixedColorPresets.DEFAULT_ID)
        && !c.isSheetPresetReversed(),"missing sheet preset keys changed legacy defaults");
    check(c.isSheetMonetColor(),"legacy sheet Monet preference was not preserved");

    p.values.put(Constants.KEY_SHEET_PRESET_ENABLED,true);
    check(!c.isSheetMonetColor(),"enabled sheet preset must win when stored raw Monet flags conflict");
    check(p.getBoolean(LEGACY_MAIN_MONET_KEY,false),"sheet source conflict changed original main Monet preference");
    p.values.put(Constants.KEY_SHEET_PRESET_ID,"unknown-legacy-id");
    check(c.getSheetPresetId().equals(FixedColorPresets.DEFAULT_ID),"unknown stored sheet id must fall back to default");
    check(p.commits.isEmpty(),"reading defaults/legacy sources unexpectedly wrote preferences");
  }

  private static void cardBackgroundCase(String id,boolean reversed,boolean presetEnabled,
      boolean dark,boolean liquid,int alpha,int rgb,int left,int right,float density) {
    MemoryPreferences p=new MemoryPreferences(); ConfigStore cfg=new ConfigStore(p);
    p.values.put(Constants.KEY_SHEET_PRESET_ID,id);
    p.values.put(Constants.KEY_SHEET_PRESET_REVERSED,reversed);
    p.values.put(Constants.KEY_SHEET_PRESET_ENABLED,presetEnabled);
    p.values.put(Constants.KEY_SHEET_LIQUID_GLASS,liquid);
    p.values.put(Constants.KEY_SHEET_MARGIN_LEFT,left);
    p.values.put(Constants.KEY_SHEET_MARGIN_RIGHT,right);
    p.values.put(LEGACY_MAIN_MONET_KEY,true);
    Map<String,Object> before=snapshot(p);
    CardProbe probe=new CardProbe(); probe.isDarkMode=dark;
    probe.resources.metrics.density=density;
    int cardColor=(alpha<<24)|(rgb&0xFFFFFF), borderColor=0x6E91A4B7;
    MonetThemeHelper.Palette palette=new MonetThemeHelper.Palette(cardColor,borderColor);
    String label=id+" reversed="+reversed+" preset="+presetEnabled+" dark="+dark
        +" liquid="+liquid+" alpha="+alpha+" rgb="+Integer.toHexString(rgb)
        +" margins="+left+","+right+" density="+density;
    Drawable result=probe.buildCardBackground(cfg,palette);
    check(result instanceof GradientDrawable,label+" drawable type changed");
    GradientDrawable drawable=(GradientDrawable)result;
    check(drawable.shape==GradientDrawable.RECTANGLE,label+" shape changed");
    equal(drawable.strokeColor,borderColor,label+" border color/alpha changed");
    check(drawable.strokeWidth==(int)(density+0.5f),label+" 1dp stroke width changed");
    float top=(int)(24*density+0.5f), bottomLeft=left>0?top:0f, bottomRight=right>0?top:0f;
    check(Arrays.equals(drawable.radii,new float[]{top,top,top,top,bottomRight,bottomRight,bottomLeft,bottomLeft}),
        label+" 24dp/top and margin-dependent bottom corners changed");
    boolean aurora=presetEnabled && !dark && liquid;
    equal(drawable.gradientType,aurora?GradientDrawable.RADIAL_GRADIENT:GradientDrawable.LINEAR_GRADIENT,
        label+" only light preset material may use radial Aurora");
    check(drawable.centerSet==aurora && drawable.radiusSet==aurora,
        label+" Aurora geometry leaked into dark/non-preset/classic mode");
    if(aurora) {
      check(drawable.centerX==1f && drawable.centerY==0.1f,label+" preset Aurora center must shift down by 10% card height from its original upper-right position");
      check(drawable.gradientRadius==(int)(800*density+0.5f),label+" preset Aurora radius must be 800dp");
    }
    if (!liquid) {
      check(drawable.colors==null && drawable.orientation==null && drawable.solidColorSet,
          label+" classic card must remain a solid fill");
      equal(drawable.solidColor,cardColor,label+" classic card background/alpha changed");
    } else {
      check(!drawable.solidColorSet && drawable.orientation==GradientDrawable.Orientation.TOP_BOTTOM,
          label+" liquid card orientation/fill changed");
      check(drawable.colors!=null && drawable.colors.length==3,label+" gradient stop count changed");
      equal(drawable.colors[1],cardColor,label+" middle gradient stop/alpha changed");
      int r=(rgb>>>16)&255, g=(rgb>>>8)&255, b=rgb&255;
      if (dark) {
        equal(drawable.colors[0],Color.argb(Math.min(255,(int)(alpha*1.18f)),
            Math.min(255,r+45),Math.min(255,g+52),Math.min(255,b+75)),label+" old dark highlight formula changed");
        equal(drawable.colors[2],Color.argb((int)(alpha*0.90f),Math.max(0,r-4),
            Math.max(0,g-4),Math.max(0,b-4)),label+" old dark bottom formula changed");
      } else {
        int highlightRgb=presetEnabled?FixedColorPresets.resolve(id,reversed,true).highlightColor:0xFFFFFFFF;
        equal(drawable.colors[0]&0xFFFFFF,highlightRgb&0xFFFFFF,
            label+(presetEnabled?" top RGB must consume protected preview second":" non-preset top must stay white"));
        equal(drawable.colors[0]>>>24,Math.min(255,(int)(alpha*1.10f)),label+" original light top alpha changed");
        equal(drawable.colors[2],Color.argb((int)(alpha*0.88f),Math.max(0,r-8),
            Math.max(0,g-8),Math.max(0,b-6)),label+" original light bottom formula changed");
      }
    }
    equal(palette.cardBgColor,cardColor,label+" palette card color changed");
    equal(palette.borderColor,borderColor,label+" palette border color changed");
    check(p.commits.isEmpty() && snapshot(p).equals(before),label+" background construction wrote preferences");
  }

  private static int productionCardBackgrounds() {
    int cases=0;
    // Include low/high channels to exercise clamp boundaries, plus actual preset
    // card surfaces; inspect recorded calls rather than duplicating the renderer.
    for(FixedColorPresets.Preset preset:FixedColorPresets.all())
      for(boolean reversed:new boolean[]{false,true})
        for(boolean enabled:new boolean[]{false,true})
          for(boolean dark:new boolean[]{false,true})
            for(boolean liquid:new boolean[]{false,true})
              for(int alpha:new int[]{0,1,128,231,255})
                for(int rgb:new int[]{0x03405A,0xF4FBFE,FixedColorPresets.resolve(preset.id,reversed,liquid).cardColor&0xFFFFFF})
                  for(int[] margins:new int[][]{{0,0},{6,0},{0,8},{6,8}})
                    for(float density:new float[]{1f,2.625f}) {
                      cardBackgroundCase(preset.id,reversed,enabled,dark,liquid,alpha,rgb,margins[0],margins[1],density);
                      cases++;
                    }
    for(boolean reversed:new boolean[]{false,true}) {
      cardBackgroundCase("unknown-legacy-id",reversed,true,false,true,128,0xEBF4FF,0,0,1f);
      cases++;
    }
    check(cases==28802,"card matrix lost coverage: "+cases);
    return cases;
  }

  public static void main(String[] args) throws Exception {
    palettesAndCache();
    sheetTransactionsAndIsolation();
    legacyDefaultsAndRawConflict();
    int cardCases=productionCardBackgrounds();
    System.out.println("Color preset regressions passed: 15 production palettes / 30 contrast directions / 60 material caches; "
        +"sheet atomic config, legacy defaults/main Monet isolation; "+cardCases+" production card method cases; "
        +"first/second source separation + guarded dark endpoints + full RGB gradient contrast; "
        +"three-stop 800dp preset Aurora shifted down by 10% card height / unchanged classic, dark and non-preset materials; "
        +"main Monet XML/API removal + 70% light glass / unchanged dark glass / 400dp Aurora checks (JVM only, no Android rendering).");
  }
}
'''


def main():
    presets_source = PRESETS.read_text(encoding="utf-8")
    config_source = CONFIG.read_text(encoding="utf-8")
    constants_source = CONSTANTS.read_text(encoding="utf-8")
    verify_main_theme_and_resources(config_source, constants_source)
    verify_preset_consumers()
    methods = "\n".join(extract_method(config_source, name) for name in CONFIG_METHODS)
    sheet_source = SHEET.read_text(encoding="utf-8")
    card_methods = "\n".join(extract_method(sheet_source, name) for name in
                             ("buildCardBackground", "calculateCardCornerRadii", "dpToPx"))
    constants_class = ("package com.deepseekharness.app.util;\npublic final class Constants {\n" +
                       extract_constants(constants_source, KEYS) + "\n}\n")
    java_test = JAVA_TEST.replace("/* EXTRACTED_CONFIG_METHODS */", methods)
    java_test = java_test.replace("/* EXTRACTED_CARD_METHODS */", card_methods)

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
