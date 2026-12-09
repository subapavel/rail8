package dev.rail8.cli;

import dev.rail8.cli.CliRuns.Ran;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Path;
import java.util.List;

import static dev.rail8.cli.CliRuns.FIXTURES;
import static dev.rail8.cli.CliRuns.run;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code rail8 validate} and {@code rail8 test} on the {@code ways} fixture: a flow of {@code schemaVersion: 2} whose router with
 * branches holds, in one way, a mapping and a send through {@code acme/erp/rest}, in another a stylesheet and a send through
 * {@code globex/erp/rest}, and an empty {@code otherwise}. The package validates, each case deploys it to its own node, and
 * each way's send is counted at its own mock.
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TestCommandWaysTest {

    static final Path WAYS = FIXTURES.resolve("ways");

    @Test
    void aPackageWithAMappingAStylesheetAndSendsInWaysValidatesAndPassesItsTests() {
        Ran validated = run("validate", WAYS.toString());
        assertEquals(0, validated.exit(), validated.toString());

        Ran ran = run("test", WAYS.toString());

        assertEquals(List.of(
                "PASS orders: mapped (flow time 0ms)",
                "PASS orders: styled (flow time 0ms)",
                "PASS orders: otherwise (flow time 0ms)",
                "3 cases: 3 passed, 0 failed"), ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }
}
