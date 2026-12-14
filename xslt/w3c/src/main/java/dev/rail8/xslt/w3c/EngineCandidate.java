package dev.rail8.xslt.w3c;

import dev.rail8.xslt.BuildError;
import dev.rail8.xslt.Engine;
import dev.rail8.xslt.Files;
import dev.rail8.xslt.Host;
import dev.rail8.xslt.Limits;
import dev.rail8.xslt.Options;
import dev.rail8.xslt.Source;
import org.w3c.dom.Element;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The engine as a candidate, through its public contract. It compiles a QT3 case's expression: a static error is the
 * case's outcome; an expression that compiles is not run, as the engine evaluates nothing yet. Stylesheets and schemas
 * are not run either.
 */
public final class EngineCandidate implements Candidate {

    private final Engine engine = new Engine(Host.sandboxed(), Limits.defaults());

    @Override public String name() { return "rail8"; }

    @Override
    public Outcome xpath(Catalog.Case c) throws NotRun {
        String text = expression(c);
        try {
            engine.compile(Source.xpath(text, namespaces(c), Files.none(), Options.defaults()));
        } catch (BuildError e) {
            return new Outcome.Raised(e.code().getLocalPart(), e.getMessage());
        }
        throw new NotRun("the engine evaluates no XPath yet");
    }

    @Override public Outcome xslt(Catalog.Case c) throws NotRun { throw new NotRun("the engine runs no stylesheet yet"); }

    @Override public Outcome xsd(Catalog.Case c) throws NotRun { throw new NotRun("the engine validates nothing yet"); }

    /** The text of a QT3 case's expression, inline or from its file. */
    static String expression(Catalog.Case c) throws NotRun {
        Element test = Catalog.child(c.element(), "test").orElseThrow(() -> new NotRun("no test element"));
        if (!test.hasAttribute("file")) return test.getTextContent();
        try {
            return java.nio.file.Files.readString(c.setFile().resolveSibling(test.getAttribute("file")));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The namespaces a QT3 case's environment declares, the prefix {@code ""} for the default element namespace. A case
     * whose environment imports a schema is not run: its type and element names need the schema.
     */
    static Map<String, String> namespaces(Catalog.Case c) throws NotRun {
        Map<String, String> namespaces = new HashMap<>();
        Optional<Catalog.Environment> env = c.catalog().environment(c);
        if (env.isEmpty()) return namespaces;
        for (Element x : Catalog.children(env.get().element())) {
            switch (x.getLocalName()) {
                case "namespace" -> namespaces.put(x.getAttribute("prefix"), x.getAttribute("uri"));
                case "schema" -> throw new NotRun("the environment imports a schema");
                default -> { }
            }
        }
        return namespaces;
    }
}
