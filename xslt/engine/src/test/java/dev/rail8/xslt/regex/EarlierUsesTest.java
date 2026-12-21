package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * The same calls on one {@code RegexRun} answer the same, end in the same errors and are charged the same fuel per public
 * call, whatever happened to the pattern before: on a fresh cache, after 1, 255, 256 and 10 000 uses by other runs,
 * after the cache dropped the pattern, and while 64 other threads use it. Also whatever scratch memory the run kept from
 * an earlier call.
 */
class EarlierUsesTest {

    private static final String LONG_AB = "ab".repeat(600);

    /** A pattern, its flags, and the subjects it is called on. */
    record Case(String name, String pattern, List<String> subjects) {}

    static final List<Case> CASES = List.of(
            new Case("plain", "([a-z]+)@([a-z]+)\\.com", List.of("me@example.com, x@y.com", "no at", "a".repeat(2_000) + "@b.com")),
            new Case("linear, not plain", "((a*)*)*c", List.of("aaac", "a".repeat(1_000), "xaxc")),
            new Case("only the VM", "(a+)\\1b", List.of("aaaab", "a".repeat(300))),
            new Case("plain, without automata", "([ab]*)a([ab]{10})c(y{0,800})", List.of(LONG_AB + "c", "abbbbbbbbbbbbcyyy", "c")),
            new Case("not plain, without automata", "([ab]*)a([ab]{10})c(y{0,800})(z?)*", List.of(LONG_AB + "cz", "abbbbbbbbbbbbcyyy")),
            new Case("the VM gives up", "(x+x+)+y", List.of("x".repeat(40), "x".repeat(30) + "y")),
            new Case("does not compile", "(a", List.of("a")));

    private static RegexLimits entries(int n) {
        RegexLimits d = RegexLimits.defaults();
        return new RegexLimits(d.patternBytes(), d.nesting(), d.programBytes(), d.dfaStates(), d.dfaBuildWork(),
                d.backtrackSteps(), d.stackBytes(), n, d.cacheBytes(), d.literalDfaBytes());
    }

    /** The calls of a case on {@code regexes}, by one run: each public call's answer, error and fuel. */
    static List<String> sequence(Case c, Regexes regexes, RegexRun run, Probe.Counting meter) {
        List<String> out = new ArrayList<>();
        for (String text : c.subjects()) {
            long before = meter.fuel;
            Regex r;
            try {
                r = regexes.computed(c.pattern(), "", Dialect.XPATH, meter);
            } catch (RegexError e) {
                out.add("compile " + e.kind() + " " + (meter.fuel - before));
                continue;
            }
            out.add("compile " + (meter.fuel - before));
            for (Rule.Subject s : Rule.forms(text)) {
                try {
                    for (Rule.Call call : Rule.calls(r, s, run, meter, false)) {
                        out.add(call.what() + " " + call.answer() + " " + call.fuel());
                    }
                } catch (RegexLimit e) {
                    out.add("limit " + e.detail());
                }
            }
        }
        return out;
    }

    private static List<String> fresh(Case c, Regexes regexes) {
        Probe.Counting meter = new Probe.Counting();
        return sequence(c, regexes, new RegexRun(RegexLimits.defaults(), meter), meter);
    }

    /** {@code times} uses of the case's pattern by runs of their own. */
    private static void use(Case c, Regexes regexes, int times) {
        for (int i = 0; i < times; i++) {
            try {
                Regex r = regexes.computed(c.pattern(), "", Dialect.XPATH, Probe.FREE);
                String text = c.subjects().get(i % c.subjects().size());
                r.matches(i % 2 == 0 ? text : text.substring(0, Math.min(text.length(), 20)), Probe.run());
            } catch (RegexError | RegexLimit e) {
                // the error is part of the use
            }
        }
    }

    @Test
    void earlierUsesChangeNoAnswerAndNoCharge() {
        for (Case c : CASES) {
            List<String> expected = fresh(c, new Regexes(RegexLimits.defaults()));
            for (int times : new int[] {0, 1, 255, 256, 10_000}) {
                Regexes regexes = new Regexes(RegexLimits.defaults());
                use(c, regexes, times);
                assertThat(fresh(c, regexes)).as(c.name() + " after " + times + " uses").isEqualTo(expected);
            }
            Regexes small = new Regexes(entries(1));
            use(c, small, 300);
            use(new Case("other", "other", List.of("x")), small, 1);
            assertThat(fresh(c, small)).as(c.name() + " after the drop").isEqualTo(expected);
        }
    }

    @Test
    void otherThreadsUsingThePatternChangeNoAnswerAndNoCharge() throws Exception {
        for (Case c : CASES) {
            List<String> expected = fresh(c, new Regexes(RegexLimits.defaults()));
            Regexes regexes = new Regexes(RegexLimits.defaults());
            AtomicBoolean done = new AtomicBoolean();
            List<String> got;
            // Platform threads: each user loops until the main thread is done, and a virtual thread that loops without
            // blocking keeps its carrier. Were they virtual, the users whose calls no longer need the claim could fill
            // every carrier, while the virtual thread woken to take the claim next waits for a carrier and the main
            // thread waits behind it: no thread would ever end.
            try (ExecutorService pool = Executors.newThreadPerTaskExecutor(Thread.ofPlatform().factory())) {
                for (int t = 0; t < 64; t++) {
                    pool.submit(() -> {
                        while (!done.get()) use(c, regexes, 1);
                    });
                }
                try {
                    got = fresh(c, regexes);
                } finally {
                    // the users stop even when the main thread's calls throw, so the pool can close
                    done.set(true);
                }
            }
            assertThat(got).as(c.name() + " with 64 threads").isEqualTo(expected);
        }
    }

    @Test
    void theMemoryARunKeptChangesNoCharge() {
        for (Case c : CASES) {
            List<String> expected = fresh(c, new Regexes(RegexLimits.defaults()));
            for (Case before : CASES) {
                Regexes regexes = new Regexes(RegexLimits.defaults());
                Probe.Counting meter = new Probe.Counting();
                RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
                // an earlier call on the same run leaves it holding what that call needed
                sequence(before, regexes, run, meter);
                assertThat(sequence(c, regexes, run, meter)).as(c.name() + " after " + before.name()).isEqualTo(expected);
            }
        }
    }
}
