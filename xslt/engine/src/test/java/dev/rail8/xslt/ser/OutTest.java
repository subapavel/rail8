package dev.rail8.xslt.ser;

import dev.rail8.xslt.regex.RegexLimits;
import dev.rail8.xslt.regex.Regexes;
import dev.rail8.xslt.run.Limit;
import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.InstantSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** Output to a stream in the parameters' encoding: every character the encoding has as itself, the others as references. */
class OutTest {

    private static Run run() {
        return new Run(InstantSource.fixed(Instant.EPOCH), 1_000_000_000L, 10_000_000_000L, 5000, 256L << 20, 60_000_000_000L,
                new Regexes(RegexLimits.defaults()));
    }

    private static byte[] write(String text, String encoding, long max) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Params p = Params.DEFAULTS.with("method", "text").with("encoding", encoding);
        Serializer.Written w = Serializer.write(StringValue.of(text).iterate(), p, out, max, run());
        assertThat(w.bytes()).isEqualTo(out.size());
        assertThat(w.mediaType()).isEqualTo("text/plain");
        return out.toByteArray();
    }

    /** A text longer than a chunk, with characters of one to four bytes in UTF-8 across every chunk boundary. */
    private static String mixed() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 20_000; i++) b.append(switch (i % 5) {
            case 0 -> "a";
            case 1 -> "é";
            case 2 -> "€";
            case 3 -> "😀";
            default -> "\n";
        });
        return b.toString();
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTF-8", "UTF-16", "UTF-16LE", "UTF-16BE", "UTF-32", "GB18030"})
    void aUnicodeEncodingWritesEveryCharacterInItsBytes(String encoding) {
        String text = mixed();
        assertThat(write(text, encoding, Long.MAX_VALUE)).isEqualTo(text.getBytes(Charset.forName(encoding)));
    }

    @Test
    void aCharacterTheEncodingLacksIsAnErrorInTheTextMethodAndAReferenceInXml() {
        assertThat(write("aé", "ISO-8859-1", 100)).isEqualTo("aé".getBytes(StandardCharsets.ISO_8859_1));
        XdmError e = catchThrowableOfType(XdmError.class, () -> write("a€", "ISO-8859-1", 100));
        assertThat(e.code().local()).isEqualTo("SERE0008");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Params p = Params.DEFAULTS.with("encoding", "windows-1252").with("omit-xml-declaration", true);
        Serializer.write(StringValue.of("€éā").iterate(), p, out, 100, run());
        assertThat(out.toByteArray()).isEqualTo("€é&#x101;".getBytes(Charset.forName("windows-1252")));
    }

    /** An encoding that shifts state: the output ends with its return to ASCII. */
    @Test
    void aStatefulEncodingEndsInItsInitialState() {
        String text = "a\u65E5\u672C";
        assertThat(write(text, "ISO-2022-JP", 100)).isEqualTo(text.getBytes(Charset.forName("ISO-2022-JP")));
    }

    @Test
    void theMaximumCountsTheEncodedBytes() {
        String text = "é".repeat(10_000);
        assertThat(write(text, "ISO-8859-1", 10_000)).hasSize(10_000);
        Limit l = catchThrowableOfType(Limit.class, () -> write(text, "UTF-16BE", 19_999));
        assertThat(l.code()).isEqualTo("LIMIT-OUTPUT");
        assertThat(write(text, "UTF-16BE", 20_000)).hasSize(20_000);
    }

    @Test
    void nothingIsWrittenForTheEmptySequenceButTheStreamIsFlushed() {
        boolean[] flushed = {false};
        ByteArrayOutputStream out = new ByteArrayOutputStream() {
            @Override public void flush() { flushed[0] = true; }
        };
        Serializer.write(Items.EMPTY.iterate(), Params.DEFAULTS, out, 10, run());
        assertThat(out.size()).isZero();
        assertThat(flushed[0]).isTrue();
    }
}
