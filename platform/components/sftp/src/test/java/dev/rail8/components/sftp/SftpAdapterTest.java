package dev.rail8.components.sftp;

import dev.rail8.api.Ack;
import dev.rail8.api.Envelope;
import dev.rail8.api.Secret;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.ReceiveRun;
import dev.rail8.testkit.TestScopes;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the sftp adapter's rounds do with the files of the directory they read, against an embedded MINA SSHD server: which
 * files a round takes and in what order, what becomes of a file after the flow's answer, how a round logs in, and what a
 * build and a stop open and close.
 */
@Timeout(60)
class SftpAdapterTest {

    static Vertx vertx;

    @TempDir
    Path root;

    private EmbeddedSftp server;
    private FakeRuntime rt;
    private TestScopes scopes;
    private SftpAdapter adapter;
    private final List<Envelope> got = new CopyOnWriteArrayList<>();
    private volatile Function<Envelope, Ack> answer = e -> new Ack.Accepted(e.id());
    private final AtomicReference<String> password = new AtomicReference<>(EmbeddedSftp.PASSWORD);
    private final AtomicInteger secretReads = new AtomicInteger();

    @BeforeAll static void startVertx() { vertx = Vertx.vertx(); }

    @AfterAll static void closeVertx() { vertx.close().await(); }

    @BeforeEach
    void up() throws IOException {
        server = EmbeddedSftp.start(root);
        server.mkdir("/inbox");
        rt = FakeRuntime.create();
        scopes = new TestScopes(rt, vertx);
        adapter = new SftpAdapter();
        adapter.begin(scopes.adapter(adapter, adapter.describe()));
    }

    @AfterEach
    void down() throws IOException {
        server.close();
    }

    @Test
    void aTakenFileIsDeletedOnceAcceptedAndCarriesItsNamePathAndModificationTime() {
        server.drop("/inbox", "a.xml", Buffer.buffer("<a/>"));
        ReceiveRun run = started(Map.of());
        round(run);
        assertEquals(1, got.size());
        Envelope in = got.getFirst();
        assertEquals("<a/>", in.body().whole().toString());
        assertEquals("a.xml", in.get(SftpComponent.FILE).orElseThrow());
        assertEquals("/inbox/a.xml", in.get(SftpComponent.PATH).orElseThrow());
        assertEquals(EmbeddedSftp.FIRST_MTIME.toString(), in.get(SftpComponent.MTIME).orElseThrow());
        assertEquals(Set.of(), server.files("/inbox"), "deleted once accepted");
        stopped(run);
    }

    @Test
    void movedAfterSuccessAFileGoesIntoMoveToUnderItsMessageIdWhenItsNameIsTaken() {
        server.mkdir("/done");
        server.drop("/done", "a.xml", Buffer.buffer("before"));
        server.drop("/inbox", "a.xml", Buffer.buffer("now"));
        ReceiveRun run = started(Map.of(SftpAdapter.AFTER_SUCCESS.name(), "move", SftpAdapter.MOVE_TO.name(), "/done"));
        round(run);
        assertEquals(Set.of(), server.files("/inbox"));
        assertEquals(Set.of("a.xml", "a.xml." + got.getFirst().id()), server.files("/done"));
        stopped(run);
    }

    @Test
    void aFinalNackMovesTheFileToTheErrorDirectory() {
        server.mkdir("/error");
        server.drop("/inbox", "a.xml", Buffer.buffer("bad"));
        answer = e -> new Ack.Nack("refused", false);
        ReceiveRun run = started(Map.of(SftpAdapter.ERROR_DIR.name(), "/error"));
        round(run);
        assertEquals(Set.of(), server.files("/inbox"));
        assertEquals(Set.of("a.xml"), server.files("/error"));
        stopped(run);
    }

    @Test
    void withNoErrorDirectoryAFinallyRefusedFileStaysAndIsNotTakenAgain() {
        server.drop("/inbox", "a.xml", Buffer.buffer("bad"));
        answer = e -> new Ack.Nack("refused", false);
        ReceiveRun run = started(Map.of());
        round(run);
        round(run);
        assertEquals(1, got.size(), "taken once");
        assertEquals(Set.of("a.xml"), server.files("/inbox"), "and left where it is");
        stopped(run);
    }

    @Test
    void aRetryableNackKeepsTheFileAndEndsTheRound() {
        server.drop("/inbox", "a.xml", Buffer.buffer("one"));
        server.drop("/inbox", "b.xml", Buffer.buffer("two"));
        answer = e -> new Ack.Nack("full", true);
        ReceiveRun run = started(Map.of());
        round(run);
        assertEquals(1, got.size(), "the round ended at the first nack");
        assertFalse(server.opened("/inbox/b.xml"), "the next file was not read");
        assertEquals(Set.of("a.xml", "b.xml"), server.files("/inbox"));
        answer = e -> new Ack.Accepted(e.id());
        round(run);
        assertEquals(Set.of(), server.files("/inbox"), "the next round takes both");
        stopped(run);
    }

    @Test
    void aFileAboveTheLargestBodyIsRefusedUnread() {
        server.mkdir("/error");
        server.drop("/inbox", "big.xml", Buffer.buffer("0123456789"));
        ReceiveRun run = started(Map.of(SftpAdapter.ERROR_DIR.name(), "/error"), 4);
        round(run);
        assertEquals(List.of(), got);
        assertFalse(server.opened("/inbox/big.xml"), "never read");
        assertEquals(Set.of("big.xml"), server.files("/error"));
        stopped(run);
    }

