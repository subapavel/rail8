package dev.rail8.components.sftp;

import dev.rail8.api.Ack;
import dev.rail8.api.Body;
import dev.rail8.api.Envelope;
import dev.rail8.api.Secret;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;
import dev.rail8.api.text.Ref;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.GeneratedReadStream;
import dev.rail8.testkit.Ports;
import dev.rail8.testkit.ReceiveRun;
import dev.rail8.testkit.TestScopes;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
        assertEquals("a.xml", in.get(SftpAdapter.FILE).orElseThrow());
        assertEquals("/inbox/a.xml", in.get(SftpAdapter.PATH).orElseThrow());
        assertEquals(EmbeddedSftp.FIRST_MTIME.toString(), in.get(SftpAdapter.MTIME).orElseThrow());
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
    void aMoveToADirectoryThatDoesNotExistFailsTheRoundAndKeepsTheAcceptedFile() {
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        server.drop("/inbox", "b.xml", Buffer.buffer("b"));
        ReceiveRun run = started(Map.of(SftpAdapter.AFTER_SUCCESS.name(), "move", SftpAdapter.MOVE_TO.name(), "/missing"));
        assertTrue(settled(run.round(() -> true)).failed(), "the rename found no target directory: nothing is done");
        assertEquals(List.of("a.xml"), names(), "the round ended at the failed move");
        assertEquals(Set.of("a.xml", "b.xml"), server.files("/inbox"), "the accepted file stays");
        assertTrue(server.events().stream().noneMatch(e -> e.startsWith("remove ")), "and is not deleted instead: " + server.events());
        stopped(run);
    }

    @Test
    void aFinalNackIntoAnErrorDirectoryThatDoesNotExistFailsTheRoundAndKeepsTheFile() {
        server.drop("/inbox", "a.xml", Buffer.buffer("bad"));
        server.drop("/inbox", "b.xml", Buffer.buffer("bad too"));
        answer = e -> new Ack.Nack("refused", false);
        ReceiveRun run = started(Map.of(SftpAdapter.ERROR_DIR.name(), "/missing"));
        assertTrue(settled(run.round(() -> true)).failed(), "the rename found no error directory: nothing is done");
        assertEquals(List.of("a.xml"), names(), "the round ended at the failed move");
        assertEquals(Set.of("a.xml", "b.xml"), server.files("/inbox"), "the refused file stays");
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
        assertTrue(EmbeddedSftp.soon(() -> server.sessionsClosed() == server.sessionsCreated()), "the stop closed the session");
    }

    @Test
    void aUserBesideCredentialsThatNameTheirOwnFailsTheStart() {
        Map<String, Object> values = new HashMap<>(SftpAdapterContractTest.input(base()));
        values.put(SftpAdapter.PASSWORD.name(), Secret.credentials("secret://sftp-login",
                () -> new Secret.Credentials(EmbeddedSftp.USER, EmbeddedSftp.PASSWORD)));
        ReceiveRun run = scopes.receive(adapter, adapter.describe(), "sftp/in", values, 1_000_000, e -> Future.succeededFuture(new Ack.Accepted(e.id())));
        Future<?> start = settled(run.start());
        assertTrue(start.failed(), "the user is the credentials' own");
        assertRefusal(start.cause(), "user-beside-credentials", Map.of("setting", Ref.setting("user"), "secret", Ref.setting("password")));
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
        KeyPair key = EmbeddedSftp.ecKey();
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
        KeyPair key = EmbeddedSftp.ecKey();
        String pem = EmbeddedSftp.openSsh(key);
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
        assertBefore(server.events(), "close /inbox/a.xml", "move /inbox/a.xml ", "the abandoned download closed its handle before the move");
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
        assertNotEquals(got.get(0).id(), got.get(1).id(), "as a new message: nothing recognises the file delivered before");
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
            assertTrue(EmbeddedSftp.soon(() -> got.size() == 1), "delivered");
            assertTrue(EmbeddedSftp.soon(() -> relay.clientsClosed() == 1), "the client closed its session idle for ioTimeoutMs while the answer was pending");
            later.complete(new Ack.Accepted(got.getFirst().id()));
            if (settled(round).failed()) throw new AssertionError("the round failed", round.cause());
            assertEquals(Set.of(), server.files("/inbox"), "the accepted file was removed in the same round");
            assertEquals(2, server.sessionsCreated(), "on a new session");
            assertEquals(1, got.size(), "delivered once");
            stopped(run);
        }
    }

    @Test
    void aTakenFilesPropsAreExactlyItsNamePathAndModificationTimeAndItHasNoHeaders() {
        server.drop("/inbox", "a.xml", Buffer.buffer("<a/>"));
        ReceiveRun run = started(Map.of());
        round(run);
        Envelope in = got.getFirst();
        assertEquals(Set.of("sftp.file", "sftp.path", "sftp.mtime"), in.props().asMap().keySet(), "no key to recognise the file by, no size");
        assertEquals(Map.of(), in.headers().asMap());
        stopped(run);
    }

    @Test
    void aFileAlreadyGoneAtItsDeleteCountsAsDoneAndTheRoundGoesOn() {
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        server.drop("/inbox", "b.xml", Buffer.buffer("b"));
        answer = takenMeanwhile("/inbox/a.xml");
        ReceiveRun run = started(Map.of());
        round(run);
        assertEquals(List.of("a.xml", "b.xml"), names(), "the delete found no file and counted it done");
        assertEquals(Set.of(), server.files("/inbox"));
        stopped(run);
    }

    @Test
    void aFileAlreadyGoneAtItsMoveCountsAsDoneAndTheRoundGoesOn() {
        server.mkdir("/done");
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        server.drop("/inbox", "b.xml", Buffer.buffer("b"));
        answer = takenMeanwhile("/inbox/a.xml");
        ReceiveRun run = started(Map.of(SftpAdapter.AFTER_SUCCESS.name(), "move", SftpAdapter.MOVE_TO.name(), "/done"));
        round(run);
        assertEquals(List.of("a.xml", "b.xml"), names(), "the move found no file and counted it done");
        assertEquals(Set.of(), server.files("/inbox"));
        assertEquals(Set.of("b.xml"), server.files("/done"));
        stopped(run);
    }

    @Test
    void aDirectoryWhoseNameMatchesIsNeverTakenNorReadIntoAndTakesNoPlaceInTheRound() throws IOException {
        Path dir = server.mkdir("/inbox/old.xml");
        Files.writeString(dir.resolve("inside.xml"), "<inside/>");
        Files.setLastModifiedTime(dir, FileTime.from(EmbeddedSftp.FIRST_MTIME.minusSeconds(60)));   // older than every file
        server.drop("/inbox", "b.xml", Buffer.buffer("b"));
        ReceiveRun run = started(Map.of(SftpAdapter.GLOB.name(), "*.xml", SftpAdapter.MAX_FILES.name(), 1L));
        round(run);
        assertEquals(List.of("b.xml"), names(), "the round's one file is the file, not the older directory");
        assertTrue(Files.isRegularFile(dir.resolve("inside.xml")), "the directory is left alone");
        assertFalse(server.opened("/inbox/old.xml/inside.xml"), "and not read into");
        assertEquals(1, server.sessionsCreated(), "no round failed on it");
        stopped(run);
    }

    @Test
    void aFileYoungerThanTheMinimumAgeIsTakenOnceTheClockReachesItsAge() {
        Instant mtime = FakeRuntime.T0.minusSeconds(10);
        server.drop("/inbox", "young.xml", Buffer.buffer("young"), mtime);
        ReceiveRun run = started(Map.of(SftpAdapter.MIN_AGE.name(), 60_000L));
        round(run);
        assertEquals(List.of(), got, "ten seconds old");
        rt.clock().advance(Duration.ofSeconds(50).minusMillis(1));
        round(run);
        assertEquals(List.of(), got, "a millisecond short of the minimum age");
        rt.clock().advance(Duration.ofMillis(1));
        round(run);
        assertEquals(List.of("young.xml"), names(), "taken at exactly the minimum age");
        stopped(run);
    }

    @Test
    void aFileOfExactlyTheLargestBodyIsDeliveredAndOneByteMoreIsRefusedUnread() {
        server.mkdir("/error");
        server.drop("/inbox", "exact.bin", Buffer.buffer("y".repeat(100)));
        server.drop("/inbox", "big.bin", Buffer.buffer("x".repeat(101)));
        ReceiveRun run = started(Map.of(SftpAdapter.ERROR_DIR.name(), "/error"), 100);
        round(run);
        assertEquals(List.of("exact.bin"), names());
        assertEquals(100, got.getFirst().body().size());
        assertEquals(Set.of("big.bin"), server.files("/error"));
        assertFalse(server.opened("/inbox/big.bin"), "never read");
        assertEquals(Set.of(), server.files("/inbox"));
        stopped(run);
    }

    @Test
    void aRoundThatCannotConnectFailsAndKeepsTheFileAndOnceTheServerIsBackTheNextRoundDelivers() throws IOException {
        server.drop("/inbox", "before.xml", Buffer.buffer("before"));
        ReceiveRun run = started(Map.of());
        round(run);
        int port = server.port();
        server.close();   // the partner goes down
        server.drop("/inbox", "kept.xml", Buffer.buffer("kept"));
        assertTrue(settled(run.round(() -> true)).failed(), "nothing listens: the round fails");
        assertEquals(List.of("before.xml"), names());
        assertEquals(Set.of("kept.xml"), server.files("/inbox"), "the file stays");
        server = EmbeddedSftp.start(root, port, EmbeddedSftp.HOST_KEY);   // back: same address, same key, same files
        round(run);
        assertEquals(List.of("before.xml", "kept.xml"), names(), "the same part connects again");
        assertEquals(Set.of(), server.files("/inbox"));
        stopped(run);
    }

    @Test
    void aRoundToAPortNothingListensOnFailsAndTakesNothing() {
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        ReceiveRun run = started(Map.of(SftpAdapter.PORT.name(), (long) Ports.free()));
        assertTrue(settled(run.round(() -> true)).failed(), "nothing listens there");
        assertEquals(List.of(), got);
        assertEquals(Set.of("a.xml"), server.files("/inbox"));
        assertEquals(0, server.sessionsCreated());
        stopped(run);
    }

    @Test
    void aDirectoryThatCannotBeListedFailsTheRoundAndDropsTheSessionAndOnceItExistsTheNextRoundDelivers() {
        ReceiveRun run = started(Map.of(SftpAdapter.DIR.name(), "/missing"));
        assertTrue(settled(run.round(() -> true)).failed(), "no such directory");
        assertEquals(1, server.sessionsCreated());
        assertTrue(EmbeddedSftp.soon(() -> server.sessionsClosed() == 1), "the failed round dropped its session");
        server.mkdir("/missing");
        server.drop("/missing", "late.xml", Buffer.buffer("late"));
        round(run);
        assertEquals(List.of("late.xml"), names());
        assertEquals(2, server.sessionsCreated(), "on a new session");
        stopped(run);
    }

    @Test
    void withNoDirTheLoginDirectoryIsRead() {
        server.drop("/", "home.xml", Buffer.buffer("home"));
        server.drop("/inbox", "elsewhere.xml", Buffer.buffer("elsewhere"));
        Map<String, Object> values = new HashMap<>(base());
        values.remove(SftpAdapter.DIR.name());
        ReceiveRun run = startedWith(values, 1_000_000);
        round(run);
        assertEquals(List.of("home.xml"), names(), "the login directory's file, not the subdirectory's");
        assertEquals("/home.xml", got.getFirst().get(SftpAdapter.PATH).orElseThrow(), "its path in the login directory the server names");
        assertEquals(Set.of(), server.files("/"), "deleted from the login directory");
        assertEquals(Set.of("elsewhere.xml"), server.files("/inbox"), "another directory is never touched");
        stopped(run);
    }

    @Test
    void aDirWithATrailingSlashJoinsItsFilesOnce() {
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        ReceiveRun run = started(Map.of(SftpAdapter.DIR.name(), "/inbox/"));
        round(run);
        assertEquals("/inbox/a.xml", got.getFirst().get(SftpAdapter.PATH).orElseThrow());
        assertEquals(Set.of(), server.files("/inbox"), "deleted under the joined path");
        stopped(run);
    }

    @Test
    void thePasswordAndTheHostKeyAreReadOnceAtEachLoginAndNotForARoundOnTheKeptSession() {
        AtomicInteger hostKeyReads = new AtomicInteger();
        Map<String, Object> values = new HashMap<>(base());
        values.put(SftpAdapter.HOST_KEY.name(), Secret.of("secret://sftp-host-key", () -> {
            hostKeyReads.incrementAndGet();
            return server.hostKey();
        }));
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        ReceiveRun run = startedWith(values, 1_000_000);
        round(run);
        assertEquals(List.of(1, 1), List.of(secretReads.get(), hostKeyReads.get()), "the first login read each once");
        server.drop("/inbox", "b.xml", Buffer.buffer("b"));
        server.onNextReading((session, path) -> { throw new IOException("disk error (the test)"); });
        assertTrue(settled(run.round(() -> true)).failed(), "a round on the kept session, its read failed");
        assertEquals(List.of(1, 1), List.of(secretReads.get(), hostKeyReads.get()), "the kept session read neither again");
        round(run);
        assertEquals(2, server.sessionsCreated(), "the failed round dropped the session: a second login");
        assertEquals(List.of(2, 2), List.of(secretReads.get(), hostKeyReads.get()), "the second login read each once more");
        assertEquals(List.of("a.xml", "b.xml"), names());
        stopped(run);
    }

    @Test
    void credentialsOverwrittenBetweenTwoSessionsLogTheNextSessionInAsTheNewUser() {
        server.login("partner", "first-password");
        AtomicReference<Secret.Credentials> held = new AtomicReference<>(new Secret.Credentials("partner", "first-password"));
        AtomicInteger reads = new AtomicInteger();
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        server.onNextReading((session, path) -> { throw new IOException("disk error (the test)"); });
        Map<String, Object> values = new HashMap<>(base());
        values.remove(SftpAdapter.USER.name());
        values.put(SftpAdapter.PASSWORD.name(), Secret.credentials("secret://partner-login", () -> {
            reads.incrementAndGet();
            return held.get();
        }));
        ReceiveRun run = startedWith(values, 1_000_000);
        assertTrue(settled(run.round(() -> true)).failed(), "the read failed");
        assertTrue(server.opened("/inbox/a.xml"), "after the first session logged in as partner");
        assertEquals(1, reads.get(), "its login read the credentials once");
        server.login("partner-2", "second-password");
        held.set(new Secret.Credentials("partner-2", "second-password"));
        round(run);
        assertEquals(List.of("a.xml"), names(), "the second session logged in by the new credentials");
        assertEquals(2, reads.get(), "and read them once");
        assertEquals(2, server.sessionsCreated());
        stopped(run);
    }

    @Test
    void aKeyPairOverwrittenBetweenTwoSessionsIsTheNextSessionsKeyAndTheOnlyKeyOffered() {
        KeyPair first = EmbeddedSftp.ecKey();
        KeyPair second = EmbeddedSftp.ecKey();
        server.authorize(first.getPublic());
        AtomicReference<KeyPair> held = new AtomicReference<>(first);
        server.drop("/inbox", "k.xml", Buffer.buffer("k"));
        server.onNextReading((session, path) -> { throw new IOException("disk error (the test)"); });
        Map<String, Object> values = new HashMap<>(base());
        values.remove(SftpAdapter.PASSWORD.name());
        values.put(SftpAdapter.PRIVATE_KEY.name(), keyPair(held::get));
        ReceiveRun run = startedWith(values, 1_000_000);
        assertTrue(settled(run.round(() -> true)).failed(), "the read failed");
        assertTrue(server.opened("/inbox/k.xml"), "after the first session logged in by the first key");
        assertTrue(only(first, server.offeredKeys()), "the key pair was the only key offered: " + server.offeredKeys());
        server.authorize(second.getPublic());
        held.set(second);
        round(run);
        assertEquals(List.of("k.xml"), names(), "the second session logged in by the new key, which alone the server takes now");
        List<PublicKey> offered = server.offeredKeys();
        int firstOfSecond = offered.size() - 1;
        while (firstOfSecond > 0 && KeyUtils.compareKeys(offered.get(firstOfSecond - 1), second.getPublic())) firstOfSecond--;
        assertTrue(only(first, offered.subList(0, firstOfSecond)) && only(second, offered.subList(firstOfSecond, offered.size())),
                "the second login offered the new key alone: " + offered);
        assertEquals(0, server.passwordChecks(), "and no password");
        stopped(run);
    }

    @Test
    void aWrongHostKeySendsNeitherCredentialsNorAKeyPairAndTakesNoFile() {
        KeyPair key = EmbeddedSftp.ecKey();
        server.authorize(key.getPublic());   // the login itself would succeed: only the host key refuses
        server.drop("/inbox", "secret.xml", Buffer.buffer("<secret/>"));
        Secret wrong = Secret.of("secret://sftp-host-key", () -> EmbeddedSftp.fingerprint(EmbeddedSftp.OTHER_KEY));
        Map<String, Object> byCredentials = new HashMap<>(base());
        byCredentials.remove(SftpAdapter.USER.name());
        byCredentials.put(SftpAdapter.PASSWORD.name(), Secret.credentials("secret://sftp-login",
                () -> new Secret.Credentials(EmbeddedSftp.USER, EmbeddedSftp.PASSWORD)));
        byCredentials.put(SftpAdapter.HOST_KEY.name(), wrong);
        Map<String, Object> byKeyPair = new HashMap<>(base());
        byKeyPair.remove(SftpAdapter.PASSWORD.name());
        byKeyPair.put(SftpAdapter.PRIVATE_KEY.name(), keyPair(() -> key));
        byKeyPair.put(SftpAdapter.HOST_KEY.name(), wrong);
        for (Map<String, Object> values : List.of(byCredentials, byKeyPair)) {
            ReceiveRun run = startedWith(values, 1_000_000);
            assertTrue(settled(run.round(() -> true)).failed(), "the server's key is not the one named");
            stopped(run);
        }
        assertTrue(server.sessionsCreated() >= 2, "each did connect: the refusal is the host key's");
        assertEquals(0, server.passwordChecks(), "no password left the node");
        assertEquals(List.of(), server.offeredKeys(), "and no key was offered");
        assertEquals(List.of(), got);
        assertEquals(Set.of("secret.xml"), server.files("/inbox"));
    }

    @Test
    void aPrivateKeyTheServerDoesNotKnowOrThatCannotBeReadFailsEachRoundAndTakesNoFile() throws Exception {
        server.authorize(EmbeddedSftp.ecKey().getPublic());
        server.drop("/inbox", "k.xml", Buffer.buffer("k"));
        String unknown = EmbeddedSftp.openSsh(EmbeddedSftp.ecKey());
        for (String pem : List.of(unknown, "not a key at all", "-----BEGIN OPENSSH PRIVATE KEY-----\nnot a key\n-----END OPENSSH PRIVATE KEY-----\n")) {
            Map<String, Object> values = new HashMap<>(base());
            values.remove(SftpAdapter.PASSWORD.name());
            values.put(SftpAdapter.PRIVATE_KEY.name(), Secret.of("secret://sftp-key", () -> pem));
            ReceiveRun run = startedWith(values, 1_000_000);
            Future<Void> round = settled(run.round(() -> true));
            assertTrue(round.failed(), "no login by " + pem);
            if (!pem.equals(unknown)) assertEquals("input sftp/in/from: privateKey cannot be read", round.cause().getMessage(), "a text that is no key names the setting");
            stopped(run);
        }
        assertEquals(List.of(), got, "nothing reached the flow");
        assertEquals(Set.of("k.xml"), server.files("/inbox"), "the file stays");
    }

    @Test
    void aMoveTheServerRefusesFailsTheRoundAndTheNextRoundDeliversTheFileAgainAndMovesIt() {
        server.mkdir("/done");
        server.drop("/inbox", "k.xml", Buffer.buffer("k"));
        server.onNextMoving((session, path) -> { throw new IOException("permission denied (the test)"); });
        ReceiveRun run = started(Map.of(SftpAdapter.AFTER_SUCCESS.name(), "move", SftpAdapter.MOVE_TO.name(), "/done"));
        assertTrue(settled(run.round(() -> true)).failed(), "the refused rename fails the round");
        assertEquals(Set.of("k.xml"), server.files("/inbox"), "the file stays");
        assertEquals(Set.of(), server.files("/done"));
        round(run);
        assertEquals(List.of("k.xml", "k.xml"), names(), "delivered again");
        assertNotEquals(got.get(0).id(), got.get(1).id(), "as a new message");
        assertEquals(Set.of(), server.files("/inbox"));
        assertEquals(Set.of("k.xml"), server.files("/done"), "moved this time");
        stopped(run);
    }

    @Test
    void whileTheFlowsAckIsPendingTheFileStaysOnTheServer() {
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        Promise<Ack> later = Promise.promise();
        pending = later.future();
        AtomicBoolean removedBeforeTheAck = new AtomicBoolean();
        server.onNextRemoving((session, path) -> removedBeforeTheAck.set(!later.future().isComplete()));
        ReceiveRun run = started(Map.of());
        Future<Void> round = run.round(() -> true);
        assertTrue(EmbeddedSftp.soon(() -> got.size() == 1 && server.events().contains("close /inbox/a.xml")), "delivered, the file read and closed");
        assertEquals(Set.of("a.xml"), server.files("/inbox"), "still there while the flow has not answered");
        later.complete(new Ack.Accepted(got.getFirst().id()));
        if (settled(round).failed()) throw new AssertionError("the round failed", round.cause());
        assertFalse(removedBeforeTheAck.get(), "the delete came after the flow's Ack");
        assertEquals(Set.of(), server.files("/inbox"), "deleted once accepted");
        stopped(run);
    }

    @Test
    void aReplyDeletesTheFileAsAnAcceptedDoes() {
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        answer = Ack.Reply::new;
        ReceiveRun run = started(Map.of());
        round(run);
        assertEquals(List.of("a.xml"), names());
        assertEquals(Set.of(), server.files("/inbox"));
        stopped(run);
    }

    @Test
    void aFilesReadHandleIsClosedBeforeItsDeleteAndBeforeItsMoveIntoTheErrorDirectory() {
        server.mkdir("/error");
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        server.drop("/inbox", "bad.xml", Buffer.buffer("bad"));
        answer = e -> "bad.xml".equals(e.get(SftpAdapter.FILE).orElseThrow()) ? new Ack.Nack("refused", false) : new Ack.Accepted(e.id());
        ReceiveRun run = started(Map.of(SftpAdapter.ERROR_DIR.name(), "/error"));
        round(run);
        assertEquals(List.of("a.xml", "bad.xml"), names());
        assertBefore(server.events(), "close /inbox/a.xml", "remove /inbox/a.xml", "an accepted file's handle is closed before its delete");
        assertBefore(server.events(), "close /inbox/bad.xml", "move /inbox/bad.xml ", "a refused file's handle is closed before its move");
        stopped(run);
    }

    @Test
    void aBodyAboveTheStoresTreeLimitStreamsInIntact() {
        rt = FakeRuntime.create().withTreeLimit(4096);
        scopes = new TestScopes(rt, vertx);
        adapter = new SftpAdapter();
        adapter.begin(scopes.adapter(adapter, adapter.describe()));
        int size = 300_000;
        byte[] bytes = new byte[size];
        for (int i = 0; i < size; i++) bytes[i] = GeneratedReadStream.byteAt(i);
        server.drop("/inbox", "big.bin", Buffer.buffer(bytes));
        ReceiveRun run = started(Map.of());
        round(run);
        Body body = got.getFirst().body();
        assertTrue(size > body.store().treeLimit(), "above the store's tree limit");
        assertEquals(size, body.size(), "every byte arrived");
        assertEquals(GeneratedReadStream.expectedHash(rt.hasher(), size), body.hash(), "unaltered");
        assertEquals(Set.of(), server.files("/inbox"));
        stopped(run);
    }

    @Test
    void theMinaClientOfAPartRunsAtMostItsNioWorkers() {
        server.drop("/inbox", "a.xml", Buffer.buffer("a"));
        ReceiveRun run = started(Map.of());
        round(run);
        Map<String, Long> perClient = Thread.getAllStackTraces().keySet().stream().map(Thread::getName)
                .filter(n -> n.startsWith("sshd-SshClient[") && n.contains("-nio2-thread-"))
                .collect(Collectors.groupingBy(n -> n.substring(0, n.indexOf(']') + 1), Collectors.counting()));
        assertFalse(perClient.isEmpty(), "a MINA client names its NIO2 threads sshd-SshClient[..]-nio2-thread-N");
        perClient.forEach((client, threads) -> assertTrue(threads <= SftpAdapter.NIO_WORKERS, client + " runs " + threads + " NIO2 threads"));
        stopped(run);
    }

    @Test
    void aMoveWithoutMoveToFailsTheStart() {
        Map<String, Object> values = new HashMap<>(SftpAdapterContractTest.input(base()));
        values.put(SftpAdapter.AFTER_SUCCESS.name(), "move");
        ReceiveRun run = scopes.receive(adapter, adapter.describe(), "sftp/in", values, 1_000_000, e -> Future.succeededFuture(new Ack.Accepted(e.id())));
        Future<?> start = settled(run.start());
        assertTrue(start.failed(), "no directory to move into");
        assertRefusal(start.cause(), "move-to-required", Map.of("setting", Ref.setting("moveTo"), "field", Ref.setting("afterSuccess"),
                "value", Ref.choice("afterSuccess", "move")));
    }

    @Test
    void aPlainPasswordWithNoUserFailsTheStart() {
        Map<String, Object> values = new HashMap<>(SftpAdapterContractTest.input(base()));
        values.remove(SftpAdapter.USER.name());
        ReceiveRun run = scopes.receive(adapter, adapter.describe(), "sftp/in", values, 1_000_000, e -> Future.succeededFuture(new Ack.Accepted(e.id())));
        Future<?> start = settled(run.start());
        assertTrue(start.failed(), "a plain password names no user");
        assertRefusal(start.cause(), "user-required", Map.of("setting", Ref.setting("user")));
    }

    /** A start refused by {@code failure} says its text as a phrase of {@code code} naming the settings {@code refs}. */
    private static void assertRefusal(Throwable failure, String code, Map<String, Ref> refs) {
        Phrase phrase = assertInstanceOf(Phrased.class, failure, "its refusal has a phrase").phrase();
        assertEquals(code, phrase.code(), failure.getMessage());
        assertEquals(failure.getMessage(), phrase.english(), "its text is its phrase's English");
        assertEquals(refs, phrase.refs(), "the settings as references");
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

    /** Accepts every message; at the first, deletes the server's {@code path} behind the adapter's back, as another reader would. */
    private Function<Envelope, Ack> takenMeanwhile(String path) {
        AtomicBoolean first = new AtomicBoolean(true);
        return e -> {
            if (first.getAndSet(false)) {
                try {
                    Files.delete(server.local(path));
                } catch (IOException x) {
                    throw new UncheckedIOException(x);
                }
            }
            return new Ack.Accepted(e.id());
        };
    }

    /** A key-pair secret of the pair {@code held} gives at each read, with no certificate. */
    private static Secret keyPair(Supplier<KeyPair> held) {
        return Secret.keyPair("secret://sftp-key", () -> {
            KeyPair pair = held.get();
            return new Secret.KeyPair(pair.getPrivate(), pair.getPublic(), List.of());
        });
    }

    /** Whether {@code offered} holds at least one key and every key in it is {@code key}'s public key. */
    private static boolean only(KeyPair key, List<PublicKey> offered) {
        return !offered.isEmpty() && offered.stream().allMatch(k -> KeyUtils.compareKeys(k, key.getPublic()));
    }

    /** The server recorded {@code first}, and that before the first event that starts with {@code then}. */
    private static void assertBefore(List<String> events, String first, String then, String why) {
        int a = events.indexOf(first);
        int b = IntStream.range(0, events.size()).filter(i -> events.get(i).startsWith(then)).findFirst().orElse(-1);
        assertTrue(a >= 0 && b >= 0 && a < b, why + ": '" + first + "' at " + a + ", '" + then + "...' at " + b + " in " + events);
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
        return got.stream().map(e -> e.get(SftpAdapter.FILE).orElseThrow()).toList();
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
