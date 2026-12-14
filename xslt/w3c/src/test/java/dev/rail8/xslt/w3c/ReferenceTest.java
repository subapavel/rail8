package dev.rail8.xslt.w3c;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xml.ParseError;
import dev.rail8.xslt.xml.Rule;
import dev.rail8.xslt.xml.XmlRuntime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The engine's parser against the reference, the JDK's SAX parser configured as the platform's XML step configures it:
 * where both accept a document, they report the same events. Run over the engine's rule corpus and over generated
 * documents and their mutations, where both must also agree on accepting.
 */
class ReferenceTest {

    private static final XmlRuntime RT = new XmlRuntime(7L, 11L);

    /** A version 1.x other than 1.0 and 1.1, which XML 1.0 Fifth Edition section 2.8 reads as 1.0 and the JDK rejects. */
    private static final Pattern FIFTH_EDITION_VERSION =
            Pattern.compile("<\\?xml\\s+version\\s*=\\s*(['\"])1\\.(?!0\\1|1\\1)[0-9]+\\1");

    @BeforeAll
    static void lift() { XmlEvents.liftLimits(); }

    /** An accepted case of the corpus, its document and whether the Recommendation decides it otherwise than the JDK. */
    record Accepted(String title, byte[] doc, boolean fragment, boolean differs) {

        @Override
        public String toString() { return title; }
    }

