/*
 * Translated from jq 1.8.2 (https://github.com/jqlang/jq): jv_set, jv_dels, jv_setpath, jv_getpath, delpaths_sorted
 * and jv_delpaths in src/jv_aux.c, and jv_array_set in src/jv.c.
 *
 * jq is copyright (C) 2012 Stephen Dolan
 *
 * Permission is hereby granted, free of charge, to any person obtaining
 * a copy of this software and associated documentation files (the
 * "Software"), to deal in the Software without restriction, including
 * without limitation the rights to use, copy, modify, merge, publish,
 * distribute, sublicense, and/or sell copies of the Software, and to
 * permit persons to whom the Software is furnished to do so, subject to
 * the following conditions:
 *
 * The above copyright notice and this permission notice shall be
 * included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
 * EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
 * MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE
 * LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION
 * OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION
 * WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package dev.rail8.jq.internal.op;

import dev.rail8.jq.internal.value.BuiltArray;
import dev.rail8.jq.internal.value.BuiltObject;
import dev.rail8.jq.internal.value.BuiltString;
import dev.rail8.jq.internal.value.Equality;
import dev.rail8.jq.internal.value.KeyProof;
import dev.rail8.jq.internal.value.Keyed;
import dev.rail8.jq.internal.value.Members;
import dev.rail8.jq.internal.value.MergeSort;
import dev.rail8.jq.internal.value.Numbers;
import dev.rail8.jq.internal.value.Order;
import dev.rail8.jq.query.ir.Operation;
import dev.rail8.jq.query.ir.PathRule;
import dev.rail8.jq.query.run.Charges;
import dev.rail8.jq.query.run.FilterException;
import dev.rail8.jq.query.run.Fn1;
import dev.rail8.jq.query.run.Fn2;
import dev.rail8.jq.query.run.InPlace;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.query.run.Path;
import dev.rail8.jq.query.run.PathStep;
import dev.rail8.jq.query.run.RunState;
import dev.rail8.jq.value.JqArray;
import dev.rail8.jq.value.JqNull;
import dev.rail8.jq.value.JqNumber;
import dev.rail8.jq.value.JqObject;
import dev.rail8.jq.value.JqString;
import dev.rail8.jq.value.JqValue;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * jq 1.8.2's path natives in value mode: {@code getpath/1}, {@code setpath/2} and {@code delpaths/1}, its {@code
 * jv_getpath}, {@code jv_setpath} and {@code jv_delpaths}. A path is an array of keys: each key is read as {@code .[k]}
 * reads it ({@link Index}) and written as jq's {@code jv_set} writes it, and a path of more than {@link #MAX_DEPTH} keys
 * is jq's "Path too deep". Each native walks its paths in a loop, never by recursion, so a deep path takes no Java
 * stack.
 *
 * <p>Ticks: getpath and setpath tick once per key of the path, and setpath also once per slot of each container it
 * builds. delpaths ticks once per path, the ticks of each compare of its path sort, once per key of each path, once
 * per slot of each container it copies to write into, and once per element or entry of each container it deletes
 * from, kept or dropped. Every container built is charged before it is allocated: a container plus an element per
 * slot of an array or an entry per key of an object.
 *
 * <p>An update's writes carry its {@link Owner}: {@link #setpath(RunState, Owner, JqValue, JqValue[], JqValue)} and
 * {@link #delpaths(RunState, Owner, JqValue, JqValue)} write in place each level of the path, from the root down, that
 * was stamped with that owner while every level above it was kept in place too, and copy every other level once,
 * stamping the copy. A level written through a slice key is always copied. The natives carry no owner: they copy every
 * level they write, and stamp nothing.
 */
public final class Paths {
  /** The most keys a path holds, jq's {@code MAX_PATH_DEPTH}. */
  static final int MAX_DEPTH = 10_000;

  /** {@code getpath/1}. */
  public static final Operation GETPATH = new Operation("getpath", new GetPath(), Declared.step(PathRule.KEY_LIST));

  /** {@code setpath/2}: its target is its input. */
  public static final Operation SETPATH = new Operation("setpath", new SetPath(), Declared.KEEPS);

  /** {@code delpaths/1}: its target is its input. */
  public static final Operation DELPATHS = new Operation("delpaths", new DelPaths(), Declared.KEEPS);

  /** {@code setpath/2}'s form; its in-place form writes nothing in place and gives the value form's result. */
  private static final class SetPath implements Fn2, InPlace {
    @Override
    public Object apply(RunState state, Object in, Object path, Object value) {
      return setpath(state, (JqValue) in, (JqValue) path, (JqValue) value);
    }

