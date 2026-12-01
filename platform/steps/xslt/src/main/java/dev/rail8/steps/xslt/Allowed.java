package dev.rail8.steps.xslt;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The fixed lists of what a flow's code may name: the functions of XPath Functions and Operators 3.1 (with
 * {@code map}, {@code array}, {@code math} and the constructor functions of the schema types) and of XSLT 3.0, less
 * those that read, load or tell of the node; the elements of XSLT 3.0, less those that read, write or compile by name;
 * and the values that select an encoding, an output method, a serialization parameter or a collation. Each list names
 * what is allowed: whatever it does not name is not.
 *
 * <p>The lists were written against Saxon-HE 12.4. Another version of the processor needs an inventory check of every
 * library a function can be bound from, of every attribute of an allowed element that names a resource, of every
 * place where an allowed operation reads, loads or interprets a value that selects something, and of the private field
 * {@code currentDateTime} of the processor's {@code UseWhenFilter}, which {@link ModuleReader} sets to fix the clock of
 * static expressions. {@link Unfolded} keeps a call from being folded through its {@code preEvaluate} alone, which
 * holds while constant folding is off in the processor's configuration.
 */
final class Allowed {

    private Allowed() { }

    static final String FN = "http://www.w3.org/2005/xpath-functions";
    static final String MATH = "http://www.w3.org/2005/xpath-functions/math";
    static final String MAP = "http://www.w3.org/2005/xpath-functions/map";
    static final String ARRAY = "http://www.w3.org/2005/xpath-functions/array";
    static final String XS = "http://www.w3.org/2001/XMLSchema";
    static final String XSLT = "http://www.w3.org/1999/XSL/Transform";
    static final String OUTPUT = "http://www.w3.org/2010/xslt-xquery-serialization";
    /** The namespace of the vendor's names of Java types. */
    static final String JAVA_TYPE = "http://saxon.sf.net/java-type";

    /** Where a function is named, each with its own list. */
    enum Kind {
        /** An expression or a pattern of a stylesheet. */
        STYLESHEET,
        /** A static expression of a stylesheet: {@code use-when}, a static variable or parameter, a shadow attribute. */
        STATIC,
        /** An {@code xpath} expression of a flow. */
        EXPRESSION
    }

    /**
     * The functions of XPath Functions and Operators 3.1 in the {@code fn} namespace that a flow's code may name, each
     * with the numbers of arguments it takes; {@code concat} takes two or more.
     */
    private static final String XPATH = """
            abs 1; adjust-date-to-timezone 1 2; adjust-dateTime-to-timezone 1 2; adjust-time-to-timezone 1 2;
            analyze-string 2 3; apply 2; avg 1; base-uri 0 1; boolean 1; ceiling 1; codepoint-equal 2;
            codepoints-to-string 1; collation-key 1 2; compare 2 3; contains 2 3; contains-token 2 3; count 1;
            current-date 0; current-dateTime 0; current-time 0; data 0 1; dateTime 2; day-from-date 1;
            day-from-dateTime 1; days-from-duration 1; deep-equal 2 3; default-collation 0; default-language 0;
            distinct-values 1 2; document-uri 0 1; element-with-id 1 2; empty 1; encode-for-uri 1; ends-with 2 3;
            error 0 1 2 3; escape-html-uri 1; exactly-one 1; exists 1; false 0; filter 2; floor 1; fold-left 3;
            fold-right 3; for-each 2; for-each-pair 3; format-date 2 5; format-dateTime 2 5; format-integer 2 3;
            format-number 2 3; format-time 2 5; function-arity 1; function-name 1; generate-id 0 1; has-children 0 1;
            head 1; hours-from-dateTime 1; hours-from-duration 1; hours-from-time 1; id 1 2; idref 1 2;
            implicit-timezone 0; in-scope-prefixes 1; index-of 2 3; innermost 1; insert-before 3; iri-to-uri 1;
            json-to-xml 1 2; lang 1 2; last 0; local-name 0 1; local-name-from-QName 1; lower-case 1; matches 2 3;
            max 1 2; min 1 2; minutes-from-dateTime 1; minutes-from-duration 1; minutes-from-time 1; month-from-date 1;
            month-from-dateTime 1; months-from-duration 1; name 0 1; namespace-uri 0 1; namespace-uri-for-prefix 2;
            namespace-uri-from-QName 1; nilled 0 1; node-name 0 1; normalize-space 0 1; normalize-unicode 1 2; not 1;
            number 0 1; one-or-more 1; outermost 1; parse-ietf-date 1; parse-json 1 2; parse-xml 1; path 0 1;
            position 0; prefix-from-QName 1; QName 2; random-number-generator 0 1; remove 2; replace 3 4;
            resolve-QName 2; resolve-uri 1 2; reverse 1; root 0 1; round 1 2; round-half-to-even 1 2;
            seconds-from-dateTime 1; seconds-from-duration 1; seconds-from-time 1; serialize 1 2; sort 1 2 3;
            starts-with 2 3; static-base-uri 0; string 0 1; string-join 1 2; string-length 0 1; string-to-codepoints 1;
            subsequence 2 3; substring 2 3; substring-after 2 3; substring-before 2 3; sum 1 2; tail 1;
            timezone-from-date 1; timezone-from-dateTime 1; timezone-from-time 1; tokenize 1 2 3; trace 1 2;
            translate 3; true 0; unordered 1; upper-case 1; xml-to-json 1 2; year-from-date 1; year-from-dateTime 1;
            years-from-duration 1; zero-or-one 1""";

