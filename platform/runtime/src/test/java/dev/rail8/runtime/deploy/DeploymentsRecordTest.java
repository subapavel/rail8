package dev.rail8.runtime.deploy;

import dev.rail8.api.Ack;
import dev.rail8.api.Headers;
import dev.rail8.api.Runtime;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.runtime.deploy.DeployRefusedException.Kind;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.runtime.refusal.RefusalCode;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Collectors;

import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.byId;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.changed;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.reachedWhile;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.syncFlows;
import static dev.rail8.runtime.deploy.DeploymentsRedeployTest.untilWhile;
import static dev.rail8.runtime.deploy.DeploymentsTest.children;
import static dev.rail8.runtime.deploy.DeploymentsTest.joinRefused;
import static dev.rail8.runtime.deploy.DeploymentsTest.until;
import static dev.rail8.runtime.deploy.DeploymentsTest.within;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The deploy's write path. Fetch, write, check, build without problems, then phase A, phase B, then
 * {@code records.save(..).await()}, the commit point: the listing changes and the package's directories are pruned only once the
 * record is written. A failed save refuses a first deploy (500, cleaned up) and rolls a redeploy back with the problem "the deploy
 * record was not written: &lt;cause&gt;". A refused deploy writes no row. Every deploy writes one audit row, its outcome included.
 *
 * <p>Fixtures as in {@link DeploymentsTest}: {@link Doors} at the SPI boundary, in-memory message store, DLQ and work queue, a
 * fake clock — standing at {@code .123456789}, so a record's microseconds show — the package committed to a {@link GitRepos}
 * repository, and {@link Ledger} as the record store, tracing into the one log the Doors events go to.
 */
class DeploymentsRecordTest {

    static final String NODE = "node-1";
    static final Duration STOP_DEADLINE = Duration.ofSeconds(37);
    static final Instant NOW = Instant.parse("2026-10-27T09:30:00.123456789Z");

    @TempDir Path tmp;
    Path data;
    GitRepos repos;

    final FakeRuntime rt = FakeRuntime.create().withClockAt(NOW);
    final Doors doors = new Doors();
    final InMemoryMessageStore messages = new InMemoryMessageStore();
    final InMemoryDlq dlq = new InMemoryDlq();
    /** The Doors events and the record store's trace, in the order they were made. */
    final List<String> log = new CopyOnWriteArrayList<>();
    Ledger records;
    TracingTimer timer;
    Deployments deployments;

    @BeforeEach
    void wire() {
        data = tmp.resolve("data");
        repos = new GitRepos(tmp.resolve("repos"));
        doors.trace(log::add);
        records = new Ledger(log::add);
        deployments = deployments(STOP_DEADLINE);
    }

    /** The node under test, with {@code stopDeadline} as its {@code RAIL8_STOP_DEADLINE}, on {@link #timer}. */
    Deployments deployments(Duration stopDeadline) {
        Map<String, String> env = new HashMap<>();
        env.put("RAIL8_ENV", "dev");
        env.put("RAIL8_INSTALLATION", "test");
        env.put("RAIL8_NODE_ID", NODE);
        env.put("RAIL8_DATA_DIR", data.toString());
        env.put("RAIL8_STOP_DEADLINE", stopDeadline.toString());
        env.put("RAIL8_MAX_PACKAGE_BYTES", Long.toString(2L * 1024 * 1024));
        timer = new TracingTimer(rt.timer());
        Runtime runtime = new Runtime(rt.clock(), timer, rt.ids(), rt.blobs(), rt.hasher(), Map.of(Doors.SCHEME, doors));
        return new Deployments(NodeConfig.from(repos.env(env)), runtime, Map.of(Doors.SCHEME, doors), rt.clock(), timer, List.of(), List.of(), messages, dlq,
                new CountingQueue(rt.clock()), () -> 0L, records);
    }

    @AfterEach
    void releaseWhatACaseHeld() {
        doors.releaseAll();
        records.releaseAll();
    }

    // --- fixture

    /** {@code shop} {@code version}: sync flows {@code a} and {@code b} to {@code partner}; {@code a}'s yaml carries {@code aText}. */
    static PackageDraft shop(String version, String aText) {
        PackageDraft p = changed(syncFlows("a", "b"), "a", aText);
        p.manifest().put("version", version);
        return p;
    }

    /** The name of the directory {@code p} is written into: the hex of its content digest. */
    static String hex(PackageDraft p) {
        return p.content().substring("sha256:".length());
    }

    /** The deploy of {@code p}, committed to the repository {@code shop}, by the actor {@code ops}; started, not awaited. */
    OnVirtualThread.Call<DeployResult> deploying(PackageDraft p) {
        String commit = repos.commit(p);
        return OnVirtualThread.start(() -> deployments.deploy("shop", commit, Deployments.ANY, TestActors.named("ops")));
    }

    DeployResult deploy(PackageDraft p) throws Exception {
        return OnVirtualThread.join(deploying(p));
    }

    DeployRefusedException refused(PackageDraft p) throws Exception {
        return joinRefused(deploying(p), "the deploy of shop " + p.version() + " is refused");
    }