    @Override
    public Object inPlace(RunState state, Owner o, int how, Object in, Object path, Object value) {
      return apply(state, in, path, value);
    }
  }

  /** {@code delpaths/1}'s form; its in-place form writes nothing in place and gives the value form's result. */
  private static final class DelPaths implements Fn1, InPlace {
    @Override
    public Object apply(RunState state, Object in, Object paths) {
      return delpaths(state, (JqValue) in, (JqValue) paths);
    }

    @Override
    public Object inPlace(RunState state, Owner o, int how, Object in, Object paths, Object unused) {
      return apply(state, in, paths);
    }
  }

  /** The first capacity of an object built entry by entry. */
  private static final int ROOM = 4;

  private Paths() {}

  /**
   * {@code getpath/1}: in a path variant its result's path is its input's with each key of its argument added in turn,
   * as jq's {@code _jq_path_append} concatenates them; on an untracked input its result is untracked, with no error.
   */
  private static final class GetPath implements Fn1, PathStep {
    @Override
    public Object apply(RunState state, Object in, Object path) {
      return getpath(state, (JqValue) in, (JqValue) path);
    }

    /** Never asked: the result of getpath on an untracked input is untracked, with no error. */
    @Override
    public FilterException untracked(RunState state, Object in, Object key, Object end) {
      throw new IllegalStateException("getpath raises no error on an input that is not found in a path variant's input");
    }

    /** {@code at} with each key of {@code keys}, the array {@link #apply} read along, added in order. */
    @Override
    public Path extend(RunState state, Path at, Object in, Object keys, Object end) {
      Members list = (Members) keys;
      Path p = at;
      for (int c = list.first(); c != -1; c = list.next(state, c)) {
        p = p.child(list.member(state, c));
      }
      return p;
    }
  }

  /** jq's {@code jv_getpath}: {@code root} read at each key of {@code path} in turn; the first error ends the walk. */
  static JqValue getpath(RunState state, JqValue root, JqValue path) {
    depth(state, path);
    Members keys = (Members) path;
    JqValue at = root;
    for (int c = keys.first(); c != -1; c = keys.next(state, c)) {
      state.tick();
      at = Index.get(state, at, keys.member(state, c));
    }
    return at;
  }

  /**
   * jq's {@code jv_setpath}: {@code root} with {@code value} at {@code path}, each level on the way written as {@code
   * jv_set} writes it. On the way down each key is read, and a key that is no slice is also checked as {@code jv_set}
   * would write it, so a level's error comes before a deeper one; on the way up a slice's own error comes after the
   * deeper ones, as in jq's recursion.
   */
  static JqValue setpath(RunState state, JqValue root, JqValue path, JqValue value) {
    int n = depth(state, path);
    if (n == 0) {
      return value;
    }
    JqValue[] containers = new JqValue[n];
    JqValue[] keys = new JqValue[n];
    Members list = (Members) path;
    JqValue at = root;
    int i = 0;
    for (int c = list.first(); c != -1; c = list.next(state, c), i++) {
      state.tick();
      JqValue key = list.member(state, c);
      containers[i] = at;
      keys[i] = key;
      JqValue below = Index.get(state, at, key);
      if (!(key instanceof JqObject)) {
        settable(state, at, key);
      }
      at = below;
    }
    JqValue result = value;
    for (i = n - 1; i >= 0; i--) {
      result = set(state, null, containers[i], keys[i], result);
    }
    return result;
  }

  /**
   * {@link #setpath(RunState, JqValue, JqValue, JqValue)} at the path of {@code keys}, at most {@link #MAX_DEPTH} of
   * them, by a write that carries {@code o}: the levels from the root down that were stamped with {@code o}, up to the
   * first that was not or that a slice key writes, are kept in place, and every level below them is copied once and
   * stamped with {@code o}. The deepest kept level takes the new value, or the copy of the level below it, after every
   * error, tick and charge of the call; the result is then {@code root} itself.
   */
  static JqValue setpath(RunState state, Owner o, JqValue root, JqValue[] keys, JqValue value) {
    int n = keys.length;
    if (n == 0) {
      return value;
    }
    JqValue[] containers = new JqValue[n];
    JqValue at = root;
    for (int i = 0; i < n; i++) {
      state.tick();
      JqValue key = keys[i];
      containers[i] = at;
      JqValue below = Index.get(state, at, key);
      if (!(key instanceof JqObject)) {
        settable(state, at, key);
      }
      at = below;
    }
    int kept = 0;
    while (kept < n && !(keys[kept] instanceof JqObject) && stamped(containers[kept], o)) {
      kept++;
    }
    JqValue result = value;
    for (int i = n - 1; i >= kept; i--) {
      result = set(state, o, containers[i], keys[i], result);
    }
    if (kept == 0) {
      return result;
    }
    JqValue t = containers[kept - 1];
    JqValue k = keys[kept - 1];
    if (t instanceof BuiltObject object) {
      object.put(state, (JqString) k, result);
    } else {
      BuiltArray array = (BuiltArray) t;
      array.put(state, index(state, array.length(), (JqNumber) k), result);
    }
    return root;
  }

