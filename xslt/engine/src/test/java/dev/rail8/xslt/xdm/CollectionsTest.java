package dev.rail8.xslt.xdm;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class CollectionsTest {

    private static final ItemType INTEGER_ITEM = new ItemType.Atomic(BuiltInType.INTEGER);
    private static final SequenceType INTEGER = new SequenceType(INTEGER_ITEM, Occurrence.ONE);
    private static final SequenceType ATOMIC = new SequenceType(new ItemType.Atomic(BuiltInType.ANY_ATOMIC_TYPE), Occurrence.ONE);

    private static AtomicValue key(long n) { return IntegerValue.of(n); }

    @Test
    void aMapAgreesWithAHashMapThroughRandomPutsAndRemoves() {
        Random random = new Random(7);
        MapItem map = MapItem.EMPTY;
        Map<Long, Long> model = new HashMap<>();
        List<MapItem> versions = new ArrayList<>();
        List<Map<Long, Long>> models = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            long k = random.nextInt(3_000);
            if (random.nextInt(3) == 0) {
                map = map.remove(key(k));
                model.remove(k);
            } else {
                long v = random.nextLong();
                map = map.put(key(k), IntegerValue.of(v));
                model.put(k, v);
            }
            if (i % 2_000 == 0) {
                versions.add(map);
                models.add(new HashMap<>(model));
            }
        }
        versions.add(map);
        models.add(model);
        for (int i = 0; i < versions.size(); i++) {
            MapItem m = versions.get(i);
            Map<Long, Long> expected = models.get(i);
            assertThat(m.size()).isEqualTo(expected.size());
            for (long k = 0; k < 3_000; k++) {
                Sequence got = m.get(key(k));
                if (expected.containsKey(k)) assertThat(((IntegerValue) got).longValue()).isEqualTo(expected.get(k));
                else assertThat(got).isNull();
            }
            Set<Long> keys = new HashSet<>();
            SequenceIterator it = m.keys();
            for (Item k; (k = it.next()) != null; ) keys.add(((IntegerValue) k).longValue());
            assertThat(keys).isEqualTo(expected.keySet());
        }
    }

    @Test
    void keysThatAreTheSameKeyShareOneEntryAndThePutKeyIsKept() {
        MapItem m = MapItem.EMPTY.put(IntegerValue.of(1), StringValue.of("a")).put(DoubleValue.of(1), StringValue.of("b"));
        assertThat(m.size()).isEqualTo(1);
        assertThat(((AtomicValue) m.get(DecimalValue.of(java.math.BigDecimal.ONE)).first()).stringValue()).isEqualTo("b");
        assertThat(((AtomicValue) m.get(IntegerValue.of(1)).first()).stringValue()).isEqualTo("b");
        assertThat(m.keys().next()).isInstanceOf(DoubleValue.class);
        assertThat(m.put(DoubleValue.NaN, Items.EMPTY).contains(FloatValue.of(Float.NaN))).isTrue();
    }

    @Test
    void collidingHashesAreKeptApart() {
        // strings with one hash code: "Aa" and "BB", and their concatenations
        List<String> colliding = List.of("AaAa", "AaBB", "BBAa", "BBBB");
        MapItem m = MapItem.EMPTY;
        for (String s : colliding) m = m.put(StringValue.of(s), StringValue.of(s));
        assertThat(m.size()).isEqualTo(4);
        for (String s : colliding) assertThat(((AtomicValue) m.get(StringValue.of(s)).first()).stringValue()).isEqualTo(s);
        m = m.remove(StringValue.of("AaBB"));
        assertThat(m.size()).isEqualTo(3);
        assertThat(m.contains(StringValue.of("AaBB"))).isFalse();
        assertThat(m.contains(StringValue.of("BBBB"))).isTrue();
    }

    @Test
    void anArrayAgreesWithAListAndEveryVersionStays() {
        ArrayItem a = ArrayItem.EMPTY;
        for (int i = 0; i < 100_000; i++) a = a.append(IntegerValue.of(i));
        ArrayItem b = a.put(77_777, StringValue.of("x"));
        assertThat(a.size()).isEqualTo(100_000);
        for (long i = 0; i < a.size(); i += 997) assertThat(((IntegerValue) a.get(i)).longValue()).isEqualTo(i);
        assertThat(((IntegerValue) a.get(99_999)).longValue()).isEqualTo(99_999);
        assertThat(((AtomicValue) b.get(77_777)).stringValue()).isEqualTo("x");
        assertThat(((IntegerValue) a.get(77_777)).longValue()).isEqualTo(77_777);
        ArrayItem s = a.slice(10, 20).insert(0, StringValue.of("first")).removeAt(1);
        assertThat(s.size()).isEqualTo(10);
        assertThat(((AtomicValue) s.get(0)).stringValue()).isEqualTo("first");
        assertThat(((IntegerValue) s.get(1)).longValue()).isEqualTo(11);
        assertThat(catchThrowableOfType(XdmError.class, () -> ArrayItem.EMPTY.get(0)).code().local()).isEqualTo("FOAY0001");
        int n = 0;
        for (var it = a.members(); it.hasNext(); n++) assertThat(((IntegerValue) it.next()).longValue()).isEqualTo(n);
        assertThat(n).isEqualTo(100_000);
    }

    @Test
    void mapsAndArraysAreFunctionsAndMatchTheirTypes() {
        MapItem m = MapItem.EMPTY.put(StringValue.of("a"), IntegerValue.of(1));
        ArrayItem a = ArrayItem.of(List.of(IntegerValue.of(1), Items.EMPTY));
        ItemType stringToInteger = new ItemType.MapTest(new ItemType.Atomic(BuiltInType.STRING), INTEGER);
        assertThat(stringToInteger.matches(m)).isTrue();
        assertThat(new ItemType.MapTest(new ItemType.Atomic(BuiltInType.INTEGER), SequenceType.ANY).matches(m)).isFalse();
        assertThat(ItemType.AnyFunctionTest.INSTANCE.matches(m)).isTrue();
        assertThat(new ItemType.ArrayTest(new SequenceType(INTEGER_ITEM, Occurrence.ZERO_OR_ONE)).matches(a)).isTrue();
        assertThat(new ItemType.ArrayTest(INTEGER).matches(a)).isFalse();
        assertThat(m.signature().subtypeOf(ItemType.AnyFunctionTest.INSTANCE)).isTrue();
    }
}
