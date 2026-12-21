package dev.rail8.xslt.xsl;

import dev.rail8.xslt.Where;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.QName;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An element of a stylesheet module as the compiler reads it: its name, attributes, the namespaces in scope, its children
 * (elements and text), and where it stands in its module. Built once from the module's tree; the static phase may change
 * attributes (shadow attributes) and drop children ({@code use-when}).
 */
final class XElem {

    /** A text child, and where it starts. */
    record Text(String text, int line, int column) { }

    final QName name;
    final LinkedHashMap<QName, String> attrs = new LinkedHashMap<>();
    /** Attribute positions, line and column, by name. */
    final Map<QName, int[]> attrAt = new HashMap<>();
    /** The namespaces in scope: prefix to URI, {@code ""} for the default namespace when there is one. */
    final Map<String, String> ns;
    final List<Object> children = new ArrayList<>();
    XElem parent;
    final Module module;
    final int line;
    final int column;
    /** {@code xml:space="preserve"} in effect. */
    final boolean preserve;
    /** The base URI of the element. */
    final String base;

    // what the element inherits from its ancestors in its module, as the static phase sets it
    /** The version in effect. */
    java.math.BigDecimal version = THREE;
    /** The default namespace for element and type names in its expressions. */
    String xpathNs = "";
    boolean expandText;
    /** The default mode in effect: an EQName, or {@code #unnamed}. */
    String defaultMode = "#unnamed";
    /** The namespaces excluded from literal result elements, and the extension namespaces. */
    java.util.Set<String> excluded = java.util.Set.of();
    java.util.Set<String> extensions = java.util.Set.of();
    /** The default collation of its expressions. */
    dev.rail8.xslt.run.Collation collation = dev.rail8.xslt.run.Collation.CODEPOINT;
    /** The static context of its expressions, made on first use. */
    dev.rail8.xslt.xpath.StaticContext context;

    static final java.math.BigDecimal THREE = new java.math.BigDecimal("3.0");
    static final java.math.BigDecimal TWO = new java.math.BigDecimal("2.0");

    /** Whether its expressions run in XPath 1.0 compatibility mode. */
    boolean compat() { return version.compareTo(TWO) < 0; }

    /** Whether it is processed in forwards-compatible mode. */
    boolean forwards() { return version.compareTo(THREE) > 0; }

    XElem(QName name, Map<String, String> ns, Module module, int line, int column, boolean preserve, String base) {
        this.name = name;
        this.ns = ns;
        this.module = module;
        this.line = line;
        this.column = column;
        this.preserve = preserve;
        this.base = base;
    }

    boolean is(String local) { return Names.XSL.equals(name.uri()) && name.local().equals(local); }

    boolean isXsl() { return Names.XSL.equals(name.uri()); }

    /** An attribute in no namespace, or null. */
    String attr(String local) { return attrs.get(QName.of("", local)); }

    /** An attribute in the XSLT namespace, or null. */
    String xslAttr(String local) { return attrs.get(QName.of(Names.XSL, local)); }

    /** A standard attribute: unprefixed on an XSLT element, in the XSLT namespace on any other. */
    String std(String local) { return isXsl() ? attr(local) : xslAttr(local); }

    boolean has(String local) { return attrs.containsKey(QName.of("", local)); }

    /** The deepest its descendant elements nest below it: 0 with none, 1 with children only. */
    int nesting() {
        int deepest = 0;
        java.util.ArrayDeque<XElem> todo = new java.util.ArrayDeque<>();
        java.util.ArrayDeque<Integer> depths = new java.util.ArrayDeque<>();
        todo.push(this);
        depths.push(0);
        while (!todo.isEmpty()) {
            XElem e = todo.pop();
            int d = depths.pop();
            deepest = Math.max(deepest, d);
            for (Object o : e.children) {
                if (o instanceof XElem c) {
                    todo.push(c);
                    depths.push(d + 1);
                }
            }
        }
        return deepest;
    }

    /** The child elements. */
    List<XElem> elements() {
        List<XElem> out = new ArrayList<>();
        for (Object o : children) if (o instanceof XElem e) out.add(e);
        return out;
    }

    /** The place of this element. */
    Where where() { return new Where(module.spelling, line, column); }

    /** The place of attribute {@code local}, or of the element when the attribute has none. */
    Where where(QName attr) {
        int[] at = attrAt.get(attr);
        return at == null ? where() : new Where(module.spelling, at[0], at[1]);
    }

