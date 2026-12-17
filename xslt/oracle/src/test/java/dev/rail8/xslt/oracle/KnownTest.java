package dev.rail8.xslt.oracle;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The list of known divergences only shrinks: a new divergence, a fixed one still listed and an ownerless row fail. */
class KnownTest {

    static final Set<String> HEADINGS = Set.of("A run limit ends the run, with an error of its own");

    static Oracle.Report report(List<String> ids, String... diverging) {
        List<Oracle.Divergence> d = java.util.Arrays.stream(diverging)
                .map(id -> new Oracle.Divergence(id, "1", "1", new Outcome.Raised("a"), new Outcome.Raised("b"))).toList();
        return new Oracle.Report(ids, ids.size() - diverging.length, Map.of(), d);
    }

    @Test
    void everyDivergenceListedAndStillDivergingIsClean() {
        Known k = Known.parse("""
                # id\towner\tnote
                fuzz-v1/3\t#1152\tidiv of a double

                x.yaml#.xpath on a.xml\tDEVIATIONS.md: A run limit ends the run, with an error of its own\ta limit
                """);
        assertThat(k.problems(report(List.of("fuzz-v1/3", "x.yaml#.xpath on a.xml", "fuzz-v1/4"), "fuzz-v1/3",
                "x.yaml#.xpath on a.xml"), HEADINGS)).isEmpty();
    }

    @Test
    void aNewDivergenceFails() {
        assertThat(Known.parse("").problems(report(List.of("fuzz-v1/3"), "fuzz-v1/3"), HEADINGS))
                .singleElement().asString().startsWith("a new divergence, fuzz-v1/3: 1");
    }

    @Test
    void aListedCaseThatAgreesNowFailsUntilItsRowIsRemoved() {
        Known k = Known.parse("fuzz-v1/3\t#1152\tidiv\n");
        assertThat(k.problems(report(List.of("fuzz-v1/3")), HEADINGS)).singleElement().asString().contains("no longer diverges");
        assertThat(k.problems(report(List.of("fuzz-v1/4")), HEADINGS)).singleElement().asString().contains("was not run");
    }

    @Test
    void aRowMustNameAnIssueASectionOfTheDeviationsOrAClauseOfTheSpecifications() {
        Known k = Known.parse("""
                fuzz-v1/3\tsomeone\tx
                fuzz-v1/4\tDEVIATIONS.md: No such section\ty
                fuzz-v1/5\tXPath 3.1\tz
                fuzz-v1/6\tXPath 3.1 §2.3.4\tboth conform
                fuzz-v1/7\tF&O 3.1 §14.4.2\tSaxon-HE departs
                fuzz-v1/8\tXSLT 3.0 §3.5.2\tboth conform
                """);
        List<String> all = List.of("fuzz-v1/3", "fuzz-v1/4", "fuzz-v1/5", "fuzz-v1/6", "fuzz-v1/7", "fuzz-v1/8");
        assertThat(k.problems(report(all, all.toArray(String[]::new)), HEADINGS))
                .hasSize(3).allSatisfy(p -> assertThat(p).contains("names no issue, no section of DEVIATIONS.md and no clause"))
                .noneMatch(p -> p.contains("fuzz-v1/6") || p.contains("fuzz-v1/7") || p.contains("fuzz-v1/8"));
    }

    @Test
    void aMalformedListIsRefused() {
        assertThatThrownBy(() -> Known.parse("fuzz-v1/3\t#1\n")).hasMessageContaining("line 1");
        assertThatThrownBy(() -> Known.parse("a\t#1\tx\na\t#2\ty\n")).hasMessageContaining("listed twice");
    }
}
