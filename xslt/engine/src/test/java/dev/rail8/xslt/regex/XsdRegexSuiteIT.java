package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * The XSD suite's regex set {@code MS-Regex2006-07-15}, read directly: each schema's patterns are compiled and each
 * instance's values matched, once under XSD10 against the case's expectation for XSD 1.0 and once under XSD11 against
 * its expectation for 1.1. Where an expectation is given per version of Unicode, the newest one counts. A schema
 * expected invalid must fail to compile; an instance expected valid must match in every value its patterns govern, and
 * one expected invalid must fail in one of them at least.
 *
 * <p>The passes of each dialect are a ratchet list, {@code ratchet/regex-xsd10.txt} and {@code ratchet/regex-xsd11.txt}:
 * a listed case that no longer passes fails the test. With {@code -Dregex.regen=true} a list is rewritten as every case
 * that passes, which the test refuses while a listed case fails. The cases that fail are written with their reasons to
 * {@code target/regex-xsd/<dialect>-failures.tsv}.
 */
class XsdRegexSuiteIT {

    private static final String XS = XMLConstants.W3C_XML_SCHEMA_NS_URI;
    private static final String TS = "http://www.w3.org/XML/2004/xml-schema-test-suite/";
    private static final String XLINK = "http://www.w3.org/1999/xlink";

    private final Path root = Path.of(System.getProperty("xslt.root", ".."));
    private final Path suite = Path.of(System.getProperty("w3c.suites", root.resolve("w3c/target/w3c").toString()))
            .resolve("xsd");
    private final DocumentBuilder xml = builder();

    @Test
    void xsd10() throws Exception {
        run(Dialect.XSD10, "1.0", "regex-xsd10");
    }

    @Test
    void xsd11() throws Exception {
        run(Dialect.XSD11, "1.1", "regex-xsd11");
    }

    private void run(Dialect dialect, String version, String list) throws Exception {
        assertThat(suite.resolve("msMeta/Regex_w3c.xml")).as("the XSD suite, fetched at its pinned commit").exists();
        Map<String, String> failures = new TreeMap<>();
        TreeSet<String> passed = new TreeSet<>();
        Document set = xml.parse(suite.resolve("msMeta/Regex_w3c.xml").toFile());
        Path base = suite.resolve("msMeta");
        for (Element group : children(set.getDocumentElement(), TS, "testGroup")) {
            String name = group.getAttribute("name");
            Element schemaTest = children(group, TS, "schemaTest").getFirst();
            String schemaId = name + "/" + schemaTest.getAttribute("name");
            Path schema = base.resolve(href(schemaTest, "schemaDocument")).normalize();
            boolean schemaValid = "valid".equals(expected(schemaTest, version));
            Map<String, Typed> governed = new HashMap<>();
            String compileError = null;
            try {
                governed = compile(xml.parse(schema.toFile()), dialect);
            } catch (RegexError e) {
                compileError = e.kind() + ": " + e.getMessage();
            }
            if (schemaValid == (compileError == null)) passed.add(schemaId);
            else failures.put(schemaId, schemaValid ? "does not compile: " + compileError : "compiles, expected invalid");
            if (!schemaValid || compileError != null) continue;
            for (Element instanceTest : children(group, TS, "instanceTest")) {
                String applies = instanceTest.getAttribute("version");
                if (applies.equals("1.0") && dialect != Dialect.XSD10 || applies.equals("1.1") && dialect != Dialect.XSD11) {
                    continue;
                }
                String id = name + "/" + instanceTest.getAttribute("name");
                boolean valid = "valid".equals(expected(instanceTest, version));
                Path instance = base.resolve(href(instanceTest, "instanceDocument")).normalize();
                String failing = firstFailing(xml.parse(instance.toFile()).getDocumentElement(), governed);
                if (valid == (failing == null)) passed.add(id);
                else failures.put(id, valid ? "does not match " + quote(failing) : "every value matches, expected invalid");
            }
        }
        Path out = root.resolve("engine/target/regex-xsd");
        Files.createDirectories(out);
        StringBuilder f = new StringBuilder();
        failures.forEach((k, v) -> f.append(k).append('\t').append(v).append('\n'));
        Files.writeString(out.resolve(list + "-failures.tsv"), f.toString(), StandardCharsets.UTF_8);
        System.out.println(list + ": " + passed.size() + " passed, " + failures.size() + " failed");
        ratchet(list, passed);
    }

