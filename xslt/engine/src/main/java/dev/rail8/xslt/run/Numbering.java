package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.XdmError;

import java.math.BigInteger;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongFunction;
import java.util.regex.Pattern;

/**
 * Integers as {@code fn:format-integer} writes them: a picture's primary token and its modifier, parsed once, and the
 * numbering sequences a token names — decimal digits of any Unicode digit family with grouping separators, the Latin and
 * Greek alphabets, Roman numerals, words in English, German, French and Italian, the characters counted on from one whose
 * numeric value is one (circled, parenthesized and dingbat digits, Roman numeral signs) and Chinese numerals. A token the
 * engine has no sequence for numbers with {@code 1}; a number a sequence cannot write is written in decimal.
 */
final class Numbering {

    private Numbering() { }

    static final int DIGITS = 0;
    static final int LATIN = 1;
    static final int ROMAN = 2;
    static final int WORDS = 3;
    static final int GREEK = 4;
    static final int COUNTED = 5;
    static final int CHINESE = 6;

    static final int LOWER = 0;
    static final int UPPER = 1;
    static final int TITLE = 2;

    /**
     * A decimal digit pattern: the digit family by its zero, the number of mandatory and of all digit signs, and where the
     * grouping separators go — every {@code regular} digits with {@code separator}, or at each of {@code positions}
     * (digits to the right) the character of {@code separators}.
     */
    record Digits(int zero, int mandatory, int total, int regular, int separator, int[] positions, int[] separators) {

        /** The digits of {@code decimal}, ASCII digits with no sign, padded and grouped as this pattern says. */
        String format(String decimal) {
            int n = Math.max(decimal.length(), mandatory);
            StringBuilder b = new StringBuilder(n + n / 2);
            for (int i = 0; i < n; i++) {
                int fromRight = n - i;
                int d = i < n - decimal.length() ? 0 : decimal.charAt(i - (n - decimal.length())) - '0';
                if (i > 0) {
                    if (regular > 0) {
                        if (fromRight % regular == 0) b.appendCodePoint(separator);
                    } else {
                        for (int k = 0; k < positions.length; k++) if (positions[k] == fromRight) b.appendCodePoint(separators[k]);
                    }
                }
                b.appendCodePoint(zero + d);
            }
            return b.toString();
        }

        /** The chars {@code value}, not negative, takes when {@link #append} writes it. */
        long chars(long value) { return charsOf(decimals(value)); }

        /** The chars, at most, a number of {@code digits} decimal digits takes in this pattern. */
        long charsOf(long digits) {
            long n = Math.max(digits, mandatory);
            long c = n * Character.charCount(zero);
            if (regular > 0) c += (n - 1) / regular * Character.charCount(separator);
            return c + 2L * positions.length;
        }

        /**
         * Appends the digits of {@code value}, not negative, to {@code b} as {@link #format} writes them, for a pattern
         * with no grouping {@code positions}.
         */
        void append(StringBuilder b, long value) {
            int len = decimals(value);
            int n = Math.max(len, mandatory);
            for (int i = 0; i < n; i++) {
                int fromRight = n - i;
                int d = fromRight > len ? 0 : (int) (value / POWERS[fromRight - 1] % 10);
                if (i > 0 && regular > 0 && fromRight % regular == 0) b.appendCodePoint(separator);
                b.appendCodePoint(zero + d);
            }
        }

