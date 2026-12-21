package dev.rail8.xslt.xsl;

import dev.rail8.xslt.Bindings;
import dev.rail8.xslt.Engine;
import dev.rail8.xslt.Files;
import dev.rail8.xslt.Host;
import dev.rail8.xslt.Input;
import dev.rail8.xslt.Limits;
import dev.rail8.xslt.Options;
import dev.rail8.xslt.Program;
import dev.rail8.xslt.Source;
import dev.rail8.xslt.Want;
import dev.rail8.xslt.XmlError;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

/** Stylesheets compiled and run through the engine's public contract, each on a feature of the front end. */
class StylesheetTest {

    private static final Engine ENGINE = new Engine(Host.sandboxed(), Limits.defaults());
    private static final String DIR = "file:///s/";
    private static final String XSL = "xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\"";

    /** A stylesheet of version 3.0 whose declarations are {@code body}, with the prefix {@code xs} bound. */
    private static String sheet(String body) {
        return "<xsl:stylesheet " + XSL + " xmlns:xs=\"http://www.w3.org/2001/XMLSchema\" exclude-result-prefixes=\"#all\""
                + " version=\"3.0\"><xsl:output omit-xml-declaration=\"yes\"/>" + body
                + "</xsl:stylesheet>";
    }

    /** The files of a test: {@code main.xsl} and the others, by name, all in one directory. */
    private static Map<String, String> files(String main, String... others) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("main.xsl", main);
        for (int i = 0; i < others.length; i += 2) m.put(others[i], others[i + 1]);
        return m;
    }

    private static Program compile(Map<String, String> files, Options options) {
        Map<String, byte[]> bytes = new LinkedHashMap<>();
        files.forEach((name, text) -> bytes.put(DIR + name, text.getBytes(StandardCharsets.UTF_8)));
        return ENGINE.compile(Source.stylesheet(DIR + "main.xsl", Files.of(bytes), Files.none(), options));
    }

    private static Input input(String xml) {
        if (xml == null) return Input.absent();
        byte[] b = xml.getBytes(StandardCharsets.UTF_8);
        return Input.of(() -> new ByteArrayInputStream(b), b.length, b.length);
    }

    /** The principal result of {@code files} over {@code xml}, serialized. */
    private static String run(Map<String, String> files, Options options, String xml, Bindings bindings) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        compile(files, options).run(input(xml), Want.serialized(out, Long.MAX_VALUE), bindings);
        return out.toString(StandardCharsets.UTF_8);
    }

    private static String run(String main, String xml) { return run(files(main), Options.defaults(), xml, Bindings.none()); }

    /** The local part of the code of the error that compiling or running raises. */
    private static String error(Runnable r) {
        try {
            r.run();
        } catch (XmlError e) {
            return e.code().getLocalPart();
        }
        throw new AssertionError("no error");
    }

    @Test
    void anImportedRuleLosesToTheImportersAndApplyImportsReachesIt() {
        String main = sheet("<xsl:import href=\"base.xsl\"/>"
                + "<xsl:template match=\"x\"><main><xsl:apply-imports/></main></xsl:template>");
        String base = sheet("<xsl:template match=\"x\" priority=\"9\"><base/></xsl:template>");
        assertThat(run(files(main, "base.xsl", base), Options.defaults(), "<x/>", Bindings.none()))
                .isEqualTo("<main><base/></main>");
    }

    @Test
    void useWhenReadsAStaticParameterTheCallerSupplies() {
        String main = sheet("<xsl:param name=\"debug\" static=\"yes\" as=\"xs:boolean\" select=\"false()\"/>"
                + "<xsl:template match=\"/\"><off/></xsl:template>"
                + "<xsl:template match=\"/\" priority=\"1\" use-when=\"$debug\"><on/></xsl:template>");
        assertThat(run(main, "<x/>")).isEqualTo("<off/>");
        assertThat(run(files(main), Options.defaults().staticParams(Map.of("debug", "true()")), "<x/>", Bindings.none()))
                .isEqualTo("<on/>");
    }

    @Test
    void aSuppliedStaticParametersDefaultIsNotEvaluated() {
        String main = sheet("<xsl:param name=\"p\" static=\"yes\" select=\"error()\"/>"
                + "<xsl:template match=\"/\"><v><xsl:value-of select=\"$p\"/></v></xsl:template>");
        assertThat(run(files(main), Options.defaults().staticParams(Map.of("p", "'given'")), "<x/>", Bindings.none()))
                .isEqualTo("<v>given</v>");
    }

    @Test
    void aModesOnNoMatchAndTheInitialModeAndParametersOfBindings() {
        String main = sheet("<xsl:param name=\"to\"/><xsl:mode name=\"copy\" on-no-match=\"shallow-copy\"/>"
                + "<xsl:template match=\"b\" mode=\"copy\"><c to=\"{$to}\"/></xsl:template>");
        Bindings b = Bindings.builder().initialMode("copy").param("to", "'you'").build();
        assertThat(run(files(main), Options.defaults(), "<a><b/>t</a>", b)).isEqualTo("<a><c to=\"you\"/>t</a>");
    }

    @Test
    void anInitialTemplateTakesItsParameters() {
        String main = sheet("<xsl:template name=\"go\"><xsl:param name=\"n\" as=\"xs:integer\"/>"
                + "<n><xsl:value-of select=\"$n * 2\"/></n></xsl:template>");
        Bindings b = Bindings.builder().initialTemplate("go").templateParam("n", "21", false).build();
        assertThat(run(files(main), Options.defaults(), null, b)).isEqualTo("<n>42</n>");
    }

    @Test
    void anErrorWhileTestingAPatternMakesTheItemNotMatch() {
        String main = sheet("<xsl:template match=\"x[xs:integer(.) gt 0]\">"
                + "<n/></xsl:template><xsl:template match=\"x\"><s/></xsl:template>"
                + "<xsl:template match=\"/\"><xsl:apply-templates select=\"*/x\"/></xsl:template>");
        assertThat(run(main, "<r><x>1</x><x>a</x></r>")).isEqualTo("<n/><s/>");
    }

    @Test
    void currentInAPatternIsTheItemBeingMatched() {
        String main = sheet("<xsl:template match=\"x[../y[@k = current()/@k]]\"><hit/></xsl:template>"
                + "<xsl:template match=\"x\"/><xsl:template match=\"/\"><xsl:apply-templates select=\"*/x\"/></xsl:template>");
        assertThat(run(main, "<r><x k=\"1\"/><x k=\"2\"/><y k=\"2\"/></r>")).isEqualTo("<hit/>");
    }

    @Test
    void anXslt10StylesheetTakesTheFirstItemAndComparesAsXPath10() {
        String main = "<xsl:stylesheet " + XSL + " version=\"1.0\"><xsl:output omit-xml-declaration=\"yes\"/>"
                + "<xsl:template match=\"/\"><v><xsl:value-of select=\"//x\"/>|<xsl:value-of select=\"//x = true()\"/>|"
                + "<xsl:value-of select=\"'a' + 1\"/></v></xsl:template></xsl:stylesheet>";
        assertThat(run(main, "<r><x>1</x><x>2</x></r>")).isEqualTo("<v>1|true|NaN</v>");
    }

    @Test
    void aForwardsCompatibleInstructionFallsBack() {
        String main = "<xsl:stylesheet " + XSL + " version=\"4.0\"><xsl:output omit-xml-declaration=\"yes\"/>"
                + "<xsl:template match=\"/\"><xsl:future-thing><xsl:fallback><f/></xsl:fallback></xsl:future-thing>"
                + "</xsl:template></xsl:stylesheet>";
        assertThat(run(main, "<x/>")).isEqualTo("<f/>");
    }

    @Test
    void aPackageIsUsedAndItsPublicTemplateOverridden() {
        String lib = "<xsl:package " + XSL + " name=\"urn:lib\" package-version=\"1.0\" version=\"3.0\">"
                + "<xsl:template name=\"hello\" visibility=\"public\"><lib/></xsl:template>"
                + "<xsl:template name=\"run\" visibility=\"public\"><xsl:call-template name=\"hello\"/></xsl:template>"
                + "</xsl:package>";
        String main = sheet("<xsl:use-package name=\"urn:lib\" package-version=\"1.0\"><xsl:override>"
                + "<xsl:template name=\"hello\"><mine/></xsl:template></xsl:override></xsl:use-package>"
                + "<xsl:template match=\"/\"><xsl:call-template name=\"run\"/></xsl:template>");
        assertThat(run(files(main, "lib.xsl", lib), Options.defaults(), "<x/>", Bindings.none())).isEqualTo("<mine/>");
    }

    @Test
    void anAttributeSetThatUsesItselfThroughAnOverrideFailsWhenUsed() {
        String lib = "<xsl:package " + XSL + " name=\"urn:sets\" version=\"3.0\">"
                + "<xsl:attribute-set name=\"a\" visibility=\"public\"><xsl:attribute name=\"x\">1</xsl:attribute>"
                + "</xsl:attribute-set>"
                + "<xsl:attribute-set name=\"b\" use-attribute-sets=\"a\" visibility=\"public\"/></xsl:package>";
        String main = sheet("<xsl:use-package name=\"urn:sets\"><xsl:override>"
                + "<xsl:attribute-set name=\"a\" use-attribute-sets=\"b\"/></xsl:override></xsl:use-package>"
                + "<xsl:template match=\"/\"><e xsl:use-attribute-sets=\"b\"/></xsl:template>");
        assertThat(error(() -> run(files(main, "sets.xsl", lib), Options.defaults(), "<x/>", Bindings.none())))
                .isEqualTo("XTDE0640");
    }

    @Test
    void stylesheetWhitespaceIsStrippedAndDisableOutputEscapingWritesMarkup() {
        String main = sheet("<xsl:template match=\"/\">\n  <a>\n    <xsl:text disable-output-escaping=\"yes\">&lt;b/&gt;"
                + "</xsl:text>\n  </a>\n</xsl:template>");
        assertThat(run(main, "<x/>")).isEqualTo("<a><b/></a>");
    }

    @Test
    void everyXslOutputsCharacterMapsApply() {
        String main = sheet("<xsl:character-map name=\"a\"><xsl:output-character character=\"1\" string=\"one\"/>"
                + "</xsl:character-map><xsl:character-map name=\"b\"><xsl:output-character character=\"2\" string=\"two\"/>"
                + "</xsl:character-map><xsl:output use-character-maps=\"a\"/><xsl:output use-character-maps=\"b\"/>"
                + "<xsl:template match=\"/\"><v>12</v></xsl:template>");
        assertThat(run(main, "<x/>")).isEqualTo("<v>onetwo</v>");
    }

    @Test
    void aDefaultCollationNoProcessorKnowsIsAStaticError() {
        String main = sheet("<xsl:template match=\"/\" default-collation=\"urn:nobody-knows\"><v/></xsl:template>");
        assertThat(error(() -> compile(files(main), Options.defaults()))).isEqualTo("XTSE0125");
    }

    @Test
    void whereEmptyAndOnEmptyCountAnEmptyMapArrayAndUntypedValueAsEmptyAndOnEmptyDiscardsThem() {
        String main = sheet("<xsl:template match=\"/\"><xsl:variable name=\"kept\" as=\"item()*\"><xsl:where-populated>"
                + "<xsl:sequence select=\"map{}, [''], xs:untypedAtomic(''), 1\"/></xsl:where-populated></xsl:variable>"
                + "<xsl:variable name=\"filled\" as=\"item()*\"><xsl:sequence select=\"[''], xs:untypedAtomic('')\"/>"
                + "<xsl:on-empty select=\"'empty'\"/></xsl:variable>"
                + "<v><xsl:value-of select=\"count($kept), $filled\"/></v></xsl:template>");
        assertThat(run(main, "<x/>")).isEqualTo("<v>1 empty</v>");
    }

    @Test
    void anUntypedValueComparedWithAQNameUsesTheExpressionsNamespaces() {
        String main = sheet("<xsl:template match=\"/\"><v><xsl:value-of xmlns:p=\"urn:p\""
                + " select=\"x = QName('urn:p', 'q')\"/></v></xsl:template>");
        assertThat(run(main, "<x>p:q</x>")).isEqualTo("<v>true</v>");
    }

    @Test
    void xslMapBuildsAMapAndADuplicateKeyIsAnError() {
        String main = sheet("<xsl:template match=\"/\"><v><xsl:variable name=\"m\" as=\"map(*)\"><xsl:map>"
                + "<xsl:map-entry key=\"'a'\" select=\"1\"/><xsl:map-entry key=\"x\">2</xsl:map-entry></xsl:map>"
                + "</xsl:variable><xsl:value-of select=\"$m('a') + $m('k')\"/></v></xsl:template>");
        assertThat(run(main, "<x>k</x>")).isEqualTo("<v>3</v>");
        String dup = sheet("<xsl:template match=\"/\"><xsl:variable name=\"m\" as=\"map(*)\"><xsl:map>"
                + "<xsl:map-entry key=\"1\" select=\"1\"/><xsl:map-entry key=\"1\" select=\"2\"/></xsl:map></xsl:variable>"
                + "<xsl:value-of select=\"map:size($m)\" xmlns:map=\"http://www.w3.org/2005/xpath-functions/map\"/>"
                + "</xsl:template>");
        assertThat(error(() -> run(dup, "<x/>"))).isEqualTo("XTDE3365");
    }

    @Test
    void anOutputsParameterDocumentIsReadAtCompileTime() {
        String main = "<xsl:stylesheet " + XSL + " version=\"3.0\"><xsl:output parameter-document=\"params.xml\"/>"
                + "<xsl:template match=\"/\"><v/></xsl:template></xsl:stylesheet>";
        String params = "<serialization-parameters xmlns=\"http://www.w3.org/2010/xslt-xquery-serialization\">"
                + "<omit-xml-declaration value=\"yes\"/><method value=\"text\"/></serialization-parameters>";
        assertThat(run(files(main, "params.xml", params), Options.defaults(), "<x/>", Bindings.none())).isEmpty();
        assertThat(run(files(main.replace("params.xml", "absent.xml")), Options.defaults(), "<x/>", Bindings.none()))
                .startsWith("<?xml");
    }

    @Test
    void anAttributeAtTheTopOfARawResultToSerializeIsSenr0001() {
        String raw = sheet("<xsl:output build-tree=\"no\"/>"
                + "<xsl:template match=\"/\"><xsl:attribute name=\"a\">1</xsl:attribute></xsl:template>");
        assertThat(error(() -> run(raw, "<x/>"))).isEqualTo("SENR0001");
        assertThat(compile(files(raw), Options.defaults()).run(input("<x/>"), Want.strings(5), Bindings.none()))
                .containsExactly("1");
        assertThat(error(() -> run(raw.replace(" build-tree=\"no\"", ""), "<x/>"))).isEqualTo("SENR0001");
    }

    @Test
    void anXmlIdAttributeOfATemporaryTreeIsAnId() {
        String main = sheet("<xsl:template match=\"/\"><xsl:variable name=\"t\"><a xml:id=\"k\">found</a></xsl:variable>"
                + "<v><xsl:value-of select=\"id('k', $t)\"/></v></xsl:template>");
        assertThat(run(main, "<x/>")).isEqualTo("<v>found</v>");
    }

    @Test
    void textGatheredForATreeCountsAgainstTheBuiltBytesAsItGrows() {
        String main = sheet("<xsl:template match=\"/\"><r><xsl:for-each select=\"1 to 100000000\">"
                + "<xsl:value-of select=\"'xxxxxxxxxx'\"/></xsl:for-each></r></xsl:template>");
        Options small = Options.defaults().limits(Limits.defaults().builtBytes(1L << 20).fuel(10_000_000));
        assertThat(error(() -> run(files(main), small, "<x/>", Bindings.none()))).isEqualTo("LIMIT-BUILT");
    }

    @Test
    void theSourceLimitHoldsForAllTheModulesOfACompileTogether() {
        String pad = "<!--" + "p".repeat(600) + "-->";
        String main = sheet(pad + "<xsl:include href=\"b.xsl\"/><xsl:template match=\"/\"><r/></xsl:template>");
        String b = sheet(pad);
        Map<String, String> both = files(main, "b.xsl", b);
        assertThat(run(both, Options.defaults(), "<x/>", Bindings.none())).isEqualTo("<r/>");
        Options small = Options.defaults().limits(Limits.defaults().sourceBytes(1_000));
        assertThat(error(() -> compile(both, small))).isEqualTo("LIMIT-SOURCE");
    }

    @Test
    void collectionsAndSecondaryResultsAreRefusedUntilTheEngineReadsAndWritesThem() {
        String main = sheet("<xsl:template match=\"/\"><r/></xsl:template>");
        Bindings collection = Bindings.builder().collection("", List.of()).build();
        Bindings secondary = Bindings.builder().secondaryResults(href -> java.util.Optional.empty(), 0).build();
        for (Bindings b : List.of(collection, secondary)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> run(files(main), Options.defaults(), "<x/>", b))
                    .isInstanceOf(UnsupportedOperationException.class);
        }
    }

    @Test
    void theItemSeparatorComesBetweenEveryItemAtTheTopOfThePrincipalResult() {
        String atomics = sheet("<xsl:output method=\"text\" item-separator=\"~\"/>"
                + "<xsl:template match=\"/\"><xsl:sequence select=\"1 to 3\"/></xsl:template>");
        assertThat(run(atomics, "<x/>")).isEqualTo("1~2~3");
        String nodes = sheet("<xsl:output item-separator=\",\"/>"
                + "<xsl:template match=\"/\"><a><xsl:sequence select=\"1, 2\"/></a><xsl:sequence select=\"[3, 4]\"/><b/></xsl:template>");
        assertThat(run(nodes, "<x/>")).isEqualTo("<a>1 2</a>,3,4,<b/>");
        String none = sheet("<xsl:output method=\"text\"/>"
                + "<xsl:template match=\"/\"><xsl:sequence select=\"1 to 3\"/></xsl:template>");
        assertThat(run(none, "<x/>")).isEqualTo("1 2 3");
    }

    @Test
    void anHtmlUriAttributeIsNotCharacterMapped() {
        String main = sheet("<xsl:output method=\"html\" use-character-maps=\"m\"/>"
                + "<xsl:character-map name=\"m\"><xsl:output-character character=\"z\" string=\"[Z]\"/></xsl:character-map>"
                + "<xsl:template match=\"/\"><a href=\"z.html\" title=\"z\">z</a></xsl:template>");
        assertThat(run(main, "<x/>")).isEqualTo("<a href=\"z.html\" title=\"[Z]\">[Z]</a>");
    }

    @Test
    void anXslt10StylesheetSerializesAnXhtmlResultAsXml() {
        String html = "<xsl:template match=\"/\"><html xmlns=\"http://www.w3.org/1999/xhtml\"><head/></html></xsl:template>";
        String v1 = "<xsl:stylesheet " + XSL + " version=\"1.0\">" + html + "</xsl:stylesheet>";
        assertThat(run(v1, "<x/>")).isEqualTo("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head/></html>");
        String v3 = "<xsl:stylesheet " + XSL + " version=\"3.0\">" + html + "</xsl:stylesheet>";
        assertThat(run(v3, "<x/>")).contains("<meta");
    }

    @Test
    void anAssertionIsCheckedOnlyWhenTheOptionsAskAndFailsAsAMessageThatEndsTheRun() {
        String main = sheet("<xsl:template match=\"/\"><xsl:assert test=\"false()\" select=\"'not so'\"/><r/></xsl:template>");
        assertThat(run(main, "<x/>")).isEqualTo("<r/>");
        Options checked = Options.defaults().assertions(true);
        assertThat(error(() -> run(files(main), checked, "<x/>", Bindings.none()))).isEqualTo("XTMM9001");
        String code = sheet("<xsl:template match=\"/\"><xsl:assert test=\"xs:integer('no')\" error-code=\"Q{{urn:e}}bad\"/></xsl:template>");
        assertThat(error(() -> run(files(code), checked, "<x/>", Bindings.none()))).isEqualTo("bad");
    }

    @Test
    void aStaticParameterIsAnExpressionThatCanGiveTheEmptySequenceOrATypedValue() {
        String main = sheet("<xsl:param name=\"n\" static=\"yes\" as=\"xs:integer?\" select=\"1\"/>"
                + "<xsl:param name=\"d\" static=\"yes\" as=\"xs:date\" select=\"xs:date('2000-01-01')\"/>"
                + "<xsl:template match=\"/\"><r e=\"{empty($n)}\" d=\"{$d}\"/></xsl:template>");
        Options given = Options.defaults().staticParams(Map.of("n", "()", "d", "xs:date('2026-12-17')"));
        assertThat(run(files(main), given, "<x/>", Bindings.none())).isEqualTo("<r e=\"true\" d=\"2026-12-17\"/>");
        Options wrong = Options.defaults().staticParams(Map.of("d", "'2026-12-17'"));
        assertThat(error(() -> compile(files(main), wrong))).isEqualTo("XTTE0590");
        XmlError broken = org.assertj.core.api.Assertions.catchThrowableOfType(XmlError.class,
                () -> compile(files(main), Options.defaults().staticParams(Map.of("n", "1 +\n 2 +"))));
        assertThat(broken.code().getLocalPart()).isEqualTo("XPST0003");
        assertThat(broken.where()).contains(new dev.rail8.xslt.Where("binding:n", 2, 5));
    }
}
