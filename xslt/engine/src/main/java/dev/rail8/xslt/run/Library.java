package dev.rail8.xslt.run;

import dev.rail8.xslt.ir.Callable;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.Namespaces;
import dev.rail8.xslt.xdm.Occurrence;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.SequenceType;
import dev.rail8.xslt.xdm.StringValue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The built-in functions of XPath 3.1 (F&O 3.1): every function's name and signature, so that a call is bound at build
 * and an unknown one is XPST0017, and the implementations the engine has. {@code fn:concat} takes any number of
 * arguments from two.
 */
public final class Library {

    /** The library, built once. */
    public static final Library INSTANCE = new Library();

    private final Map<String, Builtin> table = new HashMap<>();
    private final Set<QName> names = new HashSet<>();

    private Library() {
        Functions.register(this);
    }

    private static String key(QName name, int arity) { return name.uri() + "\u0000" + name.local() + "\u0000" + arity; }

    /** The function {@code name} of {@code arity}, or null when there is none. */
    public Callable lookup(QName name, int arity) {
        Builtin b = table.get(key(name, arity));
        if (b != null) return b;
        if (arity >= 2 && name.uri().equals(Namespaces.FN) && name.local().equals("concat")) {
            List<SequenceType> params = new ArrayList<>();
            for (int i = 0; i < arity; i++) params.add(type("xs:anyAtomicType?"));
            return new Builtin(name, params, type("xs:string"), Builtin.PURE, Functions::concat, null, null);
        }
        return null;
    }

    /**
     * {@code fn:static-base-uri#0} or {@code fn:resolve-uri#1} for a call whose static base URI is {@code base}, such as
     * one in a stylesheet element under {@code xml:base}; null for any other function.
     */
    public Callable withBase(QName name, int arity, String base) {
        if (!name.uri().equals(Namespaces.FN)) return null;
        Builtin b = table.get(key(name, arity));
        return switch (name.local() + "#" + arity) {
            case "static-base-uri#0" -> b.with((c, a, at) -> StringValue.uri(base));
            case "resolve-uri#1" -> b.with((c, a, at) -> Strings.resolve(a[0], base, at));
            default -> null;
        };
    }

    /**
     * The built-in function {@code b} as a call sees it where the default collation is {@code k}: a function whose
     * arity leaves the collation out, or {@code fn:default-collation}, done with {@code k}; {@code b} itself for any
     * other function.
     */
    Builtin withCollation(Builtin b, Collation k) {
        QName name = b.name();
        if (!name.uri().equals(Namespaces.FN) && !name.uri().equals(Namespaces.ARRAY)) return b;
        String key = (name.uri().equals(Namespaces.ARRAY) ? "array:" : "") + name.local() + "#" + b.arity();
        return switch (key) {
            case "default-collation#0" -> b.with((c, a, at) -> StringValue.of(k.uri()));
            case "compare#2" -> b.with((c, a, at) -> Strings.compare(a[0], a[1], k, c));
            case "contains#2" -> b.with((c, a, at) -> Strings.contains(a, k, c, 0));
            case "starts-with#2" -> b.with((c, a, at) -> Strings.contains(a, k, c, 1));
            case "ends-with#2" -> b.with((c, a, at) -> Strings.contains(a, k, c, 2));
            case "substring-before#2" -> b.with((c, a, at) -> Strings.around(a, k, c, true));
            case "substring-after#2" -> b.with((c, a, at) -> Strings.around(a, k, c, false));
            case "contains-token#2" -> b.with((c, a, at) -> Strings.containsToken(a[0], Functions.str(a[1]), k, c));
            case "collation-key#1" -> b.with((c, a, at) -> Strings.collationKey(Functions.str(a[0]), k, c));
            case "distinct-values#1" -> b.with((c, a, at) -> Seqs.distinct(a[0], k, c));
            case "index-of#2" -> b.with((c, a, at) -> Seqs.indexOf(a[0], (AtomicValue) a[1].first(), k, c));
            case "deep-equal#2" -> b.with((c, a, at) -> BooleanValue.of(Values.deepEqual(a[0], a[1], k, c, at)));
            case "max#1" -> b.with((c, a, at) -> Seqs.extreme(a[0], 1, k, c, at));
            case "min#1" -> b.with((c, a, at) -> Seqs.extreme(a[0], -1, k, c, at));
            case "sort#1" -> b.with((c, a, at) -> Higher.sort(a[0], null, k, c, at));
            case "sort#2" -> b.with((c, a, at) -> Higher.sort(a[0], null, Higher.sortCollation(a[1], k, c, at), c, at));
            case "sort#3" -> b.with((c, a, at) -> Higher.sort(a[0], Functions.function(a[2]), Higher.sortCollation(a[1], k, c, at), c, at));
            case "array:sort#1" -> b.with((c, a, at) -> Higher.sortArray(Functions.array(a[0]), null, k, c, at));
            case "array:sort#2" -> b.with((c, a, at) -> Higher.sortArray(Functions.array(a[0]), null, Higher.sortCollation(a[1], k, c, at), c, at));
            case "array:sort#3" -> b.with((c, a, at) -> Higher.sortArray(Functions.array(a[0]), Functions.function(a[2]),
                    Higher.sortCollation(a[1], k, c, at), c, at));
            default -> b;
        };
    }