    /** The deploy of {@code commit} of the repository {@code shop} expecting {@code expect}, by the actor {@code ops}. */
    DeployResult deploy(String commit, String expect) throws Exception {
        return OnVirtualThread.call(() -> deployments.deploy("shop", commit, expect, TestActors.named("ops")));
    }

    /** The refusal of the deploy of {@code commit} of the repository {@code shop} expecting {@code expect}. */
    DeployRefusedException refused(String commit, String expect) {
        return assertThrows(DeployRefusedException.class, () -> deploy(commit, expect), "the deploy of shop at " + commit + " is refused");
    }

    /** The audit rows written, each as {@code <actor> <action> <subject> <detail>}. */
    List<String> audited() {
        return records.audited().stream().map(a -> a.actor() + " " + a.action() + " " + a.subject() + " " + a.detail().encode()).toList();
    }

    /** The author of every commit {@link GitRepos} makes, as the audit row names it. */
    static final String AUTHOR = "Rail8 test <test@rail8.invalid>";

    Path shopDir() {
        return data.resolve("packages").resolve("shop");
    }

    int mark() {
        return log.size();
    }

    List<String> since(int mark) {
        List<String> all = List.copyOf(log);
        return all.subList(mark, all.size());
    }

    static int at(List<String> events, String event) {
        int i = events.indexOf(event);
        if (i < 0) fail("no '" + event + "' in the log: " + events);
        return i;
    }

    static void assertBefore(List<String> events, String first, String then, String what) {
        assertTrue(at(events, first) < at(events, then), what + ": '" + first + "' before '" + then + "' in " + events);
    }

    /** Spins until the deploy's virtual thread is parked (it waits for something it cannot do itself); a deploy that ends first fails the case. */
    static void parked(OnVirtualThread.Call<?> d, String what) {
        untilWhile(d, () -> d.thread().getState() == Thread.State.WAITING || d.thread().getState() == Thread.State.TIMED_WAITING, what);
    }

    Ack send(Doors.Door door) throws Exception {
        return within(door.deliver(rt.ingress(door.flow(), Headers.empty(), Buffer.buffer("<order/>"))), "the answer of " + door);
    }

    /** The doors of {@code flow} that started and were not stopped since. */
    List<Doors.Door> live(String flow) {
        return doors.doors().stream().filter(d -> d.flow().equals(flow) && d.started() && !d.stopped()).toList();
    }

    static void assertProblem(DeployRefusedException refused, String... words) {
        assertTrue(refused.problems().stream().anyMatch(l -> Arrays.stream(words).allMatch(l::contains)),
                "a problem line names " + List.of(words) + ": " + refused.problems() + " (error: " + refused.error() + ")");
    }

    // --- the audit row

    @Test
    void everyDeployWritesOneAuditRowWithItsOutcome() throws Exception {
        PackageDraft v1 = shop("1.0.0", "v1");
        deploy(v1);
        assertEquals(List.of("ops deploy repository/shop {\"repository\":\"shop\",\"commit\":\"" + v1.commit() + "\",\"author\":\"" + AUTHOR
                + "\",\"expect\":\"any\",\"outcome\":\"deployed\",\"package\":\"shop\",\"version\":\"1.0.0\",\"replaces\":\"none\"}"), audited(),
                "the actor, the repository, the commit, its author as the commit holds it, the state expected, the outcome, what it replaced");

        PackageDraft broken = shop("2.0.0", "v2");
        broken.endpointDoc("b-in").getJsonObject("config").put("refuse", "port taken");   // b's consumer cannot be built: a build problem
        DeployRefusedException invalid = refused(broken);
        assertEquals(Kind.INVALID, invalid.kind(), invalid.getMessage());
        assertEquals(List.of("shop 1.0.0"), records.saves().stream().map(r -> r.name() + " " + r.version()).toList(), "a refused deploy writes no row");
        assertEquals("ops deploy repository/shop {\"repository\":\"shop\",\"commit\":\"" + broken.commit() + "\",\"author\":\"" + AUTHOR
                + "\",\"expect\":\"any\",\"outcome\":\"refused\",\"error\":\"" + invalid.error() + "\"}", audited().get(1),
                "a refused deploy is audited with the state it expected and its error");

        String next = repos.commit(shop("3.0.0", "v3"));
        assertEquals("3.0.0", OnVirtualThread.call(() -> deployments.check("shop", next, Deployments.ANY)).pkg().version(), "fixture: the check passes");
        assertEquals(List.of("shop 1.0.0"), records.saves().stream().map(r -> r.name() + " " + r.version()).toList(), "a check writes no record");
        assertEquals(2, audited().size(), "a check writes no audit row");
        assertThrows(DeployRefusedException.class, () -> OnVirtualThread.call(() -> deployments.deploy("shop", "no-such-branch", Deployments.ANY, TestActors.named("ops"))));
        assertEquals("ops deploy repository/shop {\"repository\":\"shop\",\"commit\":\"no-such-branch\",\"expect\":\"any\",\"outcome\":\"refused\",\"error\":\""
                + "shop at no-such-branch: not found\"}", audited().get(2), "a ref that was never read is audited as asked, with no author");
    }

