#!/usr/bin/env python3
"""Run startup progress regressions with JDK 17 only; never build or run an APK.

Compiles real StartupDiagnostics/StartupTrace/WebLifecycle and the complete real
LaunchPresenter. HarnessController entry/state methods and StartupStepsView.bindRow
and its environment-failure/finally branches are copied verbatim into memory-only
fixtures; only restart's 200ms sleep becomes a recorded no-op. Root/process/socket/
Android dependencies cannot reach a device.
The tiny JSON stub supports the flat string/boolean events exercised here, not
general JSON. UI animation, Android rendering and the real asynchronous process
body remain outside this host test's coverage. All generated files are temporary.
"""

from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import textwrap


REPO = Path(__file__).resolve().parent.parent
MAIN = REPO / 'app/src/main/java/com/deepseekharness/app'
CONTROLLER = MAIN / 'core/HarnessController.java'
PRESENTER = MAIN / 'ui/contract/LaunchPresenter.java'
STEPS_VIEW = MAIN / 'ui/StartupStepsView.java'
PRODUCTION = [
    MAIN / 'core/StartupDiagnostics.java',
    MAIN / 'util/StartupTrace.java',
    MAIN / 'util/SensitiveData.java',
    MAIN / 'util/PluginFailureOwner.java',
    MAIN / 'util/WebLifecycle.java',
    PRESENTER, MAIN / 'ui/contract/LaunchActions.java',
    MAIN / 'ui/contract/LaunchUiState.java',
]
PARSE_SOURCES = PRODUCTION + [CONTROLLER, STEPS_VIEW, MAIN / 'ui/LaunchFragment.java']


def extract(text, signature):
    """Extract a real method/type, respecting braces inside comments and literals."""
    start = text.index(signature)
    opening = text.index('{', start)
    depth, quote, line_comment, block_comment = 0, '', False, False
    i = opening
    while i < len(text):
        char = text[i]
        following = text[i + 1] if i + 1 < len(text) else ''
        if line_comment:
            line_comment = char != '\n'
        elif block_comment:
            if char == '*' and following == '/':
                block_comment = False
                i += 1
        elif quote:
            if char == '\\':
                i += 1
            elif char == quote:
                quote = ''
        elif char == '/' and following == '/':
            line_comment = True
            i += 1
        elif char == '/' and following == '*':
            block_comment = True
            i += 1
        elif char in ('"', "'"):
            quote = char
        elif char == '{':
            depth += 1
        elif char == '}':
            depth -= 1
            if depth == 0:
                return text[start:i + 1]
        i += 1
    raise AssertionError('Unclosed Java declaration: ' + signature)


