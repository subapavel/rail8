package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BinaryValue;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XmlChars;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static dev.rail8.xslt.run.Builtin.CONTEXT;
import static dev.rail8.xslt.run.Builtin.FOCUS;
import static dev.rail8.xslt.run.Builtin.LAZY;
import static dev.rail8.xslt.run.Builtin.PURE;
import static dev.rail8.xslt.run.Functions.collation;
import static dev.rail8.xslt.run.Functions.str;
import static dev.rail8.xslt.run.Functions.string;

/** The functions on strings and URIs. */
final class Strings {

    private Strings() { }

    /** Charges the fuel of reading {@code chars} characters: one unit for each 16, and one for the call. */
    static void work(Ctx c, long chars) { c.run.charge(1 + (chars >> 4)); }

    static void register(Library l) {
        l.add("fn:codepoints-to-string(xs:integer*) as xs:string", PURE | LAZY, (c, a, at) -> {
            StringBuilder b = new StringBuilder();
            SequenceIterator it = a[0].iterate();
            for (Item i; (i = it.next()) != null; ) {
                c.run.tick();
                long cp = ((IntegerValue) i).isLong() ? ((IntegerValue) i).longValue() : -1;
                if (cp < 0 || cp > 0x10FFFF || !XmlChars.isChar((int) cp)) {
                    throw Errors.dynamic("FOCH0001", "the code point " + i + " is not a character", at);
                }
                b.appendCodePoint((int) cp);
            }
            return string(b.toString(), c);
        });
        l.add("fn:string-to-codepoints(xs:string?) as xs:integer*", PURE, (c, a, at) -> {
            String s = str(a[0]);
            work(c, s.length());
            int[] cps = s.codePoints().toArray();
            Item[] out = new Item[cps.length];
            for (int i = 0; i < cps.length; i++) out[i] = IntegerValue.of(cps[i]);
            c.run.chargeBuilt(16L * out.length + 24L * out.length);
            return Items.wrap(out, 0, out.length);
        });
        l.add("fn:compare(xs:string?, xs:string?) as xs:integer?", PURE, (c, a, at) -> compare(a[0], a[1], Collation.CODEPOINT, c));
        l.add("fn:compare(xs:string?, xs:string?, xs:string) as xs:integer?", PURE,
                (c, a, at) -> compare(a[0], a[1], collation(a[2], c, at), c));
        l.add("fn:codepoint-equal(xs:string?, xs:string?) as xs:boolean?", PURE, (c, a, at) -> {
            if (a[0].isEmpty() || a[1].isEmpty()) return Items.EMPTY;
            return BooleanValue.of(str(a[0]).equals(str(a[1])));
        });
        l.add("fn:string-join(xs:anyAtomicType*) as xs:string", PURE | LAZY, (c, a, at) -> join(a[0], "", c, at));
        l.add("fn:string-join(xs:anyAtomicType*, xs:string) as xs:string", PURE | LAZY, (c, a, at) -> join(a[0], str(a[1]), c, at));
        l.add("fn:substring(xs:string?, xs:double) as xs:string", PURE, (c, a, at) -> substring(str(a[0]), num(a[1]), Double.POSITIVE_INFINITY, c));
        l.add("fn:substring(xs:string?, xs:double, xs:double) as xs:string", PURE, (c, a, at) -> substring(str(a[0]), num(a[1]), num(a[2]), c));
        l.add("fn:string-length() as xs:integer", FOCUS, (c, a, at) -> {
            if (c.item == null) throw Errors.noFocus(at);
            return length(Values.string(c.item, at), c);
        });
        l.unary("fn:string-length(xs:string?) as xs:integer", PURE, (c, a, at) -> length(str(a), c));
        l.add("fn:normalize-space() as xs:string", FOCUS, (c, a, at) -> {
            if (c.item == null) throw Errors.noFocus(at);
            return space(Values.string(c.item, at), c);
        });
        l.add("fn:normalize-space(xs:string?) as xs:string", PURE, (c, a, at) -> space(str(a[0]), c));
        l.add("fn:normalize-unicode(xs:string?) as xs:string", PURE, (c, a, at) -> normalize(str(a[0]), "NFC", c, at));
        l.add("fn:normalize-unicode(xs:string?, xs:string) as xs:string", PURE,
                (c, a, at) -> normalize(str(a[0]), str(a[1]).strip().toUpperCase(Locale.ROOT), c, at));
        l.add("fn:upper-case(xs:string?) as xs:string", PURE, (c, a, at) -> {
            String s = str(a[0]);
            work(c, s.length());
            return string(s.toUpperCase(Locale.ROOT), c);
        });
        l.add("fn:lower-case(xs:string?) as xs:string", PURE, (c, a, at) -> {
            String s = str(a[0]);
            work(c, s.length());
            return string(s.toLowerCase(Locale.ROOT), c);
        });
        l.add("fn:translate(xs:string?, xs:string, xs:string) as xs:string", PURE, (c, a, at) -> translate(str(a[0]), str(a[1]), str(a[2]), c));
        l.add("fn:contains(xs:string?, xs:string?) as xs:boolean", PURE, (c, a, at) -> contains(a, Collation.CODEPOINT, c, 0));
        l.add("fn:contains(xs:string?, xs:string?, xs:string) as xs:boolean", PURE,
                (c, a, at) -> contains(a, collation(a[2], c, at), c, 0));
        l.add("fn:starts-with(xs:string?, xs:string?) as xs:boolean", PURE, (c, a, at) -> contains(a, Collation.CODEPOINT, c, 1));
        l.add("fn:starts-with(xs:string?, xs:string?, xs:string) as xs:boolean", PURE,
                (c, a, at) -> contains(a, collation(a[2], c, at), c, 1));
        l.add("fn:ends-with(xs:string?, xs:string?) as xs:boolean", PURE, (c, a, at) -> contains(a, Collation.CODEPOINT, c, 2));
        l.add("fn:ends-with(xs:string?, xs:string?, xs:string) as xs:boolean", PURE,
                (c, a, at) -> contains(a, collation(a[2], c, at), c, 2));
        l.add("fn:substring-before(xs:string?, xs:string?) as xs:string", PURE, (c, a, at) -> around(a, Collation.CODEPOINT, c, true));
        l.add("fn:substring-before(xs:string?, xs:string?, xs:string) as xs:string", PURE,
                (c, a, at) -> around(a, collation(a[2], c, at), c, true));
        l.add("fn:substring-after(xs:string?, xs:string?) as xs:string", PURE, (c, a, at) -> around(a, Collation.CODEPOINT, c, false));
        l.add("fn:substring-after(xs:string?, xs:string?, xs:string) as xs:string", PURE,
                (c, a, at) -> around(a, collation(a[2], c, at), c, false));
        Patterns.register(l);
        l.add("fn:tokenize(xs:string?) as xs:string*", PURE, (c, a, at) -> {
            String s = XmlChars.collapse(str(a[0]));
            work(c, s.length());
            if (s.isEmpty()) return Items.EMPTY;
            List<Item> out = new ArrayList<>();
            for (String t : s.split(" ")) out.add(StringValue.of(t));
            return Functions.ofList(out, c);
        });
        l.add("fn:contains-token(xs:string*, xs:string) as xs:boolean", PURE,
                (c, a, at) -> containsToken(a[0], str(a[1]), Collation.CODEPOINT, c));
        l.add("fn:contains-token(xs:string*, xs:string, xs:string) as xs:boolean", PURE,
                (c, a, at) -> containsToken(a[0], str(a[1]), collation(a[2], c, at), c));
        l.add("fn:collation-key(xs:string) as xs:base64Binary", PURE, (c, a, at) -> collationKey(str(a[0]), Collation.CODEPOINT, c));
        l.add("fn:collation-key(xs:string, xs:string) as xs:base64Binary", PURE,
                (c, a, at) -> collationKey(str(a[0]), collation(a[1], c, at), c));

        l.add("fn:resolve-uri(xs:string?) as xs:anyURI?", CONTEXT, (c, a, at) -> resolve(a[0], c.env.staticBaseUri(), at));
        l.add("fn:resolve-uri(xs:string?, xs:string) as xs:anyURI?", PURE, (c, a, at) -> resolve(a[0], str(a[1]), at));
        l.add("fn:encode-for-uri(xs:string?) as xs:string", PURE, (c, a, at) -> escape(str(a[0]), 0, c));
        l.add("fn:iri-to-uri(xs:string?) as xs:string", PURE, (c, a, at) -> escape(str(a[0]), 1, c));
        l.add("fn:escape-html-uri(xs:string?) as xs:string", PURE, (c, a, at) -> escape(str(a[0]), 2, c));
    }

