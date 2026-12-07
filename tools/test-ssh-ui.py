#!/usr/bin/env python3
"""Exercise extracted SSH UI production methods with deterministic Java stubs.

Requires Python 3 and a JDK. No APK/Gradle build, Android runtime, network, root
command, credential file or device UI is used. Separate manual queues model the
worker and main thread, including delayed Dialog.OnDismiss delivery. The tests
cover callback ordering and state transitions, not Android rendering or timing.
"""
from pathlib import Path
import re
import subprocess
import tempfile


ROOT = Path(__file__).resolve().parents[1]
JAVA = ROOT / "app/src/main/java/com/deepseekharness/app/ui/ExternalConnectFragment.java"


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
            if ch == '"': state = "string"
            elif ch == "'": state = "char"
            elif ch == "/" and nxt == "/": state = "line"
            elif ch == "/" and nxt == "*": state = "block"; i += 1
            elif ch == "{": depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    return source[match.start():i + 1]
        elif state in ("string", "char"):
            if ch == "\\": i += 1
            elif (state == "string" and ch == '"') or (state == "char" and ch == "'"):
                state = "code"
        elif state == "line" and ch == "\n": state = "code"
        elif state == "block" and ch == "*" and nxt == "/": state = "code"; i += 1
        i += 1
    raise AssertionError(f"unclosed production method: {name}")


