package dev.rail8.xslt.regex;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The tables of Unicode the patterns read: the general categories, the blocks and the code points that have a case
 * variant. Each is built once per JVM from the JDK's {@link Character} methods, in a holder class of its own. The engine
 * initializes all three as it loads, so they exist before the first pattern is compiled.
 */
final class Unicode {

    private Unicode() {}

    /** The three private-use ranges of the XSD 1.0 table, the block {@code PrivateUse}. */
    static final int[] PRIVATE_USE = {0xE000, 0xF8FF, 0xF0000, 0xFFFFF, 0x100000, 0x10FFFF};

    private static final Map<String, int[]> CATEGORY_TYPES = new HashMap<>();

    static {
        types("Lu", Character.UPPERCASE_LETTER);
        types("Ll", Character.LOWERCASE_LETTER);
        types("Lt", Character.TITLECASE_LETTER);
        types("Lm", Character.MODIFIER_LETTER);
        types("Lo", Character.OTHER_LETTER);
        types("L", Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER, Character.TITLECASE_LETTER,
                Character.MODIFIER_LETTER, Character.OTHER_LETTER);
        types("Mn", Character.NON_SPACING_MARK);
        types("Mc", Character.COMBINING_SPACING_MARK);
        types("Me", Character.ENCLOSING_MARK);
        types("M", Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK);
        types("Nd", Character.DECIMAL_DIGIT_NUMBER);
        types("Nl", Character.LETTER_NUMBER);
        types("No", Character.OTHER_NUMBER);
        types("N", Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER);
        types("Pc", Character.CONNECTOR_PUNCTUATION);
        types("Pd", Character.DASH_PUNCTUATION);
        types("Ps", Character.START_PUNCTUATION);
        types("Pe", Character.END_PUNCTUATION);
        types("Pi", Character.INITIAL_QUOTE_PUNCTUATION);
        types("Pf", Character.FINAL_QUOTE_PUNCTUATION);
        types("Po", Character.OTHER_PUNCTUATION);
        types("P", Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
                Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
                Character.OTHER_PUNCTUATION);
        types("Zs", Character.SPACE_SEPARATOR);
        types("Zl", Character.LINE_SEPARATOR);
        types("Zp", Character.PARAGRAPH_SEPARATOR);
        types("Z", Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR);
        types("Sm", Character.MATH_SYMBOL);
        types("Sc", Character.CURRENCY_SYMBOL);
        types("Sk", Character.MODIFIER_SYMBOL);
        types("So", Character.OTHER_SYMBOL);
        types("S", Character.MATH_SYMBOL, Character.CURRENCY_SYMBOL, Character.MODIFIER_SYMBOL, Character.OTHER_SYMBOL);
        types("Cc", Character.CONTROL);
        types("Cf", Character.FORMAT);
        types("Co", Character.PRIVATE_USE);
        types("Cn", Character.UNASSIGNED);
        types("C", Character.CONTROL, Character.FORMAT, Character.PRIVATE_USE, Character.UNASSIGNED);
    }

    private static void types(String name, int... types) { CATEGORY_TYPES.put(name, types); }

    /** The code points of the category {@code name} (such as {@code Lu} or {@code P}), or null for another name. */
    static int[] category(String name) {
        return Categories.SETS.get(name);
    }

    /**
     * The block a name in {@code \p{Is...}} names, as its code points, or null when the name is not a block. A name is a
     * block only when it is spelled exactly as the standards spell it; the code points come from the running JDK.
     */
    static int[] blockOf(String name) {
        if (name.equals("PrivateUse")) return PRIVATE_USE;
        Character.UnicodeBlock block = Blocks.BY_NAME.get(name);
        return block == null ? null : Blocks.RANGES.get(block);
    }

    /** The case variants of {@code c}: the other code points whose lower-case or upper-case forms equal its own. */
    static int[] variants(int c) {
        int i = Arrays.binarySearch(Variants.KEYS, c);
        return i < 0 ? CharSet.EMPTY : Arrays.copyOfRange(Variants.VALUES, Variants.FROM[i], Variants.FROM[i + 1]);
    }

    /** Whether {@code a} and {@code b} are equal or case variants of each other. */
    static boolean sameIgnoringCase(int a, int b) {
        if (a == b) return true;
        int i = Arrays.binarySearch(Variants.KEYS, a);
        if (i < 0) return false;
        for (int k = Variants.FROM[i]; k < Variants.FROM[i + 1]; k++) if (Variants.VALUES[k] == b) return true;
        return false;
    }

