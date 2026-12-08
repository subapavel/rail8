package dev.rail8.runtime.git;

import dev.rail8.api.Secret;
import dev.rail8.api.Timer;
import dev.rail8.runtime.git.CopiesCache.Tip;
import dev.rail8.runtime.git.GitFailure.Reason;
import dev.rail8.runtime.git.PackageRepositoriesContract.File;
import dev.rail8.runtime.secret.SecretStore;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static dev.rail8.runtime.git.PackageRepositoriesContract.file;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The copies' object cache over https: the pool's credentials, one fetch of a repository at a time, the repository used least
 * recently dropped first and never one in use, a fetch that would pass the limit stopped, and a silent server stopped by the timer
 * on a fake clock.
 */
@Timeout(120)
class CopiesCacheHttpsTest {

    private static final String MAIN = "refs/heads/main";
    private static final String USER = "rail8-reader";
    private static final String TOKEN = "glpat-Secret-Token-4711";

    @TempDir
    Path temp;

    private final FakeClock clock = FakeClock.at(Instant.parse("2026-12-08T08:00:00Z"));
    private final FakeTimer timer = new FakeTimer(clock);
    private final AtomicInteger reads = new AtomicInteger();
    private GitSource source;
    private GitHttpsServer server;

    @BeforeEach
    void start() throws Exception {
        source = new GitSource(temp.resolve("source"));
        server = GitHttpsServer.start(temp.resolve("source"), temp.resolve("keys"));
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private Optional<SecretStore.Held> stored() {
        reads.incrementAndGet();
        return Optional.of(new SecretStore.Held(Secret.Kind.CREDENTIALS, "k1", new Secret.Credentials(USER, TOKEN)));
    }

    private CopiesCache cache(long maxBytes, Timer on) {
        GitSettings settings = new GitSettings(server.base("localhost"), "", Optional.empty(), GitSettings.TIMEOUT_DEFAULT, GitSettings.MAX_BYTES_DEFAULT);
        return new CopiesCache(settings, temp.resolve("copies"), maxBytes, clock, on, this::stored, server.clientTls().getSocketFactory());
    }

    private CopiesCache cache() {
        return cache(1L << 30, timer);
    }

    private Path cached(String repository) {
        return temp.resolve("copies").resolve(repository + ".git");
    }

    /** Runs {@code call} on a virtual thread: its failure, or null. */
    private static CompletableFuture<GitFailure> later(GitCall call) {
        CompletableFuture<GitFailure> result = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                call.run();
                result.complete(null);
            } catch (GitFailure failure) {
                result.complete(failure);
            } catch (Throwable unexpected) {
                result.completeExceptionally(unexpected);
            }
        });
        return result;
    }

    private interface GitCall {
        void run() throws GitFailure;
    }

    /** A package whose one file holds {@code bytes} random bytes, which no compression makes smaller. */
    private String commitRandom(String repository, int bytes) {
        byte[] noise = new byte[bytes];
        new Random(repository.hashCode()).nextBytes(noise);
        return source.commit(repository, "main", Map.of("package.yaml", file("name: " + repository + "\n"), "noise.bin", new File(noise)));
    }

    @Test
    void fetchesTheBranchHeadNamesWithThePoolsCredentialsReadOnceForTheFetch() throws Exception {
        String main = source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n")));
        server.requireCredentials(USER, TOKEN);

        assertEquals(new Tip(MAIN, main), cache().fetch("orders", Optional.empty()));
        assertEquals(1, reads.get());
        List<GitHttpsServer.Request> requests = server.requests();
        assertTrue(requests.stream().skip(1).allMatch(request -> request.authorization().isPresent()), "after the server's challenge: " + requests);
    }

    @Test
    void oneFetchOfARepositoryRunsAtATimeAndAFillThatWaitedForItFetchesNothing() throws Exception {
        String main = source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n")));
        CopiesCache cache = cache();
        CountDownLatch arrived = server.hold();
        CompletableFuture<GitFailure> first = later(() -> cache.fill("orders", MAIN, main));
        arrived.await();

        CompletableFuture<GitFailure> second = new CompletableFuture<>();
        Thread waiting = Thread.ofVirtual().start(() -> {
            try {
                cache.fill("orders", MAIN, main);
                second.complete(null);
            } catch (GitFailure failure) {
                second.complete(failure);
            }
        });
        while (waiting.getState() != Thread.State.WAITING) Thread.onSpinWait();
        server.release();

        assertEquals(null, first.get());
        assertEquals(null, second.get());
        assertEquals(1, server.requests().stream().filter(request -> request.path().endsWith("/info/refs")).count(), server.requests().toString());
    }

    @Test
    void dropsTheRepositoryUsedLeastRecentlyFirstAndNeverOneInUse() throws Exception {
        String a = commitRandom("a", 64 << 10);
        String b = commitRandom("b", 64 << 10);
        String c = commitRandom("c", 64 << 10);
        String d = commitRandom("d", 64 << 10);
        AtomicBoolean block = new AtomicBoolean();
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        Timer blocking = (delay, task) -> {
            if (block.compareAndSet(true, false)) {
                blocked.countDown();
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            return timer.schedule(delay, task);
        };
        CopiesCache cache = cache(180 << 10, blocking);   // two of these packages fit, three do not
        cache.fill("a", MAIN, a);
        clock.advance(Duration.ofSeconds(1));
        cache.fill("b", MAIN, b);
        clock.advance(Duration.ofSeconds(1));

        block.set(true);
        CompletableFuture<GitFailure> fetchingA = later(() -> cache.fetch("a", Optional.of(MAIN)));   // a in use, from now on
        blocked.await();
        clock.advance(Duration.ofSeconds(1));
        cache.tree("b", b);   // b used after a
        clock.advance(Duration.ofSeconds(1));
        cache.fill("c", MAIN, c);

        assertTrue(Files.isDirectory(cached("a")), "a is in use");
        assertFalse(Files.exists(cached("b")), "b is the one not in use");
        go.countDown();
        assertEquals(null, fetchingA.get());

        clock.advance(Duration.ofSeconds(1));
        cache.tree("a", a);   // a used after c
        clock.advance(Duration.ofSeconds(1));
        cache.fill("d", MAIN, d);
        assertFalse(Files.exists(cached("c")), "c is the one used least recently");
        assertEquals(List.of(true, true), List.of(Files.isDirectory(cached("a")), Files.isDirectory(cached("d"))));
    }

    @Test
    void twoFetchesOfDifferentRepositoriesTogetherKeepTheLimit() throws Exception {
        String a = commitRandom("a", 64 << 10);
        String b = commitRandom("b", 64 << 10);
        long limit = 100 << 10;   // one of these packages fits, two do not
        CopiesCache cache = cache(limit, timer);
        CountDownLatch arrived = server.hold("POST");
        CompletableFuture<GitFailure> fillingA = later(() -> cache.fill("a", MAIN, a));   // has made room, waits for its pack
        arrived.await();
        clock.advance(Duration.ofSeconds(1));
        cache.fill("b", MAIN, b);

        server.release();
        assertEquals(null, fillingA.get());
        assertTrue(Files.isDirectory(cached("a")));
        assertFalse(Files.exists(cached("b")), "b is the one not in use");
        assertTrue(bytes(temp.resolve("copies")) <= limit, "the cache holds " + bytes(temp.resolve("copies")) + " bytes");
    }

    private static long bytes(Path dir) throws IOException {
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile).mapToLong(file -> file.toFile().length()).sum();
        }
    }

    @Test
    void aFetchThatWouldStillPassTheLimitStopsAndLeavesNothing() throws Exception {
        String a = commitRandom("a", 64 << 10);
        CopiesCache cache = cache(32 << 10, timer);

        assertEquals(Reason.CACHE_FULL, assertThrows(GitFailure.class, () -> cache.fill("a", MAIN, a)).reason());
        assertFalse(Files.exists(cached("a")));
    }

    @Test
    void stopsAFetchThatWaitsOnASilentServerWhenTheTimerFires() throws Exception {
        source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n")));
        CopiesCache cache = cache();
        CountDownLatch arrived = server.hold();
        CompletableFuture<GitFailure> fetching = later(() -> cache.fetch("orders", Optional.of(MAIN)));
        arrived.await();

        clock.advance(GitSettings.TIMEOUT_DEFAULT);
        GitFailure failure = fetching.get();
        assertEquals(Reason.TIMED_OUT, failure == null ? null : failure.reason());
        assertEquals("orders at " + MAIN + ": timed out (RAIL8_GIT_TIMEOUT)", failure.getMessage());
        assertFalse(Files.exists(cached("orders")));
    }
}
