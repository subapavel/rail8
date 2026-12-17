package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

/**
 * A search by the automata whose pattern holds its leading unit at the start of a match alone takes the match's start
 * from the last such unit before its end; every other pattern runs the backward automaton. Either way the matches are
 * those the VM finds, in both forms of the subject.
 */
class LeadAtStartTest {

    /** Patterns whose matches hold the leading unit at their start alone. */
    private static final List<String> ONCE = List.of(",\\s*", "a[0-9]+", ";[^;]*", "x[yz]+w", ",b?");
    /** Patterns whose leading unit a match may hold again later, or whose program the check does not read through. */
    private static final List<String> AGAIN = List.of(",[^x]*", ",+", "a(?:b|a)", ",x,", ",.*", "a\\w*", "x(?:y|z)+w");

    private static List<String> subjects() {
        List<String> out = new ArrayList<>(List.of(",a,b , c,,d", "a1a2aa33", ";;x;y;", "xyw xzzw xyzw", ",xx,", ",,,a",
                "aab", "", ",", "é,é ,"));
        SplittableRandom rnd = new SplittableRandom(7);
        String alphabet = ",;axyzwb01 é";
        for (int i = 0; i < 300; i++) {
            StringBuilder b = new StringBuilder();
            int n = rnd.nextInt(30);
            for (int k = 0; k < n; k++) b.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
            out.add(b.toString());
        }
        return out;
    }

    private static List<String> matches(Regex r, String subject, int force, boolean bytes) {
        RegexRun run = Probe.run(force);
        Scan s;
        byte[] utf8 = subject.getBytes(StandardCharsets.UTF_8);
        if (bytes) {
            boolean ascii = utf8.length == subject.length();
            s = r.scan(utf8, 0, utf8.length, ascii, false, run);
        } else {
            s = r.scan(subject, false, run);
        }
        List<String> out = new ArrayList<>();
        while (s.next()) out.add(s.start() + "-" + s.end());
        return out;
    }

    @Test
    void theAutomataFindTheMatchesTheVmFinds() throws Exception {
        List<String> all = new ArrayList<>(ONCE);
        all.addAll(AGAIN);
        for (String p : all) {
            Regex r = Probe.computed(p, "", Dialect.XPATH);
            for (String subject : subjects()) {
                for (boolean bytes : new boolean[] {false, true}) {
                    assertThat(matches(r, subject, RegexRun.FORCE_DFA, bytes)).as(p + " on '" + subject + "' " + bytes)
                            .isEqualTo(matches(r, subject, RegexRun.FORCE_VM, bytes));
                }
            }
        }
        Field once = Regex.class.getDeclaredField("leadOnce");
        once.setAccessible(true);
        for (String p : ONCE) assertThat(once.getBoolean(Probe.computed(p, "", Dialect.XPATH))).as(p).isTrue();
        for (String p : AGAIN) assertThat(once.getBoolean(Probe.computed(p, "", Dialect.XPATH))).as(p).isFalse();
    }
}
