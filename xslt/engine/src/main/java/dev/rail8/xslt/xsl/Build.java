package dev.rail8.xslt.xsl;

import dev.rail8.xslt.Files;
import dev.rail8.xslt.run.Serialize;
import dev.rail8.xslt.Where;
import dev.rail8.xslt.ir.Callable;
import dev.rail8.xslt.ir.Expr;
import dev.rail8.xslt.ir.Lower;
import dev.rail8.xslt.regex.Regexes;
import dev.rail8.xslt.run.Code;
import dev.rail8.xslt.run.Compiled;
import dev.rail8.xslt.run.Convert;
import dev.rail8.xslt.run.Collation;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.run.DecimalFormats;
import dev.rail8.xslt.run.Library;
import dev.rail8.xslt.run.Limit;
import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.run.UserFunction;
import dev.rail8.xslt.run.Values;
import dev.rail8.xslt.ser.Params;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.FunctionItem;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.Occurrence;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.SequenceType;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xdm.XmlChars;
import dev.rail8.xslt.xml.ByteSource;
import dev.rail8.xslt.xml.InputLimits;
import dev.rail8.xslt.xml.ParseEnv;
import dev.rail8.xslt.xml.ParseError;
import dev.rail8.xslt.xml.Shape;
import dev.rail8.xslt.xml.Xml;
import dev.rail8.xslt.xml.XmlRuntime;
import dev.rail8.xslt.xpath.Ast;
import dev.rail8.xslt.xpath.StaticContext;
import dev.rail8.xslt.xpath.XPathParser;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Compiles a stylesheet: reads its modules, runs the static phase ({@code use-when}, shadow attributes, static
 * variables), numbers the import precedences, then compiles every declaration into a {@link Sheet}. A static error is a
 * {@link StaticError} that says where.
 */
public final class Build {

    private final XmlRuntime xml;
    private final Files files;
    private final Map<QName, Sequence> staticParams;
    /** Whether {@code xsl:assert} instructions are checked. */
    private final boolean assertions;
    private final Supplier<Run> folds;
    /** The stylesheet's patterns written in it, compiled with its expressions. */
    private final Regexes regexes;
    private final Runnable check;
    private final long maxModuleBytes;
    /** The bytes of source this compile has read so far, its modules and parameter documents, shared with used packages. */
    private final long[] sourceRead;
    // shared by the packages of one stylesheet
    private final Positions positions;
    private final Sheet sheet;
    private final Map<String, Tree> trees;
    private final List<Sheet.Global> globals;
    /** Where each global variable's value is among a run's values. */
    private final Map<Sheet.Global, Integer> slots;
    /** Each component a using package overrides, to the component that overrides it. */
    private final Map<Object, Object> overriddenBy;
    /** The packages' builds, each used package before the packages that use it. */
    private final List<Build> packages;
    /** The build of the package that uses this one, or null for the top-level package. */
    private final Build user;

    // the package's named templates, functions and modes: its own and those it accepts
    private final Map<QName, Template> named = new HashMap<>();
    private final Map<String, UserFunction> functions = new HashMap<>();
    private final Map<QName, Mode> modes = new HashMap<>();

    // the static phase
    private final Map<QName, Integer> staticIndex = new HashMap<>();
    private final List<Sequence> staticValues = new ArrayList<>();
    private final Map<XElem, Sequence> staticConst = new IdentityHashMap<>();
    private int order;

    // what an expression being compiled is in
    private XElem scope;
    private boolean scopeStatic;
    private boolean sawLast;

    // declarations
    private final List<Decl> decls = new ArrayList<>();
    private final Map<QName, Integer> globalIndex = new HashMap<>();
    private final Map<Sheet.Global, Decl> globalDecls = new IdentityHashMap<>();
    private final Map<QName, Integer> globalPrecedence = new HashMap<>();
    private final Map<String, Integer> functionPrecedence = new HashMap<>();
    private final Map<UserFunction, Decl> functionDecls = new IdentityHashMap<>();
    private final List<Map.Entry<UserFunction, Decl>> shadowedFunctions = new ArrayList<>();
    private final Map<QName, Integer> namedPrecedence = new HashMap<>();
    private final Map<QName, AttributeSets.Set> attributeSets = new HashMap<>();
    private final Map<QName, List<Decl>> attributeSetDecls = new HashMap<>();
    /** The package's keys, and the declarations of each by name, in declaration order. */
    private final Keys keys = new Keys();
    private final Map<QName, List<Decl>> keyDecls = new LinkedHashMap<>();
    private final Map<String, String[]> aliases = new HashMap<>();
    private final Map<String, Integer> aliasPrecedence = new HashMap<>();
    private final List<Apply.Call> calls = new ArrayList<>();
    private final List<Rule> allModeRules = new ArrayList<>();
    private final Map<QName, List<Decl>> modeDecls = new LinkedHashMap<>();
    private final Map<QName, Map<String, Object[]>> outputDecls = new HashMap<>();
    private final Map<QName, List<Decl>> characterMaps = new HashMap<>();
    private boolean declaredModes;

    private Build(XmlRuntime xml, Files files, Map<QName, Sequence> staticParams, boolean assertions, Supplier<Run> folds,
                  Regexes regexes, Runnable check, long maxModuleBytes) {
        this.xml = xml;
        this.files = files;
        this.staticParams = staticParams;
        this.assertions = assertions;
        this.folds = folds;
        this.regexes = regexes;
        this.check = check;
        this.maxModuleBytes = maxModuleBytes;
        this.sourceRead = new long[1];
        this.positions = new Positions();
        this.sheet = new Sheet(positions);
        this.trees = new HashMap<>();
        this.globals = new ArrayList<>();
        this.slots = new IdentityHashMap<>();
        this.overriddenBy = new IdentityHashMap<>();
        this.packages = new ArrayList<>();
        this.user = null;
    }

    /** The build of a package that {@code user} uses. */
    private Build(Build user) {
        this.xml = user.xml;
        this.files = user.files;
        this.staticParams = user.staticParams;
        this.assertions = user.assertions;
        this.folds = user.folds;
        this.regexes = user.regexes;
        this.check = user.check;
        this.maxModuleBytes = user.maxModuleBytes;
        this.sourceRead = user.sourceRead;
        this.positions = user.positions;
        this.sheet = user.sheet;
        this.trees = user.trees;
        this.globals = user.globals;
        this.slots = user.slots;
        this.overriddenBy = user.overriddenBy;
        this.packages = user.packages;
        this.user = user;
    }

    /**
     * The stylesheet whose principal module {@code files} spells {@code principal}; {@code staticParams} are the values of
     * its static parameters, and its {@code xsl:assert} instructions are checked when {@code assertions}. {@code folds}
     * gives the runs that evaluate at build; the patterns written in the stylesheet are compiled into {@code regexes};
     * {@code check} throws to end the build.
     */
    public static Sheet compile(String principal, Files files, Map<QName, Sequence> staticParams, boolean assertions,
                                XmlRuntime xml, Supplier<Run> folds, Regexes regexes, Runnable check, long maxModuleBytes) {
        Build b = new Build(xml, files, staticParams, assertions, folds, regexes, check, maxModuleBytes);
        try {
            return b.build(principal);
        } catch (XdmError e) {
            Where w = b.positions.where(e.offset());
            throw new StaticError(e.code(), e.getMessage(), w == null ? new Where(principal, 1, 1) : w);
        }
    }

    // ================================================================== modules and the static phase

    /** A level of the import tree: its declarations, from its own and its included modules, and the levels it imports. */
    private static final class Level {
        final List<Decl> decls = new ArrayList<>();
        final List<Level> imports = new ArrayList<>();
        int precedence;
        int low;
    }

    /** A declaration, the level it belongs to, and its place in declaration order. */
    private record Decl(XElem e, Level level, int order) {
        int precedence() { return level.precedence; }
    }

    /** The root of the package's principal module: {@code xsl:package}, or {@code xsl:stylesheet} for the top level. */
    private XElem packageRoot;
    /** The package's top level of imports, which holds its principal module. */
    private Level top;

    private Sheet build(String principal) {
        Deque<String> chain = new ArrayDeque<>();
        chain.push(principal);
        sheet.baseUri = principal;
        XElem root = load(principal, null);
        readPackage(root, chain);
        sheet.xhtmlAsXml = root.version.compareTo(java.math.BigDecimal.ONE) == 0;
        for (Build b : packages) b.compileAll();
        for (Build b : packages) b.link();
        publish();
        return sheet;
    }

    /** Reads this package from its principal module's root {@code root}, the packages it uses first, and declares it. */
    private void readPackage(XElem root, Deque<String> chain) {
        top = new Level();
        readModule(root, top, chain);
        number(top, new int[] {0});
        flatten(top);
        declare();
        packages.add(this);
    }

    private void number(Level l, int[] counter) {
        int start = counter[0];
        for (Level i : l.imports) number(i, counter);
        l.precedence = ++counter[0];
        l.low = start + 1;
    }

    private void flatten(Level l) {
        for (Level i : l.imports) flatten(i);
        decls.addAll(l.decls);
    }

    private XElem load(String href, XElem from) {
        int hash = href.indexOf('#');
        String uri = hash < 0 ? href : href.substring(0, hash);
        Tree t = trees.get(uri);
        if (t == null) {
            if (!files.names().contains(uri)) {
                throw new StaticError("XTSE0165", "there is no stylesheet module " + uri, from == null ? new Where(uri, 1, 1) : from.where());
            }
            try {
                t = parse(uri, Shape.MODULE);
            } catch (ParseError p) {
                throw new StaticError("XTSE0165", "the module " + uri + " is not well-formed: " + p.getMessage(),
                        from == null ? new Where(uri, 1, 1) : from.where());
            }
            trees.put(uri, t);
        }
        Module m = new Module(uri);
        XElem root = XElem.of(t, m);
        if (root == null) throw new StaticError("XTSE0165", "the module " + uri + " has no element", new Where(uri, 1, 1));
        if (hash >= 0) {
            // An embedded module: the element of the document whose ID is the fragment.
            root = byId(root, href.substring(hash + 1));
            if (root == null) {
                throw new StaticError("XTSE0165", "there is no stylesheet module " + href, from == null ? new Where(uri, 1, 1) : from.where());
            }
            root.parent = null;
        }
        m.root = root;
        return root;
    }

    /**
     * The file {@code uri} parsed as {@code shape}, within what is left of the compile's source limit: LIMIT-SOURCE when
     * the files the compile reads are longer than it all together.
     */
    private Tree parse(String uri, Shape shape) {
        long[] read = {0};
        Run r = folds.get();
        try {
            return Xml.parse(new ByteSource(() -> counted(files.open(uri).orElseThrow(), read), -1, uri), shape,
                    new ParseEnv(xml, InputLimits.defaults(Math.max(0, maxModuleBytes - sourceRead[0]), maxModuleBytes * 8), r.xmlMeter(), r));
        } catch (ParseError p) {
            if (p.reason() == ParseError.Reason.BYTES) {
                throw new Limit("LIMIT-SOURCE", "the stylesheet's files are longer than " + maxModuleBytes + " bytes");
            }
            throw p;
        } finally {
            sourceRead[0] += read[0];
        }
    }

    /** {@code in}, adding each byte read from it to {@code read[0]}. */
    private static java.io.InputStream counted(java.io.InputStream in, long[] read) {
        return new java.io.FilterInputStream(in) {
            @Override
            public int read() throws java.io.IOException {
                int b = super.read();
                if (b >= 0) read[0]++;
                return b;
            }

            @Override
            public int read(byte[] b, int off, int len) throws java.io.IOException {
                int n = super.read(b, off, len);
                if (n > 0) read[0] += n;
                return n;
            }

            @Override
            public long skip(long n) throws java.io.IOException {
                long k = super.skip(n);
                read[0] += k;
                return k;
            }
        };
    }

    /** The element at or under {@code e} whose {@code id} or {@code xml:id} attribute is {@code id}, or null. */
    private static XElem byId(XElem e, String id) {
        if (id.equals(e.attr("id")) || id.equals(e.attrs.get(QName.of(Names.XML_NS, "id")))) return e;
        for (XElem c : e.elements()) {
            XElem found = byId(c, id);
            if (found != null) return found;
        }
        return null;
    }

    private static StaticError err(XElem e, String code, String message) {
        return new StaticError(code, message, e.where());
    }

    static StaticError error(XElem e, String code, String message) { return err(e, code, message); }

    /** Reads the module whose root is {@code root} into {@code level}: its declarations, includes and imports. */
    private void readModule(XElem root, Level level, Deque<String> chain) {
        if (!root.isXsl()) {
            if (root.xslAttr("version") == null) {
                throw err(root, "XTSE0150", "a literal result element as a stylesheet needs an xsl:version attribute");
            }
            root = simplified(root);
        }
        if (!root.is("stylesheet") && !root.is("transform") && !root.is("package")) {
            throw err(root, "XTSE0165", "the module's root is " + root.name.lexical() + ", not xsl:stylesheet");
        }
        boolean principal = packageRoot == null;
        if (principal) packageRoot = root;
        else if (root.is("package")) throw err(root, "XTSE0165", "an included or imported module is an xsl:package");
        if (!stat(root)) return;
        if (root.attr("version") == null && !root.is("package")) throw err(root, "XTSE0010", "xsl:stylesheet needs a version attribute");
        checkAttributes(root);
        String annotations = trim(root.attr("input-type-annotations"));
        if (annotations != null) {
            if (!Set.of("strip", "preserve", "unspecified").contains(annotations)) {
                throw err(root, "XTSE0020", "input-type-annotations cannot be \"" + annotations + "\"");
            }
            if (!annotations.equals("unspecified")) {
                if (inputAnnotations != null && !inputAnnotations.equals(annotations)) {
                    throw err(root, "XTSE0265", "one module strips type annotations and another preserves them");
                }
                inputAnnotations = annotations;
            }
        }
        if (principal) {
            if (root.is("package")) {
                declaredModes = yes(root, "declared-modes", true);
                String v = root.attr("package-version");
                if (v != null && !Versions.valid(v)) throw err(root, "XTSE0020", "\"" + v + "\" is not a package version");
            }
        }
        for (Object o : List.copyOf(root.children)) {
            check.run();
            if (o instanceof XElem.Text t) {
                if (!Emit.whitespace(t.text())) throw new StaticError("XTSE0120", "text in a stylesheet module outside any declaration",
                        new Where(root.module.spelling, t.line(), t.column()));
                continue;
            }
            XElem e = (XElem) o;
            if (!stat(e)) {
                root.children.remove(e);
                continue;
            }
            if (!e.isXsl()) {
                if (e.name.uri().isEmpty()) throw err(e, "XTSE0130", "a top-level element in no namespace: " + e.name.local());
                continue;
            }
            switch (e.name.local()) {
                case "import" -> {
                    String uri = href(e);
                    if (chain.contains(uri)) throw err(e, "XTSE0210", "the module " + uri + " imports itself");
                    Level sub = new Level();
                    level.imports.add(sub);
                    chain.push(uri);
                    readModule(load(uri, e), sub, chain);
                    chain.pop();
                }
                case "include" -> {
                    String uri = href(e);
                    if (chain.contains(uri)) throw err(e, "XTSE0180", "the module " + uri + " includes itself");
                    chain.push(uri);
                    readModule(load(uri, e), level, chain);
                    chain.pop();
                }
                case "use-package" -> {
                    if (level != top) throw err(e, "XTSE3008", "xsl:use-package is in a module the package imports");
                    usePackage(e, level, chain);
                }
                default -> {
                    if (!TOP_LEVEL.contains(e.name.local())) {
                        if (e.forwards()) continue;
                        throw err(e, "XTSE0010", "xsl:" + e.name.local() + " is not a declaration");
                    }
                    checkAttributes(e);
                    descend(e);
                    scanModes(e);
                    if ((e.is("variable") || e.is("param")) && yes(e, "static", false)) staticDecl(e, level);
                    level.decls.add(new Decl(e, level, order++));
                }
            }
        }
    }

    /** The {@code input-type-annotations} the package's modules ask for, strip or preserve, or null. */
    private String inputAnnotations;

    private static final Set<String> TOP_LEVEL = Set.of("template", "function", "variable", "param", "attribute-set",
            "output", "character-map", "namespace-alias", "strip-space", "preserve-space", "decimal-format", "key",
            "mode", "accumulator", "global-context-item", "import-schema", "expose", "use-package");

    private String href(XElem e) {
        checkAttributes(e);
        empty(e);
        String h = e.attr("href");
        if (h == null) throw err(e, "XTSE0010", "xsl:" + e.name.local() + " needs an href attribute");
        return Uris.resolve(h, e.base);
    }

    /** One {@code xsl:use-package}: the package it uses, its {@code xsl:accept} elements and its overriding declarations. */
    private static final class Use {
        final XElem e;
        final Build pkg;
        final Exposure accepts = new Exposure();
        final List<XElem> overrides = new ArrayList<>();

        Use(XElem e, Build pkg) {
            this.e = e;
            this.pkg = pkg;
        }
    }

    private final List<Use> uses = new ArrayList<>();
    /** The use each declaration inside an {@code xsl:override} belongs to. */
    private final Map<XElem, Use> overrideOf = new IdentityHashMap<>();

    private static final Set<String> OVERRIDABLE = Set.of("template", "function", "variable", "param", "attribute-set");

