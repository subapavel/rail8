package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.Code;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.run.Values;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.NodeTest;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xpath.Axis;

import java.util.ArrayList;
import java.util.List;

/**
 * A pattern compiled: it decides whether an item matches. A path pattern is matched from its last step back to its first,
 * each step's node test and predicates tried on the node, then the steps before on its parent or ancestors; a
 * predicate's position is computed only when the predicate reads it or gives a number.
 */
abstract class Pattern {

    /** Whether {@code item} matches; {@code c} is a context with this pattern's frame, whose focus is free to change. */
    abstract boolean matches(Ctx c, Item item);

    /**
     * Whether the pattern, as an expression evaluated with {@code origin} as the context node, selects {@code n}; a
     * pattern that does not start with a relative path selects the same nodes from every origin.
     */
    boolean matchesFrom(Ctx c, NodeItem n, NodeItem origin) { return matches(c, n); }

    /** The node kind every item it matches has (a {@link NodeItem} kind), or −1 when not one kind of node. */
    int kind() { return -1; }

    /** The program name code of every node it matches, or −1. */
    int nameCode() { return -1; }

    /** Whether it matches only nodes. */
    boolean nodesOnly() { return kind() >= 0; }

    // ------------------------------------------------------------------ node tests

    /** A node test as a pattern's step tries it on a node. */
    static final class Test {
        /** The node kind tested, or −1 for any node. */
        final int kind;
        /** The namespace and local name, null for a wildcard part; both null for no name test. */
        final String uri;
        final String local;
        /** The name's code in the program's names, or −1. */
        final int code;
        /** A kind test the node must pass besides, or null. */
        final ItemType.KindTest extra;
        /** Whether it has a name test. */
        final boolean named;

        Test(int kind, String uri, String local, int code, ItemType.KindTest extra, boolean named) {
            this.kind = kind;
            this.uri = uri;
            this.local = local;
            this.code = code;
            this.extra = extra;
            this.named = named;
        }

        boolean matches(NodeItem n) {
            int k = n.kind();
            if (kind >= 0 && k != kind) return false;
            if (named) {
                if (k == NodeItem.ELEMENT || k == NodeItem.ATTRIBUTE) {
                    Tree t = n.tree();
                    int h = n.handle();
                    int word = k == NodeItem.ELEMENT ? t.name[h] : t.attrName[h & 0x3FFFFFFF];
                    if (uri != null && local != null && code >= 0) {
                        int c = t.codeOf(code);
                        if (c < 0 || (word & 0xFFFFFF) != c) return false;
                    } else {
                        if (local != null && !local.equals(t.local(word))) return false;
                        if (uri != null && !uri.equals(t.uri(word))) return false;
                    }
                } else if (k == NodeItem.NAMESPACE) {
                    if (uri != null && !uri.isEmpty()) return false;
                    if (local != null && !local.equals(n.namespacePrefix())) return false;
                } else return false;
            }
            return extra == null || n.matches(extra);
        }

        /** The default priority of a pattern of this one test on a step of its own. */
        double priority() {
            if (named) return uri != null && local != null ? 0 : uri == null && local == null ? -0.5 : -0.25;
            if (extra == null) return -0.5;
            return switch (extra) {
                case ItemType.ElementTest e -> e.name() == null ? (e.type() == null ? -0.5 : 0) : e.type() == null ? 0 : 0.25;
                case ItemType.AttributeTest a -> a.name() == null ? (a.type() == null ? -0.5 : 0) : a.type() == null ? 0 : 0.25;
                case ItemType.PITest p -> p.target() == null ? -0.5 : 0;
                case ItemType.SchemaElementTest s -> 0.25;
                case ItemType.SchemaAttributeTest s -> 0.25;
                case ItemType.DocumentTest d -> d.element() == null ? -0.5 : d.element() instanceof ItemType.ElementTest e
                        ? (e.name() == null ? (e.type() == null ? -0.5 : 0) : e.type() == null ? 0 : 0.25) : 0.25;
                default -> -0.5;
            };
        }
    }

