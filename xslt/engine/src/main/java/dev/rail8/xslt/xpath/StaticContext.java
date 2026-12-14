package dev.rail8.xslt.xpath;

import dev.rail8.xslt.xdm.Namespaces;

import java.util.HashMap;
import java.util.Map;

/**
 * What the parser reads of an expression's static context: the statically known namespaces, the default namespace for
 * element and type names, the default namespace for function names, and whether XPath 1.0 compatibility mode is on, which
 * the compiler applies to the expression's evaluation. The prefix {@code xml} is always bound.
 */
public record StaticContext(Map<String, String> namespaces, String defaultElementNamespace, String defaultFunctionNamespace,
                            boolean backwardsCompatible) {

    /** The prefixes every expression knows unless they are declared otherwise. */
    public static final Map<String, String> PREDECLARED = Map.of(
            "xml", Namespaces.XML, "xs", Namespaces.XS, "xsi", Namespaces.XSI, "fn", Namespaces.FN,
            "map", Namespaces.MAP, "array", Namespaces.ARRAY, "math", Namespaces.MATH, "err", Namespaces.ERR);

    public StaticContext {
        namespaces = Map.copyOf(namespaces);
    }

    /**
     * The context of a stand-alone XPath expression: the predeclared prefixes, then {@code declared} over them; the
     * prefix {@code ""}, when declared, is the default namespace for element and type names. Function names default to
     * the functions' namespace; compatibility mode is off.
     */
    public static StaticContext xpath(Map<String, String> declared) {
        Map<String, String> all = new HashMap<>(PREDECLARED);
        all.putAll(declared);
        String elements = all.getOrDefault("", "");
        all.remove("");
        return new StaticContext(all, elements, Namespaces.FN, false);
    }

    /** This context with XPath 1.0 compatibility mode on or off. */
    public StaticContext backwardsCompatible(boolean on) {
        return new StaticContext(namespaces, defaultElementNamespace, defaultFunctionNamespace, on);
    }

    /** The URI bound to {@code prefix}, or null when it is bound to none. */
    public String namespace(String prefix) {
        return "xml".equals(prefix) ? Namespaces.XML : namespaces.get(prefix);
    }
}
