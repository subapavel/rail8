package dev.rail8.xslt.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import dev.rail8.xslt.RunError;
import dev.rail8.xslt.XmlError;
import dev.rail8.xslt.regex.Meter;
import dev.rail8.xslt.regex.RegexLimits;
import dev.rail8.xslt.regex.RegexRun;
import dev.rail8.xslt.regex.Regexes;
import dev.rail8.xslt.schema.XsdVersion;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DecimalValue;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Namespaces;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.QNameValue;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The rules of XML Schema Part 2 for simple types, each met and broken, under 1.1 and, where 1.0 differs, under 1.0. */
class SimpleTypesTest {

    private static final XsdVersion V10 = XsdVersion.V1_0;
    private static final XsdVersion V11 = XsdVersion.V1_1;
    private static final NamespaceLookup NS = p -> switch (p) {
        case "a" -> "urn:a";
        case "b" -> "urn:b";
        case "" -> "";
        default -> null;
    };

    /** A step that throws the rule it breaks. */
    @FunctionalInterface
    interface Step { Object run() throws TypeProblem; }

    private static SimpleType b(BuiltInType t) { return SimpleTypes.builtIn(t); }

    private static Facet f(String kind, String value) { return new Facet(new QName(Namespaces.XS, kind, "xs"), value, false, NS, null, 7); }

    private static Facet f(String kind, String value, int where) { return new Facet(new QName(Namespaces.XS, kind, "xs"), value, false, NS, null, where); }

    private static Facet fixed(String kind, String value) { return new Facet(new QName(Namespaces.XS, kind, "xs"), value, true, NS, null, 7); }

    private static final Regexes REGEXES = new Regexes(RegexLimits.defaults());
    private static final Meter METER = units -> { };
    private static final RegexRun RUN = new RegexRun(RegexLimits.defaults(), METER);

    private static SimpleType restrict(SimpleType base, List<Facet> facets, XsdVersion v) throws TypeProblem {
        return SimpleTypes.restrict(base, facets, v, REGEXES, METER);
    }

    private static SimpleType r(SimpleType base, Facet... facets) throws TypeProblem { return restrict(base, List.of(facets), V11); }

    private static SimpleType r10(SimpleType base, Facet... facets) throws TypeProblem { return restrict(base, List.of(facets), V10); }

    private static Object v(SimpleType t, String lexical) throws TypeProblem { return SimpleTypes.value(t, lexical, NS, RUN); }

    private static String problem(Step step) {
        try {
            step.run();
        } catch (TypeProblem p) {
            return p.code();
        }
        return "ok";
    }

    private static String check(SimpleType t, String lexical) { return problem(() -> v(t, lexical)); }

    private static void valid(SimpleType t, String... lexicals) {
        for (String l : lexicals) assertThat(check(t, l)).as("'%s'", l).isEqualTo("ok");
    }

    private static void invalid(SimpleType t, String code, String... lexicals) {
        for (String l : lexicals) assertThat(check(t, l)).as("'%s'", l).isEqualTo(code);
    }

    // ------------------------------------------------------------------ built-in types

    @Test
    void builtInTypesAreSingletonsWithTheirVariety() {
        assertThat(b(BuiltInType.INT)).isSameAs(b(BuiltInType.INT));
        assertThat(b(BuiltInType.INT).variety()).isEqualTo(BuiltInType.Variety.ATOMIC);
        assertThat(b(BuiltInType.INT).primitive()).isEqualTo(BuiltInType.DECIMAL);
        assertThat(b(BuiltInType.INT).base()).isSameAs(b(BuiltInType.LONG));
        assertThat(b(BuiltInType.DECIMAL).base()).isSameAs(b(BuiltInType.ANY_ATOMIC_TYPE));
        assertThat(b(BuiltInType.ANY_SIMPLE_TYPE).base()).isSameAs(b(BuiltInType.ANY_TYPE));
        assertThat(b(BuiltInType.NMTOKENS).variety()).isEqualTo(BuiltInType.Variety.LIST);
        assertThat(b(BuiltInType.NMTOKENS).item()).isSameAs(b(BuiltInType.NMTOKEN));
        assertThat(b(BuiltInType.ERROR).members()).isEmpty();
        assertThat(b(BuiltInType.STRING).builtIn()).isEqualTo(BuiltInType.STRING);
        assertThat(b(BuiltInType.STRING).version()).isEqualTo(V11);
        assertThat(SimpleTypes.builtIn(BuiltInType.STRING, V10).version()).isEqualTo(V10);
    }

    @Test
    void builtInDerivedTypesHaveTheirLexicalAndValueSpaces() throws TypeProblem {
        valid(b(BuiltInType.BYTE), "127", "-128", " +5 ", "-0");
        invalid(b(BuiltInType.BYTE), "cvc-datatype-valid", "128", "-129", "1.0", "", "1 2");
        valid(b(BuiltInType.UNSIGNED_LONG), "18446744073709551615", "-0");
        invalid(b(BuiltInType.UNSIGNED_LONG), "cvc-datatype-valid", "18446744073709551616", "-1");
        valid(b(BuiltInType.POSITIVE_INTEGER), "1", "+0001");
        invalid(b(BuiltInType.POSITIVE_INTEGER), "cvc-datatype-valid", "0", "-1");
        invalid(b(BuiltInType.NEGATIVE_INTEGER), "cvc-datatype-valid", "0");
        valid(b(BuiltInType.LANGUAGE), "en-GB", " de ");
        invalid(b(BuiltInType.LANGUAGE), "cvc-datatype-valid", "englishlanguage", "en_GB");
        valid(b(BuiltInType.NCNAME), "a.b-c_d");
        invalid(b(BuiltInType.NCNAME), "cvc-datatype-valid", "a:b", "1a");
        valid(b(BuiltInType.NAME), "a:b", ":a");
        valid(b(BuiltInType.NMTOKEN), "1a", ".");
        invalid(b(BuiltInType.NMTOKEN), "cvc-datatype-valid", "a b", "");
        valid(b(BuiltInType.DAY_TIME_DURATION), "P1DT2H", "-PT1S");
        invalid(b(BuiltInType.DAY_TIME_DURATION), "cvc-datatype-valid", "P1M", "P1Y2D");
        valid(b(BuiltInType.YEAR_MONTH_DURATION), "P1Y2M");
        invalid(b(BuiltInType.YEAR_MONTH_DURATION), "cvc-datatype-valid", "P1D");
        valid(b(BuiltInType.DATE_TIME_STAMP), "2000-01-01T00:00:00Z");
        invalid(b(BuiltInType.DATE_TIME_STAMP), "cvc-datatype-valid", "2000-01-01T00:00:00");
        assertThat(v(b(BuiltInType.TOKEN), "  a \n b ")).hasToString("xs:token(\"a b\")");
        assertThat(v(b(BuiltInType.NORMALIZED_STRING), " a\tb ")).hasToString("xs:normalizedString(\" a b \")");
        assertThat(v(b(BuiltInType.STRING), " a\tb ")).hasToString("xs:string(\" a\tb \")");
        assertThat(v(b(BuiltInType.SHORT), " 007 ")).hasToString("xs:short(\"7\")");
    }

    @Test
    void theSpecialTypesAcceptEveryStringAndErrorNone() throws TypeProblem {
        assertThat(v(b(BuiltInType.ANY_SIMPLE_TYPE), " x ")).hasToString("xs:untypedAtomic(\" x \")");
        valid(b(BuiltInType.ANY_ATOMIC_TYPE), "anything");
        invalid(b(BuiltInType.ERROR), "cvc-datatype-valid", "", "x");
    }

    @Test
    void xsd10AndXsd11DifferInTheirBuiltInLexicalSpaces() {
        SimpleType date10 = SimpleTypes.builtIn(BuiltInType.DATE, V10);
        valid(b(BuiltInType.DATE), "0000-01-01");
        invalid(date10, "cvc-datatype-valid", "0000-01-01");
        valid(date10, "0001-01-01", "-0001-01-01");
        invalid(SimpleTypes.builtIn(BuiltInType.DOUBLE, V10), "cvc-datatype-valid", "+INF");
        valid(b(BuiltInType.DOUBLE), "+INF", "-INF", "NaN");
        valid(SimpleTypes.builtIn(BuiltInType.FLOAT, V10), "INF", "-INF", "NaN", "1e3");
    }

