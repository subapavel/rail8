package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The bounds of the cache of computed patterns: patterns leave it oldest first, its bytes hold when parts are published
 * later, a dropped pattern's parts change no count, and the audit of the cache passes after every step.
 */
class CacheBoundsTest {

    private static RegexLimits limits(int entries, long bytes) {
        RegexLimits d = RegexLimits.defaults();
        return new RegexLimits(d.patternBytes(), d.nesting(), d.programBytes(), d.dfaStates(), d.dfaBuildWork(),
                d.backtrackSteps(), d.stackBytes(), entries, bytes, d.literalDfaBytes());
    }

    @Test
    void anExpandedProgramIsCountedOnceWhenAComputedPatternFirstUsesItOrALiteralOneIsPrepared() throws RegexError {
        String pattern = "[A-Z]{2}[0-9]{2}[A-Z0-9]{1,30}";
        for (boolean literal : new boolean[] {false, true}) {
            Regexes regexes = new Regexes(RegexLimits.defaults());
            Regex r = literal ? regexes.literal(pattern, "", Dialect.XPATH, Probe.FREE)
                    : regexes.computed(pattern, "", Dialect.XPATH, Probe.FREE);
            long before = regexes.bytes();
            RegexRun run = Probe.run();
            run.force = RegexRun.FORCE_LINEAR;
            assertThat(r.matches("AB12C", run)).isTrue();
            long after = regexes.bytes();
            // a literal pattern was prepared in full when it was compiled: a run adds nothing to it
            if (literal) assertThat(after).isEqualTo(before);
            else assertThat(after).isGreaterThan(before + 1_000);
            assertThat(r.matches("AB12CD", run)).isTrue();
            assertThat(regexes.bytes()).as("literal " + literal).isEqualTo(after);
        }
    }

    @Test
    void theEntryAfterTheLastDropsTheFirst() throws RegexError {
        Regexes regexes = new Regexes(RegexLimits.defaults());
        Regex first = regexes.computed("p0", "", Dialect.XPATH, Probe.FREE);
        Probe.Counting meter = new Probe.Counting();
        assertThat(regexes.computed("p0", "", Dialect.XPATH, meter)).isSameAs(first);
        assertThat(meter.fuel).isEqualTo(first.compileFuel());
        Regex second = regexes.computed("p1", "", Dialect.XPATH, Probe.FREE);
        for (int i = 2; i < 1024; i++) regexes.computed("p" + i, "", Dialect.XPATH, Probe.FREE);
        assertThat(regexes.cached()).isEqualTo(1024);
        assertThat(regexes.computed("p0", "", Dialect.XPATH, Probe.FREE)).isSameAs(first);
        regexes.computed("p1024", "", Dialect.XPATH, Probe.FREE);
        assertThat(regexes.cached()).isEqualTo(1024);
        assertThat(regexes.holds(first)).isFalse();
        assertThat(regexes.computed("p0", "", Dialect.XPATH, Probe.FREE)).isNotSameAs(first);
        assertThat(regexes.holds(second)).isFalse();
        assertThat(regexes.computed("p1", "", Dialect.XPATH, Probe.FREE)).isNotSameAs(second);
    }

    @Test
    void keysCompareDialectFlagsAndText() throws RegexError {
        Regexes regexes = new Regexes(RegexLimits.defaults());
        Regex a = regexes.computed("a", "", Dialect.XPATH, Probe.FREE);
        assertThat(regexes.computed("a", "i", Dialect.XPATH, Probe.FREE)).isNotSameAs(a);
        assertThat(regexes.computed("a", "", Dialect.XSD10, Probe.FREE)).isNotSameAs(a);
        assertThat(regexes.computed("A", "", Dialect.XPATH, Probe.FREE)).isNotSameAs(a);
        assertThat(regexes.cached()).isEqualTo(4);
    }

