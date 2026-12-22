package dev.rail8.jq.internal.op;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import dev.rail8.jq.JqEngine;
import dev.rail8.jq.JsonDoc;
import dev.rail8.jq.internal.value.BuiltArray;
import dev.rail8.jq.internal.value.BuiltString;
import dev.rail8.jq.internal.value.DoubleNumber;
import dev.rail8.jq.internal.value.LiteralNumber;
import dev.rail8.jq.internal.value.Members;
import dev.rail8.jq.internal.value.MergeSort;
import dev.rail8.jq.internal.value.Numbers;
import dev.rail8.jq.internal.value.Order;
import dev.rail8.jq.query.run.FilterException;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.query.run.Path;
import dev.rail8.jq.query.run.RunState;
import dev.rail8.jq.query.run.Termination;
import dev.rail8.jq.query.run.Termination.Budget;
import dev.rail8.jq.value.JqNull;
import dev.rail8.jq.value.JqNumber;
import dev.rail8.jq.value.JqValue;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * An update's delete list ({@link DeleteList}) and its {@code delpaths}: a list whose paths come in sorted order skips
 * the sort, and charges the very ticks the sort would have charged, so the call ticks, charges and gives what the
 * {@code delpaths} of the list's array gives. Its compare of two tick-free keys agrees with {@link Order#compare}; a key
 * that is not tick-free sends the list to the sort; and the in-order branch, like the other, changes nothing until its
 * whole walk has passed.
 */
class DeleteListTest {
  private static final Supplier<JqValue> NULL = () -> JqNull.NULL;

  /** A document whose members are views: a short number, a fraction, a string, an empty string, -0 and a long token. */
  private static final List<JqValue> VIEWS = views("[1, 2.5, \"ab\", \"\", -0, 7, \"ab\", 1.0, 12345678901234567890]");

  @Test
  void anInOrderListTicksAsTheSortDoes() {
    sameAsTheSort("one path", List.<JqValue[]>of(keys(num(3))), NULL, true);
    sameAsTheSort("[0] before [0,1]", List.of(keys(num(0)), keys(num(0), num(1))), NULL, true);
    sameAsTheSort("duplicate paths", List.of(keys(num(0), str("a")), keys(num(0), str("a")), keys(num(0), str("a")), keys(num(1))), NULL, true);
    sameAsTheSort("an empty first path", List.of(keys(), keys(num(0)), keys(num(1), str("x"))), NULL, true);
    sameAsTheSort("a number and a string at one level", List.of(keys(num(5), num(1)), keys(num(5), str("")), keys(num(5), str("b"))), NULL, true);
    sameAsTheSort(
        "strings of 0, 5 and 1 024 bytes",
        List.of(keys(str(""), str("x")), keys(str(""), str("y")), keys(str("abcde"), str("abcde")), keys(str("abcde"), str("abcdf")), keys(str("q".repeat(1024)), num(1)), keys(str("q".repeat(1024)), num(2))),
        NULL,
        true);
    sameAsTheSort(
        "keys shared as Order equals, not as equals",
        List.of(keys(lit("1"), str("a")), keys(num(1.0), str("b")), keys(lit("2"), num(0)), keys(num(2.0), num(1))),
        NULL,
        true);
    sameAsTheSort("-0 against 0", List.of(keys(Numbers.negate(lit("0")), num(1)), keys(num(-0.0), num(2)), keys(lit("0"), num(3)), keys(num(0), num(4))), NULL, true);
    sameAsTheSort(
        "the infinities",
        List.of(keys(num(Double.NEGATIVE_INFINITY)), keys(num(-1e300)), keys(num(1e300)), keys(num(Double.POSITIVE_INFINITY), num(0)), keys(num(Double.POSITIVE_INFINITY), num(1))),
        NULL,
        true);
    sameAsTheSort(
        "keys read from a document",
        List.of(keys(VIEWS.get(4), VIEWS.get(0)), keys(VIEWS.get(0), VIEWS.get(2)), keys(VIEWS.get(7), VIEWS.get(6)), keys(VIEWS.get(1)), keys(VIEWS.get(5), VIEWS.get(3)), keys(VIEWS.get(3))),
        NULL,
        true);
    for (int size : new int[] {2, 3, 5, 7, 8, 9, 1001}) {
      List<JqValue[]> paths = new ArrayList<>();
      for (int i = 0; i < size; i++) {
        paths.add(keys(num(i / 3), i % 3 == 2 ? str("k" + i) : num(i)));
      }
      sameAsTheSort(size + " paths", paths, NULL, true);
    }
  }

