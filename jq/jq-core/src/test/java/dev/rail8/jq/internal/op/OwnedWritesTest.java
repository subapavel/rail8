package dev.rail8.jq.internal.op;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import dev.rail8.jq.internal.value.BuiltArray;
import dev.rail8.jq.internal.value.BuiltObject;
import dev.rail8.jq.internal.value.BuiltString;
import dev.rail8.jq.internal.value.DoubleNumber;
import dev.rail8.jq.query.run.Charges;
import dev.rail8.jq.query.run.FilterException;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.query.run.RunState;
import dev.rail8.jq.query.run.Termination;
import dev.rail8.jq.query.run.Termination.Budget;
import dev.rail8.jq.value.JqString;
import dev.rail8.jq.value.JqValue;
import java.lang.reflect.Modifier;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Writes in place by an owner, on built arrays and objects and through {@link Paths}: a level is written in place only
 * when it is stamped with the write's owner and every level above it was kept in place too, and is copied and stamped
 * otherwise; a write that fails, by an error or a budget, changes nothing, a delete of many paths included; a slice
 * carries its array's owner but is never stamped; and the owner a value was made with never changes.
 */
class OwnedWritesTest {

  @Test
  void aLevelIsKeptInPlaceOnlyUnderLevelsKeptInPlace() {
    RunState state = running(Long.MAX_VALUE);
    Owner o = new Owner();
    BuiltArray inner = array(o, num(1), num(2));
    BuiltArray root = array(o, inner, num(3));

    JqValue written = Paths.setpath(state, o, root, keys(num(0), num(1)), num(9));

    assertThat(written).as("the root stamped with the owner, kept in place").isSameAs(root);
    assertThat(root.member(state, 0)).as("the inner level stamped with the owner, kept in place").isSameAs(inner);
    assertThat(root.toJson()).as("the root after the write").isEqualTo("[[1,9],3]");

    BuiltArray shared = array(o, num(1), num(2));
    BuiltArray unowned = array(null, shared, num(3));
    JqValue copied = Paths.setpath(state, o, unowned, keys(num(0), num(1)), num(9));

    assertThat(copied).as("a root not stamped with the owner, copied").isNotSameAs(unowned);
    assertThat(((BuiltArray) copied).stampedBy(o)).as("the root's copy is stamped with the owner").isTrue();
    assertThat(((BuiltArray) copied).member(state, 0)).as("a stamped level under a copied one, copied too").isNotSameAs(shared);
    assertThat(copied.toJson()).as("the copy").isEqualTo("[[1,9],3]");
    assertThat(unowned.toJson()).as("the root not stamped, as it was").isEqualTo("[[1,2],3]");
    assertThat(shared.toJson()).as("the level under it, as it was").isEqualTo("[1,2]");
  }

  @Test
  void anotherOwnerAndNoOwnerCopy() {
    RunState state = running(Long.MAX_VALUE);
    Owner o = new Owner();
    BuiltArray theirs = array(new Owner(), num(1));

    JqValue mine = Paths.setpath(state, o, theirs, keys(num(0)), num(9));
    JqValue none = Paths.setpath(state, array(null, num(1)), array(null, num(0)), num(9));

    assertThat(mine).as("an array of another owner, copied").isNotSameAs(theirs);
    assertThat(theirs.toJson()).as("the other owner's array, as it was").isEqualTo("[1]");
    assertThat(((BuiltArray) none).stampedBy(Owner.NONE)).as("the native write, a write without an owner, stamps nothing").isFalse();
    assertThat(((BuiltArray) none).carries(Owner.NONE)).as("an unstamped array carries no owner").isFalse();
  }

  @Test
  void aWriteThatRaisesChangesNothing() {
    RunState state = running(Long.MAX_VALUE);
    Owner o = new Owner();
    BuiltArray inner = array(o, num(1));
    BuiltArray root = array(o, inner);

    assertThatExceptionOfType(FilterException.class)
        .as("a string key on the inner array")
        .isThrownBy(() -> Paths.setpath(state, o, root, keys(num(0), BuiltString.of("x")), num(9)));
    assertThatExceptionOfType(FilterException.class)
        .as("a negative index before the start of the root")
        .isThrownBy(() -> Paths.setpath(state, o, root, keys(num(-5)), num(9)));

    assertThat(root.toJson()).as("the root after both errors").isEqualTo("[[1]]");
    assertThat(root.member(state, 0)).as("its inner level").isSameAs(inner);
  }