    /** The test of {@code test} on {@code axis}, its name interned by {@code intern}. */
    static Test test(NodeTest test, Axis axis, java.util.function.ToIntBiFunction<String, String> intern) {
        int principal = axis == Axis.ATTRIBUTE ? NodeItem.ATTRIBUTE : axis == Axis.NAMESPACE ? NodeItem.NAMESPACE : NodeItem.ELEMENT;
        return switch (test) {
            case NodeTest.NameTest n -> new Test(principal, n.uri(), n.local(),
                    n.uri() != null && n.local() != null && principal != NodeItem.NAMESPACE ? intern.applyAsInt(n.uri(), n.local()) : -1, null, true);
            case ItemType.AnyNode a -> new Test(axis == Axis.ATTRIBUTE ? NodeItem.ATTRIBUTE : axis == Axis.NAMESPACE
                    ? NodeItem.NAMESPACE : -1, null, null, -1, null, false);
            case ItemType.ElementTest e -> e.type() == null && e.name() != null
                    ? new Test(NodeItem.ELEMENT, e.name().uri(), e.name().local(), intern.applyAsInt(e.name().uri(), e.name().local()), null, true)
                    : new Test(NodeItem.ELEMENT, null, null, -1, e.name() == null && e.type() == null ? null : e, false);
            case ItemType.AttributeTest a -> a.type() == null && a.name() != null
                    ? new Test(NodeItem.ATTRIBUTE, a.name().uri(), a.name().local(), intern.applyAsInt(a.name().uri(), a.name().local()), null, true)
                    : new Test(NodeItem.ATTRIBUTE, null, null, -1, a.name() == null && a.type() == null ? null : a, false);
            case ItemType.TextTest t -> new Test(NodeItem.TEXT, null, null, -1, null, false);
            case ItemType.CommentTest t -> new Test(NodeItem.COMMENT, null, null, -1, null, false);
            case ItemType.PITest p -> new Test(NodeItem.PI, null, null, -1, p.target() == null ? null : p, false);
            case ItemType.DocumentTest d -> new Test(NodeItem.DOCUMENT, null, null, -1, d.element() == null ? null : d, false);
            case ItemType.NamespaceNodeTest n -> new Test(NodeItem.NAMESPACE, null, null, -1, null, false);
            case ItemType.KindTest k -> new Test(-1, null, null, -1, k, false);
        };
    }

    // ------------------------------------------------------------------ patterns

    /** Patterns joined by {@code |} or {@code union}. */
    static final class Union extends Pattern {
        final Pattern[] alternatives;

        Union(Pattern[] alternatives) { this.alternatives = alternatives; }

        @Override
        boolean matches(Ctx c, Item item) {
            for (Pattern p : alternatives) if (p.matches(c, item)) return true;
            return false;
        }

        @Override
        boolean matchesFrom(Ctx c, NodeItem n, NodeItem origin) {
            for (Pattern p : alternatives) if (p.matchesFrom(c, n, origin)) return true;
            return false;
        }

        @Override
        int kind() {
            int k = alternatives[0].kind();
            for (Pattern p : alternatives) if (p.kind() != k) return -1;
            return k;
        }

        @Override
        boolean nodesOnly() {
            for (Pattern p : alternatives) if (!p.nodesOnly()) return false;
            return true;
        }
    }

    /** {@code intersect} and {@code except}. */
    static final class Both extends Pattern {
        final Pattern left;
        final Pattern right;
        final boolean except;

        Both(Pattern left, Pattern right, boolean except) {
            this.left = left;
            this.right = right;
            this.except = except;
        }

        /** A node matches when both sides select it, or the left side and not the right, from one context node. */
        @Override
        boolean matches(Ctx c, Item item) {
            if (!(item instanceof NodeItem n)) return left.matches(c, item) && right.matches(c, item) != except;
            for (NodeItem a = n; a != null; a = a.parent()) if (matchesFrom(c, n, a)) return true;
            return false;
        }

