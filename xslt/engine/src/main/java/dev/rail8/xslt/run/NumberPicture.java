package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.DecimalValue;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.FloatValue;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.XdmError;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * A picture of {@code fn:format-number} analysed under one decimal format: what it says for positive numbers and for
 * negative ones, and the decimal format that writes them.
 */
final class NumberPicture {

    /** What one sub-picture says: as the variables of the analysis phase, each named as there. */
    private record Sub(String prefix, String suffix, int[] integerGroups, int regular, int[] fractionGroups,
            int minInteger, int scaling, int minFraction, int maxFraction, int minExponent, int multiplier) { }

    private final DecimalFormats.Format format;
    private final Sub positive;
    private final Sub negative;

    private NumberPicture(DecimalFormats.Format format, Sub positive, Sub negative) {
        this.format = format;
        this.positive = positive;
        this.negative = negative;
    }

    /** The picture {@code picture} under {@code format}; FODF1310 when it breaks the rules of the syntax. */
    static NumberPicture parse(String picture, DecimalFormats.Format format, int at) {
        int[] cps = picture.codePoints().toArray();
        int split = -1;
        for (int i = 0; i < cps.length; i++) {
            if (cps[i] == format.patternSeparator()) {
                if (split >= 0) throw bad(picture, "has more than one pattern separator", at);
                split = i;
            }
        }
        if (split < 0) {
            Sub p = sub(cps, 0, cps.length, format, picture, at);
            Sub n = new Sub(Character.toString(format.minusSign()) + p.prefix, p.suffix, p.integerGroups, p.regular,
                    p.fractionGroups, p.minInteger, p.scaling, p.minFraction, p.maxFraction, p.minExponent, p.multiplier);
            return new NumberPicture(format, p, n);
        }
        return new NumberPicture(format, sub(cps, 0, split, format, picture, at), sub(cps, split + 1, cps.length, format, picture, at));
    }

    private static XdmError bad(String picture, String why, int at) {
        return XdmError.at("FODF1310", "the picture '" + picture + "' " + why, at);
    }

    private static boolean digit(int c, DecimalFormats.Format f) { return c >= f.zeroDigit() && c <= f.zeroDigit() + 9; }

    /** Whether {@code c} is active, not counting the exponent separator. */
    private static boolean active(int c, DecimalFormats.Format f) {
        return digit(c, f) || c == f.decimalSeparator() || c == f.groupingSeparator() || c == f.digit() || c == f.patternSeparator();
    }

