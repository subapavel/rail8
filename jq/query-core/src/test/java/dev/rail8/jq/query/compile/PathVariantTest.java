package dev.rail8.jq.query.compile;

import static dev.rail8.jq.query.compile.ListPaths.AT;
import static dev.rail8.jq.query.compile.ListPaths.all;
import static dev.rail8.jq.query.compile.ListPaths.dynamic;
import static dev.rail8.jq.query.compile.ListPaths.field;
import static dev.rail8.jq.query.compile.ListPaths.getpath;
import static dev.rail8.jq.query.compile.ListPaths.index;
import static dev.rail8.jq.query.compile.ListPaths.nothing;
import static dev.rail8.jq.query.compile.ListPaths.object;
import static dev.rail8.jq.query.compile.ListPaths.raise;
import static dev.rail8.jq.query.compile.ListPaths.slice;
import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.query.ir.Advance;
import dev.rail8.jq.query.ir.Alt;
import dev.rail8.jq.query.ir.AltBind;
import dev.rail8.jq.query.ir.Alternative;
import dev.rail8.jq.query.ir.Bind;
import dev.rail8.jq.query.ir.Binds;
import dev.rail8.jq.query.ir.Break;
import dev.rail8.jq.query.ir.Call;
import dev.rail8.jq.query.ir.Comma;
import dev.rail8.jq.query.ir.Const;
import dev.rail8.jq.query.ir.Facts;
import dev.rail8.jq.query.ir.Foreach;
import dev.rail8.jq.query.ir.Function;
import dev.rail8.jq.query.ir.Identity;
import dev.rail8.jq.query.ir.If;
import dev.rail8.jq.query.ir.Intrinsic;
import dev.rail8.jq.query.ir.Label;
import dev.rail8.jq.query.ir.Node;
import dev.rail8.jq.query.ir.Operation;
import dev.rail8.jq.query.ir.ParamCall;
import dev.rail8.jq.query.ir.PathOf;
import dev.rail8.jq.query.ir.PathRule;
import dev.rail8.jq.query.ir.Pipe;
import dev.rail8.jq.query.ir.Program;
import dev.rail8.jq.query.ir.Reduce;
import dev.rail8.jq.query.ir.Tracking;
import dev.rail8.jq.query.ir.Try;
import dev.rail8.jq.query.ir.Update;
import dev.rail8.jq.query.ir.Var;
import dev.rail8.jq.query.run.FilterException;
import dev.rail8.jq.query.run.Fn1;
import dev.rail8.jq.query.run.FnN;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.query.run.RunState;
import dev.rail8.jq.query.run.Truth;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Path variants over the toy format of {@link ListPaths}: what {@code path(f)} gives for each kind of node that passes
 * paths on, for each path rule of a step, through calls and tail jumps, and how {@code lhs |= rhs} and {@code lhs = v}
 * edit. Each program runs in both compile modes, in push form and on the trampoline (a declared stack of 0), and the
 * four runs must end alike: the same results, the same end, the same steps and the same lines in the format's log. A
 * PathOf ticks once per key of each path it gives, besides the ticks each kind has in {@code run}.
 */
class PathVariantTest {
  private static final long UNLIMITED = Long.MAX_VALUE;

  /** The toy truth: everything but null and false. */
  private static final Truth TRUTH = v -> v != null && v != Boolean.FALSE;

  private final ListPaths paths = new ListPaths();

  /** {@code [[5],[6]]}: the input of the foreach item cases. */
  private static final Object ITEMS = List.of(List.of(5L), List.of(6L));

  /** How {@code program} ran on {@code in} in {@code mode} declaring {@code stackBytes}: results, end, steps, built, log. */
  private String ran(Program program, CompileMode mode, long stackBytes, Object in) {
    paths.log.clear();
    RunState state = new RunState();
    state.begin(UNLIMITED, UNLIMITED, UNLIMITED, UNLIMITED, 1_000, stackBytes);
    List<Object> seen = new ArrayList<>();
    String end;
    try {
      boolean answer =
          Compiler.compile(program, 0, mode)
              .run(
                  state,
                  in,
                  v -> {
                    seen.add(v);
                    return true;
                  });
      end = "answer " + answer;
    } catch (FilterException e) {
      end = "error " + e.value();
    }
    return "results " + seen + ", " + end + ", steps " + state.steps() + ", built " + state.built() + ", log " + paths.log;
  }

