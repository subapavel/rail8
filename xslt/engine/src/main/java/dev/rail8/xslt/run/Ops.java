package dev.rail8.xslt.run;

import dev.rail8.xslt.ir.Expr;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.Compatibility;
import dev.rail8.xslt.xdm.IntegerRange;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.SequenceType;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xpath.Op;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

/** Operators: sequences, arithmetic, logic, string concatenation, set operations, comparisons, ranges and types. */
final class Ops {

    private Ops() { }

    /**
     * {@code a, b, ...}: each member's items in turn, members read one after another in a loop. Its value appends each
     * member's to the one before, so {@code ($s, $x)} adds to {@code $s} in place when it can.
     */
    static final class Concatenation extends Code {
        final Code[] items;

        Concatenation(int at, Code[] items) {
            super(at);
            this.items = items;
        }

        @Override
        public Sequence eval(Ctx c) {
            Sequence v = c.hold(items[0].eval(c));
            for (int i = 1; i < items.length; i++) v = c.append(v, c.hold(items[i].eval(c)));
            return v;
        }

        @Override
        public SequenceIterator iterate(Ctx c) {
            return new SequenceIterator() {
                private int i;
                private SequenceIterator current;

                @Override
                public Item next() {
                    while (true) {
                        if (current != null) {
                            Item x = current.next();
                            if (x != null) return x;
                            current = null;
                        }
                        if (i == items.length) return null;
                        current = items[i++].iterate(c);
                    }
                }
            };
        }
    }

    // ----- arithmetic

    static Code arith(Compiler k, Expr.Arith a) {
        Op[] ops = new Op[a.rest().size()];
        Code[] operands = new Code[ops.length];
        int[] ats = new int[ops.length];
        for (int i = 0; i < ops.length; i++) {
            Expr.Link l = a.rest().get(i);
            ops[i] = l.op();
            operands[i] = k.compile(l.operand());
            ats[i] = l.at();
        }
        return new Arithmetic(a.at(), k.compile(a.first()), ops, operands, ats, k.compatible);
    }

    /** Arithmetic left to right over a chain, in a loop. */
    static final class Arithmetic extends Code {
        final Code first;
        final Op[] ops;
        final Code[] operands;
        final int[] ats;
        final boolean compatible;

        Arithmetic(int at, Code first, Op[] ops, Code[] operands, int[] ats, boolean compatible) {
            super(at);
            this.first = first;
            this.ops = ops;
            this.operands = operands;
            this.ats = ats;
            this.compatible = compatible;
        }

        private AtomicValue operand(Code code, Ctx c) {
            if (compatible) return Compatibility.arithmetic(c.hold(Values.atomize(code.iterate(c), code.at)));
            Item i = code.one(c);
            return i == null || i instanceof AtomicValue ? (AtomicValue) i : Values.atomizeOne(i.iterate(), code.at);
        }

        @Override
        public Sequence eval(Ctx c) {
            AtomicValue v = operand(first, c);
            for (int i = 0; i < ops.length; i++) {
                AtomicValue r = operand(operands[i], c);
                if (v == null || r == null) {
                    for (int j = i + 1; j < ops.length; j++) operand(operands[j], c);
                    return Items.EMPTY;
                }
                c.run.tick();
                v = Arith.apply(ops[i], v, r, c.env.implicitZone(), ats[i]);
            }
            return v == null ? Items.EMPTY : v;
        }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }

        @Override public boolean single() { return true; }