    @Test
    void theByteBoundHoldsWhenAutomataAreBuiltLater() throws RegexError {
        long bound = 40_000;
        Regexes regexes = new Regexes(limits(1024, bound));
        List<Regex> all = new ArrayList<>();
        for (int i = 0; i < 20; i++) all.add(regexes.computed("[a-z]*a[a-z]{6}" + i, "", Dialect.XPATH, Probe.FREE));
        long withoutAutomata = regexes.bytes();
        assertThat(withoutAutomata).isLessThanOrEqualTo(128 + bound);
        RegexRun run = Probe.run();
        run.force = RegexRun.FORCE_DFA;
        for (Regex r : all) {
            r.matches("abcdefg", run);
            assertThat(regexes.bytes()).isLessThanOrEqualTo(128 + bound);
        }
        assertThat(regexes.holds(all.getFirst())).isFalse();
        assertThat(regexes.audit()).isNull();
    }

    @Test
    void automataOfADroppedPatternAreNotCounted() throws RegexError {
        Regexes regexes = new Regexes(limits(2, RegexLimits.defaults().cacheBytes()));
        Regex first = regexes.computed("[a-z]*a[a-z]{6}", "", Dialect.XPATH, Probe.FREE);
        regexes.computed("b", "", Dialect.XPATH, Probe.FREE);
        regexes.computed("c", "", Dialect.XPATH, Probe.FREE);
        assertThat(regexes.holds(first)).isFalse();
        long before = regexes.bytes();
        RegexRun run = Probe.run();
        run.force = RegexRun.FORCE_DFA;
        assertThat(first.matches("xa123456", run)).isFalse();
        assertThat(first.automata.forward()).isNotNull();
        assertThat(regexes.bytes()).isEqualTo(before);
        assertThat(regexes.audit()).isNull();
    }

    @Test
    void patternsLeaveOldestFirstAndTheAuditPassesAfterEachInsert() throws RegexError {
        Regexes regexes = new Regexes(limits(8, RegexLimits.defaults().cacheBytes()));
        List<Regex> all = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            all.add(regexes.computed("q" + i, "", Dialect.XPATH, Probe.FREE));
            assertThat(regexes.audit()).isNull();
            for (int j = 0; j <= i; j++) assertThat(regexes.holds(all.get(j))).as(i + " " + j).isEqualTo(j > i - 8);
        }
    }

    @Test
    void oneEntryWorks() throws RegexError {
        Regexes regexes = new Regexes(limits(1, RegexLimits.defaults().cacheBytes()));
        Regex a = regexes.computed("a", "", Dialect.XPATH, Probe.FREE);
        assertThat(regexes.computed("a", "", Dialect.XPATH, Probe.FREE)).isSameAs(a);
        Regex b = regexes.computed("b", "", Dialect.XPATH, Probe.FREE);
        assertThat(regexes.holds(a)).isFalse();
        assertThat(regexes.computed("b", "", Dialect.XPATH, Probe.FREE)).isSameAs(b);
        assertThat(regexes.cached()).isOne();
        assertThat(regexes.audit()).isNull();
    }

    @Test
    void theBytesAre128AndTheLiteralsShareAndTheCachedPatterns() throws RegexError {
        Regexes regexes = new Regexes(RegexLimits.defaults());
        assertThat(regexes.bytes()).isEqualTo(128);
        Regex lit = regexes.literal("[a-z]+x", "", Dialect.XPATH, Probe.FREE);
        long literals = regexes.bytes() - 128;
        assertThat(literals).isEqualTo(lit.heldBytes());
        Regex c = regexes.computed("(a|b)+c", "", Dialect.XPATH, Probe.FREE);
        RegexRun run = Probe.run();
        run.force = RegexRun.FORCE_DFA;
        c.matches("ababc", run);
        assertThat(regexes.bytes()).isEqualTo(128 + literals + 96 + 2L * "(a|b)+c".length() + c.heldBytes());
        assertThat(regexes.audit()).isNull();
    }
}
