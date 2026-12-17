package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Fuel ends a long {@code next()}: with each matcher forced, on subjects of at least twenty chunks in each form, under a
 * meter that throws once the fuel passed from the start of the {@code next()} is over a budget, the call ends with the
 * furthest position it noted at most 8 × (budget + 1) + 131 072 units beyond where it started, 327 680 for the
 * automata on bytes that are not ASCII. With groups asked for on a match of several chunks, a budget that the call's
 * count reaches before the groups' last chunk ends the call before the linear matcher runs for the groups.
 */
class FuelEndsALongNextTest {

    private static final int UNITS = (int) (20 * Work.CHUNK);
    private static final int BUDGETS = 40;

    /** A meter that throws once more than {@link #budget} fuel has been passed since it was armed. */
    private static final class Budget implements Meter {
        boolean armed;
        long budget;
        long passed;

        @Override
        public void charge(long units) {
            if (!armed) return;
            passed += units;
            if (passed > budget) throw new Probe.Stop();
        }
    }

    /** The subject: {@code unit} repeated to at least twenty chunks in every form, then {@code tail}. */
    private static String subject(String unit, String tail) {
        return unit.repeat(UNITS) + tail;
    }

    /** What the {@code next()} from the start did: the fuel it was charged, or -1 when the budget ended it. */
    private record Next(long fuel, int reach, long pikeGroups, boolean stopped) {}

    private static Next next(Regex r, Rule.Subject s, boolean groups, int force, long budget) {
        Budget meter = new Budget();
        RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
        run.force = force;
        Scan scan = s.scan(r, groups, run);
        long pike = run.pikeGroups;
        meter.budget = budget;
        meter.armed = true;
        try {
            scan.next();
            return new Next(meter.passed, run.reach, run.pikeGroups - pike, false);
        } catch (Probe.Stop end) {
            return new Next(meter.passed, run.reach, run.pikeGroups - pike, true);
        }
    }

    /** Budgets from 0 to {@code to}: its ends and {@link #BUDGETS} drawn between. */
    private static TreeSet<Long> budgets(Random rnd, long from, long to) {
        TreeSet<Long> out = new TreeSet<>(List.of(from, from + 1, to - 1, to));
        for (int i = 0; i < BUDGETS; i++) out.add(from + (long) (rnd.nextDouble() * (to - from)));
        out.removeIf(b -> b < from || b > to);
        return out;
    }

    private static Regex compiled(String pattern) throws RegexError {
        Regex r = Probe.computed(pattern, "", Dialect.XPATH);
        // the automata are built before the measured calls, as free work
        RegexRun warm = Probe.run();
        warm.force = RegexRun.FORCE_DFA;
        r.matches("ab1", warm);
        return r;
    }

    @Test
    void theBudgetEndsTheCallWithinTheBound() throws RegexError {
        Random rnd = new Random(20_261_217L);
        List<String> seen = new ArrayList<>();
        for (String pattern : List.of("[0-9]", "[^0-9]+1")) {
            Regex r = compiled(pattern);
            for (String unit : List.of("a", "\u00e9", "\ud834\udd1e")) {
                for (Rule.Subject s : Rule.forms(subject(unit, pattern.equals("[0-9]") ? "" : "1"))) {
                    for (int force : new int[] {RegexRun.FORCE_VM, RegexRun.FORCE_LINEAR, RegexRun.FORCE_DFA}) {
                        String what = pattern + " " + unit + " form " + s.form() + " force " + force;
                        long amount = next(r, s, false, force, Long.MAX_VALUE).fuel();
                        long slack = force == RegexRun.FORCE_DFA && s.form() == 1 && !unit.equals("a") ? 327_680 : 131_072;
                        for (long budget : budgets(rnd, 0, amount - 1)) {
                            Next n = next(r, s, false, force, budget);
                            assertThat(n.stopped()).as(what + " budget " + budget).isTrue();
                            assertThat((long) n.reach() - s.base()).as(what + " budget " + budget)
                                    .isLessThanOrEqualTo(8 * (budget + 1) + slack);
                        }
                        seen.add(what);
                    }
                }
            }
        }
        assertThat(seen).hasSize(2 * 7 * 3);
    }

    @Test
    void theGroupsPartEndsTheCallBeforeTheLinearMatcherRunsForTheGroups() throws RegexError {
        Random rnd = new Random(20_261_218L);
        // linear but not plain, so the groups of what the automata located are the linear matcher's
        Regex r = compiled("([^0-9]+)(?:x?)*1");
        assertThat(r.kind).isEqualTo(Regex.LINEAR);
        for (String unit : List.of("a", "\u00e9")) {
            for (Rule.Subject s : Rule.forms(subject(unit, "1"))) {
                String what = unit + " form " + s.form();
                RegexRun model = s.model();
                int p = model.base;
                long stop = Rule.stop(r, model, p) - p;
                long e = model.end - p;
                long toStop = 16 + stop;
                long all = toStop + 4 + e;
                assertThat(next(r, s, true, RegexRun.AUTO, Long.MAX_VALUE).pikeGroups()).as(what).isOne();
                long from = (toStop + 7) / 8;
                long to = (all - Work.CHUNK) / 8 - 2;
                assertThat(to).as(what).isGreaterThan(from + 1000);
                for (long budget : budgets(rnd, from, to)) {
                    Next n = next(r, s, true, RegexRun.AUTO, budget);
                    assertThat(n.stopped()).as(what + " budget " + budget).isTrue();
                    assertThat(n.pikeGroups()).as(what + " budget " + budget).isZero();
                }
            }
        }
    }
}