    /** The functions XSLT 3.0 adds in the {@code fn} namespace that a stylesheet may name. */
    private static final String XSLT_FUNCTIONS = """
            accumulator-after 1; accumulator-before 1; available-system-properties 0; copy-of 0 1; current 0;
            current-group 0; current-grouping-key 0; current-merge-group 0 1; current-merge-key 0; current-output-uri 0;
            element-available 1; function-available 1 2; key 2 3; regex-group 1; snapshot 0 1; stream-available 1;
            system-property 1; type-available 1; unparsed-entity-public-id 1 2""";

    private static final String MATH_FUNCTIONS = """
            acos 1; asin 1; atan 1; atan2 2; cos 1; exp 1; exp10 1; log 1; log10 1; pi 0; pow 2; sin 1; sqrt 1; tan 1""";

    private static final String MAP_FUNCTIONS = """
            contains 2; entry 2; find 2; for-each 2; get 2; keys 1; merge 1 2; put 3; remove 2; size 1""";

    private static final String ARRAY_FUNCTIONS = """
            append 2; filter 2; flatten 1; fold-left 3; fold-right 3; for-each 2; for-each-pair 3; get 2; head 1;
            insert-before 3; join 1; put 3; remove 2; reverse 1; size 1; sort 1 2 3; subarray 2 3; tail 1""";

    /** The constructor functions of the schema's built-in atomic and list types: one argument each. */
    private static final String CONSTRUCTORS = """
            string 1; boolean 1; decimal 1; float 1; double 1; duration 1; dateTime 1; time 1; date 1; gYearMonth 1;
            gYear 1; gMonthDay 1; gDay 1; gMonth 1; hexBinary 1; base64Binary 1; anyURI 1; QName 1;
            normalizedString 1; token 1; language 1; NMTOKEN 1; NMTOKENS 1; Name 1; NCName 1; ID 1; IDREF 1;
            IDREFS 1; ENTITY 1; ENTITIES 1; integer 1; nonPositiveInteger 1; negativeInteger 1; long 1; int 1;
            short 1; byte 1; nonNegativeInteger 1; unsignedLong 1; unsignedInt 1; unsignedShort 1; unsignedByte 1;
            positiveInteger 1; yearMonthDuration 1; dayTimeDuration 1; untypedAtomic 1; dateTimeStamp 1; numeric 1""";

    /**
     * Not in a static expression: the clock, its time zone and the default language answer at a message only, and so do
     * the functions that take the time zone or the clock when they are given none.
     */
    private static final String NOT_STATIC = """
            current-dateTime 0; current-date 0; current-time 0; implicit-timezone 0; default-language 0;
            adjust-date-to-timezone 1; adjust-dateTime-to-timezone 1; adjust-time-to-timezone 1; random-number-generator 0 1""";

