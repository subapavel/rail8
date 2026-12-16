package dev.rail8.jq.internal.op;

import dev.rail8.jq.query.ir.Facts;
import dev.rail8.jq.query.ir.PathRule;

/**
 * The facts jq's operations declare: their path rule, whether they are pure, whether a result may keep an argument or
 * the input, and whether their one result is their input itself. None reads the input stream, and none raises an error
 * that holds its input or an argument but {@code error}, which declares its own facts.
 */
public final class Declared {
  /** Untracked results of a pure operation, each built afresh or holding no container and no string. */
  public static final Facts FRESH = new Facts(PathRule.NONE, true, false, false, false, false);

  /** Untracked results of a pure operation that may share a container or string with an argument or with the input. */
  public static final Facts KEEPS = new Facts(PathRule.NONE, true, false, true, false, false);

  /** Untracked results built afresh by an operation that reads the host, its clock or its zone, so is not pure. */
  public static final Facts HOST = new Facts(PathRule.NONE, false, false, false, false, false);

  /** The untracked one result of a pure operation that is its input itself. */
  public static final Facts FORWARDS = new Facts(PathRule.NONE, true, false, true, true, false);

  private Declared() {}

  /** The facts of a navigation step by {@code rule}: its result is a part of its input, so it keeps the input. */
  public static Facts step(PathRule rule) {
    return new Facts(rule, true, false, true, false, false);
  }
}
