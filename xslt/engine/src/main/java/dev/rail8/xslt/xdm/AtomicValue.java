package dev.rail8.xslt.xdm;

import java.util.function.UnaryOperator;

/**
 * An atomic value: a value of one of the primitive types' value spaces with its type annotation, a built-in atomic type
 * that is the primitive or derives from it. Values are immutable.
 */
public abstract sealed class AtomicValue implements Item
        permits StringValue, BooleanValue, IntegerValue, DecimalValue, DoubleValue, FloatValue, DurationValue,
        DateTimeValue, BinaryValue, QNameValue {

    /** The type annotation. */
    public abstract BuiltInType type();

    /** The canonical lexical form: the value cast to {@code xs:string}. */
    public abstract String stringValue();

    /**
     * Whether this value and {@code other} are the same key of a map (F&O 3.1 op:same-key): strings, URIs and untyped
     * values by code points; numbers by their exact values, NaN equal to NaN; other values of one primitive type by
     * equality, dates and times only when both or neither have a timezone.
     */
    public abstract boolean sameKey(AtomicValue other);

    /** A hash code that is equal for any two values that are the same key. */
    public abstract int keyHash();

    /**
     * The value of type {@code type} whose lexical form is {@code lexical}, after the whitespace the type's facet removes:
     * FORG0001 when it is not one. {@code namespaces} resolves a prefix for {@code xs:QName} and {@code xs:NOTATION},
     * giving null for an unbound one; the default namespace is the prefix {@code ""}. {@code type} is an atomic type that
     * a cast may target.
     */
    public static AtomicValue parse(BuiltInType type, String lexical, UnaryOperator<String> namespaces) {
        return switch (type.primitive()) {
            case STRING, UNTYPED_ATOMIC, ANY_URI -> StringValue.parse(type, lexical);
            case BOOLEAN -> BooleanValue.parse(lexical);
            case DECIMAL -> type == BuiltInType.DECIMAL ? DecimalValue.parse(lexical) : IntegerValue.parse(type, lexical);
            case DOUBLE -> DoubleValue.parse(lexical);
            case FLOAT -> FloatValue.parse(lexical);
            case DURATION -> DurationValue.parse(type, lexical);
            case DATE_TIME, DATE, TIME, G_YEAR_MONTH, G_YEAR, G_MONTH_DAY, G_DAY, G_MONTH -> DateTimeValue.parse(type, lexical);
            case HEX_BINARY, BASE64_BINARY -> BinaryValue.parse(type, lexical);
            case QNAME, NOTATION -> QNameValue.read(type, lexical, namespaces);
            default -> throw new IllegalArgumentException("not an atomic type a cast may target: " + type);
        };
    }

    private static final QName FORG0001 = QName.of(Namespaces.ERR, "FORG0001");

    /** FORG0001 for {@code lexical}, which is no lexical form of {@code type}. */
    static XdmError invalid(BuiltInType type, String lexical) {
        String shown = lexical.length() > 40 ? lexical.substring(0, 40) + "…" : lexical;
        return new XdmError(FORG0001, "\"" + shown + "\" is not a valid " + type, -1);
    }

    @Override
    public String toString() { return type() + "(\"" + stringValue() + "\")"; }
}
