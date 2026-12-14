package dev.rail8.jq.query.analysis;

import java.util.Arrays;

/**
 * The facts of a compiled program: an immutable side table, each fact an array by freeze id per body. A body is
 * {@code -1} for the main tree and a function's place otherwise; a function's own value is its body root's, id 0. The
 * optimised compile analyses the program; the conservative compile keeps every fact at its safe value.
 */
public final class Facts {
  /** The cardinality of each node by body, the main tree's first and then each function's by place, and by freeze id. */
  private final Cardinality[][] cardinality;

  /** Whether each node may break out, by body as {@link #cardinality} and by freeze id. */
  private final boolean[][] breaks;

  /**
   * The path shape of each Update and PathOf, by body as {@link #cardinality} and by freeze id: null for every other
   * node, and a null body for a body that holds neither kind.
   */
  private final Shape[][] shapes;

  private Facts(Cardinality[][] cardinality, boolean[][] breaks, Shape[][] shapes) {
    this.cardinality = cardinality;
    this.breaks = breaks;
    this.shapes = shapes;
  }

  /** The facts the analyses prove for the program {@code numbering} numbers, whose recursive groups {@code graph} gives. */
  public static Facts optimised(Numbering numbering, CallGraph graph) {
    Cardinality[][] cardinality = CardinalityAnalysis.of(numbering, graph);
    return new Facts(cardinality, BreakOutAnalysis.of(numbering, graph), ShapeAnalysis.of(numbering, cardinality));
  }

  /**
   * The safe value of every fact for the program {@code numbering} numbers: every node MANY and may break out, every
   * Update and PathOf TRACKED.
   */
  public static Facts conservative(Numbering numbering) {
    Cardinality[][] cardinality = new Cardinality[numbering.functions() + 1][];
    boolean[][] breaks = new boolean[cardinality.length][];
    for (int body = 0; body < cardinality.length; body++) {
      cardinality[body] = new Cardinality[numbering.nodes(body - 1).size()];
      Arrays.fill(cardinality[body], Cardinality.MANY);
      breaks[body] = new boolean[cardinality[body].length];
      Arrays.fill(breaks[body], true);
    }
    return new Facts(cardinality, breaks, ShapeAnalysis.conservative(numbering, cardinality.length));
  }

  /**
   * The cardinality of node {@code id} of the body {@code function}, -1 for the main tree; never NEVER, which a fact
   * keeps as NONE.
   */
  public Cardinality cardinality(int function, int id) {
    return cardinality[function + 1][id];
  }

  /**
   * Whether node {@code id} of the body {@code body}, -1 for the main tree, may break out: whether a run of it may end by
   * a Break to a Label activation the run did not start.
   */
  public boolean mayBreakOut(int body, int id) {
    return breaks[body + 1][id];
  }

  /**
   * The path shape of the Update or PathOf {@code id} of the body {@code body}, -1 for the main tree: how its left side
   * or body finds its paths. Null for a node of any other kind.
   */
  public Shape shape(int body, int id) {
    Shape[] shapes = this.shapes[body + 1];
    return shapes == null ? null : shapes[id];
  }
}
