package dev.rail8.xslt.run;

import dev.rail8.xslt.ir.Callable;
import dev.rail8.xslt.ir.Expr;
import dev.rail8.xslt.ir.Optimizer;
import dev.rail8.xslt.xdm.ArrayItem;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.Charges;
import dev.rail8.xslt.xdm.DecimalValue;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.FloatValue;
import dev.rail8.xslt.xdm.FunctionItem;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.MapItem;
import dev.rail8.xslt.xdm.Namespaces;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xpath.Axis;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/** Axis steps, predicates, paths, simple maps, postfix expressions and lookups. */
final class Paths {

    private Paths() { }

    // ----- predicates

    /** A predicate as compiled: by position, the last item, or a test evaluated for each item. */
    abstract static sealed class Pred permits Position, Last, Test {
        final int at;

        Pred(int at) { this.at = at; }

        /** The items of {@code in} the predicate keeps; it may read {@code in} to its end before it gives any. */
        abstract SequenceIterator apply(SequenceIterator in, Ctx c);
    }

    /** {@code [k]} for a constant k. */
    static final class Position extends Pred {
        final double k;

        Position(int at, double k) {
            super(at);
            this.k = k;
        }

        @Override
        SequenceIterator apply(SequenceIterator in, Ctx c) {
            if (k < 1 || k != Math.floor(k)) return SequenceIterator.EMPTY;
            long n = (long) k;
            return new SequenceIterator() {
                private boolean done;

                @Override
                public Item next() {
                    if (done) return null;
                    done = true;
                    for (long i = 1; i < n; i++) {
                        c.run.tick();
                        if (in.next() == null) return null;
                    }
                    return in.next();
                }
            };
        }
    }

    /** {@code [last()]}. */
    static final class Last extends Pred {
        Last(int at) { super(at); }

        @Override
        SequenceIterator apply(SequenceIterator in, Ctx c) {
            Item last = null;
            for (Item x; (x = in.next()) != null; ) {
                c.run.tick();
                last = x;
            }
            return last == null ? SequenceIterator.EMPTY : last.iterate();
        }
    }

    /** A predicate evaluated for each item, with the item as context item. */
    static final class Test extends Pred {
        final Code test;
        final boolean size;
        final boolean bool;

        Test(int at, Code test, boolean size, boolean bool) {
            super(at);
            this.test = test;
            this.size = size;
            this.bool = bool;
        }

        @Override
        SequenceIterator apply(SequenceIterator in, Ctx c) {
            Ctx f = c.focus();
            SequenceIterator source = in;
            if (size) {
                Sequence held = c.hold(in);
                f.size = held.count();
                source = held.iterate();
            } else {
                f.size = Ctx.UNKNOWN;
            }
            SequenceIterator from = source;
            return new SequenceIterator() {
                private long pos;

                @Override
                public Item next() {
                    for (Item x; (x = from.next()) != null; ) {
                        c.run.tick();
                        f.item = x;
                        f.pos = ++pos;
                        if (bool ? test.ebv(f) : holds(test, f, at)) return x;
                    }
                    return null;
                }
            };
        }
    }

    /** Whether a predicate holds for the focus {@code f}: a number is compared with the position, anything else is its EBV. */
    static boolean holds(Code test, Ctx f, int at) {
        SequenceIterator it = test.iterate(f);
        Item x = it.next();
        if (x == null) return false;
        if (x instanceof NodeItem) return true;
        if (it.next() != null) throw Errors.type("FORG0006", "a predicate gave more than one item, not starting with a node", at);
        if (x instanceof AtomicValue v && v.type().isNumeric()) return positionIs(v, f.pos);
        return Values.ebv(x, at);
    }

    private static boolean positionIs(AtomicValue v, long pos) {
        return switch (v) {
            case IntegerValue i -> i.isLong() && i.longValue() == pos;
            case DoubleValue d -> d.value() == pos;
            case FloatValue fl -> fl.value() == pos;
            case DecimalValue d -> {
                java.math.BigDecimal p = java.math.BigDecimal.valueOf(pos);
                Charges.compare(d.value(), p);
                yield d.value().compareTo(p) == 0;
            }
            default -> false;
        };
    }