  @Test
  void equalNumbersOfBothKindsInEveryOrder() {
    List<JqValue> four = List.of(lit("1"), num(1.0), lit("2"), num(2.0));
    for (List<JqValue> order : permutations(four)) {
      List<JqValue[]> paths = new ArrayList<>();
      for (JqValue key : order) {
        paths.add(keys(key));
      }
      boolean sorted = Order.compare(running(), order.get(0), order.get(1)) <= 0
          && Order.compare(running(), order.get(1), order.get(2)) <= 0
          && Order.compare(running(), order.get(2), order.get(3)) <= 0;
      Owner o = new Owner();
      sameAsTheSort("1, 1.0, 2, 2.0 as " + order, paths, () -> new BuiltArray(new Object[] {num(10), num(11), num(12), num(13)}, 4, o), o, sorted);
    }
  }

  @Test
  void randomSortedListsTickAsTheSortDoes() {
    Random random = new Random(1189);
    List<JqValue> pool =
        List.of(
            lit("0"), num(0), lit("1"), num(1.0), num(1.5), lit("2"), num(-3), num(1e300), num(Double.POSITIVE_INFINITY), Numbers.negate(lit("0")), str(""),
            str("a"), str("ab"), str("\u00e9"), str("\uffff"), str("z".repeat(1024)), str("z".repeat(1023) + "y"), VIEWS.get(0), VIEWS.get(1), VIEWS.get(2),
            VIEWS.get(3), VIEWS.get(4));
    for (int round = 0; round < 300; round++) {
      int n = 1 + random.nextInt(round < 250 ? 40 : 600);
      JqValue[][] paths = new JqValue[n][];
      for (int i = 0; i < n; i++) {
        JqValue[] path = new JqValue[random.nextInt(5)];
        for (int e = 0; e < path.length; e++) {
          path[e] = pool.get(random.nextInt(random.nextBoolean() ? 4 : pool.size()));
        }
        paths[i] = path;
      }
      RunState sorting = running();
      Object[] sorted = MergeSort.sort(arrays(paths), n, (a, b) -> Order.compare(sorting, (JqValue) a, (JqValue) b));
      List<JqValue[]> list = new ArrayList<>();
      for (int i = 0; i < n; i++) {
        list.add(keysOf((BuiltArray) sorted[i]));
      }
      sameAsTheSort("random round " + round, list, NULL, true);
    }
  }

  @Test
  void randomListsOfEveryKindOfKeyTickAsTheSortOfTheirArraysDoes() {
    Random random = new Random(1249);
    List<JqValue> pool = new ArrayList<>(views("[{\"start\": 0, \"end\": 1}, {\"start\": 1, \"end\": null}, null, [1, 2], [1, [2]], true, \"x\"]"));
    pool.addAll(List.of(lit("0"), num(0), lit("1"), num(Double.NaN), num(-0.0), lit("12345678901234567"), str("z".repeat(2048)), str("z".repeat(2047) + "y"), VIEWS.get(0), VIEWS.get(8)));
    for (int round = 0; round < 300; round++) {
      int n = 1 + random.nextInt(round < 250 ? 40 : 600);
      List<JqValue[]> list = new ArrayList<>();
      for (int i = 0; i < n; i++) {
        JqValue[] path = new JqValue[random.nextInt(5)];
        for (int e = 0; e < path.length; e++) {
          path[e] = pool.get(random.nextInt(random.nextBoolean() ? 3 : pool.size()));
        }
        list.add(path);
      }
      sameAsTheSort("random round " + round, list, NULL, new Owner(), null);
    }
  }

