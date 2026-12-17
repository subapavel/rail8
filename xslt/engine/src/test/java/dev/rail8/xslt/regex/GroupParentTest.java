package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The group each capturing group stands in, with one group, two and three, nested and side by side. */
class GroupParentTest {

    private static Regex compile(String pattern) throws RegexError {
        return new Regexes(RegexLimits.defaults()).literal(pattern, "", Dialect.XPATH, units -> { });
    }

    @Test
    void eachGroupKnowsTheGroupItStandsIn() throws RegexError {
        Regex one = compile("a(b)c");
        assertThat(one.groupParent(1)).isZero();

        Regex nested = compile("(a(b))");
        assertThat(nested.groupParent(1)).isZero();
        assertThat(nested.groupParent(2)).isEqualTo(1);

        Regex apart = compile("(a)(b)");
        assertThat(apart.groupParent(1)).isZero();
        assertThat(apart.groupParent(2)).isZero();

        Regex deep = compile("((a)(?:b(c)))");
        assertThat(deep.groupParent(1)).isZero();
        assertThat(deep.groupParent(2)).isEqualTo(1);
        assertThat(deep.groupParent(3)).isEqualTo(1);
    }
}
