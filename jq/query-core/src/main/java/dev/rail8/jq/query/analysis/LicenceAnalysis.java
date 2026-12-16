package dev.rail8.jq.query.analysis;

import dev.rail8.jq.query.ir.Advance;
import dev.rail8.jq.query.ir.Alt;
import dev.rail8.jq.query.ir.AltBind;
import dev.rail8.jq.query.ir.Bind;
import dev.rail8.jq.query.ir.Binds;
import dev.rail8.jq.query.ir.Break;
import dev.rail8.jq.query.ir.Call;
import dev.rail8.jq.query.ir.Collect;
import dev.rail8.jq.query.ir.Comma;
import dev.rail8.jq.query.ir.Const;
import dev.rail8.jq.query.ir.Foreach;
import dev.rail8.jq.query.ir.Identity;
import dev.rail8.jq.query.ir.If;
import dev.rail8.jq.query.ir.Intrinsic;
import dev.rail8.jq.query.ir.Label;
import dev.rail8.jq.query.ir.Node;
import dev.rail8.jq.query.ir.ParamCall;
import dev.rail8.jq.query.ir.PathOf;
import dev.rail8.jq.query.ir.PathRule;
import dev.rail8.jq.query.ir.Pipe;
import dev.rail8.jq.query.ir.Reduce;
import dev.rail8.jq.query.ir.Try;
import dev.rail8.jq.query.ir.Update;
import dev.rail8.jq.query.ir.Var;
import dev.rail8.jq.query.run.Fn0;
import dev.rail8.jq.query.run.Fn1;
import dev.rail8.jq.query.run.Fn2;
import dev.rail8.jq.query.run.InPlace;
import java.util.Arrays;
import java.util.List;

/**
 * The in-place licence of every node: which loop owns what a run builds, which sites may write in place, and where an
 * owner is retired. It sets facts only; it claims a licence only on the shapes its rules name, and refuses everything
 * else.
 *
 * <p>A loop's chain is its state: it enters at its Advance's update, the only hold of the state. A <em>walk</em> follows
 * the chain through the positions that hand it on (LINK), from the update of a loop (its main walk) or from the right
 * side of an Update met in a walk (a child walk). A node that does not read its input never touches the chain and is
 * free. A walk passes when it meets no escape; a main walk is licensed when it passes, a child walk when it passes and
 * its parent is licensed. The sites, Updates and inner Reduces a licensed walk meets get SOLE, SOLE and INHERITS.
 *
 * <p>A loop's region is its {@code each} minus closure arguments, PathOf bodies, Update left sides and the {@code each}
 * of a nested loop that does not inherit. A loop is OWNS when its region, with those of the loops that inherit from it,
 * holds an in-place site or a SOLE Update. Each in-place site in a region is SOLE or STRINGS, each Update SOLE or OWN;
 * an impure Intrinsic that forwards and an OWNS Foreach's emit node retire. Path mode (a PathOf body, an Update's left
 * side) holds no licence at all.
 *
 * <p>Per body that holds a loop: one reverse pass (whether each node reads its input, and the bits its positions test),
 * the walks (each node at most once), one forward pass (the regions), and a clean-up over the loops and retires. A body
 * with an Update and no loop gets the reverse pass only, which writes OWN; a body with neither is not read. Explicit
 * stacks only, no recursion.
 */
final class LicenceAnalysis {
  /** The bits of a node's licence byte that hold the licence's ordinal. */
  static final int LICENCE = 7;

  /** The bit of a node's licence byte that says a SOLE MODIFY Update's right side is licensed on the old leaf. */
  static final int RHS_SOLE = 8;

  /** An activation that is path mode: nothing in it holds a licence. */
  private static final int PATH = -2;

  private static final Licence[] LICENCES = Licence.values();

  // The bits of a node, set by the reverse pass from its parts' bits.

  /** It may read its input. A node without it is free. */
  private static final int READS = 1;

  /**
   * Its kind is read only for its truth without keeping the chain: COND but for the cardinality. A Bind or Binds whose
   * value may hold the chain has it only when its body is QUIET, so no error can carry the bound value out.
   */
  private static final int COND = 2;

