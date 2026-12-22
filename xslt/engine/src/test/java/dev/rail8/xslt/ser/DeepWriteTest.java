package dev.rail8.xslt.ser;

import dev.rail8.xslt.Engine;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A result serialized to a stream, each case run by {@link DeepWriteProbe} in a fresh JVM: one made deep in the run
 * reaches the stream whole, its bytes counted, and one made near the top is written as it is made. Deep in the run is
 * under nested calls of a named template, nested instructions, nested template rules, or nested levels of the built-in
 * template rules.
 */
class DeepWriteTest {

    /** The bytes of the XML declaration the result starts with; each level adds {@code <e></e>}, 7 bytes. */
    private static final int DECLARATION = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>".length();

    @Test
    void output_made_under_thousands_of_nested_templates_is_held_until_the_run_comes_back_up() throws Exception {
        // a named template that calls itself, an <e> each level, characters at the bottom
        assertThat(probe("4990", "0", "10000")).startsWith("deep ok " + (4990 * 7 + 10000 + DECLARATION) + " bytes in ");
    }

    @Test
    void output_made_under_deeply_nested_instructions_in_few_templates_is_held_until_the_run_comes_back_up() throws Exception {
        // the same template, each level's call inside nested xsl:if
        assertThat(probe("60", "300", "10000")).startsWith("deep ok " + (60 * 7 + 10000 + DECLARATION) + " bytes in ");
    }

    @Test
    void output_made_under_hundreds_of_template_rules_each_nesting_one_instruction_is_held_until_the_run_comes_back_up() throws Exception {
        // nested input, each level a template rule that applies templates, characters at the bottom in <r>
        assertThat(probe("rules", "990", "10000")).startsWith("deep ok " + (10000 + 7 + DECLARATION) + " bytes in ");
    }

    @Test
    void output_made_under_hundreds_of_levels_of_the_built_in_rules_is_held_until_the_run_comes_back_up() throws Exception {
        // nested input, each level copied by the built-in rule of shallow-copy, characters at the bottom in <r>
        assertThat(probe("copy", "990", "10000")).startsWith("deep ok " + (990 * 7 + 10000 + 7 + DECLARATION) + " bytes in ");
    }

    @Test
    void output_made_near_the_top_is_written_as_it_is_made() throws Exception {
        // one level, and more characters than one write takes
        assertThat(probe("1", "0", "100000")).isEqualTo("deep ok " + (7 + 100000 + DECLARATION) + " bytes in more than one write");
    }

    /** The line a {@link DeepWriteProbe} printed with {@code args}; it must end well, within a minute. */
    private static String probe(String... args) throws Exception {
        Path out = java.nio.file.Files.createTempFile("deep-write", ".out");
        try {
            var command = new java.util.ArrayList<>(java.util.List.of(Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
                    "-XX:+UseG1GC", "-Xmx2g", "-Xss16m", "-cp",
                    location(Engine.class) + java.io.File.pathSeparator + location(DeepWriteProbe.class), DeepWriteProbe.class.getName()));
            command.addAll(java.util.List.of(args));
            Process p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out.toFile()).start();
            boolean ended = p.waitFor(60, TimeUnit.SECONDS);
            if (!ended) p.destroyForcibly();
            String text = java.nio.file.Files.readString(out, StandardCharsets.UTF_8);
            assertThat(ended).as("the probe ended within a minute: " + text).isTrue();
            assertThat(p.exitValue()).as(text).isZero();
            return text.lines().filter(l -> l.startsWith("deep ")).findFirst().orElse(text);
        } finally {
            java.nio.file.Files.deleteIfExists(out);
        }
    }

    private static Path location(Class<?> c) throws Exception {
        return Paths.get(c.getProtectionDomain().getCodeSource().getLocation().toURI());
    }
}
