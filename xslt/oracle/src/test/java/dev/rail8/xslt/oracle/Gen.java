package dev.rail8.xslt.oracle;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.function.Predicate;

/**
 * The XPath fuzzer's generator: from a seed, one XPath 3.1 expression over {@link #DOCUMENT}, built by a grammar typed so
 * that most of what it makes is well-typed, with some errors on purpose (division by zero, a cast of a string that is
 * not a number, a sequence where one item is wanted). The same seed always gives the same expression, so a seed names a
 * case. It stays away from what the specifications leave to the implementation, so that a difference is a finding: no
 * clock but the fixed one, no order of {@code distinct-values} or of a map's keys, no random numbers, no
 * {@code generate-id}, no documents or environment.
 *
 * <p>An expression is a tree whose leaves are text and whose inner nodes are forms with holes ({@code §}) for their
 * children. {@link #shrink} makes a failing expression smaller while it keeps failing: a node replaced by a child of its
 * type, or by the simplest leaf of its type.
 */
final class Gen {

    /** The name of the generator in every case id it makes; a changed grammar takes a new one. */
    static final String VERSION = "fuzz-v1";

    /** The document every fuzzed expression runs on, its context item. */
    static final byte[] DOCUMENT = """
            <?xml version="1.0"?>
            <!-- top -->
            <r xmlns:p="urn:p" a="1" b="x">
              <e n="3" s="a b">10</e>
              <e n="-2.5"><f>t</f><f>u</f><?pi data?></e>
              <p:g p:c="7">text<!--c--><e n="0">1e1</e></p:g>
              <h/>
              <e n="NaN">  spaced  </e>
            </r>
            """.getBytes(StandardCharsets.UTF_8);

    /** The prefixes a fuzzed expression may use besides the predeclared ones. */
    static final Map<String, String> NAMESPACES = Map.of("p", "urn:p");

    /** What an expression gives: the types the grammar builds by. */
    enum T { INT, NUM, STR, BOOL, NODES, ATOMS, ANY }

    /** An expression: a leaf of text, or a form whose holes {@code §} its children fill in order. */
    record Expr(T type, String form, List<Expr> kids) {

        String text() {
            if (kids.isEmpty()) return form;
            StringBuilder b = new StringBuilder();
            int k = 0;
            for (int i = 0; i < form.length(); i++) {
                char c = form.charAt(i);
                if (c == '§') b.append(kids.get(k++).text());
                else b.append(c);
            }
            return b.toString();
        }

        int size() {
            int n = 1;
            for (Expr k : kids) n += k.size();
            return n;
        }
    }

    private static final int DEPTH = 4;

    private final SplittableRandom random;
    private int vars;

    private Gen(long seed) {
        this.random = new SplittableRandom(seed * 0x9E3779B97F4A7C15L + 0x632BE59BD9B4E019L);
    }

    /** The expression of {@code seed}. */
    static Expr expression(long seed) {
        Gen g = new Gen(seed);
        T[] tops = T.values();
        return g.gen(tops[g.random.nextInt(tops.length)], DEPTH, Scope.TOP);
    }

    /** Where an expression stands: the variables in scope with their types, and the kind of its focus. */
    private record Scope(List<String> names, List<T> types, Focus focus) {
        static final Scope TOP = new Scope(List.of(), List.of(), Focus.NODE);

        Scope bind(String name, T type) {
            List<String> n = new ArrayList<>(names);
            List<T> t = new ArrayList<>(types);
            n.add(name);
            t.add(type);
            return new Scope(n, t, focus);
        }

        Scope focus(Focus f) { return new Scope(names, types, f); }
    }

    private enum Focus { NODE, ATOM }

    private Expr gen(T type, int depth, Scope s) {
        if (depth <= 0 || random.nextInt(10) < 2) return leaf(type, s);
        int d = depth - 1;
        return switch (type) {
            case INT -> integer(d, s);
            case NUM -> number(d, s);
            case STR -> string(d, s);
            case BOOL -> bool(d, s);
            case NODES -> nodes(d, s);
            case ATOMS -> atoms(d, s);
            case ANY -> any(d, s);
        };
    }