  @Test
  void aGrowthOverTheBudgetChangesNothing() {
    Owner o = new Owner();
    BuiltArray array = array(o, num(1));
    RunState built = running(Charges.ELEMENT);
    Termination over = assertThatExceptionOfType(Termination.class).as("a put past the slots").isThrownBy(() -> array.put(built, 9, num(9))).actual();
    assertThat(over.budget()).as("its budget").isEqualTo(Budget.BYTES_BUILT);
    assertThat(array.toJson()).as("the array after the budget ended the put").isEqualTo("[1]");

    BuiltObject object = new BuiltObject(new JqString[] {BuiltString.of("a")}, new Object[] {num(1)}, 1, o);
    RunState none = running(0);
    assertThatExceptionOfType(Termination.class).as("a new key past the key list").isThrownBy(() -> object.put(none, BuiltString.of("b"), num(2)));
    assertThat(object.toJson()).as("the object after the budget ended the put").isEqualTo("{\"a\":1}");
  }

  @Test
  void anArrayGrowsByDoublingAndChargesTheSlotsItAdds() {
    RunState state = running(Long.MAX_VALUE);
    BuiltArray array = array(new Owner(), num(0));
    long before = state.built();

    array.put(state, 1, num(1));
    long first = state.built() - before;
    array.put(state, 2, num(2));
    array.put(state, 3, num(3));
    array.put(state, 6, num(6));
    array.put(state, 2, num(9));

    assertThat(first).as("the charge of the first growth, from 1 slot to 4").isEqualTo(3 * Charges.ELEMENT);
    assertThat(state.built() - before).as("the charges up to 8 slots").isEqualTo(7 * Charges.ELEMENT);
    assertThat(array.toJson()).as("the array").isEqualTo("[0,1,9,3,null,null,6]");
    assertThat(array.length()).as("its length").isEqualTo(7);
  }

  @Test
  void anObjectKeepsFindingItsKeysAsItGrowsAndShrinks() {
    RunState state = running(Long.MAX_VALUE);
    BuiltObject object = new BuiltObject(new JqString[0], new Object[0], 0, new Owner());
    for (int i = 0; i < 100; i++) {
      object.put(state, BuiltString.of("k" + i), num(i));
      assertThat(object.get(state, "k" + i)).as("k%d right after its put", i).isNotNull();
    }
    for (int i = 0; i < 100; i += 3) {
      object.put(state, BuiltString.of("k" + i), num(-i));
    }
    for (int i = 0; i < 100; i++) {
      assertThat(object.get(state, "k" + i).toJson()).as("k%d", i).isEqualTo(String.valueOf(i % 3 == 0 ? -i : i));
    }
    assertThat(object.size()).as("the size after writes of existing keys").isEqualTo(100);

    object.remove(Set.of("k1", "k50", "k99"));
    object.put(state, BuiltString.of("k1"), num(1000));

    assertThat(object.size()).as("the size after three removes and one put").isEqualTo(98);
    assertThat(object.get(state, "k50")).as("a removed key").isNull();
    assertThat(object.get(state, "k1").toJson()).as("a removed key put again").isEqualTo("1000");
    assertThat(object.key(97).value()).as("the key put again, last").isEqualTo("k1");
  }

  @Test
  void aSliceCarriesTheOwnerButIsNeverStamped() {
    RunState state = running(Long.MAX_VALUE);
    Owner o = new Owner();
    BuiltArray array = array(o, num(1), num(2), num(3));

    BuiltArray slice = array.slice(state, 1, 3);
    BuiltArray sliceOfSlice = slice.slice(state, 0, 1);
    BuiltArray unowned = array(null, num(1), num(2)).slice(state, 0, 1);

    assertThat(slice.carries(o)).as("a slice carries its array's owner").isTrue();
    assertThat(slice.stampedBy(o)).as("a slice is not stamped").isFalse();
    assertThat(sliceOfSlice.carries(o)).as("a slice of the slice carries it too").isTrue();
    assertThat(sliceOfSlice.stampedBy(o)).as("and is not stamped").isFalse();
    assertThat(slice.carries(new Owner())).as("a slice carries no other owner").isFalse();
    assertThat(unowned.carries(Owner.NONE)).as("a slice of an unstamped array carries nothing").isFalse();

    JqValue written = Paths.setpath(state, o, slice, keys(num(0)), num(9));
    assertThat(written).as("a write by the owner copies the slice").isNotSameAs(slice);
    assertThat(slice.toJson()).as("the slice after the write").isEqualTo("[2,3]");
    assertThat(array.toJson()).as("its array").isEqualTo("[1,2,3]");
  }

  @Test
  void anOwnedDeleteRemovesInPlaceOnlyUnderLevelsKeptInPlace() {
    RunState state = running(Long.MAX_VALUE);
    Owner o = new Owner();
    BuiltArray inner = array(o, num(1), num(2), num(3));
    BuiltArray root = array(o, inner, num(4));
    BuiltArray shared = array(o, num(1), num(2));
    BuiltArray unowned = array(null, shared);

    JqValue kept = Paths.delpaths(state, o, root, array(null, array(null, num(0), num(1)), array(null, num(1))));
    JqValue copied = Paths.delpaths(state, o, unowned, array(null, array(null, num(0), num(0))));

    assertThat(kept).as("the stamped root, kept in place").isSameAs(root);
    assertThat(root.toJson()).as("the root after the deletes").isEqualTo("[[1,3]]");
    assertThat(root.member(state, 0)).as("the inner level, kept in place").isSameAs(inner);
    assertThat(copied.toJson()).as("the copy of the unstamped root").isEqualTo("[[2]]");
    assertThat(shared.toJson()).as("the stamped level under the unstamped root, as it was").isEqualTo("[1,2]");
  }

