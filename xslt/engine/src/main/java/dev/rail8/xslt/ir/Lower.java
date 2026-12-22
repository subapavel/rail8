package dev.rail8.xslt.ir;

import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.Namespaces;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.SequenceType;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xml.XmlRuntime;
import dev.rail8.xslt.xpath.Ast;
import dev.rail8.xslt.xpath.Op;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * Lowers a syntax tree to the IR: every variable to a slot of its frame (an inline function has a frame of its own, and
 * a variable it uses from around it is captured into one of its slots), or to an external variable; every static call
 * to its function. A chain stays one node and is lowered in a loop. Static errors: XPST0008 for a variable not in scope,
 * XPST0017 for a function there is none of.
 */
public final class Lower {

    /** The functions a call may name, by name and arity; null when there is none. */
    private final BiFunction<QName, Integer, Callable> functions;
    private final Map<QName, Integer> globals;
    private Frame frame = new Frame(null);

    /**
     * @param functions the built-in functions, by name and arity
     * @param globals   the external variables the expression may use, in the order of their indexes
     * @param check     called every {@link #CHECK_EVERY} nodes; it throws to end the build
     */
    public Lower(BiFunction<QName, Integer, Callable> functions, List<QName> globals, Runnable check) {
        this.functions = functions;
        this.check = check;
        this.globals = new HashMap<>();
        for (QName g : globals) this.globals.putIfAbsent(g, this.globals.size());
    }

    /**
     * A lowering whose external variables are {@code globals}, by name to index, a map it reads and does not copy; for a
     * stylesheet, whose many bodies share one set of global variables.
     */
    public Lower(BiFunction<QName, Integer, Callable> functions, Map<QName, Integer> globals, Runnable check) {
        this.functions = functions;
        this.check = check;
        this.globals = globals;
    }

    private QName hidden;

    /** Leaves the external variable {@code name} out of scope: a global variable is not in scope in its own declaration. */
    public void hide(QName name) { this.hidden = name; }

    private int base;

    /**
     * Adds {@code base} to every offset the next {@link #lower} records, so that offsets from many expressions of one
     * stylesheet do not overlap; 0 by default.
     */
    public void base(int base) { this.base = base; }

    private int o(int at) { return at < 0 ? at : at + base; }

    /** Binds {@code name} to a new slot of the frame, in scope until {@link #unbind}; the slot. */
    public int bind(QName name) { return frame.bind(name); }

    /** Takes the {@code n} variables bound last out of scope. */
    public void unbind(int n) { frame.unbind(n); }

    /** Whether an expression lowered so far has read the slot {@code slot} of the current frame. */
    public boolean used(int slot) { return frame.used.get(slot); }

    /** The number of slots the expression's own frame needs, once {@link #lower} has run. */
    public int frameSize() { return frame.size; }

    /** How many nodes are lowered between two calls of the build's check. */
    static final int CHECK_EVERY = 4096;

    /**
     * One frame of slots: the variables in scope, innermost last, each name's slots with the innermost first, and what it
     * captured from the frame around it.
     */
    private static final class Frame {
        final Frame outer;
        final List<QName> names = new ArrayList<>();
        final Map<QName, ArrayDeque<Integer>> inScope = new HashMap<>();
        final Map<QName, Integer> captured = new HashMap<>();
        final List<Integer> from = new ArrayList<>();
        final List<Integer> into = new ArrayList<>();
        /** The slots some expression has read. */
        final java.util.BitSet used = new java.util.BitSet();
        int size;

        Frame(Frame outer) { this.outer = outer; }

        int bind(QName name) {
            int slot = size++;
            names.add(name);
            inScope.computeIfAbsent(name, k -> new ArrayDeque<>(1)).push(slot);
            return slot;
        }

        void unbind(int n) {
            for (int i = 0; i < n; i++) {
                QName name = names.removeLast();
                ArrayDeque<Integer> s = inScope.get(name);
                s.pop();
                if (s.isEmpty()) inScope.remove(name);
            }
        }

