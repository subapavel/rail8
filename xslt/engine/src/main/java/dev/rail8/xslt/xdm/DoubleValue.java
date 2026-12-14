package dev.rail8.xslt.xdm;

/** An {@code xs:double}: an IEEE 754 double. */
public final class DoubleValue extends AtomicValue {

    public static final DoubleValue NaN = new DoubleValue(Double.NaN);
    public static final DoubleValue ZERO = new DoubleValue(0);

    private final double value;

    private DoubleValue(double value) { this.value = value; }

    public static DoubleValue of(double value) { return Double.isNaN(value) ? NaN : new DoubleValue(value); }

    /** The XSD 1.1 lexical form of a double, around whitespace, rounded to the nearest; FORG0001 otherwise. */
    static DoubleValue parse(String lexical) {
        String s = XmlChars.trim(lexical);
        if (!Numbers.isFloating(s)) throw invalid(BuiltInType.DOUBLE, lexical);
        return of(switch (s) {
            case "INF", "+INF" -> Double.POSITIVE_INFINITY;
            case "-INF" -> Double.NEGATIVE_INFINITY;
            case "NaN" -> Double.NaN;
            default -> Double.parseDouble(s);
        });
    }

    public double value() { return value; }

    @Override
    public BuiltInType type() { return BuiltInType.DOUBLE; }

    @Override
    public String stringValue() { return Numbers.canonical(value, Double.toString(value)); }

    @Override
    public boolean sameKey(AtomicValue other) { return Numbers.sameKey(this, other); }

    @Override
    public int keyHash() { return Numbers.keyHash(value); }
}
