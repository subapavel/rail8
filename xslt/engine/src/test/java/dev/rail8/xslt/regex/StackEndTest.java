package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * A call that meets the end of its thread's stack while it compiles a computed pattern, inserts it into the cache or
 * builds its automata leaves the cache and the pattern as they were: every cached pattern is in the cache's order once,
 * the bytes counted are those of the cached patterns, both bounds hold, and no build stays under way.
 */
class StackEndTest {

    private static final int ENTRIES = 8;
    private static final String PREFIX = "[a-z]*q[a-z]{3}";
    private static final String GROUPS = "([a-z]*)q([a-z]{3})";
    private static final String LONG = "q".repeat(300);

    private static RegexLimits limits() {
        RegexLimits d = RegexLimits.defaults();
        return new RegexLimits(d.patternBytes(), d.nesting(), d.programBytes(), d.dfaStates(), d.dfaBuildWork(),
                d.backtrackSteps(), d.stackBytes(), ENTRIES, d.cacheBytes(), d.literalDfaBytes());
    }

    /** What one dive works on: a small cache it fills, and compiled patterns whose automata and programs it builds. */
    private static final class Dive {
        final Regexes small = new Regexes(limits());
        final Regexes large = new Regexes(RegexLimits.defaults());
        final List<Regex> compiled = new ArrayList<>();
        int next;
        int built;

        Dive() throws RegexError {
            for (int i = 0; i < 4_000; i++) compiled.add(large.computed(GROUPS + i, "", Dialect.XPATH, Probe.FREE));
        }
    }

    /**
     * At every depth down to the stack's end: compiles a fresh pattern into the small cache, and builds the automata,
     * the literal and the expanded program of the next compiled pattern. Each step may end in a
     * {@link StackOverflowError}, which this frame catches before it goes one frame deeper.
     */
    private static void dive(Dive d, int depth) {
        try {
            d.small.computed(PREFIX + d.next++, "", Dialect.XPATH, Probe.FREE);
        } catch (StackOverflowError expected) {
            // the end of the stack met inside a call: the state it left is checked when the dive is over
        } catch (RegexError e) {
            throw new AssertionError(e);
        }
        try {
            if (d.built < d.compiled.size()) {
                Regex r = d.compiled.get(d.built++);
                RegexRun run = new RegexRun(RegexLimits.defaults(), Probe.FREE);
                run.force = RegexRun.FORCE_DFA;
                r.matches(LONG, run);
                run.force = RegexRun.FORCE_LINEAR;
                r.scan("qabc", true, run).next();
            }
        } catch (StackOverflowError expected) {
            // as above
        }
        if (depth < 1_000_000) dive(d, depth + 1);
    }

    private static void consistent(Regexes regexes, int entries) {
        synchronized (regexes) {
            assertThat(regexes.order).hasSizeLessThanOrEqualTo(entries);
            assertThat(regexes.order).hasSameSizeAs(regexes.cache.values());
            Set<Regex> seen = new HashSet<>();
            long counted = 0;
            for (Regex r : regexes.order) {
                assertThat(seen.add(r)).as("once in the order").isTrue();
                assertThat(r.dropped).isFalse();
                assertThat(regexes.cache.get(r.key)).isSameAs(r);
                assertThat(r.building()).isFalse();
                counted += r.counted;
            }
            assertThat(regexes.bytes()).isEqualTo(128 + counted);
        }
    }

    @Test
    void theCacheAndThePatternsStayConsistentAtTheEndOfTheStack() throws Exception {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(null, () -> {
            try {
                for (int i = 0; i < 100; i++) {
                    Dive d = new Dive();
                    try {
                        dive(d, 0);
                    } catch (StackOverflowError end) {
                        // the dive goes on until a frame of its own finds no room
                    }
                    consistent(d.small, ENTRIES);
                    consistent(d.large, RegexLimits.defaults().cacheEntries());
                    // every cached pattern still answers, and builds what it lacks
                    for (Regex r : d.small.order) {
                        RegexRun run = new RegexRun(RegexLimits.defaults(), Probe.FREE);
                        run.force = RegexRun.FORCE_DFA;
                        assertThat(r.matches("zqabc" + r.key.pattern().substring(PREFIX.length()), run)).isTrue();
                    }
                    for (Regex r : d.compiled) {
                        RegexRun run = new RegexRun(RegexLimits.defaults(), Probe.FREE);
                        run.force = RegexRun.FORCE_DFA;
                        String n = r.key == null ? "" : r.key.pattern().substring(GROUPS.length());
                        assertThat(r.matches("zqabc" + n, run)).isTrue();
                    }
                    consistent(d.small, ENTRIES);
                    consistent(d.large, RegexLimits.defaults().cacheEntries());
                }
            } catch (Throwable e) {
                failed.set(e);
            }
        }, "small stack", 192 * 1024);
        t.start();
        t.join();
        if (failed.get() != null) throw new AssertionError(failed.get());
    }
}
