package dev.rail8.xslt.oracle;

import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/**
 * One run the oracle asks of both sides: an expression or a stylesheet, and the document it runs on. The id names the
 * case for people and for the list of known divergences; it stays the same while the case's source does.
 *
 * @param id the case's name: where the expression or stylesheet comes from, and the document
 * @param expression the XPath expression, or null for a stylesheet
 * @param namespaces the prefixes the expression may use besides the predeclared ones
 * @param stylesheet the principal module of a stylesheet, or null for an expression
 * @param input the document the case runs on
 */
public record Case(String id, String expression, Map<String, String> namespaces, Path stylesheet, byte[] input) {

    public Case {
        Objects.requireNonNull(id, "id");
        if ((expression == null) == (stylesheet == null)) throw new IllegalArgumentException("an expression or a stylesheet");
        namespaces = Map.copyOf(namespaces);
        Objects.requireNonNull(input, "input");
    }

    static Case xpath(String id, String expression, Map<String, String> namespaces, byte[] input) {
        return new Case(id, expression, namespaces, null, input);
    }

    static Case xslt(String id, Path stylesheet, byte[] input) {
        return new Case(id, null, Map.of(), stylesheet, input);
    }

    /** What {@code side} gives for the case. */
    Outcome run(Side side) {
        return expression != null ? side.xpath(expression, namespaces, input) : side.xslt(stylesheet, input);
    }
}
