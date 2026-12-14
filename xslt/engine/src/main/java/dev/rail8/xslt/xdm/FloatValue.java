package dev.rail8.xslt.xdm;

/** An {@code xs:float}: an IEEE 754 single. */
public final class FloatValue extends AtomicValue {

    private final float value;

    private FloatValue(float value) { this.value = value; }

    public static FloatValue of(float value) { return new FloatValue(value); }

    /** The XSD 1.1 lexical form of a float, around whitespace, rounded to the nearest float; FORG0001 otherwise. */
    static FloatValue parse(String lexical) {
        String s = XmlChars.trim(lexical);
        if (!Numbers.isFloating(s)) throw invalid(BuiltInType.FLOAT, lexical);
        return of(switch (s) {
            case "INF", "+INF" -> Float.POSITIVE_INFINITY;
            case "-INF" -> Float.NEGATIVE_INFINITY;
            case "NaN" -> Float.NaN;
            default -> Float.parseFloat(s);
        });
    }

    public float value() { return value; }

    @Override
    public BuiltInType type() { return BuiltInType.FLOAT; }

    @Override
    public String stringValue() { return Numbers.canonical(value, Float.toString(value)); }

    @Override
    public boolean sameKey(AtomicValue other) { return Numbers.sameKey(this, other); }

    @Override
    public int keyHash() { return Numbers.keyHash(value); }
}
