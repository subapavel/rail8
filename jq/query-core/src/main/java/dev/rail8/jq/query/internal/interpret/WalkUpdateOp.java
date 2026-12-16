package dev.rail8.jq.query.internal.interpret;

import dev.rail8.jq.query.run.CallForm;
import dev.rail8.jq.query.run.FilterException;
import dev.rail8.jq.query.run.Fn0;
import dev.rail8.jq.query.run.Fn1;
import dev.rail8.jq.query.run.Fn2;
import dev.rail8.jq.query.run.Many;
import dev.rail8.jq.query.run.Owned;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.query.run.Path;
import dev.rail8.jq.query.run.PathFormat;
import dev.rail8.jq.query.run.PathStep;
import dev.rail8.jq.query.run.RunState;
import dev.rail8.jq.query.run.Sink;
import dev.rail8.jq.query.run.Truth;
import java.util.Arrays;

/**
 * {@code lhs |= rhs} (a modify) or {@code lhs = value} (an assign) whose lhs is a chain of steps, walked on the input one
 * level per step: the lhs comes as {@link Code}, a list of instructions, and the op finds each path by running them,
 * in the lhs's order. Each step's level is the value it reads from; at each path a modify runs the rhs on the value
 * found there to its first result and writes it, or keeps the path for deleting when there is none; an assign writes
 * its value, read on the input once before the walk. After the walk the deletes are made and the op emits the result,
 * once. A break in the rhs, a key or a guard's condition passes on with no result; an error leaves the op.
 *
 * <p>Writes enter the levels on the way to the path from the root down, each before the first write below it, the
 * first time the walk writes below it since it reached it: {@link PathFormat#enter} keeps a level in place only when
 * every level above it was kept, and otherwise copies it. Each new level is put into the entered level above it, and
 * the value into the level of the path's last step; a put that gives a new level puts that one into the level above,
 * and so does every put below a dynamic step, whose key may be a range of the level above. A path whose value goes is
 * kept, with the keys of its steps, for {@link PathFormat#end}. Iteration runs over a level as the walk reached it,
 * never over its entered copy.
 *
 * <p>The op's hidden cells, from {@code base}: the owner of its writes, made at the first write, then the delete list,
 * then for each level its value as the walk reached it and its entered value, null until entered, then one cursor per
 * iterate step. A level in the branch of a guard not taken holds {@link #OFF}, so a step after the guard finds the
 * level above it among the levels of both branches. All are written null as a run starts and as it ends. A modify that
 * finds a value carrying the owner takes a fresh owner before its rhs runs, so nothing made so far is written again.
 * Its own path variants are the defaults: what it emits is untracked.
 */
public final class WalkUpdateOp extends Op {
  /** A step of one result: its level reads its key from it. */
  public static final int STEP = 0;

  /** An iterate step: its level is iterated, and the walk comes back to it for each next value. */
  public static final int ITERATE = 1;

  /** A key bound to a slot: its value runs once on the level's value; no result is no path. */
  public static final int BIND = 2;

  /** A guard's condition: no result is no path; its truth picks the next instruction, its own next or its else's. */
  public static final int GUARD = 3;

  /** The end of a guard's then branch: the walk goes on after the else branch. */
  public static final int JUMP = 4;

  /** A guard's branch that is an operation with no path: no result is no path, and a result is the invalid-path error. */
  public static final int NO_PATH = 5;

  /** A level in a guard's branch that the walk did not take. */
  private static final Object OFF = new Object();

  /** The value of a sub-run that broke out with no result. */
  private static final Object BROKE = new Object();

  /** The parents of a level whose step reads the root. */
  private static final int[] ROOT = {-1};

  private final Code[] code;

  /** The pc of the iterate before each pc, or -1, for {@code code.length + 1} pcs: the leaf's is the last. */
  private final int[] back;

  /** The pc of each level's step. */
  private final int[] steps;

