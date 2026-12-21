package dev.rail8.xslt.xsl;

import dev.rail8.xslt.xdm.Charges;
import dev.rail8.xslt.xdm.XmlChars;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

/**
 * Package versions and version ranges: a version is integers joined by dots, then an optional hyphen and an NCName
 * ({@code 2.0.5}, {@code 3.10-alpha}); a range is {@code *} or a list of versions, prefixes ({@code 1.3.*}), lower
 * bounds ({@code 1.3+}), upper bounds ({@code to 4.0}) and both ({@code 1 to 5.*}).
 */
final class Versions {

    private Versions() { }

    /** The portions of a version: its integers as {@link BigInteger}s, then its name part when there is one. */
    static List<Object> parse(String text) {
        String s = text.strip();
        int dash = s.indexOf('-');
        String numeric = dash < 0 ? s : s.substring(0, dash);
        List<Object> out = new ArrayList<>();
        if (numeric.isEmpty() || numeric.startsWith(".") || numeric.endsWith(".")) return null;
        for (String p : numeric.split("\\.", -1)) {
            if (p.isEmpty()) return null;
            for (int i = 0; i < p.length(); i++) if (p.charAt(i) < '0' || p.charAt(i) > '9') return null;
            out.add(Charges.parse(p, 0, p.length()));
        }
        if (dash >= 0) {
            String name = s.substring(dash + 1);
            if (!XmlChars.isNCName(name)) return null;
            out.add(name);
        }
        return out;
    }

    /** Whether {@code text} is a version. */
    static boolean valid(String text) { return parse(text) != null; }

    /** Whether {@code range} is a version range. */
    static boolean validRange(String range) {
        String r = range.strip();
        if (r.equals("*")) return true;
        for (String part : r.split(",", -1)) if (!validPart(part.strip())) return false;
        return true;
    }

    private static boolean validPart(String p) {
        if (p.startsWith("to ") || p.startsWith("to\t") || p.startsWith("to\n") || p.startsWith("to\r")) return upper(p.substring(3).strip()) != null;
        int to = toAt(p);
        if (to >= 0) return parse(p.substring(0, to)) != null && upper(p.substring(to + 2).strip()) != null;
        if (p.endsWith("+")) return parse(p.substring(0, p.length() - 1)) != null;
        return upper(p) != null;
    }

    /** Where the word {@code to} between two versions starts, or -1. */
    private static int toAt(String p) {
        for (int i = 1; i + 3 < p.length(); i++) {
            if (Character.isWhitespace(p.charAt(i - 1)) && p.startsWith("to", i) && Character.isWhitespace(p.charAt(i + 2))) return i;
        }
        return -1;
    }

    /** A version or a prefix ({@code 1.3.*}): its portions, with a trailing null for a prefix; null when neither. */
    private static List<Object> upper(String p) {
        if (p.endsWith(".*")) {
            List<Object> v = parse(p.substring(0, p.length() - 2));
            if (v == null) return null;
            v.add(null);
            return v;
        }
        return parse(p);
    }

    /** Whether version {@code have} is in {@code range}; both are valid. */
    static boolean matches(String range, String have) {
        String r = range.strip();
        if (r.equals("*")) return true;
        List<Object> v = parse(have);
        for (String part : r.split(",", -1)) if (matchesPart(part.strip(), v)) return true;
        return false;
    }

    private static boolean matchesPart(String p, List<Object> v) {
        if (p.startsWith("to") && p.length() > 2 && Character.isWhitespace(p.charAt(2))) return atMost(v, upper(p.substring(3).strip()));
        int to = toAt(p);
        if (to >= 0) return compare(v, parse(p.substring(0, to))) >= 0 && atMost(v, upper(p.substring(to + 2).strip()));
        if (p.endsWith("+")) return compare(v, parse(p.substring(0, p.length() - 1))) >= 0;
        List<Object> u = upper(p);
        if (u.getLast() == null) return hasPrefix(v, u.subList(0, u.size() - 1));
        return compare(v, u) == 0;
    }

    /** Whether {@code v} is at most version {@code u}, or at most some version that prefix {@code u} matches. */
    private static boolean atMost(List<Object> v, List<Object> u) {
        if (u.getLast() != null) return compare(v, u) <= 0;
        List<Object> prefix = u.subList(0, u.size() - 1);
        return hasPrefix(v, prefix) || compare(v, prefix) <= 0;
    }

    private static boolean hasPrefix(List<Object> v, List<Object> prefix) {
        if (v.size() < prefix.size()) return false;
        for (int i = 0; i < prefix.size(); i++) if (portion(v.get(i), prefix.get(i)) != 0) return false;
        return true;
    }

    /** Compares two versions: trailing zero integers are dropped, then portions are compared from the left. */
    static int compare(List<Object> a, List<Object> b) {
        a = trimmed(a);
        b = trimmed(b);
        int n = Math.min(a.size(), b.size());
        for (int i = 0; i < n; i++) {
            int c = portion(a.get(i), b.get(i));
            if (c != 0) return c;
        }
        if (a.size() == b.size()) return 0;
        if (a.size() < b.size()) return b.get(n) instanceof BigInteger ? -1 : 1;
        return a.get(n) instanceof BigInteger ? 1 : -1;
    }

    private static List<Object> trimmed(List<Object> v) {
        int ints = 0;
        while (ints < v.size() && v.get(ints) instanceof BigInteger) ints++;
        int keep = ints;
        while (keep > 0 && ((BigInteger) v.get(keep - 1)).signum() == 0) keep--;
        List<Object> out = new ArrayList<>(v.subList(0, keep));
        out.addAll(v.subList(ints, v.size()));
        return out;
    }

    /** Integers compare by value, names by code point, and a name comes before an integer. */
    private static int portion(Object a, Object b) {
        if (a instanceof BigInteger x && b instanceof BigInteger y) return x.compareTo(y);
        if (a instanceof String x && b instanceof String y) return Integer.signum(codepoints(x, y));
        return a instanceof String ? -1 : 1;
    }

    private static int codepoints(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            int x = a.codePointAt(i);
            int y = b.codePointAt(j);
            if (x != y) return Integer.compare(x, y);
            i += Character.charCount(x);
            j += Character.charCount(y);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    }
}
