package dev.rail8.xslt.run;

import dev.rail8.xslt.regex.RegexRun;
import dev.rail8.xslt.types.NamespaceLookup;
import dev.rail8.xslt.types.SimpleType;
import dev.rail8.xslt.types.SimpleTypes;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BinaryValue;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DateTimeValue;
import dev.rail8.xslt.xdm.DecimalValue;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.DurationValue;
import dev.rail8.xslt.xdm.FloatValue;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.QNameValue;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

import static dev.rail8.xslt.xdm.BuiltInType.*;

/**
 * Casting atomic values (F&O 3.1 §19): which casts the table allows and the conversions between primitive types. A cast
 * to a derived type, built in or a schema's, converts the value to the type's primitive here and leaves the type's
 * facets, its lists and its unions to {@link SimpleTypes}: one path for every derived type.
 */
public final class Casts {

    /** The namespaces of a cast with none in scope: an unprefixed name is in no namespace. */
    private static final UnaryOperator<String> NO_NAMESPACES = p -> p.isEmpty() ? "" : null;

    private Casts() { }

    /**
     * {@code v cast as target}, for an atomic {@code target} that a cast may name: XPTY0004 when the table does not allow
     * it, FORG0001 or another dynamic error when the value does not fit. {@code namespaces} resolves prefixes for a cast
     * to {@code xs:QName}; null when there are none.
     */
    public static AtomicValue cast(AtomicValue v, BuiltInType target, UnaryOperator<String> namespaces, int at) {
        if (target != target.primitive() && v.type() != target) {
            return (AtomicValue) derived(v, SimpleTypes.builtIn(target), target, namespaces, null, at);
        }
        try {
            return convert(v, target, namespaces == null ? NO_NAMESPACES : namespaces, at);
        } catch (XdmError e) {
            throw Errors.placed(e, at);
        }
    }

    /**
     * {@code v cast as target} for any built-in type a cast may name: an atomic type gives one value, a union type the
     * first of its members that takes the value, a list type the values of its items.
     */
    public static Sequence castAny(AtomicValue v, BuiltInType target, UnaryOperator<String> namespaces, int at) {
        return switch (target.variety()) {
            case ATOMIC -> cast(v, target, namespaces, at);
            case LIST, UNION -> sequence(derived(v, SimpleTypes.builtIn(target), target, namespaces, null, at));
            default -> throw Errors.type("XPST0080", target + " is not a type a cast may name", at);
        };
    }

    /**
     * {@code v cast as t}, for {@code t} an atomic, list or union type that a schema derives. {@code run} is the run's
     * regex context, under which the pattern facets of {@code t} are matched; the errors are those of {@link #cast}.
     */
    public static Sequence cast(AtomicValue v, SimpleType t, UnaryOperator<String> namespaces, RegexRun run, int at) {
        return sequence(derived(v, t, t.builtIn(), namespaces, run, at));
    }

    /**
     * {@code v} cast to {@code t}: a value of another primitive is converted to the type's primitive first, and the rest
     * is {@link SimpleTypes#cast}'s. Cast to a union, a value that is an instance of a member stays as it is; otherwise
     * it is cast to each atomic member in the order of the declaration, the first that takes it gives the value, which
     * the union's own facets then check, and FORG0001 when none takes it. {@code kind} is
     * {@code t} when it is built in, so that the conversion makes the value of that type straight away; null otherwise.
     * {@code run} is null only for a built-in type, which has no pattern facets.
     */
    private static Object derived(AtomicValue v, SimpleType t, BuiltInType kind, UnaryOperator<String> namespaces, RegexRun run, int at) {
        BuiltInType from = v.type().primitive();
        BuiltInType primitive = t.primitive();
        boolean prefixes = kind == null && (t.variety() != Variety.ATOMIC || primitive == QNAME || primitive == NOTATION);
        NamespaceLookup ns = prefixes ? (namespaces == null ? NO_NAMESPACES : namespaces)::apply : null;
        try {
            if (from == STRING || from == UNTYPED_ATOMIC || t.variety() == Variety.LIST) return SimpleTypes.cast(t, v, ns, run);
            if (t.variety() == Variety.ATOMIC) {
                AtomicValue p = primitive == null || primitive == from ? v
                        : convert(v, kind == null || primitive == STRING ? primitive : kind, NO_NAMESPACES, at);
                return SimpleTypes.cast(t, p, ns, run);
            }
            if (instanceOfMember(v.type(), t)) return SimpleTypes.cast(t, v, ns, run);
            AtomicValue r = firstMember(v, t, namespaces, run, at);
            if (r == null) throw Errors.dynamic("FORG0001", "no member of " + t + " takes a value of " + v.type(), at);
            return SimpleTypes.cast(t, r, ns, run);
        } catch (XdmError e) {
            throw Errors.placed(e, at);
        }
    }

