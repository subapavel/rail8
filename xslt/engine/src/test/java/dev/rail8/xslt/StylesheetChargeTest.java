package dev.rail8.xslt;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.xslt.regex.LiteralMirror;
import dev.rail8.xslt.regex.RegexError;
import dev.rail8.xslt.regex.RegexLimits;
import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.StringValue;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A program's regex calls cost the same fuel, call for call, whatever ran before them: the first run, a run after 100
 * runs of the program, and runs after other programs, in either order, that compute the same patterns or fill the cache
 * of computed patterns. The literal patterns of the program need more automata than the engine allows them, so the last
 * of them have none: a call on such a pattern is charged the linear matcher's count, on its first run as on every other.
 */
class StylesheetChargeTest {

    /** The literal patterns of {@link #PROGRAM}, in its order. */
    private static final List<String> LITERALS = List.of("[a-z]*a[a-z]{5}q", "[a-z]*b[a-z]{5}q", "[a-z]*c[a-z]{5}q",
            "[a-z]*d[a-z]{5}q", "[a-z]*e[a-z]{3}q", "a[a-z]{2}q", "([a-z])(q)");

    /** Each value of {@code $i} makes one public call: on a literal pattern, or on {@code $p}, computed. */
    private static final String PROGRAM = """
            if ($i = 0) then matches($s, '[a-z]*a[a-z]{5}q')
            else if ($i = 1) then matches($s, '[a-z]*b[a-z]{5}q')
            else if ($i = 2) then matches($s, '[a-z]*c[a-z]{5}q')
            else if ($i = 3) then matches($s, '[a-z]*d[a-z]{5}q')
            else if ($i = 4) then replace($s, '[a-z]*e[a-z]{3}q', 'X')
            else if ($i = 5) then count(tokenize($s, 'a[a-z]{2}q'))
            else if ($i = 6) then count(analyze-string($s, '([a-z])(q)')//*)
            else if ($i = 7) then matches($s, $p)
            else if ($i = 8) then replace($s, $p, 'Y')
            else count(tokenize($s, $p))""";

    private static final int CALLS = 10;
    private static final int FIRST_COMPUTED = 7;

    private static final List<String> COMPUTED = List.of("[a-z]*f[a-z]{3}q", "b[a-z]q", "(x)(y)?q");

    private static final List<String> SUBJECTS = List.of("abcq", "xyq " + "abcdefghijklmnopq".repeat(40) + " xq",
            "abcdefghijklmnop".repeat(250) + "q zz");

    /** Programs that use the computed patterns 300 times each, and that fill the cache with others. */
    private static final String SAME_PATTERNS = """
            string-join(for $k in 1 to 300, $p in ('[a-z]*f[a-z]{3}q', 'b[a-z]q', '(x)(y)?q')
                        return string(matches('abfabcq xyq', $p)), '')""";
    private static final String OTHER_PATTERNS = """
            string-join(for $k in 1 to 40 return replace('a1b22c333', concat('[a-c]', string($k), '?'), '-'), '')""";

    private static final RegexLimits LIMITS = limits();

    /** Room for the automata of the first three literal patterns, and a small cache of computed ones. */
    private static RegexLimits limits() {
        RegexLimits d = RegexLimits.defaults();
        long room = 0;
        try {
            LiteralMirror ample = new LiteralMirror(d, LITERALS);
            for (int k = 0; k < 3; k++) room += ample.automataBytes(k);
        } catch (RegexError e) {
            throw new AssertionError(e);
        }
        return new RegexLimits(d.patternBytes(), d.nesting(), d.programBytes(), d.dfaStates(), d.dfaBuildWork(),
                d.backtrackSteps(), d.stackBytes(), 8, d.cacheBytes(), room);
    }

    private static final QName I = QName.of("", "i");
    private static final QName S = QName.of("", "s");
    private static final QName P = QName.of("", "p");
    private static final QName Q = QName.of("", "q");

    private static Engine engine() {
        return new Engine(new Host(InstantSource.fixed(Instant.parse("2026-01-01T00:00:00Z")), ZoneOffset.UTC,
                Diagnostics.discard()), Limits.defaults(), LIMITS);
    }

    private static Program compile(Engine e, String text) {
        return e.compile((XPathSource) Source.xpath(text, Map.of(), Files.none(), Options.defaults()), List.of(I, S, P, Q));
    }

