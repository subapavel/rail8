package dev.rail8.ingress;

import dev.rail8.api.Inbound;
import dev.rail8.api.Presented;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import dev.rail8.testkit.OneContext;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.http.Cookie;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The head of a request as a mount's handler gets it from the shared port, over HTTP/1.0, HTTP/1.1, HTTP/2 with prior
 * knowledge and HTTP/2 after an upgrade from HTTP/1.1, all cleartext: without the headers that carry a caller's proof and
 * without the platform's cookies, in its head and in its parsed cookies, while what the caller presented is still read inside
 * the handler, and only there.
 */
class SharedHttpPortHeadTest {

    static final Presented.Via LOOPBACK = new Presented.Via("127.0.0.1", true, false, Optional.empty());

    /** How a request reaches the port: the client's options, and the version the port's handler sees. */
    enum Over {
        HTTP_1_0(HttpVersion.HTTP_1_0, false, HttpVersion.HTTP_1_0),
        HTTP_1_1(HttpVersion.HTTP_1_1, false, HttpVersion.HTTP_1_1),
        HTTP_2(HttpVersion.HTTP_2, false, HttpVersion.HTTP_2),
        H2C_UPGRADE(HttpVersion.HTTP_2, true, HttpVersion.HTTP_2);

        final HttpVersion client;
        final boolean upgrade;
        final HttpVersion seen;

        Over(HttpVersion client, boolean upgrade, HttpVersion seen) {
            this.client = client;
            this.upgrade = upgrade;
            this.seen = seen;
        }
    }

    final Vertx vertx = Vertx.vertx();
    final Context calls = vertx.getOrCreateContext();   // every client call is wired in one task on this context, so its body() is set before the response comes
    final FakeTimer timer = new FakeTimer(FakeClock.at(Instant.parse("2026-01-01T00:00:00Z")));
    final SharedHttpPort port = new SharedHttpPort(vertx, timer, "127.0.0.1", 0, Duration.ofSeconds(5));
    final AtomicReference<List<String>> head = new AtomicReference<>();
    final AtomicReference<List<String>> parsed = new AtomicReference<>();
    final AtomicReference<Presented> presented = new AtomicReference<>();
    final AtomicReference<HttpVersion> version = new AtomicReference<>();
    final AtomicReference<HttpServerRequest> handled = new AtomicReference<>();

    @BeforeEach void mount() {
        port.listen(Map.of("http", "/http"), path -> false).await();
        port.mount("http", new Inbound("orders", Optional.empty(), Map.of("address", "/orders"), 1024), req -> {
            List<String> seen = new ArrayList<>();
            req.headers().forEach((name, value) -> seen.add(name.toLowerCase(Locale.ROOT) + ": " + value));
            head.set(seen);
            List<String> cookies = new ArrayList<>(req.cookies().stream().map(c -> c.getName() + "=" + c.getValue()).sorted().toList());
            for (String name : HttpIngress.PLATFORM_COOKIES) {
                Cookie one = req.getCookie(name);
                if (one != null) cookies.add("getCookie " + name);
                if (!req.cookies(name).isEmpty()) cookies.add("cookies " + name);
            }
            parsed.set(cookies);
            presented.set(port.presented(req));
            version.set(req.version());
            handled.set(req);
            req.end().onComplete(ended -> req.response().end("taken"));
        }).await();
    }

    @AfterEach void close() {
        port.close().await();
        vertx.close().await();
    }

    /** The head the handler got for a POST {@code over} with {@code headers}, names and values in turn, a name repeated as given. */
    List<String> send(Over over, String... headers) {
        assertEquals("200 taken", answer(over, headers));
        assertEquals(over.seen, version.get(), "the request went " + over);
        return head.get();
    }