    /** Whether some arity of {@code name} is a built-in function. */
    public boolean known(QName name) {
        return names.contains(name) || name.uri().equals(Namespaces.FN) && name.local().equals("concat");
    }

    /**
     * Adds a function: {@code signature} is {@code "prefix:local(type, ...) as type"} with the prefixes {@code fn},
     * {@code math}, {@code map} and {@code array}; {@code impl} null when the engine does not implement it yet.
     */
    void add(String signature, int flags, Builtin.Impl impl) { add(signature, flags, impl, null, null); }

    /** Adds a function of one parameter, which a static call runs with no array for its argument. */
    void unary(String signature, int flags, Builtin.Unary impl) { add(signature, flags, (c, a, at) -> impl.call(c, a[0], at), impl, null); }

    /** Adds a function of two parameters, which a static call runs with no array for its arguments. */
    void binary(String signature, int flags, Builtin.Binary impl) {
        add(signature, flags, (c, a, at) -> impl.call(c, a[0], a[1], at), null, impl);
    }

    private void add(String signature, int flags, Builtin.Impl impl, Builtin.Unary unary, Builtin.Binary binary) {
        int open = signature.indexOf('(');
        String lexical = signature.substring(0, open);
        int colon = lexical.indexOf(':');
        String prefix = colon < 0 ? "fn" : lexical.substring(0, colon);
        String uri = switch (prefix) {
            case "fn" -> Namespaces.FN;
            case "math" -> Namespaces.MATH;
            case "map" -> Namespaces.MAP;
            case "array" -> Namespaces.ARRAY;
            default -> throw new IllegalArgumentException(prefix);
        };
        QName name = new QName(uri, lexical.substring(colon + 1), prefix);
        int close = matching(signature, open);
        List<SequenceType> params = new ArrayList<>();
        String inside = signature.substring(open + 1, close).trim();
        if (!inside.isEmpty()) for (String p : split(inside)) params.add(type(p.trim()));
        String rest = signature.substring(close + 1).trim();
        SequenceType result = rest.isEmpty() ? SequenceType.ANY : type(rest.substring(rest.indexOf("as") + 2).trim());
        Builtin b = new Builtin(name, params, result, flags, impl, unary, binary);
        if (table.put(key(name, params.size()), b) != null) throw new IllegalStateException("twice: " + signature);
        names.add(name);
    }

    private static int matching(String s, int open) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            if (s.charAt(i) == '(') depth++;
            else if (s.charAt(i) == ')' && --depth == 0) return i;
        }
        throw new IllegalArgumentException(s);
    }

    /** {@code s} split at the commas outside parentheses. */
    private static List<String> split(String s) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        int from = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '(') depth++;
            else if (ch == ')') depth--;
            else if (ch == ',' && depth == 0) {
                out.add(s.substring(from, i));
                from = i + 1;
            }
        }
        out.add(s.substring(from));
        return out;
    }

    /** The sequence type a signature writes, in the small syntax the table uses. */
    public static SequenceType type(String s) {
        s = s.trim();
        if (s.startsWith("function(") && !s.startsWith("function(*)")) return new SequenceType(itemType(s), Occurrence.ONE);
        if (s.equals("empty-sequence()")) return SequenceType.EMPTY;
        if (s.equals("none")) return SequenceType.ANY;
        Occurrence occ = Occurrence.ONE;
        char last = s.charAt(s.length() - 1);
        if ((last == '?' || last == '*' || last == '+') && !s.endsWith("(*)")) {
            occ = last == '?' ? Occurrence.ZERO_OR_ONE : last == '*' ? Occurrence.ZERO_OR_MORE : Occurrence.ONE_OR_MORE;
            s = s.substring(0, s.length() - 1).trim();
        } else if (s.endsWith(")*") && !s.endsWith("(*)")) {
            occ = Occurrence.ZERO_OR_MORE;
            s = s.substring(0, s.length() - 1);
        }
        return new SequenceType(itemType(s), occ);
    }

    private static ItemType itemType(String s) {
        if (s.startsWith("xs:")) return new ItemType.Atomic(BuiltInType.named(s.substring(3)));
        if (s.startsWith("function(") && !s.equals("function(*)")) {
            int close = matching(s, s.indexOf('('));
            List<SequenceType> params = new ArrayList<>();
            String inside = s.substring(s.indexOf('(') + 1, close).trim();
            if (!inside.isEmpty()) for (String p : split(inside)) params.add(type(p));
            String rest = s.substring(close + 1).trim();
            return new ItemType.FunctionTest(params, type(rest.substring(2).trim()));
        }
        return switch (s) {
            case "item()" -> ItemType.AnyItem.INSTANCE;
            case "node()" -> ItemType.AnyNode.INSTANCE;
            case "element()" -> new ItemType.ElementTest(null, null, false);
            case "document-node()" -> new ItemType.DocumentTest(null);
            case "function(*)" -> ItemType.AnyFunctionTest.INSTANCE;
            case "map(*)" -> ItemType.AnyMapTest.INSTANCE;
            case "array(*)" -> ItemType.AnyArrayTest.INSTANCE;
            default -> s.startsWith("map(") ? ItemType.AnyMapTest.INSTANCE
                    : s.startsWith("array(") ? ItemType.AnyArrayTest.INSTANCE : fail(s);
        };
    }

    private static ItemType fail(String s) {
        throw new IllegalArgumentException(s);
    }
}
