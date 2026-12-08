package dev.rail8.runtime.access;

import dev.rail8.runtime.pg.PgTx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;
import java.util.random.RandomGenerator;

/**
 * {@link Access} in Postgres: the tables {@code users}, {@code direct_roles}, {@code sessions}, {@code tokens},
 * {@code token_ceiling}, {@code devices}, {@code login_limits} and {@code bridge_marker}, the {@code audit}, and the access model's
 * tables, which one statement reads with each request's credential. Every request is authenticated from Postgres and nothing is cached, so a block, a
 * logout or a role taken away holds on every node of the pool for every request admitted after it commits. The changes that
 * can lower the number of administrators take the pool's transaction advisory lock {@code (296, 0)} first.
 */
public final class PgAccess extends Accounts {

    private static final String USER_COLUMNS = "u.id, u.name, u.kind, u.password, u.first_password, u.password_set_at, u.generation,"
            + " u.created_at, u.created_by, u.blocked_at";
    private static final String SESSION_COLUMNS = "s.id, s.user_id, encode(s.fingerprint, 'hex') as fingerprint, s.first_password,"
            + " s.created_at, s.last_seen_at, s.expires_at";
    private static final String TOKEN_COLUMNS = "t.id as t_id, t.user_id as t_user_id, t.name as t_name,"
            + " encode(t.fingerprint, 'hex') as t_fingerprint, t.created_at as t_created_at, t.created_by as t_created_by,"
            + " t.expires_at as t_expires_at, t.last_used_at as t_last_used_at, t.revoked_at as t_revoked_at";
    private static final String DEVICE_COLUMNS = "d.id as d_id, d.user_id as d_user_id, encode(d.fingerprint, 'hex') as d_fingerprint,"
            + " d.generation as d_generation, d.created_at as d_created_at, d.expires_at as d_expires_at";
    private static final String CLAIM = "insert into login_limits as l (name, device, failures, last_failure_at) values ($1, $2, 1, $3)"
            + " on conflict (name, device) do update"
            + " set failures = least(l.failures + 1, 1000000), last_failure_at = greatest(l.last_failure_at, $3)"
            + " where l.failures < 5"
            + " or l.last_failure_at + least(power(2, least(l.failures, 14) - 5), 300) * interval '1 second' <= $3"
            + " returning failures";
    private static final String COUNT_REFUSAL = "insert into login_limits as l (name, device, failures, last_failure_at)"
            + " values ('*', '*', 1, $1) on conflict (name, device) do update"
            + " set failures = case when l.last_failure_at < $1 then 1 else least(l.failures + 1, 1000000) end,"
            + " last_failure_at = greatest(l.last_failure_at, $1) returning failures";
    /**
     * What a request reads of the access model for the user {@code u.id}, as the columns of a lateral subquery: the format, the
     * direct roles, the assignments to the user (index {@code assignments_user}) and to its groups (by {@code group_members_user},
     * then {@code assignments_group}) with every membership behind each group, each role of one's own they name once with its
     * actions, the teams the user administers, the directory's age in seconds, the owner marks of the teams their scopes name,
     * and, when the parameter {@code $2} is true, the protected objects. It follows a {@code from} that names the user {@code u};
     * the access bench measures the bytes it returns.
     */
    public static final String ACCESS = """
             cross join lateral (
              with mg as (select g.id, g.name, g.team,
                                 json_agg(json_build_object('source', m.source, 'confirmedAt', m.confirmed_at)) as memberships
                          from group_members m join groups g on g.id = m.group_id where m.user_id = u.id group by g.id),
                   aa as (select a.*, null::text as g_name, null::text as g_team, null::json as g_memberships
                          from assignments a where a.user_id = u.id
                          union all
                          select a.*, mg.name, mg.team, mg.memberships from mg join assignments a on a.group_id = mg.id)
              select (select format from access_format) as a_format,
                (select json_agg(json_build_object('id', r.id, 'role', r.role)) from direct_roles r
                 where r.user_id = u.id and r.scope = 'installation') as a_direct,
                (select json_agg(json_build_object('id', aa.id, 'role', aa.role, 'ownRole', aa.own_role, 'team', aa.team,
                        'kind', aa.kind, 'pattern', aa.pattern, 'managedBy', aa.managed_by, 'notAfter', aa.not_after,
                        'group', aa.g_name, 'groupTeam', aa.g_team, 'memberships', aa.g_memberships)) from aa) as a_assignments,
                (select json_agg(json_build_object('id', o.id, 'actions', o.actions)) from roles o
                 where o.id in (select own_role from aa)) as a_roles,
                array(select t.team from team_administrators t where t.user_id = u.id) as a_administers,
                (select extract(epoch from max_age)::bigint from directory_age) as a_directory_age,
                (select json_agg(json_build_object('kind', w.kind, 'pattern', w.pattern, 'team', w.team)) from owner_marks w
                 where w.team in (select team from aa)) as a_owners,
                case when $2::boolean then (select json_agg(json_build_object('kind', p.kind, 'name', p.name)) from protected_objects p)
                end as a_protected) acc""";
    /** The protected objects, as a {@code json} array, when the parameter {@code $1} is true. */
    private static final String PROTECTED = "case when $1::boolean then (select json_agg(json_build_object('kind', p.kind, 'name', p.name))"
            + " from protected_objects p) end";

