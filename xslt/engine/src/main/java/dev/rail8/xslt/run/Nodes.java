package dev.rail8.xslt.run;

import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** Document order and deep equality of nodes. */
final class Nodes {

    private Nodes() { }

    /**
     * The items {@code it} gives in document order without duplicates, when they are all nodes; when they are all
     * atomic values or functions, as they came; XPTY0018 when they mix nodes with others.
     */
    static Sequence sorted(SequenceIterator it, Ctx c, int at) {
        Sequence held = c.hold(it);
        long n = held.count();
        if (n < 2) {
            return held;
        }
        Item[] items = new Item[(int) n];
        SequenceIterator r = held.iterate();
        boolean nodes = false;
        boolean others = false;
        for (int i = 0; i < n; i++) {
            Item x = r.next();
            items[i] = x;
            if (x instanceof NodeItem) nodes = true;
            else others = true;
        }
        if (nodes && others) throw Errors.type("XPTY0018", "the last step of a path gives both nodes and other items", at);
        if (others) return held;
        return sortNodes(items, c);
    }

    /** {@code items}, all nodes, sorted into document order and without duplicates. */
    static Sequence sortNodes(Item[] items, Ctx c) {
        int n = items.length;
        boolean ordered = true;
        for (int i = 1; i < n && ordered; i++) ordered = ((NodeItem) items[i - 1]).compareOrder((NodeItem) items[i]) < 0;
        if (ordered) return Items.wrap(items, 0, n);
        c.run.charge(n * (long) (32 - Integer.numberOfLeadingZeros(n)));
        Arrays.sort(items, (a, b) -> ((NodeItem) a).compareOrder((NodeItem) b));
        int k = 1;
        for (int i = 1; i < n; i++) if (!items[i].equals(items[k - 1])) items[k++] = items[i];
        return Items.wrap(items, 0, k);
    }

    /** Whether two nodes are deep-equal (F&O 3.1 §14.2.1), their strings compared under the collation {@code k}. */
    static boolean deepEqual(NodeItem a, NodeItem b, Collation k, Ctx c) {
        c.run.tick();
        int kind = a.kind();
        if (kind != b.kind()) return false;
        return switch (kind) {
            case NodeItem.DOCUMENT -> sameChildren(a, b, k, c);
            case NodeItem.ELEMENT -> Objects.equals(a.name(), b.name()) && sameAttributes(a, b, k) && sameChildren(a, b, k, c);
            case NodeItem.ATTRIBUTE, NodeItem.PI, NodeItem.NAMESPACE -> Objects.equals(name(a), name(b)) && k.equal(a.stringValue(), b.stringValue());
            default -> k.equal(a.stringValue(), b.stringValue());
        };
    }

    private static Object name(NodeItem n) {
        return n.kind() == NodeItem.NAMESPACE ? n.namespacePrefix() : n.name();
    }

    private static boolean sameAttributes(NodeItem a, NodeItem b, Collation k) {
        List<NodeItem> x = attributes(a);
        List<NodeItem> y = attributes(b);
        if (x.size() != y.size()) return false;
        outer:
        for (NodeItem i : x) {
            QName name = i.name();
            for (NodeItem j : y) {
                if (name.equals(j.name())) {
                    if (!k.equal(i.stringValue(), j.stringValue())) return false;
                    continue outer;
                }
            }
            return false;
        }
        return true;
    }

    private static List<NodeItem> attributes(NodeItem e) {
        Tree t = e.tree();
        int n = e.index();
        List<NodeItem> out = new ArrayList<>();
        int a = t.data[n];
        if (a < 0) return out;
        for (; a < t.attributes && t.attrOwner[a] == n; a++) out.add(NodeItem.of(t, Tree.ATTRIBUTE | a));
        return out;
    }

    /** The children that deep-equal compares: without comments and processing instructions. */
    private static List<NodeItem> children(NodeItem p) {
        Tree t = p.tree();
        int n = p.index();
        List<NodeItem> out = new ArrayList<>();
        for (int x = n + 1; x < t.end[n]; x = t.end[x]) {
            int k = t.kindOf(x);
            if (k == Tree.ELEMENT || k == Tree.TEXT) out.add(NodeItem.of(t, x));
        }
        return out;
    }

    private static boolean sameChildren(NodeItem a, NodeItem b, Collation k, Ctx c) {
        List<NodeItem> x = children(a);
        List<NodeItem> y = children(b);
        if (x.size() != y.size()) return false;
        for (int i = 0; i < x.size(); i++) if (!deepEqual(x.get(i), y.get(i), k, c)) return false;
        return true;
    }
}
