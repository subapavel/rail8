package dev.rail8.jq.query.run;

/**
 * The owner of an update's writes: an identity and nothing else. A container stamped with an owner at its making may be
 * written in place by a later write that carries the same owner; any other container a write reaches is copied once,
 * and the copy is stamped. Only the query core makes an owner, never pools one and never reuses one, so an owner
 * matches only what was stamped with it.
 */
public final class Owner {
  /**
   * The owner of the copy-only compile: never stamped on a container, so it matches none, and every write it carries
   * copies.
   */
  public static final Owner NONE = new Owner();

  /** A new owner, which no container carries yet. */
  public Owner() {}
}
