package dev.rail8.xslt.bench;

import dev.rail8.steps.xslt.SaxonXml;
import dev.rail8.xslt.regex.RegexLimits;
import dev.rail8.xslt.regex.Regexes;
import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.ser.Params;
import dev.rail8.xslt.ser.Serializer;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.ArrayItem;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.DecimalValue;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.MapItem;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xml.ByteSource;
import dev.rail8.xslt.xml.InputLimits;
import dev.rail8.xslt.xml.Meter;
import dev.rail8.xslt.xml.ParseEnv;
import dev.rail8.xslt.xml.Shape;
import dev.rail8.xslt.xml.Xml;
import dev.rail8.xslt.xml.XmlRuntime;
import net.sf.saxon.s9api.Processor;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.XdmArray;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmMap;
import net.sf.saxon.s9api.XdmNode;
import net.sf.saxon.s9api.XdmValue;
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
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.xml.transform.stream.StreamSource;

/**
 * The serializer against Saxon-HE's on the same values, one thread, written to a stream that only counts its bytes.
 * Each row serializes one value with one set of parameters: {@code engine} runs the engine's serializer on its tree or
 * its maps, {@code reference} Saxon's serializer on Saxon's tree or maps built from the same input. A row's ratio is
 * the reference's time over the engine's.
 *
 * <p>Usage: {@code java -cp benchmarks.jar dev.rail8.xslt.bench.SerializeBench <out-dir>} runs every row with the
 * allocation profiler, writes {@code serialize.tsv} and {@code SERIALIZE.md} into the directory, and exits with status 1
 * when a row is slower than the reference: the reference is the floor.
 */