        /** The pattern of the token {@code t}, or a dynamic error {@code code} when {@code t} is not a valid one. */
        static Digits parse(String t, String code, int at) {
            int zero = -1;
            int mandatory = 0;
            int total = 0;
            int count = 0;
            int[] at0 = new int[t.length()];
            int[] chars = new int[t.length()];
            boolean lastSeparator = false;
            for (int i = 0; i < t.length(); ) {
                int c = t.codePointAt(i);
                i += Character.charCount(c);
                if (Character.getType(c) == Character.DECIMAL_DIGIT_NUMBER) {
                    int z = c - Character.digit(c, 10);
                    if (zero >= 0 && z != zero) throw bad(code, t, "mixes digits of two families", at);
                    zero = z;
                    mandatory++;
                    total++;
                    lastSeparator = false;
                } else if (c == '#') {
                    if (mandatory > 0) throw bad(code, t, "has an optional digit after a mandatory one", at);
                    total++;
                    lastSeparator = false;
                } else if (Character.isLetter(c) || isNumber(c)) {
                    throw bad(code, t, "has a letter or a number that is not a decimal digit", at);
                } else {
                    if (total == 0) throw bad(code, t, "starts with a grouping separator", at);
                    if (lastSeparator) throw bad(code, t, "has two grouping separators side by side", at);
                    at0[count] = total;
                    chars[count++] = c;
                    lastSeparator = true;
                }
            }
            if (lastSeparator) throw bad(code, t, "ends with a grouping separator", at);
            if (mandatory == 0) throw bad(code, t, "has no mandatory digit", at);
            int[] positions = new int[count];
            int[] separators = new int[count];
            for (int k = 0; k < count; k++) {
                positions[k] = total - at0[k];
                separators[k] = chars[k];
            }
            return new Digits(zero, mandatory, total, regular(positions, separators, total),
                    count == 0 ? 0 : separators[0], positions, separators);
        }

        /** The grouping size when the separators are regular, 0 otherwise. */
        private static int regular(int[] positions, int[] separators, int total) {
            int n = positions.length;
            if (n == 0) return 0;
            for (int s : separators) if (s != separators[0]) return 0;
            int g = positions[n - 1];
            for (int k = 0; k < n; k++) if (positions[n - 1 - k] != g * (k + 1)) return 0;
            return (long) g * (n + 1) >= total ? g : 0;
        }
    }

    private static boolean isNumber(int c) {
        int t = Character.getType(c);
        return t == Character.LETTER_NUMBER || t == Character.OTHER_NUMBER;
    }

    private static XdmError bad(String code, String token, String why, int at) {
        return XdmError.at(code, "the picture '" + token + "' " + why, at);
    }

    /**
     * A parsed picture: the sequence and its case, its digit pattern when it is decimal (or the pattern a number the
     * sequence cannot write is written in, null for {@code 1}), whether it numbers ordinals and with which variant (the
     * text in parentheses, or null), and for a counted sequence the character that is one.
     */
    record Picture(int kind, int letterCase, Digits digits, boolean ordinal, String variant, int one) {

        /** The picture of {@code fn:format-integer}: a primary token, then optionally {@code ;} and a modifier. */
        static Picture parse(String picture, int at) {
            int semi = picture.lastIndexOf(';');
            String token = semi < 0 ? picture : picture.substring(0, semi);
            String modifier = semi < 0 ? "" : picture.substring(semi + 1);
            if (token.isEmpty()) throw bad("FODF1310", picture, "has no primary format token", at);
            boolean ordinal = false;
            String variant = null;
            int i = 0;
            if (i < modifier.length() && (modifier.charAt(i) == 'c' || modifier.charAt(i) == 'o')) {
                ordinal = modifier.charAt(i) == 'o';
                i++;
                if (i < modifier.length() && modifier.charAt(i) == '(') {
                    int close = modifier.lastIndexOf(')');
                    if (close <= i + 1) throw bad("FODF1310", picture, "has a format modifier that is not valid", at);
                    variant = modifier.substring(i + 1, close);
                    i = close + 1;
                }
            }
            if (i < modifier.length() && (modifier.charAt(i) == 'a' || modifier.charAt(i) == 't')) i++;
            if (i != modifier.length()) throw bad("FODF1310", picture, "has a format modifier that is not valid", at);
            return token(token, ordinal, variant, "FODF1310", at);
        }

