package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.ArrayItem;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BinaryValue;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DateTimeValue;
import dev.rail8.xslt.xdm.DecimalValue;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.DurationValue;
import dev.rail8.xslt.xdm.FloatValue;
import dev.rail8.xslt.xdm.FunctionItem;
import dev.rail8.xslt.xdm.IntegerRange;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.MapItem;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QNameValue;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xpath.Op;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.UnaryOperator;

/** Atomization, effective boolean values, and the comparisons of values. */
public final class Values {

    private Values() { }

    // ----- atomization

    /** The typed value of {@code item}'s atomization when it is one value; arrays may give more. */
    public static AtomicValue atomic(Item item, int at) {
        return switch (item) {
            case AtomicValue a -> a;
            case NodeItem n -> n.typedValue();
            case ArrayItem _ -> throw new IllegalStateException("an array atomizes to a sequence");
            case FunctionItem f -> throw Errors.type("FOTY0013", "a function item has no typed value", at);
        };
    }

    /** The atomization of the items {@code in} gives. */
    public static SequenceIterator atomize(SequenceIterator in, int at) {
        return new SequenceIterator() {
            private SequenceIterator inner;

            @Override
            public Item next() {
                while (true) {
                    if (inner != null) {
                        Item i = inner.next();
                        if (i != null) return i;
                        inner = null;
                    }
                    Item i = in.next();
                    if (i == null) return null;
                    switch (i) {
                        case AtomicValue a -> { return a; }
                        case NodeItem n -> { return n.typedValue(); }
                        case ArrayItem a -> inner = atomize(members(a), at);
                        case FunctionItem _ -> throw Errors.type("FOTY0013", "a function item has no typed value", at);
                    }
                }
            }
        };
    }

    /** The items of an array's members, in order. */
    static SequenceIterator members(ArrayItem a) {
        Iterator<Sequence> m = a.members();
        return new SequenceIterator() {
            private SequenceIterator current = SequenceIterator.EMPTY;

            @Override
            public Item next() {
                while (true) {
                    Item i = current.next();
                    if (i != null) return i;
                    if (!m.hasNext()) return null;
                    current = m.next().iterate();
                }
            }
        };
    }

    /** The atomization of what {@code in} gives, as at most one value: XPTY0004 for more. */
    public static AtomicValue atomizeOne(SequenceIterator in, int at) {
        Item first = in.next();
        if (first == null) return null;
        if (first instanceof AtomicValue a) {
            if (in.next() != null) throw more(at);
            return a;
        }
        SequenceIterator it = atomize(new SequenceIterator() {
            private Item pending = first;

            @Override
            public Item next() {
                if (pending != null) {
                    Item p = pending;
                    pending = null;
                    return p;
                }
                return in.next();
            }
        }, at);
        AtomicValue a = (AtomicValue) it.next();
        if (a != null && it.next() != null) throw more(at);
        return a;
    }

    private static XdmError more(int at) {
        return Errors.type("XPTY0004", "a sequence of more than one item where at most one atomic value is expected", at);
    }

    /** The string value of an item: of a node, or of an atomic value; FOTY0014 for a function. */
    public static String string(Item item, int at) {
        return switch (item) {
            case AtomicValue a -> a.stringValue();
            case NodeItem n -> n.stringValue();
            case FunctionItem _ -> throw Errors.type("FOTY0014", "a function item has no string value", at);
        };
    }

    // ----- effective boolean value

    /** The effective boolean value of the items {@code it} gives (XPath 3.1 §2.4.3). */
    public static boolean ebv(SequenceIterator it, int at) {
        Item first = it.next();
        if (first == null) return false;
        if (first instanceof NodeItem) return true;
        if (it.next() != null) throw Errors.type("FORG0006", "no effective boolean value for a sequence of two or more items that starts with an atomic value", at);
        return ebv(first, at);
    }