  @Test
  void aPathTooDeepFailsTheDeleteOfAListOutOfOrderAsItFailsTheNative() {
    JqValue[] deep = new JqValue[Paths.MAX_DEPTH + 1];
    Arrays.fill(deep, num(0));
    List<JqValue[]> paths = List.of(keys(num(1)), deep, keys(num(0)));
    assertThat(list(running(), paths).inOrder()).as("a list with a path of 10 001 keys, in order").isFalse();
    sameAsTheSort("a path of 10 001 keys", paths, NULL, new Owner(), false);
    RunState state = running();
    DeleteList list = list(state, paths);
    assertThat(outcome(() -> Paths.delpaths(state, new Owner(), JqNull.NULL, list))).as("the delete of a path of 10 001 keys").isEqualTo("error \"Path too deep\"");
  }

  /**
   * Two paths, each one key of {@code levels} arrays nested in one another, equal all the way down. The sort compares
   * the paths at depth 0 and their keys at depth 1, so the innermost pair of values lies at depth {@code levels + 1}.
   */
  @Test
  void twoEqualKeysNestedToTheComparisonLimitFailTheSortAsTheNativeDoes() {
    for (int levels : new int[] {9_999, 10_000}) {
      List<JqValue[]> paths = List.of(keys(nested(levels)), keys(nested(levels)));
      sameAsTheSort("two keys of " + levels + " nested arrays", paths, NULL, false);
      RunState state = running();
      DeleteList list = list(state, paths);
      String outcome = outcome(() -> Paths.delpaths(state, new Owner(), JqNull.NULL, list));
      if (levels == 10_000) {
        assertThat(outcome).as("the delete of two keys of 10 000 nested arrays").isEqualTo("error \"Comparison too deep\"");
      } else {
        assertThat(outcome).as("the delete of two keys of 9 999 nested arrays").doesNotContain("Comparison too deep");
      }
    }
  }

  private static JqValue nested(int levels) {
    JqValue v = num(0);
    for (int i = 1; i < levels; i++) {
      v = new BuiltArray(new Object[] {v}, 1);
    }
    return new BuiltArray(new Object[] {v}, 1);
  }

  @Test
  void aListOutOfOrderOrWithAKeyThatIsNotTickFreeTakesTheSort() {
    sameAsTheSort("two paths out of order", List.of(keys(num(1)), keys(num(0))), NULL, false);
    sameAsTheSort("a shorter path after a longer one", List.of(keys(num(0), num(1)), keys(num(0))), NULL, false);
    sameAsTheSort("a key of 1 025 bytes", List.of(keys(str("q".repeat(1025)), num(0)), keys(str("q".repeat(1025)), num(1))), NULL, false);
    sameAsTheSort("non-short literals", List.of(keys(lit("1234567890123456"), num(0)), keys(lit("1234567890123456"), num(1)), keys(lit("1.5e3"))), NULL, false);
    sameAsTheSort("non-short literals in order", List.of(keys(lit("1.5e3")), keys(lit("1234567890123456"), num(0)), keys(lit("1234567890123456"), num(1))), NULL, false);
    sameAsTheSort("two long literals of one double", List.of(keys(lit("12345678901234567")), keys(lit("12345678901234568"))), NULL, false);
    sameAsTheSort("a non-short number of a document", List.of(keys(VIEWS.get(8), num(0)), keys(VIEWS.get(8), num(1))), NULL, false);
    sameAsTheSort("a NaN key", List.of(keys(num(Double.NaN)), keys(num(1))), NULL, false);
    sameAsTheSort("a null key", List.<JqValue[]>of(keys(JqNull.NULL)), NULL, false);
    JqValue[] deep = new JqValue[Paths.MAX_DEPTH + 1];
    java.util.Arrays.fill(deep, num(0));
    assertThat(list(running(), List.of(keys(num(0)), deep)).inOrder()).as("a list with a path of 10 001 keys, in order").isFalse();
    sameAsTheSort("a key that is not tick-free after the list was in order", List.of(keys(num(0)), keys(num(1)), keys(num(2), num(Double.NaN))), NULL, false);
  }