        @Override
        boolean matchesFrom(Ctx c, NodeItem n, NodeItem origin) {
            return left.matchesFrom(c, n, origin) && right.matchesFrom(c, n, origin) != except;
        }

        @Override int kind() { return left.kind(); }

        @Override boolean nodesOnly() { return left.nodesOnly(); }
    }

    /** {@code .} with predicates: any item for which each predicate holds. */
    static final class Predicates extends Pattern {
        final Code[] predicates;

        Predicates(Code[] predicates) { this.predicates = predicates; }

        @Override
        boolean matches(Ctx c, Item item) {
            c.item = item;
            c.current = item;
            c.pos = 1;
            c.size = 1;
            for (Code p : predicates) if (!holds(p, c, 1)) return false;
            return true;
        }

        /** {@code .} selects its context node only. */
        @Override
        boolean matchesFrom(Ctx c, NodeItem n, NodeItem origin) { return origin.equals(n) && matches(c, n); }

        @Override boolean nodesOnly() { return false; }
    }

    /** Whether predicate {@code p} holds in {@code c}: a number compares with the position. */
    static boolean holds(Code p, Ctx c, long pos) {
        SequenceIterator it = p.iterate(c);
        Item first = it.next();
        if (first == null) return false;
        if (first instanceof AtomicValue a && a.type().isNumeric()) {
            if (it.next() != null) return Values.ebv(dev.rail8.xslt.xdm.Items.of(first).iterate(), p.at);
            return Values.valueCompare(dev.rail8.xslt.xpath.Op.EQ, a, dev.rail8.xslt.xdm.IntegerValue.of(pos), 0, p.at);
        }
        if (first instanceof NodeItem) return true;
        if (it.next() != null) throw dev.rail8.xslt.xdm.XdmError.at("FORG0006", "a predicate's value has no effective boolean value", p.at);
        return Values.ebv(first, p.at);
    }

    /** One step of a path pattern. */
    static final class Step {
        final Axis axis;
        final Test test;
        final Code[] predicates;
        /** Whether a predicate reads the position or size, or may give a number. */
        final boolean positional;
        /** Whether a predicate reads the size. */
        final boolean sized;

        Step(Axis axis, Test test, Code[] predicates, boolean positional, boolean sized) {
            this.axis = axis;
            this.test = test;
            this.predicates = predicates;
            this.positional = positional;
            this.sized = sized;
        }
    }

    /** A path pattern: steps joined by {@code /} or {@code //}, from the root, from an expression, or from anywhere. */
    static final class Path extends Pattern {
        static final int RELATIVE = 0, ROOT = 1, EXPRESSION = 2;

        final Step[] steps;
        /** For each step after the first: whether {@code //} joins it to the one before. */
        final boolean[] descendant;
        final int start;
        /** For {@link #EXPRESSION}: the expression the path starts from; whether {@code //} follows it or the root. */
        final Code root;
        final boolean rootDescendant;

        Path(Step[] steps, boolean[] descendant, int start, Code root, boolean rootDescendant) {
            this.steps = steps;
            this.descendant = descendant;
            this.start = start;
            this.root = root;
            this.rootDescendant = rootDescendant;
        }

        @Override
        int kind() {
            Step last = steps[steps.length - 1];
            if (last.axis == Axis.ATTRIBUTE) return NodeItem.ATTRIBUTE;
            if (last.axis == Axis.NAMESPACE) return NodeItem.NAMESPACE;
            int k = last.test.kind;
            if (k >= 0) return k;
            // node() on the child axis: any node but an attribute, a namespace or a document
            return -1;
        }

        @Override
        int nameCode() {
            Test t = steps[steps.length - 1].test;
            return t.uri != null && t.local != null ? t.code : -1;
        }

