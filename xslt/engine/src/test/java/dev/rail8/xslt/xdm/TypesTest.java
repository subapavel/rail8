package dev.rail8.xslt.xdm;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TypesTest {

    private static final ItemType INTEGER_ITEM = new ItemType.Atomic(BuiltInType.INTEGER);
    private static final SequenceType INTEGER = new SequenceType(INTEGER_ITEM, Occurrence.ONE);
    private static final SequenceType ATOMIC = new SequenceType(new ItemType.Atomic(BuiltInType.ANY_ATOMIC_TYPE), Occurrence.ONE);

    private static SequenceType of(ItemType t, Occurrence o) { return new SequenceType(t, o); }

    private static ItemType.Atomic atomic(BuiltInType t) { return new ItemType.Atomic(t); }

    @Test
    void builtInTypesDeriveAsXsdSays() {
        assertThat(BuiltInType.UNSIGNED_BYTE.derivesFrom(BuiltInType.INTEGER)).isTrue();
        assertThat(BuiltInType.UNSIGNED_BYTE.primitive()).isEqualTo(BuiltInType.DECIMAL);
        assertThat(BuiltInType.DATE_TIME_STAMP.primitive()).isEqualTo(BuiltInType.DATE_TIME);
        assertThat(BuiltInType.ID.derivesFrom(BuiltInType.NCNAME)).isTrue();
        assertThat(BuiltInType.INTEGER.derivesFrom(BuiltInType.NUMERIC)).isTrue();
        assertThat(BuiltInType.STRING.derivesFrom(BuiltInType.NUMERIC)).isFalse();
        assertThat(BuiltInType.NOTATION.isCastTarget()).isFalse();
        assertThat(BuiltInType.NMTOKENS.isCastTarget()).isTrue();
        assertThat(BuiltInType.NMTOKENS.isGeneralizedAtomic()).isFalse();
        assertThat(BuiltInType.named("anyType").variety()).isEqualTo(BuiltInType.Variety.COMPLEX);
    }

    @Test
    void sequenceTypesMatchByItemAndCount() {
        SequenceType integers = of(INTEGER_ITEM, Occurrence.ONE_OR_MORE);
        assertThat(integers.matches(Items.of(IntegerValue.of(1), IntegerValue.of(1, BuiltInType.BYTE)))).isTrue();
        assertThat(integers.matches(Items.EMPTY)).isFalse();
        assertThat(integers.matches(DecimalValue.of(java.math.BigDecimal.ONE))).isFalse();
        assertThat(SequenceType.EMPTY.matches(Items.EMPTY)).isTrue();
        assertThat(SequenceType.EMPTY.matches(IntegerValue.ONE)).isFalse();
        assertThat(of(atomic(BuiltInType.NUMERIC), Occurrence.ONE).matches(DoubleValue.ZERO)).isTrue();
    }

    @Test
    void subtypesFollowXPathRules() {
        assertThat(of(atomic(BuiltInType.BYTE), Occurrence.ONE).subtypeOf(of(atomic(BuiltInType.NUMERIC), Occurrence.ZERO_OR_MORE))).isTrue();
        assertThat(of(atomic(BuiltInType.INTEGER), Occurrence.ZERO_OR_MORE).subtypeOf(of(atomic(BuiltInType.INTEGER), Occurrence.ONE))).isFalse();
        assertThat(SequenceType.EMPTY.subtypeOf(of(ItemType.AnyItem.INSTANCE, Occurrence.ZERO_OR_ONE))).isTrue();
        ItemType f = new ItemType.FunctionTest(List.of(of(ItemType.AnyItem.INSTANCE, Occurrence.ZERO_OR_MORE)), INTEGER);
        ItemType g = new ItemType.FunctionTest(List.of(INTEGER), of(atomic(BuiltInType.DECIMAL), Occurrence.ZERO_OR_ONE));
        assertThat(f.subtypeOf(g)).as("contravariant parameters, covariant result").isTrue();
        assertThat(g.subtypeOf(f)).isFalse();
        ItemType map = new ItemType.MapTest(atomic(BuiltInType.STRING), INTEGER);
        ItemType function = new ItemType.FunctionTest(List.of(ATOMIC), of(INTEGER_ITEM, Occurrence.ZERO_OR_ONE));
        assertThat(map.subtypeOf(function)).isTrue();
        assertThat(map.subtypeOf(ItemType.AnyMapTest.INSTANCE)).isTrue();
        assertThat(new ItemType.ArrayTest(INTEGER).subtypeOf(ItemType.AnyArrayTest.INSTANCE)).isTrue();
        assertThat(new ItemType.ElementTest(QName.of("", "a"), null, false).subtypeOf(ItemType.AnyNode.INSTANCE)).isTrue();
        assertThat(ItemType.AnyNode.INSTANCE.subtypeOf(new ItemType.ElementTest(null, null, false))).isFalse();
        assertThat(atomic(BuiltInType.NUMERIC).subtypeOf(atomic(BuiltInType.ANY_ATOMIC_TYPE))).as("a union through its members").isTrue();
        assertThat(atomic(BuiltInType.NUMERIC).subtypeOf(atomic(BuiltInType.DECIMAL))).isFalse();
        assertThat(atomic(BuiltInType.ERROR).subtypeOf(atomic(BuiltInType.DATE))).as("xs:error has no members").isTrue();
        ItemType numericToAny = new ItemType.FunctionTest(List.of(of(atomic(BuiltInType.NUMERIC), Occurrence.ONE)), SequenceType.ANY);
        assertThat(ItemType.AnyMapTest.INSTANCE.subtypeOf(numericToAny)).isTrue();
        assertThat(numericToAny.matches(MapItem.EMPTY)).isTrue();
        assertThat(ItemType.AnyMapTest.INSTANCE.subtypeOf(new ItemType.MapTest(atomic(BuiltInType.ANY_ATOMIC_TYPE), SequenceType.ANY))).isTrue();
        assertThat(ItemType.AnyArrayTest.INSTANCE.subtypeOf(new ItemType.ArrayTest(SequenceType.ANY))).isTrue();
    }

    @Test
    void compatibilityModeTakesTheFirstItemAndConvertsToNumbersOrStrings() {
        assertThat(Compatibility.number(StringValue.of(" 12 ")).value()).isEqualTo(12);
        assertThat(Compatibility.number(StringValue.of("twelve")).value()).isNaN();
        assertThat(Compatibility.number(BooleanValue.TRUE).value()).isEqualTo(1);
        assertThat(Compatibility.number(DurationValue.of(0, 1, 0, BuiltInType.DURATION)).value()).isNaN();
        assertThat(((DoubleValue) Compatibility.arithmetic(Items.EMPTY)).value()).isNaN();
        assertThat(((DoubleValue) Compatibility.arithmetic(Items.of(StringValue.of("2"), StringValue.of("x")))).value()).isEqualTo(2);
        AtomicValue day = DurationValue.of(0, 86_400, 0, BuiltInType.DAY_TIME_DURATION);
        assertThat(Compatibility.arithmetic(day)).as("a duration stays a duration").isSameAs(day);
        AtomicValue uri = AtomicValue.parse(BuiltInType.ANY_URI, "1", p -> null);
        assertThat(Compatibility.arithmetic(uri)).isSameAs(uri);
        assertThat(Compatibility.number(uri).value()).isNaN();
        assertThat(Compatibility.number(IntegerValue.of(Long.MAX_VALUE)).value()).isEqualTo(9.223372036854775807E18);
        assertThat(Compatibility.string(Items.EMPTY).stringValue()).isEmpty();
        assertThat(Compatibility.string(Items.of(IntegerValue.of(3), IntegerValue.of(4))).stringValue()).isEqualTo("3");
        AtomicValue[] numbers = Compatibility.comparands(StringValue.of("1.0"), IntegerValue.ONE, false);
        assertThat(numbers[0].sameKey(numbers[1])).isTrue();
        AtomicValue[] strings = Compatibility.comparands(StringValue.of("10"), StringValue.of("9"), false);
        assertThat(strings[0]).isInstanceOf(StringValue.class);
        AtomicValue[] relational = Compatibility.comparands(StringValue.of("10"), StringValue.of("9"), true);
        assertThat(((DoubleValue) relational[0]).value()).as("'10' < '9' compares numbers").isEqualTo(10);
        assertThat(((DoubleValue) relational[1]).value()).isEqualTo(9);
    }
}