  @Test
  void anOwnedDeleteThatEndsPartwayChangesNothing() {
    Owner o = new Owner();
    JqValue paths = array(null, array(null, num(0), num(0)), array(null, num(1), num(0)));
    long steps = steps(o, paths, () -> array(o, array(o, num(1), num(2), num(3)), array(o, num(4), num(5), num(6))));

    BuiltArray first = array(o, num(1), num(2), num(3));
    BuiltArray second = array(o, num(4), num(5), num(6));
    BuiltArray root = array(o, first, second);
    endsOneStepShort(steps, o, root, paths);
    assertThat(root.toJson()).as("the root after the budget ended the delete at its second level").isEqualTo("[[1,2,3],[4,5,6]]");
    assertThat(root.member(running(Long.MAX_VALUE), 0)).as("its first level").isSameAs(first);
    assertThat(first.length()).as("the first level's length").isEqualTo(3);

    long copying = steps(o, paths, () -> array(o, array(null, num(1), num(2)), array(o, num(4), num(5))));
    BuiltArray unowned = array(null, num(1), num(2));
    BuiltArray over = array(o, unowned, array(o, num(4), num(5)));
    endsOneStepShort(copying, o, over, paths);
    assertThat(over.member(running(Long.MAX_VALUE), 0)).as("the owned root's slot of the level it copied").isSameAs(unowned);
    assertThat(over.toJson()).as("the owned root after the budget ended the delete").isEqualTo("[[1,2],[4,5]]");
  }

  @Test
  void aLevelReachedAgainIsReadWithItsDeletesAndChangesNothingUntilTheEnd() {
    Owner o = new Owner();
    JqValue paths = array(null, array(null, num(-1), num(0)), array(null, num(2), num(-1)), array(null, num(0)));
    RunState state = running(Long.MAX_VALUE);
    BuiltArray inner = array(o, num(3), num(4), num(5));

    JqValue done = Paths.delpaths(state, o, array(o, num(1), num(2), inner), paths);
    long steps = state.steps();

    assertThat(done.toJson()).as("-1 and 2 reach the same element, the second seeing the first's delete as jq does").isEqualTo("[2,[4]]");

    BuiltArray kept = array(o, num(3), num(4), num(5));
    BuiltArray root = array(o, num(1), num(2), kept);
    endsOneStepShort(steps, o, root, paths);
    assertThat(root.toJson()).as("the root after the budget ended the delete past the second visit").isEqualTo("[1,2,[3,4,5]]");
    assertThat(root.member(running(Long.MAX_VALUE), 2)).as("the level reached twice").isSameAs(kept);
    assertThat(kept.length()).as("its length").isEqualTo(3);
  }

  @Test
  void theOwnerOfAValueNeverChanges() throws NoSuchFieldException {
    for (Class<?> c : new Class<?>[] {BuiltArray.class, BuiltObject.class}) {
      assertThat(Modifier.isFinal(c.getDeclaredField("owner").getModifiers())).as("%s's owner is final", c.getSimpleName()).isTrue();
    }
  }

  /** The steps an owned delete of {@code paths} takes from the root that {@code root} supplies. */
  private static long steps(Owner o, JqValue paths, Supplier<BuiltArray> root) {
    RunState state = running(Long.MAX_VALUE);
    Paths.delpaths(state, o, root.get(), paths);
    return state.steps();
  }

  /** Runs the owned delete of {@code paths} from {@code root} with one step fewer than it takes, which ends it. */
  private static void endsOneStepShort(long steps, Owner o, BuiltArray root, JqValue paths) {
    RunState state = new RunState();
    state.begin(steps - 1, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE);
    Termination over = assertThatExceptionOfType(Termination.class).as("the delete one step short").isThrownBy(() -> Paths.delpaths(state, o, root, paths)).actual();
    assertThat(over.budget()).as("its budget").isEqualTo(Budget.STEPS);
  }

  private static RunState running(long bytesBuilt) {
    RunState state = new RunState();
    state.begin(Long.MAX_VALUE, Long.MAX_VALUE, bytesBuilt, Long.MAX_VALUE);
    return state;
  }

  private static BuiltArray array(Owner o, Object... elements) {
    return new BuiltArray(elements, elements.length, o);
  }

  private static JqValue[] keys(JqValue... keys) {
    return keys;
  }

  private static DoubleNumber num(double v) {
    return new DoubleNumber(v);
  }
}
