package dev.rail8.jq.internal.op;

import dev.rail8.jq.internal.value.BuiltArray;
import dev.rail8.jq.internal.value.DoubleNumber;
import dev.rail8.jq.internal.value.LiteralNumber;
import dev.rail8.jq.internal.value.NumberView;
import dev.rail8.jq.internal.value.Order;
import dev.rail8.jq.query.run.Charges;
import dev.rail8.jq.query.run.Path;
import dev.rail8.jq.query.run.RunState;
import dev.rail8.jq.value.JqNumber;
import dev.rail8.jq.value.JqString;
import dev.rail8.jq.value.JqValue;
import java.util.Arrays;

/**
 * The paths an update deletes at its end, each kept as its keys, charged as the built array of path arrays it stands
 * for: the list as a container when it is made and an element per path, each path as a container and an element per
 * key. While its paths come in the order {@code delpaths} sorts them to, it knows so, and it knows the ticks that sort
 * would take ({@link #chargeSortTicks}), so the end skips the sort and charges its ticks all the same.
 *
 * <p>The list is in order while every key is tick-free, every path has at most {@link Paths#MAX_DEPTH} keys, and each
 * path is at or after the one before it in {@link Order#compare}'s order. A tick-free key is a string of at most
 * {@link #TICK_FREE_BYTES} bytes, or a number that is not NaN and is neither a literal nor a document's number whose
 * token is not short: on two such keys {@code Order.compare} charges at most the one started KiB of the shorter string,
 * so the list compares them itself with no tick. The first path that breaks a rule ends the order for good.
 *
 * <p>The list also knows whether every key of every path is plain: a string, or a number that fits a long and lies in
 * [0, {@link Integer#MAX_VALUE}]. Then distinct keys at one level reach distinct slots, and the owned delete needs no
 * table of the containers it keeps ({@link Paths}).
 */
final class DeleteList {
  /** The longest string key that is tick-free: one started KiB. */
  static final int TICK_FREE_BYTES = 1024;

  /** The keys of each path, in the order they were added. */
  private JqValue[][] keys = {};

  private int n;

  private boolean inOrder = true;

  private boolean plain = true;

  /** While in order: at {@code i}, the number of leading keys path {@code i} shares with path {@code i - 1}. */
  private int[] shared = {};

  /**
   * While in order: from {@code start[i]}, for each {@code e} from 0 to the length of path {@code i}, the number of its
   * first {@code e} keys that are non-empty strings, each the one started KiB a compare of it with an equal key ticks.
   */
  private int[] strings = {};

  private int[] start = {};

  private int filled;

  /** The number of keys of every path. */
  private long keyCount;

  /** An empty list, charged as a container. */
  private DeleteList(RunState state) {
    state.chargeBuilt(Charges.CONTAINER);
  }

  /**
   * {@code list} with {@code p} added, a new list when {@code list} is null: {@code p} is charged as a path array, then
   * a new list as a container, then {@code p} as an element of the list, as a built array of path arrays is charged, and
   * {@code p} is compared with the path before it while the list is in order, with no tick.
   */
  static DeleteList add(RunState state, DeleteList list, Path p) {
    state.chargeBuilt(Charges.CONTAINER + Charges.ELEMENT * (long) p.length());
    DeleteList to = list == null ? new DeleteList(state) : list;
    to.add(state, p);
    return to;
  }

  private void add(RunState state, Path p) {
    int length = p.length();
    state.chargeBuilt(Charges.ELEMENT);
    if (n == keys.length) {
      keys = Arrays.copyOf(keys, Built.grown(state, n));
    }
    JqValue[] path = new JqValue[length];
    for (Path at = p; at.length() > 0; at = at.parent()) {
      JqValue key = (JqValue) at.key();
      path[at.length() - 1] = key;
      plain = plain && plain(key);
    }
    keys[n] = path;
    keyCount += length;
    if (inOrder) {
      order(path);
    }
    n++;
  }

  /** Records {@code path}, the n-th, while the list is in order, or ends the order when it breaks a rule. */
  private void order(JqValue[] path) {
    if (path.length > Paths.MAX_DEPTH || (long) filled + path.length + 1 > Built.MAX_LENGTH) {
      inOrder = false;
      return;
    }
    for (JqValue key : path) {
      if (!tickFree(key)) {
        inOrder = false;
        return;
      }
    }
    int common = 0;
    if (n > 0) {
      JqValue[] last = keys[n - 1];
      int k = Math.min(last.length, path.length);
      int r = 0;
      while (common < k) {
        r = compareTickFree(last[common], path[common]);
        if (r != 0) {
          break;
        }
        common++;
      }
      if (r == 0) {
        r = Integer.compare(last.length, path.length);
      }
      if (r > 0) {
        inOrder = false;
        return;
      }
    }
    if (n == shared.length) {
      int grown = (int) Math.min(Built.MAX_LENGTH, Math.max(Built.Elements.FIRST, 2L * n));
      shared = Arrays.copyOf(shared, grown);
      start = Arrays.copyOf(start, grown);
    }
    shared[n] = common;
    start[n] = filled;
    if (filled + path.length + 1 > strings.length) {
      strings = Arrays.copyOf(strings, (int) Math.min(Built.MAX_LENGTH, Math.max(2L * strings.length, filled + path.length + 1L)));
    }
    int count = 0;
    strings[filled++] = 0;
    for (JqValue key : path) {
      if (key instanceof JqString s && s.utf8().byteSize() > 0) {
        count++;
      }
      strings[filled++] = count;
    }
  }

