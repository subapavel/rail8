package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Replacement strings of fn:replace. */
class ReplacementTest {

    private static String replace(String subject, String pattern, String replacement) throws RegexError {
        return NamedCasesTest.replace(subject, pattern, replacement);
    }

    @Test
    void theExamplesOfTheSpecification() throws RegexError {
        assertThat(replace("abracadabra", "bra", "*")).isEqualTo("a*cada*");
        assertThat(replace("abracadabra", "a.*a", "*")).isEqualTo("*");
        assertThat(replace("abracadabra", "a.*?a", "*")).isEqualTo("*c*bra");
        assertThat(replace("abracadabra", "a", "")).isEqualTo("brcdbr");
        assertThat(replace("abracadabra", "a(.)", "a$1$1")).isEqualTo("abbraccaddabbra");
        assertThat(replace("AAAA", "A+", "b")).isEqualTo("b");
        assertThat(replace("AAAA", "A+?", "b")).isEqualTo("bbbb");
        assertThat(replace("darted", "^(.*?)d(.*)$", "$1c$2")).isEqualTo("carted");
    }

    @Test
    void moreDigitsThanGroupsEndTheGroupNumber() throws RegexError {
        Replacement r = Replacement.parse("$12", false, 1);
        assertThat(r.parts()).isEqualTo(2);
        assertThat(r.group(0)).isEqualTo(1);
        assertThat(r.text(1)).isEqualTo("2");
        assertThat(replace("ab", "(a)", "[$12]")).isEqualTo("[a2]b");
        Replacement twelve = Replacement.parse("$12", false, 12);
        assertThat(twelve.parts()).isEqualTo(1);
        assertThat(twelve.group(0)).isEqualTo(12);
    }

    @Test
    void aGroupAboveTheCountIsTheEmptyString() throws RegexError {
        assertThat(replace("ab", "a", "[$3]")).isEqualTo("[]b");
        assertThat(Replacement.parse("$3", false, 0).usesGroups()).isFalse();
    }

    @Test
    void escapedDollarAndBackslash() throws RegexError {
        assertThat(replace("ab", "a", "\\$1")).isEqualTo("$1b");
        assertThat(replace("ab", "a", "\\\\")).isEqualTo("\\b");
        assertThat(replace("ab", "(a)", "$0$1")).isEqualTo("aab");
    }

    @Test
    void eachWrongReplacementIsAnError() {
        for (String bad : new String[] {"$", "a$", "$x", "\\", "\\a", "a\\", "\\n"}) {
            assertThatThrownBy(() -> Replacement.parse(bad, false, 3))
                    .as(bad)
                    .isInstanceOfSatisfying(RegexError.class,
                            e -> assertThat(e.kind()).isEqualTo(RegexError.Kind.REPLACEMENT));
        }
    }

    @Test
    void theQFlagTakesTheReplacementAsText() throws RegexError {
        Replacement r = Replacement.parse("$1\\", true, 1);
        assertThat(r.parts()).isEqualTo(1);
        assertThat(r.group(0)).isEqualTo(-1);
        assertThat(r.text(0)).isEqualTo("$1\\");
        assertThat(r.usesGroups()).isFalse();
    }
}
