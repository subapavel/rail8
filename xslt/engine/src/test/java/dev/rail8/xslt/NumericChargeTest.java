package dev.rail8.xslt;

import dev.rail8.xslt.run.Limit;
import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.regex.Regexes;
import org.junit.jupiter.api.Test;

import javax.xml.namespace.QName;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * Numeric operations, and the comparisons, conversions and parsing of numbers, charge fuel and built bytes by the size of
 * their operands and of their result before they compute it. Each test builds a number that a run holds within its limits,
 * then applies one operation whose result or work passes them.
 */
class NumericChargeTest {

    /** An integer of 137 216 bits: 99999999999999999999 squared eleven times. */
    private static final String X = "fold-left(1 to 11, 99999999999999999999, function($x, $i) { $x * $x })";

    /** A decimal of 38 912 digits, one followed by zeros, held as a 1 and a scale: 1E+19 squared eleven times. */
    private static final String D = "fold-left(1 to 11, 10000000000000000000 div 1, function($x, $i) { $x * $x })";

    /** Built bytes that hold {@link #X} or {@link #D} and what made them, but not one more value of that size. */
    private static final Limits BUILT = Limits.defaults().builtBytes(40L << 10);

    /** Fuel that pays for making {@link #X} or {@link #D}, but not for writing either as text. */
    private static final Limits FUEL = Limits.defaults().fuel(1_500_000);

    private static Engine engine() {
        return new Engine(new Host(InstantSource.fixed(Instant.parse("2026-01-01T00:00:00Z")), ZoneOffset.UTC,
                Diagnostics.discard()), Limits.defaults());
    }

    private static Program compile(String text, Limits limits) {
        return engine().compile(Source.xpath(text, Map.of(), Files.none(), Options.defaults().limits(limits)));
    }

    private static List<String> run(String text, Limits limits) {
        return compile(text, limits).run(Input.absent(), Want.strings(10), Bindings.none());
    }

    private static void assertLimit(String text, Limits limits, String code) {
        RunError e = catchThrowableOfType(RunError.class, () -> run(text, limits));
        assertThat(e).as(text).isNotNull();
        assertThat(e.kind()).isEqualTo(RunError.Kind.LIMIT);
        assertThat(e.code()).isEqualTo(new QName(XmlError.ENGINE_CODES, code));
    }

    /** {@code use} of {@code $x} bound to {@code value} ends with {@code code}, while the run that only makes it does not. */
    private static void assertOver(String value, String use, Limits limits, String code) {
        assertThat(run("let $x := " + value + " return $x > 0", limits)).containsExactly("true");
        assertLimit("let $x := " + value + " return " + use, limits, code);
    }

    // ----- operations whose result grows

    @Test
    void integerMultiplicationChargesItsProduct() {
        assertThat(run("count(" + X + ")", BUILT)).containsExactly("1");
        assertLimit("count(fold-left(1 to 12, 99999999999999999999, function($x, $i) { $x * $x }))", BUILT, "LIMIT-BUILT");
    }

    @Test
    void integerAdditionSubtractionAndNegationChargeTheirResult() {
        assertOver(X, "$x + $x > 0", BUILT, "LIMIT-BUILT");
        assertOver(X, "$x - 1 > 0", BUILT, "LIMIT-BUILT");
        assertOver(X, "-$x < 0", BUILT, "LIMIT-BUILT");
        assertOver(X, "abs(0 - $x) > 0", BUILT, "LIMIT-BUILT");
    }

    @Test
    void integerDivisionChargesItsQuotient() {
        assertOver(X, "$x idiv 3 > 0", BUILT, "LIMIT-BUILT");
        assertOver(X, "$x div 3 > 0", BUILT, "LIMIT-BUILT");
    }

    @Test
    void integerModulusChargesTheWorkOfItsDivision() {
        assertOver(X, "sum((1 to 5000) ! ($x mod 7))", FUEL, "LIMIT-FUEL");
    }

    @Test
    void aSumAndAnAverageChargeTheirTotals() {
        assertOver(X, "sum(($x, $x)) > 0", BUILT, "LIMIT-BUILT");
        assertOver(X, "avg(($x, $x)) > 0", BUILT, "LIMIT-BUILT");
    }