  /** Whether the paths came in the order {@code delpaths} sorts them to, with every key tick-free. */
  boolean inOrder() {
    return inOrder;
  }

  /** Whether every key of every path is plain: a string, or a whole number in [0, {@link Integer#MAX_VALUE}]. */
  boolean plain() {
    return plain;
  }

  /** The number of paths. */
  int size() {
    return n;
  }

  /** The keys of each path, in the order they were added; the first {@link #size} rows hold them. */
  JqValue[][] keys() {
    return keys;
  }

  /** The number of keys of every path. */
  long keyCount() {
    return keyCount;
  }

  /** The array of the path arrays, for the sort that {@code delpaths} of an array makes; built with no charge. */
  BuiltArray array() {
    Object[] paths = new Object[n];
    for (int i = 0; i < n; i++) {
      paths[i] = new BuiltArray(keys[i], keys[i].length);
    }
    return new BuiltArray(paths, n);
  }

  /**
   * Charges the ticks this engine's merge sort ({@code MergeSort}) takes to sort the list by {@link Order#compare},
   * which leaves a list in order as it is: each merge of the sorted runs {@code [lo, mid)} and {@code [mid, hi)}
   * compares each path of the left run with the first of the right, and no others. A compare ticks once per pair of
   * keys it reads, which is one more than the keys the two paths share up to the shorter's length, once per key they
   * share that is a non-empty string, and the started KiB of the shorter of the first two keys that differ when both
   * are strings. The ticks of each merge width are charged together, before the next width.
   */
  void chargeSortTicks(RunState state) {
    for (long width = 1; width < n; width *= 2) {
      long total = 0;
      for (long lo = 0; lo < n; lo += 2 * width) {
        int mid = (int) Math.min(lo + width, n);
        int hi = (int) Math.min(lo + 2 * width, n);
        if (mid == hi) {
          continue;
        }
        JqValue[] right = keys[mid];
        int common = Integer.MAX_VALUE;
        for (int i = mid - 1; i >= lo; i--) {
          common = Math.min(common, shared[i + 1]);
          total += compareTicks(keys[i], right, common, mid);
        }
      }
      tick(state, total);
    }
  }

  /** The ticks of {@code Order.compare(left, right)}, two paths that share {@code common} leading keys. */
  private long compareTicks(JqValue[] left, JqValue[] right, int common, int mid) {
    int k = Math.min(left.length, right.length);
    long ticks = Math.min(common + 1L, k) + strings[start[mid] + Math.min(common, k)];
    if (common < k && left[common] instanceof JqString a && right[common] instanceof JqString b) {
      ticks += Built.kibibytes(Math.min(a.utf8().byteSize(), b.utf8().byteSize()));
    }
    return ticks;
  }

  /** Charges {@code total} ticks in chunks of at most {@link Integer#MAX_VALUE}, so the budget sees each. */
  static void tick(RunState state, long total) {
    for (long left = total; left > 0; left -= Integer.MAX_VALUE) {
      state.tick((int) Math.min(left, Integer.MAX_VALUE));
    }
  }

  /**
   * Whether {@code key} is a string or a whole number in [0, {@link Integer#MAX_VALUE}], each a slot of its own. A
   * literal is judged by its double, which it keeps, where its long is parsed from its token at each call: the double
   * of an integer that a long holds lies in that range exactly when the integer does.
   */
  static boolean plain(JqValue key) {
    return switch (key) {
      case JqString _ -> true;
      case LiteralNumber l -> l.fitsLong() && l.doubleValue() >= 0 && l.doubleValue() <= Integer.MAX_VALUE;
      case JqNumber number -> number.fitsLong() && number.longValue() >= 0 && number.longValue() <= Integer.MAX_VALUE;
      default -> false;
    };
  }

  /**
   * Whether {@link Order#compare} charges at most one tick on {@code key} and another tick-free key: a string of at most
   * {@link #TICK_FREE_BYTES} bytes, or a number that is not NaN and whose token, if it has one, is short.
   */
  static boolean tickFree(JqValue key) {
    return switch (key) {
      case JqString s -> s.utf8().byteSize() <= TICK_FREE_BYTES;
      case DoubleNumber d -> !Double.isNaN(d.doubleValue());
      case LiteralNumber l -> l.isShort();
      case NumberView v -> v.isShort();
      default -> false;
    };
  }

  /**
   * {@link Order#compare} of two tick-free keys, with no tick: numbers before strings, numbers by their doubles, which
   * order a short token as its decimal and make -0 equal to 0, and strings by their bytes, unsigned.
   */
  static int compareTickFree(JqValue a, JqValue b) {
    if (a instanceof JqNumber x) {
      if (!(b instanceof JqNumber y)) {
        return -1;
      }
      double p = x.doubleValue();
      double q = y.doubleValue();
      return p < q ? -1 : p == q ? 0 : 1;
    }
    if (b instanceof JqNumber) {
      return 1;
    }
    return Order.bytes(((JqString) a).utf8(), ((JqString) b).utf8());
  }
}