        @Override public Item one(Ctx c) { return oneOf(eval(c), at); }
    }

    /** {@code -x} or {@code +x}. */
    static final class Negate extends Code {
        final boolean minus;
        final Code operand;
        final boolean compatible;

        Negate(int at, boolean minus, Code operand, boolean compatible) {
            super(at);
            this.minus = minus;
            this.operand = operand;
            this.compatible = compatible;
        }

        @Override
        public Sequence eval(Ctx c) {
            AtomicValue v = compatible ? Compatibility.arithmetic(c.hold(Values.atomize(operand.iterate(c), at)))
                    : Values.atomizeOne(operand.iterate(c), at);
            if (v == null) return Items.EMPTY;
            c.run.tick();
            return Arith.negate(v, minus, at);
        }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }

        @Override public boolean single() { return true; }

        @Override public Item one(Ctx c) { return oneOf(eval(c), at); }
    }

    // ----- logic

    /** {@code or} or {@code and} over a chain, left to right, stopping at the first operand that decides. */
    static final class Logic extends Code {
        final boolean and;
        final Code[] items;

        Logic(int at, boolean and, Code[] items) {
            super(at);
            this.and = and;
            this.items = items;
        }

        @Override
        public boolean ebv(Ctx c) {
            for (Code i : items) {
                c.run.tick();
                if (i.ebv(c) != and) return !and;
            }
            return and;
        }

        @Override public Sequence eval(Ctx c) { return BooleanValue.of(ebv(c)); }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }
    }

    /** {@code a || b || ...}. */
    static final class StringConcat extends Code {
        final Code[] items;

        StringConcat(int at, Code[] items) {
            super(at);
            this.items = items;
        }

        @Override
        public Sequence eval(Ctx c) {
            StringBuilder b = new StringBuilder();
            for (Code i : items) {
                AtomicValue v = Values.atomizeOne(i.iterate(c), i.at);
                if (v != null) b.append(v.stringValue());
                c.run.tick();
            }
            return Functions.string(b.toString(), c);
        }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }
    }

    // ----- set operations

    static Code setOp(Compiler k, Expr.SetOp s) {
        Op[] ops = new Op[s.rest().size()];
        Code[] operands = new Code[ops.length];
        for (int i = 0; i < ops.length; i++) {
            ops[i] = s.rest().get(i).op();
            operands[i] = k.compile(s.rest().get(i).operand());
        }
        return new SetOps(s.at(), k.compile(s.first()), ops, operands);
    }

    /** {@code union}, {@code intersect} and {@code except} left to right, in a loop; the result in document order. */
    static final class SetOps extends Code {
        final Code first;
        final Op[] ops;
        final Code[] operands;

        SetOps(int at, Code first, Op[] ops, Code[] operands) {
            super(at);
            this.first = first;
            this.ops = ops;
            this.operands = operands;
        }

        private List<Item> nodes(Code code, Ctx c, List<Item> into) {
            SequenceIterator it = code.iterate(c);
            for (Item x; (x = it.next()) != null; ) {
                c.run.tick();
                if (!(x instanceof NodeItem)) throw Errors.type("XPTY0004", "a set operation applies to nodes only", code.at);
                into.add(x);
            }
            return into;
        }

        @Override
        public Sequence eval(Ctx c) {
            List<Item> v = nodes(first, c, new ArrayList<>());
            for (int i = 0; i < ops.length; i++) {
                if (ops[i] == Op.UNION) {
                    nodes(operands[i], c, v);
                    continue;
                }
                Set<Item> right = new HashSet<>(nodes(operands[i], c, new ArrayList<>()));
                c.run.chargeBuilt(48L * right.size());
                boolean keep = ops[i] == Op.INTERSECT;
                List<Item> out = new ArrayList<>();
                for (Item x : v) if (right.contains(x) == keep) out.add(x);
                v = out;
            }
            c.run.chargeBuilt(16L * v.size());
            return Nodes.sortNodes(v.toArray(new Item[0]), c);
        }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }
    }

    // ----- comparisons

    static Code compare(Compiler k, Expr.Compare e) {
        Code l = k.compile(e.left());
        Code r = k.compile(e.right());
        return switch (e.op()) {
            case GENERAL_EQ, GENERAL_NE, GENERAL_LT, GENERAL_LE, GENERAL_GT, GENERAL_GE -> new General(e.at(), e.op(), l, r, k.compatible, k.namespaces, k.collation);
            case IS, PRECEDES, FOLLOWS -> new NodeCompare(e.at(), e.op(), l, r);
            default -> new ValueCompare(e.at(), e.op(), l, r, k.collation);
        };
    }

    static final class General extends Code {
        final Op op;
        final Code left;
        final Code right;
        final boolean compatible;
        /** The statically known namespaces, for an untyped value compared with a QName. */
        final UnaryOperator<String> namespaces;
        /** The default collation, which compares strings. */
        final Collation collation;

        General(int at, Op op, Code left, Code right, boolean compatible, UnaryOperator<String> namespaces, Collation collation) {
            super(at);
            this.op = op;
            this.left = left;
            this.right = right;
            this.compatible = compatible;
            this.namespaces = namespaces;
            this.collation = collation;
        }

        @Override
        public boolean ebv(Ctx c) {
            Sequence r = right.eval(c);
            if (compatible) {
                // XPath 1.0 compatibility: against a single boolean, the other operand counts as its boolean value.
                Sequence l = c.hold(left.eval(c));
                if (single(l)) r = BooleanValue.of(Values.ebv(r.iterate(), at));
                else if (single(r)) l = BooleanValue.of(Values.ebv(l.iterate(), at));
                return Values.general(op, l.iterate(), r, true, namespaces, collation, c, at);
            }
            if (r instanceof IntegerRange range) return Values.againstRange(op, left.iterate(c), range, false, c, at);
            if (left instanceof Range || left instanceof Compiler.Local || left instanceof Compiler.Const) {
                Sequence l = left.eval(c);
                if (l instanceof IntegerRange range) return Values.againstRange(op, r.iterate(), range, true, c, at);
                return Values.general(op, l.iterate(), r, false, namespaces, collation, c, at);
            }
            return Values.general(op, left.iterate(c), r, false, namespaces, collation, c, at);
        }

        @Override public Sequence eval(Ctx c) { return BooleanValue.of(ebv(c)); }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }

        /** Whether {@code s} is one xs:boolean. */
        private static boolean single(Sequence s) { return s.count() == 1 && s.itemAt(0) instanceof BooleanValue; }
    }

    static final class ValueCompare extends Code {
        final Op op;
        final Code left;
        final Code right;
        /** The default collation, which compares strings. */
        final Collation collation;

        ValueCompare(int at, Op op, Code left, Code right, Collation collation) {
            super(at);
            this.op = op;
            this.left = left;
            this.right = right;
            this.collation = collation;
        }

        @Override
        public Sequence eval(Ctx c) {
            AtomicValue a = Values.atomizeOne(left.iterate(c), left.at);
            AtomicValue b = Values.atomizeOne(right.iterate(c), right.at);
            if (a == null || b == null) return Items.EMPTY;
            c.run.tick();
            if (a.type() == BuiltInType.UNTYPED_ATOMIC) a = StringValue.of(a.stringValue());
            if (b.type() == BuiltInType.UNTYPED_ATOMIC) b = StringValue.of(b.stringValue());
            return BooleanValue.of(Values.valueCompare(op, a, b, c.env.implicitZone(), collation, at));
        }

        @Override
        public boolean ebv(Ctx c) {
            Sequence v = eval(c);
            return !v.isEmpty() && ((BooleanValue) v).value();
        }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }
    }

    static final class NodeCompare extends Code {
        final Op op;
        final Code left;
        final Code right;

        NodeCompare(int at, Op op, Code left, Code right) {
            super(at);
            this.op = op;
            this.left = left;
            this.right = right;
        }

        private NodeItem node(Code code, Ctx c) {
            Item i = code.one(c);
            if (i != null && !(i instanceof NodeItem)) throw Errors.type("XPTY0004", "a node comparison applies to nodes only", code.at);
            return (NodeItem) i;
        }

        @Override
        public Sequence eval(Ctx c) {
            NodeItem a = node(left, c);
            NodeItem b = node(right, c);
            if (a == null || b == null) return Items.EMPTY;
            c.run.tick();
            return BooleanValue.of(switch (op) {
                case IS -> a.equals(b);
                case PRECEDES -> a.compareOrder(b) < 0;
                default -> a.compareOrder(b) > 0;
            });
        }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }
    }

    // ----- ranges

    /** {@code from to to}: integers computed as they are read. */
    static final class Range extends Code {
        final Code from;
        final Code to;
        /** XPath 1.0 compatibility mode: a bound is the first item of its operand. */
        final boolean compatible;

        Range(int at, Code from, Code to, boolean compatible) {
            super(at);
            this.from = from;
            this.to = to;
            this.compatible = compatible;
        }

        private IntegerValue bound(Code code, Ctx c) {
            AtomicValue v = compatible ? (AtomicValue) Values.atomize(code.iterate(c), code.at).next()
                    : Values.atomizeOne(code.iterate(c), code.at);
            if (v == null) return null;
            if (v.type() == BuiltInType.UNTYPED_ATOMIC) v = Casts.cast(v, BuiltInType.INTEGER, null, code.at);
            if (!(v instanceof IntegerValue i)) throw Errors.type("XPTY0004", "a range's bounds are integers", code.at);
            return i;
        }

        @Override
        public Sequence held(Ctx c) { return eval(c); }

        /** The range as a value that holds its two ends: XPDY0130 when it has more items than a long counts. */
        @Override
        public Sequence eval(Ctx c) {
            c.run.tick();
            IntegerValue a = bound(from, c);
            IntegerValue b = bound(to, c);
            if (a == null || b == null) return Items.EMPTY;
            Sequence r = IntegerRange.of(a, b, c.run::tick);
            if (r == null) throw Errors.dynamic("XPDY0130", "a range this large cannot be computed", at);
            return r;
        }

        @Override
        public SequenceIterator iterate(Ctx c) {
            IntegerValue a = bound(from, c);
            IntegerValue b = bound(to, c);
            if (a == null || b == null || a.compareTo(b) > 0) return SequenceIterator.EMPTY;
            if (!a.isLong() || !b.isLong()) {
                Sequence r = IntegerRange.of(a, b, c.run::tick);
                if (r == null) throw Errors.dynamic("XPDY0130", "a range this large cannot be computed", at);
                return r.iterate();
            }
            long lo = a.longValue();
            long hi = b.longValue();
            return new SequenceIterator() {
                private long i = lo;
                private boolean done;

                @Override
                public Item next() {
                    if (done) return null;
                    c.run.tick();
                    long v = i;
                    if (v == hi) done = true;
                    else i++;
                    return IntegerValue.of(v);
                }
            };
        }

        @Override public Sequence lazy(Ctx c) { return eval(c); }
    }

    // ----- types

    static final class InstanceOf extends Code {
        final Code operand;
        final SequenceType type;

        InstanceOf(int at, Code operand, SequenceType type) {
            super(at);
            this.operand = operand;
            this.type = type;
        }

        @Override
        public boolean ebv(Ctx c) {
            SequenceIterator it = operand.iterate(c);
            long n = 0;
            for (Item i; (i = it.next()) != null; ) {
                c.run.tick();
                if (++n > 1 && !type.occurrence().allowsMany() || type.item() == null || !type.item().matches(i)) return false;
            }
            return type.occurrence().allows(n);
        }

        @Override public Sequence eval(Ctx c) { return BooleanValue.of(ebv(c)); }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }
    }

    static final class Treat extends Code {
        final Code operand;
        final SequenceType type;

        Treat(int at, Code operand, SequenceType type) {
            super(at);
            this.operand = operand;
            this.type = type;
        }

        @Override
        public Sequence eval(Ctx c) {
            Sequence v = operand.eval(c);
            if (!type.matches(v)) throw Errors.dynamic("XPDY0050", "the value does not match the type " + type, at);
            return v;
        }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }
    }

    static final class Castable extends Code {
        final Code operand;
        final BuiltInType type;
        final boolean optional;
        final UnaryOperator<String> namespaces;

        Castable(int at, Code operand, BuiltInType type, boolean optional, UnaryOperator<String> namespaces) {
            super(at);
            this.operand = operand;
            this.type = type;
            this.optional = optional;
            this.namespaces = namespaces;
        }

        @Override
        public boolean ebv(Ctx c) {
            SequenceIterator it = Values.atomize(operand.iterate(c), at);
            Item first = it.next();
            if (first == null) return optional;
            if (it.next() != null) return false;
            c.run.tick();
            return Casts.castable((AtomicValue) first, type, namespaces);
        }

        @Override public Sequence eval(Ctx c) { return BooleanValue.of(ebv(c)); }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }
    }

    static final class Cast extends Code {
        final Code operand;
        final BuiltInType type;
        final boolean optional;
        final UnaryOperator<String> namespaces;

        Cast(int at, Code operand, BuiltInType type, boolean optional, UnaryOperator<String> namespaces) {
            super(at);
            this.operand = operand;
            this.type = type;
            this.optional = optional;
            this.namespaces = namespaces;
        }

        @Override
        public Sequence eval(Ctx c) {
            SequenceIterator it;
            if (operand.single()) {
                Item i = operand.one(c);
                if (i instanceof AtomicValue a) {
                    c.run.tick();
                    return Casts.castAny(a, type, namespaces, at);
                }
                it = Values.atomize(i == null ? Items.EMPTY.iterate() : i.iterate(), at);
            } else {
                it = Values.atomize(operand.iterate(c), at);
            }
            Item first = it.next();
            if (first == null) {
                if (optional) return Items.EMPTY;
                throw Errors.type("XPTY0004", "an empty sequence cannot be cast to " + type, at);
            }
            if (it.next() != null) throw Errors.type("XPTY0004", "a sequence of more than one value cannot be cast", at);
            c.run.tick();
            return Casts.castAny((AtomicValue) first, type, namespaces, at);
        }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }

        @Override public boolean single() { return type.itemType() == null; }

        @Override public Item one(Ctx c) { return oneOf(eval(c), at); }
    }
}
