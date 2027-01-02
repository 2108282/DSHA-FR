package com.deepseekharness.app;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/** Dependency-free regression runner: java com.deepseekharness.app.ApprovalTouchGuardTest. */
public final class ApprovalTouchGuardTest {
    private static final class Clock implements LongSupplier {
        volatile long now;
        @Override public long getAsLong() { return now; }
        void advance(long millis) { now += millis; }
    }

    private static final AtomicInteger checks = new AtomicInteger();

    public static void main(String[] args) throws Exception {
        initialAndExactBoundaries();
        earlyPressMustBeReleasedAndPressedAgain();
        hideAndReopenInvalidateOldGestures();
        repeatedPresentationRestartsDelay();
        requestsAreIsolated();
        frozenClockDoesNotUnlock();
        hideDoesNotWaitForClockOrApproval();
        invalidTimesFailClosed();
        nullClockIsRejected();
        concurrentLifecycleRemainsLocked();
        System.out.println("ApprovalTouchGuard tests passed: " + checks.get());
    }

    private static void initialAndExactBoundaries() {
        Clock clock = new Clock();
        ApprovalTouchGuard guard = new ApprovalTouchGuard(clock);
        eq(1000L, ApprovalTouchGuard.DELAY_MS);
        eq(1000L, guard.remainingMs());
        no(guard.canApprove());
        no(guard.canApproveTouch(0L));
        clock.now = 50_000L;
        eq(1000L, guard.remainingMs());
        no(guard.canApprove());
        guard.presented();
        eq(1000L, guard.remainingMs());
        no(guard.canApprove());
        no(guard.canApproveTouch(clock.now));
        clock.advance(999L);
        eq(1L, guard.remainingMs());
        no(guard.canApprove());
        no(guard.canApproveTouch(clock.now));
        clock.advance(1L);
        eq(0L, guard.remainingMs());
        yes(guard.canApprove());
        yes(guard.canApproveTouch(clock.now));
        clock.advance(100_000L);
        eq(0L, guard.remainingMs());
        yes(guard.canApprove());
        yes(guard.canApproveTouch(clock.now));
    }

    private static void earlyPressMustBeReleasedAndPressedAgain() {
        Clock clock = new Clock();
        ApprovalTouchGuard guard = new ApprovalTouchGuard(clock);
        guard.presented();
        clock.advance(999L);
        long earlyDown = clock.now;
        no(guard.canApproveTouch(earlyDown));
        clock.advance(1L);
        yes(guard.canApprove());
        no(guard.canApproveTouch(earlyDown));
        clock.advance(10_000L);
        no(guard.canApproveTouch(earlyDown));
        yes(guard.canApproveTouch(clock.now));
        no(guard.canApproveTouch(clock.now + 1L));
    }

    private static void hideAndReopenInvalidateOldGestures() {
        Clock clock = new Clock();
        ApprovalTouchGuard guard = new ApprovalTouchGuard(clock);
        guard.presented();
        clock.advance(1000L);
        long oldDown = clock.now;
        yes(guard.canApproveTouch(oldDown));
        guard.hide();
        no(guard.canApprove());
        no(guard.canApproveTouch(oldDown));
        eq(1000L, guard.remainingMs());
        clock.advance(100_000L);
        no(guard.canApprove());
        eq(1000L, guard.remainingMs());
        guard.presented();
        no(guard.canApproveTouch(oldDown));
        clock.advance(999L);
        no(guard.canApprove());
        clock.advance(1L);
        yes(guard.canApprove());
        no(guard.canApproveTouch(oldDown));
        yes(guard.canApproveTouch(clock.now));
    }

    private static void repeatedPresentationRestartsDelay() {
        Clock clock = new Clock();
        ApprovalTouchGuard guard = new ApprovalTouchGuard(clock);
        guard.presented();
        clock.advance(999L);
        guard.presented();
        eq(1000L, guard.remainingMs());
        clock.advance(1L);
        eq(999L, guard.remainingMs());
        no(guard.canApprove());
        clock.advance(999L);
        yes(guard.canApprove());
        long previousDown = clock.now;
        guard.presented();
        eq(1000L, guard.remainingMs());
        no(guard.canApprove());
        clock.advance(1000L);
        yes(guard.canApprove());
        no(guard.canApproveTouch(previousDown));
        yes(guard.canApproveTouch(clock.now));
    }

