package dev.rail8.xslt.run;

import dev.rail8.xslt.ir.Callable;
import dev.rail8.xslt.ir.Expr;
import dev.rail8.xslt.xdm.ArrayItem;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.FunctionItem;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.Namespaces;
import dev.rail8.xslt.xdm.MapItem;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.SequenceType;

import java.util.ArrayList;
import java.util.List;

/** Static calls, named function references, arrows, inline functions, and the map and array constructors. */
final class Calls {

    private Calls() { }

    static Code call(Compiler k, Expr.Call e) {
        if (e.function() instanceof UserFunction u) return new UserFunction.StaticCall(e.at(), u, k.all(e.args()));
        Builtin b = builtin(k, e.function());
        Code[] args = k.all(e.args());
        Formats.readNames(b, args.length > 1 ? args[1] : null);
        return new Static(e.at(), Patterns.site(k, b, args), args, k.compatible);
    }

    static Builtin builtin(Callable f) {
        if (f instanceof Builtin b) return b;
        throw new IllegalStateException("not a built-in function: " + f.name().eqName());
    }

    /**
     * The built-in function {@code f} as it is named where {@code k} compiles: {@code fn:function-lookup#2}, called or
     * referred to, looks up a constructor function that resolves the prefix of a QName with the namespaces of that place,
     * and the built-in functions bound as follows; a function that leaves its collation out uses the default collation of
     * that place, and {@code fn:format-number} its decimal formats.
     */
    static Builtin builtin(Compiler k, Callable f) {
        Builtin b = builtin(f);
        if (b.arity() == 2 && b.name().local().equals("function-lookup") && Namespaces.FN.equals(b.name().uri())) {
            // a function it looks up may count by name with any picture
            Numbering.readNames();
            return b.with(Higher.lookup(k.namespaces, k.lookup, x -> bound(k, x)));
        }
        return bound(k, b);
    }

    /** {@code b} with the default collation and the decimal formats of the place {@code k} compiles. */
    private static Builtin bound(Compiler k, Builtin b) {
        if (k.collation != Collation.CODEPOINT) b = Library.INSTANCE.withCollation(b, k.collation);
        return Formats.site(k, b);
    }

    /** A static call of a built-in function: no frame of its own, in the caller's focus. */
    static final class Static extends Code {
        final Builtin function;
        final Code[] args;
        final Coerce[] coerce;
        final boolean partial;

        Static(int at, Builtin function, Code[] args, boolean compatible) {
            super(at);
            this.function = function;
            this.args = args;
            Coerce[] cs = function.coerce;
            if (compatible) {
                cs = new Coerce[args.length];
                for (int i = 0; i < cs.length; i++) cs[i] = new Coerce(function.params().get(i), true);
            }
            this.coerce = cs;
            boolean p = false;
            for (Code a : args) p |= a == null;
            this.partial = p;
        }

        @Override
        public Sequence eval(Ctx c) {
            c.run.tick();
            if (partial) {
                Sequence[] a = new Sequence[args.length];
                for (int i = 0; i < a.length; i++) {
                    if (args[i] != null) a[i] = c.hold(coerce[i].apply(args[i].eval(c), c, "XPTY0004", at));
                }
                c.run.chargeBuilt(64 + 8L * a.length);
                return new Fn.Partial(new Fn.Named(function, c.item, c.pos, c.size), a);
            }
            if ((function.unary != null || function.binary != null) && !function.lazy()) {
                Sequence first = coerce[0].apply(args[0].eval(c), c, "XPTY0004", at);
                try {
                    if (function.unary != null) return function.unary.call(c, first, at);
                    Sequence second = coerce[1].apply(args[1].eval(c), c, "XPTY0004", at);
                    return function.binary.call(c, first, second, at);
                } catch (dev.rail8.xslt.xdm.XdmError e) {
                    throw Errors.placed(e, at);
                }
            }
            Sequence[] a = new Sequence[args.length];
            if (function.lazy()) {
                for (int i = 0; i < a.length; i++) a[i] = lazy(args[i], coerce[i], c);
            } else {
                for (int i = 0; i < a.length; i++) a[i] = coerce[i].apply(args[i].eval(c), c, "XPTY0004", at);
            }
            // the body of Builtin.invoke, here so that a call nests one Java frame less
            if (function.impl == null) throw Unavailable.function(function.name().eqName() + "#" + a.length);
            try {
                return function.impl.call(c, a, at);
            } catch (dev.rail8.xslt.xdm.XdmError e) {
                throw Errors.placed(e, at);
            }
        }

        @Override public boolean single() { return !function.result().occurrence().allowsMany(); }

        @Override public Item one(Ctx c) { return oneOf(eval(c), at); }

