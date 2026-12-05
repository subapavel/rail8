package dev.rail8.bench;

import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The node bench's command line (P1-10a): BenchMain's options plus --scenario and --recording; --max-in-flight (FIX-67). */
class NodeBenchMainTest {

    @Test
    void optionsAreParsedAndAnUnknownScenarioIsRefused() throws Exception {
        NodeBenchMain.Options o = NodeBenchMain.options(new String[] {"--scenario", "worker", "--recording", "metadata-only",
                "--messages", "10", "--warmup", "2", "--concurrency", "8", "--name", "w", "--out", "x/w.json", "--sync-commit", "on"});
        assertEquals(NodeBenchMain.Scenario.WORKER, o.scenario());
        assertEquals(NodeBenchMain.Recording.METADATA_ONLY, o.recording());
        assertEquals(10, o.messages());
        assertEquals(2, o.warmup());
        assertEquals(8, o.concurrency());
        assertEquals("w", o.name());
        assertEquals(Path.of("x/w.json"), o.out());
        assertTrue(o.syncCommit());

        // every scenario and recording by its CLI name
        Map<String, NodeBenchMain.Scenario> scenarios = Map.of("sync", NodeBenchMain.Scenario.SYNC, "ack", NodeBenchMain.Scenario.ACK,
                "worker", NodeBenchMain.Scenario.WORKER, "at-most-once", NodeBenchMain.Scenario.AT_MOST_ONCE);
        scenarios.forEach((cli, scenario) -> assertEquals(scenario, NodeBenchMain.options(new String[] {"--scenario", cli}).scenario(), cli));
        assertEquals(NodeBenchMain.Recording.KEEP, NodeBenchMain.options(new String[] {"--scenario", "sync", "--recording", "keep"}).recording());

        // defaults: the flow's default recording (keep) and a durable commit; off only when asked for
        NodeBenchMain.Options defaults = NodeBenchMain.options(new String[] {"--scenario", "ack"});
        assertEquals(NodeBenchMain.Recording.KEEP, defaults.recording(), "recording defaults to keep");
        assertTrue(defaults.syncCommit(), "synchronous_commit defaults to on");
        assertFalse(NodeBenchMain.options(new String[] {"--scenario", "ack", "--sync-commit", "off"}).syncCommit());

        IllegalArgumentException scenario = assertThrows(IllegalArgumentException.class,
                () -> NodeBenchMain.options(new String[] {"--scenario", "batch"}));
        assertTrue(scenario.getMessage().contains("batch"), "names the refused value: " + scenario.getMessage());
        for (String known : new String[] {"sync", "ack", "worker", "at-most-once"})
            assertTrue(scenario.getMessage().contains(known), "names the known scenarios: " + scenario.getMessage());

        IllegalArgumentException recording = assertThrows(IllegalArgumentException.class,
                () -> NodeBenchMain.options(new String[] {"--scenario", "sync", "--recording", "all"}));
        assertTrue(recording.getMessage().contains("all"), "names the refused value: " + recording.getMessage());

        // the run refuses an unknown scenario before it touches a database (nothing listens on port 1)
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> NodeBenchMain.run(new String[] {
                "--host", "127.0.0.1", "--port", "1", "--scenario", "batch", "--messages", "1", "--warmup", "0"}));
        assertTrue(refused.getMessage().contains("batch"), refused.getMessage());

        // --step passthrough|xslt|mapping, default passthrough
        assertEquals(NodeBenchMain.Step.XSLT, NodeBenchMain.options(new String[] {"--scenario", "worker", "--step", "xslt"}).step());
        assertEquals(NodeBenchMain.Step.MAPPING, NodeBenchMain.options(new String[] {"--scenario", "worker", "--step", "mapping"}).step());
        assertEquals(NodeBenchMain.Step.PASSTHROUGH, NodeBenchMain.options(new String[] {"--scenario", "worker", "--step", "passthrough"}).step());
        assertEquals(NodeBenchMain.Step.PASSTHROUGH, defaults.step(), "the step defaults to passthrough");
        IllegalArgumentException step = assertThrows(IllegalArgumentException.class,
                () -> NodeBenchMain.options(new String[] {"--scenario", "worker", "--step", "xquery"}));
        assertTrue(step.getMessage().contains("xquery"), "names the refused value: " + step.getMessage());