    @Test
    void decimalMultiplicationChargesTheDigitsOfItsProduct() {
        assertThat(run("count(" + D + ")", BUILT)).containsExactly("1");
        assertLimit("count(fold-left(1 to 12, 10000000000000000000 div 1, function($x, $i) { $x * $x }))", BUILT, "LIMIT-BUILT");
    }

    @Test
    void decimalOperationsChargeTheDigitsTheirOperandsAreAlignedTo() {
        assertOver(D, "$x + 0.1 > 0", BUILT, "LIMIT-BUILT");
        assertOver(D, "$x - 0.1 > 0", BUILT, "LIMIT-BUILT");
        assertOver(D, "-$x < 0", BUILT, "LIMIT-BUILT");
        assertOver(D, "$x div 3 > 0", BUILT, "LIMIT-BUILT");
        assertOver(D, "$x idiv 0.3 > 0", BUILT, "LIMIT-BUILT");
        assertOver(D, "$x mod 0.3 >= 0", BUILT, "LIMIT-BUILT");
        assertOver(D, "sum(($x, 0.1)) > 0", BUILT, "LIMIT-BUILT");
    }

    @Test
    void roundingChargesTheDigitsOfItsResult() {
        assertOver(D, "round($x, 2) > 0", BUILT, "LIMIT-BUILT");
        assertOver(D, "round-half-to-even($x, 2) > 0", BUILT, "LIMIT-BUILT");
        assertOver(D, "floor($x) > 0", BUILT, "LIMIT-BUILT");
        assertOver(D, "ceiling($x) > 0", BUILT, "LIMIT-BUILT");
        assertOver(D, "abs(0 - $x) > 0", BUILT, "LIMIT-BUILT");
    }

    @Test
    void aDurationScaledByALargeDecimalChargesTheWork() {
        assertOver("xs:decimal('1.' || string-join((1 to 4000) ! '0000000001'))", "xs:dayTimeDuration('PT1S') * $x",
                Limits.defaults().fuel(3_000_000), "LIMIT-FUEL");
    }

    // ----- conversions, comparisons and parsing

    @Test
    void castsBetweenDecimalAndIntegerChargeTheirResult() {
        assertOver(D, "xs:integer($x) > 0", BUILT, "LIMIT-BUILT");
    }

    @Test
    void writingALargeNumberAsTextChargesItAtEverySite() {
        assertOver(X, "string-length(string($x))", FUEL, "LIMIT-FUEL");
        assertOver(X, "string-length(xs:string($x))", FUEL, "LIMIT-FUEL");
        assertOver(X, "string-length(concat($x, ''))", FUEL, "LIMIT-FUEL");
        assertOver(D, "string-length(string($x))", FUEL, "LIMIT-FUEL");
        assertLimit(X, FUEL, "LIMIT-FUEL");
        Program serialized = compile(X, FUEL);
        RunError e = catchThrowableOfType(RunError.class,
                () -> serialized.run(Input.absent(), Want.serialized(new ByteArrayOutputStream(), 1L << 30), Bindings.none()));
        assertThat(e).isNotNull();
        assertThat(e.code()).isEqualTo(new QName(XmlError.ENGINE_CODES, "LIMIT-FUEL"));
        String sheet = """
                <xsl:stylesheet version="3.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform">
                  <xsl:template name="xsl:initial-template"><a><xsl:value-of select="%s"/></a></xsl:template>
                </xsl:stylesheet>""".formatted(X);
        Program valueOf = engine().compile(Source.stylesheet("file:///main.xsl",
                Files.of(Map.of("file:///main.xsl", sheet.getBytes(StandardCharsets.UTF_8))), Files.none(),
                Options.defaults().limits(FUEL)));
        e = catchThrowableOfType(RunError.class,
                () -> valueOf.run(Input.absent(), Want.serialized(new ByteArrayOutputStream(), 1L << 30), Bindings.none()));
        assertThat(e).isNotNull();
        assertThat(e.code()).isEqualTo(new QName(XmlError.ENGINE_CODES, "LIMIT-FUEL"));
    }

