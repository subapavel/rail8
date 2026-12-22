package dev.rail8.xslt.ir;

import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xpath.Axis;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Rewrites the IR into a cheaper equivalent:
 * <ul>
 *   <li>an operation whose operands are all constants, and a call of a function whose result depends on its arguments
 *       alone, is evaluated at build when that succeeds; when it fails, under the build's own limits or with an error,
 *       it is left to the run;</li>
 *   <li>a conditional with a constant condition becomes the branch it takes;</li>
 *   <li>{@code descendant-or-self::node()/child::t} becomes {@code descendant::t} when the second step has no
 *       predicate;</li>
 *   <li>a path whose steps are all axis steps and give their nodes in document order without duplicates is marked as
 *       needing no sort.</li>
 * </ul>
 * Chains are rewritten in loops; the walk recurses only into nesting.
 */
public final class Optimizer {

    /** Evaluates an expression whose operands are constants; null when it cannot at build. */
    private final Function<Expr, Sequence> fold;

    /** Called every {@link Lower#CHECK_EVERY} nodes; it throws to end the build. */
    private final Runnable check;
    private long nodes;

    public Optimizer(Function<Expr, Sequence> fold, Runnable check) {
        this.fold = fold;
        this.check = check;
    }

    public Expr optimize(Expr e) {
        if (++nodes % Lower.CHECK_EVERY == 0) check.run();
        return switch (e) {
            case Expr.Const c -> c;
            case Expr.Local l -> l;
            case Expr.Global g -> g;
            case Expr.ContextItem c -> c;
            case Expr.Root r -> r;
            case Expr.ConstructorRef r -> r;
            case Expr.FunctionRef r -> r;
            case Expr.Step s -> new Expr.Step(s.at(), s.axis(), s.test(), all(s.predicates()));
            case Expr.Path p -> path(p);
            case Expr.SimpleMap m -> new Expr.SimpleMap(m.at(), optimize(m.first()), all(m.rest()));
            case Expr.Postfix p -> postfix(p);
            case Expr.Lookup l -> new Expr.Lookup(l.at(), l.key() == null ? null : optimize(l.key()));
            case Expr.Seq s -> seq(s);
            case Expr.Arith a -> tryFold(new Expr.Arith(a.at(), optimize(a.first()), links(a.rest())));
            case Expr.Logic l -> tryFold(new Expr.Logic(l.at(), l.and(), all(l.items())));
            case Expr.Concat c -> tryFold(new Expr.Concat(c.at(), all(c.items())));
            case Expr.SetOp s -> new Expr.SetOp(s.at(), optimize(s.first()), links(s.rest()));
            case Expr.Compare c -> tryFold(new Expr.Compare(c.at(), c.op(), optimize(c.left()), optimize(c.right())));
            case Expr.Range r -> new Expr.Range(r.at(), optimize(r.from()), optimize(r.to()));
            case Expr.Negate n -> tryFold(new Expr.Negate(n.at(), n.minus(), optimize(n.operand())));
            case Expr.Flwor f -> new Expr.Flwor(f.at(), clauses(f.clauses()), optimize(f.result()));
            case Expr.Quantified q -> new Expr.Quantified(q.at(), q.every(), clauses(q.clauses()), optimize(q.test()));
            case Expr.If i -> conditional(i);
            case Expr.InstanceOf i -> tryFold(new Expr.InstanceOf(i.at(), optimize(i.operand()), i.type()));
            case Expr.Treat t -> new Expr.Treat(t.at(), optimize(t.operand()), t.type());
            case Expr.Castable c -> tryFold(new Expr.Castable(c.at(), optimize(c.operand()), c.type(), c.optional()));
            case Expr.Cast c -> tryFold(new Expr.Cast(c.at(), optimize(c.operand()), c.type(), c.optional()));
            case Expr.Call c -> call(c);
            case Expr.Arrow a -> arrow(a);
            case Expr.Inline f -> new Expr.Inline(f.at(), f.paramNames(), f.paramTypes(), f.result(), f.frameSize(), f.captured(),
                    f.into(), optimize(f.body()));
            case Expr.MapConstructor m -> new Expr.MapConstructor(m.at(), all(m.keys()), all(m.values()));
            case Expr.ArrayConstructor a -> new Expr.ArrayConstructor(a.at(), all(a.members()), a.curly());
        };
    }