    /** {@code status body} of the answer to a POST {@code over} with a body and {@code headers}, as {@link #send} takes them. */
    String answer(Over over, String... headers) {
        HttpClientAgent client = vertx.createHttpClient(new HttpClientOptions().setProtocolVersion(over.client).setHttp2ClearTextUpgrade(over.upgrade));
        try {
            MultiMap h = MultiMap.caseInsensitiveMultiMap();
            for (int i = 0; i < headers.length; i += 2) h.add(headers[i], headers[i + 1]);
            RequestOptions options = new RequestOptions().setMethod(HttpMethod.POST).setHost("127.0.0.1").setPort(port.port())
                    .setURI("/http/orders").setHeaders(h);
            Future<String> answer = OneContext.call(calls, () -> client.request(options).compose(req -> req.send("body"))
                    .compose(res -> res.body().map(b -> res.statusCode() + " " + b)));
            return answer.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (Exception failed) {
            throw new AssertionError("no answer", failed);
        } finally {
            client.close().await();
        }
    }

    static List<String> cookieLines(List<String> seen) {
        return seen.stream().filter(line -> line.startsWith("cookie:")).toList();
    }

    @ParameterizedTest
    @EnumSource(Over.class)
    void theHandlerGetsNoHeaderThatCarriesACallersProofAndThePresentedIsStillRead(Over over) {
        List<String> seen = send(over, "Authorization", "Bearer tok-1", "X-API-Key", "key-1", "apikey", "key-2", "Rail8-Sender", "erp",
                "Rail8-Proxy-Secret", "s-1", "X-Forwarded-Client-Cert", "cert-1", "Proxy-Authorization", "Basic cHJveHk6cHc=", "x-order", "42");
        for (String line : seen) {
            String name = line.substring(0, line.indexOf(':'));
            assertFalse(HttpIngress.PROOF_HEADERS.contains(name), "the handler got " + line + ": " + seen);
        }
        assertTrue(seen.contains("x-order: 42"), "other headers pass: " + seen);
        assertEquals(new Presented.Bearer("tok-1", new Presented.Via("127.0.0.1", true, false, Optional.of("erp"))), presented.get(),
                "what the caller presented, and its sender choice, are read before the head loses them");
    }

    @ParameterizedTest
    @EnumSource(Over.class)
    void repeatedProofHeadersAreAllRemovedAndPresentNoCredential(Over over) {
        List<String> seen = send(over, "Authorization", "Bearer tok-1", "authorization", "Bearer tok-2", "X-API-Key", "key-1", "x-api-key", "key-2");
        for (String line : seen) {
            assertFalse(HttpIngress.PROOF_HEADERS.contains(line.substring(0, line.indexOf(':'))), "the handler got " + line + ": " + seen);
        }
        assertEquals(new Presented.Basic("", "", LOOPBACK), presented.get(), "two copies of Authorization present a credential none matches");
        send(over, "X-API-Key", "key-1", "x-api-key", "key-2");
        assertEquals(new Presented.ApiKey("", LOOPBACK), presented.get(), "two copies of X-API-Key present a key none matches");
    }

    @ParameterizedTest
    @EnumSource(Over.class)
    void aRequestIsABrowsersWhenAnyCopyOfABrowserHeaderSaysSo(Over over) {
        send(over, "Sec-Fetch-Site", "none", "sec-fetch-site", "cross-site");
        assertTrue(presented.get().via().browser(), "a later copy other than none: " + presented.get());
        send(over, "Sec-Fetch-Site", "none", "Sec-Fetch-Site", "none");
        assertFalse(presented.get().via().browser(), "every copy none: " + presented.get());
        send(over, "Referer", "https://a.example/", "referer", "https://b.example/");
        assertTrue(presented.get().via().browser(), "a repeated Referer: " + presented.get());
    }

    @ParameterizedTest
    @EnumSource(Over.class)
    void aRequestWithMoreThanOneRail8SenderIsRefusedByThePortBeforeAnyMountSeesIt(Over over) {
        head.set(null);
        assertEquals("400 {\"code\":\"sender-needed\",\"error\":\"the request must name one sending system\"}",
                answer(over, "Authorization", "Bearer tok-1", "Rail8-Sender", "erp", "rail8-sender", "crm"));
        assertNull(head.get(), "no mount saw the request");
        assertEquals(0, port.taken("/http/orders"), "nor took it");
        send(over, "Authorization", "Bearer tok-1", "Rail8-Sender", "erp");
        assertEquals(Optional.of("erp"), presented.get().via().senderChoice(), "witness: one copy is the choice");
    }

    @ParameterizedTest
    @EnumSource(Over.class)
    void anApiKeyIsStillPresentedOnceItsHeaderIsGone(Over over) {
        send(over, "x-api-key", "key-1");
        assertEquals(new Presented.ApiKey("key-1", LOOPBACK), presented.get());
    }

    @ParameterizedTest
    @EnumSource(Over.class)
    void thePlatformsCookiesAreCutAndOtherCookiesPass(Over over) {
        List<String> seen = send(over, "cookie", "rail8-session=s; theme=dark; __Host-rail8-device=d; lang=cs");
        assertEquals(List.of("cookie: theme=dark; lang=cs"), cookieLines(seen), "the head: " + seen);
        assertEquals(List.of("lang=cs", "theme=dark"), parsed.get(), "the parsed cookies");
        seen = send(over, "cookie", "rail8-session=s; __Host-rail8-session=t");
        assertTrue(cookieLines(seen).isEmpty(), "a cookie left with none is removed: " + seen);
        assertEquals(List.of(), parsed.get(), "the parsed cookies");
        seen = send(over, "cookie", "theme=dark;lang=cs");
        assertEquals(List.of("cookie: theme=dark;lang=cs"), cookieLines(seen), "one cookie field with none of them is left as written: " + seen);
    }

    @ParameterizedTest
    @EnumSource(Over.class)
    void repeatedCookieFieldsAreJoinedIntoOneAndCutAcrossAll(Over over) {
        List<String> seen = send(over, "cookie", "theme=dark", "cookie", "rail8-session=s; lang=cs", "cookie", "rail8-device=d");
        assertEquals(List.of("cookie: theme=dark; lang=cs"), cookieLines(seen), "the head: " + seen);
        assertTrue(parsed.get().stream().noneMatch(c -> c.startsWith("rail8-") || c.contains(" ")), "the parsed cookies: " + parsed.get());
        seen = send(over, "cookie", "theme=dark", "cookie", "lang=cs");
        assertEquals(List.of("cookie: theme=dark; lang=cs"), cookieLines(seen), "fields with none of them are joined too: " + seen);
    }

    @ParameterizedTest
    @EnumSource(Over.class)
    void aRequestWithoutProofPresentsNothing(Over over) {
        send(over, "x-order", "42");
        assertEquals(new Presented.Nothing(LOOPBACK), presented.get());
    }

    @Test
    void aCallAfterTheHandlerReturnedPresentsNothing() {
        send(Over.HTTP_1_1, "Authorization", "Bearer tok-1", "Rail8-Sender", "erp");
        assertEquals(new Presented.Bearer("tok-1", new Presented.Via("127.0.0.1", true, false, Optional.of("erp"))), presented.get());
        assertEquals(new Presented.Nothing(LOOPBACK), port.presented(handled.get()), "the port keeps what was presented only while the handler runs");
    }

    @Test
    void aCallAfterAHandlerThatThrewPresentsNothing() throws Exception {
        AtomicReference<HttpServerRequest> thrown = new AtomicReference<>();
        port.mount("http", new Inbound("throws", Optional.empty(), Map.of("address", "/throws"), 1024), req -> {
            thrown.set(req);
            throw new IllegalStateException("the handler failed");
        }).await();
        HttpClientAgent client = vertx.createHttpClient();
        try {
            Future<Integer> answer = OneContext.call(calls, () -> client.request(new RequestOptions().setMethod(HttpMethod.POST).setHost("127.0.0.1").setPort(port.port())
                    .setURI("/http/throws").setHeaders(MultiMap.caseInsensitiveMultiMap().add("authorization", "Bearer tok-1")))
                    .compose(req -> req.send("body")).compose(res -> res.body().map(b -> res.statusCode())));
            assertEquals(500, answer.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS));
            assertEquals(new Presented.Nothing(LOOPBACK), port.presented(thrown.get()), "nothing is kept once a handler threw");
        } finally {
            client.close().await();
        }
    }