STUBS = {
    'android/os/SystemClock.java': '''
        package android.os;
        public final class SystemClock {
            public static long now;
            public static long elapsedRealtime() { return now; }
        }
    ''',
    'android/os/Looper.java': '''
        package android.os;
        public final class Looper {
            private static final Thread MAIN_THREAD = Thread.currentThread();
            private static final Looper MAIN = new Looper();
            public static Looper getMainLooper() { return MAIN; }
            public static Looper myLooper() { return Thread.currentThread() == MAIN_THREAD ? MAIN : null; }
        }
    ''',
    'android/os/Handler.java': '''
        package android.os;
        import java.util.*;
        public final class Handler {
            private record Task(Handler owner, Runnable runnable, long when, long order) {}
            private static long sequence;
            private static final PriorityQueue<Task> QUEUE = new PriorityQueue<>(
                    Comparator.comparingLong(Task::when).thenComparingLong(Task::order));
            public Handler(Looper looper) {}
            public boolean post(Runnable runnable) { return postDelayed(runnable, 0); }
            public boolean postDelayed(Runnable runnable, long delay) {
                synchronized (QUEUE) {
                    QUEUE.add(new Task(this, runnable, SystemClock.now + Math.max(0, delay), sequence++));
                }
                return true;
            }
            public void removeCallbacks(Runnable runnable) {
                synchronized (QUEUE) { QUEUE.removeIf(t -> t.owner == this && t.runnable == runnable); }
            }
            public void removeCallbacksAndMessages(Object token) {
                if (token != null) throw new AssertionError("unsupported token");
                synchronized (QUEUE) { QUEUE.removeIf(t -> t.owner == this); }
            }
            public static void reset(long now) {
                synchronized (QUEUE) { QUEUE.clear(); sequence = 0; SystemClock.now = now; }
                Looper.getMainLooper();
            }
            public static void drain() { advance(0); }
            public static void advance(long milliseconds) {
                if (Looper.myLooper() != Looper.getMainLooper()) throw new AssertionError("not main thread");
                long target = SystemClock.now + milliseconds;
                int count = 0;
                while (true) {
                    Task next;
                    synchronized (QUEUE) {
                        if (QUEUE.isEmpty() || QUEUE.peek().when > target) break;
                        next = QUEUE.remove();
                    }
                    SystemClock.now = Math.max(SystemClock.now, next.when);
                    next.runnable.run();
                    if (++count > 10000) throw new AssertionError("runaway Handler queue");
                }
                SystemClock.now = target;
            }
            public static int pending() { synchronized (QUEUE) { return QUEUE.size(); } }
        }
    ''',
    'android/content/SharedPreferences.java': '''
        package android.content;
        public final class SharedPreferences {
            public boolean getBoolean(String key, boolean fallback) { return fallback; }
        }
    ''',
    'android/content/Context.java': '''
        package android.content;
        public class Context {
            public static final int MODE_PRIVATE = 0;
            public Context getApplicationContext() { return this; }
            public java.io.File getFilesDir() { return new java.io.File(System.getProperty("java.io.tmpdir")); }
            public SharedPreferences getSharedPreferences(String name, int mode) { return new SharedPreferences(); }
        }
    ''',
    'android/app/Activity.java': '''
        package android.app;
        public class Activity extends android.content.Context {
            public boolean isFinishing() { return false; }
            public boolean isDestroyed() { return false; }
            public void runOnUiThread(Runnable runnable) {
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) runnable.run();
                else new android.os.Handler(android.os.Looper.getMainLooper()).post(runnable);
            }
            public void startActivity(android.content.Intent intent) { throw new AssertionError("device UI forbidden"); }
        }
    ''',
    'android/content/Intent.java': '''
        package android.content;
        public class Intent {
            public static final String ACTION_VIEW = "view";
            public Intent() {}
            public Intent(String action, android.net.Uri uri) {}
        }
    ''',
    'android/net/Uri.java': '''
        package android.net;
        public final class Uri { public static Uri parse(String text) { return new Uri(); } }
    ''',
    'android/widget/Toast.java': 'package android.widget; public final class Toast {}',
    'android/util/Log.java': '''
        package android.util;
        public final class Log {
            public static int w(String tag, String text, Throwable error) { return 0; }
        }
    ''',
    'org/json/JSONObject.java': '''
        package org.json;
        public final class JSONObject {
            private final java.util.Map<String, Object> values = new java.util.HashMap<>();
            public JSONObject() {}
            public JSONObject(String text) {
                text = text.trim();
                if (!text.startsWith("{") || !text.endsWith("}")) throw new IllegalArgumentException(text);
                String body = text.substring(1, text.length() - 1).trim();
                if (body.isEmpty()) return;
                for (String part : body.split(",")) {
                    int colon = part.indexOf(':');
                    if (colon < 0) throw new IllegalArgumentException(text);
                    String key = unquote(part.substring(0, colon).trim());
                    String value = part.substring(colon + 1).trim();
                    values.put(key, !value.isEmpty() && value.charAt(0) == 34
                            ? unquote(value) : Boolean.valueOf(value));
                }
            }
            private static String unquote(String text) {
                if (text.length() < 2 || text.charAt(0) != 34 || text.charAt(text.length() - 1) != 34)
                    throw new IllegalArgumentException(text);
                return text.substring(1, text.length() - 1);
            }
            public JSONObject put(String key, Object value) { values.put(key, value); return this; }
            public String optString(String key) { Object value = values.get(key); return value == null ? "" : value.toString(); }
            public boolean optBoolean(String key) { return Boolean.TRUE.equals(values.get(key)); }
            public JSONArray optJSONArray(String key) { return null; }
        }
    ''',
    'org/json/JSONArray.java': '''
        package org.json;
        public final class JSONArray {
            public int length() { return 0; }
            public String optString(int index) { return ""; }
        }
    ''',
    'com/deepseekharness/app/core/DiagnosticLog.java': '''
        package com.deepseekharness.app.core;
        public final class DiagnosticLog {
            public static void record(android.content.Context context, String type, String detail) {}
        }
    ''',
    'com/deepseekharness/app/core/ConfigStore.java': '''
        package com.deepseekharness.app.core;
        public final class ConfigStore {
            private int port = 3080;
            public int getPortInt() { return port; }
            public void setPort(String value) { port = Integer.parseInt(value); }
        }
    ''',
    'com/deepseekharness/app/util/Compat.java': '''
        package com.deepseekharness.app.util;
        public final class Compat {
            public static boolean isSymbolicLink(java.io.File file) { throw new AssertionError("file IO forbidden"); }
            public static void write(java.io.File file, byte[] bytes) { throw new AssertionError("file IO forbidden"); }
        }
    ''',
    'com/deepseekharness/app/util/TextLogTail.java': '''
        package com.deepseekharness.app.util;
        public final class TextLogTail {
            public static String read(java.io.File file, int limit) { throw new AssertionError("file IO forbidden"); }
        }
    ''',
    'com/deepseekharness/app/util/Constants.java': '''
        package com.deepseekharness.app.util;
        public final class Constants {
            public static final String PREFS = "prefs", KEY_LAN_MODE = "lan";
        }
    ''',
    'com/deepseekharness/app/util/ToastHelper.java': '''
        package com.deepseekharness.app.util;
        public final class ToastHelper {
            public static void show(android.content.Context context, String message) {}
        }
    ''',
    'com/deepseekharness/app/HarnessService.java': '''
        package com.deepseekharness.app;
        public final class HarnessService {
            public static HarnessService currentInstance;
            public void refreshNotification() {}
            public static void checkAndSyncService(android.content.Context context) {}
            public static void stopServiceIfNecessary(android.content.Context context) {}
        }
    ''',
    'com/deepseekharness/app/LanProxyService.java': '''
        package com.deepseekharness.app;
        public final class LanProxyService {
            public static final int LAN_PORT = 3080;
            public static boolean isBound() { return false; }
            public static String getStartFailure() { return ""; }
        }
    ''',
    'com/deepseekharness/app/ui/QuickChatSheetActivity.java': '''
        package com.deepseekharness.app.ui;
        public final class QuickChatSheetActivity {
            public static android.content.Intent createLaunchIntent(android.content.Context context) {
                throw new AssertionError("device UI forbidden");
            }
        }
    ''',
}