  /** The levels the leaf may be in, ascending; -1 for the root. */
  private final int[] leaf;

  /** A modify's rhs, which runs in value mode on the value at each path; null for an assign. */
  private final Op rhs;

  /** An assign's value, read on the input; null for a modify. */
  private final Argument value;

  private final PathFormat paths;

  /** The first hidden cell. */
  private final int base;

  /** The number of hidden cells: 2, two per level and one per iterate. */
  private final int cells;

  private final int levels;

  private WalkUpdateOp(boolean valueForm, Code[] code, int[] leaf, Op rhs, Argument value, PathFormat paths, int base) {
    super(valueForm);
    this.code = code;
    this.leaf = leaf.length == 0 ? ROOT : leaf;
    this.rhs = rhs;
    this.value = value;
    this.paths = paths;
    this.base = base;
    int levels = 0;
    int cursors = 0;
    for (Code c : code) {
      if (c.kind == STEP || c.kind == ITERATE) {
        levels = Math.max(levels, c.level + 1);
      }
      if (c.kind == ITERATE) {
        cursors++;
      }
    }
    this.levels = levels;
    this.cells = 2 + 2 * levels + cursors;
    this.steps = new int[levels];
    this.back = new int[code.length + 1];
    int last = -1;
    for (int pc = 0; pc < code.length; pc++) {
      back[pc] = last;
      Code c = code[pc];
      if (c.kind == STEP || c.kind == ITERATE) {
        steps[c.level] = pc;
      }
      if (c.kind == ITERATE) {
        last = pc;
      }
    }
    back[code.length] = last;
  }

  /** {@code lhs |= rhs}, the lhs as {@code code} with its leaf in the levels {@code leaf}, its cells from {@code base}. */
  public static WalkUpdateOp modify(boolean valueForm, Code[] code, int[] leaf, Op rhs, PathFormat paths, int base) {
    return new WalkUpdateOp(valueForm, code, leaf, rhs, null, paths, base);
  }

  /** {@code lhs = value}, {@code value} atomic, the lhs as {@code code} with its leaf in the levels {@code leaf}. */
  public static WalkUpdateOp assign(boolean valueForm, Code[] code, int[] leaf, Argument value, PathFormat paths, int base) {
    return new WalkUpdateOp(valueForm, code, leaf, null, value, paths, base);
  }

  /** The cell of the iterate {@code it}'s cursor: after the levels' cells. */
  private int cursor(Code it) {
    return base + 2 + 2 * levels + it.cursor;
  }

  /** The number of hidden cells the op uses from its base: 2, two per level and one per iterate. */
  public int cells() {
    return cells;
  }

  /**
   * One instruction of the walk. A STEP or ITERATE has its level, its form and arguments, the levels its level may be
   * below (-1 for the root), and whether its key may be a range, so each put below it is put into its level again; an
   * ITERATE also has its cursor's cell. A BIND has its value's op and its slot's cell; a GUARD its condition, its truth,
   * the pc of its else branch and the levels of each branch; a JUMP its target; a NO_PATH its operation.
   */
  public static final class Code {
    final int kind;
    final int level;
    final Fn0 fn0;
    final Fn1 fn1;
    final Fn2 fn2;
    final Many many;
    final PathStep step;
    final Argument[] args;
    final int[] parents;
    final boolean byValue;
    final int cursor;
    final Op op;
    final int cell;
    final Truth truth;
    final int target;
    final int thenFrom;
    final int thenTo;
    final int elseFrom;
    final int elseTo;

