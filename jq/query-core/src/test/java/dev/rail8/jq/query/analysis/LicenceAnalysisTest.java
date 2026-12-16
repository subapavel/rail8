package dev.rail8.jq.query.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.query.ir.Advance;
import dev.rail8.jq.query.ir.Bind;
import dev.rail8.jq.query.ir.Const;
import dev.rail8.jq.query.ir.Facts;
import dev.rail8.jq.query.ir.Identity;
import dev.rail8.jq.query.ir.If;
import dev.rail8.jq.query.ir.Intrinsic;
import dev.rail8.jq.query.ir.Node;
import dev.rail8.jq.query.ir.Operation;
import dev.rail8.jq.query.ir.PathRule;
import dev.rail8.jq.query.ir.Pipe;
import dev.rail8.jq.query.ir.Program;
import dev.rail8.jq.query.ir.Reduce;
import dev.rail8.jq.query.ir.Source;
import dev.rail8.jq.query.ir.Tracking;
import dev.rail8.jq.query.ir.Var;
import dev.rail8.jq.query.run.CallForm;
import dev.rail8.jq.query.run.Fn0;
import dev.rail8.jq.query.run.Fn1;
import dev.rail8.jq.query.run.Fn2;
import dev.rail8.jq.query.run.FnN;
import dev.rail8.jq.query.run.InPlace;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.query.run.RunState;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * The licence analysis over hand-built programs with test operations: the three conditions on an operation that
 * forwards its input, and the analysis's cost on deep bodies.
 *
 * <p>Each program is {@code reduce <const> as $x (<const>; <update>)}: the update's input is the chain, and an in-place
 * site on it is SOLE only when the loop's main walk passes.
 */
class LicenceAnalysisTest {
  private static final Source AT = new Source(0, 1);

  /** The loop's state slot and its element's. */
  private static final int STATE = 0;

  private static final int X = 1;

  /** An in-place form that writes its input; its argument is the element. Its in-place form is its value form. */
  private interface WritesInput extends Fn1, InPlace {
    @Override
    default Object inPlace(RunState s, Owner o, int how, Object in, Object a, Object b) {
      return apply(s, in, a);
    }
  }

  /**
   * An in-place form that writes its argument 0 and reads nothing of its input, as {@code +} does. Its in-place form is
   * its value form.
   */
  private interface WritesArgument extends Fn2, InPlace {
    @Override
    default int target() {
      return 0;
    }

    @Override
    default Object inPlace(RunState s, Owner o, int how, Object in, Object a, Object b) {
      return apply(s, in, a, b);
    }
  }

  private static Intrinsic site() {
    WritesInput form = (state, in, a) -> in;
    return new Intrinsic(AT, new Operation("site", form, new Facts(PathRule.NONE, true, true, true, false, false)), List.of(new Var(AT, X)));
  }

  /** {@code $slot + <rest>} in place on {@code $slot}. */
  private static Intrinsic plus(int slot, Node rest) {
    WritesArgument form = (state, in, a, b) -> a;
    return new Intrinsic(AT, new Operation("plus", form, new Facts(PathRule.NONE, true, false, true, false, false)), List.of(new Var(AT, slot), rest));
  }

  /** An operation that forwards its input in {@code form}, with {@code args}; its facts keep everything they may. */
  private static Intrinsic forwards(CallForm form, boolean pure, Node... args) {
    return new Intrinsic(AT, new Operation("forwards", form, new Facts(PathRule.NONE, pure, true, true, true, false)), List.of(args));
  }

  private static Fn0 fn0() {
    return (state, in) -> in;
  }

  private static Fn1 fn1() {
    return (state, in, a) -> in;
  }

  private static FnN fnN() {
    return (state, in, args) -> in;
  }

  private static Const c() {
    return new Const(AT, 1);
  }

  /** {@code reduce <const> as $x (<const>; update)}. */
  private static Reduce loop(Node update) {
    return new Reduce(AT, c(), STATE, new Bind(AT, c(), Tracking.VALUE, X, new Advance(AT, STATE, update)));
  }