    private Expr leaf(T type, Scope s) {
        List<String> vs = new ArrayList<>();
        for (int i = 0; i < s.names().size(); i++) if (s.types().get(i) == type) vs.add(s.names().get(i));
        if (!vs.isEmpty() && random.nextInt(3) == 0) return text(type, "$" + pick(vs));
        return switch (type) {
            case INT -> text(type, pick("0", "1", "2", "3", "7", "10", "100", "-1", "2147483647", "9223372036854775807",
                    "12345678901234567890", "last()", "position()"));
            case NUM -> text(type, pick("0.5", "1.0", "-0.0", "3.14", "1e0", "1.5E3", "-2.5e-3", "0e0", "xs:double('NaN')",
                    "xs:double('INF')", "xs:double('-INF')", "xs:float('1.1')", "1.0E-7", "123456789.123456789", "4",
                    "1e16", "xs:float('3.4028235E38')"));
            case STR -> text(type, pick("''", "'a'", "'abc'", "'A b'", "\"it's\"", "'say \"\"'", "'é'", "'𝄞'",
                    "'  x  y '", "'10'", "'-2.5'", "'1e1'", "'NaN'", "'true'", "'p:g'",
                    "string(.)"));
            case BOOL -> text(type, pick("true()", "false()"));
            case NODES -> s.focus() == Focus.NODE
                    ? text(type, pick("/r", "//e", "/r/e", "/r/p:g", "//f", "/r/h", "//@n", "/r/@*", ".", "/", "//text()",
                    "//comment()", "//processing-instruction()", "//node()", "e", "@n", "..", "*", "//z"))
                    : text(type, pick("/r", "//e", "//@n", "//f", "//z"));
            case ATOMS -> text(type, pick("()", "(1, 2, 3)", "('a', 'b', 'a')", "(1, 'a', 2.5)", "(1 to 5)", "(3, 1, 2)",
                    "data(//@n)", "(0.5, 1e0, 1)", "('B', 'a', 'b', 'A')"));
            case ANY -> gen(pick(T.INT, T.STR, T.NODES, T.ATOMS, T.NUM, T.BOOL), 0, s);
        };
    }

    private Expr integer(int d, Scope s) {
        return switch (random.nextInt(19)) {
            case 0 -> form(T.INT, "(§ + §)", g(T.INT, d, s), g(T.INT, d, s));
            case 1 -> form(T.INT, "(§ - §)", g(T.INT, d, s), g(T.INT, d, s));
            case 2 -> form(T.INT, "(§ * §)", g(T.INT, d, s), g(T.INT, d, s));
            case 3 -> form(T.INT, "(§ idiv §)", g(T.NUM, d, s), g(T.NUM, d, s));
            case 4 -> form(T.INT, "(§ mod §)", g(T.INT, d, s), g(T.INT, d, s));
            case 5 -> form(T.INT, "-§", g(T.INT, d, s));
            case 6 -> form(T.INT, "count(§)", g(T.ANY, d, s));
            case 7 -> form(T.INT, "string-length(§)", g(T.STR, d, s));
            case 8 -> form(T.INT, "abs(§)", g(T.INT, d, s));
            case 9 -> form(T.INT, "xs:integer(§)", g(pick(T.NUM, T.STR), d, s));
            case 10 -> form(T.INT, "sum((§, §))", g(T.INT, d, s), g(T.INT, d, s));
            case 11 -> conditional(T.INT, d, s);
            case 12 -> let(T.INT, d, s);
            case 13 -> form(T.INT, "index-of(§, §)[1]", g(T.ATOMS, d, s), g(pick(T.INT, T.STR), d, s));
            case 14 -> form(T.INT, "compare(§, §)", g(T.STR, d, s), g(T.STR, d, s));
            case 15 -> form(T.INT, "string-to-codepoints(§)[1]", g(T.STR, d, s));
            case 16 -> form(T.INT, "count(distinct-values(§))", g(T.ATOMS, d, s));
            case 17 -> form(T.INT, "fold-left(§, 0, function($a, $b) { $a + § })", g(T.ATOMS, d, s), g(T.INT, d, s));
            default -> form(T.INT, "array:size(§)", array(d, s));
        };
    }