    /**
     * A deploy's row is written with its record, by the save: a save that fails writes neither, and the refusal's row follows. An
     * undeploy's row is written with the delete of the record, naming who undeployed and what the package ran.
     */
    @Test
    void theRowsOfADeployAndAnUndeployAreWrittenWithTheirRecord() throws Exception {
        PackageDraft v1 = shop("1.0.0", "v1");
        records.failNextSave("connection reset by peer");
        DeployRefusedException unsaved = refused(v1);
        assertEquals(List.of("ops deploy repository/shop {\"repository\":\"shop\",\"commit\":\"" + v1.commit() + "\",\"author\":\"" + AUTHOR
                + "\",\"expect\":\"any\",\"outcome\":\"refused\",\"error\":\"" + unsaved.error() + "\"}"), audited(),
                "a failed save writes no deployed row, the refusal its own");

        deploy(v1);
        assertEquals("ops deploy repository/shop", audited().get(1).substring(0, "ops deploy repository/shop".length()), "fixture: the deploy's row");
        OnVirtualThread.call(() -> deployments.undeploy("shop", Deployments.ANY, TestActors.named("dev")));
        assertEquals("dev undeploy package/shop {\"expect\":\"any\",\"version\":\"1.0.0\",\"repository\":\"shop\",\"commit\":\"" + v1.commit() + "\"}", audited().get(2),
                "who undeployed, the state it expected, the version, the repository and the commit the package ran");
        assertEquals(3, audited().size(), "one row each");
    }

    // --- the expected state

    /**
     * A deploy names the state it expects to replace. {@code none} on a first deploy is applied; the same deploy again is
     * {@link Kind#STALE}, naming the commit the pool records and that it is the deploy's own. Of two deploys that expect the same
     * commit the first is applied and the second refused, naming the first's commit. {@code any} replaces whatever the pool records,
     * and its audit row records {@code any}. A refusal changes nothing: no record, the listing as it was, no flow stopped; its
     * audit row names the state it expected.
     */
    @Test
    void aDeployIsAppliedOnlyOverTheStateItExpects() throws Exception {
        String c1 = repos.commit(shop("1.0.0", "v1"));
        assertEquals(Optional.of("none"), deploy(c1, "none").replaces(), "a first deploy expecting none replaces no record");

        DeployRefusedException again = refused(c1, "none");

        assertEquals(Kind.STALE, again.kind(), again.getMessage());
        assertEquals(Optional.of(c1), again.replaces(), "the refusal names what the pool records");
        assertEquals("the pool records package 'shop' at " + c1 + ", but this deploy expects none; that is the commit this deploy names: an earlier"
                + " try of it may have landed; check again, and deploy expecting what the pool records", again.error());
        assertEquals("ops deploy repository/shop {\"repository\":\"shop\",\"commit\":\"" + c1 + "\",\"author\":\"" + AUTHOR
                + "\",\"expect\":\"none\",\"outcome\":\"refused\",\"error\":\"" + again.error() + "\"}", audited().getLast(), "the refusal is audited");

        String c2 = repos.commit(shop("2.0.0", "v2"));
        assertEquals(Optional.of(c1), deploy(c2, c1).replaces(), "the first of two deploys expecting v1 is applied");
        List<String> events = List.copyOf(log);
        String c3 = repos.commit(shop("3.0.0", "v3"));

        DeployRefusedException second = refused(c3, c1);

        assertEquals(Kind.STALE, second.kind(), second.getMessage());
        assertEquals(Optional.of(c2), second.replaces());
        assertEquals("the pool records package 'shop' at " + c2 + ", but this deploy expects " + c1 + "; check again, and deploy expecting what the pool"
                + " records", second.error());
        assertEquals(List.of("shop 1.0.0", "shop 2.0.0"), records.saves().stream().map(r -> r.name() + " " + r.version()).toList(), "no record written");
        assertEquals("2.0.0", deployments.packages().getFirst().version(), "v2 runs on");
        assertEquals(events, log, "no flow was built, stopped or started, and no record written");

        DeployResult blind = deploy(c3, "any");

        assertEquals(Optional.of(c2), blind.replaces(), "any replaced v2");
        assertEquals("3.0.0", deployments.packages().getFirst().version());
        assertEquals("ops deploy repository/shop {\"repository\":\"shop\",\"commit\":\"" + c3 + "\",\"author\":\"" + AUTHOR
                + "\",\"expect\":\"any\",\"outcome\":\"deployed\",\"package\":\"shop\",\"version\":\"3.0.0\",\"replaces\":\"" + c2 + "\"}",
                audited().getLast(), "the blind overwrite is audited as any, with what it replaced");
    }

