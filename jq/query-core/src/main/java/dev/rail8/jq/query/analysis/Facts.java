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

  /** The in-place licences: each node's licence and activation, and where a loop's main walk escaped. */
  private final LicenceAnalysis.Tables licences;

  private Facts(Cardinality[][] cardinality, boolean[][] breaks, Shape[][] shapes, LicenceAnalysis.Tables licences) {
    this.cardinality = cardinality;
    this.breaks = breaks;
    this.shapes = shapes;
    this.licences = licences;
  }

  /** The facts the analyses prove for the program {@code numbering} numbers, whose recursive groups {@code graph} gives. */
  public static Facts optimised(Numbering numbering, CallGraph graph) {
    Cardinality[][] cardinality = CardinalityAnalysis.of(numbering, graph);
    Shape[][] shapes = ShapeAnalysis.of(numbering, cardinality);
    LicenceAnalysis.Tables licences = LicenceAnalysis.of(numbering, cardinality, shapes);
    Facts facts = new Facts(cardinality, BreakOutAnalysis.of(numbering, graph), shapes, licences);
    assert LicenceCheck.holds(numbering, facts, true);
    return facts;
  }

  /**
   * The safe value of every fact for the program {@code numbering} numbers: every node MANY and may break out, every
   * Update and PathOf TRACKED, and the licences of no dataflow: STRINGS sites in OWNS loops, OWN Updates and their
   * retires.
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
    Facts facts = new Facts(cardinality, breaks, ShapeAnalysis.conservative(numbering, cardinality.length), LicenceAnalysis.conservative(numbering));
    assert LicenceCheck.holds(numbering, facts, false);
    return facts;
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

  /** The in-place licence of node {@code id} of the body {@code body}, -1 for the main tree: NONE for a node that has none. */
  public Licence licence(int body, int id) {
    byte[] table = licences.licences() == null ? null : licences.licences()[body + 1];
    return table == null ? Licence.NONE : LicenceAnalysis.licence(table[id]);
  }

  /**
   * Whether node {@code id} of the body {@code body}, -1 for the main tree, is a SOLE MODIFY Update whose right side is
   * licensed on the old leaf.
   */
  public boolean rhsSole(int body, int id) {
    byte[] table = licences.licences() == null ? null : licences.licences()[body + 1];
    return table != null && (table[id] & LicenceAnalysis.RHS_SOLE) != 0;
  }

  /**
   * The freeze id of the OWNS Reduce or Foreach whose owner cell node {@code id} of the body {@code body}, -1 for the
   * main tree, uses, else -1: an OWNS loop's own id, and for an INHERITS Reduce the OWNS loop it shares.
   */
  public int activation(int body, int id) {
    int[] table = licences.activations() == null ? null : licences.activations()[body + 1];
    return table == null ? -1 : table[id];
  }

  /**
   * The first node at which the main walk of the loop {@code id} of the body {@code body}, -1 for the main tree,
   * escaped, else -1: its kind names the rule that refused the licence.
   */
  public int escape(int body, int id) {
    int[] table = licences.escapes() == null ? null : licences.escapes()[body + 1];
    return table == null ? -1 : table[id];
  }
}
