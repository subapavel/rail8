package dev.rail8.runtime.admin;

import dev.rail8.api.Fault;
import dev.rail8.api.Hash;
import dev.rail8.api.Headers;
import dev.rail8.api.Keys;
import dev.rail8.api.NackException;
import dev.rail8.api.Props;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.PhrasedException;
import dev.rail8.core.record.Phrases;
import dev.rail8.core.record.Snapshot;
import dev.rail8.core.record.Stamps;
import dev.rail8.runtime.config.Actor;
import dev.rail8.runtime.config.Answers;
import dev.rail8.runtime.config.Change;
import dev.rail8.runtime.config.ConfigStore;
import dev.rail8.runtime.config.Ref;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The routes of {@code /admin/config} over a store in memory and the environment of node {@code node-1}: a connection saved,
 * consented, activated, stopped and started through them; an activation by an account that holds both roles; the action at the
 * door before the body; a key the parser refuses, answered before any call of the store and with no audit row; the list's
 * narrowing; the switch of mocks; and no answer that holds a secret's value.
 */
class AdminServerConfigTest extends AdminAccessFixture {

    static final String TOKEN_VALUE = "the-token-value";
    static final String PIN_VALUE = "the-pin-value";
    static final String API = "/admin/config/connections/acme/api";
    /** The values of a partner reached over HTTPS with two secrets, which its server's consent covers. */
    static final JsonObject PARTNER = new JsonObject().put("url", "https://partner.example/api").put("token", "secret://partner.token")
            .put("pin", "secret://partner.pin").put("inbox", "/in");

    /** Every answer a test saw, searched for the secrets' values. */
    final List<String> seen = new ArrayList<>();
    String connections;
    String secretAdmin;
    String both;
    String developer;
    String root;

    @BeforeEach
    void people() {
        root = root();
        connections = changed("connections", person(root, "connections", "connection-administrator"));
        secretAdmin = changed("secrets", person(root, "secrets", "secret-administrator"));
        both = changed("both", person(root, "both", "connection-administrator", "secret-administrator"));
        developer = changed("dev", person(root, "dev", "developer"));
        for (Map.Entry<String, String> s : Map.of("partner.token", TOKEN_VALUE, "partner.pin", PIN_VALUE).entrySet()) {
            Answer made = call(secretAdmin, "POST", "/admin/secrets", new JsonObject().put("name", s.getKey()).put("kind", "value").put("value", s.getValue()));
            assertEquals(201, made.status(), made.body());
        }
        configCalls.clear();
    }

    Answer call(String bearer, String method, String path, JsonObject body) {
        return raw(bearer, method, path, body == null ? null : body.encode());
    }

    Answer raw(String bearer, String method, String path, String body) {
        Answer answer = send(key, method, path, Optional.of(bearer), body);
        seen.add(answer.body());
        return answer;
    }

    /** {@code path} as {@code bearer}: 200, its JSON. */
    JsonObject ok(String bearer, String method, String path, JsonObject body) {
        Answer answer = call(bearer, method, path, body);
        assertEquals(200, answer.status(), method + " " + path + ": " + answer.body());
        return answer.json();
    }

    /** {@code path} as {@code bearer}: refused with {@code status} and {@code code}; its JSON. */
    JsonObject refused(int status, String code, String bearer, String method, String path, JsonObject body) {
        Answer answer = call(bearer, method, path, body);
        assertEquals(status, answer.status(), method + " " + path + ": " + answer.body());
        assertEquals(code, answer.code(), answer.body());
        return answer.json();
    }

    /** The etag of a key no row holds, which its 404 carries. */
    String emptyEtag(String path) {
        return refused(404, "not-found", connections, "GET", path, null).getJsonObject("object").getString("etag");
    }

    /** {@code path} as {@code bearer}: 201, its JSON. */
    JsonObject created(String bearer, String path, JsonObject body) {
        Answer answer = call(bearer, "POST", path, body);
        assertEquals(201, answer.status(), "POST " + path + ": " + answer.body());
        return answer.json();
    }

    /** A step of the message {@code id} of the flow {@code shop/orders} that sent through the connection {@code connection}. */
    static Snapshot sent(String id, int step, String connection) {
        return new Snapshot(id, "shop/orders", step, "send-" + step, Snapshot.Outcome.OK, Optional.empty(), Instant.parse("2026-01-01T00:00:00Z").plusSeconds(step),
                1_000L, 10L, Headers.empty(), Props.empty(), Keys.empty(), new Hash("sha256-64", 9), 3, Optional.empty(), Map.of("connection", connection));
    }

    @Test
    void aMessageNamesTheConnectionsItsStepsSentThroughWithTheirSystemsAndPartnersReadAtOnce() {
        String partners = changed("partners", person(root, "partners", "party-administrator"));
        created(partners, "/admin/config/parties/-/create", new JsonObject().put("name", "ACME Corporation"));
        created(connections, "/admin/config/systems/-/create", new JsonObject().put("name", "ERP").put("party", "acme-corporation").put("instanceName", "ERP"));
        created(connections, "/admin/config/connections/-/create", new JsonObject().put("system", "erp").put("name", "REST API").put("adapter", "web")
                .put("values", PLAIN));
        messages.record(sent("m-1", 1, "erp/rest-api")).await();
        messages.record(sent("m-1", 2, "crm/api")).await();
        messages.record(sent("m-1", 3, "erp/rest-api")).await();
        String operator = changed("ops", person(root, "ops", "operator"));
        configCalls.clear();

        JsonObject timeline = ok(operator, "GET", "/admin/messages/m-1", null);
        assertEquals(new JsonObject()
                .put("erp/rest-api", new JsonObject().put("name", "REST API").put("removed", false)
                        .put("system", new JsonObject().put("name", "ERP").put("removed", false)).put("party", new JsonObject().put("name", "ACME Corporation")))
                .put("crm/api", new JsonObject().putNull("name").put("removed", false).putNull("system").putNull("party")),
                timeline.getJsonObject("connections"), "a connection no row holds has no name");
        assertEquals(List.of("labels"), configCalls, "one read names every connection of the message");
    }