    @Test
    void builtInFacetsBindTheirRestrictions() {
        assertThat(problem(() -> r(b(BuiltInType.BYTE), f("maxInclusive", "200")))).isEqualTo("maxInclusive-valid-restriction");
        assertThat(problem(() -> r(b(BuiltInType.BYTE), f("maxInclusive", "100")))).isEqualTo("ok");
        assertThat(problem(() -> r(b(BuiltInType.INTEGER), f("fractionDigits", "2")))).isEqualTo("fractionDigits-valid-restriction");
        assertThat(problem(() -> r(b(BuiltInType.INTEGER), f("fractionDigits", "0")))).isEqualTo("ok");
        assertThat(b(BuiltInType.INTEGER).isFixed(SimpleType.FRACTION_DIGITS)).isTrue();
        assertThat(problem(() -> r(b(BuiltInType.DECIMAL), f("whiteSpace", "preserve")))).isEqualTo("whiteSpace-valid-restriction");
        assertThat(problem(() -> r(b(BuiltInType.DECIMAL), f("whiteSpace", "collapse")))).isEqualTo("ok");
        assertThat(problem(() -> r(b(BuiltInType.TOKEN), f("whiteSpace", "replace")))).isEqualTo("whiteSpace-valid-restriction");
        assertThat(problem(() -> r(b(BuiltInType.NMTOKENS), f("minLength", "0")))).isEqualTo("minLength-valid-restriction");
        assertThat(problem(() -> r(b(BuiltInType.DATE_TIME_STAMP), f("explicitTimezone", "optional"))))
                .isEqualTo("timezone-valid-restriction");
        invalid(b(BuiltInType.NMTOKENS), "cvc-minLength-valid", "", "  ");
    }

    // ------------------------------------------------------------------ what a restriction may name

    @Test
    void facetsApplyAsTheirTableSays() {
        assertThat(problem(() -> r(b(BuiltInType.DECIMAL), f("length", "2")))).isEqualTo("cos-applicable-facets");
        assertThat(problem(() -> r(b(BuiltInType.STRING), f("totalDigits", "2")))).isEqualTo("cos-applicable-facets");
        assertThat(problem(() -> r(b(BuiltInType.DECIMAL), f("explicitTimezone", "required")))).isEqualTo("cos-applicable-facets");
        assertThat(problem(() -> r(b(BuiltInType.BOOLEAN), f("enumeration", "true")))).isEqualTo("cos-applicable-facets");
        assertThat(problem(() -> r(b(BuiltInType.BOOLEAN), f("pattern", "true")))).isEqualTo("ok");
        assertThat(problem(() -> r(b(BuiltInType.DOUBLE), f("fractionDigits", "1")))).isEqualTo("cos-applicable-facets");
        assertThat(problem(() -> r(b(BuiltInType.HEX_BINARY), f("maxLength", "2")))).isEqualTo("ok");
        assertThat(problem(() -> r(b(BuiltInType.DATE), f("explicitTimezone", "required")))).isEqualTo("ok");
        assertThat(problem(() -> r(b(BuiltInType.NMTOKENS), f("maxInclusive", "2")))).isEqualTo("cos-applicable-facets");
        assertThat(problem(() -> r(SimpleTypes.union(List.of(b(BuiltInType.INT)), V11), f("length", "2"))))
                .isEqualTo("cos-applicable-facets");
    }

    @Test
    void facetsOf11AreNotFacetsOf10() {
        assertThat(problem(() -> r10(b(BuiltInType.DATE), f("explicitTimezone", "required")))).isEqualTo("cos-applicable-facets");
        assertThat(problem(() -> r10(b(BuiltInType.STRING), f("assertion", "true()")))).isEqualTo("cos-applicable-facets");
    }

    @Test
    void anUnknownFacetIsNotSupported() {
        Facet other = new Facet(new QName("urn:other", "precision", "o"), "2", false, NS, null, 3);
        try {
            restrict(b(BuiltInType.DECIMAL), List.of(other), V11);
            fail("an unknown facet was accepted");
        } catch (TypeProblem p) {
            assertThat(p.code()).isEqualTo("st-props-correct");
            assertThat(p.where()).isEqualTo(3);
        }
    }

    @Test
    void aFacetOtherThanPatternEnumerationOrAssertionComesOnce() {
        assertThat(problem(() -> r(b(BuiltInType.STRING), f("maxLength", "2"), f("maxLength", "3")))).isEqualTo("src-simple-type");
        assertThat(problem(() -> r10(b(BuiltInType.STRING), f("maxLength", "2"), f("maxLength", "3"))))
                .isEqualTo("src-single-facet-value");
        assertThat(problem(() -> r(b(BuiltInType.STRING), f("pattern", "a"), f("pattern", "b"), f("enumeration", "a"),
                f("enumeration", "b")))).isEqualTo("ok");
    }

    @Test
    void theSpecialTypesCannotBeRestricted() {
        assertThat(problem(() -> r(b(BuiltInType.ANY_SIMPLE_TYPE)))).isEqualTo("cos-st-restricts");
        assertThat(problem(() -> r(b(BuiltInType.ANY_ATOMIC_TYPE)))).isEqualTo("cos-st-restricts");
        assertThat(problem(() -> r(b(BuiltInType.ANY_TYPE)))).isEqualTo("cos-st-restricts");
    }

    @Test
    void aFacetValueIsReadInItsOwnType() {
        assertThat(problem(() -> r(b(BuiltInType.STRING), f("length", "-1")))).isEqualTo("cvc-datatype-valid");
        assertThat(problem(() -> r(b(BuiltInType.STRING), f("length", "x")))).isEqualTo("cvc-datatype-valid");
        assertThat(problem(() -> r(b(BuiltInType.DECIMAL), f("totalDigits", "0")))).isEqualTo("cvc-datatype-valid");
        assertThat(problem(() -> r(b(BuiltInType.STRING), f("whiteSpace", "keep")))).isEqualTo("cvc-datatype-valid");
        assertThat(problem(() -> r(b(BuiltInType.DATE), f("explicitTimezone", "sometimes")))).isEqualTo("cvc-datatype-valid");
        assertThat(problem(() -> r(b(BuiltInType.DATE), f("maxInclusive", "2000-13-01")))).isEqualTo("maxInclusive-valid-restriction");
        assertThat(problem(() -> r(b(BuiltInType.STRING), f("length", " 2 ")))).isEqualTo("ok");
    }

    // ------------------------------------------------------------------ length, minLength, maxLength

    @Test
    void lengthCountsCharactersOctetsOrItems() throws TypeProblem {
        valid(r(b(BuiltInType.STRING), f("length", "2")), "ab", "😀x");
        invalid(r(b(BuiltInType.STRING), f("length", "2")), "cvc-length-valid", "a", "abc");
        valid(r(b(BuiltInType.HEX_BINARY), f("length", "2")), "0aFF");
        invalid(r(b(BuiltInType.HEX_BINARY), f("length", "2")), "cvc-length-valid", "0a");
        valid(r(b(BuiltInType.BASE64_BINARY), f("maxLength", "3")), "AAAA");
        invalid(r(b(BuiltInType.BASE64_BINARY), f("maxLength", "2")), "cvc-maxLength-valid", "AAAA");
        valid(r(b(BuiltInType.ANY_URI), f("minLength", "3")), "a:b");
        invalid(r(b(BuiltInType.ANY_URI), f("minLength", "4")), "cvc-minLength-valid", "a:b");
        valid(r(b(BuiltInType.QNAME), f("length", "1")), "a:long-name");
        valid(r(b(BuiltInType.NMTOKENS), f("length", "3")), " a  b c ");
        invalid(r(b(BuiltInType.NMTOKENS), f("maxLength", "2")), "cvc-maxLength-valid", "a b c");
        valid(r(b(BuiltInType.TOKEN), f("length", "3")), "  a b  ");
    }

