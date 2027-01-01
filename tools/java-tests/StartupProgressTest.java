import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import com.deepseekharness.app.core.HarnessController;
import com.deepseekharness.app.core.StartupDiagnostics;
import com.deepseekharness.app.ui.contract.LaunchPresenter;
import com.deepseekharness.app.ui.contract.LaunchUiState;
import com.deepseekharness.app.util.StartupTrace;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

/** Deterministic, device-free regressions; see test-startup-progress.py for isolation boundaries. */
public final class StartupProgressTest {
    private static int assertions;
    private static int groups;
    private interface Test { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        run("effective revisions, duplicate events and same-status detail", StartupProgressTest::diagnostics);
        run("terminal elapsed and browserReady/cancel idempotence", StartupProgressTest::terminalTrace);
        run("real bindRow completed duration and interrupted fallback", StartupProgressTest::rows);
        run("immediate entry trace, stale output and queued workers", StartupProgressTest::entries);
        run("automatic entry gates and rejected memory queue", StartupProgressTest::entryFailures);
        run("reportStatus without callback, exceptions and stale generation", StartupProgressTest::status);
        run("startup snapshot generation and terminal running gates", StartupProgressTest::stateGates);
        run("100ms first-event coalescing and events after ten seconds", StartupProgressTest::refreshes);
        run("pause/resume/destroy subscription and pending callback cleanup", StartupProgressTest::lifecycle);
        run("worker-thread diagnostics and main-thread-only render", StartupProgressTest::threads);
        run("no-callback failure after diagnostics already rendered", StartupProgressTest::finalNotification);
        run("real finally transition publishes once", StartupProgressTest::finallyNotification);
        System.out.println("StartupProgressTest: " + groups + " groups, " + assertions + " assertions passed");
    }

    private static void run(String name, Test test) throws Exception {
        Handler.reset(1000L);
        try { test.run(); } catch (Throwable failure) {
            throw new AssertionError(name, failure);
        }
        groups++;
        System.out.println("PASS " + name);
    }

    private static void check(boolean condition, String message) {
        assertions++;
        if (!condition) throw new AssertionError(message);
    }

    private static void eq(long expected, long actual, String message) {
        check(expected == actual, message + " (expected " + expected + ", actual " + actual + ")");
    }

    private static void eq(Object expected, Object actual, String message) {
        check(java.util.Objects.equals(expected, actual),
                message + " (expected " + expected + ", actual " + actual + ")");
    }

    private static StartupTrace.StepItem step(StartupTrace.Snapshot snapshot, String id) {
        return step(snapshot.steps, id);
    }

    private static StartupTrace.StepItem step(List<StartupTrace.StepItem> steps, String id) {
        for (StartupTrace.StepItem item : steps) if (id.equals(item.id)) return item;
        throw new AssertionError("missing step " + id);
    }

    private static String event(String... pairs) {
        String quote = Character.toString(34);
        java.util.StringJoiner fields = new java.util.StringJoiner(",");
        for (int i = 0; i < pairs.length; i += 2) {
            fields.add(quote + pairs[i] + quote + ":" + quote + pairs[i + 1] + quote);
        }
        return "[DSHA_STARTUP] {" + fields + "}";
    }

    private static final class Recorder implements LaunchPresenter.ViewCallback {
        final List<LaunchUiState> renders = new ArrayList<>();
        public void onRender(LaunchUiState state) {
            check(Looper.myLooper() == Looper.getMainLooper(), "render must run on main thread");
            renders.add(state);
        }
        public void onAppendLog(String line) {}
        public void onShowCredentialsDialog() { throw new AssertionError("device UI forbidden"); }
        LaunchUiState last() { return renders.get(renders.size() - 1); }
    }

