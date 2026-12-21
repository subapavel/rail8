package dev.rail8.xslt.run;

import dev.rail8.xslt.Engine;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;

/** When an engine has the JDK read the names of dates: as a stylesheet that may format a date compiles, and only then. */
class DateNamesTest {

    private static final String SHEET = "<xsl:stylesheet version='3.0' xmlns:xsl='http://www.w3.org/1999/XSL/Transform'"
            + " xmlns:xs='http://www.w3.org/2001/XMLSchema'><xsl:template match='/'><out>%s</out></xsl:template></xsl:stylesheet>";

    @Test
    void a_stylesheet_that_formats_no_date_leaves_the_names_unread() throws Exception {
        assertThat(probe("<xsl:value-of select=\"upper-case('a'), current-dateTime() + xs:dayTimeDuration('PT1H')\"/>"))
                .isEqualTo("names false false");
    }

    @Test
    void a_stylesheet_that_formats_a_date_has_the_names_read_as_it_compiles() throws Exception {
        assertThat(probe("<xsl:value-of select=\"format-date(current-date(), '[MNn]')\"/>")).isEqualTo("names false true");
    }

    @Test
    void a_stylesheet_that_looks_a_function_up_by_name_has_the_names_read_as_it_compiles() throws Exception {
        assertThat(probe("<xsl:value-of select=\"function-lookup(xs:QName('fn:' || 'upper-case'), 1)('a')\"/>"))
                .isEqualTo("names false true");
    }

    @Test
    void a_stylesheet_that_refers_to_a_date_format_function_has_the_names_read_as_it_compiles() throws Exception {
        assertThat(probe("<xsl:value-of select=\"let $f := format-time#2 return $f(current-time(), '[PN]')\"/>"))
                .isEqualTo("names false true");
    }

    /** What a {@link DateNamesProbe} printed for a stylesheet whose one template writes {@code body}. */
    private static String probe(String body) throws Exception {
        Process p = new ProcessBuilder(Paths.get(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                location(Engine.class) + java.io.File.pathSeparator + location(DateNamesProbe.class),
                DateNamesProbe.class.getName(), SHEET.formatted(body)).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        return out.lines().filter(l -> l.startsWith("names ")).findFirst().orElse(out);
    }

    private static Path location(Class<?> c) throws Exception {
        return Paths.get(c.getProtectionDomain().getCodeSource().getLocation().toURI());
    }
}
