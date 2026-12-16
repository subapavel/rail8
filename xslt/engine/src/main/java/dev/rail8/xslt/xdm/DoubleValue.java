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
            default -> {
                double fast = fast(s);
                yield Double.isNaN(fast) ? Double.parseDouble(s) : fast;
            }
        });
    }

    /** The powers of ten that a double holds exactly. */
    private static final double[] TENS = {1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9, 1e10, 1e11, 1e12, 1e13, 1e14,
        1e15, 1e16, 1e17, 1e18, 1e19, 1e20, 1e21, 1e22};

    /**
     * A decimal of at most 15 digits with no exponent, rounded to the nearest double without allocating: its digits are
     * exact in a double and one division by an exact power of ten rounds once. NaN for any other form.
     */
    private static double fast(String s) {
        int i = 0;
        int n = s.length();
        boolean minus = false;
        if (i < n && (s.charAt(i) == '-' || s.charAt(i) == '+')) minus = s.charAt(i++) == '-';
        long digits = 0;
        int count = 0;
        int scale = -1;
        for (; i < n; i++) {
            char ch = s.charAt(i);
            if (ch == '.' && scale < 0) {
                scale = 0;
            } else if (ch >= '0' && ch <= '9') {
                if (digits == 0 && ch == '0') {
                    if (scale >= 0) scale++;
                    continue;
                }
                if (++count > 15) return Double.NaN;
                digits = digits * 10 + (ch - '0');
                if (scale >= 0) scale++;
            } else {
                return Double.NaN;
            }
        }
        if (scale > 22) return Double.NaN;
        double v = scale > 0 ? digits / TENS[scale] : digits;
        return minus ? -v : v;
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
