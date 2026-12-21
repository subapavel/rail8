package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.IntegerToken;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongConsumer;

/**
 * The number to string conversion of {@code xsl:number}: a sequence of numbers, each a {@code Long}, a {@code BigInteger}
 * or the text {@code NaN}, written by the format tokens of a format string. Each token writes its numbers as
 * {@code fn:format-integer} writes them by the same token ({@link IntegerToken}).
 */
final class Numbering {

    private Numbering() { }

    /** The format string, split: the prefix, the format tokens with the separator before each, and the suffix. */
    record Format(String prefix, String[] tokens, String[] separators, String suffix) { }

    /** {@code format} split into its tokens. */
    static Format parse(String format) {
        List<String> tokens = new ArrayList<>();
        List<String> separators = new ArrayList<>();
        String prefix = "";
        String pending = null;
        int i = 0;
        while (i < format.length()) {
            int start = i;
            boolean alnum = alphanumeric(format.codePointAt(i));
            while (i < format.length() && alphanumeric(format.codePointAt(i)) == alnum) i += Character.charCount(format.codePointAt(i));
            String t = format.substring(start, i);
            if (!alnum) {
                pending = t;
            } else {
                if (tokens.isEmpty()) prefix = pending == null ? "" : pending;
                separators.add(pending == null ? "" : pending);
                tokens.add(t);
                pending = null;
            }
        }
        String suffix = pending == null ? "" : pending;
        if (tokens.isEmpty() && pending != null) prefix = pending;
        return new Format(prefix, tokens.toArray(new String[0]), separators.toArray(new String[0]), suffix);
    }

    private static boolean alphanumeric(int cp) {
        return switch (Character.getType(cp)) {
            case Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER, Character.UPPERCASE_LETTER,
                 Character.LOWERCASE_LETTER, Character.TITLECASE_LETTER, Character.MODIFIER_LETTER, Character.OTHER_LETTER -> true;
            default -> false;
        };
    }

    /**
     * A format string ready to write numbers: its parts, and for each of its tokens (for none, the token {@code 1}) the
     * {@link IntegerToken} that writes it, with ordinal numbers when {@code ordinal} asks, in {@code variant}, and a
     * positive {@code groupingSize} putting the code point {@code separator} between groups of that many decimal digits.
     */
    record Prepared(Format format, IntegerToken[] tokens) {

        static Prepared of(String format, boolean ordinal, String variant, int separator, int groupingSize) {
            Format f = parse(format);
            IntegerToken[] tokens = new IntegerToken[Math.max(1, f.tokens.length)];
            for (int i = 0; i < tokens.length; i++) {
                tokens[i] = IntegerToken.of(f.tokens.length == 0 ? "1" : f.tokens[i], ordinal, variant, separator, groupingSize);
            }
            return new Prepared(f, tokens);
        }
    }

    /**
     * {@code numbers} written by {@code p} in {@code language}. {@code built} is told the bytes of each part, two per char,
     * before the part is added.
     */
    static String format(List<Object> numbers, Prepared p, String language, LongConsumer built) {
        Format f = p.format;
        built.accept(2L * f.prefix.length());
        StringBuilder b = new StringBuilder(f.prefix);
        for (int i = 0; i < numbers.size(); i++) {
            int k = Math.min(i, f.tokens.length - 1);
            if (i > 0) {
                String between = k >= 1 ? f.separators[k] : ".";
                built.accept(2L * between.length());
                b.append(between);
            }
            Object n = numbers.get(i);
            IntegerToken t = p.tokens[Math.max(k, 0)];
            if (n instanceof String text) {
                built.accept(2L * text.length());
                b.append(text);
            } else if (n instanceof Long l) {
                t.append(b, l, language, built);
            } else {
                t.append(b, (BigInteger) n, language, built);
            }
        }
        built.accept(2L * f.suffix.length());
        return b.append(f.suffix).toString();
    }
}