    /** By kind: each namespace to each local name to the numbers of arguments it takes. */
    private static final Map<Kind, Map<String, Map<String, Set<Integer>>>> FUNCTIONS = new HashMap<>();

    static {
        Map<String, Map<String, Set<Integer>>> expression = Map.of(
                FN, without(parse(XPATH), parse("static-base-uri 0")),
                MATH, parse(MATH_FUNCTIONS), MAP, parse(MAP_FUNCTIONS), ARRAY, parse(ARRAY_FUNCTIONS), XS, parse(CONSTRUCTORS));
        Map<String, Set<Integer>> fn = new HashMap<>(parse(XPATH));
        fn.putAll(parse(XSLT_FUNCTIONS));
        Map<String, Map<String, Set<Integer>>> stylesheet = new HashMap<>(expression);
        stylesheet.put(FN, Map.copyOf(fn));
        Map<String, Map<String, Set<Integer>>> statics = new HashMap<>(stylesheet);
        statics.put(FN, without(fn, parse(NOT_STATIC)));
        FUNCTIONS.put(Kind.EXPRESSION, expression);
        FUNCTIONS.put(Kind.STYLESHEET, Map.copyOf(stylesheet));
        FUNCTIONS.put(Kind.STATIC, Map.copyOf(statics));
    }

    /** {@code name a b; name a} → each name to its numbers of arguments. */
    private static Map<String, Set<Integer>> parse(String list) {
        Map<String, Set<Integer>> parsed = new HashMap<>();
        for (String entry : list.split(";")) {
            String[] words = entry.trim().split("\\s+");
            Set<Integer> arities = new java.util.HashSet<>();
            for (int i = 1; i < words.length; i++) arities.add(Integer.parseInt(words[i]));
            parsed.put(words[0], Set.copyOf(arities));
        }
        return Map.copyOf(parsed);
    }

    /** {@code names} without the numbers of arguments {@code left} names for each name; a name left with none is gone. */
    private static Map<String, Set<Integer>> without(Map<String, Set<Integer>> names, Map<String, Set<Integer>> left) {
        Map<String, Set<Integer>> kept = new HashMap<>(names);
        left.forEach((name, arities) -> {
            Set<Integer> rest = new java.util.HashSet<>(kept.getOrDefault(name, Set.of()));
            rest.removeAll(arities);
            if (rest.isEmpty()) kept.remove(name);
            else kept.put(name, Set.copyOf(rest));
        });
        return Map.copyOf(kept);
    }

    /** Whether {@code kind}'s list names the function {@code Q{namespace}local} with {@code arity} arguments. */
    static boolean function(Kind kind, String namespace, String local, int arity) {
        Map<String, Set<Integer>> names = FUNCTIONS.get(kind).get(namespace);
        if (names == null) return false;
        if (namespace.equals(FN) && local.equals("concat")) return arity >= 2;
        Set<Integer> arities = names.get(local);
        return arities != null && arities.contains(arity);
    }

    /** Whether {@code kind}'s list names the function {@code Q{namespace}local} with some number of arguments. */
    static boolean function(Kind kind, String namespace, String local) {
        Map<String, Set<Integer>> names = FUNCTIONS.get(kind).get(namespace);
        return names != null && (names.containsKey(local) || namespace.equals(FN) && local.equals("concat"));
    }

    /** Whether {@code namespace} is one of the namespaces of the standard's functions. */
    static boolean standardFunctions(String namespace) {
        return FN.equals(namespace) || MATH.equals(namespace) || MAP.equals(namespace) || ARRAY.equals(namespace) || XS.equals(namespace);
    }

    /** Whether {@code namespace} is a namespace of the processor's vendor. */
    static boolean vendor(String namespace) {
        if (namespace == null) return false;
        String n = namespace.toLowerCase(Locale.ROOT);
        return n.startsWith("http://saxon.sf.net/") || n.startsWith("https://saxon.sf.net/") || n.startsWith("http://ns.saxonica.com/")
                || n.startsWith("https://ns.saxonica.com/") || n.startsWith("http://saxonica.com/") || n.startsWith("https://saxonica.com/")
                || n.startsWith("http://www.saxonica.com/") || n.startsWith("https://www.saxonica.com/") || n.startsWith("java:")
                || n.startsWith("clitype:");
    }

