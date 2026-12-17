package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A named case for each way a {@code next()} ends, charged the rule's amount to the unit in every form of its subject:
 * 16 where the literal every match contains is absent, with the search; 16 where the pattern is start-anchored and the
 * walk is beyond the start; 16 and the units to the end with no match; 16 and the units to the stop for a match, and 4
 * and the match's units for its groups; 16 on a walk that has ended; and the sum worked out in {@code long} for a
 * subject whose end is within 16 units of the largest {@code int}.
 */
class NextWaysOutTest {

    /**
     * The work of each {@code next()} of a walk over {@code s}, {@code calls} of them, the walk's end included, without
     * the linear matcher's own count, which the rule adds where it ran.
     */
    private static List<Long> work(Regex r, Rule.Subject s, boolean groups, int force, int calls) {
        RegexRun run = new RegexRun(RegexLimits.defaults(), Probe.FREE);
        run.force = force;
        Scan scan = s.scan(r, groups, run);
        List<Long> out = new ArrayList<>();
        for (int i = 0; i < calls; i++) {
            long before = run.work.total;
            long linear = run.pikeCharged;
            scan.next();
            out.add(run.work.total - before - (run.pikeCharged - linear));
        }
        return out;
    }

    /** The forces under which a call on {@code r} runs: each matcher it has. */
    private static int[] forces(Regex r) {
        return Rule.canHaveAutomata(r)
                ? new int[] {RegexRun.AUTO, RegexRun.FORCE_VM, RegexRun.FORCE_LINEAR, RegexRun.FORCE_DFA}
                : new int[] {RegexRun.AUTO, RegexRun.FORCE_VM, RegexRun.FORCE_LINEAR};
    }

    @Test
    void theLiteralIsAbsent() throws RegexError {
        Regex r = Probe.literal("[a-z]*needle", "", Dialect.XPATH);
        String text = "a".repeat(300);
        for (Rule.Subject s : Rule.forms(text)) {
            RegexRun model = s.model();
            long search = Rule.search(r, model, model.base);
            assertThat(search).isEqualTo((300 + 7) / 8);
            for (int force : forces(r)) {
                assertThat(work(r, s, false, force, 1)).as("form " + s.form() + " force " + force)
                        .containsExactly(Regex.NEXT + search);
            }
        }
    }

    @Test
    void theWalkIsBeyondTheStartOfAStartAnchoredPattern() throws RegexError {
        Regex r = Probe.literal("^ab", "", Dialect.XPATH);
        for (Rule.Subject s : Rule.forms("abab")) {
            RegexRun model = s.model();
            int stop = Rule.stop(r, model, model.base) - model.base;
            for (int force : forces(r)) {
                assertThat(work(r, s, false, force, 2)).as("form " + s.form() + " force " + force)
                        .containsExactly(Regex.NEXT + stop, Regex.NEXT);
            }
        }
    }

    @Test
    void noMatch() throws RegexError {
        Regex r = Probe.literal("[0-9]+x", "", Dialect.XPATH);
        for (Rule.Subject s : Rule.forms("abc\u00e9d")) {
            int units = s.end() - s.base();
            for (int force : forces(r)) {
                assertThat(work(r, s, false, force, 1)).as("form " + s.form() + " force " + force)
                        .containsExactly(Regex.NEXT + units);
            }
        }
    }

    @Test
    void aMatchWithoutGroupsAndWithThem() throws RegexError {
        Regex r = Probe.literal("(b+)c", "", Dialect.XPATH);
        for (Rule.Subject s : Rule.forms("aabbbcd")) {
            RegexRun model = s.model();
            int p = model.base;
            long stop = Rule.stop(r, model, p) - p;
            long match = 4;
            for (int force : forces(r)) {
                String what = "form " + s.form() + " force " + force;
                assertThat(work(r, s, false, force, 1)).as(what).containsExactly(Regex.NEXT + stop);
                assertThat(work(r, s, true, force, 1)).as(what + " groups").containsExactly(Regex.NEXT + stop + 4 + match);
            }
        }
    }

    @Test
    void aWalkThatHasEnded() throws RegexError {
        Regex r = Probe.literal("[0-9]", "", Dialect.XPATH);
        for (Rule.Subject s : Rule.forms("ab")) {
            int units = s.end() - s.base();
            for (int force : forces(r)) {
                assertThat(work(r, s, false, force, 3)).as("form " + s.form() + " force " + force)
                        .containsExactly(Regex.NEXT + units, Regex.NEXT, Regex.NEXT);
            }
        }
    }

    @Test
    void aSubjectWhoseEndIsWithin16UnitsOfTheLargestInt() {
        int end = Integer.MAX_VALUE - 8;
        // little counted: the call owes the whole subject
        assertThat(Regex.owed(0, end)).isEqualTo(16L + end);
        assertThat(Regex.owed(0, Integer.MAX_VALUE)).isEqualTo(16L + Integer.MAX_VALUE);
        assertThat(Regex.owed(3, Integer.MAX_VALUE - 15)).isEqualTo((long) Integer.MAX_VALUE - 2);
        assertThat(Regex.owed(end - 4, end)).isEqualTo(20);
        assertThat(Regex.owed(0, end)).isPositive();
    }
}