    @Test
    void theGlobTheMinimumAgeAndTheLimitPickTheOldestFilesFirst() {
        server.drop("/inbox", "a.txt", Buffer.buffer("not matched"), EmbeddedSftp.FIRST_MTIME);
        server.drop("/inbox", "e.xml", Buffer.buffer("e"), EmbeddedSftp.FIRST_MTIME.plusSeconds(3));
        server.drop("/inbox", "b.xml", Buffer.buffer("b"), EmbeddedSftp.FIRST_MTIME.plusSeconds(1));
        server.drop("/inbox", "d.xml", Buffer.buffer("d"), EmbeddedSftp.FIRST_MTIME.plusSeconds(1));
        server.drop("/inbox", "young.xml", Buffer.buffer("young"), FakeRuntime.T0);
        ReceiveRun run = started(Map.of(SftpAdapter.GLOB.name(), "*.xml", SftpAdapter.MAX_FILES.name(), 2L, SftpAdapter.MIN_AGE.name(), 60_000L));
        round(run);
        assertEquals(List.of("b.xml", "d.xml"), names(), "the oldest two, by time then name");
        round(run);
        round(run);
        assertEquals(List.of("b.xml", "d.xml", "e.xml"), names(), "a file younger than the minimum age is left");
        assertEquals(Set.of("a.txt", "young.xml"), server.files("/inbox"));
        stopped(run);
    }

    @Test
    void aRoundThatCannotLogInFailsAndTheNextLogsInAnewThenKeepsItsSession() {
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        password.set("wrong");
        ReceiveRun run = started(Map.of());
        assertTrue(settled(run.round(() -> true)).failed(), "a round that cannot log in fails");
        assertEquals(List.of(), got);
        password.set(EmbeddedSftp.PASSWORD);
        round(run);
        server.drop("/inbox", "b.xml", Buffer.buffer("b"));
        round(run);
        assertEquals(List.of("a.xml", "b.xml"), names());
        assertEquals(2, server.sessionsCreated(), "one session for the failed login, one kept across the two rounds after it");
        stopped(run);
    }

    @Test
    void aBuildAndAStartReadNoSecretAndOpenNothingAndTheStopClosesTheSession() {
        ReceiveRun run = started(Map.of());
        assertEquals(0, secretReads.get(), "no secret read before a round");
        assertEquals(0, server.sessionsCreated(), "nothing opened before a round");
        round(run);
        assertTrue(secretReads.get() > 0, "a round logs in");
        stopped(run);
        assertEquals(server.sessionsCreated(), server.sessionsClosed(), "the stop closed the session");
    }

    @Test
    void aUserBesideCredentialsThatNameTheirOwnFailsTheStart() {
        Map<String, Object> values = new HashMap<>(SftpAdapterContractTest.input(base()));
        values.put(SftpAdapter.PASSWORD.name(), Secret.credentials("secret://sftp-login",
                () -> new Secret.Credentials(EmbeddedSftp.USER, EmbeddedSftp.PASSWORD)));
        ReceiveRun run = scopes.receive(adapter, adapter.describe(), "sftp/in", values, 1_000_000, e -> Future.succeededFuture(new Ack.Accepted(e.id())));
        assertTrue(settled(run.start()).failed(), "the user is the credentials' own");
    }

    /** The input's values without the form's defaults: the server, the login and the directory. */
    private Map<String, Object> base() {
        return Map.of(SftpAdapter.HOST.name(), "127.0.0.1", SftpAdapter.PORT.name(), (long) server.port(),
                SftpAdapter.USER.name(), EmbeddedSftp.USER,
                SftpAdapter.PASSWORD.name(), Secret.of("secret://sftp-password", () -> {
                    secretReads.incrementAndGet();
                    return password.get();
                }),
                SftpAdapter.HOST_KEY.name(), Secret.of("secret://sftp-host-key", server::hostKey),
                SftpAdapter.DIR.name(), "/inbox");
    }

    private ReceiveRun started(Map<String, Object> settings) {
        return started(settings, 1_000_000);
    }

    /** A started part of an input with {@code settings} over {@link #base()}, its largest body {@code maxBodyBytes}. */
    private ReceiveRun started(Map<String, Object> settings, long maxBodyBytes) {
        Map<String, Object> values = new HashMap<>(base());
        values.putAll(settings);
        ReceiveRun run = scopes.receive(adapter, adapter.describe(), "sftp/in", SftpAdapterContractTest.input(values), maxBodyBytes, e -> {
            got.add(e);
            return Future.succeededFuture(answer.apply(e));
        });
        assertTrue(settled(run.start()).succeeded(), "started");
        return run;
    }

    private void round(ReceiveRun run) {
        Future<Void> round = settled(run.round(() -> true));
        if (round.failed()) throw new AssertionError("the round failed", round.cause());
    }

    private void stopped(ReceiveRun run) {
        assertTrue(settled(run.stop()).succeeded(), "stopped");
    }

    private List<String> names() {
        return got.stream().map(e -> e.get(SftpComponent.FILE).orElseThrow()).toList();
    }

    private static <T> Future<T> settled(Future<T> f) {
        try {
            f.toCompletionStage().toCompletableFuture().handle((v, e) -> null).get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("not settled within 30 s", e);
        }
        return f;
    }
}