    @Test
    void aMessagesPhrasesNameTheirObjectsInTheSameOneReadAsItsConnections() {
        String partners = changed("partners", person(root, "partners", "party-administrator"));
        created(partners, "/admin/config/parties/-/create", new JsonObject().put("name", "ACME Corporation"));
        created(connections, "/admin/config/systems/-/create", new JsonObject().put("name", "ERP").put("party", "acme-corporation").put("instanceName", "ERP"));
        created(connections, "/admin/config/connections/-/create", new JsonObject().put("system", "erp").put("name", "REST API").put("adapter", "web")
                .put("values", PLAIN));
        messages.record(sent("m-1", 1, "erp/rest-api")).await();
        Snapshot failed = sent("m-1", 2, "erp/rest-api");
        Map<String, Object> phrase = Phrases.recorded(Stamps.stamp(new NackException(Phrase.of("refused", "{connection} and {other} refused in {system} for {flow}",
                "connection", dev.rail8.api.text.Ref.connection("erp/rest-api"), "other", dev.rail8.api.text.Ref.connection("crm/api"),
                "system", dev.rail8.api.text.Ref.system("erp"), "flow", dev.rail8.api.text.Ref.flow("shop/orders")), false), "web"));
        messages.record(new Snapshot(failed.messageId(), failed.flow(), failed.step(), failed.attempt(), failed.stepName(), Snapshot.Outcome.FAILED,
                Optional.of("refused"), failed.startedAt(), failed.wallNanos(), failed.cpuNanos(), failed.headers(), failed.props(), failed.keys(), failed.bodyHash(),
                failed.bodySize(), failed.bodyKey(), failed.versions(), failed.log(), phrase)).await();
        String operator = changed("ops", person(root, "ops", "operator"));
        configCalls.clear();

        JsonObject timeline = ok(operator, "GET", "/admin/messages/m-1", null);
        assertEquals(new JsonObject()
                .put("connection:erp/rest-api", new JsonObject().put("name", "REST API"))
                .put("connection:crm/api", new JsonObject().putNull("name").put("state", "missing"))
                .put("system:erp", new JsonObject().put("name", "ERP").put("party", "ACME Corporation"))
                .put("flow:shop/orders", new JsonObject().putNull("name").put("state", "removed")),
                timeline.getJsonObject("names"), "each object by its name, one not set here missing, a flow not deployed removed");
        assertEquals("REST API", timeline.getJsonObject("connections").getJsonObject("erp/rest-api").getString("name"));
        assertEquals(List.of("labels"), configCalls, "one read names the phrases' objects and the message's connections");
    }

    @Test
    void aDeployThatDidNotStartNamesTheObjectsOfItsCauseInOneRead() {
        created(connections, "/admin/config/systems/-/create", new JsonObject().put("name", "ERP").put("instanceName", "ERP"));
        created(connections, "/admin/config/connections/-/create", new JsonObject().put("system", "erp").put("name", "REST API").put("adapter", "web")
                .put("values", PLAIN));
        doors.failStartOf("shop/orders", new PhrasedException(Phrase.of("refused", "{connection} and {other} refused",
                "connection", dev.rail8.api.text.Ref.connection("erp/rest-api"), "other", dev.rail8.api.text.Ref.connection("crm/api")), Fault.Kind.DOWNSTREAM));
        String commit = repos.commit(AdminServerDeployTest.shop());
        configCalls.clear();

        Answer refused = call(developer, "POST", "/admin/deploy", new JsonObject().put("repository", "shop").put("commit", commit).put("expect", "any"));

        assertEquals(500, refused.status(), refused.body());
        JsonObject names = refused.json().getJsonObject("names");
        assertEquals(new JsonObject().put("name", "REST API"), names.getJsonObject("connection:erp/rest-api"), names.encode());
        assertEquals(new JsonObject().putNull("name").put("state", "missing"), names.getJsonObject("connection:crm/api"), names.encode());
        assertEquals(List.of("labels"), configCalls, "one read names the cause's connections");
    }

    @Test
    void aPageOfFailedMessagesNamesTheObjectsOfItsPhrasesInOneRead() {
        created(connections, "/admin/config/systems/-/create", new JsonObject().put("name", "ERP").put("instanceName", "ERP"));
        created(connections, "/admin/config/connections/-/create", new JsonObject().put("system", "erp").put("name", "REST API").put("adapter", "web")
                .put("values", PLAIN));
        Map<String, Object> phrase = Phrases.recorded(Stamps.stamp(new NackException(Phrase.of("refused", "{connection} refused",
                "connection", dev.rail8.api.text.Ref.connection("erp/rest-api")), false), "web"));
        for (int i = 0; i < 2; i++) {
            Instant at = Instant.parse("2026-01-01T00:00:00Z").plusSeconds(i);
            dlq.park(new dev.rail8.core.dlq.Parked("d-" + i, "shop/orders", 1, "send", "refused", at, Headers.empty(), Props.empty(), Keys.empty(),
                    new Hash("sha256-64", 9), 3, dev.rail8.api.BlobKey.body("d-" + i, 1), Map.of(), Optional.empty(), phrase)).await();
        }
        String operator = changed("ops", person(root, "ops", "operator"));
        configCalls.clear();

        JsonObject page = ok(operator, "GET", "/admin/dlq", null);
        assertEquals(new JsonObject().put("connection:erp/rest-api", new JsonObject().put("name", "REST API")), page.getJsonObject("names"), page.encode());
        assertEquals(List.of("labels"), configCalls, "one read for the page, not one per item");
    }