@Fork(value = 1, jvmArgsAppend = {"-Xms2g", "-Xmx2g"})
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class SerializeBench {

    /** A row: its work, its input and its parameters by name. */
    record Row(String id, String work, String input, Map<String, String> params) { }

    static final List<Row> ROWS = List.of(
            new Row("W1", "xml, 100 KB invoice", "invoice100k", Map.of()),
            new Row("W2", "xml indented, 100 KB invoice", "invoice100k", Map.of("indent", "yes")),
            new Row("W3", "xml, 100 KB invoice with prefixes, attributes and characters beyond ASCII", "prefixed100k", Map.of()),
            new Row("W4", "xml in US-ASCII, the same invoice: every character beyond ASCII a reference", "prefixed100k",
                    Map.of("encoding", "US-ASCII")),
            new Row("W5", "html 5, 100 KB invoice", "invoice100k", Map.of("method", "html", "html-version", "5")),
            new Row("W6", "xhtml indented, 100 KB invoice", "invoice100k", Map.of("method", "xhtml", "indent", "yes")),
            new Row("W7", "text, 100 KB invoice", "invoice100k", Map.of("method", "text")),
            new Row("W8", "xml, 2 KB invoice", "invoice2k", Map.of()),
            new Row("W9", "xml, 20 MB invoice", "invoice20m", Map.of()),
            new Row("W10", "json, an array of 2 000 maps of five entries", "maps", Map.of("method", "json")),
            new Row("W11", "json indented, the same maps", "maps", Map.of("method", "json", "indent", "yes")),
            new Row("W12", "adaptive, the same maps", "maps", Map.of("method", "adaptive")));

    /** A stream that counts its bytes and keeps none. */
    static final class Counting extends OutputStream {
        long bytes;

        @Override public void write(int b) { bytes++; }

        @Override public void write(byte[] b, int off, int len) { bytes += len; }
    }

    /** One row's value on both sides, and its parameters on both sides. */
    @State(Scope.Benchmark)
    public static class Data {
        @Param({"W1", "W2", "W3", "W4", "W5", "W6", "W7", "W8", "W9", "W10", "W11", "W12"})
        public String row;

        Sequence engineValue;
        Params params;
        Processor processor;
        XdmValue saxonValue;
        Map<String, String> saxonParams;

        @Setup(Level.Trial)
        public void setUp() throws SaxonApiException {
            Row r = ROWS.stream().filter(x -> x.id.equals(row)).findFirst().orElseThrow();
            processor = new SaxonXml().processor();
            if (r.input.equals("maps")) {
                engineValue = engineMaps();
                saxonValue = saxonMaps();
            } else {
                byte[] body = switch (r.input) {
                    case "invoice100k" -> Inputs.invoice(100_000);
                    case "prefixed100k" -> Inputs.prefixedInvoice(100_000);
                    case "invoice2k" -> Inputs.invoice(2_000);
                    case "invoice20m" -> Inputs.invoice(20_000_000);
                    default -> throw new IllegalArgumentException(r.input);
                };
                Meter free = new Meter() {
                    @Override public void charge(long bytes) { }

                    @Override public void release(long bytes) { }
                };
                Tree t = Xml.parse(new ByteSource(() -> new ByteArrayInputStream(body), body.length, "urn:bench"), Shape.DOCUMENT,
                        new ParseEnv(XmlRuntime.create(), InputLimits.defaults(1L << 30, 1L << 30), free, () -> { }));
                engineValue = NodeItem.of(t, 0);
                saxonValue = processor.newDocumentBuilder().build(new StreamSource(new ByteArrayInputStream(body)));
            }
            Params.Builder b = new Params.Builder(Params.DEFAULTS);
            saxonParams = new HashMap<>(r.params);
            for (var e : r.params.entrySet()) {
                b.set(e.getKey(), switch (e.getKey()) {
                    case "indent" -> e.getValue().equals("yes");
                    default -> e.getValue();
                });
            }
            String method = r.params.getOrDefault("method", "xml");
            if (method.equals("xml") || method.equals("xhtml")) {
                b.set("omit-xml-declaration", false);
                saxonParams.put("omit-xml-declaration", "no");
            }
            params = b.build();
            saxonParams.putIfAbsent("method", method);
            saxonParams.putIfAbsent("indent", "no");
            if (!saxonParams.containsKey("html-version") && method.equals("html")) saxonParams.put("html-version", "5");
        }
    }

    static final int MAPS = 2_000;

    static Sequence engineMaps() {
        List<Sequence> members = new ArrayList<>(MAPS);
        for (int i = 0; i < MAPS; i++) {
            members.add(MapItem.EMPTY
                    .put(StringValue.of("id"), IntegerValue.of(i))
                    .put(StringValue.of("name"), StringValue.of("customer \"" + i + "\" of Zürich"))
                    .put(StringValue.of("amount"), DecimalValue.of(new BigDecimal(i + ".25")))
                    .put(StringValue.of("paid"), BooleanValue.of(i % 2 == 0))
                    .put(StringValue.of("lines"), ArrayItem.of(List.of(IntegerValue.of(i), IntegerValue.of(i + 1),
                            StringValue.of("a/b")))));
        }
        return ArrayItem.of(members);
    }

    static XdmValue saxonMaps() {
        List<XdmValue> members = new ArrayList<>(MAPS);
        for (int i = 0; i < MAPS; i++) {
            members.add(new XdmMap()
                    .put(new XdmAtomicValue("id"), new XdmAtomicValue(i))
                    .put(new XdmAtomicValue("name"), new XdmAtomicValue("customer \"" + i + "\" of Zürich"))
                    .put(new XdmAtomicValue("amount"), new XdmAtomicValue(new BigDecimal(i + ".25")))
                    .put(new XdmAtomicValue("paid"), new XdmAtomicValue(i % 2 == 0))
                    .put(new XdmAtomicValue("lines"), new XdmArray(new XdmValue[] {new XdmAtomicValue(i),
                            new XdmAtomicValue(i + 1), new XdmAtomicValue("a/b")})));
        }
        return new XdmArray(members);
    }

    static Run run() {
        return new Run(InstantSource.system(), Long.MAX_VALUE, Long.MAX_VALUE, 5000, 1L << 30, Long.MAX_VALUE,
                new Regexes(RegexLimits.defaults()));
    }

    @Benchmark
    public long engine(Data d) {
        Counting out = new Counting();
        Serializer.write(d.engineValue.iterate(), d.params, out, Long.MAX_VALUE, run());
        return out.bytes;
    }

    @Benchmark
    public long reference(Data d) throws SaxonApiException {
        Counting out = new Counting();
        net.sf.saxon.s9api.Serializer s = d.processor.newSerializer(out);
        for (var e : d.saxonParams.entrySet()) s.setOutputProperty(net.sf.saxon.s9api.Serializer.getProperty(
                new net.sf.saxon.s9api.QName(e.getKey())), e.getValue());
        if (d.saxonValue instanceof XdmNode n) s.serializeNode(n);
        else s.serializeXdmValue(d.saxonValue);
        return out.bytes;
    }

    // ------------------------------------------------------------------ the report

    record Measured(double micros, double error, double bytes) { }

    public static void main(String[] args) throws RunnerException, IOException {
        Path out = Path.of(args.length > 0 ? args[0] : ".");
        Map<String, Measured> m = new HashMap<>();
        for (RunResult r : new Runner(new OptionsBuilder()
                .include(SerializeBench.class.getName() + "\\.")
                .addProfiler(GCProfiler.class)
                .build()).run()) {
            String name = r.getParams().getBenchmark();
            name = name.substring(name.lastIndexOf('.') + 1) + "/" + r.getParams().getParam("row");
            Result<?> p = r.getPrimaryResult();
            Result<?> alloc = r.getSecondaryResults().get("gc.alloc.rate.norm");
            m.put(name, new Measured(p.getScore(), p.getScoreError(), alloc == null ? Double.NaN : alloc.getScore()));
        }
        StringBuilder tsv = new StringBuilder("row\twork\tengine_us\tengine_error_us\tengine_bytes_per_op\treference_us"
                + "\treference_bytes_per_op\tratio\tverdict\n");
        StringBuilder md = new StringBuilder("""
                # The serializer against Saxon

                Written by `dev.rail8.xslt.bench.SerializeBench` from one run, one thread, JMH average time per operation,
                to a stream that only counts. Ratio is the reference's time over the engine's. A row slower than the
                reference fails the run.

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
            double ratio = ref.micros / eng.micros;
            String verdict = ratio < 1 ? "BELOW THE REFERENCE" : "met";
            below |= ratio < 1;
            tsv.append(String.join("\t", row.id, row.work, fmt(eng.micros), fmt(eng.error), fmt(eng.bytes), fmt(ref.micros),
                    fmt(ref.bytes), String.format(Locale.ROOT, "%.2f", ratio), verdict)).append('\n');
            md.append("| ").append(String.join(" | ", row.id, row.work,
                    String.format(Locale.ROOT, "%.1f ± %.1f µs", eng.micros, eng.error), String.format(Locale.ROOT, "%.0f", eng.bytes),
                    String.format(Locale.ROOT, "%.1f µs", ref.micros), String.format(Locale.ROOT, "%.0f", ref.bytes),
                    String.format(Locale.ROOT, "%.2f", ratio), verdict)).append(" |\n");
        }
        Files.createDirectories(out);
        Files.writeString(out.resolve("serialize.tsv"), tsv.toString(), StandardCharsets.UTF_8);
        Files.writeString(out.resolve("SERIALIZE.md"), md.toString(), StandardCharsets.UTF_8);
        System.out.print(md);
        if (below) {
            System.err.println("a row is slower than the reference");
            System.exit(1);
        }
    }

    static String fmt(double v) { return String.format(Locale.ROOT, "%.1f", v); }
}