    /** Checks the dialect's pass list, or rewrites it with {@code -Dregex.regen=true}. */
    private void ratchet(String list, TreeSet<String> passed) throws IOException {
        Path file = root.resolve("ratchet").resolve(list + ".txt");
        String header = "# suite xsd " + commit();
        List<String> lines = Files.exists(file) ? Files.readAllLines(file, StandardCharsets.UTF_8) : List.of(header);
        assertThat(lines.getFirst()).as(file + " was made at the pinned commit").isEqualTo(header);
        List<String> dropped = new ArrayList<>();
        for (String c : lines.subList(1, lines.size())) if (!passed.contains(c)) dropped.add(c);
        assertThat(dropped).as("listed cases of " + file + " that no longer pass").isEmpty();
        if (Boolean.getBoolean("regex.regen")) {
            Files.writeString(file, header + "\n" + String.join("\n", passed) + "\n", StandardCharsets.UTF_8);
        }
    }

    private String commit() throws IOException {
        for (String line : Files.readAllLines(root.resolve("ratchet/suites.tsv"), StandardCharsets.UTF_8)) {
            String[] f = line.split("\t");
            if (f.length == 3 && f[0].equals("xsd")) return f[2];
        }
        throw new IllegalStateException("no xsd row in ratchet/suites.tsv");
    }

    /** The patterns of a schema, compiled, by the local name of the element or attribute they govern. */
    private static Map<String, Typed> compile(Document schema, Dialect dialect) throws RegexError {
        Map<String, Element> named = new HashMap<>();
        for (Element t : descendants(schema.getDocumentElement(), XS, "simpleType")) {
            if (t.hasAttribute("name")) named.put(t.getAttribute("name"), t);
        }
        Map<Element, Typed> types = new LinkedHashMap<>();
        for (Element t : descendants(schema.getDocumentElement(), XS, "simpleType")) types.put(t, typed(t, named, dialect));
        Map<String, Typed> governed = new HashMap<>();
        for (String kind : new String[] {"element", "attribute"}) {
            for (Element decl : descendants(schema.getDocumentElement(), XS, kind)) {
                if (!decl.hasAttribute("name")) continue;
                Element type = decl.hasAttribute("type") ? named.get(local(decl.getAttribute("type"))) : null;
                if (type == null) {
                    List<Element> inner = children(decl, XS, "simpleType");
                    if (!inner.isEmpty()) type = inner.getFirst();
                }
                if (type == null) continue;
                Typed t = types.get(type);
                if (!t.steps().isEmpty()) governed.put(kind.charAt(0) + decl.getAttribute("name"), t);
            }
        }
        return governed;
    }

    /**
     * A simple type's patterns, one list of alternatives per derivation step, and the whitespace rule of the built-in
     * type it derives from. A value matches a step when one of its patterns matches.
     */
    private record Typed(List<List<Regex>> steps, String whiteSpace) {}