  /**
   * {@code level} entered for writes that carry {@code o}: itself when {@code inPlaceAbove} holds and it was stamped with
   * {@code o}; any other array or object copied, one tick and one charge per slot, and stamped with {@code o}; and any
   * other value as it is.
   */
  static JqValue enter(RunState state, Owner o, JqValue level, boolean inPlaceAbove) {
    if (inPlaceAbove && stamped(level, o)) {
      return level;
    }
    return switch (level) {
      case JqArray array -> {
        int length = Slice.length(state, array);
        Object[] out = Built.elements(state, length);
        state.tick(length);
        copy(state, (Members) array, out);
        yield new BuiltArray(out, length, o);
      }
      case JqObject object -> {
        Members entries = KeyProof.members(state, object);
        Keyed keys = (Keyed) entries;
        Entries out = new Entries(state);
        for (int c = entries.first(); c != -1; c = entries.next(state, c)) {
          state.tick();
          out.add(keys.key(c), entries.member(state, c));
        }
        yield out.object(o);
      }
      default -> level;
    };
  }

  /**
   * Writes {@code v} at {@code k} into {@code t}, a level {@link #enter} gave or this method made, and gives the level
   * that holds it: an object's key, or an array's element after {@code jv_set}'s index errors, in place; any other
   * write, of a slice, into null or an error, as {@code jv_set} makes it, stamped with {@code o}.
   */
  static JqValue put(RunState state, Owner o, JqValue t, JqValue k, JqValue v) {
    if (k instanceof JqString name && t instanceof BuiltObject object) {
      object.put(state, name, v);
      return object;
    }
    if (k instanceof JqNumber number && t instanceof BuiltArray array) {
      array.put(state, index(state, array.length(), number), v);
      return array;
    }
    return set(state, o, t, k, v);
  }

  /** Whether {@code t} is a container stamped with {@code o}, which a write that carries {@code o} keeps in place. */
  private static boolean stamped(JqValue t, Owner o) {
    return switch (t) {
      case BuiltArray array -> array.stampedBy(o);
      case BuiltObject object -> object.stampedBy(o);
      default -> false;
    };
  }

  /**
   * jq's {@code jv_delpaths}: {@code root} without the values at {@code paths}. The paths are sorted first, then each is
   * checked in sorted order; no path leaves {@code root} as it is, and an empty one deletes it all, giving null.
   * Otherwise {@code delpaths_sorted} works level by level: the paths of one key at a level form a group; a group whose
   * first path ends there deletes the key, and any other writes the key's value with its paths deleted, unless that
   * value is null. Each level's deletes run last, together, after its writes.
   */
  static JqValue delpaths(RunState state, JqValue root, JqValue paths) {
    return delpaths(state, Owner.NONE, root, paths);
  }

  /**
   * {@link #delpaths(RunState, JqValue, JqValue)} by a write that carries {@code o}: a level stamped with {@code o},
   * under levels all kept in place, has its keys deleted in place; every other level is copied as the native copies it.
   * Every error, tick and charge of the call comes before its first change: the deletes in place are kept until the
   * whole walk has passed, and then made, each container's length or size written last. {@link Owner#NONE} keeps no
   * level in place.
   */
  static JqValue delpaths(RunState state, Owner o, JqValue root, JqValue paths) {
    if (!(paths instanceof JqArray list)) {
      throw error("Paths must be specified as an array");
    }
    Members members = (Members) list;
    JqValue[] sorted = new JqValue[Slice.length(state, list)];
    int n = 0;
    for (int c = members.first(); c != -1; c = members.next(state, c)) {
      state.tick();
      sorted[n++] = members.member(state, c);
    }
    sorted = MergeSort.sort(sorted, n, (a, b) -> Order.compare(state, a, b));
    JqValue[][] keys = new JqValue[n][];
    boolean plain = true;
    for (int i = 0; i < n; i++) {
      if (!(sorted[i] instanceof JqArray path)) {
        throw error("Path must be specified as array, not " + NavigationErrors.kind(sorted[i]));
      }
      keys[i] = new JqValue[depth(state, path)];
      Members of = (Members) path;
      int k = 0;
      for (int c = of.first(); c != -1; c = of.next(state, c)) {
        state.tick();
        JqValue key = of.member(state, c);
        plain = plain && DeleteList.plain(key);
        keys[i][k++] = key;
      }
    }
    if (n == 0) {
      return root;
    }
    if (keys[0].length == 0) {
      return JqNull.NULL;
    }
    return deleteSorted(state, o, root, keys, n, plain);
  }

