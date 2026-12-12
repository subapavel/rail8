package dev.rail8.runtime.store;

import dev.rail8.api.BlobKey;
import dev.rail8.api.Body;
import dev.rail8.api.Timer;
import dev.rail8.core.record.Page;
import dev.rail8.core.record.VisitSink;
import dev.rail8.runtime.blob.RemoteBodies;
import dev.rail8.runtime.blob.TieredBlobStore;
import dev.rail8.runtime.journal.Journal;
import dev.rail8.runtime.journal.JournalRef;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** The execution catalog. Delivery offers observations without waiting for a database connection. */
public final class PgVisits implements VisitSink, AutoCloseable {
    private static final String INSERT_VISIT = """
            insert into trace_visits(id,execution,flow,message_id,output_message,ordinal,step,path,kind,started_at,duration_ns,outcome,discarded,cause)
            values ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14) on conflict (id) do nothing
            """;
    private static final String BELONGS = """
            (v.message_id=$1 or v.output_message=$1 or exists
              (select 1 from trace_executions e where e.id=v.execution and e.message_id=$1))
            """;
    private static final String MATCH = """
            where v.id=$3 and ((v.execution=$2) or (v.execution is null and $2='arrival' and exists
              (select 1 from messages m where m.id=$1 and m.step=0 and m.visit_token=v.id))) and
            """ + BELONGS;
    private static final String EXECUTIONS = """
            select e.*, t.ended_at, t.outcome, t.cause from trace_executions e left join trace_terminals t on t.execution=e.id
            where e.id in (select id from trace_executions where message_id=$1
                         union select execution from trace_visits where message_id=$1
                         union select execution from trace_visits where output_message=$1)
            order by e.started_at,e.id limit 200
            """;

    public record Setting(Level level, Instant expires) {
        Level at(Instant at) { return level == Level.TRACE && !at.isBefore(expires) ? Level.ERROR : level; }
    }

    private final Pool pool;
    private final Journal journal;
    private final RemoteBodies remote;
    private record Receipt(BlobKey key, TieredBlobStore.Physical generation) {}
    private final Map<String, Receipt> receipts = new HashMap<>();
    private volatile Map<String, Setting> levels;
    private boolean closed;
    private Timer.Cancellable refresh;
    private VisitRetention retention;
    private final TraceWriter baseline = new TraceWriter(1024, 4L << 20);
    private final TraceWriter boundaries = new TraceWriter(512, 2L << 20);
    private final TraceWriter details = new TraceWriter(1024, 16L << 20);

    public PgVisits(Pool pool, Journal journal, RemoteBodies remote, Map<String, Setting> levels) {
        this.pool = pool;
        this.journal = journal;
        this.remote = remote;
        this.levels = Map.copyOf(levels);
    }

    public synchronized void expire(Retention.Config config, java.time.Clock clock, Timer timer) {
        retention = new VisitRetention(pool, journal, config, clock, timer);
        retention.start();
    }

    /** Refreshes flow settings off the message path. A running execution already owns its resolved level. */
    public synchronized Future<Void> followLevels(Timer timer) {
        if (closed) return Future.succeededFuture();
        return pool.query("select flow,level,expires_at from trace_levels order by flow limit 10001").execute().onSuccess(rows -> {
            if (rows.size() > 10000) return;
            Map<String, Setting> found = new HashMap<>();
            for (Row r : rows) {
                var expires = r.getOffsetDateTime("expires_at");
                found.put(r.getString("flow"), new Setting(Level.valueOf(r.getString("level")), expires == null ? Instant.MAX : expires.toInstant()));
            }
            levels = Map.copyOf(found);
        }).onComplete(done -> {
            synchronized (this) {
                if (!closed) refresh = timer.schedule(Duration.ofSeconds(1), () -> followLevels(timer));
            }
        }).mapEmpty();
    }

    @Override public Level level(String flow, Instant at) {
        Setting setting = levels.get(flow);
        return setting == null ? Level.ERROR : setting.at(at);
    }

