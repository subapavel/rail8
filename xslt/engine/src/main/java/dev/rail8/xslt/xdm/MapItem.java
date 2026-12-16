package dev.rail8.xslt.xdm;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.function.BiConsumer;

/**
 * An XDM map: atomic keys, each the same key as no other (F&O op:same-key), to sequences. It is persistent: an update
 * gives a new map that shares all it did not change with the old one, in a compressed hash trie of 32-way nodes. Its
 * entries have no order; reading them goes in the trie's order, the same for the same keys inserted in the same order.
 */
public final class MapItem implements FunctionItem {

    /** The map with no entry. */
    public static final MapItem EMPTY = new MapItem(BitmapNode.EMPTY, 0);

    private static final ItemType.FunctionTest SIGNATURE = new ItemType.FunctionTest(
            java.util.List.of(new SequenceType(new ItemType.Atomic(BuiltInType.ANY_ATOMIC_TYPE), Occurrence.ONE)), SequenceType.ANY);

    private final Node root;
    private final long size;

    private MapItem(Node root, long size) {
        this.root = root;
        this.size = size;
    }

    /**
     * The map of {@code keys[from]} to {@code values[from]} up to {@code to}, exclusive, whose keys are known to be no two
     * the same key. It has the shape the same entries put one by one in that order would give, built at once.
     */
    public static MapItem ofDistinct(AtomicValue[] keys, Sequence[] values, int from, int to) {
        int n = to - from;
        if (n == 0) return EMPTY;
        int[] hashes = new int[n];
        int[] order = new int[n];
        for (int i = 0; i < n; i++) {
            hashes[i] = hash(keys[from + i]);
            order[i] = from + i;
        }
        return new MapItem(build(keys, values, hashes, from, order, 0, n, 0, new int[n]), n);
    }

    /**
     * The node of the entries {@code order[lo]} to {@code order[hi]}, exclusive, whose hashes agree below {@code shift}:
     * one with one slot per entry where an entry is alone in its slot and a child node where more share it.
     */
    private static Node build(AtomicValue[] keys, Sequence[] values, int[] hashes, int base, int[] order, int lo, int hi,
                              int shift, int[] scratch) {
        if (shift >= 32) {
            AtomicValue[] k = new AtomicValue[hi - lo];
            Sequence[] v = new Sequence[hi - lo];
            for (int i = lo; i < hi; i++) {
                k[i - lo] = keys[order[i]];
                v[i - lo] = values[order[i]];
            }
            return new CollisionNode(k, v);
        }
        int seen = 0;
        int shared = 0;
        for (int i = lo; i < hi; i++) {
            int bit = 1 << ((hashes[order[i] - base] >>> shift) & 31);
            if ((seen & bit) != 0) shared |= bit;
            seen |= bit;
        }
        int dataMap = seen & ~shared;
        int entries = Integer.bitCount(dataMap);
        int children = Integer.bitCount(shared);
        Object[] a = new Object[2 * entries + children];
        if (shared == 0) {
            for (int i = lo; i < hi; i++) {
                int bit = 1 << ((hashes[order[i] - base] >>> shift) & 31);
                int at = 2 * Integer.bitCount(dataMap & (bit - 1));
                a[at] = keys[order[i]];
                a[at + 1] = values[order[i]];
            }
            return new BitmapNode(dataMap, 0, a);
        }
        // the entries that share a slot gathered by slot, each group in the order it came in
        int[] start = new int[33];
        for (int i = lo; i < hi; i++) {
            int slot = (hashes[order[i] - base] >>> shift) & 31;
            if ((shared & (1 << slot)) != 0) start[slot + 1]++;
        }
        for (int s = 0; s < 32; s++) start[s + 1] += start[s];
        int[] next = start.clone();
        for (int i = lo; i < hi; i++) {
            int slot = (hashes[order[i] - base] >>> shift) & 31;
            int bit = 1 << slot;
            if ((shared & bit) != 0) {
                scratch[lo + next[slot]++] = order[i];
            } else {
                int at = 2 * Integer.bitCount(dataMap & (bit - 1));
                a[at] = keys[order[i]];
                a[at + 1] = values[order[i]];
            }
        }
        int grouped = start[32];
        System.arraycopy(scratch, lo, order, lo, grouped);
        for (int s = 0; s < 32; s++) {
            int bit = 1 << s;
            if ((shared & bit) == 0) continue;
            Node child = build(keys, values, hashes, base, order, lo + start[s], lo + start[s + 1], shift + 5, scratch);
            a[a.length - 1 - Integer.bitCount(shared & (bit - 1))] = child;
        }
        return new BitmapNode(dataMap, shared, a);
    }

