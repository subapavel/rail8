package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Patterns without a back-reference whose expanded size fits take fuel linear in the subject. */
class LinearTimeTest {

    /** The most fuel a call may take per unit of the subject. */
    private static final long PER_UNIT = 8;

    private static void linear(String pattern, char fill) throws RegexError {
        for (int n : new int[] {10_000, 100_000, 1_000_000}) {
            String subject = String.valueOf(fill).repeat(n);
            byte[] bytes = Probe.framed(subject);
            for (boolean prepared : new boolean[] {false, true}) {
                Probe.Counting meter = new Probe.Counting();
                Regexes regexes = new Regexes(RegexLimits.defaults());
                Regex r = prepared ? regexes.literal(pattern, "", Dialect.XPATH, meter)
                        : regexes.computed(pattern, "", Dialect.XPATH, meter);
                RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
                // the matchers' fuel is under test, not the search for the literal that would answer first
                run.prefilterFrom = Integer.MAX_VALUE;
                assertThat(r.matches(subject, run)).isFalse();
                assertThat(r.matches(bytes, 3, n, true, run)).isFalse();
                assertThat(r.scan(subject, true, run).next()).isFalse();
                assertThat(meter.fuel).as(pattern + " on " + n + (prepared ? " prepared" : " cold"))
                        .isLessThanOrEqualTo(3 * PER_UNIT * n + 2 * RegexLimits.defaults().dfaBuildWork() / 8 + 4096);
            }
        }
    }

    @Test
    void nestedLoopsWithoutABackReference() throws RegexError {
        linear("((a*)*)*c", 'a');
    }

    @Test
    void aSearchThatNeverMatches() throws RegexError {
        linear("([A-Z]+)-([0-9]+)", 'A');
    }

    @Test
    void aScanThatReadsToTheEndForEveryMatchIsChargedForAllItReads() throws RegexError {
        int n = 100_000;
        String subject = "a".repeat(n);
        long limit = 1_000_000;
        Probe.Counting meter = new Probe.Counting();
        meter.fuelLimit = limit;
        Regex r = Probe.literal("[a-z]+@|[a-z]", "", Dialect.XPATH);
        RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
        Scan s = r.scan(subject, false, run);
        long[] read = {0};
        int[] found = {0};
        assertThatThrownBy(() -> {
            while (s.next()) {
                assertThat(s.start()).isEqualTo(found[0]);
                read[0] += n - s.start();
                found[0]++;
            }
        }).isInstanceOf(Probe.Stop.class);
        assertThat(found[0]).isPositive().isLessThan(n);
        assertThat(meter.fuel * 8).isGreaterThanOrEqualTo(read[0]);
        assertThat(meter.fuel).isLessThanOrEqualTo(limit + Work.CHUNK / 8);
    }
}
