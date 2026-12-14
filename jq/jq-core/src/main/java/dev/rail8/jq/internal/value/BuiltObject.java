package dev.rail8.jq.internal.value;

import dev.rail8.jq.internal.json.Printer;
import dev.rail8.jq.query.run.Charges;
import dev.rail8.jq.query.run.Owned;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.query.run.RunState;
import dev.rail8.jq.value.JqObject;
import dev.rail8.jq.value.JqString;
import dev.rail8.jq.value.JqValue;
import java.util.Arrays;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * An object built at run time: its key list, distinct keys in their first place, and the last value of each. The key
 * list is its construction site's shape when every key there is constant, shared by every object the site builds, or
 * its own for a growable object, whose keys a run computes. A key is a document's string or a built one. A lookup
 * compares up to 8 keys in order; past 8, either form looks up through an index the object builds on its first lookup.
 * Public only so the kind can permit it. Equality is the object's, never jq's.
 *
 * <p>An object stamped with an {@link Owner} when it was made has a key list of its own, and may be written in place by
 * a write that carries the same owner, through {@link #put} and {@link #remove}, while the update that made it still
 * holds it alone; every other object is never written once made. A write charges and ticks before it changes anything,
 * and writes the size last.
 */
public final class BuiltObject implements JqObject, Members, Keyed, Owned {
  /** The most keys a lookup compares in order; past it, a lookup probes an index. */
  static final int LINEAR = 8;

  /** The most keys an object holds: {@code jdk.internal.util.ArraysSupport.SOFT_MAX_ARRAY_LENGTH}, below the VMs' limits. */
  private static final int MAX_SIZE = Integer.MAX_VALUE - 8;

  /** The fewest keys a key list grows to. */
  private static final int FIRST = 4;

  /** The keys, distinct, {@code [0, size)} of it. */
  private JqString[] keys;

  /** The value of each key, each a {@link JqValue}, {@code [0, size)} of it. */
  private Object[] values;

  private int size;

  /**
   * The index of the keys, null until the first lookup past {@link #LINEAR} keys builds it. Two threads looking up at
   * once may each build one; either is whole (Index) and equal to the other.
   */
  private Index index;

  /** The owner stamped at the object's making, or null. */
  private final Owner owner;

  /**
   * The object of the distinct {@code keys} and their {@code values}, in order, which it keeps without a copy: the
   * caller never writes either array again, and a shape's keys are never written at all.
   */
  public BuiltObject(JqString[] keys, Object[] values) {
    this(keys, values, keys.length);
  }

  /** The object of the distinct keys {@code [0, size)} of {@code keys} and their values, kept without a copy. */
  BuiltObject(JqString[] keys, Object[] values, int size) {
    this(keys, values, size, null);
  }

  /**
   * The object of the distinct keys {@code [0, size)} of {@code keys} and their values, kept without a copy and stamped
   * with {@code owner}, or with nothing for null: a stamped object's arrays are its own, shared with no other value, so
   * a write that carries {@code owner} may change them.
   */
  public BuiltObject(JqString[] keys, Object[] values, int size, Owner owner) {
    this.keys = keys;
    this.values = values;
    this.size = size;
    this.owner = owner;
  }

  /** Whether the object was stamped with {@code o} at its making: the test of a write in place. */
  public boolean stampedBy(Owner o) {
    return owner == o;
  }

  /** Whether the object was stamped with {@code o}. */
  @Override
  public boolean carries(Owner o) {
    return owner == o;
  }

  /**
   * Writes {@code v} at {@code key} in place, in its place or last when it is new: an object stamped by the write's
   * owner only. It looks {@code key} up as {@link #get(RunState, String)} does, with its ticks and charges. A new key
   * ticks once; when the key list is full it grows to twice its size, charging an entry per slot it adds, and when the
   * index has no room left for half its slots free, a new one is built for the keys and charged as the first lookup
   * charges one, with a tick per slot probed. Every charge and tick comes before the first change.
   */
  public void put(RunState state, JqString key, Object v) {
    String name = key.value();
    int at = (int) lookup(state, name);
    if (at < size) {
      values[at] = v;
      return;
    }
    int n = size + 1;
    state.tick();
    Index built = index;
    boolean rebuild = built != null && 2 * n > built.slots.length;
    if (rebuild) {
      state.chargeBuilt(Charges.CONTAINER + Charges.ENTRY * n);
    }
    int capacity = keys.length;
    if (size == capacity) {
      capacity = (int) Math.min(MAX_SIZE, Math.max(FIRST, 2L * size));
      state.chargeBuilt(Charges.ENTRY * (capacity - keys.length));
    }
    int slot = -1;
    if (built != null) {
      if (rebuild) {
        built = Index.of(keys, size, n);
        state.tick(built.probes);
      }
      long free = built.free(name);
      state.tick((int) (free >>> 32));
      slot = (int) free;
    }
    if (capacity != keys.length) {
      keys = Arrays.copyOf(keys, capacity);
      values = Arrays.copyOf(values, capacity);
    }
    keys[size] = key;
    values[size] = v;
    if (built != null) {
      built.slots[slot] = n;
      index = built;
    }
    size = n;
  }

  /**
   * Removes in place each key that {@code names} holds, decoded, keeping the others in order: an object stamped by the
   * write's owner only. It ticks and charges nothing: the caller ticks once per entry, kept or dropped, before its first
   * change. The index is dropped, and the next lookup past {@link #LINEAR} keys builds a new one; the size is written
   * last.
   */
  public void remove(Set<String> names) {
    int kept = 0;
    for (int i = 0; i < size; i++) {
      if (!names.contains(keys[i].value())) {
        keys[kept] = keys[i];
        values[kept++] = values[i];
      }
    }
    Arrays.fill(keys, kept, size, null);
    Arrays.fill(values, kept, size, null);
    index = null;
    size = kept;
  }

  /**
   * The growable object of {@code pairs}, a key and its value each, every key a string: a repeated key keeps its first
   * place and its last value, as jq's object insert does.
   */
  public static BuiltObject ofPairs(Object[] pairs) {
    int n = pairs.length >>> 1;
    JqString[] keys = new JqString[n];
    Object[] values = new Object[n];
    int size = 0;
    for (int p = 0; p < pairs.length; p += 2) {
      JqString key = (JqString) pairs[p];
      int at = 0;
      while (at < size && !same(keys[at], key)) {
        at++;
      }
      if (at == size) {
        keys[size++] = key;
      }
      values[at] = pairs[p + 1];
    }
    return new BuiltObject(keys, values, size);
  }

  /** Whether two keys are one: their UTF-8 bytes are equal. */
  private static boolean same(JqString a, JqString b) {
    return a.utf8().mismatch(b.utf8()) == -1;
  }

  /** Whether {@code key} spells {@code name}, compared by code point as a document's keys are (ObjectView). */
  private static boolean spells(JqString key, String name) {
    return switch (key) {
      case BuiltString s -> ObjectView.spells(s.bytes(), 0, s.byteLength(), name);
      case StringView v -> ObjectView.spells(v.doc().bytes(), v.doc().live()[v.index()], name);
    };
  }

  /** jq's compact text. */
  @Override
  public String toJson() {
    return Printer.json(this);
  }

  @Override
  public int size() {
    return size;
  }

  /**
   * The value of {@code key}, or Java {@code null} when the object has no such key. Past {@link #LINEAR} keys the first
   * lookup builds the index, which a host's lookup charges to no run.
   */
  @Override
  public JqValue get(String key) {
    return valueAt((int) find(key));
  }

  /**
   * {@link #get(String)} for a filter. Up to {@link #LINEAR} keys, one tick per key compared, up to the one that spells
   * {@code key}, or every key when none does; past it, one tick per slot of the index probed. The lookup that builds
   * the index first charges it to bytes built, before it allocates, as a container of an entry per key: its slots take
   * less than an entry's 16 B per key and its two headers less than a container's 64 B, so it needs no rate of its own.
   * Placing the keys then charges one tick per slot it probes.
   */
  @Override
  public JqValue get(RunState state, String key) {
    return valueAt((int) lookup(state, key));
  }

  /** {@link #find} with {@link #get(RunState, String)}'s ticks and charges. */
  private long lookup(RunState state, String key) {
    if (size > LINEAR && index == null) {
      state.chargeBuilt(Charges.CONTAINER + Charges.ENTRY * size);
      Index built = Index.of(keys, size, size);
      state.tick(built.probes);
      index = built;
    }
    long found = find(key);
    state.tick((int) (found >>> 32));
    return found;
  }

  /**
   * The ticks of the lookup of {@code key} in the high half; in the low half the index of its key, or {@code size} for
   * none. Up to {@link #LINEAR} keys it compares them in order; past it, it probes the index, built here when no lookup
   * has built it yet.
   */
  private long find(String key) {
    if (size <= LINEAR) {
      int i = 0;
      while (i < size && !spells(keys[i], key)) {
        i++;
      }
      return (long) Math.min(i + 1, size) << 32 | i;
    }
    Index built = index;
    if (built == null) {
      built = Index.of(keys, size, size);
      index = built;
    }
    return built.find(keys, size, key);
  }

  /** The value at {@code i}, or Java {@code null} for {@code size}. */
  private JqValue valueAt(int i) {
    return i < size ? (JqValue) values[i] : null;
  }

  /** Each key, decoded, with its value, in the key list's order. */
  @Override
  public void forEach(BiConsumer<? super String, ? super JqValue> action) {
    for (int i = 0; i < size; i++) {
      action.accept(keys[i].value(), (JqValue) values[i]);
    }
  }

  /** The key at {@code i}, {@code 0 <= i < size()}, for the writer, and at the cursor {@code i} of {@link #first}. */
  @Override
  public JqString key(int i) {
    return keys[i];
  }

  /** The value at {@code i}, {@code 0 <= i < size()}, for the writer. */
  public JqValue value(int i) {
    return (JqValue) values[i];
  }

  /** The cursor of the first entry, its index, or -1 for an empty object. */
  @Override
  public int first() {
    return size > 0 ? 0 : -1;
  }

  /** The cursor after the entry at {@code i}, or -1 after the last: the keys are distinct, so there is no scan. */
  @Override
  public int next(RunState state, int i) {
    return i + 1 < size ? i + 1 : -1;
  }

  /** The value of the entry at {@code i}. */
  @Override
  public JqValue member(RunState state, int i) {
    return (JqValue) values[i];
  }

  /**
   * The index of a key list past {@link #LINEAR} keys: open addressing over the least power of two of slots at least
   * twice the keys, so fewer than four int slots, 16 B, per key. A key's slot is its decoded text's {@code
   * String.hashCode()} masked to the table, or the next free one after it; a slot holds the key's index plus one, and 0
   * when free. Its final fields publish the slots to any thread that reads the reference, so a lookup on another thread
   * never sees a table half filled.
   */
  private static final class Index {
    private final int[] slots;

    /** The slots probed to place every key, each key's own included. */
    private final int probes;

    private Index(int[] slots, int probes) {
      this.slots = slots;
      this.probes = probes;
    }

    /**
     * The index of {@code keys[0, size)}, distinct, with slots for {@code room} keys, {@code room} at least {@code size}
     * and more than {@link #LINEAR}.
     */
    static Index of(JqString[] keys, int size, int room) {
      int[] slots = new int[Integer.highestOneBit(2 * room - 1) << 1];
      int mask = slots.length - 1;
      int probes = 0;
      for (int i = 0; i < size; i++) {
        int s = keys[i].value().hashCode() & mask;
        probes++;
        while (slots[s] != 0) {
          s = (s + 1) & mask;
          probes++;
        }
        slots[s] = i + 1;
      }
      return new Index(slots, probes);
    }

    /**
     * The slots probed for {@code key} in the high half, up to its key's or a free one; in the low half the index of
     * its key, or {@code size} for none. A key that spells {@code key} decodes to {@code key}, so it hashes as
     * {@code key} does, and no free slot lies between its own slot and that hash's.
     */
    long find(JqString[] keys, int size, String key) {
      int mask = slots.length - 1;
      int s = key.hashCode() & mask;
      int probes = 1;
      int at = slots[s];
      while (at != 0 && !spells(keys[at - 1], key)) {
        s = (s + 1) & mask;
        probes++;
        at = slots[s];
      }
      return (long) probes << 32 | (at == 0 ? size : at - 1);
    }

    /** The slots probed for {@code key}, which no key placed here spells, in the high half; in the low half the free slot it takes. */
    long free(String key) {
      int mask = slots.length - 1;
      int s = key.hashCode() & mask;
      int probes = 1;
      while (slots[s] != 0) {
        s = (s + 1) & mask;
        probes++;
      }
      return (long) probes << 32 | s;
    }
  }
}
