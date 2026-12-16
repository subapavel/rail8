package dev.rail8.jq.query.compile;

import dev.rail8.jq.query.analysis.CallGraph;
import dev.rail8.jq.query.analysis.CallKind;
import dev.rail8.jq.query.analysis.CallKinds;
import dev.rail8.jq.query.analysis.Facts;
import dev.rail8.jq.query.analysis.Licence;
import dev.rail8.jq.query.analysis.Numbering;
import dev.rail8.jq.query.analysis.Shape;
import dev.rail8.jq.query.internal.interpret.AdvanceOp;
import dev.rail8.jq.query.internal.interpret.AltBindOp;
import dev.rail8.jq.query.internal.interpret.AltOp;
import dev.rail8.jq.query.internal.interpret.Argument;
import dev.rail8.jq.query.internal.interpret.BindOp;
import dev.rail8.jq.query.internal.interpret.BindsOp;
import dev.rail8.jq.query.internal.interpret.BreakOp;
import dev.rail8.jq.query.internal.interpret.CallOp;
import dev.rail8.jq.query.internal.interpret.ClosureArgument;
import dev.rail8.jq.query.internal.interpret.CollectOp;
import dev.rail8.jq.query.internal.interpret.CommaOp;
import dev.rail8.jq.query.internal.interpret.ConstOp;
import dev.rail8.jq.query.internal.interpret.ForeachOp;
import dev.rail8.jq.query.internal.interpret.IdentityOp;
import dev.rail8.jq.query.internal.interpret.IfOp;
import dev.rail8.jq.query.internal.interpret.InPlace1Op;
import dev.rail8.jq.query.internal.interpret.InPlace2Op;
import dev.rail8.jq.query.internal.interpret.Intrinsic1Op;
import dev.rail8.jq.query.internal.interpret.Intrinsic2Op;
import dev.rail8.jq.query.internal.interpret.IntrinsicManyOp;
import dev.rail8.jq.query.internal.interpret.IntrinsicNOp;
import dev.rail8.jq.query.internal.interpret.IntrinsicOp;
import dev.rail8.jq.query.internal.interpret.JumpOp;
import dev.rail8.jq.query.internal.interpret.LabelOp;
import dev.rail8.jq.query.internal.interpret.LiftedFunction;
import dev.rail8.jq.query.internal.interpret.Op;
import dev.rail8.jq.query.internal.interpret.OuterVarOp;
import dev.rail8.jq.query.internal.interpret.ParamCallOp;
import dev.rail8.jq.query.internal.interpret.PathOfOp;
import dev.rail8.jq.query.internal.interpret.PipeOp;
import dev.rail8.jq.query.internal.interpret.ReduceOp;
import dev.rail8.jq.query.internal.interpret.ResultPath;
import dev.rail8.jq.query.internal.interpret.TryOp;
import dev.rail8.jq.query.internal.interpret.UpdateOp;
import dev.rail8.jq.query.internal.interpret.WalkUpdateOp;
import dev.rail8.jq.query.internal.interpret.VarOp;
import dev.rail8.jq.query.ir.Advance;
import dev.rail8.jq.query.ir.Alt;
import dev.rail8.jq.query.ir.AltBind;
import dev.rail8.jq.query.ir.Alternative;
import dev.rail8.jq.query.ir.Bind;
import dev.rail8.jq.query.ir.Binds;
import dev.rail8.jq.query.ir.Break;
import dev.rail8.jq.query.ir.Call;
import dev.rail8.jq.query.ir.Collect;
import dev.rail8.jq.query.ir.Comma;
import dev.rail8.jq.query.ir.Const;
import dev.rail8.jq.query.ir.Foreach;
import dev.rail8.jq.query.ir.Function;
import dev.rail8.jq.query.ir.Identity;
import dev.rail8.jq.query.ir.If;
import dev.rail8.jq.query.ir.Intrinsic;
import dev.rail8.jq.query.ir.Label;
import dev.rail8.jq.query.ir.Node;
import dev.rail8.jq.query.ir.ParamCall;
import dev.rail8.jq.query.ir.PathOf;
import dev.rail8.jq.query.ir.Pipe;
import dev.rail8.jq.query.ir.Program;
import dev.rail8.jq.query.ir.PathRule;
import dev.rail8.jq.query.ir.Reduce;
import dev.rail8.jq.query.ir.Tracking;
import dev.rail8.jq.query.ir.Try;
import dev.rail8.jq.query.ir.Update;
import dev.rail8.jq.query.ir.Var;
import dev.rail8.jq.query.run.Fn0;
import dev.rail8.jq.query.run.Fn1;
import dev.rail8.jq.query.run.Fn2;
import dev.rail8.jq.query.run.FnN;
import dev.rail8.jq.query.run.InPlace;
import dev.rail8.jq.query.run.Many;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * Compiles a program: verifies it, specialises it in the optimised compile and verifies it again, freezes it, finds its
 * facts, then builds the interpreter tree.
 *
 * <p>Each body, the main tree's or a function's, runs in a frame of its own: its slots, then a function's closure
 * cells. A closure argument that binds no slot runs in the frame it was written in, its defining frame,
 * and compiles there; one that binds slots runs in a frame of its own, cell 0 the link to its defining frame and its
 * slots from cell 1, so a slot of a frame further out is read through as many links as there are closures between.
 *
 * <p>A frame has hidden cells besides, after its other cells. A program that holds a PathOf or an Update has, in a
 * function's frame, first the cell of its input's path, then in every frame one cell per ITEM bind that runs in it,
 * which keeps the path of the bind's slot. Then, except in {@link CompileMode#COPY_ONLY}, come the owner cells: the cells
 * of each Update that runs in the frame, the first of which keeps the owner of the Update's writes, and one cell per
 * Reduce or Foreach that runs in it and owns what its runs build, which keeps the owner of the run. A closure argument
 * that binds no slot but holds an Update runs in a frame of its own, so the Update's cell is never in a frame the
 * closure only reads; a loop binds its state slot, so its closure always has a frame of its own.
 *
 * <p>An in-place Intrinsic that the facts license, STRINGS or SOLE, is built as a site that reads the owner cell of the
 * loop its licence names, a cell of its own frame, except in {@link CompileMode#COPY_ONLY}. A SOLE site passes no
 * {@link InPlace#SOLE} bit yet: no owner is retired where a value leaves its loop's chain, so no container may be
 * written in place, and the site writes strings only, as a STRINGS site does.
 *
 * <p>A Var of an ITEM bind's slot passes that path on only when nothing separates it from its bind: no PathOf body, no
 * Update lhs, no closure argument of a Call and no lifted function body lies between them. Everywhere else it is
 * untracked, so a path counts only under the PathOf or Update run that made it.
 */
public final class Compiler {
  /** The shell of each function of the program, made before any body is built, so a call links to its callee. */
  private final LiftedFunction[] shells;

  /** The slots each closure argument binds in its own text, by identity, as the verifier found them. */
  private final Map<Node, List<Integer>> closures;

  /** Where the node being built runs: its body's frame or a closure's. */
  private Region region;

  /**
   * A frame the nodes run in: a body's, whose slot s is cell s and whose closure parameter j is cell {@code base + j},
   * or a closure's, with the cell of each slot it binds and the region it was written in. {@code items} gives the
   * hidden cell of each slot an ITEM bind of the frame binds, and {@code owners} the owner cell of each Update of the
   * frame, by identity.
   */
  private record Region(Region outer, Map<Integer, Integer> cells, int base, Map<Integer, Integer> items, Map<Node, Integer> owners) {}

  /** Where a slot or closure parameter is: {@code level} links out from the running frame, at {@code cell}. */
  private record At(int level, int cell) {}

  /** The program's frames: each call's units and each closure argument's leaf-emit depth. */
  private final Nesting nesting;

  /** The freeze ids of the program's nodes, by which {@link #facts} are kept. */
  private final Numbering numbering;

  /** The facts each node's run form is read from. */
  private final Facts facts;

  /** The kind of each Call, by which a tail call is built as a jump. */
  private final CallKinds kinds;

  /** The body the node being built is in: -1 for the main tree, a function's place otherwise. */
  private int body;

  /** Whether the program holds a PathOf or an Update, so that its frames have hidden cells. */
  private final boolean paths;

  /**
   * Whether each Update and each owning loop keeps its owner in a hidden cell and licensed sites write in place: in
   * every mode but {@link CompileMode#COPY_ONLY}.
   */
  private final boolean owning;

  /** The slots of the ITEM binds in scope here that nothing separates from the node being built. */
  private Set<Integer> near = new HashSet<>();

  private Compiler(
      LiftedFunction[] shells, Map<Node, List<Integer>> closures, Nesting nesting, Numbering numbering, Facts facts, CallKinds kinds, boolean paths, boolean owning) {
    this.paths = paths;
    this.owning = owning;
    this.shells = shells;
    this.closures = closures;
    this.nesting = nesting;
    this.numbering = numbering;
    this.facts = facts;
    this.kinds = kinds;
  }

  /**
   * Compiles {@code root}, which has no parameter slot, in {@code mode}: {@link #compile(Node, int, CompileMode)} with
   * none.
   *
   * @throws IllegalStateException when the tree breaks a rule of the IR
   */
  public static Executable compile(Node root, CompileMode mode) {
    return compile(root, 0, mode);
  }

  /**
   * Compiles {@code root} in {@code mode}, with slots {@code 0 .. parameters - 1} its parameter slots: the
   * program of {@code root} and no function, {@link #compile(Program, int, CompileMode)}.
   *
   * @throws IllegalStateException when the tree breaks a rule of the IR
   */
  public static Executable compile(Node root, int parameters, CompileMode mode) {
    return compile(new Program(root, List.of()), parameters, mode);
  }

  /**
   * Compiles {@code program} in {@code mode}, with slots {@code 0 .. parameters - 1} of its main tree its parameter
   * slots: in scope everywhere in the main tree, bound by no node, and set by each run from its parameters.
   * {@link #compile(Program, int, CompileMode, int)} under {@link Specialiser#SPECIALISE_CAP}.
   *
   * @throws IllegalStateException when the program breaks a rule of the IR
   */
  public static Executable compile(Program program, int parameters, CompileMode mode) {
    return compile(program, parameters, mode, Specialiser.SPECIALISE_CAP);
  }

  /**
   * {@link #compile(Program, int, CompileMode)} with the specialisation cap {@code cap}. The order is verify, specialise,
   * verify, freeze, facts, build: {@link CompileMode#OPTIMISED} specialises the program under
   * {@code cap}, verifies the result again and analyses it; {@link CompileMode#CONSERVATIVE} makes no copy and keeps
   * every fact at its safe value, and {@link CompileMode#COPY_ONLY} compiles as it does, with no owner cell. The
   * interpreter reads two things from the facts, over the frozen program's
   * numbering, so a copy's nodes take their own: each node's run form, value form only where the
   * optimised facts allow it, and each Call's kind ({@link CallKinds}), a jump only for a tail kind, which
   * only the optimised compile stores. The executable runs the frozen program and carries it
   * ({@link Frozen}).
   *
   * @throws IllegalStateException when the program breaks a rule of the IR
   */
  static Executable compile(Program program, int parameters, CompileMode mode, int cap) {
    IrVerifier.Layout verified = IrVerifier.verify(program, parameters);
    Specialiser.Result pass = mode == CompileMode.OPTIMISED ? Specialiser.specialise(program, parameters, verified, cap) : Specialiser.none(program, verified);
    IrVerifier.Layout layout = pass.layout();
    Program frozen = pass.program();
    Numbering numbering = Numbering.of(frozen);
    CallGraph graph = CallGraph.of(frozen, numbering);
    Facts facts = mode == CompileMode.OPTIMISED ? Facts.optimised(numbering, graph) : Facts.conservative(numbering);
    CallKinds kinds = mode == CompileMode.OPTIMISED ? CallKinds.optimised(numbering, graph, facts) : CallKinds.conservative(numbering, graph);
    int[] slots = layout.slots();
    List<Function> functions = frozen.functions();
    boolean paths = holdsPaths(numbering, functions.size());
    boolean owning = mode != CompileMode.COPY_ONLY && numbering.holdsLoopOrUpdate();
    LiftedFunction[] shells = new LiftedFunction[functions.size()];
    List<Map<Integer, Integer>> items = new ArrayList<>();
    List<Map<Node, Integer>> owners = new ArrayList<>();
    for (int i = 0; i < shells.length; i++) {
      Function f = functions.get(i);
      int first = slots[i + 1] + f.closures() + (paths ? 1 : 0);
      Map<Integer, Integer> own = paths ? items(f.body(), first) : Map.of();
      Map<Node, Integer> updates = owning ? owners(f.body(), first + own.size(), facts, numbering, i) : Map.of();
      items.add(own);
      owners.add(updates);
      shells[i] = new LiftedFunction(slots[i + 1], f.closures(), (paths ? 1 : 0) + own.size() + hidden(updates, facts, numbering, i), paths);
    }
    Nesting nesting = Nesting.of(frozen, graph, kinds, paths);
    Compiler compiler = new Compiler(shells, layout.closures(), nesting, numbering, facts, kinds, paths, owning);
    for (int i = 0; i < shells.length; i++) {
      compiler.region = new Region(null, null, slots[i + 1], items.get(i), owners.get(i));
      compiler.body = i;
      shells[i].define(compiler.apart(functions.get(i).body()));
    }
    Map<Integer, Integer> main = paths ? items(frozen.main(), slots[0]) : Map.of();
    Map<Node, Integer> mainOwners = owning ? owners(frozen.main(), slots[0] + main.size(), facts, numbering, -1) : Map.of();
    compiler.region = new Region(null, null, slots[0], main, mainOwners);
    compiler.body = -1;
    Frozen record = new Frozen(frozen, numbering, graph, pass.origin(), pass.specialised(), pass.refused());
    return new Executable(
        compiler.apart(frozen.main()), slots[0] + main.size() + hidden(mainOwners, facts, numbering, -1), parameters, facts, kinds, nesting, record);
  }

  /** Whether any body of the program {@code numbering} numbers, with {@code functions} functions, holds a PathOf or an Update. */
  private static boolean holdsPaths(Numbering numbering, int functions) {
    for (int body = -1; body < functions; body++) {
      for (Node node : numbering.nodes(body)) {
        if (node instanceof PathOf || node instanceof Update) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * The hidden cell of each slot an ITEM bind of the frame of {@code root} binds, from {@code first} on in the walk's
   * order; a Call's closure arguments have frames of their own, and are not walked.
   */
  private static Map<Integer, Integer> items(Node root, int first) {
    Map<Integer, Integer> cells = new HashMap<>();
    Deque<Node> pending = new ArrayDeque<>();
    pending.push(root);
    while (!pending.isEmpty()) {
      Node node = pending.pop();
      if (node instanceof Bind b && b.tracking() == Tracking.ITEM) {
        cells.put(b.slot(), first + cells.size());
      }
      for (Node part : Nesting.parts(node)) {
        pending.push(part);
      }
    }
    return cells;
  }

  /**
   * The first owner cell of each Update and each owning Reduce or Foreach of the frame of {@code root}, of the body
   * {@code body} (-1 for the main tree), by identity, from {@code first} on in the walk's order: each Update takes the
   * cells its shape needs ({@link IrVerifier#hiddenCells}), and each loop the facts give OWNS one. A Call's closure
   * arguments run in frames of their own or in no owner's frame, and are not walked.
   */
  private static Map<Node, Integer> owners(Node root, int first, Facts facts, Numbering numbering, int body) {
    Map<Node, Integer> cells = new IdentityHashMap<>();
    int next = first;
    Deque<Node> pending = new ArrayDeque<>();
    pending.push(root);
    while (!pending.isEmpty()) {
      Node node = pending.pop();
      int taken = cells(node, facts, numbering, body);
      if (taken > 0) {
        cells.put(node, next);
        next += taken;
      }
      for (Node part : Nesting.parts(node)) {
        pending.push(part);
      }
    }
    return cells;
  }

  /** The owner cells {@code node} of the body {@code body} takes: an Update's by its shape, an owning loop's one, else 0. */
  private static int cells(Node node, Facts facts, Numbering numbering, int body) {
    return switch (node) {
      case Update u -> IrVerifier.hiddenCells(shape(facts, numbering, body, u), u.lhs());
      case Reduce _, Foreach _ -> facts.licence(body, numbering.id(node)) == Licence.OWNS ? 1 : 0;
      default -> 0;
    };
  }

  /** The number of owner cells the nodes {@code owners}, of the body {@code body}, take together. */
  private static int hidden(Map<Node, Integer> owners, Facts facts, Numbering numbering, int body) {
    int cells = 0;
    for (Node node : owners.keySet()) {
      cells += cells(node, facts, numbering, body);
    }
    return cells;
  }

  /** The path shape of the Update {@code u} of the body {@code body}: TRACKED where the facts keep none. */
  private static Shape shape(Facts facts, Numbering numbering, int body, Update u) {
    Shape shape = facts.shape(body, numbering.id(u));
    return shape == null ? Shape.TRACKED : shape;
  }

  /** The op of {@code node}, built in its run form. */
  private Op interpreter(Node node) {
    boolean value = RunForm.of(facts, body, numbering.id(node)) == RunForm.VALUE;
    return switch (node) {
      case Identity _ -> new IdentityOp(value);
      case Const c -> new ConstOp(value, c.value());
      case Pipe p -> new PipeOp(value, interpreter(p.left()), interpreter(p.right()));
      case Comma c -> new CommaOp(value, interpreter(c.left()), interpreter(c.right()));
      case Bind b -> bind(value, b);
      case Binds b -> binds(value, b);
      case Var v -> variable(value, v);
      case Intrinsic i -> intrinsic(value, i);
      case Collect c -> new CollectOp(value, interpreter(c.body()), c.collector());
      case If i -> new IfOp(value, interpreter(i.cond()), tail(i.cond()), interpreter(i.then()), interpreter(i.otherwise()), i.truth());
      case Alt a -> new AltOp(value, interpreter(a.left()), interpreter(a.right()), a.truth());
      case AltBind a -> altBind(a);
      case Try t -> new TryOp(value, interpreter(t.body()), interpreter(t.handler()));
      case Label l -> new LabelOp(value, frameCell(l.slot()), interpreter(l.body()));
      case Break b -> {
        At at = at(b.slot());
        yield new BreakOp(at.level(), at.cell());
      }
      case Reduce r -> new ReduceOp(value, interpreter(r.init()), frameCell(r.slot()), interpreter(r.each()), region.owners().getOrDefault(r, -1));
      case Foreach f -> new ForeachOp(value, interpreter(f.init()), frameCell(f.slot()), interpreter(f.each()), region.owners().getOrDefault(f, -1));
      case Advance a -> new AdvanceOp(value, frameCell(a.slot()), interpreter(a.update()));
      case Call c -> call(value, c);
      case ParamCall p -> {
        At at = parameter(p.param());
        yield new ParamCallOp(at.level(), at.cell(), nesting.units(p), nesting.starterUnits());
      }
      case PathOf p -> new PathOfOp(value, apart(p.body()), p.paths());
      case Update u -> update(value, u);
    };
  }

  /**
   * The Update {@code u} in the run form {@code value}: a FIXED or WALK one walks its lhs's chain, with the hidden cells
   * the verifier checks against its shape; any other, and every one under the copy-only compile, tracks its lhs's paths,
   * its owner in its cell, or with none.
   */
  private Op update(boolean value, Update u) {
    int owner = region.owners().getOrDefault(u, -1);
    Shape shape = owner < 0 ? Shape.TRACKED : shape(facts, numbering, body, u);
    if (shape == Shape.TRACKED) {
      return u.kind() == Update.Kind.MODIFY
          ? UpdateOp.modify(value, apart(u.lhs()), interpreter(u.rhs()), u.paths(), owner)
          : UpdateOp.assign(value, apart(u.lhs()), argument(u.rhs()), u.paths(), owner);
    }
    Chain chain = new Chain();
    int[] leaf = chain.of(u.lhs(), ROOT);
    WalkUpdateOp.Code[] code = chain.code.toArray(WalkUpdateOp.Code[]::new);
    WalkUpdateOp op =
        u.kind() == Update.Kind.MODIFY
            ? WalkUpdateOp.modify(value, code, leaf, interpreter(u.rhs()), u.paths(), owner)
            : WalkUpdateOp.assign(value, code, leaf, argument(u.rhs()), u.paths(), owner);
    IrVerifier.checkHiddenCells(u, shape, op.cells());
    return op;
  }

  /** The levels a chain's first step may read from: the root alone. */
  private static final int[] ROOT = {-1};

  /**
   * The code of a FIXED or WALK chain, in its order: each step takes the next level and, an iterate, the next cursor;
   * a Bind or Binds binds each key before its body; a guard's condition comes first, then its then branch ending in a
   * jump past the else branch, then its else branch. Each part's sets of levels are ascending, -1 for the root.
   */
  private final class Chain {
    final List<WalkUpdateOp.Code> code = new ArrayList<>();
    private int levels;
    private int cursors;

    /** Appends the code of the chain {@code node} read below the levels {@code from}; returns the levels it ends below. */
    int[] of(Node node, int[] from) {
      Node n = node;
      int[] at = from;
      while (n instanceof Pipe || n instanceof Bind || n instanceof Binds) {
        if (n instanceof Pipe p) {
          at = of(p.left(), at);
          n = p.right();
        } else if (n instanceof Bind b) {
          code.add(WalkUpdateOp.Code.bind(apart(b.value()), frameCell(b.slot())));
          n = b.body();
        } else {
          Binds b = (Binds) n;
          for (int k = 0; k < b.values().size(); k++) {
            code.add(WalkUpdateOp.Code.bind(apart(b.values().get(k)), frameCell(b.slots().get(k))));
          }
          n = b.body();
        }
      }
      return switch (n) {
        case Intrinsic i -> step(i, at);
        case If f -> guard(f, at);
        default -> at;
      };
    }

    private int[] step(Intrinsic i, int[] from) {
      int level = levels++;
      Argument[] args = new Argument[i.args().size()];
      for (int k = 0; k < args.length; k++) {
        args[k] = argument(i.args().get(k));
      }
      if (i.op().form() instanceof Many many) {
        code.add(WalkUpdateOp.Code.iterate(level, many, args, from, cursors++));
      } else {
        code.add(WalkUpdateOp.Code.step(level, i.op().form(), args, from, i.op().facts().path() == PathRule.DYNAMIC));
      }
      return new int[] {level};
    }

    private int[] guard(If f, int[] from) {
      int at = code.size();
      code.add(null);
      int thenFrom = levels;
      int[] then = branch(f.then(), from);
      int thenTo = levels;
      int jump = code.size();
      code.add(null);
      int otherwise = code.size();
      int elseFrom = levels;
      int[] other = branch(f.otherwise(), from);
      code.set(at, WalkUpdateOp.Code.guard(apart(f.cond()), f.truth(), otherwise, thenFrom, thenTo, elseFrom, levels));
      code.set(jump, WalkUpdateOp.Code.jump(code.size()));
      return union(then, other);
    }

    /** A guard's branch: a chain, or an Intrinsic of path rule NONE, which ends no chain. */
    private int[] branch(Node node, int[] from) {
      if (node instanceof Intrinsic i && i.op().facts().path() == PathRule.NONE) {
        code.add(WalkUpdateOp.Code.noPath(apart(node)));
        return new int[0];
      }
      return of(node, from);
    }

    private static int[] union(int[] a, int[] b) {
      return IntStream.concat(IntStream.of(a), IntStream.of(b)).distinct().sorted().toArray();
    }
  }

  /** The op of {@code node}, built with no ITEM bind of the nodes around it near. */
  private Op apart(Node node) {
    Set<Integer> outer = near;
    near = new HashSet<>();
    Op op = interpreter(node);
    near = outer;
    return op;
  }

  /** The Bind {@code b} in the run form {@code value}; an ITEM bind's slot is near in its body. */
  private Op bind(boolean value, Bind b) {
    Op bound = interpreter(b.value());
    boolean item = b.tracking() == Tracking.ITEM && near.add(b.slot());
    Op body = interpreter(b.body());
    if (item) {
      near.remove(b.slot());
    }
    return new BindOp(value, bound, b.tracking() != Tracking.VALUE, frameCell(b.slot()), region.items().getOrDefault(b.slot(), -1), body);
  }

  /** The cell of {@code slot}, which a node of the running frame binds (the verifier keeps a loop's Advance in it). */
  private int frameCell(int slot) {
    return region.cells() == null ? slot : region.cells().get(slot);
  }

  /** Where {@code slot}, in scope here, is: in the running frame, or in the frame of the innermost region binding it. */
  private At at(int slot) {
    int level = 0;
    Region r = region;
    while (r.cells() != null) {
      Integer cell = r.cells().get(slot);
      if (cell != null) {
        return new At(level, cell);
      }
      r = r.outer();
      level++;
    }
    return new At(level, slot);
  }

  /** Where the closure parameter {@code param} of the function whose body this is lies: a cell after its slots. */
  private At parameter(int param) {
    int level = 0;
    Region r = region;
    while (r.cells() != null) {
      r = r.outer();
      level++;
    }
    return new At(level, r.base() + param);
  }

  /**
   * The hidden cell that keeps the path of {@code slot}, in scope here: the cell of the ITEM bind that binds it when that
   * bind is near, which puts it in the running frame, or -1, as in a program without hidden cells.
   */
  private int pathCell(int slot) {
    return near.contains(slot) ? region.items().getOrDefault(slot, -1) : -1;
  }

  /**
   * A Var in the run form {@code value}: its slot in the running frame, or in a frame further out, and the cell of its
   * path when an ITEM bind binds it and is near.
   */
  private Op variable(boolean value, Var v) {
    At at = at(v.slot());
    int path = pathCell(v.slot());
    return at.level() == 0 ? new VarOp(value, at.cell(), path) : new OuterVarOp(value, at.level(), at.cell(), path);
  }

  /**
   * The Call {@code c} of its function's shell, in the run form {@code value}: its values read here, and each closure
   * written here or, a bare ParamCall, the caller's closure passed on. A tail call, TAIL_SELF or TAIL_GROUP, is a jump,
   * whose written closures read no cell here and are bound with no defining frame.
   */
  private Op call(boolean value, Call c) {
    List<Node> nodes = c.values();
    Argument[] values = new Argument[nodes.size()];
    for (int k = 0; k < values.length; k++) {
      values[k] = argument(nodes.get(k));
    }
    CallKind kind = kinds.kind(body, numbering.id(c));
    boolean jump = kind == CallKind.TAIL_SELF || kind == CallKind.TAIL_GROUP;
    List<Node> written = c.closures();
    ClosureArgument[] closures = new ClosureArgument[written.size()];
    for (int j = 0; j < closures.length; j++) {
      closures[j] = closure(written.get(j), jump);
    }
    if (jump) {
      return new JumpOp(value, shells[c.fn()], closures, values, shells[body].pathCell());
    }
    return new CallOp(value, shells[c.fn()], closures, values, nesting.units(c), nesting.starterUnits());
  }

  /**
   * A closure argument: a bare ParamCall passed on; a body that binds no slot and keeps no owner built here, in its
   * defining frame; any other built in a region of its own, cell 0 the link, its slots from cell 1, then its hidden
   * cells. At a jump ({@code closed}) a written one is bound once, with no defining frame.
   */
  private ClosureArgument closure(Node body, boolean closed) {
    if (body instanceof ParamCall p) {
      At at = parameter(p.param());
      return ClosureArgument.passed(at.level(), at.cell());
    }
    List<Integer> own = closures.get(body);
    long emitDepth = nesting.emitDepth(body);
    int cells = 0;
    Op op;
    Map<Node, Integer> updates = owning ? owners(body, 0, facts, numbering, this.body) : Map.of();
    if (own.isEmpty() && updates.isEmpty()) {
      op = apart(body);
    } else {
      Map<Integer, Integer> at = new HashMap<>();
      for (int slot : own) {
        at.put(slot, at.size() + 1);
      }
      Map<Integer, Integer> items = paths ? items(body, own.size() + 1) : Map.of();
      Map<Node, Integer> owners = owning ? owners(body, own.size() + 1 + items.size(), facts, numbering, this.body) : Map.of();
      cells = own.size() + 1 + items.size() + hidden(owners, facts, numbering, this.body);
      Region outer = region;
      region = new Region(outer, at, 0, items, owners);
      op = apart(body);
      region = outer;
    }
    return closed ? ClosureArgument.closed(op, cells, emitDepth) : ClosureArgument.written(op, cells, emitDepth);
  }

  /**
   * The Binds {@code b} in the run form {@code value}, its values built in a loop, so the build does not go deeper with
   * their number.
   */
  private Op binds(boolean value, Binds b) {
    List<Node> values = b.values();
    Op[] ops = new Op[values.size()];
    boolean[] tails = new boolean[ops.length];
    for (int k = 0; k < ops.length; k++) {
      ops[k] = interpreter(values.get(k));
      tails[k] = tail(values.get(k));
    }
    boolean[] tracked = new boolean[ops.length];
    for (int k = 0; k < ops.length; k++) {
      tracked[k] = b.trackings().get(k) != Tracking.VALUE;
    }
    return new BindsOp(value, ops, tails, tracked, frameCells(b.slots()), interpreter(b.body()));
  }

  /**
   * Whether {@code node} is a tail emitter, decided by its kind alone: an Identity, a Const, a Var, an
   * Intrinsic of a one-result call form, or a Pipe, If, Bind or Binds whose parts are all tail emitters. Such a node
   * gives one result at most and holds no Break, so it never breaks out. Every other kind, a Break and a
   * Call among them, is none.
   */
  static boolean tail(Node node) {
    return switch (node) {
      case Identity _ -> true;
      case Const _ -> true;
      case Var _ -> true;
      case Intrinsic i -> !(i.op().form() instanceof Many);
      case Pipe p -> tail(p.left()) && tail(p.right());
      case If i -> tail(i.cond()) && tail(i.then()) && tail(i.otherwise());
      case Bind b -> tail(b.value()) && tail(b.body());
      case Binds b -> b.values().stream().allMatch(Compiler::tail) && tail(b.body());
      // False is safe for any kind: a node not taken for a tail emitter runs in push form, which is right for every
      // node and only runs the rest inside its emit, one recursion deeper. True is safe only for the kinds above.
      default -> false;
    };
  }

  /** The chain {@code a}, its lists as the arrays the run reads, each from-slot read where it is or a constant null. */
  private Op altBind(AltBind a) {
    List<Alternative> alternatives = a.alternatives();
    Op[] matches = new Op[alternatives.size()];
    Argument[][] from = new Argument[matches.length][];
    for (int k = 0; k < matches.length; k++) {
      matches[k] = interpreter(alternatives.get(k).match());
      List<Integer> slots = alternatives.get(k).from();
      from[k] = new Argument[slots.size()];
      for (int g = 0; g < from[k].length; g++) {
        int slot = slots.get(g);
        if (slot == Alternative.NULL) {
          from[k][g] = Argument.constant(null);
        } else {
          At at = at(slot);
          from[k][g] = Argument.slot(at.level(), at.cell());
        }
      }
    }
    return new AltBindOp(interpreter(a.value()), a.tracking() != Tracking.VALUE, frameCell(a.slot()), matches, from, frameCells(a.slots()), interpreter(a.body()));
  }

  /** The cells of {@code slots}, each bound by a node of the running frame. */
  private int[] frameCells(List<Integer> slots) {
    int[] cells = new int[slots.size()];
    for (int i = 0; i < cells.length; i++) {
      cells[i] = frameCell(slots.get(i));
    }
    return cells;
  }

  /**
   * The call of {@code i} in its call form and the run form {@code value}, with the arity and the atomic arguments the
   * verifier checked; a Many is never value form.
   */
  private Op intrinsic(boolean value, Intrinsic i) {
    List<Node> nodes = i.args();
    Argument[] args = new Argument[nodes.size()];
    for (int k = 0; k < args.length; k++) {
      args[k] = argument(nodes.get(k));
    }
    PathRule path = i.op().facts().path();
    ResultPath rule = resultPath(path);
    int owner = site(i);
    if (owner >= 0) {
      return switch (i.op().form()) {
        case Fn1 fn -> new InPlace1Op(value, fn, args[0], rule, owner, 0);
        case Fn2 fn -> new InPlace2Op(value, fn, args[0], args[1], rule, owner, 0);
        default -> throw new IllegalStateException("the in-place site at bytes " + i.source() + " is of " + i.op().name() + ", neither an Fn1 nor an Fn2 form");
      };
    }
    return switch (i.op().form()) {
      case Fn0 fn -> new IntrinsicOp(value, fn, rule);
      case Fn1 fn -> new Intrinsic1Op(value, fn, args[0], rule);
      case Fn2 fn -> new Intrinsic2Op(value, fn, args[0], args[1], rule);
      case FnN fn -> new IntrinsicNOp(value, fn, args, path == PathRule.SAME);
      case Many many -> new IntrinsicManyOp(many, args, rule);
    };
  }

  /**
   * The owner cell a licensed in-place Intrinsic {@code i} reads: the cell of the loop its activation names, in the
   * running frame; -1 for an Intrinsic the facts do not license, and for every one in the copy-only compile.
   *
   * @throws IllegalStateException when that loop keeps no owner cell in the running frame
   */
  private int site(Intrinsic i) {
    if (!owning) {
      return -1;
    }
    int id = numbering.id(i);
    Licence licence = facts.licence(body, id);
    if (licence != Licence.STRINGS && licence != Licence.SOLE) {
      return -1;
    }
    Integer cell = region.owners().get(numbering.nodes(body).get(facts.activation(body, id)));
    if (cell == null) {
      throw new IllegalStateException("the in-place site at bytes " + i.source() + " has no owner cell of its loop in its frame");
    }
    return cell;
  }

  /** The result path of an operation's path rule {@code rule}: every rule that adds a key to the input's path steps. */
  private static ResultPath resultPath(PathRule rule) {
    return switch (rule) {
      case NONE -> ResultPath.UNTRACKED;
      case SAME -> ResultPath.SAME;
      case KEY, INDEX, ALL, DYNAMIC, SLICE -> ResultPath.STEP;
      case KEY_LIST -> ResultPath.KEY_LIST;
    };
  }

  /**
   * An atomic argument: a Var's slot where it is, a Const's value, or else an Identity's input, the only other kind the
   * verifier lets through.
   */
  private Argument argument(Node a) {
    return switch (a) {
      case Var v -> {
        At at = at(v.slot());
        yield Argument.slot(at.level(), at.cell());
      }
      case Const c -> Argument.constant(c.value());
      default -> Argument.input();
    };
  }
}
