package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A call that builds a pattern's automata or its expanded program is charged what the same call is charged when it finds
 * them built: the call that reaches the threshold of uses, a call on which the VM gives up, the first call of a linear
 * pattern that is not plain, and a call whose linear matcher needs the expanded program. Two builds of one pattern give
 * equal automata, or both none.
 */
class PreparationChargeTest {

    private static Regex computed(String pattern) throws RegexError {
        return new Regexes(RegexLimits.defaults()).computed(pattern, "", Dialect.XPATH, Probe.FREE);
    }

    /** The fuel of each call: {@code matches} and a walk with groups on every subject, {@code times} over. */
    private static List<Long> fuel(Regex r, List<String> subjects, int times, int force) {
        List<Long> out = new ArrayList<>();
        for (int i = 0; i < times; i++) {
            for (String text : subjects) {
                Probe.Counting meter = new Probe.Counting();
                RegexRun run = new RegexRun(RegexLimits.defaults(), meter);
                run.force = force;
                r.matches(text, run);
                out.add(meter.fuel);
                Scan s = r.scan(text, true, run);
                while (s.next()) out.add(meter.fuel);
                out.add(meter.fuel);
            }
        }
        return out;
    }

    /** The calls on a fresh computed pattern, which build what they need, against the same calls once all is built. */
    private static void sameAsBuilt(String pattern, List<String> subjects, int times, int force) throws RegexError {
        List<Long> building = fuel(computed(pattern), subjects, times, force);
        Regex built = computed(pattern);
        fuel(built, subjects, times, force);
        assertThat(fuel(built, subjects, times, force)).as(pattern).isEqualTo(building);
    }

    @Test
    void theCallThatReachesTheThresholdIsChargedAsOneThatFindsTheAutomata() throws RegexError {
        Regex r = computed("([a-z]+)@([a-z]+)\\.com");
        sameAsBuilt("([a-z]+)@([a-z]+)\\.com", List.of("me@example.com", "nothing here"), Regex.BUILD_AT, RegexRun.AUTO);
        assertThat(r.builds.get()).isZero();
        fuel(r, List.of("me@example.com", "nothing here"), Regex.BUILD_AT, RegexRun.AUTO);
        assertThat(r.builds.get()).isOne();
    }

    @Test
    void aCallOnWhichTheVmGivesUpIsChargedAsOneThatFindsTheAutomata() throws RegexError {
        String pattern = "(x+x+)+y";
        List<String> subjects = List.of("x".repeat(60), "x".repeat(30) + "y");
        Regex r = computed(pattern);
        fuel(r, subjects.subList(0, 1), 1, RegexRun.AUTO);
        assertThat(r.builds.get()).as("the VM gave up and the call built the automata").isOne();
        sameAsBuilt(pattern, subjects, 1, RegexRun.AUTO);
    }

    @Test
    void theFirstCallOfALinearPatternThatIsNotPlainIsChargedAsALaterOne() throws RegexError {
        String pattern = "((a*)*)*c";
        Regex r = computed(pattern);
        assertThat(r.kind).isEqualTo(Regex.LINEAR);
        fuel(r, List.of("aaac"), 1, RegexRun.AUTO);
        assertThat(r.builds.get()).isOne();
        sameAsBuilt(pattern, List.of("aaac", "xaxc", "a".repeat(500)), 1, RegexRun.AUTO);
    }

    @Test
    void aCallThatBuildsTheExpandedProgramIsChargedAsALaterOne() throws RegexError {
        // a plain pattern without automata whose VM gives up: the linear matcher, on the expanded program, goes on
        String pattern = "([ab]*)a([ab]{10})c";
        Regex r = computed(pattern);
        r.matches("", Probe.run(RegexRun.FORCE_DFA));
        assertThat(r.automata.forward()).isNull();
        sameAsBuilt(pattern, List.of("ab".repeat(200), "ab".repeat(50) + "abbbbbbbbbbbc"), 1, RegexRun.AUTO);
        sameAsBuilt("([a-z]+)@([a-z]+)\\.com", List.of("me@example.com"), 1, RegexRun.FORCE_LINEAR);
    }

    @Test
    void aLinearPatternsCompileFuelIsItsCompileAndTheSharePreparedOrNot() throws RegexError {
        for (String pattern : List.of("([a-z]+)@([a-z]+)\\.com", "((a*)*)*c", "([ab]*)a([ab]{10})c")) {
            Probe.Counting meter = new Probe.Counting();
            Regex r = new Regexes(RegexLimits.defaults()).computed(pattern, "", Dialect.XPATH, meter);
            assertThat(r.compileFuel()).isEqualTo((r.compileWork + 7) / 8 + Regex.SHARE).isEqualTo(meter.fuel);
            fuel(r, List.of("me@example.com", "aaac", "ab".repeat(200)), 1, RegexRun.FORCE_DFA);
            fuel(r, List.of("me@example.com", "aaac", "ab".repeat(200)), 1, RegexRun.FORCE_LINEAR);
            assertThat(r.compileFuel()).as(pattern + " prepared").isEqualTo(meter.fuel);
        }
    }

    private static boolean same(Dfa a, Dfa b) {
        if (a == null || b == null) return a == b;
        return Arrays.equals(a.table, b.table) && a.classes == b.classes && a.start == b.start
                && a.acceptFrom == b.acceptFrom && Arrays.equals(a.alphabet.ascii, b.alphabet.ascii)
                && Arrays.equals(a.alphabet.starts, b.alphabet.starts) && Arrays.equals(a.alphabet.ids, b.alphabet.ids)
                && Arrays.deepEquals(a.alphabet.in, b.alphabet.in);
    }

    @Test
    void aPatternBuildsTheSameWayTwice() throws RegexError {
        for (String pattern : List.of("([a-z]+)@([a-z]+)\\.com", "((a*)*)*c", "[ab]*a[ab]{10}c", "^\\p{Lu}+x$",
                "[a-z]*a(?:[a-z]|[a-z]|[a-z]|[a-z]){8}")) {
            Regex[] r = new Regex[2];
            for (int i = 0; i < 2; i++) {
                r[i] = computed(pattern);
                r[i].matches("", Probe.run(RegexRun.FORCE_DFA));
                assertThat(r[i].builds.get()).isOne();
            }
            Regex.Automata a = r[0].automata;
            Regex.Automata b = r[1].automata;
            assertThat(a == null).as(pattern).isEqualTo(b == null);
            if (a == null) continue;
            assertThat(same(a.forward(), b.forward())).as(pattern + " forward").isTrue();
            assertThat(same(a.reverse(), b.reverse())).as(pattern + " reverse").isTrue();
            assertThat(a.bytes()).isEqualTo(b.bytes());
        }
    }
}
