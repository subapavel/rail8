package dev.rail8.xslt.xsl;

import dev.rail8.xslt.Diagnostics;
import dev.rail8.xslt.Where;
import dev.rail8.xslt.run.Code;
import dev.rail8.xslt.run.Convert;
import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.run.Env;
import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.run.UserFunction;
import dev.rail8.xslt.ser.Params;
import dev.rail8.xslt.ser.Serializer;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.XdmError;

import dev.rail8.xslt.tree.Tree;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A compiled stylesheet: its modes, templates, functions, global variables and output definitions. Immutable once
 * built, so concurrent runs share it; each run keeps its own state in an {@link XRun}.
 */
public final class Sheet {

    /** A global variable or parameter. */
    static final class Global {
        final QName name;
        final boolean param;
        final boolean required;
        final Convert as;
        /** Its value, as a variable computes it, or a parameter when no value is passed. */
        Code value;
        int frameSize;
        /** The value of a static variable or parameter, fixed at build; null for any other. */
        Sequence constant;
        /** Whether a library package declares it: its value cannot see the global context item. */
        boolean library;
        final int at;

        Global(QName name, boolean param, boolean required, Convert as, int at) {
            this.name = name;
            this.param = param;
            this.required = required;
            this.as = as;
            this.at = at;
        }
    }

    final Positions positions;
    final Map<QName, Mode> modes = new HashMap<>();
    Mode defaultMode;
    final Map<QName, Template> named = new HashMap<>();
    final Map<String, UserFunction> functions = new HashMap<>();
    Global[] globals = new Global[0];
    /** Whether the global context item is required, optional or absent, and its type, or null for any item. */
    String globalItemUse = "optional";
    Convert globalItemType;
    final Map<QName, Integer> globalIndex = new HashMap<>();
    /**
     * The serialization parameters a stylesheet has when its xsl:output says nothing: the method and indent follow from
     * the result, and the xml and xhtml methods write the XML declaration.
     */
    static final Params XSLT_DEFAULTS = Params.DEFAULTS.with("method", null).with("indent", null)
            .with("omit-xml-declaration", false);

    /** An {@code xsl:strip-space} or {@code xsl:preserve-space} name test: a null part is a wildcard. */
    record Space(String uri, String local, boolean strip, int precedence, double priority) { }

    /** The whitespace-stripping rules for source trees. */
    final List<Space> space = new java.util.ArrayList<>();

    /** The unnamed output definition, and the named ones. */
    Params output = XSLT_DEFAULTS;
    boolean buildTree = true;
    /** Whether the principal module's outermost element is of version 1.0. */
    boolean xhtmlAsXml;
    final Map<QName, Params> outputs = new HashMap<>();
    /** The base URI of the principal module: the static base URI of the run. */
    String baseUri;

    Sheet(Positions positions) { this.positions = positions; }

    /** Where an offset of an error of this stylesheet is, or null. */
    public Where where(int offset) { return positions.where(offset); }

    /**
     * The unnamed output definition the principal result {@code principal} is serialized with: with no method given, an
     * XHTML {@code html} element first in it chooses xml rather than xhtml when the principal module is of version 1.0.
     */
    public Params output(Sequence principal) { return output(Serializer.defaultMethod(principal)); }

    /**
     * The unnamed output definition a principal result is serialized with when its content chooses the method
     * {@code chosen}, or null when it has not chosen: as {@link #output(Sequence)} gives it.
     */
    public Params output(String chosen) {
        if (output.method() != null || !xhtmlAsXml || !"xhtml".equals(chosen)) return output;
        return output.with("method", "xml");
    }

    /**
     * Whether the principal result can be serialized as it is made ({@link Serializer#open}): it is built as a tree, and
     * its method is xml, xhtml, html or text, or chosen by its content.
     */
    public boolean streams() {
        String m = output.method();
        return buildTree && (m == null || m.equals("xml") || m.equals("xhtml") || m.equals("html") || m.equals("text"));
    }