    /** The effective boolean value of one item. */
    public static boolean ebv(Item item, int at) {
        return switch (item) {
            case NodeItem _ -> true;
            case BooleanValue b -> b.value();
            case StringValue s -> !s.value().isEmpty();
            case IntegerValue i -> i.signum() != 0;
            case DecimalValue d -> d.value().signum() != 0;
            case DoubleValue d -> d.value() != 0 && !Double.isNaN(d.value());
            case FloatValue f -> f.value() != 0 && !Float.isNaN(f.value());
            default -> throw Errors.type("FORG0006", "no effective boolean value for " + kind(item), at);
        };
    }

    private static String kind(Item item) {
        return item instanceof AtomicValue a ? "a value of " + a.type() : item instanceof MapItem ? "a map"
                : item instanceof ArrayItem ? "an array" : "a function item";
    }

    // ----- comparisons

    /** Compares strings by code points, as the codepoint collation does. */
    public static int compareCodepoints(String a, String b) {
        int n = Math.min(a.length(), b.length());
        for (int i = 0; i < n; i++) {
            char x = a.charAt(i);
            char y = b.charAt(i);
            if (x != y) {
                boolean xs = Character.isSurrogate(x);
                boolean ys = Character.isSurrogate(y);
                if (xs == ys) return x - y;
                return xs ? 1 : -1;
            }
        }
        return a.length() - b.length();
    }

    /** Whether a value of this type compares as a string: strings, anyURI and untyped values. */
    static boolean stringLike(BuiltInType t) {
        BuiltInType p = t.primitive();
        return p == BuiltInType.STRING || p == BuiltInType.ANY_URI || p == BuiltInType.UNTYPED_ATOMIC;
    }

    /** The result of comparing two values that are unordered (NaN): only {@code ne} holds. */
    private static final int UNORDERED = 2;

    /**
     * Compares two numeric values: negative, zero or positive, or {@link #UNORDERED} when either is NaN.
     */
    static int compareNumbers(AtomicValue a, AtomicValue b) {
        if (a instanceof IntegerValue x && b instanceof IntegerValue y) return Integer.signum(x.compareTo(y));
        boolean af = a instanceof DoubleValue || a instanceof FloatValue;
        boolean bf = b instanceof DoubleValue || b instanceof FloatValue;
        if (af || bf) {
            double x = Arith.toDouble(a);
            double y = Arith.toDouble(b);
            if (Double.isNaN(x) || Double.isNaN(y)) return UNORDERED;
            if (!(a instanceof DoubleValue) && !(b instanceof DoubleValue)) {
                float fx = (float) x;
                float fy = (float) y;
                return fx == fy ? 0 : fx < fy ? -1 : 1;
            }
            return x == y ? 0 : x < y ? -1 : 1;
        }
        return Arith.toDecimal(a).compareTo(Arith.toDecimal(b));
    }

    /**
     * Compares two atomic values as a value comparison does, after untyped values became strings: negative, zero or
     * positive, {@link #UNORDERED} for NaN; XPTY0004 when they cannot be compared, or {@code ordered} is asked of a type
     * that has no order. Strings compare under the collation {@code k}.
     */
    static int compare(AtomicValue a, AtomicValue b, boolean ordered, int implicitZone, Collation k, int at) {
        if (a instanceof DateTimeValue x && b instanceof DateTimeValue y) {
            BuiltInType p = x.type().primitive();
            if (p != y.type().primitive() || ordered && p != BuiltInType.DATE_TIME && p != BuiltInType.DATE && p != BuiltInType.TIME) {
                throw incomparable(a, b, at);
            }
            return compareInstants(x, y, implicitZone);
        }
        BuiltInType ta = a.type();
        BuiltInType tb = b.type();
        if (ta.isNumeric() && tb.isNumeric()) return compareNumbers(a, b);
        if (stringLike(ta) && stringLike(tb)) return Integer.signum(k.compare(a.stringValue(), b.stringValue()));
        BuiltInType pa = ta.primitive();
        BuiltInType pb = tb.primitive();
        if (a instanceof BooleanValue x && b instanceof BooleanValue y) return Boolean.compare(x.value(), y.value());
        if (a instanceof DurationValue x && b instanceof DurationValue y) {
            if (ordered) {
                boolean ym = ta.derivesFrom(BuiltInType.YEAR_MONTH_DURATION) && tb.derivesFrom(BuiltInType.YEAR_MONTH_DURATION);
                boolean dt = ta.derivesFrom(BuiltInType.DAY_TIME_DURATION) && tb.derivesFrom(BuiltInType.DAY_TIME_DURATION);
                if (!ym && !dt) throw incomparable(a, b, at);
                return ym ? Long.compare(x.months(), y.months()) : compareSeconds(x, y);
            }
            return x.months() == y.months() && x.seconds() == y.seconds() && x.nanos() == y.nanos() ? 0 : 1;
        }
        if (a instanceof QNameValue x && b instanceof QNameValue y && pa == pb && !ordered) {
            return x.name().equals(y.name()) ? 0 : 1;
        }
        if (a instanceof BinaryValue x && b instanceof BinaryValue y && pa == pb) {
            return Integer.signum(java.util.Arrays.compareUnsigned(x.bytes(), y.bytes()));
        }
        throw incomparable(a, b, at);
    }

