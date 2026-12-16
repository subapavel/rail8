package dev.rail8.jq.query.analysis;

import static dev.rail8.jq.query.analysis.Shape.FIXED;
import static dev.rail8.jq.query.analysis.Shape.TRACKED;
import static dev.rail8.jq.query.analysis.Shape.WALK;
import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.query.ir.Bind;
import dev.rail8.jq.query.ir.Break;
import dev.rail8.jq.query.ir.Call;
import dev.rail8.jq.query.ir.Binds;
import dev.rail8.jq.query.ir.Comma;
import dev.rail8.jq.query.ir.Const;
import dev.rail8.jq.query.ir.Function;
import dev.rail8.jq.query.ir.Identity;
import dev.rail8.jq.query.ir.If;
import dev.rail8.jq.query.ir.Intrinsic;
import dev.rail8.jq.query.ir.Node;
import dev.rail8.jq.query.ir.Operation;
import dev.rail8.jq.query.ir.PathOf;
import dev.rail8.jq.query.ir.PathRule;
import dev.rail8.jq.query.ir.Pipe;
import dev.rail8.jq.query.ir.Program;
import dev.rail8.jq.query.ir.Source;
import dev.rail8.jq.query.ir.Tracking;
import dev.rail8.jq.query.ir.Update;
import dev.rail8.jq.query.ir.Var;
import dev.rail8.jq.query.run.FilterException;
import dev.rail8.jq.query.run.Fn0;
import dev.rail8.jq.query.run.Fn1;
import dev.rail8.jq.query.run.Fn2;
import dev.rail8.jq.query.run.InertPaths;
import dev.rail8.jq.query.run.Many;
import dev.rail8.jq.query.run.PathFormat;
import dev.rail8.jq.query.run.PathStep;
import dev.rail8.jq.query.run.RunState;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The path-shape analysis at query-core's own seam, over hand-built programs: one case per rule of a step, a chain, a
 * key and a guard, the rules of reading input and of fused steps, the 10 000-step rule, the conservative facts, and a
 * body that holds no Update or PathOf. The analysis reads node kinds, operation facts, the steps a fused step stands
 * for and the cardinality and may-read facts only, so the operations here never run.
 */
class ShapeAnalysisTest {
  private static final Source AT = new Source(0, 1);

  private static final PathFormat PATHS = new InertPaths();

  /** An operation of path rule {@code rule} of one result, with {@code args}. */
  private static Intrinsic op(PathRule rule, Node... args) {
    Operation op =
        switch (args.length) {
          case 0 -> new Operation("step", (Fn0) (state, in) -> in, new dev.rail8.jq.query.ir.Facts(rule, true, false, true, false, true));
          case 1 -> new Operation("step", (Fn1) (state, in, a) -> in, new dev.rail8.jq.query.ir.Facts(rule, true, false, true, false, true));
          default -> new Operation("step", (Fn2) (state, in, a, b) -> in, new dev.rail8.jq.query.ir.Facts(rule, true, false, true, false, true));
        };
    return new Intrinsic(AT, op, List.of(args));
  }

  /** An iterate step: path rule ALL, the Many form. */
  private static Intrinsic all() {
    Many many =
        new Many() {
          @Override
          public long first(RunState state, Object in, Object[] args) {
            return END;
          }

          @Override
          public long next(RunState state, Object in, Object[] args, long cursor) {
            return END;
          }

          @Override
          public Object value(RunState state, Object in, Object[] args, long cursor) {
            return in;
          }
        };
    return new Intrinsic(AT, new Operation("all", many, new dev.rail8.jq.query.ir.Facts(PathRule.ALL, true, false, true, false, true)), List.of());
  }

  private static Intrinsic key() {
    return op(PathRule.KEY);
  }

  /** An operation of one result that reads input, as {@code input} does. */
  private static Intrinsic reads() {
    return new Intrinsic(AT, new Operation("reads", (Fn0) (state, in) -> in, new dev.rail8.jq.query.ir.Facts(PathRule.NONE, false, true, true, false, true)), List.of());
  }

