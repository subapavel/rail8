package dev.rail8.jq.query.run;

/**
 * A container that an update may have written in place: one of the format's built arrays and objects, never a string.
 * The query core asks it whether a value leaving an update's reach still shares storage with what the update's owner
 * may write; when it does, the update takes a fresh owner, so nothing made so far is written again.
 */
public interface Owned {
  /**
   * Whether this container was stamped with {@code o}, or is an array sliced from an array that carried {@code o}: a
   * slice is a shallow copy, so it shares that array's elements. Asked only to decide whether to take a fresh owner;
   * a write never asks it.
   */
  boolean carries(Owner o);
}