    private static void diagnostics() {
        StartupDiagnostics diagnostics = new StartupDiagnostics(new Activity());
        AtomicInteger changes = new AtomicInteger();
        StartupDiagnostics.ChangeListener listener = changes::incrementAndGet;
        diagnostics.addChangeListener(() -> { throw new IllegalStateException("listener isolation"); });
        diagnostics.addChangeListener(listener);
        diagnostics.addChangeListener(listener);
        diagnostics.addChangeListener(null);
        diagnostics.begin(7L);
        eq(1L, changes.get(), "begin notifies once despite duplicate registration and throwing peer");
        long revision = diagnostics.snapshot().revision;
        Handler.advance(500L);
        eq(revision, diagnostics.snapshot().revision, "elapsed-only snapshot is not a change");
        eq(500L, diagnostics.snapshot().elapsedMs, "clock advances independently");
        diagnostics.stage(7L, "检查环境与依赖");
        eq(2L, changes.get(), "new stage notifies");
        revision = diagnostics.snapshot().revision;
        diagnostics.stage(7L, "检查环境与依赖");
        eq(revision, diagnostics.snapshot().revision, "duplicate stage has no revision");
        eq(2L, changes.get(), "duplicate stage has no notification");
        diagnostics.step(7L, "runtime", "启动运行时", "running", "first");
        StartupTrace.Snapshot first = diagnostics.snapshot();
        long start = step(first, "runtime").startMs;
        int notifications = changes.get();
        Handler.advance(200L);
        diagnostics.step(7L, "runtime", "启动运行时", "running", "first");
        eq(first.revision, diagnostics.snapshot().revision, "same step payload has no revision");
        eq(notifications, changes.get(), "same step payload has no notification");
        diagnostics.step(7L, "runtime", "启动运行时", "running", "second");
        StartupTrace.Snapshot detail = diagnostics.snapshot();
        check(detail.revision > first.revision, "detail-only change advances revision");
        eq(notifications + 1L, changes.get(), "same-status detail still notifies");
        eq(start, step(detail, "runtime").startMs, "same-status detail preserves start time");
        eq("second", step(detail, "runtime").detail, "new detail is visible");
        eq(first.log, detail.log, "detail-only change does not duplicate status log");
        eq("first", step(first, "runtime").detail, "prior snapshot is immutable");
        diagnostics.step(7L, "runtime", "启动运行时", "ok", "PID: 42");
        eq("PID 42", step(diagnostics.snapshot(), "runtime").detail, "success detail is normalized");
        eq(200L, step(diagnostics.snapshot(), "runtime").durationMs, "success duration is recorded");
        diagnostics.issue(7L, "example-plugin", "activation failed");
        revision = diagnostics.snapshot().revision;
        notifications = changes.get();
        diagnostics.issue(7L, "example-plugin", "activation failed");
        eq(revision, diagnostics.snapshot().revision, "duplicate issue has no revision");
        eq(notifications, changes.get(), "duplicate issue has no notification");
        diagnostics.stage(6L, "stale stage");
        diagnostics.step(6L, "stale", "stale", "fail", "stale detail");
        diagnostics.issue(6L, "stale", "error");
        diagnostics.output(6L, event("type", "step", "id", "stale", "label", "stale", "status", "fail"));
        diagnostics.browser(6L, "stale error");
        diagnostics.browserReady(6L);
        diagnostics.cancel(6L);
        check(!diagnostics.pageEvent(6L, new JSONObject().put("type", "issue").put("fatal", true)),
                "stale fatal page event is ignored");
        eq(revision, diagnostics.snapshot().revision, "stale producers do not mutate current trace");
        eq(notifications, changes.get(), "stale producers do not notify");
        diagnostics.output(7L, event("type", "step", "id", "structured", "label", "结构化步骤",
                "status", "running", "message", "first"));
        eq("first", step(diagnostics.snapshot(), "structured").detail, "structured step reaches real diagnostics");
        eq(notifications + 1L, changes.get(), "structured output invalidates the view");
        diagnostics.removeChangeListener(listener);
        diagnostics.removeChangeListener(null);
        diagnostics.stage(7L, "after unsubscribe");
        eq(notifications + 1L, changes.get(), "removed listener is not called");
    }

