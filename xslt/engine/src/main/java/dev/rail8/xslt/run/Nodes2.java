package dev.rail8.xslt.run;

import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.Namespaces;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.QNameValue;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XmlChars;
import dev.rail8.xslt.xpath.Axis;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static dev.rail8.xslt.run.Builtin.FOCUS;
import static dev.rail8.xslt.run.Builtin.PURE;
import static dev.rail8.xslt.run.Functions.nodeArg;
import static dev.rail8.xslt.run.Functions.str;

/** The functions on nodes and on QNames. */
final class Nodes2 {

    private Nodes2() { }

    private static final Match ANY_NAMESPACE = Match.of(ItemType.AnyNode.INSTANCE, Axis.NAMESPACE, null);

    private interface NodeFn { Sequence apply(NodeItem n, Ctx c, int at); }

    /** Registers {@code name()} on the context node and {@code name(node()?)}. */
    private static void both(Library l, String name, String result, NodeFn f) {
        l.add("fn:" + name + "() as " + result, FOCUS, (c, a, at) -> f.apply(Functions.focusNode(c, at), c, at));
        l.add("fn:" + name + "(node()?) as " + result, PURE, (c, a, at) -> {
            NodeItem n = (NodeItem) a[0].first();
            return n == null ? empty(result) : f.apply(n, c, at);
        });
    }

    private static Sequence empty(String result) {
        return result.endsWith("?") || result.endsWith("*") ? Items.EMPTY : StringValue.EMPTY;
    }

