#!/usr/bin/env python3
"""Check SSH XML composition and compile real card construction with Java stubs.

Requires Python 3 and a JDK. This checks source/XML contracts and deterministic
view-tree state only. It does not inflate Android resources, render pixels,
measure text, run an APK, contact a host, or validate a physical Android device.
"""
from pathlib import Path
import importlib.util
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[1]
UI = ROOT / "app/src/main/java/com/deepseekharness/app/ui"
ANDROID = "{http://schemas.android.com/apk/res/android}"


def check_dialog_layout():
    root = ET.parse(ROOT / "app/src/main/res/layout/dialog_ssh.xml").getroot()
    nodes = list(root.iter())
    ids = [node.get(ANDROID + "id") for node in nodes if node.get(ANDROID + "id")]
    assert len(ids) == len(set(ids)), "duplicate SSH dialog resource IDs"
    by_id = {node.get(ANDROID + "id"): node for node in nodes}
    title, body, positive, negative = [by_id["@+id/" + name] for name in
        ("sshDialogTitle", "sshDialogBody", "sshDialogConfirm", "sshDialogCancel")]
    cards = [node for node in nodes if node.tag.endswith(".ModernCardView")]
    assert len(cards) == 1, "SSH dialog must have one complete Skia card"
    card = cards[0]
    assert all(node in list(card.iter()) for node in (title, body, positive, negative)), \
        "dialog title/body/actions must share one Skia card"
    parents = {child: node for node in nodes for child in node}
    scroll = parents[body]
    assert scroll.tag.endswith(".MaxHeightNestedScrollView") and scroll.get(ANDROID + "maxHeight"), \
        "SSH dialog body must have bounded scrolling"
    assert positive not in list(scroll.iter()) and negative not in list(scroll.iter()), \
        "dialog actions must remain outside the body scroller"
    assert title.tag == "TextView" and body.tag == "LinearLayout", "dialog text/body widget types drifted"
    assert positive.tag == negative.tag == "Button", "dialog actions must use internal buttons"
    for button in (positive, negative):
        assert button.get(ANDROID + "minHeight") == "48dp", "dialog action touch target regressed"
        assert button.get(ANDROID + "layout_height") == "wrap_content", "action cannot grow with font size"


