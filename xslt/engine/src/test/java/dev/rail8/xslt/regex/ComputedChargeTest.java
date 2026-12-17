package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

/**
 * {@code Regexes.computed} charges a pattern's {@code compileFuel()} on every call: on a miss, on a hit, after the cache
 * dropped the pattern, and when two threads miss together; a pattern that does not compile is charged the same on every
 * call. A linear pattern's {@code compileFuel()} is its compile's fuel plus the share of 128, prepared or not. The same
 * charge holds for a pattern served without being cached, for a key over a limit of the hash, and on the first call
 * after a write cut short.
 */
class ComputedChargeTest {

    private static final List<String> PATTERNS = List.of(
            "[A-Z]{2}[0-9]{2}[A-Z0-9]{1,30}", "abc", "(a|b)*c", "^\\d+$", "(\\w+)@(\\w+)\\.com", "(a*)\\1",
            "\\p{Lu}\\p{Ll}*", "x{0,40}y");

    private static RegexLimits entries(int n) {
        RegexLimits d = RegexLimits.defaults();
        return new RegexLimits(d.patternBytes(), d.nesting(), d.programBytes(), d.dfaStates(), d.dfaBuildWork(),
                d.backtrackSteps(), d.stackBytes(), n, d.cacheBytes(), d.literalDfaBytes());
    }

    private static long charged(Regexes regexes, String pattern) throws RegexError {
        Probe.Counting meter = new Probe.Counting();
        regexes.computed(pattern, "", Dialect.XPATH, meter);
        return meter.fuel;
    }

    @Test
    void aMissAHitAndACallAfterTheDropChargeTheCompileFuel() throws RegexError {
        for (String p : PATTERNS) {
            Regexes regexes = new Regexes(entries(1));
            Probe.Counting miss = new Probe.Counting();
            Regex r = regexes.computed(p, "", Dialect.XPATH, miss);
            long fuel = r.compileFuel();
            assertThat(miss.fuel).as(p + " miss").isEqualTo(fuel);
            Probe.Counting hit = new Probe.Counting();
            assertThat(regexes.computed(p, "", Dialect.XPATH, hit)).isSameAs(r);
            assertThat(hit.fuel).as(p + " hit").isEqualTo(fuel);
            assertThat(hit.calls).as("a hit calls the meter once").isOne();
            // the cache holds one entry: the next pattern drops this one, which then compiles afresh
            regexes.computed(p + "z", "", Dialect.XPATH, Probe.FREE);
            assertThat(regexes.holds(r)).isFalse();
            assertThat(charged(regexes, p)).as(p + " after the drop").isEqualTo(fuel);
            assertThat(charged(new Regexes(RegexLimits.defaults()), p)).as(p + " on a fresh cache").isEqualTo(fuel);
        }
    }

    @Test
    void aLinearPatternIsChargedItsCompileAndTheSharePreparedOrNot() throws RegexError {
        for (String p : PATTERNS) {
            Regexes regexes = new Regexes(RegexLimits.defaults());
            Probe.Counting miss = new Probe.Counting();
            Regex r = regexes.computed(p, "", Dialect.XPATH, miss);
            long fuel = r.compileFuel();
            if (r.kind == Regex.NONLINEAR) {
                assertThat(miss.charges).as(p).doesNotContain(Regex.SHARE);
                continue;
            }
            // the compile charges as it runs; the share is the last call
            assertThat(miss.charges.getLast()).as(p).isEqualTo(Regex.SHARE);
            assertThat(miss.fuel - Regex.SHARE).as(p).isEqualTo((r.compileWork + 7) / 8);
            RegexRun run = Probe.run();
            run.force = RegexRun.FORCE_DFA;
            r.matches("AB12CD", run);
            Probe.Counting scan = new Probe.Counting();
            RegexRun walk = new RegexRun(RegexLimits.defaults(), scan);
            Scan s = r.scan("AB12CD abc aac 123 Ab", true, walk);
            while (s.next()) {
                // groups build the expanded program of a plain pattern
            }
            assertThat(r.compileFuel()).as(p + " prepared").isEqualTo(fuel);
            assertThat(charged(regexes, p)).as(p + " hit after preparation").isEqualTo(fuel);
        }
    }