        /** The picture of the primary token {@code t} alone; an invalid decimal digit pattern raises {@code code}. */
        static Picture token(String t, boolean ordinal, String variant, String code, int at) {
            boolean digit = false;
            for (int i = 0; i < t.length(); ) {
                int c = t.codePointAt(i);
                i += Character.charCount(c);
                digit |= Character.getType(c) == Character.DECIMAL_DIGIT_NUMBER;
            }
            if (digit) return new Picture(DIGITS, LOWER, Digits.parse(t, code, at), ordinal, variant, 0);
            Picture p = known(t, ordinal, variant);
            return p != null ? p : new Picture(DIGITS, LOWER, ONE, ordinal, variant, 0);
        }

        /** The picture of {@code t}, a token with no decimal digit, when it names a sequence the engine has; null otherwise. */
        static Picture known(String t, boolean ordinal, String variant) {
            int kind = switch (t) {
                case "a", "A" -> LATIN;
                case "i", "I" -> ROMAN;
                case "w", "W", "Ww" -> WORDS;
                case "\u03b1", "\u0391" -> GREEK;
                case "\u4e00" -> CHINESE;
                default -> counts(t) ? COUNTED : -1;
            };
            if (kind < 0) return null;
            int letterCase = t.equals("Ww") ? TITLE : Character.isUpperCase(t.codePointAt(0)) ? UPPER : LOWER;
            return new Picture(kind, letterCase, null, ordinal, variant, kind == COUNTED ? t.codePointAt(0) : 0);
        }

        /** {@code value} written in this picture's sequence, in {@code language} where the sequence has words. */
        String format(BigInteger value, String language) {
            if (value.signum() < 0) return "-" + format(value.negate(), language);
            String s = kind == DIGITS ? digits.format(value.toString()) : sequence(value, language);
            boolean decimal = kind == DIGITS;
            if (s == null) {
                s = (digits != null ? digits : ONE).format(value.toString());
                decimal = true;
            }
            return ordinal && decimal ? s + suffix(value, language, variant) : s;
        }

        /** {@code value}, not negative, in this sequence; null when the sequence cannot write it. */
        private String sequence(BigInteger value, String language) {
            if (value.bitLength() > 62) return null;
            long n = value.longValue();
            return switch (kind) {
                case LATIN -> n < 1 ? null : alphabet(n, letterCase == UPPER ? 'A' : 'a', 26, -1);
                // lower case counts the final sigma as a letter of its own, as the XSLT conformance cases do
                case GREEK -> n < 1 ? null : letterCase == UPPER ? alphabet(n, 0x391, 24, 0x3a2) : alphabet(n, 0x3b1, 25, -1);
                case ROMAN -> n < 1 || n > 4999 ? null : roman((int) n, letterCase == UPPER);
                case WORDS -> words(n, language);
                case COUNTED -> counted(one, n);
                case CHINESE -> n >= 0 && n <= 9999 ? chinese((int) n) : null;
                default -> null;
            };
        }

        private String words(long n, String language) {
            String lang = Numbering.language(language);
            String w = switch (lang) {
                case "de" -> ordinal ? German.ordinal(n, ending(variant, "e")) : German.cardinal(n);
                case "fr" -> ordinal ? French.ordinal(n, feminine(variant)) : French.cardinal(n);
                case "it" -> ordinal ? Italian.ordinal(n, ending(variant, "o")) : Italian.cardinal(n);
                default -> ordinal ? English.ordinal(n) : English.cardinal(n);
            };
            return switch (letterCase) {
                case UPPER -> w.toUpperCase(Locale.ROOT);
                // English keeps its "and" in lower case, as in "One Hundred and Five"
                case TITLE -> lang.equals("de") || lang.equals("fr") || lang.equals("it") ? title(w) : title(w).replace(" And ", " and ");
                default -> w;
            };
        }
    }

