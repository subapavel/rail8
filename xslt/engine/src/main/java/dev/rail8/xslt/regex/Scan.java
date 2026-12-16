package dev.rail8.xslt.regex;

/**
 * One walk over one subject, as {@code xsl:analyze-string} walks: each match is the first in priority order at the
 * leftmost position not before the walk's position; after a match that ends later than it starts the walk goes on at its
 * end, after a zero-length one at the next code point, and a zero-length match at the end is the last. Not thread-safe;
 * allocated per {@code scan()} call with its group array, and nothing per match.
 */
public final class Scan {

    private final Regex regex;
    private final RegexRun run;
    private final byte[] bytes;
    private final String text;
    private final int base;
    private final int limit;
    private final boolean ascii;
    final boolean groups;
    /** The work charged to the scan and the walk's finished calls, from which the VM's allowance for the walk grows. */
    long charged;
    /** The VM's count over the walk. */
    long vmUsed;
    /** Whether the VM passed its allowance, so the rest of the scan runs on another matcher. */
    boolean vmOff;
    /** Whether the walk has searched the literal every match contains. */
    boolean literalSought;
    /** The walk's position, absolute. */
    int pos;
    private boolean done;
    private int start = -1;
    private int end = -1;
    private final int[] offsets;

    Scan(Regex regex, RegexRun run, byte[] bytes, String text, int base, int limit, boolean ascii, boolean groups,
         long charged) {
        this.regex = regex;
        this.run = run;
        this.bytes = bytes;
        this.text = text;
        this.base = base;
        this.limit = limit;
        this.ascii = ascii;
        this.groups = groups;
        this.charged = charged;
        this.pos = base;
        this.offsets = new int[groups ? 2 * regex.groupCount : 0];
    }

    /** Moves to the next match; false when there is none. */
    public boolean next() {
        if (done) {
            regex.ended(run);
            return false;
        }
        if (text != null) run.subject(text);
        else run.subject(bytes, base, limit - base, ascii);
        long before = run.work.total;
        try {
            return regex.next(this, run);
        } finally {
            charged += run.work.total - before;
            run.work.settle();
        }
    }

    /** Takes the match from {@code s} to {@code e} with its groups in {@code caps}, or no match when {@code e} is negative. */
    boolean found(int s, int e, int[] caps) {
        if (e < 0) {
            done = true;
            start = -1;
            end = -1;
            return false;
        }
        start = s - base;
        end = e - base;
        for (int i = 0; i < offsets.length; i++) {
            int v = caps[i + 2];
            offsets[i] = v < 0 ? -1 : v - base;
        }
        if (e > s) {
            pos = e;
        } else if (s < limit) {
            run.cp(s);
            pos = s + run.n;
        } else {
            done = true;
        }
        return true;
    }

    /** The start of the current match. */
    public int start() { return start; }

    /** The end of the current match. */
    public int end() { return end; }

    /** The start of group {@code group} in the current match, 1 to groupCount(); -1 when the group took no part. */
    public int start(int group) { return group == 0 ? start : offsets[2 * group - 2]; }

    /** The end of group {@code group} in the current match; -1 when the group took no part. */
    public int end(int group) { return group == 0 ? end : offsets[2 * group - 1]; }
}
