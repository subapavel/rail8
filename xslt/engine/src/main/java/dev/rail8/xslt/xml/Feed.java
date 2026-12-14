package dev.rail8.xslt.xml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * What fills a scanner's window with UTF-8: the stream's own bytes when it is UTF-8, else the stream transcoded. It counts
 * the source bytes it reads against {@code maxBytes} and, on the tree path, {@code treeBytes}. A read that fails throws its
 * own exception unchanged.
 */
abstract class Feed {

    /** How the input is read, as decided from its first bytes and its declaration. */
    enum Kind { UTF8, UTF16BE, UTF16LE, DECODER, TEXT }

    /** The decision, kept so the input can be read again to count lines for an error. */
    record Decision(Kind kind, Charset charset, int skip) { }

    final XmlScanner s;
    final long maxBytes;
    final long treeBytes;
    final boolean tree;
    /** Source bytes read so far. */
    long raw;
    /** UTF-8 bytes delivered so far. */
    long produced;
    Decision decision;

    Feed(XmlScanner s, long maxBytes, long treeBytes, boolean tree) {
        this.s = s;
        this.maxBytes = maxBytes;
        this.treeBytes = treeBytes;
        this.tree = tree;
    }

    /** Writes UTF-8 into {@code b} from {@code off}, at most {@code max} bytes; the count, or −1 at the end. */
    abstract int fill(byte[] b, int off, int max) throws IOException;

    /** Counts {@code n} source bytes against the limits. */
    final void count(int n) {
        raw += n;
        if (raw > maxBytes) throw s.limit(ParseError.Reason.BYTES, produced);
        if (tree && raw > treeBytes) throw s.limit(ParseError.Reason.TREE, produced);
    }

    @SuppressWarnings("unchecked")
    static <T extends Throwable> RuntimeException sneaky(Throwable t) throws T {
        throw (T) t;
    }

    // ------------------------------------------------------------------ detection

