package dev.rail8.jq.query.analysis;

/**
 * The path shape of an Update's left side or a PathOf's body: how its paths may be found. FIXED and WALK are chains of
 * steps of fewer than {@link ShapeAnalysis#MAX_STEPS}; a backend may always run either as TRACKED.
 */
public enum Shape {
  /** A chain of steps by constant keys and indexes: one path at most, the same for every input. */
  FIXED,
  /**
   * A chain of field, index and iterate steps, and of dynamic steps whose key has at most one result and reads neither
   * {@code .} nor input: the paths are found by walking the value, one level per step.
   */
  WALK,
  /** Every other left side or body: each path is tracked as it runs. */
  TRACKED
}