    private Expr number(int d, Scope s) {
        return switch (random.nextInt(19)) {
            case 0 -> form(T.NUM, "(§ + §)", g(T.NUM, d, s), g(T.NUM, d, s));
            case 1 -> form(T.NUM, "(§ - §)", g(T.NUM, d, s), g(T.INT, d, s));
            case 2 -> form(T.NUM, "(§ * §)", g(T.NUM, d, s), g(T.NUM, d, s));
            case 3 -> form(T.NUM, "(§ div §)", g(T.NUM, d, s), g(T.NUM, d, s));
            case 4 -> form(T.NUM, "(§ mod §)", g(T.NUM, d, s), g(T.NUM, d, s));
            case 5 -> form(T.NUM, pick("round(§)", "floor(§)", "ceiling(§)", "-§", "abs(§)"), g(T.NUM, d, s));
            // a precision of 10^19 digits keeps Saxon-HE computing for minutes: the precision stays below 20
            case 6 -> form(T.NUM, pick("round(§, (§ mod 20))", "round-half-to-even(§, (§ mod 20))"), g(T.NUM, d, s), g(T.INT, d, s));
            case 7 -> form(T.NUM, pick("avg((§, §))", "max((§, §))", "min((§, §))"), g(T.NUM, d, s), g(T.NUM, d, s));
            case 8 -> form(T.NUM, pick("xs:decimal(§)", "xs:double(§)", "xs:float(§)", "number(§)"), g(pick(T.NUM, T.STR, T.INT), d, s));
            case 9 -> form(T.NUM, "number(§)", g(T.NODES, d, s));
            case 10 -> form(T.NUM, pick("math:sqrt(§)", "math:exp(§)", "math:log(§)", "math:sin(§)"), g(T.NUM, d, s));
            case 11 -> form(T.NUM, "math:pow(§, §)", g(T.NUM, d, s), g(T.NUM, d, s));
            case 12 -> conditional(T.NUM, d, s);
            case 13 -> let(T.NUM, d, s);
            case 14 -> form(T.NUM, "sum(§)", g(T.ATOMS, d, s));
            case 15 -> form(T.NUM, "sum(§)", g(T.NODES, d, s));
            case 16 -> form(T.NUM, "avg(§)", g(T.ATOMS, d, s));
            case 17 -> form(T.NUM, pick("max(§)", "min(§)"), g(T.ATOMS, d, s));
            default -> g(T.INT, d, s);
        };
    }