    @Test
    void formattingALargeNumberChargesItsDigits() {
        assertOver(X, "string-length(format-number($x, '0'))", FUEL, "LIMIT-FUEL");
        assertOver(X, "string-length(format-integer($x, '1'))", FUEL, "LIMIT-FUEL");
    }

    @Test
    void aLongHtmlVersionIsChargedWhereItIsRead() {
        assertOver("xs:untypedAtomic('5.' || string-join((1 to 2000) ! '0000000000'))",
                "count((1 to 300) ! serialize(parse-xml('<a/>'), map { 'method': 'html', 'html-version': $x }))", FUEL, "LIMIT-FUEL");
        String params = "parse-xml('<output:serialization-parameters xmlns:output=\"http://www.w3.org/2010/xslt-xquery-serialization\">"
                + "<output:html-version value=\"5.' || string-join((1 to 2000) ! '0000000000') || '\"/></output:serialization-parameters>')/*";
        assertThat(run("let $p := " + params + " return string-length(serialize(parse-xml('<a/>'), $p)) > 0", FUEL)).containsExactly("true");
        assertLimit("let $p := " + params + " return count((1 to 300) ! serialize(parse-xml('<a/>'), $p))", FUEL, "LIMIT-FUEL");
    }

    @Test
    void aLongVersionInAStylesheetIsChargedWhenItIsCompiled() {
        String digits = "1" + "0".repeat(200_000);
        Limits fuel = Limits.defaults().fuel(1_000_000);
        for (String root : List.of("xsl:stylesheet version=\"" + digits + "\"",
                "xsl:package name=\"urn:p\" package-version=\"" + digits + "\" version=\"3.0\"")) {
            String sheet = "<" + root + " xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\">"
                    + "<xsl:template name=\"xsl:initial-template\"><a/></xsl:template></" + root.substring(0, root.indexOf(' ')) + ">";
            BuildError e = catchThrowableOfType(BuildError.class, () -> engine().compile(Source.stylesheet("file:///main.xsl",
                    Files.of(Map.of("file:///main.xsl", sheet.getBytes(StandardCharsets.UTF_8))), Files.none(),
                    Options.defaults().limits(fuel))));
            assertThat(e).as(root.substring(0, 20)).isNotNull();
            assertThat(e.code()).isEqualTo(new QName(XmlError.ENGINE_CODES, "LIMIT-FUEL"));
        }
    }

    @Test
    void writingADecimalChargesCuttingItsTrailingZeros() {
        assertOver("xs:decimal(fold-left(1 to 12, 10000000000, function($a, $i) { $a * $a }))", "string-length(string($x))",
                Limits.defaults().fuel(3_500_000), "LIMIT-FUEL");
    }

    @Test
    void parsingALongNumeralChargesItsLength() {
        String digits = "string-join((1 to 2000) ! '1234567890')";
        Limits fuel = Limits.defaults().fuel(300_000);
        assertThat(run("string-length(" + digits + ")", fuel)).containsExactly("20000");
        assertLimit("xs:integer(" + digits + ") > 0", fuel, "LIMIT-FUEL");
        assertLimit("xs:decimal(" + digits + ") > 0", fuel, "LIMIT-FUEL");
        assertLimit("xs:decimal(" + digits + " || '.5') > 0", fuel, "LIMIT-FUEL");
    }

    @Test
    void aLongNumeralInTheInputIsChargedWhereTheRunReadsIt() {
        byte[] xml = ("<a>" + "1234567890".repeat(2_000) + "</a>").getBytes(StandardCharsets.UTF_8);
        Input input = Input.of(() -> new java.io.ByteArrayInputStream(xml), xml.length, xml.length);
        Limits fuel = Limits.defaults().fuel(300_000);
        assertThat(compile("string-length(/a)", fuel).run(input, Want.strings(1), Bindings.none())).containsExactly("20000");
        for (String text : List.of("xs:integer(/a) > 0", "/a cast as xs:decimal > 0")) {
            RunError e = catchThrowableOfType(RunError.class, () -> compile(text, fuel).run(input, Want.strings(1), Bindings.none()));
            assertThat(e).as(text).isNotNull();
            assertThat(e.code()).isEqualTo(new QName(XmlError.ENGINE_CODES, "LIMIT-FUEL"));
        }
    }

