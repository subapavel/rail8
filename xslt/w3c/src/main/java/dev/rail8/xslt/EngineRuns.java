package dev.rail8.xslt;

import dev.rail8.xslt.w3c.Candidate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The W3C runner's way to the engine's package-private hook: an expression compiled with its external variables
 * declared, and a run's raw value, which the suites' assertions query.
 */
public final class EngineRuns {

    private EngineRuns() { }

    /** The program of {@code text}, whose free variables may be {@code externals}, each an EQName or a local name. */
    public static Program compile(Engine engine, String text, Map<String, String> namespaces, List<String> externals) {
        return Raw.compile(engine, text, namespaces, externals);
    }

    /**
     * Runs {@code program} on {@code input} with {@code bindings}, each of {@code documents} bound to the external variable
     * its key names, and gives its value as a result the assertions query. An assertion reads the prefixes in scope on
     * it, but not the catalog's default namespace: its names are in no namespace. Errors as {@link Program#run}.
     */
    public static Candidate.Result run(Program program, Input input, Bindings bindings, Map<String, Input> documents) {
        Raw.Value value = Raw.run(program, input, bindings, documents);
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
        };
    }
}
