package dev.rail8.xslt.xdm;

/** The character classes of XML 1.0, fifth edition, and XML 1.1 that names and whitespace are made of. */
public final class XmlChars {

    private XmlChars() { }

    /** XML whitespace: space, tab, carriage return, line feed. */
    public static boolean isSpace(int c) { return c <= 0x20 && (c == 0x20 || c == 0x9 || c == 0xA || c == 0xD); }

    /** The ASCII characters a name may start with ({@link #START}) or continue with ({@link #NAME}), the colon left out. */
    private static final byte[] ASCII = new byte[0x80];
    private static final byte START = 1;
    private static final byte NAME = 2;

    static {
        for (int c = 0; c < 0x80; c++) {
            boolean letter = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '_';
            boolean other = c >= '0' && c <= '9' || c == '-' || c == '.';
            ASCII[c] = (byte) ((letter ? START | NAME : 0) | (other ? NAME : 0));
        }
    }

    /** A character a name may start with, the colon left out (an NCName's start). */
    public static boolean isNameStart(int c) {
        if (c < 0x80) return (ASCII[c] & START) != 0;
        return c >= 0xC0 && c <= 0xD6 || c >= 0xD8 && c <= 0xF6 || c >= 0xF8 && c <= 0x2FF || c >= 0x370 && c <= 0x37D
                || c >= 0x37F && c <= 0x1FFF || c == 0x200C || c == 0x200D || c >= 0x2070 && c <= 0x218F
                || c >= 0x2C00 && c <= 0x2FEF || c >= 0x3001 && c <= 0xD7FF || c >= 0xF900 && c <= 0xFDCF
                || c >= 0xFDF0 && c <= 0xFFFD || c >= 0x10000 && c <= 0xEFFFF;
    }

    /** A character a name may continue with, the colon left out (an NCName's). */
    public static boolean isName(int c) {
        if (c < 0x80) return (ASCII[c] & NAME) != 0;
        return isNameStart(c) || c == 0xB7 || c >= 0x300 && c <= 0x36F || c == 0x203F || c == 0x2040;
    }

    /**
     * A character of XML 1.0, the characters a string of the engine may hold: tab, line feed, carriage return, and every
     * code point from 0x20 but the surrogates, 0xFFFE and 0xFFFF.
     */
    public static boolean isChar(int c) {
        return c >= 0x20 && c <= 0xD7FF || c == 0x9 || c == 0xA || c == 0xD || c >= 0xE000 && c <= 0xFFFD
                || c >= 0x10000 && c <= 0x10FFFF;
    }

    /** Whether {@code s} is an NCName. */
    public static boolean isNCName(CharSequence s) {
        int n = s.length();
        if (n == 0) return false;
        for (int i = 0; i < n; ) {
            char ch = s.charAt(i);
            if (ch < 0x80) {
                if ((ASCII[ch] & (i == 0 ? START : NAME)) == 0) return false;
                i++;
                continue;
            }
            int c = Character.codePointAt(s, i);
            if (i == 0 ? !isNameStart(c) : !isName(c)) return false;
            i += Character.charCount(c);
        }
        return true;
    }

    /** Whether {@code s} is an XML Name: NCNames joined by colons, starting with a name start or a colon. */
    public static boolean isName(CharSequence s) {
        int n = s.length();
        if (n == 0) return false;
        for (int i = 0; i < n; ) {
            int c = Character.codePointAt(s, i);
            boolean ok = c == ':' || (i == 0 ? isNameStart(c) : isName(c));
            if (!ok) return false;
            i += Character.charCount(c);
        }
        return true;
    }

    /** Whether {@code s} is an Nmtoken: one or more name characters, colons included. */
    public static boolean isNmtoken(CharSequence s) {
        int n = s.length();
        if (n == 0) return false;
        for (int i = 0; i < n; ) {
            char ch = s.charAt(i);
            if (ch < 0x80) {
                if ((ASCII[ch] & NAME) == 0 && ch != ':') return false;
                i++;
                continue;
            }
            int c = Character.codePointAt(s, i);
            if (!isName(c)) return false;
            i += Character.charCount(c);
        }
        return true;
    }

    /** Whether {@code s} is a QName: an NCName, or two joined by one colon. */
    public static boolean isQName(CharSequence s) {
        int colon = -1;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == ':') {
                if (colon >= 0) return false;
                colon = i;
            }
        }
        if (colon < 0) return isNCName(s);
        return isNCName(s.subSequence(0, colon)) && isNCName(s.subSequence(colon + 1, s.length()));
    }

    /** {@code s} with each whitespace character replaced by a space (the XSD whiteSpace facet {@code replace}). */
    public static String replace(String s) {
        int i = 0;
        while (i < s.length() && !(s.charAt(i) == 0x9 || s.charAt(i) == 0xA || s.charAt(i) == 0xD)) i++;
        if (i == s.length()) return s;
        char[] cs = s.toCharArray();
        for (; i < cs.length; i++) if (cs[i] == 0x9 || cs[i] == 0xA || cs[i] == 0xD) cs[i] = ' ';
        return new String(cs);
    }

    /** {@code s} with whitespace collapsed: runs to one space, none at the ends (the XSD whiteSpace facet {@code collapse}). */
    public static String collapse(String s) {
        int n = s.length();
        int i = 0;
        while (i < n) {
            char c = s.charAt(i);
            if (c <= ' ' && isSpace(c) && (c != ' ' || i == 0 || i == n - 1 || s.charAt(i + 1) == ' ')) break;
            i++;
        }
        if (i == n) return s;
        StringBuilder b = new StringBuilder(n);
        boolean space = false;
        for (i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (isSpace(c)) {
                space = b.length() > 0;
            } else {
                if (space) b.append(' ');
                space = false;
                b.append(c);
            }
        }
        return b.toString();
    }

    /** {@code s} with whitespace at both ends removed, its inner characters untouched. */
    public static String trim(String s) {
        int from = 0;
        int to = s.length();
        while (from < to && isSpace(s.charAt(from))) from++;
        while (to > from && isSpace(s.charAt(to - 1))) to--;
        return from == 0 && to == s.length() ? s : s.substring(from, to);
    }
}
