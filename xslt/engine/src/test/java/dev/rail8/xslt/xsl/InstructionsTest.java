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
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Sorting, grouping, keys and numbering, each through the engine's public contract. */
class InstructionsTest {

    private static final Engine ENGINE = new Engine(Host.sandboxed(), Limits.defaults());
    private static final String XSL = "xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\"";

    /** A stylesheet of version 3.0 whose declarations are {@code body}, with the prefix {@code xs} bound. */
    private static String sheet(String body) {
        return "<xsl:stylesheet " + XSL + " xmlns:xs=\"http://www.w3.org/2001/XMLSchema\" xmlns:f=\"f\""
                + " exclude-result-prefixes=\"#all\" version=\"3.0\"><xsl:output omit-xml-declaration=\"yes\"/>" + body
                + "</xsl:stylesheet>";
    }

    private static Program compile(String main, Options options) {
        String uri = "file:///s/main.xsl";
        return ENGINE.compile(Source.stylesheet(uri, Files.of(Map.of(uri, main.getBytes(StandardCharsets.UTF_8))), Files.none(), options));
    }

    private static Input input(String xml) {
        if (xml == null) return Input.absent();
        byte[] b = xml.getBytes(StandardCharsets.UTF_8);
        return Input.of(() -> new ByteArrayInputStream(b), b.length, b.length);
    }

