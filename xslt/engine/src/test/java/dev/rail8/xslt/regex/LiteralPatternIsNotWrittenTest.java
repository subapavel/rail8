package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

/**
 * A literal pattern is prepared in full when it is compiled: calls of every kind, on every matcher, then write nothing
 * to it (its automata, its expanded program, the literal every match contains, its uses) and report no bytes, and a
 * thread that holds the pattern's locks does not hold a call up.
 */
class LiteralPatternIsNotWrittenTest {

    private static final String[] PATTERNS = {"([a-z]+)@([a-z]+)\\.com", "(a|b)+c", "x[0-9]{2,5}y", "(x)\\1y",
        "^(x)[a-z]*\\1y", "[a-z]*a(?:[a-z]|[a-z]|[a-z]|[a-z]){8}(?:x?)*", "(?:a*)*c", "\\p{Lu}+-([0-9]+)"};

    private static final String[] SUBJECTS = {"", "ab@cd.com xxy x123y aac", "xx" + "q".repeat(70_000) + "ab@cd.com",
        "\u4E2D-" + "abab".repeat(20_000) + "c ZZ-12 xxy", "A-1 ".repeat(5_000) + "x" + "a".repeat(12) + "xy"};

    private static RegexLimits room(long literalDfaBytes) {
        RegexLimits d = RegexLimits.defaults();
        return new RegexLimits(d.patternBytes(), d.nesting(), d.programBytes(), d.dfaStates(), d.dfaBuildWork(),
                d.backtrackSteps(), d.stackBytes(), d.cacheEntries(), d.cacheBytes(), literalDfaBytes);
    }

    private static Object field(Object o, String name) {
        try {
            Field f = o.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(o);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** What a call could write to the pattern: the identity of each part, its uses, its build state and counts. */
    private static List<Object> state(Regex r) {
        List<Object> out = new ArrayList<>();
        for (String name : List.of("required", "expanded", "automata", "uses")) {
            Object v = field(r, name);
            out.add(v == null ? "null" : v instanceof Number ? v : System.identityHashCode(v));
        }
        out.add(field(r, "building").toString());
        out.add(r.builds.get());
        out.add(r.waits.get());
        return out;
    }

    /** Matches, and walks with and without groups, of every subject in every form on every matcher. */
    private static void callEveryWay(Regex r) {
        for (int force : new int[] {0, RegexRun.FORCE_VM, RegexRun.FORCE_DFA, RegexRun.FORCE_LINEAR}) {
            // each matcher where the pattern has it
            if (force == RegexRun.FORCE_VM && r.code == null) continue;
            if (force == RegexRun.FORCE_DFA && !Rule.canHaveAutomata(r)) continue;
            for (String text : SUBJECTS) {
                for (Rule.Subject subject : Rule.forms(text)) {
                    RegexRun run = new RegexRun(r.limits, Probe.FREE);
                    run.force = force;
                    try {
                        subject.matches(r, run);
                        for (boolean groups : new boolean[] {false, true}) {
                            Scan s = subject.scan(r, groups, run);
                            for (int k = 0; k < 2_000 && s.next(); k++) {
                                if (groups) s.start(r.groupCount());
                            }
                        }
                    } catch (RegexLimit e) {
                        // a matcher forced past its bounds ends the call; what matters is what it left behind
                    }
                }
            }
        }
    }

    @Test
    void callsOfEveryKindLeaveTheStateAsPreparationLeftIt() throws Exception {
        for (long bytes : new long[] {1, 4_096, RegexLimits.defaults().literalDfaBytes()}) {
            Regexes regexes = new Regexes(room(bytes));
            for (String p : PATTERNS) {
                Regex r = regexes.literal(p, "", Dialect.XPATH, Probe.FREE);
                List<Object> prepared = state(r);
                long reported = regexes.bytes();
                Object claim = field(r, "claim");
                Object gate = claim == null ? new Object() : claim;
                // another thread holds the pattern's monitor, its build gate and its owner's monitor throughout
                CountDownLatch held = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(1);
                Thread holder = Thread.ofPlatform().start(() -> {
                    synchronized (r) {
                        synchronized (gate) {
                            synchronized (regexes) {
                                held.countDown();
                                try {
                                    done.await();
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                        }
                    }
                });
                held.await();
                try {
                    assertTimeoutPreemptively(Duration.ofMinutes(2), () -> callEveryWay(r), p);
                } finally {
                    done.countDown();
                    holder.join();
                }
                assertThat(state(r)).as(p + " room " + bytes).isEqualTo(prepared);
                assertThat(regexes.bytes()).as(p).isEqualTo(reported);
            }
        }
    }
}
