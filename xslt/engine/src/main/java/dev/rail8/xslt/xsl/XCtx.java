package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;

/**
 * The part of a dynamic context XSLT adds to XPath's ({@link Ctx#xsl}): the run's own state, the current template rule
 * and mode, the tunnel parameters and the output state. Immutable: an instruction that changes one makes a new one.
 */
final class XCtx implements Ctx.Xsl {

    /** A state bit: instructions write in temporary output state, to no final result tree. */
    static final int TEMPORARY = 1;
    /** A state bit: the current output URI is absent, as in a function, a global variable or a dynamic call. */
    static final int NO_OUTPUT_URI = 2;


    final XRun run;
    /** The current template rule, or null where there is none (a function, a global variable, a named template). */
    final Rule rule;
    /** The current mode, or null where there is none. */
    final Mode mode;
    /** The tunnel parameters, or null for none. */
    final Tunnel tunnel;
    /** The bits {@link #TEMPORARY} and {@link #NO_OUTPUT_URI}. */
    final int state;
    /**
     * Whether instructions write to a temporary tree or another destination that is not a final result tree: true within
     * the content of a variable, parameter or function, false within the templates a run starts with.
     */
    final boolean temporary;
    /** This context with more state bits, by those bits, each made when first asked for. */
    private XCtx[] more;

    XCtx(XRun run, Rule rule, Mode mode, Tunnel tunnel, int state) {
        this.run = run;
        this.rule = rule;
        this.mode = mode;
        this.tunnel = tunnel;
        this.state = state;
        this.temporary = (state & TEMPORARY) != 0;
    }

    /** This context in temporary output state. */
    XCtx temporary() { return with(TEMPORARY); }

    /** In a dynamic function call the current output URI is absent. */
    @Override public Object inDynamicCall() { return with(NO_OUTPUT_URI); }

    private XCtx with(int bits) {
        int s = state | bits;
        if (s == state) return this;
        if (more == null) more = new XCtx[4];
        XCtx t = more[s];
        if (t == null) more[s] = t = new XCtx(run, rule, mode, tunnel, s);
        return t;
    }

    static XCtx of(Ctx c) { return (XCtx) c.xsl; }

    /**
     * The context a function body runs in: the run, no template rule, mode or tunnel parameters, and temporary output
     * state.
     */
    XCtx bare() { return run.bare; }

    /** Tunnel parameters: a chain of names and values, the latest binding of a name first. */
    record Tunnel(QName name, Sequence value, Tunnel next) {
        static Sequence lookup(Tunnel t, QName name) {
            for (; t != null; t = t.next) if (t.name.equals(name)) return t.value;
            return null;
        }
    }

    /** The parameters a call passes: names and values, at most a few, looked up by name. */
    record Args(QName[] names, Sequence[] values) {
        static final Args NONE = new Args(new QName[0], new Sequence[0]);

        Sequence lookup(QName name) {
            for (int i = 0; i < names.length; i++) if (names[i].equals(name)) return values[i];
            return null;
        }
    }

    /** The focus a template is invoked on: an item and its position in a sequence of a size. */
    record Focus(Item item, long pos, long size) { }
}