    /**
     * The systems no use names, and the partners, are listed only to a caller who may read the configuration: the shared token
     * and the open loopback API, which may read the deployments but not the configuration, get none of them.
     */
    @Test
    void theSystemsNoUseNamesAreListedOnlyToACallerWhoMayReadTheConfiguration() {
        String partners = changed("partners", person(root, "partners", "party-administrator"));
        created(partners, "/admin/config/parties/-/create", new JsonObject().put("name", "ACME Corporation"));
        created(connections, "/admin/config/systems/-/create", new JsonObject().put("name", "ERP").put("party", "acme-corporation").put("instanceName", "ERP"));
        created(connections, "/admin/config/connections/-/create", new JsonObject().put("system", "erp").put("name", "REST API").put("adapter", "web")
                .put("values", PLAIN));
        JsonObject none = new JsonObject().put("environment", "dev").put("parties", new JsonArray()).put("systems", new JsonArray());

        assertEquals(none, send(shared, "GET", "/admin/systems", Optional.of(SHARED), null).json(), "the shared token");
        assertEquals(none, send(open, "GET", "/admin/systems", Optional.empty(), null).json(), "the open loopback API");
        JsonObject listed = ok(developer, "GET", "/admin/systems", null);
        assertEquals(new JsonArray().add(new JsonObject().put("key", "acme-corporation").put("name", "ACME Corporation").putNull("description")),
                listed.getJsonArray("parties"));
        assertEquals(new JsonArray().add(new JsonObject().put("key", "erp").put("name", "ERP").putNull("description")
                .put("party", new JsonObject().put("key", "acme-corporation").put("name", "ACME Corporation")).putNull("instanceName")
                .put("connections", new JsonArray().add(new JsonObject().put("key", "erp/rest-api").put("name", "REST API").putNull("description")
                        .put("adapter", "web").put("state", "missing").put("flows", new JsonArray())))), listed.getJsonArray("systems"));
    }

    @Test
    void partnersSystemsAndConnectionsAreCreatedNamedMovedAndRemovedThroughTheirRoutesByTheirRoles() {
        String partners = changed("partners", person(root, "partners", "party-administrator"));
        JsonObject name = new JsonObject().put("name", "ACME");
        refused(403, "not-allowed", connections, "POST", "/admin/config/parties/-/create", name);
        JsonObject acme = created(partners, "/admin/config/parties/-/create", name.copy().put("description", "Our biggest customer."));
        assertEquals(List.of("acme", "ACME", "Our biggest customer.", 1), List.of(acme.getString("key"), acme.getString("name"),
                acme.getString("description"), acme.getInteger("version")));
        refused(409, "name-taken", partners, "POST", "/admin/config/parties/-/create", new JsonObject().put("name", "acme"));
        refused(400, "bad-request", partners, "POST", "/admin/config/parties/-/create", new JsonObject().put("name", "ACME").put("key", "acme"));
        refused(403, "not-allowed", partners, "POST", "/admin/config/systems/-/create", new JsonObject().put("name", "ERP").put("instanceName", "ERP"));
        JsonObject erp = created(connections, "/admin/config/systems/-/create", new JsonObject().put("name", "ERP").put("party", "acme")
                .put("instanceName", "ACME ERP"));
        assertEquals(new JsonObject().put("key", "acme").put("name", "ACME"), erp.getJsonObject("party"));
        JsonObject rest = created(connections, "/admin/config/connections/-/create", new JsonObject().put("system", erp.getString("key"))
                .put("name", "REST API").put("adapter", "web").put("values", PLAIN));
        assertEquals("erp/rest-api", rest.getString("key"));
        assertEquals(rest, ok(developer, "GET", "/admin/config/connections/erp/rest-api", null), "a create answers the object as a read gives it");
        JsonObject listed = ok(developer, "GET", "/admin/config/systems", null).getJsonArray("items").getJsonObject(0);
        assertEquals(List.of("ERP", "ACME"), List.of(listed.getString("name"), listed.getJsonObject("party").getString("name")));

        refused(400, "bad-request", connections, "POST", "/admin/config/connections/erp/rest-api/-/name", new JsonObject().put("expect", rest.getString("etag"))
                .put("party", "acme"));
        JsonObject renamed = ok(connections, "POST", "/admin/config/connections/erp/rest-api/-/name", new JsonObject().put("expect", rest.getString("etag"))
                .put("name", "Orders API").putNull("description"));
        assertEquals("Orders API", renamed.getString("name"));
        refused(403, "not-allowed", partners, "POST", "/admin/config/systems/erp/-/name", new JsonObject().put("expect", erp.getString("etag")).put("name", "X"));
        JsonObject moved = ok(connections, "POST", "/admin/config/systems/erp/-/name", new JsonObject().put("expect", ok(developer, "GET",
                "/admin/config/systems/erp", null).getString("etag")).putNull("party"));
        assertNull(moved.getValue("party"), moved.encode());
        JsonObject partner = ok(developer, "GET", "/admin/config/parties/acme", null);
        refused(403, "not-allowed", connections, "POST", "/admin/config/parties/acme/-/remove", new JsonObject().put("expect", partner.getString("etag")));
        refused(404, "no-route", partners, "POST", "/admin/config/parties/acme/-/activate", new JsonObject().put("expect", partner.getString("etag")));
        JsonObject removed = ok(partners, "POST", "/admin/config/parties/acme/-/remove", new JsonObject().put("expect", partner.getString("etag")));
        assertEquals(true, removed.getJsonObject("inForce").getBoolean("removed"));
        assertEquals(2, configs.audit().stream().filter(a -> a.getString("action").equals("config.name")).count(), "a rename and a move");
    }

