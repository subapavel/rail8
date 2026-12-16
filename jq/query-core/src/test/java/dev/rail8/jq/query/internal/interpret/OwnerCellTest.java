package dev.rail8.jq.query.internal.interpret;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.query.run.CallForm;
import dev.rail8.jq.query.run.Fn0;
import dev.rail8.jq.query.run.Fn2;
import dev.rail8.jq.query.run.InPlace;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.query.run.Path;
import dev.rail8.jq.query.run.RunState;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The owner cell of a Reduce or Foreach that owns, and the in-place site that reads it, at the op seam, over a toy
 * format of strings. Each result of the init writes a new owner into the cell before {@code each} runs, every site call
 * of that run gets it, and the end of the run writes null; in run, eval and the heap form alike. A path variant writes
 * no owner, and every site it runs calls the value form: its own sites, and a site it runs by value, as an If's
 * condition, which finds no owner in the cell.
 *
 * <p>The frame: cell 0 the state slot, cell 1 the owner cell. The site {@code . + "x"} appends to its argument 0, the
 * state, and records the owner and bits of each in-place call; its value form records that it ran.
 */
class OwnerCellTest {
  private static final long UNLIMITED = Long.MAX_VALUE;
  private static final int STATE = 0;
  private static final int OWNER = 1;

  /** What a call of the site's value form records in {@link #owners}. */
  private static final Object VALUE_FORM = "value form";

  /** The owner of each call of the site, in order, as the call gives it; {@link #VALUE_FORM} for its value form. */
  private final List<Object> owners = new ArrayList<>();

  /** The bits of each in-place call. */
  private final List<Integer> hows = new ArrayList<>();

  private interface Site extends Fn2, InPlace {}

  private final Site site =
      new Site() {
        @Override
        public Object apply(RunState s, Object in, Object a, Object b) {
          owners.add(VALUE_FORM);
          return (String) a + b;
        }

        @Override
        public Object inPlace(RunState s, Owner o, int how, Object in, Object a, Object b) {
          owners.add(o);
          hows.add(how);
          return (String) a + b;
        }

        @Override
        public int target() {
          return 0;
        }
      };

  /** {@code . + "x"} on the state: an in-place site whose loop keeps its owner in {@link #OWNER}. */
  private Op append(boolean value) {
    return new AdvanceOp(value, STATE, new InPlace2Op(value, site, Argument.input(), Argument.constant("x"), ResultPath.UNTRACKED, OWNER, 0));
  }

  /** Two appends in one run of {@code each}: the second runs after the first stored its result. */
  private Op twice(boolean value) {
    return value ? new PipeOp(true, append(true), append(true)) : new CommaOp(false, append(false), append(false));
  }

  private static RunState state() {
    RunState state = new RunState();
    state.begin(UNLIMITED, UNLIMITED, UNLIMITED, UNLIMITED, UNLIMITED, UNLIMITED);
    return state;
  }

  /** Runs {@code op} in its push form, then on the trampoline, each on a fresh frame whose owner cell starts at a mark. */
  private List<Object> pushThenHeap(Op op, Object[][] frames) {
    List<Object> results = new ArrayList<>();
    frames[0] = frame();
    op.run(state(), frames[0], "in", v -> results.add(v));
    frames[1] = frame();
    Trampoline.run(state(), op, frames[1], "in", v -> results.add(v));
    return results;
  }

  private static final Object MARK = "mark";

  private static Object[] frame() {
    return new Object[] {null, MARK};
  }

  @Test
  void aReduceWritesANewOwnerForEachResultOfItsInitAndNullAtItsEnd() {
    Op reduce = new ReduceOp(false, new CommaOp(false, new ConstOp(false, "a"), new ConstOp(false, "b")), STATE, twice(false), OWNER);
    Object[][] frames = new Object[2][];
    assertThat(pushThenHeap(reduce, frames)).containsExactly("axx", "bxx", "axx", "bxx");
    assertOwnersByRun(4, 2);
    assertThat(new Object[] {frames[0][OWNER], frames[1][OWNER]}).as("the owner cell after each run").containsOnlyNulls();
  }

  @Test
  void aValueFormReduceWritesItsOwnerToo() {
    Op reduce = new ReduceOp(true, new ConstOp(true, "a"), STATE, twice(true), OWNER);
    Object[] frame = frame();
    assertThat(reduce.eval(state(), frame, "in")).isEqualTo("axx");
    assertOwnersByRun(1, 2);
    assertThat(frame[OWNER]).as("the owner cell after the run").isNull();
  }