        /**
         * An argument the function reads as it needs it: as it is when the parameter needs no conversion; atomized and
         * converted as it is read when the parameter is any atomic type with {@code *}, an integer range passed on as it
         * is when its integers already are of that type; any other parameter type is converted at once.
         */
        private Sequence lazy(Code arg, Coerce coerce, Ctx c) {
            if (coerce.none()) return arg.lazy(c);
            if (coerce.streams()) return coerce.streamed(arg.lazy(c), "XPTY0004", at);
            return coerce.apply(arg.eval(c), c, "XPTY0004", at);
        }

        /** A call of a function that reads its arguments as it needs them is made at once: its result reads lazily. */
        @Override
        public Sequence lazy(Ctx c) { return function.lazy() && !partial ? eval(c) : super.lazy(c); }

        @Override
        public Sequence held(Ctx c) { return c.hold(eval(c)); }
    }

    static Code functionRef(Compiler k, Expr.FunctionRef r) {
        if (r.function() instanceof UserFunction u) return new Compiler.Const(r.at(), u);
        Builtin b = builtin(k, r.function());
        Formats.readNames(b, null);
        return new Ref(r.at(), b);
    }

    /** {@code name#arity}: the function item, with the focus it is made in when the function reads the focus. */
    static final class Ref extends Code {
        final Builtin function;
        final Fn.Named unbound;

        Ref(int at, Builtin function) {
            super(at);
            this.function = function;
            this.unbound = function.focusDependent() ? null : new Fn.Named(function, null, 0, 0);
        }

        @Override
        public Sequence eval(Ctx c) {
            if (unbound != null) return unbound;
            c.run.chargeBuilt(48);
            return new Fn.Named(function, c.item, c.pos, c.size);
        }
    }

    static Code arrow(Compiler k, Expr.Arrow a) {
        Object[] calls = new Object[a.calls().size()];
        for (int i = 0; i < calls.length; i++) {
            Expr.Applied ap = a.calls().get(i);
            Code[] args = k.all(ap.args());
            calls[i] = ap.function() instanceof UserFunction u
                    ? new Applied(ap.at(), null, new Compiler.Const(ap.at(), u), args, k.compatible)
                    : ap.function() != null
                    ? new Applied(ap.at(), applied(k, ap.function(), args), null, args, k.compatible)
                    : new Applied(ap.at(), null, k.compile(ap.dynamic()), args, k.compatible);
        }
        return new Arrow(a.at(), k.compile(a.base()), calls);
    }

    /**
     * The built-in function of an arrow application with its own arguments {@code args}, after the value so far: the
     * picture, if it takes one, is the first of them.
     */
    private static Builtin applied(Compiler k, Callable f, Code[] args) {
        Builtin b = builtin(k, f);
        Formats.readNames(b, args.length > 0 ? args[0] : null);
        return b;
    }

    /** One arrow application: its function, static or dynamic, and its own arguments after the value so far. */
    static final class Applied {
        final int at;
        final Builtin function;
        final Code dynamic;
        final Code[] args;
        final Coerce[] coerce;

        Applied(int at, Builtin function, Code dynamic, Code[] args, boolean compatible) {
            this.at = at;
            this.function = function;
            this.dynamic = dynamic;
            this.args = args;
            Coerce[] cs = null;
            if (function != null) {
                cs = function.coerce;
                if (compatible) {
                    cs = new Coerce[args.length + 1];
                    for (int i = 0; i < cs.length; i++) cs[i] = new Coerce(function.params().get(i), true);
                }
            }
            this.coerce = cs;
        }

        /** The arguments: the value so far, then each of its own, held; null for a placeholder. */
        Sequence[] args(Sequence first, Ctx c) {
            Sequence[] a = new Sequence[args.length + 1];
            a[0] = first;
            for (int i = 0; i < args.length; i++) a[i + 1] = args[i] == null ? null : c.hold(args[i].iterate(c));
            return a;
        }

        boolean partial() {
            for (Code a : args) if (a == null) return true;
            return false;
        }

        /** Applies it to {@code v}. */
        Sequence apply(Sequence v, Ctx c) {
            Sequence[] a = args(v, c);
            if (function == null) return Fn.call(Fn.function(dynamic.eval(c), at), c, a, at, true);
            c.run.tick();
            if (partial()) {
                for (int i = 0; i < a.length; i++) if (a[i] != null) a[i] = c.hold(coerce[i].apply(a[i], c, "XPTY0004", at));
                c.run.chargeBuilt(64 + 8L * a.length);
                return new Fn.Partial(new Fn.Named(function, c.item, c.pos, c.size), a);
            }
            for (int i = 0; i < a.length; i++) a[i] = coerce[i].apply(a[i], c, "XPTY0004", at);
            return c.hold(function.invoke(c, a, at));
        }
    }

    /** {@code base => a1 => a2 ...}, applied in a loop. */
    static final class Arrow extends Code {
        final Code base;
        final Object[] calls;