    /** {@code xsl:use-package}: reads and declares the package it names, then its accept and override children. */
    private void usePackage(XElem e, Level level, Deque<String> chain) {
        checkAttributes(e);
        String name = e.attr("name");
        if (name == null) throw err(e, "XTSE0010", "xsl:use-package needs a name attribute");
        String version = e.attr("package-version");
        if (version != null && !Versions.validRange(version)) throw err(e, "XTSE0020", "\"" + version + "\" is not a version range");
        String found = null;
        for (String spelling : packageCandidates(e.module.spelling)) {
            XElem r;
            try {
                r = load(spelling, e);
            } catch (StaticError x) {
                continue;
            }
            if (!r.is("package")) continue;
            new Build(this).shadows(r);
            if (!name.trim().equals(trim(r.attr("name")))) continue;
            String have = trim(r.attr("package-version"));
            if (have == null) have = "1";
            if (!Versions.valid(have) || version != null && !Versions.matches(version, have)) continue;
            if (chain.contains(spelling)) throw err(e, "XTSE3005", "the package " + name + " uses itself");
            found = spelling;
            break;
        }
        if (found == null) throw err(e, "XTSE3000", "no package " + name + " is listed");
        Build pkg = new Build(this);
        chain.push(found);
        pkg.readPackage(load(found, e), chain);
        chain.pop();
        Use u = new Use(e, pkg);
        uses.add(u);
        if (hasText(e)) throw err(e, "XTSE0010", "xsl:use-package holds no text");
        for (XElem c : e.elements()) {
            if (!stat(c)) continue;
            if (c.is("override")) {
                checkAttributes(c);
                if (hasText(c)) throw err(c, "XTSE0010", "xsl:override holds no text");
                for (XElem d : c.elements()) {
                    if (!stat(d)) continue;
                    if (!d.isXsl() || !OVERRIDABLE.contains(d.name.local())) {
                        throw err(d, "XTSE0010", "xsl:override holds no " + d.name.lexical());
                    }
                    checkAttributes(d);
                    descend(d);
                    scanModes(d);
                    level.decls.add(new Decl(d, level, order++));
                    u.overrides.add(d);
                    overrideOf.put(d, u);
                }
            } else if (c.is("accept")) {
                checkAttributes(c);
                u.accepts.add(c, Set.of("public", "private", "final", "abstract", "hidden"), "XTSE3032");
            } else {
                throw err(c, "XTSE0010", "xsl:use-package holds no " + c.name.lexical());
            }
        }
    }

    /**
     * The modules that may be packages, in the order {@code xsl:use-package} looks: those in the directory of the module
     * {@code from} first, then the others, each group by name. A module whose bytes do not hold {@code package} is left out
     * unparsed.
     */
    private List<String> packageCandidates(String from) {
        if (user != null) return user.packageCandidates(from);
        if (packageCandidates == null) {
            packageCandidates = new ArrayList<>();
            for (String spelling : new java.util.TreeSet<>(files.names())) {
                if (!spelling.endsWith(".xsl") && !spelling.endsWith(".xslt") && !spelling.endsWith(".xml")) continue;
                if (trees.containsKey(spelling) || mentionsPackage(spelling)) packageCandidates.add(spelling);
            }
        }
        String dir = from.substring(0, from.lastIndexOf('/') + 1);
        List<String> out = new ArrayList<>();
        for (String s : packageCandidates) if (s.startsWith(dir) && s.indexOf('/', dir.length()) < 0) out.add(s);
        for (String s : packageCandidates) if (!out.contains(s)) out.add(s);
        return out;
    }

    private List<String> packageCandidates;

    private static final byte[] PACKAGE = "package".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    /** Whether the bytes of {@code spelling}, up to the module limit, hold the word {@code package}. */
    private boolean mentionsPackage(String spelling) {
        try (java.io.InputStream in = files.open(spelling).orElse(null)) {
            if (in == null) return false;
            byte[] b = in.readNBytes((int) Math.min(maxModuleBytes, Integer.MAX_VALUE - 8));
            outer:
            for (int i = 0; i + PACKAGE.length <= b.length; i++) {
                for (int k = 0; k < PACKAGE.length; k++) if (b[i + k] != PACKAGE[k]) continue outer;
                return true;
            }
            return false;
        } catch (java.io.IOException x) {
            return false;
        }
    }


    /** A literal result element as a stylesheet: one template rule for the root, whose body it is. */
    private XElem simplified(XElem root) {
        XElem s = new XElem(new QName(Names.XSL, "stylesheet", "xsl"), root.ns, root.module, root.line, root.column, false, root.base);
        s.attrs.put(QName.of("", "version"), root.xslAttr("version"));
        XElem t = new XElem(new QName(Names.XSL, "template", "xsl"), root.ns, root.module, root.line, root.column, false, root.base);
        t.attrs.put(QName.of("", "match"), "/");
        t.parent = s;
        s.children.add(t);
        root.parent = t;
        t.children.add(root);
        root.module.root = s;
        return s;
    }

    /** The static phase on {@code e}'s descendants. */
    private void descend(XElem e) {
        for (Object o : List.copyOf(e.children)) {
            if (o instanceof XElem c) {
                if (!stat(c)) {
                    e.children.remove(c);
                    continue;
                }
                descend(c);
            }
        }
    }

    /** The static phase on {@code e}: its shadow attributes, what it inherits, its {@code use-when}; false when excluded. */
    private boolean stat(XElem e) {
        inherit(e);
        shadows(e);
        props(e);
        String uw = e.std("use-when");
        if (uw == null) return true;
        // an unknown declaration in forwards-compatible mode is ignored with all its attributes
        if (e.isXsl() && e.forwards() && e.parent != null && e.parent.parent == null && !ATTRIBUTES.containsKey(e.name.local())) {
            return true;
        }
        Sequence v = evalStatic(e, stdName(e, "use-when"), uw);
        return Values.ebv(v.iterate(), -1);
    }

    private static QName stdName(XElem e, String local) {
        return e.isXsl() ? QName.of("", local) : QName.of(Names.XSL, local);
    }

    private static void inherit(XElem e) {
        XElem p = e.parent;
        if (p == null) return;
        e.version = p.version;
        e.xpathNs = p.xpathNs;
        e.collation = p.collation;
        e.expandText = p.expandText;
        e.defaultMode = p.defaultMode;
        e.excluded = p.excluded;
        e.extensions = p.extensions;
    }

    private void shadows(XElem e) {
        if (!e.isXsl()) return;
        List<QName> shadow = null;
        for (QName n : e.attrs.keySet()) {
            boolean s = n.uri().isEmpty();
            if (s && n.local().startsWith("_") && n.local().length() > 1) {
                if (shadow == null) shadow = new ArrayList<>();
                shadow.add(n);
            }
        }
        if (shadow == null) return;
        for (QName n : shadow) {
            String text = e.attrs.remove(n);
            QName real = new QName(n.uri(), n.local().substring(1), n.prefix());
            String value = staticAvt(e, n, text);
            e.attrs.put(real, value);
            int[] at = e.attrAt.get(n);
            if (at != null) e.attrAt.put(real, at);
        }
    }

    private static final java.util.regex.Pattern DECIMAL = java.util.regex.Pattern.compile("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)");

    /** The value of {@code text} as an {@code xs:decimal}, or null when it is not one. */
    private static BigDecimal decimal(String text) {
        String t = text.strip();
        return DECIMAL.matcher(t).matches() ? new BigDecimal(t) : null;
    }

    private void props(XElem e) {
        String v = e.std("version");
        if (v != null) {
            e.version = decimal(v);
            if (e.version == null) throw err(e, "XTSE0110", "the version \"" + v + "\" is not a decimal");
        }
        String x = e.std("xpath-default-namespace");
        if (x != null) e.xpathNs = x.trim();
        String t = e.std("expand-text");
        if (t != null) e.expandText = bool(e, "expand-text", t);
        String m = e.std("default-mode");
        if (m != null) {
            defaultModeRefs.add(e);
            String s = m.trim();
            e.defaultMode = s.equals("#unnamed") ? s : Names.eqName(s, e.namespaces(), at(e), "XTSE0020").eqName();
        }
        String dc = e.std("default-collation");
        if (dc != null) {
            // the first collation the engine has; the UCA is not one of them yet
            Collation first = null;
            for (String u : dc.trim().split("\\s+")) {
                if (!u.isEmpty() && first == null) first = Collation.named(Uris.resolve(u, e.base));
            }
            if (first == null) throw err(e, "XTSE0125", "default-collation names no collation the engine has");
            e.collation = first;
        }
        String ex = e.std("exclude-result-prefixes");
        if (ex != null) e.excluded = prefixes(e, ex, e.excluded, "XTSE0808", "XTSE0809");
        String ext = e.std("extension-element-prefixes");
        if (ext != null) {
            e.extensions = prefixes(e, ext, e.extensions, "XTSE1430", "XTSE1430");
            Set<String> both = new HashSet<>(e.excluded);
            both.addAll(e.extensions);
            e.excluded = both;
        }
    }

    private Set<String> prefixes(XElem e, String list, Set<String> inherited, String undeclared, String noDefault) {
        Set<String> out = new HashSet<>(inherited);
        for (String p : list.trim().split("\\s+")) {
            if (p.isEmpty()) continue;
            if (p.equals("#all")) {
                out.addAll(e.ns.values());
                continue;
            }
            if (p.equals("#default")) {
                String d = e.ns.get("");
                if (d == null) throw err(e, noDefault, "#default names no default namespace here");
                out.add(d);
                continue;
            }
            String u = e.ns.get(p);
            if (u == null) throw err(e, undeclared, "the prefix " + p + " is not declared");
            out.add(u);
        }
        return out;
    }

    private void staticDecl(XElem e, Level level) {
        QName name = qname(e, "name");
        String as = e.attr("as");
        Convert conv = as == null ? null : new Convert(type(e, as), e.compat());
        String select = e.attr("select");
        boolean required = e.is("param") && yes(e, "required", false);
        if (!e.elements().isEmpty() || hasText(e)) {
            if (select != null) throw err(e, "XTSE0620", "a variable with a select attribute has no content");
            throw err(e, "XTSE0010", "a static variable takes its value from select");
        }
        if (required && select != null) throw err(e, "XTSE0010", "a required static parameter has no default value");
        String visibility = trim(e.attr("visibility"));
        if (visibility != null && !visibility.equals("private")) throw err(e, "XTSE0020", "a static variable is private");
        boolean supplied = e.is("param") && staticParams.containsKey(name);
        Sequence v = null;
        // a supplied value stands in for the default, whose select is then neither read nor evaluated
        if (!required && !supplied && select != null) {
            v = evalStatic(e, QName.of("", "select"), select);
            if (conv != null) {
                try {
                    v = convertStatic(conv, v, at(e));
                } catch (XdmError x) {
                    if (!e.is("param")) throw x;
                    throw err(e, "XTDE0050", "no value is given for the static parameter $" + name.lexical() + ", whose default has another type");
                }
            }
        } else if (!required && !supplied) {
            if (conv != null && !conv.type().occurrence().allows(0)) {
                throw err(e, "XTDE0700", "no value is given for the static parameter $" + name.lexical());
            }
            v = conv == null ? StringValue.of("") : dev.rail8.xslt.xdm.Items.EMPTY;
        }
        if (supplied) {
            v = staticParams.get(name);
            if (conv != null) v = convertStatic(conv, v, at(e));
        } else if (required) {
            throw err(e, "XTDE0050", "no value is given for the required static parameter $" + name.lexical());
        }
        StaticDecl earlier = staticDecls.get(name);
        boolean lower = earlier != null && imports(earlier.level, level);
        if (earlier != null && earlier.level != level && !lower && !consistent(earlier, e, supplied, v)) {
            throw err(e, "XTSE3450", "the static variable $" + name.lexical() + " differs from the one it overrides");
        }
        staticConst.put(e, v);
        if (lower) return;
        staticDecls.put(name, new StaticDecl(e, level, supplied, v));
        Integer i = staticIndex.get(name);
        if (i != null) staticValues.set(i, v);
        else {
            staticIndex.put(name, staticValues.size());
            staticValues.add(v);
        }
    }

    /** A static variable or parameter as declared: in which level, whether its value was supplied, and its value. */
    private record StaticDecl(XElem e, Level level, boolean supplied, Sequence value) { }

    private final Map<QName, StaticDecl> staticDecls = new HashMap<>();

    /** Whether {@code level} imports {@code inner}, directly or through the levels it imports. */
    private static boolean imports(Level level, Level inner) {
        for (Level l : level.imports) if (l == inner || imports(l, inner)) return true;
        return false;
    }

    /**
     * Whether static declaration {@code e}, of higher import precedence, agrees with {@code earlier}: both variables or
     * both parameters, and, unless a parameter's value was supplied, equal values holding no function.
     */
    private boolean consistent(StaticDecl earlier, XElem e, boolean supplied, Sequence v) {
        if (!earlier.e.name.equals(e.name)) return false;
        if (supplied && earlier.supplied) return true;
        Ctx c = new Ctx(folds.get(), Compiled.buildEnv(new Sequence[0], null, xml), new Sequence[0]);
        for (SequenceIterator it = v.iterate(); ; ) {
            Item item = it.next();
            if (item == null) break;
            if (item instanceof FunctionItem) return false;
        }
        return Values.deepEqual(earlier.value, v, c, at(e));
    }

    private Sequence convertStatic(Convert conv, Sequence v, int at) {
        Ctx c = new Ctx(folds.get(), Compiled.buildEnv(new Sequence[0], null, xml), new Sequence[0]);
        return conv.apply(v, c, "XTTE0590", at);
    }

    /** XTSE0260 unless {@code e} is empty: no children, but whitespace that {@code xml:space} does not keep. */
    private static void empty(XElem e) {
        for (Object o : e.children) {
            if (o instanceof XElem.Text t && !e.preserve && Emit.whitespace(t.text())) continue;
            throw err(e, "XTSE0260", "xsl:" + e.name.local() + " is empty");
        }
    }

    private static boolean hasText(XElem e) {
        for (Object o : e.children) if (o instanceof XElem.Text t && !Emit.whitespace(t.text())) return true;
        return false;
    }

    /** The value of a static expression of {@code e}. */
    private Sequence evalStatic(XElem e, QName attr, String text) {
        Lower lower = new Lower(this::function, staticIndex, check);
        Code code = expr(e, attr, text, lower, true);
        Sequence[] values = staticValues.toArray(new Sequence[0]);
        Run run = folds.get();
        Ctx c = new Ctx(run, Compiled.buildEnv(values, e.base, xml), new Sequence[lower.frameSize()]);
        return c.hold(code.iterate(c));
    }

    private String staticAvt(XElem e, QName attr, String text) {
        List<Avt.Part> parts;
        try {
            parts = Avt.parse(text);
        } catch (StaticError x) {
            throw new StaticError(x.code, x.getMessage(), e.where(attr));
        }
        StringBuilder b = new StringBuilder();
        for (Avt.Part p : parts) {
            if (!p.expression()) {
                b.append(p.text());
                continue;
            }
            if (Avt.blank(p.text())) continue;
            Sequence v = evalStatic(e, attr, p.text());
            b.append(Inst.joined(v.iterate(), " ", false, -1));
        }
        return b.toString();
    }

    // ================================================================== expressions

    private int at(XElem e) { return positions.add(e.module.spelling, e.line, e.column, ""); }

    private StaticContext context(XElem e) {
        StaticContext c = e.context;
        if (c != null) return c;
        Map<String, String> ns = new HashMap<>(e.ns);
        ns.remove("");
        c = new StaticContext(ns, e.xpathNs, Names.FN, e.compat());
        e.context = c;
        return c;
    }

    /** The code of {@code text}, an expression written in attribute {@code attr} of {@code e} (null for text). */
    private Code expr(XElem e, QName attr, String text, Lower lower, boolean isStatic) {
        int[] where = attr == null ? null : e.attrAt.get(attr);
        int line = where == null ? e.line : where[0];
        int column = where == null ? e.column : where[1];
        return expr(e, text, lower, isStatic, line, column);
    }

    private Code expr(XElem e, String text, Lower lower, boolean isStatic, int line, int column) {
        int base = positions.add(e.module.spelling, line, column, text);
        Ast ast = parse(e, text, base);
        return code(e, ast, base, lower, isStatic);
    }

    private Ast parse(XElem e, String text, int base) {
        if (text.contains("last")) sawLast = true;
        try {
            return XPathParser.parse(text, context(e));
        } catch (XdmError x) {
            throw new XdmError(x.code(), x.getMessage(), x.offset() < 0 ? base : base + x.offset());
        }
    }

    private Code code(XElem e, Ast ast, int base, Lower lower, boolean isStatic) {
        XElem savedScope = scope;
        boolean savedStatic = scopeStatic;
        scope = e;
        scopeStatic = isStatic;
        try {
            lower.base(base);
            Expr x = lower.lower(ast);
            StaticContext sc = context(e);
            return Compiled.code(x, xml.names(), p -> p.isEmpty() ? sc.defaultElementNamespace() : sc.namespace(p),
                    e.compat(), e.collation, decimalFormats, xml, folds, regexes, check, (n, a) -> n.uri().equals(Names.XSL) && n.local().equals("original") ? null : function(e, isStatic, n, a));
        } finally {
            scope = savedScope;
            scopeStatic = savedStatic;
        }
    }

    /** The function a call names in the current scope. */
    private Callable function(QName name, Integer arity) { return function(scope, scopeStatic, name, arity); }

    /** The function {@code name#arity} as the element {@code e} sees it, in a static expression when {@code isStatic}. */
    private Callable function(XElem e, boolean isStatic, QName name, int arity) {
        Callable c = find(e, isStatic, name, arity);
        if (keying && c != null && !sameInEveryRun(c, name, arity)) runBound = true;
        return c;
    }

    /** The library's functions whose result may differ between runs although they read no context. */
    private static final Set<String> RUN_BOUND = Set.of("generate-id", "function-lookup", "trace", "transform", "load-xquery-module");

    /**
     * Whether a call of {@code c} gives the same in every run of the program for the same arguments and focus:
     * {@code current()}, or a function the library defines that reads nothing of the run besides them.
     */
    private static boolean sameInEveryRun(Callable c, QName name, int arity) {
        boolean fn = name.uri().equals(Names.FN);
        if (fn && name.local().equals("current") && arity == 0) return true;
        return c instanceof dev.rail8.xslt.run.Builtin b && !b.readsContext() && Library.INSTANCE.lookup(name, arity) != null
                && !(fn && RUN_BOUND.contains(name.local()));
    }

