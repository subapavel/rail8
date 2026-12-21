package dev.rail8.xslt.oracle;

import dev.rail8.xslt.EngineSide;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The oracle over the repository: every stylesheet and expression of it, the fuzzer's expressions of the seeds below
 * {@code oracle.fuzz} (2 000 unless the property says otherwise), the date and time fuzzer's of the seeds below
 * {@code oracle.dates} (2 000 likewise) and the oracle's own cases for the functions on JSON and for numbering, run on
 * the engine and on Saxon-HE. It fails on a divergence {@code known.tsv} does not list, and on a row of it whose case no
 * longer diverges.
 * Every divergence, listed or not, is written to {@code target/oracle/divergences.txt}, with what the run counted.
 */
class RepositoryTest {

    static final long FUZZ = Long.getLong("oracle.fuzz", 2_000);
    static final long DATES = Long.getLong("oracle.dates", 2_000);

    @Test
    void theEngineAgreesWithSaxonOnTheRepositoryAndTheFuzzerExceptForTheListedDivergences() throws IOException {
        Path xslt = Path.of(System.getProperty("xslt.root", ".."));
        Path root = xslt.getParent();
        Path work = Path.of("target", "oracle");
        EngineSide engine = new EngineSide();
        SaxonSide saxon = new SaxonSide();

        Oracle.Report corpus = Oracle.cases(Corpus.of(root, work.resolve("corpus")), engine, saxon);
        Oracle.Report fuzz = Oracle.fuzz(0, FUZZ, engine, saxon);
        Oracle.Report dates = Oracle.cases(Dates.cases(0, DATES, Gen.DOCUMENT), engine, saxon);
        Oracle.Report json = Oracle.cases(JsonCases.cases(), engine, saxon);
        Oracle.Report numbering = Oracle.cases(NumberingCases.cases(work.resolve("numbering")), engine, saxon);
        Oracle.Report all = corpus.plus(fuzz).plus(dates).plus(json).plus(numbering);

        StringBuilder out = new StringBuilder();
        out.append("repository: ").append(corpus.ids().size()).append(" cases, ").append(corpus.same()).append(" agree, ")
                .append(corpus.divergences().size()).append(" diverge, ").append(corpus.notCompared()).append(" not compared\n");
        out.append("fuzzer: ").append(fuzz.ids().size()).append(" cases, ").append(fuzz.same()).append(" agree, ")
                .append(fuzz.divergences().size()).append(" diverge, ").append(fuzz.notCompared()).append(" not compared\n");
        out.append("dates: ").append(dates.ids().size()).append(" cases, ").append(dates.same()).append(" agree, ")
                .append(dates.divergences().size()).append(" diverge, ").append(dates.notCompared()).append(" not compared\n");
        out.append("json: ").append(json.ids().size()).append(" cases, ").append(json.same()).append(" agree, ")
                .append(json.divergences().size()).append(" diverge, ").append(json.notCompared()).append(" not compared\n");
        out.append("numbering: ").append(numbering.ids().size()).append(" cases, ").append(numbering.same()).append(" agree, ")
                .append(numbering.divergences().size()).append(" diverge, ").append(numbering.notCompared()).append(" not compared\n");
        for (Map.Entry<String, Integer> e : all.cannot().entrySet()) {
            out.append("  not compared ").append(e.getValue()).append(": ").append(e.getKey()).append('\n');
        }
        for (Oracle.Divergence d : all.divergences()) {
            out.append("\n").append(d.id()).append("\n  case:   ").append(d.source().replace("\n", " "))
                    .append("\n  shrunk: ").append(d.shrunk().replace("\n", " "))
                    .append("\n  rail8:  ").append(Known.show(d.first()).replace("\n", " | "))
                    .append("\n  saxon:  ").append(Known.show(d.second()).replace("\n", " | ")).append('\n');
        }
        Files.createDirectories(work);
        Files.writeString(work.resolve("divergences.txt"), out, StandardCharsets.UTF_8);
        System.out.print(out.substring(0, out.indexOf("\n", out.indexOf("numbering:")) + 1));

        List<String> problems = Known.read(xslt.resolve("oracle/known.tsv")).problems(all, Known.headings(xslt.resolve("DEVIATIONS.md")));
        assertThat(problems).as("see target/oracle/divergences.txt").isEmpty();
    }
}