  /**
   * The end of {@code program} on {@code in} in the conservative push form, which every run must agree on. The optimised
   * compile walks a FIXED or WALK update's left side with the format's level calls, so its log is its own: its runs
   * agree on everything else with the conservative one, and on the log with each other.
   */
  private String outcome(Program program, Object in) {
    String first = ran(program, CompileMode.CONSERVATIVE, UNLIMITED, in);
    String optimised = ran(program, CompileMode.OPTIMISED, UNLIMITED, in);
    for (CompileMode mode : CompileMode.values()) {
      for (long stackBytes : new long[] {UNLIMITED, 0}) {
        String run = ran(program, mode, stackBytes, in);
        if (mode == CompileMode.OPTIMISED) {
          assertThat(unlogged(run)).as("the optimised run declaring %d stack bytes, but for its log, against the conservative push form", stackBytes).isEqualTo(unlogged(first));
          assertThat(run).as("the optimised run declaring %d stack bytes, against its push form", stackBytes).isEqualTo(optimised);
        } else {
          assertThat(run).as("%s declaring %d stack bytes, against the conservative push form", mode, stackBytes).isEqualTo(first);
        }
      }
    }
    return first;
  }

  /** The end {@link #ran} gave without its log. */
  private static String unlogged(String end) {
    return end.substring(0, end.lastIndexOf(", log "));
  }

  /** The log of {@code program}'s optimised run on {@code in}, after {@link #outcome} checked that every run agrees. */
  private String walked(Program program, Object in) {
    outcome(program, in);
    String run = ran(program, CompileMode.OPTIMISED, UNLIMITED, in);
    return run.substring(run.lastIndexOf(", log ") + ", log ".length());
  }

  /**
   * The end of {@code program} on {@code in} in the conservative compile, then in the optimised one: in each, push form
   * and trampoline must agree. For a program whose optimised compile specialises a function for its closure argument,
   * which drops the ParamCall and its step.
   */
  private List<String> outcomes(Program program, Object in) {
    List<String> ends = new ArrayList<>();
    for (CompileMode mode : List.of(CompileMode.CONSERVATIVE, CompileMode.OPTIMISED)) {
      String pushed = ran(program, mode, UNLIMITED, in);
      assertThat(ran(program, mode, 0, in)).as("%s on the trampoline, against push form", mode).isEqualTo(pushed);
      ends.add(pushed);
    }
    return ends;
  }

  private String outcome(Node main, Object in) {
    return outcome(new Program(main, List.of()), in);
  }

  /** {@code path(body)} on {@code in}. */
  private String pathOf(Node body, Object in) {
    return outcome(new PathOf(AT, body, paths), in);
  }

  private Node modify(Node lhs, Node rhs) {
    return new Update(AT, Update.Kind.MODIFY, lhs, rhs, paths);
  }

  private static Const c(Object v) {
    return new Const(AT, v);
  }

  private static Pipe pipe(Node left, Node right) {
    return new Pipe(AT, left, right);
  }

  private static Comma comma(Node left, Node right) {
    return new Comma(AT, left, right);
  }

  private static Var v(int slot) {
    return new Var(AT, slot);
  }

  /** An untracked Fn0 that gives its input plus one. */
  private static Node inc() {
    return ListPaths.call("inc", PathRule.NONE, in -> (Long) in + 1);
  }

  /** An Fn1 of {@code arg}: whether it is 0. */
  private static Node isZero(Node arg) {
    return new Intrinsic(AT, new Operation("zero", (Fn1) (state, in, a) -> (Long) a == 0), List.of(arg));
  }

  /** An Fn1 of {@code arg}: it less one. */
  private static Node dec(Node arg) {
    return new Intrinsic(AT, new Operation("dec", (Fn1) (state, in, a) -> (Long) a - 1), List.of(arg));
  }

  @Test
  void aStepAddsItsKeyAndAPipePassesThePathOn() {
    assertThat(pathOf(pipe(field("a"), index(c(1L))), object("a", List.of(5L, 6L)))).isEqualTo("results [[a, 1]], answer true, steps 2, built 0, log []");
  }

  @Test
  void aCommaGivesTheLeftPathsThenTheRight() {
    assertThat(pathOf(comma(field("a"), field("b")), object("a", 1L))).isEqualTo("results [[a], [b]], answer true, steps 3, built 0, log []");
  }

  @Test
  void aStepToEachValueAddsEachKey() {
    assertThat(pathOf(all(), List.of(5L, 6L))).isEqualTo("results [[0], [1]], answer true, steps 4, built 0, log []");
  }

  @Test
  void anIfRunsItsConditionInValueModeAndItsBranchAtThePath() {
    // In path mode the condition's step would raise on the constant; in value mode it reads 1.
    Node cond = pipe(c(object("x", 1L)), field("x"));
    assertThat(pathOf(new If(AT, cond, field("b"), field("c"), TRUTH), object())).isEqualTo("results [[b]], answer true, steps 1, built 0, log []");
  }

