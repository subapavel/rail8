package dev.rail8.xslt.xdm;

/** The character classes of XML 1.0, fifth edition, and XML 1.1 that names and whitespace are made of. */
public final class XmlChars {

    private XmlChars() { }

    /** XML whitespace: space, tab, carriage return, line feed. */
    public static boolean isSpace(int c) { return c == 0x20 || c == 0x9 || c == 0xA || c == 0xD; }

    /** A character a name may start with, the colon left out (an NCName's start). */
    public static boolean isNameStart(int c) {
        if (c < 0x80) return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '_';
        return c >= 0xC0 && c <= 0xD6 || c >= 0xD8 && c <= 0xF6 || c >= 0xF8 && c <= 0x2FF || c >= 0x370 && c <= 0x37D
                || c >= 0x37F && c <= 0x1FFF || c == 0x200C || c == 0x200D || c >= 0x2070 && c <= 0x218F
                || c >= 0x2C00 && c <= 0x2FEF || c >= 0x3001 && c <= 0xD7FF || c >= 0xF900 && c <= 0xFDCF
                || c >= 0xFDF0 && c <= 0xFFFD || c >= 0x10000 && c <= 0xEFFFF;
    }

    /** A character a name may continue with, the colon left out (an NCName's). */
    public static boolean isName(int c) {
        if (c < 0x80) return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '-' || c == '.';
        return isNameStart(c) || c == 0xB7 || c >= 0x300 && c <= 0x36F || c == 0x203F || c == 0x2040;
    }

    /** A character XML 1.1 allows in a document: every code point but 0, the surrogates, 0xFFFE and 0xFFFF. */
    public static boolean isChar(int c) {
        return c >= 1 && c <= 0xD7FF || c >= 0xE000 && c <= 0xFFFD || c >= 0x10000 && c <= 0x10FFFF;
    }

    /** Whether {@code s} is an NCName. */
    public static boolean isNCName(CharSequence s) {
        int n = s.length();
        if (n == 0) return false;
        for (int i = 0; i < n; ) {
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
            int c = Character.codePointAt(s, i);
            if (c != ':' && !isName(c)) return false;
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
        boolean clean = n == 0 || !isSpace(s.charAt(0)) && !isSpace(s.charAt(n - 1));
        for (int i = 0; clean && i < n; i++) {
            char c = s.charAt(i);
            if (c != ' ' && isSpace(c) || c == ' ' && i + 1 < n && s.charAt(i + 1) == ' ') clean = false;
        }
        if (clean) return s;
        StringBuilder b = new StringBuilder(n);
        boolean space = false;
        for (int i = 0; i < n; i++) {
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