    private static void terminalTrace() {
        StartupTrace trace = new StartupTrace();
        trace.begin(1L, 1000L);
        trace.stage(1L, 1100L, "检查依赖");
        trace.step(1L, 1200L, "complete", "完成项", "running", "");
        trace.step(1L, 1600L, "complete", "完成项", "ok", "done");
        trace.step(1L, 1700L, "pending", "未完成项", "running", "");
        trace.cancel(1L, 2300L);
        StartupTrace.Snapshot stopped = trace.snapshot(2300L);
        check(stopped.finished, "cancel marks terminal trace");
        eq(1300L, stopped.elapsedMs, "cancel freezes total elapsed");
        eq("ok", step(stopped, "complete").status, "cancel preserves successful step");
        eq(400L, step(stopped, "complete").durationMs, "successful duration stays fixed");
        eq("cancelled", step(stopped, "pending").status, "running step becomes interrupted");
        eq(600L, step(stopped, "pending").durationMs, "interrupted duration is frozen");
        trace.cancel(1L, 5000L);
        eq(stopped.revision, trace.snapshot(9000L).revision, "duplicate cancel is revision-idempotent");
        eq(1300L, trace.snapshot(9000L).elapsedMs, "terminal total never ticks again");
        eq(400L, step(trace.snapshot(9000L), "complete").durationMs, "completed row never ticks again");
        trace.begin(2L, 10000L);
        trace.stage(2L, 11200L, "服务已就绪，等待进入网页");
        eq(1200L, trace.snapshot(13000L).elapsedMs, "service-ready terminal stage freezes elapsed");
        trace.browserReady(2L, 14000L);
        StartupTrace.Snapshot ready = trace.snapshot(15000L);
        check(ready.browserReady && ready.finished, "browser ready is visible and terminal");
        eq(1200L, ready.elapsedMs, "browser-ready preserves earlier service-ready elapsed");
        trace.browserReady(2L, 20000L);
        eq(ready.revision, trace.snapshot(22000L).revision, "duplicate browserReady has no revision");
        trace.cancel(2L, 23000L);
        long cancelledRevision = trace.snapshot(23000L).revision;
        trace.cancel(2L, 24000L);
        eq(cancelledRevision, trace.snapshot(24000L).revision, "repeat cancel after ready is idempotent");
        trace.cancel(1L, 30000L);
        trace.browserReady(1L, 30000L);
        eq(cancelledRevision, trace.snapshot(30000L).revision, "old terminal signals are ignored");
    }

    private static StartupTrace.StepItem item(String status, long duration, List<StartupTrace.IssueItem> issues) {
        return new StartupTrace.StepItem("id", "步骤", "详情", status, 100L, duration, issues);
    }

    private static void rows() {
        StartupTrace.StepItem done = item("ok", 1234L, Collections.emptyList());
        String[] initial = StartupRowFixture.display(done, true, 5000L);
        String[] later = StartupRowFixture.display(done, true, 50000L);
        eq("1.2s", initial[0], "completed step uses its own duration");
        eq(initial[0], later[0], "completed duration ignores growing global elapsed");
        eq("ok", later[1], "completed row keeps success visual");
        StartupTrace.StepItem active = item("running", -1L, Collections.emptyList());
        eq("4.9s", StartupRowFixture.display(active, true, 5000L)[0], "running row uses live elapsed");
        eq("running", StartupRowFixture.display(active, true, 5000L)[1], "active row runs");
        String[] interrupted = StartupRowFixture.display(active, false, 5000L);
        eq("4.9s", interrupted[0], "unclosed running row uses elapsed-minus-start fallback");
        eq("stopped", interrupted[1], "non-running trace never mislabels interrupted row as successful");
        eq("0.0s", StartupRowFixture.display(item("cancelled", 0L, Collections.emptyList()), false, 5000L)[0],
                "zero duration is valid, not fallback");
        eq("0.7s", StartupRowFixture.display(item("cancelled", 700L, Collections.emptyList()), true, 5000L)[0],
                "explicit interruption duration stays fixed even if another task runs");
        List<StartupTrace.IssueItem> errors = List.of(new StartupTrace.IssueItem("plugin", "err", "failed"));
        eq("stopped", StartupRowFixture.display(item("running", -1L, errors), false, 5000L)[1],
                "interrupted visual wins over attached issue");
        eq("err", StartupRowFixture.display(item("fail", 300L, errors), false, 5000L)[1], "failed row remains error");
        eq("0.3s", StartupRowFixture.display(item("fail", 300L, errors), false, 5000L)[0], "failed row duration is fixed");
    }