    @Override public void start(Start s) {
        var deployment = new JsonObject(new HashMap<>(s.versions()));
        boundaries.offer(128 + PgMessageStore.utf8(s.id()) + PgMessageStore.utf8(s.message()) + PgMessageStore.utf8(s.flow())
                + deployment.toBuffer().length(), () -> pool.preparedQuery("""
                insert into trace_executions(id,message_id,flow,deployment,attempt,level,started_at)
                values ($1,$2,$3,$4,$5,$6,$7) on conflict (id) do nothing
                """).execute(Tuple.of(s.id(), s.message(), s.flow(), deployment, s.attempt(), s.level().name(), s.at().atOffset(ZoneOffset.UTC))).await());
    }

    @Override public void terminal(Terminal t) {
        boundaries.offer(96 + PgMessageStore.utf8(t.execution()) + PgMessageStore.utf8(t.cause().orElse(null)), () -> pool.preparedQuery("""
                insert into trace_terminals(execution,ended_at,outcome,cause) values ($1,$2,$3,$4) on conflict do nothing
                """).execute(Tuple.of(t.execution(), t.at().atOffset(ZoneOffset.UTC), t.outcome(), t.cause().orElse(null))).await());
    }

    /** Identifies the physical record selected by the admitting transaction. */
    public synchronized void receipt(String token, Body body) {
        if (receipts.size() < 512) TieredBlobStore.generationOf(body, journal).ifPresent(ref ->
                receipts.putIfAbsent(token, new Receipt(body.key(), ref)));
    }

    @Override public void arrival(Arrival a) {
        Receipt forced;
        synchronized (this) { forced = receipts.remove(a.id()); }
        boolean eligible = forced != null && a.input().flatMap(Side::body)
                .filter(body -> body.key().equals(forced.key()) && body.size() <= 8L << 20).isPresent();
        record(new Visit(a.id(), null, a.flow(), 0, a.message(), 0, "", "arrival", a.at(), 0, "ingress", Optional.empty(), false,
                Optional.empty(), dev.rail8.core.record.StepLog.EMPTY, a.input(), Optional.empty()), eligible ? forced : null);
    }

    @Override public void visit(Visit v) { record(v, null); }

    private void record(Visit v, Receipt arrival) {
        String child = v.forwardedMessage().filter(message -> !message.equals(v.message())).orElse(null);
        var fields = Tuple.of(v.id(), v.execution(), v.flow(), v.message(), child, v.ordinal(), v.step(), v.path(), v.type(),
                v.at().atOffset(ZoneOffset.UTC), v.durationNanos(), v.outcome(), v.discarded(), v.cause().orElse(null));
        long weight = 128 + PgMessageStore.utf8(v.id()) + PgMessageStore.utf8(v.execution()) + PgMessageStore.utf8(v.flow())
                + PgMessageStore.utf8(v.message()) + PgMessageStore.utf8(child) + PgMessageStore.utf8(v.path())
                + PgMessageStore.utf8(v.type()) + PgMessageStore.utf8(v.cause().orElse(null));
        var input = v.input().map(PgVisits::descriptor).orElse(null);
        var output = v.output().map(PgVisits::descriptor).orElse(null);
        Receipt first = arrival == null ? generation(v.input()) : arrival;
        Receipt last = generation(v.output());
        var log = StepLogJson.json(v.log());
        baseline.offer(weight, () -> pool.preparedQuery(INSERT_VISIT).execute(fields).await());
        long size = weight + log.toBuffer().length() + encoded(input) + encoded(output);
        String visit = v.id();
        details.offer(v.execution(), size, () -> writeDetails(fields, visit, input, output, log, first, last));
    }

    private Receipt generation(Optional<Side> side) {
        return side.filter(s -> "eligible".equals(s.availability()) && s.size() <= 8L << 20).flatMap(Side::body)
                .flatMap(body -> TieredBlobStore.generationOf(body, journal).map(ref -> new Receipt(body.key(), ref))).orElse(null);
    }

