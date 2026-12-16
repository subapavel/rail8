package dev.rail8.xslt;

import dev.rail8.xslt.run.Run;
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
     * The value of {@code program} run on {@code input} with {@code bindings}, and each input of {@code documents} bound,
     * as its document node, to the external variable its key names. Errors as {@link Program#run}.
     */
    static Value run(Program program, Input input, Bindings bindings, Map<String, Input> documents) {
        Map<QName, Function<Run, Sequence>> values = new LinkedHashMap<>();
        Engine engine = program.engine();
        documents.forEach((name, doc) -> values.put(name(name), run -> NodeItem.of(doc.tree(engine.xml(), run), 0)));
        return new Value(engine, program.value(input, bindings, values));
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

        Value(Engine engine, Sequence value) {
            this.engine = engine;
            this.value = value;
        }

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
                return truth(p, values);
            } catch (RuntimeException e) {
                return false;
            }
        }

        /** The effective boolean value of {@code p} run with {@code values}: its errors as they are. */
        private static boolean truth(Program p, Map<QName, Function<Run, Sequence>> values) {
            return Values.ebv(p.value(Input.absent(), Bindings.none(), values).iterate(), -1);
        }

        /** The value serialized as a run's result is, as text. Errors as {@link Program#run}. */
        String serialized() {
            Program p = compile(engine, "()", Map.of(), List.of());
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            try {
                Serializer.write(value.iterate(), Program.OUTPUT, out, Long.MAX_VALUE, p.start());
            } catch (RuntimeException e) {
                throw p.error(e);
            }
            return out.toString(StandardCharsets.UTF_8);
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
            try {
                Program p = compile(engine, "deep-equal(" + nodes + ", $expected/z/node()) or deep-equal((" + nodes + ")" + strip
                        + ", $expected/z/node()" + strip + ")", Map.of(), List.of("result", "expected"));
                Map<QName, Function<Run, Sequence>> values = new LinkedHashMap<>();
                values.put(QName.of("", "result"), run -> value);
                values.put(QName.of("", "expected"), run -> NodeItem.of(parsed.tree(engine.xml(), run), 0));
                return truth(p, values);
            } catch (RuntimeException e) {
                return false;
            }
        }
    }
}
