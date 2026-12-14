package dev.rail8.jq.query.compile;

/**
 * How a tree is compiled: engine-internal, for the compile-mode oracle. The optimised compile specialises functions and
 * uses the facts the analyses prove; the conservative one makes no copy and keeps every fact at its safe value; the
 * copy-only one is the conservative compile with no owner, so no update writes anything in place. All three must give
 * the same results.
 */
public enum CompileMode {
  /** The optimised compile, the default: with specialised copies and the facts the analyses prove. */
  OPTIMISED,
  /** The conservative compile: with no specialised copy and every analysis fact at its safe value. */
  CONSERVATIVE,
  /**
   * The conservative compile with no owner: an update keeps no owner cell and writes with {@link
   * dev.rail8.jq.query.run.Owner#NONE}, so every level it writes is copied. It shares no in-place code with the other
   * two, so a disagreement with them is never a fault of what decides to write in place.
   */
  COPY_ONLY
}
