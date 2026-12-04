package dev.rail8.examples.webhook

import dev.rail8.api.Ack
import dev.rail8.api.Headers
import dev.rail8.api.Presented
import dev.rail8.api.adapter.Adapter
import dev.rail8.api.adapter.Receives
import dev.rail8.api.adapter.Sends
import dev.rail8.api.plugin.HttpIngress
import dev.rail8.ingress.SharedHttpPort
import dev.rail8.testkit.AdapterContract
import dev.rail8.testkit.FakeRuntime
import dev.rail8.testkit.OneContext
import dev.rail8.testkit.ReceiveRun
import dev.rail8.testkit.SendPartner
import dev.rail8.testkit.TestScopes
import groovy.transform.CompileStatic
import io.vertx.core.Context
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.http.HttpClientAgent
import io.vertx.core.http.HttpClientRequest
import io.vertx.core.http.HttpClientResponse
import io.vertx.core.http.HttpMethod
import io.vertx.core.http.HttpServer
import io.vertx.core.http.HttpServerRequest
import io.vertx.core.http.RequestOptions
import io.vertx.core.streams.ReadStream
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll

import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The webhook adapter passes the contract suite every adapter passes, over the testkit's scopes, with real sockets on the
 * loopback interface: its inputs mount on an HTTP port of the test's own, as they would on the node's, a caller POSTs to them,
 * and its connections send to a recording HTTP server.
 */
@CompileStatic
class WebhookAdapterContractTest extends AdapterContract {

    /** Where the suite's input is served: {@code /webhook} and its {@code address}. */
    static final String PATH = '/' + WebhookAdapter.TYPE + '/in'

    static Vertx vertx
    static SharedHttpPort port
    static HttpClientAgent client
    static Context context
    private Partner partner

    WebhookAdapterContractTest() {
        super({ FakeRuntime rt, Vertx suiteVertx -> new TestScopes(rt, suiteVertx, port) })
    }

    @BeforeAll
    static void start() {
        vertx = Vertx.vertx()
        port = SharedHttpPort.loopback(vertx, [(WebhookAdapter.TYPE): '/' + WebhookAdapter.TYPE]).await()
        client = vertx.createHttpClient()
        context = vertx.getOrCreateContext()
    }

    @AfterAll
    static void stop() {
        client.close().await()
        port.close().await()
        vertx.close().await()
    }

    @AfterEach
    void closeThePartner() {
        partner?.server?.close()?.await()
        partner = null
    }

    @Override
    protected Adapter adapter() { new WebhookAdapter() }

    /** The input of every receive case is served at {@value #PATH}. */
    @Override
    protected Map<String, Object> values() { [(HttpIngress.ADDRESS.name()): (Object) '/in'] }

    /** A caller POSTs the body to the input, presenting its credential in the request's head, and hears the answer. */
    @Override
    protected Future<Ack> send(Receives adapter, ReceiveRun started, Presented presented, ReadStream<Buffer> body) {
        OneContext.call(context, {
            client.request(new RequestOptions().setMethod(HttpMethod.POST).setHost('127.0.0.1').setPort(port.port()).setURI(PATH))
                    .compose { HttpClientRequest req ->
                        credential(presented).each { String name, String value -> req.putHeader(name, value) }
                        req.setChunked(true)
                        req.send(body)
                    }.compose { HttpClientResponse res ->
                        res.body().compose { Buffer text ->
                            res.statusCode() == 202
                                    ? Future.<Ack> succeededFuture(new Ack.Accepted(res.getHeader('x-message-id')))
                                    : Future.<Ack> failedFuture(new IllegalStateException("HTTP ${res.statusCode()}: $text"))
                        }
                    }
        } as java.util.function.Supplier<Future<Ack>>)
    }

    /** What a caller sends in the request's head to present {@code presented}; a certificate goes in the TLS session instead. */
    static Map<String, String> credential(Presented presented) {
        if (presented instanceof Presented.Basic) {
            String pair = presented.user() + ':' + presented.password()
            return [authorization: 'Basic ' + Base64.encoder.encodeToString(pair.getBytes(StandardCharsets.UTF_8))]
        }
        if (presented instanceof Presented.ApiKey) return ['x-api-key': presented.key()]
        if (presented instanceof Presented.Bearer) return [authorization: 'Bearer ' + presented.token()]
        if (presented instanceof Presented.Certificate) throw new IllegalArgumentException('a certificate is presented in the TLS session')
        [:]
    }

    /** Every send case's connection sends to the case's partner. */
    @Override
    protected Map<String, Object> connectionValues() { [(WebhookAdapter.URL.name()): (Object) partner().url()] }

    @Override
    protected SendPartner partner(Sends adapter) { partner() }

    private Partner partner() {
        if (partner == null) partner = new Partner(vertx)
        partner
    }

    /**
     * The far side of a connection: an HTTP server on the loopback interface that records each request and answers it 204,
     * or 200 with the reply it was told to give, and holds the requests it takes while it is told to hold.
     */
    @CompileStatic
    static final class Partner implements SendPartner {
        final HttpServer server
        private final List<SendPartner.Received> received = new CopyOnWriteArrayList<>()
        private final List<HttpServerRequest> held = []
        private volatile Buffer reply
        private boolean holding

        Partner(Vertx vertx) {
            server = vertx.createHttpServer().requestHandler { HttpServerRequest req ->
                req.body().onSuccess { Buffer body -> take(req, body) }
            }.listen(0, '127.0.0.1').await()
        }

        String url() {
            "http://127.0.0.1:${server.actualPort()}/hook"
        }

        private synchronized void take(HttpServerRequest req, Buffer body) {
            Map<String, String> headers = [:]
            for (Map.Entry<String, String> header : req.headers()) headers[header.key.toLowerCase(Locale.ROOT)] = header.value
            received.add(new SendPartner.Received(new Headers(headers), body))
            if (holding) held.add(req)
            else answer(req)
        }

        private void answer(HttpServerRequest req) {
            Buffer given = reply
            if (given == null) req.response().setStatusCode(204).end()
            else req.response().setStatusCode(200).end(given)
        }

        @Override
        List<SendPartner.Received> received() { List.copyOf(received) }

        @Override
        void replyWith(Buffer body) { reply = body }

        @Override
        synchronized void hold() { holding = true }

        @Override
        synchronized void release() {
            holding = false
            held.each { HttpServerRequest req -> answer(req) }   // a request the adapter reset already ignores its answer
            held.clear()
        }
    }
}