  /** A KEY step that stands for {@code steps} steps fused into one. */
  private static Intrinsic fused(int steps) {
    return new Intrinsic(AT, new Operation("fused", new Fused(steps), new dev.rail8.jq.query.ir.Facts(PathRule.KEY, true, false, true, false, true)), List.of());
  }

  /** A run of steps fused into one operation, as the resolver fuses a long run of constant steps. */
  private record Fused(int steps) implements Fn0, PathStep {
    @Override
    public Object apply(RunState state, Object in) {
      return in;
    }

    @Override
    public FilterException untracked(RunState s, Object in, Object key, Object end) {
      throw new UnsupportedOperationException();
    }
  }

  /** A guard: an If of the condition {@code cond} and the branches {@code then} and {@code otherwise}. */
  private static If guard(Node cond, Node then, Node otherwise) {
    return new If(AT, cond, then, otherwise, v -> true);
  }

  /** A chain of no result: a Bind of a Break around a KEY step. */
  private static Node never() {
    return new Bind(AT, new Break(AT, 7), 0, key());
  }

  private static Identity id() {
    return new Identity(AT);
  }

  private static Const c() {
    return new Const(AT, 1);
  }

  private static Var v(int slot) {
    return new Var(AT, slot);
  }

  private static Pipe pipe(Node left, Node right) {
    return new Pipe(AT, left, right);
  }

  private static Node update(Node lhs) {
    return new Update(AT, Update.Kind.MODIFY, lhs, id(), PATHS);
  }

  /** {@code nodes} piped as a balanced tree, as the resolver pipes a long chain. */
  private static Node balanced(List<Node> nodes, int from, int to) {
    if (to - from == 1) {
      return nodes.get(from);
    }
    int mid = from + (to - from + 1) / 2;
    return pipe(balanced(nodes, from, mid), balanced(nodes, mid, to));
  }

