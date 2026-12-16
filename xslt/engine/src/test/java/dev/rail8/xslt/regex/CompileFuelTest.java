package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * The fuel a pattern's compile charged, which a pattern carries: what the meter saw on the compile, and the same for an
 * equal pattern, flags, dialect and limits whatever the cache held and whatever was built for the pattern later.
 */
class CompileFuelTest {

    private static final String[][] PATTERNS = {
        {"[A-Z]{2}[0-9]{2}[A-Z0-9]{1,30}", ""},
        {"([A-Z]+)-([0-9]+)", ""},
        {"(\\w+) \\1", ""},
        {"[\\p{L}\\p{Nd}-[a-f]]+x", "i"},
        {"(a|b)*c(?:d|e){3,9}", "x"},
    };

    @Test
    void aMissChargesTheMeterExactlyTheCompileFuel() throws RegexError {
        for (String[] p : PATTERNS) {
            Probe.Counting meter = new Probe.Counting();
            Regex r = new Regexes(RegexLimits.defaults()).computed(p[0], p[1], Dialect.XPATH, meter);
            assertThat(r.compileFuel()).as(p[0]).isPositive().isEqualTo(meter.fuel);
        }
    }

    @Test
    void theFuelIsTheSameWhateverTheCacheHeldAndWhateverWasBuiltLater() throws RegexError {
        for (String[] p : PATTERNS) {
            Regexes cache = new Regexes(RegexLimits.defaults());
            Regex first = cache.computed(p[0], p[1], Dialect.XPATH, Probe.FREE);
            long fuel = first.compileFuel();
            // the automata built after many uses leave the value alone
            RegexRun run = Probe.run();
            for (int i = 0; i < 2 * Regex.BUILD_AT; i++) first.matches("AB12C-34 x", run);
            assertThat(first.compileFuel()).as(p[0]).isEqualTo(fuel);
            // a hit charges the meter the same value in one call
            Probe.Counting hitMeter = new Probe.Counting();
            assertThat(cache.computed(p[0], p[1], Dialect.XPATH, hitMeter).compileFuel()).as(p[0]).isEqualTo(fuel);
            assertThat(hitMeter.charges).containsExactly(fuel);
            // a fresh cache, and the same pattern written in the stylesheet, whose automata are built ahead
            assertThat(new Regexes(RegexLimits.defaults()).computed(p[0], p[1], Dialect.XPATH, Probe.FREE).compileFuel())
                    .as(p[0]).isEqualTo(fuel);
            assertThat(new Regexes(RegexLimits.defaults()).literal(p[0], p[1], Dialect.XPATH, Probe.FREE).compileFuel())
                    .as(p[0]).isEqualTo(fuel);
        }
    }

    @Test
    void aLargerPatternCostsMore() throws RegexError {
        Regexes cache = new Regexes(RegexLimits.defaults());
        // both carry the share of a linear pattern
        long small = cache.computed("[a-z]b", "", Dialect.XPATH, Probe.FREE).compileFuel() - Regex.SHARE;
        long large = cache.computed("[a-z]b".repeat(1_000), "", Dialect.XPATH, Probe.FREE).compileFuel() - Regex.SHARE;
        assertThat(large).isGreaterThan(100 * small);
    }
}
