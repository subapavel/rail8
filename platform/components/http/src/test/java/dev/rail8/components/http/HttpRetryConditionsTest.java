package dev.rail8.components.http;

import dev.rail8.api.Envelope;
import dev.rail8.api.Fault;
import dev.rail8.api.Headers;
import dev.rail8.api.NackException;
import dev.rail8.api.adapter.RetryCondition;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClosedException;
import io.vertx.core.http.HttpServer;
import io.vertx.core.net.NetServer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.ServerSocket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The retry condition each failed send of an http connection carries: every non-2xx answer meets {@code status} with its
 * code, a 503 or 429 as the cause of the retryable Nack; a {@code timeoutMs} expiry meets {@code timeout}; a partner nobody
 * listens for, or one that closes the connection, meets {@code connection} and otherwise fails as the client's own failure
 * did before retry conditions: no Nack, no Fault, the same text. A 2xx answer never fails.
 */
@Timeout(60)
class HttpRetryConditionsTest {

    static Vertx vertx;
    final FakeRuntime rt = FakeRuntime.create();
    final Parts parts = new Parts(vertx, rt.blobs(), rt.ids(), rt.timer(), HttpIngress.NONE);
    final List<HttpServer> servers = new CopyOnWriteArrayList<>();
    final List<NetServer> sockets = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void start() { vertx = Vertx.vertx(); }

    @AfterAll
    static void stop() { vertx.close().await(); }

    @AfterEach
    void close() {
        servers.forEach(s -> s.close().await());
        sockets.forEach(s -> s.close().await());
    }

    /** A partner that answers every request with {@code status}. */
    String answering(int status) {
        HttpServer s = vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(b -> req.response().setStatusCode(status).end()))
                .listen(0, "127.0.0.1").await();
        servers.add(s);
        return "http://127.0.0.1:" + s.actualPort();
    }

    /** One send through a connection of {@code values}, settled. */
    Future<Envelope> sent(Map<String, Object> values) throws TimeoutException {
        Parts.Connection c = parts.connection(values);
        try {
            Future<Envelope> f = c.send(rt.ingress("f", Headers.empty(), Buffer.buffer("x")), 4096);
            f.otherwiseEmpty().await(15, TimeUnit.SECONDS);
            assertTrue(f.isComplete(), "the send settles");
            return f;
        } finally {
            c.close().await();
        }
    }

    /** The first retry condition met down the failure's causes, none when no cause carries one. */
    static RetryCondition.@Nullable Met met(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof RetryCondition.Met met) return met;
        }
        return null;
    }

    @Test
    void noTwoHundredAnswerFails() throws TimeoutException {
        List<Integer> failed = new ArrayList<>();
        for (int status = 200; status <= 299; status++) {
            if (sent(Map.of("url", answering(status) + "/in")).failed()) failed.add(status);
        }
        assertEquals(List.of(), failed);
    }

    @Test
    void everyOtherAnswerMeetsTheStatusConditionWithItsCode() throws TimeoutException {
        List<String> wrong = new ArrayList<>();
        for (int status : List.of(301, 400, 404, 418, 429, 500, 502, 503, 599)) {
            Future<Envelope> f = sent(Map.of("url", answering(status) + "/in"));
            RetryCondition.Met met = f.failed() ? met(f.cause()) : null;
            if (met == null || !met.condition().equals("status") || !met.code().equals(OptionalLong.of(status))) {
                wrong.add(status + ": " + (f.failed() ? f.cause() : "sent") + " met " + (met == null ? "none" : met.condition() + " " + met.code()));
            }
        }
        assertEquals(List.of(), wrong);
    }

    @Test
    void aFiveOhThreeOrFourTwentyNineIsARetryableNackThatCarriesTheStatus() throws TimeoutException {
        for (int status : List.of(503, 429)) {
            NackException nack = assertInstanceOf(NackException.class, sent(Map.of("url", answering(status) + "/in")).cause());
            assertTrue(nack.retryable());
            HttpStatusException carried = assertInstanceOf(HttpStatusException.class, nack.getCause());
            assertEquals(status, carried.status());
        }
    }

    @Test
    void aTimeoutMeetsTheTimeoutConditionAndKeepsNothingOfTheClientsFailure() throws TimeoutException {
        HttpServer silent = vertx.createHttpServer().requestHandler(req -> {}).listen(0, "127.0.0.1").await();
        servers.add(silent);
        Throwable failure = sent(Map.of("url", "http://127.0.0.1:" + silent.actualPort() + "/in", "timeoutMs", 200)).cause();
        NackException nack = assertInstanceOf(NackException.class, failure);
        assertTrue(nack.retryable());
        RetryCondition.Met met = met(failure);
        assertEquals("timeout", met == null ? null : met.condition());
        assertEquals(OptionalLong.empty(), met.code());
        assertNull(((Throwable) met).getCause(), "the client's failure is not kept");
    }

    @Test
    void aPartnerNobodyListensForOrThatClosesTheConnectionMeetsTheConnectionConditionAndFailsAsTheClientDid() throws Exception {
        int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        NetServer closing = vertx.createNetServer().connectHandler(socket -> socket.handler(bytes -> socket.close())).listen(0, "127.0.0.1").await();
        sockets.add(closing);
        for (String url : List.of("http://127.0.0.1:" + closed + "/in", "http://127.0.0.1:" + closing.actualPort() + "/in")) {
            Throwable failure = sent(Map.of("url", url)).cause();
            assertFalse(failure instanceof NackException, "no Nack, as before retry conditions: " + failure);
            assertFalse(failure instanceof Fault, "no Fault, as before retry conditions: " + failure);
            Throwable client = failure.getCause();
            assertTrue(client instanceof SocketException || client instanceof HttpClosedException, url + ": the client's own failure beneath: " + client);
            assertEquals(client.toString(), failure.toString(), "read as the client's failure: " + url);
            assertEquals(client.getMessage(), failure.getMessage(), url);
            assertEquals(500, HttpAdapter.status(null, failure), "a sync sender is answered as before: " + url);
            RetryCondition.Met met = assertInstanceOf(RetryCondition.Met.class, failure, url);
            assertEquals("connection", met.condition(), url);
            assertEquals(OptionalLong.empty(), met.code(), url);
        }
    }
}