    /** The audit rows; the caller adds what it keeps, the order and the limit. */
    private static final String AUDIT_OF = "select id, at, actor, action, subject, detail, user_id, via, credential from audit where true";

    private final Pool pool;

    /**
     * @param pool the node's Postgres pool
     * @param clock the node's clock, for every instant these tables keep
     * @param hash the hash of passwords
     * @param places the node's places to hash
     * @param random the source of ids, secrets, salts and first passwords
     * @param adminToken the node's {@code RAIL8_ADMIN_TOKEN}: the emergency key in its form, the shared token otherwise
     */
    public PgAccess(Pool pool, Clock clock, PasswordHash hash, HashPlaces places, RandomGenerator random, Optional<String> adminToken) {
        super(clock, hash, places, random, adminToken);
        this.pool = Objects.requireNonNull(pool, "pool");
    }

    @Override
    protected <T> T query(Function<Tx, T> work) {
        return work.apply(new Statements(pool));
    }

    @Override
    protected <T> T transaction(Function<Tx, T> work) {
        SqlConnection conn = PgTx.acquire(pool).await();
        try {
            Transaction tx = conn.begin().await();
            T result;
            try {
                result = work.apply(new Statements(conn));
            } catch (RuntimeException failed) {
                tx.rollback().otherwiseEmpty().await();
                throw failed;
            }
            tx.commit().await();
            return result;
        } finally {
            conn.close();
        }
    }

    /** The statements, on the pool (each on its own) or on one connection in a transaction. */
    private record Statements(SqlClient sql) implements Tx {

        private RowSet<Row> run(String statement, Tuple args) {
            return sql.preparedQuery(statement).execute(args).await();
        }

        private static OffsetDateTime at(Instant instant) {
            return instant.atOffset(ZoneOffset.UTC);
        }

        private static Instant instant(Row r, String column) {
            return r.getOffsetDateTime(column).toInstant();
        }

        private static Optional<Instant> maybe(Row r, String column) {
            return Optional.ofNullable(r.getOffsetDateTime(column)).map(OffsetDateTime::toInstant);
        }

        private static UserRow user(Row r) {
            return new UserRow(r.getLong("id"), r.getString("name"), Kind.ofAccount(r.getString("kind")).orElseThrow(),
                    Optional.ofNullable(r.getString("password")), r.getBoolean("first_password"), maybe(r, "password_set_at"),
                    r.getLong("generation"), instant(r, "created_at"), r.getString("created_by"), maybe(r, "blocked_at"));
        }

        private static SessionRow session(Row r) {
            return new SessionRow(r.getString("id"), r.getLong("user_id"), r.getString("fingerprint"), r.getBoolean("first_password"),
                    instant(r, "created_at"), instant(r, "last_seen_at"), instant(r, "expires_at"));
        }