        /** The slot of {@code name} in this frame, capturing it from around when it is there; -1 when nowhere. */
        int resolve(QName name) {
            ArrayDeque<Integer> s = inScope.get(name);
            if (s != null) {
                int slot = s.peek();
                used.set(slot);
                return slot;
            }
            Integer c = captured.get(name);
            if (c != null) return c;
            if (outer == null) return -1;
            int there = outer.resolve(name);
            if (there < 0) return -1;
            int here = size++;
            captured.put(name, here);
            from.add(there);
            into.add(here);
            return here;
        }
    }

    /** The number of syntax nodes lowered so far: an estimate of the IR's size. */
    public long nodes() { return nodes; }

    private long nodes;
    private final Runnable check;

    public Expr lower(Ast ast) {
        if (++nodes % CHECK_EVERY == 0) check.run();
        return switch (ast) {
            case Ast.Literal l -> new Expr.Const(o(l.at()), l.value());
            case Ast.VarRef v -> variable(o(v.at()), v.name());
            case Ast.ContextItem c -> new Expr.ContextItem(o(c.at()));
            case Ast.Root r -> new Expr.Root(o(r.at()));
            case Ast.Step s -> new Expr.Step(o(s.at()), s.axis(), s.test(), all(s.predicates()));
            case Ast.Call c -> call(c);
            case Ast.Postfix p -> postfix(p);
            case Ast.Arrow a -> arrow(a);
            case Ast.Placeholder p -> throw XdmError.at("XPST0003", "an argument placeholder outside an argument list", o(p.at()));
            case Ast.FunctionRef f -> functionRef(f);
            case Ast.InlineFunction f -> inline(f);
            case Ast.MapConstructor m -> {
                readyEncodings(m);
                yield new Expr.MapConstructor(o(m.at()), all(m.keys()), all(m.values()));
            }
            case Ast.ArrayConstructor a -> new Expr.ArrayConstructor(o(a.at()), all(a.members()), a.curly());
            case Ast.Lookup l -> new Expr.Lookup(o(l.at()), l.key() == null ? null : lower(l.key()));
            case Ast.Comma c -> c.items().isEmpty() ? new Expr.Const(o(c.at()), Items.EMPTY) : new Expr.Seq(o(c.at()), all(c.items()));
            case Ast.Binary b -> b.op() == Op.TO ? new Expr.Range(o(b.at()), lower(b.left()), lower(b.right()))
                    : new Expr.Compare(o(b.at()), b.op(), lower(b.left()), lower(b.right()));
            case Ast.Chain c -> chain(c);
            case Ast.Unary u -> new Expr.Negate(o(u.at()), u.minus(), lower(u.operand()));
            case Ast.Flwor f -> flwor(f);
            case Ast.Quantified q -> quantified(q);
            case Ast.If i -> new Expr.If(o(i.at()), lower(i.condition()), lower(i.then()), lower(i.otherwise()));
            case Ast.InstanceOf i -> new Expr.InstanceOf(o(i.at()), lower(i.operand()), i.type());
            case Ast.TreatAs t -> new Expr.Treat(o(t.at()), lower(t.operand()), t.type());
            case Ast.CastableAs c -> new Expr.Castable(o(c.at()), lower(c.operand()), c.type(), c.optional());
            case Ast.CastAs c -> new Expr.Cast(o(c.at()), lower(c.operand()), c.type(), c.optional());
        };
    }

    private List<Expr> all(List<Ast> asts) {
        List<Expr> out = new ArrayList<>(asts.size());
        for (Ast a : asts) out.add(lower(a));
        return out;
    }

    /** Arguments, a placeholder lowered to null. */
    private List<Expr> args(List<Ast> asts) {
        List<Expr> out = new ArrayList<>(asts.size());
        for (Ast a : asts) out.add(a instanceof Ast.Placeholder ? null : lower(a));
        return out;
    }

