package dev.rail8.xslt.xml;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.xslt.tree.Tree;

import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Each case of the rule corpus: its tree, or its error's reason, rule and offset. */
class RulesTest {

    static List<Docs.Case> cases() { return Docs.corpus(); }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void each_case_reads_as_its_rule_says(Docs.Case c) {
        assertThat(outcome(c, Docs.source(c.doc()), Docs.env())).isEqualTo(expected(c));
    }

    /** What the corpus expects: the dump for an accepted case, the error's fields for a rejected one. */
    static String expected(Docs.Case c) {
        return c.expect().equals("events") ? c.events() : c.expect();
    }

    /** The engine's outcome in the corpus's terms. */
    static String outcome(Docs.Case c, ByteSource src, ParseEnv env) {
        try {
            Tree t = Xml.parse(src, c.fragment() ? Shape.FRAGMENT : Shape.DOCUMENT, env);
            return Docs.dump(t);
        } catch (ParseError e) {
            return "reject " + e.reason() + " " + e.rule() + " " + e.offset();
        }
    }
}