    private Callable find(XElem e, boolean isStatic, QName name, int arity) {
        if (inPattern && arity == 0 && name.uri().equals(Names.FN)
                && (name.local().equals("current-group") || name.local().equals("current-grouping-key"))) {
            throw err(e, name.local().equals("current-group") ? "XTSE1060" : "XTSE1070", "fn:" + name.local() + " is called in a pattern");
        }
        if (!isStatic && name.uri().equals(Names.XSL) && name.local().equals("original") && e != null) {
            Comp o = original(e);
            return o != null && o.kind.equals("function") && o.arity == arity ? (Callable) o.target : null;
        }
        XFunctions.Scope s = new XFunctions.Scope(e == null ? Map.of() : e.namespaces(), isStatic,
                (n, a) -> functions.containsKey(Sheet.key(n, a)), e == null ? null : e.base, keys);
        Callable c = XFunctions.lookup(name, arity, s);
        if (c != null) return c;
        c = Library.INSTANCE.lookup(name, arity);
        if (c != null) return c;
        if (isStatic) return null;
        UserFunction f = functions.get(Sheet.key(name, arity));
        if (f != null) return (Callable) resolve(f);
        // With XSLT 1.0 behaviour, a call to an extension function that is not available fails only when it runs.
        if (e != null && e.compat() && !reserved(name.uri())) {
            return XFunctions.fail(name, arity, "XTDE1425", "the extension function " + name.eqName() + "#" + arity + " is not available");
        }
        return null;
    }

    private SequenceType type(XElem e, String text) {
        int base = positions.add(e.module.spelling, e.line, e.column, text);
        try {
            return XPathParser.sequenceType(text, context(e));
        } catch (XdmError x) {
            throw new XdmError(x.code(), x.getMessage(), x.offset() < 0 ? base : base + x.offset());
        }
    }

    private Convert as(XElem e) {
        String as = e.attr("as");
        return as == null ? null : new Convert(type(e, as), e.compat());
    }

    private QName qname(XElem e, String attr) {
        String v = e.attr(attr);
        if (v == null) throw err(e, "XTSE0010", "xsl:" + e.name.local() + " needs a " + attr + " attribute");
        return Names.eqName(v, e.namespaces(), at(e), "XTSE0020", "XTSE0280");
    }

    private static String trim(String s) { return s == null ? null : s.trim(); }

    private boolean bool(XElem e, String attr, String v) {
        return switch (v.trim()) {
            case "yes", "true", "1" -> true;
            case "no", "false", "0" -> false;
            default -> {
                if (e.forwards()) yield false;
                throw err(e, "XTSE0020", "the value of " + attr + " must be yes or no, not \"" + v + "\"");
            }
        };
    }

    private boolean yes(XElem e, String attr, boolean otherwise) {
        String v = e.attr(attr);
        return v == null ? otherwise : bool(e, attr, v);
    }

    /** An attribute value template of {@code e}. */
    private Code avt(XElem e, String attr, Lower lower) {
        QName n = QName.of("", attr);
        String text = e.attrs.get(n);
        return text == null ? null : avt(e, n, text, lower);
    }

    private Code avt(XElem e, QName attr, String text, Lower lower) {
        List<Avt.Part> parts;
        try {
            parts = Avt.parse(text);
        } catch (StaticError x) {
            throw new StaticError(x.code, x.getMessage(), e.where(attr));
        }
        int[] where = e.attrAt.get(attr);
        int line = where == null ? e.line : where[0];
        int column = where == null ? e.column : where[1];
        return avt(e, parts, text, lower, line, column, false);
    }

    private Code avt(XElem e, List<Avt.Part> parts, String text, Lower lower, int line, int column, boolean tvt) {
        int base = positions.add(e.module.spelling, line, column, text);
        List<String> fixed = new ArrayList<>();
        List<Code> exprs = new ArrayList<>();
        StringBuilder b = new StringBuilder();
        for (Avt.Part p : parts) {
            if (!p.expression()) {
                b.append(p.text());
                continue;
            }
            if (Avt.blank(p.text())) continue;
            Ast ast = parse(e, p.text(), base + p.offset());
            fixed.add(b.toString());
            b.setLength(0);
            exprs.add(code(e, ast, base + p.offset(), lower, false));
        }
        fixed.add(b.toString());
        if (exprs.isEmpty()) return Avt.constant(base, fixed.getFirst());
        return new Avt(base, fixed.toArray(new String[0]), exprs.toArray(new Code[0]), e.compat() && !tvt);
    }

    // ================================================================== attributes allowed

    private static final Set<String> STANDARD = Set.of("default-collation", "default-mode", "default-validation",
            "exclude-result-prefixes", "expand-text", "extension-element-prefixes", "use-when", "version",
            "xpath-default-namespace");

    private static final Map<String, Set<String>> ATTRIBUTES = new HashMap<>();

    private static void allow(String element, String attributes) {
        ATTRIBUTES.put(element, attributes.isEmpty() ? Set.of() : Set.of(attributes.split(" ")));
    }

    static {
        allow("analyze-string", "select regex flags");
        allow("apply-imports", "");
        allow("apply-templates", "select mode");
        allow("assert", "test select error-code");
        allow("attribute", "name namespace select separator type validation");
        allow("attribute-set", "name use-attribute-sets visibility streamable");
        allow("break", "select");
        allow("call-template", "name");
        allow("catch", "errors select");
        allow("character-map", "name use-character-maps");
        allow("choose", "");
        allow("comment", "select");
        allow("context-item", "as use");
        allow("copy", "select copy-namespaces inherit-namespaces use-attribute-sets type validation");
        allow("copy-of", "select copy-accumulators copy-namespaces type validation");
        allow("decimal-format", "name decimal-separator grouping-separator infinity minus-sign exponent-separator NaN "
                + "percent per-mille zero-digit digit pattern-separator");
        allow("document", "validation type");
        allow("element", "name namespace inherit-namespaces use-attribute-sets type validation");
        allow("evaluate", "xpath as base-uri with-params context-item namespace-context schema-aware");
        allow("expose", "component names visibility");
        allow("accept", "component names visibility");
        allow("fallback", "");
        allow("for-each", "select");
        allow("for-each-group", "select group-by group-adjacent group-starting-with group-ending-with composite collation");
        allow("fork", "");
        allow("function", "name as visibility streamability override-extension-function override new-each-time cache");
        allow("global-context-item", "as use");
        allow("if", "test");
        allow("import", "href");
        allow("import-schema", "namespace schema-location");
        allow("include", "href");
        allow("iterate", "select");
        allow("key", "name match use composite collation");
        allow("map", "");
        allow("map-entry", "key select");
        allow("matching-substring", "");
        allow("non-matching-substring", "");
        allow("merge", "");
        allow("merge-action", "");
        allow("merge-key", "select lang order collation case-order data-type");
        allow("merge-source", "name for-each-item for-each-source select streamable use-accumulators sort-before-merge validation type");
        allow("message", "select terminate error-code");
        allow("mode", "name streamable use-accumulators on-no-match on-multiple-match warning-on-no-match "
                + "warning-on-multiple-match typed visibility");
        allow("namespace", "name select");
        allow("namespace-alias", "stylesheet-prefix result-prefix");
        allow("next-iteration", "");
        allow("next-match", "");
        allow("number", "value select level count from format lang letter-value ordinal start-at grouping-separator grouping-size");
        allow("on-completion", "select");
        allow("on-empty", "select");
        allow("on-non-empty", "select");
        allow("otherwise", "");
        String output = "method allow-duplicate-names build-tree byte-order-mark cdata-section-elements doctype-public "
                + "doctype-system encoding escape-uri-attributes html-version include-content-type indent item-separator "
                + "json-node-output-method media-type normalization-form omit-xml-declaration parameter-document standalone "
                + "suppress-indentation undeclare-prefixes use-character-maps";
        allow("output", "name version " + output);
        allow("output-character", "character string");
        allow("override", "");
        allow("package", "id name package-version input-type-annotations declared-modes");
        allow("param", "name select as required tunnel static");
        allow("perform-sort", "select");
        allow("preserve-space", "elements");
        allow("processing-instruction", "name select");
        allow("result-document", "format href validation type output-version " + output);
        allow("sequence", "select");
        allow("sort", "select lang order collation stable case-order data-type");
        allow("source-document", "href streamable use-accumulators validation type");
        allow("strip-space", "elements");
        allow("stylesheet", "id input-type-annotations");
        allow("transform", "id input-type-annotations");
        allow("template", "match name priority mode as visibility");
        allow("text", "disable-output-escaping");
        allow("try", "select rollback-output");
        allow("use-package", "name package-version");
        allow("value-of", "select separator disable-output-escaping");
        allow("variable", "name select as static visibility");
        allow("when", "test");
        allow("where-populated", "");
        allow("with-param", "name select as tunnel");
        allow("accumulator", "name initial-value as streamable");
        allow("accumulator-rule", "match phase select");
    }

    /** XTSE0090 for an attribute an XSLT element does not have. */
    private static void checkAttributes(XElem e) {
        if (!e.isXsl() || e.forwards()) return;
        Set<String> allowed = ATTRIBUTES.get(e.name.local());
        if (allowed == null) return;
        for (QName n : e.attrs.keySet()) {
            if (n.uri().isEmpty()) {
                boolean local = (e.is("variable") || e.is("param")) && e.parent != null && !topLevel(e.parent)
                        && (n.local().equals("static") || n.local().equals("visibility"));
                if (local || !allowed.contains(n.local()) && !STANDARD.contains(n.local())) {
                    throw err(e, "XTSE0090", "xsl:" + e.name.local() + " has no attribute " + n.local());
                }
            } else if (Names.XSL.equals(n.uri())) {
                throw err(e, "XTSE0090", "xsl:" + e.name.local() + " has an attribute in the XSLT namespace: " + n.lexical());
            }
        }
    }

    /** Whether the children of {@code e} are declarations: a stylesheet module or xsl:override. */
    private static boolean topLevel(XElem e) {
        return e.isXsl() && (e.is("stylesheet") || e.is("transform") || e.is("package") || e.is("override"));
    }

    // ================================================================== declarations

    private void declare() {
        declareDecimalFormats();
        mode(Names.UNNAMED);
        for (Use u : uses) accept(u);
        for (Decl d : decls) {
            check.run();
            XElem e = d.e();
            switch (e.name.local()) {
                case "template" -> declareTemplate(d);
                case "function" -> declareFunction(d);
                case "variable", "param" -> declareGlobal(d);
                case "attribute-set" -> {
                    QName n = qname(e, "name");
                    if (reserved(n.uri())) throw err(e, "XTSE0080", "the namespace of " + n.lexical() + " is reserved");
                    owned(e, "attribute-set", n, 0);
                    AttributeSets.Set set = attributeSetDecls.containsKey(n) ? attributeSets.get(n) : new AttributeSets.Set(n);
                    attributeSets.put(n, set);
                    declOf.put(set, e);
                    attributeSetDecls.computeIfAbsent(n, k -> new ArrayList<>()).add(d);
                }
                case "mode" -> declareMode(d);
                case "output" -> declareOutput(d);
                case "character-map" -> characterMaps.computeIfAbsent(qname(e, "name"), k -> new ArrayList<>()).add(d);
                case "namespace-alias" -> declareAlias(d);
                case "import-schema" -> throw new UnsupportedOperationException("xsl:import-schema");
                case "strip-space", "preserve-space" -> declareSpace(d);
                case "global-context-item" -> declareGlobalItem(e);
                case "key" -> keyDecls.computeIfAbsent(qname(e, "name"), k -> new ArrayList<>()).add(d);
                default -> { }
            }
        }
        resolveModes();
        for (QName n : modeNames) mode(n);
        for (Mode m : modes.values()) if (!acceptedModes.contains(m)) m.top = top.precedence;
        components();
        for (Use u : uses) overrides(u);
        for (Exposure.Rule r : expose().rules) {
            for (Exposure.Token t : r.tokens()) {
                if (t.kind() != Exposure.EXPLICIT) continue;
                boolean any = false;
                for (Comp c : comps.values()) any |= !c.param && (r.kind() == null || r.kind().equals(c.kind)) && t.matches(c.name, c.arity);
                if (!any) throw err(r.e(), "XTSE3020", "no component of the package is named " + t.text());
            }
        }
        if (user == null) {
            for (Comp c : comps.values()) {
                if (c.visibility.equals("abstract")) {
                    throw err(c.decl, "XTSE3080", "the stylesheet's " + c.kind + " " + c.name.lexical() + " is abstract");
                }
            }
        }
        if (declaredModes) {
            for (XElem e : defaultModeRefs) {
                Mode m = e.defaultMode.equals("#unnamed") ? modes.get(Names.UNNAMED) : modes.get(eqName(e.defaultMode));
                if (m == null || !m.declared && !acceptedModes.contains(m)) {
                    throw err(e, "XTSE3085", "the default mode " + e.defaultMode + " is not declared");
                }
            }
        }
    }

    /** What the package's {@code xsl:global-context-item} declares: required, optional or absent, and a type or null. */
    private record GlobalItem(String use, SequenceType type, boolean compat) { }

    private static final GlobalItem ANY_GLOBAL_ITEM = new GlobalItem("optional", null, false);

    private GlobalItem globalItem;
    private final Set<Module> globalItemModules = new HashSet<>();

    /**
     * Reads an {@code xsl:global-context-item}: at most one in a module, and all those of a package alike. A library
     * package ignores it, unless it requires a global context item, which only the top-level package can see.
     */
    private void declareGlobalItem(XElem e) {
        empty(e);
        if (!globalItemModules.add(e.module)) throw err(e, "XTSE3087", "a module holds two xsl:global-context-item declarations");
        String use = trim(e.attr("use"));
        if (use == null) use = "optional";
        if (!Set.of("required", "optional", "absent").contains(use)) throw err(e, "XTSE0020", "use cannot be \"" + use + "\"");
        String as = e.attr("as");
        SequenceType type = null;
        if (as != null) {
            if (use.equals("absent")) throw err(e, "XTSE3089", "an absent global context item has no type");
            type = type(e, as);
            if (type.occurrence() != Occurrence.ONE) throw err(e, "XTSE0020", "\"" + as + "\" is not an item type");
            if (type.item() instanceof ItemType.AnyItem) type = null;
        }
        GlobalItem g = new GlobalItem(use, type, e.compat());
        if (globalItem != null && !globalItem.equals(g)) {
            throw err(e, "XTSE3087", "the xsl:global-context-item declarations of the package differ");
        }
        globalItem = g;
        if (user != null && use.equals("required")) {
            throw err(e, "XTTE0590", "a library package cannot require a global context item");
        }
    }

    // ================================================================== packages

    /** A component this package holds: its kind, name and arity, what implements it, its visibility here. */
    private record Comp(String kind, QName name, int arity, Object target, String visibility, XElem decl, boolean param) {
        String key() { return Build.key(kind, name, arity); }
    }

    private static String key(String kind, QName name, int arity) {
        return kind + " " + name.eqName() + (kind.equals("function") ? "#" + arity : "");
    }

    /** The package's components that are not hidden, by kind, name and arity: its own and those it accepts. */
    private final Map<String, Comp> comps = new LinkedHashMap<>();
    /** The keys of the components the package accepts from the packages it uses. */
    private final Set<String> acceptedKeys = new HashSet<>();
    private final Set<Mode> acceptedModes = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    /** The declaration of each of the package's own components. */
    private final Map<Object, XElem> declOf = new IdentityHashMap<>();
    /** How many declarations of the package name each component: an overriding one must be the only one. */
    private final Map<String, Integer> declCount = new HashMap<>();
    /** Each overriding declaration, to the component of the used package it overrides. */
    private final Map<XElem, Comp> originals = new IdentityHashMap<>();
    /** The elements whose {@code default-mode} names a mode, which a package with declared modes must declare. */
    private final List<XElem> defaultModeRefs = new ArrayList<>();
    /** The import precedence the template rules of this package's overrides have in each mode of a used package. */
    private final Map<Mode, Integer> overridePrecedence = new IdentityHashMap<>();

    /** Notes the modes that {@code e} and its descendants name, so that the package's modes are known when it is declared. */
    private void scanModes(XElem e) {
        if (e.isXsl() && (e.is("template") || e.is("apply-templates")) && e.attr("mode") != null) {
            for (String t : e.attr("mode").trim().split("\\s+")) {
                if (t.isEmpty() || t.startsWith("#")) continue;
                try {
                    QName n = Names.eqName(t, e.namespaces(), at(e), "XTSE0550");
                    modeNames.add(n);
                    if (e.is("template") && e.attr("match") != null) ruleModeNames.add(n);
                } catch (RuntimeException x) {
                    // compiling the element reports it
                }
            }
        }
        if (!e.defaultMode.equals("#unnamed")) modeNames.add(eqName(e.defaultMode));
        for (XElem c : e.elements()) scanModes(c);
    }

    /** The mode names the package's declarations use, and those its template rules list. */
    private final Set<QName> modeNames = new LinkedHashSet<>();
    private final Set<QName> ruleModeNames = new HashSet<>();

    /** The modes no {@code xsl:mode} declares whose visibility an {@code xsl:expose} sets. */
    private final Set<Mode> exposedModes = new HashSet<>();

    /** The kind of component a declaration declares. */
    private static String kind(XElem e) {
        return e.is("param") ? "variable" : e.name.local();
    }

    /** Notes an own declaration of a component: one the package accepts by the same name is XTSE3050. */
    private void owned(XElem e, String kind, QName name, int arity) {
        String k = key(kind, name, arity);
        declCount.merge(k, 1, Integer::sum);
        if (acceptedKeys.contains(k) && !overrideOf.containsKey(e)) {
            throw err(e, "XTSE3050", "the package already accepts the " + kind + " " + name.lexical() + " from a package it uses");
        }
        XElem first = firstDecl.putIfAbsent(k, e);
        if (first != null && first != e && (overrideOf.containsKey(e) != overrideOf.containsKey(first) || !kind.equals("attribute-set")
                && overrideOf.containsKey(e))) {
            throw err(e, "XTSE3055", "an overriding " + kind + " " + name.lexical() + " has the name of another declaration");
        }
    }

    /** The first declaration of each component the package declares, by kind, name and arity. */
    private final Map<String, XElem> firstDecl = new HashMap<>();

