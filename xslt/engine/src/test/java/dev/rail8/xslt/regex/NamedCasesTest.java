package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Named cases, each run with every matcher the pattern may use and in every form of the subject. */
class NamedCasesTest {

    private static boolean xpath(String subject, String pattern) throws RegexError {
        return Probe.matches(pattern, "", Dialect.XPATH, subject);
    }

    private static boolean xpath(String subject, String pattern, String flags) throws RegexError {
        return Probe.matches(pattern, flags, Dialect.XPATH, subject);
    }

    @Test
    void loopsOverBodiesThatMatchTheEmptyString() throws RegexError {
        assertThat(xpath("", "^(a?)+$")).isTrue();
        assertThat(xpath("a", "(a?)+")).isTrue();
    }

    @Test
    void anAnchorAfterALoop() throws RegexError {
        assertThat(xpath("aa", "a*^")).isTrue();
    }

    @Test
    void backReferencesAndAnchorsInsideCountedLoops() throws RegexError {
        assertThat(xpath("bb", "^(a?|b){2}\\1$")).isTrue();
        assertThat(xpath("aa", "^(?:^|a){3}$")).isTrue();
    }

    @Test
    void replaceEveryMatch() throws RegexError {
        assertThat(replace("a-a", "a", "x")).isEqualTo("x-x");
    }

    @Test
    void theScanTakesTheFirstAlternativeAtEachPosition() throws RegexError {
        assertThat(Probe.scan("a|ab|b", "", "ab")).isEqualTo(List.of(List.of(0, 1), List.of(1, 2)));
    }

    @Test
    void anchorsBindToTheirBranch() throws RegexError {
        assertThat(xpath("ax", "a|b$")).isTrue();
        assertThat(xpath("xb", "^a|b")).isTrue();
    }

    @Test
    void multiLineAnchors() throws RegexError {
        assertThat(xpath("a\n", "\n$", "m")).isFalse();
        assertThat(xpath("a\nb", "a$", "m")).isTrue();
        assertThat(xpath("a\n", "^$", "m")).isFalse();
    }

    @Test
    void aNegatedCategoryIsNotWidenedUnderCaseBlindness() throws RegexError {
        assertThat(xpath("a", "[^\\p{Lu}]", "i")).isTrue();
        assertThat(xpath("A", "[^\\p{Lu}]", "i")).isFalse();
    }

    @Test
    void anUnknownBlockIsAWarningInXsd11AndAnErrorElsewhere() throws RegexError {
        Regex r = Probe.literal("\\P{IsNoSuchBlock}", "", Dialect.XSD11);
        assertThat(r.warnings()).hasSize(1);
        assertThat(Probe.matches("\\P{IsNoSuchBlock}", "", Dialect.XSD11, "a")).isTrue();
        for (Dialect d : new Dialect[] {Dialect.XPATH, Dialect.XSD10}) {
            assertThatThrownBy(() -> Probe.literal("\\P{IsNoSuchBlock}", "", d))
                    .isInstanceOfSatisfying(RegexError.class, e -> assertThat(e.kind()).isEqualTo(RegexError.Kind.SYNTAX));
        }
    }

    @Test
    void theXFlagSkipsWhitespaceAfterABackslash() throws RegexError {
        assertThat(xpath("hello world", "hello\\ sworld", "x")).isTrue();
    }

    @Test
    void theHyphenRulesOfXsd11InEveryDialect() throws RegexError {
        for (Dialect d : Dialect.values()) {
            assertThat(Probe.matches("[a-c-1-4x-z-7-9]+", "", d, "b-3y8-")).isTrue();
            assertThat(Probe.matches("[a-a-x-x]+", "", d, "a-x")).isTrue();
            assertThat(Probe.matches("[^a-d-b-c]", "", d, "-")).isFalse();
            assertThat(Probe.matches("[a-z--[b-z]]+", "", d, "a-a")).isTrue();
            assertThat(Probe.matches("[a-z--[b-z]]", "", d, "b")).isFalse();
            assertThat(Probe.matches("[a--[b]]+", "", d, "a-a")).isTrue();
            assertThat(Probe.matches("[a--[a]]", "", d, "a")).isFalse();
            assertThat(Probe.matches("[\\d-z]+", "", d, "1-z")).isTrue();
            assertThat(Probe.matches("[-a]+", "", d, "-a")).isTrue();
            assertThat(Probe.matches("[a-]+", "", d, "-a")).isTrue();
            assertThat(Probe.matches("[+-\\-]+", "", d, "+,-")).isTrue();
            for (String bad : new String[] {"[--z]", "[!--]", "[a--]", "[a-c--z]", "[a-\\d]", "[-[a]]", "[a-"}) {
                assertThatThrownBy(() -> Probe.literal(bad, "", d))
                        .as(bad)
                        .isInstanceOfSatisfying(RegexError.class, e -> assertThat(e.kind()).isEqualTo(RegexError.Kind.SYNTAX));
            }
        }
    }

    /** fn:replace over the matches of a scan, as the function library will build it. */
    static String replace(String subject, String pattern, String replacement) throws RegexError {
        Regex r = Probe.literal(pattern, "", Dialect.XPATH);
        Replacement rep = Replacement.parse(replacement, false, r.groupCount());
        StringBuilder out = new StringBuilder();
        Scan s = r.scan(subject, rep.usesGroups(), Probe.run());
        int last = 0;
        while (s.next()) {
            out.append(subject, last, s.start());
            for (int p = 0; p < rep.parts(); p++) {
                int g = rep.group(p);
                if (g < 0) out.append(rep.text(p));
                else if (s.start(g) >= 0) out.append(subject, s.start(g), s.end(g));
            }
            last = s.end();
        }
        return out.append(subject, last, subject.length()).toString();
    }
}