    @Test
    void twoThreadsThatMissTogetherAreEachChargedTheCompileFuel() throws Exception {
        for (String p : PATTERNS) {
            Regexes regexes = new Regexes(RegexLimits.defaults());
            long fuel = new Regexes(RegexLimits.defaults()).computed(p, "", Dialect.XPATH, Probe.FREE).compileFuel();
            // each meter holds its first call, made while compiling, until the other thread compiles too
            CyclicBarrier both = new CyclicBarrier(2);
            List<Probe.Counting> meters = new ArrayList<>();
            List<Future<Regex>> got = new ArrayList<>();
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int t = 0; t < 2; t++) {
                    Probe.Counting meter = new Probe.Counting() {
                        @Override
                        public void charge(long units) {
                            if (calls == 0) {
                                try {
                                    both.await(10, TimeUnit.SECONDS);
                                } catch (InterruptedException | BrokenBarrierException | TimeoutException e) {
                                    throw new AssertionError(e);
                                }
                            }
                            super.charge(units);
                        }
                    };
                    meters.add(meter);
                    got.add(pool.submit(() -> regexes.computed(p, "", Dialect.XPATH, meter)));
                }
                assertThat(got.get(0).get()).isSameAs(got.get(1).get());
            }
            for (Probe.Counting m : meters) assertThat(m.fuel).as(p).isEqualTo(fuel);
            assertThat(regexes.cached()).isOne();
        }
    }

    @Test
    void aPatternThatDoesNotCompileIsChargedTheSameOnEveryCall() {
        for (String p : List.of("(a", "[z-a]", "a{3,2}", "\\p{Nope}", "(".repeat(300) + "a" + ")".repeat(300))) {
            Regexes regexes = new Regexes(RegexLimits.defaults());
            long first = -1;
            for (int i = 0; i < 4; i++) {
                Probe.Counting meter = new Probe.Counting();
                assertThatThrownBy(() -> regexes.computed(p, "", Dialect.XPATH, meter)).as(p)
                        .isInstanceOf(RegexError.class);
                if (first < 0) first = meter.fuel;
                assertThat(meter.fuel).as(p + " call " + i).isEqualTo(first);
            }
            assertThat(regexes.cached()).isZero();
        }
    }

    @Test
    void aPatternServedWithoutBeingCachedIsChargedTheCompileFuel() throws RegexError {
        for (String p : PATTERNS) {
            // every hash is 0, so the 16 patterns before it fill its chain
            Regexes regexes = Caches.make(Caches.limits(1000, Long.MAX_VALUE / 4), 0, point -> {});
            for (int i = 0; i < 16; i++) regexes.computed(p + i, "", Dialect.XPATH, Probe.FREE);
            for (int call = 0; call < 2; call++) {
                Probe.Counting meter = new Probe.Counting();
                Regex r = regexes.computed(p, "", Dialect.XPATH, meter);
                assertThat(regexes.holds(r)).as(p).isFalse();
                assertThat(meter.fuel).as(p + " call " + call).isEqualTo(r.compileFuel());
            }
        }
    }

    @Test
    void aKeyOverALimitOfTheHashIsChargedTheCompileFuel() throws RegexError {
        String flags = "i".repeat(Regexes.MAX_FLAGS + 1);
        for (String p : PATTERNS) {
            Regexes regexes = new Regexes(RegexLimits.defaults());
            for (int call = 0; call < 2; call++) {
                Probe.Counting meter = new Probe.Counting();
                Regex r = regexes.computed(p, flags, Dialect.XPATH, meter);
                assertThat(meter.fuel).as(p + " call " + call).isEqualTo(r.compileFuel());
            }
            assertThat(regexes.cached()).isZero();
        }
    }

    @Test
    void theFirstCallAfterAWriteCutShortIsChargedTheCompileFuel() throws RegexError {
        for (String p : PATTERNS) {
            boolean[] cut = {true};
            Regexes regexes = Caches.make(Caches.limits(1000, Long.MAX_VALUE / 4), -1L, point -> {
                if (point == 7 && cut[0]) {
                    cut[0] = false;
                    throw new Caches.Cut(point);
                }
            });
            assertThatThrownBy(() -> regexes.computed(p, "", Dialect.XPATH, Probe.FREE))
                    .isInstanceOf(Caches.Cut.class);
            Probe.Counting meter = new Probe.Counting();
            Regex r = regexes.computed(p, "", Dialect.XPATH, meter);
            assertThat(meter.fuel).as(p).isEqualTo(r.compileFuel());
            assertThat(regexes.audit()).isNull();
        }
    }
}