    private Code(
        int kind,
        int level,
        CallForm form,
        Argument[] args,
        int[] parents,
        boolean byValue,
        int cursor,
        Op op,
        int cell,
        Truth truth,
        int target,
        int[] branches) {
      this.kind = kind;
      this.level = level;
      this.fn0 = form instanceof Fn0 f ? f : null;
      this.fn1 = form instanceof Fn1 f ? f : null;
      this.fn2 = form instanceof Fn2 f ? f : null;
      this.many = form instanceof Many m ? m : null;
      this.step = form instanceof PathStep s ? s : null;
      this.args = args;
      this.parents = parents == null || parents.length == 0 ? ROOT : parents;
      this.byValue = byValue;
      this.cursor = cursor;
      this.op = op;
      this.cell = cell;
      this.truth = truth;
      this.target = target;
      this.thenFrom = branches[0];
      this.thenTo = branches[1];
      this.elseFrom = branches[2];
      this.elseTo = branches[3];
    }

    private static final int[] NONE = {0, 0, 0, 0};

    /**
     * A step of one result, {@code form} an Fn0, Fn1 or Fn2 that is a {@link PathStep}, with its atomic {@code args}, at
     * {@code level} below one of {@code parents}; {@code byValue} for a dynamic step.
     */
    public static Code step(int level, CallForm form, Argument[] args, int[] parents, boolean byValue) {
      return new Code(STEP, level, form, args, parents, byValue, -1, null, -1, null, -1, NONE);
    }

    /** An iterate step, {@code many} a {@link PathStep}, with the cursor of the number {@code cursor}, from 0. */
    public static Code iterate(int level, Many many, Argument[] args, int[] parents, int cursor) {
      return new Code(ITERATE, level, many, args, parents, false, cursor, null, -1, null, -1, NONE);
    }

    /** A key: {@code value} runs to its first result, which goes into the cell {@code cell}. */
    public static Code bind(Op value, int cell) {
      return new Code(BIND, -1, null, null, null, false, -1, value, cell, null, -1, NONE);
    }

    /**
     * A guard's condition {@code cond} with {@code truth}: its then branch starts at the next pc and holds the levels
     * {@code [thenFrom, thenTo)}, its else branch starts at {@code otherwise} and holds {@code [elseFrom, elseTo)}.
     */
    public static Code guard(Op cond, Truth truth, int otherwise, int thenFrom, int thenTo, int elseFrom, int elseTo) {
      return new Code(GUARD, -1, null, null, null, false, -1, cond, -1, truth, otherwise, new int[] {thenFrom, thenTo, elseFrom, elseTo});
    }

    /** The end of a then branch: the walk goes on at {@code to}. */
    public static Code jump(int to) {
      return new Code(JUMP, -1, null, null, null, false, -1, null, -1, null, to, NONE);
    }

    /** A branch that is the operation {@code op}, whose result is no path. */
    public static Code noPath(Op op) {
      return new Code(NO_PATH, -1, null, null, null, false, -1, op, -1, null, -1, NONE);
    }
  }

  @Override
  public boolean run(RunState state, Object[] slots, Object in, Sink out) {
    Walk w = new Walk(state, slots, in);
    Object result;
    try {
      while (w.next()) {
        Object r = first(state, slots, w.pending, w.input, w);
        if (r == BROKE) {
          return false;
        }
        w.feed(r);
      }
      result = w.finish();
    } finally {
      w.clear();
    }
    return out.emit(result);
  }

  /** The result after the walk: a value-form Update may not break out, so no sub-run breaks. */
  @Override
  public Object eval(RunState state, Object[] slots, Object in) {
    Walk w = new Walk(state, slots, in);
    try {
      while (w.next()) {
        w.feed(first(state, slots, w.pending, w.input, w));
      }
      return w.finish();
    } finally {
      w.clear();
    }
  }

  /** The first result of {@code op} on {@code in}, {@link CallForm#NONE} for none, or {@link #BROKE} for a break. */
  private static Object first(RunState state, Object[] slots, Op op, Object in, Walk w) {
    if (op.valueForm) {
      return op.eval(state, slots, in);
    }
    w.first = CallForm.NONE;
    boolean more = op.run(state, slots, in, w);
    Object r = w.first;
    w.first = CallForm.NONE;
    return !more && r == CallForm.NONE ? BROKE : r;
  }