  /**
   * {@link #delpaths(RunState, Owner, JqValue, JqValue)} of an update's delete list, with the ticks in the native's kinds
   * and amounts: one per path, the sort's, one per key; then the walk, as the native's. In order, the sort is skipped,
   * with its ticks charged all the same. Out of order, the list's own key arrays are sorted in place, compared as the
   * native compares the path arrays it is given.
   */
  static JqValue delpaths(RunState state, Owner o, JqValue root, DeleteList deletes) {
    int n = deletes.size();
    JqValue[][] keys = deletes.keys();
    DeleteList.tick(state, n);
    if (deletes.inOrder()) {
      deletes.chargeSortTicks(state);
      DeleteList.tick(state, deletes.keyCount());
    } else {
      keys = MergeSort.sort(keys, n, (a, b) -> Order.compareElements(state, a, b));
      for (int i = 0; i < n; i++) {
        if (keys[i].length > MAX_DEPTH) {
          throw tooDeep();
        }
        DeleteList.tick(state, keys[i].length);
      }
    }
    if (n == 0) {
      return root;
    }
    if (keys[0].length == 0) {
      return JqNull.NULL;
    }
    return deleteSorted(state, o, root, keys, n, deletes.plain());
  }

  /**
   * jq's {@code delpaths_sorted} of the sorted, nonempty {@code paths} on {@code root}, its recursion an explicit stack
   * of levels: a level's group whose value is to be written opens the level below, and a finished level writes its
   * value into the one above. The deletes kept for levels in place are made once the root's level has finished. When
   * every key is {@code plain} ({@link DeleteList#plain(JqValue)}), no level opens a container whose deletes are kept,
   * so the deletes are kept without a table to find them by.
   */
  private static JqValue deleteSorted(RunState state, Owner o, JqValue root, JqValue[][] paths, int n, boolean plain) {
    Kept kept = new Kept(plain);
    Level level = new Level(null, o, root, 0, n);
    for (;;) {
      if (level.next < level.to) {
        int depth = level.depth;
        int i = level.next;
        JqValue key = paths[i][depth];
        int j = i + 1;
        while (j < level.to && Equality.equal(state, key, paths[j][depth])) {
          j++;
        }
        level.next = j;
        if (paths[i].length == depth + 1) {
          // The whole key goes, so the longer paths of the group are moot.
          level.deletes.add(key);
          continue;
        }
        JqValue below = level.get(state, key);
        if (!(below instanceof JqNull)) {
          level.key = key;
          level = new Level(level, o, kept.read(state, below), i, j);
        }
        continue;
      }
      JqValue done = level.finish(state, kept);
      level = level.outer;
      if (level == null) {
        kept.make();
        return done;
      }
      level.set(state, level.key, done);
    }
  }

  /** The number of keys of {@code path}: jq's errors unless it is an array of at most {@link #MAX_DEPTH} keys. */
  private static int depth(RunState state, JqValue path) {
    if (!(path instanceof JqArray array)) {
      throw error("Path must be specified as an array");
    }
    int n = Slice.length(state, array);
    if (n > MAX_DEPTH) {
      throw tooDeep();
    }
    return n;
  }

  /** jq's error for a path of more keys than a native takes. */
  static FilterException tooDeep() {
    return error("Path too deep");
  }

  /** jq's {@code jv_set(t, k, null)} where {@code k} is no slice, for its error only: it builds nothing. */
  private static void settable(RunState state, JqValue t, JqValue k) {
    boolean nul = t instanceof JqNull;
    if (k instanceof JqString && (nul || t instanceof JqObject)) {
      return;
    }
    if (k instanceof JqNumber number && (nul || t instanceof JqArray)) {
      index(state, nul ? 0 : Slice.length(state, (JqArray) t), number);
      return;
    }
    throw cannotUpdate(t, k);
  }

