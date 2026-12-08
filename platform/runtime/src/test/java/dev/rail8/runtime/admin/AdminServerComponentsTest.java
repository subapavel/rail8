package dev.rail8.runtime.admin;

import dev.rail8.api.Ack;
import dev.rail8.api.Component;
import dev.rail8.api.Consumer;
import dev.rail8.api.Envelope;
import dev.rail8.api.Health;
import dev.rail8.api.Inbound;
import dev.rail8.api.Outbound;
import dev.rail8.api.Producer;
import dev.rail8.api.Runtime;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.ConnectionScope;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.adapter.RetryCondition;
import dev.rail8.api.adapter.Send;
import dev.rail8.api.adapter.SendSide;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.settings.Choice;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.api.settings.Tab;
import dev.rail8.core.admission.Targets;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.flow.SequentialIntake;
import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.runtime.deploy.Deployments;
import dev.rail8.runtime.deploy.Doors;
import dev.rail8.runtime.deploy.InMemoryDeploymentStore;
import dev.rail8.runtime.deploy.OneNodeInputs;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import static dev.rail8.runtime.admin.AdminServerDeployTest.Answer;
import static dev.rail8.runtime.admin.AdminServerDeployTest.assertError;
import static dev.rail8.runtime.admin.AdminServerDeployTest.assertUnauthenticated;
import static dev.rail8.runtime.admin.AdminServerDeployTest.assertJson;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code GET /admin/components} lists every component the node serves, sorted by scheme, each with its title and the key of its
 * translations, its HTTP prefix, the exchange an adapter's receive side takes, and its forms as {@code settings} (format 2: the
 * reach of each direction, both forms, their text keys), after the node's environment and the origin senders call its HTTP port
 * at: 200 {@code {environment, httpOrigin, items:[{scheme, title, titleKey, httpPrefix, receiveExchange, receiveMode, settings}]}}.
 * It needs the token like every {@code /admin/*} route.
 */
class AdminServerComponentsTest {

    static final String TOKEN = "s3cret-token";

    static Vertx vertx;
    static HttpClientAgent client;

    @TempDir Path tmp;
    final FakeRuntime rt = FakeRuntime.create();
    final InMemoryMessageStore messages = new InMemoryMessageStore();
    final InMemoryDlq dlq = new InMemoryDlq();
    Deployments deployments;
    AdminServer server;

    /**
     * A component of the scheme {@code drop} whose in direction reaches a connection: the connection form a host, a port and
     * two alternatives, the flow form a polling tab; it is never started.
     */
    static final class Drop implements Component {
        static final Tab POLLING = Tab.of("polling", "Polling");

        @Override public String scheme() { return "drop"; }
        @Override public Forms forms() {
            return new Forms(Settings.of(
                            Field.text("host", "Host", "The server.").in().server(),
                            Field.integer("port", "Port", "The port.").range(1, 65535).byDefault(22).in().server(),
                            Field.secret("password", "Password", "The password.").tab(Tab.SECURITY).in(),
                            Field.secret("privateKey", "Private key", "The key.").tab(Tab.SECURITY).in())
                    .exactlyOne("password", "privateKey"),
                    Settings.of(
                            Field.choice("afterSuccess", "After success", "What then.", Choice.of("delete", "Delete"), Choice.of("move", "Move"))
                                    .byDefault("delete").tab(POLLING).in(),
                            Field.text("moveTo", "Move to", "Where to.").required().visibleWhen("afterSuccess", "move").tab(POLLING).in()),
                    Map.of(Direction.IN, Forms.Reach.CONNECTION));
        }
        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { throw new UnsupportedOperationException(); }
        @Override public Producer producer(Outbound out) { throw new UnsupportedOperationException(); }
        @Override public Future<Health> health() { return Future.succeededFuture(Health.up()); }
    }

    /** A component of the scheme {@code web} that takes requests on the node's HTTP port under {@code /web}; it is never started. */
    static final class Web implements Component {
        static final Forms FORMS = new Forms(Settings.NONE, Settings.of(HttpIngress.ADDRESS), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION));

        @Override public String scheme() { return "web"; }
        @Override public Optional<String> httpPrefix() { return Optional.of("/web"); }
        @Override public Forms forms() { return FORMS; }
        @Override public Consumer consumer(Inbound in, Function<Envelope, Future<Ack>> handler) { throw new UnsupportedOperationException(); }
        @Override public Producer producer(Outbound out) { throw new UnsupportedOperationException(); }
        @Override public Future<Health> health() { return Future.succeededFuture(Health.up()); }
    }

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
    void wire() throws Exception {
        wire(Map.of());
    }

    void wire(Map<String, String> extra) throws Exception {
        wire(extra, Map.of());
    }

    /**
     * The node of environment {@code dev}, its env with {@code extra} too, serving {@code more} beside its own components; a node
     * wired before, never started, is closed.
     */
    void wire(Map<String, String> extra, Map<String, Component> more) throws Exception {
        if (deployments != null) {
            Deployments before = deployments;
            OnVirtualThread.call(() -> { before.close(); return null; });
        }
        Map<String, String> e = new HashMap<>(extra);
        e.put("RAIL8_ENV", "dev");
        e.put("RAIL8_INSTALLATION", "test");
        e.put("RAIL8_NODE_ID", "node-1");
        e.put("RAIL8_DATA_DIR", tmp.resolve("data").toString());
        Doors doors = new Doors();
        Map<String, Component> components = new HashMap<>(Map.of(Doors.SCHEME, doors, "drop", new Drop(), "web", new Web()));
        components.putAll(more);
        Runtime runtime = new Runtime(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), components);
        InMemoryWorkQueue queue = new InMemoryWorkQueue(rt.clock());
        deployments = new Deployments(NodeConfig.from(e), runtime, components, rt.clock(), rt.timer(), List.of(), List.of(), messages, dlq,
                queue, () -> 0L, new InMemoryDeploymentStore(), new SequentialIntake(messages, queue),
                new OneNodeInputs(rt.clock()), new Targets(new Targets.Limit(3, Duration.ofMillis(750)), Map.of(), rt.timer()));
        Map<String, Supplier<Future<Health>>> checks = Map.of();
        server = new AdminServer(new AdminServer.Config("127.0.0.1", 0, Optional.of(TOKEN), new AdminServer.Identity("test", "node-1")), messages, dlq, rt.blobs(),
                new AdminServer.HealthProbe(checks, () -> 0L), Optional.of(deployments), new InMemoryWorkQueue(rt.clock()), Optional.empty());
    }

    @AfterEach
    void stop() throws Exception {
        server.stop().await(10, TimeUnit.SECONDS);
        OnVirtualThread.call(() -> { deployments.close(); return null; });
    }

    Answer get(int port, String authorization) throws Exception {
        return get(port, "/admin/components", authorization);
    }

    Answer get(int port, String path, String authorization) throws Exception {
        return client.request(new RequestOptions().setMethod(HttpMethod.GET).setAbsoluteURI("http://127.0.0.1:" + port + path))
                .compose(req -> {
                    if (authorization != null) req.putHeader("Authorization", authorization);
                    req.response().onSuccess(HttpClientResponse::pause);   // the body may arrive before the compose below attaches to it
                    return req.send();
                })
                .compose(res -> {
                    Future<Buffer> all = res.body();
                    res.resume();
                    return all.map(b -> new Answer(res.statusCode(), res.getHeader("content-type"), b));
                })
                .await(20, TimeUnit.SECONDS);
    }

    /**
     * {@code drop} before {@code rec} before {@code web}: sorted by scheme, only {@code web} with an HTTP prefix. Each lists its
     * forms in format 2: the reach of each direction it serves, whether each form describes its fields, the tabs (its own
     * between general and retry), the fields of each form with their text keys, and the rules; the undescribed {@code rec}
     * the common tabs and no field.
     */
    @Test
    void theComponentsAreListedBySchemeWithTheirForms() throws Exception {
        int port = server.start(vertx).await(10, TimeUnit.SECONDS);
        Answer listed = get(port, "Bearer " + TOKEN);
        assertJson(200, listed, "GET /admin/components");
        JsonObject expected = new JsonObject("""
                {"environment": "dev", "httpOrigin": null, "items": [
                  {"scheme": "drop", "title": null, "titleKey": null, "httpPrefix": null, "receiveExchange": null, "receiveMode": null, "settings": {"format": 2, "reach": {"in": "connection"},
                    "described": {"connection": true, "flow": true},
                    "tabs": [{"id": "general", "label": "General", "labelKey": "rail8.tab.general", "common": true},
                             {"id": "polling", "label": "Polling", "labelKey": "drop.tab.polling", "common": false},
                             {"id": "retry", "label": "Retry", "labelKey": "rail8.tab.retry", "common": true},
                             {"id": "recording", "label": "Recording", "labelKey": "rail8.tab.recording", "common": true},
                             {"id": "security", "label": "Security", "labelKey": "rail8.tab.security", "common": true}],
                    "connection": [
                      {"name": "host", "type": "text", "label": "Host", "labelKey": "drop.field.host.label", "help": "The server.",
                       "helpKey": "drop.field.host.help", "tab": "general", "required": false, "directions": ["in"], "server": true},
                      {"name": "port", "type": "integer", "label": "Port", "labelKey": "drop.field.port.label", "help": "The port.",
                       "helpKey": "drop.field.port.help", "tab": "general", "required": false, "directions": ["in"], "default": 22, "min": 1, "max": 65535, "server": true},
                      {"name": "password", "type": "secret", "label": "Password", "labelKey": "drop.field.password.label", "help": "The password.",
                       "helpKey": "drop.field.password.help", "tab": "security", "required": false, "directions": ["in"], "kinds": ["value"]},
                      {"name": "privateKey", "type": "secret", "label": "Private key", "labelKey": "drop.field.privateKey.label", "help": "The key.",
                       "helpKey": "drop.field.privateKey.help", "tab": "security", "required": false, "directions": ["in"], "kinds": ["value"]}],
                    "flow": [
                      {"name": "afterSuccess", "type": "choice", "label": "After success", "labelKey": "drop.field.afterSuccess.label",
                       "help": "What then.", "helpKey": "drop.field.afterSuccess.help", "tab": "polling", "required": false, "directions": ["in"],
                       "default": "delete", "choices": [{"value": "delete", "label": "Delete", "labelKey": "drop.field.afterSuccess.choice.delete"},
                                                        {"value": "move", "label": "Move", "labelKey": "drop.field.afterSuccess.choice.move"}]},
                      {"name": "moveTo", "type": "text", "label": "Move to", "labelKey": "drop.field.moveTo.label", "help": "Where to.",
                       "helpKey": "drop.field.moveTo.help", "tab": "polling", "required": true, "directions": ["in"],
                       "visibleWhen": {"field": "afterSuccess", "values": ["move"]}}],
                    "rules": [{"kind": "exactlyOne", "fields": ["password", "privateKey"]}]}, "retryOn": []},
                  {"scheme": "rec", "title": null, "titleKey": null, "httpPrefix": null, "receiveExchange": null, "receiveMode": null, "settings": {"format": 2, "reach": {"in": "connection", "out": "connection"},
                    "described": {"connection": false, "flow": true},
                    "tabs": [{"id": "general", "label": "General", "labelKey": "rail8.tab.general", "common": true},
                             {"id": "retry", "label": "Retry", "labelKey": "rail8.tab.retry", "common": true},
                             {"id": "recording", "label": "Recording", "labelKey": "rail8.tab.recording", "common": true},
                             {"id": "security", "label": "Security", "labelKey": "rail8.tab.security", "common": true}],
                    "connection": []}, "retryOn": []}]}
                """);
        JsonObject rec = expected.getJsonArray("items").getJsonObject(1).getJsonObject("settings");
        JsonObject recForms = new JsonObject(Doors.FORMS.toJson(Doors.SCHEME));
        rec.put("flow", recForms.getJsonArray("flow")).put("rules", recForms.getJsonArray("rules"));
        expected.getJsonArray("items").add(new JsonObject().put("scheme", "web").putNull("title").putNull("titleKey").put("httpPrefix", "/web").putNull("receiveExchange").putNull("receiveMode")
                .put("settings", new JsonObject(Web.FORMS.toJson("web"))).put("retryOn", new JsonArray()));
        assertEquals(expected, listed.json(), "sorted by scheme, each with its prefix and its forms");
        assertEquals("web.field.address.label", listed.json().getJsonArray("items").getJsonObject(2).getJsonObject("settings")
                .getJsonArray("flow").getJsonObject(0).getString("labelKey"), "a text key names the adapter's scheme");
    }

    /** An adapter of type {@code type} whose receive side listens and exchanges {@code exchange}, as a component; never begun. */
    AdapterComponent receiving(String type, Exchange exchange) {
        return receiving(type, Mode.LISTENS, exchange);
    }

    /**
     * An adapter of type {@code type} whose receive side takes messages by {@code mode} and exchanges {@code exchange}, as a component;
     * never begun. A side that does not listen holds its topic as its place.
     */
    AdapterComponent receiving(String type, Mode mode, Exchange exchange) {
        return receiving(type, mode, exchange, Optional.empty());
    }

    /** An adapter as {@link #receiving(String, Mode, Exchange)} makes, titled {@code title} when it is given. */
    AdapterComponent receiving(String type, Mode mode, Exchange exchange, Optional<String> title) {
        Field<String> topic = Field.text("topic", "Topic", "What it hears.").in();
        ReceiveSide side = ReceiveSide.of(mode, exchange);
        Description.Builder builder = Description.of(type, Adapter.API).forms(new Forms(Settings.NONE, Settings.of(topic),
                Map.of(Direction.IN, Forms.Reach.NO_CONNECTION))).receive(mode == Mode.LISTENS ? side : side.place(topic)).phrase("cut", "the call was cut");
        title.ifPresent(builder::title);
        Description description = builder.build();
        Receives adapter = new Receives() {
            @Override public Description describe() { return description; }
            @Override public Receive receive(InputScope input) { return (Receive.Listener) Future::succeededFuture; }
        };
        return new AdapterComponent(adapter, description, new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE));
    }

    /**
     * Each adapter is listed with the exchange its receive side takes, which decides the delivery modes a flow on it may use; a
     * legacy component, whose exchange is unknown, with null.
     */
    @Test
    void eachAdapterIsListedWithTheExchangeItReceives() throws Exception {
        wire(Map.of(), Map.of("ask", receiving("ask", Exchange.REQUEST_REPLY), "tell", receiving("tell", Exchange.ONE_WAY),
                "talk", receiving("talk", Exchange.BOTH)));
        int port = server.start(vertx).await(10, TimeUnit.SECONDS);
        Map<String, Object> exchanges = new TreeMap<>();
        get(port, "Bearer " + TOKEN).json().getJsonArray("items").forEach(item ->
                exchanges.put(((JsonObject) item).getString("scheme"), ((JsonObject) item).getValue("receiveExchange", "absent")));
        Map<String, Object> expected = new TreeMap<>();
        expected.put("ask", "requestReply");
        expected.put("drop", null);
        expected.put("rec", null);
        expected.put("talk", "both");
        expected.put("tell", "oneWay");
        expected.put("web", null);
        assertEquals(expected, exchanges);
    }

    /**
     * Each adapter is listed with how its receive side takes messages, which decides whether a flow on it gives a schedule; a
     * legacy component, whose way is unknown, with null.
     */
    @Test
    void eachAdapterIsListedWithHowItReceives() throws Exception {
        wire(Map.of(), Map.of("hear", receiving("hear", Mode.LISTENS, Exchange.ONE_WAY), "hold", receiving("hold", Mode.CONNECTION, Exchange.ONE_WAY),
                "poll", receiving("poll", Mode.ROUNDS, Exchange.ONE_WAY)));
        int port = server.start(vertx).await(10, TimeUnit.SECONDS);
        Map<String, Object> modes = new TreeMap<>();
        get(port, "Bearer " + TOKEN).json().getJsonArray("items").forEach(item ->
                modes.put(((JsonObject) item).getString("scheme"), ((JsonObject) item).getValue("receiveMode", "absent")));
        Map<String, Object> expected = new TreeMap<>();
        expected.put("drop", null);
        expected.put("hear", "listens");
        expected.put("hold", "connection");
        expected.put("poll", "rounds");
        expected.put("rec", null);
        expected.put("web", null);
        assertEquals(expected, modes);
    }

    /**
     * Each adapter is listed with its English title and the key its translations are under, {@code <type>.title}; an adapter
     * without a title and a legacy component with null for both. Its phrases are not listed.
     */
    @Test
    void eachAdapterIsListedWithItsTitleAndItsKey() throws Exception {
        wire(Map.of(), Map.of("ftp", receiving("ftp", Mode.LISTENS, Exchange.ONE_WAY, Optional.of("FTP server")),
                "bare", receiving("bare", Mode.LISTENS, Exchange.ONE_WAY)));
        int port = server.start(vertx).await(10, TimeUnit.SECONDS);
        Map<String, JsonObject> items = new TreeMap<>();
        get(port, "Bearer " + TOKEN).json().getJsonArray("items").forEach(item -> items.put(((JsonObject) item).getString("scheme"), (JsonObject) item));
        assertEquals("FTP server", items.get("ftp").getString("title"));
        assertEquals("ftp.title", items.get("ftp").getString("titleKey"));
        for (String untitled : List.of("bare", "drop", "rec", "web")) {
            assertEquals(null, items.get(untitled).getValue("title", "absent"), untitled);
            assertEquals(null, items.get(untitled).getValue("titleKey", "absent"), untitled);
        }
        assertEquals(List.of("scheme", "title", "titleKey", "httpPrefix", "receiveExchange", "receiveMode", "settings", "retryOn"),
                List.copyOf(items.get("ftp").fieldNames()), "no phrases");
    }

    /**
     * Each adapter is listed with the retry conditions a send step of it may list, in the order it declares them, each with its
     * label and the label's key, {@code <type>.retry.<name>}, its bounds when it takes codes and its place on the default list;
     * an adapter that offers none, and a legacy component, with none.
     */
    @Test
    void eachAdapterIsListedWithTheRetryConditionsItOffers() throws Exception {
        Field<String> url = Field.text("url", "URL", "Where to.").out().server();
        Description description = Description.of("post", Adapter.API).forms(new Forms(Settings.of(url), Settings.NONE, Map.of(Direction.OUT, Forms.Reach.CONNECTION)))
                .send(SendSide.of(Exchange.REQUEST_REPLY).retryOn(RetryCondition.of("connection", "Connection failed").byDefault(),
                        RetryCondition.coded("status", "Status code", 100, 599).byDefault("429,500-599"), RetryCondition.coded("refused", "Refused", 1, 9)))
                .build();
        Sends adapter = new Sends() {
            @Override public Description describe() { return description; }
            @Override public Send send(ConnectionScope connection) { throw new UnsupportedOperationException(); }
        };
        wire(Map.of(), Map.of("post", new AdapterComponent(adapter, description, new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE)),
                "hear", receiving("hear", Exchange.ONE_WAY)));
        int port = server.start(vertx).await(10, TimeUnit.SECONDS);
        Map<String, JsonObject> items = new TreeMap<>();
        get(port, "Bearer " + TOKEN).json().getJsonArray("items").forEach(item -> items.put(((JsonObject) item).getString("scheme"), (JsonObject) item));
        assertEquals(new JsonArray("""
                [{"name": "connection", "label": "Connection failed", "labelKey": "post.retry.connection", "coded": false, "min": null, "max": null,
                  "byDefault": true, "defaultCodes": null},
                 {"name": "status", "label": "Status code", "labelKey": "post.retry.status", "coded": true, "min": 100, "max": 599,
                  "byDefault": true, "defaultCodes": "429,500-599"},
                 {"name": "refused", "label": "Refused", "labelKey": "post.retry.refused", "coded": true, "min": 1, "max": 9,
                  "byDefault": false, "defaultCodes": null}]
                """), items.get("post").getJsonArray("retryOn"));
        for (String none : List.of("hear", "drop", "rec", "web")) assertEquals(new JsonArray(), items.get(none).getJsonArray("retryOn"), none);
    }

    /** An advertised origin, {@code RAIL8_HTTP_ORIGIN}, is told as set; a component's prefix does not depend on it. */
    @Test
    void theAdvertisedOriginIsTold() throws Exception {
        wire(Map.of("RAIL8_HTTP_ORIGIN", "https://rail8.example.com"));
        int port = server.start(vertx).await(10, TimeUnit.SECONDS);
        JsonObject listed = get(port, "Bearer " + TOKEN).json();
        assertEquals("dev", listed.getString("environment"));
        assertEquals("https://rail8.example.com", listed.getString("httpOrigin"));
        assertEquals("/web", listed.getJsonArray("items").getJsonObject(2).getString("httpPrefix"));
    }

    @Test
    void theRouteNeedsTheToken() throws Exception {
        int port = server.start(vertx).await(10, TimeUnit.SECONDS);
        assertUnauthenticated(get(port, null), null, "GET /admin/components without the token");
        assertUnauthenticated(get(port, "/admin/components/drop/texts/cs", null), null, "GET /admin/components/drop/texts/cs without the token");
    }

    static void assertCode(int status, String code, Answer a, String what) {
        assertError(status, a, what);
        assertEquals(code, a.json().getString("code"), what);
    }

    /**
     * {@code drop}'s jar (here the test's classes) carries {@code META-INF/rail8/texts/drop/cs.json}: served as it is for
     * {@code cs}. The platform's own are served under {@code rail8}.
     */
    @Test
    void aComponentsTranslationsAreServedForTheirLanguage() throws Exception {
        int port = server.start(vertx).await(10, TimeUnit.SECONDS);
        Answer cs = get(port, "/admin/components/drop/texts/cs", "Bearer " + TOKEN);
        assertJson(200, cs, "GET /admin/components/drop/texts/cs");
        assertEquals(new JsonObject().put("drop.field.host.label", "Server").put("drop.tab.polling", "Dotazování"), cs.json());
        Answer platform = get(port, "/admin/components/rail8/texts/de", "Bearer " + TOKEN);
        assertJson(200, platform, "GET /admin/components/rail8/texts/de");
        assertEquals("Allgemein", platform.json().getString("rail8.tab.general"));
    }

    /** A key the component does not declare is left out of its translations alone: {@code de.json}'s other key is served. */
    @Test
    void aKeyNotDeclaredIsLeftOutAndTheRestServed() throws Exception {
        int port = server.start(vertx).await(10, TimeUnit.SECONDS);
        Answer de = get(port, "/admin/components/drop/texts/de", "Bearer " + TOKEN);
        assertJson(200, de, "GET /admin/components/drop/texts/de");
        assertEquals(new JsonObject().put("drop.field.host.label", "Server"), de.json());
    }

    /**
     * 404 for a language the jar lacks and for a scheme the node has no component of; 400 for a language that is not one, a path
     * included.
     */
    @Test
    void aMissingLanguageOrSchemeIs404AndALanguageThatIsNoneIs400() throws Exception {
        int port = server.start(vertx).await(10, TimeUnit.SECONDS);
        assertCode(404, "no-texts", get(port, "/admin/components/drop/texts/ru", "Bearer " + TOKEN), "a language the jar lacks");
        assertCode(404, "no-texts", get(port, "/admin/components/nobody/texts/cs", "Bearer " + TOKEN), "an unknown scheme");
        assertEquals("drop", get(port, "Bearer " + TOKEN).json().getJsonArray("items").getJsonObject(0).getString("scheme"), "drop still loads");
        assertCode(400, "bad-request", get(port, "/admin/components/drop/texts/cz_CZ", "Bearer " + TOKEN), "cz_CZ");
        assertCode(400, "bad-request", get(port, "/admin/components/drop/texts/..%2Fen", "Bearer " + TOKEN), "../en");
    }
}
