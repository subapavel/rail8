package dev.rail8.xslt.w3c;

import org.junit.jupiter.api.Test;

import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** The runners over small catalogs of each suite's shape, with Saxon-HE as the candidate. */
class RunnerTest {

    private static Map<String, Runner.Line> run(Suite suite, String dir) throws Exception {
        Catalog catalog = Catalog.read(suite, resource(dir));
        List<Runner.Line> lines = Runner.run(catalog, new SaxonCandidate(), 30, 2);
        return lines.stream().collect(Collectors.toMap(Runner.Line::id, l -> l));
    }

    private static Path resource(String dir) throws URISyntaxException {
        return Path.of(RunnerTest.class.getResource("/" + dir + "/catalog.xml").toURI()).getParent();
    }

    @Test
    void qt3CasesPassFailOrAreLeftOutAsTheirResultsAndDependenciesSay() throws Exception {
        Map<String, Runner.Line> lines = run(Suite.QT3, "qt3");
        assertThat(lines.get("fixture/sum").verdict()).as("an environment's source as the context item").isEqualTo(Verdict.PASS);
        assertThat(lines.get("fixture/wrong").verdict()).isEqualTo(Verdict.FAIL);
        assertThat(lines.get("fixture/wrong").detail()).contains("assert-eq");
        assertThat(lines.get("fixture/error-any-of").verdict()).as("any code the case permits").isEqualTo(Verdict.PASS);
        assertThat(lines.get("fixture/error-other-code").verdict()).isEqualTo(Verdict.FAIL);
        assertThat(lines.get("fixture/xquery-only").verdict()).isEqualTo(Verdict.NOT_APPLICABLE);
        assertThat(lines.get("fixture/undecided").verdict()).isEqualTo(Verdict.NOT_RUN);
        assertThat(lines.get("fixture/undecided").detail()).contains("no-such-feature");
        assertThat(lines.get("fixture/xml").verdict()).isEqualTo(Verdict.PASS);
        assertThat(lines.get("fixture/schema").verdict()).as("Saxon-HE is not schema-aware").isEqualTo(Verdict.FAIL);
        assertThat(lines.get("fixture/schema").detail()).startsWith("incapable");
    }

    @Test
    void xsltCasesRunWithTheirParamsInitialTemplatesMessagesAndResultDocuments() throws Exception {
        Map<String, Runner.Line> lines = run(Suite.XSLT30, "xslt30");
        assertThat(lines.get("fixture/apply").verdict()).as(lines.get("fixture/apply").detail()).isEqualTo(Verdict.PASS);
        assertThat(lines.get("fixture/main").verdict()).as(lines.get("fixture/main").detail()).isEqualTo(Verdict.PASS);
        assertThat(lines.get("fixture/error").verdict()).isEqualTo(Verdict.PASS);
        assertThat(lines.get("fixture/schema-aware").verdict()).isEqualTo(Verdict.FAIL);
        assertThat(lines.get("fixture/xslt20-only").verdict()).isEqualTo(Verdict.NOT_APPLICABLE);
    }

    @Test
    void theEngineRunsNoCaseYet() throws Exception {
        Catalog catalog = Catalog.read(Suite.QT3, resource("qt3"));
        List<Runner.Line> lines = Runner.run(catalog, new EngineCandidate(), 30, 1);
        assertThat(lines).extracting(Runner.Line::verdict).doesNotContain(Verdict.PASS, Verdict.FAIL);
    }
}
