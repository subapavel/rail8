package dev.rail8.xslt.bench;

import net.sf.saxon.s9api.Processor;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingFile;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.profile.JavaFlightRecorderProfiler;
import org.openjdk.jmh.results.Result;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.util.Version;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Runs every benchmark of this module with the allocation profiler, profiles S1 with Flight Recorder, and writes what it
 * measured to {@code BASELINES.md}, {@code baselines.tsv} and {@code PROFILE.md} in the directory it is given.
 *
 * <p>Usage: {@code java -cp benchmarks.jar dev.rail8.xslt.bench.Reports <out-dir> <work-dir>}. Every number in the reports
 * comes from this run; the benchmarks' annotations set the forks, warm-up and measurement each one had.
 */
public final class Reports {

    /** The columns of {@code baselines.tsv}. */
    public static final List<String> COLUMNS = List.of("scenario", "benchmark", "params", "mode", "score", "error", "unit", "p50",
            "p99", "alloc_bytes_per_op", "forks", "warmup", "measurement", "threads");

    /** A benchmark method's scenario: {@code s1Invoice} is S1. */
    private static final Pattern SCENARIO = Pattern.compile("^s(\\d+)[A-Z]");

    private static final Map<String, String> SCENARIOS = new LinkedHashMap<>();

    static {
        SCENARIOS.put("S1", "Today's step: the invoice-to-partner stylesheet over a 100 KB invoice, ingress write included");
        SCENARIOS.put("S2", "Five xpath conditions then the step, and one condition alone, at 2 KB and 100 KB; and the first message"
                + " after deploy, in a fresh JVM");
        SCENARIOS.put("S3", "Identity-modify and grouping/sort/keys/format-number over a 20 MB and a 200 MB invoice, bytes to bytes");
        SCENARIOS.put("S4", "Streaming split of 1 GB");
        SCENARIOS.put("S5", "analyze-string and format-dateTime over 10 000 rows");
        SCENARIOS.put("S6", "parse-json and xml-to-json of 1 MB");
        SCENARIOS.put("S7", "Compiling fifty modules of 2 MB in all, and today's invoice stylesheet, each through a fresh step factory");
        SCENARIOS.put("S8", "Three streamable shapes at 100 KB, eight threads: identity-modify with an accumulator,"
                + " xsl:iterate totals, and xsl:fork of two groupings");
        SCENARIOS.put("S9", "Streaming over 2 GB");
        SCENARIOS.put("S10", "Strict validation against a schema");
    }

    /** The scenarios with no number, and why. */
    private static final Map<String, String> NOT_MEASURED = Map.of(
            "S4", "Saxon-HE does not stream: it builds the whole tree, and a 1 GB input does not fit the scenario's point."
                    + " Streaming is a Saxon-EE feature, which this bench does not use.",
            "S9", "Saxon-HE does not stream (see S4); its tree of a 2 GB input needs a heap several times that"
                    + " size, which this bench does not attempt.",
            "S10", "Saxon-HE has no schema validator; validation is a Saxon-EE feature, which this bench does not use.");

    private Reports() { }

    public static void main(String[] args) throws RunnerException, IOException {
        Path out = Path.of(args[0]);
        Path work = Files.createDirectories(Path.of(args[1]));
        Path peaks = work.resolve("peaks.tsv");
        Files.deleteIfExists(peaks);
        Instant started = Instant.now();

        Collection<RunResult> results = new Runner(new OptionsBuilder()
                .include(Reports.class.getPackageName() + "\\..*Bench\\..*")
                .addProfiler(GCProfiler.class)
                .jvmArgsPrepend("-D" + ProcessorBench.PEAKS + "=" + peaks)
                .shouldFailOnError(true)
                .build()).run();

        Path jfr = Files.createDirectories(work.resolve("jfr"));
        Collection<RunResult> profiled = new Runner(new OptionsBuilder()
                .include(StepBench.class.getName() + ".s1Invoice$")
                .addProfiler(JavaFlightRecorderProfiler.class, "dir=" + jfr)
                .forks(1)
                .shouldFailOnError(true)
                .build()).run();

        String machine = machine(started);
        List<Row> rows = results.stream().map(Row::of).sorted((a, b) -> order(a).compareTo(order(b))).toList();
        Files.writeString(out.resolve("baselines.tsv"), tsv(rows), StandardCharsets.UTF_8);
        Files.writeString(out.resolve("BASELINES.md"), baselines(machine, rows, peaks(peaks)), StandardCharsets.UTF_8);
        Files.writeString(out.resolve("PROFILE.md"), profile(machine, rows, hot(jfr), profiled.iterator().next().getParams()),
                StandardCharsets.UTF_8);
    }