    private Expr variable(int at, QName name) {
        int slot = frame.resolve(name);
        if (slot >= 0) return new Expr.Local(at, slot, name);
        Integer g = globals.get(name);
        if (g != null && !name.equals(hidden)) return new Expr.Global(at, g, name);
        throw XdmError.at("XPST0008", "the variable $" + name.lexical() + " is not declared", at);
    }

    private Expr chain(Ast.Chain c) {
        Op op = c.rest().getFirst().op();
        Expr first = lower(c.first());
        List<Expr> operands = new ArrayList<>(c.rest().size());
        List<Expr.Link> links = new ArrayList<>(c.rest().size());
        for (Ast.Link l : c.rest()) {
            Expr e = lower(l.operand());
            operands.add(e);
            links.add(new Expr.Link(o(l.at()), l.op(), e));
        }
        return switch (op) {
            case OR, AND -> new Expr.Logic(o(c.at()), op == Op.AND, prepend(first, operands));
            case CONCAT -> new Expr.Concat(o(c.at()), prepend(first, operands));
            case PLUS, MINUS, MULTIPLY, DIV, IDIV, MOD -> new Expr.Arith(o(c.at()), first, links);
            case UNION, INTERSECT, EXCEPT -> new Expr.SetOp(o(c.at()), first, links);
            case MAP -> new Expr.SimpleMap(o(c.at()), first, operands);
            case SLASH -> new Expr.Path(o(c.at()), first, operands, true);
            default -> throw new IllegalStateException("not a chain operator: " + op);
        };
    }

    private static List<Expr> prepend(Expr first, List<Expr> rest) {
        List<Expr> all = new ArrayList<>(rest.size() + 1);
        all.add(first);
        all.addAll(rest);
        return all;
    }

    private Expr postfix(Ast.Postfix p) {
        Expr base = lower(p.base());
        List<Expr.Suffix> suffixes = new ArrayList<>(p.suffixes().size());
        for (Ast.Suffix s : p.suffixes()) {
            suffixes.add(switch (s) {
                case Ast.Predicate pr -> new Expr.Filter(o(pr.at()), lower(pr.test()));
                case Ast.Arguments a -> new Expr.DynamicCall(o(a.at()), args(a.args()));
                case Ast.Lookup l -> new Expr.Lookup(o(l.at()), l.key() == null ? null : lower(l.key()));
            });
        }
        return new Expr.Postfix(o(p.at()), base, suffixes);
    }

    /** The built-in type a call or reference in the XML Schema namespace constructs, or null when it names none. */
    private static BuiltInType constructor(QName name, int at) {
        if (!Namespaces.XS.equals(name.uri())) return null;
        BuiltInType t = BuiltInType.named(name);
        if (t == null || !t.isCastTarget()) {
            throw XdmError.at("XPST0017", "there is no constructor function " + name.lexical(), at);
        }
        return t;
    }

    /**
     * Makes ready, at the build, the charset of an {@code encoding} entry that a map constructor spells literally, as the
     * serialization parameters of {@code fn:serialize} do: it is known now, so no run initializes it.
     */
    private static void readyEncodings(Ast.MapConstructor m) {
        for (int i = 0; i < m.keys().size(); i++) {
            if (m.keys().get(i) instanceof Ast.Literal k && k.value().type() == BuiltInType.STRING
                    && k.value().stringValue().equals("encoding") && m.values().get(i) instanceof Ast.Literal v
                    && v.value().type() == BuiltInType.STRING) {
                XmlRuntime.named(v.value().stringValue().trim());
            }
        }
    }

    private Callable function(QName name, int arity, int at) {
        Callable f = functions.apply(name, arity);
        if (f == null) throw XdmError.at("XPST0017", "there is no function " + name.eqName() + "#" + arity, at);
        return f;
    }

