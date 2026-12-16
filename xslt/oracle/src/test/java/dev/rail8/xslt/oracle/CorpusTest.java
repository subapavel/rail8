package dev.rail8.xslt.oracle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The corpus finds the repository's stylesheets and XPath expressions, each with the documents it runs on. */
class CorpusTest {

    @TempDir Path root;

    private void write(String file, String text) throws IOException {
        Path p = root.resolve(file);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    @Test
    void flowsTestsStylesheetsAndJavaSourcesGiveCasesOnTheirFixtures() throws IOException {
        write("pkg/flows/f.yaml", """
                steps:
                  - { type: extractKey, id: a1, key: k, xpath: /Invoice/Id }
                  - { type: extractKey, id: a2, key: h, language: header, xpath: x-order }
                  - type: route
                    id: a3
                    routes:
                      - { id: a4, when: "/Invoice/Currency = 'CZK'", steps: [] }
                  - { type: setProp, id: a5, prop: p, value: "string(/Invoice/Id)" }
                  - { type: setProp, id: a6, prop: q, set: constant }
                  - { type: split, id: a7, xpath: 10:30 }
                """);
        write("pkg/flows/f.test.yaml", "cases: [ { name: c, send: a.xml, expect: { sent: { partner: { xpath: /a } } } } ]\n");
        write("pkg/flows/t.xsl", "<xsl:stylesheet xmlns:xsl='http://www.w3.org/1999/XSL/Transform' version='3.0'/>");
        write("pkg/fixtures/a.xml", "<Invoice><Id>1</Id></Invoice>");
        write("pkg/fixtures/notes.txt", "not xml");
        write("pkg/flows/broken.yaml", "a: [b\n");
        write("src/T.java", """
                class T {
                    static final String[] CONDITIONS = { "count(//x) > 1", "exists(/a)" };
                    static final String S = \"""
                            <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
                              <xsl:template match="/"><o/></xsl:template>
                            </xsl:stylesheet>
                            \""";
                    static final String F = \"""
                            <xsl:stylesheet version="%s"/>
                            \""".formatted("3.0");
                    void t() { xpath.value("string(/a)", res); flow.xpath.predicate("x" + y, res); other.value("no"); }
                }
                """);
        write("xslt/oracle/src/test/resources/own.yaml", "xpath: /own\n");
        List<String> files = List.of("pkg/flows/f.yaml", "pkg/flows/f.test.yaml", "pkg/flows/t.xsl", "pkg/fixtures/a.xml",
                "pkg/fixtures/notes.txt", "pkg/flows/broken.yaml", "src/T.java", "xslt/oracle/src/test/resources/own.yaml");

        List<Case> cases = Corpus.of(root, files, root.resolve("work"));

        Map<String, String> expressions = new java.util.LinkedHashMap<>();
        for (Case c : cases) if (c.expression() != null) expressions.put(c.id(), c.expression());
        assertThat(expressions).containsExactly(
                Map.entry("pkg/flows/f.yaml#.steps[0].xpath on pkg/fixtures/a.xml", "/Invoice/Id"),
                Map.entry("pkg/flows/f.yaml#.steps[2].routes[0].when on pkg/fixtures/a.xml", "/Invoice/Currency = 'CZK'"),
                Map.entry("pkg/flows/f.yaml#.steps[3].value on pkg/fixtures/a.xml", "string(/Invoice/Id)"),
                Map.entry("pkg/flows/f.yaml#.steps[5].xpath on pkg/fixtures/a.xml", "10:30"),
                Map.entry("pkg/flows/f.test.yaml#.cases[0].expect.sent.partner.xpath on pkg/fixtures/a.xml", "/a"),
                Map.entry("src/T.java#1 on the fuzzer's document", "string(/a)"),
                Map.entry("src/T.java#1 on an invoice", "string(/a)"),
                Map.entry("src/T.java#2 on the fuzzer's document", "count(//x) > 1"),
                Map.entry("src/T.java#2 on an invoice", "count(//x) > 1"),
                Map.entry("src/T.java#3 on the fuzzer's document", "exists(/a)"),
                Map.entry("src/T.java#3 on an invoice", "exists(/a)"));
        List<Case> stylesheets = cases.stream().filter(c -> c.stylesheet() != null).toList();
        assertThat(stylesheets).extracting(Case::id).containsExactly("pkg/flows/t.xsl on pkg/fixtures/a.xml",
                "src/T.java#stylesheet1 on the fuzzer's document", "src/T.java#stylesheet1 on an invoice");
        assertThat(Files.readString(stylesheets.get(1).stylesheet())).startsWith("<xsl:stylesheet").contains("<o/>");
        assertThat(OracleTest.SAXON.xslt(stylesheets.get(1).stylesheet(), Corpus.INVOICE))
                .isEqualTo(new Outcome.Value("<?xml version=\"1.0\" encoding=\"UTF-8\"?><o/>"));
    }
}