CONTROLLER_FIXTURE = '''
    package com.deepseekharness.app.core;
    import android.content.Context;
    import android.os.Handler;
    import android.os.Looper;
    import android.util.Log;
    import com.deepseekharness.app.util.StartupTrace;
    import com.deepseekharness.app.util.WebLifecycle;
    import java.util.*;
    import java.util.concurrent.*;
    import java.util.function.Consumer;
    public final class HarnessController {
        public final WebLifecycle lifecycle = new WebLifecycle();
        public final MemoryQueue io = new MemoryQueue();
        public final MemoryProcess webProc = new MemoryProcess();
        private final MemoryEnvironment proot = new MemoryEnvironment();
        private Process activeStartProcess;
        private final StartupDiagnostics startupDiagnostics;
        private final Context ctx;
        private final ConfigStore config = new ConfigStore();
        private final Handler uiHandler = new Handler(Looper.getMainLooper());
        private final java.util.concurrent.CopyOnWriteArrayList<StatusListener> statusListeners =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        private String webAuthUrl = "";
        private boolean lastKnownWebRunning;
        public int refreshes, recoveries, asyncStarts;
        public boolean stopSentinel;
        private static HarnessController instance;
        public HarnessController(Context context) {
            ctx = context; startupDiagnostics = new StartupDiagnostics(context); instance = this;
        }
        public static HarnessController get(Context context) {
            if (instance == null) throw new AssertionError("fixture not initialized");
            return instance;
        }
        public static final class MemoryQueue {
            public boolean reject;
            private final Queue<Runnable> tasks = new ArrayDeque<>();
            public void execute(Runnable task) {
                if (reject) throw new RejectedExecutionException("fixture queue rejected");
                tasks.add(task);
            }
            public int size() { return tasks.size(); }
            public void runNext() { tasks.remove().run(); }
        }
        public static final class MemoryProcess { public int stops; public void stop() { stops++; } }
        private static final class MemoryEnvironment { boolean isEnvironmentReady() { return false; } }
        public enum WakeResult { OK, NO_RECEIPT, STOPPED, FAILED }
        public interface StatusListener { void onStatusChanged(); }
        public StartupDiagnostics startupDiagnostics() { return startupDiagnostics; }
        public ConfigStore config() { return config; }
        public void asyncRefreshStatus() { refreshes++; }
        public void tryRecoverRunningUrl() { recoveries++; }
        public boolean isStarting() { return lifecycle.isStarting(); }
        public boolean isRestarting() { return lifecycle.isRestarting(); }
        public boolean isStopping() { return lifecycle.isStopping(); }
        public boolean isUserStopped() { return lifecycle.isUserStopped(); }
        public boolean isWebRunning() { return lastKnownWebRunning; }
        public boolean isFrozen() { return false; }
        public boolean isEnvironmentReady() { return true; }
        public boolean shouldCheckWake() { return false; }
        public String getWebAuthUrl() { return webAuthUrl; }
        public static String getLanAddress() { return ""; }
        public void resumeIfFrozen(String reason, Consumer<WakeResult> result) {
            throw new AssertionError("device wake forbidden");
        }
        public void stopWeb(Consumer<String> result) { throw new AssertionError("device stop forbidden"); }
        public void fixturePublishStatus() { notifyStatusChanged(); }
        public void fixtureReportStatus(long generation, Consumer<String> callback, String message) {
            reportStatus(generation, callback, message);
        }
        public void fixtureEnvironmentFailure(long generation, Consumer<String> onStatus) {
            /* REAL_ENVIRONMENT_FAILURE */
            throw new AssertionError("fixture must take the unavailable-environment branch");
        }
        public void fixtureFinally(long generation) {
            boolean draining = false;
            Process startedProc = null;
            try {} /* REAL_START_FINALLY */
        }
        private void destroyStartProcessAsync(Process process) {
            throw new AssertionError("process cleanup forbidden in host fixture");
        }
        public int fixtureStatusListeners() { return statusListeners.size(); }
        public StartupState fixtureState(long generation, boolean starting, boolean restarting,
                boolean stopping, StartupTrace.Snapshot trace) {
            return new StartupState(generation, starting, restarting, stopping, trace);
        }
        private boolean hasStopSentinel() { return stopSentinel; }
        private void fixtureDelay(long milliseconds) {
            if (milliseconds != 200) throw new AssertionError("unexpected restart delay");
        }
        // Deliberately do not compile or execute the production process/Root body.
        private void startWeb(long generation, Consumer<String> callback) {
            if (!lifecycle.isCurrent(generation)) return;
            asyncStarts++;
            startupDiagnostics.stage(generation, "检查环境与依赖");
        }
        /* REAL_CONTROLLER_METHODS */
    }
'''