    private static String run(String main, Options options, String xml) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        compile(main, options).run(input(xml), Want.serialized(out, Long.MAX_VALUE), Bindings.none());
        return out.toString(StandardCharsets.UTF_8);
    }

    private static String run(String main, String xml) { return run(main, Options.defaults(), xml); }

    /** The output of a stylesheet whose one template rule for the document node is {@code body}. */
    private static String root(String body, String xml) {
        return run(sheet("<xsl:template match=\"/\">" + body + "</xsl:template>"), xml == null ? "<x/>" : xml);
    }

    /** The local part of the code of the error that compiling or running raises. */
    private static String error(Runnable r) {
        try {
            r.run();
        } catch (XmlError e) {
            return e.code().getLocalPart();
        }
        throw new AssertionError("no error");
    }

    private static Options fuel(long units) { return Options.defaults().limits(Limits.defaults().fuel(units)); }

    private static Options built(long bytes) { return Options.defaults().limits(Limits.defaults().builtBytes(bytes)); }

    // ------------------------------------------------------------------ sorting

    @Test
    void sortKeysOrderByNumberThenTextAndKeepTiesInPopulationOrder() {
        assertThat(root("<xsl:for-each select=\"*/i\"><xsl:sort select=\"@n\" data-type=\"number\" order=\"descending\"/>"
                + "<xsl:sort select=\"@s\"/><xsl:value-of select=\"@id\"/></xsl:for-each>",
                "<r><i id='a' n='2' s='y'/><i id='b' n='10' s='x'/><i id='c' n='2' s='x'/><i id='d' n='2' s='x'/></r>"))
                .isEqualTo("bcda");
    }

    @Test
    void anEmptyKeySortsFirstThenNaNThenTheNumbers() {
        assertThat(root("<xsl:variable name=\"s\" as=\"array(*)*\"><xsl:perform-sort select=\"([3], [], [1], [xs:double('NaN')], [2])\">"
                + "<xsl:sort select=\"?*\"/></xsl:perform-sort></xsl:variable><xsl:value-of select=\"$s!(if (empty(?*)) then 'E' else ?*)\"/>", null))
                .isEqualTo("E NaN 1 2 3");
        assertThat(root("<xsl:for-each select=\"*/i\"><xsl:sort select=\"@k\"/><xsl:value-of select=\"@id\"/></xsl:for-each>",
                "<r><i id='a' k='b'/><i id='b'/><i id='c' k='a'/></r>")).isEqualTo("bca");
    }

    @Test
    void sortedApplyTemplatesNumbersInSortedOrder() {
        assertThat(run(sheet("<xsl:template match=\"/\"><xsl:apply-templates select=\"*/i\"><xsl:sort select=\".\"/>"
                + "</xsl:apply-templates></xsl:template><xsl:template match=\"i\">"
                + "<xsl:value-of select=\"position(), ., last()\" separator=\"\"/>;</xsl:template>"), "<r><i>c</i><i>a</i><i>b</i></r>"))
                .isEqualTo("1a3;2b3;3c3;");
    }

    @Test
    void sortErrorsAreTheSpecsCodes() {
        assertThat(error(() -> root("<xsl:perform-sort select=\"(1, 2)\"><xsl:sort select=\"(., .)\"/></xsl:perform-sort>", null)))
                .isEqualTo("XTTE1020");
        assertThat(error(() -> root("<xsl:perform-sort select=\"(1, 'a')\"><xsl:sort select=\".\"/></xsl:perform-sort>", null)))
                .isEqualTo("XTDE1030");
        assertThat(error(() -> root("<xsl:perform-sort select=\"1\"><xsl:sort collation=\"{'urn:no'}\"/></xsl:perform-sort>", null)))
                .isEqualTo("XTDE1035");
        assertThat(error(() -> root("<xsl:perform-sort select=\"1\"><xsl:sort order=\"up\"/></xsl:perform-sort>", null)))
                .isEqualTo("XTSE0020");
        assertThat(error(() -> root("<xsl:perform-sort select=\"1\"><xsl:sort order=\"{'up'}\"/></xsl:perform-sort>", null)))
                .isEqualTo("XTDE0030");
        assertThat(error(() -> root("<xsl:perform-sort select=\"1\"><xsl:sort select=\".\">x</xsl:sort></xsl:perform-sort>", null)))
                .isEqualTo("XTSE1015");
        assertThat(error(() -> root("<xsl:sort select=\".\"/>", null))).isEqualTo("XTSE0010");
    }

    @Test
    void sortGroupAndKeyCompareStringsByTheDefaultCollationUnlessTheyNameOne() {
        String html = "http://www.w3.org/2005/xpath-functions/collation/html-ascii-case-insensitive";
        String codepoint = "http://www.w3.org/2005/xpath-functions/collation/codepoint";
        String words = "('b', 'A', 'a', 'B')";
        String sorted = "<xsl:value-of separator=\" \"><xsl:perform-sort select=\"" + words + "\"><xsl:sort/></xsl:perform-sort></xsl:value-of>";
        String grouped = "<xsl:for-each-group select=\"" + words + "\" group-by=\".\">[<xsl:value-of select=\"current-group()\"/>]"
                + "</xsl:for-each-group>";
        String adjacent = grouped.replace("group-by", "group-adjacent");
        String body = sorted + "|" + grouped + "|" + adjacent;
        String in = "<xsl:template match=\"/\" default-collation=\"" + html + "\">" + body + "</xsl:template>";
        assertThat(run(sheet(in), "<x/>")).isEqualTo("A a b B|[b B][A a]|[b][A a][B]");
        assertThat(run(sheet(in.replace(html, codepoint)), "<x/>")).isEqualTo("A B a b|[b][A][a][B]|[b][A][a][B]");
        String named = body.replace("<xsl:sort/>", "<xsl:sort collation=\"" + html + "\"/>")
                .replace("group-by=\".\"", "group-by=\".\" collation=\"{$c}\"").replace("group-adjacent=\".\"", "group-adjacent=\".\" collation=\"{$c}\"");
        assertThat(run(sheet("<xsl:param name=\"c\" select=\"'" + html + "'\"/><xsl:template match=\"/\">" + named + "</xsl:template>"),
                "<x/>")).isEqualTo("A a b B|[b B][A a]|[b][A a][B]");
        String dynamic = "<xsl:value-of separator=\" \"><xsl:perform-sort select=\"" + words + "\"><xsl:sort collation=\"{$c}\"/>"
                + "</xsl:perform-sort></xsl:value-of>";
        assertThat(run(sheet("<xsl:param name=\"c\" select=\"'" + html + "'\"/><xsl:template match=\"/\">" + dynamic + "</xsl:template>"),
                "<x/>")).isEqualTo("A a b B");
        assertThat(run(sheet("<xsl:param name=\"c\" select=\"'" + codepoint + "'\"/><xsl:template match=\"/\">" + dynamic + "</xsl:template>"),
                "<x/>")).isEqualTo("A B a b");
        String relative = "<xsl:template match=\"/\" xml:base=\"http://www.w3.org/2005/xpath-functions/\">" + body
                .replace("<xsl:sort/>", "<xsl:sort collation=\"collation/html-ascii-case-insensitive\"/>")
                .replace("group-by=\".\"", "group-by=\".\" collation=\"{'collation/html-ascii-case-insensitive'}\"")
                .replace("group-adjacent=\".\"", "group-adjacent=\".\" collation=\"collation/html-ascii-case-insensitive\"")
                + "</xsl:template>";
        assertThat(run(sheet(relative), "<x/>")).isEqualTo("A a b B|[b B][A a]|[b][A a][B]");
        String keys = "<xsl:key name=\"d\" match=\"w\" use=\".\"/><xsl:key name=\"n\" match=\"w\" use=\".\" collation=\"" + codepoint
                + "\"/><xsl:template match=\"/\"><xsl:value-of select=\"count(key('d', 'ADELE')), count(key('n', 'ADELE'))\"/></xsl:template>";
        String xml = "<r><w>adele</w><w>Adele</w><w>Bob</w></r>";
        assertThat(run(sheet(keys).replace("version=", "default-collation=\"" + html + "\" version="), xml)).isEqualTo("2 0");
        assertThat(run(sheet(keys), xml)).isEqualTo("0 0");
        String split = "<xsl:key name=\"k\" match=\"w\" use=\".\"/><xsl:key name=\"k\" match=\"v\" use=\".\" collation=\"" + codepoint
                + "\"/><xsl:template match=\"/\"/>";
        assertThat(error(() -> run(sheet(split).replace("version=", "default-collation=\"" + html + "\" version="), "<x/>")))
                .isEqualTo("XTSE1220");
        assertThat(run(sheet(split), "<x/>")).isEmpty();
    }

    @Test
    void aCollationTheEngineHasNotIsTheSpecsErrorAndLangOrCaseOrderLeaveTheOrderAsItIs() {
        String uca = "http://www.w3.org/2013/collation/UCA?lang=en";
        assertThat(error(() -> root("<xsl:perform-sort select=\"1\"><xsl:sort collation=\"" + uca + "\"/></xsl:perform-sort>", null)))
                .isEqualTo("XTDE1035");
        assertThat(error(() -> root("<xsl:for-each-group select=\"1\" group-by=\".\" collation=\"" + uca + "\"/>", null)))
                .isEqualTo("XTDE1110");
        assertThat(error(() -> root("<xsl:for-each-group select=\"1\" group-by=\".\" collation=\"{'urn:no'}\"/>", null)))
                .isEqualTo("XTDE1110");
        assertThat(error(() -> run(sheet("<xsl:key name=\"k\" match=\"w\" use=\".\" collation=\"" + uca + "\"/>"), "<x/>")))
                .isEqualTo("XTSE1210");
        assertThat(root("<xsl:value-of separator=\" \"><xsl:perform-sort select=\"('b', 'A', 'a', 'B')\"><xsl:sort lang=\"de\" case-order=\"lower-first\"/>"
                + "</xsl:perform-sort></xsl:value-of>", null)).isEqualTo("A B a b");
    }

    @Test
    void sortingByACaseBlindCollationChargesTheKeysItFolds() {
        String upper = "ABCDEFGHIJ".repeat(10);
        String body = "<xsl:variable name=\"s\" as=\"xs:string*\"><xsl:perform-sort select=\"(1 to 20000) ! '" + upper + "'\">"
                + "<xsl:sort collation=\"http://www.w3.org/2005/xpath-functions/collation/html-ascii-case-insensitive\"/>"
                + "</xsl:perform-sort></xsl:variable><xsl:value-of select=\"count($s)\"/>";
        String folded = sheet("<xsl:template match=\"/\">" + body + "</xsl:template>");
        String asIs = folded.replace("html-ascii-case-insensitive", "codepoint");
        assertThat(run(asIs, built(2_000_000), "<x/>")).isEqualTo("20000");
        assertThat(error(() -> run(folded, built(2_000_000), "<x/>"))).isEqualTo("LIMIT-BUILT");
        assertThat(run(folded, "<x/>")).isEqualTo("20000");
        assertThat(run(asIs.replace(upper, upper.toLowerCase(java.util.Locale.ROOT)).replace("codepoint", "html-ascii-case-insensitive"),
                built(2_000_000), "<x/>")).isEqualTo("20000");
    }

    @Test
    void sortingALargePopulationIsChargedToFuel() {
        String body = "<xsl:variable name=\"s\" as=\"xs:integer*\"><xsl:perform-sort select=\"(1 to 200000) ! (. mod 977)\">"
                + "<xsl:sort select=\".\" order=\"descending\"/></xsl:perform-sort></xsl:variable>"
                + "<xsl:value-of select=\"count($s), $s[1], $s[last()]\" separator=\"|\"/>";
        String main = sheet("<xsl:template match=\"/\">" + body + "</xsl:template>");
        String unsorted = sheet("<xsl:template match=\"/\"><xsl:variable name=\"s\" as=\"xs:integer*\""
                + " select=\"(1 to 200000) ! (. mod 977)\"/><xsl:value-of select=\"count($s)\"/></xsl:template>");
        assertThat(run(unsorted, fuel(3_000_000), "<x/>")).isEqualTo("200000");
        assertThat(error(() -> run(main, fuel(3_000_000), "<x/>"))).isEqualTo("LIMIT-FUEL");
        assertThat(run(main, "<x/>")).isEqualTo("200000|976|0");
    }

    // ------------------------------------------------------------------ grouping

    @Test
    void groupByMakesGroupsInOrderOfFirstAppearance() {
        assertThat(root("<xsl:for-each-group select=\"*/i\" group-by=\"@c\">"
                + "<g k=\"{current-grouping-key()}\"><xsl:value-of select=\"current-group()/@id\" separator=\"\"/></g>"
                + "</xsl:for-each-group>", "<r><i id='1' c='b'/><i id='2' c='a'/><i id='3' c='b'/><i id='4'/></r>"))
                .isEqualTo("<g k=\"b\">13</g><g k=\"a\">2</g>");
    }

    @Test
    void anItemWithTwoKeysIsInTwoGroupsAndNaNGroupsWithNaN() {
        assertThat(root("<xsl:for-each-group select=\"(1, 2, 3)\" group-by=\"(., . mod 2)\">"
                + "<xsl:value-of select=\"current-grouping-key() || ':' || string-join(current-group()!string(), ',')\"/>;"
                + "</xsl:for-each-group>", null)).isEqualTo("1:1,3;2:2;0:2;3:3;");
        assertThat(root("<xsl:for-each-group select=\"(xs:double('NaN'), 1, xs:double('NaN'))\" group-by=\".\">"
                + "<xsl:value-of select=\"count(current-group())\"/></xsl:for-each-group>", null)).isEqualTo("21");
    }

    @Test
    void adjacentStartingAndEndingGroups() {
        String xml = "<r><h/><p/><p/><h/><p/></r>";
        assertThat(root("<xsl:for-each-group select=\"*/*\" group-adjacent=\"name()\">"
                + "<xsl:value-of select=\"count(current-group())\"/></xsl:for-each-group>", xml)).isEqualTo("1211");
        assertThat(root("<xsl:for-each-group select=\"*/*\" group-starting-with=\"h\">"
                + "<xsl:value-of select=\"count(current-group())\"/></xsl:for-each-group>", xml)).isEqualTo("32");
        assertThat(root("<xsl:for-each-group select=\"*/*\" group-ending-with=\"p[following-sibling::*[1][self::h]]\">"
                + "<xsl:value-of select=\"count(current-group())\"/></xsl:for-each-group>", xml)).isEqualTo("32");
    }

    @Test
    void compositeKeysGroupBySequenceAndSortedGroups() {
        assertThat(root("<xsl:for-each-group select=\"*/i\" group-by=\"@a, @b\" composite=\"yes\">"
                + "<xsl:sort select=\"current-grouping-key()[1]\" order=\"descending\"/>"
                + "<xsl:value-of select=\"string-join(current-grouping-key(), '-') || '=' || count(current-group())\"/>;"
                + "</xsl:for-each-group>", "<r><i a='1' b='x'/><i a='2' b='x'/><i a='1' b='x'/><i a='1' b='y'/></r>"))
                .isEqualTo("2-x=1;1-x=2;1-y=1;");
        // "Aa" and "BB" share a hash code: the keys still differ by their second value
        assertThat(root("<xsl:for-each-group select=\"*/i\" group-by=\"@a, @b\" composite=\"yes\">"
                + "<xsl:value-of select=\"count(current-group())\"/>;</xsl:for-each-group>", "<r><i a='1' b='Aa'/><i a='1' b='BB'/></r>"))
                .isEqualTo("1;1;");
    }

    /** A stylesheet writing the number of groups that {@code attributes} make. */
    private static String groups(String attributes) {
        return sheet("<xsl:template match=\"/\"><xsl:for-each-group " + attributes + "><xsl:if test=\"position() = last()\">"
                + "<xsl:value-of select=\"last()\"/></xsl:if></xsl:for-each-group></xsl:template>");
    }

    @Test
    void groupingIsChargedToFuelAndBuiltBytesForEachItemAndGroup() {
        String by = groups("select=\"1 to 200000\" group-by=\".\"");
        String adjacent = groups("select=\"1 to 200000\" group-adjacent=\".\"");
        String plain = sheet("<xsl:template match=\"/\"><xsl:for-each select=\"1 to 200000\"><xsl:if test=\"position() = last()\">"
                + "<xsl:value-of select=\"last()\"/></xsl:if></xsl:for-each></xsl:template>");
        for (Options o : new Options[] {fuel(1_500_000), built(19_000_000)}) {
            assertThat(run(plain, o, "<x/>")).isEqualTo("200000");
            assertThat(error(() -> run(by, o, "<x/>"))).startsWith("LIMIT-");
        }
        assertThat(error(() -> run(adjacent, fuel(1_300_000), "<x/>"))).isEqualTo("LIMIT-FUEL");
        assertThat(error(() -> run(adjacent, built(19_000_000), "<x/>"))).isEqualTo("LIMIT-BUILT");
        assertThat(run(by, "<x/>")).isEqualTo("200000");
        assertThat(run(adjacent, "<x/>")).isEqualTo("200000");

        String xml = "<r>" + "<i/><j/>".repeat(50_000) + "</r>";
        String starting = groups("select=\"r/*\" group-starting-with=\"i\"");
        String matched = sheet("<xsl:template match=\"/\"><xsl:for-each select=\"r/*[self::i]\"><xsl:if test=\"position() = last()\">"
                + "<xsl:value-of select=\"last()\"/></xsl:if></xsl:for-each></xsl:template>");
        for (Options o : new Options[] {fuel(575_000), built(10_000_000)}) {
            assertThat(run(matched, o, xml)).isEqualTo("50000");
            assertThat(error(() -> run(starting, o, xml))).startsWith("LIMIT-");
        }
        assertThat(run(starting, xml)).isEqualTo("50000");
    }

    @Test
    void theCurrentGroupReachesTemplatesButNotFunctions() {
        String main = sheet("<xsl:function name=\"f:g\"><xsl:sequence select=\"current-group()\"/></xsl:function>"
                + "<xsl:template match=\"/\"><xsl:for-each-group select=\"1 to 3\" group-by=\". mod 2\">"
                + "<xsl:call-template name=\"t\"/></xsl:for-each-group></xsl:template>"
                + "<xsl:template name=\"t\"><xsl:value-of select=\"sum(current-group())\"/></xsl:template>");
        assertThat(run(main, "<x/>")).isEqualTo("42");
        assertThat(error(() -> run(main.replace("sum(current-group())", "f:g()"), "<x/>"))).isEqualTo("XTDE1061");
        assertThat(error(() -> run(main.replace("sum(current-group())", "let $f := function() { current-group() } return $f()"), "<x/>")))
                .isEqualTo("XTDE1061");
        assertThat(error(() -> root("<xsl:value-of select=\"current-grouping-key()\"/>", null))).isEqualTo("XTDE1071");
        assertThat(error(() -> root("<xsl:for-each-group select=\"*\" group-starting-with=\"x[current-group()]\"/>", "<x/>")))
                .isEqualTo("XTSE1060");
        assertThat(error(() -> root("<xsl:for-each-group select=\"1\" group-adjacent=\"(1, 2)\"/>", null))).isEqualTo("XTTE1100");
        assertThat(error(() -> root("<xsl:for-each-group select=\"1\"/>", null))).isEqualTo("XTSE1080");
        assertThat(error(() -> root("<xsl:for-each-group select=\"1\" group-starting-with=\"x\" composite=\"yes\"/>", null)))
                .isEqualTo("XTSE1090");
    }

    // ------------------------------------------------------------------ keys

    private static final String PEOPLE = "<r><p id='a' city='Brno'><n>x</n></p><p id='b' city='Praha'/>"
            + "<s><p id='c' city='Brno'/></s></r>";

    @Test
    void keyFindsTheNodesOfEachValueInDocumentOrderOnce() {
        String main = sheet("<xsl:key name=\"city\" match=\"p\" use=\"@city\"/>"
                + "<xsl:template match=\"/\"><xsl:value-of select=\"key('city', ('Praha', 'Brno', 'Brno'))/@id\" separator=\"\"/>|"
                + "<xsl:value-of select=\"key('city', 'Brno', /r/s)/@id\"/>|<xsl:value-of select=\"count(key('city', 'Wien'))\"/>|"
                + "<xsl:value-of select=\"count(key('city', ('Brno', 'Praha', 'Brno')))\"/></xsl:template>");
        assertThat(run(main, PEOPLE)).isEqualTo("abc|c|0|3");
    }

    @Test
    void keyValuesCompareByTypeAndNaNNeverMatches() {
        String main = sheet("<xsl:key name=\"n\" match=\"p\" use=\"xs:integer(substring(@id, 2))\"/>"
                + "<xsl:key name=\"s\" match=\"p\" use=\"@id\"/>"
                + "<xsl:key name=\"nan\" match=\"p\" use=\"number(@id)\"/>"
                + "<xsl:template match=\"/\"><xsl:value-of select=\"count(key('n', 2.0)), count(key('n', '2')),"
                + " count(key('s', xs:untypedAtomic('p2'))), count(key('nan', xs:double('NaN')))\"/></xsl:template>");
        assertThat(run(main, "<r><p id='p1'/><p id='p2'/></r>")).isEqualTo("1 0 1 0");
    }

    @Test
    void keysIndexAttributesNamespaceNodesAndSeveralDeclarations() {
        String main = sheet("<xsl:key name=\"k\" match=\"@city\" use=\".\"/><xsl:key name=\"k\" match=\"n\" use=\"'x'\"/>"
                + "<xsl:key name=\"ns\" match=\"namespace-node()\" use=\"name()\"/>"
                + "<xsl:template match=\"/\"><xsl:value-of select=\"key('k', 'Brno')/../@id, name(key('k', 'x')),"
                + " count(key('ns', 'q'))\"/></xsl:template>");
        assertThat(run(main, PEOPLE.replace("<s>", "<s xmlns:q='q'>"))).isEqualTo("a c n 2");
    }

    @Test
    void aKeyMayDriveAMatchPatternAndAKeysContentGivesItsValues() {
        String main = sheet("<xsl:key name=\"c\" match=\"p\"><xsl:sequence select=\"@city\"/></xsl:key>"
                + "<xsl:template match=\"key('c', 'Praha')\"><hit/></xsl:template><xsl:template match=\"text()\"/>");
        assertThat(run(main, PEOPLE)).isEqualTo("<hit/>");
    }

    @Test
    void keyErrorsAreTheSpecsCodes() {
        String k = "<xsl:key name=\"k\" match=\"p\" use=\"@id\"/>";
        assertThat(error(() -> run(sheet(k + "<xsl:template match=\"/\"><xsl:sequence select=\"key('nope', 'a')\"/></xsl:template>"),
                PEOPLE))).isEqualTo("XTDE1260");
        assertThat(error(() -> run(sheet(k + "<xsl:template match=\"/\"><xsl:variable name=\"e\" as=\"element()\"><e/></xsl:variable>"
                + "<xsl:sequence select=\"key('k', 'a', $e)\"/></xsl:template>"), PEOPLE))).isEqualTo("XTDE1270");
        assertThat(error(() -> run(sheet("<xsl:key name=\"k\" match=\"p\" use=\"key('k', 'a')\"/>"
                + "<xsl:template match=\"/\"><xsl:sequence select=\"key('k', 'a')\"/></xsl:template>"), PEOPLE)))
                .isEqualTo("XTDE0640");
        assertThat(error(() -> run(sheet("<xsl:key name=\"k\" match=\"p\"/><xsl:template match=\"/\"/>"), PEOPLE)))
                .isEqualTo("XTSE1205");
        assertThat(error(() -> run(sheet("<xsl:key name=\"k\" match=\"p\" use=\".\" collation=\"urn:no\"/>"
                + "<xsl:template match=\"/\"/>"), PEOPLE))).isEqualTo("XTSE1210");
        assertThat(error(() -> run(sheet(k + "<xsl:key name=\"k\" match=\"s\" use=\".\" composite=\"yes\"/>"
                + "<xsl:template match=\"/\"/>"), PEOPLE))).isEqualTo("XTSE1222");
    }

    @Test
    void aKeysIndexCountsAgainstTheBuiltBytes() {
        String main = sheet("<xsl:key name=\"k\" match=\"i\" use=\"string(.)\"/><xsl:template match=\"/\">"
                + "<xsl:value-of select=\"count(key('k', '7'))\"/></xsl:template>");
        String xml = "<r>" + "<i>abcdefghijklmnopqrstuvwxyz</i>".repeat(1) + "<i>7</i>"
                + java.util.stream.IntStream.range(0, 20_000).mapToObj(i -> "<i>" + i + "</i>").reduce("", String::concat) + "</r>";
        assertThat(run(main, xml)).isEqualTo("2");
        Options small = Options.defaults().limits(Limits.defaults().builtBytes(5L << 19));
        String unkeyed = sheet("<xsl:template match=\"/\"><xsl:value-of select=\"count(//i[. = '7'])\"/></xsl:template>");
        assertThat(run(unkeyed, small, xml)).isEqualTo("2");
        assertThat(error(() -> run(main, small, xml))).isEqualTo("LIMIT-BUILT");
    }

    @Test
    void searchingTheSameValueAgainBuildsNothingMore() {
        String main = sheet("<xsl:key name=\"k\" match=\"i\" use=\".\"/><xsl:template match=\"/\"><xsl:variable name=\"d\" select=\"/\"/>"
                + "<xsl:value-of select=\"sum((1 to 2000) ! count(key('k', '7', $d))), count(key('k', '7', /*))\"/></xsl:template>");
        String xml = "<r>" + "<i>7</i>".repeat(1000) + "</r>";
        Options small = Options.defaults().limits(Limits.defaults().builtBytes(4L << 20));
        assertThat(run(main, small, xml)).isEqualTo("2000000 1000");
    }

    // ------------------------------------------------------------------ numbering

    private static final String BOOK = "<book><ch><t/><s><t/></s><s><t/><t/></s></ch><ch><s><t/></s></ch></book>";

    @Test
    void numberingByLevelCountAndFrom() {
        String main = sheet("<xsl:template match=\"t\"><xsl:number/>,<xsl:number level=\"multiple\" count=\"ch|s|t\"/>,"
                + "<xsl:number level=\"any\"/>,<xsl:number level=\"any\" from=\"ch\"/>;</xsl:template>");
        assertThat(run(main, BOOK)).isEqualTo("1,1.1,1,1;1,1.2.1,2,2;1,1.3.1,3,3;2,1.3.2,4,4;1,2.1.1,5,1;");
        String chapters = sheet("<xsl:template match=\"t\"><xsl:number count=\"ch\" from=\"s\"/>.</xsl:template>");
        assertThat(run(chapters, BOOK)).isEqualTo("1.....");
    }

    @Test
    void theDefaultCountIsTheNameOfTheNumberedNode() {
        String main = sheet("<xsl:template match=\"*/*\"><xsl:number/></xsl:template>");
        assertThat(run(main, "<r><a/><b/><a/><b/><b/></r>")).isEqualTo("11223");
    }

    @Test
    void formatTokensAndTheConversionAttributes() {
        assertThat(root("<xsl:number value=\"5, 13, 7\" format=\"A-001(i)\"/>", null)).isEqualTo("E-013(vii)");
        assertThat(root("<xsl:number value=\"1234567\" grouping-separator=\",\" grouping-size=\"3\"/>", null)).isEqualTo("1,234,567");
        assertThat(root("<xsl:number value=\"28\" format=\"a\"/>|<xsl:number value=\"1999\" format=\"I\"/>", null)).isEqualTo("ab|MCMXCIX");
        assertThat(root("<xsl:number value=\"121\" format=\"Ww\"/>|<xsl:number value=\"22\" format=\"w\" ordinal=\"yes\"/>"
                + "|<xsl:number value=\"113\" format=\"1\" ordinal=\"yes\"/>|<xsl:number value=\"121\" format=\"Ww\" ordinal=\"yes\"/>"
                + "|<xsl:number value=\"0, 20\" format=\"&#x4e00;\"/>", null))
                .isEqualTo("One Hundred and Twenty One|twenty-second|113th|One Hundred and Twenty-First|\u3007.\u4e8c\u5341");
        assertThat(root("<xsl:number value=\"0, 3, 23\" format=\"&#x2460;\"/>|<xsl:number value=\"12\" format=\"&#x0661;\"/>",
                null)).isEqualTo("\u24ea.\u2462.\u3253|\u0661\u0662");
        assertThat(root("<xsl:number value=\"1, 1, 1, 1\" start-at=\"3 0 -1\"/>|<xsl:number value=\"2.5\" format=\"(1)\"/>", null))
                .isEqualTo("3.0.-1.-1|(3)");
    }

    @Test
    void numberWritesEachNumberAsFormatIntegerWritesIt() {
        String tokens = "'1', '01', '\u0661', 'a', 'A', 'i', 'I', 'w', 'W', 'Ww', '\u03b1', '\u2460', '\u2474', '\u2488', '\u2776', "
                + "'\u2160', '\u4e00', 'x'";
        String sheet = "<xsl:for-each select=\"" + tokens + "\"><xsl:variable name=\"t\" select=\".\"/>"
                + "<xsl:for-each select=\"(0 to 30, 99, 100, 121, 1999, 5000, 123456789)\">"
                + "<xsl:variable name=\"n\"><xsl:number value=\".\" format=\"{$t}\"/></xsl:variable>"
                + "<xsl:if test=\"string($n) ne format-integer(., $t)\"><xsl:value-of select=\"$t, ., $n, format-integer(., $t)\"/>;"
                + "</xsl:if></xsl:for-each></xsl:for-each>";
        assertThat(root(sheet, null)).isEmpty();
        assertThat(root("<xsl:number value=\"121\" format=\"Ww\"/>|<xsl:number value=\"2, 3\" format=\"&#x2776;\"/>"
                + "|<xsl:number value=\"3\" format=\"&#x2160;\"/>|<xsl:value-of select=\"format-integer(18, '&#x3b1;')\"/>", null))
                .isEqualTo("One Hundred and Twenty One|\u2777.\u2778|\u2162|\u03c2");
    }

    @Test
    void numberWritesWordsInTheLanguageOfLang() {
        assertThat(root("<xsl:number value=\"3\" format=\"w\" lang=\"de\"/>|<xsl:number value=\"10\" format=\"w\" lang=\"de-AT\""
                + " ordinal=\"-er\"/>|<xsl:number value=\"2\" format=\"Ww\" lang=\"it\"/>|<xsl:number value=\"2\" format=\"w\""
                + " lang=\"cs\"/>|<xsl:number value=\"2\" format=\"1\" lang=\"de\" ordinal=\"yes\"/>", null))
                .isEqualTo("drei|zehnter|Due|two|2.");
        assertThat(error(() -> root("<xsl:number value=\"1\" grouping-separator=\"{'::'}\" grouping-size=\"3\"/>", null)))
                .isEqualTo("XTDE0030");
    }

    @Test
    void numberErrorsAndXslt10Behaviour() {
        assertThat(error(() -> root("<xsl:number value=\"-1\"/>", null))).isEqualTo("XTDE0980");
        assertThat(error(() -> root("<xsl:number value=\"'x'\"/>", null))).isEqualTo("XTDE0980");
        assertThat(run("<xsl:stylesheet " + XSL + " version=\"1.0\"><xsl:output omit-xml-declaration=\"yes\"/>"
                + "<xsl:template match=\"/\"><xsl:number value=\"'x'\"/>|<xsl:number value=\"(4, 5)\"/></xsl:template>"
                + "</xsl:stylesheet>", "<x/>")).isEqualTo("NaN|4");
        assertThat(error(() -> root("<xsl:number value=\"1\" level=\"any\"/>", null))).isEqualTo("XTSE0975");
        assertThat(error(() -> root("<xsl:number select=\"1\"/>", null))).isEqualTo("XTTE1000");
        assertThat(error(() -> root("<xsl:for-each select=\"1\"><xsl:number/></xsl:for-each>", null))).isEqualTo("XTTE0990");
        assertThat(error(() -> root("<xsl:number value=\"1\" letter-value=\"other\"/>", null))).isEqualTo("XTSE0020");
        assertThat(error(() -> root("<xsl:number value=\"1\" start-at=\"{'x'}\"/>", null))).isEqualTo("XTDE0030");
    }

    @Test
    void aDecimalIsRoundedWithAllItsDigits() {
        assertThat(root("<xsl:number value=\"12345678901234567890.5, 2.5, 0.49\" format=\"1 1\"/>", null))
                .isEqualTo("12345678901234567891 3 0");
    }

    @Test
    void numberingChargesTheNumbersItHoldsAndTheDigitsItWrites() {
        String many = sheet("<xsl:template match=\"/\"><xsl:number value=\"(1 to 1000000) ! 1\"/></xsl:template>");
        String joined = sheet("<xsl:template match=\"/\"><xsl:value-of select=\"(1 to 1000000) ! 1\" separator=\".\"/></xsl:template>");
        assertThat(run(joined, built(30L << 20), "<x/>")).hasSize(1_999_999);
        assertThat(error(() -> run(many, built(30L << 20), "<x/>"))).isEqualTo("LIMIT-BUILT");

        // each of these would write more characters than a string holds: the limit stops it first
        String xml = "<x f='" + "0".repeat(200_000) + "1'/>";
        String wide = sheet("<xsl:template match=\"/\"><xsl:number value=\"1 to 20000\" format=\"{/x/@f}\"/></xsl:template>");
        assertThat(run(wide.replace("1 to 20000", "1 to 3"), built(64L << 20), xml)).hasSize(3 * 200_002 - 1);
        assertThat(error(() -> run(wide, built(64L << 20), xml))).isEqualTo("LIMIT-BUILT");
        String grouped = sheet("<xsl:template match=\"/\"><xsl:number value=\"1 to 20000\" format=\"{/x/@f}\""
                + " grouping-separator=\",\" grouping-size=\"1\"/></xsl:template>");
        assertThat(run(grouped.replace("1 to 20000", "1 to 2"), built(64L << 20), xml)).hasSize(2 * 400_001 + 1);
        assertThat(error(() -> run(grouped, built(64L << 20), xml))).isEqualTo("LIMIT-BUILT");
    }

    /** The bytes this thread has allocated so far, as the JVM's management interface counts them. */
    private static long allocated() {
        try {
            // by reflection: the engine's module does not read the JVM's management modules
            Object threads = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null);
            return (long) Class.forName("com.sun.management.ThreadMXBean").getMethod("getCurrentThreadAllocatedBytes").invoke(threads);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void numberingChargesAHugeIntegerBeforeWritingIt() {
        // 2^(2^22) has some 1.26 million digits, megabytes to write: the charge before them stops it before they are made
        List<Object> huge = List.of(BigInteger.ONE.shiftLeft(1 << 22));
        // a first huge number, so that the classes it loads are not counted
        assertThatThrownBy(() -> Numbering.format(huge, Numbering.parse("1"), false, null, "en", ',', 3, n -> {
            if (n > 1_000_000) throw new IllegalStateException("over");
        })).hasMessage("over");
        for (String format : new String[] {"1", "w", "i", "\u2460"}) {
            long before = allocated();
            assertThatThrownBy(() -> Numbering.format(huge, Numbering.parse(format), format.equals("w"), null, "en", ',', 3, n -> {
                if (n > 1_000_000) throw new IllegalStateException("over");
            })).hasMessage("over");
            assertThat(allocated() - before).as(format).isLessThan(500_000);
        }
        // the charge is never below what is written, however the digits are grouped
        BigInteger big = BigInteger.TEN.pow(200).subtract(BigInteger.ONE);
        for (Object n : List.of(big, big.negate(), big.multiply(big))) {
            for (String format : new String[] {"1", "001", "w", "Ww", "a", "\u2460", "1;o"}) {
                for (int size : new int[] {0, 1, 3}) {
                    long[] charged = {0};
                    String out = Numbering.format(List.of(n), Numbering.parse(format.replace(";o", "")), format.endsWith(";o"), null,
                            "en", '\u2009', size, c -> charged[0] += c);
                    assertThat(charged[0]).as(format + " " + size).isGreaterThanOrEqualTo(2L * out.length());
                }
            }
        }
    }

    @Test
    void numberingEverySiblingInOrderVisitsEachOnce() {
        String xml = "<r>" + "<i/>".repeat(20_000) + "</r>";
        String single = sheet("<xsl:template match=\"/\"><xsl:for-each select=\"*/i\"><xsl:number/>,</xsl:for-each></xsl:template>");
        String any = single.replace("<xsl:number/>", "<xsl:number level=\"any\"/>");
        for (String main : new String[] {single, any}) {
            String out = run(main, fuel(2_000_000), xml);
            assertThat(out).startsWith("1,2,3,").endsWith(",19999,20000,");
        }
        String multiple = sheet("<xsl:template match=\"/\"><xsl:for-each select=\"*/g/i\">"
                + "<xsl:number level=\"multiple\" count=\"*\"/>,</xsl:for-each></xsl:template>");
        String out = run(multiple, fuel(2_000_000), "<r><g>" + "<i/>".repeat(20_000) + "</g></r>");
        assertThat(out).startsWith("1.1.1,1.1.2,").endsWith(",1.1.20000,");
        String filtered = single.replace("<xsl:number/>", "<xsl:number count=\"i[true()]\"/>");
        assertThat(error(() -> run(filtered, fuel(2_000_000), xml))).isEqualTo("LIMIT-FUEL");
    }
}
