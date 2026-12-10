package dev.rail8.cli;

import dev.rail8.cli.CliRuns.Ran;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.logging.StreamHandler;
import java.util.stream.Stream;

import static dev.rail8.cli.CliRuns.DEMO;
import static dev.rail8.cli.CliRuns.FIXTURES;
import static dev.rail8.cli.CliRuns.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2-03b1 (D-080): {@code rail8 test <dir>} — the package's problems and the dry build under env {@code ci} first (any problem:
 * printed, no case runs, exit 1); then every {@code kind: test} document in path order, its cases in order, each on a fresh fake
 * runtime with one mock per shipped scheme, the case's {@code mocks} replacing the document's entry of an endpoint whole, the
 * {@code send} ingested on the flow's from endpoint, settled on virtual time (a 10 min flow-time horizon) and evaluated.
 *
 * <p>The report these tests pin (P2-03b1 test-author, within the packet), stdout only, nothing else on it:
 * <ul>
 *   <li>per case {@code PASS <flow>: <case> (flow time <d>)} or {@code FAIL <flow>: <case> (flow time <d>)}; {@code <d>} is the
 *       virtual time from the case's start to its end in the schema's duration notation — the largest of {@code h}, {@code m},
 *       {@code s}, {@code ms} that divides it exactly, {@code 0ms} for none ({@code 20ms}, {@code 1250ms}, {@code 9m}, {@code 10m});</li>
 *   <li>after a FAIL, one line per failed key in the order the case's {@code expect} lists them, {@code   expect.<key>: expected X,
 *       was Y}, where a {@code keys} entry is {@code keys.<name>} and a {@code sent} entry {@code sent.<endpoint>.count},
 *       {@code sent.<endpoint>.equals} or {@code sent.<endpoint>.contains} (count first; the value of the first send that fails);
 *       a case that did not settle prints {@code   did not settle: <what>} instead, and no key;</li>
 *   <li>last, {@code N cases: P passed, F failed}, literally (also {@code 1 cases}).</li>
 * </ul>
 * No wall time anywhere: the same package gives the same bytes on every run. Exit 0 when every case passed; 1 on a failed case, a
 * package problem ({@code problem: <text>} lines, as validate prints them, and no case line) or no test document; 2 on usage.
 *
 * <p>Flow times follow from the fixtures: mock delays and the retry backoff 100 + 200 + 400 ms (attempts 3, multiplier 2); the
 * at-least-once flow's saved message is handed off to its worker (D-121), so it runs at once, not at the worker's first tick. A
 * failed at-least-once run reruns from the ingress after its flow's {@code delivery.retries} interval (count 1, 1 s, D-135) and
 * then parks: a partner-down case is two runs of 700 ms each, 1 s apart (2400 ms), with 3 + 3 step retries and 1 rerun (retries 7).
 */
class TestCommandTest {

    /** {@code bin/rail8 test examples/demo} — CI's step. */
    static final List<String> DEMO_REPORT = List.of(
            "PASS invoice-async: domestic invoice (flow time 20ms)",
            "PASS invoice-async: foreign invoice (flow time 0ms)",
            "PASS invoice-async: partner down (flow time 2400ms)",
            "PASS invoice-sync: domestic invoice (flow time 20ms)",
            "PASS invoice-sync: foreign invoice (flow time 0ms)",
            "PASS invoice-sync: partner down (flow time 700ms)",
            "PASS order-jq: order picked and renamed (flow time 0ms)",
            "PASS order-partner: order sent on (flow time 0ms)",
            "PASS sftp-invoice: invoice file (flow time 20ms)",
            "PASS sftp-invoice: partner down (flow time 2400ms)",
            "PASS greet: a person greeted (flow time 0ms)",
            "PASS greet: a body that is no JSON (flow time 0ms)",
            "12 cases: 12 passed, 0 failed");

    /** The {@code flowtest} fixture: test documents in path order (async-order before sync-order), cases in order. */
    static final List<String> FLOWTEST_REPORT = List.of(
            "PASS async-order: partner down (flow time 2400ms)",
            "PASS async-order: happy path (flow time 250ms)",
            "PASS sync-order: happy path (flow time 300ms)",
            "PASS sync-order: partner down (flow time 750ms)",
            "4 cases: 4 passed, 0 failed");

    static final Path FLOWTEST = FIXTURES.resolve("flowtest");

    /** The {@code jq} fixture: an order mapped by a jq step, and a recursion deeper than the default under the flow's own depth. */
    static final List<String> JQ_REPORT = List.of(
            "PASS count: deeper than the default (flow time 0ms)",
            "PASS count: deeper than the flow's depth (flow time 0ms)",
            "PASS order: order mapped (flow time 0ms)",
            "PASS order: not json (flow time 0ms)",
            "4 cases: 4 passed, 0 failed");

    /** The {@code mapping} fixture: orders mapped by a mapping step, a body that is not XML, and a data error. */
    static final List<String> MAPPING_REPORT = List.of(
            "PASS orders: orders mapped (flow time 0ms)",
            "PASS orders: not xml (flow time 0ms)",
            "PASS orders: a quantity that is no decimal (flow time 0ms)",
            "3 cases: 3 passed, 0 failed");

    @TempDir Path tmp;

    /** A copy of {@code flowtest} under {@code tmp} without its test documents, with {@code docs} (file name under flows/ → text) instead. */
    static Path flowtestWith(Path tmp, Map<String, String> docs) throws IOException {
        Path pkg = CliRuns.copy(FLOWTEST, tmp.resolve("flowtest-" + System.nanoTime()));
        try (Stream<Path> flows = Files.list(pkg.resolve("flows"))) {
            for (Path doc : flows.filter(f -> f.getFileName().toString().endsWith(".test.yaml")).toList()) Files.delete(doc);
        }
        for (Map.Entry<String, String> doc : docs.entrySet()) Files.writeString(pkg.resolve("flows").resolve(doc.getKey()), doc.getValue());
        return pkg;
    }