    private Expr string(int d, Scope s) {
        return switch (random.nextInt(24)) {
            case 0 -> form(T.STR, "concat(§, §)", g(T.STR, d, s), g(T.ANY, d, s));
            case 1 -> form(T.STR, "(§ || §)", g(T.STR, d, s), g(pick(T.STR, T.NUM, T.INT), d, s));
            case 2 -> form(T.STR, "substring(§, §)", g(T.STR, d, s), g(T.NUM, d, s));
            case 3 -> form(T.STR, "substring(§, §, §)", g(T.STR, d, s), g(T.NUM, d, s), g(T.NUM, d, s));
            case 4 -> form(T.STR, pick("upper-case(§)", "lower-case(§)", "normalize-space(§)", "normalize-unicode(§)"), g(T.STR, d, s));
            case 5 -> form(T.STR, "translate(§, §, §)", g(T.STR, d, s), g(T.STR, d, s), g(T.STR, d, s));
            case 6 -> form(T.STR, "string-join(§, §)", g(T.ATOMS, d, s), g(T.STR, d, s));
            case 7 -> form(T.STR, pick("substring-before(§, §)", "substring-after(§, §)"), g(T.STR, d, s), g(T.STR, d, s));
            case 8 -> form(T.STR, pick("xs:string(§)", "string(§)"), g(pick(T.NUM, T.INT, T.BOOL), d, s));
            case 9 -> form(T.STR, pick("name(§)", "local-name(§)", "namespace-uri(§)", "string(§)"),
                    form(T.NODES, "(§)[1]", g(T.NODES, d, s)));
            case 10 -> form(T.STR, "codepoints-to-string((§, 65))", g(T.INT, d, s));
            case 11 -> form(T.STR, "tokenize(§, ' ')[§]", g(T.STR, d, s), g(T.INT, d, s));
            case 12 -> form(T.STR, "replace(§, §, 'x')", g(T.STR, d, s), text(T.STR, pick("'a'", "'b+'", "'[0-9]'", "'^'", "'(.)\\1'")));
            case 13 -> conditional(T.STR, d, s);
            case 14 -> let(T.STR, d, s);
            case 15 -> form(T.STR, "string(§)", g(T.ANY, d, s));
            case 16 -> form(T.STR, "§ => upper-case()", g(T.STR, d, s));
            case 17 -> form(T.STR, "string-join(for $x in § return string($x), ',')", g(T.ANY, d, s));
            case 18 -> form(T.STR, "string-join(§ ! string(.), '|')", g(T.NODES, d, s));
            case 19 -> form(T.STR, "string(§)", g(T.NUM, d, s));
            case 20 -> form(T.STR, "string(§)", g(T.INT, d, s));
            case 21 -> form(T.STR, "string-join(sort(§) ! string(.), ' ')", g(T.ATOMS, d, s));
            case 22 -> form(T.STR, "serialize(§)", g(T.ATOMS, d, s));
            default -> form(T.STR, "string(map{'k': §}?k)", g(T.STR, d, s));
        };
    }

    private Expr bool(int d, Scope s) {
        return switch (random.nextInt(20)) {
            case 0 -> form(T.BOOL, "not(§)", g(T.BOOL, d, s));
            case 1 -> form(T.BOOL, pick("(§ and §)", "(§ or §)"), g(T.BOOL, d, s), g(T.BOOL, d, s));
            case 2 -> form(T.BOOL, "(§ " + pick("eq", "ne", "lt", "le", "gt", "ge") + " §)", g(T.NUM, d, s), g(T.NUM, d, s));
            case 3 -> form(T.BOOL, "(§ " + pick("eq", "lt", "ge") + " §)", g(T.STR, d, s), g(T.STR, d, s));
            case 4 -> form(T.BOOL, "(§ " + pick("=", "!=", "<", "<=", ">", ">=") + " §)", g(pick(T.ATOMS, T.NODES), d, s),
                    g(pick(T.ATOMS, T.NODES, T.INT, T.STR), d, s));
            case 5 -> form(T.BOOL, pick("boolean(§)", "exists(§)", "empty(§)"), g(T.ANY, d, s));
            case 6 -> form(T.BOOL, pick("contains(§, §)", "starts-with(§, §)", "ends-with(§, §)"), g(T.STR, d, s), g(T.STR, d, s));
            case 7 -> form(T.BOOL, "matches(§, §)", g(T.STR, d, s), text(T.STR, pick("'a'", "'^a.c$'", "'\\d+'", "'[a-z]*'", "'(a|b)+'")));
            case 8 -> form(T.BOOL, "(§ instance of " + pick("xs:integer", "xs:decimal", "xs:string", "xs:double", "xs:anyAtomicType*",
                    "node()*", "element()", "item()+", "xs:untypedAtomic*", "map(*)", "array(*)") + ")", g(T.ANY, d, s));
            case 9 -> form(T.BOOL, "(§ castable as " + pick("xs:integer", "xs:decimal", "xs:double", "xs:boolean", "xs:date") + ")",
                    g(pick(T.STR, T.NUM), d, s));
            case 10 -> quantified(d, s);
            case 11 -> form(T.BOOL, "deep-equal(§, §)", g(T.ANY, d, s), g(T.ANY, d, s));
            case 12 -> form(T.BOOL, pick("((§)[1] is (§)[1])", "((§)[1] << (§)[last()])"), g(T.NODES, d, s), g(T.NODES, d, s));
            case 13 -> form(T.BOOL, "xs:boolean(§)", g(T.STR, d, s));
            case 14 -> conditional(T.BOOL, d, s);
            case 15 -> let(T.BOOL, d, s);
            case 16 -> form(T.BOOL, "map:contains(§, §)", map(d, s), g(pick(T.STR, T.INT), d, s));
            case 17 -> form(T.BOOL, "(§ = §)", g(T.NUM, d, s), g(T.STR, d, s));
            case 18 -> form(T.BOOL, "boolean(§)", g(T.NODES, d, s));
            default -> form(T.BOOL, "(§ " + pick("eq", "lt") + " §)", g(T.INT, d, s), g(T.NUM, d, s));
        };
    }