  /**
   * jq's {@code jv_set}: {@code t} with {@code v} at {@code k}. A string key writes an object's key, in its place or
   * last when it is new; a number writes an array's element ({@link #index}), with null up to it; an object key writes
   * an array's slice with the array {@code v}. Null is an empty object or array to all three. The container it builds
   * is stamped with {@code stamp}, or with nothing for null.
   */
  private static JqValue set(RunState state, Owner stamp, JqValue t, JqValue k, JqValue v) {
    boolean nul = t instanceof JqNull;
    if (k instanceof JqString name && (nul || t instanceof JqObject)) {
      return withKey(state, stamp, nul ? null : (JqObject) t, name, v);
    }
    if (k instanceof JqNumber number && (nul || t instanceof JqArray)) {
      JqArray array = nul ? empty() : (JqArray) t;
      return withElement(state, stamp, array, index(state, Slice.length(state, array), number), v);
    }
    if (k instanceof JqObject bounds && (nul || t instanceof JqArray)) {
      return withSlice(state, stamp, nul ? empty() : (JqArray) t, (Keyed) bounds, v);
    }
    if (k instanceof JqObject && t instanceof JqString) {
      throw error("Cannot update string slices");
    }
    throw cannotUpdate(t, k);
  }

  /**
   * The index {@code jv_set} writes for the number {@code key} in an array of {@code length}: cut toward zero, counted
   * from the end when negative, and jq's errors for NaN, for a place before the start and past {@code INT_MAX >> 2}.
   */
  private static int index(RunState state, int length, JqNumber key) {
    double d = Numbers.doubleValue(state, key);
    if (Double.isNaN(d)) {
      throw error("Cannot set array element at NaN index");
    }
    // The cast saturates, as jq's clamp to the int range before its own cast does.
    long at = (int) d;
    if (at < 0) {
      at += length;
    }
    if (at < 0) {
      throw error("Out of bounds negative array index");
    }
    if (at > Integer.MAX_VALUE >> 2) {
      throw error("Array index too large");
    }
    return (int) at;
  }

  /**
   * {@code object}, or a new object for null, with {@code v} at {@code name}, stamped with {@code stamp}: one tick per
   * entry of the result.
   */
  private static BuiltObject withKey(RunState state, Owner stamp, JqObject object, JqString name, JqValue v) {
    Entries out = new Entries(state);
    boolean found = false;
    if (object != null) {
      Members entries = KeyProof.members(state, object);
      Keyed keys = (Keyed) entries;
      String wanted = name.value();
      for (int c = entries.first(); c != -1; c = entries.next(state, c)) {
        state.tick();
        JqString key = keys.key(c);
        boolean same = !found && key.value().equals(wanted);
        found |= same;
        out.add(key, same ? v : entries.member(state, c));
      }
    }
    if (!found) {
      state.tick();
      out.add(name, v);
    }
    return out.object(stamp);
  }

  /**
   * {@code array} with {@code v} at {@code at}, null between its end and {@code at}, stamped with {@code stamp}: one tick
   * per slot.
   */
  private static BuiltArray withElement(RunState state, Owner stamp, JqArray array, int at, JqValue v) {
    int length = Slice.length(state, array);
    Object[] out = Built.elements(state, Math.max(length, at + 1L));
    state.tick(out.length);
    copy(state, (Members) array, out);
    Arrays.fill(out, length, out.length, JqNull.NULL);
    out[at] = v;
    return new BuiltArray(out, out.length, stamp);
  }

  /**
   * {@code array} with its slice of {@code bounds}, read as {@code .[k]} reads a slice ({@link Slice#bounds}), replaced
   * by the elements of the array {@code v}, stamped with {@code stamp}: one tick per slot of the result.
   */
  private static BuiltArray withSlice(RunState state, Owner stamp, JqArray array, Keyed bounds, JqValue v) {
    JqValue from = bounds.get(state, "start");
    JqValue to = bounds.get(state, "end");
    if (!Slice.isBound(from) || !Slice.isBound(to)) {
      throw NavigationErrors.sliceIndices();
    }
    int length = Slice.length(state, array);
    long range = Slice.bounds(state, length, from, to);
    if (!(v instanceof JqArray inserted)) {
      throw error("A slice of an array can only be assigned another array");
    }
    int start = (int) (range >>> 32);
    int end = (int) range;
    int added = Slice.length(state, inserted);
    Object[] out = Built.elements(state, (long) length - (end - start) + added);
    state.tick(out.length);
    Members elements = (Members) array;
    int i = 0;
    for (int c = elements.first(); c != -1; c = elements.next(state, c), i++) {
      if (i < start) {
        out[i] = elements.member(state, c);
      } else if (i >= end) {
        out[i - end + start + added] = elements.member(state, c);
      }
    }
    Members insert = (Members) inserted;
    int at = start;
    for (int c = insert.first(); c != -1; c = insert.next(state, c)) {
      out[at++] = insert.member(state, c);
    }
    return new BuiltArray(out, out.length, stamp);
  }

