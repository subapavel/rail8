package dev.rail8.jq.internal.value;

import dev.rail8.jq.internal.json.Printer;
import dev.rail8.jq.query.run.Charges;
import dev.rail8.jq.query.run.Owned;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.query.run.RunState;
import dev.rail8.jq.value.JqArray;
import dev.rail8.jq.value.JqNull;
import dev.rail8.jq.value.JqValue;
import java.util.Arrays;
import java.util.Objects;

/**
 * An array built at run time, a construction's or a slice's: elements {@code [0, length)} of {@code elements}, each a
 * view or a built value. Public only so the kind can permit it. Equality is the object's, never jq's.
 *
 * <p>An array stamped with an {@link Owner} when it was made may be written in place by a write that carries the same
 * owner, through {@link #put} and {@link #remove}, while the update that made it still holds it alone; every other
 * array is never written once made. A write charges and ticks before it changes anything, and writes the length last.
 * An array sliced from one that carries an owner records that owner as its cut-from mark: it is never stamped and
 * never written, but it {@link #carries} the owner, since it shares the elements.
 */
public final class BuiltArray implements JqArray, Members, Owned {
  /** The elements, each a {@link JqValue}, in {@code [0, length)}; a collector's array, so it may be longer. */
  private Object[] elements;

  private int length;

  /** The {@link Owner} stamped at the array's making, a {@link Cut} for a slice of an array carrying one, or null. */
  private final Object owner;

  /**
   * The array of the values {@code [0, length)} of {@code elements}, which it keeps without a copy: the caller never
   * writes the array again.
   *
   * <p>It sets its fields itself rather than through another constructor: a collect inlines it into its own frame, one
   * frame per level of a deep descent, and each delegating constructor C1 inlines there makes that frame larger.
   */
  public BuiltArray(Object[] elements, int length) {
    this.elements = elements;
    this.length = length;
    this.owner = null;
  }

  /**
   * {@link #BuiltArray(Object[], int)} stamped with {@code owner}, or with nothing for null: a stamped array's {@code
   * elements} are its own, shared with no other value, so a write that carries {@code owner} may change them.
   */
  public BuiltArray(Object[] elements, int length, Owner owner) {
    this(elements, length, (Object) owner);
  }

  private BuiltArray(Object[] elements, int length, Object owner) {
    this.elements = elements;
    this.length = length;
    this.owner = owner;
  }

  /** Whether the array was stamped with {@code o} at its making: the test of a write in place. */
  public boolean stampedBy(Owner o) {
    return owner == o;
  }

  /** Whether the array was stamped with {@code o}, or was sliced from an array that carried {@code o}. */
  @Override
  public boolean carries(Owner o) {
    return owner == o || owner instanceof Cut cut && cut.from() == o;
  }

  /**
   * Writes {@code v} at {@code at}, {@code 0 <= at}, in place: an array stamped by the write's owner only. Past the
   * end, the elements up to {@code at} become null, one tick each and one for {@code v}, and when the slots run out
   * they grow to twice the length, or to {@code at + 1} when that is more, charging the slots they add.
   */
  public void put(RunState state, int at, Object v) {
    if (at < length) {
      elements[at] = v;
      return;
    }
    int added = at + 1 - length;
    state.tick(added);
    if (at >= elements.length) {
      // at is at most Integer.MAX_VALUE >> 2, jv_set's largest index, so the capacity always holds it.
      int capacity = (int) Math.min(MAX_LENGTH, Math.max(at + 1L, Math.max(FIRST, 2L * length)));
      state.chargeBuilt(Charges.ELEMENT * (capacity - elements.length));
      elements = Arrays.copyOf(elements, capacity);
    }
    Arrays.fill(elements, length, at, JqNull.NULL);
    elements[at] = v;
    length = at + 1;
  }

  /**
   * Removes in place every element whose place {@code i} has a nonzero sum {@code cover[0] + … + cover[i]}, keeping the
   * others in order: an array stamped by the write's owner only. It ticks and charges nothing: the caller ticks once per
   * element, kept or dropped, before its first change. The length is written last.
   */
  public void remove(int[] cover) {
    int kept = 0;
    int covered = 0;
    for (int i = 0; i < length; i++) {
      covered += cover[i];
      if (covered == 0) {
        elements[kept++] = elements[i];
      }
    }
    Arrays.fill(elements, kept, length, null);
    length = kept;
  }

  /** jq's compact text. */
  @Override
  public String toJson() {
    return Printer.json(this);
  }

  @Override
  public int length() {
    return length;
  }

  /** @throws IndexOutOfBoundsException unless {@code 0 <= i < length()} */
  @Override
  public JqValue get(int i) {
    return (JqValue) elements[Objects.checkIndex(i, length)];
  }

  /**
   * The elements {@code [from, to)}, {@code 0 <= from <= to <= length()}, as a new array: one tick per element copied,
   * and the copy charged as a built container of as many elements before it is allocated. When this array carries an
   * owner, the slice carries it as its cut-from mark.
   */
  public BuiltArray slice(RunState state, int from, int to) {
    state.tick(to - from);
    state.chargeBuilt(Charges.CONTAINER + Charges.ELEMENT * (to - from));
    Object mark = owner instanceof Owner o ? new Cut(o) : owner;
    return new BuiltArray(Arrays.copyOfRange(elements, from, to), to - from, mark);
  }

  /** The cursor of the first element, its index, or -1 for an empty array. */
  @Override
  public int first() {
    return length > 0 ? 0 : -1;
  }

  /** The cursor after the element at {@code i}, or -1 after the last. */
  @Override
  public int next(RunState state, int i) {
    return i + 1 < length ? i + 1 : -1;
  }

  /** The element at {@code i}. */
  @Override
  public JqValue member(RunState state, int i) {
    return (JqValue) elements[i];
  }

  /** The longest array built: {@code jdk.internal.util.ArraysSupport.SOFT_MAX_ARRAY_LENGTH}, below the VMs' limits. */
  private static final int MAX_LENGTH = Integer.MAX_VALUE - 8;

  /** The fewest slots an array grows to. */
  private static final int FIRST = 4;

  /** The cut-from mark of a slice: the owner the array it was sliced from carried. Never a stamp. */
  private record Cut(Owner from) {}
}
