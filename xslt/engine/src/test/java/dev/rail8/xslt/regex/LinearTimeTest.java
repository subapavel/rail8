package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Patterns without a back-reference whose expanded size fits: on a subject where they find nothing, the work every
 * matcher does is linear in the subject, and the fuel is the rule's amount, the same cold and prepared.
 */
class LinearTimeTest {

    /** The most work the package's counters may see per unit of the subject, past a fixed part. */
    private static final long PER_UNIT = 64;

    private static void linear(String pattern, char head, char fill) throws RegexError {
        for (int n : new int[] {10_000, 100_000, 1_000_000}) {
            String text = head + String.valueOf(fill).repeat(n - 1);
            for (Rule.Subject form : Rule.forms(text)) {
                List<List<Long>> fuel = new ArrayList<>();
                for (boolean prepared : new boolean[] {false, true}) {
                    Regexes regexes = new Regexes(RegexLimits.defaults());
                    Regex r = prepared ? regexes.literal(pattern, "", Dialect.XPATH, Probe.FREE)
                            : regexes.computed(pattern, "", Dialect.XPATH, Probe.FREE);
                    Probe.Counting meter = new Probe.Counting();
                    RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
                    String what = pattern + " on " + n + " form " + form.form() + (prepared ? " prepared" : " cold");
                    // each call is charged as the rule says; none finds a match and the linear matcher never runs
                    List<Rule.Call> calls = Rule.calls(r, form, run, meter, true);
                    List<Long> charged = new ArrayList<>();
                    for (Rule.Call c : calls) {
                        assertThat(c.answer()).as(what).isIn("false", "");
                        assertThat(c.linear()).as(what).isZero();
                        charged.add(c.fuel());
                    }
                    fuel.add(charged);
                    assertThat(run.work.total + run.free.total).as(what)
                            .isLessThanOrEqualTo(PER_UNIT * n + 4 * RegexLimits.defaults().dfaBuildWork() + 65_536);
                }
                assertThat(fuel.get(0)).as(pattern + " on " + n).isEqualTo(fuel.get(1));
            }
        }
    }

    @Test
    void nestedLoopsWithoutABackReference() throws RegexError {
        // the literal every match contains stands at the start, so the matchers read the rest
        linear("((a*)*)*c[0-9]", 'c', 'a');
    }

    @Test
    void aSearchThatNeverMatches() throws RegexError {
        linear("([A-Z]+)-([0-9]+)", '-', 'A');
    }

    @Test
    void aScanThatReadsToTheEndForEveryMatchIsChargedForAllItReads() throws RegexError {
        int n = 100_000;
        String subject = "a".repeat(n);
        long limit = 1_000_000;
        Probe.Counting meter = new Probe.Counting();
        meter.fuelLimit = limit;
        Regex r = Probe.literal("[a-z]+@|[a-z]", "", Dialect.XPATH);
        RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
        Scan s = r.scan(subject, false, run);
        long[] read = {0};
        int[] found = {0};
        assertThatThrownBy(() -> {
            while (s.next()) {
                assertThat(s.start()).isEqualTo(found[0]);
                read[0] += n - s.start();
                found[0]++;
            }
        }).isInstanceOf(Probe.Stop.class);
        assertThat(found[0]).isPositive().isLessThan(n);
        assertThat(meter.fuel * 8).isGreaterThanOrEqualTo(read[0]);
        assertThat(meter.fuel).isLessThanOrEqualTo(limit + Work.CHUNK / 8);
    }
}