    /** The number of entries. */
    public long size() { return size; }

    /** The value of the entry whose key is the same key as {@code key}, or null when there is none. */
    public Sequence get(AtomicValue key) { return root.find(key, hash(key), 0); }

    public boolean contains(AtomicValue key) { return get(key) != null; }

    /** This map with {@code key} mapped to {@code value}, an entry with the same key replaced, its key with it. */
    public MapItem put(AtomicValue key, Sequence value) {
        boolean[] added = new boolean[1];
        Node n = root.put(key, value, hash(key), 0, added);
        return n == root ? this : new MapItem(n, added[0] ? size + 1 : size);
    }

    /** This map without the entry whose key is the same key as {@code key}. */
    public MapItem remove(AtomicValue key) {
        Node n = root.remove(key, hash(key), 0);
        if (n == root) return this;
        return n == null ? EMPTY : new MapItem(n, size - 1);
    }

    /** Calls {@code action} with each entry's key and value. */
    public void forEach(BiConsumer<AtomicValue, Sequence> action) { root.forEach(action); }

    /** The keys, one by one, in the trie's order. */
    public SequenceIterator keys() {
        return new SequenceIterator() {
            private final ArrayDeque<Node> nodes = new ArrayDeque<>();
            private Node node = root;
            private int entry;

            @Override
            public Item next() {
                while (node != null) {
                    if (entry < node.entries()) return node.key(entry++);
                    for (int i = node.nodes() - 1; i >= 0; i--) nodes.push(node.node(i));
                    node = nodes.poll();
                    entry = 0;
                }
                return null;
            }
        };
    }

    /** A spread hash of {@code key}: the low bits pick the first level's slot. */
    private static int hash(AtomicValue key) {
        int h = key.keyHash();
        return h ^ (h >>> 16);
    }

    @Override
    public int arity() { return 1; }

    @Override
    public ItemType.FunctionTest signature() { return SIGNATURE; }

    /** A node of the trie. */
    private abstract static sealed class Node permits BitmapNode, CollisionNode {

        abstract Sequence find(AtomicValue key, int hash, int shift);

        /** The node with the entry put; {@code added[0]} set when the key was new. This node when nothing changed. */
        abstract Node put(AtomicValue key, Sequence value, int hash, int shift, boolean[] added);

        /** The node without the entry; this node when it had none, null when nothing is left. */
        abstract Node remove(AtomicValue key, int hash, int shift);

        abstract void forEach(BiConsumer<AtomicValue, Sequence> action);

        /** The number of entries held in this node itself, and each by index. */
        abstract int entries();

        abstract AtomicValue key(int i);

        abstract Sequence value(int i);

        /** The number of child nodes, and each by index. */
        abstract int nodes();

        abstract Node node(int i);
    }

    /**
     * A node of up to 32 slots, each empty, an entry or a child node: two bitmaps say which. The entries come first in
     * {@code a}, as key and value; the child nodes last, in reverse slot order.
     */
    private static final class BitmapNode extends Node {

        static final BitmapNode EMPTY = new BitmapNode(0, 0, new Object[0]);

        final int dataMap;
        final int nodeMap;
        final Object[] a;

        BitmapNode(int dataMap, int nodeMap, Object[] a) {
            this.dataMap = dataMap;
            this.nodeMap = nodeMap;
            this.a = a;
        }

        private static int index(int map, int bit) { return Integer.bitCount(map & (bit - 1)); }

        private Node child(int bit) { return (Node) a[a.length - 1 - index(nodeMap, bit)]; }