  /**
   * jq's {@code jv_dels} on an array: {@code array} without the elements at {@code keys}, sorted. A number deletes its
   * element, NaN none, a negative one counted from the end, each cut toward zero; an object deletes its slice; any
   * other key is jq's error. One tick per element, kept or dropped.
   */
  private static BuiltArray withoutElements(RunState state, JqArray array, List<JqValue> keys) {
    return without(state, array, cover(state, Slice.length(state, array), keys));
  }

  /** {@code array} without the elements {@code cover} deletes, as {@link #cover} reads them: one tick per element. */
  private static BuiltArray without(RunState state, JqArray array, int[] cover) {
    Built.Elements kept = new Built.Elements(state);
    Members elements = (Members) array;
    int i = 0;
    int covered = 0;
    for (int c = elements.first(); c != -1; c = elements.next(state, c), i++) {
      state.tick();
      covered += cover[i];
      if (covered == 0) {
        kept.add(elements.member(state, c));
      }
    }
    return kept.array();
  }

  /**
   * The places of an array of {@code length} elements that {@code keys} delete, as {@code jv_dels} reads them: element
   * {@code i} is deleted when {@code cover[0] + … + cover[i]} is not zero. Each key adds one at the first place it
   * deletes and takes it back after the last; a key that is no number and no object is jq's error.
   */
  private static int[] cover(RunState state, int length, List<JqValue> keys) {
    int[] cover = new int[length + 1];
    for (JqValue key : keys) {
      switch (key) {
        case JqNumber number -> {
          double d = Numbers.doubleValue(state, number);
          long at = d < 0 ? length + (long) (int) d : (int) d;
          if (!Double.isNaN(d) && at >= 0 && at < length) {
            cover[(int) at]++;
            cover[(int) at + 1]--;
          }
        }
        case JqObject object -> {
          Keyed bounds = (Keyed) object;
          JqValue from = bounds.get(state, "start");
          JqValue to = bounds.get(state, "end");
          if (!Slice.isBound(from) || !Slice.isBound(to)) {
            throw NavigationErrors.sliceIndices();
          }
          long range = Slice.bounds(state, length, from, to);
          cover[(int) (range >>> 32)]++;
          cover[(int) range]--;
        }
        default -> throw error("Cannot delete " + NavigationErrors.kind(key) + " element of array");
      }
    }
    return cover;
  }

  /**
   * jq's {@code jv_dels} on an object: {@code object} without the keys {@code keys}, each a string or jq's error. One
   * tick per entry, kept or dropped.
   */
  private static BuiltObject withoutKeys(RunState state, JqObject object, List<JqValue> keys) {
    return without(state, object, names(keys));
  }

  /** {@code object} without the keys {@code names} holds, decoded: one tick per entry. */
  private static BuiltObject without(RunState state, JqObject object, Set<String> names) {
    Members entries = KeyProof.members(state, object);
    Keyed of = (Keyed) entries;
    Entries kept = new Entries(state);
    for (int c = entries.first(); c != -1; c = entries.next(state, c)) {
      state.tick();
      JqString key = of.key(c);
      if (!names.contains(key.value())) {
        kept.add(key, entries.member(state, c));
      }
    }
    return kept.object(null);
  }

  /** The decoded names that {@code keys} delete from an object, each a string or jq's error. */
  private static Set<String> names(List<JqValue> keys) {
    Set<String> names = new HashSet<>();
    for (JqValue key : keys) {
      if (!(key instanceof JqString name)) {
        throw error("Cannot delete " + NavigationErrors.kind(key) + " field of object");
      }
      names.add(name.value());
    }
    return names;
  }

  /** The elements of {@code array} into {@code out} from its start. */
  private static void copy(RunState state, Members array, Object[] out) {
    int i = 0;
    for (int c = array.first(); c != -1; c = array.next(state, c)) {
      out[i++] = array.member(state, c);
    }
  }

  private static BuiltArray empty() {
    return new BuiltArray(new Object[0], 0);
  }

  private static FilterException cannotUpdate(JqValue t, JqValue k) {
    return error("Cannot update field at " + NavigationErrors.kind(k) + " index of " + NavigationErrors.kind(t));
  }

  private static FilterException error(String text) {
    return new FilterException(BuiltString.of(text));
  }

