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
import dev.rail8.jq.query.run.Path;
import dev.rail8.jq.query.run.RunState;
import dev.rail8.jq.value.JqNull;
import dev.rail8.jq.value.JqString;
import dev.rail8.jq.value.JqValue;
import org.junit.jupiter.api.Test;

/**
 * The level calls of {@link PathEdits}, with which an update walks its left side in place: {@code enter} keeps a level
 * stamped with the owner under levels kept in place and copies any other container, stamped; {@code put} writes an
 * entered level in place and makes any other write as {@code setpath} makes it; {@code keep} lists a path to delete and
 * {@code end} deletes the listed paths, after the walk.
 */
class LevelWritesTest {
  private static final PathEdits FORMAT = PathEdits.FORMAT;

  @Test
  void enterKeepsAStampedLevelOnlyUnderLevelsKeptInPlace() {
    RunState state = running(Long.MAX_VALUE);
    Owner o = new Owner();
    BuiltArray stamped = array(o, num(1), num(2));

    assertThat(FORMAT.enter(state, o, stamped, true)).as("a stamped level under levels kept in place").isSameAs(stamped);
    Object copied = FORMAT.enter(state, o, stamped, false);
    assertThat(copied).as("a stamped level under a copied one").isNotSameAs(stamped);
    assertThat(((BuiltArray) copied).stampedBy(o)).as("its copy, stamped with the owner").isTrue();
    assertThat(((JqValue) copied).toJson()).as("its copy's elements").isEqualTo("[1,2]");

    BuiltArray theirs = array(new Owner(), num(3));
    Object mine = FORMAT.enter(state, o, theirs, true);
    assertThat(mine).as("a level of another owner").isNotSameAs(theirs);
    assertThat(((BuiltArray) mine).stampedBy(o)).as("its copy, stamped with the owner").isTrue();
  }

  @Test
  void enterCopiesAnObjectAndLeavesAScalarAsItIs() {
    RunState state = running(Long.MAX_VALUE);
    Owner o = new Owner();
    BuiltObject object = new BuiltObject(new JqString[] {BuiltString.of("a"), BuiltString.of("b")}, new Object[] {num(1), num(2)}, 2, null);

    Object entered = FORMAT.enter(state, o, object, true);

    assertThat(entered).as("an unstamped object").isNotSameAs(object);
    assertThat(((BuiltObject) entered).stampedBy(o)).as("its copy, stamped with the owner").isTrue();
    assertThat(((JqValue) entered).toJson()).as("its copy's entries, in order").isEqualTo("{\"a\":1,\"b\":2}");
    assertThat(FORMAT.enter(state, o, JqNull.NULL, true)).as("null, which a put replaces").isSameAs(JqNull.NULL);
    DoubleNumber seven = num(7);
    assertThat(FORMAT.enter(state, o, seven, false)).as("a number").isSameAs(seven);
  }

  @Test
  void enterChargesItsCopyAndNothingForALevelItKeeps() {
    RunState state = running(Long.MAX_VALUE);
    Owner o = new Owner();
    BuiltArray stamped = array(o, num(1), num(2), num(3));

    long before = state.built();
    FORMAT.enter(state, o, stamped, true);
    assertThat(state.built()).as("the charge of a level kept in place").isEqualTo(before);
    FORMAT.enter(state, o, stamped, false);
    assertThat(state.built() - before).as("the charge of a copy of three elements").isEqualTo(Charges.CONTAINER + 3 * Charges.ELEMENT);
  }

  @Test
  void putWritesAnEnteredLevelInPlace() {
    RunState state = running(Long.MAX_VALUE);
    Owner o = new Owner();
    BuiltArray array = array(o, num(1), num(2));
    BuiltObject object = new BuiltObject(new JqString[] {BuiltString.of("a")}, new Object[] {num(1)}, 1, o);

    assertThat(FORMAT.put(state, o, array, num(-1), num(9))).as("an array's element by a negative index").isSameAs(array);
    assertThat(array.toJson()).as("the array").isEqualTo("[1,9]");
    assertThat(FORMAT.put(state, o, array, num(3), num(4))).as("an array's element past its end").isSameAs(array);
    assertThat(array.toJson()).as("the array, grown with null").isEqualTo("[1,9,null,4]");
    assertThat(FORMAT.put(state, o, object, BuiltString.of("b"), num(2))).as("an object's new key").isSameAs(object);
    assertThat(object.toJson()).as("the object").isEqualTo("{\"a\":1,\"b\":2}");
  }

  @Test
  void putMakesEveryOtherWriteAsSetpathDoes() {
    RunState state = running(Long.MAX_VALUE);
    Owner o = new Owner();

    Object fromNull = FORMAT.put(state, o, JqNull.NULL, BuiltString.of("a"), num(1));
    assertThat(((JqValue) fromNull).toJson()).as("a key written into null").isEqualTo("{\"a\":1}");
    assertThat(((BuiltObject) fromNull).stampedBy(o)).as("the object made from null, stamped").isTrue();
    Object nullArray = FORMAT.put(state, o, JqNull.NULL, num(1), num(5));
    assertThat(((JqValue) nullArray).toJson()).as("an index written into null").isEqualTo("[null,5]");

    BuiltArray array = array(o, num(1), num(2), num(3));
    BuiltObject slice = new BuiltObject(new JqString[] {BuiltString.of("start"), BuiltString.of("end")}, new Object[] {num(1), num(2)}, 2, null);
    Object sliced = FORMAT.put(state, o, array, slice, array(null, num(7), num(8)));
    assertThat(((JqValue) sliced).toJson()).as("a slice written").isEqualTo("[1,7,8,3]");

    assertThatExceptionOfType(FilterException.class).as("a negative index before the start").isThrownBy(() -> FORMAT.put(state, o, array(o, num(1)), num(-5), num(9)));
    assertThatExceptionOfType(FilterException.class).as("a key on a number").isThrownBy(() -> FORMAT.put(state, o, num(1), BuiltString.of("a"), num(9)));
  }

  @Test
  void keepListsThePathsAndEndDeletesThemAfterTheWalk() {
    RunState state = running(Long.MAX_VALUE);
    Owner o = new Owner();
    BuiltArray root = array(o, num(1), num(2), num(3), num(4));

    Object deletes = FORMAT.keep(state, null, Path.ROOT.child(num(0)));
    deletes = FORMAT.keep(state, deletes, Path.ROOT.child(num(2)));
    // The walk goes on after a keep: the root is written between the keeps and the end.
    FORMAT.put(state, o, root, num(1), num(20));

    assertThat(((JqValue) FORMAT.end(state, o, root, deletes)).toJson()).as("the root without the kept paths").isEqualTo("[20,4]");
    BuiltArray untouched = array(o, num(1));
    assertThat(FORMAT.end(state, o, untouched, null)).as("the root of a walk that kept no path").isSameAs(untouched);
  }

  private static RunState running(long bytesBuilt) {
    RunState state = new RunState();
    state.begin(Long.MAX_VALUE, Long.MAX_VALUE, bytesBuilt, Long.MAX_VALUE);
    return state;
  }

  private static BuiltArray array(Owner o, Object... elements) {
    return new BuiltArray(elements, elements.length, o);
  }

  private static DoubleNumber num(double v) {
    return new DoubleNumber(v);
  }
}