        private static TokenRow token(Row r) {
            return new TokenRow(r.getString("t_id"), r.getLong("t_user_id"), r.getString("t_name"), r.getString("t_fingerprint"),
                    instant(r, "t_created_at"), r.getString("t_created_by"), instant(r, "t_expires_at"), maybe(r, "t_last_used_at"),
                    maybe(r, "t_revoked_at"));
        }

        private static DeviceRow device(Row r) {
            return new DeviceRow(r.getString("d_id"), r.getLong("d_user_id"), r.getString("d_fingerprint"), r.getLong("d_generation"),
                    instant(r, "d_created_at"), instant(r, "d_expires_at"));
        }

        /** The access rows of the columns {@link #ACCESS} reads. */
        private static AccessRows access(Row r) {
            Integer format = r.getInteger("a_format");
            if (format == null) throw new IllegalStateException("access_format has no row: the migration's row was deleted");
            Long age = r.getLong("a_directory_age");
            if (age == null) throw new IllegalStateException("directory_age has no row: the migration's row was deleted");
            List<DirectRow> direct = new ArrayList<>();
            for (JsonObject d : objects(r, "a_direct")) direct.add(new DirectRow(d.getLong("id"), d.getString("role")));
            List<AssignmentRow> assignments = new ArrayList<>();
            for (JsonObject a : objects(r, "a_assignments")) {
                Optional<GroupRow> group = Optional.ofNullable(a.getString("group")).map(name -> {
                    List<Membership> memberships = new ArrayList<>();
                    for (Object m : a.getJsonArray("memberships")) {
                        JsonObject o = (JsonObject) m;
                        memberships.add(new Membership(o.getString("source"), Optional.ofNullable(o.getString("confirmedAt")).map(Statements::parsed)));
                    }
                    return new GroupRow(name, Optional.ofNullable(a.getString("groupTeam")), memberships);
                });
                assignments.add(new AssignmentRow(a.getLong("id"), Optional.ofNullable(a.getString("role")), Optional.ofNullable(a.getString("ownRole")),
                        Optional.ofNullable(a.getString("team")), Optional.ofNullable(a.getString("kind")), a.getString("pattern"),
                        Optional.ofNullable(a.getString("managedBy")), Optional.ofNullable(a.getString("notAfter")).map(Statements::parsed), group));
            }
            Map<String, List<String>> roles = new HashMap<>();
            for (JsonObject o : objects(r, "a_roles")) {
                List<String> actions = new ArrayList<>();
                o.getJsonArray("actions").forEach(id -> actions.add((String) id));
                roles.put(o.getString("id"), actions);
            }
            List<OwnerRow> owners = new ArrayList<>();
            for (JsonObject o : objects(r, "a_owners")) owners.add(new OwnerRow(o.getString("kind"), o.getString("pattern"), o.getString("team")));
            return new AccessRows(format, direct, assignments, roles, Set.of(r.getArrayOfStrings("a_administers")), Duration.ofSeconds(age),
                    owners, marks(r, "a_protected"));
        }

        private static List<MarkRow> marks(Row r, String column) {
            List<MarkRow> out = new ArrayList<>();
            for (JsonObject m : objects(r, column)) out.add(new MarkRow(m.getString("kind"), m.getString("name")));
            return out;
        }

        /** The objects of the {@code json} array in {@code column}; none for a null. */
        private static List<JsonObject> objects(Row r, String column) {
            Object value = r.getValue(column);
            if (value == null) return List.of();
            List<JsonObject> out = new ArrayList<>();
            for (Object o : (JsonArray) value) out.add((JsonObject) o);
            return out;
        }

        /** An instant as {@code json_build_object} writes a {@code timestamptz}. */
        private static Instant parsed(String text) {
            return OffsetDateTime.parse(text).toInstant();
        }

        private static <T> Optional<T> first(RowSet<Row> rows, Function<Row, T> map) {
            var it = rows.iterator();
            return it.hasNext() ? Optional.of(map.apply(it.next())) : Optional.empty();
        }

        private static String lock(Lock lock) {
            return switch (lock) {
                case NONE -> "";
                case SHARE -> " for share";
                case UPDATE -> " for update";
            };
        }