  @Test
  void aNumberIsPlainWhenItsLongIsAnIndexOfItsOwn() {
    List<JqValue> numbers = new ArrayList<>(views("[0, -0, 1, 7, 2147483647, 2147483648, -1, 9223372036854775807, 1.0, 1e2, 2.5, 1.0000000000000001]"));
    for (String token : List.of("0", "-0", "1", "7", "2147483647", "2147483648", "-1", "-2147483648", "9223372036854775807", "9223372036854775808", "1.0", "1e2", "1E+2", "2.5", "1.0000000000000001")) {
      numbers.add(lit(token));
    }
    for (double d : new double[] {0, -0.0, 1, 2147483647, 2147483648.0, -1, 2.5, 0x1p63, Double.NaN, Double.POSITIVE_INFINITY}) {
      numbers.add(num(d));
    }
    for (JqValue v : numbers) {
      JqNumber number = (JqNumber) v;
      boolean index = number.fitsLong() && number.longValue() >= 0 && number.longValue() <= Integer.MAX_VALUE;
      assertThat(DeleteList.plain(v)).as("%s, a %s", v.toJson(), v.getClass().getSimpleName()).isEqualTo(index);
    }
  }

  @Test
  void theCompareOfTickFreeKeysAgreesWithOrder() {
    List<JqValue> keys =
        new ArrayList<>(
            List.of(
                lit("0"), num(0), num(-0.0), Numbers.negate(lit("0")), lit("1"), num(1.0), lit("1.0"), lit("2"), num(2), num(1.5), lit("1.5"), num(-1),
                num(9007199254740993.0), lit("123456789012345"), num(123456789012345.0), num(Double.NEGATIVE_INFINITY), num(Double.POSITIVE_INFINITY),
                num(Double.MIN_VALUE), str(""), str("a"), str("b"), str("ab"), str("\u0080"), str("\u00ff"), str("\u0100"), str("\ud83d\ude00"), str("\u007f"),
                str("z".repeat(1024))));
    keys.addAll(VIEWS.subList(0, 8));
    RunState state = running();
    for (JqValue a : keys) {
      assertThat(DeleteList.tickFree(a)).as("%s is tick-free", a.toJson()).isTrue();
      for (JqValue b : keys) {
        assertThat(Integer.signum(DeleteList.compareTickFree(a, b)))
            .as("the tick-free compare of %s and %s", a.toJson(), b.toJson())
            .isEqualTo(Integer.signum(Order.compare(state, a, b)));
      }
    }
  }

  @Test
  void largeTickCountsAreChargedInChunksTheBudgetSees() {
    long total = (1L << 31) + 10;
    RunState over = new RunState();
    over.begin(total - 5, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE);
    Termination ended = assertThatExceptionOfType(Termination.class).as("2³¹ + 10 ticks under a budget of 2³¹ + 5").isThrownBy(() -> DeleteList.tick(over, total)).actual();
    assertThat(ended.budget()).as("its budget").isEqualTo(Budget.STEPS);

    RunState at = new RunState();
    at.begin(total, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE);
    DeleteList.tick(at, total);
    assertThat(at.steps()).as("the steps after 2³¹ + 10 ticks").isEqualTo(total);
  }

