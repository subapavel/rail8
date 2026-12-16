package dev.rail8.xslt.run;

import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xpath.Axis;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The thirteen axes over a tree: the nodes of an axis from a context node that pass a test, in the axis's order (reverse
 * document order for a reverse axis). Each node visited is one unit of fuel.
 */
final class Nav {

    private Nav() { }

    /** The nodes of {@code axis} from {@code from} that {@code m} accepts, in axis order. */
    static SequenceIterator axis(Axis axis, NodeItem from, Match m, Run run) {
        Tree t = from.tree();
        int h = from.handle();
        boolean attr = (h & Tree.NAMESPACE) == 0 && (h & Tree.ATTRIBUTE) != 0;
        boolean ns = (h & Tree.NAMESPACE) != 0;
        boolean leaf = attr || ns;
        int n = from.index();
        return switch (axis) {
            case CHILD -> leaf || !m.treeNodes() ? SequenceIterator.EMPTY : children(t, n, m.bind(t), run);
            case DESCENDANT -> leaf || !m.treeNodes() ? SequenceIterator.EMPTY : range(t, n + 1, t.end[n], m.bind(t), run);
            case DESCENDANT_OR_SELF -> leaf ? self(from, m) : !m.treeNodes() ? SequenceIterator.EMPTY : range(t, n, t.end[n], m.bind(t), run);
            case SELF -> self(from, m);
            case ATTRIBUTE -> leaf || !m.attributes() ? SequenceIterator.EMPTY : attributes(t, n, m.bind(t), run);
            case NAMESPACE -> leaf || t.kindOf(n) != Tree.ELEMENT ? SequenceIterator.EMPTY : namespaces(t, n, m, run);
            case PARENT -> {
                NodeItem p = from.parent();
                yield p == null ? SequenceIterator.EMPTY : self(p, m);
            }
            case ANCESTOR -> ancestors(t, leaf ? n : parentOf(t, n), m.bind(t), run);
            case ANCESTOR_OR_SELF -> leaf ? prepend(self(from, m), ancestors(t, n, m.bind(t), run)) : ancestors(t, n, m.bind(t), run);
            case FOLLOWING_SIBLING -> leaf || n == 0 || !m.treeNodes() ? SequenceIterator.EMPTY : siblingsAfter(t, n, m.bind(t), run);
            case PRECEDING_SIBLING -> leaf || n == 0 || !m.treeNodes() ? SequenceIterator.EMPTY : siblingsBefore(t, n, m.bind(t), run);
            case FOLLOWING -> !m.treeNodes() ? SequenceIterator.EMPTY : range(t, leaf ? n + 1 : t.end[n], t.nodes, m.bind(t), run);
            case PRECEDING -> !m.treeNodes() ? SequenceIterator.EMPTY : preceding(t, n, m.bind(t), run);
        };
    }

    private static int parentOf(Tree t, int n) { return n == 0 ? -1 : t.parent[n]; }

    private static SequenceIterator self(NodeItem node, Match m) {
        Tree t = node.tree();
        int h = node.handle();
        boolean ok;
        if ((h & Tree.NAMESPACE) != 0) ok = m.namespace(node);
        else if ((h & Tree.ATTRIBUTE) != 0) ok = m.attributes() && m.bind(t).attribute(h & 0x3FFFFFFF);
        else ok = m.treeNodes() && m.bind(t).node(h);
        return ok ? one(node) : SequenceIterator.EMPTY;
    }

    private static SequenceIterator one(Item item) {
        return new SequenceIterator() {
            private Item next = item;

            @Override
            public Item next() {
                Item i = next;
                next = null;
                return i;
            }
        };
    }

    private static SequenceIterator prepend(SequenceIterator first, SequenceIterator rest) {
        return new SequenceIterator() {
            private boolean firstDone;

            @Override
            public Item next() {
                if (!firstDone) {
                    Item i = first.next();
                    if (i != null) return i;
                    firstDone = true;
                }
                return rest.next();
            }
        };
    }

    private static SequenceIterator children(Tree t, int n, Match.Bound b, Run run) {
        int end = t.end[n];
        int[] ends = t.end;
        return new SequenceIterator() {
            private int c = n + 1;

            @Override
            public Item next() {
                while (c < end) {
                    int i = c;
                    c = ends[i];
                    run.tick();
                    if (b.node(i)) return NodeItem.of(t, i);
                }
                return null;
            }
        };
    }

