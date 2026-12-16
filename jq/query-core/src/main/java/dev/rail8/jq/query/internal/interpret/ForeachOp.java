package dev.rail8.jq.query.internal.interpret;

import dev.rail8.jq.query.run.CallForm;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.query.run.Path;
import dev.rail8.jq.query.run.PathSink;
import dev.rail8.jq.query.run.RunState;
import dev.rail8.jq.query.run.Sink;

/**
 * {@code foreach}: for each result of the init, the state slot takes it and {@code each} runs on the input, emitting
 * each of its results; a stop or a break passes at once. No step of its own. In a path variant the init and
 * {@code each} run at the Foreach's own path, the init's paths dropped, since the state stays untracked, and each result
 * of {@code each} goes on with its own path.
 *
 * <p>A Foreach that owns what its runs build keeps an owner cell: each result of the init writes a new {@link Owner}
 * there before {@code each} runs, and the end of that run writes null. A break may leave the cell set; the next run
 * writes a fresh owner. A path variant writes no owner.
 */
public final class ForeachOp extends Op {
  private final Op init;
  private final int slot;
  private final Op each;

  /** The owner cell of the running frame, or -1 for a Foreach that owns nothing. */
  private final int owner;

  public ForeachOp(boolean valueForm, Op init, int slot, Op each) {
    this(valueForm, init, slot, each, -1);
  }

  /** A Foreach whose runs keep their owner in the cell {@code owner} of the running frame, or none for -1. */
  public ForeachOp(boolean valueForm, Op init, int slot, Op each, int owner) {
    super(valueForm);
    this.init = init;
    this.slot = slot;
    this.each = each;
    this.owner = owner;
  }

  /** Sets the slot to the init's result {@code r} and, for a Foreach that owns, the cell to a new owner. */
  private void begin(Object[] slots, Object r) {
    slots[slot] = r;
    if (owner >= 0) {
      slots[owner] = new Owner();
    }
  }

  /** Ends the run of {@code each} on one result of the init: the owner cell, if any, is nulled. */
  private void end(Object[] slots) {
    if (owner >= 0) {
      slots[owner] = null;
    }
  }

  /** Each part in its run form: a value-form init's value runs {@code each} after it returned. */
  @Override
  public boolean run(RunState state, Object[] slots, Object in, Sink out) {
    Sink step =
        each.valueForm
            ? r -> {
              begin(slots, r);
              Object u = each.eval(state, slots, in);
              end(slots);
              return u == CallForm.NONE || out.emit(u);
            }
            : r -> {
              begin(slots, r);
              boolean more = each.run(state, slots, in, out);
              end(slots);
              return more;
            };
    if (!init.valueForm) {
      return init.run(state, slots, in, step);
    }
    Object r = init.eval(state, slots, in);
    return r == CallForm.NONE || step.emit(r);
  }

  /**
   * The value of {@code each} with the slot set. A push init of a value-form Foreach is many, so {@code each} gives no
   * result: each result of the init sets the slot and runs it, for its ticks and writes, and the Foreach gives none.
   *
   * @throws IllegalStateException when {@code each} gives a result there: the facts that made the Foreach value form
   *     are wrong, and returning would lose a result
   */
  @Override
  public Object eval(RunState state, Object[] slots, Object in) {
    if (!init.valueForm) {
      init.run(
          state,
          slots,
          in,
          r -> {
            begin(slots, r);
            if (each.eval(state, slots, in) != CallForm.NONE) {
              throw new IllegalStateException("A value-form Foreach's each gave a result after its many init");
            }
            end(slots);
            return true;
          });
      return CallForm.NONE;
    }
    Object r = init.eval(state, slots, in);
    if (r == CallForm.NONE) {
      return r;
    }
    begin(slots, r);
    Object u = each.eval(state, slots, in);
    end(slots);
    return u;
  }

  /**
   * Each result of the init sets the slot and starts {@code each} above the form that produced it; for a Foreach that
   * owns, above a {@link End} that nulls the owner cell when {@code each} ran out or broke.
   */
  @Override
  void start(Trampoline t, HeapForm under, Object[] slots, Object in, HeapSink out) {
    t.start(
        init,
        under,
        slots,
        in,
        (d, producer, r) -> {
          begin(slots, r);
          d.start(each, owner >= 0 ? new End(producer, slots) : producer, slots, in, out);
        });
  }

  @Override
  public boolean runPath(RunState state, Object[] slots, Object in, Path at, PathSink out) {
    return init.runPath(
        state,
        slots,
        in,
        at,
        (r, p) -> {
          slots[slot] = r;
          return each.runPath(state, slots, in, at, out);
        });
  }

  @Override
  void startPath(Trampoline t, HeapForm under, Object[] slots, Object in, Path at, HeapPathSink out) {
    t.startPath(
        init,
        under,
        slots,
        in,
        at,
        (d, producer, r, p) -> {
          slots[slot] = r;
          d.startPath(each, producer, slots, in, at, out);
        });
  }

  /** The heap form under {@code each} of a Foreach that owns: it nulls the owner cell, then passes the answer on. */
  private final class End extends HeapForm {
    private final Object[] slots;

    End(HeapForm producer, Object[] slots) {
      super(producer);
      this.slots = slots;
    }

    @Override
    void resume(Trampoline t, boolean more) {
      end(slots);
      t.answer(under, more);
    }
  }
}