STUBS = r'''
import java.util.*;
import java.util.function.Consumer;
class Context {
    Resources getResources() { return new Resources(); }
    int getColor(int value) { return value; }
}
class Resources {
    static class Metrics { float density = 1; }
    Metrics getDisplayMetrics() { return new Metrics(); }
}
class View {
    static final int VISIBLE = 0, GONE = 8;
    int visibility = VISIBLE, left, right, minHeight;
    String description = "";
    Object params;
    Consumer<View> listener;
    final Map<Integer, View> ids = new HashMap<>();
    void setVisibility(int value) { visibility = value; }
    void setLayoutParams(Object value) { params = value; }
    Object getLayoutParams() { return params; }
    void setPadding(int l, int t, int r, int b) { left = l; right = r; }
    int getPaddingLeft() { return left; }
    int getPaddingRight() { return right; }
    void setMinimumHeight(int value) { minHeight = value; }
    void setBackgroundResource(int value) {}
    void setBackgroundTintList(Object value) {}
    void setClickable(boolean value) {}
    void setFocusable(boolean value) {}
    void setContentDescription(String value) { description = value; }
    void setOnClickListener(Consumer<View> value) { listener = value; }
    void click() { if (listener == null) throw new AssertionError("missing listener"); listener.accept(this); }
    @SuppressWarnings("unchecked") <T extends View> T findViewById(int id) { return (T) ids.get(id); }
}
class ViewGroup extends View {
    static class LayoutParams {
        static final int MATCH_PARENT = -1, WRAP_CONTENT = -2;
        int width, height;
        LayoutParams(int w, int h) { width = w; height = h; }
    }
}
class LinearLayout extends ViewGroup {
    static final int VERTICAL = 1, HORIZONTAL = 0;
    final List<View> children = new ArrayList<>();
    LinearLayout(Context context) {}
    void addView(View value) { children.add(value); }
    void removeAllViews() { children.clear(); }
    void setOrientation(int value) {}
    void setGravity(int value) {}
    static class LayoutParams extends ViewGroup.LayoutParams {
        int startMargin; float weight;
        LayoutParams(int w, int h) { super(w, h); }
        LayoutParams(int w, int h, float weight) { super(w, h); this.weight = weight; }
        void setMarginStart(int value) { startMargin = value; }
        void setMargins(int l, int t, int r, int b) {}
    }
}
class TextView extends View {
    String text = ""; int maxLines;
    TextView(Context context) {}
    void setText(String value) { text = value; }
    void setTextSize(int unit, float value) {}
    void setTypeface(Object value) {}
    void setTextColor(int value) {}
    void setMaxLines(int value) { maxLines = value; }
    void setEllipsize(Object value) {}
    void setGravity(int value) {}
}
class Button extends TextView { Button(Context context) { super(context); } }
class ImageView extends View {
    float rotation;
    ImageView(Context context) {}
    void setImageResource(int value) {}
    void setRotation(float value) { rotation = value; }
    ImageView animate() { return this; }
    ImageView rotation(float value) { rotation = value; return this; }
    ImageView setDuration(long value) { return this; }
    void start() {}
}
class ModernCardView extends LinearLayout {
    ModernCardView(Context context) { super(context); }
    void setCardRadius(float value) {}
    void setClipToOutline(boolean value) {}
}
class ModernBadgeView extends View {
    boolean success; String label;
    ModernBadgeView(Context context) {}
    void setBadge(boolean success, String label) { this.success = success; this.label = label; }
}
class MonetEngine {
    static class PaletteInfo { int primaryColor = 42; }
    static PaletteInfo resolveCurrentPalette(Context context) { return new PaletteInfo(); }
    static void applyToViewTree(View root, PaletteInfo palette) {}
}
class LayoutInflater {
    final Context context;
    LayoutInflater(Context context) { this.context = context; }
    static LayoutInflater from(Context context) { return new LayoutInflater(context); }
    // This map is an ID/type fixture, not Android resource inflation. The real
    // XML's hierarchy and button sizing are separately checked above in Python.
    View inflate(int resource, Object parent, boolean attach) {
        if (resource != R.layout.dialog_ssh) throw new AssertionError("unexpected layout");
        View root = new View();
        root.ids.put(R.id.sshDialogTitle, new TextView(context));
        root.ids.put(R.id.sshDialogBody, new LinearLayout(context));
        for (int id : new int[]{R.id.sshDialogConfirm, R.id.sshDialogCancel}) {
            Button button = new Button(context);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            lp.setMarginStart(8); button.setLayoutParams(lp); root.ids.put(id, button);
        }
        return root;
    }
}
class R {
    static class layout { static final int dialog_ssh = 1; }
    static class id { static final int sshDialogTitle = 1, sshDialogBody = 2, sshDialogConfirm = 3, sshDialogCancel = 4; }
    static class color { static final int text = 1, text_muted = 2, primary = 3, err = 4; }
    static class drawable {
        static final int ic_chevron_down = 1, bg_input = 2, m3_btn_tonal_expressive = 3,
            m3_btn_tonal_small = 4, bg_btn_danger_small = 5;
    }
}
class TypedValue { static final int COMPLEX_UNIT_SP = 2; }
class Gravity { static final int CENTER_VERTICAL = 1, CENTER = 2; }
class TextUtils { static boolean isEmpty(String value) { return value == null || value.isEmpty(); } }
class ToastHelper { static void show(Context context, String value) {} }
class android {
    static class graphics { static class Typeface { static final Object DEFAULT_BOLD = new Object(); } }
    static class text { static class TextUtils { static class TruncateAt { static final Object END = new Object(); } } }
    static class content { static class res { static class ColorStateList {
        static Object valueOf(int color) { return color; }
    } } }
}
class SshManager {
    static class HostProfile {
        String name, host = "example.invalid", user = "tester", identityFile = "", password = "";
        int port = 22;
        HostProfile(String name) { this.name = name; }
        boolean hasPassword() { return !password.isEmpty(); }
        String getSshCommand() { return "fixture-command"; }
    }
    final List<HostProfile> hosts = new ArrayList<>();
    List<HostProfile> getSavedHosts() { return hosts; }
    void deleteHost(String name) { hosts.removeIf(h -> h.name.equals(name)); }
}
'''


