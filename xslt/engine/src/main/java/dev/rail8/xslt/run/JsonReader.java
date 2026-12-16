package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.FunctionItem;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XmlChars;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;

/**
 * Reads a JSON text (RFC 7159, as {@code fn:parse-json} and {@code fn:json-to-xml} take it) into a {@link Sink}, value by
 * value in document order. It keeps its own stack, so nesting as deep as the text goes needs no Java stack. Strings and
 * keys reach the sink in their final form: escapes expanded or kept as the options say, characters XML does not allow
 * replaced. Duplicate keys are found here, on the final form, and handled as the options say: an ignored entry is read and
 * checked but never reaches the sink.
 */
final class JsonReader {

    /** What a reading builds. Characters come as a range of an array that is only valid during the call. */
    interface Sink {

        void startArray();

        void endArray();

        void startObject();

        void endObject();

        /**
         * The key of the object entry whose value comes next: as a string when the reader compares keys, else null;
         * {@code escaped} when it holds a backslash of an escape kept; {@code replaces} the index among the object's entries
         * so far of the one whose value the next value replaces, or −1 for a new entry.
         */
        void key(String key, char[] a, int off, int len, boolean escaped, int replaces);

        /** A string; {@code escaped} when it holds a backslash of an escape kept. */
        void string(char[] a, int off, int len, boolean escaped);

        /** A number as the text writes it. */
        void number(char[] a, int off, int len);

        void bool(boolean value);

        void none();
    }

    /** What happens to the later keys of an object that are the same as an earlier one. */
    enum Duplicates { REJECT, USE_FIRST, USE_LAST, RETAIN }

    /** The options of a reading: {@code fallback} is null when the replacement character stands for what XML does not allow. */
    record Options(boolean liberal, Duplicates duplicates, boolean escape, FunctionItem fallback) { }

    private static final byte ARRAY = 1, OBJECT = 2;
    private static final int VALUE = 0, AFTER = 1, KEY = 2;
    private static final int SMALL_OBJECT = 8;
    private static final Coerce FALLBACK_RESULT = new Coerce(Library.type("xs:string"), false);

    private final char[] in;
    private final int end;
    private final Options options;
    private final Ctx c;
    private final int at;
    private int pos;

    /** The containers open, innermost last; for each object, where its keys start on the key stack. */
    private byte[] kinds = new byte[16];
    private int[] keyStart = new int[16];
    private int depth;

    /** The keys of the objects open, when keys are compared; an object of many keys finds them through a table too. */
    private String[] keys = new String[16];
    private int keyTop;
    private final ArrayList<HashMap<String, Integer>> tables = new ArrayList<>();

    /** The depth of the object whose entry is being read and ignored, or −1. */
    private int mute = -1;

    /** The last string read: {@code sa[so, so + sl)}, and whether it keeps an escape. */
    private char[] sa;
    private int so;
    private int sl;
    private boolean sEscaped;
    private char[] buf = new char[64];
    private int blen;

    /** Keys read before, by a hash of their characters. */
    private final String[] keyCache = new String[256];

    private JsonReader(String text, Options options, Ctx c, int at) {
        this.in = text.toCharArray();
        this.end = in.length;
        this.options = options;
        this.c = c;
        this.at = at;
    }

    /** Reads {@code text} into {@code sink}: FOJS0001 when it is not JSON, FOJS0003 for a duplicate key rejected. */
    static void read(String text, Options options, Ctx c, int at, Sink sink) {
        new JsonReader(text, options, c, at).run(sink);
    }

    private boolean on() { return mute < 0; }