  @Override
  void start(Trampoline t, HeapForm under, Object[] slots, Object in, HeapSink out) {
    new Walking(under, new Walk(t.state, slots, in), out).go(t);
  }

  /**
   * One run's walk: where it is ({@code pc}) and the value there, the root it gives, and the sub-run it waits for. It is
   * the sink of a push-form sub-run, which keeps the first result and answers it with a stop.
   */
  private final class Walk implements Sink {
    private final RunState state;
    private final Object[] slots;

    /** An assign's value. */
    private final Object assigned;

    private int pc;

    /** The value at {@code pc}: the root, or the last step's result. */
    private Object at;

    /** The root of the result: the input, or its entered level. */
    private Object root;

    /** The levels on the way down to a write, from the deepest up; made at the first write. */
    private int[] way;

    /** The op of the sub-run the walk waits for, and its input. */
    Op pending;

    Object input;

    /** A push-form sub-run's first result, or {@link CallForm#NONE} while none came. */
    Object first = CallForm.NONE;

    Walk(RunState state, Object[] slots, Object in) {
      this.state = state;
      this.slots = slots;
      this.at = in;
      this.root = in;
      Arrays.fill(slots, base, base + cells, null);
      this.assigned = rhs == null ? value.read(slots, in) : null;
    }

    @Override
    public boolean emit(Object v) {
      first = v;
      return false;
    }

    /**
     * Runs the walk until it waits for a sub-run, {@link #pending} on {@link #input}: true then, false when the walk is
     * over.
     */
    boolean next() {
      while (pc >= 0) {
        if (pc == code.length) {
          if (rhs == null) {
            write(assigned);
            back();
            continue;
          }
          retire(at);
          return wait(rhs);
        }
        Code c = code[pc];
        switch (c.kind) {
          case STEP -> {
            arrive(c.level);
            Object v = apply(c, at);
            if (v == CallForm.NONE) {
              back();
            } else {
              at = v;
              pc++;
            }
          }
          case ITERATE -> {
            arrive(c.level);
            Cursor cursor = new Cursor(c, slots, at);
            slots[cursor(c)] = cursor;
            iterate(c, cursor, c.many.first(state, at, cursor.values));
          }
          case JUMP -> pc = c.target;
          default -> {
            return wait(c.op);
          }
        }
      }
      return false;
    }

    /** Waits for {@code op} on the value here. */
    private boolean wait(Op op) {
      pending = op;
      input = at;
      return true;
    }

    /** Goes on with the result {@code r} of the sub-run the walk waited for, {@link CallForm#NONE} for none. */
    void feed(Object r) {
      pending = null;
      input = null;
      if (pc == code.length) {
        if (r == CallForm.NONE) {
          Object deletes = slots[base + 1];
          slots[base + 1] = paths.keep(state, deletes, path());
        } else {
          write(r);
        }
        back();
        return;
      }
      if (r == CallForm.NONE) {
        back();
        return;
      }
      Code c = code[pc];
      switch (c.kind) {
        case BIND -> {
          slots[c.cell] = r;
          pc++;
        }
        case GUARD -> {
          if (c.truth.test(r)) {
            off(c.elseFrom, c.elseTo);
            pc++;
          } else {
            off(c.thenFrom, c.thenTo);
            pc = c.target;
          }
        }
        default -> throw paths.invalid(state, r);
      }
    }

    /** The result: the root with the kept paths deleted, under the run's owner. */
    Object finish() {
      Object o = slots[base];
      return paths.end(state, o == null ? Owner.NONE : (Owner) o, root, slots[base + 1]);
    }

    /** Writes every hidden cell null, so the frame keeps no value of this run, however it ended. */
    void clear() {
      Arrays.fill(slots, base, base + cells, null);
    }

    /** The walk reached {@code level} with the value here: not entered yet. */
    private void arrive(int level) {
      slots[base + 2 + 2 * level] = at;
      slots[base + 3 + 2 * level] = null;
    }

