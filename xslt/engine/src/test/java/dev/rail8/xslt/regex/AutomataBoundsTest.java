package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** The bounds of the automata: states, classes, build work, and the bytes of literal and cached patterns. */
class AutomataBoundsTest {

    private static RegexLimits limits(long dfaBuildWork, long cacheBytes, long literalDfaBytes) {
        RegexLimits d = RegexLimits.defaults();
        return new RegexLimits(d.patternBytes(), d.nesting(), d.programBytes(), d.dfaStates(), dfaBuildWork,
                d.backtrackSteps(), d.stackBytes(), d.cacheEntries(), cacheBytes, literalDfaBytes);
    }

    /** Builds a computed pattern's automata, checks the answers, and that a second call builds nothing again. */
    private static Regex withoutAutomaton(String pattern, String yes, String no, RegexLimits limits) throws RegexError {
        Regex r = new Regexes(limits).computed(pattern, "", Dialect.XPATH, Probe.FREE);
        RegexRun run = new RegexRun(limits, Probe.FREE);
        run.force = RegexRun.FORCE_DFA;
        assertThat(r.matches(yes, run)).isTrue();
        assertThat(r.matches(no, run)).isFalse();
        assertThat(r.builds.get()).isEqualTo(1);
        assertThat(r.automata.forward()).isNull();
        run.force = RegexRun.AUTO;
        for (int i = 0; i < 300; i++) r.matches(no, run);
        assertThat(r.builds.get()).isEqualTo(1);
        assertThat(Probe.matches(pattern, "", Dialect.XPATH, yes)).isTrue();
        assertThat(Probe.matches(pattern, "", Dialect.XPATH, no)).isFalse();
        return r;
    }

    @Test
    void morestatesThanTheBound() throws RegexError {
        withoutAutomaton("[ab]*a[ab]{10}c", "a" + "b".repeat(10) + "c", "b".repeat(30), RegexLimits.defaults());
    }

    @Test
    void moreClassesThanTheBound() throws RegexError {
        StringBuilder p = new StringBuilder();
        StringBuilder yes = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            String c = Character.toString(0x100 + 2 * i);
            p.append(c);
            yes.append(c);
        }
        withoutAutomaton(p.toString(), yes.toString(), yes.substring(1), RegexLimits.defaults());
    }

    @Test
    void moreBuildWorkThanTheBoundAtEachEnd() throws RegexError {
        RegexLimits small = limits(1_000, RegexLimits.defaults().cacheBytes(), RegexLimits.defaults().literalDfaBytes());
        Regex r = withoutAutomaton("[a-z]*a[a-z]{6}", "a" + "z".repeat(6), "z".repeat(30), small);
        assertThat(r.automata.reverse()).isNull();
    }

    @Test
    void theFuelOfABuildIsBoundedPerAutomaton() throws RegexError {
        for (long budget : new long[] {1_000, 20_000, RegexLimits.defaults().dfaBuildWork()}) {
            RegexLimits l = limits(budget, RegexLimits.defaults().cacheBytes(), RegexLimits.defaults().literalDfaBytes());
            Regex r = new Regexes(l).computed("[a-z]*a(?:[a-z]|[a-z]|[a-z]|[a-z]){8}", "", Dialect.XPATH, Probe.FREE);
            Probe.Counting meter = new Probe.Counting();
            RegexRun run = new RegexRun(l, meter);
            run.force = RegexRun.FORCE_DFA;
            r.matches("", run);
            assertThat(meter.fuel).as("budget " + budget).isLessThanOrEqualTo(2 * (budget / 8 + 1) + 1);
        }
    }

    @Test
    void literalTablesStayWithinTheirBound() throws RegexError {
        long bound = 60_000;
        Regexes regexes = new Regexes(limits(RegexLimits.defaults().dfaBuildWork(), RegexLimits.defaults().cacheBytes(),
                bound));
        long tables = 0;
        int without = 0;
        List<Regex> all = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            Regex r = regexes.literal("[a-z]*" + (char) ('a' + i % 26) + "[a-z]{7}" + i, "", Dialect.XPATH, Probe.FREE);
            all.add(r);
            Regex.Automata a = r.automata;
            if (a.forward() != null) tables += a.forward().bytes();
            if (a.reverse() != null) tables += a.reverse().bytes();
            if (a.forward() == null) without++;
        }
        assertThat(tables).isLessThanOrEqualTo(bound);
        assertThat(without).isPositive();
        RegexRun run = Probe.run();
        for (int i = 0; i < all.size(); i++) {
            String yes = (char) ('a' + i % 26) + "q".repeat(7) + i;
            assertThat(all.get(i).matches("zz" + yes, run)).isTrue();
            assertThat(all.get(i).matches(yes.substring(1), run)).isFalse();
        }
    }

    @Test
    void cachedTablesStayWithinTheCacheBound() throws RegexError {
        long bound = 100_000;
        Regexes regexes = new Regexes(limits(RegexLimits.defaults().dfaBuildWork(), bound,
                RegexLimits.defaults().literalDfaBytes()));
        RegexRun run = Probe.run();
        run.force = RegexRun.FORCE_DFA;
        for (int i = 0; i < 60; i++) {
            Regex r = regexes.computed("[a-z]*a[a-z]{7}" + i, "", Dialect.XPATH, Probe.FREE);
            assertThat(r.matches("a" + "b".repeat(7) + i, run)).isTrue();
            assertThat(regexes.bytes()).isLessThanOrEqualTo(128 + bound);
        }
    }

    @Test
    void manyThreadsAtTheThresholdBuildOnce() throws Exception {
        Regexes regexes = new Regexes(RegexLimits.defaults());
        Regex r = regexes.computed("([a-z]+)@([a-z]+)\\.com", "", Dialect.XPATH, Probe.FREE);
        RegexRun warm = Probe.run();
        for (int i = 1; i < Regex.BUILD_AT; i++) assertThat(r.matches("x", warm)).isFalse();
        assertThat(r.builds.get()).isZero();
        long before = regexes.bytes();
        List<Callable<Boolean>> calls = new ArrayList<>();
        for (int t = 0; t < 64; t++) calls.add(() -> r.matches("me@example.com", Probe.run()));
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Future<Boolean> f : pool.invokeAll(calls)) assertThat(f.get()).isTrue();
        }
        assertThat(r.builds.get()).isEqualTo(1);
        assertThat(regexes.bytes() - before).isEqualTo(r.automata.bytes());
    }
}
