package dev.rail8.xslt.oracle;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * The canonical form both sides write a value in, so that the same value gives the same text whatever processor made it:
 * <ul>
 *   <li>a sequence is its items in order, comma-separated, in parentheses;</li>
 *   <li>an atomic value is its type's name and its string value in quotes, as {@code xs:integer "1"}, so that values of
 *       the same string and another type differ;</li>
 *   <li>a node is its kind, its name, and where it is: the document it belongs to ({@code .} the context document, any
 *       other {@code other}), then the position of each ancestor-or-self among its parent's children, with
 *       {@code @name} for an attribute and {@code namespace::prefix} for a namespace node, so that two equal nodes at two
 *       places differ;</li>
 *   <li>a map is its entries sorted by their text, since a map has no order; an array, its members in order;</li>
 *   <li>a function item, its arity.</li>
 * </ul>
 */
public final class Canon {

    private Canon() { }

    public static final String ERR = "http://www.w3.org/2005/xqt-errors";
    public static final String XS = "http://www.w3.org/2001/XMLSchema";

    /** The code of a document that does not parse, on either side: the engine's own. */
    public static final String INPUT = code("urn:rail8:xslt", "INPUT");

    /** The number of string values asked of a run: one past it shows that there were more. */
    public static final int STRINGS = 3;

    /** The current dateTime of every run, in UTC: fixed, so that both sides read the same instant. */
    public static final Instant NOW = Instant.parse("2026-03-14T15:09:26.535Z");

    /** The prefixes the engine predeclares, besides {@code xml}, declared on Saxon too. */
    public static final Map<String, String> PREDECLARED = Map.of(
            "xs", XS,
            "xsi", "http://www.w3.org/2001/XMLSchema-instance",
            "fn", "http://www.w3.org/2005/xpath-functions",
            "map", "http://www.w3.org/2005/xpath-functions/map",
            "array", "http://www.w3.org/2005/xpath-functions/array",
            "math", "http://www.w3.org/2005/xpath-functions/math",
            "err", ERR);

    /** An error code as an EQName. */
    public static String code(String uri, String local) { return "Q{" + uri + "}" + local; }

    /** A part of an outcome that raised the error {@code code}. */
    public static String raised(String code) { return "error " + code; }

    /** An expression's outcome from its three parts. */
    public static String parts(String value, String truth, String strings) {
        return "value " + value + "\ntruth " + truth + "\nstrings " + strings;
    }

    /**
     * An expression's outcome from its three parts: the error when all three raised the same one, so that an error raised
     * while compiling and the same one raised while running agree.
     */
    public static Outcome outcome(String value, String truth, String strings) {
        if (value.startsWith("error ") && value.equals(truth) && value.equals(strings)) {
            return new Outcome.Raised(value.substring("error ".length()));
        }
        return new Outcome.Value(parts(value, truth, strings));
    }

    /** The first string values of a run. */
    public static String strings(List<String> values) {
        List<String> quoted = new ArrayList<>();
        for (String v : values) quoted.add(quote(v));
        return "[" + String.join(", ", quoted) + "]";
    }

    public static void atomic(StringBuilder b, String typeUri, String typeLocal, String value) {
        b.append(XS.equals(typeUri) ? "xs:" + typeLocal : code(typeUri, typeLocal)).append(' ').append(quote(value));
    }

    /** A node's name: its local part, as {@code Q{uri}local} when it is in a namespace. */
    public static String name(String uri, String local) { return uri.isEmpty() ? local : code(uri, local); }

    /**
     * A node of kind {@code kind} named {@code name}, in the context document or another, at {@code steps} from its root:
     * a document node, or another node when it has no document above it.
     */
    public static void node(StringBuilder b, String kind, String name, boolean context, boolean rootIsDocument, List<String> steps) {
        b.append(kind);
        if (!name.isEmpty()) b.append(' ').append(name);
        b.append(" at ").append(context ? "." : "other").append(rootIsDocument ? "" : "(no document)")
                .append('/').append(String.join("/", steps));
    }

    public static void map(StringBuilder b, List<String> entries) {
        List<String> sorted = new ArrayList<>(entries);
        Collections.sort(sorted);
        b.append("map{").append(String.join(", ", sorted)).append('}');
    }

    public static void function(StringBuilder b, int arity) { b.append("function#").append(arity); }

    /** {@code s} in double quotes, a quote, a backslash and each control character escaped. */
    public static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20 || c == 0x7F) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }
}