ROW_FIXTURE = '''
    import com.deepseekharness.app.util.StartupTrace;
    public final class StartupRowFixture {
        private static final String VISUAL_RUNNING = "running", VISUAL_STOPPED = "stopped",
                VISUAL_OK = "ok", VISUAL_WARN = "warn", VISUAL_ERR = "err";
        private boolean running;
        private long baseElapsedMs;
        private final Object context = new Object();
        private static class Widget {
            String text = "";
            void setText(CharSequence value) { text = value.toString(); }
            void setTextColor(int color) {}
            void setTypeface(Object face, int style) {}
            void removeAllViews() {}
            void setVisibility(int visibility) {}
            void setBackgroundResource(int resource) {}
            void setClickable(boolean value) {}
            void setFocusable(boolean value) {}
            void setOnClickListener(java.util.function.Consumer<Object> listener) {}
        }
        private static final class RowHolder {
            final Widget root = new Widget(), label = new Widget(), time = new Widget(),
                    issuesBox = new Widget(), issuePill = new Widget(), chevron = new Widget();
            String labelKey = "", issuesSignature = "", visualState = "", pillKey = "";
            long startMs;
            boolean isWarnOnly, hasExpandableIssues, expanded;
        }
        private static class Typeface { static final int BOLD = 1, NORMAL = 0; }
        private static class View { static final int GONE = 8, VISIBLE = 0; }
        private static class R {
            static class color { static final int text_muted = 0, err = 1, warn = 2; }
            static class drawable { static final int bg_startup_issue_box_warn = 0, bg_startup_issue_box = 1; }
        }
        private static class ContextCompat { static int getColor(Object context, int color) { return color; } }
        private CharSequence formatLabel(StartupTrace.StepItem step) { return step.label + step.detail; }
        private String buildIssuesSignature(java.util.List<StartupTrace.IssueItem> issues) { return issues.toString(); }
        private void populateIssues(Widget box, java.util.List<StartupTrace.IssueItem> issues) {}
        private void toggleExpanded(RowHolder holder) {}
        private void applyTrailingVisuals(RowHolder holder, String state, int err, int warn, boolean animate) {}
        private String buildPillText(String state, int err, int warn) { return String.valueOf(err + warn); }
        private void applyRowBackground(RowHolder holder) {}
        private void syncExpandedState(RowHolder holder) {}
        public static String[] display(StartupTrace.StepItem step, boolean running, long elapsed) {
            StartupRowFixture fixture = new StartupRowFixture();
            fixture.running = running; fixture.baseElapsedMs = elapsed;
            RowHolder holder = new RowHolder();
            fixture.bindRow(holder, step, true);
            return new String[] {holder.time.text, holder.visualState, holder.label.text};
        }
        /* REAL_BIND_ROW */
    }
'''


