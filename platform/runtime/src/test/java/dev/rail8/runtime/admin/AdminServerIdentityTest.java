package dev.rail8.runtime.admin;

import dev.rail8.api.BlobKey;
import dev.rail8.api.Body;
import dev.rail8.api.Headers;
import dev.rail8.api.Keys;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.core.record.Snapshot;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The node says who it is: every answer of the admin port, refusals and {@code /live} among them, carries
 * {@code Rail8-Installation}, {@code Rail8-Node} and {@code Rail8-Admin-Contract}. A request that names another installation in
 * {@code Rail8-Installation} is 421 {@code other-installation} before its credential or its body is read, the login included;
 * a request that names none, or this one, is served as before.
 */
class AdminServerIdentityTest {

    static final String TOKEN = "s3cret-token";
    static final AdminServer.Identity ACME = new AdminServer.Identity("acme", "node-1");

    static Vertx vertx;
    static HttpClientAgent client;

    final FakeRuntime rt = FakeRuntime.create();
    final InMemoryMessageStore messages = new InMemoryMessageStore();
    AdminServer server;
    int port;

    @BeforeAll
    static void up() {
        vertx = Vertx.vertx();
        client = vertx.createHttpClient();
    }

    @AfterAll
    static void down() {
        client.close().await();
        vertx.close().await();
    }

    @BeforeEach
    void serve() throws Exception {
        server = new AdminServer(new AdminServer.Config("127.0.0.1", 0, Optional.of(TOKEN), ACME), messages, new InMemoryDlq(), rt.blobs(),
                new AdminServer.HealthProbe(Map.of(), () -> 0L));
        port = server.start(vertx).await(10, TimeUnit.SECONDS);
    }

    @AfterEach
    void stop() throws Exception {
        server.stop().await(10, TimeUnit.SECONDS);
    }

    record Answer(int status, MultiMap headers, Buffer body) {
        JsonObject json() { return new JsonObject(body); }
    }

    /** {@code method path} with {@code headers} (name, value, name, value ...; a name may repeat) and {@code body}, or none when null. */
    Answer send(HttpMethod method, String path, Buffer body, String... headers) throws Exception {
        return client.request(new RequestOptions().setMethod(method).setAbsoluteURI("http://127.0.0.1:" + port + path))
                .compose(req -> {
                    for (int i = 0; i < headers.length; i += 2) req.headers().add(headers[i], headers[i + 1]);
                    req.response().onSuccess(HttpClientResponse::pause);   // the body may arrive before the compose below attaches to it
                    return body == null ? req.send() : req.send(body);
                })
                .compose(res -> {
                    var all = res.body();
                    res.resume();
                    return all.map(b -> new Answer(res.statusCode(), res.headers(), b));
                }).await(10, TimeUnit.SECONDS);
    }

