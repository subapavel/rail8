package dev.rail8.jq.query.analysis;

import dev.rail8.jq.query.ir.Bind;
import dev.rail8.jq.query.ir.Binds;
import dev.rail8.jq.query.ir.Break;
import dev.rail8.jq.query.ir.Call;
import dev.rail8.jq.query.ir.Const;
import dev.rail8.jq.query.ir.Identity;
import dev.rail8.jq.query.ir.If;
import dev.rail8.jq.query.ir.Intrinsic;
import dev.rail8.jq.query.ir.Node;
import dev.rail8.jq.query.ir.ParamCall;
import dev.rail8.jq.query.ir.PathRule;
import dev.rail8.jq.query.ir.PathOf;
import dev.rail8.jq.query.ir.Pipe;
import dev.rail8.jq.query.ir.Tracking;
import dev.rail8.jq.query.ir.Update;
import dev.rail8.jq.query.ir.Var;
import dev.rail8.jq.query.run.PathStep;
import java.util.List;

/**
 * The path shape of every Update's left side and every PathOf's body. A chain is the empty one ({@code .}), a step, a
 * Pipe of two chains, a Bind or Binds whose values are keys and whose body is a chain, or a guard; every other node is
 * no chain.
 *
 * <ul>
 *   <li>A step is an Intrinsic whose operation's path rule is KEY, INDEX, DYNAMIC or ALL, with each argument a Const or a
 *       Var: a FIXED step when the rule is KEY or INDEX and each argument a Const, and a WALK step otherwise. SLICE,
 *       KEY_LIST, SAME and NONE make no step, and neither does an operation that stands for more than one step, a run
 *       of steps fused into one.
 *   <li>A key is a bound value of VALUE tracking that has at most one result and reads neither {@code .} nor input; its
 *       chain is WALK.
 *   <li>A guard is an If whose condition has at most one result, and so has the If, with each branch a chain or an
 *       Intrinsic of path rule NONE, whose result is no path; its chain is WALK, with the steps of its longer branch.
 *   <li>A chain is FIXED when all its steps are, and WALK otherwise. A chain of {@link #MAX_STEPS} steps or more, one
 *       that may read input, and every node that is no chain, is TRACKED.
 * </ul>
 *
 * <p>Only a body that holds an Update or a PathOf is read, and in it only the nodes a left side's or body's chain is
 * made of, with what its keys' reads of {@code .} need: each at most once, from a stack of its own, so a long chain
 * takes no deep recursion. The cardinality the keys need is the optimised compile's.
 */
final class ShapeAnalysis {
  /** The fewest steps of a chain that is TRACKED whatever its steps, so the format's path depth limits run in TRACKED only. */
  static final int MAX_STEPS = 10_000;

  /** The chain value of a node not read yet. */
  private static final int UNREAD = 0;

  /** The chain value of a node that is no chain; a chain of n steps has n + 2. */
  private static final int NO_CHAIN = 1;

  /** A node's read of {@code .}: not known yet, none, or maybe. */
  private static final byte UNKNOWN = 0;

  private static final byte NO = 1;

  private static final byte YES = 2;

  private final Numbering numbering;

  /** The nodes of the body being read, by freeze id. */
  private final List<Node> nodes;

  /** The cardinality of each node of the body, by freeze id. */
  private final Cardinality[] cardinality;

  /** Whether each node of the body may read input, by freeze id; null when none may. */
  private final boolean[] reads;

  /** Each node's chain value, by freeze id: {@link #UNREAD}, {@link #NO_CHAIN}, or its steps, at most {@link #MAX_STEPS}, plus 2. */
  private final int[] chain;

  /** Whether each chain has a step or key that is not FIXED's, by freeze id. */
  private final boolean[] walk;

  /** Whether each node may read its input, {@code .}, by freeze id: {@link #UNKNOWN}, {@link #NO} or {@link #YES}. */
  private final byte[] dot;

  /** The pending nodes of a chain's read, and of a read of {@code .}: each node is pushed at most once onto each. */
  private final int[] chains;

  private final int[] dots;

  private ShapeAnalysis(Numbering numbering, List<Node> nodes, Cardinality[] cardinality, boolean[] reads) {
    this.numbering = numbering;
    this.nodes = nodes;
    this.cardinality = cardinality;
    this.reads = reads;
    int size = nodes.size();
    this.chain = new int[size];
    this.walk = new boolean[size];
    this.dot = new byte[size];
    this.chains = new int[size];
    this.dots = new int[size];
  }