  /**
   * One level of {@code delpaths_sorted}: its container, the paths {@code [next, to)} still to group, the keys it
   * deletes, in sorted order, and the key of the group the level below works on. The first write into an array element
   * or an object key copies the container into a scratch, which later writes change in place, so a level that writes
   * many keys copies its container once; any other write, a slice's or an error, is {@code jv_set}'s. A level kept in
   * place, whose container was stamped with the write's owner under levels all kept in place, writes nothing while the
   * walk goes on: a write of the value its key already holds, the level below that was kept in place itself, changes
   * nothing, any other write turns the level to the copy, and its deletes are kept ({@link Kept}) for the end of the
   * walk.
   */
  private static final class Level {
    final Level outer;

    /** Whether the container is written in place. */
    boolean inPlace;

    /** The place of this level's keys in each path. */
    final int depth;

    final int to;

    int next;

    JqValue container;

    /** The elements of the array container once a write copied them, or null. */
    Object[] elements;

    /** The entries of the object container once a write copied them, or null, with the place of each key. */
    Entries entries;

    Map<String, Integer> places;

    final List<JqValue> deletes = new ArrayList<>();

    JqValue key;

    Level(Level outer, Owner o, JqValue container, int from, int to) {
      this.outer = outer;
      this.depth = outer == null ? 0 : outer.depth + 1;
      this.inPlace = (outer == null || outer.inPlace) && stamped(container, o);
      this.container = container;
      this.next = from;
      this.to = to;
    }

    /** jq's {@code jv_get} of the container as written so far. */
    JqValue get(RunState state, JqValue k) {
      if (entries != null && k instanceof JqString name) {
        Integer at = places.get(name.value());
        return at == null ? JqNull.NULL : (JqValue) entries.values[at];
      }
      return Index.get(state, elements != null ? new BuiltArray(elements, elements.length) : container, k);
    }

    /** jq's {@code jv_set} of {@code v} at {@code k}, a key {@link #get} found a value for. */
    void set(RunState state, JqValue k, JqValue v) {
      if (inPlace) {
        if (k instanceof JqNumber number && container instanceof BuiltArray array
            && array.member(state, index(state, array.length(), number)) == v) {
          return;
        }
        if (k instanceof JqString name && container instanceof BuiltObject object && object.get(state, name.value()) == v) {
          return;
        }
        inPlace = false;
      }
      if (k instanceof JqNumber number && container instanceof JqArray array) {
        if (elements == null) {
          elements = Built.elements(state, Slice.length(state, array));
          state.tick(elements.length);
          copy(state, (Members) array, elements);
        }
        elements[index(state, elements.length, number)] = v;
        return;
      }
      if (k instanceof JqString name && container instanceof JqObject object) {
        if (entries == null) {
          Members members = KeyProof.members(state, object);
          Keyed keys = (Keyed) members;
          entries = new Entries(state);
          places = new HashMap<>();
          for (int c = members.first(); c != -1; c = members.next(state, c)) {
            state.tick();
            JqString each = keys.key(c);
            places.put(each.value(), entries.size);
            entries.add(each, members.member(state, c));
          }
        }
        entries.values[places.get(name.value())] = v;
        return;
      }
      container = Paths.set(state, null, value(), k, v);
      inPlace = false;
      elements = null;
      entries = null;
      places = null;
    }

    /** The container as written so far; the scratch is never written after. */
    JqValue value() {
      if (elements != null) {
        return new BuiltArray(elements, elements.length);
      }
      return entries != null ? entries.object(null) : container;
    }

    /**
     * jq's {@code jv_dels} of this level's deletes from its container; a level kept in place ticks once per element or
     * entry and keeps its deletes in {@code kept} for the end of the walk.
     */
    JqValue finish(RunState state, Kept kept) {
      JqValue t = value();
      if (deletes.isEmpty() || t instanceof JqNull) {
        return t;
      }
      if (inPlace && t instanceof BuiltArray array) {
        int[] cover = cover(state, array.length(), deletes);
        state.tick(array.length());
        kept.add(state, array, cover, cover.length);
        return array;
      }
      if (inPlace && t instanceof BuiltObject object) {
        Set<String> names = names(deletes);
        state.tick(object.size());
        kept.add(state, object, names, names.size());
        return object;
      }
      return switch (t) {
        case JqArray array -> withoutElements(state, array, deletes);
        case JqObject object -> withoutKeys(state, object, deletes);
        default -> throw error("Cannot delete fields from " + NavigationErrors.kind(t));
      };
    }
  }

