package dev.rail8.xslt.oracle;

import net.sf.saxon.s9api.DocumentBuilder;
import net.sf.saxon.s9api.Processor;
import net.sf.saxon.s9api.QName;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.SaxonApiUncheckedException;
import net.sf.saxon.s9api.Serializer;
import net.sf.saxon.s9api.XPathCompiler;
import net.sf.saxon.s9api.XPathExecutable;
import net.sf.saxon.s9api.XPathSelector;
import net.sf.saxon.s9api.XdmArray;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmFunctionItem;
import net.sf.saxon.s9api.XdmItem;
import net.sf.saxon.s9api.XdmMap;
import net.sf.saxon.s9api.XdmNode;
import net.sf.saxon.s9api.XdmNodeKind;
import net.sf.saxon.s9api.XdmSequenceIterator;
import net.sf.saxon.s9api.XdmValue;
import net.sf.saxon.s9api.Xslt30Transformer;
import net.sf.saxon.value.DateTimeValue;

import javax.xml.transform.stream.StreamSource;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Saxon-HE as a side: an expression compiled with the engine's predeclared prefixes, run on the document with the
 * oracle's fixed current dateTime in UTC; a stylesheet compiled from its file and serialized as its output says.
 */
public final class SaxonSide implements Side {

    private final Processor processor = new Processor(false);

    @Override public String name() { return "saxon-he"; }

    @Override
    public Outcome xpath(String text, Map<String, String> namespaces, byte[] context) {
        try {
            return expression(text, namespaces, context);
        } catch (RuntimeException e) {
            return failed(e);
        }
    }

    @Override
    public Outcome xslt(Path principal, byte[] input) {
        try {
            return stylesheet(principal, input);
        } catch (RuntimeException e) {
            return failed(e);
        }
    }

    /** Saxon-HE failed inside, or raised an error with no code: there is no answer to compare with. */
    private static Outcome failed(RuntimeException e) {
        return new Outcome.Cannot("saxon-he failed with " + e.getClass().getName() + ": " + e.getMessage());
    }

    private Outcome expression(String text, Map<String, String> namespaces, byte[] context) {
        XdmNode doc;
        try {
            doc = parse(context);
        } catch (SaxonApiException e) {
            return new Outcome.Raised(Canon.INPUT);
        }
        XPathExecutable exec;
        try {
            XPathCompiler xc = processor.newXPathCompiler();
            xc.setWarningHandler(warning -> { }); // a warning changes no answer, and the fuzzer would print thousands
            xc.setLanguageVersion("3.1");
            Canon.PREDECLARED.forEach(xc::declareNamespace);
            // the prefix "" declares the default namespace for element and type names
            namespaces.forEach(xc::declareNamespace);
            exec = xc.compile(text);
        } catch (SaxonApiException e) {
            return new Outcome.Raised(code(e));
        }
        return run(exec, doc);
    }

    private static Outcome run(XPathExecutable exec, XdmNode doc) {
        String value = part(() -> {
            StringBuilder b = new StringBuilder();
            sequence(b, load(exec, doc).evaluate(), doc);
            return b.toString();
        });
        String truth = part(() -> {
            try {
                return String.valueOf(load(exec, doc).effectiveBooleanValue());
            } catch (SaxonApiException e) {
                // Saxon-HE 12.5 raises this error for a map with no code; XPath says FORG0006 for every function item
                XdmValue v = load(exec, doc).evaluate();
                if (e.getErrorCode() == null && v.size() == 1 && v.itemAt(0) instanceof XdmFunctionItem) {
                    throw new Coded(Canon.code(Canon.ERR, "FORG0006"));
                }
                throw e;
            }
        });
        String strings = part(() -> {
            List<String> out = new ArrayList<>();
            XdmSequenceIterator<XdmItem> it = load(exec, doc).iterator();
            while (out.size() <= Canon.STRINGS && it.hasNext()) {
                XdmItem i = it.next();
                if (i instanceof XdmFunctionItem) throw new Coded(Canon.code(Canon.ERR, "FOTY0014"));
                out.add(i.getStringValue());
            }
            return Canon.strings(out);
        });
        return Canon.outcome(value, truth, strings);
    }

    private Outcome stylesheet(Path principal, byte[] input) {
        XdmNode doc;
        try {
            doc = parse(input);
        } catch (SaxonApiException e) {
            return new Outcome.Raised(Canon.INPUT);
        }
        try {
            Xslt30Transformer t = processor.newXsltCompiler().compile(new StreamSource(principal.toFile())).load30();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Serializer s = t.newSerializer(out);
            t.setGlobalContextItem(doc);
            t.applyTemplates(doc, s);
            return new Outcome.Value(out.toString(StandardCharsets.UTF_8));
        } catch (SaxonApiException e) {
            return new Outcome.Raised(code(e));
        }
    }

    private XdmNode parse(byte[] xml) throws SaxonApiException {
        DocumentBuilder builder = processor.newDocumentBuilder();
        return builder.build(new StreamSource(new ByteArrayInputStream(xml)));
    }

