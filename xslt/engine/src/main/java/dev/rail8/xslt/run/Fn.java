package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.ArrayItem;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.FunctionItem;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.MapItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.SequenceType;
import dev.rail8.xslt.xdm.XdmError;

import java.util.ArrayList;
import java.util.List;

/**
 * The function items the code makes: inline functions with what they captured, built-in functions by name with the
 * focus they bind, and partial applications. Calling one is a non-tail frame of the run; a call in the tail position of
 * an inline function's body returns a {@link TailCall} instead, which the caller's loop makes without a frame of its own.
 */
public abstract class Fn implements FunctionItem {

    /** Its name, or null for an anonymous function. */
    abstract QName name();

    /** One call, its arguments not yet converted: a {@link TailCall} when the body ends in one. */
    abstract Sequence once(Ctx c, Sequence[] args, int at);

    /** Calls {@code f}, a function item, with {@code args}: maps and arrays look up, others run. */
    static Sequence call(FunctionItem f, Ctx c, Sequence[] args, int at) {
        if (args.length != f.arity()) {
            throw Errors.type("XPTY0004", "a function of arity " + f.arity() + " called with " + args.length + " arguments", at);
        }
        c.run.tick();
        return switch (f) {
            case MapItem m -> {
                AtomicValue key = Values.atomizeOne(args[0].iterate(), at);
                if (key == null) throw Errors.type("XPTY0004", "a map is called with one key", at);
                Sequence v = m.get(key);
                yield v == null ? Items.EMPTY : v;
            }
            case ArrayItem a -> {
                Item k = Values.atomizeOne(args[0].iterate(), at);
                if (!(k instanceof IntegerValue i)) throw Errors.type("XPTY0004", "an array is called with one integer", at);
                yield member(a, i, at);
            }
            case Fn fn -> fn.run(c, args, at);
            default -> throw new IllegalStateException(f.getClass().getName());
        };
    }

    /**
     * Calls {@code f} with {@code args}, or, when an argument is null (a placeholder), makes the partial application of
     * {@code f} that fixes the others.
     */
    static Sequence call(FunctionItem f, Ctx c, Sequence[] args, int at, boolean placeholders) {
        for (Sequence a : args) {
            if (a == null) {
                if (args.length != f.arity()) throw arity(f, args.length, at);
                c.run.chargeBuilt(32 + 8L * args.length);
                return new Partial(f, args);
            }
        }
        return call(f, c, args, at);
    }

    /** Member {@code i}, from 1, of {@code a}: FOAY0001 when there is none. */
    static Sequence member(ArrayItem a, IntegerValue i, int at) {
        if (!i.isLong() || i.longValue() < 1 || i.longValue() > a.size()) {
            throw Errors.dynamic("FOAY0001", "array index " + i.stringValue() + " is outside 1 to " + a.size(), at);
        }
        return a.get(i.longValue() - 1);
    }

    /**
     * A call: one non-tail frame, in which tail calls loop. An inline function's body is evaluated here rather than in
     * {@link #once}, so a call nests one Java frame less: the deepest recursion a thread's stack holds is that much deeper.
     */
    final Sequence run(Ctx c, Sequence[] args, int at) {
        c.run.enter();
        try {
            FunctionItem fn = this;
            Sequence[] a = args;
            int where = at;
            while (true) {
                Sequence r;
                if (fn instanceof Closure cl) {
                    Ctx f = cl.bind(c, a, where);
                    if (cl.result.none()) {
                        r = cl.body.tails() ? cl.body.tail(f) : cl.body.eval(f);
                        if (!(r instanceof TailCall)) r = c.hold(r);
                    } else {
                        r = c.hold(cl.result.apply(cl.body.eval(f), c, "XPTY0004", cl.body.at));
                    }
                } else {
                    r = fn instanceof Fn other ? other.once(c, a, where) : call(fn, c, a, where);
                }
                if (!(r instanceof TailCall t)) return r;
                c.run.tick();
                if (t.args.length != t.fn.arity()) {
                    throw Errors.type("XPTY0004", "a function of arity " + t.fn.arity() + " called with " + t.args.length + " arguments", t.at);
                }
                fn = t.fn;
                a = t.args;
                where = t.at;
            }
        } finally {
            c.run.leave();
        }
    }

    /** A call to make in place of the one that returns it, with no frame of its own. */
    static final class TailCall implements Sequence {
        final FunctionItem fn;
        final Sequence[] args;
        final int at;

        TailCall(FunctionItem fn, Sequence[] args, int at) {
            this.fn = fn;
            this.args = args;
            this.at = at;
        }

        @Override
        public SequenceIterator iterate() { throw new IllegalStateException("a tail call is never read as a value"); }
    }

