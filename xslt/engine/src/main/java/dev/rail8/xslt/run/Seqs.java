package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DateTimeValue;
import dev.rail8.xslt.xdm.DecimalValue;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.DurationValue;
import dev.rail8.xslt.xdm.FloatValue;
import dev.rail8.xslt.xdm.IntegerRange;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xpath.Op;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static dev.rail8.xslt.run.Builtin.CONTEXT;
import static dev.rail8.xslt.run.Builtin.FOCUS;
import static dev.rail8.xslt.run.Builtin.LAZY;
import static dev.rail8.xslt.run.Builtin.PURE;
import static dev.rail8.xslt.run.Functions.collation;
import static dev.rail8.xslt.run.Functions.integer;

/** The functions on sequences: general ones, cardinality checks, comparisons, aggregates and the focus functions. */
final class Seqs {

    private Seqs() { }

    static void register(Library l) {
        l.add("fn:boolean(item()*) as xs:boolean", PURE | LAZY, (c, a, at) -> BooleanValue.of(Values.ebv(a[0].iterate(), at)));
        l.add("fn:not(item()*) as xs:boolean", PURE | LAZY, (c, a, at) -> BooleanValue.of(!Values.ebv(a[0].iterate(), at)));
        l.add("fn:true() as xs:boolean", PURE, (c, a, at) -> BooleanValue.TRUE);
        l.add("fn:false() as xs:boolean", PURE, (c, a, at) -> BooleanValue.FALSE);

        l.add("fn:empty(item()*) as xs:boolean", PURE | LAZY, (c, a, at) -> BooleanValue.of(a[0].iterate().next() == null));
        l.add("fn:exists(item()*) as xs:boolean", PURE | LAZY, (c, a, at) -> BooleanValue.of(a[0].iterate().next() != null));
        l.add("fn:head(item()*) as item()?", PURE | LAZY, (c, a, at) -> Functions.opt(a[0].iterate().next()));
        l.add("fn:tail(item()*) as item()*", PURE | LAZY, (c, a, at) -> {
            SequenceIterator it = a[0].iterate();
            it.next();
            return c.hold(it);
        });
        l.add("fn:insert-before(item()*, xs:integer, item()*) as item()*", PURE, (c, a, at) -> {
            long p = Math.max(1, integer(a[1]));
            List<Item> out = new ArrayList<>();
            SequenceIterator it = a[0].iterate();
            long i = 1;
            boolean done = false;
            for (Item x; (x = it.next()) != null; i++) {
                c.run.tick();
                if (i == p) {
                    add(out, a[2], c);
                    done = true;
                }
                out.add(x);
            }
            if (!done) add(out, a[2], c);
            return Functions.ofList(out, c);
        });
        l.add("fn:remove(item()*, xs:integer) as item()*", PURE, (c, a, at) -> {
            long p = integer(a[1]);
            List<Item> out = new ArrayList<>();
            SequenceIterator it = a[0].iterate();
            long i = 1;
            for (Item x; (x = it.next()) != null; i++) {
                c.run.tick();
                if (i != p) out.add(x);
            }
            return Functions.ofList(out, c);
        });
        l.add("fn:reverse(item()*) as item()*", PURE, (c, a, at) -> {
            Sequence s = c.hold(a[0]);
            // a range holds only its two ends: its items are read, and paid for, before they are laid out
            if (s instanceof IntegerRange) s = c.hold(s.iterate());
            int n = (int) s.count();
            c.run.chargeBuilt(16L * n);
            Item[] out = new Item[n];
            SequenceIterator it = s.iterate();
            for (int i = n - 1; i >= 0; i--) out[i] = it.next();
            return Items.wrap(out, 0, n);
        });
        l.add("fn:subsequence(item()*, xs:double) as item()*", PURE | LAZY,
                (c, a, at) -> subsequence(a[0], ((DoubleValue) a[1].first()).value(), Double.NaN, c));
        l.add("fn:subsequence(item()*, xs:double, xs:double) as item()*", PURE | LAZY,
                (c, a, at) -> {
                    double length = ((DoubleValue) a[2].first()).value();
                    return Double.isNaN(length) ? Items.EMPTY : subsequence(a[0], ((DoubleValue) a[1].first()).value(), length, c);
                });
        l.add("fn:unordered(item()*) as item()*", PURE | LAZY, (c, a, at) -> c.hold(a[0]));
        l.add("fn:zero-or-one(item()*) as item()?", PURE, (c, a, at) -> {
            if (a[0].count() > 1) throw Errors.dynamic("FORG0003", "fn:zero-or-one was given more than one item", at);
            return a[0];
        });
        l.add("fn:one-or-more(item()*) as item()+", PURE, (c, a, at) -> {
            if (a[0].isEmpty()) throw Errors.dynamic("FORG0004", "fn:one-or-more was given an empty sequence", at);
            return a[0];
        });
        l.add("fn:exactly-one(item()*) as item()", PURE, (c, a, at) -> {
            if (a[0].count() != 1) throw Errors.dynamic("FORG0005", "fn:exactly-one was not given exactly one item", at);
            return a[0];
        });
        l.add("fn:distinct-values(xs:anyAtomicType*) as xs:anyAtomicType*", PURE | LAZY, (c, a, at) -> distinct(a[0], Collation.CODEPOINT, c));
        l.add("fn:distinct-values(xs:anyAtomicType*, xs:string) as xs:anyAtomicType*", PURE | LAZY,
                (c, a, at) -> distinct(a[0], collation(a[1], c, at), c));
        l.add("fn:index-of(xs:anyAtomicType*, xs:anyAtomicType) as xs:integer*", PURE,
                (c, a, at) -> indexOf(a[0], (AtomicValue) a[1].first(), Collation.CODEPOINT, c));
        l.add("fn:index-of(xs:anyAtomicType*, xs:anyAtomicType, xs:string) as xs:integer*", PURE,
                (c, a, at) -> indexOf(a[0], (AtomicValue) a[1].first(), collation(a[2], c, at), c));
        l.add("fn:deep-equal(item()*, item()*) as xs:boolean", PURE, (c, a, at) -> BooleanValue.of(Values.deepEqual(a[0], a[1], c, at)));
        l.add("fn:deep-equal(item()*, item()*, xs:string) as xs:boolean", PURE,
                (c, a, at) -> BooleanValue.of(Values.deepEqual(a[0], a[1], collation(a[2], c, at), c, at)));

        l.add("fn:count(item()*) as xs:integer", PURE | LAZY, (c, a, at) -> {
            Sequence s = a[0];
            if (s instanceof Item || s instanceof Items || s instanceof IntegerRange) return IntegerValue.of(s.count());
            long n = 0;
            SequenceIterator it = s.iterate();
            while (it.next() != null) {
                n++;
                c.run.tick();
            }
            return IntegerValue.of(n);
        });
        l.add("fn:avg(xs:anyAtomicType*) as xs:anyAtomicType?", PURE, (c, a, at) -> {
            if (a[0].isEmpty()) return Items.EMPTY;
            AtomicValue total = sum(a[0], c, at);
            long n = a[0].count();
            if (total instanceof DurationValue) return Arith.apply(Op.DIV, total, DoubleValue.of(n), c.env.implicitZone(), at);
            return Arith.apply(Op.DIV, total, IntegerValue.of(n), c.env.implicitZone(), at);
        });
        l.add("fn:sum(xs:anyAtomicType*) as xs:anyAtomicType", PURE | LAZY, (c, a, at) -> {
            AtomicValue total = sum(a[0], c, at);
            return total == null ? IntegerValue.ZERO : total;
        });
        l.add("fn:sum(xs:anyAtomicType*, xs:anyAtomicType?) as xs:anyAtomicType?", PURE | LAZY, (c, a, at) -> {
            AtomicValue total = sum(a[0], c, at);
            return total == null ? a[1] : total;
        });
        l.add("fn:max(xs:anyAtomicType*) as xs:anyAtomicType?", PURE | LAZY, (c, a, at) -> extreme(a[0], 1, Collation.CODEPOINT, c, at));
        l.add("fn:max(xs:anyAtomicType*, xs:string) as xs:anyAtomicType?", PURE | LAZY,
                (c, a, at) -> extreme(a[0], 1, collation(a[1], c, at), c, at));
        l.add("fn:min(xs:anyAtomicType*) as xs:anyAtomicType?", PURE | LAZY, (c, a, at) -> extreme(a[0], -1, Collation.CODEPOINT, c, at));
        l.add("fn:min(xs:anyAtomicType*, xs:string) as xs:anyAtomicType?", PURE | LAZY,
                (c, a, at) -> extreme(a[0], -1, collation(a[1], c, at), c, at));

        l.add("fn:position() as xs:integer", FOCUS, (c, a, at) -> {
            if (c.item == null) throw Errors.noFocus(at);
            return IntegerValue.of(c.pos);
        });
        l.add("fn:last() as xs:integer", FOCUS, (c, a, at) -> {
            if (c.item == null) throw Errors.noFocus(at);
            return IntegerValue.of(c.size);
        });
        l.add("fn:default-collation() as xs:string", PURE, (c, a, at) -> StringValue.of(Collation.CODEPOINT.uri()));
        l.add("fn:default-language() as xs:language", PURE, (c, a, at) -> Casts.cast(StringValue.of("en"), BuiltInType.LANGUAGE, null, at));
        l.add("fn:static-base-uri() as xs:anyURI?", CONTEXT, (c, a, at) -> {
            String b = c.env.staticBaseUri();
            return b == null ? Items.EMPTY : StringValue.uri(b);
        });
        l.add("fn:environment-variable(xs:string) as xs:string?", CONTEXT, (c, a, at) -> Items.EMPTY);
        l.add("fn:available-environment-variables() as xs:string*", CONTEXT, (c, a, at) -> Items.EMPTY);

        l.add("fn:doc(xs:string?) as document-node()?", CONTEXT, null);
        l.add("fn:doc-available(xs:string?) as xs:boolean", CONTEXT, null);
        l.add("fn:collection() as item()*", CONTEXT, null);
        l.add("fn:collection(xs:string?) as item()*", CONTEXT, null);
        l.add("fn:uri-collection() as xs:anyURI*", CONTEXT, null);
        l.add("fn:uri-collection(xs:string?) as xs:anyURI*", CONTEXT, null);
        l.add("fn:unparsed-text(xs:string?) as xs:string?", CONTEXT, null);
        l.add("fn:unparsed-text(xs:string?, xs:string) as xs:string?", CONTEXT, null);
        l.add("fn:unparsed-text-lines(xs:string?) as xs:string*", CONTEXT, null);
        l.add("fn:unparsed-text-lines(xs:string?, xs:string) as xs:string*", CONTEXT, null);
        l.add("fn:unparsed-text-available(xs:string?) as xs:boolean", CONTEXT, null);
        l.add("fn:unparsed-text-available(xs:string?, xs:string) as xs:boolean", CONTEXT, null);
        Serialize.register(l);
        l.add("fn:json-doc(xs:string?) as item()?", CONTEXT, null);
        l.add("fn:json-doc(xs:string?, map(*)) as item()?", CONTEXT, null);
        l.add("fn:parse-json(xs:string?) as item()?", PURE, (c, a, at) -> JsonFunctions.parseJson(a[0], null, c, at));
        l.add("fn:parse-json(xs:string?, map(*)) as item()?", PURE, (c, a, at) -> JsonFunctions.parseJson(a[0], a[1], c, at));
        l.add("fn:json-to-xml(xs:string?) as document-node()?", CONTEXT, (c, a, at) -> JsonFunctions.jsonToXml(a[0], null, c, at));
        l.add("fn:json-to-xml(xs:string?, map(*)) as document-node()?", CONTEXT, (c, a, at) -> JsonFunctions.jsonToXml(a[0], a[1], c, at));
        l.add("fn:xml-to-json(node()?) as xs:string?", 0, (c, a, at) -> XmlToJson.apply(a[0], null, c, at));
        l.add("fn:xml-to-json(node()?, map(*)) as xs:string?", 0, (c, a, at) -> XmlToJson.apply(a[0], a[1], c, at));
        // the engine has no XQuery processor: every call fails so, before its arguments are checked
        Builtin.Impl noXquery = (c, a, at) -> {
            throw Errors.dynamic("FOQM0006", "no XQuery processor is available to load a module", at);
        };
        l.add("fn:load-xquery-module(item()*) as map(*)", 0, noXquery);
        l.add("fn:load-xquery-module(item()*, item()*) as map(*)", 0, noXquery);
        l.add("fn:transform(map(*)) as map(*)", 0, null);
    }

