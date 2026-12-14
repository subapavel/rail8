package dev.rail8.xslt.xdm;

/**
 * The conversions of XPath 1.0 compatibility mode, which XSLT turns on for code with {@code version="1.0"}: an operand or
 * argument that expects one atomic value takes the first item of what it is given, a numeric one takes it through
 * {@code fn:number}, a string one through {@code fn:string}, and a general comparison compares numbers when either side
 * is a number. Their input is already atomized.
 */
public final class Compatibility {

    private Compatibility() { }

    /** {@code fn:number} of one value: the value as an {@code xs:double}, NaN when it cannot be cast to one. */
    public static DoubleValue number(AtomicValue v) {
        return switch (v) {
            case DoubleValue d -> d;
            case FloatValue f -> DoubleValue.of(f.value());
            case IntegerValue i -> DoubleValue.of(i.bigValue().doubleValue());
            case DecimalValue d -> DoubleValue.of(d.value().doubleValue());
            case BooleanValue b -> DoubleValue.of(b.value() ? 1 : 0);
            case StringValue s -> {
                try {
                    yield (DoubleValue) AtomicValue.parse(BuiltInType.DOUBLE, s.stringValue(), p -> null);
                } catch (XdmError e) {
                    yield DoubleValue.NaN;
                }
            }
            default -> DoubleValue.NaN;
        };
    }

    /** An operand of arithmetic: its first item as a number, NaN when it is empty. */
    public static DoubleValue arithmetic(Sequence atomized) {
        Item first = atomized.first();
        return first == null ? DoubleValue.NaN : number((AtomicValue) first);
    }

    /** An argument for a parameter of type {@code xs:string} or {@code xs:string?}: its first item's string, "" when it is empty. */
    public static StringValue string(Sequence atomized) {
        Item first = atomized.first();
        return StringValue.of(first == null ? "" : ((AtomicValue) first).stringValue());
    }

    /**
     * The two values a general comparison compares, in that order: both as numbers when either is numeric, else as they
     * are.
     */
    public static AtomicValue[] comparands(AtomicValue a, AtomicValue b) {
        if (a.type().isNumeric() || b.type().isNumeric()) return new AtomicValue[] {number(a), number(b)};
        return new AtomicValue[] {a, b};
    }
}
