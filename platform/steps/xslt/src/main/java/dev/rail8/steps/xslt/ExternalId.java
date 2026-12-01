package dev.rail8.steps.xslt;

import org.xml.sax.InputSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.io.PushbackReader;
import java.io.Reader;
import java.util.Arrays;

/**
 * Sets aside the external ID of a document's DOCTYPE ({@code SYSTEM "…"} or {@code PUBLIC "…" "…"}) before the JDK
 * parser reads it, by overwriting it with spaces, so the parser takes the document as one that names no external DTD.
 * Then a reference to an entity the document does not declare itself is a well-formedness error in attribute values as
 * in text, while the predefined entities, character references and the entities of the internal subset work as before.
 *
 * <p>It reads the start of the input — at most {@value #READ_LIMIT} bytes, or characters for a character stream — and
 * tokenises the prolog: a byte order mark, the XML declaration and other processing instructions, comments and
 * whitespace, then the DOCTYPE keyword and name; only the external ID right after the name is overwritten. A byte stream
 * is read as UTF-8 or another encoding that keeps ASCII's bytes, or as UTF-16 when it starts with a byte order mark or
 * with {@code <?} in UTF-16. Any input it does not recognise — another encoding, a prolog longer than the limit, an
 * input given only by its system id — is handed over unchanged: the reader then fails the parse if the parser reports
 * an external ID.
 */
final class ExternalId {

    /** The most bytes, or characters, read before the external ID must have ended. */
    static final int READ_LIMIT = 64 * 1024;

    private static final int FIRST_READ = 512;

    private ExternalId() { }

    /** {@code input} with the external ID of its DOCTYPE overwritten by spaces; unchanged when there is none. */
    static InputSource setAside(InputSource input) throws IOException {
        Reader chars = input.getCharacterStream();
        if (chars != null) {
            char[] head = new char[FIRST_READ];
            int read = 0;
            while (true) {
                int n = chars.read(head, read, head.length - read);
                boolean end = n < 0;
                if (!end) read += n;
                if (!end && read < head.length) continue;
                char[] h = head;
                int[] found = new Units(i -> h[i], 0, 1, true, read, end).find();
                if (found != MORE) {
                    if (found != null) Arrays.fill(head, found[0], found[1], ' ');
                    break;
                }
                if (end || head.length == READ_LIMIT) break;
                head = Arrays.copyOf(head, Math.min(READ_LIMIT, head.length * 4));
            }
            PushbackReader reader = new PushbackReader(chars, Math.max(1, read));
            reader.unread(head, 0, read);
            return copy(input, null, reader);
        }
        InputStream bytes = input.getByteStream();
        if (bytes != null) {
            byte[] head = new byte[FIRST_READ];
            int read = 0;
            while (true) {
                read += bytes.readNBytes(head, read, head.length - read);
                boolean end = read < head.length;
                Units units = Units.of(head, read, end);
                int[] found = units == null ? null : units.find();
                if (found != MORE) {
                    if (found != null) units.blank(head, found);
                    break;
                }
                if (end || head.length == READ_LIMIT) break;
                head = Arrays.copyOf(head, Math.min(READ_LIMIT, head.length * 4));
            }
            PushbackInputStream in = new PushbackInputStream(bytes, Math.max(1, read));
            in.unread(head, 0, read);
            return copy(input, in, null);
        }
        return input;
    }

    private static InputSource copy(InputSource input, InputStream bytes, Reader chars) {
        InputSource copy = new InputSource();
        copy.setPublicId(input.getPublicId());
        copy.setSystemId(input.getSystemId());
        copy.setEncoding(input.getEncoding());
        copy.setByteStream(bytes);
        copy.setCharacterStream(chars);
        return copy;
    }

    /** What {@link Units#find()} answers when the external ID may go on past what was read. */
    private static final int[] MORE = new int[0];

    /** The units of the head read so far: a byte, a UTF-16 unit or a character each, from {@code start}. */
    private record Units(Unit unit, int start, int width, boolean bigEndian, int read, boolean end) {

        interface Unit { int at(int index); }