        // --scenario is required
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> NodeBenchMain.options(new String[] {"--recording", "keep", "--messages", "10"}));
        assertTrue(missing.getMessage().contains("--scenario"), "names the missing option: " + missing.getMessage());

        // BenchMain's argument rules hold: a stray word is refused
        assertThrows(IllegalArgumentException.class, () -> NodeBenchMain.options(new String[] {"scenario", "sync"}));
    }

    @Test
    void maxInFlightDefaultsToSixtyFourTimesTheConcurrencyForSyncAndToTheConcurrencyOtherwise() throws IOException {
        NodeBenchMain.Options sync = NodeBenchMain.options(new String[] {"--scenario", "sync", "--concurrency", "8"});
        assertEquals(512, NodeBenchMain.inFlight(sync), "sync: 64 x 8");
        assertEquals(512, flowLimit(sync), "the bench flow's limit is the run's");
        assertEquals(4096, NodeBenchMain.inFlight(NodeBenchMain.options(new String[] {"--scenario", "sync"})), "64 x the default 64");
        NodeBenchMain.Options ack = NodeBenchMain.options(new String[] {"--scenario", "ack", "--concurrency", "8"});
        assertEquals(8, NodeBenchMain.inFlight(ack), "at-least-once: the concurrency");
        assertEquals(8, flowLimit(ack));
        NodeBenchMain.Options atMostOnce = NodeBenchMain.options(new String[] {"--scenario", "at-most-once", "--concurrency", "8"});
        assertEquals(8, NodeBenchMain.inFlight(atMostOnce), "at-most-once: the concurrency, so its runs' calls fit the partner's pool");
        assertEquals(8, flowLimit(atMostOnce));
    }

    @Test
    void anAtMostOnceRunThePartnerNeverReceivedCountsAsAnError() {
        LatencyStats latency = new LatencyStats(10);
        for (int i = 0; i < 10; i++) latency.record(1_000_000);
        NodeBenchMain.Window answered = new NodeBenchMain.Window(latency, 2, 1, 5, null);   // 7 accepted

        NodeBenchMain.Window all = NodeBenchMain.Harness.withDropped(answered, 7, 9);
        assertEquals(2, all.refused());
        assertEquals(1, all.errors(), "every accepted run reached the partner");
        assertEquals(9, all.elapsedNanos(), "the window's length is the one given, not the load's");

        NodeBenchMain.Window dropped = NodeBenchMain.Harness.withDropped(answered, 4, 9);
        assertEquals(2, dropped.refused(), "the 503s stay refusals");
        assertEquals(4, dropped.errors(), "the load's error and the 3 runs the partner never received");
        assertTrue(dropped.firstFailure().contains("3 accepted runs"), dropped.firstFailure());
    }

    @Test
    void eachScenarioDeploysTheBenchFlowInItsDeliveryMode() throws IOException {
        Map<String, String> modes = Map.of("sync", "sync", "ack", "at-least-once", "worker", "at-least-once", "at-most-once", "at-most-once");
        for (Map.Entry<String, String> m : modes.entrySet()) {
            JsonObject flow = NodeBenchMainRecordingLevelTest.flowDocument(NodeBenchMain.options(new String[] {"--scenario", m.getKey()}));
            assertEquals(m.getValue(), flow.getJsonObject("delivery").getString("mode"), m.getKey());
        }
    }

    @Test
    void anExclusiveScenarioDeploysTheFeedInputsFlowBesideTheBenchFlow() throws IOException {
        Map<String, byte[]> files = NodeBenchMain.benchPackage(NodeBenchMain.options(new String[] {"--scenario", "exclusive-mixed"}), 2);
        JsonObject feed = new JsonObject(new String(files.get("endpoints/feed.yaml"), StandardCharsets.UTF_8));
        assertEquals(FeedAdapter.TYPE, feed.getString("scheme"));
        assertEquals("bench", feed.getJsonObject("config").getString("place"), "the place the input holds");
        JsonObject flow = new JsonObject(new String(files.get("flows/feed.yaml"), StandardCharsets.UTF_8));
        assertEquals("feed", flow.getJsonObject("from").getString("endpoint"));
        assertEquals("at-least-once", flow.getJsonObject("delivery").getString("mode"));
        assertTrue(files.containsKey("flows/bench.yaml"), files.keySet().toString());
        assertTrue(!NodeBenchMain.benchPackage(NodeBenchMain.options(new String[] {"--scenario", "ack"}), 2).containsKey("flows/feed.yaml"),
                "no feed input outside the exclusive scenarios");
    }

    @Test
    void aScenarioBesideTheHttpInputNeedsTwoThreadsAndNoExclusiveScenarioRunsOpenLoop() {
        IllegalArgumentException one = assertThrows(IllegalArgumentException.class,
                () -> NodeBenchMain.options(new String[] {"--scenario", "exclusive-fenced", "--concurrency", "1"}));
        assertTrue(one.getMessage().contains("--concurrency"), one.getMessage());
        assertEquals(1, NodeBenchMain.options(new String[] {"--scenario", "exclusive", "--concurrency", "1"}).concurrency(), "alone, one thread is enough");
        IllegalArgumentException open = assertThrows(IllegalArgumentException.class,
                () -> NodeBenchMain.options(new String[] {"--scenario", "exclusive", "--rate", "100"}));
        assertTrue(open.getMessage().contains("closed loop"), open.getMessage());
    }

    @Test
    void aFencedRecordThatRefusedNoDeliveryFails() {
        JsonObject fenced = new JsonObject().put("scenario", "exclusive-fenced").put("messages", 10).put("failed", 0).put("refusedBusy", 0L).put("arriveBusy", 0L);
        assertEquals(3, NodeBenchMain.exitCode(fenced), "no member was fenced: the run measured nothing it names");
        assertEquals(0, NodeBenchMain.exitCode(fenced.copy().put("refusedBusy", 4L)));
        assertEquals(0, NodeBenchMain.exitCode(fenced.copy().put("arriveBusy", 4L)), "arrivals refused at the closed gate count too");
        assertEquals(0, NodeBenchMain.exitCode(fenced.copy().put("scenario", "exclusive-mixed")), "only the fenced scenario expects refusals");
    }

    @Test
    void theFenceStallWaitsForAThirdOfTheFeedOnlyWhileTheFeedStillPushes() {
        AtomicLong accepted = new AtomicLong();
        AtomicInteger pauses = new AtomicInteger();
        assertTrue(NodeBenchMain.awaitAccepted(accepted::get, 3, () -> true, () -> accepted.addAndGet(pauses.incrementAndGet())),
                "a third reached while the feed pushes");
        assertEquals(2, pauses.get(), "it paused until the third: 1, then 1 + 2");
        assertFalse(NodeBenchMain.awaitAccepted(() -> 1, 3, () -> false, () -> { throw new AssertionError("no pause"); }),
                "a push that ended short of the third leaves nothing to wait for");
    }

    @Test
    void anExplicitMaxInFlightIsTheBenchFlowsLimit() throws IOException {
        NodeBenchMain.Options o = NodeBenchMain.options(new String[] {"--scenario", "sync", "--concurrency", "64", "--max-in-flight", "128"});
        assertEquals(128, NodeBenchMain.inFlight(o), "2c at c=64 (packet P1-10, Notes for d)");
        assertEquals(128, flowLimit(o), "the package deployed to the node carries it");
        assertEquals(1, NodeBenchMain.inFlight(NodeBenchMain.options(new String[] {"--scenario", "sync", "--max-in-flight", "1"})),
                "1 is the smallest limit taken");
    }

    @Test
    void aMaxInFlightThatIsNotAPositiveNumberIsRefusedNamingTheOptionAndTheValue() {
        for (String bad : new String[] {"0", "-5", "eight", "2.5"}) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> NodeBenchMain.options(new String[] {"--scenario", "sync", "--max-in-flight", bad}), bad);
            assertTrue(refused.getMessage() != null && refused.getMessage().contains("--max-in-flight"), "names the option: " + refused.getMessage());
            assertTrue(refused.getMessage().contains(bad), "names the value '" + bad + "': " + refused.getMessage());
        }
    }

    /** The {@code limits.maxInFlight} of {@code flows/bench.yaml} in the package the run deploys. */
    static int flowLimit(NodeBenchMain.Options o) throws IOException {
        byte[] flow = NodeBenchMain.benchPackage(o, 2).get("flows/bench.yaml");
        if (flow == null) throw new AssertionError("no flows/bench.yaml in the bench package");
        return new JsonObject(new String(flow, StandardCharsets.UTF_8)).getJsonObject("limits").getInteger("maxInFlight");
    }
}