    private Expr call(Ast.Call c) {
        BuiltInType t = constructor(c.name(), o(c.at()));
        if (t != null) {
            if (c.args().size() != 1) throw XdmError.at("XPST0017", "a constructor function takes one argument", o(c.at()));
            Ast arg = c.args().getFirst();
            if (arg instanceof Ast.Placeholder) return new Expr.ConstructorRef(o(c.at()), t);
            return new Expr.Cast(o(c.at()), lower(arg), t, true);
        }
        return new Expr.Call(o(c.at()), function(c.name(), c.args().size(), o(c.at())), args(c.args()));
    }

    private Expr functionRef(Ast.FunctionRef f) {
        BuiltInType t = constructor(f.name(), o(f.at()));
        if (t != null) {
            if (f.arity() != 1) throw XdmError.at("XPST0017", "a constructor function takes one argument", o(f.at()));
            return new Expr.ConstructorRef(o(f.at()), t);
        }
        return new Expr.FunctionRef(o(f.at()), function(f.name(), f.arity(), o(f.at())));
    }

    private Expr arrow(Ast.Arrow a) {
        Expr base = lower(a.base());
        List<Expr.Applied> calls = new ArrayList<>(a.calls().size());
        for (Ast.Applied ap : a.calls()) {
            List<Expr> args = args(ap.args());
            if (ap.name() != null) {
                BuiltInType t = constructor(ap.name(), o(ap.at()));
                if (t != null) {
                    if (!args.isEmpty()) throw XdmError.at("XPST0017", "a constructor function takes one argument", o(ap.at()));
                    calls.add(new Expr.Applied(o(ap.at()), null, new Expr.ConstructorRef(o(ap.at()), t), args));
                } else {
                    calls.add(new Expr.Applied(o(ap.at()), function(ap.name(), args.size() + 1, o(ap.at())), null, args));
                }
            } else {
                calls.add(new Expr.Applied(o(ap.at()), null, lower(ap.function()), args));
            }
        }
        return new Expr.Arrow(o(a.at()), base, calls);
    }

    private Expr inline(Ast.InlineFunction f) {
        Frame outer = frame;
        frame = new Frame(outer);
        try {
            List<QName> names = new ArrayList<>();
            List<SequenceType> types = new ArrayList<>();
            for (Ast.Param p : f.params()) {
                if (names.contains(p.name())) throw XdmError.at("XQST0039", "two parameters are named $" + p.name().lexical(), o(f.at()));
                names.add(p.name());
                types.add(p.type());
                frame.bind(p.name());
            }
            Expr body = lower(f.body());
            int[] from = frame.from.stream().mapToInt(Integer::intValue).toArray();
            int[] into = frame.into.stream().mapToInt(Integer::intValue).toArray();
            return new Expr.Inline(o(f.at()), names, types, f.result(), frame.size, from, into, body);
        } finally {
            frame = outer;
        }
    }

    private Expr flwor(Ast.Flwor f) {
        List<Expr.Clause> clauses = new ArrayList<>(f.clauses().size());
        int bound = 0;
        try {
            for (Ast.Clause c : f.clauses()) {
                Expr value = lower(c.value());
                int slot = frame.bind(c.var());
                bound++;
                clauses.add(new Expr.Clause(o(c.at()), c instanceof Ast.Let, slot, value));
            }
            return new Expr.Flwor(o(f.at()), clauses, lower(f.result()));
        } finally {
            frame.unbind(bound);
        }
    }

    private Expr quantified(Ast.Quantified q) {
        List<Expr.Clause> clauses = new ArrayList<>(q.bindings().size());
        int bound = 0;
        try {
            for (Ast.For c : q.bindings()) {
                Expr value = lower(c.value());
                int slot = frame.bind(c.var());
                bound++;
                clauses.add(new Expr.Clause(o(c.at()), false, slot, value));
            }
            return new Expr.Quantified(o(q.at()), q.every(), clauses, lower(q.test()));
        } finally {
            frame.unbind(bound);
        }
    }
}
