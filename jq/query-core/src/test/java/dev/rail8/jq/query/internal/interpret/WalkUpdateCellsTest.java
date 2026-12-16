package dev.rail8.jq.query.internal.interpret;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import dev.rail8.jq.query.run.Edit;
import dev.rail8.jq.query.run.FilterException;
import dev.rail8.jq.query.run.Fn0;
import dev.rail8.jq.query.run.Many;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.query.run.Path;
import dev.rail8.jq.query.run.PathFormat;
import dev.rail8.jq.query.run.PathStep;
import dev.rail8.jq.query.run.RunState;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A walked update writes its hidden cells null however its run ends: with its result, or with an error after a write,
 * in the push form, the value form and the heap form. The frame then keeps no value of the run. The update is
 * {@code .[] |= (if . == 2 then error else . + 1 end)} on [1, 2, 3], its cells from 1; cell 0 is another node's.
 */
class WalkUpdateCellsTest {
  private static final long UNLIMITED = Long.MAX_VALUE;

  /** The cells: the owner, the delete list, the level's two and the iterate's cursor. */
  private static final int CELLS = 5;

  /** {@code .[]} over a list, a step whose key is the index. */
  private static final class Each implements Many, PathStep {
    @Override
    public long first(RunState state, Object in, Object[] args) {
      return ((List<?>) in).isEmpty() ? END : 0;
    }

    @Override
    public long next(RunState state, Object in, Object[] args, long cursor) {
      return cursor + 1 < ((List<?>) in).size() ? cursor + 1 : END;
    }

    @Override
    public Object value(RunState state, Object in, Object[] args, long cursor) {
      return ((List<?>) in).get((int) cursor);
    }

    @Override
    public Object key(RunState state, Object in, Object[] args, long cursor) {
      return cursor;
    }

    @Override
    public FilterException untracked(RunState s, Object in, Object key, Object end) {
      throw new AssertionError("untracked");
    }
  }

  /** Lists: a level is entered as a copy, a put sets an index. Nothing here deletes or reads a path. */
  private static final class Lists implements PathFormat {
    @Override
    public Object value(RunState s, Path p) {
      throw new AssertionError("value");
    }

    @Override
    public FilterException invalid(RunState s, Object result) {
      throw new AssertionError("invalid");
    }

    @Override
    public Edit modify(RunState s, Object root) {
      throw new AssertionError("modify");
    }

    @Override
    public Edit assign(RunState s, Object root) {
      throw new AssertionError("assign");
    }

    @Override
    public Object enter(RunState s, Owner o, Object level, boolean inPlaceAbove) {
      return new ArrayList<>((List<?>) level);
    }

    @Override
    @SuppressWarnings("unchecked")
    public Object put(RunState s, Owner o, Object entered, Object key, Object v) {
      ((List<Object>) entered).set((int) (long) (Long) key, v);
      return entered;
    }

    @Override
    public Object keep(RunState s, Object deletes, Path p) {
      throw new AssertionError("keep");
    }

    @Override
    public Object end(RunState s, Owner o, Object root, Object deletes) {
      return root;
    }
  }

  private static WalkUpdateOp update(boolean failsAt2) {
    Fn0 rhs =
        (state, in) -> {
          if (failsAt2 && in.equals(2L)) {
            throw new FilterException("two");
          }
          return (Long) in + 1;
        };
    WalkUpdateOp.Code[] code = {WalkUpdateOp.Code.iterate(0, new Each(), new Argument[0], new int[0], 0)};
    return WalkUpdateOp.modify(false, code, new int[] {0}, new IntrinsicOp(true, rhs, ResultPath.UNTRACKED), new Lists(), 1);
  }

  private static RunState running(long stackBytes) {
    RunState state = new RunState();
    state.begin(UNLIMITED, UNLIMITED, UNLIMITED, UNLIMITED, UNLIMITED, stackBytes);
    return state;
  }

  private static Object[] frame() {
    Object[] slots = new Object[1 + CELLS];
    slots[0] = "another node's";
    return slots;
  }

  private static void assertCleared(Object[] slots, String what) {
    assertThat(update(false).cells()).as("the update's cells").isEqualTo(CELLS);
    assertThat(Arrays.asList(slots).subList(1, 1 + CELLS)).as("the hidden cells after %s", what).containsOnlyNulls();
    assertThat(slots[0]).as("the cell before them after %s", what).isEqualTo("another node's");
  }

  @Test
  void theCellsAreNullAfterTheResult() {
    Object[] push = frame();
    List<Object> seen = new ArrayList<>();
    assertThat(update(false).run(running(UNLIMITED), push, List.of(1L, 2L, 3L), seen::add)).isTrue();
    assertThat(seen).as("the push form's result").containsExactly(List.of(2L, 3L, 4L));
    assertCleared(push, "the push form's result");

    Object[] value = frame();
    assertThat(update(false).eval(running(UNLIMITED), value, List.of(1L, 2L, 3L))).as("the value form's result").isEqualTo(List.of(2L, 3L, 4L));
    assertCleared(value, "the value form's result");

    Object[] heap = frame();
    List<Object> heaped = new ArrayList<>();
    Trampoline.run(running(0), update(false), heap, List.of(1L, 2L, 3L), heaped::add);
    assertThat(heaped).as("the heap form's result").containsExactly(List.of(2L, 3L, 4L));
    assertCleared(heap, "the heap form's result");
  }

  @Test
  void theCellsAreNullAfterAnErrorThatFollowsAWrite() {
    Object[] push = frame();
    assertThatExceptionOfType(FilterException.class).isThrownBy(() -> update(true).run(running(UNLIMITED), push, List.of(1L, 2L, 3L), v -> true));
    assertCleared(push, "the push form's error");

    Object[] value = frame();
    assertThatExceptionOfType(FilterException.class).isThrownBy(() -> update(true).eval(running(UNLIMITED), value, List.of(1L, 2L, 3L)));
    assertCleared(value, "the value form's error");

    Object[] heap = frame();
    assertThatExceptionOfType(FilterException.class).isThrownBy(() -> Trampoline.run(running(0), update(true), heap, List.of(1L, 2L, 3L), v -> true));
    assertCleared(heap, "the heap form's error");
  }
}