    /**
     * Opens the feed of {@code in}: reads its first bytes, detects the encoding by XML 1.0 Appendix F, reads the encoding its
     * declaration names, checks that the two agree, and returns the feed that delivers the input as UTF-8.
     */
    static Feed open(XmlScanner s, InputStream in, long maxBytes, long treeBytes, boolean tree, int headLimit)
            throws IOException {
        Head h = new Head(s, in, maxBytes, treeBytes, tree);
        h.charges = true;
        h.need(4);
        byte[] b = h.buf;
        int n = h.len;
        int b0 = n > 0 ? b[0] & 0xFF : -1, b1 = n > 1 ? b[1] & 0xFF : -1, b2 = n > 2 ? b[2] & 0xFF : -1, b3 = n > 3 ? b[3] & 0xFF : -1;
        Kind family;
        Charset cs = null;
        int skip = 0;
        boolean bom = true;
        if (b0 == 0 && b1 == 0 && b2 == 0xFE && b3 == 0xFF) {
            family = Kind.DECODER; cs = Charset.forName("UTF-32BE"); skip = 4;
        } else if (b0 == 0xFF && b1 == 0xFE && b2 == 0 && b3 == 0) {
            family = Kind.DECODER; cs = Charset.forName("UTF-32LE"); skip = 4;
        } else if (b0 == 0 && b1 == 0 && b2 == 0xFF && b3 == 0xFE || b0 == 0xFE && b1 == 0xFF && b2 == 0 && b3 == 0) {
            throw s.encoding(0, "an octet order of UCS-4 that is not supported");
        } else if (b0 == 0xFE && b1 == 0xFF) {
            family = Kind.UTF16BE; skip = 2;
        } else if (b0 == 0xFF && b1 == 0xFE) {
            family = Kind.UTF16LE; skip = 2;
        } else if (b0 == 0xEF && b1 == 0xBB && b2 == 0xBF) {
            family = Kind.UTF8; skip = 3;
        } else {
            bom = false;
            if (b0 == 0 && b1 == 0 && b2 == 0 && b3 == '<') { family = Kind.DECODER; cs = Charset.forName("UTF-32BE"); }
            else if (b0 == '<' && b1 == 0 && b2 == 0 && b3 == 0) { family = Kind.DECODER; cs = Charset.forName("UTF-32LE"); }
            else if (b0 == 0 && b1 == 0 && b2 == '<' && b3 == 0 || b0 == 0 && b1 == '<' && b2 == 0 && b3 == 0) {
                throw s.encoding(0, "an octet order of UCS-4 that is not supported");
            }
            else if (b0 == 0 && b1 == '<' && b2 == 0 && b3 == '?') family = Kind.UTF16BE;
            else if (b0 == '<' && b1 == 0 && b2 == '?' && b3 == 0) family = Kind.UTF16LE;
            else if (b0 == 0x4C && b1 == 0x6F && b2 == 0xA7 && b3 == 0x94) { family = Kind.DECODER; cs = Charset.forName("IBM037"); }
            else family = Kind.UTF8;
        }
        Charset familyCs = switch (family) {
            case UTF8 -> StandardCharsets.UTF_8;
            case UTF16BE -> StandardCharsets.UTF_16BE;
            case UTF16LE -> StandardCharsets.UTF_16LE;
            default -> cs;
        };
        // the declaration, decoded in the detected family: its encoding pseudo-attribute and its extent in bytes
        Declared d = declared(h, skip, familyCs, headLimit, s);
        Kind kind = family;
        Charset use = familyCs;
        if (d != null && d.name != null) {
            Charset declared = s.runtime().charset(d.name);
            if (declared == null) throw s.encoding(0, "the encoding '" + clip(d.name) + "' is not known");
            String canon = declared.name();
            boolean agrees;
            if (family == Kind.UTF16BE || family == Kind.UTF16LE) {
                agrees = canon.equals("UTF-16") || declared.equals(familyCs);
            } else if (family == Kind.DECODER && familyCs.name().startsWith("UTF-32")) {
                agrees = canon.equals("UTF-32") || declared.equals(familyCs);
            } else if (bom && family == Kind.UTF8) {
                agrees = declared.equals(StandardCharsets.UTF_8);
            } else {
                agrees = sameText(h.buf, skip, d.end, familyCs, declared);
                if (agrees && !declared.equals(familyCs)) {
                    if (declared.equals(StandardCharsets.UTF_8)) { kind = Kind.UTF8; use = declared; }
                    else if (declared.equals(StandardCharsets.UTF_16BE) || declared.equals(StandardCharsets.UTF_16LE)
                            || canon.equals("UTF-16") || canon.startsWith("UTF-32")) agrees = false;
                    else { kind = Kind.DECODER; use = declared; }
                }
            }
            if (!agrees) throw s.encoding(0, "the declared encoding '" + clip(d.name) + "' contradicts the one detected");
        } else if (family == Kind.DECODER && familyCs.name().equals("IBM037")) {
            throw s.encoding(0, "an EBCDIC input without an encoding declaration");
        }
        Feed f = switch (kind) {
            case UTF8 -> new Utf8(s, h, skip, maxBytes, treeBytes, tree);
            case UTF16BE, UTF16LE -> new Utf16(s, h, skip, kind == Kind.UTF16BE, maxBytes, treeBytes, tree);
            default -> new Decoding(s, h, skip, use, maxBytes, treeBytes, tree);
        };
        f.decision = new Decision(kind, use, skip);
        return f;
    }

    /** A feed of the same decision over a fresh stream, for counting lines; no limits but the offset it reads to. */
    static Feed reopen(XmlScanner s, InputStream in, Decision d) throws IOException {
        Head h = new Head(s, in, Long.MAX_VALUE, Long.MAX_VALUE, false);
        h.need(d.skip());
        return switch (d.kind()) {
            case UTF8, TEXT -> new Utf8(s, h, d.skip(), Long.MAX_VALUE, Long.MAX_VALUE, false);
            case UTF16BE, UTF16LE -> new Utf16(s, h, d.skip(), d.kind() == Kind.UTF16BE, Long.MAX_VALUE, Long.MAX_VALUE, false);
            case DECODER -> new Decoding(s, h, d.skip(), d.charset(), Long.MAX_VALUE, Long.MAX_VALUE, false);
        };
    }

    private static String clip(String name) { return name.length() > 64 ? name.substring(0, 64) : name; }

    private static boolean sameText(byte[] b, int from, int to, Charset a, Charset c) {
        try {
            String x = a.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(b, from, to - from)).toString();
            String y = c.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(b, from, to - from)).toString();
            return x.equals(y);
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    /** The encoding a declaration names, or null, and the byte where the declaration ends. */
    private record Declared(String name, int end) { }