    private static void add(List<Item> out, Sequence s, Ctx c) {
        SequenceIterator it = s.iterate();
        for (Item x; (x = it.next()) != null; ) {
            c.run.tick();
            out.add(x);
        }
    }

    /**
     * {@code fn:subsequence}: the items at positions p with {@code round(start) <= p < round(start) + round(length)}, or
     * with {@code round(start) <= p} when {@code length} is NaN, which stands for no length given.
     */
    static Sequence subsequence(Sequence s, double start, double length, Ctx c) {
        double from = round(start);
        double to = Double.isNaN(length) ? Double.POSITIVE_INFINITY : from + round(length);
        if (Double.isNaN(from) || Double.isNaN(to) || to <= 1 || from == Double.POSITIVE_INFINITY) return Items.EMPTY;
        if (s instanceof IntegerRange r) {
            // the positions p with from <= p < to, p compared as a double, found without reading the items before them
            long first = firstAtOrAbove(from, r.count());
            long end = firstAtOrAbove(to, r.count());
            return end <= first ? Items.EMPTY : r.slice(first, end - first);
        }
        SequenceIterator it = s.iterate();
        long p = 1;
        while (p < from) {
            c.run.tick();
            if (it.next() == null) return Items.EMPTY;
            p++;
        }
        List<Item> out = new ArrayList<>();
        for (Item x; p < to && (x = it.next()) != null; p++) {
            c.run.tick();
            out.add(x);
        }
        return Functions.ofList(out, c);
    }