  /** The program of {@code main}, its numbering and its optimised facts, the licence check run on them. */
  private record Analysed(Numbering numbering, dev.rail8.jq.query.analysis.Facts facts) {
    static Analysed of(Node main) {
      Program program = new Program(main, List.of());
      Numbering numbering = Numbering.of(program);
      return new Analysed(numbering, dev.rail8.jq.query.analysis.Facts.optimised(numbering, CallGraph.of(program, numbering)));
    }

    String licence(Node node) {
      int id = numbering.id(node);
      Licence licence = facts.licence(-1, id);
      return licence == Licence.NONE || licence == Licence.OWNS || licence == Licence.OWN ? licence.name() : licence + "@" + facts.activation(-1, id);
    }

    int escape(Node loop) {
      return facts.escape(-1, numbering.id(loop));
    }
  }

  /** A forwarding Fn0 or Fn1 with no argument that is its input links the chain through: the site after it is SOLE. */
  @Test
  void aForwardingFormOfFixedArityLinks() {
    for (Intrinsic forwards : List.of(forwards(fn0(), true), forwards(fn1(), true, c()))) {
      Intrinsic site = site();
      Reduce loop = loop(new Pipe(AT, forwards, site));
      Analysed a = Analysed.of(loop);

      assertThat(a.escape(loop)).as("escape of %s", forwards.op().form()).isEqualTo(-1);
      assertThat(a.licence(site)).isEqualTo("SOLE@0");
    }
  }

  /** An FnN form is no link, whatever it forwards: the walk escapes at it and the site stays STRINGS. */
  @Test
  void aForwardingFnNFormIsNoLink() {
    Intrinsic forwards = forwards(fnN(), true, c());
    Intrinsic site = site();
    Reduce loop = loop(new Pipe(AT, forwards, site));
    Analysed a = Analysed.of(loop);

    assertThat(a.escape(loop)).isEqualTo(a.numbering().id(forwards));
    assertThat(a.licence(site)).isEqualTo("STRINGS@0");
  }

  /** An argument that is the operation's input, the chain, is no link: the operation may keep it. */
  @Test
  void aForwardingFormGivenTheChainAsAnArgumentIsNoLink() {
    Intrinsic forwards = forwards(fn1(), true, new Identity(AT));
    Intrinsic site = site();
    Reduce loop = loop(new Pipe(AT, forwards, site));
    Analysed a = Analysed.of(loop);

    assertThat(a.escape(loop)).isEqualTo(a.numbering().id(forwards));
    assertThat(a.licence(site)).isEqualTo("STRINGS@0");
  }

  /**
   * An impure forwarding operation on the chain links and retires the loop's licence; in a condition it is no COND, so
   * the walk escapes at the If.
   */
  @Test
  void anImpureForwardingFormRetiresOnTheChainAndEscapesInACondition() {
    Intrinsic linked = forwards(fn0(), false);
    Intrinsic site = site();
    Reduce onChain = loop(new Pipe(AT, linked, site));
    Analysed a = Analysed.of(onChain);

    assertThat(a.escape(onChain)).isEqualTo(-1);
    assertThat(List.of(a.licence(linked), a.licence(site))).containsExactly("RETIRES@0", "SOLE@0");

    Intrinsic condition = forwards(fn0(), false);
    Intrinsic guarded = site();
    If guard = new If(AT, condition, guarded, new Identity(AT), v -> true);
    Reduce inCondition = loop(guard);
    Analysed b = Analysed.of(inCondition);

    assertThat(b.escape(inCondition)).isEqualTo(b.numbering().id(guard));
    assertThat(b.licence(guarded)).isEqualTo("STRINGS@0");
  }

  /** Levels of each deep body, and the nodes the test asks of it. */
  private static final int DEPTH = 10_000;

  private static final int NODES = 100_000;

  /** The thread stack the analyses run on. */
  private static final long STACK = 256 * 1024;

