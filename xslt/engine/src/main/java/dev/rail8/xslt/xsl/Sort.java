package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.Code;
import dev.rail8.xslt.run.Collation;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.run.Values;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.Compatibility;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.FloatValue;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;

/**
 * A sort key specification compiled: the {@code xsl:sort} elements of an instruction, and the sort they define. Each
 * item's sort key values are computed once; the items are then ordered by a stable merge sort, so equal items keep the
 * order they came in, whatever the {@code stable} attribute says. Strings compare by the collation of the
 * {@code collation} attribute, or else by the default collation in scope; the engine has no collation for a language or
 * a case order, so {@code lang} and {@code case-order} are checked and otherwise leave the collation as it is, as XSLT
 * lets a processor do for a language it does not support.
 *
 * <p>The run is charged one unit of fuel per item and key besides what evaluating the keys costs, and
 * {@code n·⌈log₂ n⌉} units for the comparisons; the held items, their keys and the order are built bytes.
 */
final class Sort {

    /**
     * One {@code xsl:sort}: its key, by {@code select} or by its content, and its attribute value templates, each null
     * when absent; the collation is {@code fixed} unless the {@code collation} template, resolved against {@code base},
     * is given; {@code compat} is XSLT 1.0 behaviour.
     */
    record Key(Code select, Inst body, Code order, Code dataType, Code caseOrder, Code lang, Code collation,
               Collation fixed, String base, boolean compat, int at) { }

    /** Sets the focus of {@code f} on the {@code i}th of the items being sorted. */
    interface Focus {
        void set(Ctx f, int i);
    }

    final Key[] keys;
    /** The {@code stable} attribute of the first {@code xsl:sort}, or null: its value is checked, the sort is stable. */
    final Code stable;

    Sort(Key[] keys, Code stable) {
        this.keys = keys;
        this.stable = stable;
    }

    /** The items of {@code s} in sorted order, held; each key is evaluated with the item as its focus. */
    Sequence sort(Ctx c, Sequence s) {
        Sequence held = c.hold(s);
        int n = (int) held.count();
        Item[] items = new Item[n];
        SequenceIterator it = held.iterate();
        for (int i = 0; i < n; i++) items[i] = it.next();
        int[] order = order(c, n, (f, i) -> {
            f.item = items[i];
            f.current = items[i];
            f.pos = i + 1;
            f.size = n;
        });
        if (n == 0) return Items.EMPTY;
        Item[] out = new Item[n];
        for (int i = 0; i < n; i++) out[i] = items[order[i]];
        c.run.chargeBuilt(16L * n);
        return Items.owned(out, n, c.run);
    }