        /** The units of a byte stream's head, or {@code null} when its encoding is not one this class reads. */
        static Units of(byte[] b, int read, boolean end) {
            int b0 = read > 0 ? b[0] & 0xFF : -1, b1 = read > 1 ? b[1] & 0xFF : -1;
            int b2 = read > 2 ? b[2] & 0xFF : -1, b3 = read > 3 ? b[3] & 0xFF : -1;
            Unit single = i -> b[i] & 0xFF;
            Unit bigEndian = i -> (b[i] & 0xFF) << 8 | b[i + 1] & 0xFF;
            Unit littleEndian = i -> (b[i + 1] & 0xFF) << 8 | b[i] & 0xFF;
            if (b0 == 0xEF && b1 == 0xBB && b2 == 0xBF) return new Units(single, 3, 1, true, read, end);
            if (b0 == 0xFE && b1 == 0xFF) return new Units(bigEndian, 2, 2, true, read, end);
            if (b0 == 0xFF && b1 == 0xFE && !(b2 == 0 && b3 == 0)) return new Units(littleEndian, 2, 2, false, read, end);
            if (b0 == 0 && b1 == '<' && b2 == 0 && b3 == '?') return new Units(bigEndian, 0, 2, true, read, end);
            if (b0 == '<' && b1 == 0 && b2 == '?' && b3 == 0) return new Units(littleEndian, 0, 2, false, read, end);
            if (b0 == '<' || b0 == ' ' || b0 == '\t' || b0 == '\r' || b0 == '\n') return new Units(single, 0, 1, true, read, end);
            return null;
        }

        /** The units {@code found} overwritten by spaces in {@code b}, in this head's encoding. */
        void blank(byte[] b, int[] found) {
            for (int i = found[0]; i < found[1]; i++) {
                int at = start + i * width;
                if (width == 1) {
                    b[at] = ' ';
                } else {
                    b[at] = bigEndian ? 0 : (byte) ' ';
                    b[at + 1] = bigEndian ? (byte) ' ' : 0;
                }
            }
        }

        /** The unit at {@code i}, {@code -1} past the end of the input; throws {@link More} past what was read. */
        int at(int i) {
            int index = start + i * width;
            if (index + width > read) {
                if (end) return -1;
                throw More.MORE;
            }
            return unit.at(index);
        }

        boolean startsWith(int i, String text) {
            for (int k = 0; k < text.length(); k++) if (at(i + k) != text.charAt(k)) return false;
            return true;
        }

        boolean space(int i) { int c = at(i); return c == ' ' || c == '\t' || c == '\r' || c == '\n'; }

        int spaces(int i) { while (space(i)) i++; return i; }

        /** The index just past the first {@code text} from {@code i}, or {@code -1} when the input ends first. */
        int past(int i, String text) {
            while (at(i) != -1) {
                if (startsWith(i, text)) return i + text.length();
                i++;
            }
            return -1;
        }

        /**
         * The index just past the quoted literal at {@code i}, or {@code -1} when there is none; a public literal holds
         * only the characters XML allows in a public id.
         */
        int literal(int i, boolean pub) {
            int quote = at(i);
            if (quote != '"' && quote != '\'') return -1;
            for (int k = i + 1; ; k++) {
                int c = at(k);
                if (c == -1) return -1;
                if (c == quote) return k + 1;
                if (pub && !pubid(c)) return -1;
            }
        }

        static boolean pubid(int c) {
            return c == ' ' || c == '\r' || c == '\n' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                    || "-'()+,./:=?;!*#@$_%".indexOf(c) >= 0;
        }

        /**
         * The units {start, end} of the DOCTYPE's external ID; {@code null} when there is none, or the prolog or the ID
         * is not well-formed or not one this class reads, so the parser reads the input as it is; {@link #MORE} when it
         * may go on past what was read.
         */
        int[] find() {
            try {
                int i = 0;
                while (true) {
                    i = spaces(i);
                    if (startsWith(i, "<?")) i = past(i + 2, "?>");
                    else if (startsWith(i, "<!--")) i = past(i + 4, "-->");
                    else break;
                    if (i < 0) return null;
                }
                if (!startsWith(i, "<!DOCTYPE") || !space(i + 9)) return null;
                i = spaces(i + 9);
                while (at(i) != -1 && !space(i) && at(i) != '[' && at(i) != '>') i++;
                i = spaces(i);
                int from = i;
                if (startsWith(i, "SYSTEM") && space(i + 6)) {
                    i = literal(spaces(i + 6), false);
                } else if (startsWith(i, "PUBLIC") && space(i + 6)) {
                    i = literal(spaces(i + 6), true);
                    if (i >= 0) i = space(i) ? literal(spaces(i), false) : -1;
                } else {
                    return null;
                }
                return i < 0 ? null : new int[] {from, i};
            } catch (More more) {
                return MORE;
            }
        }
    }

    /** Thrown when the head read so far ends before the prolog could be read. */
    private static final class More extends RuntimeException {
        static final More MORE = new More();

        private More() { super(null, null, false, false); }
    }
}