  /**
   * Deep bodies of at least {@value #NODES} nodes nested {@value #DEPTH} levels deep are analysed on a thread of 256 KiB,
   * with the licence check, and the licence analysis visits at most four nodes for each node of the body: nothing in it
   * recurses or rescans. The bodies: Ifs nested in each other's then branch; a left-nested chain of moves in the Binds'
   * values, {@code ((. as $a | $a + $y) as $b | $b + $y) as $c | …}; Ifs nested in each other's condition.
   */
  @Test
  void deepBodiesTakeNoRecursionAndLinearVisits() throws InterruptedException {
    List<java.util.function.Function<List<Intrinsic>, Node>> bodies = List.of(LicenceAnalysisTest::nestedInBranches, LicenceAnalysisTest::chainOfMoves, LicenceAnalysisTest::nestedInConditions);
    for (var body : bodies) {
      List<Intrinsic> sites = new ArrayList<>();
      Reduce loop = loop(body.apply(sites));
      AtomicReference<Throwable> failure = new AtomicReference<>();
      AtomicReference<Analysed> analysed = new AtomicReference<>();
      AtomicReference<Long> visits = new AtomicReference<>();
      Thread thread = new Thread(null, () -> {
        try {
          Analysed a = Analysed.of(loop);
          Program program = new Program(loop, List.of());
          Cardinality[][] cardinality = CardinalityAnalysis.of(a.numbering(), CallGraph.of(program, a.numbering()));
          visits.set(LicenceAnalysis.of(a.numbering(), cardinality, ShapeAnalysis.of(a.numbering(), cardinality)).visits());
          analysed.set(a);
        } catch (Throwable t) {
          failure.set(t);
        }
      }, "256 KiB", STACK);
      thread.start();
      thread.join();
      if (failure.get() != null) {
        throw new AssertionError("analysing a deep body on a 256 KiB thread threw", failure.get());
      }
      Analysed a = analysed.get();
      int n = a.numbering().nodes(-1).size();
      assertThat(n).as("nodes of the body").isGreaterThanOrEqualTo(NODES);
      assertThat(visits.get()).as("visits over %s nodes", n).isLessThanOrEqualTo(4L * n);
      assertThat(a.escape(loop)).isEqualTo(-1);
      assertThat(sites.stream().map(a::licence).distinct()).containsExactly("SOLE@0");
    }
  }

  /** {@code if 1|f(1) then (if … then site else .|.|. end) else .|.|. end}: ten nodes a level. */
  private static Node nestedInBranches(List<Intrinsic> sites) {
    Intrinsic site = site();
    sites.add(site);
    Node node = site;
    for (int k = 0; k < DEPTH; k++) {
      Node cond = new Pipe(AT, c(), pure(c()));
      Node otherwise = new Pipe(AT, new Identity(AT), new Pipe(AT, new Identity(AT), new Identity(AT)));
      node = new If(AT, cond, node, otherwise, v -> true);
    }
    return node;
  }

  /** {@code (((. as $a | $a + $x) | .|.|.) as $b | $b + $x) | .|.|.) as $c | …}: ten nodes a level, each {@code +} a site. */
  private static Node chainOfMoves(List<Intrinsic> sites) {
    Node value = new Identity(AT);
    for (int k = 0; k < DEPTH; k++) {
      int slot = X + 1 + k;
      Intrinsic plus = plus(slot, new Var(AT, X));
      sites.add(plus);
      Node bind = new Bind(AT, value, Tracking.VALUE, slot, plus);
      value = new Pipe(AT, bind, new Pipe(AT, new Identity(AT), new Pipe(AT, new Identity(AT), new Identity(AT))));
    }
    return value;
  }

  /** {@code if (if (… ) then 1|1|1 else 1|1 end) then site else . end}: nine nodes a level. */
  private static Node nestedInConditions(List<Intrinsic> sites) {
    Node cond = new Identity(AT);
    for (int k = 0; k < DEPTH * 10 / 9; k++) {
      Node then = new Pipe(AT, c(), new Pipe(AT, c(), c()));
      Node otherwise = new Pipe(AT, c(), c());
      cond = new If(AT, cond, then, otherwise, v -> true);
    }
    Intrinsic site = site();
    sites.add(site);
    return new If(AT, cond, site, new Identity(AT), v -> true);
  }

  /** A pure operation that keeps nothing and raises nothing, of one argument. */
  private static Intrinsic pure(Node arg) {
    return new Intrinsic(AT, new Operation("pure", fn1(), new Facts(PathRule.NONE, true, false, false, false, false)), List.of(arg));
  }
}