    /** Whether a value of {@code type} is an instance of a built-in atomic member of the union {@code t} or of its unions. */
    private static boolean instanceOfMember(BuiltInType type, SimpleType t) {
        for (SimpleType m : t.members()) {
            if (m.variety() == Variety.UNION ? instanceOfMember(type, m) : m.builtIn() != null && type.derivesFrom(m.builtIn())) return true;
        }
        return false;
    }

    /**
     * {@code v} cast to the first atomic type of the union {@code t}'s members, its unions' members in their place, that
     * takes it, in the order of the declaration; null when none does. A list member takes no value but a string.
     */
    private static AtomicValue firstMember(AtomicValue v, SimpleType t, UnaryOperator<String> namespaces, RegexRun run, int at) {
        for (SimpleType m : t.members()) {
            if (m.variety() == Variety.UNION) {
                AtomicValue r = firstMember(v, m, namespaces, run, at);
                if (r != null) return r;
            } else if (m.variety() == Variety.ATOMIC) {
                try {
                    return (AtomicValue) derived(v, m, m.builtIn(), namespaces, run, at);
                } catch (XdmError e) {
                    // the next member
                }
            }
        }
        return null;
    }

    /** The result of a cast to a derived type as a sequence: one value, or the values of a list. */
    private static Sequence sequence(Object r) {
        if (r instanceof AtomicValue a) return a;
        List<?> values = (List<?>) r;
        List<Item> items = new ArrayList<>(values.size());
        for (Object o : values) items.add((AtomicValue) o);
        return Items.of(items);
    }

    /** {@link #rule} for each pair of types, by their ordinals: a lookup small enough to inline into each cast. */
    private static final boolean[][] ALLOWED = new boolean[BuiltInType.values().length][BuiltInType.values().length];

    static {
        for (BuiltInType from : BuiltInType.values()) {
            for (BuiltInType to : BuiltInType.values()) ALLOWED[from.ordinal()][to.ordinal()] = rule(from, to);
        }
    }

    /** Whether the table of F&O §19.1 allows casting a value of primitive {@code from} to primitive {@code to}. */
    static boolean allowed(BuiltInType from, BuiltInType to) { return ALLOWED[from.ordinal()][to.ordinal()]; }

    private static boolean rule(BuiltInType from, BuiltInType to) {
        if (to == STRING || to == UNTYPED_ATOMIC || from == STRING || from == UNTYPED_ATOMIC) return true;
        return switch (to) {
            case FLOAT, DOUBLE, DECIMAL, BOOLEAN -> from == FLOAT || from == DOUBLE || from == DECIMAL || from == BOOLEAN;
            case DURATION -> from == DURATION;
            case DATE_TIME -> from == DATE_TIME || from == DATE;
            case DATE -> from == DATE_TIME || from == DATE;
            case TIME -> from == DATE_TIME || from == TIME;
            case G_YEAR_MONTH, G_YEAR, G_MONTH_DAY, G_DAY, G_MONTH -> from == DATE_TIME || from == DATE || from == to;
            case HEX_BINARY, BASE64_BINARY -> from == HEX_BINARY || from == BASE64_BINARY;
            case ANY_URI -> from == ANY_URI;
            case QNAME, NOTATION -> from == QNAME || from == NOTATION;
            default -> false;
        };
    }

