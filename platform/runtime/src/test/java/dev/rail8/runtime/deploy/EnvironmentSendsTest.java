package dev.rail8.runtime.deploy;

import dev.rail8.api.Ack;
import dev.rail8.api.Call;
import dev.rail8.api.Component;
import dev.rail8.api.Consumer;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.Envelope;
import dev.rail8.api.Health;
import dev.rail8.api.Headers;
import dev.rail8.api.adapter.ConnectionScope;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Dispatch;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Send;
import dev.rail8.api.adapter.SendSide;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.adapter.Use;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.core.flow.StepUse;
import dev.rail8.core.flow.UseProducer;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import java.util.concurrent.CopyOnWriteArrayList;
import dev.rail8.api.Inbound;
import dev.rail8.api.NackException;
import dev.rail8.api.Outbound;
import dev.rail8.api.Producer;
import dev.rail8.api.Secret;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Ref;
import dev.rail8.core.flow.ConnectionSends;
import dev.rail8.runtime.adapter.SendGeneration;
import dev.rail8.runtime.config.ConnectionState;
import dev.rail8.runtime.config.InMemoryEnvironment;
import dev.rail8.runtime.config.StoredEnvironment;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The producers of the connections over an environment: one per version, the swap, the limit of those closing, the refusals. */
class EnvironmentSendsTest {

    static final String KEY = "acme/erp/rest";
    static final Duration WITHIN = Duration.ofSeconds(30);

    final FakeClock clock = FakeClock.at(Instant.parse("2026-11-26T10:00:00Z"));
    final FakeTimer timer = new FakeTimer(clock);
    final InMemoryEnvironment environment = new InMemoryEnvironment("dev");
    final Web web = new Web();
    final EnvironmentSends sends = new EnvironmentSends(environment, Map.of("web", web), Secrets.placeholder(), timer);

    static ConnectionState.Values values(long version, String url) {
        return new ConnectionState.Values("web", version, Map.of("url", url), Optional.empty());
    }

    @Test
    void anAttemptTakesTheProducerOfTheConnectionsVersionBuiltOnceFromItsValues() {
        environment.connection(KEY, values(1, "https://erp.example"));
        ConnectionSends.Attempt first = sends.attempt(KEY, "web", WITHIN);
        ConnectionSends.Attempt second = sends.attempt(KEY, "web", WITHIN);
        assertSame(first.producer(), second.producer(), "one producer per connection and version");
        assertEquals(1, web.built.size());
        assertEquals(KEY, web.built.getFirst().out.connection().orElseThrow().key());
        assertEquals("https://erp.example", web.built.getFirst().out.connection().orElseThrow().values().get("url"));
        assertEquals(Optional.of("erp.example"), first.target(), "the target the adapter names for the connection");
    }

    @Test
    void aNewVersionBuildsANewProducerAndTheOldOneClosesOnceItsAttemptsSettled() {
        environment.connection(KEY, values(1, "https://one.example"));
        ConnectionSends.Attempt old = sends.attempt(KEY, "web", WITHIN);
        environment.connection(KEY, values(2, "https://two.example"));
        ConnectionSends.Attempt fresh = sends.attempt(KEY, "web", WITHIN);
        assertEquals(2, web.built.size());
        assertEquals("https://two.example", web.built.get(1).out.connection().orElseThrow().values().get("url"));
        assertFalse(web.built.getFirst().closeCalled, "the old producer serves its attempt until it settled");
        old.settled();
        assertTrue(web.built.getFirst().closeCalled, "settled by all, the old one closes");
        assertFalse(web.built.get(1).closeCalled);
        fresh.settled();
        assertFalse(web.built.get(1).closeCalled, "the producer in force stays");
    }

