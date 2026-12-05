package dev.rail8.components.sftp;

import dev.rail8.api.Ack;
import dev.rail8.api.Envelope;
import dev.rail8.api.Secret;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.ReceiveRun;
import dev.rail8.testkit.TestScopes;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyPair;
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
    private volatile @Nullable Future<Ack> pending;   // when set, the flow's answer to every message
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
        assertTrue(SftpComponentTest.soon(() -> server.sessionsClosed() == server.sessionsCreated()), "the stop closed the session");
    }

    @Test
    void aUserBesideCredentialsThatNameTheirOwnFailsTheStart() {
        Map<String, Object> values = new HashMap<>(SftpAdapterContractTest.input(base()));
        values.put(SftpAdapter.PASSWORD.name(), Secret.credentials("secret://sftp-login",
                () -> new Secret.Credentials(EmbeddedSftp.USER, EmbeddedSftp.PASSWORD)));
        ReceiveRun run = scopes.receive(adapter, adapter.describe(), "sftp/in", values, 1_000_000, e -> Future.succeededFuture(new Ack.Accepted(e.id())));
        assertTrue(settled(run.start()).failed(), "the user is the credentials' own");
    }

    @Test
    void aWrongHostKeyFailsTheRoundBeforeTheLoginAndTakesNoFile() {
        server.drop("/inbox", "secret.xml", Buffer.buffer("<secret/>"));
        Map<String, Object> values = new HashMap<>(base());
        values.put(SftpAdapter.HOST_KEY.name(), Secret.of("secret://sftp-host-key", () -> EmbeddedSftp.fingerprint(EmbeddedSftp.OTHER_KEY)));
        ReceiveRun run = startedWith(values, 1_000_000);
        assertTrue(settled(run.round(() -> true)).failed(), "the server's key is not the one named");
        assertTrue(server.sessionsCreated() >= 1, "it did connect: the refusal is the host key's");
        assertEquals(0, server.passwordChecks(), "the password never left the node");
        assertEquals(List.of(), got);
        assertEquals(Set.of("secret.xml"), server.files("/inbox"));
        stopped(run);
    }

    @Test
    void aHostKeyThatIsNoFingerprintFailsTheRoundNamingTheSettingNeverItsValue() {
        for (String wrong : List.of("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIA", "sha256:zuCbj2cX0buHOs3UvKwKc/FsR3hTNWRKrSBVsfc5gzU", "SHA256:", "SHA256:abc def")) {
            Map<String, Object> values = new HashMap<>(base());
            values.put(SftpAdapter.HOST_KEY.name(), Secret.of("secret://sftp-host-key", () -> wrong));
            ReceiveRun run = startedWith(values, 1_000_000);
            Future<Void> round = settled(run.round(() -> true));
            assertTrue(round.failed(), wrong);
            String chain = chain(round.cause());
            assertTrue(chain.contains("the setting 'hostKey' must be a SHA256: fingerprint"), wrong + ": " + chain);
            if (!wrong.equals("SHA256:")) assertFalse(chain.contains(wrong), wrong + ": the value is never quoted: " + chain);
            stopped(run);
        }
        assertEquals(0, server.sessionsCreated(), "refused before connecting");
        assertEquals(0, server.passwordChecks(), "the password never left the node");
    }

    @Test
    void credentialsLogInAsTheirOwnUser() {
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        Map<String, Object> values = new HashMap<>(base());
        values.remove(SftpAdapter.USER.name());
        values.put(SftpAdapter.PASSWORD.name(), Secret.credentials("secret://sftp-login",
                () -> new Secret.Credentials(EmbeddedSftp.USER, EmbeddedSftp.PASSWORD)));
        ReceiveRun run = startedWith(values, 1_000_000);
        round(run);
        assertEquals(List.of("a.xml"), names());
        stopped(run);
    }

    @Test
    void aKeyPairLogsIn() throws Exception {
        KeyPair key = SftpConsumerEdgeTest.ecKey();
        server.authorize(key.getPublic());
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        Map<String, Object> values = new HashMap<>(base());
        values.remove(SftpAdapter.PASSWORD.name());
        values.put(SftpAdapter.PRIVATE_KEY.name(), Secret.keyPair("secret://sftp-key", () -> new Secret.KeyPair(key.getPrivate(), key.getPublic(), List.of())));
        ReceiveRun run = startedWith(values, 1_000_000);
        round(run);
        assertEquals(List.of("a.xml"), names());
        assertEquals(0, server.passwordChecks(), "by the key alone");
        stopped(run);
    }

    @Test
    void anOpenSshPrivateKeyLogsIn() throws Exception {
        KeyPair key = SftpConsumerEdgeTest.ecKey();
        String pem = SftpConsumerEdgeTest.openSsh(key);
        server.authorize(key.getPublic());
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        Map<String, Object> values = new HashMap<>(base());
        values.remove(SftpAdapter.PASSWORD.name());
        values.put(SftpAdapter.PRIVATE_KEY.name(), Secret.of("secret://sftp-key", () -> pem));
        ReceiveRun run = startedWith(values, 1_000_000);
        round(run);
        assertEquals(List.of("a.xml"), names());
        assertEquals(0, server.passwordChecks(), "by the key alone");
        stopped(run);
    }

    @Test
    void aFileThatGrowsPastTheLargestBodyWhileReadIsRefusedFinally() {
        server.mkdir("/error");
        server.drop("/inbox", "a.xml", Buffer.buffer("1234"));
        server.onNextOpening((session, path) -> Files.writeString(server.local("/inbox/a.xml"), "5678901234567890", StandardOpenOption.APPEND));
        ReceiveRun run = started(Map.of(SftpAdapter.ERROR_DIR.name(), "/error"), 8);
        round(run);
        assertTrue(server.opened("/inbox/a.xml"), "listed small enough, then read");
        assertEquals(Set.of(), server.files("/inbox"));
        assertEquals(Set.of("a.xml"), server.files("/error"), "moved to the error directory");
        stopped(run);
    }

    @Test
    void aFailedReadFailsTheRoundAndKeepsTheFileForTheNextOnANewSession() {
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        server.drop("/inbox", "b.xml", Buffer.buffer("b"));
        server.onNextReading((session, path) -> { throw new IOException("disk error (the test)"); });
        ReceiveRun run = started(Map.of());
        assertTrue(settled(run.round(() -> true)).failed(), "the failed read fails the round");
        assertEquals(Set.of("a.xml", "b.xml"), server.files("/inbox"), "both stay");
        round(run);
        assertEquals(Set.of(), server.files("/inbox"), "the next round takes both");
        assertTrue(names().containsAll(List.of("a.xml", "b.xml")));
        assertEquals(2, server.sessionsCreated(), "the failed round dropped its session");
        stopped(run);
    }

    @Test
    void aFlowWhoseAnswerFailsKeepsTheFileAndEndsTheRound() {
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        server.drop("/inbox", "b.xml", Buffer.buffer("b"));
        pending = Future.failedFuture(new IllegalStateException("the flow broke (the test)"));
        ReceiveRun run = started(Map.of());
        round(run);
        assertEquals(List.of("a.xml"), names(), "the round ended at the failed answer");
        assertFalse(server.opened("/inbox/b.xml"), "the next file was not read");
        assertEquals(Set.of("a.xml", "b.xml"), server.files("/inbox"));
        stopped(run);
    }

    @Test
    void aDeleteTheServerRefusesKeepsTheFileAndFailsTheRound() {
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        server.drop("/inbox", "b.xml", Buffer.buffer("b"));
        server.onNextRemoving((session, path) -> { throw new IOException("permission denied (the test)"); });
        ReceiveRun run = started(Map.of());
        assertTrue(settled(run.round(() -> true)).failed(), "the refused delete fails the round");
        assertEquals(List.of("a.xml"), names(), "b was not taken");
        assertEquals(Set.of("a.xml", "b.xml"), server.files("/inbox"), "a stays for the next round");
        round(run);
        assertEquals(List.of("a.xml", "a.xml", "b.xml"), names(), "a delivered again, then b");
        assertEquals(Set.of(), server.files("/inbox"));
        stopped(run);
    }

    @Test
    void aSessionIdlePastIoTimeoutWhileTheFlowWorksIsReopenedToDeleteTheAcceptedFile() throws IOException {
        server.drop("/inbox", "slow.xml", Buffer.buffer("<slow/>"));
        Promise<Ack> later = Promise.promise();
        pending = later.future();
        try (TcpRelay relay = new TcpRelay(server.port())) {   // tells when the client closed its session
            ReceiveRun run = started(Map.of(SftpAdapter.PORT.name(), (long) relay.port(), SftpAdapter.IO_TIMEOUT.name(), 300L));
            Future<Void> round = run.round(() -> true);
            assertTrue(SftpComponentTest.soon(() -> got.size() == 1), "delivered");
            assertTrue(SftpComponentTest.soon(() -> relay.clientsClosed() == 1), "the client closed its session idle for ioTimeoutMs while the answer was pending");
            later.complete(new Ack.Accepted(got.getFirst().id()));
            if (settled(round).failed()) throw new AssertionError("the round failed", round.cause());
            assertEquals(Set.of(), server.files("/inbox"), "the accepted file was removed in the same round");
            assertEquals(2, server.sessionsCreated(), "on a new session");
            assertEquals(1, got.size(), "delivered once");
            stopped(run);
        }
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
        return startedWith(values, maxBodyBytes);
    }

    /** A started part of an input with exactly {@code values} and the form's defaults, its largest body {@code maxBodyBytes}. */
    private ReceiveRun startedWith(Map<String, Object> values, long maxBodyBytes) {
        ReceiveRun run = scopes.receive(adapter, adapter.describe(), "sftp/in", SftpAdapterContractTest.input(values), maxBodyBytes, e -> {
            got.add(e);
            Future<Ack> given = pending;
            return given != null ? given : Future.succeededFuture(answer.apply(e));
        });
        assertTrue(settled(run.start()).succeeded(), "started");
        return run;
    }

    /** The messages of the causes of {@code failed}, outermost first. */
    private static String chain(Throwable failed) {
        StringBuilder chain = new StringBuilder();
        for (Throwable t = failed; t != null; t = t.getCause()) chain.append(t.getMessage()).append(" | ");
        return chain.toString();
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
