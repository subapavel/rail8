package dev.rail8.xslt.run;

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
 * Casting atomic values (F&O 3.1 §19): which casts the table allows, the conversions between primitive types, and the
 * facets of the built-in derived types, union types and list types.
 */
public final class Casts {

    private Casts() { }

    /**
     * {@code v cast as target}, for an atomic {@code target} that a cast may name: XPTY0004 when the table does not allow
     * it, FORG0001 or another dynamic error when the value does not fit. {@code namespaces} resolves prefixes for a cast
     * to {@code xs:QName}; null when there are none.
     */
    public static AtomicValue cast(AtomicValue v, BuiltInType target, UnaryOperator<String> namespaces, int at) {
        try {
            return convert(v, target, namespaces == null ? p -> p.isEmpty() ? "" : null : namespaces, at);
        } catch (XdmError e) {
            throw Errors.placed(e, at);
        }
    }

    /**
     * {@code v cast as target} for any type a cast may name: an atomic type gives one value, a union type the first of its
     * members that takes the value, a list type the values of its items.
     */
    public static Sequence castAny(AtomicValue v, BuiltInType target, UnaryOperator<String> namespaces, int at) {
        if (target.variety() == Variety.ATOMIC) return cast(v, target, namespaces, at);
        if (target.variety() == Variety.LIST) {
            BuiltInType p = v.type().primitive();
            if (p != STRING && p != UNTYPED_ATOMIC) throw Errors.type("XPTY0004", "only a string can be cast to " + target, at);
            List<Item> items = new ArrayList<>();
            for (String token : v.stringValue().trim().split("[ \t\r\n]+")) {
                if (!token.isEmpty()) items.add(cast(StringValue.of(token), target.itemType(), namespaces, at));
            }
            if (items.isEmpty()) throw Errors.dynamic("FORG0001", "a value of " + target + " has at least one item", at);
            return Items.of(items);
        }
        if (target == ERROR) throw Errors.dynamic("FORG0001", "no value can be cast to xs:error", at);
        if (target == NUMERIC) {
            if (v.type().isNumeric()) return v;
            XdmError first = null;
            for (BuiltInType member : new BuiltInType[] {DOUBLE, FLOAT, DECIMAL}) {
                try {
                    return cast(v, member, namespaces, at);
                } catch (XdmError e) {
                    if (first == null) first = e;
                }
            }
            throw first;
        }
        throw Errors.type("XPST0080", target + " is not a type a cast may name", at);
    }

    /** Whether the table of F&O §19.1 allows casting a value of primitive {@code from} to primitive {@code to}. */
    static boolean allowed(BuiltInType from, BuiltInType to) {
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
        AtomicValue p = primitive(v, from, to, target, at);
        if (target == to || target == INTEGER && p instanceof IntegerValue i && i.type() == INTEGER) return p;
        if (p instanceof IntegerValue i && target.derivesFrom(INTEGER)) {
            return i.isLong() ? IntegerValue.of(i.longValue(), target) : IntegerValue.of(i.bigValue(), target);
        }
        if (target == DATE_TIME_STAMP) {
            DateTimeValue d = (DateTimeValue) p;
            if (!d.hasTimezone()) throw Errors.dynamic("FORG0001", "an xs:dateTimeStamp has a timezone", at);
            return DateTimeValue.of(DATE_TIME_STAMP, d.year(), d.month(), d.day(), d.hour(), d.minute(), d.second(), d.nano(), d.timezone());
        }
        if (p.type() == target) return p;
        if (target == YEAR_MONTH_DURATION || target == DAY_TIME_DURATION) return p;
        return AtomicValue.parse(target, p.stringValue(), namespaces);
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
                return FloatValue.of(new BigDecimal(Arith.toDecimal(v).toString()).floatValue());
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
                    return IntegerValue.of(d.toBigInteger());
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
            case DATE_TIME, DATE, TIME, G_YEAR_MONTH, G_YEAR, G_MONTH_DAY, G_DAY, G_MONTH -> {
                DateTimeValue d = (DateTimeValue) v;
                BuiltInType t = to == DATE_TIME ? DATE_TIME : to;
                return DateTimeValue.of(t, d.year(), d.month(), d.day(), d.hour(), d.minute(), d.second(), d.nano(), d.timezone());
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
