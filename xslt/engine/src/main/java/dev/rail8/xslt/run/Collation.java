package dev.rail8.xslt.run;

import java.nio.charset.StandardCharsets;

/**
 * The collations of the engine's own: the Unicode codepoint collation and the HTML ASCII case-insensitive collation
 * (F&O 3.1 §5.3.2 and §5.3.5). Both compare strings code point by code point; the second first maps the letters
 * {@code A} to {@code Z} to {@code a} to {@code z} and leaves every other character as it is. Both match substrings,
 * and give each string a collation key: the UTF-8 bytes of the string as it compares, whose order as unsigned bytes is
 * the collation's order.
 */
public enum Collation {

    CODEPOINT("http://www.w3.org/2005/xpath-functions/collation/codepoint"),
    HTML_ASCII("http://www.w3.org/2005/xpath-functions/collation/html-ascii-case-insensitive");

    private final String uri;

    Collation(String uri) { this.uri = uri; }

    /** The URI that names it. */
    public String uri() { return uri; }

    /** The collation {@code uri} names, an absolute URI; null when the engine has none of that name. */
    public static Collation named(String uri) {
        if (uri.equals(CODEPOINT.uri)) return CODEPOINT;
        if (uri.equals(HTML_ASCII.uri)) return HTML_ASCII;
        return null;
    }

    /** {@code c} as this collation compares it. */
    private char fold(char c) { return this == HTML_ASCII && c >= 'A' && c <= 'Z' ? (char) (c + 32) : c; }

    /** {@code s} as this collation compares it: for the HTML ASCII collation, its letters A to Z in lower case. */
    public String fold(String s) {
        if (this == CODEPOINT) return s;
        int i = 0;
        while (i < s.length() && (s.charAt(i) < 'A' || s.charAt(i) > 'Z')) i++;
        if (i == s.length()) return s;
        char[] out = s.toCharArray();
        for (; i < out.length; i++) out[i] = fold(out[i]);
        return new String(out);
    }

    /** Negative, zero or positive as {@code a} sorts before, with or after {@code b}. */
    public int compare(String a, String b) {
        if (this == CODEPOINT) return Values.compareCodepoints(a, b);
        int n = Math.min(a.length(), b.length());
        for (int i = 0; i < n; i++) {
            char x = fold(a.charAt(i));
            char y = fold(b.charAt(i));
            if (x != y) {
                boolean xs = Character.isSurrogate(x);
                boolean ys = Character.isSurrogate(y);
                if (xs == ys) return x - y;
                return xs ? 1 : -1;
            }
        }
        return a.length() - b.length();
    }

    /** Whether {@code a} and {@code b} are equal under this collation. */
    public boolean equal(String a, String b) {
        if (this == CODEPOINT) return a.equals(b);
        if (a.length() != b.length()) return false;
        for (int i = 0; i < a.length(); i++) if (fold(a.charAt(i)) != fold(b.charAt(i))) return false;
        return true;
    }

    /** Where {@code t} first matches in {@code s}, in chars, or -1. Folding keeps lengths, so offsets are those of {@code s}. */
    int indexOf(String s, String t) { return fold(s).indexOf(fold(t)); }

    boolean startsWith(String s, String t) { return s.length() >= t.length() && equal(s.substring(0, t.length()), t); }

    boolean endsWith(String s, String t) { return s.length() >= t.length() && equal(s.substring(s.length() - t.length()), t); }

    /** The collation key of {@code s}. */
    byte[] key(String s) { return fold(s).getBytes(StandardCharsets.UTF_8); }
}
