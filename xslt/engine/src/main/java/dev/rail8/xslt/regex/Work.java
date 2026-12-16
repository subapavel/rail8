package dev.rail8.xslt.regex;

/**
 * Work counted and not yet passed to the meter. Eight units of charged work are one unit of fuel; the meter is called
 * whenever 32 768 units are uncounted to it, and, for charged work, once more by {@link #settle()} when a public call
 * returns, rounding up. Work the rule does not charge (a matcher on a linear pattern, a build, an expansion) is counted
 * on a free {@code Work}, which calls the meter with 0 at the same pace, so the deadline and an interrupt end it.
 */
class Work {

    /** The units of work between two calls of the meter at most. */
    static final long CHUNK = 32_768;

    final Meter meter;
    /** Whether this work is charged; free work calls the meter with 0 only. */
    final boolean charged;
    long uncharged;
    /** Every unit counted, for the tests. */
    long total;

    Work(Meter meter) { this(meter, true); }

    Work(Meter meter, boolean charged) {
        this.meter = meter;
        this.charged = charged;
    }

    /** Counts {@code units} of work, calling the meter each time a full chunk is reached. */
    final void add(long units) {
        while (uncharged + units >= CHUNK) {
            long take = CHUNK - uncharged;
            units -= take;
            total += take;
            uncharged = 0;
            meter.charge(charged ? CHUNK / 8 : 0);
        }
        uncharged += units;
        total += units;
    }

    /** Charges what is left, rounded up to a unit of fuel; free work carries its count to the next call. */
    final void settle() {
        if (charged && uncharged > 0) {
            long fuel = (uncharged + 7) / 8;
            uncharged = 0;
            meter.charge(fuel);
        }
    }
}