  /** Its results hold no part of its input: VALUE but for COND. */
  private static final int FREE_RESULT = 4;

  /** It may be a Foreach's extract. */
  private static final int EXTRACT = 8;

  /** Every Intrinsic in it is pure and raises nothing it was given, and every condition in it is free or COND. */
  private static final int LHS = 16;

  // The bits the walks set.

  /** On a site or an Update: a candidate of a licensed walk. On a loop: its main walk passed. */
  private static final int SOLE = 32;

  /** On an Update: its child walk is licensed. On a loop: every value of its pattern's binds is free. */
  private static final int RHS = 64;

  /** On a Reduce: it inherits the owner of the loop around it. */
  private static final int INHERIT = 128;

  /**
   * Set by the reverse pass whether the node reads or not: no Call or ParamCall in it, and every Intrinsic in it pure
   * and raising nothing it was given, so no error it raises holds a value.
   */
  private static final int QUIET = 256;

  /**
   * The tables of the program's bodies, by body as the other facts (the main tree's first): each node's licence byte,
   * its activation, and the node a loop's failed main walk escaped at, -1 for none; a null body for a body with no loop
   * and no Update, or no failed walk. {@code visits} counts the nodes the analysis visited, pass by pass.
   */
  record Tables(byte[][] licences, int[][] activations, int[][] escapes, long visits) {}

  /** The licence a licence byte holds. */
  static Licence licence(byte code) {
    return LICENCES[code & LICENCE];
  }

  private final List<Node> nodes;

  /** The cardinality of each node by freeze id; null for the conservative facts, which run no dataflow. */
  private final Cardinality[] cardinality;

  /** The shape of each Update by freeze id; null when no walk reads it. */
  private final Shape[] shapes;

  /** Each node's subtree end, the id after its last part's subtree. */
  private final int[] end;

  /** Each node's bits. */
  private final short[] bits;

  /** The licence byte of each node, the table this body gets. */
  private final byte[] licence;

  /** The activation of each node, the table this body gets. */
  private final int[] activation;

  /** The first node a loop's failed main walk escaped at, by the loop's id; null until one fails. */
  private int[] escape;

  /** The loops of the body, by descending freeze id: innermost first among nested ones. */
  private int[] loops = new int[4];

  private int loopCount;

  /** The nodes that retire an owner, which the clean-up clears when their loop is not OWNS. */
  private int[] retires = new int[4];

  private int retireCount;

  /** The pending nodes of a walk, then the open regions of the forward pass, two ints each. */
  private int[] stack = new int[16];

  /** The candidates the current walk met: sites, Updates and Reduces. */
  private int[] candidates = new int[8];

  private int candidateCount;

  /** The Updates whose child walks are to run, after their parent walk passed. */
  private int[] children = new int[8];

  private int childCount;

  private long visits;

  private LicenceAnalysis(List<Node> nodes, Cardinality[] cardinality, Shape[] shapes) {
    this.nodes = nodes;
    this.cardinality = cardinality;
    this.shapes = shapes;
    int size = nodes.size();
    this.end = new int[size];
    this.bits = new short[size];
    this.licence = new byte[size];
    this.activation = new int[size];
    Arrays.fill(activation, -1);
  }

  /**
   * The licences of the program {@code numbering} numbers, by body as {@code cardinality} is: what the dataflow proves
   * on the cardinality and shapes of the optimised compile.
   */
  static Tables of(Numbering numbering, Cardinality[][] cardinality, Shape[][] shapes) {
    return tables(numbering, cardinality, shapes, cardinality.length);
  }

  /**
   * The licences of the conservative compile, with no dataflow: every in-place site in a loop's region STRINGS and its
   * loop OWNS, every Update OWN, and the retires of the OWNS loops; never SOLE, INHERITS or a licensed right side.
   */
  static Tables conservative(Numbering numbering) {
    return tables(numbering, null, null, numbering.functions() + 1);
  }