    /**
     * How a run starts: an initial template, mode or function, with what they need; the values of the global and
     * template parameters, and the global context item.
     *
     * @param template      the initial template, or null
     * @param mode          the initial mode, or null for the default mode; {@link Names#UNNAMED} for the unnamed mode
     * @param function      the initial function, or null; its arguments
     * @param selection     the initial match selection, or null for none
     * @param globalItem    the global context item, or null for none
     * @param serialize     whether the principal result is built to be serialized
     * @param stream        the serializer the principal result goes to as it is made, or null to build it
     */
    public record Start(QName template, QName mode, QName function, List<Sequence> args, Sequence selection, Item globalItem,
                        Map<QName, Sequence> params, Map<QName, Sequence> templateParams, Map<QName, Sequence> tunnelParams,
                        boolean serialize, Serializer stream) { }

    /** What a run gives: its principal result, raw or as a document node, and its messages; empty when it was streamed. */
    public record Result(Sequence principal, List<NodeItem> messages) { }

    /** The name the unnamed mode is given in {@link Start#mode}. */
    public static final QName UNNAMED_MODE = Names.UNNAMED;

    /** The name of {@code xsl:initial-template}. */
    public static final QName INITIAL_TEMPLATE = Names.INITIAL_TEMPLATE;

    /** The global context item of a run given {@code supplied}, as {@code xsl:global-context-item} declares it. */
    private Item globalItem(Item supplied, Ctx c) {
        if (globalItemUse.equals("absent")) return null;
        if (supplied == null) {
            if (globalItemUse.equals("required")) throw XdmError.at("XTDE3086", "the stylesheet requires a global context item", -1);
            return null;
        }
        if (globalItemType == null) return supplied;
        return globalItemType.apply(supplied, c, "XTTE0590", -1).iterate().next();
    }

    /** Runs the stylesheet in {@code run}, its environment's clock and zone those of {@code env}. */
    public Result run(Run run, Env env, Start s, Diagnostics diagnostics) {
        Sequence[] values = new Sequence[globals.length];
        Env e = new Env(values, env.now(), env.implicitZone(), baseUri, env.xml());
        Ctx c = new Ctx(run, e, new Sequence[0]);
        Item item = globalItem(s.globalItem(), c);
        XRun xr = new XRun(this, item, diagnostics);
        c.xsl = xr.bare;
        for (int i = 0; i < globals.length; i++) {
            Global g = globals[i];
            Sequence given = g.param ? s.params().get(g.name) : null;
            if (g.constant != null) values[i] = g.constant;
            else if (given != null) values[i] = g.as == null || g.as.none() ? given : c.hold(g.as.apply(given, c, "XTTE0590", g.at));
            else if (g.param && g.required) {
                throw XdmError.at("XTDE0050", "no value is given for the required parameter $" + g.name.lexical(), g.at);
            } else values[i] = new XRun.Global(g, xr);
        }
        if (item != null) {
            c.item = item;
            c.pos = 1;
            c.size = 1;
            c.current = item;
        }
        if (s.function() == null) c.xsl = xr.top;
        Emit out = !buildTree ? new Emit.Collect(c)
                : (s.stream() != null ? new Emit.Content(c, s.stream()) : new Emit.Content(c, true))
                        .serialized(s.serialize()).separator(output.itemSeparator());
        XCtx.Args args = args(s.templateParams());
        XCtx.Tunnel tunnel = null;
        for (Map.Entry<QName, Sequence> t : s.tunnelParams().entrySet()) tunnel = new XCtx.Tunnel(t.getKey(), t.getValue(), tunnel);
        if (s.function() != null) {
            UserFunction f = functions.get(key(s.function(), s.args().size()));
            if (f == null) {
                throw XdmError.at("XTDE0041", "the stylesheet has no function " + s.function().eqName() + "#" + s.args().size(), -1);
            }
            out.items(f.call(c, s.args().toArray(new Sequence[0]), -1).iterate(), -1);
        } else if (s.template() != null) {
            Template t = named.get(s.template());
            if (t == null) throw XdmError.at("XTDE0040", "the stylesheet has no template " + s.template().eqName(), -1);
            t.invoke(c, item, 1, 1, null, defaultMode, args, tunnel, out, -1);
        } else {
            Mode m = s.mode() == null ? defaultMode : modes.get(s.mode());
            if (m == null) throw XdmError.at("XTDE0045", "the stylesheet has no mode " + s.mode().eqName(), -1);
            if (s.selection() == null) throw XdmError.at("XTDE0044", "an initial mode needs an initial match selection", -1);
            Sequence selection = s.selection();
            Apply.apply(c, selection.iterate(), m, args, tunnel, out, -1);
        }
        Sequence principal;
        if (out instanceof Emit.Content t) {
            Tree tree = t.finish(null);
            principal = tree == null ? Items.EMPTY : NodeItem.of(tree, 0);
        } else {
            principal = ((Emit.Collect) out).result();
        }
        return new Result(principal, xr.messages);
    }

