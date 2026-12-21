package dev.rail8.xslt.xsl;

import dev.rail8.xslt.ir.Callable;
import dev.rail8.xslt.run.Builtin;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.run.Library;
import dev.rail8.xslt.run.Values;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.QNameValue;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.SequenceType;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * The functions XSLT adds to XPath's: {@code current}, {@code system-property}, the {@code *-available} functions,
 * {@code copy-of}, {@code snapshot} and the rest. Those that read the static context of the expression they are called
 * in are made for each call.
 */
final class XFunctions {

    private XFunctions() { }

    /** What a call reads of where it is: the namespaces in scope, whether it is in a static expression, the functions. */
    record Scope(Map<String, String> namespaces, boolean isStatic, BiPredicate<QName, Integer> userFunction, String baseUri, Keys keys) { }

    private static final String FN = Names.FN;

    /** The XSLT instructions; with the declarations and the other elements, what {@code element-available} knows. */
    static final Set<String> INSTRUCTIONS = Set.of("analyze-string", "apply-imports", "apply-templates", "assert",
            "attribute", "break", "call-template", "choose", "comment", "copy", "copy-of", "document", "element",
            "evaluate", "fallback", "for-each", "for-each-group", "fork", "if", "iterate", "map", "map-entry", "merge",
            "message", "namespace", "next-iteration", "next-match", "number", "on-empty", "on-non-empty",
            "perform-sort", "processing-instruction", "result-document", "sequence", "source-document", "text", "try",
            "value-of", "variable", "where-populated");

    /** The XSLT declarations and the elements a stylesheet module or package starts with. */
    static final Set<String> DECLARATIONS = Set.of("accumulator", "attribute-set", "character-map", "decimal-format",
            "function", "global-context-item", "import", "import-schema", "include", "key", "mode", "namespace-alias",
            "output", "param", "preserve-space", "strip-space", "template", "use-package", "variable", "expose",
            "accept", "override", "package", "stylesheet", "transform");

    /** The XSLT elements that are neither instructions nor declarations. */
    static final Set<String> OTHER_ELEMENTS = Set.of("accumulator-rule", "catch", "context-item", "matching-substring",
            "merge-action", "merge-key", "merge-source", "non-matching-substring", "on-completion", "otherwise",
            "output-character", "sort", "when", "with-param");

    private static final Map<String, String> PROPERTIES = Map.ofEntries(
            Map.entry("version", "3.0"),
            Map.entry("vendor", "Rail8"),
            Map.entry("vendor-url", "https://github.com/subapavel/rail8"),
            Map.entry("product-name", "Rail8"),
            Map.entry("product-version", "1"),
            Map.entry("is-schema-aware", "yes"),
            Map.entry("supports-serialization", "yes"),
            Map.entry("supports-backwards-compatibility", "yes"),
            Map.entry("supports-namespace-axis", "yes"),
            Map.entry("supports-streaming", "yes"),
            Map.entry("supports-dynamic-evaluation", "yes"),
            Map.entry("supports-higher-order-functions", "yes"),
            Map.entry("xpath-version", "3.1"),
            Map.entry("xsd-version", "1.1"));