  @Test
  void anAltGivesTheLeftsTruthyPathsOrTheRights() {
    Node alt = new Alt(AT, field("a"), field("b"), TRUTH);
    assertThat(pathOf(alt, object("a", 1L))).isEqualTo("results [[a]], answer true, steps 1, built 0, log []");
    assertThat(pathOf(new Alt(AT, field("a"), field("b"), TRUTH), object("a", false))).isEqualTo("results [[b]], answer true, steps 1, built 0, log []");
  }

  @Test
  void aTryPassesItsBodysPathsAndItsHandlersResultsAreUntracked() {
    assertThat(pathOf(new Try(AT, field("a"), new Identity(AT)), object())).isEqualTo("results [[a]], answer true, steps 1, built 0, log []");
    assertThat(pathOf(new Try(AT, raise("x"), new Identity(AT)), object())).isEqualTo("results [], error invalid path of x, steps 0, built 0, log []");
  }

  @Test
  void aLabelPassesItsBodysPathsUntilTheBreak() {
    Node body = comma(field("a"), comma(new Break(AT, 0), field("b")));
    assertThat(pathOf(new Label(AT, 0, body), object())).isEqualTo("results [[a]], answer true, steps 2, built 0, log []");
  }

  @Test
  void aReducesStateIsUntracked() {
    // reduce .[] as $x (.; .): the state is emitted untracked.
    Node reduce = new Reduce(AT, new Identity(AT), 0, new Bind(AT, all(), Tracking.PATH, 1, new Advance(AT, 0, new Identity(AT))));
    assertThat(pathOf(reduce, List.of(5L, 6L))).isEqualTo("results [], error invalid path of [5, 6], steps 2, built 0, log []");
    // reduce (0, 1) as $i (.; .[$i]) | empty: the update's step on the untracked state raises at once.
    Node stepping = new Reduce(AT, new Identity(AT), 0, new Bind(AT, comma(c(0L), c(1L)), Tracking.PATH, 1, new Advance(AT, 0, index(v(1)))));
    assertThat(pathOf(pipe(stepping, nothing()), List.of(5L, 6L))).isEqualTo("results [], error untracked [5, 6], steps 0, built 0, log []");
  }

  @Test
  void aForeachItemKeepsItsPathAndItsStateIsUntracked() {
    // foreach .[] as $x (0; 1; $x)
    Node items = new Foreach(AT, c(0L), 0, new Bind(AT, all(), Tracking.ITEM, 1, pipe(new Advance(AT, 0, c(1L)), v(1))));
    assertThat(pathOf(items, List.of(5L, 6L))).isEqualTo("results [[0], [1]], answer true, steps 4, built 0, log []");
    // foreach .[] as $x (.; .; .)
    Node state = new Foreach(AT, new Identity(AT), 0, new Bind(AT, all(), Tracking.ITEM, 1, pipe(new Advance(AT, 0, new Identity(AT)), new Identity(AT))));
    assertThat(pathOf(state, List.of(5L, 6L))).isEqualTo("results [], error invalid path of [5, 6], steps 1, built 0, log []");
  }

  @Test
  void aForeachItemInAClosureKeepsItsPathInTheClosuresFrame() {
    // def g(c): c; path(g(foreach .[] as $x (0; 1; $x)))
    Node items = new Foreach(AT, c(0L), 0, new Bind(AT, all(), Tracking.ITEM, 1, pipe(new Advance(AT, 0, c(1L)), v(1))));
    Program program = new Program(new PathOf(AT, new Call(AT, 0, List.of(items), List.of()), paths), List.of(new Function(AT, 1, 0, new ParamCall(AT, 0))));
    // The conservative compile ticks for the Call, the ParamCall and each of the two items and keys; the optimised one
    // runs g's copy for its closure argument, with no ParamCall.
    assertThat(outcomes(program, List.of(5L, 6L)))
        .containsExactly("results [[0], [1]], answer true, steps 6, built 0, log []", "results [[0], [1]], answer true, steps 5, built 0, log []");
  }