    /**
     * Adds to {@code out} the case variants of every code point in {@code [first, last]}, as single ranges. It walks the
     * table's entries inside the range, one unit of work each, never the range's members.
     */
    static void widen(int first, int last, Ints out, Ctx ctx) {
        int i = Arrays.binarySearch(Variants.KEYS, first);
        if (i < 0) i = -i - 1;
        int walked = 0;
        for (; i < Variants.KEYS.length && Variants.KEYS[i] <= last; i++) {
            walked++;
            for (int k = Variants.FROM[i]; k < Variants.FROM[i + 1]; k++) out.add(Variants.VALUES[k], Variants.VALUES[k]);
        }
        ctx.work(walked + 1);
    }

    /** The general categories as runs of code points of one type. */
    static final class Categories {
        static final int[] STARTS;
        static final byte[] TYPES;
        /** Each category's code points, built when the class is initialized and never changed after. */
        static final Map<String, int[]> SETS;

        static {
            Ints starts = new Ints(4096);
            byte[] types = new byte[4096];
            int n = 0;
            int previous = -1;
            for (int c = 0; c <= CharSet.MAX; c++) {
                int t = Character.getType(c);
                if (t != previous) {
                    if (n == types.length) types = Arrays.copyOf(types, n * 2);
                    starts.add(c);
                    types[n++] = (byte) t;
                    previous = t;
                }
            }
            STARTS = starts.toArray();
            TYPES = Arrays.copyOf(types, n);
            Map<String, int[]> sets = new HashMap<>();
            CATEGORY_TYPES.forEach((name, t) -> sets.put(name, ranges(t)));
            SETS = Map.copyOf(sets);
        }

        static int[] ranges(int[] types) {
            Ints out = new Ints(64);
            for (int i = 0; i < STARTS.length; i++) {
                for (int t : types) {
                    if (TYPES[i] == t) {
                        int first = STARTS[i];
                        int last = i + 1 < STARTS.length ? STARTS[i + 1] - 1 : CharSet.MAX;
                        if (out.n > 0 && out.a[out.n - 1] + 1 == first) out.a[out.n - 1] = last;
                        else out.add(first, last);
                        break;
                    }
                }
            }
            return out.toArray();
        }

        private Categories() {}
    }

    /** The blocks: each block's ranges, read from one {@link Character.UnicodeBlock#of(int)} per 16 code points. */
    static final class Blocks {
        static final Map<Character.UnicodeBlock, int[]> RANGES = new HashMap<>();
        static final Map<String, Character.UnicodeBlock> BY_NAME = new HashMap<>();

        static {
            Map<Character.UnicodeBlock, Ints> ranges = new HashMap<>();
            for (int i = 0; i < (CharSet.MAX + 1) >> 4; i++) {
                Character.UnicodeBlock b = Character.UnicodeBlock.of(i << 4);
                if (b == null) continue;
                Ints r = ranges.computeIfAbsent(b, k -> new Ints(4));
                int first = i << 4;
                if (r.n > 0 && r.a[r.n - 1] + 1 == first) r.a[r.n - 1] = first + 15;
                else r.add(first, first + 15);
            }
            ranges.forEach((b, r) -> RANGES.put(b, r.toArray()));
            for (String name : BlockNames.NAMES.split(" ")) {
                if (name.equals("PrivateUse")) continue;
                try {
                    BY_NAME.put(name, Character.UnicodeBlock.forName(name));
                } catch (IllegalArgumentException unknownToThisJdk) {
                    // a block of a later Unicode than the running JDK carries is not a block here
                }
            }
        }

        private Blocks() {}
    }

    /**
     * The code points below U+20000 that have a case variant, each with its variants: the other code points whose
     * lower-case or whose upper-case string ({@link String#toLowerCase(Locale)} and {@link String#toUpperCase(Locale)} in
     * {@link Locale#ROOT}) is the same as its own. Built from each code point's two strings as numbers, and sorted arrays
     * of the few code points that share one with another, so the build holds about a megabyte at once.
     */
    static final class Variants {
        static final int[] KEYS;
        static final int[] FROM;
        static final int[] VALUES;
        static final int LIMIT = 0x20000;