    @Test
    void lengthRulesBindTheirRestrictions() throws TypeProblem {
        SimpleType len3 = r(b(BuiltInType.STRING), f("length", "3"));
        assertThat(problem(() -> r(len3, f("length", "4")))).isEqualTo("length-valid-restriction");
        assertThat(problem(() -> r(len3, f("length", "3")))).isEqualTo("ok");
        SimpleType min2 = r(b(BuiltInType.STRING), f("minLength", "2"));
        assertThat(problem(() -> r(min2, f("minLength", "1")))).isEqualTo("minLength-valid-restriction");
        assertThat(problem(() -> r(min2, f("minLength", "5")))).isEqualTo("ok");
        SimpleType max5 = r(b(BuiltInType.STRING), f("maxLength", "5"));
        assertThat(problem(() -> r(max5, f("maxLength", "6")))).isEqualTo("maxLength-valid-restriction");
        assertThat(problem(() -> r(max5, f("minLength", "6")))).isEqualTo("minLength-less-than-equal-to-maxLength");
        assertThat(problem(() -> r(b(BuiltInType.STRING), f("minLength", "3"), f("maxLength", "2"))))
                .isEqualTo("minLength-less-than-equal-to-maxLength");
    }

    @Test
    void lengthGoesWithMinOrMaxLengthOnlyFromAnEarlierStep() throws TypeProblem {
        assertThat(problem(() -> r(b(BuiltInType.STRING), f("length", "3"), f("minLength", "2")))).isEqualTo("length-minLength-maxLength");
        assertThat(problem(() -> r(b(BuiltInType.STRING), f("length", "3"), f("maxLength", "4")))).isEqualTo("length-minLength-maxLength");
        SimpleType min2 = r(b(BuiltInType.STRING), f("minLength", "2"));
        assertThat(problem(() -> r(min2, f("length", "3")))).isEqualTo("ok");
        assertThat(problem(() -> r(min2, f("length", "1")))).isEqualTo("length-minLength-maxLength");
        SimpleType max4 = r(b(BuiltInType.STRING), f("maxLength", "4"));
        assertThat(problem(() -> r(max4, f("length", "5")))).isEqualTo("length-minLength-maxLength");
        SimpleType len3 = r(b(BuiltInType.STRING), f("length", "3"));
        assertThat(problem(() -> r(len3, f("minLength", "2")))).isEqualTo("length-minLength-maxLength");
        assertThat(problem(() -> r(r(min2, f("length", "3")), f("length", "3")))).isEqualTo("ok");
    }

    // ------------------------------------------------------------------ pattern

    @Test
    void patternsOfOneStepAreAlternativesAndOfStepsAllApply() throws TypeProblem {
        SimpleType ab = r(b(BuiltInType.STRING), f("pattern", "a+"), f("pattern", "b+"));
        valid(ab, "aaa", "b");
        invalid(ab, "cvc-pattern-valid", "ab", "c");
        SimpleType shortAb = r(ab, f("pattern", ".{1,2}"));
        valid(shortAb, "aa", "b");
        invalid(shortAb, "cvc-pattern-valid", "aaa");
    }

    @Test
    void aPatternMatchesTheLiteralAfterWhitespaceNormalization() throws TypeProblem {
        valid(r(b(BuiltInType.TOKEN), f("pattern", "a b")), "  a   b ");
        valid(r(b(BuiltInType.INT), f("pattern", "[0-9]{3}")), " 123 ");
        invalid(r(b(BuiltInType.INT), f("pattern", "[0-9]{3}")), "cvc-pattern-valid", "+123");
        invalid(r(b(BuiltInType.STRING), f("pattern", "a b")), "cvc-pattern-valid", " a b");
    }

    @Test
    void aPatternIsReadInTheDialectOfTheVersion() throws TypeProblem {
        assertThat(problem(() -> r(b(BuiltInType.STRING), f("pattern", "[a")))).isEqualTo("src-pattern-value");
        assertThat(problem(() -> r(b(BuiltInType.STRING), f("pattern", "^a$")))).isEqualTo("ok");
        valid(r(b(BuiltInType.STRING), f("pattern", "^a$")), "^a$");
        assertThat(problem(() -> r(b(BuiltInType.STRING), f("pattern", "\\p{IsNoSuchBlock}")))).isEqualTo("ok");
        assertThat(problem(() -> r10(b(BuiltInType.STRING), f("pattern", "\\p{IsNoSuchBlock}")))).isEqualTo("src-pattern-value");
    }

    // ------------------------------------------------------------------ enumeration

    @Test
    void anEnumerationIsCheckedOnValues() throws TypeProblem {
        SimpleType dec = r(b(BuiltInType.DECIMAL), f("enumeration", "1.0"), f("enumeration", "2.50"));
        valid(dec, "1", "01.000", "2.5");
        invalid(dec, "cvc-enumeration-valid", "3", "1.01");
        SimpleType dbl = r(b(BuiltInType.DOUBLE), f("enumeration", "0"), f("enumeration", "NaN"));
        valid(dbl, "-0", "0e5", "NaN");
        invalid(dbl, "cvc-enumeration-valid", "INF");
        SimpleType dt = r(b(BuiltInType.DATE_TIME), f("enumeration", "2000-01-01T12:00:00Z"));
        valid(dt, "2000-01-01T13:00:00+01:00");
        invalid(dt, "cvc-enumeration-valid", "2000-01-01T12:00:00");
        SimpleType q = r(b(BuiltInType.QNAME), f("enumeration", "a:x"));
        valid(q, "a:x");
        invalid(q, "cvc-enumeration-valid", "b:x", "x");
        SimpleType tok = r(b(BuiltInType.TOKEN), f("enumeration", "a  b"));
        valid(tok, " a b ");
    }

    @Test
    void anEnumerationValueMustBeOfTheBase() throws TypeProblem {
        try {
            r(b(BuiltInType.INT), f("enumeration", "1", 1), f("enumeration", "x", 2));
            fail("an enumeration outside its base was accepted");
        } catch (TypeProblem p) {
            assertThat(p.code()).isEqualTo("enumeration-valid-restriction");
            assertThat(p.where()).isEqualTo(2);
        }
        SimpleType small = r(b(BuiltInType.INT), f("maxInclusive", "5"));
        assertThat(problem(() -> r(small, f("enumeration", "6")))).isEqualTo("enumeration-valid-restriction");
        SimpleType ab = r(b(BuiltInType.STRING), f("enumeration", "a"), f("enumeration", "b"));
        assertThat(problem(() -> r(ab, f("enumeration", "c")))).isEqualTo("enumeration-valid-restriction");
        SimpleType a = r(ab, f("enumeration", "a"));
        valid(a, "a");
        invalid(a, "cvc-enumeration-valid", "b");
        assertThat(problem(() -> r(b(BuiltInType.STRING), f("pattern", "a"), f("enumeration", "b")))).isEqualTo("ok");
        SimpleType pa = r(b(BuiltInType.STRING), f("pattern", "a"));
        assertThat(problem(() -> r(pa, f("enumeration", "b")))).isEqualTo("enumeration-valid-restriction");
    }

    @Test
    void aLargeEnumerationIsFoundByItsHash() throws TypeProblem {
        List<Facet> codes = new ArrayList<>();
        for (int i = 0; i < 300; i++) codes.add(f("enumeration", "C" + i));
        SimpleType t = restrict(b(BuiltInType.TOKEN), codes, V11);
        valid(t, "C0", "C299", " C150 ");
        invalid(t, "cvc-enumeration-valid", "C300", "c1");
        List<Facet> numbers = new ArrayList<>();
        for (int i = 0; i < 300; i++) numbers.add(f("enumeration", i + ".0"));
        SimpleType n = restrict(b(BuiltInType.DECIMAL), numbers, V11);
        valid(n, "0", "299", "150.000");
        invalid(n, "cvc-enumeration-valid", "300", "1.5");
    }

    // ------------------------------------------------------------------ whiteSpace

