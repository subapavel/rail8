package dev.rail8.ingress;

import dev.rail8.api.Inbound;
import dev.rail8.api.Presented;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The head of a request as a mount's handler gets it from the shared port, over HTTP/1.1 and over HTTP/2 (cleartext, with
 * prior knowledge): without the headers that carry a caller's proof and without the platform's cookies, while what the
 * caller presented is still read.
 */
class SharedHttpPortHeadTest {

    static final Presented.Via LOOPBACK = new Presented.Via("127.0.0.1", true, false, Optional.empty());

    final Vertx vertx = Vertx.vertx();
    final FakeTimer timer = new FakeTimer(FakeClock.at(Instant.parse("2026-01-01T00:00:00Z")));
    final SharedHttpPort port = new SharedHttpPort(vertx, timer, "127.0.0.1", 0, Duration.ofSeconds(5));
    final AtomicReference<List<String>> head = new AtomicReference<>();
    final AtomicReference<Presented> presented = new AtomicReference<>();
    final AtomicReference<HttpVersion> version = new AtomicReference<>();

    @BeforeEach void mount() {
        port.listen(Map.of("http", "/http"), path -> false).await();
        port.mount("http", new Inbound("orders", Optional.empty(), Map.of("address", "/orders"), 1024), req -> {
            List<String> seen = new ArrayList<>();
            req.headers().forEach((name, value) -> seen.add(name.toLowerCase(Locale.ROOT) + ": " + value));
            head.set(seen);
            presented.set(port.presented(req));
            version.set(req.version());
            req.end().onComplete(ended -> req.response().end("taken"));
        }).await();
    }

    @AfterEach void close() {
        port.close().await();
        vertx.close().await();
    }

    /** The head the handler got for a POST over {@code over} with {@code headers}. */
    List<String> send(HttpVersion over, String... headers) {
        HttpClientAgent client = vertx.createHttpClient(new HttpClientOptions().setProtocolVersion(over).setHttp2ClearTextUpgrade(false));
        try {
            MultiMap h = MultiMap.caseInsensitiveMultiMap();
            for (int i = 0; i < headers.length; i += 2) h.add(headers[i], headers[i + 1]);
            RequestOptions options = new RequestOptions().setMethod(HttpMethod.POST).setHost("127.0.0.1").setPort(port.port())
                    .setURI("/http/orders").setHeaders(h);
            Future<Integer> answer = client.request(options).compose(req -> req.send("body")).compose(res -> res.body().map(b -> res.statusCode()));
            assertEquals(200, answer.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS));
            assertEquals(over, version.get(), "the request went over " + over);
            return head.get();
        } catch (Exception failed) {
            throw new AssertionError("no answer", failed);
        } finally {
            client.close().await();
        }
    }

    @ParameterizedTest
    @EnumSource(value = HttpVersion.class, names = {"HTTP_1_1", "HTTP_2"})
    void theHandlerGetsNoHeaderThatCarriesACallersProofAndThePresentedIsStillRead(HttpVersion over) {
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
    @EnumSource(value = HttpVersion.class, names = {"HTTP_1_1", "HTTP_2"})
    void anApiKeyIsStillPresentedOnceItsHeaderIsGone(HttpVersion over) {
        send(over, "x-api-key", "key-1");
        assertEquals(new Presented.ApiKey("key-1", LOOPBACK), presented.get());
    }

    @ParameterizedTest
    @EnumSource(value = HttpVersion.class, names = {"HTTP_1_1", "HTTP_2"})
    void thePlatformsCookiesAreCutAndOtherCookiesPass(HttpVersion over) {
        List<String> seen = send(over, "cookie", "rail8-session=s; theme=dark; __Host-rail8-device=d; lang=cs");
        assertEquals(List.of("cookie: theme=dark; lang=cs"), seen.stream().filter(line -> line.startsWith("cookie:")).toList(), "the head: " + seen);
        seen = send(over, "cookie", "rail8-session=s; __Host-rail8-session=t");
        assertTrue(seen.stream().noneMatch(line -> line.startsWith("cookie:")), "a cookie left with none is removed: " + seen);
        seen = send(over, "cookie", "theme=dark;lang=cs");
        assertEquals(List.of("cookie: theme=dark;lang=cs"), seen.stream().filter(line -> line.startsWith("cookie:")).toList(),
                "a cookie with none of them is left as written: " + seen);
    }

    @ParameterizedTest
    @EnumSource(value = HttpVersion.class, names = {"HTTP_1_1", "HTTP_2"})
    void aRequestWithoutProofPresentsNothing(HttpVersion over) {
        send(over, "x-order", "42");
        assertEquals(new Presented.Nothing(LOOPBACK), presented.get());
    }
}
