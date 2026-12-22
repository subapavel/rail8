package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.Code;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.XdmError;

import java.util.Map;

/** The instructions that invoke templates: apply-templates, call-template, apply-imports and next-match. */
final class Apply {

    private Apply() { }

    /** The parameters an instruction passes: names, values, and which are tunnel parameters. */
    static final class WithParams {
        static final WithParams NONE = new WithParams(new QName[0], new Code[0], new boolean[0]);

        final QName[] names;
        final Code[] values;
        final boolean[] tunnel;
        final int plain;

        WithParams(QName[] names, Code[] values, boolean[] tunnel) {
            this.names = names;
            this.values = values;
            this.tunnel = tunnel;
            int n = 0;
            for (boolean t : tunnel) if (!t) n++;
            this.plain = n;
        }

        XCtx.Args args(Ctx c) {
            if (plain == 0) return XCtx.Args.NONE;
            QName[] ns = new QName[plain];
            Sequence[] vs = new Sequence[plain];
            int k = 0;
            for (int i = 0; i < names.length; i++) {
                if (tunnel[i]) continue;
                ns[k] = names[i];
                vs[k++] = values[i].held(c);
            }
            return new XCtx.Args(ns, vs);
        }

        XCtx.Tunnel tunnel(Ctx c, XCtx.Tunnel t) {
            if (plain == names.length) return t;
            for (int i = 0; i < names.length; i++) if (tunnel[i]) t = new XCtx.Tunnel(names[i], values[i].held(c), t);
            return t;
        }
    }

    /** {@code xsl:apply-templates}. */
    static final class Templates extends Inst {
        final Code select;
        /** The mode, or null for the current mode. */
        final Mode mode;
        final WithParams params;
        /** Whether {@code select} is the default, the children of the context node, which must then be a node. */
        final boolean children;

        Templates(int at, Code select, Mode mode, WithParams params, boolean children) {
            super(at);
            this.select = select;
            this.mode = mode;
            this.params = params;
            this.children = children;
        }

        @Override
        void push(Ctx c, Emit out) {
            if (children && c.item != null && !(c.item instanceof NodeItem)) {
                throw XdmError.at("XTTE0510", "xsl:apply-templates with no select needs a context node", at);
            }
            XCtx x = XCtx.of(c);
            Mode m = mode != null ? mode : x.mode != null ? x.mode : x.run.defaultMode();
            XCtx.Args args = params.args(c);
            XCtx.Tunnel t = params.tunnel(c, x.tunnel);
            apply(c, select.iterate(c), m, args, t, out, at);
        }
    }

    /** Applies {@code m}'s rules to each item of {@code items}, from {@code c}. */
    static void apply(Ctx c, SequenceIterator items, Mode m, XCtx.Args args, XCtx.Tunnel t, Emit out, int at) {
        Ctx pc = patternContext(c, m);
        if (m.usesLast) {
            Sequence s = c.hold(items);
            long n = s.count();
            for (long i = 0; i < n; i++) one(c, pc, s.itemAt(i), i + 1, n, m, args, t, out, at);
            return;
        }
        long pos = 0;
        for (Item item; (item = items.next()) != null; ) one(c, pc, item, ++pos, Ctx.UNKNOWN, m, args, t, out, at);
    }

    static Ctx patternContext(Ctx c, Mode m) {
        Ctx pc = c.frame(m.patternFrame);
        pc.xsl = c.xsl;
        return pc;
    }

    private static void one(Ctx c, Ctx pc, Item item, long pos, long size, Mode m, XCtx.Args args, XCtx.Tunnel t, Emit out, int at) {
        c.run.tick();
        if (m.typed && item instanceof NodeItem n && (n.kind() == NodeItem.ELEMENT || n.kind() == NodeItem.ATTRIBUTE)) {
            throw XdmError.at("XTTE3100", "mode " + (m.name == null ? "#unnamed" : m.name.lexical())
                    + " is typed and the node is untyped", at);
        }
        Rule r = m.find(pc, item, -1, Integer.MIN_VALUE, Integer.MAX_VALUE);
        if (r != null) r.template.invoke(c, item, pos, size, r, m, args, t, out, at);
        else builtin(c, pc, item, pos, size, m, args, t, out, at);
    }