    static Pred pred(Compiler k, Expr e) {
        if (e instanceof Expr.Const c && c.value().count() == 1 && c.value().first() instanceof AtomicValue v && v.type().isNumeric()) {
            return new Position(e.at(), Arith.toDouble(v));
        }
        if (e instanceof Expr.Call call && call.args().isEmpty() && isFn(call.function(), "last")) return new Last(e.at());
        boolean size = (Focus.uses(e) & Focus.SIZE) != 0;
        boolean bool = e instanceof Expr.Compare || e instanceof Expr.Logic || e instanceof Expr.Quantified
                || e instanceof Expr.InstanceOf || e instanceof Expr.Castable
                || e instanceof Expr.Call c2 && c2.function().result().item() instanceof dev.rail8.xslt.xdm.ItemType.Atomic a
                && a.type() == dev.rail8.xslt.xdm.BuiltInType.BOOLEAN;
        return new Test(e.at(), k.compile(e), size, bool);
    }

    static boolean isFn(Callable f, String local) {
        return f != null && Namespaces.FN.equals(f.name().uri()) && f.name().local().equals(local);
    }

    /** {@code in} through each predicate in turn: every result but the last is held, so no chain of iterators grows. */
    static SequenceIterator applyAll(Pred[] preds, SequenceIterator in, Ctx c) {
        SequenceIterator it = in;
        for (int i = 0; i < preds.length; i++) {
            it = preds[i].apply(it, c);
            if (i < preds.length - 1) it = c.hold(it).iterate();
        }
        return it;
    }

