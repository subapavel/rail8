package dev.rail8.xslt.w3c;

import org.w3c.dom.Element;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which cases apply to the engine: its answer to each dependency a case or its test set declares. The answers are those
 * of the engine when done, an XPath 3.1 and XSLT 3.0 processor with the features it is built to have (schema
 * awareness, streaming and its fallback, dynamic evaluation, higher-order functions, 1.0 behaviour, the namespace axis,
 * serialization, full UCA and localized formats), so the set of applicable cases does not move while the engine grows.
 * A dependency this profile has no answer for leaves its case not run, named in the report, rather than guessed.
 */
public final class Profile {

    /** A declared dependency: of {@code type} on {@code value}, needed when {@code satisfied}, excluded when not. */
    public record Dependency(String type, String value, boolean satisfied) { }

    /** Whether a case applies: {@link #YES}, {@link #NO}, or undecided on one dependency. */
    public sealed interface Applies {
        record Yes() implements Applies { }
        record No(Dependency because) implements Applies { }
        record Undecided(Dependency on) implements Applies { }
    }

    static final Applies YES = new Applies.Yes();

    private static final Pattern QT3_SPEC = Pattern.compile("(XP|XQ|XT)(\\d+)(\\+?)");
    private static final Pattern XSLT_SPEC = Pattern.compile("XSLT(\\d+)(\\+?)");

    /** QT3: the features of the engine's XPath 3.1 (true), and those it does not have (false). */
    private static final Map<String, Boolean> QT3_FEATURES = Map.ofEntries(
            Map.entry("higherOrderFunctions", true),
            Map.entry("schemaImport", true),
            Map.entry("schemaValidation", true),
            Map.entry("typedData", true),
            Map.entry("namespace-axis", true),
            Map.entry("serialization", true),
            Map.entry("fn-transform-XSLT", true),
            Map.entry("fn-transform-XSLT30", true),
            Map.entry("infoset-dtd", true),
            Map.entry("xpath-1.0-compatibility", true),
            // full UCA through ICU4J, with fallback=no honoured
            Map.entry("advanced-uca-fallback", true),
            Map.entry("simple-uca-fallback", false),
            Map.entry("olson-timezone", true),
            Map.entry("staticTyping", false),
            Map.entry("fn-load-xquery-module", false),
            Map.entry("moduleImport", false),
            Map.entry("non_unicode_codepoint_collation", false),
            Map.entry("non_empty_sequence_collection", false),
            // the engine reads nothing over the network, and ignores xsi:schemaLocation
            Map.entry("remote_http", false),
            Map.entry("schema-location-hint", false));

    /** XSLT 3.0: the features of the engine (true), and those it does not have (false). */
    private static final Map<String, Boolean> XSLT_FEATURES = Map.ofEntries(
            Map.entry("schema_aware", true),
            Map.entry("streaming", true),
            Map.entry("streaming-fallback", true),
            Map.entry("dynamic_evaluation", true),
            Map.entry("higher_order_functions", true),
            Map.entry("backwards_compatibility", true),
            Map.entry("namespace_axis", true),
            Map.entry("serialization", true),
            Map.entry("dtd", true),
            Map.entry("XPath_3.1", true),
            Map.entry("XML_1.1", true),
            Map.entry("XSD_1.1", true),
            Map.entry("built_in_derived_types", true),
            Map.entry("disabling_output_escaping", true),
            Map.entry("HTML4", true),
            Map.entry("HTML5", true),
            Map.entry("xsl-stylesheet-processing-instruction", false));

    /** XSLT 3.0 dependencies whose every value the engine meets: localized numbering and dates through ICU4J, decimals of any size. */
    private static final Set<String> XSLT_ALWAYS = Set.of("combinations_for_numbering", "languages_for_numbering",
            "default_language_for_numbering", "additional_normalization_form", "maximum_number_of_decimal_digits");

    private Profile() { }

    /** The dependencies of a case: its test set's, its group's for an XSD case, then its own. */
    public static List<Dependency> dependencies(Catalog.Case c) {
        List<Dependency> out = new ArrayList<>();
        collect(c.setElement(), out);
        if (c.suite() == Suite.XSD) collect((Element) c.element().getParentNode(), out);
        collect(c.element(), out);
        return out;
    }

    private static void collect(Element owner, List<Dependency> out) {
        // XSD: a version attribute on the test set, the group or the test
        if (owner.hasAttribute("version") && "http://www.w3.org/XML/2004/xml-schema-test-suite/".equals(owner.getNamespaceURI())) {
            out.add(new Dependency("version", owner.getAttribute("version"), true));
        }
        // QT3: <dependency type= value= satisfied=/>; XSLT 3.0: <dependencies><spec value=/><feature value=/>...</dependencies>
        for (Element d : Catalog.children(owner, "dependency")) out.add(of(d.getAttribute("type"), d));
        for (Element ds : Catalog.children(owner, "dependencies")) {
            for (Element d : Catalog.children(ds)) out.add(of(d.getLocalName(), d));
        }
    }