    @Test
    void aRequestOfADrainingMountPresentsNothingOutsideItsHandlerWhileAReplacementServesItsPath() throws Exception {
        CompletableFuture<HttpServerRequest> held = new CompletableFuture<>();
        HttpIngress.Mount draining = port.mount("http", new Inbound("slow", Optional.empty(), Map.of("address", "/slow"), 1024), held::complete).await();
        HttpClientAgent client = vertx.createHttpClient();
        try {
            Future<Integer> first = OneContext.call(calls, () -> client.request(new RequestOptions().setMethod(HttpMethod.POST).setHost("127.0.0.1").setPort(port.port())
                    .setURI("/http/slow").setHeaders(MultiMap.caseInsensitiveMultiMap().add("authorization", "Bearer tok-old")))
                    .compose(req -> req.send("body")).compose(res -> res.body().map(b -> res.statusCode())));
            HttpServerRequest old = held.get(10, TimeUnit.SECONDS);
            Future<Void> closed = draining.close();
            assertFalse(closed.isComplete(), "the mount drains its open request");

            AtomicReference<Presented> inside = new AtomicReference<>();
            AtomicReference<Presented> oldInside = new AtomicReference<>();
            port.mount("http", new Inbound("fresh", Optional.empty(), Map.of("address", "/slow"), 1024), req -> {
                inside.set(port.presented(req));
                oldInside.set(port.presented(old));
                req.response().end("fresh");
            }).await();
            Future<Integer> second = OneContext.call(calls, () -> client.request(new RequestOptions().setMethod(HttpMethod.POST).setHost("127.0.0.1").setPort(port.port())
                    .setURI("/http/slow").setHeaders(MultiMap.caseInsensitiveMultiMap().add("authorization", "Bearer tok-new")))
                    .compose(req -> req.send("body")).compose(res -> res.body().map(b -> res.statusCode())));
            assertEquals(200, second.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS));

            assertEquals(new Presented.Bearer("tok-new", LOOPBACK), inside.get(), "the replacement's handler reads its own request's");
            assertEquals(new Presented.Nothing(LOOPBACK), oldInside.get(), "the draining request presents nothing outside its handler");
            assertEquals(new Presented.Nothing(LOOPBACK), port.presented(old));
            assertNull(old.getHeader("authorization"), "its head holds no proof");

            old.response().end("late");
            assertEquals(200, first.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS));
        } finally {
            client.close().await();
        }
    }
}
