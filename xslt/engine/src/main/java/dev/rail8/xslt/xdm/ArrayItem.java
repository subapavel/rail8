package dev.rail8.xslt.xdm;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * An XDM array: members, each a sequence, at positions 0 to size - 1 here (1 to size in XPath). It is persistent, a
 * vector trie of 32-way nodes with a tail: reading or replacing a member and appending one cost a few steps whatever the
 * size; inserting or removing inside, and taking a part, build a new array.
 */
public final class ArrayItem implements FunctionItem {

    private static final int BITS = 5;
    private static final int WIDTH = 1 << BITS;
    private static final int MASK = WIDTH - 1;
    private static final Object[] NONE = new Object[0];

    /** The array with no member. */
    public static final ArrayItem EMPTY = new ArrayItem(0, BITS, NONE, NONE);

    private static final ItemType.FunctionTest SIGNATURE = new ItemType.FunctionTest(
            List.of(new SequenceType(new ItemType.Atomic(BuiltInType.INTEGER), Occurrence.ONE)), SequenceType.ANY);

    private final int size;
    private final int shift;
    private final Object[] root;
    private final Object[] tail;

    private ArrayItem(int size, int shift, Object[] root, Object[] tail) {
        this.size = size;
        this.shift = shift;
        this.root = root;
        this.tail = tail;
    }

    /** The array of {@code members}, in order. */
    public static ArrayItem of(List<? extends Sequence> members) {
        ArrayItem a = EMPTY;
        for (Sequence m : members) a = a.append(m);
        return a;
    }

    /**
     * The array of {@code members[from]} up to {@code to}, exclusive, in order: the trie the same members appended one by
     * one would give, built at once.
     */
    public static ArrayItem of(Sequence[] members, int from, int to) {
        int n = to - from;
        if (n == 0) return EMPTY;
        if (n <= WIDTH) return new ArrayItem(n, BITS, NONE, Arrays.copyOfRange(members, from, to, Object[].class));
        int inTrie = ((n - 1) >>> BITS) << BITS;
        Object[] tail = Arrays.copyOfRange(members, from + inTrie, to, Object[].class);
        int count = inTrie >>> BITS;
        Object[] level = new Object[count];
        for (int i = 0; i < count; i++) {
            level[i] = Arrays.copyOfRange(members, from + (i << BITS), from + ((i + 1) << BITS), Object[].class);
        }
        // the root holds up to 2^shift leaves; each level up groups the nodes below by 32
        int shift = BITS;
        while ((1L << shift) < count) shift += BITS;
        for (int l = 0; l < shift; l += BITS) {
            int parents = (count + WIDTH - 1) >>> BITS;
            Object[] up = new Object[parents];
            for (int p = 0; p < parents; p++) up[p] = Arrays.copyOfRange(level, p << BITS, Math.min(count, (p + 1) << BITS));
            level = up;
            count = parents;
        }
        return new ArrayItem(n, shift, (Object[]) level[0], tail);
    }

    /** The number of members. */
    public long size() { return size; }

    private int tailOffset() { return size < WIDTH ? 0 : ((size - 1) >>> BITS) << BITS; }

    /** The member at {@code index}, from 0; FOAY0001 when there is none. */
    public Sequence get(long index) {
        int i = check(index);
        return (Sequence) leaf(i)[i & MASK];
    }

    private int check(long index) {
        if (index < 0 || index >= size) {
            throw XdmError.of("FOAY0001", "array index " + (index + 1) + " is outside 1 to " + size);
        }
        return (int) index;
    }

    /** The leaf node that holds the member at {@code i}. */
    private Object[] leaf(int i) {
        if (i >= tailOffset()) return tail;
        Object[] node = root;
        for (int level = shift; level > 0; level -= BITS) node = (Object[]) node[(i >>> level) & MASK];
        return node;
    }

    /** This array with the member at {@code index} replaced by {@code member}; FOAY0001 when there is none. */
    public ArrayItem put(long index, Sequence member) {
        int i = check(index);
        if (i >= tailOffset()) {
            Object[] t = tail.clone();
            t[i & MASK] = member;
            return new ArrayItem(size, shift, root, t);
        }
        return new ArrayItem(size, shift, set(shift, root, i, member), tail);
    }

    private static Object[] set(int level, Object[] node, int i, Sequence member) {
        Object[] copy = node.clone();
        if (level == 0) {
            copy[i & MASK] = member;
        } else {
            int slot = (i >>> level) & MASK;
            copy[slot] = set(level - BITS, (Object[]) node[slot], i, member);
        }
        return copy;
    }

    /** This array with {@code member} after its last member. */
    public ArrayItem append(Sequence member) {
        if (size == Integer.MAX_VALUE) throw XdmError.of("FOAY0001", "the array is at its largest size");
        if (size - tailOffset() < WIDTH) {
            Object[] t = Arrays.copyOf(tail, tail.length + 1);
            t[tail.length] = member;
            return new ArrayItem(size + 1, shift, root, t);
        }
        // the full tail goes into the trie; the trie grows a level when its root is full
        Object[] newRoot;
        int newShift = shift;
        if ((size >>> BITS) > (1 << shift)) {
            newRoot = new Object[] {root, path(shift, tail)};
            newShift += BITS;
        } else {
            newRoot = pushTail(shift, root, tail);
        }
        return new ArrayItem(size + 1, newShift, newRoot, new Object[] {member});
    }

    private Object[] pushTail(int level, Object[] parent, Object[] tailNode) {
        int slot = ((size - 1) >>> level) & MASK;
        Object[] copy = Arrays.copyOf(parent, Math.max(parent.length, slot + 1));
        Object[] insert;
        if (level == BITS) {
            insert = tailNode;
        } else {
            Object[] child = slot < parent.length ? (Object[]) parent[slot] : null;
            insert = child != null ? pushTail(level - BITS, child, tailNode) : path(level - BITS, tailNode);
        }
        copy[slot] = insert;
        return copy;
    }

    private static Object[] path(int level, Object[] node) {
        return level == 0 ? node : new Object[] {path(level - BITS, node)};
    }

    /** The members from {@code from} to {@code to}, exclusive. */
    public ArrayItem slice(long from, long to) {
        Objects.checkFromToIndex(from, to, size);
        ArrayItem a = EMPTY;
        for (long i = from; i < to; i++) a = a.append(get(i));
        return a;
    }

    /** This array with {@code member} inserted at {@code index}, from 0 to the size. */
    public ArrayItem insert(long index, Sequence member) {
        Objects.checkIndex(index, size + 1L);
        ArrayItem a = slice(0, index).append(member);
        for (long i = index; i < size; i++) a = a.append(get(i));
        return a;
    }

    /** This array without the member at {@code index}; FOAY0001 when there is none. */
    public ArrayItem removeAt(long index) {
        check(index);
        ArrayItem a = slice(0, index);
        for (long i = index + 1; i < size; i++) a = a.append(get(i));
        return a;
    }

    /** The members, one by one, in order. */
    public java.util.Iterator<Sequence> members() {
        return new java.util.Iterator<>() {
            private int i;
            private Object[] leaf;

            @Override
            public boolean hasNext() { return i < size; }

            @Override
            public Sequence next() {
                if (i >= size) throw new java.util.NoSuchElementException();
                if ((i & MASK) == 0 || leaf == null) leaf = leaf(i);
                return (Sequence) leaf[i++ & MASK];
            }
        };
    }

    @Override
    public int arity() { return 1; }

    @Override
    public ItemType.FunctionTest signature() { return SIGNATURE; }
}
