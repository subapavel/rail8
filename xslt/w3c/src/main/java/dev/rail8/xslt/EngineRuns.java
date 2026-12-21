package dev.rail8.xslt;

import dev.rail8.xslt.w3c.Candidate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The W3C runner's way to the engine's package-private hook: an expression compiled with its external variables
 * declared, a run's raw value and a stylesheet's raw result, which the suites' assertions query.
 */
public final class EngineRuns {

    private EngineRuns() { }

    /** The program of {@code text}, whose free variables may be {@code externals}, each an EQName or a local name. */
    public static Program compile(Engine engine, String text, Map<String, String> namespaces, List<String> externals) {
        return Raw.compile(engine, text, namespaces, externals);
    }

    /**
     * {@link #compile(Engine, String, Map, List)} with {@code collation}, a URI, the default collation and {@code formats}
     * the decimal formats: each by its EQName ({@code ""} for the unnamed one) to its properties as xsl:decimal-format
     * spells them; XPath 1.0 compatibility mode on when {@code compatible}. Throws IllegalArgumentException when the
     * engine has no such collation or a property is not one.
     */
    public static Program compile(Engine engine, String text, Map<String, String> namespaces, List<String> externals,
                                  String collation, Map<String, Map<String, String>> formats, boolean compatible) {
        return Raw.compile(engine, text, namespaces, externals, collation, formats, compatible);
    }

    /**
     * Runs {@code program} on {@code input} with {@code bindings}, each of {@code documents} bound to the external variable
     * its key names, and gives its value as a result the assertions query. An assertion reads the prefixes in scope on
     * it, but not the catalog's default namespace: its names are in no namespace. Errors as {@link Program#run}.
     */
    public static Candidate.Result run(Program program, Input input, Bindings bindings, Map<String, Input> documents) {
        return result(Raw.run(program, input, bindings, documents));
    }

    /**
     * Runs the stylesheet {@code program} on {@code input} with {@code bindings}, the initial match selection the value of
     * {@code select} on the input's document node when it is not null, and gives its principal result as a result the
     * assertions query, with the result document their context item, and its messages. When {@code serialize} is true
     * the result is built to be serialized, its errors those of serialization. Errors as {@link Program#run}.
     */
    public static Candidate.Result transform(Program program, Input input, Bindings bindings, String select, boolean serialize) {
        return result(Raw.transform(program, input, bindings, select, serialize));
    }

    private static Candidate.Result result(Raw.Value value) {
        return new Candidate.Result() {
            @Override
            public boolean holds(String xpath, Map<String, String> namespaces, Map<String, String> strings) {
                Map<String, String> prefixed = new HashMap<>(namespaces);
                prefixed.remove("");
                return value.holds(xpath, prefixed, strings);
            }

            @Override
            public Candidate.Serialized serialized() {
                try {
                    return new Candidate.Serialized(value.serialized(), null);
                } catch (XmlError e) {
                    return new Candidate.Serialized(null, e.code().getLocalPart());
                }
            }

            @Override public boolean isXml(String xml) { return value.isXml(xml); }

            @Override
            public List<Candidate.Result> messages() {
                List<Candidate.Result> out = new ArrayList<>();
                for (Raw.Value m : value.messages()) out.add(result(m));
                return out;
            }
        };
    }
}
