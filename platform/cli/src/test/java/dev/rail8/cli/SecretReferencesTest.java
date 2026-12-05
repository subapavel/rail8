package dev.rail8.cli;

import dev.rail8.cli.CliRuns.Ran;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.rail8.cli.CliRuns.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Off the node no secret is needed — {@code rail8 validate} and {@code rail8 test} resolve every well-formed
 * {@code secret://<name>} to a placeholder, with an empty environment — but the reference's syntax is checked: a malformed one is
 * a problem. The package is the {@code flowtest} fixture with its {@code partner} endpoint's URL a reference.
 */
class SecretReferencesTest {

    @TempDir Path tmp;

    /** {@code flowtest} with the {@code partner} endpoint's URL replaced by {@code url} (a YAML scalar, quoted as needed). */
    Path flowtestWithUrl(String url) throws IOException {
        Path pkg = CliRuns.copy(CliRuns.FIXTURES.resolve("flowtest"), tmp.resolve("flowtest-" + System.nanoTime()));
        CliRuns.rewrite(pkg.resolve("endpoints/partner.yaml"), Map.of("url: http://localhost:8090/partner", "url: " + url));
        return pkg;
    }

    @Test
    void validateNeedsNoSecret() throws IOException {
        Path pkg = flowtestWithUrl("secret://partner-url");

        Ran ran = run(Map.of(), "validate", pkg.toString());

        assertEquals(0, ran.exit(), "no RAIL8_SECRET_PARTNER_URL in the environment, the package is valid: " + ran);
        assertEquals(List.of(), ran.problems(), ran.toString());
    }

    /** Two references, one per endpoint: each http producer is built over the placeholder URL, no env. */
    @Test
    void validateNeedsNoSecretForTwoReferences() throws IOException {
        Path pkg = flowtestWithUrl("secret://p");
        CliRuns.rewrite(pkg.resolve("endpoints/archive.yaml"), Map.of("url: http://localhost:8090/archive", "url: secret://archive-url"));

        Ran ran = run(Map.of(), "validate", pkg.toString());

        assertEquals(0, ran.exit(), "no RAIL8_SECRET_* in the environment, the package is valid: " + ran);
        assertEquals(List.of(), ran.problems(), ran.toString());
    }

    @Test
    void validateRefusesAMalformedReference() throws IOException {
        Path pkg = flowtestWithUrl("\"secret://Bad Name\"");

        Ran ran = run(Map.of("RAIL8_SECRET_BAD_NAME", "x"), "validate", pkg.toString());

        assertEquals(1, ran.exit(), ran.toString());
        assertTrue(ran.problems().stream().anyMatch(l -> l.startsWith("problem: endpoint 'partner'") && l.contains("secret://Bad Name")),
                "a problem names the endpoint and the reference: " + ran);
    }

    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void testNeedsNoSecret() throws IOException {
        Path pkg = flowtestWithUrl("secret://partner-url");

        Ran ran = run(Map.of(), "test", pkg.toString());

        assertEquals(List.of(
                "PASS async-order: partner down (flow time 2400ms)",
                "PASS async-order: happy path (flow time 250ms)",
                "PASS sync-order: happy path (flow time 300ms)",
                "PASS sync-order: partner down (flow time 750ms)",
                "4 cases: 4 passed, 0 failed"), ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }
}
