package dev.rail8.runtime.copies;

import dev.rail8.runtime.pg.PgTx;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The copies' rows in Postgres, on the copies' own pool: its sessions carry {@code statement_timeout} and {@code lock_timeout}, and
 * a statement or a lock that waits past them, like a pool that has no connection to give, is 503 {@code busy}. A read runs in one
 * read-only snapshot, a write in one transaction.
 */
final class PgCopyRows implements CopyRows {

    private static final String COPY = "select c.id, c.repository, c.owner_id, u.name, u.blocked_at is not null, c.branch, c.head, c.upstream,"
            + " c.fetched_at, c.rev, c.changed, c.bytes, hf.name, hb.name, c.handed_at, c.created_at, c.touched_at from copies c"
            + " join users u on u.id = c.owner_id left join users hf on hf.id = c.handed_from left join users hb on hb.id = c.handed_by";
    private static final String BY_ID = COPY + " where c.id = $1";
    private static final String LOCK = COPY + " where c.id = $1 for update of c";
    private static final String OF = COPY + " where c.repository = $1 and c.owner_id = $2";
    private static final String LIST = COPY + " where ($1::text is null or c.repository = $1) and ($2::text is null or u.name = $2)"
            + " and ($3::text is null or (c.repository collate \"C\", u.name collate \"C\", c.id) > ($3::text collate \"C\", $4::text collate \"C\", $5::bigint))"
            + " order by c.repository collate \"C\", u.name collate \"C\", c.id limit $6";
    private static final String BY_REPOSITORY = "select repository, sum(bytes)::bigint from copies group by repository";
    private static final String POOL = "select p.state, p.base, p.folder, p.branch, p.set_by, u.name, p.set_at, p.copies, p.bytes, p.minute_from,"
            + " p.minute_bytes, p.hour_from, p.hour_bytes from copy_pool p join users u on u.id = p.set_by";
    private static final String LOCK_POOL = POOL + " for update of p";
    private static final String MAKE_RATE = "insert into copy_rates (owner_id, minute_from) values ($1, $2) on conflict (owner_id) do nothing";
    private static final String LOCK_RATE = "select owner_id, minute_from, saves, bytes from copy_rates where owner_id = $1 for update";
    private static final String FILE = "select copy_id, path, blob, base, coalesce(octet_length(content), 0) from copy_files";
    private static final String FILES = FILE + " where copy_id = $1 order by path collate \"C\"";
    private static final String FILES_OF = FILE + " where copy_id = any($1::bigint[]) order by copy_id, path collate \"C\"";
    private static final String FILES_AT = FILE + " where copy_id = $1 and path = any($2::text[]) order by path collate \"C\"";
    private static final String FILES_UNDER = FILE + " where copy_id = $1 and starts_with(path, $2) order by path collate \"C\"";
    private static final String CONTENTS = "select path, content from copy_files where copy_id = $1 and path = any($2::text[]) and content is not null";
    private static final String COUNT_OF = "select count(*) from copies where owner_id = $1";
    private static final String INSERT = "insert into copies (repository, owner_id, branch, head, upstream, fetched_at, rev, changed, bytes, created_at,"
            + " touched_at) values ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11) returning id";
    private static final String PUT = "insert into copy_files (copy_id, path, content, blob, base) values ($1, $2, $3, $4, $5)"
            + " on conflict (copy_id, path) do update set content = excluded.content, blob = excluded.blob, base = excluded.base";
    private static final String DELETE = "delete from copy_files where copy_id = $1 and path = $2";
    private static final String UPDATE = "update copies set rev = $2, changed = $3, bytes = $4, touched_at = $5 where id = $1";
    private static final String UPDATE_RATE = "update copy_rates set minute_from = $2, saves = $3, bytes = $4 where owner_id = $1";
    private static final String UPDATE_POOL = "update copy_pool set copies = $1, bytes = $2, minute_from = $3, minute_bytes = $4, hour_from = $5,"
            + " hour_bytes = $6";
    private static final String SET_POOL = "insert into copy_pool (state, base, folder, branch, set_by, set_at, minute_from, hour_from)"
            + " values ($1, $2, $3, $4, $5, $6, $6, $6) on conflict (id) do update set state = excluded.state, base = excluded.base,"
            + " folder = excluded.folder, branch = excluded.branch, set_by = excluded.set_by, set_at = excluded.set_at";
    private static final String REMOVE = "delete from copies where id = $1";
    private static final String AUDIT = "insert into audit (at, actor, action, subject, detail, user_id, via, credential)"
            + " values ($1, $2, $3, $4, $5, $6, $7, $8)";

    private final Pool pool;
    private final Clock clock;

    /**
     * @param pool the copies' own pool
     * @param clock the node's clock: the instant of each audit row
     */
    PgCopyRows(Pool pool, Clock clock) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public <T> T read(Work<Reader, T> work) throws CopyRefused {
        return transaction(true, connection -> work.run(new Statements(connection)));
    }

