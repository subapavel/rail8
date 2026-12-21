package dev.rail8.xslt.run;

import dev.rail8.xslt.ir.Expr;
import dev.rail8.xslt.regex.Regexes;
import dev.rail8.xslt.tree.Names;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.SequenceType;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Compiles the IR into {@link Code}: each node into an object that evaluates it, its operands compiled once. The
 * compiler recurses into nesting only; every chain is compiled in a loop into one object over an array of its members.
 */
public final class Compiler {

    final Names names;
    final UnaryOperator<String> namespaces;
    final boolean compatible;
    private final Runnable check;
    /** The program's literal patterns, prepared as the compile meets them; each pattern once, with its error if any. */
    final Regexes regexes;
    final Map<List<String>, Object> literals = new HashMap<>();
    private long nodes;
    /** The default collation, which a function that leaves its collation out and a comparison of strings use. */
    Collation collation = Collation.CODEPOINT;
    /** The decimal formats {@code fn:format-number} reads. */
    DecimalFormats decimalFormats = DecimalFormats.STANDARD;
    /** Where {@code fn:function-lookup} looks after the built-in functions, or null for nowhere. */
    java.util.function.BiFunction<dev.rail8.xslt.xdm.QName, Integer, dev.rail8.xslt.ir.Callable> lookup;

    /**
     * @param names       the engine's names, in which name tests are looked up
     * @param namespaces  the statically known namespaces and, for the prefix {@code ""}, the default element
     *                    namespace, for casts to {@code xs:QName}
     * @param compatible  whether XPath 1.0 compatibility mode is on
     * @param check       called every 4 096 nodes compiled; it throws to end the build
     * @param regexes     the program's literal patterns, which a call whose pattern and flags are constants compiles into
     */
    public Compiler(Names names, UnaryOperator<String> namespaces, boolean compatible, Runnable check, Regexes regexes) {
        this.names = names;
        this.namespaces = namespaces;
        this.compatible = compatible;
        this.check = check;
        this.regexes = regexes;
    }

    /** The build's meter for the patterns it prepares: it charges no fuel, and ends the build at its deadline. */
    void checkBuild() { check.run(); }

    public Code compile(Expr e) {
        if (++nodes % 4096 == 0) check.run();
        return switch (e) {
            case Expr.Const c -> new Const(c.at(), c.value());
            case Expr.Local l -> new Local(l.at(), l.slot());
            case Expr.Global g -> new Global(g.at(), g.index());
            case Expr.ContextItem c -> new ContextItem(c.at());
            case Expr.Root r -> new Root(r.at());
            case Expr.Step s -> Paths.step(this, s);
            case Expr.Path p -> Paths.path(this, p);
            case Expr.SimpleMap m -> Paths.simpleMap(this, m);
            case Expr.Postfix p -> Paths.postfix(this, p);
            case Expr.Lookup l -> new Paths.UnaryLookup(l.at(), l.key() == null ? null : compile(l.key()));
            case Expr.Seq s -> new Ops.Concatenation(s.at(), all(s.items()));
            case Expr.Arith a -> Ops.arith(this, a);
            case Expr.Logic l -> new Ops.Logic(l.at(), l.and(), all(l.items()));
            case Expr.Concat c -> new Ops.StringConcat(c.at(), all(c.items()));
            case Expr.SetOp s -> Ops.setOp(this, s);
            case Expr.Compare c -> Ops.compare(this, c);
            case Expr.Range r -> new Ops.Range(r.at(), compile(r.from()), compile(r.to()), compatible);
            case Expr.Negate n -> new Ops.Negate(n.at(), n.minus(), compile(n.operand()), compatible);
            case Expr.Flwor f -> Flow.flwor(this, f);
            case Expr.Quantified q -> Flow.quantified(this, q);
            case Expr.If i -> new Flow.If(i.at(), compile(i.condition()), compile(i.then()), compile(i.otherwise()));
            case Expr.InstanceOf i -> new Ops.InstanceOf(i.at(), compile(i.operand()), i.type());
            case Expr.Treat t -> new Ops.Treat(t.at(), compile(t.operand()), t.type());
            case Expr.Castable c -> new Ops.Castable(c.at(), compile(c.operand()), c.type(), c.optional(), namespaces);
            case Expr.Cast c -> new Ops.Cast(c.at(), compile(c.operand()), c.type(), c.optional(), namespaces);
            case Expr.Call c -> Calls.call(this, c);
            case Expr.FunctionRef r -> Calls.functionRef(this, r);
            case Expr.ConstructorRef r -> new Const(r.at(), new Constructors.Constructor(r.type(), namespaces));
            case Expr.Arrow a -> Calls.arrow(this, a);
            case Expr.Inline f -> Calls.inline(this, f);
            case Expr.MapConstructor m -> new Calls.MapConstructor(m.at(), all(m.keys()), all(m.values()));
            case Expr.ArrayConstructor a -> new Calls.ArrayConstructor(a.at(), all(a.members()), a.curly());
        };
    }

    Code[] all(List<Expr> list) {
        Code[] out = new Code[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = list.get(i) == null ? null : compile(list.get(i));
        return out;
    }

    // ----- leaves

    static final class Const extends Code {
        final Sequence value;

        Const(int at, Sequence value) {
            super(at);
            this.value = value;
        }

        @Override public Sequence eval(Ctx c) { return value; }

        @Override public SequenceIterator iterate(Ctx c) { return value.iterate(); }

        @Override public Sequence lazy(Ctx c) { return value; }

        @Override public Item one(Ctx c) { return value instanceof Item i ? i : super.one(c); }

        @Override public boolean single() { return value.count() <= 1; }
    }

    static final class Local extends Code {
        final int slot;

        Local(int at, int slot) {
            super(at);
            this.slot = slot;
        }

        @Override public Sequence eval(Ctx c) { return c.slots[slot]; }

        @Override public SequenceIterator iterate(Ctx c) { return c.slots[slot].iterate(); }

        @Override public Sequence lazy(Ctx c) { return c.slots[slot]; }
    }

    static final class Global extends Code {
        final int index;

        Global(int at, int index) {
            super(at);
            this.index = index;
        }

        @Override
        public Sequence eval(Ctx c) {
            Sequence v = c.env.globals()[index];
            if (v instanceof Deferred d) return d.value(c);
            if (v == null) throw Errors.dynamic("XPDY0002", "the external variable has no value", at);
            return v;
        }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }
    }

    static final class ContextItem extends Code {
        ContextItem(int at) { super(at); }

        @Override
        public Sequence eval(Ctx c) {
            if (c.item == null) throw Errors.noFocus(at);
            return c.item;
        }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }

        @Override public Item one(Ctx c) { return (Item) eval(c); }

        @Override public boolean single() { return true; }
    }

    /** {@code /}: the root of the context node's tree, which must be a document node. */
    static final class Root extends Code {
        Root(int at) { super(at); }

        @Override
        public Sequence eval(Ctx c) {
            if (c.item == null) throw Errors.noFocus(at);
            if (!(c.item instanceof NodeItem n)) throw Errors.type("XPTY0020", "the context item is not a node", at);
            NodeItem r = n.root();
            if (r.kind() != NodeItem.DOCUMENT) throw Errors.dynamic("XPDY0050", "the root of the context node is not a document node", at);
            return r;
        }

        @Override public SequenceIterator iterate(Ctx c) { return eval(c).iterate(); }

        @Override public Item one(Ctx c) { return (Item) eval(c); }
    }

    static final Sequence EMPTY = Items.EMPTY;

    static boolean isAny(SequenceType t) {
        return t == null || t.equals(SequenceType.ANY);
    }
}