    @Test
    void whiteSpaceNormalizesBeforeTheOtherFacets() throws TypeProblem {
        SimpleType collapsed = r(b(BuiltInType.STRING), f("whiteSpace", "collapse"), f("length", "3"));
        valid(collapsed, "  a b ");
        assertThat(v(collapsed, " a  b ")).hasToString("xs:string(\"a b\")");
        SimpleType replaced = r(b(BuiltInType.STRING), f("whiteSpace", "replace"));
        assertThat(v(replaced, "a\nb")).hasToString("xs:string(\"a b\")");
        assertThat(problem(() -> r(replaced, f("whiteSpace", "preserve")))).isEqualTo("whiteSpace-valid-restriction");
        assertThat(problem(() -> r(replaced, f("whiteSpace", "collapse")))).isEqualTo("ok");
    }

    // ------------------------------------------------------------------ the bounds

    @Test
    void boundsAreCheckedInTheOrderOfTheValueSpace() throws TypeProblem {
        SimpleType range = r(b(BuiltInType.DECIMAL), f("minExclusive", "0"), f("maxInclusive", "10.5"));
        valid(range, "0.0001", "10.5", "10.50");
        invalid(range, "cvc-minExclusive-valid", "0", "-1");
        invalid(range, "cvc-maxInclusive-valid", "10.51");
        SimpleType closed = r(b(BuiltInType.INTEGER), f("minInclusive", "-5"), f("maxExclusive", "5"));
        valid(closed, "-5", "4");
        invalid(closed, "cvc-minInclusive-valid", "-6");
        invalid(closed, "cvc-maxExclusive-valid", "5");
        SimpleType big = r(b(BuiltInType.INTEGER), f("maxInclusive", "100000000000000000000"));
        valid(big, "99999999999999999999", "-100000000000000000001");
        invalid(big, "cvc-maxInclusive-valid", "100000000000000000001");
        SimpleType f = r(b(BuiltInType.FLOAT), f("maxInclusive", "1.5"));
        valid(f, "1.5", "-INF");
        invalid(f, "cvc-maxInclusive-valid", "INF", "NaN", "1.6");
    }

    @Test
    void datesAreOnlyPartlyOrderedWhenOneHasNoTimezone() throws TypeProblem {
        SimpleType until = r(b(BuiltInType.DATE_TIME), f("maxInclusive", "2000-01-01T12:00:00Z"));
        valid(until, "2000-01-01T12:00:00Z", "2000-01-01T13:00:00+01:00", "1999-12-31T21:00:00");
        invalid(until, "cvc-maxInclusive-valid", "2000-01-01T12:00:01Z", "2000-01-01T00:00:00");
        SimpleType local = r(b(BuiltInType.DATE), f("minInclusive", "2000-01-02"));
        valid(local, "2000-01-02", "2000-01-03Z");
        invalid(local, "cvc-minInclusive-valid", "2000-01-02Z", "2000-01-01");
        SimpleType times = r(b(BuiltInType.G_YEAR), f("maxExclusive", "2001"));
        valid(times, "2000", "-0001");
        invalid(times, "cvc-maxExclusive-valid", "2001", "2002");
    }

    @Test
    void durationsAreOnlyPartlyOrdered() throws TypeProblem {
        SimpleType month = r(b(BuiltInType.DURATION), f("maxInclusive", "P1M"));
        valid(month, "P27D", "P1M", "-P1Y");
        invalid(month, "cvc-maxInclusive-valid", "P28D", "P30D", "P31D", "P32D", "P2M");
        SimpleType days = r(b(BuiltInType.DAY_TIME_DURATION), f("minExclusive", "PT1H"));
        valid(days, "PT61M", "P1D");
        invalid(days, "cvc-minExclusive-valid", "PT3600S");
        SimpleType year = r(b(BuiltInType.DURATION), f("minInclusive", "P365D"));
        valid(year, "P365D", "P2Y");
        invalid(year, "cvc-minInclusive-valid", "P1Y", "P364D");
        SimpleType half = r(b(BuiltInType.DURATION), f("maxInclusive", "P181D"));
        valid(half, "P181D", "P5M");
        invalid(half, "cvc-maxInclusive-valid", "P6M", "P182D");
    }

    @Test
    void boundsBindTheirRestrictions() throws TypeProblem {
        SimpleType max10 = r(b(BuiltInType.INT), f("maxInclusive", "10"));
        assertThat(problem(() -> r(max10, f("maxInclusive", "11")))).isEqualTo("maxInclusive-valid-restriction");
        assertThat(problem(() -> r(max10, f("maxExclusive", "11")))).isEqualTo("maxExclusive-valid-restriction");
        assertThat(problem(() -> r(max10, f("maxExclusive", "10")))).isEqualTo("ok");
        assertThat(problem(() -> r(max10, f("minInclusive", "11")))).isEqualTo("minInclusive-valid-restriction");
        assertThat(problem(() -> r(max10, f("minExclusive", "10")))).isEqualTo("minExclusive-valid-restriction");
        SimpleType below10 = r(b(BuiltInType.INT), f("maxExclusive", "10"));
        assertThat(problem(() -> r(below10, f("maxInclusive", "10")))).isEqualTo("maxInclusive-valid-restriction");
        assertThat(problem(() -> r(below10, f("maxExclusive", "10")))).isEqualTo("ok");
        assertThat(problem(() -> r(below10, f("minInclusive", "10")))).isEqualTo("minInclusive-valid-restriction");
        SimpleType from0 = r(b(BuiltInType.INT), f("minInclusive", "0"));
        assertThat(problem(() -> r(from0, f("minInclusive", "-1")))).isEqualTo("minInclusive-valid-restriction");
        assertThat(problem(() -> r(from0, f("minExclusive", "-1")))).isEqualTo("minExclusive-valid-restriction");
        assertThat(problem(() -> r(from0, f("maxInclusive", "-1")))).isEqualTo("maxInclusive-valid-restriction");
        assertThat(problem(() -> r(from0, f("maxExclusive", "0")))).isEqualTo("maxExclusive-valid-restriction");
        SimpleType above0 = r(b(BuiltInType.INT), f("minExclusive", "0"));
        assertThat(problem(() -> r(above0, f("minInclusive", "0")))).isEqualTo("minInclusive-valid-restriction");
        assertThat(problem(() -> r(above0, f("minExclusive", "-1")))).isEqualTo("minExclusive-valid-restriction");
        assertThat(problem(() -> r(above0, f("maxInclusive", "0")))).isEqualTo("maxInclusive-valid-restriction");
        SimpleType atMost5 = r(below10, f("maxInclusive", "5"));
        assertThat(atMost5.has(SimpleType.MAX_INCLUSIVE)).isTrue();
        assertThat(atMost5.has(SimpleType.MAX_EXCLUSIVE)).isFalse();
        SimpleType cents = r(b(BuiltInType.DECIMAL), f("fractionDigits", "2"));
        assertThat(problem(() -> r(cents, f("maxInclusive", "1.25")))).isEqualTo("ok");
        assertThat(problem(() -> r(cents, f("maxInclusive", "1.255")))).isEqualTo("maxInclusive-valid-restriction");
        SimpleType zoned = r(b(BuiltInType.DATE_TIME), f("explicitTimezone", "required"));
        assertThat(problem(() -> r(zoned, f("minInclusive", "2000-01-01T00:00:00Z")))).isEqualTo("ok");
        assertThat(problem(() -> r(zoned, f("minInclusive", "2000-01-01T00:00:00")))).isEqualTo("minInclusive-valid-restriction");
        SimpleType days30 = r(b(BuiltInType.DURATION), f("maxInclusive", "P30D"));
        assertThat(problem(() -> r(days30, f("maxInclusive", "P1M")))).isEqualTo("ok");
        assertThat(problem(() -> r(days30, f("maxInclusive", "P2M")))).isEqualTo("maxInclusive-valid-restriction");
        assertThat(problem(() -> r(days30, f("maxExclusive", "P1M")))).isEqualTo("ok");
        assertThat(problem(() -> r(days30, f("minInclusive", "P1M")))).isEqualTo("ok");
        assertThat(problem(() -> r(days30, f("minInclusive", "P2M")))).isEqualTo("minInclusive-valid-restriction");
    }