  @Test
  void aBoundValueRunsAsItsTrackingSays() {
    // {"b": 1} | .b as $x | .a: in value mode the value reads 1; in path mode its step raises on the constant.
    Node value = pipe(c(object("b", 1L)), field("b"));
    assertThat(pathOf(new Bind(AT, value, Tracking.VALUE, 0, field("a")), object())).isEqualTo("results [[a]], answer true, steps 1, built 0, log []");
    Node tracked = pipe(c(object("b", 1L)), field("b"));
    assertThat(pathOf(new Bind(AT, tracked, Tracking.PATH, 0, field("a")), object())).isEqualTo("results [], error untracked {b=1}, steps 0, built 0, log []");
    Node binds = new Binds(AT, List.of(field("a"), pipe(c(object("b", 1L)), field("b"))), List.of(Tracking.PATH, Tracking.PATH), List.of(0, 1), field("a"));
    assertThat(pathOf(binds, object())).isEqualTo("results [], error untracked {b=1}, steps 0, built 0, log []");
    Node altBind =
        new AltBind(AT, pipe(c(object("b", 1L)), field("b")), Tracking.PATH, 0, List.of(new Alternative(new Bind(AT, v(0), 1, new Identity(AT)), List.of(1))), List.of(2), field("a"));
    assertThat(pathOf(altBind, object())).isEqualTo("results [], error untracked {b=1}, steps 0, built 0, log []");
    // .a as $x | (.a, ({"b": 1} | .b)) as $y | .c: a PATH value of many results runs the rest for each; its first
    // gives [c], then the Comma's step and the second's raise.
    Node many = new Binds(AT, List.of(field("a"), comma(field("a"), pipe(c(object("b", 1L)), field("b")))), List.of(Tracking.PATH, Tracking.PATH), List.of(0, 1), field("c"));
    assertThat(pathOf(many, object())).isEqualTo("results [[c]], error untracked {b=1}, steps 2, built 0, log []");
    // A PATH value on a tracked input runs its steps, and the body runs at the bind's own path.
    Node ok = new Binds(AT, List.of(field("a"), field("b")), List.of(Tracking.PATH, Tracking.PATH), List.of(0, 1), field("c"));
    assertThat(pathOf(ok, object("a", 1L))).isEqualTo("results [[c]], answer true, steps 1, built 0, log []");
  }

  @Test
  void anUntrackedResultRaisesOnlyWhenItComes() {
    assertThat(pathOf(pipe(field("a"), inc()), object("a", 1L))).isEqualTo("results [], error invalid path of 2, steps 0, built 0, log []");
    assertThat(pathOf(pipe(c(1L), nothing()), object())).isEqualTo("results [], answer true, steps 0, built 0, log []");
  }

  @Test
  void aSameOperationPassesItsInputsPath() {
    Node same = ListPaths.call("same", PathRule.SAME, in -> in);
    assertThat(pathOf(pipe(field("a"), same), object())).isEqualTo("results [[a]], answer true, steps 1, built 0, log []");
    FnN sameOfMany = (state, in, args) -> in;
    Node sameN = new Intrinsic(AT, new Operation("sameN", sameOfMany, new Facts(PathRule.SAME, true, false, true, false, true)), List.of(c(1L), c(2L), c(3L)));
    assertThat(pathOf(pipe(field("a"), sameN), object())).isEqualTo("results [[a]], answer true, steps 1, built 0, log []");
  }

  @Test
  void aStepOnAnUntrackedInputRaisesBeforeItRuns() {
    // Each step would raise "cannot index" or "cannot iterate" on 1 if it ran.
    assertThat(pathOf(pipe(c(1L), field("a")), object())).isEqualTo("results [], error untracked 1, steps 0, built 0, log []");
    assertThat(pathOf(pipe(c(1L), index(c(0L))), object())).isEqualTo("results [], error untracked 1, steps 0, built 0, log []");
    assertThat(pathOf(pipe(c(1L), dynamic(c("a"))), object())).isEqualTo("results [], error untracked 1, steps 0, built 0, log []");
    assertThat(pathOf(pipe(c(1L), slice(c(0L), c(1L))), object())).isEqualTo("results [], error untracked 1, steps 0, built 0, log []");
    assertThat(pathOf(pipe(c(1L), all()), object())).isEqualTo("results [], error untracked 1, steps 0, built 0, log []");
  }

  @Test
  void aDynamicStepAddsItsArgument() {
    assertThat(pathOf(dynamic(c("a")), object())).isEqualTo("results [[a]], answer true, steps 1, built 0, log []");
  }

  @Test
  void aSliceChargesTheKeyItBuildsInAPathVariantOnly() {
    assertThat(pathOf(slice(c(0L), c(1L)), List.of(5L, 6L))).isEqualTo("results [[[0, 1]]], answer true, steps 1, built " + ListPaths.SLICE_KEY + ", log []");
    assertThat(outcome(slice(c(0L), c(1L)), List.of(5L, 6L))).isEqualTo("results [[5]], answer true, steps 0, built 0, log []");
  }