    /**
     * The check answers what the deploy would replace, read from the records, and compares nothing with {@code any}; a stale
     * expected state is the deploy's {@link Kind#STALE}. An undeploy between a check and its deploy refuses the deploy: the pool
     * records no package any more. Checks write no audit row.
     */
    @Test
    void theCheckAnswersWhatTheDeployWouldReplaceAndAnUndeployBetweenRefusesTheDeploy() throws Exception {
        String c1 = repos.commit(shop("1.0.0", "v1"));
        assertEquals(Optional.of("none"), OnVirtualThread.call(() -> deployments.check("shop", c1, Deployments.ANY)).replaces(), "nothing recorded yet");
        DeployRefusedException early = assertThrows(DeployRefusedException.class, () -> OnVirtualThread.call(() -> deployments.check("shop", c1, c1)));
        assertEquals(Kind.STALE, early.kind(), early.getMessage());
        assertEquals("the pool records no package 'shop', but this deploy expects " + c1 + "; check again, and deploy expecting what the pool records",
                early.error());
        deploy(c1, "none");
        String c2 = repos.commit(shop("2.0.0", "v2"));
        DeployResult checked = OnVirtualThread.call(() -> deployments.check("shop", c2, Deployments.ANY));
        assertEquals(Optional.of(c1), checked.replaces(), "the check answers the commit the pool records");
        assertEquals(1, audited().size(), "checks write no audit row");

        OnVirtualThread.call(() -> deployments.undeploy("shop", Deployments.ANY, TestActors.named("dev")));
        DeployRefusedException refused = refused(c2, checked.replaces().orElseThrow());

        assertEquals(Kind.STALE, refused.kind(), refused.getMessage());
        assertEquals(Optional.of("none"), refused.replaces(), "the pool records no package shop");
        assertEquals(List.of(), deployments.packages(), "nothing was deployed");
    }

    /**
     * An expected state other than 40 lower-case hex digits, {@code none} and {@code any} is {@link Kind#BAD_REQUEST} before
     * anything is fetched or written, and writes no audit row.
     */
    @Test
    void anExpectedStateOfAnotherShapeIsABadRequest() throws Exception {
        String commit = repos.commit(shop("1.0.0", "v1"));
        for (String expect : List.of("ANY", "None", commit.toUpperCase(java.util.Locale.ROOT), commit.substring(1), "", "null")) {
            DeployRefusedException refused = assertThrows(DeployRefusedException.class,
                    () -> OnVirtualThread.call(() -> deployments.deploy("shop", commit, expect, TestActors.named("ops"))), "expect '" + expect + "'");
            assertEquals(Kind.BAD_REQUEST, refused.kind(), refused.getMessage());
            assertEquals("expect is the commit of the package's record as 40 lower-case hex digits, none or any, was '" + expect + "'", refused.error());
        }
        assertEquals(List.of(), audited(), "no audit row");
        assertEquals(List.of(), log, "nothing was fetched, written or started");
    }

    // --- the record is the commit point

    @Test
    void aDeployIsRecordedOnlyOnceItsFlowsStarted() throws Exception {
        PackageDraft p1 = shop("1.0.0", "v1");
        String sha1 = hex(p1);
        Doors.Gate bStart = doors.holdStartOf("shop/b");
        Ledger.Hold save1 = records.holdNextSave();
        OnVirtualThread.Call<DeployResult> d1 = deploying(p1);
        reachedWhile(d1, bStart.reached(), "phase B calls b's start");
        parked(d1, "the deploy waits for b's start");
        assertEquals(List.of(), records.saves(), "no record while a flow's start is pending");
        rt.clock().advance(Duration.ofSeconds(1));   // the record carries the package's deployedAt, not the clock at the save
        log.add("released b's start");
        bStart.release();
        reachedWhile(d1, save1.reached(), "the deploy saves its record once every flow started");
        assertBefore(log, "released b's start", "save shop 1.0.0", "the save follows the last start's completion");
        parked(d1, "the deploy waits for its record");
        assertEquals(List.of(), deployments.packages(), "the listing changes only once the record is written");
        assertEquals(List.of(), deployments.flows());
        save1.release();
        DeployResult v1 = OnVirtualThread.join(d1);
        DeploymentRecord rec1 = new DeploymentRecord("shop", "1.0.0", "shop", p1.commit(), p1.content(), v1.pkg().deployedAt(), List.of(), List.of());
        assertEquals(List.of(rec1), records.saves(), "one save: the package, its version, repository, commit and content");
        assertEquals(Instant.parse("2026-10-27T09:30:00.123456Z"), records.saves().getFirst().deployedAt(),
                "deployedAt is the package's (the clock at the checkout, before the second the case advanced), to the microsecond");
        assertEquals(List.of(rec1), records.rows());
        assertEquals(List.of(v1.pkg()), deployments.packages());

        PackageDraft p2 = shop("2.0.0", "v2");
        String sha2 = hex(p2);
        deploy(p2);   // b runs on from v1's directory: v1's is kept for it
        PackageDraft v3 = changed(shop("3.0.0", "v3"), "b", "v3");   // both change: v1's directory is pruned once v3 is recorded
        String sha3 = hex(v3);
        List<DeployedPackage> packagesBefore = deployments.packages();
        List<DeploymentRecord> rowsBefore = records.rows();
        assertEquals(Set.of(sha1, sha2), Set.copyOf(children(shopDir())), "fixture: v1's and v2's directories are kept");
        Ledger.Hold save3 = records.holdNextSave();
        OnVirtualThread.Call<DeployResult> d3 = deploying(v3);
        reachedWhile(d3, save3.reached(), "v3 saves its record");
        parked(d3, "the deploy waits for its record");
        assertTrue(live("shop/a").size() == 1 && live("shop/b").size() == 1, "v3's flows run while its record is written: " + doors.events());
        assertEquals(packagesBefore, deployments.packages(), "while the record is written, the listing is v2's");
        assertEquals(rowsBefore, records.rows(), "and the row v2's");
        assertTrue(Files.isDirectory(shopDir().resolve(sha1)), "nothing is pruned before the record is written: " + children(shopDir()));
        save3.release();
        DeployResult r3 = OnVirtualThread.join(d3);
        assertEquals(List.of(new DeploymentRecord("shop", "3.0.0", "shop", v3.commit(), v3.content(), r3.pkg().deployedAt(), List.of(), List.of())), records.rows(),
                "v3's row replaced v2's");
        assertEquals(List.of(r3.pkg()), deployments.packages());
        assertEquals(Set.of(sha2, sha3), Set.copyOf(children(shopDir())), "pruned once recorded: v3's directory and the previous one stay");
    }