    @Test
    void boundsOfOneTypeAgree() {
        assertThat(problem(() -> r(b(BuiltInType.INT), f("maxInclusive", "1"), f("maxExclusive", "2")))).isEqualTo("maxInclusive-maxExclusive");
        assertThat(problem(() -> r(b(BuiltInType.INT), f("minInclusive", "1"), f("minExclusive", "0")))).isEqualTo("minInclusive-minExclusive");
        assertThat(problem(() -> r(b(BuiltInType.INT), f("minInclusive", "2"), f("maxInclusive", "1"))))
                .isEqualTo("minInclusive-less-than-equal-to-maxInclusive");
        assertThat(problem(() -> r(b(BuiltInType.INT), f("minExclusive", "2"), f("maxExclusive", "1"))))
                .isEqualTo("minExclusive-less-than-equal-to-maxExclusive");
        assertThat(problem(() -> r(b(BuiltInType.INT), f("minExclusive", "1"), f("maxInclusive", "1"))))
                .isEqualTo("minExclusive-less-than-maxInclusive");
        assertThat(problem(() -> r(b(BuiltInType.INT), f("minInclusive", "1"), f("maxExclusive", "1"))))
                .isEqualTo("minInclusive-less-than-maxExclusive");
        assertThat(problem(() -> r(b(BuiltInType.INT), f("minExclusive", "1"), f("maxExclusive", "1")))).isEqualTo("ok");
        assertThat(problem(() -> r(b(BuiltInType.INT), f("minInclusive", "1"), f("maxInclusive", "1")))).isEqualTo("ok");
        assertThat(problem(() -> r(b(BuiltInType.DURATION), f("minInclusive", "P1M"), f("maxInclusive", "P30D")))).isEqualTo("ok");
        assertThat(problem(() -> r(b(BuiltInType.DURATION), f("minInclusive", "P2M"), f("maxInclusive", "P30D"))))
                .isEqualTo("minInclusive-less-than-equal-to-maxInclusive");
    }

    // ------------------------------------------------------------------ totalDigits, fractionDigits

    @Test
    void digitsAreCountedOnTheValue() throws TypeProblem {
        SimpleType t3 = r(b(BuiltInType.DECIMAL), f("totalDigits", "3"));
        valid(t3, "999", "-0.12", "1.20000", "000123", "0.001", "0");
        invalid(t3, "cvc-totalDigits-valid", "1000", "0.0012", "12.34");
        SimpleType f2 = r(b(BuiltInType.DECIMAL), f("fractionDigits", "2"));
        valid(f2, "1.25", "1.2500", "100");
        invalid(f2, "cvc-fractionDigits-valid", "1.255");
        valid(r(b(BuiltInType.INTEGER), f("totalDigits", "2")), "99", "-99");
        invalid(r(b(BuiltInType.INTEGER), f("totalDigits", "2")), "cvc-totalDigits-valid", "100");
    }

    @Test
    void digitRulesBindTheirRestrictions() throws TypeProblem {
        SimpleType t5 = r(b(BuiltInType.DECIMAL), f("totalDigits", "5"));
        assertThat(problem(() -> r(t5, f("totalDigits", "6")))).isEqualTo("totalDigits-valid-restriction");
        assertThat(problem(() -> r(t5, f("fractionDigits", "6")))).isEqualTo("fractionDigits-totalDigits");
        SimpleType f2 = r(b(BuiltInType.DECIMAL), f("fractionDigits", "2"));
        assertThat(problem(() -> r(f2, f("fractionDigits", "3")))).isEqualTo("fractionDigits-valid-restriction");
        assertThat(problem(() -> r(f2, f("totalDigits", "1")))).isEqualTo("fractionDigits-totalDigits");
        assertThat(problem(() -> r(f2, f("totalDigits", "2")))).isEqualTo("ok");
    }

    // ------------------------------------------------------------------ explicitTimezone

    @Test
    void explicitTimezoneRequiresOrProhibitsAnOffset() throws TypeProblem {
        SimpleType required = r(b(BuiltInType.TIME), f("explicitTimezone", "required"));
        valid(required, "12:00:00Z", "12:00:00-05:00");
        invalid(required, "cvc-explicitTimezone-valid", "12:00:00");
        SimpleType prohibited = r(b(BuiltInType.G_MONTH_DAY), f("explicitTimezone", "prohibited"));
        valid(prohibited, "--12-31");
        invalid(prohibited, "cvc-explicitTimezone-valid", "--12-31Z");
        assertThat(problem(() -> r(required, f("explicitTimezone", "prohibited")))).isEqualTo("timezone-valid-restriction");
        assertThat(problem(() -> r(required, f("explicitTimezone", "required")))).isEqualTo("ok");
        SimpleType optional = r(b(BuiltInType.TIME), f("explicitTimezone", "optional"));
        assertThat(problem(() -> r(optional, f("explicitTimezone", "prohibited")))).isEqualTo("ok");
    }

    // ------------------------------------------------------------------ fixed facets

    @Test
    void aFixedFacetKeepsItsValueInEveryRestriction() throws TypeProblem {
        SimpleType len = r(b(BuiltInType.STRING), fixed("maxLength", "5"));
        assertThat(problem(() -> r(len, f("maxLength", "4")))).isEqualTo("maxLength-valid-restriction");
        assertThat(problem(() -> r(len, f("maxLength", "5")))).isEqualTo("ok");
        SimpleType max = r(b(BuiltInType.DECIMAL), fixed("maxInclusive", "10"));
        assertThat(problem(() -> r(max, f("maxInclusive", "9")))).isEqualTo("maxInclusive-valid-restriction");
        assertThat(problem(() -> r(max, f("maxInclusive", "10.0")))).isEqualTo("ok");
        SimpleType ws = r(b(BuiltInType.STRING), fixed("whiteSpace", "replace"));
        assertThat(problem(() -> r(ws, f("whiteSpace", "collapse")))).isEqualTo("whiteSpace-valid-restriction");
        SimpleType digits = r(b(BuiltInType.DECIMAL), fixed("totalDigits", "4"));
        assertThat(problem(() -> r(digits, f("totalDigits", "3")))).isEqualTo("totalDigits-valid-restriction");
        SimpleType min = r(b(BuiltInType.STRING), fixed("minLength", "2"));
        assertThat(problem(() -> r(min, f("minLength", "3")))).isEqualTo("minLength-valid-restriction");
        SimpleType exact = r(b(BuiltInType.STRING), fixed("length", "2"));
        assertThat(problem(() -> r(exact, f("length", "2")))).isEqualTo("ok");
        SimpleType tz = r(b(BuiltInType.TIME), fixed("explicitTimezone", "optional"));
        assertThat(problem(() -> r(tz, f("explicitTimezone", "required")))).isEqualTo("timezone-valid-restriction");
    }

    // ------------------------------------------------------------------ lists

    @Test
    void aListChecksEachItemAndItsOwnFacets() throws TypeProblem {
        SimpleType ints = SimpleTypes.list(b(BuiltInType.INT), V11);
        assertThat(ints.variety()).isEqualTo(BuiltInType.Variety.LIST);
        assertThat(ints.base()).isSameAs(b(BuiltInType.ANY_SIMPLE_TYPE));
        assertThat(v(ints, " 1\n 2  3 ")).hasToString("[xs:int(\"1\"), xs:int(\"2\"), xs:int(\"3\")]");
        assertThat(v(ints, "  ")).isEqualTo(List.of());
        invalid(ints, "cvc-datatype-valid", "1 x", "1 99999999999");
        SimpleType pair = r(ints, f("length", "2"), f("pattern", "\\d+ \\d+"));
        valid(pair, "1  2");
        invalid(pair, "cvc-length-valid", "1");
        invalid(pair, "cvc-pattern-valid", "-1 2");
        SimpleType small = SimpleTypes.list(r(b(BuiltInType.INT), f("maxInclusive", "9")), V11);
        invalid(small, "cvc-maxInclusive-valid", "1 10");
        SimpleType enumerated = r(ints, f("enumeration", "1 2"), f("enumeration", "3"));
        valid(enumerated, "01 2", "3");
        invalid(enumerated, "cvc-enumeration-valid", "1", "2 1", "1 2 3");
    }

