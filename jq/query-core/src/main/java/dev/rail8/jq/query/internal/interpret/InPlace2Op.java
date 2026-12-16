package dev.rail8.jq.query.internal.interpret;

import dev.rail8.jq.query.run.CallForm;
import dev.rail8.jq.query.run.Fn2;
import dev.rail8.jq.query.run.InPlace;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.query.run.Path;
import dev.rail8.jq.query.run.PathSink;
import dev.rail8.jq.query.run.PathStep;
import dev.rail8.jq.query.run.RunState;
import dev.rail8.jq.query.run.Sink;

/**
 * A licensed site of an {@link Fn2} that is {@link InPlace}: its in-place form on its two arguments, under the owner its
 * loop's run keeps in the cell {@code owner} of the running frame, with the bits {@code how}; its result goes to the
 * sink, and {@link CallForm#NONE} is none. A path variant is never licensed: it calls the value form, as {@link
 * Intrinsic2Op} does.
 */
public final class InPlace2Op extends Op {
  private final Fn2 fn;
  private final InPlace site;
  private final Argument a;
  private final Argument b;
  private final ResultPath rule;
  private final int owner;
  private final int how;

  /** The form's path side, for a rule that steps; null for any other. */
  private final PathStep step;

  /** A site of {@code fn}, which is {@link InPlace}, whose loop keeps its owner in the cell {@code owner}. */
  public InPlace2Op(boolean valueForm, Fn2 fn, Argument a, Argument b, ResultPath rule, int owner, int how) {
    super(valueForm);
    this.fn = fn;
    this.site = (InPlace) fn;
    this.a = a;
    this.b = b;
    this.rule = rule;
    this.owner = owner;
    this.how = how;
    this.step = rule.steps() ? (PathStep) fn : null;
  }

  @Override
  public boolean run(RunState state, Object[] slots, Object in, Sink out) {
    Object v = site.inPlace(state, (Owner) slots[owner], how, in, a.read(slots, in), b.read(slots, in));
    return v == CallForm.NONE || out.emit(v);
  }

  @Override
  public Object eval(RunState state, Object[] slots, Object in) {
    return site.inPlace(state, (Owner) slots[owner], how, in, a.read(slots, in), b.read(slots, in));
  }

  @Override
  void start(Trampoline t, HeapForm under, Object[] slots, Object in, HeapSink out) {
    IntrinsicOp.result(t, under, site.inPlace(t.state, (Owner) slots[owner], how, in, a.read(slots, in), b.read(slots, in)), out);
  }

  @Override
  public boolean runPath(RunState state, Object[] slots, Object in, Path at, PathSink out) {
    Object k = a.read(slots, in);
    Object e = b.read(slots, in);
    rule.check(step, state, at, in, k, e);
    Object v = fn.apply(state, in, k, e);
    return v == CallForm.NONE || out.emit(v, rule.of(step, state, at, in, k, e));
  }

  @Override
  void startPath(Trampoline t, HeapForm under, Object[] slots, Object in, Path at, HeapPathSink out) {
    Object k = a.read(slots, in);
    Object e = b.read(slots, in);
    rule.check(step, t.state, at, in, k, e);
    Object v = fn.apply(t.state, in, k, e);
    if (v == CallForm.NONE) {
      t.answer(under, true);
    } else {
      t.emitPath(out, under, v, rule.of(step, t.state, at, in, k, e));
    }
  }
}
