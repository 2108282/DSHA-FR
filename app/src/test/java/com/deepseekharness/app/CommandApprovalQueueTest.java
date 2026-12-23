package com.deepseekharness.app;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.deepseekharness.app.CommandApprovalQueue.Request;
import com.deepseekharness.app.CommandApprovalQueue.Snapshot;
import com.deepseekharness.app.CommandApprovalQueue.State;
import com.deepseekharness.app.CommandApprovalQueue.Decision;

/** Dependency-free regression runner: java CommandApprovalQueueTest. */
public final class CommandApprovalQueueTest {
    private static final class Clock implements java.util.function.LongSupplier {
        long now;
        @Override public long getAsLong() { return now; }
        void advance(long millis) { now += millis; }
    }

    private static class TestPolicy implements CommandApprovalQueue.Policy {
        boolean requiresConfirmation = true;
        boolean blocked;
        boolean grantThrows;
        final AtomicInteger globalGrants = new AtomicInteger();
        @Override public boolean isBlocked(String command) { return blocked || command.contains("HARD_BLOCK"); }
        @Override public boolean needsConfirmation(CommandApprovalQueue.Request request) { return requiresConfirmation; }
        @Override public void grantGlobal() {
            if (grantThrows) throw new IllegalStateException("denied");
            globalGrants.incrementAndGet();
            requiresConfirmation = false;
        }
    }

    private static final String A = "request-000000000000000000000001";
    private static final String B = "request-000000000000000000000002";
    private static final String C = "request-000000000000000000000003";
    private static final AtomicInteger checks = new AtomicInteger();

    public static void main(String[] args) throws Exception {
        fifoAndStableActive();
        concurrentSubmitAndSingleGlobalDecision();
        ownerAndIdempotency();
        capacitiesAndValidation();
        independentTimeouts();
        cancellationAndShutdown();
        conversationGrantTreeAndIsolation();
        forceAndHardBlock();
        globalGrantReevaluatesQueue();
        unknownSourceCannotGrant();
        terminalDoesNotResurrect();
        maintenanceAndCancellationBoundaries();
        policyFailuresAreIsolated();
        System.out.println("CommandApprovalQueue tests passed: " + checks.get());
    }

    private static void fifoAndStableActive() {
        Fixture f = new Fixture();
        eq(State.QUEUED, f.q.submit(req(A, "one", "rootA", "rootA", false)).state);
        eq(State.QUEUED, f.q.submit(req(B, "two", "rootA", "childB", false)).state);
        eq(A, f.q.next().id);
        eq(A, f.q.next().id);
        eq(0, f.q.peekActive().queuePosition);
        eq(State.ALLOWED, f.q.decide(A, Decision.ALLOW_ONCE).state);
        eq(B, f.q.next().id);
        eq(State.ALLOWED, f.q.decide(B, Decision.ALLOW_ONCE).state);
    }

