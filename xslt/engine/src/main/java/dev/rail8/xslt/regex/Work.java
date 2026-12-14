package dev.rail8.xslt.regex;

/**
 * Work done and not yet charged. Eight units of work are one unit of fuel; the meter is called whenever 32 768 units are
 * uncharged, and once more by {@link #settle()} when a public call returns, rounding up.
 */
class Work {

    /** The units of work between two charges at most. */
    static final long CHUNK = 32_768;

    final Meter meter;
    long uncharged;
    /** Every unit counted, for the tests. */
    long total;

    Work(Meter meter) { this.meter = meter; }

    /** Counts {@code units} of work, charging the meter each time a full chunk is reached. */
    final void add(long units) {
        while (uncharged + units >= CHUNK) {
            long take = CHUNK - uncharged;
            units -= take;
            total += take;
            uncharged = 0;
            meter.charge(CHUNK / 8);
        }
        uncharged += units;
        total += units;
    }

    /** Charges what is left, rounded up to a unit of fuel. */
    final void settle() {
        if (uncharged > 0) {
            long fuel = (uncharged + 7) / 8;
            uncharged = 0;
            meter.charge(fuel);
        }
    }
}