    /** {@code fn:round} of a double: the nearest whole number, a half rounded up; NaN and the infinities as they are. */
    private static double round(double x) {
        // from 2^52 on every double is a whole number, and x + 0.5 in doubles could round to the next one;
        // Math.round is floor(x + 0.5) computed exactly
        return Double.isNaN(x) || Math.abs(x) >= 0x1p52 ? x : Math.round(x);
    }

    /**
     * The index, counted from 0, of the first of {@code n} positions 1, 2, ... whose position, converted to a double as
     * F&O compares it, is at least {@code x}; {@code n} when none is. The conversion rounds, so the search is over the
     * doubles, not the longs.
     */
    private static long firstAtOrAbove(double x, long n) {
        long lo = 0;
        long hi = n;
        while (lo < hi) {
            long mid = lo + (hi - lo) / 2;
            if ((double) (mid + 1) >= x) hi = mid;
            else lo = mid + 1;
        }
        return lo;
    }

    /**
     * How wide {@code fn:distinct-values} hashes numbers: by their exact value, as doubles or as floats. A decimal meets a
     * double as a double and anything meets a float as a float, so once a double or a float is among the values, numbers
     * hash at that width; until then each number hashes exactly, and close large integers do not share a key.
     */
    private static final int EXACT = 0, DOUBLES = 1, FLOATS = 2;