    @Test
    void comparingLargeNumbersChargesTheirSize() {
        assertOver(X, "let $y := $x + 1 return count((1 to 10000)[$x eq $y])", FUEL, "LIMIT-FUEL");
        assertOver(X, "count(distinct-values((1 to 1000) ! $x))", FUEL, "LIMIT-FUEL");
        assertOver(D, "let $y := $x + 0.1 return count((1 to 100)[$x lt $y])", FUEL, "LIMIT-FUEL");
        assertOver(X, "let $d := xs:decimal($x) return count((1 to 300)[$d + 0.5 gt $d])", FUEL, "LIMIT-FUEL");
        assertOver(X, "let $d := xs:decimal($x) return count((1 to 300) ! (1, 2)[$d + 0.5])", FUEL, "LIMIT-FUEL");
        assertOver(D, "let $big := xs:decimal(fold-left(1 to 11, 10000000000000000000, function($a, $i) { $a * $a })) "
                + "return let $m := map { $big: 1 } return count((1 to 300)[exists($m($x))])", Limits.defaults().fuel(6_000_000),
                "LIMIT-FUEL");
    }

    @Test
    void aLargeDecimalAsADoubleChargesItsSize() {
        String d = "xs:decimal('0.' || string-join((1 to 2000) ! '1234567890'))";
        assertOver(d, "count((1 to 300)[number($x) gt 0])", FUEL, "LIMIT-FUEL");
        assertOver(d, "count((1 to 300)[$x + 1e0 gt 0])", FUEL, "LIMIT-FUEL");
        assertOver(d, "count((1 to 300)[xs:float($x) gt 0])", FUEL, "LIMIT-FUEL");
    }

    @Test
    void aRangePastALongChargesEachIntegerItGives() {
        assertOver(X, "count(for $i in $x to $x + 10000 return 1)", FUEL, "LIMIT-FUEL");
    }

    @Test
    void aLongNumeralInTheSourceIsChargedWhenItIsCompiled() {
        Limits fuel = Limits.defaults().fuel(1_000_000);
        for (String literal : List.of("1".repeat(200_000), "1".repeat(200_000) + ".5")) {
            BuildError e = catchThrowableOfType(BuildError.class, () -> compile(literal + " > 0", fuel));
            assertThat(e).as(literal.length() + " digits").isNotNull();
            assertThat(e.code()).isEqualTo(new QName(XmlError.ENGINE_CODES, "LIMIT-FUEL"));
        }
        assertThat(run("1" + "0".repeat(100) + " > 0", fuel)).containsExactly("true");
    }

    @Test
    void aFoldPastItsLimitLeavesTheRestOfTheCompileItsAccount() {
        String product = String.join(" * ", java.util.Collections.nCopies(200, "99999999999999999999"));
        String sheet = """
                <xsl:stylesheet version="3.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform">
                  <xsl:template match="/"><a><xsl:value-of select="if (exists(/*)) then (%s) gt 0 else 0"/></a></xsl:template>
                  <xsl:template name="xsl:initial-template"><a><xsl:value-of select="1%s > 0"/></a></xsl:template>
                </xsl:stylesheet>""".formatted(product, "0".repeat(100));
        Program p = engine().compile(Source.stylesheet("file:///main.xsl",
                Files.of(Map.of("file:///main.xsl", sheet.getBytes(StandardCharsets.UTF_8))), Files.none(),
                Options.defaults().limits(BUILT)));
        assertThat(p.run(Input.absent(), Want.strings(10), Bindings.none())).containsExactly("true");
    }

    // ----- the run's accounts

    @Test
    void oneChargePastWhatIsLeftEndsTheRunAtOnce() {
        Run run = new Run(InstantSource.fixed(Instant.EPOCH), 1_000, 1_000_000_000L, 100, 1_000, 1_000_000_000L,
                new Regexes(dev.rail8.xslt.regex.RegexLimits.defaults()));
        assertThat(catchThrowableOfType(Limit.class, () -> run.charge(1_001)).code()).isEqualTo("LIMIT-FUEL");
        assertThat(catchThrowableOfType(Limit.class, () -> run.chargeBuilt(1_001)).code()).isEqualTo("LIMIT-BUILT");
    }
}