    @Override
    public <T> T write(Work<Writer, T> work) throws CopyRefused {
        return transaction(false, connection -> work.run(new Statements(connection)));
    }

    private <T> T transaction(boolean readOnly, Work<SqlConnection, T> work) throws CopyRefused {
        SqlConnection connection;
        try {
            connection = PgTx.acquire(pool).await();
        } catch (RuntimeException refused) {
            if (PgTx.refusedByThePool(refused)) throw CopyRefused.busy("with the database of working copies");
            throw refused;
        }
        try {
            Transaction tx = awaited(connection.begin());
            T result;
            try {
                if (readOnly) awaited(connection.query("set transaction isolation level repeatable read, read only").execute());
                result = work.run(connection);
            } catch (CopyRefused | RuntimeException | Error failed) {
                try {
                    tx.rollback().await();
                } catch (RuntimeException ignored) {
                    // the connection is closed below; the failure that ended the work is the answer
                }
                throw failed;
            }
            awaited(tx.commit());
            return result;
        } catch (Busy busy) {
            throw CopyRefused.busy("with the database of working copies");
        } finally {
            connection.close();
        }
    }

    /** {@code future}'s result, a statement on a connection; one that waited past a timeout for a lock or to end is {@link Busy}. */
    private static <T> T awaited(Future<T> future) {
        try {
            return future.await();
        } catch (PgException e) {
            if ("55P03".equals(e.getSqlState()) || "57014".equals(e.getSqlState())) throw new Busy(e);
            throw e;
        }
    }

    /** A statement or lock past its timeout, or a pool with no connection to give. */
    private static final class Busy extends RuntimeException {
        Busy(Throwable cause) {
            super(cause.getMessage(), cause, false, false);
        }
    }