    /** Marks the levels {@code [from, to)} as not taken. */
    private void off(int from, int to) {
      for (int l = from; l < to; l++) {
        slots[base + 2 + 2 * l] = OFF;
      }
    }

    /**
     * At the cursor {@code c} of the iterate {@code it}, at {@code pc}: one step on to its value; past its end the walk
     * goes back to the iterate before it for that one's next value, and is over when there is none.
     */
    private void iterate(Code it, Cursor cursor, long c) {
      Code step = it;
      Cursor loop = cursor;
      long next = c;
      while (next == Many.END) {
        pc = back[pc];
        if (pc < 0) {
          return;
        }
        step = code[pc];
        loop = (Cursor) slots[cursor(step)];
        next = step.many.next(state, original(step.level), loop.values, loop.at);
      }
      loop.at = next;
      state.tick();
      at = step.many.value(state, original(step.level), loop.values, next);
      pc++;
    }

    /** Goes back to the iterate before here for its next value; the walk is over when there is none. */
    private void back() {
      pc = back[pc];
      if (pc >= 0) {
        Code it = code[pc];
        Cursor cursor = (Cursor) slots[cursor(it)];
        iterate(it, cursor, it.many.next(state, original(it.level), cursor.values, cursor.at));
      }
    }

    /** The value {@code level} had when the walk reached it. */
    private Object original(int level) {
      return slots[base + 2 + 2 * level];
    }

    private Object entered(int level) {
      return slots[base + 3 + 2 * level];
    }

    /**
     * The level of {@code candidates}, ascending, that the walk took: the deepest not marked {@link #OFF}, or the first;
     * -1 for the root.
     */
    private int parent(int[] candidates) {
      for (int i = candidates.length - 1; i > 0; i--) {
        int l = candidates[i];
        if (original(l) != OFF) {
          return l;
        }
      }
      return candidates[0];
    }

    /** The level {@code level} is below, -1 for the root. */
    private int parent(int level) {
      return parent(code[steps[level]].parents);
    }

    /** The key of the step of {@code level} for the value the walk found below it. */
    private Object key(int level) {
      Code c = code[steps[level]];
      Object in = original(level);
      if (c.kind == ITERATE) {
        Cursor cursor = (Cursor) slots[cursor(c)];
        return c.step.key(state, in, c.many.key(state, in, cursor.values, cursor.at), null);
      }
      Argument[] args = c.args;
      return c.step.key(state, in, args.length > 0 ? args[0].read(slots, in) : null, args.length > 1 ? args[1].read(slots, in) : null);
    }

    /** The path of the value here: the key of each level on the way down. */
    private Path path() {
      int n = way(parent(leaf), false);
      Path p = Path.ROOT;
      for (int i = n - 1; i >= 0; i--) {
        p = p.child(key(way[i]));
      }
      return p;
    }

    /**
     * Fills {@link #way} with the levels from {@code level} up, all of them or, for {@code unentered}, those not entered
     * yet; returns how many.
     */
    private int way(int level, boolean unentered) {
      if (way == null) {
        way = new int[levels];
      }
      int n = 0;
      for (int l = level; l >= 0 && (!unentered || entered(l) == null); l = parent(l)) {
        way[n++] = l;
      }
      return n;
    }

    /** Writes {@code r} at the path here: enters each level on the way from the root down, then puts it. */
    private void write(Object r) {
      int last = parent(leaf);
      if (last < 0) {
        root = r;
        return;
      }
      Owner o = owner();
      int n = way(last, true);
      for (int i = n - 1; i >= 0; i--) {
        int l = way[i];
        int p = parent(l);
        Object e = paths.enter(state, o, original(l), p < 0 || entered(p) == original(p));
        slots[base + 3 + 2 * l] = e;
        up(l, true, o);
      }
      Object e = entered(last);
      Object x = paths.put(state, o, e, key(last), r);
      slots[base + 3 + 2 * last] = x;
      up(last, x != e, o);
    }

