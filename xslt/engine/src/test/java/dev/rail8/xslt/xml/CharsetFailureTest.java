package dev.rail8.xslt.xml;

import dev.rail8.xslt.Engine;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** A charset whose thread fails to ready it, each in a fresh JVM: INTERNAL, naming the failure, and ready the next time. */
class CharsetFailureTest {

    @Test
    void a_run_whose_charset_fails_to_be_readied_ends_internal_and_the_next_run_readies_it() throws Exception {
        assertThat(probe("run")).isEqualTo("run run INTERNAL INTERNAL naming the failure; ok");
    }

    @Test
    void a_compile_whose_charset_fails_to_be_readied_ends_internal_and_the_next_compile_readies_it() throws Exception {
        assertThat(probe("compile")).isEqualTo("compile build INTERNAL naming the failure; ok");
    }

    @Test
    void a_charset_whose_thread_fails_after_the_caller_that_started_it_was_interrupted_is_readied_for_the_next_caller() throws Exception {
        assertThat(probe("interrupted")).isEqualTo("interrupted CANCELLED true ok");
    }

    /** The line a {@link CharsetFailureProbe} printed with {@code mode}; it must end well, within a minute. */
    private static String probe(String mode) throws Exception {
        Path out = java.nio.file.Files.createTempFile("charset-failure", ".out");
        try {
            Process p = new ProcessBuilder(Paths.get(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                    location(Engine.class) + java.io.File.pathSeparator + location(CharsetFailureProbe.class),
                    CharsetFailureProbe.class.getName(), mode).redirectErrorStream(true).redirectOutput(out.toFile()).start();
            boolean ended = p.waitFor(60, TimeUnit.SECONDS);
            if (!ended) p.destroyForcibly();
            String text = java.nio.file.Files.readString(out, StandardCharsets.UTF_8);
            assertThat(ended).as("the probe ended within a minute: " + text).isTrue();
            assertThat(p.exitValue()).as(text).isZero();
            return text.lines().filter(l -> l.startsWith(mode + " ")).findFirst().orElse(text);
        } finally {
            java.nio.file.Files.deleteIfExists(out);
        }
    }

    private static Path location(Class<?> c) throws Exception {
        return Paths.get(c.getProtectionDomain().getCodeSource().getLocation().toURI());
    }
}
