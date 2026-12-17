package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.Test;

/**
 * A write to the cache that is cut short at any of its numbered points (an insert, the doubling of the index, a
 * publication, a drop, a repair) leaves the cache usable: straight after the cut every lookup returns a pattern of the
 * asked key or none, no monitor is held, and everything the index reaches is on the list; after the next call that
 * enters the cache, its audit passes, every pattern cached before the write is still served or was dropped by the
 * bounds, oldest first, and a new pattern is cached. Arrival numbers are never given twice, also when drops empty the
 * list and the write is cut short in a drop.
 */
class CutShortWriteTest {

    /** Throws at the chosen point once it is armed; records every point it passes. */
    private static final class Hook implements IntConsumer {
        int armed = -1;
        final Set<Integer> passed = new TreeSet<>();

        @Override
        public void accept(int point) {
            passed.add(point);
            if (point == armed) {
                armed = -1;
                throw new Caches.Cut(point);
            }
        }
    }

    private static final String SHAPE = "[a-z]*a[a-z]{6}";

    /** A write and the cache it starts from. */
    private interface Write {
        void run(Regexes regexes) throws RegexError;
    }

    private record Scenario(String name, int entries, long bytes, int prefill, Write write, List<Integer> points) {}

    private static void dfa(Regex r) {
        RegexRun run = Probe.run();
        run.force = RegexRun.FORCE_DFA;
        r.matches("xa123456", run);
    }

    private static final List<Scenario> SCENARIOS = List.of(
            new Scenario("an insert", 64, RegexLimits.defaults().cacheBytes(), 3,
                    c -> c.computed("new", "", Dialect.XPATH, Probe.FREE), List.of(4, 5, 6, 7, 8)),
            new Scenario("an insert that doubles the index", 64, RegexLimits.defaults().cacheBytes(), 8,
                    c -> c.computed("new", "", Dialect.XPATH, Probe.FREE), List.of(1, 2, 3, 4, 5, 6, 7, 8)),
            new Scenario("an insert that drops", 4, RegexLimits.defaults().cacheBytes(), 4,
                    c -> c.computed("new", "", Dialect.XPATH, Probe.FREE), List.of(4, 5, 6, 7, 8, 30, 31, 32)),
            new Scenario("a publication", 64, RegexLimits.defaults().cacheBytes(), 3,
                    c -> dfa(c.list().get(1)), List.of(20, 21, 22)),
            new Scenario("a publication that drops", 64, 0, 3,
                    c -> dfa(c.list().getLast()), List.of(20, 21, 22, 30, 31, 32)));