    private void run(Sink sink) {
        if (end > 0 && in[0] == '\uFEFF') pos = 1;
        boolean liberal = options.liberal;
        boolean compare = options.duplicates != Duplicates.RETAIN;
        int state = VALUE;
        while (true) {
            if (state == VALUE) {
                char ch = next("a value");
                switch (ch) {
                    case '{' -> {
                        pos++;
                        open(OBJECT);
                        if (on()) sink.startObject();
                        if (next("a key or '}'") == '}') {
                            pos++;
                            close(sink);
                            state = AFTER;
                        } else {
                            state = KEY;
                        }
                    }
                    case '[' -> {
                        pos++;
                        open(ARRAY);
                        if (on()) sink.startArray();
                        if (next("a value or ']'") == ']') {
                            pos++;
                            close(sink);
                            state = AFTER;
                        }
                    }
                    case '"' -> {
                        string();
                        if (on()) sink.string(sa, so, sl, sEscaped);
                        state = AFTER;
                    }
                    case 't' -> {
                        literal("true");
                        if (on()) sink.bool(true);
                        state = AFTER;
                    }
                    case 'f' -> {
                        literal("false");
                        if (on()) sink.bool(false);
                        state = AFTER;
                    }
                    case 'n' -> {
                        literal("null");
                        if (on()) sink.none();
                        state = AFTER;
                    }
                    default -> {
                        int from = pos;
                        number(liberal);
                        if (on()) sink.number(in, from, pos - from);
                        state = AFTER;
                    }
                }
            } else if (state == AFTER) {
                if (mute == depth) mute = -1;
                skipSpace();
                if (depth == 0) {
                    if (pos < end) throw invalid("the end of the text");
                    return;
                }
                if (pos == end) throw invalid(kinds[depth - 1] == ARRAY ? "',' or ']'" : "',' or '}'");
                char ch = in[pos];
                char close = kinds[depth - 1] == ARRAY ? ']' : '}';
                if (ch == ',') {
                    pos++;
                    if (liberal && next("a value") == close) {
                        pos++;
                        close(sink);
                    } else {
                        state = close == ']' ? VALUE : KEY;
                    }
                } else if (ch == close) {
                    pos++;
                    close(sink);
                } else {
                    throw invalid("',' or '" + close + "'");
                }
            } else {
                char ch = next("a key");
                String key = null;
                if (ch == '"') {
                    string();
                } else if (liberal && XmlChars.isNameStart(ch)) {
                    int from = pos;
                    while (pos < end && XmlChars.isName(in[pos])) pos++;
                    sa = in;
                    so = from;
                    sl = pos - from;
                    sEscaped = false;
                } else {
                    throw invalid("a key");
                }
                if (next("':'") != ':') throw invalid("':'");
                pos++;
                int replaces = -1;
                if (compare) {
                    key = keyString(sa, so, sl);
                    int earlier = find(key);
                    if (earlier >= 0) {
                        switch (options.duplicates) {
                            case REJECT -> throw Errors.dynamic("FOJS0003", "the key \"" + key + "\" is in the object twice", at);
                            case USE_FIRST -> {
                                if (on()) mute = depth;
                            }
                            default -> replaces = earlier;
                        }
                    } else {
                        addKey(key);
                    }
                }
                if (on()) sink.key(key, sa, so, sl, sEscaped, replaces);
                state = VALUE;
            }
        }
    }

    private void open(byte kind) {
        if (depth == kinds.length) {
            kinds = Arrays.copyOf(kinds, depth * 2);
            keyStart = Arrays.copyOf(keyStart, depth * 2);
        }
        kinds[depth] = kind;
        keyStart[depth] = keyTop;
        depth++;
    }

    private void close(Sink sink) {
        byte kind = kinds[depth - 1];
        if (on()) {
            if (kind == ARRAY) sink.endArray(); else sink.endObject();
        }
        depth--;
        if (kind == OBJECT) {
            Arrays.fill(keys, keyStart[depth], keyTop, null);
            keyTop = keyStart[depth];
            if (depth < tables.size()) tables.set(depth, null);
        }
    }

    /** The index of {@code key} among the keys of the innermost object, or −1. */
    private int find(String key) {
        int from = keyStart[depth - 1];
        int n = keyTop - from;
        if (n <= SMALL_OBJECT) {
            for (int i = from; i < keyTop; i++) {
                if (keys[i].equals(key)) return i - from;
            }
            return -1;
        }
        Integer i = table().get(key);
        return i == null ? -1 : i;
    }

    private void addKey(String key) {
        int from = keyStart[depth - 1];
        if (keyTop == keys.length) keys = Arrays.copyOf(keys, keyTop * 2);
        keys[keyTop++] = key;
        int n = keyTop - from;
        if (n > SMALL_OBJECT) {
            HashMap<String, Integer> t = table();
            if (n == SMALL_OBJECT + 1 && t.isEmpty()) {
                for (int i = from; i < keyTop; i++) t.put(keys[i], i - from);
            } else {
                t.put(key, n - 1);
            }
        }
    }

    private HashMap<String, Integer> table() {
        int d = depth - 1;
        while (tables.size() <= d) tables.add(null);
        HashMap<String, Integer> t = tables.get(d);
        if (t == null) tables.set(d, t = new HashMap<>());
        return t;
    }

    /** The string of these characters, the same instance as for the same key read before when the cache holds it. */
    private String keyString(char[] a, int off, int len) {
        int h = 0;
        for (int i = off; i < off + len; i++) h = 31 * h + a[i];
        int slot = (h ^ (h >>> 8)) & (keyCache.length - 1);
        String s = keyCache[slot];
        if (s != null && s.length() == len) {
            int i = 0;
            while (i < len && s.charAt(i) == a[off + i]) i++;
            if (i == len) return s;
        }
        s = new String(a, off, len);
        keyCache[slot] = s;
        return s;
    }