  private static Tables tables(Numbering numbering, Cardinality[][] cardinality, Shape[][] shapes, int bodies) {
    byte[][] licences = new byte[bodies][];
    int[][] activations = new int[bodies][];
    int[][] escapes = new int[bodies][];
    long visits = 0;
    for (int body = 0; body < bodies; body++) {
      if (!numbering.holdsLoopOrUpdate(body - 1)) {
        continue;
      }
      LicenceAnalysis analysis =
          new LicenceAnalysis(numbering.nodes(body - 1), cardinality == null ? null : cardinality[body], shapes == null ? null : shapes[body]);
      analysis.run();
      licences[body] = analysis.licence;
      activations[body] = analysis.activation;
      escapes[body] = analysis.escape;
      visits += analysis.visits;
    }
    return new Tables(licences, activations, escapes, visits);
  }

  private void run() {
    reverse();
    if (loopCount == 0) {
      return;
    }
    if (cardinality != null) {
      for (int k = 0; k < loopCount; k++) {
        mainWalk(loops[k]);
      }
    }
    forward();
    cleanUp();
  }

  private boolean optimised() {
    return cardinality != null;
  }

  // The reverse pass.

  /**
   * From the largest id down: each node's subtree end and bits from its parts', which have larger ids. Lists the loops,
   * largest id first, and writes OWN on every Update.
   */
  private void reverse() {
    for (int id = nodes.size() - 1; id >= 0; id--) {
      visits++;
      Node node = nodes.get(id);
      int parts = parts(node);
      int p = id + 1;
      int all = COND | FREE_RESULT | EXTRACT | LHS | QUIET;
      int any = 0;
      for (int k = 0; k < parts; k++) {
        all &= bits[p];
        any |= bits[p];
        p = end[p];
      }
      end[id] = p;
      if (node instanceof Reduce || node instanceof Foreach) {
        loops = push(loops, loopCount++, id);
      } else if (node instanceof Update) {
        licence[id] = (byte) Licence.OWN.ordinal();
      }
      if (optimised()) {
        bits[id] = (short) bits(id, node, all, any & READS);
      }
    }
  }

  /** The number of parts of {@code node}, in the numbering's order. */
  private static int parts(Node node) {
    // One arm per kind: javac compiles a case of two patterns to a second dispatch no node can take.
    return switch (node) {
      case Identity _ -> 0;
      case Const _ -> 0;
      case Var _ -> 0;
      case Break _ -> 0;
      case ParamCall _ -> 0;
      case Pipe _ -> 2;
      case Comma _ -> 2;
      case Bind _ -> 2;
      case Alt _ -> 2;
      case Try _ -> 2;
      case Reduce _ -> 2;
      case Foreach _ -> 2;
      case Update _ -> 2;
      case Binds b -> b.values().size() + 1;
      case Intrinsic i -> i.args().size();
      case Collect _ -> 1;
      case Label _ -> 1;
      case Advance _ -> 1;
      case PathOf _ -> 1;
      case If _ -> 3;
      case AltBind a -> a.alternatives().size() + 2;
      case Call c -> c.closures().size() + c.values().size();
    };
  }

