package dev.rail8.xslt.bench;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** The reports the bench writes are in the repository, and say what they measured and what they did not. */
class ReportsTest {

    private static final Path BENCH = Path.of(System.getProperty("xslt.root", "..")).resolve("bench");

    @Test
    void theProfileOfTodaysStepExistsWithItsPhasesAndHotMethods() throws IOException {
        Path profile = BENCH.resolve("PROFILE.md");
        assertThat(profile).exists();
        String text = Files.readString(profile);
        assertThat(text).contains("## Machine", "## Phases", "## Hot methods", "## Not measured");
        for (String phase : List.of("parse", "transform", "serialize", "step")) {
            assertThat(text).as("phase %s", phase).containsPattern(Pattern.compile("^\\| " + phase + " \\|", Pattern.MULTILINE));
        }
    }

    @Test
    void theBaselinesCoverEveryScenarioWithANumberOrTheReasonThereIsNone() throws IOException {
        Path baselines = BENCH.resolve("BASELINES.md");
        assertThat(baselines).exists();
        String text = Files.readString(baselines);
        assertThat(text).contains("## Machine", "## Not measured");
        for (int s = 1; s <= 10; s++) {
            assertThat(text).as("S%d", s).containsPattern(Pattern.compile("^\\| S" + s + "\\b", Pattern.MULTILINE));
        }
        assertThat(text).as("S8's three shapes, with their throughput and peak heap").contains("### Throughput and peak heap of S3 and S8",
                "| `StepBench.s8Accumulator` |", "| `StepBench.s8Iterate` |", "| `StepBench.s8Fork` |");
        List<String> rows = Files.readAllLines(BENCH.resolve("baselines.tsv"));
        assertThat(rows.getFirst()).isEqualTo(String.join("\t", Reports.COLUMNS));
        assertThat(rows).hasSizeGreaterThan(1);
    }
}