    private static int compareSeconds(DurationValue x, DurationValue y) {
        int c = Long.compare(x.seconds(), y.seconds());
        return c != 0 ? c : Integer.compare(x.nanos(), y.nanos());
    }

    /**
     * The implicit timezone in seconds, for a value without a timezone met with one that has one. At build there is no
     * implicit timezone ({@link DateTimeValue#NO_TIMEZONE}): what needs it is left to the run.
     */
    static long zoneSeconds(int implicitZone) {
        if (implicitZone == DateTimeValue.NO_TIMEZONE) throw new Unavailable("the implicit timezone is known at the run only");
        return implicitZone * 60L;
    }

    /**
     * Compares two dates or times of one primitive type, a value without a timezone taken in {@code implicitZone} when
     * the other has one; two values without one compare as they are.
     */
    static int compareInstants(DateTimeValue x, DateTimeValue y, int implicitZone) {
        if (x.timezone() == y.timezone()) {
            int c = Integer.compare(x.year(), y.year());
            if (c == 0) c = Integer.compare(x.month(), y.month());
            if (c == 0) c = Integer.compare(x.day(), y.day());
            if (c == 0) c = Integer.compare(x.hour(), y.hour());
            if (c == 0) c = Integer.compare(x.minute(), y.minute());
            if (c == 0) c = Integer.compare(x.second(), y.second());
            return c != 0 ? c : Integer.compare(x.nano(), y.nano());
        }
        // A timezone is at most 14 hours from UTC, so values two years, or two months of one year, apart compare as
        // their fields do, whatever their timezones.
        long years = (long) x.year() - y.year();
        if (years >= 2 || years <= -2) return years > 0 ? 1 : -1;
        if (years == 0 && Math.abs(x.month() - y.month()) >= 2) return Integer.compare(x.month(), y.month());
        long sx = x.epochSeconds() - (x.hasTimezone() || !y.hasTimezone() ? 0 : zoneSeconds(implicitZone));
        long sy = y.epochSeconds() - (y.hasTimezone() || !x.hasTimezone() ? 0 : zoneSeconds(implicitZone));
        int c = Long.compare(sx, sy);
        return c != 0 ? c : Integer.compare(x.nano(), y.nano());
    }

    private static XdmError incomparable(AtomicValue a, AtomicValue b, int at) {
        return Errors.type("XPTY0004", "a value of " + a.type() + " cannot be compared with a value of " + b.type(), at);
    }

    /** The value comparison {@code op} of two atomic values (XPath 3.1 §3.7.1). */
    public static boolean valueCompare(Op op, AtomicValue a, AtomicValue b, int implicitZone, int at) {
        return valueCompare(op, a, b, implicitZone, Collation.CODEPOINT, at);
    }

    /** {@link #valueCompare}, strings compared under the collation {@code k}. */
    static boolean valueCompare(Op op, AtomicValue a, AtomicValue b, int implicitZone, Collation k, int at) {
        if (a.type() == BuiltInType.UNTYPED_ATOMIC) a = StringValue.of(a.stringValue());
        if (b.type() == BuiltInType.UNTYPED_ATOMIC) b = StringValue.of(b.stringValue());
        boolean ordered = op != Op.EQ && op != Op.NE;
        int c = compare(a, b, ordered, implicitZone, k, at);
        return holds(op, c);
    }