    /** The XSLT function {@code name} of {@code arity} for a call in {@code scope}, or null when there is none. */
    static Callable lookup(QName name, int arity, Scope scope) {
        if (!FN.equals(name.uri())) return null;
        return switch (name.local() + "#" + arity) {
            case "current#0" -> scope.isStatic ? fail(name, arity, "XPDY0002", "current() in a static expression")
                    : define(name, List.of(), "item()", Builtin.FOCUS, (c, a, at) -> {
                        if (c.current == null) throw XdmError.at("XTDE1360", "there is no current item", at);
                        return c.current;
                    });
            case "static-base-uri#0", "resolve-uri#1" -> scope.baseUri == null ? null
                    : Library.INSTANCE.withBase(name, arity, scope.baseUri);
            case "system-property#1" -> define(name, List.of("xs:string"), "xs:string", Builtin.CONTEXT,
                    (c, a, at) -> StringValue.of(systemProperty(str(a[0]), scope, at)));
            case "available-system-properties#0" -> define(name, List.of(), "xs:QName*", Builtin.CONTEXT, (c, a, at) -> {
                List<Item> out = new ArrayList<>();
                for (String p : PROPERTIES.keySet()) out.add(QNameValue.of(new QName(Names.XSL, p, "xsl")));
                return Items.of(out);
            });
            case "function-available#1", "function-available#2" -> define(name,
                    arity == 1 ? List.of("xs:string") : List.of("xs:string", "xs:integer"), "xs:boolean", Builtin.CONTEXT,
                    (c, a, at) -> BooleanValue.of(functionAvailable(str(a[0]), arity == 2 ? intOf(a[1], at) : -1, scope, at)));
            case "element-available#1" -> define(name, List.of("xs:string"), "xs:boolean", Builtin.CONTEXT,
                    (c, a, at) -> BooleanValue.of(elementAvailable(str(a[0]), scope, at)));
            case "type-available#1" -> define(name, List.of("xs:string"), "xs:boolean", Builtin.CONTEXT,
                    (c, a, at) -> BooleanValue.of(typeAvailable(str(a[0]), scope, at)));
            case "copy-of#0", "copy-of#1" -> scope.isStatic ? null : define(name, arity == 0 ? List.of() : List.of("item()*"), "item()*",
                    arity == 0 ? Builtin.FOCUS : 0, (c, a, at) -> copies(arity == 0 ? Items.of(item(c, at)) : a[0], c, false, at));
            case "snapshot#0", "snapshot#1" -> scope.isStatic ? null : define(name, arity == 0 ? List.of() : List.of("item()*"), "item()*",
                    arity == 0 ? Builtin.FOCUS : 0, (c, a, at) -> copies(arity == 0 ? Items.of(item(c, at)) : a[0], c, true, at));
            case "current-output-uri#0" -> scope.isStatic ? null : define(name, List.of(), "xs:anyURI?", Builtin.FOCUS,
                    (c, a, at) -> (XCtx.of(c).state & XCtx.NO_OUTPUT_URI) != 0 ? Items.EMPTY
                            : dev.rail8.xslt.xdm.StringValue.of("out:/result"));
            case "stream-available#1" -> define(name, List.of("xs:string?"), "xs:boolean", Builtin.CONTEXT,
                    (c, a, at) -> BooleanValue.FALSE);
            case "unparsed-entity-uri#1", "unparsed-entity-uri#2", "unparsed-entity-public-id#1", "unparsed-entity-public-id#2" ->
                    scope.isStatic ? null : define(name, arity == 1 ? List.of("xs:string") : List.of("xs:string", "node()"),
                            "xs:" + (name.local().endsWith("uri") ? "anyURI" : "string"), arity == 1 ? Builtin.FOCUS : 0,
                            (c, a, at) -> unparsed(str(a[0]), arity == 1 ? item(c, at) : a[1].first(), name.local().endsWith("uri"), at));
            case "current-group#0" -> scope.isStatic ? null : define(name, List.of(), "item()*", Builtin.CONTEXT, (c, a, at) -> {
                XCtx.Group g = c.xsl instanceof XCtx x ? x.group : null;
                if (g == null) throw XdmError.at("XTDE1061", "there is no current group", at);
                return g.items();
            });
            case "current-grouping-key#0" -> scope.isStatic ? null : define(name, List.of(), "xs:anyAtomicType*", Builtin.CONTEXT, (c, a, at) -> {
                XCtx.Group g = c.xsl instanceof XCtx x ? x.group : null;
                if (g == null || g.key() == null) throw XdmError.at("XTDE1071", "there is no current grouping key", at);
                return g.key();
            });
            case "key#2", "key#3" -> scope.isStatic ? null : define(name,
                    arity == 2 ? List.of("xs:string", "xs:anyAtomicType*") : List.of("xs:string", "xs:anyAtomicType*", "node()"),
                    "node()*", arity == 2 ? Builtin.FOCUS : 0, (c, a, at) -> scope.keys.lookup(c, str(a[0]), a[1],
                            arity == 3 ? (NodeItem) a[2].first() : null, scope.namespaces, at));
            case "document#1", "document#2", "regex-group#1",
                 "accumulator-before#1", "accumulator-after#1", "current-merge-group#0", "current-merge-group#1",
                 "current-merge-key#0" -> scope.isStatic ? null : Builtin.define(name, anyParams(arity), Library.type("item()*"), Builtin.CONTEXT, null);
            default -> null;
        };
    }