    @Test
    void aListIsOfAtomicItemsOrOfAUnionWithoutLists() throws TypeProblem {
        SimpleType ints = SimpleTypes.list(b(BuiltInType.INT), V11);
        assertThat(problem(() -> SimpleTypes.list(ints, V11))).isEqualTo("cos-st-restricts");
        assertThat(problem(() -> SimpleTypes.list(ints, V10))).isEqualTo("cos-list-of-atomic");
        assertThat(problem(() -> SimpleTypes.list(b(BuiltInType.ANY_SIMPLE_TYPE), V11))).isEqualTo("cos-st-restricts");
        assertThat(problem(() -> SimpleTypes.list(b(BuiltInType.ANY_ATOMIC_TYPE), V11))).isEqualTo("cos-st-restricts");
        SimpleType withList = SimpleTypes.union(List.of(b(BuiltInType.INT), ints), V11);
        assertThat(problem(() -> SimpleTypes.list(withList, V11))).isEqualTo("cos-st-restricts");
        SimpleType atoms = SimpleTypes.union(List.of(b(BuiltInType.INT), b(BuiltInType.DATE)), V11);
        SimpleType mixed = SimpleTypes.list(atoms, V11);
        assertThat((List<?>) v(mixed, "1 2000-01-01")).hasSize(2);
        invalid(mixed, "cvc-datatype-valid", "1 x");
    }

    @Test
    void aListAppliesOnlyItsFacetsAndCollapses() throws TypeProblem {
        SimpleType ints = SimpleTypes.list(b(BuiltInType.INT), V11);
        assertThat(problem(() -> r(ints, f("whiteSpace", "preserve")))).isEqualTo("whiteSpace-valid-restriction");
        assertThat(problem(() -> r(ints, f("whiteSpace", "collapse")))).isEqualTo("ok");
        assertThat(problem(() -> r(ints, f("totalDigits", "1")))).isEqualTo("cos-applicable-facets");
        assertThat(problem(() -> r(ints, f("assertion", "true()")))).isEqualTo("ok");
        assertThat((List<?>) v(b(BuiltInType.NMTOKENS), "a\tb\r\nc")).hasSize(3);
    }

    // ------------------------------------------------------------------ unions

    @Test
    void aUnionTakesItsFirstMemberThatValidates() throws TypeProblem {
        SimpleType u = SimpleTypes.union(List.of(b(BuiltInType.INT), b(BuiltInType.DATE), b(BuiltInType.STRING)), V11);
        assertThat(u.variety()).isEqualTo(BuiltInType.Variety.UNION);
        assertThat(((AtomicValue) v(u, " 12 ")).type()).isEqualTo(BuiltInType.INT);
        assertThat(((AtomicValue) v(u, "2000-01-01")).type()).isEqualTo(BuiltInType.DATE);
        assertThat(((AtomicValue) v(u, " x ")).type()).isEqualTo(BuiltInType.STRING);
        SimpleType numbers = SimpleTypes.union(List.of(b(BuiltInType.INT), b(BuiltInType.BOOLEAN)), V11);
        invalid(numbers, "cvc-datatype-valid", "x", "99999999999");
    }

    @Test
    void aUnionsOwnFacetsApplyToItsValue() throws TypeProblem {
        SimpleType u = SimpleTypes.union(List.of(b(BuiltInType.INT), b(BuiltInType.DATE)), V11);
        SimpleType some = r(u, f("enumeration", "1"), f("enumeration", "2000-01-01"));
        valid(some, "01", "2000-01-01");
        invalid(some, "cvc-enumeration-valid", "2", "2000-01-02");
        SimpleType digits = r(u, f("pattern", "\\d+"));
        valid(digits, "12", " 12\n");
        invalid(digits, "cvc-pattern-valid", "2000-01-01", "-1");
        SimpleType list = SimpleTypes.list(b(BuiltInType.INT), V11);
        SimpleType listOrDate = SimpleTypes.union(List.of(list, b(BuiltInType.DATE)), V11);
        assertThat((List<?>) v(listOrDate, "1 2")).hasSize(2);
        assertThat(v(listOrDate, "2000-01-01")).isInstanceOf(AtomicValue.class);
        SimpleType nested = SimpleTypes.union(List.of(digits, b(BuiltInType.BOOLEAN)), V11);
        valid(nested, "12", "true");
        invalid(nested, "cvc-datatype-valid", "-1");
    }

    @Test
    void aUnionHasNoSpecialMember() {
        assertThat(problem(() -> SimpleTypes.union(List.of(b(BuiltInType.ANY_SIMPLE_TYPE)), V11))).isEqualTo("cos-st-restricts");
        assertThat(problem(() -> SimpleTypes.union(List.of(b(BuiltInType.ANY_ATOMIC_TYPE)), V11))).isEqualTo("cos-st-restricts");
        assertThat(problem(() -> SimpleTypes.union(List.of(), V11))).isEqualTo("ok");
    }

    @Test
    void aUnionOf10IsFlattenedToItsAtomicAndListMembers() throws TypeProblem {
        SimpleType inner = SimpleTypes.union(List.of(b(BuiltInType.INT), b(BuiltInType.DATE)), V10);
        SimpleType outer = SimpleTypes.union(List.of(inner, b(BuiltInType.BOOLEAN)), V10);
        assertThat(outer.members()).containsExactly(b10(BuiltInType.INT), b10(BuiltInType.DATE), b10(BuiltInType.BOOLEAN));
        SimpleType outer11 = SimpleTypes.union(List.of(SimpleTypes.union(List.of(b(BuiltInType.INT)), V11)), V11);
        assertThat(outer11.members()).hasSize(1).allMatch(m -> m.variety() == BuiltInType.Variety.UNION);
    }

    private static SimpleType b10(BuiltInType t) { return SimpleTypes.builtIn(t, V10); }

    // ------------------------------------------------------------------ derivation

    @Test
    void derivationFollowsTheBaseChain() throws TypeProblem {
        SimpleType small = r(b(BuiltInType.INT), f("maxInclusive", "9"));
        SimpleType tiny = r(small, f("maxInclusive", "3"));
        assertThat(SimpleTypes.validlyDerived(tiny, small, 0)).isTrue();
        assertThat(SimpleTypes.validlyDerived(tiny, b(BuiltInType.INTEGER), 0)).isTrue();
        assertThat(SimpleTypes.validlyDerived(tiny, b(BuiltInType.ANY_SIMPLE_TYPE), 0)).isTrue();
        assertThat(SimpleTypes.validlyDerived(tiny, b(BuiltInType.ANY_TYPE), 0)).isTrue();
        assertThat(SimpleTypes.validlyDerived(small, tiny, 0)).isFalse();
        assertThat(SimpleTypes.validlyDerived(tiny, b(BuiltInType.SHORT), 0)).isFalse();
        assertThat(SimpleTypes.validlyDerived(tiny, tiny, SimpleTypes.RESTRICTION)).isTrue();
        assertThat(SimpleTypes.validlyDerived(tiny, small, SimpleTypes.RESTRICTION)).isFalse();
        assertThat(SimpleTypes.validlyDerived(tiny, small, SimpleTypes.EXTENSION | SimpleTypes.LIST | SimpleTypes.UNION)).isTrue();
        assertThat(SimpleTypes.validlyDerived(SimpleTypes.builtIn(BuiltInType.INT, V10), b(BuiltInType.INTEGER), 0)).isTrue();
    }

    @Test
    void listsAndUnionsDeriveFromAnySimpleType() throws TypeProblem {
        SimpleType ints = SimpleTypes.list(b(BuiltInType.INT), V11);
        assertThat(SimpleTypes.validlyDerived(ints, b(BuiltInType.ANY_SIMPLE_TYPE), 0)).isTrue();
        assertThat(SimpleTypes.validlyDerived(ints, b(BuiltInType.ANY_ATOMIC_TYPE), 0)).isFalse();
        assertThat(SimpleTypes.validlyDerived(r(ints, f("maxLength", "3")), ints, 0)).isTrue();
        assertThat(SimpleTypes.validlyDerived(b(BuiltInType.NMTOKENS), b(BuiltInType.ANY_SIMPLE_TYPE), 0)).isTrue();
    }

