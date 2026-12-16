package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * What the charge bounds, by the package's counters: in every {@code matches} call and every walk on a linear pattern
 * the VM counts at most 16 × the work charged so far + 8 192; for the groups of one match at most 16 × its units + 64
 * before the linear matcher takes over, and the unit at which it looks; the automata read at most twice the work
 * charged; the search for the literal compares at most 128 units for each unit of work it is charged.
 */
class WorkBoundsTest {

    private static final long SLACK = 8_192;

    /** Random linear patterns, with automata or without. */
    private static List<String> patterns(Random rnd, int count) {
        List<String> out = new ArrayList<>();
        for (int i = 0; out.size() < count && i < 50 * count; i++) {
            String p = new AgreementPropertyTest.Gen(rnd).regExp(0);
            try {
                if (Probe.literal(p, "", Dialect.XPATH).kind != Regex.NONLINEAR) out.add(p);
            } catch (RegexError e) {
                // not a pattern
            }
        }
        return out;
    }

    /** {@code matches} and two walks, each call held to the bounds. */
    private static void bounded(Regex r, Rule.Subject subject, String where) {
        RegexRun run = new RegexRun(RegexLimits.defaults(), Probe.FREE);
        RegexRun model = subject.model();
        boolean automata = r.literal && r.automata != null && r.automata.forward() != null;
        long work = run.work.total;
        long free = run.free.total;
        long compared = run.compared;
        subject.matches(r, run);
        long charged = run.work.total - work;
        assertThat(run.used).as(where + " matches: the VM").isLessThanOrEqualTo(16 * charged + SLACK);
        if (automata) assertThat(run.free.total - free).as(where + " matches: the automata").isLessThanOrEqualTo(2 * charged);
        long search = Rule.search(r, model, model.base);
        if (search >= 0) assertThat(run.compared - compared).as(where + " matches: the search").isLessThanOrEqualTo(128 * search);
        for (boolean groups : new boolean[] {false, true}) {
            long walkWork = run.work.total;
            Scan s = subject.scan(r, groups, run);
            boolean first = true;
            while (true) {
                int p = s.pos;
                work = run.work.total;
                free = run.free.total;
                compared = run.compared;
                boolean found = s.next();
                charged = run.work.total - work;
                String call = where + " walk " + (groups ? "with" : "without") + " groups, next from " + p;
                assertThat(s.vmUsed).as(call + ": the VM").isLessThanOrEqualTo(16 * (run.work.total - walkWork) + SLACK);
                if (automata && !groups) assertThat(run.free.total - free).as(call + ": the automata").isLessThanOrEqualTo(2 * charged);
                if (first) {
                    search = Rule.search(r, model, p);
                    if (search >= 0) assertThat(run.compared - compared).as(call + ": the search").isLessThanOrEqualTo(128 * search);
                }
                if (found && groups && automata && r.kind == Regex.PLAIN && r.groupCount() > 0) {
                    long units = (long) s.end() - s.start();
                    assertThat(run.used).as(call + ": the groups").isLessThanOrEqualTo(16 * units + 64 + 1);
                }
                first = false;
                if (!found) break;
            }
        }
    }

    @Test
    void everyCallStaysWithinWhatItIsCharged() throws RegexError {
        Random rnd = new Random(ChargeByRuleTest.SEED + 3);
        for (String p : patterns(rnd, 300)) {
            Regex literal = Probe.literal(p, "", Dialect.XPATH);
            for (String text : ChargeByRuleTest.subjects(rnd)) {
                for (Rule.Subject subject : Rule.forms(text)) {
                    String where = "/" + p + "/ form " + subject.form() + " \"" + text + "\"";
                    bounded(literal, subject, where + " literal");
                    bounded(Probe.computed(p, "", Dialect.XPATH), subject, where + " computed");
                }
            }
        }
    }

    @Test
    void aWalkLeftAfterItsFirstMatchStaysWithinWhatItWasCharged() throws RegexError {
        // the first positions cost the VM a great deal and are read little; the first match follows them, and the walk
        // is left there, far from the subject's end, which is short enough to leave the pattern unbuilt until the VM
        // gives up
        String subject = "x".repeat(28) + "z" + "xxy" + "a".repeat(5_000);
        Regex r = Probe.computed("(x+x+)+y", "", Dialect.XPATH);
        for (boolean groups : new boolean[] {false, true}) {
            RegexRun run = Probe.run();
            Scan s = r.scan(subject, groups, run);
            assertThat(s.next()).isTrue();
            assertThat(s.start()).isEqualTo(29);
            assertThat(r.builds.get()).as("the VM gave up and the automata answered").isOne();
            assertThat(s.vmUsed).isLessThanOrEqualTo(16 * run.work.total + SLACK);
        }
    }

    @Test
    void theGroupsOfAMatchStayWithinTheirAllowance() throws RegexError {
        // the automata locate the match; the VM's attempt from its start fails its first alternative at great cost
        String subject = "x".repeat(25) + "y";
        Regex r = Probe.literal("((x+x+)+z|x+)y", "", Dialect.XPATH);
        RegexRun run = Probe.run();
        Scan s = r.scan(subject, true, run);
        assertThat(s.next()).isTrue();
        assertThat(s.end()).isEqualTo(26);
        assertThat(run.pikeGroups).isOne();
        assertThat(run.used).isLessThanOrEqualTo(16 * 26 + 64 + 1);
    }

    @Test
    void theSearchForTheLiteralOfALongRunComparesSixteenUnitsAtAPosition() throws RegexError {
        String pattern = "a".repeat(30_000) + "z" + "a".repeat(29_999);
        Regex r = Probe.literal(pattern, "", Dialect.XPATH);
        assertThat(r.required().text).hasSize(Literal.LONGEST);
        for (Rule.Subject subject : Rule.forms("a".repeat(5_000))) {
            RegexRun run = Probe.run();
            assertThat(subject.matches(r, run)).isFalse();
            RegexRun model = subject.model();
            long search = Rule.search(r, model, model.base);
            assertThat(run.compared).as("form " + subject.form()).isPositive().isLessThanOrEqualTo(128 * search);
        }
    }
}