  /**
   * The shape of each Update and PathOf of the program {@code numbering} numbers, by body as {@code cardinality} is and
   * by freeze id: null for every other node, and a null body for a body that holds neither kind.
   */
  static Shape[][] of(Numbering numbering, Cardinality[][] cardinality) {
    Shape[][] shapes = new Shape[cardinality.length][];
    // May read input is the whole program's fact, found once and only when some body holds an Update or a PathOf.
    boolean[][] reads = null;
    boolean found = false;
    for (int body = 0; body < shapes.length; body++) {
      List<Node> nodes = numbering.nodes(body - 1);
      ShapeAnalysis analysis = null;
      for (int id = 0; id < nodes.size(); id++) {
        Node node = nodes.get(id);
        if (node instanceof Update || node instanceof PathOf) {
          if (analysis == null) {
            if (!found) {
              reads = MayReadAnalysis.of(numbering);
              found = true;
            }
            analysis = new ShapeAnalysis(numbering, nodes, cardinality[body], reads == null ? null : reads[body]);
            shapes[body] = new Shape[nodes.size()];
          }
          // The left side or the body is the node's first part.
          shapes[body][id] = analysis.shape(first(id));
        }
      }
    }
    return shapes;
  }

  /** {@link #of}'s table with TRACKED for every Update and PathOf, the safe value; it reads no fact. */
  static Shape[][] conservative(Numbering numbering, int bodies) {
    Shape[][] shapes = new Shape[bodies][];
    for (int body = 0; body < bodies; body++) {
      List<Node> nodes = numbering.nodes(body - 1);
      for (int id = 0; id < nodes.size(); id++) {
        if (nodes.get(id) instanceof Update || nodes.get(id) instanceof PathOf) {
          if (shapes[body] == null) {
            shapes[body] = new Shape[nodes.size()];
          }
          shapes[body][id] = Shape.TRACKED;
        }
      }
    }
    return shapes;
  }

  /** The shape of the left side or body at {@code root}. */
  private Shape shape(int root) {
    read(root);
    int value = chain[root];
    if (value == NO_CHAIN || value - 2 >= MAX_STEPS || mayRead(root)) {
      return Shape.TRACKED;
    }
    return walk[root] ? Shape.WALK : Shape.FIXED;
  }

  /**
   * Reads the chain at {@code root}: each node is read after the parts it needs, and a Pipe whose left side is no chain
   * does not read its right side.
   */
  private void read(int root) {
    int top = 0;
    chains[top++] = root;
    while (top > 0) {
      int id = chains[top - 1];
      int next = -1;
      if (chain[id] == UNREAD) {
        switch (nodes.get(id)) {
          case Identity _ -> chain[id] = 2;
          case Intrinsic i -> step(id, i);
          case Pipe p -> {
            int left = first(id);
            int right = id(p.right());
            if (chain[left] == UNREAD) {
              next = left;
            } else if (chain[left] != NO_CHAIN && chain[right] == UNREAD) {
              next = right;
            } else if (chain[left] == NO_CHAIN || chain[right] == NO_CHAIN) {
              chain[id] = NO_CHAIN;
            } else {
              chain[id] = Math.min(MAX_STEPS, chain[left] - 2 + chain[right] - 2) + 2;
              walk[id] = walk[left] || walk[right];
            }
          }
          case Bind b -> next = bound(id, b.tracking() == Tracking.VALUE && key(first(id)), id(b.body()));
          case If f -> next = guard(id, f);
          case Binds b -> {
            boolean keys = true;
            for (int k = 0; k < b.values().size() && keys; k++) {
              keys = b.trackings().get(k) == Tracking.VALUE && key(id(b.values().get(k)));
            }
            next = bound(id, keys, id(b.body()));
          }
          default -> chain[id] = NO_CHAIN;
        }
      }
      if (next >= 0) {
        chains[top++] = next;
      } else {
        top--;
      }
    }
  }

