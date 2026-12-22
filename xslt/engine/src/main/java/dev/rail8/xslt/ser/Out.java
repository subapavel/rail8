package dev.rail8.xslt.ser;

import dev.rail8.xslt.run.Limit;
import dev.rail8.xslt.run.Run;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Where serialized output goes: a stream, or a string. The writers hand it UTF-8 bytes that hold only characters the
 * encoding can represent ({@link #canEncode}); a stream in another encoding gets them transcoded in chunks. A stream is
 * written in chunks of at most {@link #CHUNK} bytes of UTF-8, which may be more bytes in another encoding, never past its
 * limit of bytes; the time each write blocks is taken off the run's deadline, and one that blocks longer than the run's
 * I/O limit ends the run.
 */
final class Out {

    /** The bytes held before a stream is written. */
    static final int CHUNK = 8192;

    private final Run run;
    private final OutputStream stream;
    private final long max;
    private final Charset charset;
    private final boolean utf8;
    private final boolean unicode;
    private final boolean ascii;
    private final CharsetEncoder test;
    private byte[] known;
    private CharsetDecoder decoder;
    private CharsetEncoder encoder;
    private ByteBuffer encoded;
    private CharBuffer chars;

    private byte[] buf;
    private int pos;
    private long written;
    private byte[][] held;
    private int[] heldLength;
    private int heldCount;

    private Out(Run run, OutputStream stream, long max, Charset charset) {
        this.run = run;
        this.stream = stream;
        this.max = max;
        this.charset = charset;
        this.utf8 = charset.equals(StandardCharsets.UTF_8);
        String n = charset.name();
        this.unicode = utf8 || n.startsWith("UTF-") || n.equals("GB18030");
        this.test = unicode ? null : charset.newEncoder();
        this.ascii = unicode && !n.startsWith("UTF-16") && !n.startsWith("UTF-32") || !unicode && test.canEncode("\u0000\u007F");
        this.buf = new byte[stream == null ? 256 : CHUNK];
    }

    /** Output to {@code stream} in {@code charset}, at most {@code max} bytes of it. */
    static Out stream(Run run, OutputStream stream, long max, Charset charset) {
        return new Out(run, stream, max, charset);
    }

    /** Output kept as a string; {@code charset} says which characters are written as themselves. */
    static Out string(Run run, Charset charset) { return new Out(run, null, Long.MAX_VALUE, charset); }

    Charset charset() { return charset; }

    /** Whether every character can be written as itself. */
    boolean unicode() { return unicode; }

    /** Whether the encoding writes code point {@code c}. */
    boolean canEncode(int c) {
        if (unicode || c < 0x80 && ascii) return true;
        if (c >= 0x10000) return test.canEncode(new String(Character.toChars(c)));
        if (c >= 0xD800 && c < 0xE000) return false;
        byte[] k = known;
        if (k == null) known = k = new byte[0x10000];
        int v = k[c];
        if (v == 0) {
            v = test.canEncode((char) c) ? 1 : 2;
            k[c] = (byte) v;
        }
        return v == 1;
    }

    /** Whether the encoding writes every character of {@code s}; the first that it does not, or −1. */
    int unencodable(String s) {
        if (unicode) return -1;
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            if (!canEncode(c)) return c;
            i += Character.charCount(c);
        }
        return -1;
    }

    // ----- writing

    void ascii(int b) {
        if (pos == buf.length) room(1);
        buf[pos++] = (byte) b;
    }

    void ascii(byte[] b) { bytes(b, 0, b.length); }

    /** UTF-8 bytes, whole characters. */
    void bytes(byte[] b, int off, int len) {
        if (buf.length - pos < len) {
            room(len);
            if (len > buf.length - pos) {
                // larger than a chunk: written through in whole characters
                int end = off + len;
                while (off < end) {
                    int n = Math.min(end - off, buf.length - pos);
                    while (n < end - off && n > 0 && (b[off + n] & 0xC0) == 0x80) n--;
                    System.arraycopy(b, off, buf, pos, n);
                    pos += n;
                    off += n;
                    if (off < end) room(end - off);
                }
                return;
            }
        }
        System.arraycopy(b, off, buf, pos, len);
        pos += len;
    }

    void string(String s) {
        int n = s.length();
        if (buf.length - pos >= n * 3) {
            for (int i = 0; i < n; i++) {
                char c = s.charAt(i);
                if (c < 0x80) {
                    buf[pos++] = (byte) c;
                } else {
                    int cp = Character.codePointAt(s, i);
                    if (cp > 0xFFFF) i++;
                    put(cp);
                }
            }
            return;
        }
        for (int i = 0; i < n; ) {
            int cp = s.codePointAt(i);
            codePoint(cp);
            i += Character.charCount(cp);
        }
    }

    void codePoint(int c) {
        if (buf.length - pos < 4) room(4);
        put(c);
    }

    private void put(int c) {
        byte[] b = buf;
        int p = pos;
        if (c < 0x80) {
            b[p++] = (byte) c;
        } else if (c < 0x800) {
            b[p++] = (byte) (0xC0 | c >> 6);
            b[p++] = (byte) (0x80 | c & 0x3F);
        } else if (c < 0x10000) {
            b[p++] = (byte) (0xE0 | c >> 12);
            b[p++] = (byte) (0x80 | c >> 6 & 0x3F);
            b[p++] = (byte) (0x80 | c & 0x3F);
        } else {
            b[p++] = (byte) (0xF0 | c >> 18);
            b[p++] = (byte) (0x80 | c >> 12 & 0x3F);
            b[p++] = (byte) (0x80 | c >> 6 & 0x3F);
            b[p++] = (byte) (0x80 | c & 0x3F);
        }
        pos = p;
    }

    private static final byte[] SPACES = "                                                                ".getBytes(StandardCharsets.US_ASCII);

    void spaces(int n) {
        while (n > 0) {
            int k = Math.min(n, SPACES.length);
            bytes(SPACES, 0, k);
            n -= k;
        }
    }

    /** A character reference {@code &#xh;}, its hex digits lower case. */
    void hexRef(int c) {
        if (buf.length - pos < 12) room(12);
        byte[] b = buf;
        int p = pos;
        b[p++] = '&';
        b[p++] = '#';
        b[p++] = 'x';
        int shift = (31 - Integer.numberOfLeadingZeros(c | 1)) & ~3;
        for (; shift >= 0; shift -= 4) b[p++] = (byte) "0123456789abcdef".charAt(c >> shift & 0xF);
        b[p++] = ';';
        pos = p;
    }

    /**
     * Makes room for {@code n} more bytes: a stream's chunk is written, a string's buffer grows. While the run is more than
     * {@link #HELD_FRAMES} frames or {@link #HELD_NESTING} nested instructions deep, a stream's chunk is held instead and a
     * new one begun; what is held is written at the first room made nearer the top, or at the end.
     */
    private void room(int n) {
        if (stream == null) {
            long want = (long) pos + n;
            if (want > Integer.MAX_VALUE - 16) throw new Limit("LIMIT-BUILT", "the serialized output is too long");
            int size = (int) Math.min(Integer.MAX_VALUE - 16, Math.max(want, buf.length * 2L));
            run.chargeBuilt(size - buf.length);
            buf = Arrays.copyOf(buf, size);
        } else if (run.frames() > HELD_FRAMES || run.nesting() > HELD_NESTING) {
            hold();
        } else {
            flush();
        }
    }

    /** Keeps the chunk begun, charged as built bytes, and begins a new one. */
    private void hold() {
        if (pos == 0) return;
        run.chargeBuilt(CHUNK);
        if (held == null) {
            held = new byte[16][];
            heldLength = new int[16];
        } else if (heldCount == held.length) {
            held = Arrays.copyOf(held, heldCount * 2);
            heldLength = Arrays.copyOf(heldLength, heldCount * 2);
        }
        held[heldCount] = buf;
        heldLength[heldCount++] = pos;
        buf = new byte[CHUNK];
        pos = 0;
    }

    /** The frames a run may be deep in and still write to its stream. */
    static final int HELD_FRAMES = 64;

    /** The instructions and literal result elements a run may be nested in, over all its templates, and still write to its stream. */
    static final int HELD_NESTING = 1024;

    /** Writes the chunks held and the one begun to the stream, one at a time. */
    void flush() {
        if (stream != null) writeHeld(false);
    }

    /** Writes the chunks held and the one begun, the last ending the encoding when {@code end}. */
    private void writeHeld(boolean end) {
        for (int i = 0; i < heldCount; i++) {
            emit(held[i], heldLength[i], false);
            held[i] = null;
        }
        heldCount = 0;
        if (pos > 0 || end && !utf8) emit(buf, pos, end);
        pos = 0;
    }

    /** Writes {@code len} bytes of {@code b}, whole characters, transcoded when the stream is not in UTF-8. */
    private void emit(byte[] b, int len, boolean end) {
        if (utf8) write(b, 0, len);
        else transcode(b, len, end);
    }

    private void transcode(byte[] b, int len, boolean end) {
        if (decoder == null) {
            decoder = StandardCharsets.UTF_8.newDecoder();
            encoder = charset.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            chars = CharBuffer.allocate(CHUNK);
            encoded = ByteBuffer.allocate(CHUNK * 4 + 16);
        }
        ByteBuffer in = ByteBuffer.wrap(b, 0, len);
        while (true) {
            CoderResult r = decoder.decode(in, chars, end);
            chars.flip();
            CoderResult e = encoder.encode(chars, encoded, false);
            chars.compact();
            if (e.isError()) throw new IllegalStateException("a character the encoding cannot write reached the output");
            drain();
            if (r.isError()) throw new IllegalStateException("the output is not UTF-8");
            if (r.isUnderflow()) break;
        }
        if (end) {
            chars.flip();
            encoder.encode(chars, encoded, true);
            encoder.flush(encoded);
            drain();
        }
    }

    private void drain() {
        if (encoded.position() == 0) return;
        write(encoded.array(), 0, encoded.position());
        encoded.clear();
    }

    private void write(byte[] b, int off, int len) {
        if (written + len > max) throw new Limit("LIMIT-OUTPUT", "the output is larger than " + max + " bytes");
        written += len;
        long t0 = run.now();
        try {
            stream.write(b, off, len);
        } catch (IOException e) {
            throw failed(e);
        }
        run.blocked(run.now() - t0);
    }

    /** What a write or flush that threw ends the run with: CANCELLED when interrupted, LIMIT-IO when it stalled. */
    private static RuntimeException failed(IOException e) {
        if (Thread.currentThread().isInterrupted()) return new Limit("CANCELLED", "the run was cancelled");
        if (e instanceof InterruptedIOException) return new Limit("LIMIT-IO", "a write of the output blocked longer than its limit");
        return new OutputFailed(e);
    }

    /** Ends the output: what is held is written, and the stream flushed; the bytes written. */
    long finish() {
        if (stream == null) return pos;
        writeHeld(true);
        long t0 = run.now();
        try {
            stream.flush();
        } catch (IOException e) {
            throw failed(e);
        }
        run.blocked(run.now() - t0);
        return written;
    }

    /** The output kept as a string. */
    String text() {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(buf, 0, pos)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalStateException("the output is not UTF-8", e);
        }
    }

    /** The bytes held so far, for a string. */
    int size() { return pos; }

    /** The held bytes from {@code from}, as a string; for a writer that looks back at what it wrote. */
    String since(int from) { return new String(buf, from, pos - from, StandardCharsets.UTF_8); }

    /** Drops the held bytes from {@code from}. */
    void truncate(int from) { pos = from; }
}