    /**
     * The old name {@code partner} is refused wherever the API took it, each refusal naming what to write instead: a member
     * {@code partner} or {@code partners}, a path under {@code /admin/config/partners}, the export's kind and the role
     * {@code partner-administrator}. Nothing is created.
     */
    @Test
    void theOldNamePartnerIsRefusedWithWhatToWriteInstead() {
        String parties = changed("parties", person(root, "parties", "party-administrator"));
        created(parties, "/admin/config/parties/-/create", new JsonObject().put("name", "ACME"));
        JsonObject member = refused(400, "bad-request", connections, "POST", "/admin/config/systems/-/create",
                new JsonObject().put("name", "ERP").put("partner", "acme").put("instanceName", "ERP"));
        assertTrue(member.getString("error").endsWith(": write party, not partner"), member.encode());
        JsonObject plural = refused(400, "bad-request", connections, "POST", "/admin/config/import?check=true",
                new JsonObject().put("partners", new JsonArray()));
        assertTrue(plural.getString("error").endsWith(": write parties, not partners"), plural.encode());
        for (String path : List.of("/admin/config/partners", "/admin/config/partners/acme")) {
            JsonObject route = refused(404, "no-route", developer, "GET", path, null);
            assertEquals("no such route: a party is at /admin/config/parties, not /admin/config/partners", route.getString("error"), path);
        }
        JsonObject create = refused(404, "no-route", parties, "POST", "/admin/config/partners/-/create", new JsonObject().put("name", "Globex"));
        assertTrue(create.getString("error").contains("/admin/config/parties"), create.encode());
        JsonObject kind = refused(400, "bad-request", developer, "GET", "/admin/config/export?kind=partner", null);
        assertTrue(kind.getString("error").endsWith("kind is connection, system or party: write party, not partner"), kind.encode());
        Answer role = call(root, "POST", "/admin/users", new JsonObject().put("name", "old").put("kind", "person")
                .put("roles", new JsonArray().add("partner-administrator")));
        assertEquals(400, role.status(), role.body());
        assertTrue(role.json().getString("error").endsWith("no role 'partner-administrator': write party-administrator"), role.body());
        assertEquals(1, ok(developer, "GET", "/admin/config/parties", null).getJsonArray("items").size(), "only ACME was created");
    }

    @Test
    @Tag("1.1") @Tag("R1.4") @Tag("R1.14") @Tag("R3.9") @Tag("R4.12") @Tag("R4.15")
    void theRoutesAnswerAnObjectWhoseTokenIsTheDigestOfTheAnswerBesideIt() {
        JsonObject notFound = refused(404, "not-found", connections, "GET", API, null);
        assertFalse(notFound.getJsonObject("values").containsKey("etag"), "a refusal's values hold no etag: " + notFound);
        JsonObject none = notFound.getJsonObject("object");
        assertEquals(Answers.etag(none), none.getString("etag"));
        JsonObject saved = ok(connections, "POST", API + "/-/save", new JsonObject().put("expect", none.getString("etag")).put("name", "Partner API").put("adapter", "web")
                .put("values", PARTNER.copy().put("run", "slow")));
        assertTrue(saved.containsKey("nodes") && saved.getJsonArray("secrets").getJsonObject(0).containsKey("set"), saved.encode());
        assertEquals(Answers.etag(saved), saved.getString("etag"), "the answer of a write, with the nodes and the secrets' state in it");
        JsonObject read = ok(developer, "GET", API, null);
        assertEquals(Answers.etag(read), read.getString("etag"));
        assertEquals(saved.getString("etag"), read.getString("etag"));
        JsonObject row = ok(developer, "GET", "/admin/config/connections", null).getJsonArray("items").getJsonObject(0);
        assertFalse(row.containsKey("etag"), "a row of the list holds no etag: " + row);
    }

    @Test
    @Tag("1.5") @Tag("R1.6")
    void aNewValueOfASecretTheDraftNamesLeavesTheTokenValid() {
        JsonObject saved = ok(connections, "POST", API + "/-/save", new JsonObject().put("expect", emptyEtag(API)).put("name", "Partner API").put("adapter", "web").put("values", PARTNER));
        rt.clock().advance(Duration.ofMinutes(1));
        Answer overwritten = call(secretAdmin, "POST", "/admin/secrets/partner.token", new JsonObject().put("kind", "value").put("value", "the-token-value-2"));
        assertEquals(200, overwritten.status(), overwritten.body());
        JsonObject read = ok(developer, "GET", API, null);
        assertNotEquals(changedAt(saved, "partner.token"), changedAt(read, "partner.token"), "the answer shows the overwrite: " + read);
        assertEquals(saved.getString("etag"), read.getString("etag"));
        assertEquals(saved.getString("etag"), new ConfigStore.ObjectView(read).etag(), "the store's token of the answer the route gives");
        ok(connections, "POST", API + "/-/discard", new JsonObject().put("expect", saved.getString("etag")));
    }

    /** When the secret {@code name} of an answer's {@code secrets} last changed, as the secret store's list gives it. */
    static String changedAt(JsonObject answer, String name) {
        return answer.getJsonArray("secrets").stream().map(JsonObject.class::cast).filter(e -> name.equals(e.getString("name")))
                .findFirst().orElseThrow().getString("changedAt");
    }

    /** A second caller, who writes through the store while the first caller's write refreshes the node. */
    static final Actor SECOND = new Actor(new dev.rail8.core.audit.Actor("second", OptionalLong.of(9), "session", Optional.empty(), "127.0.0.9"), false);
    static final Ref API_REF = Ref.connection("acme/api");
    /** The values of a partner with no secret. */
    static final JsonObject PLAIN = new JsonObject().put("url", "https://plain.example/api").put("inbox", "/in");

    /** What an answer says of whether node {@code node-1} holds the object. */
    static String holds(JsonObject answer) {
        return answer.getJsonArray("nodes").stream().map(JsonObject.class::cast).filter(n -> n.getString("node").equals("node-1"))
                .findFirst().orElseThrow().getString("holds");
    }