    /** Skips whitespace; the character there, or FOJS0001 naming what was {@code expected} at the end of the text. */
    private char next(String expected) {
        skipSpace();
        if (pos == end) throw invalid(expected);
        return in[pos];
    }

    private void skipSpace() {
        while (pos < end) {
            char ch = in[pos];
            if (ch != ' ' && ch != '\n' && ch != '\r' && ch != '\t') return;
            pos++;
        }
    }

    private void literal(String word) {
        int n = word.length();
        if (end - pos < n) throw invalid("true, false or null");
        for (int k = 0; k < n; k++) {
            if (in[pos + k] != word.charAt(k)) throw invalid("true, false or null");
        }
        pos += n;
    }

    /**
     * A number: {@code -?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?}; when liberal, also with a plus sign, leading zeros,
     * and no digits on one side of the point.
     */
    private void number(boolean liberal) {
        int from = pos;
        if (pos < end && (in[pos] == '-' || liberal && in[pos] == '+')) pos++;
        int intStart = pos;
        while (pos < end && digit(in[pos])) pos++;
        int intDigits = pos - intStart;
        int fracDigits = -1;
        if (pos < end && in[pos] == '.') {
            pos++;
            int f = pos;
            while (pos < end && digit(in[pos])) pos++;
            fracDigits = pos - f;
        }
        boolean ok = liberal ? intDigits + Math.max(fracDigits, 0) > 0
                : intDigits > 0 && fracDigits != 0 && !(intDigits > 1 && in[intStart] == '0');
        if (!ok) {
            pos = from;
            throw invalid("a value");
        }
        if (pos < end && (in[pos] == 'e' || in[pos] == 'E')) {
            pos++;
            if (pos < end && (in[pos] == '+' || in[pos] == '-')) pos++;
            int e = pos;
            while (pos < end && digit(in[pos])) pos++;
            if (pos == e) throw invalid("the digits of an exponent");
        }
    }

    private static boolean digit(char ch) { return ch >= '0' && ch <= '9'; }

    /**
     * A string from the quote at {@code pos}: its characters, escapes expanded or kept, left in {@code sa}, {@code so},
     * {@code sl}; the text itself when there is nothing to change.
     */
    private void string() {
        int from = ++pos;
        boolean escape = options.escape;
        int i = from;
        while (i < end) {
            char ch = in[i];
            if (ch == '"') {
                sa = in;
                so = from;
                sl = i - from;
                sEscaped = false;
                pos = i + 1;
                return;
            }
            if (ch == '\\' || ch < 0x20 || escape && ch >= 0x7F && ch <= 0x9F) break;
            i++;
        }
        blen = 0;
        sEscaped = false;
        append(in, from, i - from);
        pos = i;
        while (true) {
            if (pos == end) throw invalid("the end of the string");
            char ch = in[pos];
            if (ch == '"') {
                pos++;
                break;
            }
            if (ch < 0x20) throw invalid("an escape for the control character x" + Integer.toHexString(ch).toUpperCase(java.util.Locale.ROOT));
            if (ch != '\\') {
                pos++;
                if (escape && ch >= 0x7F && ch <= 0x9F) escaped(ch); else append(ch);
                continue;
            }
            if (pos + 1 == end) throw invalid("an escape");
            char e = in[pos + 1];
            pos += 2;
            switch (e) {
                case '"' -> append('"');
                case '/' -> append('/');
                case '\\' -> {
                    if (escape) escaped('\\'); else append('\\');
                }
                case 'b' -> special('\b');
                case 'f' -> special('\f');
                case 'n' -> special('\n');
                case 'r' -> special('\r');
                case 't' -> special('\t');
                case 'u' -> {
                    char u = hex4();
                    if (Character.isHighSurrogate(u) && pos + 6 <= end && in[pos] == '\\' && in[pos + 1] == 'u') {
                        int back = pos;
                        pos += 2;
                        char low = hex4();
                        if (Character.isLowSurrogate(low)) {
                            append(u);
                            append(low);
                            continue;
                        }
                        pos = back;
                    }
                    special(u);
                }
                default -> {
                    if (!options.liberal) {
                        pos -= 2;
                        throw invalid("an escape");
                    }
                    append(e);
                }
            }
        }
        sa = buf;
        so = 0;
        sl = blen;
    }

