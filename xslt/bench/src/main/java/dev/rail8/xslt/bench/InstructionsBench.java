package dev.rail8.xslt.bench;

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
import net.sf.saxon.s9api.Processor;
import net.sf.saxon.s9api.SaxonApiException;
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
import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.results.Result;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.OptionsBuilder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.xml.transform.stream.StreamSource;

/**
 * Sorting, grouping, keys and numbering against Saxon-HE, one thread, each from the input's bytes to the serialized
 * result: {@code engine} runs a stylesheet on the engine, {@code reference} the same stylesheet on Saxon. The input is an
 * invoice of 1 MB, about 14 000 lines. Both sides must give the same bytes before a row is measured. A row's ratio is the
 * reference's time over the engine's.
 *
 * <p>Usage: {@code java -cp benchmarks.jar dev.rail8.xslt.bench.InstructionsBench <out-dir>} runs every row with the
 * allocation profiler, writes {@code instructions.tsv} and {@code INSTRUCTIONS.md} into the directory, and exits with
 * status 1 when a row is slower than the reference: the reference is the floor.
 */
@Fork(value = 1, jvmArgsAppend = {"-Xms2g", "-Xmx2g", "-Xss16m"})
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public class InstructionsBench {

    /** A row: its work and the body of the template both sides run on the invoice's root element. */
    record Row(String id, String work, String body) { }

    static final List<Row> ROWS = List.of(
            new Row("N1", "xsl:sort of every line by two keys, a number descending and a string",
                    """
                    <xsl:for-each select="Lines/Line">
                      <xsl:sort select="Price" data-type="number" order="descending"/>
                      <xsl:sort select="Sku"/>
                      <xsl:value-of select="Sku"/>
                    </xsl:for-each>"""),
            new Row("N2", "xsl:for-each-group group-by of every line, the groups sorted, counted and summed",
                    """
                    <xsl:for-each-group select="Lines/Line" group-by="Price">
                      <xsl:sort select="current-grouping-key()" data-type="number" order="descending"/>
                      <G p="{current-grouping-key()}" n="{count(current-group())}" q="{sum(current-group()/Qty)}"/>
                    </xsl:for-each-group>"""),
            new Row("N3", "xsl:for-each-group group-starting-with, a group every five lines",
                    """
                    <xsl:for-each-group select="Lines/Line" group-starting-with="Line[Qty = 1]">
                      <G first="{Sku}" n="{count(current-group())}"/>
                    </xsl:for-each-group>"""),
            new Row("N4", "xsl:for-each-group group-adjacent, a group every five lines",
                    """
                    <xsl:for-each-group select="Lines/Line" group-adjacent="(position() - 1) idiv 5">
                      <G first="{Sku}" n="{count(current-group())}"/>
                    </xsl:for-each-group>"""),
            new Row("N5", "fn:key once for every line, over an index of every line by its price",
                    """
                    <xsl:for-each select="Lines/Line">
                      <xsl:value-of select="count(key('price', Price))"/>
                    </xsl:for-each>"""),
            new Row("N6", "xsl:number of every line, level single",
                    """
                    <xsl:for-each select="Lines/Line"><xsl:number/>,</xsl:for-each>"""),
            new Row("N7", "xsl:number of every line, level any, counting lines and their prices",
                    """
                    <xsl:for-each select="Lines/Line/Price"><xsl:number level="any" count="Line|Price"/>,</xsl:for-each>"""),
            new Row("N8", "xsl:number of every price, level multiple with a format",
                    """
                    <xsl:for-each select="Lines/Line/Price"><xsl:number level="multiple" count="*" format="1.a "/></xsl:for-each>"""));

    static String stylesheet(Row r) {
        return """
                <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
                  <xsl:output omit-xml-declaration="yes"/>
                  <xsl:key name="price" match="Line" use="Price"/>
                  <xsl:template match="/Invoice"><Out>%s</Out></xsl:template>
                </xsl:stylesheet>
                """.formatted(r.body);
    }

    static final int BYTES = 1_000_000;

    /** One row's stylesheet compiled by each side, and the input. */
    @State(Scope.Benchmark)
    public static class Data {
        @Param({"N1", "N2", "N3", "N4", "N5", "N6", "N7", "N8"})
        public String row;

        byte[] body;
        Program engine;
        Processor processor;
        XsltExecutable reference;

        @Setup(Level.Trial)
        public void setUp() throws SaxonApiException {
            Row r = ROWS.stream().filter(x -> x.id.equals(row)).findFirst().orElseThrow();
            body = Inputs.invoice(BYTES);
            String xsl = stylesheet(r);
            engine = new Engine(Host.sandboxed(), Limits.defaults()).compile(Source.stylesheet("bench.xsl",
                    Files.of(Map.of("bench.xsl", xsl.getBytes(StandardCharsets.UTF_8))), Files.none(), Options.defaults()));
            processor = new SaxonXml().processor();
            reference = processor.newXsltCompiler().compile(new StreamSource(new StringReader(xsl)));
            String e = runEngine(this).toString(StandardCharsets.UTF_8);
            String s = runReference(this).toString(StandardCharsets.UTF_8);
            if (!e.equals(s)) throw new IllegalStateException(row + ": the engine gives " + head(e) + ", Saxon " + head(s));
        }
    }

    private static String head(String s) { return s.length() > 200 ? s.substring(0, 200) + "…" : s; }

    static ByteArrayOutputStream runEngine(Data d) {
        byte[] b = d.body;
        ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 16);
        d.engine.run(Input.of(() -> new ByteArrayInputStream(b), b.length, b.length), Want.serialized(out, Long.MAX_VALUE),
                Bindings.none());
        return out;
    }

    static ByteArrayOutputStream runReference(Data d) throws SaxonApiException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 16);
        d.reference.load30().transform(new StreamSource(new ByteArrayInputStream(d.body)), d.processor.newSerializer(out));
        return out;
    }

    @Benchmark
    public int engine(Data d) { return runEngine(d).size(); }

    @Benchmark
    public int reference(Data d) throws SaxonApiException { return runReference(d).size(); }

    // ------------------------------------------------------------------ the report

    record Measured(double millis, double error, double bytes) { }

    public static void main(String[] args) throws RunnerException, IOException {
        Path out = Path.of(args.length > 0 ? args[0] : ".");
        Map<String, Measured> m = new HashMap<>();
        OptionsBuilder options = new OptionsBuilder();
        options.include(InstructionsBench.class.getName() + "\\.").addProfiler(GCProfiler.class);
        if (args.length > 1) options.param("row", args[1].split(","));
        for (RunResult r : new Runner(options.build()).run()) {
            String name = r.getParams().getBenchmark();
            name = name.substring(name.lastIndexOf('.') + 1) + "/" + r.getParams().getParam("row");
            Result<?> p = r.getPrimaryResult();
            Result<?> alloc = r.getSecondaryResults().get("gc.alloc.rate.norm");
            m.put(name, new Measured(p.getScore(), p.getScoreError(), alloc == null ? Double.NaN : alloc.getScore()));
        }
        StringBuilder tsv = new StringBuilder("row\twork\tengine_ms\tengine_error_ms\tengine_bytes_per_op"
                + "\treference_ms\treference_bytes_per_op\tratio\tverdict\n");
        StringBuilder md = new StringBuilder("""
                # Sorting, grouping, keys and numbering against Saxon

                Written by `dev.rail8.xslt.bench.InstructionsBench` from one run, one thread, JMH average time per operation,
                from an invoice of 1 MB in bytes to the serialized result, both sides running the same stylesheet. Ratio is
                the reference's time over the engine's. A row slower than the reference fails the run.

                - JDK: %s %s
                - Processors: %d

                | Row | Work | Engine | Bytes per op | Saxon %s | Its bytes per op | Ratio | Verdict |
                | --- | --- | --- | --- | --- | --- | --- | --- |
                """.formatted(System.getProperty("java.vm.name"), System.getProperty("java.vm.version"),
                Runtime.getRuntime().availableProcessors(), net.sf.saxon.Version.getProductVersion()));
        boolean below = false;
        for (Row row : ROWS) {
            Measured eng = m.get("engine/" + row.id);
            Measured ref = m.get("reference/" + row.id);
            if (eng == null || ref == null) continue;
            double ratio = ref.millis / eng.millis;
            String verdict = ratio < 1 ? "BELOW THE REFERENCE" : "met";
            below |= ratio < 1;
            tsv.append(String.join("\t", row.id, row.work, fmt(eng.millis), fmt(eng.error), fmt0(eng.bytes),
                    fmt(ref.millis), fmt0(ref.bytes), String.format(Locale.ROOT, "%.2f", ratio), verdict)).append('\n');
            md.append("| ").append(String.join(" | ", row.id, row.work,
                    String.format(Locale.ROOT, "%.2f ± %.2f ms", eng.millis, eng.error), fmt0(eng.bytes),
                    String.format(Locale.ROOT, "%.2f ms", ref.millis), fmt0(ref.bytes),
                    String.format(Locale.ROOT, "%.2f", ratio), verdict)).append(" |\n");
        }
        java.nio.file.Files.createDirectories(out);
        java.nio.file.Files.writeString(out.resolve("instructions.tsv"), tsv.toString(), StandardCharsets.UTF_8);
        java.nio.file.Files.writeString(out.resolve("INSTRUCTIONS.md"), md.toString(), StandardCharsets.UTF_8);
        System.out.print(md);
        if (below) {
            System.err.println("a row is slower than the reference");
            System.exit(1);
        }
    }

    static String fmt(double v) { return String.format(Locale.ROOT, "%.2f", v); }

    static String fmt0(double v) { return String.format(Locale.ROOT, "%.0f", v); }
}