  /**
   * The bits of {@code node} at {@code id}, given the AND of its parts' COND, FREE_RESULT, EXTRACT, LHS and QUIET bits
   * and whether any part reads.
   */
  private int bits(int id, Node node, int all, int anyReads) {
    int lhs = all & LHS;
    int quiet = all & QUIET;
    if (node instanceof Call || node instanceof ParamCall || (node instanceof Intrinsic i && !(i.op().facts().pure() && !i.op().facts().payload()))) {
      quiet = 0;
    }
    int reads =
        switch (node) {
          case Identity _ -> READS;
          case Const _ -> 0;
          case Var _ -> 0;
          case Break _ -> 0;
          case Advance _ -> 0;
          case Pipe _ -> bits[id + 1] & READS;
          case Intrinsic i -> reads(i);
          case Call _ -> READS;
          case ParamCall _ -> READS;
          case Update _ -> READS;
          case Node _ -> anyReads;
        };
    if (node instanceof Intrinsic i && !(i.op().facts().pure() && !i.op().facts().payload())) {
      lhs = 0;
    } else if (node instanceof If && !free(id + 1) && !cond(id + 1)) {
      lhs = 0;
    }
    if (reads == 0) {
      // A free node: no part of the chain reaches it, so it borrows nothing and its result holds nothing.
      return COND | FREE_RESULT | EXTRACT | lhs | quiet;
    }
    int b = READS | lhs | quiet;
    switch (node) {
      case Identity _ -> b |= COND | EXTRACT;
      case Intrinsic i -> {
        var facts = i.op().facts();
        boolean clean = facts.pure() && !facts.payload();
        if (clean) {
          b |= COND;
        }
        if (!facts.keepsArgs() && !facts.forwards()) {
          b |= FREE_RESULT;
        }
        if ((clean && !facts.keepsArgs()) || ((facts.path() == PathRule.KEY || facts.path() == PathRule.INDEX) && constants(i))) {
          b |= EXTRACT;
        }
      }
      case Pipe _ -> {
        int left = id + 1;
        int right = end[left];
        b |= bits[left] & bits[right] & (COND | EXTRACT);
        b |= bits[right] & FREE_RESULT;
      }
      case Bind _ -> b |= all & (FREE_RESULT | (holdsNothing(id, 1) || (bits[end[id + 1]] & QUIET) != 0 ? COND : 0));
      case Binds bs -> {
        int body = id + 1;
        for (int k = 0; k < bs.values().size(); k++) {
          body = end[body];
        }
        b |= all & (FREE_RESULT | (holdsNothing(id, bs.values().size()) || (bits[body] & QUIET) != 0 ? COND : 0));
      }
      case If _ -> {
        int cond = id + 1;
        int then = end[cond];
        int otherwise = end[then];
        b |= all & COND;
        b |= bits[then] & bits[otherwise] & FREE_RESULT;
        if (cond(cond)) {
          b |= bits[then] & bits[otherwise] & EXTRACT;
        }
      }
      default -> {
        // Every other kind that reads is neither COND, VALUE nor an extract.
      }
    }
    return b;
  }

  /**
   * Whether the Intrinsic {@code i} may read its input: yes when an argument is its input; otherwise no for an in-place
   * form whose target is an argument, whose operands are its arguments, and for an operation that reads the input stream
   * and keeps nothing, whose result does not depend on its input; otherwise yes, as its form gets its input.
   */
  private static int reads(Intrinsic i) {
    if (identities(i) > 0) {
      return READS;
    }
    if (i.op().form() instanceof InPlace p && p.target() >= 0) {
      return 0;
    }
    return i.op().facts().reads() && !i.op().facts().keepsArgs() ? 0 : READS;
  }

  /** The number of arguments of {@code i} that are its input. */
  private static int identities(Intrinsic i) {
    int n = 0;
    for (Node arg : i.args()) {
      n += arg instanceof Identity ? 1 : 0;
    }
    return n;
  }

  /** Whether every argument of {@code i} is a constant. */
  private static boolean constants(Intrinsic i) {
    for (Node arg : i.args()) {
      if (!(arg instanceof Const)) {
        return false;
      }
    }
    return true;
  }

  /** Whether the first {@code values} parts of the node at {@code id} hold no part of the chain in their results. */
  private boolean holdsNothing(int id, int values) {
    int p = id + 1;
    for (int k = 0; k < values; k++) {
      if ((bits[p] & FREE_RESULT) == 0) {
        return false;
      }
      p = end[p];
    }
    return true;
  }

  /** Whether the node at {@code id} does not read its input. */
  private boolean free(int id) {
    return (bits[id] & READS) == 0;
  }

  /** COND: the node at {@code id} has at most one result and is read only for its truth without keeping the chain. */
  private boolean cond(int id) {
    return cardinality[id] != Cardinality.MANY && (bits[id] & COND) != 0;
  }

  /** VALUE: the node at {@code id} is COND and its results hold no part of its input. */
  private boolean value(int id) {
    return cond(id) && (bits[id] & FREE_RESULT) != 0;
  }

  // The walks.