    /** The components a use accepts: each with the visibility its {@code xsl:accept} elements give, or private or hidden. */
    private void accept(Use u) {
        Set<String> overridden = new HashSet<>();
        for (XElem d : u.overrides) {
            if (d.is("template") && d.attr("name") == null) continue;
            QName n = qname(d, "name");
            overridden.add(key(kind(d), n, d.is("function") ? arity(d) : 0));
        }
        for (Exposure.Rule r : u.accepts.rules) {
            for (Exposure.Token t : r.tokens()) {
                if (t.kind() != Exposure.EXPLICIT) continue;
                boolean any = false;
                for (Comp c : u.pkg.comps.values()) {
                    if (c.param || r.kind() != null && !r.kind().equals(c.kind) || !t.matches(c.name, c.arity)) continue;
                    any = true;
                    if (overridden.contains(c.key())) throw err(r.e(), "XTSE3051", "the " + c.kind + " " + t.text() + " is both accepted and overridden");
                }
                if (!any) throw err(r.e(), "XTSE3030", "the package used has no component named " + t.text());
            }
        }
        for (Comp c : u.pkg.comps.values()) {
            if (overridden.contains(c.key())) continue;
            String v = accepted(u, c);
            if (v.equals("hidden")) continue;
            if (comps.containsKey(c.key())) {
                throw err(u.e, "XTSE3050", "two packages used give the " + c.kind + " " + c.name.lexical());
            }
            Comp a = new Comp(c.kind, c.name, c.arity, c.target, v, c.decl, c.param);
            comps.put(a.key(), a);
            acceptedKeys.add(a.key());
            switch (c.kind) {
                case "template" -> named.put(c.name, (Template) c.target);
                case "function" -> functions.put(Sheet.key(c.name, c.arity), (UserFunction) c.target);
                case "variable" -> globalIndex.put(c.name, slots.get((Sheet.Global) c.target));
                case "attribute-set" -> attributeSets.put(c.name, (AttributeSets.Set) c.target);
                case "mode" -> {
                    modes.put(c.name, (Mode) c.target);
                    acceptedModes.add((Mode) c.target);
                }
                default -> throw new IllegalStateException(c.kind);
            }
        }
    }

    /** The visibility a use gives a component of the package it uses, by its {@code xsl:accept} elements or by default. */
    private static String accepted(Use u, Comp c) {
        if (c.param) return "public";
        Exposure.Match m = u.accepts.match(c.kind, c.name, c.arity, Exposure.EXPLICIT, x -> true);
        if (m != null) {
            if (!acceptable(m.visibility(), c.visibility)) {
                throw err(m.rule().e(), "XTSE3040", "the " + c.kind + " " + c.name.lexical() + " is " + c.visibility
                        + " and cannot be accepted as " + m.visibility());
            }
            return m.visibility();
        }
        for (int how : new int[] {Exposure.PARTIAL, Exposure.ANY}) {
            m = u.accepts.match(c.kind, c.name, c.arity, how, x -> acceptable(x.visibility(), c.visibility));
            if (m != null) return m.visibility();
        }
        return c.visibility.equals("public") || c.visibility.equals("final") ? "private" : "hidden";
    }

    /** Whether {@code xsl:accept} may give visibility {@code given} to a component that is {@code used} in its package. */
    private static boolean acceptable(String given, String used) {
        return switch (given) {
            case "public" -> used.equals("public");
            case "private", "final" -> used.equals("public") || used.equals("final");
            case "abstract" -> used.equals("abstract");
            default -> !used.equals("private");
        };
    }

    /** The package's {@code xsl:expose} declarations; a stylesheet exposes its templates and modes as public. */
    private Exposure expose() {
        if (exposure != null) return exposure;
        exposure = new Exposure();
        if (!packageRoot.is("package")) {
            XElem t = packageRoot;
            exposure.rules.add(new Exposure.Rule(t, "mode", List.of(new Exposure.Token(null, null, -1, "*")), "public"));
            exposure.rules.add(new Exposure.Rule(t, "template", List.of(new Exposure.Token(null, null, -1, "*")), "public"));
            return exposure;
        }
        for (Decl d : decls) {
            if (d.e().is("expose") && d.e().parent == packageRoot) {
                checkAttributes(d.e());
                exposure.add(d.e(), Set.of("public", "private", "final", "abstract"), "XTSE3022");
            }
        }
        return exposure;
    }

    private Exposure exposure;

    /** The package's own components, each with its visibility: declared, or given by {@code xsl:expose}. */
    private void components() {
        List<Object[]> own = new ArrayList<>();
        for (Map.Entry<QName, Template> t : named.entrySet()) own.add(new Object[] {"template", t.getKey(), 0, t.getValue()});
        for (UserFunction f : functions.values()) own.add(new Object[] {"function", f.name(), f.arity(), f});
        for (Map.Entry<QName, Integer> g : globalIndex.entrySet()) own.add(new Object[] {"variable", g.getKey(), 0, globals.get(g.getValue())});
        for (Map.Entry<QName, AttributeSets.Set> a : attributeSets.entrySet()) own.add(new Object[] {"attribute-set", a.getKey(), 0, a.getValue()});
        for (Map.Entry<QName, Mode> m : modes.entrySet()) {
            if (!m.getKey().equals(Names.UNNAMED)) own.add(new Object[] {"mode", m.getKey(), 0, m.getValue()});
        }
        Exposure ex = expose();
        for (Object[] o : own) {
            Object target = o[3];
            if (!declOf.containsKey(target) && !(target instanceof Mode && !acceptedModes.contains(target))) continue;
            String kind = (String) o[0];
            QName name = (QName) o[1];
            int arity = (Integer) o[2];
            XElem decl = declOf.get(target);
            boolean param = target instanceof Sheet.Global g && g.param;
            String declared = target instanceof Mode m ? m.visibility : decl == null ? null : trim(decl.attr("visibility"));
            if (declared != null && !Set.of("public", "private", "final", "abstract").contains(declared)) {
                throw err(decl, "XTSE0020", "visibility cannot be \"" + declared + "\"");
            }
            String v;
            if (param) {
                v = "public";
            } else if (decl != null && overrideOf.containsKey(decl)) {
                v = declared == null ? "private" : declared;
            } else {
                Exposure.Match m = ex.match(kind, name, arity, Exposure.EXPLICIT, x -> true);
                if (m != null) {
                    if (declared != null && !exposable(m.visibility(), declared)) {
                        throw err(m.rule().e(), "XTSE3010", "the " + kind + " " + name.lexical() + " is declared " + declared
                                + " and cannot be exposed as " + m.visibility());
                    }
                    v = m.visibility();
                } else if (declared != null) {
                    v = declared;
                } else {
                    m = ex.match(kind, name, arity, Exposure.PARTIAL, x -> true);
                    if (m == null) m = ex.match(kind, name, arity, Exposure.ANY, x -> true);
                    v = m == null ? "private" : m.visibility();
                }
                if (m != null && target instanceof Mode md) exposedModes.add(md);
                if (v.equals("abstract") && !"abstract".equals(declared)) {
                    throw err(m == null ? decl : m.rule().e(), "XTSE3025", "xsl:expose cannot make the " + kind + " " + name.lexical() + " abstract");
                }
            }
            Comp c = new Comp(kind, name, arity, target, v, decl == null ? packageRoot : decl, param);
            comps.put(c.key(), c);
        }
    }

    /** Whether {@code xsl:expose} may give visibility {@code exposed} to a component declared {@code declared}. */
    private static boolean exposable(String exposed, String declared) {
        return switch (exposed) {
            case "public" -> declared.equals("public");
            case "private" -> !declared.equals("abstract");
            case "final" -> declared.equals("public") || declared.equals("final");
            default -> declared.equals("abstract");
        };
    }

    /** Binds the components a use's overriding declarations override to them. */
    private void overrides(Use u) {
        for (XElem d : u.overrides) {
            if (d.is("template") && d.attr("name") == null) continue;
            QName n = qname(d, "name");
            String kind = kind(d);
            int arity = d.is("function") ? arity(d) : 0;
            String k = key(kind, n, arity);
            Comp c = u.pkg.comps.get(k);
            if (c == null) throw err(d, "XTSE3058", "the package used has no " + kind + " " + n.lexical() + " to override");
            if (!c.visibility.equals("public") && !c.visibility.equals("abstract")) {
                throw err(d, "XTSE3060", "the " + kind + " " + n.lexical() + " is " + c.visibility + " and cannot be overridden");
            }
            if (declCount.getOrDefault(k, 0) > 1) {
                throw err(d, "XTSE3055", "the package declares the overriding " + kind + " " + n.lexical() + " more than once");
            }
            Comp mine = comps.get(k);
            compatible(d, c, mine);
            overriddenBy.put(c.target, mine.target);
            originals.put(d, c);
        }
    }

    /** XTSE3070 unless overriding declaration {@code d} presents the same interface as the component {@code c} it overrides. */
    private void compatible(XElem d, Comp c, Comp mine) {
        XElem o = c.decl;
        String why = null;
        switch (c.kind) {
            case "function" -> {
                List<XElem> a = params(o);
                List<XElem> b = params(d);
                for (int i = 0; i < a.size() && why == null; i++) {
                    if (!sameType(a.get(i), b.get(i))) why = "parameter " + (i + 1) + " has another type";
                }
                if (why == null && !sameType(o, d)) why = "its result has another type";
                if (why == null && !determinism(o).equals(determinism(d))) why = "new-each-time differs";
            }
            case "template" -> {
                if (!sameType(o, d)) why = "its result has another type";
                List<XElem> mineParams = params(d);
                for (XElem p : params(o)) {
                    if (why != null) break;
                    QName n = qname(p, "name");
                    XElem q = null;
                    for (XElem x : mineParams) if (qname(x, "name").equals(n)) q = x;
                    boolean tunnel = yes(p, "tunnel", false);
                    if (q == null) {
                        if (!tunnel) why = "it has no parameter $" + n.lexical();
                    } else if (yes(q, "tunnel", false) != tunnel || !sameType(p, q)
                            || !tunnel && yes(p, "required", false) != yes(q, "required", false)) {
                        why = "its parameter $" + n.lexical() + " differs";
                    }
                }
                for (XElem q : mineParams) {
                    if (why != null) break;
                    QName n = qname(q, "name");
                    boolean known = false;
                    for (XElem p : params(o)) known |= qname(p, "name").equals(n);
                    if (!known && yes(q, "required", false)) why = "its parameter $" + n.lexical() + " is required";
                }
                if (why == null && !sameContext(o, d)) why = "its context item differs";
            }
            case "variable" -> {
                if (!sameType(o, d)) why = "it has another type";
            }
            default -> { }
        }
        if (why == null && yes(o, "streamable", false) && !yes(d, "streamable", false)) why = "it is not streamable";
        if (why != null) throw err(d, "XTSE3070", "the " + c.kind + " " + c.name.lexical() + " cannot override the one it overrides: " + why);
    }

    /** A function's {@code new-each-time}: yes, no or maybe, the default. */
    private String determinism(XElem f) {
        String v = trim(f.attr("new-each-time"));
        return v == null || v.equals("maybe") ? "maybe" : bool(f, "new-each-time", v) ? "yes" : "no";
    }

    private static List<XElem> params(XElem e) {
        List<XElem> out = new ArrayList<>();
        for (XElem c : e.elements()) if (c.is("param")) out.add(c);
        return out;
    }

    /** Whether the {@code as} types of two declarations are identical: each a subtype of the other. */
    private boolean sameType(XElem a, XElem b) {
        SequenceType x = a.attr("as") == null ? SequenceType.ANY : type(a, a.attr("as"));
        SequenceType y = b.attr("as") == null ? SequenceType.ANY : type(b, b.attr("as"));
        return x.subtypeOf(y) && y.subtypeOf(x);
    }

    private static final SequenceType ITEM = new SequenceType(dev.rail8.xslt.xdm.ItemType.AnyItem.INSTANCE, dev.rail8.xslt.xdm.Occurrence.ONE);

    /** Whether two named templates have equivalent {@code xsl:context-item} children. */
    private boolean sameContext(XElem a, XElem b) {
        XElem x = null;
        XElem y = null;
        for (XElem c : a.elements()) if (c.is("context-item")) x = c;
        for (XElem c : b.elements()) if (c.is("context-item")) y = c;
        String ux = x == null || x.attr("use") == null ? "optional" : x.attr("use").trim();
        String uy = y == null || y.attr("use") == null ? "optional" : y.attr("use").trim();
        if (!ux.equals(uy)) return false;
        SequenceType tx = x == null || x.attr("as") == null ? ITEM : type(x, x.attr("as"));
        SequenceType ty = y == null || y.attr("as") == null ? ITEM : type(y, y.attr("as"));
        return tx.subtypeOf(ty) && ty.subtypeOf(tx);
    }

    /** Whether a declaration is abstract. */
    private static boolean isAbstract(XElem e) {
        return "abstract".equals(trim(e.attr("visibility")));
    }

    /** The number of parameters of function {@code f}. */
    private static int arity(XElem f) {
        int n = 0;
        for (XElem c : f.elements()) if (c.is("param")) n++;
        return n;
    }

    /** What implements a component, after the overrides of the packages that use its package. */
    private Object resolve(Object o) {
        Object r;
        while ((r = overriddenBy.get(o)) != null) o = r;
        return o;
    }

    /** The component that the overriding declaration enclosing {@code e} overrides, or null when there is none. */
    private Comp original(XElem e) {
        for (XElem x = e; x != null; x = x.parent) {
            Comp c = originals.get(x);
            if (c != null) {
                if (c.visibility.equals("abstract")) throw err(e, "XTSE3075", "xsl:original names an abstract " + c.kind);
                return c;
            }
        }
        return null;
    }

    /** The global variables by name, as the package's expressions read them: at the slot of their final override. */
    private Map<QName, Integer> globalNames() {
        if (globalNames == null) {
            globalNames = new HashMap<>();
            for (Map.Entry<QName, Integer> g : globalIndex.entrySet()) {
                globalNames.put(g.getKey(), slots.get((Sheet.Global) resolve(globals.get(g.getValue()))));
            }
        }
        return globalNames;
    }

    private Map<QName, Integer> globalNames;

    /** Fills the sheet with what a run may start with: the top-level package's public and final components. */
    private void publish() {
        GlobalItem g = globalItem == null ? ANY_GLOBAL_ITEM : globalItem;
        sheet.globalItemUse = g.use;
        sheet.globalItemType = g.type == null ? null : new Convert(g.type, g.compat);
        sheet.globals = globals.toArray(new Sheet.Global[0]);
        sheet.globalIndex.putAll(globalNames());
        for (Comp c : comps.values()) {
            if (!c.visibility.equals("public") && !c.visibility.equals("final")) continue;
            switch (c.kind) {
                case "template" -> sheet.named.put(c.name, (Template) resolve(c.target));
                case "function" -> sheet.functions.put(Sheet.key(c.name, c.arity), (UserFunction) resolve(c.target));
                case "mode" -> {
                    Mode m = (Mode) c.target;
                    if (m.declared || acceptedModes.contains(m) || !declaredModes && ruleModeNames.contains(c.name)) {
                        sheet.modes.put(c.name, m);
                    }
                }
                default -> { }
            }
        }
        sheet.modes.put(Names.UNNAMED, modes.get(Names.UNNAMED));
        if (!declaredModes) {
            for (QName n : ruleModeNames) {
                Mode m = modes.get(n);
                if (!m.declared && !exposedModes.contains(m)) sheet.modes.put(n, m);
            }
        }
        String dm = packageRoot.defaultMode;
        sheet.defaultMode = dm.equals("#unnamed") ? modes.get(Names.UNNAMED) : modes.get(eqName(dm));
        if (sheet.defaultMode == null) sheet.defaultMode = mode(eqName(dm));
        if (!sheet.modes.containsValue(sheet.defaultMode)) sheet.modes.put(sheet.defaultMode.name, sheet.defaultMode);
    }

    private static QName eqName(String s) {
        int close = s.indexOf('}');
        return QName.of(s.substring(2, close), s.substring(close + 1));
    }

    private Mode mode(QName name) {
        return modes.computeIfAbsent(name, Mode::new);
    }

    private final List<Object[]> templates = new ArrayList<>();

    private void declareTemplate(Decl d) {
        XElem e = d.e();
        String nameText = e.attr("name");
        String match = e.attr("match");
        if (nameText == null && match == null) throw err(e, "XTSE0500", "xsl:template needs a match or a name attribute");
        if (match == null && (e.attr("mode") != null || e.attr("priority") != null)) {
            throw err(e, "XTSE0500", "xsl:template with no match has no mode or priority");
        }
        if (nameText == null && e.attr("visibility") != null) throw err(e, "XTSE0500", "xsl:template with no name has no visibility");
        QName name = nameText == null ? null : qname(e, "name");
        if (name != null && reserved(name.uri()) && !name.equals(Names.INITIAL_TEMPLATE)) {
            throw err(e, "XTSE0080", "the namespace of " + name.lexical() + " is reserved");
        }
        Template t = new Template(name, at(e), d.precedence(), d.order());
        t.importLow = d.level().low;
        declOf.put(t, e);
        if (name != null) {
            owned(e, "template", name, 0);
            Integer p = namedPrecedence.get(name);
            if (p != null && p == d.precedence()) {
                throw err(e, "XTSE0660", "two templates of one import precedence are named " + name.lexical());
            }
            if (p == null || p < d.precedence()) {
                namedPrecedence.put(name, d.precedence());
                named.put(name, t);
            }
        }
        templates.add(new Object[] {t, d});
    }

