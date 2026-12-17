package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.SplittableRandom;
import java.util.function.IntConsumer;

/** Caches for the tests: under a process key drawn from a seed, with bounds of their own, and the checks of a cut. */
final class Caches {

    private Caches() {}

    /** What a hook throws to cut a write or a build short at one of its points. */
    static final class Cut extends RuntimeException {
        private static final long serialVersionUID = 1L;

        final int point;

        Cut(int point) {
            super("cut at " + point, null, false, false);
            this.point = point;
        }
    }

    /** A process key drawn from {@code seed}. */
    static int[] key(long seed) {
        SplittableRandom rnd = new SplittableRandom(seed);
        int[] k = new int[Regexes.KEY_WORDS];
        for (int i = 0; i < k.length; i++) k[i] = rnd.nextInt();
        return k;
    }

    /** An odd multiplier drawn from {@code seed}. */
    static long mult(long seed) {
        return new SplittableRandom(seed ^ 0x9e3779b97f4a7c15L).nextLong() | 1;
    }

    static RegexLimits limits(int entries, long bytes) {
        RegexLimits d = RegexLimits.defaults();
        return new RegexLimits(d.patternBytes(), d.nesting(), d.programBytes(), d.dfaStates(), d.dfaBuildWork(),
                d.backtrackSteps(), d.stackBytes(), entries, bytes, d.literalDfaBytes());
    }

    /** A cache under a key drawn from seed 1, its hashes masked by {@code mask}, calling {@code hook}. */
    static Regexes make(RegexLimits limits, long mask, IntConsumer hook) {
        return new Regexes(limits, key(1), mult(1), mask, hook);
    }

    /**
     * The checks straight after a cut: no monitor is held, a lookup of each of {@code keys} returns a pattern of that
     * key or none, and everything the index reaches is on the list.
     */
    static void straightAfter(Regexes regexes, List<String> keys) {
        assertThat(Thread.holdsLock(regexes)).as("a monitor is held").isFalse();
        for (String k : keys) {
            Regex r = regexes.lookup(k, "", Dialect.XPATH);
            if (r != null) assertThat(r.pattern).isEqualTo(k);
        }
        assertThat(regexes.offList()).isNull();
    }
}