    private static double num(Sequence s) { return ((DoubleValue) s.first()).value(); }

    static Sequence compare(Sequence x, Sequence y, Collation k, Ctx c) {
        if (x.isEmpty() || y.isEmpty()) return Items.EMPTY;
        String a = str(x);
        String b = str(y);
        work(c, Math.min(a.length(), b.length()));
        return IntegerValue.of(Integer.signum(k.compare(a, b)));
    }

    static Sequence collationKey(String s, Collation k, Ctx c) {
        work(c, s.length());
        byte[] key = k.key(s);
        c.run.chargeBuilt(40 + key.length);
        return BinaryValue.of(key, BuiltInType.BASE64_BINARY);
    }

    private static Sequence join(Sequence items, String separator, Ctx c, int at) {
        StringBuilder b = new StringBuilder();
        SequenceIterator it = items.iterate();
        boolean first = true;
        for (Item i; (i = it.next()) != null; ) {
            c.run.tick();
            if (!first) b.append(separator);
            first = false;
            b.append(((AtomicValue) i).stringValue());
            if (b.length() > Integer.MAX_VALUE / 4) c.run.chargeBuilt(Long.MAX_VALUE);
        }
        work(c, b.length());
        return string(b.toString(), c);
    }

    /** {@code fn:substring}: the characters at positions p with {@code round(start) <= p < round(start) + round(length)}. */
    static Sequence substring(String s, double start, double length, Ctx c) {
        double from = round(start);
        double to = from + round(length);
        if (Double.isNaN(from) || Double.isNaN(to) || to <= 1) return StringValue.EMPTY;
        work(c, s.length());
        StringBuilder b = new StringBuilder();
        int p = 1;
        for (int i = 0; i < s.length(); p++) {
            int cp = s.codePointAt(i);
            int n = Character.charCount(cp);
            if (p >= from && p < to) b.appendCodePoint(cp);
            else if (p >= to) break;
            i += n;
        }
        return string(b.toString(), c);
    }