STUBS = r'''
import java.util.*;
import java.util.function.Consumer;
import com.deepseekharness.app.core.SshCheckState;

class SharedPreferences {
    final Map<String, String> values = new HashMap<>();
    String getString(String key, String fallback) { return values.getOrDefault(key, fallback); }
    Map<String, String> getAll() { return new HashMap<>(values); }
    Editor edit() { return new Editor(); }
    class Editor {
        final Map<String, String> writes = new HashMap<>();
        final Set<String> removes = new HashSet<>();
        boolean cleared;
        Editor putString(String key, String value) { writes.put(key, value); return this; }
        Editor remove(String key) { removes.add(key); return this; }
        Editor clear() { cleared = true; return this; }
        void apply() { if (cleared) values.clear(); for (String key : removes) values.remove(key); values.putAll(writes); }
    }
}

class ManualQueue {
    final ArrayDeque<Runnable> pending = new ArrayDeque<>();
    void post(Runnable task) { pending.addLast(task); }
    void runNext() {
        if (pending.isEmpty()) throw new AssertionError("expected pending callback");
        pending.removeFirst().run();
    }
    void runAll() { while (!pending.isEmpty()) runNext(); }
}
class ManualExecutor extends ManualQueue {
    boolean stopped;
    void execute(Runnable task) {
        if (stopped) throw new IllegalStateException("executor already shut down");
        post(task);
    }
    boolean isShutdown() { return stopped; }
    void shutdown() { stopped = true; }
}
class Context {
    final ManualQueue main;
    androidx.appcompat.app.AlertDialog lastDialog;
    final ArrayList<String> notices = new ArrayList<>();
    Context(ManualQueue main) { this.main = main; }
    Resources getResources() { return new Resources(); }
    int getColor(int resource) { return resource; }
}
class Resources {
    static class DisplayMetrics { final float density = 1f; }
    DisplayMetrics getDisplayMetrics() { return new DisplayMetrics(); }
}
class TypedValue { static final int COMPLEX_UNIT_SP = 2; }
class Gravity { static final int TOP = 1, START = 2; }
class InputType {
    static final int TYPE_CLASS_TEXT = 1, TYPE_TEXT_FLAG_MULTI_LINE = 2,
        TYPE_TEXT_FLAG_NO_SUGGESTIONS = 4, TYPE_TEXT_VARIATION_PASSWORD = 8;
}
class R {
    static class color { static final int text = 1, text_muted = 2; }
    static class drawable { static final int bg_input = 1; }
}
class android {
    static class graphics {
        static class Typeface { static final Object MONOSPACE = new Object(); }
    }
}
class View {
    boolean enabled = true;
    void setEnabled(boolean value) { enabled = value; }
    void setBackgroundResource(int resource) {}
    void setPadding(int left, int top, int right, int bottom) {}
}
class TextView extends View {
    String text = "";
    TextView() {}
    TextView(Context context) {}
    void setText(String value) { text = value; }
    CharSequence getText() { return text; }
    void setTextSize(int unit, float size) {}
    void setTextColor(int color) {}
    void setHintTextColor(int color) {}
    void setTypeface(Object typeface) {}
    void setGravity(int gravity) {}
}
class EditText extends TextView {
    EditText() {}
    EditText(Context context) { super(context); }
    void setInputType(int type) {}
    void setMinLines(int lines) {}
    void setHint(String hint) {}
}
class CheckBox extends TextView {
    boolean checked;
    CheckBox(Context context) { super(context); }
    void setChecked(boolean checked) { this.checked = checked; }
    boolean isChecked() { return checked; }
}
class ViewGroup extends View {
    static class LayoutParams {
        static final int MATCH_PARENT = -1, WRAP_CONTENT = -2;
        LayoutParams(int width, int height) {}
    }
}
class LinearLayout extends View {
    final List<View> children = new ArrayList<>();
    void addView(View child) { children.add(child); }
    void addView(View child, LayoutParams params) { children.add(child); }
    static class LayoutParams extends ViewGroup.LayoutParams {
        LayoutParams(int width, int height) { super(width, height); }
    }
}
class Button extends TextView {
    Consumer<Button> listener;
    void setOnClickListener(Consumer<Button> value) { listener = value; }
    void click() {
        if (listener == null) throw new AssertionError("missing listener");
        if (enabled) listener.accept(this);
    }
}
// The card's Android drawing/layout is deliberately not simulated. This fixture
// preserves its public composition contract so production callback methods must
// attach body text and button handlers to the same custom content root.
class SshDialogContent {
    static class Root extends View {
        final SshDialogContent content;
        Root(SshDialogContent content) { this.content = content; }
    }
    final View root = new Root(this);
    final LinearLayout body = new LinearLayout();
    final Button positive = new Button(), negative = new Button();
    final String title, positiveText, negativeText;
    SshDialogContent(Context context, String title, String positiveText, String negativeText) {
        this.title = title; this.positiveText = positiveText; this.negativeText = negativeText;
    }
    String bodyText() {
        StringBuilder text = new StringBuilder();
        for (View child : body.children) {
            if (child instanceof TextView) text.append(((TextView) child).getText());
        }
        return text.toString();
    }
}
class TextUtils {
    static boolean isEmpty(CharSequence value) { return value == null || value.length() == 0; }
}
class ToastHelper {
    static void show(Context context, String text) { context.notices.add(text); }
}
class FragmentStub {
    boolean added = true;
    Object view = new Object();
    boolean isAdded() { return added; }
    Object getView() { return view; }
    public void onDestroyView() { view = null; }
}
// Nested names keep the extracted production type names unchanged.
class androidx {
    static class appcompat {
        static class app {
            static class AlertDialog {
                final Context context;
                Consumer<AlertDialog> onDismiss;
                boolean shown;
                boolean cancelable = true;
                SshDialogContent content;
                AlertDialog(Context context) { this.context = context; }
                void setOnDismissListener(Consumer<AlertDialog> listener) { onDismiss = listener; }
                void show() { shown = true; context.lastDialog = this; }
                boolean isShowing() { return shown; }
                void setCancelable(boolean value) { cancelable = value; }
                void dismiss() {
                    if (!shown) return;
                    shown = false;
                    // Android Dialog dispatches dismissal through a main-thread message.
                    Consumer<AlertDialog> captured = onDismiss;
                    if (captured != null) context.main.post(() -> captured.accept(this));
                }
            }
        }
    }
}
class DshaDialogBuilder {
    final androidx.appcompat.app.AlertDialog dialog;
    DshaDialogBuilder(Context context) { dialog = new androidx.appcompat.app.AlertDialog(context); }
    DshaDialogBuilder setView(View root) {
        if (!(root instanceof SshDialogContent.Root))
            throw new AssertionError("SSH dialog must use the complete custom card root");
        dialog.content = ((SshDialogContent.Root) root).content;
        return this;
    }
    androidx.appcompat.app.AlertDialog create() { return dialog; }
}
class SshManager {
    static class ConfigSnapshot {
        final String content, snapshot, error;
        ConfigSnapshot(String content, String snapshot, String error) {
            this.content = content; this.snapshot = snapshot; this.error = error;
        }
    }
    static class HostProfile {
        String name, host, user, identityFile, password;
        int port;
        HostProfile(String name, String host, int port, String user, String identity, String password) {
            this.name = name; this.host = host; this.port = port; this.user = user;
            this.identityFile = identity; this.password = password;
        }
        boolean hasPassword() { return password != null && !password.isEmpty(); }
    }
    static class HostTrust {
        String state, oldFingerprints = "old-fixture", newFingerprints = "new-fixture", message = "fixture diagnostic";
        HostTrust(String state) { this.state = state; }
    }
    static class TestResult {
        boolean success;
        boolean needsPassword;
        String message = "fixture diagnostic";
        TestResult(boolean success) { this.success = success; }
        boolean isSuccess() { return success; }
        boolean isNeedPassword() { return needsPassword; }
    }
    HostTrust trust = new HostTrust("known");
    String checkSnapshot = "snapshot-1";
    Runnable afterInspection = () -> {}, afterConnection = () -> {}, afterEnvironment = () -> {}, afterPush = () -> {};
    final List<HostProfile> hosts = new ArrayList<>(List.of(host()));
    TestResult confirmation = new TestResult(true);
    ConfigSnapshot configSnapshot = new ConfigSnapshot("Host fixture\n  HostName example.invalid\n", "revision-1", "");
    TestResult configResult = new TestResult(true), passwordResult = new TestResult(true);
    int configReads, configSaves, passwordTests, passwordSaves, keyPushes;
    ConfigSnapshot lastConfigSnapshot;
    String lastConfigText, lastPassword;
    int inspections, confirmations, saves, snapshotReads;
    boolean saveSucceeds = true;
    HostProfile lastSaved;
    HostTrust inspectHostTrust(HostProfile host) { inspections++; afterInspection.run(); return trust; }
    String readCheckSnapshot(HostProfile host) { snapshotReads++; return checkSnapshot; }
    TestResult confirmHostTrust(HostProfile host, HostTrust observed) {
        if (observed != trust) throw new AssertionError("confirmation lost inspected snapshot");
        confirmations++; return confirmation;
    }
    String getPublicKey() { return "public-fixture"; }
    List<HostProfile> getSavedHosts() { return hosts; }
    static HostProfile host() { return new HostProfile("fixture", "example.invalid", 22, "tester", "", ""); }
    static String validateHost(HostProfile host) { return ""; }
    String saveCustomPrivateKey(String name, String content) { return "/fixture/key"; }
    String importPrivateKeyFromBytes(String name, byte[] content) { return "/fixture/key"; }
    boolean saveHost(HostProfile host) { saves++; lastSaved = host; return saveSucceeds; }
    ConfigSnapshot readConfigSnapshot() { configReads++; return configSnapshot; }
    TestResult saveConfigIfUnchanged(ConfigSnapshot expected, String text) {
        configSaves++; lastConfigSnapshot = expected; lastConfigText = text; return configResult;
    }
    TestResult testConnection(HostProfile host, String password) {
        passwordTests++; lastPassword = password; afterConnection.run(); return passwordResult;
    }
    TestResult checkEnvironment(HostProfile host) { afterEnvironment.run(); return passwordResult; }
    String pushPublicKeyToHost(HostProfile host, String password) { keyPushes++; afterPush.run(); return "pushed-fixture"; }
    boolean savePasswordIfUnchanged(HostProfile host, String password) { passwordSaves++; return saveSucceeds; }
}
'''


