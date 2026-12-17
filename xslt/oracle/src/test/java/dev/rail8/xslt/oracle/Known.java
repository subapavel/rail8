package dev.rail8.xslt.oracle;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The divergences known on {@code main}, one row each: the case's id, its owner, and a note for people. The owner is the
 * issue whose step fixes the engine ({@code #123}), or the heading of the section of {@code DEVIATIONS.md} that says why
 * the engine differs on purpose ({@code DEVIATIONS.md: <heading>}), or the clause of XPath 3.1, of its functions and
 * operators or of XSLT 3.0 that lets both answers stand or that Saxon-HE departs from ({@code XPath 3.1 §2.3.4},
 * {@code F&O 3.1 §14.4.2}, {@code XSLT 3.0 §3.5.2});
 * the note says which of the two. The list may only shrink: a divergence not on it
 * fails the oracle, and so does a row whose case no longer diverges, until the row is removed.
 *
 * <p>The file is UTF-8 text: one row per line, its three fields separated by tabs; blank lines and lines starting with
 * {@code #} are comments.
 */
final class Known {

    private static final Pattern ISSUE = Pattern.compile("#[1-9][0-9]*");
    private static final String DEVIATION = "DEVIATIONS.md: ";
    private static final Pattern CLAUSE = Pattern.compile("((XPath|F&O) 3\\.1|XSLT 3\\.0) §[1-9][0-9]*(\\.[1-9][0-9]*)*");

    /** A row: the case it names, the owner of the divergence, a note. */
    record Row(String id, String owner, String note) { }

    private final Map<String, Row> rows;

    private Known(Map<String, Row> rows) { this.rows = rows; }

    static Known read(Path file) {
        try {
            return parse(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Known parse(String text) {
        Map<String, Row> rows = new LinkedHashMap<>();
        int line = 0;
        for (String l : text.split("\n", -1)) {
            line++;
            if (l.isBlank() || l.startsWith("#")) continue;
            String[] f = l.split("\t", -1);
            if (f.length != 3) throw new IllegalArgumentException("line " + line + ": not three tab-separated fields: " + l);
            if (rows.put(f[0], new Row(f[0], f[1], f[2])) != null) {
                throw new IllegalArgumentException("line " + line + ": the case " + f[0] + " is listed twice");
            }
        }
        return new Known(rows);
    }

    /**
     * What is wrong with {@code report} measured against the list, each problem a sentence; none when every divergence is
     * listed and every row's case was run and still diverges. {@code headings} are the section headings of
     * {@code DEVIATIONS.md}.
     */
    List<String> problems(Oracle.Report report, Set<String> headings) {
        List<String> problems = new ArrayList<>();
        Set<String> diverged = new HashSet<>();
        for (Oracle.Divergence d : report.divergences()) {
            diverged.add(d.id());
            if (!rows.containsKey(d.id())) {
                problems.add("a new divergence, " + d.id() + ": " + oneLine(d.shrunk()) + "\n  first:  " + oneLine(show(d.first()))
                        + "\n  second: " + oneLine(show(d.second())));
            }
        }
        Set<String> run = new HashSet<>(report.ids());
        for (Row r : rows.values()) {
            if (!run.contains(r.id())) problems.add("the listed case " + r.id() + " was not run: remove its row");
            else if (!diverged.contains(r.id())) problems.add("the listed case " + r.id() + " no longer diverges: remove its row");
            if (!ISSUE.matcher(r.owner()).matches() && !CLAUSE.matcher(r.owner()).matches()
                    && !(r.owner().startsWith(DEVIATION) && headings.contains(r.owner().substring(DEVIATION.length())))) {
                problems.add("the row of " + r.id() + " names no issue, no section of DEVIATIONS.md and no clause: " + r.owner());
            }
        }
        return problems;
    }

    /** The section headings of a Markdown file: the text of each line that starts with {@code #}. */
    static Set<String> headings(Path markdown) {
        Set<String> out = new HashSet<>();
        try {
            for (String l : Files.readAllLines(markdown, StandardCharsets.UTF_8)) {
                if (l.startsWith("#")) out.add(l.replaceFirst("^#+\\s*", "").strip());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    static String show(Outcome o) {
        return switch (o) {
            case Outcome.Value(String text) -> text;
            case Outcome.Raised(String code) -> "error " + code;
            case Outcome.Cannot(String why) -> "cannot: " + why;
        };
    }

    private static String oneLine(String s) {
        String t = s.replace("\n", " | ");
        return t.length() > 600 ? t.substring(0, 600) + "…" : t;
    }
}