    private void writeDetails(Tuple fields, String visit, JsonObject input, JsonObject output, JsonObject log, Receipt first, Receipt last) {
        var conn = pool.getConnection().await();
        try {
            var tx = conn.begin().await();
            try {
                conn.preparedQuery(INSERT_VISIT).execute(fields).await();
                var existing = conn.preparedQuery("select 1 from trace_details where visit=$1").execute(Tuple.of(visit)).await();
                if (existing.size() == 0) {
                    Long inputVersion = captureSide(conn, input, first);
                    Long outputVersion = captureSide(conn, output, last);
                    conn.preparedQuery("""
                            insert into trace_details(visit,input,output,log,input_version,output_version) values ($1,$2,$3,$4,$5,$6)
                            on conflict do nothing
                            """).execute(Tuple.of(visit, input, output, log, inputVersion, outputVersion)).await();
                }
                tx.commit().await();
            } catch (RuntimeException failure) {
                tx.rollback().await();
                throw failure;
            }
        } finally {
            conn.close().await();
        }
    }

    private Long captureSide(SqlConnection conn, JsonObject descriptor, Receipt receipt) {
        if (receipt == null) return null;
        Long version = capture(conn, receipt);
        descriptor.put("availability", version == null ? "failed-capture" : "verified");
        return version;
    }

    private Long capture(SqlConnection conn, Receipt source) {
        var physical = source.generation().ref();
        var location = Tuple.of(journal.node(), journal.traceId(), physical.segment(), physical.position());
        var existing = conn.preparedQuery("""
                select id from trace_versions where node=$1 and journal_id=$2 and source_segment=$3 and source_position=$4
                for key share
                """).execute(location).await();
        if (existing.size() == 1) return existing.iterator().next().getLong(0);
        long id = conn.query("select nextval(pg_get_serial_sequence('trace_versions','id'))").execute().await().iterator().next().getLong(0);
        conn.preparedQuery("select pg_advisory_xact_lock($1::bigint)").execute(Tuple.of(-id)).await();
        JournalRef ref;
        try {
            ref = journal.copyTrace(id, physical);
        } catch (IOException | UnsupportedOperationException unavailable) {
            return null;
        }
        var key = source.key();
        var stored = conn.preparedQuery("""
                insert into trace_versions(id,node,journal_id,segment,position,length,body_id,step,part,source_segment,source_position,tenant_key)
                overriding system value values ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12)
                on conflict (node,journal_id,source_segment,source_position) do update set node=excluded.node returning id
                """).execute(Tuple.of(id, journal.node(), journal.traceId(), ref.segment(), ref.position(), ref.length(),
                        key.messageId(), key.step(), key.part(), physical.segment(), physical.position(), source.generation().tenantKey())).await();
        return stored.iterator().next().getLong(0);
    }

    private static int encoded(JsonObject json) { return json == null ? 0 : json.toBuffer().length(); }

    private static JsonObject descriptor(Side side) {
        return new JsonObject().put("role", side.role()).put("message", side.message()).put("headers", side.headers())
                .put("properties", side.properties()).put("mediaType", side.mediaType()).put("size", side.size())
                .put("incomplete", side.incomplete()).put("availability", side.availability().equals("eligible") ? "unavailable" : side.availability());
    }

    public JsonArray executions(String message) {
        var items = new JsonArray();
        for (Row r : pool.preparedQuery(EXECUTIONS).execute(Tuple.of(message)).await()) items.add(execution(r));
        return items;
    }

