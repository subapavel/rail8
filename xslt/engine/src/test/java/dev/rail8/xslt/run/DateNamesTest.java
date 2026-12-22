package dev.rail8.xslt.run;

import dev.rail8.xslt.Engine;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * When an engine has the JDK read the names of dates, each in a fresh JVM: as a stylesheet that may format a date
 * compiles, and only then; on a thread of their own, whatever the depth of the caller's stack; and in the languages the runtime
 * has the names of.
 */
class DateNamesTest {

    private static final String SHEET = "<xsl:stylesheet version='3.0' xmlns:xsl='http://www.w3.org/1999/XSL/Transform'"
            + " xmlns:xs='http://www.w3.org/2001/XMLSchema'><xsl:template match='/'><out>%s</out></xsl:template></xsl:stylesheet>";

    /** Classes of the JDK that only a read of the names of dates loads, of the half-day's and of the zones'. */
    private static final List<String> NAME_CLASSES = List.of("java.text.DateFormatSymbols",
            "java.time.format.DateTimeFormatterBuilder$ZoneTextPrinterParser");

    @Test
    void a_stylesheet_that_formats_no_date_leaves_the_names_unread() throws Exception {
        assertThat(sheet("<xsl:value-of select=\"upper-case('a'), current-dateTime() + xs:dayTimeDuration('PT1H')\"/>"))
                .isEqualTo("names false false; JDK names read: false false");
    }

    @Test
    void a_stylesheet_that_formats_a_date_has_the_names_read_as_it_compiles() throws Exception {
        assertThat(sheet("<xsl:value-of select=\"format-date(current-date(), '[MNn]')\"/>"))
                .isEqualTo("names false true; JDK names read: false true");
    }

    @Test
    void a_stylesheet_that_looks_a_function_up_by_name_has_the_names_read_as_it_compiles() throws Exception {
        assertThat(sheet("<xsl:value-of select=\"function-lookup(xs:QName('fn:' || 'upper-case'), 1)('a')\"/>"))
                .isEqualTo("names false true; JDK names read: false true");
    }

    @Test
    void a_stylesheet_that_refers_to_a_date_format_function_has_the_names_read_as_it_compiles() throws Exception {
        assertThat(sheet("<xsl:value-of select=\"let $f := format-time#2 return $f(current-time(), '[PN]')\"/>"))
                .isEqualTo("names false true; JDK names read: false true");
    }

    @Test
    void a_first_read_of_the_names_at_the_end_of_the_stack_leaves_the_languages_names_for_the_next() throws Exception {
        assertThat(line(start("stack"), "stack ")).isEqualTo("stack Dezember Dienstag");
        assertThat(line(start("-Xint", "stack"), "stack ")).isEqualTo("stack Dezember Dienstag");
    }

    @Test
    void a_caller_interrupted_while_it_waits_for_the_names_is_cancelled_and_the_next_has_them_read() throws Exception {
        assertThat(line(start("interrupt"), "interrupt ")).isEqualTo("interrupt CANCELLED true false true");
    }

    @Test
    void a_read_that_fails_after_the_caller_that_started_it_was_interrupted_leaves_the_next_caller_to_read_again() throws Exception {
        assertThat(line(start("interrupted-fail"), "interrupted-fail ")).isEqualTo("interrupted-fail CANCELLED true read true");
    }

    @Test
    void a_compile_whose_read_of_the_names_fails_is_internal_naming_the_failure_and_the_next_reads_again() throws Exception {
        assertThat(line(start("fail", SHEET.formatted("<xsl:value-of select=\"format-date(current-date(), '[MNn]')\"/>")), "fail "))
                .isEqualTo("fail INTERNAL naming the failure; false true");
    }

    @Test
    void a_runtime_without_the_jdk_s_locale_data_writes_a_date_in_english_and_says_so() throws Exception {
        assertThat(line(start("--limit-modules", "java.base,jdk.charsets", "format", DateNamesProbe.GERMAN), "format "))
                .isEqualTo("format [Language: en]December Tuesday");
        assertThat(line(start("format", DateNamesProbe.GERMAN), "format ")).isEqualTo("format Dezember Dienstag");
    }

    /**
     * What a probe printed for a stylesheet whose one template writes {@code body}, and whether the JDK loaded the classes
     * of its names once the engine was made and once the stylesheet had compiled.
     */
    private static String sheet(String body) throws Exception {
        String out = output(start("-Xlog:class+load=info:stdout", "sheet", SHEET.formatted(body)));
        String names = out.lines().filter(l -> l.startsWith("names ")).findFirst().orElse(out);
        int made = out.indexOf("\nmade\n");
        assertThat(made).as(out).isPositive();
        return names + "; JDK names read: " + loaded(out.substring(0, made)) + " " + loaded(out);
    }

    /** Whether {@code log} has every class of {@link #NAME_CLASSES} loaded, or none; it is neither when only some are. */
    private static String loaded(String log) {
        long n = NAME_CLASSES.stream().filter(c -> log.contains("[class,load] " + c + " ")).count();
        return n == 0 ? "false" : n == NAME_CLASSES.size() ? "true" : "some";
    }

    /** A probe's JVM and the file it prints to. */
    private record Probe(Process process, Path out) { }

    /** A JVM with a small stack and {@code options} that runs {@link DateNamesProbe} with the arguments that follow them. */
    private static Probe start(String... options) throws Exception {
        List<String> command = new ArrayList<>(List.of(Paths.get(System.getProperty("java.home"), "bin", "java").toString(), "-Xss512k"));
        int i = 0;
        while (options[i].startsWith("-")) {
            command.add(options[i++]);
            if (options[i - 1].equals("--limit-modules")) command.add(options[i++]);
        }
        command.addAll(List.of("-cp", location(Engine.class) + java.io.File.pathSeparator + location(DateNamesProbe.class),
                DateNamesProbe.class.getName()));
        command.addAll(List.of(options).subList(i, options.length));
        Path out = java.nio.file.Files.createTempFile("date-names", ".out");
        return new Probe(new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out.toFile()).start(), out);
    }

    /** All that {@code p} printed; it must end well, within a minute. */
    private static String output(Probe p) throws Exception {
        try {
            boolean ended = p.process().waitFor(60, TimeUnit.SECONDS);
            if (!ended) p.process().destroyForcibly();
            String text = java.nio.file.Files.readString(p.out(), StandardCharsets.UTF_8);
            assertThat(ended).as("the probe ended within a minute: " + text).isTrue();
            assertThat(p.process().exitValue()).as(text).isZero();
            return text;
        } finally {
            java.nio.file.Files.deleteIfExists(p.out());
        }
    }

    /** The line {@code p} printed that starts with {@code prefix}, or all it printed when there is none. */
    private static String line(Probe p, String prefix) throws Exception {
        String out = output(p);
        return out.lines().filter(l -> l.startsWith(prefix)).findFirst().orElse(out);
    }

    private static Path location(Class<?> c) throws Exception {
        return Paths.get(c.getProtectionDomain().getCodeSource().getLocation().toURI());
    }
}
