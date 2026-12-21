package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.Code;
import dev.rail8.xslt.run.Collation;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.run.Values;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The keys of a package: its {@code xsl:key} declarations by name, and {@code fn:key}. A run builds the index of a key
 * over a tree on the first call that searches that tree: one walk over the tree's nodes in document order, each node the
 * key's patterns match giving its key values; a value then finds its nodes in one probe. The index lives as long as the
 * run. When the tree is one other runs read too (the input they share) and the key's values depend on nothing that may
 * differ between runs, the tree keeps the index once it is complete, and a later run with the same implicit timezone
 * takes it from there instead of building its own.
 *
 * <p>The walk is one unit of fuel per node, besides what the patterns and key specifiers cost; each distinct key value
 * is 64 bytes built plus two per character, each node it finds 8. A run that takes a kept index is charged the fuel and
 * the bytes its build was charged. A search is one unit of fuel per node it finds. The nodes of a single value, once
 * found, are kept for the rest of the run, 16 bytes built per node, so that searching the same value again builds
 * nothing.
 */
final class Keys {

    /** One {@code xsl:key} declaration: its pattern, and its key specifier, by {@code use} or by content. */
    record Decl(Pattern match, Code use, Inst body, int frame, int at) { }

    /**
     * A key: the declarations of one name, whether its values are composite, whether it has XSLT 1.0 behaviour, and
     * whether its values are the same in every run, so that its index of a tree other runs read may be kept for them.
     */
    static final class Key {
        final QName name;
        final List<Decl> decls = new ArrayList<>();
        boolean composite;
        boolean compat;
        boolean shared;
        /** The collation its string values are compared by. */
        Collation collation;

        Key(QName name) { this.name = name; }
    }

    final Map<QName, Key> byName = new HashMap<>();

    /**
     * The index of one key over one tree: each key value with the places of its nodes, in document order, a list starting
     * with its length, a place being {@link #position}; the implicit timezone its values were compared in; and the fuel
     * and bytes its build was charged. Once built it is not written to.
     */
    private static final class Index {
        final Map<Grouping.Key, long[]> nodes = new HashMap<>();
        final int zone;
        long fuel;
        long built;

        Index(int zone) { this.zone = zone; }
    }

    /** Marks an index being built, in the run's table, so that a key whose values search the same key and tree fails. */
    private static final Object BUILDING = new Object();

    /** {@code fn:key}: the nodes of the tree of {@code origin}, or under {@code top}, whose key values match {@code values}. */
    Sequence lookup(Ctx c, String lexical, Sequence values, NodeItem top, Map<String, String> namespaces, int at) {
        QName name;
        try {
            name = Names.eqName(lexical, namespaces, at, "XTDE1260");
        } catch (XdmError e) {
            throw XdmError.at("XTDE1260", e.getMessage(), at);
        }
        Key key = byName.get(name);
        if (key == null) throw XdmError.at("XTDE1260", "there is no key named " + name.lexical(), at);
        NodeItem origin = top;
        if (origin == null) {
            if (!(c.item instanceof NodeItem n)) throw XdmError.at("XTDE1270", "fn:key has no context node", at);
            origin = n;
        }
        NodeItem root = origin.root();
        if (root.kind() != NodeItem.DOCUMENT) throw XdmError.at("XTDE1270", "fn:key searches a tree with no document node", at);
        Tree t = root.tree();
        if (root.equals(top)) top = null;
        Index index = index(c, key, t, at);
        int zone = c.env.implicitZone();
        List<long[]> found = new ArrayList<>();
        if (key.composite) {
            List<AtomicValue> list = new ArrayList<>();
            for (SequenceIterator it = values.iterate(); ; ) {
                Item v = it.next();
                if (v == null) break;
                list.add(stringed((AtomicValue) v, false));
            }
            long[] hit = index.nodes.get(new Grouping.Key(list.toArray(new AtomicValue[0]), zone, key.collation));
            if (hit != null) found.add(hit);
        } else {
            for (SequenceIterator it = values.iterate(); ; ) {
                Item v = it.next();
                if (v == null) break;
                c.run.tick();
                AtomicValue a = stringed((AtomicValue) v, key.compat);
                long[] hit = index.nodes.get(new Grouping.Key(new AtomicValue[] {a}, zone, key.collation));
                if (hit != null) found.add(hit);
            }
        }
        if (found.size() == 1 && top == null) {
            long[] list = found.getFirst();
            c.run.charge(list[0]);
            XRun run = XCtx.of(c).run;
            if (run.keyFound == null) run.keyFound = new java.util.IdentityHashMap<>();
            Map<long[], Sequence> kept = run.keyFound;
            Sequence made = kept.get(list);
            if (made == null) {
                made = nodes(c, t, found, null);
                kept.put(list, made);
            }
            return made;
        }
        if (!found.isEmpty()) {
            long n = 0;
            for (long[] f : found) n += f[0];
            c.run.charge(n);
        }
        return nodes(c, t, found, top);
    }