  @Test
  void aKeyListStepAddsEachKeyAndIsUntrackedOnAnUntrackedInput() {
    assertThat(pathOf(getpath(c(List.of("a", "b"))), object())).isEqualTo("results [[a, b]], answer true, steps 2, built 0, log []");
    assertThat(pathOf(pipe(c(null), getpath(c(List.of("a")))), object())).isEqualTo("results [], error invalid path of null, steps 0, built 0, log []");
  }

  @Test
  void aCallAndAClosurePassThePathOn() {
    // def f: .a; path(f | .b)
    Program call = new Program(new PathOf(AT, pipe(new Call(AT, 0, List.of(), List.of()), field("b")), paths), List.of(new Function(AT, 0, 0, field("a"))));
    assertThat(outcome(call, object())).isEqualTo("results [[a, b]], answer true, steps 3, built 0, log []");
    // def g(c): c | .b; path(g(.a))
    Program closure = new Program(new PathOf(AT, new Call(AT, 0, List.of(field("a")), List.of()), paths), List.of(new Function(AT, 1, 0, pipe(new ParamCall(AT, 0), field("b")))));
    // The Call, the ParamCall and two keys; the optimised compile runs g's copy for .a, with no ParamCall.
    assertThat(outcomes(closure, object())).containsExactly("results [[a, b]], answer true, steps 4, built 0, log []", "results [[a, b]], answer true, steps 3, built 0, log []");
  }

  @Test
  void aTailJumpCarriesThePath() {
    // def f($n): if $n == 0 then .a else ($n - 1) as $m | .b | f($m) end; path(f(3))
    Node self = new If(AT, isZero(v(0)), field("a"), new Bind(AT, dec(v(0)), 1, pipe(field("b"), new Call(AT, 0, List.of(), List.of(v(1))))), TRUTH);
    Program selfJump = new Program(new PathOf(AT, new Call(AT, 0, List.of(), List.of(c(3L))), paths), List.of(new Function(AT, 0, 1, self)));
    assertThat(outcome(selfJump, object())).isEqualTo("results [[b, b, b, a]], answer true, steps 8, built 0, log []");
    // def f($n): if $n == 0 then .a else ($n - 1) as $m | g($m) end; def g($n): .b | f($n); path(f(2))
    Node f = new If(AT, isZero(v(0)), field("a"), new Bind(AT, dec(v(0)), 1, new Call(AT, 1, List.of(), List.of(v(1)))), TRUTH);
    Node g = pipe(field("b"), new Call(AT, 0, List.of(), List.of(v(0))));
    Program groupJump = new Program(new PathOf(AT, new Call(AT, 0, List.of(), List.of(c(2L))), paths), List.of(new Function(AT, 0, 1, f), new Function(AT, 0, 1, g)));
    assertThat(outcome(groupJump, object())).isEqualTo("results [[b, b, a]], answer true, steps 8, built 0, log []");
  }

  @Test
  void aModifyGetsRunsTheRhsAndSetsEachPath() {
    assertThat(outcome(modify(field("a"), inc()), object("a", 1L))).isEqualTo("results [{a=2}], answer true, steps 0, built 0, log [get [a], set [a] 2, end]");
  }

  @Test
  void theLhsAndTheRhsRunInTurn() {
    // [1, 2] | (.[] | debug("L")) |= (debug("R") | . + 1)
    Node update = modify(pipe(all(), paths.debug("L")), pipe(paths.debug("R"), inc()));
    assertThat(outcome(update, List.of(1L, 2L))).isEqualTo("results [[2, 3]], answer true, steps 2, built 0, log [L 1, get [0], R 1, set [0] 2, L 2, get [1], R 2, set [1] 3, end]");
  }

  @Test
  void anUntrackedLhsResultRaisesOnlyWhenItComes() {
    // (1 | empty) |= 1 gives its input.
    assertThat(outcome(modify(pipe(c(1L), nothing()), c(1L)), object("a", 1L))).isEqualTo("results [{a=1}], answer true, steps 0, built 0, log [end]");
    assertThat(outcome(modify(c(1L), c(2L)), object())).isEqualTo("results [], error invalid path of 1, steps 0, built 0, log []");
  }

  @Test
  void anEmptyRhsDeletesThePathAtTheEnd() {
    // {"a": 0, "b": 1} | .a |= empty
    assertThat(outcome(modify(field("a"), nothing()), object("a", 0L, "b", 1L))).isEqualTo("results [{b=1}], answer true, steps 0, built 0, log [get [a], delete [a], end]");
  }

  @Test
  void theFirstRhsResultWins() {
    assertThat(outcome(modify(field("a"), comma(c(1L), c(2L))), object("a", 0L))).isEqualTo("results [{a=1}], answer true, steps 0, built 0, log [get [a], set [a] 1, end]");
  }