    /** The analysis of the sub-picture {@code cps[from, to)}. */
    private static Sub sub(int[] cps, int from, int to, DecimalFormats.Format f, String picture, int at) {
        int n = to - from;
        int[] c = new int[n];
        System.arraycopy(cps, from, c, 0, n);
        // which characters are active: an exponent separator is when an active character precedes and follows it
        boolean[] act = new boolean[n];
        int firstActive = -1;
        int lastActive = -1;
        for (int i = 0; i < n; i++) {
            if (active(c[i], f)) {
                act[i] = true;
                if (firstActive < 0) firstActive = i;
                lastActive = i;
            }
        }
        int exponent = -1;
        for (int i = 0; i < n; i++) {
            if (c[i] == f.exponentSeparator() && i > firstActive && i < lastActive && firstActive >= 0) {
                if (exponent >= 0) throw bad(picture, "has more than one exponent separator", at);
                exponent = i;
                act[i] = true;
            }
        }
        int decimal = -1;
        int percent = 0;
        int perMille = 0;
        for (int i = 0; i < n; i++) {
            if (c[i] == f.decimalSeparator()) {
                if (decimal >= 0) throw bad(picture, "has more than one decimal separator", at);
                decimal = i;
            } else if (c[i] == f.percent()) {
                percent++;
            } else if (c[i] == f.perMille()) {
                perMille++;
            }
            if (!act[i] && i > firstActive && i < lastActive) throw bad(picture, "has a passive character between active ones", at);
            if (c[i] == f.groupingSeparator() && i + 1 < n && c[i + 1] == f.groupingSeparator()) {
                throw bad(picture, "has two grouping separators side by side", at);
            }
        }
        if (percent + perMille > 1) throw bad(picture, "has more than one percent or per-mille sign", at);
        if (exponent >= 0 && percent + perMille > 0) throw bad(picture, "has both an exponent and a percent or per-mille sign", at);
        int mantissaEnd = exponent >= 0 ? exponent : n;
        int integerEnd = decimal >= 0 ? decimal : mantissaEnd;
        boolean anyDigit = false;
        for (int i = 0; i < mantissaEnd; i++) anyDigit |= digit(c[i], f) || c[i] == f.digit();
        if (!anyDigit) throw bad(picture, "has no digit in its mantissa", at);
        if (decimal >= 0) {
            if (decimal > 0 && c[decimal - 1] == f.groupingSeparator() || decimal + 1 < n && c[decimal + 1] == f.groupingSeparator()) {
                throw bad(picture, "has a grouping separator next to the decimal separator", at);
            }
        } else {
            for (int i = integerEnd - 1; i >= 0; i--) {
                if (!act[i]) continue;
                if (c[i] == f.groupingSeparator()) throw bad(picture, "ends its integer part with a grouping separator", at);
                break;
            }
        }
        // the integer part
        int digitsSeen = 0;
        int mandatory = 0;
        int integerDigits = 0;
        for (int i = 0; i < integerEnd; i++) {
            if (digit(c[i], f)) {
                mandatory++;
                integerDigits++;
            } else if (c[i] == f.digit()) {
                if (mandatory > 0) throw bad(picture, "has an optional digit after a mandatory one in its integer part", at);
                integerDigits++;
            }
        }
        int groups = 0;
        for (int i = 0; i < integerEnd; i++) if (c[i] == f.groupingSeparator()) groups++;
        int[] integerGroups = new int[groups];
        int g = 0;
        for (int i = 0; i < integerEnd; i++) {
            if (digit(c[i], f) || c[i] == f.digit()) digitsSeen++;
            else if (c[i] == f.groupingSeparator()) integerGroups[g++] = integerDigits - digitsSeen;
        }
        int regular = regular(integerGroups, integerDigits);
        // the fractional part
        int minFraction = 0;
        int maxFraction = 0;
        int[] fractionGroups = new int[0];
        if (decimal >= 0) {
            boolean optional = false;
            int fg = 0;
            for (int i = decimal + 1; i < mantissaEnd; i++) if (c[i] == f.groupingSeparator()) fg++;
            fractionGroups = new int[fg];
            fg = 0;
            for (int i = decimal + 1; i < mantissaEnd; i++) {
                if (digit(c[i], f)) {
                    if (optional) throw bad(picture, "has a mandatory digit after an optional one in its fractional part", at);
                    minFraction++;
                    maxFraction++;
                } else if (c[i] == f.digit()) {
                    optional = true;
                    maxFraction++;
                } else if (c[i] == f.groupingSeparator()) {
                    fractionGroups[fg++] = maxFraction;
                }
            }
        }
        // the exponent part
        int minExponent = 0;
        if (exponent >= 0) {
            for (int i = exponent + 1; i < n; i++) {
                if (digit(c[i], f)) minExponent++;
                else if (act[i]) throw bad(picture, "has an active character in its exponent that is not a digit", at);
            }
            if (minExponent == 0) throw bad(picture, "has no digit in its exponent", at);
        }
        int minInteger = mandatory;
        if (minInteger == 0 && maxFraction == 0) {
            if (exponent >= 0) {
                minFraction = 1;
                maxFraction = 1;
            } else {
                minInteger = 1;
            }
        }
        if (exponent >= 0 && minInteger == 0 && integerDigits > mandatory) minInteger = 1;
        if (minInteger == 0 && minFraction == 0) minFraction = 1;
        StringBuilder prefix = new StringBuilder();
        StringBuilder suffix = new StringBuilder();
        for (int i = 0; i < firstActive; i++) prefix.appendCodePoint(c[i]);
        for (int i = lastActive + 1; i < n; i++) suffix.appendCodePoint(c[i]);
        int multiplier = percent > 0 ? 100 : perMille > 0 ? 1000 : 1;
        return new Sub(prefix.toString(), suffix.toString(), integerGroups, regular, fractionGroups, minInteger, mandatory,
                minFraction, maxFraction, minExponent, multiplier);
    }

    /** The grouping size when the integer part's separators are regular, 0 otherwise. */
    private static int regular(int[] positions, int digits) {
        int n = positions.length;
        if (n == 0) return 0;
        int g = positions[n - 1];
        if (g <= 0) return 0;
        for (int k = 0; k < n; k++) if (positions[n - 1 - k] != g * (k + 1)) return 0;
        return (long) g * (n + 1) >= digits ? g : 0;
    }

