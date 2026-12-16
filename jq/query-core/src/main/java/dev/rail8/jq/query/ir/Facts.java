package dev.rail8.jq.query.ir;

/**
 * What the passes may assume of an operation beyond its call form:
 *
 * <ul>
 *   <li>{@code path}: its path rule;
 *   <li>{@code pure}: whether its results and errors depend on its input and arguments alone, with nothing read from
 *       or given to the host; the run's limits, which any operation may run out of, do not count;
 *   <li>{@code reads}: whether it reads the input stream;
 *   <li>{@code keepsArgs}: whether a result may share a container or string with an argument or with the input, at
 *       any depth;
 *   <li>{@code forwards}: whether its one result is its input itself, the same object;
 *   <li>{@code payload}: whether an error it raises may hold its input or an argument, at any depth.
 * </ul>
 *
 * The safe value of {@code pure} and of {@code forwards} is false, and that of {@code reads}, of {@code keepsArgs} and
 * of {@code payload} true: a true {@code pure} is a promise that the operation reads nothing of the host and gives it
 * nothing, a true {@code forwards} one that whenever it gives a result, it gives exactly one, its input; a false {@code
 * reads} one that it never reads the input stream, a false {@code keepsArgs} one that every result is built afresh or
 * holds no container and no string, and a false {@code payload} one that every error it raises holds a value built
 * afresh.
 */
public record Facts(PathRule path, boolean pure, boolean reads, boolean keepsArgs, boolean forwards, boolean payload) {
  /** The facts of an operation that declares none: its results are untracked and may keep its arguments. */
  public static final Facts UNTRACKED = new Facts(PathRule.NONE, false, false, true, false, true);
}
