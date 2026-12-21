package dev.rail8.xslt.w3c;

import org.junit.jupiter.api.Test;

import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** The runners over small catalogs of each suite's shape, with the baselines as the candidates: Saxon-HE, and the JDK's validator for XSD. */
class RunnerTest {

    private static Map<String, Runner.Line> run(Suite suite, String dir) throws Exception {
        return run(suite, dir, new SaxonCandidate());
    }

    private static Map<String, Runner.Line> run(Suite suite, String dir, Candidate candidate) throws Exception {
        Catalog catalog = Catalog.read(suite, resource(dir));
        List<Runner.Line> lines = Runner.run(catalog, candidate, 30, 2);
        return lines.stream().collect(Collectors.toMap(Runner.Line::id, l -> l));
    }

    private static Path resource(String dir) throws URISyntaxException {
        return Path.of(RunnerTest.class.getResource("/" + dir).toURI());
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
    void theEngineRunsEachCaseAndItsAssertionsAndLeavesOutASchemaItCannotImport() throws Exception {
        Map<String, Runner.Line> lines = run(Suite.QT3, "qt3", new EngineCandidate());
        assertThat(lines.get("fixture/syntax").verdict()).as(lines.get("fixture/syntax").detail()).isEqualTo(Verdict.PASS);
        assertThat(lines.get("fixture/sum").verdict()).as(lines.get("fixture/sum").detail()).isEqualTo(Verdict.PASS);
        assertThat(lines.get("fixture/wrong").verdict()).isEqualTo(Verdict.FAIL);
        assertThat(lines.get("fixture/wrong").detail()).contains("assert-eq");
        assertThat(lines.get("fixture/error-any-of").verdict()).isEqualTo(Verdict.PASS);
        assertThat(lines.get("fixture/error-other-code").verdict()).isEqualTo(Verdict.FAIL);
        assertThat(lines.get("fixture/xml").verdict()).as(lines.get("fixture/xml").detail()).isEqualTo(Verdict.PASS);
        assertThat(lines.get("fixture/xquery-only").verdict()).isEqualTo(Verdict.NOT_APPLICABLE);
        assertThat(lines.get("fixture/undecided").verdict()).isEqualTo(Verdict.NOT_RUN);
        assertThat(lines.get("fixture/schema").verdict()).isEqualTo(Verdict.NOT_RUN);
    }

    @Test
    void theEngineRunsQt3CasesWithTheirDecimalFormatsCollationsAndCompatibilityMode() throws Exception {
        Map<String, Runner.Line> lines = run(Suite.QT3, "qt3", new EngineCandidate());
        for (String id : List.of("decimal-formats", "default-collation", "compatibility")) {
            assertThat(lines.get("fixture/" + id).verdict()).as(id + ": " + lines.get("fixture/" + id).detail()).isEqualTo(Verdict.PASS);
        }
        assertThat(lines.get("fixture/collation-missing").verdict()).isEqualTo(Verdict.NOT_RUN);
        assertThat(lines.get("fixture/collation-missing").detail()).contains("caseblind");
        for (String id : List.of("decimal-format-clash", "decimal-format-twice")) {
            assertThat(lines.get("fixture/" + id).verdict()).as(id).isEqualTo(Verdict.FAIL);
            assertThat(lines.get("fixture/" + id).detail()).as(id).startsWith("incapable: the engine cannot build the environment");
        }
    }

    @Test
    void theEngineRunsXsltCasesWithTheirOwnPackagesAndTheCatalogsDefaults() throws Exception {
        Map<String, Runner.Line> lines = run(Suite.XSLT30, "xslt30", new EngineCandidate());
        for (String id : List.of("package-a", "package-b", "string-value", "serialized-error", "serialized-nan",
                "serialized-utf16")) {
            assertThat(lines.get("fixture/" + id).verdict()).as(id + ": " + lines.get("fixture/" + id).detail()).isEqualTo(Verdict.PASS);
        }
    }

    @Test
    void xsdSchemaAndInstanceCasesAreCheckedAgainstTheValidityTheCaseExpects() throws Exception {
        Map<String, Runner.Line> lines = run(Suite.XSD, "xsd", new JdkXsdCandidate());
        assertThat(lines.get("fixture/order/schema").verdict()).as(lines.get("fixture/order/schema").detail()).isEqualTo(Verdict.PASS);
        assertThat(lines.get("fixture/order/good").verdict()).as("an instance against its group's schema").isEqualTo(Verdict.PASS);
        assertThat(lines.get("fixture/order/bad").verdict()).isEqualTo(Verdict.PASS);
        assertThat(lines.get("fixture/order/either").verdict()).as("either answer passes an indeterminate case").isEqualTo(Verdict.PASS);
        assertThat(lines.get("fixture/order/wrong").verdict()).isEqualTo(Verdict.FAIL);
        assertThat(lines.get("fixture/order/wrong").detail()).contains("invalid");
        assertThat(lines.get("fixture/broken/schema").verdict()).isEqualTo(Verdict.PASS);
        assertThat(lines.get("fixture/by-version/schema").verdict()).as("the 1.1 expectation").isEqualTo(Verdict.PASS);
        assertThat(lines.get("fixture/only-1.0/schema").verdict()).as("the engine runs as an XSD 1.1 processor").isEqualTo(Verdict.NOT_RUN);
        assertThat(lines.get("fixture/restricted-cta/schema").verdict()).isEqualTo(Verdict.NOT_APPLICABLE);
    }

    @Test
    void saxonHeValidatesNothing() throws Exception {
        assertThat(run(Suite.XSD, "xsd").get("fixture/order/schema").detail()).startsWith("incapable");
    }

    @Test
    void theEngineValidatesNothingYet() throws Exception {
        assertThat(run(Suite.XSD, "xsd", new EngineCandidate()).values()).extracting(Runner.Line::verdict)
                .doesNotContain(Verdict.PASS, Verdict.FAIL);
    }
}
