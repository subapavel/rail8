package dev.rail8.xslt.w3c;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The engine's pass lists in {@code ratchet/}, one per suite ({@code <suite>.txt}): the ids of the cases the engine passes,
 * sorted, under one header line naming the suite and the commit it was pinned at. A list may only grow.
 *
 * <pre>
 *   Ratchet check &lt;ratchet dir&gt; &lt;report dir&gt;   exit 1 when a listed case is not PASS in its suite's report (a dropped pass)
 *   Ratchet regen &lt;ratchet dir&gt; &lt;report dir&gt;   the check, then each list rewritten as every case its report passes
 *   Ratchet baseline &lt;ratchet dir&gt; &lt;report dir&gt; &lt;name&gt;   baseline-&lt;name&gt;.tsv from the reports' counts per set
 * </pre>
 *
 * The reports are {@code <report dir>/<suite>.tsv}, as {@link Runner} writes them. A suite whose pass list is empty needs
 * no report; one whose list holds a case does. The suites and their commits are {@code ratchet/suites.tsv}'s; a list
 * written at another commit fails the check until regen rewrites it. Regen at a new commit still refuses a listed case
 * that the report holds and does not pass; a listed case the new commit no longer has is let go.
 */
public final class Ratchet {

    private Ratchet() { }

    public static void main(String[] args) {
        if (args.length < 3 || !(args[0].equals("check") || args[0].equals("regen") || args[0].equals("baseline") && args.length == 4)) {
            System.err.println("usage: Ratchet check|regen <ratchet dir> <report dir> | Ratchet baseline <ratchet dir> <report dir> <name>");
            System.exit(2);
        }
        Path ratchet = Path.of(args[1]);
        Path reports = Path.of(args[2]);
        int code = switch (args[0]) {
            case "check" -> check(ratchet, reports, System.out).isEmpty() ? 0 : 1;
            case "regen" -> regen(ratchet, reports, System.out) ? 0 : 1;
            default -> {
                baseline(ratchet, reports, args[3]);
                yield 0;
            }
        };
        System.exit(code);
    }

    /** The problems of every pass list against its report, each printed; empty when every listed case passes. */
    public static List<String> check(Path ratchet, Path reports, PrintStream out) {
        return problems(ratchet, reports, out, false);
    }

    /** The check; with {@code repin}, a list of another commit of its suite is checked against the report, not refused. */
    private static List<String> problems(Path ratchet, Path reports, PrintStream out, boolean repin) {
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, String> suite : suites(ratchet).entrySet()) {
            String id = suite.getKey();
            Path list = ratchet.resolve(id + ".txt");
            if (!Files.exists(list)) {
                problems.add(id + ": no pass list " + list);
                continue;
            }
            List<String> lines = lines(list);
            String header = header(id, suite.getValue());
            boolean repinned = !lines.isEmpty() && !lines.getFirst().equals(header);
            if (lines.isEmpty() || repinned && !(repin && lines.getFirst().startsWith("# suite " + id + " "))) {
                problems.add(id + ": the pass list's first line is not \"" + header + "\": regenerate it at the pinned commit");
                continue;
            }
            Set<String> listed = new TreeSet<>(lines.subList(1, lines.size()));
            Path report = reports.resolve(id + ".tsv");
            if (!Files.exists(report)) {
                if (!listed.isEmpty()) problems.add(id + ": " + listed.size() + " cases listed and no report " + report);
                else out.println(id + ": 0 cases listed, no report");
                continue;
            }
            Set<String> passed = passed(report);
            Set<String> present = new TreeSet<>();
            for (Runner.Line l : Runner.read(report)) present.add(l.id());
            int dropped = 0;
            for (String c : listed) {
                if (!passed.contains(c) && !(repinned && !present.contains(c))) {
                    problems.add(id + ": dropped pass " + c);
                    dropped++;
                }
            }
            out.println(id + ": " + listed.size() + " cases listed, " + dropped + " dropped, " + passed.size() + " passed");
        }
        problems.forEach(p -> out.println("FAIL " + p));
        return problems;
    }

    /**
     * {@link #check}, then, when it found nothing, each pass list rewritten from its report under the pinned commit's
     * header. A list of another commit is checked only for the cases its report still holds.
     */
    public static boolean regen(Path ratchet, Path reports, PrintStream out) {
        if (!problems(ratchet, reports, out, true).isEmpty()) {
            out.println("regen refused: a dropped pass is never written");
            return false;
        }
        for (Map.Entry<String, String> suite : suites(ratchet).entrySet()) {
            Path report = reports.resolve(suite.getKey() + ".tsv");
            if (!Files.exists(report)) continue;
            StringBuilder s = new StringBuilder(header(suite.getKey(), suite.getValue())).append('\n');
            for (String c : passed(report)) s.append(c).append('\n');
            write(ratchet.resolve(suite.getKey() + ".txt"), s.toString());
        }
        return true;
    }

    /**
     * Writes {@code baseline-<name>.tsv}: suite, set, applicable, pass, from the counts per set of each suite the report
     * directory holds; a baseline candidate need not run every suite.
     */
    public static void baseline(Path ratchet, Path reports, String name) {
        StringBuilder s = new StringBuilder("suite\tset\tapplicable\tpass\n");
        for (String suite : suites(ratchet).keySet()) {
            Path sets = Runner.sets(reports.resolve(suite + ".tsv"));
            if (!Files.exists(sets)) continue;
            for (String line : lines(sets).subList(1, lines(sets).size())) {
                String[] f = line.split("\t");
                if (f[1].equals("0")) continue;
                s.append(suite).append('\t').append(f[0]).append('\t').append(f[1]).append('\t').append(f[2]).append('\n');
            }
        }
        write(ratchet.resolve("baseline-" + name + ".tsv"), s.toString());
    }

    /** The suites of {@code suites.tsv} and their commits, in its order. */
    static Map<String, String> suites(Path ratchet) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : lines(ratchet.resolve("suites.tsv"))) {
            if (line.startsWith("#") || line.isBlank()) continue;
            String[] f = line.split("\t");
            out.put(f[0], f[2]);
        }
        return out;
    }

    static String header(String suite, String commit) { return "# suite " + suite + " " + commit; }

    private static Set<String> passed(Path report) {
        Set<String> passed = new TreeSet<>();
        for (Runner.Line l : Runner.read(report)) if (l.verdict() == Verdict.PASS) passed.add(l.id());
        return passed;
    }

    private static List<String> lines(Path file) {
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(Path file, String content) {
        try {
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
