package dev.rail8.jq.query.analysis;

import dev.rail8.jq.query.ir.Bind;
import dev.rail8.jq.query.ir.Binds;
import dev.rail8.jq.query.ir.Break;
import dev.rail8.jq.query.ir.Call;
import dev.rail8.jq.query.ir.Const;
import dev.rail8.jq.query.ir.Identity;
import dev.rail8.jq.query.ir.Intrinsic;
import dev.rail8.jq.query.ir.Node;
import dev.rail8.jq.query.ir.ParamCall;
import dev.rail8.jq.query.ir.PathOf;
import dev.rail8.jq.query.ir.Pipe;
import dev.rail8.jq.query.ir.Tracking;
import dev.rail8.jq.query.ir.Update;
import dev.rail8.jq.query.ir.Var;
import java.util.List;

/**
 * The path shape of every Update's left side and every PathOf's body. A chain is the empty one ({@code .}), a step, a
 * Pipe of two chains, or a Bind or Binds whose values are keys and whose body is a chain; every other node is no chain.
 *
 * <ul>
 *   <li>A step is an Intrinsic whose operation's path rule is KEY, INDEX, DYNAMIC or ALL, with each argument a Const or a
 *       Var: a FIXED step when the rule is KEY or INDEX and each argument a Const, and a WALK step otherwise. SLICE,
 *       KEY_LIST, SAME and NONE make no step.
 *   <li>A key is a bound value of VALUE tracking that has at most one result and does not read {@code .}; its chain is
 *       WALK.
 *   <li>A chain is FIXED when all its steps are, and WALK otherwise. A chain of {@link #MAX_STEPS} steps or more, and
 *       every node that is no chain, is TRACKED.
 * </ul>
 *
 * <p>Only a body that holds an Update or a PathOf is read: each of its nodes once, in descending freeze id, so each part
 * comes before its node. The cardinality the keys need is the optimised compile's.
 */
final class ShapeAnalysis {
  /** The fewest steps of a chain that is TRACKED whatever its steps, so the format's path depth limits run in TRACKED only. */
  static final long MAX_STEPS = 10_000;

  /** The steps of a node that is no chain. */
  private static final long NO_CHAIN = -1;

  private final Numbering numbering;

  /** The cardinality of each node of the body being read, by freeze id. */
  private final Cardinality[] cardinality;

  /** Whether each node may read its input, {@code .}, by freeze id; only the nodes after the one being read are set. */
  private final boolean[] dot;

  /** The number of steps of each node's chain, up to {@link #MAX_STEPS}, or {@link #NO_CHAIN}, by freeze id. */
  private final long[] steps;

  /** Whether each chain has a step or key that is not FIXED's, by freeze id. */
  private final boolean[] walk;

  private ShapeAnalysis(Numbering numbering, Cardinality[] cardinality) {
    this.numbering = numbering;
    this.cardinality = cardinality;
    int size = cardinality.length;
    this.dot = new boolean[size];
    this.steps = new long[size];
    this.walk = new boolean[size];
  }

  /**
   * The shape of each Update and PathOf of the program {@code numbering} numbers, by body as {@code cardinality} is and
   * by freeze id: null for every other node, and a null body for a body that holds neither kind.
   */
  static Shape[][] of(Numbering numbering, Cardinality[][] cardinality) {
    Shape[][] shapes = new Shape[cardinality.length][];
    for (int body = 0; body < shapes.length; body++) {
      if (holdsPaths(numbering.nodes(body - 1))) {
        shapes[body] = new ShapeAnalysis(numbering, cardinality[body]).body(numbering.nodes(body - 1));
      }
    }
    return shapes;
  }

  /** {@link #of}'s table with TRACKED for every Update and PathOf, the safe value; it reads no fact. */
  static Shape[][] conservative(Numbering numbering, int bodies) {
    Shape[][] shapes = new Shape[bodies][];
    for (int body = 0; body < bodies; body++) {
      List<Node> nodes = numbering.nodes(body - 1);
      if (holdsPaths(nodes)) {
        shapes[body] = new Shape[nodes.size()];
        for (int id = 0; id < nodes.size(); id++) {
          if (nodes.get(id) instanceof Update || nodes.get(id) instanceof PathOf) {
            shapes[body][id] = Shape.TRACKED;
          }
        }
      }
    }
    return shapes;
  }

