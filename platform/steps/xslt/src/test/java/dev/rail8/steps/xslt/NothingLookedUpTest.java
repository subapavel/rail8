package dev.rail8.steps.xslt;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What Rail8 refuses is refused before the processor acts on it: no key is made of a file of the node for a module
 * reference or a document, a module reference is decided from the module that writes it, also when the processor has
 * read the same module before, and the search for providers is not asked.
 */
class NothingLookedUpTest {

    static final String CALL = "<xsl:output method='text'/><xsl:template match='/'><xsl:call-template name='inc'/></xsl:template>";

    @TempDir Path tmp;
    Flow flow;

    @BeforeEach
    void flow() {
        flow = new Flow(tmp);
        flow.module("lib/inc.xsl", NamesTest.module("<xsl:template name='inc'>inc</xsl:template>"));
    }

    @AfterEach
    void close() throws IOException { flow.close(); }

    /** Records in {@code wrong} unless {@code path}'s build fails naming its module and {@code said}. */
    void refused(String path, String said, List<String> wrong) {
        String m;
        try {
            m = flow.buildError(path);
        } catch (AssertionError built) {
            wrong.add(path + " -> " + built.getMessage());
            return;
        }
        if (!m.contains("rail8:///" + path + " " + said)) wrong.add(path + " -> " + m);
    }

    @Test
    void aModuleReferenceToAFileOfTheNodeIsRefusedBeforeTheProcessorMakesAKeyOfIt() {
        String outside = flow.root.resolve("outside.xsl").toUri().toString();
        String folder = flow.root.toUri().toString();
        Map<String, String> modules = new TreeMap<>(Map.of(
                "include.xsl", NamesTest.module("<xsl:include href='" + outside + "'/>" + CALL),
                "import.xsl", NamesTest.module("<xsl:import href='" + outside.replace("file:", "FILE:") + "'/>" + CALL),
                "shadow.xsl", NamesTest.module("<xsl:include _href=\"{'" + outside + "'}\"/>" + CALL),
                "base.xsl", NamesTest.module("<xsl:include xml:base='" + folder + "' href='outside.xsl'/>" + CALL),
                "base-top.xsl", "<xsl:stylesheet xmlns:xsl='" + Flow.XSLT + "' version='3.0' xml:base='" + folder + "'>"
                        + "<xsl:import href='outside.xsl'/>" + CALL + "</xsl:stylesheet>"));
        List<String> wrong = new ArrayList<>();
        for (Map.Entry<String, String> m : modules.entrySet()) {
            flow.module(m.getKey(), m.getValue());
            flow.keys.clear();
            refused(m.getKey(), m.getKey().startsWith("base") ? Flow.referenceRefused("outside.xsl", "its base is not a module this build read")
                    : Flow.ABSOLUTE_REFUSED, wrong);
            try {
                flow.noFileKey(m.getKey());
            } catch (AssertionError probed) {
                wrong.add(probed.getMessage());
            }
        }
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
        flow.nothingOpened("module references");
    }

    /**
     * A module reference reaches the processor as a token that holds nothing of what the module wrote: no key the
     * processor makes holds a scheme of the node or the node's path, also when the reference names a file inside the
     * package by its absolute URI, which reaches that file.
     */
    @Test
    void theProcessorsKeyOfAModuleReferenceHoldsNothingTheModuleWrote() {
        String inside = flow.dir.resolve("lib/inc.xsl").toUri().toString();
        Map<String, String> modules = new TreeMap<>(Map.of(
                "include.xsl", NamesTest.module("<xsl:include href='" + inside + "'/>" + CALL),
                "import.xsl", NamesTest.module("<xsl:import href='" + inside.replace("file:", "FILE:") + "'/>" + CALL),
                "shadow.xsl", NamesTest.module("<xsl:include _href=\"{'" + inside + "'}\"/>" + CALL),
                "spaced.xsl", NamesTest.module("<xsl:include href=' " + inside + " '/>" + CALL),
                "path.xsl", NamesTest.module("<xsl:include href='" + flow.dir.resolve("lib/inc.xsl").toUri().getRawPath() + "'/>" + CALL),
                "relative.xsl", NamesTest.module("<xsl:include href='lib/inc.xsl'/>" + CALL),
                "parts.xsl", NamesTest.module("<xsl:include _href=\"lib/{'inc'}.xsl\"/>" + CALL),
                "computed.xsl", NamesTest.module("<xsl:include _href=\"{concat('lib/', 'inc.xsl')}\"/>" + CALL),
                "both.xsl", NamesTest.module("<xsl:include href='nothing.xsl' _href=\"{'lib/inc.xsl'}\"/>" + CALL)));
        List<String> wrong = new ArrayList<>();
        for (Map.Entry<String, String> m : modules.entrySet()) {
            flow.module(m.getKey(), m.getValue());
            flow.keys.clear();
            try {
                String got = flow.run(flow.build(m.getKey()));
                if (!got.equals("inc")) wrong.add(m.getKey() + " -> gives " + got);
            } catch (RuntimeException failed) {
                if (!m.getKey().equals("spaced.xsl")) wrong.add(m.getKey() + " -> " + failed.getMessage());
            }
            for (String key : List.copyOf(flow.keys)) {
                if (!key.matches("rail8-reference:\\d+")) wrong.add(m.getKey() + " -> the processor made the key " + key);
            }
        }
        flow.module("token.xsl", NamesTest.module("<xsl:include href='lib/inc.xsl'/><xsl:include _href=\"{'rail8-reference:' || '1'}\"/>" + CALL));
        refused("token.xsl", Flow.ABSOLUTE_REFUSED, wrong);
        flow.module("itself.xsl", NamesTest.module("<xsl:include _href=\"{'" + ModuleReader.REFERENCE + (ModuleReader.REFERENCES.get() + 1) + "'}\"/>" + CALL));
        refused("itself.xsl", Flow.ABSOLUTE_REFUSED, wrong);
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
    }