    @Test
    void aFailedRecordRefusesAFirstDeployAndRollsBackARedeploy() throws Exception {
        PackageDraft p1 = shop("1.0.0", "v1");
        String sha1 = hex(p1);
        records.failNextSave("connection reset by peer");
        DeployRefusedException first = refused(p1);
        assertEquals(Kind.FAILED, first.kind(), first.getMessage());
        assertTrue(first.getMessage().contains("connection reset by peer"), "the refusal names the cause: " + first.getMessage());
        List<Doors.Door> built = doors.doors();
        assertEquals(Set.of("shop/a", "shop/b"), built.stream().map(Doors.Door::flow).collect(Collectors.toSet()), "fixture: one door per flow");
        for (Doors.Door door : built) assertTrue(door.started() && door.stopped(), door + " started, then the refused deploy stopped it: " + door.history());
        until(() -> doors.openProducers().isEmpty(), "every producer the refused deploy built is closed: " + doors.producers());
        assertEquals(List.of(), deployments.packages(), "nothing is listed");
        assertEquals(List.of(), deployments.flows());
        assertEquals(List.of(), children(shopDir()), "its directory is deleted");
        assertEquals(List.of(), children(deployments.incomingDir()), "nothing is left in .incoming");
        assertEquals(List.of(), records.rows(), "no row");

        deploy(p1);
        List<DeploymentRecord> rowsBefore = records.rows();
        assertEquals(1, rowsBefore.size(), "fixture: v1 is recorded");
        Map<String, DeployedFlow> flowsBefore = byId(deployments.flows());
        List<DeployedPackage> packagesBefore = deployments.packages();
        Doors.Door b1 = doors.door("shop/b");
        int doorsBefore = doors.doors().size();
        records.failNextSave("connection reset by peer");

        DeployRefusedException second = refused(shop("2.0.0", "v2"));

        assertEquals(Kind.FAILED, second.kind(), second.getMessage());
        assertProblem(second, "the deploy record was not written: ", "connection reset by peer");
        List<Doors.Door> since = doors.doors().subList(doorsBefore, doors.doors().size());
        assertEquals(List.of("shop/a", "shop/a"), since.stream().map(Doors.Door::flow).toList(), "v2's a, then v1's a rebuilt: " + doors.events());
        assertTrue(since.get(0).started() && since.get(0).stopped(), "v2's a started, then the rollback stopped it: " + since.get(0).history());
        assertTrue(since.get(1).started() && !since.get(1).stopped(), "v1's a runs again: " + since.get(1).history());
        assertFalse(b1.stopped(), "b, unchanged, runs on");
        assertInstanceOf(Ack.Reply.class, send(since.get(1)), "a serves again");
        assertEquals(flowsBefore, byId(deployments.flows()), "every flow listed as before v2");
        assertEquals(packagesBefore, deployments.packages(), "the package listed is v1's");
        assertEquals(rowsBefore, records.rows(), "the row is v1's");
        assertEquals(List.of(sha1), children(shopDir()), "v2's directory is deleted, v1's stays");
    }

    /**
     * An undeploy whose record delete does not answer is refused {@code deploy-record-unknown} once the undeploy's own wait has
     * passed, which is longer than the store's bound, the stop deadline: whether the record was deleted is unknown. The audit row
     * says {@code unknown}, and nothing else changed: shop and its flows stay listed, no flow is stopped, and the follow the node
     * asks for finds shop still recorded.
     */
    @Test
    void anUndeployWhoseDeleteDoesNotAnswerInTimeSaysItsOutcomeIsUnknown() throws Exception {
        deploy(shop("1.0.0", "v1"));
        List<DeployedPackage> packagesBefore = deployments.packages();
        List<DeployedFlow> flowsBefore = deployments.flows();
        Doors.Door a = doors.door("shop/a");
        Ledger.Hold held = records.holdNextDelete();
        int pending = rt.timer().pending();
        OnVirtualThread.Call<UndeployResult> undeploying = OnVirtualThread.start(() -> deployments.undeploy("shop", Deployments.ANY, TestActors.named("test")));
        reachedWhile(undeploying, held.reached(), "the undeploy calls the delete of shop's record");
        // the delete is called a moment before its bound is on the node's timer: advanced earlier, the bound would never fall due
        untilWhile(undeploying, () -> rt.timer().pending() > pending, "the delete is bounded on the node's timer");

        rt.clock().advance(STOP_DEADLINE);
        // the fake timer fires what falls due inside advance(): a wait still armed now is longer than the stop deadline
        assertEquals(pending + 1, rt.timer().pending(), "at the stop deadline the store's own bound answers first: the undeploy waits longer");
        assertFalse(undeploying.isDone(), "the undeploy still waits");
        rt.clock().advance(STOP_DEADLINE);
        DeployRefusedException unknown = joinRefused(undeploying, "the delete did not answer in time");
        assertEquals(RefusalCode.DEPLOY_RECORD_UNKNOWN, unknown.code(), unknown.getMessage());
        assertEquals(Kind.FAILED, unknown.kind());
        assertTrue(unknown.error().startsWith("whether the deploy record of package 'shop' was deleted is unknown: "), unknown.error());
        assertTrue(unknown.error().endsWith("; this node runs what it ran before and follows the pool's record"), unknown.error());
        assertEquals("test undeploy package/shop unknown", lastAudit(), "the audit row says the outcome is unknown");
        assertEquals(packagesBefore, deployments.packages(), "shop is listed as before");
        assertEquals(flowsBefore, deployments.flows(), "its flows too");
        assertFalse(a.stopped(), "no flow was stopped: " + a.history());
    }