    private void declareFunction(Decl d) {
        XElem e = d.e();
        QName name = qname(e, "name");
        if (name.uri().isEmpty()) throw err(e, "XTSE0740", "a stylesheet function's name needs a prefix");
        if (reserved(name.uri())) throw err(e, "XTSE0080", "the namespace of " + name.lexical() + " is reserved");
        boolean override = yes(e, "override-extension-function", true);
        if (e.attr("override") != null && e.attr("override-extension-function") != null && yes(e, "override", true) != override) {
            throw err(e, "XTSE0020", "override and override-extension-function differ");
        }
        yes(e, "override", true);
        yes(e, "cache", false);
        String each = e.attr("new-each-time");
        if (each != null && !each.trim().equals("maybe")) yes(e, "new-each-time", false);
        List<SequenceType> params = new ArrayList<>();
        Set<QName> seen = new HashSet<>();
        for (XElem c : e.elements()) {
            if (!c.is("param")) continue;
            checkAttributes(c);
            QName pn = qname(c, "name");
            if (!seen.add(pn)) throw err(c, "XTSE0580", "two parameters are named " + pn.lexical());
            if (c.attr("select") != null || !c.elements().isEmpty() || hasText(c)) {
                throw err(c, "XTSE0760", "a parameter of a function has no default value");
            }
            if (c.attr("required") != null && !yes(c, "required", true)) {
                throw err(c, "XTSE0020", "a parameter of a function is required");
            }
            if (c.attr("tunnel") != null && yes(c, "tunnel", false)) throw err(c, "XTSE0020", "a parameter of a function is no tunnel parameter");
            String as = c.attr("as");
            params.add(as == null ? SequenceType.ANY : type(c, as));
        }
        String as = e.attr("as");
        SequenceType result = as == null ? SequenceType.ANY : type(e, as);
        UserFunction f = new UserFunction(name, params, result, e.compat(), x -> ((XCtx) x).bare());
        boolean cache = yes(e, "cache", false);
        f.memoize(each != null && each.trim().equals("maybe") ? (cache ? UserFunction.Memo.ALL : UserFunction.Memo.NONE)
                : !yes(e, "new-each-time", true) ? UserFunction.Memo.ALL
                : cache ? UserFunction.Memo.VALUES : UserFunction.Memo.NONE);
        String key = Sheet.key(name, params.size());
        Integer p = functionPrecedence.get(key);
        if (p != null && p == d.precedence()) {
            throw err(e, "XTSE0770", "two functions of one import precedence are named " + name.lexical() + "#" + params.size());
        }
        owned(e, "function", name, params.size());
        declOf.put(f, e);
        if (p == null || p < d.precedence()) {
            UserFunction old = functionPrecedence.containsKey(key) ? functions.get(key) : null;
            if (old != null) shadowedFunctions.add(Map.entry(old, functionDecls.get(old)));
            functionPrecedence.put(key, d.precedence());
            functions.put(key, f);
            functionDecls.put(f, d);
        } else {
            shadowedFunctions.add(Map.entry(f, d));
        }
    }

    private static boolean reserved(String uri) {
        return uri.equals(Names.XSL) || uri.equals(Names.FN) || uri.equals(Names.XS)
                || uri.equals("http://www.w3.org/2005/xpath-functions/math")
                || uri.equals("http://www.w3.org/2005/xpath-functions/map")
                || uri.equals("http://www.w3.org/2005/xpath-functions/array")
                || uri.equals("http://www.w3.org/2001/XMLSchema-instance");
    }

    private void declareGlobal(Decl d) {
        XElem e = d.e();
        QName name = qname(e, "name");
        if (reserved(name.uri())) throw err(e, "XTSE0080", "the namespace of " + name.lexical() + " is reserved");
        boolean param = e.is("param");
        boolean required = param && yes(e, "required", false);
        if (!param && e.attr("required") != null) throw err(e, "XTSE0090", "xsl:variable has no required attribute");
        if (e.attr("tunnel") != null && yes(e, "tunnel", false)) throw err(e, "XTSE0020", "a global parameter is not a tunnel parameter");
        Sheet.Global g = new Sheet.Global(name, param, required, as(e), at(e));
        g.library = user != null;
        g.constant = staticConst.get(e);
        globalDecls.put(g, d);
        owned(e, "variable", name, 0);
        declOf.put(g, e);
        Integer p = globalPrecedence.get(name);
        if (p != null && p == d.precedence()) {
            boolean bothStatic = g.constant != null && globals.get(globalIndex.get(name)).constant != null;
            if (!bothStatic) throw err(e, "XTSE0630", "two global variables of one import precedence are named " + name.lexical());
        }
        if (p == null) {
            globalPrecedence.put(name, d.precedence());
            globalIndex.put(name, globals.size());
            slots.put(g, globals.size());
            globals.add(g);
        } else if (p < d.precedence()) {
            globalPrecedence.put(name, d.precedence());
            globals.set(globalIndex.get(name), g);
            slots.put(g, globalIndex.get(name));
        }
    }

    private void declareMode(Decl d) {
        XElem e = d.e();
        empty(e);
        String n = e.attr("name");
        QName name = n == null ? Names.UNNAMED : qname(e, "name");
        if (n != null && reserved(name.uri())) throw err(e, "XTSE0080", "the namespace of " + name.lexical() + " is reserved");
        if (n != null) owned(e, "mode", name, 0);
        modeDecls.computeIfAbsent(name, k -> new ArrayList<>()).add(d);
        mode(name).declared = true;
    }

    private static final List<String> MODE_ATTRIBUTES = List.of("on-no-match", "on-multiple-match", "streamable", "typed",
            "visibility", "use-accumulators", "warning-on-no-match", "warning-on-multiple-match");

    /**
     * Each declared mode's properties: for each attribute, the value of the declaration of highest import precedence that
     * gives it; two such declarations that give different values are XTSE0545.
     */
    private void resolveModes() {
        for (Map.Entry<QName, List<Decl>> en : modeDecls.entrySet()) {
            Mode m = mode(en.getKey());
            for (String attr : MODE_ATTRIBUTES) {
                Decl best = null;
                for (Decl d : en.getValue()) {
                    if (d.e().attr(attr) != null && (best == null || d.precedence() > best.precedence())) best = d;
                }
                if (best == null) continue;
                String value = trim(best.e().attr(attr));
                for (Decl d : en.getValue()) {
                    String v = trim(d.e().attr(attr));
                    if (v != null && d.precedence() == best.precedence() && !sameModeValue(d.e(), best.e(), attr, v, value)) {
                        throw err(d.e(), "XTSE0545", "two xsl:mode declarations of one import precedence give " + attr
                                + " different values");
                    }
                }
                modeProperty(best.e(), m, attr, value);
            }
        }
    }

    private boolean sameModeValue(XElem e, XElem f, String attr, String a, String b) {
        return switch (attr) {
            case "streamable", "warning-on-no-match", "warning-on-multiple-match" -> bool(e, attr, a) == bool(f, attr, b);
            case "use-accumulators" -> accumulators(e, a).equals(accumulators(f, b));
            default -> a.equals(b);
        };
    }

    /** The accumulators a {@code use-accumulators} value names, as expanded names, or {@code #all}. */
    private Set<Object> accumulators(XElem e, String v) {
        Set<Object> out = new HashSet<>();
        for (String t : v.split("\\s+")) {
            if (t.isEmpty()) continue;
            out.add(t.equals("#all") ? t : Names.eqName(t, e.namespaces(), at(e), "XTSE0020"));
        }
        return out;
    }

    private void modeProperty(XElem e, Mode m, String attr, String v) {
        switch (attr) {
            case "on-no-match" -> m.onNoMatch = switch (v) {
                case "text-only-copy" -> Mode.NoMatch.TEXT_ONLY_COPY;
                case "shallow-copy" -> Mode.NoMatch.SHALLOW_COPY;
                case "deep-copy" -> Mode.NoMatch.DEEP_COPY;
                case "shallow-skip" -> Mode.NoMatch.SHALLOW_SKIP;
                case "deep-skip" -> Mode.NoMatch.DEEP_SKIP;
                case "fail" -> Mode.NoMatch.FAIL;
                default -> throw err(e, "XTSE0020", "on-no-match cannot be \"" + v + "\"");
            };
            case "on-multiple-match" -> m.failOnMultiple = switch (v) {
                case "fail" -> true;
                case "use-last" -> false;
                default -> throw err(e, "XTSE0020", "on-multiple-match cannot be \"" + v + "\"");
            };
            case "streamable", "warning-on-no-match", "warning-on-multiple-match" -> bool(e, attr, v);
            case "visibility" -> {
                if (!Set.of("public", "private", "final").contains(v)) throw err(e, "XTSE0020", "visibility cannot be \"" + v + "\"");
                if (e.attr("name") == null && !v.equals("private")) throw err(e, "XTSE0020", "the unnamed mode is always private");
                m.visibility = v;
            }
            case "typed" -> {
                if (!Set.of("yes", "no", "true", "false", "1", "0", "strict", "lax", "unspecified").contains(v)) {
                    throw err(e, "XTSE0020", "typed cannot be \"" + v + "\"");
                }
                m.typed = Set.of("yes", "true", "1", "strict", "lax").contains(v);
            }
            default -> { }
        }
    }

    /** The decimal formats of the package's expressions, as its xsl:decimal-format declarations define them. */
    private DecimalFormats decimalFormats = DecimalFormats.STANDARD;

    /** Reads the package's xsl:decimal-format declarations into {@link #decimalFormats}, by name. */
    private void declareDecimalFormats() {
        List<Decl> unnamed = new ArrayList<>();
        Map<QName, List<Decl>> byName = new LinkedHashMap<>();
        for (Decl d : decls) {
            XElem e = d.e();
            if (!e.is("decimal-format")) continue;
            empty(e);
            if (e.attr("name") == null) unnamed.add(d);
            else byName.computeIfAbsent(qname(e, "name"), k -> new ArrayList<>()).add(d);
        }
        if (unnamed.isEmpty() && byName.isEmpty()) return;
        Map<QName, DecimalFormats.Format> named = new HashMap<>();
        for (Map.Entry<QName, List<Decl>> f : byName.entrySet()) named.put(f.getKey(), decimalFormat(f.getValue()));
        decimalFormats = new DecimalFormats(unnamed.isEmpty() ? DecimalFormats.Format.STANDARD : decimalFormat(unnamed), named);
    }

    /**
     * The decimal format the declarations {@code ds} of one name define: each property the value the declaration of
     * highest import precedence that gives it gives, else the standard one. XTSE0020 for a character property that is not
     * one character, XTSE1290 when two declarations of that highest precedence give different values, XTSE1295 for a
     * zero digit that is not a digit whose value is zero, XTSE1300 when two picture characters are the same.
     */
    private static DecimalFormats.Format decimalFormat(List<Decl> ds) {
        Map<String, String> values = new HashMap<>();
        for (String p : DecimalFormats.Format.PROPERTIES) {
            Decl best = null;
            for (Decl d : ds) {
                String v = d.e().attr(p);
                if (v == null) continue;
                if (!p.equals("infinity") && !p.equals("NaN") && (v.isEmpty() || v.codePointCount(0, v.length()) != 1)) {
                    throw err(d.e(), "XTSE0020", "the " + p + " of a decimal format must be one character, not \"" + v + "\"");
                }
                if (best == null || d.precedence() > best.precedence()) best = d;
            }
            if (best == null) continue;
            String v = best.e().attr(p);
            for (Decl d : ds) {
                if (d.precedence() == best.precedence() && d.e().attr(p) != null && !d.e().attr(p).equals(v)) {
                    throw err(d.e(), "XTSE1290", "two declarations of one decimal format and one import precedence give its "
                            + p + " different values");
                }
            }
            values.put(p, v);
        }
        DecimalFormats.Format f;
        try {
            f = DecimalFormats.Format.STANDARD.with(values);
        } catch (IllegalArgumentException x) {
            throw err(ds.getLast().e(), "XTSE1295", "the zero-digit of a decimal format must be a digit whose value is zero");
        }
        String clash = f.clash();
        if (clash != null) throw err(ds.getLast().e(), "XTSE1300", "in a decimal format, " + clash);
        return f;
    }

    private void declareAlias(Decl d) {
        XElem e = d.e();
        empty(e);
        String sp = e.attr("stylesheet-prefix");
        String rp = e.attr("result-prefix");
        if (sp == null || rp == null) throw err(e, "XTSE0010", "xsl:namespace-alias needs stylesheet-prefix and result-prefix");
        String su = namespaceOf(e, sp.trim());
        String ru = namespaceOf(e, rp.trim());
        Integer p = aliasPrecedence.get(su);
        if (p != null && p == d.precedence() && !aliases.get(su)[1].equals(ru)) {
            throw err(e, "XTSE0810", "two aliases of one import precedence for the namespace " + su);
        }
        if (p == null || p <= d.precedence()) {
            aliasPrecedence.put(su, d.precedence());
            aliases.put(su, new String[] {rp.trim().equals("#default") ? "" : rp.trim(), ru});
        }
    }

    private String namespaceOf(XElem e, String prefix) {
        if (prefix.equals("#default")) return e.ns.getOrDefault("", "");
        String u = prefix.equals("xml") ? Names.XML_NS : e.ns.get(prefix);
        if (u == null) throw err(e, "XTSE0812", "the prefix " + prefix + " is not declared");
        return u;
    }

    private void declareSpace(Decl d) {
        XElem e = d.e();
        empty(e);
        String els = e.attr("elements");
        if (els == null) throw err(e, "XTSE0010", "xsl:" + e.name.local() + " needs an elements attribute");
        boolean strip = e.is("strip-space");
        for (String t : els.trim().split("\\s+")) {
            if (t.isEmpty()) continue;
            String uri;
            String local;
            double priority;
            if (t.equals("*")) {
                uri = null;
                local = null;
                priority = -0.5;
            } else if (t.endsWith(":*")) {
                String prefix = t.substring(0, t.length() - 2);
                if (!prefix.equals("xml") && !e.ns.containsKey(prefix)) throw err(e, "XTSE0280", "the prefix " + prefix + " is not declared");
                uri = namespaceOf(e, prefix);
                local = null;
                priority = -0.25;
            } else if (t.startsWith("*:")) {
                uri = null;
                local = t.substring(2);
                priority = -0.25;
            } else if (t.startsWith("Q{") && t.endsWith("}*")) {
                uri = t.substring(2, t.length() - 2);
                local = null;
                priority = -0.25;
            } else {
                QName n = Names.eqName(t, e.namespaces(), at(e), "XTSE0010");
                if (!t.startsWith("Q{") && t.indexOf(':') < 0) n = QName.of(e.xpathNs, n.local());
                uri = n.uri();
                local = n.local();
                priority = 0;
            }
            Boolean had = spaceTests.putIfAbsent(d.precedence() + " " + uri + " " + local, strip);
            if (had != null && had != strip) {
                throw err(e, "XTSE0270", "the name test " + t + " is in xsl:strip-space and xsl:preserve-space of one precedence");
            }
            if (user == null) sheet.space.add(new Sheet.Space(uri, local, strip, d.precedence(), priority));
        }
    }

    /** The name tests of {@code xsl:strip-space} and {@code xsl:preserve-space}, by precedence, and whether each strips. */
    private final Map<String, Boolean> spaceTests = new HashMap<>();

    // ------------------------------------------------------------------ output

    private static final Set<String> BOOLEAN_OUTPUT = Set.of("allow-duplicate-names", "build-tree", "byte-order-mark",
            "escape-uri-attributes", "include-content-type", "indent", "omit-xml-declaration", "undeclare-prefixes");

    private void declareOutput(Decl d) {
        XElem e = d.e();
        empty(e);
        QName name = e.attr("name") == null ? null : qname(e, "name");
        Map<String, Object[]> m = outputDecls.computeIfAbsent(name == null ? Names.UNNAMED : name, k -> new HashMap<>());
        for (Map.Entry<QName, String> a : e.attrs.entrySet()) {
            if (!a.getKey().uri().isEmpty()) continue;
            String k = a.getKey().local();
            if (k.equals("name") || STANDARD.contains(k) && !k.equals("version")) continue;
            Object v = outputValue(e, k, a.getValue());
            Object[] old = m.get(k);
            if (k.equals("cdata-section-elements") || k.equals("suppress-indentation")) {
                @SuppressWarnings("unchecked")
                Set<QName> s = old == null ? new LinkedHashSet<>() : (Set<QName>) old[0];
                @SuppressWarnings("unchecked")
                Set<QName> add = (Set<QName>) v;
                s.addAll(add);
                m.put(k, new Object[] {s, d.precedence()});
                continue;
            }
            if (k.equals("use-character-maps")) {
                // every declaration's maps, by increasing import precedence, then in declaration order
                @SuppressWarnings("unchecked")
                List<Object[]> uses = old == null ? new ArrayList<>() : (List<Object[]>) old[0];
                uses.add(new Object[] {d.precedence(), v});
                m.put(k, new Object[] {uses, d.precedence()});
                continue;
            }
            if (old != null && (int) old[1] > d.precedence()) continue;
            if (old != null && (int) old[1] == d.precedence() && !old[0].equals(v)) {
                old[2] = Boolean.TRUE;
                continue;
            }
            m.put(k, new Object[] {v, d.precedence(), Boolean.FALSE});
        }
    }

    private Object outputValue(XElem e, String k, String v) {
        if (BOOLEAN_OUTPUT.contains(k)) return bool(e, k, v);
        return switch (k) {
            case "parameter-document" -> Uris.resolve(v.trim(), e.base);
            case "method" -> {
                String s = v.trim();
                if (s.indexOf(':') > 0 || s.startsWith("Q{")) {
                    QName q = Names.eqName(s, e.namespaces(), at(e), "XTSE1570");
                    yield q.uri().isEmpty() ? q.local() : "Q" + q.eqName();
                }
                if (!Set.of("xml", "html", "xhtml", "text", "json", "adaptive").contains(s)) {
                    throw err(e, "XTSE1570", "there is no output method " + s);
                }
                yield s;
            }
            case "cdata-section-elements", "suppress-indentation" -> {
                Set<QName> s = new LinkedHashSet<>();
                for (String t : v.trim().split("\\s+")) {
                    if (t.isEmpty()) continue;
                    QName q = Names.eqName(t, e.namespaces(), at(e), "XTSE1660");
                    if (!t.startsWith("Q{") && t.indexOf(':') < 0) q = QName.of(e.ns.getOrDefault("", ""), q.local());
                    s.add(q);
                }
                yield s;
            }
            case "standalone" -> {
                String s = v.trim();
                yield switch (s) {
                    case "yes", "true", "1" -> "yes";
                    case "no", "false", "0" -> "no";
                    case "omit" -> "omit";
                    default -> throw err(e, "XTSE0020", "standalone cannot be \"" + v + "\"");
                };
            }
            case "use-character-maps" -> {
                List<QName> names = new ArrayList<>();
                for (String t : v.trim().split("\\s+")) if (!t.isEmpty()) names.add(Names.eqName(t, e.namespaces(), at(e), "XTSE1590"));
                yield names;
            }
            case "normalization-form" -> v.trim();
            case "json-node-output-method" -> v.trim();
            case "html-version" -> {
                if (decimal(v) == null) throw err(e, "XTSE0020", "html-version cannot be \"" + v + "\"");
                yield v.trim();
            }
            case "doctype-public" -> {
                for (int i = 0; i < v.length(); i++) {
                    char c = v.charAt(i);
                    boolean pubid = c == ' ' || c == '\r' || c == '\n' || c < 0x80 && Character.isLetterOrDigit(c)
                            || "-'()+,./:=?;!*#@$_%".indexOf(c) >= 0;
                    if (!pubid) throw err(e, "XTSE0020", "doctype-public cannot hold the character " + c);
                }
                yield v;
            }
            default -> v;
        };
    }

