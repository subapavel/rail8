package dev.rail8.xslt.w3c;

import dev.rail8.xslt.tree.Tree;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Map;

import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;
import org.xml.sax.ext.Attributes2;
import org.xml.sax.ext.DefaultHandler2;

/**
 * One document's events as text, from the engine's tree and from the reference parser, for comparing the two: elements
 * with their expanded name and prefix, attributes with value and whether they were defaulted, text joined per node,
 * comments and PIs, one per line. Whitespace the reference reports as ignorable is left out, as the engine leaves it out.
 *
 * <p>The reference parser is the JDK's SAX parser set up as the XSLT step sets it up (namespace-aware, nothing external
 * loaded, every external entity refused, a skipped entity an error) with the JDK's own processing limits lifted.
 */
public final class XmlEvents {

    /** The features the step's reader keeps fixed. */
    private static final Map<String, Boolean> FEATURES = Map.of(
            "http://apache.org/xml/features/nonvalidating/load-external-dtd", false,
            "http://xml.org/sax/features/external-general-entities", false,
            "http://xml.org/sax/features/external-parameter-entities", false,
            "http://xml.org/sax/features/use-entity-resolver2", false,
            "http://xml.org/sax/features/resolve-dtd-uris", false,
            "http://apache.org/xml/features/allow-java-encodings", false);

    /** The JDK's processing limits, lifted: the engine's own limits are what is tested. */
    private static final String[] LIMITS = {"jdk.xml.entityExpansionLimit", "jdk.xml.totalEntitySizeLimit",
        "jdk.xml.maxGeneralEntitySizeLimit", "jdk.xml.maxParameterEntitySizeLimit", "jdk.xml.elementAttributeLimit",
        "jdk.xml.maxElementDepth", "jdk.xml.maxXMLNameLimit", "jdk.xml.entityReplacementLimit", "jdk.xml.maxOccurLimit"};

    private XmlEvents() { }

    /** The events of an engine's tree. */
    public static String of(Tree t) {
        StringBuilder out = new StringBuilder();
        int[] open = new int[t.nodes + 1];
        int top = 0;
        for (int n = 1; n < t.nodes; n++) {
            while (top > 0 && t.end[open[top - 1]] <= n) {
                out.append("E\n");
                top--;
            }
            switch (t.kindOf(n)) {
                case Tree.ELEMENT -> {
                    out.append("S {").append(t.uri(t.name[n])).append('}').append(t.local(t.name[n])).append(' ')
                            .append(t.prefixOf(n)).append('\n');
                    for (int a = t.data[n]; a >= 0 && a < t.attributes && t.attrOwner[a] == n; a++) {
                        int w = t.attrName[a];
                        out.append("  A {").append(t.uri(w)).append('}').append(t.local(w)).append(' ')
                                .append(t.prefixOf(Tree.ATTRIBUTE | a)).append((t.attrFlags[a] & Tree.A_DEFAULTED) != 0 ? " d " : " s ")
                                .append(escape(t.value(Tree.ATTRIBUTE | a))).append('\n');
                    }
                    open[top++] = n;
                }
                case Tree.TEXT -> out.append("T ").append(escape(t.value(n))).append('\n');
                case Tree.COMMENT -> out.append("C ").append(escape(t.value(n))).append('\n');
                case Tree.PI -> out.append("P ").append(t.local(t.name[n])).append(' ').append(escape(t.value(n))).append('\n');
                default -> throw new IllegalStateException("a document node inside the tree");
            }
        }
        while (top-- > 0) out.append("E\n");
        return out.toString();
    }

    /** The events the reference parser reports for {@code doc}; throws when it rejects it. */
    public static String reference(byte[] doc, String systemId) throws SAXException, IOException {
        liftLimits();
        XMLReader r;
        try {
            SAXParserFactory f = SAXParserFactory.newDefaultInstance();
            f.setNamespaceAware(true);
            r = f.newSAXParser().getXMLReader();
        } catch (ParserConfigurationException e) {
            throw new IllegalStateException(e);
        }
        for (Map.Entry<String, Boolean> e : FEATURES.entrySet()) r.setFeature(e.getKey(), e.getValue());
        Handler h = new Handler();
        r.setContentHandler(h);
        r.setErrorHandler(h);
        r.setProperty("http://xml.org/sax/properties/lexical-handler", h);
        r.setEntityResolver((publicId, sys) -> {
            throw new SAXException("an external entity or DTD is not read");
        });
        InputSource in = new InputSource(new ByteArrayInputStream(doc));
        in.setSystemId(systemId);
        r.parse(in);
        return h.out.toString();
    }

    /** Lifts the JDK's processing limits in this JVM, before its first parser is made. */
    public static void liftLimits() {
        for (String l : LIMITS) System.setProperty(l, "0");
    }

    /** A value on one line: backslash, line ends, tabs and other controls escaped. */
    static String escape(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') b.append("\\\\");
            else if (c < 0x20 || c == 0x7F || c >= 0x80 && c <= 0x9F || c == 0x2028) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.toString();
    }

    private static final class Handler extends DefaultHandler2 {
        final StringBuilder out = new StringBuilder();
        private final StringBuilder text = new StringBuilder();
        private boolean inDtd;

        private void flush() {
            if (!text.isEmpty()) {
                out.append("T ").append(escape(text.toString())).append('\n');
                text.setLength(0);
            }
        }

        private static String prefix(String qName) {
            int c = qName.indexOf(':');
            return c < 0 ? "" : qName.substring(0, c);
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes atts) {
            flush();
            out.append("S {").append(uri).append('}').append(localName).append(' ').append(prefix(qName)).append('\n');
            Attributes2 a2 = (Attributes2) atts;
            for (int i = 0; i < atts.getLength(); i++) {
                out.append("  A {").append(atts.getURI(i)).append('}').append(atts.getLocalName(i)).append(' ')
                        .append(prefix(atts.getQName(i))).append(a2.isSpecified(i) ? " s " : " d ")
                        .append(escape(atts.getValue(i))).append('\n');
            }
        }

        @Override
        public void endElement(String uri, String localName, String qName) {
            flush();
            out.append("E\n");
        }

        @Override
        public void characters(char[] ch, int start, int length) { text.append(ch, start, length); }

        @Override
        public void ignorableWhitespace(char[] ch, int start, int length) { }

        @Override
        public void comment(char[] ch, int start, int length) {
            if (inDtd) return;
            flush();
            out.append("C ").append(escape(new String(ch, start, length))).append('\n');
        }

        @Override
        public void processingInstruction(String target, String data) {
            if (inDtd) return;
            flush();
            out.append("P ").append(target).append(' ').append(escape(data)).append('\n');
        }

        @Override
        public void startDTD(String name, String publicId, String systemId) { inDtd = true; }

        @Override
        public void endDTD() { inDtd = false; }

        @Override
        public void skippedEntity(String name) throws SAXException {
            throw new SAXException("the entity '" + name + "' is external or not declared in the document, and is not read");
        }

        @Override
        public void endDocument() { flush(); }

        @Override
        public void error(org.xml.sax.SAXParseException e) { }

        @Override
        public void fatalError(org.xml.sax.SAXParseException e) throws SAXException { throw e; }
    }
}