    private static XCtx.Args args(Map<QName, Sequence> params) {
        if (params.isEmpty()) return XCtx.Args.NONE;
        return new XCtx.Args(params.keySet().toArray(new QName[0]), params.values().toArray(new Sequence[0]));
    }

    /**
     * The tree a run reads of a source document: {@code t} with the whitespace-only text nodes that {@code xsl:strip-space}
     * strips left out, or {@code t} itself when the stylesheet strips nothing.
     */
    public Tree source(Tree t, Run run, dev.rail8.xslt.xml.XmlRuntime xml) {
        if (!strips()) return t;
        Ctx c = new Ctx(run, dev.rail8.xslt.run.Compiled.buildEnv(new Sequence[0], null, xml), new Sequence[0]);
        Emit.Content out = new Emit.Content(c, true);
        Map<Integer, Boolean> decided = new HashMap<>();
        for (int k = 1; k < t.nodes; k = t.end[k]) copy(t, k, out, false, false, decided);
        return out.finish(t.baseUri);
    }

    private Boolean strips;

    private boolean strips() {
        Boolean s = strips;
        if (s == null) {
            boolean any = false;
            for (Space sp : space) any |= sp.strip();
            strips = s = any;
        }
        return s;
    }

    /** Whether whitespace text children of an element named {@code uri} and {@code local} are stripped. */
    private boolean stripped(String uri, String local) {
        Space best = null;
        for (Space sp : space) {
            if (sp.uri() != null && !sp.uri().equals(uri)) continue;
            if (sp.local() != null && !sp.local().equals(local)) continue;
            if (best == null || sp.precedence() > best.precedence()
                    || sp.precedence() == best.precedence() && sp.priority() >= best.priority()) best = sp;
        }
        return best != null && best.strip();
    }

    private void copy(Tree t, int n, Emit.Content out, boolean strip, boolean preserved, Map<Integer, Boolean> decided) {
        switch (t.kindOf(n)) {
            case Tree.ELEMENT -> {
                int w = t.name[n];
                out.startElement(new QName(t.uri(w), t.local(w), t.prefixOf(n)), -1);
                if ((t.kind[n] & Tree.NS) != 0) {
                    for (int i = t.firstNamespace(n); i >= 0 && i < t.namespaces && t.nsOwner[i] == n; i++) {
                        int u = t.nsUri[i];
                        if (u != 0) out.namespace(t.prefixString(t.nsPrefix[i]), t.docNames.uri(u), -1);
                    }
                }
                boolean keep = preserved;
                for (int a = t.data[n]; a >= 0 && a < t.attributes && t.attrOwner[a] == n; a++) {
                    int aw = t.attrName[a];
                    String v = t.value(Tree.ATTRIBUTE | a);
                    if (Names.XML_NS.equals(t.uri(aw)) && t.local(aw).equals("space")) {
                        if (v.trim().equals("preserve")) keep = true;
                        else if (v.trim().equals("default")) keep = false;
                    }
                    out.attribute(new QName(t.uri(aw), t.local(aw), t.prefixOf(Tree.ATTRIBUTE | a)), v, -1);
                }
                boolean s = !keep && decided.computeIfAbsent(w & 0xFFFFFF, k -> stripped(t.uri(w), t.local(w)));
                for (int k = n + 1; k < t.end[n]; k = t.end[k]) copy(t, k, out, s, keep, decided);
                out.endElement(null);
            }
            case Tree.TEXT -> {
                String v = t.value(n);
                if (strip && Emit.whitespace(v)) return;
                out.text(v);
            }
            default -> out.item(NodeItem.of(t, n), -1);
        }
    }

    /** The key of a function by name and arity. */
    static String key(QName name, int arity) { return name.eqName() + "#" + arity; }
}
