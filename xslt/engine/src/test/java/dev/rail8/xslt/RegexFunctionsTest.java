package dev.rail8.xslt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.StringValue;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The four functions that read a regular expression, as a program calls them: their answers, their errors where the call
 * is evaluated, a constant pattern compiled with the program, and a call site that repeats its computed pattern.
 */
class RegexFunctionsTest {

    private static final Engine ENGINE = new Engine(new Host(InstantSource.fixed(Instant.parse("2026-01-01T00:00:00Z")),
            ZoneOffset.UTC, Diagnostics.discard()), Limits.defaults());

    private static final QName P = QName.of("", "p");

    private static Program compile(String text) {
        return ENGINE.compile((XPathSource) Source.xpath(text, Map.of(), Files.none(), Options.defaults()), List.of(P));
    }

    private static List<String> run(String text) {
        return compile(text).run(Input.absent(), Want.strings(100), Bindings.none());
    }

    private static String code(String text) {
        RunError e = catchThrowableOfType(RunError.class, () -> run(text));
        assertThat(e).as(text).isNotNull();
        return e.code().getLocalPart();
    }

    @Test
    void eachFunctionAnswers() {
        assertThat(run("matches('abc', 'b'), matches('abc', '^A', 'i'), matches((), 'x')")).containsExactly("true", "true", "false");
        assertThat(run("replace('a1b22', '([0-9])+', '<$1>'), replace('a.b', '.', '!', 'q')")).containsExactly("a<1>b<2>", "a!b");
        assertThat(run("tokenize('a, b,c', ',\\s*'), count(tokenize('', ','))")).containsExactly("a", "b", "c", "0");
        // the groups nest as the pattern's parentheses do
        assertThat(run("""
                analyze-string('xabcy', '(a(b))(c)')/*!(local-name() || ':' || string()
                    || string-join(.//*:group!('[' || @nr || ':' || string() || ']')))""".replace("\n", " ")))
                .containsExactly("non-match:x", "match:abc[1:ab][2:b][3:c]", "non-match:y");
        // a computed pattern, and the same call site with another one
        assertThat(run("for $p in ('a', 'b', 'a') return replace('abc', $p, '-')")).containsExactly("-bc", "a-c", "-bc");
    }

    @Test
    void anErrorIsRaisedWhereTheCallIsEvaluated() {
        // a constant pattern that does not compile fails only the call that uses it
        assertThat(run("if (string-length('a') = 2) then matches('a', '(') else 'fine'")).containsExactly("fine");
        assertThat(code("matches('a', '(')")).isEqualTo("FORX0002");
        assertThat(code("matches('a', 'a', 'z')")).isEqualTo("FORX0001");
        assertThat(code("replace('a', 'a', '$')")).isEqualTo("FORX0004");
        assertThat(code("replace('abc', 'x*', '-')")).isEqualTo("FORX0003");
        assertThat(code("tokenize('abc', 'x?')")).isEqualTo("FORX0003");
        assertThat(code("analyze-string('abc', '')")).isEqualTo("FORX0003");
        // and so does a computed one
        assertThat(code("for $p in ('a', '[') return matches('a', $p)")).isEqualTo("FORX0002");
        assertThat(code("for $r in ('x', '\\y') return replace('a', 'a', $r)")).isEqualTo("FORX0004");
    }

    @Test
    void aPatternPastALimitEndsTheRunOrTheBuildWithLimitRegex() {
        String deep = "(".repeat(300) + "a" + ")".repeat(300);
        BuildError b = catchThrowableOfType(BuildError.class, () -> compile("matches('a', '" + deep + "')"));
        assertThat(b).isNotNull();
        assertThat(b.code().getLocalPart()).isEqualTo("LIMIT-REGEX");
        Program computed = compile("matches('a', $p)");
        RunError r = catchThrowableOfType(RunError.class, () -> computed.value(Input.absent(), Bindings.none(),
                Map.of(P, run -> StringValue.of(deep))));
        assertThat(r.kind()).isEqualTo(RunError.Kind.LIMIT);
        assertThat(r.code().getLocalPart()).isEqualTo("LIMIT-REGEX");
    }

    /** The fuel one run of {@code program} uses, with {@code $p} bound to {@code p}. */
    private static long fuel(Program program, String p) {
        Run[] run = new Run[1];
        program.value(Input.absent(), Bindings.none(), Map.of(P, r -> {
            run[0] = r;
            return StringValue.of(p);
        }));
        return Limits.defaults().fuel() - run[0].fuelLeft();
    }

    @Test
    void aCallSiteThatRepeatsItsComputedPatternCompilesItOncePerRun() {
        Program same = compile("count(for $k in 1 to 200 return matches('xyz', $p))");
        Program alternating = compile("count(for $k in 1 to 200 return matches('xyz', if ($k mod 2 = 0) then $p else $p || '?'))");
        String p = "([a-z]+)@([a-z]+)\\.(com|org|net)";
        long once = fuel(same, p);
        // the second run of the same program charges the same: what the site keeps lasts one run
        assertThat(fuel(same, p)).isEqualTo(once);
        // a site whose pattern changes on every call asks for it every time, and pays its compile each time
        assertThat(fuel(alternating, p) - once).isGreaterThan(199 * 10);
    }
}