    /** The fuel one run of {@code p} uses for call {@code i} on {@code s} and {@code pattern}, after {@code bindings}. */
    private static long fuel(Program p, int i, String s, String pattern, Bindings bindings) {
        Run[] run = new Run[1];
        p.value(Input.absent(), bindings, Map.of(
                I, r -> {
                    run[0] = r;
                    return IntegerValue.of(i);
                },
                S, r -> StringValue.of(s),
                P, r -> StringValue.of(pattern),
                Q, r -> StringValue.of("")));
        return Limits.defaults().fuel() - run[0].fuelLeft();
    }

    /** The fuel of every call: each literal call on each subject, each computed call on each subject and pattern. */
    private static List<Long> everyCall(Program p) {
        List<Long> out = new ArrayList<>();
        for (int i = 0; i < CALLS; i++) {
            for (String s : SUBJECTS) {
                for (String pattern : i < FIRST_COMPUTED ? List.of("") : COMPUTED) {
                    out.add(fuel(p, i, s, pattern, Bindings.none()));
                }
            }
        }
        return out;
    }

    private static void runOthers(Engine e, Program p, String... others) {
        for (String other : others) {
            fuel(p, 0, "", "", Bindings.builder().param("q", other).build());
            compile(e, other).run(Input.absent(), Want.strings(1), Bindings.none());
        }
    }

    @Test
    void everyCallCostsTheSameFuelWhateverRanBefore() {
        List<Long> first = everyCall(compile(engine(), PROGRAM));

        Program again = compile(engine(), PROGRAM);
        for (int k = 0; k < 100; k++) everyCall(again);
        assertThat(everyCall(again)).isEqualTo(first);

        Engine e1 = engine();
        Program p1 = compile(e1, PROGRAM);
        runOthers(e1, p1, SAME_PATTERNS, OTHER_PATTERNS);
        assertThat(everyCall(p1)).isEqualTo(first);

        Engine e2 = engine();
        Program p2 = compile(e2, PROGRAM);
        runOthers(e2, p2, OTHER_PATTERNS, SAME_PATTERNS);
        assertThat(everyCall(p2)).isEqualTo(first);
        assertThat(everyCall(p2)).isEqualTo(first);
    }

    @Test
    void aLiteralPatternWithoutRoomIsChargedTheLinearMatchersCount() throws RegexError {
        LiteralMirror mirror = new LiteralMirror(LIMITS, LITERALS);
        assertThat(mirror.hasAutomata(0)).isTrue();
        assertThat(mirror.hasAutomata(2)).isTrue();
        assertThat(mirror.hasAutomata(3)).isFalse();
        String small = SUBJECTS.get(0);
        String large = SUBJECTS.get(2);
        assertThat(mirror.linearMatcherCharged(3, large)).isTrue();
        // what a call adds over the same call on a small subject is the regex package's charge for it, by its rule
        for (Program p : List.of(compile(engine(), PROGRAM), warmed())) {
            for (int i = 0; i < 4; i++) {
                long added = fuel(p, i, large, "", Bindings.none()) - fuel(p, i, small, "", Bindings.none());
                assertThat(added).as("pattern " + i).isEqualTo(mirror.matchesFuel(i, large) - mirror.matchesFuel(i, small));
            }
        }
        // with room for every pattern's automata, the same call costs less: by the linear matcher's count
        Program roomy = new Engine(new Host(InstantSource.fixed(Instant.parse("2026-01-01T00:00:00Z")), ZoneOffset.UTC,
                Diagnostics.discard()), Limits.defaults()).compile(
                (XPathSource) Source.xpath(PROGRAM, Map.of(), Files.none(), Options.defaults()), List.of(I, S, P, Q));
        Program tight = compile(engine(), PROGRAM);
        assertThat(fuel(tight, 3, large, "", Bindings.none())).isGreaterThan(fuel(roomy, 3, large, "", Bindings.none()));
    }

    private static Program warmed() {
        Program p = compile(engine(), PROGRAM);
        for (int k = 0; k < 300; k++) {
            for (int i = 0; i < 4; i++) fuel(p, i, SUBJECTS.get(1), "", Bindings.none());
        }
        return p;
    }
}
