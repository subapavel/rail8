package dev.rail8.xslt.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.assertThat;

class MainTest {

    private static final String INVOICE = "<Invoice><Id>9001</Id><Line><Qty>2</Qty><Price>10.5</Price></Line>"
            + "<Line><Qty>1</Qty><Price>4.25</Price></Line></Invoice>";

    private static final String PARTNER = """
            <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
              <xsl:output omit-xml-declaration="yes"/>
              <xsl:param name="partner" select="'ACME'"/>
              <xsl:param name="mark" static="yes" select="'-'"/>
              <xsl:include href="lines.xsl"/>
              <xsl:template match="/Invoice"><P to="{$partner}" n="{Id}" m="{$mark}"><xsl:apply-templates/></P></xsl:template>
              <xsl:template name="hello"><Hello/></xsl:template>
            </xsl:stylesheet>
            """;

    private static final String LINES = """
            <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="3.0">
              <xsl:template match="Line"><I a="{Qty * Price}"/></xsl:template>
              <xsl:template match="Id"/>
            </xsl:stylesheet>
            """;

    @TempDir
    Path dir;

    /** One run's exit status, standard output and standard error. */
    private record Ran(int status, String out, String err) { }

    private Ran run(InputStream in, String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int status = Main.run(args, in, out, new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Ran(status, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private Ran run(String... args) { return run(InputStream.nullInputStream(), args); }

    private String files() throws IOException {
        Files.writeString(dir.resolve("partner.xsl"), PARTNER);
        Files.writeString(dir.resolve("lines.xsl"), LINES);
        Files.writeString(dir.resolve("invoice.xml"), INVOICE);
        return dir.resolve("partner.xsl").toString();
    }

    @Test
    void aStylesheetRunsOverAFileWithTheModulesBesideIt() throws IOException {
        Ran r = run(files(), dir.resolve("invoice.xml").toString());
        assertThat(r.err()).isEmpty();
        assertThat(r.status()).isZero();
        assertThat(r.out()).isEqualTo("<P to=\"ACME\" n=\"9001\" m=\"-\"><I a=\"21\"/><I a=\"4.25\"/></P>");
    }

    @Test
    void aDirectoryBesideTheStylesheetThatCannotBeReadIsPassedOver() throws IOException {
        String xsl = files();
        Path locked = Files.createDirectory(dir.resolve("locked"));
        Files.setPosixFilePermissions(locked, java.util.Set.of());
        try {
            Ran r = run(xsl, dir.resolve("invoice.xml").toString());
            assertThat(r.err()).isEmpty();
            assertThat(r.status()).isZero();
        } finally {
            Files.setPosixFilePermissions(locked, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void parametersStaticParametersAndStandardInput() throws IOException {
        Ran r = run(new ByteArrayInputStream(INVOICE.getBytes(StandardCharsets.UTF_8)),
                "--param", "partner='Glo' || 'bex'", "--static", "mark='*'", files(), "-");
        assertThat(r.status()).isZero();
        assertThat(r.out()).isEqualTo("<P to=\"Globex\" n=\"9001\" m=\"*\"><I a=\"21\"/><I a=\"4.25\"/></P>");
    }

    @Test
    void anInitialTemplateNeedsNoInput() throws IOException {
        Ran r = run("--template", "hello", files());
        assertThat(r.status()).isZero();
        assertThat(r.out()).isEqualTo("<Hello/>");
    }

    @Test
    void anExpressionPrintsEachItemOnALine() throws IOException {
        files();
        Ran r = run("--xpath", "sum(//Line/(Qty * Price)), //Id", dir.resolve("invoice.xml").toString());
        assertThat(r.status()).isZero();
        assertThat(r.out()).isEqualTo("25.25" + System.lineSeparator() + "9001" + System.lineSeparator());
    }

    @Test
    void anErrorIsItsCodeAndPlaceOnStandardError() throws IOException {
        Files.writeString(dir.resolve("bad.xsl"), "<xsl:stylesheet xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\""
                + " version=\"3.0\"><xsl:template match=\"/\"><xsl:value-of select=\"1 +\"/></xsl:template></xsl:stylesheet>");
        Ran r = run(dir.resolve("bad.xsl").toString(), "-");
        assertThat(r.status()).isEqualTo(1);
        assertThat(r.out()).isEmpty();
        assertThat(r.err()).contains("XPST0003").contains("bad.xsl:1:");
    }

    @Test
    void aWrongCommandLineShowsTheUsage() {
        Ran r = run("--param", "noequals", "a.xsl");
        assertThat(r.status()).isEqualTo(2);
        assertThat(r.err()).contains("usage:");
        assertThat(run().status()).isEqualTo(2);
        assertThat(run("--xpath", "1", "--mode", "m").status()).isEqualTo(2);
        assertThat(run("--nope", "x", "a.xsl").status()).isEqualTo(2);
    }
}
