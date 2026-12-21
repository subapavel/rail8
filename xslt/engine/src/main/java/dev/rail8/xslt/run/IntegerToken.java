package dev.rail8.xslt.run;

import java.math.BigInteger;
import java.util.function.LongConsumer;

/**
 * A format token of {@code xsl:number}, read and written as {@code fn:format-integer} reads and writes its primary token:
 * decimal digits of one Unicode family (their count the least number of digits written), a token that names a numbering
 * sequence, or else {@code 1}.
 */
public final class IntegerToken {

    private final Numbering.Picture picture;

    private IntegerToken(Numbering.Picture picture) { this.picture = picture; }

    /**
     * Reads the Unicode names some pictures count by, as a stylesheet compiles: for the picture {@code format} when it
     * may count by them, and always when the picture is not known until the stylesheet runs ({@code format} null).
     */
    public static void readNames(String format) {
        if (format == null) Numbering.readNames();
        else Numbering.readNamesFor(format);
    }

    /**
     * The picture of {@code token}, a run of letters and digits; {@code ordinal} asks for ordinal numbers in
     * {@code variant} (null for the usual one), and a positive {@code groupingSize} puts the code point
     * {@code separator} between groups of that many decimal digits.
     */
    public static IntegerToken of(String token, boolean ordinal, String variant, int separator, int groupingSize) {
        // digits of one family are a valid picture, so the error code given to the parse is never raised
        Numbering.Picture p = decimal(token) ? Numbering.Picture.token(token, ordinal, variant, "XTDE0030", -1)
                : Numbering.Picture.known(token, ordinal, variant);
        if (p == null) p = new Numbering.Picture(Numbering.DIGITS, Numbering.LOWER, Numbering.ONE, ordinal, variant, 0);
        if (groupingSize > 0) {
            Numbering.Digits d = p.digits() != null ? p.digits() : Numbering.ONE;
            d = new Numbering.Digits(d.zero(), d.mandatory(), d.total(), groupingSize, separator, new int[0], new int[0]);
            p = new Numbering.Picture(p.kind(), p.letterCase(), d, ordinal, variant, p.one());
        }
        return new IntegerToken(p);
    }

    /** Whether {@code t} is decimal digits of one family. */
    private static boolean decimal(String t) {
        int zero = -1;
        for (int i = 0; i < t.length(); ) {
            int c = t.codePointAt(i);
            i += Character.charCount(c);
            if (Character.getType(c) != Character.DECIMAL_DIGIT_NUMBER) return false;
            int z = c - Character.digit(c, 10);
            if (zero >= 0 && z != zero) return false;
            zero = z;
        }
        return zero >= 0;
    }

    /** {@code value} written by this picture, in {@code language} where its sequence has words (null for English). */
    public String format(BigInteger value, String language) { return picture.format(value, language); }

    /**
     * Appends {@code value}, written as {@link #format} writes it, to {@code b}, and tells {@code built} its bytes, two
     * per char, before they are added. Decimal digits of a number not below zero are written straight into {@code b};
     * any other piece is made first, and is no longer than a constant or the token's own digits.
     */
    public void append(StringBuilder b, long value, String language, LongConsumer built) {
        Numbering.Digits d = picture.digits();
        if (value >= 0 && picture.kind() == Numbering.DIGITS && !picture.ordinal() && d.positions().length == 0) {
            built.accept(2L * d.chars(value));
            d.append(b, value);
            return;
        }
        String s = picture.format(BigInteger.valueOf(value), language);
        built.accept(2L * s.length());
        b.append(s);
    }

    /**
     * {@link #append(StringBuilder, long, String, LongConsumer)} for any integer. A number of more than 62 bits is written
     * in decimal digits, as many as its bits allow: {@code built} is told a bound of their bytes before they are made.
     */
    public void append(StringBuilder b, BigInteger value, String language, LongConsumer built) {
        if (value.bitLength() <= 62) {
            append(b, value.longValue(), language, built);
            return;
        }
        Numbering.Digits d = picture.digits() != null ? picture.digits() : Numbering.ONE;
        // the digits as many as the bits allow, the grouping separators among them, a sign and an ordinal's ending
        built.accept(2L * (d.charsOf((long) (value.bitLength() * LOG10_2) + 1) + 32));
        b.append(picture.format(value, language));
    }

    /** log10(2), for the number of decimal digits a number of a given bit length has at most. */
    private static final double LOG10_2 = 0.30102999566398120;
}