  /**
   * The main walk of the loop at {@code loop}: the path of its {@code each} to its Advance is Binds only; then LINK of
   * the Advance's update, and for a Foreach its extract. When it passes, its candidates and then its child walks are
   * settled; when it fails, the node it escaped at is kept.
   */
  private void mainWalk(int loop) {
    int slot = nodes.get(loop) instanceof Reduce r ? r.slot() : ((Foreach) nodes.get(loop)).slot();
    int id = end[loop + 1];
    int escaped = -1;
    boolean valuesFree = true;
    int advance = -1;
    while (advance < 0) {
      visits++;
      switch (nodes.get(id)) {
        case Bind _ -> {
          valuesFree &= free(id + 1);
          id = end[id + 1];
        }
        case Binds b -> {
          int p = id + 1;
          for (int k = 0; k < b.values().size(); k++) {
            valuesFree &= free(p);
            p = end[p];
          }
          id = p;
        }
        case Pipe p when p.left() instanceof Advance a && a.slot() == slot -> advance = id + 1;
        case Advance a when a.slot() == slot -> advance = id;
        default -> {
          // An AltBind re-runs its body, and no other kind leads to the Advance.
          escaped = id;
          advance = Integer.MAX_VALUE;
        }
      }
    }
    if (valuesFree) {
      bits[loop] |= RHS;
    }
    if (escaped < 0) {
      escaped = link(advance + 1, true);
    }
    if (escaped < 0 && advance != id) {
      int extract = end[advance];
      visits++;
      if ((bits[extract] & EXTRACT) == 0) {
        escaped = extract;
      }
    }
    if (escaped >= 0) {
      if (escape == null) {
        escape = new int[nodes.size()];
        Arrays.fill(escape, -1);
      }
      escape[loop] = escaped;
      return;
    }
    bits[loop] |= SOLE;
    childCount = 0;
    settle();
    for (int k = 0; k < childCount; k++) {
      int update = children[k];
      if (link(end[update + 1], false) < 0) {
        bits[update] |= RHS;
        settle();
      }
    }
  }

  /**
   * Settles the candidates of a licensed walk: a site and an Update are SOLE, a Reduce inherits, and a MODIFY Update's
   * right side gets its child walk.
   */
  private void settle() {
    for (int k = 0; k < candidateCount; k++) {
      int id = candidates[k];
      if (nodes.get(id) instanceof Reduce) {
        bits[id] |= (short) INHERIT;
      } else {
        bits[id] |= SOLE;
        if (nodes.get(id) instanceof Update u && u.kind() == Update.Kind.MODIFY) {
          children = push(children, childCount++, id);
        }
      }
    }
  }

  /**
   * LINK from {@code root}: the chain's walk through the positions that hand it on. Collects its candidates; returns
   * the first node it escaped at, or -1 when it passed. A child walk ({@code main} false) meets an inner Reduce as an
   * escape.
   */
  private int link(int root, boolean main) {
    candidateCount = 0;
    int top = 0;
    stack = push(stack, top++, root);
    while (top > 0) {
      int id = stack[--top];
      visits++;
      if (free(id)) {
        continue;
      }
      int next = -1;
      int other = -1;
      boolean escaped = false;
      switch (nodes.get(id)) {
        case Identity _ -> {}
        case Pipe _ -> {
          next = id + 1;
          other = end[id + 1];
        }
        case Intrinsic i -> escaped = !intrinsic(id, i);
        case Bind b -> {
          int value = id + 1;
          int body = end[value];
          if (cardinality[value] != Cardinality.MANY && (free(value) || value(value))) {
            next = body;
          } else if (move(b, value, body)) {
            next = value;
            candidate(body);
          } else {
            escaped = true;
          }
        }
        case Binds b -> {
          int p = id + 1;
          for (int k = 0; k < b.values().size() && !escaped; k++) {
            escaped = cardinality[p] == Cardinality.MANY || !(free(p) || value(p));
            p = end[p];
          }
          next = p;
        }
        case If _ -> {
          int cond = id + 1;
          if (cond(cond)) {
            next = end[cond];
            other = end[next];
          } else {
            escaped = true;
          }
        }
        case Comma _ -> {
          int left = id + 1;
          int right = end[left];
          if (free(left) != free(right)) {
            next = free(left) ? right : left;
          } else {
            escaped = true;
          }
        }
        case Alt _ -> {
          if (free(end[id + 1])) {
            next = id + 1;
          } else {
            escaped = true;
          }
        }
        case Try _ -> next = id + 1;
        case Label _ -> next = id + 1;
        case Update u -> {
          Shape shape = shapes[id];
          int lhs = id + 1;
          if ((shape == Shape.FIXED || shape == Shape.WALK)
              && (bits[lhs] & LHS) != 0
              && (u.kind() == Update.Kind.MODIFY || !(u.rhs() instanceof Identity))) {
            candidate(id);
          } else {
            escaped = true;
          }
        }
        case Reduce _ -> {
          if (main && nodes.get(id + 1) instanceof Identity && (bits[id] & SOLE) != 0 && (bits[id] & RHS) != 0) {
            candidate(id);
          } else {
            escaped = true;
          }
        }
        default -> escaped = true;
      }
      if (escaped) {
        return id;
      }
      if (other >= 0) {
        stack = push(stack, top++, other);
      }
      if (next >= 0) {
        stack = push(stack, top++, next);
      }
    }
    return -1;
  }