    /**
     * Whether the token {@code t} is a character one: one character, not a decimal digit, whose numeric value is one, such
     * as the circled digit one.
     */
    private static boolean counts(String t) {
        int c = t.codePointAt(0);
        return Character.charCount(c) == t.length() && Character.getNumericValue(c) == 1
                && Character.getType(c) != Character.DECIMAL_DIGIT_NUMBER;
    }

    /**
     * The characters one that count on, and how: the character, its zero or -1 when it has none, then runs of three, the
     * first code point of a run, its first number and its last. These are the sequences Saxon-HE counts; a character
     * one outside the table counts on by its Unicode name.
     */
    private static final int[][] SEQUENCES = {
        {0x2460, 0x24EA, 0x2460, 1, 20, 0x3251, 21, 35, 0x32B1, 36, 50},
        {0x2474, -1, 0x2474, 1, 20},
        {0x2488, 0x1F100, 0x2488, 1, 20},
        {0x24F5, -1, 0x24F5, 1, 10},
        {0x2776, 0x24FF, 0x2776, 1, 10, 0x24EB, 11, 20},
        {0x2780, 0x1F10B, 0x2780, 1, 10},
        {0x278A, 0x1F10C, 0x278A, 1, 10},
        {0x3220, -1, 0x3220, 1, 10},
        {0x3280, -1, 0x3280, 1, 10},
        {0x10107, -1, 0x10107, 1, 10},
        {0x10E60, -1, 0x10E60, 1, 10},
        {0x11052, -1, 0x11052, 1, 10},
        {0x1D360, -1, 0x1D360, 1, 9},
        {0x1F102, 0x1F101, 0x1F102, 1, 9},
    };

    /**
     * {@code n}, not negative, counted on from the character {@code one}: by the table of sequences, or else, up to 100,
     * the code point {@code n − 1} after it (for zero, the one before it) when its Unicode name is the name of
     * {@code one} with {@code ONE} replaced by the number, and perhaps {@code DIGIT} by {@code NUMBER}; null when there is
     * no such character.
     */
    private static String counted(int one, long n) {
        for (int[] q : SEQUENCES) {
            if (q[0] != one) continue;
            if (n == 0) return q[1] < 0 ? null : cp(q[1]);
            for (int i = 2; i < q.length; i += 3) if (n >= q[i + 1] && n <= q[i + 2]) return cp(q[i] + n - q[i + 1]);
            return null;
        }
        return n <= 100 ? COUNTS.computeIfAbsent(one, Numbering::counting)[(int) n] : null;
    }

    /**
     * The numbers 0 to 100 counted on by name from each character one a picture has used, made once for each, since a
     * Unicode name is slow to look up; as many entries as there are characters whose numeric value is one, a few hundred.
     */
    private static final ConcurrentHashMap<Integer, String[]> COUNTS = new ConcurrentHashMap<>();

    private static String[] counting(int one) {
        String[] out = new String[101];
        for (int n = 0; n <= 100; n++) out[n] = byName(one, n);
        return out;
    }

    private static final Pattern ONE_WORD = Pattern.compile("\\bONE\\b");

    /** {@code n} counted on from {@code one} by the Unicode names, as {@link #counted} says, or null. */
    private static String byName(int one, int n) {
        String name = Character.getName(one);
        int c = n == 0 ? one - 1 : one + n - 1;
        if (name == null || !Character.isValidCodePoint(c)) return null;
        String expected = ONE_WORD.matcher(name).replaceFirst(English.cardinal(n).toUpperCase(Locale.ROOT));
        String actual = Character.getName(c);
        return actual != null && (actual.equals(expected) || actual.equals(expected.replace("DIGIT", "NUMBER"))) ? cp(c) : null;
    }