    private static void entries() {
        HarnessController controller = new HarnessController(new Activity());
        controller.startupDiagnostics().begin(99L);
        controller.startupDiagnostics().step(99L, "old", "旧步骤", "fail", "old failure");
        check(controller.restartWeb(null), "restart accepted");
        long first = controller.getWebGeneration();
        eq(first, controller.startupState().trace.generation, "restart publishes fresh trace before worker");
        check(controller.startupState().isRunning(), "fresh restart snapshot is running");
        check(!controller.startupState().trace.log.contains("old failure"), "entry clears old log immediately");
        check(controller.startupState().trace.steps.stream().noneMatch(s -> "old".equals(s.id)),
                "entry clears old steps immediately");
        eq(0L, controller.asyncStarts, "no worker has executed at entry");
        eq(1L, controller.io.size(), "one memory task is queued");
        check(!controller.startWeb(null), "regular start is single-flight while restarting");
        check(controller.restartWeb(null), "forced restart supersedes queued start");
        long current = controller.getWebGeneration();
        check(current > first, "forced restart starts new generation");
        eq(current, controller.startupState().trace.generation, "new trace matches new generation immediately");
        long revision = controller.startupState().trace.revision;
        controller.startupDiagnostics().output(first, event("type", "step", "id", "old", "label", "旧步骤", "status", "fail"));
        eq(revision, controller.startupState().trace.revision, "old process output is rejected");
        controller.io.runNext();
        eq(0L, controller.webProc.stops, "superseded restart worker cannot stop new process");
        eq(0L, controller.asyncStarts, "superseded restart worker cannot start");
        controller.startupDiagnostics().step(current, "marker", "入队后事件", "ok", "keep");
        controller.io.runNext();
        eq(1L, controller.webProc.stops, "current restart worker performs only memory stop");
        eq(1L, controller.asyncStarts, "current restart worker starts once");
        eq("keep", step(controller.startupState().trace, "marker").detail, "worker preserves entry trace");
        eq("检查环境与依赖", controller.startupState().trace.stage, "worker advances existing trace");
        check(controller.lifecycle.finishStart(current), "complete current lifecycle for next entry");
        check(controller.startWeb(null), "regular start accepted once idle");
        long next = controller.getWebGeneration();
        eq(next, controller.startupState().trace.generation, "regular start also begins synchronously");
        controller.io.runNext();
        eq(2L, controller.asyncStarts, "regular queued worker runs once");
    }

    private static void entryFailures() {
        HarnessController controller = new HarnessController(new Activity());
        controller.stopSentinel = true;
        check(!controller.restartWebAutomatically(0L, null), "automatic entry respects stop sentinel");
        controller.stopSentinel = false;
        check(!controller.restartWebAutomatically(88L, null), "automatic entry rejects stale expected generation");
        Thread.currentThread().interrupt();
        try { check(!controller.restartWebAutomatically(0L, null), "interrupted automatic entry is rejected"); }
        finally { Thread.interrupted(); }
        long stopped = controller.lifecycle.beginStop();
        controller.lifecycle.finishStop(stopped);
        check(!controller.restartWebAutomatically(stopped, null), "automatic entry respects explicit user stop");
        controller.io.reject = true;
        check(!controller.startWeb(null), "rejected normal queue reports false");
        check(!controller.isStarting(), "queue rejection finishes lifecycle without callback");
        check(controller.startupState().trace.finished, "queue rejection freezes trace");
        check(!controller.startupState().isRunning(), "queue rejection cannot keep startup ticker alive");
        long generation = controller.getWebGeneration();
        check(!controller.restartWeb(null), "rejected forced restart queue reports false");
        check(controller.getWebGeneration() > generation, "rejected restart still has its own generation");
        check(!controller.isStarting() && !controller.isRestarting(), "restart rejection clears busy flags");
        check(controller.startupState().trace.finished, "restart rejection freezes new trace");
        eq(0L, controller.io.size(), "rejected memory tasks never run");
        controller.io.reject = false;
        check(controller.restartWebAutomatically(controller.getWebGeneration(), null), "automatic entry works when all gates allow");
        eq(controller.getWebGeneration(), controller.startupState().trace.generation, "automatic entry uses same-generation trace");
    }