    /**
     * The nodes of the lists {@code found}, in document order, without repeats; with {@code top}, those under it only. A
     * list is already in document order without repeats.
     */
    private static Sequence nodes(Ctx c, Tree t, List<long[]> found, NodeItem top) {
        if (found.isEmpty()) return Items.EMPTY;
        int n = 0;
        for (long[] f : found) n += (int) f[0];
        long[] order = new long[n];
        int k = 0;
        for (long[] f : found) {
            System.arraycopy(f, 1, order, k, (int) f[0]);
            k += (int) f[0];
        }
        c.run.chargeBuilt(16L * n);
        if (found.size() > 1) Arrays.sort(order);
        boolean subtree = top != null && (top.kind() == NodeItem.ELEMENT || top.kind() == NodeItem.DOCUMENT);
        int lo = subtree ? top.index() : 0;
        int hi = subtree ? t.end[lo] : 0;
        List<Item> out = new ArrayList<>(n);
        long last = -1;
        for (long p : order) {
            if (p == last) continue;
            last = p;
            if (subtree) {
                int i = (int) (p >>> 32);
                if (i < lo || i >= hi) continue;
            }
            NodeItem node = node(t, p);
            if (top != null && !subtree && !node.equals(top)) continue;
            out.add(node);
        }
        return Items.of(out);
    }

    /**
     * A node's place in document order, as one number: its element (or its own node index) in the high half, then 0 for
     * the node itself, 1 and up for its namespace nodes, 2³¹ and up for its attributes.
     */
    private static long position(NodeItem n) {
        int h = n.handle();
        long rank = (h & Tree.NAMESPACE) != 0 ? 1L + (h & 0x3FFFFFFF) : (h & Tree.ATTRIBUTE) != 0 ? (1L << 31) + (h & 0x3FFFFFFF) : 0;
        return ((long) n.index() << 32) | rank;
    }

    /** The node at place {@code p} of tree {@code t}. */
    private static NodeItem node(Tree t, long p) {
        int index = (int) (p >>> 32);
        long rank = p & 0xFFFFFFFFL;
        if (rank == 0) return NodeItem.of(t, index);
        if (rank >= 1L << 31) return NodeItem.of(t, Tree.ATTRIBUTE | (int) (rank - (1L << 31)));
        return NodeItem.namespace(t, index, (int) (rank - 1));
    }

    /**
     * The index of {@code key} over {@code t} for this run: the one the tree keeps for the runs that share it, when it
     * keeps one for the run's implicit timezone, or else built now when the run has none.
     */
    private static Index index(Ctx c, Key key, Tree t, int at) {
        XRun run = XCtx.of(c).run;
        List<Object> id = List.of(key, t);
        Object made = run.keyIndexes.get(id);
        if (made == BUILDING) throw XdmError.at("XTDE0640", "the values of key " + key.name.lexical() + " depend on the key itself", at);
        if (made != null) return (Index) made;
        boolean share = key.shared && c.run.shares(t);
        int zone = c.env.implicitZone();
        if (share && t.kept(key) instanceof Index kept && kept.zone == zone) {
            c.run.charge(kept.fuel);
            c.run.chargeBuilt(kept.built);
            run.keyIndexes.put(id, kept);
            return kept;
        }
        run.keyIndexes.put(id, BUILDING);
        try {
            long fuel = c.run.fuelSpent();
            long built = c.run.built();
            Index index = build(c, key, t, zone);
            index.fuel = c.run.fuelSpent() - fuel;
            index.built = c.run.built() - built;
            run.keyIndexes.put(id, index);
            if (share) t.keep(key, index);
            return index;
        } catch (RuntimeException | Error e) {
            run.keyIndexes.remove(id);
            throw e;
        }
    }