        @Override boolean nodesOnly() { return true; }

        @Override
        boolean matches(Ctx c, Item item) {
            if (!(item instanceof NodeItem n)) return false;
            return step(c, steps.length - 1, n, null);
        }

        @Override
        boolean matchesFrom(Ctx c, NodeItem n, NodeItem origin) { return step(c, steps.length - 1, n, origin); }

        private boolean step(Ctx c, int k, NodeItem n, NodeItem origin) {
            Step s = steps[k];
            if (!s.test.matches(n)) return false;
            int kind = n.kind();
            switch (s.axis) {
                case CHILD, DESCENDANT, DESCENDANT_OR_SELF -> {
                    if (kind == NodeItem.ATTRIBUTE || kind == NodeItem.NAMESPACE) return false;
                    if (kind == NodeItem.DOCUMENT && s.axis != Axis.DESCENDANT_OR_SELF && s.axis != Axis.SELF) return false;
                }
                case ATTRIBUTE -> {
                    if (kind != NodeItem.ATTRIBUTE) return false;
                }
                case NAMESPACE -> {
                    if (kind != NodeItem.NAMESPACE) return false;
                }
                default -> { }
            }
            NodeItem parent = n.parent();
            if (s.positional && (s.axis == Axis.DESCENDANT || s.axis == Axis.DESCENDANT_OR_SELF)) {
                // A position counts among the descendants of the context node, so each possible one is tried.
                for (NodeItem a = s.axis == Axis.DESCENDANT ? parent : n; a != null; a = a.parent()) {
                    if (descendants(c, s, n, a) && before(c, k, a, origin)) return true;
                }
                return false;
            }
            if (s.predicates.length > 0 && !predicates(c, s, n, parent)) return false;
            return context(c, k, s.axis, n, parent, origin);
        }

        /** Whether {@code n} is among the nodes step {@code s} selects, predicates applied, from the context node {@code x}. */
        private static boolean descendants(Ctx c, Step s, NodeItem n, NodeItem x) {
            Tree t = x.tree();
            int h = x.handle();
            List<NodeItem> nodes = new ArrayList<>();
            for (int k = s.axis == Axis.DESCENDANT_OR_SELF ? h : h + 1; k < t.end[h]; k++) {
                c.run.tick();
                NodeItem d = NodeItem.of(t, k);
                if (s.test.matches(d)) nodes.add(d);
            }
            return filter(c, s, nodes, n);
        }

        /**
         * Whether a node X from which {@code n} is reached by {@code axis} matches the steps before step {@code k}; a
         * relative path's first step starts at {@code origin}, or anywhere when it is null.
         */
        private boolean context(Ctx c, int k, Axis axis, NodeItem n, NodeItem parent, NodeItem origin) {
            switch (axis) {
                case SELF -> {
                    return before(c, k, n, origin);
                }
                case DESCENDANT -> {
                    for (NodeItem a = parent; a != null; a = a.parent()) if (before(c, k, a, origin)) return true;
                    return false;
                }
                case DESCENDANT_OR_SELF -> {
                    for (NodeItem a = n; a != null; a = a.parent()) if (before(c, k, a, origin)) return true;
                    return false;
                }
                default -> {
                    // a parentless node is its own context node: the first step's axis is child-or-top
                    if (parent == null) return k == 0 && start == RELATIVE && (origin == null || origin.equals(n));
                    return before(c, k, parent, origin);
                }
            }
        }

        /** Whether {@code x}, the context node of step {@code k}, matches what comes before that step. */
        private boolean before(Ctx c, int k, NodeItem x, NodeItem origin) {
            if (k == 0) {
                return switch (start) {
                    case RELATIVE -> origin == null || origin.equals(x);
                    case ROOT -> (rootDescendant ? x.root() : x).kind() == NodeItem.DOCUMENT;
                    default -> rooted(c, x);
                };
            }
            if (!descendant[k]) return step(c, k - 1, x, origin);
            for (NodeItem a = x; a != null; a = a.parent()) if (step(c, k - 1, a, origin)) return true;
            return false;
        }

