package dev.rail8.runtime.config;

import dev.rail8.api.Secret;
import dev.rail8.api.settings.Choice;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.runtime.secret.MemorySecretStores;
import dev.rail8.runtime.secret.SecretStore;
import dev.rail8.runtime.secret.StoreKey;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import java.util.TreeSet;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The contract of {@link ConfigStore}, for the store over Postgres and the one in memory. Two nodes stand for two nodes of an
 * installation: each its own fake clock and timer, its own seeded randomness, its own secret store and configuration store,
 * over one database. A tamper hook plays the database's writer. Every answer, refusal, history row, audit row and warning a
 * test sees is searched, after it, for each secret value it wrote.
 */
abstract class ConfigStoreContract {

    // ------------------------------------------------------------------------------------------------- the backing

    /** The started secret store of node {@code node} with the key variables {@code env}, over the test's database. */
    abstract SecretStore secretStore(String node, Map<String, String> env, FakeClock clock, FakeTimer timer);

    /** The configuration store of a node over the test's database, whose files and stored bodies are those of {@code files}. */
    abstract ConfigObjects configStore(SecretStore secrets, Function<String, Optional<ConfigObjects.Adapter>> adapters, Clock clock,
                                       RandomGenerator random, Consumer<String> warn, ConfigFiles files);

    /** Records a deployed flow's use of a connection, as a deploy writes it. */
    abstract void use(String flow, String step, String connection, String adapter, String direction, boolean address);

    /** Whether every audit row fails from now on. */
    abstract void auditFails(boolean fails);

    /** The audit rows of {@code action}, in order: each {@code {actor, subject, detail}}. */
    abstract List<JsonObject> audit(String action);

    /** Writes {@code body} as the body in force of {@code ref}, its binding as it was. */
    abstract void tamperBody(Ref ref, JsonObject body);

    /** Clears the binding of the body in force of {@code ref}: no key id, no tag. */
    abstract void unbind(Ref ref);

    /** Writes {@code draft} as the draft of {@code ref}, its id and consent as they were. */
    abstract void tamperDraft(Ref ref, JsonObject draft);

    /** Writes {@code body} as the body of the activation of version {@code version} of {@code ref} in its history. */
    abstract void tamperHistoryBody(Ref ref, int version, JsonObject body);

    /** The consent columns of {@code ref}: {@code consent}, {@code keyId} and {@code tag} in base64, {@code at}, {@code by}. */
    abstract JsonObject consentOf(Ref ref);

    /** Writes the consent columns {@code consent} of {@link #consentOf} onto {@code ref}. */
    abstract void putConsent(Ref ref, JsonObject consent);

    /** Writes the incarnation, the draft id and the activation of {@code from} onto {@code to}, as a writer of the database could. */
    abstract void copyIds(Ref from, Ref to);

    /** Deletes the row of {@code ref} and its history. */
    abstract void deleteRow(Ref ref);

    /** Flips a bit of the sealed value of the secret {@code name}, so that no node opens it. */
    abstract void tamperSecret(String name);

    /** The configuration's tables as they are now. */
    abstract Object snapshot();

    /** Sets the configuration's tables back to {@code snapshot}, as a restore of the database does. */
    abstract void setBack(Object snapshot);

    /**
     * Sets the configuration's objects and its head back to {@code snapshot} and keeps the history as it is, as a restore of
     * those tables alone does.
     */
    abstract void setBackKeepingHistory(Object snapshot);

    /** The number of history rows of {@code ref}. */
    abstract int historyRows(Ref ref);

    /** The epoch of node {@code node} in its row of {@code nodes}, which its secret store's start wrote. */
    abstract long epoch(String node);

    /** Lets the lease of node {@code node} lapse. */
    abstract void lapse(String node);

    /** Clears the tag of the version in force of {@code ref}, its key id as it was. */
    abstract void clearTag(Ref ref);

    /** Clears the tag of the activation of version {@code version} of {@code ref} in its history, its key id as it was. */
    abstract void clearTag(Ref ref, int version);

    /** Deletes the activation of version {@code version} of {@code ref} from its history. */
    abstract void removeVersion(Ref ref, int version);

    /** Writes {@code by} as the giver of the consent of {@code ref}. */
    abstract void consentBy(Ref ref, String by);

    /** Writes {@code revision} as the revision of {@code ref}, and {@code generation} as the generation of its version in force. */
    abstract void counters(Ref ref, long revision, long generation);

    /** Deletes every deployed flow's use of the connection {@code connection}. */
    abstract void unuse(String connection);

    /** The secrets the connection {@code ref} uses as the secret store holds them, each as its name and kinds, in name order. */
    abstract List<String> secretUses(Ref ref);

    /** Writes {@code text} as the stored text of the draft of {@code ref}, leaving its id and format. */
    abstract void storeDraft(Ref ref, String text);

    /** Writes {@code format} as the stored format of the draft of {@code ref}, leaving its text and id. */
    abstract void draftFormat(Ref ref, int format);

    /** Writes {@code text} as the stored text of the body in force of {@code ref}, leaving its format and binding. */
    abstract void storeBody(Ref ref, String text);

    /** Writes {@code text} as the stored text of the kept version {@code version} of {@code ref}, leaving its format and binding. */
    abstract void storeKeptBody(Ref ref, int version, String text);

    /** Writes {@code format} as the stored format of the body in force of {@code ref}, leaving its text and binding. */
    abstract void bodyFormat(Ref ref, int format);

    /** Writes {@code format} as the stored format of the kept version {@code version} of {@code ref}, leaving its text and binding. */
    abstract void keptFormat(Ref ref, int version, int format);

    /** The draft of {@code ref} as the store holds it: {@code {text, id, format}}, each null when no draft is stored. */
    abstract JsonObject storedDraft(Ref ref);

    /** Whether the store returns a stored text as it was written: false when it keeps one of two equal names or respells a number. */
    abstract boolean storesTextAsWritten();

    /** The body in force of {@code ref} as the store holds it: {@code {text, format}}, each null for SQL NULL. */
    abstract JsonObject storedBody(Ref ref);

    /** The kept version {@code version} of {@code ref} as the store holds it: {@code {text, format}}, each null for SQL NULL. */
    abstract JsonObject storedKeptBody(Ref ref, int version);

    /** Writes SQL NULL as both the body and the format of the kept version {@code version} of {@code ref}, leaving its binding. */
    abstract void dropKeptBody(Ref ref, int version);

    /** Copies the binding of version 1 of {@code ref}'s history onto its first history row of {@code change}, which holds none. */
    abstract void bindChange(Ref ref, String change);

    // ------------------------------------------------------------------------------------------------- nodes

    static final Instant START = Instant.parse("2026-11-26T10:00:00Z");
    static final byte[] K1 = filled(1);
    static final byte[] K2 = filled(2);

    static final dev.rail8.core.audit.Actor CONNECTIONS_WHO = new dev.rail8.core.audit.Actor("connections", OptionalLong.of(2), "session",
            Optional.empty(), "127.0.0.1");
    /** A connection administrator, who does not hold {@code config.consent}. */
    static final Actor CONNECTIONS = new Actor(CONNECTIONS_WHO, false);
    /** A secret administrator, who holds {@code config.consent}. */
    static final Actor SECRETS = new Actor(new dev.rail8.core.audit.Actor("secrets", OptionalLong.of(3), "session", Optional.empty(), "127.0.0.2"), true);
    /** A second secret administrator. */
    static final Actor SECRETS_TOO = new Actor(new dev.rail8.core.audit.Actor("secrets-too", OptionalLong.of(4), "token", Optional.of("ci"), "127.0.0.3"), true);
    /** One who holds both roles. */
    static final Actor BOTH = new Actor(new dev.rail8.core.audit.Actor("both", OptionalLong.of(5), "session", Optional.empty(), "127.0.0.4"), true);

    /** An http-like form: the url names the server, the inbox serves the in direction only. */
    static final Settings WEB_FORM = Settings.of(
            Field.text("url", "URL", "Where the partner is.").required().server(),
            Field.text("path", "Path", "Below the url."),
            Field.text("proxy", "Proxy", "Through which proxy."),
            Field.bool("verifyTls", "Verify TLS", "Whether the certificate is checked.").byDefault(true),
            Field.integer("timeoutMs", "Timeout (ms)", "How long.").byDefault(30_000),
            Field.secret("token", "Token", "The login."),
            Field.secret("pin", "Pinned certificate", "The partner's certificate."),
            Field.text("inbox", "Inbox", "Where the partner's messages arrive.").required().in(),
            Field.text("run", "Run", "A label of the partner's run, which the token covers like any other value."));
    static final ConfigObjects.Adapter WEB = new ConfigObjects.Adapter(new Forms(WEB_FORM, Settings.NONE,
            Map.of(Direction.IN, Forms.Reach.CONNECTION, Direction.OUT, Forms.Reach.CONNECTION)), Set.of("https"));

    /** An sftp-like form, out only: the host and port name the server, the password is credentials. */
    static final Settings SFTP_FORM = Settings.of(
            Field.text("host", "Host", "The server.").required().server().out(),
            Field.integer("port", "Port", "The server's port.").range(1, 65535).byDefault(22).server().out(),
            Field.secret("password", "Password", "The login.", Secret.Kind.CREDENTIALS).out(),
            Field.secret("hostKey", "Host key", "The server key's fingerprint.").out());
    static final ConfigObjects.Adapter SFTP = new ConfigObjects.Adapter(new Forms(SFTP_FORM, Settings.NONE,
            Map.of(Direction.OUT, Forms.Reach.CONNECTION)), Set.of());

    /** A client of TLS, out only: the host names the server, the key is a key pair. */
    static final Settings TLS_FORM = Settings.of(
            Field.text("host", "Host", "The server.").required().server().out(),
            Field.secret("key", "Client key", "The key the client proves itself with.", Secret.Kind.KEY_PAIR).out());
    static final ConfigObjects.Adapter TLS = new ConfigObjects.Adapter(new Forms(TLS_FORM, Settings.NONE,
            Map.of(Direction.OUT, Forms.Reach.CONNECTION)), Set.of());

    /** A form, out only, that declares its secret first, taking credentials before a value, and then the required host. */
    static final Settings LOGIN_FORM = Settings.of(
            Field.secret("login", "Login", "Who logs in.", Secret.Kind.CREDENTIALS, Secret.Kind.VALUE).out(),
            Field.text("host", "Host", "The server.").required().server().out());
    static final ConfigObjects.Adapter LOGIN = new ConfigObjects.Adapter(new Forms(LOGIN_FORM, Settings.NONE,
            Map.of(Direction.OUT, Forms.Reach.CONNECTION)), Set.of());

    /** A form, out only, whose count has a default the canonical form does not take: the largest long. */
    static final Settings COUNT_FORM = Settings.of(
            Field.text("host", "Host", "The server.").required().server().out(),
            Field.integer("count", "Count", "How many.").byDefault(Long.MAX_VALUE).out());
    static final ConfigObjects.Adapter COUNT = new ConfigObjects.Adapter(new Forms(COUNT_FORM, Settings.NONE,
            Map.of(Direction.OUT, Forms.Reach.CONNECTION)), Set.of());

    /** A form, out only, whose port names the server with no range of its own. */
    static final Settings NUMBER_FORM = Settings.of(
            Field.text("host", "Host", "The server.").required().server().out(),
            Field.integer("port", "Port", "The server's port.").server().out());
    static final ConfigObjects.Adapter NUMBER = new ConfigObjects.Adapter(new Forms(NUMBER_FORM, Settings.NONE,
            Map.of(Direction.OUT, Forms.Reach.CONNECTION)), Set.of());

    /** A form, out only, with a choice of mode and a target required when the mode is move. */
    static final Settings PICK_FORM = Settings.of(
            Field.text("host", "Host", "The server.").required().server().out(),
            Field.choice("mode", "Mode", "What happens after.", Choice.of("keep", "Keep"), Choice.of("move", "Move")).byDefault("keep").out(),
            Field.text("target", "Target", "Where it moves to.").required().visibleWhen("mode", "move").out());
    static final ConfigObjects.Adapter PICK = new ConfigObjects.Adapter(new Forms(PICK_FORM, Settings.NONE,
            Map.of(Direction.OUT, Forms.Reach.CONNECTION)), Set.of());

    static final Map<String, ConfigObjects.Adapter> ADAPTERS = Map.of("web", WEB, "sftp", SFTP, "tls", TLS, "login", LOGIN, "count", COUNT,
            "number", NUMBER, "pick", PICK);

    static final Ref API = Ref.connection("acme/api");
    static final Ref FILES = Ref.connection("acme/files");
    static final Ref ACME = Ref.system("acme");

    /** Every text a test saw, searched for each secret value. */
    final List<String> captured = new CopyOnWriteArrayList<>();
    /** Every secret value a test wrote. */
    final List<String> values = new CopyOnWriteArrayList<>();
    final List<Node> nodes = new ArrayList<>();

    /** One node: its clock, timer, randomness, secret store and configuration store. */
    final class Node {
        final String id;
        final FakeClock clock = FakeClock.at(START);
        final FakeTimer timer = new FakeTimer(clock);
        final Scripted random;
        final List<String> warnings = new CopyOnWriteArrayList<>();
        /** The kinds and formats of the files this node reads and writes. */
        ConfigFiles files = ConfigFiles.STANDARD;
        /** The adapters this node holds, by name. */
        Map<String, ConfigObjects.Adapter> adapters = ADAPTERS;
        SecretStore secrets;
        ConfigObjects store;
        StoredEnvironment env;

        Node(String id, long seed) {
            this.id = id;
            this.random = new Scripted(seed);
        }

        /** Moves the clock one tick of the secret store on and waits for its work, binding again among it. */
        void tick() {
            clock.advance(MemorySecretStores.TICK);
            await(MemorySecretStores.ticked(secrets));
        }
    }

    /** A seeded generator that first answers the longs given to {@link #script}, in their order. */
    static final class Scripted implements RandomGenerator {
        private final Random seeded;
        private final ArrayDeque<Long> next = new ArrayDeque<>();

        Scripted(long seed) {
            seeded = new Random(seed);
        }

        synchronized void script(long... values) {
            for (long v : values) next.add(v);
        }

        @Override
        public synchronized long nextLong() {
            Long v = next.poll();
            return v != null ? v : seeded.nextLong();
        }
    }

    Node node(String id, byte[] key, byte[] previous) {
        Node n = new Node(id, id.hashCode() * 7919L + nodes.size());
        start(n, key, previous);
        nodes.add(n);
        return n;
    }

    Node node(String id) {
        return node(id, K1, null);
    }

    /** A node whose files and stored bodies are those of {@code files}. */
    Node node(String id, ConfigFiles files) {
        Node n = new Node(id, id.hashCode() * 7919L + nodes.size());
        n.files = files;
        start(n, K1, null);
        nodes.add(n);
        return n;
    }

    /** A node that holds only the adapters {@code adapters}. */
    Node node(String id, Map<String, ConfigObjects.Adapter> adapters) {
        Node n = new Node(id, id.hashCode() * 7919L + nodes.size());
        n.adapters = adapters;
        start(n, K1, null);
        nodes.add(n);
        return n;
    }

    void start(Node n, byte[] key, byte[] previous) {
        Map<String, String> env = new HashMap<>();
        env.put(StoreKey.VARIABLE, Base64.getEncoder().encodeToString(key));
        if (previous != null) env.put(StoreKey.PREVIOUS, Base64.getEncoder().encodeToString(previous));
        n.secrets = secretStore(n.id, env, n.clock, n.timer);
        n.store = configStore(n.secrets, name -> Optional.ofNullable(n.adapters.get(name)), n.clock, n.random, text -> {
            n.warnings.add(text);
            captured.add(text);
        }, n.files);
    }

    /** Starts {@code n} again with {@code key} and {@code previous}, as a node restarted with new variables. */
    void restart(Node n, byte[] key, byte[] previous) {
        n.secrets.close();
        start(n, key, previous);
    }

    /** Starts the environment of {@code n} over its store: its first read and its report. */
    StoredEnvironment environment(Node n) {
        n.env = new StoredEnvironment("test", n.store, n.id, () -> epoch(n.id), n.clock, n.timer, text -> {
            n.warnings.add(text);
            captured.add(text);
        });
        n.env.start();
        return n.env;
    }

    /** Moves the clock of {@code n} one tick of its environment on and waits for the read it starts. */
    void envTick(Node n) {
        n.clock.advance(StoredEnvironment.TICK);
        await(n.env.ticked());
    }

    /** What {@code n}'s read of {@code ref} says of whether node {@code node} holds it. */
    String holdsOf(Node n, Ref ref, String node) {
        for (Object o : read(n, ref).json().getJsonArray("nodes")) {
            JsonObject j = (JsonObject) o;
            if (j.getString("node").equals(node)) return j.getString("holds");
        }
        throw new AssertionError(node + " is not a live node");
    }

    /** The version of the connection {@code ref} in {@code env}'s snapshot. */
    static long versionIn(StoredEnvironment env, Ref ref) {
        return env.current().connection(ref.key()).orElseThrow(() -> new AssertionError(ref + " is not in the snapshot")).version();
    }

    static long activationOf(ConfigStore.ObjectView view) {
        return Long.parseLong(view.json().getString("activation"));
    }

    @AfterEach
    void noSecretValueIsInAnyText() {
        for (Node n : nodes) {
            if (n.env != null) n.env.close();
            n.secrets.close();
        }
        for (String value : values) {
            for (String text : captured) assertFalse(text.contains(value), "a captured text holds the value of a secret: " + text);
        }
    }

    // ------------------------------------------------------------------------------------------------- calls