  @Test
  void anInOrderDeleteThatEndsPartwayChangesNothing() {
    Owner o = new Owner();
    List<JqValue[]> paths = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      paths.add(keys(num(i), num(i % 2 == 0 ? 0 : 1)));
    }
    RunState first = running();
    DeleteList list = list(first, paths);
    assertThat(list.inOrder()).as("D2's deletes, in order").isTrue();
    long stepsBefore = first.steps();
    long builtBefore = first.built();
    JqValue done = Paths.delpaths(first, o, d2(o), list);
    long steps = first.steps() - stepsBefore;
    long built = first.built() - builtBefore;
    assertThat(done.toJson()).as("D2 at 10 elements").isEqualTo("[[1],[1],[3],[3],[5],[5],[7],[7],[9],[9]]");
    assertThat(built).as("the bytes the delete builds").isPositive();

    for (long budget = 1; budget < steps; budget++) {
      endsPartwayAndChangesNothing(o, paths, budget, Long.MAX_VALUE, Budget.STEPS);
    }
    for (long budget = 0; budget < built; budget++) {
      endsPartwayAndChangesNothing(o, paths, Long.MAX_VALUE, budget, Budget.BYTES_BUILT);
    }
  }

  /**
   * Runs the delete of {@code paths} on a fresh {@code [range(10) | [., .+1]]} under {@code steps} and {@code
   * bytesBuilt}, and checks that it ends by {@code budget} and leaves the root and every level as they were: their text,
   * lengths and identity.
   */
  private static void endsPartwayAndChangesNothing(Owner o, List<JqValue[]> paths, long steps, long bytesBuilt, Budget budget) {
    BuiltArray root = d2(o);
    String text = root.toJson();
    Map<Object, Integer> lengths = new IdentityHashMap<>();
    List<Object> levels = new ArrayList<>();
    for (int i = 0; i < root.length(); i++) {
      levels.add(root.get(i));
      lengths.put(root.get(i), ((BuiltArray) root.get(i)).length());
    }
    DeleteList deletes = list(running(), paths);
    RunState state = new RunState();
    state.begin(steps, Long.MAX_VALUE, bytesBuilt, Long.MAX_VALUE);
    String at = budget == Budget.STEPS ? steps + " steps" : bytesBuilt + " bytes built";
    Termination ended = assertThatExceptionOfType(Termination.class).as("the delete under %s", at).isThrownBy(() -> Paths.delpaths(state, o, root, deletes)).actual();
    assertThat(ended.budget()).as("its budget under %s", at).isEqualTo(budget);
    assertThat(root.toJson()).as("the root after %s", at).isEqualTo(text);
    assertThat(root.length()).as("the root's length after %s", at).isEqualTo(10);
    for (int i = 0; i < 10; i++) {
      assertThat(root.get(i)).as("level %d after %s", i, at).isSameAs(levels.get(i));
      assertThat(((BuiltArray) root.get(i)).length()).as("level %d's length after %s", i, at).isEqualTo(lengths.get(levels.get(i)));
    }
  }

  /** {@code [range(10) | [., .+1]]}, every level stamped with {@code o}. */
  private static BuiltArray d2(Owner o) {
    Object[] levels = new Object[10];
    for (int i = 0; i < 10; i++) {
      levels[i] = new BuiltArray(new Object[] {num(i), num(i + 1)}, 2, o);
    }
    return new BuiltArray(levels, 10, o);
  }

  /** {@link #sameAsTheSort(String, List, Supplier, Owner, boolean)} under a fresh owner. */
  private static void sameAsTheSort(String what, List<JqValue[]> paths, Supplier<JqValue> root, boolean inOrder) {
    sameAsTheSort(what, paths, root, new Owner(), inOrder);
  }

  /**
   * Deletes {@code paths} from a fresh {@code root} through the list and through the list's array, and checks that the
   * list is in order or not as {@code inOrder} says (null: either), and that both calls give the same value, ticks and
   * bytes built.
   */
  private static void sameAsTheSort(String what, List<JqValue[]> paths, Supplier<JqValue> root, Owner o, Boolean inOrder) {
    RunState listed = running();
    DeleteList list = list(listed, paths);
    if (inOrder != null) {
      assertThat(list.inOrder()).as("%s: in order", what).isEqualTo(inOrder);
    }
    long steps = listed.steps();
    long built = listed.built();
    String byList = outcome(() -> Paths.delpaths(listed, o, root.get(), list));

    RunState sorted = running();
    DeleteList same = list(sorted, paths);
    long sortSteps = sorted.steps();
    long sortBuilt = sorted.built();
    BuiltArray array = new BuiltArray(arrays(Arrays.copyOf(same.keys(), same.size())), same.size());
    String bySort = outcome(() -> Paths.delpaths(sorted, o, root.get(), array));

    assertThat(byList).as("%s: the result", what).isEqualTo(bySort);
    assertThat(listed.steps() - steps).as("%s: the ticks", what).isEqualTo(sorted.steps() - sortSteps);
    assertThat(listed.built() - built).as("%s: the bytes built", what).isEqualTo(sorted.built() - sortBuilt);
  }

  /** The text of what {@code delete} gives, or of the error it raises. */
  private static String outcome(Supplier<JqValue> delete) {
    try {
      return delete.get().toJson();
    } catch (FilterException e) {
      return "error " + ((JqValue) e.value()).toJson();
    }
  }

  private static DeleteList list(RunState state, List<JqValue[]> paths) {
    DeleteList list = null;
    for (JqValue[] keys : paths) {
      Path p = Path.ROOT;
      for (JqValue key : keys) {
        p = p.child(key);
      }
      list = DeleteList.add(state, list, p);
    }
    return list;
  }

  private static Object[] arrays(JqValue[][] paths) {
    Object[] out = new Object[paths.length];
    for (int i = 0; i < paths.length; i++) {
      out[i] = new BuiltArray(paths[i], paths[i].length);
    }
    return out;
  }

  private static JqValue[] keysOf(BuiltArray path) {
    JqValue[] keys = new JqValue[path.length()];
    for (int i = 0; i < keys.length; i++) {
      keys[i] = path.get(i);
    }
    return keys;
  }

  private static List<List<JqValue>> permutations(List<JqValue> items) {
    if (items.isEmpty()) {
      return List.of(List.of());
    }
    List<List<JqValue>> out = new ArrayList<>();
    for (int i = 0; i < items.size(); i++) {
      List<JqValue> rest = new ArrayList<>(items);
      JqValue first = rest.remove(i);
      for (List<JqValue> tail : permutations(rest)) {
        List<JqValue> each = new ArrayList<>();
        each.add(first);
        each.addAll(tail);
        out.add(Collections.unmodifiableList(each));
      }
    }
    return out;
  }

  /** The members of the array {@code json}, each a view of its document, which stays open. */
  private static List<JqValue> views(String json) {
    JsonDoc doc = JqEngine.builder().build().newWorkspace().read(MemorySegment.ofArray(json.getBytes(UTF_8)));
    Members members = (Members) doc.root();
    RunState state = running();
    List<JqValue> out = new ArrayList<>();
    for (int c = members.first(); c != -1; c = members.next(state, c)) {
      out.add(members.member(state, c));
    }
    return out;
  }

  private static RunState running() {
    RunState state = new RunState();
    state.begin(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE);
    return state;
  }

  private static JqValue[] keys(JqValue... keys) {
    return keys;
  }

  private static DoubleNumber num(double v) {
    return new DoubleNumber(v);
  }

  private static LiteralNumber lit(String lexeme) {
    return LiteralNumber.ofLexeme(lexeme);
  }

  private static BuiltString str(String s) {
    return BuiltString.of(s);
  }
}