    private static int hashWidth(AtomicValue v) {
        return v instanceof FloatValue ? FLOATS : v instanceof DoubleValue ? DOUBLES : EXACT;
    }

    /** The key under which {@code fn:distinct-values} hashes a value, numbers at {@code width}: values that are eq share one. */
    private static int hash(AtomicValue v, int zone, int width, Collation k) {
        if (v instanceof DateTimeValue d) {
            long s = d.hasTimezone() ? d.epochSeconds() : d.epochSeconds() - Values.zoneSeconds(zone);
            return Long.hashCode(s) * 31 + d.nano();
        }
        if (v instanceof StringValue s) return k.fold(s.value()).hashCode();
        if (width == FLOATS && v.type().isNumeric()) {
            float f = (float) Arith.toDouble(v);
            return f == 0 ? 0 : Float.hashCode(f);
        }
        if (width == DOUBLES && v.type().isNumeric()) {
            double d = Arith.toDouble(v);
            return d == 0 ? 0 : Double.hashCode(d);
        }
        return v.keyHash();
    }

    private static boolean eq(AtomicValue a, AtomicValue b, int zone, Collation k) {
        try {
            return Values.equalValues(a, b, zone, k);
        } catch (XdmError e) {
            return false;
        }
    }

    /**
     * The values of {@code s} without those eq to one before them, in their order. A table of open addressing holds the
     * position of each value kept, plus one, at the slot of its hash; zero marks a free slot. When a float or a double
     * first comes, the values kept so far are hashed again at its width, at most twice in all.
     */
    static Sequence distinct(Sequence s, Collation k, Ctx c) {
        int zone = c.env.implicitZone();
        Item[] out = new Item[16];
        int[] hashes = new int[16];
        int[] table = new int[32];
        int n = 0;
        int widest = EXACT;
        SequenceIterator it = s.iterate();
        outer:
        for (Item x; (x = it.next()) != null; ) {
            c.run.tick();
            AtomicValue v = (AtomicValue) x;
            if (hashWidth(v) > widest) {
                widest = hashWidth(v);
                for (int j = 0; j < n; j++) {
                    c.run.tick();
                    hashes[j] = hash((AtomicValue) out[j], zone, widest, k);
                }
                fill(table, hashes, n);
            }
            int h = hash(v, zone, widest, k);
            int mask = table.length - 1;
            int i = slot(h, mask);
            for (int t; (t = table[i]) != 0; i = i + 1 & mask) {
                if (hashes[t - 1] != h) continue;
                c.run.tick();
                if (eq(v, (AtomicValue) out[t - 1], zone, k)) continue outer;
            }
            if (n == out.length) {
                out = Arrays.copyOf(out, 2 * n);
                hashes = Arrays.copyOf(hashes, 2 * n);
            }
            out[n] = v;
            hashes[n] = h;
            table[i] = ++n;
            if (2 * n > table.length) {
                table = new int[2 * table.length];
                fill(table, hashes, n);
            }
        }
        c.run.chargeBuilt(64L * n);
        return Items.owned(out, n, c.run);
    }

