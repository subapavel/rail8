package dev.rail8.jq.query.run;

/**
 * What a format makes of paths: the value of a path, the error for a result that is no path, the edits that update a
 * value along paths, and the level calls of an update that walks its value one level per step. A program that uses
 * paths holds one instance, shared by all its nodes that take one.
 *
 * <p>The level calls keep no state: the walking update holds the levels, the delete list and the owner. It enters each
 * level it writes, from the root down, before the first write below it; it puts each new value into the entered level
 * above it; it keeps each path whose value goes; and it ends once, after the walk.
 */
public interface PathFormat {
  /** The path {@code p} as a value, for a node that emits paths; the node has charged one step per key of {@code p}. */
  Object value(RunState s, Path p);

  /** The error for {@code result}, a result that was used as a path but was not found in the input. */
  FilterException invalid(RunState s, Object result);

  /**
   * A new edit of {@code root} for one run of an update that replaces each value at a path by the first result of a
   * filter on it, and deletes the paths whose filter gave none.
   */
  Edit modify(RunState s, Object root);

  /** A new edit of {@code root} for one run of an update that sets each path to one value and deletes nothing. */
  Edit assign(RunState s, Object root);

  /**
   * The level {@code level} entered for writes by an update that carries {@code o}: {@code level} itself when {@code
   * inPlaceAbove} holds and it was stamped with {@code o}, which the stamp alone tells; otherwise a shallow copy of it
   * stamped with {@code o}, charged per slot. Null stays null, and a scalar is given as it is, for {@link #put} to raise
   * on.
   */
  Object enter(RunState s, Owner o, Object level, boolean inPlaceAbove);

  /**
   * Writes {@code v} at {@code key} into {@code entered}, a level {@link #enter} gave or this method made, and gives the
   * level that holds it: {@code entered} itself, or a new one for a null level, a key that writes a range, or a write
   * that cannot be made in place, stamped with {@code o}. {@code o} only stamps; nothing is compared with it. The
   * format's errors and depth limits come before any write.
   */
  Object put(RunState s, Owner o, Object entered, Object key, Object v);

  /** The delete list {@code deletes}, null before the first, with {@code p} added; charged as the format charges it. */
  Object keep(RunState s, Object deletes, Path p);

  /**
   * {@code root} with every path of {@code deletes}, null for none, deleted, from the end, in place on the levels that
   * carry {@code o}: the update's one result. Every error, tick and charge comes before its first change.
   */
  Object end(RunState s, Owner o, Object root, Object deletes);
}
