package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.Code;
import dev.rail8.xslt.run.Convert;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.run.Values;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.MapItem;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xdm.XmlChars;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * An instruction or a sequence constructor, compiled: it writes what it makes to an {@link Emit}, nodes as events. As
 * {@link Code} it gives the sequence it makes, each node it constructs a tree of its own.
 */
abstract class Inst extends Code {

    Inst(int at) { super(at); }

    /** Writes the instruction's result to {@code out}. */
    abstract void push(Ctx c, Emit out);

    @Override
    public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }

    @Override
    public Sequence eval(Ctx c) {
        Emit.Collect k = new Emit.Collect(c);
        push(c, k);
        return k.result();
    }

    /** The document node a sequence constructor makes: a temporary tree, as a variable with content and no type holds. */
    static NodeItem document(Inst body, Ctx c, String baseUri) {
        Emit.Content t = new Emit.Content(c, true);
        body.push(c, t);
        return NodeItem.of(t.finish(baseUri), 0);
    }

    /** The string a sequence constructor makes, as the value of a text, comment, PI or attribute it constructs. */
    static String string(Inst body, Ctx c, String separator, int at) { return simple(body.eval(c).iterate(), separator, at); }

    /**
     * Simple content: the items of {@code it}, text nodes of no characters left out and adjacent text nodes one, atomized
     * and joined by {@code separator}.
     */
    static String simple(SequenceIterator it, String separator, int at) {
        StringBuilder b = new StringBuilder();
        boolean first = true;
        boolean lastText = false;
        for (; ; ) {
            Item i = it.next();
            if (i == null) break;
            if (i instanceof NodeItem n && n.kind() == NodeItem.TEXT) {
                // adjacent text nodes are one, and an empty one is none
                String v = n.stringValue();
                if (v.isEmpty()) continue;
                if (!lastText && !first) b.append(separator);
                b.append(v);
                first = false;
                lastText = true;
                continue;
            }
            lastText = false;
            for (SequenceIterator a = Values.atomize(Items.of(i).iterate(), at); ; ) {
                Item v = a.next();
                if (v == null) break;
                if (!first) b.append(separator);
                b.append(Values.string(v, at));
                first = false;
            }
        }
        return b.toString();
    }

    /** The string value of {@code s}: its atomized items joined by {@code separator}; the first only in 1.0 mode. */
    static String joined(SequenceIterator it, String separator, boolean firstOnly, int at) {
        SequenceIterator a = Values.atomize(it, at);
        Item first = a.next();
        if (first == null) return "";
        String s = Values.string(first, at);
        if (firstOnly) return s;
        Item next = a.next();
        if (next == null) return s;
        StringBuilder b = new StringBuilder(s);
        for (; next != null; next = a.next()) b.append(separator).append(Values.string(next, at));
        return b.toString();
    }

    // ------------------------------------------------------------------ sequence constructors

    /** Instructions in order. */
    static final class Seq extends Inst {
        final Inst[] parts;

        Seq(int at, Inst[] parts) {
            super(at);
            this.parts = parts;
        }

        @Override
        void push(Ctx c, Emit out) {
            for (Inst p : parts) p.push(c, out);
        }
    }

    /** Nothing. */
    static final class Empty extends Inst {
        Empty(int at) { super(at); }

        @Override void push(Ctx c, Emit out) { }

        @Override public Sequence eval(Ctx c) { return Items.EMPTY; }
    }

    /** The items of an expression: {@code xsl:sequence}, or an expression in a text value template's place. */
    static final class Select extends Inst {
        final Code code;

        Select(int at, Code code) {
            super(at);
            this.code = code;
        }

        @Override void push(Ctx c, Emit out) { out.items(code.iterate(c), code.at); }

        @Override public Sequence eval(Ctx c) { return code.eval(c); }

        @Override public SequenceIterator iterate(Ctx c) { return code.iterate(c); }

        @Override public Sequence tail(Ctx c) { return code.tail(c); }

        @Override public boolean tails() { return code.tails(); }
    }

    /**
     * {@code xsl:map}: the maps its sequence constructor gives, merged into one. XTTE3375 when an item is not a map,
     * XTDE3365 when two hold the same key.
     */
    static final class MapOf extends Inst {
        final Inst body;

        MapOf(int at, Inst body) {
            super(at);
            this.body = body;
        }

        @Override void push(Ctx c, Emit out) { out.item(map(c), at); }

        @Override public Sequence eval(Ctx c) { return map(c); }

        private MapItem map(Ctx c) {
            MapItem result = null;
            for (SequenceIterator it = body.iterate(c); ; ) {
                Item i = it.next();
                if (i == null) break;
                if (!(i instanceof MapItem m)) throw XdmError.at("XTTE3375", "xsl:map's content gives an item that is not a map", at);
                if (result == null || result.size() == 0) result = m;
                else {
                    MapItem[] r = {result};
                    m.forEach((k, v) -> {
                        if (r[0].contains(k)) throw XdmError.at("XTDE3365", "xsl:map is given the key " + k.stringValue() + " twice", at);
                        r[0] = r[0].put(k, v);
                    });
                    result = r[0];
                }
            }
            return result == null ? MapItem.EMPTY : result;
        }
    }

    /**
     * {@code xsl:map-entry}: a map of one entry, its key the atomized value of {@code key} (an untyped one read as a
     * string), its value that of {@code value}.
     */
    static final class MapEntry extends Inst {
        final Code key;
        final Code value;

        MapEntry(int at, Code key, Code value) {
            super(at);
            this.key = key;
            this.value = value;
        }

        @Override void push(Ctx c, Emit out) { out.item(entry(c), at); }

        @Override public Sequence eval(Ctx c) { return entry(c); }

        private MapItem entry(Ctx c) {
            AtomicValue k = Values.atomizeOne(key.iterate(c), at);
            if (k == null) throw XdmError.at("XPTY0004", "xsl:map-entry's key is an empty sequence", at);
            if (k.type() == BuiltInType.UNTYPED_ATOMIC) k = StringValue.of(k.stringValue());
            return MapItem.EMPTY.put(k, Items.hold(value.eval(c)));
        }
    }

    /** Literal text. */
    static final class Text extends Inst {
        final String text;

        Text(int at, String text) {
            super(at);
            this.text = text;
        }

        @Override void push(Ctx c, Emit out) { out.text(text); }
    }

    /** The body of an abstract component that no using package overrides: invoking it is XTDE3052. */
    static final class Abstract extends Inst {
        final String what;

        Abstract(int at, String what) {
            super(at);
            this.what = what;
        }

        @Override
        void push(Ctx c, Emit out) {
            throw XdmError.at("XTDE3052", "the abstract " + what + " is invoked and no package overrides it", at);
        }
    }

    /** {@code xsl:value-of}, and an expression of a text value template: text made of a value. */
    static final class ValueOf extends Inst {
        final Code select;
        final Inst body;
        final Code separator;
        final boolean firstOnly;

        ValueOf(int at, Code select, Inst body, Code separator, boolean firstOnly) {
            super(at);
            this.select = select;
            this.body = body;
            this.separator = separator;
            this.firstOnly = firstOnly;
        }

        String value(Ctx c) {
            if (select != null) {
                String sep = separator == null ? " " : Avt.string(separator, c);
                return firstOnly ? joined(select.iterate(c), sep, true, at) : simple(select.iterate(c), sep, at);
            }
            return string(body, c, separator == null ? "" : Avt.string(separator, c), at);
        }

        @Override
        void push(Ctx c, Emit out) {
            out.text(value(c));
        }
    }

    /**
     * {@code xsl:text} or {@code xsl:value-of} with {@code disable-output-escaping="yes"}: in final output state, text the
     * serializer writes without escaping; in temporary output state, ordinary text.
     */
    static final class Unescaped extends Inst {
        final Inst body;

        Unescaped(int at, Inst body) {
            super(at);
            this.body = body;
        }

        @Override
        void push(Ctx c, Emit out) {
            if (XCtx.of(c).temporary) body.push(c, out);
            else out.unescaped(body instanceof ValueOf v ? v.value(c) : body instanceof Text t ? t.text : string(body, c, "", at));
        }
    }

    /** A variable bound in a sequence constructor: its value set in its slot, for the instructions after it. */
    static final class Let extends Inst {
        final int slot;
        final Code value;

        Let(int at, int slot, Code value) {
            super(at);
            this.slot = slot;
            this.value = value;
        }

        @Override void push(Ctx c, Emit out) { c.slots[slot] = value.held(c); }
    }

    /** The value of a variable or parameter: its expression, sequence constructor or temporary tree, and its type. */
    static final class Value extends Code {
        final Code select;
        final Inst body;
        final Convert as;
        final boolean tree;
        final String base;
        final String code;

        /**
         * @param tree whether the body makes a temporary tree (no {@code as}), rather than a sequence
         * @param code the error for a value not of the type
         */
        Value(int at, Code select, Inst body, Convert as, boolean tree, String base, String code) {
            super(at);
            this.code = code;
            this.select = select;
            this.body = body;
            this.as = as;
            this.tree = tree;
            this.base = base;
        }

        @Override
        public Sequence eval(Ctx c) {
            Sequence v;
            if (select != null) v = select.eval(c);
            else if (body == null) v = as == null || as.none() ? dev.rail8.xslt.xdm.StringValue.of("") : Items.EMPTY;
            else {
                // the content of a variable or parameter is written in temporary output state
                Object state = c.xsl;
                c.xsl = XCtx.of(c).temporary();
                try {
                    v = tree ? document(body, c, base) : body.eval(c);
                } finally {
                    c.xsl = state;
                }
            }
            return as == null || as.none() ? v : as.apply(v, c, code, at);
        }

        @Override public Sequence held(Ctx c) { return c.hold(eval(c)); }
    }

    // ------------------------------------------------------------------ constructors

    /** A literal result element. */
    static final class Literal extends Inst {
        final QName name;
        final String[] nsPrefix;
        final String[] nsUri;
        final QName[] attrNames;
        final Code[] attrValues;
        final AttributeSets sets;
        final Inst body;
        final String base;
        final boolean inherit;

        Literal(int at, QName name, String[] nsPrefix, String[] nsUri, QName[] attrNames, Code[] attrValues,
                AttributeSets sets, Inst body, String base, boolean inherit) {
            super(at);
            this.inherit = inherit;
            this.name = name;
            this.nsPrefix = nsPrefix;
            this.nsUri = nsUri;
            this.attrNames = attrNames;
            this.attrValues = attrValues;
            this.sets = sets;
            this.body = body;
            this.base = base;
        }

        @Override
        void push(Ctx c, Emit out) {
            c.run.tick();
            out.startElement(name, at);
            if (!inherit) out.inheritNamespaces(false);
            for (int i = 0; i < nsPrefix.length; i++) out.namespace(nsPrefix[i], nsUri[i], at);
            if (sets != null) sets.push(c, out);
            for (int i = 0; i < attrNames.length; i++) out.attribute(attrNames[i], Avt.string(attrValues[i], c), attrValues[i].at);
            body.push(c, out);
            out.endElement(base);
        }
    }

    /** {@code xsl:element}. */
    static final class Element extends Inst {
        final Code name;
        final Code namespace;
        final Map<String, String> scope;
        final AttributeSets sets;
        final Inst body;
        final String base;

        final boolean inherit;

        Element(int at, Code name, Code namespace, Map<String, String> scope, AttributeSets sets, Inst body, String base,
                boolean inherit) {
            super(at);
            this.inherit = inherit;
            this.name = name;
            this.namespace = namespace;
            this.scope = scope;
            this.sets = sets;
            this.body = body;
            this.base = base;
        }

        @Override
        void push(Ctx c, Emit out) {
            String lexical = Avt.string(name, c).strip();
            QName n = Names.computed(lexical, namespace == null ? null : Avt.string(namespace, c), scope, true, "XTDE0820", "XTDE0830", at);
            c.run.tick();
            out.startElement(n, at);
            if (!inherit) out.inheritNamespaces(false);
            if (sets != null) sets.push(c, out);
            body.push(c, out);
            out.endElement(base);
        }
    }

    /** {@code xsl:attribute}. */
    static final class Attribute extends Inst {
        final Code name;
        final Code namespace;
        final Map<String, String> scope;
        final Code select;
        final Inst body;
        final Code separator;
        final boolean firstOnly;

        Attribute(int at, Code name, Code namespace, Map<String, String> scope, Code select, Inst body, Code separator, boolean firstOnly) {
            super(at);
            this.name = name;
            this.namespace = namespace;
            this.scope = scope;
            this.select = select;
            this.body = body;
            this.separator = separator;
            this.firstOnly = firstOnly;
        }

        @Override
        void push(Ctx c, Emit out) {
            String lexical = Avt.string(name, c).strip();
            String ns = namespace == null ? null : Avt.string(namespace, c);
            if (ns == null && lexical.equals("xmlns")) throw XdmError.at("XTDE0855", "an attribute named xmlns", at);
            QName n = Names.computed(lexical, ns, scope, false, "XTDE0850", "XTDE0860", at);
            if (Names.XMLNS.equals(n.uri())) throw XdmError.at("XTDE0865", "an attribute in the xmlns namespace", at);
            if (n.uri().isEmpty() && n.local().equals("xmlns")) throw XdmError.at("XTDE0855", "an attribute named xmlns", at);
            String value = select != null ? (firstOnly ? joined(select.iterate(c), " ", true, at)
                    : simple(select.iterate(c), separator == null ? " " : Avt.string(separator, c), at))
                    : body == null ? "" : string(body, c, separator == null ? "" : Avt.string(separator, c), at);
            out.attribute(n, value, at);
        }
    }

    /** {@code xsl:comment}. */
    static final class Comment extends Inst {
        final Code select;
        final Inst body;

        Comment(int at, Code select, Inst body) {
            super(at);
            this.select = select;
            this.body = body;
        }

        @Override
        void push(Ctx c, Emit out) {
            String v = select != null ? simple(select.iterate(c), " ", at) : body == null ? "" : string(body, c, " ", at);
            if (v.contains("--") || v.endsWith("-")) {
                StringBuilder b = new StringBuilder();
                for (int i = 0; i < v.length(); i++) {
                    char ch = v.charAt(i);
                    b.append(ch);
                    if (ch == '-' && (i + 1 == v.length() || v.charAt(i + 1) == '-')) b.append(' ');
                }
                v = b.toString();
            }
            out.comment(v);
        }
    }

    /** {@code xsl:processing-instruction}. */
    static final class Pi extends Inst {
        final Code name;
        final Code select;
        final Inst body;

        Pi(int at, Code name, Code select, Inst body) {
            super(at);
            this.name = name;
            this.select = select;
            this.body = body;
        }

        @Override
        void push(Ctx c, Emit out) {
            String target = Avt.string(name, c).strip();
            if (!XmlChars.isNCName(target) || target.equalsIgnoreCase("xml")) {
                throw XdmError.at("XTDE0890", "\"" + target + "\" is not a processing instruction's name", at);
            }
            String v = select != null ? simple(select.iterate(c), " ", at) : body == null ? "" : string(body, c, " ", at);
            v = v.replace("?>", "? >");
            int i = 0;
            while (i < v.length() && (v.charAt(i) == ' ' || v.charAt(i) == '\t' || v.charAt(i) == '\n' || v.charAt(i) == '\r')) i++;
            out.pi(target, v.substring(i));
        }
    }

    /** {@code xsl:namespace}. */
    static final class Namespace extends Inst {
        final Code name;
        final Code select;
        final Inst body;

        Namespace(int at, Code name, Code select, Inst body) {
            super(at);
            this.name = name;
            this.select = select;
            this.body = body;
        }

        @Override
        void push(Ctx c, Emit out) {
            String prefix = Avt.string(name, c).strip();
            if (!prefix.isEmpty() && !XmlChars.isNCName(prefix)) throw XdmError.at("XTDE0920", "\"" + prefix + "\" is not a prefix", at);
            if (prefix.equals("xmlns")) throw XdmError.at("XTDE0920", "the prefix xmlns", at);
            String uri = select != null ? simple(select.iterate(c), " ", at) : body == null ? "" : string(body, c, " ", at);
            if (uri.isEmpty()) throw XdmError.at("XTDE0930", "a namespace node binding a prefix to the zero-length URI", at);
            if (uri.equals(Names.XMLNS)) throw XdmError.at("XTDE0905", "a namespace node binding \"" + prefix + "\" to " + uri, at);
            if (prefix.equals("xml") != uri.equals(Names.XML_NS)) {
                throw XdmError.at("XTDE0925", "the namespace node binds \"" + prefix + "\" to " + uri, at);
            }
            out.namespace(prefix, uri, at);
        }
    }

    /** {@code xsl:document}. */
    static final class Document extends Inst {
        final Inst body;
        final String base;

        Document(int at, Inst body, String base) {
            super(at);
            this.body = body;
            this.base = base;
        }

        @Override
        void push(Ctx c, Emit out) {
            if (out instanceof Emit.Collect) {
                out.item(document(body, c, base), at);
                return;
            }
            out.item(document(body, c, base), at);
        }
    }

    /** {@code xsl:copy}: a shallow copy of the context item, or of the item {@code select} gives. */
    static final class Copy extends Inst {
        final Code select;
        final boolean copyNamespaces;
        final AttributeSets sets;
        final Inst body;
        final String base;

        final boolean inherit;

        Copy(int at, Code select, boolean copyNamespaces, AttributeSets sets, Inst body, String base, boolean inherit) {
            super(at);
            this.inherit = inherit;
            this.select = select;
            this.copyNamespaces = copyNamespaces;
            this.sets = sets;
            this.body = body;
            this.base = base;
        }

        @Override
        void push(Ctx c, Emit out) {
            Item item;
            Ctx f = c;
            if (select != null) {
                SequenceIterator it = select.iterate(c);
                item = it.next();
                if (item == null) return;
                if (it.next() != null) throw XdmError.at("XTTE3180", "xsl:copy selects more than one item", at);
                f = c.focus();
                f.item = item;
                f.pos = 1;
                f.size = 1;
                XCtx x = XCtx.of(c);
                if (x.rule != null) f.xsl = new XCtx(x.run, null, x.mode, x.tunnel, x.group, x.state);
            } else {
                item = c.item;
                if (item == null) throw XdmError.at("XTTE0945", "xsl:copy with no context item", at);
            }
            if (!(item instanceof NodeItem n)) {
                out.item(item, at);
                return;
            }
            c.run.tick();
            switch (n.kind()) {
                case NodeItem.ELEMENT -> {
                    out.startElement(n.name(), at);
                    if (!inherit) out.inheritNamespaces(false);
                    if (copyNamespaces) {
                        for (Map.Entry<String, String> e : Trees.inScope(n).entrySet()) out.namespace(e.getKey(), e.getValue(), at);
                    }
                    if (sets != null) sets.push(f, out);
                    body.push(f, out);
                    out.endElement(base);
                }
                case NodeItem.DOCUMENT -> {
                    if (out instanceof Emit.Collect) {
                        Emit.Content t = new Emit.Content(f, true);
                        body.push(f, t);
                        out.item(NodeItem.of(t.finish(n.tree().baseUri), 0), at);
                    } else if (out instanceof Emit.Content t) {
                        int saved = t.openDocument();
                        body.push(f, out);
                        t.closeDocument(saved);
                    } else {
                        body.push(f, out);
                    }
                }
                default -> out.item(n, at);
            }
        }
    }

    /** {@code xsl:copy-of}: deep copies of the items {@code select} gives. */
    static final class CopyOf extends Inst {
        final Code select;
        final boolean copyNamespaces;

        CopyOf(int at, Code select, boolean copyNamespaces) {
            super(at);
            this.select = select;
            this.copyNamespaces = copyNamespaces;
        }

        @Override
        void push(Ctx c, Emit out) {
            for (SequenceIterator it = select.iterate(c); ; ) {
                Item i = it.next();
                if (i == null) break;
                if (i instanceof NodeItem n && n.kind() == NodeItem.DOCUMENT && out instanceof Emit.Collect) {
                    // a copy of a document node is a new document node
                    Emit.Content t = new Emit.Content(c, true);
                    t.item(n, at);
                    out.item(NodeItem.of(t.finish(n.tree().baseUri), 0), at);
                } else if (!copyNamespaces && i instanceof NodeItem n && n.kind() == NodeItem.ELEMENT) {
                    Trees.copyWithoutNamespaces(n, out, at);
                } else if (i instanceof NodeItem n && out instanceof Emit.Collect && n.kind() != NodeItem.ATTRIBUTE
                        && n.kind() != NodeItem.NAMESPACE && n.kind() != NodeItem.TEXT) {
                    Emit.Content t = new Emit.Content(c, false);
                    t.item(n, at);
                    out.item(NodeItem.of(t.finish(n.tree().baseUri), 0), at);
                } else {
                    out.item(i, at);
                }
            }
        }
    }

    // ------------------------------------------------------------------ control

    /** {@code xsl:if}. */
    static final class If extends Inst {
        final Code test;
        final Inst then;

        If(int at, Code test, Inst then) {
            super(at);
            this.test = test;
            this.then = then;
        }

        @Override
        void push(Ctx c, Emit out) {
            if (test.ebv(c)) then.push(c, out);
        }
    }

    /** {@code xsl:choose}: the first branch whose test holds, or the otherwise branch. */
    static final class Choose extends Inst {
        final Code[] tests;
        final Inst[] branches;
        final Inst otherwise;

        Choose(int at, Code[] tests, Inst[] branches, Inst otherwise) {
            super(at);
            this.tests = tests;
            this.branches = branches;
            this.otherwise = otherwise;
        }

        @Override
        void push(Ctx c, Emit out) {
            for (int i = 0; i < tests.length; i++) {
                if (tests[i].ebv(c)) {
                    branches[i].push(c, out);
                    return;
                }
            }
            if (otherwise != null) otherwise.push(c, out);
        }
    }

    /** {@code xsl:for-each}: its body runs with no current template rule. */
    static final class ForEach extends Inst {
        final Code select;
        final Inst body;
        final boolean usesLast;

        ForEach(int at, Code select, Inst body, boolean usesLast) {
            super(at);
            this.select = select;
            this.body = body;
            this.usesLast = usesLast;
        }

        @Override
        void push(Ctx c, Emit out) {
            Ctx f = c.focus();
            XCtx x = XCtx.of(c);
            if (x.rule != null) f.xsl = new XCtx(x.run, null, x.mode, x.tunnel, x.group, x.state);
            if (usesLast) {
                Sequence s = c.hold(select.iterate(c));
                long n = s.count();
                f.size = n;
                for (long i = 0; i < n; i++) {
                    Item item = s.itemAt(i);
                    f.item = item;
                    f.current = item;
                    f.pos = i + 1;
                    body.push(f, out);
                }
                return;
            }
            f.size = Ctx.UNKNOWN;
            long pos = 0;
            for (SequenceIterator it = select.iterate(c); ; ) {
                Item item = it.next();
                if (item == null) break;
                c.run.tick();
                f.item = item;
                f.current = item;
                f.pos = ++pos;
                body.push(f, out);
            }
        }
    }

    /** {@code xsl:message}. */
    static final class Message extends Inst {
        final Code select;
        final Inst body;
        final Code terminate;
        final Code errorCode;
        final Map<String, String> scope;
        /** The local part of the error code when the message ends the run and names none. */
        final String defaultCode;
        /** Whether the message ends the run when it has no terminate attribute. */
        final boolean ends;

        Message(int at, Code select, Inst body, Code terminate, Code errorCode, Map<String, String> scope, String defaultCode,
                boolean ends) {
            super(at);
            this.select = select;
            this.body = body;
            this.terminate = terminate;
            this.errorCode = errorCode;
            this.scope = scope;
            this.defaultCode = defaultCode;
            this.ends = ends;
        }

        @Override
        void push(Ctx c, Emit out) {
            NodeItem doc;
            try {
                Emit.Content t = new Emit.Content(c, true);
                if (select != null) t.items(select.iterate(c), at);
                if (body != null) body.push(c, t);
                doc = NodeItem.of(t.finish(null), 0);
            } catch (XdmError e) {
                Emit.Content t = new Emit.Content(c, true);
                t.text("the message could not be made: " + e.getMessage());
                doc = NodeItem.of(t.finish(null), 0);
            }
            boolean end = ends;
            if (terminate != null) {
                String v = Avt.string(terminate, c).strip();
                end = switch (v) {
                    case "yes", "true", "1" -> true;
                    case "no", "false", "0" -> false;
                    default -> throw XdmError.at("XTDE0030", "\"" + v + "\" is not a valid value of terminate", at);
                };
            }
            XCtx x = XCtx.of(c);
            x.run.message(doc, end, at);
            if (end) {
                QName code = QName.of(Names.ERR, defaultCode);
                if (errorCode != null) {
                    String lexical = Avt.string(errorCode, c).strip();
                    try {
                        code = Names.eqName(lexical, scope, at, "XTDE1505");
                    } catch (XdmError e) {
                        code = QName.of(Names.ERR, defaultCode);
                    }
                }
                throw new XdmError(code, "the stylesheet ended the run: " + doc.stringValue(), at);
            }
        }
    }

    /**
     * {@code xsl:assert}, checked: when its test is false or raises an error, {@code failure}, a message that ends the
     * run.
     */
    static final class Assert extends Inst {
        final Code test;
        final Message failure;

        Assert(int at, Code test, Message failure) {
            super(at);
            this.test = test;
            this.failure = failure;
        }

        @Override
        void push(Ctx c, Emit out) {
            boolean holds;
            try {
                holds = Values.ebv(test.iterate(c), at);
            } catch (XdmError e) {
                holds = false;
            }
            if (!holds) failure.push(c, out);
        }
    }

    /** Instructions in order, some of which run only when the others make something, or only when they make nothing. */
    static final class Conditional extends Inst {
        final Inst[] parts;
        /** For each part: 0 ordinary, 1 on-empty, 2 on-non-empty. */
        final int[] roles;

        Conditional(int at, Inst[] parts, int[] roles) {
            super(at);
            this.parts = parts;
            this.roles = roles;
        }

        @Override
        void push(Ctx c, Emit out) {
            List<Sequence> made = new ArrayList<>(parts.length);
            boolean empty = true;
            boolean onEmpty = false;
            for (int i = 0; i < parts.length; i++) {
                if (roles[i] == 1) onEmpty = true;
                if (roles[i] != 0) {
                    made.add(null);
                    continue;
                }
                Sequence s = parts[i].eval(c);
                made.add(s);
                if (empty && !deemedEmpty(s)) empty = false;
            }
            for (int i = 0; i < parts.length; i++) {
                Sequence s = switch (roles[i]) {
                    // a triggered on-empty discards the vacuous items before it
                    case 0 -> empty && onEmpty ? null : made.get(i);
                    case 1 -> empty ? parts[i].eval(c) : null;
                    default -> empty ? null : parts[i].eval(c);
                };
                if (s != null) for (SequenceIterator it = s.iterate(); ; ) {
                    Item item = it.next();
                    if (item == null) break;
                    out.item(item, at);
                }
            }
        }
    }

    /**
     * Whether {@code s} is deemed empty, as {@code xsl:on-empty} decides: every item vacuous, a zero-length text node, a
     * document node with nothing in it, an atomic value whose string is zero-length, or an array of vacuous items only.
     */
    static boolean deemedEmpty(Sequence s) {
        for (SequenceIterator it = s.iterate(); ; ) {
            Item i = it.next();
            if (i == null) return true;
            if (!deemedEmpty(i)) return false;
        }
    }

    static boolean deemedEmpty(Item i) {
        if (i instanceof NodeItem n) {
            return switch (n.kind()) {
                case NodeItem.DOCUMENT -> {
                    Tree t = n.tree();
                    for (int k = 1; k < t.nodes; k = t.end[k]) if (!deemedEmpty(NodeItem.of(t, k))) yield false;
                    yield true;
                }
                case NodeItem.TEXT -> n.stringValue().isEmpty();
                default -> false;
            };
        }
        if (i instanceof AtomicValue a) return Values.string(a, -1).isEmpty();
        if (i instanceof dev.rail8.xslt.xdm.ArrayItem a) {
            for (var m = a.members(); m.hasNext(); ) if (!deemedEmpty(m.next())) return false;
            return true;
        }
        return false;
    }

    /** {@code xsl:where-populated}: what its body makes, less the items deemed empty. */
    static final class WherePopulated extends Inst {
        final Inst body;

        WherePopulated(int at, Inst body) {
            super(at);
            this.body = body;
        }

        @Override
        void push(Ctx c, Emit out) {
            for (SequenceIterator it = body.eval(c).iterate(); ; ) {
                Item i = it.next();
                if (i == null) break;
                if (!empty(i, at)) out.item(i, at);
            }
        }

        /**
         * Whether {@code i} is deemed empty: a document or element with no children, another node or an atomic value
         * whose string is zero-length, a map of no entries, or an array whose members hold only items deemed empty.
         */
        private static boolean empty(Item i, int at) {
            return switch (i) {
                case NodeItem n -> n.kind() == NodeItem.ELEMENT || n.kind() == NodeItem.DOCUMENT ? !hasChildren(n) : n.stringValue().isEmpty();
                case AtomicValue a -> Values.string(a, at).isEmpty();
                case dev.rail8.xslt.xdm.MapItem m -> m.size() == 0;
                case dev.rail8.xslt.xdm.ArrayItem a -> {
                    for (var m = a.members(); m.hasNext(); ) {
                        for (SequenceIterator it = m.next().iterate(); ; ) {
                            Item x = it.next();
                            if (x == null) break;
                            if (!empty(x, at)) yield false;
                        }
                    }
                    yield true;
                }
                default -> false;
            };
        }

        private static boolean hasChildren(NodeItem n) {
            Tree t = n.tree();
            int h = n.handle();
            for (int k = h + 1; k < t.end[h]; k = t.end[k]) {
                if (t.kindOf(k) != Tree.TEXT || !NodeItem.of(t, k).stringValue().isEmpty()) return true;
            }
            return false;
        }
    }

    /** The instructions of a branch evaluated with a focus of its own: the given item at position 1 of 1. */
    static Ctx focusOn(Ctx c, Item item) {
        Ctx f = c.focus();
        f.item = item;
        f.current = item;
        f.pos = 1;
        f.size = 1;
        return f;
    }

    /** Raises a dynamic error made at build: an instruction that is in error only when it is evaluated. */
    static final class Fail extends Inst {
        final String code;
        final String message;

        Fail(int at, String code, String message) {
            super(at);
            this.code = code;
            this.message = message;
        }

        @Override void push(Ctx c, Emit out) { throw XdmError.at(code, message, at); }
    }
}
