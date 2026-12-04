package dev.rail8.testkit;

import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.RequestOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Why a test's HTTP call starts on one context: the Vert.x client keeps no chunk that reaches a response before its
 * {@code body()} is set, so a body asked for after the response has ended comes back empty, with the status and headers
 * intact. Started through {@link OneContext#call}, the same answer arrives whole.
 */
class OneContextTest {

    static final String ANSWER = "{\"code\":\"unknown-caller\",\"error\":\"the caller is not known\"}";

    final Vertx vertx = Vertx.vertx();

    @AfterEach
    void close() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    RequestOptions start() throws Exception {
        HttpServer server = vertx.createHttpServer()
                .requestHandler(req -> req.response().setStatusCode(401).putHeader("content-type", "application/json").end(ANSWER));
        int port = server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS).actualPort();
        return new RequestOptions().setMethod(HttpMethod.POST).setHost("127.0.0.1").setPort(port).setURI("/in");
    }

    @Test
    void aBodyAskedForOnlyAfterTheResponseEndedIsEmpty() throws Exception {
        RequestOptions options = start();
        HttpClientAgent client = vertx.createHttpClient();
        String got = client.request(options).compose(req -> req.send("<x/>"))
                .compose(res -> res.end().compose(ended -> res.body().map(b -> res.statusCode() + " " + res.getHeader("content-type") + " [" + b + "]")))
                .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertEquals("401 application/json []", got, "the chunk reached the response before its body() and was dropped");
    }

    @Test
    void aCallStartedOnOneContextReadsTheWholeBody() throws Exception {
        RequestOptions options = start();
        HttpClientAgent client = vertx.createHttpClient();
        Context calls = vertx.getOrCreateContext();
        for (int i = 0; i < 50; i++) {
            AtomicReference<Context> wiredOn = new AtomicReference<>();
            String got = OneContext.call(calls, () -> {
                wiredOn.set(Vertx.currentContext());
                return client.request(options).compose(req -> req.send("<x/>")).compose(res -> res.body().map(b -> res.statusCode() + " " + b));
            }).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertSame(calls, wiredOn.get(), "call " + i + " is wired in a task on the given context");
            assertEquals("401 " + ANSWER, got, "call " + i);
        }
    }
}
