package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * For every fuel budget, a meter that throws once the budget is passed throws in the same public call on every route of
 * a pattern that can have automata: prepared in the stylesheet, computed fresh, computed after its automata were built,
 * with the automata forced, and computed after 300 uses by other runs. That call is the one in which the charges of the
 * rule first pass the budget.
 */
class SameLimitCallTest {

    /**
     * The calls of one subject, in every form: {@code matches}, then a walk without groups and one with them. Returns the
     * index of the public call in which the meter threw, or the number of calls when it never did.
     */
    private static int calls(Regex r, String text, RegexRun run) {
        int index = 0;
        try {
            for (Rule.Subject s : Rule.forms(text)) {
                index++;
                s.matches(r, run);
                for (boolean groups : new boolean[] {false, true}) {
                    index++;
                    Scan scan = s.scan(r, groups, run);
                    while (true) {
                        index++;
                        if (!scan.next()) break;
                    }
                }
            }
        } catch (Probe.Stop stop) {
            return index;
        }
        return index;
    }

    private static Regex computed(ChargeByRuleTest.P p) throws RegexError {
        return new Regexes(RegexLimits.defaults()).computed(p.source(), p.flags(), Dialect.XPATH, Probe.FREE);
    }

    @Test
    void theMeterThrowsInTheSameCallOnEveryRoute() throws RegexError {
        Random rnd = new Random(ChargeByRuleTest.SEED + 2);
        List<ChargeByRuleTest.P> patterns = ChargeByRuleTest.patterns(rnd, 60);
        long budgets = 0;
        for (ChargeByRuleTest.P p : patterns) {
            List<String> subjects = List.of(AgreementPropertyTest.subject(rnd, 12), AgreementPropertyTest.subject(rnd, 120));
            for (String text : subjects) {
                Probe.Counting all = new Probe.Counting();
                int count = calls(p.literal(), text, new RegexRun(RegexLimits.defaults(), all));
                // each call's fuel by the rule, held to it call by call
                List<Long> rule = new ArrayList<>();
                for (Rule.Subject s : Rule.forms(text)) {
                    Probe.Counting meter = new Probe.Counting();
                    for (Rule.Call c : Rule.calls(p.literal(), s, new RegexRun(RegexLimits.defaults(), meter), meter, true)) {
                        rule.add(c.fuel());
                    }
                }
                assertThat(rule).hasSize(count);
                Regexes regexes = new Regexes(RegexLimits.defaults());
                for (int i = 0; i < 300; i++) {
                    regexes.computed(p.source(), p.flags(), Dialect.XPATH, Probe.FREE).matches(text, Probe.run());
                }
                Regex used = regexes.computed(p.source(), p.flags(), Dialect.XPATH, Probe.FREE);
                for (long budget = 0; budget <= all.fuel; budget++) {
                    List<Integer> at = new ArrayList<>();
                    for (int route = 0; route < 5; route++) {
                        Regex r = switch (route) {
                            case 0 -> p.literal();
                            case 1, 3 -> computed(p);
                            case 2 -> {
                                Regex b = computed(p);
                                b.matches("", Probe.run(RegexRun.FORCE_DFA));
                                yield b;
                            }
                            default -> used;
                        };
                        Probe.Counting meter = new Probe.Counting();
                        meter.fuelLimit = budget;
                        RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
                        if (route == 3) run.force = RegexRun.FORCE_DFA;
                        at.add(calls(r, text, run));
                    }
                    assertThat(at).as("pattern /" + p.source() + "/ flags " + p.flags() + " on \"" + text + "\", budget "
                            + budget + " of " + all.fuel).containsOnly(at.getFirst());
                    // the call in which the rule's charges first pass the budget
                    int expected = count;
                    long sum = 0;
                    for (int i = 0; i < rule.size(); i++) {
                        sum += rule.get(i);
                        if (sum > budget) {
                            expected = i + 1;
                            break;
                        }
                    }
                    assertThat(at.getFirst()).as("the call that passes budget " + budget).isEqualTo(expected);
                    budgets++;
                }
            }
        }
        assertThat(budgets).isGreaterThan(1_000);
    }
}
