package dev.rail8.runtime.store;

import dev.rail8.api.BlobKey;
import dev.rail8.api.Hash;
import dev.rail8.api.Headers;
import dev.rail8.api.Keys;
import dev.rail8.api.Props;
import dev.rail8.api.Timer;
import dev.rail8.core.batch.BatchingWriter;
import dev.rail8.core.record.MessageStore;
import dev.rail8.core.record.MessageStore.Found;
import dev.rail8.core.record.Page;
import dev.rail8.core.record.Snapshot;
import dev.rail8.core.record.StepLog;
import dev.rail8.runtime.batch.PgBatchSink;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The MessageStore over Postgres. Every snapshot given to {@link #record} goes through the
 * {@link BatchingWriter} into one transaction per batch: {@code messages} (one row per message, step and attempt, the first wins
 * — the timeline lists them by attempt, then step; the
 * body by reference: hash, hash algorithm, size, BlobStore key; the lines the step's code logged as {@link StepLogJson}, null when
 * it logged none) and {@code message_keys} (one row per (name, value,
 * message), numbered by {@code seq} in the order the message first carried the key — what {@link #findByKey} pages through
 * its {@code (name, value, seq)} index; the cursor is the page's last {@code seq}). {@link #findByStep} reads the
 * {@code (flow, step_path, started_at, id)} index backwards and passes over a row a later attempt of its message has at the same
 * step name; its cursor is the page's last start, in microseconds, and id. A failed row's phrase goes to {@code message_phrases}, in the
 * same transaction, from a batch that holds one only; a timeline that holds a failed row reads its phrases in a second query,
 * and one without reads only its rows. Reads are plain queries. A failed commit fails
 * the snapshot's future and counts in {@link #failed()}; the message path does not wait for it. On the node, the at-least-once
 * ingress row bypasses the writer: {@link #insert} writes it with the same statements in the intake's transaction.
 *
 * @since 0.1
 */
public final class PgMessageStore implements MessageStore, AutoCloseable {

    private static final String INSERT_MESSAGES = """
            insert into messages(id, step, flow, step_path, outcome, error, started_at, wall_ns, cpu_ns, headers, props, keys, body_hash, hash_algorithm, body_key, body_size, versions, attempt, log, visit_token)
            select * from unnest($1::text[], $2::int[], $3::text[], $4::text[], $5::text[], $6::text[], $7::timestamptz[], $8::bigint[], $9::bigint[],
                                 $10::jsonb[], $11::jsonb[], $12::jsonb[], $13::bytea[], $14::text[], $15::text[], $16::bigint[], $17::jsonb[], $18::int[], $19::jsonb[], $20::text[])
            on conflict (id, step, attempt) do nothing""";
    private static final String INSERT_KEYS = "insert into message_keys(name, value, message_id, step) select * from unnest($1::text[], $2::text[], $3::text[], $4::int[]) "
            + "on conflict (name, value, message_id) do nothing";
    /** Only a batch that holds a failure with a phrase sends it. */
    private static final String INSERT_PHRASES = "insert into message_phrases(id, step, attempt, phrase) select * from unnest($1::text[], $2::int[], $3::int[], $4::jsonb[]) "
            + "on conflict (id, step, attempt) do nothing";
    private static final String TIMELINE = "select id, step, attempt, flow, step_path, outcome, error, started_at, wall_ns, cpu_ns, headers, props, keys, body_hash, hash_algorithm, body_key, body_size, versions, log, visit_token "
            + "from messages where id = $1 order by attempt, step";
    /** The phrases of a message's failures: read only for a timeline that holds a failed row. */
    private static final String PHRASES = "select step, attempt, phrase from message_phrases where id = $1";
    /** The statements of a batch, in order: {@code messages}, {@code message_keys}, and {@code message_phrases} when a row of it has a phrase. */
    static final List<PgBatchSink.Statement<Snapshot>> STATEMENTS = List.of(
            new PgBatchSink.Statement<>(INSERT_MESSAGES, PgMessageStore::messages),
            new PgBatchSink.Statement<>(INSERT_KEYS, PgMessageStore::keys),
            new PgBatchSink.Statement<>(INSERT_PHRASES, PgMessageStore::phrases, batch -> batch.stream().anyMatch(s -> !s.phrase().isEmpty())));
    /** The messages that carried the key, each with the flow of the row that first carried it. */
    private static final String FIND_BY_KEY = "select k.message_id, k.seq, m.flow from message_keys k"
            + " join lateral (select flow from messages where id = k.message_id and step = k.step limit 1) m on true"
            + " where k.name = $1 and k.value = $2 order by k.seq limit $3";
    private static final String FIND_BY_KEY_AFTER = "select k.message_id, k.seq, m.flow from message_keys k"
            + " join lateral (select flow from messages where id = k.message_id and step = k.step limit 1) m on true"
            + " where k.name = $1 and k.value = $2 and k.seq > $3 order by k.seq limit $4";
    /** The flow's messages with a row of the step, each at its row of the latest attempt that has one, newest first: {@code messages_flow_step}, read backwards. */
    private static final String FIND_BY_STEP = "select m.id, m.started_at, m.flow from messages m where m.flow = $1 and m.step_path = $2 "
            + "and not exists (select 1 from messages later where later.id = m.id and later.step_path = m.step_path and later.attempt > m.attempt) "
            + "order by m.started_at desc, m.id desc limit $3";
    private static final String FIND_BY_STEP_AFTER = "select m.id, m.started_at, m.flow from messages m where m.flow = $1 and m.step_path = $2 "
            + "and (m.started_at, m.id) < ($3, $4) "
            + "and not exists (select 1 from messages later where later.id = m.id and later.step_path = m.step_path and later.attempt > m.attempt) "
            + "order by m.started_at desc, m.id desc limit $5";
    private static final Comparator<KeyRow> KEY_ORDER = Comparator.comparing(KeyRow::name).thenComparing(KeyRow::value).thenComparing(KeyRow::messageId);

    private record KeyRow(String name, String value, String messageId) {}

    private final Pool pool;
    private final PgBatchSink<Snapshot> sink;
    private final BatchingWriter<Snapshot> writer;
    private final AtomicLong failed = new AtomicLong();

    public PgMessageStore(Pool pool, Timer timer, BatchingWriter.Options options) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.sink = new PgBatchSink<>(pool, STATEMENTS);
        this.writer = new BatchingWriter<>(sink, timer, options);
    }

    @Override
    public Future<Void> record(Snapshot snapshot) {
        return writer.save(Objects.requireNonNull(snapshot, "snapshot")).onFailure(t -> failed.incrementAndGet());
    }

    /** As {@link #record}, waiting for room in a full backlog up to the writer's {@code maxWait}; a failure counts in {@link #failed()} too. */
    @Override
    public Future<Void> recordWaiting(Snapshot snapshot) {
        return writer.saveWaiting(Objects.requireNonNull(snapshot, "snapshot")).onFailure(t -> failed.incrementAndGet());
    }

    /**
     * Writes {@code snapshots} on {@code client} — the intake's transaction, one group's records — with the writer's
     * statements, never through the writer: the caller's commit makes them durable. A failure fails the future only; it is not
     * counted in {@link #failed()}, since the saves they belong to fail with it and no acknowledged row is missing.
     */
    Future<Void> insert(SqlClient client, List<Snapshot> snapshots) {
        return sink.write(client, snapshots);
    }

    /**
     * The UTF-8 bytes {@code s}'s rows bind, at least: its id, flow and step name, its headers, props and keys as the JSON they
     * are written as, its log's lines by what they weigh and its phrase as the JSON it is written as (a group's byte limit weighs a
     * member by them).
     */
    static long weight(Snapshot s) {
        return utf8(s.messageId()) + utf8(s.flow()) + utf8(s.stepPath()) + utf8(new JsonObject(new HashMap<>(s.headers().asMap())).encode())
                + utf8(json(s.props().asMap()).encode()) + utf8(new JsonObject(new HashMap<>(s.keys().asMap())).encode())
                + s.log().lines().stream().mapToLong(StepLog.Line::bytes).sum() + (s.phrase().isEmpty() ? 0 : utf8(new JsonObject(s.phrase()).encode()));
    }

    /** The UTF-8 bytes of {@code text}; none for null. */
    static long utf8(String text) {
        return text == null ? 0 : text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }

    @Override
    public Future<List<Snapshot>> timeline(String messageId) {
        return pool.preparedQuery(TIMELINE).execute(Tuple.of(messageId)).compose(rows -> {
            List<Snapshot> out = new ArrayList<>();
            for (Row r : rows) out.add(snapshot(r));
            if (out.stream().noneMatch(s -> s.outcome() == Snapshot.Outcome.FAILED)) return Future.succeededFuture(List.copyOf(out));
            return pool.preparedQuery(PHRASES).execute(Tuple.of(messageId)).map(phrases -> phrased(out, phrases));
        });
    }

    /**
     * {@code timeline} with each failed row's phrase from {@code phrases}. A phrase beside a row that did not fail, or one that is
     * not a JSON object, is left out.
     */
    private static List<Snapshot> phrased(List<Snapshot> timeline, RowSet<Row> phrases) {
        Map<String, JsonObject> byRow = new HashMap<>();
        for (Row r : phrases) {
            if (r.getValue("phrase") instanceof JsonObject phrase) byRow.put(r.getInteger("step") + "#" + r.getInteger("attempt"), phrase);
        }
        List<Snapshot> out = new ArrayList<>(timeline.size());
        for (Snapshot s : timeline) {
            JsonObject phrase = s.outcome() == Snapshot.Outcome.FAILED ? byRow.get(s.step() + "#" + s.attempt()) : null;
            out.add(phrase == null ? s : new Snapshot(s.messageId(), s.flow(), s.step(), s.attempt(), s.stepPath(), s.outcome(), s.error(), s.startedAt(),
                    s.wallNanos(), s.cpuNanos(), s.headers(), s.props(), s.keys(), s.bodyHash(), s.bodySize(), s.bodyKey(), s.versions(), s.log(), plain(phrase), s.visitId()));
        }
        return List.copyOf(out);
    }

    @Override
    public Future<Page<Found>> findByKey(String name, String value, Optional<String> after, int limit) {
        Page.requireLimit(limit);
        Future<RowSet<Row>> rows = after.isPresent()
                ? pool.preparedQuery(FIND_BY_KEY_AFTER).execute(Tuple.of(name, value, seq(after.get()), limit + 1))
                : pool.preparedQuery(FIND_BY_KEY).execute(Tuple.of(name, value, limit + 1));
        return rows.map(found -> {
            List<Found> carried = new ArrayList<>();
            long last = 0;
            for (Row r : found) {
                if (carried.size() == limit) return new Page<>(carried, Optional.of(Page.cursor(Long.toString(last))));   // the limit + 1st row: another page exists
                carried.add(new Found(r.getString(0), r.getString(2)));
                last = r.getLong(1);
            }
            return new Page<>(carried, Optional.<String>empty());
        });
    }

    @Override
    public Future<Page<Found>> findByStep(String flow, String step, Optional<String> after, int limit) {
        Page.requireLimit(limit);
        String position = after.map(Page::position).orElse(null);
        int colon = position == null ? -1 : position.indexOf(':');
        if (position != null && (colon < 0 || position.indexOf('\0') >= 0)) throw new IllegalArgumentException("not a cursor of a search by step");
        OffsetDateTime started = position == null ? null : startedAt(Long.parseLong(position.substring(0, colon)));
        // a Postgres text holds no NUL: no row has such a flow or step name
        if (flow.indexOf('\0') >= 0 || step.indexOf('\0') >= 0) return Future.succeededFuture(new Page<>(List.of(), Optional.empty()));
        Future<RowSet<Row>> rows = position == null ? pool.preparedQuery(FIND_BY_STEP).execute(Tuple.of(flow, step, limit + 1))
                : pool.preparedQuery(FIND_BY_STEP_AFTER).execute(Tuple.of(flow, step, started, position.substring(colon + 1), limit + 1));
        return rows.map(found -> {
            List<Found> passed = new ArrayList<>();
            String last = null;
            for (Row r : found) {
                if (passed.size() == limit) return new Page<>(passed, Optional.of(Page.cursor(last)));   // the limit + 1st row: another page exists
                passed.add(new Found(r.getString(0), r.getString(2)));
                last = micros(r.getOffsetDateTime(1).toInstant()) + ":" + r.getString(0);
            }
            return new Page<>(passed, Optional.<String>empty());
        });
    }

    /** {@code at} in microseconds since the epoch, the precision Postgres keeps. */
    static long micros(Instant at) {
        return Math.addExact(Math.multiplyExact(at.getEpochSecond(), 1_000_000L), at.getNano() / 1_000);
    }

    /** The earliest and the latest start a cursor of the search by step may carry: years 1 to 9999, which a timestamptz holds. */
    private static final long FIRST_MICROS = micros(Instant.parse("0001-01-01T00:00:00Z"));
    private static final long LAST_MICROS = micros(Instant.parse("9999-12-31T23:59:59.999999Z"));

    /** The start a cursor of the search by step carries, in microseconds since the epoch; one out of range is an IllegalArgumentException. */
    static OffsetDateTime startedAt(long micros) {
        if (micros < FIRST_MICROS || micros > LAST_MICROS) throw new IllegalArgumentException("not a cursor of a search by step");
        return Instant.EPOCH.plus(micros, ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }

    /** The key sequence a cursor carries; a garbled cursor is a NumberFormatException (an IllegalArgumentException). */
    private static long seq(String cursor) {
        return Long.parseLong(Page.position(cursor));
    }

    /** Commits what is queued now; completes when it is committed. */
    public Future<Void> flush() { return writer.flush(); }

    /** Snapshots whose write failed (a failed commit, a full backlog, a waiter's maxWait) since the store was opened. */
    public long failed() { return failed.get(); }

    /** Refuses further snapshots and drains what is queued. */
    @Override
    public void close() {
        writer.close();
        writer.flush().await();
    }

    // --- rows → arrays (one transaction per batch, PgBatchSink)

    /** Rows go in one order in every transaction (messages by id, step and attempt): concurrent batches never deadlock on a messages row. */
    private static Tuple messages(List<Snapshot> unordered) {
        List<Snapshot> batch = new ArrayList<>(unordered);
        batch.sort(Comparator.comparing(Snapshot::messageId).thenComparingInt(Snapshot::step).thenComparingInt(Snapshot::attempt));
        int n = batch.size();
        String[] ids = new String[n], flows = new String[n], names = new String[n], outcomes = new String[n], errors = new String[n], bodyKeys = new String[n];
        Integer[] steps = new Integer[n], attempts = new Integer[n];
        OffsetDateTime[] started = new OffsetDateTime[n];
        Long[] walls = new Long[n], cpus = new Long[n], sizes = new Long[n];
        JsonObject[] headers = new JsonObject[n], props = new JsonObject[n], keys = new JsonObject[n], versions = new JsonObject[n], logs = new JsonObject[n];
        Buffer[] hashes = new Buffer[n];
        String[] algorithms = new String[n];
        String[] visits = new String[n];
        for (int i = 0; i < n; i++) {
            Snapshot s = batch.get(i);
            ids[i] = s.messageId();
            steps[i] = s.step();
            flows[i] = s.flow();
            names[i] = s.stepPath();
            outcomes[i] = s.outcome().name().toLowerCase(Locale.ROOT);
            errors[i] = s.error().orElse(null);
            started[i] = s.startedAt().atOffset(ZoneOffset.UTC);
            walls[i] = s.wallNanos();
            cpus[i] = s.cpuNanos() == Snapshot.CPU_UNKNOWN ? null : s.cpuNanos();
            headers[i] = new JsonObject(new HashMap<>(s.headers().asMap()));
            props[i] = json(s.props().asMap());
            keys[i] = new JsonObject(new HashMap<>(s.keys().asMap()));
            hashes[i] = bytes(s.bodyHash());
            algorithms[i] = s.bodyHash().algorithm();
            bodyKeys[i] = s.bodyKey().map(PgMessageStore::text).orElse(null);
            sizes[i] = s.bodySize();
            versions[i] = new JsonObject(new HashMap<>(s.versions()));
            attempts[i] = s.attempt();
            visits[i] = s.visitId().orElse(null);
            logs[i] = s.log().equals(StepLog.EMPTY) ? null : StepLogJson.json(s.log());
        }
        return Tuple.wrap(new Object[] {ids, steps, flows, names, outcomes, errors, started, walls, cpus, headers, props, keys, hashes, algorithms, bodyKeys, sizes, versions, attempts,
                logs, visits});
    }

    /**
     * One row per (name, value, message) of the batch, at the lowest step of the batch that carried it, sorted (so
     * every transaction locks the unique key in one order and none deadlocks); a row already in the table — an earlier
     * batch's — is a no-op, so the first row written keeps its step and its place.
     */
    private static Tuple keys(List<Snapshot> batch) {
        Map<KeyRow, Integer> distinct = new TreeMap<>(KEY_ORDER);
        for (Snapshot s : batch) {
            for (Map.Entry<String, String> k : s.keys().asMap().entrySet()) distinct.merge(new KeyRow(k.getKey(), k.getValue(), s.messageId()), s.step(), Math::min);
        }
        int n = distinct.size(), i = 0;
        String[] names = new String[n], values = new String[n], ids = new String[n];
        Integer[] steps = new Integer[n];
        for (Map.Entry<KeyRow, Integer> e : distinct.entrySet()) {
            names[i] = e.getKey().name();
            values[i] = e.getKey().value();
            ids[i] = e.getKey().messageId();
            steps[i] = e.getValue();
            i++;
        }
        return Tuple.wrap(new Object[] {names, values, ids, steps});
    }

    /** One row per snapshot of the batch with a phrase, in the order of {@link #messages}. */
    private static Tuple phrases(List<Snapshot> unordered) {
        List<Snapshot> batch = new ArrayList<>();
        for (Snapshot s : unordered) if (!s.phrase().isEmpty()) batch.add(s);
        batch.sort(Comparator.comparing(Snapshot::messageId).thenComparingInt(Snapshot::step).thenComparingInt(Snapshot::attempt));
        int n = batch.size();
        String[] ids = new String[n];
        Integer[] steps = new Integer[n], attempts = new Integer[n];
        JsonObject[] phrases = new JsonObject[n];
        for (int i = 0; i < n; i++) {
            Snapshot s = batch.get(i);
            ids[i] = s.messageId();
            steps[i] = s.step();
            attempts[i] = s.attempt();
            phrases[i] = new JsonObject(s.phrase());
        }
        return Tuple.wrap(new Object[] {ids, steps, attempts, phrases});
    }

    /** Props as JSON: JSON-native values as they are, anything else by its string form (props never leave the runtime). */
    private static JsonObject json(Map<String, Object> props) {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, Object> e : props.entrySet()) {
            Object v = e.getValue();
            o.put(e.getKey(), v instanceof Number || v instanceof Boolean || v instanceof String ? v : String.valueOf(v));
        }
        return o;
    }

    // --- row → Snapshot

    private static Snapshot snapshot(Row r) {
        Long cpu = r.getLong("cpu_ns");
        // the attempt is the row's column, never its props' (a stored props attempt need not be an int)
        return new Snapshot(r.getString("id"), r.getString("flow"), r.getInteger("step"), r.getInteger("attempt"), r.getString("step_path"),
                Snapshot.Outcome.valueOf(r.getString("outcome").toUpperCase(Locale.ROOT)), Optional.ofNullable(r.getString("error")),
                r.getOffsetDateTime("started_at").toInstant(), r.getLong("wall_ns"), cpu == null ? Snapshot.CPU_UNKNOWN : cpu,
                new Headers(strings(r.getJsonObject("headers"))), new Props(r.getJsonObject("props").getMap()), new Keys(strings(r.getJsonObject("keys"))),
                new Hash(r.getString("hash_algorithm"), r.getBuffer("body_hash").getLong(0)), r.getLong("body_size"),
                Optional.ofNullable(r.getString("body_key")).map(PgMessageStore::blobKey), strings(r.getJsonObject("versions")), StepLogJson.log(r.getJsonObject("log")),
                Map.of(), Optional.ofNullable(r.getString("visit_token")));
    }

    /** {@code json} as plain maps and lists, in its order; empty for null. */
    static Map<String, Object> plain(JsonObject json) {
        if (json == null) return Map.of();
        Map<String, Object> m = new LinkedHashMap<>();
        json.forEach(e -> m.put(e.getKey(), plainValue(e.getValue())));
        return m;
    }

    private static Object plainValue(Object value) {
        if (value instanceof JsonObject o) return plain(o);
        if (value instanceof JsonArray a) return a.stream().map(PgMessageStore::plainValue).toList();
        return value;
    }

    private static Map<String, String> strings(JsonObject o) {
        Map<String, String> m = new LinkedHashMap<>();
        o.forEach(e -> m.put(e.getKey(), String.valueOf(e.getValue())));
        return m;
    }

    static Buffer bytes(Hash hash) {
        return Buffer.buffer(ByteBuffer.allocate(Long.BYTES).putLong(hash.value()).array());
    }

    /** {@code <message id>/<step>/<part>}; message ids are safe path segments, parts never contain a slash. */
    static String text(BlobKey key) {
        return key.messageId() + "/" + key.step() + "/" + key.part();
    }

    static BlobKey blobKey(String text) {
        int a = text.indexOf('/'), b = text.indexOf('/', a + 1);
        if (a < 1 || b < 0) throw new IllegalArgumentException("not a blob key: " + text);
        return new BlobKey(text.substring(0, a), Integer.parseInt(text.substring(a + 1, b)), text.substring(b + 1));
    }
}