    @Test
    @Tag("2.4") @Tag("R3.3") @Tag("R4.4") @Tag("R4.11")
    void theRouteOfAWriteAnswersTheWritesOwnView() {
        duringRefresh.set(() -> configStore.write(SECOND, API_REF, new Change.Save(configStore.read(API_REF).etag(), "web", PLAIN.getMap(), Optional.empty())));
        JsonObject own = ok(connections, "POST", API + "/-/save", new JsonObject().put("expect", emptyEtag(API)).put("name", "Partner API").put("adapter", "web").put("values", PARTNER));
        assertEquals(PARTNER, own.getJsonObject("draft").getJsonObject("values"), "the answer holds its own draft: " + own);
        assertEquals(Answers.etag(own), own.getString("etag"));
        JsonObject second = ok(developer, "GET", API, null);
        assertEquals(PLAIN, second.getJsonObject("draft").getJsonObject("values"), "the second save is in the store");
        refused(412, "changed", connections, "POST", API + "/-/discard", new JsonObject().put("expect", own.getString("etag")));
        assertEquals(second.getString("etag"), ok(developer, "GET", API, null).getString("etag"), "the refused discard changed nothing");

        String etag = ok(developer, "GET", API, null).getString("etag");
        JsonObject alone = ok(connections, "POST", API + "/-/activate", new JsonObject().put("expect", etag));
        assertEquals("yes", holds(alone), "with nothing between, the nodes are those of the read after the refresh: " + alone);
        JsonObject next = ok(connections, "POST", API + "/-/save", new JsonObject().put("expect", alone.getString("etag")).put("adapter", "web")
                .put("values", PLAIN.copy().put("path", "/v2")));
        duringRefresh.set(() -> {
            ConfigStore.ObjectView saved = configStore.write(SECOND, API_REF, new Change.Save(configStore.read(API_REF).etag(), "web",
                    PLAIN.copy().put("path", "/v3").getMap(), Optional.empty()));
            configStore.write(SECOND, API_REF, new Change.Activate(saved.etag(), Optional.empty(), Optional.empty()));
        });
        JsonObject mine = ok(connections, "POST", API + "/-/activate", new JsonObject().put("expect", next.getString("etag")));
        assertEquals("/v2", mine.getJsonObject("inForce").getJsonObject("values").getString("path"), "its own activation: " + mine);
        assertEquals("no", holds(mine), "its own nodes, which had not read it: " + mine);
        JsonObject later = ok(developer, "GET", API, null);
        assertEquals("/v3", later.getJsonObject("inForce").getJsonObject("values").getString("path"));
        assertEquals("yes", holds(later), "the node read and reported the second activation");
        assertEquals(Answers.etag(mine), mine.getString("etag"));

        JsonObject draft = ok(connections, "POST", API + "/-/save", new JsonObject().put("expect", later.getString("etag")).put("adapter", "web")
                .put("values", PLAIN.copy().put("path", "/v4")));
        duringRefresh.set(() -> configReadFails.set(true));
        JsonObject unread = ok(connections, "POST", API + "/-/activate", new JsonObject().put("expect", draft.getString("etag")));
        configReadFails.set(false);
        assertEquals("/v4", unread.getJsonObject("inForce").getJsonObject("values").getString("path"));
        assertEquals("no", holds(unread), "the read for the nodes failed, so the nodes are the write's own: " + unread);
        assertEquals(Answers.etag(unread), unread.getString("etag"));
        assertEquals(unread.getString("etag"), ok(developer, "GET", API, null).getString("etag"), "it is the object as the store holds it");

        duringRefresh.set(() -> secretDb.listingFails(true));
        JsonObject unlisted = ok(connections, "POST", API + "/-/save", new JsonObject().put("expect", unread.getString("etag")).put("adapter", "web")
                .put("values", PARTNER));
        secretDb.listingFails(false);
        for (Object entry : unlisted.getJsonArray("secrets")) {
            assertEquals(Set.of("field", "name", "kinds"), ((JsonObject) entry).fieldNames(), "the list failed, so no secret's state: " + unlisted);
        }
        assertEquals(PARTNER, unlisted.getJsonObject("draft").getJsonObject("values"));
        JsonObject listed = ok(developer, "GET", API, null);
        assertEquals(unlisted.getString("etag"), listed.getString("etag"));
        assertEquals(true, listed.getJsonArray("secrets").getJsonObject(0).getBoolean("set"));
    }

    @Test
    @Tag("5.6")
    void goingBackToAKeptVersionWhoseBindingDoesNotVerifyIsBindingFails() {
        JsonObject first = ok(connections, "POST", API + "/-/save", new JsonObject().put("expect", emptyEtag(API)).put("name", "Partner API").put("adapter", "web").put("values", PLAIN));
        JsonObject one = ok(connections, "POST", API + "/-/activate", new JsonObject().put("expect", first.getString("etag")));
        JsonObject second = ok(connections, "POST", API + "/-/save", new JsonObject().put("expect", one.getString("etag")).put("adapter", "web")
                .put("values", PLAIN.copy().put("path", "/v2")));
        ok(connections, "POST", API + "/-/activate", new JsonObject().put("expect", second.getString("etag")));
        configs.clearTag(API_REF, 1);
        String etag = ok(developer, "GET", API, null).getString("etag");
        JsonObject refused = refused(409, "binding-fails", connections, "POST", API + "/-/save", new JsonObject().put("expect", etag).put("fromVersion", 1));
        assertEquals(new JsonObject().put("kind", "connection").put("key", "acme/api").put("version", 1), refused.getJsonObject("values"), refused.encode());
    }

    @Test
    void aSaveChecksEachNumberAsItsBodyWritesIt() {
        String files = "/admin/config/connections/acme/files";
        String etag = emptyEtag(files);
        for (String port : List.of("443.00000000000000001", "442.99999999999999999", "443.5")) {
            Answer answer = raw(connections, "POST", files + "/-/save", "{\"expect\": \"" + etag
                    + "\", \"name\": \"Files\", \"adapter\": \"sftp\", \"values\": {\"host\": \"files.example\", \"port\": " + port + "}}");
            assertEquals(422, answer.status(), port + ": " + answer.body());
            assertEquals("invalid", answer.code(), answer.body());
            assertEquals("values.port", answer.json().getJsonObject("values").getString("field"), answer.body());
        }
        Answer whole = raw(connections, "POST", files + "/-/save", "{\"expect\": \"" + etag
                + "\", \"name\": \"Files\", \"adapter\": \"sftp\", \"values\": {\"host\": \"files.example\", \"port\": 443.0}}");
        assertEquals(200, whole.status(), "443.0 is the whole number 443: " + whole.body());
        assertEquals(443L, whole.json().getJsonObject("draft").getJsonObject("values").getLong("port"), whole.body());
    }

