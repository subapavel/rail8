package dev.rail8.xslt.run;

import dev.rail8.xslt.tree.Names;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.NodeTest;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xpath.Axis;

import java.nio.charset.StandardCharsets;

/**
 * A node test compiled for one axis: it decides on a node of a tree by its index, kind and name code, without making a
 * node item. Names are interned in the engine's names table at build; in a tree they are looked up once per evaluation
 * ({@link #bind}), by code when the tree was parsed after the name was interned.
 */
abstract class Match {

    /** The principal node kind of the axis: element, attribute or namespace. */
    static final int ELEMENTS = 0, ATTRIBUTES = 1, NAMESPACES = 2;

    /** A test of one tree, with its names looked up: decides on node indexes and attribute indexes. */
    interface Bound {
        boolean node(int n);

        boolean attribute(int a);
    }

    /** This test's view of tree {@code t}. */
    abstract Bound bind(Tree t);

    /** Whether a namespace node matches. */
    abstract boolean namespace(NodeItem n);

    /** Whether the test can match a node of a tree's node arrays (not an attribute or namespace node). */
    abstract boolean treeNodes();

    /** Whether it can match an attribute. */
    abstract boolean attributes();

    /** Whether it matches any node whatever its name or kind: {@code node()}. */
    boolean any() { return false; }

    static int principal(Axis axis) {
        return axis == Axis.ATTRIBUTE ? ATTRIBUTES : axis == Axis.NAMESPACE ? NAMESPACES : ELEMENTS;
    }

    /** The match of {@code test} on {@code axis}, its names interned in {@code names}. */
    static Match of(NodeTest test, Axis axis, Names names) {
        int principal = principal(axis);
        return switch (test) {
            case NodeTest.NameTest n -> name(n.uri(), n.local(), principal, names);
            case ItemType.AnyNode _ -> new AnyNode();
            case ItemType.ElementTest e -> e.type() != null && e.type() != dev.rail8.xslt.xdm.BuiltInType.ANY_TYPE
                    && e.type() != dev.rail8.xslt.xdm.BuiltInType.UNTYPED ? new Kind(test) : e.name() == null
                    ? new OfKind(Tree.ELEMENT) : name(e.name().uri(), e.name().local(), ELEMENTS, names);
            case ItemType.AttributeTest a -> a.type() != null && a.type() != dev.rail8.xslt.xdm.BuiltInType.ANY_SIMPLE_TYPE
                    && a.type() != dev.rail8.xslt.xdm.BuiltInType.ANY_ATOMIC_TYPE && a.type() != dev.rail8.xslt.xdm.BuiltInType.UNTYPED_ATOMIC
                    ? new Kind(test) : a.name() == null ? new AnyAttribute() : name(a.name().uri(), a.name().local(), ATTRIBUTES, names);
            case ItemType.TextTest _ -> new OfKind(Tree.TEXT);
            case ItemType.CommentTest _ -> new OfKind(Tree.COMMENT);
            case ItemType.KindTest k -> new Kind(k);
        };
    }

    private static Match name(String uri, String local, int principal, Names names) {
        if (principal == NAMESPACES) return new NamespaceName(uri == null || uri.isEmpty() ? local : null, uri != null && !uri.isEmpty());
        if (uri != null && local != null) {
            int code = names == null ? -1 : names.intern(uri, local);
            return new Name(uri, local, code, principal == ATTRIBUTES);
        }
        return new Wild(uri, local, principal == ATTRIBUTES);
    }

    /** {@code node()}. */
    private static final class AnyNode extends Match {
        private static final Bound ALL = new Bound() {
            @Override public boolean node(int n) { return true; }

            @Override public boolean attribute(int a) { return true; }
        };

        @Override Bound bind(Tree t) { return ALL; }

        @Override boolean namespace(NodeItem n) { return true; }

        @Override boolean treeNodes() { return true; }

        @Override boolean attributes() { return true; }

        @Override boolean any() { return true; }
    }

    /** {@code attribute()} or {@code @*}. */
    private static final class AnyAttribute extends Match {
        private static final Bound ATTRS = new Bound() {
            @Override public boolean node(int n) { return false; }

            @Override public boolean attribute(int a) { return true; }
        };

        @Override Bound bind(Tree t) { return ATTRS; }

        @Override boolean namespace(NodeItem n) { return false; }

        @Override boolean treeNodes() { return false; }

        @Override boolean attributes() { return true; }
    }

    /** Nodes of one kind of the tree's arrays, by name or not: {@code element()}, {@code text()}, {@code comment()}. */
    private static final class OfKind extends Match {
        private final int kind;

        OfKind(int kind) { this.kind = kind; }

        @Override
        Bound bind(Tree t) {
            byte[] kinds = t.kind;
            return new Bound() {
                @Override public boolean node(int n) { return (kinds[n] & 7) == kind; }

                @Override public boolean attribute(int a) { return false; }
            };
        }