    private static Typed typed(Element type, Map<String, Element> named, Dialect dialect) throws RegexError {
        List<List<Regex>> steps = new ArrayList<>();
        String space = "collapse";
        Element at = type;
        for (int depth = 0; at != null && depth < 16; depth++) {
            List<Element> restrictions = children(at, XS, "restriction");
            if (restrictions.isEmpty()) break;
            Element r = restrictions.getFirst();
            List<Regex> step = new ArrayList<>();
            for (Element p : children(r, XS, "pattern")) step.add(Probe.literal(p.getAttribute("value"), "", dialect));
            if (!step.isEmpty()) steps.add(step);
            String base = r.getAttribute("base");
            Element next = named.get(local(base));
            if (next == null) {
                String builtin = local(base);
                space = builtin.equals("string") ? "preserve" : builtin.equals("normalizedString") ? "replace" : "collapse";
            }
            at = next;
        }
        return new Typed(steps, space);
    }

    /** The first value of the instance that some step of its patterns does not match, or null. */
    private static String firstFailing(Element e, Map<String, Typed> governed) {
        RegexRun run = Probe.run();
        Typed own = governed.get("e" + e.getLocalName());
        if (own != null && children(e, null, null).isEmpty()) {
            String v = space(e.getTextContent(), own.whiteSpace());
            if (!matches(own.steps(), v, run)) return v;
        }
        NamedNodeMap attrs = e.getAttributes();
        for (int i = 0; i < attrs.getLength(); i++) {
            Attr a = (Attr) attrs.item(i);
            if (a.getNamespaceURI() != null) continue;
            Typed t = governed.get("a" + a.getLocalName());
            if (t == null) continue;
            String v = space(a.getValue(), t.whiteSpace());
            if (!matches(t.steps(), v, run)) return v;
        }
        for (Element c : children(e, null, null)) {
            String f = firstFailing(c, governed);
            if (f != null) return f;
        }
        return null;
    }

    private static boolean matches(List<List<Regex>> steps, String value, RegexRun run) {
        for (List<Regex> step : steps) {
            boolean any = false;
            for (Regex r : step) any |= r.matches(value, run);
            if (!any) return false;
        }
        return true;
    }

    private static String space(String v, String rule) {
        if ("preserve".equals(rule)) return v;
        String replaced = v.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
        return "replace".equals(rule) ? replaced : replaced.trim().replaceAll(" +", " ");
    }

    /** The expectation for {@code version}: one given for it, else one given for no version; per Unicode, the newest. */
    private static String expected(Element test, String version) {
        String any = null;
        String unicode = null;
        String newest = "";
        for (Element x : children(test, TS, "expected")) {
            String v = x.getAttribute("version");
            if (v.equals(version)) return x.getAttribute("validity");
            if (v.isEmpty()) any = x.getAttribute("validity");
            if (v.startsWith("Unicode_") && v.compareTo(newest) > 0) {
                newest = v;
                unicode = x.getAttribute("validity");
            }
        }
        return unicode != null ? unicode : any;
    }

    private static String href(Element test, String child) {
        return children(test, TS, child).getFirst().getAttributeNS(XLINK, "href");
    }

    private static String local(String qname) {
        int i = qname.indexOf(':');
        return i < 0 ? qname : qname.substring(i + 1);
    }

    private static String quote(String v) {
        StringBuilder s = new StringBuilder("\"");
        v.codePoints().limit(60).forEach(c -> {
            if (c < 0x20 || c > 0x7E) s.append(String.format("&#x%X;", c));
            else s.appendCodePoint(c);
        });
        return s.append(v.codePointCount(0, v.length()) > 60 ? "...\"" : "\"").toString();
    }

    private static List<Element> children(Element e, String ns, String name) {
        List<Element> out = new ArrayList<>();
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element c && (name == null || name.equals(c.getLocalName()) && ns.equals(c.getNamespaceURI()))) {
                out.add(c);
            }
        }
        return out;
    }

    private static List<Element> descendants(Element e, String ns, String name) {
        List<Element> out = new ArrayList<>();
        NodeList all = e.getElementsByTagNameNS(ns, name);
        for (int i = 0; i < all.getLength(); i++) out.add((Element) all.item(i));
        return out;
    }

    private static DocumentBuilder builder() {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            return f.newDocumentBuilder();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
