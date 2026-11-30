package dev.rail8.runtime.secret;

import dev.rail8.api.Secret;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import dev.rail8.runtime.deploy.Secrets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The in-memory store passes the {@link SecretStoreContract}, and refuses a store beyond its limits. */
class MemorySecretStoreTest extends SecretStoreContract {

    final MemorySecretRows.Db db = new MemorySecretRows.Db();
    final Map<String, Long> epochs = new HashMap<>();

    /** Told, for each write, the connection its work ran on and whether it committed: what a table of bound rows needs to keep its changes. */
    final List<java.util.function.BiConsumer<io.vertx.sqlclient.SqlConnection, Boolean>> ended = new java.util.ArrayList<>();
    /** Whether a write's work runs on a connection of its own, as in Postgres, instead of none. */
    boolean transactional;

    @Override SecretRows rows() {
        SecretRows real = new MemorySecretRows(db);
        return transactional ? withConnections(real) : real;
    }

    @SuppressWarnings("unchecked")
    private SecretRows withConnections(SecretRows real) {
        return (SecretRows) java.lang.reflect.Proxy.newProxyInstance(SecretRows.class.getClassLoader(), new Class<?>[]{SecretRows.class}, (proxy, method, args) -> {
            try {
                if (!method.getName().equals("write")) return method.invoke(real, args);
                io.vertx.sqlclient.SqlConnection connection = (io.vertx.sqlclient.SqlConnection) java.lang.reflect.Proxy.newProxyInstance(
                        SecretRows.class.getClassLoader(), new Class<?>[]{io.vertx.sqlclient.SqlConnection.class}, (c, m, a) -> switch (m.getName()) {
                            case "hashCode" -> System.identityHashCode(c);
                            case "equals" -> c == a[0];
                            default -> "connection";
                        });
                java.util.function.Function<SecretRows.Tx, io.vertx.core.Future<Object>> work = (java.util.function.Function<SecretRows.Tx, io.vertx.core.Future<Object>>) args[1];
                io.vertx.core.Future<Object> done = (io.vertx.core.Future<Object>) method.invoke(real, args[0], (java.util.function.Function<SecretRows.Tx, io.vertx.core.Future<Object>>) tx ->
                        work.apply((SecretRows.Tx) java.lang.reflect.Proxy.newProxyInstance(SecretRows.class.getClassLoader(), new Class<?>[]{SecretRows.Tx.class},
                                (t, m, a) -> {
                                    try {
                                        return m.getName().equals("connection") ? connection : m.invoke(tx, a);
                                    } catch (java.lang.reflect.InvocationTargetException failure) {
                                        throw failure.getCause();
                                    }
                                })));
                done.onComplete(result -> ended.forEach(e -> e.accept(connection, result.succeeded())));
                return done;
            } catch (java.lang.reflect.InvocationTargetException failure) {
                throw failure.getCause();
            }
        });
    }

    /** A table of bound rows, {@code under} of them under the previous key {@code K1}: its changes are kept only by a write that commits. */
    final class Table implements SecretStore.BoundRows {
        long under;
        private final Map<io.vertx.sqlclient.SqlConnection, Long> moved = new java.util.IdentityHashMap<>();

        Table(long under) {
            this.under = under;
            ended.add((connection, committed) -> {
                Long n = moved.remove(connection);
                if (committed && n != null) this.under -= n;
            });
        }

        @Override public io.vertx.core.Future<Long> countUnder(io.vertx.sqlclient.SqlConnection tx, byte[] keyId) {
            return io.vertx.core.Future.succeededFuture(java.util.Arrays.equals(keyId, Seal.keyId(K1)) ? under - moved.getOrDefault(tx, 0L) : 0L);
        }

        @Override public io.vertx.core.Future<Integer> bindAgain(io.vertx.sqlclient.SqlConnection tx, int max) {
            long n = under - moved.getOrDefault(tx, 0L);
            moved.merge(tx, n, Long::sum);
            return io.vertx.core.Future.succeededFuture((int) n);
        }
    }

