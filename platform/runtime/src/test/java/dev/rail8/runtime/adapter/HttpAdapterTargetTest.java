package dev.rail8.runtime.adapter;

import dev.rail8.api.Call;
import dev.rail8.api.Connection;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Inbound;
import dev.rail8.api.Outbound;
import dev.rail8.api.Producer;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.components.http.HttpAdapter;
import dev.rail8.ingress.SharedHttpPort;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The http adapter as the node runs it: served on the node's port under {@code /http}, and the target of each send, the
 * partner its sends are limited by, read from its connection's {@code url} as {@code scheme://host:port}. Also urls that
 * {@link URI} cannot read but the http client sends to.
 */
class HttpAdapterTargetTest {

    final FakeRuntime rt = FakeRuntime.create();
    final Vertx vertx = Vertx.vertx();
    final AdapterComponent http = AdapterComponent.begun(new HttpAdapter(), new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE));

    @AfterEach
    void close() {
        vertx.close().await();
    }

    static Outbound out(String key, String url) {
        return new Outbound(Optional.of(new Connection(key, Map.of("url", url), Map.of())));
    }

    Optional<String> target(String url) {
        return http.target(out("partner", url));
    }

    /** Its inputs are served on the node's port under {@code /http}, as the node takes the prefix; it listens on no port of its own. */
    @Test
    void itsInputsAreServedOnTheNodesPortUnderHttp() {
        assertEquals(Optional.of("/http"), http.httpPrefix());
        assertEquals(Optional.empty(), http.listensOn(new Inbound("invoice-sync", Optional.empty(), Map.of("address", "/in"), 1)));
        assertEquals(Map.of("http", "/http"), SharedHttpPort.prefixes(List.of(http)), "the node takes its prefix as it is");
    }

    /**
     * The target is {@code scheme://host:port} of the connection's {@code url}: lower-cased, the scheme's default port filled
     * in, never userinfo, path, query or fragment, so two connections on one partner's paths name one target. Answered from
     * the connection alone: a host nobody resolves is answered as written.
     */
    @Test
    void targetIsSchemeHostPortFromUrlWithoutUserinfoPathQuery() {
        assertEquals(Optional.of("https://partner.example.com:443"), target("https://User:Secret@Partner.Example.COM/orders/v1?draft=true#top"),
                "userinfo, path, query and fragment dropped, lower-cased, https default port");
        assertEquals(Optional.of("http://partner.example:80"), target("http://partner.example/in"), "http default port");
        assertEquals(Optional.of("http://partner.example:8080"), target("http://partner.example:8080/in"), "an explicit port");
        assertEquals(Optional.of("https://partner.example:8443"), target("HTTPS://PARTNER.example:8443"), "an upper-case scheme, no path");
        assertEquals(Optional.of("http://[::1]:9000"), target("http://[::1]:9000/x"), "an IPv6 literal keeps its brackets");
        assertEquals(target("http://partner.example:8080/a"), target("http://partner.example:8080/b/c?d=e"), "two paths of one partner: one target");
        assertEquals(Optional.of("https://partner.invalid:443"), target("https://partner.invalid/never"), "a host that never resolves is answered as configured: no DNS");
    }

    /**
     * A host {@link URI} cannot read as a server name (an underscore) still gets a target shared by every connection to that
     * partner: userinfo skipped, lower-cased, the scheme's default port filled in.
     */
    @Test
    void aHostWithAnUnderscoreStillGetsASharedTarget() {
        assertEquals(Optional.of("https://my_host.example:443"), target("https://User@My_Host.example:443/x"), "userinfo stripped, lower-cased, the port as written");
        assertEquals(Optional.of("https://my_host.example:443"), target("https://u:pw@MY_HOST.example/y?q=1"), "the https default port filled in, path and query dropped");
        assertEquals(Optional.of("http://my_host.example:80"), target("HTTP://My_Host.example/z"), "the http default port, the scheme lower-cased");
        assertEquals(target("https://my_host.example/a"), target("https://My_Host.example:443/b#c"), "two paths of one partner: one target");
    }

    /** An IPv6 literal without a port: the colons inside its brackets are not a port; the scheme's default port is filled in. */
    @Test
    void anIpv6LiteralWithoutAPortGetsTheDefaultPort() {
        assertEquals(Optional.of("http://[::1]:80"), target("http://[::1]/x"), "http, no port");
        assertEquals(Optional.of("https://[::1]:443"), target("https://[::1]"), "https, no port, no path");
        assertEquals(Optional.of("http://[fe80::1]:80"), target("http://[FE80::1]/in"), "lower-cased");
    }

    /** A url with an empty host names no target: its sends get a limit of their own, never a key {@code http://:80}. */
    @Test
    void aUrlWithNoHostHasNoTarget() {
        assertEquals(Optional.empty(), target("http:///x"), "http:///x has no host");
    }

    /**
     * The http client takes a query character {@link URI} refuses (an unencoded {@code |}) and a space: a connection sends to
     * such a url as it is, and its target is still {@code scheme://host:port}.
     */
    @Test
    void aUrlTheConnectionAcceptsButURIRejectsStillSends() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> URI.create("http://127.0.0.1:1/in?x=a|b"), "fixture: java.net.URI refuses the url");
        assertEquals(Optional.of("http://partner.example:8080"), target("http://User@Partner.Example:8080/a b?q=1 2|3"),
                "a space and a | in path and query: userinfo stripped, lower-cased, the port as written");
        assertEquals(Optional.of("https://partner.example:443"), target("https://partner.example/in?x=a|b"), "the https default port");

        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer partner = vertx.createHttpServer().requestHandler(req -> {
            seen.add(req.uri());
            req.response().end("ok");
        }).listen(0, "127.0.0.1").await();
        Outbound out = out("partner", "http://127.0.0.1:" + partner.actualPort() + "/in?x=a|b");
        assertEquals(Optional.of("http://127.0.0.1:" + partner.actualPort()), http.target(out), "the target of the url the connection sends to");
        Producer p = http.producer(out);
        try {
            Future<Envelope> f = onAVirtualThread(() -> p.send(rt.ingress("f", Headers.empty(), Buffer.buffer("x")), new Call("shop/orders", "send", Map.of(), 4096, Optional.empty())));
            assertTrue(f.succeeded(), "the connection sends to the url java.net.URI refuses: " + f.cause());
            assertEquals(List.of("/in?x=a|b"), seen, "the partner saw the request as the url names it");
        } finally {
            p.close().await(10, TimeUnit.SECONDS);
        }
    }

    /**
     * A url the http client cannot send to (a scheme other than http/https, no scheme, a port that is no number) refuses the
     * build of the send part: an IllegalArgumentException naming the connection and its setting {@code url}, never the url
     * itself, which may carry a password, neither in its message nor anywhere down its cause chain. Its target, where it
     * cannot be read, refuses without the url too.
     */
    @Test
    void aUrlTheConnectionCannotSendToRefusesTheBuildNamingTheConnectionNotTheUrl() {
        for (String url : List.of("foo://x", "x:abc", "ftp://h/x", "https://u:Secret@h:abc/x")) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> http.producer(out("partner-orders", url)), url + ": refused");
            assertEquals("connection 'partner-orders': the setting 'url' is no http(s) URL the producer can send to", refused.getMessage(), url);
            assertNoSecret(url, refused);
        }
        for (String url : List.of("x:abc", "https://u:Secret@h:abc/x", "https://u:Secret@my_host:70000/x")) {
            assertNoSecret(url, assertThrows(IllegalArgumentException.class, () -> target(url), url + ": no target can be read"));
        }
    }

    /** A target read from its authority whose port is no number from 0 to 65535 is refused for its port, never quoting it. */
    @Test
    void aTargetPortThatIsNoNumberIsRefusedForItsPort() {
        for (String url : List.of("http://my_host:80x/", "http://my_host:-5/", "https://u:Secret@my_host:70000/x", "http://my_host:+80/")) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> target(url), url);
            assertEquals("adapter 'http': the target URL's port is no number from 0 to 65535", refused.getMessage(), url);
        }
    }

    private static void assertNoSecret(String url, Throwable refused) {
        for (Throwable c = refused; c != null; c = c.getCause()) {
            assertFalse(String.valueOf(c.getMessage()).contains("Secret"), url + ": no password down the cause chain: " + c);
            assertFalse(String.valueOf(c.getMessage()).contains(url), url + ": the url is never quoted: " + c);
        }
    }

    /** Runs {@code send} on a virtual thread, as a flow does, and gives the send once it settled. */
    static Future<Envelope> onAVirtualThread(Supplier<Future<Envelope>> send) throws Exception {
        CompletableFuture<Future<Envelope>> sent = new CompletableFuture<>();
        Thread.ofVirtual().name("message").start(() -> {
            Future<Envelope> f = send.get();
            try {
                f.otherwiseEmpty().await(10, TimeUnit.SECONDS);
                sent.complete(f);
            } catch (Exception stuck) {
                sent.completeExceptionally(stuck);
            }
        });
        return sent.get(15, TimeUnit.SECONDS);
    }
}