    /**
     * The elements of XSLT 3.0 a module may hold, each with the attributes XSLT 3.0 gives it besides the standard ones,
     * less those that read: {@code for-each-source} of {@code merge-source} and {@code parameter-document} of {@code output}.
     */
    private static final String ELEMENTS_AND_ATTRIBUTES = """
            accept component names visibility; accumulator name initial-value as streamable; accumulator-rule match phase select;
            analyze-string select regex flags; apply-imports; apply-templates select mode; assert test select error-code;
            attribute name namespace select separator type validation; attribute-set name use-attribute-sets visibility streamable;
            break select; call-template name; catch errors select; character-map name use-character-maps; choose; comment select;
            context-item as use; copy select copy-namespaces inherit-namespaces use-attribute-sets type validation;
            copy-of select copy-accumulators copy-namespaces type validation;
            decimal-format name decimal-separator grouping-separator infinity minus-sign exponent-separator NaN percent per-mille
            zero-digit digit pattern-separator;
            document validation type; element name namespace inherit-namespaces use-attribute-sets type validation;
            expose component names visibility; fallback; for-each select;
            for-each-group select group-by group-adjacent group-starting-with group-ending-with composite collation; fork;
            function name as visibility streamability override-extension-function override new-each-time cache;
            global-context-item as use; if test; import href; include href; iterate select; key name match use composite collation;
            map; map-entry key select; matching-substring; merge; merge-action; merge-key select lang order collation case-order data-type;
            merge-source name for-each-item select streamable use-accumulators sort-before-merge validation type;
            message select terminate error-code;
            mode name streamable use-accumulators on-no-match on-multiple-match warning-on-no-match warning-on-multiple-match typed visibility;
            namespace name select; namespace-alias stylesheet-prefix result-prefix; next-iteration; next-match; non-matching-substring;
            number value select level count from format lang letter-value ordinal start-at grouping-separator grouping-size;
            on-completion select; on-empty select; on-non-empty select; otherwise;
            output name method allow-duplicate-names build-tree byte-order-mark cdata-section-elements doctype-public doctype-system
            encoding escape-uri-attributes html-version include-content-type indent item-separator json-node-output-method media-type
            normalization-form omit-xml-declaration standalone suppress-indentation undeclare-prefixes use-character-maps version;
            output-character character string; override; package id name package-version input-type-annotations declared-modes;
            param name select as required tunnel static; perform-sort select; preserve-space elements; processing-instruction name select;
            sequence select; sort select lang order collation stable case-order data-type; strip-space elements;
            stylesheet id input-type-annotations; template match name priority mode as visibility; text disable-output-escaping;
            transform id input-type-annotations; try select rollback-output; value-of select separator disable-output-escaping;
            variable name select as static visibility; when test; where-populated; with-param name select as tunnel
            """;

    /** Every element of {@link #ELEMENTS_AND_ATTRIBUTES} with its attributes. */
    private static final Map<String, Set<String>> ATTRIBUTES = new HashMap<>();
    static {
        for (String element : ELEMENTS_AND_ATTRIBUTES.strip().split("\\s*;\\s*")) {
            String[] names = element.split("\\s+");
            ATTRIBUTES.put(names[0], Set.of(names).stream().filter(n -> !n.equals(names[0])).collect(java.util.stream.Collectors.toUnmodifiableSet()));
        }
    }

    /** The elements of XSLT 3.0 a module may hold. */
    static final Set<String> ELEMENTS = Set.copyOf(ATTRIBUTES.keySet());

    /** The standard attributes of XSLT 3.0, which every XSLT element may hold. */
    private static final Set<String> STANDARD_ATTRIBUTES = Set.of("default-collation", "default-mode", "default-validation",
            "exclude-result-prefixes", "expand-text", "extension-element-prefixes", "use-when", "version", "xpath-default-namespace");

    /** Whether the XSLT element {@code element}, one of {@link #ELEMENTS}, may hold the attribute {@code attribute} of no namespace. */
    static boolean attribute(String element, String attribute) {
        return STANDARD_ATTRIBUTES.contains(attribute) || ATTRIBUTES.getOrDefault(element, Set.of()).contains(attribute);
    }

