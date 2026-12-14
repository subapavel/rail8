package dev.rail8.jq.query.ir;

/**
 * What the passes may assume of an operation beyond its call form: its path rule, whether it reads the input stream
 * ({@code reads}), and whether a result may share a container or string with an argument or with the input, at any
 * depth ({@code keepsArgs}). True is the safe value of {@code reads} and of {@code keepsArgs}: a false {@code reads} is
 * a promise that the operation never reads the input stream, and a false {@code keepsArgs} one that every result is
 * built afresh or holds no container and no string.
 */
public record Facts(PathRule path, boolean reads, boolean keepsArgs) {
  /** The facts of an operation that declares none: its results are untracked and may keep its arguments. */
  public static final Facts UNTRACKED = new Facts(PathRule.NONE, false, true);
}