        @Override
        Sequence find(AtomicValue key, int hash, int shift) {
            int bit = 1 << ((hash >>> shift) & 31);
            if ((dataMap & bit) != 0) {
                int i = 2 * index(dataMap, bit);
                return ((AtomicValue) a[i]).sameKey(key) ? (Sequence) a[i + 1] : null;
            }
            return (nodeMap & bit) != 0 ? child(bit).find(key, hash, shift + 5) : null;
        }

        @Override
        Node put(AtomicValue key, Sequence value, int hash, int shift, boolean[] added) {
            int bit = 1 << ((hash >>> shift) & 31);
            if ((dataMap & bit) != 0) {
                int i = 2 * index(dataMap, bit);
                AtomicValue k = (AtomicValue) a[i];
                if (k.sameKey(key)) {
                    if (k == key && a[i + 1] == value) return this;
                    Object[] copy = a.clone();
                    copy[i] = key;
                    copy[i + 1] = value;
                    return new BitmapNode(dataMap, nodeMap, copy);
                }
                added[0] = true;
                Node sub = pair(k, (Sequence) a[i + 1], MapItem.hash(k), key, value, hash, shift + 5);
                // the entry at i moves down into a new child at the same slot
                Object[] copy = new Object[a.length - 1];
                System.arraycopy(a, 0, copy, 0, i);
                int at = a.length - 2 - index(nodeMap, bit);
                System.arraycopy(a, i + 2, copy, i, at - i);
                copy[at] = sub;
                System.arraycopy(a, at + 2, copy, at + 1, a.length - at - 2);
                return new BitmapNode(dataMap ^ bit, nodeMap | bit, copy);
            }
            if ((nodeMap & bit) != 0) {
                Node sub = child(bit);
                Node changed = sub.put(key, value, hash, shift + 5, added);
                if (changed == sub) return this;
                Object[] copy = a.clone();
                copy[a.length - 1 - index(nodeMap, bit)] = changed;
                return new BitmapNode(dataMap, nodeMap, copy);
            }
            added[0] = true;
            int i = 2 * index(dataMap, bit);
            Object[] copy = new Object[a.length + 2];
            System.arraycopy(a, 0, copy, 0, i);
            copy[i] = key;
            copy[i + 1] = value;
            System.arraycopy(a, i, copy, i + 2, a.length - i);
            return new BitmapNode(dataMap | bit, nodeMap, copy);
        }

        /** A node holding two entries whose hashes agree below {@code shift}. */
        private static Node pair(AtomicValue k1, Sequence v1, int h1, AtomicValue k2, Sequence v2, int h2, int shift) {
            if (shift >= 32) return new CollisionNode(new AtomicValue[] {k1, k2}, new Sequence[] {v1, v2});
            int b1 = 1 << ((h1 >>> shift) & 31);
            int b2 = 1 << ((h2 >>> shift) & 31);
            if (b1 == b2) return new BitmapNode(0, b1, new Object[] {pair(k1, v1, h1, k2, v2, h2, shift + 5)});
            return Integer.compareUnsigned(b1, b2) < 0
                    ? new BitmapNode(b1 | b2, 0, new Object[] {k1, v1, k2, v2})
                    : new BitmapNode(b1 | b2, 0, new Object[] {k2, v2, k1, v1});
        }