    static boolean caseLine(String line) {
        return line.startsWith("PASS ") || line.startsWith("FAIL ") || line.matches("\\d+ cases: .*");
    }

    // --- passing packages: exit 0

    /**
     * CI's step (P2-06, GATE checks 3-5): the demo's three flows pass every case — invoice-sync (a sync flow: {@code dlq: 0,
     * status: 503, retries: 3}), invoice-async over its http door (202, one send, 503 and the DLQ) and sftp-invoice fed an SFTP
     * fixture file (one send of the transformed body, 503 and the DLQ). invoice-sync's partner-down case ends after 100 + 200 + 400 ms
     * of retries; the two at-least-once ones after two such runs 1 s apart (delivery.retries count 1): 2400 ms, retries 7.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void demoPassesEveryCaseOfTheThreeFlowsExit0() {
        Ran ran = run("test", DEMO.toString());

        assertEquals(DEMO_REPORT, ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /**
     * A flow with a jq step transforms the message end to end: the partner receives the step's compact JSON, a body that is not
     * JSON is the sender's fault (400) and nothing is sent, and a flow's {@code maxRecursionDepth} of 20 000 lets a recursion of
     * 15 000 levels pass, above the default of 10 000, while one of 30 000 fails the flow (500).
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aFlowWithAJqStepTransformsTheMessageEndToEnd() {
        Ran ran = run("test", FIXTURES.resolve("jq").toString());

        assertEquals(JQ_REPORT, ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /**
     * A flow with a mapping step runs the message end to end: the mapping file and its schemas are read from the package, the
     * partner receives the mapping's XML, a body that is not XML is the sender's fault (400) and a data error the flow's (500),
     * with nothing sent.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aFlowWithAMappingStepRunsTheMessageEndToEnd() {
        Ran ran = run("test", FIXTURES.resolve("mapping").toString());

        assertEquals(MAPPING_REPORT, ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /**
     * The witness that the two at-least-once flows of the demo really park one message when the partner fails 503: the same demo
     * with {@code dlq: 1} written {@code dlq: 0} in the two new test documents fails exactly those two cases, each saying it was 1
     * (the passing run above would also pass if the documents never asked).
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void demoPartnerDownCasesOfTheAtLeastOnceFlowsReallyParkOneMessage() throws IOException {
        Path pkg = CliRuns.copy(DEMO, tmp.resolve("demo-no-dlq"));
        for (String doc : List.of("invoice-async.test.yaml", "sftp-invoice.test.yaml")) {
            CliRuns.rewrite(pkg.resolve("flows").resolve(doc), Map.of("dlq: 1", "dlq: 0"));
        }

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "PASS invoice-async: domestic invoice (flow time 20ms)",
                "PASS invoice-async: foreign invoice (flow time 0ms)",
                "FAIL invoice-async: partner down (flow time 2400ms)",
                "  expect.dlq: expected 0, was 1",
                "PASS invoice-sync: domestic invoice (flow time 20ms)",
                "PASS invoice-sync: foreign invoice (flow time 0ms)",
                "PASS invoice-sync: partner down (flow time 700ms)",
                "PASS order-jq: order picked and renamed (flow time 0ms)",
                "PASS order-partner: order sent on (flow time 0ms)",
                "PASS sftp-invoice: invoice file (flow time 20ms)",
                "FAIL sftp-invoice: partner down (flow time 2400ms)",
                "  expect.dlq: expected 0, was 1",
                "PASS greet: a person greeted (flow time 0ms)",
                "PASS greet: a body that is no JSON (flow time 0ms)",
                "12 cases: 10 passed, 2 failed"), ran.outLines(), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /**
     * A test of a flow of {@code schemaVersion: 2} checks the settings of each send through a connection: the demo's
     * {@code sftp-invoice} expecting the path {@code /orders} where it sends to {@code /invoices} fails that case, naming the
     * connection, the setting and both values.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void theSettingsOfASendThroughAConnectionAreChecked() throws IOException {
        Path pkg = CliRuns.copy(DEMO, tmp.resolve("demo-settings"));
        CliRuns.rewrite(pkg.resolve("flows/sftp-invoice.test.yaml"), Map.of("settings: { path: /invoices }", "settings: { path: /orders }"));

        Ran ran = run("test", pkg.toString());

        List<String> lines = ran.outLines();
        int at = lines.indexOf("FAIL sftp-invoice: invoice file (flow time 20ms)");
        assertTrue(at >= 0, ran.toString());
        assertEquals("  expect.sent.acme/erp/rest.settings.path: expected /orders, was /invoices", lines.get(at + 1), ran.toString());
        assertEquals("12 cases: 11 passed, 1 failed", lines.getLast(), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /** A sync and an at-least-once flow, a happy path and a partner down each: every expectation of the fixture holds. */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void flowtestPassesEveryCaseExit0() {
        Ran ran = run("test", FLOWTEST.toString());

        assertEquals(FLOWTEST_REPORT, ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    // --- failing expectations: expected X, was Y; exit 1

    /** Each failed key once, with what the case expected and what it was; a case whose expectations hold still passes; the summary counts both. */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void failedExpectationPrintsExpectedAndWasExit1() {
        Ran ran = run("test", FIXTURES.resolve("failing").toString());

        assertEquals(List.of(
                "FAIL invoice-sync: domestic invoice (flow time 20ms)",
                "  expect.sent.partner-domestic.equals: expected 4712, was 4711",
                "  expect.steps: expected 5, was 6",
                "PASS invoice-sync: foreign invoice (flow time 0ms)",
                "FAIL invoice-sync: partner down (flow time 700ms)",
                "  expect.status: expected 502, was 503",
                "  expect.retries: expected 2, was 3",
                "3 cases: 1 passed, 2 failed"), ran.outLines(), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /**
     * Async, partner down: the sender has its 202 at once, the worker's send fails the first try and 3 step retries (4 sends), the
     * run is retried once from the ingress 1 s later (delivery.retries count 1) with 4 more sends, then the message is parked once:
     * 8 sends of the one message, retries 3 + 3 + 1 = 7, flow time 700 + 1000 + 700 ms. The wrong expectations make the report
     * show what the case observed.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void asyncPartnerDownParksOnce() throws IOException {
        Path pkg = flowtestWith(tmp, Map.of("async-order.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: async-order
                mocks:
                  partner: { reply: fixtures/ack.xml, delay: 250ms }
                cases:
                  - name: partner down
                    send: fixtures/order.xml
                    mocks:
                      partner: { fail: 503 }
                    expect:
                      status: 200
                      dlq: 0
                      retries: 0
                      sent:
                        partner: { count: 1 }
                """));

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "FAIL async-order: partner down (flow time 2400ms)",
                "  expect.status: expected 200, was 202",
                "  expect.dlq: expected 0, was 1",
                "  expect.retries: expected 0, was 7",
                "  expect.sent.partner.count: expected 1, was 8",
                "1 cases: 0 passed, 1 failed"), ran.outLines(), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /** Async, the partner answers after 250 ms: 202, three steps recorded (ingress, extractKey, partner), one send, nothing parked. */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void asyncHappyPath() throws IOException {
        Path pkg = flowtestWith(tmp, Map.of("async-order.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: async-order
                mocks:
                  partner: { reply: fixtures/ack.xml, delay: 250ms }
                cases:
                  - name: happy path
                    send: fixtures/order.xml
                    expect:
                      status: 201
                      steps: 2
                      dlq: 1
                      sent:
                        partner: { count: 2, xpath: /Order/Id, equals: "41" }
                """));

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "FAIL async-order: happy path (flow time 250ms)",
                "  expect.status: expected 201, was 202",
                "  expect.steps: expected 2, was 3",
                "  expect.dlq: expected 1, was 0",
                "  expect.sent.partner.count: expected 2, was 1",
                "  expect.sent.partner.equals: expected 41, was 42",
                "1 cases: 0 passed, 1 failed"), ran.outLines(), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /**
     * A case starts from nothing: after a partner-down case (8 sends of message m-1 over two runs, one DLQ row) the next case's mocks, stores,
     * ids and clock are fresh — it sees one send, no retry, no DLQ row, and its flow time starts at zero again.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void casesAreIsolated() throws IOException {
        Path pkg = flowtestWith(tmp, Map.of("async-order.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: async-order
                mocks:
                  partner: { reply: fixtures/ack.xml, delay: 250ms }
                cases:
                  - name: partner down
                    send: fixtures/order.xml
                    mocks:
                      partner: { fail: 503 }
                    expect: { dlq: 1, retries: 7 }
                  - name: after it
                    send: fixtures/order.xml
                    expect:
                      dlq: 9
                      retries: 9
                      sent:
                        partner: { count: 9 }
                """));

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "PASS async-order: partner down (flow time 2400ms)",
                "FAIL async-order: after it (flow time 250ms)",
                "  expect.dlq: expected 9, was 0",
                "  expect.retries: expected 9, was 0",
                "  expect.sent.partner.count: expected 9, was 1",
                "2 cases: 1 passed, 1 failed"), ran.outLines(), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /**
     * A case's {@code mocks} entry replaces the document's entry of that endpoint whole (partner: no 250 ms delay left, 50 + 100 +
     * 200 + 400 = 750 ms; merged it would be 1750 ms), keeps the document's entries of the other endpoints (archive's 50 ms;
     * without it 700 ms), and changes nothing for the next case (300 ms = 50 + 250, status 200).
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void caseMocksReplaceTheDocumentEntry() throws IOException {
        Path pkg = flowtestWith(tmp, Map.of("sync-order.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: sync-order
                mocks:
                  archive: { delay: 50ms }
                  partner: { reply: fixtures/ack.xml, delay: 250ms }
                cases:
                  - name: partner entry replaced
                    send: fixtures/order.xml
                    mocks:
                      partner: { fail: 503 }
                    expect: { status: 503 }
                  - name: document entries again
                    send: fixtures/order.xml
                    expect: { status: 200 }
                """));

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "PASS sync-order: partner entry replaced (flow time 750ms)",
                "PASS sync-order: document entries again (flow time 300ms)",
                "2 cases: 2 passed, 0 failed"), ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /**
     * Virtual time jumps 9 minutes for the partner that answers then (PASS); the one that answers after 11 minutes is beyond the
     * 10 min horizon: FAIL at flow time 10m, "did not settle", no expectation evaluated, and the next line is the summary.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void beyondTheHorizonFails() {
        Ran ran = run("test", FIXTURES.resolve("never-settles").toString());

        List<String> lines = ran.outLines();
        assertEquals(4, lines.size(), ran.toString());
        assertEquals("PASS hang: answers after 9 minutes (flow time 9m)", lines.get(0), ran.toString());
        assertEquals("FAIL hang: answers after 11 minutes (flow time 10m)", lines.get(1), ran.toString());
        assertTrue(lines.get(2).startsWith("  did not settle: "), ran.toString());
        assertEquals("2 cases: 1 passed, 1 failed", lines.get(3), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /**
     * The flow time is printed in the largest of {@code h}, {@code m}, {@code s}, {@code ms} that divides it exactly: the slow
     * partner of the never-settles fixture (a sync flow, so the flow time is its delay) answering after 2 s, 60 s, 1500 ms, 0 ms.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void flowTimeIsPrintedInTheLargestExactUnit() throws IOException {
        Path pkg = CliRuns.copy(FIXTURES.resolve("never-settles"), tmp.resolve("units"));
        Files.writeString(pkg.resolve("flows/hang.test.yaml"), """
                schemaVersion: 1
                kind: test
                flow: hang
                cases:
                  - name: whole seconds
                    send: fixtures/ping.xml
                    mocks: { slow: { delay: 2s } }
                    expect: { status: 200 }
                  - name: sixty seconds
                    send: fixtures/ping.xml
                    mocks: { slow: { delay: 60s } }
                    expect: { status: 200 }
                  - name: milliseconds
                    send: fixtures/ping.xml
                    mocks: { slow: { delay: 1500ms } }
                    expect: { status: 200 }
                  - name: no time
                    send: fixtures/ping.xml
                    mocks: { slow: { delay: 0ms } }
                    expect: { status: 200 }
                """);

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "PASS hang: whole seconds (flow time 2s)",
                "PASS hang: sixty seconds (flow time 1m)",
                "PASS hang: milliseconds (flow time 1500ms)",
                "PASS hang: no time (flow time 0ms)",
                "4 cases: 4 passed, 0 failed"), ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /**
     * {@code sent.<endpoint>}: {@code xpath} with {@code equals} or {@code contains} on its value, without xpath on the UTF-8
     * body; it must hold for every send — {@code twice} sends the order, then the archive's reply {@code <Ack/>}, to the partner,
     * so a check that holds for one of the two sends only fails, whichever of them it is.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void sentXpathEqualsAndContains() throws IOException {
        Map<String, String> docs = new LinkedHashMap<>();
        docs.put("sync-order.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: sync-order
                cases:
                  - name: xpath equals
                    send: fixtures/order.xml
                    expect: { sent: { partner: { xpath: /Order/Customer, equals: Acme Corp } } }
                  - name: xpath contains
                    send: fixtures/order.xml
                    expect: { sent: { partner: { xpath: /Order/Customer, contains: Acme } } }
                  - name: body equals
                    send: fixtures/order.xml
                    expect: { sent: { partner: { equals: "<Order><Id>42</Id><Customer>Acme Corp</Customer></Order>" } } }
                  - name: body contains
                    send: fixtures/order.xml
                    expect: { sent: { partner: { contains: "<Customer>Acme" } } }
                  - name: xpath equals is not contains
                    send: fixtures/order.xml
                    expect: { sent: { partner: { xpath: /Order/Customer, equals: Acme } } }
                  - name: xpath contains fails
                    send: fixtures/order.xml
                    expect: { sent: { partner: { xpath: /Order/Customer, contains: Zeta } } }
                  - name: body equals fails
                    send: fixtures/order.xml
                    expect: { sent: { partner: { equals: "<Order/>" } } }
                  - name: body contains fails
                    send: fixtures/order.xml
                    expect: { sent: { partner: { contains: "<Id>41</Id>" } } }
                """);
        docs.put("twice.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: twice
                mocks:
                  archive: { reply: fixtures/ack.xml }
                cases:
                  - name: both sends hold
                    send: fixtures/order.xml
                    expect: { sent: { partner: { count: 2, xpath: "count(/*)", equals: "1" } } }
                  - name: the second send differs
                    send: fixtures/order.xml
                    expect: { sent: { partner: { xpath: "name(/*)", equals: Order } } }
                  - name: the first send differs
                    send: fixtures/order.xml
                    expect: { sent: { partner: { xpath: "name(/*)", equals: Ack } } }
                """);
        Path pkg = flowtestWith(tmp, docs);

        Ran ran = run("test", pkg.toString());

        List<String> lines = ran.outLines();
        assertEquals(List.of(
                "PASS sync-order: xpath equals (flow time 0ms)",
                "PASS sync-order: xpath contains (flow time 0ms)",
                "PASS sync-order: body equals (flow time 0ms)",
                "PASS sync-order: body contains (flow time 0ms)",
                "FAIL sync-order: xpath equals is not contains (flow time 0ms)",
                "  expect.sent.partner.equals: expected Acme, was Acme Corp",
                "FAIL sync-order: xpath contains fails (flow time 0ms)",
                "  expect.sent.partner.contains: expected Zeta, was Acme Corp",
                "FAIL sync-order: body equals fails (flow time 0ms)",
                "  expect.sent.partner.equals: expected <Order/>, was <Order><Id>42</Id><Customer>Acme Corp</Customer></Order>",
                "FAIL sync-order: body contains fails (flow time 0ms)",
                "  expect.sent.partner.contains: expected <Id>41</Id>, was <Order><Id>42</Id><Customer>Acme Corp</Customer></Order>",
                "PASS twice: both sends hold (flow time 0ms)",
                "FAIL twice: the second send differs (flow time 0ms)",
                "  expect.sent.partner.equals: expected Order, was Ack",
                "FAIL twice: the first send differs (flow time 0ms)",
                "  expect.sent.partner.equals: expected Ack, was Order",
                "11 cases: 5 passed, 6 failed"), lines, ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /**
     * A flow that calls a local process runs the process's steps where the call stands, inside the same message: its history has
     * a row for the ingress, each of the process's two steps and the send, the process's key is the message's, and the process's
     * send reached its mock.
     */
    @Test
    void aFlowThatCallsALocalProcessRunsItsStepsInsideTheMessage() throws IOException {
        Map<String, String> docs = new LinkedHashMap<>();
        docs.put("sync-order.yaml", """
                schemaVersion: 1
                kind: flow
                title: Sync order
                id: sync-order
                version: 0.1.0
                from: { endpoint: in-sync }
                delivery: { mode: sync }
                recording: { level: all, payload: keep }
                limits: { maxBodyBytes: 1048576 }
                steps:
                  - { type: process, id: a00002, name: prepare, process: keyAndArchive }
                  - { type: to, id: a00003, name: partner, endpoint: partner }
                processes:
                  keyAndArchive:
                    steps:
                      - { type: extractKey, id: a00004, name: orderId, key: orderId, xpath: /Order/Id }
                      - { type: to, id: a00005, name: archive, endpoint: archive }
                """);
        docs.put("sync-order.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: sync-order
                cases:
                  - name: happy path
                    send: fixtures/order.xml
                    expect:
                      status: 200
                      steps: 4
                      keys: { orderId: "42" }
                      sent: { archive: { count: 1, contains: "<Id>42</Id>" }, partner: { count: 1 } }
                """);
        Path pkg = flowtestWith(tmp, docs);

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of("PASS sync-order: happy path (flow time 0ms)", "1 cases: 1 passed, 0 failed"), ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    // --- problems: printed, no case runs, exit 1

    /**
     * A package problem stops the run before any case: broken-xslt's flow does not build; env-overlay with its overlay moved to
     * {@code ci} is valid in dev (validate exits 0) and refused by the dry build under {@code ci}, the environment test runs in.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void packageProblemRunsNoCaseExit1() throws IOException {
        Ran broken = run("test", FIXTURES.resolve("broken-xslt").toString());

        assertEquals(1, broken.exit(), broken.toString());
        assertTrue(broken.problems().stream().anyMatch(l -> l.startsWith("problem: flow 'invoice-sync' does not build: ")), broken.toString());
        assertTrue(broken.outLines().stream().noneMatch(TestCommandTest::caseLine), "no case ran: " + broken);

        Path ciOnly = CliRuns.copy(FIXTURES.resolve("env-overlay"), tmp.resolve("ci-only"));
        CliRuns.rewrite(ciOnly.resolve("endpoints/partner-foreign.yaml"), Map.of("  prod:", "  ci:"));
        assertEquals(0, run("validate", ciOnly.toString()).exit(), "valid in dev: the problem below is ci's");

        Ran ci = run("test", ciOnly.toString());

        assertEquals(1, ci.exit(), ci.toString());
        assertFalse(ci.problems().isEmpty(), ci.toString());
        assertTrue(ci.problems().stream().allMatch(l -> l.startsWith("problem: endpoint 'partner-foreign' config (environment ci) at '/poolSize': ")), ci.toString());
        assertTrue(ci.outLines().stream().noneMatch(TestCommandTest::caseLine), "no case ran: " + ci);
    }

    /**
     * {@code recorded} and {@code script} behaviours are not implemented yet: a problem naming the behaviour, no case runs, exit 1 —
     * in the document's {@code mocks} and in a case's alike.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void recordedOrScriptIsAProblem() throws IOException {
        record Variant(String name, String behaviour, String from, String to) {}
        List<Variant> variants = List.of(
                new Variant("document-recorded", "recorded", "partner-foreign: { reply: fixtures/partner-ack.xml }", "partner-foreign: { recorded: m-1 }"),
                new Variant("document-script", "script", "partner-foreign: { reply: fixtures/partner-ack.xml }", "partner-foreign: { script: fixtures/partner.groovy }"),
                new Variant("case-recorded", "recorded", "partner-domestic: { fail: 503 }", "partner-domestic: { recorded: m-1 }"));
        List<String> seen = new ArrayList<>();
        for (Variant v : variants) {
            Path pkg = CliRuns.copy(DEMO, tmp.resolve(v.name()));
            CliRuns.rewrite(pkg.resolve("flows/invoice-sync.test.yaml"), Map.of(v.from(), v.to()));

            Ran ran = run("test", pkg.toString());

            assertEquals(1, ran.exit(), v + ": " + ran);
            assertTrue(ran.problems().stream().anyMatch(l -> l.contains(v.behaviour()) && l.contains("not implemented yet")), v + ": " + ran);
            assertTrue(ran.outLines().stream().noneMatch(TestCommandTest::caseLine), "no case ran: " + v + ": " + ran);
            seen.add(v.name());
        }
        assertEquals(3, seen.size());
    }

    // --- the send

    /**
     * A {@code send} above the flow's {@code maxBodyBytes} (the order is 56 bytes, the limit 16) is refused by the mock's ingest as
     * the door refuses it: the case fails at once — the case line, at least one indented line saying why, the summary — and the
     * expectations, which would hold for a message that never ran ({@code dlq: 0}), do not make it pass.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void sendAboveMaxBodyBytesFailsTheCase() throws IOException {
        Path pkg = flowtestWith(tmp, Map.of("sync-order.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: sync-order
                cases:
                  - name: too large
                    send: fixtures/order.xml
                    expect: { dlq: 0 }
                """));
        CliRuns.rewrite(pkg.resolve("flows/sync-order.yaml"), Map.of("maxBodyBytes: 1048576", "maxBodyBytes: 16"));
        assertEquals(56, Files.size(pkg.resolve("fixtures/order.xml")), "fixture: the order is above the limit");

        Ran ran = run("test", pkg.toString());

        List<String> lines = ran.outLines();
        assertTrue(lines.size() >= 3, ran.toString());
        assertEquals("FAIL sync-order: too large (flow time 0ms)", lines.getFirst(), ran.toString());
        assertTrue(lines.subList(1, lines.size() - 1).stream().allMatch(l -> l.startsWith("  ")), "why, indented: " + ran);
        assertEquals("1 cases: 0 passed, 1 failed", lines.getLast(), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /**
     * A flow from a connection of the sftp adapter, which receives in rounds, runs on that adapter's in-memory mock — the send
     * waiting for the first round, the partner (http) mocked beside it — and passes.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aFlowFromSftpRunsOnTheSftpMock() throws IOException {
        Path pkg = withSftpFlow(flowtestWith(tmp, Map.of("from-sftp.test.yaml", """
                schemaVersion: 2
                kind: test
                flow: from-sftp
                cases:
                  - name: dropped order
                    send: fixtures/order.xml
                    expect:
                      steps: 2
                      sent:
                        shop/rest: { count: 1, contains: "<Id>42</Id>" }
                """)));

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "PASS from-sftp: dropped order (flow time 0ms)",
                "1 cases: 1 passed, 0 failed"), ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /**
     * {@code pkg} with the at-most-once flow {@code from-sftp} of {@code schemaVersion: 2} from the sftp connection
     * {@code shop/inbox}, read every 10 s, to the http connection {@code shop/rest}.
     */
    static Path withSftpFlow(Path pkg) throws IOException {
        Files.writeString(pkg.resolve("flows/from-sftp.yaml"), """
                schemaVersion: 2
                kind: flow
                title: From sftp
                id: from-sftp
                version: 0.1.0
                from:
                  adapter: sftp
                  connection: shop/inbox
                  settings: { dir: /inbox }
                  schedule: { every: 10s }
                delivery:
                  mode: at-most-once
                limits:
                  maxBodyBytes: 1048576
                  maxInFlight: 4
                  maxInFlightBytes: 4194304
                steps:
                  - type: to
                    id: a00001
                    name: partner
                    adapter: http
                    connection: shop/rest
                    settings: { path: /orders }
                """);
        return pkg;
    }

    /**
     * {@code expect.status} is the http door's answer: on a flow whose from is not http (an sftp connection here) it is a
     * problem — the package is valid (validate exits 0) — and no case runs, the sync-order case beside it neither.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void statusOnANonHttpFromIsAProblem() throws IOException {
        Path pkg = withSftpFlow(flowtestWith(tmp, Map.of(
                "from-sftp.test.yaml", """
                        schemaVersion: 2
                        kind: test
                        flow: from-sftp
                        cases:
                          - name: dropped order
                            send: fixtures/order.xml
                            expect: { status: 200 }
                        """,
                "sync-order.test.yaml", """
                        schemaVersion: 1
                        kind: test
                        flow: sync-order
                        cases:
                          - name: happy path
                            send: fixtures/order.xml
                            expect: { steps: 4 }
                        """)));
        Ran valid = run("validate", pkg.toString());
        assertEquals(0, valid.exit(), "the package itself is valid: " + valid);

        Ran ran = run("test", pkg.toString());

        assertEquals(1, ran.exit(), ran.toString());
        assertTrue(ran.problems().stream().anyMatch(l -> l.contains("status")), ran.toString());
        assertTrue(ran.outLines().stream().noneMatch(TestCommandTest::caseLine), "no case ran: " + ran);
    }

    /** A valid package without a test document has nothing to pass: exit 1, said on stdout. */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void noTestDocumentExit1() {
        assertEquals(0, run("validate", FIXTURES.resolve("tree").toString()).exit(), "tree is a valid package");

        Ran ran = run("test", FIXTURES.resolve("tree").toString());

        assertEquals(1, ran.exit(), ran.toString());
        assertTrue(ran.outLines().stream().anyMatch(l -> l.contains("no test document")), ran.toString());
        assertTrue(ran.outLines().stream().noneMatch(TestCommandTest::caseLine), ran.toString());
    }

    /** Usage: no directory, a directory that does not exist, or a second one: usage on stderr, nothing on stdout, exit 2. */
    @Test
    void missingDirExit2() {
        for (String[] args : List.of(new String[] {"test"}, new String[] {"test", tmp.resolve("absent").toString()},
                new String[] {"test", DEMO.toString(), FLOWTEST.toString()})) {
            Ran ran = run(args);

            assertEquals(2, ran.exit(), ran.toString());
            assertEquals("", ran.out(), ran.toString());
            assertFalse(ran.err().isBlank(), "usage on stderr: " + ran);
        }
    }

    /** {@code test} is a command now: the usage {@code help} prints names it with its argument. */
    @Test
    void helpNamesTheTestCommand() {
        Ran ran = run("help");

        assertEquals(0, ran.exit(), ran.toString());
        assertTrue(ran.outLines().stream().anyMatch(l -> l.strip().startsWith("test <dir>")), "the usage names `test <dir>`: " + ran);
    }

    // --- determinism

    /** Virtual time, fresh runtimes and no wall time in the report: 100 runs of the same package print the same bytes. */
    @Test
    @Timeout(value = 900, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void hundredRunsGiveTheSameReport() {
        List<String> differing = new ArrayList<>();
        for (int i = 1; i <= 100; i++) {
            Ran ran = run("test", FLOWTEST.toString());
            if (ran.exit() != 0 || !ran.outLines().equals(FLOWTEST_REPORT)) differing.add("run " + i + ": " + ran);
        }
        assertEquals(List.of(), differing, "every run prints " + FLOWTEST_REPORT);
    }

    /**
     * What the node logs during a case — a WARNING per failed attempt of the partner-down cases — reaches a stream handler of the
     * root logger through the runner's watch, which keeps the clock still while a write waits: as each record is published, the
     * handler is off the root logger, its watching stand-in on it; after the run it is back.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void theNodesLogRecordsReachAStreamHandlerThroughTheWatch() {
        Logger root = Logger.getLogger("");
        List<String> direct = new CopyOnWriteArrayList<>();
        List<String> watched = new CopyOnWriteArrayList<>();
        StreamHandler probe = new StreamHandler(OutputStream.nullOutputStream(), new SimpleFormatter()) {
            @Override
            public void publish(LogRecord record) {
                (List.of(root.getHandlers()).contains(this) ? direct : watched).add(record.getLoggerName() + ": " + record.getMessage());
            }
        };
        root.addHandler(probe);
        try {
            Ran ran = run("test", FLOWTEST.toString());

            assertEquals(FLOWTEST_REPORT, ran.outLines(), ran.toString());
            assertFalse(watched.isEmpty(), "the node logged during its cases");
            assertEquals(List.of(), direct, "no record reached the handler on the root logger directly");
            assertTrue(List.of(root.getHandlers()).contains(probe), "the handler is back on the root logger after the run");
        } finally {
            root.removeHandler(probe);
        }
    }

    // --- dependencies read off-node from the repositories and commits the lock pins (DepsFixture), deployed into each case's node

    /** invoice's report when its one case passes: the partner saw what the expected stylesheet wrote. */
    static final List<String> INVOICE_PASSES = List.of("PASS to-partner: maps with common (flow time 20ms)", "1 cases: 1 passed, 0 failed");

    /**
     * Fixture witness: the invoice package with common's stylesheet copied in (no dependency) passes its case today — the report
     * the dependency cases expect is the package's own, not a guess.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void theInvoiceFixturePassesWithCommonsStylesheetCopiedIn() throws Exception {
        Path invoice = DepsFixture.copy("invoice", tmp.resolve("inline/invoice"));
        CliRuns.copy(DepsFixture.DEPS.resolve("common/xslt"), invoice.resolve("xslt"));
        DepsFixture.manifest(invoice, "invoice", "1.0.0");
        CliRuns.rewrite(invoice.resolve("flows/to-partner.yaml"), Map.of("stylesheet: common:xslt/to-partner.xsl", "stylesheet: xslt/to-partner.xsl"));

        Ran ran = run("test", invoice.toString());

        assertEquals(INVOICE_PASSES, ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /**
     * A flow of {@code schemaVersion: 2} sends through a connection, from a sender without one: its case runs, the mock of that
     * connection key took the send; exit 0. A system file of its dependency, which gives the key another adapter, is not read. A
     * system file of the package under test is a problem: no case runs; exit 1.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aFlowSendsThroughAConnectionAndOnlyASystemFileOfThePackageFailsTheRun() throws Exception {
        Path deps = tmp.resolve("deps");
        Path common = DepsFixture.copy("common", deps.resolve("common"));
        Files.createDirectories(common.resolve("systems"));
        Files.writeString(common.resolve("systems/acme-erp.yaml"), "schemaVersion: 1\nkind: system\npartner: acme\nname: erp\n"
                + "connections:\n  rest: { adapter: sftp }\n");
        DepsFixture.commit(common);
        Path invoice = DepsFixture.copy("invoice", deps.resolve("invoice"));
        Files.writeString(invoice.resolve("flows/to-partner.yaml"), """
                schemaVersion: 2
                kind: flow
                title: To partner
                id: to-partner
                version: 1.0.0
                from: { adapter: http, settings: { address: /invoice } }
                delivery: { mode: sync }
                limits: { maxBodyBytes: 1048576 }
                steps:
                  - { type: xslt, id: a00006, name: map, stylesheet: "common:xslt/to-partner.xsl" }
                  - { type: to, id: a00007, name: partner, adapter: http, connection: acme/erp/rest, settings: { path: /invoices } }
                """);
        Files.writeString(invoice.resolve("flows/to-partner.test.yaml"), """
                schemaVersion: 2
                kind: test
                flow: to-partner
                mocks:
                  acme/erp/rest: { reply: fixtures/ack.xml, delay: 20ms }
                cases:
                  - name: maps with common
                    send: fixtures/invoice.xml
                    expect:
                      status: 200
                      sent:
                        acme/erp/rest: { count: 1, settings: { path: /invoices }, xpath: /PartnerInvoice/@by, equals: common 1.2.0 }
                """);
        DepsFixture.lock(invoice, common);

        Ran ran = run("test", invoice.toString());

        assertEquals(INVOICE_PASSES, ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());

        Files.createDirectories(invoice.resolve("systems"));
        Files.writeString(invoice.resolve("systems/acme-erp.yaml"), "schemaVersion: 1\nkind: system\npartner: acme\nname: erp\n");
        Ran carried = run("test", invoice.toString());
        assertEquals(List.of("problem: systems/acme-erp.yaml: a system file: a system and its connections are set in the environment, never in a "
                + "package; delete this file"), carried.outLines(), carried.toString());
        assertEquals(1, carried.exit(), carried.toString());
    }

    /** invoice pins common 1.2.0 (the parent holds it and common 1.3.0): its case passes, common 1.2.0's XSLT and include ran. */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aPackagePinningCommon120TestsOffNode() throws Exception {
        Path invoice = DepsFixture.invoiceWithCandidates(tmp.resolve("deps"));

        Ran ran = run("test", invoice.toString());

        assertEquals(INVOICE_PASSES, ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /**
     * The witness that the case runs the pinned version: invoice pinning common 1.3.0 from {@code --deps} (the parent holds no
     * common) fails the same case, the partner having seen 1.3.0's output.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aPackagePinningCommon130MapsWithItFromTheDepsOption() throws Exception {
        Path vendor = tmp.resolve("vendor");
        DepsFixture.copy("common", vendor.resolve("common"));
        Path common130 = DepsFixture.copy("common-1.3.0", vendor.resolve("common-1.3.0"));
        Path invoice = DepsFixture.copy("invoice", tmp.resolve("work/invoice"));
        DepsFixture.manifest(invoice, "invoice", "1.0.0", "common@1.3.0");
        DepsFixture.lock(invoice, common130);

        Ran ran = run("test", invoice.toString(), "--deps", vendor.toString());

        assertEquals(List.of(
                "FAIL to-partner: maps with common (flow time 20ms)",
                "  expect.sent.partner.equals: expected common 1.2.0, was common 1.3.0",
                "1 cases: 0 passed, 1 failed"), ran.outLines(), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /**
     * Each case runs common as the commit the lock pins holds it: common committed again with another label after invoice was
     * locked, then edited without a commit, and the case still sees {@code common 1.2.0}.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aCaseRunsTheDependencyAsItsPinnedCommitHoldsIt() throws Exception {
        Path deps = tmp.resolve("deps");
        Path invoice = DepsFixture.invoiceWithCandidates(deps);
        DepsFixture.relabel(deps.resolve("common"), "committed after the lock");
        Files.writeString(deps.resolve("common/xslt/lib.xsl"), "not even XSLT");

        Ran ran = run("test", invoice.toString());

        assertEquals(INVOICE_PASSES, ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /** A lock whose content is not that of the commit it pins: the drift is a problem line, no case runs, exit 1. */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aLockDriftFailsBeforeAnyCase() throws Exception {
        Path deps = tmp.resolve("deps");
        Path invoice = DepsFixture.invoiceWithCandidates(deps);
        DepsFixture.Pin pin = DepsFixture.pinOf(deps.resolve("common"));
        String wrong = "sha256:" + "0".repeat(64);
        DepsFixture.lock(invoice, List.of(new DepsFixture.Pin(pin.name(), pin.version(), wrong, pin.repository(), pin.commit())));

        Ran ran = run("test", invoice.toString());

        assertEquals(1, ran.exit(), ran.toString());
        assertTrue(ran.problems().contains("problem: package.lock pins common@1.2.0 " + wrong + "; common at " + pin.commit() + " has " + pin.content()),
                ran.toString());
        assertTrue(ran.outLines().stream().noneMatch(TestCommandTest::caseLine), "no case ran: " + ran);
        DepsFixture.assertNoAbsolutePath(ran, tmp);
    }

    /** The folder holds no repository common (common-1.3.0 only): a problem line naming the repository and commit, no case runs, exit 1. */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aMissingRepositoryFailsBeforeAnyCase() throws Exception {
        Path pinnedElsewhere = DepsFixture.copy("common", tmp.resolve("elsewhere/common"));
        Path invoice = DepsFixture.copy("invoice", tmp.resolve("deps/invoice"));
        DepsFixture.copy("common-1.3.0", tmp.resolve("deps/common-1.3.0"));
        DepsFixture.lock(invoice, pinnedElsewhere);

        Ran ran = run("test", invoice.toString());

        assertEquals(1, ran.exit(), ran.toString());
        assertEquals(List.of("problem: dependency common@1.2.0: common at " + DepsFixture.head(pinnedElsewhere) + ": not found"), ran.problems(), ran.toString());
        assertTrue(ran.outLines().stream().noneMatch(TestCommandTest::caseLine), "no case ran: " + ran);
    }

    /** order -> ubl -> common: each case's node gets common, then ubl, then order; the case sees ubl's stylesheet output. */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aTransitiveDependencyIsDeployedLeavesFirstInEachCase() throws Exception {
        Path order = DepsFixture.orderOverUblOverCommon(tmp.resolve("deps"));

        Ran ran = run("test", order.toString());

        assertEquals(INVOICE_PASSES, ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /**
     * Common runs an http flow, served on the node's HTTP port, whose default port this case holds bound; testing invoice, which
     * depends on it, passes its case, exit 0 — the check before the cases holds common for the dry build without deploying or
     * starting it, and each case's node deploys it over the mocks and opens no HTTP port: nothing tries to listen there (a real
     * listener could not, and its refusal would be a problem line and no case).
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aDependencyWithAnHttpFlowBindsNoPortDuringTest() throws Exception {
        try (ServerSocket taken = CliRuns.holdTheDefaultHttpPort()) {
            Path invoice = DepsFixture.invoiceOverCommonWithAnHttpFlow(tmp.resolve("deps"));

            Ran ran = run("test", invoice.toString());

            assertEquals(INVOICE_PASSES, ran.outLines(), "the port is taken, the test binds nothing: " + ran);
            assertEquals(0, ran.exit(), ran.toString());
        }
    }

    /**
     * The run's copy of a folder leaves out {@code .git} at its root, a clone's repository folder or a worktree's file, and keeps
     * every other file, a {@code .git} below the root included.
     */
    @Test
    void theCopyOfAFolderLeavesOutGitAtItsRoot() throws Exception {
        Path clone = tmp.resolve("clone");
        Files.createDirectories(clone.resolve(".git/objects"));
        Files.writeString(clone.resolve(".git/config"), "[core]\n");
        Files.createDirectories(clone.resolve("flows/.git"));
        Files.writeString(clone.resolve("flows/.git/kept"), "below the root");
        Files.writeString(clone.resolve("package.yaml"), "name: x\n");
        Path worktree = tmp.resolve("worktree");
        Files.createDirectories(worktree);
        Files.writeString(worktree.resolve(".git"), "gitdir: /elsewhere\n");
        Files.writeString(worktree.resolve("package.yaml"), "name: y\n");

        Path cloneCopy = FlowTests.copy(clone, tmp.resolve("copies/clone"));
        Path worktreeCopy = FlowTests.copy(worktree, tmp.resolve("copies/worktree"));

        assertEquals(List.of("flows", "flows/.git", "flows/.git/kept", "package.yaml"), below(cloneCopy));
        assertEquals(List.of("package.yaml"), below(worktreeCopy));
    }

    /** Every path below {@code dir}, from it, in order. */
    private static List<String> below(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(p -> !p.equals(dir)).map(p -> dir.relativize(p).toString()).sorted().toList();
        }
    }

    /**
     * A run copies the package folder once, before its first case, and every case deploys and reads that copy: once the first case
     * is reported, every file of the working folder is overwritten, and the later cases pass as before.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anEditOfTheWorkingFolderDuringARunChangesNothingInIt() throws Exception {
        Path pkg = CliRuns.copy(FLOWTEST, tmp.resolve("flowtest"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<String> edited = new ArrayList<>();
        PrintStream editsAfterTheFirstCase = new PrintStream(out, true, StandardCharsets.UTF_8) {
            @Override
            public void println(String line) {
                super.println(line);
                if (edited.isEmpty() && line.startsWith("PASS ")) {
                    try (Stream<Path> walk = Files.walk(pkg)) {
                        for (Path f : walk.filter(Files::isRegularFile).toList()) {
                            Files.writeString(f, "edited during the run");
                            edited.add(f.toString());
                        }
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
            }
        };
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        int exit = Cli.run(new String[] {"test", pkg.toString()}, Map.of(), editsAfterTheFirstCase, new PrintStream(err, true, StandardCharsets.UTF_8));

        Ran ran = new Ran(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        assertFalse(edited.isEmpty(), "witness: the working folder was edited during the run");
        assertEquals("edited during the run", Files.readString(pkg.resolve("flows/sync-order.yaml")), "witness: the edit stands");
        assertEquals(FLOWTEST_REPORT, ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }
}
