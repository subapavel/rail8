package dev.rail8.xslt.bench;

import dev.rail8.api.Envelope;
import dev.rail8.steps.xslt.SaxonXml;
import dev.rail8.xslt.Bindings;
import dev.rail8.xslt.Engine;
import dev.rail8.xslt.Files;
import dev.rail8.xslt.Host;
import dev.rail8.xslt.Input;
import dev.rail8.xslt.Limits;
import dev.rail8.xslt.Options;
import dev.rail8.xslt.Program;
import dev.rail8.xslt.Source;
import dev.rail8.xslt.Want;
import io.vertx.core.buffer.Buffer;
import net.sf.saxon.s9api.Processor;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.Xslt30Transformer;
import net.sf.saxon.s9api.XsltExecutable;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import javax.xml.transform.stream.StreamSource;

/**
 * The rows on which the engine's memory is held to Saxon-HE's: one operation of one side ({@code engine} or {@code saxon}) on
 * one row, timed, with the bytes it allocates from JMH's GC profiler. {@link Memory} runs it and measures each side's peak
 * heap by running {@link #main} in JVMs of decreasing heap.
 *
 * <ul>
 *   <li>{@code invoice-*} and {@code identity-*}: the invoice-to-partner stylesheet and the identity-modify stylesheet over
 *       an invoice of 2 kB, 100 kB or 10 MB, from the input's bytes to an output that counts its bytes and keeps none.
 *       Saxon runs on the processor of today's {@code xslt} step, the engine on an engine of default limits.
 *   <li>{@code five-conditions-*} and {@code one-condition-*}: the five routing conditions a flow evaluates before its
 *       step, or the last of them alone, as {@link EngineConditions} runs them, on a message written to the blob store as
 *       ingress writes it.
 *   <li>{@code compile}: the invoice-to-partner stylesheet compiled, as {@link EngineStylesheet} compiles it.
 *   <li>{@code deep-identity-10m}: the identity-modify stylesheet over the 10 MB invoice, applied from the bottom of a
 *       recursion of 70 named templates.
 *   <li>{@code deep-records-10m}: a recursion of 4 900 named templates, each writing a record of about 2 kB before it
 *       calls the next, about 10 MB in all, from a one-element input.
 * </ul>
 */
