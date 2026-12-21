package dev.rail8.xslt.xdm;

import java.math.BigDecimal;

/** What the four numeric types share: exact comparison as map keys, and the lexical forms of numbers. */
final class Numbers {

    private Numbers() { }

    /** Whether {@code v} is a numeric value. */
    static boolean isNumeric(AtomicValue v) {
        return v instanceof IntegerValue || v instanceof DecimalValue || v instanceof DoubleValue || v instanceof FloatValue;
    }

    /** The value as a double, or NaN: only for a double or a float. */
    private static double asDouble(AtomicValue v) {
        return v instanceof DoubleValue d ? d.value() : ((FloatValue) v).value();
    }

    /** Whether two numeric values are the same key: equal exact values, NaN equal to NaN, both zeros equal. */
    static boolean sameKey(AtomicValue a, AtomicValue b) {
        if (!isNumeric(b)) return false;
        boolean aFloating = a instanceof DoubleValue || a instanceof FloatValue;
        boolean bFloating = b instanceof DoubleValue || b instanceof FloatValue;
        if (aFloating && bFloating) {
            double x = asDouble(a);
            double y = asDouble(b);
            return x == y || Double.isNaN(x) && Double.isNaN(y);
        }
        if (a instanceof IntegerValue x && b instanceof IntegerValue y) return x.compareTo(y) == 0;
        if (aFloating && !Double.isFinite(asDouble(a)) || bFloating && !Double.isFinite(asDouble(b))) return false;
        BigDecimal x = exact(a);
        BigDecimal y = exact(b);
        Charges.compare(x, y);
        return x.compareTo(y) == 0;
    }

    /** The exact value of a finite numeric value. */
    static BigDecimal exact(AtomicValue v) {
        return switch (v) {
            case IntegerValue i -> i.decimalValue();
            case DecimalValue d -> d.value();
            case DoubleValue d -> new BigDecimal(d.value());
            case FloatValue f -> new BigDecimal(f.value());
            default -> throw new IllegalArgumentException(v.type().toString());
        };
    }

    /** A hash equal for numeric values that are the same key. */
    static int keyHash(double d) {
        if (Double.isNaN(d)) return 0x7ff8_0000;
        if (Double.isInfinite(d)) return d > 0 ? 0x7ff0_0000 : 0xfff0_0000;
        if (d == Math.rint(d) && Math.abs(d) < 0x1p63) return Long.hashCode((long) d);
        return new BigDecimal(d).stripTrailingZeros().hashCode();
    }

    /** A hash equal for numeric values that are the same key. */
    static int keyHash(BigDecimal d) {
        Charges.strip(d);
        BigDecimal s = d.stripTrailingZeros();
        // a whole number from 10^19 up is past a long, and hashes as a decimal whatever its digits
        if (s.scale() <= 0 && s.scale() > -19) {
            java.math.BigInteger whole = s.toBigIntegerExact();
            if (whole.bitLength() < 64) return Long.hashCode(whole.longValue());
        }
        return s.hashCode();
    }

    /** Whether {@code s[from, to)} holds one digit or more, and nothing else. */
    static boolean digits(String s, int from, int to) {
        if (from >= to) return false;
        for (int i = from; i < to; i++) if (s.charAt(i) < '0' || s.charAt(i) > '9') return false;
        return true;
    }

    /** Whether {@code s} is an XSD decimal numeral: a sign, then digits with at most one point, one digit or more. */
    static boolean isDecimal(String s) {
        int i = s.startsWith("+") || s.startsWith("-") ? 1 : 0;
        int point = s.indexOf('.', i);
        if (point < 0) return digits(s, i, s.length());
        return (point == i || digits(s, i, point)) && (point + 1 == s.length() || digits(s, point + 1, s.length()))
                && s.length() - i > 1;
    }

    /** Whether {@code s} is an XSD 1.1 lexical form of a float or a double. */
    static boolean isFloating(String s) {
        switch (s) {
            case "INF", "+INF", "-INF", "NaN" -> { return true; }
            default -> { }
        }
        int e = Math.max(s.indexOf('e'), s.indexOf('E'));
        if (e < 0) return isDecimal(s);
        int exp = e + 1 < s.length() && (s.charAt(e + 1) == '+' || s.charAt(e + 1) == '-') ? e + 2 : e + 1;
        return isDecimal(s.substring(0, e)) && digits(s, exp, s.length());
    }

    /**
     * The canonical form of a float or double, given Java's shortest form of it: plain decimal digits when its magnitude
     * is at least 1e-6 and below 1e6, else a mantissa of one digit, a point, one digit or more and an exponent.
     */
    static String canonical(double d, String java) {
        if (Double.isNaN(d)) return "NaN";
        if (Double.isInfinite(d)) return d > 0 ? "INF" : "-INF";
        if (d == 0) return 1 / d < 0 ? "-0" : "0";
        boolean negative = java.charAt(0) == '-';
        String s = negative ? java.substring(1) : java;
        int e = s.indexOf('E');
        int exponent = e < 0 ? 0 : Integer.parseInt(s.substring(e + 1));
        String mantissa = e < 0 ? s : s.substring(0, e);
        int point = mantissa.indexOf('.');
        StringBuilder digits = new StringBuilder(mantissa.length()).append(mantissa, 0, point).append(mantissa, point + 1, mantissa.length());
        int pointAt = point + exponent;
        int lead = 0;
        while (lead < digits.length() - 1 && digits.charAt(lead) == '0') lead++;
        digits.delete(0, lead);
        pointAt -= lead;
        int end = digits.length();
        while (end > 1 && digits.charAt(end - 1) == '0') end--;
        digits.setLength(end);
        StringBuilder out = new StringBuilder(24);
        if (negative) out.append('-');
        double magnitude = Math.abs(d);
        if (magnitude >= 1e-6 && magnitude < 1e6) {
            if (pointAt <= 0) {
                out.append("0.");
                out.repeat('0', -pointAt).append(digits);
            } else if (pointAt >= digits.length()) {
                out.append(digits).repeat('0', pointAt - digits.length());
            } else {
                out.append(digits, 0, pointAt).append('.').append(digits, pointAt, digits.length());
            }
        } else {
            out.append(digits.charAt(0)).append('.');
            if (digits.length() > 1) out.append(digits, 1, digits.length());
            else out.append('0');
            out.append('E').append(pointAt - 1);
        }
        return out.toString();
    }
}
