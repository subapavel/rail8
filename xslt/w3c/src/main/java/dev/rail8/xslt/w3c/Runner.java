package dev.rail8.xslt.w3c;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs one candidate over one suite and writes the report: one line per case, {@code id}, {@link Verdict}, detail, sorted
 * by id; and beside it the counts per test set. A case runs on a thread of its own and fails when it has not ended after
 * {@code timeout}.
 *
 * <pre>
 *   Runner &lt;suite&gt; &lt;suite root&gt; &lt;candidate class&gt; &lt;report.tsv&gt; [timeout seconds, 60] [threads, the processors]
 * </pre>
 *
 * The candidate class has a public constructor without arguments. Exit code 0 once the report is written.
 */
public final class Runner {

    /** One case's line of the report. */
    public record Line(String id, Verdict verdict, String detail) { }

    private Runner() { }

    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.err.println("usage: Runner <qt3|xslt30|xsd> <suite root> <candidate class> <report.tsv> [timeout seconds] [threads]");
            System.exit(2);
        }
        Suite suite = Suite.of(args[0]);
        Catalog catalog = Catalog.read(suite, Path.of(args[1]));
        Candidate candidate = (Candidate) Class.forName(args[2]).getConstructor().newInstance();
        long timeout = args.length > 4 ? Long.parseLong(args[4]) : 60;
        int threads = args.length > 5 ? Integer.parseInt(args[5]) : Runtime.getRuntime().availableProcessors();
        long start = System.nanoTime();
        List<Line> lines = run(catalog, candidate, timeout, threads);
        Path report = Path.of(args[3]);
        write(report, candidate.name(), suite, lines);
        System.out.printf("%s on %s: %s in %d s; report %s%n", candidate.name(), suite.id(), totals(lines),
                TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start), report);
        // a case that never ended keeps its thread; it must not keep the JVM
        System.exit(0);
    }

    /** Every case of the catalog, on {@code threads} threads. */
    public static List<Line> run(Catalog catalog, Candidate candidate, long timeoutSeconds, int threads) throws InterruptedException {
        return run(catalog.cases(), candidate, timeoutSeconds, threads);
    }

    /** The cases {@code cases}, on {@code threads} threads. */
    public static List<Line> run(List<Catalog.Case> cases, Candidate candidate, long timeoutSeconds, int threads)
            throws InterruptedException {
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<List<Line>>> batches = new ArrayList<>();
            for (Catalog.Case c : cases) {
                batches.add(pool.submit(() -> List.of(one(c, candidate, timeoutSeconds))));
            }
            List<Line> lines = new ArrayList<>();
            for (Future<List<Line>> f : batches) {
                try {
                    lines.addAll(f.get());
                } catch (ExecutionException e) {
                    throw new IllegalStateException(e.getCause());
                }
            }
            lines.sort((a, b) -> a.id().compareTo(b.id()));
            return lines;
        } finally {
            pool.shutdownNow();
        }
    }

    /** One case: not applicable, not run, or the candidate's verdict, within {@code timeoutSeconds}. */
    public static Line one(Catalog.Case c, Candidate candidate, long timeoutSeconds) {
        Profile.Applies applies = Profile.applies(c.suite(), Profile.dependencies(c));
        if (applies instanceof Profile.Applies.No(Profile.Dependency d)) {
            return new Line(c.id(), Verdict.NOT_APPLICABLE, d.type() + " " + d.value() + (d.satisfied() ? "" : " satisfied=false"));
        }
        if (applies instanceof Profile.Applies.Undecided(Profile.Dependency d)) {
            return new Line(c.id(), Verdict.NOT_RUN, "the profile has no answer for " + d.type() + " " + d.value());
        }
        // a platform thread with a deep stack: the suites recurse deeply on purpose
        Line[] out = new Line[1];
        Thread worker = Thread.ofPlatform().daemon().stackSize(64L << 20).unstarted(() -> out[0] = verdict(c, candidate));
        worker.start();
        try {
            worker.join(TimeUnit.SECONDS.toMillis(timeoutSeconds));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (worker.isAlive()) {
            worker.interrupt();
            return new Line(c.id(), Verdict.FAIL, "not ended after " + timeoutSeconds + " s");
        }
        return out[0];
    }

    private static Line verdict(Catalog.Case c, Candidate candidate) {
        try {
            if (c.suite() == Suite.XSD) {
                Verdicts.Checked checked = Verdicts.xsd(c.element(), candidate.xsd(c));
                return new Line(c.id(), checked.verdict(), checked.detail());
            }
            Candidate.Outcome outcome = c.suite() == Suite.QT3 ? candidate.xpath(c) : candidate.xslt(c);
            Verdicts.Checked checked = Verdicts.check(Catalog.child(c.element(), "result")
                    .orElseThrow(() -> new Candidate.NotRun("the case has no result element")), outcome, c.setFile(), serialized(c));
            return new Line(c.id(), checked.verdict(), checked.detail());
        } catch (Candidate.NotRun e) {
            return new Line(c.id(), Verdict.NOT_RUN, e.getMessage());
        } catch (RuntimeException | StackOverflowError | OutOfMemoryError e) {
            return new Line(c.id(), Verdict.FAIL, "the candidate threw " + Verdicts.oneLine(e.toString()));
        }
    }

    /** Whether an XSLT case asks for its principal result serialized. */
    private static boolean serialized(Catalog.Case c) {
        if (c.suite() != Suite.XSLT30) return false;
        return Catalog.child(c.element(), "test").flatMap(t -> Catalog.child(t, "output"))
                .map(o -> "yes".equals(o.getAttribute("serialize"))).orElse(false);
    }

    /** Writes the report and, beside it as {@code <report>-sets.tsv}, the counts per test set. */
    public static void write(Path report, String candidate, Suite suite, List<Line> lines) {
        StringBuilder out = new StringBuilder("# candidate ").append(candidate).append("\n# suite ").append(suite.id()).append('\n');
        for (Line l : lines) out.append(l.id()).append('\t').append(l.verdict()).append('\t').append(clean(l.detail())).append('\n');
        Map<String, Map<Verdict, Integer>> sets = new TreeMap<>();
        for (Line l : lines) {
            String set = l.id().substring(0, l.id().indexOf('/'));
            sets.computeIfAbsent(set, s -> new EnumMap<>(Verdict.class)).merge(l.verdict(), 1, Integer::sum);
        }
        StringBuilder bySet = new StringBuilder("set\tapplicable\tpass\tfail\tnot_run\tnot_applicable\n");
        for (var e : sets.entrySet()) {
            Map<Verdict, Integer> n = e.getValue();
            int pass = n.getOrDefault(Verdict.PASS, 0);
            int fail = n.getOrDefault(Verdict.FAIL, 0);
            int notRun = n.getOrDefault(Verdict.NOT_RUN, 0);
            bySet.append(e.getKey()).append('\t').append(pass + fail + notRun).append('\t').append(pass).append('\t').append(fail)
                    .append('\t').append(notRun).append('\t').append(n.getOrDefault(Verdict.NOT_APPLICABLE, 0)).append('\n');
        }
        try {
            Files.createDirectories(report.toAbsolutePath().getParent());
            Files.writeString(report, out, StandardCharsets.UTF_8);
            Files.writeString(sets(report), bySet, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The counts per set beside {@code report}. */
    public static Path sets(Path report) {
        String name = report.getFileName().toString();
        return report.resolveSibling(name.replaceFirst("\\.tsv$", "") + "-sets.tsv");
    }

    /** The report's lines, its header lines left out. */
    public static List<Line> read(Path report) {
        try {
            List<Line> lines = new ArrayList<>();
            for (String s : Files.readAllLines(report, StandardCharsets.UTF_8)) {
                if (s.startsWith("#") || s.isBlank()) continue;
                String[] f = s.split("\t", 3);
                lines.add(new Line(f[0], Verdict.valueOf(f[1]), f.length > 2 ? f[2] : ""));
            }
            return lines;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String totals(List<Line> lines) {
        Map<Verdict, Integer> n = new EnumMap<>(Verdict.class);
        for (Line l : lines) n.merge(l.verdict(), 1, Integer::sum);
        return n.toString();
    }

    private static String clean(String detail) { return detail.replace('\t', ' ').replace('\n', ' ').replace('\r', ' '); }
}