    /** Whether {@code name} is an XSLT function of some arity. */
    static boolean known(QName name) {
        if (!FN.equals(name.uri())) return false;
        return switch (name.local()) {
            case "current", "system-property", "available-system-properties", "function-available", "element-available",
                 "type-available", "copy-of", "snapshot", "current-output-uri", "stream-available", "unparsed-entity-uri",
                 "unparsed-entity-public-id", "document", "key", "current-group", "current-grouping-key", "regex-group",
                 "accumulator-before", "accumulator-after", "current-merge-group", "current-merge-key" -> true;
            default -> false;
        };
    }

    private static List<SequenceType> anyParams(int n) {
        List<SequenceType> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(SequenceType.ANY);
        return out;
    }

    private static Builtin define(QName name, List<String> params, String result, int flags, Builtin.Impl impl) {
        List<SequenceType> ps = new ArrayList<>();
        for (String p : params) ps.add(Library.type(p));
        return Builtin.define(name, ps, Library.type(result), flags, impl);
    }

    static Builtin fail(QName name, int arity, String code, String message) {
        return Builtin.define(name, anyParams(arity), SequenceType.ANY, Builtin.CONTEXT, (c, a, at) -> {
            throw XdmError.at(code, message, at);
        });
    }

    private static String str(Sequence s) {
        Item i = s.first();
        return i == null ? "" : Values.string(i, -1);
    }

    private static int intOf(Sequence s, int at) {
        Item i = s.first();
        return i == null ? -1 : Integer.parseInt(Values.string(i, at));
    }

    private static Item item(Ctx c, int at) {
        if (c.item == null) throw XdmError.at("XPDY0002", "the context item is absent", at);
        return c.item;
    }

    private static QName name(String lexical, Scope scope, int at, String code) {
        return Names.eqName(lexical, scope.namespaces, at, code);
    }

    static String systemProperty(String lexical, Scope scope, int at) {
        QName n = name(lexical, scope, at, "XTDE1390");
        if (!Names.XSL.equals(n.uri())) return "";
        String v = PROPERTIES.get(n.local());
        return v == null ? "" : v;
    }

    static boolean functionAvailable(String lexical, int arity, Scope scope, int at) {
        String s = lexical.strip();
        QName n;
        if (s.startsWith("Q{") || s.indexOf(':') >= 0) n = name(s, scope, at, "XTDE1400");
        else {
            if (!dev.rail8.xslt.xdm.XmlChars.isNCName(s)) throw XdmError.at("XTDE1400", "\"" + lexical + "\" is not a QName", at);
            n = QName.of(FN, s);
        }
        if (arity >= 0) {
            if (Library.INSTANCE.lookup(n, arity) != null) return true;
            if (lookup(n, arity, scope) != null) return !scope.isStatic || !n.local().equals("current");
            if (Names.XS.equals(n.uri()) && arity == 1) return BuiltInType.named(n) != null && BuiltInType.named(n).isCastTarget();
            return !scope.isStatic && scope.userFunction.test(n, arity);
        }
        if (Library.INSTANCE.known(n)) return true;
        if (known(n)) {
            if (!scope.isStatic) return true;
            if (n.local().equals("current")) return false;
            for (int a = 0; a <= 3; a++) if (lookup(n, a, scope) != null) return true;
            return false;
        }
        if (Names.XS.equals(n.uri())) return BuiltInType.named(n) != null && BuiltInType.named(n).isCastTarget();
        if (!scope.isStatic) for (int a = 0; a <= 64; a++) if (scope.userFunction.test(n, a)) return true;
        return false;
    }

