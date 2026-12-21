package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.Code;
import dev.rail8.xslt.run.Collation;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.run.Values;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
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
 * {@code xsl:for-each-group}: the population is read and held, split into groups by grouping key or by pattern, the
 * groups put in sorted order when the instruction has {@code xsl:sort} children, and the body run once per group with
 * the group's first item as the context item and the group as the current group. Grouping keys are compared as
 * {@code fn:deep-equal} compares them, strings by the collation of the {@code collation} attribute or else by the
 * default collation in scope; a hash table finds the group of a key in one probe.
 *
 * <p>Each item of the population is one unit of fuel, and each key it gives one more; each place an item takes in a
 * group is 16 bytes built, each group 64.
 */
final class Grouping extends Inst {

    /** How the population is split. */
    static final int BY = 0, ADJACENT = 1, STARTING = 2, ENDING = 3;

    final Code select;
    final int how;
    /** The grouping key expression, for {@link #BY} and {@link #ADJACENT}. */
    final Code key;
    /** The pattern, for {@link #STARTING} and {@link #ENDING}: matched in the instruction's frame, its variables in scope. */
    final Pattern pattern;
    final boolean composite;
    /** The {@code collation} attribute value template, or null for {@link #fixed}; {@code base} resolves it. */
    final Code collation;
    /** The collation, unless {@link #collation} gives it at the run. */
    final Collation fixed;
    final String base;
    /** The order of the groups, or null for the order of first appearance. */
    final Sort sort;
    final Inst body;

    Grouping(int at, Code select, int how, Code key, Pattern pattern, boolean composite, Code collation,
             Collation fixed, String base, Sort sort, Inst body) {
        super(at);
        this.select = select;
        this.how = how;
        this.key = key;
        this.pattern = pattern;
        this.composite = composite;
        this.collation = collation;
        this.fixed = fixed;
        this.base = base;
        this.sort = sort;
        this.body = body;
    }

    /** A group: its items, in population order, and its grouping key, or null when it has none. */
    private record Group(Sequence items, Sequence key) { }

    @Override
    void push(Ctx c, Emit out) {
        Collation k = collation == null ? fixed : Sort.collation(Avt.string(collation, c), base, "XTDE1110", at);
        Sequence held = c.hold(select.iterate(c));
        int n = (int) held.count();
        Item[] population = new Item[n];
        SequenceIterator it = held.iterate();
        for (int i = 0; i < n; i++) population[i] = it.next();
        List<Group> groups = switch (how) {
            case BY -> byKey(c, population, k);
            case ADJACENT -> adjacent(c, population, k);
            default -> byPattern(c, population);
        };
        int count = groups.size();
        c.run.chargeBuilt(64L * count);
        XCtx x = XCtx.of(c);
        int[] order = null;
        if (sort != null) {
            order = sort.order(c, count, (f, i) -> {
                Group g = groups.get(i);
                f.item = g.items.first();
                f.current = f.item;
                f.pos = i + 1;
                f.size = count;
                f.xsl = x.with(new XCtx.Group(g.items, g.key));
            });
        }
        Ctx f = c.focus();
        for (int j = 0; j < count; j++) {
            Group g = groups.get(order == null ? j : order[j]);
            c.run.tick();
            f.item = g.items.first();
            f.current = f.item;
            f.pos = j + 1;
            f.size = count;
            f.xsl = new XCtx(x.run, null, x.mode, x.tunnel, new XCtx.Group(g.items, g.key), x.state);
            body.push(f, out);
        }
    }

    /** The groups of {@code group-by}: a group per distinct key, in order of first appearance; an item in each of its keys'. */
    private List<Group> byKey(Ctx c, Item[] population, Collation collation) {
        int n = population.length;
        int zone = c.env.implicitZone();
        Map<Key, Members> index = new HashMap<>();
        List<Members> made = new ArrayList<>();
        Ctx f = focus(c, n);
        for (int i = 0; i < n; i++) {
            set(f, population, i);
            c.run.tick();
            SequenceIterator values = Values.atomize(key.iterate(f), key.at);
            if (composite) {
                add(index, made, new Key(list(values), zone, collation), i, c);
                continue;
            }
            for (Item v; (v = values.next()) != null; ) {
                c.run.tick();
                add(index, made, new Key(new AtomicValue[] {stringed(v)}, zone, collation), i, c);
            }
        }
        List<Group> out = new ArrayList<>(made.size());
        for (Members m : made) {
            Item[] items = new Item[m.size];
            for (int k = 0; k < m.size; k++) items[k] = population[m.indexes[k]];
            out.add(new Group(Items.wrap(items, 0, items.length), m.key.value()));
        }
        return out;
    }

