package dev.rail8.xslt.bench;

import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.results.IterationResult;
import org.openjdk.jmh.results.Result;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.VerboseMode;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongPredicate;
import java.util.regex.Pattern;

/**
 * The engine's memory against Saxon-HE's on the rows of {@link MemoryBench}: for each row and each side, the time and the
 * bytes allocated per operation, and the peak heap.
 *
 * <ul>
 *   <li><b>Time</b> is the median of the measured iterations of one JMH fork, in microseconds per operation.
 *   <li><b>Allocated</b> is JMH's {@code gc.alloc.rate.norm} in that fork: every byte the operation allocates, whether it
 *       lives or not.
 *   <li><b>Peak</b> is the smallest heap in which a JVM that holds only that side and that row runs the operation
 *       {@link #PEAK_OPS} times and for {@link #PEAK_MILLIS} at least, under the serial collector with {@code -Xms} equal to
 *       {@code -Xmx}: the most heap the side needs at once, its compiled program and its input included; a transformation's
 *       output is counted and not kept. It is found by halving the interval between a heap that failed and one that passed,
 *       to within {@link #STEP_KIB} KiB or 1 %.
 *       A heap fails when the JVM runs out of memory or does not end within {@link #PEAK_TIMEOUT_SECONDS} seconds.
 * </ul>
 *
 * <p>Run as {@code java -cp bench/target/benchmarks.jar dev.rail8.xslt.bench.Memory <directory> [--before <tsv>] [row ...]}:
 * {@link #RUNS} runs, one after another, each measuring every chosen row on both sides in turn (all rows when none is
 * chosen). Each measurement is appended to {@code memory.tsv} in the directory as it ends, and the verdicts go to
 * {@code MEMORY.md} and to the output. A row holds when the median of the engine's runs is at most Saxon's in allocated
 * bytes and in peak heap; with {@code --before}, the {@code memory.tsv} of an earlier run, it also holds only when the
 * engine is not slower than the median of its earlier runs in every one of these runs. The exit status is 1 when a row
 * does not hold.
 */
public final class Memory {

    /** The runs of every row, one after another. */
    static final int RUNS = 3;

    /** The operations a peak-heap JVM runs at least. */
    static final int PEAK_OPS = 5;

    /** The time a peak-heap JVM runs the operation at least. */
    static final long PEAK_MILLIS = 3_000;

    /**
     * The system property that names a peak-heap JVM's class path, a single jar for each side to load its classes from as
     * {@code benchmarks.jar} does; without it, this JVM's own class path.
     */
    static final String CLASS_PATH = "rail8.memory.classpath";

    /** The longest a peak-heap JVM may take before its heap counts as too small. */
    static final long PEAK_TIMEOUT_SECONDS = 120;

    /** The finest step of the peak-heap search, in KiB. */
    static final long STEP_KIB = 256;

    /** The heap the peak-heap search tries first, in KiB. */
    static final long FIRST_KIB = 64 * 1024;

    /** The largest heap the peak-heap search tries, in KiB. */
    static final long MAX_KIB = 8L * 1024 * 1024;

    private Memory() { }

    /** One measurement of one side on one row in one run. */
    record Measured(int run, String row, String side, double micros, double allocated, long peak) {

        String tsv() {
            return String.format(Locale.ROOT, "%d\t%s\t%s\t%.3f\t%.0f\t%d", run, row, side, micros, allocated, peak);
        }

        static Measured parse(String line) {
            String[] f = line.split("\t");
            return new Measured(Integer.parseInt(f[0]), f[1], f[2], Double.parseDouble(f[3]), Double.parseDouble(f[4]),
                    Long.parseLong(f[5]));
        }
    }

    static final String HEADER = "run\trow\tside\tmicros_per_op\tallocated_bytes_per_op\tpeak_heap_bytes";

    /**
     * The smallest heap, in KiB, for which {@code passes} holds, assuming that it holds for every larger heap: from
     * {@link #FIRST_KIB} doubled until it passes, then halved between the largest heap that failed and the smallest that
     * passed until they are {@link #STEP_KIB} or 1 % of the larger apart. Heaps are multiples of {@link #STEP_KIB}.
     */
    static long smallestHeap(LongPredicate passes) {
        long lo = 0;
        long hi = FIRST_KIB;
        while (!passes.test(hi)) {
            lo = hi;
            hi *= 2;
            if (hi > MAX_KIB) throw new IllegalStateException("fails in a heap of " + MAX_KIB + " KiB");
        }
        while (hi - lo > Math.max(STEP_KIB, hi / 100)) {
            long mid = (lo + hi) / 2 / STEP_KIB * STEP_KIB;
            if (mid <= lo) break;
            if (passes.test(mid)) hi = mid;
            else lo = mid;
        }
        return hi;
    }