        @Override
        Node remove(AtomicValue key, int hash, int shift) {
            int bit = 1 << ((hash >>> shift) & 31);
            if ((dataMap & bit) != 0) {
                int i = 2 * index(dataMap, bit);
                if (!((AtomicValue) a[i]).sameKey(key)) return this;
                if (a.length == 2) return null;
                Object[] copy = new Object[a.length - 2];
                System.arraycopy(a, 0, copy, 0, i);
                System.arraycopy(a, i + 2, copy, i, a.length - i - 2);
                return new BitmapNode(dataMap ^ bit, nodeMap, copy);
            }
            if ((nodeMap & bit) == 0) return this;
            Node sub = child(bit);
            Node changed = sub.remove(key, hash, shift + 5);
            if (changed == sub) return this;
            int at = a.length - 1 - index(nodeMap, bit);
            if (changed != null && !(changed.nodes() == 0 && changed.entries() == 1)) {
                Object[] copy = a.clone();
                copy[at] = changed;
                return new BitmapNode(dataMap, nodeMap, copy);
            }
            if (changed == null) {
                if (a.length == 1) return null;
                Object[] copy = new Object[a.length - 1];
                System.arraycopy(a, 0, copy, 0, at);
                System.arraycopy(a, at + 1, copy, at, a.length - at - 1);
                return new BitmapNode(dataMap, nodeMap ^ bit, copy);
            }
            // a child left with one entry: the entry moves up into this node's slot
            if (a.length == 1 && shift > 0) return changed;
            int i = 2 * index(dataMap, bit);
            Object[] copy = new Object[a.length + 1];
            System.arraycopy(a, 0, copy, 0, i);
            copy[i] = changed.key(0);
            copy[i + 1] = changed.value(0);
            System.arraycopy(a, i, copy, i + 2, at - i);
            System.arraycopy(a, at + 1, copy, at + 2, a.length - at - 1);
            return new BitmapNode(dataMap | bit, nodeMap ^ bit, copy);
        }

        @Override
        void forEach(BiConsumer<AtomicValue, Sequence> action) {
            int entries = Integer.bitCount(dataMap);
            for (int i = 0; i < entries; i++) action.accept((AtomicValue) a[2 * i], (Sequence) a[2 * i + 1]);
            for (int i = 2 * entries; i < a.length; i++) ((Node) a[i]).forEach(action);
        }

        @Override
        int entries() { return Integer.bitCount(dataMap); }

        @Override
        AtomicValue key(int i) { return (AtomicValue) a[2 * i]; }

        @Override
        Sequence value(int i) { return (Sequence) a[2 * i + 1]; }

        @Override
        int nodes() { return Integer.bitCount(nodeMap); }

        @Override
        Node node(int i) { return (Node) a[a.length - 1 - i]; }
    }

    /** The entries whose 32-bit hashes are all equal, in a list. */
    private static final class CollisionNode extends Node {

        final AtomicValue[] keys;
        final Sequence[] values;

        CollisionNode(AtomicValue[] keys, Sequence[] values) {
            this.keys = keys;
            this.values = values;
        }

        private int indexOf(AtomicValue key) {
            for (int i = 0; i < keys.length; i++) if (keys[i].sameKey(key)) return i;
            return -1;
        }

        @Override
        Sequence find(AtomicValue key, int hash, int shift) {
            int i = indexOf(key);
            return i < 0 ? null : values[i];
        }

        @Override
        Node put(AtomicValue key, Sequence value, int hash, int shift, boolean[] added) {
            int i = indexOf(key);
            if (i >= 0) {
                if (keys[i] == key && values[i] == value) return this;
                AtomicValue[] k = keys.clone();
                Sequence[] v = values.clone();
                k[i] = key;
                v[i] = value;
                return new CollisionNode(k, v);
            }
            added[0] = true;
            AtomicValue[] k = Arrays.copyOf(keys, keys.length + 1);
            Sequence[] v = Arrays.copyOf(values, values.length + 1);
            k[keys.length] = key;
            v[values.length] = value;
            return new CollisionNode(k, v);
        }

        @Override
        Node remove(AtomicValue key, int hash, int shift) {
            int i = indexOf(key);
            if (i < 0) return this;
            AtomicValue[] k = new AtomicValue[keys.length - 1];
            Sequence[] v = new Sequence[values.length - 1];
            System.arraycopy(keys, 0, k, 0, i);
            System.arraycopy(keys, i + 1, k, i, k.length - i);
            System.arraycopy(values, 0, v, 0, i);
            System.arraycopy(values, i + 1, v, i, v.length - i);
            return new CollisionNode(k, v);
        }

        @Override
        void forEach(BiConsumer<AtomicValue, Sequence> action) {
            for (int i = 0; i < keys.length; i++) action.accept(keys[i], values[i]);
        }

        @Override
        int entries() { return keys.length; }

        @Override
        AtomicValue key(int i) { return keys[i]; }

        @Override
        Sequence value(int i) { return values[i]; }

        @Override
        int nodes() { return 0; }

        @Override
        Node node(int i) { throw new IndexOutOfBoundsException(i); }
    }
}