    private Params params(QName name, XElem at) {
        Map<String, Object[]> m = outputDecls.get(name);
        Params.Builder b = new Params.Builder(Sheet.XSLT_DEFAULTS);
        if (m == null) return b.build();
        String document = null;
        for (Map.Entry<String, Object[]> a : m.entrySet()) {
            Object[] v = a.getValue();
            if (v.length > 2 && v[2] == Boolean.TRUE) {
                throw new StaticError("XTSE1560", "two xsl:output declarations give " + a.getKey() + " different values",
                        at == null ? null : at.where());
            }
            String k = a.getKey();
            switch (k) {
                case "build-tree" -> { }
                case "parameter-document" -> document = (String) v[0];
                case "use-character-maps" -> {
                    @SuppressWarnings("unchecked")
                    List<Object[]> uses = new ArrayList<>((List<Object[]>) v[0]);
                    uses.sort(java.util.Comparator.comparingInt(u -> (int) u[0]));
                    List<QName> names = new ArrayList<>();
                    for (Object[] u : uses) {
                        @SuppressWarnings("unchecked")
                        List<QName> l = (List<QName>) u[1];
                        names.addAll(l);
                    }
                    b.set(k, characterMap(names, new HashSet<>(), at));
                }
                case "standalone" -> b.set(k, "omit".equals(v[0]) ? null : v[0]);
                default -> b.set(k, v[0]);
            }
        }
        Params p = b.build();
        return document == null ? p : parameterDocument(p, document, at);
    }

    /**
     * {@code p} with the parameters of the parameter document at {@code uri} in their place, read now; {@code p} as it is
     * when there is no document at {@code uri}. SEPM0017 when the document is not well-formed or not a valid parameters
     * element.
     */
    private Params parameterDocument(Params p, String uri, XElem at) {
        if (!files.names().contains(uri)) return p;
        Where where = at == null ? new Where(uri, 1, 1) : at.where();
        Tree t;
        try {
            t = parse(uri, Shape.DOCUMENT);
        } catch (ParseError x) {
            throw new StaticError("SEPM0017", "the parameter document " + uri + " is not well-formed: " + x.getMessage(), where);
        }
        NodeItem root = null;
        for (int k = 1; k < t.nodes; k = t.end[k]) if (t.kindOf(k) == Tree.ELEMENT) root = NodeItem.of(t, k);
        if (root == null) throw new StaticError("SEPM0017", "the parameter document " + uri + " has no element", where);
        try {
            return Serialize.overlay(p, root);
        } catch (XdmError x) {
            throw new StaticError(x.code(), x.getMessage(), where);
        }
    }

    private Map<Integer, String> characterMap(List<QName> names, Set<QName> busy, XElem at) {
        Map<Integer, String> out = new LinkedHashMap<>();
        for (QName n : names) {
            List<Decl> ds = characterMaps.get(n);
            if (ds == null) throw new StaticError("XTSE1590", "there is no character map " + n.lexical(), at == null ? null : at.where());
            if (!busy.add(n)) throw new StaticError("XTSE1600", "the character map " + n.lexical() + " uses itself", at == null ? null : at.where());
            int best = Integer.MIN_VALUE;
            for (Decl d : ds) best = Math.max(best, d.precedence());
            int count = 0;
            for (Decl d : ds) {
                if (d.precedence() != best) continue;
                if (++count > 1) throw err(d.e(), "XTSE1580", "two character maps of one import precedence are named " + n.lexical());
                XElem e = d.e();
                String uses = e.attr("use-character-maps");
                if (uses != null) {
                    List<QName> u = new ArrayList<>();
                    for (String t : uses.trim().split("\\s+")) if (!t.isEmpty()) u.add(Names.eqName(t, e.namespaces(), at(e), "XTSE1590"));
                    out.putAll(characterMap(u, busy, e));
                }
                for (XElem c : e.elements()) {
                    if (!c.is("output-character")) throw err(c, "XTSE0010", "a character map holds only xsl:output-character");
                    checkAttributes(c);
                    String ch = c.attr("character");
                    String s = c.attr("string");
                    if (ch == null || s == null || ch.codePointCount(0, ch.length()) != 1) {
                        throw err(c, "XTSE0020", "xsl:output-character needs one character and a string");
                    }
                    out.put(ch.codePointAt(0), s);
                }
            }
            busy.remove(n);
        }
        return out;
    }

    // ================================================================== compiling

    private void compileAll() {
        for (Map.Entry<QName, Map<String, Object[]>> o : outputDecls.entrySet()) {
            Params p = params(o.getKey(), null);
            Object[] bt = o.getValue().get("build-tree");
            boolean tree = bt != null ? (Boolean) bt[0]
                    : !"json".equals(p.method()) && !"adaptive".equals(p.method());
            if (user != null) continue;
            if (o.getKey().equals(Names.UNNAMED)) {
                sheet.output = p;
                sheet.buildTree = tree;
            } else {
                sheet.outputs.put(o.getKey(), p);
            }
        }
        for (Map.Entry<QName, List<Decl>> m : characterMaps.entrySet()) characterMap(List.of(m.getKey()), new HashSet<>(), m.getValue().getFirst().e());
        for (Sheet.Global g : globalDecls.keySet()) compileGlobal(g, globalDecls.get(g));
        for (Map.Entry<UserFunction, Decl> f : functionDecls.entrySet()) compileFunction(f.getKey(), f.getValue());
        for (Map.Entry<UserFunction, Decl> f : shadowedFunctions) compileFunction(f.getKey(), f.getValue());
        for (Map.Entry<QName, List<Decl>> s : attributeSetDecls.entrySet()) compileAttributeSet(s.getKey(), s.getValue());
        for (Map.Entry<QName, List<Decl>> k : keyDecls.entrySet()) compileKey(k.getKey(), k.getValue());
        for (Object[] t : templates) compileTemplate((Template) t[0], (Decl) t[1]);
    }

    private void compileGlobal(Sheet.Global g, Decl d) {
        if (g.constant != null) return;
        XElem e = d.e();
        if (isAbstract(e)) {
            g.value = new Inst.Abstract(at(e), "variable $" + g.name.lexical());
            return;
        }
        Map<QName, Integer> names = globalNames();
        Comp o = originals.get(e);
        if (o != null) {
            names = new HashMap<>(names);
            if (!o.visibility.equals("abstract")) names.put(QName.of(Names.XSL, "original"), slots.get((Sheet.Global) o.target));
        }
        Lower lower = new Lower(this::function, names, check);
        lower.hide(g.name);
        g.value = value(e, lower, g.as, "XTTE0570");
        g.frameSize = lower.frameSize();
        if (g.required && g.value instanceof Inst.Value v && (v.select != null || v.body != null)) {
            throw err(e, "XTSE0010", "a required parameter has no default value");
        }
    }

    /** The value of a variable or parameter {@code e}: its select, or its content as a temporary tree or a sequence. */
    private Inst.Value value(XElem e, Lower lower, Convert as, String code) {
        String select = e.attr("select");
        boolean content = !e.elements().isEmpty() || hasText(e);
        if (select != null && content) {
            throw err(e, "XTSE0620", "xsl:" + e.name.local() + " has both a select attribute and content");
        }
        Code s = select == null ? null : expr(e, QName.of("", "select"), select, lower, false);
        Inst body = content ? body(e, 0, lower) : null;
        return new Inst.Value(at(e), s, body, as, as == null && content, e.base, code);
    }

    private void compileFunction(UserFunction f, Decl d) {
        XElem e = d.e();
        if (isAbstract(e)) {
            f.define(new Inst.Abstract(at(e), "function " + f.name().lexical() + "#" + f.arity()), f.arity());
            return;
        }
        Lower lower = new Lower(this::function, globalNames(), check);
        int from = 0;
        int n = 0;
        for (Object o : e.children) {
            if (o instanceof XElem c && c.is("param")) {
                lower.bind(qname(c, "name"));
                n++;
                from = e.children.indexOf(o) + 1;
            } else if (o instanceof XElem c) {
                break;
            }
        }
        Inst body = body(e, from, lower);
        f.define(body, Math.max(lower.frameSize(), n));
    }

    /**
     * The declarations of key {@code name}: each a pattern and a key specifier, by {@code use} or by content, and all
     * with one collation, by the {@code collation} attribute or else the default collation in scope, and one value of
     * {@code composite}.
     */
    private void compileKey(QName name, List<Decl> ds) {
        boolean savedKeying = keying;
        boolean savedBound = runBound;
        keying = true;
        runBound = false;
        try {
            compileKey(name, ds, new Keys.Key(name));
        } finally {
            keying = savedKeying;
            runBound = savedBound;
        }
    }

    /** Whether a key is being compiled: then {@link #runBound} records whether its values may differ between runs. */
    private boolean keying;
    /**
     * Whether the key being compiled reads a global variable, a function or an instruction whose result may differ
     * between runs, so that its index may not be kept for other runs.
     */
    private boolean runBound;

    /** The instructions whose result depends on nothing but the focus, their operands and the variables in scope. */
    private static final Set<String> SAME_IN_EVERY_RUN = Set.of("sequence", "value-of", "text", "if", "choose", "when",
            "otherwise", "for-each", "variable", "copy-of", "copy", "element", "attribute", "comment",
            "processing-instruction", "namespace", "document", "sort", "perform-sort", "for-each-group", "number",
            "analyze-string", "matching-substring", "non-matching-substring", "map", "map-entry", "array", "array-member",
            "where-populated", "on-empty", "on-non-empty", "try", "catch", "fallback");

    /** Whether the content of {@code e} has only instructions of {@link #SAME_IN_EVERY_RUN}, and uses no attribute set. */
    private static boolean sameInEveryRun(XElem e) {
        for (Object o : e.children) {
            if (!(o instanceof XElem c)) continue;
            boolean xsl = c.name.uri().equals(Names.XSL);
            if (xsl && !SAME_IN_EVERY_RUN.contains(c.name.local())) return false;
            if (c.attrs.containsKey(xsl ? QName.of("", "use-attribute-sets") : QName.of(Names.XSL, "use-attribute-sets"))) return false;
            if (!sameInEveryRun(c)) return false;
        }
        return true;
    }

    private void compileKey(QName name, List<Decl> ds, Keys.Key key) {
        Collation collation = null;
        Boolean composite = null;
        Map<QName, Integer> globals = globalNames();
        Map<QName, Integer> watched = new java.util.AbstractMap<>() {
            @Override
            public Integer get(Object n) {
                Integer g = globals.get(n);
                if (g != null) runBound = true;
                return g;
            }

            @Override
            public Set<Entry<QName, Integer>> entrySet() { return globals.entrySet(); }
        };
        for (Decl d : ds) {
            XElem e = d.e();
            check.run();
            String match = e.attr("match");
            if (match == null) throw err(e, "XTSE0010", "xsl:key has no match attribute");
            String use = e.attr("use");
            boolean content = !e.elements().isEmpty() || hasText(e);
            if (content && !sameInEveryRun(e)) runBound = true;
            Lower lower = new Lower(this::function, watched, check);
            Inst body = content ? body(e, 0, lower) : null;
            if ((use != null) == content) {
                throw err(e, "XTSE1205", "xsl:key has " + (content ? "both a use attribute and content" : "neither a use attribute nor content"));
            }
            String uri = e.attr("collation");
            Collation c = uri == null ? e.collation : Sort.collation(uri, e.base, "XTSE1210", at(e));
            if (collation != null && collation != c) throw err(e, "XTSE1220", "the declarations of key " + name.lexical() + " differ in collation");
            collation = c;
            boolean comp = yes(e, "composite", false);
            if (composite != null && composite != comp) throw err(e, "XTSE1222", "the declarations of key " + name.lexical() + " differ in composite");
            composite = comp;
            Pattern p = pattern(e, "match", match, lower);
            Code u = use == null ? null : expr(e, QName.of("", "use"), use, lower, false);
            key.decls.add(new Keys.Decl(p, u, body, lower.frameSize(), at(e)));
            key.compat |= e.compat();
        }
        key.composite = composite;
        key.collation = collation;
        key.compat &= !key.composite;
        key.shared = !runBound;
        keys.byName.put(name, key);
    }

    private void compileAttributeSet(QName name, List<Decl> ds) {
        AttributeSets.Set set = attributeSets.get(name);
        List<Decl> sorted = new ArrayList<>(ds);
        sorted.sort((a, b) -> a.precedence() != b.precedence() ? Integer.compare(a.precedence(), b.precedence())
                : Integer.compare(a.order(), b.order()));
        for (Decl d : sorted) {
            XElem e = d.e();
            AttributeSets.Part part = new AttributeSets.Part();
            String uses = e.attr("use-attribute-sets");
            if (uses != null) part.uses = sets(e, uses);
            if (hasText(e)) throw err(e, "XTSE0010", "an attribute set holds no text");
            for (XElem c : e.elements()) {
                if (!c.is("attribute")) throw err(c, "XTSE0010", "an attribute set holds only xsl:attribute");
            }
            Lower lower = new Lower(this::function, globalNames(), check);
            part.body = isAbstract(e) ? new Inst.Abstract(at(e), "attribute set " + name.lexical()) : body(e, 0, lower);
            part.frameSize = lower.frameSize();
            set.parts.add(part);
        }
    }

    private AttributeSets sets(XElem e, String names) {
        List<AttributeSets.Set> out = new ArrayList<>();
        for (String t : names.trim().split("\\s+")) {
            if (t.isEmpty()) continue;
            QName n = Names.eqName(t, e.namespaces(), at(e), "XTSE0710");
            AttributeSets.Set s;
            if (n.uri().equals(Names.XSL) && n.local().equals("original")) {
                Comp o = original(e);
                s = o != null && o.kind.equals("attribute-set") ? (AttributeSets.Set) o.target : null;
            } else {
                s = attributeSets.get(n);
                if (s != null) s = (AttributeSets.Set) resolve(s);
            }
            if (s == null) throw err(e, "XTSE0710", "there is no attribute set " + n.lexical());
            out.add(s);
        }
        return out.isEmpty() ? null : new AttributeSets(out.toArray(new AttributeSets.Set[0]));
    }

    private void compileTemplate(Template t, Decl d) {
        XElem e = d.e();
        Lower lower = new Lower(this::function, globalNames(), check);
        boolean savedLast = sawLast;
        sawLast = false;
        List<Template.Param> params = new ArrayList<>();
        Set<QName> seen = new HashSet<>();
        int from = 0;
        int bound = 0;
        boolean first = true;
        for (int i = 0; i < e.children.size(); i++) {
            Object o = e.children.get(i);
            if (o instanceof XElem.Text text) {
                if (!Emit.whitespace(text.text())) first = false;
                continue;
            }
            XElem c = (XElem) o;
            if (c.is("context-item")) {
                if (!first) throw err(c, "XTSE0010", "xsl:context-item is the first child of xsl:template");
                first = false;
                checkAttributes(c);
                empty(c);
                String use = trim(c.attr("use"));
                if (use != null) {
                    switch (use) {
                        case "required" -> t.contextRequired = true;
                        case "optional" -> { }
                        case "absent" -> t.contextAbsent = true;
                        default -> throw err(c, "XTSE0020", "use cannot be \"" + use + "\"");
                    }
                    if (t.name == null && !t.contextRequired) {
                        throw err(c, "XTSE0020", "the context item of a template with no name is required");
                    }
                }
                String as = c.attr("as");
                if (as != null) {
                    if (t.contextAbsent) throw err(c, "XTSE3088", "an absent context item has no type");
                    SequenceType type = type(c, as);
                    if (type.occurrence() != Occurrence.ONE) throw err(c, "XTSE0020", "\"" + as + "\" is not an item type");
                    t.contextType = type;
                }
                from = i + 1;
                continue;
            }
            first = false;
            if (!c.is("param")) break;
            checkAttributes(c);
            QName pn = qname(c, "name");
            if (!seen.add(pn)) throw err(c, "XTSE0580", "two parameters are named " + pn.lexical());
            boolean required = yes(c, "required", false);
            boolean tunnel = yes(c, "tunnel", false);
            Convert as = as(c);
            Inst.Value v = value(c, lower, as, "XTTE0600");
            if (required && (v.select != null || v.body != null)) throw err(c, "XTSE0010", "a required parameter has no default value");
            boolean implied = as != null && v.select == null && v.body == null && !as.type().occurrence().allows(0);
            int slot = lower.bind(pn);
            bound++;
            params.add(new Template.Param(pn, slot, tunnel, required, required || implied, as, v, at(c)));
            from = i + 1;
        }
        t.params = params.toArray(new Template.Param[0]);
        boolean savedOverride = overrideRule;
        overrideRule = e.attr("match") != null && overrideOf.containsKey(e);
        t.body = isAbstract(e) ? new Inst.Abstract(at(e), "template " + t.name.lexical()) : body(e, from, lower);
        overrideRule = savedOverride;
        lower.unbind(bound);
        t.frameSize = lower.frameSize();
        t.result = as(e);
        t.usesLast = sawLast;
        sawLast = savedLast;
        String match = e.attr("match");
        if (match == null) return;
        Lower plower = new Lower(this::function, globalNames(), check);
        Pattern p = pattern(e, match, plower);
        String pr = e.attr("priority");
        Double priority = null;
        if (pr != null) {
            BigDecimal value = decimal(pr);
            if (value == null) throw err(e, "XTSE0530", "the priority \"" + pr + "\" is not a decimal");
            priority = value.doubleValue();
        }
        List<Mode> modes = new ArrayList<>();
        boolean all = false;
        String ms = e.attr("mode");
        if (ms == null) modes.add(defaultMode(e));
        else {
            Set<String> tokens = new HashSet<>();
            String[] split = ms.trim().split("\\s+");
            if (split.length == 0 || split[0].isEmpty()) throw err(e, "XTSE0550", "the mode list is empty");
            for (String m : split) {
                if (!tokens.add(m)) throw err(e, "XTSE0550", "the mode " + m + " is listed twice");
                switch (m) {
                    case "#all" -> all = true;
                    case "#default" -> modes.add(defaultMode(e));
                    case "#unnamed" -> modes.add(unnamedMode(e));
                    default -> modes.add(namedMode(e, m));
                }
            }
            if (all && split.length > 1) throw err(e, "XTSE0550", "#all is listed with other modes");
        }
        Use over = overrideOf.get(e);
        if (over != null && all) throw err(e, "XTSE3440", "a template rule in xsl:override is for #all modes");
        for (Mode m : modes) {
            String mn = m.name.equals(Names.UNNAMED) ? "#unnamed" : m.name.lexical();
            if (over != null) {
                if (m.name.equals(Names.UNNAMED)) throw err(e, "XTSE3440", "a template rule in xsl:override is for the unnamed mode");
                Comp c = over.pkg.comps.get(key("mode", m.name, 0));
                if (c == null) throw err(e, "XTSE3058", "the package used has no mode " + mn + " to add template rules to");
                if (!c.visibility.equals("public")) throw err(e, "XTSE3060", "the mode " + mn + " is " + c.visibility);
                if (c.target != m) throw err(e, "XTSE3058", "the mode " + mn + " of the package used is not accepted");
            } else if (acceptedModes.contains(m)) {
                throw err(e, "XTSE3050", "a template rule for the mode " + mn + " of a used package is outside xsl:override");
            }
        }
        List<Pattern> alternatives = new ArrayList<>();
        if (priority == null && p instanceof Pattern.Union u) alternatives.addAll(List.of(u.alternatives));
        else alternatives.add(p);
        for (Pattern a : alternatives) {
            double prio = priority != null ? priority : Pattern.priority(a);
            if (over != null) {
                for (Mode m : modes) {
                    int precedence = overridePrecedence.computeIfAbsent(m, k -> ++k.top);
                    m.rules.add(new Rule(t, a, prio, precedence, d.order(), plower.frameSize(), Patterns.name(a)));
                }
                continue;
            }
            Rule r = new Rule(t, a, prio, d.precedence(), d.order(), plower.frameSize(), Patterns.name(a));
            if (all) allModeRules.add(r);
            for (Mode m : modes) m.rules.add(r);
        }
    }

