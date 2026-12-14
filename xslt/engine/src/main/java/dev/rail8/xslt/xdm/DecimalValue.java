package dev.rail8.xslt.xdm;

import java.math.BigDecimal;

/** An {@code xs:decimal}, of any precision. An integer is an {@link IntegerValue}. */
public final class DecimalValue extends AtomicValue {

    private final BigDecimal value;

    private DecimalValue(BigDecimal value) { this.value = value; }

    public static DecimalValue of(BigDecimal value) { return new DecimalValue(value); }

    /** An optional sign, digits and at most one point, around whitespace; FORG0001 otherwise. */
    static DecimalValue parse(String lexical) {
        String s = XmlChars.trim(lexical);
        if (!Numbers.isDecimal(s)) throw invalid(BuiltInType.DECIMAL, lexical);
        return new DecimalValue(new BigDecimal(s));
    }

    public BigDecimal value() { return value; }

    @Override
    public BuiltInType type() { return BuiltInType.DECIMAL; }

    /** Digits with no exponent, no trailing zero after the point, and no point at all when the value is whole. */
    @Override
    public String stringValue() {
        if (value.signum() == 0) return "0";
        BigDecimal s = value.stripTrailingZeros();
        return s.toPlainString();
    }

    @Override
    public boolean sameKey(AtomicValue other) { return Numbers.sameKey(this, other); }

    @Override
    public int keyHash() { return Numbers.keyHash(value); }
}
