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
     * {@code numbers} written by {@code f} in {@code language}; {@code ordinal} asks for ordinal numbers in
     * {@code variant}, and a positive {@code groupingSize} puts the code point {@code separator} between groups of that
     * many decimal digits. {@code built} is told the bytes of each part before the part is added, two per character.
     */
    static String format(List<Object> numbers, Format f, boolean ordinal, String variant, String language, int separator,
            int groupingSize, LongConsumer built) {
        IntegerToken[] pictures = new IntegerToken[Math.max(1, f.tokens.length)];
        built.accept(2L * f.prefix.length());
        StringBuilder b = new StringBuilder(f.prefix);
        for (int i = 0; i < numbers.size(); i++) {
            int k = Math.min(i, f.tokens.length - 1);
            if (i > 0) {
                String between = k >= 1 ? f.separators[k] : ".";
                built.accept(2L * between.length());
                b.append(between);
            }
            String s;
            if (numbers.get(i) instanceof String text) {
                s = text;
            } else {
                int t = Math.max(k, 0);
                if (pictures[t] == null) {
                    pictures[t] = IntegerToken.of(k < 0 ? "1" : f.tokens[k], ordinal, variant, separator, groupingSize);
                }
                Object n = numbers.get(i);
                s = pictures[t].format(n instanceof Long l ? BigInteger.valueOf(l) : (BigInteger) n, language);
            }
            built.accept(2L * s.length());
            b.append(s);
        }
        built.accept(2L * f.suffix.length());
        return b.append(f.suffix).toString();
    }
}
