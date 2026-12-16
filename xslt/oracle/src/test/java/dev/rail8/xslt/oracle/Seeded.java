package dev.rail8.xslt.oracle;

import java.nio.file.Path;
import java.util.Map;

/**
 * A side with a fault seeded into it, for the oracle's own tests: it runs another side's expressions with every
 * {@code from} read as {@code to}, as a parser that took one operator for another would.
 */
record Seeded(Side inner, String from, String to) implements Side {

    @Override public String name() { return inner.name() + " with " + from.strip() + " read as " + to.strip(); }

    @Override
    public Outcome xpath(String text, Map<String, String> namespaces, byte[] context) {
        return inner.xpath(text.replace(from, to), namespaces, context);
    }

    @Override public Outcome xslt(Path principal, byte[] input) { return inner.xslt(principal, input); }
}
