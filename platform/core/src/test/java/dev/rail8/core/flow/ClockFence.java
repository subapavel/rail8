package dev.rail8.core.flow;

import dev.rail8.core.node.Fence;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * P2-15b: a node fence on the fake clock, as {@code NodeLease} reads it — {@code openNanos()} is what is left until
 * {@link #until} ({@code renewTo} moves it, as a renewed lease does), 0 once {@link #supersede}d — without a membership, so a
 * case sets the fence's end to the instant it needs.
 */
final class ClockFence implements Fence {

    private final Clock clock;
    private volatile Instant until;
    private volatile boolean superseded;
    private volatile boolean closeAfterRead;

    ClockFence(Clock clock, Instant until) {
        this.clock = clock;
        this.until = until;
    }

    void renewTo(Instant next) { until = next; }

    void supersede() { superseded = true; }

    /** The fence's next read that finds it open closes it right after: that read answers open, the next ones closed. */
    void closeAfterNextOpenRead() { closeAfterRead = true; }

    @Override public boolean getAsBoolean() {
        boolean open = openNanos() > 0;
        if (open && closeAfterRead) {
            closeAfterRead = false;
            until = clock.instant();
        }
        return open;
    }

    @Override public long openNanos() {
        return superseded ? 0 : Duration.between(clock.instant(), until).toNanos();
    }
}