    private List<Expr> all(List<Expr> list) {
        List<Expr> out = new ArrayList<>(list.size());
        for (Expr e : list) out.add(e == null ? null : optimize(e));
        return out;
    }

    private List<Expr.Link> links(List<Expr.Link> list) {
        List<Expr.Link> out = new ArrayList<>(list.size());
        for (Expr.Link l : list) out.add(new Expr.Link(l.at(), l.op(), optimize(l.operand())));
        return out;
    }

    private List<Expr.Clause> clauses(List<Expr.Clause> list) {
        List<Expr.Clause> out = new ArrayList<>(list.size());
        for (Expr.Clause c : list) out.add(new Expr.Clause(c.at(), c.let(), c.slot(), optimize(c.value())));
        return out;
    }

    private Expr postfix(Expr.Postfix p) {
        List<Expr.Suffix> out = new ArrayList<>(p.suffixes().size());
        for (Expr.Suffix s : p.suffixes()) {
            out.add(switch (s) {
                case Expr.Filter f -> new Expr.Filter(f.at(), optimize(f.test()));
                case Expr.DynamicCall d -> new Expr.DynamicCall(d.at(), all(d.args()));
                case Expr.Lookup l -> new Expr.Lookup(l.at(), l.key() == null ? null : optimize(l.key()));
            });
        }
        return new Expr.Postfix(p.at(), optimize(p.base()), out);
    }

    private Expr seq(Expr.Seq s) {
        List<Expr> items = all(s.items());
        List<Item> values = new ArrayList<>();
        for (Expr e : items) {
            if (!(e instanceof Expr.Const c) || c.value().count() > 64) return new Expr.Seq(s.at(), items);
            SequenceIterator it = c.value().iterate();
            for (Item i; (i = it.next()) != null; ) values.add(i);
        }
        return new Expr.Const(s.at(), values.size() == 1 ? values.getFirst() : Items.of(values));
    }

    private Expr conditional(Expr.If i) {
        Expr condition = optimize(i.condition());
        Expr then = optimize(i.then());
        Expr otherwise = optimize(i.otherwise());
        if (condition instanceof Expr.Const) {
            Sequence b = fold.apply(new Expr.If(i.at(), condition, new Expr.Const(i.at(), dev.rail8.xslt.xdm.BooleanValue.TRUE),
                    new Expr.Const(i.at(), dev.rail8.xslt.xdm.BooleanValue.FALSE)));
            if (b != null && b.first() instanceof dev.rail8.xslt.xdm.BooleanValue v) return v.value() ? then : otherwise;
        }
        return new Expr.If(i.at(), condition, then, otherwise);
    }

    private Expr call(Expr.Call c) {
        List<Expr> args = all(c.args());
        Expr.Call out = new Expr.Call(c.at(), c.function(), args);
        if (!c.function().foldable()) return out;
        for (Expr a : args) if (!(a instanceof Expr.Const)) return out;
        Sequence v = fold.apply(out);
        return v == null || v.count() > 64 ? out : new Expr.Const(c.at(), v);
    }

    private Expr arrow(Expr.Arrow a) {
        List<Expr.Applied> calls = new ArrayList<>(a.calls().size());
        for (Expr.Applied ap : a.calls()) {
            calls.add(new Expr.Applied(ap.at(), ap.function(), ap.dynamic() == null ? null : optimize(ap.dynamic()), all(ap.args())));
        }
        return new Expr.Arrow(a.at(), optimize(a.base()), calls);
    }

    /** {@code e}, whose operands are all constants, evaluated; {@code e} itself when they are not or it fails. */
    private Expr tryFold(Expr e) {
        boolean constant = switch (e) {
            case Expr.Arith a -> a.first() instanceof Expr.Const && a.rest().stream().allMatch(l -> l.operand() instanceof Expr.Const);
            case Expr.Logic l -> l.items().stream().allMatch(x -> x instanceof Expr.Const);
            case Expr.Concat c -> c.items().stream().allMatch(x -> x instanceof Expr.Const);
            case Expr.Compare c -> c.left() instanceof Expr.Const && c.right() instanceof Expr.Const;
            case Expr.Negate n -> n.operand() instanceof Expr.Const;
            case Expr.InstanceOf i -> i.operand() instanceof Expr.Const;
            case Expr.Castable c -> c.operand() instanceof Expr.Const;
            case Expr.Cast c -> c.operand() instanceof Expr.Const;
            default -> false;
        };
        if (!constant) return e;
        Sequence v = fold.apply(e);
        return v == null || v.count() > 64 ? e : new Expr.Const(e.at(), v);
    }