    /**
     * Puts the entered {@code level} into the level above it, and so on up, while a put gives a new level or the step
     * above is one whose key may be a range; a new top level is the root.
     */
    private void up(int level, boolean changed, Owner o) {
      int l = level;
      boolean renewed = changed;
      for (;;) {
        int p = parent(l);
        if (p < 0) {
          if (renewed) {
            root = entered(l);
          }
          return;
        }
        if (!renewed && !code[steps[p]].byValue) {
          return;
        }
        Object e = entered(p);
        Object x = paths.put(state, o, e, key(p), entered(l));
        slots[base + 3 + 2 * p] = x;
        renewed = x != e;
        l = p;
      }
    }

    /** The owner of this run's writes: the cell's, made there when it holds none. */
    private Owner owner() {
      Object o = slots[base];
      if (o == null) {
        o = new Owner();
        slots[base] = o;
      }
      return (Owner) o;
    }

    /** Takes a fresh owner when {@code old}, the value the rhs runs on, carries the cell's owner. */
    private void retire(Object old) {
      Object o = slots[base];
      if (o != null && old instanceof Owned w && w.carries((Owner) o)) {
        slots[base] = new Owner();
      }
    }

    /** The result of the step {@code c} on {@code in}, or {@link CallForm#NONE}. */
    private Object apply(Code c, Object in) {
      Argument[] args = c.args;
      if (c.fn0 != null) {
        return c.fn0.apply(state, in);
      }
      if (c.fn1 != null) {
        return c.fn1.apply(state, in, args[0].read(slots, in));
      }
      return c.fn2.apply(state, in, args[0].read(slots, in), args[1].read(slots, in));
    }
  }

  /** An iterate's loop: its arguments and loop slots, read on the level, and the cursor of its value now. */
  private static final class Cursor {
    final Object[] values;
    long at;

    Cursor(Code it, Object[] slots, Object in) {
      Object[] values = new Object[it.args.length + it.many.loopSlots()];
      for (int i = 0; i < it.args.length; i++) {
        values[i] = it.args[i].read(slots, in);
      }
      this.values = values;
    }
  }

  /**
   * The heap form of a run: each sub-run starts above it, its first result is kept and answered with a stop, and when
   * it answers the walk goes on. A false with no result is a break, which passes on with no result. When the walk is
   * over the result is emitted.
   */
  private final class Walking extends HeapForm implements HeapSink {
    private final Walk walk;
    private final HeapSink out;
    private Object first = CallForm.NONE;

    Walking(HeapForm under, Walk walk, HeapSink out) {
      super(under);
      this.walk = walk;
      this.out = out;
    }

    /** Runs the walk on to its next sub-run, started above this form, or to its end, emitted; a throw clears the cells. */
    void go(Trampoline t) {
      Object result;
      try {
        if (walk.next()) {
          first = CallForm.NONE;
          t.start(walk.pending, this, walk.slots, walk.input, this);
          return;
        }
        result = walk.finish();
      } catch (RuntimeException e) {
        walk.clear();
        throw e;
      }
      walk.clear();
      t.emit(out, under, result);
    }

    @Override
    public void accept(Trampoline t, HeapForm producer, Object v) {
      first = v;
      t.answer(producer, false);
    }

    @Override
    void resume(Trampoline t, boolean more) {
      Object r = first;
      first = CallForm.NONE;
      if (!more && r == CallForm.NONE) {
        walk.clear();
        t.answer(under, false);
        return;
      }
      walk.feed(r);
      go(t);
    }

    /** An error of a sub-run or of the walk itself leaves the walk: its cells are written null, and the error passes on. */
    @Override
    void fail(Trampoline t, FilterException e) {
      walk.clear();
      t.raise(under, e);
    }
  }
}
