package dev.rail8.xslt.xsl;

import dev.rail8.xslt.Diagnostics;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.run.Deferred;
import dev.rail8.xslt.run.Values;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.XdmError;

import java.util.ArrayList;
import java.util.List;

/** The state of one run of a stylesheet: its global variables' values, its messages and its global context item. */
final class XRun {

    final Sheet sheet;
    final XCtx bare;
    /** The context the initial template or mode runs in: final output state. */
    final XCtx top;
    final Item globalItem;
    final Diagnostics diagnostics;
    /** The messages, each a document node, in order. */
    final List<NodeItem> messages = new ArrayList<>();
    /** The nodes each general pattern matches in a tree, by pattern and tree, once computed. */
    final java.util.Map<Object, java.util.Set<dev.rail8.xslt.xdm.Item>> matched = new java.util.HashMap<>();
    /** The index of each key over each tree it has searched in this run, by key and tree. */
    final java.util.Map<Object, Object> keyIndexes = new java.util.HashMap<>();
    /** The nodes a key search found for one value, by that value's list of places in its index, for this run. */
    final java.util.Map<long[], dev.rail8.xslt.xdm.Sequence> keyFound = new java.util.IdentityHashMap<>();
    /**
     * For each xsl:number and each level above the node it numbers, the last node it numbered there: its tree, its index,
     * its number, and what the count depended on.
     */
    final java.util.Map<Number, Object[][]> numbered = new java.util.HashMap<>();

    XRun(Sheet sheet, Item globalItem, Diagnostics diagnostics) {
        this.sheet = sheet;
        this.globalItem = globalItem;
        this.diagnostics = diagnostics;
        this.bare = new XCtx(this, null, null, null, null, XCtx.TEMPORARY | XCtx.NO_OUTPUT_URI);
        this.top = new XCtx(this, null, null, null, null, 0);
    }

    Mode defaultMode() { return sheet.defaultMode; }

    void message(NodeItem doc, boolean terminate, int at) {
        messages.add(doc);
        diagnostics.message(sheet.positions.where(at), doc.stringValue(), terminate);
    }

    /** A global variable's value in this run, computed on its first read. */
    static final class Global implements Deferred {
        private final Sheet.Global g;
        private final XRun run;
        private Sequence value;
        private boolean busy;

        Global(Sheet.Global g, XRun run) {
            this.g = g;
            this.run = run;
        }

        @Override
        public Sequence value(Ctx c) {
            Sequence v = value;
            if (v != null) return v;
            if (busy) throw XdmError.at("XTDE0640", "the value of $" + g.name.lexical() + " depends on itself", g.at);
            busy = true;
            try {
                Ctx f = new Ctx(c.run, c.env, new Sequence[g.frameSize]);
                Item item = g.library ? null : run.globalItem;
                if (item != null) {
                    f.item = item;
                    f.pos = 1;
                    f.size = 1;
                }
                f.current = item;
                f.xsl = run.bare;
                v = f.hold(g.value.eval(f));
                value = v;
                return v;
            } finally {
                busy = false;
            }
        }
    }

    /** The string value of the item a message's {@code select} gives, for diagnostics. */
    static String text(Sequence s) {
        StringBuilder b = new StringBuilder();
        for (var it = s.iterate(); ; ) {
            Item i = it.next();
            if (i == null) break;
            b.append(Values.string(i, -1));
        }
        return b.toString();
    }
}
