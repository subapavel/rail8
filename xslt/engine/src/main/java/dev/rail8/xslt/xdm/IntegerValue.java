package dev.rail8.xslt.xdm;

import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * An {@code xs:integer} or a value of a type derived from it. A value that fits a {@code long} is held as one; only a
 * larger one carries a {@link BigInteger}.
 */
public final class IntegerValue extends AtomicValue implements Comparable<IntegerValue> {

    private static final int CACHE_LOW = -128;
    private static final int CACHE_HIGH = 1024;
    private static final IntegerValue[] CACHE = new IntegerValue[CACHE_HIGH - CACHE_LOW + 1];

    static {
        for (int i = 0; i < CACHE.length; i++) CACHE[i] = new IntegerValue(CACHE_LOW + i, null, BuiltInType.INTEGER);
    }

    public static final IntegerValue ZERO = of(0);
    public static final IntegerValue ONE = of(1);

    private final long value;
    private final BigInteger big;
    private final BuiltInType type;

    private IntegerValue(long value, BigInteger big, BuiltInType type) {
        this.value = value;
        this.big = big;
        this.type = type;
    }

    /** An {@code xs:integer}. */
    public static IntegerValue of(long value) {
        return value >= CACHE_LOW && value <= CACHE_HIGH ? CACHE[(int) value - CACHE_LOW] : new IntegerValue(value, null, BuiltInType.INTEGER);
    }

    /** An {@code xs:integer}. */
    public static IntegerValue of(BigInteger value) {
        return value.bitLength() < 64 ? of(value.longValue()) : new IntegerValue(0, value, BuiltInType.INTEGER);
    }

    /** A value of {@code type}, an integer type: FORG0001 when it is outside the type's range. */
    public static IntegerValue of(BigInteger value, BuiltInType type) {
        BigInteger min = type.min();
        BigInteger max = type.max();
        if (min != null && value.compareTo(min) < 0 || max != null && value.compareTo(max) > 0) {
            throw XdmError.of("FORG0001", value + " is outside the range of " + type);
        }
        if (type == BuiltInType.INTEGER) return of(value);
        return value.bitLength() < 64 ? new IntegerValue(value.longValue(), null, type) : new IntegerValue(0, value, type);
    }

    /** A value of {@code type}, an integer type: FORG0001 when it is outside the type's range. */
    public static IntegerValue of(long value, BuiltInType type) {
        if (type == BuiltInType.INTEGER) return of(value);
        boolean inRange = switch (type) {
            case LONG -> true;
            case INT -> value == (int) value;
            case SHORT -> value == (short) value;
            case BYTE -> value == (byte) value;
            case NON_POSITIVE_INTEGER -> value <= 0;
            case NEGATIVE_INTEGER -> value < 0;
            case NON_NEGATIVE_INTEGER, UNSIGNED_LONG -> value >= 0;
            case POSITIVE_INTEGER -> value > 0;
            case UNSIGNED_INT -> value >= 0 && value <= 0xFFFF_FFFFL;
            case UNSIGNED_SHORT -> value >= 0 && value <= 0xFFFF;
            case UNSIGNED_BYTE -> value >= 0 && value <= 0xFF;
            default -> throw new IllegalArgumentException("not an integer type: " + type);
        };
        if (!inRange) throw XdmError.of("FORG0001", value + " is outside the range of " + type);
        return new IntegerValue(value, null, type);
    }

    /** An optional sign and digits, around whitespace; FORG0001 otherwise or outside the type's range. */
    static IntegerValue parse(BuiltInType type, String lexical) {
        int from = 0;
        int to = lexical.length();
        while (from < to && XmlChars.isSpace(lexical.charAt(from))) from++;
        while (to > from && XmlChars.isSpace(lexical.charAt(to - 1))) to--;
        int i = from;
        boolean negative = false;
        if (i < to && (lexical.charAt(i) == '+' || lexical.charAt(i) == '-')) negative = lexical.charAt(i++) == '-';
        if (i == to) throw invalid(type, lexical);
        if (to - i <= 18) {
            long v = 0;
            for (; i < to; i++) {
                int d = lexical.charAt(i) - '0';
                if (d < 0 || d > 9) throw invalid(type, lexical);
                v = v * 10 + d;
            }
            return of(negative ? -v : v, type);
        }
        if (!Numbers.digits(lexical, i, to)) throw invalid(type, lexical);
        BigInteger v = Charges.parse(lexical, i, to);
        return of(negative ? v.negate() : v, type);
    }

    /** Whether the value fits a {@code long}. */
    public boolean isLong() { return big == null; }

    /** The value; only when {@link #isLong()}. */
    public long longValue() { return value; }

    public BigInteger bigValue() { return big != null ? big : BigInteger.valueOf(value); }

    public BigDecimal decimalValue() { return big != null ? new BigDecimal(big) : BigDecimal.valueOf(value); }

    public int signum() { return big != null ? big.signum() : Long.signum(value); }

    @Override
    public int compareTo(IntegerValue o) {
        if (big == null && o.big == null) return Long.compare(value, o.value);
        BigInteger x = bigValue();
        BigInteger y = o.bigValue();
        Charges.charge(Charges.linear(Math.min(x.bitLength(), y.bitLength())), 0);
        return x.compareTo(y);
    }

    @Override
    public BuiltInType type() { return type; }

    @Override
    public String stringValue() {
        if (big == null) return Long.toString(value);
        long bits = big.bitLength();
        Charges.text(bits, Charges.digits(bits) + 1);
        return big.toString();
    }

    @Override
    public boolean sameKey(AtomicValue other) {
        if (other instanceof IntegerValue o) return compareTo(o) == 0;
        return Numbers.sameKey(this, other);
    }

    @Override
    public int keyHash() { return big == null ? Long.hashCode(value) : Numbers.keyHash(new BigDecimal(big)); }
}