    /** Whether {@code row} on {@code side} runs in a JVM of {@code kib} KiB of heap, as {@link #smallestHeap} asks. */
    static boolean passes(String row, String side, long kib) {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        try {
            File log = File.createTempFile("rail8-memory", ".log");
            try {
                Process p = new ProcessBuilder(java, "-XX:+UseSerialGC", "-Xms" + kib + "k", "-Xmx" + kib + "k", "-Xss16m",
                        "-XX:+ExitOnOutOfMemoryError", "-cp", System.getProperty(CLASS_PATH, System.getProperty("java.class.path")),
                        MemoryBench.class.getName(), row, side)
                        .redirectErrorStream(true).redirectOutput(log).start();
                if (!p.waitFor(PEAK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    p.destroyForcibly().waitFor();
                    return false;
                }
                if (p.exitValue() == 0) return true;
                String out = Files.readString(log.toPath(), StandardCharsets.UTF_8);
                if (out.contains("OutOfMemoryError")) return false;
                throw new IllegalStateException(row + " on " + side + " ended with status " + p.exitValue() + ":\n" + out);
            } finally {
                Files.deleteIfExists(log.toPath());
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** One JMH fork of {@code row} on {@code side} under the GC profiler, and its peak heap. */
    static Measured measure(int run, String row, String side) throws RunnerException {
        RunResult r = new Runner(new OptionsBuilder()
                .include("^" + Pattern.quote(MemoryBench.class.getName() + ".op") + "$")
                .param("row", row).param("side", side)
                .addProfiler(GCProfiler.class)
                .verbosity(VerboseMode.SILENT)
                .build()).runSingle();
        double[] scores = r.getBenchmarkResults().stream().flatMap(b -> b.getIterationResults().stream())
                .mapToDouble((IterationResult i) -> i.getPrimaryResult().getScore()).toArray();
        Result<?> norm = r.getSecondaryResults().get("gc.alloc.rate.norm");
        if (norm == null) throw new IllegalStateException("no gc.alloc.rate.norm for " + row + " on " + side);
        long peak = smallestHeap(kib -> passes(row, side, kib)) * 1024;
        return new Measured(run, row, side, median(scores), norm.getScore(), peak);
    }

    static double median(double[] values) {
        double[] s = values.clone();
        Arrays.sort(s);
        int n = s.length;
        return n % 2 == 1 ? s[n / 2] : (s[n / 2 - 1] + s[n / 2]) / 2;
    }

    /** The values of {@code what} over the measurements of {@code row} on {@code side}. */
    static double[] values(List<Measured> all, String row, String side, java.util.function.ToDoubleFunction<Measured> what) {
        return all.stream().filter(m -> m.row().equals(row) && m.side().equals(side)).mapToDouble(what).toArray();
    }

    /**
     * Whether the engine is slower on {@code row} than before: each of its times now above the median of its times in
     * {@code before}. False when either has no time of the row.
     */
    static boolean slower(List<Measured> now, List<Measured> before, String row) {
        double[] was = values(before, row, "engine", Measured::micros);
        double[] is = values(now, row, "engine", Measured::micros);
        if (was.length == 0 || is.length == 0) return false;
        double base = median(was);
        return Arrays.stream(is).allMatch(t -> t > base);
    }

    /** The report's line of {@code row} and whether the row holds. */
    static Map.Entry<String, Boolean> line(List<Measured> now, List<Measured> before, String row) {
        double[] et = values(now, row, "engine", Measured::micros);
        double[] st = values(now, row, "saxon", Measured::micros);
        double[] ea = values(now, row, "engine", Measured::allocated);
        double[] sa = values(now, row, "saxon", Measured::allocated);
        double[] ep = values(now, row, "engine", m -> m.peak());
        double[] sp = values(now, row, "saxon", m -> m.peak());
        boolean allocated = median(ea) <= median(sa);
        boolean peak = median(ep) <= median(sp);
        boolean slower = slower(now, before, row);
        String b = before.isEmpty() ? "" : String.format(Locale.ROOT, " | %s | %s",
                range(values(before, row, "engine", Measured::micros), 1, "us"), slower ? "**slower**" : "not slower");
        String text = String.format(Locale.ROOT, "| %s | %s | %s | %s | %s | %s | %s | %s | %s%s |", row,
                range(et, 1, "us"), range(st, 1, "us"), range(ea, 1 << 20, "MiB"), range(sa, 1 << 20, "MiB"),
                allocated ? "holds" : "**fails**", range(ep, 1 << 20, "MiB"), range(sp, 1 << 20, "MiB"),
                peak ? "holds" : "**fails**", b);
        return Map.entry(text, allocated && peak && !slower);
    }

    /** The median of {@code v} divided by {@code unit}, and its lowest and highest. */
    static String range(double[] v, double unit, String name) {
        double[] s = v.clone();
        Arrays.sort(s);
        return String.format(Locale.ROOT, "%.2f %s (%.2f–%.2f)", median(s) / unit, name, s[0] / unit, s[s.length - 1] / unit);
    }

    static List<Measured> read(Path tsv) throws IOException {
        return Files.readAllLines(tsv, StandardCharsets.UTF_8).stream().skip(1).filter(l -> !l.isBlank())
                .map(Measured::parse).toList();
    }

    public static void main(String[] args) throws RunnerException, IOException {
        if (args.length < 1) throw new IllegalArgumentException("usage: Memory <directory> [--before <tsv>] [row ...]");
        Path dir = Files.createDirectories(Path.of(args[0]));
        List<Measured> before = List.of();
        List<String> rows = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--before")) before = read(Path.of(args[++i]));
            else rows.add(args[i]);
        }
        if (rows.isEmpty()) rows.addAll(MemoryBench.ROWS);
        Path tsv = dir.resolve("memory.tsv");
        Files.writeString(tsv, HEADER + "\n", StandardCharsets.UTF_8);
        List<Measured> now = new ArrayList<>();
        for (int run = 1; run <= RUNS; run++) {
            for (String row : rows) {
                List<String> sides = run % 2 == 1 ? MemoryBench.SIDES : MemoryBench.SIDES.reversed();
                for (String side : sides) {
                    Measured m = measure(run, row, side);
                    now.add(m);
                    Files.writeString(tsv, m.tsv() + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
                    System.out.println(m.tsv());
                }
            }
        }
        StringBuilder md = new StringBuilder("""
                # The engine's memory against Saxon

                Written by `dev.rail8.xslt.bench.Memory` from %d runs, one after another, each measuring every row on
                both sides in turn. Each cell is the median of the runs, with the lowest and the highest. Time is the
                median of one JMH fork's measured iterations; allocated is JMH's `gc.alloc.rate.norm` in that fork; peak is
                the smallest heap, under the serial collector, in which a JVM holding only that side and that row runs it
                %d times and for %d ms at least, found to within %d KiB or 1 %%. A row holds when the engine's median is at
                most Saxon's in allocated bytes and in peak heap%s.

                - JDK: %s %s
                - Processors: %d
                - Saxon: %s

                | Row | Engine time | Saxon time | Engine allocated | Saxon allocated | Allocated | Engine peak | Saxon peak | Peak%s |
                | --- | --- | --- | --- | --- | --- | --- | --- | ---%s |
                """.formatted(RUNS, PEAK_OPS, PEAK_MILLIS, STEP_KIB,
                before.isEmpty() ? "" : ", and the engine is not slower than its earlier median in every run",
                System.getProperty("java.vm.name"), System.getProperty("java.vm.version"),
                Runtime.getRuntime().availableProcessors(), net.sf.saxon.Version.getProductVersion(),
                before.isEmpty() ? "" : " | Engine time before | Time", before.isEmpty() ? "" : " | --- | ---"));
        boolean fails = false;
        Map<String, Boolean> lines = new LinkedHashMap<>();
        for (String row : rows) {
            Map.Entry<String, Boolean> l = line(now, before, row);
            lines.put(l.getKey(), l.getValue());
            fails |= !l.getValue();
        }
        for (String l : lines.keySet()) md.append(l).append('\n');
        Files.writeString(dir.resolve("MEMORY.md"), md, StandardCharsets.UTF_8);
        System.out.print(md);
        if (fails) System.exit(1);
    }
}
