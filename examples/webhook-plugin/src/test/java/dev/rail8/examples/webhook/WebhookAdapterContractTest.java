package dev.rail8.examples.webhook;

import dev.rail8.api.Ack;
import dev.rail8.api.Headers;
import dev.rail8.api.Presented;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.ingress.SharedHttpPort;
import dev.rail8.testkit.AdapterContract;
import dev.rail8.testkit.OneContext;
import dev.rail8.testkit.ReceiveRun;
import dev.rail8.testkit.SendPartner;
import dev.rail8.testkit.TestScopes;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.streams.ReadStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The webhook adapter passes the contract suite every adapter passes, over the testkit's scopes, with real sockets on the
 * loopback interface: its inputs mount on an HTTP port of the test's own, as they would on the node's, a caller POSTs to them,
 * and its connections send to a recording HTTP server.
 */
class WebhookAdapterContractTest extends AdapterContract {

    /** Where the suite's input is served: {@code /webhook} and its {@code address}. */
    static final String PATH = "/" + WebhookAdapter.TYPE + "/in";

    static Vertx vertx;
    static SharedHttpPort port;
    static HttpClientAgent client;
    static Context context;
    private Partner partner;

    WebhookAdapterContractTest() {
        super((rt, suiteVertx) -> new TestScopes(rt, suiteVertx, port));
    }

    @BeforeAll
    static void start() {
        vertx = Vertx.vertx();
        port = SharedHttpPort.loopback(vertx, Map.of(WebhookAdapter.TYPE, "/" + WebhookAdapter.TYPE)).await();
        client = vertx.createHttpClient();
        context = vertx.getOrCreateContext();
    }

    @AfterAll
    static void stop() {
        client.close().await();
        port.close().await();
        vertx.close().await();
    }

    @AfterEach
    void closeThePartner() {
        if (partner != null) partner.server.close().await();
        partner = null;
    }

    @Override protected Adapter adapter() { return new WebhookAdapter(); }

    /** The input of every receive case is served at {@value #PATH}. */
    @Override protected Map<String, Object> values() { return Map.of(HttpIngress.ADDRESS.name(), "/in"); }

    /** A caller POSTs the body to the input, presenting its credential in the request's head, and hears the answer. */
    @Override
    protected Future<Ack> send(Receives adapter, ReceiveRun started, Presented presented, ReadStream<Buffer> body) {
        return OneContext.call(context, () -> client.request(new RequestOptions().setMethod(HttpMethod.POST).setHost("127.0.0.1")
                .setPort(port.port()).setURI(PATH)).compose(req -> {
                    credential(presented).forEach(req::putHeader);
                    req.setChunked(true);
                    return req.send(body);
                }).compose(res -> res.body().compose(text -> res.statusCode() == 202
                        ? Future.succeededFuture(new Ack.Accepted(res.getHeader("x-message-id")))
                        : Future.failedFuture(new IllegalStateException("HTTP " + res.statusCode() + ": " + text)))));
    }

    /** What a caller sends in the request's head to present {@code presented}; a certificate goes in the TLS session instead. */
    static Map<String, String> credential(Presented presented) {
        return switch (presented) {
            case Presented.Nothing nothing -> Map.of();
            case Presented.Basic basic -> Map.of("authorization", "Basic " + Base64.getEncoder().encodeToString(
                    (basic.user() + ":" + basic.password()).getBytes(StandardCharsets.UTF_8)));
            case Presented.ApiKey key -> Map.of("x-api-key", key.key());
            case Presented.Bearer bearer -> Map.of("authorization", "Bearer " + bearer.token());
            case Presented.Certificate certificate -> throw new IllegalArgumentException("a certificate is presented in the TLS session");
        };
    }

    /** Every send case's connection sends to the case's partner. */
    @Override protected Map<String, Object> connectionValues() { return Map.of(WebhookAdapter.URL.name(), partner().url()); }

    @Override protected SendPartner partner(Sends adapter) { return partner(); }

    private Partner partner() {
        if (partner == null) partner = new Partner(vertx);
        return partner;
    }

    /**
     * The far side of a connection: an HTTP server on the loopback interface that records each request and answers it 204,
     * or 200 with the reply it was told to give, and holds the requests it takes while it is told to hold.
     */
    static final class Partner implements SendPartner {
        final HttpServer server;
        private final List<Received> received = new CopyOnWriteArrayList<>();
        private final List<HttpServerRequest> held = new ArrayList<>();
        private volatile Buffer reply;
        private boolean holding;

        Partner(Vertx vertx) {
            server = vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(body -> take(req, body))).listen(0, "127.0.0.1").await();
        }

        String url() {
            return "http://127.0.0.1:" + server.actualPort() + "/hook";
        }

        private synchronized void take(HttpServerRequest req, Buffer body) {
            Map<String, String> headers = new HashMap<>();
            req.headers().forEach((name, value) -> headers.put(name.toLowerCase(Locale.ROOT), value));
            received.add(new Received(new Headers(headers), body));
            if (holding) held.add(req);
            else answer(req);
        }

        private void answer(HttpServerRequest req) {
            Buffer given = reply;
            if (given == null) req.response().setStatusCode(204).end();
            else req.response().setStatusCode(200).end(given);
        }

        @Override public List<Received> received() { return List.copyOf(received); }

        @Override public void replyWith(Buffer body) { reply = body; }

        @Override public synchronized void hold() { holding = true; }

        @Override
        public synchronized void release() {
            holding = false;
            held.forEach(this::answer);   // a request the adapter reset already ignores its answer
            held.clear();
        }
    }
}
