#!/usr/bin/env python3
"""Run production approval methods/queue on the JVM, without Android or root I/O."""
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
JAVA = ROOT / 'app/src/main/java/com/deepseekharness/app'


def method(text, signature):
    start = text.index(signature)
    brace = text.index('{', start)
    depth, end = 1, brace + 1
    # Ignore braces inside Java strings, chars and comments when extracting bodies.
    token = re.compile(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*.*?\*/|[{}]', re.S)
    for match in token.finditer(text, end):
        value = match.group()
        if value == '{':
            depth += 1
        elif value == '}':
            depth -= 1
        if not depth:
            end = match.end()
            break
    else:
        raise ValueError(f'Unbalanced Java body: {signature}')
    return text[start:end]


class ApprovalNotificationsTest(unittest.TestCase):
    def test_command_source_titles_and_hidden_ids(self):
        probe = r'''package com.deepseekharness.app;
class SourceProbe {
 static void check(boolean ok) { if (!ok) throw new AssertionError(); }
 public static void main(String[] args) {
   CommandApprovalSource main = new CommandApprovalSource("root-secret", "root-secret", "修复弹窗", "");
   check(!main.isChildAgent());
   check(main.getConversationTitle().equals("修复弹窗"));
   CommandApprovalSource child = new CommandApprovalSource("root-secret", "child-secret", "主对话", "检查代码");
   check(child.isChildAgent() && child.getAgentTitle().equals("检查代码"));
   check(child.getRootSessionId().equals("root-secret") && child.getSessionId().equals("child-secret"));
   check(!child.getConversationTitle().contains("secret") && !child.getAgentTitle().contains("secret"));
   CommandApprovalSource empty = new CommandApprovalSource("root-secret", "child-secret", null, " ");
   check(empty.getConversationTitle().equals("未命名对话") && empty.getAgentTitle().equals("未命名子代理"));
   check(CommandApprovalSource.UNKNOWN.getConversationTitle().equals("未知对话"));
   check(!CommandApprovalSource.UNKNOWN.isChildAgent());
   CommandApprovalSource multiline = new CommandApprovalSource("a", "b", "  第一行\n第二行\t标题\u202e  ", "测试\u2028子任务");
   check(multiline.getConversationTitle().equals("第一行 第二行 标题"));
   check(multiline.getAgentTitle().equals("测试 子任务"));
   String longTitle = "😀".repeat(250);
   String capped = new CommandApprovalSource("a", "a", longTitle, "").getConversationTitle();
   check(capped.codePointCount(0, capped.length()) == 201 && capped.endsWith("…"));
    check(capped.substring(0, capped.length()-1).equals("😀".repeat(200)));
    check(main.hasConversation() && child.hasConversation());
    check(!CommandApprovalSource.UNKNOWN.hasConversation());
    check(!new CommandApprovalSource("root", "", "", "").hasConversation());
    check(!new CommandApprovalSource("", "session", "", "").hasConversation());
    check(new CommandApprovalSource("a".repeat(200), "s_1-2", "", "").hasConversation());
    check(!new CommandApprovalSource("a".repeat(201), "s", "", "").hasConversation());
    check(!new CommandApprovalSource("root", "s".repeat(201), "", "").hasConversation());
    for (String invalid : new String[]{"root/id", "root.id", "root id", "root\nid", "根", "a\u0000b"}) {
      check(!new CommandApprovalSource(invalid, "session", "", "").hasConversation());
      check(!new CommandApprovalSource("root", invalid, "", "").hasConversation());
    }
 }
}'''
        with tempfile.TemporaryDirectory(prefix='dsha-source-test-') as directory:
            tmp = Path(directory)
            (tmp / 'SourceProbe.java').write_text(probe)
            subprocess.run(['javac', '-d', str(tmp), str(JAVA / 'CommandApprovalSource.java'),
                            str(tmp / 'SourceProbe.java')], check=True)
            subprocess.run(['java', '-cp', str(tmp), 'com.deepseekharness.app.SourceProbe'], check=True)

    def test_production_gate_and_decision(self):
        service = (JAVA / 'HttpShellService.java').read_text()
        signatures = (
            'public HttpShellService(Context ctx)',
            'private static final class CoreApproval',
            'private static final class ActiveApproval',
            'private boolean needsCommandConfirmation(', 'private String currentLaunch(', 'private static boolean validOrigin(',
            'private static String getParam(', 'private static String queryOf(',
            'private static CommandApprovalSource commandSource(',
            'private String commandApprovalProtocol(', 'private CommandApprovalQueue.Request claimAction(',
            'private String appDiagnosticExecute(', 'private String appStorageExecute(',
            'private static String approvalErrorJson(',
            'private static String approvalWireResult(',
            'private static String approvalSnapshotJson(',
            'private String appTaskCancel(',
            'private static String jsonEscape(',
            'private void requestApprovalPump(', 'private void pumpApprovals(',
            'private void clearActiveApprovalUi(',
            'public boolean resolveConfirm(ShellDecision decision, long epoch)',
            'public boolean resolveConfirm(boolean allow, long epoch)',
            'public boolean isCoreApproval(',
            'private String enqueueCoreApproval(', 'private void cancelCoreApproval(',
            'public void dismissAllApprovalUi(', 'public void cancelPendingApprovals(',
        )
        methods = '\n'.join(method(service, signature) for signature in signatures)
        fields = service[service.index('private final Context ctx;'):
                         service.index('private static final class CoreApproval')]
        duration = re.search(r'private static final long UI_GRANT_MS\s*=\s*[^;]+;', service).group()
        overlay = (JAVA / 'DangerConfirmOverlay.kt').read_text()
        choices = method(overlay, 'enum class ShellDecision').split('{', 1)[1].rsplit('}', 1)[0]
        harness = INTEGRATION_HARNESS.replace('// PRODUCTION_FIELDS', fields + '\n' + duration)
        harness = harness.replace('// PRODUCTION_METHODS', methods)
        harness += '\nenum ShellDecision {' + choices + '}\n'
        with tempfile.TemporaryDirectory(prefix='dsha-approval-test-') as directory:
            tmp = Path(directory)
            (tmp / 'HttpShellService.java').write_text(harness)
            for name, source in JVM_STUBS.items():
                (tmp / name).write_text(source)
            real_sources = [JAVA / name for name in ('ApprovalRequestGate.java', 'ApprovalTouchGuard.java',
                'CommandApprovalQueue.java', 'CommandApprovalSource.java', 'HostAction.java', 'HostDiagnostics.java', 'DangerShellGuard.java', 'util/Query.java')]
            subprocess.run(['javac', '--release', '17', '-d', str(tmp), *map(str, real_sources),
                            *map(str, tmp.glob('*.java'))], check=True, timeout=30)
            subprocess.run(['java', '-cp', str(tmp), 'com.deepseekharness.app.HttpShellService'],
                           check=True, timeout=30)

    def test_authentication_precedes_protocol_dispatch(self):
        service = (JAVA / 'HttpShellService.java').read_text()
        handle = method(service, 'private void handle(Socket client)')
        self.assertRegex(handle, r'if\s*\(!authed\)\s*\{\s*result\s*=\s*"\[UNAUTHORIZED\]";\s*\}\s*else if\s*\(endpoint.equals\("/confirm/submit"\)')
        self.assertEqual(handle.count('commandApprovalProtocol(endpoint, path)'), 1)
        self.assertLess(handle.index('tokenMatch('), handle.index('commandApprovalProtocol('))

    def test_only_new_command_approval_protocol_is_dispatched(self):
        service = (JAVA / 'HttpShellService.java').read_text()
        handle = method(service, 'private void handle(Socket client)')
        self.assertNotIn('endpoint.equals("/confirm")', handle)
        self.assertNotIn('endpoint.equals("/exec")', handle)
        self.assertNotIn('execRootCommand(', handle)
        self.assertNotIn('compatibilityPool', service)
        self.assertNotIn('deferCompatibilityCommand', service)
        selftest = (ROOT / 'app/src/main/assets/selftest.py').read_text()
        self.assertIn('http://%s:%d/health?token=%s', selftest)
        self.assertNotIn('/exec?cmd=', selftest)

    def test_native_paths_cannot_approve_web_permissions(self):
        service = (JAVA / 'HttpShellService.java').read_text()
        self.assertNotIn('dismissWebApprovalDialogs', service)
        for signature in ('public boolean resolveConfirm(ShellDecision decision, long epoch)',
                          'private void clearActiveApprovalUi(', 'private void pumpApprovals('):
            body = method(service, signature)
            self.assertNotIn('evaluateJavascript', body)
            self.assertNotIn('syncApprovalDecision', body)
        for name, epoch in (('QuickChatSheetActivity.java', 'currentBannerEpoch'),
                            ('PureQuickChatSheetActivity.java', 'currentApprovalEpoch')):
            text = (JAVA / 'ui' / name).read_text()
            for value in ('true', 'false'):
                self.assertRegex(text, rf'if\s*\(svc.isCoreApproval\({epoch}\)\)\s*syncApprovalDecision\({value}\);')

    def test_bridge_lifecycle_independent_of_harness_service_and_ensured_by_sheets(self):
        harness = (JAVA / 'HarnessService.java').read_text()
        ensure_body = method(harness, 'private void ensureBridgeRunning()')
        self.assertIn('HttpShellService.ensureStarted(this);', ensure_body)
        self.assertNotIn('new HttpShellService(', harness)
        self.assertNotIn('.stop()', method(harness, 'public void onDestroy()'))
        self.assertNotIn('shellHttp', harness)
        for signature in ('private void stopWebAndSelf()', 'public void onDestroy()'):
            self.assertNotIn('HttpShellService', method(harness, signature))
        for name in ('QuickChatSheetActivity.java', 'PureQuickChatSheetActivity.java'):
            text = (JAVA / 'ui' / name).read_text()
            for signature in ('protected void onCreate(Bundle savedInstanceState)',
                              'protected void onResume()'):
                self.assertIn('HttpShellService.ensureStarted(this);', method(text, signature),
                              f'{name}: {signature} must ensure 3095 bridge is started')

    def test_core_writer_calls_completion_even_for_stale_generation(self):
        receiver = (JAVA / 'ConfirmReceiver.java').read_text()
        writer = method(receiver, 'static void writeApprovalDecision(String decision, ApprovalRequestGate gate, long epoch, Runnable completed)')
        self.assertIn('gate.writeIfCurrent(epoch,', writer)
        self.assertRegex(writer, r'finally\s*\{\s*(?://[^\n]*\n\s*)*completed.run\(\);')
        probe = r'''package com.deepseekharness.app;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
class WriterProbe {
 static CountDownLatch entered, release;
 static int writes;
 static void check(boolean ok) { if (!ok) throw new AssertionError(); }
 static void await(CountDownLatch latch) throws Exception { check(latch.await(3, TimeUnit.SECONDS)); }
 static void writeApprovalDecisionNow(String value) {
   writes++; entered.countDown();
   try { check(release.await(3, TimeUnit.SECONDS)); }
   catch (InterruptedException e) { throw new AssertionError(e); }
 }
 WRITER
 public static void main(String[] args) throws Exception {
   ApprovalRequestGate gate = new ApprovalRequestGate();
   long old = gate.begin(); gate.begin();
   CountDownLatch staleDone = new CountDownLatch(1);
   writeApprovalDecision("allowed-once", gate, old, staleDone::countDown);
   await(staleDone); check(writes == 0);
   long current = gate.begin(); check(gate.claim(current));
   entered = new CountDownLatch(1); release = new CountDownLatch(1);
   CountDownLatch completed = new CountDownLatch(1);
   writeApprovalDecision("allowed-once", gate, current, completed::countDown);
   await(entered); check(completed.getCount() == 1); check(writes == 1);
   release.countDown(); await(completed);
   // A later generation also completes after its own write.
   entered = new CountDownLatch(1); release = new CountDownLatch(0);
   CountDownLatch secondDone = new CountDownLatch(1);
   writeApprovalDecision("rejected", gate, gate.begin(), secondDone::countDown);
   await(secondDone); check(writes == 2);
 }
}'''.replace('WRITER', writer)
        with tempfile.TemporaryDirectory(prefix='dsha-writer-test-') as directory:
            tmp = Path(directory)
            (tmp / 'WriterProbe.java').write_text(probe)
            subprocess.run(['javac', '--release', '17', '-d', str(tmp),
                            str(JAVA / 'ApprovalRequestGate.java'), str(tmp / 'WriterProbe.java')],
                           check=True, timeout=30)
            subprocess.run(['java', '-cp', str(tmp), 'com.deepseekharness.app.WriterProbe'],
                           check=True, timeout=15)

    def test_complete_service_java_syntax(self):
        # Parse the complete service with javac's Java 17 parser. Android symbols
        # are unnecessary for parsing; the approval integration above also checks
        # types for its production methods and their real Java dependencies.
        source = '''import javax.tools.*;
import com.sun.source.util.JavacTask;
class SyntaxProbe {
 public static void main(String[] args) throws Exception {
   DiagnosticCollector<JavaFileObject> errors = new DiagnosticCollector<>();
   JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
   try (StandardJavaFileManager files = compiler.getStandardFileManager(errors, null, null)) {
     JavacTask task = (JavacTask) compiler.getTask(null, files, errors,
         java.util.List.of("--release", "17", "-proc:none"), null,
         files.getJavaFileObjects(args));
     for (Object tree : task.parse()) {}
     for (Diagnostic<?> diagnostic : errors.getDiagnostics()) {
       if (diagnostic.getKind() == Diagnostic.Kind.ERROR) throw new AssertionError(diagnostic.toString());
     }
   }
 }
}'''
        with tempfile.TemporaryDirectory(prefix='dsha-java-syntax-') as directory:
            tmp = Path(directory)
            (tmp / 'SyntaxProbe.java').write_text(source)
            subprocess.run(['javac', '-d', str(tmp), str(tmp / 'SyntaxProbe.java')], check=True, timeout=30)
            subprocess.run(['java', '-cp', str(tmp), 'SyntaxProbe', str(JAVA / 'HttpShellService.java')],
                           check=True, timeout=30)

    def test_receiver_has_no_unvalidated_writes(self):
        text = (JAVA / 'ConfirmReceiver.java').read_text()
        receiver = method(text, 'public void onReceive(')
        self.assertNotIn('writeApprovalDecision(', receiver)
        self.assertNotIn('syncApprovalDecision(', receiver)
        self.assertIn('resolveConfirm(ShellDecision.ALLOW_10MIN, epoch)', receiver)

    def test_notification_identity_contains_epoch(self):
        text = (JAVA / 'HttpShellService.java').read_text()
        for signature, expected in (('private void showConfirmNotification(', 5),
                                   ('private void showApprovalWaitingNotification(String title, String reason, long myEpoch)', 2)):
            notification = method(text, signature)
            count = 0
            for declaration in notification.split('Intent ')[1:]:
                if 'new Intent(ctx, ConfirmReceiver.class)' in declaration:
                    count += 1
                    self.assertIn('.setData(Uri.parse("dsha://approval/" + ', declaration.split(';')[0])
                    self.assertIn('.putExtra(ConfirmReceiver.EXTRA_EPOCH, ', declaration.split(';')[0])
            self.assertEqual(count, expected)
        notification = method(text, 'private void showConfirmNotification(')
        self.assertEqual(re.findall(r'\.addAction\(0, "([^"]+)"', notification),
                         ['完整授权', '10分钟授权', '拒绝'])
        self.assertIn('ALLOW_CONVERSATION_FULL', notification)
        self.assertNotIn('10分钟宿主授权', notification)
        self.assertIn('allowLabel = "临时授权(10分钟)"', notification)


JVM_STUBS = {
    'Context.java': 'package android.content; public class Context {}',
    'Looper.java': '''package android.os;
public class Looper { public static Looper getMainLooper() { return new Looper(); } }''',
    'SystemClock.java': '''package android.os;
public class SystemClock {
 public static long now;
 public static long elapsedRealtime() { return now; }
 public static long uptimeMillis() { return now; }
}''',
    'Log.java': '''package android.util;
public class Log { public static int w(String tag, String message) {
 throw new AssertionError("Unexpected production warning: " + message); } }''',
    'Handler.java': '''package android.os;
public class Handler {
 public static boolean onUi;
 private final java.util.ArrayDeque<Runnable> immediate = new java.util.ArrayDeque<>();
 private final java.util.ArrayDeque<Runnable> delayed = new java.util.ArrayDeque<>();
 public Handler(Looper looper) {}
 public synchronized void removeCallbacks(Runnable r) { immediate.removeIf(x -> x == r); delayed.removeIf(x -> x == r); }
 public synchronized boolean post(Runnable r) { immediate.add(r); return true; }
 public synchronized boolean postDelayed(Runnable r, long ms) { delayed.add(r); return true; }
 public void runOne() {
   Runnable r; synchronized(this) { r = immediate.poll(); }
   if (r == null) throw new AssertionError("No scheduled UI work");
   if (onUi) throw new AssertionError("Reentrant UI pump");
   onUi = true; try { r.run(); } finally { onUi = false; }
 }
}''',
}


# The production methods, constructor, queue policy and approval fields are injected
# verbatim above. Stubs replace Android drawing, preferences and disk I/O only.
INTEGRATION_HARNESS = r'''package com.deepseekharness.app;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import com.deepseekharness.app.util.Query;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

public final class HttpShellService {
 // PRODUCTION_FIELDS
 static HttpShellService instance;
 boolean running = true;
 static boolean isApprovalWaiting;
 static long sCurrentApprovalEpoch;
 static final long CONFIRM_TIMEOUT_S = 300;
 boolean enabled = true;
 long leaseUntil, grantedDuration;
 int grants, coreDisplays, notificationDisplays, dismissals;
 static long lastOverlayTimeout;
 static int checks, sequence;

 long hostLease;
 Boolean restricted = true;
 String lastLaunch = "restricted:" + "b".repeat(64);
 String readLaunch() { return restricted == null ? null : (restricted ? "restricted:" : "legacy:") + "b".repeat(64); }
 void revokeAuthLease() { hostLease = leaseUntil = 0; }
 static String proof(String root, String session, String query) {
   try {
     javax.crypto.Mac h = javax.crypto.Mac.getInstance("HmacSHA256");
     h.init(new javax.crypto.spec.SecretKeySpec("b".repeat(64).getBytes(), "HmacSHA256"));
     String raw = String.join("\0", "DSHA-ORIGIN-1", root, session, getParam(query, "conversation_title", ""), getParam(query, "agent_title", ""));
     return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(h.doFinal(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
   } catch (Exception ex) { throw new AssertionError(ex); }
 }
 int diagnostics, mounts;
 boolean storageError, lostReceipt;
 boolean isHostExecLeaseActive() { return SystemClock.now < hostLease; }
 void grantHostExecLease(long ms) { hostLease = SystemClock.now + ms; }
 HostDiagnostics.Result runDiagnostic(HostAction action) {
   diagnostics++;
   return new HostDiagnostics.Result(0, new byte[]{65}, new byte[0]);
 }
 String runStorageGuard(String... args) {
   mounts++;
   eq("mount-temp", args[0]); eq("--batch", args[1]); eq("--root-session", args[3]); eq("root", args[4]);
   if (lostReceipt) return "STATE=ERROR\nMOUNTED=UNKNOWN";
   return "STATE=TEMPORARY\nMOUNTED=1\nBATCH_ID=" + args[2] + (storageError ? "" : "\nREMAINING_SEC=600");
 }
 boolean confirmEnabled() { return enabled; }
 boolean isLeaseActive() { return SystemClock.now < leaseUntil; }
 void grantAuthLease(long duration) { grants++; grantedDuration = duration; leaseUntil = SystemClock.now + duration; }
 static String safeDisplay(String value) { return value; }
 static String safeError(Throwable value) { return String.valueOf(value); }
 boolean notificationsEnabled() { return true; }
 void showApprovalWaitingNotification(String title, String reason, long epoch) { ui(); coreDisplays++; }
 void showConfirmNotification(CommandApprovalQueue.Request request, long epoch) { ui(); notificationDisplays++; }
 void dismissConfirmDialog() { ui(); dismissals++; }
  void cancelConfirmNotification() { ui(); isApprovalWaiting = false; sCurrentApprovalEpoch = -1; }
  void cancelRunningNotification() {}
 static void ui() { check(Handler.onUi, "UI work escaped mainHandler"); }

 static class OverlayController { static void dismissConfirm(Context ctx) { ui(); } }
 interface Listener { void decide(ShellDecision decision, long epoch); }
  static class DangerConfirmOverlay {
    static int shows, dismissals;
    static boolean available = true, drawImmediately = true;
    static boolean show(Context c, String command, CommandApprovalSource source,
                        long epoch, long timeout, CommandApprovalQueue.Category category,
                        ApprovalTouchGuard touchGuard, Listener listener) {
      ui(); shows++; lastOverlayTimeout = timeout;
      if (available && drawImmediately) touchGuard.presented(); // Simulated first drawn frame only.
      return available;
    }
    static void dismiss(long epoch) { ui(); dismissals++; }
  }
 static class ConfirmReceiver {
   static int submitted, writes;
   static String value;
   static Runnable pending;
   static void writeApprovalDecision(String decision, ApprovalRequestGate gate, long epoch, Runnable completed) {
     check(pending == null, "Overlapping core file writers");
     submitted++;
     pending = () -> {
       try { gate.writeIfCurrent(epoch, () -> { writes++; value = decision; }); }
       finally { completed.run(); }
     };
   }
   static void finish() { Runnable work = pending; pending = null; check(work != null, "Missing writer"); work.run(); }
 }

 // PRODUCTION_METHODS

 static HttpShellService fresh() {
   check(ConfirmReceiver.pending == null, "Previous test left a core writer running");
   SystemClock.now = 100;
    DangerConfirmOverlay.shows = DangerConfirmOverlay.dismissals = 0;
    DangerConfirmOverlay.available = true;
    DangerConfirmOverlay.drawImmediately = true;
   lastOverlayTimeout = 0;
   ConfirmReceiver.submitted = ConfirmReceiver.writes = 0;
   ConfirmReceiver.value = null;
   instance = new HttpShellService(new Context());
   isApprovalWaiting = false;
   return instance;
 }
 static String id() { return "request_" + String.format("%024d", ++sequence); }
 static String enc(String s) { return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8); }
 String wire(String action, String id, String root, String session, String extra) {
   String endpoint = "/confirm/" + action;
   if (action.equals("submit") && !extra.contains("source_proof=")) extra += "&source_proof=" + proof(root, session, extra);
   return commandApprovalProtocol(endpoint, endpoint + "?request_id=" + enc(id)
       + "&root_session_id=" + enc(root) + "&session_id=" + enc(session) + extra);
 }
 String submit(String root, String session, String mode, String command) {
   String id = id();
   result(wire("submit", id, root, session, "&force=" + mode + "&cmd=" + enc(command)),
       DangerShellGuard.isPolicyBlocked(command) ? "POLICY_BLOCKED" :
       (mode.equals("1") || enabled && !isLeaseActive() &&
           (mode.equals("2") || DangerShellGuard.isDangerous(command))) &&
           (mode.equals("1") || !commandApprovals.isConversationGranted(root)) ? "QUEUED" : "YES");
   return id;
 }
  void pump() { requestApprovalPump(); mainHandler.runOne(); }
  long epoch() { check(activeApproval != null, "No visible approval"); return activeApproval.epoch; }
  void unlock() {
    check(activeApproval != null && !activeApproval.core, "Only a visible native request can unlock");
    SystemClock.now += activeApproval.touchGuard.remainingMs();
    check(activeApproval.touchGuard.canApprove(), "Request was not presented before unlock");
  }
  String active() { return activeApproval == null ? "" : activeApproval.request.id; }
 void state(String id, String root, String session, String value) { result(wire("status", id, root, session, ""), value); }
 static void result(String json, String expected) {
   check(json.contains("\"protocol\":2"), "Wrong protocol: " + json);
   check(json.contains("\"result\":\"" + expected + "\""), "Expected " + expected + ": " + json);
 }
 static void eq(Object expected, Object actual) { check(java.util.Objects.equals(expected, actual), "Expected " + expected + " but got " + actual); }
 static void check(boolean ok, String why) { checks++; if (!ok) throw new AssertionError(why); }

 static void nativeDecisionsAndEpochs() {
   for (ShellDecision choice : ShellDecision.values()) {
     HttpShellService p = fresh();
     String a = p.submit("rootA", "childA", "2", "first");
     String b = p.submit("rootB", "childB", "1", "second");
     eq(0, DangerConfirmOverlay.shows); // The bridge worker must only schedule UI.
     p.pump(); eq(a, p.active()); long old = p.epoch();
     check(!p.resolveConfirm(choice, old - 1), "Accepted old epoch");
      check(!p.resolveConfirm(null, old), "Accepted null decision");
      eq(0, p.grants); eq(0, ConfirmReceiver.submitted);
      if (choice != ShellDecision.DENY) p.unlock();
      if (choice == ShellDecision.ALLOW_CONVERSATION_FULL) {
       check(!p.resolveConfirm(choice, old), "DANGER_COMMAND must reject ALLOW_CONVERSATION_FULL");
       continue;
     }
     check(p.resolveConfirm(choice, old), "Current native decision rejected: " + choice);
     int dismissals = p.dismissals;
     check(!p.resolveConfirm(choice, old), "Duplicate click accepted");
     eq(dismissals, p.dismissals); // Cleanup belongs to the UI pump.
     p.state(a, "rootA", "childA", choice == ShellDecision.DENY ? "NO" : "YES");
     eq(0, ConfirmReceiver.submitted); eq(0, ConfirmReceiver.writes);
     p.pump(); eq(b, p.active()); long next = p.epoch();
     check(next != old, "Next item reused epoch");
     check(!p.resolveConfirm(ShellDecision.ALLOW_10MIN, old), "Old notification affected next item");
     p.state(b, "rootB", "childB", "SHOWING");
     eq(choice == ShellDecision.ALLOW_10MIN ? 1 : 0, p.grants);
     check(!p.isCoreApproval(next), "Native approval misidentified as core");
     check(p.resolveConfirm(false, next), "Boolean deny adapter failed");
     p.pump(); eq("", p.active()); eq(0, ConfirmReceiver.submitted);
   }
 }

 static void conversationGrantUsesVisibleSource() {
   HttpShellService p = fresh();
   String a = p.submit("rootA", "childA", "2", "first");
   String sibling = p.submit("rootA", "childB", "2", "second");
   String foreign = p.submit("rootB", "childB", "2", "third");
    p.pump(); p.unlock(); long epoch = p.epoch();
   // Polling with another source must not alter the source attached to the head.
   result(p.wire("status", a, "rootB", "childB", ""), "FORBIDDEN");
   check(p.resolveConfirm(ShellDecision.ALLOW_CONVERSATION, epoch), "Conversation decision failed");
   check(p.commandApprovals.isConversationGranted("rootA"), "Visible source root not granted");
   check(!p.commandApprovals.isConversationGranted("rootB"), "Grant leaked to other root");
   eq(0, p.grants); eq(0, ConfirmReceiver.submitted);
   p.pump(); eq(foreign, p.active());
   p.state(sibling, "rootA", "childB", "YES");
   p.state(foreign, "rootB", "childB", "SHOWING");
   String forced = p.submit("rootA", "nested", "1", "force");
   p.resolveConfirm(false, p.epoch()); p.pump(); eq(forced, p.active());
    p.unlock(); p.resolveConfirm(true, p.epoch()); p.pump();

   p = fresh(); String unknown = p.submit("", "", "2", "unknown"); p.pump();
    p.unlock(); long unknownEpoch = p.epoch();
   check(!p.resolveConfirm(ShellDecision.ALLOW_CONVERSATION, unknownEpoch), "Unknown source granted");
   p.state(unknown, "", "", "SHOWING");
   check(p.resolveConfirm(true, unknownEpoch), "Invalid conversation consumed claim");
   eq(0, ConfirmReceiver.submitted);
 }

 static void globalLeaseAndGuardPolicy() {
   HttpShellService p = fresh();
   String first = p.submit("rootA", "a", "2", "first");
   String other = p.submit("rootB", "b", "2", "other");
    p.pump(); p.unlock(); check(p.resolveConfirm(ShellDecision.ALLOW_10MIN, p.epoch()), "Global decision failed");
   eq(1, p.grants); eq(600000L, p.grantedDuration);
   p.pump(); p.state(other, "rootB", "b", "YES"); eq("", p.active());
   String safe = p.submit("rootC", "c", "2", "guarded while leased");
   p.state(safe, "rootC", "c", "YES");
   String forced = p.submit("rootC", "c", "1", "forced while leased");
   p.pump(); eq(forced, p.active()); p.resolveConfirm(false, p.epoch()); p.pump();
   SystemClock.now += 600001;
   String expired = p.submit("rootD", "d", "2", "guarded after expiration");
   p.pump(); eq(expired, p.active());
   eq(0, ConfirmReceiver.submitted); eq(0, ConfirmReceiver.writes);

   for (boolean enabled : new boolean[]{false, true}) {
     for (boolean leased : new boolean[]{false, true}) {
       for (String mode : new String[]{"0", "1", "2"}) {
         for (String command : new String[]{"echo harmless", "rm sample-file", "setenforce 0"}) {
           HttpShellService f = fresh(); f.enabled = enabled;
           if (leased) f.leaseUntil = SystemClock.now + 1000;
           String item = id();
           boolean blocked = command.equals("setenforce 0");
           boolean needs = mode.equals("1") || enabled && !leased && (mode.equals("2") || command.startsWith("rm "));
           result(f.wire("submit", item, "r", "s", "&force=" + mode + "&cmd=" + enc(command)),
               blocked ? "POLICY_BLOCKED" : needs ? "QUEUED" : "YES");
         }
       }
     }
   }
 }

 static void protocolOwnershipAndParsing() {
   HttpShellService p = fresh(); String item = id();
   result(p.wire("submit", item, "root", "child", "&force=2&xcmd=wrong&cmd=echo%20a%26b&conversation_title=one"), "QUEUED");
   eq("echo a&b", p.commandApprovals.status(item, "root", "child").request.command);
   result(p.wire("submit", item, "root", "child", "&force=2&cmd=echo%20a%26b&conversation_title=renamed"), "QUEUED");
   result(p.wire("submit", item, "root", "child", "&force=1&cmd=echo%20a%26b"), "CONFLICT");
   result(p.wire("submit", item, "other", "child", "&force=2&cmd=echo%20a%26b"), "CONFLICT");
   String forbidden = p.wire("status", item, "other", "child", "");
   result(forbidden, "FORBIDDEN"); check(!forbidden.contains(item), "Status leaked request identity");
   result(p.wire("cancel", item, "root", "other", ""), "FORBIDDEN");
   p.state(item, "root", "child", "QUEUED");
   eq(0, DangerConfirmOverlay.shows);
    p.pump(); p.unlock(); eq(item, p.active());
   result(p.wire("cancel", item, "root", "child", ""), "CANCELLED");
   check(!p.resolveConfirm(ShellDecision.ALLOW_ONCE, p.epoch()), "Cancelled request accepted");
   p.pump(); eq("", p.active());
   p.state(item, "root", "child", "CANCELLED");
   result(p.wire("submit", item, "root", "child", "&force=2&cmd=echo%20a%26b"), "CANCELLED");
   String missing = id();
   result(p.wire("status", missing, "root", "child", ""), "NOT_FOUND");
   result(p.wire("cancel", missing, "root", "child", ""), "NOT_FOUND");
   result(p.wire("submit", missing, "root", "child", "&force=9&cmd=x"), "INVALID_REQUEST");
   result(p.wire("status", missing, "root", "child", ""), "NOT_FOUND");
   result(p.wire("submit", "short", "root", "child", "&force=2&cmd=x"), "INVALID_REQUEST");
   result(p.wire("submit", id(), "bad\nroot", "child", "&force=2&cmd=x"), "INVALID_REQUEST");
   result(p.wire("submit", id(), "root", "child", "&force=2&cmd="), "INVALID_REQUEST");
   eq(0, ConfirmReceiver.submitted);
 }

 static void coreWriterSerializesQueue() {
   for (boolean allow : new boolean[]{true, false}) {
     HttpShellService p = fresh();
     String nativeFirst = p.submit("r", "s", "2", "first");
     eq("OK", p.enqueueCoreApproval("Core", "permission")); String core = p.coreApprovalId;
     String nativeLast = p.submit("q", "t", "1", "last");
     p.pump(); eq(nativeFirst, p.active());
     check(!p.isCoreApproval(p.epoch()), "FIFO head should be native");
     p.resolveConfirm(false, p.epoch()); p.pump(); eq(core, p.active());
     long epoch = p.epoch(); check(p.isCoreApproval(epoch), "Core head identity lost"); eq(1, p.coreDisplays);
     check(!p.resolveConfirm(ShellDecision.ALLOW_CONVERSATION, epoch), "Core granted conversation");
     check(!p.resolveConfirm(ShellDecision.ALLOW_10MIN, epoch), "Core granted global lease");
     eq(0, p.grants); eq(0, ConfirmReceiver.submitted);
     check(p.resolveConfirm(allow, epoch), "Core once/deny rejected");
     eq(1, ConfirmReceiver.submitted); eq(0, ConfirmReceiver.writes);
     check(p.coreDecisionWriting, "Core write not marked in-flight");
     p.pump(); eq(core, p.active()); // File writer has not finished: do not begin a new epoch.
     p.state(nativeLast, "q", "t", "QUEUED"); eq(epoch, p.epoch());
     check(!p.resolveConfirm(true, epoch), "Duplicate core click accepted");
     ConfirmReceiver.finish();
     eq(1, ConfirmReceiver.writes); eq(allow ? "allowed-once" : "rejected", ConfirmReceiver.value);
     check(!p.coreDecisionWriting, "Core completion failed to release queue");
     p.pump(); eq(nativeLast, p.active()); check(!p.isCoreApproval(p.epoch()), "Native tail became core");
     check(!p.resolveConfirm(true, epoch), "Core epoch accepted for native tail");
     eq(0, p.grants); p.resolveConfirm(false, p.epoch()); p.pump(); eq(1, ConfirmReceiver.writes);
   }
   HttpShellService p = fresh();
   String nativeItem = p.submit("r", "s", "2", "native"); p.pump(); long epoch = p.epoch();
   eq("OK", p.enqueueCoreApproval("Core", "permission")); String core = p.coreApprovalId;
   p.dismissAllApprovalUi(); p.pump();
   eq(nativeItem, p.active()); eq(epoch, p.epoch());
   p.state(core, "", "", "CANCELLED");
   p.resolveConfirm(false, epoch); p.pump(); eq(0, ConfirmReceiver.writes);
 }

 static void gateConcurrencyAndStaleWriters() throws Exception {
   ApprovalRequestGate gate = new ApprovalRequestGate();
   long accepted = gate.begin(); check(gate.claim(accepted), "Claim failed");
   long current = gate.begin();
   gate.writeIfCurrent(accepted, () -> { throw new AssertionError("Stale file write"); });
   gate.expire(current); check(!gate.claim(current), "Expired epoch accepted");
   gate.invalidate(); check(!gate.claim(accepted), "Invalidated epoch accepted");
   ApprovalRequestGate replacement = new ApprovalRequestGate();
   long concurrent = replacement.begin(); check(concurrent != accepted, "Replacement reused epoch");
   AtomicInteger winners = new AtomicInteger(); CountDownLatch start = new CountDownLatch(1);
   Thread[] clicks = new Thread[32];
   for (int i = 0; i < clicks.length; i++) {
     clicks[i] = new Thread(() -> { try { start.await(); if (replacement.claim(concurrent)) winners.incrementAndGet(); }
       catch (InterruptedException failure) { throw new AssertionError(failure); } });
     clicks[i].start();
   }
   start.countDown(); for (Thread click : clicks) click.join(); eq(1, winners.get());
 }

  static void taskCancellationOwnership() {
    HttpShellService p = fresh();
    String a = p.submit("rootA", "child", "2", "first");
    String b = p.submit("rootB", "child", "2", "second");
     p.pump(); p.unlock(); long current = p.epoch();
    eq("OK", p.appTaskCancel("/app/task/cancel?root_session_id=rootB&session_id=child"));
    p.state(a, "rootA", "child", "SHOWING");
    p.state(b, "rootB", "child", "CANCELLED");
    check(p.resolveConfirm(ShellDecision.ALLOW_CONVERSATION, current), "Unrelated cancellation changed current approval");
    p.pump();
    String forced = p.submit("rootA", "nested", "1", "force");
    p.pump();
    p.cancelPendingApprovals();
    p.state(forced, "rootA", "nested", "CANCELLED");
    check(p.commandApprovals.isConversationGranted("rootA"), "Task stop revoked conversation grant");
  }

  static void confirmDisplayTimeoutIs300Seconds() {
    HttpShellService p = fresh();
    String id = p.submit("rootA", "child", "2", "timeout check");
    p.pump();
    eq(300L, lastOverlayTimeout);
    SystemClock.now += 299_999L;
    p.pump();
    p.state(id, "rootA", "child", "SHOWING");
    SystemClock.now += 1L;
    p.pump();
    p.state(id, "rootA", "child", "CONFIRM_TIMEOUT");
  }

  static String nativeExtra(CommandApprovalQueue.Category category) {
    String extra = "&category=" + category.name().toLowerCase(java.util.Locale.ROOT) + "&force=2";
    if (category == CommandApprovalQueue.Category.HOST_EXEC) {
      return extra + "&execution_protocol=1&host_payload=" + encode("[\"getprop\",\"ro.product.model\"]");
    }
    if (category == CommandApprovalQueue.Category.STORAGE_MOUNT) return extra + "&execution_protocol=1&cmd=read";
    return extra + "&cmd=review";
  }
  String submitNative(CommandApprovalQueue.Category category) {
    String request = id();
    result(wire("submit", request, "root", "child", nativeExtra(category)), "QUEUED");
    return request;
  }
  void nativeState(String request, CommandApprovalQueue.Category category, String expected) {
    result(wire("status", request, "root", "child",
        "&category=" + category.name().toLowerCase(java.util.Locale.ROOT)), expected);
  }
  static ShellDecision[] nativeAllows(CommandApprovalQueue.Category category) {
    return category == CommandApprovalQueue.Category.DANGER_COMMAND
        ? new ShellDecision[]{ShellDecision.ALLOW_ONCE, ShellDecision.ALLOW_CONVERSATION, ShellDecision.ALLOW_10MIN}
        : new ShellDecision[]{ShellDecision.ALLOW_ONCE, ShellDecision.ALLOW_CONVERSATION, ShellDecision.ALLOW_CONVERSATION_FULL};
  }
  void rejectAllNativeAllows(long epoch, CommandApprovalQueue.Category category) {
    for (ShellDecision decision : nativeAllows(category)) {
      check(!resolveConfirm(decision, epoch), "Premature allow accepted: " + category + "/" + decision);
    }
    eq(epoch, epoch());
    eq(0, grants); eq(0, ConfirmReceiver.submitted);
  }

  static void allNativeAllowChoicesRespectDelay() {
    for (CommandApprovalQueue.Category category : CommandApprovalQueue.Category.values()) {
      for (boolean fallback : new boolean[]{false, true}) {
        for (ShellDecision decision : nativeAllows(category)) {
          HttpShellService p = fresh();
          DangerConfirmOverlay.available = !fallback;
          String request = p.submitNative(category);
          p.pump(); long epoch = p.epoch();
          eq(fallback ? 1 : 0, p.notificationDisplays);
          eq(1000L, p.activeApproval.touchGuard.remainingMs());
          check(!p.resolveConfirm(decision, epoch), "Allow accepted at 0ms: " + decision);
          p.nativeState(request, category, "SHOWING");
          eq(epoch, p.epoch()); eq(0, p.grants); eq(0, ConfirmReceiver.submitted);
          SystemClock.now += 999L;
          check(!p.resolveConfirm(decision, epoch), "Allow accepted at 999ms: " + decision);
          p.nativeState(request, category, "SHOWING");
          eq(epoch, p.epoch()); eq(0, p.grants); eq(0, ConfirmReceiver.submitted);
          SystemClock.now += 1L;
          check(p.resolveConfirm(decision, epoch), "Early click consumed claim or 1000ms rejected: " + decision);
          check(!p.resolveConfirm(decision, epoch), "Duplicate native decision accepted");
          p.nativeState(request, category, "YES");
          eq(decision == ShellDecision.ALLOW_10MIN ? 1 : 0, p.grants);
          eq(0, ConfirmReceiver.submitted); eq(0, ConfirmReceiver.writes);
          p.pump(); eq("", p.active());
        }
      }
    }
  }

  static void nativeDenyNeedsNoPresentationOrDelay() {
    for (CommandApprovalQueue.Category category : CommandApprovalQueue.Category.values()) {
      for (boolean fallback : new boolean[]{false, true}) {
        HttpShellService p = fresh();
        DangerConfirmOverlay.available = !fallback;
        DangerConfirmOverlay.drawImmediately = false;
        String request = p.submitNative(category);
        p.pump(); long epoch = p.epoch(), now = SystemClock.now;
        check(!p.activeApproval.touchGuard.canApprove(), "Fresh native request unexpectedly unlocked");
        check(p.resolveConfirm(ShellDecision.DENY, epoch), "DENY waited for first draw or delay");
        eq(now, SystemClock.now);
        p.nativeState(request, category, "NO");
        eq(0, p.grants); eq(0, ConfirmReceiver.submitted);
        p.pump(); eq("", p.active());
      }
    }
  }

  static void delayedFirstDrawAndReopenRestartProtection() {
    for (CommandApprovalQueue.Category category : CommandApprovalQueue.Category.values()) {
      HttpShellService p = fresh();
      DangerConfirmOverlay.drawImmediately = false;
      String request = p.submitNative(category);
      p.pump(); long epoch = p.epoch();
      ApprovalTouchGuard guard = p.activeApproval.touchGuard;
      SystemClock.now += 5000L; // Showing/queuing is not the same as a drawn card.
      p.rejectAllNativeAllows(epoch, category);
      guard.presented();
      SystemClock.now += 999L;
      p.rejectAllNativeAllows(epoch, category);
      SystemClock.now += 1L;
      check(guard.canApprove(), "First drawn presentation failed to unlock");
      long oldDown = SystemClock.now;
      guard.hide();
      SystemClock.now += 5000L;
      p.rejectAllNativeAllows(epoch, category);
      guard.presented();
      SystemClock.now += 999L;
      p.rejectAllNativeAllows(epoch, category);
      SystemClock.now += 1L;
      check(!guard.canApproveTouch(oldDown), "Old presentation touch became valid after reopening");
      check(p.resolveConfirm(ShellDecision.ALLOW_ONCE, epoch), "Reopened request failed at new 1000ms boundary");
      p.nativeState(request, category, "YES");
      p.pump(); eq("", p.active());
    }
  }

  static void nativeDelayIsRequestScopedAndCannotResurrectTerminalRequests() {
    for (CommandApprovalQueue.Category category : CommandApprovalQueue.Category.values()) {
      HttpShellService p = fresh();
      String first = p.submitNative(category), second = p.submitNative(category);
      p.pump(); long firstEpoch = p.epoch();
      ApprovalTouchGuard firstGuard = p.activeApproval.touchGuard;
      p.unlock();
      check(p.resolveConfirm(ShellDecision.ALLOW_ONCE, firstEpoch), "First request failed");
      p.pump(); eq(second, p.active()); long secondEpoch = p.epoch();
      check(firstGuard != p.activeApproval.touchGuard, "Requests share the same delay state");
      check(!p.resolveConfirm(ShellDecision.ALLOW_ONCE, firstEpoch), "Old epoch decided new request");
      p.rejectAllNativeAllows(secondEpoch, category);
      SystemClock.now += 999L;
      p.rejectAllNativeAllows(secondEpoch, category);
      SystemClock.now += 1L;
      check(p.resolveConfirm(ShellDecision.ALLOW_ONCE, secondEpoch), "New request did not unlock independently");
      p.nativeState(first, category, "YES"); p.nativeState(second, category, "YES");
      p.pump();

      p = fresh(); String cancelled = p.submitNative(category); p.pump();
      long cancelledEpoch = p.epoch(); p.unlock();
      result(p.wire("cancel", cancelled, "root", "child",
          "&category=" + category.name().toLowerCase(java.util.Locale.ROOT)), "CANCELLED");
      check(!p.resolveConfirm(ShellDecision.ALLOW_ONCE, cancelledEpoch), "Unlocked cancelled request was approved");
      p.nativeState(cancelled, category, "CANCELLED"); p.pump(); eq("", p.active());

      p = fresh(); String expired = p.submitNative(category); p.pump();
      long expiredEpoch = p.epoch(), shownAt = SystemClock.now; p.unlock();
      SystemClock.now = shownAt + CONFIRM_TIMEOUT_S * 1000L;
      check(!p.resolveConfirm(ShellDecision.ALLOW_ONCE, expiredEpoch), "Unlocked expired request was approved");
      p.nativeState(expired, category, "CONFIRM_TIMEOUT"); p.pump(); eq("", p.active());
      eq(0, p.grants); eq(0, ConfirmReceiver.submitted);
    }
  }

  static void coreDecisionsRemainImmediate() {
    for (boolean allow : new boolean[]{false, true}) {
      HttpShellService p = fresh();
      DangerConfirmOverlay.drawImmediately = false;
      eq("OK", p.enqueueCoreApproval("Core", "permission"));
      String request = p.coreApprovalId;
      p.pump(); long now = SystemClock.now;
      check(p.activeApproval.core && p.activeApproval.touchGuard == null, "Core received a native delay guard");
      check(p.resolveConfirm(allow, p.epoch()), "Core once/deny incorrectly delayed");
      eq(now, SystemClock.now); eq(0, DangerConfirmOverlay.shows); eq(1, ConfirmReceiver.submitted);
      p.state(request, "", "", allow ? "YES" : "NO");
      ConfirmReceiver.finish(); p.pump(); eq("", p.active());
    }
  }

  static String encode(String json) {
    return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }
  static void modesAndStrongApproval() {
    HttpShellService p = fresh();
    String host = "&category=host_exec&execution_protocol=1";
    String legacy = host + "&cmd=" + enc("dumpsys battery");
    String read = host + "&host_payload=" + encode("[\"getprop\",\"ro.product.model\"]");
    String item = id();
    String ref = "?request_id=" + item + "&root_session_id=root&session_id=child" + host;
    result(p.wire("submit", item, "root", "child", legacy), "FORBIDDEN");
    result(p.wire("submit", item, "root", "child", read + "&source_proof="), "ORIGIN_MISMATCH");
    result(p.wire("submit", item, "root", "child", read + "&source_proof=" + proof("other", "child", "")), "ORIGIN_MISMATCH");
    result(p.wire("submit", item, "root", "child", read + "&source_proof=" + proof("root", "child", "") + "&agent_title=spoof"), "ORIGIN_MISMATCH");
    p.restricted = null;
    result(p.wire("submit", item, "root", "child", legacy), "ORIGIN_MISMATCH");
    p.restricted = false;
    result(p.wire("submit", item, "root", "child", read), "FORBIDDEN");
    result(p.wire("submit", item, "root", "child", legacy), "QUEUED");
     p.pump(); p.unlock(); check(!p.resolveConfirm(ShellDecision.ALLOW_10MIN, p.epoch()), "host_exec must reject 10-min global lease");
    check(p.resolveConfirm(ShellDecision.ALLOW_ONCE, p.epoch()), "legacy approval");
    result(p.appDiagnosticExecute(ref), "FORBIDDEN");
    p.restricted = true;
    result(p.appDiagnosticExecute(ref), "FORBIDDEN");
    eq(0, p.diagnostics);
    result(p.wire("submit", id(), "root", "child", read), "QUEUED");
     p.pump(); p.unlock(); check(p.resolveConfirm(ShellDecision.ALLOW_CONVERSATION, p.epoch()), "read approval");
    // Conversation grant granted by earlier host_exec approval applies uniformly.
    for (String json : new String[]{"[\"settings\",\"put\",\"system\",\"screen_brightness\",\"100\"]",
            "[\"am\",\"force-stop\",\"org.example.app\"]", "[\"logcat\",\"-d\",\"-t\",\"10\"]",
            "[\"dumpsys\",\"activity\",\"top\"]"}) {
        item = id();
        ref = "?request_id=" + item + "&root_session_id=root&session_id=child" + host;
        result(p.wire("submit", item, "root", "child", host + "&host_payload=" + encode(json)), "YES");
        check(p.appDiagnosticExecute(ref).contains("exit_code"), "no receipt");
        result(p.appDiagnosticExecute(ref), "FORBIDDEN");
        check(p.wire("status", item, "root", "child", host).contains("SUCCEEDED"), "result mismatch");
    }
    eq(4, p.diagnostics);
    // No whitelist/blacklist: arbitrary structured host commands pass through under active grant.
    item = id();
    ref = "?request_id=" + item + "&root_session_id=root&session_id=child" + host;
    result(p.wire("submit", item, "root", "child", host + "&host_payload=" + encode("[\"nsenter\",\"-t\",\"1\",\"-m\",\"sh\"]")), "YES");
    check(p.appDiagnosticExecute(ref).contains("exit_code"), "nsenter receipt");
    eq(5, p.diagnostics);
    // Turning off master switch (危险命令拦截) auto-allows both host_exec and storage_mount without popup.
    HttpShellService off = fresh(); off.enabled = false;
    result(off.wire("submit", id(), "root", "child", host + "&host_payload=" + encode("[\"nsenter\",\"-t\",\"1\",\"-m\",\"id\"]")), "YES");
    result(off.wire("submit", id(), "root", "child", "&category=storage_mount&execution_protocol=1&cmd=" + enc("读取相册")), "YES");
  }
  static void privilegedActions() {
    HttpShellService p = fresh();
    String host = "&category=host_exec&execution_protocol=1";
    String storage = "&category=storage_mount&execution_protocol=1";
    String payload = "&host_payload=" + encode("[\"getprop\",\"ro.product.model\"]");
    String id = id();
    String ref = "?request_id=" + id + "&root_session_id=root&session_id=child" + host;
    result(p.wire("submit", id, "root", "child", "&category=host_exec" + payload), "UPGRADE_REQUIRED");
    for (String bad : new String[]{"", "!!", encode("[]"),
            encode("[\"getprop\",\"ro.product.model\",1]"), encode("[\"\"]")}) {
        result(p.wire("submit", id, "root", "child", host + "&host_payload=" + bad), "UNSUPPORTED_ACTION");
    }
    result(p.wire("submit", id, "root", "child", host + payload + "&cmd=spoof"), "QUEUED");
    result(p.appDiagnosticExecute(ref), "FORBIDDEN");
     p.pump(); p.unlock(); eq("getprop ro.product.model", p.activeApproval.request.command);
    check(p.resolveConfirm(true, p.epoch()), "allow once");
    result(p.wire("status", id, "root", "child", storage), "FORBIDDEN");
    result(p.appDiagnosticExecute(ref + payload), "FORBIDDEN");
    result(p.appDiagnosticExecute(ref.replace("child", "other")), "FORBIDDEN");
    eq(0, p.diagnostics);
    check(p.appDiagnosticExecute(ref).contains("\"stdout\":\"QQ==\""), "missing diagnostic output");
    result(p.appDiagnosticExecute(ref), "FORBIDDEN");
    check(p.wire("status", id, "root", "child", host).contains("SUCCEEDED"), "status after lost reply");
    eq(1, p.diagnostics);
    for (boolean error : new boolean[]{false, true}) {
      id = id();
      ref = "?request_id=" + id + "&root_session_id=root&session_id=child" + storage;
      result(p.wire("submit", id, "root", "child", storage + "&cmd=" + enc("读取 Download/feedlist.csv")), "QUEUED");
       p.pump(); check(p.activeApproval.request.command.contains("整个容器临时可见"), "visibility");
       p.unlock();
       check(p.resolveConfirm(true, p.epoch()), "mount approval");
      p.storageError = error;
      p.appStorageExecute(ref);
      check(p.appStorageExecute(ref).startsWith("[FORBIDDEN"), "repeated mount");
      check(p.wire("status", id, "root", "child", storage).contains(error ? "FAILED" : "SUCCEEDED"), "mount receipt");
    }
    eq(2, p.mounts);
    id = id();
    ref = "?request_id=" + id + "&root_session_id=root&session_id=child" + storage;
    result(p.wire("submit", id, "root", "child", storage), "QUEUED");
     p.pump(); p.unlock(); check(p.resolveConfirm(true, p.epoch()), "mount approval");
    p.lostReceipt = true;
    p.appStorageExecute(ref);
    check(p.wire("status", id, "root", "child", storage).contains("UNKNOWN"), "missing receipt");
    check(p.appStorageExecute(ref).startsWith("[FORBIDDEN"), "replayed unknown result");
    eq(3, p.mounts);
  }

  public static void main(String[] args) throws Exception {
   modesAndStrongApproval();
   privilegedActions();
   nativeDecisionsAndEpochs();
   conversationGrantUsesVisibleSource();
   globalLeaseAndGuardPolicy();
   protocolOwnershipAndParsing();
    coreWriterSerializesQueue();
    gateConcurrencyAndStaleWriters();
     taskCancellationOwnership();
     confirmDisplayTimeoutIs300Seconds();
    allNativeAllowChoicesRespectDelay();
    nativeDenyNeedsNoPresentationOrDelay();
    delayedFirstDrawAndReopenRestartProtection();
    nativeDelayIsRequestScopedAndCannotResurrectTerminalRequests();
    coreDecisionsRemainImmediate();
    System.out.println("Production approval service integration passed: " + checks + " assertions");
 }
}
'''


if __name__ == '__main__':
    unittest.main()
