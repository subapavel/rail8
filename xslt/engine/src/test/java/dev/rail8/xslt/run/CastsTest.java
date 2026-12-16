package dev.rail8.xslt.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.rail8.xslt.regex.Meter;
import dev.rail8.xslt.regex.RegexLimits;
import dev.rail8.xslt.regex.RegexRun;
import dev.rail8.xslt.regex.Regexes;
import dev.rail8.xslt.schema.XsdVersion;
import dev.rail8.xslt.types.Facet;
import dev.rail8.xslt.types.SimpleType;
import dev.rail8.xslt.types.SimpleTypes;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DateTimeValue;
import dev.rail8.xslt.xdm.DecimalValue;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Namespaces;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.QNameValue;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Casts to a type a schema derives: one path with the casts to the built-in derived types, so a value of another
 * primitive is converted first and the type's own facets, patterns among them, are checked after.
 */
class CastsTest {

    private static final Meter METER = units -> { };
    private static final RegexRun RUN = new RegexRun(RegexLimits.defaults(), METER);
    private static final int AT = 42;

    private static Facet facet(String kind, String value) {
        return new Facet(new QName(Namespaces.XS, kind, "xs"), value, false, p -> null, null, 1);
    }

    /** An {@code xs:int} at most 10 whose digits are 0 to 5. */
    private static SimpleType smallInt() throws Exception {
        return SimpleTypes.restrict(SimpleTypes.builtIn(BuiltInType.INT),
                List.of(facet("maxInclusive", "10"), facet("pattern", "[0-5]+")), XsdVersion.V1_1,
                new Regexes(RegexLimits.defaults()), METER);
    }

    private static List<Item> items(Sequence s) {
        List<Item> out = new ArrayList<>();
        SequenceIterator it = s.iterate();
        for (Item i = it.next(); i != null; i = it.next()) out.add(i);
        return out;
    }

    private static AtomicValue one(AtomicValue v, SimpleType t) {
        List<Item> out = items(Casts.cast(v, t, null, RUN, AT));
        assertThat(out).hasSize(1);
        return (AtomicValue) out.getFirst();
    }

    private static void fails(AtomicValue v, SimpleType t, String code) {
        assertThatThrownBy(() -> Casts.cast(v, t, null, RUN, AT))
                .isInstanceOfSatisfying(XdmError.class, e -> {
                    assertThat(e.code().local()).isEqualTo(code);
                    assertThat(e.offset()).isEqualTo(AT);
                });
    }

    @Test
    void aRestrictionOfABuiltInTakesItsFacetsAfterTheConversionToItsPrimitive() throws Exception {
        SimpleType t = smallInt();
        AtomicValue five = one(StringValue.of(" 5 "), t);
        assertThat(five.toString()).isEqualTo(IntegerValue.of(5, BuiltInType.INT).toString());
        assertThat(one(DoubleValue.of(3.7), t).toString()).isEqualTo(IntegerValue.of(3, BuiltInType.INT).toString());
        assertThat(one(DecimalValue.of(new BigDecimal("4.9")), t).type()).isEqualTo(BuiltInType.INT);
        assertThat(one(BooleanValue.of(true), t).toString()).isEqualTo(IntegerValue.of(1, BuiltInType.INT).toString());
        fails(StringValue.of("7"), t, "FORG0001");
        fails(DoubleValue.of(11), t, "FORG0001");
        fails(DoubleValue.of(Double.NaN), t, "FOCA0002");
        fails(StringValue.untyped("x"), t, "FORG0001");
        fails(DateTimeValue.of(BuiltInType.DATE, 2024, 1, 1, 0, 0, 0, 0, DateTimeValue.NO_TIMEZONE), t, "XPTY0004");
    }

