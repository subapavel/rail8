package dev.rail8.xslt.w3c;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The pass lists may only grow: a listed case that no longer passes fails the check, and regen refuses to drop it. */
class RatchetTest {

    @TempDir Path dir;
    Path ratchet;
    Path reports;
    final PrintStream out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);

    @BeforeEach
    void suites() throws IOException {
        ratchet = Files.createDirectories(dir.resolve("ratchet"));
        reports = Files.createDirectories(dir.resolve("reports"));
        Files.writeString(ratchet.resolve("suites.tsv"), "# name, repository, commit\nqt3\thttps://example.invalid/qt3\tc1\n");
    }

    private void list(String... ids) throws IOException {
        Files.writeString(ratchet.resolve("qt3.txt"), "# suite qt3 c1\n" + String.join("", List.of(ids).stream().map(i -> i + "\n").toList()));
    }

    private void report(String... lines) throws IOException {
        Files.writeString(reports.resolve("qt3.tsv"), "# candidate rail8\n" + String.join("\n", lines) + "\n");
    }

    @Test
    void aDroppedPassFailsTheCheck() throws IOException {
        list("set/a", "set/b");
        report("set/a\tPASS\t", "set/b\tFAIL\tassert-eq 3", "set/c\tPASS\t");
        assertThat(Ratchet.check(ratchet, reports, out)).containsExactly("qt3: dropped pass set/b");
    }

    @Test
    void aListedCaseMissingFromTheReportIsADroppedPass() throws IOException {
        list("set/a");
        report("set/c\tPASS\t");
        assertThat(Ratchet.check(ratchet, reports, out)).containsExactly("qt3: dropped pass set/a");
    }

    @Test
    void everyListedCaseStillPassing() throws IOException {
        list("set/a");
        report("set/a\tPASS\t", "set/b\tNOT_RUN\tno engine");
        assertThat(Ratchet.check(ratchet, reports, out)).isEmpty();
    }

    @Test
    void aListNeedsItsReportOnceItHoldsACase() throws IOException {
        list();
        assertThat(Ratchet.check(ratchet, reports, out)).isEmpty();
        list("set/a");
        assertThat(Ratchet.check(ratchet, reports, out)).singleElement().asString().contains("no report");
    }

    @Test
    void aListOfAnotherCommitFailsUntilRegenerated() throws IOException {
        Files.writeString(ratchet.resolve("qt3.txt"), "# suite qt3 c0\n");
        report("set/a\tPASS\t");
        assertThat(Ratchet.check(ratchet, reports, out)).singleElement().asString().contains("regenerate");
    }

    @Test
    void regenGrowsTheListAndNeverDrops() throws IOException {
        list("set/a");
        report("set/a\tPASS\t", "set/b\tPASS\t", "set/c\tFAIL\t");
        assertThat(Ratchet.regen(ratchet, reports, out)).isTrue();
        assertThat(Files.readAllLines(ratchet.resolve("qt3.txt"))).containsExactly("# suite qt3 c1", "set/a", "set/b");

        report("set/b\tPASS\t");
        assertThat(Ratchet.regen(ratchet, reports, out)).isFalse();
        assertThat(Files.readAllLines(ratchet.resolve("qt3.txt"))).containsExactly("# suite qt3 c1", "set/a", "set/b");
    }

    @Test
    void regenRewritesAListOfAnotherCommitAndStillRefusesADrop() throws IOException {
        Files.writeString(ratchet.resolve("qt3.txt"), "# suite qt3 c0\nset/a\nset/gone\n");
        report("set/a\tPASS\t", "set/b\tPASS\t");
        assertThat(Ratchet.regen(ratchet, reports, out)).as("a case the new commit no longer has is let go").isTrue();
        assertThat(Files.readAllLines(ratchet.resolve("qt3.txt"))).containsExactly("# suite qt3 c1", "set/a", "set/b");

        Files.writeString(ratchet.resolve("qt3.txt"), "# suite qt3 c0\nset/a\n");
        report("set/a\tFAIL\t", "set/b\tPASS\t");
        assertThat(Ratchet.regen(ratchet, reports, out)).isFalse();
        assertThat(Files.readAllLines(ratchet.resolve("qt3.txt"))).containsExactly("# suite qt3 c0", "set/a");
    }

    @Test
    void theBaselineCountsApplicableAndPassedCasesPerSet() throws IOException {
        Runner.write(reports.resolve("qt3.tsv"), "Saxon-HE", Suite.QT3, List.of(
                new Runner.Line("s1/a", Verdict.PASS, ""), new Runner.Line("s1/b", Verdict.FAIL, "x"),
                new Runner.Line("s1/c", Verdict.NOT_APPLICABLE, "spec"), new Runner.Line("s2/a", Verdict.NOT_APPLICABLE, "spec")));
        Ratchet.baseline(ratchet, reports, "saxon-he");
        assertThat(Files.readAllLines(ratchet.resolve("baseline-saxon-he.tsv"))).containsExactly("suite\tset\tapplicable\tpass", "qt3\ts1\t2\t1");
    }
}