    /** Whether {@code picture} holds a character one that counts on by its Unicode name, not by the table of sequences. */
    static boolean countsByName(String picture) {
        for (int i = 0; i < picture.length(); ) {
            int c = picture.codePointAt(i);
            i += Character.charCount(c);
            if (Character.getNumericValue(c) != 1 || Character.getType(c) == Character.DECIMAL_DIGIT_NUMBER) continue;
            boolean listed = false;
            for (int[] q : SEQUENCES) listed |= q[0] == c;
            if (!listed) return true;
        }
        return false;
    }

    /**
     * Reads the JDK's Unicode names, a table of some 2 MB that the JDK reads on first use, when a stylesheet compiles that
     * may count by them: a picture that holds such a character, or one the compiler cannot see. Their first read is then
     * never deep in a run.
     */
    public static void readNames() {
        var _ = Character.getName('1');
    }

    /** {@link #readNames} when the picture {@code picture} may count by name. */
    public static void readNamesFor(String picture) {
        if (countsByName(picture)) readNames();
    }

    /** The powers of ten a long holds. */
    private static final long[] POWERS = new long[19];

    static {
        POWERS[0] = 1;
        for (int i = 1; i < POWERS.length; i++) POWERS[i] = POWERS[i - 1] * 10;
    }

    /** The number of decimal digits of {@code value}, not negative. */
    private static int decimals(long value) {
        int n = 1;
        while (n < POWERS.length && value >= POWERS[n]) n++;
        return n;
    }

    /** The token {@code 1}: decimal ASCII digits, no grouping. */
    static final Digits ONE = new Digits('0', 1, 1, 0, 0, new int[0], new int[0]);

    /** The primary language subtag of {@code language}, lower case; "en" when it is null or empty. */
    static String language(String language) {
        if (language == null || language.isEmpty()) return "en";
        int dash = 0;
        while (dash < language.length() && language.charAt(dash) != '-' && language.charAt(dash) != '_') dash++;
        return language.substring(0, dash).toLowerCase(Locale.ROOT);
    }

    /** The ending a variant such as {@code -er} names, or {@code otherwise}. */
    private static String ending(String variant, String otherwise) {
        if (variant != null && variant.startsWith("-") && variant.length() > 1) return variant.substring(1);
        if (variant != null && variant.contains("feminine")) return otherwise.equals("o") ? "a" : otherwise;
        return otherwise;
    }

    private static boolean feminine(String variant) {
        return variant != null && (variant.equals("-e") || variant.contains("feminine"));
    }

    /** The ordinal suffix of a number written in digits. */
    private static String suffix(BigInteger value, String language, String variant) {
        int last2 = value.mod(BigInteger.valueOf(100)).intValue();
        return switch (language(language)) {
            case "de" -> ".";
            case "fr" -> !value.equals(BigInteger.ONE) ? "e" : feminine(variant) ? "re" : "er";
            case "it" -> ending(variant, "o").equals("a") ? "\u00aa" : "\u00ba";
            default -> {
                int last = last2 % 10;
                if (last2 / 10 == 1 || last == 0 || last > 3) yield "th";
                yield last == 1 ? "st" : last == 2 ? "nd" : "rd";
            }
        };
    }

    private static String cp(long c) { return Character.toString((int) c); }

    /** {@code n} (at least 1) in a bijective base of {@code size} letters from {@code first}, skipping {@code gap}. */
    private static String alphabet(long n, int first, int size, int gap) {
        StringBuilder b = new StringBuilder();
        for (long m = n; m > 0; m = (m - 1) / size) {
            int c = first + (int) ((m - 1) % size);
            if (gap >= 0 && c >= gap) c++;
            b.insert(0, Character.toChars(c));
        }
        return b.toString();
    }

    private static final int[] ROMAN_VALUES = {1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1};
    private static final String[] ROMAN_DIGITS = {"m", "cm", "d", "cd", "c", "xc", "l", "xl", "x", "ix", "v", "iv", "i"};

