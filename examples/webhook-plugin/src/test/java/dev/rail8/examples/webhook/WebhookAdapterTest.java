package dev.rail8.examples.webhook;

import dev.rail8.api.Ack;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.NackException;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Settings;
import dev.rail8.ingress.SharedHttpPort;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.OneContext;
import dev.rail8.testkit.ReceiveRun;
import dev.rail8.testkit.SendRun;
import dev.rail8.testkit.TestScopes;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the contract suite leaves to the adapter: the HTTP statuses it answers its callers, how it reads a partner's answer,
 * and the flow's path. An adapter of another protocol tests its own answers and refusals here.
 */
class WebhookAdapterTest {

    static Vertx vertx;
    static SharedHttpPort port;
    static HttpClientAgent client;
    static Context context;
    final FakeRuntime rt = FakeRuntime.create();
    final TestScopes scopes = new TestScopes(rt, vertx, port);
    final WebhookAdapter adapter = new WebhookAdapter();
    final Description description = adapter.describe();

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

    @Test
    void itListensOnTheNodesPortAndSendsThroughAConnectionToItsUrl() {
        assertEquals(WebhookAdapter.TYPE, description.type());
        assertEquals(Mode.LISTENS, description.receive().orElseThrow().mode());
        assertTrue(description.receive().orElseThrow().isOnNodePort());
        assertEquals(Exchange.BOTH, description.send().orElseThrow().exchange());
        assertEquals(List.of(new Settings.Problem("/address", Settings.Problem.REQUIRED, "is required")),
                description.forms().flow().check(Map.of(), Direction.IN));
        assertEquals(List.of(new Settings.Problem("/url", Settings.Problem.REQUIRED, "is required")),
                description.forms().connection().check(Map.of(), Direction.OUT));
        assertTrue(description.forms().connects(Direction.OUT) && !description.forms().connects(Direction.IN), "a connection for sending only");
    }

    @Test
    void anInputAnswersAFinalRefusal400AnotherPath404AnotherMethod405AndABodyAboveItsLimit413() {
        ReceiveRun run = started(8, e -> Future.succeededFuture(new Ack.Nack("no such order", false)));
        try {
            assertEquals(400, status(HttpMethod.POST, "/webhook/in", "order"));
            assertEquals(404, status(HttpMethod.POST, "/webhook/other", "order"), "the port answers a path nothing serves");
            assertEquals(405, status(HttpMethod.GET, "/webhook/in", ""));
            assertEquals(413, status(HttpMethod.POST, "/webhook/in", "nine bytes"));
        } finally {
            run.stop().await();
        }
    }

    @Test
    void anInputAnswersAnAcceptedMessage202WithItsIdAndARetryableRefusal503() {
        AtomicReference<String> accepted = new AtomicReference<>();
        ReceiveRun run = started(1024, e -> {
            accepted.set(e.id());
            return Future.succeededFuture(new Ack.Accepted(e.id()));
        });
        try {
            HttpClientResponse res = call(HttpMethod.POST, "/webhook/in", "order");
            assertEquals(202, res.statusCode());
            assertEquals(accepted.get(), res.getHeader("x-message-id"), "the id of the message the flow accepted");
        } finally {
            run.stop().await();
        }
        ReceiveRun busy = started(1024, e -> Future.succeededFuture(new Ack.Nack("full", true)));
        try {
            assertEquals(503, status(HttpMethod.POST, "/webhook/in", "order"));
        } finally {
            busy.stop().await();
        }
    }

    /**
     * The flow's reply is answered 200 with its body and its headers, except a cookie of the node's own UI, which can share
     * this host: a reply never sets one.
     */
    @Test
    void anInputAnswersTheFlowsReply200WithItsHeadersButNoCookieOfTheNodesUi() {
        List<String> cookies = new ArrayList<>(HttpIngress.PLATFORM_COOKIES.stream().sorted().map(name -> name + "=taken; Path=/").toList());
        cookies.add("partner=kept; Path=/");
        for (String cookie : cookies) {
            ReceiveRun run = started(1024, e -> Future.succeededFuture(new Ack.Reply(
                    rt.ingress("test/in", new Headers(Map.of("set-cookie", cookie, "x-order", "7")), Buffer.buffer("the reply")))));
            try {
                Answer answer = OneContext.call(context, () -> client.request(HttpMethod.POST, port.port(), "127.0.0.1", "/webhook/in")
                        .compose(req -> req.send("order"))
                        .compose(res -> res.body().map(body -> new Answer(res.statusCode(), res.headers().getAll("set-cookie"),
                                res.getHeader("x-order"), body.toString())))).await();
                assertEquals(200, answer.status(), cookie);
                assertEquals("the reply", answer.body(), cookie);
                assertEquals("7", answer.order(), "the reply's other headers pass: " + cookie);
                assertEquals(cookie.startsWith("partner=") ? List.of(cookie) : List.of(), answer.cookies(), cookie);
            } finally {
                run.stop().await();
            }
        }
    }

