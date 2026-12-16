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
    void aMapBuiltAtOnceIsTheMapOfItsPutsInTheSameOrder() {
        Random random = new Random(11);
        for (int n : new int[] {0, 1, 2, 7, 8, 9, 31, 32, 33, 100, 1_000, 5_000}) {
            AtomicValue[] keys = new AtomicValue[n + 2];
            Sequence[] values = new Sequence[n + 2];
            Set<String> seen = new HashSet<>();
            for (int i = 1; i <= n; i++) {
                String k;
                // keys whose hashes are all equal (made of "Aa" and "BB") among random ones
                if (i % 10 == 0) {
                    k = Integer.toBinaryString(i / 10).replace("0", "Aa").replace("1", "BB");
                } else {
                    do k = Long.toString(random.nextLong(), 36); while (seen.contains(k));
                }
                seen.add(k);
                keys[i] = StringValue.of(k);
                values[i] = IntegerValue.of(i);
            }
            MapItem bulk = MapItem.ofDistinct(keys, values, 1, n + 1);
            MapItem put = MapItem.EMPTY;
            for (int i = 1; i <= n; i++) put = put.put(keys[i], values[i]);
            assertThat(bulk.size()).isEqualTo(n);
            assertThat(order(bulk)).as("the order of %d keys", n).isEqualTo(order(put));
            for (int i = 1; i <= n; i++) assertThat(bulk.get(keys[i])).isSameAs(values[i]);
            assertThat(bulk.get(StringValue.of("absent"))).isNull();
            if (n > 0) {
                MapItem less = bulk.remove(keys[1]).put(StringValue.of("new"), IntegerValue.of(0));
                assertThat(order(less)).isEqualTo(order(put.remove(keys[1]).put(StringValue.of("new"), IntegerValue.of(0))));
            }
        }
    }

    private static List<String> order(MapItem m) {
        List<String> out = new ArrayList<>();
        SequenceIterator it = m.keys();
        for (Item k; (k = it.next()) != null; ) out.add(((AtomicValue) k).stringValue());
        return out;
    }

    @Test
    void anArrayBuiltAtOnceIsTheArrayOfItsAppends() {
        for (int n : new int[] {0, 1, 31, 32, 33, 64, 65, 1_024, 1_055, 1_056, 1_057, 1_088, 32 * 32 * 32 + 32, 32 * 32 * 32 + 33,
            40_000}) {
            Sequence[] members = new Sequence[n + 3];
            for (int i = 0; i < n; i++) members[i + 3] = IntegerValue.of(i);
            ArrayItem bulk = ArrayItem.of(members, 3, n + 3);
            assertThat(bulk.size()).isEqualTo(n);
            for (int i = 0; i < n; i++) assertThat(bulk.get(i)).as("member %d of %d", i, n).isSameAs(members[i + 3]);
            // appends, replacements and reads go on as on an array built by appends
            ArrayItem more = bulk;
            for (int i = n; i < n + 70; i++) more = more.append(IntegerValue.of(i));
            for (int i = 0; i < n + 70; i++) assertThat(((IntegerValue) more.get(i)).longValue()).isEqualTo(i);
            if (n > 0) assertThat(((IntegerValue) bulk.put(n - 1, IntegerValue.of(-1)).get(n - 1)).longValue()).isEqualTo(-1);
            java.util.Iterator<Sequence> it = bulk.members();
            for (int i = 0; i < n; i++) assertThat(it.next()).isSameAs(members[i + 3]);
            assertThat(it.hasNext()).isFalse();
        }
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