  @Test
  void anAssignSetsEachPathToItsValue() {
    // 9 as $v | (.a, .b) = $v
    Node assign = new Bind(AT, c(9L), 0, new Update(AT, Update.Kind.ASSIGN, comma(field("a"), field("b")), v(0), paths));
    assertThat(outcome(assign, object("a", 0L))).isEqualTo("results [{a=9, b=9}], answer true, steps 1, built 0, log [set [a] 9, set [b] 9, end]");
    // .a = . reads the input once, before the lhs runs.
    Node input = new Update(AT, Update.Kind.ASSIGN, field("a"), new Identity(AT), paths);
    assertThat(outcome(input, object("a", 0L))).isEqualTo("results [{a={a=0}}], answer true, steps 0, built 0, log [set [a] {a=0}, end]");
  }

  /**
   * Every write of one run of an update carries the same owner, one that no other run carries: two runs of one update
   * and a run of a second update each have their own. The copy-only compile writes with no owner.
   */
  @Test
  void eachRunOfAnUpdateWritesWithItsOwnOwner() {
    // ({}, {}) | (.a, .b) |= 1, and then .c |= 1 on its result
    Node twice = pipe(comma(c(object()), c(object())), modify(comma(field("a"), field("b")), c(1L)));
    Node program = pipe(twice, modify(field("c"), c(1L)));
    for (CompileMode mode : CompileMode.values()) {
      paths.owners.clear();
      assertThat(ran(new Program(program, List.of()), mode, UNLIMITED, null)).as("the run under %s", mode).startsWith("results [{a=1, b=1, c=1}, {a=1, b=1, c=1}], answer true");
      List<Owner> o = paths.owners;
      assertThat(o).as("the owners of the sets and ends under %s", mode).hasSize(10);
      if (mode == CompileMode.COPY_ONLY) {
        assertThat(o).as("the owners under the copy-only compile").containsOnly(Owner.NONE);
        continue;
      }
      // The order: set a, set b, end of the first run; set c, end; set a, set b, end of the second run; set c, end.
      List<Owner> runs = List.of(o.get(0), o.get(3), o.get(5), o.get(8));
      assertThat(runs).as("each run's owner under %s", mode).doesNotHaveDuplicates().doesNotContainNull().doesNotContain(Owner.NONE);
      assertThat(List.of(o.get(1), o.get(2))).as("the owners of the first run's other writes under %s", mode).containsOnly(o.get(0));
      assertThat(o.get(4)).as("the owner of the first run of .c's end under %s", mode).isSameAs(o.get(3));
      assertThat(List.of(o.get(6), o.get(7))).as("the owners of the second run's other writes under %s", mode).containsOnly(o.get(5));
      assertThat(o.get(9)).as("the owner of the second run of .c's end under %s", mode).isSameAs(o.get(8));
    }
  }

  /**
   * The optimised compile walks a FIXED or WALK left side one level at a time: it enters each level it writes under,
   * top down and once per run, puts each new value into its level, keeps the paths whose right side gave nothing, and
   * ends with the deletes. Each level is entered only when a write reaches it.
   */
  @Test
  void aWalkEntersTheLevelsItWritesUnderOnceAndPutsEachValue() {
    // {"a": {"b": 1}} | .a.b |= . + 1
    assertThat(walked(new Program(modify(pipe(field("a"), field("b")), inc()), List.of()), object("a", object("b", 1L)))).isEqualTo("[enter {a={b=1}}, enter {b=1}, put a {b=1}, put b 2, end]");
    // [1, 2] | .[] |= . + 1
    assertThat(walked(new Program(modify(all(), inc()), List.of()), List.of(1L, 2L))).isEqualTo("[enter [1, 2], put 0 2, put 1 3, end]");
    // [[1], [2]] | .[][] |= . + 1
    assertThat(walked(new Program(modify(pipe(all(), all()), inc()), List.of()), List.of(List.of(1L), List.of(2L)))).isEqualTo("[enter [[1], [2]], enter [1], put 0 [1], put 0 2, enter [2], put 1 [2], put 0 3, end]");
  }

  @Test
  void aWalkKeepsTheEmptyRightSidesPathsAndDeletesThemAtTheEnd() {
    // {"a": 0, "b": 1} | .a |= empty: nothing is written, so nothing is entered.
    assertThat(walked(new Program(modify(field("a"), nothing()), List.of()), object("a", 0L, "b", 1L))).isEqualTo("[keep [a], end]");
    // [1, 2, 3] | .[] |= (if . == 2 then empty else . + 1 end)
    Node rhs = new If(AT, ListPaths.call("two", PathRule.NONE, in -> in.equals(2L)), nothing(), inc(), TRUTH);
    assertThat(walked(new Program(modify(all(), rhs), List.of()), List.of(1L, 2L, 3L))).isEqualTo("[enter [1, 2, 3], put 0 2, keep [1], put 2 4, end]");
  }

