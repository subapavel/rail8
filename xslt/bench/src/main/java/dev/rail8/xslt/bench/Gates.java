package dev.rail8.xslt.bench;

import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xml.InputLimits;
import dev.rail8.xslt.xml.XmlRuntime;
import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.results.Result;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.ChainedOptionsBuilder;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;
import org.openjdk.jmh.runner.options.VerboseMode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The gates and goals of the XML parser ({@link ParseBench}) measured as the engine's design judges them, A/B on one
 * machine.
 *
 * <p>Every benchmark the chosen gates need runs in {@link #FORKS} JMH forks of its own (3 × 1 s warm-up, 3 × 1 s
 * measurement); the forks alternate, one fork of each benchmark per round, so a slow stretch of a shared machine falls on
 * every side alike. A fork's sample is its score: operations per second, or bytes allocated per operation under the GC
 * profiler. Each side is judged by the median of its samples and the 95 % confidence interval of that median, taken
 * distribution-free from the order statistics ({@link Interval#of}).
 *
 * <ul>
 *   <li>Throughput: the gate holds when the engine's lower bound reaches the other side's median times the gate's factor.
 *   <li>Inside: the gate holds when the engine's median lies in the other side's interval.
 *   <li>Allocation: the gate holds when the engine's upper bound is at most the gate's number of bytes.
 * </ul>
 *
 * <p>Run as {@code java -cp bench/target/benchmarks.jar dev.rail8.xslt.bench.Gates <directory> [gate ...]}: a gate is
 * chosen by the start of its name (G1 to G6, or "goal"); none chosen runs them all. Each fork's sample is appended to
 * {@code samples.tsv} in the directory as it ends, and the verdicts go to {@code gates.md} and to the output. The exit
 * status is 1 when a gate does not hold; a goal not met is reported and does not fail the run.
 */
public final class Gates {

    /**
     * Forks per benchmark, fixed before any run. Nine is the smallest number whose 95 % interval of the median leaves out
     * both the lowest and the highest sample, so one fork slowed by the machine can move neither bound of a side.
     */
    static final int FORKS = 9;

    private Gates() { }

    /** A benchmark of {@link ParseBench} on one input (null for those without one), under the GC profiler or not. */
    record Bench(String method, String input, boolean gc) {
        String label() {
            return method + (input == null ? "" : " " + input) + (gc ? " (B/op)" : "");
        }
    }

    enum Kind { THROUGHPUT, INSIDE, ALLOCATION }

    /**
     * A gate or a goal: the engine's benchmark against the other side's, by a factor (throughput) or by its interval
     * (inside), or the engine's allocation against a number of bytes (allocation, with no other side).
     */
    record Gate(String name, Kind kind, Bench engine, Bench other, double bound, boolean goal) { }

    /** The median of a side's samples and the bounds of its 95 % confidence interval. */
    record Interval(double median, double lo, double hi) {

        /**
         * The median of {@code samples} and its distribution-free 95 % confidence interval: with the samples sorted as
         * x(1) ≤ … ≤ x(n), the interval is [x(k), x(n + 1 − k)] for the largest k whose coverage, 1 − 2 · P(B ≤ k − 1)
         * with B binomial (n, ½), is at least 95 %. It needs six samples or more; nine give k = 2.
         */
        static Interval of(double[] samples) {
            double[] s = samples.clone();
            Arrays.sort(s);
            int n = s.length;
            int k = rank(n);
            double median = n % 2 == 1 ? s[n / 2] : (s[n / 2 - 1] + s[n / 2]) / 2;
            return new Interval(median, s[k - 1], s[n - k]);
        }

        /** The k of {@link #of} for {@code n} samples. */
        static int rank(int n) {
            int k = 0;
            while (k + 1 <= (n + 1) / 2 && 1 - 2 * below(n, k) >= 0.95) k++;
            if (k == 0) throw new IllegalArgumentException(n + " samples cannot give a 95 % interval of the median");
            return k;
        }

        /** P(B ≤ j) for B binomial (n, ½). */
        static double below(int n, int j) {
            double sum = 0;
            double c = 1;
            for (int i = 0; i <= j; i++) {
                sum += c;
                c = c * (n - i) / (i + 1);
            }
            return sum / Math.pow(2, n);
        }

        String show() {
            return String.format(Locale.ROOT, "%.0f (%.0f..%.0f)", median, lo, hi);
        }
    }

    /** A gate's verdict: what the engine needed, whether it holds, and the line of the report. */
    record Verdict(boolean holds, String line) { }

    /** Judges {@code g} on its sides' intervals ({@code other} is null for an allocation gate). */
    static Verdict judge(Gate g, Interval engine, Interval other) {
        return switch (g.kind()) {
            case THROUGHPUT -> {
                double needed = g.bound() * other.median();
                boolean holds = engine.lo() >= needed;
                yield new Verdict(holds, String.format(Locale.ROOT, "| %s | %s | %s | %s | %.0f | %.2fx | %s |", g.name(),
                        g.other().label(), other.show(), engine.show(), needed, engine.median() / other.median(),
                        word(holds, g.goal())));
            }
            case INSIDE -> {
                boolean holds = engine.median() >= other.lo() && engine.median() <= other.hi();
                yield new Verdict(holds, String.format(Locale.ROOT, "| %s | %s | %s | %s | %.0f..%.0f | %.2fx | %s |",
                        g.name(), g.other().label(), other.show(), engine.show(), other.lo(), other.hi(),
                        engine.median() / other.median(), word(holds, g.goal())));
            }
            case ALLOCATION -> {
                boolean holds = engine.hi() <= g.bound();
                yield new Verdict(holds, String.format(Locale.ROOT, "| %s | | | %s | <= %.0f | | %s |", g.name(),
                        engine.show(), g.bound(), word(holds, g.goal())));
            }
        };
    }

    private static String word(boolean holds, boolean goal) {
        return goal ? holds ? "met" : "**not met**" : holds ? "holds" : "**fails**";
    }

    /** Every gate of the XML reader and its three goals, with the bounds of allocation from the inputs' sizes. */
    static List<Gate> all() {
        List<Gate> g = new ArrayList<>();
        Bench jdk1 = new Bench("jdkSaxNoop", "P1", false);
        Bench tree1 = new Bench("tree", "P1", false);
        for (String p : List.of("P1", "P2", "P3", "P4", "P5")) {
            g.add(new Gate("G1 " + p, Kind.THROUGHPUT, new Bench("tree", p, false), new Bench("jdkSaxNoop", p, false), 1, false));
        }
        g.add(new Gate("G2 P1, 1.5x the JDK reader", Kind.THROUGHPUT, tree1, jdk1, 1.5, false));
        g.add(new Gate("G2 P1, 4x today's tree", Kind.THROUGHPUT, tree1, new Bench("todayTree", "P1", false), 4, false));
        long p1 = ParseBench.input("P1").length;
        Bench treeGc = new Bench("tree", "P1", true);
        g.add(new Gate("G3 P1, allocation <= 2.5x the body", Kind.ALLOCATION, treeGc, null, Math.floor(2.5 * p1), false));
        g.add(new Gate("G3 P1, at most 8 KB not the tree", Kind.ALLOCATION, treeGc, null, treeBytes("P1") + 8192, false));
        g.add(new Gate("G4 P1", Kind.INSIDE, new Bench("treeAfterScan", null, false), tree1, 0, false));
        for (String p : List.of("P1", "P4")) {
            g.add(new Gate("G5 " + p + ", no pool", Kind.THROUGHPUT, new Bench("treeNoPool", p, false),
                    new Bench("jdkSaxNoop", p, false), 1, false));
        }
        g.add(new Gate("G5 P1, no-pool allocation <= 4x the body", Kind.ALLOCATION, new Bench("treeNoPool", "P1", true), null,
                4.0 * p1, false));
        g.add(new Gate("G5, small after large", Kind.INSIDE, new Bench("treeSmallAfterLarge", null, false),
                new Bench("treeSmallAfterLargeElsewhere", null, false), 0, false));
        Bench threads1 = new Bench("threadsTree", "P1", false);
        Bench threadsJdk1 = new Bench("threadsJdkSaxNoop", "P1", false);
        g.add(new Gate("G6 P1, threads", Kind.THROUGHPUT, threads1, threadsJdk1, 1, false));
        g.add(new Gate("G6 P4, threads", Kind.THROUGHPUT, new Bench("threadsTree", "P4", false),
                new Bench("threadsJdkSaxNoop", "P4", false), 1, false));
        g.add(new Gate("G6 P1, threads, 1.5x the JDK reader", Kind.THROUGHPUT, threads1, threadsJdk1, 1.5, false));
        g.add(new Gate("G6 P1, threads, 4x today's tree", Kind.THROUGHPUT, threads1, new Bench("threadsTodayTree", "P1", false),
                4, false));
        g.add(new Gate("goal P1, tree 2x the JDK reader", Kind.THROUGHPUT, tree1, jdk1, 2, true));
        for (String p : List.of("P2", "P3", "P4", "P5")) {
            g.add(new Gate("goal " + p + ", tree 1.5x the JDK reader", Kind.THROUGHPUT, new Bench("tree", p, false),
                    new Bench("jdkSaxNoop", p, false), 1.5, true));
        }
        g.add(new Gate("goal P1, scan 2.5x the JDK reader", Kind.THROUGHPUT, new Bench("scan", "P1", false), jdk1, 2.5, true));
        return g;
    }

    /** The bytes the tree of input {@code name} holds. */
    static long treeBytes(String name) {
        ParseBench.Counter m = new ParseBench.Counter();
        Tree t = ParseBench.tree(XmlRuntime.create(), InputLimits.defaults(1L << 30, 1L << 30), ParseBench.input(name), m);
        return t.bytes();
    }

    /** One fork of {@code b}: its score. */
    static double fork(Bench b) throws RunnerException {
        ChainedOptionsBuilder o = new OptionsBuilder()
                .include("^" + Pattern.quote(ParseBench.class.getName() + "." + b.method()) + "$")
                .forks(1)
                .warmupIterations(3).warmupTime(TimeValue.seconds(1))
                .measurementIterations(3).measurementTime(TimeValue.seconds(1))
                .verbosity(VerboseMode.SILENT);
        if (b.input() != null) o.param("input", b.input());
        if (b.gc()) o.addProfiler(GCProfiler.class);
        RunResult r = new Runner(o.build()).runSingle();
        if (!b.gc()) return r.getPrimaryResult().getScore();
        Result<?> norm = r.getSecondaryResults().get("gc.alloc.rate.norm");
        if (norm == null) throw new IllegalStateException("no gc.alloc.rate.norm for " + b.label());
        return norm.getScore();
    }

    public static void main(String[] args) throws RunnerException, IOException {
        if (args.length < 1) throw new IllegalArgumentException("usage: Gates <directory> [gate ...]");
        Path dir = Files.createDirectories(Path.of(args[0]));
        List<String> chosen = List.of(args).subList(1, args.length);
        List<Gate> gates = all().stream()
                .filter(g -> chosen.isEmpty() || chosen.stream().anyMatch(c -> g.name().startsWith(c))).toList();
        LinkedHashSet<Bench> benches = new LinkedHashSet<>();
        for (Gate g : gates) {
            if (g.other() != null) benches.add(g.other());
            benches.add(g.engine());
        }
        Path samples = dir.resolve("samples.tsv");
        Files.writeString(samples, "round\tbenchmark\tsample\n", StandardCharsets.UTF_8);
        Map<Bench, double[]> got = new LinkedHashMap<>();
        for (Bench b : benches) got.put(b, new double[FORKS]);
        for (int round = 0; round < FORKS; round++) {
            for (Bench b : benches) {
                double s = fork(b);
                got.get(b)[round] = s;
                String row = String.format(Locale.ROOT, "%d\t%s\t%.3f%n", round + 1, b.label(), s);
                Files.writeString(samples, row, StandardCharsets.UTF_8, StandardOpenOption.APPEND);
                System.out.print(row);
            }
        }
        StringBuilder md = new StringBuilder();
        md.append("- JDK: ").append(System.getProperty("java.vm.name")).append(' ').append(System.getProperty("java.vm.version"))
                .append("\n- Processors: ").append(Runtime.getRuntime().availableProcessors())
                .append("\n- Forks per benchmark: ").append(FORKS).append(", alternating\n\n")
                .append("| Gate | Other side | Other: median (95% CI) | Engine: median (95% CI) | Needed | Ratio | Verdict |\n")
                .append("| --- | --- | --- | --- | --- | --- | --- |\n");
        boolean fails = false;
        for (Gate g : gates) {
            Verdict v = judge(g, Interval.of(got.get(g.engine())), g.other() == null ? null : Interval.of(got.get(g.other())));
            md.append(v.line()).append('\n');
            if (!v.holds() && !g.goal()) fails = true;
        }
        Files.writeString(dir.resolve("gates.md"), md, StandardCharsets.UTF_8);
        System.out.print(md);
        if (fails) System.exit(1);
    }
}