    @Test
    void aConnectionIsSavedConsentedActivatedStoppedAndStartedThroughItsRoutes() {
        String etag = emptyEtag(API);
        JsonObject saved = ok(connections, "POST", API + "/-/save", new JsonObject().put("expect", etag).put("name", "Partner API").put("adapter", "web").put("values", PARTNER));
        JsonObject consent = saved.getJsonObject("draft").getJsonObject("consent");
        assertNull(consent.getValue("given"), "no consent yet: " + saved);
        JsonObject token = saved.getJsonArray("secrets").stream().map(JsonObject.class::cast).filter(s -> s.getString("name").equals("partner.token"))
                .findFirst().orElseThrow();
        assertEquals(true, token.getBoolean("set"), "the secret store's list says the secret is set: " + token);
        assertEquals("value", token.getString("kind"));
        assertEquals("secrets", token.getString("changedBy"));
        assertEquals(false, token.getBoolean("unreadable"));

        refused(409, "consent-needed", connections, "POST", API + "/-/activate", new JsonObject().put("expect", saved.getString("etag")));
        JsonArray waiting = ok(developer, "GET", "/admin/config/connections?needs=consent", null).getJsonArray("items");
        assertEquals(1, waiting.size(), waiting.encode());
        assertEquals("acme/api", waiting.getJsonObject(0).getString("key"));
        assertEquals(true, waiting.getJsonObject(0).getBoolean("needsConsent"));
        assertEquals("missing", waiting.getJsonObject(0).getString("state"));

        refused(403, "not-allowed", connections, "POST", API + "/-/consent", new JsonObject().put("expect", saved.getString("etag"))
                .put("digest", consent.getString("digest")));
        JsonObject consented = ok(secretAdmin, "POST", API + "/-/consent", new JsonObject().put("expect", saved.getString("etag"))
                .put("digest", consent.getString("digest")));
        assertEquals("secrets", consented.getJsonObject("draft").getJsonObject("consent").getJsonObject("given").getString("by"));

        JsonObject active = ok(connections, "POST", API + "/-/activate", new JsonObject().put("expect", consented.getString("etag")).put("note", "ticket 7"));
        assertEquals(1, active.getJsonObject("inForce").getInteger("version"));
        assertEquals("ok", active.getJsonObject("inForce").getString("binding"));
        assertEquals(new JsonArray().add(new JsonObject().put("node", "node-1").put("holds", "yes")), active.getJsonArray("nodes"),
                "the node that wrote holds the change when it answers");
        assertTrue(environment.current().connection("acme/api").isPresent(), "and its snapshot holds the connection");
        JsonObject env = ok(developer, "GET", "/admin/config", null);
        assertEquals(true, env.getJsonArray("nodes").getJsonObject(0).getBoolean("current"), env.encode());
        assertEquals(false, env.getBoolean("mocksAllowed"));
        assertEquals("set", ok(developer, "GET", "/admin/config/connections", null).getJsonArray("items").getJsonObject(0).getString("state"));

        JsonObject stopped = ok(connections, "POST", API + "/-/stop", new JsonObject().put("expect", active.getString("run")));
        assertEquals("connections", stopped.getJsonObject("stopped").getString("by"));
        assertEquals("connections", environment.current().connection("acme/api").orElseThrow().stopped().orElseThrow().by(),
                "the stop holds on this node when it is answered");
        refused(412, "changed", connections, "POST", API + "/-/stop", new JsonObject().put("expect", active.getString("run")));
        JsonObject started = ok(connections, "POST", API + "/-/start", new JsonObject().put("expect", stopped.getString("run")));
        assertNull(started.getValue("stopped"));
        assertTrue(environment.current().connection("acme/api").orElseThrow().stopped().isEmpty());

        JsonObject history = ok(developer, "GET", API + "/-/history?limit=2", null);
        assertEquals(2, history.getJsonArray("items").size(), history.encode());
        assertTrue(history.getString("next") != null, "a second page: " + history);
        refused(400, "bad-request", developer, "GET", API + "/-/history?after=x", null);
        refused(400, "bad-request", developer, "GET", API + "/-/history?limit=501", null);

        for (String text : seen) {
            assertFalse(text.contains(TOKEN_VALUE) || text.contains(PIN_VALUE), "no answer holds a secret's value: " + text);
        }
    }

    @Test
    void anAccountThatHoldsBothRolesConsentsByItsActivation() {
        String etag = emptyEtag(API);
        JsonObject saved = ok(both, "POST", API + "/-/save", new JsonObject().put("expect", etag).put("name", "Partner API").put("adapter", "web").put("values", PARTNER));
        JsonObject active = ok(both, "POST", API + "/-/activate", new JsonObject().put("expect", saved.getString("etag")));
        assertEquals(1, active.getJsonObject("inForce").getInteger("version"));
    }

    @Test
    void theActionIsCheckedBeforeTheBodyIsRead() {
        String big = "{\"expect\": \"" + "x".repeat(200 * 1024) + "\"}";
        for (String body : List.of(big, "not json")) {
            Answer answer = raw(developer, "POST", API + "/-/save", body);
            assertEquals(403, answer.status(), answer.body());
            assertEquals("not-allowed", answer.code());
        }
        Answer large = raw(connections, "POST", API + "/-/save", big);
        assertEquals(413, large.status(), large.body());
        assertEquals("too-large", large.code());
        assertEquals(AdminServer.CONFIG_BODY_MAX, large.json().getJsonObject("values").getInteger("max"));
        refused(400, "bad-request", connections, "POST", API + "/-/save", new JsonObject().put("expect", "e").put("adapter", "web"));
        assertEquals(List.of(), configCalls, "nothing refused at the door or for its body reached the store");
    }