    /** Whether the result {@code c} of a comparison satisfies {@code op}. */
    static boolean holds(Op op, int c) {
        if (c == UNORDERED) return op == Op.NE || op == Op.GENERAL_NE;
        return switch (op) {
            case EQ, GENERAL_EQ -> c == 0;
            case NE, GENERAL_NE -> c != 0;
            case LT, GENERAL_LT -> c < 0;
            case LE, GENERAL_LE -> c <= 0;
            case GT, GENERAL_GT -> c > 0;
            case GE, GENERAL_GE -> c >= 0;
            default -> throw new IllegalArgumentException(op.toString());
        };
    }

    /** The value comparison that a general comparison applies to each pair. */
    static Op valueOp(Op general) {
        return switch (general) {
            case GENERAL_EQ -> Op.EQ;
            case GENERAL_NE -> Op.NE;
            case GENERAL_LT -> Op.LT;
            case GENERAL_LE -> Op.LE;
            case GENERAL_GT -> Op.GT;
            default -> Op.GE;
        };
    }

    /**
     * Whether one pair of atomic values satisfies a general comparison (XPath 3.1 §3.7.2): an untyped value becomes a
     * double beside a number, a string beside a string or an untyped value, else a value of the other's type.
     */
    public static boolean generalPair(Op op, AtomicValue a, AtomicValue b, int implicitZone, int at) {
        return generalPair(op, a, b, implicitZone, null, Collation.CODEPOINT, at);
    }

    /**
     * {@link #generalPair}, an untyped value cast to a QName resolving its prefix by {@code namespaces}, and strings
     * compared under the collation {@code k}.
     */
    static boolean generalPair(Op op, AtomicValue a, AtomicValue b, int implicitZone, UnaryOperator<String> namespaces,
                               Collation k, int at) {
        boolean ua = a.type() == BuiltInType.UNTYPED_ATOMIC;
        boolean ub = b.type() == BuiltInType.UNTYPED_ATOMIC;
        if (ua != ub && (ua ? b : a).type() == BuiltInType.STRING || ua && ub) {
            return holds(op, k.compare(a.stringValue(), b.stringValue()));
        }
        if (ua && !ub) a = untypedAs(a, b, namespaces, at);
        else if (ub && !ua) b = untypedAs(b, a, namespaces, at);
        return valueCompare(valueOp(op), a, b, implicitZone, k, at);
    }

    private static AtomicValue untypedAs(AtomicValue untyped, AtomicValue other, UnaryOperator<String> namespaces, int at) {
        BuiltInType t = other.type();
        if (t.isNumeric()) return Casts.cast(untyped, BuiltInType.DOUBLE, null, at);
        if (stringLike(t)) return StringValue.of(untyped.stringValue());
        return Casts.cast(untyped, t.primitive() == BuiltInType.DECIMAL ? BuiltInType.DECIMAL : t, namespaces, at);
    }

    /** A general comparison of two sequences: whether some pair of their atomized values satisfies {@code op}. */
    public static boolean general(Op op, SequenceIterator left, Sequence right, boolean compatible, Ctx c, int at) {
        return general(op, left, right, compatible, null, Collation.CODEPOINT, c, at);
    }

    /**
     * {@link #general}, an untyped value cast to a QName resolving its prefix by {@code namespaces}, and strings compared
     * under the collation {@code k}.
     */
    static boolean general(Op op, SequenceIterator left, Sequence right, boolean compatible, UnaryOperator<String> namespaces,
                           Collation k, Ctx c, int at) {
        if (right instanceof AtomicValue one) {
            SequenceIterator l = atomize(left, at);
            for (Item x; (x = l.next()) != null; ) {
                c.run.tick();
                if (pair(op, (AtomicValue) x, one, compatible, namespaces, k, c, at)) return true;
            }
            return false;
        }
        List<AtomicValue> rights = null;
        SequenceIterator l = atomize(left, at);
        for (Item x; (x = l.next()) != null; ) {
            if (rights == null) {
                rights = new ArrayList<>();
                SequenceIterator r = atomize(right.iterate(), at);
                for (Item y; (y = r.next()) != null; ) rights.add((AtomicValue) y);
                c.run.chargeBuilt(16L * rights.size());
                if (rights.isEmpty()) return false;
            }
            for (AtomicValue y : rights) {
                c.run.tick();
                if (pair(op, (AtomicValue) x, y, compatible, namespaces, k, c, at)) return true;
            }
        }
        return false;
    }