        @Override public BridgeRows bridge(boolean marks) {
            Row r = run("select (select open from bridge_marker) as open, (select format from access_format) as format, " + PROTECTED
                    + " as a_protected", Tuple.of(marks)).iterator().next();
            Integer format = r.getInteger("format");
            if (format == null) throw new IllegalStateException("access_format has no row: the migration's row was deleted");
            return new BridgeRows(Boolean.TRUE.equals(r.getBoolean("open")), format, marks(r, "a_protected"));
        }

        @Override public int format() {
            return first(run("select format from access_format", Tuple.tuple()), r -> r.getInteger(0))
                    .orElseThrow(() -> new IllegalStateException("access_format has no row: the migration's row was deleted"));
        }

        @Override public Optional<UserRow> user(String name, Lock lock) {
            return first(run("select " + USER_COLUMNS + " from users u where u.name = $1" + lock(lock), Tuple.of(name)), Statements::user);
        }

        @Override public Optional<UserRow> user(long id, Lock lock) {
            return first(run("select " + USER_COLUMNS + " from users u where u.id = $1" + lock(lock), Tuple.of(id)), Statements::user);
        }

        @Override public List<UserRow> users() {
            List<UserRow> out = new ArrayList<>();
            run("select " + USER_COLUMNS + " from users u order by u.name", Tuple.tuple()).forEach(r -> out.add(user(r)));
            return out;
        }

        @Override public long userCount() {
            return run("select count(*) from users", Tuple.tuple()).iterator().next().getLong(0);
        }

        @Override public List<Access.Grant> grants(long user) {
            List<Access.Grant> out = new ArrayList<>();
            run("select role, granted_at, granted_by, granted_via from direct_roles where user_id = $1 and scope = 'installation'",
                    Tuple.of(user)).forEach(r -> out.add(new Access.Grant(Role.byId(r.getString("role")).orElseThrow(), instant(r, "granted_at"),
                    r.getString("granted_by"), r.getString("granted_via"))));
            out.sort(Comparator.comparing(Access.Grant::role));
            return out;
        }

        @Override public Map<Long, List<Access.Grant>> grants() {
            Map<Long, List<Access.Grant>> out = new HashMap<>();
            run("select user_id, role, granted_at, granted_by, granted_via from direct_roles where scope = 'installation'", Tuple.tuple())
                    .forEach(r -> out.computeIfAbsent(r.getLong("user_id"), u -> new ArrayList<>()).add(new Access.Grant(
                            Role.byId(r.getString("role")).orElseThrow(), instant(r, "granted_at"), r.getString("granted_by"),
                            r.getString("granted_via"))));
            out.values().forEach(grants -> grants.sort(Comparator.comparing(Access.Grant::role)));
            return out;
        }

        @Override public long unblockedAdministrators() {
            return run("select count(*) from users u join direct_roles r on r.user_id = u.id where r.role = 'administrator'"
                    + " and r.scope = 'installation' and u.kind = 'person' and u.blocked_at is null", Tuple.tuple()).iterator().next().getLong(0);
        }

        @Override public void lockAdministrators() {
            run("select pg_advisory_xact_lock(296, 0)", Tuple.tuple());
        }

        @Override public OptionalLong insertUser(String name, Kind kind, Optional<String> password, boolean firstPassword,
                                                 Optional<Instant> passwordSetAt, Instant createdAt, String createdBy) {
            RowSet<Row> rows = run("insert into users (name, kind, source, password, first_password, password_set_at, created_at, created_by)"
                    + " values ($1, $2, 'rail8', $3, $4, $5, $6, $7) on conflict (name) do nothing returning id",
                    Tuple.of(name, kind.id(), password.orElse(null), firstPassword, passwordSetAt.map(Statements::at).orElse(null),
                            at(createdAt), createdBy));
            return first(rows, r -> r.getLong(0)).map(OptionalLong::of).orElse(OptionalLong.empty());
        }

        @Override public void grant(long user, Role role, Instant at, String by, String via) {
            run("insert into direct_roles (user_id, role, scope, granted_at, granted_by, granted_via)"
                    + " values ($1, $2, 'installation', $3, $4, $5) on conflict do nothing", Tuple.of(user, role.id(), at(at), by, via));
        }