    private static void concurrentSubmitAndSingleGlobalDecision() throws Exception {
        Fixture f = new Fixture();
        int n = 12;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(n);
        AtomicReference<Throwable> threadFailure = new AtomicReference<>();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Thread t = new Thread(() -> {
                try { start.await(); eq(State.QUEUED, f.q.submit(req(A, "same", "rootA", "rootA", false)).state); }
                catch (Throwable e) { threadFailure.compareAndSet(null, e); }
                finally { done.countDown(); }
            });
            threads.add(t);
            t.start();
        }
        start.countDown();
        done.await();
        isNull(threadFailure.get());
        eq(1, f.q.status(A, "rootA", "rootA").queuePosition);
        f.q.next();
        CountDownLatch decideStart = new CountDownLatch(1);
        CountDownLatch decideDone = new CountDownLatch(n);
        for (int i = 0; i < n; i++) {
            Thread t = new Thread(() -> {
                try { decideStart.await(); f.q.decide(A, Decision.ALLOW_GLOBAL); }
                catch (Throwable e) { threadFailure.compareAndSet(null, e); }
                finally { decideDone.countDown(); }
            });
            t.start();
        }
        decideStart.countDown();
        decideDone.await();
        isNull(threadFailure.get());
        eq(1, f.policy.globalGrants.get());
        eq(State.ALLOWED, f.q.status(A, "rootA", "rootA").state);
    }

    private static void ownerAndIdempotency() {
        Fixture f = new Fixture();
        Request original = req(A, "echo ok", "rootA", "childA", false);
        eq(State.QUEUED, f.q.submit(original).state);
        eq(State.QUEUED, f.q.submit(req(A, "echo ok", "rootA", "childA", false)).state);
        eq(State.CONFLICT, f.q.submit(req(A, "different", "rootA", "childA", false)).state);
        eq(State.CONFLICT, f.q.submit(req(A, "echo ok", "rootB", "childA", false)).state);
        eq(State.CONFLICT, f.q.submit(req(A, "echo ok", "rootA", "childB", false)).state);
        eq(State.CONFLICT, f.q.submit(req(A, "echo ok", "rootA", "childA", true)).state);
        eq(State.CONFLICT, f.q.submit(new Request(A, "echo ok", original.source, false, true)).state);
        Snapshot forbidden = f.q.status(A, "rootB", "childA");
        eq(State.FORBIDDEN, forbidden.state);
        isNull(forbidden.request);
        forbidden = f.q.cancel(A, "rootA", "rootB");
        eq(State.FORBIDDEN, forbidden.state);
        isNull(forbidden.request);
        eq(State.CANCELLED, f.q.cancel(A, "rootA", "childA").state);
    }

    private static void capacitiesAndValidation() {
        Clock clock = new Clock();
        TestPolicy policy = new TestPolicy();
        CommandApprovalQueue q = new CommandApprovalQueue(clock, policy, 1, 1000, 1000, 1000, 2);
        eq(State.QUEUED, q.submit(req(A, "one", "rootA", "rootA", false)).state);
        eq(State.QUEUE_FULL, q.submit(req(B, "two", "rootA", "rootA", false)).state);
        eq(State.INVALID_REQUEST, q.submit(req("bad", "x", "rootA", "rootA", false)).state);
        eq(State.INVALID_REQUEST, q.submit(req(C, " ", "rootA", "rootA", false)).state);
        eq(State.INVALID_REQUEST, q.submit(req(C, "x".repeat(65537), "rootA", "rootA", false)).state);
        eq(State.INVALID_REQUEST, q.submit(req(C, "汉".repeat(22000), "rootA", "rootA", false)).state);
        eq(State.INVALID_REQUEST, q.submit(req(C, "x", "a".repeat(201), "s", false)).state);
        eq(State.INVALID_REQUEST, q.submit(req(C, "x", "bad\nroot", "s", false)).state);
        q.next(); q.decide(A, Decision.ALLOW_ONCE);
        eq(State.QUEUED, q.submit(req(B, "two", "rootA", "rootA", false)).state);
        // Two retained records occupy result capacity; no valid terminal is evicted.
        eq(State.QUEUE_FULL, q.submit(req(C, "three", "rootA", "rootA", false)).state);
        eq(State.ALLOWED, q.submit(req(A, "one", "rootA", "rootA", false)).state);
    }

    private static void independentTimeouts() {
        Fixture f = new Fixture(100, 50, 80, 10, 10);
        f.q.submit(req(A, "one", "rootA", "rootA", false));
        f.clock.advance(90);
        eq(State.QUEUED, f.q.status(A, "rootA", "rootA").state);
        f.q.next();
        f.clock.advance(49);
        f.q.tick();
        eq(State.SHOWING, f.q.status(A, "rootA", "rootA").state);
        f.clock.advance(1);
        f.q.tick();
        eq(State.CONFIRM_TIMEOUT, f.q.status(A, "rootA", "rootA").state);

        Fixture qTimeout = new Fixture(100, 50, 80, 10, 10);
        qTimeout.q.submit(req(A, "one", "rootA", "rootA", false));
        qTimeout.clock.advance(100);
        qTimeout.q.tick();
        eq(State.QUEUE_TIMEOUT, qTimeout.q.status(A, "rootA", "rootA").state);

        Clock defaultClock = new Clock();
        CommandApprovalQueue defaultQueue = new CommandApprovalQueue(defaultClock, new TestPolicy());
        eq(State.QUEUED, defaultQueue.submit(req(A, "default timeout", "rootA", "rootA", false)).state);
        eq(A, defaultQueue.next().id);
        defaultClock.advance(299_999L);
        defaultQueue.tick();
        eq(State.SHOWING, defaultQueue.status(A, "rootA", "rootA").state);
        defaultClock.advance(1L);
        defaultQueue.tick();
        eq(State.CONFIRM_TIMEOUT, defaultQueue.status(A, "rootA", "rootA").state);
    }

    private static void cancellationAndShutdown() {
        Fixture f = new Fixture();
        f.q.submit(req(A, "one", "rootA", "rootA", false));
        f.q.submit(req(B, "two", "rootB", "rootB", false));
        f.q.cancelOwner("rootA", "");
        eq(State.CANCELLED, f.q.status(A, "rootA", "rootA").state);
        eq(State.QUEUED, f.q.status(B, "rootB", "rootB").state);
        f.q.shutdown();
        eq(State.STOPPED, f.q.status(B, "rootB", "rootB").state);
        eq(State.STOPPED, f.q.submit(req(C, "three", "rootA", "rootA", false)).state);
        isNull(f.q.next());
        yes(!f.q.isConversationGranted("rootA"));

        Fixture grants = new Fixture();
        grants.q.submit(req(A, "one", "rootA", "rootA", false));
        grants.q.next(); grants.q.decide(A, Decision.ALLOW_CONVERSATION);
        grants.q.cancelAll();
        yes(grants.q.isConversationGranted("rootA"));
    }

    private static void conversationGrantTreeAndIsolation() {
        Fixture f = new Fixture();
        f.q.submit(req(A, "one", "rootA", "rootA", false));
        f.q.next();
        eq(State.ALLOWED, f.q.decide(A, Decision.ALLOW_CONVERSATION).state);
        yes(f.q.isConversationGranted("rootA"));
        eq(State.ALLOWED, f.q.submit(req(B, "child", "rootA", "childA", false)).state);
        eq(State.ALLOWED, f.q.submit(req(C, "nested", "rootA", "nestedA", false)).state);
        String d = "request-000000000000000000000004";
        eq(State.QUEUED, f.q.submit(req(d, "other", "rootB", "rootB", false)).state);
        yes(!f.q.isConversationGranted("rootB"));
    }

    private static void forceAndHardBlock() {
        Fixture f = new Fixture();
        f.q.submit(req(A, "normal", "rootA", "rootA", false));
        f.q.next(); f.q.decide(A, Decision.ALLOW_CONVERSATION);
        eq(State.QUEUED, f.q.submit(req(B, "forced", "rootA", "child", true)).state);
        eq(B, f.q.next().id);
        eq(State.ALLOWED, f.q.decide(B, Decision.ALLOW_ONCE).state);
        String c = "request-000000000000000000000003";
        eq(State.POLICY_BLOCKED, f.q.submit(req(c, "HARD_BLOCK", "rootA", "rootA", false)).state);
        String d = "request-000000000000000000000004";
        f.q.submit(req(d, "becomes blocked", "rootB", "rootB", false));
        f.policy.blocked = true;
        f.q.next();
        eq(State.POLICY_BLOCKED, f.q.status(d, "rootB", "rootB").state);
    }

    private static void globalGrantReevaluatesQueue() {
        Fixture f = new Fixture();
        f.q.submit(req(A, "first", "rootA", "rootA", false));
        f.q.submit(req(B, "second", "rootB", "rootB", false));
        f.q.next();
        eq(State.ALLOWED, f.q.decide(A, Decision.ALLOW_GLOBAL).state);
        f.q.tick();
        eq(State.ALLOWED, f.q.status(B, "rootB", "rootB").state);
        eq(1, f.policy.globalGrants.get());

        Fixture broken = new Fixture();
        broken.policy.grantThrows = true;
        broken.q.submit(req(A, "first", "rootA", "rootA", false));
        broken.q.next();
        eq(State.FAILED, broken.q.decide(A, Decision.ALLOW_GLOBAL).state);
        eq(0, broken.policy.globalGrants.get());

        Fixture forced = new Fixture();
        forced.policy.requiresConfirmation = false;
        eq(State.QUEUED, forced.q.submit(req(A, "forced", "rootA", "rootA", true)).state);
        forced.q.tick();
        isNull(forced.q.peekActive());
        eq(State.QUEUED, forced.q.status(A, "rootA", "rootA").state);
    }

    private static void unknownSourceCannotGrant() {
        Fixture f = new Fixture();
        eq(State.QUEUED, f.q.submit(new Request(A, "unknown", CommandApprovalSource.UNKNOWN, false, false)).state);
        f.q.next();
        eq(State.INVALID_REQUEST, f.q.decide(A, Decision.ALLOW_CONVERSATION).state);
        eq(State.SHOWING, f.q.status(A, "", "").state);
        yes(!f.q.isConversationGranted("rootA"));
        f.q.decide(A, Decision.DENY);
        eq(State.QUEUED, f.q.submit(req(B, "invalid grant IDs", "root.with.dot", "session", false)).state);
        f.q.next();
        eq(State.INVALID_REQUEST, f.q.decide(B, Decision.ALLOW_CONVERSATION).state);
        eq(State.SHOWING, f.q.status(B, "root.with.dot", "session").state);
    }

    private static void terminalDoesNotResurrect() {
        Fixture f = new Fixture(100, 100, 20, 10, 20);
        f.q.submit(req(A, "one", "rootA", "rootA", false));
        f.q.next(); f.q.decide(A, Decision.DENY);
        eq(State.CONFLICT, f.q.submit(req(A, "changed", "rootA", "rootA", false)).state);
        eq(State.DENIED, f.q.submit(req(A, "one", "rootA", "rootA", false)).state);
        f.clock.advance(20);
        eq(State.QUEUED, f.q.submit(req(A, "one", "rootA", "rootA", false)).state);
    }

    private static void maintenanceAndCancellationBoundaries() {
        Fixture status = new Fixture();
        status.q.submit(req(A, "queued", "rootA", "child", false));
        status.clock.advance(100);
        eq(State.QUEUE_TIMEOUT, status.q.status(A, "rootA", "child").state);
        eq(State.QUEUE_TIMEOUT, status.q.submit(req(A, "queued", "rootA", "child", false)).state);

        Fixture display = new Fixture();
        display.q.submit(req(A, "shown", "rootA", "child", false));
        display.q.submit(req(B, "next", "rootA", "other", false));
        display.q.next();
        display.clock.advance(50);
        isNull(display.q.peekActive());
        eq(State.CONFIRM_TIMEOUT, display.q.status(A, "rootA", "child").state);
        eq(State.QUEUED, display.q.status(B, "rootA", "other").state);
        eq(State.CONFIRM_TIMEOUT, display.q.decide(A, Decision.ALLOW_GLOBAL).state);
        eq(0, display.policy.globalGrants.get());
        eq(B, display.q.next().id);
        eq(State.CONFIRM_TIMEOUT, display.q.decide(A, Decision.ALLOW_ONCE).state);
        eq(State.SHOWING, display.q.status(B, "rootA", "other").state);

        Fixture owner = new Fixture();
        owner.q.submit(req(A, "one", "rootA", "shared", false));
        owner.q.submit(req(B, "two", "rootB", "shared", false));
        owner.q.cancelOwner("", "");
        owner.q.cancelOwner("rootC", "shared");
        eq(State.QUEUED, owner.q.status(A, "rootA", "shared").state);
        owner.q.cancelOwner("rootA", "shared");
        eq(State.CANCELLED, owner.q.status(A, "rootA", "shared").state);
        eq(State.QUEUED, owner.q.status(B, "rootB", "shared").state);
        owner.q.cancelOwner("rootB", "bad\nowner");
        eq(State.QUEUED, owner.q.status(B, "rootB", "shared").state);

        Clock clock = new Clock();
        TestPolicy policy = new TestPolicy() {
            @Override public boolean needsConfirmation(Request r) { return !r.command.equals("safe"); }
        };
        CommandApprovalQueue q = new CommandApprovalQueue(clock, policy, 1, 100, 50, 80, 3);
        q.submit(req(A, "pending", "rootA", "rootA", false));
        eq(State.ALLOWED, q.submit(req(B, "safe", "rootB", "rootB", false)).state);
        eq(State.QUEUE_FULL, q.submit(req(C, "another pending", "rootB", "rootB", false)).state);
        isNull(q.peekActive());
    }

    private static void policyFailuresAreIsolated() {
        Clock clock = new Clock();
        TestPolicy policy = new TestPolicy() {
            @Override public boolean isBlocked(String command) {
                if (command.equals("broken")) throw new IllegalStateException("policy failure");
                return super.isBlocked(command);
            }
        };
        CommandApprovalQueue q = new CommandApprovalQueue(clock, policy);
        eq(State.FAILED, q.submit(req(A, "broken", "rootA", "rootA", false)).state);
        eq(State.QUEUED, q.submit(req(B, "healthy", "rootB", "rootB", false)).state);
        eq(B, q.next().id);
        policy.blocked = true;
        eq(State.POLICY_BLOCKED, q.decide(B, Decision.ALLOW_GLOBAL).state);
        eq(0, policy.globalGrants.get());
    }

    private static Request req(String id, String command, String root, String session, boolean force) {
        return new Request(id, command, new CommandApprovalSource(root, session, "title", "agent"), force, false);
    }

    private static void eq(Object expected, Object actual) {
        checks.incrementAndGet();
        if (expected == null ? actual != null : !expected.equals(actual))
            throw new AssertionError("expected <" + expected + "> but was <" + actual + ">");
    }
    private static void yes(boolean value) { checks.incrementAndGet(); if (!value) throw new AssertionError("expected true"); }
    private static void isNull(Object value) { checks.incrementAndGet(); if (value != null) throw new AssertionError("expected null but was " + value); }

    private static final class Fixture {
        final Clock clock = new Clock();
        final TestPolicy policy = new TestPolicy();
        final CommandApprovalQueue q;
        Fixture() { this(100, 50, 80, 100, 100); }
        Fixture(long queueWait, long display, long retention, int pending, int results) {
            q = new CommandApprovalQueue(clock, policy, pending, queueWait, display, retention, results);
        }
    }

}
