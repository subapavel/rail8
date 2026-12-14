package dev.rail8.xslt.w3c;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * One W3C suite's catalog, read from its root: its test sets in catalog order and, in each, its test cases in file order.
 * QT3 and XSLT 3.0 share one shape: a {@code catalog.xml} of {@code test-set} elements naming their files, and
 * environments declared in the catalog or in a test set. Elements are matched by local name, so their catalog namespaces
 * read alike. The XSD suite's {@code suite.xml} names {@code testSet} files of {@code testGroup}s; each {@code schemaTest}
 * and {@code instanceTest} in a group is a case named {@code group/test}.
 */
public final class Catalog {

    /** A test case of the catalog: {@code set/name} is its id. */
    public record Case(Suite suite, String set, String name, Element element, Element setElement, Path setFile, Catalog catalog) {
        public String id() { return set + "/" + name; }
    }

    /** An environment and the file it was declared in, against which its {@code file} attributes resolve. */
    public record Environment(Element element, Path declaredIn) {
        public Path resolve(String file) { return declaredIn.resolveSibling(file).normalize(); }
    }

    private final Suite suite;
    private final Path root;
    private final Map<String, Environment> environments = new LinkedHashMap<>();
    private final List<Case> cases = new ArrayList<>();

    private Catalog(Suite suite, Path root) {
        this.suite = suite;
        this.root = root;
    }

    /** Reads the catalog of {@code suite} under {@code root} and every test set it names. */
    public static Catalog read(Suite suite, Path root) {
        Catalog c = new Catalog(suite, root);
        if (suite == Suite.XSD) return readXsd(c, root);
        Path catalogFile = root.resolve("catalog.xml");
        Element top = parse(catalogFile).getDocumentElement();
        for (Element e : children(top, "environment")) c.environments.put(e.getAttribute("name"), new Environment(e, catalogFile));
        for (Element ref : children(top, "test-set")) {
            Path setFile = root.resolve(ref.getAttribute("file")).normalize();
            Element set = parse(setFile).getDocumentElement();
            String setName = set.getAttribute("name").isEmpty() ? ref.getAttribute("name") : set.getAttribute("name");
            for (Element tc : children(set, "test-case")) c.cases.add(new Case(suite, setName, tc.getAttribute("name"), tc, set, setFile, c));
        }
        return c;
    }

    private static final String XLINK = "http://www.w3.org/1999/xlink";

    private static Catalog readXsd(Catalog c, Path root) {
        Element top = parse(root.resolve("suite.xml")).getDocumentElement();
        for (Element ref : children(top, "testSetRef")) {
            Path setFile = root.resolve(ref.getAttributeNS(XLINK, "href")).normalize();
            Element set = parse(setFile).getDocumentElement();
            for (Element group : children(set, "testGroup")) {
                for (Element test : children(group)) {
                    if (!test.getLocalName().equals("schemaTest") && !test.getLocalName().equals("instanceTest")) continue;
                    String name = group.getAttribute("name") + "/" + test.getAttribute("name");
                    c.cases.add(new Case(Suite.XSD, set.getAttribute("name"), name, test, set, setFile, c));
                }
            }
        }
        return c;
    }

    /** The files an XSD test's {@code schemaDocument} or {@code instanceDocument} children name, resolved. */
    public static List<Path> documents(Element test, Path setFile) {
        List<Path> out = new ArrayList<>();
        for (Element d : children(test)) {
            if (d.getLocalName().endsWith("Document")) out.add(setFile.resolveSibling(d.getAttributeNS(XLINK, "href")).normalize());
        }
        return out;
    }

    public Suite suite() { return suite; }

    public Path root() { return root; }

    public List<Case> cases() { return cases; }

    /**
     * The case's environment: the one it declares inline, or the one it names, looked up in its test set and then in the
     * catalog; empty when it has none.
     */
    public Optional<Environment> environment(Case c) {
        Optional<Element> declared = child(c.element(), "environment");
        if (declared.isEmpty()) return Optional.empty();
        Element e = declared.get();
        if (!e.hasAttribute("ref")) return Optional.of(new Environment(e, c.setFile()));
        String ref = e.getAttribute("ref");
        for (Element inSet : children(c.setElement(), "environment")) {
            if (inSet.getAttribute("name").equals(ref)) return Optional.of(new Environment(inSet, c.setFile()));
        }
        Environment global = environments.get(ref);
        if (global == null) throw new IllegalStateException(c.id() + ": environment " + ref + " is not declared");
        return Optional.of(global);
    }

    /** The element children of {@code parent} with the local name {@code name}. */
    public static List<Element> children(Element parent, String name) {
        List<Element> out = new ArrayList<>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && name.equals(e.getLocalName())) out.add(e);
        }
        return out;
    }

    /** Every element child of {@code parent}. */
    public static List<Element> children(Element parent) {
        List<Element> out = new ArrayList<>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e) out.add(e);
        }
        return out;
    }

    /** The first element child of {@code parent} with the local name {@code name}. */
    public static Optional<Element> child(Element parent, String name) {
        List<Element> all = children(parent, name);
        return all.isEmpty() ? Optional.empty() : Optional.of(all.getFirst());
    }

    /** The namespace bindings in scope on {@code e}, the default namespace under the prefix "". */
    public static Map<String, String> namespaces(Element e) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Node n = e; n instanceof Element el; n = n.getParentNode()) {
            var attributes = el.getAttributes();
            for (int i = 0; i < attributes.getLength(); i++) {
                Node a = attributes.item(i);
                if (!XMLConstants.XMLNS_ATTRIBUTE_NS_URI.equals(a.getNamespaceURI())) continue;
                String prefix = XMLConstants.XMLNS_ATTRIBUTE.equals(a.getNodeName()) ? "" : a.getLocalName();
                out.putIfAbsent(prefix, a.getNodeValue());
            }
        }
        return out;
    }

    private static Document parse(Path file) {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setExpandEntityReferences(true);
            // The runner reads one catalog from many threads. A deferred DOM builds its nodes on first read, which is not
            // safe across threads; a fully built DOM read through sibling links and attribute lookups is.
            f.setFeature("http://apache.org/xml/features/dom/defer-node-expansion", false);
            DocumentBuilder b = f.newDocumentBuilder();
            return b.parse(file.toFile());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (ParserConfigurationException | SAXException e) {
            throw new IllegalStateException(file + ": " + e.getMessage(), e);
        }
    }
}