    @Test
    void aReferenceToAModuleTheProcessorHasReadIsDecidedFromTheModuleThatWritesIt() {
        List<String> wrong = new ArrayList<>();
        flow.module("again.xsl", NamesTest.module("<xsl:import href='lib/inc.xsl'/><xsl:import href='rail8:/lib/inc.xsl'/>" + CALL));
        refused("again.xsl", Flow.ABSOLUTE_REFUSED, wrong);
        flow.module("sub/again.xsl", NamesTest.module("<xsl:import href='../lib/inc.xsl'/><xsl:import href='../../lib/inc.xsl'/>" + CALL));
        refused("sub/again.xsl", Flow.referenceRefused("../../lib/inc.xsl", "it leaves the package"), wrong);
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
    }

    /**
     * A module reference under a base that {@code xml:base} changed is refused before the processor resolves that base,
     * also when the base is the spelling of another module this build read, and the search for URL handlers is asked
     * nothing for it.
     */
    @Test
    void aReferenceUnderABaseThatXmlBaseChangedIsRefusedBeforeTheBaseIsResolved() {
        List<String> wrong = new ArrayList<>();
        RecordingUrlHandlers.ASKED.clear();
        flow.module("main.xsl", NamesTest.module("<xsl:include href='sub/other.xsl'/>" + CALL));
        flow.module("sub/other.xsl", NamesTest.module("<xsl:include xml:base='rail8:///main.xsl' href='lib/inc.xsl'/>"));
        String m;
        try {
            m = flow.buildError("main.xsl");
            if (!m.contains("rail8:///sub/other.xsl " + Flow.referenceRefused("lib/inc.xsl", "its base is not a module this build read"))) wrong.add("sub/other.xsl -> " + m);
        } catch (AssertionError built) {
            wrong.add("sub/other.xsl -> " + built.getMessage());
        }
        flow.module("jar.xsl", NamesTest.module("<xsl:include xml:base='jar:rail8probe:x!/' href='lib/inc.xsl'/>" + CALL));
        refused("jar.xsl", Flow.referenceRefused("lib/inc.xsl", "its base is not a module this build read"), wrong);
        if (!RecordingUrlHandlers.ASKED.isEmpty()) wrong.add("jar.xsl -> asked " + RecordingUrlHandlers.ASKED);
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
    }

    /** Two modules that write the same relative reference each read the file it names from them. */
    @Test
    void theSameReferenceWrittenInTwoFoldersReadsTwoFiles() {
        flow.module("a/x.xsl", NamesTest.module("<xsl:include href='inc.xsl'/>"));
        flow.module("a/inc.xsl", NamesTest.module("<xsl:template name='a'>A</xsl:template>"));
        flow.module("b/x.xsl", NamesTest.module("<xsl:include href='inc.xsl'/>"));
        flow.module("b/inc.xsl", NamesTest.module("<xsl:template name='b'>B</xsl:template>"));
        flow.module("ab.xsl", NamesTest.module("<xsl:include href='a/x.xsl'/><xsl:include href='b/x.xsl'/><xsl:output method='text'/>"
                + "<xsl:template match='/'><xsl:call-template name='a'/><xsl:call-template name='b'/></xsl:template>"));
        assertEquals("AB", flow.run(flow.build("ab.xsl")));
    }

    @Test
    void streamAvailableIsARequestToReadRefusedBeforeTheProcessorMakesAKeyOfIt() {
        String outside = flow.root.resolve("outside.xml").toUri().toString();
        flow.module("stream.xsl", FunctionsNotThereTest.stylesheet("3.0",
                "<xsl:output method='text'/><xsl:template match='/'><xsl:try><xsl:value-of select=\"stream-available(string(/*/@absent) || '"
                        + outside + "')\"/><xsl:catch>caught</xsl:catch></xsl:try></xsl:template>"));
        XmlException failed = flow.failure(flow.build("stream.xsl"));
        assertTrue(failed.getMessage().contains("failed: " + Flow.READ_REFUSED), failed.getMessage());
        flow.noFileKey("stream-available() at a message");
        assertEquals(0, flow.connections());
        flow.nothingOpened("stream-available()");
    }