    private char hex4() {
        if (pos + 4 > end) throw invalid("four hexadecimal digits");
        int v = 0;
        for (int k = 0; k < 4; k++) {
            int d = Character.digit(in[pos + k], 16);
            if (d < 0 || in[pos + k] > 'f') throw invalid("four hexadecimal digits");
            v = v << 4 | d;
        }
        pos += 4;
        return (char) v;
    }

    /**
     * A character an escape gave: kept escaped when the options keep escapes and it is special, replaced when XML does not
     * allow it, else itself.
     */
    private void special(char ch) {
        boolean allowed = XmlChars.isChar(ch);
        if (options.escape) {
            if (ch < 0x20 || ch >= 0x7F && ch <= 0x9F || !allowed) escaped(ch); else append(ch);
        } else if (allowed) {
            append(ch);
        } else if (options.fallback == null) {
            append('\uFFFD');
        } else {
            Sequence r = Fn.call(options.fallback, c, new Sequence[] {StringValue.of(sixDigits(ch))}, at);
            String s = ((StringValue) FALLBACK_RESULT.apply(r, c, "XPTY0004", at).first()).value();
            // the result can be longer than the escape it replaces, so the string grows beyond the text read: charged here
            c.run.chargeBuilt(2L * s.length());
            c.run.charge(1 + s.length() / 4);
            for (int k = 0; k < s.length(); k++) append(s.charAt(k));
        }
    }

    /** The escape of {@code ch}: two characters where JSON has them, else six. */
    private void escaped(char ch) {
        sEscaped = true;
        append('\\');
        switch (ch) {
            case '\\' -> append('\\');
            case '\b' -> append('b');
            case '\f' -> append('f');
            case '\n' -> append('n');
            case '\r' -> append('r');
            case '\t' -> append('t');
            default -> {
                String s = sixDigits(ch);
                for (int k = 1; k < 6; k++) append(s.charAt(k));
            }
        }
    }

    private static String sixDigits(char ch) {
        String hex = Integer.toHexString(ch).toUpperCase(java.util.Locale.ROOT);
        return "\\u" + "0000".substring(hex.length()) + hex;
    }

    private void append(char ch) {
        if (blen == buf.length) buf = Arrays.copyOf(buf, blen * 2);
        buf[blen++] = ch;
    }

    private void append(char[] a, int off, int len) {
        if (blen + len > buf.length) buf = Arrays.copyOf(buf, Math.max(blen + len, buf.length * 2));
        System.arraycopy(a, off, buf, blen, len);
        blen += len;
    }

    private dev.rail8.xslt.xdm.XdmError invalid(String expected) {
        String found = pos >= end ? "the end of the text" : "'" + in[pos] + "'";
        return Errors.dynamic("FOJS0001", "the text is not JSON: " + expected + " expected at offset " + pos + ", " + found
                + " found", at);
    }

    /** The double nearest to the number of these characters, which {@link #number} read. */
    static double toDouble(char[] a, int off, int len) {
        int i = off;
        int to = off + len;
        boolean minus = false;
        if (a[i] == '-' || a[i] == '+') minus = a[i++] == '-';
        long digits = 0;
        int count = 0;
        int scale = 0;
        boolean point = false;
        for (; i < to; i++) {
            char ch = a[i];
            if (ch == '.') {
                point = true;
            } else if (ch >= '0' && ch <= '9') {
                if (digits == 0 && ch == '0') {
                    if (point) scale--;
                    continue;
                }
                if (++count > 15) return Double.parseDouble(new String(a, off, len));
                digits = digits * 10 + (ch - '0');
                if (point) scale--;
            } else {
                break;
            }
        }
        if (i < to) {
            // an exponent
            i++;
            boolean neg = false;
            if (a[i] == '+' || a[i] == '-') neg = a[i++] == '-';
            int e = 0;
            for (; i < to; i++) {
                if (e > 1000) return Double.parseDouble(new String(a, off, len));
                e = e * 10 + (a[i] - '0');
            }
            scale += neg ? -e : e;
        }
        double v;
        if (digits == 0) {
            v = 0;
        } else if (scale >= 0 && scale <= 22) {
            // the digits and the power of ten are exact, so one product rounds once
            v = digits * TENS[scale];
        } else if (scale < 0 && scale >= -22) {
            v = digits / TENS[-scale];
        } else {
            return Double.parseDouble(new String(a, off, len));
        }
        return minus ? -v : v;
    }

    /** The powers of ten that a double holds exactly. */
    private static final double[] TENS = {1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9, 1e10, 1e11, 1e12, 1e13, 1e14,
        1e15, 1e16, 1e17, 1e18, 1e19, 1e20, 1e21, 1e22};
}
