package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;

/**
 * The part of a dynamic context XSLT adds to XPath's ({@link Ctx#xsl}): the run's own state, the current template rule
 * and mode, and the tunnel parameters. Immutable: an instruction that changes one makes a new one.
 */
final class XCtx {

    final XRun run;
    /** The current template rule, or null where there is none (a function, a global variable, a named template). */
    final Rule rule;
    /** The current mode, or null where there is none. */
    final Mode mode;
    /** The tunnel parameters, or null for none. */
    final Tunnel tunnel;

    XCtx(XRun run, Rule rule, Mode mode, Tunnel tunnel) {
        this.run = run;
        this.rule = rule;
        this.mode = mode;
        this.tunnel = tunnel;
    }

    static XCtx of(Ctx c) { return (XCtx) c.xsl; }

    /** The context a function body runs in: the run, and no template rule, mode or tunnel parameters. */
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
