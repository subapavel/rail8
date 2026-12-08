package dev.rail8.runtime.admin;

import dev.rail8.api.BlobKey;
import dev.rail8.api.BlobNotFoundException;
import dev.rail8.api.BlobStore;
import dev.rail8.api.Body;
import dev.rail8.api.Envelope;
import dev.rail8.api.Hash;
import dev.rail8.api.Hasher;
import dev.rail8.api.Headers;
import dev.rail8.api.Health;
import dev.rail8.api.Key;
import dev.rail8.api.Keys;
import dev.rail8.api.NackException;
import dev.rail8.api.Props;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Ref;
import dev.rail8.core.dlq.Dlq;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.dlq.Parked;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.core.record.MessageStore;
import dev.rail8.core.record.Meter;
import dev.rail8.core.record.Page;
import dev.rail8.core.record.Phrases;
import dev.rail8.core.record.Recorder;
import dev.rail8.core.record.RecordingPolicy;
import dev.rail8.core.record.Snapshot;
import dev.rail8.core.record.Stamps;
import dev.rail8.core.record.StepLog;
import dev.rail8.runtime.git.CredentialsCheck;
import dev.rail8.runtime.refusal.RefusalCode;
import dev.rail8.testkit.InMemoryBlobStore;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.VertxException;
import io.vertx.core.http.ConnectionPoolTooBusyException;
import io.vertx.sqlclient.ClosedConnectionException;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.streams.ReadStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * D-057 (a), GATE check 6: the admin read API over the stores — the timeline with wall and CPU nanos per step, the payload
 * after step n, key search and the DLQ paged as {@code {items, next|null}}, {@code /health}, the bearer token on
 * {@code /admin/**}, every route body on a virtual thread, every error body {@code {error}}.
 *
 * <p>The shape these tests assume (P1-09a test-author): {@code AdminServer(Config, MessageStore, Dlq, BlobStore, HealthProbe)},
 * {@code Config(String host, int port, Optional<String> token)}, {@code HealthProbe(Map<String, Supplier<Future<Health>>> checks,
 * LongSupplier snapshotWriteFailures)}, {@code Future<Integer> start(Vertx)} answering the bound port (port 0 = any),
 * {@code Future<Void> stop()}.
 */
class AdminServerTest {

    static final String TOKEN = "s3cret-token";
    static final Instant T0 = Instant.parse("2026-01-01T00:00:00.123456Z");
    static final long MAX = 1 << 20;

    static Vertx vertx;
    static HttpClientAgent client;

    final RecordingStore messages = new RecordingStore();
    final RecordingDlq dlq = new RecordingDlq();
    final RecordingBlobs blobs = new RecordingBlobs();
    final List<Call> calls = new CopyOnWriteArrayList<>();
    final AtomicReference<Future<Health>> postgres = new AtomicReference<>(Future.succeededFuture(Health.up()));
    final AtomicLong writeFailures = new AtomicLong();
    final List<AdminServer> started = new ArrayList<>();
    int port;

    final Buffer xml = Buffer.buffer("<Invoice><Id>4711</Id></Invoice>");
    final Buffer big = bigBody();
    Body in;
    Body out;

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

    @AfterEach
    void stop() throws Exception {
        messages.release.countDown();
        for (AdminServer s : started) s.stop().await(10, TimeUnit.SECONDS);
    }

    // --- fixture

    static Buffer bigBody() {
        byte[] b = new byte[300_000];
        for (int i = 0; i < b.length; i++) b[i] = (byte) ('a' + i % 26);
        return Buffer.buffer(b);
    }

    AdminServer.HealthProbe probe() {
        Map<String, Supplier<Future<Health>>> checks = Map.of("postgres", () -> {
            saw("health");
            return postgres.get();
        });
        return new AdminServer.HealthProbe(checks, writeFailures::get);
    }

    int start(String host, Optional<String> token) throws Exception {
        AdminServer server = new AdminServer(new AdminServer.Config(host, 0, token, new AdminServer.Identity("test", "node-1")), messages, dlq, blobs, probe());
        int bound = server.start(vertx).await(10, TimeUnit.SECONDS);
        started.add(server);
        assertTrue(bound > 0, "port 0 asks for any free port; start answers the one bound: " + bound);
        port = bound;
        return bound;
    }

    int start() throws Exception {
        return start("127.0.0.1", Optional.of(TOKEN));
    }

    static Snapshot snapshot(String id, int step, String name, Snapshot.Outcome outcome, Optional<String> error, long wall, long cpu, Headers headers,
                             Keys keys, Body body, boolean kept) {
        return new Snapshot(id, "invoice-sync", step, name, outcome, error, T0.plusSeconds(step), wall, cpu, headers,
                Props.empty().with(new Key<String>("PARTNER"), "domestic"), keys, body.hash(), body.size(), kept ? Optional.of(body.key()) : Optional.empty(),
                Map.of("flow", "invoice-sync@0.1.0"));
    }

    /** m-1: ingress (xml kept), validate (metadata only, CPU unknown), map (300 kB JSON kept, nanos above int range), partner FAILED (map's body shared). */
    void recordInvoice() {
        in = blobs.write(BlobKey.body("m-1", 0), xml, MAX).await();
        out = blobs.write(BlobKey.body("m-1", 2), big, MAX).await();
        Headers xmlType = Headers.empty().with("content-type", "application/xml");
        Keys invoice = Keys.empty().with("invoiceId", "4711");
        messages.record(snapshot("m-1", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), 1_500_000L, 20_000L, xmlType, Keys.empty(), in, true)).await();
        messages.record(snapshot("m-1", 1, "validate", Snapshot.Outcome.OK, Optional.empty(), 2_000_000L, Snapshot.CPU_UNKNOWN, xmlType, invoice, in, false)).await();
        messages.record(snapshot("m-1", 2, "map", Snapshot.Outcome.OK, Optional.empty(), 5_000_000_123L, 4_000_000_007L,
                Headers.empty().with("content-type", "application/json"), invoice, out, true)).await();
        messages.record(snapshot("m-1", 3, "partner", Snapshot.Outcome.FAILED, Optional.of("java.lang.IllegalStateException: 503 from partner"), 7L, 3L,
                Headers.empty().with("x-partner", "acme"), invoice, out, true)).await();
    }

    void recordKeyed(String id, Keys keys) {
        Body b = blobs.write(BlobKey.body(id, 0), xml, MAX).await();
        messages.record(snapshot(id, 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), 1L, 1L, Headers.empty(), keys, b, true)).await();
    }

    static Parked parked(String id, Instant at) {
        return new Parked(id, "invoice-sync", 3, "partner", "java.lang.IllegalStateException: 503", at, Headers.empty(), Props.empty(),
                Keys.empty().with("invoiceId", "4711"), new Hash("sha256-64", 9), 187, BlobKey.body(id, 2), Map.of("flow", "invoice-sync@0.1.0"));
    }

    // --- HTTP (vertx-core client)

    record Answer(int status, String contentType, Buffer body, String contentLength) {
        JsonObject json() { return new JsonObject(body); }
        String error() { return json().getString("error"); }
    }

    Future<Answer> send(String path, String authorization) {
        return send(HttpMethod.GET, path, authorization);
    }

    Future<Answer> send(HttpMethod method, String path, String authorization) {
        return client.request(new RequestOptions().setMethod(method).setAbsoluteURI("http://127.0.0.1:" + port + path))
                .compose(req -> {
                    if (authorization != null) req.putHeader("Authorization", authorization);
                    req.response().onSuccess(HttpClientResponse::pause);   // FIX-21: the body may arrive before the compose below attaches to it
                    return req.send();
                })
                .compose(res -> {
                    Future<Buffer> all = res.body();
                    res.resume();
                    return all.map(b -> new Answer(res.statusCode(), res.getHeader("content-type"), b, res.getHeader("content-length")));
                });
    }

    Answer get(String path, String authorization) throws Exception {
        return send(path, authorization).await(10, TimeUnit.SECONDS);
    }

    Answer admin(String path) throws Exception {
        return get(path, "Bearer " + TOKEN);
    }

    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    static void assertJsonError(int status, Answer a, String what) {
        assertEquals(status, a.status(), what + ": " + a.body());
        assertNotNull(a.contentType(), what + ": a content-type");
        assertTrue(a.contentType().startsWith("application/json"), what + ": " + a.contentType());
        String error = a.error();
        assertTrue(error != null && !error.isBlank(), what + ": {error} names the failure: " + a.body());
        assertCoded(a.json(), what);
    }

    /** A refusal's body carries one of the node's codes and its {@code values}, an object of strings and numbers. */
    static void assertCoded(JsonObject body, String what) {
        String code = body.getString("code");
        assertTrue(Arrays.stream(RefusalCode.values()).anyMatch(known -> known.code().equals(code)), what + ": a code of the node: " + body);
        assertTrue(body.getValue("values") instanceof JsonObject, what + ": the values are an object: " + body);
        for (Object value : body.getJsonObject("values").getMap().values()) {
            assertTrue(value instanceof String || value instanceof Number, what + ": a value is a string or a number: " + body);
        }
    }

    // --- GET /admin/messages/{id}

    @Test
    void timelineHasWallAndCpuNanosPerStep() throws Exception {
        start();
        recordInvoice();
        Answer a = admin("/admin/messages/m-1");
        assertEquals(200, a.status(), a.body().toString());
        assertTrue(a.contentType().startsWith("application/json"), a.contentType());
        JsonObject t = a.json();
        assertEquals("m-1", t.getString("id"));
        assertEquals("invoice-sync", t.getString("flow"));
        JsonArray steps = t.getJsonArray("steps");
        assertEquals(4, steps.size(), "one entry per step, in step order");
        // FIX-175 (P3) changed this expectation: each step object gains its attempt (additive), 1 for a first run's rows
        Set<String> fields = Set.of("step", "attempt", "path", "labels", "outcome", "error", "phrase", "startedAt", "wallNanos", "cpuNanos", "headers", "props", "keys", "body", "versions",
                "log");
        for (int i = 0; i < 4; i++) {
            JsonObject s = steps.getJsonObject(i);
            assertEquals(fields, s.fieldNames(), "step " + i + ": the D-057 fields and the attempt, cpuNanos, error and phrase present even when null");
            assertEquals(i, s.getInteger("step"));
            assertEquals(1, s.getValue("attempt"), "step " + i + ": a first run's props carry no attempt: attempt 1");
            assertEquals(T0.plusSeconds(i), Instant.parse(s.getString("startedAt")), "startedAt as ISO-8601, microseconds kept");
            assertEquals(Set.of("hash", "size", "kept"), s.getJsonObject("body").fieldNames());
            assertEquals(new JsonObject().put("flow", "invoice-sync@0.1.0"), s.getJsonObject("versions"));
            assertEquals(new JsonObject().put("PARTNER", "domestic"), s.getJsonObject("props"));
            assertEquals(new JsonObject().put("lines", new JsonArray()).put("dropped", 0), s.getJsonObject("log"), "step " + i + ": no line logged");
        }
        JsonObject ingress = steps.getJsonObject(0);
        assertEquals("ingress", ingress.getString("path"));
        assertEquals("OK", ingress.getString("outcome"));
        assertNull(ingress.getValue("error"));
        assertEquals(1_500_000L, ingress.getLong("wallNanos"), "GATE check 6: wall time per step, in nanos");
        assertEquals(20_000L, ingress.getLong("cpuNanos"), "GATE check 6: CPU time per step, in nanos");
        assertEquals(new JsonObject().put("content-type", "application/xml"), ingress.getJsonObject("headers"));
        assertEquals(new JsonObject(), ingress.getJsonObject("keys"));
        JsonObject inBody = ingress.getJsonObject("body");
        assertEquals(in.hash().algorithm() + ":" + in.hash().hex(), inBody.getString("hash"), "algorithm:hex");
        assertEquals(xml.length(), inBody.getLong("size"));
        assertEquals(true, inBody.getBoolean("kept"));
        JsonObject map = steps.getJsonObject(2);
        assertEquals("map", map.getString("path"));
        assertEquals(5_000_000_123L, map.getLong("wallNanos"), "nanos beyond the int range are not truncated");
        assertEquals(4_000_000_007L, map.getLong("cpuNanos"));
        assertEquals(new JsonObject().put("invoiceId", "4711"), map.getJsonObject("keys"));
        assertEquals(big.length(), map.getJsonObject("body").getLong("size"));
        assertEquals(out.hash().algorithm() + ":" + out.hash().hex(), map.getJsonObject("body").getString("hash"));
        JsonObject failed = steps.getJsonObject(3);
        assertEquals("FAILED", failed.getString("outcome"));
        assertEquals("java.lang.IllegalStateException: 503 from partner", failed.getString("error"));
        assertEquals(7L, failed.getLong("wallNanos"));
        assertEquals(3L, failed.getLong("cpuNanos"));
    }

    @Test
    void theTimelineShowsTheLinesAStepLoggedAndHowManyItDropped() throws Exception {
        start();
        Body body = blobs.write(BlobKey.body("m-log", 0), xml, MAX).await();
        Snapshot s = snapshot("m-log", 1, "sign", Snapshot.Outcome.OK, Optional.empty(), 1L, 1L, Headers.empty(), Keys.empty(), body, false);
        StepLog log = new StepLog(List.of(
                new StepLog.Line(T0.plusMillis(5), System.Logger.Level.INFO, "partner.client", "signed 18 bytes", Optional.empty()),
                new StepLog.Line(T0.plusMillis(7), System.Logger.Level.WARNING, "partner.client", "the partner said no",
                        Optional.of("java.lang.IllegalStateException: 503 from partner"))), 3);
        messages.record(new Snapshot(s.messageId(), s.flow(), s.step(), s.attempt(), s.stepPath(), s.outcome(), s.error(), s.startedAt(), s.wallNanos(),
                s.cpuNanos(), s.headers(), s.props(), s.keys(), s.bodyHash(), s.bodySize(), s.bodyKey(), s.versions(), log)).await();

        JsonObject shown = admin("/admin/messages/m-log").json().getJsonArray("steps").getJsonObject(0).getJsonObject("log");
        assertEquals(new JsonObject()
                .put("lines", new JsonArray()
                        .add(new JsonObject().put("at", T0.plusMillis(5).toString()).put("level", "INFO").put("logger", "partner.client").put("text", "signed 18 bytes"))
                        .add(new JsonObject().put("at", T0.plusMillis(7).toString()).put("level", "WARNING").put("logger", "partner.client")
                                .put("text", "the partner said no").put("thrown", "java.lang.IllegalStateException: 503 from partner")))
                .put("dropped", 3), shown, "a line logged without a failure has no thrown");
    }

    @Test
    void unknownCpuIsNull() throws Exception {
        start();
        recordInvoice();
        JsonArray steps = admin("/admin/messages/m-1").json().getJsonArray("steps");
        JsonObject validate = steps.getJsonObject(1);
        assertTrue(validate.containsKey("cpuNanos"), "present, null: " + validate);
        assertNull(validate.getValue("cpuNanos"), "CPU_UNKNOWN (-1) is null, never -1: " + validate);
        assertEquals(2_000_000L, validate.getLong("wallNanos"), "the wall time is still there");
        assertEquals(20_000L, steps.getJsonObject(0).getLong("cpuNanos"), "a measured CPU time stays a number");
        JsonObject body = validate.getJsonObject("body");
        assertEquals(false, body.getBoolean("kept"), "metadata only: hash and size, no bytes kept");
        assertEquals(xml.length(), body.getLong("size"));
    }

    @Test
    void timelineStepZeroCpuIsNull() throws Exception {
        start();
        Body arrived = blobs.write(BlobKey.body("m-0", 0), xml, MAX).await();
        Envelope e = Envelope.ingress("m-0", "invoice-sync", Headers.empty().with("content-type", "application/xml"), arrived);
        Meter reading = () -> 5_000L;   // a meter with a reading: step 0 still measured nothing (F-21)
        Recorder recorder = new Recorder(messages, Clock.fixed(T0, ZoneOffset.UTC), reading, Map.of("flow", "invoice-sync@0.1.0"));
        messages.record(recorder.startSnapshot(e, Recorder.INGRESS, RecordingPolicy.DEFAULT)).await();
        JsonArray steps = admin("/admin/messages/m-0").json().getJsonArray("steps");
        assertEquals(1, steps.size(), steps.encode());
        JsonObject ingress = steps.getJsonObject(0);
        assertEquals(0, ingress.getInteger("step"));
        assertEquals("", ingress.getString("path"), "the arrival's path is empty");
        assertTrue(ingress.containsKey("cpuNanos"), "present: " + ingress);
        assertNull(ingress.getValue("cpuNanos"), "step 0 measured nothing: null, never 0 (F-21): " + ingress);
        assertEquals(0L, ingress.getLong("wallNanos"), "its wall time stays 0");
    }

    // --- FIX-175 (P3, P4): each attempt of a same-id rerun keeps its own rows

    /** A row of {@code id} at {@code step} of {@code attempt} (its props carry {@link Envelope#ATTEMPT} from 2 on, as a rerun's do), over {@code body}. */
    static Snapshot rerunRow(String id, int step, String name, int attempt, Snapshot.Outcome outcome, Body body, String contentType) {
        Props props = Props.empty().with(new Key<String>("PARTNER"), "domestic");
        if (attempt >= 2) props = props.with(Envelope.ATTEMPT, attempt);
        return new Snapshot(id, "invoice-sync", step, name, outcome, outcome == Snapshot.Outcome.FAILED ? Optional.of("503 from partner (attempt " + attempt + ")") : Optional.empty(),
                T0.plusSeconds(10L * attempt + step), 1_000L, 10L, Headers.empty().with("content-type", contentType), props, Keys.empty(), body.hash(), body.size(),
                Optional.of(body.key()), Map.of("flow", "invoice-sync@0.1.0"));
    }

    /** Step 1's body of each attempt of m-r, by attempt. */
    final Map<Integer, Body> runs = new java.util.HashMap<>();

    /** The bytes attempt {@code k} of m-r handed on at step 1. */
    static Buffer runBody(int k) {
        return Buffer.buffer("<run attempt=\"" + k + "\"/>");
    }

    /**
     * m-r, run three times under its id: its ingress (step 0, attempt 1 only, the xml), then step 1 {@code partner} of attempts 1, 3
     * and 2, recorded in that order — attempts 1 and 2 FAILED, 3 OK — each over bytes of its own ({@link #runBody}) under its
     * attempt's key, with a content-type of its own.
     */
    void recordRerun() {
        runs.clear();
        Body arrived = blobs.write(BlobKey.body("m-r", 0), xml, MAX).await();
        messages.record(rerunRow("m-r", 0, "ingress", 1, Snapshot.Outcome.OK, arrived, "application/xml")).await();
        for (int k : new int[] {1, 3, 2}) {
            Body out = blobs.write(new BlobKey("m-r", 1, k >= 2 ? "body~" + k : "body"), runBody(k), MAX).await();
            runs.put(k, out);
            messages.record(rerunRow("m-r", 1, "partner", k, k == 3 ? Snapshot.Outcome.OK : Snapshot.Outcome.FAILED, out, k == 1 ? "application/xml" : "text/plain; run=" + k)).await();
        }
    }

    /** P3: the timeline stays one flat {@code steps} list, ordered by attempt then step, each step object naming its attempt and its own outcome. */
    @Test
    void aRerunsTimelineListsEveryAttemptsRowsByAttemptThenStep() throws Exception {
        start();
        recordRerun();
        Answer a = admin("/admin/messages/m-r");
        assertEquals(200, a.status(), a.body().toString());
        JsonObject t = a.json();
        assertEquals(Set.of("id", "flow", "flowTitle", "packageTitle", "steps", "runs", "attemptsStartAt", "names", "connections"), t.fieldNames(), "the shape stays a flat steps list: " + t.encode());
        List<String> rows = t.getJsonArray("steps").stream().map(JsonObject.class::cast)
                .map(s -> s.getValue("attempt") + " " + s.getInteger("step") + " " + s.getString("path") + " " + s.getString("outcome")).toList();
        assertEquals(List.of("1 0 ingress OK", "1 1 partner FAILED", "2 1 partner FAILED", "3 1 partner OK"), rows, t.encode());
        JsonObject second = t.getJsonArray("steps").getJsonObject(2);
        assertEquals("503 from partner (attempt 2)", second.getString("error"), "attempt 2's own failure");
        Hash h = runs.get(2).hash();
        assertEquals(h.algorithm() + ":" + h.hex(), second.getJsonObject("body").getString("hash"), "attempt 2's own body");
        assertNotEquals(runs.get(3).hash(), h, "fixture: each attempt's bytes are its own");
    }

    /**
     * P4: {@code /steps/{n}/body} is the latest attempt's row of step n by default — of step n, not of the message: step 0 has
     * attempt 1 only — and {@code ?attempt=k} selects attempt k's row: its bytes, its content-type and length.
     */
    @Test
    void aStepsBodyIsTheLatestAttemptsByDefaultAndAttemptKSelectsAttemptK() throws Exception {
        start();
        recordRerun();
        Answer latest = admin("/admin/messages/m-r/steps/1/body");
        assertEquals(200, latest.status(), latest.body().toString());
        assertEquals(runBody(3), latest.body(), "the latest attempt's (3) body, though attempt 2's row was recorded last");
        assertEquals("text/plain; run=3", latest.contentType());
        assertEquals(String.valueOf(runBody(3).length()), latest.contentLength());
        for (int k = 1; k <= 3; k++) {
            Answer at = admin("/admin/messages/m-r/steps/1/body?attempt=" + k);
            assertEquals(200, at.status(), "attempt " + k + ": " + at.body());
            assertEquals(runBody(k), at.body(), "attempt " + k + "'s own body");
            assertEquals(k == 1 ? "application/xml" : "text/plain; run=" + k, at.contentType(), "attempt " + k + "'s own content-type");
        }
        Answer ingress = admin("/admin/messages/m-r/steps/0/body");
        assertEquals(200, ingress.status(), "step 0's latest attempt is its only one, 1: " + ingress.body());
        assertEquals(xml, ingress.body());
        assertEquals(xml, admin("/admin/messages/m-r/steps/0/body?attempt=1").body());
    }

    /** P4: an attempt with no row of step n is 404 with the usual {error} body — not the router's — while a recorded one streams. */
    @Test
    void anAttemptWithNoRowOfTheStepIs404() throws Exception {
        start();
        recordRerun();
        Answer nine = admin("/admin/messages/m-r/steps/1/body?attempt=9");
        assertJsonError(404, nine, "attempt 9 of step 1 was never recorded");
        assertNotEquals("no such route", nine.error(), "the route's own 404, not the router's");
        Answer stepZero = admin("/admin/messages/m-r/steps/0/body?attempt=2");
        assertJsonError(404, stepZero, "the message has an attempt 2, step 0 has none");
        assertNotEquals("no such route", stepZero.error());
        assertEquals(200, admin("/admin/messages/m-r/steps/1/body?attempt=2").status(), "witness: attempt 2 of step 1 is recorded");
    }

    /** P4: an attempt that is not a positive int is 400 {error}; witness: attempt 1 streams. */
    @Test
    void anAttemptThatIsNotAPositiveIntIs400() throws Exception {
        start();
        recordRerun();
        for (String bad : List.of("0", "-1", "x", "1.5", "99999999999")) {
            assertJsonError(400, admin("/admin/messages/m-r/steps/1/body?attempt=" + bad), "attempt " + bad);
        }
        assertEquals(runBody(1), admin("/admin/messages/m-r/steps/1/body?attempt=1").body(), "witness: a positive int selects");
    }

    @Test
    void unknownMessageIs404() throws Exception {
        start();
        recordInvoice();
        assertJsonError(404, admin("/admin/messages/nobody"), "unknown message");
        assertEquals(200, admin("/admin/messages/m-1").status(), "a known one is there");
    }

    // --- GET /admin/messages/{id}/steps/{n}/body

    @Test
    void stepBodyStreamsThePayloadAfterThatStep() throws Exception {
        start();
        recordInvoice();
        Answer ingress = admin("/admin/messages/m-1/steps/0/body");
        assertEquals(200, ingress.status());
        assertEquals(xml, ingress.body());
        assertEquals("application/xml", ingress.contentType(), "the content-type the snapshot recorded");
        Answer map = admin("/admin/messages/m-1/steps/2/body");
        assertEquals(200, map.status());
        assertEquals(big.length(), map.body().length(), "every byte of a 300 kB body");
        assertEquals(big, map.body(), "the payload as it was after step 2, not the ingress one");
        assertEquals("application/json", map.contentType());
        assertEquals(String.valueOf(big.length()), map.contentLength(), "content-length is the recorded size");
        assertEquals(String.valueOf(xml.length()), ingress.contentLength());
        Answer partner = admin("/admin/messages/m-1/steps/3/body");
        assertEquals(200, partner.status());
        assertEquals(big, partner.body(), "step 3 shares step 2's body by reference");
        assertEquals("application/octet-stream", partner.contentType(), "no content-type in the snapshot: octet-stream");
    }

    @Test
    void theAuditOfAMessageListsTheViewsOfItsBodyNewestFirst() throws Exception {
        start();
        recordInvoice();
        assertEquals(200, admin("/admin/messages/m-1/steps/0/body").status());
        assertEquals(200, admin("/admin/messages/m-1/steps/2/body").status());

        Answer a = admin("/admin/messages/m-1/audit");
        assertEquals(200, a.status(), a.body().toString());
        assertTrue(a.contentType().startsWith("application/json"), a.contentType());
        JsonObject page = a.json();
        assertEquals(Set.of("items", "next"), page.fieldNames(), "{items, next|null}");
        JsonArray items = page.getJsonArray("items");
        assertEquals(List.of(2, 0), items.stream().map(i -> ((JsonObject) i).getJsonObject("detail").getInteger("step")).toList(), "newest first");
        JsonObject newest = items.getJsonObject(0);
        assertEquals(Set.of("id", "at", "action", "actor", "via", "credential", "detail"), newest.fieldNames());
        assertEquals(List.of("message.body.view", "unknown", "shared-token"), List.of(newest.getString("action"), newest.getString("actor"),
                newest.getString("via")), "the shared token of the bridge, no name declared");
        assertNull(newest.getValue("credential"));

        JsonObject first = admin("/admin/messages/m-1/audit?limit=1").json();
        assertEquals(List.of(newest.getLong("id")), first.getJsonArray("items").stream().map(i -> ((JsonObject) i).getLong("id")).toList());
        JsonObject second = admin("/admin/messages/m-1/audit?limit=1&after=" + enc(first.getString("next"))).json();
        assertEquals(List.of(items.getJsonObject(1).getLong("id")), second.getJsonArray("items").stream().map(i -> ((JsonObject) i).getLong("id")).toList());
        assertNull(second.getValue("next"));

        assertEquals(new JsonArray(), admin("/admin/messages/m-2/audit").json().getJsonArray("items"), "another message: no rows");
        for (String limit : List.of("0", "501", "abc")) assertJsonError(400, admin("/admin/messages/m-1/audit?limit=" + limit), "limit " + limit);
        assertJsonError(400, admin("/admin/messages/m-1/audit?after=" + enc("!!!")), "a garbled cursor");
    }

    @Test
    void aBlobStreamFailingAtTheFirstReadIs500() throws Exception {
        start();
        recordInvoice();
        blobs.failAfter.put(BlobKey.body("m-1", 2), Buffer.buffer());
        assertJsonError(500, admin("/admin/messages/m-1/steps/2/body"), "nothing was read: the head is not out yet, so a 500 {error}");
        assertEquals(200, admin("/admin/messages/m-1/steps/0/body").status(), "another body still streams");
    }

    @Test
    void aBlobStreamFailingMidBodyCutsTheResponse() throws Exception {
        start();
        recordInvoice();
        blobs.failAfter.put(BlobKey.body("m-1", 2), big.slice(0, 65_536));
        AtomicInteger head = new AtomicInteger();
        Future<Buffer> body = client.request(new RequestOptions().setMethod(HttpMethod.GET).setAbsoluteURI("http://127.0.0.1:" + port + "/admin/messages/m-1/steps/2/body"))
                .compose(req -> {
                    req.response().onSuccess(HttpClientResponse::pause);   // FIX-21: the body may arrive before the compose below attaches to it
                    return req.putHeader("Authorization", "Bearer " + TOKEN).send();
                })
                .compose(res -> {
                    head.set(res.statusCode());
                    Future<Buffer> all = res.body();
                    res.resume();
                    return all;
                });
        Throwable cut = assertThrows(Throwable.class, () -> body.await(10, TimeUnit.SECONDS), "a body that broke after the head is never a complete answer");
        assertFalse(cut instanceof TimeoutException, "the connection is reset or closed, the client does not hang: " + cut);
        assertTrue(head.get() == 0 || head.get() == 200, "if the head arrived, it was the 200 sent before the failure: " + head.get());
        assertEquals(200, get("/health", null).status(), "the server goes on");
    }

    @Test
    void aBodyWhoseBytesAreNoLongerStoredIs404() throws Exception {
        start();
        recordInvoice();
        Body gone = blobs.write(BlobKey.body("m-gone", 0), xml, MAX).await();
        messages.record(new Snapshot("m-gone", "invoice-sync", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), T0, 1L, 1L, Headers.empty(), Props.empty(), Keys.empty(),
                gone.hash(), gone.size(), Optional.of(BlobKey.body("m-gone", 1)), Map.of())).await();   // a key the blob store does not hold (retention took it)
        Answer missing = admin("/admin/messages/m-gone/steps/0/body");
        assertJsonError(404, missing, "the snapshot names a key whose bytes are gone");
        assertEquals("the bytes of step 0 of message m-gone are no longer stored (removed by retention)", missing.error(), "D-096: says why the bytes are gone");
        Answer metadataOnly = admin("/admin/messages/m-1/steps/1/body");
        assertFalse(metadataOnly.error().contains("no longer stored"), "metadata-only is another reason: " + metadataOnly.error());
        assertNotEquals(metadataOnly.error(), missing.error());
    }

    @Test
    void aBodyWhoseStreamFailsLazilyWithBlobNotFoundBeforeAnyDataIs404() throws Exception {
        start();
        recordInvoice();
        blobs.missingLazily.add(BlobKey.body("m-1", 2));   // a durable tier's lazy open: the row is gone, found only once read
        Answer missing = admin("/admin/messages/m-1/steps/2/body");
        assertJsonError(404, missing, "the miss signal from the stream before the head is the store holding nothing: a 404, not a 500");
        assertEquals("the bytes of step 2 of message m-1 are no longer stored (removed by retention)", missing.error(), "D-096: says why the bytes are gone");
        assertTrue(blobs.lazyFailures.get() > 0, "the stream was opened and read, and failed with the BlobNotFoundException");
        assertEquals(200, admin("/admin/messages/m-1/steps/0/body").status(), "another body still streams");
    }

    /**
     * D-096: only the miss signal is "no longer stored". An open that throws a plain IllegalArgumentException, and a stream that
     * fails with one before any data, are a store failure: 500 {error}, never the 404 of a removed body. Witness: the miss signal
     * on the same route is the 404.
     */
    @Test
    void aPlainIllegalArgumentFromTheStoreIs500NotRemoved() throws Exception {
        start();
        recordInvoice();
        blobs.plainOnOpen.add(BlobKey.body("m-1", 0));
        Answer thrown = admin("/admin/messages/m-1/steps/0/body");
        assertJsonError(500, thrown, "an open that throws a plain IllegalArgumentException is a store failure");
        assertFalse(thrown.error().contains("no longer stored"), thrown.error());
        blobs.plainLazily.add(BlobKey.body("m-1", 2));
        Answer lazily = admin("/admin/messages/m-1/steps/2/body");
        assertJsonError(500, lazily, "a stream failing with a plain IllegalArgumentException before any data is a store failure");
        assertFalse(lazily.error().contains("no longer stored"), lazily.error());
        blobs.plainLazily.clear();
        blobs.missingLazily.add(BlobKey.body("m-1", 2));
        assertJsonError(404, admin("/admin/messages/m-1/steps/2/body"), "witness: the miss signal on the same route");
    }

    /**
     * CORE-4c2 review r2: the existence check and the open are two calls, so the bytes may be removed between them, and
     * {@code BlobStore.open} may throw the miss signal at the call. An open that throws {@link BlobNotFoundException} after
     * {@code exists} answered true is the same 404 "removed by retention" (D-096), never a 500. Witness: a plain
     * IllegalArgumentException thrown by the same open stays a 500 (as in {@link #aPlainIllegalArgumentFromTheStoreIs500NotRemoved}).
     */
    @Test
    void aBodyRemovedBetweenItsExistenceCheckAndItsOpenIs404() throws Exception {
        start();
        recordInvoice();
        blobs.goneOnOpen.add(BlobKey.body("m-1", 0));
        Answer missing = admin("/admin/messages/m-1/steps/0/body");
        assertJsonError(404, missing, "the miss signal thrown by open after exists answered true is the store holding nothing: a 404, not a 500");
        assertEquals("the bytes of step 0 of message m-1 are no longer stored (removed by retention)", missing.error(), "D-096: says why the bytes are gone");
        assertTrue(blobs.goneOnOpenThrown.get() > 0, "witness: exists answered true and open threw the BlobNotFoundException");
        blobs.goneOnOpen.clear();
        blobs.plainOnOpen.add(BlobKey.body("m-1", 0));
        assertJsonError(500, admin("/admin/messages/m-1/steps/0/body"), "witness: a plain IllegalArgumentException from the same open is a store failure");
    }

    /** The 404 is only for a stream that fails before the head: the miss signal after bytes went out cuts the response like any failure. */
    @Test
    void aBlobStreamFailingWithIllegalArgumentMidBodyCutsTheResponse() throws Exception {
        start();
        recordInvoice();
        blobs.illegalAfter.put(BlobKey.body("m-1", 2), big.slice(0, 65_536));
        AtomicInteger head = new AtomicInteger();
        Future<Buffer> body = client.request(new RequestOptions().setMethod(HttpMethod.GET).setAbsoluteURI("http://127.0.0.1:" + port + "/admin/messages/m-1/steps/2/body"))
                .compose(req -> {
                    req.response().onSuccess(HttpClientResponse::pause);   // FIX-21: the body may arrive before the compose below attaches to it
                    return req.putHeader("Authorization", "Bearer " + TOKEN).send();
                })
                .compose(res -> {
                    head.set(res.statusCode());
                    Future<Buffer> all = res.body();
                    res.resume();
                    return all;
                });
        Throwable cut = assertThrows(Throwable.class, () -> body.await(10, TimeUnit.SECONDS), "a body that broke after the head is never a complete answer");
        assertFalse(cut instanceof TimeoutException, "the connection is reset or closed, the client does not hang: " + cut);
        assertTrue(head.get() == 0 || head.get() == 200, "if the head arrived, it was the 200 sent before the failure, never a 404: " + head.get());
        assertEquals(200, get("/health", null).status(), "the server goes on");
    }

    @Test
    void aContentTypeVertxRefusesIs500() throws Exception {
        start();
        Body b = blobs.write(BlobKey.body("m-crlf", 0), xml, MAX).await();
        messages.record(new Snapshot("m-crlf", "invoice-sync", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), T0, 1L, 1L,
                Headers.empty().with("content-type", "application/xml\r\nx-injected: yes"), Props.empty(), Keys.empty(), b.hash(), b.size(), Optional.of(b.key()), Map.of())).await();
        Answer a = admin("/admin/messages/m-crlf/steps/0/body");
        assertJsonError(500, a, "a recorded content-type no response may carry: a 500, not a hang");
        assertEquals(200, get("/health", null).status(), "the server goes on");
    }

    @Test
    void aNonNumericStepIs400() throws Exception {
        start();
        recordInvoice();
        for (String step : List.of("x", "1.5", "99999999999")) {
            assertJsonError(400, admin("/admin/messages/m-1/steps/" + step + "/body"), "step " + step + " is not a step number");
        }
        assertJsonError(404, admin("/admin/messages/m-1/steps/-1/body"), "-1 is a number: no step -1 recorded, the unknown-step rule");
        assertEquals(200, admin("/admin/messages/m-1/steps/0/body").status(), "a step number is a search");
    }

    @Test
    void metadataOnlyBodyIs404WithTheReason() throws Exception {
        start();
        recordInvoice();
        Answer metadataOnly = admin("/admin/messages/m-1/steps/1/body");
        assertJsonError(404, metadataOnly, "a metadata-only step");
        assertTrue(metadataOnly.error().contains("metadata"), "the reason names metadata-only: " + metadataOnly.error());
        Answer unknownStep = admin("/admin/messages/m-1/steps/9/body");
        assertJsonError(404, unknownStep, "a step the message never reached");
        assertFalse(unknownStep.error().contains("metadata"), "unknown is not metadata-only: " + unknownStep.error());
        Answer unknownMessage = admin("/admin/messages/nobody/steps/0/body");
        assertJsonError(404, unknownMessage, "an unknown message");
        assertFalse(unknownMessage.error().contains("metadata"), unknownMessage.error());
        assertNotEquals(metadataOnly.error(), unknownStep.error());
    }

    // --- GET /admin/messages?key=name:value

    @Test
    void searchByKeyFindsInvoice4711() throws Exception {
        start();
        recordInvoice();
        recordKeyed("m-2", Keys.empty().with("invoiceId", "4712"));
        recordKeyed("m-3", Keys.empty().with("invoiceId", "4711"));
        Answer a = admin("/admin/messages?key=invoiceId:4711");
        assertEquals(200, a.status(), a.body().toString());
        assertTrue(a.contentType().startsWith("application/json"), a.contentType());
        JsonObject page = a.json();
        assertEquals(Set.of("items", "next"), page.fieldNames(), "{items, next|null}");
        assertEquals(new JsonArray().add(found("m-1", "invoice-sync")).add(found("m-3", "invoice-sync")), page.getJsonArray("items"),
                "GATE check 6: found by business key, each once, with its flow");
        assertNull(page.getValue("next"), "everything fit: next is null");
    }

    @Test
    void searchByKeyPagesAtFiftyAndFollowsNext() throws Exception {
        start();
        List<String> all = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            String id = String.format("k-%03d", i);
            recordKeyed(id, Keys.empty().with("orderNo", "o-1"));
            all.add(id);
        }
        JsonObject first = admin("/admin/messages?key=orderNo:o-1").json();
        assertEquals(50, first.getJsonArray("items").size(), "no limit: 50");
        String next = first.getString("next");
        assertNotNull(next);
        JsonObject second = admin("/admin/messages?key=orderNo:o-1&after=" + enc(next)).json();
        List<String> walked = new ArrayList<>(ids(first));
        walked.addAll(ids(second));
        assertEquals(all, walked, "the second page continues where the first stopped");
        assertNull(second.getValue("next"));
        assertEquals(7, admin("/admin/messages?key=orderNo:o-1&limit=7").json().getJsonArray("items").size());
    }

    @Test
    void aKeyWithoutColonIs400() throws Exception {
        start();
        recordInvoice();
        assertJsonError(400, admin("/admin/messages?key=invoiceId"), "no colon");
        assertJsonError(400, admin("/admin/messages?key="), "empty key");
        assertEquals(200, admin("/admin/messages?key=invoiceId:4711").status(), "with the colon it is a search");
    }

    @Test
    void aKeyValueContainingAColonSplitsAtTheFirst() throws Exception {
        start();
        recordKeyed("m-a", Keys.empty().with("ref", "a:b:c"));
        recordKeyed("m-b", Keys.empty().with("ref:a:b", "c"));
        recordKeyed("m-c", Keys.empty().with("ref:a", "b:c"));
        JsonObject page = admin("/admin/messages?key=" + enc("ref:a:b:c")).json();
        assertEquals(List.of("m-a"), ids(page), "name ref, value a:b:c — not ref:a:b = c nor ref:a = b:c");
    }

    /** A message a search found, as the route answers it. */
    static JsonObject found(String id, String flow) {
        return new JsonObject().put("id", id).put("flow", flow);
    }

    /** The ids of the messages on a page of a search. */
    static List<String> ids(JsonObject page) {
        return page.getJsonArray("items").stream().map(item -> ((JsonObject) item).getString("id")).toList();
    }

    // --- GET /admin/messages?flow=<flow id>&step=<step name>

    @Test
    void searchByStepFindsTheFlowsMessagesThatPassedItNewestFirst() throws Exception {
        start();
        recordInvoice();
        recordKeyed("m-2", Keys.empty());
        Body b = blobs.write(BlobKey.body("m-2", 3), xml, MAX).await();
        messages.record(snapshot("m-2", 3, "partner", Snapshot.Outcome.OK, Optional.empty(), 1L, 1L, Headers.empty(), Keys.empty(), b, false)).await();
        messages.record(new Snapshot("m-9", "other-flow", 3, "partner", Snapshot.Outcome.OK, Optional.empty(), T0, 1L, 1L, Headers.empty(), Props.empty(),
                Keys.empty(), b.hash(), b.size(), Optional.empty(), Map.of())).await();

        Answer a = admin("/admin/messages?flow=invoice-sync&step=partner");

        assertEquals(200, a.status(), a.body().toString());
        assertTrue(a.contentType().startsWith("application/json"), a.contentType());
        JsonObject page = a.json();
        assertEquals(Set.of("items", "next"), page.fieldNames(), "{items, next|null}");
        assertEquals(new JsonArray().add(found("m-2", "invoice-sync")).add(found("m-1", "invoice-sync")), page.getJsonArray("items"),
                "m-2 and m-1 started the step at the same time: by id, descending, each with its flow; m-9 is another flow's");
        assertNull(page.getValue("next"));
        assertTrue(calls.stream().anyMatch(c -> c.what().equals("findByStep")), "the route asked the store: " + calls);
        assertEquals(List.of("m-1"), ids(admin("/admin/messages?flow=invoice-sync&step=validate").json()));
        assertEquals(new JsonArray(), admin("/admin/messages?flow=invoice-sync&step=nothing").json().getJsonArray("items"), "an unknown step: an empty page");
    }

    @Test
    void searchByStepPagesWithLimitAndFollowsNext() throws Exception {
        start();
        List<String> newestFirst = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            String id = String.format("s-%02d", i);
            Body b = blobs.write(BlobKey.body(id, 0), xml, MAX).await();
            messages.record(new Snapshot(id, "invoice-sync", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), T0.plusSeconds(i), 1L, 1L, Headers.empty(),
                    Props.empty(), Keys.empty(), b.hash(), b.size(), Optional.empty(), Map.of())).await();
            newestFirst.addFirst(id);
        }
        List<String> walked = new ArrayList<>();
        String after = null;
        int pages = 0;
        do {
            JsonObject page = admin("/admin/messages?flow=invoice-sync&step=ingress&limit=4" + (after == null ? "" : "&after=" + enc(after))).json();
            walked.addAll(ids(page));
            after = page.getString("next");
            pages++;
        } while (after != null && pages < 10);
        assertEquals(3, pages, "4 + 4 + 1");
        assertEquals(newestFirst, walked, "newest first, without gaps or repeats");
        assertEquals(9, admin("/admin/messages?flow=invoice-sync&step=ingress").json().getJsonArray("items").size(), "no limit: up to 50");
    }

    @Test
    void aServerBuiltWithoutTheListRefusesTheListOfRecentMessages() throws Exception {
        start();
        assertJsonError(400, admin("/admin/messages?from=2026-11-19T07:00:00Z&to=2026-11-19T08:00:00Z"), "no list of recent messages here");
        assertJsonError(400, admin("/admin/messages?to=2026-11-19T08:00:00Z&key=invoiceId:4711"), "to alone asks for the list too");
        assertJsonError(400, admin("/admin/message-status-counts?from=2026-11-19T07:00:00Z&to=2026-11-19T08:00:00Z"), "no counts by status here");
    }

    @Test
    void aSearchByStepNamesBothFlowAndStepAndNoKey() throws Exception {
        start();
        recordInvoice();
        assertJsonError(400, admin("/admin/messages?flow=invoice-sync"), "a flow without a step");
        assertJsonError(400, admin("/admin/messages?step=partner"), "a step without a flow");
        assertJsonError(400, admin("/admin/messages?flow=&step=partner"), "an empty flow");
        assertJsonError(400, admin("/admin/messages?flow=invoice-sync&step="), "an empty step");
        assertJsonError(400, admin("/admin/messages?key=invoiceId:4711&flow=invoice-sync&step=partner"), "a key and a step");
        assertJsonError(400, admin("/admin/messages?key=invoiceId:4711&step=partner"), "a key and a step without a flow");
        assertJsonError(400, admin("/admin/messages"), "neither");
        for (String limit : List.of("501", "0", "abc")) assertJsonError(400, admin("/admin/messages?flow=invoice-sync&step=partner&limit=" + limit), "limit " + limit);
        assertJsonError(400, admin("/admin/messages?flow=invoice-sync&step=partner&after=" + enc("!!!")), "a garbled cursor");
        recordKeyed("m-3", Keys.empty().with("invoiceId", "4711"));
        String keyCursor = admin("/admin/messages?key=invoiceId:4711&limit=1").json().getString("next");
        assertNotNull(keyCursor);
        assertJsonError(400, admin("/admin/messages?flow=invoice-sync&step=partner&after=" + enc(keyCursor)), "a cursor of the key search");
        assertEquals(200, admin("/admin/messages?flow=invoice-sync&step=partner").status());
    }

    // --- GET /admin/dlq

    @Test
    void dlqWithoutLimitReturnsAtMost50AndFollowsNext() throws Exception {
        start();
        List<String> oldestFirst = new ArrayList<>();
        for (int i = 0; i < 120; i++) oldestFirst.add(String.format("d-%03d", i));
        for (int k = 0; k < 120; k++) {
            int i = k * 37 % 120;   // parked out of order
            dlq.park(parked(oldestFirst.get(i), T0.plusSeconds(i))).await();
        }
        List<String> walked = new ArrayList<>();
        String after = null;
        int pages = 0;
        do {
            Answer a = admin("/admin/dlq" + (after == null ? "" : "?after=" + enc(after)));
            assertEquals(200, a.status(), a.body().toString());
            JsonObject page = a.json();
            assertEquals(Set.of("items", "next", "names"), page.fieldNames(), "{items, next|null, names}");
            JsonArray items = page.getJsonArray("items");
            assertEquals(pages < 2 ? 50 : 20, items.size(), "page " + pages + ": at most 50 without a limit");
            for (int i = 0; i < items.size(); i++) walked.add(items.getJsonObject(i).getString("id"));
            after = page.getString("next");
            pages++;
        } while (after != null && pages < 10);
        assertEquals(3, pages, "50 + 50 + 20, next null on the last");
        assertEquals(oldestFirst, walked, "oldest first, without gaps or repeats");
        JsonObject seven = admin("/admin/dlq?limit=7").json();
        assertEquals(7, seven.getJsonArray("items").size());
        assertNotNull(seven.getString("next"));
    }

    @Test
    void aLimitAbove500Is400() throws Exception {
        start();
        recordInvoice();
        dlq.park(parked("d-1", T0)).await();
        for (String limit : List.of("501", "0", "-3", "abc")) {
            assertJsonError(400, admin("/admin/dlq?limit=" + limit), "dlq limit " + limit);
            assertJsonError(400, admin("/admin/messages?key=invoiceId:4711&limit=" + limit), "key search limit " + limit);
        }
        assertEquals(200, admin("/admin/dlq?limit=500").status(), "500 is the largest page");
        assertEquals(200, admin("/admin/messages?key=invoiceId:4711&limit=500").status());
        assertEquals(200, admin("/admin/dlq?limit=1").status(), "1 is the smallest");
    }

    @Test
    void aGarbledAfterIs400() throws Exception {
        start();
        recordInvoice();
        dlq.park(parked("d-1", T0)).await();
        assertJsonError(400, admin("/admin/dlq?after=" + enc("!!!")), "garbled dlq cursor");
        assertJsonError(400, admin("/admin/messages?key=invoiceId:4711&after=" + enc("!!!")), "garbled key cursor");
    }

    // --- auth, bind, health

    @Test
    void adminWithoutOrWithWrongTokenIs401HealthIsOpen() throws Exception {
        start();
        recordInvoice();
        dlq.park(parked("d-1", T0)).await();
        List<String> paths = List.of("/admin/messages/m-1", "/admin/messages/m-1/steps/0/body", "/admin/messages?key=invoiceId:4711", "/admin/dlq");
        List<String> wrong = new ArrayList<>(List.of("Bearer wrong", "Bearer " + TOKEN.substring(0, TOKEN.length() - 1), "Bearer " + TOKEN + "x",
                "Basic " + TOKEN, TOKEN, "Bearer "));
        wrong.add(null);
        for (String path : paths) {
            for (String auth : wrong) {
                Answer a = get(path, auth);
                assertJsonError(401, a, path + " with Authorization " + auth);
                assertEquals(Set.of("error", "code", "values"), a.json().fieldNames(), "nothing but the error, its code and its values: " + a.body());
                assertEquals(auth == null ? "no-credential" : "unknown-credential", a.json().getString("code"), a.body().toString());
            }
            assertEquals(200, admin(path).status(), path + " with the token");
        }
        assertEquals(200, get("/health", null).status(), "/health needs no token");
    }

    @Test
    void theBearerSchemeIsCaseInsensitive() throws Exception {
        start();
        recordInvoice();
        for (String scheme : List.of("bearer", "BEARER", "bEaReR")) {
            assertEquals(200, get("/admin/messages/m-1", scheme + " " + TOKEN).status(), "RFC 7235: the auth-scheme is case-insensitive (" + scheme + ")");
            assertJsonError(401, get("/admin/messages/m-1", scheme + " wrong"), "a wrong token stays wrong (" + scheme + ")");
        }
    }

    @Test
    void nonLoopbackBindWithoutTokenRefusesToStart() throws Exception {
        for (Optional<String> none : List.of(Optional.<String>empty(), Optional.of(""))) {
            Throwable refused = assertThrows(IllegalArgumentException.class, () -> new AdminServer.Config("0.0.0.0", 0, none, new AdminServer.Identity("test", "node-1")),
                    "0.0.0.0 without a token (" + none + "): the Config refuses it");
            assertTrue(String.valueOf(refused.getMessage()).toLowerCase().contains("token"), "the refusal names the token: " + refused);
        }
        start("0.0.0.0", Optional.of(TOKEN));
        assertEquals(200, get("/health", null).status(), "a non-loopback bind with a token starts");
        start("127.0.0.1", Optional.empty());
        recordInvoice();
        assertEquals(200, get("/health", null).status(), "a loopback bind needs no token");
        assertEquals(200, get("/admin/messages/m-1", null).status(), "loopback without a token configured: /admin is open (the dev default)");
    }

    @Test
    void aHostNameIsNotLoopbackEvenLocalhost() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> new AdminServer.Config("localhost", 0, Optional.empty(), new AdminServer.Identity("test", "node-1")),
                "only an IP literal is known to be loopback; where a name resolves is not known at configuration");
        assertTrue(refused.getMessage().contains("token"), refused.getMessage());
        assertEquals("localhost", new AdminServer.Config("localhost", 0, Optional.of(TOKEN), new AdminServer.Identity("test", "node-1")).host(), "with a token any host binds");
        assertEquals("::1", new AdminServer.Config("::1", 0, Optional.empty(), new AdminServer.Identity("test", "node-1")).host(), "an IPv6 loopback literal needs no token");
        assertEquals("127.0.0.1", new AdminServer.Config("127.0.0.1", 0, Optional.empty(), new AdminServer.Identity("test", "node-1")).host());
    }

    @Test
    void stopBeforeStartAndASecondStopSucceed() throws Exception {
        AdminServer server = new AdminServer(new AdminServer.Config("127.0.0.1", 0, Optional.of(TOKEN), new AdminServer.Identity("test", "node-1")), messages, dlq, blobs, probe());
        server.stop().await(10, TimeUnit.SECONDS);   // nothing started: nothing to do, no failure
        port = server.start(vertx).await(10, TimeUnit.SECONDS);
        assertEquals(200, get("/health", null).status(), "started after a stop before start");
        server.stop().await(10, TimeUnit.SECONDS);
        assertThrows(Exception.class, () -> get("/health", null), "the first stop closed the socket");
        server.stop().await(10, TimeUnit.SECONDS);   // a second stop has nothing to do
    }

    @Test
    void propsKeepTheirJsonTypesInTheTimeline() throws Exception {
        start();
        Body b = blobs.write(BlobKey.body("m-p", 0), xml, MAX).await();
        Props props = Props.empty().with(new Key<Integer>("n"), 7).with(new Key<Long>("big"), 5_000_000_000L).with(new Key<Double>("ratio"), 0.5)
                .with(new Key<Boolean>("flag"), true).with(new Key<String>("PARTNER"), "domestic").with(new Key<java.time.Duration>("deadline"), java.time.Duration.ofSeconds(3));
        messages.record(new Snapshot("m-p", "invoice-sync", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), T0, 1L, 1L, Headers.empty(), props, Keys.empty(),
                b.hash(), b.size(), Optional.of(b.key()), Map.of())).await();
        Answer a = admin("/admin/messages/m-p");
        assertEquals(200, a.status(), a.body().toString());
        JsonObject p = a.json().getJsonArray("steps").getJsonObject(0).getJsonObject("props");
        assertEquals(new JsonObject().put("n", 7).put("big", 5_000_000_000L).put("ratio", 0.5).put("flag", true).put("PARTNER", "domestic").put("deadline", "PT3S"), p,
                "numbers and booleans stay JSON numbers and booleans, anything else is its string form: " + p);
        assertTrue(p.getValue("n") instanceof Number && p.getValue("big") instanceof Number && p.getValue("ratio") instanceof Number, "numbers, not strings: " + p);
        assertEquals(Boolean.TRUE, p.getValue("flag"), "a boolean, not \"true\": " + p);
    }

    @Test
    void dlqItemIsTheParkedRowByReference() throws Exception {
        start();
        Parked row = new Parked("d-1", "invoice-sync", 3, "partner", "java.lang.IllegalStateException: 503", T0, Headers.empty().with("content-type", "application/xml"),
                Props.empty().with(new Key<Integer>("n"), 7).with(new Key<Boolean>("flag"), true).with(new Key<java.time.Duration>("odd"), java.time.Duration.ofSeconds(2)),
                Keys.empty().with("invoiceId", "4711"), new Hash("sha256-64", 9), 187, BlobKey.body("d-1", 2), Map.of("flow", "invoice-sync@0.1.0"));
        dlq.park(row).await();
        JsonObject item = admin("/admin/dlq").json().getJsonArray("items").getJsonObject(0);
        assertEquals(Set.of("id", "flow", "step", "path", "labels", "error", "phrase", "parkedAt", "headers", "props", "keys", "body", "versions"), item.fieldNames());
        assertNull(item.getValue("phrase"), "parked without a phrase");
        assertEquals("d-1", item.getString("id"));
        assertEquals("invoice-sync", item.getString("flow"));
        assertEquals(3, item.getInteger("step"));
        assertEquals("partner", item.getString("path"));
        assertEquals("java.lang.IllegalStateException: 503", item.getString("error"));
        assertEquals(T0, Instant.parse(item.getString("parkedAt")));
        assertEquals(new JsonObject().put("content-type", "application/xml"), item.getJsonObject("headers"));
        assertEquals(new JsonObject().put("n", 7).put("flag", true).put("odd", "PT2S"), item.getJsonObject("props"));
        assertEquals(new JsonObject().put("invoiceId", "4711"), item.getJsonObject("keys"));
        assertEquals(new JsonObject().put("hash", "sha256-64:" + new Hash("sha256-64", 9).hex()).put("size", 187), item.getJsonObject("body"), "by reference: hash and size, never bytes");
        assertEquals(new JsonObject().put("flow", "invoice-sync@0.1.0"), item.getJsonObject("versions"));
    }

    /** A failure as the recorder keeps it: an adapter's phrase naming a connection and a setting, stamped with the adapter's scheme. */
    static Map<String, Object> recordedPhrase() {
        return Phrases.recorded(Stamps.stamp(new NackException(Phrase.of("refused", "{connection} refused {path}", "connection", Ref.connection("acme/erp/rest"),
                "path", Ref.setting("path")), false), "http"));
    }

    @Test
    void aFailedStepsPhraseIsOnItsTimelineRowAndItsReferencesInTheAnswersNames() throws Exception {
        start();
        Body b = blobs.write(BlobKey.body("m-ph", 0), xml, MAX).await();
        Snapshot ok = snapshot("m-ph", 0, "ingress", Snapshot.Outcome.OK, Optional.empty(), 1L, 1L, Headers.empty(), Keys.empty(), b, true);
        Snapshot failed = snapshot("m-ph", 1, "partner", Snapshot.Outcome.FAILED, Optional.of("dev.rail8.api.NackException: acme/erp/rest refused path"), 1L, 1L,
                Headers.empty(), Keys.empty(), b, true);
        messages.record(ok).await();
        messages.record(new Snapshot(failed.messageId(), failed.flow(), failed.step(), failed.attempt(), failed.stepPath(), failed.outcome(), failed.error(),
                failed.startedAt(), failed.wallNanos(), failed.cpuNanos(), failed.headers(), failed.props(), failed.keys(), failed.bodyHash(), failed.bodySize(),
                failed.bodyKey(), failed.versions(), failed.log(), recordedPhrase())).await();
        JsonObject t = admin("/admin/messages/m-ph").json();
        JsonArray steps = t.getJsonArray("steps");
        assertNull(steps.getJsonObject(0).getValue("phrase"), "an OK row has none: " + t.encode());
        JsonObject phrase = steps.getJsonObject(1).getJsonObject("phrase");
        assertEquals("dev.rail8.api.NackException: acme/erp/rest refused path", steps.getJsonObject(1).getString("error"), "the English text stays beside it");
        assertEquals("component", phrase.getString("namespace"));
        assertEquals("http", phrase.getString("scheme"));
        assertEquals("refused", phrase.getString("code"));
        assertEquals(new JsonObject().put("kind", "connection").put("key", "acme/erp/rest"), phrase.getJsonObject("refs").getJsonObject("connection"));
        assertEquals(new JsonObject().put("kind", "setting").put("key", "path").put("scheme", "http"), phrase.getJsonObject("refs").getJsonObject("path"),
                "a setting's ref names the adapter it was stamped with; no deployment here, so no form");
        assertEquals(new JsonObject().put("connection:acme/erp/rest", new JsonObject().putNull("name")), t.getJsonObject("names"),
                "one table at the top; a connection's name waits for the configuration to keep one");
    }

    @Test
    void aTimelineWithoutAPhraseHasEmptyNames() throws Exception {
        start();
        recordInvoice();
        JsonObject t = admin("/admin/messages/m-1").json();
        assertEquals(new JsonObject(), t.getJsonObject("names"), "no phrase, no names: " + t.encode());
        t.getJsonArray("steps").forEach(s -> assertNull(((JsonObject) s).getValue("phrase"), t.encode()));
    }

    @Test
    void aParkedFailuresPhraseIsOnItsItemAndItsReferencesInThePagesNames() throws Exception {
        start();
        Parked p = parked("d-ph", T0);
        dlq.park(new Parked(p.messageId(), p.flow(), p.step(), p.stepPath(), p.error(), p.parkedAt(), p.headers(), p.props(), p.keys(), p.bodyHash(), p.bodySize(),
                p.bodyKey(), p.versions(), p.partitionKey(), recordedPhrase())).await();
        dlq.park(parked("d-plain", T0.plusSeconds(1))).await();
        JsonObject page = admin("/admin/dlq").json();
        Map<String, JsonObject> items = new java.util.HashMap<>();
        page.getJsonArray("items").forEach(i -> items.put(((JsonObject) i).getString("id"), (JsonObject) i));
        assertEquals("refused", items.get("d-ph").getJsonObject("phrase").getString("code"), page.encode());
        assertEquals("http", items.get("d-ph").getJsonObject("phrase").getString("scheme"));
        assertNull(items.get("d-plain").getValue("phrase"));
        assertEquals(new JsonObject().put("connection:acme/erp/rest", new JsonObject().putNull("name")), page.getJsonObject("names"));
    }

    @Test
    void aStoredPhraseThatCannotBeReadLeavesOnlyItsOwnRowWithoutAPhrase() throws Exception {
        start();
        Map<String, Object> valuesNotAnObject = Map.of("namespace", "platform", "code", "x", "template", "x", "values", "x", "refs", Map.of());
        Map<String, Object> refWithoutKey = Map.of("namespace", "platform", "code", "x", "template", "{c}", "values", Map.of("c", "c"),
                "refs", Map.of("c", Map.of("kind", "connection")));
        Map<String, Object> refWithoutKind = Map.of("namespace", "platform", "code", "x", "template", "{c}", "values", Map.of("c", "c"),
                "refs", Map.of("c", Map.of("key", "c")));
        int i = 0;
        for (Map<String, Object> phrase : List.of(recordedPhrase(), valuesNotAnObject, refWithoutKey, refWithoutKind)) {
            Parked p = parked("d-" + i, T0.plusSeconds(i++));
            dlq.park(new Parked(p.messageId(), p.flow(), p.step(), p.stepPath(), p.error(), p.parkedAt(), p.headers(), p.props(), p.keys(), p.bodyHash(),
                    p.bodySize(), p.bodyKey(), p.versions(), p.partitionKey(), phrase)).await();
        }
        Answer a = admin("/admin/dlq");
        assertEquals(200, a.status(), a.body().toString());
        Map<String, JsonObject> items = new java.util.HashMap<>();
        a.json().getJsonArray("items").forEach(item -> items.put(((JsonObject) item).getString("id"), (JsonObject) item));
        assertEquals("refused", items.get("d-0").getJsonObject("phrase").getString("code"));
        for (String bad : List.of("d-1", "d-2", "d-3")) {
            assertNull(items.get(bad).getValue("phrase"), bad + ": " + a.json().encode());
            assertEquals("java.lang.IllegalStateException: 503", items.get(bad).getString("error"), bad + " keeps its text");
        }
        assertEquals(new JsonObject().put("connection:acme/erp/rest", new JsonObject().putNull("name")), a.json().getJsonObject("names"));
    }

    @Test
    void healthIsDownWithPostgresDown() throws Exception {
        start();
        writeFailures.set(3);
        postgres.set(Future.succeededFuture(Health.down("connection refused: 10.9.8.7:5432 password=hunter2")));
        Answer down = get("/health", null);
        assertEquals(503, down.status(), down.body().toString());
        assertTrue(down.contentType().startsWith("application/json"), down.contentType());
        JsonObject d = down.json();
        assertEquals(Set.of("status", "checks", "snapshotWriteFailures", "git", "feed"), d.fieldNames());
        assertEquals("DOWN", d.getString("status"));
        assertEquals(new JsonObject().put("postgres", "DOWN"), d.getJsonObject("checks"));
        assertEquals(3L, d.getLong("snapshotWriteFailures"));
        assertFalse(down.body().toString().contains("hunter2") || down.body().toString().contains("10.9.8.7"), "status only, no detail: " + down.body());

        postgres.set(Future.failedFuture(new IllegalStateException("pool closed")));
        Answer failing = get("/health", null);
        assertEquals(503, failing.status(), "a check that fails is DOWN: " + failing.body());
        assertEquals(new JsonObject().put("postgres", "DOWN"), failing.json().getJsonObject("checks"));

        postgres.set(Future.succeededFuture(Health.up()));
        writeFailures.set(7);
        Answer up = get("/health", null);
        assertEquals(200, up.status(), up.body().toString());
        JsonObject u = up.json();
        assertEquals("UP", u.getString("status"));
        assertEquals(new JsonObject().put("postgres", "UP"), u.getJsonObject("checks"));
        assertEquals(7L, u.getLong("snapshotWriteFailures"), "UP, and the failed snapshot writes are counted (read per request)");
    }

    /**
     * The check of the git credentials: /health shows its state and when it was checked, read on every request, and never the
     * repository or the reason; GET /admin/git shows those too. Before the first check every field is null. Refused credentials, or
     * a host not reached, change no check and leave /health 200 UP and /ready 200.
     */
    @Test
    void healthAndTheAdminApiShowTheCheckOfTheGitCredentials() throws Exception {
        AtomicReference<Optional<CredentialsCheck.Outcome>> git = new AtomicReference<>(Optional.empty());
        AdminServer server = new AdminServer(new AdminServer.Config("127.0.0.1", 0, Optional.of(TOKEN), new AdminServer.Identity("test", "node-1")), messages, dlq, blobs,
                new AdminServer.HealthProbe(probe().checks(), writeFailures::get, List.of(), AdminServer.Readiness.ALWAYS, git::get));
        port = server.start(vertx).await(10, TimeUnit.SECONDS);
        started.add(server);

        JsonObject none = new JsonObject().putNull("credentials").putNull("checkedAt");
        assertEquals(none, get("/health", null).json().getJsonObject("git"), "no check yet");
        assertEquals(new JsonObject().putNull("credentials").putNull("repository").putNull("reason").putNull("checkedAt"),
                get("/admin/git", "Bearer " + TOKEN).json());

        Instant at = T0.plusSeconds(60);
        for (CredentialsCheck.State state : CredentialsCheck.State.values()) {
            String reason = state == CredentialsCheck.State.WORKING ? "" : "orders at refs/heads/release: " + state.name().toLowerCase(java.util.Locale.ROOT);
            git.set(Optional.of(new CredentialsCheck.Outcome(state, "orders", reason, at)));
            Answer health = get("/health", null);
            assertEquals(200, health.status(), state + ": the node stays healthy for traffic: " + health.body());
            assertEquals("UP", health.json().getString("status"), state + "");
            assertEquals(new JsonObject().put("postgres", "UP"), health.json().getJsonObject("checks"), state + ": no check changes");
            assertEquals(new JsonObject().put("credentials", state.name()).put("checkedAt", at.toString()), health.json().getJsonObject("git"),
                    state + ": /health shows the state and its time only");
            assertFalse(health.body().toString().contains("orders"), "no repository and no reason in the open /health: " + health.body());
            assertEquals(200, get("/ready", null).status(), state + ": still ready");

            Answer admin = get("/admin/git", "Bearer " + TOKEN);
            assertEquals(200, admin.status(), admin.body().toString());
            assertEquals(new JsonObject().put("credentials", state.name()).put("repository", "orders").put("reason", reason).put("checkedAt", at.toString()),
                    admin.json(), state + "");
            at = at.plusSeconds(900);
        }
        assertJsonError(401, get("/admin/git", null), "the admin route needs the token");
    }

    /**
     * A node without ClickHouse: /health shows the feed's stream history OFF and stays 200 UP, and GET /admin/feed, behind the
     * token, lists it OFF with nothing shipped.
     */
    @Test
    void withoutClickHouseTheFeedReadsOff() throws Exception {
        start();
        Answer health = get("/health", null);
        assertEquals(200, health.status(), health.body().toString());
        assertEquals(new JsonObject().put("history", new JsonObject().put("state", "OFF").put("lagSeconds", 0L).put("waiting", 0L)
                .put("backfillDone", false).put("dropped", 0L).put("orphans", 0L).putNull("blockedByPid").put("failing", false)),
                health.json().getJsonObject("feed"));

        Answer feed = get("/admin/feed", "Bearer " + TOKEN);
        assertEquals(200, feed.status(), feed.body().toString());
        assertEquals(new JsonObject().put("items", new JsonArray().add(new JsonObject().put("stream", "history").put("state", "OFF").put("shipped", 0L)
                .put("waiting", 0L).put("lagSeconds", 0L).put("backfillDone", false).put("dropped", 0L).put("orphans", 0L).putNull("holder")
                .putNull("shippedAt").putNull("blockedByPid").putNull("error").putNull("errorAt"))), feed.json());
        assertJsonError(401, get("/admin/feed", null), "the admin route needs the token");
    }

    // --- FIX-144 (D-123): GET /live and GET /ready
    //
    // The shape these cases assume (FIX-144 test-author): AdminServer.Readiness(BooleanSupplier lifecycle, BooleanSupplier fence,
    // BooleanSupplier journal, BooleanSupplier deployments) — true is UP, each read on the request — carried by the HealthProbe
    // HealthProbe(checks, snapshotWriteFailures, notices, Readiness readiness); /ready names its checks lifecycle, fence,
    // journal, deployments.

    static final List<String> READINESS = List.of("lifecycle", "fence", "journal", "deployments");

    /** The readiness inputs, each UP until a case sets it, and how often any of them was read. */
    final Map<String, AtomicBoolean> inputs = Map.of("lifecycle", new AtomicBoolean(true), "fence", new AtomicBoolean(true),
            "journal", new AtomicBoolean(true), "deployments", new AtomicBoolean(true));
    final AtomicInteger inputReads = new AtomicInteger();

    BooleanSupplier input(String name) {
        AtomicBoolean value = inputs.get(name);
        return () -> {
            inputReads.incrementAndGet();
            return value.get();
        };
    }

    /** A server with the token, the /health {@code checks} and the readiness inputs above. */
    void startWithReadiness(Map<String, Supplier<Future<Health>>> checks) throws Exception {
        AdminServer.Readiness readiness = new AdminServer.Readiness(input("lifecycle"), input("fence"), input("journal"), input("deployments"));
        AdminServer server = new AdminServer(new AdminServer.Config("127.0.0.1", 0, Optional.of(TOKEN), new AdminServer.Identity("test", "node-1")), messages, dlq, blobs,
                new AdminServer.HealthProbe(checks, writeFailures::get, List.of(), readiness));
        port = server.start(vertx).await(10, TimeUnit.SECONDS);
        started.add(server);
    }

    /** The /ready body the spec (R2) gives: {@code status}, and every check UP but those named {@code down}. */
    static JsonObject readyBody(String status, String... down) {
        JsonObject checks = new JsonObject();
        for (String name : READINESS) checks.put(name, List.of(down).contains(name) ? "DOWN" : "UP");
        return new JsonObject().put("status", status).put("checks", checks);
    }

    static void spinUntil(BooleanSupplier condition, Supplier<String> what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("not within 10 s: " + what.get());
            Thread.onSpinWait();
        }
    }

    /**
     * R1: /live answers 200 {"status":"UP"} and nothing else, whatever the node's readiness, without asking a /health check
     * (one throws, one never completes), reading a readiness input or touching a store. Witnesses: /ready reads the inputs and
     * /health asks its checks through the same counters.
     */
    @Test
    void liveAnswers200WithoutReadingAnyCheck() throws Exception {
        AtomicInteger asked = new AtomicInteger();
        Promise<Health> never = Promise.promise();
        Map<String, Supplier<Future<Health>>> checks = Map.of(
                "postgres", () -> {
                    asked.incrementAndGet();
                    throw new IllegalStateException("fixture: a check that throws");
                },
                "journal", () -> {
                    asked.incrementAndGet();
                    return never.future();
                });
        inputs.values().forEach(v -> v.set(false));   // not ready on any count: liveness is not readiness
        startWithReadiness(checks);
        try {
            calls.clear();
            for (int i = 0; i < 3; i++) {
                Answer live = get("/live", null);
                assertEquals(200, live.status(), "live while the server runs, not ready on any count: " + live.body());
                assertNotNull(live.contentType(), "a content-type");
                assertTrue(live.contentType().startsWith("application/json"), live.contentType());
                assertEquals(new JsonObject().put("status", "UP"), live.json(), "the status only");
            }
            assertEquals(0, asked.get(), "/live asked no /health check");
            assertEquals(0, inputReads.get(), "/live read no readiness input");
            assertEquals(List.of(), calls, "/live touched no store");

            // witnesses: the counters count
            assertEquals(503, get("/ready", null).status(), "fixture: every input is DOWN");
            assertTrue(inputReads.get() > 0, "witness: /ready reads the inputs through the counter");
            get("/health", null);   // answers at once: the throwing check ends it (in whichever order the checks are asked)
            assertTrue(asked.get() > 0, "witness: /health asks its checks through the counter");
        } finally {
            never.tryComplete(Health.up());
        }
    }

    /**
     * R2: /ready is 200 {"status":"UP","checks":{...}} with every check UP; one check DOWN makes it 503 {"status":"DOWN"} naming
     * that one DOWN and the others UP — each of the four in turn, two at once both named — every input read again on each request
     * (back to 200 once they are UP again). A /health check DOWN (postgres) is no readiness input: /ready never asks it.
     */
    @Test
    void readyIsDownNamingEachFailedCheck() throws Exception {
        postgres.set(Future.succeededFuture(Health.down("fixture: /health's postgres check is DOWN")));
        startWithReadiness(Map.of("postgres", () -> {
            saw("health");
            return postgres.get();
        }));

        Answer up = get("/ready", null);
        assertEquals(200, up.status(), up.body().toString());
        assertTrue(up.contentType().startsWith("application/json"), up.contentType());
        assertEquals(readyBody("UP"), up.json(), "every check UP, by name");

        for (String name : READINESS) {
            inputs.get(name).set(false);
            Answer down = get("/ready", null);
            assertEquals(503, down.status(), name + " DOWN: " + down.body());
            assertTrue(down.contentType().startsWith("application/json"), down.contentType());
            assertEquals(readyBody("DOWN", name), down.json(), "the body names " + name + " DOWN, the others UP");
            inputs.get(name).set(true);
        }

        inputs.get("lifecycle").set(false);
        inputs.get("journal").set(false);
        Answer two = get("/ready", null);
        assertEquals(503, two.status(), two.body().toString());
        assertEquals(readyBody("DOWN", "lifecycle", "journal"), two.json(), "both DOWN checks are named");
        inputs.get("lifecycle").set(true);
        inputs.get("journal").set(true);

        Answer again = get("/ready", null);
        assertEquals(200, again.status(), "read on every request: UP again: " + again.body());
        assertEquals(readyBody("UP"), again.json());
        assertFalse(calls.stream().anyMatch(c -> c.what().equals("health")), "/ready asked no /health check: " + calls);
    }

    /**
     * R2: /ready awaits nothing — a /health in flight on a check that never completes does not delay it: /ready answers 200
     * while that /health still waits, without asking the check itself or touching a store.
     */
    @Test
    void readyAnswersWithoutAwaiting() throws Exception {
        AtomicInteger asked = new AtomicInteger();
        Promise<Health> never = Promise.promise();
        startWithReadiness(Map.of("postgres", () -> {
            asked.incrementAndGet();
            return never.future();
        }));
        try {
            calls.clear();
            Future<Answer> health = send("/health", null);
            spinUntil(() -> asked.get() == 1, () -> "fixture: /health asks its check (asked " + asked.get() + ")");

            Answer ready = get("/ready", null);   // within get's 10 s bound; a /ready that awaited the check never answers
            assertEquals(200, ready.status(), ready.body().toString());
            assertEquals(readyBody("UP"), ready.json());
            assertFalse(health.isComplete(), "the /health in flight still waits for its check: /ready did not wait for it");
            assertEquals(1, asked.get(), "/ready asked no /health check");
            assertEquals(List.of(), calls, "/ready touched no store");

            never.complete(Health.up());
            assertEquals(200, health.await(10, TimeUnit.SECONDS).status(), "fixture: the /health answers once its check does");
        } finally {
            never.tryComplete(Health.up());
        }
    }

    /**
     * FIX-144 (implementer): a probe built without readiness inputs (the 2- and 3-arg HealthProbe) is ready on every check while
     * the server answers — /health DOWN (its postgres check) is no readiness input — and /live is 200.
     */
    @Test
    void aProbeWithoutReadinessInputsIsReadyOnEveryCheck() throws Exception {
        postgres.set(Future.succeededFuture(Health.down("fixture: /health's postgres check is DOWN")));
        start();
        assertEquals(503, get("/health", null).status(), "fixture: /health is DOWN");
        Answer ready = get("/ready", null);
        assertEquals(200, ready.status(), ready.body().toString());
        assertEquals(readyBody("UP"), ready.json());
        assertEquals(new JsonObject().put("status", "UP"), get("/live", null).json());
    }

    /** R1, R2: /live and /ready need no token — none or a wrong one — while /admin/** does (the server has one). */
    @Test
    void liveAndReadyNeedNoTokenWhileAdminDoes() throws Exception {
        startWithReadiness(Map.of());
        List<String> authorizations = new ArrayList<>();
        authorizations.add(null);
        authorizations.add("Bearer wrong");
        for (String auth : authorizations) {
            Answer live = get("/live", auth);
            assertEquals(200, live.status(), "/live with Authorization " + auth + ": " + live.body());
            assertEquals(new JsonObject().put("status", "UP"), live.json());
            Answer ready = get("/ready", auth);
            assertEquals(200, ready.status(), "/ready with Authorization " + auth + ": " + ready.body());
            assertEquals(readyBody("UP"), ready.json());
        }
        assertJsonError(401, get("/admin/dlq", null), "/admin/dlq without the token");
        assertEquals(200, admin("/admin/dlq").status(), "/admin/dlq with the token");
    }

    // --- threads and errors

    @Test
    void noAdminHandlerRunsOnAnEventLoop() throws Exception {
        start();
        recordInvoice();
        dlq.park(parked("d-1", T0)).await();
        calls.clear();
        assertEquals(200, admin("/admin/messages/m-1").status());
        assertEquals(200, admin("/admin/messages/m-1/steps/0/body").status());
        assertFalse(blobs.attachedOnEventLoop.isEmpty(), "the body route attached to the blob stream");
        assertTrue(blobs.attachedOnEventLoop.stream().allMatch(onLoop -> onLoop), "the answer is written on the verticle's context: the pipe attaches on its event loop " + blobs.attachedOnEventLoop);
        assertEquals(200, admin("/admin/messages?key=invoiceId:4711").status());
        assertEquals(200, admin("/admin/dlq").status());
        assertEquals(200, get("/health", null).status());
        Set<String> seen = new java.util.TreeSet<>();
        for (Call c : calls) seen.add(c.what());
        assertTrue(seen.containsAll(Set.of("timeline", "blob", "findByKey", "list", "health")), "every route reached its store: " + calls);
        for (Call c : calls) {
            assertTrue(c.virtual() && !c.eventLoop(), "a route body runs on a virtual thread, never on the event loop: " + c);
        }

        // a route body that blocks does not hold the socket: /health answers meanwhile
        messages.hold();
        Future<Answer> held = send("/admin/messages/m-1", "Bearer " + TOKEN);
        assertTrue(messages.reached.await(10, TimeUnit.SECONDS), "the timeline call was reached");
        try {
            assertEquals(200, get("/health", null).status(), "answered while another route body blocks");
        } finally {
            messages.release.countDown();
        }
        assertEquals(200, held.await(10, TimeUnit.SECONDS).status(), "the held request completes once released");
    }

    @Test
    void everyErrorBodyIsJsonWithError() throws Exception {
        start();
        recordInvoice();
        messages.failTimeline.set("m-boom");
        assertJsonError(401, get("/admin/messages/m-1", null), "no token");
        assertJsonError(404, admin("/admin/messages/nobody"), "unknown message");
        assertJsonError(404, admin("/admin/messages/m-1/steps/1/body"), "metadata-only body");
        assertJsonError(404, admin("/admin/nope"), "unknown admin route");
        assertJsonError(404, get("/nope", null), "unknown route");
        assertJsonError(400, admin("/admin/messages?key=nocolon"), "bad key");
        assertJsonError(400, admin("/admin/dlq?limit=501"), "limit");
        assertJsonError(400, admin("/admin/dlq?after=" + enc("!!!")), "cursor");
        assertJsonError(500, admin("/admin/messages/m-boom"), "a store failure");
        assertJsonError(405, send(HttpMethod.POST, "/admin/dlq", "Bearer " + TOKEN).await(10, TimeUnit.SECONDS), "a method the route does not take (the router's own error)");
    }

    /**
     * FIX-172 (D-132): a read the node's Postgres pool refused — its wait queue full ({@link ConnectionPoolTooBusyException}), its
     * wait elapsed or the pool closed (exactly a {@link VertxException}) — is retryable, 503 {error}; a subclass of
     * VertxException (a closed connection, any other) stays a store failure, 500.
     */
    @Test
    void aReadThePoolRefusedIs503AndAnyOtherVertxFailure500() throws Exception {
        start();
        recordInvoice();
        messages.failTimeline.set("m-boom");
        Map<String, Integer> cases = new LinkedHashMap<>();
        Map<String, Throwable> failures = new LinkedHashMap<>();
        failures.put("the wait queue full", new ConnectionPoolTooBusyException("Connection pool reached max wait queue size of 1"));
        cases.put("the wait queue full", 503);
        failures.put("the wait elapsed", new VertxException("Timeout waiting for connection", true));
        cases.put("the wait elapsed", 503);
        failures.put("a closed connection", ClosedConnectionException.INSTANCE);
        cases.put("a closed connection", 500);
        failures.put("another VertxException subclass", new VertxException("not the pool's") { });
        cases.put("another VertxException subclass", 500);
        for (Map.Entry<String, Throwable> c : failures.entrySet()) {
            messages.timelineFailure.set(c.getValue());
            Answer a = admin("/admin/messages/m-boom");
            assertJsonError(cases.get(c.getKey()), a, c.getKey());
            if (a.status() == 503) {   // review r1: a fixed text, never the client's message (it may name the server or the pool)
                assertEquals("the database pool is busy; retry", a.error(), c.getKey() + ": the 503's {error}");
                assertFalse(a.body().toString().contains(c.getValue().getMessage()), c.getKey() + ": the client's message is not shown: " + a.body());
            }
        }
    }

    // --- store-boundary fakes: delegate to the in-memory stores, record the calling thread

    record Call(String what, String thread, boolean virtual, boolean eventLoop) {}

    void saw(String what) {
        Thread t = Thread.currentThread();
        calls.add(new Call(what, t.getName(), t.isVirtual(), Context.isOnEventLoopThread()));
    }

    final class RecordingStore implements MessageStore {
        final InMemoryMessageStore inner = new InMemoryMessageStore();
        final AtomicReference<String> failTimeline = new AtomicReference<>();
        final AtomicReference<Throwable> timelineFailure = new AtomicReference<>(new IllegalStateException("store down"));
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile boolean holding;

        void hold() { holding = true; }

        @Override public Future<Void> record(Snapshot snapshot) { return inner.record(snapshot); }

        @Override public Future<List<Snapshot>> timeline(String messageId) {
            saw("timeline");
            if (messageId.equals(failTimeline.get())) return Future.failedFuture(timelineFailure.get());
            if (holding) {
                holding = false;
                reached.countDown();
                try {
                    if (!release.await(20, TimeUnit.SECONDS)) fail("never released");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return Future.failedFuture(e);
                }
            }
            return inner.timeline(messageId);
        }

        @Override public Future<Page<MessageStore.Found>> findByKey(String name, String value, Optional<String> after, int limit) {
            saw("findByKey");
            return inner.findByKey(name, value, after, limit);
        }
        @Override public Future<Page<MessageStore.Found>> findByStep(String flow, String step, Optional<String> after, int limit) {
            saw("findByStep");
            return inner.findByStep(flow, step, after, limit);
        }
    }

    final class RecordingDlq implements Dlq {
        final InMemoryDlq inner = new InMemoryDlq();

        @Override public Future<Void> park(Parked parked) { return inner.park(parked); }

        @Override public Future<Page<Parked>> list(Optional<String> after, int limit) {
            saw("list");
            return inner.list(after, limit);
        }

        @Override public Future<Optional<Parked>> get(String messageId) {
            saw("get");
            return inner.get(messageId);
        }

        @Override public Future<Void> remove(String messageId) { return inner.remove(messageId); }
    }

    final class RecordingBlobs implements BlobStore {
        final InMemoryBlobStore inner = new InMemoryBlobStore(Hasher.sha256(), MAX);

        @Override public long treeLimit() { return inner.treeLimit(); }

        @Override public Future<Body> write(BlobKey key, Buffer whole, long maxSize) { return inner.write(key, whole, maxSize); }

        @Override public Future<Body> write(BlobKey key, ReadStream<Buffer> stream, long maxSize) { return inner.write(key, stream, maxSize); }

        /** Where a pipe attached its data handler to an opened stream: on an event loop, or not. */
        final List<Boolean> attachedOnEventLoop = new CopyOnWriteArrayList<>();
        /** Keys whose stream fails: the bytes delivered first (empty: the first read fails), then an IOException. */
        final Map<BlobKey, Buffer> failAfter = new ConcurrentHashMap<>();
        /** Keys whose open() answers a stream that, once read, fails with a BlobNotFoundException before any data (a lazy durable tier, row gone). */
        final Set<BlobKey> missingLazily = ConcurrentHashMap.newKeySet();
        /** How many BlobNotFoundExceptions a lazily missing stream has delivered to an exception handler. */
        final AtomicInteger lazyFailures = new AtomicInteger();
        /** Keys whose open() throws a plain IllegalArgumentException (not the miss signal). */
        final Set<BlobKey> plainOnOpen = ConcurrentHashMap.newKeySet();
        /** Keys whose open() answers a stream that, once read, fails with a plain IllegalArgumentException before any data. */
        final Set<BlobKey> plainLazily = ConcurrentHashMap.newKeySet();
        /** Keys that exist() answers true for, whose open() then throws a BlobNotFoundException at the call (gone in between). */
        final Set<BlobKey> goneOnOpen = ConcurrentHashMap.newKeySet();
        /** How many BlobNotFoundExceptions open() has thrown for a key gone in between. */
        final AtomicInteger goneOnOpenThrown = new AtomicInteger();
        /** Keys whose stream delivers these bytes and then fails with a BlobNotFoundException (after the head is out). */
        final Map<BlobKey, Buffer> illegalAfter = new ConcurrentHashMap<>();

        @Override public ReadStream<Buffer> open(BlobKey key) {
            saw("blob");
            if (missingLazily.contains(key)) {
                return new AttachWatch(new BrokenStream(Buffer.buffer(), () -> {
                    lazyFailures.incrementAndGet();
                    return new BlobNotFoundException(key);
                }));
            }
            if (goneOnOpen.contains(key)) {
                goneOnOpenThrown.incrementAndGet();
                throw new BlobNotFoundException(key);   // BlobStore.open: the miss signal may be thrown at the call
            }
            if (plainOnOpen.contains(key)) throw new IllegalArgumentException("not the miss signal: " + key);
            if (plainLazily.contains(key)) return new AttachWatch(new BrokenStream(Buffer.buffer(), () -> new IllegalArgumentException("not the miss signal: " + key)));
            Buffer illegal = illegalAfter.get(key);
            if (illegal != null) return new AttachWatch(new BrokenStream(illegal, () -> new BlobNotFoundException(key)));
            Buffer before = failAfter.get(key);
            return new AttachWatch(before != null ? new BrokenStream(before) : inner.open(key));
        }

        @Override public Future<Buffer> read(BlobKey key) {
            saw("blob");
            return inner.read(key);
        }

        /** True for a key gone in between (its check came before the removal); else the interface's default, over {@link #read}. */
        @Override public Future<Boolean> exists(BlobKey key) {
            if (goneOnOpen.contains(key)) return Future.succeededFuture(Boolean.TRUE);
            return BlobStore.super.exists(key);
        }

        @Override public Future<Void> persist(BlobKey key) { return inner.persist(key); }
    }

    /** Delegates; records whether the data handler was attached on an event loop (the answer is written on the verticle's context). */
    final class AttachWatch implements ReadStream<Buffer> {
        final ReadStream<Buffer> inner;

        AttachWatch(ReadStream<Buffer> inner) { this.inner = inner; }

        @Override public ReadStream<Buffer> exceptionHandler(Handler<Throwable> h) { inner.exceptionHandler(h); return this; }
        @Override public ReadStream<Buffer> handler(Handler<Buffer> h) {
            if (h != null) blobs.attachedOnEventLoop.add(Context.isOnEventLoopThread());
            inner.handler(h);
            return this;
        }
        @Override public ReadStream<Buffer> pause() { inner.pause(); return this; }
        @Override public ReadStream<Buffer> resume() { inner.resume(); return this; }
        @Override public ReadStream<Buffer> fetch(long amount) { inner.fetch(amount); return this; }
        @Override public ReadStream<Buffer> endHandler(Handler<Void> h) { inner.endHandler(h); return this; }
    }

    /**
     * A store-boundary stream that breaks: once read (a data handler on a flowing stream, a resume or a fetch) it delivers
     * {@code before} and then fails with {@code cause} (an IOException by default), both on the reader's context. Never ends.
     */
    static final class BrokenStream implements ReadStream<Buffer> {
        final Buffer before;
        final java.util.function.Supplier<Throwable> cause;
        volatile Handler<Buffer> data;
        volatile Handler<Throwable> failure;
        volatile boolean paused;
        boolean started;

        BrokenStream(Buffer before) { this(before, () -> new java.io.IOException("the blob store could not read the object")); }

        BrokenStream(Buffer before, java.util.function.Supplier<Throwable> cause) {
            this.before = before;
            this.cause = cause;
        }

        @Override public ReadStream<Buffer> exceptionHandler(Handler<Throwable> h) { failure = h; return this; }
        @Override public ReadStream<Buffer> handler(Handler<Buffer> h) { data = h; if (!paused) read(); return this; }
        @Override public ReadStream<Buffer> pause() { paused = true; return this; }
        @Override public ReadStream<Buffer> resume() { paused = false; read(); return this; }
        @Override public ReadStream<Buffer> fetch(long amount) { if (amount > 0) read(); return this; }
        @Override public ReadStream<Buffer> endHandler(Handler<Void> h) { return this; }

        private synchronized void read() {
            if (started || data == null) return;
            started = true;
            Context reader = Vertx.currentContext() != null ? Vertx.currentContext() : vertx.getOrCreateContext();
            reader.runOnContext(v -> {
                Handler<Buffer> d = data;
                if (before.length() > 0 && d != null) d.handle(before);
                Handler<Throwable> f = failure;
                if (f != null) f.handle(cause.get());
            });
        }
    }
}