    static Pred[] preds(Compiler k, List<Expr> list) {
        Pred[] out = new Pred[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = pred(k, list.get(i));
        return out;
    }

    // ----- steps

    static Code step(Compiler k, Expr.Step s) {
        return new Step(s.at(), s.axis(), Match.of(s.test(), s.axis(), k.names), preds(k, s.predicates()));
    }

    /** An axis step from the context node, in document order. */
    static final class Step extends Code {
        final Axis axis;
        final Match match;
        final Pred[] preds;

        Step(int at, Axis axis, Match match, Pred[] preds) {
            super(at);
            this.axis = axis;
            this.match = match;
            this.preds = preds;
        }

        @Override
        public SequenceIterator iterate(Ctx c) {
            if (c.item == null) throw Errors.noFocus(at);
            if (!(c.item instanceof NodeItem n)) throw Errors.type("XPTY0020", "the context item of an axis step is not a node", at);
            SequenceIterator it = Nav.axis(axis, n, match, c.run);
            if (preds.length > 0) it = applyAll(preds, it, c);
            if (!axis.isReverse()) return it;
            Sequence held = c.hold(it);
            int size = (int) held.count();
            if (size < 2) return held.iterate();
            Item[] items = new Item[size];
            SequenceIterator r = held.iterate();
            for (int i = size - 1; i >= 0; i--) items[i] = r.next();
            return Items.wrap(items, 0, size).iterate();
        }
    }

    // ----- paths and simple maps

    static Code path(Compiler k, Expr.Path p) {
        int n = p.steps().size();
        Code[] steps = new Code[n];
        boolean[] barrier = Optimizer.deduplicated(p.first(), p.steps());
        for (int i = 0; i < n; i++) {
            Expr s = p.steps().get(i);
            steps[i] = k.compile(s);
            if (!(s instanceof Expr.Step) && Focus.uses(s) != 0) barrier[i] = true;
        }
        Expr last = p.steps().get(n - 1);
        if (!(last instanceof Expr.Step) && !Optimizer.ordered(p.first(), p.steps(), n - 1)) barrier[n - 1] = true;
        return new Stages(p.at(), k.compile(p.first()), steps, barrier, true, p.sorted());
    }

    static Code simpleMap(Compiler k, Expr.SimpleMap m) {
        int n = m.rest().size();
        Code[] steps = new Code[n];
        boolean[] barrier = new boolean[n];
        for (int i = 0; i < n; i++) {
            steps[i] = k.compile(m.rest().get(i));
            barrier[i] = (Focus.uses(m.rest().get(i)) & Focus.SIZE) != 0;
        }
        return new Stages(m.at(), k.compile(m.first()), steps, barrier, false, false);
    }

    /**
     * A path or a simple map: each item of what came before is the context item of the next step, in nested loops kept in
     * arrays, so the depth of the Java stack does not grow with the number of steps. Before a step that reads the context
     * size, for a path before one that reads the context position, and before a path's step whose input may hold
     * duplicates, what came before is held (and, for a path, sorted without duplicates), so that the focus is exact and
     * duplicates do not multiply. A path's result is sorted into document order at the end, unless known to be.
     */
    static final class Stages extends Code {
        final Code first;
        final Code[] steps;
        final boolean[] barrier;
        final boolean path;
        final boolean sort;
        /** Whether the last step gives at most one item for each item it is given, so no iterator is made for it. */
        private final boolean singleLast;

        Stages(int at, Code first, Code[] steps, boolean[] barrier, boolean path, boolean sort) {
            super(at);
            this.first = first;
            this.steps = steps;
            this.barrier = barrier;
            this.path = path;
            this.sort = sort;
            this.singleLast = steps.length > 0 && steps[steps.length - 1].single();
        }

        @Override
        public SequenceIterator iterate(Ctx c) {
            SequenceIterator in = first.iterate(c);
            int n = steps.length;
            int k = 0;
            while (k < n) {
                int end = k + 1;
                while (end < n && !barrier[end]) end++;
                long size = Ctx.UNKNOWN;
                if (barrier[k]) {
                    Sequence held = path ? Nodes.sorted(in, c, at) : c.hold(in);
                    size = held.count();
                    in = held.iterate();
                }
                in = new Loop(in, size, k, end, c);
                k = end;
            }
            return sort ? Nodes.sorted(in, c, at).iterate() : in;
        }

        /** Steps {@code from} to {@code to} − 1 over {@code input}, as nested loops. */
        private final class Loop implements SequenceIterator {
            private final SequenceIterator[] its;
            private final Ctx[] focus;
            private final long[] pos;
            private final long size;
            private final int from;
            private final int depth;
            private int level;

            Loop(SequenceIterator input, long size, int from, int to, Ctx c) {
                this.depth = to - from;
                this.its = new SequenceIterator[depth + 1];
                this.focus = new Ctx[depth];
                this.pos = new long[depth];
                this.size = size;
                this.from = from;
                its[0] = input;
                for (int i = 0; i < depth; i++) focus[i] = c.focus();
            }

            @Override
            public Item next() {
                while (true) {
                    Item x = its[level].next();
                    if (x == null) {
                        if (level == 0) return null;
                        its[level] = null;
                        level--;
                        continue;
                    }
                    if (level == depth) return x;
                    if (path && !(x instanceof NodeItem)) {
                        throw Errors.type("XPTY0019", "a step of a path gave an item that is not a node", at);
                    }
                    Ctx f = focus[level];
                    f.item = x;
                    f.pos = ++pos[level];
                    f.size = level == 0 ? size : Ctx.UNKNOWN;
                    f.run.tick();
                    Code step = steps[from + level];
                    if (level + 1 == depth && from + depth == steps.length && singleLast) {
                        Item y = step.one(f);
                        if (y != null) return y;
                        continue;
                    }
                    its[level + 1] = step.iterate(f);
                    level++;
                }
            }
        }
    }

    // ----- postfix expressions

    static Code postfix(Compiler k, Expr.Postfix p) {
        Object[] suffixes = new Object[p.suffixes().size()];
        for (int i = 0; i < suffixes.length; i++) {
            suffixes[i] = switch (p.suffixes().get(i)) {
                case Expr.Filter f -> pred(k, f.test());
                case Expr.DynamicCall d -> new Call(d.at(), k.all(d.args()));
                case Expr.Lookup l -> new Key(l.at(), l.key() == null ? null : k.compile(l.key()));
            };
        }
        return new Postfix(p.at(), k.compile(p.base()), suffixes);
    }

    /** A dynamic call's arguments, a placeholder null. */
    record Call(int at, Code[] args) { }

    /** A lookup's key, null for {@code *}. */
    record Key(int at, Code key) { }

    /** A primary expression and its predicates, dynamic calls and lookups, applied in a loop, each result held. */
    static final class Postfix extends Code {
        final Code base;
        final Object[] suffixes;

        Postfix(int at, Code base, Object[] suffixes) {
            super(at);
            this.base = base;
            this.suffixes = suffixes;
        }

        @Override
        public SequenceIterator iterate(Ctx c) {
            if (suffixes.length == 1 && suffixes[0] instanceof Pred p) return p.apply(base.iterate(c), c);
            return eval(c).iterate();
        }

        /** The value; a call that ends the chain is made here, so a call nests as few Java frames as it can. */
        @Override
        public Sequence eval(Ctx c) {
            int n = suffixes.length;
            // a filter alone reads its base only as far as it keeps items
            if (n == 1 && suffixes[0] instanceof Pred p) return c.hold(p.apply(base.iterate(c), c));
            if (n == 0 || !(suffixes[n - 1] instanceof Call call)) return upTo(n, c);
            Sequence v = n == 1 ? base.eval(c) : upTo(n - 1, c);
            FunctionItem f = Fn.function(v, call.at());
            Sequence[] args = args(call, c);
            if (f instanceof Fn fn && args.length == fn.arity() && !partial(call)) {
                c.run.tick();
                return fn.run(c, args, call.at());
            }
            return Fn.call(f, c, args, call.at(), true);
        }

        private Sequence upTo(int n, Ctx c) {
            Sequence v = base.eval(c);
            for (int i = 0; i < n; i++) {
                v = switch (suffixes[i]) {
                    case Pred p -> c.hold(p.apply(v.iterate(), c));
                    case Call call -> call(Fn.function(v, call.at()), call, c);
                    case Key key -> lookup(v, key.key(), c, key.at());
                    default -> throw new IllegalStateException();
                };
            }
            return v;
        }

        @Override
        public boolean tails() {
            return suffixes.length > 0 && suffixes[suffixes.length - 1] instanceof Call call && !partial(call);
        }

        @Override
        public Sequence tail(Ctx c) {
            if (suffixes.length > 0 && suffixes[suffixes.length - 1] instanceof Call call && !partial(call)) {
                FunctionItem f = Fn.function(upTo(suffixes.length - 1, c), call.at());
                Sequence[] args = args(call, c);
                if (f instanceof Fn) {
                    if (args.length != f.arity()) throw Fn.arity(f, args.length, call.at());
                    return new Fn.TailCall(f, args, call.at());
                }
                return Fn.call(f, c, args, call.at());
            }
            return eval(c);
        }
    }

    /** Calls {@code f}: a function item of the engine's own directly, in one Java frame less. */
    static Sequence call(FunctionItem f, Call call, Ctx c) {
        Sequence[] args = args(call, c);
        if (f instanceof Fn fn && args.length == fn.arity() && !partial(call)) {
            c.run.tick();
            return fn.run(c, args, call.at());
        }
        return Fn.call(f, c, args, call.at(), true);
    }

    static boolean partial(Call call) {
        for (Code a : call.args()) if (a == null) return true;
        return false;
    }

    /** The arguments of a dynamic call, each held; null for a placeholder. */
    static Sequence[] args(Call call, Ctx c) {
        Sequence[] a = new Sequence[call.args().length];
        for (int i = 0; i < a.length; i++) a[i] = call.args()[i] == null ? null : c.hold(call.args()[i].iterate(c));
        return a;
    }

    // ----- lookups

    /** {@code ?key} with the context item as its base. */
    static final class UnaryLookup extends Code {
        final Code key;

        UnaryLookup(int at, Code key) {
            super(at);
            this.key = key;
        }

        @Override
        public Sequence eval(Ctx c) {
            if (c.item == null) throw Errors.noFocus(at);
            return lookup(c.item, key, c, at);
        }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }
    }