    /** {@code v}, a number, formatted by this picture; NaN when it is null. */
    String format(AtomicValue v) {
        BigDecimal x;
        boolean minus;
        switch (v) {
            case null -> {
                return format.nan();
            }
            case DoubleValue d -> {
                double y = d.value();
                if (Double.isNaN(y)) return format.nan();
                minus = y < 0 || y == 0 && 1 / y < 0;
                Sub s = minus ? negative : positive;
                y = Math.abs(y) * s.multiplier;
                if (Double.isInfinite(y)) return s.prefix + format.infinity() + s.suffix;
                x = new BigDecimal(Double.toString(y));
            }
            case FloatValue d -> {
                float y = d.value();
                if (Float.isNaN(y)) return format.nan();
                minus = y < 0 || y == 0 && 1 / y < 0;
                Sub s = minus ? negative : positive;
                y = Math.abs(y) * s.multiplier;
                if (Float.isInfinite(y)) return s.prefix + format.infinity() + s.suffix;
                x = new BigDecimal(Float.toString(y));
            }
            case IntegerValue i -> {
                minus = i.signum() < 0;
                x = i.decimalValue().abs().multiply(BigDecimal.valueOf((minus ? negative : positive).multiplier));
            }
            case DecimalValue d -> {
                minus = d.value().signum() < 0;
                x = d.value().abs().multiply(BigDecimal.valueOf((minus ? negative : positive).multiplier));
            }
            default -> throw new IllegalStateException("not a number: " + v.type());
        }
        dev.rail8.xslt.xdm.Charges.work(dev.rail8.xslt.xdm.Charges.plainBits(x), 3);
        return write(x, minus ? negative : positive);
    }

    /** The absolute value {@code x}, already multiplied, written by {@code s} with its prefix and suffix. */
    private String write(BigDecimal x, Sub s) {
        long exponent = 0;
        BigDecimal m = x;
        if (s.minExponent > 0 && x.signum() != 0) {
            exponent = (long) x.precision() - x.scale() - s.scaling;
            m = x.movePointLeft((int) exponent);
        }
        // rounding may carry the mantissa to a power of ten: it is written so, with the exponent as it was
        BigDecimal r = m.setScale(s.maxFraction, RoundingMode.HALF_EVEN);
        String plain = r.signum() == 0 ? "" : r.stripTrailingZeros().toPlainString();
        int dot = plain.indexOf('.');
        String integer = dot < 0 ? plain : plain.substring(0, dot);
        String fraction = dot < 0 ? "" : plain.substring(dot + 1);
        if (integer.equals("0")) integer = "";
        StringBuilder b = new StringBuilder(s.prefix.length() + integer.length() * 2 + fraction.length() + s.suffix.length() + 8);
        b.append(s.prefix);
        int digits = Math.max(integer.length(), s.minInteger);
        for (int i = 0; i < digits; i++) {
            int fromRight = digits - i;
            if (i > 0 && grouped(s, fromRight)) b.appendCodePoint(format.groupingSeparator());
            int k = i - (digits - integer.length());
            b.appendCodePoint(format.zeroDigit() + (k < 0 ? 0 : integer.charAt(k) - '0'));
        }
        int fractionDigits = Math.max(fraction.length(), s.minFraction);
        if (fractionDigits > 0) {
            b.appendCodePoint(format.decimalSeparator());
            for (int i = 0; i < fractionDigits; i++) {
                if (i > 0) for (int p : s.fractionGroups) if (p == i) b.appendCodePoint(format.groupingSeparator());
                b.appendCodePoint(format.zeroDigit() + (i < fraction.length() ? fraction.charAt(i) - '0' : 0));
            }
        }
        if (s.minExponent > 0) {
            b.appendCodePoint(format.exponentSeparator());
            if (exponent < 0) b.appendCodePoint(format.minusSign());
            String e = Long.toString(Math.abs(exponent));
            for (int i = e.length(); i < s.minExponent; i++) b.appendCodePoint(format.zeroDigit());
            for (int i = 0; i < e.length(); i++) b.appendCodePoint(format.zeroDigit() + e.charAt(i) - '0');
        }
        return b.append(s.suffix).toString();
    }

    /** Whether a grouping separator goes before the integer digit that has {@code fromRight} - 1 digits after it. */
    private static boolean grouped(Sub s, int fromRight) {
        if (s.regular > 0) return fromRight % s.regular == 0;
        for (int p : s.integerGroups) if (p == fromRight) return true;
        return false;
    }
}