    /**
     * Reads the declaration at {@code skip} in {@code cs}, leniently: the scanner checks its syntax later. Null when the input
     * does not start with {@code <?xml} and white space.
     */
    private static Declared declared(Head h, int skip, Charset cs, int headLimit, XmlScanner s) throws IOException {
        int unit = cs.name().startsWith("UTF-32") ? 4 : cs.name().startsWith("UTF-16") ? 2 : 1;
        h.need(skip + 6 * unit);
        String start = decodeLenient(h.buf, skip, Math.min(h.len, skip + 6 * unit), cs);
        if (!start.startsWith("<?xml") || start.length() < 6 || " \t\r\n".indexOf(start.charAt(5)) < 0) return null;
        // read until "?>" in the family's units
        int at = skip;
        for (;;) {
            if (!h.need(at + 2 * unit)) return new Declared(null, h.len);
            String two = decodeLenient(h.buf, at, at + 2 * unit, cs);
            if (two.equals("?>")) break;
            at += unit;
            if (at - skip > headLimit) throw s.limit(ParseError.Reason.TOKEN, 0);
        }
        int end = at + 2 * unit;
        // the declaration decoded whole, at most two bytes a unit, charged before
        if (h.charges && end - skip > 512) s.charge(2L * (end - skip));
        String decl = decodeLenient(h.buf, skip, end, cs);
        int e = decl.indexOf("encoding");
        if (e < 0) return new Declared(null, end);
        int i = e + 8;
        while (i < decl.length() && " \t\r\n".indexOf(decl.charAt(i)) >= 0) i++;
        if (i >= decl.length() || decl.charAt(i) != '=') return new Declared(null, end);
        i++;
        while (i < decl.length() && " \t\r\n".indexOf(decl.charAt(i)) >= 0) i++;
        if (i >= decl.length() || decl.charAt(i) != '"' && decl.charAt(i) != '\'') return new Declared(null, end);
        int q = decl.indexOf(decl.charAt(i), i + 1);
        if (q < 0) return new Declared(null, end);
        return new Declared(decl.substring(i + 1, q), end);
    }

    private static String decodeLenient(byte[] b, int from, int to, Charset cs) {
        return new String(b, from, Math.max(0, to - from), cs);
    }

    /** The first bytes of the stream, read once and handed on to the feed. */
    static final class Head {
        final XmlScanner s;
        final InputStream in;
        final long maxBytes;
        final long treeBytes;
        final boolean tree;
        byte[] buf = new byte[512];
        int len;
        boolean end;
        /** Whether growth beyond the first 512 bytes is charged to the scanner; a feed that only counts lines reads less. */
        boolean charges;

        Head(XmlScanner s, InputStream in, long maxBytes, long treeBytes, boolean tree) {
            this.s = s;
            this.in = in;
            this.maxBytes = maxBytes;
            this.treeBytes = treeBytes;
            this.tree = tree;
        }

        /** Reads until {@code n} bytes are here; false when the stream ends first. */
        boolean need(int n) throws IOException {
            while (len < n && !end) {
                if (n > buf.length) {
                    int want = Math.max(n, buf.length * 2);
                    if (charges) s.charge(want - buf.length);
                    buf = Arrays.copyOf(buf, want);
                }
                int r = in.read(buf, len, buf.length - len);
                if (r < 0) {
                    end = true;
                } else {
                    len += r;
                    if (len > maxBytes) throw s.limit(ParseError.Reason.BYTES, 0);
                    if (tree && len > treeBytes) throw s.limit(ParseError.Reason.TREE, 0);
                }
            }
            return len >= n;
        }
    }

    // ------------------------------------------------------------------ feeds

    /** UTF-8 read straight into the window; the scanner validates it. */
    static final class Utf8 extends Feed {
        private final InputStream in;
        private byte[] head;
        private int headAt;
        private final int headLen;

        Utf8(XmlScanner s, Head h, int skip, long maxBytes, long treeBytes, boolean tree) {
            super(s, maxBytes, treeBytes, tree);
            in = h.in;
            head = h.buf;
            headAt = skip;
            headLen = h.len;
            raw = h.len;
        }

        @Override
        int fill(byte[] b, int off, int max) throws IOException {
            if (head != null) {
                int n = Math.min(max, headLen - headAt);
                System.arraycopy(head, headAt, b, off, n);
                headAt += n;
                if (headAt == headLen) head = null;
                if (n > 0 || max == 0) {
                    produced += n;
                    return n;
                }
            }
            int r = in.read(b, off, max);
            if (r < 0) return -1;
            count(r);
            produced += r;
            return r;
        }
    }