    static boolean elementAvailable(String lexical, Scope scope, int at) {
        String s = lexical.strip();
        if (!s.startsWith("Q{") && s.indexOf(':') < 0 && !dev.rail8.xslt.xdm.XmlChars.isNCName(s)) {
            throw XdmError.at("XTDE1440", "\"" + lexical + "\" is not an element name", at);
        }
        QName n = s.startsWith("Q{") || s.indexOf(':') >= 0 ? name(s, scope, at, "XTDE1440")
                : QName.of(scope.namespaces.getOrDefault("", ""), s);
        if (!Names.XSL.equals(n.uri())) return false;
        return INSTRUCTIONS.contains(n.local()) || DECLARATIONS.contains(n.local()) || OTHER_ELEMENTS.contains(n.local());
    }

    static boolean typeAvailable(String lexical, Scope scope, int at) {
        String s = lexical.strip();
        QName n = s.startsWith("Q{") || s.indexOf(':') >= 0 ? name(s, scope, at, "XTDE1428") : QName.of(scope.namespaces.getOrDefault("", ""), s);
        if (!Names.XS.equals(n.uri())) return false;
        return BuiltInType.named(n) != null;
    }

    /** Deep copies of the items of {@code s}: a node's copy is a new tree; {@code snapshot} keeps its ancestors. */
    private static Sequence copies(Sequence s, Ctx c, boolean snapshot, int at) {
        List<Item> out = new ArrayList<>();
        for (SequenceIterator it = s.iterate(); ; ) {
            Item i = it.next();
            if (i == null) break;
            out.add(i instanceof NodeItem n ? copy(n, c, snapshot, at) : i);
        }
        return Items.of(out);
    }

    static NodeItem copy(NodeItem n, Ctx c, boolean snapshot, int at) {
        Tree t = n.tree();
        int kind = n.kind();
        if (snapshot && n.index() >= 0 && n.parent() != null) {
            NodeItem root = n.root();
            boolean doc = root.kind() == NodeItem.DOCUMENT;
            Emit.Content w = new Emit.Content(c, doc);
            if (doc) {
                for (int k = 1; k < t.nodes; k = t.end[k]) w.item(NodeItem.of(t, k), at);
            } else w.item(root, at);
            Tree copy = w.finish(t.baseUri);
            return NodeItem.of(copy, n.handle());
        }
        switch (kind) {
            case NodeItem.DOCUMENT -> {
                Emit.Content w = new Emit.Content(c, true);
                for (int k = 1; k < t.nodes; k = t.end[k]) w.item(NodeItem.of(t, k), at);
                return NodeItem.of(w.finish(t.baseUri), 0);
            }
            case NodeItem.ATTRIBUTE -> {
                return Lone.attribute(c, n.name(), n.stringValue());
            }
            case NodeItem.NAMESPACE -> {
                return Lone.namespace(c, n.namespacePrefix(), n.namespaceBinding());
            }
            case NodeItem.TEXT -> {
                return Lone.text(c, n.stringValue());
            }
            default -> {
                Emit.Content w = new Emit.Content(c, false);
                w.item(n, at);
                return NodeItem.of(w.finish(t.baseUri), 0);
            }
        }
    }

    private static Sequence unparsed(String name, Item node, boolean uri, int at) {
        if (!(node instanceof NodeItem n)) throw XdmError.at("XPTY0004", "the second argument is not a node", at);
        NodeItem root = n.root();
        if (root.kind() != NodeItem.DOCUMENT) throw XdmError.at(uri ? "XTDE1370" : "XTDE1380", "the node is not in a document", at);
        Tree t = root.tree();
        if (t.unparsedName != null) {
            for (int i = 0; i < t.unparsedName.length; i++) {
                if (!t.unparsedName[i].equals(name)) continue;
                if (uri) {
                    String base = t.baseUri;
                    String sys = t.unparsedSystem[i];
                    return dev.rail8.xslt.xdm.StringValue.of(Uris.resolve(sys, base));
                }
                return StringValue.of(t.unparsedPublic[i] == null ? "" : t.unparsedPublic[i]);
            }
        }
        return StringValue.of("");
    }

    /** Whether an atomic value is the string "yes", as an XSLT boolean attribute spells true. */
    static boolean yes(AtomicValue v) { return Values.string(v, -1).strip().equals("yes"); }
}
