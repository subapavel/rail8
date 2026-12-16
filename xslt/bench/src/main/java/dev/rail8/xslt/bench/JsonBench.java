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
import net.sf.saxon.s9api.XPathCompiler;
import net.sf.saxon.s9api.XPathExecutable;
import net.sf.saxon.s9api.XPathSelector;
import net.sf.saxon.s9api.XdmNode;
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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.xml.transform.stream.StreamSource;

/**
 * The functions on JSON against Saxon-HE's, one thread, each from the input's bytes to the result: {@code engine} runs an
 * XPath expression on the engine with the input as its context document, {@code reference} the same expression on Saxon's
 * XPath with the same bytes built into Saxon's tree. The inputs are 1 MB of order lines, as JSON and in the XPath JSON
 * vocabulary. A row's ratio is the reference's time over the engine's.
 *
 * <p>Usage: {@code java -cp benchmarks.jar dev.rail8.xslt.bench.JsonBench <out-dir>} runs every row with the allocation
 * profiler, writes {@code json.tsv} and {@code JSON.md} into the directory, and exits with status 1 when a row is slower
 * than the reference: the reference is the floor.
 */
@Fork(value = 1, jvmArgsAppend = {"-Xms2g", "-Xmx2g"})
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public class JsonBench {

    /** A row: its work, its input and the expression both sides evaluate. */
    record Row(String id, String work, String input, String expression) { }

    static final List<Row> ROWS = List.of(
            new Row("J1", "parse-json of 1 MB of JSON, read twice: the number of lines and the first line", "json",
                    "let $n := array:size(parse-json(/Json)?lines), $first := parse-json(/Json)?lines?1"
                            + " return string-join(($n, $first?sku, $first?qty, $first?price), ' ')"),
            new Row("J2", "xml-to-json of 1 MB in the XPath JSON vocabulary", "xml", "xml-to-json(/)"),
            new Row("J3", "json-to-xml of 1 MB of JSON, its elements counted", "json", "count(json-to-xml(/Json)//*)"));

    static final Map<String, String> NAMESPACES = Map.of("array", "http://www.w3.org/2005/xpath-functions/array",
            "map", "http://www.w3.org/2005/xpath-functions/map");

    /** One row's input and its expression on both sides. */
    @State(Scope.Benchmark)
    public static class Data {
        @Param({"J1", "J2", "J3"})
        public String row;

        byte[] body;
        Program engine;
        Processor processor;
        XPathExecutable reference;

        @Setup(Level.Trial)
        public void setUp() throws SaxonApiException {
            Row r = ROWS.stream().filter(x -> x.id.equals(row)).findFirst().orElseThrow();
            body = r.input.equals("json") ? Inputs.jsonInXml(1_000_000) : Inputs.jsonXml(1_000_000);
            engine = new Engine(Host.sandboxed(), Limits.defaults())
                    .compile(Source.xpath(r.expression, NAMESPACES, Files.none(), Options.defaults()));
            processor = new SaxonXml().processor();
            XPathCompiler c = processor.newXPathCompiler();
            NAMESPACES.forEach(c::declareNamespace);
            reference = c.compile(r.expression);
            String e = runEngine(this);
            String s = runReference(this);
            if (!e.equals(s)) throw new IllegalStateException(row + ": the engine gives " + head(e) + ", Saxon " + head(s));
        }
    }

    private static String head(String s) { return s.length() > 200 ? s.substring(0, 200) + "…" : s; }

    static String runEngine(Data d) {
        byte[] b = d.body;
        return d.engine.run(Input.of(() -> new ByteArrayInputStream(b), b.length, b.length), Want.strings(1), Bindings.none())
                .getFirst();
    }

    static String runReference(Data d) throws SaxonApiException {
        XdmNode doc = d.processor.newDocumentBuilder().build(new StreamSource(new ByteArrayInputStream(d.body)));
        XPathSelector s = d.reference.load();
        s.setContextItem(doc);
        return s.evaluateSingle().getStringValue();
    }

    @Benchmark
    public String engine(Data d) { return runEngine(d); }

    @Benchmark
    public String reference(Data d) throws SaxonApiException { return runReference(d); }

    // ------------------------------------------------------------------ the report

    record Measured(double millis, double error, double bytes) { }

    public static void main(String[] args) throws RunnerException, IOException {
        Path out = Path.of(args.length > 0 ? args[0] : ".");
        Map<String, Measured> m = new HashMap<>();
        for (RunResult r : new Runner(new OptionsBuilder()
                .include(JsonBench.class.getName() + "\\.")
                .addProfiler(GCProfiler.class)
                .build()).run()) {
            String name = r.getParams().getBenchmark();
            name = name.substring(name.lastIndexOf('.') + 1) + "/" + r.getParams().getParam("row");
            Result<?> p = r.getPrimaryResult();
            Result<?> alloc = r.getSecondaryResults().get("gc.alloc.rate.norm");
            m.put(name, new Measured(p.getScore(), p.getScoreError(), alloc == null ? Double.NaN : alloc.getScore()));
        }
        StringBuilder tsv = new StringBuilder("row\twork\tengine_ms\tengine_error_ms\tengine_mb_per_s\tengine_bytes_per_op"
                + "\treference_ms\treference_mb_per_s\treference_bytes_per_op\tratio\tverdict\n");
        StringBuilder md = new StringBuilder("""
                # The functions on JSON against Saxon

                Written by `dev.rail8.xslt.bench.JsonBench` from one run, one thread, JMH average time per operation, from
                the input's bytes to the result, both sides evaluating the same XPath expression. MB/s is the input's size
                over the time. Ratio is the reference's time over the engine's. A row slower than the reference fails the run.

                - JDK: %s %s
                - Processors: %d

                | Row | Work | Engine | MB/s | Bytes per op | Saxon %s | MB/s | Its bytes per op | Ratio | Verdict |
                | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
                """.formatted(System.getProperty("java.vm.name"), System.getProperty("java.vm.version"),
                Runtime.getRuntime().availableProcessors(), net.sf.saxon.Version.getProductVersion()));
        boolean below = false;
        for (Row row : ROWS) {
            Measured eng = m.get("engine/" + row.id);
            Measured ref = m.get("reference/" + row.id);
            if (eng == null || ref == null) continue;
            double size = (row.input.equals("json") ? Inputs.jsonInXml(1_000_000) : Inputs.jsonXml(1_000_000)).length / 1e6;
            double ratio = ref.millis / eng.millis;
            String verdict = ratio < 1 ? "BELOW THE REFERENCE" : "met";
            below |= ratio < 1;
            tsv.append(String.join("\t", row.id, row.work, fmt(eng.millis), fmt(eng.error), fmt(size / eng.millis * 1000),
                    fmt0(eng.bytes), fmt(ref.millis), fmt(size / ref.millis * 1000), fmt0(ref.bytes),
                    String.format(Locale.ROOT, "%.2f", ratio), verdict)).append('\n');
            md.append("| ").append(String.join(" | ", row.id, row.work,
                    String.format(Locale.ROOT, "%.2f ± %.2f ms", eng.millis, eng.error), fmt0(size / eng.millis * 1000),
                    fmt0(eng.bytes), String.format(Locale.ROOT, "%.2f ms", ref.millis), fmt0(size / ref.millis * 1000),
                    fmt0(ref.bytes), String.format(Locale.ROOT, "%.2f", ratio), verdict)).append(" |\n");
        }
        java.nio.file.Files.createDirectories(out);
        java.nio.file.Files.writeString(out.resolve("json.tsv"), tsv.toString(), StandardCharsets.UTF_8);
        java.nio.file.Files.writeString(out.resolve("JSON.md"), md.toString(), StandardCharsets.UTF_8);
        System.out.print(md);
        if (below) {
            System.err.println("a row is slower than the reference");
            System.exit(1);
        }
    }

    static String fmt(double v) { return String.format(Locale.ROOT, "%.2f", v); }

    static String fmt0(double v) { return String.format(Locale.ROOT, "%.0f", v); }
}
