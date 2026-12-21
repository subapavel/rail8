package dev.rail8.xslt.run;

import java.math.BigInteger;

/**
 * A format token of {@code xsl:number}, read and written as {@code fn:format-integer} reads and writes its primary token:
 * decimal digits of one Unicode family (their count the least number of digits written), a token that names a numbering
 * sequence, or else {@code 1}.
 */
public final class IntegerToken {

    private final Numbering.Picture picture;

    private IntegerToken(Numbering.Picture picture) { this.picture = picture; }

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
}