    @Test
    void aKeyTheParserRefusesIs400NamingTheRuleBeforeAnyCallOfTheStoreAndWithNoAuditRow() {
        int audited = configs.audit().size();
        Map<String, String> keys = Map.of("connections/Acme/api", "has the segment 'Acme'", "connections/rail8/api", "starts with 'rail8'",
                "connections/acme/erp/rest/more", "has 4 segments", "systems/acme/erp/rest", "has 3 segments");
        for (Map.Entry<String, String> k : keys.entrySet()) {
            String base = "/admin/config/" + k.getKey();
            JsonObject save = k.getKey().startsWith("systems/") ? new JsonObject().put("expect", "e").put("instanceName", "ERP")
                    : new JsonObject().put("expect", "e").put("adapter", "web").put("values", new JsonObject());
            List<String[]> routes = new ArrayList<>(List.of(new String[] {"GET", base}, new String[] {"GET", base + "/-/history"},
                    new String[] {"POST", base + "/-/save"}, new String[] {"POST", base + "/-/discard"}, new String[] {"POST", base + "/-/activate"}));
            if (k.getKey().startsWith("connections/")) routes.add(new String[] {"POST", base + "/-/stop"});
            for (String[] route : routes) {
                JsonObject body = route[0].equals("GET") ? null : route[1].endsWith("/-/save") ? save : new JsonObject().put("expect", "e");
                JsonObject refused = refused(400, "bad-request", connections, route[0], route[1], body);
                assertTrue(refused.getString("error").contains(k.getValue()), "names the rule: " + refused);
            }
        }
        assertEquals(List.of(), configCalls, "no key the parser refuses reaches the store");
        assertEquals(audited, configs.audit().size(), "and none writes an audit row");
        refused(404, "not-found", developer, "GET", "/admin/config/systems/acme", null);
        refused(404, "not-found", developer, "GET", "/admin/config/connections/acme/erp/rest", null);
    }

    @Test
    void theAdministratorsOfConnectionsAndPartnersReadTheSystemsAndTheAdaptersAndNothingElseThatIsDeployed() {
        String partners = changed("partners", person(root, "partners", "party-administrator"));
        String operator = changed("ops", person(root, "ops", "operator"));
        List<String> elsewhere = List.of("/admin/packages", "/admin/pool/packages", "/admin/nodes", "/admin/flows", "/admin/flows/orders/cpu",
                "/admin/targets", "/admin/steps", "/admin/modules");
        JsonObject systems = ok(developer, "GET", "/admin/systems", null);
        JsonObject adapters = ok(developer, "GET", "/admin/components", null);
        for (String reader : List.of(connections, partners)) {
            assertEquals(systems, ok(reader, "GET", "/admin/systems", null), "the same answer as a developer's");
            assertEquals(adapters, ok(reader, "GET", "/admin/components", null), "the same adapters as a developer's");
            for (String path : elsewhere) refused(403, "not-allowed", reader, "GET", path, null);
            refused(403, "not-allowed", reader, "POST", "/admin/deploy", new JsonObject());
        }
        assertEquals(systems, ok(operator, "GET", "/admin/systems", null));
    }

    @Test
    void aSaveThatCreatesASystemMayStateItsPartnerByKeyAndAConnectionsSaveMayNot() {
        String partners = changed("partners", person(root, "partners", "party-administrator"));
        created(partners, "/admin/config/parties/-/create", new JsonObject().put("name", "ACME"));
        JsonObject saved = ok(connections, "POST", "/admin/config/systems/people/-/save", new JsonObject().put("expect", emptyEtag("/admin/config/systems/people"))
                .put("name", "People").put("party", "acme").put("instanceName", "PEOPLE"));
        assertEquals(new JsonObject().put("key", "acme").put("name", "ACME"), saved.getJsonObject("party"));
        refused(400, "bad-request", connections, "POST", "/admin/config/systems/people/-/save", new JsonObject().put("expect", saved.getString("etag"))
                .put("party", "acme").put("removed", true));
        refused(400, "bad-request", connections, "POST", "/admin/config/systems/people/-/save", new JsonObject().put("expect", saved.getString("etag"))
                .put("party", 7).put("instanceName", "PEOPLE"));
        refused(400, "bad-request", connections, "POST", API + "/-/save", new JsonObject().put("expect", emptyEtag(API)).put("name", "Partner API")
                .put("party", "acme").put("adapter", "web").put("values", PLAIN));
    }

    @Test
    void aListNarrowsToTheDraftsThatWaitForTheirActivationAndRefusesAnotherNeed() {
        ok(connections, "POST", "/admin/config/systems/acme/-/save", new JsonObject().put("expect", emptyEtag("/admin/config/systems/acme"))
                .put("name", "ACME").put("instanceName", "ACME production"));
        JsonArray items = ok(developer, "GET", "/admin/config/systems?needs=activation", null).getJsonArray("items");
        assertEquals(new JsonObject().put("key", "acme").put("name", "ACME").putNull("description").putNull("party").putNull("instanceName").put("state", "missing").put("version", 0).put("draft", true)
                .put("nodesBehind", new JsonArray()), items.getJsonObject(0));
        assertEquals(0, ok(developer, "GET", "/admin/config/connections?needs=activation", null).getJsonArray("items").size());
        refused(400, "bad-request", developer, "GET", "/admin/config/connections?needs=everything", null);
        refused(400, "bad-request", developer, "GET", "/admin/config/connections?limit=0", null);
    }