    /** Clears {@code table} and puts in it the first {@code n} values, by their {@code hashes}. */
    private static void fill(int[] table, int[] hashes, int n) {
        Arrays.fill(table, 0);
        int mask = table.length - 1;
        for (int j = 0; j < n; j++) {
            int k = slot(hashes[j], mask);
            while (table[k] != 0) k = k + 1 & mask;
            table[k] = j + 1;
        }
    }

    /** The first slot to probe for hash {@code h} in a table of {@code mask} + 1 slots, a power of two. */
    private static int slot(int h, int mask) {
        int m = h * 0x9E3779B9;
        return (m ^ m >>> 16) & mask;
    }

    static Sequence indexOf(Sequence s, AtomicValue search, Collation k, Ctx c) {
        if (Values.isNaN(search)) return Items.EMPTY;
        int zone = c.env.implicitZone();
        List<Item> out = new ArrayList<>();
        SequenceIterator it = s.iterate();
        long i = 1;
        for (Item x; (x = it.next()) != null; i++) {
            c.run.tick();
            if (eq((AtomicValue) x, search, zone, k)) out.add(IntegerValue.of(i));
        }
        return Functions.ofList(out, c);
    }

    /** Untyped values as doubles, for the aggregate functions. */
    private static AtomicValue numeric(AtomicValue v) {
        return v.type() == BuiltInType.UNTYPED_ATOMIC ? Casts.cast(v, BuiltInType.DOUBLE, null, -1) : v;
    }

    /**
     * The sum of the values {@code s} gives, read once; null when it gives none. Doubles are added as they come, and so
     * are integers while their sum fits a long.
     */
    private static AtomicValue sum(Sequence s, Ctx c, int at) {
        SequenceIterator it = s.iterate();
        Item first = it.next();
        if (first == null) return null;
        AtomicValue total = numeric((AtomicValue) first);
        int kind = kind(total, at);
        boolean doubles = total instanceof DoubleValue;
        double acc = doubles ? ((DoubleValue) total).value() : 0;
        boolean longs = false;
        long whole = 0;
        for (Item x; (x = it.next()) != null; ) {
            c.run.tick();
            AtomicValue v = numeric((AtomicValue) x);
            if (kind(v, at) != kind) throw Errors.dynamic("FORG0006", "the values to add are of different kinds", at);
            if (doubles && v instanceof DoubleValue d) {
                acc += d.value();
                continue;
            }
            if (v instanceof IntegerValue i && i.isLong() && (longs || total instanceof IntegerValue t && t.isLong())) {
                long a = longs ? whole : ((IntegerValue) total).longValue();
                long b = i.longValue();
                long r = a + b;
                if (((a ^ r) & (b ^ r)) >= 0) {
                    whole = r;
                    longs = true;
                    continue;
                }
            }
            if (doubles) {
                total = DoubleValue.of(acc);
                doubles = false;
            }
            if (longs) {
                total = IntegerValue.of(whole);
                longs = false;
            }
            total = Arith.apply(Op.PLUS, total, v, c.env.implicitZone(), at);
        }
        return doubles ? DoubleValue.of(acc) : longs ? IntegerValue.of(whole) : total;
    }

