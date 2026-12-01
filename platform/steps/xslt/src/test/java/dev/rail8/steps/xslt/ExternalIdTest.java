package dev.rail8.steps.xslt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.ext.DefaultHandler2;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A document whose DOCTYPE names an external DTD is parsed as if it named none: what it declares itself works, an entity
 * it does not declare fails the parse in an attribute value as in text, and an external ID that cannot be set aside
 * fails the parse. The DTD's URL is on a port nothing listens on; nothing is opened in any case.
 */
class ExternalIdTest {

    static final String DTD = "http://127.0.0.1:9/x.dtd";

    /** The attribute {@code b} of the root, the comments, the notations' system ids and the DOCTYPE's ids it saw. */
    static final class Seen extends DefaultHandler2 {
        String b;
        final List<String> comments = new ArrayList<>();
        final List<String> notations = new ArrayList<>();
        final List<String> dtd = new ArrayList<>();

        @Override public void startElement(String uri, String local, String qName, Attributes attributes) {
            if (b == null) b = attributes.getValue("b");
        }

        @Override public void comment(char[] ch, int start, int length) { comments.add(new String(ch, start, length)); }

        @Override public void notationDecl(String name, String publicId, String systemId) { notations.add(systemId); }

        @Override public void startDTD(String name, String publicId, String systemId) { dtd.add(name + " " + publicId + " " + systemId); }
    }

    static Seen parse(InputSource input) throws SAXException, IOException {
        SelfContainedXmlReader reader = new SelfContainedXmlReader();
        Seen seen = new Seen();
        reader.setContentHandler(seen);
        reader.setDTDHandler(seen);
        reader.setProperty("http://xml.org/sax/properties/lexical-handler", seen);
        assertSame(seen, reader.getProperty("http://xml.org/sax/properties/lexical-handler"), "the handler set is the one answered");
        reader.parse(input);
        return seen;
    }

    static Seen parse(String xml, Charset charset) throws SAXException, IOException {
        return parse(new InputSource(new ByteArrayInputStream(xml.getBytes(charset))));
    }

    static String document(String encoding, String attribute) {
        return "<?xml version=\"1.0\" encoding=\"" + encoding + "\"?>\n<!DOCTYPE a SYSTEM '" + DTD + "' [<!ENTITY i \"\u00e9\u20AC\">]>"
                + "<a b='" + attribute + "'/>";
    }

    @Test
    void inEachEncodingItReadsWhatTheDocumentDeclaresAndFailsOnWhatItDoesNot() throws SAXException, IOException {
        record Encoded(String declared, Charset charset, String bom) { }
        List<Encoded> encodings = List.of(
                new Encoded("UTF-8", StandardCharsets.UTF_8, ""),
                new Encoded("UTF-8", StandardCharsets.UTF_8, "\uFEFF"),
                new Encoded("UTF-16", StandardCharsets.UTF_16BE, "\uFEFF"),
                new Encoded("UTF-16", StandardCharsets.UTF_16LE, "\uFEFF"),
                new Encoded("UTF-16BE", StandardCharsets.UTF_16BE, ""),
                new Encoded("UTF-16LE", StandardCharsets.UTF_16LE, ""),
                new Encoded("windows-1252", Charset.forName("windows-1252"), ""));
        for (Encoded e : encodings) {
            String what = e.declared() + (e.bom().isEmpty() ? "" : " with a byte order mark");
            assertEquals("<&\u00e9\u20ACA", parse(e.bom() + document(e.declared(), "&lt;&amp;&i;&#65;"), e.charset()).b, what);
            assertThrows(SAXException.class, () -> parse(e.bom() + document(e.declared(), "x&ent;y"), e.charset()), what);
            assertThrows(SAXException.class, () -> parse(e.bom() + document(e.declared(), "x").replace("<a b='x'/>", "<a>&ent;</a>"), e.charset()), what);
        }
    }

    @Test
    void aCharacterStreamIsReadAsWell() throws SAXException, IOException {
        assertEquals("\u00e9\u20AC", parse(new InputSource(new StringReader(document("UTF-8", "&i;")))).b);
        assertThrows(SAXException.class, () -> parse(new InputSource(new StringReader(document("UTF-8", "&ent;")))));
    }

    @Test
    void aPublicIdAndBothKindsOfQuoteAreSetAside() throws SAXException, IOException {
        for (String id : List.of("PUBLIC \"-//x//y\" \"" + DTD + "\"", "PUBLIC '-//x//y' '" + DTD + "'", "SYSTEM \"" + DTD + "\"",
                "PUBLIC\n\t'-//x y//z'\r\n\"" + DTD + "'\"")) {
            Seen seen = parse("<!DOCTYPE a " + id + "><a b='ok'/>", StandardCharsets.UTF_8);
            assertEquals("ok", seen.b, id);
            assertEquals(List.of("a null null"), seen.dtd, "the handler learns of no external ID: " + id);
            assertThrows(SAXException.class, () -> parse("<!DOCTYPE a " + id + "><a b='&ent;'/>", StandardCharsets.UTF_8), id);
        }
    }

