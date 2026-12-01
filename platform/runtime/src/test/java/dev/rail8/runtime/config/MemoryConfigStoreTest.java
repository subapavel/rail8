package dev.rail8.runtime.config;

import dev.rail8.runtime.secret.MemorySecretStores;
import dev.rail8.runtime.secret.SecretStore;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.random.RandomGenerator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;


/** The in-memory store passes the {@link ConfigStoreContract}: the nodes' stores share one {@link MemoryConfigRows.Db}. */
class MemoryConfigStoreTest extends ConfigStoreContract {

    final MemorySecretStores secretStores = new MemorySecretStores();
    final MemoryConfigRows.Db db = new MemoryConfigRows.Db();

    @Override
    SecretStore secretStore(String node, Map<String, String> env, FakeClock clock, FakeTimer timer) {
        synchronized (db) {
            ConfigStore.NodeReport before = db.nodes.get(node);
            db.lease(node, before == null ? 1 : before.epoch() + 1);
        }
        return secretStores.start(node, env, clock, timer);
    }

    @Override
    ConfigObjects configStore(SecretStore secrets, Function<String, Optional<ConfigObjects.Adapter>> adapters, Clock clock, RandomGenerator random,
                              Consumer<String> warn, ConfigFiles files) {
        return new ConfigObjects(new MemoryConfigRows(db, secrets), secrets, adapters, clock, random, warn, files);
    }

    @Override
    void deploySystem(String system, JsonObject definition) {
        synchronized (db) {
            db.systems.put(system, definition.copy());
        }
    }

    @Override
    void use(String flow, String step, String connection, String adapter, String direction, boolean address) {
        synchronized (db) {
            db.uses.add(new ConfigRows.Use(flow, step, connection, adapter, direction, address));
        }
    }

    @Override
    void auditFails(boolean fails) {
        synchronized (db) {
            db.auditFails = fails;
        }
    }

    @Override
    List<JsonObject> audit(String action) {
        synchronized (db) {
            return db.audit.stream().filter(a -> a.getString("action").equals(action))
                    .map(a -> new JsonObject().put("actor", a.getString("actor")).put("subject", a.getString("subject")).put("detail", a.getJsonObject("detail")))
                    .toList();
        }
    }

    private ConfigRows.ObjectRow row(Ref ref) {
        ConfigRows.ObjectRow r = db.objects.get(ref);
        if (r == null) throw new AssertionError("no row of " + ref);
        return r;
    }

    @Override
    void tamperBody(Ref ref, JsonObject body) {
        synchronized (db) {
            row(ref).body = body.encode();
        }
    }

    @Override
    void unbind(Ref ref) {
        synchronized (db) {
            row(ref).keyId = null;
            row(ref).tag = null;
        }
    }

    @Override
    void tamperDraft(Ref ref, JsonObject draft) {
        synchronized (db) {
            row(ref).draft = draft.encode();
        }
    }

    @Override
    void tamperHistoryBody(Ref ref, int version, JsonObject body) {
        synchronized (db) {
            db.history.stream().filter(h -> h.ref.equals(ref) && h.change.equals("activate") && h.version == version).findFirst()
                    .orElseThrow().body = body.encode();
        }
    }

    @Override
    JsonObject consentOf(Ref ref) {
        synchronized (db) {
            ConfigRows.ObjectRow r = row(ref);
            return new JsonObject().put("consent", base64(r.consent)).put("keyId", base64(r.consentKeyId)).put("tag", base64(r.consentTag))
                    .put("at", r.consentAt == null ? null : r.consentAt.toString()).put("by", r.consentBy);
        }
    }

    private static String base64(byte[] bytes) {
        return bytes == null ? null : Base64.getEncoder().encodeToString(bytes);
    }

    @Override
    void copyIds(Ref from, Ref to) {
        synchronized (db) {
            ConfigRows.ObjectRow source = row(from);
            ConfigRows.ObjectRow target = row(to);
            target.incarnation = source.incarnation;
            target.draftId = source.draftId;
            target.activation = source.activation;
        }
    }

