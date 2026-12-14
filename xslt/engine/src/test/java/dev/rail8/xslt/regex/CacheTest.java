package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** The cache of computed patterns. */
class CacheTest {

    private static RegexLimits limits(int entries, long bytes) {
        RegexLimits d = RegexLimits.defaults();
        return new RegexLimits(d.patternBytes(), d.nesting(), d.programBytes(), d.dfaStates(), d.dfaBuildWork(),
                d.backtrackSteps(), d.stackBytes(), entries, bytes, d.literalDfaBytes());
    }

    @Test
    void anExpandedProgramIsCountedOnceWhenAComputedPatternFirstUsesItOrALiteralOneIsPrepared() throws RegexError {
        String pattern = "[A-Z]{2}[0-9]{2}[A-Z0-9]{1,30}";
        long[] prepared = new long[2];
        for (boolean literal : new boolean[] {false, true}) {
            Regexes regexes = new Regexes(RegexLimits.defaults());
            Regex r = literal ? regexes.literal(pattern, "", Dialect.XPATH, Probe.FREE)
                    : regexes.computed(pattern, "", Dialect.XPATH, Probe.FREE);
            long before = regexes.bytes();
            prepared[literal ? 1 : 0] = before;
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
        // the literal pattern's automata are counted in both; its expanded program only in the literal one
        assertThat(prepared[1]).isGreaterThan(prepared[0] + 1_000);
    }

    @Test
    void theEntryAfterTheLastDropsTheFirst() throws RegexError {
        Regexes regexes = new Regexes(RegexLimits.defaults());
        Regex first = regexes.computed("p0", "", Dialect.XPATH, Probe.FREE);
        Probe.Counting meter = new Probe.Counting();
        assertThat(regexes.computed("p0", "", Dialect.XPATH, meter)).isSameAs(first);
        assertThat(meter.fuel).isEqualTo(1);
        Regex second = regexes.computed("p1", "", Dialect.XPATH, Probe.FREE);
        for (int i = 2; i < 1024; i++) regexes.computed("p" + i, "", Dialect.XPATH, Probe.FREE);
        assertThat(regexes.cached()).isEqualTo(1024);
        assertThat(regexes.computed("p0", "", Dialect.XPATH, Probe.FREE)).isSameAs(first);
        regexes.computed("p1024", "", Dialect.XPATH, Probe.FREE);
        assertThat(regexes.cached()).isEqualTo(1024);
        assertThat(first.dropped).isTrue();
        assertThat(regexes.computed("p0", "", Dialect.XPATH, Probe.FREE)).isNotSameAs(first);
        assertThat(second.dropped).isTrue();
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
        assertThat(all.getFirst().dropped).isTrue();
    }

    @Test
    void automataOfADroppedPatternAreNotCounted() throws RegexError {
        Regexes regexes = new Regexes(limits(2, RegexLimits.defaults().cacheBytes()));
        Regex first = regexes.computed("[a-z]*a[a-z]{6}", "", Dialect.XPATH, Probe.FREE);
        regexes.computed("b", "", Dialect.XPATH, Probe.FREE);
        regexes.computed("c", "", Dialect.XPATH, Probe.FREE);
        assertThat(first.dropped).isTrue();
        long before = regexes.bytes();
        RegexRun run = Probe.run();
        run.force = RegexRun.FORCE_DFA;
        assertThat(first.matches("xa123456", run)).isFalse();
        assertThat(first.automata.forward()).isNotNull();
        assertThat(regexes.bytes()).isEqualTo(before);
    }

    @Test
    void manyThreadsAskingForTheSameAndDifferentPatterns() throws Exception {
        Regexes regexes = new Regexes(limits(16, RegexLimits.defaults().cacheBytes()));
        List<Callable<String>> calls = new ArrayList<>();
        for (int t = 0; t < 64; t++) {
            int k = t;
            calls.add(() -> {
                StringBuilder out = new StringBuilder();
                RegexRun run = Probe.run();
                for (int i = 0; i < 200; i++) {
                    String p = i % 2 == 0 ? "([a-z]+)-(\\d+)" : "x" + ((i + k) % 40) + "y";
                    Regex r = regexes.computed(p, "", Dialect.XPATH, Probe.FREE);
                    out.append(r.matches("ab-12", run) ? '1' : '0');
                }
                return out.toString();
            });
        }
        List<String> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Future<String> f : pool.invokeAll(calls)) results.add(f.get());
        }
        String expected = "10".repeat(100);
        assertThat(results).allMatch(expected::equals);
        assertThat(regexes.cached()).isLessThanOrEqualTo(16);
    }
}
