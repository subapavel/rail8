package dev.rail8.cli;

import dev.rail8.cli.CliRuns.Ran;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.rail8.cli.CliRuns.FIXTURES;
import static dev.rail8.cli.CliRuns.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code rail8 test} across calls between flows, on the {@code calls} fixture: order (sync, http) calls check (sync, direct
 * {@code /check}), which answers with the partner's reply; order then hands that answer to archive (at-least-once, direct
 * {@code /archive}), whose worker sends it to the archive after the mock's 50 ms.
 *
 * <ul>
 *   <li>The calls run for real: what check and archive send is order's case's {@code sent}, and the case settles only once
 *       archive's work row has run (flow time 50ms).</li>
 *   <li>archive's failed row and its retries are order's case's {@code dlq} and {@code retries}: two runs of 100 + 200 + 400 ms,
 *       1 s apart (2400ms), 3 + 3 retries and 1 rerun.</li>
 *   <li>A case's mock stands in for a direct endpoint: check never runs, the mock's reply goes on to archive.</li>
 *   <li>check's own test sends its fixture through a direct producer.</li>
 * </ul>
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TestCommandCallsTest {

    static final Path CALLS = FIXTURES.resolve("calls");

    @TempDir Path tmp;

    @Test
    void theFlowsAPackageCallsRunInsideTheCase() {
        Ran ran = run("test", CALLS.toString());

        assertEquals(List.of(
                "PASS check: called (flow time 0ms)",
                "PASS order: the chain (flow time 50ms)",
                "PASS order: archive down (flow time 2400ms)",
                "PASS order: check mocked (flow time 50ms)",
                "4 cases: 4 passed, 0 failed"), ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /**
     * Flows of {@code schemaVersion: 2}: a sender without a connection takes the case's send, a call of another flow is keyed
     * {@code direct:<address>} and runs for real, or the mock of that key stands in for it, and a send through a connection is
     * keyed by the connection's key.
     */
    @Test
    void flowsOfSchemaVersion2CallByAddressAndSendByConnection() {
        Ran ran = run("test", FIXTURES.resolve("calls-v2").toString());

        assertEquals(List.of(
                "PASS check: called (flow time 0ms)",
                "PASS order: the chain (flow time 0ms)",
                "PASS order: check mocked (flow time 0ms)",
                "3 cases: 3 passed, 0 failed"), ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /**
     * A mock that fails a send of a flow of {@code schemaVersion: 2} on a retry condition, {@code fail: {on, code}}, is decided by
     * the send step's {@code retryOn}: a 404 outside its status codes parks at once, sent once and never retried; a 503 within
     * them is tried again in place, run again a second later and tried again in place there: four sends, three retries.
     */
    @Test
    void aMockFailingOnARetryConditionIsDecidedByTheStepsRetryOn() throws IOException {
        Path pkg = CliRuns.copy(FIXTURES.resolve("calls-v2"), tmp.resolve("calls-v2"));
        CliRuns.rewrite(pkg.resolve("flows/check.yaml"), Map.of(
                "delivery: { mode: sync }\n", """
                        delivery:
                          mode: at-least-once
                          retries: { count: 1, interval: 1s }
                        retry: { attempts: 1, initial: 100ms, max: 100ms }
                        """,
                "    settings: { path: /check }\n", """
                            settings: { path: /check }
                            retryable: true
                            retryOn: [ { on: connection }, { on: timeout }, { on: status, codes: "429,500-599" } ]
                        """));
        Files.writeString(pkg.resolve("flows/check.test.yaml"), """
                schemaVersion: 2
                kind: test
                flow: check
                cases:
                  - name: not found parks at once
                    send: fixtures/order.xml
                    mocks:
                      acme/erp/rest: { fail: { on: status, code: 404 } }
                    expect:
                      sent: { acme/erp/rest: { count: 1 } }
                      dlq: 1
                      retries: 0
                  - name: unavailable is retried
                    send: fixtures/order.xml
                    mocks:
                      acme/erp/rest: { fail: { on: status, code: 503 } }
                    expect:
                      sent: { acme/erp/rest: { count: 4 } }
                      dlq: 1
                      retries: 3
                """);
        Files.delete(pkg.resolve("flows/order.test.yaml"));

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "PASS check: not found parks at once (flow time 0ms)",
                "PASS check: unavailable is retried (flow time 1200ms)",
                "2 cases: 2 passed, 0 failed"), ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /**
     * A package that holds both shapes: the flows of {@code schemaVersion: 1} that call each other through {@code direct}
     * endpoints, beside a flow of {@code schemaVersion: 2} fed by {@code direct}. Every case deploys the whole package, and each
     * test keys its calls as its own flows name them: the cases of both shapes run and pass.
     */
    @Test
    void aPackageOfBothShapesRunsTheTestsOfEach() throws IOException {
        Path pkg = CliRuns.copy(CALLS, tmp.resolve("calls"));
        Files.writeString(pkg.resolve("flows/notice.yaml"), """
                schemaVersion: 2
                kind: flow
                title: Notice
                id: notice
                version: 0.1.0
                from:
                  adapter: direct
                  settings: { address: /notice }
                delivery: { mode: sync }
                limits: { maxBodyBytes: 1048576 }
                steps:
                  - type: to
                    id: a00001
                    name: partner
                    adapter: http
                    connection: acme/erp/rest
                    settings: { path: /notice }
                """);
        Files.writeString(pkg.resolve("flows/notice.test.yaml"), """
                schemaVersion: 2
                kind: test
                flow: notice
                mocks:
                  acme/erp/rest: { reply: fixtures/ack.xml }
                cases:
                  - name: called
                    send: fixtures/order.xml
                    expect:
                      sent:
                        acme/erp/rest: { count: 1, contains: "<Id>42</Id>" }
                """);

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "PASS check: called (flow time 0ms)",
                "PASS notice: called (flow time 0ms)",
                "PASS order: the chain (flow time 50ms)",
                "PASS order: archive down (flow time 2400ms)",
                "PASS order: check mocked (flow time 50ms)",
                "5 cases: 5 passed, 0 failed"), ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /**
     * A package of {@code schemaVersion: 1} flows that call each other through {@code direct} endpoints, over a dependency whose
     * flow of {@code schemaVersion: 2} is fed by {@code direct}: the dependency deploys in every case, and the package's cases
     * run and pass.
     */
    @Test
    void aPackageOfSchemaVersion1OverADependencyOfSchemaVersion2RunsItsTests() throws IOException {
        Path deps = tmp.resolve("deps");
        Path common = DepsFixture.copy("common", deps.resolve("common"));
        Files.createDirectories(common.resolve("flows"));
        Files.writeString(common.resolve("flows/notice.yaml"), """
                schemaVersion: 2
                kind: flow
                title: Notice
                id: notice
                version: 0.1.0
                from:
                  adapter: direct
                  settings: { address: /notice }
                delivery: { mode: sync }
                limits: { maxBodyBytes: 1048576 }
                steps:
                  - type: to
                    id: a00001
                    name: partner
                    adapter: http
                    connection: acme/erp/rest
                    settings: { path: /notice }
                """);
        DepsFixture.commit(common);
        Path pkg = CliRuns.copy(CALLS, deps.resolve("calls"));
        DepsFixture.manifest(pkg, "calls", "0.1.0", "common@1.2.0");
        DepsFixture.lock(pkg, common);

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "PASS check: called (flow time 0ms)",
                "PASS order: the chain (flow time 50ms)",
                "PASS order: archive down (flow time 2400ms)",
                "PASS order: check mocked (flow time 50ms)",
                "4 cases: 4 passed, 0 failed"), ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /**
     * A {@code direct} endpoint whose address the run's environment, {@code ci}, lays over its own: its sends are still keyed by
     * its id, so the case's mock of it stands in and its sends are counted under it.
     */
    @Test
    void aDirectEndpointKeepsItsIdUnderTheEnvironmentsAddress() throws IOException {
        Path pkg = CliRuns.copy(CALLS, tmp.resolve("calls"));
        Files.writeString(pkg.resolve("endpoints/call-check.yaml"), """
                schemaVersion: 1
                kind: endpoint
                id: call-check
                scheme: direct
                direction: out
                config:
                  address: /elsewhere
                environments:
                  ci: { config: { address: /check } }
                """);

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "PASS check: called (flow time 0ms)",
                "PASS order: the chain (flow time 50ms)",
                "PASS order: archive down (flow time 2400ms)",
                "PASS order: check mocked (flow time 50ms)",
                "4 cases: 4 passed, 0 failed"), ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /** The counts of a chain are the callees' too: a case that expects other ones fails, naming what each flow did. */
    @Test
    void aCalleesSendsAndRowsFailACaseThatExpectsOthers() throws IOException {
        Path pkg = CliRuns.copy(CALLS, tmp.resolve("calls"));
        Files.writeString(pkg.resolve("flows/order.test.yaml"), """
                schemaVersion: 1
                kind: test
                flow: order
                mocks:
                  partner: { reply: fixtures/ack.xml }
                  archive: { fail: 503 }
                cases:
                  - name: wrong counts
                    send: fixtures/order.xml
                    expect:
                      sent: { call-archive: { count: 2 }, archive: { count: 1 } }
                      dlq: 0
                      retries: 0
                """);

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "PASS check: called (flow time 0ms)",
                "FAIL order: wrong counts (flow time 2400ms)",
                "  expect.sent.call-archive.count: expected 2, was 1",
                "  expect.sent.archive.count: expected 1, was 8",
                "  expect.dlq: expected 0, was 1",
                "  expect.retries: expected 0, was 7",
                "2 cases: 1 passed, 1 failed"), ran.outLines(), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /**
     * An at-most-once callee answers Accepted at once and leaves no work row: the case still waits for its run, on the timer of
     * the archive mock's 50 ms and of its retry's backoff of 100 + 200 + 400 ms (700ms, 4 sends, 3 retries, no DLQ row).
     */
    @Test
    void aCaseWaitsForAnAtMostOnceCalleeOnItsTimers() throws IOException {
        Path pkg = CliRuns.copy(CALLS, tmp.resolve("calls"));
        CliRuns.rewrite(pkg.resolve("flows/archive.yaml"), Map.of("""
                delivery:
                  mode: at-least-once
                  retries: { count: 1, interval: 1s }
                """, "delivery: { mode: at-most-once }\n"));
        Files.writeString(pkg.resolve("flows/order.test.yaml"), """
                schemaVersion: 1
                kind: test
                flow: order
                mocks:
                  partner: { reply: fixtures/ack.xml }
                  archive: { delay: 50ms }
                cases:
                  - name: the chain
                    send: fixtures/order.xml
                    expect:
                      sent: { archive: { count: 1, contains: "Ack" } }
                  - name: archive down
                    send: fixtures/order.xml
                    mocks:
                      archive: { fail: 503 }
                    expect:
                      sent: { archive: { count: 4 } }
                      dlq: 0
                      retries: 3
                """);

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "PASS check: called (flow time 0ms)",
                "PASS order: the chain (flow time 50ms)",
                "PASS order: archive down (flow time 700ms)",
                "3 cases: 3 passed, 0 failed"), ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /** A body above the called flow's maxBodyBytes (the order is 56 bytes, the limit 16) is refused by the call: the send is refused. */
    @Test
    void aSendAboveTheCalleesLimitIsRefused() throws IOException {
        Path pkg = CliRuns.copy(CALLS, tmp.resolve("calls"));
        Files.delete(pkg.resolve("flows/order.test.yaml"));
        CliRuns.rewrite(pkg.resolve("flows/check.yaml"), Map.of("maxBodyBytes: 1048576", "maxBodyBytes: 16"));

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "FAIL check: called (flow time 0ms)",
                "  send refused: not accepted (final): a body of 56 bytes is above the 16 the flow calls/check takes",
                "1 cases: 0 passed, 1 failed"), ran.outLines(), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /** The deploy checks calls as a node does: a flow that calls its own address is refused, naming the path. */
    @Test
    void aCycleOfCallsIsAProblem() throws IOException {
        Path pkg = CliRuns.copy(CALLS, tmp.resolve("calls"));
        CliRuns.rewrite(pkg.resolve("endpoints/partner.yaml"), Map.of("scheme: http", "scheme: direct",
                "  url: http://localhost:8090/partner\n  maxBodyBytes: 1048576", "  address: /check"));

        Ran ran = run("test", pkg.toString());

        assertEquals(1, ran.exit(), ran.toString());
        assertTrue(ran.problems().stream().anyMatch(l -> l.contains("cycle") && l.contains("flow 'check' -> direct /check -> flow 'check'")), ran.toString());
    }

    /**
     * A direct endpoint is judged by the real component's forms before any case runs, as a node judges it: a key no form takes
     * and a reply limit on an out endpoint that reaches no connection are each a problem, and no case runs.
     */
    @Test
    void aKeyTheNodeRefusesOnADirectEndpointIsAProblemAndNoCaseRuns() throws IOException {
        Path pkg = CliRuns.copy(CALLS, tmp.resolve("stray"));
        Path endpoint = pkg.resolve("endpoints/call-check.yaml");
        Files.writeString(endpoint, Files.readString(endpoint) + "  colour: red\n  maxBodyBytes: 5\n");

        Ran ran = run("test", pkg.toString());

        assertEquals(1, ran.exit(), ran.toString());
        assertTrue(ran.problems().contains("problem: endpoint 'call-check' config (environment ci) at '/colour': no such setting"), ran.toString());
        assertTrue(ran.problems().contains("problem: endpoint 'call-check' config (environment ci) at '/maxBodyBytes': no such setting"), ran.toString());
        assertTrue(ran.outLines().stream().noneMatch(l -> l.startsWith("PASS ") || l.startsWith("FAIL ")), "no case ran: " + ran);
    }
}
