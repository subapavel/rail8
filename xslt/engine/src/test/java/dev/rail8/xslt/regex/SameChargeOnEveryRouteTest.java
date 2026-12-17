package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * On a pattern that can have automata every public call answers the same and is charged the same fuel on every route:
 * a fresh computed pattern, which the VM answers until it hands over and builds; the same pattern once its automata
 * are built; the automata forced; and the pattern written in the stylesheet, prepared ahead.
 */
class SameChargeOnEveryRouteTest {

    @Test
    void everyRouteChargesTheSame() throws RegexError {
        Random rnd = new Random(ChargeByRuleTest.SEED + 1);
        List<ChargeByRuleTest.P> patterns = ChargeByRuleTest.patterns(rnd, ChargeByRuleTest.PATTERNS);
        for (ChargeByRuleTest.P p : patterns) {
            Regex literal = p.literal();
            for (String text : ChargeByRuleTest.subjects(rnd)) {
                for (Rule.Subject subject : Rule.forms(text)) {
                    String where = "pattern /" + p.source() + "/ subject form " + subject.form() + " \"" + text + "\"";
                    List<Rule.Call> prepared = calls(literal, subject, RegexRun.AUTO);
                    Regex fresh = new Regexes(RegexLimits.defaults()).computed(p.source(), p.flags(), Dialect.XPATH, Probe.FREE);
                    assertThat(calls(fresh, subject, RegexRun.AUTO)).as(where + " fresh").isEqualTo(prepared);
                    Regex built = new Regexes(RegexLimits.defaults()).computed(p.source(), p.flags(), Dialect.XPATH, Probe.FREE);
                    built.matches("", Probe.run(RegexRun.FORCE_DFA));
                    assertThat(built.automata).as(where).isNotNull();
                    assertThat(calls(built, subject, RegexRun.AUTO)).as(where + " built").isEqualTo(prepared);
                    Regex forced = new Regexes(RegexLimits.defaults()).computed(p.source(), p.flags(), Dialect.XPATH, Probe.FREE);
                    assertThat(calls(forced, subject, RegexRun.FORCE_DFA)).as(where + " forced").isEqualTo(prepared);
                }
            }
        }
    }

    @Test
    void aSearchThatGoesStraightToTheUnitEveryMatchBeginsWithChargesTheSame() throws RegexError {
        String[] patterns = {",\\s*", "ab+c", "x(y|z)\\d"};
        String[] texts = {"", ",", "a, b,c ,  d,", "no lead here", "é,\u00a0, \uD83D\uDE00,x", "aabbc abc ab ac",
            "xx xy1 xz2 x", "a".repeat(70_000) + ",  " + "b".repeat(40_000) + "abbc"};
        for (String p : patterns) {
            Regex literal = Probe.literal(p, "", Dialect.XPATH);
            assertThat(literal.automata).as(p).isNotNull();
            for (String text : texts) {
                for (Rule.Subject subject : Rule.forms(text)) {
                    String where = "pattern /" + p + "/ subject form " + subject.form() + " \"" + text + "\"";
                    Regex fresh = new Regexes(RegexLimits.defaults()).computed(p, "", Dialect.XPATH, Probe.FREE);
                    assertThat(calls(literal, subject, RegexRun.AUTO)).as(where)
                            .isEqualTo(calls(fresh, subject, RegexRun.AUTO));
                }
            }
        }
    }

    private static List<Rule.Call> calls(Regex r, Rule.Subject subject, int force) {
        Probe.Counting meter = new Probe.Counting();
        RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
        run.force = force;
        return Rule.calls(r, subject, run, meter, false);
    }
}
