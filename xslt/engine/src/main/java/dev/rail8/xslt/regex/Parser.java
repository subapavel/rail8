package dev.rail8.xslt.regex;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads a pattern into its syntax tree: the grammar of XSD 1.1 Part 2, Appendix G, with its rules for the hyphen in a
 * character group, for all three dialects, and what F&amp;O 3.1 adds for {@link Dialect#XPATH}. It counts its depth
 * explicitly and refuses a nesting above the limit, so its recursion is bounded; case-insensitive mode is resolved here.
 */
final class Parser {

    static final int S = 1;
    static final int M = 2;
    static final int I = 4;
    static final int X = 8;
    static final int Q = 16;

    /**
     * The sets of the multi-character escapes, each also complemented (its name and {@code !}), and of {@code .} without
     * and with the flag {@code s}: all built when the class is initialized, and never changed after.
     */
    static final Map<String, int[]> ESCAPES = escapes();

    private static Map<String, int[]> escapes() {
        Map<String, int[]> m = new HashMap<>();
        for (String name : new String[] {"s", "i5", "c5", "i2", "c2", "d", "w"}) {
            m.put(name, build(name));
            m.put(name + "!", build(name + "!"));
        }
        m.put("dot", build("dot"));
        m.put("dotall", build("dotall"));
        return Map.copyOf(m);
    }

    private final String p;
    private final Dialect dialect;
    private final int flags;
    private final Ctx ctx;
    private final List<String> warnings;
    private int pos;
    private int depth;
    private int groups;
    private final List<Boolean> closed = new ArrayList<>();

    private Parser(String pattern, Dialect dialect, int flags, Ctx ctx, List<String> warnings) {
        this.p = pattern;
        this.dialect = dialect;
        this.flags = flags;
        this.ctx = ctx;
        this.warnings = warnings;
    }

    /** The flags as bits; FLAGS for a letter other than {@code s m i x q}, and for any flag in an XSD dialect. */
    static int flags(String flags, Dialect dialect) throws RegexError {
        int bits = 0;
        for (int i = 0; i < flags.length(); i++) {
            char c = flags.charAt(i);
            int bit = switch (c) {
                case 's' -> S;
                case 'm' -> M;
                case 'i' -> I;
                case 'x' -> X;
                case 'q' -> Q;
                default -> 0;
            };
            if (bit == 0 || dialect != Dialect.XPATH) {
                throw new RegexError(RegexError.Kind.FLAGS, "invalid regex flag '" + c + "'", i);
            }
            bits |= bit;
        }
        return bits;
    }

    /** The tree of {@code pattern}, its number of capturing groups set in {@code groupCount[0]}. */
    static Node parse(String pattern, Dialect dialect, int flags, Ctx ctx, List<String> warnings, int[] groupCount)
            throws RegexError {
        long bytes = 0;
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            bytes += c < 0x80 ? 1 : c < 0x800 ? 2 : Character.isHighSurrogate(c) ? 2 : Character.isLowSurrogate(c) ? 2 : 3;
        }
        ctx.work(bytes);
        if (bytes > ctx.limits.patternBytes()) {
            throw new RegexError(RegexError.Kind.LIMIT, "the pattern passes patternBytes", -1);
        }
        Parser parser = new Parser(pattern, dialect, flags, ctx, warnings);
        Node tree;
        if ((flags & Q) != 0) {
            List<Node> chars = new ArrayList<>();
            for (int i = 0; i < pattern.length(); i += Character.charCount(pattern.codePointAt(i))) {
                chars.add(parser.literal(pattern.codePointAt(i)));
            }
            tree = Node.cat(chars.toArray(Node[]::new));
        } else {
            tree = parser.regExp();
            if (parser.pos < pattern.length()) throw parser.syntax("unexpected '" + pattern.charAt(parser.pos) + "'");
        }
        groupCount[0] = parser.groups;
        return tree;
    }

    private RegexError syntax(String message) {
        return new RegexError(RegexError.Kind.SYNTAX, message + " at offset " + pos + " of the pattern", pos);
    }

    private boolean xpath() { return dialect == Dialect.XPATH; }

    private boolean has(int flag) { return (flags & flag) != 0; }

    /** Under the x flag, skips the four whitespace characters. */
    private void ws() {
        if (!has(X)) return;
        while (pos < p.length()) {
            char c = p.charAt(pos);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') return;
            pos++;
        }
    }

    private boolean more() { return pos < p.length(); }

    private int peek() { return p.codePointAt(pos); }

    private int peekAt(int i) { return i < p.length() ? p.charAt(i) : -1; }

    private void enter() throws RegexError {
        if (++depth > ctx.limits.nesting()) {
            throw new RegexError(RegexError.Kind.LIMIT, "the pattern nests deeper than the nesting limit", pos);
        }
    }

    private Node regExp() throws RegexError {
        List<Node> branches = new ArrayList<>();
        branches.add(branch());
        while (more() && p.charAt(pos) == '|') {
            pos++;
            branches.add(branch());
        }
        return branches.size() == 1 ? branches.getFirst() : Node.alt(branches.toArray(Node[]::new));
    }

    private Node branch() throws RegexError {
        List<Node> items = new ArrayList<>();
        while (true) {
            ws();
            if (!more()) break;
            char c = p.charAt(pos);
            if (c == '|' || c == ')') break;
            items.add(piece());
        }
        return items.size() == 1 ? items.getFirst() : Node.cat(items.toArray(Node[]::new));
    }

    private Node piece() throws RegexError {
        Node atom = atom();
        ws();
        if (!more()) return atom;
        int min;
        int max;
        switch (p.charAt(pos)) {
            case '?' -> { min = 0; max = 1; pos++; }
            case '*' -> { min = 0; max = Node.UNBOUNDED; pos++; }
            case '+' -> { min = 1; max = Node.UNBOUNDED; pos++; }
            case '{' -> {
                pos++;
                ws();
                min = number();
                ws();
                if (more() && p.charAt(pos) == ',') {
                    pos++;
                    ws();
                    max = more() && p.charAt(pos) == '}' ? Node.UNBOUNDED : number();
                    ws();
                } else {
                    max = min;
                }
                if (!more() || p.charAt(pos) != '}') throw syntax("a quantifier is not closed by '}'");
                pos++;
                if (max != Node.UNBOUNDED && min > max) throw syntax("a quantifier's minimum is above its maximum");
            }
            default -> { return atom; }
        }
        boolean greedy = true;
        if (xpath()) {
            ws();
            if (more() && p.charAt(pos) == '?') {
                pos++;
                greedy = false;
            }
        }
        return Node.rep(atom, min, max, greedy);
    }

    /** Digits of a quantity; a value above 2^31-1 counts as 2^31-1. */
    private int number() throws RegexError {
        long n = 0;
        int digits = 0;
        while (true) {
            if (digits > 0) ws();
            if (!more()) break;
            char c = p.charAt(pos);
            if (c < '0' || c > '9') break;
            n = Math.min(Integer.MAX_VALUE, n * 10 + (c - '0'));
            digits++;
            pos++;
        }
        if (digits == 0) throw syntax("a quantifier needs a number");
        return (int) n;
    }

    private Node atom() throws RegexError {
        ws();
        if (!more()) throw syntax("the pattern ends where an atom is expected");
        int c = peek();
        switch (c) {
            case '(' -> {
                pos++;
                enter();
                int number = 0;
                if (xpath()) {
                    if (p.startsWith("?:", pos)) {
                        pos += 2;
                    } else {
                        number = ++groups;
                        closed.add(false);
                    }
                }
                Node body = regExp();
                ws();
                if (!more() || p.charAt(pos) != ')') throw syntax("a group is not closed by ')'");
                pos++;
                if (number > 0) closed.set(number - 1, true);
                depth--;
                return Node.group(number, body);
            }
            case '[' -> {
                return Node.set(classExpr());
            }
            case '\\' -> {
                return escapeOutside();
            }
            case '.' -> {
                pos++;
                return Node.set(escape(has(S) ? "dotall" : "dot"));
            }
            case '^', '$' -> {
                if (xpath()) {
                    pos++;
                    boolean m = has(M);
                    return Node.anchor(c == '^' ? (m ? Node.MBOL : Node.BOL) : (m ? Node.MEOL : Node.EOL));
                }
                pos++;
                return literal(c);
            }
            case '?', '*', '+', '{', '}', ')', '|', ']' -> throw syntax("unexpected '" + (char) c + "'");
            default -> {
                pos += Character.charCount(c);
                return literal(c);
            }
        }
    }

    /** A literal character: under the i flag the set of itself and its case variants. */
    private Node literal(int c) throws RegexError {
        if (!has(I)) return Node.chr(c);
        int[] v = Unicode.variants(c);
        ctx.work(1 + v.length);
        if (v.length == 0) return Node.chr(c);
        int[] pairs = new int[2 * v.length + 2];
        pairs[0] = c;
        pairs[1] = c;
        for (int i = 0; i < v.length; i++) {
            pairs[2 * i + 2] = v[i];
            pairs[2 * i + 3] = v[i];
        }
        return Node.set(CharSet.normalize(pairs, pairs.length, ctx));
    }

    private Node escapeOutside() throws RegexError {
        int at = pos;
        pos++;
        ws();
        if (!more()) throw syntax("the pattern ends after '\\'");
        int c = peek();
        if (xpath() && c >= '1' && c <= '9') {
            pos++;
            int n = c - '0';
            while (more()) {
                char d = p.charAt(pos);
                if (d < '0' || d > '9' || n * 10 + (d - '0') > groups) break;
                n = n * 10 + (d - '0');
                pos++;
            }
            if (n > groups) {
                pos = at;
                throw syntax("a back-reference to a group that does not exist");
            }
            if (!closed.get(n - 1)) {
                pos = at;
                throw syntax("a back-reference to a group that is not closed");
            }
            return Node.backref(n, has(I));
        }
        int single = singleEscape(c);
        if (single >= 0) {
            pos += Character.charCount(c);
            return literal(single);
        }
        return Node.set(classEscape(c, true));
    }

    /** The character a single-character escape stands for, or -1. */
    private int singleEscape(int c) {
        return switch (c) {
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case '\\', '|', '.', '?', '*', '+', '(', ')', '{', '}', '-', '[', ']', '^' -> c;
            case '$' -> xpath() ? '$' : -1;
            default -> -1;
        };
    }

    /** A multi-character, category or block escape at {@code pos} (after the backslash), as its code points. */
    private int[] classEscape(int c, boolean outside) throws RegexError {
        switch (c) {
            case 's', 'S', 'i', 'I', 'c', 'C', 'd', 'D', 'w', 'W' -> {
                pos++;
                String name = switch (Character.toLowerCase((char) c)) {
                    case 's' -> "s";
                    case 'i' -> dialect == Dialect.XSD10 ? "i2" : "i5";
                    case 'c' -> dialect == Dialect.XSD10 ? "c2" : "c5";
                    case 'd' -> "d";
                    default -> "w";
                };
                return Character.isUpperCase(c) ? escape(name + "!") : escape(name);
            }
            case 'p', 'P' -> {
                pos++;
                if (outside) ws();
                if (!more() || p.charAt(pos) != '{') throw syntax("'\\" + (char) c + "' needs '{'");
                pos++;
                StringBuilder name = new StringBuilder();
                while (true) {
                    if (outside) ws();
                    if (!more()) throw syntax("a property escape is not closed by '}'");
                    char k = p.charAt(pos);
                    if (k == '}') break;
                    if (!(k >= 'a' && k <= 'z' || k >= 'A' && k <= 'Z' || k >= '0' && k <= '9' || k == '-')) {
                        throw syntax("a property name holds '" + k + "'");
                    }
                    name.append(k);
                    pos++;
                }
                int nameAt = pos - name.length();
                pos++;
                String n = name.toString();
                int[] set;
                if (n.startsWith("Is") && n.length() > 2) {
                    set = Unicode.blockOf(n.substring(2));
                    if (set == null) {
                        if (dialect != Dialect.XSD11) {
                            pos = nameAt;
                            throw syntax("unknown block name '" + n.substring(2) + "'");
                        }
                        warnings.add(n.substring(2));
                        ctx.work(1);
                        return CharSet.ALL;
                    }
                } else {
                    set = Unicode.category(n);
                    if (set == null) {
                        pos = nameAt;
                        throw syntax("unknown category '" + n + "'");
                    }
                }
                ctx.work(set.length >> 1);
                ctx.sized(set.length);
                return c == 'P' ? CharSet.complement(set, ctx) : set;
            }
            default -> throw syntax("an unknown escape '\\" + Character.toString(c) + "'");
        }
    }

    /** The code points of a multi-character escape or of {@code .}, charged as the ranges it reads. */
    private int[] escape(String name) throws RegexError {
        int[] set = ESCAPES.get(name);
        ctx.work(set.length >> 1);
        ctx.sized(set.length);
        return set;
    }

    private static int[] build(String name) {
        Ctx free = new Ctx(units -> { }, RegexLimits.defaults());
        try {
            if (name.endsWith("!")) return CharSet.complement(build(name.substring(0, name.length() - 1)), free);
            return switch (name) {
                case "s" -> new int[] {'\t', '\n', '\r', '\r', ' ', ' '};
                case "i5" -> NameChars.START_5;
                case "c5" -> NameChars.NAME_5;
                case "i2" -> NameChars.START_2;
                case "c2" -> NameChars.NAME_2;
                case "d" -> Unicode.category("Nd");
                case "w" -> CharSet.complement(CharSet.union(CharSet.union(Unicode.category("P"), Unicode.category("Z"), free),
                        Unicode.category("C"), free), free);
                case "dot" -> new int[] {0, '\n' - 1, '\n' + 1, '\r' - 1, '\r' + 1, CharSet.MAX};
                default -> CharSet.ALL;
            };
        } catch (RegexError unreachable) {
            throw new IllegalStateException(unreachable);
        }
    }

    /** A character class expression at {@code pos}, which holds '['. */
    private int[] classExpr() throws RegexError {
        pos++;
        enter();
        boolean negative = false;
        if (more() && p.charAt(pos) == '^') {
            pos++;
            negative = true;
        }
        Ints wide = new Ints(8);
        int[] asIs = CharSet.EMPTY;
        int parts = 0;
        while (true) {
            if (!more()) throw syntax("a character group is not closed by ']'");
            int c = peek();
            int next = peekAt(pos + 1);
            if (c == ']') {
                if (parts == 0) throw syntax("an empty character group");
                break;
            }
            if (c == '-' && next == '[') {
                if (parts == 0) throw syntax("a subtraction from an empty character group");
                break;
            }
            if (c == '[') throw syntax("'[' inside a character group");
            int single;
            boolean bareHyphen = false;
            if (c == '\\') {
                pos++;
                if (!more()) throw syntax("the pattern ends after '\\'");
                int e = peek();
                single = singleEscape(e);
                if (single < 0) {
                    // A class escape is a part of its own: a '-' after it starts the next part.
                    asIs = CharSet.union(asIs, classEscape(e, false), ctx);
                    parts++;
                    continue;
                }
                pos += Character.charCount(e);
            } else {
                single = c;
                bareHyphen = c == '-';
                pos += Character.charCount(c);
            }
            int last = single;
            if (more() && p.charAt(pos) == '-') {
                int after = peekAt(pos + 1);
                boolean hyphenAlone = after == '[' || after == ']' || after == '-' && peekAt(pos + 2) == '[';
                if (!hyphenAlone) {
                    // The hyphen makes a range with the characters on both sides of it.
                    if (after == '-' || after == -1) {
                        throw syntax("'-' after a character of a group, followed by neither a character other than"
                                + " '-', nor ']', nor '-['");
                    }
                    if (bareHyphen) throw syntax("a range that starts with an unescaped '-'");
                    pos++;
                    int e = peek();
                    if (e == '\\') {
                        pos++;
                        if (!more()) throw syntax("the pattern ends after '\\'");
                        last = singleEscape(peek());
                        if (last < 0) throw syntax("a range that ends with a class escape");
                        pos += Character.charCount(peek());
                    } else if (e == '[') {
                        throw syntax("'[' inside a character group");
                    } else {
                        last = e;
                        pos += Character.charCount(e);
                    }
                    if (last < single) throw syntax("a range whose end is below its start");
                }
            }
            wide.add(single, last);
            parts++;
        }
        int[] set = CharSet.normalize(wide.a, wide.n, ctx);
        if (has(I)) {
            Ints widened = new Ints(set.length + 8);
            for (int i = 0; i < set.length; i += 2) {
                widened.add(set[i], set[i + 1]);
                Unicode.widen(set[i], set[i + 1], widened, ctx);
            }
            set = CharSet.normalize(widened.a, widened.n, ctx);
        }
        set = CharSet.union(set, asIs, ctx);
        if (negative) set = CharSet.complement(set, ctx);
        if (p.charAt(pos) == '-') {
            pos++;
            set = CharSet.subtract(set, classExpr(), ctx);
        }
        if (!more() || p.charAt(pos) != ']') throw syntax("a character group is not closed by ']'");
        pos++;
        depth--;
        return set;
    }
}
