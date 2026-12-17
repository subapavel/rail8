package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.ArrayItem;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.Compatibility;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.FloatValue;
import dev.rail8.xslt.xdm.FunctionItem;
import dev.rail8.xslt.xdm.IntegerRange;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.MapItem;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.SequenceType;
import dev.rail8.xslt.xdm.StringValue;

import java.util.ArrayList;
import java.util.List;

/**
 * The function conversion rules (XPath 3.1 §3.1.5.2) for one sequence type: atomization, untyped values cast, numeric
 * and URI promotion, then the check of the type. A function item passes a function type when its arity fits; its calls
 * check their own arguments.
 */
final class Coerce {

    private final SequenceType type;
    private final BuiltInType atomic;
    private final boolean none;
    private final boolean compatible;

    Coerce(SequenceType type, boolean compatible) {
        this.type = type;
        this.atomic = type.item() instanceof ItemType.Atomic a ? a.type() : null;
        this.none = type.item() instanceof ItemType.AnyItem && type.occurrence() == dev.rail8.xslt.xdm.Occurrence.ZERO_OR_MORE;
        this.compatible = compatible;
    }

    /** Whether the conversion changes nothing and checks nothing. */
    boolean none() { return none; }

    SequenceType type() { return type; }

    /** {@code value} converted to the type: XPTY0004 ({@code code}) when it cannot be. */
    Sequence apply(Sequence value, Ctx c, String code, int at) {
        if (none) return value;
        if (atomic != null) return atomic(value, c, code, at);
        if (compatible && !type.occurrence().allowsMany() && !(value instanceof Item)) {
            Item first = value.iterate().next();
            value = first == null ? Items.EMPTY : first;
        }
        if (value instanceof Item i) {
            if (!type.occurrence().allows(1) || !matches(i)) throw wrong(value, code, at);
            return i;
        }
        Sequence held = c.hold(value);
        long n = 0;
        SequenceIterator it = held.iterate();
        for (Item i; (i = it.next()) != null; n++) {
            if (!matches(i)) throw wrong(held, code, at);
        }
        if (!type.occurrence().allows(n)) throw wrong(held, code, at);
        return held;
    }

    private boolean matches(Item i) {
        ItemType t = type.item();
        if (t == null) return false;
        if (t instanceof ItemType.FunctionTest f) {
            if (i instanceof MapItem || i instanceof ArrayItem) return f.params().size() == 1 && t.matches(i) || f.params().size() == 1 && lenient(f);
            return i instanceof FunctionItem fi && fi.arity() == f.params().size();
        }
        return t.matches(i);
    }

    /** Whether a map or array may be coerced to the function type: when its result type does not exclude what it gives. */
    private static boolean lenient(ItemType.FunctionTest f) { return f.result().item() != null; }

    private Sequence atomic(Sequence value, Ctx c, String code, int at) {
        if (value instanceof AtomicValue v && !compatible) return check(convert(v, value, code, at), 1, value, code, at);
        if (value instanceof Items held && type.occurrence().allowsMany() && unchanged(held, c, code, at)) {
            return check(held, held.count(), value, code, at);
        }
        SequenceIterator it = Values.atomize(value.iterate(), at);
        if (compatible && !type.occurrence().allowsMany()) {
            Item first = it.next();
            boolean numeric = atomic == BuiltInType.DOUBLE || atomic == BuiltInType.NUMERIC || atomic.isNumeric();
            if (first == null) {
                // fn:number of an empty sequence
                if (numeric) return DoubleValue.NaN;
                return check(Items.EMPTY, 0, value, code, at);
            }
            AtomicValue v = (AtomicValue) first;
            if (numeric) return Compatibility.number(v);
            if (atomic == BuiltInType.STRING) return StringValue.of(v.stringValue());
            return check(convert(v, value, code, at), 1, value, code, at);
        }
        Item first = it.next();
        if (first == null) return check(Items.EMPTY, 0, value, code, at);
        AtomicValue a = convert((AtomicValue) first, value, code, at);
        Item second = it.next();
        if (second == null) return check(a, 1, value, code, at);
        if (!type.occurrence().allowsMany()) throw wrong(value, code, at);
        List<Item> out = new ArrayList<>();
        out.add(a);
        out.add(convert((AtomicValue) second, value, code, at));
        for (Item i; (i = it.next()) != null; ) {
            c.run.tick();
            out.add(convert((AtomicValue) i, value, code, at));
        }
        c.run.chargeBuilt(16L * out.size());
        return Items.of(out);
    }