    /** The last audit row as {@code <actor> <action> <subject> <outcome>}. */
    String lastAudit() {
        InMemoryDeploymentStore.Audited last = records.audited().getLast();
        return last.actor() + " " + last.action() + " " + last.subject() + " " + last.detail().getString("outcome");
    }

    /**
     * The save of a first deploy commits and loses its reply, and the audit row of that unknown outcome never answers: the
     * caller is answered {@code deploy-record-unknown} at the audit's bound, the stop deadline; the pool's lock is free; and the
     * follow the node asks for installs the record the lost reply wrote, with no further advance of the clock.
     */
    @Test
    void anUnknownOutcomeWhoseAuditNeverAnswersIsAnsweredWithinTheBoundAndTheNodeFollows() throws Exception {
        records.loseNextSaveReply();
        Ledger.Hold audit = records.holdNextAudit();   // never released by the case
        int pending = rt.timer().pending();
        OnVirtualThread.Call<DeployResult> d = deploying(shop("1.0.0", "v1"));
        reachedWhile(d, audit.reached(), "the deploy writes the audit row of its unknown outcome");
        untilWhile(d, () -> rt.timer().pending() > pending, "the audit row's write is bounded on the node's timer");

        rt.clock().advance(STOP_DEADLINE);
        DeployRefusedException unknown = joinRefused(d, "the deploy is answered at the audit's bound");
        assertEquals(RefusalCode.DEPLOY_RECORD_UNKNOWN, unknown.code(), unknown.getMessage());
        assertEquals(List.of("shop"), records.rows().stream().map(DeploymentRecord::name).toList(), "fixture: the save committed before its reply was lost");
        DeploymentStore.PoolLock free = within(records.lock(), "the pool's lock").orElseThrow(() -> new AssertionError("the pool's lock is still held"));
        within(free.close(), "the pool's lock freed again");

        until(() -> deployments.packages().stream().anyMatch(p -> p.name().equals("shop") && p.state() == DeployedPackage.State.RUNNING),
                "the node follows the pool's record: shop runs, with no further advance of the clock");
    }

    /**
     * The save of a redeploy commits v2 and loses its reply: the caller gets {@code deploy-record-unknown}, the audit row
     * says {@code unknown}, and this node runs v1 again. Once the node's locks are free it asks for a follow, which installs v2,
     * the version the record names, with no advance of the clock.
     */
    @Test
    void afterAnUnknownAnswerTheNodeFollowsAtOnceOnceItsLocksAreFree() throws Exception {
        deploy(shop("1.0.0", "v1"));
        records.loseNextSaveReply();
        Instant clock = rt.clock().instant();

        DeployRefusedException unknown = refused(shop("2.0.0", "v2"));

        assertEquals(RefusalCode.DEPLOY_RECORD_UNKNOWN, unknown.code(), unknown.getMessage());
        assertEquals(Kind.FAILED, unknown.kind());
        assertProblem(unknown, "whether the deploy record was written is unknown: ", "this node runs what it ran before and follows the pool's record");
        assertEquals("ops deploy repository/shop unknown", lastAudit(), "the audit row says the outcome is unknown");
        assertEquals("2.0.0", records.rows().getFirst().version(), "fixture: the record names v2");
        until(() -> deployments.packages().getFirst().version().equals("2.0.0"), "the node follows the record: v2 runs");
        assertEquals(clock, rt.clock().instant(), "the clock did not move");
    }

