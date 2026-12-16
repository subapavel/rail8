package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Every call on a pattern that can have automata is charged by the rule: {@code matches} 64 and the subject's units, a
 * {@code scan} 64, a {@code next()} 16 and the units to where the paths of the pattern stop (to the end without a match),
 * 4 and the match's units for its groups, the search for the literal by its positions, and the linear matcher's count
 * where it took groups. The stop comes from a slow model of the paths. Random patterns, with a leading {@code ^}, a
 * trailing {@code $} and the flags {@code i}, {@code s} and {@code x}, on subjects of up to 600 units as a String, as
 * ASCII bytes and as UTF-8 with characters of two, three and four bytes.
 */
class ChargeByRuleTest {

    static final long SEED = Long.getLong("regex.seed", 20_261_216L);
    static final int PATTERNS = Integer.getInteger("regex.patterns", 600);
    private static final String[] FLAGS = {"", "i", "s", "x", "is", "isx"};

    /** A pattern, its flags, and the pattern compiled as one written in the stylesheet. */
    record P(String source, String flags, Regex literal) {}

    /** Random patterns that can have automata. */
    static List<P> patterns(Random rnd, int count) {
        List<P> out = new ArrayList<>();
        for (int i = 0; out.size() < count && i < 50 * count; i++) {
            String pattern = (rnd.nextInt(4) == 0 ? "^" : "") + new AgreementPropertyTest.Gen(rnd).regExp(0)
                    + (rnd.nextInt(4) == 0 ? "$" : "");
            String flags = FLAGS[rnd.nextInt(FLAGS.length)];
            try {
                Regex r = Probe.literal(pattern, flags, Dialect.XPATH);
                if (r.kind != Regex.NONLINEAR && Rule.canHaveAutomata(r)) out.add(new P(pattern, flags, r));
            } catch (RegexError e) {
                // not a pattern
            }
        }
        return out;
    }

    /** Subjects: short ones, ones of up to 600 units over the whole alphabet, and ASCII ones. */
    static List<String> subjects(Random rnd) {
        List<String> out = new ArrayList<>();
        out.add(AgreementPropertyTest.subject(rnd, 12));
        out.add(AgreementPropertyTest.subject(rnd, 600));
        StringBuilder ascii = new StringBuilder();
        int n = rnd.nextInt(600);
        for (int i = 0; i < n; i++) ascii.append("abA\n0 ".charAt(rnd.nextInt(6)));
        out.add(ascii.toString());
        return out;
    }

    @Test
    void everyCallIsChargedByTheRule() {
        Random rnd = new Random(SEED);
        List<P> patterns = patterns(rnd, PATTERNS);
        assertThat(patterns).hasSizeGreaterThan(PATTERNS * 9 / 10);
        long calls = 0;
        for (P pt : patterns) {
            Regex r = pt.literal();
            for (String text : subjects(rnd)) {
                for (Rule.Subject subject : Rule.forms(text)) {
                    Probe.Counting meter = new Probe.Counting();
                    RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
                    try {
                        calls += Rule.calls(r, subject, run, meter, true).size();
                    } catch (AssertionError e) {
                        throw new AssertionError("pattern /" + pt.source() + "/ flags " + pt.flags() + " subject form " + subject.form() + " \""
                                + subject.text() + "\": " + e.getMessage(), e);
                    }
                }
            }
        }
        assertThat(calls).isGreaterThan(10L * PATTERNS);
    }
}