HARNESS = r'''
class SshUiRegression extends FragmentStub {
    final ManualQueue mainHandler = new ManualQueue();
    final Context context = new Context(mainHandler);
    ManualExecutor executor = new ManualExecutor();
    final SshManager sshManager = new SshManager();
    final Map<String, SshCheckState> sshCheckStates = new HashMap<>();
    SharedPreferences sshCheckPreferences = new SharedPreferences();
    int sshConfigGeneration, sshStateRevision, sshRefreshSequence;
    final Set<androidx.appcompat.app.AlertDialog> sshDialogs = new HashSet<>();
    boolean sshTrustBusy;
    int sshViewGeneration = 1, actions, renders;
    androidx.appcompat.app.AlertDialog sshTrustDialog;
    TextView tvSshPubkey = new TextView(), btnSaveHost = new TextView(), btnOpenSshConfig = new TextView();
    EditText etSshName = new EditText(), etSshHost = new EditText(), etSshUser = new EditText(),
        etSshPort = new EditText(), etSshPassword = new EditText(), etSshKey = new EditText(),
        etSshKeyContent = new EditText();
    byte[] pendingImportedKeyBytes;
    Context requireContext() { return context; }
    TextView sshDialogBody(String message) { TextView view = new TextView(); view.setText(message); return view; }
    void renderHostList(List<SshManager.HostProfile> hosts) { renders++; }
    void stopNsdDiscovery() {}
    void syncActivityTitle(boolean subpage) {}
    void idle() {
        int rounds = 0;
        while (!executor.pending.isEmpty() || !mainHandler.pending.isEmpty()) {
            if (++rounds > 100) throw new AssertionError("callback loop failed to settle");
            executor.runAll(); mainHandler.runAll();
        }
    }
    void start(String state) {
        sshManager.trust = new SshManager.HostTrust(state);
        withTrustedSshHost(SshManager.host(), () -> actions++);
    }
    void recreateView() { view = new Object(); sshViewGeneration++; executor = new ManualExecutor(); }
    static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }

    static void knownHostRunsOnce() {
        SshUiRegression f = new SshUiRegression(); f.start("known");
        check(f.actions == 0, "action ran before host inspection"); f.idle();
        check(f.actions == 1 && !f.sshTrustBusy, "known host should execute once and unlock");
        check(f.sshManager.confirmations == 0 && f.context.lastDialog == null, "known host requested confirmation");
    }
    static void cancelNeverExecutesAction() {
        for (String state : new String[]{"unknown", "changed"}) {
            SshUiRegression f = new SshUiRegression(); f.start(state); f.idle();
            check(f.actions == 0 && f.sshTrustBusy, "unconfirmed identity must block action");
            androidx.appcompat.app.AlertDialog prompt = f.sshTrustDialog;
            check(prompt != null && prompt.content.bodyText().contains("new-fixture"), "prompt omitted observed fingerprint");
            check(prompt.content.title.equals(state.equals("changed") ? "服务器身份发生变化" : "确认服务器身份")
                && prompt.content.positiveText.contains("已核对") && prompt.content.negativeText.equals("取消"),
                "trust title/actions did not belong to the same custom card");
            if (state.equals("changed")) check(prompt.content.bodyText().contains("old-fixture"), "change prompt omitted old fingerprint");
            prompt.content.negative.click(); f.mainHandler.runAll();
            check(f.actions == 0 && f.sshManager.confirmations == 0 && !f.sshTrustBusy,
                "cancel must unlock without saving trust or executing action");
        }
    }
    static void delayedDismissDoesNotUnlockConfirmation() {
        SshUiRegression f = new SshUiRegression(); f.start("unknown"); f.idle();
        androidx.appcompat.app.AlertDialog prompt = f.sshTrustDialog;
        prompt.content.positive.click();
        check(f.sshTrustBusy && f.actions == 0, "confirmation should stay busy before worker completion");
        check(!f.mainHandler.pending.isEmpty(), "fixture must actually deliver delayed dismissal");
        f.mainHandler.runAll();
        check(f.sshTrustBusy, "delayed OnDismiss incorrectly unlocked in-flight confirmation");
        int inspections = f.sshManager.inspections, pending = f.executor.pending.size();
        f.withTrustedSshHost(SshManager.host(), () -> f.actions++);
        check(f.executor.pending.size() == pending && f.sshManager.inspections == inspections,
            "a second identity flow started during confirmation");
        f.executor.runAll();
        check(f.actions == 0 && f.sshTrustBusy, "worker completion bypassed main callback");
        f.mainHandler.runAll();
        check(f.actions == 1 && f.sshManager.confirmations == 1 && !f.sshTrustBusy,
            "successful confirmation must execute exactly once then unlock");
    }
    static void failedConfirmationDoesNotExecute() {
        SshUiRegression f = new SshUiRegression(); f.sshManager.confirmation = new SshManager.TestResult(false);
        f.start("changed"); f.idle();
        f.sshTrustDialog.content.positive.click(); f.idle();
        check(f.actions == 0 && !f.sshTrustBusy, "failed trust save executed action or remained busy");
        check(f.sshCheckStates.get("fixture").result(SshCheckState.Part.IDENTITY) == SshCheckState.Result.FAILED,
            "failure retained successful trust status");
    }
    static void failedInspectionInvalidatesReadiness() {
        SshUiRegression f = new SshUiRegression();
        f.recordSshCheck(SshManager.host(), "snapshot-1", SshCheckState.Part.ENVIRONMENT, SshCheckState.Result.PASSED);
        f.start("error"); f.idle();
        check(f.actions == 0 && f.sshManager.confirmations == 0 && !f.sshTrustBusy,
            "inspection error continued action");
        check(f.sshCheckStates.get("fixture").result(SshCheckState.Part.IDENTITY) == SshCheckState.Result.FAILED
            && f.sshCheckStates.get("fixture").result(SshCheckState.Part.ENVIRONMENT) == SshCheckState.Result.UNKNOWN,
            "inspection error preserved stale readiness");
    }
    static void destroyedViewRejectsInspectionCallback() {
        SshUiRegression f = new SshUiRegression(); f.start("known");
        f.executor.runAll(); f.onDestroyView(); f.mainHandler.runAll();
        check(f.actions == 0 && f.renders == 0, "destroyed view accepted inspection/refresh callback");
    }
    static void destroyedViewClosesPromptAndBlocksOldButton() {
        SshUiRegression f = new SshUiRegression(); f.start("unknown"); f.idle();
        androidx.appcompat.app.AlertDialog prompt = f.sshTrustDialog;
        f.onDestroyView(); prompt.content.positive.click();
        f.mainHandler.runAll();
        check(!prompt.shown && f.actions == 0 && f.sshManager.confirmations == 0,
            "destroyed prompt remained visible or accepted old confirm action");
    }
    static void recreatedViewRejectsOldConfirmation() {
        SshUiRegression f = new SshUiRegression(); f.start("unknown"); f.idle();
        f.sshTrustDialog.content.positive.click();
        ManualExecutor oldExecutor = f.executor;
        f.onDestroyView(); f.recreateView();
        // shutdown(), unlike shutdownNow(), allows previously queued work to finish.
        oldExecutor.runAll(); f.mainHandler.runAll();
        check(f.sshManager.confirmations == 1 && f.actions == 0,
            "old confirmation callback continued against newly created view");
        check(!f.sshTrustBusy, "old callback changed new view busy state");
    }
    static void staleDismissDoesNotUnlockNewFlow() {
        SshUiRegression f = new SshUiRegression(); f.start("unknown"); f.idle();
        f.onDestroyView(); f.recreateView();
        f.start("unknown"); f.executor.runAll(); f.mainHandler.runAll();
        check(f.sshTrustBusy && f.sshTrustDialog != null && f.sshTrustDialog.shown,
            "old dismiss message unlocked new view identity flow");
    }
    static void recreatedViewRejectsOldRefresh() {
        SshUiRegression f = new SshUiRegression(); f.refreshSshAllAsync(); f.executor.runAll();
        f.onDestroyView(); f.recreateView(); f.mainHandler.runAll();
        check(f.renders == 0 && f.tvSshPubkey.text.isEmpty(), "old refresh rendered into new view");
    }
    static void destroyClosesTrackedDetails() {
        SshUiRegression f = new SshUiRegression(); f.showSshDetails("fixture", "diagnostic");
        androidx.appcompat.app.AlertDialog dialog = f.context.lastDialog;
        check(f.sshDialogs.contains(dialog) && dialog.shown, "detail dialog was not tracked");
        check(dialog.content.title.equals("fixture") && dialog.content.bodyText().equals("diagnostic")
            && dialog.content.positiveText.equals("关闭") && dialog.content.negativeText == null,
            "detail title/body/close action did not share the custom card");
        dialog.content.positive.click(); f.mainHandler.runAll();
        check(!dialog.shown && !f.sshDialogs.contains(dialog), "detail close action did not untrack dialog");
        f.showSshDetails("fixture", "diagnostic"); dialog = f.context.lastDialog;
        f.onDestroyView(); f.mainHandler.runAll();
        check(!dialog.shown && f.sshDialogs.isEmpty(), "destroy did not clear tracked dialog");
    }
    static void blankPortDefaultsAndInvalidPortsDoNotSave() {
        SshUiRegression f = new SshUiRegression(); f.etSshHost.setText("example.invalid");
        f.saveSshHost(); check(!f.btnSaveHost.enabled, "save form was not disabled during worker operation");
        f.idle(); check(f.sshManager.saves == 1 && f.sshManager.lastSaved.port == 22,
            "blank port must save with default 22");
        check(f.btnSaveHost.enabled && f.etSshHost.text.isEmpty(), "successful save did not restore/clear form");
        for (String value : new String[]{"0", "65536", "abc", "999999999999999999999"}) {
            SshUiRegression invalid = new SshUiRegression(); invalid.etSshHost.setText("example.invalid");
            invalid.etSshPort.setText(value); invalid.saveSshHost(); invalid.idle();
            check(invalid.sshManager.saves == 0 && invalid.btnSaveHost.enabled,
                "invalid port reached persistence: " + value);
        }
    }
    static void failedSavePreservesInput() {
        SshUiRegression f = new SshUiRegression(); f.sshManager.saveSucceeds = false;
        f.etSshHost.setText("example.invalid"); f.etSshName.setText("fixture");
        f.etSshKey.setText("fixture-selection"); f.pendingImportedKeyBytes = new byte[]{1, 2};
        byte[] selection = f.pendingImportedKeyBytes;
        f.saveSshHost(); f.idle();
        check(f.btnSaveHost.enabled && f.etSshHost.text.equals("example.invalid")
            && f.etSshName.text.equals("fixture") && f.etSshKey.text.equals("fixture-selection")
            && f.pendingImportedKeyBytes == selection, "failed save discarded user input/import selection");
    }
    static EditText editor(androidx.appcompat.app.AlertDialog dialog) {
        for (View child : dialog.content.body.children) if (child instanceof EditText) return (EditText) child;
        throw new AssertionError("dialog omitted editor");
    }
    static TextView editorStatus(androidx.appcompat.app.AlertDialog dialog) {
        List<View> children = dialog.content.body.children;
        return (TextView) children.get(children.size() - 1);
    }
    static void configLoadUsesWorkerAndSnapshot() {
        SshUiRegression f = new SshUiRegression(); f.openSshConfigEditor();
        check(!f.btnOpenSshConfig.enabled && f.context.lastDialog == null && f.sshManager.configReads == 0,
            "config load blocked caller or failed to disable load button");
        f.executor.runAll();
        check(f.sshManager.configReads == 1 && f.context.lastDialog == null, "load bypassed main callback");
        f.mainHandler.runAll();
        androidx.appcompat.app.AlertDialog dialog = f.context.lastDialog;
        check(f.btnOpenSshConfig.enabled && dialog.shown && f.sshDialogs.contains(dialog), "loaded editor not tracked");
        check(editor(dialog).text.equals(f.sshManager.configSnapshot.content)
            && dialog.content.title.equals("编辑 SSH 配置") && dialog.content.positiveText.equals("校验并保存"),
            "config editor lost original text or custom card controls");
    }
    static void configReadErrorShowsDetailsOnly() {
        SshUiRegression f = new SshUiRegression();
        f.sshManager.configSnapshot = new SshManager.ConfigSnapshot("", "", "read denied fixture");
        f.openSshConfigEditor(); f.idle();
        check(f.btnOpenSshConfig.enabled && f.context.lastDialog.content.title.equals("无法读取 SSH 配置")
            && f.context.lastDialog.content.bodyText().contains("read denied fixture"), "read error opened editable empty file");
        check(f.sshManager.configSaves == 0, "read failure attempted save");
    }
    static void configDestroyedLoadDoesNotOpenNewEditor() {
        SshUiRegression f = new SshUiRegression(); f.openSshConfigEditor(); f.executor.runAll();
        f.onDestroyView(); f.recreateView(); f.btnOpenSshConfig = new TextView();
        f.mainHandler.runAll();
        check(f.context.lastDialog == null && f.btnOpenSshConfig.enabled, "old load callback opened editor on new view");
    }
    static void configCancelDoesNotSave() {
        SshUiRegression f = new SshUiRegression(); f.openSshConfigEditor(); f.idle();
        androidx.appcompat.app.AlertDialog dialog = f.context.lastDialog;
        editor(dialog).setText("unsaved fixture"); dialog.content.negative.click(); f.idle();
        check(!dialog.shown && !f.sshDialogs.contains(dialog) && f.sshManager.configSaves == 0,
            "cancel persisted edited content or retained tracked editor");
    }
    static void configSuccessfulSaveLocksThenClosesAndRefreshes() {
        SshUiRegression f = new SshUiRegression(); f.openSshConfigEditor(); f.idle();
        androidx.appcompat.app.AlertDialog dialog = f.context.lastDialog;
        SshManager.ConfigSnapshot expected = f.sshManager.configSnapshot;
        String changed = "# fixture edit\nHost fixture\n  HostName changed.invalid\n";
        editor(dialog).setText(changed);
        f.recordSshCheck(SshManager.host(), "snapshot-1", SshCheckState.Part.ENVIRONMENT, SshCheckState.Result.PASSED);
        int renders = f.renders;
        dialog.content.positive.click(); dialog.content.positive.click(); dialog.content.negative.click();
        check(dialog.shown && !dialog.cancelable && !editor(dialog).enabled
            && !dialog.content.positive.enabled && !dialog.content.negative.enabled,
            "save failed to disable editor, duplicate submit or cancellation");
        check(f.sshManager.configSaves == 0 && f.executor.pending.size() == 1, "save ran on caller or queued twice");
        f.executor.runAll();
        check(f.sshManager.configSaves == 1 && f.sshManager.lastConfigSnapshot == expected
            && f.sshManager.lastConfigText.equals(changed), "save lost original snapshot identity or edited text");
        check(dialog.shown && f.renders == renders, "save worker mutated UI before main callback");
        f.idle();
        check(!dialog.shown && !f.sshDialogs.contains(dialog)
            && f.sshCheckStates.get("fixture").result(SshCheckState.Part.ENVIRONMENT) == SshCheckState.Result.UNKNOWN && f.renders > renders,
            "successful save failed to close editor, invalidate status or refresh hosts");
        check(f.context.lastDialog.content.title.equals("SSH 配置已保存")
            && f.context.lastDialog.content.bodyText().contains(f.sshManager.configResult.message),
            "save result omitted validation diagnostics");
    }
    static void configFailurePreservesInputAndAllowsRetry() {
        for (String message : new String[]{"invalid syntax fixture", "concurrent config change fixture"}) {
            SshUiRegression f = new SshUiRegression(); f.sshManager.configResult = new SshManager.TestResult(false);
            f.sshManager.configResult.message = message; f.openSshConfigEditor(); f.idle();
            androidx.appcompat.app.AlertDialog dialog = f.context.lastDialog;
            editor(dialog).setText("preserve fixture\n");
            f.recordSshCheck(SshManager.host(), "snapshot-1", SshCheckState.Part.ENVIRONMENT, SshCheckState.Result.PASSED);
            int renders = f.renders; dialog.content.positive.click(); f.idle();
            check(dialog.shown && dialog.cancelable && editor(dialog).enabled
                && dialog.content.positive.enabled && dialog.content.negative.enabled,
                "failed save left editor locked or closed");
            check(editor(dialog).text.equals("preserve fixture\n") && editorStatus(dialog).text.equals(message)
                && f.renders == renders && f.sshCheckStates.get("fixture").result(SshCheckState.Part.ENVIRONMENT) == SshCheckState.Result.PASSED,
                "failed save discarded input/diagnostic or refreshed stale state");
            editor(dialog).setText("corrected fixture\n"); dialog.content.positive.click(); f.idle();
            check(f.sshManager.configSaves == 2 && f.sshManager.lastConfigText.equals("corrected fixture\n")
                && f.sshManager.lastConfigSnapshot == f.sshManager.configSnapshot, "retry used wrong content/snapshot");
        }
    }
    static void configDestroyedSaveRejectsOldCallbacksAndButtons() {
        for (boolean success : new boolean[]{false, true}) {
            SshUiRegression f = new SshUiRegression(); f.sshManager.configResult = new SshManager.TestResult(success);
            f.openSshConfigEditor(); f.idle(); androidx.appcompat.app.AlertDialog dialog = f.context.lastDialog;
            dialog.content.positive.click(); ManualExecutor oldExecutor = f.executor;
            f.onDestroyView(); f.recreateView();
            SshCheckState preserved = SshCheckState.empty("preserve"); f.sshCheckStates.put("new-view", preserved);
            int renders = f.renders; oldExecutor.runAll(); f.mainHandler.runAll();
            check(f.sshManager.configSaves == 1 && !dialog.shown && f.sshDialogs.isEmpty()
                && f.renders == renders && f.sshCheckStates.get("new-view") == preserved
                && f.context.lastDialog == dialog, "old save callback mutated recreated view or opened result dialog");
            dialog.content.positive.enabled = true; dialog.content.positive.click(); f.idle();
            check(f.sshManager.configSaves == 1, "destroyed editor accepted old save button");
        }
    }
    static void configHiddenDialogRejectsSaveResult() {
        SshUiRegression f = new SshUiRegression(); f.openSshConfigEditor(); f.idle();
        androidx.appcompat.app.AlertDialog dialog = f.context.lastDialog;
        dialog.content.positive.click(); f.executor.runAll(); dialog.dismiss();
        int renders = f.renders; f.mainHandler.runAll();
        check(f.context.lastDialog == dialog && f.renders == renders && f.sshDialogs.isEmpty(),
            "hidden editor accepted result and opened another dialog");
    }
    static void passwordEmptyAndCancelDoNotUseCredentials() {
        SshUiRegression f = new SshUiRegression(); f.showSshPasswordDialog(SshManager.host());
        androidx.appcompat.app.AlertDialog dialog = f.context.lastDialog;
        dialog.content.positive.click(); f.idle();
        check(dialog.shown && f.sshManager.inspections == 0 && f.sshManager.passwordTests == 0,
            "empty password started credential operation");
        editor(dialog).setText("fixture-secret"); dialog.content.negative.click(); f.idle();
        check(!dialog.shown && f.sshManager.passwordTests == 0 && f.sshManager.passwordSaves == 0,
            "password cancellation used or persisted credentials");
    }
    static void passwordRequiresTrustBeforeCredentials() {
        SshUiRegression f = new SshUiRegression(); f.sshManager.trust = new SshManager.HostTrust("unknown");
        f.showSshPasswordDialog(SshManager.host()); editor(f.context.lastDialog).setText("fixture-secret");
        f.context.lastDialog.content.positive.click(); f.idle();
        check(f.sshManager.passwordTests == 0 && f.sshManager.keyPushes == 0 && f.sshManager.passwordSaves == 0
            && f.sshTrustDialog != null, "password dialog sent credentials before trust confirmation");
        f.sshTrustDialog.content.positive.click(); f.idle();
        check(f.sshManager.passwordTests == 1 && f.sshManager.keyPushes == 1 && f.sshManager.passwordSaves == 1
            && f.sshManager.lastPassword.equals("fixture-secret"), "trusted password operation failed to run once");
    }
    static void destroyedPasswordDialogBlocksOldButton() {
        SshUiRegression f = new SshUiRegression(); f.showSshPasswordDialog(SshManager.host());
        androidx.appcompat.app.AlertDialog dialog = f.context.lastDialog; editor(dialog).setText("fixture-secret");
        f.onDestroyView(); dialog.content.positive.click(); f.mainHandler.runAll();
        check(!dialog.shown && f.sshManager.inspections == 0 && f.sshManager.passwordTests == 0,
            "destroyed password dialog accepted old button");
    }
    static void openingAndRefreshingOnlyDisplaysHistoryWithoutProbes() {
        SshUiRegression first = new SshUiRegression();
        first.recordSshCheck(SshManager.host(), "snapshot-1", SshCheckState.Part.IDENTITY, SshCheckState.Result.PASSED);
        first.recordSshCheck(SshManager.host(), "snapshot-1", SshCheckState.Part.AUTHENTICATION, SshCheckState.Result.PASSED);
        first.recordSshCheck(SshManager.host(), "snapshot-1", SshCheckState.Part.ENVIRONMENT, SshCheckState.Result.PASSED);
        SshUiRegression reopened = new SshUiRegression(); reopened.sshCheckPreferences = first.sshCheckPreferences;
        reopened.refreshSshAllAsync(); reopened.idle();
        SshCheckState restored = reopened.sshCheckStates.get("fixture");
        check(restored.result(SshCheckState.Part.ENVIRONMENT) == SshCheckState.Result.PASSED
            && restored.checkedAt(SshCheckState.Part.AUTHENTICATION) > 0, "new Fragment lost persisted checks/times");
        reopened.sshManager.checkSnapshot = "snapshot-2"; reopened.refreshSshAllAsync(); reopened.idle();
        check(reopened.sshCheckStates.get("fixture").result(SshCheckState.Part.ENVIRONMENT) == SshCheckState.Result.PASSED,
            "refresh unexpectedly discarded historical results");
        check(reopened.sshManager.snapshotReads == 0 && reopened.sshManager.inspections == 0
            && reopened.sshManager.passwordTests == 0, "list refresh probed saved accounts");
        reopened.start("known"); reopened.idle();
        check(reopened.sshManager.snapshotReads > 0 && reopened.sshManager.inspections == 1,
            "explicit action skipped configuration/host trust checks");
        check(reopened.sshCheckStates.get("fixture").result(SshCheckState.Part.AUTHENTICATION) == SshCheckState.Result.UNKNOWN,
            "explicit check retained authentication for old configuration");
    }
    static void deletedAliasCannotRevivePersistedResults() {
        SshUiRegression f = new SshUiRegression();
        f.recordSshCheck(SshManager.host(), "snapshot-1", SshCheckState.Part.ENVIRONMENT, SshCheckState.Result.PASSED);
        f.sshManager.hosts.clear(); f.refreshSshAllAsync(); f.idle();
        check(f.sshCheckPreferences.getAll().isEmpty(), "deleted alias retained persisted state");
        f.sshManager.hosts.add(SshManager.host()); f.refreshSshAllAsync(); f.idle();
        check(f.sshCheckStates.get("fixture").result(SshCheckState.Part.ENVIRONMENT) == SshCheckState.Result.UNKNOWN,
            "recreated alias revived prior Environment result");
    }
    static void staleInspectionCannotTrustNewConfig() {
        SshUiRegression f = new SshUiRegression();
        f.sshManager.afterInspection = () -> f.sshManager.checkSnapshot = "changed";
        f.start("known"); f.idle();
        check(f.actions == 0 && !f.sshTrustBusy
            && f.sshCheckStates.get("fixture").result(SshCheckState.Part.IDENTITY) == SshCheckState.Result.UNKNOWN,
            "inspection accepted results for changed configuration");
    }
    static void delayedResultsRejectEditAndDeletionGeneration() {
        for (boolean environment : new boolean[]{false, true}) {
            SshUiRegression f = new SshUiRegression();
            if (environment) f.checkSshEnvironmentAsync(SshManager.host());
            else f.testTrustedSshConnectionAsync(SshManager.host());
            f.executor.runAll(); f.invalidateSshOperations(); f.removeSshCheck("fixture");
            f.mainHandler.runAll();
            check(f.sshCheckStates.isEmpty() && f.sshCheckPreferences.getAll().isEmpty() && f.context.lastDialog == null,
                "old connection/Environment callback polluted edited/deleted host");
        }
    }
    static void midCheckConfigChangesDiscardAuthenticationAndEnvironment() {
        for (boolean environment : new boolean[]{false, true}) {
            SshUiRegression f = new SshUiRegression();
            Runnable change = () -> f.sshManager.checkSnapshot = "changed";
            if (environment) { f.sshManager.afterEnvironment = change; f.checkSshEnvironmentAsync(SshManager.host()); }
            else { f.sshManager.afterConnection = change; f.testTrustedSshConnectionAsync(SshManager.host()); }
            f.idle();
            check(f.sshCheckStates.get("fixture").result(environment ? SshCheckState.Part.ENVIRONMENT
                : SshCheckState.Part.AUTHENTICATION) == SshCheckState.Result.UNKNOWN && f.context.lastDialog == null,
                "configuration changed during check but stale result was accepted");
        }
    }
    static void busyTrustGivesFeedback() {
        SshUiRegression f = new SshUiRegression(); f.start("unknown"); f.idle();
        int notices = f.context.notices.size(); f.start("known");
        check(f.context.notices.size() == notices + 1 && f.sshManager.inspections == 1,
            "busy trust silently ignored repeated action or started duplicate scan");
    }
    static void missingSnapshotNeverSendsCredentialsOrScansHost() {
        SshUiRegression f = new SshUiRegression(); f.sshManager.checkSnapshot = "";
        f.start("known"); f.idle();
        check(f.sshManager.inspections == 0 && f.actions == 0 && !f.sshTrustBusy,
            "missing/deleted profile snapshot still initiated trust operation");
        f.testTrustedSshConnectionAsync(SshManager.host()); f.idle();
        check(f.sshManager.passwordTests == 0 && f.context.lastDialog == null,
            "missing/deleted profile snapshot still sent login credentials");
    }
    static void pushSnapshotChangeKeepsResultWithoutReadiness() {
        for (boolean staleGeneration : new boolean[]{false, true}) {
            SshUiRegression f = new SshUiRegression();
            f.recordSshCheck(SshManager.host(), "snapshot-1", SshCheckState.Part.ENVIRONMENT, SshCheckState.Result.PASSED);
            f.sshManager.afterPush = () -> f.sshManager.checkSnapshot = "generated-default-key";
            f.pushKeyToHostAsync(SshManager.host(), null); f.executor.runAll();
            check(f.context.lastDialog == null, "push worker opened result before main callback");
            if (staleGeneration) f.invalidateSshOperations();
            f.idle();
            if (staleGeneration) {
                check(f.context.lastDialog == null, "old push callback opened result on changed configuration generation");
            } else {
                check(f.context.lastDialog.content.bodyText().contains("pushed-fixture")
                    && f.context.lastDialog.content.bodyText().contains("未写入最近检查"),
                    "default-key creation swallowed push result or omitted history notice");
                check(f.sshCheckStates.get("fixture").result(SshCheckState.Part.AUTHENTICATION) == SshCheckState.Result.UNKNOWN
                    && f.sshCheckStates.get("fixture").result(SshCheckState.Part.ENVIRONMENT) == SshCheckState.Result.UNKNOWN,
                    "push snapshot mismatch wrote authentication/Environment readiness");
            }
        }
    }
    static void passwordPushWithoutSaveKeepsChangedSnapshotResult() {
        for (boolean staleGeneration : new boolean[]{false, true}) {
            SshUiRegression f = new SshUiRegression();
            f.sshManager.afterPush = () -> f.sshManager.checkSnapshot = "generated-default-key";
            f.showSshPasswordDialog(SshManager.host());
            androidx.appcompat.app.AlertDialog input = f.context.lastDialog;
            editor(input).setText("fixture-secret");
            int checkbox = 0;
            for (View child : input.content.body.children) {
                if (child instanceof CheckBox && ++checkbox == 2) ((CheckBox) child).setChecked(false);
            }
            input.content.positive.click();
            // Run inspection/refresh, then the password+push worker, leaving its main callback queued.
            f.executor.runAll(); f.mainHandler.runAll(); f.executor.runAll();
            if (staleGeneration) f.invalidateSshOperations();
            f.idle();
            check(f.sshManager.passwordTests == 1 && f.sshManager.keyPushes == 1 && f.sshManager.passwordSaves == 0,
                "password/push fixture failed to exercise no-save key generation flow");
            if (staleGeneration) {
                check(f.context.lastDialog == input, "old password/push callback opened result after edit generation");
            } else {
                String text = f.context.lastDialog.content.bodyText();
                check(text.contains("fixture diagnostic") && text.contains("pushed-fixture")
                    && text.contains("未写入最近检查"), "password push snapshot change swallowed returned login/push results");
                SshCheckState state = f.sshCheckStates.get("fixture");
                check(state.result(SshCheckState.Part.AUTHENTICATION) == SshCheckState.Result.UNKNOWN
                    && state.result(SshCheckState.Part.ENVIRONMENT) == SshCheckState.Result.UNKNOWN,
                    "password push snapshot mismatch wrote authentication/Environment readiness");
            }
        }
    }
    public static void main(String[] args) {
        Runnable[] tests = {SshUiRegression::knownHostRunsOnce, SshUiRegression::cancelNeverExecutesAction,
            SshUiRegression::delayedDismissDoesNotUnlockConfirmation, SshUiRegression::failedConfirmationDoesNotExecute,
            SshUiRegression::failedInspectionInvalidatesReadiness, SshUiRegression::destroyedViewRejectsInspectionCallback,
            SshUiRegression::destroyedViewClosesPromptAndBlocksOldButton, SshUiRegression::recreatedViewRejectsOldConfirmation,
            SshUiRegression::staleDismissDoesNotUnlockNewFlow, SshUiRegression::recreatedViewRejectsOldRefresh,
            SshUiRegression::destroyClosesTrackedDetails, SshUiRegression::blankPortDefaultsAndInvalidPortsDoNotSave,
            SshUiRegression::failedSavePreservesInput,
            SshUiRegression::configLoadUsesWorkerAndSnapshot, SshUiRegression::configReadErrorShowsDetailsOnly,
            SshUiRegression::configDestroyedLoadDoesNotOpenNewEditor, SshUiRegression::configCancelDoesNotSave,
            SshUiRegression::configSuccessfulSaveLocksThenClosesAndRefreshes,
            SshUiRegression::configFailurePreservesInputAndAllowsRetry,
            SshUiRegression::configDestroyedSaveRejectsOldCallbacksAndButtons,
            SshUiRegression::configHiddenDialogRejectsSaveResult,
            SshUiRegression::passwordEmptyAndCancelDoNotUseCredentials,
            SshUiRegression::passwordRequiresTrustBeforeCredentials,
            SshUiRegression::destroyedPasswordDialogBlocksOldButton,
            SshUiRegression::openingAndRefreshingOnlyDisplaysHistoryWithoutProbes,
            SshUiRegression::deletedAliasCannotRevivePersistedResults,
            SshUiRegression::staleInspectionCannotTrustNewConfig,
            SshUiRegression::delayedResultsRejectEditAndDeletionGeneration,
            SshUiRegression::midCheckConfigChangesDiscardAuthenticationAndEnvironment,
            SshUiRegression::busyTrustGivesFeedback,
            SshUiRegression::missingSnapshotNeverSendsCredentialsOrScansHost,
            SshUiRegression::pushSnapshotChangeKeepsResultWithoutReadiness,
            SshUiRegression::passwordPushWithoutSaveKeepsChangedSnapshotResult};
        for (Runnable test : tests) test.run();
        System.out.println("SSH UI tests passed: " + tests.length
            + " scenarios (extracted production methods + queued Java stubs; no Android/device validation).");
    }
    // Extracted production methods are inserted here without rewriting their bodies.
    __PRODUCTION_METHODS__
}
'''