    private static AtomicValue convert(AtomicValue v, BuiltInType target, UnaryOperator<String> namespaces, int at) {
        BuiltInType source = v.type();
        if (source == target) return v;
        BuiltInType from = source.primitive();
        BuiltInType to = target.primitive();
        if (!allowed(from, to)) throw Errors.type("XPTY0004", "a value of " + source + " cannot be cast to " + target, at);
        if (from == STRING || from == UNTYPED_ATOMIC) {
            if (target == UNTYPED_ATOMIC) return StringValue.untyped(v.stringValue());
            if (target == STRING) return StringValue.of(v.stringValue());
            return AtomicValue.parse(target, v.stringValue(), namespaces);
        }
        if (to == STRING || to == UNTYPED_ATOMIC) {
            String s = v.stringValue();
            if (target == STRING) return StringValue.of(s);
            if (target == UNTYPED_ATOMIC) return StringValue.untyped(s);
            return AtomicValue.parse(target, s, namespaces);
        }
        if (v instanceof DateTimeValue d) {
            return DateTimeValue.of(to, d.year(), d.month(), d.day(), d.hour(), d.minute(), d.second(), d.nano(), d.timezone());
        }
        return primitive(v, from, to, target, at);
    }

    /** The value of primitive {@code from} as a value of primitive {@code to}, or of {@code target} when it is cheaper to make. */
    private static AtomicValue primitive(AtomicValue v, BuiltInType from, BuiltInType to, BuiltInType target, int at) {
        switch (to) {
            case DOUBLE -> {
                if (v instanceof BooleanValue b) return DoubleValue.of(b.value() ? 1 : 0);
                if (v instanceof FloatValue f) return DoubleValue.of(f.value());
                return DoubleValue.of(Arith.toDouble(v));
            }
            case FLOAT -> {
                if (v instanceof BooleanValue b) return FloatValue.of(b.value() ? 1 : 0);
                if (v instanceof DoubleValue d) return FloatValue.of((float) d.value());
                if (v instanceof FloatValue f) return f;
                BigDecimal exact = Arith.toDecimal(v);
                dev.rail8.xslt.xdm.Charges.work(dev.rail8.xslt.xdm.Charges.bits(exact), 2);
                return FloatValue.of(new BigDecimal(exact.toString()).floatValue());
            }
            case DECIMAL -> {
                boolean integer = target.derivesFrom(INTEGER);
                if (v instanceof BooleanValue b) return integer ? IntegerValue.of(b.value() ? 1 : 0) : DecimalValue.of(b.value() ? BigDecimal.ONE : BigDecimal.ZERO);
                BigDecimal d;
                if (v instanceof DoubleValue || v instanceof FloatValue) {
                    double x = Arith.toDouble(v);
                    if (Double.isNaN(x) || Double.isInfinite(x)) {
                        throw Errors.dynamic("FOCA0002", "NaN and infinity cannot be cast to " + target, at);
                    }
                    d = v instanceof FloatValue f ? new BigDecimal(Float.toString(f.value())) : new BigDecimal(Double.toString(x));
                } else {
                    d = Arith.toDecimal(v);
                }
                if (integer) {
                    if (v instanceof IntegerValue i) return i.isLong() ? IntegerValue.of(i.longValue()) : IntegerValue.of(i.bigValue());
                    return IntegerValue.of(dev.rail8.xslt.xdm.Charges.whole(d));
                }
                return DecimalValue.of(d);
            }
            case BOOLEAN -> {
                return BooleanValue.of(Values.ebv(v, at));
            }
            case DURATION -> {
                DurationValue d = (DurationValue) v;
                if (target.derivesFrom(YEAR_MONTH_DURATION)) return DurationValue.of(d.months(), 0, 0, YEAR_MONTH_DURATION);
                if (target.derivesFrom(DAY_TIME_DURATION)) return DurationValue.of(0, d.seconds(), d.nanos(), DAY_TIME_DURATION);
                return DurationValue.of(d.months(), d.seconds(), d.nanos(), DURATION);
            }
            case HEX_BINARY, BASE64_BINARY -> {
                return BinaryValue.of(((BinaryValue) v).bytes(), to);
            }
            case ANY_URI -> {
                return StringValue.uri(v.stringValue());
            }
            case QNAME, NOTATION -> {
                QNameValue q = (QNameValue) v;
                if (to == QNAME) return QNameValue.of(q.name());
                throw Errors.type("XPTY0004", "a value of " + v.type() + " cannot be cast to " + target, at);
            }
            default -> throw Errors.type("XPTY0004", "a value of " + v.type() + " cannot be cast to " + target, at);
        }
    }

    /** Whether {@code v} can be cast to {@code target}. */
    public static boolean castable(AtomicValue v, BuiltInType target, UnaryOperator<String> namespaces) {
        try {
            castAny(v, target, namespaces, -1);
            return true;
        } catch (XdmError | IllegalArgumentException e) {
            return false;
        }
    }
}
