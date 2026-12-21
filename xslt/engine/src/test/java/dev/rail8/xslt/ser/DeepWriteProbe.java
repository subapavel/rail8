package dev.rail8.xslt.ser;

import dev.rail8.xslt.Bindings;
import dev.rail8.xslt.Engine;
import dev.rail8.xslt.Files;
import dev.rail8.xslt.Host;
import dev.rail8.xslt.Input;
import dev.rail8.xslt.Limits;
import dev.rail8.xslt.Options;
import dev.rail8.xslt.RunError;
import dev.rail8.xslt.Source;
import dev.rail8.xslt.Want;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;

/**
 * The main class of a fresh JVM that runs a stylesheet on a virtual thread, its result serialized to a stream whose every
 * write parks the thread, and prints how the run ended, the bytes the stream got, and whether they came in more than
 * one write: a result written as it is made comes in chunks. Its arguments are either the levels of a recursive named
 * template that writes one element around the next level, the {@code xsl:if} elements nested in each level, and the
 * characters written at the bottom; or {@code rules}, the levels of an input whose elements template rules apply
 * templates to one level down, and the characters written at the bottom; or {@code copy}, the same input copied by the
 * built-in template rule of shallow-copy.
 */
public final class DeepWriteProbe {

    private DeepWriteProbe() { }

    /** Template rules that each apply templates to the children, one level down, and write only at the bottom. */
    private static final String RULES = "<xsl:stylesheet version='3.0' xmlns:xsl='http://www.w3.org/1999/XSL/Transform'>"
            + "<xsl:template match='e'><xsl:apply-templates/></xsl:template>"
            + "<xsl:template match='x'><r><xsl:value-of select=\"string-join((1 to %d) ! 'a')\"/></r></xsl:template>"
            + "</xsl:stylesheet>";

    /** The built-in template rule of shallow-copy, which copies each element and applies templates to its children. */
    private static final String COPY = "<xsl:stylesheet version='3.0' xmlns:xsl='http://www.w3.org/1999/XSL/Transform'>"
            + "<xsl:mode on-no-match='shallow-copy'/>"
            + "<xsl:template match='x'><r><xsl:value-of select=\"string-join((1 to %d) ! 'a')\"/></r></xsl:template>"
            + "</xsl:stylesheet>";

    /** The bytes written to the stream, and the writes. */
    private static long bytes;
    private static int writes;

    public static void main(String[] args) throws Exception {
        boolean copy = args[0].equals("copy");
        boolean rules = copy || args[0].equals("rules");
        int levels = Integer.parseInt(args[rules ? 1 : 0]);
        int ifs = rules ? 0 : Integer.parseInt(args[1]);
        int text = Integer.parseInt(args[2]);
        String open = "<xsl:if test='true()'>".repeat(ifs);
        String close = "</xsl:if>".repeat(ifs);
        String sheet = copy ? COPY.formatted(text) : rules ? RULES.formatted(text) : "<xsl:stylesheet version='3.0' xmlns:xsl='http://www.w3.org/1999/XSL/Transform'"
                + " xmlns:xs='http://www.w3.org/2001/XMLSchema' exclude-result-prefixes='xs'>"
                + "<xsl:template name='xsl:initial-template'><xsl:call-template name='t'><xsl:with-param name='n' select='"
                + levels + "'/></xsl:call-template></xsl:template>"
                + "<xsl:template name='t'><xsl:param name='n' as='xs:integer'/><e>" + open + "<xsl:choose>"
                + "<xsl:when test='$n gt 1'><xsl:call-template name='t'><xsl:with-param name='n' select='$n - 1'/>"
                + "</xsl:call-template></xsl:when><xsl:otherwise><xsl:value-of select=\"string-join((1 to "
                + text + ") ! 'a')\"/></xsl:otherwise></xsl:choose>" + close + "</e></xsl:template></xsl:stylesheet>";
        Engine engine = new Engine(Host.sandboxed(), Limits.defaults());
        Input input = rules ? Input.of(() -> new java.io.ByteArrayInputStream(("<e>".repeat(levels) + "<x/>" + "</e>".repeat(levels))
                .getBytes(StandardCharsets.UTF_8)), 9L * levels + 4, 1L << 20) : Input.absent();
        var program = engine.compile(Source.stylesheet("file:///deep.xsl",
                Files.of(Map.of("file:///deep.xsl", sheet.getBytes(StandardCharsets.UTF_8))), Files.none(), Options.defaults()));
        OutputStream parking = new OutputStream() {
            @Override
            public void write(int b) {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                LockSupport.parkNanos(1);
                bytes += len;
                writes++;
            }
        };
        String[] outcome = new String[1];
        Thread run = Thread.ofVirtual().start(() -> {
            try {
                program.run(input, Want.serialized(parking, Long.MAX_VALUE), Bindings.none());
                outcome[0] = "ok";
            } catch (RunError e) {
                outcome[0] = e.code().getLocalPart();
            }
        });
        run.join();
        System.out.println("deep " + outcome[0] + " " + bytes + " bytes in " + (writes > 1 ? "more than one write" : writes + " write"));
    }
}
