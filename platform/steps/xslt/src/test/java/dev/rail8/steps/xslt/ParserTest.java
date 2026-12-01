package dev.rail8.steps.xslt;

import dev.rail8.api.Headers;
import io.vertx.core.buffer.Buffer;
import net.sf.saxon.om.NodeInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.DefaultHandler;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The module's parsers, of a module and of a document, parse only bytes or characters they are handed: a source that
 * only names a file or an address is refused at both entry points, and nothing is opened.
 */
class ParserTest {

    @TempDir Path tmp;
    Flow flow;

    @BeforeEach
    void flow() { flow = new Flow(tmp); }

    @AfterEach
    void close() throws IOException { flow.close(); }

    @Test
    void aSourceThatOnlyNamesAFileOrAnAddressIsRefusedAtBothEntryPoints() {
        List<String> wrong = new ArrayList<>();
        List<String> targets = List.of(flow.root.resolve("outside.xml").toUri().toString(), flow.dir.resolve("inside.xml").toUri().toString(),
                flow.socketUrl("outside.xml"));
        record Parser(String name, Supplier<XMLReader> make) { }
        for (Parser parser : List.of(new Parser("the parser of a document", flow.config::getSourceParser),
                new Parser("the parser of a module", flow.config::getStyleParser))) {
            for (String target : targets) {
                for (int entry = 0; entry < 2; entry++) {
                    XMLReader reader = parser.make().get();
                    List<String> seen = new ArrayList<>();
                    reader.setContentHandler(new DefaultHandler() {
                        @Override public void startElement(String uri, String local, String qName, Attributes attributes) { seen.add(local); }

                        @Override public void characters(char[] ch, int start, int length) { seen.add(new String(ch, start, length)); }
                    });
                    String what = parser.name() + ", " + (entry == 0 ? "parse(systemId)" : "parse(InputSource(systemId))") + " " + target;
                    try {
                        if (entry == 0) reader.parse(target);
                        else reader.parse(new InputSource(target));
                        wrong.add(what + " -> parsed: " + seen);
                    } catch (SAXException | IOException refused) {
                        if (!seen.isEmpty()) wrong.add(what + " -> refused after reading: " + seen);
                        if (refused instanceof IOException) wrong.add(what + " -> tried to open it: " + refused);
                    }
                }
            }
        }
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
        flow.nothingOpened("a source that only names a file or an address");
    }

    /**
     * The parser of a document reports the system identifier of an unparsed entity as it is written: it is not made
     * absolute against the working directory of the process.
     */
    @Test
    void anUnparsedEntityKeepsItsSystemIdentifierAsWritten() {
        String body = "<!DOCTYPE Invoice [<!NOTATION gif SYSTEM 'image/gif'><!ENTITY logo SYSTEM 'logo.gif' NDATA gif>]><Invoice logo='logo'/>";
        NodeInfo document = flow.xml.document(flow.rt.ingress("f", Headers.empty(), Buffer.buffer(body))).getUnderlyingNode();
        String[] entity = document.getTreeInfo().getUnparsedEntity("logo");
        assertArrayEquals(new String[] {"logo.gif", null}, entity, "the system identifier and the public one");
        flow.noFolder(entity[0], "an unparsed entity");
    }
}