  /** The step, or no chain, of the Intrinsic {@code i} at {@code id}. */
  private void step(int id, Intrinsic i) {
    boolean constant = true;
    boolean atomic = true;
    for (Node arg : i.args()) {
      constant &= arg instanceof Const;
      atomic &= arg instanceof Const || arg instanceof Var;
    }
    chain[id] = NO_CHAIN;
    if (i.op().form() instanceof PathStep fused && fused.steps() > 1) {
      return;
    }
    switch (i.op().facts().path()) {
      case KEY, INDEX -> {
        if (atomic) {
          chain[id] = 3;
          walk[id] = !constant;
        }
      }
      case DYNAMIC, ALL -> {
        if (atomic) {
          chain[id] = 3;
          walk[id] = true;
        }
      }
      default -> {
        // SLICE, KEY_LIST, SAME and NONE make no step.
      }
    }
  }

  /**
   * The Bind or Binds at {@code id} over the node {@code body}, whose values are all keys when {@code keys} holds: WALK
   * when they are and its body is a chain. Returns {@code body} when it must be read first, else -1.
   */
  private int bound(int id, boolean keys, int body) {
    if (!keys) {
      chain[id] = NO_CHAIN;
    } else if (chain[body] == UNREAD) {
      return body;
    } else if (chain[body] == NO_CHAIN) {
      chain[id] = NO_CHAIN;
    } else {
      chain[id] = chain[body];
      walk[id] = true;
    }
    return -1;
  }

  /**
   * The If at {@code id}: a guard when its condition and itself have at most one result and each branch is a chain or
   * an Intrinsic of path rule NONE. Returns a branch when it must be read first, else -1.
   */
  private int guard(int id, If f) {
    if (cardinality[id] == Cardinality.MANY || cardinality[first(id)] == Cardinality.MANY) {
      chain[id] = NO_CHAIN;
      return -1;
    }
    int value = 2;
    for (Node branch : List.of(f.then(), f.otherwise())) {
      if (branch instanceof Intrinsic i && i.op().facts().path() == PathRule.NONE) {
        continue;
      }
      int b = id(branch);
      if (chain[b] == UNREAD) {
        return b;
      }
      if (chain[b] == NO_CHAIN) {
        chain[id] = NO_CHAIN;
        return -1;
      }
      value = Math.max(value, chain[b]);
    }
    chain[id] = value;
    walk[id] = true;
    return -1;
  }

  /**
   * Whether the bound value at {@code id} is a key: at most one result, and no read of {@code .}. A key that may read
   * input makes the whole chain read, so {@link #shape} finds it TRACKED.
   */
  private boolean key(int id) {
    return cardinality[id] != Cardinality.MANY && !readsDot(id);
  }

  /** Whether the node at {@code id} may read input. */
  private boolean mayRead(int id) {
    return reads != null && reads[id];
  }

  /**
   * Whether the node at {@code root} may read its input. An Identity, an Intrinsic (its call form gets the input), a
   * Call, a ParamCall and an Update may; a Const, a Var and a Break do not; a Pipe may when its left side may; every
   * other kind may when one of its parts may.
   */
  private boolean readsDot(int root) {
    int top = 0;
    dots[top++] = root;
    while (top > 0) {
      int id = dots[top - 1];
      boolean pushed = false;
      if (dot[id] == UNKNOWN) {
        // One arm per kind: javac compiles a case of two patterns to a second dispatch no node can take.
        switch (nodes.get(id)) {
          case Identity _ -> dot[id] = YES;
          case Intrinsic _ -> dot[id] = YES;
          case Call _ -> dot[id] = YES;
          case ParamCall _ -> dot[id] = YES;
          case Update _ -> dot[id] = YES;
          case Const _ -> dot[id] = NO;
          case Var _ -> dot[id] = NO;
          case Break _ -> dot[id] = NO;
          case Pipe _ -> {
            int left = first(id);
            if (dot[left] == UNKNOWN) {
              dots[top++] = left;
              pushed = true;
            } else {
              dot[id] = dot[left];
            }
          }
          case Node node -> {
            // Every unknown part is pushed at once, so the node is met again only when all its parts are known.
            byte reads = NO;
            for (Node part : Numbering.parts(node)) {
              int p = id(part);
              if (dot[p] == UNKNOWN) {
                dots[top++] = p;
                pushed = true;
              } else if (dot[p] == YES) {
                reads = YES;
              }
            }
            if (!pushed) {
              dot[id] = reads;
            }
          }
        }
      }
      if (!pushed) {
        top--;
      }
    }
    return dot[root] == YES;
  }

  private int id(Node part) {
    return numbering.id(part);
  }

  /** The freeze id of the first part of the node at {@code id}: the next id, as the numbering is in pre-order. */
  private static int first(int id) {
    return id + 1;
  }
}
