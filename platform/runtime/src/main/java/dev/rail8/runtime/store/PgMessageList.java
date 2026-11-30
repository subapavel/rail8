package dev.rail8.runtime.store;

import dev.rail8.core.record.Page;
import dev.rail8.runtime.pg.PgTx;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * The list of recent messages over Postgres: the messages whose arrival started in a time range, newest first, a page at a
 * time, each with its flow, status, start, duration and business keys. It reads only Postgres.
 *
 * <p>A message is listed by its arrival row (step 0) of its first attempt; a message whose arrival was not recorded (a flow's
 * recording level {@code errors} or {@code off}) is not listed. Its status is read when the page is read:
 * <ul>
 *   <li>{@link Status#FAILED} while it is parked in the DLQ;</li>
 *   <li>else {@link Status#RUNNING} while it has a work row: queued, waiting for its retry, running, held, or stopping after a cancel;</li>
 *   <li>else {@link Status#CANCELLED} when an operator cancelled it;</li>
 *   <li>else {@link Status#FAILED} when a step of its latest attempt failed (a sync or at-most-once message);</li>
 *   <li>else {@link Status#COMPLETED}, a sync or at-most-once message that is still running included, since nothing in
 *       Postgres marks such a run until a step of it fails.</li>
 * </ul>
 * Its duration runs from the start of its arrival to the end of its row that started last; its keys are those that row
 * carries. The cursor is the page's last start, in microseconds, and id. {@link #counts(Query)} counts the list's rows by the
 * same status, in one statement on a pool of its own; {@link #counts(Instant, Instant, Optional)} counts the messages of a
 * time range and a flow by it on the list's pool.
 */
public final class PgMessageList {

    /** The longest time range one query may name. */
    public static final Duration MAX_RANGE = Duration.ofDays(31);

    /** The most rows of the list {@link #counts(Query)} counts exactly; above it the counts are of its newest {@code COUNT_LIMIT + 1}. */
    public static final long COUNT_LIMIT = 2_000_000;

    /** The statement timeout Postgres applies to the statement of {@link #counts(Query)}, to its preparation and to its run. */
    public static final Duration COUNT_TIMEOUT = Duration.ofSeconds(5);

    /** Postgres's code for a statement it cancelled: by its statement timeout, or by a cancel from another session. */
    private static final String QUERY_CANCELED = "57014";

    /** Where a message stands; the admin API names it in lower case. */
    public enum Status { COMPLETED, FAILED, RUNNING, CANCELLED }

    /** A business key a listed message must carry. */
    public record Key(String name, String value) {
        public Key {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(value, "value");
        }
    }

    /**
     * What to list: the messages whose arrival started at {@code from} or later and before {@code to}, at most {@link #MAX_RANGE}
     * apart, of {@code flow}, in {@code status}, carrying {@code key} and with a recorded row of the step named {@code step} when
     * those are given. A range that is empty, reversed or too long is an {@link IllegalArgumentException}.
     */
    public record Query(Instant from, Instant to, Optional<String> flow, Optional<Status> status, Optional<Key> key, Optional<String> step) {
        public Query {
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(to, "to");
            Objects.requireNonNull(flow, "flow");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(step, "step");
            requireRange(from, to);
        }
    }

    /** A range that is empty, reversed or longer than {@link #MAX_RANGE} is an {@link IllegalArgumentException}. */
    private static void requireRange(Instant from, Instant to) {
        if (!from.isBefore(to)) throw new IllegalArgumentException("from must be before to");
        if (Duration.between(from, to).compareTo(MAX_RANGE) > 0) throw new IllegalArgumentException("the time range is longer than " + MAX_RANGE.toDays() + " days");
    }

    /** One listed message. */
    public record Listed(String id, String flow, Status status, Instant startedAt, long durationNanos, Map<String, String> keys) {
        public Listed {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(flow, "flow");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(startedAt, "startedAt");
            keys = Map.copyOf(keys);
        }
    }

    /**
     * How many of the list's rows are in each status, every status named. {@code since} empty: every row of the list was
     * counted and each number is exact. Otherwise the list has more than the limit's rows: its newest limit + 1 were counted,
     * the oldest of them arrived at {@code since}, and each number is exact for those rows and a lower bound for the list.
     * Every row that arrived later than {@code since} was counted; of those that arrived at {@code since} itself some may not
     * have been.
     */
    public record Counts(Map<Status, Long> byStatus, Optional<Instant> since) {
        public Counts {
            byStatus = Map.copyOf(byStatus);
            Objects.requireNonNull(since, "since");
        }
    }

    /**
     * Postgres ended the statement of {@link #counts(Query)}, in its preparation or in its run: by the statement timeout the
     * count sets, {@link #timeout()}, or because someone cancelled it. Which of the two, and after how long, is not known.
     */
    public static final class CountEnded extends RuntimeException {
        private final transient Duration timeout;

        CountEnded(Duration timeout, Throwable cause) {
            super("the database ended the count; the count's statement timeout is " + timeout.toSeconds() + " s", cause);
            this.timeout = timeout;
        }

        /** The statement timeout the count set. */
        public Duration timeout() {
            return timeout;
        }
    }

    /** The status of the arrival row {@code m}, by the rules of the class comment. */
    private static final String STATUS = """
            case when exists (select 1 from dlq d where d.id = m.id) then 'failed'
                 when exists (select 1 from work w where w.flow = m.flow and w.id = m.id) then 'running'
                 when exists (select 1 from audit c where c.action = 'message.cancel' and c.subject = 'message/' || m.id) then 'cancelled'
                 when exists (select 1 from messages f where f.id = m.id and f.outcome = 'failed'
                              and not exists (select 1 from messages g where g.id = m.id and g.attempt > f.attempt)) then 'failed'
                 else 'completed' end""";

    /**
     * The status by the same rules, for every row of {@code a}, the list's rows: each id that can be anything but completed is
     * read once from the DLQ, the work queue, the operators' cancels and the failed or retried rows, with what the rules need,
     * and the rows of {@code a} are joined to them once.
     */
    private static final String COUNT = """
            , e as (
              select id, bool_or(k = 1) parked, array_agg(flow) filter (where k = 2) flows, bool_or(k = 3) cancelled,
                     max(attempt) filter (where failed) failed_attempt, max(attempt) last_attempt
              from (select id, 1 k, null::text flow, null::int attempt, null::boolean failed from dlq
                    union all select id, 2, flow, null, null from work
                    union all select substr(subject, 9), 3, null, null, null from audit
                              where action = 'message.cancel' and starts_with(subject, 'message/')
                    union all select id, 4, null, attempt, outcome = 'failed' from messages
                              where outcome = 'failed' or attempt > 1) u
              group by id
            )
            select count(*) as read, min(started_at) as since,
                   count(*) filter (where status = 'failed') as failed,
                   count(*) filter (where status = 'running') as running,
                   count(*) filter (where status = 'cancelled') as cancelled
            from (select a.started_at,
                         case when e.parked then 'failed'
                              when a.flow = any (e.flows) then 'running'
                              when e.cancelled then 'cancelled'
                              when e.failed_attempt = e.last_attempt then 'failed' end status
                  from a left join e on e.id = a.id) x""";

    private final Pool pool;
    private final Pool counts;
    private final long countLimit;
    private final Duration countTimeout;

    /** The list and {@link #counts(Instant, Instant, Optional)} on {@code pool}, {@link #counts(Query)} on {@code counts}. */
    public PgMessageList(Pool pool, Pool counts) {
        this(pool, counts, COUNT_LIMIT, COUNT_TIMEOUT);
    }

    /** As {@link #PgMessageList(Pool, Pool)} with the count's limit and statement timeout given (tests): at least 1 and a second. */
    public PgMessageList(Pool pool, Pool counts, long countLimit, Duration countTimeout) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.counts = Objects.requireNonNull(counts, "counts");
        if (countLimit < 1) throw new IllegalArgumentException("countLimit must be at least 1");
        if (countTimeout.compareTo(Duration.ofSeconds(1)) < 0) throw new IllegalArgumentException("countTimeout must be at least a second");
        this.countLimit = countLimit;
        this.countTimeout = countTimeout;
    }

    /**
     * One page of {@code query}'s messages, newest first: by the start of their arrival, then by id, descending. {@code after} is
     * the previous page's {@link Page#next()} cursor, empty for the first page. A {@code limit} outside 1..{@link Page#MAX_LIMIT}
     * or a cursor this list did not hand out is an {@link IllegalArgumentException}, thrown.
     */
    public Future<Page<Listed>> list(Query query, Optional<String> after, int limit) {
        Objects.requireNonNull(query, "query");
        Page.requireLimit(limit);
        Optional<Cursor> cursor = after.map(PgMessageList::cursor);
        if (holdsNul(query)) return Future.succeededFuture(new Page<>(List.of(), Optional.empty()));
        List<Object> params = new ArrayList<>();
        StringBuilder where = condition(params, query);
        cursor.ifPresent(c -> where.append(" and (m.started_at, m.id) < (").append(param(params, c.startedAt().atOffset(ZoneOffset.UTC)))
                .append(", ").append(param(params, c.id())).append(')'));
        String status = query.status().map(s -> " where a.status = " + param(params, s.name().toLowerCase(Locale.ROOT))).orElse("");
        String sql = "select a.id, a.flow, a.started_at, a.status, l.started_at as last_started_at, l.wall_ns as last_wall_ns, l.keys as last_keys from ("
                + "select m.id, m.flow, m.started_at, " + STATUS + " as status from messages m where " + where + ") a "
                + "cross join lateral (select r.started_at, r.wall_ns, r.keys from messages r where r.id = a.id "
                + "order by r.started_at desc, r.attempt desc, r.step desc limit 1) l" + status
                + " order by a.started_at desc, a.id desc limit " + param(params, limit + 1);
        return pool.preparedQuery(sql).execute(Tuple.wrap(params)).map(rows -> {
            List<Listed> listed = new ArrayList<>();
            for (Row r : rows) {
                if (listed.size() == limit) {   // the limit + 1st row: another page exists
                    Listed last = listed.getLast();
                    return new Page<>(listed, Optional.of(Page.cursor(PgMessageStore.micros(last.startedAt()) + ":" + last.id())));
                }
                listed.add(listed(r));
            }
            return new Page<>(listed, Optional.<String>empty());
        });
    }

    /**
     * Counts the rows {@link #list} returns for {@code q} over all its pages, by their status, in one statement: the list's rows
     * newest first, at most the limit + 1 of them, each given its status by the list's rules in the same snapshot. {@code q}'s
     * status is not applied: the counts are of the list before a status is chosen. The statement runs on the counts' pool in a
     * transaction of its own, which sets READ COMMITTED, the statement timeout and a plan made for each request's values; those
     * settings end with it. A range the list refuses is the same {@link IllegalArgumentException}, thrown by the query; a text
     * with a NUL counts nothing, as the list's page is empty. Fails with {@link CountEnded} when Postgres ended the statement, in
     * its preparation or in its run, with the pool's refusal ({@link PgTx#acquire}) when no connection was had, and with any
     * other failure as it was.
     */
    public Future<Counts> counts(Query q) {
        Objects.requireNonNull(q, "q");
        if (holdsNul(q)) return Future.succeededFuture(new Counts(tally(0, 0, 0, 0), Optional.empty()));
        List<Object> params = new ArrayList<>();
        StringBuilder where = condition(params, q);
        String sql = "with a as (select m.id, m.flow, m.started_at from messages m where " + where
                + " order by m.started_at desc, m.id desc limit " + param(params, countLimit + 1) + ")" + COUNT;
        String settings = "set transaction isolation level read committed; set local statement_timeout = '" + countTimeout.toMillis()
                + "ms'; set local plan_cache_mode = force_custom_plan";
        return PgTx.inTransaction(counts, conn -> conn.query(settings).execute().compose(set -> conn.preparedQuery(sql).execute(Tuple.wrap(params))))
                .<Counts>map(rows -> {
                    Row r = rows.iterator().next();
                    long read = r.getLong("read");
                    long failed = r.getLong("failed");
                    long running = r.getLong("running");
                    long cancelled = r.getLong("cancelled");
                    Optional<Instant> since = read > countLimit ? Optional.of(r.getOffsetDateTime("since").toInstant()) : Optional.empty();
                    return new Counts(tally(read - failed - running - cancelled, failed, running, cancelled), since);
                })
                .recover(failed -> Future.failedFuture(failed instanceof PgException pg && QUERY_CANCELED.equals(pg.getSqlState())
                        ? new CountEnded(countTimeout, failed) : failed));
    }

    private static Map<Status, Long> tally(long completed, long failed, long running, long cancelled) {
        return Map.of(Status.COMPLETED, completed, Status.FAILED, failed, Status.RUNNING, running, Status.CANCELLED, cancelled);
    }

    /**
     * How many messages are in each status, every status named and counted from 0: the messages whose arrival started at
     * {@code from} or later and before {@code to}, of {@code flow} when it is given, as {@link #list} lists them. A range that
     * is empty, reversed or longer than {@link #MAX_RANGE} is an {@link IllegalArgumentException}, thrown.
     */
    public Future<Map<Status, Long>> counts(Instant from, Instant to, Optional<String> flow) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        Objects.requireNonNull(flow, "flow");
        requireRange(from, to);
        Map<Status, Long> counts = new EnumMap<>(Status.class);
        for (Status s : Status.values()) counts.put(s, 0L);
        if (flow.isPresent() && flow.get().indexOf('\0') >= 0) return Future.succeededFuture(counts);   // a Postgres text holds no NUL
        List<Object> params = new ArrayList<>();
        StringBuilder where = arrivals(params, from, to, flow);
        String sql = "select a.status, count(*) as n from (select " + STATUS + " as status from messages m where " + where + ") a group by a.status";
        return pool.preparedQuery(sql).execute(Tuple.wrap(params)).map(rows -> {
            for (Row r : rows) counts.put(Status.valueOf(r.getString("status").toUpperCase(Locale.ROOT)), r.getLong("n"));
            return counts;
        });
    }

    /** Whether {@code query} names a flow, key or step with a NUL: a Postgres text holds none, so no row has it. */
    private static boolean holdsNul(Query query) {
        return Stream.of(query.flow(), query.step(), query.key().map(Key::name), query.key().map(Key::value))
                .anyMatch(text -> text.isPresent() && text.get().indexOf('\0') >= 0);
    }

    /**
     * The list's condition on the arrival rows {@code m} for {@code query}, the one both {@link #list} and {@link #counts(Query)}
     * read by: its range, flow, key and step, neither a page's cursor nor the status; its values are added to {@code params}.
     */
    private static StringBuilder condition(List<Object> params, Query query) {
        StringBuilder where = arrivals(params, query.from(), query.to(), query.flow());
        query.key().ifPresent(key -> where.append(" and exists (select 1 from message_keys k where k.name = ").append(param(params, key.name()))
                .append(" and k.value = ").append(param(params, key.value())).append(" and k.message_id = m.id)"));
        query.step().ifPresent(step -> where.append(" and exists (select 1 from messages s where s.id = m.id and s.step_name = ").append(param(params, step)).append(')'));
        return where;
    }

    /**
     * The condition on the arrival rows {@code m} of first attempts that started at {@code from} or later and before {@code to},
     * of {@code flow} when it is given; its values are added to {@code params}.
     */
    private static StringBuilder arrivals(List<Object> params, Instant from, Instant to, Optional<String> flow) {
        StringBuilder where = new StringBuilder("m.step = 0 and m.attempt = 1 and m.started_at >= ").append(param(params, from.atOffset(ZoneOffset.UTC)))
                .append(" and m.started_at < ").append(param(params, to.atOffset(ZoneOffset.UTC)));
        flow.ifPresent(f -> where.append(" and m.flow = ").append(param(params, f)).append(" and m.step_name = 'ingress'"));
        return where;
    }

    private static Listed listed(Row r) {
        Instant started = r.getOffsetDateTime("started_at").toInstant();
        Instant lastStarted = r.getOffsetDateTime("last_started_at").toInstant();
        long duration = Math.max(0, Duration.between(started, lastStarted).toNanos() + r.getLong("last_wall_ns"));
        Map<String, String> keys = new LinkedHashMap<>();
        JsonObject carried = r.getJsonObject("last_keys");
        carried.forEach(e -> keys.put(e.getKey(), String.valueOf(e.getValue())));
        return new Listed(r.getString("id"), r.getString("flow"), Status.valueOf(r.getString("status").toUpperCase(Locale.ROOT)), started, duration, keys);
    }

    /** Adds {@code value} to {@code params} and answers its placeholder. */
    private static String param(List<Object> params, Object value) {
        params.add(value);
        return "$" + params.size();
    }

    private record Cursor(Instant startedAt, String id) {}

    /** The start and id a cursor carries; anything else is an IllegalArgumentException. */
    private static Cursor cursor(String cursor) {
        String position = Page.position(cursor);
        int colon = position.indexOf(':');
        if (colon < 0 || position.indexOf('\0') >= 0) throw new IllegalArgumentException("not a cursor of the list of messages");
        try {
            return new Cursor(PgMessageStore.startedAt(Long.parseLong(position.substring(0, colon))).toInstant(), position.substring(colon + 1));
        } catch (IllegalArgumentException garbled) {   // a start that is not a number, or out of range
            throw new IllegalArgumentException("not a cursor of the list of messages", garbled);
        }
    }
}