    static <T> T await(Future<T> f) {
        try {
            return f.await(20, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("the call failed: " + e, e);
        }
    }

    void secret(Node n, String name, String value) {
        values.add(value);
        await(n.secrets.create(MemorySecretStores.ADMIN, new JsonObject().put("name", name).put("kind", "value").put("value", value)));
    }

    void credentials(Node n, String name, String user, String password) {
        values.add(password);
        await(n.secrets.create(MemorySecretStores.ADMIN, new JsonObject().put("name", name).put("kind", "credentials").put("user", user)
                .put("password", password)));
    }

    /** {@code view}, captured, after checking that its {@code etag} is the digest of the answer beside it. */
    ConfigStore.ObjectView seen(ConfigStore.ObjectView view) {
        captured.add(view.json().encode());
        assertEquals(Answers.etag(view.json()), view.etag(), "the etag is the digest of its answer: " + view.json().encode());
        return view;
    }

    ConfigStore.ObjectView read(Node n, Ref ref) {
        return seen(n.store.read(ref));
    }

    /** The etag of {@code ref} as {@code n} reads it, that of a key no row holds included. */
    String etag(Node n, Ref ref) {
        try {
            return n.store.read(ref).etag();
        } catch (ConfigRefusal notFound) {
            return notFound.object().orElseThrow().etag();
        }
    }

    ConfigStore.ObjectView write(Node n, Actor actor, Ref ref, Change change) {
        return seen(n.store.write(actor, ref, creating(n, ref, change)));
    }

    /** {@code change}, stating the name {@link #nameOf} gives when it is a save that creates its object and states none. */
    Change creating(Node n, Ref ref, Change change) {
        boolean unnamed = change instanceof Change.Save s && s.name().isEmpty() || change instanceof Change.SaveSystem t && t.name().isEmpty();
        if (!unnamed || answer(n, ref).json().getValue("name") != null) return change;
        return switch (change) {
            case Change.Save s when s.name().isEmpty() -> new Change.Save(s.expect(), s.adapter(), s.values(), s.mock(), Optional.of(nameOf(ref)));
            case Change.SaveSystem s when s.name().isEmpty() -> new Change.SaveSystem(s.expect(), s.instanceName(), Optional.of(nameOf(ref)));
            default -> change;
        };
    }

    /** The name the suite gives the object {@code ref} when it creates it. */
    static String nameOf(Ref ref) {
        return "Name of " + ref.key();
    }

    ConfigStore.ObjectView save(Node n, Ref ref, String adapter, Map<String, Object> values) {
        return write(n, CONNECTIONS, ref, new Change.Save(etag(n, ref), adapter, values, Optional.empty()));
    }

    ConfigStore.ObjectView save(Node n, Ref ref, Map<String, Object> values) {
        return save(n, ref, "web", values);
    }

    ConfigStore.ObjectView activate(Node n, Actor actor, Ref ref) {
        return write(n, actor, ref, new Change.Activate(etag(n, ref), Optional.empty(), Optional.empty()));
    }

    ConfigStore.ObjectView activate(Node n, Ref ref) {
        return activate(n, CONNECTIONS, ref);
    }

    ConfigStore.ObjectView consent(Node n, Actor actor, Ref ref) {
        String digest = read(n, ref).json().getJsonObject("draft").getJsonObject("consent").getString("digest");
        return write(n, actor, ref, new Change.Consent(etag(n, ref), Optional.of(digest)));
    }

    /** Saves {@code values}, consents when the draft needs it and activates. */
    ConfigStore.ObjectView inForce(Node n, Ref ref, Map<String, Object> values) {
        ConfigStore.ObjectView saved = save(n, ref, values);
        if (saved.json().getJsonObject("draft") != null && saved.json().getJsonObject("draft").getValue("consent") != null) consent(n, SECRETS, ref);
        return activate(n, ref);
    }

    /**
     * Puts {@code body}, which no activation writes, such as a mocked connection's, in force of the connection {@code ref}:
     * {@code n} activates a plain draft, and the evaluation after the activation's writes stores {@code body} in its place, in
     * the activation's transaction, bound as an activation binds.
     */
    void inForceBound(Node n, Ref ref, JsonObject body) {
        save(n, ref, with(PLAIN, "path", "/bound"));
        AtomicBoolean done = new AtomicBoolean();
        n.store.evaluated((tx, view) -> {
            ConfigRows.ObjectRow r = tx.row(ref, true).orElseThrow().copy();
            if (r.draft != null || r.version == 0 || done.getAndSet(true)) return;
            r.body = Jcs.write(body);
            SecretStore.Binding binding;
            try {
                binding = n.secrets.binder(tx.connection()).await()
                        .bind(Jcs.bytes(ConfigObjects.bodyArray(ref, r.incarnation, r.version, r.activation, r.format, body)));
            } catch (dev.rail8.runtime.secret.SecretRefused refused) {
                throw new AssertionError("the node binds under its own key", refused);
            }
            r.keyId = binding.keyId();
            r.tag = binding.tag();
            tx.put(r);
        });
        try {
            activate(n, ref);
        } finally {
            n.store.evaluated((tx, view) -> { });
        }
        assertTrue(done.get(), "the activation evaluated its row after its writes");
        assertEquals("ok", read(n, ref).json().getJsonObject("inForce").getString("binding"), "the body put in force is bound");
    }

    /** The refusal of {@code call}, captured: no etag in its values, and the etag of the object it answers is that object's digest. */
    ConfigRefusal refused(Executable call) {
        ConfigRefusal r = assertThrows(ConfigRefusal.class, call);
        captured.add(r.getMessage());
        captured.add(r.body().encode());
        assertFalse(r.values().containsKey("etag"), "a refusal's values hold no etag: " + r.body().encode());
        r.object().ifPresent(this::seen);
        return r;
    }

    void refused(int status, String code, Executable call) {
        ConfigRefusal r = refused(call);
        assertEquals(code, r.code(), r.getMessage());
        assertEquals(status, r.status(), r.getMessage());
    }

    List<JsonObject> history(Node n, Ref ref) {
        List<JsonObject> rows = new ArrayList<>();
        for (ConfigStore.HistoryRow h : n.store.history(ref, OptionalLong.empty(), ConfigStore.MAX_PAGE).items()) {
            captured.add(h.json().encode());
            rows.add(h.json());
        }
        return rows;
    }

    /** The audit rows of every action a verb that states an etag writes, in that order of actions. */
    List<JsonObject> audited() {
        List<JsonObject> rows = new ArrayList<>();
        for (String action : List.of("config.activate", "config.consent")) rows.addAll(audited(action));
        return rows;
    }

    List<JsonObject> audited(String action) {
        List<JsonObject> rows = audit(action);
        rows.forEach(r -> captured.add(r.encode()));
        return rows;
    }

    static Map<String, Object> values(Object... pairs) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) m.put((String) pairs[i], pairs[i + 1]);
        return m;
    }

    /** {@code base} with {@code key} set to {@code value}, or removed when it is null. */
    static Map<String, Object> with(Map<String, Object> base, Object... pairs) {
        Map<String, Object> m = new LinkedHashMap<>(base);
        for (int i = 0; i < pairs.length; i += 2) {
            if (pairs[i + 1] == null) m.remove((String) pairs[i]);
            else m.put((String) pairs[i], pairs[i + 1]);
        }
        return m;
    }

    /** A partner over https with a token and a pinned certificate, complete for both directions. */
    static final Map<String, Object> PARTNER = values("url", "https://partner.example/api", "token", "secret://partner.token",
            "pin", "secret://partner.pin", "inbox", "/in");
    /** A partner with no secret, complete for both directions. */
    static final Map<String, Object> PLAIN = values("url", "https://plain.example/api", "inbox", "/in");

    void partnerSecrets(Node n) {
        secret(n, "partner.token", "the-token-value");
        secret(n, "partner.pin", "the-pin-value");
    }

    static JsonObject body(Map<String, Object> values) {
        return new JsonObject().put("adapter", "web").put("values", new JsonObject(new LinkedHashMap<>(values)));
    }

    static ConfigStore.Held holding(ConfigStore.State state) {
        Map<Ref, ConfigStore.Holding> objects = new HashMap<>();
        for (ConfigStore.InForce f : state.changed()) objects.put(f.ref(), new ConfigStore.Holding(f.activation(), f.stopped()));
        return new ConfigStore.Held(state.generation(), state.stamp(), objects);
    }

    static byte[] filled(int b) {
        byte[] key = new byte[32];
        java.util.Arrays.fill(key, (byte) b);
        return key;
    }

    // ------------------------------------------------------------------------------------------------- reads

    @Test
    void aKeyNoRowHoldsIsNotFoundWithTheEtagOfNoRowAndAUsedKeyIsAnEmptyObject() {
        Node a = node("a");
        ConfigRefusal r = refused(() -> a.store.read(API));
        assertEquals(404, r.status());
        assertEquals("not-found", r.code());
        String none = r.object().orElseThrow().etag();
        assertNotNull(none);
        use("orders/send", "partner", API.key(), "web", "out", false);
        ConfigStore.ObjectView view = read(a, API);
        assertNotEquals(none, view.etag(), "the answer says a flow uses the key, so its etag is another");
        assertEquals("web", view.json().getString("deployedAdapter"), "the adapter the use names");
        assertEquals(0, view.json().getInteger("version"));
        assertNull(view.json().getValue("inForce"));
        assertEquals(0, read(a, ACME).json().getInteger("version"), "a system one of whose connections is used is an empty object");
        assertEquals(404, refused(() -> a.store.read(Ref.connection("acme/other"))).status(), "a sibling no use names is not found");
        assertEquals(404, refused(() -> a.store.read(Ref.system("globex"))).status(), "a system no use names is not found");
    }

    @Test
    void aSavedAndActivatedConnectionIsInForceBoundAndInTheHistoryAndAudit() {
        Node a = node("a");
        ConfigStore.ObjectView saved = save(a, API, PLAIN);
        assertEquals(0, saved.json().getInteger("version"));
        assertNotNull(saved.json().getJsonObject("draft"));
        assertNull(saved.json().getJsonObject("draft").getValue("consent"), "it sends no secret");
        ConfigStore.ObjectView active = activate(a, API);
        JsonObject inForce = active.json().getJsonObject("inForce");
        assertEquals(1, inForce.getInteger("version"));
        assertEquals("web", inForce.getString("adapter"));
        assertEquals(body(PLAIN).getJsonObject("values"), inForce.getJsonObject("values"));
        assertEquals("ok", inForce.getString("binding"));
        assertEquals(16, inForce.getString("keyId").length(), "the key id in hex");
        assertEquals("connections", inForce.getString("activatedBy"));
        assertNull(active.json().getValue("draft"));
        assertNotNull(active.json().getString("activation"));
        List<String> changes = history(a, API).stream().map(h -> h.getString("change")).toList();
        assertEquals(List.of("activate", "save"), changes, "newest first");
        JsonObject audit = audited("config.activate").getFirst();
        assertEquals("connections", audit.getString("actor"));
        assertEquals("config/connection/acme/api", audit.getString("subject"));
        assertEquals(1, audit.getJsonObject("detail").getInteger("version"));
        assertTrue(audit.getJsonObject("detail").getJsonArray("changed").contains("values.url"));
    }

    @Test
    void aNodeSeesAChangeInForceInItsStateAndHoldsTheStoreOnceItTookIt() {
        Node a = node("a");
        Node b = node("b");
        ConfigStore.State empty = b.store.state(ConfigStore.Held.nothing());
        assertTrue(empty.changed().isEmpty());
        ConfigStore.Held held = holding(empty);
        assertTrue(b.store.state(held).current());
        ConfigStore.ObjectView active = inForce(a, API, PLAIN);
        ConfigStore.State state = b.store.state(held);
        assertFalse(state.current(), "a node one change behind does not hold the store");
        assertEquals(List.of(API), state.changed().stream().map(ConfigStore.InForce::ref).toList());
        assertEquals(Long.parseLong(active.json().getString("activation")), state.changed().getFirst().activation());
        assertEquals(body(PLAIN), state.changed().getFirst().body());
        assertTrue(b.store.state(holding(state)).current());
        assertTrue(state.generation() > empty.generation());
    }

    @Test
    void aListPagesByKeyAndFiltersTheDraftsThatWaitForConsentOrForTheirActivation() {
        Node a = node("a");
        partnerSecrets(a);
        save(a, Ref.connection("acme/a"), PLAIN);
        save(a, Ref.connection("acme/b"), PARTNER);
        save(a, Ref.connection("acme/c"), PLAIN);
        save(a, Ref.connection("other/d"), PLAIN);
        ConfigStore.Page<ConfigStore.ObjectView> first = a.store.list(new ConfigStore.Query(Ref.Kind.CONNECTION, Optional.of("acme/"),
                Optional.empty(), 2, Optional.empty()));
        assertEquals(List.of("acme/a", "acme/b"), first.items().stream().map(v -> v.json().getString("key")).toList());
        assertEquals(Optional.of("acme/b"), first.next());
        ConfigStore.Page<ConfigStore.ObjectView> second = a.store.list(new ConfigStore.Query(Ref.Kind.CONNECTION, Optional.of("acme/"),
                first.next(), 2, Optional.empty()));
        assertEquals(List.of("acme/c"), second.items().stream().map(v -> v.json().getString("key")).toList());
        assertEquals(Optional.empty(), second.next());
        ConfigStore.Page<ConfigStore.ObjectView> waiting = a.store.list(new ConfigStore.Query(Ref.Kind.CONNECTION, Optional.empty(),
                Optional.empty(), 10, Optional.of(ConfigStore.Needs.CONSENT)));
        assertEquals(List.of("acme/b"), waiting.items().stream().map(v -> v.json().getString("key")).toList());
        consent(a, SECRETS, Ref.connection("acme/b"));
        assertTrue(a.store.list(new ConfigStore.Query(Ref.Kind.CONNECTION, Optional.empty(), Optional.empty(), 10,
                Optional.of(ConfigStore.Needs.CONSENT))).items().isEmpty());
        activate(a, Ref.connection("acme/a"));
        assertEquals(List.of("acme/b", "acme/c", "other/d"), a.store.list(new ConfigStore.Query(Ref.Kind.CONNECTION, Optional.empty(),
                Optional.empty(), 10, Optional.of(ConfigStore.Needs.ACTIVATION))).items().stream().map(v -> v.json().getString("key")).toList());
        refused(400, "bad-request", () -> a.store.list(new ConfigStore.Query(Ref.Kind.CONNECTION, Optional.empty(), Optional.empty(), 0,
                Optional.empty())));
        refused(400, "bad-request", () -> a.store.list(new ConfigStore.Query(Ref.Kind.CONNECTION, Optional.empty(), Optional.empty(),
                ConfigStore.MAX_PAGE + 1, Optional.empty())));
    }

    // ------------------------------------------------------------------------------------------------- expect

    @Test
    void aSaveOverAnotherNodesSaveIsChangedAndAnswersTheObjectAsItIsNow() {
        Node a = node("a");
        Node b = node("b");
        save(a, API, PLAIN);
        String read = etag(b, API);
        save(a, API, with(PLAIN, "path", "/v2"));
        ConfigRefusal r = refused(() -> b.store.write(CONNECTIONS, API, new Change.Save(read, "web", PLAIN, Optional.empty())));
        assertEquals(412, r.status());
        assertEquals("changed", r.code());
        assertEquals(etag(a, API), r.object().orElseThrow().etag());
        assertEquals("/v2", r.object().orElseThrow().json().getJsonObject("draft").getJsonObject("values").getString("path"));
    }

    @Test
    void everyVerbStatesTheEtagItReadAndAWrongOneIsChanged() {
        Node a = node("a");
        partnerSecrets(a);
        save(a, API, PARTNER);
        String old = etag(a, API);
        save(a, API, with(PARTNER, "path", "/v2"));
        refused(412, "changed", () -> a.store.write(CONNECTIONS, API, new Change.Discard(old)));
        refused(412, "changed", () -> a.store.write(SECRETS, API, new Change.Consent(old, Optional.of("00"))));
        refused(412, "changed", () -> a.store.write(BOTH, API, new Change.Activate(old, Optional.empty(), Optional.empty())));
        refused(412, "changed", () -> a.store.write(CONNECTIONS, API, new Change.Remove(old)));
        refused(400, "bad-request", () -> a.store.write(CONNECTIONS, API, new Change.Save(null, "web", PLAIN, Optional.empty())));
        refused(400, "bad-request", () -> a.store.write(CONNECTIONS, API, new Change.Discard(null)));
        refused(400, "bad-request", () -> a.store.write(CONNECTIONS, ACME, new Change.Save(etag(a, ACME), "web", PLAIN, Optional.empty())));
        refused(400, "bad-request", () -> a.store.write(CONNECTIONS, API, new Change.SaveSystem(etag(a, API), "Acme")));
        refused(400, "bad-request", () -> a.store.write(CONNECTIONS, ACME, new Change.Stop("1.0")));
        assertEquals("/v2", read(a, API).json().getJsonObject("draft").getJsonObject("values").getString("path"),
                "no refused write changed the object");
    }

    // ------------------------------------------------------------------------------------------------- the token

    /** A verb that states the etag its author read. */
    enum Verb { SAVE, REMOVE, GO_BACK, DISCARD, CONSENT, WITHDRAW, ACTIVATE, NAME }

    /**
     * What the suite writes of one kind: its object, the body of a first version put in force, a draft, another draft that sends
     * the same pairs, the verbs of the kind that state an etag, the stored drafts a save would not write, and the file of the
     * draft.
     */
    record Fixture(Ref ref, JsonObject first, JsonObject draft, JsonObject other, List<Verb> verbs, List<Stored> refused, ConfigStore.File file) { }

    /** A text no answer, refusal, dry run or history row may hold: the value or the name of a member of a refused draft. */
    static final String MARKER = "zq-marker-7731";

    /**
     * A stored draft a save would not write: its stored text, or null for the fixture's draft as it is stored; its stored format,
     * or null for the one the node writes; whether the store must keep its text as written for it to stay what it is; and the
     * refusal its reading answers, {@code "<status> <code> <field>"}.
     */
    record Stored(String name, String text, Integer format, boolean asWritten, String refusal) {
        static Stored of(String name, String text, String refusal) {
            return new Stored(name, text, null, false, refusal);
        }
    }

    static Fixture fixture(Ref.Kind kind) {
        return switch (kind) {
            case CONNECTION -> {
                JsonObject draft = body(with(PARTNER, "path", "/v1"));
                Map<String, Object> many = new LinkedHashMap<>(PARTNER);
                for (int i = 0; many.size() <= ConfigObjects.MAX_FIELDS; i++) many.put(MARKER + i, "x");
                List<Stored> refused = new ArrayList<>(List.of(
                        Stored.of("a secret field that names no secret", text(body(with(PARTNER, "path", "/v1", "token", MARKER))), "422 invalid values.token"),
                        Stored.of("a field the adapter does not have", text(body(with(PARTNER, "path", "/v1", MARKER, MARKER))), "422 invalid draft"),
                        Stored.of("a body over the size limit", text(body(with(PARTNER, "path", MARKER + "x".repeat(70_000)))), "413 too-large draft"),
                        Stored.of("too many fields", text(body(many)), "413 too-large draft"),
                        Stored.of("an adapter the node does not hold", text(draft.copy().put("adapter", "gopher")), "422 invalid adapter"),
                        Stored.of("a reserved secret", text(body(with(PARTNER, "path", "/v1", "token", "secret://rail8." + MARKER))), "422 reserved values.token"),
                        Stored.of("a null value", text(draft).replace("\"path\":\"/v1\"", "\"path\":null"), "422 invalid draft")));
                refused.addAll(everyKind(text(draft)));
                yield new Fixture(API, body(PLAIN), draft, body(with(PARTNER, "path", "/v2")),
                        List.of(Verb.SAVE, Verb.REMOVE, Verb.GO_BACK, Verb.DISCARD, Verb.CONSENT, Verb.WITHDRAW, Verb.ACTIVATE, Verb.NAME), List.copyOf(refused),
                        file(API, "adapter: web\nvalues:\n  url: https://partner.example/api\n  token: secret://partner.token\n"
                                + "  pin: secret://partner.pin\n  inbox: /in\n  path: /v1\n"));
            }
            case SYSTEM -> {
                JsonObject draft = instanceName("ACME production");
                List<Stored> refused = new ArrayList<>(List.of(
                        Stored.of("a blank instance name", text(instanceName(" ")), "422 invalid instanceName"),
                        Stored.of("an instance name too long", text(instanceName(MARKER + "x".repeat(ConfigObjects.MAX_INSTANCE_NAME + 1 - MARKER.length()))),
                                "422 invalid instanceName"),
                        Stored.of("a control character", text(instanceName(MARKER + "\u0007")), "422 invalid instanceName"),
                        Stored.of("a null value", "{\"instanceName\":null}", "400 bad-request draft")));
                refused.addAll(everyKind(text(draft)));
                yield new Fixture(ACME, instanceName("ACME"), draft, instanceName("ACME test"),
                        List.of(Verb.SAVE, Verb.REMOVE, Verb.GO_BACK, Verb.DISCARD, Verb.ACTIVATE, Verb.NAME), List.copyOf(refused),
                        new ConfigStore.File("system/acme.yaml", "schemaVersion: 2\nkind: environment.system\nkey: acme\nname: Name of acme\n"
                                + "instanceName: ACME production\n"));
            }
            case PARTY -> throw new IllegalArgumentException("a partner has no draft");
        };
    }

    /** The stored drafts of either kind a save would not write, made from {@code draft}, the text of a draft a save writes. */
    static List<Stored> everyKind(String draft) {
        String first = draft.substring(1, draft.indexOf(',') > 0 ? draft.indexOf(',') : draft.length() - 1);
        return List.of(
                new Stored("format 0", null, 0, false, "422 invalid draft"),
                new Stored("a format newer than the node writes", null, 3, false, "422 invalid draft"),
                Stored.of("a fraction", member(draft, "\"" + MARKER + "\":7.5"), "422 invalid draft"),
                new Stored("a member twice", "{" + first + "," + draft.substring(1), null, true, "422 invalid draft"),
                Stored.of("another member", member(draft, "\"" + MARKER + "\":\"" + MARKER + "\""), "422 invalid draft"),
                Stored.of("a removal with more", "{\"removed\":true,\"" + MARKER + "\":true}", "400 bad-request draft"));
    }

    /** The canonical JSON of {@code body}, as a save stores it. */
    static String text(JsonObject body) {
        return Jcs.write(body);
    }

    /** {@code text}, the text of an object, with {@code member} as its first member. */
    static String member(String text, String member) {
        return "{" + member + (text.equals("{}") ? "" : ",") + text.substring(1);
    }

    static JsonObject instanceName(String name) {
        return new JsonObject().put("instanceName", name);
    }

    /** A save of {@code body}, of the kind of {@code ref}. */
    static Change saveOf(Ref ref, String expect, JsonObject body) {
        return switch (ref.kind()) {
            case CONNECTION -> new Change.Save(expect, body.getString("adapter"), body.getJsonObject("values").getMap(), Optional.empty());
            case SYSTEM -> new Change.SaveSystem(expect, body.getString("instanceName"));
            case PARTY -> throw new IllegalArgumentException("a partner is not saved");
        };
    }

    /**
     * {@code verb} of {@code ref} stating {@code expect}: a save of {@code body}, going back to {@code version}, a consent to
     * {@code digest}, a withdrawal of the consent.
     */
    static Change change(Ref ref, Verb verb, String expect, JsonObject body, int version, String digest) {
        return switch (verb) {
            case SAVE -> saveOf(ref, expect, body);
            case REMOVE -> new Change.Remove(expect);
            case GO_BACK -> new Change.GoBack(expect, version);
            case DISCARD -> new Change.Discard(expect);
            case CONSENT -> new Change.Consent(expect, Optional.of(digest == null ? "00" : digest));
            case WITHDRAW -> new Change.Consent(expect, Optional.empty());
            case ACTIVATE -> new Change.Activate(expect, Optional.empty(), Optional.empty());
            case NAME -> new Change.Name(expect, Optional.of("Renamed"), Optional.empty(), Optional.empty());
        };
    }

    /** Puts the fixture's first version in force as version 1, by one who holds both roles, and saves its draft. */
    void prepare(Node n, Fixture f) {
        partnerSecrets(n);
        write(n, BOTH, f.ref(), saveOf(f.ref(), etag(n, f.ref()), f.first()));
        write(n, BOTH, f.ref(), new Change.Activate(etag(n, f.ref()), Optional.empty(), Optional.empty()));
        write(n, BOTH, f.ref(), saveOf(f.ref(), etag(n, f.ref()), f.draft()));
    }

    /** The digest of the consent the draft of {@code answer} needs, null when it needs none. */
    static String consentDigest(JsonObject answer) {
        JsonObject draft = answer.getJsonObject("draft");
        JsonObject consent = draft == null ? null : draft.getJsonObject("consent");
        return consent == null ? null : consent.getString("digest");
    }

    /** What an answer shows of a body: a connection's adapter and values, or a system's instance name. */
    static JsonObject shown(JsonObject body) {
        return body.containsKey("instanceName") ? instanceName(body.getString("instanceName"))
                : new JsonObject().put("adapter", body.getString("adapter")).put("values", body.getJsonObject("values"));
    }

    long revision(Node n, Ref ref) {
        return Long.parseLong(read(n, ref).json().getString("revision"));
    }

    @Test
    @Tag("1.1") @Tag("R1.4") @Tag("R1.14") @Tag("R3.9") @Tag("R4.12") @Tag("R4.15")
    void theTokenIsTheDigestOfTheAnswerBesideItAndOnlyAnObjectCarriesOne() {
        Node a = node("a");
        partnerSecrets(a);
        ConfigRefusal notFound = refused(() -> a.store.read(API));
        assertEquals(404, notFound.status());
        assertTrue(notFound.object().isPresent(), "a read's 404 answers the object");
        String slow = save(a, API, with(PARTNER, "run", "slow")).etag();
        tamperDraft(API, body(with(PARTNER, "run", "fast")));
        assertNotEquals(slow, read(a, API).etag(), "a field of the draft named run is covered");
        consent(a, SECRETS, API);
        activate(a, CONNECTIONS, API);
        write(a, CONNECTIONS, API, new Change.Stop(read(a, API).run()));
        write(a, CONNECTIONS, API, new Change.Start(read(a, API).run()));
        save(a, API, PLAIN);
        write(a, CONNECTIONS, API, new Change.GoBack(etag(a, API), 1));
        write(a, CONNECTIONS, API, new Change.Remove(etag(a, API)));
        write(a, CONNECTIONS, API, new Change.Discard(etag(a, API)));
        refused(412, "changed", () -> a.store.write(CONNECTIONS, API, new Change.Discard(slow)));
        for (ConfigStore.ObjectView item : a.store.list(new ConfigStore.Query(Ref.Kind.CONNECTION, Optional.empty(), Optional.empty(), 10,
                Optional.empty())).items()) {
            seen(item);
        }

        ConfigRefusal removeNone = refused(() -> a.store.write(CONNECTIONS, FILES, new Change.Remove(etag(a, FILES))));
        assertEquals(404, removeNone.status());
        assertEquals(Optional.empty(), removeNone.object(), "the 404 of a write carries no object");
        ConfigRefusal backToNone = refused(() -> a.store.write(CONNECTIONS, API, new Change.GoBack(etag(a, API), 9)));
        assertEquals(404, backToNone.status());
        assertEquals(Optional.empty(), backToNone.object(), "the 404 of a write carries no object");
    }

    @ParameterizedTest
    @EnumSource(value = Ref.Kind.class, names = {"CONNECTION", "SYSTEM"})
    @Tag("1.2") @Tag("R1.4") @Tag("5.4") @Tag("R1.13") @Tag("R3.11")
    void aDraftChangedBetweenTheReadAndTheWriteIsChangedForEveryVerbAndGoesInForceOnceReadAgain(Ref.Kind kind) {
        Node a = node("a");
        Fixture f = fixture(kind);
        assertTrue(f.verbs().stream().map(Verb::name).toList().containsAll(activating(f)), "every verb that activates is run: " + activating(f));
        prepare(a, f);
        JsonObject first = read(a, f.ref()).json();
        String stale = first.getString("etag");
        tamperDraft(f.ref(), f.other());
        for (Verb verb : f.verbs()) {
            ConfigRefusal r = refused(() -> a.store.write(BOTH, f.ref(), change(f.ref(), verb, stale, f.draft(), 1, consentDigest(first))));
            assertEquals(412, r.status(), verb + ": " + r.getMessage());
            assertEquals("changed", r.code(), verb.name());
            assertEquals(read(a, f.ref()).json(), r.object().orElseThrow().json(), verb + " answers the object as it is now");
        }
        ConfigStore.ObjectView active = write(a, BOTH, f.ref(), new Change.Activate(etag(a, f.ref()), Optional.empty(), Optional.empty()));
        assertEquals(shown(f.other()), shown(active.json().getJsonObject("inForce")), "the changed draft is in force");
    }

    /** One change, made alone, of what an answer shows. */
    enum Stale { VALUE, ORDER, SECRET, GIVER, TAG_IN_FORCE, KEPT_TAG, KEPT_ROW, USES, ADAPTER, FORMAT, REFUSED }

    /** A draft that names a secret not set yet and lists two allowed hosts. */
    static final Map<String, Object> WAITING = with(PARTNER, "pin", "secret://partner.later", "path", "/d", "allowedHosts",
            List.of("a.example", "b.example"));

    /** What {@code verb} answers once stated with the etag read after {@code change}: empty when it goes through, else its status and code. */
    static Optional<String> after(Stale change, Verb verb) {
        Optional<String> adapterDiffers = change == Stale.ADAPTER ? Optional.of("409 adapter-differs") : Optional.empty();
        boolean refused = change == Stale.FORMAT || change == Stale.REFUSED;
        return switch (verb) {
            case SAVE, GO_BACK -> adapterDiffers;
            case REMOVE, DISCARD, WITHDRAW, NAME -> Optional.empty();
            case CONSENT -> refused ? Optional.of("422 invalid") : Optional.empty();
            case ACTIVATE -> switch (change) {
                case SECRET -> Optional.empty();
                case ADAPTER -> adapterDiffers;
                case FORMAT, REFUSED -> Optional.of("422 invalid");
                case VALUE, ORDER, GIVER, TAG_IN_FORCE, KEPT_TAG, KEPT_ROW, USES -> Optional.of("422 incomplete");
            };
        };
    }

    @ParameterizedTest
    @EnumSource(Stale.class)
    @Tag("1.3") @Tag("R1.6") @Tag("R3.4") @Tag("R3.5") @Tag("R4.1") @Tag("R4.13") @Tag("4.2") @Tag("R1.4") @Tag("R2.16")
    void whatTheAnswerShowsChangedAloneMakesTheTokenStaleForEveryVerb(Stale change) {
        Node a = node("a");
        partnerSecrets(a);
        save(a, API, PARTNER);
        activate(a, BOTH, API);
        inForce(a, API, PLAIN);
        save(a, API, WAITING);
        consent(a, SECRETS, API);
        String first = etag(a, API);
        switch (change) {
            case VALUE -> tamperDraft(API, body(with(WAITING, "path", "/x")));
            case ORDER -> tamperDraft(API, body(with(WAITING, "allowedHosts", List.of("b.example", "a.example"))));
            case SECRET -> secret(a, "partner.later", "the-later-value");
            case GIVER -> consentBy(API, "secrets-too");
            case TAG_IN_FORCE -> clearTag(API);
            case KEPT_TAG -> clearTag(API, 1);
            case KEPT_ROW -> removeVersion(API, 1);
            case USES -> use("orders/send", "partner", API.key(), "web", "out", true);
            case ADAPTER -> use("billing/pull", "files", API.key(), "sftp", "out", false);
            case FORMAT -> draftFormat(API, 3);
            case REFUSED -> storeDraft(API, text(body(with(WAITING, "token", "partner.token"))));
        }
        Object changed = snapshot();
        for (Verb verb : fixture(Ref.Kind.CONNECTION).verbs()) {
            setBack(changed);
            JsonObject now = read(a, API).json();
            assertNotEquals(first, now.getString("etag"), change.name());
            List<JsonObject> history = history(a, API);
            List<JsonObject> audit = audited();
            List<String> uses = secretUses(API);
            ConfigRefusal r = refused(() -> a.store.write(BOTH, API, change(API, verb, first, body(with(WAITING, "path", "/e")), 2, consentDigest(now))));
            assertEquals(412, r.status(), verb + ": " + r.getMessage());
            assertEquals("changed", r.code(), verb.name());
            JsonObject object = r.object().orElseThrow().json();
            assertEquals(now, object, verb + " answers the object as it was before the call");
            assertEquals(now, read(a, API).json(), verb + " left the object as it was");
            assertEquals(history, history(a, API), verb + " left the history as it was");
            assertEquals(audit, audited(), verb + " left the audit as it was");
            assertEquals(uses, secretUses(API), verb + " left the secrets' uses as they were");
            Change fresh = change(API, verb, object.getString("etag"), body(with(WAITING, "path", "/e")), 2, consentDigest(object));
            Optional<String> refusal = after(change, verb);
            if (refusal.isEmpty()) {
                write(a, BOTH, API, fresh);
            } else {
                ConfigRefusal f = refused(() -> a.store.write(BOTH, API, fresh));
                assertEquals(refusal.get(), f.status() + " " + f.code(), verb + ": " + f.getMessage());
            }
        }
        if (change == Stale.VALUE || change == Stale.ORDER) {
            setBack(changed);
            tamperDraft(API, body(WAITING));
            assertEquals(first, etag(a, API), "a draft set back to its first stored text has its first etag again");
        }
    }

    @Test
    @Tag("1.3") @Tag("R3.4") @Tag("R4.13")
    void aSystemsVersionInForceWhoseTagIsClearedMakesASaveOfItStale() {
        Node a = node("a");
        Fixture f = fixture(Ref.Kind.SYSTEM);
        prepare(a, f);
        String first = etag(a, f.ref());
        Object before = snapshot();
        assertNull(write(a, CONNECTIONS, f.ref(), saveOf(f.ref(), first, f.first())).json().getValue("draft"),
                "a save of the version in force drops the draft");
        setBack(before);
        clearTag(f.ref());
        refused(412, "changed", () -> a.store.write(CONNECTIONS, f.ref(), saveOf(f.ref(), first, f.first())));
    }

    @Test
    @Tag("1.4") @Tag("R4.3")
    void aKeyADeploymentNamesHasAnotherTokenThanAKeyNothingNames() {
        Node a = node("a");
        ConfigRefusal r = refused(() -> a.store.read(ACME));
        assertEquals(404, r.status());
        assertEquals("not-found", r.code());
        ConfigStore.ObjectView none = r.object().orElseThrow();
        assertEquals(false, none.json().getBoolean("deployed"));
        use("orders/send", "partner", API.key(), "web", "out", false);
        ConfigStore.ObjectView deployed = read(a, ACME);
        assertEquals(true, deployed.json().getBoolean("deployed"));
        assertNotEquals(none.etag(), deployed.etag());
        refused(412, "changed", () -> a.store.write(CONNECTIONS, ACME, new Change.SaveSystem(none.etag(), "ACME")));
    }

    @Test
    @Tag("1.5") @Tag("R1.6") @Tag("R2.2")
    void aStopAStartAndANodesReportLeaveTheTokenValid() {
        Node a = node("a");
        inForce(a, API, PLAIN);
        save(a, API, with(PLAIN, "path", "/v2"));
        String before = etag(a, API);
        write(a, CONNECTIONS, API, new Change.Stop(read(a, API).run()));
        write(a, CONNECTIONS, API, new Change.Start(read(a, API).run()));
        ConfigStore.State state = a.store.state(ConfigStore.Held.nothing());
        a.store.holds("a", epoch("a"), state.generation(), state.stamp(), ConfigStore.Refused.none());
        assertEquals("yes", holdsOf(a, API, "a"), "the node's report is in the answer");
        assertEquals(before, etag(a, API));
        write(a, CONNECTIONS, API, new Change.Activate(before, Optional.empty(), Optional.empty()));
    }

    @Test
    @Tag("1.5") @Tag("R4.14")
    void aStopWhoseHistoryRowTrimsTheVersionThatSentTheDraftsPairsMakesTheTokenStale() {
        Node a = node("a");
        partnerSecrets(a);
        a.store.limits(new ConfigObjects.Limits(ConfigObjects.MAX_CONNECTIONS, ConfigObjects.MAX_SYSTEMS, 4, 1));
        save(a, API, PARTNER);
        activate(a, BOTH, API);
        inForce(a, API, PLAIN);
        save(a, API, with(PARTNER, "path", "/v2"));
        assertNull(read(a, API).json().getJsonObject("draft").getValue("consent"), "a kept version sent the draft's pairs");
        String before = etag(a, API);
        write(a, CONNECTIONS, API, new Change.Stop(read(a, API).run()));
        ConfigRefusal r = refused(() -> a.store.write(BOTH, API, new Change.Activate(before, Optional.empty(), Optional.empty())));
        assertEquals(412, r.status(), r.getMessage());
        JsonArray sends = r.object().orElseThrow().json().getJsonObject("draft").getJsonObject("consent").getJsonArray("sends");
        assertFalse(sends.isEmpty(), "the 412 shows the pairs that now need consent");
        write(a, BOTH, API, new Change.Activate(r.object().orElseThrow().etag(), Optional.empty(), Optional.empty()));
        assertEquals(sends, audited("config.activate").getLast().getJsonObject("detail").getJsonArray("sends"), "the pairs it consented to");
    }

    @Test
    @Tag("1.6") @Tag("R4.5")
    void countersBeyondTwoToTheFiftyThirdAreDecimalStringsAndTheirTokenIsWritten() {
        Node a = node("a");
        inForce(a, API, PLAIN);
        save(a, API, with(PLAIN, "path", "/v2"));
        long big = (1L << 53) + 1;
        counters(API, big, big);
        JsonObject answer = read(a, API).json();
        assertEquals("9007199254740993", answer.getValue("revision"));
        assertEquals("9007199254740993", answer.getJsonObject("inForce").getValue("generation"));
        ConfigStore.ObjectView discarded = write(a, CONNECTIONS, API, new Change.Discard(answer.getString("etag")));
        assertEquals("9007199254740994", discarded.json().getValue("revision"));
    }

    @Test
    @Tag("1.7") @Tag("R1.14")
    void twoNodesAnswerOneTokenAndUsesThatTieAnswerOneInEitherOrder() {
        Node a = node("a");
        Node b = node("b");
        inForce(a, API, PLAIN);
        save(a, API, with(PLAIN, "path", "/v2"));
        String throughA = read(a, API).etag();
        b.clock.advance(Duration.ofSeconds(7));
        assertEquals(throughA, read(b, API).etag(), "the answer holds no time of the node that reads it");
        write(b, CONNECTIONS, API, new Change.Activate(throughA, Optional.empty(), Optional.empty()));

        write(a, CONNECTIONS, ACME, new Change.SaveSystem(etag(a, ACME), "ACME"));
        use("orders/send", "partner", API.key(), "web", "out", true);
        use("orders/send", "partner", FILES.key(), "sftp", "out", false);
        JsonObject one = read(a, ACME).json();
        assertEquals(Set.of("flow", "path", "labels", "direction", "connection"), one.getJsonObject("usedBy").getJsonArray("flows").getJsonObject(0).fieldNames(),
                "a use names its step by its path and labels");
        assertEquals(List.of(API.key(), FILES.key()), one.getJsonObject("usedBy").getJsonArray("flows").stream()
                .map(u -> ((JsonObject) u).getString("connection")).toList(), "two uses that tie up to the direction, by connection");
        String ordered = HexFormat.of().formatHex(Jcs.sha256(List.of(
                Map.of("flow", "orders/send", "step", "partner", "direction", "out", "address", true),
                Map.of("flow", "orders/send", "step", "partner", "direction", "out", "address", false))));
        assertEquals(ordered, one.getJsonObject("usedBy").getString("digest"), "the digest of the uses in that order");
        unuse(API.key());
        use("orders/send", "partner", API.key(), "web", "out", true);
        JsonObject other = read(a, ACME).json();
        assertEquals(one.getJsonObject("usedBy").getString("digest"), other.getJsonObject("usedBy").getString("digest"));
        assertEquals(one.getString("etag"), other.getString("etag"));
    }

    @Test
    @Tag("1.8") @Tag("R2.6") @Tag("R2.15")
    void twoConsentsInOneInstantAndAWithdrawalEachRaiseTheRevision() {
        Node a = node("a");
        partnerSecrets(a);
        save(a, API, PARTNER);
        long saved = revision(a, API);
        consent(a, SECRETS, API);
        assertEquals(saved + 1, revision(a, API));
        String beforeSecond = etag(a, API);
        consent(a, SECRETS_TOO, API);
        assertEquals(saved + 2, revision(a, API));
        refused(412, "changed", () -> a.store.write(SECRETS, API, new Change.Consent(beforeSecond, Optional.empty())));
        write(a, SECRETS, API, new Change.Consent(etag(a, API), Optional.empty()));
        assertEquals(saved + 3, revision(a, API));
    }

    @Test
    @Tag("1.9") @Tag("R3.5")
    void whatTheAnswerSaysOfADraftIsForTheDraftsOwnAdapter() {
        Node a = node("a");
        inForce(a, API, PLAIN);
        use("billing/pull", "files", API.key(), "sftp", "out", false);
        ConfigStore.ObjectView saved = save(a, API, "sftp", values("host", "files.example", "password", "secret://files.pw"));
        assertEquals("web", saved.json().getString("adapter"), "the adapter at the top is the one in force");
        JsonObject draft = saved.json().getJsonObject("draft");
        assertEquals(new JsonArray().add(new JsonObject().put("field", "password").put("code", "not-set").put("direction", "out")),
                draft.getJsonArray("problems"));
        assertEquals(new JsonArray().add(new JsonObject().put("field", "password").put("name", "files.pw").put("kinds", new JsonArray().add("credentials"))),
                saved.json().getJsonArray("secrets"));
        JsonArray sends = new JsonArray().add(new JsonObject().put("secret", "files.pw").put("server", "files.example:22"));
        assertEquals(sends, draft.getJsonArray("sends"));
        assertEquals(sends, draft.getJsonObject("consent").getJsonArray("sends"));
    }

    @Test
    @Tag("1.3") @Tag("R1.6")
    void aConsentThatDoesNotBindMakesTheTokenStaleForAWithdrawal() {
        Node a = node("a");
        partnerSecrets(a);
        Ref other = Ref.connection("acme/other");
        save(a, other, PARTNER);
        consent(a, SECRETS, other);
        JsonObject given = consentOf(other);
        save(a, API, PARTNER);
        String none = etag(a, API);
        refused(409, "nothing-to-consent", () -> a.store.write(SECRETS, API, new Change.Consent(none, Optional.empty())));
        putConsent(API, given);
        JsonObject draft = read(a, API).json().getJsonObject("draft");
        assertNull(draft.getJsonObject("consent").getValue("given"), "the consent of another row does not bind");
        refused(412, "changed", () -> a.store.write(SECRETS, API, new Change.Consent(none, Optional.empty())));
        assertEquals(true, draft.getValue("canWithdraw"), "the draft holds a consent a withdrawal would drop");
        ConfigStore.ObjectView withdrawn = write(a, SECRETS, API, new Change.Consent(etag(a, API), Optional.empty()));
        assertEquals(false, withdrawn.json().getJsonObject("draft").getValue("canWithdraw"));
    }

    @Test
    @Tag("1.3") @Tag("R3.5")
    void whatTheAnswerTakesFromTheFormKeepsTheFormsOrder() {
        Node a = node("a");
        ConfigStore.ObjectView saved = save(a, API, "login", values("login", "secret://login.later"));
        assertEquals(new JsonArray().add(new JsonObject().put("field", "login").put("name", "login.later")
                .put("kinds", new JsonArray().add("credentials").add("value"))), saved.json().getJsonArray("secrets"));
        assertEquals(new JsonArray()
                        .add(new JsonObject().put("field", "login").put("code", "not-set").put("direction", "out"))
                        .add(new JsonObject().put("field", "host").put("code", "required").put("direction", "out").put("message", "is required")
                                .put("text", "required").put("values", new JsonObject()).put("refs", new JsonObject())),
                saved.json().getJsonObject("draft").getJsonArray("problems"));
    }

    // ------------------------------------------------------------------------------------------------- one evaluation

    /** Clears, in {@code tx}, the tag of version {@code version} of {@code ref}, its key id left as it was. */
    static void clearTag(ConfigRows.Tx tx, Ref ref, int version) {
        for (ConfigRows.History h : tx.activations(ref)) {
            if (Integer.valueOf(version).equals(h.version)) tx.bindHistory(h.id, h.keyId, null);
        }
    }

    @Test
    @Tag("2.1") @Tag("R2.2") @Tag("R3.10")
    void aWriteDecidesFromOneEvaluationOfItsRowAndEvaluatesItOnceMoreAfterItsWrites() {
        Node a = node("a");
        partnerSecrets(a);
        for (Ref ref : List.of(API, FILES)) {
            save(a, ref, PARTNER);
            activate(a, BOTH, ref);
            inForce(a, ref, PLAIN);
        }
        save(a, API, with(PARTNER, "path", "/v1"));
        assertNull(read(a, API).json().getJsonObject("draft").getValue("consent"), "version 1 sent the draft's pairs");
        AtomicBoolean armed = new AtomicBoolean();
        List<String> evaluations = new CopyOnWriteArrayList<>();
        a.store.evaluated((tx, view) -> {
            if (!armed.get()) return;
            String key = view.json().getString("key");
            evaluations.add(key);
            clearTag(tx, Ref.connection(key), 1);
        });

        String stale = etag(a, API);
        save(a, API, with(PARTNER, "path", "/v2"));
        for (Verb verb : fixture(Ref.Kind.CONNECTION).verbs()) {
            JsonObject now = read(a, API).json();
            List<JsonObject> history = history(a, API);
            List<JsonObject> audit = audited();
            List<String> uses = secretUses(API);
            evaluations.clear();
            armed.set(true);
            ConfigRefusal r = refused(() -> a.store.write(BOTH, API, change(API, verb, stale, body(with(PARTNER, "path", "/v3")), 1, "00")));
            armed.set(false);
            assertEquals("412 changed", r.status() + " " + r.code(), verb + ": " + r.getMessage());
            assertEquals(List.of(API.key()), evaluations, verb + " evaluates its row once");
            assertEquals(read(a, API).json(), r.object().orElseThrow().json(), verb + " answers the object a read gives next");
            assertEquals(now, read(a, API).json(), verb + " left the object as it was");
            assertEquals(history, history(a, API), verb + " left the history as it was");
            assertEquals(audit, audited(), verb + " left the audit as it was");
            assertEquals(uses, secretUses(API), verb + " left the secrets' uses as they were");
        }

        save(a, FILES, with(PARTNER, "allowedHosts", List.of("other.example")));
        JsonObject waiting = read(a, FILES).json();
        JsonArray needs = waiting.getJsonObject("draft").getJsonObject("consent").getJsonArray("sends");
        assertEquals(List.of("other.example:443", "other.example:443"), needs.stream().map(p -> ((JsonObject) p).getString("server")).toList(),
                "version 1 sent the pairs of the partner's server");
        List<JsonObject> history = history(a, FILES);
        List<JsonObject> audit = audited();
        List<String> uses = secretUses(FILES);
        evaluations.clear();
        armed.set(true);
        ConfigRefusal wrong = refused(() -> a.store.write(SECRETS, FILES, new Change.Consent(waiting.getString("etag"), Optional.of("00"))));
        armed.set(false);
        assertEquals("412 changed", wrong.status() + " " + wrong.code(), wrong.getMessage());
        assertEquals(List.of(FILES.key()), evaluations, "a consent to another digest evaluates its row once");
        assertEquals(read(a, FILES).json(), wrong.object().orElseThrow().json(), "and answers the object a read gives next");
        assertEquals(waiting, read(a, FILES).json());
        assertEquals(history, history(a, FILES));
        assertEquals(audit, audited());
        assertEquals(uses, secretUses(FILES));

        evaluations.clear();
        armed.set(true);
        write(a, SECRETS, FILES, new Change.Consent(waiting.getString("etag"), Optional.of(consentDigest(waiting))));
        armed.set(false);
        assertEquals(List.of(FILES.key(), FILES.key()), evaluations, "a write that goes through evaluates before its checks and after its writes");
        assertEquals(needs, audited("config.consent").getLast().getJsonObject("detail").getJsonArray("sends"),
                "the consent is to the pairs of the evaluation before its checks");

        String fresh = etag(a, API);
        evaluations.clear();
        armed.set(true);
        ConfigStore.ObjectView active = write(a, CONNECTIONS, API, new Change.Activate(fresh, Optional.empty(), Optional.empty()));
        armed.set(false);
        assertEquals(List.of(API.key(), API.key()), evaluations, "an activation evaluates before its checks and after its writes");
        assertEquals("/v2", active.json().getJsonObject("inForce").getJsonObject("values").getString("path"),
                "it needs no consent by the evaluation before its checks");
    }

    @Test
    @Tag("2.2") @Tag("R3.8")
    void aStaleEtagIsChangedBeforeANoteTooLongAnInvalidValueOrTooManyFields() {
        Node a = node("a");
        save(a, API, PLAIN);
        write(a, CONNECTIONS, ACME, saveOf(ACME, etag(a, ACME), instanceName("ACME")));
        Map<Ref, String> stale = Map.of(API, etag(a, API), ACME, etag(a, ACME));
        save(a, API, with(PLAIN, "path", "/v2"));
        write(a, CONNECTIONS, ACME, saveOf(ACME, etag(a, ACME), instanceName("ACME production")));
        Map<String, Object> many = new LinkedHashMap<>();
        for (int i = 0; i < ConfigObjects.MAX_FIELDS + 1; i++) many.put("field" + i, "x");
        String note = "n".repeat(ConfigObjects.MAX_NOTE + 1);
        record Fault(String name, Ref ref, Function<String, Change> change, String alone) { }
        List<Fault> faults = List.of(
                new Fault("a note of 201 characters", API, e -> new Change.Activate(e, Optional.empty(), Optional.of(note)), "422 invalid note"),
                new Fault("an invalid value", API, e -> new Change.Save(e, "web", with(PLAIN, "token", "plain"), Optional.empty()), "422 invalid values.token"),
                new Fault("129 fields", API, e -> new Change.Save(e, "web", many, Optional.empty()), "413 too-large -"),
                new Fault("an invalid instance name", ACME, e -> new Change.SaveSystem(e, " "), "422 invalid instanceName"));
        for (Fault f : faults) {
            JsonObject now = read(a, f.ref()).json();
            List<JsonObject> history = history(a, f.ref());
            List<JsonObject> audit = audited();
            List<String> uses = secretUses(f.ref());
            ConfigRefusal alone = refused(() -> a.store.write(BOTH, f.ref(), f.change().apply(now.getString("etag"))));
            assertEquals(f.alone(), alone.status() + " " + alone.code() + " " + alone.values().getString("field", "-"),
                    f.name() + " alone: " + alone.getMessage());
            ConfigRefusal both = refused(() -> a.store.write(BOTH, f.ref(), f.change().apply(stale.get(f.ref()))));
            assertEquals("412 changed", both.status() + " " + both.code(), f.name() + " with a stale etag: " + both.getMessage());
            assertEquals(read(a, f.ref()).json(), both.object().orElseThrow().json(), f.name());
            assertEquals(now, read(a, f.ref()).json(), f.name() + " left the object as it was");
            assertEquals(history, history(a, f.ref()), f.name() + " left the history as it was");
            assertEquals(audit, audited(), f.name() + " left the audit as it was");
            assertEquals(uses, secretUses(f.ref()), f.name() + " left the secrets' uses as they were");
        }
    }

    @Test
    @Tag("2.3") @Tag("R2.4")
    void theEtagAWriteAnswersIsTheExpectOfTheNextWriteWithNoReadBetween() {
        Node a = node("a");
        partnerSecrets(a);
        Map<String, Object> spelled = new LinkedHashMap<>();
        spelled.put("url", "https://partner.example/api");
        spelled.put("token", "secret://partner.token");
        spelled.put("timeoutMs", new BigDecimal("3.0E+4"));
        spelled.put("pin", "secret://partner.pin");
        spelled.put("inbox", "/in");
        ConfigStore.ObjectView saved = write(a, CONNECTIONS, API, new Change.Save(etag(a, API), "web", spelled, Optional.empty()));
        ConfigStore.ObjectView consented = write(a, SECRETS, API, new Change.Consent(saved.etag(), Optional.of(consentDigest(saved.json()))));
        ConfigStore.ObjectView active = write(a, CONNECTIONS, API, new Change.Activate(consented.etag(), Optional.empty(), Optional.empty()));
        assertEquals(30_000L, ((Number) active.json().getJsonObject("inForce").getJsonObject("values").getValue("timeoutMs")).longValue());
    }

    @Test
    void aStopBesideAPendingDraftRefusesNeitherAndAStopDelayedPastAStopAndAStartIsChanged() {
        Node a = node("a");
        inForce(a, API, PLAIN);
        save(a, API, with(PLAIN, "path", "/v2"));
        String etag = etag(a, API);
        String run = read(a, API).run();
        ConfigStore.ObjectView stopped = write(a, CONNECTIONS, API, new Change.Stop(run));
        assertEquals("connections", stopped.json().getJsonObject("stopped").getString("by"));
        assertEquals(etag, stopped.etag(), "a stop leaves the draft's etag");
        write(a, CONNECTIONS, API, new Change.Activate(etag, Optional.empty(), Optional.empty()));
        String afterStop = read(a, API).run();
        write(a, CONNECTIONS, API, new Change.Start(afterStop));
        refused(412, "changed", () -> a.store.write(CONNECTIONS, API, new Change.Stop(afterStop)));
        assertNull(read(a, API).json().getValue("stopped"));
        assertEquals(List.of("start", "activate", "stop"), history(a, API).stream().limit(3).map(h -> h.getString("change")).toList());
        assertEquals(1, audited("config.stop").size());
        assertEquals(1, audited("config.start").size());
    }

    @Test
    void aStopIsInEveryNodesStateAndAStartTakesItBack() {
        Node a = node("a");
        Node b = node("b");
        inForce(a, API, PLAIN);
        ConfigStore.Held held = holding(b.store.state(ConfigStore.Held.nothing()));
        write(a, CONNECTIONS, API, new Change.Stop(read(a, API).run()));
        ConfigStore.State state = b.store.state(held);
        assertEquals(Optional.of(new ConnectionState.Stop("connections", a.clock.instant())), state.changed().getFirst().stopped());
        write(a, CONNECTIONS, API, new Change.Start(read(a, API).run()));
        assertEquals(Optional.empty(), b.store.state(holding(state)).changed().getFirst().stopped());
    }

    @Test
    void aNodeReportsWhatItHoldsInItsOwnEpochAndEachObjectShowsWhetherEveryLiveNodeHoldsIt() {
        Node a = node("a");
        Node b = node("b");
        inForce(a, API, PLAIN);
        inForce(a, FILES, PLAIN);
        ConfigStore.State state = a.store.state(ConfigStore.Held.nothing());
        ConfigStore.Overview before = a.store.overview();
        assertEquals(List.of("a", "b"), before.nodes().stream().map(ConfigStore.NodeReport::node).toList(), "the live nodes");
        assertTrue(before.nodes().stream().allMatch(n -> n.generation().isEmpty()), "a node reports once it has read");
        assertEquals("no", before.holds(before.nodes().getFirst(), API), "a node that has not read holds nothing");

        a.store.holds("a", epoch("a"), state.generation(), state.stamp(), ConfigStore.Refused.none());
        b.store.holds("b", epoch("b") - 1, state.generation(), state.stamp(), ConfigStore.Refused.none());
        ConfigStore.Overview read = a.store.overview();
        assertEquals(OptionalLong.of(state.generation()), read.nodes().getFirst().generation());
        assertTrue(read.nodes().getFirst().readAt().isPresent());
        assertEquals(OptionalLong.empty(), read.nodes().get(1).generation(), "a report of another epoch is not written");
        assertEquals(List.of(new JsonObject().put("node", "a").put("holds", "yes"), new JsonObject().put("node", "b").put("holds", "no")),
                read(a, API).json().getJsonArray("nodes").getList());

        b.store.holds("b", epoch("b"), state.generation(), state.stamp(), new ConfigStore.Refused(List.of(FILES), 1));
        ConfigStore.Overview leftOut = a.store.overview();
        ConfigStore.NodeReport nodeB = leftOut.nodes().get(1);
        assertEquals(List.of(FILES), nodeB.refused());
        assertEquals("yes", leftOut.holds(nodeB, API));
        assertEquals("no", leftOut.holds(nodeB, FILES), "an object the node left out");
        b.store.holds("b", epoch("b"), state.generation(), state.stamp(), new ConfigStore.Refused(List.of(FILES), 101));
        assertEquals("unknown", a.store.overview().holds(a.store.overview().nodes().get(1), API), "more left out than named");

        write(a, CONNECTIONS, API, new Change.Stop(read(a, API).run()));
        ConfigStore.Overview behind = a.store.overview();
        assertEquals("no", behind.holds(behind.nodes().getFirst(), FILES), "a node one change behind holds no object as it is");
        JsonObject nodeView = read(a, FILES).json().getJsonArray("nodes").getJsonObject(0);
        assertEquals(state.generation(), nodeView.getLong("generation"), "a node that does not hold it shows what it read");
        assertNotNull(nodeView.getString("readAt"));

        lapse("b");
        assertEquals(List.of("a"), a.store.overview().nodes().stream().map(ConfigStore.NodeReport::node).toList(), "a node whose lease lapsed");
    }

    // ------------------------------------------------------------------------------------------------- two nodes' environments

    @Test
    void aChangeInForceReachesTheOtherNodeAtTheNoticeAndAtTheNextTickWhenTheNoticeIsLost() {
        Node a = node("a");
        Node b = node("b");
        StoredEnvironment ea = environment(a);
        StoredEnvironment eb = environment(b);
        ConfigStore.ObjectView first = inForce(a, API, PLAIN);
        await(ea.notice());
        assertEquals(activationOf(first), versionIn(ea, API), "the node that wrote holds it when it answers");
        assertEquals(Optional.empty(), eb.current().connection(API.key()), "the other node before the notice");
        assertEquals("yes", holdsOf(a, API, "a"));
        assertEquals("no", holdsOf(a, API, "b"), "a node one change behind");

        await(eb.notice());
        ConnectionState.Values values = (ConnectionState.Values) eb.current().connection(API.key()).orElseThrow();
        assertEquals(activationOf(first), values.version(), "the connection's version is its activation");
        assertEquals("https://plain.example/api", values.values().get("url"));
        assertEquals("yes", holdsOf(a, API, "b"));

        ConfigStore.ObjectView second = inForce(a, API, with(PLAIN, "path", "/v2"));
        assertEquals(activationOf(first), versionIn(eb, API), "the notice is lost");
        envTick(b);
        assertEquals(activationOf(second), versionIn(eb, API), "the next tick reads it");
        assertEquals("/v2", ((ConnectionState.Values) eb.current().connection(API.key()).orElseThrow()).values().get("path"));
        assertEquals(eb.current().generation(), a.store.overview().generation());
    }

    @Test
    void afterASetBackASetBackActivatedToTheSameVersionNumberOrADeletedRowTheOtherNodeHoldsTheVersionInForce() {
        Node a = node("a");
        Node b = node("b");
        StoredEnvironment eb = environment(b);
        ConfigStore.ObjectView v1 = inForce(a, API, PLAIN);
        inForce(a, FILES, PLAIN);
        Object before = snapshot();
        ConfigStore.ObjectView v2 = inForce(a, API, with(PLAIN, "path", "/v2"));
        await(eb.notice());
        assertEquals(activationOf(v2), versionIn(eb, API));

        setBack(before);
        assertEquals("no", holdsOf(a, API, "b"), "never yes on the other side of a set back");
        await(eb.notice());
        assertEquals(activationOf(v1), versionIn(eb, API), "the version in force after the set back");
        assertTrue(b.warnings.stream().anyMatch(w -> w.contains("went back")), b.warnings.toString());
        assertEquals("yes", holdsOf(a, API, "b"), "once it read the store as it is");

        ConfigStore.ObjectView v2held = inForce(a, API, with(PLAIN, "path", "/v2"));
        await(eb.notice());
        setBack(before);
        ConfigStore.ObjectView again = inForce(a, API, with(PLAIN, "path", "/v3"));
        assertEquals(2, again.json().getInteger("version"), "the same version number again");
        assertNotEquals(activationOf(v2held), activationOf(again), "an activation of its own");
        await(eb.notice());
        assertEquals(activationOf(again), versionIn(eb, API));
        assertEquals("/v3", ((ConnectionState.Values) eb.current().connection(API.key()).orElseThrow()).values().get("path"));

        deleteRow(FILES);
        write(a, CONNECTIONS, API, new Change.Stop(read(a, API).run()));
        await(eb.notice());
        assertEquals(Optional.empty(), eb.current().connection(FILES.key()), "a row deleted");
        assertTrue(eb.current().connection(API.key()).isPresent());
    }

    @Test
    void aBodyChangedInTheDatabaseIsLeftOutOnTheOtherNodeWithNobodyActivatingIt() {
        Node a = node("a");
        Node b = node("b");
        StoredEnvironment eb = environment(b);
        inForce(a, API, PLAIN);
        inForce(a, FILES, PLAIN);
        await(eb.notice());
        tamperBody(FILES, body(with(PLAIN, "url", "https://forged.example/api")));
        write(a, CONNECTIONS, API, new Change.Stop(read(a, API).run()));
        await(eb.notice());

        assertEquals(Optional.empty(), eb.current().connection(FILES.key()));
        assertEquals("its binding does not verify: save and activate it again", eb.current().leftOut().get(FILES));
        assertEquals(dev.rail8.api.Health.Status.DEGRADED, eb.health().status());
        assertEquals("no", holdsOf(a, FILES, "b"), "the node left it out");
        assertEquals("yes", holdsOf(a, API, "b"));
    }

    @Test
    void aStopShowsInTheOtherNodesSnapshotWithWhoAndWhenAndAStartClearsIt() {
        Node a = node("a");
        Node b = node("b");
        StoredEnvironment eb = environment(b);
        ConfigStore.ObjectView active = inForce(a, API, PLAIN);
        await(eb.notice());
        write(a, CONNECTIONS, API, new Change.Stop(read(a, API).run()));
        await(eb.notice());
        ConnectionState api = eb.current().connection(API.key()).orElseThrow();
        assertEquals(Optional.of(new ConnectionState.Stop("connections", a.clock.instant())), api.stopped());
        assertEquals(activationOf(active), api.version(), "a stop changes no version");

        write(a, CONNECTIONS, API, new Change.Start(read(a, API).run()));
        await(eb.notice());
        assertEquals(Optional.empty(), eb.current().connection(API.key()).orElseThrow().stopped());
    }

    @Test
    void anOldRequestAgainstARowCreatedAgainIsChanged() {
        Node a = node("a");
        save(a, API, PLAIN);
        String old = etag(a, API);
        deleteRow(API);
        save(a, API, PLAIN);
        refused(412, "changed", () -> a.store.write(CONNECTIONS, API, new Change.Discard(old)));
        String oldRun = read(a, API).run();
        activate(a, API);
        deleteRow(API);
        inForce(a, API, PLAIN);
        refused(412, "changed", () -> a.store.write(CONNECTIONS, API, new Change.Stop(oldRun)));
    }

    // ------------------------------------------------------------------------------------------------- refusals of a save

    @Test
    void aSaveRefusesValuesAgainstTheirFields() {
        Node a = node("a");
        Map<String, Map<String, Object>> invalid = new LinkedHashMap<>();
        invalid.put("values.timeoutMs", with(PLAIN, "timeoutMs", "slow"));
        invalid.put("values.timeoutMs ", with(PLAIN, "timeoutMs", 9_007_199_254_740_993L));
        invalid.put("values.timeoutMs  ", with(PLAIN, "timeoutMs", 1.5));
        invalid.put("values.token", with(PLAIN, "token", "the-token-itself"));
        invalid.put("values.path", with(PLAIN, "path", "secret://partner.token"));
        invalid.put("values.path ", with(PLAIN, "path", "/in\0side"));
        invalid.put("values.url", with(PLAIN, "url", "https://user:pw@plain.example/api"));
        invalid.put("values.unknown", with(PLAIN, "unknown", "x"));
        invalid.put("values.allowedHosts", with(PLAIN, "allowedHosts", List.of("secret://partner.token")));
        invalid.put("values.allowedHosts ", with(PLAIN, "allowedHosts", List.of("cdn\0.example:443")));
        invalid.forEach((field, values) -> {
            ConfigRefusal r = refused(() -> a.store.write(CONNECTIONS, API, new Change.Save(etag(a, API), "web", values, Optional.empty())));
            assertEquals(422, r.status(), field + ": " + r.getMessage());
            assertEquals("invalid", r.code(), field);
            assertEquals(field.strip(), r.values().getString("field"), r.getMessage());
        });
        refused(422, "invalid", () -> a.store.write(CONNECTIONS, FILES, new Change.Save(etag(a, FILES), "sftp",
                values("host", "files.example", "allowedHosts", List.of("files.example")), Optional.empty())));
        refused(422, "invalid", () -> a.store.write(CONNECTIONS, API, new Change.Save(etag(a, API), "gopher", PLAIN, Optional.empty())));
        refused(422, "reserved", () -> a.store.write(CONNECTIONS, API, new Change.Save(etag(a, API), "web",
                with(PLAIN, "token", "secret://rail8.git"), Optional.empty())));
        Map<String, Object> many = new LinkedHashMap<>(PLAIN);
        for (int i = 0; i < 130; i++) many.put("f" + i, "x");
        refused(413, "too-large", () -> a.store.write(CONNECTIONS, API, new Change.Save(etag(a, API), "web", many, Optional.empty())));
        refused(413, "too-large", () -> a.store.write(CONNECTIONS, API, new Change.Save(etag(a, API), "web",
                with(PLAIN, "path", "/" + "p".repeat(70_000)), Optional.empty())));
        refused(422, "invalid", () -> a.store.write(CONNECTIONS, ACME, new Change.SaveSystem(etag(a, ACME), " ")));
        refused(422, "invalid", () -> a.store.write(CONNECTIONS, ACME, new Change.SaveSystem(etag(a, ACME), "x".repeat(129))));
        refused(422, "invalid", () -> a.store.write(CONNECTIONS, API, new Change.Save(etag(a, API), "web", PLAIN,
                Optional.of(new Change.Mock("echo", Optional.of("61s"), Optional.empty())))));
        refused(404, "not-found", () -> a.store.read(API));
    }

    @Test
    void aSaveEqualToTheVersionInForceDropsTheDraftAndOneOverADraftKeepsItsId() {
        Node a = node("a");
        inForce(a, API, PLAIN);
        save(a, API, with(PLAIN, "path", "/v2"));
        ConfigStore.ObjectView back = save(a, API, PLAIN);
        assertNull(back.json().getValue("draft"), "the draft equals the version in force");
        refused(409, "no-draft", () -> a.store.write(CONNECTIONS, API, new Change.Discard(etag(a, API))));
        save(a, API, with(PLAIN, "path", "/v2"));
        ConfigStore.ObjectView discarded = write(a, CONNECTIONS, API, new Change.Discard(etag(a, API)));
        assertNull(discarded.json().getValue("draft"));
        assertEquals(1, discarded.json().getJsonObject("inForce").getInteger("version"));
        assertEquals("discard", history(a, API).getFirst().getString("change"));
    }

    @Test
    void theRefusalsOfWritesWithNothingToWorkOn() {
        Node a = node("a");
        refused(404, "not-found", () -> a.store.write(CONNECTIONS, API, new Change.Remove(etag(a, API))));
        refused(409, "no-draft", () -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        refused(409, "nothing-to-consent", () -> a.store.write(SECRETS, API, new Change.Consent(etag(a, API), Optional.of("00"))));
        refused(409, "not-set", () -> a.store.write(CONNECTIONS, API, new Change.Stop("0.0")));
        save(a, API, PLAIN);
        refused(409, "nothing-to-consent", () -> a.store.write(SECRETS, API, new Change.Consent(etag(a, API), Optional.of("00"))));
        refused(409, "nothing-to-consent", () -> a.store.write(SECRETS, API, new Change.Consent(etag(a, API), Optional.empty())));
        refused(409, "not-set", () -> a.store.write(CONNECTIONS, API, new Change.Stop(read(a, API).run())));
        refused(409, "not-set", () -> a.store.write(CONNECTIONS, API, new Change.Start(read(a, API).run())));
        refused(404, "not-found", () -> a.store.write(CONNECTIONS, API, new Change.GoBack(etag(a, API), 1)));
    }

    @Test
    void twoFirstSavesAtTheLimitOneRefused() {
        Node a = node("a");
        Node b = node("b");
        a.store.limits(new ConfigObjects.Limits(1, 1, ConfigObjects.MAX_HISTORY, ConfigObjects.KEPT_ACTIVATIONS));
        b.store.limits(new ConfigObjects.Limits(1, 1, ConfigObjects.MAX_HISTORY, ConfigObjects.KEPT_ACTIVATIONS));
        save(a, API, PLAIN);
        ConfigRefusal r = refused(() -> b.store.write(CONNECTIONS, FILES, new Change.Save(etag(b, FILES), "web", PLAIN, Optional.empty())));
        assertEquals(409, r.status());
        assertEquals("config-full", r.code());
        save(b, API, with(PLAIN, "path", "/v2"));
        write(a, CONNECTIONS, ACME, new Change.SaveSystem(etag(a, ACME), "Acme"));
        refused(409, "config-full", () -> b.store.write(CONNECTIONS, Ref.system("other"), new Change.SaveSystem(etag(b, Ref.system("other")), "Other")));
    }

    // ------------------------------------------------------------------------------------------------- consent

    @Test
    void anActivationThatSendsASecretToANewServerNeedsTheSecretAdministratorsConsent() {
        Node a = node("a");
        partnerSecrets(a);
        ConfigStore.ObjectView saved = save(a, API, PARTNER);
        JsonObject needs = saved.json().getJsonObject("draft").getJsonObject("consent");
        assertEquals(2, needs.getJsonArray("sends").size());
        ConfigRefusal r = refused(() -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        assertEquals("consent-needed", r.code());
        assertEquals(409, r.status());
        assertEquals(needs.getString("digest"), r.detail().getString("digest"));
        assertEquals(new JsonObject().put("secret", "partner.token").put("server", "partner.example:443"),
                r.detail().getJsonArray("sends").getJsonObject(1));
        refused(412, "changed", () -> a.store.write(SECRETS, API, new Change.Consent(etag(a, API), Optional.of("ab".repeat(32)))));
        ConfigStore.ObjectView consented = consent(a, SECRETS, API);
        JsonObject consent = consented.json().getJsonObject("draft").getJsonObject("consent");
        assertEquals(needs.getString("digest"), consent.getString("digest"));
        assertEquals("secrets", consent.getJsonObject("given").getString("by"));
        JsonObject audit = audited("config.consent").getFirst();
        assertEquals("secrets", audit.getString("actor"));
        assertEquals(needs.getString("digest"), audit.getJsonObject("detail").getString("digest"));
        ConfigStore.ObjectView active = activate(a, API);
        assertEquals(1, active.json().getJsonObject("inForce").getInteger("version"));
        assertEquals(needs.getJsonArray("sends"), audited("config.activate").getFirst().getJsonObject("detail").getJsonArray("sends"));
        assertFalse(audited("config.activate").getFirst().getJsonObject("detail").containsKey("consentedByThisAct"));
        save(a, API, with(PARTNER, "path", "/v2"));
        assertNull(read(a, API).json().getJsonObject("draft").getValue("consent"), "the version in force sent these pairs");
    }

    @Test
    void anActivationByAHolderOfBothRolesConsentsAndNamesThePairsInItsAuditRow() {
        Node a = node("a");
        partnerSecrets(a);
        save(a, API, PARTNER);
        activate(a, BOTH, API);
        JsonObject detail = audited("config.activate").getFirst().getJsonObject("detail");
        assertTrue(detail.getBoolean("consentedByThisAct"));
        assertEquals(2, detail.getJsonArray("sends").size());
        assertEquals("both", audited("config.activate").getFirst().getString("actor"));
    }

    @Test
    void whichEditsNeedConsent() {
        Node a = node("a");
        partnerSecrets(a);
        secret(a, "partner.other", "the-other-value");
        inForce(a, API, with(PARTNER, "allowedHosts", List.of("cdn.example:443", "b.example:443")));
        Map<String, Object> base = with(PARTNER, "allowedHosts", List.of("cdn.example:443", "b.example:443"));
        Map<String, Map<String, Object>> need = new LinkedHashMap<>();
        need.put("a new host", with(base, "url", "https://elsewhere.example/api"));
        need.put("a new port", with(base, "url", "https://partner.example:8443/api"));
        need.put("a new secret", with(base, "token", "secret://partner.other"));
        need.put("a new trust secret", with(base, "pin", "secret://partner.other"));
        need.put("an added allowed host", with(base, "allowedHosts", List.of("cdn.example:443", "b.example:443", "new.example:443")));
        Map<String, Map<String, Object>> none = new LinkedHashMap<>();
        none.put("a path", with(base, "path", "/v2"));
        none.put("a proxy", with(base, "proxy", "proxy.example:3128"));
        none.put("a trust removed", with(base, "pin", null));
        none.put("a TLS switch", with(base, "verifyTls", false));
        none.put("a field set to its default", with(base, "timeoutMs", 30_000));
        none.put("a host's case", with(base, "url", "https://PARTNER.example/api"));
        none.put("hosts reordered", with(base, "allowedHosts", List.of("b.example:443", "cdn.example:443")));
        none.put("a host removed", with(base, "allowedHosts", List.of("b.example:443")));
        none.put("a sent secret taken away", with(base, "token", null));
        none.put("two secret fields swapped", with(base, "token", "secret://partner.pin", "pin", "secret://partner.token"));
        need.forEach((what, values) -> {
            assertNotNull(save(a, API, values).json().getJsonObject("draft").getValue("consent"), what);
        });
        none.forEach((what, values) -> {
            ConfigStore.ObjectView v = save(a, API, values);
            assertNull(v.json().getJsonObject("draft").getValue("consent"), what);
        });
    }

    @Test
    void goingBackToAServerOfAKeptVersionNeedsNoConsentAndOfOneBeyondRetentionNeedsIt() {
        Node a = node("a");
        partnerSecrets(a);
        a.store.limits(new ConfigObjects.Limits(ConfigObjects.MAX_CONNECTIONS, ConfigObjects.MAX_SYSTEMS, 8, 2));
        inForce(a, API, PARTNER);
        inForce(a, API, with(PARTNER, "url", "https://second.example/api"));
        ConfigStore.ObjectView back = write(a, CONNECTIONS, API, new Change.GoBack(etag(a, API), 1));
        assertEquals(body(PARTNER).getJsonObject("values"), back.json().getJsonObject("draft").getJsonObject("values"));
        assertNull(back.json().getJsonObject("draft").getValue("consent"), "version 1 is kept and sent these pairs");
        write(a, CONNECTIONS, API, new Change.Discard(etag(a, API)));
        inForce(a, API, with(PARTNER, "url", "https://third.example/api"));
        for (int i = 0; i < 4; i++) {
            write(a, CONNECTIONS, API, new Change.Stop(read(a, API).run()));
            write(a, CONNECTIONS, API, new Change.Start(read(a, API).run()));
        }
        assertEquals(8, historyRows(API), "the history is trimmed to its limit");
        List<Integer> kept = history(a, API).stream().filter(h -> h.getString("change").equals("activate")).map(h -> h.getInteger("version")).toList();
        assertEquals(List.of(3, 2), kept, "the newest activations are kept");
        refused(404, "not-found", () -> a.store.write(CONNECTIONS, API, new Change.GoBack(etag(a, API), 1)));
        assertNotNull(save(a, API, PARTNER).json().getJsonObject("draft").getValue("consent"), "version 1 is beyond retention");
        assertNull(save(a, API, with(PARTNER, "url", "https://second.example/api")).json().getJsonObject("draft").getValue("consent"),
                "version 2 is kept");
    }

    @Test
    void aHistoryRowChangedInTheDatabaseConsentsToNothing() {
        Node a = node("a");
        partnerSecrets(a);
        inForce(a, API, PARTNER);
        inForce(a, API, with(PARTNER, "url", "https://second.example/api"));
        tamperHistoryBody(API, 1, body(with(PARTNER, "url", "https://forged.example/api")));
        assertNotNull(save(a, API, with(PARTNER, "url", "https://forged.example/api")).json().getJsonObject("draft").getValue("consent"));
        assertNotNull(save(a, API, PARTNER).json().getJsonObject("draft").getValue("consent"), "the changed row no longer verifies");
    }

    @Test
    void aDraftChangedInTheDatabaseIsRefusedAtTheConsentAndAfterTheConsentAtTheActivation() {
        Node a = node("a");
        partnerSecrets(a);
        save(a, API, PARTNER);
        String digest = read(a, API).json().getJsonObject("draft").getJsonObject("consent").getString("digest");
        tamperDraft(API, body(with(PARTNER, "url", "https://forged.example/api")));
        refused(412, "changed", () -> a.store.write(SECRETS, API, new Change.Consent(etag(a, API), Optional.of(digest))));
        save(a, API, PARTNER);
        consent(a, SECRETS, API);
        tamperDraft(API, body(with(PARTNER, "url", "https://forged.example/api")));
        refused(409, "consent-needed", () -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        assertEquals(0, read(a, API).json().getInteger("version"));
    }

    @Test
    void aConsentMovedToAnotherRowOrReplayedForALaterDraftConsentsToNothing() {
        Node a = node("a");
        partnerSecrets(a);
        Ref other = Ref.connection("acme/other");
        save(a, API, PARTNER);
        consent(a, SECRETS, API);
        JsonObject given = consentOf(API);
        save(a, other, PARTNER);
        putConsent(other, given);
        assertNull(read(a, other).json().getJsonObject("draft").getJsonObject("consent").getValue("given"));
        refused(409, "consent-needed", () -> a.store.write(CONNECTIONS, other, new Change.Activate(etag(a, other), Optional.empty(), Optional.empty())));
        copyIds(API, other);   // the row then differs from the one consented to by its key alone
        assertNull(read(a, other).json().getJsonObject("draft").getJsonObject("consent").getValue("given"), "a consent names its key");
        refused(409, "consent-needed", () -> a.store.write(CONNECTIONS, other, new Change.Activate(etag(a, other), Optional.empty(), Optional.empty())));
        write(a, CONNECTIONS, API, new Change.Discard(etag(a, API)));
        save(a, API, PARTNER);
        putConsent(API, given);
        refused(409, "consent-needed", () -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        assertEquals(1, activate(a, BOTH, API).json().getJsonObject("inForce").getInteger("version"), "a holder of both roles consents again");
    }

    @Test
    void twoSecretAdministratorsGrantAndWithdraw() {
        Node a = node("a");
        Node b = node("b");
        partnerSecrets(a);
        save(a, API, PARTNER);
        String before = etag(a, API);
        consent(a, SECRETS, API);
        ConfigStore.ObjectView withdrawn = write(b, SECRETS_TOO, API, new Change.Consent(etag(b, API), Optional.empty()));
        assertNull(withdrawn.json().getJsonObject("draft").getJsonObject("consent").getValue("given"));
        assertNotEquals(before, withdrawn.etag(), "a withdrawal is a change of its own");
        refused(409, "nothing-to-consent", () -> b.store.write(SECRETS_TOO, API, new Change.Consent(etag(b, API), Optional.empty())));
        refused(409, "consent-needed", () -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        consent(b, SECRETS_TOO, API);
        assertEquals(List.of("secrets", "secrets-too", "secrets-too"), audited("config.consent").stream().map(r -> r.getString("actor")).toList());
        assertTrue(audited("config.consent").get(1).getJsonObject("detail").getBoolean("withdrawn"));
        activate(a, API);
    }

    @Test
    void aSaveThatChangesWhatTheDraftSendsDropsItsConsentAndOneThatDoesNotKeepsIt() {
        Node a = node("a");
        partnerSecrets(a);
        save(a, API, PARTNER);
        consent(a, SECRETS, API);
        assertNotNull(save(a, API, with(PARTNER, "path", "/v2")).json().getJsonObject("draft").getJsonObject("consent").getValue("given"));
        assertNull(save(a, API, with(PARTNER, "url", "https://elsewhere.example/api")).json().getJsonObject("draft").getJsonObject("consent").getValue("given"));
    }

    // ------------------------------------------------------------------------------------------------- the binding

    @Test
    void aTamperedOrUnboundBodyIsLeftOutOfEveryNodesStateAndNeverUsed() {
        Node a = node("a");
        Node b = node("b");
        inForce(a, API, PLAIN);
        inForce(a, FILES, PLAIN);
        ConfigStore.Held held = holding(b.store.state(ConfigStore.Held.nothing()));
        assertEquals(2, held.objects().size());
        String keyId = read(b, API).json().getJsonObject("inForce").getString("keyId");
        tamperBody(API, body(with(PLAIN, "url", "https://forged.example/api")));
        unbind(FILES);
        assertEquals("fails", read(b, API).json().getJsonObject("inForce").getString("binding"));
        assertEquals("fails", read(b, FILES).json().getJsonObject("inForce").getString("binding"));
        ConfigStore.State fresh = b.store.state(ConfigStore.Held.nothing());
        assertTrue(fresh.changed().isEmpty(), "no node takes them");
        assertEquals(Set.of(API, FILES), Set.copyOf(fresh.refused().objects()));
        assertEquals(2, fresh.refused().count());
        assertEquals(Map.of(API, keyId, FILES, "none"), fresh.refusedKeys(), "each with the key it is bound under, none when unbound");
        Ref later = Ref.connection("acme/later");
        inForce(a, later, PLAIN);
        ConfigStore.State state = b.store.state(held);
        assertEquals(Set.of(API, FILES), state.gone(), "a node that holds them lets them go");
        assertEquals(List.of(later), state.changed().stream().map(ConfigStore.InForce::ref).toList());
    }

    @Test
    void anActivationOverATamperedVersionInForceAsksConsentForEverySend() {
        Node a = node("a");
        partnerSecrets(a);
        inForce(a, API, PARTNER);
        save(a, API, with(PARTNER, "path", "/v2"));
        assertNull(read(a, API).json().getJsonObject("draft").getValue("consent"));
        tamperBody(API, body(with(PARTNER, "proxy", "forged.example:1")));
        tamperHistoryBody(API, 1, body(with(PARTNER, "proxy", "forged.example:1")));
        JsonObject needs = read(a, API).json().getJsonObject("draft").getJsonObject("consent");
        assertEquals(2, needs.getJsonArray("sends").size(), "nothing verified sent a pair");
        refused(409, "consent-needed", () -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
    }

    @Test
    void anActivationOrAConsentWhileALiveNodeLacksTheKeyIsKeysDiffer() {
        Node a = node("a");
        node("b", K2, null);
        save(a, API, PARTNER);
        save(a, FILES, PLAIN);
        refused(409, "keys-differ", () -> a.store.write(SECRETS, API, new Change.Consent(etag(a, API),
                Optional.of(read(a, API).json().getJsonObject("draft").getJsonObject("consent").getString("digest")))));
        refused(409, "keys-differ", () -> a.store.write(BOTH, FILES, new Change.Activate(etag(a, FILES), Optional.empty(), Optional.empty())));
        assertEquals(0, read(a, FILES).json().getInteger("version"));
        assertNull(read(a, API).json().getJsonObject("draft").getJsonObject("consent").getValue("given"));
        assertTrue(audited("config.activate").isEmpty());
        assertTrue(audited("config.consent").isEmpty());
    }

    @Test
    void bindingAgainUnderANewKeyKeepsWhatVerifiesAndClearsWhatDoesNot() {
        Node a = node("a");
        Node b = node("b");
        partnerSecrets(a);
        inForce(a, API, PLAIN);
        inForce(a, FILES, PLAIN);
        Ref waiting = Ref.connection("acme/waiting");
        save(a, waiting, PARTNER);
        consent(a, SECRETS, waiting);
        tamperBody(FILES, body(with(PLAIN, "url", "https://forged.example/api")));
        Ref forged = Ref.connection("acme/forged");
        save(a, forged, PARTNER);
        consent(a, SECRETS, forged);
        JsonObject forgedConsent = consentOf(forged);
        putConsent(forged, forgedConsent.copy().put("tag", Base64.getEncoder().encodeToString(new byte[32])));
        Ref kept = Ref.connection("acme/kept");
        inForce(a, kept, PARTNER);
        inForce(a, kept, with(PARTNER, "url", "https://second.example/api"));
        tamperHistoryBody(kept, 1, body(with(PARTNER, "url", "https://forged.example/api")));
        String underK1 = read(a, API).json().getJsonObject("inForce").getString("keyId");
        restart(a, K2, K1);
        restart(b, K2, K1);
        a.tick();
        b.tick();
        for (int i = 0; i < 3; i++) {
            a.tick();
            b.tick();
        }
        JsonObject api = read(b, API).json().getJsonObject("inForce");
        assertNotEquals(underK1, api.getString("keyId"), "bound under the new key");
        assertEquals("ok", api.getString("binding"));
        JsonObject files = read(b, FILES).json().getJsonObject("inForce");
        assertEquals("fails", files.getString("binding"), "a body that did not verify is not blessed");
        assertEquals(underK1, files.getString("keyId"), "its key id is kept");
        assertNotNull(read(b, waiting).json().getJsonObject("draft").getJsonObject("consent").getValue("given"));
        assertTrue(captured.stream().anyMatch(w -> w.contains("acme/files") && w.contains("does not verify")), captured.toString());
        assertNull(read(b, forged).json().getJsonObject("draft").getJsonObject("consent").getValue("given"), "a consent that did not verify is not blessed");
        assertEquals(forgedConsent.getString("keyId"), consentOf(forged).getString("keyId"), "its key id is kept");
        assertTrue(captured.stream().anyMatch(w -> w.contains("acme/forged") && w.contains("does not verify")), captured.toString());
        assertTrue(captured.stream().anyMatch(w -> w.contains("acme/kept") && w.contains("does not verify")), captured.toString());
        restart(a, K2, null);
        restart(b, K2, null);
        ConfigStore.State state = b.store.state(ConfigStore.Held.nothing());
        assertEquals(List.of(API, kept), state.changed().stream().map(ConfigStore.InForce::ref).toList());
        assertEquals(List.of(FILES), state.refused().objects());
        save(a, API, with(PLAIN, "path", "/v2"));
        assertNull(read(a, API).json().getJsonObject("draft").getValue("consent"));
        activate(a, waiting);
        refused(409, "consent-needed", () -> a.store.write(CONNECTIONS, forged, new Change.Activate(etag(a, forged), Optional.empty(), Optional.empty())));
        assertNotNull(save(a, kept, with(PARTNER, "url", "https://forged.example/api")).json().getJsonObject("draft").getValue("consent"),
                "an activation of the history that did not verify sent nothing, under any key");
    }

    @Test
    void bindingAgainClearsATagOnAHistoryRowOfAnotherChangeAndThePreviousKeyIsRetired() {
        Node a = node("a");
        inForce(a, API, PLAIN);
        bindChange(API, "save");
        restart(a, K2, K1);
        for (int i = 0; i < 4; i++) a.tick();
        JsonObject key = await(a.secrets.list()).getJsonObject("key");
        assertEquals(0L, key.getLong("rowsUnderAnotherKey"), "no row is left under the previous key");
        assertFalse(key.getBoolean("previousSet"), "the previous key is retired");
        assertTrue(a.warnings.stream().anyMatch(w -> w.contains("acme/api") && w.contains("a save") && w.contains("cleared")), a.warnings.toString());
        assertEquals("ok", read(a, API).json().getJsonObject("inForce").getString("binding"), "the body in force is bound again");
    }

    @Test
    void idsNearTheEndsOfTheRangeBindExactlyAndADrawAnotherRowHoldsIsDrawnAgain() {
        Node a = node("a");
        a.random.script(Long.MAX_VALUE, Long.MIN_VALUE);   // the incarnation and the draft id of the first save
        save(a, API, PLAIN);
        a.random.script(Long.MIN_VALUE + 1);               // the activation
        activate(a, API);
        assertTrue(read(a, API).run().startsWith(Long.toHexString(Long.MAX_VALUE) + "."), read(a, API).run());
        assertEquals("ok", read(a, API).json().getJsonObject("inForce").getString("binding"));
        String underK1 = read(a, API).json().getJsonObject("inForce").getString("keyId");
        restart(a, K2, K1);
        for (int i = 0; i < 4; i++) a.tick();
        restart(a, K2, null);
        JsonObject api = read(a, API).json().getJsonObject("inForce");
        assertNotEquals(underK1, api.getString("keyId"), "bound again under the new key");
        assertEquals("ok", api.getString("binding"), "ids at the ends of the range are bound and verified as they are");
        assertEquals(List.of(API), a.store.state(ConfigStore.Held.nothing()).changed().stream().map(ConfigStore.InForce::ref).toList());
        a.random.script(Long.MAX_VALUE, Long.MIN_VALUE + 1);   // the incarnation and the activation acme/api holds
        save(a, FILES, PLAIN);
        String incarnation = read(a, FILES).run().split("\\.")[0];
        assertNotEquals(Long.toHexString(Long.MAX_VALUE), incarnation, "an incarnation another row holds is drawn again");
        assertNotEquals(Long.toHexString(Long.MIN_VALUE + 1), incarnation, "an activation another row holds is drawn again");
    }

    @Test
    void aBindingTellsVersion1WithFormat12FromVersion11WithFormat2() {
        JsonObject body = body(PLAIN);
        assertNotEquals(Jcs.write(ConfigObjects.bodyArray(API, 5L, 1, 7L, 12, body)), Jcs.write(ConfigObjects.bodyArray(API, 5L, 11, 7L, 2, body)));
        assertNotEquals(Jcs.write(ConfigObjects.bodyArray(Ref.connection("a/bc"), 5L, 1, 7L, 1, body)),
                Jcs.write(ConfigObjects.bodyArray(Ref.connection("a/b"), 5L, 1, 7L, 1, body)));
    }

    // ------------------------------------------------------------------------------------------------- activation

    @Test
    void anActivationIncompleteForEveryDirectionIsRefusedNamingEachFieldAndNoValue() {
        Node a = node("a");
        secret(a, "plain.value", "the-plain-value");
        save(a, API, values("path", "/x", "token", "secret://not.set"));
        ConfigRefusal r = refused(() -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        assertEquals(422, r.status());
        assertEquals("incomplete", r.code());
        JsonArray lines = r.detail().getJsonArray("lines");
        JsonObject required = new JsonObject().put("field", "url").put("code", "required").put("message", "is required").put("text", "required")
                .put("values", new JsonObject()).put("refs", new JsonObject());
        assertTrue(lines.contains(required.copy().put("direction", "out")), lines.encode());
        assertTrue(lines.contains(required.copy().put("direction", "in")), lines.encode());
        assertTrue(lines.contains(new JsonObject().put("field", "token").put("code", "not-set").put("direction", "out")), lines.encode());
        for (Object line : lines) {
            Set<String> parts = ((JsonObject) line).getString("code").equals("not-set") ? Set.of("field", "code", "direction")
                    : Set.of("field", "code", "direction", "message", "text", "values", "refs");
            assertEquals(parts, ((JsonObject) line).fieldNames(), line.toString());
        }
        assertFalse(r.detail().containsKey("names"), "no line names a setting or a choice");
    }

    @Test
    void anIncompleteLineNamesTheSettingsAndChoicesItDependsOnAndTheRefusalTheirNames() {
        Node a = node("a");
        Ref pick = Ref.connection("acme/pick");
        save(a, pick, "pick", values("host", "files.example", "mode", "move"));
        ConfigRefusal r = refused(() -> a.store.write(CONNECTIONS, pick, new Change.Activate(etag(a, pick), Optional.empty(), Optional.empty())));
        assertEquals("incomplete", r.code());
        assertEquals(new JsonArray().add(new JsonObject().put("field", "target").put("code", "required").put("message", "is required when mode is move")
                .put("text", "requiredWhen").put("values", new JsonObject().put("field", "mode").put("value", "move"))
                .put("refs", new JsonObject()
                        .put("field", new JsonObject().put("kind", "setting").put("key", "mode").put("scheme", "pick").put("form", "connection"))
                        .put("value", new JsonObject().put("kind", "choice").put("key", "move").put("field", "mode").put("scheme", "pick").put("form", "connection")))
                .put("direction", "out")), r.detail().getJsonArray("lines"));
        assertEquals(new JsonObject()
                .put("setting:pick:connection:mode", new JsonObject().put("label", "Mode").put("labelKey", "pick.field.mode.label"))
                .put("choice:pick:connection:mode:move", new JsonObject().put("label", "Mode").put("labelKey", "pick.field.mode.label")
                        .put("choiceLabel", "Move").put("choiceLabelKey", "pick.field.mode.choice.move")), r.body().getJsonObject("names"));
    }

    @Test
    void aSaveTheFormRefusesCarriesTheCheckProblemAndTheNamesOfItsRefs() {
        Node a = node("a");
        Ref pick = Ref.connection("acme/pick");
        ConfigRefusal r = refused(() -> save(a, pick, "pick", values("host", "files.example", "mode", "copy")));
        assertEquals("422 invalid values.mode", r.status() + " " + r.code() + " " + r.values().getString("field"));
        assertEquals("values.mode: must be one of keep, move", r.getMessage(), "the English as before");
        JsonObject problem = r.body().getJsonObject("problem");
        assertEquals("choice", problem.getString("text"));
        assertEquals(new JsonObject().put("choices", new JsonArray().add("keep").add("move")), problem.getJsonObject("values"));
        assertEquals(new JsonObject().put("kind", "choices").put("keys", new JsonArray().add("keep").add("move")).put("field", "mode")
                .put("scheme", "pick").put("form", "connection"), problem.getJsonObject("refs").getJsonObject("choices"));
        assertEquals(Set.of("choice:pick:connection:mode:keep", "choice:pick:connection:mode:move"), r.body().getJsonObject("names").fieldNames());
    }

    @Test
    void aSecretOfAKindItsFieldDoesNotTakeIsIncomplete() {
        Node a = node("a");
        secret(a, "files.password", "a-plain-value");
        save(a, FILES, "sftp", values("host", "files.example", "password", "secret://files.password"));
        ConfigRefusal r = refused(() -> a.store.write(CONNECTIONS, FILES, new Change.Activate(etag(a, FILES), Optional.empty(), Optional.empty())));
        assertEquals("incomplete", r.code());
        assertTrue(r.detail().getJsonArray("lines").contains(new JsonObject().put("field", "password").put("code", "kind").put("direction", "out")),
                r.detail().encode());
        credentials(a, "files.login", "files", "the-password");
        save(a, FILES, "sftp", values("host", "files.example", "password", "secret://files.login"));
        activate(a, BOTH, FILES);
    }

    @Test
    void anActivationThatLeavesAUseUnservedNeedsTheDigestOfTheUsesAsTheyAre() {
        Node a = node("a");
        inForce(a, API, PLAIN);
        use("pkg/inbound", "receive", "acme/api", "web", "in", false);
        save(a, API, with(PLAIN, "inbox", null));
        ConfigRefusal r = refused(() -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        assertEquals(409, r.status());
        assertEquals("in-use", r.code());
        String digest = r.detail().getString("digest");
        JsonObject unserved = r.detail().getJsonArray("uses").getJsonObject(0);
        assertEquals(Set.of("flow", "path", "labels", "direction", "address", "lacks"), unserved.fieldNames(), "a use names its step by its path and labels: " + unserved);
        assertEquals("pkg/inbound", unserved.getString("flow"));
        assertEquals("incomplete", unserved.getJsonArray("lacks").getJsonObject(0).getString("lacks"));
        use("pkg/second", "receive", "acme/api", "web", "in", false);
        ConfigRefusal again = refused(() -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.of(digest), Optional.empty())));
        assertEquals("in-use", again.code(), "a deploy changed the uses after the refusal");
        String confirmed = again.detail().getString("digest");
        assertNotEquals(digest, confirmed);
        write(a, CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.of(confirmed), Optional.empty()));
        assertEquals(confirmed, audited("config.activate").getLast().getJsonObject("detail").getString("confirm"));
    }

    @Test
    @Tag("1.7") @Tag("R1.14")
    void aRefusalAnswersTheUsesInTheOrderOfTheAnswerAndOneDigestWhateverOrderTheyWereDeployedIn() {
        Node a = node("a");
        inForceBound(a, API, body(PLAIN).put("mock", new JsonObject().put("reply", "echo")));
        inForceBound(a, FILES, body(PLAIN).put("mock", new JsonObject().put("reply", "echo")));
        write(a, CONNECTIONS, ACME, new Change.SaveSystem(etag(a, ACME), "ACME"));
        use("pkg/z", "receive", API.key(), "web", "in", false);
        use("pkg/y", "receive", API.key(), "web", "in", false);
        use("pkg/a", "send", FILES.key(), "web", "out", true);
        save(a, API, with(PLAIN, "inbox", null));
        ConfigRefusal activation = refused(() -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        assertEquals("in-use", activation.code(), activation.getMessage());
        assertEquals(flows(read(a, API).json().getJsonObject("usedBy").getJsonArray("flows")), flows(activation.detail().getJsonArray("uses")),
                "an activation that leaves every use of the connection unserved answers them in the answer's order");
        unuse(API.key());
        use("pkg/y", "receive", API.key(), "web", "in", false);
        use("pkg/z", "receive", API.key(), "web", "in", false);
        ConfigRefusal again = refused(() -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        assertEquals(activation.detail(), again.detail(), "the same uses deployed in another order");
        write(a, CONNECTIONS, API, new Change.Discard(etag(a, API)));
        a.store.writeMocks(CONNECTIONS, new Change.Mocks(false, true, Optional.empty()));
        ConfigRefusal mocks = refused(() -> a.store.writeMocks(CONNECTIONS, new Change.Mocks(true, false, Optional.empty())));
        assertEquals("in-use", mocks.code(), mocks.getMessage());
        JsonArray system = read(a, ACME).json().getJsonObject("usedBy").getJsonArray("flows");
        assertEquals(flows(system), flows(mocks.detail().getJsonArray("uses")), "mocks turned off under every use of the system's two mocked connections");
        assertEquals(connections(system), connections(mocks.detail().getJsonArray("uses")));
        unuse(FILES.key());
        unuse(API.key());
        use("pkg/a", "send", FILES.key(), "web", "out", true);
        use("pkg/z", "receive", API.key(), "web", "in", false);
        use("pkg/y", "receive", API.key(), "web", "in", false);
        ConfigRefusal mocksAgain = refused(() -> a.store.writeMocks(CONNECTIONS, new Change.Mocks(true, false, Optional.empty())));
        assertEquals(mocks.detail(), mocksAgain.detail(), "the same uses deployed in another order");
    }

    /** Each use's flow, step path and direction, in the order given. */
    private static List<String> flows(JsonArray uses) {
        return uses.stream().map(u -> (JsonObject) u).map(u -> u.getString("flow") + " " + u.getString("path") + " " + u.getString("direction")).toList();
    }

    /** Each use's connection, in the order given. */
    private static List<String> connections(JsonArray uses) {
        return uses.stream().map(u -> ((JsonObject) u).getString("connection")).toList();
    }

    @Test
    void aConfirmationOfOneConnectionIsRefusedForAnotherWhoseUsesTieOnFlowStepDirectionAndAddress() {
        Node a = node("a");
        Ref other = Ref.connection("acme/second");
        inForce(a, API, PLAIN);
        inForce(a, other, PLAIN);
        use("pkg/inbound", "receive", API.key(), "web", "in", false);
        use("pkg/inbound", "receive", other.key(), "web", "in", false);
        save(a, API, with(PLAIN, "inbox", null));
        save(a, other, with(PLAIN, "inbox", null));
        ConfigRefusal forA = refused(() -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        assertEquals("in-use", forA.code(), forA.getMessage());
        ConfigRefusal forB = refused(() -> a.store.write(CONNECTIONS, other, new Change.Activate(etag(a, other),
                Optional.of(forA.detail().getString("digest")), Optional.empty())));
        assertEquals(409, forB.status(), forB.getMessage());
        assertEquals("in-use", forB.code());
        assertEquals(forA.detail().getJsonArray("uses"), forB.detail().getJsonArray("uses"), "the uses each refusal shows are alike");
        assertNotEquals(forA.detail().getString("digest"), forB.detail().getString("digest"), "each digest is bound to its object");
        write(a, CONNECTIONS, other, new Change.Activate(etag(a, other), Optional.of(forB.detail().getString("digest")), Optional.empty()));
        write(a, CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.of(forA.detail().getString("digest")), Optional.empty()));
    }

    @Test
    void aConfirmationIsRefusedWhenWhatAUseWouldLackChanged() {
        Node a = node("a");
        inForce(a, API, with(PLAIN, "allowedHosts", List.of("cdn.example")));
        use("pkg/inbound", "receive", API.key(), "web", "in", true);
        save(a, API, with(with(PLAIN, "allowedHosts", List.of("cdn.example")), "inbox", null));
        ConfigRefusal incomplete = refused(() -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        assertEquals("in-use", incomplete.code(), incomplete.getMessage());
        assertEquals("incomplete", incomplete.detail().getJsonArray("uses").getJsonObject(0).getJsonArray("lacks").getJsonObject(0).getString("lacks"));
        save(a, API, with(PLAIN, "allowedHosts", List.of()));
        ConfigRefusal hosts = refused(() -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API),
                Optional.of(incomplete.detail().getString("digest")), Optional.empty())));
        assertEquals("in-use", hosts.code(), "the same use now lacks something else");
        assertEquals("allowedHosts", hosts.detail().getJsonArray("uses").getJsonObject(0).getJsonArray("lacks").getJsonObject(0).getString("lacks"));
        assertNotEquals(incomplete.detail().getString("digest"), hosts.detail().getString("digest"));
        write(a, CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.of(hosts.detail().getString("digest")), Optional.empty()));
    }

    @Test
    void aRemovalOrAnEmptiedAllowedHostsOfAUsedConnectionNeedsTheDigest() {
        Node a = node("a");
        inForce(a, API, with(PLAIN, "allowedHosts", List.of("cdn.example")));
        use("pkg/outbound", "send", "acme/api", "web", "out", true);
        save(a, API, with(PLAIN, "allowedHosts", List.of()));
        ConfigRefusal hosts = refused(() -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        assertEquals("in-use", hosts.code());
        assertEquals("allowedHosts", hosts.detail().getJsonArray("uses").getJsonObject(0).getJsonArray("lacks").getJsonObject(0).getString("lacks"));
        write(a, CONNECTIONS, API, new Change.Discard(etag(a, API)));
        write(a, CONNECTIONS, API, new Change.Remove(etag(a, API)));
        ConfigRefusal removal = refused(() -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        assertEquals("in-use", removal.code());
        assertEquals("removed", removal.detail().getJsonArray("uses").getJsonObject(0).getJsonArray("lacks").getJsonObject(0).getString("lacks"));
        String run = read(a, API).run();
        ConfigStore.ObjectView removed = write(a, CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.of(removal.detail().getString("digest")),
                Optional.empty()));
        assertTrue(removed.json().getJsonObject("inForce").getBoolean("removed"));
        assertNotEquals(run, removed.run(), "a removal ends its stops and starts");
        refused(409, "not-set", () -> a.store.write(CONNECTIONS, API, new Change.Stop(removed.run())));
        assertTrue(a.store.state(ConfigStore.Held.nothing()).changed().isEmpty());
    }

    @Test
    void anAdapterOtherThanARecordedUseNamesIsRefusedAtTheSaveAndAtTheActivation() {
        Node a = node("a");
        save(a, API, PLAIN);
        use("billing/pull", "files", API.key(), "sftp", "out", false);
        ConfigRefusal activation = refused(() -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        assertEquals("409 adapter-differs", activation.status() + " " + activation.code(), activation.getMessage());
        assertTrue(activation.getMessage().endsWith("but the flow billing/pull step 'files' uses it with the adapter sftp"), activation.getMessage());
        assertEquals("sftp", activation.values().getString("deployed"), "the adapter the use names");
        refused(409, "adapter-differs", () -> a.store.write(CONNECTIONS, API, new Change.Save(etag(a, API), "web", with(PLAIN, "path", "/v2"),
                Optional.empty())));
        save(a, API, "sftp", values("host", "files.example"));
        activate(a, API);
    }

    @Test
    void aMockedBodyIsRefusedWhereMocksAreNotAllowedAndNotYetActivatedWhereTheyAre() {
        Node a = node("a");
        write(a, CONNECTIONS, API, new Change.Save(etag(a, API), "web", PLAIN, Optional.of(new Change.Mock("echo", Optional.of("50ms"),
                Optional.empty()))));
        refused(409, "mocks-refused", () -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        a.store.writeMocks(CONNECTIONS, new Change.Mocks(false, true, Optional.empty()));
        refused(422, "invalid", () -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
    }

    @Test
    void mocksAreTurnedOffOnlyWithTheMockedUsedConnectionsConfirmedAndOnWithout() {
        Node a = node("a");
        Node b = node("b");
        ConfigStore.Held held = holding(b.store.state(ConfigStore.Held.nothing()));
        a.store.writeMocks(CONNECTIONS, new Change.Mocks(false, true, Optional.empty()));
        assertTrue(b.store.state(held).mocksAllowed());
        assertFalse(b.store.state(held).generation() == held.generation(), "the switch is a change every node reads");
        refused(412, "changed", () -> b.store.writeMocks(CONNECTIONS, new Change.Mocks(false, true, Optional.empty())));
        inForceBound(a, API, body(PLAIN).put("mock", new JsonObject().put("reply", "echo")));
        use("pkg/outbound", "send", "acme/api", "web", "out", false);
        Object bound = snapshot();
        tamperBody(API, body(PLAIN).put("mock", new JsonObject().put("reply", "empty")));
        a.store.writeMocks(CONNECTIONS, new Change.Mocks(true, false, Optional.empty()));
        assertFalse(b.store.state(held).mocksAllowed(), "a mocked body whose binding does not verify is in no snapshot, so it counts for nothing");
        setBack(bound);
        assertTrue(b.store.state(held).mocksAllowed());
        ConfigRefusal r = refused(() -> a.store.writeMocks(CONNECTIONS, new Change.Mocks(true, false, Optional.empty())));
        assertEquals("in-use", r.code());
        assertEquals("acme/api", r.detail().getJsonArray("uses").getJsonObject(0).getString("connection"));
        a.store.writeMocks(CONNECTIONS, new Change.Mocks(true, false, Optional.of(r.detail().getString("digest"))));
        assertFalse(b.store.state(held).mocksAllowed());
        List<JsonObject> audit = audited("config.mocks");
        assertEquals(List.of(true, false, false), audit.stream().map(x -> x.getJsonObject("detail").getBoolean("allowed")).toList());
        assertEquals("config/mocks", audit.getFirst().getString("subject"));
    }

    @Test
    void anInstanceNameInUseIsChangedAndItsRemovalRefused() {
        Node a = node("a");
        write(a, CONNECTIONS, ACME, new Change.SaveSystem(etag(a, ACME), "Acme Corp"));
        activate(a, ACME);
        use("pkg/outbound", "send", "acme/api", "web", "out", false);
        write(a, CONNECTIONS, ACME, new Change.SaveSystem(etag(a, ACME), "Acme Corporation"));
        assertEquals("Acme Corporation", activate(a, ACME).json().getJsonObject("inForce").getString("instanceName"));
        write(a, CONNECTIONS, ACME, new Change.Remove(etag(a, ACME)));
        ConfigRefusal r = refused(() -> a.store.write(CONNECTIONS, ACME, new Change.Activate(etag(a, ACME), Optional.empty(), Optional.empty())));
        assertEquals(409, r.status());
        assertEquals("name-in-use", r.code());
        assertEquals(new JsonArray().add("pkg/outbound"), r.detail().getJsonArray("flows"));
    }

    @Test
    void anAuditRowNotWrittenChangesNothing() {
        Node a = node("a");
        save(a, API, PLAIN);
        String etag = etag(a, API);
        auditFails(true);
        try {
            refused(503, "audit-unavailable", () -> a.store.write(CONNECTIONS, API, new Change.Activate(etag, Optional.empty(), Optional.empty())));
        } finally {
            auditFails(false);
        }
        assertEquals(etag, etag(a, API));
        assertEquals(0, read(a, API).json().getInteger("version"));
        assertTrue(a.store.state(ConfigStore.Held.nothing()).changed().isEmpty());
        activate(a, API);
    }

    // ------------------------------------------------------------------------------------------------- the history

    @Test
    void aNoteIsKeptInTheHistoryAndTheAuditAndOneOver200CharactersRefused() {
        Node a = node("a");
        save(a, API, PLAIN);
        refused(422, "invalid", () -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.of("n".repeat(201)))));
        write(a, CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.of("commit 1a2b3c")));
        JsonObject row = history(a, API).getFirst();
        assertEquals("commit 1a2b3c", row.getString("note"));
        assertEquals(1, row.getInteger("version"));
        assertEquals("session", row.getString("via"));
        assertEquals("commit 1a2b3c", audited("config.activate").getFirst().getJsonObject("detail").getString("note"));
    }

    @Test
    void aNoteHoldingUPlus0000IsRefusedNamingTheNoteAtAnActivationAndAnImport() {
        Node a = node("a");
        save(a, API, PLAIN);
        ConfigRefusal activation = refused(() -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(),
                Optional.of("commit\0 1a2b3c"))));
        assertEquals(422, activation.status(), activation.getMessage());
        assertEquals("invalid", activation.code());
        assertEquals("note", activation.values().getString("field"));
        assertEquals(0, a.store.read(API).json().getInteger("version"), "nothing went in force");
        Ref created = Ref.connection("acme/new2");
        List<ConfigStore.File> files = List.of(plainFile(created));
        ConfigRefusal imported = refused(() -> a.store.importWrite(CONNECTIONS, EVERY_KIND, EVERYTHING, files, dryRunExpect(a, EVERYTHING, files),
                Optional.of("from\0 staging")));
        assertEquals(422, imported.status(), imported.getMessage());
        assertEquals("invalid", imported.code());
        assertEquals("note", imported.values().getString("field"));
        refused(404, "not-found", () -> a.store.read(created));
        assertTrue(audited("config.activate").isEmpty() && audited("config.import").isEmpty(), "no audit row");
    }

    @Test
    void theHistoryNamesASecretFieldByItsReferenceAndPagesNewestFirst() {
        Node a = node("a");
        partnerSecrets(a);
        inForce(a, API, PARTNER);
        save(a, API, with(PARTNER, "path", "/v2"));
        save(a, API, with(PARTNER, "path", "/v3"));
        List<JsonObject> all = history(a, API);
        assertEquals(List.of("save", "save", "activate", "save"), all.stream().map(h -> h.getString("change")).toList());
        JsonArray diff = all.get(3).getJsonArray("diff");
        assertTrue(diff.contains(new JsonObject().put("field", "values.token").putNull("from").put("to", "secret://partner.token")), diff.encode());
        ConfigStore.Page<ConfigStore.HistoryRow> first = a.store.history(API, OptionalLong.empty(), 2);
        assertEquals(2, first.items().size());
        ConfigStore.Page<ConfigStore.HistoryRow> second = a.store.history(API, OptionalLong.of(Long.parseLong(first.next().orElseThrow())), 2);
        assertEquals(List.of("activate", "save"), second.items().stream().map(h -> h.json().getString("change")).toList());
        assertEquals(Optional.empty(), second.next());
        refused(400, "bad-request", () -> a.store.history(API, OptionalLong.empty(), 0));
    }

    @Test
    void aBusyObjectKeepsItsNewestActivationsThroughItsStopsAndStarts() {
        Node a = node("a");
        a.store.limits(new ConfigObjects.Limits(ConfigObjects.MAX_CONNECTIONS, ConfigObjects.MAX_SYSTEMS, 10, 3));
        inForce(a, API, PLAIN);
        for (int i = 0; i < 12; i++) {
            write(a, CONNECTIONS, API, new Change.Stop(read(a, API).run()));
            write(a, CONNECTIONS, API, new Change.Start(read(a, API).run()));
        }
        assertEquals(10, historyRows(API));
        assertTrue(history(a, API).stream().anyMatch(h -> h.getString("change").equals("activate")), "the activation is kept");
        ConfigStore.ObjectView back = write(a, CONNECTIONS, API, new Change.GoBack(etag(a, API), 1));
        assertNull(back.json().getValue("draft"), "going back to the version in force is no draft");
    }

    // ------------------------------------------------------------------------------------------------- the database set back

    @Test
    void goingBackToAVersionThatTwoKeptActivationsCarryIsRefusedAndWritesNothing() {
        Node a = node("a");
        inForce(a, API, PLAIN);
        Object before = snapshot();
        ConfigStore.ObjectView lost = inForce(a, API, with(PLAIN, "path", "/v2"));
        setBackKeepingHistory(before);
        ConfigStore.ObjectView again = inForce(a, API, with(PLAIN, "path", "/v3"));
        assertEquals(2, again.json().getJsonObject("inForce").getInteger("version"));
        assertNotEquals(lost.json().getString("activation"), again.json().getString("activation"));
        assertEquals(List.of(2, 2, 1), history(a, API).stream().filter(h -> h.getString("change").equals("activate"))
                .map(h -> h.getInteger("version")).toList(), "two kept activations of version 2, each bound as it was activated");
        save(a, API, with(PLAIN, "path", "/draft"));
        refusedAsItWas(a, API, 409, "binding-fails", () -> a.store.write(CONNECTIONS, API, new Change.GoBack(etag(a, API), 2)));
        ConfigRefusal r = refused(() -> a.store.write(CONNECTIONS, API, new Change.GoBack(etag(a, API), 2)));
        assertEquals(new JsonObject().put("kind", "connection").put("key", API.key()).put("version", 2), r.values(), r.getMessage());
        ConfigStore.ObjectView back = write(a, CONNECTIONS, API, new Change.GoBack(etag(a, API), 1));
        assertNull(back.json().getJsonObject("draft").getJsonObject("values").getValue("path"), "version 1 is kept once and is copied");
    }

    @Test
    void aDatabaseSetBackIsSeenByEveryNodeAndAnActivationToTheSameVersionNumberIsANewActivation() {
        Node a = node("a");
        Node b = node("b");
        inForce(a, API, PLAIN);
        Object before = snapshot();
        ConfigStore.ObjectView second = inForce(a, API, with(PLAIN, "path", "/v2"));
        ConfigStore.Held held = holding(b.store.state(ConfigStore.Held.nothing()));
        setBack(before);
        ConfigStore.State back = b.store.state(held);
        assertFalse(back.current(), "a node on the other side of a set back does not hold the store");
        assertEquals(1, read(b, API).json().getJsonObject("inForce").getInteger("version"));
        assertEquals(body(PLAIN), back.changed().getFirst().body());
        ConfigStore.Held afterSetBack = holding(back);
        ConfigStore.ObjectView again = inForce(a, API, with(PLAIN, "path", "/v2"));
        assertEquals(2, again.json().getJsonObject("inForce").getInteger("version"));
        assertNotEquals(second.json().getString("activation"), again.json().getString("activation"), "an activation's id is never drawn again");
        assertFalse(b.store.state(held).current(), "the node that held the version 2 before the set back takes the new one");
        assertNotEquals(held.objects().get(API).activation(), b.store.state(held).changed().getFirst().activation());
        assertFalse(b.store.state(afterSetBack).current());
    }

    @Test
    void aRowDeletedInTheDatabaseIsGoneFromEveryNodesState() {
        Node a = node("a");
        Node b = node("b");
        inForce(a, API, PLAIN);
        ConfigStore.Held held = holding(b.store.state(ConfigStore.Held.nothing()));
        deleteRow(API);
        inForce(a, FILES, PLAIN);
        ConfigStore.State state = b.store.state(held);
        assertEquals(Set.of(API), state.gone());
        refused(404, "not-found", () -> b.store.read(API));
    }

    // ------------------------------------------------------------------------------------------------- export and import

    static final Set<Ref.Kind> EVERY_KIND = EnumSet.allOf(Ref.Kind.class);
    static final ConfigStore.Scope EVERYTHING = ConfigStore.Scope.everything();

    /** The text of the file of the connection {@code ref}: the envelope of format 1, then {@code rest}. */
    static String connectionFile(Ref ref, String rest) {
        return "schemaVersion: 2\nkind: environment.connection\nkey: " + ref.key() + "\nname: " + nameOf(ref) + "\n" + rest;
    }

    static ConfigStore.File file(Ref ref, String rest) {
        return new ConfigStore.File(ConfigFiles.path(ref), connectionFile(ref, rest));
    }

    /** A web connection's file with the url and inbox of {@link #PLAIN} and {@code more} lines of values. */
    static ConfigStore.File plainFile(Ref ref, String... more) {
        StringBuilder values = new StringBuilder("adapter: web\nvalues:\n  url: https://plain.example/api\n  inbox: /in\n");
        for (String line : more) values.append("  ").append(line).append('\n');
        return file(ref, values.toString());
    }

    ConfigStore.Export exported(Node n, ConfigStore.Scope scope) {
        ConfigStore.Export e = n.store.export(scope);
        e.files().forEach(f -> captured.add(f.text()));
        return e;
    }

    JsonObject dryRun(Node n, ConfigStore.Scope scope, List<ConfigStore.File> files) {
        JsonObject plan = n.store.importCheck(EVERY_KIND, scope, files).json();
        captured.add(plan.encode());
        return plan;
    }

    /** The dry run of {@code files} that {@code n} refuses with 422 {@code code}. */
    JsonObject problems(Node n, ConfigStore.Scope scope, List<ConfigStore.File> files, String code) {
        ConfigRefusal r = refused(() -> n.store.importCheck(EVERY_KIND, scope, files));
        assertEquals(422, r.status(), r.getMessage());
        assertEquals(code, r.code(), r.getMessage());
        return r.detail();
    }

    JsonObject imported(Node n, ConfigStore.Scope scope, List<ConfigStore.File> files, Optional<String> note) {
        String expect = dryRun(n, scope, files).getString("expect");
        JsonObject answer = n.store.importWrite(CONNECTIONS, EVERY_KIND, scope, files, expect, note).json();
        captured.add(answer.encode());
        return answer;
    }

    static List<String> codes(JsonObject plan) {
        return plan.getJsonArray("problems").stream().map(p -> ((JsonObject) p).getString("code")).toList();
    }

    static JsonObject object(JsonObject plan, Ref ref) {
        for (Object o : plan.getJsonArray("objects")) {
            JsonObject j = (JsonObject) o;
            if (j.getString("kind").equals(ref.kind().id()) && j.getString("key").equals(ref.key())) return j;
        }
        throw new AssertionError(ref + " is not among the objects: " + plan.encode());
    }

    static List<String> keys(JsonArray refs) {
        return refs.stream().map(o -> ((JsonObject) o).getString("kind") + "/" + ((JsonObject) o).getString("key")).toList();
    }

    @Test
    void anExportImportsBackUnchangedAndItsFilesHoldNoSecretValueNorADefault() {
        Node a = node("a");
        partnerSecrets(a);
        await(MemorySecretStores.keyPair(a.secrets, "client.key"));
        inForce(a, API, with(PARTNER, "timeoutMs", 30_000));
        Ref tls = Ref.connection("acme/tls");
        ConfigStore.ObjectView saved = save(a, tls, "tls", values("host", "tls.example", "key", "secret://client.key"));
        if (saved.json().getJsonObject("draft").getValue("consent") != null) consent(a, SECRETS, tls);
        activate(a, tls);
        write(a, CONNECTIONS, ACME, new Change.SaveSystem(etag(a, ACME), "ACME production"));
        activate(a, ACME);
        save(a, FILES, "sftp", values("host", "sftp.example"));

        ConfigStore.Export export = exported(a, EVERYTHING);
        assertEquals(List.of("connection/acme/api.yaml", "connection/acme/tls.yaml", "system/acme.yaml"),
                export.files().stream().map(ConfigStore.File::path).toList(), "only what is in force, a draft never");
        assertEquals(List.of(), export.refused());
        String api = export.files().get(0).text();
        assertFalse(api.contains("timeoutMs"), "a value at its default is left out: " + api);
        assertTrue(api.contains("  token: secret://partner.token\n"), api);
        assertTrue(api.contains("secrets:\n  partner.pin:\n    kind: value\n  partner.token:\n    kind: value\n"), api);
        String key = export.files().get(1).text();
        assertTrue(key.contains("  client.key:\n    kind: key-pair\n    algorithm: "), key);
        assertTrue(key.contains("    fingerprint: "), key);
        assertEquals("schemaVersion: 2\nkind: environment.system\nkey: acme\nname: Name of acme\ninstanceName: ACME production\n",
                export.files().get(2).text());

        Map<Ref, String> etags = Map.of(API, etag(a, API), tls, etag(a, tls), ACME, etag(a, ACME));
        int apiHistory = historyRows(API);
        JsonObject plan = dryRun(a, EVERYTHING, export.files());
        assertEquals(List.of(), codes(plan));
        for (Ref ref : etags.keySet()) {
            assertEquals("unchanged", object(plan, ref).getString("change"), plan.encode());
            assertTrue(object(plan, ref).getBoolean("inForce"), plan.encode());
            assertEquals(new JsonArray(), object(plan, ref).getJsonArray("fields"));
        }
        assertEquals(List.of("connection/acme/files"), keys(plan.getJsonArray("unnamed")), "a draft no file names");
        JsonObject answer = imported(a, EVERYTHING, export.files(), Optional.empty());
        for (Ref ref : etags.keySet()) {
            assertEquals(etags.get(ref), etag(a, ref), "an unchanged object is not written: " + ref);
            assertEquals(etags.get(ref), object(answer, ref).getString("etag"));
        }
        assertEquals(apiHistory, historyRows(API));

        assertEquals(List.of("system/acme.yaml"), exported(a, new ConfigStore.Scope(Optional.of(Ref.Kind.SYSTEM), Optional.empty()))
                .files().stream().map(ConfigStore.File::path).toList());
        assertEquals(List.of("connection/acme/tls.yaml"), exported(a, new ConfigStore.Scope(Optional.empty(), Optional.of("acme/t")))
                .files().stream().map(ConfigStore.File::path).toList());

        tamperBody(API, body(with(PLAIN, "url", "https://forged.example/api")));
        ConfigStore.Export tampered = exported(a, EVERYTHING);
        assertEquals(List.of(API), tampered.refused(), "a body that does not verify is never exported");
        assertEquals(List.of("connection/acme/tls.yaml", "system/acme.yaml"), tampered.files().stream().map(ConfigStore.File::path).toList());
    }

    @Test
    void aBodyAtTheMostASaveTakesFitsItsFileAndImportsBackUnchanged() {
        Node a = node("a");
        String piece = "a\"é\\ é/";
        StringBuilder path = new StringBuilder();
        while (Jcs.bytes(body(with(PLAIN, "path", path.toString() + piece))).length <= ConfigObjects.MAX_BODY_BYTES) path.append(piece);
        while (Jcs.bytes(body(with(PLAIN, "path", path.toString() + "a"))).length <= ConfigObjects.MAX_BODY_BYTES) path.append('a');
        assertEquals(ConfigObjects.MAX_BODY_BYTES, Jcs.bytes(body(with(PLAIN, "path", path.toString()))).length);
        inForce(a, API, with(PLAIN, "path", path.toString()));
        ConfigStore.Export export = exported(a, EVERYTHING);
        String text = export.files().getFirst().text();
        assertTrue(text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= ConfigFiles.MAX_FILE_BYTES, "the file takes "
                + text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + " bytes");
        assertEquals("unchanged", object(dryRun(a, EVERYTHING, export.files()), API).getString("change"));
    }

    @Test
    void aDryRunListsCreatedChangedAndUnchangedObjectsWithTheirFieldsNotesAndUnnamedRows() {
        Node a = node("a");
        inForce(a, API, PLAIN);
        Ref same = Ref.connection("acme/same");
        inForce(a, same, PLAIN);
        Ref other = Ref.connection("acme/other");
        save(a, other, PLAIN);
        Ref created = Ref.connection("acme/new");
        Ref mocked = Ref.connection("acme/mocked");
        Ref outside = Ref.connection("zeta/kept");
        inForce(a, outside, PLAIN);
        List<ConfigStore.File> files = List.of(plainFile(API, "path: /v2"), plainFile(same, "verifyTls: true"), plainFile(created),
                file(mocked, "adapter: web\nmock:\n  reply: echo\nvalues:\n  url: https://mocked.example/api\n  inbox: /in\n"),
                new ConfigStore.File("system/acme.yaml", "schemaVersion: 2\nkind: environment.system\nkey: acme\nname: Name of acme\ninstanceName: ACME\n"));
        ConfigStore.Scope acme = new ConfigStore.Scope(Optional.empty(), Optional.of("acme"));
        JsonObject plan = dryRun(a, acme, files);
        assertEquals(List.of(), codes(plan));
        assertEquals(List.of("connection/acme/api", "connection/acme/mocked", "connection/acme/new", "connection/acme/same", "system/acme"),
                keys(plan.getJsonArray("objects")), "by kind and key");
        assertEquals("changed", object(plan, API).getString("change"));
        assertEquals(new JsonArray().add("values.path"), object(plan, API).getJsonArray("fields"));
        assertFalse(object(plan, API).getBoolean("inForce"));
        assertEquals("unchanged", object(plan, same).getString("change"), "a value at its default is a value not set");
        assertTrue(object(plan, same).getBoolean("inForce"));
        assertEquals("created", object(plan, created).getString("change"));
        assertEquals("created", object(plan, ACME).getString("change"));
        assertEquals(List.of(), keys(plan.getJsonArray("blockers")));
        List<String> notes = plan.getJsonArray("notes").stream().map(o -> ((JsonObject) o).getString("key") + " " + ((JsonObject) o).getString("code")).toList();
        assertEquals(List.of("acme/mocked mocks-not-allowed"), notes, "no note says a key is not deployed: a system and its connections are the environment's");
        assertEquals(List.of("connection/acme/other"), keys(plan.getJsonArray("unnamed")), "a row outside the scope is not unnamed");
        assertTrue(plan.getString("expect").matches("[0-9a-f]{64}"), plan.getString("expect"));
        assertEquals(plan.getString("expect"), dryRun(a, acme, files.reversed()).getString("expect"), "the order of the files is no change");
        assertNotEquals(plan.getString("expect"), dryRun(a, EVERYTHING, files).getString("expect"), "nor is the scope the same");
    }

    @Test
    void aSecretALaterActivationWouldMissIsABlockerThatDoesNotRefuseTheImport() {
        Node a = node("a");
        partnerSecrets(a);
        secret(a, "sftp.value", "a-plain-value");
        tamperSecret("partner.token");
        restart(a, K1, null);
        List<ConfigStore.File> files = List.of(
                file(API, "adapter: web\nvalues:\n  url: https://partner.example/api\n  token: secret://partner.token\n  inbox: /in\n"),
                file(FILES, "adapter: sftp\nvalues:\n  host: sftp.example\n  password: secret://sftp.value\n  hostKey: secret://sftp.missing\n"),
                file(Ref.connection("acme/mocked"), "adapter: web\nmock:\n  reply: echo\nvalues:\n  url: https://m.example/api\n  token: secret://none.here\n  inbox: /in\n"));
        JsonObject plan = dryRun(a, EVERYTHING, files);
        List<String> blockers = plan.getJsonArray("blockers").stream().map(o -> {
            JsonObject b = (JsonObject) o;
            return b.getString("key") + " " + b.getString("field") + " " + b.getString("secret") + " " + b.getString("code");
        }).toList();
        assertEquals(List.of("acme/api token partner.token unreadable", "acme/files password sftp.value kind", "acme/files hostKey sftp.missing not-set"),
                blockers, "a mocked connection sends nothing, so it has none");
        JsonObject answer = imported(a, EVERYTHING, files, Optional.empty());
        assertEquals(plan.getJsonArray("blockers"), answer.getJsonArray("blockers"));
        assertEquals(plan.getJsonArray("blockers"), audited("config.import").getFirst().getJsonObject("detail").getJsonArray("blockers"));
        assertNotNull(read(a, FILES).json().getJsonObject("draft"));
    }

    @Test
    void everyProblemOfEveryFileIsListedAndNothingIsWrittenWhileAnyIsLeft() {
        Node a = node("a");
        save(a, FILES, "sftp", values("host", "sftp.example"));
        Ref good = Ref.connection("acme/new");
        List<ConfigStore.File> files = new ArrayList<>(List.of(
                new ConfigStore.File("connection/acme/broken.yaml", "key: [unclosed\n"),
                file(API, "adapter: web\nvalues:\n  url: https://plain.example/api\n  inbox: /in\nrevision: 3\n"),
                new ConfigStore.File("connection/Bad.yaml", "schemaVersion: 1\nkind: environment.connection\nkey: Bad\nadapter: web\nvalues: {}\n"),
                plainFile(good),
                plainFile(good, "path: /second"),
                plainFile(Ref.connection("zeta/x")),
                plainFile(Ref.connection("acme/odd"), "colour: red"),
                plainFile(Ref.connection("acme/slow"), "timeoutMs: soon"),
                file(FILES, "adapter: sftp\nvalues:\n  host: other.example\n"),
                new ConfigStore.File("connection/acme/future.yaml", "schemaVersion: 3\nkind: environment.connection\nkey: acme/future\n")));
        ConfigStore.Scope acme = new ConfigStore.Scope(Optional.empty(), Optional.of("acme/"));
        JsonObject plan = problems(a, acme, files, "format");
        assertEquals(new TreeSet<>(List.of("yaml", "schema", "key", "duplicate", "outside-scope", "unknown-field", "invalid", "draft-waits", "format")),
                new TreeSet<>(codes(plan)), plan.encode());
        assertEquals("created", object(plan, good).getString("change"), "a good file is still checked");
        JsonObject waits = plan.getJsonArray("problems").stream().map(o -> (JsonObject) o).filter(p -> p.getString("code").equals("draft-waits")).findFirst().orElseThrow();
        assertEquals("connections", waits.getString("savedBy"));
        JsonObject unknown = plan.getJsonArray("problems").stream().map(o -> (JsonObject) o).filter(p -> p.getString("code").equals("unknown-field")).findFirst().orElseThrow();
        assertEquals("colour", unknown.getString("field"));
        assertEquals("web", unknown.getString("adapter"));

        files.removeLast();
        assertTrue(problems(a, acme, files, "problems").getJsonArray("problems").size() > 0);
        refused(422, "problems", () -> a.store.importWrite(CONNECTIONS, EVERY_KIND, acme, files, dryRunExpect(a, acme, files), Optional.empty()));
        refused(404, "not-found", () -> a.store.read(good));

        ConfigRefusal notAllowed = refused(() -> a.store.importCheck(EnumSet.of(Ref.Kind.SYSTEM), EVERYTHING, List.of(plainFile(good))));
        assertEquals(List.of("not-allowed"), codes(notAllowed.detail()));
        List<ConfigStore.File> many = new ArrayList<>();
        for (int i = 0; i <= ConfigStore.MAX_IMPORT_FILES; i++) many.add(plainFile(Ref.connection("acme/c" + i)));
        refused(413, "too-large", () -> a.store.importCheck(EVERY_KIND, EVERYTHING, many));
    }

    @Test
    void anImportChecksEachNumberAsItsFileWritesItAndRefusesATextThatHoldsUPlus0000() {
        Node a = node("a");
        JsonObject plan = dryRun(a, EVERYTHING, List.of(file(FILES, "adapter: sftp\nvalues:\n  host: sftp.example\n  port: 443.0\n")));
        assertEquals("created", object(plan, FILES).getString("change"), "443.0 is the whole number 443: " + plan.encode());

        Map<String, ConfigStore.File> wrong = new LinkedHashMap<>();
        wrong.put("values.port", file(FILES, "adapter: sftp\nvalues:\n  host: sftp.example\n  port: 443.00000000000000001\n"));
        wrong.put("values.port ", file(FILES, "adapter: sftp\nvalues:\n  host: sftp.example\n  port: 442.99999999999999999\n"));
        wrong.put("values.path", plainFile(API, "path: \"/in\\0side\""));
        wrong.forEach((field, f) -> {
            JsonObject problems = problems(a, EVERYTHING, List.of(f), "problems");
            assertEquals(List.of("invalid"), codes(problems), field + ": " + problems.encode());
            JsonObject problem = problems.getJsonArray("problems").getJsonObject(0);
            assertEquals(field.strip(), problem.getString("field"), problem.encode());
            assertEquals(f.path(), problem.getString("path"), problem.encode());
        });
        refused(404, "not-found", () -> a.store.read(FILES));
        refused(404, "not-found", () -> a.store.read(API));
    }

    @Test
    void aWholeNumberWrittenWithAFractionOrAnExponentIsKeptAsTheWholeNumber() {
        Node a = node("a");
        save(a, API, with(PLAIN, "timeoutMs", new BigDecimal("0E-16384")));
        assertEquals("0", String.valueOf(read(a, API).json().getJsonObject("draft").getJsonObject("values").getValue("timeoutMs")));
        save(a, FILES, "sftp", values("host", "sftp.example", "port", new BigDecimal("443.0")));
        assertEquals("443", String.valueOf(read(a, FILES).json().getJsonObject("draft").getJsonObject("values").getValue("port")));
        Ref zero = Ref.connection("acme/zero");
        imported(a, EVERYTHING, List.of(plainFile(zero, "timeoutMs: 0E-16384")), Optional.empty());
        assertEquals("0", String.valueOf(read(a, zero).json().getJsonObject("draft").getJsonObject("values").getValue("timeoutMs")));
    }

    /** The expect of the dry run of {@code files}, whether it has problems or not. */
    String dryRunExpect(Node n, ConfigStore.Scope scope, List<ConfigStore.File> files) {
        try {
            return n.store.importCheck(EVERY_KIND, scope, files).expect();
        } catch (ConfigRefusal r) {
            captured.add(r.body().encode());
            return r.detail().getString("expect");
        }
    }

    @Test
    void aWriteIsAllOrNoneAndRefusedWithTheDryRunAsItIsNowAfterAChangeOfAFileOrAnObject() {
        Node a = node("a");
        inForce(a, API, PLAIN);
        Ref created = Ref.connection("acme/new");
        List<ConfigStore.File> files = List.of(plainFile(API, "path: /v2"), plainFile(created));
        String expect = dryRun(a, EVERYTHING, files).getString("expect");

        List<ConfigStore.File> edited = List.of(plainFile(API, "path: /v3"), plainFile(created));
        ConfigRefusal fileChanged = refused(() -> a.store.importWrite(CONNECTIONS, EVERY_KIND, EVERYTHING, edited, expect, Optional.empty()));
        assertEquals(412, fileChanged.status());
        assertEquals("changed", fileChanged.code());
        assertEquals(dryRun(a, EVERYTHING, edited).getString("expect"), fileChanged.detail().getString("expect"), "the dry run as it is now");

        save(a, API, with(PLAIN, "path", "/elsewhere"));
        write(a, CONNECTIONS, API, new Change.Discard(etag(a, API)));
        refused(412, "changed", () -> a.store.importWrite(CONNECTIONS, EVERY_KIND, EVERYTHING, files, expect, Optional.empty()));
        save(a, created, PLAIN);
        write(a, CONNECTIONS, created, new Change.Discard(etag(a, created)));
        refused(412, "changed", () -> a.store.importWrite(CONNECTIONS, EVERY_KIND, EVERYTHING, files, dryRunExpect(a, EVERYTHING, List.of(plainFile(API, "path: /v2"))),
                Optional.empty()));

        a.store.limits(new ConfigObjects.Limits(2, 1, ConfigObjects.MAX_HISTORY, ConfigObjects.KEPT_ACTIVATIONS));
        List<ConfigStore.File> three = List.of(plainFile(API, "path: /v2"), plainFile(Ref.connection("acme/new2")), plainFile(Ref.connection("acme/new3")));
        refused(409, "config-full", () -> a.store.importWrite(CONNECTIONS, EVERY_KIND, EVERYTHING, three, dryRunExpect(a, EVERYTHING, three), Optional.empty()));
        assertNull(read(a, API).json().getValue("draft"), "all or none");
        refused(404, "not-found", () -> a.store.read(Ref.connection("acme/new2")));

        String revision = read(a, created).json().getString("revision");
        JsonObject answer = imported(a, EVERYTHING, List.of(plainFile(API, "path: /v2")), Optional.empty());
        assertEquals("changed", object(answer, API).getString("change"));
        assertEquals(etag(a, API), object(answer, API).getString("etag"));
        assertEquals("/v2", read(a, API).json().getJsonObject("draft").getJsonObject("values").getString("path"));
        assertEquals(revision, read(a, created).json().getString("revision"), "an object no file names is not touched");
        refused(422, "invalid", () -> a.store.importWrite(CONNECTIONS, EVERY_KIND, EVERYTHING, files, dryRunExpect(a, EVERYTHING, files),
                Optional.of("x".repeat(ConfigObjects.MAX_NOTE + 1))));
    }

    @Test
    void anImportWritesDraftsWithHistoryAndOneAuditRowAndADraftEqualToItsFileKeepsItsConsent() {
        Node a = node("a");
        partnerSecrets(a);
        inForce(a, API, PLAIN);
        save(a, API, PARTNER);
        consent(a, SECRETS, API);
        int apiHistory = historyRows(API);
        List<ConfigStore.File> files = List.of(
                file(API, "adapter: web\nvalues:\n  url: https://partner.example/api\n  token: secret://partner.token\n  pin: secret://partner.pin\n  inbox: /in\n"),
                file(FILES, "adapter: sftp\nvalues:\n  host: sftp.example\n"));
        JsonObject plan = dryRun(a, EVERYTHING, files);
        assertEquals("unchanged", object(plan, API).getString("change"), "the file is the draft");
        assertFalse(object(plan, API).getBoolean("inForce"));
        JsonObject answer = imported(a, EVERYTHING, files, Optional.of("from staging"));
        assertEquals("created", object(answer, FILES).getString("change"));
        assertEquals(apiHistory, historyRows(API));
        assertNotNull(read(a, API).json().getJsonObject("draft").getJsonObject("consent").getValue("given"), "its consent is kept");

        JsonObject h = history(a, FILES).getFirst();
        assertEquals("import", h.getString("change"));
        assertEquals("from staging", h.getString("note"));
        assertEquals("connections", h.getString("actor"));
        List<JsonObject> audit = audited("config.import");
        assertEquals(1, audit.size());
        assertEquals("config/import", audit.getFirst().getString("subject"));
        JsonObject detail = audit.getFirst().getJsonObject("detail");
        assertEquals("from staging", detail.getString("note"));
        assertEquals(EVERYTHING.json(), detail.getJsonObject("scope"));
        assertEquals(List.of("connection/acme/api", "connection/acme/files"), keys(detail.getJsonArray("objects")));
        assertEquals(new JsonArray().add("adapter").add("values.host"), object(detail, FILES).getJsonArray("fields"));

        activate(a, API);
        assertEquals("https://partner.example/api", read(a, API).json().getJsonObject("inForce").getJsonObject("values").getString("url"));
        activate(a, FILES);
        assertEquals("unchanged", object(dryRun(a, EVERYTHING, exported(a, EVERYTHING).files()), FILES).getString("change"));
    }

    @Test
    void anImportRunTwiceAroundAConsentLeavesTheConsentedDraftAsItIsAndItsActivationGoesThrough() {
        Node a = node("a");
        partnerSecrets(a);
        inForce(a, FILES, PLAIN);
        List<ConfigStore.File> files = List.of(
                file(API, "adapter: web\nvalues:\n  url: https://partner.example/api\n  token: secret://partner.token\n  pin: secret://partner.pin\n  inbox: /in\n"),
                plainFile(FILES));
        JsonObject first = imported(a, EVERYTHING, files, Optional.empty());
        assertEquals("created", object(first, API).getString("change"));
        assertFalse(object(first, API).getBoolean("inForce"));
        assertEquals("unchanged", object(first, FILES).getString("change"));
        assertTrue(object(first, FILES).getBoolean("inForce"), "an object in force as its file has it is left out of the activations");
        refused(409, "consent-needed", () -> activate(a, API));

        String consented = consent(a, SECRETS, API).etag();
        JsonObject second = imported(a, EVERYTHING, files, Optional.empty());
        assertEquals("unchanged", object(second, API).getString("change"));
        assertFalse(object(second, API).getBoolean("inForce"), "the consented draft still waits to be activated");
        assertEquals(consented, object(second, API).getString("etag"), "the second run does not touch the consented draft");
        assertTrue(object(second, FILES).getBoolean("inForce"));
        activate(a, API);
        assertEquals("https://partner.example/api", read(a, API).json().getJsonObject("inForce").getJsonObject("values").getString("url"));
        JsonObject third = dryRun(a, EVERYTHING, files);
        assertTrue(object(third, API).getBoolean("inForce") && object(third, FILES).getBoolean("inForce"));
    }

    /** Format 3 of a connection keeps every value of format 2 and puts {@code /v2} before its path. */
    static final FormatUpgrade PATH_V2 = new FormatUpgrade() {
        @Override
        public int from() {
            return 2;
        }

        @Override
        public com.fasterxml.jackson.databind.JsonNode apply(com.fasterxml.jackson.databind.JsonNode body) {
            com.fasterxml.jackson.databind.node.ObjectNode copy = body.deepCopy();
            com.fasterxml.jackson.databind.node.ObjectNode values = (com.fasterxml.jackson.databind.node.ObjectNode) copy.get("values");
            values.put("path", "/v2" + values.path("path").asText(""));
            return copy;
        }
    };

    /** The standard files with a connection of formats 1 to 3. */
    static final ConfigFiles TWO_FORMATS = new ConfigFiles(List.of(
            new ConfigFiles.FileKind("environment.connection", Ref.Kind.CONNECTION,
                    Map.of(1, dev.rail8.schemas.Schemas.ENVIRONMENT_CONNECTION::validate, 2, dev.rail8.schemas.Schemas.ENVIRONMENT_CONNECTION::validate,
                            3, document -> new dev.rail8.schemas.Schemas.Report(true, List.of())),
                    List.of(ConfigFiles.same(1), PATH_V2)),
            new ConfigFiles.FileKind("environment.system", Ref.Kind.SYSTEM,
                    Map.of(1, dev.rail8.schemas.Schemas.ENVIRONMENT_SYSTEM::validate, 2, dev.rail8.schemas.Schemas.ENVIRONMENT_SYSTEM::validate),
                    List.of(ConfigFiles.same(1)))));

    @Test
    void aBodyStoredInAnOlderFormatIsReadThroughTheChainAndOneInANewerFormatIsLeftAsItIs() {
        Node a = node("a");
        inForce(a, API, with(PLAIN, "path", "/old"));
        Node b = node("b", TWO_FORMATS);

        ConfigStore.InForce held = b.store.state(ConfigStore.Held.nothing()).changed().getFirst();
        assertEquals(3, held.format());
        assertEquals("/v2/old", held.body().getJsonObject("values").getString("path"));
        assertEquals("/v2/old", read(b, API).json().getJsonObject("inForce").getJsonObject("values").getString("path"));
        List<ConfigStore.File> files = exported(b, EVERYTHING).files();
        assertTrue(files.getFirst().text().startsWith("schemaVersion: 3\n"), files.getFirst().text());
        assertTrue(files.getFirst().text().contains("path: /v2/old"), files.getFirst().text());
        assertEquals("unchanged", object(dryRun(b, EVERYTHING, files), API).getString("change"));

        save(b, API, with(PLAIN, "path", "/v2/new"));
        activate(b, API);
        ConfigStore.InForce newer = a.store.state(ConfigStore.Held.nothing()).changed().getFirst();
        assertEquals(3, newer.format(), "a node that reads format 2 passes a newer one on as it is, for its environment to leave out");
        assertEquals("/v2/new", newer.body().getJsonObject("values").getString("path"));
        ConfigStore.Export e = exported(a, EVERYTHING);
        assertEquals(List.of(), e.files());
        assertEquals(List.of(API), e.refused());
    }

    // ------------------------------------------------------------------------------------------------- the import's document

    /** The document of the dry run of {@code files}: its answer, or the detail of its 422. */
    JsonObject document(Node n, ConfigStore.Scope scope, List<ConfigStore.File> files) {
        try {
            return dryRun(n, scope, files);
        } catch (ConfigRefusal r) {
            captured.add(r.body().encode());
            assertEquals(422, r.status(), r.getMessage());
            return r.detail();
        }
    }

    /** The write of an import stating {@code expect}, refused: its refusal, captured. */
    ConfigRefusal importRefused(Node n, ConfigStore.Scope scope, List<ConfigStore.File> files, String expect, Optional<String> note) {
        return refused(() -> n.store.importWrite(CONNECTIONS, EVERY_KIND, scope, files, expect, note));
    }

    /** The fingerprint a document shows of the etag an object had before the import. */
    static String fingerprint(String etag) {
        return HexFormat.of().formatHex(Jcs.sha256(List.of("rail8 import before v1", etag)));
    }

    /** {@code draft} without the members only a commit fixes. */
    static JsonObject uncommitted(JsonObject draft) {
        JsonObject copy = draft.copy();
        copy.remove("id");
        copy.remove("savedAt");
        copy.remove("savedBy");
        return copy;
    }

    /** Every string and member name in {@code value}. */
    static void strings(Object value, List<String> into) {
        switch (value) {
            case JsonObject o -> o.forEach(e -> {
                into.add(e.getKey());
                strings(e.getValue(), into);
            });
            case JsonArray a -> a.forEach(v -> strings(v, into));
            case String s -> into.add(s);
            case null, default -> { }
        }
    }

    /** What a refused write must leave as it was: each object, its history and its secrets' uses, and the audit. */
    List<Object> leftAlone(Node n, List<Ref> refs) {
        List<Object> state = new ArrayList<>();
        for (Ref ref : refs) {
            state.add(etag(n, ref));
            state.add(history(n, ref));
            state.add(secretUses(ref));
        }
        state.add(audited("config.import"));
        state.add(audited());
        return state;
    }

    @Test
    @Tag("3.1") @Tag("R2.1") @Tag("R2.4") @Tag("R4.12")
    void aDryRunAndItsWriteGoThroughAndTheAnswerHoldsTheEtagAndDraftOfARead() {
        Node a = node("a");
        partnerSecrets(a);
        inForce(a, API, PLAIN);
        List<ConfigStore.File> files = List.of(
                file(API, "adapter: web\nvalues:\n  url: https://partner.example/api\n  token: secret://partner.token\n  pin: secret://partner.pin\n  inbox: /in\n"),
                file(FILES, "adapter: sftp\nvalues:\n  host: sftp.example\n"),
                new ConfigStore.File("system/acme.yaml", "schemaVersion: 2\nkind: environment.system\nkey: acme\nname: Name of acme\ninstanceName: ACME\n"));
        List<Ref> named = List.of(API, FILES, ACME);
        List<Object> before = leftAlone(a, named);
        JsonObject plan = dryRun(a, EVERYTHING, files);
        assertEquals(before, leftAlone(a, named), "a dry run leaves the rows, the history and the audit as they were");
        refused(404, "not-found", () -> a.store.read(FILES));
        for (Ref ref : named) assertNotNull(object(plan, ref).getJsonObject("draft"), ref + ": " + plan.encode());
        assertEquals("partner.example:443", object(plan, API).getJsonObject("draft").getJsonObject("consent").getJsonArray("sends")
                .getJsonObject(0).getString("server"), "the dry run shows the consent the draft needs");

        JsonObject answer = a.store.importWrite(CONNECTIONS, EVERY_KIND, EVERYTHING, files, plan.getString("expect"), Optional.empty()).json();
        captured.add(answer.encode());
        for (Ref ref : named) {
            JsonObject written = object(answer, ref);
            assertEquals(object(plan, ref).getJsonObject("draft"), uncommitted(written.getJsonObject("draft")), ref + ": the dry run's draft");
            JsonObject read = read(a, ref).json();
            assertEquals(read.getString("etag"), written.getString("etag"), ref + ": the etag of a read taken at once");
            assertEquals(read.getJsonObject("draft"), written.getJsonObject("draft"), ref + ": the draft of that read");
        }
        write(a, BOTH, API, new Change.Activate(object(answer, API).getString("etag"), Optional.empty(), Optional.empty()));
        write(a, CONNECTIONS, FILES, new Change.Discard(object(answer, FILES).getString("etag")));
        write(a, CONNECTIONS, ACME, new Change.Discard(object(answer, ACME).getString("etag")));
    }

    /** One change, made alone after a dry run, that makes its plan stale. */
    enum StalePlan { SECRET, UNNAMED, TAG, DRAFT_CHANGED, DRAFT_ADDED }

    @ParameterizedTest
    @EnumSource(StalePlan.class)
    @Tag("3.2") @Tag("R2.3") @Tag("R3.2")
    void aWriteWithTheExpectOfADryRunBeforeAChangeIsChangedAnsweringTheNewDocument(StalePlan change) {
        Node a = node("a");
        partnerSecrets(a);
        inForce(a, API, PARTNER);
        Ref waiting = Ref.connection("acme/waiting");
        save(a, waiting, PLAIN);
        List<ConfigStore.File> files = new ArrayList<>(exported(a, EVERYTHING).files());
        files.add(plainFile(waiting));
        files.add(file(FILES, "adapter: sftp\nvalues:\n  host: sftp.example\n"));
        if (change == StalePlan.SECRET) await(a.secrets.delete(MemorySecretStores.ADMIN, "partner.token", Optional.of("partner.token")));
        JsonObject stale = document(a, EVERYTHING, files);
        assertEquals(List.of(), codes(stale), stale.encode());
        switch (change) {
            case SECRET -> secret(a, "partner.token", "the-token-value");
            case UNNAMED -> save(a, Ref.connection("acme/other"), PLAIN);
            case TAG -> clearTag(API);
            case DRAFT_CHANGED -> tamperDraft(waiting, body(with(PLAIN, "path", "/x")));
            case DRAFT_ADDED -> save(a, FILES, "sftp", values("host", "sftp.example"));
        }
        List<Ref> named = List.of(API, FILES, waiting);
        List<Object> before = leftAlone(a, named);
        ConfigRefusal r = importRefused(a, EVERYTHING, files, stale.getString("expect"), Optional.empty());
        assertEquals("412 changed", r.status() + " " + r.code(), r.getMessage());
        assertEquals(before, leftAlone(a, named), "nothing is written");
        assertEquals(document(a, EVERYTHING, files), r.detail(), "the 412 answers the document as it is now");
        if (change == StalePlan.SECRET) {
            JsonObject was = stale.copy();
            JsonObject now = r.detail().copy();
            assertNotEquals(was.getJsonArray("blockers"), now.getJsonArray("blockers"));
            for (JsonObject d : List.of(was, now)) {
                d.remove("expect");
                d.remove("blockers");
            }
            assertEquals(was, now, "only a blocker differs");
        }
    }

    @Test
    @Tag("3.3") @Tag("R3.1")
    void aDryRunShowsTheConsentTheTrimOfItsOwnHistoryRowLeavesAndTheActivationConsentsToIt() {
        Node a = node("a");
        partnerSecrets(a);
        a.store.limits(new ConfigObjects.Limits(ConfigObjects.MAX_CONNECTIONS, ConfigObjects.MAX_SYSTEMS, 4, 1));
        save(a, API, PARTNER);
        activate(a, BOTH, API);
        inForce(a, API, PLAIN);
        write(a, CONNECTIONS, API, new Change.Stop(read(a, API).run()));
        assertEquals(4, historyRows(API), "at the limit of the history");
        List<ConfigStore.File> files = List.of(file(API, PARTNER_V2));
        JsonObject plan = dryRun(a, EVERYTHING, files);
        JsonObject consent = object(plan, API).getJsonObject("draft").getJsonObject("consent");
        assertNotNull(consent, "the import's own history row trims version 1, which sent the draft's pairs: " + plan.encode());
        JsonArray sends = consent.getJsonArray("sends");
        assertFalse(sends.isEmpty());
        JsonObject answer = a.store.importWrite(CONNECTIONS, EVERY_KIND, EVERYTHING, files, plan.getString("expect"), Optional.empty()).json();
        captured.add(answer.encode());
        assertEquals(consent, object(answer, API).getJsonObject("draft").getJsonObject("consent"));
        write(a, BOTH, API, new Change.Activate(object(answer, API).getString("etag"), Optional.empty(), Optional.empty()));
        assertEquals(sends, audited("config.activate").getLast().getJsonObject("detail").getJsonArray("sends"), "the pairs it consented to");
    }

    @Test
    @Tag("3.4") @Tag("R3.6")
    void aWaitingDraftEqualToItsFileButForADefaultIsTheDraftTheDryRunAndTheAnswerShow() {
        Node a = node("a");
        save(a, API, with(PLAIN, "timeoutMs", 30_000));
        List<ConfigStore.File> files = List.of(plainFile(API));
        JsonObject plan = dryRun(a, EVERYTHING, files);
        assertEquals("unchanged", object(plan, API).getString("change"));
        JsonObject draft = object(plan, API).getJsonObject("draft");
        assertNotNull(draft, plan.encode());
        assertEquals(30_000L, ((Number) draft.getJsonObject("values").getValue("timeoutMs")).longValue(), "the waiting draft, with its default");
        JsonObject answer = a.store.importWrite(CONNECTIONS, EVERY_KIND, EVERYTHING, files, plan.getString("expect"), Optional.empty()).json();
        captured.add(answer.encode());
        assertEquals(read(a, API).json().getJsonObject("draft"), object(answer, API).getJsonObject("draft"));
        assertEquals(draft, uncommitted(object(answer, API).getJsonObject("draft")));
    }

    /** The values of a file of a web connection: {@link #PARTNER} with the path {@code /v2}. */
    static final String PARTNER_V2 = "adapter: web\nvalues:\n  url: https://partner.example/api\n  path: /v2\n  token: secret://partner.token\n"
            + "  pin: secret://partner.pin\n  inbox: /in\n";

    @Test
    @Tag("3.5") @Tag("R4.6")
    void aDocumentHoldsNoEtagAndNoWriteTakesItsFingerprint() {
        Node a = node("a");
        partnerSecrets(a);
        inForce(a, API, PLAIN);
        save(a, API, PARTNER);
        assertNotNull(read(a, API).json().getJsonObject("draft").getValue("consent"), "the waiting draft needs consent");
        List<ConfigStore.File> waits = List.of(plainFile(API, "path: /v2"));
        JsonObject waitsDoc = problems(a, EVERYTHING, waits, "problems");
        assertEquals(List.of("draft-waits"), codes(waitsDoc));
        String waitingEtag = etag(a, API);
        assertEquals(fingerprint(waitingEtag), object(waitsDoc, API).getString("before"));
        noEtagIn(waitsDoc, List.of(waitingEtag));
        Object waiting = snapshot();
        write(a, BOTH, API, new Change.Activate(waitingEtag, Optional.empty(), Optional.empty()));
        setBack(waiting);
        List<Object> before = leftAlone(a, List.of(API));
        ConfigRefusal r = refused(() -> a.store.write(BOTH, API, new Change.Activate(object(waitsDoc, API).getString("before"), Optional.empty(), Optional.empty())));
        assertEquals("412 changed", r.status() + " " + r.code(), r.getMessage());
        assertEquals(before, leftAlone(a, List.of(API)), "the refused activation left everything as it was");

        write(a, CONNECTIONS, API, new Change.Discard(etag(a, API)));
        List<ConfigStore.File> files = List.of(file(API, PARTNER_V2), file(FILES, "adapter: sftp\nvalues:\n  host: sftp.example\n"));
        String inForceEtag = etag(a, API);
        JsonObject plan = dryRun(a, EVERYTHING, files);
        assertEquals(fingerprint(inForceEtag), object(plan, API).getString("before"));
        assertEquals(fingerprint(etag(a, FILES)), object(plan, FILES).getString("before"));
        noEtagIn(plan, List.of(inForceEtag, etag(a, FILES)));
        JsonObject answer = a.store.importWrite(CONNECTIONS, EVERY_KIND, EVERYTHING, files, plan.getString("expect"), Optional.empty()).json();
        captured.add(answer.encode());
        String written = object(answer, API).getString("etag");
        noEtagIn(plan, List.of(written, object(answer, FILES).getString("etag")));
        save(a, Ref.connection("acme/other"), PLAIN);
        ConfigRefusal stale = importRefused(a, EVERYTHING, files, plan.getString("expect"), Optional.empty());
        assertEquals("412 changed", stale.status() + " " + stale.code(), stale.getMessage());
        noEtagIn(stale.detail(), List.of(written, etag(a, FILES), etag(a, Ref.connection("acme/other"))));

        String fingerprint = object(plan, API).getString("before");
        JsonObject now = read(a, API).json();
        Object changed = snapshot();
        for (Verb verb : fixture(Ref.Kind.CONNECTION).verbs()) {
            setBack(changed);
            Change control = change(API, verb, now.getString("etag"), body(with(PLAIN, "path", "/v3")), 1, consentDigest(now));
            try {
                a.store.write(BOTH, API, control);
            } catch (ConfigRefusal other) {
                assertNotEquals(412, other.status(), verb + " with the etag of a read: " + other.getMessage());
            }
            setBack(changed);
            List<Object> was = leftAlone(a, List.of(API));
            ConfigRefusal f = refused(() -> a.store.write(BOTH, API, change(API, verb, fingerprint, body(with(PLAIN, "path", "/v3")), 1, consentDigest(now))));
            assertEquals("412 changed", f.status() + " " + f.code(), verb + ": " + f.getMessage());
            assertEquals(was, leftAlone(a, List.of(API)), verb + " left everything as it was");
        }
    }

    /** {@code document} holds no member named etag and none of {@code etags}. */
    static void noEtagIn(JsonObject document, List<String> etags) {
        List<String> all = new ArrayList<>();
        strings(document, all);
        assertFalse(all.contains("etag"), document.encode());
        for (String etag : etags) assertFalse(all.contains(etag), "the document holds the etag " + etag + ": " + document.encode());
    }

    @Test
    @Tag("3.6") @Tag("R3.8") @Tag("R4.8")
    void aStaleExpectIsChangedBeforeTheProblemsTheLimitAndANoteTooLong() {
        Node a = node("a");
        inForce(a, API, PLAIN);
        List<ConfigStore.File> files = List.of(plainFile(API, "path: /v2"));
        String stale = dryRun(a, EVERYTHING, files).getString("expect");
        save(a, API, with(PLAIN, "path", "/elsewhere"));
        write(a, CONNECTIONS, API, new Change.Discard(etag(a, API)));
        Optional<String> note = Optional.of("n".repeat(ConfigObjects.MAX_NOTE + 1));
        List<Ref> named = List.of(API, Ref.connection("acme/new"));
        List<Object> before = leftAlone(a, named);

        ConfigRefusal alone = importRefused(a, EVERYTHING, files, dryRun(a, EVERYTHING, files).getString("expect"), note);
        assertEquals("422 invalid note", alone.status() + " " + alone.code() + " " + alone.values().getString("field"), alone.getMessage());
        assertEquals(before, leftAlone(a, named));
        ConfigRefusal both = importRefused(a, EVERYTHING, files, stale, note);
        assertEquals("412 changed", both.status() + " " + both.code(), both.getMessage());
        assertEquals(before, leftAlone(a, named), "nothing is written");

        List<ConfigStore.File> waits = List.of(plainFile(API, "path: /v2"), plainFile(API, "path: /v3"));
        ConfigRefusal problems = importRefused(a, EVERYTHING, waits, dryRunExpect(a, EVERYTHING, waits), note);
        assertEquals("422 problems", problems.status() + " " + problems.code(), problems.getMessage());
        a.store.limits(new ConfigObjects.Limits(1, 1, ConfigObjects.MAX_HISTORY, ConfigObjects.KEPT_ACTIVATIONS));
        List<ConfigStore.File> full = List.of(plainFile(API, "path: /v2"), plainFile(Ref.connection("acme/new")));
        ConfigRefusal limit = importRefused(a, EVERYTHING, full, dryRunExpect(a, EVERYTHING, full), note);
        assertEquals("409 config-full", limit.status() + " " + limit.code(), limit.getMessage());
        assertEquals(before, leftAlone(a, named), "nothing is written");
    }

    @Test
    @Tag("3.7") @Tag("R4.9")
    void aDefaultTheCanonicalFormDoesNotTakeEqualsNoValueOfAFile() {
        Node a = node("a");
        Ref counted = Ref.connection("acme/counted");
        List<ConfigStore.File> files = List.of(file(counted, "adapter: count\nvalues:\n  host: count.example\n  count: 5\n"));
        JsonObject plan = dryRun(a, EVERYTHING, files);
        assertEquals("created", object(plan, counted).getString("change"), plan.encode());
        assertEquals(5L, ((Number) object(plan, counted).getJsonObject("draft").getJsonObject("values").getValue("count")).longValue(), plan.encode());
    }

    // ------------------------------------------------------------------------------------------------- a stored body

    /** Stores the fault {@code s} in the draft of {@code ref}: its text, its format, or both. */
    void store(Ref ref, Stored s) {
        if (s.text() != null) storeDraft(ref, s.text());
        if (s.format() != null) draftFormat(ref, s.format());
    }

    /** What the answer {@code answer} says its draft's reading refuses: {@code "<code> <field>"}, or null for no refusal. */
    static String refusal(JsonObject answer) {
        JsonObject refused = answer.getJsonObject("draft").getJsonObject("refused");
        return refused == null ? null : refused.getString("code") + " " + refused.getString("field");
    }

    /** The names of the writes of {@link ConfigStore} that take an actor. */
    static List<String> writesWithAnActor() {
        return java.util.Arrays.stream(ConfigStore.class.getMethods())
                .filter(m -> java.util.Arrays.asList(m.getParameterTypes()).contains(Actor.class))
                .map(java.lang.reflect.Method::getName).sorted().toList();
    }

    /** What a write that is refused leaves as it was: the version, the history, the audit, the consent, the uses and the draft. */
    List<Object> sideEffects(Node n, Ref ref) {
        List<Object> state = new ArrayList<>();
        state.add(read(n, ref).json().getInteger("version"));
        state.add(history(n, ref));
        state.add(audited());
        state.add(audited("config.stop"));
        state.add(audited("config.mocks"));
        state.add(audited("config.import"));
        state.add(ref.kind() == Ref.Kind.CONNECTION ? consentOf(ref) : null);
        state.add(secretUses(ref));
        state.add(storedDraft(ref));
        return state;
    }

    /** Every write of {@code f}'s kind: its verbs that state an etag, then a stop and a start, the switch of mocks and the import. */
    static List<String> writes(Fixture f) {
        List<String> writes = new ArrayList<>(f.verbs().stream().map(Verb::name).toList());
        if (f.ref().kind() == Ref.Kind.CONNECTION) writes.addAll(List.of("STOP", "START"));
        writes.addAll(List.of("MOCKS", "IMPORT"));
        return writes;
    }

    /**
     * The change of the write {@code name} of {@link #writes} on {@code f}'s object, stating what {@code now}, a read of it, shows;
     * empty for the import, which is no {@link Change}.
     */
    static Optional<Change> changeOf(Fixture f, String name, JsonObject now) {
        return switch (name) {
            case "STOP" -> Optional.of(new Change.Stop(now.getString("run")));
            case "START" -> Optional.of(new Change.Start(now.getString("run")));
            case "MOCKS" -> Optional.of(new Change.Mocks(false, true, Optional.empty()));
            case "IMPORT" -> Optional.empty();
            default -> Optional.of(change(f.ref(), Verb.valueOf(name), now.getString("etag"), f.other(), 1, consentDigest(now)));
        };
    }

    /** Whether {@code change} puts a draft in force: every permitted subclass of {@link Change} is classed here. */
    static boolean activates(Change change) {
        return switch (change) {
            case Change.Activate a -> true;
            case Change.Save s -> false;
            case Change.SaveSystem s -> false;
            case Change.Remove r -> false;
            case Change.GoBack g -> false;
            case Change.Discard d -> false;
            case Change.Consent c -> false;
            case Change.Stop s -> false;
            case Change.Start s -> false;
            case Change.Mocks m -> false;
            case Change.Name m -> false;
        };
    }

    /** The writes of {@link #writes} of {@code f} that put a draft in force. */
    static List<String> activating(Fixture f) {
        JsonObject now = new JsonObject().put("etag", "e").put("run", "r");
        return writes(f).stream().filter(name -> changeOf(f, name, now).map(ConfigStoreContract::activates).orElse(false)).toList();
    }

    /** The write {@code name} of {@link #writes} on {@code f}'s object by one who holds both roles, stating what a read shows now. */
    Executable write(Node n, Fixture f, String name) {
        Optional<Change> change = changeOf(f, name, read(n, f.ref()).json());
        return switch (change.orElse(null)) {
            case null -> () -> captured.add(n.store.importWrite(BOTH, EVERY_KIND, EVERYTHING, List.of(f.file()),
                    dryRunExpect(n, EVERYTHING, List.of(f.file())), Optional.empty()).json().encode());
            case Change.Mocks m -> () -> n.store.writeMocks(BOTH, m);
            case Change c -> () -> write(n, BOTH, f.ref(), c);
        };
    }

    @ParameterizedTest
    @EnumSource(value = Ref.Kind.class, names = {"CONNECTION", "SYSTEM"})
    @Tag("4.1") @Tag("R1.2") @Tag("R1.5") @Tag("R1.8") @Tag("R1.11") @Tag("R2.9") @Tag("R2.15") @Tag("5.4") @Tag("R1.13") @Tag("R3.11")
    void anActivationRefusesWhatASaveRefusesAndEveryWriteAnswersAsTheDocumentGivesOverARefusedDraft(Ref.Kind kind) {
        assertEquals(List.of("create", "importWrite", "write", "writeMocks"), writesWithAnActor(),
                "every write of the store that takes an actor is below, but a create, which writes only an object no row holds");
        Node a = node("a");
        Fixture f = fixture(kind);
        prepare(a, f);
        if (f.verbs().contains(Verb.CONSENT)) consent(a, SECRETS, f.ref());
        Object prepared = snapshot();
        for (String name : writes(f)) {
            setBack(prepared);
            assertNull(refusal(read(a, f.ref()).json()), "the fixture's draft is one a save writes");
            assertDoesNotThrow(write(a, f, name), "the control: " + name + " over the fixture's draft");
        }
        for (Stored s : f.refused()) {
            if (s.asWritten() && !storesTextAsWritten()) continue;
            setBack(prepared);
            store(f.ref(), s);
            Object faulted = snapshot();
            JsonObject stored = storedDraft(f.ref());
            JsonObject draft = read(a, f.ref()).json().getJsonObject("draft");
            Set<String> shown = kind == Ref.Kind.CONNECTION ? Set.of("removed", "id", "savedAt", "savedBy", "refused", "canWithdraw")
                    : Set.of("removed", "id", "savedAt", "savedBy", "refused");
            assertEquals(shown, draft.fieldNames(), s.name() + ": a refused draft shows no value: " + draft.encode());
            assertEquals(false, draft.getBoolean("removed"), s.name());
            assertEquals(Set.of("code", "field"), draft.getJsonObject("refused").fieldNames(), s.name());
            String[] expected = s.refusal().split(" ");
            assertEquals(expected[1] + " " + expected[2], refusal(read(a, f.ref()).json()), s.name());
            List<String> waiting = a.store.list(new ConfigStore.Query(kind, Optional.empty(), Optional.empty(), 10, Optional.of(ConfigStore.Needs.ACTIVATION)))
                    .items().stream().map(v -> seen(v).json().getString("key")).toList();
            assertEquals(List.of(f.ref().key()), waiting, s.name() + ": a refused draft waits for its activation");
            List<String> consenting = a.store.list(new ConfigStore.Query(kind, Optional.empty(), Optional.empty(), 10, Optional.of(ConfigStore.Needs.CONSENT)))
                    .items().stream().map(v -> seen(v).json().getString("key")).toList();
            assertEquals(List.of(), consenting, s.name() + ": a refused draft does not wait for consent");
            for (String name : writes(f)) {
                setBack(faulted);
                String at = s.name() + ", " + name;
                List<Object> before = sideEffects(a, f.ref());
                Executable call = write(a, f, name);
                if (name.equals("CONSENT") || activating(f).contains(name)) {
                    ConfigRefusal r = refused(call);
                    assertEquals(s.refusal(), r.status() + " " + r.code() + " " + r.values().getString("field"), at + ": " + r.getMessage());
                    assertEquals(before, sideEffects(a, f.ref()), at + " left everything as it was");
                    continue;
                }
                switch (name) {
                    case "IMPORT" -> {
                        ConfigRefusal r = refused(call);
                        assertEquals("422 problems", r.status() + " " + r.code(), at + ": " + r.getMessage());
                        assertEquals(List.of("draft-waits"), codes(r.detail()), at);
                        assertEquals(before, sideEffects(a, f.ref()), at + " left everything as it was");
                    }
                    case "STOP", "START", "MOCKS", "NAME" -> {
                        assertDoesNotThrow(call, at);
                        assertEquals(stored, storedDraft(f.ref()), at + " left the draft's text, id and format as stored");
                    }
                    case "WITHDRAW" -> {
                        assertDoesNotThrow(call, at);
                        JsonObject after = read(a, f.ref()).json();
                        assertEquals(false, after.getJsonObject("draft").getBoolean("canWithdraw"), at);
                        assertEquals(expected[1] + " " + expected[2], refusal(after), at);
                    }
                    case "DISCARD" -> {
                        assertDoesNotThrow(call, at);
                        assertNull(read(a, f.ref()).json().getValue("draft"), at);
                        assertEquals(new JsonArray(), history(a, f.ref()).getFirst().getJsonArray("diff"), at + ": no comparison with a refused draft");
                    }
                    case "GO_BACK" -> {
                        assertDoesNotThrow(call, at);
                        assertNull(read(a, f.ref()).json().getValue("draft"), at + ": version 1 is the one in force, so its draft is dropped");
                        assertEquals(new JsonObject().put("text", null).put("id", null).put("format", null), storedDraft(f.ref()), at + ": the row holds no draft");
                        assertEquals(new JsonArray(), history(a, f.ref()).getFirst().getJsonArray("diff"), at + ": no comparison with a refused draft");
                    }
                    default -> {
                        assertDoesNotThrow(call, at);
                        JsonObject after = read(a, f.ref()).json().getJsonObject("draft");
                        assertNotEquals(stored.getString("id"), after.getString("id"), at + " writes its draft with a new id");
                        assertNull(after.getValue("refused"), at);
                        if (kind == Ref.Kind.CONNECTION) assertEquals(false, after.getBoolean("canWithdraw"), at + " drops the consent");
                        assertEquals(new JsonArray(), history(a, f.ref()).getFirst().getJsonArray("diff"), at + ": no comparison with a refused draft");
                    }
                }
            }
            document(a, EVERYTHING, List.of(f.file()));
        }
        for (String text : captured) assertFalse(text.contains(MARKER), "a captured text holds a value of a refused draft: " + text);
    }

    @Test
    @Tag("4.2") @Tag("R1.4") @Tag("R2.16")
    void aDraftRefusedAtAFieldOfItsAdaptersFormHasAnotherTokenOnANodeWithoutTheAdapter() {
        Node a = node("a");
        Map<String, ConfigObjects.Adapter> noWeb = new HashMap<>(ADAPTERS);
        noWeb.remove("web");
        Node b = node("b", noWeb);
        save(a, API, PLAIN);
        storeDraft(API, text(body(with(PLAIN, "token", MARKER))));
        JsonObject holds = read(a, API).json();
        JsonObject lacks = read(b, API).json();
        assertEquals("invalid values.token", refusal(holds));
        assertEquals("invalid adapter", refusal(lacks));
        assertNotEquals(holds.getString("etag"), lacks.getString("etag"));
        refused(412, "changed", () -> b.store.write(CONNECTIONS, API, new Change.Discard(holds.getString("etag"))));
        write(b, CONNECTIONS, API, new Change.Discard(lacks.getString("etag")));
    }

    /** A value of a whole number, and the text each place that writes it writes, or null when each refuses it. */
    record Whole(String name, Object value, String written) { }

    @Test
    @Tag("4.3") @Tag("R1.3")
    void aNumberIsWrittenAlikeByTheCanonicalFormTheServersNameAndASaveOrRefusedByEach() {
        Node a = node("a");
        Ref ref = Ref.connection("acme/number");
        long most = 1L << 53;
        List<Whole> table = List.of(
                new Whole("a byte", (byte) 7, "7"), new Whole("a short", (short) 7, "7"), new Whole("an int", 7, "7"), new Whole("a long", 7L, "7"),
                new Whole("a big integer", java.math.BigInteger.valueOf(7), "7"),
                new Whole("443.0 as a double", 443.0, "443"), new Whole("443.0 as a float", 443.0f, "443"),
                new Whole("443.0 as a decimal", new BigDecimal("443.0"), "443"), new Whole("443 with an exponent", new BigDecimal("4.43E+2"), "443"),
                new Whole("zero with a vast scale", new BigDecimal("0E-16384"), "0"),
                new Whole("a decimal a little above 443", new BigDecimal("443.0000000000000001"), null), new Whole("a fraction", 443.5, null),
                new Whole("2^53", most, "9007199254740992"), new Whole("-2^53", -most, "-9007199254740992"),
                new Whole("2^53 + 1", most + 1, null), new Whole("2^53 + 1 as a decimal", BigDecimal.valueOf(most + 1), null),
                new Whole("2^53 + 1 as a big integer", java.math.BigInteger.valueOf(most + 1), null),
                new Whole("a double beyond a long", 1e300, null), new Whole("a decimal beyond a double", new BigDecimal("1E+400"), null),
                new Whole("a decimal of a vast exponent", new BigDecimal("1E+999999999"), null),
                new Whole("not a number", Double.NaN, null), new Whole("infinity", Double.POSITIVE_INFINITY, null));
        for (Whole n : table) {
            String canonical;
            try {
                canonical = Jcs.write(n.value());
            } catch (IllegalArgumentException refused) {
                canonical = null;
            }
            String server;
            try {
                String name = Servers.of(NUMBER_FORM, values("host", "n.example", "port", n.value()), List.of(), Set.of()).servers().first();
                server = name.substring(name.indexOf(':') + 1);
            } catch (Servers.Invalid refused) {
                server = null;
            }
            String saved;
            try {
                write(a, CONNECTIONS, ref, new Change.Save(etag(a, ref), "number", values("host", "n.example", "port", n.value()), Optional.empty()));
                saved = storedDraft(ref).getString("text").replaceAll(".*\"port\": ?(-?[0-9]+).*", "$1");
            } catch (ConfigRefusal refused) {
                assertEquals("422 invalid values.port", refused.status() + " " + refused.code() + " " + refused.values().getString("field"), n.name());
                saved = null;
            }
            assertEquals(Arrays.asList(n.written(), n.written(), n.written()), Arrays.asList(canonical, server, saved),
                    n.name() + ": the canonical form, the server's name and a save");
        }

        storeDraft(ref, "{\"adapter\":\"number\",\"values\":{\"host\":\"n.example\",\"port\":443.0}}");
        assertEquals("invalid draft", refusal(read(a, ref).json()), "a stored 443.0 is not read");
        Object start = snapshot();
        write(a, CONNECTIONS, ref, new Change.Save(etag(a, ref), "number", values("host", "n.example", "port", 443.0), Optional.empty()));
        String fromDouble = storedDraft(ref).getString("text");
        setBack(start);
        write(a, CONNECTIONS, ref, new Change.Save(etag(a, ref), "number", values("host", "n.example", "port", 443), Optional.empty()));
        assertEquals(storedDraft(ref).getString("text"), fromDouble, "a save of 443.0 and one of 443 store one text");

        for (Map.Entry<Map<String, Object>, String> unpaired : Map.of(with(PLAIN, "path", "/\uD800"), "values.path",
                with(PLAIN, "\uDC00", "x"), "values").entrySet()) {
            ConfigRefusal r = refused(() -> a.store.write(CONNECTIONS, API, new Change.Save(etag(a, API), "web", unpaired.getKey(), Optional.empty())));
            assertEquals("422 invalid " + unpaired.getValue(), r.status() + " " + r.code() + " " + r.values().getString("field"), r.getMessage());
        }
        ConfigRefusal system = refused(() -> a.store.write(CONNECTIONS, ACME, new Change.SaveSystem(etag(a, ACME), "ACME \uD800")));
        assertEquals("422 invalid instanceName", system.status() + " " + system.code() + " " + system.values().getString("field"), system.getMessage());
        assertThrows(IllegalArgumentException.class, () -> Jcs.write("a\uDC00b"), "a string with an unpaired surrogate has no canonical form");
        assertThrows(IllegalArgumentException.class, () -> Jcs.write(Map.of("\uD800", 1)), "a name with an unpaired surrogate has no canonical form");
    }

    @ParameterizedTest
    @EnumSource(value = Ref.Kind.class, names = {"CONNECTION", "SYSTEM"})
    @Tag("4.4") @Tag("R3.7")
    void aStoredMemberOfAnotherTypeIsAMemberTheBodyDoesNotHaveAndNothingThrows(Ref.Kind kind) {
        Node a = node("a");
        Fixture f = fixture(kind);
        prepare(a, f);
        write(a, BOTH, f.ref(), new Change.Activate(etag(a, f.ref()), Optional.empty(), Optional.empty()));
        write(a, BOTH, f.ref(), saveOf(f.ref(), etag(a, f.ref()), f.other()));
        String other = kind == Ref.Kind.CONNECTION ? "{\"adapter\":\"web\",\"removed\":[1],\"values\":\"x\"}" : "{\"instanceName\":[\"x\"],\"removed\":[1]}";
        storeDraft(f.ref(), other);
        storeBody(f.ref(), other);
        storeKeptBody(f.ref(), 1, other);
        assertEquals("bad-request draft", refusal(read(a, f.ref()).json()));
        a.store.list(new ConfigStore.Query(kind, Optional.empty(), Optional.empty(), 10, Optional.empty())).items().forEach(this::seen);
        history(a, f.ref());
        a.store.state(ConfigStore.Held.nothing());
        exported(a, EVERYTHING);
        document(a, EVERYTHING, List.of(f.file()));
        write(a, BOTH, f.ref(), saveOf(f.ref(), etag(a, f.ref()), f.draft()));
        assertNull(refusal(read(a, f.ref()).json()), "a save over it writes a draft a save writes");
    }

    @Test
    @Tag("4.5") @Tag("R1.2")
    void theImportOverARefusedDraftAnswersDraftWaitsAndShowsNoDraft() {
        Node a = node("a");
        Fixture f = fixture(Ref.Kind.CONNECTION);
        prepare(a, f);
        storeDraft(API, member(text(f.draft()), "\"" + MARKER + "\":1"));
        JsonObject plan = problems(a, EVERYTHING, List.of(f.file()), "problems");
        assertEquals(List.of("draft-waits"), codes(plan), plan.encode());
        assertNull(object(plan, API).getValue("draft"), plan.encode());
        assertFalse(plan.encode().contains(MARKER), plan.encode());
    }

    // ------------------------------------------------------------------------------------------------- going back and the activation

    /** A fault of a kept version that keeps its binding from verifying. */
    enum Unverified { BODY_CHANGED, FORMAT_CHANGED, TAG_CLEARED, NOT_READ, BODY_NULL }

    /** Asserts that {@code call} through {@code n} is refused with {@code status} and {@code code} and leaves {@code ref} as it was. */
    void refusedAsItWas(Node n, Ref ref, int status, String code, Executable call) {
        List<Object> before = sideEffects(n, ref);
        refused(status, code, call);
        assertEquals(before, sideEffects(n, ref), status + " " + code + " left everything as it was");
    }

    @ParameterizedTest
    @EnumSource(value = Ref.Kind.class, names = {"CONNECTION", "SYSTEM"})
    @Tag("5.1") @Tag("R1.1")
    void goingBackCopiesOnlyAKeptVersionWhoseBindingVerifiesAndRefusesInItsOrder(Ref.Kind kind) {
        Node a = node("a");
        Fixture f = fixture(kind);
        prepare(a, f);
        write(a, BOTH, f.ref(), new Change.Activate(etag(a, f.ref()), Optional.empty(), Optional.empty()));
        Object prepared = snapshot();
        ConfigStore.ObjectView copied = write(a, BOTH, f.ref(), new Change.GoBack(etag(a, f.ref()), 1));
        assertEquals(shown(f.first()), shown(copied.json().getJsonObject("draft")), "the control: version 1 verifies and is copied");
        for (Unverified fault : Unverified.values()) {
            setBack(prepared);
            switch (fault) {
                case BODY_CHANGED -> storeKeptBody(f.ref(), 1, text(f.other()));
                case FORMAT_CHANGED -> keptFormat(f.ref(), 1, 3);
                case TAG_CLEARED -> clearTag(f.ref(), 1);
                case NOT_READ -> storeKeptBody(f.ref(), 1, member(text(f.first()), "\"" + MARKER + "\":7.5"));
                case BODY_NULL -> dropKeptBody(f.ref(), 1);
            }
            List<Object> before = sideEffects(a, f.ref());
            ConfigRefusal r = refused(() -> a.store.write(BOTH, f.ref(), new Change.GoBack(etag(a, f.ref()), 1)));
            assertEquals("409 binding-fails", r.status() + " " + r.code(), fault + ": " + r.getMessage());
            assertEquals(new JsonObject().put("kind", kind.id()).put("key", f.ref().key()).put("version", 1), r.values(), fault.name());
            assertEquals(before, sideEffects(a, f.ref()), fault + ": nothing is written");
        }

        setBack(prepared);
        String stale = etag(a, f.ref());
        write(a, BOTH, f.ref(), saveOf(f.ref(), stale, f.other()));
        clearTag(f.ref(), 1);
        clearTag(f.ref(), 2);
        refusedAsItWas(a, f.ref(), 412, "changed", () -> a.store.write(BOTH, f.ref(), new Change.GoBack(stale, 9)));
        refusedAsItWas(a, f.ref(), 404, "not-found", () -> a.store.write(BOTH, f.ref(), new Change.GoBack(etag(a, f.ref()), 9)));
        refusedAsItWas(a, f.ref(), 404, "not-found", () -> a.store.write(BOTH, f.ref(), new Change.GoBack(etag(a, f.ref()), 0)));
        setBack(prepared);
        storeKeptBody(f.ref(), 1, f.refused().getFirst().text());
        refusedAsItWas(a, f.ref(), 409, "binding-fails", () -> a.store.write(BOTH, f.ref(), new Change.GoBack(etag(a, f.ref()), 1)));
        if (kind != Ref.Kind.CONNECTION) return;

        setBack(prepared);
        Node b = node("b", Map.of("web", SFTP, "sftp", SFTP, "tls", TLS));
        use("orders/send", "partner", f.ref().key(), "tls", "out", false);
        Object deployed = snapshot();
        refusedAsItWas(b, f.ref(), 422, "invalid", () -> b.store.write(BOTH, f.ref(), new Change.GoBack(etag(b, f.ref()), 1)));
        refusedAsItWas(a, f.ref(), 409, "adapter-differs", () -> a.store.write(BOTH, f.ref(), new Change.GoBack(etag(a, f.ref()), 1)));
        setBack(deployed);
        clearTag(f.ref(), 1);
        refusedAsItWas(b, f.ref(), 409, "binding-fails", () -> b.store.write(BOTH, f.ref(), new Change.GoBack(etag(b, f.ref()), 1)));
        refusedAsItWas(a, f.ref(), 409, "binding-fails", () -> a.store.write(BOTH, f.ref(), new Change.GoBack(etag(a, f.ref()), 1)));
    }

    /** Whether the snapshot of {@code n}'s environment holds {@code ref}. */
    static boolean inSnapshot(Node n, Ref ref) {
        return switch (ref.kind()) {
            case CONNECTION -> n.env.current().connection(ref.key()).isPresent();
            case SYSTEM -> n.env.current().instanceName(ref.key()).isPresent();
            case PARTY -> false;
        };
    }

    @ParameterizedTest
    @EnumSource(value = Ref.Kind.class, names = {"CONNECTION", "SYSTEM"})
    @Tag("5.2") @Tag("R1.1") @Tag("R2.7")
    void aRemovalInForceIsABodyAndAFormatOfSqlNullAndGoingBackToItGivesARemovalDraft(Ref.Kind kind) {
        Node a = node("a");
        Fixture f = fixture(kind);
        prepare(a, f);
        environment(a);
        assertTrue(inSnapshot(a, f.ref()), "version 1 is in the snapshot");
        write(a, BOTH, f.ref(), new Change.Remove(etag(a, f.ref())));
        JsonObject removed = write(a, BOTH, f.ref(), new Change.Activate(etag(a, f.ref()), Optional.empty(), Optional.empty())).json();
        assertEquals(2, removed.getInteger("version"));
        assertEquals(true, removed.getJsonObject("inForce").getBoolean("removed"));
        assertEquals("ok", removed.getJsonObject("inForce").getString("binding"), "the binding is over the body and the format of SQL NULL");
        JsonObject none = new JsonObject().put("text", null).put("format", null);
        assertEquals(none, storedBody(f.ref()), "the row holds a body and a format of SQL NULL");
        assertEquals(none, storedKeptBody(f.ref(), 2), "and so does its history row");
        envTick(a);
        assertFalse(inSnapshot(a, f.ref()), "a removal is in no snapshot");
        assertFalse(a.store.state(ConfigStore.Held.nothing()).changed().stream().anyMatch(c -> c.ref().equals(f.ref())), "nor in any node's state");

        write(a, BOTH, f.ref(), saveOf(f.ref(), etag(a, f.ref()), f.other()));
        write(a, BOTH, f.ref(), new Change.Activate(etag(a, f.ref()), Optional.empty(), Optional.empty()));
        Object later = snapshot();
        JsonObject toRemoval = write(a, BOTH, f.ref(), new Change.GoBack(etag(a, f.ref()), 2)).json().getJsonObject("draft");
        assertEquals(true, toRemoval.getBoolean("removed"), "going back to the removal gives a removal draft: " + toRemoval);
        assertEquals(new JsonObject().put("removed", true), new JsonObject(storedDraft(f.ref()).getString("text")));
        setBack(later);
        JsonObject toFirst = write(a, BOTH, f.ref(), new Change.GoBack(etag(a, f.ref()), 1)).json().getJsonObject("draft");
        assertEquals(false, toFirst.getBoolean("removed"));
        assertEquals(shown(f.first()), shown(toFirst), "going back to the version before it gives that version's body");
    }

    /** What the seam writes between an activation's first read of its row and its locks: the draft's text, or its format alone. */
    enum Between { TEXT, FORMAT }

    @ParameterizedTest
    @EnumSource(value = Ref.Kind.class, names = {"CONNECTION", "SYSTEM"})
    @Tag("5.3") @Tag("R1.5") @Tag("R1.7") @Tag("R2.14")
    void aDraftChangedBetweenTheActivationsFirstReadAndItsLocksIsChangedAndTheUsesStayAsTheyWere(Ref.Kind kind) {
        Node a = node("a");
        Fixture f = fixture(kind);
        prepare(a, f);
        Object prepared = snapshot();
        assertEquals(List.of(), secretUses(f.ref()), "the version in force names no secret");
        ConfigStore.ObjectView control = write(a, BOTH, f.ref(), new Change.Activate(etag(a, f.ref()), Optional.empty(), Optional.empty()));
        assertEquals(2, control.json().getInteger("version"), "the control: with the etag a read gives, the draft goes in force");
        if (kind == Ref.Kind.CONNECTION) assertNotEquals(List.of(), secretUses(f.ref()), "the control: the activation writes the uses of its secrets");
        AtomicBoolean armed = new AtomicBoolean();
        for (Between change : Between.values()) {
            setBack(prepared);
            switch (change) {
                case TEXT -> storeDraft(f.ref(), text(f.other()));
                case FORMAT -> draftFormat(f.ref(), 3);
            }
            String locked = etag(a, f.ref());
            setBack(prepared);
            List<Object> before = sideEffects(a, f.ref());
            a.store.beforeLocks(tx -> {
                if (!armed.get()) return;
                ConfigRows.ObjectRow r = tx.row(f.ref(), false).orElseThrow().copy();
                switch (change) {
                    case TEXT -> r.draft = text(f.other());
                    case FORMAT -> r.draftFormat = 3;
                }
                tx.put(r);
            });
            armed.set(true);
            ConfigRefusal r = refused(() -> a.store.write(BOTH, f.ref(), new Change.Activate(locked, Optional.empty(), Optional.empty())));
            armed.set(false);
            assertEquals("412 changed", r.status() + " " + r.code(), change + ": " + r.getMessage());
            assertEquals(locked, r.object().orElseThrow().etag(), change + ": expect is the etag of the locked row");
            assertEquals(before, sideEffects(a, f.ref()), change + ": the uses of secrets, and all else, are as before the call");
        }
    }

    @Test
    @Tag("5.4") @Tag("R1.13") @Tag("R3.11")
    void theFixturesWritesAreEveryChangeAndEachIsClassedAsActivatingOrNot() {
        Set<Class<?>> written = new java.util.HashSet<>();
        JsonObject now = new JsonObject().put("etag", "e").put("run", "r");
        for (Ref.Kind kind : List.of(Ref.Kind.CONNECTION, Ref.Kind.SYSTEM)) {
            Fixture f = fixture(kind);
            for (String name : writes(f)) changeOf(f, name, now).ifPresent(c -> written.add(c.getClass()));
            assertEquals(List.of("ACTIVATE"), activating(f), kind + ": the writes classed as activating");
        }
        assertEquals(Set.of(Change.class.getPermittedSubclasses()), written, "the fixture writes every permitted subclass of Change");
    }

    @ParameterizedTest
    @EnumSource(value = Ref.Kind.class, names = {"CONNECTION", "SYSTEM"})
    @Tag("5.5") @Tag("R1.10") @Tag("R3.4")
    void aVersionInForceThatDoesNotVerifyIsEqualToNoSaveGoingBackOrFile(Ref.Kind kind) {
        Node a = node("a");
        Fixture f = fixture(kind);
        prepare(a, f);
        List<ConfigStore.File> files = exported(a, EVERYTHING).files();
        Object prepared = snapshot();
        List<Function<String, Change>> equal = List.of(e -> saveOf(f.ref(), e, f.first()), e -> new Change.GoBack(e, 1));
        for (Function<String, Change> write : equal) {
            setBack(prepared);
            assertNull(write(a, BOTH, f.ref(), write.apply(etag(a, f.ref()))).json().getValue("draft"),
                    "the control: equal to the version in force, which verifies, the draft is dropped");
            for (Consumer<Ref> fault : List.<Consumer<Ref>>of(this::clearTag, r -> bodyFormat(r, 3))) {
                setBack(prepared);
                fault.accept(f.ref());
                JsonObject draft = write(a, BOTH, f.ref(), write.apply(etag(a, f.ref()))).json().getJsonObject("draft");
                assertNotNull(draft, "equal to a version in force that does not verify, it writes a draft");
                assertEquals(shown(f.first()), shown(draft));
            }
        }
        setBack(prepared);
        write(a, BOTH, f.ref(), new Change.Discard(etag(a, f.ref())));
        Object discarded = snapshot();
        JsonObject verified = object(dryRun(a, EVERYTHING, files), f.ref());
        assertEquals(List.of(true, "unchanged"), List.of(verified.getBoolean("inForce"), verified.getString("change")), "the control: " + verified);
        setBack(discarded);
        clearTag(f.ref());
        JsonObject unverified = object(dryRun(a, EVERYTHING, files), f.ref());
        assertEquals(List.of(false, "changed"), List.of(unverified.getBoolean("inForce"), unverified.getString("change")), unverified.encode());
    }

    // ------------------------------------------------------------------------------------------------- every verb

    /**
     * The writes of one object by one node, each stating the token the write before it answered, its {@code etag} or, for a
     * stop and a start, its {@code run}; never one a read gives. A refused write leaves the answer carried as it was.
     */
    final class Carried {
        private final Node n;
        private final Ref ref;
        private ConfigStore.ObjectView last;

        /** Starts from the object as {@code n} reads it, that of a key no row holds included. */
        Carried(Node n, Ref ref) {
            this.n = n;
            this.ref = ref;
            last = answer(n, ref);
        }

        /** The answer of the last write that went through, or the first read. */
        JsonObject last() {
            return last.json();
        }

        /** Writes {@code change} by {@code actor}; its answer is carried from now on. */
        ConfigStore.ObjectView write(Actor actor, Change change) {
            last = ConfigStoreContract.this.write(n, actor, ref, change);
            return last;
        }
    }

    /** What the answer of a write shows of its object. */
    enum Answer { REFUSED, DRAFT, REMOVAL_DRAFT, NO_DRAFT, CONSENTED, WITHDRAWN, IN_FORCE, STOPPED, STARTED }

    /** The secrets' uses of the object after a write: as they were, or those its body in force names. */
    enum Uses { AS_THEY_WERE, OF_THE_BODY_IN_FORCE }

    /**
     * What a write answers and leaves: what its answer shows, the status and code of its refusal or null, by how much it raises
     * the version, the change of the history row it adds or null for none, the action of the audit row it adds or null for
     * none, and the secrets' uses.
     */
    record Outcome(Answer answer, String refusal, int raises, String history, String audit, Uses uses) {
        static Outcome refused(String refusal) {
            return new Outcome(Answer.REFUSED, refusal, 0, null, null, Uses.AS_THEY_WERE);
        }

        static Outcome written(Answer answer, String history, String audit) {
            return new Outcome(answer, null, 0, history, audit, Uses.AS_THEY_WERE);
        }
    }

    /** Every action of the audit a write of {@link ConfigStore} writes. */
    static final List<String> ACTIONS = List.of("config.activate", "config.consent", "config.stop", "config.start", "config.mocks",
            "config.import", "config.name");

    /**
     * The table of verbs: what {@code change} of an object of {@code kind} answers and leaves, when the object is in the state the
     * verb works on (a draft to consent to, to discard or to activate, a version in force to stop, start or go back from).
     */
    static Outcome outcome(Ref.Kind kind, Change change) {
        return switch (change) {
            case Change.Save s -> switch (kind) {
                case CONNECTION -> Outcome.written(Answer.DRAFT, "save", null);
                case SYSTEM -> Outcome.refused("400 bad-request");
                case PARTY -> throw new IllegalArgumentException("a partner has no such verb");
            };
            case Change.SaveSystem s -> switch (kind) {
                case CONNECTION -> Outcome.refused("400 bad-request");
                case SYSTEM -> Outcome.written(Answer.DRAFT, "save", null);
                case PARTY -> throw new IllegalArgumentException("a partner has no such verb");
            };
            case Change.Remove r -> switch (kind) {
                case CONNECTION, SYSTEM -> Outcome.written(Answer.REMOVAL_DRAFT, "save", null);
                case PARTY -> throw new IllegalArgumentException("a partner has no such verb");
            };
            case Change.GoBack g -> switch (kind) {
                case CONNECTION, SYSTEM -> Outcome.written(Answer.DRAFT, "save", null);
                case PARTY -> throw new IllegalArgumentException("a partner has no such verb");
            };
            case Change.Discard d -> switch (kind) {
                case CONNECTION, SYSTEM -> Outcome.written(Answer.NO_DRAFT, "discard", null);
                case PARTY -> throw new IllegalArgumentException("a partner has no such verb");
            };
            case Change.Consent c -> switch (kind) {
                case CONNECTION -> Outcome.written(c.digest().isPresent() ? Answer.CONSENTED : Answer.WITHDRAWN, null, "config.consent");
                case SYSTEM -> Outcome.refused("409 nothing-to-consent");
                case PARTY -> throw new IllegalArgumentException("a partner has no such verb");
            };
            case Change.Activate a -> switch (kind) {
                case CONNECTION -> new Outcome(Answer.IN_FORCE, null, 1, "activate", "config.activate", Uses.OF_THE_BODY_IN_FORCE);
                case SYSTEM -> new Outcome(Answer.IN_FORCE, null, 1, "activate", "config.activate", Uses.AS_THEY_WERE);
                case PARTY -> throw new IllegalArgumentException("a partner has no such verb");
            };
            case Change.Stop s -> switch (kind) {
                case CONNECTION -> Outcome.written(Answer.STOPPED, "stop", "config.stop");
                case SYSTEM -> Outcome.refused("400 bad-request");
                case PARTY -> throw new IllegalArgumentException("a partner has no such verb");
            };
            case Change.Start s -> switch (kind) {
                case CONNECTION -> Outcome.written(Answer.STARTED, "start", "config.start");
                case SYSTEM -> Outcome.refused("400 bad-request");
                case PARTY -> throw new IllegalArgumentException("a partner has no such verb");
            };
            case Change.Mocks m -> switch (kind) {
                case CONNECTION, SYSTEM -> Outcome.refused("400 bad-request");
                case PARTY -> throw new IllegalArgumentException("a partner has no such verb");
            };
            case Change.Name m -> switch (kind) {
                case CONNECTION, SYSTEM -> Outcome.written(Answer.NO_DRAFT, "name", "config.name");
                case PARTY -> throw new IllegalArgumentException("a partner has no such verb");
            };
        };
    }

    /**
     * The writes the table is checked with, in order, each made from the answer of the last write that went through: every
     * change, each verb over an object it works on, with versions 1 to 4 put in force, the third by going back to the first and
     * the fourth a removal.
     */
    static List<Function<JsonObject, Change>> script(Ref.Kind kind) {
        Function<JsonObject, Change> activate = e -> new Change.Activate(e.getString("etag"), Optional.empty(), Optional.empty());
        Function<JsonObject, Change> discard = e -> new Change.Discard(e.getString("etag"));
        Function<JsonObject, Change> goBack = e -> new Change.GoBack(e.getString("etag"), 1);
        Function<JsonObject, Change> remove = e -> new Change.Remove(e.getString("etag"));
        Function<JsonObject, Change> stop = e -> new Change.Stop(e.getString("run"));
        Function<JsonObject, Change> start = e -> new Change.Start(e.getString("run"));
        Function<JsonObject, Change> mocks = e -> new Change.Mocks(false, true, Optional.empty());
        Function<JsonObject, Change> rename = e -> new Change.Name(e.getString("etag"), Optional.of("Renamed"), Optional.empty(), Optional.empty());
        return switch (kind) {
            case CONNECTION -> {
                Function<JsonObject, Change> partner = e -> new Change.Save(e.getString("etag"), "web", PARTNER, Optional.empty());
                Function<JsonObject, Change> plain = e -> new Change.Save(e.getString("etag"), "web", PLAIN, Optional.empty());
                Function<JsonObject, Change> consent = e -> new Change.Consent(e.getString("etag"), Optional.of(consentDigest(e)));
                Function<JsonObject, Change> withdraw = e -> new Change.Consent(e.getString("etag"), Optional.empty());
                yield List.of(partner, e -> new Change.SaveSystem(e.getString("etag"), "ACME"), mocks, consent, withdraw, consent, activate,
                        rename, stop, start, plain, discard, plain, activate, goBack, activate, remove, activate);
            }
            case SYSTEM -> {
                Function<JsonObject, Change> acme = e -> new Change.SaveSystem(e.getString("etag"), "ACME");
                Function<JsonObject, Change> test = e -> new Change.SaveSystem(e.getString("etag"), "ACME test");
                yield List.of(acme, e -> new Change.Save(e.getString("etag"), "web", PLAIN, Optional.empty()), stop, start,
                        e -> new Change.Consent(e.getString("etag"), Optional.of("00")), e -> new Change.Consent(e.getString("etag"), Optional.empty()),
                        mocks, activate, rename, test, discard, test, activate, goBack, activate, remove, activate);
            }
            case PARTY -> throw new IllegalArgumentException("a partner has no script");
        };
    }

    /** The object {@code ref} as {@code n} reads it, that of a key no row holds included. */
    ConfigStore.ObjectView answer(Node n, Ref ref) {
        try {
            return read(n, ref);
        } catch (ConfigRefusal notFound) {
            return seen(notFound.object().orElseThrow());
        }
    }

    /** The count of the audit rows of each action of {@link #ACTIONS}, in that order. */
    List<Integer> auditCounts() {
        return ACTIONS.stream().map(action -> audited(action).size()).toList();
    }

    /** The names of the secrets the version in force of {@code answer} names, in name order; none for a removal. */
    static List<String> secretsInForce(JsonObject answer) {
        JsonObject values = answer.getJsonObject("inForce").getJsonObject("values");
        TreeSet<String> names = new TreeSet<>();
        if (values != null) {
            for (Object v : values.getMap().values()) {
                if (v instanceof String s && s.startsWith("secret://")) names.add(s.substring("secret://".length()));
            }
        }
        return List.copyOf(names);
    }

    @ParameterizedTest
    @EnumSource(value = Ref.Kind.class, names = {"CONNECTION", "SYSTEM"})
    void everyVerbAnswersAndLeavesTheVersionTheHistoryTheAuditAndTheUsesAsTheTableSays(Ref.Kind kind) {
        Node a = node("a");
        partnerSecrets(a);
        Ref ref = fixture(kind).ref();
        Carried carried = new Carried(a, ref);
        Set<Class<?>> written = new java.util.HashSet<>();
        int step = 0;
        for (Function<JsonObject, Change> next : script(kind)) {
            Change change = next.apply(carried.last());
            written.add(change.getClass());
            Outcome expected = outcome(kind, change);
            String at = kind + " step " + ++step + ", " + change.getClass().getSimpleName();
            JsonObject before = answer(a, ref).json();
            List<JsonObject> history = history(a, ref);
            List<Integer> audit = auditCounts();
            List<String> uses = secretUses(ref);

            if (expected.answer() == Answer.REFUSED) {
                ConfigRefusal r = refused(() -> a.store.write(BOTH, ref, change));
                assertEquals(expected.refusal(), r.status() + " " + r.code(), at + ": " + r.getMessage());
                assertEquals(before, answer(a, ref).json(), at + " left the object as it was");
            } else {
                JsonObject answer = carried.write(BOTH, change).json();
                assertEquals(read(a, ref).json(), answer, at + " answers the object as a read gives it, so its token is carried");
            }
            JsonObject after = answer(a, ref).json();
            JsonObject draft = after.getJsonObject("draft");
            assertEquals(before.getInteger("version") + expected.raises(), after.getInteger("version"), at + ": the version");
            switch (expected.answer()) {
                case REFUSED -> { }
                case DRAFT -> {
                    assertNotNull(draft, at);
                    assertEquals(false, draft.getBoolean("removed"), at);
                    assertNull(draft.getValue("refused"), at);
                }
                case REMOVAL_DRAFT -> assertEquals(true, draft.getBoolean("removed"), at);
                case NO_DRAFT -> assertNull(draft, at);
                case CONSENTED -> {
                    assertEquals(true, draft.getBoolean("canWithdraw"), at);
                    assertNotNull(draft.getJsonObject("consent").getValue("given"), at);
                }
                case WITHDRAWN -> {
                    assertEquals(false, draft.getBoolean("canWithdraw"), at);
                    assertNull(draft.getJsonObject("consent").getValue("given"), at);
                }
                case IN_FORCE -> {
                    assertNull(draft, at);
                    JsonObject inForce = after.getJsonObject("inForce");
                    JsonObject was = before.getJsonObject("draft");
                    assertEquals(after.getInteger("version"), inForce.getInteger("version"), at);
                    assertEquals(was.getBoolean("removed"), inForce.getBoolean("removed"), at + ": the draft is in force");
                    if (!was.getBoolean("removed")) assertEquals(shown(was), shown(inForce), at + ": the draft is in force");
                }
                case STOPPED -> assertEquals("both", after.getJsonObject("stopped").getString("by"), at);
                case STARTED -> assertNull(after.getValue("stopped"), at);
            }
            List<JsonObject> rows = history(a, ref);
            if (expected.history() == null) {
                assertEquals(history, rows, at + " adds no history row");
            } else {
                assertEquals(history.size() + 1, rows.size(), at + " adds one history row");
                assertEquals(expected.history(), rows.getFirst().getString("change"), at + ": the change of its history row");
                assertEquals(history, rows.subList(1, rows.size()), at + " leaves the rows before it");
            }
            List<Integer> counts = auditCounts();
            for (int i = 0; i < ACTIONS.size(); i++) {
                int added = ACTIONS.get(i).equals(expected.audit()) ? 1 : 0;
                assertEquals(audit.get(i) + added, counts.get(i), at + ": the audit rows of " + ACTIONS.get(i));
            }
            switch (expected.uses()) {
                case AS_THEY_WERE -> assertEquals(uses, secretUses(ref), at + " leaves the secrets' uses");
                case OF_THE_BODY_IN_FORCE -> assertEquals(secretsInForce(after), secretUses(ref).stream().map(u -> u.substring(0, u.indexOf(' '))).toList(),
                        at + ": the secrets' uses are those of the body in force");
            }
        }
        assertEquals(Set.of(Change.class.getPermittedSubclasses()), written, kind + ": the script writes every change");
        assertEquals(4, carried.last().getInteger("version"), kind + ": versions 1 to 4 went in force");
    }

    // ------------------------------------------------------------------------------------------------- names

    ConfigStore.ObjectView create(Node n, ConfigStore.Create create) {
        return seen(n.store.create(BOTH, create));
    }

    /** Creates the partner {@code name} and answers its ref. */
    Ref partner(Node n, String name) {
        return Ref.partner(create(n, new ConfigStore.Create.Partner(name, Optional.empty())).json().getString("key"));
    }

    /** Creates the system {@code name} under the partner {@code partner}, or none, and answers its ref. */
    Ref system(Node n, String name, Optional<Ref> partner) {
        return Ref.system(create(n, new ConfigStore.Create.System(name, Optional.empty(), partner.map(Ref::key), name + " production"))
                .json().getString("key"));
    }

    /** A change of the name alone. */
    static Change.Name rename(String expect, String name) {
        return new Change.Name(expect, Optional.of(name), Optional.empty(), Optional.empty());
    }

    /** A move of a system to the partner {@code partner}, or out of any. */
    static Change.Name move(String expect, Optional<Ref> partner) {
        return new Change.Name(expect, Optional.empty(), Optional.empty(), Optional.of(partner.map(Ref::key)));
    }

    /** Removes the object {@code ref}, in force or never activated, and activates the removal, which a partner's removal is at once. */
    void removeInForce(Node n, Ref ref) {
        write(n, BOTH, ref, new Change.Remove(etag(n, ref)));
        if (ref.kind() != Ref.Kind.PARTY) activate(n, BOTH, ref);
    }

    @Test
    void theStoreMakesTheKeyAndANameIsUniqueByItsFoldUnderItsPartnerAndInItsSystem() {
        Node a = node("a");
        Ref acme = partner(a, "ACME");
        Ref globex = partner(a, "Globex");
        assertEquals(List.of("acme", "globex"), List.of(acme.key(), globex.key()));
        ConfigStore.ObjectView inAcme = create(a, new ConfigStore.Create.System("ACME ERP", Optional.of(" The books.\n"), Optional.of(acme.key()),
                "ACME production"));
        Ref inGlobex = system(a, "ACME ERP", Optional.of(globex));
        assertEquals("acme-erp", inAcme.json().getString("key"));
        assertEquals("acme-erp-2", inGlobex.key(), "the same name under another partner is another system");
        assertEquals("ACME ERP", inAcme.json().getString("name"));
        assertEquals("The books.", inAcme.json().getString("description"));
        assertEquals(new JsonObject().put("key", "acme").put("name", "ACME"), inAcme.json().getJsonObject("party"));
        assertEquals("ACME production", inAcme.json().getJsonObject("draft").getString("instanceName"), "the instance name is a draft");
        assertEquals(0, inAcme.json().getInteger("version"));
        assertEquals(read(a, Ref.system("acme-erp")).json(), inAcme.json(), "a create answers the object as a read gives it");
        assertEquals(List.of("save"), history(a, Ref.system("acme-erp")).stream().map(h -> h.getString("change")).toList());

        for (String same : List.of("ACME ERP", "acme  erp", " Acme Erp", "ＡＣＭＥ ＥＲＰ")) {
            ConfigRefusal r = refused(() -> a.store.create(BOTH, new ConfigStore.Create.System(same, Optional.empty(), Optional.of(acme.key()), "x")));
            assertEquals("409 name-taken", r.status() + " " + r.code(), same);
            assertEquals(new JsonObject().put("kind", "system").put("name", "ACME ERP"), r.values(), "the refusal names the other object, never its key");
        }
        refused(409, "name-taken", () -> a.store.create(BOTH, new ConfigStore.Create.Partner("globex", Optional.empty())));
        refused(422, "invalid", () -> a.store.create(BOTH, new ConfigStore.Create.Partner(" \t", Optional.empty())));
        refused(422, "invalid", () -> a.store.create(BOTH, new ConfigStore.Create.Partner("a​b", Optional.empty())));
        refused(422, "invalid", () -> a.store.create(BOTH, new ConfigStore.Create.Partner("x".repeat(101), Optional.empty())));
        refused(422, "invalid", () -> a.store.create(BOTH, new ConfigStore.Create.System("CRM", Optional.empty(), Optional.of("nobody"), "x")));

        ConfigStore.ObjectView rest = create(a, new ConfigStore.Create.Connection("acme-erp", "REST API", Optional.empty(), "web", PLAIN, Optional.empty()));
        assertEquals("acme-erp/rest-api", rest.json().getString("key"), "a connection's key is under its system");
        assertEquals("REST API", rest.json().getString("name"));
        create(a, new ConfigStore.Create.Connection("acme-erp-2", "REST API", Optional.empty(), "web", PLAIN, Optional.empty()));
        refused(409, "name-taken", () -> a.store.create(BOTH, new ConfigStore.Create.Connection("acme-erp", "rest api", Optional.empty(), "web", PLAIN,
                Optional.empty())));
        refused(422, "invalid", () -> a.store.create(BOTH, new ConfigStore.Create.Connection("nothing", "REST API", Optional.empty(), "web", PLAIN,
                Optional.empty())));
        assertEquals("x-rail8", system(a, "Rail8", Optional.empty()).key(), "a key never starts with a reserved word");
    }

    @Test
    void theLabelsOfObjectsAreReadAtOnceWithTheirPartnersAndWhetherTheirRemovalIsInForce() {
        Node a = node("a");
        Ref acme = partner(a, "ACME Corporation");
        Ref erp = system(a, "ERP", Optional.of(acme));
        Ref rest = Ref.connection(create(a, new ConfigStore.Create.Connection(erp.key(), "REST API", Optional.of("Its invoices"), "web", PLAIN,
                Optional.empty())).json().getString("key"));
        Ref books = system(a, "Books", Optional.empty());
        removeInForce(a, books);
        Map<Ref, ConfigStore.Label> labels = a.store.labels(Set.of(rest, erp, books, Ref.connection("crm/api"), Ref.partner("nobody")));
        assertEquals(Set.of(rest, erp, books), labels.keySet(), "a key no row holds has no label");
        ConfigStore.Label partner = new ConfigStore.Label(acme, "ACME Corporation", Optional.empty(), Optional.empty(), false);
        assertEquals(new ConfigStore.Label(rest, "REST API", Optional.of("Its invoices"), Optional.empty(), false), labels.get(rest));
        assertEquals(new ConfigStore.Label(erp, "ERP", Optional.empty(), Optional.of(partner), false), labels.get(erp),
                "a system's label carries its partner's, read with it");
        assertEquals(new ConfigStore.Label(books, "Books", Optional.empty(), Optional.empty(), true), labels.get(books), "a removed system keeps its name");
        assertEquals(Map.of(), a.store.labels(Set.of()));
    }

    @Test
    void aCreateNeverMakesAKeyAnyRowHoldsOrHeld() {
        Node a = node("a");
        Ref first = system(a, "Books", Optional.empty());
        removeInForce(a, first);
        assertEquals(1, read(a, first).json().getInteger("version"), "a system never activated is removed as version 1");
        assertEquals(true, read(a, first).json().getJsonObject("inForce").getBoolean("removed"));
        Ref second = system(a, "Books", Optional.empty());
        assertEquals(List.of("books", "books-2"), List.of(first.key(), second.key()), "the removed system freed its name and kept its key");
        for (int n = 3; n <= ConfigObjects.MAX_SUFFIX; n++) {
            write(a, BOTH, Ref.system("books-" + n), new Change.SaveSystem(etag(a, Ref.system("books-" + n)), "x", Optional.of("Books " + n)));
        }
        Ref drawn = system(a, "Books!", Optional.empty());
        assertTrue(drawn.key().matches("books-[a-z2-7]{8}"), drawn.key() + ": past the last suffix, the key ends in eight drawn characters");
    }

    @Test
    void aSaveThatCreatesAnObjectStatesItsNameAndNoOtherSaveDoes() {
        Node a = node("a");
        Ref used = Ref.connection("acme/used");
        use("orders/send", "out", used.key(), "web", "out", true);
        ConfigRefusal unnamed = refused(() -> a.store.write(CONNECTIONS, used, new Change.Save(etag(a, used), "web", PLAIN, Optional.empty())));
        assertEquals("422 invalid name", unnamed.status() + " " + unnamed.code() + " " + unnamed.values().getString("field"), unnamed.getMessage());
        ConfigStore.ObjectView saved = seen(a.store.write(CONNECTIONS, used, new Change.Save(etag(a, used), "web", PLAIN, Optional.empty(),
                Optional.of("Orders out"))));
        assertEquals("Orders out", saved.json().getString("name"), "the object a flow names but no row holds is created at its key");
        refused(422, "invalid", () -> a.store.write(CONNECTIONS, used, new Change.Save(etag(a, used), "web", PLAIN, Optional.empty(),
                Optional.of("Orders"))));
        refused(422, "invalid", () -> a.store.write(CONNECTIONS, ACME, new Change.SaveSystem(etag(a, ACME), "ACME", Optional.of(" "))));
        refused(409, "name-taken", () -> a.store.write(CONNECTIONS, Ref.connection("acme/other"), new Change.Save(etag(a, Ref.connection("acme/other")),
                "web", PLAIN, Optional.empty(), Optional.of("orders OUT"))));
        assertEquals("Orders out", read(a, used).json().getString("name"));
    }

    @Test
    void aRenameIsWrittenAtOnceAndLeavesTheGenerationTheActivationAndAConsentAsTheyWere() {
        Node a = node("a");
        partnerSecrets(a);
        inForce(a, API, PLAIN);
        inForce(a, FILES, PLAIN);
        save(a, API, PARTNER);
        consent(a, SECRETS, API);
        ConfigStore.ObjectView waiting = read(a, API);
        long generation = a.store.state(ConfigStore.Held.nothing()).generation();
        List<String> uses = secretUses(API);

        ConfigStore.ObjectView renamed = write(a, CONNECTIONS, API, new Change.Name(waiting.etag(), Optional.of(" Partner API "),
                Optional.of(Optional.of("Orders and invoices.")), Optional.empty()));
        assertEquals("Partner API", renamed.json().getString("name"));
        assertEquals("Orders and invoices.", renamed.json().getString("description"));
        assertEquals(read(a, API).json(), renamed.json());
        assertEquals(waiting.json().getInteger("version"), renamed.json().getInteger("version"), "a rename puts nothing in force");
        assertEquals(waiting.json().getString("activation"), renamed.json().getString("activation"));
        assertEquals(waiting.json().getJsonObject("draft"), renamed.json().getJsonObject("draft"), "the draft and its consent stay as they were");
        assertEquals(generation, a.store.state(ConfigStore.Held.nothing()).generation(), "a rename raises no generation");
        assertEquals(uses, secretUses(API));
        JsonObject row = history(a, API).getFirst();
        assertEquals("name", row.getString("change"));
        assertEquals(new JsonArray().add(new JsonObject().put("field", "name").put("from", nameOf(API)).put("to", "Partner API"))
                .add(new JsonObject().put("field", "description").put("from", null).put("to", "Orders and invoices.")), row.getJsonArray("diff"));
        JsonObject audit = audited("config.name").getLast();
        assertEquals(new JsonArray().add("name").add("description"), audit.getJsonObject("detail").getJsonArray("changed"), audit.encode());

        int rows = history(a, API).size();
        assertEquals(renamed.json(), write(a, CONNECTIONS, API, rename(renamed.etag(), "Partner API")).json(), "a rename to the same name");
        assertEquals(rows, history(a, API).size(), "a change that changes nothing writes no row");
        refused(412, "changed", () -> a.store.write(BOTH, API, new Change.Activate(waiting.etag(), Optional.empty(), Optional.empty())));
        refused(412, "changed", () -> a.store.write(CONNECTIONS, API, rename(waiting.etag(), "Other")));
        refused(409, "name-taken", () -> a.store.write(CONNECTIONS, API, rename(renamed.etag(), nameOf(FILES).toUpperCase(java.util.Locale.ROOT))));
        refused(422, "invalid", () -> a.store.write(CONNECTIONS, API, rename(renamed.etag(), "")));
        refused(400, "bad-request", () -> a.store.write(CONNECTIONS, API, move(renamed.etag(), Optional.empty())));
        ConfigStore.ObjectView active = activate(a, BOTH, API);
        assertEquals(waiting.json().getInteger("version") + 1, active.json().getInteger("version"), "the consent given before the rename still holds");
        ConfigStore.ObjectView cleared = write(a, CONNECTIONS, API, new Change.Name(active.etag(), Optional.empty(), Optional.of(Optional.empty()), Optional.empty()));
        assertNull(cleared.json().getValue("description"), "an empty description is none");
    }

    @Test
    void aMoveTakesASystemToAnotherPartnerOnlyWhileNoDeployedFlowUsesIt() {
        Node a = node("a");
        Ref acme = partner(a, "ACME");
        Ref globex = partner(a, "Globex");
        Ref initech = partner(a, "Initech");
        removeInForce(a, initech);
        Ref erp = system(a, "ERP", Optional.of(acme));
        Ref other = system(a, "ERP", Optional.of(globex));
        long generation = a.store.state(ConfigStore.Held.nothing()).generation();
        String read = etag(a, erp);

        ConfigRefusal taken = refused(() -> a.store.write(CONNECTIONS, erp, move(read, Optional.of(globex))));
        assertEquals("409 name-taken", taken.status() + " " + taken.code());
        assertEquals(new JsonObject().put("kind", "system").put("name", "ERP"), taken.values());
        refused(412, "changed", () -> a.store.write(CONNECTIONS, erp, move(etag(a, other), Optional.empty())));
        for (Ref nowhere : List.of(Ref.partner("nobody"), initech)) {
            ConfigRefusal r = refused(() -> a.store.write(CONNECTIONS, erp, move(read, Optional.of(nowhere))));
            assertEquals("422 invalid party", r.status() + " " + r.code() + " " + r.values().getString("field"), nowhere.key());
        }

        ConfigStore.ObjectView out = write(a, CONNECTIONS, erp, move(read, Optional.empty()));
        assertNull(out.json().getValue("party"));
        JsonObject row = history(a, erp).getFirst();
        assertEquals("move", row.getString("change"));
        assertEquals(new JsonArray().add(new JsonObject().put("field", "party").put("from", "ACME").put("to", null)), row.getJsonArray("diff"));
        refused(409, "name-taken", () -> a.store.write(CONNECTIONS, other, move(etag(a, other), Optional.empty())));
        ConfigStore.ObjectView in = write(a, CONNECTIONS, erp, new Change.Name(out.etag(), Optional.of("ACME ERP"), Optional.empty(), Optional.of(Optional.of(globex.key()))));
        assertEquals(new JsonObject().put("key", "globex").put("name", "Globex"), in.json().getJsonObject("party"));
        assertEquals("ACME ERP", in.json().getString("name"));
        assertEquals(generation, a.store.state(ConfigStore.Held.nothing()).generation(), "a move raises no generation");

        use("orders/send", "out", erp.key() + "/rest", "web", "out", true);
        use("invoices/send", "out", erp.key() + "/sftp", "sftp", "out", true);
        ConfigRefusal used = refused(() -> a.store.write(CONNECTIONS, erp, move(etag(a, erp), Optional.of(acme))));
        assertEquals("409 system-in-use", used.status() + " " + used.code(), used.getMessage());
        assertEquals(new JsonArray().add("invoices/send").add("orders/send"), used.detail().getJsonArray("flows"));
        write(a, CONNECTIONS, erp, rename(etag(a, erp), "Globex ERP"));
        assertEquals("Globex ERP", read(a, erp).json().getString("name"), "a rename is not a move: a flow that uses the system does not hold it");
    }

    @Test
    void aSaveThatCreatesASystemMayStateItsPartnerWhileAFlowUsesItAndNoOtherSaveDoes() {
        Node a = node("a");
        Ref acme = partner(a, "ACME");
        Ref initech = partner(a, "Initech");
        removeInForce(a, initech);
        Ref people = Ref.system("people");
        use("staff/sync", "in", "people/ldap", "ldap", "in", true);
        for (Ref nowhere : List.of(Ref.partner("nobody"), initech)) {
            ConfigRefusal r = refused(() -> a.store.write(CONNECTIONS, people, new Change.SaveSystem(etag(a, people), "PEOPLE",
                    Optional.of("People"), Optional.of(nowhere.key()))));
            assertEquals("422 invalid party", r.status() + " " + r.code() + " " + r.values().getString("field"), nowhere.key());
        }
        ConfigStore.ObjectView created = write(a, CONNECTIONS, people, new Change.SaveSystem(etag(a, people), "PEOPLE", Optional.of("People"),
                Optional.of(acme.key())));
        assertEquals(new JsonObject().put("key", acme.key()).put("name", "ACME"), created.json().getJsonObject("party"),
                "a partner stated at the creation is no move: the flow that uses the system does not hold it");
        refused(409, "name-taken", () -> a.store.write(CONNECTIONS, Ref.system("staff"), new Change.SaveSystem(etag(a, Ref.system("staff")), "STAFF",
                Optional.of("people"), Optional.of(acme.key()))));
        ConfigRefusal later = refused(() -> a.store.write(CONNECTIONS, people, new Change.SaveSystem(created.etag(), "PEOPLE", Optional.empty(),
                Optional.of(acme.key()))));
        assertEquals("422 invalid party", later.status() + " " + later.code() + " " + later.values().getString("field"), later.getMessage());
        ConfigRefusal moved = refused(() -> a.store.write(CONNECTIONS, people, move(created.etag(), Optional.empty())));
        assertEquals("409 system-in-use", moved.status() + " " + moved.code(), "a later change of the partner is a move");
    }

    @Test
    void aPartnerIsRemovedOnlyWhileNoSystemNamesItAndARemovedSystemFreesItsName() {
        Node a = node("a");
        Ref acme = partner(a, "ACME");
        ConfigStore.ObjectView partner = read(a, acme);
        assertEquals(List.of(1, false), List.of(partner.json().getInteger("version"), partner.json().getJsonObject("inForce").getBoolean("removed")),
                "a create puts a partner in force at once");
        Ref erp = system(a, "ERP", Optional.of(acme));
        Ref crm = system(a, "CRM", Optional.of(acme));
        ConfigRefusal inUse = refused(() -> a.store.write(BOTH, acme, new Change.Remove(etag(a, acme))));
        assertEquals("409 party-in-use", inUse.status() + " " + inUse.code(), inUse.getMessage());
        assertEquals(new JsonArray().add("CRM").add("ERP"), inUse.detail().getJsonArray("systems"));
        removeInForce(a, erp);
        write(a, CONNECTIONS, crm, move(etag(a, crm), Optional.empty()));
        ConfigStore.ObjectView removed = write(a, BOTH, acme, new Change.Remove(etag(a, acme)));
        assertEquals(List.of(2, true), List.of(removed.json().getInteger("version"), removed.json().getJsonObject("inForce").getBoolean("removed")),
                "the removal is in force at once");
        refused(404, "not-found", () -> a.store.write(BOTH, acme, new Change.Remove(removed.etag())));
        refused(400, "bad-request", () -> a.store.write(BOTH, acme, new Change.Activate(removed.etag(), Optional.empty(), Optional.empty())));
        assertEquals("acme-2", partner(a, "ACME").key(), "the name is free, the key is not");
        ConfigRefusal back = refused(() -> a.store.write(CONNECTIONS, erp, new Change.SaveSystem(etag(a, erp), "ERP again")));
        assertEquals("422 invalid party", back.status() + " " + back.code() + " " + back.values().getString("field"), "no system comes back under a removed partner");
    }

    @Test
    void anObjectComesBackOnlyWhileItsNameIsFree() {
        Node a = node("a");
        inForce(a, API, PLAIN);
        removeInForce(a, API);
        Ref same = Ref.connection("acme/same");
        save(a, same, PLAIN);
        write(a, CONNECTIONS, same, rename(etag(a, same), nameOf(API)));
        assertEquals(nameOf(API), read(a, same).json().getString("name"), "a removed object frees its name");
        refused(409, "name-taken", () -> a.store.write(CONNECTIONS, API, new Change.Save(etag(a, API), "web", PLAIN, Optional.empty())));
        refused(409, "name-taken", () -> a.store.write(CONNECTIONS, API, new Change.GoBack(etag(a, API), 1)));

        write(a, CONNECTIONS, same, rename(etag(a, same), "Same"));
        save(a, API, PLAIN);
        write(a, CONNECTIONS, same, rename(etag(a, same), nameOf(API)));
        refused(409, "name-taken", () -> a.store.write(CONNECTIONS, API, new Change.Activate(etag(a, API), Optional.empty(), Optional.empty())));
        write(a, CONNECTIONS, same, rename(etag(a, same), "Same"));
        assertEquals(3, activate(a, API).json().getInteger("version"), "back once its name is free");
    }

    @Test
    void theThreeKindsGoOutAndComeBackWithTheirNamesAndPartners() {
        Node a = node("a");
        Object empty = snapshot();
        Ref acme = Ref.partner(create(a, new ConfigStore.Create.Partner("ACME", Optional.of("Our biggest customer."))).json().getString("key"));
        Ref erp = system(a, "ERP", Optional.of(acme));
        activate(a, BOTH, erp);
        Ref rest = Ref.connection(create(a, new ConfigStore.Create.Connection(erp.key(), "REST API", Optional.of("Orders."), "web", PLAIN, Optional.empty()))
                .json().getString("key"));
        activate(a, BOTH, rest);
        List<ConfigStore.File> files = exported(a, EVERYTHING).files();
        assertEquals(List.of("connection/erp/rest-api.yaml", "party/acme.yaml", "system/erp.yaml"), files.stream().map(ConfigStore.File::path).sorted().toList());
        Map<String, String> texts = new java.util.TreeMap<>();
        files.forEach(f -> texts.put(f.path(), f.text()));
        assertEquals("schemaVersion: 1\nkind: environment.party\nkey: acme\nname: ACME\ndescription: Our biggest customer.\n", texts.get("party/acme.yaml"));
        assertEquals("schemaVersion: 2\nkind: environment.system\nkey: erp\nname: ERP\nparty: acme\ninstanceName: ERP production\n", texts.get("system/erp.yaml"));
        assertTrue(texts.get("connection/erp/rest-api.yaml").startsWith("schemaVersion: 2\nkind: environment.connection\nkey: erp/rest-api\nname: REST API\n"
                + "description: Orders.\n"), texts.get("connection/erp/rest-api.yaml"));

        setBack(empty);
        JsonObject plan = dryRun(a, EVERYTHING, files);
        for (Ref ref : List.of(acme, erp, rest)) assertEquals("created", object(plan, ref).getString("change"), ref.key());
        imported(a, EVERYTHING, files, Optional.empty());
        assertEquals("Our biggest customer.", read(a, acme).json().getString("description"));
        assertEquals(new JsonObject().put("key", "acme").put("name", "ACME"), read(a, erp).json().getJsonObject("party"));
        assertEquals("REST API", read(a, rest).json().getString("name"));
        activate(a, BOTH, erp);
        activate(a, BOTH, rest);
        Map<String, String> again = new java.util.TreeMap<>();
        exported(a, EVERYTHING).files().forEach(f -> again.put(f.path(), f.text()));
        assertEquals(texts, again, "the imported partner, which no activation puts in force, goes out with the rest");
        assertEquals("unchanged", object(dryRun(a, EVERYTHING, files), erp).getString("change"));
        refused(409, "party-in-use", () -> a.store.write(BOTH, acme, new Change.Remove(etag(a, acme))));
        system(a, "CRM", Optional.of(acme));

        write(a, CONNECTIONS, erp, new Change.Name(etag(a, erp), Optional.of("Old ERP"), Optional.empty(), Optional.of(Optional.empty())));
        JsonObject relabel = dryRun(a, EVERYTHING, files);
        assertEquals("changed", object(relabel, erp).getString("change"));
        imported(a, EVERYTHING, files, Optional.empty());
        assertEquals("ERP", read(a, erp).json().getString("name"), "the import writes the names at once");
        assertEquals("move", history(a, erp).getFirst().getString("change"));
    }

    @Test
    void theImportListsANameMissingTakenOrAPartnerMissingOrRemoved() {
        Node a = node("a");
        Ref acme = partner(a, "ACME");
        system(a, "ERP", Optional.of(acme));
        removeInForce(a, partner(a, "Gone"));
        List<ConfigStore.File> files = List.of(
                new ConfigStore.File("party/gone.yaml", "schemaVersion: 1\nkind: environment.party\nkey: gone\nname: Gone\n"),
                new ConfigStore.File("system/left.yaml", "schemaVersion: 2\nkind: environment.system\nkey: left\nname: Left\nparty: gone\ninstanceName: L\n"),
                new ConfigStore.File("system/old.yaml", "schemaVersion: 1\nkind: environment.system\nkey: old\ninstanceName: Old\n"),
                new ConfigStore.File("system/copy.yaml", "schemaVersion: 2\nkind: environment.system\nkey: copy\nname: erp\nparty: acme\ninstanceName: Copy\n"),
                new ConfigStore.File("system/lost.yaml", "schemaVersion: 2\nkind: environment.system\nkey: lost\nname: Lost\nparty: nobody\ninstanceName: Lost\n"),
                new ConfigStore.File("system/twin-a.yaml", "schemaVersion: 2\nkind: environment.system\nkey: twin-a\nname: Twin\ninstanceName: A\n"),
                new ConfigStore.File("system/twin-b.yaml", "schemaVersion: 2\nkind: environment.system\nkey: twin-b\nname: twin\ninstanceName: B\n"),
                new ConfigStore.File("party/new.yaml", "schemaVersion: 1\nkind: environment.party\nkey: new\nname: New\n"),
                new ConfigStore.File("system/found.yaml", "schemaVersion: 2\nkind: environment.system\nkey: found\nname: Found\nparty: new\ninstanceName: F\n"));
        JsonObject plan = problems(a, EVERYTHING, files, "problems");
        Map<String, String> codes = new java.util.TreeMap<>();
        for (Object o : plan.getJsonArray("problems")) {
            JsonObject p = (JsonObject) o;
            codes.put(p.getString("path"), p.getString("code"));
        }
        assertEquals(Map.of("system/old.yaml", "name-missing", "system/copy.yaml", "name-taken", "system/lost.yaml", "party-missing",
                "system/twin-b.yaml", "name-taken", "system/left.yaml", "party-missing"), codes, plan.encode());
    }
}