    private Expr nodes(int d, Scope s) {
        Scope inNode = s.focus(Focus.NODE);
        return switch (random.nextInt(14)) {
            case 0, 1 -> form(T.NODES, "§/" + axis() + "::" + test(), g(T.NODES, d, s));
            case 2 -> form(T.NODES, "§/@" + pick("n", "a", "s", "*", "p:c"), g(T.NODES, d, s));
            case 3 -> form(T.NODES, "§[§]", g(T.NODES, d, s), g(T.INT, d, inNode));
            case 4, 5 -> form(T.NODES, "§[§]", g(T.NODES, d, s), g(T.BOOL, d, inNode));
            case 6 -> form(T.NODES, pick("(§ | §)", "(§ intersect §)", "(§ except §)"), g(T.NODES, d, s), g(T.NODES, d, s));
            case 7 -> form(T.NODES, "(§)[last()]", g(T.NODES, d, s));
            case 8 -> form(T.NODES, pick("root((§)[1])", "outermost(§)", "innermost(§)", "head(§)", "tail(§)"), g(T.NODES, d, s));
            case 9 -> form(T.NODES, "subsequence(§, §, §)", g(T.NODES, d, s), g(T.NUM, d, s), g(T.NUM, d, s));
            case 10 -> form(T.NODES, "§/..", g(T.NODES, d, s));
            case 11 -> form(T.NODES, "§//" + test(), g(T.NODES, d, s));
            case 12 -> conditional(T.NODES, d, s);
            default -> form(T.NODES, "§/(" + test() + " | @*)", g(T.NODES, d, s));
        };
    }

