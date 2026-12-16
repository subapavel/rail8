package dev.rail8.xslt;

import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.run.Values;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.StringValue;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import net.sf.saxon.s9api.Processor;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.XPathCompiler;
import net.sf.saxon.s9api.XPathSelector;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmItem;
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

/**
 * Dates, times and durations against Saxon-HE, one thread: each row is one XPath expression over 1 000 values bound to a
 * variable, compiled once by each processor and evaluated once per operation. {@code engine} runs the engine's program,
 * {@code reference} Saxon's XPath selector; both get the variable without a declared type, and the setup checks that
 * both give the same answer. The values are random but fixed: dateTimes from 1970 to 2069 in five timezones or none,
 * and the same instants written as HTTP dates in the three forms of RFC 9110. A row's ratio is the reference's time
 * over the engine's.
 *
 * <p>Usage: {@code java -cp benchmarks.jar dev.rail8.xslt.DatesBench <out-dir>} runs every row with the allocation
 * profiler, writes {@code dates.tsv} and {@code DATES.md} into the directory, and exits with status 1 when a row is
 * slower than the reference: the reference is the floor.
 */
@Fork(value = 1, jvmArgsAppend = {"-Xms2g", "-Xmx2g", "-Xss16m"})
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class DatesBench {

    /** A row: its work, and its expression over {@code $s}, the strings, {@code $h}, the HTTP dates, or {@code $d}, the dateTimes. */
    record Row(String id, String work, String expression) { }

    static final List<Row> ROWS = List.of(
            new Row("D1", "parse-ietf-date of HTTP dates", "max($h ! parse-ietf-date(.))"),
            new Row("D2", "xs:dateTime from a string", "max($s ! xs:dateTime(.))"),
            new Row("D3", "xs:dateTime to a string", "sum($d ! string-length(string(.)))"),
            new Row("D4", "xs:dateTime plus a xs:dayTimeDuration", "max($d ! (. + xs:dayTimeDuration('P1DT12H15M30.5S')))"),
            new Row("D5", "xs:dateTime plus a xs:yearMonthDuration, at the end of a month", "max($d ! (. + xs:yearMonthDuration('P1Y1M')))"),
            new Row("D6", "xs:dateTime minus xs:dateTime, summed", "sum($d ! (. - xs:dateTime('2000-01-01T00:00:00Z')))"),
            new Row("D7", "a duration's ratio to an hour", "sum($d ! ((. - xs:dateTime('2000-01-01T00:00:00Z')) div xs:dayTimeDuration('PT1H')))"),
            new Row("D8", "comparison across timezones and without one", "count($d[. lt xs:dateTime('2020-06-15T12:00:00')])"),
            new Row("D9", "adjust-dateTime-to-timezone", "max($d ! adjust-dateTime-to-timezone(., xs:dayTimeDuration('-PT5H')))"),
            new Row("D10", "year, month, day and hours of a xs:dateTime",
                    "sum($d ! (year-from-dateTime(.) + month-from-dateTime(.) + day-from-dateTime(.) + hours-from-dateTime(.)))"),
            new Row("D11", "sort of xs:dateTime values", "sort($d)[last()]"),
            new Row("D12", "xs:date of a xs:dateTime, and its distinct values", "count(distinct-values($d ! xs:date(.)))"));

    static final int N = 1_000;
    static final QName S = QName.of("", "s");
    static final QName H = QName.of("", "h");
    static final QName D = QName.of("", "d");

    /** One row compiled by both processors, and the values of its variables on both sides. */
    @State(Scope.Thread)
    public static class Data {
        @Param({"D1", "D2", "D3", "D4", "D5", "D6", "D7", "D8", "D9", "D10", "D11", "D12"})
        public String row;

        Program program;
        Map<QName, Function<Run, Sequence>> values;
        XPathSelector selector;

        @Setup(Level.Trial)
        public void setUp() throws SaxonApiException {
            Row r = ROWS.stream().filter(x -> x.id.equals(row)).findFirst().orElseThrow();
            List<String> strings = new ArrayList<>(N);
            List<String> http = new ArrayList<>(N);
            values(strings, http);

            Engine engine = new Engine(Host.sandboxed(), Limits.defaults());
            Sequence s = Items.of(strings.stream().map(StringValue::of).toList());
            Sequence h = Items.of(http.stream().map(StringValue::of).toList());
            Sequence d = compile(engine, "$s ! xs:dateTime(.)").value(Input.absent(), Bindings.none(), Map.of(S, x -> s));
            values = Map.of(S, x -> s, H, x -> h, D, x -> d);
            program = compile(engine, r.expression);

            Processor processor = new Processor(false);
            XPathCompiler compiler = processor.newXPathCompiler();
            for (String v : new String[] {"s", "h", "d"}) compiler.declareVariable(new net.sf.saxon.s9api.QName(v));
            XdmValue ss = new XdmValue(strings.stream().map(XdmAtomicValue::new).toList());
            XdmValue hh = new XdmValue(http.stream().map(XdmAtomicValue::new).toList());
            XPathCompiler castCompiler = processor.newXPathCompiler();
            castCompiler.declareVariable(new net.sf.saxon.s9api.QName("s"));
            XPathSelector cast = castCompiler.compile("$s ! xs:dateTime(.)").load();
            cast.setVariable(new net.sf.saxon.s9api.QName("s"), ss);
            XdmValue dd = cast.evaluate();
            selector = compiler.compile(r.expression).load();
            selector.setVariable(new net.sf.saxon.s9api.QName("s"), ss);
            selector.setVariable(new net.sf.saxon.s9api.QName("h"), hh);
            selector.setVariable(new net.sf.saxon.s9api.QName("d"), dd);

            String ours = Values.string(program.value(Input.absent(), Bindings.none(), values).first(), -1);
            String theirs = selector.evaluateSingle().getStringValue();
            if (!ours.equals(theirs)) throw new IllegalStateException(r.id + ": the engine gives " + ours + ", Saxon " + theirs);
        }
    }

    /** The program of {@code expression}, whose free variables may be {@code $s}, {@code $h} and {@code $d}. */
    private static Program compile(Engine engine, String expression) {
        return Raw.compile(engine, expression, Map.of(), List.of("s", "h", "d"));
    }

    static final DateTimeFormatter RFC_1123 = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.ROOT);
    static final DateTimeFormatter RFC_850 = DateTimeFormatter.ofPattern("EEEE, dd-MMM-yy HH:mm:ss 'GMT'", Locale.ROOT);
    static final DateTimeFormatter ASCTIME = DateTimeFormatter.ofPattern("EEE MMM ppd HH:mm:ss yyyy", Locale.ROOT);
    static final DateTimeFormatter OFFSET = DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss xx", Locale.ROOT);
    static final String[] ZONES = {"Z", "+01:00", "-05:00", "+05:30", "-10:00", ""};

    /** {@code N} lexical dateTimes into {@code strings}, and {@code N} HTTP dates into {@code http}. */
    static void values(List<String> strings, List<String> http) {
        Random rnd = new Random(20261216);
        long from = LocalDate.of(1970, 1, 1).toEpochDay();
        long days = LocalDate.of(2070, 1, 1).toEpochDay() - from;
        for (int k = 0; k < N; k++) {
            LocalDateTime t = LocalDate.ofEpochDay(from + rnd.nextLong(days)).atTime(rnd.nextInt(24), rnd.nextInt(60), rnd.nextInt(60));
            String fraction = rnd.nextInt(4) == 0 ? "." + (1 + rnd.nextInt(999)) : "";
            strings.add(t.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME) + fraction + ZONES[rnd.nextInt(ZONES.length)]);
            OffsetDateTime u = LocalDate.ofEpochDay(from + rnd.nextLong(days)).atTime(rnd.nextInt(24), rnd.nextInt(60), rnd.nextInt(60))
                    .atOffset(ZoneOffset.UTC);
            http.add(switch (rnd.nextInt(8)) {
                case 0 -> u.format(RFC_850);
                case 1 -> u.format(ASCTIME);
                case 2 -> u.withOffsetSameInstant(ZoneOffset.ofHours(rnd.nextBoolean() ? 2 : -7)).format(OFFSET);
                default -> u.format(RFC_1123);
            });
        }
    }

    @Benchmark
    public Sequence engine(Data d) { return d.program.value(Input.absent(), Bindings.none(), d.values); }

    @Benchmark
    public XdmItem reference(Data d) throws SaxonApiException { return d.selector.evaluateSingle(); }

    // ------------------------------------------------------------------ the report

    record Measured(double micros, double error, double bytes) { }

    public static void main(String[] args) throws RunnerException, IOException {
        Path out = Path.of(args.length > 0 ? args[0] : ".");
        Map<String, Measured> m = new HashMap<>();
        for (RunResult r : new Runner(new OptionsBuilder()
                .include(DatesBench.class.getName() + "\\.")
                .addProfiler(GCProfiler.class)
                .build()).run()) {
            String name = r.getParams().getBenchmark();
            name = name.substring(name.lastIndexOf('.') + 1) + " " + r.getParams().getParam("row");
            Result<?> p = r.getPrimaryResult();
            Result<?> alloc = r.getSecondaryResults().get("gc.alloc.rate.norm");
            m.put(name, new Measured(p.getScore(), p.getScoreError(), alloc == null ? Double.NaN : alloc.getScore()));
        }
        StringBuilder tsv = new StringBuilder("row\twork\texpression\tengine_us\tengine_error_us\tengine_bytes_per_op\treference_us"
                + "\treference_bytes_per_op\tratio\tverdict\n");
        StringBuilder md = new StringBuilder("""
                # Dates, times and durations against Saxon

                Written by `dev.rail8.xslt.DatesBench` from one run, one thread, JMH average time per operation. Each
                operation evaluates the row's expression over 1 000 values. Ratio is the reference's time over the engine's.
                A row slower than the reference fails the run.

                - JDK: %s %s
                - Processors: %d

                | Row | Work | Expression | Engine | Bytes per op | Saxon %s | Its bytes per op | Ratio | Verdict |
                | --- | --- | --- | --- | --- | --- | --- | --- | --- |
                """.formatted(System.getProperty("java.vm.name"), System.getProperty("java.vm.version"),
                Runtime.getRuntime().availableProcessors(), net.sf.saxon.Version.getProductVersion()));
        boolean below = false;
        for (Row row : ROWS) {
            Measured eng = m.get("engine " + row.id);
            Measured ref = m.get("reference " + row.id);
            if (eng == null || ref == null) continue;
            double ratio = ref.micros / eng.micros;
            String verdict = ratio < 1 ? "BELOW THE REFERENCE" : "met";
            below |= ratio < 1;
            tsv.append(String.join("\t", row.id, row.work, row.expression, fmt(eng.micros), fmt(eng.error), fmt(eng.bytes),
                    fmt(ref.micros), fmt(ref.bytes), String.format(Locale.ROOT, "%.2f", ratio), verdict)).append('\n');
            md.append("| ").append(String.join(" | ", row.id, row.work, "`" + row.expression.replace("|", "\\|") + "`",
                    String.format(Locale.ROOT, "%.1f ± %.1f µs", eng.micros, eng.error), String.format(Locale.ROOT, "%.0f", eng.bytes),
                    String.format(Locale.ROOT, "%.1f µs", ref.micros), String.format(Locale.ROOT, "%.0f", ref.bytes),
                    String.format(Locale.ROOT, "%.2f", ratio), verdict)).append(" |\n");
        }
        Files.createDirectories(out);
        Files.writeString(out.resolve("dates.tsv"), tsv.toString(), StandardCharsets.UTF_8);
        Files.writeString(out.resolve("DATES.md"), md.toString(), StandardCharsets.UTF_8);
        System.out.print(md);
        if (below) {
            System.err.println("a row is slower than the reference");
            System.exit(1);
        }
    }

    static String fmt(double v) { return String.format(Locale.ROOT, "%.1f", v); }
}
