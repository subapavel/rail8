package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.Code;
import dev.rail8.xslt.run.Convert;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceType;
import dev.rail8.xslt.xdm.XdmError;

/**
 * A template: its parameters and its body over a frame of its own. A template rule is invoked on an item, a named
 * template on the focus of its caller (or none, when its context item is absent).
 */
final class Template {

    /** A declared parameter: its slot in the frame, and its value when the caller passes none. */
    static final class Param {
        final QName name;
        final int slot;
        final boolean tunnel;
        /** Whether it is declared required. */
        final boolean required;
        /** Whether a value must be passed: it is required, or it has no default and its type does not allow none. */
        final boolean mandatory;
        final Convert as;
        /** The default value. */
        final Code value;
        final int at;

        Param(QName name, int slot, boolean tunnel, boolean required, boolean mandatory, Convert as, Code value, int at) {
            this.name = name;
            this.slot = slot;
            this.tunnel = tunnel;
            this.required = required;
            this.mandatory = mandatory;
            this.as = as;
            this.value = value;
            this.at = at;
        }
    }

    final QName name;
    final int at;
    final int precedence;
    /** The lowest import precedence of the modules its module imports: what xsl:apply-imports may choose from. */
    int importLow = Integer.MIN_VALUE;
    Param[] params = new Param[0];
    Inst body;
    /** The deepest its body's instructions and literal result elements nest. */
    int nesting;
    int frameSize;
    Convert result;
    /** Whether the body reads the context size, so a caller must compute it. */
    boolean usesLast;
    /** For a named template: the required type of its context item, or null; whether the context item is absent. */
    SequenceType contextType;
    boolean contextAbsent;
    boolean contextRequired;
    /** The template's declaration index, for the order of rules of equal precedence and priority. */
    final int order;

    Template(QName name, int at, int precedence, int order) {
        this.name = name;
        this.at = at;
        this.precedence = precedence;
        this.order = order;
    }

    /**
     * Writes the template's result to {@code out}, invoked from {@code caller} with {@code item} as the context item at
     * {@code pos} of {@code size} (no focus when item is null), as rule {@code rule} of {@code mode}.
     */
    void invoke(Ctx caller, Item item, long pos, long size, Rule rule, Mode mode, XCtx.Args args, XCtx.Tunnel tunnel,
                Emit out, int callAt) {
        if (contextAbsent) {
            item = null;
        } else if (item == null) {
            if (contextRequired) throw XdmError.at("XTTE3090", "the " + this + " needs a context item", callAt);
        } else if (contextType != null && !contextType.matches(item)) {
            throw XdmError.at("XTTE0590", "the context item is not of the type the template requires", callAt);
        }
        caller.run.enter();
        caller.run.nest(nesting);
        try {
            Ctx f = caller.frame(frameSize);
            if (item != null) {
                f.item = item;
                f.pos = pos;
                f.size = size;
            }
            f.current = item;
            XCtx x = XCtx.of(caller);
            f.xsl = new XCtx(x.run, contextAbsent ? null : rule, mode, tunnel, x.state);
            if (body instanceof Inst.Abstract) body.push(f, out);
            bind(f, args, tunnel, callAt);
            if (result == null || result.none()) {
                body.push(f, out);
            } else {
                Sequence v = result.apply(body.eval(f), f, "XTTE0505", at);
                out.items(v.iterate(), at);
            }
        } finally {
            caller.run.unnest(nesting);
            caller.run.leave();
        }
    }

    /** Binds each parameter in {@code f}: to the value passed, converted to its type, or to its default. */
    void bind(Ctx f, XCtx.Args args, XCtx.Tunnel tunnel, int callAt) {
        for (Param p : params) {
            Sequence v = p.tunnel ? XCtx.Tunnel.lookup(tunnel, p.name) : args.lookup(p.name);
            if (v == null) {
                if (p.mandatory) {
                    throw XdmError.at("XTDE0700", "no value is passed for the required parameter $" + p.name.lexical(), callAt);
                }
                v = p.value.eval(f);
            } else if (p.as != null && !p.as.none()) {
                v = p.as.apply(v, f, "XTTE0590", p.at);
            }
            f.slots[p.slot] = f.hold(v);
        }
    }

    @Override public String toString() { return name == null ? "template rule at " + at : "template " + name.lexical(); }
}
