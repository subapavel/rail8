package dev.rail8.jq.query.analysis;

import dev.rail8.jq.query.ir.Call;
import dev.rail8.jq.query.ir.Intrinsic;
import dev.rail8.jq.query.ir.Node;
import dev.rail8.jq.query.ir.ParamCall;
import java.util.List;

/**
 * May read input for every node: whether a run of it may read the input stream, which an operation declares with
 * {@code reads}. A node may read when:
 *
 * <ul>
 *   <li>it is an Intrinsic whose operation reads;
 *   <li>it is a Call whose callee's body may read;
 *   <li>it is a ParamCall whose closure parameter may read: some call site of its function passes a closure that may
 *       read for that parameter, one fact per function and closure parameter;
 *   <li>it is of any other kind and one of its parts may.
 * </ul>
 *
 * <p>A Call does not run its closures, so its own fact is its callee's: a closure that may read makes the callee's
 * parameter read, and its values are atomic. A ParamCall passed as a closure argument is not run there either; it
 * passes its parameter's fact on to the callee's.
 *
 * <p>The facts are the least fixpoint over the whole program, found by spreading each read from the Intrinsics that
 * read to the nodes, functions and parameters it reaches, each once: linear in the program. When no operation of the
 * program reads, nothing may read and the spread is skipped.
 */
final class MayReadAnalysis {
  private MayReadAnalysis() {}

  /**
   * Whether each node of the program {@code numbering} numbers may read input, by body, the main tree's first and then
   * each function's by place, and by freeze id; null when no node may.
   */
  static boolean[][] of(Numbering numbering) {
    int bodies = numbering.functions() + 1;
    int functions = bodies - 1;
    // The first scan: where each body starts in one global numbering, whether anything reads, how many closure
    // parameters each function has as its call sites and ParamCalls show, and how many nodes a function or a
    // parameter spreads to.
    int[] offset = new int[bodies + 1];
    int[] params = new int[functions];
    boolean reads = false;
    int calls = 0;
    for (int b = 0; b < bodies; b++) {
      List<Node> nodes = numbering.nodes(b - 1);
      offset[b + 1] = offset[b] + nodes.size();
      for (Node node : nodes) {
        switch (node) {
          case Intrinsic i -> reads |= i.op().facts().reads();
          case Call c -> {
            params[c.fn()] = Math.max(params[c.fn()], c.closures().size());
            calls++;
          }
          case ParamCall p -> {
            params[b - 1] = Math.max(params[b - 1], p.param() + 1);
            calls++;
          }
          default -> {}
        }
      }
    }
    if (!reads) {
      return null;
    }
    int total = offset[bodies];
    // The atoms after the nodes: one per function, then one per function and closure parameter.
    int[] paramBase = new int[functions + 1];
    paramBase[0] = total + functions;
    for (int f = 0; f < functions; f++) {
      paramBase[f + 1] = paramBase[f] + params[f];
    }
    int size = paramBase[functions];
    // The second scan: where each node spreads to (its parent; for a Call's closure the callee's parameter; for a
    // function's root the function; -1 for the main tree's root) and which nodes each atom spreads to.
    int[] up = new int[total];
    int[] from = new int[calls];
    int[] to = new int[calls];
    int edges = 0;
    boolean[] marked = new boolean[size];
    int[] queue = new int[size];
    int tail = 0;
    for (int b = 0; b < bodies; b++) {
      List<Node> nodes = numbering.nodes(b - 1);
      // The open nodes of the pre-order walk, each with its parts not yet met.
      int[] open = new int[nodes.size()];
      int[] count = new int[nodes.size()];
      int[] left = new int[nodes.size()];
      int top = 0;
      for (int id = 0; id < nodes.size(); id++) {
        Node node = nodes.get(id);
        int global = offset[b] + id;
        while (top > 0 && left[top - 1] == 0) {
          top--;
        }
        if (top == 0) {
          up[global] = b == 0 ? -1 : total + b - 1;
        } else {
          int parent = open[top - 1];
          int part = count[top - 1] - left[top - 1]--;
          up[global] =
              nodes.get(parent) instanceof Call c && part < c.closures().size()
                  ? paramBase[c.fn()] + part
                  : offset[b] + parent;
        }
        switch (node) {
          case Intrinsic i when i.op().facts().reads() -> {
            marked[global] = true;
            queue[tail++] = global;
          }
          case Call c -> {
            from[edges] = total + c.fn();
            to[edges++] = global;
          }
          case ParamCall p -> {
            from[edges] = paramBase[b - 1] + p.param();
            to[edges++] = global;
          }
          default -> {}
        }
        int parts = Numbering.parts(node).size();
        if (parts > 0) {
          open[top] = id;
          count[top] = parts;
          left[top++] = parts;
        }
      }
    }
    // The nodes each atom spreads to, grouped by atom.
    int[] start = new int[size - total + 1];
    for (int e = 0; e < edges; e++) {
      start[from[e] - total + 1]++;
    }
    for (int a = 0; a < size - total; a++) {
      start[a + 1] += start[a];
    }
    int[] targets = new int[edges];
    int[] fill = start.clone();
    for (int e = 0; e < edges; e++) {
      targets[fill[from[e] - total]++] = to[e];
    }
    for (int head = 0; head < tail; head++) {
      int x = queue[head];
      if (x < total) {
        int next = up[x];
        if (next >= 0 && !marked[next]) {
          marked[next] = true;
          queue[tail++] = next;
        }
      } else {
        for (int t = start[x - total]; t < start[x - total + 1]; t++) {
          if (!marked[targets[t]]) {
            marked[targets[t]] = true;
            queue[tail++] = targets[t];
          }
        }
      }
    }
    boolean[][] result = new boolean[bodies][];
    for (int b = 0; b < bodies; b++) {
      result[b] = new boolean[offset[b + 1] - offset[b]];
      System.arraycopy(marked, offset[b], result[b], 0, result[b].length);
    }
    return result;
  }
}
