package dev.rail8.xslt.run;

import dev.rail8.xslt.ser.Params;
import dev.rail8.xslt.ser.Serializer;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.MapItem;
import dev.rail8.xslt.xdm.Namespaces;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.QNameValue;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * {@code fn:serialize}: its parameters, given as a map or as an {@code output:serialization-parameters} element, and
 * the serialization to a string.
 */
public final class Serialize {

    /** The namespace of the serialization parameters. */
    static final String OUTPUT = "http://www.w3.org/2010/xslt-xquery-serialization";

    private static final Set<String> BOOLEANS = Set.of("allow-duplicate-names", "byte-order-mark", "escape-uri-attributes",
            "include-content-type", "indent", "omit-xml-declaration", "undeclare-prefixes");
    private static final Set<String> NAME_LISTS = Set.of("cdata-section-elements", "suppress-indentation");
    private static final Set<String> STRINGS = Set.of("doctype-public", "doctype-system", "encoding", "item-separator",
            "media-type", "normalization-form", "version");
    private static final Set<String> METHODS = Set.of("xml", "xhtml", "html", "text", "json", "adaptive");
    private static final Set<String> NAMES_ALL = Set.of("allow-duplicate-names", "byte-order-mark", "cdata-section-elements",
            "doctype-public", "doctype-system", "encoding", "escape-uri-attributes", "html-version", "include-content-type",
            "indent", "item-separator", "json-node-output-method", "media-type", "method", "normalization-form",
            "omit-xml-declaration", "standalone", "suppress-indentation", "undeclare-prefixes", "use-character-maps",
            "version");

    private Serialize() { }

    static void register(Library l) {
        l.add("fn:serialize(item()*) as xs:string", 0, (c, a, at) -> serialize(c, a[0], Params.DEFAULTS, at));
        l.add("fn:serialize(item()*, item()?) as xs:string", 0,
                (c, a, at) -> serialize(c, a[0], params(a[1], at), at));
    }

    private static Sequence serialize(Ctx c, Sequence value, Params p, int at) {
        try {
            return StringValue.of(Serializer.string(value, p, c.run));
        } catch (XdmError e) {
            throw Errors.placed(e, at);
        }
    }

    /** The parameters an argument of {@code fn:serialize} gives: empty, a map or a parameters element. */
    static Params params(Sequence arg, int at) {
        Item i = arg.iterate().next();
        try {
            if (i == null) return Params.DEFAULTS;
            if (i instanceof MapItem m) return fromMap(m, at);
            if (i instanceof NodeItem n && n.kind() == NodeItem.ELEMENT
                    && OUTPUT.equals(n.namespaceUri()) && n.localName().equals("serialization-parameters")) {
                return fromElement(n, Params.DEFAULTS);
            }
        } catch (XdmError e) {
            throw Errors.placed(e, at);
        }
        throw Errors.type("XPTY0004", "the parameters of fn:serialize are a map or an output:serialization-parameters element", at);
    }

    // ----- the map form

    private static Params fromMap(MapItem m, int at) {
        Params.Builder b = new Params.Builder(Params.DEFAULTS);
        for (String name : NAMES_ALL) {
            Sequence v = m.get(StringValue.of(name));
            if (v == null) continue;
            if (name.equals("use-character-maps")) {
                Item i = one(v, name, at);
                if (i == null) continue;
                if (!(i instanceof MapItem cm)) throw wrong(name, at);
                b.set(name, characterMap(cm, at));
                continue;
            }
            if (NAME_LISTS.contains(name)) {
                Set<QName> names = new LinkedHashSet<>();
                for (SequenceIterator it = Values.atomize(v.iterate(), at); ; ) {
                    Item x = it.next();
                    if (x == null) break;
                    if (!(x instanceof QNameValue q)) throw wrong(name, at);
                    names.add(q.name());
                }
                b.set(name, names);
                continue;
            }
            AtomicValue a = atomic(v, name, at);
            if (a == null) continue;
            if (BOOLEANS.contains(name)) {
                b.set(name, bool(a, name, at));
            } else if (name.equals("standalone")) {
                b.set(name, bool(a, name, at) ? "yes" : "no");
            } else if (STRINGS.contains(name)) {
                b.set(name, string(a, name, at));
            } else if (name.equals("html-version")) {
                BuiltInType t = a.type();
                if (!t.derivesFrom(BuiltInType.DECIMAL) && t != BuiltInType.UNTYPED_ATOMIC) throw wrong(name, at);
                b.set(name, a.stringValue().trim());
            } else {
                b.set(name, method(a, name, at));
            }
        }
        return b.build();
    }