    private static Dependency of(String type, Element d) {
        return new Dependency(type, d.getAttribute("value"), !"false".equals(d.getAttribute("satisfied")));
    }

    /** Whether a case with {@code dependencies} applies to the engine in {@code suite}. */
    public static Applies applies(Suite suite, List<Dependency> dependencies) {
        for (Dependency d : dependencies) {
            Boolean met = switch (suite) {
                case QT3 -> qt3(d);
                case XSLT30 -> xslt(d);
                case XSD -> xsd(d);
                case XMLCONF -> throw new IllegalArgumentException("the XML conformance suite has its own runner");
            };
            if (met == null) return new Applies.Undecided(d);
            if (met != d.satisfied()) return new Applies.No(d);
        }
        return YES;
    }

    private static Boolean qt3(Dependency d) {
        return switch (d.type()) {
            case "spec" -> anyToken(d.value(), Profile::qt3Spec);
            case "feature" -> QT3_FEATURES.get(d.value());
            // the engine's characters are those of XML 1.0, and its names those of the fifth edition
            case "xml-version" -> anyToken(d.value(), v -> v.equals("1.0") || v.equals("1.0:5+"));
            // an XSD 1.1 processor
            case "xsd-version" -> d.value().equals("1.1");
            // every CLDR language through ICU4J; "xib" is no language
            case "language" -> !d.value().equals("xib");
            case "default-language" -> d.value().equals("en");
            case "limits" -> d.value().equals("year_lt_0") ? Boolean.TRUE : null;
            case "format-integer-sequence" -> true;
            // the engine's Unicode is the JDK's, never a version pinned by a case
            case "unicode-version" -> false;
            case "unicode-normalization-form" -> d.value().equals("FULLY-NORMALIZED") ? Boolean.FALSE : Boolean.TRUE;
            default -> null;
        };
    }

    private static boolean qt3Spec(String token) {
        Matcher m = QT3_SPEC.matcher(token);
        if (!m.matches()) return false;
        int version = Integer.parseInt(m.group(2));
        boolean orLater = !m.group(3).isEmpty();
        return switch (m.group(1)) {
            case "XP" -> orLater ? version <= 31 : version == 31;
            case "XT" -> orLater ? version <= 30 : version == 30;
            default -> false;
        };
    }

    private static Boolean xslt(Dependency d) {
        if (XSLT_ALWAYS.contains(d.type())) return true;
        return switch (d.type()) {
            case "spec" -> anyToken(d.value(), Profile::xsltSpec);
            case "feature" -> XSLT_FEATURES.get(d.value());
            case "year_component_values" -> true;
            // the engine's Unicode is the JDK's, never a version pinned by a case
            case "unicode-version" -> false;
            // a setting of the run, met either way: the candidate turns xsl:assert on or off as the case asks
            case "enable_assertions" -> d.satisfied();
            case "default_html_version" -> d.value().equals("5");
            case "default_output_encoding" -> d.value().equals("UTF-8");
            // the engine's calendars are ICU4J's; "CB" is no calendar
            case "supported_calendars_in_date_formatting_functions" -> !d.value().equals("CB");
            // the engine reads no URL
            case "available_documents" -> false;
            default -> null;
        };
    }

    private static boolean xsltSpec(String token) {
        Matcher m = XSLT_SPEC.matcher(token);
        if (!m.matches()) return false;
        int version = Integer.parseInt(m.group(1));
        return m.group(2).isEmpty() ? version == 30 : version <= 30;
    }

    /**
     * An XSD version list: the runner runs the engine as an XSD 1.1 processor with full XPath in conditional type
     * assignment. A case for 1.0 alone is left undecided, not run: the engine's 1.0 mode is not run by this runner.
     */
    private static Boolean xsd(Dependency d) {
        if (xsdVersion(d.value())) return true;
        return anyToken(d.value(), t -> t.equals("1.0")) ? null : false;
    }

    /** Whether one of the version tokens {@code value} lists is one the runner's XSD 1.1 processor meets. */
    static boolean xsdVersion(String value) {
        // the engine's Unicode is the JDK's, never a version a case pins
        return anyToken(value, t -> t.equals("1.1") || t.equals("full-xpath-in-CTA"));
    }

    private static boolean anyToken(String value, java.util.function.Predicate<String> test) {
        for (String t : value.trim().split("\\s+")) if (test.test(t)) return true;
        return false;
    }
}