    private static OffsetDateTime time(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant instant(Row row, int column) {
        OffsetDateTime at = row.getOffsetDateTime(column);
        return at == null ? null : at.toInstant();
    }

    private static CopyRow copyRow(Row r) {
        return new CopyRow(r.getLong(0), r.getString(1), r.getLong(2), r.getString(3), r.getBoolean(4), r.getString(5), r.getString(6), r.getString(7),
                instant(r, 8), r.getLong(9), r.getInteger(10), r.getLong(11), Optional.ofNullable(r.getString(12)), Optional.ofNullable(r.getString(13)),
                Optional.ofNullable(instant(r, 14)), instant(r, 15), instant(r, 16));
    }

    private static PoolRow poolRow(Row r) {
        PoolState.State state = PoolState.State.byId(r.getString(0)).orElseThrow(() -> new IllegalStateException("copy_pool.state " + r.getString(0)));
        return new PoolRow(state, r.getString(1), r.getString(2), r.getString(3), r.getLong(4), r.getString(5), instant(r, 6), r.getInteger(7),
                r.getLong(8), instant(r, 9), r.getLong(10), instant(r, 11), r.getLong(12));
    }

    private static FileRow fileRow(Row r) {
        return new FileRow(r.getString(1), Optional.ofNullable(r.getString(2)), Optional.ofNullable(r.getString(3)), r.getLong(4));
    }

    /** The statements of one transaction on one connection. */
    private final class Statements implements Writer {

        private final SqlConnection connection;

        Statements(SqlConnection connection) {
            this.connection = connection;
        }

        private RowSet<Row> run(String sql, Tuple values) {
            return awaited(connection.preparedQuery(sql).execute(values));
        }

        private Optional<CopyRow> one(String sql, Tuple values) {
            RowSet<Row> rows = run(sql, values);
            return rows.size() == 0 ? Optional.empty() : Optional.of(copyRow(rows.iterator().next()));
        }

        private List<FileRow> files(String sql, Tuple values) {
            List<FileRow> files = new ArrayList<>();
            for (Row row : run(sql, values)) files.add(fileRow(row));
            return files;
        }

        private Optional<PoolRow> pool(String sql) {
            RowSet<Row> rows = run(sql, Tuple.tuple());
            return rows.size() == 0 ? Optional.empty() : Optional.of(poolRow(rows.iterator().next()));
        }

        @Override
        public Optional<PoolRow> pool() {
            return pool(POOL);
        }

        @Override
        public Optional<CopyRow> copy(long id) {
            return one(BY_ID, Tuple.of(id));
        }

        @Override
        public Optional<CopyRow> copyOf(String repository, long owner) {
            return one(OF, Tuple.of(repository, owner));
        }

        @Override
        public List<CopyRow> copies(Optional<String> repository, Optional<String> owner, Optional<ListKey> after, int limit) {
            List<CopyRow> copies = new ArrayList<>();
            Tuple values = Tuple.tuple().addString(repository.orElse(null)).addString(owner.orElse(null))
                    .addString(after.map(ListKey::repository).orElse(null)).addString(after.map(ListKey::owner).orElse(null))
                    .addLong(after.map(ListKey::id).orElse(null)).addInteger(limit);
            for (Row row : run(LIST, values)) copies.add(copyRow(row));
            return copies;
        }

        @Override
        public Map<String, Long> bytesByRepository() {
            Map<String, Long> bytes = new HashMap<>();
            for (Row row : run(BY_REPOSITORY, Tuple.tuple())) bytes.put(row.getString(0), row.getLong(1));
            return bytes;
        }

        @Override
        public List<FileRow> files(long copy) {
            return files(FILES, Tuple.of(copy));
        }

        @Override
        public Map<Long, List<FileRow>> files(Collection<Long> copies) {
            Map<Long, List<FileRow>> files = new LinkedHashMap<>();
            if (copies.isEmpty()) return files;
            for (Row row : run(FILES_OF, Tuple.tuple().addArrayOfLong(copies.toArray(Long[]::new)))) {
                files.computeIfAbsent(row.getLong(0), id -> new ArrayList<>()).add(fileRow(row));
            }
            return files;
        }

        @Override
        public List<FileRow> files(long copy, Collection<String> paths) {
            if (paths.isEmpty()) return List.of();
            return files(FILES_AT, Tuple.tuple().addLong(copy).addArrayOfString(paths.toArray(String[]::new)));
        }

        @Override
        public List<FileRow> filesUnder(long copy, String prefix) {
            return files(FILES_UNDER, Tuple.of(copy, prefix));
        }

        @Override
        public Map<String, byte[]> contents(long copy, Collection<String> paths) {
            Map<String, byte[]> contents = new HashMap<>();
            if (paths.isEmpty()) return contents;
            for (Row row : run(CONTENTS, Tuple.tuple().addLong(copy).addArrayOfString(paths.toArray(String[]::new)))) contents.put(row.getString(0), row.getBuffer(1).getBytes());
            return contents;
        }

        @Override
        public int copiesOf(long owner) {
            return Math.toIntExact(run(COUNT_OF, Tuple.of(owner)).iterator().next().getLong(0));
        }

        @Override
        public Optional<CopyRow> lock(long id) {
            return one(LOCK, Tuple.of(id));
        }

        @Override
        public RateRow lockRate(long owner, Instant now) {
            run(MAKE_RATE, Tuple.of(owner, time(now)));
            Row r = run(LOCK_RATE, Tuple.of(owner)).iterator().next();
            return new RateRow(r.getLong(0), instant(r, 1), r.getInteger(2), r.getLong(3));
        }

        @Override
        public Optional<PoolRow> lockPool() {
            return pool(LOCK_POOL);
        }

        @Override
        public long insert(CopyRow row) {
            Tuple values = Tuple.tuple().addString(row.repository()).addLong(row.ownerId()).addString(row.branch()).addString(row.head())
                    .addString(row.upstream()).addOffsetDateTime(time(row.fetchedAt())).addLong(row.rev()).addInteger(row.changed())
                    .addLong(row.bytes()).addOffsetDateTime(time(row.createdAt())).addOffsetDateTime(time(row.touchedAt()));
            return run(INSERT, values).iterator().next().getLong(0);
        }

        @Override
        public void put(long copy, String path, Optional<byte[]> content, Optional<String> blob, Optional<String> base) {
            run(PUT, Tuple.of(copy, path, content.map(Buffer::buffer).orElse(null), blob.orElse(null), base.orElse(null)));
        }

        @Override
        public void delete(long copy, String path) {
            run(DELETE, Tuple.of(copy, path));
        }

        @Override
        public void update(CopyRow row) {
            run(UPDATE, Tuple.of(row.id(), row.rev(), row.changed(), row.bytes(), time(row.touchedAt())));
        }

        @Override
        public void update(RateRow row) {
            run(UPDATE_RATE, Tuple.of(row.ownerId(), time(row.minuteFrom()), row.saves(), row.bytes()));
        }

        @Override
        public void update(PoolRow row) {
            run(UPDATE_POOL, Tuple.of(row.copies(), row.bytes(), time(row.minuteFrom()), row.minuteBytes(), time(row.hourFrom()), row.hourBytes()));
        }

        @Override
        public void set(PoolRow row) {
            run(SET_POOL, Tuple.of(row.state().id(), row.base(), row.folder(), row.branch(), row.setBy(), time(row.setAt())));
        }

        @Override
        public void remove(long copy) {
            run(REMOVE, Tuple.of(copy));
        }

        @Override
        public void audit(Audit row) {
            run(AUDIT, Tuple.of(time(clock.instant()), row.actor().name(), row.action(), row.subject(), row.detail(), row.actor().userOrNull(),
                    row.actor().via(), row.actor().credential().orElse(null)));
        }
    }
}