    /** A caller's UTF-8 bytes, copied into the window; never written. */
    static final class Text extends Feed {
        private final byte[] src;
        private int at;
        private final int end;

        Text(XmlScanner s, byte[] src, int off, int len, long maxBytes, long treeBytes, boolean tree) {
            super(s, maxBytes, treeBytes, tree);
            this.src = src;
            this.end = off + len;
            int start = off;
            if (len >= 3 && (src[off] & 0xFF) == 0xEF && (src[off + 1] & 0xFF) == 0xBB && (src[off + 2] & 0xFF) == 0xBF) start += 3;
            this.at = start;
            count(len);
            decision = new Decision(Kind.TEXT, StandardCharsets.UTF_8, start - off);
        }

        @Override
        int fill(byte[] b, int off, int max) {
            if (at >= end) return -1;
            int n = Math.min(max, end - at);
            System.arraycopy(src, at, b, off, n);
            at += n;
            produced += n;
            return n;
        }
    }

    /** Pending UTF-8 output of a transcoding feed, for a window with less room than one character needs. */
    abstract static class Transcoding extends Feed {
        final byte[] pend = new byte[4];
        int pendAt;
        int pendLen;

        Transcoding(XmlScanner s, long maxBytes, long treeBytes, boolean tree) { super(s, maxBytes, treeBytes, tree); }

        /** Writes code point {@code c} at {@code o} when 4 bytes fit, else into {@link #pend}; the bytes written at o. */
        static int put(byte[] b, int o, int c) {
            if (c < 0x80) {
                b[o] = (byte) c;
                return 1;
            }
            if (c < 0x800) {
                b[o] = (byte) (0xC0 | c >> 6);
                b[o + 1] = (byte) (0x80 | c & 0x3F);
                return 2;
            }
            if (c < 0x10000) {
                b[o] = (byte) (0xE0 | c >> 12);
                b[o + 1] = (byte) (0x80 | c >> 6 & 0x3F);
                b[o + 2] = (byte) (0x80 | c & 0x3F);
                return 3;
            }
            b[o] = (byte) (0xF0 | c >> 18);
            b[o + 1] = (byte) (0x80 | c >> 12 & 0x3F);
            b[o + 2] = (byte) (0x80 | c >> 6 & 0x3F);
            b[o + 3] = (byte) (0x80 | c & 0x3F);
            return 4;
        }

        /** Writes code point {@code c} into {@code b} at {@code o} with {@code room} bytes left; the bytes written. */
        final int emit(byte[] b, int o, int room, int c) {
            if (room >= 4) return put(b, o, c);
            pendLen = put(pend, 0, c);
            pendAt = 0;
            return drain(b, o, room);
        }

        final int drain(byte[] b, int o, int room) {
            int n = Math.min(room, pendLen - pendAt);
            System.arraycopy(pend, pendAt, b, o, n);
            pendAt += n;
            return n;
        }

        final boolean pending() { return pendAt < pendLen; }
    }

    /** UTF-16 of either byte order, transcoded inline; an unpaired surrogate is an encoding error. */
    static final class Utf16 extends Transcoding {
        private final InputStream in;
        private final boolean be;
        private byte[] raw16;
        private int at;
        private int len;
        private boolean end;
        private int high = -1;

        Utf16(XmlScanner s, Head h, int skip, boolean be, long maxBytes, long treeBytes, boolean tree) {
            super(s, maxBytes, treeBytes, tree);
            in = h.in;
            this.be = be;
            // the head's bytes are read on in place when its buffer is already the larger: it is charged
            raw16 = h.buf.length >= 8192 ? h.buf : Arrays.copyOf(h.buf, 8192);
            at = skip;
            len = h.len;
            raw = h.len;
            end = h.end;
        }