    private static SequenceIterator range(Tree t, int from, int to, Match.Bound b, Run run) {
        return new SequenceIterator() {
            private int i = from;

            @Override
            public Item next() {
                while (i < to) {
                    int n = i++;
                    run.tick();
                    if (b.node(n)) return NodeItem.of(t, n);
                }
                return null;
            }
        };
    }

    private static SequenceIterator attributes(Tree t, int n, Match.Bound b, Run run) {
        if (t.kindOf(n) != Tree.ELEMENT) return SequenceIterator.EMPTY;
        int first = t.data[n];
        if (first < 0) return SequenceIterator.EMPTY;
        int[] owner = t.attrOwner;
        int count = t.attributes;
        return new SequenceIterator() {
            private int a = first;

            @Override
            public Item next() {
                while (a < count && owner[a] == n) {
                    int i = a++;
                    run.tick();
                    if (b.attribute(i)) return NodeItem.of(t, Tree.ATTRIBUTE | i);
                }
                return null;
            }
        };
    }

    /** The in-scope namespaces of element {@code e}: the nearest declaration of each prefix, then {@code xml}. */
    private static SequenceIterator namespaces(Tree t, int e, Match m, Run run) {
        List<NodeItem> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int x = e; x > 0 && t.kindOf(x) == Tree.ELEMENT; x = t.parent[x]) {
            run.tick();
            int d = t.firstNamespace(x);
            if (d < 0) continue;
            for (; d < t.namespaces && t.nsOwner[d] == x; d++) {
                String prefix = t.prefixString(t.nsPrefix[d]);
                if (!seen.add(prefix)) continue;
                NodeItem node = NodeItem.namespace(t, e, d);
                if (node.namespaceBinding().isEmpty()) continue;
                if (m.namespace(node)) out.add(node);
            }
        }
        NodeItem xml = NodeItem.namespace(t, e, NodeItem.XML_BINDING);
        if (m.namespace(xml)) out.add(xml);
        out.sort(NodeItem::compareOrder);
        run.chargeBuilt(32L * out.size());
        return Sequences.iterate(out);
    }

    private static SequenceIterator ancestors(Tree t, int start, Match.Bound b, Run run) {
        int[] parent = t.parent;
        return new SequenceIterator() {
            private int a = start;

            @Override
            public Item next() {
                while (a >= 0) {
                    int i = a;
                    a = i == 0 ? -1 : parent[i];
                    run.tick();
                    if (b.node(i)) return NodeItem.of(t, i);
                }
                return null;
            }
        };
    }

    private static SequenceIterator siblingsAfter(Tree t, int n, Match.Bound b, Run run) {
        int p = t.parent[n];
        int end = t.end[p];
        int[] ends = t.end;
        return new SequenceIterator() {
            private int c = ends[n];

            @Override
            public Item next() {
                while (c < end) {
                    int i = c;
                    c = ends[i];
                    run.tick();
                    if (b.node(i)) return NodeItem.of(t, i);
                }
                return null;
            }
        };
    }

    private static SequenceIterator siblingsBefore(Tree t, int n, Match.Bound b, Run run) {
        int p = t.parent[n];
        int[] found = new int[8];
        int k = 0;
        for (int c = p + 1; c < n; c = t.end[c]) {
            run.tick();
            if (b.node(c)) {
                if (k == found.length) {
                    run.chargeBuilt(4L * k);
                    found = java.util.Arrays.copyOf(found, k * 2);
                }
                found[k++] = c;
            }
        }
        int[] nodes = found;
        int count = k;
        return new SequenceIterator() {
            private int i = count - 1;

            @Override
            public Item next() { return i >= 0 ? NodeItem.of(t, nodes[i--]) : null; }
        };
    }

    /** The nodes before {@code n} that are not its ancestors, nearest first. */
    private static SequenceIterator preceding(Tree t, int n, Match.Bound b, Run run) {
        int[] parent = t.parent;
        return new SequenceIterator() {
            private int i = n - 1;
            private int ancestor = n == 0 ? -1 : parent[n];

            @Override
            public Item next() {
                while (i >= 0) {
                    int c = i--;
                    run.tick();
                    if (c == ancestor) {
                        ancestor = c == 0 ? -1 : parent[c];
                        continue;
                    }
                    if (b.node(c)) return NodeItem.of(t, c);
                }
                return null;
            }
        };
    }
}
