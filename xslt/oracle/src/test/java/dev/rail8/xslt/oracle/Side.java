package dev.rail8.xslt.oracle;

import java.nio.file.Path;
import java.util.Map;

/** A processor the oracle compares: the engine, Saxon-HE, or, in its own tests, one with a fault seeded into it. */
public interface Side {

    /** The name a report gives the side. */
    String name();

    /**
     * Runs the XPath 3.1 expression {@code text}, its prefixes bound by {@code namespaces} besides the predeclared ones,
     * with the document parsed from {@code context} as its context item.
     */
    Outcome xpath(String text, Map<String, String> namespaces, byte[] context);

    /** Runs the stylesheet {@code principal}, its modules read from beside it, on the document parsed from {@code input}. */
    Outcome xslt(Path principal, byte[] input);
}