    @Test
    void aUnionTakesTheFirstMemberInItsDeclarationThatTheValueCastsTo() throws Exception {
        SimpleType t = SimpleTypes.union(List.of(SimpleTypes.builtIn(BuiltInType.DATE), smallInt()), XsdVersion.V1_1);
        assertThat(one(BooleanValue.of(true), t).toString()).isEqualTo(IntegerValue.of(1, BuiltInType.INT).toString());
        assertThat(one(StringValue.of("2024-01-01"), t).type()).isEqualTo(BuiltInType.DATE);
        assertThat(one(DateTimeValue.of(BuiltInType.DATE_TIME, 2024, 1, 1, 9, 0, 0, 0, 60), t).type()).isEqualTo(BuiltInType.DATE);
        AtomicValue three = IntegerValue.of(3, BuiltInType.INT);
        assertThat(one(three, t)).isSameAs(three);
        fails(DoubleValue.of(9), t, "FORG0001");
        fails(DoubleValue.of(Double.NaN), t, "FORG0001");
        fails(StringValue.of("x"), t, "FORG0001");
        fails(StringValue.uri("urn:x"), t, "FORG0001");
        SimpleType integerOrDecimal = SimpleTypes.union(
                List.of(SimpleTypes.builtIn(BuiltInType.INTEGER), SimpleTypes.builtIn(BuiltInType.DECIMAL)), XsdVersion.V1_1);
        assertThat(one(DoubleValue.of(3), integerOrDecimal).type()).isEqualTo(BuiltInType.INTEGER);
        assertThat(one(BooleanValue.of(true), integerOrDecimal).type()).isEqualTo(BuiltInType.INTEGER);
        SimpleType smallFloatOrInteger = SimpleTypes.union(List.of(smallInt(), SimpleTypes.builtIn(BuiltInType.FLOAT),
                SimpleTypes.builtIn(BuiltInType.INTEGER)), XsdVersion.V1_1);
        assertThat(one(DoubleValue.of(20), smallFloatOrInteger).type()).isEqualTo(BuiltInType.FLOAT);
        assertThat(one(DoubleValue.of(2), smallFloatOrInteger).type()).isEqualTo(BuiltInType.INT);
        SimpleType dateOrDecimal = SimpleTypes.union(
                List.of(SimpleTypes.builtIn(BuiltInType.DATE), SimpleTypes.builtIn(BuiltInType.DECIMAL)), XsdVersion.V1_1);
        assertThat(one(three, dateOrDecimal)).isSameAs(three);
        SimpleType oneDigit = SimpleTypes.restrict(t, List.of(facet("pattern", "\\d")), XsdVersion.V1_1,
                new Regexes(RegexLimits.defaults()), METER);
        assertThat(one(DoubleValue.of(3), oneDigit).toString()).isEqualTo(IntegerValue.of(3, BuiltInType.INT).toString());
        fails(DoubleValue.of(10), oneDigit, "FORG0001");
        SimpleType nested = SimpleTypes.union(List.of(t, SimpleTypes.builtIn(BuiltInType.STRING)), XsdVersion.V1_1);
        assertThat(one(BooleanValue.of(true), nested).toString()).isEqualTo(IntegerValue.of(1, BuiltInType.INT).toString());
    }

    @Test
    void aUnionWithNoMemberTakesNoValueAndAQNameTypeReadsThePrefixesInScope() throws Exception {
        assertThatThrownBy(() -> Casts.castAny(IntegerValue.of(1), BuiltInType.ERROR, null, AT))
                .isInstanceOfSatisfying(XdmError.class, e -> assertThat(e.code().local()).isEqualTo("FORG0001"));
        SimpleType prefixed = SimpleTypes.restrict(SimpleTypes.builtIn(BuiltInType.QNAME), List.of(facet("pattern", ".+:.+")),
                XsdVersion.V1_1, new Regexes(RegexLimits.defaults()), METER);
        AtomicValue q = (AtomicValue) Casts.cast(StringValue.of("a:b"), prefixed, p -> p.equals("a") ? "urn:a" : null, RUN, AT);
        assertThat(((QNameValue) q).name().uri()).isEqualTo("urn:a");
        fails(StringValue.of("b"), prefixed, "FORG0001");
    }

    @Test
    void aListTakesAStringOnlyAndChecksEachItem() throws Exception {
        SimpleType t = SimpleTypes.list(smallInt(), XsdVersion.V1_1);
        assertThat(items(Casts.cast(StringValue.of(" 1 2\t3 "), t, null, RUN, AT)).stream().map(Object::toString))
                .containsExactly("xs:int(\"1\")", "xs:int(\"2\")", "xs:int(\"3\")");
        assertThat(items(Casts.cast(StringValue.of("  "), t, null, RUN, AT))).isEmpty();
        fails(StringValue.of("1 7"), t, "FORG0001");
        fails(IntegerValue.of(1), t, "XPTY0004");
    }

    @Test
    void theBuiltInDerivedTypesGoTheSamePath() {
        assertThat(((AtomicValue) Casts.castAny(IntegerValue.of(3, BuiltInType.INT), BuiltInType.NUMERIC, null, AT).first()).type())
                .isEqualTo(BuiltInType.INT);
        assertThat(((AtomicValue) Casts.castAny(BooleanValue.of(true), BuiltInType.NUMERIC, null, AT)).type())
                .isEqualTo(BuiltInType.DOUBLE);
        assertThat(items(Casts.castAny(StringValue.of(" a b "), BuiltInType.NMTOKENS, null, AT))).hasSize(2);
        assertThatThrownBy(() -> Casts.castAny(StringValue.of(" "), BuiltInType.NMTOKENS, null, AT))
                .isInstanceOfSatisfying(XdmError.class, e -> assertThat(e.code().local()).isEqualTo("FORG0001"));
        assertThatThrownBy(() -> Casts.cast(DoubleValue.of(300), BuiltInType.BYTE, null, AT))
                .isInstanceOfSatisfying(XdmError.class, e -> assertThat(e.offset()).isEqualTo(AT));
        assertThat(Casts.castable(StringValue.of("x"), BuiltInType.ERROR, null)).isFalse();
    }
}