        /** Whether {@code x} is a node the root expression gives, or a descendant of one after {@code //}. */
        private boolean rooted(Ctx c, NodeItem x) {
            Item saved = c.item;
            long pos = c.pos;
            long size = c.size;
            try {
                c.item = x;
                c.pos = 1;
                c.size = 1;
                Sequence nodes = c.hold(root.iterate(c));
                for (NodeItem a = x; a != null; a = rootDescendant ? a.parent() : null) {
                    for (SequenceIterator it = nodes.iterate(); ; ) {
                        Item i = it.next();
                        if (i == null) break;
                        if (i.equals(a)) return true;
                    }
                }
                return false;
            } finally {
                c.item = saved;
                c.pos = pos;
                c.size = size;
            }
        }

        /** Whether {@code n}'s predicates hold for it, its position among the nodes of its step from its parent. */
        private boolean predicates(Ctx c, Step s, NodeItem n, NodeItem parent) {
            if (!s.positional || parent == null && s.axis != Axis.SELF) {
                c.item = n;
                c.current = n;
                c.pos = 1;
                c.size = 1;
                for (Code p : s.predicates) if (!holds(p, c, 1)) return false;
                return true;
            }
            // the nodes the step selects from the context node, filtered predicate by predicate
            List<NodeItem> nodes = new ArrayList<>();
            if (s.axis == Axis.SELF) nodes.add(n);
            else if (s.axis == Axis.ATTRIBUTE) {
                Tree t = parent.tree();
                int h = parent.handle();
                for (int a = t.data[h]; a >= 0 && a < t.attributes && t.attrOwner[a] == h; a++) {
                    NodeItem at = NodeItem.of(t, Tree.ATTRIBUTE | a);
                    if (s.test.matches(at)) nodes.add(at);
                }
            } else {
                Tree t = parent.tree();
                int h = parent.handle();
                for (int k = h + 1; k < t.end[h]; k = t.end[k]) {
                    c.run.tick();
                    NodeItem ch = NodeItem.of(t, k);
                    if (s.test.matches(ch)) nodes.add(ch);
                }
            }
            return filter(c, s, nodes, n);
        }

        /** Whether {@code n} is among {@code nodes}, a step's nodes in order, once each predicate of {@code s} filters them. */
        private static boolean filter(Ctx c, Step s, List<NodeItem> nodes, NodeItem n) {
            for (Code p : s.predicates) {
                List<NodeItem> kept = new ArrayList<>();
                long size = nodes.size();
                for (int i = 0; i < nodes.size(); i++) {
                    NodeItem m = nodes.get(i);
                    c.item = m;
                    c.current = m;
                    c.pos = i + 1;
                    c.size = size;
                    if (holds(p, c, i + 1)) kept.add(m);
                }
                nodes = kept;
                if (nodes.isEmpty()) return false;
            }
            return nodes.contains(n);
        }
    }

    /** The default priority of a pattern with no union at its top. */
    static double priority(Pattern p) {
        return switch (p) {
            case Predicates q -> q.predicates.length == 0 ? -1 : 1;
            case Root r -> -0.5;
            case Path path -> {
                if (path.start == Path.ROOT && path.steps.length == 0) yield -0.5;
                if (path.steps.length != 1 || path.start != Path.RELATIVE) yield 0.5;
                Step s = path.steps[0];
                if (s.predicates.length > 0) yield 0.5;
                yield s.test.priority();
            }
            default -> 0.5;
        };
    }

    /** The pattern {@code /}: document nodes. */
    static final class Root extends Pattern {
        @Override boolean matches(Ctx c, Item item) { return item instanceof NodeItem n && n.kind() == NodeItem.DOCUMENT; }

        @Override int kind() { return NodeItem.DOCUMENT; }
    }
}
