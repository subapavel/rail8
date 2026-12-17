package dev.rail8.xslt.oracle;

import dev.rail8.xslt.EngineSide;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The oracle catches a divergence seeded into a side, in the fuzzer's expressions and in the repository's cases. */
class OracleTest {

    static final Side ENGINE = new EngineSide();
    static final Side SAXON = new SaxonSide();
    static final byte[] DOC = "<a><b>1</b><b>2</b></a>".getBytes(StandardCharsets.UTF_8);

    @Test
    void aDivergenceSeededIntoTheEngineIsCaughtByTheFuzzerAndShrunkToTheFaultyOperator() {
        Oracle.Report r = Oracle.fuzz(0, 300, new Seeded(ENGINE, " idiv ", " div "), ENGINE);
        assertThat(r.divergences()).isNotEmpty();
        assertThat(r.divergences()).allSatisfy(d -> {
            assertThat(d.source()).contains(" idiv ");
            assertThat(d.shrunk()).contains(" idiv ");
            assertThat(d.shrunk().length()).isLessThanOrEqualTo(d.source().length());
        });
        assertThat(r.divergences()).anySatisfy(d -> assertThat(d.shrunk().length()).isLessThan(40));
    }

    @Test
    void aDivergenceSeededIntoSaxonIsCaughtByTheFuzzer() {
        Oracle.Report r = Oracle.fuzz(0, 300, new Seeded(SAXON, " mod ", " div "), SAXON);
        assertThat(r.divergences()).isNotEmpty().allSatisfy(d -> assertThat(d.shrunk()).contains(" mod "));
    }

    @Test
    void aSideNeverDivergesFromItself() {
        assertThat(Oracle.fuzz(0, 300, ENGINE, ENGINE).divergences()).isEmpty();
        assertThat(Oracle.fuzz(0, 300, SAXON, SAXON).divergences()).isEmpty();
    }

    @Test
    void theFuzzerComparesTheEngineWithSaxonOnMostOfItsExpressions() {
        Oracle.Report r = Oracle.fuzz(0, 300, ENGINE, SAXON);
        assertThat(r.ids()).hasSize(300);
        assertThat(r.same()).isGreaterThan(150);
    }

    @Test
    void aCaseOfTheRepositoryWithASeededDivergenceIsCaught() {
        List<Case> cases = List.of(Case.xpath("flow.yaml#.xpath on a.xml", "count(/a/b) * 3", Map.of(), DOC));
        assertThat(Oracle.cases(cases, ENGINE, SAXON).divergences()).isEmpty();
        Oracle.Report r = Oracle.cases(cases, new Seeded(ENGINE, " * ", " + "), SAXON);
        assertThat(r.divergences()).singleElement().satisfies(d -> {
            assertThat(d.id()).isEqualTo("flow.yaml#.xpath on a.xml");
            assertThat(Known.show(d.first())).contains("xs:integer \"5\"");
            assertThat(Known.show(d.second())).contains("xs:integer \"6\"");
        });
    }

    @Test
    void theSameErrorAgreesAndAnotherCodeDiverges() {
        List<Case> division = List.of(Case.xpath("d", "1 idiv count(/a/c)", Map.of(), DOC));
        assertThat(Oracle.cases(division, ENGINE, SAXON).same()).isEqualTo(1);
        assertThat(ENGINE.xpath("1 idiv count(/a/c)", Map.of(), DOC))
                .isEqualTo(new Outcome.Raised("Q{http://www.w3.org/2005/xqt-errors}FOAR0001"));
        List<Case> parse = List.of(Case.xpath("p", "1 +", Map.of(), DOC));
        assertThat(Oracle.cases(parse, ENGINE, SAXON).same()).isEqualTo(1);
        Side other = new Seeded(ENGINE, "1 +", "1 idiv 0");
        assertThat(Oracle.cases(parse, other, SAXON).divergences()).singleElement()
                .satisfies(d -> assertThat(d.first()).isEqualTo(new Outcome.Raised("Q{http://www.w3.org/2005/xqt-errors}FOAR0001")));
    }

    @Test
    void aCaseASideCannotRunIsCountedNotCompared() {
        List<Case> stylesheet = List.of(Case.xslt("s on a.xml", Path.of("src/test/resources/identity.xsl"), DOC));
        Side cannot = new Side() {
            @Override public String name() { return "cannot"; }

            @Override public Outcome xpath(String text, Map<String, String> namespaces, byte[] context) { return new Outcome.Cannot("no"); }

            @Override public Outcome xslt(Path principal, byte[] input) { return new Outcome.Cannot("no"); }
        };
        Oracle.Report r = Oracle.cases(stylesheet, cannot, SAXON);
        assertThat(r.divergences()).isEmpty();
        assertThat(r.same()).isZero();
        assertThat(r.notCompared()).isEqualTo(1);
    }

    @Test
    void theEffectiveBooleanValueOfAMapIsTheSameErrorOnBothSides() {
        // Saxon-HE 12.5 raises it with no code; XPath gives FORG0006
        Outcome saxon = SAXON.xpath("map{}", Map.of(), DOC);
        assertThat(saxon).isEqualTo(ENGINE.xpath("map{}", Map.of(), DOC));
        assertThat(((Outcome.Value) saxon).text()).contains("truth error Q{http://www.w3.org/2005/xqt-errors}FORG0006");
    }

    @Test
    void aStylesheetsSerializedBytesAreItsOutcome() {
        Outcome o = SAXON.xslt(Path.of("src/test/resources/identity.xsl"), DOC);
        assertThat(o).isEqualTo(new Outcome.Value("<a><b>1</b><b>2</b></a>"));
        assertThat(ENGINE.xslt(Path.of("src/test/resources/identity.xsl"), DOC)).isEqualTo(o);
    }
}
