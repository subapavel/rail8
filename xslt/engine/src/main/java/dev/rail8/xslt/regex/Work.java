package dev.rail8.xslt.regex;

/**
 * Work counted and not yet passed to the meter. Eight units of charged work are one unit of fuel; the meter is called
 * whenever 32 768 units were counted since its last call, and, for charged work, once more by {@link #settle()} when a
 * public call returns, rounding up. Work the rule does not charge (a matcher on a linear pattern, a build, an
 * expansion) is counted on a free {@code Work} that shares the pace of the run's charged one: its calls pass the fuel
 * owed so far, or 0, so the deadline and an interrupt end every piece of work.
 */
class Work {

    /** The units of work between two calls of the meter at most. */
    static final long CHUNK = 32_768;

    /** The units counted since the meter was last called, and the charged ones not yet passed to it as fuel. */
    static final class Pace {
        long since;
        long owed;
    }

    final Meter meter;
    /** Whether this work is charged; free work is counted for the pace alone. */
    final boolean charged;
    private final Pace pace;
    /** Every unit counted, for the tests. */
    long total;

    Work(Meter meter) { this(meter, true, new Pace()); }

    /** A work that calls {@code meter} at the pace it shares with the other works counted on {@code pace}. */
    Work(Meter meter, boolean charged, Pace pace) {
        this.meter = meter;
        this.charged = charged;
        this.pace = pace;
    }

    /**
     * Counts {@code units} of work, calling the meter each time a full chunk is counted since its last call, on this
     * work or on one that shares its pace, with the whole units of fuel owed so far, 0 or more.
     */
    final void add(long units) {
        Pace p = pace;
        while (p.since + units >= CHUNK) {
            long take = CHUNK - p.since;
            units -= take;
            total += take;
            p.since = 0;
            if (charged) p.owed += take;
            long fuel = p.owed / 8;
            p.owed -= fuel * 8;
            meter.charge(fuel);
        }
        p.since += units;
        total += units;
        if (charged) p.owed += units;
    }

    /** Charges what is owed, rounded up to a unit of fuel. */
    final void settle() {
        Pace p = pace;
        if (p.owed > 0) {
            long fuel = (p.owed + 7) / 8;
            p.owed = 0;
            meter.charge(fuel);
        }
    }
}
