package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

/**
 * 64 threads ask for the same and for different patterns while the index doubles, patterns are dropped and parts are
 * published: every answer is right, the cache holds one pattern per key, and its audit passes at the end. Two threads
 * that miss together end with one cached pattern.
 */
class ConcurrentCacheTest {

    @Test
    void manyThreadsAskingForTheSameAndDifferentPatterns() throws Exception {
        Regexes regexes = new Regexes(Caches.limits(48, RegexLimits.defaults().cacheBytes()));
        List<Callable<String>> calls = new ArrayList<>();
        for (int t = 0; t < 64; t++) {
            int k = t;
            calls.add(() -> {
                StringBuilder out = new StringBuilder();
                for (int i = 0; i < 300; i++) {
                    RegexRun run = Probe.run();
                    // a third of the calls build automata or the expanded program, which publishes them
                    run.force = i % 3 == 0 ? RegexRun.FORCE_DFA : i % 3 == 1 ? RegexRun.FORCE_LINEAR : RegexRun.AUTO;
                    String p = i % 2 == 0 ? "([a-z]+)-(\\d+)" : "x" + ((i * 7 + k) % 80) + "y|[a-z]+-\\d+";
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
        assertThat(results).allMatch("1".repeat(300)::equals);
        assertThat(regexes.audit()).isNull();
        Set<String> keys = new HashSet<>();
        for (Regex r : regexes.list()) assertThat(keys.add(r.pattern)).as("one pattern per key").isTrue();
        assertThat(regexes.cached()).isLessThanOrEqualTo(48);
    }

    @Test
    void twoThreadsThatMissTogetherEndWithOneCachedPattern() throws Exception {
        for (int round = 0; round < 20; round++) {
            Regexes regexes = new Regexes(RegexLimits.defaults());
            // each meter holds the compile's first call until the other thread compiles too
            CyclicBarrier both = new CyclicBarrier(2);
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
                    got.add(pool.submit(() -> regexes.computed("(a|b)*c" + 0, "", Dialect.XPATH, meter)));
                }
                assertThat(got.get(0).get()).isSameAs(got.get(1).get());
            }
            assertThat(regexes.cached()).isOne();
            assertThat(regexes.audit()).isNull();
        }
    }
}