    private static void status() {
        HarnessController controller = new HarnessController(new Activity());
        check(controller.startWeb(null), "start accepted");
        AtomicInteger changes = new AtomicInteger();
        AtomicInteger callbacks = new AtomicInteger();
        HarnessController.StatusListener listener = changes::incrementAndGet;
        controller.addStatusListener(listener);
        controller.addStatusListener(listener);
        eq(1L, controller.fixtureStatusListeners(), "status listeners are deduplicated");
        long generation = controller.getWebGeneration();
        controller.fixtureReportStatus(generation - 1L, message -> callbacks.incrementAndGet(), "stale");
        Handler.drain();
        eq(0L, callbacks.get(), "stale status callback is ignored");
        eq(0L, changes.get(), "stale status does not notify");
        controller.fixtureReportStatus(generation, null, "no callback");
        Handler.drain();
        eq(1L, changes.get(), "status invalidates even with no callback");
        controller.fixtureReportStatus(generation, message -> {
            callbacks.incrementAndGet(); throw new IllegalStateException("callback isolation");
        }, "throwing callback");
        Handler.drain();
        eq(1L, callbacks.get(), "current callback is invoked once");
        eq(2L, changes.get(), "throwing callback cannot suppress status invalidation");
        controller.removeStatusListener(listener);
        eq(0L, controller.fixtureStatusListeners(), "status listener is removable");
    }

    private static void stateGates() {
        HarnessController controller = new HarnessController(new Activity());
        StartupTrace trace = new StartupTrace();
        trace.begin(5L, 1000L);
        StartupTrace.Snapshot active = trace.snapshot(1100L);
        check(controller.fixtureState(5L, true, false, false, active).isRunning(), "same generation may run");
        check(controller.fixtureState(5L, false, true, false, active).isRunning(), "restart flag may run");
        check(!controller.fixtureState(6L, true, true, false, active).isRunning(), "new lifecycle cannot animate old trace");
        check(!controller.fixtureState(5L, false, false, false, active).isRunning(), "idle lifecycle stops row ticker");
        check(!controller.fixtureState(5L, false, false, true, active).isRunning(), "stop lifecycle does not run startup");
        trace.cancel(5L, 1200L);
        check(!controller.fixtureState(5L, true, true, false, trace.snapshot(1300L)).isRunning(),
                "terminal trace stops ticker even before busy flags clear");
    }