        static {
            // each code point's lower- and upper-case string as a number: its one code point, or past the last code
            // point an index of the few strings of more than one; -1 for a surrogate
            Map<String, Integer> longer = new HashMap<>();
            int[] lower = new int[LIMIT];
            int[] upper = new int[LIMIT];
            java.util.BitSet lowerOfAnother = new java.util.BitSet(LIMIT);
            java.util.BitSet upperOfAnother = new java.util.BitSet(LIMIT);
            for (int c = 0; c < LIMIT; c++) {
                if (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE) {
                    lower[c] = upper[c] = -1;
                    continue;
                }
                String s = Character.toString(c);
                lower[c] = number(s.toLowerCase(Locale.ROOT), longer);
                upper[c] = number(s.toUpperCase(Locale.ROOT), longer);
                if (lower[c] != c && lower[c] < LIMIT) lowerOfAnother.set(lower[c]);
                if (upper[c] != c && upper[c] < LIMIT) upperOfAnother.set(upper[c]);
            }
            // a code point whose string is itself and no other's has no other code point with the same string
            long[] byLower = shared(lower, lowerOfAnother);
            long[] byUpper = shared(upper, upperOfAnother);
            Ints keys = new Ints(4096);
            Ints from = new Ints(4096);
            Ints values = new Ints(8192);
            int[] all = new int[16];
            for (int c = 0; c < LIMIT; c++) {
                if (lower[c] < 0) continue;
                int l = group(byLower, lower[c]);
                int lEnd = l < 0 ? -1 : first(byLower, lower[c] + 1);
                int u = group(byUpper, upper[c]);
                int uEnd = u < 0 ? -1 : first(byUpper, upper[c] + 1);
                if (l < 0 && u < 0) continue;
                int k = 0;
                int need = (l < 0 ? 1 : lEnd - l) + (u < 0 ? 1 : uEnd - u);
                if (all.length < need) all = new int[need];
                if (l < 0) all[k++] = c;
                else for (int i = l; i < lEnd; i++) all[k++] = (int) byLower[i];
                if (u < 0) all[k++] = c;
                else for (int i = u; i < uEnd; i++) all[k++] = (int) byUpper[i];
                Arrays.sort(all, 0, k);
                int start = values.n;
                for (int i = 0; i < k; i++) {
                    if (all[i] != c && (i == 0 || all[i] != all[i - 1])) values.add(all[i]);
                }
                if (values.n > start) {
                    keys.add(c);
                    from.add(start);
                }
            }
            from.add(values.n);
            KEYS = keys.toArray();
            FROM = from.toArray();
            VALUES = values.toArray();
        }

        /**
         * The code points whose string, as {@code numbers} gives it, another code point shares: each whose number is not
         * itself, and each that is another's ({@code ofAnother}); as (number, code point) pairs, sorted.
         */
        private static long[] shared(int[] numbers, java.util.BitSet ofAnother) {
            int n = 0;
            for (int c = 0; c < LIMIT; c++) if (numbers[c] >= 0 && (numbers[c] != c || ofAnother.get(c))) n++;
            long[] pairs = new long[n];
            n = 0;
            for (int c = 0; c < LIMIT; c++) {
                if (numbers[c] >= 0 && (numbers[c] != c || ofAnother.get(c))) pairs[n++] = (long) numbers[c] << 32 | c;
            }
            Arrays.sort(pairs);
            return pairs;
        }

        /** {@code s} as a number: its code point when it has one, else past the last code point, the same for equal strings. */
        private static int number(String s, Map<String, Integer> longer) {
            if (s.codePointCount(0, s.length()) == 1) return s.codePointAt(0);
            return CharSet.MAX + 1 + longer.computeIfAbsent(s, k -> longer.size());
        }

        /** The first index in {@code sorted} of a pair whose number is {@code number} or more. */
        private static int first(long[] sorted, int number) {
            int i = Arrays.binarySearch(sorted, (long) number << 32);
            return i < 0 ? -i - 1 : i;
        }

        /** The index in {@code sorted} of {@code number}'s first pair, or −1 when it has none. */
        private static int group(long[] sorted, int number) {
            int i = first(sorted, number);
            return i < sorted.length && (int) (sorted[i] >>> 32) == number ? i : -1;
        }

        private Variants() {}
    }
}
