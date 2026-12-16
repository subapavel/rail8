package dev.rail8.xslt.w3c;

import dev.rail8.xslt.Bindings;
import dev.rail8.xslt.Engine;
import dev.rail8.xslt.EngineRuns;
import dev.rail8.xslt.Host;
import dev.rail8.xslt.Input;
import dev.rail8.xslt.Limits;
import dev.rail8.xslt.Program;
import dev.rail8.xslt.XmlError;
import org.w3c.dom.Element;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The engine as a candidate. A QT3 case's expression is compiled and run through the engine's public contract, its
 * environment's parameters bound as XPath text; the variables the environment declares, a document bound to one, and the
 * raw result the assertions query go through the engine's hook for the runner. A function the engine does not implement
 * yet makes the case {@link Outcome.Incapable}. Stylesheets and schemas are not run yet.
 */
public final class EngineCandidate implements Candidate {

    private final Engine engine = new Engine(Host.sandboxed(), Limits.defaults());

    @Override public String name() { return "rail8"; }

    @Override
    public Outcome xpath(Catalog.Case c) throws NotRun {
        String text = expression(c);
        Map<String, String> namespaces = namespaces(c);
        Input context = Input.absent();
        Bindings.Builder bindings = Bindings.builder();
        Map<String, Input> documents = new LinkedHashMap<>();
        List<String> externals = new ArrayList<>();
        Optional<Catalog.Environment> env = c.catalog().environment(c);
        if (env.isPresent()) {
            Catalog.Environment e = env.get();
            for (Element x : Catalog.children(e.element())) {
                switch (x.getLocalName()) {
                    case "description", "created", "modified", "namespace", "resource" -> { }
                    case "source" -> {
                        if (!x.getAttribute("validation").isEmpty() && !x.getAttribute("validation").equals("skip")) {
                            throw new NotRun("a validated source");
                        }
                        String role = x.getAttribute("role");
                        if (role.equals(".")) context = source(x, e);
                        else if (role.startsWith("$")) {
                            documents.put(role.substring(1), source(x, e));
                            externals.add(role.substring(1));
                        }
                    }
                    case "param" -> {
                        if (x.hasAttribute("source")) throw new NotRun("a param bound to a source");
                        String name = eqName(x.getAttribute("name"), x);
                        externals.add(name);
                        bindings.param(name, x.hasAttribute("select") ? x.getAttribute("select") : "()");
                    }
                    // a decimal format is read by fn:format-number alone, so an expression without it runs as if there were none
                    case "decimal-format" -> {
                        if (text.contains("format-number")) {
                            throw new NotRun("the runner does not set up the environment's decimal-format for the engine");
                        }
                    }
                    default -> throw new NotRun("the runner does not set up the environment's " + x.getLocalName() + " for the engine");
                }
            }
        }
        try {
            Program p = EngineRuns.compile(engine, text, namespaces, externals);
            return EngineRuns.run(p, context, bindings.build(), documents);
        } catch (XmlError e) {
            return new Outcome.Raised(e.code().getLocalPart(), e.getMessage());
        } catch (UnsupportedOperationException e) {
            return new Outcome.Incapable(e.getMessage());
        }
    }

    /** A source's document, from its file or its content. */
    private static Input source(Element x, Catalog.Environment e) throws NotRun {
        Optional<Element> content = Catalog.child(x, "content");
        if (content.isPresent()) {
            byte[] b = content.get().getTextContent().getBytes(StandardCharsets.UTF_8);
            return Input.of(() -> new ByteArrayInputStream(b), b.length, b.length);
        }
        if (!x.hasAttribute("file")) throw new NotRun("a source with neither file nor content");
        Path file = e.resolve(x.getAttribute("file"));
        try {
            long size = java.nio.file.Files.size(file);
            return Input.of(() -> {
                try {
                    return java.nio.file.Files.newInputStream(file);
                } catch (IOException io) {
                    throw new UncheckedIOException(io);
                }
            }, size, size);
        } catch (IOException io) {
            throw new UncheckedIOException(io);
        }
    }

    /** A parameter's name as an EQName, its prefix resolved by the namespaces in scope on {@code owner}. */
    private static String eqName(String lexical, Element owner) {
        int colon = lexical.indexOf(':');
        if (colon < 0) return lexical;
        String uri = Catalog.namespaces(owner).get(lexical.substring(0, colon));
        return "Q{" + (uri == null ? "" : uri) + "}" + lexical.substring(colon + 1);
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