    private static void requestsAreIsolated() {
        Clock clock = new Clock();
        ApprovalTouchGuard first = new ApprovalTouchGuard(clock);
        ApprovalTouchGuard second = new ApprovalTouchGuard(clock);
        first.presented();
        clock.advance(999L);
        second.presented();
        clock.advance(1L);
        yes(first.canApprove());
        no(second.canApprove());
        eq(999L, second.remainingMs());
        first.hide();
        clock.advance(999L);
        no(first.canApprove());
        yes(second.canApproveTouch(clock.now));
        first.presented();
        no(first.canApprove());
        yes(second.canApprove());
    }

    private static void frozenClockDoesNotUnlock() {
        Clock clock = new Clock();
        ApprovalTouchGuard guard = new ApprovalTouchGuard(clock);
        guard.presented();
        for (int i = 0; i < 25; i++) {
            eq(1000L, guard.remainingMs());
            no(guard.canApprove());
            no(guard.canApproveTouch(clock.now));
        }
    }

    private static void hideDoesNotWaitForClockOrApproval() {
        AtomicInteger reads = new AtomicInteger();
        ApprovalTouchGuard guard = new ApprovalTouchGuard(() -> {
            if (reads.incrementAndGet() > 1) throw new AssertionError("unexpected clock read");
            return 0L;
        });
        guard.presented();
        // A rejection handler can hide immediately without consulting an approval predicate.
        guard.hide();
        guard.hide();
        eq(1L, reads.get());
        eq(1000L, guard.remainingMs());
        no(guard.canApprove());
        no(guard.canApproveTouch(Long.MAX_VALUE));
        eq(1L, reads.get());
    }

    private static void invalidTimesFailClosed() {
        Clock clock = new Clock();
        clock.now = 2000L;
        ApprovalTouchGuard guard = new ApprovalTouchGuard(clock);
        guard.presented();
        clock.now = 1999L;
        eq(1000L, guard.remainingMs());
        no(guard.canApprove());
        no(guard.canApproveTouch(3000L));
        clock.now = 3000L;
        no(guard.canApproveTouch(-1L));
        no(guard.canApproveTouch(1999L));
        no(guard.canApproveTouch(2999L));
        yes(guard.canApproveTouch(3000L));
        clock.now = Long.MAX_VALUE - 500L;
        guard.presented();
        clock.now = Long.MAX_VALUE;
        eq(500L, guard.remainingMs());
        no(guard.canApprove());
        no(guard.canApproveTouch(Long.MAX_VALUE));
    }

    private static void nullClockIsRejected() {
        try {
            new ApprovalTouchGuard(null);
            throw new AssertionError("null clock accepted");
        } catch (IllegalArgumentException expected) {
            checks.incrementAndGet();
        }
    }

    private static void concurrentLifecycleRemainsLocked() throws Exception {
        Clock clock = new Clock();
        ApprovalTouchGuard guard = new ApprovalTouchGuard(clock);
        int workers = 8;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(workers);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        for (int i = 0; i < workers; i++) {
            new Thread(() -> {
                try {
                    start.await();
                    for (int n = 0; n < 250; n++) {
                        guard.presented();
                        eq(1000L, guard.remainingMs());
                        no(guard.canApprove());
                        no(guard.canApproveTouch(clock.now));
                        guard.hide();
                    }
                } catch (Throwable t) { failure.compareAndSet(null, t); }
                finally { done.countDown(); }
            }).start();
        }
        start.countDown();
        yes(done.await(10, TimeUnit.SECONDS));
        if (failure.get() != null) throw new AssertionError("concurrent guard failure", failure.get());
        guard.hide();
        no(guard.canApprove());
    }

    private static void yes(boolean value) {
        checks.incrementAndGet();
        if (!value) throw new AssertionError("expected true");
    }

    private static void no(boolean value) {
        checks.incrementAndGet();
        if (value) throw new AssertionError("expected false");
    }

    private static void eq(long expected, long actual) {
        checks.incrementAndGet();
        if (expected != actual) throw new AssertionError("expected " + expected + ", got " + actual);
    }
}
