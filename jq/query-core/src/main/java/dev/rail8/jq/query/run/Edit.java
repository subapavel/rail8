package dev.rail8.jq.query.run;

/**
 * One update of a value along paths, made by {@link PathFormat}: it holds the current root, which starts as the value
 * it was made for, the paths to delete, their charges, and every limit and message of the update. An edit is used once,
 * by one run of an update: per path in order, a modify calls {@link #get}, then {@link #set} with the replacement or
 * {@link #delete} when there is none, and an assign calls {@link #set} only; then {@link #end} once. A get, set or
 * delete that raises leaves the current root and every value it reaches as they were, so the run may go on with the
 * edit. A run that stops or raises before {@link #end} drops the edit, and nothing is restored.
 *
 * <p>{@link #set} and {@link #end} take the update's current owner, never null. A level of the root that carries it,
 * under levels this write kept in place, is written in place; any other level on the write's way is copied once, and
 * the copy is stamped with the owner. {@link Owner#NONE} matches nothing, so under it every write copies.
 */
public interface Edit {
  /** The value at {@code p} in the current root, which the replacement is made from. */
  Object get(RunState s, Path p);

  /** Makes the current root the old one with {@code v} at {@code p}, writing levels that carry {@code o} in place. */
  void set(RunState s, Owner o, Path p, Object v);

  /** Adds {@code p} to the paths that {@link #end} deletes. */
  void delete(RunState s, Path p);

  /**
   * The current root with every added path deleted, deleting in place from levels that carry {@code o}: the update's
   * one result. Every error, tick and charge comes before its first change, so when it raises it changes nothing, and
   * the edit is dropped.
   */
  Object end(RunState s, Owner o);
}