    public Page<JsonObject> search(PgMessageList.Query range, Optional<String> after, int limit) {
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("execution limit must be 1..200");
        String flow = range.flow().orElseThrow(() -> new IllegalArgumentException("an execution search requires a flow"));
        String cursor = after.map(Page::position).orElse("");
        int split = cursor.indexOf('/');
        if (!cursor.isEmpty() && split < 0) throw new IllegalArgumentException("invalid execution cursor");
        Instant at = cursor.isEmpty() ? range.to() : Instant.parse(cursor.substring(0, split));
        String id = cursor.isEmpty() ? "" : cursor.substring(split + 1);
        var sql = """
                select e.*,t.ended_at,t.outcome,t.cause from trace_executions e left join trace_terminals t on t.execution=e.id
                where e.flow=$1 and e.started_at >= $2 and e.started_at < $3 and (e.started_at,e.id) < ($4,$5)
                order by e.started_at desc,e.id desc limit $6
                """;
        var rows = pool.preparedQuery(sql).execute(Tuple.of(flow, range.from().atOffset(ZoneOffset.UTC), range.to().atOffset(ZoneOffset.UTC),
                at.atOffset(ZoneOffset.UTC), id, limit + 1)).await();
        List<JsonObject> items = new ArrayList<>();
        for (Row r : rows) items.add(execution(r));
        if (items.size() <= limit) return new Page<>(items, Optional.empty());
        items.removeLast();
        var last = items.getLast();
        return new Page<>(items, Optional.of(Page.cursor(last.getString("startedAt") + "/" + last.getString("id"))));
    }

    public Map<String, String> linked(String message, List<String> tokens) {
        if (tokens.isEmpty()) return Map.of();
        var matches = new HashMap<String, String>();
        String sql = "select v.id,coalesce(v.execution,'arrival') as execution from trace_visits v "
                + "join messages m on m.visit_token=v.id where m.id=$1 and v.id=any($2::text[]) and " + BELONGS;
        var parameters = Tuple.tuple().addString(message).addArrayOfString(tokens.toArray(String[]::new));
        for (Row r : pool.preparedQuery(sql).execute(parameters).await()) {
            matches.put(r.getString("id"), r.getString("execution"));
        }
        return matches;
    }

    private static JsonObject execution(Row r) {
        var json = new JsonObject().put("id", r.getString("id")).put("message", r.getString("message_id"))
                .put("flow", r.getString("flow")).put("deployment", r.getJsonObject("deployment")).put("attempt", r.getInteger("attempt"))
                .put("level", r.getString("level")).put("startedAt", r.getOffsetDateTime("started_at").toInstant().toString());
        var end = r.getOffsetDateTime("ended_at");
        return json.put("terminal", end == null ? null : new JsonObject().put("at", end.toInstant().toString())
                .put("outcome", r.getString("outcome")).put("cause", r.getString("cause")));
    }

    public Page<JsonObject> visits(String message, String execution, Optional<String> after, int limit) {
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("visit limit must be 1..200");
        long ordinal = after.map(Page::position).map(Long::parseLong).orElse(-1L);
        List<JsonObject> items = new ArrayList<>();
        var sql = "select v.* from trace_visits v where v.execution=$2 and v.ordinal>$3 and " + BELONGS + " order by v.ordinal limit $4";
        for (Row r : pool.preparedQuery(sql).execute(Tuple.of(message, execution, ordinal, limit + 1)).await()) items.add(summary(r));
        var next = items.size() > limit ? Optional.of(Page.cursor(items.get(limit - 1).getLong("ordinal").toString())) : Optional.<String>empty();
        return new Page<>(items.subList(0, Math.min(limit, items.size())), next);
    }

    private static JsonObject summary(Row r) {
        return new JsonObject().put("id", r.getString("id")).put("ordinal", r.getLong("ordinal")).put("step", r.getInteger("step"))
                .put("type", r.getString("kind")).put("path", r.getString("path")).put("message", r.getString("message_id"))
                .put("startedAt", r.getOffsetDateTime("started_at").toInstant().toString()).put("durationNanos", r.getLong("duration_ns"))
                .put("outcome", r.getString("outcome")).put("discarded", r.getBoolean("discarded"));
    }