HARNESS = r'''
class SshSurfaceRegression {
    final Context context = new Context();
    final LinearLayout layoutHosts = new LinearLayout(context);
    final TextView tvEmptyHosts = new TextView(context);
    final SshManager sshManager = new SshManager();
    final Set<String> expandedSshHosts = new HashSet<>();
    final Map<String, String> sshCheckStatus = new HashMap<>();
    int trusts, tests, copies, pushes, passwords, environment, details;
    Context requireContext() { return context; }
    void withTrustedSshHost(SshManager.HostProfile h, Runnable action) { trusts++; action.run(); }
    void testSshConnectionAsync(SshManager.HostProfile h) { tests++; }
    void copyToClipboard(String value) { copies++; }
    void pushKeyToHostAsync(SshManager.HostProfile h, String password) { pushes++; }
    void showSshPasswordDialog(SshManager.HostProfile h) { passwords++; }
    void checkSshEnvironmentAsync(SshManager.HostProfile h) { environment++; }
    void showSshDetails(String title, String message) { details++; }
    static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    ModernCardView card() { return (ModernCardView) layoutHosts.children.get(0); }
    LinearLayout header() { return (LinearLayout) card().children.get(0); }
    LinearLayout actions() { return (LinearLayout) card().children.get(2); }
    TextView action(int row, int column) {
        return (TextView) ((LinearLayout) actions().children.get(row)).children.get(column);
    }
    static void emptyListClearsExpansion() {
        SshSurfaceRegression f = new SshSurfaceRegression(); f.expandedSshHosts.add("removed");
        f.renderHostList(List.of());
        check(f.layoutHosts.children.isEmpty() && f.expandedSshHosts.isEmpty()
            && f.tvEmptyHosts.visibility == View.VISIBLE, "empty list left stale cards/expansion");
    }
    static void hostCardExpandsWithoutRebuilding() {
        SshSurfaceRegression f = new SshSurfaceRegression(); SshManager.HostProfile host = new SshManager.HostProfile("fixture");
        f.expandedSshHosts.add("removed"); f.renderHostList(List.of(host));
        ModernCardView card = f.card(); LinearLayout header = f.header(), actions = f.actions();
        TextView status = (TextView) card.children.get(1);
        check(f.tvEmptyHosts.visibility == View.GONE && actions.visibility == View.GONE && status.maxLines == 2
            && !f.expandedSshHosts.contains("removed"), "initial card state or stale expansion incorrect");
        check(actions.children.size() == 3, "host actions must use three compact rows");
        for (View view : actions.children) {
            LinearLayout row = (LinearLayout) view;
            check(row.children.size() == 2, "host action row must have two controls");
            for (View button : row.children) {
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) button.getLayoutParams();
                check(lp.width == 0 && lp.weight == 1 && lp.height == ViewGroup.LayoutParams.WRAP_CONTENT
                    && button.minHeight >= 36, "host action cannot share space or grow for larger text");
            }
        }
        header.click();
        check(f.card() == card && actions.visibility == View.VISIBLE && status.maxLines == Integer.MAX_VALUE
            && f.expandedSshHosts.contains("fixture") && header.description.contains("已展开"),
            "expand rebuilt card, hid full status or lost accessible state");
        header.click();
        check(f.card() == card && actions.visibility == View.GONE && status.maxLines == 2
            && !f.expandedSshHosts.contains("fixture"), "collapse failed to preserve card");
    }
    static void badgeDoesNotClaimConnectivity() {
        for (String password : new String[]{"", "fixture-secret"}) {
            SshSurfaceRegression f = new SshSurfaceRegression(); SshManager.HostProfile host = new SshManager.HostProfile("fixture");
            host.password = password; f.renderHostList(List.of(host));
            ModernBadgeView badge = (ModernBadgeView) f.header().children.get(1);
            check(!badge.success && badge.label.equals(password.isEmpty() ? "密钥" : "密码")
                && badge.description.contains("请检查"), "auth method badge claims verified connection readiness");
        }
    }
    static void hostActionsKeepTheirTargets() {
        SshSurfaceRegression f = new SshSurfaceRegression(); SshManager.HostProfile host = new SshManager.HostProfile("fixture");
        f.sshManager.hosts.add(host); f.renderHostList(f.sshManager.hosts);
        f.action(0, 0).click(); f.action(0, 1).click(); f.action(1, 0).click(); f.action(1, 1).click(); f.action(2, 0).click();
        check(f.tests == 1 && f.copies == 1 && f.environment == 1 && f.details == 1 && f.passwords == 1
            && f.pushes == 0 && f.trusts == 4, "host controls lost action/trust target");
        host.password = "fixture-secret"; f.action(2, 0).click();
        check(f.pushes == 1 && f.passwords == 1, "saved password host used wrong public-key push flow");
        f.action(2, 1).click();
        check(f.sshManager.hosts.isEmpty() && f.layoutHosts.children.isEmpty(), "delete failed to update host list");
    }
    static void realDialogConstructorBindsLabelsAndOptionalCancel() {
        Context context = new Context();
        for (String cancel : new String[]{null, "取消"}) {
            SshDialogContent content = new SshDialogContent(context, "fixture title", "继续", cancel);
            TextView title = content.root.findViewById(R.id.sshDialogTitle);
            check(title.text.equals("fixture title") && content.positive.text.equals("继续")
                && content.body == content.root.<LinearLayout>findViewById(R.id.sshDialogBody),
                "real dialog constructor lost title/body/button bindings");
            check(cancel == null ? content.negative.visibility == View.GONE
                && ((LinearLayout.LayoutParams) content.positive.getLayoutParams()).startMargin == 0
                : content.negative.visibility == View.VISIBLE && content.negative.text.equals(cancel),
                "optional cancel left incorrect visibility or positive margin");
        }
    }
    public static void main(String[] args) {
        Runnable[] tests = {SshSurfaceRegression::emptyListClearsExpansion,
            SshSurfaceRegression::hostCardExpandsWithoutRebuilding, SshSurfaceRegression::badgeDoesNotClaimConnectivity,
            SshSurfaceRegression::hostActionsKeepTheirTargets, SshSurfaceRegression::realDialogConstructorBindsLabelsAndOptionalCancel};
        for (Runnable test : tests) test.run();
        System.out.println("SSH surface tests passed: " + tests.length
            + " Java scenarios + XML composition (source/view-tree stubs; no Android rendering/device validation).");
    }
    __PRODUCTION_METHODS__
}
'''


def main():
    check_dialog_layout()
    spec = importlib.util.spec_from_file_location("ssh_ui_regression", ROOT / "tools/test-ssh-ui.py")
    ui_tests = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(ui_tests)
    source = (UI / "ExternalConnectFragment.java").read_text(encoding="utf-8")
    methods = [ui_tests.extract_method(source, name) for name in
               ("renderHostList", "sshActionRow", "sshSecondaryButton")]
    # Only package/import declarations change; production class/method bodies are
    # compiled intact against this file's explicit, non-Android fixture types.
    content = re.sub(r"^(?:package|import) [^\n]+\n", "", (UI / "SshDialogContent.java").read_text(encoding="utf-8"), flags=re.M)
    java = STUBS + content + HARNESS.replace("__PRODUCTION_METHODS__", "\n\n".join(methods))
    with tempfile.TemporaryDirectory(prefix="dsha-ssh-surface-") as tmp:
        src = Path(tmp) / "SshSurfaceRegression.java"
        src.write_text(java, encoding="utf-8")
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", tmp, str(src)], check=True, timeout=60)
        subprocess.run(["java", "-cp", tmp, "SshSurfaceRegression"], check=True, timeout=30)


if __name__ == "__main__":
    main()