    @Test
    void aMemberDerivesFromItsUnionWhenNoFacetIntervenes() throws TypeProblem {
        SimpleType u = SimpleTypes.union(List.of(b(BuiltInType.INT), b(BuiltInType.DATE)), V11);
        SimpleType outer = SimpleTypes.union(List.of(u, b(BuiltInType.BOOLEAN)), V11);
        assertThat(SimpleTypes.validlyDerived(b(BuiltInType.SHORT), u, 0)).isTrue();
        assertThat(SimpleTypes.validlyDerived(b(BuiltInType.SHORT), outer, 0)).isTrue();
        assertThat(SimpleTypes.validlyDerived(b(BuiltInType.STRING), outer, 0)).isFalse();
        SimpleType faceted = r(u, f("pattern", "\\d+"));
        assertThat(SimpleTypes.validlyDerived(b(BuiltInType.INT), faceted, 0)).isFalse();
        SimpleType u10 = SimpleTypes.union(List.of(b10(BuiltInType.INT), b10(BuiltInType.DATE)), V10);
        assertThat(SimpleTypes.validlyDerived(b10(BuiltInType.INT), restrict(u10, List.of(f("pattern", "\\d+")), V10), 0))
                .isTrue();
        assertThat(SimpleTypes.validlyDerived(b(BuiltInType.INTEGER), b(BuiltInType.NUMERIC), 0)).isTrue();
    }

    @Test
    void aRestrictionOfAListOrUnionKeepsItsItemOrMembers() throws TypeProblem {
        SimpleType ints = SimpleTypes.list(b(BuiltInType.INT), V11);
        assertThat(r(ints, f("maxLength", "3")).item()).isSameAs(b(BuiltInType.INT));
        SimpleType u = SimpleTypes.union(List.of(b(BuiltInType.INT), b(BuiltInType.DATE)), V11);
        assertThat(r(u, f("pattern", "\\d+")).members()).containsExactly(b(BuiltInType.INT), b(BuiltInType.DATE));
        assertThat(r(b(BuiltInType.INT), f("maxInclusive", "1")).primitive()).isEqualTo(BuiltInType.DECIMAL);
    }

    // ------------------------------------------------------------------ values and namespaces

    @Test
    void aValueIsTheValueOfItsNearestBuiltInType() throws TypeProblem {
        SimpleType price = r(b(BuiltInType.DECIMAL), f("fractionDigits", "2"));
        assertThat(((DecimalValue) v(price, " 1.50 ")).value()).isEqualByComparingTo(new BigDecimal("1.5"));
        SimpleType q = r(b(BuiltInType.QNAME), f("pattern", "a:.*"));
        assertThat(((QNameValue) v(q, "a:x")).name()).isEqualTo(QName.of("urn:a", "x"));
        invalid(q, "cvc-datatype-valid", "c:x");
        assertThat(check(b(BuiltInType.QNAME), "x")).isEqualTo("ok");
        assertThat(problem(() -> SimpleTypes.value(b(BuiltInType.QNAME), "a:x", null, RUN))).isEqualTo("cvc-datatype-valid");
    }

    @Test
    void aProblemOfAValueNamesNoFacetPlace() {
        try {
            v(b(BuiltInType.INT), "x");
            fail("accepted");
        } catch (TypeProblem p) {
            assertThat(p.where()).isEqualTo(-1);
            assertThat(p.getMessage()).doesNotContain("x\"");
        }
    }

    // ------------------------------------------------------------------ casts

    private static String castProblem(SimpleType t, AtomicValue v) {
        try {
            SimpleTypes.cast(t, v, NS, RUN);
        } catch (XdmError e) {
            return e.code().local();
        }
        return "ok";
    }

    @Test
    void aValueCastsWithinItsPrimitiveKeepingItsValue() throws TypeProblem {
        assertThat(SimpleTypes.cast(b(BuiltInType.BYTE), IntegerValue.of(100), NS, RUN)).hasToString("xs:byte(\"100\")");
        assertThat(castProblem(b(BuiltInType.BYTE), IntegerValue.of(200))).isEqualTo("FORG0001");
        assertThat(SimpleTypes.cast(b(BuiltInType.INT), DecimalValue.of(new BigDecimal("-10.9")), NS, RUN)).hasToString("xs:int(\"-10\")");
        assertThat(SimpleTypes.cast(b(BuiltInType.DECIMAL), IntegerValue.of(5, BuiltInType.SHORT), NS, RUN)).hasToString("xs:decimal(\"5\")");
        assertThat(SimpleTypes.cast(b(BuiltInType.INTEGER), IntegerValue.of(5, BuiltInType.SHORT), NS, RUN)).hasToString("xs:integer(\"5\")");
        AtomicValue day = (AtomicValue) v(b(BuiltInType.DURATION), "P1D");
        assertThat(SimpleTypes.cast(b(BuiltInType.DAY_TIME_DURATION), day, NS, RUN)).hasToString("xs:dayTimeDuration(\"P1D\")");
        assertThat(SimpleTypes.cast(b(BuiltInType.DAY_TIME_DURATION), (AtomicValue) v(b(BuiltInType.DURATION), "P1M"), NS, RUN))
                .hasToString("xs:dayTimeDuration(\"PT0S\")");
        assertThat(SimpleTypes.cast(b(BuiltInType.DAY_TIME_DURATION), (AtomicValue) v(b(BuiltInType.DURATION), "-P1Y2DT3S"), NS, RUN))
                .hasToString("xs:dayTimeDuration(\"-P2DT3S\")");
        assertThat(SimpleTypes.cast(b(BuiltInType.YEAR_MONTH_DURATION), (AtomicValue) v(b(BuiltInType.DURATION), "P1Y2DT3S"), NS, RUN))
                .hasToString("xs:yearMonthDuration(\"P1Y\")");
        assertThat(SimpleTypes.cast(b(BuiltInType.DURATION), (AtomicValue) v(b(BuiltInType.DAY_TIME_DURATION), "P2D"), NS, RUN))
                .hasToString("xs:duration(\"P2D\")");
        assertThat(castProblem(b(BuiltInType.DATE_TIME_STAMP), (AtomicValue) v(b(BuiltInType.DATE_TIME), "2000-01-01T00:00:00")))
                .isEqualTo("FORG0001");
        assertThat(castProblem(SimpleTypes.builtIn(BuiltInType.DATE, V10), (AtomicValue) v(b(BuiltInType.DATE), "0000-01-01")))
                .isEqualTo("FORG0001");
    }

    @Test
    void aCastMeetsTheFacetsOfItsTargetAndItsPatternsTheCanonicalForm() throws TypeProblem {
        SimpleType small = r(b(BuiltInType.INT), f("maxInclusive", "9"));
        assertThat(castProblem(small, IntegerValue.of(9))).isEqualTo("ok");
        assertThat(castProblem(small, IntegerValue.of(10))).isEqualTo("FORG0001");
        SimpleType oneDecimal = r(b(BuiltInType.DECIMAL), f("pattern", "\\d+\\.\\d"));
        assertThat(castProblem(oneDecimal, DecimalValue.of(new BigDecimal("1.50")))).isEqualTo("ok");
        assertThat(castProblem(oneDecimal, DecimalValue.of(new BigDecimal("2")))).isEqualTo("FORG0001");
    }

    @Test
    void aStringCastsAsTheLiteralItIs() {
        assertThat(SimpleTypes.cast(b(BuiltInType.TOKEN), StringValue.of(" a  b "), NS, RUN)).hasToString("xs:token(\"a b\")");
        assertThat(castProblem(b(BuiltInType.INT), StringValue.untyped("x"))).isEqualTo("FORG0001");
        assertThat(castProblem(b(BuiltInType.QNAME), StringValue.of("a:x"))).isEqualTo("ok");
        assertThat(castProblem(b(BuiltInType.QNAME), StringValue.of("c:x"))).isEqualTo("FONS0004");
        assertThat(castProblem(b(BuiltInType.DATE), StringValue.of("25252734927766555-07-29"))).isEqualTo("FODT0001");
        assertThat((List<?>) SimpleTypes.cast(b(BuiltInType.NMTOKENS), StringValue.of(" a b "), NS, RUN)).hasSize(2);
        assertThat(castProblem(b(BuiltInType.NMTOKENS), IntegerValue.of(1))).isEqualTo("XPTY0004");
    }