    /** One benchmark's result, as the reports print it. */
    record Row(String scenario, String benchmark, String params, String mode, double score, double error, String unit, double p50,
               double p99, double alloc, int forks, int warmup, int measurement, int threads) {

        static Row of(RunResult r) {
            BenchmarkParams p = r.getParams();
            String name = p.getBenchmark().substring(p.getBenchmark().lastIndexOf('.', p.getBenchmark().lastIndexOf('.') - 1) + 1);
            String method = name.substring(name.indexOf('.') + 1);
            Matcher numbered = SCENARIO.matcher(method);
            String scenario = numbered.find() ? "S" + numbered.group(1) : "S1";   // the phases and the ingress belong to S1
            Result<?> primary = r.getPrimaryResult();
            boolean sampled = p.getMode().shortLabel().equals("sample");
            double alloc = Double.NaN;
            for (String key : r.getSecondaryResults().keySet()) {
                if (key.endsWith("gc.alloc.rate.norm")) alloc = r.getSecondaryResults().get(key).getScore();
            }
            List<String> params = new ArrayList<>();
            for (String k : p.getParamsKeys()) params.add(k + "=" + p.getParam(k));
            return new Row(scenario, name, String.join(" ", params), p.getMode().shortLabel(), primary.getScore(),
                    primary.getScoreError(), primary.getScoreUnit(), sampled ? primary.getStatistics().getPercentile(50) : Double.NaN,
                    sampled ? primary.getStatistics().getPercentile(99) : Double.NaN, alloc, p.getForks(),
                    p.getWarmup().getCount(), p.getMeasurement().getCount(), p.getThreads());
        }
    }

    private static String order(Row r) {
        return String.format(Locale.ROOT, "%03d %s %s", Integer.parseInt(r.scenario().substring(1)), r.benchmark(), r.params());
    }

    private static String tsv(List<Row> rows) {
        StringBuilder b = new StringBuilder(String.join("\t", COLUMNS)).append('\n');
        for (Row r : rows) {
            b.append(String.join("\t", r.scenario(), r.benchmark(), r.params(), r.mode(), num(r.score()), num(r.error()), r.unit(),
                    num(r.p50()), num(r.p99()), num(r.alloc()), String.valueOf(r.forks()), String.valueOf(r.warmup()),
                    String.valueOf(r.measurement()), String.valueOf(r.threads()))).append('\n');
        }
        return b.toString();
    }

    private static String num(double d) {
        return Double.isNaN(d) ? "" : String.format(Locale.ROOT, "%.3f", d);
    }

    private static String bytes(double d) {
        if (Double.isNaN(d)) return "";
        if (d >= 1 << 20) return String.format(Locale.ROOT, "%.1f MiB", d / (1 << 20));
        if (d >= 1 << 10) return String.format(Locale.ROOT, "%.1f KiB", d / (1 << 10));
        return String.format(Locale.ROOT, "%.0f B", d);
    }

    private static String score(Row r) {
        String s = String.format(Locale.ROOT, "%.3f ± %.3f %s", r.score(), r.error(), r.unit());
        if (!Double.isNaN(r.p50())) s += String.format(Locale.ROOT, "; p50 %.1f, p99 %.1f %s", r.p50(), r.p99(), r.unit());
        return s;
    }