    /**
     * A general comparison of the values {@code values} gives with the integers of {@code range}, read at its two ends
     * only: some integer of the range is less than a value exactly when its last one is, greater exactly when its first
     * one is, unequal exactly when one of its ends is, and equal exactly when the value lies between its ends and is a
     * whole number. A pair with either end raises what any pair would. {@code rangeFirst} when the range is the left
     * operand.
     */
    static boolean againstRange(Op op, SequenceIterator values, IntegerRange range, boolean rangeFirst, Ctx c, int at) {
        Op o = rangeFirst ? switch (op) {
            case GENERAL_LT -> Op.GENERAL_GT;
            case GENERAL_LE -> Op.GENERAL_GE;
            case GENERAL_GT -> Op.GENERAL_LT;
            case GENERAL_GE -> Op.GENERAL_LE;
            default -> op;
        } : op;
        int zone = c.env.implicitZone();
        AtomicValue lo = range.min();
        AtomicValue hi = range.max();
        SequenceIterator it = atomize(values, at);
        for (Item i; (i = it.next()) != null; ) {
            c.run.tick();
            AtomicValue x = (AtomicValue) i;
            if (x.type() == BuiltInType.UNTYPED_ATOMIC) x = Casts.cast(x, BuiltInType.DOUBLE, null, at);
            boolean withLo = generalPair(o, x, lo, zone, at);
            boolean withHi = generalPair(o, x, hi, zone, at);
            boolean holds = switch (o) {
                case GENERAL_LT, GENERAL_LE -> withHi;
                case GENERAL_GT, GENERAL_GE -> withLo;
                case GENERAL_NE -> withLo || withHi;
                default -> generalPair(Op.GENERAL_GE, x, lo, zone, at) && generalPair(Op.GENERAL_LE, x, hi, zone, at) && whole(x);
            };
            if (holds) return true;
        }
        return false;
    }

    /** Whether a number is a whole number. */
    private static boolean whole(AtomicValue x) {
        return switch (x) {
            case IntegerValue _ -> true;
            case DecimalValue d -> d.value().signum() == 0 || d.value().stripTrailingZeros().scale() <= 0;
            case DoubleValue d -> d.value() == Math.rint(d.value()) && !Double.isInfinite(d.value());
            case FloatValue f -> f.value() == Math.rint(f.value()) && !Float.isInfinite(f.value());
            default -> false;
        };
    }

    /** Whether one pair of a general comparison satisfies {@code op}, in XPath 1.0 compatibility mode or not. */
    private static boolean pair(Op op, AtomicValue x, AtomicValue y, boolean compatible, UnaryOperator<String> namespaces,
                                Collation k, Ctx c, int at) {
        if (!compatible) return generalPair(op, x, y, c.env.implicitZone(), namespaces, k, at);
        AtomicValue[] pair = dev.rail8.xslt.xdm.Compatibility.comparands(x, y,
                op == Op.GENERAL_LT || op == Op.GENERAL_LE || op == Op.GENERAL_GT || op == Op.GENERAL_GE);
        return generalPair(op, pair[0], pair[1], c.env.implicitZone(), namespaces, k, at);
    }

    // ----- equality of values as deep-equal and distinct-values see it

    /**
     * Whether two atomic values are equal as {@code fn:deep-equal} and {@code fn:distinct-values} see them: by
     * {@code eq}, NaN equal to NaN, and values that cannot be compared unequal.
     */
    public static boolean equalValues(AtomicValue a, AtomicValue b, int implicitZone) {
        return equalValues(a, b, implicitZone, Collation.CODEPOINT);
    }

