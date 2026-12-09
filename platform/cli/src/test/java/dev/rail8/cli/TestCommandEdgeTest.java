package dev.rail8.cli;

import dev.rail8.cli.CliRuns.Ran;
import dev.rail8.cli.fixture.CliPlugins;
import dev.rail8.testkit.PluginJars;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static dev.rail8.cli.CliRuns.run;
import static dev.rail8.cli.TestCommandTest.flowtestWith;
import static dev.rail8.cli.TestCommandTest.withSftpFlow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@code rail8 test} does at the edges of its cases: {@code retries} per message and step (two {@code to} steps to one
 * endpoint are no retry), {@code sent} with a value check and no send (fails: was no send), an {@code xpath} that does not
 * compile (a problem), a deploy refused inside a case, a feed to an adapter that listens, {@code error} against a final Nack
 * and an Accepted answer, {@code sent} xpath over a body that is no XML, a message still running in wall time after its answer.
 */
class TestCommandEdgeTest {

    @TempDir Path tmp;

    /**
     * {@code twice} sends the one message to the partner from two steps (first, second): two sends, no retry. The failing twin
     * shows the count the runner computed (0), not a check that was skipped.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void twoToStepsToOneEndpointAreNoRetry() throws IOException {
        Path pkg = flowtestWith(tmp, Map.of("twice.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: twice
                mocks:
                  archive: { reply: fixtures/ack.xml }
                cases:
                  - name: no retry
                    send: fixtures/order.xml
                    expect: { retries: 0, sent: { partner: { count: 2 } } }
                  - name: one retry
                    send: fixtures/order.xml
                    expect: { retries: 1 }
                """));

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "PASS twice: no retry (flow time 0ms)",
                "FAIL twice: one retry (flow time 0ms)",
                "  expect.retries: expected 1, was 0",
                "2 cases: 1 passed, 1 failed"), ran.outLines(), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /**
     * A keyed flow whose partner is down: the message is parked and its key stops behind it, waiting for an operator. The case
     * settles all the same, at the flow time of the unkeyed one (700 ms + 1 s + 700 ms), and counts the park.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aKeyedMessageThatFailsForGoodSettlesWithItsKeyStopped() throws IOException {
        Path pkg = flowtestWith(tmp, Map.of("async-order.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: async-order
                cases:
                  - name: partner down
                    send: fixtures/order.xml
                    mocks:
                      partner: { fail: 503 }
                    expect: { status: 202, dlq: 1, retries: 7, sent: { partner: { count: 8 } } }
                """));
        CliRuns.rewrite(pkg.resolve("flows/async-order.yaml"), Map.of("recording:", "partitionBy: orderId\nrecording:"));

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of("PASS async-order: partner down (flow time 2400ms)", "1 cases: 1 passed, 0 failed"), ran.outLines(), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /**
     * The archive fails (not retryable): the partner is never sent to. {@code count: 0} holds; {@code equals}, {@code contains}
     * and {@code xpath} with {@code equals} on the partner's sends fail — {@code was no send} — never pass on no send at all.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aValueCheckOnNoSendFails() throws IOException {
        Path pkg = flowtestWith(tmp, Map.of("sync-order.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: sync-order
                mocks:
                  archive: { fail: 503 }
                cases:
                  - name: count zero
                    send: fixtures/order.xml
                    expect: { sent: { partner: { count: 0 }, archive: { count: 1 } } }
                  - name: equals
                    send: fixtures/order.xml
                    expect: { sent: { partner: { equals: "<Order/>" } } }
                  - name: contains
                    send: fixtures/order.xml
                    expect: { sent: { partner: { contains: "<Id>42</Id>" } } }
                  - name: xpath equals
                    send: fixtures/order.xml
                    expect: { sent: { partner: { xpath: /Order/Id, equals: "42" } } }
                """));

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "PASS sync-order: count zero (flow time 0ms)",
                "FAIL sync-order: equals (flow time 0ms)",
                "  expect.sent.partner.equals: expected <Order/>, was no send",
                "FAIL sync-order: contains (flow time 0ms)",
                "  expect.sent.partner.contains: expected <Id>42</Id>, was no send",
                "FAIL sync-order: xpath equals (flow time 0ms)",
                "  expect.sent.partner.equals: expected 42, was no send",
                "4 cases: 1 passed, 3 failed"), ran.outLines(), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /** An {@code xpath} of {@code sent} that does not compile is a problem naming the document, case and endpoint: no case runs, exit 1. */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anXpathThatDoesNotCompileIsAProblem() throws IOException {
        Path pkg = flowtestWith(tmp, Map.of("sync-order.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: sync-order
                cases:
                  - name: fine
                    send: fixtures/order.xml
                    expect: { steps: 4 }
                  - name: broken
                    send: fixtures/order.xml
                    expect: { sent: { partner: { xpath: "/Order[", equals: "42" } } }
                """));
        assertEquals(0, run("validate", pkg.toString()).exit(), "the package itself is valid");

        Ran ran = run("test", pkg.toString());

        assertEquals(1, ran.exit(), ran.toString());
        assertEquals(1, ran.problems().size(), ran.toString());
        assertTrue(ran.problems().getFirst().startsWith("problem: flows/sync-order.test.yaml: case 'broken' sent.partner.xpath does not compile: "),
                ran.toString());
        assertTrue(ran.outLines().stream().noneMatch(TestCommandTest::caseLine), "no case ran, the fine one neither: " + ran);
    }

    /**
     * A case whose node refuses the deploy — the {@code files} glob of its door, served by a plugin's component and so by the
     * platform's mock, is no glob ({@code *.{xml}: an unclosed group) over a folder that exists, so the mock consumer's start
     * throws while no check before the deploy reads the glob (the package's cross-check refuses only a missing folder) — fails
     * with the refusal's reason; the case after it, on a world of its own, still runs and passes.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aDeployRefusedInsideACaseFailsTheCaseWithItsReason(@TempDir Path plugins) throws IOException {
        PluginJars.write(plugins.resolve("acme.jar"), "1.0", List.of(CliPlugins.Acme.class.getName()), CliPlugins.classes());
        PluginJars.write(plugins.resolve("hooks.jar"), "1.0", List.of(CliPlugins.Hooks.class.getName()), CliPlugins.classes());
        Path pkg = CliRuns.copy(PluginsCommandTest.PACKAGE, tmp.resolve("plugin"));
        Files.writeString(pkg.resolve("endpoints/in-forward.yaml"), """
                schemaVersion: 1
                kind: endpoint
                id: in-forward
                scheme: hook
                direction: in
                config:
                  address: /hook/forward
                """);
        Files.writeString(pkg.resolve("flows/forward.test.yaml"), """
                schemaVersion: 1
                kind: test
                flow: forward
                cases:
                  - name: malformed glob
                    mocks:
                      in-forward: { files: "fixtures/*.{xml" }
                    expect: { sent: { partner: { count: 1 } } }
                  - name: ordered
                    send: fixtures/order.xml
                    expect: { sent: { partner: { count: 1 } } }
                """);
        assertTrue(Files.isDirectory(pkg.resolve("fixtures")), "fixture: the glob's folder exists");

        Ran ran = run("test", pkg.toString(), "--plugins", plugins.toString());

        List<String> lines = ran.outLines().stream().filter(l -> !l.startsWith("PASS dropped")).toList();
        assertEquals(4, lines.size(), ran.toString());
        assertEquals("FAIL forward: malformed glob (flow time 0ms)", lines.get(0), ran.toString());
        assertTrue(lines.get(1).startsWith("  deploy refused: "), ran.toString());
        assertTrue(lines.get(1).contains("forward") && lines.get(1).contains("*.{xml"), "the reason names the flow and the glob: " + ran);
        assertTrue(lines.get(2).startsWith("PASS forward: ordered (flow time "), ran.toString());
        assertEquals("3 cases: 2 passed, 1 failed", lines.get(3), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /**
     * An at-most-once flow answers its sender at once and runs on: its first step takes a second of wall time, a wait the case's
     * clock does not end, then it sends to the partner. The case's clock stays where it is while that message runs, so the case
     * settles once the send is made, at flow time 0, with no other timer in play.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aMessageThatRunsInWallTimeAfterItsAnswerHoldsTheClockUntilItsSend(@TempDir Path plugins) throws IOException {
        PluginJars.write(plugins.resolve("acme.jar"), "1.0", List.of(CliPlugins.Acme.class.getName()), CliPlugins.classes());
        PluginJars.write(plugins.resolve("slow.jar"), "1.0", List.of(CliPlugins.Slow.class.getName()), CliPlugins.classes());
        Path pkg = CliRuns.copy(PluginsCommandTest.PACKAGE, tmp.resolve("plugin"));
        Files.writeString(pkg.resolve("endpoints/in-slow.yaml"), """
                schemaVersion: 1
                kind: endpoint
                id: in-slow
                scheme: http
                direction: in
                config:
                  address: /slow
                """);
        Files.writeString(pkg.resolve("flows/slow.yaml"), """
                schemaVersion: 1
                kind: flow
                title: Slow
                id: slow
                version: 0.1.0
                description: Send the order to the partner after a step that takes a second of wall time.
                from:
                  endpoint: in-slow
                delivery:
                  mode: at-most-once
                limits:
                  maxBodyBytes: 1048576
                  maxInFlight: 16
                  maxInFlightBytes: 16777216
                steps:
                  - type: slow
                    id: a00001
                  - type: to
                    id: a00002
                    name: partner
                    endpoint: partner
                """);
        Files.writeString(pkg.resolve("flows/slow.test.yaml"), """
                schemaVersion: 1
                kind: test
                flow: slow
                cases:
                  - name: sent after a slow step
                    send: fixtures/order.xml
                    expect: { sent: { partner: { count: 1 } } }
                """);

        Ran ran = run("test", pkg.toString(), "--plugins", plugins.toString());

        assertTrue(ran.outLines().contains("PASS slow: sent after a slow step (flow time 0ms)"), ran.toString());
        assertEquals(0, ran.exit(), ran.toString());
    }

    /**
     * A case that feeds {@code files} to a door whose adapter listens — the http door, whose stand-in takes a case's send and
     * no file — fails before the run with the reason, naming the flow and the adapter; the case after it still runs and passes.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aFeedToAnAdapterThatListensFailsTheCase() throws IOException {
        Path pkg = flowtestWith(tmp, Map.of("sync-order.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: sync-order
                mocks:
                  partner: { reply: fixtures/ack.xml }
                cases:
                  - name: fed
                    mocks:
                      in-sync: { files: "fixtures/*.xml" }
                    expect: { sent: { partner: { count: 1 } } }
                  - name: ordered
                    send: fixtures/order.xml
                    expect: { sent: { partner: { count: 1 } } }
                """));

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "FAIL sync-order: fed (flow time 0ms)",
                "  feed refused: flow 'sync-order': adapter 'http' receives no rounds, and files or messages feed only an adapter that does",
                "PASS sync-order: ordered (flow time 0ms)",
                "2 cases: 1 passed, 1 failed"), ran.outLines(), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /**
     * The feed of a connection in rounds whose glob is no glob ({@code *.{xml}) over a folder that exists fails its case before
     * the deploy, naming the flow and the glob; the case after it, on a world of its own, still runs and passes.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aMalformedGlobOfAFeedInRoundsFailsTheCaseWithItsReason() throws IOException {
        Path pkg = withSftpFlow(flowtestWith(tmp, Map.of("from-sftp.test.yaml", """
                schemaVersion: 2
                kind: test
                flow: from-sftp
                cases:
                  - name: malformed glob
                    send: fixtures/order.xml
                    mocks:
                      shop/inbox: { files: "fixtures/*.{xml" }
                    expect: { sent: { shop/rest: { count: 1 } } }
                  - name: dropped order
                    send: fixtures/order.xml
                    expect: { sent: { shop/rest: { count: 1 } } }
                """)));

        Ran ran = run("test", pkg.toString());

        List<String> lines = ran.outLines();
        assertEquals(4, lines.size(), ran.toString());
        assertEquals("FAIL from-sftp: malformed glob (flow time 0ms)", lines.get(0), ran.toString());
        assertTrue(lines.get(1).startsWith("  feed refused: "), ran.toString());
        assertTrue(lines.get(1).contains("from-sftp") && lines.get(1).contains("*.{xml"), "the reason names the flow and the glob: " + ran);
        assertEquals("PASS from-sftp: dropped order (flow time 0ms)", lines.get(2), ran.toString());
        assertEquals("2 cases: 1 passed, 1 failed", lines.get(3), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /**
     * {@code error} reads a final Nack's reason: async-order partitioned by an order id of 300 characters is refused at the door
     * (400, D-075) — the reason contains the text, or the line shows the reason whole.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void errorReadsAFinalNacksReason() throws IOException {
        Path pkg = flowtestWith(tmp, Map.of("async-order.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: async-order
                cases:
                  - name: reason holds
                    send: fixtures/long-key.xml
                    expect: { status: 400, dlq: 0, sent: { partner: { count: 0 } }, error: "over the bound of 256 characters" }
                  - name: reason differs
                    send: fixtures/long-key.xml
                    expect: { error: "timed out" }
                """));
        CliRuns.rewrite(pkg.resolve("flows/async-order.yaml"), Map.of("recording:", "partitionBy: orderId\nrecording:"));
        Files.writeString(pkg.resolve("fixtures/long-key.xml"), "<Order><Id>" + "k".repeat(300) + "</Id><Customer>Acme Corp</Customer></Order>");

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "PASS async-order: reason holds (flow time 0ms)",
                "FAIL async-order: reason differs (flow time 0ms)",
                "  expect.error: expected timed out, was partition key of 300 characters is over the bound of 256 characters (D-075)",
                "2 cases: 1 passed, 1 failed"), ran.outLines(), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /** An Accepted answer (202) has no error: {@code error} fails with was (none). */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void errorOnAnAcceptedAnswerFailsWithNone() throws IOException {
        Path pkg = flowtestWith(tmp, Map.of("async-order.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: async-order
                mocks:
                  partner: { reply: fixtures/ack.xml, delay: 250ms }
                cases:
                  - name: accepted
                    send: fixtures/order.xml
                    expect: { status: 202, error: "503" }
                """));

        Ran ran = run("test", pkg.toString());

        assertEquals(List.of(
                "FAIL async-order: accepted (flow time 250ms)",
                "  expect.error: expected 503, was (none)",
                "1 cases: 0 passed, 1 failed"), ran.outLines(), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /**
     * {@code sent} xpath over a send whose body is no XML: the case fails, the line says the send is unreadable — the run goes on
     * to the summary (no exception out of the runner).
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void sentXpathOverABodyThatIsNoXmlIsUnreadable() throws IOException {
        Path pkg = flowtestWith(tmp, Map.of("twice.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: twice
                mocks:
                  archive: { reply: fixtures/ack.xml }
                cases:
                  - name: plain text
                    send: fixtures/plain.txt
                    expect: { sent: { partner: { count: 2, xpath: /Order/Id, equals: "42" } } }
                """));
        Files.writeString(pkg.resolve("fixtures/plain.txt"), "not xml at all");

        Ran ran = run("test", pkg.toString());

        List<String> lines = ran.outLines();
        assertEquals(3, lines.size(), ran.toString());
        assertEquals("FAIL twice: plain text (flow time 0ms)", lines.get(0), ran.toString());
        assertTrue(lines.get(1).startsWith("  expect.sent.partner.equals: expected 42, was unreadable: "), ran.toString());
        assertEquals("1 cases: 0 passed, 1 failed", lines.get(2), ran.toString());
        assertEquals(1, ran.exit(), ran.toString());
    }

