package dev.rail8.xslt.w3c;

import dev.rail8.xslt.Bindings;
import dev.rail8.xslt.Engine;
import dev.rail8.xslt.EngineRuns;
import dev.rail8.xslt.Host;
import dev.rail8.xslt.Input;
import dev.rail8.xslt.Limits;
import dev.rail8.xslt.Options;
import dev.rail8.xslt.Program;
import dev.rail8.xslt.Source;
import dev.rail8.xslt.XmlError;
import org.w3c.dom.Element;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The engine as a candidate. A QT3 case's expression is compiled and run through the engine's public contract, its
 * environment's parameters bound as XPath text; its environment's decimal formats and default collation, and XPath 1.0
 * compatibility mode when the case depends on it, go into its static context, and a case that needs a collation the
 * engine does not have is not run; the variables the environment declares, a document bound to one, and the
 * raw result the assertions query go through the engine's hook for the runner. A function the engine does not implement
 * yet makes the case {@link Outcome.Incapable}. An XSLT case's stylesheet is compiled from the suite's files, each spelled
 * by its {@code file:} URI, and run with its environment's source, parameters and initial template, mode or function bound
 * through the builder. Schemas are not run yet.
 */
public final class EngineCandidate implements Candidate {

    private final Engine engine = new Engine(Host.sandboxed(), Limits.defaults());

    @Override public String name() { return "rail8"; }

    private static final String CODEPOINT = "http://www.w3.org/2005/xpath-functions/collation/codepoint";

    /** The collations the engine has, by URI. */
    private static final Set<String> COLLATIONS = Set.of(CODEPOINT,
            "http://www.w3.org/2005/xpath-functions/collation/html-ascii-case-insensitive");