    private static Map<Integer, String> characterMap(MapItem cm, int at) {
        Map<Integer, String> out = new HashMap<>();
        for (SequenceIterator k = cm.keys(); ; ) {
            AtomicValue key = (AtomicValue) k.next();
            if (key == null) return out;
            String ks = string(key, "use-character-maps", at);
            if (ks.codePointCount(0, ks.length()) != 1) {
                throw XdmError.at("SEPM0016", "a key of use-character-maps is not a single character: " + ks, at);
            }
            // the values are strings as they are: a node is not atomized
            if (!(one(cm.get(key), "use-character-maps", at) instanceof AtomicValue v)) throw wrong("use-character-maps", at);
            out.put(ks.codePointAt(0), string(v, "use-character-maps", at));
        }
    }

    private static Item one(Sequence v, String name, int at) {
        SequenceIterator it = v.iterate();
        Item i = it.next();
        if (i != null && it.next() != null) throw wrong(name, at);
        return i;
    }

    private static AtomicValue atomic(Sequence v, String name, int at) {
        SequenceIterator it = Values.atomize(v.iterate(), at);
        AtomicValue a = (AtomicValue) it.next();
        if (a != null && it.next() != null) throw wrong(name, at);
        return a;
    }

    private static boolean bool(AtomicValue a, String name, int at) {
        if (a instanceof BooleanValue b) return b.value();
        if (a.type() == BuiltInType.UNTYPED_ATOMIC) {
            switch (a.stringValue().trim()) {
                case "true", "1" -> { return true; }
                case "false", "0" -> { return false; }
                default -> { }
            }
        }
        throw wrong(name, at);
    }

    private static String string(AtomicValue a, String name, int at) {
        BuiltInType t = a.type();
        if (t.derivesFrom(BuiltInType.STRING) || t == BuiltInType.ANY_URI || t == BuiltInType.UNTYPED_ATOMIC) {
            return a.stringValue();
        }
        throw wrong(name, at);
    }

    private static String method(AtomicValue a, String name, int at) {
        String s;
        if (a instanceof QNameValue q) {
            if (!q.name().uri().isEmpty()) throw unsupported(name, q.name().eqName(), at);
            s = q.name().local();
        } else {
            s = string(a, name, at);
        }
        if (!METHODS.contains(s)) throw unsupported(name, s, at);
        return s;
    }

    private static XdmError wrong(String name, int at) {
        return Errors.type("XPTY0004", "the serialization parameter " + name + " has a value of the wrong type", at);
    }

    private static XdmError unsupported(String name, String value, int at) {
        return XdmError.at("SEPM0016", "the serialization parameter " + name + " cannot be " + value, at);
    }

    // ----- the element form

    /**
     * {@code base} with the parameters an {@code output:serialization-parameters} element {@code root} gives in their
     * place, except the lists of names, which it adds to: as {@code xsl:output}'s parameter document is read. SEPM0017
     * when the element is not a valid parameters element.
     */
    public static Params overlay(Params base, NodeItem root) {
        if (root.kind() != NodeItem.ELEMENT || !OUTPUT.equals(root.namespaceUri()) || !root.localName().equals("serialization-parameters")) {
            throw invalid("a parameter document holds an output:serialization-parameters element");
        }
        return fromElement(root, base);
    }

    private static Params fromElement(NodeItem root, Params base) {
        Tree t = root.tree();
        int r = root.handle();
        noAttributes(t, r);
        Params.Builder b = new Params.Builder(base);
        Set<String> seen = new HashSet<>();
        for (int e = r + 1; e < t.end[r]; e = t.end[e]) {
            if (t.kindOf(e) != Tree.ELEMENT) continue;
            String uri = t.uri(t.name[e]);
            String local = t.local(t.name[e]);
            if (!seen.add("Q{" + uri + "}" + local)) {
                throw XdmError.of("SEPM0019", "the serialization parameter " + local + " is given twice");
            }
            if (uri.isEmpty() || uri.equals(OUTPUT) && !NAMES_ALL.contains(local)) {
                throw invalid("there is no serialization parameter " + local);
            }
            if (!uri.equals(OUTPUT)) continue;
            if (local.equals("use-character-maps")) {
                noAttributes(t, e);
                b.set(local, characterMap(t, e));
                continue;
            }
            String v = valueAttribute(t, e, local);
            String s = v.strip();
            if (BOOLEANS.contains(local)) {
                b.set(local, yesNo(s, local));
            } else if (NAME_LISTS.contains(local)) {
                Set<QName> names = new LinkedHashSet<>(local.equals("cdata-section-elements") ? base.cdataSectionElements() : base.suppressIndentation());
                for (String n : s.isEmpty() ? new String[0] : s.split("\\s+")) names.add(qname(t, e, n, local));
                b.set(local, names);
            } else if (local.equals("standalone")) {
                if (!s.equals("yes") && !s.equals("no") && !s.equals("omit")) throw invalid("standalone cannot be " + s);
                b.set(local, s.equals("omit") ? null : s);
            } else if (local.equals("method") || local.equals("json-node-output-method")) {
                if (!METHODS.contains(s)) {
                    if (s.indexOf(':') > 0 || s.startsWith("Q{")) {
                        throw XdmError.of("SEPM0016", "the output method " + s + " is not supported");
                    }
                    throw invalid(local + " cannot be " + s);
                }
                b.set(local, s);
            } else if (local.equals("html-version")) {
                try {
                    dev.rail8.xslt.xdm.Charges.work(dev.rail8.xslt.xdm.Charges.tenBits(s.length()), 1);
                    new java.math.BigDecimal(s);
                } catch (NumberFormatException x) {
                    throw invalid("html-version cannot be " + s);
                }
                b.set(local, s);
            } else if (local.equals("item-separator")) {
                b.set(local, v);
            } else {
                b.set(local, s);
            }
        }
        return b.build();
    }