        Arrow(int at, Code base, Object[] calls) {
            super(at);
            this.base = base;
            this.calls = calls;
        }

        @Override
        public Sequence eval(Ctx c) { return upTo(calls.length, c); }

        private Sequence upTo(int n, Ctx c) {
            Sequence v = c.hold(base.iterate(c));
            for (int i = 0; i < n; i++) v = ((Applied) calls[i]).apply(v, c);
            return v;
        }

        @Override
        public boolean tails() {
            Applied last = (Applied) calls[calls.length - 1];
            return last.function == null && !last.partial();
        }

        @Override
        public Sequence tail(Ctx c) {
            Applied last = (Applied) calls[calls.length - 1];
            if (last.function != null || last.partial()) return eval(c);
            Sequence v = upTo(calls.length - 1, c);
            Sequence[] a = last.args(v, c);
            FunctionItem f = Fn.function(last.dynamic.eval(c), last.at);
            if (f instanceof Fn) {
                if (a.length != f.arity()) throw Fn.arity(f, a.length, last.at);
                return new Fn.TailCall(f, a, last.at);
            }
            return Fn.call(f, c, a, last.at);
        }
    }

    static Code inline(Compiler k, Expr.Inline f) {
        int n = f.paramTypes().size();
        Coerce[] params = new Coerce[n];
        List<SequenceType> types = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            SequenceType t = f.paramTypes().get(i) == null ? SequenceType.ANY : f.paramTypes().get(i);
            types.add(t);
            params[i] = new Coerce(t, k.compatible);
        }
        SequenceType result = f.result() == null ? SequenceType.ANY : f.result();
        return new Inline(f.at(), k.compile(f.body()), params, new Coerce(result, k.compatible), f.frameSize(),
                f.captured().clone(), f.into().clone(), new ItemType.FunctionTest(types, result));
    }

    /** An inline function: each evaluation makes a function item with the values of the variables it captures. */
    static final class Inline extends Code {
        final Code body;
        final Coerce[] params;
        final Coerce result;
        final int frameSize;
        final int[] captured;
        final int[] into;
        final ItemType.FunctionTest signature;
        final Fn.Closure closed;

        Inline(int at, Code body, Coerce[] params, Coerce result, int frameSize, int[] captured, int[] into,
               ItemType.FunctionTest signature) {
            super(at);
            this.body = body;
            this.params = params;
            this.result = result;
            this.frameSize = frameSize;
            this.captured = captured;
            this.into = into;
            this.signature = signature;
            this.closed = captured.length == 0
                    ? new Fn.Closure(body, params, result, frameSize, new Sequence[0], into, signature) : null;
        }

        @Override
        public Sequence eval(Ctx c) {
            if (closed != null) return closed;
            Sequence[] values = new Sequence[captured.length];
            for (int i = 0; i < values.length; i++) values[i] = c.slots[captured[i]];
            c.run.chargeBuilt(48 + 8L * values.length);
            return new Fn.Closure(body, params, result, frameSize, values, into, signature);
        }
    }

    /** {@code map { k : v, ... }}: XQDY0137 when two keys are the same key. */
    static final class MapConstructor extends Code {
        final Code[] keys;
        final Code[] values;

        MapConstructor(int at, Code[] keys, Code[] values) {
            super(at);
            this.keys = keys;
            this.values = values;
        }

        @Override
        public Sequence eval(Ctx c) {
            MapItem m = MapItem.EMPTY;
            for (int i = 0; i < keys.length; i++) {
                AtomicValue key = Values.atomizeOne(keys[i].iterate(c), keys[i].at);
                if (key == null) throw Errors.type("XPTY0004", "a map key is one atomic value", keys[i].at);
                if (m.contains(key)) throw Errors.dynamic("XQDY0137", "two entries of a map constructor have the same key", keys[i].at);
                c.run.chargeBuilt(48);
                m = m.put(key, c.hold(values[i].iterate(c)));
            }
            return m;
        }
    }

    /** {@code [a, b]}, each expression a member, or {@code array { e }}, each item of {@code e} a member. */
    static final class ArrayConstructor extends Code {
        final Code[] members;
        final boolean curly;

        ArrayConstructor(int at, Code[] members, boolean curly) {
            super(at);
            this.members = members;
            this.curly = curly;
        }

        @Override
        public Sequence eval(Ctx c) {
            List<Sequence> out = new ArrayList<>();
            if (curly) {
                for (Code m : members) {
                    SequenceIterator it = m.iterate(c);
                    for (Item x; (x = it.next()) != null; ) {
                        c.run.tick();
                        out.add(x);
                    }
                }
            } else {
                for (Code m : members) out.add(c.hold(m.iterate(c)));
            }
            c.run.chargeBuilt(16 + 16L * out.size());
            return ArrayItem.of(out);
        }
    }
}