    private static double round(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) return d;
        return Math.floor(d + 0.5);
    }

    private static Sequence length(String s, Ctx c) {
        work(c, s.length());
        return IntegerValue.of(s.codePointCount(0, s.length()));
    }

    private static Sequence space(String s, Ctx c) {
        work(c, s.length());
        return string(XmlChars.collapse(s), c);
    }

    private static Sequence normalize(String s, String form, Ctx c, int at) {
        work(c, s.length());
        if (form.isEmpty()) return string(s, c);
        Normalizer.Form f = switch (form) {
            case "NFC" -> Normalizer.Form.NFC;
            case "NFD" -> Normalizer.Form.NFD;
            case "NFKC" -> Normalizer.Form.NFKC;
            case "NFKD" -> Normalizer.Form.NFKD;
            default -> throw Errors.dynamic("FOCH0003", "the normalization form " + form + " is not supported", at);
        };
        return string(Normalizer.normalize(s, f), c);
    }

    private static Sequence translate(String s, String map, String trans, Ctx c) {
        work(c, s.length() + map.length());
        int[] from = map.codePoints().toArray();
        int[] to = trans.codePoints().toArray();
        StringBuilder b = new StringBuilder(s.length());
        s.codePoints().forEach(cp -> {
            for (int i = 0; i < from.length; i++) {
                if (from[i] == cp) {
                    if (i < to.length) b.appendCodePoint(to[i]);
                    return;
                }
            }
            b.appendCodePoint(cp);
        });
        return string(b.toString(), c);
    }

    /** {@code fn:contains} (0), {@code fn:starts-with} (1) and {@code fn:ends-with} (2), under the collation {@code k}. */
    static Sequence contains(Sequence[] a, Collation k, Ctx c, int which) {
        String s = str(a[0]);
        String t = str(a[1]);
        work(c, which == 0 ? s.length() : t.length());
        boolean r;
        if (k == Collation.CODEPOINT) {
            r = switch (which) {
                case 0 -> s.contains(t);
                case 1 -> s.startsWith(t);
                default -> s.endsWith(t);
            };
        } else {
            r = switch (which) {
                case 0 -> k.indexOf(s, t) >= 0;
                case 1 -> k.startsWith(s, t);
                default -> k.endsWith(s, t);
            };
        }
        return BooleanValue.of(r);
    }

    /** {@code fn:substring-before} when {@code before}, else {@code fn:substring-after}, under the collation {@code k}. */
    static Sequence around(Sequence[] a, Collation k, Ctx c, boolean before) {
        String s = str(a[0]);
        String t = str(a[1]);
        work(c, s.length());
        int i = k == Collation.CODEPOINT ? s.indexOf(t) : k.indexOf(s, t);
        if (i < 0) return StringValue.EMPTY;
        return string(before ? s.substring(0, i) : s.substring(i + t.length()), c);
    }

    static Sequence containsToken(Sequence input, String token, Collation k, Ctx c) {
        String t = XmlChars.trim(token);
        if (t.isEmpty()) return BooleanValue.FALSE;
        SequenceIterator it = input.iterate();
        for (Item i; (i = it.next()) != null; ) {
            String s = ((AtomicValue) i).stringValue();
            work(c, s.length());
            for (String part : XmlChars.collapse(s).split(" ")) if (k.equal(part, t)) return BooleanValue.TRUE;
        }
        return BooleanValue.FALSE;
    }

    static Sequence resolve(Sequence relative, String base, int at) {
        if (relative.isEmpty()) return Items.EMPTY;
        String r = str(relative);
        try {
            URI rel = new URI(r);
            if (rel.isAbsolute()) return StringValue.uri(r);
            if (base == null || base.isEmpty()) throw Errors.dynamic("FONS0005", "the static base URI is absent", at);
            URI b = new URI(base);
            if (!b.isAbsolute() || b.getRawFragment() != null || b.isOpaque() && !r.isEmpty()) throw Errors.dynamic("FORG0002", "the base URI " + base + " is not absolute", at);
            if (r.isEmpty()) return StringValue.uri(b.toString());
            return StringValue.uri(resolve(b, rel).toString());
        } catch (URISyntaxException e) {
            throw Errors.dynamic("FORG0002", "the URI cannot be resolved: " + e.getMessage(), at);
        }
    }

    /** RFC 3986 resolution: {@link URI#resolve} differs for an empty path and for dot segments the base keeps. */
    private static URI resolve(URI base, URI rel) throws URISyntaxException {
        if (rel.getRawAuthority() != null) return new URI(rel.getScheme() == null ? base.getScheme() + ":" + rel : rel.toString());
        String path;
        String query = rel.getRawQuery();
        if (rel.getRawPath() == null || rel.getRawPath().isEmpty()) {
            path = base.getRawPath();
            if (query == null) query = base.getRawQuery();
        } else if (rel.getRawPath().startsWith("/")) {
            path = dots(rel.getRawPath());
        } else {
            String bp = base.getRawPath() == null ? "" : base.getRawPath();
            String merged = base.getRawAuthority() != null && bp.isEmpty() ? "/" + rel.getRawPath()
                    : bp.substring(0, bp.lastIndexOf('/') + 1) + rel.getRawPath();
            path = dots(merged);
        }
        StringBuilder b = new StringBuilder(base.getScheme()).append(':');
        if (base.getRawAuthority() != null) b.append("//").append(base.getRawAuthority());
        b.append(path);
        if (query != null) b.append('?').append(query);
        if (rel.getRawFragment() != null) b.append('#').append(rel.getRawFragment());
        return new URI(b.toString());
    }

    private static String dots(String path) {
        StringBuilder out = new StringBuilder();
        String in = path;
        while (!in.isEmpty()) {
            if (in.startsWith("../")) in = in.substring(3);
            else if (in.startsWith("./")) in = in.substring(2);
            else if (in.startsWith("/./")) in = in.substring(2);
            else if (in.equals("/.")) in = "/";
            else if (in.startsWith("/../") || in.equals("/..")) {
                in = "/" + in.substring(in.equals("/..") ? 3 : 4);
                int i = out.lastIndexOf("/");
                out.setLength(Math.max(i, 0));
            } else if (in.equals(".") || in.equals("..")) in = "";
            else {
                int i = in.indexOf('/', 1);
                if (i < 0) i = in.length();
                out.append(in, 0, i);
                in = in.substring(i);
            }
        }
        return out.toString();
    }

    /** {@code fn:encode-for-uri} (0), {@code fn:iri-to-uri} (1), {@code fn:escape-html-uri} (2). */
    private static Sequence escape(String s, int mode, Ctx c) {
        work(c, s.length());
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            boolean keep = switch (mode) {
                case 0 -> cp < 128 && (Character.isLetterOrDigit(cp) || "-_.~".indexOf(cp) >= 0);
                case 1 -> cp > 32 && cp < 127 && "<>\"{}|\\^`".indexOf(cp) < 0;
                default -> cp >= 32 && cp < 127;
            };
            if (keep) b.appendCodePoint(cp);
            else for (byte x : new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8)) {
                b.append('%').append(Character.toUpperCase(Character.forDigit((x >> 4) & 15, 16)))
                        .append(Character.toUpperCase(Character.forDigit(x & 15, 16)));
            }
        }
        return string(b.toString(), c);
    }
}