def fixture_sources():
    source = CONTROLLER.read_text(encoding='utf-8')
    signatures = [
        'public static final class StartupState', 'public StartupState startupState()',
        'public boolean startWeb(Consumer<String> onStatus)',
        'public boolean restartWeb(Consumer<String> onStatus)',
        'public boolean restartWebAutomatically(', 'private boolean requestStart(',
        'public void addStatusListener(', 'public void removeStatusListener(',
        'private void notifyStatusChanged()', 'private void reportStatus(',
        'public long getWebGeneration()',
    ]
    asynchronous = extract(source, 'private void startWeb(long generation,')
    environment_failure = extract(asynchronous, 'if (!proot.isEnvironmentReady())')
    start_finally = extract(asynchronous, 'finally {')
    methods = '\n'.join(extract(source, signature) for signature in signatures)
    for forbidden in ('Runtime.getRuntime', 'ProcessBuilder', 'java.net.', 'new Socket', '"su"', '.exec('):
        if forbidden in methods + environment_failure + start_finally:
            raise AssertionError('Unsafe code in controller entry fixture: ' + forbidden)
    if methods.count('Thread.sleep(200);') != 1:
        raise AssertionError('Review the restart fixture: expected exactly one 200ms sleep')
    methods = methods.replace('Thread.sleep(200);', 'fixtureDelay(200);')
    if 'startupDiagnostics.begin(' in asynchronous:
        raise AssertionError('Async startWeb must not begin/reset diagnostics a second time')
    presenter = PRESENTER.read_text(encoding='utf-8')
    for removed in ('MAX_POLL_COUNT', 'POLL_INTERVAL_MS', 'pollStateRunnable'):
        if removed in presenter:
            raise AssertionError('Legacy fixed-count startup polling remains: ' + removed)
    return {
        'com/deepseekharness/app/core/HarnessController.java':
            CONTROLLER_FIXTURE.replace('/* REAL_CONTROLLER_METHODS */', methods)
                .replace('/* REAL_ENVIRONMENT_FAILURE */', environment_failure)
                .replace('/* REAL_START_FINALLY */', start_finally),
        'StartupRowFixture.java': ROW_FIXTURE.replace('/* REAL_BIND_ROW */',
            extract(STEPS_VIEW.read_text(encoding='utf-8'), 'private void bindRow(')),
    }


def main():
    javac, java = shutil.which('javac'), shutil.which('java')
    if not javac or not java:
        raise SystemExit('JDK 17+ required: javac and java must be on PATH')
    generated = dict(STUBS)
    generated.update(fixture_sources())
    with tempfile.TemporaryDirectory(prefix='dsha-startup-progress-') as temporary:
        root = Path(temporary).resolve()
        sources = []
        for name, content in generated.items():
            path = root / 'sources' / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(textwrap.dedent(content).strip() + '\n', encoding='utf-8')
            sources.append(str(path))
        sources.extend(map(str, PRODUCTION))
        sources.extend(str(REPO / 'tools/java-tests' / name)
                       for name in ('StartupProgressTest.java', 'JavaSyntaxTest.java'))
        classes = root / 'classes'
        classes.mkdir()
        subprocess.run([javac, '--release', '17', '-encoding', 'UTF-8', '-d', str(classes)]
                       + sources, cwd=root, check=True, timeout=45)
        subprocess.run([java, '-ea', '-Djava.io.tmpdir=' + str(root), '-cp', str(classes),
                        'StartupProgressTest'], cwd=root, check=True, timeout=30)
        parse_sources = list(dict.fromkeys(PARSE_SOURCES + [Path(p).resolve() for p in sys.argv[1:]]))
        subprocess.run([java, '-cp', str(classes), 'JavaSyntaxTest'] + list(map(str, parse_sources)),
                       cwd=root, check=True, timeout=30)
    print('PASS startup progress host regressions (no APK, Root, processes or sockets)')


if __name__ == '__main__':
    main()