    /** 0 for a number, 1 for a year-month duration, 2 for a day-time duration; FORG0006 for anything else. */
    private static int kind(AtomicValue v, int at) {
        BuiltInType t = v.type();
        if (t.isNumeric()) return 0;
        if (t == BuiltInType.YEAR_MONTH_DURATION) return 1;
        if (t == BuiltInType.DAY_TIME_DURATION) return 2;
        throw Errors.dynamic("FORG0006", "the value " + v.stringValue() + " cannot be added", at);
    }

    /** {@code fn:max} ({@code sign} 1) and {@code fn:min} (-1). */
    static Sequence extreme(Sequence s, int sign, Collation k, Ctx c, int at) {
        SequenceIterator it = s.iterate();
        Item first = it.next();
        if (first == null) return Items.EMPTY;
        AtomicValue best = numeric((AtomicValue) first);
        check(best, at);
        boolean strings = string(best);
        int widest = best.type().isNumeric() ? width(best) : -1;
        boolean nan = Values.isNaN(best);
        for (Item x; (x = it.next()) != null; ) {
            c.run.tick();
            AtomicValue v = numeric((AtomicValue) x);
            check(v, at);
            strings |= string(v);
            if (widest >= 0) {
                if (!v.type().isNumeric()) throw Errors.dynamic("FORG0006", "the values cannot be compared", at);
                widest = Math.max(widest, width(v));
            }
            if (Values.isNaN(v)) nan = true;
            if (nan) continue;
            int r;
            try {
                r = Values.compare(v, best, true, c.env.implicitZone(), k, at);
            } catch (XdmError e) {
                throw Errors.dynamic("FORG0006", "the values cannot be compared", at);
            }
            if (r * sign > 0) best = v;
        }
        if (widest < 0) return strings && best.type() == BuiltInType.ANY_URI ? StringValue.of(best.stringValue()) : best;
        if (nan) return widest == 2 ? FloatValue.of(Float.NaN) : DoubleValue.NaN;
        return switch (widest) {
            case 3 -> best instanceof DoubleValue ? best : DoubleValue.of(Arith.toDouble(best));
            case 2 -> best instanceof FloatValue ? best : FloatValue.of((float) Arith.toDouble(best));
            case 1 -> best instanceof IntegerValue i ? DecimalValue.of(i.decimalValue()) : best;
            default -> best;
        };
    }

    /** The rank of a number among the numeric types it may be promoted to: integer 0, decimal 1, float 2, double 3. */
    private static int width(AtomicValue v) {
        return switch (v) {
            case DoubleValue _ -> 3;
            case FloatValue _ -> 2;
            case DecimalValue _ -> 1;
            default -> 0;
        };
    }

    /** Whether a value is a string, which turns a URI it is compared with into a string. */
    private static boolean string(AtomicValue v) { return v.type().primitive() == BuiltInType.STRING; }

    private static void check(AtomicValue v, int at) {
        BuiltInType p = v.type().primitive();
        if (p == BuiltInType.QNAME || p == BuiltInType.NOTATION
                || v.type() == BuiltInType.DURATION || p == BuiltInType.G_DAY || p == BuiltInType.G_MONTH
                || p == BuiltInType.G_MONTH_DAY || p == BuiltInType.G_YEAR || p == BuiltInType.G_YEAR_MONTH) {
            throw Errors.dynamic("FORG0006", "values of type " + v.type() + " have no order", at);
        }
    }
}