    /** {@link #equalValues}, strings compared under the collation {@code k}. */
    public static boolean equalValues(AtomicValue a, AtomicValue b, int implicitZone, Collation k) {
        try {
            if (a.type() == BuiltInType.UNTYPED_ATOMIC) a = StringValue.of(a.stringValue());
            if (b.type() == BuiltInType.UNTYPED_ATOMIC) b = StringValue.of(b.stringValue());
            int c = compare(a, b, false, implicitZone, k, -1);
            if (c == UNORDERED) return isNaN(a) && isNaN(b);
            return c == 0;
        } catch (XdmError e) {
            return false;
        }
    }

    /**
     * A hash of {@code v} that values equal by {@link #equalValues} share: strings, anyURI and untyped values by their
     * string, numbers by their value as a float (so an integer, a decimal, a float and a double that are eq share one),
     * dates and times by their instant, a value without a timezone in {@code implicitZone}.
     */
    public static int eqHash(AtomicValue v, int implicitZone) {
        if (v instanceof StringValue s) return s.value().hashCode();
        if (v.type().isNumeric()) {
            float f = (float) Arith.toDouble(v);
            return f == 0 ? 0 : Float.hashCode(f);
        }
        if (v instanceof DateTimeValue d) {
            long s = d.hasTimezone() ? d.epochSeconds() : d.epochSeconds() - zoneSeconds(implicitZone);
            return Long.hashCode(s) * 31 + d.nano();
        }
        return v.keyHash();
    }

    /**
     * Compares two atomic values as {@code xsl:sort} orders them, untyped values already strings: by XPath's {@code lt},
     * strings under the collation {@code k}, NaN equal to NaN and before every other number; XPTY0004 when they cannot be
     * ordered.
     */
    public static int order(AtomicValue a, AtomicValue b, int implicitZone, Collation k, int at) {
        int c = compare(a, b, true, implicitZone, k, at);
        if (c != UNORDERED) return c;
        boolean x = isNaN(a);
        return x == isNaN(b) ? 0 : x ? -1 : 1;
    }

    public static boolean isNaN(AtomicValue v) {
        return v instanceof DoubleValue d && Double.isNaN(d.value()) || v instanceof FloatValue f && Float.isNaN(f.value());
    }

    /** {@code fn:deep-equal} of two sequences, by the codepoint collation. */
    public static boolean deepEqual(Sequence a, Sequence b, Ctx c, int at) { return deepEqual(a, b, Collation.CODEPOINT, c, at); }

    /** {@code fn:deep-equal} of two sequences, strings compared under the collation {@code k}. */
    static boolean deepEqual(Sequence a, Sequence b, Collation k, Ctx c, int at) {
        SequenceIterator x = a.iterate();
        SequenceIterator y = b.iterate();
        while (true) {
            Item i = x.next();
            Item j = y.next();
            if (i == null || j == null) return i == j;
            c.run.tick();
            if (!deepEqual(i, j, k, c, at)) return false;
        }
    }

    private static boolean deepEqual(Item i, Item j, Collation k, Ctx c, int at) {
        if (i instanceof AtomicValue x) return j instanceof AtomicValue y && equalValues(x, y, c.env.implicitZone(), k);
        if (i instanceof NodeItem x) return j instanceof NodeItem y && Nodes.deepEqual(x, y, k, c);
        if (i instanceof MapItem x) {
            if (!(j instanceof MapItem y) || x.size() != y.size()) return false;
            for (SequenceIterator keys = x.keys(); ; ) {
                AtomicValue key = (AtomicValue) keys.next();
                if (key == null) return true;
                Sequence v = y.get(key);
                if (v == null || !deepEqual(x.get(key), v, k, c, at)) return false;
            }
        }
        if (i instanceof ArrayItem x) {
            if (!(j instanceof ArrayItem y) || x.size() != y.size()) return false;
            for (long m = 0; m < x.size(); m++) if (!deepEqual(x.get(m), y.get(m), k, c, at)) return false;
            return true;
        }
        if (j instanceof AtomicValue || j instanceof NodeItem || j instanceof MapItem || j instanceof ArrayItem) return false;
        throw Errors.type("FOTY0015", "deep-equal cannot compare function items", at);
    }

    /** A decimal of an integer or a decimal. */
    static BigDecimal decimal(AtomicValue v) { return Arith.toDecimal(v); }
}