    /**
     * A {@code sent} check that checks nothing is a package problem (the test schema): an xpath without equals or contains, an
     * empty entry, an empty {@code sent} — beside equals with contains, refused already. Exit 1, the problem names the test
     * document and the place, no case runs.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aSentThatChecksNothingIsAPackageProblem() throws IOException {
        record Variant(String name, String sent, String at) {}
        List<Variant> variants = List.of(
                new Variant("equals-and-contains", "{ partner: { xpath: /Order/Id, equals: \"42\", contains: \"4\" } }", "/cases/0/expect/sent/partner"),
                new Variant("xpath-alone", "{ partner: { xpath: /Order/Id } }", "/cases/0/expect/sent/partner"),
                new Variant("empty-entry", "{ partner: {} }", "/cases/0/expect/sent/partner"),
                new Variant("empty-sent", "{}", "/cases/0/expect/sent"));
        List<String> wrong = new ArrayList<>();
        for (Variant v : variants) {
            Path pkg = flowtestWith(tmp, Map.of("sync-order.test.yaml", """
                    schemaVersion: 1
                    kind: test
                    flow: sync-order
                    cases:
                      - name: vacuous
                        send: fixtures/order.xml
                        expect: { sent: %s }
                    """.formatted(v.sent())));

            Ran ran = run("test", pkg.toString());

            boolean refused = ran.exit() == 1
                    && ran.problems().stream().anyMatch(l -> l.contains("flows/sync-order.test.yaml") && l.contains("'" + v.at() + "'"))
                    && ran.outLines().stream().noneMatch(TestCommandTest::caseLine);
            if (!refused) wrong.add(v.name() + ": " + ran);
        }
        assertEquals(List.of(), wrong, "each variant: exit 1, a problem at its place, no case line");
    }

    /**
     * A {@code sent} key that names no endpoint of the package is a problem naming the test document, the case and the key:
     * exit 1, no case runs, no stack trace.
     */
    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aSentKeyNamingNoEndpointIsAProblem() throws IOException {
        Path pkg = flowtestWith(tmp, Map.of("sync-order.test.yaml", """
                schemaVersion: 1
                kind: test
                flow: sync-order
                cases:
                  - name: fine
                    send: fixtures/order.xml
                    expect: { steps: 4 }
                  - name: ghost
                    send: fixtures/order.xml
                    expect: { sent: { nowhere: { count: 0 } } }
                """));

        Ran ran = run("test", pkg.toString());

        assertEquals(1, ran.exit(), ran.toString());
        assertEquals(1, ran.problems().size(), ran.toString());
        String problem = ran.problems().getFirst();
        assertTrue(problem.contains("flows/sync-order.test.yaml") && problem.contains("nowhere")
                && (problem.contains("'ghost'") || problem.contains("/cases/1/expect/sent")), "names the document, the case and the key: " + ran);
        assertTrue(ran.outLines().stream().noneMatch(TestCommandTest::caseLine), "no case ran, the fine one neither: " + ran);
        assertTrue(!ran.err().contains("Exception") && !ran.err().contains("\tat "), "no stack trace: " + ran);
    }
}