    /** An inline function: its code, its parameters' conversions and the values it captured. */
    static final class Closure extends Fn {
        final Code body;
        private final Coerce[] params;
        final Coerce result;
        private final int frameSize;
        private final Sequence[] captured;
        private final int[] into;
        private final ItemType.FunctionTest signature;

        Closure(Code body, Coerce[] params, Coerce result, int frameSize, Sequence[] captured, int[] into,
                ItemType.FunctionTest signature) {
            this.body = body;
            this.params = params;
            this.result = result;
            this.frameSize = frameSize;
            this.captured = captured;
            this.into = into;
            this.signature = signature;
        }

        @Override QName name() { return null; }

        @Override public int arity() { return params.length; }

        @Override public ItemType.FunctionTest signature() { return signature; }

        /** The frame of one call: the arguments converted to the parameters' types, and the captured values. */
        Ctx bind(Ctx c, Sequence[] args, int at) {
            Ctx f = c.frame(frameSize);
            if (f.xsl instanceof Ctx.Xsl x) f.xsl = x.inDynamicCall();
            for (int i = 0; i < params.length; i++) f.slots[i] = c.hold(params[i].apply(args[i], c, "XPTY0004", at));
            for (int i = 0; i < into.length; i++) f.slots[into[i]] = captured[i];
            return f;
        }

        @Override
        Sequence once(Ctx c, Sequence[] args, int at) {
            Ctx f = bind(c, args, at);
            if (result.none()) {
                Sequence r = body.tails() ? body.tail(f) : body.eval(f);
                return r instanceof TailCall ? r : c.hold(r);
            }
            return c.hold(result.apply(body.eval(f), c, "XPTY0004", body.at));
        }
    }

    /** A built-in function as an item: the focus it binds when it reads one. Called so, it sees no XSLT current item. */
    static final class Named extends Fn {
        private final Builtin builtin;
        private final Item item;
        private final long pos;
        private final long size;

        Named(Builtin builtin, Item item, long pos, long size) {
            this.builtin = builtin;
            this.item = item;
            this.pos = pos;
            this.size = size;
        }

        @Override QName name() { return builtin.name(); }

        @Override public int arity() { return builtin.arity(); }

        @Override
        public ItemType.FunctionTest signature() { return new ItemType.FunctionTest(builtin.params(), builtin.result()); }

        @Override
        Sequence once(Ctx c, Sequence[] args, int at) {
            Sequence[] a = new Sequence[args.length];
            for (int i = 0; i < a.length; i++) a[i] = builtin.coerce[i].apply(args[i], c, "XPTY0004", at);
            Ctx f = c.focus();
            f.item = item;
            f.pos = pos;
            f.size = size;
            f.current = null;
            if (f.xsl instanceof Ctx.Xsl x) f.xsl = x.inDynamicCall();
            return c.hold(builtin.invoke(f, a, at));
        }
    }

    /** A partial application: a function with some arguments fixed; {@link #arity()} is the number of placeholders. */
    static final class Partial extends Fn {
        private final FunctionItem base;
        private final Sequence[] fixed;
        private final int arity;

        Partial(FunctionItem base, Sequence[] fixed) {
            this.base = base;
            this.fixed = fixed;
            int n = 0;
            for (Sequence s : fixed) if (s == null) n++;
            this.arity = n;
        }

        @Override QName name() { return null; }

        @Override public int arity() { return arity; }

        @Override
        public ItemType.FunctionTest signature() {
            ItemType.FunctionTest s = base.signature();
            List<SequenceType> params = new ArrayList<>();
            for (int i = 0; i < fixed.length; i++) if (fixed[i] == null) params.add(i < s.params().size() ? s.params().get(i) : SequenceType.ANY);
            return new ItemType.FunctionTest(params, s.result());
        }

        @Override
        Sequence once(Ctx c, Sequence[] args, int at) {
            Sequence[] all = fixed.clone();
            int k = 0;
            for (int i = 0; i < all.length; i++) if (all[i] == null) all[i] = args[k++];
            return base instanceof Fn f ? f.once(c, all, at) : call(base, c, all, at);
        }
    }

    /** The name of a function item, or null for an anonymous function, a map or an array. */
    public static QName nameOf(FunctionItem f) {
        return f instanceof Fn fn ? fn.name() : null;
    }

    /** XPTY0004 for a value that is not one function item. */
    static FunctionItem function(Sequence v, int at) {
        SequenceIterator it = v.iterate();
        Item i = it.next();
        if (!(i instanceof FunctionItem f) || it.next() != null) {
            throw Errors.type("XPTY0004", "a dynamic call needs exactly one function item", at);
        }
        return f;
    }

    static XdmError arity(FunctionItem f, int n, int at) {
        return Errors.type("XPTY0004", "a function of arity " + f.arity() + " called with " + n + " arguments", at);
    }
}