    /** The items of one group of {@code group-by} as it is made: their indexes in the population. */
    private static final class Members {
        final Key key;
        int[] indexes = new int[4];
        int size;

        Members(Key key) { this.key = key; }
    }

    private static void add(Map<Key, Members> index, List<Members> made, Key k, int i, Ctx c) {
        Members m = index.get(k);
        if (m == null) {
            m = new Members(k);
            index.put(k, m);
            made.add(m);
        } else if (m.indexes[m.size - 1] == i) {
            return;
        }
        if (m.size == m.indexes.length) m.indexes = Arrays.copyOf(m.indexes, m.size * 2);
        m.indexes[m.size++] = i;
        c.run.chargeBuilt(16);
    }

    /** The groups of {@code group-adjacent}: runs of items whose keys are equal. */
    private List<Group> adjacent(Ctx c, Item[] population, Collation collation) {
        int n = population.length;
        int zone = c.env.implicitZone();
        List<Group> out = new ArrayList<>();
        Ctx f = focus(c, n);
        Key previous = null;
        Key first = null;
        int start = 0;
        for (int i = 0; i < n; i++) {
            set(f, population, i);
            c.run.tick();
            SequenceIterator values = Values.atomize(key.iterate(f), key.at);
            Key k;
            if (composite) {
                k = new Key(list(values), zone, collation);
            } else {
                Item v = values.next();
                if (v == null || values.next() != null) {
                    throw XdmError.at("XTTE1100", "the group-adjacent key of an item is " + (v == null ? "empty" : "more than one value"), key.at);
                }
                k = new Key(new AtomicValue[] {stringed(v)}, zone, collation);
            }
            if (previous == null) {
                first = k;
            } else if (!previous.equals(k)) {
                out.add(new Group(Items.wrap(population, start, i), first.value()));
                start = i;
                first = k;
            }
            previous = k;
        }
        if (n > 0) out.add(new Group(Items.wrap(population, start, n), first.value()));
        c.run.chargeBuilt(16L * n);
        return out;
    }

    /** The groups of {@code group-starting-with} and {@code group-ending-with}: runs of items cut where the pattern matches. */
    private List<Group> byPattern(Ctx c, Item[] population) {
        int n = population.length;
        List<Group> out = new ArrayList<>();
        Ctx pc = c.focus();
        int start = 0;
        for (int i = 0; i < n; i++) {
            c.run.tick();
            boolean cut = how == STARTING ? i > 0 && pattern.matches(pc, population[i]) : pattern.matches(pc, population[i]);
            if (how == STARTING && cut) {
                out.add(new Group(Items.wrap(population, start, i), null));
                start = i;
            } else if (how == ENDING && cut) {
                out.add(new Group(Items.wrap(population, start, i + 1), null));
                start = i + 1;
            }
        }
        if (start < n) out.add(new Group(Items.wrap(population, start, n), null));
        c.run.chargeBuilt(16L * n);
        return out;
    }

    private static Ctx focus(Ctx c, int n) {
        Ctx f = c.focus();
        f.size = n;
        return f;
    }

    private static void set(Ctx f, Item[] population, int i) {
        f.item = population[i];
        f.current = population[i];
        f.pos = i + 1;
    }

    /** {@code v}, an atomic value, with an untyped value cast to a string. */
    private static AtomicValue stringed(Item v) {
        AtomicValue a = (AtomicValue) v;
        return a.type() == BuiltInType.UNTYPED_ATOMIC ? StringValue.of(a.stringValue()) : a;
    }

    private static AtomicValue[] list(SequenceIterator values) {
        List<AtomicValue> l = new ArrayList<>();
        for (Item v; (v = values.next()) != null; ) l.add(stringed(v));
        return l.toArray(new AtomicValue[0]);
    }

    /**
     * A grouping key: atomic values, one unless the key is composite, equal as {@code fn:deep-equal} sees them with the
     * collation {@code collation}.
     */
    static final class Key {
        final AtomicValue[] values;
        final int zone;
        final Collation collation;
        final int hash;

        Key(AtomicValue[] values, int zone, Collation collation) {
            this.values = values;
            this.zone = zone;
            this.collation = collation;
            int h = values.length;
            for (AtomicValue v : values) h = h * 31 + (v instanceof StringValue s ? collation.fold(s.value()).hashCode() : Values.eqHash(v, zone));
            this.hash = h;
        }

        /** The key as the current grouping key gives it. */
        Sequence value() { return values.length == 1 ? values[0] : Items.of(values); }

        @Override public int hashCode() { return hash; }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Key k) || k.hash != hash || k.values.length != values.length) return false;
            for (int i = 0; i < values.length; i++) if (!Values.equalValues(values[i], k.values[i], zone, collation)) return false;
            return true;
        }
    }
}