  @Test
  void aWalkThatBreaksOrFailsEndsWithNoCallAfterIt() {
    // label $l | .a |= break $l
    assertThat(walked(new Program(new Label(AT, 0, modify(field("a"), new Break(AT, 0))), List.of()), object("a", 1L))).isEqualTo("[]");
    // [1, 2] | .[] |= (if . == 2 then error("x") else . end)
    Node rhs = new If(AT, ListPaths.call("two", PathRule.NONE, in -> in.equals(2L)), raise("x"), new Identity(AT), TRUTH);
    assertThat(walked(new Program(modify(all(), rhs), List.of()), List.of(1L, 2L))).isEqualTo("[enter [1, 2], put 0 1]");
  }

  @Test
  void aWalkAssignsItsValueAtEachPath() {
    // 9 as $v | .[] = $v
    Node assign = new Bind(AT, c(9L), 0, new Update(AT, Update.Kind.ASSIGN, all(), v(0), paths));
    assertThat(walked(new Program(assign, List.of()), List.of(1L, 2L))).isEqualTo("[enter [1, 2], put 0 9, put 1 9, end]");
  }

  @Test
  void aWalkGuardRunsItsConditionOnTheLevelAndWalksOneBranch() {
    // [0, [1]] | (.[] | if type == "number" then empty else .[0] end) |= . + 1
    Node number = ListPaths.call("number", PathRule.NONE, in -> in instanceof Long);
    Node lhs = pipe(all(), new If(AT, number, nothing(), index(c(0L)), TRUTH));
    assertThat(walked(new Program(modify(lhs, inc()), List.of()), List.of(0L, List.of(1L)))).isEqualTo("[enter [0, [1]], enter [1], put 1 [1], put 0 2, end]");
  }

  @Test
  void aBreakAbandonsTheEdit() {
    // label $l | .a |= break $l
    assertThat(outcome(new Label(AT, 0, modify(field("a"), new Break(AT, 0))), object())).isEqualTo("results [], answer true, steps 0, built 0, log [get [a]]");
    // label $l | (.a, break $l, .b) |= 1
    Node lhs = comma(field("a"), comma(new Break(AT, 0), field("b")));
    assertThat(outcome(new Label(AT, 0, modify(lhs, c(1L))), object())).isEqualTo("results [], answer true, steps 1, built 0, log [get [a], set [a] 1]");
  }

  @Test
  void anErrorAbandonsTheEdit() {
    assertThat(outcome(modify(comma(field("a"), field("b")), raise("x")), object())).isEqualTo("results [], error x, steps 0, built 0, log [get [a]]");
  }

  @Test
  void anRhsErrorPassesTheLhssTryWrapped() {
    // (try (.a, .b) catch "caught") |= error("x")
    Node lhs = new Try(AT, comma(field("a"), field("b")), c("caught"));
    assertThat(outcome(modify(lhs, raise("x")), object())).isEqualTo("results [], error x, steps 0, built 0, log [get [a]]");
  }

  @Test
  void anRhsErrorStartsTheLhssNextAlternativeWithTheEditInUse() {
    // {"a":[1],"b":3,"c":5,"d":0} | (.a as $x ?// $y | if $x then (.b, .d) else .c end) |= (if . == 0 then error("e") else 7 end)
    Node lhs =
        new AltBind(
            AT,
            field("a"),
            0,
            List.of(new Alternative(new Bind(AT, v(0), 1, new Identity(AT)), List.of(1, Alternative.NULL)), new Alternative(new Bind(AT, v(0), 2, new Identity(AT)), List.of(Alternative.NULL, 2))),
            List.of(3, 4),
            new If(AT, v(3), comma(field("b"), field("d")), field("c"), TRUTH));
    Node rhs = new If(AT, isZero(new Identity(AT)), raise("e"), c(7L), TRUTH);
    Object in = object("a", List.of(1L), "b", 3L, "c", 5L, "d", 0L);
    assertThat(outcome(modify(lhs, rhs), in)).isEqualTo("results [{a=[1], b=7, c=7, d=0}], answer true, steps 2, built 0, log [get [b], set [b] 7, get [d], get [c], set [c] 7, end]");
  }

  @Test
  void anUpdateInsideAPathOfIsUntracked() {
    assertThat(pathOf(modify(field("a"), c(1L)), object())).isEqualTo("results [], error invalid path of {a=1}, steps 0, built 0, log [get [a], set [a] 1, end]");
  }