  @Test
  void aForeachWritesANewOwnerForEachResultOfItsInitAndNullAtItsEnd() {
    Op foreach = new ForeachOp(false, new CommaOp(false, new ConstOp(false, "a"), new ConstOp(false, "b")), STATE, twice(false), OWNER);
    Object[][] frames = new Object[2][];
    assertThat(pushThenHeap(foreach, frames)).containsExactly("ax", "axx", "bx", "bxx", "ax", "axx", "bx", "bxx");
    assertOwnersByRun(4, 2);
    assertThat(new Object[] {frames[0][OWNER], frames[1][OWNER]}).as("the owner cell after each run").containsOnlyNulls();
  }

  @Test
  void aValueFormForeachWritesItsOwnerToo() {
    Op foreach = new ForeachOp(true, new ConstOp(true, "a"), STATE, twice(true), OWNER);
    Object[] frame = frame();
    assertThat(foreach.eval(state(), frame, "in")).isEqualTo("axx");
    assertOwnersByRun(1, 2);
    assertThat(frame[OWNER]).as("the owner cell after the run").isNull();
  }

  @Test
  void aValueFormForeachAfterAManyInitWritesAnOwnerForEachResult() {
    Op foreach = new ForeachOp(true, new CommaOp(false, new ConstOp(false, "a"), new ConstOp(false, "b")), STATE, new PipeOp(true, twice(true), new IntrinsicOp(true, (Fn0) (st, in) -> CallForm.NONE, ResultPath.UNTRACKED)), OWNER);
    Object[] frame = frame();
    foreach.eval(state(), frame, "in");
    assertOwnersByRun(2, 2);
    assertThat(frame[OWNER]).as("the owner cell after the run").isNull();
  }

  @Test
  void aPathVariantWritesNoOwnerAndItsSiteCallsTheValueForm() {
    Op reduce = new ReduceOp(false, new ConstOp(false, "a"), STATE, twice(false), OWNER);
    Op foreach = new ForeachOp(false, new ConstOp(false, "a"), STATE, twice(false), OWNER);
    for (Op loop : List.of(reduce, foreach)) {
      Object[] pushed = frame();
      loop.runPath(state(), pushed, "in", Path.ROOT, (v, p) -> true);
      Object[] heaped = frame();
      Trampoline.runPath(state(), loop, heaped, "in", Path.ROOT, (v, p) -> true);
      assertThat(pushed[OWNER]).as("the owner cell after the push path variant").isSameAs(MARK);
      assertThat(heaped[OWNER]).as("the owner cell after the heap path variant").isSameAs(MARK);
    }
    assertThat(owners).as("each site call's owner").hasSize(8).containsOnly(VALUE_FORM);
  }

  @Test
  void aSiteRunByValueUnderAPathVariantCallsTheValueForm() {
    Op cond = new InPlace2Op(true, site, Argument.input(), Argument.constant("x"), ResultPath.UNTRACKED, OWNER, 0);
    Op each = new IfOp(false, cond, false, new IdentityOp(false), new IdentityOp(false), v -> true);
    Op reduce = new ReduceOp(false, new ConstOp(false, "a"), STATE, each, OWNER);
    Op foreach = new ForeachOp(false, new ConstOp(false, "a"), STATE, each, OWNER);
    for (Op loop : List.of(reduce, foreach)) {
      loop.runPath(state(), new Object[2], "in", Path.ROOT, (v, p) -> true);
      Trampoline.runPath(state(), loop, new Object[2], "in", Path.ROOT, (v, p) -> true);
    }
    assertThat(owners).as("each call of the condition's site").hasSize(4).containsOnly(VALUE_FORM);
  }

  /**
   * The owners of {@code runs} runs of {@code calls} in-place calls each, in order: within a run one owner, a new one in
   * each run, never {@link Owner#NONE}, and no bits.
   */
  private void assertOwnersByRun(int runs, int calls) {
    assertThat(owners).as("each site call's owner").hasSize(runs * calls).doesNotContainNull().doesNotContain(Owner.NONE, VALUE_FORM);
    for (int r = 0; r < runs; r++) {
      assertThat(owners.subList(r * calls, (r + 1) * calls)).as("the owners of run %s", r).containsOnly(owners.get(r * calls));
      for (int q = 0; q < r; q++) {
        assertThat(owners.get(r * calls)).as("run %s's owner against run %s's", r, q).isNotSameAs(owners.get(q * calls));
      }
    }
    assertThat(hows).as("the bits of each in-place call").containsOnly(0);
  }
}
