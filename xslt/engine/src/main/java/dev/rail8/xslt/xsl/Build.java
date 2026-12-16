package dev.rail8.xslt.xsl;

import dev.rail8.xslt.Files;
import dev.rail8.xslt.Where;
import dev.rail8.xslt.ir.Callable;
import dev.rail8.xslt.ir.Expr;
import dev.rail8.xslt.ir.Lower;
import dev.rail8.xslt.run.Code;
import dev.rail8.xslt.run.Compiled;
import dev.rail8.xslt.run.Convert;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.run.Library;
import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.run.UserFunction;
import dev.rail8.xslt.run.Values;
import dev.rail8.xslt.ser.Params;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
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
    private final Map<QName, String> staticParams;
    private final Supplier<Run> folds;
    private final Runnable check;
    private final long maxModuleBytes;
    private final Positions positions = new Positions();
    private final Sheet sheet = new Sheet(positions);

    // the static phase
    private final Map<QName, Integer> staticIndex = new HashMap<>();
    private final List<Sequence> staticValues = new ArrayList<>();
    private final Map<XElem, Sequence> staticConst = new IdentityHashMap<>();
    private final Map<String, Tree> trees = new HashMap<>();
    private int order;

    // what an expression being compiled is in
    private XElem scope;
    private boolean scopeStatic;
    private boolean sawLast;

    // declarations
    private final List<Decl> decls = new ArrayList<>();
    private final Map<QName, Integer> globalIndex = new HashMap<>();
    private final List<Sheet.Global> globals = new ArrayList<>();
    private final Map<Sheet.Global, Decl> globalDecls = new IdentityHashMap<>();
    private final Map<QName, Integer> globalPrecedence = new HashMap<>();
    private final Map<String, Integer> functionPrecedence = new HashMap<>();
    private final Map<UserFunction, Decl> functionDecls = new IdentityHashMap<>();
    private final List<Map.Entry<UserFunction, Decl>> shadowedFunctions = new ArrayList<>();
    private final Map<QName, Integer> namedPrecedence = new HashMap<>();
    private final Map<QName, AttributeSets.Set> attributeSets = new HashMap<>();
    private final Map<QName, List<Decl>> attributeSetDecls = new HashMap<>();
    private final Map<String, String[]> aliases = new HashMap<>();
    private final Map<String, Integer> aliasPrecedence = new HashMap<>();
    private final List<Apply.Call> calls = new ArrayList<>();
    private final List<Rule> allModeRules = new ArrayList<>();
    private final Map<QName, List<Decl>> modeDecls = new LinkedHashMap<>();
    private final Map<QName, Map<String, Object[]>> outputDecls = new HashMap<>();
    private final Map<QName, List<Decl>> characterMaps = new HashMap<>();
    private boolean declaredModes;

    private Build(XmlRuntime xml, Files files, Map<QName, String> staticParams, Supplier<Run> folds, Runnable check,
                  long maxModuleBytes) {
        this.xml = xml;
        this.files = files;
        this.staticParams = staticParams;
        this.folds = folds;
        this.check = check;
        this.maxModuleBytes = maxModuleBytes;
    }

    /**
     * The stylesheet whose principal module {@code files} spells {@code principal}; {@code staticParams} are the values of
     * its static parameters, as untyped text. {@code folds} gives the runs that evaluate at build; {@code check} throws to
     * end the build.
     */
    public static Sheet compile(String principal, Files files, Map<QName, String> staticParams, XmlRuntime xml,
                                Supplier<Run> folds, Runnable check, long maxModuleBytes) {
        Build b = new Build(xml, files, staticParams, folds, check, maxModuleBytes);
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

    private Sheet build(String principal) {
        Level top = new Level();
        XElem root = load(principal, null);
        Deque<String> chain = new ArrayDeque<>();
        chain.push(principal);
        readModule(root, top, chain);
        number(top, new int[] {0});
        sheet.baseUri = principal;
        flatten(top);
        declare();
        compileAll();
        link();
        return sheet;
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

    private XElem load(String uri, XElem from) {
        Tree t = trees.get(uri);
        if (t == null) {
            if (!files.names().contains(uri)) {
                throw new StaticError("XTSE0165", "there is no stylesheet module " + uri, from == null ? new Where(uri, 1, 1) : from.where());
            }
            Run r = folds.get();
            try {
                t = Xml.parse(new ByteSource(() -> files.open(uri).orElseThrow(), -1, uri), Shape.MODULE,
                        new ParseEnv(xml, InputLimits.defaults(maxModuleBytes, maxModuleBytes * 8), r.xmlMeter(), r));
            } catch (ParseError p) {
                throw new StaticError("XTSE0165", "the module " + uri + " is not well-formed: " + p.getMessage(),
                        from == null ? new Where(uri, 1, 1) : from.where());
            }
            trees.put(uri, t);
        }
        Module m = new Module(uri);
        XElem root = XElem.of(t, m);
        if (root == null) throw new StaticError("XTSE0165", "the module " + uri + " has no element", new Where(uri, 1, 1));
        m.root = root;
        return root;
    }

    private static StaticError err(XElem e, String code, String message) {
        return new StaticError(code, message, e.where());
    }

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
        if (!stat(root)) return;
        if (root.attr("version") == null && !root.is("package")) throw err(root, "XTSE0010", "xsl:stylesheet needs a version attribute");
        checkAttributes(root);
        if (root.is("package") && "yes".equals(trim(root.attr("declared-modes")))) declaredModes = true;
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
                case "use-package" -> usePackage(e, level, chain);
                default -> {
                    if (!TOP_LEVEL.contains(e.name.local())) {
                        if (e.forwards()) continue;
                        throw err(e, "XTSE0010", "xsl:" + e.name.local() + " is not a declaration");
                    }
                    checkAttributes(e);
                    descend(e);
                    if ((e.is("variable") || e.is("param")) && yes(e, "static", false)) staticDecl(e);
                    level.decls.add(new Decl(e, level, order++));
                }
            }
        }
    }

    private static final Set<String> TOP_LEVEL = Set.of("template", "function", "variable", "param", "attribute-set",
            "output", "character-map", "namespace-alias", "strip-space", "preserve-space", "decimal-format", "key",
            "mode", "accumulator", "global-context-item", "import-schema", "expose", "use-package");

    private String href(XElem e) {
        String h = e.attr("href");
        if (h == null) throw err(e, "XTSE0010", "xsl:" + e.name.local() + " needs an href attribute");
        return Uris.resolve(h, e.base);
    }

    /** {@code xsl:use-package}: the package's modules as a level imported below the using one. */
    private void usePackage(XElem e, Level level, Deque<String> chain) {
        String name = e.attr("name");
        if (name == null) throw err(e, "XTSE0010", "xsl:use-package needs a name attribute");
        String version = e.attr("package-version");
        String found = null;
        for (String spelling : packageCandidates(e.module.spelling)) {
            if (chain.contains(spelling)) continue;
            XElem r;
            try {
                r = load(spelling, e);
            } catch (StaticError x) {
                continue;
            }
            if (!r.is("package") || !name.trim().equals(trim(r.attr("name")))) continue;
            if (version != null && !versionMatches(version.trim(), trim(r.attr("package-version")))) continue;
            found = spelling;
            break;
        }
        if (found == null) throw err(e, "XTSE3000", "no package " + name + " is listed");
        Level sub = new Level();
        level.imports.add(sub);
        chain.push(found);
        readModule(load(found, e), sub, chain);
        chain.pop();
        for (XElem c : e.elements()) {
            if (!stat(c)) continue;
            if (c.is("override")) {
                for (XElem d : c.elements()) {
                    if (!stat(d)) continue;
                    descend(d);
                    level.decls.add(new Decl(d, level, order++));
                }
            }
        }
    }

    /**
     * The modules that may be packages, in the order {@code xsl:use-package} looks: those in the directory of the module
     * {@code from} first, then the others, each group by name. A module whose bytes do not hold {@code package} is left out
     * unparsed.
     */
    private List<String> packageCandidates(String from) {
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

    private static boolean versionMatches(String wanted, String have) {
        if (wanted.equals("*")) return true;
        if (have == null) have = "1";
        if (wanted.endsWith(".*")) return have.startsWith(wanted.substring(0, wanted.length() - 1)) || have.equals(wanted.substring(0, wanted.length() - 2));
        if (wanted.contains(" to ")) return true;
        return wanted.equals(have);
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
        e.expandText = p.expandText;
        e.defaultMode = p.defaultMode;
        e.excluded = p.excluded;
        e.extensions = p.extensions;
    }

    private void shadows(XElem e) {
        List<QName> shadow = null;
        for (QName n : e.attrs.keySet()) {
            boolean s = e.isXsl() ? n.uri().isEmpty() : Names.XSL.equals(n.uri());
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

    private void props(XElem e) {
        String v = e.std("version");
        if (v != null) {
            try {
                e.version = new BigDecimal(v.trim());
            } catch (NumberFormatException x) {
                throw err(e, "XTSE0110", "the version \"" + v + "\" is not a number");
            }
        }
        String x = e.std("xpath-default-namespace");
        if (x != null) e.xpathNs = x.trim();
        String t = e.std("expand-text");
        if (t != null) e.expandText = bool(e, "expand-text", t);
        String m = e.std("default-mode");
        if (m != null) {
            String s = m.trim();
            e.defaultMode = s.equals("#unnamed") ? s : Names.eqName(s, e.namespaces(), at(e), "XTSE0020").eqName();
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

    private void staticDecl(XElem e) {
        QName name = qname(e, "name");
        String as = e.attr("as");
        Convert conv = as == null ? null : new Convert(type(e, as), e.compat());
        Sequence v;
        String select = e.attr("select");
        if (e.is("param") && staticParams.containsKey(name)) {
            v = StringValue.untyped(staticParams.get(name));
            if (conv != null) v = convertStatic(conv, v, at(e));
        } else if (e.is("param") && yes(e, "required", false)) {
            throw err(e, "XTDE0050", "no value is given for the required static parameter $" + name.lexical());
        } else {
            if (!e.elements().isEmpty() || hasText(e)) throw err(e, "XTSE0010", "a static variable takes its value from select");
            v = select == null ? (conv == null ? StringValue.of("") : dev.rail8.xslt.xdm.Items.EMPTY)
                    : evalStatic(e, QName.of("", "select"), select);
            if (conv != null) v = convertStatic(conv, v, at(e));
        }
        Integer i = staticIndex.get(name);
        if (i != null) staticValues.set(i, v);
        else {
            staticIndex.put(name, staticValues.size());
            staticValues.add(v);
        }
        staticConst.put(e, v);
    }

    private Sequence convertStatic(Convert conv, Sequence v, int at) {
        Ctx c = new Ctx(folds.get(), Compiled.buildEnv(new Sequence[0], null, xml), new Sequence[0]);
        return conv.apply(v, c, "XTTE0590", at);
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
            if (p.text().isBlank()) continue;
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
                    e.compat(), xml, folds, check, (n, a) -> function(e, isStatic, n, a));
        } finally {
            scope = savedScope;
            scopeStatic = savedStatic;
        }
    }

    /** The function a call names in the current scope. */
    private Callable function(QName name, Integer arity) { return function(scope, scopeStatic, name, arity); }

    /** The function {@code name#arity} as the element {@code e} sees it, in a static expression when {@code isStatic}. */
    private Callable function(XElem e, boolean isStatic, QName name, int arity) {
        XFunctions.Scope s = new XFunctions.Scope(e == null ? Map.of() : e.namespaces(), isStatic,
                (n, a) -> sheet.functions.containsKey(Sheet.key(n, a)), e == null ? null : e.base);
        Callable c = XFunctions.lookup(name, arity, s);
        if (c != null) return c;
        c = Library.INSTANCE.lookup(name, arity);
        if (c != null) return c;
        if (isStatic) return null;
        return sheet.functions.get(Sheet.key(name, arity));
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
        return Names.eqName(v, e.namespaces(), at(e), "XTSE0280");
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
            if (p.text().isBlank()) continue;
            Ast ast = parse(e, p.text(), base + p.offset());
            fixed.add(b.toString());
            b.setLength(0);
            exprs.add(code(e, ast, base + p.offset(), lower, false));
        }
        fixed.add(b.toString());
        if (exprs.isEmpty()) return Avt.constant(base, fixed.getFirst());
        return new Avt(base, fixed.toArray(new String[0]), exprs.toArray(new Code[0]), e.compat(), tvt);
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
                if (!allowed.contains(n.local()) && !STANDARD.contains(n.local())) {
                    throw err(e, "XTSE0090", "xsl:" + e.name.local() + " has no attribute " + n.local());
                }
            } else if (Names.XSL.equals(n.uri())) {
                throw err(e, "XTSE0090", "xsl:" + e.name.local() + " has an attribute in the XSLT namespace: " + n.lexical());
            }
        }
    }

    // ================================================================== declarations

    private void declare() {
        mode(Names.UNNAMED);
        for (Decl d : decls) {
            check.run();
            XElem e = d.e();
            switch (e.name.local()) {
                case "template" -> declareTemplate(d);
                case "function" -> declareFunction(d);
                case "variable", "param" -> declareGlobal(d);
                case "attribute-set" -> {
                    QName n = qname(e, "name");
                    attributeSets.computeIfAbsent(n, AttributeSets.Set::new);
                    attributeSetDecls.computeIfAbsent(n, k -> new ArrayList<>()).add(d);
                }
                case "mode" -> declareMode(d);
                case "output" -> declareOutput(d);
                case "character-map" -> characterMaps.computeIfAbsent(qname(e, "name"), k -> new ArrayList<>()).add(d);
                case "namespace-alias" -> declareAlias(d);
                case "import-schema" -> throw new UnsupportedOperationException("xsl:import-schema");
                case "strip-space", "preserve-space" -> declareSpace(d);
                default -> { }
            }
        }
        resolveModes();
        String dm = decls.isEmpty() ? "#unnamed" : principalDefaultMode();
        sheet.defaultMode = dm.equals("#unnamed") ? sheet.modes.get(Names.UNNAMED) : mode(eqName(dm));
        sheet.globals = globals.toArray(new Sheet.Global[0]);
        sheet.globalIndex.putAll(globalIndex);
    }

    private String principalDefaultMode() {
        XElem e = decls.getLast().e();
        while (e.parent != null) e = e.parent;
        // the principal module's root, read last of all its level's modules
        for (Decl d : decls) if (d.level().precedence == maxPrecedence()) {
            XElem r = d.e();
            while (r.parent != null) r = r.parent;
            return r.defaultMode;
        }
        return e.defaultMode;
    }

    private int maxPrecedence() {
        int m = 0;
        for (Decl d : decls) m = Math.max(m, d.precedence());
        return m;
    }

    private static QName eqName(String s) {
        int close = s.indexOf('}');
        return QName.of(s.substring(2, close), s.substring(close + 1));
    }

    private Mode mode(QName name) {
        return sheet.modes.computeIfAbsent(name, Mode::new);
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
        QName name = nameText == null ? null : qname(e, "name");
        Template t = new Template(name, at(e), d.precedence(), d.order());
        t.importLow = d.level().low;
        if (name != null) {
            Integer p = namedPrecedence.get(name);
            if (p != null && p == d.precedence()) {
                throw err(e, "XTSE0660", "two templates of one import precedence are named " + name.lexical());
            }
            if (p == null || p < d.precedence()) {
                namedPrecedence.put(name, d.precedence());
                sheet.named.put(name, t);
            }
        }
        templates.add(new Object[] {t, d});
    }

    private void declareFunction(Decl d) {
        XElem e = d.e();
        QName name = qname(e, "name");
        if (name.uri().isEmpty()) throw err(e, "XTSE0740", "a stylesheet function's name needs a prefix");
        if (reserved(name.uri())) throw err(e, "XTSE0080", "the namespace of " + name.lexical() + " is reserved");
        List<SequenceType> params = new ArrayList<>();
        Set<QName> seen = new HashSet<>();
        for (XElem c : e.elements()) {
            if (!c.is("param")) continue;
            QName pn = qname(c, "name");
            if (!seen.add(pn)) throw err(c, "XTSE0580", "two parameters are named " + pn.lexical());
            if (c.attr("select") != null || !c.elements().isEmpty() || hasText(c)) {
                throw err(c, "XTSE0760", "a parameter of a function has no default value");
            }
            if (c.attr("required") != null && !yes(c, "required", true)) {
                throw err(c, "XTSE0020", "a parameter of a function is required");
            }
            String as = c.attr("as");
            params.add(as == null ? SequenceType.ANY : type(c, as));
        }
        String as = e.attr("as");
        SequenceType result = as == null ? SequenceType.ANY : type(e, as);
        UserFunction f = new UserFunction(name, params, result, e.compat(), x -> ((XCtx) x).bare());
        String key = Sheet.key(name, params.size());
        Integer p = functionPrecedence.get(key);
        if (p != null && p == d.precedence()) {
            throw err(e, "XTSE0770", "two functions of one import precedence are named " + name.lexical() + "#" + params.size());
        }
        if (p == null || p < d.precedence()) {
            UserFunction old = sheet.functions.get(key);
            if (old != null) shadowedFunctions.add(Map.entry(old, functionDecls.get(old)));
            functionPrecedence.put(key, d.precedence());
            sheet.functions.put(key, f);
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
        g.constant = staticConst.get(e);
        globalDecls.put(g, d);
        Integer p = globalPrecedence.get(name);
        if (p != null && p == d.precedence()) {
            boolean bothStatic = g.constant != null && globals.get(globalIndex.get(name)).constant != null;
            if (!bothStatic) throw err(e, "XTSE0630", "two global variables of one import precedence are named " + name.lexical());
        }
        if (p == null) {
            globalPrecedence.put(name, d.precedence());
            globalIndex.put(name, globals.size());
            globals.add(g);
        } else if (p < d.precedence()) {
            globalPrecedence.put(name, d.precedence());
            globals.set(globalIndex.get(name), g);
        }
    }

    private void declareMode(Decl d) {
        XElem e = d.e();
        String n = e.attr("name");
        QName name = n == null ? Names.UNNAMED : qname(e, "name");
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
            }
            case "typed" -> {
                if (!Set.of("yes", "no", "true", "false", "1", "0", "strict", "lax", "unspecified").contains(v)) {
                    throw err(e, "XTSE0020", "typed cannot be \"" + v + "\"");
                }
            }
            default -> { }
        }
    }

    private void declareAlias(Decl d) {
        XElem e = d.e();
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
                uri = namespaceOf(e, t.substring(0, t.length() - 2));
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
            sheet.space.add(new Sheet.Space(uri, local, strip, d.precedence(), priority));
        }
    }

    // ------------------------------------------------------------------ output

    private static final Set<String> BOOLEAN_OUTPUT = Set.of("allow-duplicate-names", "build-tree", "byte-order-mark",
            "escape-uri-attributes", "include-content-type", "indent", "omit-xml-declaration", "undeclare-prefixes");

    private void declareOutput(Decl d) {
        XElem e = d.e();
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
            default -> v;
        };
    }

    private Params params(QName name, XElem at) {
        Map<String, Object[]> m = outputDecls.get(name);
        Params.Builder b = new Params.Builder(Sheet.XSLT_DEFAULTS);
        if (m == null) return b.build();
        for (Map.Entry<String, Object[]> a : m.entrySet()) {
            Object[] v = a.getValue();
            if (v.length > 2 && v[2] == Boolean.TRUE) {
                throw new StaticError("XTSE1560", "two xsl:output declarations give " + a.getKey() + " different values",
                        at == null ? null : at.where());
            }
            String k = a.getKey();
            switch (k) {
                case "build-tree", "parameter-document" -> { }
                case "use-character-maps" -> {
                    @SuppressWarnings("unchecked")
                    List<QName> names = (List<QName>) v[0];
                    b.set(k, characterMap(names, new HashSet<>(), at));
                }
                case "standalone" -> b.set(k, "omit".equals(v[0]) ? null : v[0]);
                default -> b.set(k, v[0]);
            }
        }
        return b.build();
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
        for (Object[] t : templates) compileTemplate((Template) t[0], (Decl) t[1]);
    }

    private void compileGlobal(Sheet.Global g, Decl d) {
        if (g.constant != null) return;
        XElem e = d.e();
        Lower lower = new Lower(this::function, globalIndex, check);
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
        Lower lower = new Lower(this::function, globalIndex, check);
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
            for (XElem c : e.elements()) {
                if (!c.is("attribute")) throw err(c, "XTSE0010", "an attribute set holds only xsl:attribute");
            }
            Lower lower = new Lower(this::function, globalIndex, check);
            part.body = body(e, 0, lower);
            part.frameSize = lower.frameSize();
            set.parts.add(part);
        }
    }

    private AttributeSets sets(XElem e, String names) {
        List<AttributeSets.Set> out = new ArrayList<>();
        for (String t : names.trim().split("\\s+")) {
            if (t.isEmpty()) continue;
            QName n = Names.eqName(t, e.namespaces(), at(e), "XTSE0710");
            AttributeSets.Set s = attributeSets.get(n);
            if (s == null) throw err(e, "XTSE0710", "there is no attribute set " + n.lexical());
            out.add(s);
        }
        return out.isEmpty() ? null : new AttributeSets(out.toArray(new AttributeSets.Set[0]));
    }

    private void compileTemplate(Template t, Decl d) {
        XElem e = d.e();
        Lower lower = new Lower(this::function, globalIndex, check);
        boolean savedLast = sawLast;
        sawLast = false;
        List<Template.Param> params = new ArrayList<>();
        Set<QName> seen = new HashSet<>();
        int from = 0;
        int bound = 0;
        for (int i = 0; i < e.children.size(); i++) {
            Object o = e.children.get(i);
            if (o instanceof XElem.Text) continue;
            XElem c = (XElem) o;
            if (c.is("context-item")) {
                if (t.name == null) throw err(c, "XTSE0010", "xsl:context-item belongs to a named template");
                String use = trim(c.attr("use"));
                if (use != null) {
                    switch (use) {
                        case "required" -> t.contextRequired = true;
                        case "optional" -> { }
                        case "absent" -> t.contextAbsent = true;
                        default -> throw err(c, "XTSE0020", "use cannot be \"" + use + "\"");
                    }
                }
                String as = c.attr("as");
                if (as != null) {
                    if (t.contextAbsent) throw err(c, "XTSE3089", "an absent context item has no type");
                    t.contextType = type(c, as);
                }
                from = i + 1;
                continue;
            }
            if (!c.is("param")) break;
            QName pn = qname(c, "name");
            if (!seen.add(pn)) throw err(c, "XTSE0580", "two parameters are named " + pn.lexical());
            boolean required = yes(c, "required", false);
            boolean tunnel = yes(c, "tunnel", false);
            Convert as = as(c);
            Inst.Value v = value(c, lower, as, "XTTE0600");
            if (required && (v.select != null || v.body != null)) throw err(c, "XTSE0010", "a required parameter has no default value");
            int slot = lower.bind(pn);
            bound++;
            params.add(new Template.Param(pn, slot, tunnel, required, as, v, at(c)));
            from = i + 1;
        }
        t.params = params.toArray(new Template.Param[0]);
        t.body = body(e, from, lower);
        lower.unbind(bound);
        t.frameSize = lower.frameSize();
        t.result = as(e);
        t.usesLast = sawLast;
        sawLast = savedLast;
        String match = e.attr("match");
        if (match == null) return;
        Lower plower = new Lower(this::function, globalIndex, check);
        Pattern p = pattern(e, match, plower);
        String pr = e.attr("priority");
        Double priority = null;
        if (pr != null) {
            try {
                priority = new BigDecimal(pr.trim()).doubleValue();
            } catch (NumberFormatException x) {
                throw err(e, "XTSE0530", "the priority \"" + pr + "\" is not a number");
            }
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
                    case "#unnamed" -> modes.add(mode(Names.UNNAMED));
                    default -> modes.add(namedMode(e, m));
                }
            }
            if (all && split.length > 1) throw err(e, "XTSE0550", "#all is listed with other modes");
        }
        List<Pattern> alternatives = new ArrayList<>();
        if (priority == null && p instanceof Pattern.Union u) alternatives.addAll(List.of(u.alternatives));
        else alternatives.add(p);
        for (Pattern a : alternatives) {
            double prio = priority != null ? priority : Pattern.priority(a);
            Rule r = new Rule(t, a, prio, d.precedence(), d.order(), plower.frameSize(), Patterns.name(a));
            if (all) allModeRules.add(r);
            for (Mode m : modes) m.rules.add(r);
        }
    }

    private Mode defaultMode(XElem e) {
        return e.defaultMode.equals("#unnamed") ? mode(Names.UNNAMED) : mode(eqName(e.defaultMode));
    }

    private Mode namedMode(XElem e, String lexical) {
        QName n = Names.eqName(lexical, e.namespaces(), at(e), "XTSE0550");
        Mode m = mode(n);
        if (declaredModes && !m.declared) throw err(e, "XTSE3085", "the mode " + n.lexical() + " is not declared");
        return m;
    }

    private Pattern pattern(XElem e, String text, Lower lower) {
        int[] where = e.attrAt.get(QName.of("", "match"));
        int base = positions.add(e.module.spelling, where == null ? e.line : where[0], where == null ? e.column : where[1], text);
        Ast ast = parse(e, text, base);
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
        for (int i = from; i < p.children.size(); i++) {
            check.run();
            Object o = p.children.get(i);
            if (o instanceof XElem.Text t) {
                Inst x = text(p, t, lower, textOnly);
                if (x != null) {
                    parts.add(x);
                    roles.add(0);
                }
                continue;
            }
            XElem c = (XElem) o;
            if (c.isXsl()) {
                switch (c.name.local()) {
                    case "variable" -> {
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
                        checkAttributes(c);
                        parts.add(onEmpty(c, lower));
                        roles.add(c.is("on-empty") ? 1 : 2);
                        continue;
                    }
                    case "sort" -> throw new UnsupportedOperationException("xsl:sort");
                    default -> { }
                }
            }
            parts.add(instruction(c, lower));
            roles.add(0);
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

    private Inst onEmpty(XElem c, Lower lower) {
        String select = c.attr("select");
        boolean content = !c.elements().isEmpty() || hasText(c);
        if (select != null && content) throw err(c, "XTSE3185", "xsl:" + c.name.local() + " has both select and content");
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
                Apply.Call c = new Apply.Call(at, n, withParams(e, lower, "XTSE0010"));
                calls.add(c);
                callSites.put(c, e);
                yield c;
            }
            case "apply-imports" -> new Apply.Next(at, true, withParams(e, lower, "XTSE0010"));
            case "next-match" -> new Apply.Next(at, false, withParams(e, lower, "XTSE0010"));
            case "value-of" -> {
                String select = e.attr("select");
                boolean content = !e.elements().isEmpty() || hasText(e);
                if (select != null && content) throw err(e, "XTSE0870", "xsl:value-of has both select and content");
                dOE(e);
                Code sep = avt(e, "separator", lower);
                if (select != null) yield new Inst.ValueOf(at, expr(e, QName.of("", "select"), select, lower, false), null, sep, e.compat() && sep == null);
                yield new Inst.ValueOf(at, null, body(e, 0, lower), sep, false);
            }
            case "text" -> {
                if (!e.elements().isEmpty()) throw err(e, "XTSE0010", "xsl:text holds only text");
                dOE(e);
                Inst b = body(e, 0, lower);
                yield b instanceof Inst.Empty ? new Inst.Text(at, "") : b;
            }
            case "element" -> {
                Code name = avt(e, "name", lower);
                if (name == null) throw err(e, "XTSE0010", "xsl:element needs a name attribute");
                schemaFree(e);
                String uses = e.attr("use-attribute-sets");
                if (e.attr("inherit-namespaces") != null) yes(e, "inherit-namespaces", true);
                yield new Inst.Element(at, name, avt(e, "namespace", lower), scopeOf(e), uses == null ? null : sets(e, uses),
                        body(e, 0, lower), e.base);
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
                if (e.attr("inherit-namespaces") != null) yes(e, "inherit-namespaces", true);
                yield new Inst.Copy(at, select == null ? null : expr(e, QName.of("", "select"), select, lower, false),
                        yes(e, "copy-namespaces", true), uses == null ? null : sets(e, uses), body(e, 0, lower), e.base);
            }
            case "copy-of" -> {
                schemaFree(e);
                String select = e.attr("select");
                if (select == null) throw err(e, "XTSE0010", "xsl:copy-of needs a select attribute");
                if (!e.elements().isEmpty() || hasText(e)) throw err(e, "XTSE0260", "xsl:copy-of has no content");
                if (e.attr("copy-accumulators") != null) yes(e, "copy-accumulators", false);
                yield new Inst.CopyOf(at, expr(e, QName.of("", "select"), select, lower, false), yes(e, "copy-namespaces", true));
            }
            case "sequence" -> {
                String select = e.attr("select");
                boolean content = !e.elements().isEmpty() || hasText(e);
                if (select != null && content) throw err(e, "XTSE3185", "xsl:sequence has both select and content");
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
                for (XElem c : e.elements()) if (c.is("sort")) throw new UnsupportedOperationException("xsl:sort");
                boolean saved = sawLast;
                sawLast = false;
                Inst b = body(e, 0, lower);
                boolean last = sawLast;
                sawLast = saved || last;
                yield new Inst.ForEach(at, s, b, last);
            }
            case "message" -> {
                String select = e.attr("select");
                yield new Inst.Message(at, select == null ? null : expr(e, QName.of("", "select"), select, lower, false),
                        body(e, 0, lower), avt(e, "terminate", lower), avt(e, "error-code", lower), e.namespaces());
            }
            case "fallback" -> new Inst.Empty(at);
            case "where-populated" -> new Inst.WherePopulated(at, body(e, 0, lower));
            case "assert" -> {
                if (e.attr("test") == null) throw err(e, "XTSE0010", "xsl:assert needs a test attribute");
                yield new Inst.Empty(at);
            }
            case "result-document", "number", "for-each-group", "perform-sort", "analyze-string", "iterate", "try", "merge",
                 "evaluate", "source-document", "fork", "break", "next-iteration", "map", "map-entry" ->
                    throw new UnsupportedOperationException("xsl:" + e.name.local());
            case "import" -> throw err(e, "XTSE0190", "xsl:import is a declaration, not an instruction");
            case "include" -> throw err(e, "XTSE0170", "xsl:include is a declaration, not an instruction");
            default -> {
                if (e.forwards()) yield fallback(e, lower, "XTDE1450", "the instruction xsl:" + e.name.local() + " is not known");
                throw err(e, "XTSE0010", "xsl:" + e.name.local() + " is not an instruction");
            }
        };
    }

    private final Map<Apply.Call, XElem> callSites = new IdentityHashMap<>();

    private static void dOE(XElem e) {
        String d = e.attr("disable-output-escaping");
        if (d != null && !Set.of("yes", "no", "true", "false", "1", "0").contains(d.trim())) {
            throw err(e, "XTSE0020", "disable-output-escaping must be yes or no");
        }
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
            } else if (!c.is("fallback")) {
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
        for (XElem c : e.elements()) {
            if (c.is("sort")) throw new UnsupportedOperationException("xsl:sort");
            if (!c.is("with-param") && !c.is("fallback")) throw err(c, "XTSE0010", "xsl:apply-templates holds only xsl:sort and xsl:with-param");
        }
        String m = trim(e.attr("mode"));
        Mode mode;
        if (m == null || m.equals("#default")) mode = defaultMode(e);
        else if (m.equals("#current")) mode = null;
        else if (m.equals("#unnamed")) mode = mode(Names.UNNAMED);
        else mode = namedMode(e, m);
        return new Apply.Templates(at(e), s, mode, withParams(e, lower, "XTSE0010"));
    }

    private Apply.WithParams withParams(XElem e, Lower lower, String other) {
        List<QName> names = new ArrayList<>();
        List<Code> values = new ArrayList<>();
        List<Boolean> tunnel = new ArrayList<>();
        for (XElem c : e.elements()) {
            if (!c.is("with-param")) {
                if (c.is("sort") || c.is("fallback")) continue;
                throw err(c, other, "xsl:" + e.name.local() + " holds only xsl:with-param");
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
        return new Inst.Literal(at(e), name, prefixes.toArray(new String[0]), uris.toArray(new String[0]),
                names.toArray(new QName[0]), values.toArray(new Code[0]), uses == null ? null : sets(e, uses),
                body(e, 0, lower), e.base);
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
            Template t = sheet.named.get(c.name);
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
        for (AttributeSets.Set s : attributeSets.values()) cycle(s);
        for (Mode m : sheet.modes.values()) {
            if (m != null) {
                m.rules.addAll(allModeRules);
                for (Rule r : m.rules) {
                    m.patternFrame = Math.max(m.patternFrame, r.frameSize);
                    m.usesLast |= r.template.usesLast;
                }
                m.seal();
            }
        }
    }

    private void cycle(AttributeSets.Set s) {
        if (s.expanding) {
            List<Decl> ds = attributeSetDecls.get(s.name);
            throw err(ds.getFirst().e(), "XTSE0720", "the attribute set " + s.name.lexical() + " uses itself");
        }
        s.expanding = true;
        for (AttributeSets.Part p : s.parts) if (p.uses != null) for (AttributeSets.Set u : p.uses.sets) cycle(u);
        s.expanding = false;
    }

    static boolean isNCName(String s) { return XmlChars.isNCName(s); }
}
