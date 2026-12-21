package dev.rail8.xslt.xsl;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongConsumer;

/**
 * The number to string conversion of {@code xsl:number}: a sequence of numbers, each a {@code Long}, a {@code BigInteger}
 * or the text {@code NaN}, written by the format tokens of a format string.
 *
 * <p>A format token is a sequence of decimal digits of one Unicode family ({@code 1}, {@code 01}, {@code ١}: its
 * length the least number of digits written), {@code a}, {@code A}, {@code i}, {@code I}, {@code w}, {@code W},
 * {@code Ww}, Greek {@code α} or {@code Α}, or one character with the numeric value one, such as the circled digit one;
 * any other token is read as {@code 1}. Letters count 1, 2, … as a, b, …, z, aa, ab; roman numerals run from 1 to 4999;
 * words and ordinals are English. A number outside the range of its token, below one for letters, is written in decimal.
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
     * {@code numbers} written by {@code f}; {@code ordinal} asks for ordinal numbers, and a positive {@code groupingSize}
     * puts {@code groupingSeparator} between groups of that many digits of a decimal number. {@code built} is told the
     * bytes of each part before the part is written, two per character.
     */
    static String format(List<Object> numbers, Format f, boolean ordinal, String groupingSeparator, int groupingSize,
            LongConsumer built) {
        int[][] decimals = new int[f.tokens.length][];
        built.accept(2L * f.prefix.length());
        StringBuilder b = new StringBuilder(f.prefix);
        for (int i = 0; i < numbers.size(); i++) {
            int k = Math.min(i, f.tokens.length - 1);
            if (i > 0) {
                String between = k >= 1 ? f.separators[k] : ".";
                built.accept(2L * between.length());
                b.append(between);
            }
            String token = k < 0 ? "1" : f.tokens[k];
            if (k >= 0 && decimals[k] == null) decimals[k] = zeroAndWidth(token);
            int start = b.length();
            if (!one(b, numbers.get(i), token, ordinal)) {
                int[] d = k < 0 ? new int[] {'0', 1} : decimals[k];
                decimal(b, numbers.get(i), d[0], d[1], groupingSeparator, groupingSize, built);
                start = b.length();
                if (ordinal) b.append(ordinalSuffix(numbers.get(i)));
            }
            built.accept(2L * (b.length() - start));
        }
        built.accept(2L * f.suffix.length());
        return b.append(f.suffix).toString();
    }

    /** The zero and the width of a decimal token; for any other token, of {@code 1}. */
    private static int[] zeroAndWidth(String token) {
        int[] digits = token.codePoints().toArray();
        return decimal(digits) ? new int[] {digits[0] - Character.digit(digits[0], 10), digits.length} : new int[] {'0', 1};
    }

    /**
     * Writes {@code number} by a token that is not decimal, when the token can write it: a short text. False when the
     * number is to be written in decimal.
     */
    private static boolean one(StringBuilder b, Object number, String token, boolean ordinal) {
        if (number instanceof String s) {
            b.append(s);
            return true;
        }
        long n = number instanceof Long l ? l : -1;
        boolean small = number instanceof Long && n >= 0;
        switch (token) {
            case "a", "A" -> {
                if (small && n >= 1) {
                    letters(b, n, token.charAt(0), 26);
                    return true;
                }
            }
            case "\u03b1", "\u0391" -> {
                if (small && n >= 1) {
                    greek(b, n, token.equals("\u03b1"));
                    return true;
                }
            }
            case "i", "I" -> {
                if (small && n >= 1 && n <= 4999) {
                    roman(b, (int) n, token.equals("I"));
                    return true;
                }
            }
            case "w", "W", "Ww" -> {
                if (small) {
                    String w = ordinal ? ordinalWords(n) : words(n);
                    b.append(token.equals("w") ? w.toLowerCase(java.util.Locale.ROOT)
                            : token.equals("W") ? w.toUpperCase(java.util.Locale.ROOT) : w);
                    return true;
                }
            }
            default -> {
                if (small && n <= 100 && counted(b, token, (int) n)) return true;
            }
        }
        return false;
    }

    /**
     * The sequences of a digit one whose zero or higher numbers lie elsewhere in Unicode: the token, its zero (or −1),
     * then runs of three, the first code point of a run, its first number and its last.
     */
    private static final int[][] SEQUENCES = {
        {0x2460, 0x24EA, 0x2460, 1, 20, 0x3251, 21, 35, 0x32B1, 36, 50},
        {0x2488, 0x1F100, 0x2488, 1, 20},
        {0x2776, 0x24FF, 0x2776, 1, 10, 0x24EB, 11, 20},
        {0x2780, 0x1F10B, 0x2780, 1, 10},
        {0x278A, 0x1F10C, 0x278A, 1, 10},
    };

    /**
     * Writes {@code n} by a token of one character, no decimal digit, whose numeric value is one: by the table of
     * sequences, or else the code point {@code n − 1} after it (for zero, the one before it) when its Unicode name is the
     * token's with {@code ONE} replaced by the number, and perhaps {@code DIGIT} by {@code NUMBER}. False when there is no such character.
     */
    private static boolean counted(StringBuilder b, String token, int n) {
        int t = token.codePointAt(0);
        if (Character.charCount(t) != token.length() || Character.getNumericValue(t) != 1) return false;
        if (Character.getType(t) == Character.DECIMAL_DIGIT_NUMBER) return false;
        for (int[] q : SEQUENCES) {
            if (q[0] != t) continue;
            if (n == 0) {
                if (q[1] < 0) return false;
                b.appendCodePoint(q[1]);
                return true;
            }
            for (int i = 2; i < q.length; i += 3) {
                if (n >= q[i + 1] && n <= q[i + 2]) {
                    b.appendCodePoint(q[i] + n - q[i + 1]);
                    return true;
                }
            }
            return false;
        }
        String name = Character.getName(t);
        int cp = n == 0 ? t - 1 : t + n - 1;
        String expected = name == null || !name.contains("ONE") ? null
                : name.replaceFirst("\\bONE\\b", words(n).toUpperCase(java.util.Locale.ROOT));
        String actual = Character.isValidCodePoint(cp) ? Character.getName(cp) : null;
        if (expected == null || actual == null || !actual.equals(expected) && !actual.equals(expected.replace("DIGIT", "NUMBER"))) return false;
        b.appendCodePoint(cp);
        return true;
    }

    /**
     * Whether {@code t} is a decimal format token: decimal digits of one family. The family gives the digits, and the
     * length the least number of them; {@code 01} is the usual form.
     */
    private static boolean decimal(int[] t) {
        int zero = t[0] - Character.digit(t[0], 10);
        for (int c : t) {
            if (Character.getType(c) != Character.DECIMAL_DIGIT_NUMBER || c - Character.digit(c, 10) != zero) return false;
        }
        return true;
    }

    /**
     * Writes {@code number} in the digits from {@code zero}, at least {@code width} of them, a separator between groups
     * of {@code size}; {@code built} is told its length first.
     */
    private static void decimal(StringBuilder b, Object number, int zero, int width, String separator, int size,
            LongConsumer built) {
        String s = number.toString();
        boolean negative = s.startsWith("-");
        if (negative) s = s.substring(1);
        int len = Math.max(width, s.length());
        long groups = separator != null && size > 0 ? (len - 1) / size : 0;
        built.accept(2L * (len * (long) Character.charCount(zero) + 1 + (groups == 0 ? 0 : groups * separator.length())));
        if (negative) b.append('-');
        for (int i = 0; i < len; i++) {
            if (groups > 0 && i > 0 && (len - i) % size == 0) b.append(separator);
            int digit = i < len - s.length() ? 0 : s.charAt(i - (len - s.length())) - '0';
            b.appendCodePoint(zero + digit);
        }
    }

    private static String ordinalSuffix(Object number) {
        int last2 = number instanceof Long l ? (int) Math.abs(l % 100) : ((BigInteger) number).abs().mod(BigInteger.valueOf(100)).intValue();
        if (last2 >= 11 && last2 <= 13) return "th";
        return switch (last2 % 10) {
            case 1 -> "st";
            case 2 -> "nd";
            case 3 -> "rd";
            default -> "th";
        };
    }

    /** {@code n} in the letters {@code first} onward, {@code count} of them: 1 is the first, then two letters after the last. */
    private static void letters(StringBuilder b, long n, char first, int count) {
        StringBuilder r = new StringBuilder();
        while (n > 0) {
            n--;
            r.append((char) (first + n % count));
            n /= count;
        }
        b.append(r.reverse());
    }

    private static final String GREEK_LOWER = "\u03b1\u03b2\u03b3\u03b4\u03b5\u03b6\u03b7\u03b8\u03b9\u03ba\u03bb\u03bc\u03bd\u03be\u03bf"
            + "\u03c0\u03c1\u03c2\u03c3\u03c4\u03c5\u03c6\u03c7\u03c8\u03c9";
    private static final String GREEK_UPPER = "\u0391\u0392\u0393\u0394\u0395\u0396\u0397\u0398\u0399\u039a\u039b\u039c\u039d\u039e\u039f"
            + "\u03a0\u03a1\u03a3\u03a4\u03a5\u03a6\u03a7\u03a8\u03a9";

    private static void greek(StringBuilder b, long n, boolean lower) {
        String alphabet = lower ? GREEK_LOWER : GREEK_UPPER;
        StringBuilder r = new StringBuilder();
        while (n > 0) {
            n--;
            r.append(alphabet.charAt((int) (n % alphabet.length())));
            n /= alphabet.length();
        }
        b.append(r.reverse());
    }

    private static final int[] ROMAN_VALUES = {1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1};
    private static final String[] ROMAN = {"m", "cm", "d", "cd", "c", "xc", "l", "xl", "x", "ix", "v", "iv", "i"};

    private static void roman(StringBuilder b, int n, boolean upper) {
        for (int i = 0; i < ROMAN_VALUES.length; i++) {
            while (n >= ROMAN_VALUES[i]) {
                b.append(upper ? ROMAN[i].toUpperCase(java.util.Locale.ROOT) : ROMAN[i]);
                n -= ROMAN_VALUES[i];
            }
        }
    }

    private static final String[] UNITS = {"Zero", "One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight", "Nine", "Ten",
        "Eleven", "Twelve", "Thirteen", "Fourteen", "Fifteen", "Sixteen", "Seventeen", "Eighteen", "Nineteen"};
    private static final String[] TENS = {"", "", "Twenty", "Thirty", "Forty", "Fifty", "Sixty", "Seventy", "Eighty", "Ninety"};
    private static final String[] ORDINAL_UNITS = {"Zeroth", "First", "Second", "Third", "Fourth", "Fifth", "Sixth", "Seventh",
        "Eighth", "Ninth", "Tenth", "Eleventh", "Twelfth", "Thirteenth", "Fourteenth", "Fifteenth", "Sixteenth", "Seventeenth",
        "Eighteenth", "Nineteenth"};
    private static final String[] ORDINAL_TENS = {"", "", "Twentieth", "Thirtieth", "Fortieth", "Fiftieth", "Sixtieth",
        "Seventieth", "Eightieth", "Ninetieth"};
    private static final long[] SCALES = {1_000_000_000_000_000_000L, 1_000_000_000_000_000L, 1_000_000_000_000L,
        1_000_000_000L, 1_000_000L, 1_000L, 100L};
    private static final String[] SCALE_NAMES = {"Quintillion", "Quadrillion", "Trillion", "Billion", "Million", "Thousand", "Hundred"};

    /** {@code n} in English words, each capitalized: One Hundred and Twenty One. */
    static String words(long n) {
        for (int i = 0; i < SCALES.length; i++) {
            if (n >= SCALES[i]) {
                long rem = n % SCALES[i];
                return words(n / SCALES[i]) + " " + SCALE_NAMES[i] + (rem == 0 ? "" : (rem < 100 ? " and " : " ") + words(rem));
            }
        }
        if (n < 20) return UNITS[(int) n];
        int rem = (int) (n % 10);
        return TENS[(int) (n / 10)] + (rem == 0 ? "" : " " + UNITS[rem]);
    }

    /** {@code n} in English ordinal words: One Hundred and Twenty First. */
    static String ordinalWords(long n) {
        for (int i = 0; i < SCALES.length; i++) {
            if (n >= SCALES[i]) {
                long rem = n % SCALES[i];
                return words(n / SCALES[i]) + " " + SCALE_NAMES[i] + (rem == 0 ? "th" : (rem < 100 ? " and " : " ") + ordinalWords(rem));
            }
        }
        if (n < 20) return ORDINAL_UNITS[(int) n];
        int rem = (int) (n % 10);
        return rem == 0 ? ORDINAL_TENS[(int) (n / 10)] : TENS[(int) (n / 10)] + " " + ORDINAL_UNITS[rem];
    }
}