    private static List<String> keys(int prefill) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < prefill; i++) out.add(SHAPE + i);
        out.addAll(List.of("new", "next", "repaired"));
        return out;
    }

    /** A cache of the scenario's bounds holding its patterns; a byte bound of 0 is set to fit them and no more. */
    private static Regexes prefilled(Scenario s, Hook hook) throws RegexError {
        long bytes = s.bytes();
        if (bytes == 0) {
            Regexes probe = Caches.make(Caches.limits(s.entries(), Long.MAX_VALUE), -1L, null);
            for (int i = 0; i < s.prefill(); i++) probe.computed(SHAPE + i, "", Dialect.XPATH, Probe.FREE);
            bytes = probe.bytes() - 128 + 512;
        }
        Regexes regexes = Caches.make(Caches.limits(s.entries(), bytes), -1L, hook);
        for (int i = 0; i < s.prefill(); i++) regexes.computed(SHAPE + i, "", Dialect.XPATH, Probe.FREE);
        return regexes;
    }

    /** The checks once the next call has entered the cache, against the patterns cached before the write. */
    private static void afterTheNextCall(Regexes regexes, List<Regex> before, String what) throws RegexError {
        Regex next = regexes.computed("next", "", Dialect.XPATH, Probe.FREE);
        assertThat(regexes.audit()).as(what).isNull();
        assertThat(regexes.holds(next)).as(what + ": a new pattern is cached").isTrue();
        List<Regex> kept = new ArrayList<>();
        for (Regex r : before) if (regexes.holds(r)) kept.add(r);
        assertThat(kept).as(what + ": dropped oldest first").isEqualTo(before.subList(before.size() - kept.size(), before.size()));
        for (Regex r : kept) assertThat(regexes.lookup(r.pattern, "", Dialect.XPATH)).as(what).isSameAs(r);
    }

    @Test
    void aWriteCutShortAtEveryPointLeavesTheCacheUsable() throws RegexError {
        for (Scenario s : SCENARIOS) {
            for (int point : s.points()) {
                String what = s.name() + ", cut at " + point;
                Hook hook = new Hook();
                Regexes regexes = prefilled(s, hook);
                List<Regex> before = regexes.list();
                hook.armed = point;
                assertThatThrownBy(() -> s.write().run(regexes)).as(what).isInstanceOf(Caches.Cut.class);
                Caches.straightAfter(regexes, keys(s.prefill()));
                afterTheNextCall(regexes, before, what);
            }
        }
    }

    @Test
    void aRepairCutShortAtEveryPointIsDoneAgainByTheNextWriter() throws RegexError {
        for (int first : List.of(5, 7, 21, 31)) {
            for (int point : List.of(40, 41)) {
                Scenario s = first == 21 ? SCENARIOS.get(3) : first == 31 ? SCENARIOS.get(2) : SCENARIOS.get(0);
                String what = "cut at " + first + ", then the repair at " + point;
                Hook hook = new Hook();
                Regexes regexes = prefilled(s, hook);
                List<Regex> before = regexes.list();
                hook.armed = first;
                assertThatThrownBy(() -> s.write().run(regexes)).as(what).isInstanceOf(Caches.Cut.class);
                hook.armed = point;
                assertThatThrownBy(() -> regexes.computed("repaired", "", Dialect.XPATH, Probe.FREE)).as(what)
                        .isInstanceOf(Caches.Cut.class);
                Caches.straightAfter(regexes, keys(s.prefill()));
                afterTheNextCall(regexes, before, what);
            }
        }
    }

    @Test
    void everyNumberedPointOfAWriteIsReached() throws RegexError {
        Set<Integer> passed = new TreeSet<>();
        for (Scenario s : SCENARIOS) {
            Hook hook = new Hook();
            Regexes regexes = prefilled(s, hook);
            hook.passed.clear();
            s.write().run(regexes);
            assertThat(hook.passed).as(s.name()).containsAll(s.points());
            passed.addAll(hook.passed);
        }
        Hook hook = new Hook();
        Regexes regexes = prefilled(SCENARIOS.getFirst(), hook);
        hook.armed = 5;
        assertThatThrownBy(() -> SCENARIOS.getFirst().write().run(regexes)).isInstanceOf(Caches.Cut.class);
        regexes.bytes();
        passed.addAll(hook.passed);
        assertThat(passed).containsAll(List.of(1, 2, 3, 4, 5, 6, 7, 8, 20, 21, 22, 30, 31, 32, 40, 41));
    }

    @Test
    void arrivalNumbersAreNotGivenTwiceWhenDropsEmptyTheList() throws RegexError {
        for (int point : List.of(30, 31, 32)) {
            String what = "cut at " + point;
            // the byte bound holds one pattern, not one with its automata
            Regexes probe = Caches.make(Caches.limits(64, Long.MAX_VALUE), -1L, null);
            probe.computed(SHAPE, "", Dialect.XPATH, Probe.FREE);
            long bytes = probe.bytes() - 128 + 512;
            Hook hook = new Hook();
            Regexes regexes = Caches.make(Caches.limits(64, bytes), -1L, hook);
            Regex a = regexes.computed(SHAPE, "", Dialect.XPATH, Probe.FREE);
            hook.armed = point;
            assertThatThrownBy(() -> dfa(a)).as(what).isInstanceOf(Caches.Cut.class);
            Caches.straightAfter(regexes, List.of(SHAPE, "b"));
            Regex b = regexes.computed("b", "", Dialect.XPATH, Probe.FREE);
            assertThat(regexes.audit()).as(what).isNull();
            assertThat(regexes.holds(a)).as(what).isFalse();
            assertThat(regexes.holds(b)).as(what).isTrue();
            long counted = regexes.bytes();
            // a part the dropped pattern publishes now changes no count
            RegexRun run = Probe.run();
            run.force = RegexRun.FORCE_LINEAR;
            a.matches("xa123456", run);
            assertThat(a.part(Regex.EXPANDED)).as(what).isNotNull();
            assertThat(regexes.bytes()).as(what).isEqualTo(counted);
            assertThat(regexes.audit()).as(what).isNull();
        }
    }
}