    /** The values {@code key} selects from each map and array of {@code base}; all of them when it is null. */
    static Sequence lookup(Sequence base, Code key, Ctx c, int at) {
        List<AtomicValue> keys = null;
        if (key != null) {
            keys = new ArrayList<>();
            SequenceIterator k = Values.atomize(key.iterate(c), at);
            for (Item x; (x = k.next()) != null; ) keys.add((AtomicValue) x);
        }
        List<Item> out = new ArrayList<>();
        SequenceIterator it = base.iterate();
        for (Item x; (x = it.next()) != null; ) {
            c.run.tick();
            if (x instanceof MapItem m) {
                if (keys == null) m.forEach((k, v) -> add(out, v));
                else for (AtomicValue k : keys) {
                    Sequence v = m.get(k);
                    if (v != null) add(out, v);
                }
            } else if (x instanceof ArrayItem a) {
                if (keys == null) {
                    for (Iterator<Sequence> m = a.members(); m.hasNext(); ) add(out, m.next());
                } else for (AtomicValue k : keys) {
                    if (!(k instanceof IntegerValue i)) throw Errors.type("XPTY0004", "an array is looked up by an integer", at);
                    add(out, Fn.member(a, i, at));
                }
            } else {
                throw Errors.type("XPTY0004", "a lookup applies to maps and arrays only", at);
            }
        }
        c.run.chargeBuilt(16L * out.size());
        return Items.of(out);
    }

    private static void add(List<Item> out, Sequence s) {
        SequenceIterator it = s.iterate();
        for (Item x; (x = it.next()) != null; ) out.add(x);
    }
}