    /**
     * The encoding a module, an entity or a body declares, and the one a serializer is given, is looked up among the JDK's
     * own: the search for providers of charsets is asked nothing, also for a name the list allows written with spaces.
     */
    @Test
    void anEncodingIsLookedUpAmongTheJdksOwnOnly() {
        String probe = "x-rail8-probe";
        RecordingCharsets.ASKED.clear();
        List<String> wrong = new ArrayList<>();
        Map<String, String> modules = new TreeMap<>(Map.of(
                "declared.xsl", "<?xml version='1.0' encoding='" + probe + "'?>" + NamesTest.module("<xsl:include href='lib/inc.xsl'/>" + CALL),
                "entity.xsl", "<!DOCTYPE xsl:stylesheet [<!ENTITY e SYSTEM 'e.ent'>]>" + NamesTest.module("<xsl:template name='inc'>&e;</xsl:template>" + CALL),
                "output.xsl", NamesTest.module("<xsl:include href='lib/inc.xsl'/><xsl:output method='text' encoding=' utf-8 '/>"
                        + "<xsl:template match='/'><xsl:call-template name='inc'/></xsl:template>"),
                "serialize.xsl", NamesTest.module("<xsl:output method='text'/><xsl:template match='/'>"
                        + "<xsl:value-of select=\"serialize(/*, map{'encoding': ' utf-8' || string(/*/@absent)})\"/></xsl:template>")));
        flow.module("e.ent", "<?xml encoding='" + probe + "'?>entity");
        for (Map.Entry<String, String> m : modules.entrySet()) {
            flow.module(m.getKey(), m.getValue());
            try {
                flow.run(flow.build(m.getKey()));
            } catch (RuntimeException failed) {
                // whether it builds or runs is not the question here
            }
            if (!RecordingCharsets.ASKED.isEmpty()) wrong.add(m.getKey() + " -> asked " + RecordingCharsets.ASKED);
            RecordingCharsets.ASKED.clear();
        }
        String body = "not parsed";
        try {
            body = String.valueOf(flow.xpath.value("string(/*)", flow.resources()).apply(flow.rt.ingress("f", dev.rail8.api.Headers.empty(),
                    io.vertx.core.buffer.Buffer.buffer("<?xml version='1.0' encoding='" + probe + "'?><a>body</a>"))));
        } catch (RuntimeException failed) {
            // a body in an encoding the JDK does not have is malformed
        }
        if (!RecordingCharsets.ASKED.isEmpty()) wrong.add("body -> asked " + RecordingCharsets.ASKED + ", gives " + body);
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
    }

    /** {@code resolve-uri()} against a base in the {@code jar} scheme asks the search for URL handlers for nothing. */
    @Test
    void resolveUriAsksForNoUrlHandler() {
        String base = "jar:rail8probe:x!/";
        RecordingUrlHandlers.ASKED.clear();
        List<String> wrong = new ArrayList<>();
        Map<String, String> modules = new TreeMap<>(Map.of(
                "written.xsl", "<xsl:value-of select=\"resolve-uri('y', '" + base + "')\"/>",
                "computed.xsl", "<xsl:value-of select=\"resolve-uri('y', '" + base + "' || string(/*/@absent))\"/>",
                "static.xsl", "<xsl:value-of xml:base='" + base + "' select=\"resolve-uri('y' || string(/*/@absent))\"/>"));
        for (Map.Entry<String, String> m : modules.entrySet()) {
            flow.module(m.getKey(), NamesTest.module("<xsl:output method='text'/><xsl:template match='/'>" + m.getValue() + "</xsl:template>"));
            String got;
            try {
                got = flow.run(flow.build(m.getKey()));
            } catch (RuntimeException failed) {
                got = failed.getMessage();
            }
            if (!RecordingUrlHandlers.ASKED.isEmpty()) wrong.add(m.getKey() + " -> asked " + RecordingUrlHandlers.ASKED + ", gives " + got);
            RecordingUrlHandlers.ASKED.clear();
        }
        String got;
        try {
            got = String.valueOf(flow.xpath.value("resolve-uri('y', '" + base + "' || string(/*/@absent))", flow.resources()).apply(flow.message()));
        } catch (RuntimeException failed) {
            got = failed.getMessage();
        }
        if (!RecordingUrlHandlers.ASKED.isEmpty()) wrong.add("expression -> asked " + RecordingUrlHandlers.ASKED + ", gives " + got);
        assertTrue(wrong.isEmpty(), wrong.size() + " cases:\n" + String.join("\n", wrong));
    }
}