        @Override public void revoke(long user, Role role) {
            run("delete from direct_roles where user_id = $1 and role = $2 and scope = 'installation'", Tuple.of(user, role.id()));
        }

        @Override public void password(long user, String stored, boolean first, Instant at) {
            run("update users set password = $2, first_password = $3, password_set_at = $4, generation = generation + 1 where id = $1",
                    Tuple.of(user, stored, first, at(at)));
        }

        @Override public void rehash(long user, String old, String stored) {
            run("update users set password = $3 where id = $1 and password = $2", Tuple.of(user, old, stored));
        }

        @Override public void blocked(long user, Optional<Instant> at) {
            if (at.isPresent()) run("update users set blocked_at = $2, generation = generation + 1 where id = $1", Tuple.of(user, at(at.get())));
            else run("update users set blocked_at = null where id = $1", Tuple.of(user));
        }

        @Override public void raiseGeneration(long user) {
            run("update users set generation = generation + 1 where id = $1", Tuple.of(user));
        }

        @Override public Optional<SessionOfUser> session(String id, boolean marks) {
            return first(run("select " + SESSION_COLUMNS + ", u.id as uid, u.name, u.kind, u.password, u.first_password as user_first_password,"
                    + " u.password_set_at, u.generation, u.created_at as user_created_at, u.created_by, u.blocked_at, acc.*"
                    + " from sessions s join users u on u.id = s.user_id " + ACCESS + " where s.id = $1", Tuple.of(id, marks)), r -> {
                UserRow user = new UserRow(r.getLong("uid"), r.getString("name"), Kind.ofAccount(r.getString("kind")).orElseThrow(),
                        Optional.ofNullable(r.getString("password")), r.getBoolean("user_first_password"), maybe(r, "password_set_at"),
                        r.getLong("generation"), instant(r, "user_created_at"), r.getString("created_by"), maybe(r, "blocked_at"));
                return new SessionOfUser(session(r), user, access(r));
            });
        }

        @Override public List<SessionRow> sessions(long user) {
            List<SessionRow> out = new ArrayList<>();
            run("select " + SESSION_COLUMNS + " from sessions s where s.user_id = $1", Tuple.of(user)).forEach(r -> out.add(session(r)));
            return out;
        }

        @Override public List<SessionRow> sessions(Instant now, Instant seenSince) {
            List<SessionRow> out = new ArrayList<>();
            run("select " + SESSION_COLUMNS + " from sessions s where s.expires_at > $1 and s.last_seen_at >= $2",
                    Tuple.of(at(now), at(seenSince))).forEach(r -> out.add(session(r)));
            return out;
        }

        @Override public void insertSession(SessionRow row) {
            run("insert into sessions (id, user_id, fingerprint, first_password, created_at, last_seen_at, expires_at)"
                    + " values ($1, $2, decode($3, 'hex'), $4, $5, $6, $7)", Tuple.of(row.id(), row.user(), row.fingerprint(), row.firstPassword(),
                    at(row.createdAt()), at(row.lastSeenAt()), at(row.expiresAt())));
        }

        @Override public int endSessions(long user, Optional<String> except) {
            return run("delete from sessions where user_id = $1 and ($2::text is null or id <> $2)", Tuple.of(user, except.orElse(null)))
                    .rowCount();
        }

        @Override public boolean endSession(String id) {
            return run("delete from sessions where id = $1", Tuple.of(id)).rowCount() > 0;
        }

        @Override public void touch(String id, Instant at) {
            run("update sessions set last_seen_at = $2 where id = $1 and last_seen_at < $2", Tuple.of(id, at(at)));
        }

        @Override public void passwordChanged(String id) {
            run("update sessions set first_password = false where id = $1", Tuple.of(id));
        }

        @Override public LoginRows loginRows(String name, Optional<String> device) {
            Row r = run("select " + USER_COLUMNS + ", " + DEVICE_COLUMNS + " from (select 1) one left join users u on u.name = $1"
                    + " left join devices d on d.id = $2::text", Tuple.of(name, device.orElse(null))).iterator().next();
            return new LoginRows(r.getValue("id") == null ? Optional.empty() : Optional.of(user(r)),
                    r.getValue("d_id") == null ? Optional.empty() : Optional.of(device(r)));
        }

