package dev.rail8.jq.query.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.query.ir.Call;
import dev.rail8.jq.query.ir.Comma;
import dev.rail8.jq.query.ir.Const;
import dev.rail8.jq.query.ir.Facts;
import dev.rail8.jq.query.ir.Function;
import dev.rail8.jq.query.ir.If;
import dev.rail8.jq.query.ir.Intrinsic;
import dev.rail8.jq.query.ir.Node;
import dev.rail8.jq.query.ir.Operation;
import dev.rail8.jq.query.ir.ParamCall;
import dev.rail8.jq.query.ir.PathRule;
import dev.rail8.jq.query.ir.Pipe;
import dev.rail8.jq.query.ir.Program;
import dev.rail8.jq.query.ir.Source;
import dev.rail8.jq.query.run.Fn0;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * May read input (ADR-0007, "May read input" in its amendments) over hand-built programs: a read spreads from the
 * Intrinsic whose operation reads to the nodes around it, to the Calls of a function whose body reads, and to the
 * ParamCalls of a closure parameter some call site passes a closure that reads; a Call does not run its closures.
 */
class MayReadAnalysisTest {
  private static final Source AT = new Source(0, 1);

  /** An operation of one result that reads input when {@code reads} holds. */
  private static Intrinsic op(boolean reads) {
    return new Intrinsic(AT, new Operation(reads ? "reads" : "pure", (Fn0) (state, in) -> in, new Facts(PathRule.NONE, reads, true)), List.of());
  }

  private static Node c() {
    return new Const(AT, 1);
  }

  private static Call call(int fn, Node... closures) {
    return new Call(AT, fn, List.of(closures), List.of());
  }

  /** The facts of {@code main} with {@code functions}. */
  private record Analysed(Numbering numbering, boolean[][] reads) {
    static Analysed of(Node main, Function... functions) {
      Numbering numbering = Numbering.of(new Program(main, List.of(functions)));
      return new Analysed(numbering, MayReadAnalysis.of(numbering));
    }

    boolean of(int body, Node node) {
      return reads[body + 1][numbering.id(node)];
    }
  }

  /** A program with no operation that reads has no fact table: nothing in it may read. */
  @Test
  void nothingReadsWithoutAnOperationThatReads() {
    assertThat(Analysed.of(new Pipe(AT, op(false), call(0)), new Function(AT, 0, 0, op(false))).reads()).isNull();
  }

  /** A read spreads to the nodes around it and to no sibling. */
  @Test
  void aReadSpreadsToItsAncestors() {
    Node read = op(true);
    Node sibling = op(false);
    Node pipe = new Pipe(AT, read, sibling);
    Node other = op(false);
    Node main = new Comma(AT, pipe, other);
    Analysed a = Analysed.of(main);

    assertThat(List.of(a.of(-1, read), a.of(-1, pipe), a.of(-1, main))).containsOnly(true);
    assertThat(List.of(a.of(-1, sibling), a.of(-1, other))).containsOnly(false);
  }

  /** A Call reads when its callee's body does, a recursive group as a whole; a function that reads nothing does not. */
  @Test
  void aCallReadsWhenItsCalleeDoes() {
    Node readsDirectly = call(1);
    Node throughGroup = call(0);
    Node clean = call(2);
    Analysed a =
        Analysed.of(
            new Comma(AT, readsDirectly, new Comma(AT, throughGroup, clean)),
            new Function(AT, 0, 0, call(1)),
            new Function(AT, 0, 0, new If(AT, c(), op(true), call(0), v -> true)),
            new Function(AT, 0, 0, new Pipe(AT, op(false), call(2))));

    assertThat(List.of(a.of(-1, readsDirectly), a.of(-1, throughGroup))).containsOnly(true);
    assertThat(a.of(-1, clean)).isFalse();
    assertThat(List.of(a.of(0, a.numbering().nodes(0).getFirst()), a.of(1, a.numbering().nodes(1).getFirst()))).containsOnly(true);
    assertThat(a.of(2, a.numbering().nodes(2).getFirst())).isFalse();
  }

  /**
   * A ParamCall reads when some call site passes a closure that reads for its parameter, whatever the other call sites
   * pass; a parameter only ever passed closures that read nothing does not.
   */
  @Test
  void aParamCallReadsWhenSomeCallSitePassesARead() {
    Node param = new ParamCall(AT, 0);
    Node cleanParam = new ParamCall(AT, 0);
    Node passesRead = call(0, op(true));
    Node passesClean = call(0, op(false));
    Node other = call(1, op(false));
    Analysed a = Analysed.of(new Comma(AT, passesRead, new Comma(AT, passesClean, other)), new Function(AT, 1, 0, param), new Function(AT, 1, 0, cleanParam));

    assertThat(List.of(a.of(0, param), a.of(-1, passesRead), a.of(-1, passesClean))).containsOnly(true);
    assertThat(List.of(a.of(1, cleanParam), a.of(-1, other))).containsOnly(false);
  }

  /** A Call does not run its closures: one that reads makes the Call read only when the callee runs it. */
  @Test
  void aCallDoesNotRunItsClosures() {
    Node closure = op(true);
    Node ignores = call(0, closure);
    Analysed a = Analysed.of(ignores, new Function(AT, 1, 0, op(false)));

    assertThat(a.of(-1, closure)).isTrue();
    assertThat(a.of(-1, ignores)).isFalse();
  }

  /** A ParamCall passed on as a closure argument passes its parameter's read on to the callee's parameter. */
  @Test
  void aParamCallPassedOnPassesItsRead() {
    Node inner = new ParamCall(AT, 0);
    Node passedOn = new ParamCall(AT, 0);
    Node forward = call(1, passedOn);
    Node outer = call(0, op(true));
    Analysed a = Analysed.of(outer, new Function(AT, 1, 0, forward), new Function(AT, 1, 0, inner));

    assertThat(List.of(a.of(1, inner), a.of(0, passedOn), a.of(0, forward), a.of(-1, outer))).containsOnly(true);
  }
}