    @Test
    void aStopBetweenTheLastRebindAndTheEventLeavesBothToTheNextTick() {
        transactional = true;
        Node a = start("a", K1);
        SecretStore.Binding old = bind(a, "a setting");
        a = restart(a, K2, K1);
        Table table = new Table(1);
        a.store.register(table);
        db.auditFails(true);
        failingTick(a);
        assertEquals(1, table.under, "the rebind did not outlive the event it belongs to");
        assertEquals(List.of(), audit("secret.key-changed"));
        assertTrue(a.store.verify(old, "a setting".getBytes()), "the previous key is kept");
        db.auditFails(false);
        a.tick();
        assertEquals(0, table.under);
        assertEquals(1, audit("secret.key-changed").size(), "the retry finishes the change");
        assertFalse(a.store.verify(old, "a setting".getBytes()), "and the key is dropped after it");
        assertNoValueCaptured();
    }

    @Override long join(String node) {
        long epoch = epochs.merge(node, 1L, Long::sum);
        db.node(node, epoch, true);
        return epoch;
    }

    @Override void leave(String node) { db.node(node, epochs.getOrDefault(node, 0L), false); }

    @Override void hear(SecretStore store) { db.listen(store::notice); }

    @Override void awaitNotices() { }

    @Override void dropNotices(boolean drop) { db.dropNotices(drop); }

    @Override Map<String, SecretRows.Stored> stored() { return db.rows(); }

    @Override SecretRows.Head head() { return db.head(); }

    @Override void restore(SecretRows.Head head, Map<String, SecretRows.Stored> rows) { db.restore(head, rows); }

    @Override void tamper(String name) {
        SecretRows.Stored row = db.rows().get(name);
        byte[] sealed = row.sealed().clone();
        sealed[0] ^= 1;
        db.put(new SecretRows.Stored(row.meta(), sealed));
    }

    @Override void forge(String node, byte[] keyId) {
        db.forge(new SecretRows.NodeKeys(node, 1, 1L, keyId, null));
        epochs.put(node, 1L);
    }

    @Override void use(String name, String userKind, String userId, Set<Secret.Kind> kinds) {
        db.use(new SecretRows.Use(name, userKind, userId, kinds));
    }

    @Override void unknownRecord(String pkg) { db.unknownRecord(pkg); }

    @Override void auditFails(boolean fails) { db.auditFails(fails); }

    @Override List<JsonObject> audit(String action) {
        return db.audit().stream().filter(a -> a.action().equals(action)).map(MemorySecretRows.Audit::detail).toList();
    }

    @Override List<String> actors(String action) {
        return db.audit().stream().filter(a -> a.action().equals(action)).map(a -> a.name() + "/" + a.via()).toList();
    }

    @Override void put(SecretRows.Stored row) { db.put(row); }

    @Override <T> T inTx(java.util.function.Function<io.vertx.sqlclient.SqlConnection, io.vertx.core.Future<T>> work) {
        return await(work.apply(null));
    }

    @Test
    void aWriteThatItsNodeCannotReadBackIsWrittenUnread() {
        Node a = start("a", K1);
        db.readsFail(true);
        SecretRefused r = refused(a.store.create(ALICE, value("db", "the-value")));
        assertEquals(503, r.status());
        assertEquals("written-unread", r.code());
        assertEquals(1, db.rows().size(), "the change is written");
        db.readsFail(false);
        a.tick();
        assertEquals(java.util.Optional.of("the-value"), read(a, "db"), "in force within one tick");
        assertNoValueCaptured();
    }

    @Test
    void threeFailedLooksMakeTheNodeDegradedWithOneWarning() {
        Node a = start("a", K1);
        db.readsFail(true);
        failingTick(a);
        failingTick(a);
        assertEquals(dev.rail8.api.Health.Status.UP, a.store.health().status(), "not after two");
        failingTick(a);
        assertEquals(dev.rail8.api.Health.Status.DEGRADED, a.store.health().status());
        assertTrue(a.store.health().toString().contains("2026-11-25T10:00:00Z"), "it names its last good read: " + a.store.health());
        failingTick(a);
        assertEquals(1, a.warnings.stream().filter(w -> w.contains("could not be read")).count(), "one warning, not one a tick");
        db.readsFail(false);
        a.tick();
        assertEquals(dev.rail8.api.Health.Status.UP, a.store.health().status());
    }