def main():
    source = JAVA.read_text(encoding="utf-8")
    methods = [extract_method(source, name) for name in (
        "withTrustedSshHost", "isCurrentSshView", "refreshSshAllAsync",
        "showSshDetails", "trackSshDialog", "onDestroyView", "saveSshHost", "setSshFormEnabled",
        "openSshConfigEditor", "showSshConfigEditor", "showSshPasswordDialog",
        "isCurrentSshOperation", "sameSshSnapshot", "invalidateSshOperations", "rejectStaleSshResult",
        "recordSshCheck", "removeSshCheck", "clearSshChecks", "checkSshEnvironmentAsync", "testTrustedSshConnectionAsync",
        "requireSshSnapshot", "pushKeyToHostAsync", "showUnrecordedSshResult",
    )]
    java = STUBS + HARNESS.replace("__PRODUCTION_METHODS__", "\n\n".join(methods))
    with tempfile.TemporaryDirectory(prefix="dsha-ssh-ui-") as tmp:
        src = Path(tmp) / "SshUiRegression.java"
        src.write_text(java, encoding="utf-8")
        state = ROOT / "app/src/main/java/com/deepseekharness/app/core/SshCheckState.java"
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", tmp, str(state), str(ROOT / "tools/SshCheckStateTest.java"), str(src)], check=True, timeout=60)
        subprocess.run(["java", "-cp", tmp, "SshCheckStateTest"], check=True, timeout=30)
        subprocess.run(["java", "-cp", tmp, "SshUiRegression"], check=True, timeout=30)


if __name__ == "__main__":
    main()
