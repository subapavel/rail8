package dev.rail8.xslt.run;

import dev.rail8.xslt.ir.Callable;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.SequenceType;

import java.util.List;
import java.util.function.UnaryOperator;

/**
 * A function a stylesheet declares ({@code xsl:function}): its signature, and its body, defined once every function of
 * the stylesheet is known so that bodies may call each other. A call has a frame of its own and no focus; its arguments
 * are converted to the parameters' types (XPTY0004), its result to the declared type (XTTE0780). A call in the tail
 * position of a body is made in place of it, unless the function remembers its results: then a call with arguments
 * identical to an earlier call's in the same run gives that call's result.
 */
public final class UserFunction extends Fn implements Callable {

    private final QName name;
    private final List<SequenceType> params;
    private final SequenceType result;
    private final Coerce[] conv;
    private final Coerce resultConv;
    private final UnaryOperator<Object> enter;
    private Code body;
    private int frameSize;
    private Memo memo = Memo.NONE;

    /** Which results a call remembers for later calls with identical arguments in the same run. */
    public enum Memo {
        /** None: each call evaluates the body. */
        NONE,
        /** Those without a node or function item: the function is proactive, so a node it returns is new each time. */
        VALUES,
        /** All: the function is deterministic, or elidable and cached. */
        ALL
    }

    /** The largest number of argument items a remembered call has. */
    private static final int MAX_KEY_ITEMS = 64;

    /**
     * @param enter what the call's context holds of XSLT's dynamic context, from the caller's ({@link Ctx#xsl})
     */
    public UserFunction(QName name, List<SequenceType> params, SequenceType result, boolean compatible, UnaryOperator<Object> enter) {
        this.name = name;
        this.params = List.copyOf(params);
        this.result = result;
        this.conv = new Coerce[params.size()];
        for (int i = 0; i < conv.length; i++) conv[i] = new Coerce(params.get(i), compatible);
        this.resultConv = new Coerce(result, compatible);
        this.enter = enter;
    }

    /** Sets the body: code over a frame of {@code frameSize} slots whose first slots hold the parameters. */
    public void define(Code body, int frameSize) {
        this.body = body;
        this.frameSize = frameSize;
    }

    /** Sets which results calls remember. */
    public void memoize(Memo memo) { this.memo = memo; }

    @Override public QName name() { return name; }

    @Override public int arity() { return params.size(); }

    @Override public List<SequenceType> params() { return params; }

    @Override public SequenceType result() { return result; }

    @Override public boolean focusDependent() { return false; }

    @Override public boolean foldable() { return false; }

    @Override public ItemType.FunctionTest signature() { return new ItemType.FunctionTest(params, result); }

    @Override
    Sequence once(Ctx c, Sequence[] args, int at) {
        Ctx f = c.frame(frameSize);
        f.xsl = enter.apply(c.xsl);
        for (int i = 0; i < conv.length; i++) f.slots[i] = c.hold(conv[i].apply(args[i], c, "XPTY0004", at));
        List<Object> key = memo == Memo.NONE ? null : key(f.slots);
        if (key != null) {
            Sequence hit = c.run.remembered(key);
            if (hit != null) return hit;
            Sequence r = c.hold(resultConv.none() ? body.eval(f) : resultConv.apply(body.eval(f), c, "XTTE0780", body.at));
            if (memo == Memo.ALL || values(r)) c.run.remember(key, r, 64 + 16L * key.size() + 8 * r.count());
            return r;
        }
        if (resultConv.none()) {
            Sequence r = body.tails() ? body.tail(f) : body.eval(f);
            return r instanceof TailCall ? r : c.hold(r);
        }
        return c.hold(resultConv.apply(body.eval(f), c, "XTTE0780", body.at));
    }

    /**
     * The key of a call with these converted arguments: the function, then for each argument its length and its items,
     * a node by identity and an atomic value by its type and value; null when an argument holds a function item or the
     * arguments hold too many items to remember.
     */
    private List<Object> key(Object[] slots) {
        List<Object> key = new java.util.ArrayList<>();
        key.add(this);
        for (int i = 0; i < conv.length; i++) {
            Sequence s = (Sequence) slots[i];
            long n = s.count();
            if (key.size() + n > MAX_KEY_ITEMS) return null;
            key.add(n);
            SequenceIterator it = s.iterate();
            for (Item item; (item = it.next()) != null; ) {
                switch (item) {
                    case NodeItem node -> key.add(node);
                    case AtomicValue a -> key.add(new Atom(a));
                    default -> { return null; }
                }
            }
        }
        return key;
    }

    /** Whether {@code s} holds atomic values only. */
    private static boolean values(Sequence s) {
        SequenceIterator it = s.iterate();
        for (Item item; (item = it.next()) != null; ) if (!(item instanceof AtomicValue)) return false;
        return true;
    }

    /** An atomic value as part of a key: equal to another of the same type, the same key and the same lexical form. */
    private record Atom(AtomicValue value) {
        @Override
        public boolean equals(Object o) {
            return o instanceof Atom(AtomicValue v) && v.type() == value.type() && v.sameKey(value)
                    && v.stringValue().equals(value.stringValue());
        }

        @Override
        public int hashCode() { return value.keyHash() * 31 + value.type().hashCode(); }
    }

    /** Calls it with {@code args}, in the context of the caller. */
    public Sequence call(Ctx c, Sequence[] args, int at) { return run(c, args, at); }

    /** A static call of a declared function. */
    static final class StaticCall extends Code {
        final UserFunction function;
        final Code[] args;
        final boolean partial;

        StaticCall(int at, UserFunction function, Code[] args) {
            super(at);
            this.function = function;
            this.args = args;
            boolean p = false;
            for (Code a : args) p |= a == null;
            this.partial = p;
        }

        private Sequence[] args(Ctx c) {
            Sequence[] a = new Sequence[args.length];
            for (int i = 0; i < a.length; i++) a[i] = args[i] == null ? null : c.hold(args[i].iterate(c));
            return a;
        }

        @Override
        public Sequence eval(Ctx c) {
            Sequence[] a = args(c);
            if (partial) {
                c.run.chargeBuilt(64 + 8L * a.length);
                return new Partial(function, a);
            }
            return function.run(c, a, at);
        }

        @Override public boolean tails() { return !partial; }

        @Override
        public Sequence tail(Ctx c) {
            if (partial) return eval(c);
            return new TailCall(function, args(c), at);
        }
    }
}