    @Test
    void aLiteralCastMeetsTheFacetsOfItsTargetAndTheErrorsOfItsItems() throws TypeProblem {
        SimpleType small = r(b(BuiltInType.INT), f("maxInclusive", "9"));
        assertThat(castProblem(small, StringValue.of("9"))).isEqualTo("ok");
        assertThat(castProblem(small, StringValue.of("10"))).isEqualTo("FORG0001");
        SimpleType dates = SimpleTypes.list(b(BuiltInType.DATE), V11);
        assertThat(castProblem(dates, StringValue.of("2000-01-01 25252734927766555-07-29"))).isEqualTo("FODT0001");
        assertThat(castProblem(dates, StringValue.of("2000-01-01 x"))).isEqualTo("FORG0001");
    }

    @Test
    void aCastToAUnionKeepsAMembersValueOrTakesTheFirstMemberItCastsTo() throws TypeProblem {
        SimpleType u = SimpleTypes.union(List.of(b(BuiltInType.INT), b(BuiltInType.DATE)), V11);
        assertThat(SimpleTypes.cast(u, IntegerValue.of(5, BuiltInType.SHORT), NS, RUN)).hasToString("xs:short(\"5\")");
        assertThat(SimpleTypes.cast(u, DecimalValue.of(new BigDecimal("5.5")), NS, RUN)).hasToString("xs:int(\"5\")");
        assertThat(castProblem(u, IntegerValue.of(1L << 40))).isEqualTo("FORG0001");
        SimpleType one = r(u, f("enumeration", "1"));
        assertThat(castProblem(one, IntegerValue.of(1))).isEqualTo("ok");
        assertThat(castProblem(one, IntegerValue.of(2))).isEqualTo("FORG0001");
        SimpleType digit = r(u, f("pattern", "\\d"));
        assertThat(castProblem(digit, IntegerValue.of(1))).isEqualTo("ok");
        assertThat(castProblem(digit, IntegerValue.of(12))).isEqualTo("FORG0001");
    }

    @Test
    void aListOfOneItemEqualsItsItem() {
        AtomicValue one = IntegerValue.of(1);
        assertThat(Values.equal(List.of(one), one)).isTrue();
        assertThat(Values.equal(one, List.of(one))).isTrue();
        assertThat(Values.equal(List.of(one, one), one)).isFalse();
        assertThat(Values.hash(List.of(one))).isEqualTo(Values.hash(one));
    }

    @Test
    void equalNumbersHashAlike() {
        for (String n : List.of("1000000000000000000", "9223372036854775807", "-9223372036854775808", "99999999999999999999")) {
            AtomicValue integer = IntegerValue.of(new java.math.BigInteger(n));
            AtomicValue decimal = DecimalValue.of(new BigDecimal(n));
            assertThat(Values.equal(integer, decimal)).as(n).isTrue();
            assertThat(Values.hash(integer)).as(n).isEqualTo(Values.hash(decimal));
        }
    }

    // ------------------------------------------------------------------ the run's meter

    private static final javax.xml.namespace.QName LIMIT_FUEL = new javax.xml.namespace.QName(XmlError.ENGINE_CODES, "LIMIT-FUEL");
    private static final javax.xml.namespace.QName CANCELLED = new javax.xml.namespace.QName(XmlError.ENGINE_CODES, "CANCELLED");

    /** A meter with {@code fuel} units, which throws the run's LIMIT-FUEL error once they are spent. */
    private static Meter fuel(long fuel) {
        long[] left = {fuel};
        return units -> {
            left[0] -= units;
            if (left[0] < 0) throw new RunError(RunError.Kind.LIMIT, LIMIT_FUEL, null, "the fuel is spent", null);
        };
    }

    /** A meter that throws the run's CANCELLED error once the thread is interrupted. */
    private static final Meter CANCELLING = units -> {
        if (Thread.currentThread().isInterrupted()) {
            throw new RunError(RunError.Kind.LIMIT, CANCELLED, null, "the run was cancelled", null);
        }
    };

    private static javax.xml.namespace.QName runError(Step step) {
        try {
            step.run();
        } catch (RunError e) {
            return e.code();
        } catch (TypeProblem e) {
            return new javax.xml.namespace.QName(e.code());
        }
        return new javax.xml.namespace.QName("ok");
    }

    @Test
    void aPatternIsMatchedOnTheRunsFuel() throws TypeProblem {
        SimpleType letters = r(b(BuiltInType.STRING), f("pattern", "[a-z]*"));
        String mega = "a".repeat(1 << 20);
        RegexRun plenty = new RegexRun(RegexLimits.defaults(), fuel(Long.MAX_VALUE));
        assertThat(((AtomicValue) SimpleTypes.value(letters, mega, NS, plenty)).stringValue().length()).isEqualTo(1 << 20);
        RegexRun little = new RegexRun(RegexLimits.defaults(), fuel(1000));
        assertThat(runError(() -> SimpleTypes.value(letters, mega, NS, little))).isEqualTo(LIMIT_FUEL);
        RegexRun little2 = new RegexRun(RegexLimits.defaults(), fuel(1000));
        assertThat(runError(() -> SimpleTypes.cast(letters, mega, NS, little2))).isEqualTo(LIMIT_FUEL);
        RegexRun little3 = new RegexRun(RegexLimits.defaults(), fuel(1000));
        assertThat(runError(() -> SimpleTypes.cast(letters, StringValue.of(mega), NS, little3))).isEqualTo(LIMIT_FUEL);
        SimpleType words = r(SimpleTypes.list(letters, V11), f("pattern", "[a-z ]*"));
        RegexRun little4 = new RegexRun(RegexLimits.defaults(), fuel(1000));
        assertThat(runError(() -> SimpleTypes.value(words, mega, NS, little4))).isEqualTo(LIMIT_FUEL);
    }

    @Test
    void aPatternMatchEndsWhenTheRunIsCancelled() throws TypeProblem {
        SimpleType letters = r(b(BuiltInType.STRING), f("pattern", "[a-z]*"));
        String mega = "a".repeat(1 << 20);
        RegexRun run = new RegexRun(RegexLimits.defaults(), CANCELLING);
        Thread.currentThread().interrupt();
        try {
            assertThat(runError(() -> SimpleTypes.value(letters, mega, NS, run))).isEqualTo(CANCELLED);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void anEnumerationIsReadOnTheProgramsMeter() throws TypeProblem {
        String mega = "a".repeat(1 << 20);
        SimpleType letters = r(b(BuiltInType.STRING), f("pattern", "[a-z]*"));
        assertThat(runError(() -> SimpleTypes.restrict(letters, List.of(f("enumeration", mega)), V11, REGEXES, fuel(1000))))
                .isEqualTo(LIMIT_FUEL);
    }

    // ------------------------------------------------------------------ availability

    @Test
    void typesAndFacetsAreAvailableByName() {
        assertThat(SimpleTypes.typeAvailable(new QName(Namespaces.XS, "dateTimeStamp", "xs"))).isTrue();
        assertThat(SimpleTypes.typeAvailable(new QName(Namespaces.XS, "anyType", "xs"))).isTrue();
        assertThat(SimpleTypes.typeAvailable(new QName(Namespaces.XS, "error", "xs"))).isTrue();
        assertThat(SimpleTypes.typeAvailable(new QName(Namespaces.XS, "untypedAtomic", "xs"))).isFalse();
        assertThat(SimpleTypes.typeAvailable(new QName(Namespaces.XS, "numeric", "xs"))).isFalse();
        assertThat(SimpleTypes.typeAvailable(new QName(Namespaces.XS, "precisionDecimal", "xs"))).isFalse();
        assertThat(SimpleTypes.typeAvailable(QName.of("urn:x", "string"))).isFalse();
        assertThat(SimpleTypes.facetAvailable(new QName(Namespaces.XS, "explicitTimezone", "xs"))).isTrue();
        assertThat(SimpleTypes.facetAvailable(new QName(Namespaces.XS, "assertion", "xs"))).isTrue();
        assertThat(SimpleTypes.facetAvailable(new QName(Namespaces.XS, "maxScale", "xs"))).isFalse();
        assertThat(SimpleTypes.facetAvailable(QName.of("urn:x", "length"))).isFalse();
    }
}
