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
        if (s.length() <= Charges.SMALL_BITS / 4) return new DecimalValue(new BigDecimal(s));
        int sign = s.charAt(0) == '+' || s.charAt(0) == '-' ? 1 : 0;
        int point = s.indexOf('.');
        StringBuilder digits = new StringBuilder(s.length()).append(s, sign, point < 0 ? s.length() : point);
        if (point >= 0) digits.append(s, point + 1, s.length());
        java.math.BigInteger unscaled = Charges.parse(digits, 0, digits.length());
        if (sign == 1 && s.charAt(0) == '-') unscaled = unscaled.negate();
        return new DecimalValue(new BigDecimal(unscaled, point < 0 ? 0 : s.length() - point - 1));
    }

    public BigDecimal value() { return value; }

    @Override
    public BuiltInType type() { return BuiltInType.DECIMAL; }

    /** Digits with no exponent, no trailing zero after the point, and no point at all when the value is whole. */
    @Override
    public String stringValue() {
        if (value.signum() == 0) return "0";
        Charges.strip(value);
        BigDecimal s = value.stripTrailingZeros();
        long bits = Charges.plainBits(s);
        Charges.text(bits, Charges.digits(bits) + 2);
        return s.toPlainString();
    }

    @Override
    public boolean sameKey(AtomicValue other) { return Numbers.sameKey(this, other); }

    @Override
    public int keyHash() { return Numbers.keyHash(value); }
}
