package dev.rail8.components.http;

import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.NackException;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.net.NetServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every way a send of an http connection fails, as its failure reads down the whole cause chain: a partner nobody listens
 * for, one that closes the connection, one that speaks no TLS to an https url, a redirect, an answer of 500, 503 or 429, a
 * timeout, and a step's path with a query. None of them carries the query of the url or of the path, nor the value of a
 * header the message sends. A partner's non-2xx answer fails the send with its status and the connection's name, nothing of
 * the answer's body.
 */
@Timeout(60)
class HttpConnectionFailureTextTest {

    static final String QUERY_KEY = "K-SECRET-1";
    static final String HEADER_VALUE = "H-SECRET-2";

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

    Envelope out() {
        return rt.ingress("f", Headers.empty().with("x-token", HEADER_VALUE), Buffer.buffer("x"));
    }

    String answering(int status, String location) {
        return answering(status, location, "");
    }

    String answering(int status, String location, String body) {
        HttpServer s = vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(b -> {
            var res = req.response().setStatusCode(status);
            if (location != null) res.putHeader("location", location);
            res.end(body);
        })).listen(0, "127.0.0.1").await();
        servers.add(s);
        return "http://127.0.0.1:" + s.actualPort();
    }

    String silent() {
        HttpServer s = vertx.createHttpServer().requestHandler(req -> {}).listen(0, "127.0.0.1").await();
        servers.add(s);
        return "http://127.0.0.1:" + s.actualPort();
    }

    String closing() {
        NetServer s = vertx.createNetServer().connectHandler(socket -> socket.handler(bytes -> socket.close())).listen(0, "127.0.0.1").await();
        sockets.add(s);
        return "http://127.0.0.1:" + s.actualPort();
    }

    static int closedPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** The failure of one send through a connection to {@code url}, {@code path} for the step when not null. */
    Throwable failureOf(Map<String, Object> values, String path) throws Exception {
        Parts.Connection c = parts.connection(values);
        try {
            Future<Envelope> f = path == null ? c.send(out(), 4096) : c.send(out(), path, 4096);
            f.otherwiseEmpty().await(15, TimeUnit.SECONDS);
            assertTrue(f.failed(), "the send fails: " + f);
            return f.cause();
        } finally {
            c.close().await();
        }
    }

    @Test
    void noFailureOfASendCarriesAQueryOrAHeaderValue() throws Exception {
        String query = "?key=" + QUERY_KEY;
        Map<String, Map<String, Object>> withUrlQuery = Map.of(
                "nobody listens", Map.of("url", "http://127.0.0.1:" + closedPort() + "/in" + query),
                "the connection is closed", Map.of("url", closing() + "/in" + query),
                "no TLS behind https", Map.of("url", answering(200, null).replace("http://", "https://") + "/in" + query),
                "a redirect", Map.of("url", answering(302, "/elsewhere" + query) + "/in" + query),
                "500", Map.of("url", answering(500, null) + "/in" + query),
                "503", Map.of("url", answering(503, null) + "/in" + query),
                "429", Map.of("url", answering(429, null) + "/in" + query),
                "a timeout", Map.of("url", silent() + "/in" + query, "timeoutMs", 200));
        List<String> leaked = new ArrayList<>();
        for (var c : withUrlQuery.entrySet()) leaked.addAll(leaks(c.getKey(), failureOf(c.getValue(), null)));
        leaked.addAll(leaks("a timeout with the step's path", failureOf(Map.of("url", silent(), "timeoutMs", 200), "/in")));
        for (String path : List.of("/in" + query, "/in#" + QUERY_KEY, "in" + query)) {
            leaked.addAll(leaks("the step's path " + path.substring(0, 3), failureOf(Map.of("url", answering(200, null)), path)));
        }
        assertEquals(List.of(), leaked);
    }

    @Test
    void aFailedSendNamesTheStatusAndTheConnectionAndNothingOfThePartnersAnswer() throws Exception {
        String answer = "ANSWER-3 of the partner";
        List<String> texts = new ArrayList<>();
        for (int status : List.of(400, 404, 429, 500, 502, 503)) {
            Throwable failure = failureOf(Map.of("url", answering(status, null, answer)), null);
            assertEquals("HTTP " + status + " from partner", failure instanceof NackException n ? n.reason() : failure.getMessage(), String.valueOf(failure));
            for (Throwable t = failure; t != null; t = t.getCause()) texts.add(status + ": " + t);
        }
        assertEquals(List.of(), texts.stream().filter(t -> t.contains("ANSWER-3")).toList());
    }

    /** Each message down the chain of {@code failure} that carries the query key or the header value, named by {@code what}. */
    static List<String> leaks(String what, Throwable failure) {
        List<String> found = new ArrayList<>();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            String text = String.valueOf(t);
            if (text.contains(QUERY_KEY) || text.contains(HEADER_VALUE)) found.add(what + ": " + text);
        }
        return found;
    }
}