    private static void refreshes() {
        Activity activity = new Activity();
        HarnessController controller = new HarnessController(activity);
        check(controller.startWeb(null), "memory start accepted");
        long generation = controller.getWebGeneration();
        Recorder recorder = new Recorder();
        LaunchPresenter presenter = new LaunchPresenter(activity, recorder);
        presenter.start();
        eq(1L, recorder.renders.size(), "start renders immediate snapshot");
        eq(1L, controller.refreshes, "start performs one explicit status probe");
        eq(0L, Handler.pending(), "no startup polling timer exists");
        controller.startupDiagnostics().step(generation, "burst", "连续步骤", "running", "event-0");
        for (int i = 1; i <= 4; i++) {
            Handler.advance(20L);
            controller.startupDiagnostics().step(generation, "burst", "连续步骤", "running", "event-" + i);
            eq(1L, Handler.pending(), "burst keeps just one pending diagnostic render");
        }
        Handler.advance(19L);
        eq(1L, recorder.renders.size(), "first event waits exactly 100ms");
        Handler.advance(1L);
        eq(2L, recorder.renders.size(), "later events do not postpone the first deadline");
        eq("event-4", step(recorder.last().startupSteps, "burst").detail, "coalesced render sees latest detail");
        for (int i = 5; i <= 14; i++) {
            controller.startupDiagnostics().step(generation, "burst", "连续步骤", "running", "event-" + i);
            Handler.advance(20L);
        }
        eq(4L, recorder.renders.size(), "continuous output renders every first-event window, without starvation");
        eq("event-14", step(recorder.last().startupSteps, "burst").detail, "continuous stream remains current");
        int before = recorder.renders.size();
        Handler.advance(11000L);
        eq(before, recorder.renders.size(), "idle elapsed time does not trigger polling");
        check(SystemClock.now >= 12000L, "test has passed the old ten-second polling horizon");
        controller.startupDiagnostics().step(generation, "late", "长启动后的步骤", "ok", "late result");
        Handler.advance(99L);
        eq(before, recorder.renders.size(), "late event uses same coalescing deadline");
        Handler.advance(1L);
        eq(before + 1L, recorder.renders.size(), "event still refreshes after ten seconds");
        eq("late result", step(recorder.last().startupSteps, "late").detail, "late step is visible");
        check(recorder.last().logContent.contains("长启动后的步骤"), "late log is visible");
        eq(1L, controller.refreshes, "diagnostic invalidation never runs extra probes");
        presenter.destroy();
    }

    private static void lifecycle() {
        Activity activity = new Activity();
        HarnessController controller = new HarnessController(activity);
        check(controller.startWeb(null), "memory start accepted");
        long generation = controller.getWebGeneration();
        Recorder recorder = new Recorder();
        LaunchPresenter presenter = new LaunchPresenter(activity, recorder);
        presenter.start();
        presenter.start();
        eq(1L, recorder.renders.size(), "duplicate start is idempotent");
        eq(1L, controller.fixtureStatusListeners(), "duplicate start does not duplicate status listener");
        eq(1L, controller.refreshes, "duplicate start does not probe again");
        controller.startupDiagnostics().step(generation, "paused", "暂停测试", "running", "before stop");
        controller.fixturePublishStatus();
        check(Handler.pending() > 0L, "callbacks are queued before pause");
        presenter.stop();
        presenter.stop();
        eq(0L, controller.fixtureStatusListeners(), "pause unsubscribes status listener");
        Handler.advance(1000L);
        eq(1L, recorder.renders.size(), "queued work cannot render after pause");
        controller.startupDiagnostics().step(generation, "paused", "暂停测试", "running", "while stopped");
        eq(0L, Handler.pending(), "paused diagnostic listener is detached");
        presenter.start();
        eq(2L, recorder.renders.size(), "resume immediately catches missed changes");
        eq("while stopped", step(recorder.last().startupSteps, "paused").detail, "resume snapshot is current");
        eq(2L, controller.refreshes, "resume performs exactly one status probe");
        controller.startupDiagnostics().step(generation, "paused", "暂停测试", "ok", "after resume");
        Handler.advance(100L);
        eq(3L, recorder.renders.size(), "resume restores diagnostic subscription");
        controller.fixturePublishStatus();
        Handler.drain();
        eq(4L, recorder.renders.size(), "resume restores status subscription");
        controller.startupDiagnostics().stage(generation, "pending at destruction");
        presenter.destroy();
        int before = recorder.renders.size();
        Handler.advance(1000L);
        presenter.start();
        presenter.recalculateState();
        controller.startupDiagnostics().stage(generation, "after destruction");
        controller.fixturePublishStatus();
        Handler.advance(1000L);
        eq(before, recorder.renders.size(), "destroy prevents callbacks and future restart");
        eq(0L, controller.fixtureStatusListeners(), "destroy removes all status subscriptions");
        eq(0L, Handler.pending(), "destroy leaves no refresh callbacks");
    }

