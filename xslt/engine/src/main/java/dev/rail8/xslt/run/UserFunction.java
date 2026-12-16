package dev.rail8.xslt.run;

import dev.rail8.xslt.ir.Callable;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceType;

import java.util.List;
import java.util.function.UnaryOperator;

/**
 * A function a stylesheet declares ({@code xsl:function}): its signature, and its body, defined once every function of
 * the stylesheet is known so that bodies may call each other. A call has a frame of its own and no focus; its arguments
 * are converted to the parameters' types (XTTE0790), its result to the declared type (XTTE0780). A call in the tail
 * position of a body is made in place of it.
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
        for (int i = 0; i < conv.length; i++) f.slots[i] = c.hold(conv[i].apply(args[i], c, "XTTE0790", at));
        if (resultConv.none()) {
            Sequence r = body.tails() ? body.tail(f) : body.eval(f);
            return r instanceof TailCall ? r : c.hold(r);
        }
        return c.hold(resultConv.apply(body.eval(f), c, "XTTE0780", body.at));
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