    @Test
    void anExternalIdThatIsNotWellFormedIsNotSetAsideAndFailsTheParse() {
        for (String id : List.of("SYSTEM'" + DTD + "'", "PUBLIC '-//x//y''" + DTD + "'", "PUBLIC '-//x{y' '" + DTD + "'",
                "PUBLIC '-//x\"y' '" + DTD + "'", "PUBLIC'-//x//y' '" + DTD + "'", "SYSTEM '" + DTD + "'x")) {
            assertThrows(SAXException.class, () -> parse("<!DOCTYPE a " + id + "><a b='ok'/>", StandardCharsets.UTF_8), id);
        }
    }

    @Test
    void onlyTheExternalIdAfterTheDoctypeNameIsSetAside() throws SAXException, IOException {
        Seen seen = parse("<?pi SYSTEM 'p'?><!-- <!DOCTYPE x SYSTEM 'c'> --> <!DOCTYPE a SYSTEM '" + DTD + "' "
                + "[<!NOTATION n SYSTEM 'n.txt'><!ENTITY i 'v'>]><a b='&i;'><!-- SYSTEM 'd' --></a>", StandardCharsets.UTF_8);
        assertEquals("v", seen.b);
        assertEquals(List.of(" <!DOCTYPE x SYSTEM 'c'> ", " SYSTEM 'd' "), seen.comments, "comments as written");
        assertEquals(List.of("n.txt"), seen.notations.stream().map(s -> s.substring(s.lastIndexOf('/') + 1)).toList(),
                "a declaration of the internal subset as written");
        assertEquals("v", parse("<!DOCTYPE a [<!NOTATION n SYSTEM 'n.txt'><!ENTITY i 'v'>]><a b='&i;'/>", StandardCharsets.UTF_8).b,
                "a DOCTYPE with no external ID: nothing set aside");
    }

    @Test
    void aPrologLongerThanTheLimitFailsOnlyWhenItsDoctypeNamesAnExternalDtd() throws SAXException, IOException {
        String longComment = "<!--" + "x".repeat(ExternalId.READ_LIMIT) + "-->";
        String shortComment = "<!--" + "x".repeat(ExternalId.READ_LIMIT - 200) + "-->";
        SAXException x = assertThrows(SAXException.class,
                () -> parse(longComment + "<!DOCTYPE a SYSTEM '" + DTD + "'><a b='ok'/>", StandardCharsets.UTF_8));
        assertTrue(x.getMessage().contains("could not be set aside"), x.getMessage());
        assertFalse(x.getMessage().contains("127.0.0.1"), "names nothing the document named: " + x.getMessage());
        assertEquals("ok", parse(shortComment + "<!DOCTYPE a SYSTEM '" + DTD + "'><a b='ok'/>", StandardCharsets.UTF_8).b);
        assertEquals("ok", parse(longComment + "<a b='ok'/>", StandardCharsets.UTF_8).b, "no DOCTYPE");
        assertEquals("ok", parse(longComment + "<!DOCTYPE a><a b='ok'/>", StandardCharsets.UTF_8).b, "a DOCTYPE with no external ID");
    }

    @Test
    void anEncodingItDoesNotReadFailsOnlyWhenItsDoctypeNamesAnExternalDtd() throws SAXException, IOException {
        Charset ucs4 = Charset.forName("UTF-32BE");
        SAXException x = assertThrows(SAXException.class,
                () -> parse("<?xml version='1.0' encoding='ISO-10646-UCS-4'?><!DOCTYPE a SYSTEM '" + DTD + "'><a b='ok'/>", ucs4));
        assertTrue(x.getMessage().contains("could not be set aside"), x.getMessage());
        assertEquals("ok", parse("<?xml version='1.0' encoding='ISO-10646-UCS-4'?><a b='ok'/>", ucs4).b);
    }

    @Test
    void aDocumentGivenOnlyByItsSystemIdFailsWhenItsDoctypeNamesAnExternalDtd(@TempDir Path dir) throws IOException, SAXException {
        Path named = Files.writeString(dir.resolve("named.xml"), "<!DOCTYPE a SYSTEM '" + DTD + "'><a b='ok'/>");
        SAXException x = assertThrows(SAXException.class, () -> parse(new InputSource(named.toUri().toString())));
        assertTrue(x.getMessage().contains("could not be set aside"), x.getMessage());
        Path plain = Files.writeString(dir.resolve("plain.xml"), "<a b='ok'/>");
        assertEquals("ok", parse(new InputSource(plain.toUri().toString())).b);
    }

    @Test
    void anEmptyOrShortInputIsHandedOverAsItIs() {
        assertThrows(SAXException.class, () -> parse("", StandardCharsets.UTF_8));
        assertThrows(SAXException.class, () -> parse("<!DOCTYPE a SYSTEM", StandardCharsets.UTF_8));
        assertThrows(SAXException.class, () -> parse(new InputSource(new StringReader("<!DOCTYPE a SYSTEM 'x"))));
    }
}