    private static void threads() throws Exception {
        Activity activity = new Activity();
        HarnessController controller = new HarnessController(activity);
        check(controller.startWeb(null), "memory start accepted");
        long generation = controller.getWebGeneration();
        Recorder recorder = new Recorder();
        LaunchPresenter presenter = new LaunchPresenter(activity, recorder);
        presenter.start();
        Thread worker = new Thread(() -> {
            controller.startupDiagnostics().step(generation, "thread", "工作线程", "running", "worker detail");
            presenter.recalculateState();
        }, "deterministic-output-fixture");
        worker.start();
        worker.join(5000L);
        check(!worker.isAlive(), "memory worker completed without blocking");
        eq(1L, recorder.renders.size(), "worker cannot render synchronously");
        Handler.drain();
        eq(2L, recorder.renders.size(), "worker recalculation is delivered on main");
        eq("worker detail", step(recorder.last().startupSteps, "thread").detail, "worker output reaches main snapshot");
        Handler.advance(100L);
        eq(3L, recorder.renders.size(), "diagnostics callback also executes on main");
        presenter.destroy();
    }

    private static void finalNotification() {
        Activity activity = new Activity();
        HarnessController controller = new HarnessController(activity);
        check(controller.startWeb(null), "no-callback memory start accepted");
        long generation = controller.getWebGeneration();
        Recorder recorder = new Recorder();
        LaunchPresenter presenter = new LaunchPresenter(activity, recorder);
        presenter.start();
        check(recorder.last().isBusy, "starting initially shows busy title");
        controller.startupDiagnostics().cancel(generation);
        Handler.advance(100L);
        check(recorder.last().isBusy, "diagnostic terminal event can render before lifecycle finish");
        check(!recorder.last().isStartupRunning, "terminal trace already stops elapsed ticker");
        int before = recorder.renders.size();
        long revision = recorder.last().logRevision;
        long elapsed = recorder.last().startupElapsedMs;
        eq(0L, Handler.pending(), "early diagnostics invalidation has already been consumed");
        controller.fixtureEnvironmentFailure(generation, null);
        check(!controller.isStarting(), "real unavailable-environment branch finishes lifecycle");
        eq(revision, controller.startupState().trace.revision, "second cancel is not a diagnostic invalidation");
        check(Handler.pending() > 0L, "reportStatus must publish final lifecycle without a callback");
        Handler.drain();
        eq(before + 1L, recorder.renders.size(), "final status produces a separate render");
        check(!recorder.last().isBusy && !recorder.last().isStartupRunning, "final render clears both busy and ticker");
        check(!recorder.last().runStateTitle.contains("启动中"), "no-callback failure cannot leave stale starting title");
        eq(elapsed, recorder.last().startupElapsedMs, "final status keeps terminal elapsed frozen");
        presenter.destroy();
    }

    private static void finallyNotification() {
        Activity activity = new Activity();
        HarnessController controller = new HarnessController(activity);
        check(controller.startWeb(null), "memory start accepted");
        long generation = controller.getWebGeneration();
        Recorder recorder = new Recorder();
        LaunchPresenter presenter = new LaunchPresenter(activity, recorder);
        presenter.start();
        Handler.advance(500L);
        controller.fixtureFinally(generation);
        Handler.drain();
        eq(2L, recorder.renders.size(), "real finally publishes a successful finishStart transition");
        check(!recorder.last().isBusy && !recorder.last().isStartupRunning, "finally notification stops stale busy state");
        StartupTrace.StepItem unclosed = recorder.last().startupSteps.get(0);
        eq("running", unclosed.status, "fixture exercises unclosed-step fallback, not an artificial cancellation");
        eq("stopped", StartupRowFixture.display(unclosed, recorder.last().isStartupRunning,
                recorder.last().startupElapsedMs)[1], "unclosed step is shown interrupted after lifecycle finishes");
        controller.fixtureFinally(generation);
        controller.fixtureFinally(generation - 1L);
        Handler.drain();
        eq(2L, recorder.renders.size(), "duplicate/stale finally cannot publish another lifecycle transition");
        presenter.destroy();
    }
}