    /** The element tree of {@code t}, the tree of a module; node 0's child elements under a root of their own. */
    static XElem of(Tree t, Module module) {
        XElem top = null;
        XElem[] stack = new XElem[64];
        int depth = 0;
        int[] ends = new int[64];
        Map<String, String> rootNs = new HashMap<>();
        for (int n = 1; n < t.nodes; n++) {
            while (depth > 0 && ends[depth - 1] <= n) depth--;
            int kind = t.kindOf(n);
            XElem parent = depth == 0 ? null : stack[depth - 1];
            if (kind == Tree.ELEMENT) {
                Map<String, String> ns = parent == null ? rootNs : parent.ns;
                if ((t.kind[n] & Tree.NS) != 0) {
                    ns = new HashMap<>(ns);
                    for (int i = t.firstNamespace(n); i >= 0 && i < t.namespaces && t.nsOwner[i] == n; i++) {
                        String p = t.prefixString(t.nsPrefix[i]);
                        int u = t.nsUri[i];
                        if (u == 0) ns.remove(p);
                        else ns.put(p, t.docNames.uri(u));
                    }
                }
                int w = t.name[n];
                QName name = new QName(t.uri(w), t.local(w), t.prefixOf(n));
                boolean preserve = parent != null && parent.preserve;
                String base = parent == null ? module.spelling : parent.base;
                for (int a = t.data[n]; a >= 0 && a < t.attributes && t.attrOwner[a] == n; a++) {
                    int aw = t.attrName[a];
                    if (Names.XML_NS.equals(t.uri(aw))) {
                        String v = t.value(Tree.ATTRIBUTE | a);
                        if (t.local(aw).equals("space")) preserve = v.trim().equals("preserve") || (!v.trim().equals("default") && preserve);
                        if (t.local(aw).equals("base")) base = Uris.resolve(v, base);
                    }
                }
                XElem e = new XElem(name, ns, module, t.line(n), t.column(n), preserve, base);
                for (int a = t.data[n]; a >= 0 && a < t.attributes && t.attrOwner[a] == n; a++) {
                    int aw = t.attrName[a];
                    QName an = new QName(t.uri(aw), t.local(aw), t.prefixOf(Tree.ATTRIBUTE | a));
                    e.attrs.put(an, t.value(Tree.ATTRIBUTE | a));
                    e.attrAt.put(an, new int[] {t.line(Tree.ATTRIBUTE | a), t.column(Tree.ATTRIBUTE | a)});
                }
                e.parent = parent;
                if (parent == null) top = e;
                else {
                    // whitespace before these goes whatever xml:space says
                    if (e.isXsl() && BEFORE.contains(e.name.local()) && !parent.children.isEmpty()
                            && parent.children.getLast() instanceof Text before && Emit.whitespace(before.text())) {
                        parent.children.removeLast();
                    }
                    parent.children.add(e);
                }
                if (depth == stack.length) {
                    stack = java.util.Arrays.copyOf(stack, depth * 2);
                    ends = java.util.Arrays.copyOf(ends, depth * 2);
                }
                stack[depth] = e;
                ends[depth++] = t.end[n];
            } else if (kind == Tree.TEXT && parent != null && strips(parent) && Emit.whitespace(t.value(n))) {
                // whitespace these elements never keep, whatever xml:space says
                continue;
            } else if (kind == Tree.TEXT && parent != null) {
                // Comments and processing instructions are dropped, so the text around one is one text node.
                if (!parent.children.isEmpty() && parent.children.getLast() instanceof Text before) {
                    parent.children.set(parent.children.size() - 1, new Text(before.text() + t.value(n), before.line(), before.column()));
                } else {
                    parent.children.add(new Text(t.value(n), t.line(n), t.column(n)));
                }
            }
        }
        return top;
    }

    /** The XSLT elements whose whitespace text children are stripped whatever {@code xml:space} says. */
    private static final java.util.Set<String> STRIPPED = java.util.Set.of("accumulator", "analyze-string", "apply-imports",
            "apply-templates", "attribute-set", "call-template", "character-map", "choose", "evaluate", "fork", "merge",
            "merge-source", "mode", "next-iteration", "next-match", "override", "package", "stylesheet", "transform", "use-package");
    /** The XSLT elements before which whitespace text is stripped whatever {@code xml:space} says. */
    private static final java.util.Set<String> BEFORE = java.util.Set.of("param", "sort", "context-item", "on-completion");

    /** Whether whitespace text in {@code parent} is stripped: a child of one of the elements, or just after an xsl:catch. */
    private static boolean strips(XElem parent) {
        if (parent.isXsl() && STRIPPED.contains(parent.name.local())) return true;
        return !parent.children.isEmpty() && parent.children.getLast() instanceof XElem c && c.isXsl() && c.name.local().equals("catch");
    }

    /** A copy of this element and its descendants, with {@code parent} as the copy's parent. */
    XElem copy(XElem parent) {
        XElem c = new XElem(name, ns, module, line, column, preserve, base);
        c.attrs.putAll(attrs);
        c.attrAt.putAll(attrAt);
        c.parent = parent;
        c.version = version;
        c.xpathNs = xpathNs;
        c.collation = collation;
        c.expandText = expandText;
        c.defaultMode = defaultMode;
        c.excluded = excluded;
        c.extensions = extensions;
        for (Object o : children) c.children.add(o instanceof XElem e ? e.copy(c) : o);
        return c;
    }

    /** The in-scope namespaces with the XML namespace's prefix bound. */
    Map<String, String> namespaces() {
        Map<String, String> m = new LinkedHashMap<>(ns);
        m.put("xml", Names.XML_NS);
        return m;
    }

    @Override public String toString() { return "<" + name.lexical() + "> at " + module.spelling + ":" + line; }
}