    private static Map<Integer, String> characterMap(Tree t, int e) {
        Map<Integer, String> out = new HashMap<>();
        for (int c = e + 1; c < t.end[e]; c = t.end[c]) {
            if (t.kindOf(c) != Tree.ELEMENT) continue;
            if (!OUTPUT.equals(t.uri(t.name[c])) || !t.local(t.name[c]).equals("character-map")) {
                throw invalid("use-character-maps holds only output:character-map elements");
            }
            String ch = null;
            String map = null;
            for (int a = t.data[c]; a >= 0 && a < t.attributes && t.attrOwner[a] == c; a++) {
                if (!t.uri(t.attrName[a]).isEmpty()) continue;
                switch (t.local(t.attrName[a])) {
                    case "character" -> ch = t.value(Tree.ATTRIBUTE | a);
                    case "map-string" -> map = t.value(Tree.ATTRIBUTE | a);
                    default -> throw invalid("output:character-map has no attribute " + t.local(t.attrName[a]));
                }
            }
            if (ch == null || map == null || ch.codePointCount(0, ch.length()) != 1) {
                throw invalid("output:character-map needs one character and a map-string");
            }
            if (out.put(ch.codePointAt(0), map) != null) {
                throw XdmError.of("SEPM0018", "the character " + ch + " is mapped twice");
            }
        }
        return out;
    }

    private static String valueAttribute(Tree t, int e, String local) {
        String v = null;
        for (int a = t.data[e]; a >= 0 && a < t.attributes && t.attrOwner[a] == e; a++) {
            if (!t.uri(t.attrName[a]).isEmpty()) continue;
            if (!t.local(t.attrName[a]).equals("value")) throw invalid(local + " has an attribute other than value");
            v = t.value(Tree.ATTRIBUTE | a);
        }
        if (v == null) throw invalid(local + " has no value attribute");
        return v;
    }

    private static void noAttributes(Tree t, int e) {
        for (int a = t.data[e]; a >= 0 && a < t.attributes && t.attrOwner[a] == e; a++) {
            if (t.uri(t.attrName[a]).isEmpty()) throw invalid("an attribute " + t.local(t.attrName[a]) + " is not allowed here");
        }
    }

    private static boolean yesNo(String s, String local) {
        return switch (s) {
            case "yes", "true", "1" -> true;
            case "no", "false", "0" -> false;
            default -> throw invalid(local + " is yes or no, not " + s);
        };
    }

    /** A name of a list: an EQName, or a lexical QName whose prefix the element binds; unprefixed is in no namespace. */
    private static QName qname(Tree t, int e, String n, String local) {
        if (n.startsWith("Q{")) {
            int close = n.indexOf('}');
            if (close < 0) throw invalid(local + " holds a name that is not a QName: " + n);
            return QName.of(n.substring(2, close), n.substring(close + 1));
        }
        int colon = n.indexOf(':');
        if (colon < 0) return QName.of("", n);
        String prefix = n.substring(0, colon);
        String uri = prefix.equals("xml") ? Namespaces.XML : uriOf(t, e, prefix);
        if (uri == null) throw invalid(local + " uses the undeclared prefix " + prefix);
        return new QName(uri, n.substring(colon + 1), prefix);
    }

    /** The URI the nearest declaration of {@code prefix} on {@code e} or an ancestor binds, or null. */
    private static String uriOf(Tree t, int e, String prefix) {
        for (int x = e; x >= 0 && t.kindOf(x) == Tree.ELEMENT; x = x == 0 ? -1 : t.parent[x]) {
            for (int d = t.firstNamespace(x); d >= 0 && d < t.namespaces && t.nsOwner[d] == x; d++) {
                if (t.prefixString(t.nsPrefix[d]).equals(prefix)) {
                    String uri = t.docNames.uri(t.nsUri[d]);
                    return uri.isEmpty() ? null : uri;
                }
            }
        }
        return null;
    }

    private static XdmError invalid(String message) {
        return XdmError.of("SEPM0017", message);
    }
}