    @Override
    public Outcome xpath(Catalog.Case c) throws NotRun {
        String text = expression(c);
        Map<String, String> namespaces = namespaces(c);
        Input context = Input.absent();
        Bindings.Builder bindings = Bindings.builder();
        Map<String, Input> documents = new LinkedHashMap<>();
        List<String> externals = new ArrayList<>();
        String collation = CODEPOINT;
        Map<String, Map<String, String>> formats = new LinkedHashMap<>();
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
                    case "decimal-format" -> {
                        Map<String, String> properties = new LinkedHashMap<>();
                        for (int i = 0; i < x.getAttributes().getLength(); i++) {
                            org.w3c.dom.Node a = x.getAttributes().item(i);
                            if (a.getNamespaceURI() == null && !a.getLocalName().equals("name")) {
                                properties.put(a.getLocalName(), a.getNodeValue());
                            }
                        }
                        String name = x.hasAttribute("name") ? eqName(x.getAttribute("name"), x) : "";
                        if (!name.isEmpty() && !name.startsWith("Q{")) name = "Q{}" + name;
                        if (formats.put(name, properties) != null) {
                            return new Outcome.Incapable("the engine cannot build the environment: two decimal formats named '" + name + "'");
                        }
                    }
                    case "collation" -> {
                        String uri = x.getAttribute("uri");
                        if (!COLLATIONS.contains(uri)) throw new NotRun("the engine has no collation " + uri);
                        if (x.getAttribute("default").equals("true")) collation = uri;
                    }
                    default -> throw new NotRun("the runner does not set up the environment's " + x.getLocalName() + " for the engine");
                }
            }
        }
        try {
            boolean compatible = Profile.dependencies(c).stream()
                    .anyMatch(d -> d.type().equals("feature") && d.value().equals("xpath-1.0-compatibility") && d.satisfied());
            Program p;
            try {
                p = EngineRuns.compile(engine, text, namespaces, externals, collation, formats, compatible);
            } catch (IllegalArgumentException e) {
                // a decimal format whose properties the engine cannot use
                return new Outcome.Incapable("the engine cannot build the environment: " + e.getMessage());
            }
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
        if (lexical.startsWith("Q{") || lexical.startsWith("#")) return lexical;
        int colon = lexical.indexOf(':');
        if (colon < 0) return lexical;
        String uri = Catalog.namespaces(owner).get(lexical.substring(0, colon));
        return "Q{" + (uri == null ? "" : uri) + "}" + lexical.substring(colon + 1);
    }

    @Override
    public Outcome xslt(Catalog.Case c) throws NotRun {
        Element test = Catalog.child(c.element(), "test").orElseThrow(() -> new NotRun("no test element"));
        Optional<Catalog.Environment> env = c.catalog().environment(c);
        List<Element> parts = new ArrayList<>();
        env.ifPresent(e -> parts.addAll(Catalog.children(e.element())));
        parts.addAll(Catalog.children(test));
        String principal = null;
        Input source = Input.absent();
        String select = null;
        boolean serialize = false;
        Map<String, String> packages = new HashMap<>();
        Map<String, String> statics = new LinkedHashMap<>();
        Bindings.Builder bindings = Bindings.builder();
        for (Element x : parts) {
            Path base = x.getParentNode() == test ? c.setFile() : env.get().declaredIn();
            switch (x.getLocalName()) {
                case "description", "created", "modified", "resource" -> { }
                case "output" -> serialize = "yes".equals(x.getAttribute("serialize"));
                case "collation" -> {
                    if (!COLLATIONS.contains(x.getAttribute("uri"))) throw new NotRun("the engine has no collation " + x.getAttribute("uri"));
                    if (x.getAttribute("default").equals("true")) throw new NotRun("a default collation set from outside the stylesheet");
                }
                case "schema" -> { return new Outcome.Incapable("a schema: the engine validates nothing yet"); }
                case "stylesheet" -> {
                    if (!x.hasAttribute("file")) throw new NotRun("an inline stylesheet");
                    if (!"secondary".equals(x.getAttribute("role"))) principal = spelling(base.resolveSibling(x.getAttribute("file")));
                }
                case "package" -> {
                    String spelling = spelling(base.resolveSibling(x.getAttribute("file")));
                    packages.put(spelling, x.getAttribute("uri"));
                    if ("principal".equals(x.getAttribute("role"))) principal = spelling;
                }
                case "source" -> {
                    String validation = x.getAttribute("validation");
                    if (!validation.isEmpty() && !validation.equals("skip") && !validation.equals("strip")) {
                        return new Outcome.Incapable("a validated source: the engine validates nothing yet");
                    }
                    if (x.getAttribute("role").equals(".")) {
                        source = source(x, new Catalog.Environment(x, base));
                        if (x.hasAttribute("select")) select = x.getAttribute("select");
                    }
                }
                case "param" -> {
                    String name = eqName(x.getAttribute("name"), x);
                    String value = x.hasAttribute("select") ? x.getAttribute("select") : "()";
                    if ("yes".equals(x.getAttribute("static")) || "true".equals(x.getAttribute("static"))) statics.put(name, value);
                    else bindings.param(name, value);
                }
                case "initial-template" -> {
                    bindings.initialTemplate(eqName(x.getAttribute("name"), x));
                    templateParams(x, bindings);
                }
                case "initial-mode" -> {
                    if (x.hasAttribute("name")) bindings.initialMode(eqName(x.getAttribute("name"), x));
                    if (x.hasAttribute("select")) {
                        if (select != null) throw new NotRun("an initial mode's selection over a selected source");
                        select = x.getAttribute("select");
                    }
                    templateParams(x, bindings);
                }
                case "initial-function" -> {
                    List<String> args = new ArrayList<>();
                    for (Element p : Catalog.children(x, "param")) args.add(p.getAttribute("select"));
                    bindings.initialFunction(eqName(x.getAttribute("name"), x), args);
                }
                default -> throw new NotRun("the runner does not set up the test's " + x.getLocalName() + " for the engine");
            }
        }
        if (principal == null) throw new NotRun("no principal stylesheet");
        try {
            Program p = engine.compile(Source.stylesheet(principal, modules(c.catalog(), packages), dev.rail8.xslt.Files.none(),
                    Options.defaults().staticParams(statics).assertions(assertions(c))));
            return EngineRuns.transform(p, source, bindings.build(), select, serialize);
        } catch (XmlError e) {
            return new Outcome.Raised(e.code().getLocalPart(), e.getMessage());
        } catch (UnsupportedOperationException e) {
            return new Outcome.Incapable(e.getMessage());
        }
    }

    /** Whether the case runs with {@code xsl:assert} checked: when it depends on enable_assertions, unless not satisfied. */
    private static boolean assertions(Catalog.Case c) {
        return Profile.dependencies(c).stream().anyMatch(d -> d.type().equals("enable_assertions") && d.satisfied());
    }

    /** The parameters of the initial template or mode, from the param elements inside {@code x}. */
    private static void templateParams(Element x, Bindings.Builder bindings) {
        for (Element p : Catalog.children(x, "param")) {
            boolean tunnel = "yes".equals(p.getAttribute("tunnel")) || "true".equals(p.getAttribute("tunnel"));
            bindings.templateParam(eqName(p.getAttribute("name"), p), p.getAttribute("select"), tunnel);
        }
    }

    /** A suite file's spelling: its absolute {@code file:} URI. */
    private static String spelling(Path file) { return file.toAbsolutePath().normalize().toUri().toString(); }

    private volatile dev.rail8.xslt.Files files;

    /** The files the catalog lists as packages by a name, each with that name. */
    private volatile Map<String, String> namedPackages;

    /**
     * The modules of a case that lists {@code packages}, files with their names: every file of the suite but those other
     * cases list as packages of a name this case's packages have, so that it uses the package it lists by that name.
     */
    private dev.rail8.xslt.Files modules(Catalog catalog, Map<String, String> packages) {
        dev.rail8.xslt.Files all = suiteFiles(catalog.root());
        Map<String, String> named = namedPackages;
        if (named == null) {
            Map<String, String> n = new HashMap<>();
            for (Catalog.Case k : catalog.cases()) {
                Catalog.child(k.element(), "test").ifPresent(t -> {
                    for (Element x : Catalog.children(t, "package")) {
                        if (x.hasAttribute("uri")) n.put(spelling(k.setFile().resolveSibling(x.getAttribute("file"))), x.getAttribute("uri"));
                    }
                });
            }
            namedPackages = named = Map.copyOf(n);
        }
        Set<String> hidden = new HashSet<>();
        named.forEach((file, name) -> {
            if (!packages.containsKey(file) && packages.containsValue(name)) hidden.add(file);
        });
        if (hidden.isEmpty()) return all;
        Set<String> names = new HashSet<>(all.names());
        names.removeAll(hidden);
        Set<String> shown = Set.copyOf(names);
        return new dev.rail8.xslt.Files() {
            @Override public Set<String> names() { return shown; }

            @Override public Optional<InputStream> open(String spelling) { return shown.contains(spelling) ? all.open(spelling) : Optional.empty(); }
        };
    }

    /** Every file of the suite, spelled by its absolute {@code file:} URI, read when the engine opens it. */
    private dev.rail8.xslt.Files suiteFiles(Path root) {
        dev.rail8.xslt.Files f = files;
        if (f != null) return f;
        synchronized (this) {
            if (files != null) return files;
            Set<String> names = new HashSet<>();
            try (var walk = java.nio.file.Files.walk(root)) {
                walk.filter(java.nio.file.Files::isRegularFile).forEach(x -> names.add(spelling(x)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            Set<String> all = Set.copyOf(names);
            files = new dev.rail8.xslt.Files() {
                @Override public Set<String> names() { return all; }

                @Override
                public Optional<InputStream> open(String spelling) {
                    if (!all.contains(spelling)) return Optional.empty();
                    try {
                        return Optional.of(java.nio.file.Files.newInputStream(Path.of(URI.create(spelling))));
                    } catch (IOException e) {
                        return Optional.empty();
                    }
                }
            };
            return files;
        }
    }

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