    private static String roman(int n, boolean upper) {
        StringBuilder b = new StringBuilder();
        int m = n;
        for (int i = 0; i < ROMAN_VALUES.length; i++) {
            while (m >= ROMAN_VALUES[i]) {
                b.append(ROMAN_DIGITS[i]);
                m -= ROMAN_VALUES[i];
            }
        }
        return upper ? b.toString().toUpperCase(Locale.ROOT) : b.toString();
    }

    private static final String CHINESE_DIGITS = "\u3007\u4e00\u4e8c\u4e09\u56db\u4e94\u516d\u4e03\u516b\u4e5d";
    private static final String CHINESE_UNITS = "\u5343\u767e\u5341";

    /** {@code n}, 0 to 9999, in Chinese numerals: a digit one before a unit is left out, and so are zeros but a lone one. */
    private static String chinese(int n) {
        StringBuilder b = new StringBuilder();
        int[] scale = {1000, 100, 10};
        for (int i = 0; i < 3; i++) {
            int d = n / scale[i] % 10;
            if (d == 0) continue;
            if (d > 1) b.append(CHINESE_DIGITS.charAt(d));
            b.append(CHINESE_UNITS.charAt(i));
        }
        if (n % 10 != 0 || n == 0) b.append(CHINESE_DIGITS.charAt(n % 10));
        return b.toString();
    }