        @Override public List<DeviceRow> devices(long user) {
            List<DeviceRow> out = new ArrayList<>();
            run("select " + DEVICE_COLUMNS + " from devices d where d.user_id = $1", Tuple.of(user)).forEach(r -> out.add(device(r)));
            return out;
        }

        @Override public void insertDevice(DeviceRow row) {
            run("insert into devices (id, user_id, fingerprint, generation, created_at, expires_at) values ($1, $2, decode($3, 'hex'), $4, $5, $6)",
                    Tuple.of(row.id(), row.user(), row.fingerprint(), row.generation(), at(row.createdAt()), at(row.expiresAt())));
        }

        @Override public void endDevice(String id) {
            run("delete from devices where id = $1", Tuple.of(id));
        }

        @Override public Optional<TokenOfUser> token(String id, boolean marks) {
            return first(run("select " + USER_COLUMNS + ", " + TOKEN_COLUMNS + ", acc.*"
                    + " from tokens t join users u on u.id = t.user_id " + ACCESS + " where t.id = $1", Tuple.of(id, marks)),
                    r -> new TokenOfUser(token(r), user(r), access(r)));
        }

        @Override public List<TokenRow> unrevokedTokens(long user) {
            List<TokenRow> out = new ArrayList<>();
            run("select " + TOKEN_COLUMNS + " from tokens t where t.user_id = $1 and t.revoked_at is null", Tuple.of(user))
                    .forEach(r -> out.add(token(r)));
            return out;
        }

        @Override public List<Access.Token> liveTokens(OptionalLong user, Instant now, Optional<Instant> until) {
            List<Access.Token> out = new ArrayList<>();
            run("select t.id, u.name as user_name, t.name, t.created_at, t.created_by, t.expires_at, t.last_used_at"
                    + " from tokens t join users u on u.id = t.user_id"
                    + " where t.revoked_at is null and t.expires_at > $1 and ($2::bigint is null or t.user_id = $2)"
                    + " and ($3::timestamptz is null or t.expires_at <= $3) order by t.expires_at, t.id",
                    Tuple.of(at(now), user.isPresent() ? user.getAsLong() : null, until.map(Statements::at).orElse(null)))
                    .forEach(r -> out.add(new Access.Token(r.getString("id"), r.getString("user_name"), r.getString("name"),
                            instant(r, "created_at"), r.getString("created_by"), instant(r, "expires_at"), maybe(r, "last_used_at"))));
            return out;
        }

        @Override public void insertToken(TokenRow row) {
            run("insert into tokens (id, user_id, name, fingerprint, created_at, created_by, expires_at)"
                    + " values ($1, $2, $3, decode($4, 'hex'), $5, $6, $7)", Tuple.of(row.id(), row.user(), row.name(), row.fingerprint(),
                    at(row.createdAt()), row.createdBy(), at(row.expiresAt())));
        }

        @Override public boolean revokeToken(String id, Instant at, String by) {
            return run("update tokens set revoked_at = $2, revoked_by = $3 where id = $1 and revoked_at is null", Tuple.of(id, at(at), by))
                    .rowCount() > 0;
        }

        @Override public void used(String id, Instant at, Instant before) {
            run("update tokens set last_used_at = $2 where id = $1 and (last_used_at is null or last_used_at <= $3)",
                    Tuple.of(id, at(at), at(before)));
        }

        @Override public int ceiling(Lock lock) {
            return first(run("select max_days from token_ceiling" + lock(lock), Tuple.tuple()), r -> r.getInteger(0))
                    .orElseThrow(() -> new IllegalStateException("token_ceiling has no row: the migration's row was deleted"));
        }

        @Override public void setCeiling(int maxDays) {
            run("update token_ceiling set max_days = $1", Tuple.of(maxDays));
        }