    private Mode defaultMode(XElem e) {
        Mode m = e.defaultMode.equals("#unnamed") ? mode(Names.UNNAMED) : mode(eqName(e.defaultMode));
        if (declaredModes && !m.declared && !acceptedModes.contains(m)) {
            throw err(e, "XTSE3085", "the mode " + e.defaultMode + " is not declared");
        }
        return m;
    }

    private Mode namedMode(XElem e, String lexical) {
        QName n = Names.eqName(lexical, e.namespaces(), at(e), e.is("template") ? "XTSE0550" : "XTSE0020");
        Mode m = mode(n);
        if (declaredModes && !m.declared && !acceptedModes.contains(m)) throw err(e, "XTSE3085", "the mode " + n.lexical() + " is not declared");
        return m;
    }

    private Pattern pattern(XElem e, String text, Lower lower) { return pattern(e, "match", text, lower); }

    /** Whether a pattern is being compiled: then {@code current-group} and {@code current-grouping-key} are errors. */
    private boolean inPattern;

    /** The pattern {@code text}, written in attribute {@code attr} of {@code e}. */
    private Pattern pattern(XElem e, String attr, String text, Lower lower) {
        boolean saved = inPattern;
        inPattern = true;
        try {
            return compilePattern(e, attr, text, lower);
        } finally {
            inPattern = saved;
        }
    }

    private Pattern compilePattern(XElem e, String attr, String text, Lower lower) {
        int[] where = e.attrAt.get(QName.of("", attr));
        int base = positions.add(e.module.spelling, where == null ? e.line : where[0], where == null ? e.column : where[1], text);
        Ast ast;
        try {
            ast = parse(e, text, base);
        } catch (XdmError x) {
            if (!x.code().local().equals("XPST0003")) throw x;
            throw XdmError.at("XTSE0340", x.getMessage(), x.offset());
        }
        Patterns ps = new Patterns(a -> code(e, a, base, lower, false), xml.names()::intern, text);
        if ((ast instanceof Ast.ContextItem || ast instanceof Ast.Postfix p && p.base() instanceof Ast.ContextItem)
                && uncommented(text.substring(0, Math.min(Patterns.at(ast), text.length()))).contains("(")) {
            throw new StaticError("XTSE0340", "a predicate pattern cannot be parenthesized", positions.where(base));
        }
        try {
            return ps.pattern(ast);
        } catch (StaticError x) {
            if (x.where != null) throw x;
            Where w = positions.where(base + Math.max(x.offset, 0));
            throw new StaticError(x.code, x.getMessage(), w);
        }
    }