    /**
     * {@code value} converted item by item as it is read, for a type {@code T*} of an atomic {@code T} outside XPath 1.0
     * compatibility mode; a range of integers stays as it is when {@code T} admits integers.
     */
    Sequence streamed(Sequence value, String code, int at) {
        if (value instanceof IntegerRange && BuiltInType.INTEGER.derivesFrom(atomic)) return value;
        if (atomic == BuiltInType.ANY_ATOMIC_TYPE) return () -> Values.atomize(value.iterate(), at);
        return () -> {
            SequenceIterator it = Values.atomize(value.iterate(), at);
            return () -> {
                Item i = it.next();
                return i == null ? null : convert((AtomicValue) i, value, code, at);
            };
        };
    }

    /** Whether {@link #streamed} applies: the type is {@code T*} of an atomic {@code T}, outside compatibility mode. */
    boolean streams() {
        return atomic != null && !compatible && type.occurrence() == dev.rail8.xslt.xdm.Occurrence.ZERO_OR_MORE;
    }

    /** Whether each item of {@code held} is an atomic value the conversion leaves as it is. */
    private boolean unchanged(Items held, Ctx c, String code, int at) {
        SequenceIterator it = held.iterate();
        for (Item i; (i = it.next()) != null; ) {
            c.run.tick();
            if (!(i instanceof AtomicValue v) || convert(v, held, code, at) != v) return false;
        }
        return true;
    }

    private Sequence check(Sequence s, long n, Sequence original, String code, int at) {
        if (!type.occurrence().allows(n)) throw wrong(original, code, at);
        return s;
    }

    private AtomicValue convert(AtomicValue v, Sequence original, String code, int at) {
        if (atomic == BuiltInType.ANY_ATOMIC_TYPE) return v;
        BuiltInType t = v.type();
        if (t == BuiltInType.UNTYPED_ATOMIC && atomic != BuiltInType.ANY_ATOMIC_TYPE && atomic != BuiltInType.UNTYPED_ATOMIC) {
            if (atomic == BuiltInType.QNAME || atomic == BuiltInType.NOTATION) {
                throw Errors.type("XPTY0117", "an untyped value cannot be cast to the namespace-sensitive " + atomic, at);
            }
            try {
                return (AtomicValue) Casts.castAny(v, atomic == BuiltInType.NUMERIC ? BuiltInType.DOUBLE : atomic, null, at);
            } catch (dev.rail8.xslt.xdm.XdmError e) {
                // An XSLT declaration's type error names the declaration, whatever made the value fail.
                if (code.startsWith("XT")) throw wrong(original, code, at);
                throw e;
            }
        }
        if (t.derivesFrom(atomic)) return v;
        if (atomic == BuiltInType.DOUBLE && t.isNumeric()) return DoubleValue.of(Arith.toDouble(v));
        if (atomic == BuiltInType.FLOAT && (t.derivesFrom(BuiltInType.DECIMAL))) return FloatValue.of((float) Arith.toDouble(v));
        if (atomic == BuiltInType.STRING && t.derivesFrom(BuiltInType.ANY_URI)) return StringValue.of(v.stringValue());
        throw wrong(original, code, at);
    }

    private dev.rail8.xslt.xdm.XdmError wrong(Sequence value, String code, int at) {
        return Errors.type(code, "the value does not match the required type " + type, at);
    }
}
