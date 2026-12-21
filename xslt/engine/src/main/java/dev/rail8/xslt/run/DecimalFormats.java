package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xdm.XmlChars;

import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * The decimal formats of a static context, which {@code fn:format-number} reads: the unnamed one and the named ones, each
 * by the expanded name it was declared with.
 */
public final class DecimalFormats {

    /** The properties of one decimal format: each character a code point, infinity and NaN strings. */
    public record Format(int decimalSeparator, int groupingSeparator, int exponentSeparator, int percent, int perMille,
            int zeroDigit, int digit, int patternSeparator, int minusSign, String infinity, String nan) {

        /** The format of a static context that declares none: the ASCII digits, {@code .}, {@code ,} and {@code -}. */
        public static final Format STANDARD = new Format('.', ',', 'e', '%', 0x2030, '0', '#', ';', '-', "Infinity", "NaN");

        /** The names of the properties, as xsl:decimal-format spells its attributes. */
        public static final String[] PROPERTIES = {"decimal-separator", "grouping-separator", "exponent-separator", "percent",
            "per-mille", "zero-digit", "digit", "pattern-separator", "minus-sign", "infinity", "NaN"};

        /**
         * This format with the properties of {@code values} set, each by its name in {@link #PROPERTIES}. Throws
         * IllegalArgumentException with a message that names the property when a value that must be one character is
         * not, or when the zero digit is not a digit whose value is zero.
         */
        public Format with(Map<String, String> values) {
            int[] c = {decimalSeparator, groupingSeparator, exponentSeparator, percent, perMille, zeroDigit, digit,
                patternSeparator, minusSign};
            String inf = infinity;
            String n = nan;
            for (Map.Entry<String, String> e : values.entrySet()) {
                switch (e.getKey()) {
                    case "infinity" -> inf = e.getValue();
                    case "NaN" -> n = e.getValue();
                    default -> {
                        int i = index(e.getKey());
                        String v = e.getValue();
                        if (v.isEmpty() || v.codePointCount(0, v.length()) != 1) {
                            throw new IllegalArgumentException("the " + e.getKey() + " must be one character, not '" + v + "'");
                        }
                        c[i] = v.codePointAt(0);
                    }
                }
            }
            if (Character.getType(c[5]) != Character.DECIMAL_DIGIT_NUMBER || Character.digit(c[5], 10) != 0) {
                throw new IllegalArgumentException("the zero-digit must be a digit whose value is zero");
            }
            return new Format(c[0], c[1], c[2], c[3], c[4], c[5], c[6], c[7], c[8], inf, n);
        }

        /**
         * What makes two picture characters the same, as "the percent is one of the digits", or null when the picture
         * characters all differ.
         */
        public String clash() {
            int[] c = {decimalSeparator, groupingSeparator, exponentSeparator, percent, perMille, digit, patternSeparator};
            for (int i = 0; i < c.length; i++) {
                if (c[i] >= zeroDigit && c[i] <= zeroDigit + 9) return "the " + PICTURE[i] + " is one of the digits";
                for (int j = 0; j < i; j++) if (c[i] == c[j]) return "the " + PICTURE[j] + " and the " + PICTURE[i] + " are one character";
            }
            return null;
        }

        private static final String[] PICTURE = {"decimal-separator", "grouping-separator", "exponent-separator", "percent",
            "per-mille", "digit", "pattern-separator"};

        private static int index(String property) {
            for (int i = 0; i < 9; i++) if (PROPERTIES[i].equals(property)) return i;
            throw new IllegalArgumentException("no decimal format property " + property);
        }
    }

    /** The decimal formats of a static context that declares none. */
    public static final DecimalFormats STANDARD = new DecimalFormats(Format.STANDARD, Map.of());

    private final Format unnamed;
    private final Map<QName, Format> named;

    public DecimalFormats(Format unnamed, Map<QName, Format> named) {
        this.unnamed = unnamed;
        this.named = Map.copyOf(named);
    }

    /** The unnamed decimal format. */
    Format unnamed() { return unnamed; }

    /**
     * The format {@code name} picks, an EQName or a lexical QName whose prefix {@code namespaces} resolves (no prefix: no
     * namespace), with the whitespace around it ignored; the unnamed format when {@code name} is null. Raises FODF1280
     * when the name is not one, or names no format.
     */
    Format named(String name, UnaryOperator<String> namespaces, int at) {
        if (name == null) return unnamed;
        String s = XmlChars.trim(name);
        QName q = eqName(s, namespaces);
        Format f = q == null ? null : named.get(q);
        if (f == null) throw XdmError.at("FODF1280", "no decimal format is named '" + s + "'", at);
        return f;
    }

    /** The expanded name of {@code s}, an EQName or a lexical QName; null when it is neither or its prefix is unknown. */
    static QName eqName(String s, UnaryOperator<String> namespaces) {
        if (s.startsWith("Q{")) {
            int close = s.indexOf('}');
            if (close < 0 || s.indexOf('{', 2) >= 0) return null;
            String local = s.substring(close + 1);
            return XmlChars.isNCName(local) ? QName.of(s.substring(2, close), local) : null;
        }
        int colon = s.indexOf(':');
        if (colon < 0) return XmlChars.isNCName(s) ? QName.of("", s) : null;
        String prefix = s.substring(0, colon);
        String local = s.substring(colon + 1);
        if (!XmlChars.isNCName(prefix) || !XmlChars.isNCName(local)) return null;
        String uri = namespaces == null ? null : namespaces.apply(prefix);
        return uri == null || uri.isEmpty() ? null : new QName(uri, local, prefix);
    }
}