    @Override
    void putConsent(Ref ref, JsonObject consent) {
        synchronized (db) {
            ConfigRows.ObjectRow r = row(ref);
            Base64.Decoder b64 = Base64.getDecoder();
            r.consent = b64.decode(consent.getString("consent"));
            r.consentKeyId = b64.decode(consent.getString("keyId"));
            r.consentTag = b64.decode(consent.getString("tag"));
            r.consentAt = java.time.Instant.parse(consent.getString("at"));
            r.consentBy = consent.getString("by");
        }
    }

    @Override
    void tamperSecret(String name) {
        secretStores.tamper(name);
    }

    @Override
    void deleteRow(Ref ref) {
        synchronized (db) {
            db.objects.remove(ref);
            db.history.removeIf(h -> h.ref.equals(ref));
        }
    }

    @Override
    Object snapshot() {
        synchronized (db) {
            return db.copy();
        }
    }

    @Override
    void setBack(Object snapshot) {
        synchronized (db) {
            MemoryConfigRows.Db back = ((MemoryConfigRows.Db) snapshot).copy();
            back.audit = db.audit;
            back.nodes = db.nodes;
            back.lapsed = db.lapsed;
            db.take(back);
        }
    }

    @Override
    void setBackKeepingHistory(Object snapshot) {
        synchronized (db) {
            MemoryConfigRows.Db back = ((MemoryConfigRows.Db) snapshot).copy();
            back.history = db.history;
            back.nextId = db.nextId;
            back.audit = db.audit;
            back.nodes = db.nodes;
            back.lapsed = db.lapsed;
            db.take(back);
        }
    }

    @Override
    int historyRows(Ref ref) {
        synchronized (db) {
            return (int) db.history.stream().filter(h -> h.ref.equals(ref)).count();
        }
    }

    @Override
    long epoch(String node) {
        synchronized (db) {
            return db.nodes.get(node).epoch();
        }
    }

    @Override
    void lapse(String node) {
        synchronized (db) {
            db.lapsed.add(node);
        }
    }

    private ConfigRows.History activation(Ref ref, int version) {
        return db.history.stream().filter(h -> h.ref.equals(ref) && h.change.equals("activate") && h.version == version).findFirst().orElseThrow();
    }

    @Override
    void clearTag(Ref ref) {
        synchronized (db) {
            row(ref).tag = null;
        }
    }

    @Override
    void clearTag(Ref ref, int version) {
        synchronized (db) {
            activation(ref, version).tag = null;
        }
    }

    @Override
    void removeVersion(Ref ref, int version) {
        synchronized (db) {
            db.history.remove(activation(ref, version));
        }
    }

    @Override
    void consentBy(Ref ref, String by) {
        synchronized (db) {
            row(ref).consentBy = by;
        }
    }

    @Override
    void counters(Ref ref, long revision, long generation) {
        synchronized (db) {
            row(ref).revision = revision;
            activation(ref, row(ref).version).generation = generation;
        }
    }

    @Override
    void unuse(String connection) {
        synchronized (db) {
            db.uses.removeIf(u -> u.connection().equals(connection));
        }
    }

    @Override
    List<String> secretUses(Ref ref) {
        synchronized (db) {
            return new java.util.TreeMap<>(db.secretUses.getOrDefault(ref.key(), Map.of())).entrySet().stream()
                    .map(e -> e.getKey() + " " + e.getValue()).toList();
        }
    }

    @Override
    void storeDraft(Ref ref, String text) {
        synchronized (db) {
            row(ref).draft = text;
        }
    }

    @Override
    void draftFormat(Ref ref, int format) {
        synchronized (db) {
            row(ref).draftFormat = format;
        }
    }

    @Override
    void storeBody(Ref ref, String text) {
        synchronized (db) {
            row(ref).body = text;
        }
    }