    /** The accepted cases of the engine's rule corpus, read from the engine module's test resources. */
    static List<Accepted> corpus() throws IOException {
        Path file = Path.of(System.getProperty("xslt.root"), "engine/src/test/resources/dev/rail8/xslt/xml/rules.txt");
        String[] lines = Files.readString(file).split("\n", -1);
        List<Accepted> out = new ArrayList<>();
        int i = 0;
        while (i < lines.length && !lines[i].startsWith("=== ")) i++;
        while (i < lines.length) {
            String title = lines[i++].substring(4);
            List<String> doc = new ArrayList<>();
            while (!lines[i].startsWith("--- ")) doc.add(lines[i++]);
            boolean accepted = lines[i].equals("--- events");
            while (++i < lines.length && !lines[i].startsWith("=== ")) { }
            if (accepted && !title.contains("[fragment]")) {
                out.add(new Accepted(title, unescape(String.join("\n", doc)).getBytes(StandardCharsets.UTF_8), false,
                        title.contains("[jdk-differs: ")));
            }
        }
        return out;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("corpus")
    void an_accepted_case_of_the_corpus_reports_the_references_events(Accepted c) throws Exception {
        Object mine = XmlConf.engine(c.doc(), "urn:test", RT);
        assertThat(mine).isInstanceOf(Tree.class);
        if (!c.differs()) {
            assertThat(XmlEvents.of((Tree) mine)).isEqualTo(XmlEvents.reference(c.doc(), "urn:test"));
            return;
        }
        String ref;
        try {
            ref = XmlEvents.reference(c.doc(), "urn:test");
        } catch (Exception e) {
            return;
        }
        assertThat(XmlEvents.of((Tree) mine)).as("a case tagged as differing from the JDK").isNotEqualTo(ref);
    }

    @Test
    void generated_documents_and_their_mutations_read_as_the_reference_reads_them() {
        Random r = new Random(20261214L);
        List<String> disagreements = new ArrayList<>();
        int accepted = 0;
        int rejected = 0;
        for (int n = 0; n < 3000; n++) {
            byte[] doc = new Generator(r).document().getBytes(StandardCharsets.UTF_8);
            Boolean both = agree(doc, disagreements);
            assertThat(both).as("a generated document both parsers accept: %s", disagreements).isTrue();
            accepted++;
            for (int m = 0; m < 4; m++) {
                both = agree(mutate(doc, r), disagreements);
                if (both == null) continue;
                if (both) accepted++; else rejected++;
            }
        }
        assertThat(disagreements).isEmpty();
        assertThat(rejected).as("mutations rejected by both").isGreaterThan(1000);
        assertThat(accepted).as("documents accepted by both").isGreaterThan(3000);
    }

    /**
     * True when both accept with equal events, false when both reject or the Recommendation decides the case against the
     * JDK; null, with the disagreement recorded, when they disagree otherwise.
     */
    private static Boolean agree(byte[] doc, List<String> disagreements) {
        String text = new String(doc, StandardCharsets.UTF_8);
        Object mine = XmlConf.engine(doc, "urn:test", RT);
        String ref;
        try {
            ref = XmlEvents.reference(doc, "urn:test");
        } catch (Exception e) {
            if (mine instanceof ParseError) return false;
            if (FIFTH_EDITION_VERSION.matcher(text).lookingAt()) return false;
            disagreements.add("the engine accepts, the reference rejects (" + e.getMessage() + "):\n" + text);
            return null;
        }
        if (mine instanceof ParseError e) {
            if (decided(text, e)) return false;
            disagreements.add("the engine rejects (" + e.getMessage() + "), the reference accepts:\n" + text);
            return null;
        }
        String ours = XmlEvents.of((Tree) mine);
        if (ours.equals(ref)) return true;
        disagreements.add("events differ, " + XmlConf.firstDifference(ours, ref) + ":\n" + text);
        return null;
    }

    /** Whether the Recommendations reject a document the JDK accepts, for the reason the engine gives. */
    static boolean decided(String text, ParseError e) {
        // Namespaces in XML section 7: a name that is not a QName, such as ":b".
        if (e.rule() == Rule.QNAME) return true;
        // XML section 3.3, production [53]: an attribute definition starts with white space, also after a default.
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        int at = (int) e.offset();
        return e.rule() == Rule.ATTLIST_DECL && at > 0 && at < b.length && Character.isLetter(b[at])
                && !Character.isWhitespace(b[at - 1]);
    }

    /** One small change: a byte deleted, doubled, swapped with the next, or one of the markup bytes inserted. */
    static byte[] mutate(byte[] doc, Random r) {
        int at = r.nextInt(doc.length);
        byte[] marks = "<>&;\"'/=! ]?-#x".getBytes(StandardCharsets.US_ASCII);
        return switch (r.nextInt(4)) {
            case 0 -> splice(doc, at, 1, new byte[0]);
            case 1 -> splice(doc, at, 0, new byte[] {doc[at]});
            case 2 -> at + 1 < doc.length ? splice(doc, at, 2, new byte[] {doc[at + 1], doc[at]}) : doc;
            default -> splice(doc, at, 0, new byte[] {marks[r.nextInt(marks.length)]});
        };
    }

    private static byte[] splice(byte[] b, int at, int remove, byte[] insert) {
        byte[] out = new byte[b.length - remove + insert.length];
        System.arraycopy(b, 0, out, 0, at);
        System.arraycopy(insert, 0, out, at, insert.length);
        System.arraycopy(b, at + remove, out, at + insert.length, b.length - at - remove);
        return out;
    }

    /**
     * Random well-formed documents: an optional internal subset with internal entities and attribute defaults, then
     * elements with and without prefixes, attributes, namespace declarations, text with character and entity references,
     * CDATA sections, comments and PIs. Names are ASCII, so both editions of XML name the same characters.
     */
    static final class Generator {
        private static final String[] LOCALS = {"a", "b", "c", "item", "x-y", "z.1", "_u"};
        private static final String[] PREFIXES = {"p", "q", "ns1"};
        private static final String[] TEXTS = {"x", " ", "hello world", "\n", "\t", "a\r\nb", "é中😀", "1 > 0",
            "]]", "&amp;", "&lt;", "&#65;", "&#x1F600;", "&#13;", "&#10;", "&e1;", "&e2;", "&e3;"};
        private final Random r;
        private final StringBuilder out = new StringBuilder();
        private final List<String> bound = new ArrayList<>();
        private boolean subset;

        Generator(Random r) { this.r = r; }

        String document() {
            if (r.nextBoolean()) out.append("<?xml version=\"1.0\"").append(r.nextBoolean() ? " encoding=\"UTF-8\"" : "")
                    .append(r.nextBoolean() ? " standalone=\"yes\"" : "").append("?>").append(r.nextBoolean() ? "\n" : "");
            misc();
            subset = r.nextBoolean();
            if (subset) {
                out.append("<!DOCTYPE a [\n<!ENTITY e1 \"one\">\n<!ENTITY e2 \"<b q='1'>t&#38;amp;</b>\">\n")
                        .append("<!ENTITY e3 \"x&e1;y\">\n<!ATTLIST a d CDATA \"dv\" n NMTOKENS \" m  n \">\n")
                        .append("<!ATTLIST b q CDATA #IMPLIED k ID #IMPLIED>\n<!ELEMENT c (#PCDATA|a|b)*>\n<!-- in -->\n<?pi in?>\n]>");
            }
            misc();
            element(0);
            misc();
            return out.toString();
        }

        private void misc() {
            int k = r.nextInt(3);
            for (int i = 0; i < k; i++) {
                switch (r.nextInt(3)) {
                    case 0 -> out.append("<!--").append(r.nextBoolean() ? " c " : "c-d").append("-->");
                    case 1 -> out.append("<?t").append(r.nextInt(3)).append(r.nextBoolean() ? " data ?" : "").append("?>");
                    default -> out.append(r.nextBoolean() ? "\n" : " ");
                }
            }
        }

        private void element(int depth) {
            int mark = bound.size();
            List<String> decls = new ArrayList<>();
            if (r.nextInt(4) == 0) {
                String p = PREFIXES[r.nextInt(PREFIXES.length)];
                decls.add(" xmlns:" + p + "=\"urn:" + p + r.nextInt(2) + "\"");
                bound.add(p);
            }
            if (r.nextInt(6) == 0) decls.add(" xmlns=\"" + (r.nextBoolean() ? "" : "urn:d") + "\"");
            String name = name();
            out.append('<').append(name);
            for (String d : decls) out.append(d);
            List<String> used = new ArrayList<>();
            int attrs = r.nextInt(4);
            for (int i = 0; i < attrs; i++) {
                String a = r.nextInt(3) == 0 && !bound.isEmpty() ? bound.get(r.nextInt(bound.size())) + ":" + local() : local();
                if (used.contains(a) || a.equals("d") || a.equals("n")) continue;
                used.add(a);
                char quote = r.nextBoolean() ? '"' : '\'';
                out.append(r.nextBoolean() ? " " : "\n").append(a).append(r.nextBoolean() ? "=" : " = ").append(quote);
                int parts = r.nextInt(3);
                for (int j = 0; j < parts; j++) {
                    String t = TEXTS[r.nextInt(TEXTS.length)];
                    if (t.equals("&e2;") || !subset && t.startsWith("&e")) t = "v";
                    out.append(t);
                }
                out.append(quote);
            }
            if (r.nextInt(5) == 0 || depth > 6) {
                out.append("/>");
            } else {
                out.append('>');
                int kids = r.nextInt(5);
                for (int i = 0; i < kids; i++) {
                    switch (r.nextInt(6)) {
                        case 0, 1 -> element(depth + 1);
                        case 2 -> {
                            String t = TEXTS[r.nextInt(TEXTS.length)];
                            out.append(!subset && t.startsWith("&e") ? "y" : t);
                        }
                        case 3 -> out.append("<![CDATA[").append(r.nextBoolean() ? "<&>" : " ]] ").append("]]>");
                        case 4 -> out.append("<!--").append(i).append("-->");
                        default -> out.append("<?t").append(i).append(" d?>");
                    }
                }
                out.append("</").append(name).append('>');
            }
            while (bound.size() > mark) bound.removeLast();
        }

        private String name() {
            return r.nextInt(3) == 0 && !bound.isEmpty() ? bound.get(r.nextInt(bound.size())) + ":" + local() : local();
        }

        private String local() { return LOCALS[r.nextInt(LOCALS.length)]; }
    }

    private static String unescape(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 == s.length()) {
                b.append(c);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case 'r' -> b.append('\r');
                case 'n' -> b.append('\n');
                case 't' -> b.append('\t');
                case '\\' -> b.append('\\');
                case 'u' -> {
                    int close = s.indexOf('}', i);
                    b.appendCodePoint(Integer.parseInt(s.substring(i + 2, close), 16));
                    i = close;
                }
                default -> throw new IllegalArgumentException("unknown escape \\" + n);
            }
        }
        return b.toString();
    }
}
