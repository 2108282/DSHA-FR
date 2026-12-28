#!/usr/bin/env python3
"""Exercise APK entry and screen gates with a fake script. No Android, su or sockets."""
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import unittest

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / 'app/src/main/java/com/deepseekharness/app'
CONTROLLER = MAIN / 'core/HarnessController.java'
SERVICE = MAIN / 'HarnessService.java'
SHEETS = [MAIN / 'ui' / (prefix + 'QuickChatSheetActivity.java') for prefix in ('', 'Pure')]
PRESENTER = MAIN / 'ui/contract/LaunchPresenter.java'


def method(text, signature):
    start = text.index(signature)
    depth = 0
    for i in range(text.index('{', start), len(text)):
        depth += (text[i] == '{') - (text[i] == '}')
        if not depth:
            return text[start:i + 1]
    raise AssertionError(signature)


class WakeTests(unittest.TestCase):
    def test_explicit_entries_only(self):
        for sheet in SHEETS:
            text = sheet.read_text()
            self.assertNotIn('resumeIfFrozen', method(text, 'protected void onResume()'))
            self.assertIn('if (savedInstanceState == null) controller.resumeIfFrozen',
                          method(text, 'protected void onCreate(Bundle'))
            self.assertIn('resumeIfFrozen', method(text, 'protected void onNewIntent('))
            touch = method(text, 'public boolean dispatchTouchEvent(')
            self.assertIn('MotionEvent.ACTION_DOWN', touch)
            self.assertIn('!sIsRemoteActive', touch)
            self.assertIn('controller.shouldCheckTouchWake()', touch)
            self.assertIn('return super.dispatchTouchEvent(event);', touch)
            toggle = method(text, 'private void toggleDshConnectionTarget(')
            self.assertEqual(toggle.count('resumeIfFrozen('), 1)
            self.assertLess(toggle.index('mountWebViewToContainer(sRemoteWebView);'),
                            toggle.index('controller.resumeIfFrozen("快捷抽屉切回本机")'))
            self.assertLess(toggle.index('controller.resumeIfFrozen('),
                            toggle.rindex('updateWebViewSlotVisibility();'))
        primary = method(PRESENTER.read_text(), 'public void onPrimaryActionClick()')
        self.assertIn('if ((isFrozen || running || hasUrl) && controller.shouldCheckWake())', primary)
        self.assertIn('controller.getWebGeneration()', primary)
        self.assertIn('WakeResult.NO_RECEIPT', primary)
        self.assertTrue(primary.rstrip().endswith('doStart();\n    }'))
        bridge = (MAIN / 'HttpShellService.java').read_text()
        route = method(bridge, 'if (path.startsWith("/app/freeze/state"))')
        self.assertIn('hc.resumeIfFrozen("局域网代理唤醒");', route)
        self.assertNotIn('shouldCheckTouchWake', route)

    def test_service_lifecycle(self):
        service = SERVICE.read_text()
        receiver = method(service, 'private static synchronized void watchFreezerScreen(')
        for token in ('ACTION_SCREEN_OFF', 'ACTION_SCREEN_ON', 'goAsync()', 'result::finish'):
            self.assertIn(token, receiver)
        for token in ('ACTION_USER_PRESENT', 'resumeIfFrozen', 'acquireLocks', 'newWakeLock'):
            self.assertNotIn(token, receiver)
        self.assertEqual(service.count('newWakeLock('), 1)
        self.assertIn('TASK_LOCK_LIMIT_MS = 10 * 60 * 1000L', service)
        edge = method(service, 'public static void onTaskStateChanged(')
        self.assertIn('updateTaskBudget(running,', edge)
        self.assertIn('!pm.isInteractive()', edge)
        self.assertIn('controller.reportScreen(false,', edge)
        self.assertIn('HarnessService.onTaskStateChanged(ctx, true)',
                      method((MAIN / 'HttpShellService.java').read_text(), 'private String appTaskRunning('))
        update = method(service, 'public static void updateCoreState(')
        self.assertLess(update.index('setFrozenState'), update.index('isPersistentNotificationEnabled'))
        text = CONTROLLER.read_text()
        self.assertIn('getBoolean(FROZEN_HINT, false)', text)
        self.assertIn('putBoolean(FROZEN_HINT, frozen)', text)
        start = method(text, 'private void startWeb(long')
        self.assertLess(start.index('allowAlarm(true)'), start.index('String startCmd'))
        stop = method(text, 'private Future<?> enqueueStop(')
        self.assertLess(stop.index('allowAlarm(false)'), stop.index('webProc.stop()'))
        self.assertNotIn('allowAlarm(', method(service, 'public void onDestroy()'))

    def test_screen_off_task_handoff(self):
        # Use the real budget, acquire and asynchronous release paths with fake timed locks.
        source = SERVICE.read_text()
        methods = '\n'.join(method(source, s) for s in (
            'static boolean updateTaskBudget(', 'private synchronized void acquireLocks(',
            'private synchronized void releaseLocks(', 'private synchronized void releaseWifiLock(',
            'private synchronized void expireTaskLocks(',
            'public synchronized void checkAndReleaseLocksIfIdle('))
        fixture = r'''
import java.util.concurrent.atomic.AtomicLong;
public class Handoff {
    static long now, sLastTaskActiveTime;
    static final long TASK_LOCK_LIMIT_MS = 600000;
    static final AtomicLong taskLockDeadline = new AtomicLong();
    static boolean running;
    boolean isTaskRunning() { return running; }
    static class android {
        static class os {
            static class SystemClock { static long elapsedRealtime() { return now; } }
            static class PowerManager {
                static final int PARTIAL_WAKE_LOCK = 1;
                boolean isInteractive() { return false; }
                WakeLock newWakeLock(int mode, String tag) { return new WakeLock(); }
                static class WakeLock {
                    long until;
                    void setReferenceCounted(boolean b) { assert !b; }
                    void acquire(long ms) { until = now + ms; }
                    void release() { until = 0; }
                    boolean isHeld() { return until > now; }
                }
            }
        }
        static class net { static class wifi { static class WifiManager {
            static final int WIFI_MODE_FULL_HIGH_PERF = 1;
            static class WifiLock extends os.PowerManager.WakeLock { void acquire() { throw new AssertionError(); } }
            WifiLock createWifiLock(int mode, String tag) { throw new AssertionError(); }
        }}}
        static class util { static class Log {
            static void i(String t, String m) {}
            static void w(String t, String m) { throw new AssertionError(m); }
        }}
    }
    static class SensitiveData { static String redact(String s) { return s; } }
    static class ConfigStore { ConfigStore(Handoff s) {} boolean isLanMode() { return false; } }
    static class Handler {
        long until;
        void removeCallbacks(Runnable r) { until = 0; }
        void postDelayed(Runnable r, long ms) { until = now + ms; }
    }
    final Handler screenOffTimeoutHandler = new Handler();
    final Runnable screenOffTimeoutRunnable = this::expireTaskLocks;
    android.os.PowerManager.WakeLock wakeLock;
    long heldTaskDeadline;
    android.net.wifi.WifiManager.WifiLock wifiLock;
    static final String POWER_SERVICE = "power", WIFI_SERVICE = "wifi";
    Handoff getApplicationContext() { return this; }
    Object getSystemService(String s) { assert POWER_SERVICE.equals(s); return new android.os.PowerManager(); }
    public static void main(String[] args) {
        Handoff service = new Handoff();
        now = 100;
        updateTaskBudget(running = true, now);
        service.acquireLocks();
        var a = service.wakeLock;
        assert a.until == 600100;
        now = 599100;
        assert updateTaskBudget(running = false, now);
        Runnable delayed = service::checkAndReleaseLocksIfIdle;
        assert a.isHeld();
        now++;
        updateTaskBudget(running = true, now);
        service.acquireLocks();
        var b = service.wakeLock;
        assert a != b && !a.isHeld() && b.until == 1199101;
        delayed.run();
        now = 600101;
        service.expireTaskLocks();
        assert b.isHeld();
        updateTaskBudget(true, now);
        service.acquireLocks();
        assert service.wakeLock == b && b.until == 1199101;
        assert service.screenOffTimeoutHandler.until == b.until;
        now = b.until;
        service.expireTaskLocks();
        updateTaskBudget(true, now);
        service.acquireLocks();
        assert service.wakeLock == null;
    }
''' + methods.replace('com.deepseekharness.app.core.ConfigStore', 'ConfigStore') + '\n}\n'
        with TemporaryDirectory(prefix='freezer-handoff-') as temp:
            probe = Path(temp) / 'Handoff.java'
            probe.write_text(fixture)
            run(['javac', '--release', '17', '-d', temp, probe], check=True, timeout=30)
            run(['java', '-ea', '-cp', temp, 'Handoff'], check=True, timeout=15)

    def test_controller_without_device(self):
        # Compile only real gate/receipt methods. runFreezer below records commands in memory.
        source = CONTROLLER.read_text()
        methods = '\n'.join(method(source, s) for s in (
            'public enum WakeResult', 'public boolean shouldReportScreen()',
            'public void reportScreen(', 'public boolean shouldCheckWake()', 'public boolean shouldCheckTouchWake()',
            'public void resumeIfFrozen(String trigger)', 'public void resumeIfFrozen(String trigger,',
            'static WakeResult freezeReceipt(', 'static WakeResult wakeReceipt('))
        methods += '\n' + method(SERVICE.read_text(), 'static boolean updateTaskBudget(')
        self.assertNotIn('ProcessBuilder', methods)
        fixture = r'''
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import com.deepseekharness.app.util.ShellQuote;
public class Probe {
    static boolean isFrozen, enabled = true, stopped, stopping, lastKnownWebRunning;
    static volatile long now, nextTouchCheckMs;
    static class android { static class os { static class SystemClock {
        static long elapsedRealtime() { return now; }
    }}}
    static volatile long generation;
    static String webAuthUrl = "";
    static final String FREEZER = "script ";
    static final Object wakeMonitor = new Object();
    static final AtomicLong screenSequence = new AtomicLong();
    static final AtomicLong taskLockDeadline = new AtomicLong();
    static final long TASK_LOCK_LIMIT_MS = 600000;
    static long sLastTaskActiveTime;
    static final Queue<Runnable> queued = new ArrayDeque<>();
    static final Executor screenIo = queued::add;
    static CompletableFuture<WakeResult> waking;
    static class Log { static void w(String tag, String message) {} }
    static class Config { boolean isIdleFreezeEnabled() { return enabled; } }
    static final Config config = new Config();
    static class Handler { void post(Runnable r) { r.run(); } }
    static final Handler uiHandler = new Handler();
    long getWebGeneration() { return generation; }
    boolean isStopping() { return stopping; }
    boolean isUserStopped() { return stopped; }
    void setFrozenState(boolean frozen) { isFrozen = frozen; }
    static final List<String> commands = new CopyOnWriteArrayList<>();
    static volatile WakeResult reply = WakeResult.OK;
    static volatile CountDownLatch gate = new CountDownLatch(1);
    static final CountDownLatch entered = new CountDownLatch(1);
    WakeResult runFreezer(String command, int seconds, boolean receipt) {
        commands.add(command);
        if (receipt) {
            entered.countDown();
            try { assert gate.await(3, TimeUnit.SECONDS); }
            catch (InterruptedException e) { throw new AssertionError(e); }
        }
        return reply;
    }
    public static void main(String[] args) throws Exception {
        Probe p = new Probe();
        assert !updateTaskBudget(false, 1);
        assert !updateTaskBudget(true, 100) && taskLockDeadline.get() == 600100;
        assert !updateTaskBudget(true, 601000) && taskLockDeadline.get() == 600100;
        assert updateTaskBudget(false, 602000) && !updateTaskBudget(false, 602001);
        assert !updateTaskBudget(true, 603000) && taskLockDeadline.get() == 1203000;
        assert freezeReceipt(0, "OK: Frozen PID 55555\n") == WakeResult.OK;
        assert freezeReceipt(1, "OK: Frozen PID 55555\n") == WakeResult.FAILED;
        for (String bad : List.of("", "OK: wake", "OK: Frozen PID 1", "OK: Frozen PID 00", "OK: Frozen PID 24\nERR")) {
            assert freezeReceipt(0, bad) == WakeResult.FAILED;
        }
        assert wakeReceipt(0, "OK: wake\n") == WakeResult.OK;
        assert wakeReceipt(0, "") == WakeResult.NO_RECEIPT;
        assert wakeReceipt(1, "OK: wake") == WakeResult.FAILED;
        assert wakeReceipt(0, "OK: scheduled") == WakeResult.FAILED;
        assert wakeReceipt(1, "ERR: stopped\n") == WakeResult.STOPPED;
        assert wakeReceipt(0, "ERR: stopped") == WakeResult.FAILED;
        assert wakeReceipt(0, "prefix OK: wake") == WakeResult.FAILED;
        assert p.shouldCheckWake() && !p.shouldReportScreen();
        enabled = false; assert !p.shouldCheckWake();
        enabled = true; stopped = true; assert !p.shouldCheckWake();
        stopped = false; lastKnownWebRunning = true; assert p.shouldReportScreen();
        AtomicInteger finished = new AtomicInteger();
        p.reportScreen(false, finished::incrementAndGet);
        p.reportScreen(true, finished::incrementAndGet);
        queued.remove().run(); queued.remove().run();
        assert finished.get() == 2 && commands.equals(List.of("script screen-on"));
        p.reportScreen(false, finished::incrementAndGet);
        isFrozen = true; queued.remove().run();
        assert !p.shouldReportScreen() && commands.size() == 1 && finished.get() == 3;
        isFrozen = false; // No in-memory flag after APK reconstruction.
        CompletableFuture<WakeResult> a = new CompletableFuture<>(), b = new CompletableFuture<>();
        p.resumeIfFrozen("sheet", a::complete);
        assert entered.await(3, TimeUnit.SECONDS);
        p.resumeIfFrozen("second", b::complete);
        gate.countDown();
        assert a.get(3, TimeUnit.SECONDS) == WakeResult.OK && b.get(3, TimeUnit.SECONDS) == WakeResult.OK;
        assert commands.size() == 2 && commands.get(1).equals("script wake 'sheet'");
        assert p.shouldCheckWake() && !p.shouldCheckTouchWake();
        // Explicit re-entry bypasses the touch cache, even if the APK missed the freeze broadcast.
        CompletableFuture<WakeResult> again = new CompletableFuture<>();
        p.resumeIfFrozen("back to local", again::complete);
        assert again.get(3, TimeUnit.SECONDS) == WakeResult.OK;
        assert commands.size() == 3 && commands.get(2).equals("script wake 'back to local'");
        now = 59_999;
        assert !p.shouldCheckTouchWake();
        now = 30 * 60_000;
        assert !isFrozen && p.shouldCheckTouchWake() && p.shouldCheckWake();
        CompletableFuture<WakeResult> touch = new CompletableFuture<>();
        p.resumeIfFrozen("touch", touch::complete);
        assert touch.get(3, TimeUnit.SECONDS) == WakeResult.OK && !p.shouldCheckTouchWake();
        // The same overload as the authenticated /app/freeze/state?frozen=0 callback.
        assert !isFrozen;
        p.resumeIfFrozen("局域网代理唤醒");
        assert waking.get(3, TimeUnit.SECONDS) == WakeResult.OK;
        assert commands.size() == 5 && commands.get(4).equals("script wake '局域网代理唤醒'");
        p.reportScreen(false, finished::incrementAndGet);
        assert p.shouldCheckTouchWake();
        queued.remove().run();
        assert commands.size() == 6 && commands.get(5).equals("script screen-off");
        isFrozen = true;
        for (WakeResult failure : List.of(WakeResult.FAILED, WakeResult.NO_RECEIPT)) {
            reply = failure;
            CompletableFuture<WakeResult> c = new CompletableFuture<>();
            p.resumeIfFrozen("retry", c::complete);
            assert c.get(3, TimeUnit.SECONDS) == failure && isFrozen;
            assert !p.shouldCheckTouchWake();
            now += 5_000;
            assert p.shouldCheckTouchWake();
        }
        reply = WakeResult.STOPPED;
        CompletableFuture<WakeResult> d = new CompletableFuture<>();
        p.resumeIfFrozen("entry", d::complete);
        assert d.get(3, TimeUnit.SECONDS) == WakeResult.STOPPED && !isFrozen && !lastKnownWebRunning;
    }
''' + methods + '\n}\n'
        with TemporaryDirectory(prefix='freezer-gates-') as temp:
            probe = Path(temp) / 'Probe.java'
            probe.write_text(fixture)
            run(['javac', '--release', '17', '-d', temp, probe, MAIN / 'util/ShellQuote.java',
                 ROOT / 'tools/java-tests/JavaSyntaxTest.java'], check=True, timeout=30)
            run(['java', '-ea', '-cp', temp, 'Probe'], check=True, timeout=15)
            run(['java', '-cp', temp, 'JavaSyntaxTest', SERVICE, CONTROLLER, *SHEETS, PRESENTER],
                check=True, timeout=30)


if __name__ == '__main__':
    unittest.main(verbosity=2)