    static void register(Library l) {
        both(l, "name", "xs:string", (n, c, at) -> {
            if (n.kind() == NodeItem.NAMESPACE) return StringValue.of(n.namespacePrefix());
            QName q = n.name();
            return q == null ? StringValue.EMPTY : StringValue.of(q.lexical());
        });
        both(l, "local-name", "xs:string", (n, c, at) -> StringValue.of(n.localName()));
        both(l, "namespace-uri", "xs:anyURI", (n, c, at) -> {
            QName q = n.kind() == NodeItem.ELEMENT || n.kind() == NodeItem.ATTRIBUTE ? n.name() : null;
            return StringValue.uri(q == null ? "" : q.uri());
        });
        both(l, "root", "node()?", (n, c, at) -> n.root());
        both(l, "has-children", "xs:boolean", (n, c, at) -> {
            int k = n.kind();
            if (k != NodeItem.DOCUMENT && k != NodeItem.ELEMENT) return BooleanValue.FALSE;
            Tree t = n.tree();
            int i = n.index();
            return BooleanValue.of(t.end[i] > i + 1);
        });
        both(l, "generate-id", "xs:string", (n, c, at) -> StringValue.of(id(n)));
        both(l, "path", "xs:string?", Nodes2::path);
        l.add("fn:lang(xs:string?) as xs:boolean", FOCUS, (c, a, at) -> lang(str(a[0]), Functions.focusNode(c, at), c));
        l.add("fn:lang(xs:string?, node()) as xs:boolean", PURE, (c, a, at) -> lang(str(a[0]), (NodeItem) a[1].first(), c));
        l.add("fn:innermost(node()*) as node()*", PURE, (c, a, at) -> most(a[0], c, true));
        l.add("fn:outermost(node()*) as node()*", PURE, (c, a, at) -> most(a[0], c, false));
        l.add("fn:id(xs:string*) as element()*", FOCUS, null);
        l.add("fn:id(xs:string*, node()) as element()*", PURE, null);
        l.add("fn:element-with-id(xs:string*) as element()*", FOCUS, null);
        l.add("fn:element-with-id(xs:string*, node()) as element()*", PURE, null);
        l.add("fn:idref(xs:string*) as node()*", FOCUS, null);
        l.add("fn:idref(xs:string*, node()) as node()*", PURE, null);

        l.add("fn:QName(xs:string?, xs:string) as xs:QName", PURE, (c, a, at) -> {
            String uri = str(a[0]);
            String lexical = str(a[1]);
            if (!XmlChars.isQName(lexical)) throw Errors.dynamic("FOCA0002", "\"" + lexical + "\" is not a lexical QName", at);
            int colon = lexical.indexOf(':');
            if (colon > 0 && uri.isEmpty()) throw Errors.dynamic("FOCA0002", "a prefixed QName needs a namespace URI", at);
            return QNameValue.of(new QName(uri, lexical.substring(colon + 1), colon > 0 ? lexical.substring(0, colon) : ""));
        });
        l.add("fn:resolve-QName(xs:string?, element()) as xs:QName?", PURE, (c, a, at) -> {
            if (a[0].isEmpty()) return Items.EMPTY;
            String lexical = str(a[0]);
            if (!XmlChars.isQName(lexical)) throw Errors.dynamic("FOCA0002", "\"" + lexical + "\" is not a lexical QName", at);
            int colon = lexical.indexOf(':');
            String prefix = colon > 0 ? lexical.substring(0, colon) : "";
            String uri = uriOf(prefix, (NodeItem) a[1].first(), c);
            if (uri == null && !prefix.isEmpty()) throw Errors.dynamic("FONS0004", "the prefix " + prefix + " is not bound", at);
            return QNameValue.of(new QName(uri == null ? "" : uri, lexical.substring(colon + 1), prefix));
        });
        l.add("fn:prefix-from-QName(xs:QName?) as xs:NCName?", PURE, (c, a, at) -> {
            if (a[0].isEmpty()) return Items.EMPTY;
            String p = ((QNameValue) a[0].first()).name().prefix();
            return p.isEmpty() ? Items.EMPTY : Casts.cast(StringValue.of(p), BuiltInType.NCNAME, null, at);
        });
        l.add("fn:local-name-from-QName(xs:QName?) as xs:NCName?", PURE, (c, a, at) -> a[0].isEmpty() ? Items.EMPTY
                : Casts.cast(StringValue.of(((QNameValue) a[0].first()).name().local()), BuiltInType.NCNAME, null, at));
        l.add("fn:namespace-uri-from-QName(xs:QName?) as xs:anyURI?", PURE,
                (c, a, at) -> a[0].isEmpty() ? Items.EMPTY : StringValue.uri(((QNameValue) a[0].first()).name().uri()));
        l.add("fn:namespace-uri-for-prefix(xs:string?, element()) as xs:anyURI?", PURE, (c, a, at) -> {
            String uri = uriOf(str(a[0]), (NodeItem) a[1].first(), c);
            return uri == null ? Items.EMPTY : StringValue.uri(uri);
        });
        l.add("fn:in-scope-prefixes(element()) as xs:string*", PURE, (c, a, at) -> {
            List<Item> out = new ArrayList<>();
            SequenceIterator it = Nav.axis(Axis.NAMESPACE, (NodeItem) a[0].first(), ANY_NAMESPACE, c.run);
            for (Item x; (x = it.next()) != null; ) out.add(StringValue.of(((NodeItem) x).namespacePrefix()));
            return Functions.ofList(out, c);
        });
    }

    /** The URI {@code prefix} is bound to on element {@code e}, or null. */
    private static String uriOf(String prefix, NodeItem e, Ctx c) {
        SequenceIterator it = Nav.axis(Axis.NAMESPACE, e, ANY_NAMESPACE, c.run);
        for (Item x; (x = it.next()) != null; ) {
            NodeItem n = (NodeItem) x;
            if (n.namespacePrefix().equals(prefix)) return n.namespaceBinding();
        }
        return null;
    }

    /** An id of the node, unique among the nodes of the run's trees: the tree's id, its index, and the attribute's or namespace's. */
    static String id(NodeItem n) {
        StringBuilder b = new StringBuilder("d").append(n.tree().id).append('n').append(n.index());
        int h = n.handle();
        if ((h & Tree.NAMESPACE) != 0) b.append('s').append(h & 0x3FFFFFFF).append('o').append(n.parent().index());
        else if ((h & Tree.ATTRIBUTE) != 0) b.append('a').append(h & 0x3FFFFFFF);
        return b.toString();
    }