@Fork(value = 1, jvmArgsAppend = {"-Xms2g", "-Xmx2g", "-Xss16m"})
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class MemoryBench {

    /** Every row, in the order of the report. */
    static final List<String> ROWS = List.of("invoice-2k", "invoice-100k", "invoice-10m", "identity-100k", "identity-10m",
            "five-conditions-2k", "five-conditions-100k", "one-condition-2k", "one-condition-100k", "compile",
            "deep-identity-10m", "deep-records-10m");

    /** The two sides, the engine first. */
    static final List<String> SIDES = List.of("engine", "saxon");

    /** One row on one side, prepared: its operation. */
    @State(Scope.Thread)
    public static class Row {
        @Param({"invoice-2k", "invoice-100k", "invoice-10m", "identity-100k", "identity-10m", "five-conditions-2k",
                "five-conditions-100k", "one-condition-2k", "one-condition-100k", "compile", "deep-identity-10m",
                "deep-records-10m"})
        public String row;

        @Param({"engine", "saxon"})
        public String side;

        Callable<Object> op;

        @Setup(Level.Trial)
        public void prepare() throws SaxonApiException {
            op = op(row, side);
        }
    }

    @Benchmark
    public Object op(Row r) throws Exception {
        return r.op.call();
    }

    /** The input's size of {@code row}: the number after its last dash, in kB or MB. */
    static long bodyBytes(String row) {
        String size = row.substring(row.lastIndexOf('-') + 1);
        long n = Long.parseLong(size.substring(0, size.length() - 1));
        return size.endsWith("m") ? n * 1_000_000 : n * 1_000;
    }

    /** The operation of {@code row} on {@code side}, compiled and with its input made. */
    static Callable<Object> op(String row, String side) throws SaxonApiException {
        boolean engine = switch (side) {
            case "engine" -> true;
            case "saxon" -> false;
            default -> throw new IllegalArgumentException("no side " + side);
        };
        if (row.equals("compile")) return engine ? engineCompile() : saxonCompile();
        if (row.equals("deep-identity-10m")) {
            byte[] in = Inputs.invoice(bodyBytes(row));
            return engine ? engineTransform(DEEP_IDENTITY, in) : saxonTransform(DEEP_IDENTITY, in);
        }
        if (row.equals("deep-records-10m")) {
            byte[] in = "<r/>".getBytes(StandardCharsets.UTF_8);
            return engine ? engineTransform(DEEP_RECORDS, in) : saxonTransform(DEEP_RECORDS, in);
        }
        if (row.startsWith("invoice-") || row.startsWith("identity-")) {
            String stylesheet = row.startsWith("invoice-") ? Inputs.INVOICE_TO_PARTNER : Inputs.IDENTITY_MODIFY;
            byte[] in = Inputs.invoice(bodyBytes(row));
            return engine ? engineTransform(stylesheet, in) : saxonTransform(stylesheet, in);
        }
        if (row.startsWith("five-conditions-") || row.startsWith("one-condition-")) {
            String[] conditions = row.startsWith("five-") ? Inputs.CONDITIONS
                    : new String[] {Inputs.CONDITIONS[Inputs.CONDITIONS.length - 1]};
            Buffer body = Buffer.buffer(Inputs.invoice(bodyBytes(row)));
            return engine ? engineConditions(conditions, body) : saxonConditions(conditions, body);
        }
        throw new IllegalArgumentException("no row " + row);
    }

    /** The identity-modify stylesheet, applied from the bottom of a recursion of 70 named templates. */
    static final String DEEP_IDENTITY = """
            <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
              <xsl:mode on-no-match="shallow-copy"/>
              <xsl:template match="/">
                <xsl:call-template name="down"><xsl:with-param name="n" select="70"/></xsl:call-template>
              </xsl:template>
              <xsl:template name="down">
                <xsl:param name="n"/>
                <xsl:choose>
                  <xsl:when test="$n gt 0">
                    <xsl:call-template name="down"><xsl:with-param name="n" select="$n - 1"/></xsl:call-template>
                  </xsl:when>
                  <xsl:otherwise><xsl:apply-templates select="node()"/></xsl:otherwise>
                </xsl:choose>
              </xsl:template>
              <xsl:template match="Line/Price"><Price currency="EUR"><xsl:value-of select="."/></Price></xsl:template>
            </xsl:stylesheet>
            """;

    /** A recursion of 4 900 named templates, each writing a record of about 2 kB before it calls the next. */
    static final String DEEP_RECORDS = """
            <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
              <xsl:variable name="text" select="string-join((1 to 200) ! 'ten chars ', '')"/>
              <xsl:template match="/">
                <records><xsl:call-template name="record"><xsl:with-param name="n" select="4900"/></xsl:call-template></records>
              </xsl:template>
              <xsl:template name="record">
                <xsl:param name="n"/>
                <record n="{$n}"><xsl:value-of select="$text"/></record>
                <xsl:if test="$n gt 1">
                  <xsl:call-template name="record"><xsl:with-param name="n" select="$n - 1"/></xsl:call-template>
                </xsl:if>
              </xsl:template>
            </xsl:stylesheet>
            """;

    private static Program engineProgram(String stylesheet) {
        Files files = Files.of(Map.of("s.xsl", stylesheet.getBytes(StandardCharsets.UTF_8)));
        return new Engine(Host.sandboxed(), Limits.defaults())
                .compile(Source.stylesheet("s.xsl", files, Files.none(), Options.defaults()));
    }

    private static Callable<Object> engineTransform(String stylesheet, byte[] in) {
        Program p = engineProgram(stylesheet);
        return () -> {
            Counted out = new Counted();
            p.run(Input.of(() -> new ByteArrayInputStream(in), in.length, in.length), Want.serialized(out, Long.MAX_VALUE),
                    Bindings.none());
            return out.bytes;
        };
    }

    private static Callable<Object> saxonTransform(String stylesheet, byte[] in) throws SaxonApiException {
        Processor processor = new SaxonXml().processor();
        XsltExecutable x = processor.newXsltCompiler().compile(new StreamSource(new StringReader(stylesheet)));
        return () -> {
            Counted out = new Counted();
            Xslt30Transformer t = x.load30();
            t.transform(new StreamSource(new ByteArrayInputStream(in)), t.newSerializer(out));
            return out.bytes;
        };
    }

    /**
     * The output of a transformation on either side: it counts the bytes written and keeps none of them, so that neither
     * side's peak heap or allocation includes a buffer of the bench's own that grows with the output.
     */
    private static final class Counted extends OutputStream {
        long bytes;

        @Override
        public void write(int b) {
            bytes++;
        }

        @Override
        public void write(byte[] b, int off, int len) {
            bytes += len;
        }
    }

    /** The conditions in order until one holds, on a fresh message of {@code body}; the last one holds. */
    private static Callable<Object> engineConditions(String[] conditions, Buffer body) {
        Deployed deployed = new Deployed(1);
        Engine e = new Engine(Host.sandboxed(), Limits.defaults());
        List<Program> programs = Arrays.stream(conditions)
                .map(c -> e.compile(Source.xpath(c, Map.of(), Files.none(), Options.defaults()))).toList();
        return () -> {
            byte[] bytes = deployed.message(body).body().whole().getBytes();
            Input in = Input.of(() -> new ByteArrayInputStream(bytes), bytes.length, bytes.length);
            for (Program p : programs) {
                if (p.run(in, Want.truth(), Bindings.none())) return true;
            }
            throw new IllegalStateException("no condition held");
        };
    }

    private static Callable<Object> saxonConditions(String[] conditions, Buffer body) {
        Deployed deployed = new Deployed(1);
        SaxonXml xml = new SaxonXml();
        List<Predicate<Envelope>> predicates = Arrays.stream(conditions).map(c -> deployed.condition(xml, c)).toList();
        return () -> {
            Envelope m = deployed.message(body);
            for (Predicate<Envelope> c : predicates) {
                if (c.test(m)) return true;
            }
            throw new IllegalStateException("no condition held");
        };
    }

    private static Callable<Object> engineCompile() {
        Engine engine = new Engine(Host.sandboxed(), Limits.defaults());
        Files files = Files.of(Map.of("invoice.xsl", Inputs.INVOICE_TO_PARTNER.getBytes(StandardCharsets.UTF_8)));
        return () -> engine.compile(Source.stylesheet("invoice.xsl", files, Files.none(), Options.defaults()));
    }

    private static Callable<Object> saxonCompile() {
        Deployed deployed = new Deployed(1);
        SaxonXml xml = new SaxonXml();
        deployed.write("invoice.xsl", Inputs.INVOICE_TO_PARTNER);
        return () -> deployed.step(xml.steps().getFirst(), "invoice.xsl");
    }

    /**
     * Runs one row on one side for the peak-heap search of {@link Memory}: {@code <row> <side>} prepares the operation and
     * runs it {@link Memory#PEAK_OPS} times at least and for {@link Memory#PEAK_MILLIS} at least, then exits with status 0.
     * A heap too small for it ends the JVM through {@code -XX:+ExitOnOutOfMemoryError}.
     */
    public static void main(String[] args) throws Exception {
        Callable<Object> op = op(args[0], args[1]);
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Memory.PEAK_MILLIS);
        for (int n = 0; n < Memory.PEAK_OPS || System.nanoTime() < end; n++) {
            if (op.call() == null) throw new IllegalStateException("no result");
        }
    }
}
