package dev.rail8.jq.query.compile;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.query.ir.Advance;
import dev.rail8.jq.query.ir.Bind;
import dev.rail8.jq.query.ir.Call;
import dev.rail8.jq.query.ir.Comma;
import dev.rail8.jq.query.ir.Const;
import dev.rail8.jq.query.ir.Facts;
import dev.rail8.jq.query.ir.Foreach;
import dev.rail8.jq.query.ir.Function;
import dev.rail8.jq.query.ir.Identity;
import dev.rail8.jq.query.ir.Intrinsic;
import dev.rail8.jq.query.ir.Node;
import dev.rail8.jq.query.ir.Operation;
import dev.rail8.jq.query.ir.ParamCall;
import dev.rail8.jq.query.ir.PathOf;
import dev.rail8.jq.query.ir.PathRule;
import dev.rail8.jq.query.ir.Program;
import dev.rail8.jq.query.ir.Reduce;
import dev.rail8.jq.query.ir.Source;
import dev.rail8.jq.query.ir.Var;
import dev.rail8.jq.query.run.Fn2;
import dev.rail8.jq.query.run.InPlace;
import dev.rail8.jq.query.run.Many;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.query.run.RunState;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The compiler's in-place sites, over a toy format of strings: an in-place Intrinsic the facts license is built as a
 * site that reads its loop's owner cell, in the main tree's frame, a function's and a closure's, whether or not the
 * program holds a PathOf, in the optimised and the conservative compile; the copy-only compile builds none and calls
 * the value form. Each run of the loop gets an owner of its own, the same at each of its calls, and no site passes
 * the SOLE bit, since no owner is retired yet.
 *
 * <p>The site is {@code . + $x} in {@code reduce over("a", "b") as $x (.; . + $x)} or its Foreach, on the input
 * {@code "s"}, so a run gives {@code "sab"}.
 */
class InPlaceSitesTest {
  private static final Source AT = new Source(0, 1);
  private static final int STATE = 0;
  private static final int X = 1;
  private static final long UNLIMITED = Long.MAX_VALUE;

  /** Each in-place call's owner, in order; a value-form call adds null. */
  private final List<Owner> owners = new ArrayList<>();

  private final List<Integer> hows = new ArrayList<>();

  private interface Site extends Fn2, InPlace {}

