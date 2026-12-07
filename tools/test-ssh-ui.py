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
}
class View {
    boolean enabled = true;
    void setEnabled(boolean value) { enabled = value; }
}
class TextView extends View {
    String text = "";
    void setText(String value) { text = value; }
    CharSequence getText() { return text; }
}
class EditText extends TextView {}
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
                static final int BUTTON_POSITIVE = -1;
                final Context context;
                final StubButton positive = new StubButton();
                Consumer<AlertDialog> onDismiss;
                boolean shown;
                String title, body;
                AlertDialog(Context context) { this.context = context; }
                void setOnDismissListener(Consumer<AlertDialog> listener) { onDismiss = listener; }
                void show() { shown = true; context.lastDialog = this; }
                void dismiss() {
                    if (!shown) return;
                    shown = false;
                    // Android Dialog dispatches dismissal through a main-thread message.
                    Consumer<AlertDialog> captured = onDismiss;
                    if (captured != null) context.main.post(() -> captured.accept(this));
                }
                StubButton getButton(int which) {
                    if (which != BUTTON_POSITIVE) throw new AssertionError("unexpected button");
                    return positive;
                }
            }
        }
    }
}
class StubButton {
    Consumer<StubButton> listener;
    void setOnClickListener(Consumer<StubButton> value) { listener = value; }
    void click() { if (listener == null) throw new AssertionError("missing listener"); listener.accept(this); }
}
class DshaDialogBuilder {
    final androidx.appcompat.app.AlertDialog dialog;
    DshaDialogBuilder(Context context) { dialog = new androidx.appcompat.app.AlertDialog(context); }
    DshaDialogBuilder setTitle(String title) { dialog.title = title; return this; }
    DshaDialogBuilder setView(TextView body) { dialog.body = body.text; return this; }
    DshaDialogBuilder setPositiveButton(String label, Object listener) { return this; }
    DshaDialogBuilder setNegativeButton(String label, Object listener) { return this; }
    androidx.appcompat.app.AlertDialog create() { return dialog; }
}
class SshManager {
    static class HostProfile {
        String name, host, user, identityFile, password;
        int port;
        HostProfile(String name, String host, int port, String user, String identity, String password) {
            this.name = name; this.host = host; this.port = port; this.user = user;
            this.identityFile = identity; this.password = password;
        }
    }
    static class HostTrust {
        String state, oldFingerprints = "old-fixture", newFingerprints = "new-fixture", message = "fixture diagnostic";
        HostTrust(String state) { this.state = state; }
    }
    static class TestResult {
        boolean success;
        String message = "fixture diagnostic";
        TestResult(boolean success) { this.success = success; }
        boolean isSuccess() { return success; }
    }
    HostTrust trust = new HostTrust("known");
    TestResult confirmation = new TestResult(true);
    int inspections, confirmations, saves;
    boolean saveSucceeds = true;
    HostProfile lastSaved;
    HostTrust inspectHostTrust(HostProfile host) { inspections++; return trust; }
    TestResult confirmHostTrust(HostProfile host, HostTrust observed) {
        if (observed != trust) throw new AssertionError("confirmation lost inspected snapshot");
        confirmations++; return confirmation;
    }
    String getPublicKey() { return "public-fixture"; }
    List<HostProfile> getSavedHosts() { return List.of(host()); }
    static HostProfile host() { return new HostProfile("fixture", "example.invalid", 22, "tester", "", ""); }
    static String validateHost(HostProfile host) { return ""; }
    String saveCustomPrivateKey(String name, String content) { return "/fixture/key"; }
    String importPrivateKeyFromBytes(String name, byte[] content) { return "/fixture/key"; }
    boolean saveHost(HostProfile host) { saves++; lastSaved = host; return saveSucceeds; }
}
'''


HARNESS = r'''
class SshUiRegression extends FragmentStub {
    final ManualQueue mainHandler = new ManualQueue();
    final Context context = new Context(mainHandler);
    ManualExecutor executor = new ManualExecutor();
    final SshManager sshManager = new SshManager();
    final Map<String, String> sshCheckStatus = new HashMap<>();
    final Set<androidx.appcompat.app.AlertDialog> sshDialogs = new HashSet<>();
    boolean sshTrustBusy;
    int sshViewGeneration = 1, actions, renders;
    androidx.appcompat.app.AlertDialog sshTrustDialog;
    TextView tvSshPubkey = new TextView(), btnSaveHost = new TextView();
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
            check(prompt != null && prompt.body.contains("new-fixture"), "prompt omitted observed fingerprint");
            if (state.equals("changed")) check(prompt.body.contains("old-fixture"), "change prompt omitted old fingerprint");
            prompt.dismiss(); f.mainHandler.runAll();
            check(f.actions == 0 && f.sshManager.confirmations == 0 && !f.sshTrustBusy,
                "cancel must unlock without saving trust or executing action");
        }
    }
    static void delayedDismissDoesNotUnlockConfirmation() {
        SshUiRegression f = new SshUiRegression(); f.start("unknown"); f.idle();
        androidx.appcompat.app.AlertDialog prompt = f.sshTrustDialog;
        prompt.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).click();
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
        f.sshTrustDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).click(); f.idle();
        check(f.actions == 0 && !f.sshTrustBusy, "failed trust save executed action or remained busy");
        check(f.sshCheckStatus.get("fixture").contains("未保存"), "failure retained successful trust status");
    }
    static void failedInspectionInvalidatesReadiness() {
        SshUiRegression f = new SshUiRegression(); f.sshCheckStatus.put("fixture", "Environment ready");
        f.start("error"); f.idle();
        check(f.actions == 0 && f.sshManager.confirmations == 0 && !f.sshTrustBusy,
            "inspection error continued action");
        check(f.sshCheckStatus.get("fixture").contains("失败"), "inspection error preserved stale readiness");
    }
    static void destroyedViewRejectsInspectionCallback() {
        SshUiRegression f = new SshUiRegression(); f.start("known");
        f.executor.runAll(); f.onDestroyView(); f.mainHandler.runAll();
        check(f.actions == 0 && f.renders == 0, "destroyed view accepted inspection/refresh callback");
    }
    static void destroyedViewClosesPromptAndBlocksOldButton() {
        SshUiRegression f = new SshUiRegression(); f.start("unknown"); f.idle();
        androidx.appcompat.app.AlertDialog prompt = f.sshTrustDialog;
        f.onDestroyView(); prompt.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).click();
        f.mainHandler.runAll();
        check(!prompt.shown && f.actions == 0 && f.sshManager.confirmations == 0,
            "destroyed prompt remained visible or accepted old confirm action");
    }
    static void recreatedViewRejectsOldConfirmation() {
        SshUiRegression f = new SshUiRegression(); f.start("unknown"); f.idle();
        f.sshTrustDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).click();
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
    public static void main(String[] args) {
        Runnable[] tests = {SshUiRegression::knownHostRunsOnce, SshUiRegression::cancelNeverExecutesAction,
            SshUiRegression::delayedDismissDoesNotUnlockConfirmation, SshUiRegression::failedConfirmationDoesNotExecute,
            SshUiRegression::failedInspectionInvalidatesReadiness, SshUiRegression::destroyedViewRejectsInspectionCallback,
            SshUiRegression::destroyedViewClosesPromptAndBlocksOldButton, SshUiRegression::recreatedViewRejectsOldConfirmation,
            SshUiRegression::staleDismissDoesNotUnlockNewFlow, SshUiRegression::recreatedViewRejectsOldRefresh,
            SshUiRegression::destroyClosesTrackedDetails, SshUiRegression::blankPortDefaultsAndInvalidPortsDoNotSave,
            SshUiRegression::failedSavePreservesInput};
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
    )]
    java = STUBS + HARNESS.replace("__PRODUCTION_METHODS__", "\n\n".join(methods))
    with tempfile.TemporaryDirectory(prefix="dsha-ssh-ui-") as tmp:
        src = Path(tmp) / "SshUiRegression.java"
        src.write_text(java, encoding="utf-8")
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", tmp, str(src)], check=True, timeout=60)
        subprocess.run(["java", "-cp", tmp, "SshUiRegression"], check=True, timeout=30)


if __name__ == "__main__":
    main()
