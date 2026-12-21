package dev.rail8.xslt;

import org.junit.jupiter.api.Test;

import javax.xml.namespace.QName;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** A run's result serialized to a stream, whole or one part per item, within its limits; and the stream's failures. */
class SerializeTest {

    /** A clock that moves only when told to. */
    private static final class FakeClock implements InstantSource {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration d) { now = now.plus(d); }

        @Override public Instant instant() { return now; }
    }

    private final FakeClock clock = new FakeClock();

    private Engine engine(Limits limits) {
        return new Engine(new Host(clock, ZoneOffset.UTC, Diagnostics.discard()), limits);
    }

    private Program compile(String text) {
        return engine(Limits.defaults()).compile(Source.xpath(text, Map.of(), Files.none(), Options.defaults()));
    }

    private static Input document(String xml) {
        byte[] b = xml.getBytes(StandardCharsets.UTF_8);
        return Input.of(() -> new ByteArrayInputStream(b), b.length, b.length);
    }

    private static void assertCode(XmlError e, String code) {
        assertThat(e).isNotNull();
        assertThat(e.code().getLocalPart()).isEqualTo(code);
    }

    @Test
    void theResultIsWrittenAsXmlWithoutADeclarationAndItsMediaTypeGiven() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Serialized s = compile("(/a/b, 'x', 1, 2)").run(document("<a><b c='1'>t&amp;</b></a>"), Want.serialized(out, 1000),
                Bindings.none());
        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo("<b c=\"1\">t&amp;</b>x 1 2");
        assertThat(s.bytes()).isEqualTo(out.size());
        assertThat(s.mediaType()).isEqualTo("application/xml");
    }

    @Test
    void anOutputOverItsMaximumIsLimitOutput() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        RunError e = catchThrowableOfType(RunError.class, () -> compile("string-join((1 to 100000)!'x')")
                .run(Input.absent(), Want.serialized(out, 99_999), Bindings.none()));
        assertCode(e, "LIMIT-OUTPUT");
        assertThat(e.kind()).isEqualTo(RunError.Kind.LIMIT);
        assertThat(e.code()).isEqualTo(new QName(XmlError.ENGINE_CODES, "LIMIT-OUTPUT"));
        assertThat(out.size()).isLessThanOrEqualTo(99_999);

        ByteArrayOutputStream exact = new ByteArrayOutputStream();
        Serialized s = compile("string-join((1 to 100000)!'x')").run(Input.absent(), Want.serialized(exact, 100_000), Bindings.none());
        assertThat(s.bytes()).as("an output of exactly the maximum").isEqualTo(100_000);
    }

    @Test
    void aSerializationErrorIsADynamicError() {
        RunError e = catchThrowableOfType(RunError.class, () -> compile("/a/@b").run(document("<a b='1'/>"),
                Want.serialized(new ByteArrayOutputStream(), 1000), Bindings.none()));
        assertCode(e, "SENR0001");
        assertThat(e.kind()).isEqualTo(RunError.Kind.DYNAMIC);
    }

    @Test
    void aWriteThatThrowsEndsTheRunWithTheStreamsException() {
        IOException broken = new IOException("store failed");
        OutputStream out = new OutputStream() {
            @Override public void write(int b) throws IOException { throw broken; }
            @Override public void write(byte[] b, int off, int len) throws IOException { throw broken; }
        };
        assertThatThrownBy(() -> compile("'x'").run(Input.absent(), Want.serialized(out, 1000), Bindings.none()))
                .isInstanceOf(UncheckedIOException.class).hasCause(broken);
    }

    @Test
    void aWriteThatStallsIsLimitIoAndTheTimeBlockedIsNotCountedAgainstTheDeadline() {
        OutputStream stalled = new OutputStream() {
            @Override public void write(int b) throws IOException { write(new byte[] {(byte) b}, 0, 1); }
            @Override public void write(byte[] b, int off, int len) throws IOException {
                throw new InterruptedIOException("no demand within the stall bound");
            }
        };
        RunError e = catchThrowableOfType(RunError.class, () -> compile("'x'").run(Input.absent(),
                Want.serialized(stalled, 1000), Bindings.none()));
        assertCode(e, "LIMIT-IO");

        // a write that blocks for longer than the deadline, but less than the stall bound, ends normally
        Limits limits = Limits.defaults().deadline(Duration.ofSeconds(1));
        OutputStream slow = new OutputStream() {
            @Override public void write(int b) { write(new byte[] {(byte) b}, 0, 1); }
            @Override public void write(byte[] b, int off, int len) { clock.advance(Duration.ofSeconds(5)); }
        };
        Program p = engine(limits).compile(Source.xpath("'x'", Map.of(), Files.none(), Options.defaults()));
        assertThat(p.run(Input.absent(), Want.serialized(slow, 1000), Bindings.none()).bytes()).isEqualTo(1);

        // one that blocks longer than the stall bound is LIMIT-IO even when it then returns
        OutputStream stuck = new OutputStream() {
            @Override public void write(int b) { write(new byte[] {(byte) b}, 0, 1); }
            @Override public void write(byte[] b, int off, int len) { clock.advance(Duration.ofSeconds(61)); }
        };
        assertCode(catchThrowableOfType(RunError.class, () -> compile("'x'").run(Input.absent(),
                Want.serialized(stuck, 1000), Bindings.none())), "LIMIT-IO");
    }

    @Test
    void outputHeldDeepInTheRunReachesASlowStreamInChunksEachWithinTheStallBound() {
        // 70 levels of templates, deeper than a stream is written at, make 200 000 characters at the bottom; the stream
        // takes 10 us a byte, so the whole of it at once would block 2 s, past the stall bound of 1 s
        String sheet = "<xsl:stylesheet version='3.0' xmlns:xsl='http://www.w3.org/1999/XSL/Transform'"
                + " xmlns:xs='http://www.w3.org/2001/XMLSchema' exclude-result-prefixes='xs'><xsl:output omit-xml-declaration='yes'/>"
                + "<xsl:template name='xsl:initial-template'><xsl:call-template name='t'><xsl:with-param name='n' select='70'/></xsl:call-template></xsl:template>"
                + "<xsl:template name='t'><xsl:param name='n' as='xs:integer'/><e><xsl:choose><xsl:when test='$n gt 1'>"
                + "<xsl:call-template name='t'><xsl:with-param name='n' select='$n - 1'/></xsl:call-template></xsl:when>"
                + "<xsl:otherwise><xsl:value-of select=\"string-join((1 to 200000) ! 'a')\"/></xsl:otherwise></xsl:choose></e>"
                + "</xsl:template></xsl:stylesheet>";
        Program p = engine(Limits.defaults().ioStall(Duration.ofSeconds(1))).compile(Source.stylesheet("file:///s.xsl",
                Files.of(Map.of("file:///s.xsl", sheet.getBytes(StandardCharsets.UTF_8))), Files.none(), Options.defaults()));
        long[] largest = new long[1];
        OutputStream slow = new OutputStream() {
            @Override public void write(int b) { write(new byte[] {(byte) b}, 0, 1); }
            @Override public void write(byte[] b, int off, int len) {
                clock.advance(Duration.ofNanos(10_000L * len));
                largest[0] = Math.max(largest[0], len);
            }
        };
        assertThat(p.run(Input.absent(), Want.serialized(slow, 1_000_000), Bindings.none()).bytes()).isEqualTo(70 * 7 + 200_000);
        assertThat(largest[0]).isLessThanOrEqualTo(8192);
    }

    @Test
    void outputHeldDeepInTheRunCostsItsBytesAndNoMore() {
        // 70 levels of templates, deeper than a stream is written at, make 650 000 bytes at the bottom, and the run builds
        // about 600 000 bytes besides; held, the output fits a limit of 1 400 000 bytes built, which a buffer doubled to
        // hold it, 1 MiB, would not
        String sheet = "<xsl:stylesheet version='3.0' xmlns:xsl='http://www.w3.org/1999/XSL/Transform'"
                + " xmlns:xs='http://www.w3.org/2001/XMLSchema' exclude-result-prefixes='xs'><xsl:output omit-xml-declaration='yes'/>"
                + "<xsl:template name='xsl:initial-template'><xsl:call-template name='t'><xsl:with-param name='n' select='70'/></xsl:call-template></xsl:template>"
                + "<xsl:template name='t'><xsl:param name='n' as='xs:integer'/><xsl:choose><xsl:when test='$n gt 1'>"
                + "<xsl:call-template name='t'><xsl:with-param name='n' select='$n - 1'/></xsl:call-template></xsl:when>"
                + "<xsl:otherwise><xsl:for-each select='1 to 50000'><r>abcdef</r></xsl:for-each></xsl:otherwise></xsl:choose>"
                + "</xsl:template></xsl:stylesheet>";
        Program p = engine(Limits.defaults().builtBytes(1_400_000)).compile(Source.stylesheet("file:///s.xsl",
                Files.of(Map.of("file:///s.xsl", sheet.getBytes(StandardCharsets.UTF_8))), Files.none(), Options.defaults()));
        long[] written = new long[1];
        OutputStream counted = new OutputStream() {
            @Override public void write(int b) { written[0]++; }
            @Override public void write(byte[] b, int off, int len) { written[0] += len; }
        };
        assertThat(p.run(Input.absent(), Want.serialized(counted, 1_000_000), Bindings.none()).bytes()).isEqualTo(650_000);
        assertThat(written[0]).isEqualTo(650_000);
    }

    @Test
    void aWriteOfAnInterruptedRunIsCancelled() {
        OutputStream out = new OutputStream() {
            @Override public void write(int b) throws IOException { write(new byte[] {(byte) b}, 0, 1); }
            @Override public void write(byte[] b, int off, int len) throws IOException {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted");
            }
        };
        try {
            RunError e = catchThrowableOfType(RunError.class, () -> compile("'x'").run(Input.absent(),
                    Want.serialized(out, 1000), Bindings.none()));
            assertCode(e, "CANCELLED");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aFlushOfAnInterruptedRunIsCancelled() {
        for (boolean stalled : new boolean[] {true, false}) {
            OutputStream out = new OutputStream() {
                @Override public void write(int b) { }
                @Override public void write(byte[] b, int off, int len) { }
                @Override public void flush() throws IOException {
                    Thread.currentThread().interrupt();
                    throw stalled ? new InterruptedIOException("interrupted") : new IOException("closed");
                }
            };
            try {
                RunError e = catchThrowableOfType(RunError.class, () -> compile("'x'").run(Input.absent(),
                        Want.serialized(out, 1000), Bindings.none()));
                assertCode(e, "CANCELLED");
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    void eachNodeIsAPartOfItsOwn() {
        List<ByteArrayOutputStream> parts = new ArrayList<>();
        int n = compile("//b").run(document("<a xmlns:p='urn:p'><b>1</b><b p:x='2'/></a>"), Want.parts(i -> {
            assertThat(i).isEqualTo(parts.size());
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            parts.add(o);
            return o;
        }, 1000, 10), Bindings.none());
        assertThat(n).isEqualTo(2);
        assertThat(parts).extracting(o -> o.toString(StandardCharsets.UTF_8))
                .containsExactly("<b xmlns:p=\"urn:p\">1</b>", "<b xmlns:p=\"urn:p\" p:x=\"2\"/>");
    }

    @Test
    void partsAreNodesWithinTheirLimits() {
        RunError notNode = catchThrowableOfType(RunError.class, () -> compile("(/a, 1)").run(document("<a/>"),
                Want.parts(i -> new ByteArrayOutputStream(), 1000, 10), Bindings.none()));
        assertCode(notNode, "XPTY0004");
        assertThat(notNode.kind()).isEqualTo(RunError.Kind.TYPE);

        RunError many = catchThrowableOfType(RunError.class, () -> compile("//b").run(document("<a><b/><b/><b/></a>"),
                Want.parts(i -> new ByteArrayOutputStream(), 1000, 2), Bindings.none()));
        assertCode(many, "LIMIT-PARTS");
        assertThat(compile("//b").run(document("<a><b/><b/></a>"), Want.parts(i -> new ByteArrayOutputStream(), 1000, 2),
                Bindings.none())).as("exactly the most parts").isEqualTo(2);

        RunError large = catchThrowableOfType(RunError.class, () -> compile("//b").run(document("<a><b/><b>long</b></a>"),
                Want.parts(i -> new ByteArrayOutputStream(), 4, 10), Bindings.none()));
        assertCode(large, "LIMIT-OUTPUT");
    }

    @Test
    void theWantsCheckTheirArguments() {
        assertThatThrownBy(() -> Want.serialized(new ByteArrayOutputStream(), -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Want.parts(i -> null, -1, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Want.parts(i -> null, 1, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(Want.serialized(new ByteArrayOutputStream(), 0).kind()).isEqualTo(Want.Kind.SERIALIZED);
        assertThat(Want.parts(i -> null, 0, 0).kind()).isEqualTo(Want.Kind.PARTS);
    }

    @Test
    void aStringTooLongForTheBuiltLimitIsLimitBuilt() {
        Limits limits = Limits.defaults().builtBytes(1 << 20);
        Program p = engine(limits).compile(Source.xpath("serialize(string-join((1 to 300000)!'abcd'))", Map.of(), Files.none(),
                Options.defaults()));
        RunError e = catchThrowableOfType(RunError.class, () -> p.run(Input.absent(), Want.strings(1), Bindings.none()));
        assertCode(e, "LIMIT-BUILT");
    }

    @Test
    void textHeldBetweenElementsCountsAgainstTheBuiltLimit() {
        Limits limits = Limits.defaults().builtBytes(1 << 20);
        Program p = engine(limits).compile(Source.xpath("(1 to 300000) ! 'abcd'", Map.of(), Files.none(), Options.defaults()));
        RunError e = catchThrowableOfType(RunError.class, () -> p.run(Input.absent(),
                Want.serialized(OutputStream.nullOutputStream(), Long.MAX_VALUE), Bindings.none()));
        assertCode(e, "LIMIT-BUILT");
    }
}