    /**
     * The built-in template rule of mode {@code m} for {@code item}; {@code pc} is the context {@link #patternContext} gave
     * for {@code c} and {@code m}, which the rules applied to the children match their patterns in.
     */
    static void builtin(Ctx c, Ctx pc, Item item, long pos, long size, Mode m, XCtx.Args args, XCtx.Tunnel t, Emit out, int at) {
        switch (m.onNoMatch) {
            case TEXT_ONLY_COPY -> {
                if (item instanceof NodeItem n) {
                    switch (n.kind()) {
                        case NodeItem.DOCUMENT, NodeItem.ELEMENT -> children(c, pc, n, false, m, args, t, out, at);
                        case NodeItem.TEXT, NodeItem.ATTRIBUTE -> out.text(n.stringValue());
                        default -> { }
                    }
                } else if (item instanceof AtomicValue a) {
                    out.text(dev.rail8.xslt.run.Values.string(a, at));
                }
            }
            case SHALLOW_COPY -> {
                if (item instanceof NodeItem n) {
                    switch (n.kind()) {
                        case NodeItem.DOCUMENT -> {
                            if (out instanceof Emit.Collect) {
                                Emit.Content d = new Emit.Content(c, true);
                                children(c, pc, n, false, m, args, t, d, at);
                                out.item(NodeItem.of(d.finish(n.tree().baseUri), 0), at);
                            } else children(c, pc, n, false, m, args, t, out, at);
                        }
                        case NodeItem.ELEMENT -> {
                            out.startElement(n.name(), at);
                            for (Map.Entry<String, String> e : Trees.inScope(n).entrySet()) out.namespace(e.getKey(), e.getValue(), at);
                            children(c, pc, n, true, m, args, t, out, at);
                            out.endElement(null);
                        }
                        default -> out.item(n, at);
                    }
                } else out.item(item, at);
            }
            case DEEP_COPY -> out.item(item, at);
            case SHALLOW_SKIP -> {
                if (item instanceof NodeItem n && (n.kind() == NodeItem.DOCUMENT || n.kind() == NodeItem.ELEMENT)) {
                    children(c, pc, n, true, m, args, t, out, at);
                }
            }
            case DEEP_SKIP -> {
                if (item instanceof NodeItem n && n.kind() == NodeItem.DOCUMENT) children(c, pc, n, false, m, args, t, out, at);
            }
            case FAIL -> throw XdmError.at("XTDE0555", "no template rule of mode " + (m.name == null ? "#unnamed" : m.name.lexical())
                    + " matches the item", at);
        }
    }

    /**
     * Applies the mode to the children of {@code n}, its attributes first when {@code attributes}, matching in {@code pc}.
     */
    private static void children(Ctx c, Ctx pc, NodeItem n, boolean attributes, Mode m, XCtx.Args args, XCtx.Tunnel t,
                                 Emit out, int at) {
        c.run.nest(BUILT_IN_LEVEL);
        try {
            apply(c, pc, n, attributes, m, args, t, out, at);
        } finally {
            c.run.unnest(BUILT_IN_LEVEL);
        }
    }

    /**
     * The nesting one level of the built-in template rules counts as. A level holds about as much of the thread's stack as
     * a call of a template does, and the 64 calls deep at which a stream stops being written come with 1024 of nesting:
     * 16 a call.
     */
    static final int BUILT_IN_LEVEL = 16;

    /** {@link #children}, uncounted. */
    private static void apply(Ctx c, Ctx pc, NodeItem n, boolean attributes, Mode m, XCtx.Args args, XCtx.Tunnel t,
                              Emit out, int at) {
        Tree tree = n.tree();
        int h = n.handle();
        boolean sized = m.usesLast;
        long size = Ctx.UNKNOWN;
        if (attributes && n.kind() == NodeItem.ELEMENT) {
            if (sized) {
                size = 0;
                for (int a = tree.data[h]; a >= 0 && a < tree.attributes && tree.attrOwner[a] == h; a++) size++;
            }
            long pos = 0;
            for (int a = tree.data[h]; a >= 0 && a < tree.attributes && tree.attrOwner[a] == h; a++) {
                one(c, pc, NodeItem.of(tree, Tree.ATTRIBUTE | a), ++pos, size, m, args, t, out, at);
            }
        }
        int end = n.kind() == NodeItem.DOCUMENT ? tree.nodes : tree.end[h];
        int first = h + 1;
        if (sized) {
            size = 0;
            for (int k = first; k < end; k = tree.end[k]) size++;
        }
        long pos = 0;
        for (int k = first; k < end; k = tree.end[k]) one(c, pc, NodeItem.of(tree, k), ++pos, size, m, args, t, out, at);
    }

    /** {@code xsl:call-template}. */
    static final class Call extends Inst {
        final QName name;
        Template template;
        final WithParams params;

        Call(int at, QName name, WithParams params) {
            super(at);
            this.name = name;
            this.params = params;
        }

        @Override
        void push(Ctx c, Emit out) {
            XCtx x = XCtx.of(c);
            template.invoke(c, c.item, c.pos, c.size, x.rule, x.mode, params.args(c), params.tunnel(c, x.tunnel), out, at);
        }
    }

    /** {@code xsl:apply-imports} and {@code xsl:next-match}. */
    static final class Next extends Inst {
        final boolean imports;
        final WithParams params;

        Next(int at, boolean imports, WithParams params) {
            super(at);
            this.imports = imports;
            this.params = params;
        }

        @Override
        void push(Ctx c, Emit out) {
            XCtx x = XCtx.of(c);
            Rule r = x.rule;
            if (r == null) throw XdmError.at("XTDE0560", (imports ? "xsl:apply-imports" : "xsl:next-match") + " with no current template rule", at);
            Item item = c.current;
            Mode m = x.mode;
            Ctx pc = patternContext(c, m);
            Rule next = imports ? m.find(pc, item, -1, r.template.importLow, r.precedence - 1)
                    : m.find(pc, item, r.rank, Integer.MIN_VALUE, Integer.MAX_VALUE);
            XCtx.Args args = params.args(c);
            XCtx.Tunnel t = params.tunnel(c, x.tunnel);
            if (next != null) next.template.invoke(c, item, c.pos, c.size, next, m, args, t, out, at);
            else builtin(c, pc, item, c.pos, c.size, m, args, t, out, at);
        }
    }
}