    private static Sequence lang(String lang, NodeItem n, Ctx c) {
        String want = lang.toLowerCase(Locale.ROOT);
        for (NodeItem e = n; e != null; e = e.parent()) {
            c.run.tick();
            if (e.kind() != NodeItem.ELEMENT) continue;
            Tree t = e.tree();
            int first = t.data[e.index()];
            if (first < 0) continue;
            for (int a = first; a < t.attributes && t.attrOwner[a] == e.index(); a++) {
                NodeItem attr = NodeItem.of(t, Tree.ATTRIBUTE | a);
                QName q = attr.name();
                if (q.local().equals("lang") && q.uri().equals(Namespaces.XML)) {
                    String v = attr.stringValue().toLowerCase(Locale.ROOT);
                    return BooleanValue.of(v.equals(want) || v.startsWith(want + "-"));
                }
            }
        }
        return BooleanValue.FALSE;
    }

    private static Sequence most(Sequence s, Ctx c, boolean inner) {
        Sequence sorted = Nodes.sorted(s.iterate(), c, -1);
        int n = (int) sorted.count();
        Item[] items = new Item[n];
        SequenceIterator it = sorted.iterate();
        for (int i = 0; i < n; i++) items[i] = it.next();
        List<Item> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            c.run.tick();
            NodeItem x = (NodeItem) items[i];
            if (inner) {
                boolean hasDescendant = i + 1 < n && contains(x, (NodeItem) items[i + 1]);
                if (!hasDescendant) out.add(x);
            } else if (out.isEmpty() || !contains((NodeItem) out.getLast(), x)) {
                out.add(x);
            }
        }
        return Functions.ofList(out, c);
    }

    /** Whether {@code d} is a proper descendant of {@code a}, attributes and namespaces of a's descendants included. */
    private static boolean contains(NodeItem a, NodeItem d) {
        if (a.tree() != d.tree() || a.equals(d)) return false;
        int k = a.kind();
        if (k != NodeItem.DOCUMENT && k != NodeItem.ELEMENT) return false;
        int i = a.index();
        NodeItem base = d.kind() == NodeItem.ATTRIBUTE || d.kind() == NodeItem.NAMESPACE ? d.parent() : d;
        int j = base.index();
        return j == i ? base != d : j > i && j < a.tree().end[i];
    }

    private static Sequence path(NodeItem n, Ctx c, int at) {
        List<String> steps = new ArrayList<>();
        NodeItem x = n;
        while (true) {
            c.run.tick();
            NodeItem p = x.parent();
            int k = x.kind();
            if (p == null) {
                if (k == NodeItem.DOCUMENT) return StringValue.of(steps.isEmpty() ? "/" : "/" + String.join("/", steps.reversed()));
                String root = "Q{" + Namespaces.FN + "}root()";
                return StringValue.of(steps.isEmpty() ? root : root + "/" + String.join("/", steps.reversed()));
            }
            steps.add(switch (k) {
                case NodeItem.ELEMENT -> "Q{" + x.name().uri() + "}" + x.name().local() + "[" + position(x, c) + "]";
                case NodeItem.ATTRIBUTE -> x.name().uri().isEmpty() ? "@" + x.name().local() : "@Q{" + x.name().uri() + "}" + x.name().local();
                case NodeItem.TEXT -> "text()[" + position(x, c) + "]";
                case NodeItem.COMMENT -> "comment()[" + position(x, c) + "]";
                case NodeItem.PI -> "processing-instruction(" + x.localName() + ")[" + position(x, c) + "]";
                default -> x.namespacePrefix().isEmpty() ? "namespace::*[Q{" + Namespaces.FN + "}local-name()=\"\"]"
                        : "namespace::" + x.namespacePrefix();
            });
            x = p;
        }
    }

    /** The position of a child among its parent's children of its kind and, for elements and PIs, its name. */
    private static long position(NodeItem x, Ctx c) {
        Tree t = x.tree();
        int i = x.index();
        int p = t.parent[i];
        long n = 0;
        for (int s = p + 1; s <= i; s = t.end[s]) {
            c.run.tick();
            if (t.kindOf(s) != t.kindOf(i)) continue;
            if ((t.kindOf(i) == Tree.ELEMENT || t.kindOf(i) == Tree.PI)
                    && !(t.uri(t.name[s]).equals(t.uri(t.name[i])) && t.local(t.name[s]).equals(t.local(t.name[i])))) continue;
            n++;
        }
        return n;
    }
}
