package dev.rail8.jq.query.compile;

import static dev.rail8.jq.query.compile.ListPaths.AT;
import static dev.rail8.jq.query.compile.ListPaths.all;
import static dev.rail8.jq.query.compile.ListPaths.field;
import static dev.rail8.jq.query.compile.ListPaths.index;
import static dev.rail8.jq.query.compile.ListPaths.nothing;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import dev.rail8.jq.query.analysis.Shape;
import dev.rail8.jq.query.ir.Bind;
import dev.rail8.jq.query.ir.Const;
import dev.rail8.jq.query.ir.Identity;
import dev.rail8.jq.query.ir.If;
import dev.rail8.jq.query.ir.Node;
import dev.rail8.jq.query.ir.PathRule;
import dev.rail8.jq.query.ir.Pipe;
import dev.rail8.jq.query.ir.Update;
import dev.rail8.jq.query.run.Truth;
import org.junit.jupiter.api.Test;

/**
 * The hidden cells an Update keeps in its frame, by its shape: a TRACKED update keeps one, its owner; a FIXED or WALK
 * one keeps its owner, its delete list, the original and the entered value of each step level, and a cursor for each
 * {@code .[]} level, both branches of a guard counted. The verifier refuses an update op whose count differs.
 */
class HiddenCellsTest {
  private static final Truth TRUTH = v -> v != null && v != Boolean.FALSE;

  private static Pipe pipe(Node left, Node right) {
    return new Pipe(AT, left, right);
  }

  @Test
  void aTrackedUpdateKeepsOnlyItsOwner() {
    assertThat(IrVerifier.hiddenCells(Shape.TRACKED, pipe(all(), field("a")))).isEqualTo(1);
  }

  @Test
  void aFixedOrWalkUpdateKeepsTwoCellsAStepLevelAndACursorAnIterate() {
    // .a.b: the owner, the delete list and two step levels.
    assertThat(IrVerifier.hiddenCells(Shape.FIXED, pipe(field("a"), field("b")))).as(".a.b").isEqualTo(6);
    // .items[].price, G5: two step levels and one .[] level with its cursor.
    assertThat(IrVerifier.hiddenCells(Shape.WALK, pipe(pipe(field("items"), all()), field("price")))).as(".items[].price").isEqualTo(9);
    // . |= f: no level at all.
    assertThat(IrVerifier.hiddenCells(Shape.FIXED, new Identity(AT))).as(".").isEqualTo(2);
    // 1 as $x | .[0]: a Bind's body holds the levels, its value none.
    assertThat(IrVerifier.hiddenCells(Shape.FIXED, new Bind(AT, new Const(AT, 1L), 0, index(new Const(AT, 0L))))).as("1 as $x | .[0]").isEqualTo(4);
  }

  @Test
  void aGuardCountsTheLevelsOfBothBranches() {
    // .[] | if c then .a.b else .c end: the condition holds no level; each branch keeps its own.
    Node c = ListPaths.call("c", PathRule.NONE, in -> true);
    Node guard = new If(AT, c, pipe(field("a"), field("b")), field("c"), TRUTH);
    assertThat(IrVerifier.hiddenCells(Shape.WALK, pipe(all(), guard))).as("both branches with levels").isEqualTo(2 + 3 + 4 + 2);
    // .[] | select(c): the empty branch holds none.
    Node select = new If(AT, c, new Identity(AT), nothing(), TRUTH);
    assertThat(IrVerifier.hiddenCells(Shape.WALK, pipe(all(), select))).as("a select").isEqualTo(2 + 3);
  }

  @Test
  void theVerifierRefusesAnUpdateOpWhoseCellsDoNotMatchItsShape() {
    Update g5 = new Update(AT, Update.Kind.MODIFY, pipe(pipe(field("items"), all()), field("price")), new Identity(AT), new ListPaths());
    IrVerifier.checkHiddenCells(g5, Shape.WALK, 9);
    assertThatIllegalStateException()
        .as("a WALK update with a TRACKED update's one cell")
        .isThrownBy(() -> IrVerifier.checkHiddenCells(g5, Shape.WALK, 1))
        .withMessage("the Update at bytes Source[start=0, end=1] keeps 1 hidden cells; its shape WALK needs 9");
    assertThatIllegalStateException().as("a TRACKED update with a WALK update's cells").isThrownBy(() -> IrVerifier.checkHiddenCells(g5, Shape.TRACKED, 9));
  }
}
