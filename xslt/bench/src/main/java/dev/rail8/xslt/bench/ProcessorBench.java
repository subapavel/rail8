package dev.rail8.xslt.bench;

import dev.rail8.api.Stage;
import dev.rail8.steps.xslt.SaxonXml;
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
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.BenchmarkParams;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;
import javax.xml.transform.stream.StreamSource;

/**
 * The scenarios whose inputs are beyond the step's body limit, or that measure the compiler: each runs on the step's own
 * Saxon processor, from the input's bytes to the output's bytes, the work the step does for a body of that size.
 */
@Fork(value = 2, jvmArgsAppend = {"-Xms4g", "-Xmx4g"})
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public class ProcessorBench {

    /** The file each fork appends its peak heap to, when the runner names one. */
    static final String PEAKS = "rail8.bench.peaks";

    /** Applies {@code executable} to {@code input}'s bytes, writing the result to nowhere. */
    static void run(Processor processor, XsltExecutable executable, byte[] input) throws SaxonApiException {
        Xslt30Transformer t = executable.load30();
        t.transform(new StreamSource(new ByteArrayInputStream(input)), t.newSerializer(OutputStream.nullOutputStream()));
    }

    static XsltExecutable compile(Processor processor, String stylesheet) throws SaxonApiException {
        return processor.newXsltCompiler().compile(new StreamSource(new StringReader(stylesheet)));
    }

    /** S3's input and stylesheets: an identity-modify and a grouping stylesheet over an invoice of the given size. */
    static final class LargeInput {
        final Processor processor = new SaxonXml().processor();
        final XsltExecutable identityModify;
        final XsltExecutable groupSort;
        final byte[] body;

        LargeInput(long bodyBytes) throws SaxonApiException {
            identityModify = compile(processor, Inputs.IDENTITY_MODIFY);
            groupSort = compile(processor, Inputs.GROUP_SORT);
            body = Inputs.invoice(bodyBytes);
        }

        void peak(String benchmark) {
            ProcessorBench.peak(benchmark, body.length);
        }
    }

    /**
     * Appends the sum of the heap pools' peaks of this fork, an upper bound of its peak heap, and the input's size to the
     * runner's file.
     */
    static void peak(String benchmark, long inputBytes) {
        String file = System.getProperty(PEAKS);
        if (file == null) return;
        long peak = 0;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) peak += pool.getPeakUsage().getUsed();
        }
        try {
            Files.writeString(Path.of(file), benchmark + "\t" + inputBytes + "\t" + peak + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** S3 at 20 MB. */
    @State(Scope.Benchmark)
    public static class Large {
        LargeInput in;

        @Setup(Level.Trial)
        public void prepare() throws SaxonApiException {
            in = new LargeInput(20_000_000);
        }

        @TearDown(Level.Trial)
        public void peak(BenchmarkParams params) {
            in.peak(params.getBenchmark());
        }
    }

    @Benchmark
    public void s3IdentityModify(Large l) throws SaxonApiException {
        run(l.in.processor, l.in.identityModify, l.in.body);
    }

    @Benchmark
    public void s3GroupSort(Large l) throws SaxonApiException {
        run(l.in.processor, l.in.groupSort, l.in.body);
    }

    /** S5 and S6's inputs: rows and JSON. */
    @State(Scope.Benchmark)
    public static class Functions {
        Processor processor;
        XsltExecutable functions;
        XsltExecutable parseJson;
        XsltExecutable xmlToJson;
        byte[] rows;
        byte[] jsonInXml;
        byte[] jsonXml;

        @Setup(Level.Trial)
        public void prepare() throws SaxonApiException {
            processor = new SaxonXml().processor();
            functions = compile(processor, Inputs.FUNCTIONS);
            parseJson = compile(processor, Inputs.PARSE_JSON);
            xmlToJson = compile(processor, Inputs.XML_TO_JSON);
            rows = Inputs.rows(10_000);
            jsonInXml = Inputs.jsonInXml(1_000_000);
            jsonXml = Inputs.jsonXml(1_000_000);
        }
    }

    /** S5: analyze-string and format-dateTime over 10 000 rows. */
    @Benchmark
    public void s5AnalyzeStringFormatDateTime(Functions f) throws SaxonApiException {
        run(f.processor, f.functions, f.rows);
    }

    /** S6a: parse-json of 1 MB of JSON. */
    @Benchmark
    public void s6ParseJson(Functions f) throws SaxonApiException {
        run(f.processor, f.parseJson, f.jsonInXml);
    }

    /** S6b: xml-to-json of 1 MB in the XPath JSON vocabulary. */
    @Benchmark
    public void s6XmlToJson(Functions f) throws SaxonApiException {
        run(f.processor, f.xmlToJson, f.jsonXml);
    }

    /** S7: deploying fifty modules of about 40 KB each, 2 MB in all, the principal including the other 49, as a flow does. */
    @Benchmark
    public Stage s7CompileFiftyModules(Today t) {
        return t.deployed.step(t.xml.steps().getFirst(), "m0.xsl");
    }

    /** S7: deploying today's invoice stylesheet as a flow does: a fresh step factory compiling it from the package. */
    @Benchmark
    public Stage s7CompileTodaysStylesheet(Today t) {
        return t.deployed.step(t.xml.steps().getFirst(), "invoice.xsl");
    }

    /** A package for the step to compile from: today's invoice stylesheet and the fifty modules. */
    @State(Scope.Benchmark)
    public static class Today {
        final SaxonXml xml = new SaxonXml();
        final Deployed deployed = new Deployed();

        @Setup(Level.Trial)
        public void write() {
            deployed.write("invoice.xsl", Inputs.INVOICE_TO_PARTNER);
            for (int i = 0; i < 50; i++) deployed.write("m" + i + ".xsl", Inputs.module(i, 50, 40_000));
        }
    }

    /** S3 at 200 MB: one transformation is one operation, timed alone, after one warm-up run. */
    @State(Scope.Benchmark)
    public static class Huge {
        LargeInput in;

        @Setup(Level.Trial)
        public void prepare() throws SaxonApiException {
            in = new LargeInput(200_000_000);
        }

        @TearDown(Level.Trial)
        public void peak(BenchmarkParams params) {
            in.peak(params.getBenchmark());
        }
    }

    @Benchmark
    @BenchmarkMode(Mode.SingleShotTime)
    @Fork(value = 1, jvmArgsAppend = {"-Xms8g", "-Xmx8g"})
    @Warmup(iterations = 1)
    @Measurement(iterations = 3)
    public void s3IdentityModify200MB(Huge h) throws SaxonApiException {
        run(h.in.processor, h.in.identityModify, h.in.body);
    }

    @Benchmark
    @BenchmarkMode(Mode.SingleShotTime)
    @Fork(value = 1, jvmArgsAppend = {"-Xms8g", "-Xmx8g"})
    @Warmup(iterations = 1)
    @Measurement(iterations = 3)
    public void s3GroupSort200MB(Huge h) throws SaxonApiException {
        run(h.in.processor, h.in.groupSort, h.in.body);
    }
}