  /**
   * The deletes an owned {@code delpaths} keeps for the end of its walk, each recorded after every error and tick of its
   * level has passed: the places of an array's elements, as {@link #cover} reads them, or the names of an object's
   * keys. A container that another key reaches again, as -1 and 2 reach the last of 3 elements, is read as a copy with
   * its kept deletes made, as the native makes it, so the rest of the walk sees jq's value and the container itself
   * stays as it was until {@link #make}. The table by container serves those reads; {@link #make} goes through a list
   * of the same deletes in the order the walk kept them: no delete depends on another, and that order, close to the one
   * the containers were built in, makes them faster than the table's order does.
   *
   * <p>When every key of the call is plain, no container is reached again: an update's own owner stamps a container it
   * holds in one slot only, and plain keys of distinct values reach distinct slots. Then there is no table, and a read
   * gives the container as it is; with Java assertions on, the containers kept are still recorded, and a read of one
   * fails. The table and the list are each charged as a container when the first delete is kept, a table or not; each
   * kept delete is charged as an entry, two elements and an element per place or name it holds.
   */
  private static final class Kept {
    /** Whether the reads of a container reached again are checked: with Java assertions on. */
    private static final boolean CHECKED = Kept.class.desiredAssertionStatus();

    /** Whether the call's keys are all plain, so no container is reached again. */
    private final boolean plain;

    /** The deletes by container, an {@code int[]} cover or a {@code Set<String>} of names; null when plain. */
    private IdentityHashMap<JqValue, Object> drops;

    /** With every key plain and assertions on: the containers kept, which no read reaches. */
    private Set<JqValue> held;

    /** Each kept container followed by its deletes, in the order they were kept. */
    private Object[] order;

    private int length;

    Kept(boolean plain) {
      this.plain = plain;
    }

    /** Keeps the deletes {@code drop} of {@code container}, of {@code size} places or names. */
    void add(RunState state, JqValue container, Object drop, int size) {
      if (order == null) {
        state.chargeBuilt(2 * Charges.CONTAINER);
        order = new Object[2 * Built.Elements.FIRST];
        if (!plain) {
          drops = new IdentityHashMap<>();
        } else if (CHECKED) {
          held = Collections.newSetFromMap(new IdentityHashMap<>());
        }
      }
      state.chargeBuilt(Charges.ENTRY + 2 * Charges.ELEMENT + Charges.ELEMENT * (long) size);
      if (length == order.length) {
        order = Arrays.copyOf(order, Built.grown(state, length));
      }
      if (drops != null) {
        drops.put(container, drop);
      } else if (held != null) {
        held.add(container);
      }
      order[length++] = container;
      order[length++] = drop;
    }

    /** {@code v} as the walk sees it: a copy with the deletes made when deletes of it are kept, else {@code v}. */
    @SuppressWarnings("unchecked")
    JqValue read(RunState state, JqValue v) {
      if (plain) {
        if (held != null && held.contains(v)) {
          throw new AssertionError("a delete with plain keys reached a container it kept: " + v.toJson());
        }
        return v;
      }
      Object drop = drops == null ? null : drops.get(v);
      if (drop == null) {
        return v;
      }
      return drop instanceof int[] cover ? without(state, (JqArray) v, cover) : without(state, (JqObject) v, (Set<String>) drop);
    }

    /** Makes every kept delete in place: the walk has passed, so nothing after it raises. */
    @SuppressWarnings("unchecked")
    void make() {
      for (int i = 0; i < length; i += 2) {
        if (order[i + 1] instanceof int[] cover) {
          ((BuiltArray) order[i]).remove(cover);
        } else {
          ((BuiltObject) order[i]).remove((Set<String>) order[i + 1]);
        }
      }
    }
  }

  /** An object's keys and values while it is built, charged as a container and then an entry per key. */
  private static final class Entries {
    private final RunState state;

    JqString[] keys = new JqString[ROOM];

    Object[] values = new Object[ROOM];

    int size;

    Entries(RunState state) {
      this.state = state;
      state.chargeBuilt(Charges.CONTAINER);
    }

    void add(JqString key, Object value) {
      state.chargeBuilt(Charges.ENTRY);
      if (size == keys.length) {
        int grown = Built.grown(state, size);
        keys = Arrays.copyOf(keys, grown);
        values = Arrays.copyOf(values, grown);
      }
      keys[size] = key;
      values[size++] = value;
    }

    /** The object of the entries so far, its keys distinct, stamped with {@code stamp}, or with nothing for null. */
    BuiltObject object(Owner stamp) {
      return new BuiltObject(Arrays.copyOf(keys, size), Arrays.copyOf(values, size), size, stamp);
    }
  }
}