    @Test
    void aLookThatEndsAfterAWriteNeverPublishesOverIt() {
        MemorySecretRows inner = new MemorySecretRows(db);
        io.vertx.core.Promise<Void> gate = io.vertx.core.Promise.promise();
        boolean[] armed = {false};
        SecretRows slow = new SecretRows() {
            @Override public io.vertx.core.Future<Head> head() { return inner.head(); }
            @Override public io.vertx.core.Future<Snapshot> snapshot(int maxRow) {
                io.vertx.core.Future<Snapshot> read = inner.snapshot(maxRow);
                if (!armed[0]) return read;
                armed[0] = false;
                return read.compose(taken -> gate.future().map(taken));   // read now, handed on later
            }
            @Override public <T> io.vertx.core.Future<T> write(java.util.Collection<String> names, java.util.function.Function<Tx, io.vertx.core.Future<T>> work) {
                return inner.write(names, work);
            }
            @Override public io.vertx.core.Future<List<NodeKeys>> liveNodes() { return inner.liveNodes(); }
            @Override public io.vertx.core.Future<List<NodeKeys>> sharedNodes(io.vertx.sqlclient.SqlConnection tx) { return inner.sharedNodes(tx); }
            @Override public <T> io.vertx.core.Future<T> read(java.util.function.Function<io.vertx.sqlclient.SqlConnection, io.vertx.core.Future<T>> work) { return inner.read(work); }
            @Override public io.vertx.core.Future<Listing> listing() { return inner.listing(); }
        };
        Node b = start("b", K1);
        dev.rail8.testkit.FakeClock clock = dev.rail8.testkit.FakeClock.at(java.time.Instant.parse("2026-11-25T10:00:00Z"));
        SecretStore a = new SecretStore(slow, Secrets.fromEnv(Map.of(StoreKey.VARIABLE, b64(K1))).key().orElseThrow(), "a", clock,
                new dev.rail8.testkit.FakeTimer(clock), captured::add, captured::add);
        await(a.start(join("a"), SecretStore.Import.none()));
        db.listen(a::notice);
        armed[0] = true;
        create(b, value("db", "first-value"));
        overwrite(b, "db", value("db", "second-value"));
        gate.complete();
        assertEquals("second-value", ((String) a.held("db").orElseThrow().value()), "the look that read the first value ran before the next");
        assertNoValueCaptured();
    }

    /** A tick whose look fails: the clock moved, and the failure of its work seen. */
    static void failingTick(Node n) {
        n.clock.advance(SecretStore.TICK);
        assertTrue(n.store.ticked().failed(), "the look failed");
    }

    @Test
    void aStoreHoldsAtMostAThousandSecrets() {
        Node a = start("a", K1);
        for (int i = 0; i < SecretStore.MAX_SECRETS; i++) create(a, value("s" + i, "value-" + i));
        SecretRefused full = refused(a.store.create(ALICE, value("one-more", "value-more")));
        assertEquals("store-full", full.code());
        assertEquals(409, full.status());
    }

    @Test
    void theSealedValuesTakeAtMostSixteenMebibytes() {
        Node a = start("a", K1);
        String big = "v".repeat(SecretStore.MAX_VALUE_BYTES - 64);
        int i = 0;
        while (true) {
            try {
                await(a.store.create(ALICE, new JsonObject().put("name", "s" + i).put("kind", "value").put("value", big)));
            } catch (AssertionError refused) {
                break;
            }
            i++;
        }
        SecretRefused full = refused(a.store.create(ALICE, new JsonObject().put("name", "s" + i).put("kind", "value").put("value", big)));
        assertEquals("store-full", full.code());
        long total = db.rows().values().stream().mapToLong(r -> r.sealed().length).sum();
        assertEquals(true, total <= SecretStore.MAX_SEALED_BYTES && total + big.length() > SecretStore.MAX_SEALED_BYTES, "refused at the limit: " + total);
    }

    // ------------------------------------------------------------------------------------------------- the end of a certificate

    /** When the placeholder's certificate ends. */
    static final java.time.Instant END = SecretStore.placeholderKeyPair().certificates().getFirst().getNotAfter().toInstant();

    /** {@code n} creates the key pair {@code name}: the placeholder's private key and certificate. */
    void createPair(Node n, String name) throws Exception {
        Secret.KeyPair placeholder = SecretStore.placeholderKeyPair();
        java.util.Base64.Encoder mime = java.util.Base64.getMimeEncoder();
        written.add(java.util.Base64.getEncoder().encodeToString(placeholder.privateKey().getEncoded()));
        create(n, new JsonObject().put("name", name).put("kind", "key-pair")
                .put("privateKey", "-----BEGIN PRIVATE KEY-----\n" + mime.encodeToString(placeholder.privateKey().getEncoded()) + "\n-----END PRIVATE KEY-----\n")
                .put("certificates", new io.vertx.core.json.JsonArray().add("-----BEGIN CERTIFICATE-----\n"
                        + mime.encodeToString(placeholder.certificates().getFirst().getEncoded()) + "\n-----END CERTIFICATE-----\n")));
    }