  /**
   * LINK of the Intrinsic {@code i} at {@code id}, first match wins: a forwarding form of one result with no argument
   * that is its input is a link; an in-place form that writes the chain is a candidate; a pure operation that keeps
   * nothing and raises nothing it was given ends the chain. Returns false for an escape.
   */
  private boolean intrinsic(int id, Intrinsic i) {
    var facts = i.op().facts();
    var form = i.op().form();
    int identities = identities(i);
    if (facts.forwards() && (form instanceof Fn0 || form instanceof Fn1 || form instanceof Fn2) && identities == 0) {
      return true;
    }
    if (form instanceof InPlace p) {
      int target = p.target();
      if ((target < 0 && identities == 0) || (target >= 0 && target < i.args().size() && i.args().get(target) instanceof Identity && identities == 1)) {
        candidate(id);
        return true;
      }
    }
    return facts.pure() && !facts.keepsArgs() && !facts.payload();
  }

  /**
   * Whether the Bind {@code b}, its value at {@code value} and its body at {@code body}, is a move: a value of at most
   * one result that reads, and a body that is one in-place Intrinsic, reading nothing, whose target is the Bind's slot
   * and whose other arguments are neither that slot nor its input.
   */
  private boolean move(Bind b, int value, int body) {
    if (free(value) || cardinality[value] == Cardinality.MANY || !free(body) || !(nodes.get(body) instanceof Intrinsic i)) {
      return false;
    }
    if (!(i.op().form() instanceof InPlace p) || p.target() < 0 || p.target() >= i.args().size()) {
      return false;
    }
    for (int k = 0; k < i.args().size(); k++) {
      Node arg = i.args().get(k);
      boolean slot = arg instanceof Var v && v.slot() == b.slot();
      if (k == p.target() ? !slot : slot || arg instanceof Identity) {
        return false;
      }
    }
    return true;
  }

  private void candidate(int id) {
    candidates = push(candidates, candidateCount++, id);
  }

  // The forward pass.