        @Override public int shortenTokens(int maxDays) {
            return run("update tokens set expires_at = created_at + make_interval(hours => $1)"
                    + " where revoked_at is null and expires_at > created_at + make_interval(hours => $1)", Tuple.of(maxDays * 24)).rowCount();
        }

        @Override public OptionalInt claim(String name, String device, Instant at) {
            return first(run(CLAIM, Tuple.of(name, device, at(at))), r -> r.getInteger(0)).map(OptionalInt::of).orElse(OptionalInt.empty());
        }

        @Override public Optional<Limit> limit(String name, String device, boolean forUpdate) {
            return first(run("select failures, last_failure_at, audited_at from login_limits where name = $1 and device = $2"
                    + (forUpdate ? " for update" : ""), Tuple.of(name, device)),
                    r -> new Limit(r.getInteger("failures"), instant(r, "last_failure_at"), maybe(r, "audited_at")));
        }

        @Override public void forgive(String name, String device, int claimed) {
            run("update login_limits set failures = greatest(failures - $3, 0) where name = $1 and device = $2", Tuple.of(name, device, claimed));
        }

        @Override public long limitedNames() {
            return run("select count(*) from login_limits where device = ''", Tuple.tuple()).iterator().next().getLong(0);
        }

        @Override public void forgetLimits(String name) {
            run("delete from login_limits where name = $1", Tuple.of(name));
        }

        @Override public void forgetLimit(String name, String device) {
            run("delete from login_limits where name = $1 and device = $2", Tuple.of(name, device));
        }

        @Override public void limitAudited(String name, String device, Instant at) {
            run("update login_limits set audited_at = $3 where name = $1 and device = $2", Tuple.of(name, device, at(at)));
        }

        @Override public int countRefusalAudit(Instant hour) {
            return run(COUNT_REFUSAL, Tuple.of(at(hour))).iterator().next().getInteger(0);
        }

        @Override public void audit(AuditRow row) {
            run("insert into audit (at, actor, action, subject, detail, user_id, via, credential) values ($1, $2, $3, $4, $5, $6, $7, $8)",
                    Tuple.of(at(row.at()), row.actor(), row.action(), row.subject(), row.detail(),
                            row.user().isPresent() ? row.user().getAsLong() : null, row.via(), row.credential().orElse(null)));
        }

        /**
         * The rows {@code filter} keeps, each part one condition: a subject on the index {@code audit_subject_at}, a user on
         * {@code audit_user_at}, and otherwise the time on {@code audit_at}.
         */
        @Override public List<AuditedRow> audit(AuditFilter filter, OptionalLong before, int limit) {
            StringBuilder sql = new StringBuilder(AUDIT_OF);
            List<Object> args = new ArrayList<>();
            filter.subject().ifPresent(subject -> keep(sql, args, " and subject = $", subject));
            filter.user().ifPresent(name -> keep(sql, args, " and user_id = (select id from users where name = $", name).append(')'));
            filter.action().ifPresent(action -> keep(sql, args, " and action = $", action));
            filter.from().ifPresent(from -> keep(sql, args, " and at >= $", at(from)));
            filter.to().ifPresent(to -> keep(sql, args, " and at < $", at(to)));
            if (before.isPresent()) keep(sql, args, " and (at, id) < (select at, id from audit where id = $", before.getAsLong()).append(')');
            keep(sql, args, " order by at desc, id desc limit $", limit);
            RowSet<Row> rows = run(sql.toString(), Tuple.from(args));
            List<AuditedRow> out = new ArrayList<>();
            for (Row r : rows) {
                Long user = r.getLong("user_id");
                out.add(new AuditedRow(r.getLong("id"), new AuditRow(instant(r, "at"), r.getString("actor"), r.getString("action"),
                        r.getString("subject"), r.getJsonObject("detail"), user == null ? OptionalLong.empty() : OptionalLong.of(user),
                        r.getString("via"), Optional.ofNullable(r.getString("credential")))));
            }
            return out;
        }

        /** Appends {@code condition} with the number of {@code value}, which it adds to {@code args}. */
        private static StringBuilder keep(StringBuilder sql, List<Object> args, String condition, Object value) {
            args.add(value);
            return sql.append(condition).append(args.size());
        }
    }
}