    /** {@code n}'s clock set to {@code at}, and the tick that fires there done. */
    static void at(Node n, java.time.Instant at) {
        n.clock.set(at);
        await(n.store.ticked());
    }

    /** The warnings of {@code n} about the end of a certificate. */
    static List<String> certificateWarnings(Node n) {
        return n.warnings.stream().filter(w -> w.contains("certificate")).toList();
    }

    /** What the list marks of the key pair {@code name}'s certificate: {@code ending}, {@code ended}, or null. */
    String mark(Node n, String name) {
        for (Object o : list(n).getJsonArray("secrets")) {
            JsonObject e = (JsonObject) o;
            if (name.equals(e.getString("name"))) return e.getJsonObject("keyPair").getString("certificate");
        }
        throw new AssertionError("no secret " + name);
    }

    @Test
    void aCertificateThatEndsInThirtyOneDaysIsNoWarning() throws Exception {
        Node a = start("a", K1);
        createPair(a, "tls");
        at(a, END.minus(java.time.Duration.ofDays(31)));
        a.tick();
        assertEquals(List.of(), certificateWarnings(a));
        assertEquals(null, mark(a, "tls"));
        assertNoValueCaptured();
    }

    @Test
    void aCertificateThatEndsInThirtyDaysIsOneWarningADayNamingTheSecretAndTheDate() throws Exception {
        Node a = start("a", K1);
        createPair(a, "tls");
        at(a, END.minus(java.time.Duration.ofDays(30)));
        assertEquals(List.of("the certificate of the key pair 'tls' ends at " + END + ", in 30 days: enter a new certificate before then"),
                certificateWarnings(a));
        a.tick();
        a.tick();
        assertEquals(1, certificateWarnings(a).size(), "one warning a day, not one a tick");
        assertEquals("ending", mark(a, "tls"));
        at(a, END.minus(java.time.Duration.ofDays(29)));
        assertEquals(2, certificateWarnings(a).size(), "the next day warns again");
        assertTrue(certificateWarnings(a).getLast().contains("in 29 days"), certificateWarnings(a).getLast());
        assertNoValueCaptured();
    }

    @Test
    void aCertificateThatEndsTodayIsAWarning() throws Exception {
        Node a = start("a", K1);
        createPair(a, "tls");
        at(a, END.minus(java.time.Duration.ofDays(1)));
        assertEquals("the certificate of the key pair 'tls' ends at " + END + ", in 1 day: enter a new certificate before then", certificateWarnings(a).getLast());
        at(a, END.minus(java.time.Duration.ofHours(1)));
        assertEquals("the certificate of the key pair 'tls' ends at " + END + ", today: enter a new certificate before then", certificateWarnings(a).getLast());
        assertEquals(2, certificateWarnings(a).size());
        assertEquals("ending", mark(a, "tls"));
    }

    @Test
    void anEndedCertificateStaysStoredAndItsWarningSaysItHasEnded() throws Exception {
        Node a = start("a", K1);
        createPair(a, "tls");
        at(a, END.plus(java.time.Duration.ofDays(3)));
        assertEquals(List.of("the certificate of the key pair 'tls' ended at " + END + ": a connection that presents it fails; enter a new certificate"),
                certificateWarnings(a));
        assertEquals("ended", mark(a, "tls"));
        assertTrue(a.store.held("tls").orElseThrow().readable(), "it stays stored");
        a.tick();
        assertEquals(1, certificateWarnings(a).size(), "one warning a day");
        assertNoValueCaptured();
    }

    @Test
    void aRestartWarnsAgainAndADeletedKeyPairNoMore() throws Exception {
        Node a = start("a", K1);
        createPair(a, "tls");
        createPair(a, "gone");
        at(a, END.minus(java.time.Duration.ofDays(10)));
        assertEquals(2, certificateWarnings(a).size(), "one for each key pair");
        await(a.store.delete(ALICE, "gone", java.util.Optional.of("gone")));
        a.tick();
        assertEquals(2, certificateWarnings(a).size());
        a.store.close();
        Node again = start("a", K1);
        at(again, END.minus(java.time.Duration.ofDays(10)).plusSeconds(1));
        assertEquals(List.of("the certificate of the key pair 'tls' ends at " + END + ", in 10 days: enter a new certificate before then"),
                certificateWarnings(again), "a restart may log it again; the deleted pair is no warning");
    }
}
