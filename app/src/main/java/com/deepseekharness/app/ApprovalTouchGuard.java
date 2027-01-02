package com.deepseekharness.app;

import java.util.function.LongSupplier;

/**
 * Per-request approval delay using the same monotonic uptime clock as touch down events.
 * Rejection must bypass this guard; callers may hide a request immediately at any time.
 */
public final class ApprovalTouchGuard {
    public static final long DELAY_MS = 1000L;

    private final LongSupplier clock;
    private boolean showing;
    private long presentedAt;

    public ApprovalTouchGuard(LongSupplier clock) {
        if (clock == null) throw new IllegalArgumentException("clock is required");
        this.clock = clock;
    }

    /** Starts a fresh delay, including when the same request is presented again. */
    public synchronized void presented() {
        presentedAt = clock.getAsLong();
        showing = true;
    }

    /** Invalidates this presentation immediately, without reading or waiting for the clock. */
    public synchronized void hide() {
        showing = false;
    }

    /** Returns DELAY_MS while hidden, otherwise a value in [0, DELAY_MS]. */
    public synchronized long remainingMs() {
        return showing ? remainingMsAt(clock.getAsLong()) : DELAY_MS;
    }

    public synchronized boolean canApprove() {
        return showing && remainingMsAt(clock.getAsLong()) == 0L;
    }

    /**
     * Requires a new down event at or after this presentation's unlock point.
     * An early press held across that point, an old presentation's gesture, and
     * a down timestamp in the future cannot approve. Use the injected clock's time base.
     */
    public synchronized boolean canApproveTouch(long downUptime) {
        if (!showing) return false;
        long now = clock.getAsLong();
        return remainingMsAt(now) == 0L && downUptime <= now
                && remainingMsAt(downUptime) == 0L;
    }

    private long remainingMsAt(long uptime) {
        if (uptime < presentedAt) return DELAY_MS;
        long elapsed = uptime - presentedAt;
        // Fail closed if an invalid clock range would overflow the elapsed duration.
        if (elapsed < 0L) return DELAY_MS;
        return elapsed >= DELAY_MS ? 0L : DELAY_MS - elapsed;
    }
}