    @Override
    void storeKeptBody(Ref ref, int version, String text) {
        synchronized (db) {
            activation(ref, version).body = text;
        }
    }

    @Override
    void bodyFormat(Ref ref, int format) {
        synchronized (db) {
            row(ref).format = format;
        }
    }

    @Override
    void keptFormat(Ref ref, int version, int format) {
        synchronized (db) {
            activation(ref, version).format = format;
        }
    }

    @Override
    JsonObject storedDraft(Ref ref) {
        synchronized (db) {
            ConfigRows.ObjectRow r = row(ref);
            return new JsonObject().put("text", r.draft).put("id", r.draftId == null ? null : Long.toString(r.draftId)).put("format", r.draftFormat);
        }
    }

    @Override
    boolean storesTextAsWritten() {
        return true;
    }

    @Override
    JsonObject storedBody(Ref ref) {
        synchronized (db) {
            return new JsonObject().put("text", row(ref).body).put("format", row(ref).format);
        }
    }

    @Override
    JsonObject storedKeptBody(Ref ref, int version) {
        synchronized (db) {
            ConfigRows.History h = activation(ref, version);
            return new JsonObject().put("text", h.body).put("format", h.format);
        }
    }

    @Override
    void dropKeptBody(Ref ref, int version) {
        synchronized (db) {
            ConfigRows.History h = activation(ref, version);
            h.body = null;
            h.format = null;
        }
    }

    @Override
    void bindChange(Ref ref, String change) {
        synchronized (db) {
            ConfigRows.History version1 = activation(ref, 1);
            ConfigRows.History h = db.history.stream().filter(r -> r.ref.equals(ref) && r.change.equals(change)).findFirst().orElseThrow();
            h.keyId = version1.keyId.clone();
            h.tag = version1.tag.clone();
        }
    }

    @Test
    @Tag("4.6") @Tag("R2.12")
    void theReaderIsGivenTheTextAsWrittenAndReadsNoneButAnObjectAsASaveWritesIt() {
        Node a = node("a");
        save(a, API, PLAIN);
        String deep = "[".repeat(2_000) + "]".repeat(2_000);
        List<String> unread = List.of(
                "{\"adapter\":\"web\",\"values\":{\"inbox\":\"/old\",\"inbox\":\"/in\",\"url\":\"https://plain.example/api\"}}",
                "{\"adapter\":\"web\",\"values\":{\"inbox\":\"/in\",\"timeoutMs\":3.0E+4,\"url\":\"https://plain.example/api\"}}",
                "{\"adapter\":\"web\",\"values\":{\"inbox\":\"/in\",\"timeoutMs\":30000.0,\"url\":\"https://plain.example/api\"}}",
                "{\"adapter\":\"web\",\"values\":{\"inbox\":\"/in\",\"timeoutMs\":9007199254740993,\"url\":\"https://plain.example/api\"}}",
                "{\"adapter\":\"web\",\"values\":{\"inbox\":\"/in\",\"path\":\"/\\ud800\",\"url\":\"https://plain.example/api\"}}",
                "{\"adapter\":\"web\",\"values\":{\"inbox\":\"/in\",\"path\":\"" + "x".repeat(131_072) + "\",\"url\":\"https://plain.example/api\"}}",
                "{\"adapter\":\"web\",\"values\":{\"inbox\":\"/in\",\"url\":\"https://plain.example/api\"},\"deep\":" + deep + "}",
                "[1]", "\"x\"", "{} {}", "{\"adapter\":\"web\"", "");
        for (String text : unread) {
            storeDraft(API, text);
            assertEquals("invalid draft", refusal(read(a, API).json()), text.length() > 200 ? text.substring(0, 200) : text);
        }
        storeDraft(API, "{\"adapter\":\"web\",\"values\":{\"inbox\":\"/in\",\"timeoutMs\":30000,\"url\":\"https://plain.example/api\"}}");
        assertNull(refusal(read(a, API).json()), "the same body written as a save writes it is read");
    }
}