    private Expr atoms(int d, Scope s) {
        Scope inAtom = s.focus(Focus.ATOM);
        return switch (random.nextInt(18)) {
            case 0 -> form(T.ATOMS, "(§, §)", g(pick(T.INT, T.STR, T.NUM, T.ATOMS), d, s), g(pick(T.INT, T.STR, T.NUM, T.ATOMS), d, s));
            // the bounds stay within a few items: Saxon-HE has no run limits, and a range of 2^63 items never ends there
            case 1 -> form(T.ATOMS, "((§ mod 5) to §)", g(T.INT, d, s), text(T.INT, pick("3", "5", "0", "-2")));
            case 2 -> form(T.ATOMS, "data(§)", g(T.NODES, d, s));
            case 3 -> {
                String v = "v" + (++vars);
                Expr in = g(T.ATOMS, d, s);
                yield form(T.ATOMS, "for $" + v + " in § return §", in, g(pick(T.INT, T.STR, T.NUM), d, s.bind(v, T.INT)));
            }
            case 4 -> form(T.ATOMS, "§ ! §", g(T.ATOMS, d, s), g(pick(T.STR, T.NUM), d, inAtom));
            case 5 -> form(T.ATOMS, pick("reverse(§)", "tail(§)", "head(§)", "sort(§)", "sort(distinct-values(§))"), g(T.ATOMS, d, s));
            case 6 -> form(T.ATOMS, "subsequence(§, §)", g(T.ATOMS, d, s), g(T.NUM, d, s));
            case 7 -> form(T.ATOMS, "remove(§, §)", g(T.ATOMS, d, s), g(T.INT, d, s));
            case 8 -> form(T.ATOMS, "insert-before(§, §, §)", g(T.ATOMS, d, s), g(T.INT, d, s), g(T.ATOMS, d, s));
            case 9 -> form(T.ATOMS, pick("tokenize(§)", "string-to-codepoints(§)"), g(T.STR, d, s));
            case 10 -> form(T.ATOMS, "index-of(§, §)", g(T.ATOMS, d, s), g(pick(T.INT, T.STR), d, s));
            case 11 -> form(T.ATOMS, "§[§]", g(T.ATOMS, d, s), g(T.BOOL, d, inAtom));
            case 12 -> form(T.ATOMS, "filter(§, function($x) { § })", g(T.ATOMS, d, s), g(T.BOOL, d, s.bind("x", T.INT)));
            case 13 -> form(T.ATOMS, "for-each(§, function($x) { § })", g(T.ATOMS, d, s), g(pick(T.INT, T.STR), d, s.bind("x", T.INT)));
            case 14 -> form(T.ATOMS, "array:flatten(§)", array(d, s));
            case 15 -> form(T.ATOMS, "§?*", array(d, s));
            case 16 -> form(T.ATOMS, "sort(map:keys(§))", map(d, s));
            default -> form(T.ATOMS, "§ => reverse()", g(T.ATOMS, d, s));
        };
    }

    private Expr any(int d, Scope s) {
        return switch (random.nextInt(9)) {
            case 0 -> form(T.ANY, "(§, §)", g(T.NODES, d, s), g(T.ATOMS, d, s));
            case 1 -> map(d, s);
            case 2 -> array(d, s);
            case 3 -> form(T.ANY, "§?§", array(d, s), g(T.INT, d, s));
            case 4 -> form(T.ANY, "§(§)", map(d, s), g(pick(T.STR, T.INT), d, s));
            case 5 -> form(T.ANY, "map:get(§, §)", map(d, s), g(pick(T.STR, T.INT), d, s));
            default -> g(pick(T.INT, T.NUM, T.STR, T.BOOL, T.NODES, T.ATOMS), d, s);
        };
    }

    private Expr map(int d, Scope s) {
        if (d <= 0) return text(T.ANY, "map{'a': 1}");
        return switch (random.nextInt(6)) {
            case 0 -> form(T.ANY, "map{§: §, §: §}", g(pick(T.STR, T.INT), d, s), g(T.ANY, d, s), g(pick(T.STR, T.NUM), d, s), g(T.ANY, d, s));
            case 1 -> form(T.ANY, "map:merge((§, §))", map(d - 1, s), map(d - 1, s));
            case 2 -> form(T.ANY, "map:put(§, §, §)", map(d - 1, s), g(pick(T.STR, T.INT), d, s), g(T.ANY, d, s));
            case 3 -> form(T.ANY, "map:remove(§, §)", map(d - 1, s), g(pick(T.STR, T.INT), d, s));
            case 4 -> form(T.ANY, "map:entry(§, §)", g(pick(T.STR, T.INT, T.NUM), d, s), g(T.ANY, d, s));
            default -> text(T.ANY, pick("map{}", "map{'a': 1, 'b': (2, 3)}", "map{1: 'x', 1.0e0: 'y'}"));
        };
    }