    /** A code whose items are those of {@code select}, sorted by this specification. */
    Code over(Code select) {
        Sort sort = this;
        return new Code(select.at) {
            @Override public Sequence eval(Ctx c) { return sort.sort(c, select.eval(c)); }

            @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }
        };
    }

    // ------------------------------------------------------------------ the sort

    /** How one sort key compares its values. */
    private static final int STRINGS = 0, DOUBLES = 1, LONGS = 2, GENERAL = 3;

    /** One sort key component evaluated: its values, by item, and how they compare. */
    private static final class Column {
        final AtomicValue[] values;
        final boolean descending;
        final Collation collation;
        int kind;
        String[] strings;
        double[] doubles;
        long[] longs;

        Column(int n, boolean descending, Collation collation) {
            this.values = new AtomicValue[n];
            this.descending = descending;
            this.collation = collation;
        }
    }

    /**
     * The order of {@code n} items: their indexes from 0, sorted. {@code focus} puts the focus on each item for its keys;
     * the attribute value templates are evaluated in the focus of {@code c}.
     */
    int[] order(Ctx c, int n, Focus focus) {
        if (stable != null) checked("stable", stable, c, keys[0].at);
        Column[] columns = new Column[keys.length];
        boolean[] numbers = new boolean[keys.length];
        for (int k = 0; k < keys.length; k++) {
            Key key = keys[k];
            boolean descending = key.order != null && checked("order", key.order, c, key.at).equals("descending");
            numbers[k] = key.dataType != null && checked("data-type", key.dataType, c, key.at).equals("number");
            if (key.caseOrder != null) checked("case-order", key.caseOrder, c, key.at);
            if (key.lang != null) checked("lang", key.lang, c, key.at);
            Collation collation = key.collation == null ? key.fixed
                    : collation(Avt.string(key.collation, c), key.base, "XTDE1035", key.at);
            columns[k] = new Column(n, descending, collation);
        }
        c.run.chargeBuilt((16L * keys.length + 8) * n);
        Ctx f = c.focus();
        for (int i = 0; i < n; i++) {
            focus.set(f, i);
            for (int k = 0; k < keys.length; k++) {
                c.run.tick();
                columns[k].values[i] = value(keys[k], f, numbers[k]);
            }
        }
        int zone = c.env.implicitZone();
        for (Column col : columns) classify(col, zone, keys[0].at, c);
        int[] order = new int[n];
        for (int i = 0; i < n; i++) order[i] = i;
        if (n < 2) return order;
        c.run.charge(n * (long) (32 - Integer.numberOfLeadingZeros(n - 1)));
        Comparator cmp = (x, y) -> {
            for (Column col : columns) {
                int r = compare(col, x, y, zone);
                if (r != 0) return col.descending ? -r : r;
            }
            return 0;
        };
        mergeSort(order, new int[n], 0, n, cmp);
        return order;
    }

    /** The value of attribute {@code attr}, stripped: XTDE0030 when {@link #valid} refuses it. */
    private static String checked(String attr, Code avt, Ctx c, int at) {
        String v = Avt.string(avt, c).strip();
        if (!valid(attr, v)) throw XdmError.at("XTDE0030", "\"" + v + "\" is not a valid value of " + attr, at);
        return v;
    }

    /**
     * Whether {@code v}, stripped, may be the value of the {@code xsl:sort} attribute {@code attr}: a data-type of
     * {@code text}, {@code number} or a prefixed name, whose effect the engine leaves undefined; a language or nothing.
     */
    static boolean valid(String attr, String v) {
        return switch (attr) {
            case "order" -> v.equals("ascending") || v.equals("descending");
            case "case-order" -> v.equals("upper-first") || v.equals("lower-first");
            case "data-type" -> v.equals("text") || v.equals("number") || v.startsWith("Q{") || v.indexOf(':') > 0;
            case "stable" -> v.equals("yes") || v.equals("no") || v.equals("true") || v.equals("false") || v.equals("1") || v.equals("0");
            case "lang" -> v.isEmpty() || v.matches("[a-zA-Z]{1,8}(-[a-zA-Z0-9]{1,8})*");
            default -> true;
        };
    }

    /** The sort key value of the item in focus: null for none; XTTE1020 for more than one, but with XSLT 1.0 behaviour. */
    private static AtomicValue value(Key key, Ctx f, boolean number) {
        SequenceIterator it = Values.atomize(key.select != null ? key.select.iterate(f) : key.body.iterate(f), key.at);
        Item first = it.next();
        if (first == null) return null;
        if (!key.compat && it.next() != null) {
            throw XdmError.at("XTTE1020", "a sort key value is a sequence of more than one item", key.at);
        }
        AtomicValue v = (AtomicValue) first;
        if (number) return Compatibility.number(v);
        if (key.dataType != null || v.type() == BuiltInType.UNTYPED_ATOMIC) return StringValue.of(Values.string(v, key.at));
        return v;
    }

    /**
     * Picks how a column compares: strings by code points, as its collation folds them, each copy a fold makes charged
     * to the built bytes; numbers as doubles when a float or a double is among them, as longs when all are integers that
     * fit, otherwise by XPath's {@code lt}; XTDE1030 for two values it cannot order.
     */
    private static void classify(Column col, int zone, int at, Ctx c) {
        AtomicValue[] v = col.values;
        boolean strings = true;
        boolean numeric = true;
        boolean doubles = false;
        boolean floats = false;
        boolean longs = true;
        AtomicValue first = null;
        for (AtomicValue x : v) {
            if (x == null) continue;
            if (first == null) first = x;
            boolean isString = x instanceof StringValue;
            boolean isNumber = x.type().isNumeric();
            strings &= isString;
            numeric &= isNumber;
            doubles |= x instanceof DoubleValue;
            floats |= x instanceof FloatValue;
            longs &= x instanceof IntegerValue i && i.isLong();
        }
        if (first == null) {
            col.kind = LONGS;
            col.longs = new long[v.length];
            return;
        }
        if (strings) {
            col.kind = STRINGS;
            col.strings = new String[v.length];
            for (int i = 0; i < v.length; i++) {
                if (v[i] == null) continue;
                String s = v[i].stringValue();
                String folded = col.collation.fold(s);
                if (folded != s) c.run.chargeBuilt(2L * folded.length());
                col.strings[i] = folded;
            }
        } else if (numeric && (doubles || floats)) {
            col.kind = DOUBLES;
            col.doubles = new double[v.length];
            for (int i = 0; i < v.length; i++) {
                if (v[i] == null) continue;
                double d = Compatibility.number(v[i]).value();
                col.doubles[i] = doubles ? d : (float) d;
            }
        } else if (numeric && longs) {
            col.kind = LONGS;
            col.longs = new long[v.length];
            for (int i = 0; i < v.length; i++) if (v[i] != null) col.longs[i] = ((IntegerValue) v[i]).longValue();
        } else {
            col.kind = GENERAL;
            for (AtomicValue x : v) {
                if (x == null || x == first) continue;
                try {
                    Values.order(first, x, zone, col.collation, at);
                } catch (XdmError e) {
                    throw XdmError.at("XTDE1030", "sort key values of types " + first.type() + " and " + x.type()
                            + " cannot be compared", at);
                }
            }
        }
    }

    /** Compares the values of items {@code x} and {@code y} in {@code col}, ascending; an empty value is the least. */
    private static int compare(Column col, int x, int y, int zone) {
        AtomicValue a = col.values[x];
        AtomicValue b = col.values[y];
        if (a == null || b == null) return a == null ? b == null ? 0 : -1 : 1;
        return switch (col.kind) {
            case STRINGS -> Integer.signum(Values.compareCodepoints(col.strings[x], col.strings[y]));
            case DOUBLES -> {
                double p = col.doubles[x];
                double q = col.doubles[y];
                if (p < q) yield -1;
                if (p > q) yield 1;
                if (p == q) yield 0;
                boolean pn = Double.isNaN(p);
                yield pn == Double.isNaN(q) ? 0 : pn ? -1 : 1;
            }
            case LONGS -> Long.compare(col.longs[x], col.longs[y]);
            default -> Values.order(a, b, zone, col.collation, -1);
        };
    }

    /** Compares two item indexes. */
    private interface Comparator {
        int compare(int x, int y);
    }

    /** Sorts {@code a[from, to)} stably: insertion sort on short runs, merges through {@code tmp} above them. */
    private static void mergeSort(int[] a, int[] tmp, int from, int to, Comparator cmp) {
        if (to - from <= 12) {
            for (int i = from + 1; i < to; i++) {
                int x = a[i];
                int j = i - 1;
                while (j >= from && cmp.compare(a[j], x) > 0) {
                    a[j + 1] = a[j];
                    j--;
                }
                a[j + 1] = x;
            }
            return;
        }
        int mid = (from + to) >>> 1;
        mergeSort(a, tmp, from, mid, cmp);
        mergeSort(a, tmp, mid, to, cmp);
        if (cmp.compare(a[mid - 1], a[mid]) <= 0) return;
        System.arraycopy(a, from, tmp, from, to - from);
        int i = from;
        int j = mid;
        for (int k = from; k < to; k++) {
            if (j >= to || i < mid && cmp.compare(tmp[i], tmp[j]) <= 0) a[k] = tmp[i++];
            else a[k] = tmp[j++];
        }
    }

    /** The collation {@code uri}, resolved against {@code base}, names: the error {@code code} when the engine has none of that name. */
    static Collation collation(String uri, String base, String code, int at) {
        String u = uri.strip();
        Collation k = Collation.named(u);
        if (k == null) k = Collation.named(Uris.resolve(u, base));
        if (k == null) throw XdmError.at(code, "the collation " + uri + " is not supported", at);
        return k;
    }
}