    /** The input's megabytes per second at the row's score, from its time per operation or its operations per second. */
    private static String megabytesPerSecond(Row r, double inputBytes) {
        double seconds = switch (r.unit()) {
            case "ops/s" -> 1 / r.score();
            case "s/op" -> r.score();
            case "ms/op" -> r.score() / 1e3;
            case "us/op" -> r.score() / 1e6;
            default -> Double.NaN;
        };
        return Double.isNaN(seconds) ? "" : String.format(Locale.ROOT, "%.1f", inputBytes / 1e6 / seconds);
    }

    private static String runs(Row r) {
        return r.forks() + " × (" + r.warmup() + " + " + r.measurement() + ")" + (r.threads() > 1 ? ", " + r.threads() + " threads" : "");
    }

    private static String baselines(String machine, List<Row> rows, Map<String, Long> peaks) {
        StringBuilder b = new StringBuilder("""
                # Baselines on Saxon-HE

                What the engine is measured against: today's `xslt` step and `xpath` conditions on Saxon-HE, scenario by
                scenario. Written by `Reports` in this module from one run on the machine below; no number here comes from
                anywhere else. `baselines.tsv` holds the same numbers for tools.

                """);
        b.append(machine);
        b.append("""
                ## Scenarios

                The score is JMH's mean with its 99.9% error; time per operation unless the unit says operations per second.
                Runs are forks × (warm-up + measured iterations). Allocation is bytes allocated per operation, from JMH's GC
                profiler.

                | Scenario | Benchmark | Params | Score | Allocation per op | Runs |
                | --- | --- | --- | --- | --- | --- |
                """);
        for (String s : SCENARIOS.keySet()) {
            List<Row> of = rows.stream().filter(r -> r.scenario().equals(s)).toList();
            if (of.isEmpty()) {
                b.append("| ").append(s).append(" | not measured: see below | | | | |\n");
                continue;
            }
            for (Row r : of) {
                if (r.benchmark().startsWith("PhaseBench.")) continue;
                b.append("| ").append(s).append(" | `").append(r.benchmark()).append("` | ").append(r.params()).append(" | ")
                        .append(score(r)).append(" | ").append(bytes(r.alloc())).append(" | ").append(runs(r)).append(" |\n");
            }
        }
        b.append("\n### What each scenario ran\n\n");
        SCENARIOS.forEach((s, what) -> b.append("- ").append(s).append(": ").append(what).append(".\n"));
        b.append("""

                ### Throughput and peak heap of S3 and S8

                MB/s is the input's bytes over the mean time per operation, or times the operations per second of all
                threads. Peak heap is the sum of the heap pools' peaks in each fork, an upper bound of the fork's peak heap:
                it is set mostly by the heap the fork was given in its `@Fork`, and includes the inputs the benchmark holds
                for the whole fork. It is not the live set.

                | Benchmark | Input | MB/s | Peak heap |
                | --- | --- | --- | --- |
                """);
        peaks.forEach((k, v) -> {
            String[] f = k.split("\t");
            String name = f[0].substring(f[0].lastIndexOf('.', f[0].lastIndexOf('.') - 1) + 1);
            double input = Double.parseDouble(f[1]);
            String mbs = rows.stream().filter(r -> r.benchmark().equals(name)).findFirst().map(r -> megabytesPerSecond(r, input))
                    .orElse("");
            b.append("| `").append(name).append("` | ").append(bytes(input)).append(" | ").append(mbs).append(" | ")
                    .append(bytes(v)).append(" |\n");
        });
        b.append("""

                ## Not measured

                """);
        NOT_MEASURED.entrySet().stream().sorted(Map.Entry.comparingByKey((x, y) -> Integer.compare(Integer.parseInt(x.substring(1)),
                Integer.parseInt(y.substring(1))))).forEach(e -> b.append("- ").append(e.getKey()).append(": ").append(e.getValue())
                .append('\n'));
        b.append("""
                - S1 here is the step in one process, the body written to the test kit's in-memory blob store; the node's
                  end-to-end S1 (HTTP in, journal, Postgres, HTTP out) is the node bench's, and is not repeated here.
                - S3, S5 and S6 run on the step's processor without the step around it: their inputs are past the step's body
                  limit (S3), or the scenario measures the functions, not the envelope (S5, S6).
                - S8 runs today's step, which builds a tree; no shape streams on Saxon-HE. S8 above 100 KB is not measured
                  here: Saxon is the comparison at 100 KB, and the larger sizes are measured on the engine's own paths.
                - The live set of S3 and S8, as against the peak heap above.
                - Saxon-EE and Saxon-PE: not measured; they are commercial, and this bench runs only open-source code.
                - Other machines, other JDKs, other garbage collectors than the JVM's default: not measured.

                ## Running it again

                From `xslt/`: `../mvnw -B -Pbench -DskipTests package -pl bench -am`, then
                `java -cp bench/target/benchmarks.jar dev.rail8.xslt.bench.Reports bench bench/target/reports`.
                It takes about twenty minutes and rewrites this file, `baselines.tsv` and `PROFILE.md`.
                """);
        return b.toString();
    }

