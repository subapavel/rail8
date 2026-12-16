package dev.rail8.xslt.run;

import dev.rail8.xslt.ir.Callable;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceType;

import java.util.List;

/**
 * A built-in function of one arity: its signature, what it depends on, and its implementation. A function the engine
 * names but does not implement yet has none: calling it is {@link Unavailable}.
 */
public final class Builtin implements Callable {

    /** It reads the focus. */
    static final int FOCUS = 1;
    /** Its result depends on its arguments only, so a call with constant arguments may be evaluated at build. */
    static final int PURE = 2;
    /** It reads its arguments of type {@code item()*} as it needs them, while it runs. */
    static final int LAZY = 4;
    /** It reads the run's context besides its arguments: the clock, the implicit timezone or the static base URI. */
    static final int CONTEXT = 8;

    /** The implementation: {@code args} already converted to the parameters' types. */
    @FunctionalInterface
    interface Impl {
        Sequence call(Ctx c, Sequence[] args, int at);
    }

    private final QName name;
    private final List<SequenceType> params;
    private final SequenceType result;
    private final int flags;
    final Impl impl;
    final Coerce[] coerce;

    Builtin(QName name, List<SequenceType> params, SequenceType result, int flags, Impl impl) {
        this.name = name;
        this.params = List.copyOf(params);
        this.result = result;
        this.flags = flags;
        this.impl = impl;
        this.coerce = new Coerce[params.size()];
        for (int i = 0; i < coerce.length; i++) coerce[i] = new Coerce(params.get(i), false);
    }

    /** The same function done by {@code impl}: for a call that needs what the compiler knows of its place. */
    Builtin with(Impl impl) { return new Builtin(name, params, result, flags, impl); }

    @Override public QName name() { return name; }

    @Override public int arity() { return params.size(); }

    @Override public List<SequenceType> params() { return params; }

    @Override public SequenceType result() { return result; }

    @Override public boolean focusDependent() { return (flags & FOCUS) != 0; }

    @Override public boolean foldable() { return (flags & PURE) != 0 && (flags & (FOCUS | CONTEXT)) == 0 && impl != null; }

    boolean lazy() { return (flags & LAZY) != 0; }

    /** Whether the engine implements it. */
    boolean implemented() { return impl != null; }

    /** Calls it with arguments already converted, in {@code c}, whose focus is the call's. */
    Sequence invoke(Ctx c, Sequence[] args, int at) {
        if (impl == null) throw Unavailable.function(name.eqName() + "#" + params.size());
        try {
            return impl.call(c, args, at);
        } catch (dev.rail8.xslt.xdm.XdmError e) {
            throw Errors.placed(e, at);
        }
    }

    @Override
    public String toString() { return name.eqName() + "#" + params.size(); }
}