  /** {@code . + $x}: an in-place form on its argument 0, which reads nothing of its input. */
  private Intrinsic plus() {
    Site form =
        new Site() {
          @Override
          public Object apply(RunState s, Object in, Object a, Object b) {
            owners.add(null);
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
    return new Intrinsic(AT, new Operation("plus", form, new Facts(PathRule.NONE, true, false, true, false, false)), List.of(new Identity(AT), new Var(AT, X)));
  }

  private static Intrinsic over(Object... values) {
    Many many =
        new Many() {
          @Override
          public long first(RunState s, Object in, Object[] args) {
            return values.length == 0 ? END : 0;
          }

          @Override
          public Object value(RunState s, Object in, Object[] args, long cursor) {
            return values[(int) cursor];
          }

          @Override
          public long next(RunState s, Object in, Object[] args, long cursor) {
            return cursor + 1 < values.length ? cursor + 1 : END;
          }
        };
    return new Intrinsic(AT, new Operation("over", many), List.of());
  }

  /** {@code reduce over("a", "b") as $x (.; . + $x)}. */
  private Node reduce() {
    return new Reduce(AT, new Identity(AT), STATE, new Bind(AT, over("a", "b"), X, new Advance(AT, STATE, plus())));
  }

  /** {@code foreach over("a", "b") as $x (.; . + $x)}. */
  private Node foreach() {
    return new Foreach(AT, new Identity(AT), STATE, new Bind(AT, over("a", "b"), X, new Advance(AT, STATE, plus())));
  }

  private List<Object> run(Program program, CompileMode mode) {
    Executable executable = Compiler.compile(program, 0, mode);
    RunState state = new RunState();
    state.begin(UNLIMITED, UNLIMITED, UNLIMITED, UNLIMITED, UNLIMITED, UNLIMITED);
    List<Object> results = new ArrayList<>();
    executable.run(state, "s", results::add);
    return results;
  }

  /** The owners of two in-place calls, one run, or two value-form calls under the copy-only compile. */
  private void assertOneRunOfTwoCalls(CompileMode mode) {
    if (mode == CompileMode.COPY_ONLY) {
      assertThat(owners).as("the copy-only compile calls the value form").containsExactly(null, null);
      return;
    }
    assertThat(owners).as("one run's owners").hasSize(2).doesNotContainNull().doesNotContain(Owner.NONE);
    assertThat(owners.get(1)).as("the second call's owner").isSameAs(owners.get(0));
    assertThat(hows).as("the bits").containsOnly(0);
  }

  @ParameterizedTest
  @EnumSource(CompileMode.class)
  void aReduceInTheMainTreeKeepsItsOwnerInItsFrame(CompileMode mode) {
    assertThat(run(new Program(reduce(), List.of()), mode)).containsExactly("sab");
    assertOneRunOfTwoCalls(mode);
  }

  @ParameterizedTest
  @EnumSource(CompileMode.class)
  void aForeachInTheMainTreeKeepsItsOwnerInItsFrame(CompileMode mode) {
    assertThat(run(new Program(foreach(), List.of()), mode)).containsExactly("sa", "sab");
    assertOneRunOfTwoCalls(mode);
  }

  /** {@code def f: reduce …; f}: the owner cell is a hidden cell of the function's frame, which has no path cell. */
  @ParameterizedTest
  @EnumSource(CompileMode.class)
  void aReduceInAFunctionKeepsItsOwnerInTheFunctionsFrame(CompileMode mode) {
    Program program = new Program(new Call(AT, 0, List.of(), List.of()), List.of(new Function(AT, 0, 0, reduce())));
    assertThat(run(program, mode)).containsExactly("sab");
    assertOneRunOfTwoCalls(mode);
  }

  /**
   * {@code def f: path(.), reduce …; f}: a function whose program holds a PathOf has an input-path cell first, then its
   * owner cell.
   */
  @ParameterizedTest
  @EnumSource(CompileMode.class)
  void aReduceInAFunctionWithPathsKeepsItsOwnerAfterThePathCell(CompileMode mode) {
    Node body = new Comma(AT, new PathOf(AT, new Identity(AT), new ListPaths()), reduce());
    Program program = new Program(new Call(AT, 0, List.of(), List.of()), List.of(new Function(AT, 0, 0, body)));
    assertThat(run(program, mode)).containsExactly(List.of(), "sab");
    assertOneRunOfTwoCalls(mode);
  }

  /** {@code def g(c): c, c; g(reduce …)}: a closure that binds slots keeps its loop's owner cell in its own frame. */
  @ParameterizedTest
  @EnumSource(CompileMode.class)
  void aReduceInAClosureKeepsItsOwnerInTheClosuresFrame(CompileMode mode) {
    Node body = new Comma(AT, new ParamCall(AT, 0), new ParamCall(AT, 0));
    Program program = new Program(new Call(AT, 0, List.of(reduce()), List.of()), List.of(new Function(AT, 1, 0, body)));
    assertThat(run(program, mode)).containsExactly("sab", "sab");
    if (mode == CompileMode.COPY_ONLY) {
      assertThat(owners).as("the copy-only compile calls the value form").containsExactly(null, null, null, null);
      return;
    }
    assertThat(owners).as("two runs' owners").hasSize(4).doesNotContainNull();
    assertThat(owners.get(1)).as("the first run's second call").isSameAs(owners.get(0));
    assertThat(owners.get(3)).as("the second run's second call").isSameAs(owners.get(2));
    assertThat(owners.get(2)).as("the second run's owner against the first's").isNotSameAs(owners.get(0));
  }

  /** A Const init is no chain and the site still holds: the conservative and optimised compiles both license it. */
  @ParameterizedTest
  @EnumSource(CompileMode.class)
  void aSiteOnAConstantInitGetsTheOwnerToo(CompileMode mode) {
    Node reduce = new Reduce(AT, new Const(AT, "s"), STATE, new Bind(AT, over("a", "b"), X, new Advance(AT, STATE, plus())));
    assertThat(run(new Program(reduce, List.of()), mode)).containsExactly("sab");
    assertOneRunOfTwoCalls(mode);
  }
}