    private static XPathSelector load(XPathExecutable exec, XdmNode doc) throws SaxonApiException {
        XPathSelector s = exec.load();
        s.setContextItem(doc);
        try {
            s.getUnderlyingXPathContext().getXPathContextObject().getController()
                    .setCurrentDateTime(DateTimeValue.fromOffsetDateTime(OffsetDateTime.ofInstant(Canon.NOW, ZoneOffset.UTC)));
        } catch (net.sf.saxon.trans.XPathException e) {
            throw new SaxonApiException(e);
        }
        return s;
    }

    /** A part of an expression's outcome: its text, or the code of the error it raised. */
    private static String part(Part p) {
        try {
            return p.text();
        } catch (SaxonApiException e) {
            return Canon.raised(code(e));
        } catch (SaxonApiUncheckedException e) {
            return Canon.raised(switch (e.getCause()) {
                case SaxonApiException x -> code(x);
                case net.sf.saxon.trans.XPathException x when x.getErrorCodeQName() != null ->
                        Canon.code(x.getErrorCodeQName().getURI(), x.getErrorCodeQName().getLocalPart());
                default -> throw new IllegalStateException("an error with no code");
            });
        } catch (net.sf.saxon.trans.UncheckedXPathException e) {
            var q = e.getXPathException().getErrorCodeQName();
            if (q == null) throw new IllegalStateException("an error with no code");
            return Canon.raised(Canon.code(q.getURI(), q.getLocalPart()));
        } catch (Coded e) {
            return Canon.raised(e.getMessage());
        }
    }

    private interface Part {
        String text() throws SaxonApiException;
    }

    /**
     * An error the oracle raises for Saxon-HE where it has none to give: a function item among the strings, which the
     * engine's contract makes FOTY0014, and the effective boolean value of a map, which Saxon-HE raises with no code.
     */
    private static final class Coded extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Coded(String code) { super(code, null, false, false); }
    }

    private static String code(SaxonApiException e) { return code(e.getErrorCode()); }

    /** The code of an error; an error Saxon-HE raised with none leaves no answer to compare, as a failure inside it. */
    private static String code(QName q) {
        if (q == null) throw new IllegalStateException("an error with no code");
        return Canon.code(q.getNamespaceUri().toString(), q.getLocalName());
    }

    /** The canonical form of {@code v}, nodes of the document {@code doc} placed in it. */
    static void sequence(StringBuilder b, XdmValue v, XdmNode doc) {
        b.append('(');
        boolean first = true;
        for (XdmItem i : v) {
            if (!first) b.append(", ");
            first = false;
            item(b, i, doc);
        }
        b.append(')');
    }

    private static void item(StringBuilder b, XdmItem i, XdmNode doc) {
        switch (i) {
            case XdmAtomicValue a -> Canon.atomic(b, a.getTypeName().getNamespaceUri().toString(), a.getTypeName().getLocalName(),
                    a.getStringValue());
            case XdmNode n -> node(b, n, doc);
            case XdmMap m -> {
                List<String> entries = new ArrayList<>();
                m.asMap().forEach((k, val) -> {
                    StringBuilder e = new StringBuilder();
                    item(e, k, doc);
                    e.append(": ");
                    sequence(e, val, doc);
                    entries.add(e.toString());
                });
                Canon.map(b, entries);
            }
            case XdmArray a -> {
                b.append('[');
                for (int k = 0; k < a.arrayLength(); k++) {
                    if (k > 0) b.append(", ");
                    sequence(b, a.get(k), doc);
                }
                b.append(']');
            }
            case XdmFunctionItem f -> Canon.function(b, f.getArity());
            default -> throw new IllegalStateException("an item of no kind the oracle knows: " + i.getClass());
        }
    }

    private static void node(StringBuilder b, XdmNode n, XdmNode doc) {
        XdmNode root = n.getRoot();
        List<String> steps = new ArrayList<>();
        for (XdmNode at = n; at.getParent() != null; at = at.getParent()) {
            XdmNodeKind kind = at.getNodeKind();
            if (kind == XdmNodeKind.ATTRIBUTE) steps.addFirst("@" + Canon.name(uri(at), at.getNodeName().getLocalName()));
            else if (kind == XdmNodeKind.NAMESPACE) {
                steps.addFirst("namespace::" + (at.getNodeName() == null ? "" : at.getNodeName().getLocalName()));
            } else {
                int position = 0;
                for (XdmNode c : at.getParent().children()) {
                    position++;
                    if (c.equals(at)) break;
                }
                steps.addFirst(Integer.toString(position));
            }
        }
        String kind = switch (n.getNodeKind()) {
            case DOCUMENT -> "document";
            case ELEMENT -> "element";
            case ATTRIBUTE -> "attribute";
            case TEXT -> "text";
            case COMMENT -> "comment";
            case PROCESSING_INSTRUCTION -> "processing-instruction";
            case NAMESPACE -> "namespace";
        };
        String name = n.getNodeName() == null ? "" : Canon.name(uri(n), n.getNodeName().getLocalName());
        Canon.node(b, kind, name, root.equals(doc), root.getNodeKind() == XdmNodeKind.DOCUMENT, steps);
    }

    private static String uri(XdmNode n) {
        return n.getNodeKind() == XdmNodeKind.PROCESSING_INSTRUCTION || n.getNodeKind() == XdmNodeKind.NAMESPACE
                ? "" : n.getNodeName().getNamespaceUri().toString();
    }
}
