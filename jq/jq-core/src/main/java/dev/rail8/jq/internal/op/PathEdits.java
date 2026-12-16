package dev.rail8.jq.internal.op;

import dev.rail8.jq.internal.json.ErrorDump;
import dev.rail8.jq.internal.value.BuiltArray;
import dev.rail8.jq.internal.value.BuiltString;
import dev.rail8.jq.query.run.Charges;
import dev.rail8.jq.query.run.Edit;
import dev.rail8.jq.query.run.FilterException;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.query.run.Path;
import dev.rail8.jq.query.run.PathFormat;
import dev.rail8.jq.query.run.RunState;
import dev.rail8.jq.value.JqValue;

/**
 * jq 1.8.2's paths: a path is the array of its keys, as {@code path(f)} emits it, and an update edits its input as
 * builtin.jq's {@code _modify} and {@code _assign} do, through {@link Paths}' {@code getpath}, {@code setpath} and
 * {@code delpaths}, with their errors, ticks and charges. A path of more than 10 000 keys raises jq's "Path too deep":
 * a modify's get and an assign's set at more than 10 000 keys, and a modify's set at 10 000 too, since builtin.jq sets
 * {@code [0] + $p} in its reduce state; a path of 10 000 keys so raises only after its right side gave a result. One
 * instance serves every program.
 *
 * <p>A set and an end carry the update's owner: a level of the root stamped with it, under levels all kept in place,
 * is written in place, and every other level the write reaches is copied once and stamped ({@link Paths}). Under
 * {@link Owner#NONE}, the copy-only compile's, a set is the native {@code setpath}, which copies every level it writes
 * and stamps nothing, and an end deletes as the native {@code delpaths} does.
 *
 * <p>The level calls of a walking update write as {@code jv_set} writes, one level each ({@link Paths#enter}, {@link
 * Paths#put}); its deletes are kept and made as a modify's are.
 */
public final class PathEdits implements PathFormat {
  /** The one instance. */
  public static final PathEdits FORMAT = new PathEdits();

  private PathEdits() {}

  /** The array of {@code p}'s keys, charged as a built array of that many elements. */
  @Override
  public Object value(RunState state, Path p) {
    state.chargeBuilt(Charges.CONTAINER + Charges.ELEMENT * p.length());
    return keys(p);
  }

  /** jq's "Invalid path expression with result", the result shown as {@link ErrorDump} shows it. */
  @Override
  public FilterException invalid(RunState state, Object result) {
    return new FilterException(BuiltString.of("Invalid path expression with result " + ErrorDump.of(state, (JqValue) result)));
  }

  @Override
  public Edit modify(RunState state, Object root) {
    return new Modify((JqValue) root);
  }

  @Override
  public Edit assign(RunState state, Object root) {
    return new Assign((JqValue) root);
  }

  /** {@link Paths#enter}. */
  @Override
  public Object enter(RunState state, Owner o, Object level, boolean inPlaceAbove) {
    return Paths.enter(state, o, (JqValue) level, inPlaceAbove);
  }

  /** {@link Paths#put}. */
  @Override
  public Object put(RunState state, Owner o, Object entered, Object key, Object v) {
    return Paths.put(state, o, (JqValue) entered, (JqValue) key, (JqValue) v);
  }

  /** The delete list, a built array of path arrays charged as it grows, with {@code p}'s array added. */
  @Override
  public Object keep(RunState state, Object deletes, Path p) {
    Object path = value(state, p);
    Built.Elements list = deletes == null ? new Built.Elements(state) : (Built.Elements) deletes;
    list.add(path);
    return list;
  }

  /** {@code delpaths} of the delete list on {@code root}, under {@code o}; {@code root} itself when there is none. */
  @Override
  public Object end(RunState state, Owner o, Object root, Object deletes) {
    return deletes == null ? root : Paths.delpaths(state, o, (JqValue) root, ((Built.Elements) deletes).array());
  }

  /** The keys of {@code p} in order, as an array; making it charges nothing. */
  private static BuiltArray keys(Path p) {
    Object[] keys = new Object[p.length()];
    for (Path at = p; at.length() > 0; at = at.parent()) {
      keys[at.length() - 1] = at.key();
    }
    return new BuiltArray(keys, keys.length);
  }

  /**
   * {@code root} with {@code v} at {@code p}, of at most {@link Paths#MAX_DEPTH} keys: the native {@code setpath} under
   * {@link Owner#NONE}, an owned one under any other owner.
   */
  private static JqValue set(RunState state, Owner o, JqValue root, Path p, JqValue v) {
    if (o == Owner.NONE) {
      return Paths.setpath(state, root, keys(p), v);
    }
    JqValue[] keys = new JqValue[p.length()];
    for (Path at = p; at.length() > 0; at = at.parent()) {
      keys[at.length() - 1] = (JqValue) at.key();
    }
    return Paths.setpath(state, o, root, keys, v);
  }

  /**
   * builtin.jq's {@code _modify}: each path read with {@code getpath} on the current root and set with {@code setpath},
   * or added to the delete list, which is a built array of path arrays charged as it grows; {@code end} is
   * {@code delpaths} of that list on the root.
   */
  private static final class Modify implements Edit {
    private JqValue root;

    /** The paths to delete, as arrays; null until the first. */
    private Built.Elements deletes;

    Modify(JqValue root) {
      this.root = root;
    }

    @Override
    public Object get(RunState state, Path p) {
      return Paths.getpath(state, root, keys(p));
    }

    @Override
    public void set(RunState state, Owner o, Path p, Object v) {
      if (p.length() >= Paths.MAX_DEPTH) {
        throw Paths.tooDeep();
      }
      root = PathEdits.set(state, o, root, p, (JqValue) v);
    }

    @Override
    public void delete(RunState state, Path p) {
      Object path = FORMAT.value(state, p);
      if (deletes == null) {
        deletes = new Built.Elements(state);
      }
      deletes.add(path);
    }

    @Override
    public Object end(RunState state, Owner o) {
      return deletes == null ? root : Paths.delpaths(state, o, root, deletes.array());
    }
  }

  /** builtin.jq's {@code _assign}: each path set with {@code setpath} on the current root; nothing is deleted. */
  private static final class Assign implements Edit {
    private JqValue root;

    Assign(JqValue root) {
      this.root = root;
    }

    /** Never called: an assign reads no old value. */
    @Override
    public Object get(RunState state, Path p) {
      throw new IllegalStateException("an assign reads no value at its paths");
    }

    @Override
    public void set(RunState state, Owner o, Path p, Object v) {
      if (p.length() > Paths.MAX_DEPTH) {
        throw Paths.tooDeep();
      }
      root = PathEdits.set(state, o, root, p, (JqValue) v);
    }

    /** Never called: an assign deletes nothing. */
    @Override
    public void delete(RunState state, Path p) {
      throw new IllegalStateException("an assign deletes no path");
    }

    @Override
    public Object end(RunState state, Owner o) {
      return root;
    }
  }
}