    /** What a caller of an input heard: the status, the cookies set, the reply's {@code x-order} header and the body. */
    record Answer(int status, List<String> cookies, String order, String body) {}

    @Test
    void aPartnersRefusalFailsTheSendRetryableFor429And5xxAndFinalOtherwise() {
        for (int status : new int[] {400, 404, 429, 500, 503}) {
            HttpServer partner = vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(b -> req.response().setStatusCode(status).end("why: " + status)))
                    .listen(0, "127.0.0.1").await();
            SendRun run = scopes.send(adapter, description, "partner", Map.of("url", "http://127.0.0.1:" + partner.actualPort() + "/"));
            try {
                Future<Envelope> sent = send(run, Map.of());
                sent.otherwiseEmpty().await();
                NackException nack = assertInstanceOf(NackException.class, sent.cause(), status + ": " + sent.cause());
                assertEquals(status == 429 || status >= 500, nack.retryable(), status + ": " + nack);
                assertEquals("HTTP " + status + " from partner", nack.reason(), "the status and the connection, nothing of the partner's answer");
                assertEquals("status-from", nack.phrase().code(), "said as the declared phrase, which a screen translates");
            } finally {
                run.close().await();
                partner.close().await();
            }
        }
    }

    /** A 204 is the message taken one way, which goes on as it was; another 2xx is the reply, the next step's. */
    @Test
    void a204IsSentAndAnother2xxIsTheReplyAndTheFlowsPathIsAddedToTheUrl() {
        List<String> paths = new CopyOnWriteArrayList<>();
        HttpServer partner = vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(b -> {
            paths.add(req.path());
            if (req.path().endsWith("/orders")) req.response().setStatusCode(204).end();
            else req.response().setStatusCode(201).end("the answer");
        })).listen(0, "127.0.0.1").await();
        SendRun run = scopes.send(adapter, description, "partner", Map.of("url", "http://127.0.0.1:" + partner.actualPort() + "/hook/"));
        try {
            Envelope sent = send(run, Map.of(WebhookAdapter.PATH.name(), "/orders")).await();
            assertEquals(0, sent.step(), "sent: the message itself goes on");
            Envelope reply = send(run, Map.of()).await();
            assertEquals(1, reply.step(), "the reply is the next step's");
            assertEquals("the answer", rt.blobs().read(reply.body().key()).await().toString());
            assertEquals(List.of("/hook/orders", "/hook/"), paths, "the flow's path is added to the connection's URL");
        } finally {
            run.close().await();
            partner.close().await();
        }
    }

    /** A started input of the flow {@code test/in} at {@code /webhook/in}, bodies up to {@code maxBodyBytes}, its flow {@code flow}. */
    private ReceiveRun started(long maxBodyBytes, Function<Envelope, Future<Ack>> flow) {
        ReceiveRun run = scopes.receive(adapter, description, "test/in", Map.of(HttpIngress.ADDRESS.name(), "/in"), maxBodyBytes, flow);
        run.start().await();
        return run;
    }

    /** One send of a message of the flow {@code test/out}, the flow's settings {@code settings}, 30 seconds left. */
    private Future<Envelope> send(SendRun run, Map<String, Object> settings) {
        return run.send(rt.ingress("test/out", Headers.empty(), Buffer.buffer("order")), "send", settings, 1024, () -> Duration.ofSeconds(30));
    }

    private static int status(HttpMethod method, String path, String body) {
        return call(method, path, body).statusCode();
    }

    private static HttpClientResponse call(HttpMethod method, String path, String body) {
        return OneContext.call(context, () -> client.request(method, port.port(), "127.0.0.1", path).compose(req -> req.send(body))).await();
    }
}