    private static Index build(Ctx c, Key key, Tree t, int zone) {
        Index index = new Index(zone);
        boolean attributes = false;
        boolean namespaces = false;
        int frame = 0;
        for (Decl d : key.decls) {
            int k = d.match.kind();
            attributes |= k < 0 || k == NodeItem.ATTRIBUTE;
            namespaces |= k < 0 || k == NodeItem.NAMESPACE;
            frame = Math.max(frame, d.frame);
        }
        Ctx f = new Ctx(c.run, c.env, new Sequence[frame]);
        f.xsl = XCtx.of(c).bare();
        c.run.chargeBuilt(64);
        for (int i = 0; i < t.nodes; i++) {
            c.run.tick();
            visit(c, key, index, f, NodeItem.of(t, i), zone);
            if (t.kindOf(i) != Tree.ELEMENT) continue;
            if (namespaces) {
                for (SequenceIterator ns = c.run.namespaceNodes(NodeItem.of(t, i)); ; ) {
                    Item n = ns.next();
                    if (n == null) break;
                    visit(c, key, index, f, (NodeItem) n, zone);
                }
            }
            if (attributes && t.data[i] >= 0) {
                for (int a = t.data[i]; a < t.attributes && t.attrOwner[a] == i; a++) {
                    c.run.tick();
                    visit(c, key, index, f, NodeItem.of(t, Tree.ATTRIBUTE | a), zone);
                }
            }
        }
        return index;
    }

    /** Adds {@code n} to the index under each of its key values, when a declaration of the key matches it. */
    private static void visit(Ctx c, Key key, Index index, Ctx f, NodeItem n, int zone) {
        int kind = n.kind();
        long place = -1;
        for (Decl d : key.decls) {
            int k = d.match.kind();
            if (k >= 0 && k != kind) continue;
            f.current = n;
            if (!d.match.matches(f, n)) continue;
            f.item = n;
            f.current = n;
            f.pos = 1;
            f.size = 1;
            if (place < 0) place = position(n);
            SequenceIterator values = Values.atomize(d.use != null ? d.use.iterate(f) : d.body.iterate(f), d.at);
            if (key.composite) {
                List<AtomicValue> list = new ArrayList<>();
                for (Item v; (v = values.next()) != null; ) list.add(stringed((AtomicValue) v, false));
                add(c, index, new Grouping.Key(list.toArray(new AtomicValue[0]), zone, key.collation), place);
                continue;
            }
            for (Item v; (v = values.next()) != null; ) {
                c.run.tick();
                AtomicValue a = stringed((AtomicValue) v, key.compat);
                if (!Values.isNaN(a)) add(c, index, new Grouping.Key(new AtomicValue[] {a}, zone, key.collation), place);
            }
        }
    }

    /** Appends {@code place} to the nodes of {@code k}, unless it is the last there already. */
    private static void add(Ctx c, Index index, Grouping.Key k, long place) {
        long[] list = index.nodes.get(k);
        if (list == null) {
            long chars = 0;
            for (AtomicValue v : k.values) chars += v instanceof StringValue s ? s.value().length() : 0;
            c.run.chargeBuilt(64 + 2 * chars);
            index.nodes.put(k, new long[] {1, place, 0, 0});
            return;
        }
        int size = (int) list[0];
        if (list[size] == place) return;
        if (size + 1 == list.length) {
            c.run.chargeBuilt(8L * list.length);
            list = Arrays.copyOf(list, list.length * 2);
            index.nodes.put(k, list);
        }
        list[size + 1] = place;
        list[0] = size + 1;
    }

    /** {@code v} with an untyped value as a string, and with XSLT 1.0 behaviour every value as a string. */
    private static AtomicValue stringed(AtomicValue v, boolean compat) {
        if (compat || v.type() == BuiltInType.UNTYPED_ATOMIC) return v instanceof StringValue s && s.type() == BuiltInType.STRING ? v : StringValue.of(v.stringValue());
        return v;
    }
}