  /**
   * In pre-order, with a stack of the open regions (subtree end, activation): each loop's activation, and each site's,
   * Update's and retire's licence. A loop that does not inherit opens its {@code each} under its own id and keeps the
   * enclosing activation for its init; a closure argument opens -1, and a PathOf body and an Update's left side open
   * path mode, which a closure argument keeps.
   */
  private void forward() {
    int top = 0;
    for (int id = 0; id < nodes.size(); id++) {
      visits++;
      while (top > 0 && stack[top - 2] <= id) {
        top -= 2;
      }
      int act = top > 0 ? stack[top - 1] : -1;
      switch (nodes.get(id)) {
        case Reduce _ -> top = loop(id, act, top);
        case Foreach _ -> top = loop(id, act, top);
        case Intrinsic i -> {
          if (i.op().form() instanceof InPlace) {
            if (act >= 0) {
              set(id, (bits[id] & SOLE) != 0 ? Licence.SOLE : Licence.STRINGS, act);
              licence[act] = (byte) Licence.OWNS.ordinal();
            }
          } else if (act >= 0 && i.op().facts().forwards() && !i.op().facts().pure()) {
            retire(id, act);
          }
        }
        case Update _ -> {
          if (act >= 0 && (bits[id] & SOLE) != 0) {
            set(id, Licence.SOLE, act);
            if ((bits[id] & RHS) != 0) {
              licence[id] |= RHS_SOLE;
            }
            licence[act] = (byte) Licence.OWNS.ordinal();
          }
          top = open(top, end[id + 1], PATH);
        }
        case PathOf _ -> top = open(top, end[id], PATH);
        case Call c -> {
          if (act != PATH && !c.closures().isEmpty()) {
            // The closures' regions are pushed last first, so the first is on top.
            int from = top;
            int p = id + 1;
            for (int k = 0; k < c.closures().size(); k++) {
              top = open(top, end[p], -1);
              p = end[p];
            }
            for (int lo = from, hi = top - 2; lo < hi; lo += 2, hi -= 2) {
              int e = stack[lo];
              stack[lo] = stack[hi];
              stack[hi] = e;
            }
          }
        }
        case Pipe p -> emit(id, p.left(), act);
        case Advance a -> {
          if (!(id > 0 && nodes.get(id - 1) instanceof Pipe p && p.left() == a)) {
            emit(id, a, act);
          }
        }
        default -> {
          // Every other kind holds no licence and opens no region.
        }
      }
    }
  }

  /** The loop at {@code id} under the activation {@code act}; returns the stack's new top. */
  private int loop(int id, int act, int top) {
    if (act == PATH) {
      return top;
    }
    if ((bits[id] & INHERIT) != 0 && act >= 0) {
      set(id, Licence.INHERITS, act);
      return top;
    }
    activation[id] = id;
    top = open(top, end[id], id);
    return open(top, end[id + 1], act);
  }

  /** The node at {@code id} retires {@code act}'s owner when it is a Foreach's emit node: {@code left} its Advance. */
  private void emit(int id, Node left, int act) {
    if (act >= 0 && left instanceof Advance a && nodes.get(act) instanceof Foreach f && f.slot() == a.slot()) {
      retire(id, act);
    }
  }

  private void retire(int id, int act) {
    set(id, Licence.RETIRES, act);
    retires = push(retires, retireCount++, id);
  }

  private void set(int id, Licence l, int act) {
    licence[id] = (byte) l.ordinal();
    activation[id] = act;
  }

  /** Pushes the region that ends at {@code end} under {@code act}; returns the stack's new top. */
  private int open(int top, int end, int act) {
    stack = push(stack, top, end);
    stack = push(stack, top + 1, act);
    return top + 2;
  }

  /**
   * A loop that no site made OWNS is NONE, with no activation, and so is a Reduce that inherits from it; a retire whose
   * loop is not OWNS is cleared.
   */
  private void cleanUp() {
    for (int k = 0; k < loopCount; k++) {
      visits++;
      int loop = loops[k];
      Licence l = licence(licence[loop]);
      if (l == Licence.NONE || (l == Licence.INHERITS && licence(licence[activation[loop]]) != Licence.OWNS)) {
        licence[loop] = (byte) Licence.NONE.ordinal();
        activation[loop] = -1;
      }
    }
    for (int k = 0; k < retireCount; k++) {
      visits++;
      int id = retires[k];
      if (licence(licence[activation[id]]) != Licence.OWNS) {
        licence[id] = (byte) Licence.NONE.ordinal();
        activation[id] = -1;
      }
    }
  }

  /** {@code array} with {@code value} at {@code at}, grown when it is full. */
  private static int[] push(int[] array, int at, int value) {
    int[] a = at < array.length ? array : Arrays.copyOf(array, 2 * array.length);
    a[at] = value;
    return a;
  }
}