    /**
     * A scheduled tick that finds the node's lock held by a redeploy skips, and stays paused there while the redeploy's save loses
     * its reply, the caller is answered {@code deploy-record-unknown} and the node asks for a follow: that follow runs all the
     * same, and installs v2, the version the record names, with no advance of the clock.
     */
    @Test
    void aTickThatSkipsWhileTheLockIsHeldDoesNotSwallowTheFollowAskedForAfterAnUnknownOutcome() throws Exception {
        deploy(shop("1.0.0", "v1"));
        records.loseNextSaveReply();
        Ledger.Hold audit = records.holdNextAudit();
        OnVirtualThread.Call<DeployResult> d = deploying(shop("2.0.0", "v2"));
        reachedWhile(d, audit.reached(), "the redeploy writes the audit row of its unknown outcome, its locks held");
        CountDownLatch skipped = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        deployments.skippedTick = () -> {
            skipped.countDown();
            try {
                go.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        OnVirtualThread.Call<Void> tick = OnVirtualThread.start(deployments::follow);
        try {
            until(() -> skipped.getCount() == 0 || tick.isDone(), "the scheduled tick finds the node's lock held");
            assertEquals(0, skipped.getCount(), "the tick skipped, and is paused there");

            audit.release();
            DeployRefusedException unknown = joinRefused(d, "the redeploy's outcome is unknown");
            assertEquals(RefusalCode.DEPLOY_RECORD_UNKNOWN, unknown.code(), unknown.getMessage());
            assertEquals("2.0.0", records.rows().getFirst().version(), "fixture: the record names v2");
            until(() -> deployments.packages().getFirst().version().equals("2.0.0"),
                    "the follow asked for once the locks were free runs while the skipped tick is paused: v2 runs");
        } finally {
            go.countDown();
        }
        OnVirtualThread.join(tick);
    }

    /**
     * The timer refuses to arm the redeploy's wait for its record's write: the save is never called, so the failure is known, and
     * the redeploy rolls back {@code rolled-back-unrecorded} with the timer's refusal as its cause. v1 stays recorded and runs.
     */
    @Test
    void aRecordWaitTheTimerRefusesToArmNeverCallsTheSaveAndIsKnown() throws Exception {
        deploy(shop("1.0.0", "v1"));
        List<DeploymentRecord> rowsBefore = records.rows();
        timer.refuseNext(STOP_DEADLINE.multipliedBy(2), "Deployments");

        DeployRefusedException second = refused(shop("2.0.0", "v2"));

        assertEquals(RefusalCode.ROLLED_BACK_UNRECORDED, second.code(), second.getMessage());
        assertProblem(second, "the deploy record was not written: ", "the timer refuses the registration");
        assertEquals(1, records.saves().size(), "v2's save is never called: " + records.saves());
        assertEquals(rowsBefore, records.rows(), "the row is v1's");
        assertEquals("ops deploy repository/shop refused", lastAudit(), "the audit row says refused");
        assertEquals("1.0.0", deployments.packages().getFirst().version(), "v1 runs");
    }

    /**
     * An undeploy's delete commits and loses its reply, and the timer refuses to arm the bound of the audit row that follows: the
     * caller is still answered {@code deploy-record-unknown}, no audit row is written, the pool's lock is free, and the node
     * follows the record: shop is no longer listed.
     */
    @Test
    void anAuditBoundTheTimerRefusesKeepsTheUnknownAnswer() throws Exception {
        deploy(shop("1.0.0", "v1"));
        int audits = records.audited().size();
        records.loseNextDeleteReply();
        Ledger.Hold held = records.holdNextDelete();
        OnVirtualThread.Call<UndeployResult> undeploying = OnVirtualThread.start(() -> deployments.undeploy("shop", Deployments.ANY, TestActors.named("test")));
        reachedWhile(undeploying, held.reached(), "the undeploy calls the delete of shop's record");
        // the next task the node arms with the stop deadline is the audit row's bound
        timer.refuseNext(STOP_DEADLINE, "Deployments");
        held.release();

        DeployRefusedException unknown = joinRefused(undeploying, "the delete's reply was lost");
        assertEquals(RefusalCode.DEPLOY_RECORD_UNKNOWN, unknown.code(), unknown.getMessage());
        assertEquals(audits + 1, records.audited().size(), "only the delete's own row, written with it: " + audited());
        assertTrue(records.audited().stream().noneMatch(row -> "unknown".equals(row.detail().getString("outcome"))),
                "no row of the unknown outcome: its bound could not be armed, so it was never written: " + audited());
        assertEquals(List.of(), records.rows(), "fixture: the delete committed before its reply was lost");
        DeploymentStore.PoolLock free = within(records.lock(), "the pool's lock").orElseThrow(() -> new AssertionError("the pool's lock is still held"));
        within(free.close(), "the pool's lock freed again");
        until(() -> deployments.packages().isEmpty(), "the node follows the pool's record: shop is no longer listed");
    }

    /**
     * As above, and the timer refuses to arm the bound of freeing the pool's lock too: the caller is still answered
     * {@code deploy-record-unknown}, the pool's lock is freed all the same, and the node follows the record.
     */
    @Test
    void aReleaseBoundTheTimerRefusesKeepsTheUnknownAnswerAndFreesThePoolLock() throws Exception {
        deploy(shop("1.0.0", "v1"));
        records.loseNextDeleteReply();
        Ledger.Hold held = records.holdNextDelete();
        OnVirtualThread.Call<UndeployResult> undeploying = OnVirtualThread.start(() -> deployments.undeploy("shop", Deployments.ANY, TestActors.named("test")));
        reachedWhile(undeploying, held.reached(), "the undeploy calls the delete of shop's record");
        // the next two tasks the node arms with the stop deadline are the audit row's bound and the bound of freeing the pool's lock
        timer.refuseNext(STOP_DEADLINE, "Deployments", 2);
        held.release();

        DeployRefusedException unknown = joinRefused(undeploying, "the delete's reply was lost");
        assertEquals(RefusalCode.DEPLOY_RECORD_UNKNOWN, unknown.code(), unknown.getMessage());
        DeploymentStore.PoolLock free = within(records.lock(), "the pool's lock").orElseThrow(() -> new AssertionError("the pool's lock is still held"));
        within(free.close(), "the pool's lock freed again");
        until(() -> deployments.packages().isEmpty(), "the node follows the pool's record: shop is no longer listed");
    }

    /**
     * As above, on a node whose last write of what it runs failed, so the undeploy writes it again once its locks are free; the
     * timer refuses every task the node arms with the stop deadline until the undeploy has answered: the audit row's bound,
     * freeing the pool's lock, and that write's bound. The caller is still answered {@code deploy-record-unknown}; once the timer
     * arms again, the pool's lock is free and the node follows the record.
     */
    @Test
    void aListingBoundTheTimerRefusesKeepsTheUnknownAnswer() throws Exception {
        records.failNextListing();
        deploy(shop("1.0.0", "v1"));
        records.loseNextDeleteReply();
        Ledger.Hold held = records.holdNextDelete();
        OnVirtualThread.Call<UndeployResult> undeploying = OnVirtualThread.start(() -> deployments.undeploy("shop", Deployments.ANY, TestActors.named("test")));
        reachedWhile(undeploying, held.reached(), "the undeploy calls the delete of shop's record");
        // the follow the node asks for runs beside the listing's write, so every such task is refused, not a count of them
        timer.refuseNext(STOP_DEADLINE, "Deployments", Integer.MAX_VALUE);
        held.release();

        DeployRefusedException unknown = joinRefused(undeploying, "the delete's reply was lost");
        assertEquals(RefusalCode.DEPLOY_RECORD_UNKNOWN, unknown.code(), unknown.getMessage());
        timer.stopRefusing();
        // the tick the node asked for may have failed on the refused timer, or still run: a tick asked for while it runs does nothing
        until(() -> {
            try {
                OnVirtualThread.call(() -> {
                    deployments.follow();
                    return null;
                });
            } catch (Exception failed) {
                throw new AssertionError("a tick of follow failed", failed);
            }
            return deployments.packages().isEmpty();
        }, "the node follows the pool's record: shop is no longer listed");
        until(() -> {
            Optional<DeploymentStore.PoolLock> free = records.lock().await();
            free.ifPresent(lock -> lock.close().await());
            return free.isPresent();
        }, "the pool's lock is free");
    }

    /**
     * With a stop deadline of zero the store's bound falls due at once; the undeploy's own wait for its delete is still longer, two
     * timer ticks of a millisecond: at the store's bound it is still armed, and it answers {@code deploy-record-unknown} only once
     * those have passed.
     */
    @Test
    void theRecordWaitStaysLongerThanAStopDeadlineOfZero() throws Exception {
        deployments = deployments(Duration.ZERO);
        deploy(shop("1.0.0", "v1"));
        Ledger.Hold held = records.holdNextDelete();
        OnVirtualThread.Call<UndeployResult> undeploying = OnVirtualThread.start(() -> deployments.undeploy("shop", Deployments.ANY, TestActors.named("test")));
        reachedWhile(undeploying, held.reached(), "the undeploy calls the delete of shop's record");
        Duration wait = Duration.ofMillis(2);
        untilWhile(undeploying, () -> timer.live().stream().anyMatch(t -> t.owner().equals("Deployments") && t.delay().equals(wait)),
                "the node waits two milliseconds for the delete: " + timer.all());

        rt.clock().advance(Duration.ZERO);
        assertTrue(timer.live().stream().anyMatch(t -> t.owner().equals("Deployments") && t.delay().equals(wait)),
                "at the store's bound the node's wait is still armed: " + timer.all());
        assertFalse(undeploying.isDone(), "the undeploy still waits");
        rt.clock().advance(wait);
        DeployRefusedException unknown = joinRefused(undeploying, "the delete did not answer in time");
        assertEquals(RefusalCode.DEPLOY_RECORD_UNKNOWN, unknown.code(), unknown.getMessage());
    }

    @Test
    void aRefusedDeployWritesNoRow() throws Exception {
        PackageDraft p1 = shop("1.0.0", "v1");
        doors.failStartOf("shop/a", "address in use");
        DeployRefusedException first = refused(p1);
        assertEquals(Kind.FAILED, first.kind(), first.getMessage());
        assertEquals(List.of(), records.saves(), "a first deploy whose flow did not start never saves a record");

        deploy(p1);
        List<DeploymentRecord> rowsBefore = records.rows();
        assertEquals(List.of("shop"), rowsBefore.stream().map(DeploymentRecord::name).toList(), "fixture: v1 is recorded");
        doors.failStartOf("shop/a", "address in use");

        DeployRefusedException second = refused(shop("2.0.0", "v2"));

        assertEquals(Kind.FAILED, second.kind(), second.getMessage());
        assertEquals(1, records.saves().size(), "a redeploy rolled back saves no record: " + records.saves());
        assertEquals(rowsBefore, records.rows(), "the row is v1's");
    }
}