    private Expr path(Expr.Path p) {
        Expr first = optimize(p.first());
        List<Expr> steps = new ArrayList<>(p.steps().size());
        for (Expr s : p.steps()) {
            Expr o = optimize(s);
            if (o instanceof Expr.Step step && step.axis() == Axis.CHILD && step.predicates().isEmpty() && !steps.isEmpty()
                    && steps.getLast() instanceof Expr.Step prev && prev.axis() == Axis.DESCENDANT_OR_SELF
                    && prev.predicates().isEmpty() && prev.test() instanceof ItemType.AnyNode) {
                steps.set(steps.size() - 1, new Expr.Step(prev.at(), Axis.DESCENDANT, step.test(), List.of()));
            } else {
                steps.add(o);
            }
        }
        if (steps.isEmpty()) return first;
        boolean sorted = !ordered(first, steps, steps.size()) && !atomic(steps.getLast());
        return new Expr.Path(p.at(), first, steps, sorted);
    }

    /**
     * Whether {@code e} gives atomic values only, whatever its operands: the last step of a path that does gives them in
     * the order it makes them, with no sort.
     */
    private static boolean atomic(Expr e) {
        return e instanceof Expr.Arith || e instanceof Expr.Negate || e instanceof Expr.Compare || e instanceof Expr.Logic
                || e instanceof Expr.Concat || e instanceof Expr.Range || e instanceof Expr.InstanceOf
                || e instanceof Expr.Castable || e instanceof Expr.Cast;
    }

    /**
     * What is known of a sequence of nodes: at most one; in document order without duplicates; none an ancestor of
     * another; without duplicates.
     */
    private static final int SINGLE = 1, ORDERED = 2, PEERS = 4, DISTINCT = 8;

    /**
     * Whether {@code first} followed by the first {@code n} of {@code steps} gives nodes in document order without
     * duplicates, so that no sort is needed; each step marked by {@link #deduplicated} is given its input sorted.
     */
    public static boolean ordered(Expr first, List<Expr> steps, int n) {
        return (walk(first, steps, n, null) & ORDERED) != 0;
    }

    /**
     * The steps whose input may hold duplicates, which are sorted into document order without them before the step is
     * applied: otherwise each step could multiply them, and a chain of steps grow without bound.
     */
    public static boolean[] deduplicated(Expr first, List<Expr> steps) {
        boolean[] out = new boolean[steps.size()];
        walk(first, steps, steps.size(), out);
        return out;
    }

    private static int walk(Expr first, List<Expr> steps, int n, boolean[] sorted) {
        // the root and the context item are one node, and a first step from the context item is a step from one node
        int one = SINGLE | ORDERED | PEERS | DISTINCT;
        int known = first instanceof Expr.Root || first instanceof Expr.ContextItem ? one
                : first instanceof Expr.Step s ? after(one, s.axis()) : DISTINCT;
        for (int i = 0; i < n; i++) {
            if ((known & DISTINCT) == 0) {
                if (sorted != null) sorted[i] = true;
                known = ORDERED | DISTINCT;
            }
            known = steps.get(i) instanceof Expr.Step s ? after(known, s.axis()) : 0;
        }
        return known;
    }

    private static int after(int known, Axis axis) {
        boolean single = (known & SINGLE) != 0;
        boolean orderedPeers = single || (known & (ORDERED | PEERS)) == (ORDERED | PEERS);
        return switch (axis) {
            case SELF -> known;
            case CHILD -> orderedPeers ? ORDERED | PEERS | DISTINCT : known & DISTINCT;
            case ATTRIBUTE, NAMESPACE -> (known & ORDERED) != 0 ? ORDERED | PEERS | DISTINCT
                    : (known & DISTINCT) != 0 ? PEERS | DISTINCT : 0;
            case PARENT -> single ? known : 0;
            case DESCENDANT, DESCENDANT_OR_SELF -> orderedPeers ? ORDERED | DISTINCT : 0;
            default -> single ? ORDERED | DISTINCT : 0;
        };
    }
}
