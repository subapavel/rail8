package dev.rail8.xslt.regex;

/** What one compile counts: its work, charged to the caller's meter, and the bytes its sets and program take. */
final class Ctx {

    final Work work;
    final RegexLimits limits;

    Ctx(Meter meter, RegexLimits limits) {
        this.work = new Work(meter);
        this.limits = limits;
    }

    /** Counts {@code units} of work. */
    void work(long units) { work.add(units); }

    /** Ends the compile with LIMIT when a set of {@code ints} ints passes the program's bound. */
    void sized(long ints) throws RegexError {
        if (ints * 4 > limits.programBytes()) {
            throw new RegexError(RegexError.Kind.LIMIT, "the pattern's program passes programBytes", -1);
        }
    }
}