    @Test
    void theSwitchOfMocksIsWrittenAndAMockedDraftIsRefusedWhileMocksAreNot() {
        String etag = emptyEtag(API);
        JsonObject saved = ok(connections, "POST", API + "/-/save", new JsonObject().put("expect", etag).put("name", "Partner API").put("adapter", "web")
                .put("values", new JsonObject().put("url", "https://plain.example/api").put("inbox", "/in"))
                .put("mock", new JsonObject().put("reply", "echo")));
        refused(409, "mocks-refused", connections, "POST", API + "/-/activate", new JsonObject().put("expect", saved.getString("etag")));
        refused(403, "not-allowed", developer, "POST", "/admin/config/-/mocks", new JsonObject().put("expect", false).put("allowed", true));
        JsonObject env = ok(connections, "POST", "/admin/config/-/mocks", new JsonObject().put("expect", false).put("allowed", true));
        assertEquals(true, env.getBoolean("mocksAllowed"));
        assertTrue(environment.current().mocksAllowed(), "the switch holds on this node when it is answered");
        refused(412, "changed", connections, "POST", "/admin/config/-/mocks", new JsonObject().put("expect", false).put("allowed", true));
        refused(400, "bad-request", connections, "POST", "/admin/config/-/mocks", new JsonObject().put("expect", "no").put("allowed", true));
    }

    @Test
    void anExportIsImportedBackThroughTheRoutesAroundAConsentAndAgainUnchanged() {
        String etag = emptyEtag(API);
        JsonObject saved = ok(connections, "POST", API + "/-/save", new JsonObject().put("expect", etag).put("name", "Partner API").put("adapter", "web").put("values", PARTNER));
        JsonObject consented = ok(secretAdmin, "POST", API + "/-/consent", new JsonObject().put("expect", saved.getString("etag"))
                .put("digest", saved.getJsonObject("draft").getJsonObject("consent").getString("digest")));
        ok(connections, "POST", API + "/-/activate", new JsonObject().put("expect", consented.getString("etag")));

        JsonObject export = ok(developer, "GET", "/admin/config/export?kind=connection&prefix=acme/", null);
        assertEquals(new JsonArray(), export.getJsonArray("refused"));
        JsonObject file = export.getJsonArray("files").getJsonObject(0);
        assertEquals("connection/acme/api.yaml", file.getString("path"));
        JsonObject scope = new JsonObject().put("kind", "connection");
        JsonArray moved = new JsonArray().add(file.copy().put("text", file.getString("text").replace("partner.example", "partner2.example")));
        JsonObject plan = ok(connections, "POST", "/admin/config/import?check=true", new JsonObject().put("scope", scope).put("files", moved));
        assertEquals("changed", plan.getJsonArray("objects").getJsonObject(0).getString("change"), plan.encode());
        assertEquals(new JsonArray(), plan.getJsonArray("problems"));
        refused(400, "bad-request", connections, "POST", "/admin/config/import", new JsonObject().put("scope", scope).put("files", moved));
        JsonObject written = ok(connections, "POST", "/admin/config/import", new JsonObject().put("scope", scope).put("files", moved)
                .put("expect", plan.getString("expect")).put("note", "moved to partner2"));
        assertEquals("changed", written.getJsonArray("objects").getJsonObject(0).getString("change"));
        refused(412, "changed", connections, "POST", "/admin/config/import", new JsonObject().put("scope", scope).put("files", moved)
                .put("expect", plan.getString("expect")));

        JsonObject draft = ok(connections, "GET", API, null);
        JsonObject needs = draft.getJsonObject("draft").getJsonObject("consent");
        assertNull(needs.getValue("given"), "a new server for its secrets waits for consent: " + draft);
        JsonObject again = ok(secretAdmin, "POST", API + "/-/consent", new JsonObject().put("expect", draft.getString("etag")).put("digest", needs.getString("digest")));
        JsonObject active = ok(connections, "POST", API + "/-/activate", new JsonObject().put("expect", again.getString("etag")));
        assertEquals("https://partner2.example/api", active.getJsonObject("inForce").getJsonObject("values").getString("url"));

        JsonArray files = ok(developer, "GET", "/admin/config/export", null).getJsonArray("files");
        JsonObject unchanged = ok(connections, "POST", "/admin/config/import?check=true", new JsonObject().put("scope", new JsonObject()).put("files", files));
        assertEquals("unchanged", unchanged.getJsonArray("objects").getJsonObject(0).getString("change"), unchanged.encode());
        assertEquals(true, unchanged.getJsonArray("objects").getJsonObject(0).getBoolean("inForce"));
        JsonObject none = ok(connections, "POST", "/admin/config/import", new JsonObject().put("scope", new JsonObject()).put("files", files)
                .put("expect", unchanged.getString("expect")));
        assertEquals(active.getString("etag"), none.getJsonArray("objects").getJsonObject(0).getString("etag"), "an unchanged file writes nothing");

        String partners = changed("partners", person(root, "partners", "party-administrator"));
        JsonObject notAllowed = refused(422, "problems", partners, "POST", "/admin/config/import?check=true",
                new JsonObject().put("scope", new JsonObject()).put("files", files));
        assertEquals("not-allowed", notAllowed.getJsonArray("problems").getJsonObject(0).getString("code"), notAllowed.encode());
        refused(403, "not-allowed", developer, "POST", "/admin/config/import?check=true", new JsonObject().put("scope", new JsonObject()).put("files", files));
        refused(400, "bad-request", developer, "GET", "/admin/config/export?kind=pipe", null);
        refused(400, "bad-request", connections, "POST", "/admin/config/import?check=maybe", new JsonObject().put("scope", new JsonObject()).put("files", files));
        refused(400, "bad-request", connections, "POST", "/admin/config/import?check=true", new JsonObject().put("scope", new JsonObject().put("kind", 1))
                .put("files", files));
        refused(400, "bad-request", connections, "POST", "/admin/config/import?check=true", new JsonObject().put("scope", new JsonObject())
                .put("files", new JsonArray().add(new JsonObject().put("path", "a.yaml"))));

        for (String text : seen) {
            assertFalse(text.contains(TOKEN_VALUE) || text.contains(PIN_VALUE), "no answer holds a secret's value: " + text);
        }
    }
}