    @Test
    void aProducerThatReportedItsConnectionBrokenIsReplacedRetiredAndClosesOnceItsAttemptsSettled() {
        environment.connection(KEY, values(1, "https://erp.example"));
        ConnectionSends.Attempt old = sends.attempt(KEY, "web", WITHIN);
        web.built.getFirst().broken = true;
        ConnectionSends.Attempt fresh = sends.attempt(KEY, "web", WITHIN);
        assertEquals(2, web.built.size(), "the same version, built again");
        assertTrue(web.built.getFirst().retired, "from now on a break of the old part changes nothing");
        assertFalse(web.built.getFirst().closeCalled, "the old part serves its attempt until it settled");
        old.settled();
        assertTrue(web.built.getFirst().closeCalled);
        assertSame(fresh.producer(), sends.attempt(KEY, "web", WITHIN).producer(), "the fresh part, unbroken, stays");
        assertFalse(web.built.get(1).retired);
    }

    @Test
    void aConnectionWhoseTargetCannotBeReadFailsRetryablyAndBuildsNoProducer() {
        environment.connection(KEY, values(1, "http://bad host/"));
        NackException refused = assertThrows(NackException.class, () -> sends.attempt(KEY, "web", WITHIN));
        assertTrue(refused.retryable());
        assertEquals("connection 'acme/erp/rest' cannot serve the send: left out by this node: its producer could not be built (IllegalArgumentException)",
                refused.reason());
        assertPhrase(refused, "unbuilt", Map.of("connection", Ref.connection(KEY)));
        assertEquals(List.of(), web.built, "no part is built that the refusal would leave open");
    }

    @Test
    void aVersionSetBackIsAChangeToo() {
        environment.connection(KEY, values(5, "https://five.example"));
        sends.attempt(KEY, "web", WITHIN).settled();
        environment.connection(KEY, values(3, "https://three.example"));
        sends.attempt(KEY, "web", WITHIN).settled();
        assertEquals(2, web.built.size());
        assertTrue(web.built.getFirst().closeCalled);
    }

    @Test
    void onlyTheChangedConnectionsProducerIsBuiltAgain() {
        environment.connection(KEY, values(1, "https://erp.example"));
        environment.connection("globex/erp/rest", values(2, "https://globex.example"));
        sends.attempt(KEY, "web", WITHIN).settled();
        sends.attempt("globex/erp/rest", "web", WITHIN).settled();
        environment.connection("globex/erp/rest", values(3, "https://globex-2.example"));
        sends.attempt(KEY, "web", WITHIN).settled();
        sends.attempt("globex/erp/rest", "web", WITHIN).settled();
        assertEquals(3, web.built.size());
        assertFalse(web.built.getFirst().closeCalled, "the unchanged connection keeps its producer");
        assertTrue(web.built.get(1).closeCalled);
    }

    @Test
    void anActivationThatRemovesTheConnectionClosesItsIdleProducer() {
        environment.connection(KEY, values(1, "https://erp.example"));
        sends.attempt(KEY, "web", WITHIN).settled();
        environment.remove(KEY);
        assertTrue(web.built.getFirst().closeCalled);
    }

