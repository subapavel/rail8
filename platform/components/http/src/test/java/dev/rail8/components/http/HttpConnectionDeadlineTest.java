package dev.rail8.components.http;

import dev.rail8.api.Deadline;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.NackException;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Ref;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static dev.rail8.components.http.HttpAdapterTest.soon;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Beside {@link HttpAdapterTest}: the http connection's own bounds. A {@code timeoutMs} expiry is the same retryable
 * {@link NackException} as a cut send, whether the deadline is far or near; a send with no time left sends no request; a send
 * cut while it still waits for a pooled connection is reset unsent when the connection comes — the partner never sees it; a
 * send waits for a pooled connection while its live deadline leaves time, however little it had when it started, and one
 * whose wait reaches its deadline is cut, meeting no retry condition; a timer that refuses the cut fails the send and sends
 * nothing; a re-read that fires after its send settled (its cancel came too late) arms no other; a send is cut on Vert.x
 * timers as on the fake one.
 */
@Timeout(60)
class HttpConnectionDeadlineTest {

    static Vertx vertx;
    final FakeRuntime rt = FakeRuntime.create();
    /** The connections' cuts run on the case's fake timer: nothing is cut unless the case moves the fake clock. */
    final Parts parts = new Parts(vertx, rt.blobs(), rt.ids(), rt.timer(), HttpIngress.NONE);
    final List<HttpServer> servers = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void start() { vertx = Vertx.vertx(); }

    @AfterAll
    static void stop() { vertx.close().await(); }

    @AfterEach
    void closeServers() { servers.forEach(s -> s.close().await()); }

    /** A partner that records each request's {@code x-tag} and answers it only when the case ends its response. */
    final List<String> tags = new CopyOnWriteArrayList<>();
    final Map<String, HttpServerResponse> open = new java.util.concurrent.ConcurrentHashMap<>();