    /**
     * {@code request} written as it is on a socket of its own, and the status line and the headers of the answer the server writes
     * before it closes the socket. The client of the other cases refuses to send a request the server's parser refuses.
     */
    Answer raw(String request) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            String[] lines = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII).split("\r\n\r\n", 2)[0].split("\r\n");
            MultiMap headers = MultiMap.caseInsensitiveMultiMap();
            for (int i = 1; i < lines.length; i++) {
                String[] field = lines[i].split(":", 2);
                headers.add(field[0].strip(), field[1].strip());
            }
            return new Answer(Integer.parseInt(lines[0].split(" ")[1]), headers, Buffer.buffer());
        }
    }

    static void saysWho(Answer a, String what) {
        assertEquals(List.of("acme"), a.headers().getAll("Rail8-Installation"), what + ": the installation, once");
        assertEquals(List.of("node-1"), a.headers().getAll("Rail8-Node"), what + ": the node, once");
        assertEquals(List.of(String.valueOf(AdminServer.ADMIN_CONTRACT)), a.headers().getAll("Rail8-Admin-Contract"), what + ": the contract, once");
    }

    static Buffer tooLarge() {
        return Buffer.buffer(new byte[AdminServer.LOGIN_BODY_MAX + 1]);
    }

    @Test
    void theContractIsAPositiveInteger() {
        assertFalse(AdminServer.ADMIN_CONTRACT < 1, "the admin contract's number: " + AdminServer.ADMIN_CONTRACT);
    }

    @Test
    void everyAnswerSaysWhoAnswers() throws Exception {
        Body stored = rt.blobs().write(BlobKey.body("m-1", 0), Buffer.buffer("<a/>"), 1024).await();
        messages.record(AdminServerTest.snapshot("m-1", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), 1L, 1L,
                Headers.empty().with("content-type", "application/xml"), Keys.empty(), stored, true)).await();
        String auth = "Bearer " + TOKEN;
        Answer live = send(HttpMethod.GET, "/live", null);
        assertEquals(200, live.status());
        saysWho(live, "/live");
        saysWho(send(HttpMethod.GET, "/health", null), "/health");
        saysWho(send(HttpMethod.GET, "/ready", null), "/ready");
        Answer me = send(HttpMethod.GET, "/admin/me", null, "Authorization", auth);
        assertEquals(200, me.status());
        saysWho(me, "a route's answer");
        Answer unauthenticated = send(HttpMethod.GET, "/admin/me", null);
        assertEquals(401, unauthenticated.status());
        saysWho(unauthenticated, "the refusal of a credential");
        Answer browser = send(HttpMethod.GET, "/admin/me", null, "Origin", "https://ui.example");
        assertEquals(403, browser.status());
        saysWho(browser, "the browser guard's refusal");
        Answer unrouted = send(HttpMethod.GET, "/admin/nothing-here", null, "Authorization", auth);
        assertEquals(404, unrouted.status());
        saysWho(unrouted, "the router's 404");
        Answer large = send(HttpMethod.POST, "/admin/sessions", tooLarge());
        assertEquals(413, large.status());
        saysWho(large, "a body above the login's limit");
        Answer body = send(HttpMethod.GET, "/admin/messages/m-1/steps/0/body", null, "Authorization", auth);
        assertEquals(200, body.status());
        assertEquals("<a/>", body.body().toString());
        saysWho(body, "a stored body's bytes");
        Answer unparsed = raw("GET /live HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Large: " + "x".repeat(new HttpServerOptions().getMaxHeaderSize() + 1)
                + "\r\n\r\n");
        assertEquals(431, unparsed.status());
        saysWho(unparsed, "the parser's refusal of headers above their limit");
        Answer other = send(HttpMethod.GET, "/live", null, "Rail8-Installation", "elsewhere");
        assertEquals(421, other.status());
        saysWho(other, "the refusal of another installation");
    }

    @Test
    void aRequestForAnotherInstallationIsRefusedBeforeItsCredential() throws Exception {
        assertEquals(401, send(HttpMethod.GET, "/admin/me", null, "Authorization", "Bearer wrong").status(), "witness: the credential is refused");
        Answer refused = send(HttpMethod.GET, "/admin/me", null, "Authorization", "Bearer wrong", "Rail8-Installation", "elsewhere");
        assertEquals(421, refused.status(), "another installation is refused before the credential is read");
        assertEquals("other-installation", refused.json().getString("code"));
        assertEquals(new JsonObject(), refused.json().getJsonObject("values"));
        assertFalse(refused.json().getString("error").contains("elsewhere"), "the text never repeats the name the request carried: " + refused.json());
        assertEquals(List.of("application/json"), refused.headers().getAll("content-type"));
    }

    @Test
    void aLoginForAnotherInstallationIsRefusedBeforeItsBody() throws Exception {
        assertEquals(413, send(HttpMethod.POST, "/admin/sessions", tooLarge()).status(), "witness: the body is read and refused");
        Answer refused = send(HttpMethod.POST, "/admin/sessions", tooLarge(), "Rail8-Installation", "elsewhere");
        assertEquals(421, refused.status(), "another installation is refused before the body is read");
        assertEquals("other-installation", refused.json().getString("code"));
    }

    @Test
    void everyPathRefusesAnotherInstallation() throws Exception {
        for (String path : List.of("/live", "/health", "/ready", "/admin/me", "/nothing-here")) {
            assertEquals(421, send(HttpMethod.GET, path, null, "Authorization", "Bearer " + TOKEN, "Rail8-Installation", "elsewhere").status(), path);
        }
    }

    @Test
    void anyCopyOfAnotherNameRefusesTheRequest() throws Exception {
        assertEquals(421, send(HttpMethod.GET, "/live", null, "Rail8-Installation", "acme", "Rail8-Installation", "elsewhere").status(), "two copies, one of them another");
        assertEquals(421, send(HttpMethod.GET, "/live", null, "Rail8-Installation", "").status(), "an empty name is another");
        assertEquals(421, send(HttpMethod.GET, "/live", null, "Rail8-Installation", "ACME").status(), "the name is compared as it is");
    }

    @Test
    void aRequestThatNamesThisInstallationOrNoneIsServedAsBefore() throws Exception {
        String auth = "Bearer " + TOKEN;
        assertEquals(200, send(HttpMethod.GET, "/live", null, "Rail8-Installation", "acme").status());
        assertEquals(200, send(HttpMethod.GET, "/admin/me", null, "Authorization", auth, "Rail8-Installation", "acme").status());
        assertEquals(401, send(HttpMethod.GET, "/admin/me", null, "Authorization", "Bearer wrong", "Rail8-Installation", "acme").status());
        assertEquals(200, send(HttpMethod.GET, "/admin/me", null, "Authorization", auth).status());
        assertEquals(413, send(HttpMethod.POST, "/admin/sessions", tooLarge(), "Rail8-Installation", "acme").status());
    }
}