    @Test
    void anAttemptThatWouldNeedAFifthClosingProducerWaitsForOneToClose() throws Exception {
        List<ConnectionSends.Attempt> held = new ArrayList<>();
        for (int v = 1; v <= 5; v++) {
            environment.connection(KEY, values(v, "https://v" + v + ".example"));
            held.add(sends.attempt(KEY, "web", WITHIN));
        }
        environment.connection(KEY, values(6, "https://v6.example"));
        CompletableFuture<ConnectionSends.Attempt> waiting = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                waiting.complete(sends.attempt(KEY, "web", WITHIN));
            } catch (Throwable t) {
                waiting.completeExceptionally(t);
            }
        });
        DeliveryWait.until(() -> timer.pending() == 1, () -> "the attempt waits, its deadline scheduled");
        assertFalse(waiting.isDone(), "four old producers close: the attempt waits");
        held.getFirst().settled();
        ConnectionSends.Attempt sixth = waiting.get(10, TimeUnit.SECONDS);
        assertEquals(6, web.built.size());
        assertSame(web.built.get(5), sixth.producer());
    }

    @Test
    void anAttemptWaitsForAClosingProducerAtMostItsOwnTime() throws Exception {
        for (int v = 1; v <= 5; v++) {
            environment.connection(KEY, values(v, "https://v" + v + ".example"));
            sends.attempt(KEY, "web", WITHIN);
        }
        environment.connection(KEY, values(6, "https://v6.example"));
        CompletableFuture<ConnectionSends.Attempt> waiting = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                waiting.complete(sends.attempt(KEY, "web", Duration.ofSeconds(2)));
            } catch (Throwable t) {
                waiting.completeExceptionally(t);
            }
        });
        DeliveryWait.until(() -> timer.pending() == 1, () -> "the attempt waits, its deadline scheduled");
        clock.advance(Duration.ofSeconds(2));
        Throwable failed = assertThrows(java.util.concurrent.ExecutionException.class, () -> waiting.get(10, TimeUnit.SECONDS)).getCause();
        NackException nack = (NackException) failed;
        assertTrue(nack.retryable());
        assertEquals("connection 'acme/erp/rest' cannot serve the send: its 4 old producers are still closing after PT2S", nack.reason());
        assertPhrase(nack, "closing", Map.of("connection", Ref.connection(KEY)));
    }

    @Test
    void aConnectionThatCannotServeFailsTheAttemptRetryablyNamingTheReason() {
        assertRefused("unset", "connection 'acme/erp/rest' cannot serve the send: not set");
        environment.connection(KEY, new ConnectionState.Values("web", 1, Map.of("url", "https://erp.example"),
                Optional.of(new ConnectionState.Stop("ops", Instant.parse("2026-11-26T09:00:00Z")))));
        assertRefused("stopped", "connection 'acme/erp/rest' cannot serve the send: stopped by ops at 2026-11-26T09:00:00Z");
        environment.connection(KEY, new ConnectionState.Values("sftp", 2, Map.of("host", "files.example"), Optional.empty()));
        assertRefused("adapter", "connection 'acme/erp/rest' cannot serve the send: set for the adapter 'sftp', not 'web'");
        environment.connection(KEY, new ConnectionState.Values("web", 3, Map.of(), Optional.empty()));
        assertRefused("incomplete", "connection 'acme/erp/rest' cannot serve the send: incomplete for the out direction: url (required)");
        environment.connection(KEY, new ConnectionState.Mocked("web", 4, new ConnectionState.MockBehaviour(ConnectionState.MockBehaviour.Reply.ECHO,
                Duration.ZERO, Optional.empty()), Optional.empty()));
        assertRefused("mocked", "connection 'acme/erp/rest' cannot serve the send: left out by this node: it is mocked, and this node serves no mocked connection yet");
        environment.leftOut(KEY, "its binding does not verify: save and activate it again");
        assertRefused("binding", "connection 'acme/erp/rest' cannot serve the send: left out by this node: its binding does not verify: save and activate it again");
        assertEquals(0, web.built.size(), "no producer is built for a connection that cannot serve");
    }

    /** Each reason a connection cannot serve says its phrase, naming the connection and the settings by reference. */
    @Test
    void eachReasonSaysItsPhraseWhoseEnglishIsItsText() {
        environment.leftOut(KEY, StoredEnvironment.unread(3));
        assertRefused("format", "connection 'acme/erp/rest' cannot serve the send: left out by this node: its format 3 is not one this node reads");
        environment.leftOut(KEY, StoredEnvironment.MOCKS_REFUSED);
        assertRefused("mocks-refused", "connection 'acme/erp/rest' cannot serve the send: left out by this node: it is mocked and the environment does not allow mocks");
        environment.leftOut(KEY, "a reason this test makes up");
        NackException unknown = assertThrows(NackException.class, () -> sends.attempt(KEY, "web", WITHIN));
        assertEquals("connection 'acme/erp/rest' cannot serve the send: left out by this node: a reason this test makes up", unknown.reason());
        assertNull(unknown.phrase(), "a reason the platform does not know keeps its English and has no phrase");

        environment.connection(KEY, new ConnectionState.Values("web", 1, Map.of("token", "x"), Optional.of(new ConnectionState.Stop("ops", Instant.EPOCH))));
        Map<String, Object> stopped = refusal().phrase().values();
        assertEquals(List.of("ops", "1970-01-01T00:00:00Z"), List.of(stopped.get("by"), stopped.get("at")), "who stopped it, as a plain value, and when");
        environment.connection(KEY, new ConnectionState.Values("web", 2, Map.of("unheard", "x"), Optional.empty()));
        NackException two = refusal();
        assertEquals("connection 'acme/erp/rest' cannot serve the send: incomplete for the out direction: url (required), unheard (unknown)", two.reason());
        assertEquals(Map.of("connection", Ref.connection(KEY), "field1", Ref.setting("url"), "field2", Ref.setting("unheard")), two.phrase().refs());
        Map<String, Object> said = two.phrase().values();
        assertEquals(List.of("out", "required", "unknown"), List.of(said.get("direction"), said.get("code1"), said.get("code2")), "the direction and each field's code");
        Map<String, Object> many = new java.util.TreeMap<>();
        for (int i = 1; i <= 6; i++) many.put("unheard" + i, "x");
        environment.connection(KEY, new ConnectionState.Values("web", 3, many, Optional.empty()));
        NackException seven = refusal();
        assertEquals(Ref.setting("unheard6"), seven.phrase().refs().get("field7"), "as many fields as a phrase holds: the seventh named");
        many.put("unheard7", "x");
        environment.connection(KEY, new ConnectionState.Values("web", 4, many, Optional.empty()));
        NackException eight = refusal();
        assertTrue(eight.reason().endsWith("url (required), unheard1 (unknown), unheard2 (unknown), unheard3 (unknown), unheard4 (unknown), "
                + "unheard5 (unknown), unheard6 (unknown), unheard7 (unknown)"), eight.reason());
        assertNull(eight.phrase(), "more fields than a phrase holds: its English, no phrase");

        environment.connection(KEY, new ConnectionState.Values("post", 5, Map.of(), Optional.empty()));
        NackException noAdapter = assertThrows(NackException.class, () -> sends.attempt(KEY, "post", WITHIN));
        assertEquals("connection 'acme/erp/rest' cannot serve the send: left out by this node: no adapter 'post' on this node", noAdapter.reason());
        assertPhrase(noAdapter, "no-adapter", Map.of("connection", Ref.connection(KEY)));
    }

    @Test
    void aSecretTheValuesNameThatIsNotSetIsAConnectionNotSet() throws Exception {
        dev.rail8.runtime.secret.MemorySecretStores stores = new dev.rail8.runtime.secret.MemorySecretStores();
        var store = stores.start("node-1", Map.of("RAIL8_SECRETS_KEY", dev.rail8.runtime.secret.MemorySecretStores.KEY), clock, timer);
        Secrets secrets = Secrets.fromEnv(Map.of()).withStore(store);
        EnvironmentSends withStore = new EnvironmentSends(environment, Map.of("web", web), secrets, timer);
        environment.connection(KEY, new ConnectionState.Values("web", 1, Map.of("url", "https://erp.example", "token", "secret://erp-token"), Optional.empty()));
        NackException nack = assertThrows(NackException.class, () -> withStore.attempt(KEY, "web", WITHIN));
        assertEquals("connection 'acme/erp/rest' cannot serve the send: not set: its field 'token': secret 'secret://erp-token' is not set: "
                + "enter it in the secret store", nack.reason());
        assertPhrase(nack, "secret-unset", Map.of("connection", Ref.connection(KEY), "setting", Ref.setting("token")));
        assertEquals("secret://erp-token", nack.phrase().values().get("secret"), "the reference as a plain value");
        dev.rail8.runtime.secret.MemorySecretStores.createValue(store, "erp-token", "s3cr3t-value");
        ConnectionSends.Attempt attempt = withStore.attempt(KEY, "web", WITHIN);
        Secret token = web.built.getFirst().out.connection().orElseThrow().secret("token").orElseThrow();
        assertEquals("s3cr3t-value", token.value(), "the secret field is a live handle of the store's row");
        assertFalse(web.built.getFirst().out.connection().orElseThrow().toString().contains("s3cr3t"));
        attempt.settled();
    }

    @Test
    void aPrebuildBuildsTheProducerOfTheVersionInForceAndTheFirstAttemptTakesIt() throws Exception {
        environment.connection(KEY, values(1, "https://erp.example"));
        settle(sends.prebuild(KEY, "web"));
        assertEquals(1, web.built.size(), "built before any send");
        ConnectionSends.Attempt first = sends.attempt(KEY, "web", WITHIN);
        assertSame(web.built.getFirst(), first.producer(), "the first send takes it");
        first.settled();
        settle(sends.prebuild(KEY, "web"));
        assertEquals(1, web.built.size(), "one of the version in force is there");

        environment.connection(KEY, values(2, "https://two.example"));
        settle(sends.prebuild(KEY, "web"));
        assertEquals(2, web.built.size());
        assertEquals("https://two.example", web.built.get(1).out.connection().orElseThrow().values().get("url"));
        assertTrue(web.built.getFirst().closeCalled, "the old version retired as an attempt retires it");
    }

    @Test
    void aPrebuildBuildsNothingForAConnectionThatCannotServeNorOnceClosed() throws Exception {
        settle(sends.prebuild(KEY, "web"));
        environment.connection(KEY, values(1, "http://bad host/"));
        settle(sends.prebuild(KEY, "web"));
        assertEquals(List.of(), web.built, "the send that needs the connection reports why it cannot serve");

        environment.connection(KEY, values(2, "https://erp.example"));
        sends.close().await();
        settle(sends.prebuild(KEY, "web"));
        assertEquals(List.of(), web.built, "nothing is left open past the close");
    }

    @Test
    void aSendPartsOldGenerationClosesOnlyAfterTheSendsItTookSettledThoughTheirAttemptsSettledAtOnce() throws Exception {
        Vertx vertx = Vertx.vertx();
        try {
            Promise<Void> answer = Promise.promise();
            List<String> closed = new CopyOnWriteArrayList<>();
            Send part = new Send() {
                @Override public Future<Envelope> send(Envelope out, Use use, Dispatch message) {
                    return answer.future().map(v -> message.sent(out.headers(), out.props(), out.keys()));
                }
                @Override public Future<Void> close() {
                    closed.add("closed");
                    return Future.succeededFuture();
                }
            };
            Field<String> url = Field.text("url", "URL", "Where it sends.").required().out();
            Description description = Description.of("post", "0.5").forms(new Forms(Settings.of(url), Settings.NONE,
                    Map.of(Direction.OUT, Forms.Reach.CONNECTION))).send(SendSide.of(Exchange.ONE_WAY).target(url)).build();
            Sends adapter = new Sends() {
                @Override public Description describe() { return description; }
                @Override public Send send(ConnectionScope connection) { return part; }
            };
            FakeRuntime rt = FakeRuntime.create();
            AdapterComponent post = new AdapterComponent(adapter, description, new ComponentContext(vertx, rt.blobs(), rt.ids(), timer, clock, HttpIngress.NONE));
            EnvironmentSends parts = new EnvironmentSends(environment, Map.of("post", post), Secrets.placeholder(), timer);
            environment.connection(KEY, new ConnectionState.Values("post", 1, Map.of("url", "https://erp.example"), Optional.empty()));

            ConnectionSends.Attempt attempt = parts.attempt(KEY, "post", WITHIN);
            Future<Envelope> sending = ((UseProducer) attempt.producer()).send(rt.ingress("shop/out", Headers.empty(), Buffer.buffer("x")),
                    new StepUse(new Call("shop/out", "post", Map.of(), 1024, Optional.empty())), () -> Duration.ofSeconds(5));
            attempt.settled();   // as a send step settles it once the part took the send
            environment.connection(KEY, new ConnectionState.Values("post", 2, Map.of("url", "https://erp.example"), Optional.empty()));

            assertEquals(List.of(), closed, "retired, it serves the send it took");
            answer.complete();
            sending.await();
            DeliveryWait.until(() -> closed.size() == 1, () -> "the old part closes once its send settled");
        } finally {
            vertx.close().await();
        }
    }

    /** Waits, at most 10 s, for a prebuild running on a thread of its own. */
    static void settle(Future<Void> prebuild) throws Exception {
        prebuild.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    void assertRefused(String code, String message) {
        NackException nack = refusal();
        assertTrue(nack.retryable(), "a connection that cannot serve is a failed send, retried");
        assertEquals(message, nack.reason());
        assertPhrase(nack, code, Map.of("connection", Ref.connection(KEY)));
    }

    NackException refusal() {
        return assertThrows(NackException.class, () -> sends.attempt(KEY, "web", WITHIN));
    }

    /** {@code nack} says the platform's phrase {@code cannot-serve-<code>}, its English the reason, with at least {@code refs}. */
    static void assertPhrase(NackException nack, String code, Map<String, Ref> refs) {
        Phrase phrase = nack.phrase();
        assertNotNull(phrase, nack.reason());
        assertEquals("platform", phrase.namespace(), "the platform's own sentence");
        assertEquals("cannot-serve-" + code, phrase.code());
        assertEquals(nack.reason(), phrase.english(), "its English is the reason, byte for byte");
        refs.forEach((name, ref) -> assertEquals(ref, phrase.refs().get(name), name));
    }

    /** Waits on the test's thread, spinning and never asleep, for a condition another thread brings about, at most 10 s. */
    static final class DeliveryWait {
        static void until(java.util.function.BooleanSupplier condition, java.util.function.Supplier<String> what) {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < end) {
                if (condition.getAsBoolean()) return;
                Thread.onSpinWait();
                Thread.yield();
            }
            throw new AssertionError("never: " + what.get());
        }
    }

    /** A web-like adapter, out through a connection: its url names the server, its token is a secret. */
    static final class Web implements Component {
        static final Forms FORMS = new Forms(Settings.of(
                Field.text("url", "URL", "Where the partner is.").required().server().out(),
                Field.secret("token", "Token", "The login.").out()),
                Settings.of(Field.text("path", "Path", "Below the url.").out()),
                Map.of(Direction.OUT, Forms.Reach.CONNECTION));
        final List<Built> built = new ArrayList<>();

        @Override public String scheme() { return "web"; }
        @Override public Forms forms() { return FORMS; }
        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { throw new UnsupportedOperationException(); }
        @Override public synchronized Producer producer(Outbound out) {
            Built b = new Built(out);
            built.add(b);
            return b;
        }
        @Override public Optional<String> target(Outbound out) {
            return Optional.of(java.net.URI.create((String) out.connection().orElseThrow().values().get("url")).getHost());
        }
        @Override public Future<Health> health() { return Future.succeededFuture(Health.up()); }
    }

    /** A producer, one generation of a send part, that records its close and its retirement and can report a break. */
    static final class Built implements Producer, SendGeneration {
        final Outbound out;
        volatile boolean closeCalled;
        volatile boolean broken;
        volatile boolean retired;

        Built(Outbound out) {
            this.out = out;
        }

        @Override public Future<Envelope> send(Envelope e, Call call) { return Promise.<Envelope>promise().future(); }
        @Override public boolean broken() { return broken; }
        @Override public void retire() { retired = true; }
        @Override public Future<Void> close() {
            closeCalled = true;
            return Future.succeededFuture();
        }
    }
}