    /** The attributes of the XSLT namespace that XSLT 3.0 gives an element outside it, by their local names. */
    private static final Set<String> LITERAL_ATTRIBUTES = Set.of("default-collation", "default-mode", "default-validation",
            "exclude-result-prefixes", "expand-text", "extension-element-prefixes", "inherit-namespaces", "type", "use-attribute-sets",
            "use-when", "validation", "version", "xpath-default-namespace");

    /** Whether an element outside the XSLT namespace may hold the attribute {@code attribute} of the XSLT namespace. */
    static boolean literalAttribute(String attribute) {
        return LITERAL_ATTRIBUTES.contains(attribute);
    }

    /** The encodings a serializer may write, by their names in lower case: names of encodings the JDK has built in. */
    private static final Map<String, String> ENCODINGS = Map.of("utf-8", "UTF-8", "utf-16", "UTF-16", "utf-16le", "UTF-16LE",
            "utf-16be", "UTF-16BE", "us-ascii", "US-ASCII", "iso-8859-1", "ISO-8859-1", "iso-8859-2", "ISO-8859-2",
            "windows-1250", "windows-1250", "windows-1252", "windows-1252");

    /**
     * The JDK's name of the encoding {@code name} selects when it is on the list, compared without case and without the
     * spaces around it; {@code null} when it is not.
     */
    static String encoding(String name) { return name == null ? null : ENCODINGS.get(name.strip().toLowerCase(Locale.ROOT)); }

    /** The output methods. */
    static final Set<String> METHODS = Set.of("xml", "html", "xhtml", "text", "json", "adaptive");

    /** The serialization parameters of Serialization 3.1 an author may set. */
    static final Set<String> SERIALIZATION_PARAMETERS = Set.of("allow-duplicate-names", "byte-order-mark", "cdata-section-elements",
            "doctype-public", "doctype-system", "encoding", "escape-uri-attributes", "html-version", "include-content-type", "indent",
            "item-separator", "json-node-output-method", "media-type", "method", "normalization-form", "omit-xml-declaration",
            "standalone", "suppress-indentation", "undeclare-prefixes", "use-character-maps", "version");

    static final String CODEPOINT = "http://www.w3.org/2005/xpath-functions/collation/codepoint";
    static final String HTML_ASCII_CASE_INSENSITIVE = "http://www.w3.org/2005/xpath-functions/collation/html-ascii-case-insensitive";
    static final String UCA = "http://www.w3.org/2013/collation/UCA";
    /** The keywords of a UCA collation URI. */
    static final Set<String> UCA_KEYWORDS = Set.of("fallback", "lang", "version", "strength", "maxVariable", "alternate", "backwards",
            "normalization", "caseLevel", "caseFirst", "numeric", "reorder");

    /**
     * Whether {@code uri} is a collation on the list: the codepoint collation, the HTML ASCII case-insensitive one, or a
     * UCA collation whose keywords are all the standard's, each written once as {@code keyword=value} and with no escape
     * ({@code %}), so that the keywords checked are those the processor reads.
     */
    static boolean collation(String uri) {
        if (uri == null) return false;
        if (uri.equals(CODEPOINT) || uri.equals(HTML_ASCII_CASE_INSENSITIVE) || uri.equals(UCA)) return true;
        if (!uri.startsWith(UCA + "?")) return false;
        String query = uri.substring(UCA.length() + 1);
        if (query.isEmpty() || query.contains("#") || query.contains("%")) return false;
        Set<String> seen = new java.util.HashSet<>();
        for (String pair : query.split(";", -1)) {
            int eq = pair.indexOf('=');
            if (eq <= 0 || !UCA_KEYWORDS.contains(pair.substring(0, eq)) || !seen.add(pair.substring(0, eq))) return false;
        }
        return true;
    }

    /** The names of the XSLT namespace that {@code system-property()} answers. */
    static final Set<String> SYSTEM_PROPERTIES = Set.of("version", "vendor", "vendor-url", "product-name", "product-version",
            "is-schema-aware", "supports-serialization", "supports-backwards-compatibility", "supports-namespace-axis",
            "supports-streaming", "supports-dynamic-evaluation", "supports-higher-order-functions", "xpath-version", "xsd-version");
}