  /** {@code n} KEY steps, piped as a balanced tree. */
  private static Node keys(int n) {
    List<Node> steps = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      steps.add(key());
    }
    return balanced(steps, 0, n);
  }

  /** {@code n} iterate steps, piped as a balanced tree. */
  private static Node iterates(int n) {
    List<Node> steps = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      steps.add(all());
    }
    return balanced(steps, 0, n);
  }

  /** A program analysed in {@code optimised} or conservative facts. */
  private record Analysed(Numbering numbering, Facts facts) {
    static Analysed of(boolean optimised, Node main, Function... functions) {
      Program program = new Program(main, List.of(functions));
      Numbering numbering = Numbering.of(program);
      return new Analysed(numbering, optimised ? Facts.optimised(numbering, CallGraph.of(program, numbering)) : Facts.conservative(numbering));
    }

    Shape of(int body, Node node) {
      return facts.shape(body, numbering.id(node));
    }
  }

  /** Each case's left side, built fresh per run, and the shape of an Update of it. */
  static Stream<Arguments> rules() {
    return Stream.of(
        // Steps.
        Arguments.argumentSet("the empty chain is FIXED", (Supplier<Node>) () -> id(), FIXED),
        Arguments.argumentSet("a KEY step is FIXED", (Supplier<Node>) () -> key(), FIXED),
        Arguments.argumentSet("an INDEX step by a Const is FIXED", (Supplier<Node>) () -> op(PathRule.INDEX, c()), FIXED),
        Arguments.argumentSet("an INDEX step by a Var is WALK", (Supplier<Node>) () -> new Bind(AT, c(), 0, op(PathRule.INDEX, v(0))), WALK),
        Arguments.argumentSet("an INDEX step by a Var bound outside the chain is WALK", (Supplier<Node>) () -> op(PathRule.INDEX, v(9)), WALK),
        Arguments.argumentSet("a KEY step by a Var bound outside the chain is WALK", (Supplier<Node>) () -> op(PathRule.KEY, v(9)), WALK),
        Arguments.argumentSet("an INDEX step by its input is TRACKED", (Supplier<Node>) () -> op(PathRule.INDEX, id()), TRACKED),
        Arguments.argumentSet("a DYNAMIC step by a Const is WALK", (Supplier<Node>) () -> op(PathRule.DYNAMIC, c()), WALK),
        Arguments.argumentSet("a DYNAMIC step by a Var is WALK", (Supplier<Node>) () -> new Bind(AT, c(), 0, op(PathRule.DYNAMIC, v(0))), WALK),
        Arguments.argumentSet("a DYNAMIC step by its input is TRACKED", (Supplier<Node>) () -> op(PathRule.DYNAMIC, id()), TRACKED),
        Arguments.argumentSet("an ALL step is WALK", (Supplier<Node>) () -> all(), WALK),
        Arguments.argumentSet("a SLICE step is TRACKED", (Supplier<Node>) () -> op(PathRule.SLICE, c(), c()), TRACKED),
        Arguments.argumentSet("a KEY_LIST step is TRACKED", (Supplier<Node>) () -> op(PathRule.KEY_LIST, c()), TRACKED),
        Arguments.argumentSet("a SAME operation is TRACKED", (Supplier<Node>) () -> op(PathRule.SAME), TRACKED),
        Arguments.argumentSet("a NONE operation is TRACKED", (Supplier<Node>) () -> op(PathRule.NONE), TRACKED),
        Arguments.argumentSet("a Const is TRACKED", (Supplier<Node>) () -> c(), TRACKED),
        // Chains.
        Arguments.argumentSet("a Pipe of FIXED chains is FIXED", (Supplier<Node>) () -> pipe(key(), pipe(id(), op(PathRule.INDEX, c()))), FIXED),
        Arguments.argumentSet("a Pipe of a FIXED and a WALK chain is WALK", (Supplier<Node>) () -> pipe(all(), key()), WALK),
        Arguments.argumentSet("a Pipe of a chain and no chain is TRACKED", (Supplier<Node>) () -> pipe(key(), new Comma(AT, key(), id())), TRACKED),
        Arguments.argumentSet("a Pipe of no chain and a chain is TRACKED", (Supplier<Node>) () -> pipe(new Comma(AT, key(), id()), key()), TRACKED),
        // Keys.
        Arguments.argumentSet("a Bind of a key is WALK", (Supplier<Node>) () -> new Bind(AT, pipe(v(9), key()), 0, pipe(key(), op(PathRule.DYNAMIC, v(0)))), WALK),
        Arguments.argumentSet("a Bind around a FIXED chain is WALK", (Supplier<Node>) () -> new Bind(AT, c(), 0, key()), WALK),
        Arguments.argumentSet("a Bind of a value that reads . is TRACKED", (Supplier<Node>) () -> new Bind(AT, pipe(key(), v(9)), 0, op(PathRule.DYNAMIC, v(0))), TRACKED),
        Arguments.argumentSet("a Bind of the input is TRACKED", (Supplier<Node>) () -> new Bind(AT, id(), 0, op(PathRule.DYNAMIC, v(0))), TRACKED),
        Arguments.argumentSet("a Bind of a MANY value is TRACKED", (Supplier<Node>) () -> new Bind(AT, pipe(v(9), all()), 0, op(PathRule.DYNAMIC, v(0))), TRACKED),
        Arguments.argumentSet(
            "a Bind of a key of PATH tracking is TRACKED", (Supplier<Node>) () -> new Bind(AT, c(), Tracking.PATH, 0, op(PathRule.DYNAMIC, v(0))), TRACKED),
        Arguments.argumentSet("a Bind of a key over no chain is TRACKED", (Supplier<Node>) () -> new Bind(AT, c(), 0, v(0)), TRACKED),
        Arguments.argumentSet(
            "a Binds of keys is WALK", (Supplier<Node>) () -> new Binds(AT, List.of(c(), v(0)), List.of(0, 1), pipe(op(PathRule.DYNAMIC, v(0)), op(PathRule.DYNAMIC, v(1)))), WALK),
        Arguments.argumentSet(
            "a Binds with a value that reads . is TRACKED",
            (Supplier<Node>) () -> new Binds(AT, List.of(c(), key()), List.of(0, 1), op(PathRule.DYNAMIC, v(1))),
            TRACKED),
        Arguments.argumentSet(
            "a Binds with a value of ITEM tracking is TRACKED",
            (Supplier<Node>) () -> new Binds(AT, List.of(c(), c()), List.of(Tracking.VALUE, Tracking.ITEM), List.of(0, 1), op(PathRule.DYNAMIC, v(1))),
            TRACKED),
        Arguments.argumentSet(
            "a Binds of keys over no chain is TRACKED", (Supplier<Node>) () -> new Binds(AT, List.of(c(), c()), List.of(0, 1), new Comma(AT, id(), id())), TRACKED),
        // Guards.
        Arguments.argumentSet("a guard of a chain and a NONE operation is WALK", (Supplier<Node>) () -> guard(key(), id(), op(PathRule.NONE)), WALK),
        Arguments.argumentSet("a guard of FIXED chains is WALK", (Supplier<Node>) () -> guard(c(), key(), op(PathRule.INDEX, c())), WALK),
        Arguments.argumentSet("a guard in a chain is WALK", (Supplier<Node>) () -> pipe(all(), pipe(guard(key(), id(), op(PathRule.NONE)), key())), WALK),
        Arguments.argumentSet("a guard of many results is TRACKED", (Supplier<Node>) () -> guard(c(), all(), op(PathRule.NONE)), TRACKED),
        Arguments.argumentSet("a guard whose condition has many results is TRACKED", (Supplier<Node>) () -> guard(all(), never(), never()), TRACKED),
        Arguments.argumentSet("a guard with a then branch that is no chain is TRACKED", (Supplier<Node>) () -> guard(c(), c(), id()), TRACKED),
        Arguments.argumentSet("a guard with an else branch that is no chain is TRACKED", (Supplier<Node>) () -> guard(c(), id(), op(PathRule.SAME)), TRACKED),
        // Reading input: the left side of `.[input] |= f`, and a guard whose condition reads.
        Arguments.argumentSet("a Bind of a key that reads input is TRACKED", (Supplier<Node>) () -> new Bind(AT, pipe(c(), reads()), 0, op(PathRule.DYNAMIC, v(0))), TRACKED),
        Arguments.argumentSet("a guard whose condition reads input is TRACKED", (Supplier<Node>) () -> guard(pipe(c(), reads()), id(), op(PathRule.NONE)), TRACKED),
        // Fused steps.
        Arguments.argumentSet("a step that stands for one is FIXED", (Supplier<Node>) () -> fused(1), FIXED),
        Arguments.argumentSet("a step that stands for 513 is TRACKED", (Supplier<Node>) () -> fused(513), TRACKED),
        // Nested Updates and PathOfs are no steps.
        Arguments.argumentSet("an Update is TRACKED", (Supplier<Node>) () -> update(key()), TRACKED),
        Arguments.argumentSet("a PathOf is TRACKED", (Supplier<Node>) () -> new PathOf(AT, key(), PATHS), TRACKED));
  }

  /** The optimised facts give an Update of each case's left side the case's shape. */
  @ParameterizedTest(name = "{argumentSetName}")
  @MethodSource("rules")
  void shapeRules(Supplier<Node> lhs, Shape expected) {
    Node update = update(lhs.get());
    Analysed a = Analysed.of(true, new Bind(AT, c(), 9, update));

    assertThat(a.of(-1, update)).isEqualTo(expected);
  }

  /** A PathOf's body has the shape an Update's left side would. */
  @Test
  void aPathOfHasItsBodysShape() {
    Node fixed = new PathOf(AT, pipe(key(), op(PathRule.INDEX, c())), PATHS);
    Node walk = new PathOf(AT, pipe(key(), all()), PATHS);
    Node tracked = new PathOf(AT, op(PathRule.SLICE, c(), c()), PATHS);
    Analysed a = Analysed.of(true, new Comma(AT, fixed, new Comma(AT, walk, tracked)));

    assertThat(List.of(a.of(-1, fixed), a.of(-1, walk), a.of(-1, tracked))).containsExactly(FIXED, WALK, TRACKED);
  }

  /** A chain of 9 999 steps is WALK; one of 10 000 or 10 001 is TRACKED, so the format's path depth limits run in TRACKED. */
  @Test
  void aChainOfTenThousandStepsIsTracked() {
    Node under = update(iterates(9_999));
    Node at = update(iterates(10_000));
    Node over = new PathOf(AT, iterates(10_001), PATHS);
    Analysed a = Analysed.of(true, new Comma(AT, under, new Comma(AT, at, over)));

    assertThat(List.of(a.of(-1, under), a.of(-1, at), a.of(-1, over))).containsExactly(WALK, TRACKED, TRACKED);
  }

  /** A guard has the steps of its longer branch, so a branch of 10 000 steps makes it TRACKED. */
  @Test
  void aGuardHasTheStepsOfItsLongerBranch() {
    Node under = update(guard(c(), keys(9_999), id()));
    Node at = update(guard(c(), id(), keys(10_000)));
    Analysed a = Analysed.of(true, new Comma(AT, under, at));

    assertThat(List.of(a.of(-1, under), a.of(-1, at))).containsExactly(WALK, TRACKED);
  }

  /** A key that reads input through a function it calls makes its Update TRACKED, in the main tree and in a function. */
  @Test
  void aKeyThatCallsAReadIsTracked() {
    Node inMain = update(new Bind(AT, pipe(c(), new Call(AT, 0, List.of(), List.of())), 0, op(PathRule.DYNAMIC, v(0))));
    Node inFunction = update(new Bind(AT, pipe(c(), new Call(AT, 0, List.of(), List.of())), 0, op(PathRule.DYNAMIC, v(0))));
    Node clean = update(new Bind(AT, pipe(c(), new Call(AT, 1, List.of(), List.of())), 0, op(PathRule.DYNAMIC, v(0))));
    Analysed a =
        Analysed.of(true, new Comma(AT, inMain, clean), new Function(AT, 0, 0, pipe(c(), reads())), new Function(AT, 0, 0, key()), new Function(AT, 0, 0, inFunction));

    assertThat(List.of(a.of(-1, inMain), a.of(2, inFunction), a.of(-1, clean))).containsExactly(TRACKED, TRACKED, WALK);
  }

  /** Each function's Updates are shaped in its own body. */
  @Test
  void aFunctionsUpdatesAreShapedInItsBody() {
    Node fixed = update(key());
    Node walk = update(all());
    Analysed a = Analysed.of(true, update(key()), new Function(AT, 0, 0, fixed), new Function(AT, 0, 0, walk));

    assertThat(List.of(a.of(0, fixed), a.of(1, walk))).containsExactly(FIXED, WALK);
  }

  /**
   * The conservative facts make every Update and PathOf TRACKED; every other node, and every node of a body that holds
   * neither, has no shape.
   */
  @Test
  void conservativeShapesAreTracked() {
    Node lhs = key();
    Node fixed = update(lhs);
    Node walk = new PathOf(AT, all(), PATHS);
    Node other = key();
    Analysed optimised = Analysed.of(true, new Comma(AT, fixed, walk), new Function(AT, 0, 0, other));
    Analysed conservative = Analysed.of(false, new Comma(AT, fixed, walk), new Function(AT, 0, 0, other));

    assertThat(List.of(optimised.of(-1, fixed), optimised.of(-1, walk))).containsExactly(FIXED, WALK);
    assertThat(List.of(conservative.of(-1, fixed), conservative.of(-1, walk))).containsExactly(TRACKED, TRACKED);
    for (Analysed a : List.of(optimised, conservative)) {
      assertThat(a.of(-1, lhs)).isNull();
      assertThat(a.of(0, other)).isNull();
    }
  }

  /**
   * The analysis is linear in the program: a left side of 200 000 iterate steps, piped as one long left-nested chain,
   * reads each node once and takes no recursion, so it ends on any stack.
   */
  @Test
  void aLongChainIsReadWithoutRecursion() {
    Node chain = all();
    for (int i = 1; i < 200_000; i++) {
      chain = pipe(chain, all());
    }
    Analysed a = Analysed.of(true, update(chain));

    assertThat(a.of(-1, a.numbering.nodes(-1).getFirst())).isEqualTo(TRACKED);
  }
}
