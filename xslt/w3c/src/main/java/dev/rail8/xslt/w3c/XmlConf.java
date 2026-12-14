package dev.rail8.xslt.w3c;

import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xml.ByteSource;
import dev.rail8.xslt.xml.InputLimits;
import dev.rail8.xslt.xml.Meter;
import dev.rail8.xslt.xml.ParseEnv;
import dev.rail8.xslt.xml.ParseError;
import dev.rail8.xslt.xml.Shape;
import dev.rail8.xslt.xml.Xml;
import dev.rail8.xslt.xml.XmlRuntime;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Runs the engine's XML parser over the W3C XML Conformance Test Suite and writes the report as {@link Runner} does.
 *
 * <pre>
 *   XmlConf &lt;suite root, the directory holding xmlconf/&gt; &lt;report.tsv&gt;
 * </pre>
 *
 * Each case falls in one group. <b>Must hold</b>: a case without external entities, of an edition that includes the fifth,
 * of type {@code not-wf}, {@code valid} or {@code invalid}, and namespace-aware: a {@code not-wf} case passes when the
 * engine rejects it with a {@link ParseError} of kind input; a {@code valid} or {@code invalid} case when the engine accepts
 * it and, where the reference parser accepts it too, both report the same events. <b>Follows the reference</b>: every other
 * case of the fifth edition passes when the engine and the reference parser agree, on rejecting or on the events. A case
 * of earlier editions only is not run.
 *
 * <p>Where the Recommendation, or a row of {@code DEVIATIONS.md}, decides a case otherwise than the reference parser does,
 * {@link #DECIDED} names the engine's expected result and the clause that decides it; the reference's result is then not compared.
 */
public final class XmlConf {

    /** The groups. */
    enum Group { MUST_HOLD, FOLLOWS_REFERENCE, NOT_RUN }

    /** One case of the catalog. */
    record Case(String id, String type, Group group, Path file, String why) { }

    /** The result a case of {@link #DECIDED} expects from the engine. */
    enum Expect { ACCEPT, REJECT }

    /** A case decided by a clause rather than by the reference parser. */
    record Decided(Expect expect, String clause) { }

    /** The cases decided by a clause, by case id. */
    static final Map<String, Decided> DECIDED = Map.of(
            "eduni/rmt-056", new Decided(Expect.REJECT,
                    "XML 1.1 section 2.11: NEL inside the XML declaration is a fatal error"),
            "eduni/rmt-057", new Decided(Expect.REJECT,
                    "XML 1.1 section 2.11: LSEP inside the XML declaration is a fatal error"),
            "ibm/ibm-1-1-valid-P05-ibm05v02.xml", new Decided(Expect.REJECT,
                    "Namespaces in XML section 7: a PI target holds no colon"),
            "ibm/ibm-1-1-valid-P05-ibm05v05.xml", new Decided(Expect.REJECT,
                    "Namespaces in XML section 7: a PI target holds no colon"),
            "xmltest/valid-sa-012", new Decided(Expect.REJECT,
                    "Namespaces in XML section 7: an attribute name is a QName, and ':' is none"),
            "xmltest/valid-sa-068", new Decided(Expect.ACCEPT,
                    "XML section 2.11 and appendix D: a character reference in an entity's literal gives its character, "
                            + "and the replacement text is not normalized again; the reference turns that CR into LF"),
            "sun/empty", new Decided(Expect.ACCEPT,
                    "XML section 2.10: white space in element content is passed on; a run that holds a CDATA section is kept "
                            + "whole, where the reference drops the part its own split puts outside the section"),
            "eduni/rmt-e3e-13", new Decided(Expect.REJECT,
                    "DEVIATIONS.md, undeclared entities: a reference to an undeclared entity is an error"),
            "sun/not-sa03", new Decided(Expect.REJECT,
                    "DEVIATIONS.md, undeclared entities: a reference to an undeclared entity is an error"));

    private XmlConf() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("usage: XmlConf <suite root> <report.tsv>");
            System.exit(2);
        }
        XmlEvents.liftLimits();
        List<Case> cases = cases(Path.of(args[0]));
        List<Runner.Line> lines = new ArrayList<>();
        XmlRuntime rt = XmlRuntime.create();
        XmlRuntime small = new XmlRuntime(1L, 2L, 16);
        for (Case c : cases) lines.add(verdict(c, rt, small));
        lines.sort((a, b) -> a.id().compareTo(b.id()));
        Runner.write(Path.of(args[1]), "rail8-xml", Suite.XMLCONF, lines);
        System.out.printf("rail8-xml on xmlconf: %s; report %s%n", Runner.totals(lines), args[1]);
    }

    /** The cases of {@code root/xmlconf/xmlconf.xml}, in catalog order. */
    static List<Case> cases(Path root) throws Exception {
        Path catalog = root.resolve("xmlconf").resolve("xmlconf.xml");
        DocumentBuilderFactory f = DocumentBuilderFactory.newDefaultInstance();
        f.setNamespaceAware(true);
        f.setExpandEntityReferences(true);
        Document d = f.newDocumentBuilder().parse(catalog.toFile());
        NodeList tests = d.getElementsByTagName("TEST");
        List<Case> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        Path base = root.resolve("xmlconf").toAbsolutePath().normalize();
        for (int i = 0; i < tests.getLength(); i++) {
            Element t = (Element) tests.item(i);
            URI at = new URI(t.getBaseURI()).resolve(t.getAttribute("URI"));
            Path file = Path.of(at).normalize();
            String rel = base.relativize(file).toString().replace(File.separatorChar, '/');
            String set = rel.contains("/") ? rel.substring(0, rel.indexOf('/')) : "xmlconf";
            String id = set + "/" + t.getAttribute("ID");
            for (int k = 2; !ids.add(id); k++) id = set + "/" + t.getAttribute("ID") + "#" + k;
            String type = t.getAttribute("TYPE");
            String entities = t.getAttribute("ENTITIES").isEmpty() ? "none" : t.getAttribute("ENTITIES");
            String edition = t.getAttribute("EDITION");
            String namespace = t.getAttribute("NAMESPACE");
            Group g;
            String why;
            if (!edition.isEmpty() && !List.of(edition.trim().split("\\s+")).contains("5")) {
                g = Group.NOT_RUN;
                why = "editions " + edition + " only";
            } else if (entities.equals("none") && !namespace.equals("no")
                    && (type.equals("not-wf") || type.equals("valid") || type.equals("invalid"))) {
                g = Group.MUST_HOLD;
                why = "must hold";
            } else {
                g = Group.FOLLOWS_REFERENCE;
                why = "type " + type + ", entities " + entities + (namespace.equals("no") ? ", namespace no" : "");
            }
            out.add(new Case(id, type, g, file, why));
        }
        return out;
    }

    /** The limits of a conformance run: the engine's defaults under a 1 GiB body. */
    static ParseEnv env(XmlRuntime rt) {
        AtomicLong held = new AtomicLong();
        Meter m = new Meter() {
            @Override
            public void charge(long bytes) { held.addAndGet(bytes); }

            @Override
            public void release(long bytes) { held.addAndGet(-bytes); }
        };
        return new ParseEnv(rt, InputLimits.defaults(1L << 30, 1L << 30), m, () -> { });
    }

    /** The engine's tree of {@code bytes}, or its error. */
    static Object engine(byte[] bytes, String systemId, XmlRuntime rt) {
        return engine(new ByteSource(() -> new ByteArrayInputStream(bytes), bytes.length, systemId), systemId, rt);
    }

    private static Object engine(ByteSource src, String systemId, XmlRuntime rt) {
        try {
            return Xml.parse(src, Shape.DOCUMENT, env(rt));
        } catch (ParseError e) {
            return e;
        }
    }

    private static final int[] CHUNKS = {1, 2, 3, 5, 7, 16, 4096};

    /** A source that hands out at most {@code chunk} bytes per read. */
    static ByteSource chunked(byte[] b, int chunk) {
        return new ByteSource(() -> new ByteArrayInputStream(b) {
            @Override
            public synchronized int read(byte[] dst, int off, int len) {
                return super.read(dst, off, Math.min(len, chunk));
            }
        }, b.length, "urn:chunked");
    }

    /** A parse's outcome for comparing pieces: the events with every node's kind byte and attribute's flags, or the error. */
    private static String pieceOutcome(Object result) {
        if (result instanceof ParseError e) return e.reason() + " " + e.rule() + " at " + e.offset();
        Tree t = (Tree) result;
        StringBuilder b = new StringBuilder(XmlEvents.of(t));
        for (int n = 0; n < t.nodes; n++) b.append(t.kind[n]).append(',');
        b.append('\n');
        for (int a = 0; a < t.attributes; a++) b.append(t.attrFlags[a]).append(',');
        return b.toString();
    }

    /**
     * The case's verdict. Every case the engine reads is also read in chunks of 1, 2, 3, 5, 7, 16 and 4 096 bytes on
     * {@code small}, a runtime whose window starts at 16 bytes: it must give the same tree, or the same error at the same
     * offset.
     */
    static Runner.Line verdict(Case c, XmlRuntime rt, XmlRuntime small) {
        if (c.group() == Group.NOT_RUN) return new Runner.Line(c.id(), Verdict.NOT_APPLICABLE, c.why());
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(c.file());
        } catch (IOException e) {
            return new Runner.Line(c.id(), Verdict.NOT_RUN, "the case's file cannot be read: " + e.getMessage());
        }
        Object mine;
        try {
            mine = engine(bytes, c.file().toUri().toString(), rt);
        } catch (RuntimeException | StackOverflowError e) {
            return new Runner.Line(c.id(), Verdict.FAIL, "the engine threw " + Verdicts.oneLine(e.toString()));
        }
        String ref;
        String refError = null;
        try {
            ref = XmlEvents.reference(bytes, c.file().toUri().toString());
        } catch (Exception e) {
            ref = null;
            refError = Verdicts.oneLine(e.getMessage() == null ? e.toString() : e.getMessage());
        }
        String engineSays = mine instanceof ParseError e ? e.reason() + " " + e.rule() + " at " + e.offset() : "accepted";
        String whole = pieceOutcome(mine);
        for (int chunk : CHUNKS) {
            String part;
            try {
                part = pieceOutcome(engine(chunked(bytes, chunk), c.file().toUri().toString(), small));
            } catch (RuntimeException | StackOverflowError e) {
                return new Runner.Line(c.id(), Verdict.FAIL, "in chunks of " + chunk + " the engine threw " + Verdicts.oneLine(e.toString()));
            }
            if (!part.equals(whole)) {
                return new Runner.Line(c.id(), Verdict.FAIL, "in chunks of " + chunk + ": " + firstDifference(part, whole));
            }
        }
        if (mine instanceof ParseError e && (e.reason() == ParseError.Reason.TREE || e.reason() == ParseError.Reason.TOKEN)) {
            return new Runner.Line(c.id(), Verdict.FAIL, "a limit ended the parse: " + engineSays);
        }
        Decided d = DECIDED.get(c.id());
        if (d != null) {
            boolean rejected = mine instanceof ParseError;
            return rejected == (d.expect() == Expect.REJECT)
                    ? new Runner.Line(c.id(), Verdict.PASS, engineSays + " by " + d.clause())
                    : new Runner.Line(c.id(), Verdict.FAIL, engineSays + " where " + d.clause());
        }
        if (c.group() == Group.MUST_HOLD) {
            if (c.type().equals("not-wf")) {
                return mine instanceof ParseError
                        ? new Runner.Line(c.id(), Verdict.PASS, engineSays)
                        : new Runner.Line(c.id(), Verdict.FAIL, "accepted a document that is not well-formed");
            }
            if (mine instanceof ParseError) return new Runner.Line(c.id(), Verdict.FAIL, "rejected: " + engineSays);
            if (ref == null) return new Runner.Line(c.id(), Verdict.PASS, "accepted; the reference rejects it: " + refError);
            String ours = XmlEvents.of((Tree) mine);
            return ours.equals(ref)
                    ? new Runner.Line(c.id(), Verdict.PASS, "accepted, events equal")
                    : new Runner.Line(c.id(), Verdict.FAIL, "events differ: " + firstDifference(ours, ref));
        }
        if (mine instanceof ParseError) {
            return ref == null
                    ? new Runner.Line(c.id(), Verdict.PASS, "both reject: " + engineSays)
                    : new Runner.Line(c.id(), Verdict.FAIL, "rejected where the reference accepts: " + engineSays);
        }
        if (ref == null) return new Runner.Line(c.id(), Verdict.FAIL, "accepted where the reference rejects: " + refError);
        String ours = XmlEvents.of((Tree) mine);
        return ours.equals(ref)
                ? new Runner.Line(c.id(), Verdict.PASS, "both accept, events equal")
                : new Runner.Line(c.id(), Verdict.FAIL, "events differ: " + firstDifference(ours, ref));
    }

    /** The first line where two event texts differ, with both versions. */
    static String firstDifference(String ours, String ref) {
        String[] a = ours.split("\n", -1);
        String[] b = ref.split("\n", -1);
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            String x = i < a.length ? a[i] : "(end)";
            String y = i < b.length ? b[i] : "(end)";
            if (!x.equals(y)) return "line " + (i + 1) + ": engine [" + clip(x) + "] reference [" + clip(y) + "]";
        }
        return "none";
    }

    private static String clip(String s) { return s.length() > 120 ? s.substring(0, 120) + "..." : s; }
}