  /** {@code foreach .[] as $x (0; 1; each)}, its item in slot 1. */
  private static Node foreachItem(Node each) {
    return new Foreach(AT, c(0L), 0, new Bind(AT, all(), Tracking.ITEM, 1, pipe(new Advance(AT, 0, c(1L)), each)));
  }

  /** An Fn0 that raises its input, as {@code error} does. */
  private static Node error() {
    return ListPaths.call(
        "error",
        PathRule.NONE,
        in -> {
          throw new FilterException(in);
        });
  }

  /** {@code select(false)}. */
  private static Node selectFalse() {
    return new If(AT, c(false), new Identity(AT), nothing(), TRUTH);
  }

  @Test
  void anItemBoundOutsideANestedPathOfIsUntrackedThere() {
    // try path(foreach .[] as $x (0; 1; error(path($x)))) catch .
    Node outer = new Try(AT, new PathOf(AT, foreachItem(pipe(new PathOf(AT, v(1), paths), error())), paths), new Identity(AT));
    assertThat(outcome(outer, ITEMS)).isEqualTo("results [invalid path of [5]], answer true, steps 1, built 0, log []");
    // try (foreach .[] as $x (0; 1; error(path($x)))) catch .: with no path variant around it, the item has no path.
    Node alone = new Try(AT, foreachItem(pipe(new PathOf(AT, v(1), paths), error())), new Identity(AT));
    assertThat(outcome(alone, ITEMS)).isEqualTo("results [invalid path of [5]], answer true, steps 1, built 0, log []");
  }

  @Test
  void anItemBoundOutsideAnUpdateIsUntrackedInItsLhs() {
    // path(foreach .[] as $x (.; .; try ($x |= 1) catch "E")): the lhs raises before the edit reads a path, and the
    // outer PathOf raises on the handler's untracked result.
    Node each = new Foreach(AT, new Identity(AT), 0, new Bind(AT, all(), Tracking.ITEM, 1, pipe(new Advance(AT, 0, new Identity(AT)), new Try(AT, modify(v(1), c(1L)), c("E")))));
    assertThat(pathOf(each, ITEMS)).isEqualTo("results [], error invalid path of E, steps 1, built 0, log []");
  }

  @Test
  void anItemInAClosureArgumentOfACallIsUntracked() {
    // def r(g): path(g), (select(false) | r(g)); path(foreach .[] as $x (0; 1; r($x)))
    Node r = comma(new PathOf(AT, new ParamCall(AT, 0), paths), pipe(selectFalse(), new Call(AT, 0, List.of(new ParamCall(AT, 0)), List.of())));
    Program inner = new Program(new PathOf(AT, foreachItem(new Call(AT, 0, List.of(v(1)), List.of())), paths), List.of(new Function(AT, 1, 0, r)));
    // The conservative compile ticks for the item's key, the Call and the ParamCall; the optimised one runs r's copy,
    // which takes $x as a value parameter, with no ParamCall.
    assertThat(outcomes(inner, ITEMS)).containsExactly("results [], error invalid path of [5], steps 3, built 0, log []", "results [], error invalid path of [5], steps 2, built 0, log []");
    // def r(g): g, (select(false) | r(g)); [path(foreach .[] as $x (0; 1; r($x)))], where the reference gives [[0],[1]].
    Node passes = comma(new ParamCall(AT, 0), pipe(selectFalse(), new Call(AT, 0, List.of(new ParamCall(AT, 0)), List.of())));
    Program outer = new Program(new PathOf(AT, foreachItem(new Call(AT, 0, List.of(v(1)), List.of())), paths), List.of(new Function(AT, 1, 0, passes)));
    assertThat(outcomes(outer, ITEMS)).containsExactly("results [], error invalid path of [5], steps 3, built 0, log []", "results [], error invalid path of [5], steps 2, built 0, log []");
  }

  @Test
  void anItemALiftedFunctionCapturesIsUntrackedInItsBody() {
    // [path(foreach .[] as $x (0; 1; def r: $x, (select(false) | r); r))], where the reference gives [[0],[1]]. The
    // front end passes the captured $x as r's value parameter.
    Node r = comma(v(0), pipe(selectFalse(), new Call(AT, 0, List.of(), List.of(v(0)))));
    Program program = new Program(new PathOf(AT, foreachItem(new Call(AT, 0, List.of(), List.of(v(1)))), paths), List.of(new Function(AT, 0, 1, r)));
    assertThat(outcome(program, ITEMS)).isEqualTo("results [], error invalid path of [5], steps 2, built 0, log []");
  }
}
