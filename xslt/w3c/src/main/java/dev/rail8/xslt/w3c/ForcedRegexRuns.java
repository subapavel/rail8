package dev.rail8.xslt.w3c;

import dev.rail8.xslt.regex.ForcedMatcher;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

/**
 * QT3's sets of the functions that read a regular expression, run once more for each matcher forced on every pattern
 * it can run: the VM alone, the linear matcher alone, and the automata wherever a pattern has them. Each forced run must
 * pass exactly the cases of those sets that the normal run passed; its report is written beside the normal one.
 *
 * <pre>
 *   ForcedRegexRuns &lt;suite root&gt; &lt;the normal run's report&gt; [timeout seconds, 60] [threads, the processors]
 * </pre>
 *
 * Exit code 0 when every forced run passes the same cases, 1 when one does not.
 */
public final class ForcedRegexRuns {

    private ForcedRegexRuns() { }

    /** The sets, by their names in the catalog. */
    static final List<String> SETS = List.of("fn-matches", "fn-matches.re", "fn-replace", "fn-tokenize", "fn-analyze-string");

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: ForcedRegexRuns <suite root> <the normal run's report> [timeout seconds] [threads]");
            System.exit(2);
        }
        Catalog catalog = Catalog.read(Suite.QT3, Path.of(args[0]));
        Path normal = Path.of(args[1]);
        long timeout = args.length > 2 ? Long.parseLong(args[2]) : 60;
        int threads = args.length > 3 ? Integer.parseInt(args[3]) : Runtime.getRuntime().availableProcessors();
        List<Catalog.Case> cases = catalog.cases().stream().filter(c -> SETS.contains(c.set())).toList();
        Set<String> passed = passes(Runner.read(normal));
        boolean same = true;
        for (String matcher : List.of("vm", "linear", "dfa")) {
            long start = System.nanoTime();
            ForcedMatcher.force(matcher);
            List<Runner.Line> lines;
            try {
                lines = Runner.run(cases, new EngineCandidate(), timeout, threads);
            } finally {
                ForcedMatcher.force("auto");
            }
            Path report = normal.resolveSibling(normal.getFileName().toString().replaceFirst("\\.tsv$", "") + "-forced-" + matcher + ".tsv");
            Runner.write(report, "rail8, " + matcher + " forced", Suite.QT3, lines);
            Set<String> got = passes(lines);
            Set<String> lost = new TreeSet<>(passed);
            lost.removeAll(got);
            Set<String> gained = new TreeSet<>(got);
            gained.removeAll(passed);
            System.out.printf("%s forced: %d of %d cases pass in %d s; report %s%n", matcher, got.size(), cases.size(),
                    TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start), report);
            for (String id : lost) System.out.println("  passes only in the normal run: " + id);
            for (String id : gained) System.out.println("  passes only with " + matcher + " forced: " + id);
            same &= lost.isEmpty() && gained.isEmpty();
        }
        // a case that never ended keeps its thread; it must not keep the JVM
        System.exit(same ? 0 : 1);
    }

    /** The ids of the cases of {@link #SETS} that passed. */
    private static Set<String> passes(List<Runner.Line> lines) {
        Set<String> out = new TreeSet<>();
        for (Runner.Line l : lines) {
            if (l.verdict() == Verdict.PASS && SETS.contains(l.id().substring(0, l.id().indexOf('/')))) out.add(l.id());
        }
        return out;
    }
}