    /** {@code s} with the first letter of each word, after a space or a hyphen, in upper case. */
    static String title(String s) {
        StringBuilder b = new StringBuilder(s.length());
        boolean start = true;
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            i += Character.charCount(c);
            b.appendCodePoint(start ? Character.toTitleCase(c) : c);
            start = c == ' ' || c == '-';
        }
        return b.toString();
    }

    /** The long scale of German, French and Italian: a trillion, a billiard, a billion, a milliard and a million. */
    private static final long[] LONG_SCALE = {1_000_000_000_000_000_000L, 1_000_000_000_000_000L, 1_000_000_000_000L, 1_000_000_000L,
        1_000_000L};

    /**
     * {@code n}, a million or more, in words: the count of the largest scale it holds in {@code cardinal}'s words, that
     * scale's name from {@code one} when the count is one and from {@code many} otherwise, then the rest.
     */
    private static String scaled(long n, String[] one, String[] many, LongFunction<String> cardinal) {
        int i = 0;
        while (n < LONG_SCALE[i]) i++;
        long count = n / LONG_SCALE[i];
        long rest = n % LONG_SCALE[i];
        return (count == 1 ? one[i] : cardinal.apply(count) + " " + many[i]) + (rest == 0 ? "" : " " + cardinal.apply(rest));
    }

    /**
     * Numbers in English words, in the British way: "and" after a hundred, and after a thousand or a larger unit when
     * less than a hundred follows ("two thousand and one", "one hundred and five").
     */
    static final class English {
        private English() { }

        private static final String[] UNITS = {"zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
            "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen"};
        private static final String[] TENS = {"", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"};
        private static final String[] SCALES = {"quintillion", "quadrillion", "trillion", "billion", "million", "thousand"};
        private static final long[] SCALE_VALUES = {1_000_000_000_000_000_000L, 1_000_000_000_000_000L, 1_000_000_000_000L,
            1_000_000_000L, 1_000_000L, 1_000L};

        static String cardinal(long n) {
            if (n < 20) return UNITS[(int) n];
            if (n < 100) return TENS[(int) (n / 10)] + (n % 10 == 0 ? "" : " " + UNITS[(int) (n % 10)]);
            if (n < 1000) return UNITS[(int) (n / 100)] + " hundred" + (n % 100 == 0 ? "" : " and " + cardinal(n % 100));
            for (int i = 0; i < SCALES.length; i++) {
                if (n >= SCALE_VALUES[i]) {
                    long r = n % SCALE_VALUES[i];
                    return cardinal(n / SCALE_VALUES[i]) + " " + SCALES[i] + (r == 0 ? "" : (r < 100 ? " and " : " ") + cardinal(r));
                }
            }
            throw new IllegalStateException();
        }

        static String ordinal(long n) {
            String c = cardinal(n);
            int space = c.lastIndexOf(' ') + 1;
            String last = c.substring(space);
            String before = c.substring(0, space);
            // the tens and the unit of an ordinal are joined by a hyphen, as in "twenty-first"
            if (n % 100 > 20 && n % 10 != 0) before = before.substring(0, space - 1) + "-";
            String o = switch (last) {
                case "one" -> "first";
                case "two" -> "second";
                case "three" -> "third";
                case "five" -> "fifth";
                case "eight" -> "eighth";
                case "nine" -> "ninth";
                case "twelve" -> "twelfth";
                default -> last.endsWith("y") ? last.substring(0, last.length() - 1) + "ieth" : last + "th";
            };
            return before + o;
        }
    }

    /** Numbers in German words. */
    static final class German {
        private German() { }

        private static final String[] UNITS = {"null", "eins", "zwei", "drei", "vier", "f\u00fcnf", "sechs", "sieben", "acht",
            "neun", "zehn", "elf", "zw\u00f6lf", "dreizehn", "vierzehn", "f\u00fcnfzehn", "sechzehn", "siebzehn", "achtzehn",
            "neunzehn"};
        private static final String[] TENS = {"", "", "zwanzig", "drei\u00dfig", "vierzig", "f\u00fcnfzig", "sechzig", "siebzig",
            "achtzig", "neunzig"};

        static String cardinal(long n) {
            if (n < 20) return UNITS[(int) n];
            if (n < 100) return n % 10 == 0 ? TENS[(int) (n / 10)] : prefix(n % 10) + "und" + TENS[(int) (n / 10)];
            if (n < 1000) return prefix(n / 100) + "hundert" + rest(n % 100);
            if (n < 1_000_000) return prefix(n / 1000) + "tausend" + rest(n % 1000);
            return scaled(n, SCALE_ONE, SCALE_MANY, German::cardinal);
        }

        private static final String[] SCALE_ONE = {"eine Trillion", "eine Billiarde", "eine Billion", "eine Milliarde", "eine Million"};
        private static final String[] SCALE_MANY = {"Trillionen", "Billiarden", "Billionen", "Milliarden", "Millionen"};

        private static String prefix(long n) { return n == 1 ? "ein" : cardinal(n); }

        private static String rest(long n) { return n == 0 ? "" : cardinal(n); }

        static String ordinal(long n, String ending) {
            String c = cardinal(n);
            String stem;
            if (c.endsWith("eins")) stem = c.substring(0, c.length() - 4) + "erst";
            else if (c.endsWith("drei")) stem = c.substring(0, c.length() - 4) + "dritt";
            else if (c.endsWith("sieben")) stem = c.substring(0, c.length() - 6) + "siebt";
            else if (c.endsWith("acht")) stem = c;
            else stem = c + (n % 100 < 20 && n % 100 != 0 || n == 0 ? "t" : "st");
            return stem + ending;
        }
    }

    /** Numbers in French words. */
    static final class French {
        private French() { }

        private static final String[] UNITS = {"z\u00e9ro", "un", "deux", "trois", "quatre", "cinq", "six", "sept", "huit", "neuf",
            "dix", "onze", "douze", "treize", "quatorze", "quinze", "seize", "dix-sept", "dix-huit", "dix-neuf"};
        private static final String[] TENS = {"", "", "vingt", "trente", "quarante", "cinquante", "soixante"};

        static String cardinal(long n) {
            if (n < 20) return UNITS[(int) n];
            if (n < 70) {
                String t = TENS[(int) (n / 10)];
                long u = n % 10;
                return u == 0 ? t : u == 1 ? t + " et un" : t + "-" + UNITS[(int) u];
            }
            if (n < 80) return n == 71 ? "soixante et onze" : "soixante-" + UNITS[(int) (n - 60)];
            if (n < 100) return n == 80 ? "quatre-vingts" : "quatre-vingt-" + UNITS[(int) (n - 80)];
            if (n < 1000) {
                long h = n / 100;
                long r = n % 100;
                return (h == 1 ? "cent" : UNITS[(int) h] + " cent" + (r == 0 ? "s" : "")) + (r == 0 ? "" : " " + cardinal(r));
            }
            if (n < 1_000_000) {
                long t = n / 1000;
                // vingt and cent take no s before mille
                String c = t == 1 ? "" : cardinal(t);
                if (c.endsWith("vingts") || c.endsWith("cents")) c = c.substring(0, c.length() - 1);
                return (t == 1 ? "mille" : c + " mille") + (n % 1000 == 0 ? "" : " " + cardinal(n % 1000));
            }
            return scaled(n, SCALE_ONE, SCALE_MANY, French::cardinal);
        }

        private static final String[] SCALE_ONE = {"un trillion", "un billiard", "un billion", "un milliard", "un million"};
        private static final String[] SCALE_MANY = {"trillions", "billiards", "billions", "milliards", "millions"};

        static String ordinal(long n, boolean feminine) {
            if (n == 1) return feminine ? "premi\u00e8re" : "premier";
            String c = cardinal(n);
            if (c.endsWith("cinq")) c += "u";
            else if (c.endsWith("neuf")) c = c.substring(0, c.length() - 1) + "v";
            else if (c.endsWith("s") && !c.endsWith("trois")) c = c.substring(0, c.length() - 1);
            if (c.endsWith("e")) c = c.substring(0, c.length() - 1);
            return c + "i\u00e8me";
        }
    }

    /** Numbers in Italian words. */
    static final class Italian {
        private Italian() { }

        private static final String[] UNITS = {"zero", "uno", "due", "tre", "quattro", "cinque", "sei", "sette", "otto", "nove",
            "dieci", "undici", "dodici", "tredici", "quattordici", "quindici", "sedici", "diciassette", "diciotto", "diciannove"};
        private static final String[] TENS = {"", "", "venti", "trenta", "quaranta", "cinquanta", "sessanta", "settanta",
            "ottanta", "novanta"};
        private static final String[] ORDINALS = {"", "prim", "second", "terz", "quart", "quint", "sest", "settim", "ottav",
            "non", "decim"};

        static String cardinal(long n) {
            if (n < 20) return UNITS[(int) n];
            if (n < 100) {
                String t = TENS[(int) (n / 10)];
                long u = n % 10;
                if (u == 0) return t;
                if (u == 1 || u == 8) return t.substring(0, t.length() - 1) + UNITS[(int) u];
                return t + (u == 3 ? "tr\u00e9" : UNITS[(int) u]);
            }
            if (n < 1000) return (n / 100 == 1 ? "" : UNITS[(int) (n / 100)]) + "cento" + (n % 100 == 0 ? "" : cardinal(n % 100));
            if (n < 1_000_000) {
                long t = n / 1000;
                return (t == 1 ? "mille" : cardinal(t) + "mila") + (n % 1000 == 0 ? "" : cardinal(n % 1000));
            }
            return scaled(n, SCALE_ONE, SCALE_MANY, Italian::cardinal);
        }

        private static final String[] SCALE_ONE = {"un trilione", "un biliardo", "un bilione", "un miliardo", "un milione"};
        private static final String[] SCALE_MANY = {"trilioni", "biliardi", "bilioni", "miliardi", "milioni"};

        static String ordinal(long n, String ending) {
            if (n >= 1 && n <= 10) return ORDINALS[(int) n] + ending;
            String c = cardinal(n);
            if (c.endsWith("tr\u00e9")) c = c.substring(0, c.length() - 1) + "e";
            else if (!c.endsWith("sei")) c = c.substring(0, c.length() - 1);
            return c + "esim" + ending;
        }
    }
}