    /** The url of a fresh partner as above. */
    String partner() {
        HttpServer s = vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(b -> {
            String tag = req.getHeader("x-tag");
            tags.add(tag);
            open.put(tag, req.response());
        })).listen(0, "127.0.0.1").await();
        servers.add(s);
        return "http://127.0.0.1:" + s.actualPort() + "/in";
    }

    /** A connection of {@link #parts} to a fresh partner, {@code extra} added to its values. */
    Parts.Connection connection(Map<String, Object> extra) {
        String url = partner();
        Map<String, Object> values = new java.util.HashMap<>(Map.of("url", url));
        values.putAll(extra);
        return parts.connection(values);
    }

    Envelope tagged(String tag) {
        return rt.ingress("f", Headers.empty().with("x-tag", tag), Buffer.buffer(tag));
    }

    static Throwable failureOf(Future<?> f) throws Exception {
        f.otherwiseEmpty().await(10, TimeUnit.SECONDS);
        assertTrue(f.failed(), "expected a failure: " + f);
        return f.cause();
    }

    @Test
    void aTimeoutMsExpiryIsARetryableNackWhetherTheDeadlineIsFarOrNear() throws Exception {
        Parts.Connection p = connection(Map.of("timeoutMs", 200));
        try {
            NackException plain = assertInstanceOf(NackException.class, failureOf(p.send(tagged("plain"), 4096)), "the partner never answers");
            assertTrue(plain.retryable(), "retryable, as a cut is: " + plain);
            NackException bounded = assertInstanceOf(NackException.class, failureOf(p.send(tagged("bounded"), null, 4096, () -> Duration.ofMinutes(1))),
                    "a bounded send with a minute left still times out after timeoutMs");
            assertTrue(bounded.retryable(), bounded.toString());
            // timeoutMs covers the wait for a connection as well as the answer: either send can time out before its request
            // is written, so the partner sees the sends in order, any of them possibly missing, and nothing else
            List<String> seen = new java.util.ArrayList<>(tags);   // a copy that keeps a null tag, so the check fails on it
            assertTrue(List.of(List.of(), List.of("plain"), List.of("bounded"), List.of("plain", "bounded")).contains(seen),
                    "the partner saw [plain, bounded] in order, any of them possibly missing: " + seen);
        } finally {
            p.close().await();
        }
    }

    /** A timed-out send's Nack names the connection, never the request's path or query. */
    @Test
    void aTimedOutSendNamesTheConnectionNotTheRequest() throws Exception {
        Parts.Connection p = connection(Map.of("timeoutMs", 200, "url", partner() + "/orders?ref=r-17"));
        try {
            NackException timedOut = assertInstanceOf(NackException.class, failureOf(p.send(tagged("named"), 4096)), "the partner never answers");
            assertEquals(List.of("named"), tags, "fixture: the request reached the partner");
            assertEquals("HTTP request to partner timed out", timedOut.reason());
            assertEquals(Phrase.of("request-timed-out", "HTTP request to {connection} timed out", "connection", Ref.connection("partner")),
                    timedOut.phrase(), "its phrase says the same, the connection as a reference");
        } finally {
            p.close().await();
        }
    }

    @Test
    void aSendWithNoTimeLeftSendsNoRequest() throws Exception {
        Parts.Connection p = connection(Map.of());
        try {
            for (Duration left : List.of(Duration.ZERO, Duration.ofMillis(-5))) {
                NackException refused = assertInstanceOf(NackException.class, failureOf(p.send(tagged("late"), null, 4096, () -> left)), left + " left");
                assertTrue(refused.retryable(), refused.toString());
                assertEquals("deadline-passed", refused.phrase().code(), "its phrase");
                assertEquals(refused.reason(), refused.phrase().english(), "its phrase's English is its text");
                assertEquals(Ref.connection("partner"), refused.phrase().refs().get("connection"), "the connection as a reference");
            }
            Future<Envelope> inTime = p.send(tagged("in-time"), null, 4096, () -> Duration.ofMinutes(1));
            assertTrue(soon(() -> open.containsKey("in-time")), "witness: with time left the request goes out: " + tags);
            open.get("in-time").setStatusCode(202).end();
            inTime.await(10, TimeUnit.SECONDS);
            assertEquals(List.of("in-time"), tags, "the refused sends never reached the partner");
        } finally {
            p.close().await();
        }
    }

    @Test
    void aSendCutWhileItWaitsForAConnectionIsResetUnsent() throws Exception {
        Parts.Connection p = connection(Map.of("poolSize", 1));
        try {
            Future<Envelope> first = p.send(tagged("first"), 4096);
            assertTrue(soon(() -> open.containsKey("first")), "fixture: the first send holds the pool's one connection: " + tags);
            AtomicReference<Instant> until = new AtomicReference<>(rt.clock().instant().plusSeconds(5));
            Deadline d = () -> Duration.between(rt.clock().instant(), until.get());
            Future<Envelope> waiting = p.send(tagged("cut"), null, 4096, d);   // waits for the connection
            rt.clock().advance(Duration.ofSeconds(5));
            NackException cut = assertInstanceOf(NackException.class, failureOf(waiting), "cut at its deadline while it waited");
            assertTrue(cut.retryable(), cut.toString());

            open.get("first").setStatusCode(202).end();   // the connection frees: the cut request gets it, and is reset unsent
            first.await(10, TimeUnit.SECONDS);
            Future<Envelope> third = p.send(tagged("third"), 4096);
            assertTrue(soon(() -> open.containsKey("third")), "the next send goes out: " + tags);
            open.get("third").setStatusCode(202).end();
            third.await(10, TimeUnit.SECONDS);
            assertEquals(List.of("first", "third"), tags, "the cut send never reached the partner");
        } finally {
            p.close().await();
        }
    }

    @Test
    void aSendWaitingForAConnectionWaitsWhileItsDeadlineLeavesTime() throws Exception {
        Parts.Connection p = connection(Map.of("poolSize", 1));
        try {
            Future<Envelope> first = p.send(tagged("first"), 4096);
            assertTrue(soon(() -> open.containsKey("first")), "fixture: the first send holds the pool's one connection: " + tags);
            AtomicReference<Instant> until = new AtomicReference<>(rt.clock().instant().plusMillis(1));
            Future<Envelope> waiting = p.send(tagged("second"), null, 4096, () -> Duration.between(rt.clock().instant(), until.get()));
            until.set(rt.clock().instant().plusSeconds(60));   // its deadline grows, as a renewed fence's does
            rt.clock().advance(Duration.ofMillis(1));   // the cut's re-read at the millisecond finds the minute: it re-arms
            vertx.timer(100, TimeUnit.MILLISECONDS).await();   // real time well past the millisecond the send had when it started
            assertFalse(waiting.isComplete(), "still waiting for the connection, its deadline a minute away: " + waiting.cause());

            open.get("first").setStatusCode(202).end();   // the connection frees: the waiting send gets it
            first.await(10, TimeUnit.SECONDS);
            assertTrue(soon(() -> open.containsKey("second")), "the waiting send goes out: " + tags);
            open.get("second").setStatusCode(202).end();
            waiting.await(10, TimeUnit.SECONDS);
            assertEquals(List.of("first", "second"), tags);
        } finally {
            p.close().await();
        }
    }

    @Test
    void aSendWhoseWaitForAConnectionReachesItsDeadlineIsCutAndMeetsNoRetryCondition() throws Exception {
        dev.rail8.api.Timer late = (delay, task) -> {   // a Vert.x timer that fires 100 ms late, as one may on a busy node
            long id = vertx.setTimer(Math.max(1, delay.toMillis()) + 100, fired -> task.run());
            return () -> vertx.cancelTimer(id);
        };
        Parts onLateTimers = new Parts(vertx, rt.blobs(), rt.ids(), late, HttpIngress.NONE);
        Parts.Connection p = onLateTimers.connection(Map.of("url", partner(), "poolSize", 1));
        try {
            Future<Envelope> first = p.send(tagged("first"), 4096);
            assertTrue(soon(() -> open.containsKey("first")), "fixture: the first send holds the pool's one connection: " + tags);
            Instant until = Instant.now().plusMillis(150);   // the real clock: Vert.x timers run on it
            Throwable failure = failureOf(p.send(tagged("second"), null, 4096, () -> Duration.between(Instant.now(), until)));
            NackException cut = assertInstanceOf(NackException.class, failure, "cut at its deadline while it waited for a connection");
            assertTrue(cut.retryable(), cut.toString());
            assertEquals("request-cut", cut.phrase().code(), "the cut at the deadline, not a timeout: " + cut);
            assertNull(HttpRetryConditionsTest.met(cut), "it meets no retry condition");

            open.get("first").setStatusCode(202).end();   // the connection frees: the cut request gets it, and is reset unsent
            first.await(10, TimeUnit.SECONDS);
            Future<Envelope> third = p.send(tagged("third"), 4096);
            assertTrue(soon(() -> open.containsKey("third")), "the next send goes out: " + tags);
            open.get("third").setStatusCode(202).end();
            third.await(10, TimeUnit.SECONDS);
            assertEquals(List.of("first", "third"), tags, "the cut send never reached the partner");
        } finally {
            p.close().await();
        }
    }

    @Test
    void aTimerThatRefusesTheCutFailsTheSendAndSendsNothing() throws Exception {
        IllegalStateException refused = new IllegalStateException("timer shut down");
        dev.rail8.api.Timer shutDown = (delay, task) -> { throw refused; };
        Parts timed = new Parts(vertx, rt.blobs(), rt.ids(), shutDown, HttpIngress.NONE);
        String url = partner();
        Parts.Connection p = timed.connection(url);
        Parts.Connection working = parts.connection(url);
        try {
            Future<Envelope> sent = p.send(tagged("unarmed"), null, 4096, () -> Duration.ofMinutes(1));   // a refusal is a failed future, never a throw
            assertSame(refused, failureOf(sent), "the timer's own failure, as it threw");
            Future<Envelope> plain = working.send(tagged("witness"), 4096);   // the same partner, through a timer that arms the cut
            assertTrue(soon(() -> open.containsKey("witness")), "witness: the partner is reachable: " + tags);
            open.get("witness").setStatusCode(202).end();
            plain.await(10, TimeUnit.SECONDS);
            assertEquals(List.of("witness"), tags, "the refused send never reached the partner");
        } finally {
            p.close().await();
            working.close().await();
        }
    }

    @Test
    void aReReadThatFiresAfterItsSendSettledArmsNoOther() throws Exception {
        java.util.concurrent.atomic.AtomicInteger schedules = new java.util.concurrent.atomic.AtomicInteger();
        dev.rail8.api.Timer lateCancels = (delay, task) -> {   // every cancel comes too late: the task still fires
            schedules.incrementAndGet();
            rt.timer().schedule(delay, task);
            return () -> false;
        };
        Parts timed = new Parts(vertx, rt.blobs(), rt.ids(), lateCancels, HttpIngress.NONE);
        HttpServer s = vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(b -> req.response().setStatusCode(202).end()))
                .listen(0, "127.0.0.1").await();
        servers.add(s);
        String url = "http://127.0.0.1:" + s.actualPort() + "/in";
        Parts.Connection p = timed.connection(url);
        try {
            AtomicReference<Instant> until = new AtomicReference<>(rt.clock().instant().plusSeconds(5));
            p.send(tagged("answered"), null, 4096, () -> Duration.between(rt.clock().instant(), until.get())).await(10, TimeUnit.SECONDS);
            assertEquals(1, schedules.get(), "fixture: one cut armed for the send");
            until.set(rt.clock().instant().plusSeconds(10));   // the deadline still open when the stale re-read fires
            rt.clock().advance(Duration.ofSeconds(5));
            assertEquals(1, schedules.get(), "a re-read for a settled send stops there: it arms no other, though time is left");
        } finally {
            p.close().await();
        }
    }

    @Test
    void aSendIsCutOnVertxTimers() throws Exception {
        dev.rail8.api.Timer vertxTimer = (delay, task) -> {
            long id = vertx.setTimer(Math.max(1, delay.toMillis()), fired -> task.run());
            return () -> vertx.cancelTimer(id);
        };
        Parts onVertx = new Parts(vertx, rt.blobs(), rt.ids(), vertxTimer, HttpIngress.NONE);
        HttpServer s = vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(b -> tags.add("silent")))   // never answers
                .listen(0, "127.0.0.1").await();
        servers.add(s);
        String url = "http://127.0.0.1:" + s.actualPort() + "/in";
        Parts.Connection p = onVertx.connection(url);
        try {
            Instant until = Instant.now().plusMillis(150);   // the real clock: Vert.x timers run on it
            Throwable failure = failureOf(p.send(tagged("silent"), null, 4096, () -> Duration.between(Instant.now(), until)));
            NackException cut = assertInstanceOf(NackException.class, failure, "cut at its deadline, the partner silent");
            assertTrue(cut.retryable() && cut.reason().contains("was cut"), "the cut, not the 30 s timeoutMs: " + cut);
            assertEquals("request-cut", cut.phrase().code(), "its phrase");
            assertEquals(cut.reason(), cut.phrase().english(), "its phrase's English is its text");
        } finally {
            p.close().await();
        }
    }
}