        @Override
        int fill(byte[] b, int off, int max) throws IOException {
            int o = off;
            int lim = off + max;
            if (pending()) o += drain(b, o, max);
            while (o < lim && !pending()) {
                if (len - at < 2) {
                    if (end) {
                        if (len - at == 1) throw s.encoding(produced, "UTF-16 that ends inside a code unit");
                        if (high >= 0) throw s.encoding(produced, "an unpaired surrogate in UTF-16");
                        break;
                    }
                    System.arraycopy(raw16, at, raw16, 0, len - at);
                    len -= at;
                    at = 0;
                    int r = in.read(raw16, len, raw16.length - len);
                    if (r < 0) end = true; else { count(r); len += r; }
                    if (o > off) break;
                    continue;
                }
                int u = be ? (raw16[at] & 0xFF) << 8 | raw16[at + 1] & 0xFF : (raw16[at + 1] & 0xFF) << 8 | raw16[at] & 0xFF;
                at += 2;
                int c;
                if (high >= 0) {
                    if (u < 0xDC00 || u > 0xDFFF) throw s.encoding(produced, "an unpaired surrogate in UTF-16");
                    c = 0x10000 + ((high - 0xD800) << 10) + (u - 0xDC00);
                    high = -1;
                } else if (u >= 0xD800 && u <= 0xDBFF) {
                    high = u;
                    continue;
                } else if (u >= 0xDC00 && u <= 0xDFFF) {
                    throw s.encoding(produced, "an unpaired surrogate in UTF-16");
                } else {
                    c = u;
                }
                int n = emit(b, o, lim - o, c);
                o += n;
                produced += n;
            }
            int n = o - off;
            return n == 0 && end && len - at == 0 && !pending() ? -1 : n;
        }
    }

    /** Any other encoding through a JDK decoder that reports every error, its characters written as UTF-8. */
    static final class Decoding extends Transcoding {
        private final InputStream in;
        private final CharsetDecoder dec;
        private final ByteBuffer bytes;
        private final CharBuffer chars = CharBuffer.allocate(4096);
        private boolean end;
        private boolean flushed;
        private int high = -1;

        Decoding(XmlScanner s, Head h, int skip, Charset cs, long maxBytes, long treeBytes, boolean tree) {
            super(s, maxBytes, treeBytes, tree);
            in = h.in;
            dec = cs.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
            // the head's bytes are read on in place when its buffer is already the larger: it is charged
            byte[] arr = h.buf.length >= 8192 ? h.buf : Arrays.copyOf(h.buf, 8192);
            bytes = ByteBuffer.wrap(arr);
            bytes.position(skip).limit(h.len);
            raw = h.len;
            end = h.end;
            chars.flip();
        }

        @Override
        int fill(byte[] b, int off, int max) throws IOException {
            int o = off;
            int lim = off + max;
            if (pending()) o += drain(b, o, max);
            while (o < lim && !pending()) {
                if (!chars.hasRemaining()) {
                    if (flushed) break;
                    if (!decodeMore()) {
                        if (o > off) break;
                        continue;
                    }
                    continue;
                }
                char u = chars.get();
                int c;
                if (high >= 0) {
                    if (!Character.isLowSurrogate(u)) throw s.encoding(produced, "an unpaired surrogate");
                    c = Character.toCodePoint((char) high, u);
                    high = -1;
                } else if (Character.isHighSurrogate(u)) {
                    high = u;
                    continue;
                } else if (Character.isLowSurrogate(u)) {
                    throw s.encoding(produced, "an unpaired surrogate");
                } else {
                    c = u;
                }
                int n = emit(b, o, lim - o, c);
                o += n;
                produced += n;
            }
            int n = o - off;
            return n == 0 && flushed && !chars.hasRemaining() && !pending() ? -1 : n;
        }

        /** Decodes more characters; false when it read bytes but produced none yet. */
        private boolean decodeMore() throws IOException {
            chars.clear();
            if (!end && bytes.remaining() < 64) {
                bytes.compact();
                int r = in.read(bytes.array(), bytes.position(), bytes.capacity() - bytes.position());
                if (r < 0) end = true; else { count(r); bytes.position(bytes.position() + r); }
                bytes.flip();
            }
            CoderResult cr = dec.decode(bytes, chars, end);
            if (cr.isError()) throw s.encoding(produced, "bytes that are not valid in the declared encoding");
            if (end && !bytes.hasRemaining()) {
                cr = dec.flush(chars);
                if (cr.isError()) throw s.encoding(produced, "bytes that are not valid in the declared encoding");
                flushed = true;
                if (high >= 0 && chars.position() == 0) throw s.encoding(produced, "an unpaired surrogate");
            }
            chars.flip();
            return chars.hasRemaining() || flushed;
        }
    }
}
