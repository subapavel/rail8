package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * A walk's search by the automata counts each unit it reads once, as free work: the units the search for the leading
 * unit passes, those the forward automaton reads after it, and those it reads back to the match's start, whether the
 * leading unit is near or more than a chunk away.
 */
class SearchCountedOnceTest {

    private static final int CHUNK = (int) Work.CHUNK;

    private static void eachNextCountsWhatItRead(String pattern, String subject, boolean bytes) throws RegexError {
        Regex r = Probe.computed(pattern, "", Dialect.XPATH);
        RegexRun run = Probe.run(RegexRun.FORCE_DFA);
        byte[] utf8 = subject.getBytes(StandardCharsets.UTF_8);
        Scan s = bytes ? r.scan(utf8, 0, utf8.length, true, false, run) : r.scan(subject, false, run);
        // the first call searches the literal every match contains as well
        assertThat(s.next()).isTrue();
        int n = 0;
        while (true) {
            int from = s.end();
            long before = run.free.total;
            if (!s.next()) break;
            long read = (run.stop - from) + (s.end() - s.start());
            assertThat(run.free.total - before).as(pattern + " match " + n + " in " + subject.length() + " units, bytes " + bytes)
                    .isEqualTo(read);
            n++;
        }
        assertThat(n).as("matches after the first").isPositive();
    }

    @Test
    void theLeadingUnitNearByAndAChunkAwayAreCountedOnce() throws RegexError {
        String near = "aaaa, bbbx,  cx,d";
        String far = ", " + "a".repeat(3 * CHUNK + 5) + ",  b" + "x".repeat(CHUNK - 2) + ", z";
        for (boolean bytes : new boolean[] {false, true}) {
            for (String p : new String[] {",\\s*", ",[^x]*"}) {
                eachNextCountsWhatItRead(p, near, bytes);
                eachNextCountsWhatItRead(p, far, bytes);
            }
        }
    }
}