    private static String profile(String machine, List<Row> rows, Hot hot, BenchmarkParams profiled) {
        StringBuilder b = new StringBuilder("""
                # Profile of today's step

                Where the time of S1 goes: today's `xslt` step applying the invoice-to-partner stylesheet to a 100 KB invoice
                on Saxon-HE. Written by `Reports` in this module from one run on the machine below.

                """);
        b.append(machine);
        b.append("""
                ## Phases

                Each phase timed on its own on the step's processor (`PhaseBench`), then the whole step (`StepBench`). The
                step does parse, then transform and serialize in one pass; the ingress row is writing the body to the blob store,
                which every step operation here includes.

                | Phase | Benchmark | Time per op | Allocation per op |
                | --- | --- | --- | --- |
                """);
        Map<String, String> phases = new LinkedHashMap<>();
        phases.put("parse", "PhaseBench.parse");
        phases.put("transform", "PhaseBench.transform");
        phases.put("serialize", "PhaseBench.serialize");
        phases.put("transform and serialize", "PhaseBench.transformSerialize");
        phases.put("ingress", "StepBench.ingressOnly");
        phases.put("step", "StepBench.s1Invoice");
        phases.forEach((phase, bench) -> rows.stream().filter(r -> r.benchmark().equals(bench)).findFirst().ifPresent(r ->
                b.append("| ").append(phase).append(" | `").append(bench).append("` | ").append(score(r)).append(" | ")
                        .append(bytes(r.alloc())).append(" |\n")));
        b.append("\n## Hot methods\n\nFlight Recorder's execution samples of `StepBench.s1Invoice`, one fork of ")
                .append(profiled.getWarmup().getCount()).append(" warm-up and ").append(profiled.getMeasurement().getCount())
                .append(" measured iterations, configuration `profile`: ").append(hot.samples())
                .append(" samples. Self is the share of samples whose top frame is the method; total, of samples with the"
                        + " method anywhere on the stack.\n\n| Method | Self | Total |\n| --- | --- | --- |\n");
        hot.top().forEach(m -> b.append("| `").append(m).append("` | ").append(pct(hot.self().getOrDefault(m, 0L), hot.samples()))
                .append(" | ").append(pct(hot.total().getOrDefault(m, 0L), hot.samples())).append(" |\n"));
        b.append("\nBy package, self time:\n\n| Package | Self |\n| --- | --- |\n");
        hot.packages().entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed()).limit(12)
                .forEach(e -> b.append("| `").append(e.getKey()).append("` | ").append(pct(e.getValue(), hot.samples())).append(" |\n"));
        b.append("""

                ## Not measured

                - Samples in native code and in the garbage collector's threads: Flight Recorder's execution samples cover Java
                  frames of running Java threads only; the GC's share shows as allocation per op above.
                - The node around the step (HTTP, journal, Postgres): see the node bench.
                - Other inputs and stylesheets: S2 to S8 in `BASELINES.md` time them, without a profile.
                """);
        return b.toString();
    }

    private static String pct(long n, long of) {
        return of == 0 ? "" : String.format(Locale.ROOT, "%.1f%%", 100.0 * n / of);
    }

    /** The samples of a Flight Recorder file, counted by method and by package. */
    record Hot(long samples, Map<String, Long> self, Map<String, Long> total, Map<String, Long> packages, List<String> top) { }

    private static Hot hot(Path dir) throws IOException {
        List<Path> files;
        try (Stream<Path> walk = Files.walk(dir)) {
            files = walk.filter(f -> f.toString().endsWith(".jfr")).toList();
        }
        long samples = 0;
        Map<String, Long> self = new HashMap<>();
        Map<String, Long> total = new HashMap<>();
        Map<String, Long> packages = new HashMap<>();
        for (Path f : files) {
            for (RecordedEvent e : RecordingFile.readAllEvents(f)) {
                if (!e.getEventType().getName().equals("jdk.ExecutionSample") || e.getStackTrace() == null) continue;
                List<RecordedFrame> frames = e.getStackTrace().getFrames();
                if (frames.isEmpty()) continue;
                samples++;
                String top = method(frames.getFirst());
                self.merge(top, 1L, Long::sum);
                String type = frames.getFirst().getMethod().getType().getName();
                packages.merge(type.contains(".") ? type.substring(0, type.lastIndexOf('.')) : type, 1L, Long::sum);
                Set<String> seen = new HashSet<>();
                for (RecordedFrame frame : frames) {
                    String m = method(frame);
                    if (seen.add(m)) total.merge(m, 1L, Long::sum);
                }
            }
        }
        List<String> top = self.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed()).limit(25)
                .map(Map.Entry::getKey).toList();
        return new Hot(samples, self, total, packages, top);
    }

    private static String method(RecordedFrame f) {
        return f.getMethod().getType().getName() + "." + f.getMethod().getName();
    }

    private static Map<String, Long> peaks(Path file) throws IOException {
        Map<String, Long> out = new LinkedHashMap<>();
        if (!Files.exists(file)) return out;
        for (String line : Files.readAllLines(file)) {
            int last = line.lastIndexOf('\t');
            out.merge(line.substring(0, last), Long.parseLong(line.substring(last + 1)), Math::max);
        }
        return out;
    }

    /** The machine, the JVM and the software the run measured, as the reports print it. */
    private static String machine(Instant started) throws IOException {
        String cpu = "unknown";
        long cores = 0;
        for (String line : Files.readAllLines(Path.of("/proc/cpuinfo"))) {
            if (line.startsWith("model name")) {
                cpu = line.substring(line.indexOf(':') + 1).strip();
                cores++;
            }
        }
        String memory = Files.readAllLines(Path.of("/proc/meminfo")).stream().filter(l -> l.startsWith("MemTotal"))
                .map(l -> l.substring(l.indexOf(':') + 1).strip()).findFirst().orElse("unknown");
        String javaOptions = System.getenv("_JAVA_OPTIONS");
        return "## Machine\n\n"
                + "- CPU: " + cpu + ", " + cores + " logical processors as the OS reports them\n"
                + "- Memory: " + memory + "\n"
                + "- OS: " + System.getProperty("os.name") + " " + System.getProperty("os.version") + " " + System.getProperty("os.arch") + "\n"
                + "- JDK: " + System.getProperty("java.vm.name") + " " + System.getProperty("java.vm.version") + ", the JVM's default"
                + " garbage collector; each benchmark's heap is set by its `@Fork`\n"
                + "- JVM options from the environment: " + (javaOptions == null ? "none" : "`" + javaOptions + "`") + "\n"
                + "- Saxon: " + new Processor(false).getSaxonProductVersion() + ", the version the platform's `xslt` step pins\n"
                + "- JMH: " + Version.getPlainVersion() + "\n"
                + "- Run started: " + started + "\n\n";
    }
}