    private Expr array(int d, Scope s) {
        if (d <= 0) return text(T.ANY, "[1, 'a']");
        return switch (random.nextInt(6)) {
            case 0 -> form(T.ANY, "[§, §]", g(T.ANY, d, s), g(T.ANY, d, s));
            case 1 -> form(T.ANY, "array{§}", g(T.ATOMS, d, s));
            case 2 -> form(T.ANY, "array:append(§, §)", array(d - 1, s), g(T.ANY, d, s));
            case 3 -> form(T.ANY, pick("array:reverse(§)", "array:tail(§)"), array(d - 1, s));
            case 4 -> form(T.ANY, "array:subarray(§, §)", array(d - 1, s), g(T.INT, d, s));
            default -> text(T.ANY, pick("[]", "[1, (2, 3), ()]", "['a', ['b']]"));
        };
    }

    private Expr conditional(T type, int d, Scope s) {
        return form(type, "(if (§) then § else §)", g(T.BOOL, d, s), g(type, d, s), g(type, d, s));
    }

    private Expr let(T type, int d, Scope s) {
        String v = "v" + (++vars);
        T bound = pick(T.INT, T.STR, T.NUM, T.NODES);
        Expr value = g(bound, d, s);
        return form(type, "(let $" + v + " := § return §)", value, g(type, d, s.bind(v, bound)));
    }

    private Expr quantified(int d, Scope s) {
        String v = "v" + (++vars);
        Expr in = g(T.ATOMS, d, s);
        return form(T.BOOL, "(" + pick("some", "every") + " $" + v + " in § satisfies §)", in, g(T.BOOL, d, s.bind(v, T.INT)));
    }

    private String axis() {
        return pick("child", "descendant", "parent", "ancestor", "following-sibling", "preceding-sibling", "following",
                "preceding", "self", "descendant-or-self", "ancestor-or-self", "attribute");
    }

    private String test() {
        return pick("*", "e", "f", "p:g", "h", "node()", "text()", "comment()", "processing-instruction()",
                "processing-instruction(pi)", "element(e)", "attribute()", "z", "p:*", "*:g");
    }

    private Expr g(T type, int depth, Scope s) { return gen(type, depth, s); }

    private static Expr text(T type, String text) { return new Expr(type, text, List.of()); }

    private static Expr form(T type, String form, Expr... kids) { return new Expr(type, form, List.of(kids)); }

    @SafeVarargs
    private <X> X pick(X... options) { return options[random.nextInt(options.length)]; }

    private String pick(List<String> options) { return options.get(random.nextInt(options.size())); }

    /** The simplest leaf of {@code type}. */
    private static Expr simplest(T type) {
        return text(type, switch (type) {
            case INT -> "1";
            case NUM -> "1.0";
            case STR -> "'a'";
            case BOOL -> "true()";
            case NODES -> "/r";
            case ATOMS -> "()";
            case ANY -> "()";
        });
    }

    /**
     * A smaller expression than {@code e} for which {@code fails} still holds, as small as single replacements reach: a
     * node replaced by one of its children of the same type or by the simplest leaf of its type, again and again, until
     * none of them keeps it failing.
     */
    static Expr shrink(Expr e, Predicate<Expr> fails) {
        Expr best = e;
        boolean smaller = true;
        while (smaller) {
            smaller = false;
            for (Expr candidate : candidates(best)) {
                if (candidate.size() < best.size() || candidate.text().length() < best.text().length()) {
                    if (fails.test(candidate)) {
                        best = candidate;
                        smaller = true;
                        break;
                    }
                }
            }
        }
        return best;
    }

    /** Each expression one replacement away from {@code e}, the largest cuts first. */
    private static List<Expr> candidates(Expr e) {
        List<Expr> out = new ArrayList<>();
        if (!e.kids().isEmpty()) {
            for (Expr k : e.kids()) if (k.type() == e.type()) out.add(k);
            out.add(simplest(e.type()));
        }
        for (int i = 0; i < e.kids().size(); i++) {
            for (Expr k : candidates(e.kids().get(i))) {
                List<Expr> kids = new ArrayList<>(e.kids());
                kids.set(i, k);
                out.add(new Expr(e.type(), e.form(), List.copyOf(kids)));
            }
        }
        return out;
    }
}