    public Optional<JsonObject> observation(String message, String execution, String visit) {
        String sql = """
                select v.*,d.input,d.output,d.log,
                    i.id is not null and ik.key_id is null as input_lost,
                    o.id is not null and ok.key_id is null as output_lost
                from trace_visits v left join trace_details d on d.visit=v.id
                left join trace_versions i on i.id=d.input_version left join journal_keys ik on ik.key_id=i.tenant_key
                left join trace_versions o on o.id=d.output_version left join journal_keys ok on ok.key_id=o.tenant_key
                """ + MATCH;
        for (Row r : pool.preparedQuery(sql).execute(Tuple.of(message, execution, visit)).await()) {
            JsonObject row = summary(r).put("cause", r.getString("cause")).put("log", r.getJsonObject("log"));
            for (String side : List.of("input", "output")) {
                var descriptor = r.getJsonObject(side);
                if (descriptor != null) {
                    if (r.getBoolean(side + "_lost")) descriptor.put("availability", "lost");
                    row.put(side, descriptor);
                }
            }
            return Optional.of(row);
        }
        return Optional.empty();
    }

    public record Payload(String flow, int attempt, int step, String mediaType, long size, BlobKey key, String owner,
                          UUID journal, JournalRef ref, boolean lost) {}

    public JsonObject omissions() {
        return new JsonObject().put("boundaries", boundaries.omitted()).put("visits", baseline.omitted()).put("details", details.omitted())
                .put("queuedDetails", details.count()).put("queuedDetailBytes", details.weight());
    }

    public Optional<Payload> payload(String message, String execution, String visit, String side) {
        if (!side.equals("input") && !side.equals("output")) throw new IllegalArgumentException("side must be input or output");
        if ("historical".equals(execution)) return Optional.empty();
        String sql = """
                select v.flow,v.step as visit_step,coalesce(e.attempt,1) as attempt,d.%1$s as descriptor,b.*,k.key_id is null as lost
                from trace_visits v join trace_details d on d.visit=v.id join trace_versions b on b.id=d.%1$s_version
                left join journal_keys k on k.key_id=b.tenant_key
                left join trace_executions e on e.id=v.execution
                """.formatted(side) + MATCH;
        for (Row r : pool.preparedQuery(sql).execute(Tuple.of(message, execution, visit)).await()) {
            var descriptor = r.getJsonObject("descriptor");
            if (!"verified".equals(descriptor.getString("availability"))) return Optional.empty();
            return Optional.of(new Payload(r.getString("flow"), r.getInteger("attempt"), r.getInteger("visit_step"),
                    descriptor.getString("mediaType"), descriptor.getLong("size"),
                    new BlobKey(r.getString("body_id"), r.getInteger("step"), r.getString("part")), r.getString("node"),
                    r.getUUID("journal_id"), new JournalRef(r.getLong("segment"), r.getLong("position"), r.getLong("length")), r.getBoolean("lost")));
        }
        return Optional.empty();
    }

    public byte[] read(Payload p, Runnable audit) throws IOException {
        audit.run();
        if (p.lost()) throw new java.nio.file.NoSuchFileException("capture key has been shredded");
        if (p.size < 0 || p.size > 8L << 20) throw new IOException("invalid capture size");
        try (InputStream stream = journal.node().equals(p.owner) && journal.traceId().equals(p.journal)
                ? journal.stream(p.ref, p.key, journal.traceRaw(p.ref))
                : remote.open(p.key, p.owner, p.journal, p.ref)) {
            var bytes = stream.readNBytes(Math.toIntExact(p.size) + 1);
            if (bytes.length != p.size) throw new IOException("incomplete capture");
            return bytes;
        }
    }

    @Override public void close() {
        VisitRetention expiry;
        synchronized (this) {
            closed = true;
            expiry = retention;
            if (refresh != null) refresh.cancel();
        }
        if (expiry != null) expiry.close();
        baseline.close();
        boundaries.close();
        details.close();
        pool.close().await();
    }
}