        @Override boolean namespace(NodeItem n) { return false; }

        @Override boolean treeNodes() { return true; }

        @Override boolean attributes() { return false; }
    }

    /** An element or attribute of one expanded name. */
    private static final class Name extends Match {
        private final String uri;
        private final String local;
        private final int code;
        private final boolean attribute;

        Name(String uri, String local, int code, boolean attribute) {
            this.uri = uri;
            this.local = local;
            this.code = code;
            this.attribute = attribute;
        }

        @Override
        Bound bind(Tree t) {
            int c = code >= 0 ? t.codeOf(code) : find(t);
            if (c < 0) return NONE;
            if (attribute) {
                int[] names = t.attrName;
                return new Bound() {
                    @Override public boolean node(int n) { return false; }

                    @Override public boolean attribute(int a) { return (names[a] & 0xFFFFFF) == c; }
                };
            }
            byte[] kinds = t.kind;
            int[] names = t.name;
            return new Bound() {
                @Override public boolean node(int n) { return (kinds[n] & 7) == Tree.ELEMENT && (names[n] & 0xFFFFFF) == c; }

                @Override public boolean attribute(int a) { return false; }
            };
        }

        private int find(Tree t) {
            byte[] u = uri.getBytes(StandardCharsets.UTF_8);
            byte[] l = local.getBytes(StandardCharsets.UTF_8);
            int uc = t.docNames.findUri(u, 0, u.length);
            int lc = t.docNames.findLocal(l, 0, l.length);
            return uc < 0 || lc < 0 ? -1 : t.docNames.findName(uc, lc);
        }

        @Override boolean namespace(NodeItem n) { return false; }

        @Override boolean treeNodes() { return !attribute; }

        @Override boolean attributes() { return attribute; }
    }

    /** A name test with a wildcard: {@code *}, {@code *:local} or {@code prefix:*}. */
    private static final class Wild extends Match {
        private final String uri;
        private final String local;
        private final boolean attribute;

        Wild(String uri, String local, boolean attribute) {
            this.uri = uri;
            this.local = local;
            this.attribute = attribute;
        }

        @Override
        Bound bind(Tree t) {
            int uc;
            if (uri == null) {
                uc = -2;
            } else {
                byte[] u = uri.getBytes(StandardCharsets.UTF_8);
                uc = t.docNames.findUri(u, 0, u.length);
                if (uc < 0) return NONE;
            }
            int lc;
            if (local == null) {
                lc = -2;
            } else {
                byte[] l = local.getBytes(StandardCharsets.UTF_8);
                lc = t.docNames.findLocal(l, 0, l.length);
                if (lc < 0) return NONE;
            }
            int[] names = attribute ? t.attrName : t.name;
            byte[] kinds = t.kind;
            return new Bound() {
                @Override
                public boolean node(int n) {
                    return !attribute && (kinds[n] & 7) == Tree.ELEMENT && test(names[n]);
                }

                @Override
                public boolean attribute(int a) { return attribute && test(names[a]); }

                private boolean test(int word) {
                    return (uc == -2 || t.uriCode(word) == uc) && (lc == -2 || t.localCode(word) == lc);
                }
            };
        }

        @Override boolean namespace(NodeItem n) { return false; }

        @Override boolean treeNodes() { return !attribute; }

        @Override boolean attributes() { return attribute; }
    }

    /** A name test on the namespace axis: the namespace node's name is its prefix. */
    private static final class NamespaceName extends Match {
        private final String prefix;
        private final boolean never;

        NamespaceName(String prefix, boolean never) {
            this.prefix = prefix;
            this.never = never;
        }

        @Override Bound bind(Tree t) { return NONE; }

        @Override
        boolean namespace(NodeItem n) {
            if (never) return false;
            String p = n.namespacePrefix();
            return prefix == null || prefix.equals(p);
        }

        @Override boolean treeNodes() { return false; }

        @Override boolean attributes() { return false; }
    }

    /** Any other kind test, decided on the node item. */
    private static final class Kind extends Match {
        private final ItemType.KindTest test;

        Kind(ItemType.KindTest test) { this.test = test; }

        Kind(NodeTest test) { this.test = (ItemType.KindTest) test; }

        @Override
        Bound bind(Tree t) {
            return new Bound() {
                @Override public boolean node(int n) { return NodeItem.of(t, n).matches(test); }

                @Override public boolean attribute(int a) { return NodeItem.of(t, Tree.ATTRIBUTE | a).matches(test); }
            };
        }

        @Override boolean namespace(NodeItem n) { return n.matches(test); }

        @Override boolean treeNodes() { return true; }

        @Override boolean attributes() { return true; }
    }

    private static final Bound NONE = new Bound() {
        @Override public boolean node(int n) { return false; }

        @Override public boolean attribute(int a) { return false; }
    };

    /** The expanded name a name test names, for messages. */
    static String describe(QName name) { return name == null ? "*" : name.eqName(); }
}