  private static boolean holdsPaths(List<Node> nodes) {
    for (Node node : nodes) {
      if (node instanceof Update || node instanceof PathOf) {
        return true;
      }
    }
    return false;
  }

  /** The shapes of the body {@code nodes}, by freeze id. */
  private Shape[] body(List<Node> nodes) {
    Shape[] shapes = new Shape[nodes.size()];
    for (int id = nodes.size() - 1; id >= 0; id--) {
      Node node = nodes.get(id);
      dot[id] = readsDot(node);
      steps[id] = NO_CHAIN;
      switch (node) {
        case Identity _ -> steps[id] = 0;
        case Intrinsic i -> step(id, i);
        case Pipe p -> pipe(id, id(p.left()), id(p.right()));
        case Bind b -> {
          if (b.tracking() == Tracking.VALUE && key(id(b.value()))) {
            bound(id, id(b.body()));
          }
        }
        case Binds b -> {
          boolean keys = true;
          for (int k = 0; k < b.values().size(); k++) {
            keys &= b.trackings().get(k) == Tracking.VALUE && key(id(b.values().get(k)));
          }
          if (keys) {
            bound(id, id(b.body()));
          }
        }
        case Update u -> shapes[id] = shape(id(u.lhs()));
        case PathOf p -> shapes[id] = shape(id(p.body()));
        default -> {
          // No chain.
        }
      }
    }
    return shapes;
  }

  /** The step, or no chain, of the Intrinsic {@code i} at {@code id}. */
  private void step(int id, Intrinsic i) {
    boolean constant = true;
    boolean atomic = true;
    for (Node arg : i.args()) {
      constant &= arg instanceof Const;
      atomic &= arg instanceof Const || arg instanceof Var;
    }
    switch (i.op().facts().path()) {
      case KEY, INDEX -> {
        if (atomic) {
          steps[id] = 1;
          walk[id] = !constant;
        }
      }
      case DYNAMIC, ALL -> {
        if (atomic) {
          steps[id] = 1;
          walk[id] = true;
        }
      }
      default -> {
        // SLICE, KEY_LIST, SAME and NONE make no step.
      }
    }
  }

  /** The Pipe at {@code id} of the nodes {@code left} and {@code right}: a chain when both are. */
  private void pipe(int id, int left, int right) {
    if (steps[left] != NO_CHAIN && steps[right] != NO_CHAIN) {
      steps[id] = Math.min(MAX_STEPS, steps[left] + steps[right]);
      walk[id] = walk[left] || walk[right];
    }
  }

  /** The Bind or Binds at {@code id}, whose values are keys, over the node {@code body}: WALK when its body is a chain. */
  private void bound(int id, int body) {
    if (steps[body] != NO_CHAIN) {
      steps[id] = steps[body];
      walk[id] = true;
    }
  }

  /** Whether the bound value at {@code id} is a key: at most one result, and no read of {@code .}. */
  private boolean key(int id) {
    return cardinality[id] != Cardinality.MANY && !dot[id];
  }

  /** The shape of the chain, or no chain, at {@code id}. */
  private Shape shape(int id) {
    if (steps[id] == NO_CHAIN || steps[id] >= MAX_STEPS) {
      return Shape.TRACKED;
    }
    return walk[id] ? Shape.WALK : Shape.FIXED;
  }

  /**
   * Whether {@code node} may read its input, its parts' in {@link #dot}: an Identity, an Intrinsic (its call form gets
   * the input), a Call, a ParamCall and an Update do; a Const, a Var and a Break do not; a Pipe does when its left side
   * does; every other kind does when one of its parts does.
   */
  private boolean readsDot(Node node) {
    // One arm per kind, as Numbering.parts has.
    return switch (node) {
      case Identity _ -> true;
      case Intrinsic _ -> true;
      case Call _ -> true;
      case ParamCall _ -> true;
      case Update _ -> true;
      case Const _ -> false;
      case Var _ -> false;
      case Break _ -> false;
      case Pipe p -> dot[id(p.left())];
      default -> {
        boolean reads = false;
        for (Node part : Numbering.parts(node)) {
          reads |= dot[id(part)];
        }
        yield reads;
      }
    };
  }

  private int id(Node part) {
    return numbering.id(part);
  }
}