    /** {@code text} with its XPath comments, nested ones too, left out. */
    private static String uncommented(String text) {
        StringBuilder b = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.startsWith("(:", i)) {
                depth++;
                i++;
            } else if (depth > 0 && text.startsWith(":)", i)) {
                depth--;
                i++;
            } else if (depth == 0) b.append(text.charAt(i));
        }
        return b.toString();
    }

    // ================================================================== sequence constructors

    /** The sequence constructor of {@code p}'s children from index {@code from}. */
    private Inst body(XElem p, int from, Lower lower) {
        List<Inst> parts = new ArrayList<>();
        List<Integer> roles = new ArrayList<>();
        int bound = 0;
        boolean textOnly = p.is("text");
        XElem onEmpty = null;
        for (int i = from; i < p.children.size(); i++) {
            check.run();
            Object o = p.children.get(i);
            if (o instanceof XElem.Text t) {
                Inst x = text(p, t, lower, textOnly);
                if (x != null) {
                    afterOnEmpty(onEmpty);
                    parts.add(x);
                    roles.add(0);
                }
                continue;
            }
            XElem c = (XElem) o;
            if (c.isXsl()) {
                switch (c.name.local()) {
                    case "variable" -> {
                        afterOnEmpty(onEmpty);
                        checkAttributes(c);
                        QName n = qname(c, "name");
                        Inst.Value v = value(c, lower, as(c), "XTTE0570");
                        int slot = lower.bind(n);
                        bound++;
                        parts.add(new Inst.Let(at(c), slot, v));
                        roles.add(0);
                        continue;
                    }
                    case "param" -> throw err(c, "XTSE0010", "xsl:param is not allowed here");
                    case "fallback" -> {
                        checkAttributes(c);
                        continue;
                    }
                    case "on-empty", "on-non-empty" -> {
                        afterOnEmpty(onEmpty);
                        if (c.is("on-empty")) onEmpty = c;
                        checkAttributes(c);
                        parts.add(onEmpty(c, lower));
                        roles.add(c.is("on-empty") ? 1 : 2);
                        continue;
                    }
                    case "sort" -> throw err(c, "XTSE0010", "xsl:sort is not allowed here");
                    default -> { }
                }
            }
            afterOnEmpty(onEmpty);
            parts.add(instruction(c, lower));
            roles.add(0);
        }
        // A variable no expression reads is never evaluated: it raises no error and costs nothing.
        for (int k = parts.size() - 1; k >= 0; k--) {
            if (parts.get(k) instanceof Inst.Let let && !lower.used(let.slot)) {
                parts.remove(k);
                roles.remove(k);
            }
        }
        lower.unbind(bound);
        int at = at(p);
        if (roles.contains(1) || roles.contains(2)) {
            int[] r = new int[roles.size()];
            for (int k = 0; k < r.length; k++) r[k] = roles.get(k);
            return new Inst.Conditional(at, parts.toArray(new Inst[0]), r);
        }
        if (parts.isEmpty()) return new Inst.Empty(at);
        if (parts.size() == 1 && bound == 0) return parts.getFirst();
        return new Inst.Seq(at, parts.toArray(new Inst[0]));
    }

    /** XTSE0010 when an instruction or text follows the {@code xsl:on-empty} instruction {@code onEmpty}. */
    private static void afterOnEmpty(XElem onEmpty) {
        if (onEmpty != null) throw err(onEmpty, "XTSE0010", "only xsl:fallback may follow xsl:on-empty");
    }

    /** Whether {@code e} has text or a child element other than {@code xsl:fallback}. */
    private static boolean hasContent(XElem e) {
        if (hasText(e)) return true;
        for (XElem c : e.elements()) if (!c.is("fallback")) return true;
        return false;
    }

    private Inst onEmpty(XElem c, Lower lower) {
        String select = c.attr("select");
        if (select != null && hasContent(c)) throw err(c, "XTSE3185", "xsl:" + c.name.local() + " has both select and content");
        if (select != null) return new Inst.Select(at(c), expr(c, QName.of("", "select"), select, lower, false));
        return body(c, 0, lower);
    }

    /** A text child: dropped when whitespace only and not kept, a text value template when expand-text is on. */
    private Inst text(XElem p, XElem.Text t, Lower lower, boolean inText) {
        String s = t.text();
        if (!inText && !p.preserve && Emit.whitespace(s)) return null;
        if (!p.expandText) return new Inst.Text(at(p), s);
        List<Avt.Part> parts;
        try {
            parts = Avt.parse(s);
        } catch (StaticError x) {
            throw new StaticError(x.code, x.getMessage(), new Where(p.module.spelling, t.line(), t.column()));
        }
        boolean any = false;
        for (Avt.Part a : parts) any |= a.expression();
        if (!any) return new Inst.Text(at(p), parts.isEmpty() ? s : joinFixed(parts));
        Code v = avt(p, parts, s, lower, t.line(), t.column(), true);
        return new Inst.ValueOf(at(p), v, null, null, false);
    }

    private static String joinFixed(List<Avt.Part> parts) {
        StringBuilder b = new StringBuilder();
        for (Avt.Part a : parts) b.append(a.text());
        return b.toString();
    }

    private Inst instruction(XElem e, Lower lower) {
        if (!e.isXsl()) {
            if (e.extensions.contains(e.name.uri())) return fallback(e, lower, "XTDE1450", "the extension instruction "
                    + e.name.lexical() + " is not available");
            return literal(e, lower);
        }
        checkAttributes(e);
        int at = at(e);
        return switch (e.name.local()) {
            case "apply-templates" -> applyTemplates(e, lower);
            case "call-template" -> {
                QName n = qname(e, "name");
                Apply.Call c = new Apply.Call(at, n, withParams(e, lower, Set.of()));
                calls.add(c);
                callSites.put(c, e);
                yield c;
            }
            case "apply-imports" -> {
                if (overrideRule) throw err(e, "XTSE3460", "xsl:apply-imports in a template rule of xsl:override");
                yield new Apply.Next(at, true, withParams(e, lower, Set.of()));
            }
            case "next-match" -> new Apply.Next(at, false, withParams(e, lower, Set.of("fallback")));
            case "value-of" -> {
                String select = e.attr("select");
                boolean content = !e.elements().isEmpty() || hasText(e);
                if (select != null && content) throw err(e, "XTSE0870", "xsl:value-of has both select and content");
                boolean unescaped = dOE(e);
                Code sep = avt(e, "separator", lower);
                Inst v = select != null
                        ? new Inst.ValueOf(at, expr(e, QName.of("", "select"), select, lower, false), null, sep, e.compat() && sep == null)
                        : new Inst.ValueOf(at, null, body(e, 0, lower), sep, false);
                yield unescaped ? new Inst.Unescaped(at, v) : v;
            }
            case "text" -> {
                if (!e.elements().isEmpty()) throw err(e, "XTSE0010", "xsl:text holds only text");
                boolean unescaped = dOE(e);
                Inst b = body(e, 0, lower);
                if (b instanceof Inst.Empty) yield new Inst.Text(at, "");
                yield unescaped ? new Inst.Unescaped(at, b) : b;
            }
            case "element" -> {
                Code name = avt(e, "name", lower);
                if (name == null) throw err(e, "XTSE0010", "xsl:element needs a name attribute");
                schemaFree(e);
                String uses = e.attr("use-attribute-sets");
                yield new Inst.Element(at, name, avt(e, "namespace", lower), scopeOf(e), uses == null ? null : sets(e, uses),
                        body(e, 0, lower), e.base, yes(e, "inherit-namespaces", true));
            }
            case "attribute" -> {
                Code name = avt(e, "name", lower);
                if (name == null) throw err(e, "XTSE0010", "xsl:attribute needs a name attribute");
                schemaFree(e);
                String select = e.attr("select");
                boolean content = !e.elements().isEmpty() || hasText(e);
                if (select != null && content) throw err(e, "XTSE0840", "xsl:attribute has both select and content");
                Code sep = avt(e, "separator", lower);
                yield new Inst.Attribute(at, name, avt(e, "namespace", lower), scopeOf(e),
                        select == null ? null : expr(e, QName.of("", "select"), select, lower, false),
                        content ? body(e, 0, lower) : null, sep, e.compat() && sep == null);
            }
            case "comment" -> {
                Object[] sb = selectOrBody(e, lower, "XTSE0940");
                yield new Inst.Comment(at, (Code) sb[0], (Inst) sb[1]);
            }
            case "processing-instruction" -> {
                Code name = avt(e, "name", lower);
                if (name == null) throw err(e, "XTSE0010", "xsl:processing-instruction needs a name attribute");
                Object[] sb = selectOrBody(e, lower, "XTSE0880");
                yield new Inst.Pi(at, name, (Code) sb[0], (Inst) sb[1]);
            }
            case "namespace" -> {
                Code name = avt(e, "name", lower);
                if (name == null) throw err(e, "XTSE0010", "xsl:namespace needs a name attribute");
                Object[] sb = selectOrBody(e, lower, "XTSE0910");
                yield new Inst.Namespace(at, name, (Code) sb[0], (Inst) sb[1]);
            }
            case "document" -> {
                schemaFree(e);
                yield new Inst.Document(at, body(e, 0, lower), e.base);
            }
            case "copy" -> {
                schemaFree(e);
                String select = e.attr("select");
                String uses = e.attr("use-attribute-sets");
                yield new Inst.Copy(at, select == null ? null : expr(e, QName.of("", "select"), select, lower, false),
                        yes(e, "copy-namespaces", true), uses == null ? null : sets(e, uses), body(e, 0, lower), e.base,
                        yes(e, "inherit-namespaces", true));
            }
            case "copy-of" -> {
                schemaFree(e);
                String select = e.attr("select");
                if (select == null) throw err(e, "XTSE0010", "xsl:copy-of needs a select attribute");
                empty(e);
                if (e.attr("copy-accumulators") != null) yes(e, "copy-accumulators", false);
                yield new Inst.CopyOf(at, expr(e, QName.of("", "select"), select, lower, false), yes(e, "copy-namespaces", true));
            }
            case "sequence" -> {
                String select = e.attr("select");
                if (select != null && hasContent(e)) throw err(e, "XTSE3185", "xsl:sequence has both select and content");
                if (select != null) yield new Inst.Select(at, expr(e, QName.of("", "select"), select, lower, false));
                yield body(e, 0, lower);
            }
            case "if" -> {
                String test = e.attr("test");
                if (test == null) throw err(e, "XTSE0010", "xsl:if needs a test attribute");
                yield new Inst.If(at, expr(e, QName.of("", "test"), test, lower, false), body(e, 0, lower));
            }
            case "choose" -> choose(e, lower);
            case "for-each" -> {
                String select = e.attr("select");
                if (select == null) throw err(e, "XTSE0010", "xsl:for-each needs a select attribute");
                Code s = expr(e, QName.of("", "select"), select, lower, false);
                Sort sort = sorts(e, lower);
                if (sort != null) s = sort.over(s);
                boolean saved = sawLast;
                sawLast = false;
                Inst b = body(e, afterSorts(e), lower);
                boolean last = sawLast;
                sawLast = saved || last;
                yield new Inst.ForEach(at, s, b, last);
            }
            case "message" -> {
                String select = e.attr("select");
                Code terminate = avt(e, "terminate", lower);
                if (terminate instanceof Avt a && a.isConstant()
                        && !Set.of("yes", "true", "1", "no", "false", "0").contains(a.fixed[0].strip())) {
                    throw err(e, "XTSE0020", "\"" + a.fixed[0] + "\" is not a valid value of terminate");
                }
                yield new Inst.Message(at, select == null ? null : expr(e, QName.of("", "select"), select, lower, false),
                        body(e, 0, lower), terminate, avt(e, "error-code", lower), e.namespaces(), "XTMM9000", false);
            }
            case "fallback" -> new Inst.Empty(at);
            case "where-populated" -> new Inst.WherePopulated(at, body(e, 0, lower));
            case "map" -> new Inst.MapOf(at, body(e, 0, lower));
            case "map-entry" -> {
                String key = e.attr("key");
                if (key == null) throw err(e, "XTSE0010", "xsl:map-entry needs a key attribute");
                String select = e.attr("select");
                if (select != null && hasContent(e)) throw err(e, "XTSE3280", "xsl:map-entry has both select and content");
                yield new Inst.MapEntry(at, expr(e, QName.of("", "key"), key, lower, false),
                        select != null ? expr(e, QName.of("", "select"), select, lower, false) : body(e, 0, lower));
            }
            case "assert" -> {
                String test = e.attr("test");
                if (test == null) throw err(e, "XTSE0010", "xsl:assert needs a test attribute");
                String select = e.attr("select");
                Code tested = expr(e, QName.of("", "test"), test, lower, false);
                Inst.Message failure = new Inst.Message(at, select == null ? null : expr(e, QName.of("", "select"), select, lower, false),
                        body(e, 0, lower), null, avt(e, "error-code", lower), e.namespaces(), "XTMM9001", true);
                yield assertions ? new Inst.Assert(at, tested, failure) : new Inst.Empty(at);
            }
            case "perform-sort" -> {
                Sort sort = sorts(e, lower);
                if (sort == null) throw err(e, "XTSE0010", "xsl:perform-sort needs an xsl:sort");
                String select = e.attr("select");
                int from = afterSorts(e);
                if (select == null) yield new Inst.Select(at, sort.over(body(e, from, lower)));
                for (int i = from; i < e.children.size(); i++) {
                    Object o = e.children.get(i);
                    if (o instanceof XElem c ? !c.is("fallback") : !Emit.whitespace(((XElem.Text) o).text())) {
                        throw err(e, "XTSE1040", "xsl:perform-sort with a select attribute holds only xsl:sort and xsl:fallback");
                    }
                }
                yield new Inst.Select(at, sort.over(expr(e, QName.of("", "select"), select, lower, false)));
            }
            case "for-each-group" -> forEachGroup(e, lower);
            case "number" -> number(e, lower);
            case "result-document", "analyze-string", "iterate", "try", "merge",
                 "evaluate", "source-document", "fork", "break", "next-iteration" ->
                    throw new UnsupportedOperationException("xsl:" + e.name.local());
            case "import" -> throw err(e, "XTSE0190", "xsl:import is a declaration, not an instruction");
            case "include" -> throw err(e, "XTSE0170", "xsl:include is a declaration, not an instruction");
            default -> {
                boolean fallback = false;
                for (XElem c : e.elements()) fallback |= c.is("fallback");
                if (e.forwards() && fallback) yield fallback(e, lower, "XTSE0010", "");
                throw err(e, "XTSE0010", "xsl:" + e.name.local() + " is not an instruction");
            }
        };
    }

    private final Map<Apply.Call, XElem> callSites = new IdentityHashMap<>();

    /** Whether the body being compiled is that of a template rule in {@code xsl:override}. */
    private boolean overrideRule;

    /** Whether {@code e} disables output escaping. */
    private static boolean dOE(XElem e) {
        String d = e.attr("disable-output-escaping");
        if (d == null) return false;
        if (!Set.of("yes", "no", "true", "false", "1", "0").contains(d.trim())) {
            throw err(e, "XTSE0020", "disable-output-escaping must be yes or no");
        }
        return Set.of("yes", "true", "1").contains(d.trim());
    }

    private static void schemaFree(XElem e) {
        if (e.attr("type") != null) throw new UnsupportedOperationException("type annotations");
        String v = e.attr("validation");
        if (v != null && !v.trim().equals("strip") && !v.trim().equals("preserve")) {
            if (!Set.of("strict", "lax").contains(v.trim())) throw err(e, "XTSE0020", "validation cannot be \"" + v + "\"");
            throw new UnsupportedOperationException("validation");
        }
    }

    /** The select expression, or the content, of an instruction that takes one or the other. */
    private Object[] selectOrBody(XElem e, Lower lower, String both) {
        String select = e.attr("select");
        boolean content = !e.elements().isEmpty() || hasText(e);
        if (select != null && content && both != null) throw err(e, both, "xsl:" + e.name.local() + " has both select and content");
        if (select != null) return new Object[] {expr(e, QName.of("", "select"), select, lower, false), null};
        return new Object[] {null, body(e, 0, lower)};
    }

    private static Map<String, String> scopeOf(XElem e) {
        Map<String, String> m = new HashMap<>(e.ns);
        m.putIfAbsent("", "");
        return m;
    }

    private Inst fallback(XElem e, Lower lower, String code, String message) {
        List<Inst> parts = new ArrayList<>();
        for (XElem c : e.elements()) if (c.is("fallback")) parts.add(body(c, 0, lower));
        if (parts.isEmpty()) return new Inst.Fail(at(e), code, message);
        return parts.size() == 1 ? parts.getFirst() : new Inst.Seq(at(e), parts.toArray(new Inst[0]));
    }

    private Inst choose(XElem e, Lower lower) {
        List<Code> tests = new ArrayList<>();
        List<Inst> branches = new ArrayList<>();
        Inst otherwise = null;
        for (Object o : e.children) {
            if (o instanceof XElem.Text t) {
                if (!Emit.whitespace(t.text())) throw err(e, "XTSE0010", "xsl:choose holds no text");
                continue;
            }
            XElem c = (XElem) o;
            checkAttributes(c);
            if (c.is("when")) {
                if (otherwise != null) throw err(c, "XTSE0010", "xsl:when after xsl:otherwise");
                String test = c.attr("test");
                if (test == null) throw err(c, "XTSE0010", "xsl:when needs a test attribute");
                tests.add(expr(c, QName.of("", "test"), test, lower, false));
                branches.add(body(c, 0, lower));
            } else if (c.is("otherwise")) {
                if (otherwise != null) throw err(c, "XTSE0010", "two xsl:otherwise");
                otherwise = body(c, 0, lower);
            } else {
                throw err(c, "XTSE0010", "xsl:choose holds only xsl:when and xsl:otherwise");
            }
        }
        if (tests.isEmpty()) throw err(e, "XTSE0010", "xsl:choose needs an xsl:when");
        return new Inst.Choose(at(e), tests.toArray(new Code[0]), branches.toArray(new Inst[0]), otherwise);
    }

    private Inst applyTemplates(XElem e, Lower lower) {
        String select = e.attr("select");
        Code s = select == null ? expr(e, "child::node()", lower, false, e.line, e.column)
                : expr(e, QName.of("", "select"), select, lower, false);
        Sort sort = sorts(e, lower);
        if (sort != null) s = sort.over(s);
        String m = trim(e.attr("mode"));
        Mode mode;
        if (m == null || m.equals("#default")) mode = defaultMode(e);
        else if (m.equals("#current")) mode = null;
        else if (m.equals("#unnamed")) mode = unnamedMode(e);
        else mode = namedMode(e, m);
        return new Apply.Templates(at(e), s, mode, withParams(e, lower, Set.of("sort")), select == null);
    }

    private static final String[] GROUPINGS = {"group-by", "group-adjacent", "group-starting-with", "group-ending-with"};

    private Inst forEachGroup(XElem e, Lower lower) {
        String select = e.attr("select");
        if (select == null) throw err(e, "XTSE0010", "xsl:for-each-group needs a select attribute");
        int how = -1;
        for (int k = 0; k < GROUPINGS.length; k++) {
            if (e.attr(GROUPINGS[k]) == null) continue;
            if (how >= 0) throw err(e, "XTSE1080", "xsl:for-each-group has both " + GROUPINGS[how] + " and " + GROUPINGS[k]);
            how = k;
        }
        if (how < 0) throw err(e, "XTSE1080", "xsl:for-each-group needs group-by, group-adjacent, group-starting-with or group-ending-with");
        boolean byPattern = how >= Grouping.STARTING;
        if (byPattern && (e.attr("collation") != null || e.attr("composite") != null)) {
            throw err(e, "XTSE1090", "collation and composite go with group-by and group-adjacent only");
        }
        Code s = expr(e, QName.of("", "select"), select, lower, false);
        String text = e.attr(GROUPINGS[how]);
        Code key = byPattern ? null : expr(e, QName.of("", GROUPINGS[how]), text, lower, false);
        Pattern pattern = byPattern ? pattern(e, GROUPINGS[how], text, lower) : null;
        Code collation = avt(e, "collation", lower);
        Collation fixed = e.collation;
        if (collation instanceof Avt t && t.isConstant()) {
            fixed = Sort.collation(t.fixed[0], e.base, "XTDE1110", at(e));
            collation = null;
        }
        Sort sort = sorts(e, lower);
        Inst body = body(e, afterSorts(e), lower);
        return new Grouping(at(e), s, how, key, pattern, yes(e, "composite", false), collation, fixed, e.base, sort, body);
    }

    /** The {@code xsl:sort} children of {@code e} compiled, or null when it has none. */
    private Sort sorts(XElem e, Lower lower) {
        List<Sort.Key> keys = new ArrayList<>();
        Code stable = null;
        for (XElem c : e.elements()) {
            if (!c.is("sort")) continue;
            checkAttributes(c);
            String select = c.attr("select");
            boolean content = hasContent(c);
            if (select != null && content) throw err(c, "XTSE1015", "xsl:sort has both select and content");
            if (!keys.isEmpty() && c.attr("stable") != null) {
                throw err(c, "XTSE1017", "only the first xsl:sort of an instruction may have a stable attribute");
            }
            if (keys.isEmpty()) stable = avt(c, "stable", lower);
            Code key = select != null ? expr(c, QName.of("", "select"), select, lower, false) : null;
            Inst body = content ? body(c, 0, lower) : null;
            if (key == null && body == null) key = expr(c, ".", lower, false, c.line, c.column);
            for (String a : List.of("order", "data-type", "case-order", "lang", "stable")) {
                if (avt(c, a, lower) instanceof Avt t && t.isConstant() && !Sort.valid(a, t.fixed[0].strip())) {
                    throw err(c, "XTSE0020", "\"" + t.fixed[0] + "\" is not a valid value of " + a);
                }
            }
            Code collation = avt(c, "collation", lower);
            Collation fixed = c.collation;
            if (collation instanceof Avt t && t.isConstant()) {
                fixed = Sort.collation(t.fixed[0], c.base, "XTDE1035", at(c));
                collation = null;
            }
            keys.add(new Sort.Key(key, body, avt(c, "order", lower), avt(c, "data-type", lower), avt(c, "case-order", lower),
                    avt(c, "lang", lower), collation, fixed, c.base, c.compat(), at(c)));
        }
        return keys.isEmpty() ? null : new Sort(keys.toArray(new Sort.Key[0]), stable);
    }

    /** {@code xsl:number}: with {@code value}, none of {@code select}, {@code level}, {@code count} and {@code from}. */
    private Inst number(XElem e, Lower lower) {
        if (!e.elements().isEmpty() || hasText(e)) throw err(e, "XTSE0010", "xsl:number has no content");
        String value = e.attr("value");
        if (value != null && (e.attr("select") != null || e.attr("level") != null || e.attr("count") != null || e.attr("from") != null)) {
            throw err(e, "XTSE0975", "xsl:number has a value attribute and one of select, level, count or from");
        }
        String l = e.attr("level");
        int level = l == null ? Number.SINGLE : switch (l.strip()) {
            case "single" -> Number.SINGLE;
            case "multiple" -> Number.MULTIPLE;
            case "any" -> Number.ANY;
            default -> throw err(e, "XTSE0020", "\"" + l + "\" is not a valid value of level");
        };
        for (String a : List.of("start-at", "grouping-size", "letter-value", "lang")) {
            if (avt(e, a, lower) instanceof Avt t && t.isConstant() && !Number.valid(a, t.fixed[0])) {
                throw err(e, "XTSE0020", "\"" + t.fixed[0] + "\" is not a valid value of " + a);
            }
        }
        String select = e.attr("select");
        String count = e.attr("count");
        String from = e.attr("from");
        return new Number(at(e), value == null ? null : expr(e, QName.of("", "value"), value, lower, false),
                select == null ? null : expr(e, QName.of("", "select"), select, lower, false), level,
                count == null ? null : pattern(e, "count", count, lower), from == null ? null : pattern(e, "from", from, lower),
                avt(e, "format", lower), avt(e, "lang", lower), avt(e, "letter-value", lower), avt(e, "ordinal", lower),
                avt(e, "start-at", lower), avt(e, "grouping-separator", lower), avt(e, "grouping-size", lower), e.compat());
    }

    /** The index of the first child of {@code e} after the {@code xsl:sort} elements, and the whitespace, it starts with. */
    private static int afterSorts(XElem e) {
        int i = 0;
        for (; i < e.children.size(); i++) {
            Object o = e.children.get(i);
            if (o instanceof XElem c ? !c.is("sort") : !Emit.whitespace(((XElem.Text) o).text())) break;
        }
        return i;
    }

    /** The unnamed mode, named explicitly by {@code e}: a package with {@code declared-modes} must declare it. */
    private Mode unnamedMode(XElem e) {
        Mode u = mode(Names.UNNAMED);
        if (declaredModes && !u.declared) throw err(e, "XTSE3085", "the unnamed mode is not declared");
        return u;
    }

    /** The {@code xsl:with-param} children of {@code e}, which holds no other children but those named in {@code others}. */
    private Apply.WithParams withParams(XElem e, Lower lower, Set<String> others) {
        List<QName> names = new ArrayList<>();
        List<Code> values = new ArrayList<>();
        List<Boolean> tunnel = new ArrayList<>();
        if (hasText(e)) throw err(e, "XTSE0010", "xsl:" + e.name.local() + " holds no text");
        for (XElem c : e.elements()) {
            if (!c.is("with-param")) {
                if (c.isXsl() && others.contains(c.name.local())) continue;
                throw err(c, "XTSE0010", "xsl:" + e.name.local() + " holds no " + c.name.lexical());
            }
            checkAttributes(c);
            QName n = qname(c, "name");
            boolean t = yes(c, "tunnel", false);
            for (int i = 0; i < names.size(); i++) {
                if (names.get(i).equals(n) && tunnel.get(i) == t) throw err(c, "XTSE0670", "two parameters are named " + n.lexical());
            }
            names.add(n);
            values.add(value(c, lower, as(c), "XTTE0590"));
            tunnel.add(t);
        }
        if (names.isEmpty()) return Apply.WithParams.NONE;
        boolean[] tu = new boolean[tunnel.size()];
        for (int i = 0; i < tu.length; i++) tu[i] = tunnel.get(i);
        return new Apply.WithParams(names.toArray(new QName[0]), values.toArray(new Code[0]), tu);
    }

    /** A literal result element. */
    private Inst literal(XElem e, Lower lower) {
        for (QName n : e.attrs.keySet()) {
            if (Names.XSL.equals(n.uri()) && !Set.of("use-attribute-sets", "type", "validation", "inherit-namespaces")
                    .contains(n.local()) && !STANDARD.contains(n.local()) && !e.forwards()) {
                throw err(e, "XTSE0805", "a literal result element has no attribute " + n.lexical());
            }
        }
        QName name = alias(e.name, true);
        List<String> prefixes = new ArrayList<>();
        List<String> uris = new ArrayList<>();
        for (Map.Entry<String, String> n : e.ns.entrySet()) {
            String uri = n.getValue();
            if (uri.equals(Names.XSL)) continue;
            String[] a = aliases.get(uri);
            if (a != null) {
                if (a[1].equals(Names.XSL)) continue;
                prefixes.add(a[0]);
                uris.add(a[1]);
                continue;
            }
            if (e.excluded.contains(uri)) continue;
            if (aliasTarget(uri)) continue;
            prefixes.add(n.getKey());
            uris.add(uri);
        }
        List<QName> names = new ArrayList<>();
        List<Code> values = new ArrayList<>();
        for (Map.Entry<QName, String> a : e.attrs.entrySet()) {
            QName n = a.getKey();
            if (Names.XSL.equals(n.uri())) continue;
            names.add(alias(n, false));
            values.add(avt(e, n, a.getValue(), lower));
        }
        String uses = e.xslAttr("use-attribute-sets");
        if (e.xslAttr("type") != null) throw new UnsupportedOperationException("type annotations");
        String v = e.xslAttr("validation");
        if (v != null && !v.trim().equals("strip") && !v.trim().equals("preserve")) throw new UnsupportedOperationException("validation");
        String inherit = e.xslAttr("inherit-namespaces");
        return new Inst.Literal(at(e), name, prefixes.toArray(new String[0]), uris.toArray(new String[0]),
                names.toArray(new QName[0]), values.toArray(new Code[0]), uses == null ? null : sets(e, uses),
                body(e, 0, lower), e.base, inherit == null || bool(e, "xsl:inherit-namespaces", inherit));
    }

    /** Whether {@code uri} is the namespace an alias stands for: the stylesheet's own spelling of it is not output. */
    private boolean aliasTarget(String uri) {
        return aliases.containsKey(uri);
    }

    private QName alias(QName n, boolean element) {
        if (n.uri().isEmpty() && !element) return n;
        String[] a = aliases.get(n.uri());
        if (a == null) return n;
        if (a[1].isEmpty()) return QName.of("", n.local());
        return new QName(a[1], n.local(), a[0]);
    }

    // ================================================================== linking

    private void link() {
        for (Apply.Call c : calls) {
            Template t;
            if (c.name.uri().equals(Names.XSL) && c.name.local().equals("original")) {
                Comp o = original(callSites.get(c));
                t = o != null && o.kind.equals("template") ? (Template) o.target : null;
            } else {
                t = named.get(c.name);
                if (t != null) t = (Template) resolve(t);
            }
            if (t == null) throw err(callSites.get(c), "XTSE0650", "there is no template named " + c.name.lexical());
            c.template = t;
            for (Template.Param p : t.params) {
                if (p.required && !p.tunnel) {
                    boolean passed = false;
                    for (int i = 0; i < c.params.names.length; i++) passed |= c.params.names[i].equals(p.name) && !c.params.tunnel[i];
                    if (!passed) throw err(callSites.get(c), "XTSE0690", "the required parameter $" + p.name.lexical() + " is not passed");
                }
            }
            for (int i = 0; i < c.params.names.length; i++) {
                if (c.params.tunnel[i]) continue;
                boolean declared = false;
                for (Template.Param p : t.params) declared |= p.name.equals(c.params.names[i]) && !p.tunnel;
                if (!declared && t.at > 0) {
                    XElem site = callSites.get(c);
                    if (!site.forwards() && !site.compat()) {
                        throw err(site, "XTSE0680", "the template " + c.name.lexical() + " has no parameter $" + c.params.names[i].lexical());
                    }
                }
            }
        }
        for (AttributeSets.Set s : attributeSets.values()) cycle(s, new ArrayList<>());
        for (Mode m : modes.values()) {
            if (m != null && !acceptedModes.contains(m)) {
                m.rules.addAll(allModeRules);
                for (Rule r : m.rules) {
                    m.patternFrame = Math.max(m.patternFrame, r.frameSize);
                    m.usesLast |= r.template.usesLast;
                }
                m.seal();
            }
        }
    }

    /**
     * XTSE0720 when attribute set {@code s} uses itself through sets of this package; a set that does so through a set
     * of a used package, as an override can make it, is marked circular and raises XTDE0640 when it is used.
     */
    private void cycle(AttributeSets.Set s, List<AttributeSets.Set> path) {
        if (s.circular) return;
        if (s.expanding) {
            List<AttributeSets.Set> loop = path.subList(path.indexOf(s), path.size());
            boolean own = true;
            for (AttributeSets.Set l : loop) own &= declOf.containsKey(l);
            if (own) {
                List<Decl> ds = attributeSetDecls.get(s.name);
                throw err(ds.getFirst().e(), "XTSE0720", "the attribute set " + s.name.lexical() + " uses itself");
            }
            for (AttributeSets.Set l : loop) l.circular = true;
            return;
        }
        s.expanding = true;
        path.add(s);
        for (AttributeSets.Part p : s.parts) if (p.uses != null) for (AttributeSets.Set u : p.uses.sets) cycle(u, path);
        path.removeLast();
        s.expanding = false;
    }

    static boolean isNCName(String s) { return XmlChars.isNCName(s); }
}
