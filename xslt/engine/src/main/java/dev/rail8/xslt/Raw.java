package dev.rail8.xslt;

import dev.rail8.xslt.run.Collation;
import dev.rail8.xslt.run.DecimalFormats;
import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.ser.Params;
import dev.rail8.xslt.xdm.Charges;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xsl.Sheet;
import dev.rail8.xslt.run.Values;
import dev.rail8.xslt.ser.Serializer;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.StringValue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * What the W3C runner reads of the engine beyond its public contract: an expression's external variables declared, a
 * document bound to one, and the raw value of a run, which the suites' assertions query with XPath. The runner reaches it
 * from the same package; the platform never does.
 */
final class Raw {

    private Raw() { }

    /** The program of {@code text}, whose free variables may be {@code externals}, each an EQName or a local name. */
    static Program compile(Engine engine, String text, Map<String, String> namespaces, List<String> externals) {
        List<QName> names = new ArrayList<>();
        for (String e : externals) names.add(name(e));
        return engine.compile((XPathSource) Source.xpath(text, namespaces, Files.none(), Options.defaults()), names);
    }

    /**
     * {@link #compile(Engine, String, Map, List)} in a static context whose default collation is {@code collation}, a URI,
     * and whose decimal formats are {@code formats}: each by its name, an EQName ({@code ""} for the unnamed one), to its
     * properties as xsl:decimal-format spells them; XPath 1.0 compatibility mode on when {@code compatible}. Throws
     * IllegalArgumentException when the engine has no such collation, a property is not one, or two picture characters
     * of a format are one character.
     */
    static Program compile(Engine engine, String text, Map<String, String> namespaces, List<String> externals, String collation,
                           Map<String, Map<String, String>> formats, boolean compatible) {
        Collation k = Collation.named(collation);
        if (k == null) throw new IllegalArgumentException("no collation " + collation);
        DecimalFormats.Format unnamed = DecimalFormats.Format.STANDARD;
        Map<QName, DecimalFormats.Format> named = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> f : formats.entrySet()) {
            DecimalFormats.Format format = DecimalFormats.Format.STANDARD.with(f.getValue());
            String clash = format.clash();
            if (clash != null) throw new IllegalArgumentException("in a decimal format, " + clash);
            if (f.getKey().isEmpty()) unnamed = format;
            else named.put(name(f.getKey()), format);
        }
        List<QName> names = new ArrayList<>();
        for (String e : externals) names.add(name(e));
        return engine.compile((XPathSource) Source.xpath(text, namespaces, Files.none(), Options.defaults()), names, k,
                new DecimalFormats(unnamed, named), compatible);
    }

    /**
     * The value of {@code program} run on {@code input} with {@code bindings}, and each input of {@code documents} bound,
     * as its document node, to the external variable its key names. Errors as {@link Program#run}.
     */
    static Value run(Program program, Input input, Bindings bindings, Map<String, Input> documents) {
        Map<QName, Function<Run, Sequence>> values = new LinkedHashMap<>();
        Engine engine = program.engine();
        documents.forEach((name, doc) -> values.put(name(name), run -> NodeItem.of(doc.tree(engine.xml(), run), 0)));
        return new Value(engine, program.value(input, bindings, values), null, Program.OUTPUT, List.of());
    }

    /**
     * The result of the stylesheet {@code program} run on {@code input} with {@code bindings}: its principal result, which
     * the assertions read as {@code $result} and, when it is a document node, as their context item; and its messages.
     * When {@code select} is not null, the initial match selection is its value with the input's document node the
     * context item. Errors as {@link Program#run}.
     */
    static Value transform(Program program, Input input, Bindings bindings, String select, boolean serialize) {
        Run run = program.start();
        Sheet.Result r;
        try {
            r = Charges.within(run, () -> program.execute(run, input, bindings, select, serialize));
        } catch (Exception e) {
            throw program.error(e);
        } catch (StackOverflowError e) {
            throw Program.stack();
        }
        Engine engine = program.engine();
        List<Value> messages = new ArrayList<>();
        for (NodeItem m : r.messages()) messages.add(new Value(engine, m, m, Program.OUTPUT, List.of()));
        Item context = r.principal().count() == 1 && r.principal().itemAt(0) instanceof NodeItem n
                && n.kind() == NodeItem.DOCUMENT ? n : null;
        return new Value(engine, r.principal(), context, program.sheet().output(r.principal()), messages);
    }

    /** {@code Q{uri}local}, or a local name in no namespace. */
    private static QName name(String s) {
        if (s.startsWith("Q{")) {
            int close = s.indexOf('}');
            return QName.of(s.substring(2, close), s.substring(close + 1));
        }
        return QName.of("", s);
    }

    /** The value of a run. */
    static final class Value {
        private final Engine engine;
        private final Sequence value;
        private final Item context;
        private final Params output;
        private final List<Value> messages;

        Value(Engine engine, Sequence value, Item context, Params output, List<Value> messages) {
            this.engine = engine;
            this.value = value;
            this.context = context;
            this.output = output;
            this.messages = messages;
        }

        /** The messages of a stylesheet's run, each a document node. */
        List<Value> messages() { return messages; }

        /**
         * The effective boolean value of {@code xpath} with {@code $result} bound to the value and each of {@code strings}
         * to a string; false when it does not compile or raises an error of any kind.
         */
        boolean holds(String xpath, Map<String, String> namespaces, Map<String, String> strings) {
            try {
                List<String> names = new ArrayList<>(strings.keySet());
                names.add("result");
                Program p = compile(engine, xpath, namespaces, names);
                Map<QName, Function<Run, Sequence>> values = new LinkedHashMap<>();
                values.put(QName.of("", "result"), run -> value);
                strings.forEach((k, v) -> values.put(QName.of("", k), run -> StringValue.of(v)));
                return truth(p, context, values);
            } catch (RuntimeException e) {
                return false;
            }
        }

        /** The effective boolean value of {@code p} run on {@code item} with {@code values}: its errors as they are. */
        private static boolean truth(Program p, Item item, Map<QName, Function<Run, Sequence>> values) {
            return Values.ebv(p.value(item, values).iterate(), -1);
        }

        /** The value serialized as a run's result is, as text decoded from the output's encoding. Errors as {@link Program#run}. */
        String serialized() {
            Program p = compile(engine, "()", Map.of(), List.of());
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            try {
                Serializer.write(value.iterate(), output, out, Long.MAX_VALUE, p.start());
            } catch (RuntimeException e) {
                throw p.error(e);
            }
            return out.toString(Serializer.charset(output));
        }

        /**
         * Whether the value, its document nodes standing for their children, is deep-equal to the nodes of the XML
         * fragment {@code xml}, compared as they are and again with whitespace-only text left out.
         */
        boolean isXml(String xml) {
            String expected = xml.strip().replaceFirst("^<\\?xml[^>]*\\?>", "");
            byte[] doc = ("<z>" + expected + "</z>").getBytes(StandardCharsets.UTF_8);
            Input parsed = Input.of(() -> new java.io.ByteArrayInputStream(doc), doc.length, doc.length);
            String nodes = "$result ! (if (. instance of document-node()) then node() else .)";
            String strip = "[not(self::text()[normalize-space() = ''])]";
            // The last test drops whitespace-only text at every depth and compares the two trees node by node in
            // document order: depth, kind, name, attributes and text.
            String deep = "let $a := (" + nodes + ")/descendant-or-self::node()" + strip
                    + ", $b := $expected/z/node()/descendant-or-self::node()" + strip
                    + " return count($a) eq count($b) and (every $i in 1 to count($a) satisfies"
                    + " let $x := $a[$i], $y := $b[$i] return count($x/ancestor::*) eq count($y/ancestor::*) - 1 and ("
                    + "($x instance of element() and $y instance of element() and node-name($x) eq node-name($y)"
                    + " and count($x/@*) eq count($y/@*) and (every $p in $x/@* satisfies some $q in $y/@* satisfies"
                    + " node-name($p) eq node-name($q) and string($p) eq string($q)))"
                    + " or ($x instance of text() and $y instance of text() and string($x) eq string($y))"
                    + " or ($x instance of comment() and $y instance of comment() and string($x) eq string($y))"
                    + " or ($x instance of processing-instruction() and $y instance of processing-instruction()"
                    + " and name($x) eq name($y) and string($x) eq string($y))))";
            try {
                Program p = compile(engine, "deep-equal(" + nodes + ", $expected/z/node()) or deep-equal((" + nodes + ")" + strip
                        + ", $expected/z/node()" + strip + ") or (" + deep + ")", Map.of(), List.of("result", "expected"));
                Map<QName, Function<Run, Sequence>> values = new LinkedHashMap<>();
                values.put(QName.of("", "result"), run -> value);
                values.put(QName.of("", "expected"), run -> NodeItem.of(parsed.tree(engine.xml(), run), 0));
                return truth(p, null, values);
            } catch (RuntimeException e) {
                return false;
            }
        }
    }
}
