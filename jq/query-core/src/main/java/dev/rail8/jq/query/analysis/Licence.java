package dev.rail8.jq.query.analysis;

/**
 * A node's in-place licence: whether a run may write a value in place there, and under which owner. A Reduce is NONE,
 * OWNS or INHERITS; a Foreach NONE or OWNS; an in-place Intrinsic NONE, STRINGS or SOLE; an Update OWN or SOLE; an
 * impure Intrinsic that forwards, and a Foreach's emit node, NONE or RETIRES. Every other node is NONE.
 */
public enum Licence {
  /** No licence. */
  NONE,
  /** A loop whose run owns the values it builds: one owner per run, in a cell of its own. */
  OWNS,
  /** A Reduce that shares the owner of the loop around it, whose chain is its init and its result. */
  INHERITS,
  /** An in-place site that may write a built string carrying its loop's owner, and no container. */
  STRINGS,
  /**
   * An in-place site, or an Update, on its loop's chain alone: a container carrying the loop's owner may be written.
   */
  SOLE,
  /** An Update that writes under an owner of its own. */
  OWN,
  /** A node whose value may leave its loop's chain, so the owner is retired there. */
  RETIRES
}
